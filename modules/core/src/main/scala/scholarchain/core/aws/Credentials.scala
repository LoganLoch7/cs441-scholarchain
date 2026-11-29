package scholarchain.core.aws

import java.net.URI
import java.nio.charset.StandardCharsets.US_ASCII
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.time.{Duration, Instant}
import java.util.Locale

import scala.util.control.NonFatal

/** AWS credentials. Never logged, recorded, serialized or cached outside a provider: `toString` is
  * redacted, and the type is a plain class (no `copy`, no `unapply`, no product elements, and no
  * JSON codec can be derived for it). Equality is reference equality.
  *
  * The constructor is PRIVATE: the only way to build credentials is [[AwsCredentials.of]], which
  * checks every part, so no instance can hold a value that breaks out of a header line.
  */
final class AwsCredentials private (
    val accessKeyId: String,
    val secretAccessKey: String,
    val sessionToken: Option[String],
    val expiration: Option[Instant]
):
  override def toString: String = "AwsCredentials(<redacted>)"

  /** Whether these credentials are still usable at `now` with `margin` to spare (credentials
    * without an expiration never expire).
    */
  def validAt(now: Instant, margin: Duration): Boolean =
    expiration.forall(e => now.plus(margin).isBefore(e))

object AwsCredentials:
  private def visible(s: String): Boolean = s.nonEmpty && s.forall(c => c > ' ' && c < 127)

  /** Checked construction: every part is non-empty visible ASCII without whitespace or control
    * characters, so no part can break out of a header line. Error texts name the PART, never its
    * value.
    */
  def of(
      accessKeyId: String,
      secretAccessKey: String,
      sessionToken: Option[String],
      expiration: Option[Instant]
  ): Either[String, AwsCredentials] =
    if !visible(accessKeyId) then Left("access key id is empty or not visible ASCII")
    else if !visible(secretAccessKey) then Left("secret access key is empty or not visible ASCII")
    else if !sessionToken.forall(visible) then Left("session token is empty or not visible ASCII")
    else Right(AwsCredentials(accessKeyId, secretAccessKey, sessionToken, expiration))

/** Where adapters obtain credentials, at call time. A failure reason never contains a credential, a
  * token or any part of an endpoint reply.
  */
trait AwsCredentialsProvider:
  def credentials(): Either[String, AwsCredentials]

object AwsCredentialsProvider:
  /** A fixed provider (tests and explicitly injected credentials). */
  def static(creds: AwsCredentials): AwsCredentialsProvider = () => Right(creds)

/** The standard AWS credential environment variables (`AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`,
  * optional `AWS_SESSION_TOKEN`), read at call time through `env` (so rotated values are seen).
  * Human-managed (CLAUDE.md rule 5). Never reads `~/.aws` files or any profile. Environment
  * credentials carry no expiration.
  */
final class EnvironmentCredentialsProvider(env: String => Option[String])
    extends AwsCredentialsProvider:
  import EnvironmentCredentialsProvider.*

  def credentials(): Either[String, AwsCredentials] =
    def get(k: String) = env(k).filter(_.nonEmpty)
    (get(AccessKeyVar), get(SecretKeyVar)) match
      case (Some(a), Some(s)) =>
        AwsCredentials.of(a, s, get(SessionTokenVar), None).left.map(e => s"environment: $e")
      case (None, None) => Left(s"environment: $AccessKeyVar and $SecretKeyVar are not set")
      case (None, _)    => Left(s"environment: $AccessKeyVar is not set")
      case (_, None)    => Left(s"environment: $SecretKeyVar is not set")

object EnvironmentCredentialsProvider:
  val AccessKeyVar = "AWS_ACCESS_KEY_ID"
  val SecretKeyVar = "AWS_SECRET_ACCESS_KEY"
  val SessionTokenVar = "AWS_SESSION_TOKEN"

  def system: EnvironmentCredentialsProvider =
    EnvironmentCredentialsProvider(k => Option(System.getenv(k)))

/** Which container-credential endpoints may be contacted. Pure; no DNS lookup is ever made.
  *
  *   - `AWS_CONTAINER_CREDENTIALS_RELATIVE_URI`: the endpoint is ALWAYS `http://169.254.170.2` (the
  *     ECS task-role endpoint) + the relative URI, which must start with `/`.
  *   - `AWS_CONTAINER_CREDENTIALS_FULL_URI`:
  *     - `https`: any host (ACCEPTED RISK, see below);
  *     - `http`: ONLY the literal hosts of [[isPlainHttpHost]]: an IPv4 loopback literal
  *       `127.x.y.z`, the IPv6 loopback literal `[::1]`, the ECS endpoint `169.254.170.2`, and the
  *       EKS Pod Identity endpoints `169.254.170.23` and `[fd00:ec2::23]`;
  *     - anything else (another scheme, another host, user info, a fragment, a port outside
  *       1..65535) is refused.
  *
  * ACCEPTED RISK: `https` to ANY host for the FULL URI form. Whoever controls the process
  * environment chooses the host, and the authorization token and the returned credentials go to it.
  * This is accepted, not overlooked: the environment is the trust anchor of this provider (the same
  * party could set `AWS_ACCESS_KEY_ID` directly), TLS authenticates the named host, redirects are
  * never followed and no proxy is used. A deployment that wants a narrower rule restricts the
  * transport's `allowedHosts`.
  *
  * A CONSERVATIVE CHOICE, NOT A DOCUMENTED RULE: the plain-http host allow-list above. The AWS SDK
  * reference page for container credentials does not state which hosts or schemes are allowed for
  * the FULL URI form, nor any token constraint (AWS documentation fact sheet 2026-11-28, section 6:
  * NOT FOUND). The list is this implementation's own conservative choice, modelled on the behaviour
  * of the AWS SDKs as known, and deliberately STRICTER than they are: the SDKs also accept a host
  * NAME over plain http when it RESOLVES to a loopback address (for example `localhost`); this
  * implementation never resolves names, so a host name over plain http (including `localhost`) is
  * refused, and only the exact literal spellings above are accepted (not `[0:0:0:0:0:0:0:1]`, not
  * `127.1`, no trailing dot, no zone IDs, no percent-encoded host). An unconfirmed detail can
  * therefore only refuse an endpoint an SDK would accept.
  *
  * CONFIRMED by the SDK reference page (same fact sheet, section 6): the RELATIVE URI is appended
  * to `169.254.170.2` and takes precedence over the FULL URI when both variables are set.
  */
object ContainerCredentialsEndpoint:
  val EcsHost = "169.254.170.2"
  val EksHostV4 = "169.254.170.23"
  val EksHostV6 = "[fd00:ec2::23]"
  val LoopbackV6 = "[::1]"
  val EcsBase = s"http://$EcsHost"
  val MaxUriLength = 2048

  private val Octet = "(0|[1-9][0-9]{0,2})"
  private val LoopbackV4 = s"127\\.$Octet\\.$Octet\\.$Octet".r

  /** A dotted-decimal IPv4 loopback literal: `127.` + three octets 0..255 without leading zeros. */
  def isLoopbackV4Literal(host: String): Boolean = host match
    case LoopbackV4(a, b, c) => Vector(a, b, c).forall(_.toInt <= 255)
    case _                   => false

  /** Whether plain `http` may be used for `host` (as `URI.getHost` returns it: IPv6 literals in
    * brackets), compared case-insensitively.
    */
  def isPlainHttpHost(host: String): Boolean =
    val h = host.toLowerCase(Locale.ROOT)
    h == EcsHost || h == EksHostV4 || h == EksHostV6 || h == LoopbackV6 || isLoopbackV4Literal(h)

  private def clean(s: String): Boolean =
    s.nonEmpty && s.length <= MaxUriLength && s.forall(c => c > ' ' && c < 127 && c != '\\')

  private def parse(s: String): Either[String, URI] =
    try Right(URI(s))
    catch case NonFatal(_) => Left("container: the credentials URI is malformed")

  /** The endpoint of the RELATIVE form. The authority is fixed; it is re-checked after parsing. */
  def relative(relativeUri: String): Either[String, URI] =
    if !relativeUri.startsWith("/") then Left("container: the relative URI must start with '/'")
    else if !clean(relativeUri) then Left("container: the relative URI has forbidden characters")
    else
      parse(EcsBase + relativeUri).flatMap { u =>
        val fixed = u.getScheme == "http" && u.getHost == EcsHost && u.getPort == -1 &&
          u.getRawUserInfo == null && u.getRawFragment == null
        if fixed then Right(u) else Left("container: the relative URI changes the endpoint")
      }

  /** The endpoint of the FULL form (see the rules above). */
  def full(fullUri: String): Either[String, URI] =
    if !clean(fullUri) then Left("container: the full URI has forbidden characters")
    else
      parse(fullUri).flatMap { u =>
        val scheme = Option(u.getScheme).map(_.toLowerCase(Locale.ROOT)).getOrElse("")
        val host = Option(u.getHost).getOrElse("")
        if host.isEmpty then Left("container: the full URI has no host")
        else if host.endsWith(".") || host.contains("%") then
          Left("container: the full URI host has a trailing dot or an escape")
        else if u.getPort == 0 || u.getPort > 65535 then
          Left("container: the full URI port is outside 1..65535")
        else if u.getRawUserInfo != null then Left("container: the full URI carries user info")
        else if u.getRawFragment != null then Left("container: the full URI carries a fragment")
        else if scheme == "https" then Right(u)
        else if scheme == "http" && isPlainHttpHost(host) then Right(u)
        else if scheme == "http" then
          Left("container: plain http is allowed only for the loopback and ECS/EKS literal hosts")
        else Left("container: the full URI must be https (or http to an allowed literal host)")
      }

/** ECS / EKS container credentials (task role, Pod Identity).
  *
  * ENDPOINT. `AWS_CONTAINER_CREDENTIALS_RELATIVE_URI` when set (non-empty), otherwise
  * `AWS_CONTAINER_CREDENTIALS_FULL_URI`, each restricted by [[ContainerCredentialsEndpoint]]; the
  * endpoint is validated HERE before every request, whatever the transport allows. A redirect is
  * never followed: any status other than 200 (including every 3xx) is a failure, and the transport
  * ([[JdkHttpTransport.forContainerCredentials]]) does not follow redirects either.
  *
  * AUTHORIZATION. The `Authorization` header value is, in this order:
  *   1. the content of the file named by `AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE`, when that
  *      variable is set (non-empty). The path must be ABSOLUTE and must resolve, FOLLOWING symbolic
  *      links (EKS projected tokens are symbolic links, so links are followed on purpose), to a
  *      REGULAR file: a relative path, a directory, a FIFO, a device or a socket is refused before
  *      anything is opened (a FIFO or device could block the read while the provider's lock is
  *      held). The file is RE-READ ON EVERY FETCH (a rotated token is picked up; the content is
  *      never cached), at most [[ContainerCredentialsProvider.MaxTokenBytes]] bytes are read, and a
  *      file that is unreadable, larger, or empty is a FAILURE: the inline variable is NOT used as
  *      a fallback;
  *   2. otherwise the value of `AWS_CONTAINER_AUTHORIZATION_TOKEN`, when set (non-empty);
  *   3. otherwise no header.
  * Leading and trailing spaces, tabs, CR and LF are removed; a token that then still contains CR,
  * LF or any character outside visible ASCII and space is refused (header injection). The token
  * never appears in an error text: errors name the variable, never the value, the file path or the
  * file content.
  *
  * REPLY. A JSON object with string `AccessKeyId`, `SecretAccessKey`, optional `Token` and optional
  * `Expiration` (ISO-8601 instant), at most [[ContainerCredentialsProvider.MaxReplyBytes]] bytes
  * (checked here as well as by the transport). Error texts never quote the reply.
  *
  * EXPIRY AND REFRESH. SINGLE-FLIGHT: at most ONE caller (the refresher) fetches at a time, and the
  * fetch runs OUTSIDE the state lock, which is held only for the few field reads and writes of a
  * decision. While a refresh is in flight:
  *   - a caller whose cached credentials are still valid for more than the expiry guard gets them
  *     AT ONCE, without waiting for the fetch (so a slow endpoint in the refresh window costs the
  *     refresher up to one fetch time-out, and nobody else anything);
  *   - a caller with nothing usable waits for THAT fetch and then decides again from the published
  *     state: fresh CACHED credentials, or the recorded failure through the back-off. It never
  *     fetches CONCURRENTLY with another caller. When the fetch published nothing reusable (a reply
  *     without `Expiration` is never cached; an interrupted refresher records nothing), the waiters
  *     then fetch ONE AFTER ANOTHER: each in turn becomes the single refresher. That is serial,
  *     never concurrent, and never a herd of simultaneous requests;
  *   - the wait is BOUNDED: a waiter that has waited one fetch time-out plus
  *     [[ContainerCredentialsProvider.WaiterSlack]] while a refresh is still in flight (a transport
  *     ignoring its time-out) returns the fixed failure `container: refresh timed out` instead of
  *     waiting again;
  *   - an INTERRUPTED refresher keeps its interrupt flag, gets `container: interrupted` (or its
  *     still-valid cached credentials) and records NO back-off, so other callers do not inherit an
  *     interruption that says nothing about the endpoint;
  *   - the in-flight flag is cleared and the waiters are woken in a `finally`, whatever the fetch
  *     or the publication did;
  *   - credentials inside the expiry guard, or expired, are never returned to anyone.
  * The rules:
  *   - credentials with an `Expiration` are cached and reused while they are valid for more than
  *     [[ContainerCredentialsProvider.RefreshMargin]] (5 minutes); after that a call tries a fetch
  *     first;
  *   - one fetch never waits longer than [[ContainerCredentialsProvider.MaxFetchTimeout]] (10
  *     seconds, well below the expiry guard), whatever `timeout` was configured;
  *   - validity is judged on the clock read AFTER the fetch returned, never on the time before it:
  *     credentials that fell inside the expiry guard while the fetch was running are not returned;
  *   - when a fetch FAILS, the cached credentials are still returned as long as they stay valid for
  *     more than [[ContainerCredentialsProvider.ExpiryGuard]] (30 seconds); otherwise the cache is
  *     dropped and the failure is returned. Expired credentials are never returned;
  *   - FAILURE BACK-OFF: after a failed fetch no new fetch is made for
  *     [[ContainerCredentialsProvider.FailureBackoff]] (5 seconds). Callers inside that interval
  *     get the still-valid cached credentials, or the recorded failure, IMMEDIATELY, so they do not
  *     queue on the lock each waiting a full time-out while the endpoint is down;
  *   - a fetched reply that is already within the expiry guard is refused;
  *   - a reply WITHOUT `Expiration` is returned to the caller that fetched it but never cached:
  *     every later call, and every caller that was waiting for that fetch, fetches again (one at a
  *     time, see above).
  *
  * CONFIRMED by the AWS SDK reference page for container credentials (AWS documentation fact sheet
  * 2026-11-28, section 6): the token file takes precedence over the inline token variable, the
  * token file path is an absolute path to a plain-text file, and the token becomes the
  * `Authorization` header value.
  *
  * UNVERIFIED (not found in the documentation read): the exact reply field names and the ISO-8601
  * `Expiration` format; any constraint on the token's characters; whether the SDKs strip a trailing
  * newline of the token file (this implementation strips surrounding whitespace, then validates).
  * Never reads `~/.aws`, `.env*` or any profile.
  */
final class ContainerCredentialsProvider(
    transport: HttpTransport,
    env: String => Option[String],
    clock: Clock,
    timeout: Duration,
    readFile: Path => Either[String, Array[Byte]] = ContainerCredentialsProvider.readTokenFile
) extends AwsCredentialsProvider:
  import ContainerCredentialsProvider.*

  // All three fields are read and written only while holding `lock`. The network fetch itself
  // runs OUTSIDE the lock (single-flight, see the class comment).
  private val lock = new Object
  private var cached: Option[AwsCredentials] = None

  /** After a failed fetch: no new fetch before this instant, and the reason of the failure. */
  private var backoff: Option[(Instant, String)] = None

  /** Whether one caller (the refresher) is fetching right now. */
  private var refreshing = false

  private val fetchTimeout: Duration =
    if timeout.compareTo(MaxFetchTimeout) > 0 then MaxFetchTimeout else timeout

  /** The longest a caller waits for another caller's refresh: one fetch time-out plus a slack. */
  private val waitLimitNanos: Long = fetchTimeout.plus(WaiterSlack).toNanos

  /** What one pass under the lock decided. */
  private enum Step:
    case Answer(result: Either[String, AwsCredentials])
    case Refresh

  def credentials(): Either[String, AwsCredentials] =
    decide() match
      case Step.Answer(result) => result
      case Step.Refresh        => refresh()

  /** Under the lock: answer from the state, become THE refresher, or (only when there is nothing
    * usable to return) wait for the refresher in flight and decide again.
    */
  private def decide(): Step = lock.synchronized {
    val waitStarted = System.nanoTime()
    var step: Option[Step] = None
    while step.isEmpty do
      val now = clock.now()
      cached.filter(_.validAt(now, RefreshMargin)) match
        case Some(c) => step = Some(Step.Answer(Right(c)))
        case None    =>
          // inside the refresh window (or nothing cached): what may still be returned at once
          val usable = cached.filter(_.validAt(now, ExpiryGuard))
          backoff.filter((until, _) => now.isBefore(until)) match
            case Some((_, reason)) =>
              // backing off: answer at once, from the cache while it is valid, else the failure
              cached = usable
              step = Some(Step.Answer(usable.toRight(reason)))
            case None if !refreshing =>
              refreshing = true
              step = Some(Step.Refresh)
            case None =>
              usable match
                // a refresher is fetching: the still-valid cached credentials are returned
                // WITHOUT waiting for it (never credentials inside the expiry guard)
                case Some(c) => step = Some(Step.Answer(Right(c)))
                case None    =>
                  // Nothing usable: wait for the refresher's result, then decide again. The wait
                  // is BOUNDED on the monotonic clock: a refresher that never returns (a transport
                  // ignoring its time-out) cannot hold a waiter for ever.
                  val waited = System.nanoTime() - waitStarted
                  val left = waitLimitNanos - waited
                  if left <= 0 then step = Some(Step.Answer(Left(RefreshTimedOut)))
                  else
                    try lock.wait(left / 1000000L + 1L)
                    catch
                      case _: InterruptedException =>
                        Thread.currentThread().interrupt()
                        step = Some(Step.Answer(Left(Interrupted)))
    step.get
  }

  /** The refresher: fetch OUTSIDE the lock, then publish the result under it and wake waiters. */
  private def refresh(): Either[String, AwsCredentials] =
    // None until the fetch RETURNED: an exception thrown out of the fetch publishes nothing
    var fetched: Option[Either[String, AwsCredentials]] = None
    var result: Either[String, AwsCredentials] = Left("container: the fetch did not complete")
    try fetched = Some(fetch())
    finally
      lock.synchronized {
        try
          fetched match
            case None => () // the fetch threw: state untouched, no back-off; the error propagates
            case Some(Left(Interrupted)) =>
              // An interrupt concerns THIS thread only: it says nothing about the endpoint, so it
              // records NO back-off (other callers must not inherit "interrupted"). The caller
              // gets the interruption (or still-valid cached credentials) and keeps its flag.
              Thread.currentThread().interrupt()
              cached = cached.filter(_.validAt(clock.now(), ExpiryGuard))
              result = cached.toRight(Interrupted)
            case Some(outcome) =>
              // judge validity on the time AFTER the fetch: it may have taken seconds
              val after = clock.now()
              val usable = outcome.flatMap { c =>
                if c.validAt(after, ExpiryGuard) then Right(c)
                else
                  Left(
                    "container: the endpoint returned credentials that are expired or about to be"
                  )
              }
              usable match
                case Right(fresh) =>
                  backoff = None
                  cached = Some(fresh).filter(_.expiration.isDefined)
                  result = Right(fresh)
                case Left(reason) =>
                  backoff = Some((after.plus(FailureBackoff), reason))
                  // a failed refresh still answers from cached credentials that remain valid
                  cached = cached.filter(_.validAt(after, ExpiryGuard))
                  result = cached.toRight(reason)
        finally
          // INNER finally: whatever the publish block did (even a throwing clock), the flag is
          // cleared and the waiters are woken, so no caller can be left waiting on a dead refresh
          refreshing = false
          lock.notifyAll()
      }
    result

  private def get(k: String): Option[String] = env(k).filter(_.nonEmpty)

  /** Whether either endpoint variable is set (a chain can tell "not configured" from "failed"). */
  def configured: Boolean = get(RelativeUriVar).nonEmpty || get(FullUriVar).nonEmpty

  /** The endpoint URI, or why there is none. Pure; tested directly. */
  def endpoint(): Either[String, URI] =
    get(RelativeUriVar) match
      case Some(rel) => ContainerCredentialsEndpoint.relative(rel)
      case None      =>
        get(FullUriVar) match
          case Some(full) => ContainerCredentialsEndpoint.full(full)
          case None       => Left(s"container: neither $RelativeUriVar nor $FullUriVar is set")

  /** The `Authorization` header value, if configured (see the class comment). It returns the RAW
    * token, so it is not public: only this package (the provider and its tests) can call it.
    */
  private[aws] def authorization(): Either[String, Option[String]] =
    get(TokenFileVar) match
      case Some(file) =>
        val path =
          try Right(Paths.get(file))
          catch case NonFatal(_) => Left(s"container: $TokenFileVar is not a file path")
        path
          .flatMap(p =>
            if p.isAbsolute then Right(p)
            else Left(s"container: $TokenFileVar must be an absolute path")
          )
          .flatMap(readFile)
          .flatMap(bytes => token(TokenFileVar, bytes))
          .map(Some(_))
      case None =>
        get(TokenVar) match
          case Some(t) => token(TokenVar, t.getBytes(UTF_8)).map(Some(_))
          case None    => Right(None)

  private def fetch(): Either[String, AwsCredentials] =
    for
      uri <- endpoint()
      auth <- authorization()
      creds <- {
        val headers = Vector("accept" -> "application/json") ++
          auth.map("Authorization" -> _).toVector
        val outcome =
          try transport.send(HttpRequest.get(uri, headers), fetchTimeout)
          catch
            case NonFatal(e) => HttpOutcome.Failed(e.getClass.getSimpleName)
            // `NonFatal` does not match InterruptedException: a transport that lets it escape is
            // treated exactly like one that reports it
            case _: InterruptedException => HttpOutcome.Interrupted("InterruptedException")
        outcome match
          case HttpOutcome.Response(200, _, body) => parseReply(body)
          case HttpOutcome.Response(s, _, _)      => Left(s"container: endpoint returned HTTP $s")
          case HttpOutcome.TimedOut(_)            => Left("container: endpoint timed out")
          case HttpOutcome.Failed(_)              => Left("container: transport failed")
          case HttpOutcome.TooLarge(l)            => Left(s"container: reply larger than $l bytes")
          case HttpOutcome.Interrupted(_)         => Left(Interrupted)
      }
    yield creds

object ContainerCredentialsProvider:
  val RelativeUriVar = "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI"
  val FullUriVar = "AWS_CONTAINER_CREDENTIALS_FULL_URI"
  val TokenVar = "AWS_CONTAINER_AUTHORIZATION_TOKEN"
  val TokenFileVar = "AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE"

  /** Cached credentials are refreshed once they are valid for no more than this. */
  val RefreshMargin: Duration = Duration.ofMinutes(5)

  /** Credentials valid for no more than this are never returned. */
  val ExpiryGuard: Duration = Duration.ofSeconds(30)

  /** Upper bound of the authorization token (file content or variable), in bytes. */
  val MaxTokenBytes = 16 * 1024

  /** Upper bound of the endpoint's reply, in bytes. */
  val MaxReplyBytes = 64 * 1024

  // OWNER-CHOSEN VALUES (domain-engineer, Phase 7). None of the constants of this object is a
  // documented AWS limit or an SDK default: RefreshMargin, ExpiryGuard, MaxTokenBytes,
  // MaxReplyBytes, MaxFetchTimeout and FailureBackoff are this implementation's own conservative
  // choices, to be changed here (with their tests) if operation shows they are wrong.

  /** One fetch never waits longer than this, whatever time-out the provider was given (it must stay
    * well below [[ExpiryGuard]], so that credentials judged valid before a fetch cannot expire
    * while a caller waits for it). Owner-chosen, not a service limit.
    */
  val MaxFetchTimeout: Duration = Duration.ofSeconds(10)

  /** After a failed fetch no new fetch is made for this long. Owner-chosen, not a service limit. */
  val FailureBackoff: Duration = Duration.ofSeconds(5)

  /** A caller waiting for another caller's refresh waits at most the fetch time-out plus this
    * (measured on the monotonic clock), then gets [[RefreshTimedOut]]. Owner-chosen.
    */
  val WaiterSlack: Duration = Duration.ofSeconds(1)

  /** The failure of a caller whose bounded wait for an in-flight refresh elapsed. */
  val RefreshTimedOut = "container: refresh timed out"

  /** The failure of a caller (refresher or waiter) whose thread was interrupted. It is never
    * recorded as a back-off reason: an interrupt says nothing about the endpoint.
    */
  val Interrupted = "container: interrupted"

  /** Reads at most [[MaxTokenBytes]] + 1 bytes of the token file. The path must be absolute and
    * must resolve, following symbolic links, to a regular file: a directory, FIFO, device or socket
    * is refused BEFORE it is opened (opening a FIFO or device could block). The error never names
    * the path or quotes the content.
    */
  def readTokenFile(p: Path): Either[String, Array[Byte]] =
    try
      if !p.isAbsolute then Left("container: the token file path must be absolute")
      else if !Files.exists(p) then
        Left("container: cannot read the token file (it does not exist)")
      else if !Files.isRegularFile(p) then
        // isRegularFile follows links: a link to a regular file is accepted, everything else is not
        Left("container: the token file is not a regular file")
      else
        val in = Files.newInputStream(p)
        try
          val bytes = in.readNBytes(MaxTokenBytes + 1)
          if bytes.length > MaxTokenBytes then
            Left(s"container: the token file is larger than $MaxTokenBytes bytes")
          else Right(bytes)
        finally in.close()
    catch
      case NonFatal(e) =>
        Left(s"container: cannot read the token file (${e.getClass.getSimpleName})")

  /** Validates and normalises a token taken from `source` (a variable name, used in errors). */
  private[aws] def token(source: String, bytes: Array[Byte]): Either[String, String] =
    if bytes.length > MaxTokenBytes then
      Left(s"container: the token of $source is larger than $MaxTokenBytes bytes")
    else if bytes.exists(b => b < 0) then Left(s"container: the token of $source is not ASCII")
    else
      val isEdge = (c: Char) => c == ' ' || c == '\t' || c == '\r' || c == '\n'
      val t = new String(bytes, US_ASCII).dropWhile(isEdge).reverse.dropWhile(isEdge).reverse
      if t.isEmpty then Left(s"container: the token of $source is empty")
      else if t.exists(c => c == '\r' || c == '\n') then
        Left(s"container: the token of $source contains CR or LF")
      else if t.exists(c => c < ' ' || c > '~') then
        Left(s"container: the token of $source contains a control character")
      else Right(t)

  /** Parses the credential reply; error texts never include a field value or any reply text. */
  def parseReply(body: Array[Byte]): Either[String, AwsCredentials] =
    if body.length > MaxReplyBytes then Left(s"container: reply larger than $MaxReplyBytes bytes")
    else
      val text = new String(body, UTF_8)
      val json =
        // the reply is untrusted: refuse deep nesting before the recursive parser sees it
        if !JsonGuard.depthWithin(text, JsonGuard.MaxDepth) then
          Left("container: reply is nested too deeply")
        else
          try Right(ujson.read(text))
          catch
            case NonFatal(_)           => Left("container: reply is not JSON")
            case _: StackOverflowError => Left("container: reply is nested too deeply")
      json.flatMap {
        case o: ujson.Obj =>
          def str(k: String) = o.value.get(k).collect { case ujson.Str(s) if s.nonEmpty => s }
          (str("AccessKeyId"), str("SecretAccessKey")) match
            case (Some(a), Some(s)) =>
              val exp: Either[String, Option[Instant]] = o.value.get("Expiration") match
                case None | Some(ujson.Null) => Right(None)
                case Some(ujson.Str(e))      =>
                  try Right(Some(Instant.parse(e)))
                  catch case NonFatal(_) => Left("container: Expiration is not an ISO-8601 instant")
                case Some(_) => Left("container: Expiration is not a string")
              exp.flatMap(e =>
                AwsCredentials.of(a, s, str("Token"), e).left.map(m => s"container: reply $m")
              )
            case _ => Left("container: reply lacks AccessKeyId or SecretAccessKey")
        case _ => Left("container: reply is not a JSON object")
      }

/** Tries each provider in order; the first success wins. When all fail, every reason is reported
  * (reasons never contain a credential). No profile or `~/.aws` provider exists.
  */
final class CredentialsChain(providers: Vector[AwsCredentialsProvider])
    extends AwsCredentialsProvider:
  def credentials(): Either[String, AwsCredentials] =
    val reasons = Vector.newBuilder[String]
    val found = providers.iterator
      .map(p =>
        try p.credentials()
        catch case NonFatal(e) => Left(s"provider failed (${e.getClass.getSimpleName})")
      )
      .tapEach(_.left.foreach(reasons += _))
      .collectFirst { case Right(c) => c }
    found.toRight(
      if providers.isEmpty then "no credential provider configured"
      else reasons.result().mkString("; ")
    )

object CredentialsChain:
  /** Environment variables first, then the container endpoint, both read through `env`.
    * `containerTransport` must allow plain http to the container hosts
    * ([[JdkHttpTransport.forContainerCredentials]]).
    */
  def of(
      env: String => Option[String],
      containerTransport: HttpTransport,
      clock: Clock,
      timeout: Duration
  ): CredentialsChain =
    CredentialsChain(
      Vector(
        EnvironmentCredentialsProvider(env),
        ContainerCredentialsProvider(containerTransport, env, clock, timeout)
      )
    )

  /** [[of]] over the process environment (`System.getenv`), read at call time. */
  def default(
      containerTransport: HttpTransport,
      clock: Clock,
      timeout: Duration
  ): CredentialsChain =
    of(k => Option(System.getenv(k)), containerTransport, clock, timeout)
