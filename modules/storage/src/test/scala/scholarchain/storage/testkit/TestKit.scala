package scholarchain.storage.testkit

import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.time.{Duration, Instant}

import scala.collection.mutable

import scholarchain.core.aws.{
  AwsCredentials,
  AwsCredentialsProvider,
  Clock,
  HttpOutcome,
  HttpRequest,
  HttpTransport
}
import scholarchain.core.port.PortError
import scholarchain.storage.StorageRuntime
import scholarchain.storage.aws.{AwsHttp, Jitter, Retry, RetryPolicy, Sleeper, Ticker}

/** A clock tests can step (thread-safe). */
final class SteppingClock(start: Instant) extends Clock:
  private var at = start
  def now(): Instant = synchronized(at)
  def advanceSeconds(s: Long): Unit = synchronized { at = at.plusSeconds(s) }

/** A ticker that only moves when told to (deterministic latencies and retry budgets). */
final class FakeTicker extends Ticker:
  private var t = 0L
  def nanos(): Long = synchronized(t)
  def advanceMs(ms: Long): Unit = synchronized { t += ms * 1000000L }

/** A sleeper that never sleeps: it records each delay and advances the fake ticker by it. */
final class RecordingSleeper(ticker: FakeTicker) extends Sleeper:
  val delays: mutable.Buffer[Long] = mutable.ArrayBuffer.empty
  def sleepMs(ms: Long): Unit =
    delays += ms
    ticker.advanceMs(ms)

/** Records every request and answers with `handler`. */
final class RecordingTransport(handler: HttpRequest => HttpOutcome) extends HttpTransport:
  val requests: mutable.Buffer[HttpRequest] = mutable.ArrayBuffer.empty
  def send(req: HttpRequest, timeout: Duration): HttpOutcome = synchronized {
    requests += req
    handler(req)
  }

/** Shared behaviour of the in-process emulators: no socket, a request log, queued faults (served
  * before the request is looked at) and a check that a request is SigV4-signed for the expected
  * service.
  */
trait Emulator extends HttpTransport:
  def service: String
  val requests: mutable.Buffer[HttpRequest] = mutable.ArrayBuffer.empty

  /** Outcomes served, in order, INSTEAD of handling the next requests. */
  val faults: mutable.Queue[HttpOutcome] = mutable.Queue.empty

  /** Whether requests must be signed (Neptune without IAM authentication is not). */
  def requireSigned: Boolean = true

  protected def handle(req: HttpRequest): HttpOutcome
  protected def unsigned: HttpOutcome

  /** Asked for EVERY request before it is looked at (after it was recorded): Some(reply) answers
    * the request instead of handling it. Tests use it for conditions that hold from some moment on,
    * for example credentials that have expired.
    */
  var gate: HttpRequest => Option[HttpOutcome] = _ => None

  final def send(req: HttpRequest, timeout: Duration): HttpOutcome = synchronized {
    requests += req
    val gated = gate(req)
    if gated.nonEmpty then gated.get
    else if faults.nonEmpty then faults.dequeue()
    else if requireSigned && !TestKit.signedFor(req, service) then unsigned
    else handle(req)
  }

object TestKit:
  val T0: Instant = Instant.parse("2026-11-28T12:00:00Z")
  val Region = "us-east-2"

  /** Sentinel values: no error, exception or `toString` may ever contain them. They are invented
    * for tests and are not credentials of anything.
    */
  val SentinelAccessKey = "AKIDSENTINELTESTONLY"
  val SentinelSecret = "SENTINEL-SECRET-never-printed-0001"
  val SentinelToken = "SENTINEL-TOKEN-never-printed-0002"
  val Sentinels: Vector[String] = Vector(SentinelSecret, SentinelToken)

  val creds: AwsCredentialsProvider = AwsCredentialsProvider.static(
    AwsCredentials
      .of(SentinelAccessKey, SentinelSecret, Some(SentinelToken), None)
      .fold(e => throw AssertionError(e), identity)
  )

  def signedFor(req: HttpRequest, service: String): Boolean =
    req.header("authorization").exists { a =>
      a.startsWith("AWS4-HMAC-SHA256 ") && a.contains(s"/$Region/$service/aws4_request")
    }

  def http(
      transport: HttpTransport,
      service: String,
      s3Mode: Boolean = false,
      sign: Boolean = true,
      credentials: AwsCredentialsProvider = creds
  ): AwsHttp =
    AwsHttp
      .of(
        transport,
        credentials,
        Clock.fixed(T0),
        Region,
        service,
        Duration.ofSeconds(5),
        s3Mode,
        sign
      )
      .fold(e => throw AssertionError(e), identity)

  /** A retry that never sleeps: four attempts, no jitter, delays recorded. */
  def retry(ticker: FakeTicker = FakeTicker()): (Retry, RecordingSleeper) =
    val sleeper = RecordingSleeper(ticker)
    (Retry(RetryPolicy.Default, ticker, sleeper, Jitter.none), sleeper)

  def quickRetry: Retry = retry()._1

  def runtime(transport: HttpTransport, clock: Clock = Clock.fixed(T0)): StorageRuntime =
    val ticker = FakeTicker()
    StorageRuntime(
      transport,
      clock,
      ticker,
      RecordingSleeper(ticker),
      Jitter.none,
      RetryPolicy.Default,
      Duration.ofSeconds(5)
    )

  def json(
      status: Int,
      body: ujson.Value,
      headers: Map[String, Vector[String]] = Map.empty
  ): HttpOutcome =
    HttpOutcome.Response(status, headers, ujson.write(body).getBytes(UTF_8))

  def text(
      status: Int,
      body: String,
      headers: Map[String, Vector[String]] = Map.empty
  ): HttpOutcome =
    HttpOutcome.Response(status, headers, body.getBytes(UTF_8))

  def bodyJson(req: HttpRequest): ujson.Value = ujson.read(new String(req.body, UTF_8))

  /** A form body or a raw query as decoded name -> value pairs. */
  def form(raw: String): Map[String, String] =
    raw
      .split("&")
      .toVector
      .filter(_.nonEmpty)
      .map { kv =>
        val i = kv.indexOf('=')
        if i < 0 then URLDecoder.decode(kv, UTF_8) -> ""
        else
          URLDecoder
            .decode(kv.substring(0, i), UTF_8) -> URLDecoder.decode(kv.substring(i + 1), UTF_8)
      }
      .toMap

  def right[A](e: Either[Any, A]): A =
    e.fold(err => throw AssertionError(String.valueOf(err)), identity)

  /** Every text a failure can show: the error's own strings and its `toString`. */
  def shown(e: PortError): String = e.toString + " " + e.errorCode

  def leaks(text: String): Boolean = Sentinels.exists(text.contains)
