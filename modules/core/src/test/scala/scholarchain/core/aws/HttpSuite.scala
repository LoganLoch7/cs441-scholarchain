package scholarchain.core.aws

import java.io.{ByteArrayInputStream, IOException, InputStream}
import java.net.URI
import java.time.Duration
import java.util.concurrent.CountDownLatch

import scholarchain.core.aws.SigV4Suite.bytes

/** The shared HTTP model without any network: redaction, the pure refusal rules of the JDK
  * transport, bounded body reads and the whole-exchange deadline.
  */
class HttpSuite extends munit.FunSuite:
  import HttpSuite.*

  test("HttpRequest.toString redacts sensitive headers, user info, the query and the body"):
    val r = HttpRequest(
      "POST",
      URI("https://user:SENTINEL-PASSWORD@h.invalid:8443/p?X-Amz-Signature=SENTINEL-QUERY"),
      Vector(
        "Authorization" -> "SENTINEL-AUTH",
        "Proxy-Authorization" -> "SENTINEL-PROXY",
        "X-Amz-Security-Token" -> "SENTINEL-TOKEN",
        "x-custom-token" -> "SENTINEL-CUSTOM",
        "x-client-secret" -> "SENTINEL-CLIENT",
        "x-api-key" -> "SENTINEL-APIKEY",
        "X-Amz-Credential" -> "SENTINEL-CREDENTIAL",
        "accept" -> "application/json"
      ),
      bytes("SENTINEL-BODY")
    )
    val s = r.toString
    assert(!s.contains("SENTINEL"), s)
    assert(!s.contains("user:"), s)
    assert(s.contains("https://h.invalid:8443/p?<30 chars>"), s)
    assert(s.contains("accept: application/json") && s.contains("body 13 bytes"), s)
    assert(s.contains("Authorization: <redacted>"), s)
    assert(Redaction.isSensitive("X-Upstream-Auth") && !Redaction.isSensitive("x-amz-date"))
    assert(!Redaction.isSensitive("x-amz-content-sha256") && !Redaction.isSensitive("host"))

  test("Redaction.uri prints ARN path segments as <arn> (no account id) and drops fragments"):
    val plain = URI("https://bedrock.invalid/model/arn:aws:bedrock:us-east-1:123456789012:x/invoke")
    val encoded = URI("https://bedrock.invalid/model/arn%3Aaws%3Abedrock%3A%3A123456789012/invoke")
    for u <- Vector(plain, encoded) do
      val s = Redaction.uri(u)
      assert(!s.contains("123456789012"), s)
      assert(s.contains("/model/<arn>"), s)
    assertEquals(Redaction.uri(URI("https://h.invalid/a#SENTINEL")), "https://h.invalid/a")

  test("HttpOutcome.toString is redacted for every case; header lookup is lower-case"):
    val r: HttpOutcome = HttpOutcome.Response(
      200,
      Map("set-cookie" -> Vector("SENTINEL-COOKIE"), "content-type" -> Vector("text/plain")),
      bytes("""{"SecretAccessKey":"SENTINEL-BODY"}""")
    )
    val s = r.toString
    assert(!s.contains("SENTINEL"), s)
    assert(s.contains("content-type: text/plain") && s.contains("body 35 bytes"), s)
    assertEquals(s"$r", s)
    r match
      case resp: HttpOutcome.Response =>
        assertEquals(resp.header("Content-Type"), Some("text/plain"))
      case other => fail(other.toString)
    assertEquals(HttpOutcome.TooLarge(7).toString, "TooLarge(7)")
    assertEquals(
      HttpOutcome.TimedOut("HttpTimeoutException").toString,
      "TimedOut(HttpTimeoutException)"
    )

  test("requests and responses are not Products: a structural printer cannot bypass toString"):
    val req = HttpRequest(
      "GET",
      URI("https://h.invalid/p"),
      Vector("Authorization" -> "SENTINEL-AUTH"),
      bytes("SENTINEL-BODY")
    )
    val resp = HttpOutcome.Response(
      200,
      Map("x-amz-security-token" -> Vector("SENTINEL-T")),
      bytes("SENTINEL-B")
    )
    for value <- Vector[Any](req, resp) do
      assert(!value.isInstanceOf[Product], s"${value.getClass.getSimpleName} is a Product")
      // what a structural printer would do with a Product: walk its elements
      val walked = value match
        case p: Product => p.productIterator.mkString(" ")
        case other      => other.toString
      assert(!walked.contains("SENTINEL"), walked)
    // munit's own printer (used in assertion diffs) and containers print the redacted form
    val printedForms = Vector(
      munitPrint(req),
      munitPrint(resp),
      munitPrint(Vector(req)),
      munitPrint(Some(resp)),
      s"${Vector(req)}",
      s"${Some(resp)}",
      s"${Right(resp)}"
    )
    for printed <- printedForms do assert(!printed.contains("SENTINEL"), printed)
    // the accessors and helpers adapters use are unchanged
    assertEquals(
      (req.method, req.uri.getHost, req.headers.size, req.body.length),
      ("GET", "h.invalid", 1, 13)
    )
    val copied = req.copy(headers = Vector.empty).withHeader("accept", "x/y")
    assertEquals(copied.headers, Vector("accept" -> "x/y"))
    assertEquals(copied.method, "GET")
    (resp: HttpOutcome) match
      case HttpOutcome.Response(status, headers, body) =>
        assertEquals((status, headers.keySet, body.length), (200, Set("x-amz-security-token"), 10))
      case other => fail(other.toString)

  test("a response Location / Content-Location (possibly a signed URL) is not printed"):
    val signed =
      "https://b.s3.invalid/k?X-Amz-Signature=SENTINEL-SIG&X-Amz-Credential=SENTINEL-CRED"
    val r = HttpOutcome.Response(
      307,
      Map(
        "location" -> Vector(signed),
        "content-location" -> Vector(signed),
        "etag" -> Vector("e")
      ),
      Array.emptyByteArray
    )
    assert(!r.toString.contains("SENTINEL") && !r.toString.contains("b.s3.invalid"), r.toString)
    assert(
      r.toString.contains("location: <redacted>") && r.toString.contains("etag: e"),
      r.toString
    )
    assertEquals(r.header("Location"), Some(signed), "the value itself is still available")
    assert(Redaction.isSensitive("Location") && Redaction.isSensitive("content-location"))

  private def transport(allowed: Option[Set[String]], plain: Set[String] = Set.empty) =
    JdkHttpTransport(Duration.ofSeconds(1), 1024, allowed, plain)

  test("JdkHttpTransport refuses non-https, unlisted hosts and user info without connecting"):
    val t = transport(Some(Set("Allowed.Invalid")))
    assertEquals(t.refusal(HttpRequest.get(URI("https://allowed.invalid/x"))), None)
    assert(t.refusal(HttpRequest.get(URI("http://allowed.invalid/x"))).exists(_.contains("https")))
    assert(
      t.refusal(HttpRequest.get(URI("https://other.invalid/"))).exists(_.contains("allowlist"))
    )
    assert(t.refusal(HttpRequest.get(URI("https://u:p@allowed.invalid/"))).nonEmpty)
    assert(t.refusal(HttpRequest.get(URI("file:///etc/hostname"))).nonEmpty)
    assert(t.refusal(HttpRequest.get(URI("ftp://allowed.invalid/x"))).nonEmpty)
    // a refused request is an outcome and makes no connection (the .invalid TLD never resolves)
    t.send(HttpRequest.get(URI("http://allowed.invalid/x")), Duration.ofSeconds(1)) match
      case HttpOutcome.Failed(d) => assert(d.contains("https"), d)
      case other                 => fail(other.toString)

  test("a refusal reason never repeats the URI (it can carry a query or user info)"):
    val t = transport(Some(Set("allowed.invalid")))
    val req = HttpRequest.get(URI("http://u:SENTINEL-PW@other.invalid/p?sig=SENTINEL-Q"))
    assert(!t.refusal(req).mkString.contains("SENTINEL"), t.refusal(req).toString)

  test("plain http only to explicitly listed hosts; the container transport lists exactly those"):
    val none = transport(None)
    assert(none.refusal(HttpRequest.get(URI("http://169.254.170.2/v2/credentials/x"))).nonEmpty)
    val listed = transport(None, Set("169.254.170.2"))
    assertEquals(listed.refusal(HttpRequest.get(URI("http://169.254.170.2/v2/x"))), None)
    assert(listed.refusal(HttpRequest.get(URI("http://example.invalid/"))).nonEmpty)
    val container = JdkHttpTransport.forContainerCredentials(Duration.ofSeconds(1))
    for ok <- Vector("169.254.170.2", "169.254.170.23", "[fd00:ec2::23]", "127.0.0.1", "[::1]") do
      assertEquals(container.refusal(HttpRequest.get(URI(s"http://$ok/creds"))), None, ok)
    for bad <- Vector("localhost", "169.254.169.254", "10.0.0.1", "example.invalid", "[::2]") do
      assert(container.refusal(HttpRequest.get(URI(s"http://$bad/creds"))).nonEmpty, bad)
    assertEquals(container.refusal(HttpRequest.get(URI("https://example.invalid/creds"))), None)

  test("invalid construction is refused: negative body bound, non-positive connect timeout"):
    intercept[IllegalArgumentException](JdkHttpTransport(Duration.ofSeconds(1), -1, None))
    intercept[IllegalArgumentException](JdkHttpTransport(Duration.ZERO, 1, None))

  test("readBounded never reads beyond max + 1 bytes and closes the stream"):
    val in = CountingStream(Array.fill(100000)(7.toByte))
    assertEquals(JdkHttpTransport.readBounded(in, 10).left.map(_ > 10), Left(true))
    assert(in.count <= 11, s"read ${in.count} bytes")
    assert(in.closed)
    val exact = CountingStream(Array.fill(10)(1.toByte))
    assertEquals(JdkHttpTransport.readBounded(exact, 10).map(_.length), Right(10))
    assertEquals(
      JdkHttpTransport.readBounded(ByteArrayInputStream(Array.emptyByteArray), 0).map(_.length),
      Right(0)
    )

  test("a body that stalls after the headers ends as Expired at the deadline"):
    val stall = StallingStream()
    val started = System.nanoTime()
    val result = JdkHttpTransport.readWithin(stall, 1024, Duration.ofMillis(200))
    val elapsedMs = (System.nanoTime() - started) / 1000000
    assertEquals(result, JdkHttpTransport.BodyRead.Expired)
    assert(elapsedMs < 5000, s"returned after $elapsedMs ms")
    assert(stall.closed, "the stream is closed at the deadline")
    assert(waitFor(stall.interrupted), "the blocked worker read is released by an interrupt")

  test("a body that completes in time is returned; an oversized one is Exceeded"):
    val ok =
      JdkHttpTransport.readWithin(ByteArrayInputStream(bytes("abc")), 10, Duration.ofSeconds(5))
    ok match
      case JdkHttpTransport.BodyRead.Complete(b) => assertEquals(b.toVector, bytes("abc").toVector)
      case other                                 => fail(other.toString)
    val big =
      JdkHttpTransport.readWithin(ByteArrayInputStream(bytes("abcdef")), 3, Duration.ofSeconds(5))
    assertEquals(big, JdkHttpTransport.BodyRead.Exceeded)

  test("no time left: Expired without reading, and the stream is closed"):
    val stall = StallingStream()
    assertEquals(
      JdkHttpTransport.readWithin(stall, 10, Duration.ZERO),
      JdkHttpTransport.BodyRead.Expired
    )
    assert(stall.closed)

  test("a read failure is rethrown to the transport (which maps it to Failed by class name)"):
    val failing = new InputStream:
      def read(): Int = throw IOException("SENTINEL fixture failure")
    intercept[IOException](JdkHttpTransport.readWithin(failing, 10, Duration.ofSeconds(5)))

object HttpSuite:
  /** Counts the bytes handed out and records close. */
  final class CountingStream(data: Array[Byte]) extends InputStream:
    private val in = ByteArrayInputStream(data)
    @volatile var count = 0L
    @volatile var closed = false
    def read(): Int =
      val b = in.read()
      if b >= 0 then count += 1
      b
    override def read(buf: Array[Byte], off: Int, len: Int): Int =
      val n = in.read(buf, off, len)
      if n > 0 then count += n
      n
    override def close(): Unit = closed = true

  /** A stream whose read blocks until interrupted; records close and interrupt. */
  final class StallingStream extends InputStream:
    private val released = CountDownLatch(1)
    @volatile var closed = false
    @volatile var interrupted = false

    def read(): Int =
      try
        released.await()
        -1
      catch
        case _: InterruptedException =>
          interrupted = true
          throw IOException("interrupted")

    override def close(): Unit = closed = true

  def waitFor(cond: => Boolean): Boolean =
    val until = System.nanoTime() + 5_000_000_000L
    while !cond && System.nanoTime() < until do Thread.sleep(10)
    cond
