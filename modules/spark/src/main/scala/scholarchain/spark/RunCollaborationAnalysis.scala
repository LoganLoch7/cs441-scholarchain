package scholarchain.spark

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import java.time.temporal.ChronoUnit

import scala.collection.mutable
import scala.util.Try
import scala.util.control.NonFatal

import org.apache.hadoop.fs.{FileSystem, Path}
import org.apache.spark.sql.SparkSession

import scholarchain.core.enums.{DataScope, ReconciliationStatus, SourceType}
import scholarchain.core.id.{FileSetSha256, Hashing, RunId}
import scholarchain.core.json.Wire
import scholarchain.core.model.{GraphEdgeV2, LabelPropagationAlgorithm}
import scholarchain.core.model.{LabelPropagationParameters, LogicalContentDigestV2}
import scholarchain.core.model.{PairReconciliation, SparkRunParameters, UpstreamSchemas}
import scholarchain.core.provenance.{DatasetInput, DatasetInputChecksum, RunManifest}
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.time.{TimeWindow, WindowInclusionRule, WindowSpec}
import scholarchain.spark.io.{DblpRoute, InputKind, InputPaths, Inputs}
import scholarchain.spark.jobs.{InputDefect, Paths, RunScope, Upstream}
import scholarchain.spark.metrics.RunMetrics
import scholarchain.spark.output.{Checksums, Export, ListedFile, ListingBudget, TableSpec, Tables}
import scholarchain.spark.output.{ConsumerHandoff, HandoffDeclarations, ViolationCodeCount}

/** Entry point of one Phase 6 Spark run. It runs locally by default; it runs on EMR Serverless only
  * with an explicit `--deployment emr-serverless` (D8 amendment A1, bounded EMR validation only).
  * Nothing here launches, sizes or submits a cluster or job:
  *
  * {{{
  * RunCollaborationAnalysis
  *   --ingest-run DIR --derive-run DIR            Phase 4 hadoop run directories (data only); the
  *                               ingest run holds exactly one DBLP extraction route,
  *                               jobs/dblp-sparql-extract or jobs/dblp-xml-extract (io.DblpRoute;
  *                               both, neither or an incomplete route: exit 3)
  *   --er-researcher-run DIR --er-work-run DIR    Phase 5 ER run directories (data only)
  *   --out DIR                                    new or empty output directory
  *   --code-revision SHA40 --tree-state clean|dirty|unknown   caller-attested code identity
  *   --windows "LABEL=START-END;..."              e.g. "all known years=2015-2026;2023=2023-2023"
  *   --max-pair-expansion-team-size N --representative-work-limit K
  *   --maximum-team-representative-limit N --component-iteration-cap N --kcore-iteration-cap N
  *   --community-self-weight D --community-iteration-cap N --community-cycle-lookback N
  *   --path-max-depth N --path-sample-size N --path-sample-seed L
  *   --effective-diameter-percentile Q --exact-path-max-scope-size N
  *   --data-scope REAL_SAMPLE|SYNTHETIC_FIXTURE --scratch-candidate true|false
  *   [--path-pairs FILE]         lines "sourceResearcherId targetResearcherId"; a self pair or a
  *                               malformed ResearcherId is an input defect (exit 3; repair-01);
  *                               the pairs are recorded in _manifest/path-pairs.txt
  *   [--checkpoint-dir DIR]      else system property scholarchain.spark.checkpointDir (required;
  *                               the property fallback is local only)
  *   [--checkpoint-interval N]   default 4
  *   [--master local|local[N]|local[*]]  local deployment only: else spark.master from
  *                               configuration, else local[2]; any non-local master is refused
  *                               with exit 2 (D8). A usage error with --deployment emr-serverless
  *   [--deployment local|emr-serverless]  absent = local (D8 unchanged); emr-serverless: the
  *                               managed EMR Serverless master (D8 amendment A1; rules below);
  *                               any other value: usage error, exit 2
  *   [--application-artifact-sha256 HEX64]  emr-serverless only: caller-attested SHA-256 of the
  *                               application jar (spark.applicationArtifactSha256)
  *   [--run-id run-<uuid4>] [--created-at INSTANT]
  *   [--code-inventory-sha256 HEX64]  caller-attested digest of the candidate inventory, recorded
  *                               in the run manifest (spark.codeInventorySha256)
  *   [--rows-per-file R]         R >= 1: at most R rows per Parquet file, files per window =
  *                               ceil(rows/R) (spark.rowsPerFile); absent: the legacy layout (one
  *                               file per window, one per unwindowed table; key not recorded)
  *   [--edge-evidence-representative-limit K]  1..32, default 8: representative evidence IDs per
  *                               graph-edge-v2 edge (spark.edgeEvidenceRepresentativeLimit, always
  *                               recorded)
  *   [--er-link-run DIR]         absolute directory of an entity-resolution projection run (core
  *                               work-link-v1 + source-ref-membership-v1, its manifest naming
  *                               exactly the ER researcher and work runs as parents): decision
  *                               links resolve source refs through membership, and
  *                               authorship_affiliation is produced from the Phase 4 source works
  *                               (`jobs/source-normalize/source-work`); its datasets are hashed
  *                               and recorded like every input (spark.erLinkRunId). Absent: the
  *                               run reads, writes and records exactly what it did before
  *   [--community-algorithm label-propagation-v1|label-propagation-v2]  the community algorithm
  *                               (optional; the one analysis parameter with a default). Absent or
  *                               label-propagation-v1: label-propagation-v1, the default, encoded
  *                               as no algorithm (no spark.community.algorithm key; v1 runs record
  *                               exactly what they did before). label-propagation-v2: core
  *                               SPEC-P6-LPA-V2, recorded as spark.community.algorithm (core
  *                               SparkRunParameters.toParameters) and in every community row and
  *                               CommunityId. Any other value: usage error, exit 2
  * }}}
  *
  * Deployment (D8 amendment A1): without `--deployment`, or with `--deployment local`, the run is
  * local and behaves exactly as before the amendment (a non-local master from `--master` or the
  * `spark.master` property is refused with exit 2; the UI is off unless configured; no deployment
  * key is recorded). With `--deployment emr-serverless`: `--master` is a usage error;
  * `--checkpoint-dir` (no system-property fallback) and `--code-inventory-sha256` are required;
  * every path argument (`--ingest-run`, `--derive-run`, `--er-researcher-run`, `--er-work-run`,
  * `--er-link-run`, `--out`, `--checkpoint-dir`, `--path-pairs`) must be an absolute
  * scheme-qualified URI whose scheme is not `file` (one trailing `/` is removed); the session is
  * built without a master and is refused (exit 2) when its effective master is local; the manifest
  * adds `spark.deployment`, `spark.applicationId` and `spark.applicationArtifactSha256` (none of
  * them in the configHash); and the run writes a stderr line `scholarchain-exit-code N` after it
  * has finished (shutdown-hook logging may follow it).
  *
  * Input evidence: every input file and parent manifest is listed by the driver (path, size,
  * modification time) and its bytes are read back and SHA-256-hashed on the executors; each input
  * dataset is recorded as `file-set-sha256-v1:<hex>` over (path relative to the dataset directory,
  * size, SHA-256) (core `DatasetInputChecksum.fileSet`). (i01-i08 recorded a composite labelled
  * `sha256:`; those historical values keep their recorded meaning.)
  *
  * Exit codes: 0 every gate passed; 2 usage or parameter error; 3 input defect (nothing written
  * except possibly the run manifest); 4 outputs written but a gate FAILED; 1 unexpected error. The
  * gate fails on any integrity violation (listed per code in the gate reasons), a reconciliation
  * status other than RECONCILED (onlyIn* triples, unexplained repeated candidates or dangling
  * candidates; explained duplicates never fail) or rows rejected by core validation. Integrity
  * violations include capped windows (EXPANSION_CAP_INCOMPLETE), UNCONVERGED components, k-core or
  * path statistics (UNCONVERGED_OUTPUT) and community label propagation that ended CAP_REACHED or
  * CYCLE_DETECTED (COMMUNITY_UNCONVERGED, one row per window; label-propagation-v2 ends CAP_REACHED
  * only, and a repeated label-propagation-v2 assignment is an invariant failure that fails the run
  * before export, exit 1). A CONVERGED community window is a stable fixed point of a heuristic, not
  * an optimal or exact partition. graphCompleteness of every window is printed and recorded.
  */
object RunCollaborationAnalysis:
  final case class Args(
      paths: InputPaths,
      out: String,
      codeRevision: String,
      treeState: String,
      params: SparkRunParameters,
      exactPathMaxScopeSize: Int,
      pathPairsFile: Option[String],
      checkpointDir: Option[String],
      checkpointInterval: Int,
      master: Option[String],
      runId: Option[RunId],
      createdAt: Option[String],
      codeInventorySha256: Option[String] = None,
      deployment: Deployment = Deployment.Local,
      applicationArtifactSha256: Option[String] = None
  )

  val Required: Vector[String] = Vector(
    "--ingest-run",
    "--derive-run",
    "--er-researcher-run",
    "--er-work-run",
    "--out",
    "--code-revision",
    "--tree-state",
    "--windows",
    "--max-pair-expansion-team-size",
    "--representative-work-limit",
    "--maximum-team-representative-limit",
    "--component-iteration-cap",
    "--kcore-iteration-cap",
    "--community-self-weight",
    "--community-iteration-cap",
    "--community-cycle-lookback",
    "--path-max-depth",
    "--path-sample-size",
    "--path-sample-seed",
    "--effective-diameter-percentile",
    "--exact-path-max-scope-size",
    "--data-scope",
    "--scratch-candidate"
  )
  val Optional: Vector[String] = Vector(
    "--path-pairs",
    "--checkpoint-dir",
    "--checkpoint-interval",
    "--master",
    "--run-id",
    "--created-at",
    "--code-inventory-sha256",
    "--rows-per-file",
    "--edge-evidence-representative-limit",
    "--er-link-run",
    "--community-algorithm",
    "--deployment",
    "--application-artifact-sha256"
  )

  val AutoBroadcastKey = "spark.sql.autoBroadcastJoinThreshold"

  /** D8: Phase 6 runs only in local mode (`local`, `local[N]`, `local[*]`, `local[N,F]`). */
  private val LocalMaster = """local(\[(\d+|\*)(,\d+)?\])?""".r

  def isLocalMaster(m: String): Boolean = LocalMaster.matches(m)

  /** The master decision before any session exists (pure; D8 amendment A1). Local: `cliMaster`,
    * else the `spark.master` property, else `local[2]`; Right(Some(master)) when it is local, else
    * Left (D8, exit 2). EmrServerless: Right(None), the builder sets no master; Left when a
    * `--master` was given or when the `spark.master` property names a local master.
    */
  def deploymentMaster(
      mode: Deployment,
      cliMaster: Option[String],
      property: => Option[String]
  ): Either[String, Option[String]] =
    mode match
      case Deployment.Local =>
        val master = cliMaster.orElse(property).getOrElse("local[2]")
        if isLocalMaster(master) then Right(Some(master))
        else Left(s"master '$master' is not local (D8: local runs only)")
      case Deployment.EmrServerless =>
        if cliMaster.nonEmpty then Left(EmrMasterOption)
        else
          property.filter(Deployment.isLocalLike) match
            case Some(m) => Left(s"spark.master '$m' is local; $EmrLocalRefusal")
            case None    => Right(None)

  private val EmrMasterOption =
    "--master is not accepted with --deployment emr-serverless (EMR Serverless supplies the master)"
  private val EmrLocalRefusal = "--deployment emr-serverless refuses a local master"
  private val UnknownDeployment = "--deployment must be local or emr-serverless"

  /** The emr-serverless check of the session actually obtained (pure): its effective master must
    * not be local (Left, exit 2); Right(master) is recorded as `spark.master`.
    */
  def emrEffectiveMaster(effective: String): Either[String, String] =
    if Deployment.isLocalLike(effective) then
      Left(s"the session's effective master '$effective' is local; $EmrLocalRefusal")
    else Right(effective)

  /** The gate of a finished run (pure; exit 0 iff passed, else 4). Reasons, in this order:
    *   1. one per integrity violation code with at least one row, ascending by code wire name
    *      (plain string order):
    *      `integrity violation <CODE>: <rows> rows, <occurrences> occurrences` (rows = row count,
    *      occurrences = sum of `count`);
    *   2. when the reconciliation status is not RECONCILED: `pair reconciliation
    *      UNEXPLAINED_DIFFERENCE: onlyInCandidates=<n>, onlyInCanonical=<n>,
    *      unexplainedRepeatedCandidates=<n>, danglingCandidates=<n>`;
    *   3. last, `rows rejected by core validation` when any row was rejected.
    */
  def gate(
      violationsByCode: Vector[ViolationCodeCount],
      reconciliation: PairReconciliation,
      rejectedRows: Long
  ): Gate =
    val perCode = violationsByCode
      .filter(_.rows > 0)
      .sortBy(_.code)(using Ordering.String)
      .map(c => s"integrity violation ${c.code}: ${c.rows} rows, ${c.occurrences} occurrences")
    val r = reconciliation
    val recon = Option.when(r.status != ReconciliationStatus.RECONCILED)(
      s"pair reconciliation ${r.status}: onlyInCandidates=${r.onlyInCandidates}, " +
        s"onlyInCanonical=${r.onlyInCanonical}, " +
        s"unexplainedRepeatedCandidates=${r.unexplainedRepeatedCandidates}, " +
        s"danglingCandidates=${r.danglingCandidates}"
    )
    val reasons =
      perCode ++ recon ++ Option.when(rejectedRows > 0)("rows rejected by core validation")
    Gate(reasons.isEmpty, reasons)

  def exitCode(g: Gate): Int = if g.passed then 0 else 4

  def parseWindows(s: String): Either[String, Vector[WindowSpec]] =
    val parts = s.split(';').toVector.map(_.trim).filter(_.nonEmpty)
    val parsed = parts.map { p =>
      val eq = p.lastIndexOf('=')
      val dash = p.lastIndexOf('-')
      if eq <= 0 || dash < eq then Left(s"window '$p' is not LABEL=START-END")
      else
        (p.substring(eq + 1, dash).toIntOption, p.substring(dash + 1).toIntOption) match
          case (Some(a), Some(b)) =>
            WindowSpec
              .of(WindowInclusionRule.VALID_YEAR_INCLUSIVE_V1, TimeWindow(a, b), p.substring(0, eq))
              .left
              .map(_.map(_.detail).mkString("; "))
          case _ => Left(s"window '$p' has non-numeric years")
    }
    parsed.collectFirst { case Left(e) => e }.toLeft(parsed.collect { case Right(w) => w })

  def parseArgs(args: Vector[String]): Either[Vector[String], Args] =
    def loop(
        rest: List[String],
        acc: Map[String, String]
    ): Either[Vector[String], Map[String, String]] =
      rest match
        case Nil                                  => Right(acc)
        case k :: v :: tail if k.startsWith("--") =>
          if acc.contains(k) then Left(Vector(s"$k given twice")) else loop(tail, acc + (k -> v))
        case k :: _ => Left(Vector(s"unexpected argument '$k' (options are --name value)"))
    loop(args.toList, Map.empty).flatMap { o =>
      val unknown = o.keySet.diff((Required ++ Optional).toSet).toVector.sorted
      val missing = Required.filterNot(o.contains)
      val errs = mutable.ArrayBuffer[String]()
      errs ++= unknown.map(u => s"unknown option $u")
      errs ++= missing.map(m => s"$m is required (analysis parameters have no defaults)")
      def int(k: String): Int =
        o.get(k).flatMap(_.toIntOption).getOrElse {
          if o.contains(k) then errs += s"$k must be an integer"; 0
        }
      def dbl(k: String): Double =
        o.get(k).flatMap(_.toDoubleOption).getOrElse {
          if o.contains(k) then errs += s"$k must be a number"; 0.0
        }
      val windows = o.get("--windows").map(parseWindows) match
        case Some(Left(e))  => errs += e; Vector.empty
        case Some(Right(w)) => w
        case None           => Vector.empty
      val scope = o.get("--data-scope").flatMap(s => DataScope.values.find(_.toString == s))
      if o.contains("--data-scope") && scope.isEmpty then
        errs += "--data-scope must be REAL_SAMPLE or SYNTHETIC_FIXTURE"
      val scratch = o.get("--scratch-candidate").flatMap(_.toBooleanOption)
      if o.contains("--scratch-candidate") && scratch.isEmpty then
        errs += "--scratch-candidate must be true or false"
      val sha = o.get("--code-revision")
      if sha.exists(s => !s.matches("[0-9a-f]{40}")) then
        errs += "--code-revision must be a 40-hex git SHA"
      val tree = o.getOrElse("--tree-state", "unknown")
      if !Set("clean", "dirty", "unknown")(tree) then
        errs += "--tree-state must be clean, dirty or unknown"
      val seed = o.get("--path-sample-seed").flatMap(_.toLongOption)
      if o.contains("--path-sample-seed") && seed.isEmpty then
        errs += "--path-sample-seed must be a long"
      val runId = o.get("--run-id").map(RunId.parse)
      runId.collect { case Left(e) => e }.foreach(errs += _)
      val created = o.get("--created-at")
      if created.exists(t => Try(Instant.parse(t)).isFailure) then
        errs += "--created-at is not an ISO-8601 instant"
      // D8 amendment A1: absent or `local` is the local deployment, checked exactly as before
      val deployment = o.get("--deployment").map(Deployment.parse) match
        case Some(Some(d)) => d
        case Some(None)    => errs += UnknownDeployment; Deployment.Local
        case None          => Deployment.Local
      val emr = deployment == Deployment.EmrServerless
      if !emr && o.get("--master").exists(m => !isLocalMaster(m)) then
        errs += "--master must be local, local[N] or local[*] (D8: local runs only)"
      if emr then
        if o.contains("--master") then errs += EmrMasterOption
        for k <- Seq("--checkpoint-dir", "--code-inventory-sha256") if !o.contains(k) do
          errs += s"$k is required with --deployment emr-serverless"
        for k <- Deployment.PathOptions; v <- o.get(k) do
          Deployment.remoteUri(v).left.foreach(e => errs += s"$k $e (--deployment emr-serverless)")
      // emr-serverless: the URI with one trailing '/' removed (validated above); local: as given
      def path(k: String): Option[String] =
        o.get(k).map(v => if emr then Deployment.remoteUri(v).getOrElse(v) else v)
      val inventory = o.get("--code-inventory-sha256").map(_.stripPrefix("sha256:"))
      if inventory.exists(h => !h.matches("[0-9a-f]{64}")) then
        errs += "--code-inventory-sha256 must be 64 lowercase hex (optionally sha256:-prefixed)"
      val artifact = o.get("--application-artifact-sha256").map(_.stripPrefix("sha256:"))
      if artifact.exists(h => !h.matches("[0-9a-f]{64}")) then
        errs += "--application-artifact-sha256 must be 64 lowercase hex " +
          "(optionally sha256:-prefixed)"
      if artifact.nonEmpty && !emr then
        errs += "--application-artifact-sha256 is accepted only with --deployment emr-serverless"
      val interval = o.get("--checkpoint-interval").map(_.toIntOption) match
        case Some(Some(n)) if n >= 1 => n
        case Some(_)                 => errs += "--checkpoint-interval must be >= 1"; 1
        case None                    => 4
      val rowsPerFile = o.get("--rows-per-file").map(_.toLongOption) match
        case Some(Some(n)) if n >= 1 => Some(n)
        case Some(_)                 => errs += "--rows-per-file must be an integer >= 1"; None
        case None                    => None
      val maxK = GraphEdgeV2.MaxRepresentativeLimit
      val representativeLimit =
        o.get("--edge-evidence-representative-limit").map(_.toIntOption) match
          case Some(Some(k)) if k >= 1 && k <= maxK => k
          case Some(_)                              =>
            errs += s"--edge-evidence-representative-limit must be an integer within 1..$maxK"
            GraphEdgeV2.DefaultRepresentativeLimit
          case None => GraphEdgeV2.DefaultRepresentativeLimit
      // optional; absent or label-propagation-v1: None (v1, one encoding); v2: Some(V2)
      val algorithm = o.get("--community-algorithm").map(LabelPropagationAlgorithm.fromVersion)
      if algorithm.exists(_.isEmpty) then
        errs += s"--community-algorithm must be ${LabelPropagationAlgorithm.V1.version} or " +
          LabelPropagationAlgorithm.V2.version
      val params = SparkRunParameters(
        windows = windows,
        maxPairExpansionTeamSize = int("--max-pair-expansion-team-size"),
        representativeWorkLimit = int("--representative-work-limit"),
        maximumTeamRepresentativeLimit = int("--maximum-team-representative-limit"),
        componentIterationCap = int("--component-iteration-cap"),
        kcoreIterationCap = int("--kcore-iteration-cap"),
        community = LabelPropagationParameters(
          dbl("--community-self-weight"),
          int("--community-iteration-cap"),
          int("--community-cycle-lookback"),
          algorithm.flatten.filter(_ == LabelPropagationAlgorithm.V2)
        ),
        pathMaxDepth = int("--path-max-depth"),
        pathSampleSize = int("--path-sample-size"),
        pathSampleSeed = seed.getOrElse(0L),
        effectiveDiameterPercentile = dbl("--effective-diameter-percentile"),
        dataScope = scope.getOrElse(DataScope.SYNTHETIC_FIXTURE),
        scratchCandidate = scratch.getOrElse(true),
        rowsPerFile = rowsPerFile,
        edgeEvidenceRepresentativeLimit = Some(representativeLimit)
      )
      val erLinkRun = path("--er-link-run")
      // emr-serverless: a value the URI rule rejected is not parsed again as a Hadoop Path
      val rejectedUri = emr && erLinkRun.exists(Deployment.remoteUri(_).isLeft)
      if !rejectedUri && erLinkRun.exists(d => d.isBlank || !Path(d).isAbsolute) then
        errs += "--er-link-run must be an absolute directory"
      val exact = int("--exact-path-max-scope-size")
      if errs.isEmpty then
        SparkRunParameters.validate(params).foreach(f => errs += s"${f.field}: ${f.detail}")
        if exact < 1 then errs += "--exact-path-max-scope-size must be >= 1"
      if errs.nonEmpty then Left(errs.toVector)
      else
        Right(
          Args(
            InputPaths(
              path("--ingest-run").get,
              path("--derive-run").get,
              path("--er-researcher-run").get,
              path("--er-work-run").get,
              erLinkRun
            ),
            path("--out").get,
            sha.get,
            tree,
            params,
            exact,
            path("--path-pairs"),
            path("--checkpoint-dir"),
            interval,
            o.get("--master"),
            runId.flatMap(_.toOption),
            created,
            inventory,
            deployment,
            artifact
          )
        )
    }

  private def readText(fs: FileSystem, p: Path): String =
    val in = fs.open(p)
    try String(in.readAllBytes(), UTF_8)
    finally in.close()

  private def writeText(fs: FileSystem, p: Path, text: String): Unit =
    val out = fs.create(p, false)
    try out.write(text.getBytes(UTF_8))
    finally out.close()

  /** Read-back SHA-256 of input files, hashed on the executors (see [[Checksums]]). */
  final case class HashedInput(role: String, abs: String, rel: String, size: Long, sha256: String)

  /** Hashes the listed input files on the executors; one row per file reaches the driver (the
    * driver already holds the listing). Fails on any read or re-stat error.
    */
  def hashInputs(
      spark: SparkSession,
      ctx: AnalysisContext,
      files: Vector[ListedFile]
  ): Vector[HashedInput] =
    val hashed = Checksums.hash(
      spark,
      ctx,
      Checksums.toHashFrame(spark, files),
      files.size.toLong,
      dataFiles = false,
      Tables.PartitionColumn
    )
    Checksums.failOnErrors(hashed, "inputs")
    val rows = hashed.select("table", "abs", "rel", "size", "sha256").collect().toVector
    RunMetrics.collected("inputs.checksums", rows.size.toLong)
    rows
      .map(r =>
        HashedInput(r.getString(0), r.getString(1), r.getString(2), r.getLong(3), r.getString(4))
      )
      .sortBy(h => (h.role, h.abs))

  final case class Gate(passed: Boolean, reasons: Vector[String])

  /** repair-01 minor 6: the run's path pairs, relative to the output directory. */
  val PathPairsFile = "_manifest/path-pairs.txt"

  /** The text of [[PathPairsFile]]: one "source target" line per configured pair (file order), each
    * ending in a newline; empty when no pair is configured.
    */
  def pathPairsText(pairs: Vector[(String, String)]): String =
    pairs.map((s, t) => s"$s $t\n").mkString

  /** The digest recorded as spark.pathPairsDigest, recomputed from [[pathPairsText]] lines. */
  def pathPairsDigestOf(text: String): String =
    val pairs = text.linesIterator.filter(_.nonEmpty).toVector.flatMap(_.split(' ').toVector)
    Hashing.digest("path-pairs", pairs*)

  /** `paths` with the ingest run's DBLP extraction route decided by [[DblpRoute.resolve]] on the
    * run's file system; any defect (both routes, neither, an incomplete chosen route) is an
    * [[InputDefect]] (exit 3).
    */
  def resolveDblpRoute(
      paths: InputPaths,
      conf: org.apache.hadoop.conf.Configuration
  ): InputPaths =
    val fs = Path(paths.ingestRun).getFileSystem(conf)
    def isDirectory(p: String) =
      try fs.getFileStatus(Path(p)).isDirectory
      catch case _: java.io.FileNotFoundException => false
    DblpRoute
      .resolve(paths.ingestRun, p => fs.exists(Path(p)), isDirectory)
      .fold(e => throw InputDefect(e), paths.withDblpRoute)

  /** The program's run (what [[main]] calls): `run(args, property)` with the JVM system properties
    * as the lookup.
    */
  def run(args: Vector[String]): Int = run(args, sys.props.get)

  /** Session settings the entry point applies to the session it runs on (a created or a reused
    * one), before any input is read: no implicit broadcast joins unless `AutoBroadcastKey` is a
    * system property, and the bounded plan strings of [[StatusRetention.boundPlanStrings]] unless
    * `spark.sql.maxPlanStringLength` is a system property. `property` is the system-property
    * lookup; the cap therefore does NOT depend on a `-D` supplied by sbt or a launcher (review
    * round 5, finding 4; tested with an empty lookup through `run(args, property)`).
    */
  def configureSession(spark: SparkSession, property: String => Option[String]): Unit =
    if property(AutoBroadcastKey).isEmpty then spark.conf.set(AutoBroadcastKey, "-1")
    StatusRetention.boundPlanStrings(spark, property(StatusRetention.PlanStringKey))

  /** The run-manifest parameters of a run (pure). A local run records exactly the keys and values
    * it recorded before D8 amendment A1. An emr-serverless run adds the [[Deployment.Keys]]:
    * `spark.deployment`, `spark.applicationId` (`applicationId`) and
    * `spark.applicationArtifactSha256` (`sha256:<hex>` as attested by the caller, else
    * `not-supplied`).
    */
  def runParameters(
      a: Args,
      erLinkRunId: Option[String],
      hadoopCap: Int,
      pathPairs: Vector[(String, String)],
      master: String,
      sparkVersion: String,
      applicationId: Option[String]
  ): Map[String, String] =
    val known = SparkRunParameters.OutputSchemaVersions.map(_.value).toSet
    val enrichment = Tables.all.map(_.schemaVersion).distinct.filterNot(known)
    val upstreamParameters = erLinkRunId.fold(Map.empty[String, String])(id =>
      Map(
        "spark.erLinkRunId" -> id,
        "spark.upstreamInputSchemaVersions" ->
          UpstreamSchemas.ErProjectionOutputSchemaVersions.map(_.value).mkString(",")
      )
    )
    val deploymentParameters = a.deployment match
      case Deployment.Local         => Map.empty[String, String]
      case Deployment.EmrServerless =>
        Map(
          Deployment.DeploymentKey -> a.deployment.wire,
          Deployment.ApplicationIdKey -> applicationId.getOrElse("unknown"),
          Deployment.ApplicationArtifactKey ->
            a.applicationArtifactSha256.fold("not-supplied")("sha256:" + _)
        )
    deploymentParameters ++ upstreamParameters ++ SparkRunParameters.toParameters(a.params) ++ Map(
      "spark.treeState" -> a.treeState,
      "spark.codeRevisionSource" -> "attested-by-caller",
      "spark.codeInventorySha256" -> a.codeInventorySha256.fold("not-supplied")("sha256:" + _),
      "spark.codeInventorySource" -> a.codeInventorySha256.fold("none")(_ => "attested-by-caller"),
      "spark.hadoopMaxPairExpansionTeamSize" -> hadoopCap.toString,
      "spark.checkpointInterval" -> a.checkpointInterval.toString,
      "spark.exactPathMaxScopeSize" -> a.exactPathMaxScopeSize.toString,
      "spark.pathPairs" -> pathPairs.size.toString,
      "spark.pathPairsDigest" -> Hashing
        .digest("path-pairs", pathPairs.flatMap((s, t) => Vector(s, t))*),
      "spark.policyVersion" -> Versions.Policy,
      "spark.parquetCompression" -> "zstd",
      "spark.master" -> master,
      "spark.sparkVersion" -> sparkVersion,
      "spark.enrichmentOutputSchemaVersions" -> enrichment.mkString(","),
      "spark.outputLayout" -> Export.Layout,
      "spark.logicalContentDigestVersion" -> LogicalContentDigestV2.Version,
      "spark.inputChecksumAlgorithm" -> FileSetSha256.Version,
      "spark.fileChecksumSource" -> "executor-readback-sha256",
      "spark.rowsPerFileLayout" -> a.params.rowsPerFile.fold("legacy-one-file-per-window")(r =>
        s"at-most-$r-rows-per-file"
      )
    )

  /** Parameter keys that describe where and on what a run executed, not its configuration: never
    * part of the configHash.
    */
  val ConfigHashExcludedKeys: Set[String] =
    Set("spark.master", "spark.sparkVersion") ++ Deployment.Keys

  /** The run manifest's configHash (pure): `spark-run-config-v1` over the parameters without
    * [[ConfigHashExcludedKeys]], ascending by key.
    */
  def configHashOf(parameters: Map[String, String]): String =
    "sha256:" + Hashing.digest(
      "spark-run-config-v1",
      parameters.toVector
        .filterNot((k, _) => ConfigHashExcludedKeys(k))
        .sortBy(_._1)
        .flatMap((k, v) => Vector(k, v))*
    )

  /** One run with `property` as the system-property lookup for every setting the entry point reads
    * from system properties (master, UI, status retention, checkpoint directory, broadcast, plan
    * strings). [[main]] uses `sys.props.get` (via `run(args)`); tests may pass another lookup.
    */
  def run(args: Vector[String], property: String => Option[String]): Int =
    if !requestsEmrServerless(args) then runParsed(args, property)
    else
      // emr-serverless only: a stderr line `scholarchain-exit-code N` (the driver log keeps it)
      val code =
        try runParsed(args, property)
        catch
          case NonFatal(e) =>
            System.err.println(s"run failed: ${e.getClass.getName}: ${e.getMessage}")
            e.printStackTrace()
            1
      System.err.println(Deployment.exitCodeLine(code))
      code

  /** `--deployment emr-serverless` (adjacent, at any position) or the token
    * `--deployment=emr-serverless` anywhere in `args`, also when parsing fails (a misaligned list,
    * the `=` form, which is a usage error), so that a usage error of an EMR run reports its exit
    * code too.
    */
  private def requestsEmrServerless(args: Vector[String]): Boolean =
    val wire = Deployment.EmrServerless.wire
    args.contains(s"--deployment=$wire") ||
    args.sliding(2).exists(_ == Vector("--deployment", wire))

  private def runParsed(args: Vector[String], property: String => Option[String]): Int =
    parseArgs(args) match
      case Left(errs) =>
        errs.foreach(e => System.err.println(s"error: $e"))
        System.err.println(
          s"usage: RunCollaborationAnalysis ${Required.map(r => s"$r V").mkString(" ")} [${Optional.mkString(" ")}]"
        )
        2
      case Right(a) =>
        a.deployment match
          case Deployment.Local         => runLocal(a, property)
          case Deployment.EmrServerless => runEmrServerless(a, property)

  /** D8 (unchanged by amendment A1): a local master only, the UI off unless configured. */
  private def runLocal(a: Args, property: String => Option[String]): Int =
    val master = deploymentMaster(Deployment.Local, a.master, property("spark.master")) match
      case Right(Some(m)) => m
      case Right(None)    => throw IllegalStateException("a local run without a master")
      case Left(e)        =>
        System.err.println(s"error: $e")
        return 2
    val builder = SparkSession
      .builder()
      .appName(AppName)
      .master(master)
      .config("spark.sql.parquet.compression.codec", "zstd")
    if property("spark.ui.enabled").isEmpty then builder.config("spark.ui.enabled", "false")
    // bounded status-store retention (also with the UI disabled), unless configured
    StatusRetention.Defaults.foreach { (k, v) =>
      if property(k).isEmpty then builder.config(k, v)
    }
    // a session that already exists (an embedding caller, tests) is reused and never stopped
    val owned = SparkSession.getDefaultSession.isEmpty && SparkSession.getActiveSession.isEmpty
    val spark = builder.getOrCreate()
    guarded(spark, owned)(execute(spark, a, master, property))

  private val AppName = "scholarchain-collaboration-analysis"

  /** `work` on `spark`: an [[InputDefect]] is exit 3, any other non-fatal error exit 1; an owned
    * session is stopped afterwards.
    */
  private def guarded(spark: SparkSession, owned: Boolean)(work: => Int): Int =
    try work
    catch
      case e: InputDefect =>
        System.err.println(s"input defect: ${e.getMessage}")
        3
      case NonFatal(e) =>
        System.err.println(s"run failed: ${e.getClass.getName}: ${e.getMessage}")
        e.printStackTrace()
        1
    finally if owned then spark.stop()

  /** D8 amendment A1: the session is built WITHOUT `.master(...)` (EMR Serverless supplies it) and
    * with the same status-store bounds, compression and (in [[body]]) session settings as a local
    * run; the UI is left as configured. A session whose effective master is local is refused (exit
    * 2) before any input is read.
    */
  private def runEmrServerless(a: Args, property: String => Option[String]): Int =
    deploymentMaster(Deployment.EmrServerless, a.master, property("spark.master")) match
      case Left(e) =>
        System.err.println(s"error: $e")
        2
      case Right(_) =>
        val builder = SparkSession
          .builder()
          .appName(AppName)
          .config("spark.sql.parquet.compression.codec", "zstd")
        StatusRetention.Defaults.foreach { (k, v) =>
          if property(k).isEmpty then builder.config(k, v)
        }
        val owned = SparkSession.getDefaultSession.isEmpty && SparkSession.getActiveSession.isEmpty
        Try(builder.getOrCreate()).toEither match
          case Left(e) =>
            val reason = s"${e.getClass.getName}: ${e.getMessage}"
            System.err.println(s"run failed: no Spark session: $reason")
            1
          case Right(spark) =>
            guarded(spark, owned) {
              emrEffectiveMaster(spark.sparkContext.master) match
                case Left(e) =>
                  System.err.println(s"error: $e")
                  2
                case Right(master) => execute(spark, a, master, property)
            }

  private def execute(
      spark: SparkSession,
      a: Args,
      master: String,
      property: String => Option[String]
  ): Int =
    val conf = spark.sparkContext.hadoopConfiguration
    // the system-property fallback is local only (emr-serverless requires --checkpoint-dir)
    val local = a.deployment == Deployment.Local
    val checkpoint = a.checkpointDir
      .orElse(Option.when(local)(property("scholarchain.spark.checkpointDir")).flatten)
      .getOrElse(
        throw InputDefect(
          "no checkpoint directory (--checkpoint-dir or scholarchain.spark.checkpointDir)"
        )
      )
    // Run-scoped resources: reliable checkpoints go to a directory owned by this run, deleted at
    // the end (never a pre-existing directory); everything the run persisted is unpersisted by
    // RunScope. Repeated runs in one session/JVM therefore do not accumulate cached blocks,
    // cached plans or checkpoint files. A previously set checkpoint directory is restored.
    val runId = a.runId.getOrElse(RunId.fresh())
    val runCheckpoint = Path(checkpoint, s"spark-analysis-${runId.value}")
    val ckFs = runCheckpoint.getFileSystem(conf)
    if ckFs.exists(runCheckpoint) then
      throw InputDefect(s"checkpoint directory $runCheckpoint already exists")
    val previousCheckpoint = spark.sparkContext.getCheckpointDir
    spark.sparkContext.setCheckpointDir(runCheckpoint.toString)
    val recorder = RunMetrics.start(spark.sparkContext)
    try RunScope.run(body(spark, a, master, runId, recorder, property))
    finally
      recorder.stop()
      ckFs.delete(runCheckpoint, true)
      previousCheckpoint.foreach(p =>
        spark.sparkContext.setCheckpointDir(Path(p).getParent.toString)
      )

  private def body(
      spark: SparkSession,
      a: Args,
      master: String,
      runId: RunId,
      recorder: scholarchain.spark.metrics.Recorder,
      property: String => Option[String]
  ): Int =
    val conf = spark.sparkContext.hadoopConfiguration
    // No implicit broadcast joins: a broadcast collects its build side on the driver, so an
    // automatic (or AQE runtime) broadcast of a graph-sized frame would bring graph data to the
    // driver. Jobs broadcast only tiny frames explicitly (windows, completeness, status). An
    // explicit configuration of the key (system property) is respected. Also the bounded
    // plan-description strings (status store, adaptive updates); see StatusRetention.
    configureSession(spark, property)

    // parent manifests (provenance anchors) and the Hadoop cap
    def manifest(p: String) =
      val path = Path(p)
      Wire
        .decode[RunManifest](readText(path.getFileSystem(conf), path))
        .left
        .map(fs => s"$p: ${fs.map(_.detail).mkString("; ")}")
    val manifests = a.paths.manifests.map(manifest)
    manifests.collect { case Left(e) => e }.headOption.foreach(e => throw InputDefect(e))
    val ms = manifests.collect { case Right(m) => m }
    val (ingest, derive, erResearcher, erWork) = (ms(0), ms(1), ms(2), ms(3))
    // Lineage: each ER run names a NON-EMPTY parent list inside the given Phase 4 runs, and the
    // derive run descends from the ingest run. Only the ER work run's MANIFEST is read (lineage and
    // parent run ID); none of its datasets are consumed.
    val phase4 = Set(ingest.runId, derive.runId)
    def descends(m: RunManifest) = m.parentRunIds.nonEmpty && m.parentRunIds.toSet.subsetOf(phase4)
    if !descends(erResearcher) || !descends(erWork) || !derive.parentRunIds.contains(ingest.runId)
    then
      throw InputDefect(
        "run lineage mismatch: each ER run must name the given Phase 4 runs as its (non-empty) " +
          "parents, and the derive run must descend from the ingest run"
      )
    // --er-link-run: the projection run names EXACTLY the given ER researcher and work runs as its
    // parents and declares the core upstream schemas (work-link-v1, source-ref-membership-v1)
    val erLink = ms.lift(4)
    erLink.foreach { l =>
      if l.parentRunIds.toSet != Set(erResearcher.runId, erWork.runId) then
        throw InputDefect(
          "run lineage mismatch: the --er-link-run manifest must name exactly the given ER " +
            "researcher and work runs as its parents"
        )
      val missing = UpstreamSchemas.ErProjectionOutputSchemaVersions
        .map(_.value)
        .filterNot(l.outputSchemaVersions.contains)
      if missing.nonEmpty then
        throw InputDefect(s"--er-link-run manifest does not declare ${missing.mkString(", ")}")
    }
    val hadoopCap = ingest.parameters
      .get("ingestion.maxPairExpansionTeamSize")
      .flatMap(_.toIntOption)
      .getOrElse(throw InputDefect("Phase 4 manifest lacks ingestion.maxPairExpansionTeamSize"))
    val parents = (Vector(ingest, derive, erResearcher, erWork) ++ erLink.toVector)
      .map(_.runId)
      .distinct
      .sortBy(_.value)

    val pathPairs = a.pathPairsFile.toVector.flatMap { f =>
      val p = Path(f)
      readText(p.getFileSystem(conf), p).linesIterator
        .map(_.trim)
        .filter(l => l.nonEmpty && !l.startsWith("#"))
        .map { l =>
          l.split("\\s+") match
            case Array(s, t) => (s, t)
            case _           => throw InputDefect(s"path pair line '$l' is not 'source target'")
        }
        .toVector
    }
    // repair-01 minor 5: a pair whose source equals its target, or with a malformed ResearcherId,
    // is an input defect (exit 3, nothing written), never silently dropped
    val pairDefects = Paths.pairDefects(pathPairs)
    if pairDefects.nonEmpty then throw InputDefect(pairDefects.mkString("; "))

    val ctx = AnalysisContext(
      runId.value,
      parents.map(_.value),
      a.params,
      hadoopCap,
      a.checkpointInterval,
      a.exactPathMaxScopeSize,
      pathPairs
    )

    // output directory: new or empty
    val outPath = Path(a.out)
    val outFs = outPath.getFileSystem(conf)
    if outFs.exists(outPath) && outFs.listStatus(outPath).nonEmpty then
      throw InputDefect(s"--out ${a.out} exists and is not empty")

    // the ingest run's DBLP extraction route (exactly one of jobs/dblp-sparql-extract and
    // jobs/dblp-xml-extract, complete); both, neither or an incomplete route is an input defect
    // (exit 3, nothing written). Every DBLP dataset below is listed, hashed, recorded and decoded
    // from this route only.
    val paths = resolveDblpRoute(a.paths, conf)

    // input hashes
    val runOf = Map(
      InputKind.Work -> ingest,
      InputKind.Metadata -> ingest,
      InputKind.Candidate -> ingest,
      InputKind.Person -> ingest,
      InputKind.Institution -> ingest,
      InputKind.Researcher -> erResearcher,
      InputKind.Decision -> erResearcher,
      InputKind.SourceWork -> ingest
    ) ++ erLink.toVector.flatMap(l => Vector(InputKind.WorkLink -> l, InputKind.Membership -> l))
    // input evidence: the driver lists (path, size, mtime); executors read every file back and
    // hash its bytes; each dataset is labelled file-set-sha256-v1 (path relative to its directory)
    // ONE run-wide budget for every file entry the driver retains (inputs here, every table and
    // the side files in Export.run); see Checksums.MaxDriverListedFiles
    val budget = ListingBudget.forRun()
    val kinds = paths.kinds
    val listedInputs = kinds.flatMap { k =>
      val dir = Path(paths.dataset(k))
      val fs = dir.getFileSystem(conf)
      Checksums.list(fs, dir, _ => true, budget).map { (p, size, mtime) =>
        ListedFile(fs.makeQualified(p).toString, Checksums.relative(fs, dir, p), k, "", size, mtime)
      }
    }
    val listedManifests = paths.manifests.zipWithIndex.map { (m, i) =>
      val p = Path(m)
      val fs = p.getFileSystem(conf)
      budget.reserve(s"parent manifest $m")
      val st = fs.getFileStatus(p)
      ListedFile(
        fs.makeQualified(p).toString,
        p.getName,
        s"~manifest-$i",
        "",
        st.getLen,
        st.getModificationTime
      )
    }
    val hashedInputs = hashInputs(spark, ctx, listedInputs ++ listedManifests)
    val byRole = hashedInputs.groupBy(_.role)
    val fileLines = kinds.flatMap(k => byRole.getOrElse(k, Vector.empty)) ++
      listedManifests.flatMap(m => byRole.getOrElse(m.table, Vector.empty))
    val inputs = kinds.map { k =>
      val dir = Path(paths.dataset(k))
      val files = byRole.getOrElse(k, Vector.empty)
      val checksum = DatasetInputChecksum
        .fileSet(files.map(f => FileSetSha256.Entry(f.rel, f.size, f.sha256)))
        .fold(e => throw IllegalStateException(s"input $k: $e"), identity)
      DatasetInput(
        SourceType.SCHOLARCHAIN,
        runOf(k).runId.value,
        checksum,
        dir.toString,
        selection = Some(s"dataset=$k;files=${files.size}")
      )
    }

    // decode inputs before writing anything
    val (frames, stats) = Inputs.load(spark, paths)
    val bad = stats.filter(_.rejected > 0)
    if bad.nonEmpty then
      throw InputDefect(
        bad
          .map(s =>
            s"${s.kind}: ${s.rejected}/${s.lines} lines rejected: ${s.samples.mkString(" | ")}"
          )
          .mkString("; ")
      )
    // --er-link-run: the upstream rows must agree with the run's ER and Phase 4 inputs, and every
    // projection row must come from the export run whose manifest contains it (provenance.runId);
    // `frames.upstream` is present exactly when `erLink` is
    val upstreamDefects = Upstream.inputDefects(
      frames,
      erResearcher.runId.value,
      erWork.runId.value,
      erLink.fold("")(_.runId.value)
    )
    if upstreamDefects.nonEmpty then
      throw InputDefect(s"--er-link-run: ${upstreamDefects.mkString("; ")}")

    // run manifest, written before any output
    val known = SparkRunParameters.OutputSchemaVersions.map(_.value).toSet
    // the run's tables: the 37 of Tables.all, plus authorship_affiliation with --er-link-run
    val runTables = Tables.all ++ erLink.fold(Vector.empty[TableSpec])(_ => Tables.upstream)
    // every table's version plus the non-table outputs (export-manifest-v2, file-checksum-v1 and,
    // repair-01, consumer-handoff-manifest-v1, written only by a run whose gate passed)
    val declared = (runTables.map(_.schemaVersion) ++
      Vector(
        SchemaVersion.ExportManifestV2.value,
        SchemaVersion.FileChecksum.value,
        SchemaVersion.ConsumerHandoffManifest.value
      )).distinct
      .filter(known)
    val applicationId =
      Option.when(a.deployment == Deployment.EmrServerless)(spark.sparkContext.applicationId)
    val parameters = runParameters(
      a,
      erLink.map(_.runId.value),
      hadoopCap,
      pathPairs,
      master,
      spark.version,
      applicationId
    )
    val configHash = configHashOf(parameters)
    val runManifest = RunManifest(
      runId = runId,
      parentRunIds = parents,
      step = Steps.Run,
      stepVersion = Versions.StepVersion,
      codeRevision = a.codeRevision,
      configVersion = 1,
      configHash = configHash,
      inputs = inputs,
      parameters = parameters,
      outputSchemaVersions = declared,
      createdAt = a.createdAt.getOrElse(Instant.now().truncatedTo(ChronoUnit.MILLIS).toString)
    )
    val manifestFindings = SparkRunParameters.validateManifest(runManifest)
    if manifestFindings.exists(_.rejects) then
      throw IllegalStateException(
        s"run manifest invalid: ${manifestFindings.map(f => s"${f.field}: ${f.detail}").mkString("; ")}"
      )
    val manifestLine =
      Wire.encode(runManifest).fold(fs => throw IllegalStateException(fs.toString), identity)
    outFs.mkdirs(outPath)
    writeText(outFs, Path(outPath, "_manifest/run-manifest.json"), manifestLine + "\n")
    writeText(
      outFs,
      Path(outPath, "_manifest/input-files.sha256"),
      fileLines.map(f => s"${f.sha256}  ${f.abs}").mkString("", "\n", "\n")
    )
    // repair-01 minor 6: the configured path pairs themselves, one "source target" line each, in
    // file order; Hashing.digest("path-pairs", s1, t1, s2, t2, ...) of these lines is the recorded
    // spark.pathPairsDigest (the file is not a parameter; the configHash is unchanged)
    writeText(outFs, Path(outPath, PathPairsFile), pathPairsText(pathPairs))

    // jobs and export
    val out = Pipeline.run(ctx, frames)
    val outDir = outFs.makeQualified(outPath).toString
    val exported = Export.run(
      spark,
      ctx,
      outDir,
      out.tables,
      out.violations,
      out.stageCounts,
      out.windowDefinitions,
      budget
    )
    val exportLine = Wire
      .encode(exported.manifest)
      .fold(fs => throw IllegalStateException(s"export manifest invalid: $fs"), identity)
    writeText(outFs, Path(outPath, "export-manifest.json"), exportLine + "\n")

    val gate = RunCollaborationAnalysis.gate(
      exported.violationsByCode,
      out.reconciliation,
      exported.checks.values.map(_.rejected).sum
    )
    val reasons = gate.reasons
    // job 11 (repair-01): the consumer handoff descriptors, ONLY after Export.crossCheck (inside
    // Export.run) and the gate passed, from the export-manifest bytes read back from storage
    val manifestBytes =
      val in = outFs.open(Path(outPath, HandoffDeclarations.ExportManifestPath))
      try in.readAllBytes()
      finally in.close()
    val handoff =
      if !gate.passed then Vector.empty
      else
        val readBack = ConsumerHandoff
          .decodeExportManifest(manifestBytes)
          .fold(
            e => throw IllegalStateException(s"export manifest read back invalid: $e"),
            identity
          )
        if readBack != exported.manifest then
          throw IllegalStateException("export manifest read back differs from the written one")
        ConsumerHandoff.write(outFs, outPath, manifestBytes)
    val rec = out.reconciliation
    val windowStructure = out.componentWindows.map(s => s.windowKey.value -> s).toMap
    def optNum(v: Option[Double]): ujson.Value = v.fold(ujson.Null)(ujson.Num(_))
    val topicRows = exported.tables.find(_.tableName == Tables.TopicT.name).fold(0L)(_.rowCount)
    val summary = ujson.Obj(
      "schemaVersion" -> "spark-run-summary-v3",
      "runId" -> runId.value,
      "gatePassed" -> gate.passed,
      "gateReasons" -> ujson.Arr.from(gate.reasons.map(ujson.Str(_))),
      "dataScope" -> a.params.dataScope.toString,
      "scratchCandidate" -> a.params.scratchCandidate,
      "reconciliationStatus" -> rec.status.toString,
      // the facts behind the status (core pair-reconciliation-v1); distinctPairSetsEqual never
      // overrides the status
      "reconciliation" -> ujson.Obj(
        "distinctPairSetsEqual" -> rec.distinctPairSetsEqual,
        "onlyInCandidates" -> rec.onlyInCandidates.toDouble,
        "onlyInCanonical" -> rec.onlyInCanonical.toDouble,
        "unexplainedRepeatedCandidates" -> rec.unexplainedRepeatedCandidates.toDouble,
        "danglingCandidates" -> rec.danglingCandidates.toDouble,
        "duplicateWorkLine" -> rec.duplicateWorkLine.toDouble
      ),
      // per code, same order as the gate reasons (ascending by code wire name)
      "integrityViolationsByCode" -> ujson.Arr.from(exported.violationsByCode.map { c =>
        ujson.Obj(
          "code" -> c.code,
          "rows" -> c.rows.toDouble,
          "occurrences" -> c.occurrences.toDouble
        )
      }),
      // per (code, cause), ascending by (code, cause) (graph-integrity-violation-v2)
      "integrityViolationsByCause" -> ujson.Arr.from(exported.violationsByCause.map { c =>
        ujson.Obj(
          "code" -> c.code,
          "cause" -> c.cause,
          "rows" -> c.rows.toDouble,
          "occurrences" -> c.occurrences.toDouble
        )
      }),
      "exportManifestSchemaVersion" -> SchemaVersion.ExportManifestV2.value,
      "fileEvidence" -> ("file-checksum-v1 rows in the side files under run_id=<runId>/_checksums " +
        "listed verbatim (writer's own names, no rename) in export-manifest.json checksumFiles " +
        "(executor read-back SHA-256 of the file bytes; never ETags)"),
      "metrics" -> "_metrics/run-metrics.json (module-local; no thresholds)",
      "windows" -> ujson.Arr.from(out.coverage.map { c =>
        val w = c.windowKey.value
        ujson.Obj(
          "windowKey" -> w,
          "graphCompleteness" -> c.graphCompleteness.toString,
          "worksInWindow" -> c.worksInWindow.toDouble,
          "worksCapped" -> c.worksCapped.toDouble,
          "componentStatus" -> out.components.get(w).fold("NO_NODES")(_.status.toString),
          "kcoreStatus" -> out.kcore.get(w).fold("NO_NODES")(_.status.toString),
          "communityStatus" -> out.communities.get(w).fold("NO_NODES")(_.status.toString),
          // v3 (repair-01 job 4): component structure; null unless the window's components
          // CONVERGED (researcherCount: null only for a window without researchers)
          "researcherCount" -> optNum(windowStructure.get(w).map(_.researcherCount.toDouble)),
          "componentCount" -> optNum(
            windowStructure.get(w).flatMap(_.componentCount).map(_.toDouble)
          ),
          "largestComponentSize" -> optNum(
            windowStructure.get(w).flatMap(_.largestComponentSize).map(_.toDouble)
          ),
          "largestComponentCount" -> optNum(
            windowStructure.get(w).flatMap(_.largestComponentCount).map(_.toDouble)
          ),
          "singletonResearcherCount" -> optNum(
            windowStructure.get(w).flatMap(_.singletonResearcherCount).map(_.toDouble)
          ),
          "largestComponentFraction" -> optNum(
            windowStructure.get(w).flatMap(_.largestComponentFraction)
          )
        )
      }),
      // v3 (repair-01 job 10): topic summaries are not produced
      "topicSummaries" -> (
        if topicRows == 0 then "NOT_PRODUCED: topic table empty (D5)"
        else "NOT_PRODUCED: no topic summary template (job 10 topic summaries not implemented)"
      ),
      // v3 (repair-01 job 11): the consumer handoff descriptors (DESCRIBED / NOT_LOADED)
      "consumerHandoff" -> ujson.Obj(
        "status" -> (if gate.passed then "WRITTEN" else "NOT_WRITTEN: gate failed"),
        "exportManifestSha256" -> Hashing.sha256Hex(manifestBytes),
        "files" -> ujson.Arr.from(handoff.map { h =>
          ujson.Obj(
            "consumer" -> h.consumer.toString,
            "path" -> h.path,
            "sha256" -> h.sha256,
            "tables" -> h.tables.toDouble
          )
        })
      ),
      "tables" -> ujson.Arr.from(exported.tables.map { t =>
        val c = exported.checks(t.tableName)
        ujson.Obj(
          "table" -> t.tableName,
          "rows" -> t.rowCount.toDouble,
          "rejected" -> c.rejected.toDouble,
          "files" -> t.fileCount.toDouble,
          "fileSetDigest" -> t.fileSetDigest,
          "logicalContentDigestVersion" -> t.logicalContentDigestVersion,
          "logicalContentDigest" -> t.logicalContentDigest
        )
      })
    )
    writeText(outFs, Path(outPath, "run-summary.json"), ujson.write(summary, indent = 2) + "\n")
    // measurements of this run (module-local, not a core contract)
    val metricsDoc = recorder.stop()
    writeText(
      outFs,
      Path(outPath, "_metrics/run-metrics.json"),
      ujson.write(metricsDoc, indent = 2) + "\n"
    )
    out.coverage.foreach(c =>
      println(s"graphCompleteness ${c.windowKey.value} ${c.graphCompleteness}")
    )
    println(s"runId ${runId.value} gate ${
        if gate.passed then "PASSED" else "FAILED: " + reasons.mkString("; ")
      }")
    exitCode(gate)

  def main(args: Array[String]): Unit =
    val code = run(args.toVector)
    if code != 0 then sys.exit(code)
