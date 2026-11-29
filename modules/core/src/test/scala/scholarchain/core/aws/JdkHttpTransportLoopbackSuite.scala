package scholarchain.core.aws

import java.net.{InetAddress, InetSocketAddress, URI}
import java.time.{Duration, Instant}
import java.util.concurrent.{ConcurrentHashMap, Executors}
import java.util.concurrent.atomic.AtomicInteger

import scala.util.control.NonFatal

import com.sun.net.httpserver.{HttpExchange, HttpServer}

import scholarchain.core.aws.SigV4Suite.bytes

/** The REAL JDK transport against an in-process HTTP server bound to the loopback address on an
  * ephemeral port (JDK `com.sun.net.httpserver`; nothing leaves the machine, no AWS endpoint, no
  * real credential). It proves the properties that cannot be shown with a fake transport: a
  * redirect is not followed, an oversized body is cut off, and one deadline covers the exchange. If
  * the loopback socket cannot be bound (a sandbox), every test is reported as SKIPPED.
  */
class JdkHttpTransportLoopbackSuite extends munit.FunSuite:
  private var server: Option[HttpServer] = None
  private val hits = ConcurrentHashMap[String, AtomicInteger]()
  private val seenAuthorization = ConcurrentHashMap[String, String]()
  private val pool = Executors.newCachedThreadPool { (r: Runnable) =>
    val t = Thread(r, "loopback-fixture")
    t.setDaemon(true)
    t
  }

  private val CredsBody =
    """{"AccessKeyId":"LOOPBACKKEYID","SecretAccessKey":"LOOPBACK-SECRET","Token":"LOOPBACK-TOKEN",""" +
      """"Expiration":"2026-11-28T13:00:00Z"}"""

  private def handle(path: String)(f: HttpExchange => Unit): Unit =
    server.foreach(
      _.createContext(
        path,
        (ex: HttpExchange) =>
          hits.computeIfAbsent(path, _ => AtomicInteger()).incrementAndGet()
          Option(ex.getRequestHeaders.getFirst("Authorization"))
            .foreach(seenAuthorization.put(path, _))
          try f(ex)
          catch case NonFatal(_) => ()
          finally ex.close()
      )
    )

  private def reply(ex: HttpExchange, status: Int, body: Array[Byte]): Unit =
    ex.sendResponseHeaders(status, if body.isEmpty then -1 else body.length.toLong)
    if body.nonEmpty then ex.getResponseBody.write(body)

  override def beforeAll(): Unit =
    try
      val s = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)
      s.setExecutor(pool)
      server = Some(s)
      handle("/creds")(reply(_, 200, bytes(CredsBody)))
      handle("/redirect") { ex =>
        ex.getResponseHeaders.add("Location", "/creds")
        reply(ex, 302, Array.emptyByteArray)
      }
      handle("/big")(reply(_, 200, Array.fill(100000)('x'.toByte)))
      handle("/slow") { ex =>
        Thread.sleep(3000)
        reply(ex, 200, bytes("late"))
      }
      handle("/stall") { ex =>
        ex.sendResponseHeaders(200, 0) // chunked: headers now, body never completes in time
        ex.getResponseBody.write(bytes("part"))
        ex.getResponseBody.flush()
        Thread.sleep(3000)
      }
      s.start()
    catch case NonFatal(_) => server = None

  override def afterAll(): Unit =
    server.foreach(_.stop(0))
    pool.shutdownNow()

  private val NotBound =
    "the loopback socket could not be bound: this test is SKIPPED (reported as skipped, not passed)"

  /** Every test starts here: without the fixture server the test is an explicit, reported SKIP
    * (munit assumption), never a silent pass.
    */
  private def base: String =
    assume(server.nonEmpty, NotBound)
    s"http://127.0.0.1:${server.get.getAddress.getPort}"

  test("the loopback fixture server is bound (if not, this suite is SKIPPED, not passed)"):
    if server.isEmpty then System.err.println(s"[JdkHttpTransportLoopbackSuite] $NotBound")
    assume(server.nonEmpty, NotBound)
    assert(server.get.getAddress.getAddress.isLoopbackAddress, "the fixture is not on loopback")

  private def count(path: String): Int = Option(hits.get(path)).fold(0)(_.get)

  private def transport(maxBytes: Int = 4096): JdkHttpTransport =
    JdkHttpTransport(Duration.ofSeconds(2), maxBytes, None, plainHttpHosts = Set("127.0.0.1"))

  test("a redirect is NOT followed: the 302 is returned and its Location is never requested"):
    val url = base
    val before = count("/creds")
    transport().send(HttpRequest.get(URI(s"$url/redirect")), Duration.ofSeconds(5)) match
      case r: HttpOutcome.Response =>
        assertEquals(r.status, 302)
        assertEquals(r.header("location"), Some("/creds"))
        assert(r.toString.contains("location: <redacted>"), r.toString)
      case other => fail(other.toString)
    assertEquals(count("/creds"), before, "the redirect target was requested")

  test("a body larger than the bound ends as TooLarge"):
    val url = base
    assertEquals(
      transport(1024).send(HttpRequest.get(URI(s"$url/big")), Duration.ofSeconds(5)),
      HttpOutcome.TooLarge(1024)
    )

  test("a server that answers too late ends as TimedOut (headers deadline)"):
    // The fixture answers after 3 s; the request allows 300 ms. The OUTCOME is the assertion (a
    // Response would mean the deadline was ignored); no wall-clock duration is asserted.
    val url = base
    val out = transport().send(HttpRequest.get(URI(s"$url/slow")), Duration.ofMillis(300))
    assert(out.isInstanceOf[HttpOutcome.TimedOut], out.toString)

  test("a server that sends headers and then stalls ends as TimedOut (body deadline)"):
    // The fixture sends headers at once and keeps the body open for 3 s; the request allows
    // 1500 ms (generous, so a slow machine still receives the headers in time). The OUTCOME is the
    // assertion; no wall-clock duration is asserted.
    val url = base
    val out = transport().send(HttpRequest.get(URI(s"$url/stall")), Duration.ofMillis(1500))
    assert(out.isInstanceOf[HttpOutcome.TimedOut], out.toString)

  test("plain http to loopback is refused by a transport that does not list the host"):
    val url = base
    val strict = JdkHttpTransport(Duration.ofSeconds(2), 4096, None)
    val before = count("/creds")
    assert(
      strict
        .send(HttpRequest.get(URI(s"$url/creds")), Duration.ofSeconds(2))
        .isInstanceOf[HttpOutcome.Failed]
    )
    assertEquals(count("/creds"), before)

  test("container provider end to end over loopback: token sent, credentials parsed, no redirect"):
    val url = base
    val clock = Clock.fixed(Instant.parse("2026-11-28T12:00:00Z"))
    def provider(path: String) = ContainerCredentialsProvider(
      JdkHttpTransport.forContainerCredentials(Duration.ofSeconds(2)),
      Map(
        ContainerCredentialsProvider.FullUriVar -> s"$url$path",
        ContainerCredentialsProvider.TokenVar -> "LOOPBACK-AUTH-TOKEN"
      ).get,
      clock,
      Duration.ofSeconds(5)
    )
    val ok = provider("/creds").credentials()
    assertEquals(ok.map(_.accessKeyId), Right("LOOPBACKKEYID"))
    assertEquals(ok.map(_.sessionToken), Right(Some("LOOPBACK-TOKEN")))
    assertEquals(seenAuthorization.get("/creds"), "LOOPBACK-AUTH-TOKEN")
    val before = count("/creds")
    val redirected = provider("/redirect").credentials()
    assertEquals(redirected.left.toOption, Some("container: endpoint returned HTTP 302"))
    assertEquals(count("/creds"), before, "the provider followed a redirect")
    assertEquals(seenAuthorization.get("/redirect"), "LOOPBACK-AUTH-TOKEN")
