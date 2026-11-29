package scholarchain.storage.neptune

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.aws.{AwsErrors, HttpRequest}
import scholarchain.core.config.ScholarChainConfig
import scholarchain.core.enums.DataScope
import scholarchain.core.id.{Hashing, RunId}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.port.{ObjectKey, PortError}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.time.WindowKey
import scholarchain.core.validation.{FindingCode, ValidationFinding}
import scholarchain.storage.aws.{AwsHttp, JsonBodies, ProviderErrors, Retry}

/** The parameters of a Neptune loader request that come from configuration. Each is optional: a dry
  * run has no configuration, and the request it writes then holds a PLACEHOLDER for the missing
  * value (`<UNSET:...>`), which no loader would accept.
  *
  *   - `sourcePrefix`: `neptune.bulkLoadS3Prefix` (`s3://<bucket>/<prefix>/`), which MUST be the
  *     location of the `graph/` area of the S3 layout, because the loader writes the CSV files
  *     there and the request has to point at them ([[BulkLoadSettings.fromConfig]] checks it);
  *   - `iamRoleArn`: `neptune.loaderRoleArn`; `region`: `application.region`.
  */
final case class BulkLoadSettings(
    sourcePrefix: Option[String],
    iamRoleArn: Option[String],
    region: Option[String]
):
  def complete: Boolean = sourcePrefix.nonEmpty && iamRoleArn.nonEmpty && region.nonEmpty

object BulkLoadSettings:
  val Placeholders: BulkLoadSettings = BulkLoadSettings(None, None, None)

  /** The settings of a configured deployment. Left unless `neptune.bulkLoadS3Prefix` and
    * `neptune.loaderRoleArn` are configured and the prefix is exactly the `graph` area of
    * `storage.layout`.
    */
  def fromConfig(cfg: ScholarChainConfig): Either[String, BulkLoadSettings] =
    for
      prefix <- cfg.neptune.bulkLoadS3Prefix.toRight("neptune.bulkLoadS3Prefix is not configured")
      role <- cfg.neptune.loaderRoleArn.toRight("neptune.loaderRoleArn is not configured")
      layout <- cfg.storage.layout.toRight("scholarchain.storage.layout is not configured")
      graphArea = s"s3://${layout.graph.bucket}/${layout.graph.prefix}"
      _ <- Either.cond(
        prefix == graphArea,
        (),
        "neptune.bulkLoadS3Prefix must be the graph area of storage.layout (bucket and prefix)"
      )
      _ <- Either.cond(role.startsWith("arn:"), (), "neptune.loaderRoleArn is not an ARN")
    yield BulkLoadSettings(Some(prefix), Some(role), Some(cfg.application.region))

/** The body of `POST /loader` (FACT-SHEET section 1, page NL).
  *
  * CHOICES
  *   - `format` `csv` (the Gremlin load format; see [[GremlinCsv]]);
  *   - `failOnError` `TRUE`: the first bad row stops the load. The files were validated before they
  *     were written, so an error means the cluster and the files disagree, which must not be
  *     papered over;
  *   - `updateSingleCardinalityProperties` `FALSE`: within one load no `~id` occurs twice
  *     (validated), so the loader never has to replace a value it wrote itself. When the cluster
  *     ALREADY holds an element with the same `~id` (an earlier load), `FALSE` means the loader may
  *     reject the row but never silently REPLACES a stored value. That is the create-only rule of
  *     every other store of this module, and it keeps "one served graph per cluster" a human
  *     decision. `TRUE` would make a reload overwrite silently. What the loader actually does for
  *     an existing ID in the Gremlin format is NOT documented: reload idempotency is UNVERIFIED;
  *   - `queueRequest` `FALSE`: a load requested while another runs is refused, not queued;
  *   - `parallelism` `MEDIUM`: a sample-sized load does not need every core of the writer;
  *   - `mode` is not sent (the service default `AUTO`).
  *
  * DOCUMENTED REQUEST FIELDS AND DEFAULTS (loader reference, read 2026-11-28): `source`, `format`,
  * `iamRoleArn`, `region`, `mode` (default `AUTO`), `failOnError` (default `"TRUE"`), `parallelism`
  * (default `HIGH`), `updateSingleCardinalityProperties` (default `"FALSE"`), `queueRequest`
  * (default `"FALSE"`). So this request states three defaults explicitly and deviates from one
  * (`parallelism`). What the loader does with a Gremlin `~id` that ALREADY EXISTS in the cluster is
  * NOT documented on the pages read; that is why a load that succeeded is never submitted again
  * (`load.Loader`, LIVE LOAD) and a resubmission after a failure is a human decision.
  */
object LoaderRequest:
  val Format = "csv"
  val FailOnError = "TRUE"
  val UpdateSingleCardinalityProperties = "FALSE"
  val QueueRequest = "FALSE"
  val Parallelism = "MEDIUM"

  def placeholder(configKey: String): String = s"<UNSET:$configKey>"

  /** The S3 location of the CSV files of one load: the configured prefix + the load path. */
  def source(settings: BulkLoadSettings, loadPath: String): String =
    settings.sourcePrefix.getOrElse(placeholder("neptune.bulkLoadS3Prefix")) + loadPath

  /** The request body, keys in a fixed order (the bytes are part of the bulk-load manifest). */
  def json(settings: BulkLoadSettings, loadPath: String): ujson.Obj =
    ujson.Obj(
      "source" -> source(settings, loadPath),
      "format" -> Format,
      "iamRoleArn" -> settings.iamRoleArn.getOrElse(placeholder("neptune.loaderRoleArn")),
      "region" -> settings.region.getOrElse(placeholder("application.region")),
      "failOnError" -> FailOnError,
      "parallelism" -> Parallelism,
      "updateSingleCardinalityProperties" -> UpdateSingleCardinalityProperties,
      "queueRequest" -> QueueRequest
    )

  val RequiredKeys: Vector[String] = Vector("source", "format", "iamRoleArn", "region")

/** One CSV file of a bulk load: its key relative to the load's CSV prefix, the label and kind of
  * its rows, and the size and SHA-256 of the STORED bytes.
  */
final case class BulkLoadFile(
    key: String,
    kind: String,
    label: String,
    rows: Long,
    sizeBytes: Long,
    sha256Hex: String,
    gzip: Boolean
)

object BulkLoadFile:
  given ScholarJson.ReadWriter[BulkLoadFile] = ScholarJson.macroRW

/** Rows, files and bytes of one label (a label without rows has no file and is listed with 0). */
final case class BulkLoadLabelTotal(
    kind: String,
    label: String,
    rows: Long,
    files: Int,
    sizeBytes: Long,
    maxRecordBytes: Int,
    emptyStringValues: Long,
    valuesWithBackslash: Long,
    valuesWithSemicolon: Long,
    valuesWithLineBreak: Long,
    valuesWithNonAscii: Long
)

object BulkLoadLabelTotal:
  given ScholarJson.ReadWriter[BulkLoadLabelTotal] = ScholarJson.macroRW

/** One named validation check as recorded in the manifest. */
final case class BulkLoadCheck(
    name: String,
    severity: String,
    examined: Long,
    violations: Long
)

object BulkLoadCheck:
  given ScholarJson.ReadWriter[BulkLoadCheck] = ScholarJson.macroRW

/** What the graph stage saw in the mention tables (the source of RESOLVES_TO): RESOLVED rows (each
  * is one `MentionResolution` vertex and one RESOLVES_TO edge), UNRESOLVED rows (no element), and
  * the `mention_decision_link` rows, which are counted and checked but never loaded (DERIVED_FROM
  * is not built).
  */
final case class MentionResolutionCounts(
    resolved: Long,
    unresolved: Long,
    decisionLinkRows: Long,
    decisionLinkRowsJoined: Long
)

object MentionResolutionCounts:
  given ScholarJson.ReadWriter[MentionResolutionCounts] = ScholarJson.macroRW

/** The manifest of ONE prepared Neptune bulk load (`neptune-bulk-load-manifest-v1`; storage-local:
  * only the storage loader writes and reads it).
  *
  *   - `dryRun`, `scratchCandidate`, `dataScope`: stated first and carried unchanged; a manifest
  *     prepared from a scratch candidate says so;
  *   - `loadStatus` is always `PREPARED_NOT_SUBMITTED`: this record describes FILES and is written
  *     once, BEFORE any submission; it never says that a cluster loaded them. What happened to the
  *     files afterwards (a LIVE load only) is the SUBMISSION JOURNAL ([[BulkLoadTransition]]), an
  *     append-only series of records next to this manifest, summarised in the load report.
  *     `reloadIdempotency` is always `UNVERIFIED` (see [[LoaderRequest]]);
  *   - `mentionResolution` (optional, additive; always written by the loader) and
  *     `edgeLabelsNotBuilt` (`DERIVED_FROM`: the explicit gap of the graph model);
  *   - `bulkLoadId`: `neptune-bulk-load:v1:<sha256>` over the source export run, the exchange
  *     manifest hash and the (key, sha256) of every file, so it names exactly these bytes;
  *   - `readSideStatus` is always `openCypher templates UNVERIFIED against Neptune`: the queries
  *     that would read this graph have never been evaluated by a Cypher engine;
  *   - `graphRunId`: the identifier of the graph CONTENT (the `GraphRun` vertex;
  *     `NeptuneGraphModel.graphContentRunId` of the export run and the exchange manifest hash), the
  *     same for every load of this exchange; `loadRunId`: the load run that prepared THESE files;
  *     `sourceExportRunId` / `sourceExportManifestSha256` and `exchangeRunId` /
  *     `exchangeManifestSha256`: what the files were built from;
  *   - `csvPrefixUri`: the `s3://` prefix under which ALL files of the load, and nothing else, lie
  *     (the loader loads every object under its `source`); `files` with keys relative to it;
  *   - `totals` per label, `checks` of the validation that preceded the write, and the counters of
  *     the derived PUBLISHED_IN relationship;
  *   - `loaderRequestJson`: the exact body to POST to `/loader`; `loaderRequestComplete` is false
  *     when it holds placeholders.
  */
final case class NeptuneBulkLoadManifest(
    dryRun: Boolean,
    scratchCandidate: Boolean,
    dataScope: DataScope,
    loadStatus: String,
    reloadIdempotency: String,
    readSideStatus: String,
    bulkLoadId: String,
    graphRunId: RunId,
    loadRunId: RunId,
    sourceExportRunId: RunId,
    sourceExportManifestSha256: String,
    exchangeRunId: RunId,
    exchangeManifestSha256: String,
    policyVersion: String,
    windows: Vector[WindowKey],
    csvDialect: String,
    csvPrefixUri: String,
    files: Vector[BulkLoadFile],
    totals: Vector[BulkLoadLabelTotal],
    checks: Vector[BulkLoadCheck],
    worksWithVenueId: Long,
    worksWithoutVenueId: Long,
    worksWithVenueIdButNoVenueRow: Long,
    loaderRequestJson: String,
    loaderRequestComplete: Boolean,
    provenance: Provenance,
    mentionResolution: Option[MentionResolutionCounts] = None,
    edgeLabelsNotBuilt: Vector[String] = Vector.empty
):
  def totalRows: Long = files.map(_.rows).sum
  def totalBytes: Long = files.map(_.sizeBytes).sum

object NeptuneBulkLoadManifest:
  val Schema: SchemaVersion = SchemaVersion
    .parse("neptune-bulk-load-manifest-v1")
    .fold(e => throw IllegalStateException(e), identity)
  val FileName = "neptune-bulk-load-manifest.json"
  val PreparedNotSubmitted = "PREPARED_NOT_SUBMITTED"
  val Unverified = "UNVERIFIED"
  val ReadSideUnverified = "openCypher templates UNVERIFIED against Neptune"
  val IdPrefix = "neptune-bulk-load:v1:"

  /** A loader job ID as this module accepts one anywhere (the client's grammar). */
  def isLoaderJobId(s: String): Boolean = NeptuneBulkLoadClient.isLoadId(s)

  given rw: ScholarJson.ReadWriter[NeptuneBulkLoadManifest] = ScholarJson.macroRW

  /** The deterministic ID of a load: its sources and the exact bytes of its files. */
  def idOf(
      sourceExportRunId: RunId,
      exchangeManifestSha256: String,
      files: Vector[BulkLoadFile]
  ): String =
    IdPrefix + Hashing.digest(
      "neptune-bulk-load",
      (Vector(sourceExportRunId.value, exchangeManifestSha256) ++
        files.sortBy(_.key).flatMap(f => Vector(f.key, f.sha256Hex)))*
    )

  private def bad(field: String, detail: String): ValidationFinding =
    ValidationFinding.of(FindingCode.INVARIANT_VIOLATED, field, detail)

  def validate(m: NeptuneBulkLoadManifest): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if m.loadStatus != PreparedNotSubmitted then
      b += bad("loadStatus", s"must be $PreparedNotSubmitted")
    if m.reloadIdempotency != Unverified then b += bad("reloadIdempotency", s"must be $Unverified")
    if m.readSideStatus != ReadSideUnverified then
      b += bad("readSideStatus", s"must be '$ReadSideUnverified'")
    if m.loadRunId == m.sourceExportRunId || m.loadRunId == m.exchangeRunId then
      b += bad("loadRunId", "a load run is neither the export run nor the converter run")
    if Hashing.isHex64(m.exchangeManifestSha256) && m.graphRunId !=
        NeptuneGraphModel.graphContentRunId(m.sourceExportRunId, m.exchangeManifestSha256)
    then b += bad("graphRunId", "!= the content ID of the export run and exchange manifest")
    if !Hashing.isHex64(m.sourceExportManifestSha256) || !Hashing.isHex64(m.exchangeManifestSha256)
    then b += bad("exchangeManifestSha256", "manifest hashes are 64 lowercase hex")
    if m.bulkLoadId != idOf(m.sourceExportRunId, m.exchangeManifestSha256, m.files) then
      b += bad("bulkLoadId", "!= the ID derived from the sources and files")
    if !m.csvPrefixUri.startsWith("s3://") || !m.csvPrefixUri.endsWith("/") then
      b += bad("csvPrefixUri", "must be s3://<bucket>/<prefix>/")
    if m.files.map(_.key).distinct.size != m.files.size then b += bad("files", "duplicate key")
    m.files.zipWithIndex.foreach { (f, i) =>
      if ObjectKey.checkKey(f.key).isLeft || f.key.contains("/") then
        b += bad(s"files[$i].key", "must be one key segment under the CSV prefix")
      if f.kind != "vertex" && f.kind != "edge" then b += bad(s"files[$i].kind", "vertex | edge")
      if f.rows < 1 || f.sizeBytes < 1 then b += bad(s"files[$i]", "a file has rows and bytes")
      if !Hashing.isHex64(f.sha256Hex) then b += bad(s"files[$i].sha256Hex", "not 64 hex")
    }
    val byLabel = m.files.groupBy(f => (f.kind, f.label))
    m.totals.zipWithIndex.foreach { (t, i) =>
      val fs = byLabel.getOrElse((t.kind, t.label), Vector.empty)
      if t.rows != fs.map(_.rows).sum || t.files != fs.size || t.sizeBytes != fs
          .map(_.sizeBytes)
          .sum
      then b += bad(s"totals[$i]", "!= the sum of the label's files")
    }
    if byLabel.keySet.exists(k => !m.totals.exists(t => (t.kind, t.label) == k)) then
      b += bad("totals", "a label with files has no total")
    if m.checks.exists(c => c.severity == "FAIL" && c.violations > 0) then
      b += bad("checks", "a manifest is written only for a graph whose FAIL checks all pass")
    val request =
      try Some(ujson.read(m.loaderRequestJson)).collect { case o: ujson.Obj => o }
      catch case scala.util.control.NonFatal(_) => None
    request match
      case None    => b += bad("loaderRequestJson", "is not a JSON object")
      case Some(o) =>
        if !LoaderRequest.RequiredKeys.forall(k => o.value.get(k).exists(_.strOpt.nonEmpty)) then
          b += bad("loaderRequestJson", "lacks a required key")
        val placeholders = o.value.values.exists(_.strOpt.exists(_.contains("<UNSET:")))
        if placeholders == m.loaderRequestComplete then
          b += bad("loaderRequestComplete", "true iff the request holds no placeholder")
    if m.provenance.runId != m.loadRunId then b += bad("provenance.runId", "must be loadRunId")
    if !m.provenance.inputRunIds.contains(m.sourceExportRunId) then
      b += bad("provenance.inputRunIds", "must contain sourceExportRunId")
    b ++= Provenance.validate(m.provenance, "provenance")
    b.result()

  given codec: RecordCodec[NeptuneBulkLoadManifest] = RecordCodec(Schema, rw, validate)

/** The state of a bulk-load job as this client reports it. */
enum BulkLoadState:
  case QUEUED, IN_PROGRESS, COMPLETED, FAILED, CANCELLED, UNKNOWN

  def terminal: Boolean = this != QUEUED && this != IN_PROGRESS && this != UNKNOWN

/** One error of a load job: the loader's error code, the file and the record number. The loader's
  * free-text message is never copied.
  */
final case class BulkLoadError(errorCode: String, fileName: Option[String], recordNum: Option[Long])

/** The status of one load job. `status` is the loader's own status word (sanitised). */
final case class BulkLoadStatus(
    loadId: String,
    state: BulkLoadState,
    status: String,
    totalRecords: Option[Long],
    totalDuplicates: Option[Long],
    parsingErrors: Option[Long],
    insertErrors: Option[Long],
    errors: Vector[BulkLoadError]
)

/** The WRITE-side client of the Neptune bulk loader: `POST /loader` and `GET /loader/<loadId>`
  * (FACT-SHEET section 1, pages NL / NS), SigV4 for service `neptune-db` when IAM database
  * authentication is on.
  *
  * NEVER INVOKED AGAINST AWS SO FAR. It is the [[BulkLoader]] of the LIVE load path (`load.Loader`,
  * step `storage.load.neptune-submit`), which exists but is gated and has only ever run against the
  * in-process emulator; a dry run never builds or calls it.
  *
  *   - It is built with its OWN [[AwsHttp]]: credentials that may start a loader job
  *     (`neptune-db:StartLoaderJob`, `GetLoaderJobStatus`) are separate from the read-only
  *     credentials of [[OpenCypherClient]]; neither client can use the other's.
  *   - `start` is sent ONCE and never retried: a repeated POST could start a second job. A
  *     transport failure therefore leaves the outcome unknown; the caller checks the cluster (`GET
  *     /loader`) before any new attempt.
  *   - `status` is a read and is retried on throttling, 5xx and timeouts (bounded).
  *   - Replies are untrusted: only a load ID, status words and error codes of a fixed grammar,
  *     numbers and file names of the object-key grammar are taken from them.
  *
  * UNVERIFIED (not on the fact sheet, which confirms `loadId`, the status endpoint, the error
  * fields `errorCode` / `fileName` / `recordNum` and the `totalDuplicates` counter): the envelope
  * `{"status": ..., "payload": {...}}`, the `overallStatus` object and its other counters, the
  * `details` / `errors` query parameters, and the list of status words in [[stateOf]].
  */
final class NeptuneBulkLoadClient(http: AwsHttp, endpoint: URI, retry: Retry) extends BulkLoader:
  import NeptuneBulkLoadClient.*

  private val dep = "neptune-loader"
  private val base = endpoint.toString.stripSuffix("/")

  /** Starts a load with the request body of a manifest; Right = the loader's load ID. */
  def start(request: ujson.Obj): Either[PortError, String] =
    val missing =
      LoaderRequest.RequiredKeys.filterNot(k => request.value.get(k).exists(_.strOpt.nonEmpty))
    val unset = request.value.values.exists(_.strOpt.exists(_.contains("<UNSET:")))
    if missing.nonEmpty || unset then
      Left(PortError.Rejected("INCOMPLETE_LOADER_REQUEST", "the request lacks a configured value"))
    else
      val req = HttpRequest(
        "POST",
        URI(s"$base/loader"),
        Vector("content-type" -> "application/json"),
        ujson.write(request).getBytes(UTF_8)
      )
      http.send(req).flatMap { r =>
        if r.status != 200 then Left(ProviderErrors.jsonError(dep, r))
        else
          JsonBodies
            .parseObject(dep, r.body)
            .flatMap(o =>
              payload(o).flatMap(_.value.get("loadId")).flatMap(_.strOpt).filter(isLoadId) match
                case Some(id) => Right(id)
                case None     => Left(PortError.Malformed(s"$dep reply has no load ID"))
            )
      }

  def status(loadId: String): Either[PortError, BulkLoadStatus] =
    if !isLoadId(loadId) then Left(PortError.Rejected("INVALID_LOAD_ID", "not a loader job ID"))
    else
      val req = HttpRequest(
        "GET",
        URI(s"$base/loader/$loadId?details=true&errors=true"),
        Vector.empty,
        Array.emptyByteArray
      )
      retry.timed()(cap =>
        http.send(req, cap).flatMap { r =>
          if r.status != 200 then Left(ProviderErrors.jsonError(dep, r))
          else JsonBodies.parseObject(dep, r.body).flatMap(parseStatus(loadId, _))
        }
      )

  private def parseStatus(loadId: String, o: ujson.Obj): Either[PortError, BulkLoadStatus] =
    val overall =
      payload(o).flatMap(_.value.get("overallStatus")).collect { case x: ujson.Obj => x }
    overall.flatMap(_.value.get("status")).flatMap(_.strOpt).filter(isWord) match
      case None       => Left(PortError.Malformed(s"$dep status reply has no status word"))
      case Some(word) =>
        def count(name: String): Option[Long] =
          overall
            .flatMap(_.value.get(name))
            .flatMap(_.numOpt)
            .filter(n => n >= 0 && n.isWhole)
            .map(_.toLong)
        val logs = payload(o)
          .flatMap(_.value.get("errors"))
          .collect { case x: ujson.Obj => x }
          .flatMap(JsonBodies.array(_, "errorLogs"))
          .getOrElse(Vector.empty)
          .take(MaxErrors)
          .collect { case x: ujson.Obj => x }
        val errors = logs.flatMap { e =>
          e.value.get("errorCode").flatMap(_.strOpt).filter(isWord).map { code =>
            BulkLoadError(
              code,
              e.value.get("fileName").flatMap(_.strOpt).map(_.split('/').last).filter(isFileName),
              e.value
                .get("recordNum")
                .flatMap(_.numOpt)
                .filter(n => n >= 0 && n.isWhole)
                .map(_.toLong)
            )
          }
        }
        Right(
          BulkLoadStatus(
            loadId,
            stateOf(word),
            word,
            count("totalRecords"),
            count("totalDuplicates"),
            count("parsingErrors"),
            count("insertErrors"),
            errors
          )
        )

object NeptuneBulkLoadClient:
  val SigningService: String = OpenCypherClient.SigningService
  val MaxErrors = 50

  /** Loader error codes named on the fact sheet (page NS); any other code is reported as it is. */
  val KnownErrorCodes: Set[String] = Set(
    "PARSING_ERROR",
    "FROM_OR_TO_VERTEX_ARE_MISSING",
    "ID_ASSIGNED_TO_MULTIPLE_EDGES",
    "SINGLE_CARDINALITY_VIOLATION"
  )

  private def payload(o: ujson.Obj): Option[ujson.Obj] =
    o.value.get("payload").collect { case x: ujson.Obj => x }

  def isLoadId(s: String): Boolean =
    s.nonEmpty && s.length <= 64 && s.forall(c => (c < 128 && c.isLetterOrDigit) || c == '-')

  def isWord(s: String): Boolean = s.matches("[A-Z][A-Z0-9_]{0,95}") && AwsErrors.isTypeName(s)

  def isFileName(s: String): Boolean = ObjectKey.checkKey(s).isRight && !s.contains("/")

  /** The status words this client maps on purpose ([[stateOf]]). Any OTHER word beginning with
    * `LOAD_` is treated as a FAILED end (fail-safe: never a success, never "still running"); the
    * loader orchestration journals the raw word and says that it was not known.
    */
  val KnownStatusWords: Set[String] = Set(
    "LOAD_COMPLETED",
    "LOAD_IN_QUEUE",
    "LOAD_NOT_STARTED",
    "LOAD_IN_PROGRESS",
    "LOAD_CANCELLED_BY_USER",
    "LOAD_FAILED"
  )

  /** The state of a loader status word (the word list is UNVERIFIED; an unknown word is UNKNOWN,
    * never a success).
    */
  def stateOf(status: String): BulkLoadState = status match
    case "LOAD_COMPLETED"                                 => BulkLoadState.COMPLETED
    case "LOAD_IN_QUEUE" | "LOAD_NOT_STARTED"             => BulkLoadState.QUEUED
    case "LOAD_IN_PROGRESS"                               => BulkLoadState.IN_PROGRESS
    case "LOAD_CANCELLED_BY_USER"                         => BulkLoadState.CANCELLED
    case s if s == "LOAD_FAILED" || s.startsWith("LOAD_") => BulkLoadState.FAILED
    case _                                                => BulkLoadState.UNKNOWN
