package scholarchain.core.aws

import java.io.InputStream
import java.net.URI
import java.net.http.{HttpClient, HttpResponse, HttpTimeoutException}
import java.net.http.{HttpRequest as JdkRequest}
import java.time.Duration
import java.util.Locale
import java.util.concurrent.{
  Callable,
  ExecutionException,
  ExecutorService,
  Executors,
  FutureTask,
  TimeUnit,
  TimeoutException
}

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

// Shared AWS HTTP support (Phase 7; authorised by the human architect on 2026-11-28, subject to
// independent review). SECURITY RULES of this package:
//   - no value of a credential, session token, authorization header, token file or signed header
//     appears in any `toString`, error text or exception message produced here;
//   - this package writes NO log line at all (core has no logger); callers log outcomes, which are
//     redacted by construction;
//   - failures are values (`HttpOutcome`, `Either[String, _]`), never exceptions carrying request
//     or response content.

/** Header names whose values are never printed ([[HttpRequest.toString]], [[HttpOutcome]]): the
  * listed names, plus every name containing `auth`, `token`, `key`, `secret`, `cookie`, `signature`
  * or `credential` (case-insensitive).
  */
object Redaction:
  val Redacted = "<redacted>"
  val SensitiveHeaders: Set[String] = Set(
    "authorization",
    "proxy-authorization",
    "x-api-key",
    "x-amz-security-token",
    "cookie",
    "set-cookie",
    // a redirect target or content location can carry a presigned (signed-query) URL
    "location",
    "content-location"
  )
  val SensitiveFragments: Vector[String] =
    Vector("auth", "token", "key", "secret", "cookie", "signature", "credential")

  def isSensitive(name: String): Boolean =
    val n = name.toLowerCase(Locale.ROOT)
    SensitiveHeaders(n) || SensitiveFragments.exists(n.contains)

  /** Printed in place of a path segment that is an ARN. */
  val RedactedArn = "<arn>"

  /** Whether a RAW path segment is an ARN, plain (`arn:...`) or percent-encoded (`arn%3A...`,
    * either case). An ARN carries an AWS account id, which is never printed.
    */
  def isArnSegment(rawSegment: String): Boolean =
    val s = rawSegment.toLowerCase(Locale.ROOT)
    s.startsWith("arn:") || s.startsWith("arn%3a")

  /** `scheme://host[:port]/path` only: user info is never printed; a query string can carry
    * presigned credentials, so it is reduced to its length; a fragment is dropped; every raw path
    * segment that is an ARN ([[isArnSegment]]) is printed as [[RedactedArn]].
    */
  def uri(u: URI): String =
    val host = Option(u.getHost).getOrElse("")
    val port = if u.getPort == -1 then "" else s":${u.getPort}"
    val path = Option(u.getRawPath)
      .getOrElse("")
      .split("/", -1)
      .map(seg => if isArnSegment(seg) then RedactedArn else seg)
      .mkString("/")
    val base = s"${u.getScheme}://$host$port$path"
    Option(u.getRawQuery).fold(base)(q => s"$base?<${q.length} chars>")

  /** `name: value`, with the value of a sensitive header replaced by [[Redacted]]. */
  def header(name: String, value: String): String =
    if isSensitive(name) then s"$name: $Redacted" else s"$name: $value"

/** One HTTP request. Header names are kept as given. `toString` is REDACTED: the values of
  * [[Redaction]] headers are never printed, the query string only by its length and the body only
  * by its size.
  *
  * DELIBERATELY NOT A CASE CLASS: it is not a `Product`, so a structural printer (a test
  * framework's diff, a debugger-style pretty printer, a generic logger) that walks product elements
  * cannot bypass `toString` and print the `authorization` header. It has no `unapply` and no
  * structural equality (equality is reference equality; compare the accessors in tests). The
  * accessors `method`, `uri`, `headers`, `body`, and `copy`, `header`, `withHeader` are kept.
  *
  * The `headers` and `body` accessors themselves return the real values (a signed request must
  * carry its `authorization` header): never print them directly; print the request.
  */
final class HttpRequest(
    val method: String,
    val uri: URI,
    val headers: Vector[(String, String)],
    val body: Array[Byte]
):
  /** The first value of a header (name compared case-insensitively). */
  def header(name: String): Option[String] =
    headers.collectFirst { case (k, v) if k.equalsIgnoreCase(name) => v }

  def copy(
      method: String = method,
      uri: URI = uri,
      headers: Vector[(String, String)] = headers,
      body: Array[Byte] = body
  ): HttpRequest = HttpRequest(method, uri, headers, body)

  def withHeader(name: String, value: String): HttpRequest =
    copy(headers = headers.filterNot(_._1.equalsIgnoreCase(name)) :+ (name -> value))

  override def toString: String =
    val hs = headers.map((k, v) => Redaction.header(k, v))
    s"HttpRequest($method ${Redaction.uri(uri)}, headers [${hs.mkString(", ")}], " +
      s"body ${body.length} bytes)"

object HttpRequest:
  def get(uri: URI, headers: Vector[(String, String)] = Vector.empty): HttpRequest =
    HttpRequest("GET", uri, headers, Array.emptyByteArray)

/** The outcome of one HTTP exchange: [[HttpOutcome.Response]], [[HttpOutcome.TimedOut]],
  * [[HttpOutcome.Failed]], [[HttpOutcome.TooLarge]] or [[HttpOutcome.Interrupted]]. `toString` is
  * REDACTED for every case.
  */
sealed trait HttpOutcome

object HttpOutcome:
  /** A received response. Header names are lower-cased; every value is kept. `toString` is
    * REDACTED: sensitive header values (including `location` and `content-location`, which can
    * carry a signed query) are not printed, and the body only by its size (a credential endpoint's
    * body IS a secret).
    *
    * DELIBERATELY NOT A CASE CLASS (not a `Product`), for the same reason as [[HttpRequest]]. It
    * still supports `HttpOutcome.Response(status, headers, body)` construction and the pattern
    * `case HttpOutcome.Response(status, headers, body)`; equality is reference equality.
    */
  final class Response(
      val status: Int,
      val headers: Map[String, Vector[String]],
      val body: Array[Byte]
  ) extends HttpOutcome:
    /** The first value of a response header (lower-case lookup). */
    def header(name: String): Option[String] =
      headers.get(name.toLowerCase(Locale.ROOT)).flatMap(_.headOption)

    override def toString: String =
      val shown =
        headers.toVector.sortBy(_._1).map((k, vs) => Redaction.header(k, vs.mkString(",")))
      s"Response($status, headers [${shown.mkString(", ")}], body ${body.length} bytes)"

  object Response:
    def apply(status: Int, headers: Map[String, Vector[String]], body: Array[Byte]): Response =
      new Response(status, headers, body)

    def unapply(r: Response): Some[(Int, Map[String, Vector[String]], Array[Byte])] =
      Some((r.status, r.headers, r.body))

  // The remaining cases carry only a bounded, non-secret detail (an exception class name or a
  // fixed refusal reason), so they stay ordinary case classes.
  final case class TimedOut(detail: String) extends HttpOutcome
  final case class Failed(detail: String) extends HttpOutcome

  /** The response body exceeded the transport limit (it was never read beyond the limit). */
  final case class TooLarge(limit: Int) extends HttpOutcome

  /** The calling thread was interrupted (the interrupt flag is restored). */
  final case class Interrupted(detail: String) extends HttpOutcome

/** The transport every live adapter uses: [[JdkHttpTransport]] in production, an offline fixture
  * transport in tests (no network). Implementations never throw; every failure is an outcome, and
  * an outcome's `detail` never holds request or response content.
  */
trait HttpTransport:
  def send(req: HttpRequest, timeout: Duration): HttpOutcome

/** The JDK `java.net.http` transport (no dependency).
  *
  *   - `https` only. Plain `http` is allowed ONLY for a host listed in `plainHttpHosts` or accepted
  *     by `plainHttpHost` (for the container-credentials endpoint use
  *     [[JdkHttpTransport.forContainerCredentials]]).
  *   - `allowedHosts`, when set, is an allowlist of host names (case-insensitive); any other host
  *     fails without a connection.
  *   - A request URI with user info is refused.
  *   - Redirects are NEVER followed (`HttpClient.Redirect.NEVER`): a 3xx reply is returned as a
  *     Response and its `Location` is never requested.
  *   - No proxy is used (`HttpClient.Builder.NO_PROXY`): proxy system properties are ignored, so a
  *     request (for example to the link-local credential endpoint, with its authorization token) is
  *     never handed to a proxy.
  *   - HTTP/1.1 is requested explicitly (no `h2c` upgrade attempt over plain http).
  *   - The body is read as a stream and never beyond `maxResponseBytes` + 1 bytes
  *     ([[HttpOutcome.TooLarge]]).
  *   - ONE deadline covers the whole exchange: `timeout` bounds connect, request and response
  *     headers (JDK request timeout), and whatever is left of it bounds reading the body
  *     ([[JdkHttpTransport.readWithin]]); a server that sends headers and then stalls ends as
  *     [[HttpOutcome.TimedOut]] at the deadline. `connectTimeout` additionally bounds the connect.
  *   - Headers the JDK sets itself (`host`, `content-length`, `connection`, `expect`, `upgrade`)
  *     are not forwarded; SigV4 signs `host` with the same value the JDK sends because
  *     [[SigV4.sign]] removes a default port from the URI.
  *   - A failure is reported by the exception's class name only, never its message (a JDK message
  *     can quote the request URI).
  */
final class JdkHttpTransport(
    connectTimeout: Duration,
    maxResponseBytes: Int,
    allowedHosts: Option[Set[String]],
    plainHttpHosts: Set[String] = Set.empty,
    plainHttpHost: String => Boolean = _ => false
) extends HttpTransport:
  require(maxResponseBytes >= 0, "maxResponseBytes must be >= 0")
  require(!connectTimeout.isNegative && !connectTimeout.isZero, "connectTimeout must be positive")

  private val allowed = allowedHosts.map(_.map(_.toLowerCase(Locale.ROOT)))
  private val plain = plainHttpHosts.map(_.toLowerCase(Locale.ROOT))

  private lazy val client: HttpClient =
    HttpClient
      .newBuilder()
      .connectTimeout(connectTimeout)
      .followRedirects(HttpClient.Redirect.NEVER)
      .proxy(HttpClient.Builder.NO_PROXY)
      .version(HttpClient.Version.HTTP_1_1)
      .build()

  private val Restricted = Set("host", "content-length", "connection", "expect", "upgrade")

  /** Why a request may not be sent, or None. Pure (no network); tested directly. */
  def refusal(req: HttpRequest): Option[String] =
    val scheme = Option(req.uri.getScheme).map(_.toLowerCase(Locale.ROOT)).getOrElse("")
    val host = Option(req.uri.getHost).map(_.toLowerCase(Locale.ROOT)).getOrElse("")
    if host.isEmpty then Some("request URI has no host")
    else if req.uri.getRawUserInfo != null then Some("request URI must not carry user info")
    else if scheme != "https" && !(scheme == "http" && (plain(host) || plainHttpHost(host))) then
      Some("only https is allowed for this host")
    else if allowed.exists(a => !a(host)) then Some("host is not in the allowlist")
    else None

  def send(req: HttpRequest, timeout: Duration): HttpOutcome =
    refusal(req) match
      case Some(reason) => HttpOutcome.Failed(reason)
      case None         =>
        val deadline = System.nanoTime() + timeout.toNanos
        try
          val publisher =
            if req.body.isEmpty then JdkRequest.BodyPublishers.noBody()
            else JdkRequest.BodyPublishers.ofByteArray(req.body)
          val b = JdkRequest.newBuilder(req.uri).timeout(timeout).method(req.method, publisher)
          req.headers
            .filterNot((k, _) => Restricted(k.toLowerCase(Locale.ROOT)))
            .foreach((k, v) => b.header(k, v))
          val r = client.send(b.build(), HttpResponse.BodyHandlers.ofInputStream())
          val hs = r
            .headers()
            .map()
            .asScala
            .toMap
            .map((k, vs) => k.toLowerCase(Locale.ROOT) -> vs.asScala.toVector)
          val remaining = Duration.ofNanos(deadline - System.nanoTime())
          JdkHttpTransport.readWithin(r.body(), maxResponseBytes, remaining) match
            case JdkHttpTransport.BodyRead.Complete(bytes) =>
              HttpOutcome.Response(r.statusCode(), hs, bytes)
            case JdkHttpTransport.BodyRead.Exceeded => HttpOutcome.TooLarge(maxResponseBytes)
            case JdkHttpTransport.BodyRead.Expired  =>
              HttpOutcome.TimedOut(s"response body not complete within ${timeout.toMillis} ms")
        catch
          case e: HttpTimeoutException => HttpOutcome.TimedOut(e.getClass.getSimpleName)
          case e: InterruptedException =>
            Thread.currentThread().interrupt()
            HttpOutcome.Interrupted(e.getClass.getSimpleName)
          case NonFatal(e) => HttpOutcome.Failed(e.getClass.getSimpleName)

object JdkHttpTransport:
  /** A transport for the container-credentials endpoint ONLY: plain http exactly to the hosts of
    * [[ContainerCredentialsEndpoint.isPlainHttpHost]], https to any host, replies bounded by
    * [[ContainerCredentialsProvider.MaxReplyBytes]], no redirects, no proxy.
    */
  def forContainerCredentials(connectTimeout: Duration): JdkHttpTransport =
    JdkHttpTransport(
      connectTimeout,
      ContainerCredentialsProvider.MaxReplyBytes,
      allowedHosts = None,
      plainHttpHost = ContainerCredentialsEndpoint.isPlainHttpHost
    )

  /** Reads at most `max` + 1 bytes (each read asks for at most the bytes still allowed) and closes
    * the stream: Right(bytes) when the body has at most `max` bytes, Left(max + 1) as soon as it
    * exceeds them (the rest is never requested).
    */
  def readBounded(in: InputStream, max: Int): Either[Long, Array[Byte]] =
    try
      val buf = java.io.ByteArrayOutputStream()
      val chunk = new Array[Byte](8192)
      val limit = max.toLong + 1
      var total = 0L
      var done = false
      while !done && total < limit do
        val want = math.min(chunk.length.toLong, limit - total).toInt
        val n = in.read(chunk, 0, want)
        if n < 0 then done = true
        else
          buf.write(chunk, 0, n)
          total += n
      if total > max then Left(total) else Right(buf.toByteArray)
    finally in.close()

  /** The result of reading a body under a deadline. */
  enum BodyRead:
    case Complete(bytes: Array[Byte])
    case Exceeded
    case Expired

  private lazy val readers: ExecutorService = Executors.newCachedThreadPool { (r: Runnable) =>
    val t = Thread(r, "scholarchain-http-body")
    t.setDaemon(true)
    t
  }

  /** [[readBounded]] on a daemon worker under the deadline `remaining`. At the deadline the calling
    * thread stops waiting, closes the stream and interrupts the worker (so a blocked read is
    * released), and the result is `Expired`. A read failure is rethrown to the caller. An interrupt
    * of the calling thread closes the stream and is rethrown.
    */
  def readWithin(in: InputStream, max: Int, remaining: Duration): BodyRead =
    val task = FutureTask[Either[Long, Array[Byte]]](new Callable[Either[Long, Array[Byte]]]:
      def call(): Either[Long, Array[Byte]] = readBounded(in, max))
    def abandon(): Unit =
      task.cancel(true)
      try in.close()
      catch case NonFatal(_) => ()
    if remaining.isNegative || remaining.isZero then
      abandon()
      BodyRead.Expired
    else
      readers.execute(task)
      try
        task.get(remaining.toNanos, TimeUnit.NANOSECONDS) match
          case Right(bytes) => BodyRead.Complete(bytes)
          case Left(_)      => BodyRead.Exceeded
      catch
        case _: TimeoutException =>
          abandon()
          BodyRead.Expired
        case e: InterruptedException =>
          abandon()
          throw e
        case e: ExecutionException =>
          throw Option(e.getCause).getOrElse(e)
