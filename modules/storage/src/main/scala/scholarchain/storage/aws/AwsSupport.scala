package scholarchain.storage.aws

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration

import scala.util.control.NonFatal

import scholarchain.core.aws.{
  AwsCredentialsProvider,
  AwsErrors,
  Clock,
  HttpOutcome,
  HttpRequest,
  HttpTransport,
  SigV4
}
import scholarchain.core.json.JsonGuard
import scholarchain.core.port.PortError

// Shared AWS support of the storage adapters (Phase 7, step S1). SECURITY RULES of this file:
//   - an error text is built ONLY from fixed words, the HTTP status and a provider error TYPE that
//     passed `AwsErrors.isTypeName`; a response body, a response header value, a request header or
//     a credential is never copied into a PortError, an exception or a `toString`;
//   - nothing here reads the environment, a file or a system property.
// "FACT-SHEET" in comments means the orchestrator's AWS documentation fact sheet of 2026-11-28
// (scholarchain-recovery/p7-2026-11-28/evidence/aws-docs-facts-20261128.md); "UNVERIFIED" means the
// statement is not on it.

/** A monotonic time source (latency, retry budgets); tests use a stepping fake. */
trait Ticker:
  def nanos(): Long

object Ticker:
  val system: Ticker = () => System.nanoTime()

  /** Whole milliseconds between two readings, never negative. */
  def elapsedMs(startNanos: Long, endNanos: Long): Long =
    math.max(0L, (endNanos - startNanos) / 1000000L)

/** How a retry waits; tests record the delays instead of sleeping. */
trait Sleeper:
  def sleepMs(ms: Long): Unit

object Sleeper:
  /** `Thread.sleep`; an interrupt ends the wait and restores the interrupt flag. */
  val thread: Sleeper = ms =>
    if ms > 0 then
      try Thread.sleep(ms)
      catch case _: InterruptedException => Thread.currentThread().interrupt()

/** The random part of a backoff delay: a value in `[0, bound)` (0 when `bound <= 0`). */
trait Jitter:
  def next(bound: Long): Long

object Jitter:
  val random: Jitter = bound =>
    if bound <= 0 then 0L else java.util.concurrent.ThreadLocalRandom.current().nextLong(bound)

  /** No randomness (the smallest delay of every step). */
  val none: Jitter = _ => 0L

/** Bounds of one retried operation: at most `maxAttempts` attempts (>= 1) and at most `maxTotalMs`
  * of waiting plus work, measured on the [[Ticker]] from the first attempt. Step `n` (1-based)
  * waits `ceiling(n) / 2 + jitter` milliseconds with `ceiling(n) = min(maxDelayMs, baseDelayMs *
  * 2^(n-1))` ("equal jitter": between half the ceiling and the ceiling).
  */
final case class RetryPolicy(
    maxAttempts: Int,
    baseDelayMs: Long,
    maxDelayMs: Long,
    maxTotalMs: Long
)

object RetryPolicy:
  /** Four attempts, 100 ms base, 5 s ceiling, 20 s in total (a design choice, not an AWS rule). */
  val Default: RetryPolicy = RetryPolicy(4, 100, 5000, 20000)
  val Once: RetryPolicy = RetryPolicy(1, 0, 0, 0)

  def check(p: RetryPolicy): Either[String, RetryPolicy] =
    if p.maxAttempts < 1 || p.maxAttempts > 20 then Left("retry maxAttempts must be within 1..20")
    else if p.baseDelayMs < 0 || p.maxDelayMs < p.baseDelayMs then
      Left("retry delays must satisfy 0 <= baseDelayMs <= maxDelayMs")
    else if p.maxTotalMs < 0 then Left("retry maxTotalMs must be >= 0")
    else Right(p)

/** Bounded retry with exponential backoff and jitter.
  *
  * WHAT IS RETRIED. Only an error the caller's predicate accepts (default `PortError.retryable`:
  * throttling, unavailability incl. HTTP 5xx and the S3 409 conditional-write conflict, timeout).
  * Every other error is returned after the first attempt.
  *
  * WHY A REPEAT IS SAFE for every call this module retries: reads have no side effect; DynamoDB
  * writes carry a condition (create-only or expected version), so a repeat of an already applied
  * write fails its condition and the adapter then recognises its own write by comparing content
  * (core `VersionedWrite.decide`); S3 create-only writes carry `If-None-Match: *` and are resolved
  * the same way; an S3 overwrite and a PutVectors of identical content are idempotent. A call that
  * is not idempotent in one of these ways must not be passed to a Retry.
  *
  * `Retry-After` (carried by `PortError.Throttled.retryAfterMs`) is honoured: the wait is never
  * shorter than it. A wait that would reach `maxTotalMs` is not started; the last error is
  * returned.
  *
  * `maxTotalMs` IS A CAP ON WORK TOO, for the calls made through [[timed]] (every HTTP call of the
  * adapters): each attempt is handed the time that is left of the budget, and [[AwsHttp.send]] uses
  * it as the request timeout when it is shorter than the adapter's own. So a retried call ends
  * within `maxTotalMs` (plus what the transport needs to notice its timeout). EXCEPTION: a policy
  * of ONE attempt has no retry budget (`RetryPolicy.Once` has `maxTotalMs = 0`); its single attempt
  * is bounded by the adapter's request timeout alone.
  *
  * AN INTERRUPT ENDS THE LOOP: when the calling thread is interrupted (the transport reports it as
  * a non-retryable error and the interrupt flag stays set), no further attempt and no wait is
  * started.
  */
final class Retry(val policy: RetryPolicy, ticker: Ticker, sleeper: Sleeper, jitter: Jitter):
  require(RetryPolicy.check(policy).isRight, "invalid retry policy")

  def apply[A](op: => Either[PortError, A]): Either[PortError, A] = when(_.retryable)(op)

  def when[A](retryable: PortError => Boolean)(op: => Either[PortError, A]): Either[PortError, A] =
    timed(retryable)(_ => op)

  /** As [[when]]; `op` receives the time left of the budget for THIS attempt (None for a
    * one-attempt policy, see the class comment) and must not work longer than that.
    */
  def timed[A](retryable: PortError => Boolean = _.retryable)(
      op: Option[Duration] => Either[PortError, A]
  ): Either[PortError, A] =
    val started = ticker.nanos()
    def left: Option[Duration] =
      Option.when(policy.maxAttempts > 1) {
        val ms = policy.maxTotalMs - Ticker.elapsedMs(started, ticker.nanos())
        Duration.ofMillis(math.max(1L, ms))
      }
    var attempt = 1
    var result = op(left)
    var continue = true
    while continue && attempt < policy.maxAttempts && result.left.exists(retryable) do
      val hint = result.left.toOption.collect { case PortError.Throttled(_, Some(ms)) => ms }
      val delay = delayMs(attempt, hint)
      if Thread.currentThread().isInterrupted then continue = false
      else if Ticker.elapsedMs(started, ticker.nanos()) + delay >= policy.maxTotalMs then
        continue = false
      else
        sleeper.sleepMs(delay)
        if Thread.currentThread().isInterrupted then continue = false
        else
          attempt += 1
          result = op(left)
    result

  /** The wait after failed attempt `attempt` (1-based). */
  def delayMs(attempt: Int, retryAfterMs: Option[Long]): Long =
    val ceiling =
      math.min(policy.maxDelayMs, policy.baseDelayMs * (1L << math.min(attempt - 1, 20)))
    val half = ceiling / 2
    val backoff = half + math.max(0L, math.min(ceiling - half, jitter.next(ceiling - half + 1)))
    math.max(backoff, retryAfterMs.getOrElse(0L))

object Retry:
  /** One attempt, no wait. */
  val none: Retry = Retry(RetryPolicy.Once, () => 0L, _ => (), Jitter.none)

/** Signs (SigV4) and sends the requests of ONE AWS service with ONE credentials provider through
  * the core transport. Built only through [[AwsHttp.of]], which validates region and service once
  * (`SigV4.checkScope`), so signing can never throw later.
  *
  *   - Credentials are read per call from the provider and never kept, logged or echoed; a provider
  *     failure is `Unavailable("<service> credentials", "credentials unavailable")` (fixed text).
  *   - `sign = false` sends the request unsigned (Neptune with IAM database authentication off).
  *   - A received response of any status is returned as a Response; [[ProviderErrors]] maps it.
  */
final class AwsHttp private (
    transport: HttpTransport,
    creds: AwsCredentialsProvider,
    clock: Clock,
    val region: String,
    val service: String,
    val timeout: Duration,
    s3Mode: Boolean,
    sign: Boolean
):
  /** Sends one request. `cap` (the time left of a retry budget, [[Retry.timed]]) shortens the
    * request timeout when it is below the adapter's own. An INTERRUPT of the calling thread is a
    * non-retryable `Rejected("INTERRUPTED")`, and the thread's interrupt flag is (re)set so that
    * the caller's loops stop too.
    */
  def send(
      req: HttpRequest,
      cap: Option[Duration] = None
  ): Either[PortError, HttpOutcome.Response] =
    val limit = cap.filter(_.compareTo(timeout) < 0).getOrElse(timeout)
    val prepared: Either[PortError, HttpRequest] =
      if !sign then Right(req)
      else
        creds.credentials() match
          case Left(_) =>
            Left(PortError.Unavailable(s"$service credentials", "credentials unavailable"))
          case Right(c) => Right(SigV4.sign(req, c, region, service, clock.now(), s3Mode))
    prepared.flatMap { signed =>
      val outcome =
        try transport.send(signed, limit)
        catch case NonFatal(_) => HttpOutcome.Failed("transport threw")
      outcome match
        case r: HttpOutcome.Response    => Right(r)
        case i: HttpOutcome.Interrupted =>
          Thread.currentThread().interrupt()
          Left(ProviderErrors.fromOutcome(service, i))
        case other => Left(ProviderErrors.fromOutcome(service, other))
    }

  override def toString: String = s"AwsHttp($service, $region)"

object AwsHttp:
  def of(
      transport: HttpTransport,
      creds: AwsCredentialsProvider,
      clock: Clock,
      region: String,
      service: String,
      timeout: Duration,
      s3Mode: Boolean = false,
      sign: Boolean = true
  ): Either[String, AwsHttp] =
    if timeout.isNegative || timeout.isZero then Left("the HTTP timeout must be positive")
    else
      SigV4
        .checkScope(region, service)
        .map(_ => new AwsHttp(transport, creds, clock, region, service, timeout, s3Mode, sign))

/** Maps provider replies onto the one core error family. */
object ProviderErrors:
  val ThrottleCodes: Set[String] = Set(
    "SlowDown",
    "Throttling",
    "ThrottlingException",
    "ThrottledException",
    "ProvisionedThroughputExceededException",
    "RequestLimitExceeded",
    "TooManyRequestsException",
    "RequestThrottled"
  )
  val AccessCodes: Set[String] = Set(
    "AccessDenied",
    "AccessDeniedException",
    "UnrecognizedClientException",
    "InvalidSignatureException",
    "SignatureDoesNotMatch",
    "InvalidAccessKeyId",
    "ExpiredToken",
    "ExpiredTokenException",
    "MissingAuthenticationTokenException"
  )
  val ConditionCodes: Set[String] = Set("ConditionalCheckFailedException", "PreconditionFailed")

  /** Retryable conflicts: the S3 409 of concurrent conditional writes (FACT-SHEET section 5) and
    * its relatives (UNVERIFIED code names; an unknown code falls back to the status).
    */
  val ConflictRetryCodes: Set[String] = Set(
    "ConditionalRequestConflict",
    "OperationAborted",
    "ConcurrentModificationException",
    "TransactionConflictException"
  )
  val TimeoutCodes: Set[String] = Set("RequestTimeout", "RequestTimeoutException")

  /** The `Rejected` code of a call ended by an interrupt of the calling thread. */
  val Interrupted = "INTERRUPTED"

  /** Longest `Retry-After` that is honoured (a larger or malformed value is ignored). */
  val MaxRetryAfterSeconds = 3600L

  private def word(s: String): String =
    s.filter(c => (c < 128 && c.isLetterOrDigit) || c == ' ' || c == '.' || c == '-').take(80)

  def fromOutcome(dependency: String, o: HttpOutcome): PortError = o match
    case r: HttpOutcome.Response => PortError.Unavailable(dependency, s"HTTP ${r.status}")
    case HttpOutcome.TimedOut(_) => PortError.Timeout(dependency)
    case HttpOutcome.Failed(d)   => PortError.Unavailable(dependency, s"transport: ${word(d)}")
    case HttpOutcome.TooLarge(l) =>
      PortError.Rejected("TOO_LARGE", s"$dependency reply larger than $l bytes")
    // not retryable: an interrupted thread is being asked to stop, not to try again
    case HttpOutcome.Interrupted(_) =>
      PortError.Rejected(Interrupted, s"$dependency call interrupted; not retried")

  /** `Retry-After` in whole seconds (the only form honoured), as milliseconds. */
  def retryAfterMs(r: HttpOutcome.Response): Option[Long] =
    r.header("retry-after")
      .flatMap(_.trim.toLongOption)
      .filter(s => s >= 0 && s <= MaxRetryAfterSeconds)
      .map(_ * 1000L)

  /** The error of a non-success reply. `code` must already be a validated type name. Statuses as
    * documented for S3 Vectors (FACT-SHEET section 4): 400 validation, 402 quota, 403 access, 404
    * not found, 408 timeout, 429 throttling, 500/503 server; DynamoDB reports a failed condition as
    * HTTP 400 `ConditionalCheckFailedException` (section 3); S3 reports 412 for `If-None-Match` and
    * 409 for a concurrent conditional write (section 5).
    */
  def fromStatus(
      dependency: String,
      status: Int,
      code: Option[String],
      retryAfterMs: Option[Long]
  ): PortError =
    val c = code.filter(AwsErrors.isTypeName).getOrElse("")
    val shown = if c.isEmpty then s"HTTP $status" else s"HTTP $status $c"
    if status == 429 || ThrottleCodes(c) then
      PortError.Throttled(s"$dependency $shown", retryAfterMs)
    else if ConflictRetryCodes(c) then PortError.Unavailable(dependency, shown)
    else if status == 408 || TimeoutCodes(c) then PortError.Timeout(dependency)
    else if status == 403 || status == 401 || AccessCodes(c) then PortError.AccessDenied(dependency)
    else if status == 412 || ConditionCodes(c) then PortError.ConditionFailed(s"$dependency $shown")
    else if status == 404 then PortError.NotFound(s"$dependency $shown")
    else if status >= 500 then PortError.Unavailable(dependency, shown)
    else PortError.Rejected(if c.nonEmpty then c else s"HTTP_$status", s"$dependency $shown")

  /** JSON-protocol services (DynamoDB, S3 Vectors, Neptune): type from the body or the
    * `x-amzn-errortype` header (core `AwsErrors.jsonErrorType`); the message is never read.
    */
  def jsonError(dependency: String, r: HttpOutcome.Response): PortError =
    fromStatus(dependency, r.status, AwsErrors.jsonErrorType(r), retryAfterMs(r))

  /** S3 (XML error body): `<Code>` only. */
  def xmlError(dependency: String, r: HttpOutcome.Response): PortError =
    fromStatus(dependency, r.status, AwsErrors.xmlErrorCode(r.body), retryAfterMs(r))

/** JSON helpers of the JSON-protocol adapters. Replies are untrusted: nesting is bounded before the
  * recursive parser runs, and a parse failure never quotes the reply.
  */
object JsonBodies:
  val MaxDepth = 64

  def parseObject(dependency: String, body: Array[Byte]): Either[PortError, ujson.Obj] =
    val text = new String(body, UTF_8)
    if !JsonGuard.depthWithin(text, MaxDepth) then
      Left(PortError.Malformed(s"$dependency reply is nested too deeply"))
    else
      try
        ujson.read(text) match
          case o: ujson.Obj => Right(o)
          case _            => Left(PortError.Malformed(s"$dependency reply is not a JSON object"))
      catch
        case NonFatal(_)           => Left(PortError.Malformed(s"$dependency reply is not JSON"))
        case _: StackOverflowError => Left(PortError.Malformed(s"$dependency reply is not JSON"))

  /** An empty body (PutVectors answers 200 with an empty body, FACT-SHEET section 4) is `{}`. */
  def parseObjectOrEmpty(dependency: String, body: Array[Byte]): Either[PortError, ujson.Obj] =
    if body.forall(b => b == ' ' || b == '\n' || b == '\r' || b == '\t') then Right(ujson.Obj())
    else parseObject(dependency, body)

  def bytes(v: ujson.Value): Array[Byte] = ujson.write(v).getBytes(UTF_8)

  def array(o: ujson.Obj, field: String): Option[Vector[ujson.Value]] =
    o.value.get(field).collect { case ujson.Arr(xs) => xs.toVector }
