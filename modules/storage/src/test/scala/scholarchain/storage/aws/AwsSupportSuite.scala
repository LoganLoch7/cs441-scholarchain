package scholarchain.storage.aws

import java.net.URI
import java.time.Duration

import scholarchain.core.aws.{
  AwsCredentialsProvider,
  Clock,
  HttpOutcome,
  HttpRequest,
  HttpTransport
}
import scholarchain.core.port.PortError
import scholarchain.storage.testkit.{FakeTicker, RecordingSleeper, RecordingTransport, TestKit}

class AwsSupportSuite extends munit.FunSuite:
  private val unavailable: Either[PortError, Int] = Left(PortError.Unavailable("dep", "HTTP 503"))

  private def retryOf(
      policy: RetryPolicy,
      jitter: Jitter = Jitter.none
  ): (Retry, RecordingSleeper) =
    val ticker = FakeTicker()
    val sleeper = RecordingSleeper(ticker)
    (Retry(policy, ticker, sleeper, jitter), sleeper)

  test("retry: the attempt cap ends a failing operation; the backoff doubles from half the base") {
    val (retry, sleeper) = retryOf(RetryPolicy.Default)
    var calls = 0
    val result = retry { calls += 1; unavailable }
    assertEquals(result, unavailable)
    assertEquals(calls, 4)
    assertEquals(sleeper.delays.toVector, Vector(50L, 100L, 200L))
  }

  test("retry: jitter adds at most the other half of the ceiling, and the ceiling is capped") {
    val (retry, sleeper) = retryOf(RetryPolicy(6, 100, 300, 60000), bound => bound - 1)
    retry(unavailable)
    assertEquals(sleeper.delays.toVector, Vector(100L, 200L, 300L, 300L, 300L))
  }

  test("retry: a success ends the loop and returns the value") {
    val (retry, sleeper) = retryOf(RetryPolicy.Default)
    var calls = 0
    val result = retry { calls += 1; if calls < 3 then unavailable else Right(7) }
    assertEquals(result, Right(7))
    assertEquals(calls, 3)
    assertEquals(sleeper.delays.size, 2)
  }

  test("retry: Retry-After is honoured (never an earlier attempt)") {
    val (retry, sleeper) = retryOf(RetryPolicy.Default)
    var calls = 0
    val result = retry {
      calls += 1
      if calls == 1 then Left(PortError.Throttled("dep HTTP 429", Some(3000L))) else Right(1)
    }
    assertEquals(result, Right(1))
    assertEquals(sleeper.delays.toVector, Vector(3000L))
  }

  test("retry: the total time budget stops the loop before a wait that would pass it") {
    val (retry, sleeper) = retryOf(RetryPolicy(10, 1000, 8000, 5000))
    var calls = 0
    retry { calls += 1; unavailable }
    // waits 500 + 1000 + 2000 = 3500 ms; the next wait of 4000 ms would pass 5000 ms
    assertEquals(sleeper.delays.toVector, Vector(500L, 1000L, 2000L))
    assertEquals(calls, 4)
    val (second, secondSleeper) = retryOf(RetryPolicy.Default)
    var throttled = 0
    second { throttled += 1; Left(PortError.Throttled("dep", Some(60000L))) }
    assertEquals(throttled, 1)
    assertEquals(secondSleeper.delays.toVector, Vector.empty)
  }

  test("retry: only retryable errors are retried") {
    val finals = Vector[PortError](
      PortError.Rejected("ValidationException", "dep HTTP 400"),
      PortError.ConditionFailed("x"),
      PortError.AccessDenied("dep"),
      PortError.NotFound("x"),
      PortError.Malformed("x")
    )
    finals.foreach { e =>
      val (retry, sleeper) = retryOf(RetryPolicy.Default)
      var calls = 0
      assertEquals(retry { calls += 1; Left(e) }, Left(e))
      assertEquals(calls, 1, e.errorCode)
      assertEquals(sleeper.delays.size, 0)
    }
    val retried = Vector[PortError](
      PortError.Throttled("x", None),
      PortError.Unavailable("dep", "x"),
      PortError.Timeout("dep")
    )
    retried.foreach { e =>
      val (retry, _) = retryOf(RetryPolicy.Default)
      var calls = 0
      retry { calls += 1; Left(e) }
      assertEquals(calls, 4, e.errorCode)
    }
    // a caller's predicate can make a retryable error final
    val (retry, _) = retryOf(RetryPolicy.Default)
    var calls = 0
    retry.when(_ => false) { calls += 1; unavailable }
    assertEquals(calls, 1)
  }

  test("retry policy bounds are checked") {
    assert(RetryPolicy.check(RetryPolicy(0, 1, 1, 1)).isLeft)
    assert(RetryPolicy.check(RetryPolicy(21, 1, 1, 1)).isLeft)
    assert(RetryPolicy.check(RetryPolicy(2, 10, 5, 1)).isLeft)
    assert(RetryPolicy.check(RetryPolicy.Default).isRight)
  }

  test("error mapping: statuses and provider codes onto the port error family") {
    def of(status: Int, code: Option[String]) =
      ProviderErrors.fromStatus("dep", status, code, Some(2000L))
    assertEquals(of(429, None), PortError.Throttled("dep HTTP 429", Some(2000L)))
    assertEquals(of(400, Some("ThrottlingException")).errorCode, "THROTTLED")
    assertEquals(of(503, Some("SlowDown")).errorCode, "THROTTLED")
    assertEquals(of(500, None), PortError.Unavailable("dep", "HTTP 500"))
    assertEquals(of(503, Some("ServiceUnavailableException")).errorCode, "UNAVAILABLE")
    assertEquals(of(409, Some("ConditionalRequestConflict")).errorCode, "UNAVAILABLE")
    assertEquals(of(408, None), PortError.Timeout("dep"))
    assertEquals(of(403, None), PortError.AccessDenied("dep"))
    assertEquals(of(400, Some("ExpiredTokenException")), PortError.AccessDenied("dep"))
    assertEquals(of(400, Some("ConditionalCheckFailedException")).errorCode, "CONDITION_FAILED")
    assertEquals(of(412, Some("PreconditionFailed")).errorCode, "CONDITION_FAILED")
    assertEquals(of(404, Some("NotFoundException")).errorCode, "NOT_FOUND")
    assertEquals(
      of(400, Some("ValidationException")),
      PortError.Rejected("ValidationException", "dep HTTP 400 ValidationException")
    )
    assertEquals(of(402, Some("ServiceQuotaExceededException")).errorCode, "REJECTED")
    assertEquals(of(409, Some("ConflictException")).errorCode, "REJECTED")
    assertEquals(of(400, None), PortError.Rejected("HTTP_400", "dep HTTP 400"))
    assert(!of(400, Some("ValidationException")).retryable)
    assert(of(500, None).retryable && of(429, None).retryable && of(408, None).retryable)
  }

  test("error mapping: a code that is not a type name, and every message, is dropped") {
    val body =
      s"""{"__type":"com.example#ValidationException","message":"echo ${TestKit.SentinelSecret}"}"""
    val reply = HttpOutcome.Response(
      400,
      Map("x-amzn-requestid" -> Vector(TestKit.SentinelToken)),
      body.getBytes
    )
    val error = ProviderErrors.jsonError("dep", reply)
    assertEquals(
      error,
      PortError.Rejected("ValidationException", "dep HTTP 400 ValidationException")
    )
    assert(!TestKit.leaks(TestKit.shown(error)))
    val odd = ProviderErrors.fromStatus("dep", 400, Some(s"<b>${TestKit.SentinelSecret}</b>"), None)
    assertEquals(odd, PortError.Rejected("HTTP_400", "dep HTTP 400"))
    val xml = s"<Error><Code>NoSuchKey</Code><Message>${TestKit.SentinelSecret}</Message></Error>"
    val s3 = ProviderErrors.xmlError("s3", HttpOutcome.Response(404, Map.empty, xml.getBytes))
    assertEquals(s3, PortError.NotFound("s3 HTTP 404 NoSuchKey"))
  }

  test("error mapping: transport outcomes never carry their detail verbatim") {
    val failed =
      ProviderErrors.fromOutcome("dep", HttpOutcome.Failed(s"boom ${TestKit.SentinelSecret} <x>\n"))
    assertEquals(failed.errorCode, "UNAVAILABLE")
    assert(!TestKit.shown(failed).contains("<x>") && !TestKit.shown(failed).contains("\n"))
    assertEquals(
      ProviderErrors.fromOutcome("dep", HttpOutcome.TimedOut("x")),
      PortError.Timeout("dep")
    )
    assertEquals(ProviderErrors.fromOutcome("dep", HttpOutcome.TooLarge(10)).errorCode, "REJECTED")
    // an interrupt is a non-retryable error (adapter review m7), never "unavailable, try again"
    val interrupted = ProviderErrors.fromOutcome("dep", HttpOutcome.Interrupted("x"))
    assertEquals(
      interrupted,
      PortError.Rejected("INTERRUPTED", "dep call interrupted; not retried")
    )
    assert(!interrupted.retryable)
  }

  test("retry under interrupt: one attempt, no wait, the interrupt flag restored (m7)") {
    val ticker = FakeTicker()
    val sleeper = RecordingSleeper(ticker)
    val retry = Retry(RetryPolicy.Default, ticker, sleeper, Jitter.none)
    val transport = RecordingTransport(_ => HttpOutcome.Interrupted("x"))
    val http = TestKit.http(transport, "s3")
    val req = HttpRequest.get(URI("https://s3.emulator.test/b/k"))
    try
      val result = retry.timed()(cap => http.send(req, cap))
      assertEquals(result.left.map(_.errorCode), Left("REJECTED"))
      assertEquals(transport.requests.size, 1, "an interrupted call is not sent again")
      assertEquals(sleeper.delays.toVector, Vector.empty)
      assert(Thread.currentThread().isInterrupted, "the interrupt flag is restored for the caller")
    finally Thread.interrupted() // clear the flag for the following tests
    // an interrupt that arrives between attempts ends the loop too, even for a retryable error
    var calls = 0
    try
      val result = retry {
        calls += 1
        Thread.currentThread().interrupt()
        unavailable
      }
      assertEquals(result, unavailable)
      assertEquals(calls, 1)
      assertEquals(sleeper.delays.toVector, Vector.empty)
    finally Thread.interrupted()
  }

  test("maxTotalMs is a real cap: each attempt gets the time left as its request timeout (m6)") {
    val ticker = FakeTicker()
    val sleeper = RecordingSleeper(ticker)
    // 4 attempts, waits 500 / 1000 / 2000 ms, 5 s in total; the adapter's own timeout is 5 s
    val retry = Retry(RetryPolicy(4, 1000, 8000, 5000), ticker, sleeper, Jitter.none)
    var timeouts = Vector.empty[Duration]
    val transport = new HttpTransport:
      def send(req: HttpRequest, timeout: Duration): HttpOutcome =
        timeouts = timeouts :+ timeout
        ticker.advanceMs(300) // every attempt works for 300 ms
        HttpOutcome.Response(503, Map.empty, Array.emptyByteArray)
    val http = TestKit.http(transport, "dynamodb")
    val req = HttpRequest.get(URI("https://dynamodb.emulator.test/"))
    val result = retry.timed()(cap =>
      http
        .send(req, cap)
        .flatMap(r => Left(ProviderErrors.jsonError("dep", r)): Either[PortError, Int])
    )
    assert(result.isLeft)
    // elapsed before each attempt: 0, 300+500, 1100+1000, 2400+2000 -> time left 5000, 4200, 2900, 600
    assertEquals(timeouts.map(_.toMillis), Vector(5000L, 4200L, 2900L, 600L))
    assert(timeouts.forall(_.toMillis <= 5000))
    // a one-attempt policy has no budget: the adapter's own timeout applies
    var once = Vector.empty[Duration]
    val single = new HttpTransport:
      def send(req: HttpRequest, timeout: Duration): HttpOutcome =
        once = once :+ timeout
        HttpOutcome.Response(200, Map.empty, Array.emptyByteArray)
    assert(Retry.none.timed()(cap => TestKit.http(single, "s3").send(req, cap)).isRight)
    assertEquals(once.map(_.toMillis), Vector(5000L))
    // a cap above the adapter's timeout never lengthens it
    assert(TestKit.http(single, "s3").send(req, Some(Duration.ofSeconds(60))).isRight)
    assertEquals(once.last.toMillis, 5000L)
  }

  test("Retry-After: whole seconds only, bounded") {
    def reply(v: String) =
      HttpOutcome.Response(429, Map("retry-after" -> Vector(v)), Array.emptyByteArray)
    assertEquals(ProviderErrors.retryAfterMs(reply("2")), Some(2000L))
    assertEquals(ProviderErrors.retryAfterMs(reply(" 0 ")), Some(0L))
    assertEquals(ProviderErrors.retryAfterMs(reply("-1")), None)
    assertEquals(ProviderErrors.retryAfterMs(reply("999999")), None)
    assertEquals(ProviderErrors.retryAfterMs(reply("Wed, 21 Oct 2026 07:28:00 GMT")), None)
    val error = ProviderErrors.jsonError("dep", reply("7"))
    assertEquals(error, PortError.Throttled("dep HTTP 429", Some(7000L)))
  }

  test("AwsHttp signs with the injected credentials; no secret reaches an error or a toString") {
    val transport =
      RecordingTransport(_ => HttpOutcome.Response(500, Map.empty, Array.emptyByteArray))
    val http = TestKit.http(transport, "dynamodb")
    val reply = TestKit.right(http.send(HttpRequest.get(URI("https://dynamodb.emulator.test/"))))
    assertEquals(reply.status, 500)
    val sent = transport.requests.head
    assert(
      sent.header("authorization").exists(_.contains(s"/${TestKit.Region}/dynamodb/aws4_request"))
    )
    assertEquals(sent.header("x-amz-security-token"), Some(TestKit.SentinelToken))
    assert(!TestKit.leaks(sent.toString), "the request's toString is redacted")
    assert(!TestKit.leaks(http.toString))
    assert(!TestKit.leaks(reply.toString))
  }

  test("AwsHttp: a credentials failure and a throwing transport are fixed, secret-free errors") {
    val noCreds: AwsCredentialsProvider = () => Left(s"provider said ${TestKit.SentinelSecret}")
    val transport =
      RecordingTransport(_ => HttpOutcome.Response(200, Map.empty, Array.emptyByteArray))
    val http = TestKit.http(transport, "s3", credentials = noCreds)
    val error = http.send(HttpRequest.get(URI("https://s3.emulator.test/b/k")))
    assertEquals(
      error.left.map(_.toString),
      Left(PortError.Unavailable("s3 credentials", "credentials unavailable").toString)
    )
    assertEquals(transport.requests.size, 0, "nothing is sent without credentials")
    val throwing: HttpTransport =
      (_, _) => throw IllegalStateException(s"leak ${TestKit.SentinelSecret}")
    val failed =
      TestKit.http(throwing, "s3").send(HttpRequest.get(URI("https://s3.emulator.test/b/k")))
    assertEquals(failed.left.map(_.errorCode), Left("UNAVAILABLE"))
    assert(!TestKit.leaks(failed.toString))
  }

  test("AwsHttp.of validates the signing scope once and refuses a non-positive timeout") {
    val transport = RecordingTransport(_ => HttpOutcome.Failed("unused"))
    def of(region: String, service: String, timeout: Duration) =
      AwsHttp.of(transport, TestKit.creds, Clock.fixed(TestKit.T0), region, service, timeout)
    assert(of("us-east-2", "s3", Duration.ofSeconds(1)).isRight)
    assert(of("us-east-2/evil", "s3", Duration.ofSeconds(1)).isLeft)
    assert(of("us-east-2", "S3 ", Duration.ofSeconds(1)).isLeft)
    assert(of("us-east-2", "s3", Duration.ZERO).isLeft)
  }

  test("unsigned mode sends no authorization header and reads no credentials") {
    val transport =
      RecordingTransport(_ => HttpOutcome.Response(200, Map.empty, Array.emptyByteArray))
    val exploding: AwsCredentialsProvider =
      () => throw AssertionError("credentials must not be read")
    val http = TestKit.http(transport, "neptune-db", sign = false, credentials = exploding)
    assert(http.send(HttpRequest.get(URI("https://neptune.emulator.test:8182/openCypher"))).isRight)
    assertEquals(transport.requests.head.header("authorization"), None)
  }

  test("JSON replies are bounded in depth and never quoted in an error") {
    val deep = ("[" * 200) + ("]" * 200)
    assertEquals(
      JsonBodies.parseObject("dep", deep.getBytes).left.map(_.errorCode),
      Left("MALFORMED")
    )
    val notJson = s"<html>${TestKit.SentinelSecret}</html>".getBytes
    val error = JsonBodies.parseObject("dep", notJson)
    assertEquals(error.left.map(_.errorCode), Left("MALFORMED"))
    assert(!TestKit.leaks(error.toString))
    assertEquals(
      JsonBodies.parseObjectOrEmpty("dep", Array.emptyByteArray).map(_.value.size),
      Right(0)
    )
    assertEquals(
      JsonBodies.parseObject("dep", "[1]".getBytes).left.map(_.errorCode),
      Left("MALFORMED")
    )
  }
