package scholarchain.storage.neptune

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.aws.{AwsCredentials, AwsCredentialsProvider, HttpOutcome}
import scholarchain.core.port.PortError
import scholarchain.storage.testkit.{NeptuneLoaderEmulator, TestKit}
import scholarchain.storage.testkit.TestKit.right

/** Wire shapes of the bulk-loader client against the in-process emulator. No AWS call is made
  * anywhere; the client is never used against a cluster in Phase 7.
  */
class NeptuneBulkLoadClientSuite extends munit.FunSuite:
  private val settings = BulkLoadSettings(
    Some("s3://sample-load/graph/"),
    Some("arn:aws:iam::000000000000:role/sample-neptune-loader"),
    Some(TestKit.Region)
  )
  private val request = LoaderRequest.json(settings, "runs/run-x/neptune/csv/")

  private def client(e: NeptuneLoaderEmulator, sign: Boolean = true): NeptuneBulkLoadClient =
    NeptuneBulkLoadClient(
      TestKit.http(e, NeptuneBulkLoadClient.SigningService, sign = sign),
      e.endpoint,
      TestKit.quickRetry
    )

  test("start: POST /loader with the JSON body, signed for neptune-db, answered with a load ID") {
    val e = NeptuneLoaderEmulator()
    assertEquals(client(e).start(request), Right(e.LoadId))
    val req = e.requests.head
    assertEquals(req.method, "POST")
    assertEquals(req.uri.toString, "https://neptune.emulator.test:8182/loader")
    assertEquals(req.header("content-type"), Some("application/json"))
    assert(TestKit.signedFor(req, "neptune-db"))
    assertEquals(new String(req.body, UTF_8), ujson.write(request))
    val body = TestKit.bodyJson(req)
    assertEquals(body("format").str, "csv")
    assertEquals(body("failOnError").str, "TRUE")
    assertEquals(body("updateSingleCardinalityProperties").str, "FALSE")
    assertEquals(body("source").str, "s3://sample-load/graph/runs/run-x/neptune/csv/")
    assertEquals(e.started.size, 1)
  }

  test(
    "start is sent once: a failure is returned, never retried (a repeat could start a second job)"
  ) {
    val e = NeptuneLoaderEmulator()
    e.faults.enqueue(TestKit.json(503, ujson.Obj("code" -> "ServiceUnavailableException")))
    val r = client(e).start(request)
    assert(r.left.exists(_.retryable), r.toString)
    assertEquals(e.requests.size, 1)
    assertEquals(e.started.size, 0)
    val timedOut = NeptuneLoaderEmulator()
    timedOut.faults.enqueue(HttpOutcome.TimedOut("injected"))
    assert(client(timedOut).start(request).isLeft)
    assertEquals(timedOut.requests.size, 1)
  }

  test("start refuses a request with a placeholder or a missing key before sending anything") {
    val e = NeptuneLoaderEmulator()
    val placeholder = LoaderRequest.json(BulkLoadSettings.Placeholders, "runs/run-x/neptune/csv/")
    assert(client(e).start(placeholder).left.exists(_.errorCode == "REJECTED"))
    val partial = ujson.Obj.from(request.value.filter(_._1 != "iamRoleArn"))
    assert(client(e).start(partial).isLeft)
    assertEquals(e.requests.size, 0)
  }

  test("the write client has its own credentials: an unsigned or denied request is AccessDenied") {
    val e = NeptuneLoaderEmulator()
    assertEquals(
      client(e, sign = false).start(request),
      Left(PortError.AccessDenied("neptune-loader"))
    )
    val other = AwsCredentialsProvider.static(
      right(
        AwsCredentials.of("AKIDWRITERTESTONLY00", "writer-secret-never-printed-0003", None, None)
      )
    )
    val writer = NeptuneBulkLoadClient(
      TestKit.http(e, "neptune-db", credentials = other),
      e.endpoint,
      TestKit.quickRetry
    )
    assertEquals(writer.start(request), Right(e.LoadId))
    assert(e.requests.last.header("authorization").exists(_.contains("AKIDWRITERTESTONLY00")))
    assert(!e.requests.last.header("authorization").exists(_.contains(TestKit.SentinelAccessKey)))
  }

  private def status(word: String, errors: ujson.Value = ujson.Arr()): ujson.Value =
    ujson.Obj(
      "status" -> "200 OK",
      "payload" -> ujson.Obj(
        "overallStatus" -> ujson.Obj(
          "status" -> word,
          "totalRecords" -> 120,
          "totalDuplicates" -> 3,
          "parsingErrors" -> 0,
          "insertErrors" -> 1,
          "fullUri" -> "s3://sample-load/graph/runs/run-x/neptune/csv/"
        ),
        "errors" -> ujson.Obj("errorLogs" -> errors)
      )
    )

  test("status: GET /loader/<id>, signed, mapped to a state with counters") {
    val e = NeptuneLoaderEmulator()
    e.statusReply = status("LOAD_COMPLETED")
    val s = right(client(e).status(e.LoadId))
    val req = e.requests.head
    assertEquals(req.method, "GET")
    assertEquals(req.uri.getPath, s"/loader/${e.LoadId}")
    assert(TestKit.signedFor(req, "neptune-db"))
    assertEquals(s.state, BulkLoadState.COMPLETED)
    assertEquals(s.status, "LOAD_COMPLETED")
    assertEquals(s.totalRecords, Some(120L))
    assertEquals(s.totalDuplicates, Some(3L))
    assertEquals(s.insertErrors, Some(1L))
    assertEquals(s.errors, Vector.empty)
    assert(s.state.terminal)
  }

  test("status words map to states; an unknown word is never a success") {
    import BulkLoadState.*
    assertEquals(NeptuneBulkLoadClient.stateOf("LOAD_COMPLETED"), COMPLETED)
    assertEquals(NeptuneBulkLoadClient.stateOf("LOAD_FAILED"), FAILED)
    assertEquals(NeptuneBulkLoadClient.stateOf("LOAD_IN_PROGRESS"), IN_PROGRESS)
    assertEquals(NeptuneBulkLoadClient.stateOf("LOAD_IN_QUEUE"), QUEUED)
    assertEquals(NeptuneBulkLoadClient.stateOf("LOAD_NOT_STARTED"), QUEUED)
    assertEquals(NeptuneBulkLoadClient.stateOf("LOAD_CANCELLED_BY_USER"), CANCELLED)
    assertEquals(NeptuneBulkLoadClient.stateOf("LOAD_S3_ACCESS_DENIED_ERROR"), FAILED)
    assertEquals(NeptuneBulkLoadClient.stateOf("SOMETHING_NEW"), UNKNOWN)
    assert(!IN_PROGRESS.terminal && !QUEUED.terminal && !UNKNOWN.terminal && FAILED.terminal)
  }

  test("a failed load reports error codes, file names and record numbers, never the message") {
    val e = NeptuneLoaderEmulator()
    e.statusReply = status(
      "LOAD_FAILED",
      ujson.Arr(
        ujson.Obj(
          "errorCode" -> "FROM_OR_TO_VERTEX_ARE_MISSING",
          "errorMessage" -> s"vertex missing ${TestKit.SentinelToken}",
          "fileName" -> "s3://sample-load/graph/runs/run-x/neptune/csv/edge-AUTHORED-00001.csv",
          "recordNum" -> 17
        ),
        ujson.Obj(
          "errorCode" -> "PARSING_ERROR",
          "fileName" -> "bad name with spaces",
          "recordNum" -> 2
        ),
        ujson.Obj("errorCode" -> "not a code", "recordNum" -> 3)
      )
    )
    val s = right(client(e).status(e.LoadId))
    assertEquals(s.state, BulkLoadState.FAILED)
    assertEquals(
      s.errors,
      Vector(
        BulkLoadError("FROM_OR_TO_VERTEX_ARE_MISSING", Some("edge-AUTHORED-00001.csv"), Some(17L)),
        BulkLoadError("PARSING_ERROR", None, Some(2L))
      )
    )
    assert(NeptuneBulkLoadClient.KnownErrorCodes(s.errors.head.errorCode))
    assert(!TestKit.leaks(s.toString))
  }

  test("status is a read: it is retried on 503, and a malformed reply or load ID is refused") {
    val e = NeptuneLoaderEmulator()
    e.statusReply = status("LOAD_IN_PROGRESS")
    e.faults.enqueue(TestKit.json(503, ujson.Obj("code" -> "ServiceUnavailableException")))
    assertEquals(right(client(e).status(e.LoadId)).state, BulkLoadState.IN_PROGRESS)
    assertEquals(e.requests.size, 2)
    e.statusReply =
      ujson.Obj("payload" -> ujson.Obj("overallStatus" -> ujson.Obj("status" -> "lower case")))
    assert(client(e).status(e.LoadId).left.exists(_.errorCode == "MALFORMED"))
    val before = e.requests.size
    assert(client(e).status("../openCypher").left.exists(_.errorCode == "REJECTED"))
    assertEquals(e.requests.size, before, "an invalid load ID never reaches the wire")
    val unknown = client(e).status("00000000-0000-4000-8000-000000000000")
    assert(unknown.left.exists(_.errorCode == "NOT_FOUND"), unknown.toString)
    assert(unknown.left.forall(x => !TestKit.leaks(TestKit.shown(x))))
  }
