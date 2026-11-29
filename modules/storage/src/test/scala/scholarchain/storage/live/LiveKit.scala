package scholarchain.storage.live

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import java.time.Duration

import scala.collection.mutable
import scala.util.control.NonFatal

import scholarchain.core.aws.{
  AwsCredentialsProvider,
  Clock,
  CredentialsChain,
  EnvironmentCredentialsProvider,
  HttpOutcome,
  HttpRequest,
  HttpTransport,
  JdkHttpTransport
}
import scholarchain.core.config.{ConfigLoader, ConfigSection, ScholarChainConfig}
import scholarchain.core.port.{GraphRunInfo, PortError}
import scholarchain.storage.StorageRuntime
import scholarchain.storage.aws.{Jitter, RetryPolicy, Sleeper, Ticker}

/** Shared pieces of the SEPARATELY ENABLED live AWS integration suites (`*LiveIT`).
  *
  * THESE SUITES HAVE NEVER BEEN RUN. No cloud execution is authorized in Phase 7; they exist so
  * that a human can run them later against the offline-planned test stack. See
  * `modules/storage/LIVE-INTEGRATION.md`.
  *
  * THE GATE. A live test runs only when ALL of these JVM system properties are set:
  *   - `scholarchain.storage.live` = `true`;
  *   - the tier's own property = `true` (`scholarchain.storage.live.s3`, `.dynamodb`, `.vectors`,
  *     `.neptune`);
  *   - `scholarchain.storage.live.config` = the path of a readable ScholarChain configuration file.
  * Otherwise the test is a VISIBLE munit skip (`assume`). Nothing in this object touches the
  * network, the environment or a credential until a test has passed its gate: every value below is
  * a `def` or a `lazy val` reached only after `skipReason` returned None.
  *
  * CREDENTIALS come from the core credentials chain (process environment, then the container
  * endpoint); no test reads a credentials file, a profile or `.env`.
  */
object LiveKit:
  val Master = "scholarchain.storage.live"
  val ConfigProperty = "scholarchain.storage.live.config"

  /** munit's timeout, PER TEST. It is NOT what bounds a suite: munit does not stop a blocked
    * synchronous test body. The real bound is the transport's ([[CappedTransport]]): a request cap,
    * and a deadline of [[SuiteDeadlineMs]] after the suite's first request, with every request's
    * timeout clipped to the time left. After the deadline every request is refused at once, so each
    * remaining test ends at its first adapter call (at most one retry budget of backoff sleeps,
    * `RetryPolicy.Default.maxTotalMs` = 20 s). WORST CASE per suite, assuming the JDK client
    * honours its request timeout: 5 min + 20 s per test, i.e. about 6.5 min (S3, 4 tests), 7 min
    * (DynamoDB and S3 Vectors, 5 tests), 7.5 min (Neptune, 6 tests; its 60 x 3 s status polling and
    * the 20 x 500 ms GSI wait lie inside the deadline, since a poll after it fails). Credential
    * fetches (at most 5 s each) use their own transport and are outside the cap and the deadline.
    */
  val SuiteTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(5, "min")

  /** The transport deadline of a suite, counted from its first request. */
  val SuiteDeadlineMs: Long = 5L * 60 * 1000

  /** The only hosts a Neptune live suite may be pointed at. */
  val NeptuneHostSuffix = ".neptune.amazonaws.com"

  /** Right(host) when `endpoint` is a bare Neptune service host name; Left(why) otherwise. Pure. */
  def neptuneHost(endpoint: String): Either[String, String] =
    // ONE rule, shared with the command line (`RunLoad.neptuneServiceHost`): ASCII letters, digits,
    // `.` and `-` only, ending with the service suffix
    scholarchain.storage.load.RunLoad
      .neptuneServiceHost(endpoint)
      .left
      .map(_ =>
        s"REFUSED before any request: scholarchain.neptune.endpoint is not a host name ending " +
          s"with $NeptuneHostSuffix"
      )

  private def property(name: String): Option[String] =
    Option(System.getProperty(name)).map(_.trim).filter(_.nonEmpty)

  /** None when the tier's tests may run; otherwise why they are skipped (shown by munit). Reads
    * system properties and the EXISTENCE of the configuration file only.
    */
  def skipReason(tier: String): Option[String] =
    if !property(Master).contains("true") then
      Some(s"SKIPPED (live AWS suite, never run by default): set -D$Master=true to enable")
    else if !property(s"$Master.$tier").contains("true") then
      Some(s"SKIPPED: tier not enabled; set -D$Master.$tier=true")
    else
      property(ConfigProperty) match
        case None       => Some(s"SKIPPED: set -D$ConfigProperty=<ScholarChain config file>")
        case Some(path) =>
          val readable =
            try Files.isReadable(Paths.get(path)) && Files.isRegularFile(Paths.get(path))
            catch case NonFatal(_) => false
          Option.when(!readable)(s"SKIPPED: $ConfigProperty does not name a readable file")

  /** The configuration, with the sections a tier needs. Only called after the gate. */
  def config(required: Set[ConfigSection]): ScholarChainConfig =
    val path = Paths.get(property(ConfigProperty).get)
    val text = new String(Files.readAllBytes(path), UTF_8)
    ConfigLoader
      .loadRequiring(ConfigLoader.Sources(baseFile = Some(path.toString -> text)), required)
      .fold(
        errors =>
          throw AssertionError(
            "the live configuration is incomplete: " +
              errors.map(e => s"${e.path} ${e.code}").mkString(", ")
          ),
        identity
      )

  /** A transport that refuses to send more than `maxRequests` requests (the suite's request cap),
    * refuses every request later than `deadlineMs` after its first one, clips each request's
    * timeout to the time left, and counts what it was asked to send.
    */
  final class CappedTransport(
      inner: HttpTransport,
      maxRequests: Int,
      deadlineMs: Long,
      ticker: Ticker
  ) extends HttpTransport:
    private var asked = 0
    private var startedAt: Option[Long] = None
    def requests: Int = synchronized(asked)
    def send(req: HttpRequest, timeout: Duration): HttpOutcome =
      // Left = why the request is refused; Right = the time left of the deadline (no sentinel:
      // a deadline that passed exactly 1 ms ago is not mistaken for an exhausted cap)
      val decision: Either[String, Long] = synchronized {
        asked += 1
        val now = ticker.nanos()
        val start = startedAt.getOrElse { startedAt = Some(now); now }
        val leftMs = deadlineMs - Ticker.elapsedMs(start, now)
        if asked > maxRequests then Left("the live suite's request cap is exhausted")
        else if leftMs <= 0 then Left("the live suite's deadline has passed")
        else Right(leftMs)
      }
      decision match
        case Left(why)     => HttpOutcome.Failed(why)
        case Right(leftMs) =>
          val clipped = Duration.ofMillis(leftMs)
          inner.send(req, if timeout.compareTo(clipped) > 0 then clipped else timeout)

  /** The runtime of the live adapters: the JDK transport restricted to `hosts`, at most
    * `maxRequests` requests inside the deadline (`deadlineMs`, by default the suite deadline), the
    * system clocks, the default retry policy.
    */
  def runtime(
      hosts: Set[String],
      maxRequests: Int,
      deadlineMs: Long = SuiteDeadlineMs,
      maxResponseBytes: Int = 8 * 1024 * 1024
  ): (StorageRuntime, CappedTransport) =
    val transport = CappedTransport(
      JdkHttpTransport(Duration.ofSeconds(10), maxResponseBytes, allowedHosts = Some(hosts)),
      maxRequests,
      deadlineMs,
      Ticker.system
    )
    val rt = StorageRuntime(
      transport,
      Clock.system,
      Ticker.system,
      Sleeper.thread,
      Jitter.random,
      RetryPolicy.Default,
      Duration.ofSeconds(30)
    )
    (rt, transport)

  /** The core credentials chain over the process environment and the container endpoint. Its
    * container fetch uses ITS OWN transport, outside the suite's request cap, deadline and host
    * allow-list: it goes only to the container credential endpoint the core provider permits.
    */
  def credentials(): AwsCredentialsProvider =
    CredentialsChain.default(
      JdkHttpTransport.forContainerCredentials(Duration.ofSeconds(5)),
      Clock.system,
      Duration.ofSeconds(5)
    )

  /** A SECOND principal for the "read-only role cannot write" checks: environment variables with
    * the prefix `SCHOLARCHAIN_LIVE_READONLY_` (`..._AWS_ACCESS_KEY_ID`,
    * `..._AWS_SECRET_ACCESS_KEY`, `..._AWS_SESSION_TOKEN`). None when they are not set (the check
    * is then a visible skip).
    */
  def readOnlyCredentials(): Option[AwsCredentialsProvider] =
    val prefix = "SCHOLARCHAIN_LIVE_READONLY_"
    val provider = EnvironmentCredentialsProvider(k => Option(System.getenv(prefix + k)))
    Option.when(provider.credentials().isRight)(provider)

  /** What a suite wrote, or TRIED to write, and left behind (nothing is deleted: the test policy
    * has no delete). An entry is recorded BEFORE its write is attempted, so a failed write or a
    * failed assertion cannot leave the list incomplete; an entry may therefore name something that
    * was not created. It is printed at the end of the suite for the human teardown.
    */
  final class Written(suite: String):
    private val lines = mutable.LinkedHashSet.empty[String]
    def add(kind: String, what: String): Unit = synchronized(lines += s"$kind $what")
    def size: Int = synchronized(lines.size)
    def entries: Vector[String] = synchronized(lines.toVector)
    def print(): Unit = synchronized {
      println(
        s"LIVE-WROTE $suite: ${lines.size} entries attempted or written, left behind " +
          "(no delete is performed)"
      )
      lines.foreach(l => println(s"LIVE-WROTE $suite: $l"))
    }

  /** Whether a Neptune cluster may receive the smoke fixture, decided from ONE read of its served
    * graph pointer and nothing else. Pure.
    *   - `NotFound`: no `GraphRun` vertex, the cluster is taken as empty: proceed;
    *   - the fixture's own pointer: an earlier run of this suite loaded it: proceed;
    *   - ANYTHING else (another served graph, `Malformed`, any error): REFUSE.
    */
  def clusterAcceptsFixture(
      served: Either[PortError, GraphRunInfo],
      fixture: GraphRunInfo
  ): Either[String, String] =
    val refused = "REFUSED before any write: the cluster is not an empty test cluster"
    served match
      case Left(_: PortError.NotFound)    => Right("EMPTY: no served graph")
      case Right(info) if info == fixture => Right("FIXTURE: this suite's own fixture graph")
      case Right(info)                    =>
        Left(s"$refused (it serves another graph: graphRunId ${info.graphRunId.value})")
      case Left(e) => Left(s"$refused (its graph pointer could not be read: ${e.errorCode})")

  /** Runs `write` only when the cluster, read through `served` just before, accepts the fixture. On
    * a refusal `write` is NOT evaluated: no upload, no loader call.
    */
  def guarded[A](served: () => Either[PortError, GraphRunInfo], fixture: GraphRunInfo)(
      write: => A
  ): Either[String, A] =
    clusterAcceptsFixture(served(), fixture).map(_ => write)
