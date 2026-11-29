package scholarchain.storage.load

import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable

import scholarchain.core.aws.Clock
import scholarchain.core.enums.{
  ResearcherMetricKind,
  SourceType,
  SummaryDocumentType,
  VectorIndexKind
}
import scholarchain.core.id.{CodePointOrder, Hashing, RunId}
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.*
import scholarchain.core.port.{
  ArtifactRegistry,
  EmbeddingSpec,
  GraphRunInfo,
  ObjectStore,
  PortError,
  PutMode,
  ResearcherMetricCache,
  RunLedger,
  VectorPutResult,
  VectorRecord,
  VectorStore,
  VectorWriter,
  WriteOutcome
}
import scholarchain.core.provenance.{DatasetInput, Provenance, RunManifest}
import scholarchain.storage.aws.{Retry, Sleeper, Ticker}
import scholarchain.storage.neptune.{
  BulkLoadCheck,
  BulkLoadFile,
  BulkLoadJournal,
  BulkLoadJournalView,
  BulkLoadLabelTotal,
  BulkLoadPhase,
  BulkLoadSettings,
  BulkLoadState,
  BulkLoadStatus,
  BulkLoadTransition,
  BulkLoader,
  GremlinCsv,
  LoaderRequest,
  MentionResolutionCounts,
  NeptuneBulkLoadClient,
  NeptuneBulkLoadManifest,
  NeptuneGraphModel
}
import scholarchain.storage.s3.{RunArtifacts, S3Area, S3Layout}
import scholarchain.storage.vectors.{RejectedVectorRecord, VectorBulkWriter, VectorPlanning}

/** A vector source with the index it writes to. `store` is asked for the index layout so that a
  * source whose spec differs from the index is refused before anything is written.
  */
final case class VectorTarget(source: VectorSource, writer: VectorWriter, store: VectorStore)

/** The stores of one load, all injected. `description` says what they are (it is copied into the
  * report and the run manifest). So far it has only ever named fakes, a directory or emulators; a
  * live composition must say truthfully which services its stores are.
  */
final case class LoadTargets(
    objects: ObjectStore,
    layout: S3Layout,
    ledger: RunLedger,
    artifacts: ArtifactRegistry,
    metrics: ResearcherMetricCache,
    vectors: Option[VectorTarget],
    description: String
)

/** Bounded status polling of a submitted bulk load: at most `maxPolls` status reads, `intervalMs`
  * apart (on the injected sleeper). When the polls run out the job is left as it is, the step is
  * recorded FAILED (`BULK_LOAD_STILL_RUNNING`) and a later load resumes polling the same job.
  */
final case class BulkLoadPolling(maxPolls: Int = 120, intervalMs: Long = 5000L)

object BulkLoadPolling:
  val MaxPolls = 720
  val MaxIntervalMs = 60000L

  def check(p: BulkLoadPolling): Either[String, BulkLoadPolling] =
    if p.maxPolls < 1 || p.maxPolls > MaxPolls then Left(s"maxPolls must be within 1..$MaxPolls")
    else if p.intervalMs < 0 || p.intervalMs > MaxIntervalMs then
      Left(s"intervalMs must be within 0..$MaxIntervalMs")
    else Right(p)

/** What a HUMAN decided about a submission journal that the loader will not continue on its own.
  * The default never submits when a job may exist or a load ended badly.
  */
enum BulkLoadResume:
  /** No decision: the loader follows the journal and refuses where a decision is needed. */
  case Automatic

  /** The journal ends with an UNKNOWN submission outcome and a human found the job: poll it. */
  case Adopt(loadId: String)

  /** The journal ends with an UNKNOWN submission outcome and a human verified on the cluster that
    * NO loader job was started: record that and submit again.
    */
  case ConfirmNoJobStarted

  /** The journal ends LOAD_FAILED / LOAD_CANCELLED, or LOADED on a cluster that no longer serves
    * the graph: submit the same files again. With `failOnError` a failed job leaves the rows it
    * loaded before the error in the cluster; what the loader does with IDs that already exist is
    * UNVERIFIED. A human decision, bounded by `BulkLoadJournal.MaxAttempts`.
    */
  case Resubmit

/** THE LIVE PART OF A LOAD: what only a load that is NOT a dry run has. A `LoadOptions` with
  * `dryRun = true` must not carry one, and one with `dryRun = false` must.
  *
  *   - `bulkLoader`: the Neptune bulk-loader calls (the write-side client, its own credentials);
  *   - `servedGraph`: ONE read of the cluster's `GraphRun` pointer (`GraphStore.graphRun`), used
  *     before a submission (is the cluster empty?) and after a completed one (does it serve this
  *     graph?);
  *   - `cluster`: the identity of the target cluster (its endpoint `host:port`); part of the step's
  *     content hash and of the journal's location, so another cluster has another journal;
  *   - `sleeper`: waits between status polls; `writer`: a value unique to this process;
  *   - `polling`, `resume`: see [[BulkLoadPolling]] and [[BulkLoadResume]].
  */
final case class LiveLoad(
    bulkLoader: BulkLoader,
    servedGraph: () => Either[PortError, GraphRunInfo],
    cluster: String,
    sleeper: Sleeper,
    writer: String,
    polling: BulkLoadPolling = BulkLoadPolling(),
    resume: BulkLoadResume = BulkLoadResume.Automatic
)

/** The options of one load.
  *
  *   - `loadRunId`: a fresh run for a new load, or the ID of an interrupted load to resume it;
  *   - `codeRevision` (40-hex git SHA) and `treeState` (`clean` | `dirty`): the code identity of
  *     the run manifest, supplied by the caller (this module reads no repository);
  *   - `dryRun`: recorded in every artifact. The loader itself never decides what its targets are;
  *   - `paperAbstractFromWorkSummary`: see [[VectorPrep]];
  *   - `csvGzip`, `maxCsvFileBytes`: the form of the bulk-load CSV files;
  *   - `bulkLoad`: the configured parameters of the loader request, or placeholders;
  *   - `sourceExportManifestUri`: where the caller read the source export manifest (provenance);
  *   - `graphModelFingerprint`: the fingerprint of the graph model the CSV is written with. It is
  *     ALWAYS the default (`NeptuneGraphModel.fingerprint`); the field exists so that a test can
  *     show that a changed model defeats the cross-run skip.
  *   - `live`: the live part ([[LiveLoad]]). DRY RUN IS THE DEFAULT AND THE ONLY MODE WITHOUT IT:
  *     `dryRun = false` without `live` is refused (`LIVE_LOAD_NOT_AVAILABLE`), `dryRun = true` with
  *     `live` is refused (`DRY_RUN_WITH_LIVE_PART`): a dry run can never submit, and a load that
  *     says it is live always has a bulk loader, a complete loader request and no vector source.
  */
final case class LoadOptions(
    loadRunId: RunId,
    codeRevision: String,
    treeState: String,
    dryRun: Boolean,
    sourceExportManifestUri: String,
    paperAbstractFromWorkSummary: Boolean = true,
    csvGzip: Boolean = false,
    maxCsvFileBytes: Long = 64L * 1024L * 1024L,
    bulkLoad: BulkLoadSettings = BulkLoadSettings.Placeholders,
    graphModelFingerprint: String = NeptuneGraphModel.fingerprint,
    live: Option[LiveLoad] = None
)

/** What a load returns: the report and the wall time on the injected ticker (never stored). */
final case class LoadResult(report: LoadReport, elapsedMs: Long)

/** THE LOADER: one verified exchange into the injected stores, step by step under the run ledger.
  *
  * S3 LAYOUT (S1 `S3Layout`: `<area prefix>runs/<loadRunId>/<relative>`, create-only objects). The
  * six areas and what a Phase 7 load writes into each:
  *   - `raw/`: RESERVED. Source data sets as retrieved belong to the dataset and Hadoop stages; the
  *     loader never writes here;
  *   - `curated/`: the verified INPUT of the load, archived unchanged:
  *     `load-exchange/<converterRunId>/load-exchange-manifest.json`, every listed table file under
  *     the same prefix, and `source-export/<exportRunId>/export-manifest.json`;
  *   - `graph/`: the Neptune bulk load: `neptune/csv/<kind>-<Label>-<n>.csv[.gz]` (ONLY the CSV
  *     files; the loader loads everything under its `source`) and
  *     `neptune/neptune-bulk-load-manifest.json`;
  *   - `semantic-context/`: `texts/chunk-v1-<hex>.txt` (ONE OBJECT PER CHUNK: vector metadata
  *     points at one object by `textS3Uri` and commits to its bytes with `textHash`, so a reader
  *     fetches exactly one text and checks it; no byte-range convention exists), the index
  *     `texts-index.jsonl`, `vector-input/vector-inputs.jsonl` and
  *     `vector-input/vector-input-manifest.json`;
  *   - `reports/`: `run-manifest.json` (core `run-manifest-v1`), `load-report.json`,
  *     `load-report.txt` and `rejected/<name>.jsonl` (`rejected-vector-v1` lines);
  *   - `logs/`: RESERVED. The loader writes no log object in Phase 7.
  * Every object except a text is also registered in the artifact registry (location, SHA-256, size,
  * schema version, kind, source run); the texts are listed by ONE registered index instead of one
  * registry record each.
  *
  * LEDGER STEPS (`storage.load.*`, see [[StepRunner]]), in order:
  *   - `verify` / `exchange`: recorded AFTER verification passed. A failed verification writes
  *     nothing to any store, the ledger included (its run IDs are not trustworthy then);
  *   - `run-manifest` / `run`: written before the first object of the run, i.e. only when a step of
  *     this run actually executes;
  *   - `archive` / `exchange`; `neptune-csv` / `bulk-load` (validation, then CSV, then manifest);
  *     `metric-cache` / `<table>` for the five metric tables; `semantic-text` / `semantic_summary`;
  *     `vector-input` / `semantic_summary`; `vectors` / `<index name>` ONLY when a vector source is
  *     injected (never in a live load); `neptune-submit` / `bulk-load` ONLY in a live load (see
  *     LIVE LOAD below); `report` / `run`.
  * WITHOUT A VECTOR SOURCE no `vectors` entry exists at all: the ledger never says that vectors
  * were loaded. The vector-input manifest then carries `NOT_EMBEDDED_PHASE_8`.
  *
  * THE GRAPH RUN. The `GraphRun` vertex carries `NeptuneGraphModel.graphContentRunId(export run,
  * exchange manifest hash)`, an identifier of the graph CONTENT, never the load run: every load of
  * one exchange writes byte-identical CSV files (the `GraphRun` file included), so repeating a load
  * cannot leave two pointer vertices. Loading a DIFFERENT export, or a RE-CONVERSION of the same
  * export (a new converter run gives a new exchange manifest hash, hence a new `graphRunId`), into
  * a cluster that already serves a graph would add a second `GraphRun` vertex; reads then fail
  * closed (`Malformed`). That is NOT supported by this loader: replacing a served graph is a human
  * decision.
  *
  * MISSING OBJECTS: 404 OR 403 (which one a prefix-conditioned `s3:ListBucket` grant gives is
  * UNVERIFIED until a live run). Four places of a load depend on a missing object being reported as
  * ABSENT: the run-manifest read (`runManifest`), `readBack`, `refuseIfEndedWithFailedSteps` and
  * the submission journal of a live load. The policy stays prefix-strict, and the S3 adapter
  * (`s3.S3ObjectStore`) reports absence under both answers: a 404, or a 403 that ONE authorized
  * listing of the exact key confirms. Nothing in this loader treats a denial as absence: a 403 that
  * the listing does not confirm (listing denied or failed, or the object exists but may not be
  * read) stays `AccessDenied`, and the load then fails closed at that step with nothing written by
  * it.
  *
  * IDEMPOTENCY. Content hashes ([[Loader.stepHash]]) name the INPUT of a step (exchange manifest
  * hash, verified table digests, source export run), the loader's step version, the graph-model
  * fingerprint or metadata-mapping version, every option that changes the output and `dryRun`;
  * never the load run. A second load of the same exchange therefore finds every step either final
  * in its own run (`ALREADY_DONE_THIS_RUN`) or succeeded in an earlier run (`SKIPPED_UNCHANGED`),
  * and writes no object, no metric row, no artifact record and no vector; a NEW run only adds its
  * own ledger entries. A resumed run repeats the unfinished step; all of its writes are create-only
  * or idempotent, and a DIFFERENT value under an existing key fails the step (`ConditionFailed`),
  * recorded in the ledger, with nothing overwritten.
  *
  * FAILURES. A step failure ends the load (`Left`), except REJECTED VECTORS and rejected vector
  * inputs: they are written as `rejected-vector-v1` lines, the step's ledger entry is FAILED with
  * the rejection codes and counts, and the load continues to its report (outcome
  * `COMPLETED_WITH_FAILED_STEPS`).
  *
  * STALE VECTORS of earlier exports (handoff V5) are NOT removed: no delete contract exists.
  *
  * LIVE LOAD (`dryRun = false` WITH `LoadOptions.live`). DISABLED BY DEFAULT and NEVER RUN AGAINST
  * AWS: it has only ever run against in-memory stores and in-process emulators. This class refuses
  * `dryRun = false` unless a caller composed the live part explicitly. The composers are: ONE entry
  * point, `RunLoad --live`, behind its own independent gates (mode flag, enablement variable,
  * target configuration, a human-written authorization file, explicit runtime bounds, credentials);
  * and TEST code: the gated `J5LiveLoadIT` (the only test that would reach real services) and the
  * offline suites over fakes and emulators (`LiveLoadSuite`, `BoundedLoadIntegrationSuite`,
  * `RunLoadLiveSuite`, `RealArtifactDryRunSuite`). This class's own gates, all checked BEFORE
  * anything is written (`preconditions`): the live part is present; the loader request is complete
  * (configured prefix, role ARN, region); NO vector source (a live load never writes
  * `SYNTHETIC-TEST-ONLY` vectors, and no real embedding source exists: the vector stage ends at the
  * vector inputs, `NOT_EMBEDDED_PHASE_8`); polling bounds in range. A dry run with a live part is
  * refused too, so a dry run can never submit.
  *
  * A live load runs the same steps, then ONE more before the report: `storage.load.neptune-submit`
  * / `bulk-load`, never skipped across runs. It works on the SUBMISSION JOURNAL of the GRAPH
  * CONTENT on the target cluster (`neptune.BulkLoadJournal`): create-only records
  * `<graph prefix>runs/<graphRunId>/neptune/submission/cluster-<hex>/transition-<nnnn>.json`, where
  * `graphRunId` is the graph content id (`NeptuneGraphModel.graphContentRunId`: the export run and
  * the exchange manifest hash; a deterministic id of `run-<uuid>` form, NOT a load run) and `<hex>`
  * names the cluster endpoint. The journal is therefore the same for EVERY load of one exchange
  * into one cluster, whatever the load run and however the files were packaged (CSV options, loader
  * version): re-packaged files find the earlier journal and obey it. Each record names the files it
  * is about (`bulkLoadId`, `sourceUri`, `preparedByLoadRunId`). The bulk-load manifest itself stays
  * `PREPARED_NOT_SUBMITTED`, it describes files. States and rules:
  *   - EMPTY journal: read the cluster's `GraphRun` pointer. Only a cluster WITHOUT A READABLE
  *     POINTER is submitted to (`CLUSTER_SERVES_ANOTHER_GRAPH`,
  *     `CLUSTER_ALREADY_SERVES_THIS_GRAPH`, `CLUSTER_STATE_UNREADABLE` refuse). PRECISELY: "empty"
  *     means that the pointer read returned NO row. It does not prove that the cluster holds no
  *     data: a cluster with elements but no `GraphRun` vertex reads as empty, and so would a read
  *     template that silently matches nothing on a real engine (the templates have never been
  *     evaluated by one). PRECONDITIONS of a live load, which this code cannot check:
  *     `NeptuneLiveIT` has passed on a scratch cluster first (so the pointer read is known to
  *     work), and a human names the cluster and knows it to be empty. Then `SUBMIT_INTENT` is
  *     recorded, `POST /loader` is sent ONCE with the manifest's request (the configured loader
  *     role ARN), and the answer is recorded: `SUBMITTED` (job ID), `SUBMIT_REFUSED` (the service
  *     refused: no job), or `SUBMIT_OUTCOME_UNKNOWN` (timeout, transport failure, 5xx, unreadable
  *     reply: a job MAY run);
  *   - `SUBMITTED` / `IN_PROGRESS` (a load FOUND IN PROGRESS): nothing is submitted; the recorded
  *     job is polled, at most `polling.maxPolls` times, `polling.intervalMs` apart, inside the
  *     load's time bound. Each change of the loader's status word is recorded (`IN_PROGRESS`). The
  *     end is `LOADED` (`LOAD_COMPLETED`; then the pointer is read back and must be this graph's),
  *     `LOAD_FAILED` or `LOAD_CANCELLED` (with the loader's error codes and its RAW status word; a
  *     `LOAD_*` word this client does not know is recorded as FAILED, fail-safe, with a note, so a
  *     human can decide). Polls used up: `BULK_LOAD_STILL_RUNNING`, the job is left alone and the
  *     next load resumes polling it;
  *   - `LOADED`: NEVER submitted again. The step only checks that the cluster still serves the
  *     graph (`GRAPH_POINTER_NOT_SERVED` otherwise). `LOADED` with OTHER prepared files of this
  *     graph content: nothing is submitted (`BULK_LOAD_LOADED_FROM_OTHER_FILES`); loading the new
  *     files as well is a human decision (`BulkLoadResume.Resubmit`);
  *   - `LOAD_FAILED` / `LOAD_CANCELLED` (a load FOUND FAILED): nothing is submitted
  *     (`BULK_LOAD_PREVIOUSLY_FAILED`). With `failOnError` the rows loaded before the error stay in
  *     the cluster, so submitting again is a human decision: `BulkLoadResume.Resubmit`;
  *   - `SUBMIT_INTENT` / `SUBMIT_OUTCOME_UNKNOWN` (the process died, or the answer was lost):
  *     nothing is submitted (`BULK_LOAD_OUTCOME_UNKNOWN`) until a human looked at the cluster and
  *     chose `BulkLoadResume.Adopt(job id)` or `BulkLoadResume.ConfirmNoJobStarted`;
  *   - `SUBMIT_REFUSED` / `SUBMIT_ABANDONED`: no job exists; the next load submits again;
  *   - at most `BulkLoadJournal.MaxAttempts` submissions per graph content and cluster, ever; a
  *     record another writer appended first stops this run (`BULK_LOAD_CONCURRENT_WRITER`); a
  *     record of another graph content or cluster in the journal fails the step
  *     (`BULK_LOAD_JOURNAL_FOREIGN`).
  * Every such outcome except `LOADED` with the pointer served is a SOFT failure: the step's ledger
  * entry is FAILED with the code, the report is still written (`COMPLETED_WITH_FAILED_STEPS`) and
  * states the journal (`LoadReport.bulkLoad`), and a NEW load run continues the SAME journal,
  * because it lies with the graph content and the cluster, not with the run. LIMITS: the journal
  * needs the object store to report an absent key as absent (see MISSING OBJECTS above; a denial it
  * cannot confirm stops the step before any request to the loader). The pointer read uses the
  * openCypher read template, UNVERIFIED on Neptune: an ERROR from it refuses the submission, but a
  * template that returned no row for a non-empty cluster would be read as "empty" (see the
  * preconditions above).
  *
  * CREDENTIALS THAT EXPIRE DURING A LOAD. Every adapter asks the credentials provider per request.
  * An expired-credential answer (S3 `ExpiredToken`, DynamoDB `ExpiredTokenException`; for Neptune
  * the answer is UNVERIFIED and any 403 is treated the same) is `AccessDenied`: never retried,
  * never taken for "absent". The step in progress fails; because the SAME credentials sign the
  * ledger and the report, its ledger entry usually STAYS `STARTED` (the FAILED write is refused
  * too) and NO report is written: the load ends as a failure (`Left`), not as
  * `COMPLETED_WITH_FAILED_STEPS`, and nothing written says that the step or the load succeeded.
  * RESUME with fresh credentials, under the same run id (the STARTED step is the next attempt) or a
  * new one: steps that succeeded are skipped; the interrupted step is redone, and what it had
  * already written is recognised as done (objects: create-only with the same bytes; metric rows:
  * the same row is `skippedUnchanged`; artifact records: the same record), never as a conflict. The
  * bulk load: expiry before the journal's `SUBMIT_INTENT` submits nothing; expiry between the
  * intent and the recorded answer leaves the journal at `SUBMIT_INTENT`, i.e. an UNKNOWN outcome
  * that only a human decision continues; expiry while polling leaves the job recorded and the next
  * load polls it. No path submits twice.
  */
final class Loader(
    targets: LoadTargets,
    options: LoadOptions,
    clock: Clock,
    ticker: Ticker,
    retry: Retry
):
  import Loader.*

  private val run = options.loadRunId
  private val artifacts = RunArtifacts(targets.objects, targets.artifacts, targets.layout)

  private final class Retries:
    var count = 0
    def apply[A](op: => Either[PortError, A]): Either[PortError, A] =
      var attempts = 0
      val result = retry {
        attempts += 1
        op
      }
      count += attempts - 1
      result

  def load(x: VerifiedExchange): Either[LoadFailure, LoadResult] =
    val started = ticker.nanos()
    def elapsed: Long = Ticker.elapsedMs(started, ticker.nanos())
    preconditions(x).flatMap(_ => Session(x, () => elapsed).execute()).map(LoadResult(_, elapsed))

  private def preconditions(x: VerifiedExchange): Either[LoadFailure, Unit] =
    def refuse(code: String, detail: String) = Left(LoadFailure.refused(code, detail))
    if !options.dryRun && options.live.isEmpty then
      // a load that claims not to be a dry run must come with its live part; nothing in this class
      // can build one. It has to be composed explicitly by a caller (`RunLoad --live` behind its
      // gates, or the gated `J5LiveLoadIT`)
      refuse(
        "LIVE_LOAD_NOT_AVAILABLE",
        "dryRun = false needs an explicitly composed live part (LoadOptions.live); without it " +
          "only a dry run (dryRun = true) is possible"
      )
    else if options.dryRun && options.live.nonEmpty then
      refuse(
        "DRY_RUN_WITH_LIVE_PART",
        "a dry run never carries a bulk loader: nothing is submitted"
      )
    else if options.live.nonEmpty && !options.bulkLoad.complete then
      refuse(
        "BULK_LOAD_SETTINGS_INCOMPLETE",
        "a live load needs neptune.bulkLoadS3Prefix, neptune.loaderRoleArn and the region"
      )
    else if options.live.nonEmpty && targets.vectors.nonEmpty then
      // no real embedding source exists in Phase 7, and SYNTHETIC-TEST-ONLY vectors must never
      // reach a real index: a live load prepares texts and vector inputs and records the vector
      // stage as NOT_EMBEDDED_PHASE_8
      refuse(
        "LIVE_VECTORS_NOT_AVAILABLE",
        "a live load takes no vector source: synthetic vectors are for dry runs and tests only, " +
          "and no real embedding source exists (the vector stage is recorded as not embedded)"
      )
    else if options.live.exists(l => BulkLoadPolling.check(l.polling).isLeft) then
      refuse("BAD_POLLING", "the bulk-load polling bounds are out of range")
    else if options.live.exists(l =>
        l.cluster.isBlank || l.writer.isBlank || l.cluster.length > 300 || l.writer.length > 64
      )
    then refuse("BAD_LIVE_PART", "the live part needs a cluster identity and a writer value")
    else if run == x.converterRunId || run == x.sourceExportRunId then
      refuse("BAD_RUN_ID", "the load run must differ from the converter run and the export run")
    else if !options.codeRevision.matches("[0-9a-f]{40}") then
      refuse("BAD_CODE_REVISION", "codeRevision must be a 40-hex git SHA")
    else if options.treeState != "clean" && options.treeState != "dirty" then
      refuse("BAD_TREE_STATE", "treeState must be clean or dirty")
    else if options.maxCsvFileBytes < 1024 then
      refuse("BAD_CSV_BOUND", "maxCsvFileBytes must be at least 1024")
    else
      x.require(ExchangeTables.Required).flatMap { _ =>
        targets.vectors match
          case None    => Right(())
          case Some(t) =>
            val spec = t.source.spec
            if EmbeddingSpec.validate(spec, "spec").nonEmpty then
              refuse("VECTOR_SPEC_INVALID", "the vector source has an invalid embedding spec")
            else if !spec.modelId.contains("SYNTHETIC-TEST-ONLY") then
              // real embedding generation is Phase 8; until then only labelled test vectors exist
              refuse(
                "VECTOR_SOURCE_NOT_ALLOWED",
                "Phase 7 accepts only a vector source whose model ID says SYNTHETIC-TEST-ONLY"
              )
            else if VectorIndexKind.values.exists(k => !t.store.indexSpec(k).compatible(spec)) then
              refuse(
                "VECTOR_SPEC_MISMATCH",
                "the vector source's spec is not the layout of the target indexes"
              )
            else Right(())
      }

  /** The state of one invocation. */
  private final class Session(x: VerifiedExchange, elapsedMs: () => Long):
    private val converter = x.converterRunId
    private val exportRun = x.sourceExportRunId
    private val supportRef = s"load-exchange-manifest-sha256:${x.manifestSha256}"
    private val runner = StepRunner(targets.ledger, run, Vector(converter, exportRun), supportRef)
    private val steps = mutable.ArrayBuffer.empty[StepReport]
    private var manifestWritten = false
    private val modelLabel: String =
      targets.vectors.fold(VectorInputManifest.NotEmbeddedModel)(_.source.spec.modelLabel)
    private val embeddingStatus: String =
      if targets.vectors.isEmpty then VectorInputManifest.NotEmbedded
      else VectorInputManifest.SyntheticTestOnly

    private val parameters: Map[String, String] = Map(
      "load.dryRun" -> options.dryRun.toString,
      "load.scratchCandidate" -> x.scratchCandidate.toString,
      "load.dataScope" -> x.dataScope.toString,
      "load.treeState" -> options.treeState,
      "load.targets" -> LoadText.bounded(targets.description, 200),
      "load.paperAbstractFromWorkSummary" -> options.paperAbstractFromWorkSummary.toString,
      "load.embeddingModel" -> modelLabel,
      "load.embeddingStatus" -> embeddingStatus,
      "load.stepVersion" -> StepRunner.StepVersion,
      "load.graphModelFingerprint" -> options.graphModelFingerprint,
      "load.vectorMappingVersion" -> VectorPrep.MappingVersion,
      "load.csvDialect" -> GremlinCsv.Dialect,
      "load.csvGzip" -> options.csvGzip.toString,
      "load.maxCsvFileBytes" -> options.maxCsvFileBytes.toString,
      "load.neptune.loaderRequestComplete" -> options.bulkLoad.complete.toString,
      "load.bounds.maxFileBytes" -> x.bounds.maxFileBytes.toString,
      "load.bounds.maxRowsPerTable" -> x.bounds.maxRowsPerTable.toString,
      "load.bounds.maxTotalRows" -> x.bounds.maxTotalRows.toString,
      "load.bounds.maxDurationMs" -> x.bounds.maxDurationMs.toString
    ) ++ options.live.fold(Map.empty[String, String])(l =>
      Map(
        "load.live.cluster" -> LoadText.bounded(l.cluster, 200),
        "load.live.bulkLoadMaxPolls" -> l.polling.maxPolls.toString,
        "load.live.bulkLoadPollIntervalMs" -> l.polling.intervalMs.toString
      )
    )
    private val configHash: String =
      LoadText.contentHash(
        "storage.load.config",
        parameters.toVector.sortBy(_._1).map((k, v) => s"$k=$v")*
      )

    /** The content hash of a step: see [[Loader.stepHash]]. */
    private def stepHash(step: String, parts: String*): String =
      Loader.stepHash(step, options.dryRun, parts*)

    /** The identifier of the graph content this exchange produces (the `GraphRun` vertex): the same
      * for every load run of this exchange, see `NeptuneGraphModel.graphContentRunId`.
      */
    private val graphContentId: RunId =
      NeptuneGraphModel.graphContentRunId(exportRun, x.manifestSha256)

    private def limitationsWith(bulkLoadState: Option[String]): Vector[String] =
      LoadReport.limitationsOf(
        options.dryRun,
        LoadText.bounded(targets.description, 400),
        x.scratchCandidate,
        embeddingStatus,
        options.paperAbstractFromWorkSummary,
        x.stats.find(_.tableName == ExchangeTables.MentionResolutions.name).map(_.rows),
        x.stats.find(_.tableName == "topic").map(_.rows),
        x.stats.find(_.tableName == ExchangeTables.MentionDecisionLinks.name).map(_.rows),
        bulkLoadState
      )

    /** The limitations of a record written BEFORE the submission step (or of a dry run). */
    private val limitations: Vector[String] = limitationsWith(None)

    private def provenance(step: String): Provenance =
      Provenance(
        SourceType.SCHOLARCHAIN,
        inputRunIds = Vector(converter, exportRun),
        supportRef = Some(supportRef),
        step = step,
        stepVersion = StepRunner.StepVersion,
        runId = run
      )

    private def deadline(where: String): Either[LoadFailure, Unit] =
      val ms = elapsedMs()
      if ms > x.bounds.maxDurationMs then
        Left(
          LoadFailure.bounds(s"the load took $ms ms > ${x.bounds.maxDurationMs} (before $where)")
        )
      else Right(())

    /** One ledger step; an executing step first makes sure the run manifest exists. */
    private def step(name: String, loadKey: String, contentHash: String, crossRunSkip: Boolean)(
        body: () => Either[LoadFailure, StepResult]
    ): Either[LoadFailure, StepReport] =
      deadline(name).flatMap { _ =>
        runner
          .run(name, loadKey, contentHash, crossRunSkip)(() => runManifest().flatMap(_ => body()))
          .map { r =>
            steps += r
            r
          }
      }

    private def put(
        retries: Retries,
        area: S3Area,
        relative: String,
        bytes: Array[Byte],
        contentType: String,
        schema: String,
        kind: String,
        sourceRun: RunId
    ): Either[LoadFailure, WriteOutcome] =
      retries(artifacts.put(area, run, relative, bytes, contentType, schema, kind, Some(sourceRun)))
        .map(_.objectOutcome)
        .left
        .map(LoadFailure.ofPort(s"$kind ${LoadText.shown(relative)}", _))

    private def uriOf(area: S3Area, owner: RunId, relative: String): Either[LoadFailure, String] =
      targets.layout
        .runKey(area, owner, relative)
        .map(_.s3Uri)
        .left
        .map(e => LoadFailure.step("INVALID_OBJECT_KEY", e))

    private def encoded[T](value: T)(using RecordCodec[T]): Either[LoadFailure, Array[Byte]] =
      Wire
        .encode(value)
        .map(l => (l + "\n").getBytes(UTF_8))
        .left
        .map(fs => LoadFailure.step("RECORD_NOT_ENCODABLE", LoadText.findings(fs)))

    private def readBack[T](area: S3Area, owner: RunId, relative: String)(using
        RecordCodec[T]
    ): Either[LoadFailure, (T, String)] =
      for
        key <- targets.layout
          .runKey(area, owner, relative)
          .left
          .map(e => LoadFailure.step("INVALID_OBJECT_KEY", e))
        bytes <- targets.objects
          .get(key, MaxManifestBytes)
          .left
          .map(LoadFailure.ofPort(s"read ${LoadText.shown(relative)}", _))
          .flatMap(
            _.toRight(
              LoadFailure.step(
                "EARLIER_OUTPUT_MISSING",
                s"${LoadText.shown(relative)} of run ${owner.value} is not in the object store"
              )
            )
          )
        value <- Wire
          .decode[T](new String(bytes, UTF_8).stripSuffix("\n"))
          .left
          .map(fs => LoadFailure.step("EARLIER_OUTPUT_INVALID", LoadText.findings(fs)))
      yield (value, key.s3Uri)

    // ------------------------------------------------------------ run manifest

    private def manifestOf(createdAt: String): RunManifest =
      RunManifest(
        runId = run,
        parentRunIds = Vector(converter, exportRun),
        step = "storage.load",
        stepVersion = StepRunner.StepVersion,
        codeRevision = options.codeRevision,
        configVersion = 1,
        configHash = configHash,
        inputs = Vector(
          DatasetInput(
            SourceType.SCHOLARCHAIN,
            converter.value,
            s"sha256:${x.manifestSha256}",
            x.source.uri + LoadExchangeManifest.FileName,
            selection = Some("tables: " + x.tables.map(_.tableName).mkString(","))
          ),
          DatasetInput(
            SourceType.SCHOLARCHAIN,
            exportRun.value,
            s"sha256:${x.sourceExportManifestSha256}",
            options.sourceExportManifestUri
          )
        ),
        parameters = parameters,
        outputSchemaVersions =
          if options.live.isEmpty then OutputSchemaVersions
          else OutputSchemaVersions :+ BulkLoadTransition.Schema.value,
        createdAt = createdAt
      )

    /** Writes the run manifest once per run, before the first object of the run. A manifest left by
      * an interrupted attempt is kept (its `createdAt` is the run's) when it describes this load.
      */
    private def runManifest(): Either[LoadFailure, Unit] =
      if manifestWritten then Right(())
      else
        val retries = Retries()
        deadline(Steps.RunManifest)
          .flatMap { _ =>
            val hash = stepHash(Steps.RunManifest, configHash)
            runner.run(Steps.RunManifest, "run", hash, crossRunSkip = false) { () =>
              val fresh = manifestOf(clock.now().toString)
              for
                key <- targets.layout
                  .runKey(S3Area.REPORTS, run, RunManifestName)
                  .left
                  .map(e => LoadFailure.step("INVALID_OBJECT_KEY", e))
                existing <- retries(targets.objects.get(key, MaxManifestBytes)).left
                  .map(LoadFailure.ofPort("run manifest", _))
                manifest <- existing match
                  case None        => Right(fresh)
                  case Some(bytes) =>
                    Wire
                      .decode[RunManifest](new String(bytes, UTF_8).stripSuffix("\n"))
                      .toOption
                      .filter(_.copy(createdAt = fresh.createdAt) == fresh)
                      .toRight(
                        LoadFailure.step(
                          "RUN_MANIFEST_CONFLICT",
                          "a different run manifest exists for this run; nothing was overwritten"
                        )
                      )
                bytes <- encoded(manifest)
                _ <- put(
                  retries,
                  S3Area.REPORTS,
                  RunManifestName,
                  bytes,
                  JsonType,
                  "run-manifest-v1",
                  "run-manifest",
                  exportRun
                )
              yield StepResult(Map("objects" -> 1L, "bytes" -> bytes.length.toLong), retries.count)
            }
          }
          .flatMap { r =>
            steps += r
            if r.done then
              manifestWritten = true
              Right(())
            else Left(LoadFailure.step("RUN_MANIFEST_FAILED", "the run manifest step did not end"))
          }

    // ------------------------------------------------------------ steps

    private def verifyStep(): Either[LoadFailure, StepReport] =
      deadline(Steps.Verify).flatMap { _ =>
        // no object is written by this step, so it does not need the run manifest
        runner
          .run(
            Steps.Verify,
            "exchange",
            stepHash(Steps.Verify, x.manifestSha256, x.sourceExportManifestSha256),
            crossRunSkip = false
          ) { () =>
            Right(
              StepResult(
                Map(
                  "tables" -> x.tables.size.toLong,
                  "rows" -> x.totalRows,
                  "files" -> x.totalFiles.toLong,
                  "storedBytes" -> x.totalStoredBytes
                )
              )
            )
          }
          .map { r =>
            steps += r
            r
          }
      }

    private def archiveStep(): Either[LoadFailure, StepReport] =
      val hash = stepHash(Steps.Archive, x.manifestSha256, x.sourceExportManifestSha256)
      step(Steps.Archive, "exchange", hash, crossRunSkip = true) { () =>
        val retries = Retries()
        var objects = 0L
        var bytes = 0L
        var created = 0L
        def one(outcome: WriteOutcome, size: Int): Unit =
          objects += 1
          bytes += size
          if outcome == WriteOutcome.Created then created += 1
        val base = s"load-exchange/${converter.value}/"
        for
          a <- put(
            retries,
            S3Area.CURATED,
            base + LoadExchangeManifest.FileName,
            x.manifestBytes,
            JsonType,
            "load-exchange-manifest-v1",
            "load-exchange-manifest",
            converter
          )
          _ = one(a, x.manifestBytes.length)
          b <- put(
            retries,
            S3Area.CURATED,
            s"source-export/${exportRun.value}/export-manifest.json",
            x.sourceManifestBytes,
            JsonType,
            "export-manifest-v2",
            "export-manifest",
            exportRun
          )
          _ = one(b, x.sourceManifestBytes.length)
          _ <- x.tables.foldLeft[Either[LoadFailure, Unit]](Right(())) { (acc, t) =>
            t.files.foldLeft(acc) { (inner, ref) =>
              for
                _ <- inner
                _ <- deadline(Steps.Archive)
                content <- x.fileBytes(ref)
                outcome <- put(
                  retries,
                  S3Area.CURATED,
                  base + ref.path,
                  content,
                  if ref.compression == scholarchain.core.enums.LoadCompression.GZIP then
                    GremlinCsv.GzipContentType
                  else NdjsonType,
                  t.rowSchemaVersion,
                  "load-exchange-table-file",
                  converter
                )
              yield one(outcome, content.length)
            }
          }
        yield StepResult(
          Map(
            "objects" -> objects,
            "bytes" -> bytes,
            "created" -> created,
            "alreadyPresent" -> (objects - created)
          ),
          retries.count
        )
      }

    /** Everything that determines the prepared files and the loader request. */
    private def graphHashParts: Vector[String] =
      val settings = options.bulkLoad
      Vector(
        x.manifestSha256,
        options.graphModelFingerprint,
        GremlinCsv.Dialect,
        LoaderRequest.UpdateSingleCardinalityProperties,
        LoaderRequest.Parallelism,
        LoaderRequest.QueueRequest,
        options.csvGzip.toString,
        options.maxCsvFileBytes.toString,
        settings.sourcePrefix.getOrElse("-"),
        settings.iamRoleArn.getOrElse("-"),
        settings.region.getOrElse("-")
      )

    private def graphStep(): Either[LoadFailure, StepReport] =
      val settings = options.bulkLoad
      val hash = stepHash(Steps.NeptuneCsv, graphHashParts*)
      step(Steps.NeptuneCsv, "bulk-load", hash, crossRunSkip = true) { () =>
        val retries = Retries()
        val loadPath = s"${S3Layout.RunsSegment}/${run.value}/$CsvDirectory"
        for
          validation <- GraphValidator.validate(
            x,
            GraphParams(graphContentId, exportRun, x.scratchCandidate, x.dataScope)
          )
          _ <- Either.cond(
            validation.passed,
            (),
            LoadFailure.step(
              "GRAPH_VALIDATION_FAILED",
              validation.failed
                .map(c => s"${c.name}=${c.violations} (${c.examples.take(1).mkString})")
                .mkString(", ")
            )
          )
          prefixUri <- uriOf(S3Area.GRAPH, run, CsvDirectory + "x").map(_.dropRight(1))
          _ <- Either.cond(
            settings.sourcePrefix.forall(_ =>
              LoaderRequest.source(settings, loadPath) == prefixUri
            ),
            (),
            LoadFailure.refused(
              "BULK_LOAD_PREFIX_MISMATCH",
              "neptune.bulkLoadS3Prefix does not point at the graph area the CSV is written to"
            )
          )
          written <- GraphEmit.Groups
            .foldLeft[Either[LoadFailure, (Vector[BulkLoadFile], Vector[BulkLoadLabelTotal])]](
              Right((Vector.empty, Vector.empty))
            ) { (acc, group) =>
              for
                done <- acc
                _ <- deadline(Steps.NeptuneCsv)
                built <- GraphEmit.lines(group, x, validation)
                (lines, stats) = built
                files = GremlinCsv.files(
                  group.kind,
                  group.label,
                  group.header,
                  GremlinCsv.sorted(lines).map(_._2),
                  options.maxCsvFileBytes,
                  options.csvGzip
                )
                refs <- files.foldLeft[Either[LoadFailure, Vector[BulkLoadFile]]](
                  Right(Vector.empty)
                ) { (inner, f) =>
                  inner.flatMap { v =>
                    put(
                      retries,
                      S3Area.GRAPH,
                      CsvDirectory + f.name,
                      f.bytes,
                      if f.gzip then GremlinCsv.GzipContentType else GremlinCsv.ContentType,
                      CsvSchema,
                      "neptune-bulk-load-csv",
                      exportRun
                    ).map { _ =>
                      v :+ BulkLoadFile(
                        f.name,
                        group.kind,
                        group.label,
                        f.rows,
                        f.bytes.length.toLong,
                        f.sha256Hex,
                        f.gzip
                      )
                    }
                  }
                }
              yield (
                done._1 ++ refs,
                done._2 :+ BulkLoadLabelTotal(
                  group.kind,
                  group.label,
                  stats.rows,
                  refs.size,
                  refs.map(_.sizeBytes).sum,
                  stats.maxRecordBytes,
                  stats.emptyStrings,
                  stats.valuesWithBackslash,
                  stats.valuesWithSemicolon,
                  stats.valuesWithLineBreak,
                  stats.valuesWithNonAscii
                )
              )
            }
          (files, totals) = written
          manifest = NeptuneBulkLoadManifest(
            dryRun = options.dryRun,
            scratchCandidate = x.scratchCandidate,
            dataScope = x.dataScope,
            loadStatus = NeptuneBulkLoadManifest.PreparedNotSubmitted,
            reloadIdempotency = NeptuneBulkLoadManifest.Unverified,
            bulkLoadId = NeptuneBulkLoadManifest.idOf(exportRun, x.manifestSha256, files),
            readSideStatus = NeptuneBulkLoadManifest.ReadSideUnverified,
            graphRunId = graphContentId,
            loadRunId = run,
            sourceExportRunId = exportRun,
            sourceExportManifestSha256 = x.sourceExportManifestSha256,
            exchangeRunId = converter,
            exchangeManifestSha256 = x.manifestSha256,
            policyVersion = validation.info.policyVersion,
            windows = validation.info.windows,
            csvDialect = GremlinCsv.Dialect,
            csvPrefixUri = prefixUri,
            files = files,
            totals = totals,
            checks = validation.checks.map(c =>
              BulkLoadCheck(c.name, c.severity.toString, c.examined, c.violations)
            ),
            worksWithVenueId = validation.worksWithVenueId,
            worksWithoutVenueId = validation.worksWithoutVenueId,
            worksWithVenueIdButNoVenueRow = validation.worksWithVenueIdButNoVenueRow,
            loaderRequestJson = ujson.write(LoaderRequest.json(settings, loadPath)),
            loaderRequestComplete = settings.complete,
            provenance = provenance(Steps.NeptuneCsv),
            mentionResolution = Some(
              MentionResolutionCounts(
                validation.mentionResolutionsResolved,
                validation.mentionResolutionsUnresolved,
                validation.mentionDecisionLinkRows,
                validation.mentionDecisionLinkRowsJoined
              )
            ),
            edgeLabelsNotBuilt = NeptuneGraphModel.Reserved
          )
          bytes <- encoded(manifest)
          _ <- put(
            retries,
            S3Area.GRAPH,
            BulkLoadManifestName,
            bytes,
            JsonType,
            NeptuneBulkLoadManifest.Schema.value,
            "neptune-bulk-load-manifest",
            exportRun
          )
        yield
          val labelCounts = totals.map(t => s"${t.kind}.${t.label}" -> t.rows).toMap
          StepResult(
            labelCounts ++ Map(
              "vertices" -> totals.filter(_.kind == GraphEmit.VertexKind).map(_.rows).sum,
              "edges" -> totals.filter(_.kind == GraphEmit.EdgeKind).map(_.rows).sum,
              "csvFiles" -> files.size.toLong,
              "csvBytes" -> files.map(_.sizeBytes).sum,
              "mentionResolutionsResolved" -> validation.mentionResolutionsResolved,
              "mentionResolutionsUnresolved" -> validation.mentionResolutionsUnresolved,
              "mentionDecisionLinkRowsNotLoaded" -> validation.mentionDecisionLinkRows,
              "checks" -> validation.checks.size.toLong,
              "warnings" -> validation.checks
                .filter(_.severity == CheckSeverity.WARN)
                .map(_.violations)
                .sum
            ),
            retries.count
          )
      }

    private def metricStep[T](table: TableRef[T], kind: ResearcherMetricKind)(
        wrap: T => ResearcherMetricRow
    ): Either[LoadFailure, StepReport] =
      val digest = x.digestOf(table.name).getOrElse("-")
      val hash = stepHash(Steps.MetricCache, exportRun.value, table.name, digest)
      step(Steps.MetricCache, table.name, hash, crossRunSkip = true) { () =>
        val retries = Retries()
        val counts = mutable.LinkedHashMap[String, Long](
          "rows" -> 0L,
          "written" -> 0L,
          "skippedUnchanged" -> 0L,
          "batches" -> 0L
        )
        def add(name: String, n: Long): Unit = counts(name) = counts.getOrElse(name, 0L) + n
        var batch = Vector.empty[ResearcherMetricRow]
        def flush(): Either[LoadFailure, Unit] =
          if batch.isEmpty then Right(())
          else
            val rows = batch
            batch = Vector.empty
            deadline(Steps.MetricCache).flatMap { _ =>
              retries(targets.metrics.put(exportRun, rows))
                .map { r =>
                  add("written", r.written.toLong)
                  add("skippedUnchanged", r.skippedUnchanged.toLong)
                  add("batches", 1)
                }
                .left
                .map(LoadFailure.ofPort(s"metric cache ${kind.tableName}", _))
            }
        x.rows(table) { (_, row) =>
          val wrapped = wrap(row)
          add("rows", 1)
          wrapped match
            case ResearcherMetricRow.CommunityMember(r) => add(s"communityStatus.${r.status}", 1)
            case ResearcherMetricRow.Bridge(r) => add(s"communityStatus.${r.communityStatus}", 1)
            case _                             => ()
          batch = batch :+ wrapped
          if batch.size >= MetricBatch then flush() else Right(())
        }.flatMap(_ => flush())
          .map(_ => StepResult(counts.toMap, retries.count))
      }

    private def metricSteps(): Either[LoadFailure, Unit] =
      val T = ExchangeTables
      for
        _ <- metricStep(T.Metrics, ResearcherMetricKind.COLLABORATION_METRICS)(
          ResearcherMetricRow.Metrics(_)
        )
        _ <- metricStep(T.Components, ResearcherMetricKind.COMPONENT_MEMBERSHIP)(
          ResearcherMetricRow.Component(_)
        )
        _ <- metricStep(T.CommunityMembers, ResearcherMetricKind.COMMUNITY_MEMBERSHIP)(
          ResearcherMetricRow.CommunityMember(_)
        )
        _ <- metricStep(T.Bridges, ResearcherMetricKind.BRIDGE_MEASURE)(
          ResearcherMetricRow.Bridge(_)
        )
        _ <- metricStep(T.KCores, ResearcherMetricKind.K_CORE)(ResearcherMetricRow.Core(_))
      yield ()

    private def textStep(): Either[LoadFailure, StepReport] =
      val T = ExchangeTables.Summaries
      val hash =
        stepHash(
          Steps.SemanticText,
          exportRun.value,
          x.digestOf(T.name).getOrElse("-"),
          TextFormat
        )
      step(Steps.SemanticText, T.name, hash, crossRunSkip = true) { () =>
        val retries = Retries()
        var created = 0L
        var present = 0L
        var bytes = 0L
        val index = mutable.TreeMap.empty[String, SemanticTextRef](using CodePointOrder.ordering)
        x.rows(T) { (_, s) =>
          val content = VectorPrep.textBytes(s.text)
          val relative = TextDirectory + VectorPrep.textName(s.chunkId)
          if s"sha256:${Hashing.sha256Hex(content)}" != s.textHash then
            Left(
              LoadFailure.step("TEXT_HASH_MISMATCH", s"chunk ${LoadText.shown(s.chunkId.value)}")
            )
          else
            targets.layout
              .runKey(S3Area.SEMANTIC_CONTEXT, run, relative)
              .left
              .map(e => LoadFailure.step("INVALID_OBJECT_KEY", e))
              .flatMap { key =>
                retries(targets.objects.put(key, content, TextType, PutMode.CreateOnly)).left
                  .map(LoadFailure.ofPort("semantic text", _))
                  .flatMap {
                    case WriteOutcome.ConflictDifferentContent(_) =>
                      Left(
                        LoadFailure.step(
                          "CONDITION_FAILED",
                          s"another text exists under ${LoadText.shown(relative)}; not overwritten"
                        )
                      )
                    case outcome =>
                      if outcome == WriteOutcome.Created then created += 1 else present += 1
                      if !index.contains(s.chunkId.value) then bytes += content.length
                      index(s.chunkId.value) = SemanticTextRef(
                        s.chunkId.value,
                        s.documentType.toString,
                        key.s3Uri,
                        s.textHash,
                        content.length.toLong
                      )
                      Right(())
                  }
              }
        }.flatMap { rows =>
          val lines = index.values.toVector.map(r => Wire.encode(r))
          lines.collectFirst { case Left(fs) => fs } match
            case Some(fs) => Left(LoadFailure.step("RECORD_NOT_ENCODABLE", LoadText.findings(fs)))
            case None     =>
              val body = lines.collect { case Right(l) => l + "\n" }.mkString.getBytes(UTF_8)
              put(
                retries,
                S3Area.SEMANTIC_CONTEXT,
                TextIndexName,
                body,
                NdjsonType,
                SemanticTextRef.Schema.value,
                "semantic-text-index",
                exportRun
              ).map { _ =>
                StepResult(
                  Map(
                    "rows" -> rows,
                    "texts" -> index.size.toLong,
                    "created" -> created,
                    "alreadyPresent" -> present,
                    "textBytes" -> bytes
                  ),
                  retries.count
                )
              }
        }
      }

    private def planOf(textRun: RunId): Either[LoadFailure, VectorPlan] =
      VectorPrep.plan(
        x,
        run,
        exportRun,
        modelLabel,
        options.paperAbstractFromWorkSummary,
        chunk =>
          targets.layout
            .runKey(S3Area.SEMANTIC_CONTEXT, textRun, TextDirectory + VectorPrep.textName(chunk))
            .map(_.s3Uri),
        Some(x.dataScope)
      )

    private def rejectionSummary(code: String, rejected: Vector[RejectedVectorRecord]): String =
      val byCode = rejected
        .groupBy(_.reasonCode)
        .toVector
        .sortBy(_._1)
        .map((c, rs) => s"$c=${rs.size}")
        .mkString(", ")
      // a group the adapter could not isolate is NOT a finding about its vectors: say so wherever
      // the code is reported, so that nobody deletes or "fixes" valid vectors because of it
      val note =
        if rejected.exists(_.reasonCode == VectorPlanning.ServiceRejectedBatch) then
          s" (${VectorPlanning.ServiceRejectedBatch} is retryable: the group was not isolated, " +
            "it is not a finding about any one vector; load again)"
        else ""
      s"$code: $byCode$note"

    private def putRejected(
        retries: Retries,
        name: String,
        rejected: Vector[RejectedVectorRecord]
    ): Either[LoadFailure, Unit] =
      if rejected.isEmpty then Right(())
      else
        RejectedVectorRecord
          .encodeLines(rejected)
          .left
          .map(fs => LoadFailure.step("RECORD_NOT_ENCODABLE", LoadText.findings(fs)))
          .flatMap { bytes =>
            // content-addressed name: a repeated attempt with the same rejections is idempotent
            val relative = s"$RejectedDirectory$name-${Hashing.sha256Hex(bytes).take(16)}.jsonl"
            put(
              retries,
              S3Area.REPORTS,
              relative,
              bytes,
              NdjsonType,
              RejectedVectorRecord.Schema.value,
              "rejected-vectors",
              exportRun
            ).map(_ => ())
          }

    private def vectorInputStep(textRun: RunId, plan: => Either[LoadFailure, VectorPlan]) =
      val hash = stepHash(
        Steps.VectorInput,
        x.manifestSha256,
        VectorPrep.MappingVersion,
        textRun.value,
        modelLabel,
        options.paperAbstractFromWorkSummary.toString
      )
      step(Steps.VectorInput, ExchangeTables.Summaries.name, hash, crossRunSkip = true) { () =>
        val retries = Retries()
        for
          p <- plan
          ordered = p.inputs.sortBy(i => (i.index.ordinal, i.key.value))
          // paper-abstract-v1 may hold GENERATED work summaries only when every one of them says
          // so in its own metadata (documentType work-summary): checked here, not assumed
          _ <- Either.cond(
            p.of(VectorIndexKind.PAPER_ABSTRACT)
              .forall(_.metadata.documentType == SummaryDocumentType.WORK_SUMMARY.token),
            (),
            LoadFailure.step(
              "PAPER_ABSTRACT_NOT_WORK_SUMMARY",
              "an input of paper-abstract-v1 does not carry documentType work-summary"
            )
          )
          lines = ordered.map(i =>
            Wire.encode(VectorInputRecord(i.key, i.index, i.metadata, Some(i.facts)))
          )
          _ <- lines
            .collectFirst { case Left(fs) => fs }
            .map(fs => LoadFailure.step("RECORD_NOT_ENCODABLE", LoadText.findings(fs)))
            .toLeft(())
          inputBytes = lines.collect { case Right(l) => l + "\n" }.mkString.getBytes(UTF_8)
          _ <- put(
            retries,
            S3Area.SEMANTIC_CONTEXT,
            VectorInputsName,
            inputBytes,
            NdjsonType,
            VectorInputRecord.Schema.value,
            "vector-inputs",
            exportRun
          )
          _ <- putRejected(retries, "vector-inputs", p.rejected)
          inputsUri <- uriOf(S3Area.SEMANTIC_CONTEXT, run, VectorInputsName)
          manifest = VectorInputManifest(
            dryRun = options.dryRun,
            scratchCandidate = x.scratchCandidate,
            dataScope = x.dataScope,
            embeddingStatus = embeddingStatus,
            embeddingModel = modelLabel,
            loadRunId = run,
            sourceExportRunId = exportRun,
            exchangeManifestSha256 = x.manifestSha256,
            textRunId = textRun,
            paperAbstractFromWorkSummary = options.paperAbstractFromWorkSummary,
            indexes = p.summaries,
            notIndexed = p.notIndexed,
            rejectedInputs = p.rejected.size.toLong,
            counters = p.counters,
            inputsKey = inputsUri,
            inputsSha256 = Hashing.sha256Hex(inputBytes),
            inputsRows = ordered.size.toLong,
            limitations = limitations,
            provenance = provenance(Steps.VectorInput),
            sourceFacts = Some(p.sourceFacts)
          )
          bytes <- encoded(manifest)
          _ <- put(
            retries,
            S3Area.SEMANTIC_CONTEXT,
            VectorInputManifestName,
            bytes,
            JsonType,
            VectorInputManifest.Schema.value,
            "vector-input-manifest",
            exportRun
          )
        yield StepResult(
          p.summaries.map(s => s"index.${s.indexName}" -> s.rows).toMap ++ Map(
            "inputs" -> ordered.size.toLong,
            "rejectedInputs" -> p.rejected.size.toLong,
            "notIndexed" -> p.notIndexed.map(_.rows).sum,
            "vectorsWritten" -> 0L
          ),
          retries.count,
          if p.rejected.isEmpty then Vector.empty
          else Vector(rejectionSummary("INPUTS_REJECTED", p.rejected))
        )
      }

    private def vectorStep(
        target: VectorTarget,
        kind: VectorIndexKind,
        textRun: RunId,
        plan: => Either[LoadFailure, VectorPlan]
    ): Either[LoadFailure, StepReport] =
      val spec = target.source.spec
      val hash = stepHash(
        Steps.Vectors,
        x.manifestSha256,
        VectorPrep.MappingVersion,
        kind.indexName,
        spec.modelLabel,
        spec.distance.token,
        spec.dataType.token,
        spec.normalized.toString,
        spec.specVersion,
        textRun.value,
        options.paperAbstractFromWorkSummary.toString
      )
      step(Steps.Vectors, kind.indexName, hash, crossRunSkip = true) { () =>
        val retries = Retries()
        val writer = new VectorWriter:
          def put(
              index: VectorIndexKind,
              records: Vector[VectorRecord]
          ): Either[PortError, VectorPutResult] = retries(target.writer.put(index, records))
        for
          p <- plan
          inputs = p.of(kind)
          (records, notEmbedded) = VectorPrep.embed(inputs, target.source, run, exportRun)
          _ <- deadline(Steps.Vectors)
          result <- VectorBulkWriter
            .putAll(writer, kind, records)
            .left
            .map(LoadFailure.ofPort(s"vectors ${kind.indexName}", _))
          _ <- Either.cond(
            VectorPutResult.validate(result.result, records.map(_.key).distinct).isEmpty,
            (),
            LoadFailure.step(
              "VECTOR_RESULT_INCONSISTENT",
              s"the writer did not account for every vector of ${kind.indexName}"
            )
          )
          hashes = records.map(r => r.key -> r.metadata.textHash).toMap
          rejected = notEmbedded ++ result.allRejections.map(r =>
            RejectedVectorRecord.of(run, exportRun, kind, r, hashes.get(r.key))
          )
          _ <- putRejected(retries, s"vectors-${kind.indexName}", rejected)
        yield StepResult(
          Map(
            "submitted" -> inputs.size.toLong,
            "written" -> result.result.written.toLong,
            "skippedUnchanged" -> result.result.skippedUnchanged.toLong,
            "rejected" -> rejected.size.toLong,
            "duplicateInputs" -> result.duplicateInputs.size.toLong,
            "batches" -> result.batches.toLong
          ),
          retries.count,
          if rejected.isEmpty then Vector.empty
          else Vector(rejectionSummary("VECTORS_REJECTED", rejected))
        )
      }

    // ------------------------------------------------------------ live: bulk-load submission

    /** The submission journal of the files `graphOwner` prepared, on the live cluster, and the
      * `s3://` prefix of its records.
      */
    private def journalOf(live: LiveLoad): Either[LoadFailure, (BulkLoadJournal, String)] =
      // keyed by the GRAPH CONTENT and the cluster, never by a load run or by the prepared files:
      // re-packaged files of the same graph content (other CSV options, another loader version)
      // find the SAME journal, so "never submit while a job may exist" holds per graph content
      val relative = s"$SubmissionDirectory${BulkLoadJournal.clusterSegment(live.cluster)}/"
      targets.layout
        .runKey(S3Area.GRAPH, graphContentId, relative + "x")
        .left
        .map(e => LoadFailure.step("INVALID_OBJECT_KEY", e))
        .map(k =>
          (BulkLoadJournal(targets.objects, k.bucket, k.key.dropRight(1)), k.s3Uri.dropRight(1))
        )

    /** One invocation's work on the submission journal: see [[Loader]] (LIVE LOAD). `Right` holds
      * the SOFT failures of the step (empty = the files are LOADED and the cluster serves the
      * graph); `Left` is a failure of the journal itself or a passed time bound.
      */
    private final class Submission(
        live: LiveLoad,
        manifest: NeptuneBulkLoadManifest,
        request: ujson.Obj,
        journal: BulkLoadJournal,
        retries: Retries
    ):
      import BulkLoadPhase.*
      private type Outcome = Either[LoadFailure, Vector[String]]
      private var view = BulkLoadJournalView(Vector.empty)
      private var written = 0L
      private var polls = 0L
      private var submitted = 0L
      private var pointerServed = 0L

      private def soft(code: String, detail: String): Outcome =
        Right(Vector(s"$code: ${LoadText.bounded(detail, 400)}"))

      private def record(
          state: String,
          attempt: Int,
          loadId: Option[String] = None,
          adopted: Boolean = false,
          status: Option[BulkLoadStatus] = None,
          detail: Option[String] = None,
          continues: Boolean = false
      ): BulkLoadTransition =
        // a record that CONTINUES an attempt (its answer, its polls, its adoption) is about the
        // files of that attempt, which may be other prepared files of the same graph content
        val earlier = if continues then view.last else None
        BulkLoadTransition(
          seq = view.nextSeq,
          state = state,
          attempt = attempt,
          dryRun = false,
          bulkLoadId = earlier.fold(manifest.bulkLoadId)(_.bulkLoadId),
          graphRunId = manifest.graphRunId,
          preparedByLoadRunId = earlier.fold(manifest.loadRunId)(_.preparedByLoadRunId),
          recordedByLoadRunId = run,
          cluster = live.cluster,
          sourceUri = earlier.fold(manifest.csvPrefixUri)(_.sourceUri),
          writer = live.writer,
          at = clock.now().toString,
          loadId = loadId,
          adopted = adopted,
          loaderStatus = status.map(_.status),
          totalRecords = status.flatMap(_.totalRecords),
          totalDuplicates = status.flatMap(_.totalDuplicates),
          parsingErrors = status.flatMap(_.parsingErrors),
          insertErrors = status.flatMap(_.insertErrors),
          errorCodes = status.fold(Vector.empty)(_.errors.map(_.errorCode).distinct.take(10)),
          detail = detail.map(LoadText.bounded(_, BulkLoadTransition.MaxDetail)),
          provenance = provenance(Steps.NeptuneSubmit)
        )

      /** Appends one record. Inner Left = another writer appended first (a soft failure text). */
      private def append(t: BulkLoadTransition): Either[LoadFailure, Either[String, Unit]] =
        retries(journal.append(t)) match
          case Right(uri) =>
            view = BulkLoadJournalView(view.transitions :+ (t -> uri))
            written += 1
            Right(Right(()))
          case Left(_: PortError.ConditionFailed) =>
            Right(
              Left(
                "BULK_LOAD_CONCURRENT_WRITER: another writer appended to the submission " +
                  "journal first; this run did nothing further"
              )
            )
          case Left(e) => Left(LoadFailure.ofPort("bulk-load journal", e))

      /** After an append: continue with `next`, or end with the concurrent-writer text. */
      private def andThen(appended: Either[LoadFailure, Either[String, Unit]])(
          next: => Outcome
      ): Outcome =
        appended.flatMap {
          case Left(text) => Right(Vector(text))
          case Right(())  => next
        }

      /** The served graph pointer: None = the cluster has none; Left = it could not be read. */
      private def served(): Either[String, Option[GraphRunInfo]] =
        live.servedGraph() match
          case Left(_: PortError.NotFound) => Right(None)
          case Right(info)                 => Right(Some(info))
          case Left(e)                     => Left(e.errorCode)

      /** Whether a job of this journal ever existed (then the cluster may hold its rows). */
      private def jobRan: Boolean = view.transitions.exists(_._1.loadId.nonEmpty)

      /** Some(failure text) unless the cluster may receive these files now. */
      private def clusterRefusal(): Option[String] =
        served() match
          case Left(code) =>
            Some(
              s"CLUSTER_STATE_UNREADABLE: the cluster's GraphRun pointer could not be read " +
                s"($code); nothing was submitted"
            )
          case Right(None)                                                 => None
          case Right(Some(info)) if info.graphRunId == manifest.graphRunId =>
            if jobRan then None
            else
              Some(
                "CLUSTER_ALREADY_SERVES_THIS_GRAPH: the cluster serves this graph content " +
                  "although this journal never started a job; nothing was submitted"
              )
          case Right(Some(info)) =>
            Some(
              s"CLUSTER_SERVES_ANOTHER_GRAPH: the cluster serves graphRunId " +
                s"${info.graphRunId.value}; replacing a served graph is a human decision; " +
                "nothing was submitted"
            )

      private def verifyServed(): Outcome =
        served() match
          case Right(Some(info)) if info.graphRunId == manifest.graphRunId =>
            pointerServed = 1
            Right(Vector.empty)
          case Right(_) =>
            soft(
              "GRAPH_POINTER_NOT_SERVED",
              "the journal says LOADED but the cluster does not serve this graph's GraphRun pointer"
            )
          case Left(code) =>
            soft(
              "GRAPH_POINTER_UNREADABLE",
              s"the journal says LOADED; the pointer read gave $code"
            )

      /** The journal's last record is about OTHER prepared files of this graph content. */
      private def otherFilesLoaded: Boolean =
        view.last.exists(_.bulkLoadId != manifest.bulkLoadId)

      private def loadedFromOtherFiles: Outcome =
        soft(
          "BULK_LOAD_LOADED_FROM_OTHER_FILES",
          s"the cluster was LOADED with other prepared files of this graph content " +
            s"(${view.last.fold("-")(_.bulkLoadId)}); loading these files as well is a human " +
            "decision (resubmit option); nothing was submitted"
        )

      private def submit(): Outcome =
        val attempt = view.attempts + 1
        if attempt > BulkLoadJournal.MaxAttempts then
          soft(
            "BULK_LOAD_ATTEMPTS_EXHAUSTED",
            s"${BulkLoadJournal.MaxAttempts} submission attempts are recorded for this graph " +
              "content on this cluster; nothing was submitted"
          )
        else
          clusterRefusal() match
            case Some(text) => Right(Vector(text))
            case None       =>
              andThen(append(record(SubmitIntent, attempt))) {
                submitted = 1
                // sent ONCE: the client never retries a start, and neither does this loader
                live.bulkLoader.start(request) match
                  case Right(id) if NeptuneBulkLoadManifest.isLoaderJobId(id) =>
                    append(record(Submitted, attempt, Some(id))) match
                      case Left(f) =>
                        Left(
                          LoadFailure.step(
                            "BULK_LOAD_JOB_NOT_RECORDED",
                            s"loader job $id WAS STARTED but could not be recorded (${f.code}); " +
                              "resume with the adopt option and this job id"
                          )
                        )
                      case Right(Left(text)) =>
                        Right(Vector(s"$text (loader job $id was started by this run)"))
                      case Right(Right(())) => poll(id, attempt)
                  case Left(e) if BulkLoader.provesNotStarted(e) =>
                    append(record(SubmitRefused, attempt, detail = Some(e.errorCode))).map { _ =>
                      Vector(
                        s"BULK_LOAD_SUBMIT_REFUSED: the loader refused the request " +
                          s"(${e.errorCode}: ${LoadText.portDetail(e)}); no job was started"
                      )
                    }
                  case other =>
                    val code = other.left.toOption.fold("UNUSABLE_JOB_ID")(_.errorCode)
                    append(record(SubmitOutcomeUnknown, attempt, detail = Some(code))).map { _ =>
                      Vector(
                        s"BULK_LOAD_OUTCOME_UNKNOWN: the request was sent and its outcome is not " +
                          s"known ($code); a loader job MAY be running; nothing is submitted " +
                          "again without a human decision (adopt the job, or confirm none started)"
                      )
                    }
              }

      private def poll(loadId: String, attempt: Int): Outcome =
        var result: Option[Outcome] = None
        var n = 0
        while result.isEmpty do
          n += 1
          if n > live.polling.maxPolls then
            result = Some(
              soft(
                "BULK_LOAD_STILL_RUNNING",
                s"loader job $loadId had not ended after ${live.polling.maxPolls} status polls; " +
                  "load again to resume polling it (nothing is submitted again)"
              )
            )
          else
            deadline(Steps.NeptuneSubmit) match
              case Left(f)  => result = Some(Left(f))
              case Right(_) =>
                polls += 1
                live.bulkLoader.status(loadId) match
                  case Left(e) =>
                    result = Some(
                      soft(
                        "BULK_LOAD_STATUS_UNREADABLE",
                        s"loader job $loadId: ${e.errorCode}; the job is left as it is; load " +
                          "again to resume polling it"
                      )
                    )
                  case Right(st) if st.state == BulkLoadState.COMPLETED =>
                    result = Some(
                      andThen(
                        append(
                          record(
                            Loaded,
                            attempt,
                            Some(loadId),
                            status = Some(st),
                            continues = true
                          )
                        )
                      )(if otherFilesLoaded then loadedFromOtherFiles else verifyServed())
                    )
                  case Right(st) if st.state.terminal =>
                    val state =
                      if st.state == BulkLoadState.CANCELLED then LoadCancelled else LoadFailed
                    val codes = st.errors.map(_.errorCode).distinct.take(10).mkString(",")
                    // FAIL-SAFE: a `LOAD_*` word this client does not know is recorded as a failure
                    // (never as a success, never as "still running"); the RAW word is journalled
                    // (`loaderStatus`) with a note, so a human can decide what it really means
                    val known = NeptuneBulkLoadClient.KnownStatusWords(st.status)
                    val note = Option.when(!known)(
                      "status word not known to this client; recorded as failed (fail-safe)"
                    )
                    result = Some(
                      append(
                        record(
                          state,
                          attempt,
                          Some(loadId),
                          status = Some(st),
                          detail = note,
                          continues = true
                        )
                      ).map { _ =>
                        Vector(
                          s"BULK_LOAD_FAILED: loader job $loadId ended ${st.status}" +
                            (if known then "" else " (a status word this client does not know)") +
                            s" (error codes: ${if codes.isEmpty then "none reported" else codes}" +
                            "); rows loaded before the error STAY in the cluster; submitting " +
                            "again is a human decision"
                        )
                      }
                    )
                  case Right(st) =>
                    // queued, running, or a status word this client does not know: never a success
                    val changed = !(view.state.contains(InProgress) &&
                      view.last.flatMap(_.loaderStatus).contains(st.status))
                    val room = view.nextSeq <= BulkLoadJournal.MaxTransitions - 4
                    val noted =
                      if changed && room then
                        append(
                          record(
                            InProgress,
                            attempt,
                            Some(loadId),
                            status = Some(st),
                            continues = true
                          )
                        )
                      else Right(Right(()))
                    noted match
                      case Left(f)           => result = Some(Left(f))
                      case Right(Left(text)) => result = Some(Right(Vector(text)))
                      case Right(Right(()))  => live.sleeper.sleepMs(live.polling.intervalMs)
        result.get

      def drive(): Either[LoadFailure, StepResult] =
        retries(journal.read()).left.map(LoadFailure.ofPort("bulk-load journal", _)).flatMap { v =>
          view = v
          // the journal is that of ONE graph content on ONE cluster; records of other prepared
          // files of that content (another bulkLoadId) belong to it, anything else is foreign
          val foreign = v.transitions
            .exists((t, _) => t.graphRunId != manifest.graphRunId || t.cluster != live.cluster)
          def attemptNow = v.last.fold(1)(_.attempt)
          val applicable = (live.resume, v.state) match
            case (BulkLoadResume.Automatic, _)                                           => true
            case (BulkLoadResume.Adopt(_) | BulkLoadResume.ConfirmNoJobStarted, Some(s)) =>
              unknown(s)
            case (BulkLoadResume.Resubmit, Some(s)) => endedBadly(s) || s == Loaded
            case _                                  => false
          val outcome: Outcome =
            if foreign then
              Left(
                LoadFailure.step(
                  "BULK_LOAD_JOURNAL_FOREIGN",
                  "the submission journal holds a record of another graph content or cluster"
                )
              )
            else if !applicable then
              soft(
                "BULK_LOAD_RESUME_NOT_APPLICABLE",
                s"the resume option given does not apply to the journal's state " +
                  s"${v.state.getOrElse(BulkLoadSubmissionSummary.NotSubmitted)}; nothing was done"
              )
            else
              (v.state, live.resume) match
                case (None, _)                                  => submit()
                case (Some(Loaded), resume) if otherFilesLoaded =>
                  if resume == BulkLoadResume.Resubmit then submit() else loadedFromOtherFiles
                case (Some(Loaded), resume) =>
                  verifyServed() match
                    case Right(fs) if fs.nonEmpty && resume == BulkLoadResume.Resubmit => submit()
                    case other                                                         => other
                case (Some(s), _) if jobOpen(s) =>
                  v.loadId.fold[Outcome](
                    Left(LoadFailure.step("BULK_LOAD_JOURNAL_FOREIGN", "an open job has no id"))
                  )(poll(_, attemptNow))
                case (Some(s), _) if freeToSubmit(s)                   => submit()
                case (Some(s), BulkLoadResume.Adopt(id)) if unknown(s) =>
                  if !NeptuneBulkLoadManifest.isLoaderJobId(id) then
                    soft("BAD_LOAD_ID", "the job id to adopt is not a loader job id")
                  else
                    andThen(
                      append(
                        record(Submitted, attemptNow, Some(id), adopted = true, continues = true)
                      )
                    )(poll(id, attemptNow))
                case (Some(s), BulkLoadResume.ConfirmNoJobStarted) if unknown(s) =>
                  andThen(
                    append(
                      record(
                        SubmitAbandoned,
                        attemptNow,
                        detail = Some("a human confirmed that no loader job was started"),
                        continues = true
                      )
                    )
                  )(submit())
                case (Some(s), _) if unknown(s) =>
                  soft(
                    "BULK_LOAD_OUTCOME_UNKNOWN",
                    "an earlier submission of this graph content has an unknown outcome: a loader job " +
                      "MAY exist. Look at the cluster's loader jobs, then load again with the " +
                      "adopt option (job found) or the confirm-no-job option; nothing was submitted"
                  )
                case (Some(s), BulkLoadResume.Resubmit) if endedBadly(s) => submit()
                case (Some(s), _)                                        =>
                  soft(
                    "BULK_LOAD_PREVIOUSLY_FAILED",
                    s"the journal ends $s: the rows loaded before the failure stay in the " +
                      "cluster; submitting again is a human decision (resubmit option); nothing " +
                      "was submitted"
                  )
          outcome.map { failures =>
            StepResult(
              Map(
                "attempt" -> view.attempts.toLong,
                "submitted" -> submitted,
                "polls" -> polls,
                "journalRecords" -> view.transitions.size.toLong,
                "journalRecordsWritten" -> written,
                "graphPointerServed" -> pointerServed,
                s"state.${view.state.getOrElse(BulkLoadSubmissionSummary.NotSubmitted)}" -> 1L
              ) ++ view.last.flatMap(_.totalRecords).map("totalRecords" -> _) ++
                view.last.flatMap(_.totalDuplicates).map("totalDuplicates" -> _) ++
                view.last.flatMap(_.parsingErrors).map("parsingErrors" -> _) ++
                view.last.flatMap(_.insertErrors).map("insertErrors" -> _),
              retries.count,
              failures
            )
          }
        }

    /** LIVE ONLY: submits the prepared files to the Neptune bulk loader, or continues what the
      * submission journal says. Never skipped across runs: every live load looks at the journal
      * and, when it says LOADED, at the cluster's pointer.
      */
    private def submitStep(live: LiveLoad, graphOwner: RunId): Either[LoadFailure, StepReport] =
      val hash = stepHash(Steps.NeptuneSubmit, (graphHashParts :+ live.cluster)*)
      step(Steps.NeptuneSubmit, "bulk-load", hash, crossRunSkip = false) { () =>
        val retries = Retries()
        for
          read <- readBack[NeptuneBulkLoadManifest](S3Area.GRAPH, graphOwner, BulkLoadManifestName)
          manifest = read._1
          _ <- Either.cond(
            !manifest.dryRun && manifest.loaderRequestComplete,
            (),
            LoadFailure.step(
              "BULK_LOAD_FILES_NOT_SUBMITTABLE",
              "the prepared files belong to a dry run or their loader request is incomplete"
            )
          )
          request <- (
            try Some(ujson.read(manifest.loaderRequestJson)).collect { case o: ujson.Obj => o }
            catch case scala.util.control.NonFatal(_) => None
          ).toRight(LoadFailure.step("BULK_LOAD_FILES_NOT_SUBMITTABLE", "unreadable request"))
          j <- journalOf(live)
          result <- Submission(live, manifest, request, j._1, retries).drive()
        yield result
      }

    /** The submission summary of a live load, read from the journal (None in a dry run). */
    private def submissionOf(): Either[LoadFailure, Option[BulkLoadSubmissionSummary]] =
      options.live match
        case None       => Right(None)
        case Some(live) =>
          journalOf(live).flatMap { (journal, prefixUri) =>
            journal
              .read()
              .left
              .map(LoadFailure.ofPort("bulk-load journal", _))
              .map(view => Some(BulkLoadSubmissionSummary.of(view, live.cluster, prefixUri)))
          }

    private def reportOf(
        graphOwner: RunId,
        vectorOwner: RunId,
        recorded: Vector[StepReport]
    ): Either[LoadFailure, LoadReport] =
      // one order whatever the invocation: verify, the run manifest (written lazily, so it is
      // recorded at different moments in a first and in a resumed invocation), then the rest
      val (head, rest) =
        recorded.partition(s => s.step == Steps.Verify || s.step == Steps.RunManifest)
      val all = head.sortBy(s => if s.step == Steps.Verify then 0 else 1) ++ rest
      for
        graph <- readBack[NeptuneBulkLoadManifest](S3Area.GRAPH, graphOwner, BulkLoadManifestName)
        vectors <- readBack[VectorInputManifest](
          S3Area.SEMANTIC_CONTEXT,
          vectorOwner,
          VectorInputManifestName
        )
        bulkLoad <- submissionOf()
      yield LoadReport(
        dryRun = options.dryRun,
        scratchCandidate = x.scratchCandidate,
        dataScope = x.dataScope,
        outcome =
          if all.forall(_.done) then LoadReport.Completed else LoadReport.CompletedWithFailedSteps,
        targets = LoadText.bounded(targets.description, 400),
        loadRunId = run,
        converterRunId = converter,
        sourceExportRunId = exportRun,
        exchangeManifestSha256 = x.manifestSha256,
        sourceExportManifestSha256 = x.sourceExportManifestSha256,
        exchangeTables = x.stats,
        steps = all,
        graph = GraphSummary.of(graph._1, graph._2),
        vectors = VectorSummary.of(vectors._1, vectors._2),
        limitations =
          if options.dryRun then limitations else limitationsWith(bulkLoad.map(_.state)),
        provenance = provenance(Steps.Report),
        bulkLoad = bulkLoad
      )

    private def reportStep(graphOwner: RunId, vectorOwner: RunId): Either[LoadFailure, LoadReport] =
      val before = steps.toVector
      val loading = before.filter(s => s.step != Steps.Verify && s.step != Steps.RunManifest)
      val hash = stepHash(
        Steps.Report,
        (Vector(x.manifestSha256, configHash) ++
          loading.map(s => s"${s.step}|${s.loadKey}|${s.contentHash}|${s.done}"))*
      )
      // an earlier report describes this load only when this run did nothing itself
      val nothingDone =
        loading.forall(_.disposition == StepDisposition.SKIPPED_UNCHANGED_EARLIER_RUN)
      step(Steps.Report, "run", hash, crossRunSkip = nothingDone) { () =>
        val retries = Retries()
        // The STORED report describes the run, not this invocation: a step that an earlier
        // invocation of this run finished is recorded as EXECUTED, so that a report step repeated
        // after an interruption writes the same bytes under its create-only key.
        val ofRun = steps.toVector.map { s =>
          if s.disposition == StepDisposition.ALREADY_DONE_THIS_RUN then
            s.copy(disposition = StepDisposition.EXECUTED)
          else s
        }
        for
          report <- reportOf(graphOwner, vectorOwner, ofRun)
          json <- encoded(report)
          _ <- put(
            retries,
            S3Area.REPORTS,
            ReportName,
            json,
            JsonType,
            LoadReport.Schema.value,
            "load-report",
            exportRun
          )
          _ <- put(
            retries,
            S3Area.REPORTS,
            ReportTextName,
            LoadReport.text(report).getBytes(UTF_8),
            TextType,
            "load-report-text-v1",
            "load-report-text",
            exportRun
          )
        yield StepResult(Map("objects" -> 2L, "bytes" -> json.length.toLong), retries.count)
      }.flatMap(_ => reportOf(graphOwner, vectorOwner, steps.toVector))

    /** A run whose report says COMPLETED_WITH_FAILED_STEPS is closed: its report is an immutable
      * object, so the run cannot be turned into a completed one under the same ID. It is refused
      * BEFORE anything is written, with the way out: a new run ID (steps that succeeded are then
      * skipped as unchanged, the failed ones run again).
      */
    private def refuseIfEndedWithFailedSteps(): Either[LoadFailure, Unit] =
      targets.ledger
        .get(run, Steps.Report, "run")
        .left
        .map(LoadFailure.ofPort("run ledger get", _))
        .flatMap {
          case Some(e) if e.status == scholarchain.core.enums.RunStepStatus.SUCCEEDED =>
            readBack[LoadReport](S3Area.REPORTS, run, ReportName).flatMap { (stored, _) =>
              if stored.outcome == LoadReport.CompletedWithFailedSteps then
                Left(
                  LoadFailure.refused(
                    "RUN_ENDED_WITH_FAILED_STEPS",
                    "this run already wrote its report with failed steps and a report is " +
                      "immutable: load again with a NEW run id (succeeded steps are skipped)"
                  )
                )
              else Right(())
            }
          case _ => Right(())
        }

    def execute(): Either[LoadFailure, LoadReport] =
      for
        _ <- refuseIfEndedWithFailedSteps()
        _ <- verifyStep()
        _ <- archiveStep()
        graph <- graphStep()
        _ <- metricSteps()
        texts <- textStep()
        plan = Memo(() => planOf(texts.producedBy))
        input <- vectorInputStep(texts.producedBy, plan.get)
        _ <- targets.vectors match
          case None         => Right(())
          case Some(target) =>
            VectorIndexKind.values.toVector
              .filter { kind =>
                VectorIndexKind.sourceOf(kind) match
                  case VectorIndexKind.Source.NoSource(_)  => false
                  case VectorIndexKind.Source.Documents(_) =>
                    kind != VectorIndexKind.PAPER_ABSTRACT || options.paperAbstractFromWorkSummary
              }
              .foldLeft[Either[LoadFailure, Unit]](Right(())) { (acc, kind) =>
                acc.flatMap(_ => vectorStep(target, kind, texts.producedBy, plan.get).map(_ => ()))
              }
        // LIVE ONLY, and last before the report: every other store is loaded first
        _ <- options.live.fold[Either[LoadFailure, Unit]](Right(()))(live =>
          submitStep(live, graph.producedBy).map(_ => ())
        )
        report <- reportStep(graph.producedBy, input.producedBy)
      yield report

object Loader:
  object Steps:
    val Verify = "storage.load.verify"
    val RunManifest = "storage.load.run-manifest"
    val Archive = "storage.load.archive"
    val NeptuneCsv = "storage.load.neptune-csv"
    val NeptuneSubmit = "storage.load.neptune-submit"
    val MetricCache = "storage.load.metric-cache"
    val SemanticText = "storage.load.semantic-text"
    val VectorInput = "storage.load.vector-input"
    val Vectors = "storage.load.vectors"
    val Report = "storage.load.report"

  val CsvDirectory = "neptune/csv/"
  val CsvSchema = "neptune-gremlin-csv-v1"
  val BulkLoadManifestName = "neptune/" + NeptuneBulkLoadManifest.FileName

  /** The submission journal of a graph content: `neptune/submission/cluster-<hex>/` under
    * `<graph prefix>runs/<graphRunId>/` (the graph CONTENT id, not a load run). No loader job reads
    * it: a job's source is the CSV directory of a LOAD run.
    */
  val SubmissionDirectory = "neptune/submission/"
  val TextDirectory = "texts/"
  val TextIndexName = "texts-index.jsonl"
  val VectorInputsName = "vector-input/vector-inputs.jsonl"
  val VectorInputManifestName = "vector-input/vector-input-manifest.json"
  val RejectedDirectory = "rejected/"
  val RunManifestName = "run-manifest.json"
  val ReportName = "load-report.json"
  val ReportTextName = "load-report.txt"

  /** The form of a semantic text object (part of the text step's content hash). */
  val TextFormat = "text-nfc-utf8-v1"

  /** THE CONTENT HASH OF A LEDGER STEP. It covers everything that determines what the step writes:
    * the step name, the loader's step version (`StepRunner.StepVersion`: change it with any change
    * of what a step writes), `dryRun`, and `parts`: the hashes of the step's input (exchange
    * manifest, verified table digests, source export run) and every option that changes its output
    * (for the graph step the graph-model fingerprint and CSV dialect, for the vector steps the
    * metadata-mapping version and the embedding spec).
    *
    * Consequences: an entry written by another loader version, under another graph model or
    * mapping, or with other options never satisfies a cross-run skip; and an entry of a DRY RUN can
    * never satisfy a step of a run that is not a dry run.
    */
  def stepHash(step: String, dryRun: Boolean, parts: String*): String =
    LoadText.contentHash(step, (Vector(StepRunner.StepVersion, s"dryRun=$dryRun") ++ parts)*)

  val JsonType = "application/json"
  val NdjsonType = "application/x-ndjson"
  val TextType = "text/plain; charset=utf-8"

  /** Rows per `ResearcherMetricCache.put` (the port's maximum is 1000; smaller batches bound the
    * rows a failed call may have to repeat).
    */
  val MetricBatch = 500

  /** Largest manifest or report object the loader reads back. */
  val MaxManifestBytes: Long = 16L * 1024L * 1024L

  val OutputSchemaVersions: Vector[String] = Vector(
    "run-manifest-v1",
    NeptuneBulkLoadManifest.Schema.value,
    CsvSchema,
    SemanticTextRef.Schema.value,
    VectorInputRecord.Schema.value,
    VectorInputManifest.Schema.value,
    RejectedVectorRecord.Schema.value,
    LoadReport.Schema.value
  )

  /** A value computed at most once (the vector plan is needed by two steps, or by none). */
  private final class Memo[A](compute: () => A):
    private var value: Option[A] = None
    def get: A =
      if value.isEmpty then value = Some(compute())
      value.get
