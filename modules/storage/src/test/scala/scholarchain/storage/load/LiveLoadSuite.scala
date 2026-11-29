package scholarchain.storage.load

import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable

import scholarchain.core.enums.{DataScope, RunStepStatus, VectorIndexKind}
import scholarchain.core.id.RunId
import scholarchain.core.json.Wire
import scholarchain.core.port.{
  GraphRunInfo,
  ObjectKey,
  ObjectStore,
  PortError,
  PutMode,
  WriteOutcome
}
import scholarchain.storage.contract.DynamoBackend
import scholarchain.storage.load.Loader.Steps
import scholarchain.storage.memory.{InMemoryItemStore, InMemoryVectors}
import scholarchain.storage.neptune.{
  BulkLoadError,
  BulkLoadJournal,
  BulkLoadPhase,
  BulkLoadSettings,
  BulkLoadState,
  BulkLoadStatus,
  BulkLoadTransition,
  BulkLoader,
  NeptuneBulkLoadClient,
  NeptuneBulkLoadManifest,
  NeptuneGraphModel
}
import scholarchain.storage.s3.S3Area
import scholarchain.storage.testkit.*
import scholarchain.storage.testkit.TestKit.right

/** A scripted [[BulkLoader]]: no cluster, no socket. It records every `start` and answers `status`
  * from a queue (the last answer repeats).
  */
final class ScriptedBulkLoader extends BulkLoader:
  val LoadId = "ef478d76-d9da-4d94-8ff1-08d9d4863aa5"
  val started: mutable.Buffer[ujson.Obj] = mutable.ArrayBuffer.empty
  var startReply: () => Either[PortError, String] = () => Right(LoadId)
  val statuses: mutable.Queue[Either[PortError, BulkLoadStatus]] = mutable.Queue.empty
  val polled: mutable.Buffer[String] = mutable.ArrayBuffer.empty

  /** Called with each status that is handed out (the "cluster" of a test reacts to COMPLETED). */
  var onStatus: BulkLoadStatus => Unit = _ => ()

  def start(request: ujson.Obj): Either[PortError, String] =
    started += request
    startReply()

  def status(loadId: String): Either[PortError, BulkLoadStatus] =
    polled += loadId
    val next = if statuses.size > 1 then statuses.dequeue() else statuses.head
    next.foreach(onStatus)
    next

object ScriptedBulkLoader:
  def status(
      id: String,
      word: String,
      errors: Vector[BulkLoadError] = Vector.empty
  ): Either[PortError, BulkLoadStatus] =
    Right(
      BulkLoadStatus(
        id,
        NeptuneBulkLoadClient.stateOf(word),
        word,
        Some(42L),
        Some(0L),
        Some(errors.size.toLong),
        Some(0L),
        errors
      )
    )

/** THE LIVE LOAD PATH over in-memory stores and a scripted bulk loader: NO AWS, no socket, invented
  * identifiers. It shows the gates, the submission states, the bounded polling, the failure states
  * and the resume rules. Nothing here is evidence about a real Neptune cluster.
  */
class LiveLoadSuite extends munit.FunSuite:
  private val run1 = Samples.loadRun
  private val run2: RunId = right(RunId.parse("run-2a2b2c2d-3e3f-4a4b-8c8d-9e9f0a0b0c0d"))
  private val run3: RunId = right(RunId.parse("run-3a3b3c3d-4e4f-4a5b-8c9d-0e1f2a3b4c5d"))
  private val run4: RunId = right(RunId.parse("run-4a4b4c4d-5e5f-4a6b-8cad-1e2f3a4b5c6d"))
  private val Tables = DynamoBackend.Tables
  private val Cluster = "sample-cluster.cluster-xyz.us-east-2.neptune.amazonaws.com:8182"
  private val RoleArn = "arn:aws:iam::000000000000:role/sample-neptune-loader"
  private val settings =
    BulkLoadSettings(Some(s"s3://${LoadBench.Bucket}/graph/"), Some(RoleArn), Some(TestKit.Region))
  private val contentId: RunId =
    NeptuneGraphModel.graphContentRunId(Samples.exportRun, LoadFixture.exchange.manifestSha256)

  private def pointer(id: RunId): GraphRunInfo =
    GraphRunInfo(
      id,
      Samples.exportRun,
      Vector(Samples.early, Samples.late),
      Samples.Policy,
      DataScope.SYNTHETIC_FIXTURE,
      true
    )

  /** One "deployment": the stores, the scripted loader and the cluster's graph pointer. */
  private final class World(objects: ObjectStore => ObjectStore = identity):
    val items = InMemoryItemStore()
    val vectors =
      InMemoryVectors(
        VectorIndexKind.values.map(_ -> SyntheticVectors.spec).toMap,
        50,
        run1,
        FakeTicker()
      )
    val bench = LoadBench.over(
      objects(scholarchain.storage.memory.InMemoryObjectStore()),
      items,
      vectors,
      vectors,
      "TEST: in-memory stores and a scripted bulk loader (NOT AWS)"
    )
    val loader = ScriptedBulkLoader()
    var served: Either[PortError, GraphRunInfo] = Left(PortError.NotFound("no served graph run"))
    var pointerReads = 0
    val sleeper = RecordingSleeper(bench.ticker)
    // the "cluster": once the job is reported completed it serves the graph that was loaded
    loader.onStatus = s =>
      if s.state == BulkLoadState.COMPLETED then served = Right(pointer(contentId))

    def live(
        resume: BulkLoadResume = BulkLoadResume.Automatic,
        polling: BulkLoadPolling = BulkLoadPolling(maxPolls = 10, intervalMs = 5000),
        writer: String = "writer-1"
    ): LiveLoad =
      LiveLoad(
        loader,
        () => { pointerReads += 1; served },
        Cluster,
        sleeper,
        writer,
        polling,
        resume
      )

    def load(
        run: RunId,
        resume: BulkLoadResume = BulkLoadResume.Automatic,
        polling: BulkLoadPolling = BulkLoadPolling(maxPolls = 10, intervalMs = 5000),
        change: LoadOptions => LoadOptions = identity
    ): Either[LoadFailure, LoadReport] =
      bench
        .loader(
          run,
          withVectors = false,
          change = o =>
            change(o.copy(dryRun = false, bulkLoad = settings, live = Some(live(resume, polling))))
        )
        .load(LoadBench.verify())
        .map(_.report)

    def journalKeys: Vector[String] =
      bench.keys(S3Area.GRAPH).filter(_.contains("/neptune/submission/")).sorted

    def journal: Vector[BulkLoadTransition] =
      journalKeys.map { k =>
        val bytes = right(bench.objects.get(right(ObjectKey.of(LoadBench.Bucket, k)), 65536)).get
        right(Wire.decode[BulkLoadTransition](new String(bytes, UTF_8).trim))
      }

    def states: Vector[String] = journal.map(_.state)

  private def submit(r: LoadReport): StepReport =
    r.steps.find(_.step == Steps.NeptuneSubmit).getOrElse(fail("no neptune-submit step"))

  private def completed(w: World, words: String*): Unit =
    words.foreach(word => w.loader.statuses += ScriptedBulkLoader.status(w.loader.LoadId, word))

  // ---------------------------------------------------------------- gates

  test("the live path is disabled by default: every missing gate refuses and writes nothing") {
    def refused(
        code: String
    )(change: (World, LoadOptions) => LoadOptions, vectors: Boolean = false) =
      val w = World()
      val r = w.bench
        .loader(run1, withVectors = vectors, change = o => change(w, o))
        .load(LoadBench.verify())
      assert(r.left.exists(f => f.kind == FailureKind.REFUSED && f.code == code), s"$code: $r")
      // nothing in any store, no ledger entry, no request to the loader, no read of the cluster
      assertEquals(w.bench.objects.puts, 0, code)
      assertEquals(w.items.count(Tables.runLedger), 0, code)
      assertEquals(w.items.count(Tables.artifactRegistry), 0, code)
      assertEquals(w.loader.started.size, 0, code)
      assertEquals(w.pointerReads, 0, code)
    // dryRun = false alone is not enough: no live part was composed
    refused("LIVE_LOAD_NOT_AVAILABLE")((_, o) => o.copy(dryRun = false, bulkLoad = settings))
    // a dry run can never carry a bulk loader
    refused("DRY_RUN_WITH_LIVE_PART")((w, o) => o.copy(bulkLoad = settings, live = Some(w.live())))
    // the target configuration of the loader request is required
    refused("BULK_LOAD_SETTINGS_INCOMPLETE")((w, o) =>
      o.copy(dryRun = false, live = Some(w.live()))
    )
    refused("BULK_LOAD_SETTINGS_INCOMPLETE")((w, o) =>
      o.copy(dryRun = false, bulkLoad = settings.copy(iamRoleArn = None), live = Some(w.live()))
    )
    // synthetic vectors (the only vector source that exists) never go to a live target
    refused("LIVE_VECTORS_NOT_AVAILABLE")(
      (w, o) => o.copy(dryRun = false, bulkLoad = settings, live = Some(w.live())),
      vectors = true
    )
    refused("BAD_POLLING")((w, o) =>
      o.copy(
        dryRun = false,
        bulkLoad = settings,
        live = Some(w.live(polling = BulkLoadPolling(maxPolls = 0)))
      )
    )
    refused("BAD_LIVE_PART")((w, o) =>
      o.copy(dryRun = false, bulkLoad = settings, live = Some(w.live(writer = " ")))
    )
  }

  // ---------------------------------------------------------------- the happy path

  test(
    "a live load submits ONCE with the configured role, polls within bounds and records every state"
  ) {
    val w = World()
    completed(w, "LOAD_IN_QUEUE", "LOAD_IN_PROGRESS", "LOAD_IN_PROGRESS", "LOAD_COMPLETED")
    val report = right(w.load(run1))
    assertEquals(report.outcome, LoadReport.Completed, report.failedSteps.toString)
    assertEquals(report.dryRun, false)
    // ONE start, with the manifest's request: the CSV prefix of this run and the configured role
    assertEquals(w.loader.started.size, 1)
    val request = w.loader.started.head
    val csvPrefix = s"s3://${LoadBench.Bucket}/graph/runs/${run1.value}/neptune/csv/"
    assertEquals(request("source").str, csvPrefix)
    assertEquals(request("iamRoleArn").str, RoleArn)
    assertEquals(request("region").str, TestKit.Region)
    assertEquals(request("format").str, "csv")
    assertEquals(request("failOnError").str, "TRUE")
    assertEquals(request("queueRequest").str, "FALSE")
    // bounded polling: 4 status reads, a wait after each one that was not final
    assertEquals(w.loader.polled.toVector, Vector.fill(4)(w.loader.LoadId))
    assertEquals(w.sleeper.delays.toVector, Vector(5000L, 5000L, 5000L))
    // the journal: every state transition beyond PREPARED_NOT_SUBMITTED, in order
    assertEquals(
      w.states,
      Vector("SUBMIT_INTENT", "SUBMITTED", "IN_PROGRESS", "IN_PROGRESS", "LOADED")
    )
    val journal = w.journal
    assertEquals(journal.map(_.seq), Vector(1, 2, 3, 4, 5))
    assertEquals(
      journal.map(_.loaderStatus).drop(2),
      Vector(Some("LOAD_IN_QUEUE"), Some("LOAD_IN_PROGRESS"), Some("LOAD_COMPLETED"))
    )
    assertEquals(journal.head.loadId, None)
    assert(journal.tail.forall(_.loadId.contains(w.loader.LoadId)))
    journal.foreach { t =>
      assertEquals(t.dryRun, false)
      assertEquals(t.cluster, Cluster)
      assertEquals(t.sourceUri, csvPrefix)
      assertEquals(t.graphRunId, contentId)
      assertEquals((t.preparedByLoadRunId, t.recordedByLoadRunId), (run1, run1))
      assertEquals(t.attempt, 1)
      assertEquals(t.provenance.step, Steps.NeptuneSubmit)
    }
    assertEquals(journal.last.totalRecords, Some(42L))
    // the journal lies BESIDE the CSV prefix: the loader job reads everything under its source
    assert(w.journalKeys.forall(!_.contains("/neptune/csv/")))
    assert(
      w.bench
        .keys(S3Area.GRAPH)
        .filter(_.contains("/neptune/csv/"))
        .forall(_.matches(".*\\.csv(\\.gz)?"))
    )
    // the ledger step and the report state the truth
    val step = submit(report)
    assertEquals(step.status, RunStepStatus.SUCCEEDED)
    assertEquals(step.counts("submitted"), 1L)
    assertEquals(step.counts("polls"), 4L)
    assertEquals(step.counts("state.LOADED"), 1L)
    assertEquals(step.counts("graphPointerServed"), 1L)
    assertEquals(step.counts("totalRecords"), 42L)
    val bulk = report.bulkLoad.get
    assertEquals((bulk.state, bulk.attempts, bulk.cluster), ("LOADED", 1, Cluster))
    assertEquals(bulk.loadId, Some(w.loader.LoadId))
    assertEquals(bulk.transitions.map(_.state), w.states)
    assert(bulk.transitions.forall(t => w.journalKeys.exists(k => t.s3Uri.endsWith(k))))
    // the bulk-load manifest describes FILES and is not rewritten
    assertEquals(report.graph.loadStatus, NeptuneBulkLoadManifest.PreparedNotSubmitted)
    val text = LoadReport.text(report)
    assertEquals(
      text.linesIterator.next(),
      "*** LIVE LOAD (dryRun = false): the stores named under 'targets' were written ***"
    )
    assert(text.contains("BULK LOAD (submission journal; state LOADED; attempts 1)"))
    assert(!text.contains("DRY RUN"))
    assert(report.targets.contains("NOT AWS"), "the targets are what the composer said they are")
    assert(report.limitations.head.startsWith("NOT a dry run (dryRun = false)"))
    assert(report.limitations.exists(_.contains("ends in state LOADED")))
    assert(!report.limitations.exists(_.contains("no loader job was started")))
  }

  test("a live load states dryRun=false in every artifact and embeds nothing") {
    val w = World()
    completed(w, "LOAD_COMPLETED")
    val report = right(w.load(run1))
    Vector(
      S3Area.REPORTS -> Loader.ReportName,
      S3Area.GRAPH -> Loader.BulkLoadManifestName,
      S3Area.SEMANTIC_CONTEXT -> Loader.VectorInputManifestName
    ).foreach { (area, name) =>
      val json = ujson.read(new String(w.bench.bytes(area, run1, name), UTF_8))
      assertEquals(json("dryRun").bool, false, name)
    }
    val manifest = ujson.read(
      new String(w.bench.bytes(S3Area.REPORTS, run1, Loader.RunManifestName), UTF_8)
    )
    assertEquals(manifest("parameters")("load.dryRun").str, "false")
    assertEquals(manifest("parameters")("load.live.cluster").str, Cluster)
    assert(
      manifest("outputSchemaVersions").arr.map(_.str).contains("neptune-bulk-load-transition-v1")
    )
    // VECTORS: texts and inputs are prepared; the stage is explicitly NOT embedded; no vector exists
    assertEquals(report.vectors.embeddingStatus, VectorInputManifest.NotEmbedded)
    assertEquals(report.vectors.embeddingModel, VectorInputManifest.NotEmbeddedModel)
    assertEquals(VectorIndexKind.values.map(w.vectors.count).sum, 0)
    assert(!report.steps.exists(_.step == Steps.Vectors))
    assertEquals(w.bench.vectorWriter.batches.toVector, Vector.empty)
    val inputs =
      new String(w.bench.bytes(S3Area.SEMANTIC_CONTEXT, run1, Loader.VectorInputsName), UTF_8)
    assertEquals(inputs.linesIterator.size, 5)
    assert(!inputs.contains("SYNTHETIC-TEST-ONLY"))
    assert(inputs.linesIterator.forall(_.contains("NOT_EMBEDDED_PHASE_8:0")))
    assert(report.limitations.exists(_.startsWith("No embedding and no vector exists")))
    // a stored live report passes its own rules; the same report claiming a dry run does not
    assertEquals(LoadReport.validate(report), Vector.empty)
    assert(LoadReport.validate(report.copy(bulkLoad = None)).nonEmpty)
    assert(LoadReport.validate(report.copy(dryRun = true)).nonEmpty)
    // a dry-run entry never satisfies a live step: the live run executed every step itself
    assert(report.steps.forall(_.disposition == StepDisposition.EXECUTED))
  }

  // ---------------------------------------------------------------- idempotent resume

  test("a re-run never submits a succeeded load again: same run id, and a NEW run id") {
    val w = World()
    completed(w, "LOAD_IN_PROGRESS", "LOAD_COMPLETED")
    right(w.load(run1))
    val objects = w.bench.objects.created
    val polls = w.loader.polled.size
    // the same run id: every step is final, nothing is even looked at
    val same = right(w.load(run1))
    assert(same.steps.forall(_.disposition == StepDisposition.ALREADY_DONE_THIS_RUN))
    assertEquals(w.loader.started.size, 1)
    assertEquals(w.loader.polled.size, polls)
    // a NEW run id: the files are skipped as unchanged; the submit step runs, reads the journal,
    // finds LOADED, checks the pointer, and submits NOTHING
    val reads = w.pointerReads
    val other = right(w.load(run2))
    assertEquals(other.outcome, LoadReport.Completed)
    assertEquals(w.loader.started.size, 1, "never submitted twice")
    assertEquals(w.loader.polled.size, polls, "a finished job is not polled again")
    assertEquals(w.pointerReads, reads + 1)
    assertEquals(
      other.steps.find(_.step == Steps.NeptuneCsv).map(_.disposition),
      Some(StepDisposition.SKIPPED_UNCHANGED_EARLIER_RUN)
    )
    val step = submit(other)
    assertEquals(
      (step.status, step.disposition),
      (RunStepStatus.SUCCEEDED, StepDisposition.EXECUTED)
    )
    assertEquals((step.counts("submitted"), step.counts("journalRecordsWritten")), (0L, 0L))
    assertEquals(step.counts("state.LOADED"), 1L)
    assertEquals(w.states, Vector("SUBMIT_INTENT", "SUBMITTED", "IN_PROGRESS", "LOADED"))
    // ONE journal, keyed by the graph CONTENT id and the cluster, never by a load run
    val journalPrefix =
      s"graph/runs/${contentId.value}/neptune/submission/${BulkLoadJournal.clusterSegment(Cluster)}/"
    assert(w.journalKeys.forall(_.startsWith(journalPrefix)), w.journalKeys.toString)
    assert(!w.journalKeys.exists(k => k.contains(run1.value) || k.contains(run2.value)))
    assertEquals(other.bulkLoad.map(_.state), Some("LOADED"))
    // the new run wrote only its own run manifest and report (2 + 1 objects), nothing else
    assertEquals(w.bench.objects.created, objects + 3)
    // LOADED, but the cluster no longer serves the graph: reported, and still nothing is submitted
    w.served = Left(PortError.NotFound("no served graph run"))
    val gone = right(w.load(run3))
    assertEquals(gone.outcome, LoadReport.CompletedWithFailedSteps)
    assert(submit(gone).failures.exists(_.startsWith("GRAPH_POINTER_NOT_SERVED")))
    assertEquals(w.loader.started.size, 1)
  }

  test(
    "a load found IN PROGRESS is polled, not submitted; polls that run out leave the job alone"
  ) {
    val w = World()
    completed(w, "LOAD_IN_PROGRESS")
    val first = right(w.load(run1, polling = BulkLoadPolling(maxPolls = 3, intervalMs = 1000)))
    assertEquals(first.outcome, LoadReport.CompletedWithFailedSteps)
    val step = submit(first)
    assertEquals(step.status, RunStepStatus.FAILED)
    assert(step.failures.exists(_.startsWith("BULK_LOAD_STILL_RUNNING")), step.failures.toString)
    assertEquals(step.counts("polls"), 3L)
    assertEquals(w.sleeper.delays.toVector, Vector(1000L, 1000L, 1000L))
    assertEquals(w.states, Vector("SUBMIT_INTENT", "SUBMITTED", "IN_PROGRESS"))
    assertEquals(first.bulkLoad.map(_.state), Some("IN_PROGRESS"))
    assert(first.limitations.exists(_.contains("ends in state IN_PROGRESS")))
    // the run is closed (its report is immutable); a NEW run resumes polling the SAME job
    assert(w.load(run1).left.exists(_.code == "RUN_ENDED_WITH_FAILED_STEPS"))
    w.loader.statuses.clear()
    completed(w, "LOAD_IN_PROGRESS", "LOAD_COMPLETED")
    val second = right(w.load(run2))
    assertEquals(second.outcome, LoadReport.Completed, second.failedSteps.toString)
    assertEquals(w.loader.started.size, 1, "the job found in progress is not submitted again")
    assertEquals(w.loader.polled.toSet, Set(w.loader.LoadId))
    assertEquals(w.states, Vector("SUBMIT_INTENT", "SUBMITTED", "IN_PROGRESS", "LOADED"))
    assertEquals(w.journal.last.recordedByLoadRunId, run2)
    assertEquals(w.journal.last.preparedByLoadRunId, run1)
  }

  test("an unreadable status leaves the job as it is; the time bound stops polling") {
    val w = World()
    w.loader.statuses += Left(PortError.Unavailable("neptune-loader", "HTTP 503"))
    val r = right(w.load(run1))
    assert(submit(r).failures.exists(_.startsWith("BULK_LOAD_STATUS_UNREADABLE")))
    assertEquals(w.states, Vector("SUBMIT_INTENT", "SUBMITTED"))
    // the load's own time bound ends polling as a failure of the load (the job is recorded)
    val t = World()
    completed(t, "LOAD_IN_PROGRESS")
    val bounded = LoadBounds.Default.copy(maxDurationMs = 12000)
    val late = t.bench
      .loader(
        run1,
        withVectors = false,
        change = _.copy(
          dryRun = false,
          bulkLoad = settings,
          live = Some(t.live(polling = BulkLoadPolling(maxPolls = 100, intervalMs = 5000)))
        )
      )
      .load(LoadBench.verify(bounds = bounded))
    assert(late.left.exists(_.kind == FailureKind.BOUNDS), late.toString)
    assertEquals(t.states.take(2), Vector("SUBMIT_INTENT", "SUBMITTED"))
    assertEquals(t.loader.started.size, 1)
  }

  // ---------------------------------------------------------------- failure states

  test(
    "a FAILED load is recorded with its error codes and is resubmitted only by a human decision"
  ) {
    val w = World()
    w.loader.statuses += ScriptedBulkLoader.status(
      w.loader.LoadId,
      "LOAD_FAILED",
      Vector(
        BulkLoadError("PARSING_ERROR", Some("vertex-Work-00001.csv"), Some(7L)),
        BulkLoadError("PARSING_ERROR", None, None),
        BulkLoadError("FROM_OR_TO_VERTEX_ARE_MISSING", None, None)
      )
    )
    val first = right(w.load(run1))
    assertEquals(first.outcome, LoadReport.CompletedWithFailedSteps)
    assert(
      submit(first).failures.exists(f =>
        f.startsWith("BULK_LOAD_FAILED") && f.contains("PARSING_ERROR")
      )
    )
    assertEquals(w.states.last, "LOAD_FAILED")
    assertEquals(
      w.journal.last.errorCodes,
      Vector("PARSING_ERROR", "FROM_OR_TO_VERTEX_ARE_MISSING")
    )
    assertEquals(w.journal.last.loaderStatus, Some("LOAD_FAILED"))
    assertEquals(first.bulkLoad.map(_.state), Some("LOAD_FAILED"))
    // found FAILED by a new run: nothing is submitted
    val second = right(w.load(run2))
    assert(submit(second).failures.exists(_.startsWith("BULK_LOAD_PREVIOUSLY_FAILED")))
    assertEquals(w.loader.started.size, 1)
    assertEquals(w.states.size, 3)
    // the human decision: resubmit. The failed job left part of the graph (here: the pointer)
    w.served = Right(pointer(contentId))
    w.loader.statuses.clear()
    completed(w, "LOAD_COMPLETED")
    val third = right(w.load(run3, resume = BulkLoadResume.Resubmit))
    assertEquals(third.outcome, LoadReport.Completed, third.failedSteps.toString)
    assertEquals(w.loader.started.size, 2)
    assertEquals(
      w.states,
      Vector("SUBMIT_INTENT", "SUBMITTED", "LOAD_FAILED", "SUBMIT_INTENT", "SUBMITTED", "LOADED")
    )
    assertEquals(w.journal.map(_.attempt), Vector(1, 1, 1, 2, 2, 2))
    assertEquals(third.bulkLoad.map(_.attempts), Some(2))
    // CANCELLED and unknown terminal words are failures too, never a success
    val c = World()
    completed(c, "LOAD_CANCELLED_BY_USER")
    assertEquals(right(c.load(run1)).bulkLoad.map(_.state), Some("LOAD_CANCELLED"))
    val u = World()
    completed(u, "LOAD_SOMETHING_NEW")
    val unknownWord = right(u.load(run1))
    assertEquals(unknownWord.bulkLoad.map(_.state), Some("LOAD_FAILED"))
    // fail-safe, and the RAW word is journalled and reported so that a human can decide
    assertEquals(u.journal.last.loaderStatus, Some("LOAD_SOMETHING_NEW"))
    assert(u.journal.last.detail.exists(_.contains("not known to this client")))
    assertEquals(unknownWord.bulkLoad.flatMap(_.loaderStatus), Some("LOAD_SOMETHING_NEW"))
    assert(
      submit(unknownWord).failures.exists(f =>
        f.contains("LOAD_SOMETHING_NEW") && f.contains("does not know")
      )
    )
    assert(LoadReport.text(unknownWord).contains("LOAD_SOMETHING_NEW"))
    // a known failure word carries no such note
    assertEquals(w.journal(2).detail, None)
    // a word that is not a LOAD_ word at all is never an end: the job is polled on
    val o = World()
    completed(o, "SOMETHING_ELSE")
    val polledOn = right(o.load(run1, polling = BulkLoadPolling(maxPolls = 2, intervalMs = 0)))
    assert(submit(polledOn).failures.exists(_.startsWith("BULK_LOAD_STILL_RUNNING")))
    assertEquals(o.journal.last.loaderStatus, Some("SOMETHING_ELSE"))
  }

  // ---------------------------------------------------------------- re-packaged files (N1)

  /** The same exchange, packaged differently: other CSV files, hence another `bulkLoadId`. */
  private val repackaged: LoadOptions => LoadOptions = _.copy(csvGzip = true)

  private def journalAfter(first: World => Unit): (World, String) =
    val w = World()
    first(w)
    val firstFiles = w.journal.head.bulkLoadId
    (w, firstFiles)

  test(
    "re-packaged files find the SAME journal: an UNKNOWN outcome still blocks every submission"
  ) {
    val (w, firstFiles) = journalAfter { w =>
      w.loader.startReply = () => Left(PortError.Timeout("neptune-loader"))
      right(w.load(run1))
    }
    w.loader.startReply = () => Right(w.loader.LoadId)
    assertEquals(w.states, Vector("SUBMIT_INTENT", "SUBMIT_OUTCOME_UNKNOWN"))
    // run B: the same exchange, other CSV options -> new files, a new graph step, the SAME journal
    val b = right(w.load(run2, change = repackaged))
    val graph = b.steps.find(_.step == Steps.NeptuneCsv).get
    assertEquals(graph.disposition, StepDisposition.EXECUTED, "the files really are new")
    assertNotEquals(b.graph.bulkLoadId, firstFiles)
    assert(submit(b).failures.exists(_.startsWith("BULK_LOAD_OUTCOME_UNKNOWN")), submit(b).toString)
    assertEquals(w.loader.started.size, 1, "no second request without a human decision")
    assertEquals(w.states.size, 2)
    assertEquals(b.bulkLoad.map(_.state), Some("SUBMIT_OUTCOME_UNKNOWN"))
    // the human decision: no job was started -> the NEW files are submitted, in the same journal
    completed(w, "LOAD_COMPLETED")
    val c = right(w.load(run3, resume = BulkLoadResume.ConfirmNoJobStarted, change = repackaged))
    assertEquals(c.outcome, LoadReport.Completed, c.failedSteps.toString)
    assertEquals(w.loader.started.size, 2)
    assertEquals(
      w.states,
      Vector(
        "SUBMIT_INTENT",
        "SUBMIT_OUTCOME_UNKNOWN",
        "SUBMIT_ABANDONED",
        "SUBMIT_INTENT",
        "SUBMITTED",
        "LOADED"
      )
    )
    // each record names the files it is about: the abandoned attempt the old ones, the new the new
    assertEquals(w.journal.take(3).map(_.bulkLoadId).distinct, Vector(firstFiles))
    assertEquals(w.journal.drop(3).map(_.bulkLoadId).distinct, Vector(c.graph.bulkLoadId))
    assert(w.loader.started.last("source").str.contains(run2.value), "the re-packaged CSV prefix")
  }

  test("re-packaged files: a job found IN PROGRESS is polled, never joined by a second job") {
    val (w, firstFiles) = journalAfter { w =>
      completed(w, "LOAD_IN_PROGRESS")
      right(w.load(run1, polling = BulkLoadPolling(maxPolls = 1, intervalMs = 0)))
    }
    assertEquals(w.states.last, "IN_PROGRESS")
    // run B re-packaged: the journal says a job of this graph content exists -> poll it
    val b = right(
      w.load(run2, polling = BulkLoadPolling(maxPolls = 1, intervalMs = 0), change = repackaged)
    )
    assert(submit(b).failures.exists(_.startsWith("BULK_LOAD_STILL_RUNNING")))
    assertEquals(w.loader.started.size, 1)
    // the job ends: the cluster holds the graph from the FIRST files; the new ones are not loaded
    w.loader.statuses.clear()
    completed(w, "LOAD_COMPLETED")
    val c = right(w.load(run3, change = repackaged))
    assertEquals(w.states.last, "LOADED")
    assertEquals(w.journal.last.bulkLoadId, firstFiles, "the record is about the job's files")
    assertEquals(w.journal.last.preparedByLoadRunId, run1)
    assert(
      submit(c).failures.exists(_.startsWith("BULK_LOAD_LOADED_FROM_OTHER_FILES")),
      submit(c).failures.toString
    )
    assertEquals(w.loader.started.size, 1)
    // and later runs with the re-packaged files still submit nothing by themselves
    val d = right(w.load(run4, change = repackaged))
    assert(submit(d).failures.exists(_.startsWith("BULK_LOAD_LOADED_FROM_OTHER_FILES")))
    assertEquals(w.loader.started.size, 1)
  }

  test(
    "re-packaged files: after a FAILED load nothing is submitted without the resubmit decision"
  ) {
    val (w, firstFiles) = journalAfter { w =>
      completed(w, "LOAD_FAILED")
      right(w.load(run1))
    }
    assertEquals(w.states.last, "LOAD_FAILED")
    // the pointer is ABSENT (the failed job loaded nothing that serves): without the shared journal
    // a re-packaged load would find an empty journal and an "empty" cluster and submit
    assertEquals(w.served.left.map(_.errorCode), Left(PortError.NotFound("x").errorCode))
    val b = right(w.load(run2, change = repackaged))
    assert(submit(b).failures.exists(_.startsWith("BULK_LOAD_PREVIOUSLY_FAILED")))
    assertEquals(w.loader.started.size, 1)
    assertEquals(w.states.size, 3)
    // the human decision submits the new files as attempt 2 of the same journal
    w.loader.statuses.clear()
    completed(w, "LOAD_COMPLETED")
    val c = right(w.load(run3, resume = BulkLoadResume.Resubmit, change = repackaged))
    assertEquals(c.outcome, LoadReport.Completed, c.failedSteps.toString)
    assertEquals(w.loader.started.size, 2)
    assertEquals(w.journal.map(_.attempt), Vector(1, 1, 1, 2, 2, 2))
    assertNotEquals(w.journal.last.bulkLoadId, firstFiles)
  }

  test(
    "re-packaged files after a LOADED graph: nothing is submitted; resubmit is a human decision"
  ) {
    val (w, firstFiles) = journalAfter { w =>
      completed(w, "LOAD_COMPLETED")
      right(w.load(run1))
    }
    val b = right(w.load(run2, change = repackaged))
    assertEquals(b.outcome, LoadReport.CompletedWithFailedSteps)
    assert(submit(b).failures.exists(_.contains(firstFiles)), submit(b).failures.toString)
    assertEquals(w.loader.started.size, 1)
    val c = right(w.load(run3, resume = BulkLoadResume.Resubmit, change = repackaged))
    assertEquals(c.outcome, LoadReport.Completed, c.failedSteps.toString)
    assertEquals(w.loader.started.size, 2)
  }

  test("submission attempts are bounded: after three, nothing is submitted whatever the option") {
    val w = World()
    w.served = Left(PortError.NotFound("no served graph run"))
    w.loader.statuses += ScriptedBulkLoader.status(w.loader.LoadId, "LOAD_FAILED")
    right(w.load(run1))
    right(w.load(run2, resume = BulkLoadResume.Resubmit))
    right(w.load(run3, resume = BulkLoadResume.Resubmit))
    assertEquals(w.loader.started.size, BulkLoadJournal.MaxAttempts)
    val fourth = right(w.load(run4, resume = BulkLoadResume.Resubmit))
    assert(submit(fourth).failures.exists(_.startsWith("BULK_LOAD_ATTEMPTS_EXHAUSTED")))
    assertEquals(w.loader.started.size, BulkLoadJournal.MaxAttempts)
  }

  test("an UNKNOWN submission outcome is never resubmitted without a human decision") {
    def unknown(): World =
      val w = World()
      w.loader.startReply = () => Left(PortError.Timeout("neptune-loader"))
      val r = right(w.load(run1))
      assert(
        submit(r).failures.exists(_.startsWith("BULK_LOAD_OUTCOME_UNKNOWN")),
        submit(r).failures.toString
      )
      assertEquals(w.states, Vector("SUBMIT_INTENT", "SUBMIT_OUTCOME_UNKNOWN"))
      assertEquals(w.loader.polled.size, 0)
      w.loader.startReply = () => Right(w.loader.LoadId)
      w
    // no decision: refused, nothing sent
    val a = unknown()
    val refused = right(a.load(run2))
    assert(submit(refused).failures.exists(_.startsWith("BULK_LOAD_OUTCOME_UNKNOWN")))
    assertEquals(a.loader.started.size, 1)
    assertEquals(a.states.size, 2)
    // the human found the job: adopt it, poll it, never submit again
    completed(a, "LOAD_COMPLETED")
    val adopted = right(a.load(run3, resume = BulkLoadResume.Adopt(a.loader.LoadId)))
    assertEquals(adopted.outcome, LoadReport.Completed, adopted.failedSteps.toString)
    assertEquals(a.loader.started.size, 1)
    assertEquals(a.states, Vector("SUBMIT_INTENT", "SUBMIT_OUTCOME_UNKNOWN", "SUBMITTED", "LOADED"))
    assertEquals(a.journal(2).adopted, true)
    // the human verified that no job was started: recorded, then a second attempt
    val b = unknown()
    completed(b, "LOAD_COMPLETED")
    val again = right(b.load(run2, resume = BulkLoadResume.ConfirmNoJobStarted))
    assertEquals(again.outcome, LoadReport.Completed, again.failedSteps.toString)
    assertEquals(b.loader.started.size, 2)
    assertEquals(
      b.states,
      Vector(
        "SUBMIT_INTENT",
        "SUBMIT_OUTCOME_UNKNOWN",
        "SUBMIT_ABANDONED",
        "SUBMIT_INTENT",
        "SUBMITTED",
        "LOADED"
      )
    )
    // a job id that is not one is refused
    val c = unknown()
    val bad = right(c.load(run2, resume = BulkLoadResume.Adopt("not a job id")))
    assert(submit(bad).failures.exists(_.startsWith("BAD_LOAD_ID")))
    assertEquals(c.states.size, 2)
  }

  test(
    "a process that died after recording its intent leaves an unknown outcome, not a second job"
  ) {
    val w = World()
    w.loader.startReply = () => throw IllegalStateException("the process dies here")
    val died = w.load(run1)
    assert(died.left.exists(_.code == "UNEXPECTED"), died.toString)
    assertEquals(w.states, Vector("SUBMIT_INTENT"))
    w.loader.startReply = () => Right(w.loader.LoadId)
    // the same run id continues: the journal says a job may exist, so nothing is submitted
    val resumed = right(w.load(run1))
    assert(submit(resumed).failures.exists(_.startsWith("BULK_LOAD_OUTCOME_UNKNOWN")))
    assertEquals(submit(resumed).attempt, 2)
    assertEquals(w.loader.started.size, 1)
  }

  test("a request the service REFUSED started no job: the next load submits again by itself") {
    val w = World()
    w.loader.startReply = () => Left(PortError.Rejected("HTTP 400 BadRequestException", "refused"))
    val first = right(w.load(run1))
    assert(submit(first).failures.exists(_.startsWith("BULK_LOAD_SUBMIT_REFUSED")))
    assertEquals(w.states, Vector("SUBMIT_INTENT", "SUBMIT_REFUSED"))
    w.loader.startReply = () => Right(w.loader.LoadId)
    completed(w, "LOAD_COMPLETED")
    val second = right(w.load(run2))
    assertEquals(second.outcome, LoadReport.Completed, second.failedSteps.toString)
    assertEquals(
      w.states,
      Vector("SUBMIT_INTENT", "SUBMIT_REFUSED", "SUBMIT_INTENT", "SUBMITTED", "LOADED")
    )
    // which answers prove that no job was started
    assert(BulkLoader.provesNotStarted(PortError.AccessDenied("neptune-loader")))
    assert(BulkLoader.provesNotStarted(PortError.Throttled("x", None)))
    assert(!BulkLoader.provesNotStarted(PortError.Timeout("neptune-loader")))
    assert(!BulkLoader.provesNotStarted(PortError.Unavailable("neptune-loader", "HTTP 500")))
    assert(!BulkLoader.provesNotStarted(PortError.Malformed("neptune-loader reply has no load ID")))
  }

  // ---------------------------------------------------------------- the target cluster

  test(
    "only an EMPTY cluster is submitted to: another graph, this graph or an unreadable pointer refuse"
  ) {
    def refusedWith(code: String)(served: Either[PortError, GraphRunInfo]) =
      val w = World()
      w.served = served
      val r = right(w.load(run1))
      assertEquals(r.outcome, LoadReport.CompletedWithFailedSteps)
      assert(submit(r).failures.exists(_.startsWith(code)), submit(r).failures.toString)
      assertEquals(w.loader.started.size, 0, code)
      assertEquals(w.states, Vector.empty, code)
      assertEquals(r.bulkLoad.map(_.state), Some("NOT_SUBMITTED"))
      assert(r.limitations.exists(_.contains("ends in state NOT_SUBMITTED")))
    refusedWith("CLUSTER_SERVES_ANOTHER_GRAPH")(Right(pointer(Samples.otherRun)))
    refusedWith("CLUSTER_ALREADY_SERVES_THIS_GRAPH")(Right(pointer(contentId)))
    refusedWith("CLUSTER_STATE_UNREADABLE")(
      Left(PortError.Malformed("more than one GraphRun vertex"))
    )
    refusedWith("CLUSTER_STATE_UNREADABLE")(Left(PortError.AccessDenied("neptune")))
  }

  test("a resume option that does not apply to the journal's state does nothing") {
    val w = World()
    val r = right(w.load(run1, resume = BulkLoadResume.Resubmit))
    assert(submit(r).failures.exists(_.startsWith("BULK_LOAD_RESUME_NOT_APPLICABLE")))
    assertEquals(w.loader.started.size, 0)
    assertEquals(w.pointerReads, 0)
    val loaded = World()
    completed(loaded, "LOAD_COMPLETED")
    right(loaded.load(run1))
    val adopt = right(loaded.load(run2, resume = BulkLoadResume.Adopt(loaded.loader.LoadId)))
    assert(submit(adopt).failures.exists(_.startsWith("BULK_LOAD_RESUME_NOT_APPLICABLE")))
    // Resubmit on a LOADED journal whose graph IS served submits nothing either
    val again = right(loaded.load(run3, resume = BulkLoadResume.Resubmit))
    assertEquals(again.outcome, LoadReport.Completed)
    assertEquals(loaded.loader.started.size, 1)
  }

  test("another writer that appended first stops this run before any request is sent") {
    // a store in which another process creates journal record 1 just before this run's put
    final class Racing(inner: ObjectStore) extends ObjectStore:
      def put(key: ObjectKey, bytes: Array[Byte], contentType: String, mode: PutMode) =
        if key.key.endsWith("transition-0001.json") then
          // the other process's record: the same intent, written by another writer
          val theirs = new String(bytes, UTF_8).replace("\"writer-1\"", "\"writer-0\"")
          assert(theirs != new String(bytes, UTF_8))
          inner.put(key, theirs.getBytes(UTF_8), contentType, mode)
        inner.put(key, bytes, contentType, mode)
      def get(key: ObjectKey, maxBytes: Long) = inner.get(key, maxBytes)
      def head(key: ObjectKey) = inner.head(key)
      def list(bucket: String, prefix: String, limit: Int, continuation: Option[String]) =
        inner.list(bucket, prefix, limit, continuation)
    val w = World(Racing(_))
    val r = right(w.load(run1))
    assert(
      submit(r).failures.exists(_.startsWith("BULK_LOAD_CONCURRENT_WRITER")),
      submit(r).failures.toString
    )
    assertEquals(w.loader.started.size, 0)
  }

  // ---------------------------------------------------------------- the journal itself

  test("journal: create-only, ordered, bounded; a foreign or broken record fails closed") {
    val store = scholarchain.storage.memory.InMemoryObjectStore()
    val a = BulkLoadJournal(store, LoadBench.Bucket, "graph/runs/x/neptune/submission/cluster-1/")
    val b = BulkLoadJournal(store, LoadBench.Bucket, "graph/runs/x/neptune/submission/cluster-1/")
    assertEquals(right(a.read()).state, None)
    def record(seq: Int, state: String, writer: String, loadId: Option[String] = None) =
      BulkLoadTransition(
        seq,
        state,
        1,
        dryRun = false,
        NeptuneBulkLoadManifest.IdPrefix + "0" * 64,
        contentId,
        run1,
        run1,
        Cluster,
        "s3://sample-load/graph/runs/x/neptune/csv/",
        writer,
        TestKit.T0.toString,
        loadId,
        provenance = Samples.loadProvenance.copy(step = Steps.NeptuneSubmit, runId = run1)
      )
    val first = record(1, BulkLoadPhase.SubmitIntent, "writer-a")
    assert(a.append(first).isRight)
    // the same writer repeating its own put (a lost acknowledgement) is not a conflict
    assert(a.append(first).isRight)
    // another writer cannot take the same sequence number
    assert(
      b.append(record(1, BulkLoadPhase.SubmitIntent, "writer-b"))
        .left
        .exists(_.isInstanceOf[PortError.ConditionFailed])
    )
    assert(a.append(record(2, BulkLoadPhase.Submitted, "writer-a", Some("job-1"))).isRight)
    val view = right(b.read())
    assertEquals(view.transitions.map(_._1.state), Vector("SUBMIT_INTENT", "SUBMITTED"))
    assertEquals(
      (view.state, view.loadId, view.nextSeq, view.attempts),
      (Some("SUBMITTED"), Some("job-1"), 3, 1)
    )
    // record rules: a dry run has no journal; a job id exactly while a job exists; known states
    def invalid(t: BulkLoadTransition) = assert(BulkLoadTransition.validate(t).nonEmpty, t.toString)
    invalid(first.copy(dryRun = true))
    invalid(first.copy(loadId = Some("job-1")))
    invalid(record(2, BulkLoadPhase.Submitted, "w"))
    invalid(first.copy(state = "DONE"))
    invalid(first.copy(seq = 0))
    invalid(first.copy(attempt = BulkLoadJournal.MaxAttempts + 1))
    invalid(first.copy(loaderStatus = Some("free text from a reply")))
    invalid(first.copy(recordedByLoadRunId = run2))
    assertEquals(BulkLoadTransition.validate(first), Vector.empty)
    // a record that is not a transition fails the read (never skipped)
    val broken = scholarchain.storage.memory.InMemoryObjectStore()
    val key = right(ObjectKey.of(LoadBench.Bucket, "j/transition-0001.json"))
    assertEquals(
      right(broken.put(key, "{}\n".getBytes(UTF_8), "application/json", PutMode.CreateOnly)),
      WriteOutcome.Created
    )
    assert(
      BulkLoadJournal(broken, LoadBench.Bucket, "j/")
        .read()
        .left
        .exists(_.isInstanceOf[PortError.Malformed])
    )
    // another cluster has another journal
    assertNotEquals(
      BulkLoadJournal.clusterSegment("a:8182"),
      BulkLoadJournal.clusterSegment("b:8182")
    )
    assert(BulkLoadJournal.clusterSegment(Cluster).matches("cluster-[0-9a-f]{16}"))
  }

  test("a journal record of ANOTHER graph content or cluster fails the step closed: no submit") {
    val directory =
      s"graph/runs/${contentId.value}/neptune/submission/${BulkLoadJournal.clusterSegment(Cluster)}/"
    def foreign(graph: RunId, cluster: String) = BulkLoadTransition(
      1,
      BulkLoadPhase.SubmitIntent,
      1,
      dryRun = false,
      NeptuneBulkLoadManifest.IdPrefix + "0" * 64,
      graph,
      run1,
      run2,
      cluster,
      "s3://sample-load/graph/runs/x/neptune/csv/",
      "writer-x",
      TestKit.T0.toString,
      provenance = Samples.loadProvenance.copy(step = Steps.NeptuneSubmit, runId = run2)
    )
    Vector(foreign(Samples.otherRun, Cluster), foreign(contentId, "another-cluster:8182")).foreach {
      record =>
        val w = World()
        assert(BulkLoadJournal(w.bench.objects, LoadBench.Bucket, directory).append(record).isRight)
        val r = w.load(run1)
        assert(r.left.exists(_.code == "BULK_LOAD_JOURNAL_FOREIGN"), r.toString)
        assertEquals(w.loader.started.size, 0)
        assertEquals(w.pointerReads, 0)
    }
    // a record of the SAME graph content and cluster but OTHER files is not foreign: it is an
    // earlier attempt of this journal, and its unknown outcome blocks the submission
    val w = World()
    assert(
      BulkLoadJournal(w.bench.objects, LoadBench.Bucket, directory)
        .append(foreign(contentId, Cluster))
        .isRight
    )
    val r = right(w.load(run1))
    assert(submit(r).failures.exists(_.startsWith("BULK_LOAD_OUTCOME_UNKNOWN")))
    assertEquals(w.loader.started.size, 0)
  }

  test("the same files on ANOTHER cluster have a journal of their own: it is another target") {
    val w = World()
    completed(w, "LOAD_COMPLETED")
    right(w.load(run1))
    // the same files, another cluster: a journal of its own (empty), so a submission is attempted
    val other = LiveLoad(
      w.loader,
      () => Left(PortError.NotFound("x")),
      "other-cluster:8182",
      w.sleeper,
      "writer-2",
      BulkLoadPolling(2, 0)
    )
    val r = right(
      w.bench
        .loader(
          run2,
          withVectors = false,
          change = _.copy(dryRun = false, bulkLoad = settings, live = Some(other))
        )
        .load(LoadBench.verify())
    ).report
    assertEquals(w.loader.started.size, 2, "another cluster is another target")
    assertEquals(r.bulkLoad.map(_.cluster), Some("other-cluster:8182"))
    assertEquals(w.journalKeys.map(_.split('/').dropRight(1).last).distinct.size, 2)
  }
