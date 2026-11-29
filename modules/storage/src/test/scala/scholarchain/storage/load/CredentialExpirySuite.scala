package scholarchain.storage.load

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration

import scala.collection.mutable

import scholarchain.core.aws.{AwsCredentials, Clock, HttpOutcome, HttpRequest}
import scholarchain.core.enums.{DataScope, RunStepStatus, VectorIndexKind}
import scholarchain.core.id.RunId
import scholarchain.core.port.{ObjectKey, PortError, PutMode}
import scholarchain.storage.aws.AwsHttp
import scholarchain.storage.contract.{DynamoBackend, NeptuneFixture}
import scholarchain.storage.load.Loader.Steps
import scholarchain.storage.neptune.{
  BulkLoadSettings,
  NeptuneBulkLoadClient,
  NeptuneGraphModel as M
}
import scholarchain.storage.s3.S3Area
import scholarchain.storage.testkit.*
import scholarchain.storage.testkit.TestKit.right

/** CREDENTIALS THAT EXPIRE IN THE MIDDLE OF A LOAD, against the live adapters over the in-process
  * emulators (no AWS, no socket). From a chosen moment on EVERY emulator answers as a service does
  * to an expired session token:
  *   - S3: HTTP 400, code `ExpiredToken` (documented S3 error code);
  *   - DynamoDB: HTTP 400, type `ExpiredTokenException` (documented common error);
  *   - S3 Vectors and Neptune: HTTP 403. The exact answer of these two services to an expired token
  *     is UNVERIFIED (not on the pages read); the adapters treat ANY 403 as an access error, so the
  *     tests hold whatever the code is.
  * What is shown: the load fails closed, nothing written says that it or the interrupted step
  * succeeded, a later run with fresh credentials completes without a conflict and without writing
  * anything twice, and the bulk load is never submitted twice.
  */
class CredentialExpirySuite extends munit.FunSuite:
  override def munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(5, "min")

  private val run1 = Samples.loadRun
  private val run2: RunId = right(RunId.parse("run-2a2b2c2d-3e3f-4a4b-8c8d-9e9f0a0b0c0d"))
  private val run3: RunId = right(RunId.parse("run-3a3b3c3d-4e4f-4a5b-8c9d-0e1f2a3b4c5d"))
  private val Tables = DynamoBackend.Tables

  /** The stores of one "account", with one expiry switch for all of them. */
  private final class Deployment:
    val e: LoadBench.Emulated = LoadBench.emulated()
    val loader = NeptuneLoaderEmulator()
    val graph = NeptuneEmulator()
    var total = 0

    /** Credentials are expired from the request for which this first holds, and stay expired. */
    var expiresAt: (Int, HttpRequest) => Boolean = (_, _) => false
    var expired = false

    private def gate(reply: => HttpOutcome): HttpRequest => Option[HttpOutcome] = req =>
      total += 1
      if !expired && expiresAt(total, req) then expired = true
      Option.when(expired)(reply)

    private val message = s"The provided token has expired. ${TestKit.SentinelToken}"
    e.s3.gate = gate(
      TestKit.text(400, s"<Error><Code>ExpiredToken</Code><Message>$message</Message></Error>")
    )
    e.dynamo.gate = gate(
      TestKit.json(
        400,
        ujson.Obj(
          "__type" -> "com.amazonaws.dynamodb.v20120810#ExpiredTokenException",
          "message" -> message
        )
      )
    )
    // UNVERIFIED answers: any 403 is an access error for these adapters
    e.vectors.gate = gate(TestKit.json(403, ujson.Obj("message" -> message)))
    loader.gate = gate(TestKit.json(403, ujson.Obj("detailedMessage" -> message)))
    graph.gate = gate(TestKit.json(403, ujson.Obj("detailedMessage" -> message)))

    def renew(): Unit =
      expired = false
      expiresAt = (_, _) => false

    // ---- the live part (a real bulk-load client and graph adapter over emulators)
    private val client = NeptuneBulkLoadClient(
      TestKit.http(loader, "neptune-db"),
      loader.endpoint,
      TestKit.quickRetry
    )
    private val store = NeptuneFixture.store(graph)
    val settings = BulkLoadSettings(
      Some(s"s3://${LoadBench.Bucket}/graph/"),
      Some("arn:aws:iam::000000000000:role/sample-neptune-loader"),
      Some(TestKit.Region)
    )
    loader.statusReply = ujson.Obj(
      "status" -> "200 OK",
      "payload" -> ujson.Obj(
        "overallStatus" -> ujson.Obj("status" -> "LOAD_COMPLETED", "totalRecords" -> 64)
      )
    )

    /** The "cluster" serves the graph pointer once a job was started and the status was asked. */
    private def servePointer(): Unit =
      if loader.started.nonEmpty && graph.vertexCount == 0 then
        val info = right(
          GraphValidator.validate(
            MemoryRows(LoadFixture.data),
            GraphParams(
              M.graphContentRunId(Samples.exportRun, LoadFixture.exchange.manifestSha256),
              Samples.exportRun,
              scratchCandidate = true,
              DataScope.SYNTHETIC_FIXTURE
            )
          )
        ).info
        graph.addVertex(M.graphRun(info))

    def live(resume: BulkLoadResume): LiveLoad = LiveLoad(
      client,
      () => { servePointer(); store.graphRun() },
      s"${loader.endpoint.getHost}:${loader.endpoint.getPort}",
      _ => (),
      "writer-expiry",
      BulkLoadPolling(maxPolls = 3, intervalMs = 0),
      resume
    )

    def dry(run: RunId): Either[LoadFailure, LoadReport] =
      e.bench.loader(run).load(LoadBench.verify()).map(_.report)

    def liveLoad(
        run: RunId,
        resume: BulkLoadResume = BulkLoadResume.Automatic
    ): Either[LoadFailure, LoadReport] =
      e.bench
        .loader(
          run,
          withVectors = false,
          change = _.copy(dryRun = false, bulkLoad = settings, live = Some(live(resume)))
        )
        .load(LoadBench.verify())
        .map(_.report)

    def keys(run: RunId): Set[String] =
      S3Area.values.toVector.flatMap(e.bench.keys).filter(_.contains(run.value)).toSet
    def journal: Vector[String] =
      e.bench
        .keys(S3Area.GRAPH)
        .filter(_.contains("/neptune/submission/"))
        .sorted
        .map { k =>
          val bytes =
            right(e.bench.objects.get(right(ObjectKey.of(LoadBench.Bucket, k)), 65536)).get
          ujson.read(new String(bytes, UTF_8))("state").str
        }
    def vectorCount: Int =
      VectorIndexKind.values
        .map(k => e.vectors.stored(LoadBench.VectorBucket, k.indexName).size)
        .sum

  private lazy val clean: (Deployment, LoadReport) =
    val d = Deployment()
    (d, right(d.dry(run1)))

  test(
    "the expired-token answers of S3 and DynamoDB are access errors: not retried, never 'absent'"
  ) {
    val d = Deployment()
    d.expired = true
    val key = right(ObjectKey.of(LoadBench.Bucket, "reports/runs/x/absent.json"))
    val before = d.e.s3.requests.size
    val got = d.e.objects.get(key, 10)
    assert(got.left.exists(_.isInstanceOf[PortError.AccessDenied]), got.toString)
    assertEquals(d.e.s3.requests.size, before + 1, "one request: no retry, no listing probe")
    val put = d.e.objects.put(key, "x".getBytes(UTF_8), "text/plain", PutMode.CreateOnly)
    assert(put.left.exists(_.isInstanceOf[PortError.AccessDenied]), put.toString)
    val ledger = d.e.bench.stores.runLedger.get(run1, Steps.Verify, "exchange")
    assert(ledger.left.exists(_.isInstanceOf[PortError.AccessDenied]), ledger.toString)
    assertEquals(d.e.dynamo.requests.size, 1)
    // no reply text (and no token) in any error
    Vector(got, put, ledger).foreach(r =>
      assert(!r.left.exists(e => TestKit.leaks(TestKit.shown(e))))
    )
    assertEquals(d.e.s3.objectCount(LoadBench.Bucket), 0)
  }

  test(
    "expiry at EVERY request of a load: it fails closed, and a run with fresh credentials completes"
  ) {
    val (reference, cleanReport) = clean
    val requests = reference.total
    assert(requests > 100, s"$requests requests in a clean load")
    val interrupted = mutable.Map.empty[String, Int]
    var metricRedone = 0L
    var textsRecognised = 0L
    var sameRun = 0
    var newRun = 0
    (1 to requests).foreach { k =>
      val d = Deployment()
      d.expiresAt = (n, _) => n >= k
      val failed = d.dry(run1)
      // FAILS CLOSED: a step failure that is an access error; never a completed load
      assert(failed.isLeft, s"k=$k: $failed")
      val failure = failed.left.toOption.get
      assertEquals(failure.kind, FailureKind.STEP, s"k=$k: $failure")
      assertEquals(failure.code, "ACCESS_DENIED", s"k=$k: $failure")
      assert(!TestKit.leaks(failure.shown))
      d.renew()
      // NOTHING MISLEADING was written. The ledger entries that exist are of steps that really
      // ended, or STARTED / FAILED for the interrupted one. A report object exists ONLY when the
      // expiry fell inside the report step itself, i.e. after EVERY loading step had succeeded
      // (the stored report lists those steps, and says nothing about its own step)
      val entries = cleanReport.steps.flatMap(s =>
        right(d.e.bench.stores.runLedger.get(run1, s.step, s.loadKey))
      )
      if d.keys(run1).exists(_.endsWith(Loader.ReportName)) then
        val loading = cleanReport.steps.filter(_.step != Steps.Report)
        assert(
          loading.forall(s =>
            entries.exists(e =>
              e.step == s.step && e.loadKey == s.loadKey && e.status == RunStepStatus.SUCCEEDED
            )
          ),
          s"k=$k: a report exists although a loading step did not succeed"
        )
      val open =
        entries.filter(e => e.status == RunStepStatus.STARTED || e.status == RunStepStatus.FAILED)
      // at most the interrupted step, plus the run-manifest step when the expiry fell inside it
      // (the run manifest is written from within the first step that executes)
      assert(open.size <= 2, s"k=$k: $open")
      assert(open.size < 2 || open.exists(_.step == Steps.RunManifest), s"k=$k: $open")
      open.foreach(e => interrupted(e.step) = interrupted.getOrElse(e.step, 0) + 1)
      // RESUME with fresh credentials: alternately the SAME run id and a NEW one
      val resumeRun = if k % 2 == 0 then run1 else run2
      if resumeRun == run1 then sameRun += 1 else newRun += 1
      val resumed = d.dry(resumeRun)
      assert(resumed.isRight, s"k=$k resume $resumeRun: $resumed")
      val report = right(resumed)
      assertEquals(report.outcome, LoadReport.Completed, s"k=$k: ${report.failedSteps}")
      // every step is done; the ones that had succeeded were NOT run again
      report.steps.foreach { s =>
        val before = entries.find(e => e.step == s.step && e.loadKey == s.loadKey)
        if before.exists(_.status == RunStepStatus.SUCCEEDED) then
          assert(
            s.disposition != StepDisposition.EXECUTED || s.step == Steps.Verify ||
              s.step == Steps.RunManifest || s.step == Steps.Report,
            s"k=$k: ${s.step} ${s.loadKey} ran again"
          )
      }
      // the stores hold exactly what a clean load leaves: no duplicate, nothing missing
      assertEquals(
        d.e.dynamo.itemCount(Tables.researcherMetrics),
        reference.e.dynamo.itemCount(Tables.researcherMetrics),
        s"k=$k"
      )
      assertEquals(d.vectorCount, reference.vectorCount, s"k=$k")
      assertEquals(d.e.vectors.overwrites, 0, s"k=$k")
      if resumeRun == run1 then
        assertEquals(d.keys(run1), reference.keys(run1), s"k=$k")
        assertEquals(
          d.e.dynamo.itemCount(Tables.artifactRegistry),
          reference.e.dynamo.itemCount(Tables.artifactRegistry),
          s"k=$k"
        )
      // identical re-puts are recognised as done (never a conflict): count where that happened
      report.steps.filter(_.step == Steps.MetricCache).foreach { s =>
        if s.disposition == StepDisposition.EXECUTED then
          assertEquals(
            s.counts("written") + s.counts("skippedUnchanged"),
            s.counts("rows"),
            s"k=$k ${s.loadKey}"
          )
          metricRedone += s.counts("skippedUnchanged")
      }
      report.steps
        .filter(s => s.step == Steps.SemanticText && s.disposition == StepDisposition.EXECUTED)
        .foreach(s => textsRecognised += s.counts("alreadyPresent"))
    }
    // the expiry really fell inside every kind of step, the long ones included
    Vector(
      Steps.Archive,
      Steps.NeptuneCsv,
      Steps.MetricCache,
      Steps.SemanticText,
      Steps.VectorInput,
      Steps.Vectors
    ).foreach(step =>
      assert(interrupted.getOrElse(step, 0) > 0, s"$step never interrupted: $interrupted")
    )
    assert(
      metricRedone > 0,
      "a partly written metric step was redone: its rows counted as unchanged"
    )
    assert(
      textsRecognised > 0,
      "a partly written text step was redone: its objects counted as present"
    )
    assert(sameRun > 50 && newRun > 50)
    println(
      s"EXPIRY-SWEEP requests=$requests sameRunResumes=$sameRun newRunResumes=$newRun " +
        s"interruptedSteps=${interrupted.toVector.sortBy(_._1).mkString(",")} " +
        s"metricRowsRecognisedUnchanged=$metricRedone textObjectsRecognisedPresent=$textsRecognised"
    )
  }

  // ---------------------------------------------------------------- the bulk load

  private def isPut(name: String)(r: HttpRequest): Boolean =
    r.method == "PUT" && r.uri.getPath.endsWith(name)

  test("expiry BEFORE the submission intent: nothing is submitted; the next run submits once") {
    val d = Deployment()
    d.expiresAt = (_, r) => isPut("transition-0001.json")(r)
    val failed = d.liveLoad(run1)
    assert(failed.left.exists(_.code == "ACCESS_DENIED"), failed.toString)
    d.renew()
    assertEquals(d.journal, Vector.empty)
    assertEquals(d.loader.started.size, 0)
    val report = right(d.liveLoad(run2))
    assertEquals(report.outcome, LoadReport.Completed, report.failedSteps.toString)
    assertEquals(d.loader.started.size, 1)
  }

  test(
    "expiry BETWEEN the intent and the answer: the outcome is UNKNOWN and only a human continues"
  ) {
    // (a) the loader itself answers "expired": no job exists, but the refusal cannot be recorded
    val a = Deployment()
    a.expiresAt = (_, r) => r.method == "POST" && r.uri.getPath == "/loader"
    val refused = a.liveLoad(run1)
    assert(refused.isLeft, refused.toString)
    a.renew()
    assertEquals(a.journal, Vector("SUBMIT_INTENT"))
    assertEquals(a.loader.started.size, 0)
    val next = right(a.liveLoad(run2))
    assertEquals(next.outcome, LoadReport.CompletedWithFailedSteps)
    assert(
      next.steps
        .find(_.step == Steps.NeptuneSubmit)
        .exists(_.failures.exists(_.startsWith("BULK_LOAD_OUTCOME_UNKNOWN")))
    )
    assertEquals(a.loader.started.size, 0, "nothing is submitted without a human decision")
    val decided = right(a.liveLoad(run3, BulkLoadResume.ConfirmNoJobStarted))
    assertEquals(decided.outcome, LoadReport.Completed, decided.failedSteps.toString)
    assertEquals(a.loader.started.size, 1)

    // (b) the job WAS started; the credentials expire before its id can be recorded
    val b = Deployment()
    b.expiresAt = (_, r) => isPut("transition-0002.json")(r)
    val lost = b.liveLoad(run1)
    assert(lost.left.exists(_.code == "BULK_LOAD_JOB_NOT_RECORDED"), lost.toString)
    assert(lost.left.exists(_.detail.contains(b.loader.LoadId)), "the failure names the job id")
    b.renew()
    assertEquals(b.journal, Vector("SUBMIT_INTENT"))
    assertEquals(b.loader.started.size, 1)
    val blocked = right(b.liveLoad(run2))
    assert(
      blocked.steps
        .find(_.step == Steps.NeptuneSubmit)
        .exists(_.failures.exists(_.startsWith("BULK_LOAD_OUTCOME_UNKNOWN")))
    )
    assertEquals(b.loader.started.size, 1, "never a second job")
    val adopted = right(b.liveLoad(run3, BulkLoadResume.Adopt(b.loader.LoadId)))
    assertEquals(adopted.outcome, LoadReport.Completed, adopted.failedSteps.toString)
    assertEquals(b.loader.started.size, 1)
    assertEquals(b.journal, Vector("SUBMIT_INTENT", "SUBMITTED", "LOADED"))
  }

  test("expiry WHILE POLLING: the job stays recorded and the next run polls it, never resubmits") {
    val d = Deployment()
    d.expiresAt = (_, r) => r.method == "GET" && r.uri.getPath.startsWith("/loader/")
    val failed = d.liveLoad(run1)
    assert(failed.isLeft, failed.toString)
    d.renew()
    assertEquals(d.journal, Vector("SUBMIT_INTENT", "SUBMITTED"))
    val report = right(d.liveLoad(run2))
    assertEquals(report.outcome, LoadReport.Completed, report.failedSteps.toString)
    assertEquals(d.loader.started.size, 1)
    assertEquals(d.journal, Vector("SUBMIT_INTENT", "SUBMITTED", "LOADED"))
  }

  // ---------------------------------------------------------------- renewal inside one JVM

  test(
    "the adapters ask the credentials provider PER REQUEST: renewed credentials are used at once"
  ) {
    def creds(id: String) =
      right(AwsCredentials.of(id, TestKit.SentinelSecret, Some(TestKit.SentinelToken), None))
    var current = creds("AKIDFIRSTSESSION0001")
    var asked = 0
    val transport =
      RecordingTransport(_ => HttpOutcome.Response(200, Map.empty, Array.emptyByteArray))
    val http = right(
      AwsHttp.of(
        transport,
        () => { asked += 1; Right(current) },
        Clock.fixed(TestKit.T0),
        TestKit.Region,
        "s3",
        Duration.ofSeconds(5)
      )
    )
    val request = HttpRequest.get(java.net.URI("https://example.test/x"))
    right(http.send(request))
    current = creds("AKIDSECONDSESSION002")
    right(http.send(request))
    assertEquals(asked, 2)
    val used = transport.requests.map(_.header("authorization").getOrElse(""))
    assert(used(0).contains("AKIDFIRSTSESSION0001") && used(1).contains("AKIDSECONDSESSION002"))
    // a provider without credentials stops the request before it is sent
    val none = right(
      AwsHttp.of(
        transport,
        () => Left("expired"),
        Clock.fixed(TestKit.T0),
        TestKit.Region,
        "s3",
        Duration.ofSeconds(5)
      )
    )
    assert(none.send(request).isLeft)
    assertEquals(transport.requests.size, 2)
  }

  // ---------------------------------------------------------------- request counts per step

  test("requests per step of a load follow a fixed formula (the basis of the J5 estimate)") {
    // a deployment of its own: nothing but ONE load has touched its emulators
    val d = Deployment()
    val report = right(d.dry(run1))
    def dynamo(op: String) =
      d.e.dynamo.requests.count(_.header("x-amz-target").contains(s"DynamoDB_20120810.$op"))
    val byTable = d.e.dynamo.requests
      .groupBy(r =>
        (
          r.header("x-amz-target").getOrElse("").drop(18),
          TestKit.bodyJson(r)("TableName").str
        )
      )
      .view
      .mapValues(_.size)
      .toVector
      .sortBy(_._1)
    println(s"REQUEST-COUNTS fixture dynamodb by (operation, table): $byTable")
    val s3 = d.e.s3.requests.groupBy(_.method).view.mapValues(_.size).toMap
    val objects = d.e.s3.objectCount(LoadBench.Bucket)
    val steps = report.steps.size
    val metricRows = report.steps.filter(_.step == Steps.MetricCache).map(_.counts("rows")).sum
    val registered = d.e.dynamo.itemCount(Tables.artifactRegistry)
    println(
      s"REQUEST-COUNTS fixture: steps=$steps objects=$objects registered=$registered " +
        s"metricRows=$metricRows s3=${s3.toVector.sorted} PutItem=${dynamo("PutItem")} " +
        s"GetItem=${dynamo("GetItem")} Query=${dynamo("Query")} vectors=${d.e.vectors.requests.size}"
    )
    // S3: one PUT per object, and nothing else but the one run-manifest probe and the two
    // manifest read-backs of the report
    assertEquals(s3.getOrElse("PUT", 0), objects)
    assertEquals(s3.getOrElse("GET", 0), 1 + 2 * 2)
    assertEquals(s3.getOrElse("HEAD", 0), 0)
    // DynamoDB: per ledger step two reads of its entry and two writes (begin, finish), plus one
    // read for the closed-run check; one GSI query per step that may be skipped across runs; one
    // conditional write per metric row and one per registered artifact
    assertEquals(dynamo("PutItem").toLong, 2L * steps + metricRows + registered)
    assertEquals(dynamo("GetItem"), 2 * steps + 1)
    val skippable = report.steps.count(s =>
      s.step != Steps.Verify && s.step != Steps.RunManifest && s.step != Steps.Report
    )
    assertEquals(dynamo("Query"), skippable)
    // every registered artifact is one S3 object; the others are the unregistered text objects
    val texts = report.steps.find(_.step == Steps.SemanticText).map(_.counts("texts")).getOrElse(0L)
    assertEquals(objects.toLong, registered + texts)
  }
