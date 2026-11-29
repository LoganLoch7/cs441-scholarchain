package scholarchain.storage.load

import java.io.PrintStream
import java.lang.management.{ManagementFactory, MemoryType}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, LinkOption, Path, Paths, StandardOpenOption}
import java.time.{Duration, Instant}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import scholarchain.core.aws.{
  AwsCredentialsProvider,
  Clock,
  CredentialsChain,
  HttpOutcome,
  HttpTransport,
  JdkHttpTransport
}
import scholarchain.core.config.{
  ConfigLoader,
  ConfigSection,
  S3LayoutConfig,
  S3LocationConfig,
  ScholarChainConfig
}
import scholarchain.core.enums.VectorIndexKind
import scholarchain.core.id.{CodePointOrder, Hashing, RunId}
import scholarchain.core.json.Wire
import scholarchain.core.model.LoadExchangeManifest
import scholarchain.core.port.{
  ObjectKey,
  ObjectPage,
  ObjectRef,
  ObjectStore,
  PortError,
  PutMode,
  S3Prefixes,
  WriteOutcome
}
import scholarchain.storage.{StorageFactory, StorageRuntime}
import scholarchain.storage.aws.{Jitter, Retry, RetryPolicy, Sleeper, Ticker}
import scholarchain.storage.dynamo.{DynamoClient, StateStores}
import scholarchain.storage.memory.{InMemoryItemStore, InMemoryState, InMemoryVectors}
import scholarchain.storage.neptune.{BulkLoadSettings, OpenCypherClient}
import scholarchain.storage.s3.{S3Area, S3Endpoints, S3Layout, S3ObjectStore}

/** An [[ObjectStore]] over a LOCAL DIRECTORY: the mirror of what a dry run would write to S3.
  * Object `s3://<bucket>/<key>` is the file `<root>/<bucket>/<key>`. It is a fake for dry runs, not
  * an S3 client: it shares the S3 adapter's request checks and create-only decision, keeps the
  * SHA-256 of what it wrote in memory, and knows only the objects written through it (the root must
  * be a new or empty directory). Not for concurrent use by several processes.
  */
final class DirectoryObjectStore private (root: Path) extends ObjectStore:
  private val index = mutable.Map.empty[ObjectKey, (Long, String)]

  private def pathOf(key: ObjectKey): Path =
    key.key.split('/').foldLeft(root.resolve(key.bucket))(_.resolve(_))

  private def io[A](what: String)(op: => A): Either[PortError, A] =
    try Right(op)
    catch
      case NonFatal(e) =>
        Left(
          PortError.Unavailable("local directory", s"$what failed (${e.getClass.getSimpleName})")
        )

  def put(
      key: ObjectKey,
      bytes: Array[Byte],
      contentType: String,
      mode: PutMode
  ): Either[PortError, WriteOutcome] =
    S3ObjectStore.checkContentType(contentType).flatMap { _ =>
      val sha = Hashing.sha256Hex(bytes)
      synchronized {
        (mode, index.get(key)) match
          case (PutMode.CreateOnly, Some((_, existing))) =>
            Right(S3ObjectStore.decideCreate(existing, sha))
          case (_, existing) =>
            io("write") {
              val path = pathOf(key)
              Files.createDirectories(path.getParent)
              if existing.isEmpty then
                Files.write(path, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
              else Files.write(path, bytes, StandardOpenOption.TRUNCATE_EXISTING)
              index(key) = (bytes.length.toLong, sha)
              WriteOutcome.Created
            }
      }
    }

  def get(key: ObjectKey, maxBytes: Long): Either[PortError, Option[Array[Byte]]] =
    if maxBytes < 0 then Left(PortError.Rejected("LIMIT_OUT_OF_RANGE", "maxBytes is negative"))
    else
      synchronized(index.get(key)) match
        case None                               => Right(None)
        case Some((size, _)) if size > maxBytes => Left(S3ObjectStore.tooLarge(maxBytes))
        case Some(_)                            => io("read")(Some(Files.readAllBytes(pathOf(key))))

  def head(key: ObjectKey): Either[PortError, Option[ObjectRef]] =
    Right(synchronized(index.get(key)).map((size, sha) => ObjectRef(key, size, Some(sha))))

  def list(
      bucket: String,
      prefix: String,
      limit: Int,
      continuation: Option[String]
  ): Either[PortError, ObjectPage] =
    S3ObjectStore.checkList(bucket, prefix, limit, continuation).map { _ =>
      val all = synchronized {
        index.toVector.collect {
          case (k, (size, _)) if k.bucket == bucket && k.key.startsWith(prefix) => (k, size)
        }
      }.sortBy(_._1.key)(using CodePointOrder.ordering)
      val rest =
        continuation.fold(all)(t => all.filter((k, _) => CodePointOrder.compare(k.key, t) > 0))
      val page = rest.take(limit)
      ObjectPage(
        page.map((k, size) => ObjectRef(k, size, None)),
        if rest.size > limit then page.lastOption.map(_._1.key) else None
      )
    }

  def objectCount: Int = synchronized(index.size)
  def totalBytes: Long = synchronized(index.values.map(_._1).sum)

object DirectoryObjectStore:
  /** Left unless `root` does not exist yet or is an empty directory (never a symbolic link). */
  def create(root: Path): Either[String, DirectoryObjectStore] =
    try
      val dir = root.toAbsolutePath.normalize()
      if Files.isSymbolicLink(dir) then Left("the output directory is a symbolic link")
      else if Files.exists(dir, LinkOption.NOFOLLOW_LINKS) then
        if !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) then
          Left("the output path exists and is not a directory")
        else
          val entries = Files.list(dir)
          try
            if entries.iterator().hasNext then Left("the output directory is not empty")
            else Right(new DirectoryObjectStore(dir))
          finally entries.close()
      else
        Files.createDirectories(dir)
        Right(new DirectoryObjectStore(dir))
    catch
      case NonFatal(e) => Left(s"the output directory is unusable (${e.getClass.getSimpleName})")

/** What the LIVE mode of [[RunLoad]] takes from the outside world, all INJECTED (the entry point
  * passes [[LiveEnvironment.system]]; tests pass emulators and invented credentials):
  *   - `variable`: reads one process environment variable (only the enablement variable is asked);
  *   - `transport`: the HTTP transport for a given set of allowed hosts;
  *   - `credentials`: the credentials provider (the core chain: process environment, then the
  *     container endpoint; never a file or a profile);
  *   - `sleeper`, `jitter`: waits of retries and of status polling; `writer`: a value unique to
  *     this process (the submission journal's writer).
  */
final case class LiveEnvironment(
    variable: String => Option[String],
    transport: Set[String] => HttpTransport,
    credentials: () => AwsCredentialsProvider,
    sleeper: Sleeper,
    jitter: Jitter,
    writer: () => String
)

object LiveEnvironment:
  /** Nothing at all: the enablement gate of a live load refuses. The default of `RunLoad.run`. */
  val none: LiveEnvironment = LiveEnvironment(
    _ => None,
    _ => (_, _) => HttpOutcome.Failed("no live environment"),
    () => () => Left("no live environment"),
    _ => (),
    Jitter.none,
    () => "none"
  )

  /** The real one: the JDK transport restricted to the given hosts, the core credentials chain. */
  def system: LiveEnvironment = LiveEnvironment(
    name => Option(System.getenv(name)),
    hosts => JdkHttpTransport(Duration.ofSeconds(10), 32 * 1024 * 1024, allowedHosts = Some(hosts)),
    () =>
      CredentialsChain.default(
        JdkHttpTransport.forContainerCredentials(Duration.ofSeconds(5)),
        Clock.system,
        Duration.ofSeconds(5)
      ),
    Sleeper.thread,
    Jitter.random,
    () => java.util.UUID.randomUUID().toString
  )

/** A human's written authorization of ONE live load (`live-load-authorization-v1`): a small JSON
  * file kept OUTSIDE version control and named by `--live-authorization`. It binds the load to one
  * exchange and one target; every field must equal what the load would actually use:
  * {{{
  * { "schemaVersion": "live-load-authorization-v1", "liveLoad": true,
  *   "authorizedBy": "<who>", "environment": "<application.environment>",
  *   "region": "<application.region>", "exchangeManifestSha256": "<64 hex>",
  *   "graphBucket": "<storage.layout.graph.bucket>", "neptuneEndpoint": "<neptune.endpoint>",
  *   "runLedgerTable": "<dynamoTables.runLedger>", "notAfter": "<ISO-8601 instant>" }
  * }}}
  * It holds no secret value. `notAfter` bounds its validity: the load refuses at or after it.
  */
object LiveAuthorization:
  val Schema = "live-load-authorization-v1"
  val MaxBytes = 16 * 1024

  /** Left(code -> detail) unless `bytes` authorizes exactly this load; Right = who authorized it.
    * Pure: it reads nothing and sends nothing.
    */
  def check(
      bytes: Array[Byte],
      cfg: ScholarChainConfig,
      exchangeManifestSha256: String,
      now: Instant
  ): Either[(String, String), String] =
    def invalid(detail: String) = Left("LIVE_AUTHORIZATION_INVALID" -> detail)
    def mismatch(field: String) =
      Left("LIVE_AUTHORIZATION_MISMATCH" -> s"$field is not what this load would use")
    val parsed =
      if bytes.length > MaxBytes then None
      else
        try Some(ujson.read(new String(bytes, UTF_8))).collect { case o: ujson.Obj => o }
        catch case NonFatal(_) => None
    parsed match
      case None    => invalid("not a JSON object within the size bound")
      case Some(o) =>
        def text(name: String): Option[String] = o.value.get(name).flatMap(_.strOpt)
        val graphBucket = cfg.storage.layout.map(_.graph.bucket)
        val ledgerTable = cfg.dynamoTables.map(_.runLedger)
        if !text("schemaVersion").contains(Schema) then invalid(s"schemaVersion must be $Schema")
        else if !o.value.get("liveLoad").flatMap(_.boolOpt).contains(true) then
          invalid("liveLoad must be true")
        else if !text("authorizedBy").exists(a => !a.isBlank && a.length <= 200) then
          invalid("authorizedBy must name who authorized the load")
        else if !text("environment").contains(cfg.application.environment) then
          mismatch("environment")
        else if !text("region").contains(cfg.application.region) then mismatch("region")
        else if !text("exchangeManifestSha256").contains(exchangeManifestSha256) then
          mismatch("exchangeManifestSha256")
        else if graphBucket.isEmpty || text("graphBucket") != graphBucket then
          mismatch("graphBucket")
        else if !text("neptuneEndpoint").contains(cfg.neptune.endpoint) then
          mismatch("neptuneEndpoint")
        else if ledgerTable.isEmpty || text("runLedgerTable") != ledgerTable then
          mismatch("runLedgerTable")
        else
          val notAfter = text("notAfter").flatMap(t =>
            try Some(Instant.parse(t))
            catch case NonFatal(_) => None
          )
          notAfter match
            case None                        => invalid("notAfter must be an ISO-8601 instant")
            case Some(t) if !now.isBefore(t) =>
              Left("LIVE_AUTHORIZATION_EXPIRED" -> "the authorization's notAfter has passed")
            case Some(_) => Right(LoadText.bounded(text("authorizedBy").getOrElse(""), 200))

/** `RunLoad`: the command-line entry of the loader. A DRY RUN unless every live gate is passed.
  *
  * {{{
  * RunLoad --exchange-dir <dir> --source-export-manifest <file>
  *         --expect-exchange-manifest-sha256 <64 hex> --out <new or empty dir>
  *         --code-revision <40-hex git SHA> (--dry-run | --live)
  *         [--tree-state clean|dirty] [--load-run-id run-<uuid4>] [--synthetic-vectors]
  *         [--paper-abstract-from-work-summary true|false] [--csv-gzip]
  *         [--max-csv-file-bytes N] [--max-file-bytes N] [--max-rows-per-table N]
  *         [--max-total-rows N] [--max-total-bytes N] [--max-duration-ms N]
  *   with --live only:
  *         --config <ScholarChain config file> --live-authorization <file> --tree-state <s>
  *         [--bulk-load-max-polls N] [--bulk-load-poll-interval-ms N]
  *         [--adopt-load-id <id> | --confirm-no-loader-job-started | --resubmit-bulk-load]
  * }}}
  *
  * EXACTLY ONE MODE: `--dry-run` or `--live`. Neither is refused (`DRY_RUN_REQUIRED`); both is a
  * usage error; a live-only argument in a dry run is a usage error.
  *
  * DRY RUN (`--dry-run`). Every store is local: the object store is the directory `<out>/s3/` (a
  * mirror of the S3 keys), the run ledger, the artifact registry and the metric cache are in-memory
  * fakes whose content is dumped to `<out>/local-state/` at the end, and vectors go to an in-memory
  * fake, and only with `--synthetic-vectors` (labelled `SYNTHETIC-TEST-ONLY`). Nothing is sent
  * anywhere; no configuration, environment variable or credential is read.
  *
  * LIVE (`--live`): DISABLED BY DEFAULT, AND NEVER RUN AGAINST AWS SO FAR. The stores are the live
  * adapters of `StorageFactory` (S3, DynamoDB, the Neptune bulk loader and the graph pointer read),
  * and after every other step the prepared CSV is SUBMITTED to the Neptune bulk loader (see
  * [[Loader]], LIVE LOAD). EVERY ONE of these independent gates must hold. A missing one REFUSES
  * (exit 3) with its own code, BEFORE the exchange is read, before any request to S3, DynamoDB or
  * Neptune, and before anything is written anywhere. (The LAST gate asks the credentials provider
  * for credentials. With the core chain that reads the process environment and, only when no
  * credentials are set there, calls the container credentials endpoint: that one call to a
  * credential endpoint is the only network use a gate can make, and it happens after every other
  * gate has held.)
  *   1. `--live` on the command line (and not `--dry-run`);
  *   2. the environment variable `SCHOLARCHAIN_STORAGE_LIVE_LOAD` = `enabled`
  *      (`LIVE_LOAD_NOT_ENABLED`);
  *   3. `--config`: a ScholarChain configuration with ALL of `storage.layout`, `dynamoTables`,
  *      `neptune.iamAuth` (which must be `true`), `neptune.loaderRoleArn` and
  *      `neptune.bulkLoadS3Prefix` (= the graph area) (`LIVE_CONFIG_MISSING`,
  *      `LIVE_CONFIG_INVALID`, `LIVE_NEPTUNE_IAM_AUTH_REQUIRED`, `LIVE_BULK_LOAD_SETTINGS`), and
  *      whose `neptune.endpoint` is a bare `*.neptune.amazonaws.com` host name
  *      (`LIVE_NEPTUNE_HOST`: a live load is never pointed at anything else). Only the file is
  *      read: no environment-variable mapping is applied to it;
  *   4. `--live-authorization`: a human-written [[LiveAuthorization]] file naming this exchange
  *      (manifest SHA-256), environment, region, graph bucket, Neptune endpoint and ledger table,
  *      not expired (`LIVE_AUTHORIZATION_MISSING`, `_INVALID`, `_MISMATCH`, `_EXPIRED`);
  *   5. EXPLICIT RUNTIME BOUNDS, no silent default for a live run: `--max-duration-ms`
  *      (`LIVE_MAX_DURATION_REQUIRED`) and `--max-requests` (`LIVE_MAX_REQUESTS_REQUIRED`);
  *   6. an explicit `--tree-state` (`LIVE_TREE_STATE_REQUIRED`); no `--synthetic-vectors`
  *      (`SYNTHETIC_VECTORS_DRY_RUN_ONLY`); valid polling and resume options (`BAD_POLLING`,
  *      `BAD_RESUME_OPTION`); credentials from the injected provider
  *      (`LIVE_CREDENTIALS_UNAVAILABLE`).
  * RUNTIME BOUNDS OF A LIVE LOAD. `--max-requests N`: the transport sends at most N requests to S3,
  * DynamoDB and Neptune together and REFUSES every later one (`request cap exhausted`); the load
  * then fails at that step, it is never cut short silently, and a later run resumes it.
  * `--max-duration-ms`: the load's time bound, checked between files, batches, polls and steps (a
  * request in flight is bounded by its own time-out). Requests of the credentials provider to its
  * own endpoint are not counted. VECTORS IN A LIVE LOAD: none. No real embedding source exists, so
  * the load writes the texts and the vector inputs and records the vector stage as
  * `NOT_EMBEDDED_PHASE_8`. It never builds the S3 Vectors adapter and never writes a
  * `SYNTHETIC-TEST-ONLY` vector to a real index. `<out>` (new or empty) receives only LOCAL COPIES:
  * `<out>/live-state/` with the report and the run-scoped prefixes the run wrote under (nothing is
  * deleted by the loader; cleanup is a human action by those prefixes and the run id). The resume
  * options are human decisions about the bulk-load submission journal: see [[BulkLoadResume]].
  *
  * The bounds REFUSE (they never truncate): an exchange with more rows than `--max-rows-per-table`
  * in a table is not loaded at all.
  *
  * A dry run cannot be resumed (its ledger lives in memory); a failed dry run is repeated into a
  * new output directory. With a persistent ledger (a live load): a run that ended
  * COMPLETED_WITH_FAILED_STEPS is closed, its report is immutable; load again with a NEW
  * `--load-run-id` (steps that succeeded are skipped as unchanged, and the submission journal is
  * continued, never restarted). The loader refuses the old run id with
  * `RUN_ENDED_WITH_FAILED_STEPS`.
  *
  * Exit codes: 0 completed; 1 a load step failed (or the load completed with failed steps); 2 usage
  * error; 3 refusal (request, live gates, bounds, output directory); 4 verification of the exchange
  * failed.
  */
object RunLoad:
  val Ok = 0
  val LoadFailed = 1
  val Usage = 2
  val Refused = 3
  val VerificationFailed = 4

  val DryRunBucket = "scholarchain-dry-run-local"
  val TargetsDescription =
    "DRY RUN: object store = local directory mirror; run ledger, artifact registry, metric " +
      "cache and vector index = in-memory fakes; no AWS call"

  /** Gate 2 of the live mode: the variable and the one value that enables it. */
  val LiveEnableVariable = "SCHOLARCHAIN_STORAGE_LIVE_LOAD"
  val LiveEnableValue = "enabled"

  private val LiveValued = Vector(
    "--config",
    "--live-authorization",
    "--bulk-load-max-polls",
    "--bulk-load-poll-interval-ms",
    "--adopt-load-id",
    "--max-requests"
  )
  private val LiveFlags = Vector("--confirm-no-loader-job-started", "--resubmit-bulk-load")

  /** The only hosts a live load may name as its Neptune endpoint. */
  val NeptuneHostSuffix = ".neptune.amazonaws.com"

  /** Right(host) when `endpoint` is a bare Neptune service host name (ASCII letters, digits, `.`
    * and `-`, ending with [[NeptuneHostSuffix]]); Left(why) otherwise. Pure.
    */
  def neptuneServiceHost(endpoint: String): Either[String, String] =
    val host = endpoint.trim.toLowerCase(java.util.Locale.ROOT)
    val bare = host.nonEmpty &&
      host.forall(c => (c < 128 && c.isLetterOrDigit) || c == '.' || c == '-')
    if bare && host.endsWith(NeptuneHostSuffix) && host.length > NeptuneHostSuffix.length then
      Right(host)
    else Left(s"neptune.endpoint is not a bare host name ending with $NeptuneHostSuffix")

  /** The request cap of a live load: at most `maxRequests` requests are handed to `inner`; every
    * later one is REFUSED (never sent, never dropped silently), so the step that needed it fails.
    */
  final class RequestCap(inner: HttpTransport, maxRequests: Long) extends HttpTransport:
    private val asked = java.util.concurrent.atomic.AtomicLong()
    def requests: Long = asked.get()
    def send(req: scholarchain.core.aws.HttpRequest, timeout: Duration): HttpOutcome =
      if asked.incrementAndGet() > maxRequests then
        HttpOutcome.Failed("the request cap of this load is exhausted")
      else inner.send(req, timeout)

  private val Flags = Set("--dry-run", "--live", "--synthetic-vectors", "--csv-gzip") ++ LiveFlags
  private val Valued = Set(
    "--exchange-dir",
    "--source-export-manifest",
    "--expect-exchange-manifest-sha256",
    "--out",
    "--code-revision",
    "--tree-state",
    "--load-run-id",
    "--paper-abstract-from-work-summary",
    "--max-csv-file-bytes",
    "--max-file-bytes",
    "--max-rows-per-table",
    "--max-total-rows",
    "--max-total-bytes",
    "--max-duration-ms"
  ) ++ LiveValued

  final case class Arguments(values: Map[String, String], flags: Set[String]):
    def apply(name: String): Option[String] = values.get(name)

  def parse(args: Vector[String]): Either[String, Arguments] =
    def loop(rest: Vector[String], acc: Arguments): Either[String, Arguments] =
      rest.headOption match
        case None                      => Right(acc)
        case Some(flag) if Flags(flag) =>
          if acc.flags(flag) then Left(s"$flag is given twice")
          else loop(rest.tail, acc.copy(flags = acc.flags + flag))
        case Some(name) if Valued(name) =>
          if rest.size < 2 then Left(s"$name needs a value")
          else if acc.values.contains(name) then Left(s"$name is given twice")
          else loop(rest.drop(2), acc.copy(values = acc.values + (name -> rest(1))))
        case Some(other) => Left(s"unknown argument ${LoadText.shown(other, 40)}")
    loop(args, Arguments(Map.empty, Set.empty))

  private def positive(a: Arguments, name: String, default: Long): Either[String, Long] =
    a(name) match
      case None    => Right(default)
      case Some(s) =>
        s.toLongOption.filter(_ > 0).toRight(s"$name must be a positive whole number")

  private def dryRunLayout: S3Layout =
    def at(prefix: String) = S3LocationConfig(DryRunBucket, prefix)
    S3Layout
      .of(
        S3LayoutConfig(
          at(S3Prefixes.Raw),
          at(S3Prefixes.Curated),
          at(S3Prefixes.Graph),
          at(S3Prefixes.SemanticContext),
          at(S3Prefixes.Reports),
          at(S3Prefixes.Logs)
        )
      )
      .fold(e => throw IllegalStateException(e), identity)

  private def peakHeapBytes: Long =
    ManagementFactory.getMemoryPoolMXBeans.asScala
      .filter(_.getType == MemoryType.HEAP)
      .map(p => Option(p.getPeakUsage).fold(0L)(_.getUsed))
      .sum

  def main(args: Array[String]): Unit =
    val code = run(
      args.toVector,
      System.out,
      Clock.system,
      Ticker.system,
      () => RunId.fresh(),
      LiveEnvironment.system
    )
    if code != Ok then sys.exit(code)

  def run(
      args: Vector[String],
      out: PrintStream,
      clock: Clock,
      ticker: Ticker,
      freshRunId: () => RunId,
      environment: LiveEnvironment = LiveEnvironment.none
  ): Int =
    def say(line: String): Unit = out.println(line)
    def usage(why: String): Int =
      say(s"usage error: $why")
      say(
        "RunLoad --exchange-dir <dir> --source-export-manifest <file> " +
          "--expect-exchange-manifest-sha256 <hex> --out <dir> --code-revision <sha> " +
          "(--dry-run | --live --config <file> --live-authorization <file> --tree-state <s>) " +
          "[--synthetic-vectors] [--paper-abstract-from-work-summary true|false] ..."
      )
      Usage
    def refused(f: LoadFailure): Int =
      say(s"REFUSED ${f.shown}")
      Refused

    parse(args) match
      case Left(why) => usage(why)
      case Right(a)  =>
        val required = Vector(
          "--exchange-dir",
          "--source-export-manifest",
          "--expect-exchange-manifest-sha256",
          "--out",
          "--code-revision"
        )
        val missing = required.filterNot(a.values.contains)
        val numbers =
          for
            maxCsv <- positive(a, "--max-csv-file-bytes", 64L * 1024L * 1024L)
            d = LoadBounds.Default
            fileBytes <- positive(a, "--max-file-bytes", d.maxFileBytes)
            rowsPerTable <- positive(a, "--max-rows-per-table", d.maxRowsPerTable)
            totalRows <- positive(a, "--max-total-rows", d.maxTotalRows)
            totalBytes <- positive(a, "--max-total-bytes", d.maxTotalBytes)
            duration <- positive(a, "--max-duration-ms", d.maxDurationMs)
          yield (
            maxCsv,
            d.copy(
              maxFileBytes = fileBytes,
              maxRowsPerTable = rowsPerTable,
              maxTotalRows = totalRows,
              maxTotalBytes = totalBytes,
              maxDurationMs = duration
            )
          )
        val paperAbstract = a("--paper-abstract-from-work-summary") match
          case None | Some("true") => Right(true)
          case Some("false")       => Right(false)
          case Some(_) => Left("--paper-abstract-from-work-summary must be true or false")
        val runId = a("--load-run-id") match
          case None    => Right(freshRunId())
          case Some(s) => RunId.parse(s).left.map(_ => "--load-run-id is not run-<uuid4>")
        if missing.nonEmpty then usage(s"missing ${missing.mkString(", ")}")
        else
          (numbers, paperAbstract, runId) match
            case (Left(why), _, _)                                         => usage(why)
            case (_, Left(why), _)                                         => usage(why)
            case (_, _, Left(why))                                         => usage(why)
            case (Right((maxCsv, bounds)), Right(paper), Right(loadRunId)) =>
              val liveOnly = LiveValued.filter(a.values.contains) ++ LiveFlags.filter(a.flags)
              if a.flags("--dry-run") && a.flags("--live") then
                usage("--dry-run and --live exclude each other")
              else if a.flags("--live") then
                live(a, out, clock, ticker, loadRunId, maxCsv, bounds, paper, environment)
              else if !a.flags("--dry-run") then
                say("*** REFUSED: no mode was chosen; nothing was read or written ***")
                refused(
                  LoadFailure.refused(
                    "DRY_RUN_REQUIRED",
                    "--dry-run is required (or --live with every live gate): a load never " +
                      "chooses its targets by default"
                  )
                )
              else if liveOnly.nonEmpty then
                usage(s"${liveOnly.mkString(", ")} belong to --live, not to a dry run")
              else dryRun(a, out, clock, ticker, loadRunId, maxCsv, bounds, paper)

  private def dryRun(
      a: Arguments,
      out: PrintStream,
      clock: Clock,
      ticker: Ticker,
      loadRunId: RunId,
      maxCsvFileBytes: Long,
      bounds: LoadBounds,
      paperAbstract: Boolean
  ): Int =
    def say(line: String): Unit = out.println(line)
    val started = ticker.nanos()
    say("*** DRY RUN: local fakes and files only; NOTHING is loaded into AWS ***")
    say(s"loadRunId ${loadRunId.value}")
    val outDir = Paths.get(a("--out").get).toAbsolutePath.normalize()
    val exchangeDir = Paths.get(a("--exchange-dir").get)
    val sourcePath = Paths.get(a("--source-export-manifest").get).toAbsolutePath.normalize()
    val sourceBytes: Either[LoadFailure, Array[Byte]] =
      try
        if !Files.isRegularFile(sourcePath) then
          Left(LoadFailure.refused("SOURCE_MANIFEST_UNREADABLE", "not a regular file"))
        else if Files.size(sourcePath) > LoadExchangeManifest.MaxManifestBytes.toLong then
          Left(LoadFailure.refused("SOURCE_MANIFEST_UNREADABLE", "larger than the manifest bound"))
        else Right(Files.readAllBytes(sourcePath))
      catch
        case NonFatal(e) =>
          Left(LoadFailure.refused("SOURCE_MANIFEST_UNREADABLE", e.getClass.getSimpleName))

    val outcome =
      for
        source <- sourceBytes
        // verification reads only; nothing is created before it has passed
        exchange <- ExchangeReader.verify(
          LocalExchangeSource(exchangeDir),
          source,
          a("--expect-exchange-manifest-sha256").get,
          bounds,
          ticker
        )
        _ = LoadReport
          .banner(dryRun = true, exchange.scratchCandidate, exchange.dataScope)
          .drop(1)
          .foreach(say)
        _ = say(
          s"verified ${exchange.tables.size} tables, ${exchange.totalRows} rows, " +
            s"${exchange.totalStoredBytes} bytes in " +
            s"${Ticker.elapsedMs(started, ticker.nanos())} ms"
        )
        objects <- DirectoryObjectStore
          .create(outDir.resolve("s3"))
          .left
          .map(LoadFailure.refused("OUTPUT_DIRECTORY", _))
        _ <- Either.cond(
          !Files.exists(outDir.resolve("local-state")),
          (),
          LoadFailure.refused("OUTPUT_DIRECTORY", "the output directory is not empty")
        )
        items = InMemoryItemStore()
        stores = StateStores.over(items, InMemoryState.Tables, clock, ticker)
        vectors = Option.when(a.flags("--synthetic-vectors")) {
          val store = InMemoryVectors(
            VectorIndexKind.values.map(_ -> SyntheticVectors.spec).toMap,
            100,
            loadRunId,
            ticker
          )
          (store, VectorTarget(SyntheticVectors, store, store))
        }
        targets = LoadTargets(
          objects,
          dryRunLayout,
          stores.runLedger,
          stores.artifacts,
          stores.metrics,
          vectors.map(_._2),
          TargetsDescription
        )
        options = LoadOptions(
          loadRunId = loadRunId,
          codeRevision = a("--code-revision").get,
          treeState = a("--tree-state").getOrElse("dirty"),
          dryRun = true,
          sourceExportManifestUri = sourcePath.toUri.toString,
          paperAbstractFromWorkSummary = paperAbstract,
          csvGzip = a.flags("--csv-gzip"),
          maxCsvFileBytes = maxCsvFileBytes
        )
        result <- Loader(targets, options, clock, ticker, Retry.none).load(exchange)
      yield (result, objects, items, stores, vectors.map(_._1))

    outcome match
      case Left(f) =>
        f.kind match
          case FailureKind.VERIFICATION =>
            say(s"VERIFICATION FAILED ${f.shown}")
            say("nothing was written")
            VerificationFailed
          case FailureKind.BOUNDS | FailureKind.REFUSED =>
            say(s"REFUSED ${f.shown}")
            Refused
          case FailureKind.STEP =>
            say(s"LOAD FAILED ${f.shown}")
            LoadFailed
      case Right((result, objects, items, stores, vectors)) =>
        val report = result.report
        val text = LoadReport.text(report)
        val state = Vector.newBuilder[String]
        state ++= LoadReport.banner(true, report.scratchCandidate, report.dataScope)
        state += "LOCAL STATE OF THE DRY RUN (in-memory fakes, dumped here; not AWS resources)"
        InMemoryState.Tables.productIterator
          .zip(InMemoryState.Tables.productElementNames)
          .foreach((table, name) => state += s"  items $name ${items.count(table.toString)}")
        vectors.foreach { v =>
          VectorIndexKind.values.foreach(k => state += s"  vectors ${k.indexName} ${v.count(k)}")
        }
        if vectors.isEmpty then state += "  vectors: none (no vector source; NOT_EMBEDDED_PHASE_8)"
        state += s"  objects in the local mirror ${objects.objectCount}, bytes ${objects.totalBytes}"
        state += s"  wall time ${result.elapsedMs} ms (load), " +
          s"${Ticker.elapsedMs(started, ticker.nanos())} ms (with verification)"
        state += s"  JVM max heap ${Runtime.getRuntime.maxMemory()} bytes, " +
          s"peak heap pools $peakHeapBytes bytes"
        val ledger = report.steps.flatMap { s =>
          stores.runLedger.get(report.loadRunId, s.step, s.loadKey).toOption.flatten
        }
        val registry = stores.artifacts.byRun(report.loadRunId).getOrElse(Vector.empty)
        try
          val local = Files.createDirectories(
            Paths.get(a("--out").get).toAbsolutePath.normalize().resolve("local-state")
          )
          def lines(name: String, ls: Vector[String]): Unit =
            Files.write(local.resolve(name), ls.map(_ + "\n").mkString.getBytes(UTF_8))
          lines("run-ledger.jsonl", ledger.flatMap(Wire.encode(_).toOption))
          lines("artifact-registry.jsonl", registry.flatMap(Wire.encode(_).toOption))
          lines("dry-run-summary.txt", state.result() ++ Vector("") ++ text.split('\n').toVector)
        catch
          case NonFatal(e) => say(s"local state could not be dumped (${e.getClass.getSimpleName})")
        text.split('\n').foreach(say)
        state.result().drop(3).foreach(say)
        say(
          s"artifact registry records of this run ${registry.size}, ledger entries ${ledger.size}"
        )
        if report.outcome == LoadReport.Completed then
          say("DRY RUN COMPLETED")
          Ok
        else
          say("DRY RUN COMPLETED WITH FAILED STEPS")
          LoadFailed

  // ---------------------------------------------------------------- live mode

  /** The hosts a live load may talk to: the S3 host of every layout bucket it reads or writes,
    * DynamoDB, and the Neptune endpoint. The transport refuses every other host.
    */
  def liveHosts(cfg: ScholarChainConfig, neptune: java.net.URI): Set[String] =
    val region = cfg.application.region
    val buckets = cfg.storage.layout.toVector
      .flatMap(l => Vector(l.curated, l.graph, l.semanticContext, l.reports))
      .map(_.bucket)
      .distinct
    buckets.map(b => S3Endpoints(region).bucketUri(b, "list-type=2").getHost).toSet ++
      Set(DynamoClient.endpointFor(region).getHost, neptune.getHost)

  /** What a live load's stores are, from the configuration it was composed with (no ARN, no
    * credential). It is copied into the run manifest and the report as `targets`.
    */
  def liveTargetsDescription(cfg: ScholarChainConfig, cluster: String): String =
    val buckets = cfg.storage.layout.toVector
      .flatMap(l => Vector(l.curated, l.graph, l.semanticContext, l.reports))
      .map(_.bucket)
      .distinct
      .mkString(",")
    val tables = cfg.dynamoTables.fold("-")(t =>
      s"${t.runLedger},${t.artifactRegistry},${t.researcherMetrics}"
    )
    s"LIVE (dryRun=false) region ${cfg.application.region}: S3 $buckets; DynamoDB $tables; " +
      s"Neptune bulk loader $cluster (IAM auth); S3 Vectors NOT WRITTEN (not embedded)"

  /** Everything the gates of a live load established. */
  private final case class LiveGates(
      cfg: ScholarChainConfig,
      settings: BulkLoadSettings,
      layout: S3Layout,
      endpoint: java.net.URI,
      authorizedBy: String,
      treeState: String,
      polling: BulkLoadPolling,
      resume: BulkLoadResume,
      credentials: AwsCredentialsProvider,
      maxRequests: Long
  )

  /** THE GATES of a live load, in order; the first one that does not hold refuses. It reads the two
    * small local files it is given and asks the injected environment; it never reads the exchange,
    * sends a request to a store or writes anything. Its LAST step asks the credentials provider,
    * which (the core chain, with no credentials in the process environment) may call the container
    * credentials endpoint: the only network use of a gate.
    */
  private def liveGates(
      a: Arguments,
      clock: Clock,
      environment: LiveEnvironment
  ): Either[LoadFailure, LiveGates] =
    def refuse(code: String, detail: String): Left[LoadFailure, Nothing] =
      Left(LoadFailure.refused(code, detail))
    def small(name: String, code: String, max: Int): Either[LoadFailure, Array[Byte]] =
      a(name) match
        case None       => refuse(code, s"$name is required for a live load")
        case Some(path) =>
          try
            val p = Paths.get(path)
            if !Files.isRegularFile(p) || Files.size(p) > max.toLong then
              refuse(code, s"$name does not name a regular file within the size bound")
            else Right(Files.readAllBytes(p))
          catch case NonFatal(e) => refuse(code, s"$name: ${e.getClass.getSimpleName}")
    for
      _ <- Either.cond(
        !a.flags("--synthetic-vectors"),
        (),
        LoadFailure.refused(
          "SYNTHETIC_VECTORS_DRY_RUN_ONLY",
          "--synthetic-vectors is for dry runs: a live load never writes SYNTHETIC-TEST-ONLY " +
            "vectors (its vector stage is recorded as not embedded)"
        )
      )
      _ <- Either.cond(
        environment.variable(LiveEnableVariable).contains(LiveEnableValue),
        (),
        LoadFailure.refused(
          "LIVE_LOAD_NOT_ENABLED",
          s"the environment variable $LiveEnableVariable is not '$LiveEnableValue'"
        )
      )
      configBytes <- small("--config", "LIVE_CONFIG_MISSING", 1024 * 1024)
      cfg <- ConfigLoader
        .loadRequiring(
          ConfigLoader.Sources(baseFile =
            Some(a("--config").getOrElse("") -> new String(configBytes, UTF_8))
          ),
          Set(
            ConfigSection.S3_LAYOUT,
            ConfigSection.DYNAMO_TABLES,
            ConfigSection.NEPTUNE_RUNTIME,
            ConfigSection.NEPTUNE_BULK_LOAD
          )
        )
        .left
        .map(errors =>
          LoadFailure.refused(
            "LIVE_CONFIG_INVALID",
            errors.take(8).map(e => s"${LoadText.shown(e.path, 64)} ${e.code}").mkString(", ")
          )
        )
      _ <- Either.cond(
        cfg.neptune.iamAuth.contains(true),
        (),
        LoadFailure.refused(
          "LIVE_NEPTUNE_IAM_AUTH_REQUIRED",
          "neptune.iamAuth must be true: a live load never sends unsigned loader requests"
        )
      )
      settings <- BulkLoadSettings
        .fromConfig(cfg)
        .left
        .map(LoadFailure.refused("LIVE_BULK_LOAD_SETTINGS", _))
      layout <- StorageFactory.layout(cfg).left.map(LoadFailure.refused("LIVE_CONFIG_INVALID", _))
      endpoint <- OpenCypherClient
        .endpointFor(cfg.neptune.endpoint, cfg.neptune.port)
        .left
        .map(LoadFailure.refused("LIVE_CONFIG_INVALID", _))
      authorization <- small(
        "--live-authorization",
        "LIVE_AUTHORIZATION_MISSING",
        LiveAuthorization.MaxBytes
      )
      authorizedBy <- LiveAuthorization
        .check(
          authorization,
          cfg,
          a("--expect-exchange-manifest-sha256").getOrElse(""),
          clock.now()
        )
        .left
        .map((code, detail) => LoadFailure.refused(code, detail))
      _ <- neptuneServiceHost(cfg.neptune.endpoint).left
        .map(LoadFailure.refused("LIVE_NEPTUNE_HOST", _))
      _ <- a("--max-duration-ms").toRight(
        LoadFailure.refused(
          "LIVE_MAX_DURATION_REQUIRED",
          "--max-duration-ms must be stated explicitly for a live load (no default applies)"
        )
      )
      maxRequests <- a("--max-requests")
        .toRight(
          LoadFailure.refused(
            "LIVE_MAX_REQUESTS_REQUIRED",
            "--max-requests must be stated explicitly for a live load (no default applies)"
          )
        )
        .flatMap(s =>
          s.toLongOption
            .filter(_ > 0)
            .toRight(
              LoadFailure
                .refused("LIVE_MAX_REQUESTS_REQUIRED", "--max-requests must be a positive number")
            )
        )
      treeState <- a("--tree-state").toRight(
        LoadFailure.refused(
          "LIVE_TREE_STATE_REQUIRED",
          "--tree-state clean|dirty must be stated explicitly for a live load"
        )
      )
      polling <- (
        for
          polls <- positive(a, "--bulk-load-max-polls", BulkLoadPolling().maxPolls.toLong)
          interval <- positive(a, "--bulk-load-poll-interval-ms", BulkLoadPolling().intervalMs)
          checked <- BulkLoadPolling.check(
            BulkLoadPolling(math.min(polls, Int.MaxValue.toLong).toInt, interval)
          )
        yield checked
      ).left.map(LoadFailure.refused("BAD_POLLING", _))
      resume <- (
        a("--adopt-load-id"),
        a.flags("--confirm-no-loader-job-started"),
        a.flags("--resubmit-bulk-load")
      ) match
        case (None, false, false)     => Right(BulkLoadResume.Automatic)
        case (Some(id), false, false) => Right(BulkLoadResume.Adopt(id))
        case (None, true, false)      => Right(BulkLoadResume.ConfirmNoJobStarted)
        case (None, false, true)      => Right(BulkLoadResume.Resubmit)
        case _ => refuse("BAD_RESUME_OPTION", "at most one resume option may be given")
      credentials = environment.credentials()
      _ <- credentials
        .credentials()
        .left
        .map(_ =>
          LoadFailure.refused(
            "LIVE_CREDENTIALS_UNAVAILABLE",
            "the credentials provider (process environment, then the container endpoint) has " +
              "no credentials"
          )
        )
    yield LiveGates(
      cfg,
      settings,
      layout,
      endpoint,
      authorizedBy,
      treeState,
      polling,
      resume,
      credentials,
      maxRequests
    )

  private def live(
      a: Arguments,
      out: PrintStream,
      clock: Clock,
      ticker: Ticker,
      loadRunId: RunId,
      maxCsvFileBytes: Long,
      bounds: LoadBounds,
      paperAbstract: Boolean,
      environment: LiveEnvironment
  ): Int =
    def say(line: String): Unit = out.println(line)
    val started = ticker.nanos()
    liveGates(a, clock, environment) match
      case Left(f) =>
        say("*** LIVE LOAD REFUSED: a gate is not passed; nothing was read, sent or written ***")
        say(s"REFUSED ${f.shown}")
        Refused
      case Right(g) =>
        val cluster = s"${g.endpoint.getHost}:${g.endpoint.getPort}"
        val description = liveTargetsDescription(g.cfg, cluster)
        say("*** LIVE LOAD (dryRun = false): every gate is passed; the stores WILL be written ***")
        say(s"loadRunId ${loadRunId.value}")
        say(s"authorized by ${LoadText.bounded(g.authorizedBy, 80)}")
        say(s"targets $description")
        say(
          s"runtime bounds: at most ${g.maxRequests} requests, ${bounds.maxDurationMs} ms, " +
            s"${g.polling.maxPolls} status polls ${g.polling.intervalMs} ms apart"
        )
        // built now, used only after verification: every store request goes through the cap
        val cap = RequestCap(environment.transport(liveHosts(g.cfg, g.endpoint)), g.maxRequests)
        val outDir = Paths.get(a("--out").getOrElse("")).toAbsolutePath.normalize()
        val sourcePath =
          Paths.get(a("--source-export-manifest").getOrElse("")).toAbsolutePath.normalize()
        val sourceBytes: Either[LoadFailure, Array[Byte]] =
          try
            if !Files.isRegularFile(sourcePath) ||
              Files.size(sourcePath) > LoadExchangeManifest.MaxManifestBytes.toLong
            then
              Left(
                LoadFailure
                  .refused("SOURCE_MANIFEST_UNREADABLE", "not a regular file within the bound")
              )
            else Right(Files.readAllBytes(sourcePath))
          catch
            case NonFatal(e) =>
              Left(LoadFailure.refused("SOURCE_MANIFEST_UNREADABLE", e.getClass.getSimpleName))
        val outcome =
          for
            source <- sourceBytes
            // verification reads local files only; nothing is sent before it has passed
            exchange <- ExchangeReader.verify(
              LocalExchangeSource(Paths.get(a("--exchange-dir").getOrElse(""))),
              source,
              a("--expect-exchange-manifest-sha256").getOrElse(""),
              bounds,
              ticker
            )
            _ = LoadReport
              .banner(dryRun = false, exchange.scratchCandidate, exchange.dataScope)
              .drop(1)
              .foreach(say)
            // the local output directory receives copies only; it must be new or empty
            _ <- DirectoryObjectStore
              .create(outDir)
              .left
              .map(LoadFailure.refused("OUTPUT_DIRECTORY", _))
            rt = StorageRuntime(
              cap,
              clock,
              ticker,
              environment.sleeper,
              environment.jitter,
              RetryPolicy.Default,
              Duration.ofSeconds(30)
            )
            composed <- (
              for
                objects <- StorageFactory.objectStore(g.cfg, g.credentials, rt)
                stores <- StorageFactory.stateStores(g.cfg, g.credentials, rt)
                bulk <- StorageFactory.bulkLoader(g.cfg, g.credentials, rt)
                graph <- StorageFactory.graph(g.cfg, g.credentials, rt, expansionBudget = 1)
              yield (objects, stores, bulk, graph)
            ).left.map(LoadFailure.refused("LIVE_COMPOSITION_FAILED", _))
            (objects, stores, bulk, graph) = composed
            targets = LoadTargets(
              objects,
              g.layout,
              stores.runLedger,
              stores.artifacts,
              stores.metrics,
              None, // no vector target in a live load: nothing is embedded
              description
            )
            options = LoadOptions(
              loadRunId = loadRunId,
              codeRevision = a("--code-revision").getOrElse(""),
              treeState = g.treeState,
              dryRun = false,
              sourceExportManifestUri = sourcePath.toUri.toString,
              paperAbstractFromWorkSummary = paperAbstract,
              csvGzip = a.flags("--csv-gzip"),
              maxCsvFileBytes = maxCsvFileBytes,
              bulkLoad = g.settings,
              live = Some(
                LiveLoad(
                  bulk,
                  () => graph.graphRun(),
                  cluster,
                  environment.sleeper,
                  environment.writer(),
                  g.polling,
                  g.resume
                )
              )
            )
            result <- Loader(targets, options, clock, ticker, Retry.none).load(exchange)
          yield result

        outcome match
          case Left(f) =>
            f.kind match
              case FailureKind.VERIFICATION =>
                say(s"VERIFICATION FAILED ${f.shown}")
                say("nothing was written")
                VerificationFailed
              case FailureKind.BOUNDS | FailureKind.REFUSED =>
                say(s"REFUSED ${f.shown}")
                Refused
              case FailureKind.STEP =>
                say(s"LIVE LOAD FAILED ${f.shown}")
                say("the stores hold what the steps before the failure wrote (see the run ledger)")
                say(s"requests asked for ${cap.requests} (cap ${g.maxRequests})")
                say(
                  "to resume: load again with fresh credentials (same or a new --load-run-id); " +
                    "steps that succeeded are skipped, the bulk load is never submitted twice"
                )
                LoadFailed
          case Right(result) =>
            val report = result.report
            val text = LoadReport.text(report)
            try
              val local = Files.createDirectories(outDir.resolve("live-state"))
              Files.write(local.resolve("load-report.txt"), text.getBytes(UTF_8))
              Wire.encode(report).foreach { line =>
                Files.write(local.resolve("load-report.json"), (line + "\n").getBytes(UTF_8))
              }
              val prefixes = S3Area.values.toVector.map { area =>
                s"${area.toString} s3://${g.layout.location(area).bucket}/" +
                  g.layout.runPrefix(area, report.loadRunId)
              }
              val lines = Vector(
                "run-scoped prefixes this load run may have written under; nothing is deleted " +
                  "by the loader: cleanup is a human action by these prefixes and the run id"
              ) ++ prefixes ++ report.bulkLoad.toVector.map(b => s"journal ${b.journalPrefixUri}")
              Files.write(
                local.resolve("written-prefixes.txt"),
                lines.map(_ + "\n").mkString.getBytes(UTF_8)
              )
            catch
              case NonFatal(e) =>
                say(s"the local copy could not be written (${e.getClass.getSimpleName})")
            text.split('\n').foreach(say)
            say(s"wall time ${Ticker.elapsedMs(started, ticker.nanos())} ms")
            say(s"requests asked for ${cap.requests} (cap ${g.maxRequests})")
            if report.outcome == LoadReport.Completed then
              say("LIVE LOAD COMPLETED")
              Ok
            else
              say("LIVE LOAD COMPLETED WITH FAILED STEPS")
              LoadFailed
