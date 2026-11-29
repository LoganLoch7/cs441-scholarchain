package scholarchain.storage

import java.net.URI
import java.time.Duration

import scala.util.control.NonFatal

import scholarchain.core.aws.{AwsCredentialsProvider, Clock, HttpTransport}
import scholarchain.core.config.ScholarChainConfig
import scholarchain.core.enums.VectorIndexKind
import scholarchain.core.id.RunId
import scholarchain.core.port.{DependencyProbe, EmbeddingSpec, PortError, ProbeStatus}
import scholarchain.storage.aws.{AwsHttp, Jitter, Retry, RetryPolicy, Sleeper, Ticker}
import scholarchain.storage.dynamo.{DynamoClient, DynamoItemStore, ItemStore, StateStores}
import scholarchain.storage.neptune.{NeptuneBulkLoadClient, NeptuneGraphStore, OpenCypherClient}
import scholarchain.storage.s3.{S3Area, S3Endpoints, S3Layout, S3ObjectStore}
import scholarchain.storage.vectors.{S3VectorsSettings, S3VectorsStore}

/** Endpoint overrides (`https://host[:port]`): an in-process emulator in tests, or a VPC interface
  * endpoint. None = the regional AWS endpoint derived from `application.region`.
  */
final case class EndpointOverrides(
    s3: Option[URI] = None,
    dynamodb: Option[URI] = None,
    s3Vectors: Option[URI] = None,
    neptune: Option[URI] = None
)

/** Everything a live adapter needs besides configuration, INJECTED by the caller: the transport,
  * the clocks, the retry policy and wait, the per-request HTTP timeout. No ADAPTER and no factory
  * method reads the environment, a system property, a credentials file or the wall clock on its
  * own. The ONE place of this module that does is the command-line entry point: `RunLoad.main`
  * passes the system clock and ticker and `LiveEnvironment.system`, which reads one enablement
  * environment variable and builds the core credentials chain (process environment, then the
  * container credentials endpoint). No credentials FILE is read anywhere.
  */
final case class StorageRuntime(
    transport: HttpTransport,
    clock: Clock,
    ticker: Ticker,
    sleeper: Sleeper,
    jitter: Jitter,
    retryPolicy: RetryPolicy,
    httpTimeout: Duration,
    endpoints: EndpointOverrides = EndpointOverrides()
):
  def retry: Retry = Retry(retryPolicy, ticker, sleeper, jitter)

/** Builds the live adapters from the core configuration and an injected [[StorageRuntime]] and
  * credentials provider. Every builder returns `Left(reason)` instead of a half-configured adapter
  * (fail closed): a missing optional section, a configured vector index name that differs from the
  * fixed core name, a spec that disagrees with the configuration, an invalid endpoint.
  *
  * Credentials are passed PER BUILDER, so the read side of the graph can run under a read-only role
  * while a loader uses another; no builder shares a provider with another implicitly.
  */
object StorageFactory:
  private def http(
      rt: StorageRuntime,
      creds: AwsCredentialsProvider,
      region: String,
      service: String,
      timeout: Duration,
      s3Mode: Boolean = false,
      sign: Boolean = true
  ): Either[String, AwsHttp] =
    RetryPolicy
      .check(rt.retryPolicy)
      .flatMap(_ =>
        AwsHttp.of(rt.transport, creds, rt.clock, region, service, timeout, s3Mode, sign)
      )

  def layout(cfg: ScholarChainConfig): Either[String, S3Layout] = S3Layout.fromConfig(cfg.storage)

  def objectStore(
      cfg: ScholarChainConfig,
      creds: AwsCredentialsProvider,
      rt: StorageRuntime
  ): Either[String, S3ObjectStore] =
    val region = cfg.application.region
    http(rt, creds, region, "s3", rt.httpTimeout, s3Mode = true)
      .map(S3ObjectStore(_, S3Endpoints(region, rt.endpoints.s3), rt.retry))

  def itemStore(
      cfg: ScholarChainConfig,
      creds: AwsCredentialsProvider,
      rt: StorageRuntime
  ): Either[String, ItemStore] =
    val region = cfg.application.region
    http(rt, creds, region, "dynamodb", rt.httpTimeout).map { h =>
      val endpoint = rt.endpoints.dynamodb.getOrElse(DynamoClient.endpointFor(region))
      DynamoItemStore(DynamoClient(h, endpoint, rt.retry))
    }

  /** The six state stores; Left unless `scholarchain.dynamoTables` is configured. */
  def stateStores(
      cfg: ScholarChainConfig,
      creds: AwsCredentialsProvider,
      rt: StorageRuntime
  ): Either[String, StateStores] =
    for
      tables <- cfg.dynamoTables.toRight("scholarchain.dynamoTables is not configured")
      items <- itemStore(cfg, creds, rt)
    yield StateStores.over(items, tables, rt.clock, rt.ticker)

  /** The S3 Vectors adapter for `spec` (the layout of all five indexes). Left when a configured
    * index name differs from its fixed core name, when `s3Vectors.dimension` / `distanceMetric` are
    * not configured or disagree with `spec`, or when `spec` is invalid.
    */
  def vectors(
      cfg: ScholarChainConfig,
      creds: AwsCredentialsProvider,
      spec: EmbeddingSpec,
      servingRunId: RunId,
      rt: StorageRuntime,
      settings: S3VectorsSettings = S3VectorsSettings()
  ): Either[String, S3VectorsStore] =
    val region = cfg.application.region
    val mismatches = VectorIndexKind.configuredNameMismatches(cfg.s3Vectors.indexes)
    for
      _ <- Either.cond(
        mismatches.isEmpty,
        (),
        "configured vector index names differ from the required names for " +
          mismatches.map(_._1.toString).mkString(", ")
      )
      _ <- Either.cond(
        EmbeddingSpec.validate(spec, "spec").isEmpty,
        (),
        "the embedding spec is invalid"
      )
      dimension <- cfg.s3Vectors.dimension.toRight(
        "scholarchain.s3Vectors.dimension is not configured"
      )
      metric <- cfg.s3Vectors.distanceMetric
        .toRight("scholarchain.s3Vectors.distanceMetric is not configured")
      _ <- Either.cond(
        dimension == spec.dimension && metric == spec.distance,
        (),
        "the embedding spec disagrees with scholarchain.s3Vectors (dimension or distance metric)"
      )
      _ <- Either.cond(
        cfg.s3Vectors.vectorBucket.matches("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]"),
        (),
        "scholarchain.s3Vectors.vectorBucket is not a vector bucket name"
      )
      checked <- S3VectorsSettings.check(settings)
      h <- http(rt, creds, region, S3VectorsStore.SigningService, rt.httpTimeout)
    yield S3VectorsStore(
      h,
      rt.endpoints.s3Vectors.getOrElse(S3VectorsStore.endpointFor(region)),
      cfg.s3Vectors.vectorBucket,
      VectorIndexKind.values.map(_ -> spec).toMap,
      cfg.retrieval.vectorLimit,
      servingRunId,
      rt.retry,
      rt.ticker,
      checked
    )

  /** The READ side of the graph. `readCreds` may be a role that holds only
    * `neptune-db:ReadDataViaQuery`. Left unless `neptune.iamAuth` is configured; the request
    * timeout is `neptune.queryTimeoutMs`.
    */
  def graph(
      cfg: ScholarChainConfig,
      readCreds: AwsCredentialsProvider,
      rt: StorageRuntime,
      expansionBudget: Int
  ): Either[String, NeptuneGraphStore] =
    for
      iamAuth <- cfg.neptune.iamAuth.toRight("scholarchain.neptune.iamAuth is not configured")
      endpoint <- rt.endpoints.neptune
        .map(Right(_))
        .getOrElse(OpenCypherClient.endpointFor(cfg.neptune.endpoint, cfg.neptune.port))
      _ <- Either.cond(
        cfg.neptune.queryTimeoutMs > 0,
        (),
        "neptune.queryTimeoutMs must be positive"
      )
      h <- http(
        rt,
        readCreds,
        cfg.application.region,
        OpenCypherClient.SigningService,
        Duration.ofMillis(cfg.neptune.queryTimeoutMs.toLong),
        sign = iamAuth
      )
      store <- NeptuneGraphStore
        .of(
          OpenCypherClient(h, endpoint, rt.retry),
          cfg.retrieval.graphLimit,
          expansionBudget,
          rt.ticker
        )
        .left
        .map(e => s"graph store: ${e.errorCode}")
    yield store

  /** The WRITE side of the graph: the bulk-loader client (`POST /loader`, `GET /loader/<id>`).
    * `loaderCreds` is a SEPARATE provider from the read side's (a principal allowed
    * `neptune-db:StartLoaderJob` / `GetLoaderJobStatus`); the two clients never share one. Left
    * unless `neptune.iamAuth` is configured. It is the `BulkLoader` of the loader's LIVE path
    * (`load.LiveLoad`). Only `RunLoad --live` (behind all of its gates) and the separately enabled
    * live suites (`NeptuneLiveIT`, `J5LiveLoadIT`) build this client against a real endpoint; none
    * of them has ever been run against AWS. A dry run never builds it.
    */
  def bulkLoader(
      cfg: ScholarChainConfig,
      loaderCreds: AwsCredentialsProvider,
      rt: StorageRuntime
  ): Either[String, NeptuneBulkLoadClient] =
    for
      iamAuth <- cfg.neptune.iamAuth.toRight("scholarchain.neptune.iamAuth is not configured")
      endpoint <- rt.endpoints.neptune
        .map(Right(_))
        .getOrElse(OpenCypherClient.endpointFor(cfg.neptune.endpoint, cfg.neptune.port))
      h <- http(
        rt,
        loaderCreds,
        cfg.application.region,
        NeptuneBulkLoadClient.SigningService,
        rt.httpTimeout,
        sign = iamAuth
      )
    yield NeptuneBulkLoadClient(h, endpoint, rt.retry)

/** Read-only readiness probes: one cheap call each, never a write, never an exception. A probe is
  * UP when its call succeeds within `timeout` (measured on the injected ticker; the call itself is
  * bounded by the adapter's own HTTP timeout).
  */
object StorageProbes:
  def of(probeName: String, ticker: Ticker)(check: () => Either[PortError, Any]): DependencyProbe =
    new DependencyProbe:
      def name: String = probeName
      def probe(timeout: Duration): ProbeStatus =
        val started = ticker.nanos()
        val ok =
          try check().isRight
          catch case NonFatal(_) => false
        if ok && Ticker.elapsedMs(started, ticker.nanos()) <= timeout.toMillis then ProbeStatus.UP
        else ProbeStatus.DOWN

  /** One-key listing under the `runs/` prefix of one area of the layout (never an unprefixed
    * listing: the IAM policy allows `s3:ListBucket` only under `<area prefix>runs/`).
    */
  def s3(store: S3ObjectStore, layout: S3Layout, area: S3Area, ticker: Ticker): DependencyProbe =
    val location = layout.location(area)
    of("s3", ticker)(() =>
      store.ping(location.bucket, s"${location.prefix}${S3Layout.RunsSegment}/")
    )

  /** A consistent read of a key that never exists, in one table. */
  def dynamodb(items: ItemStore, table: String, ticker: Ticker): DependencyProbe =
    of("dynamodb", ticker)(() => items.get(table, "scholarchain-probe", "scholarchain-probe"))

  /** GetIndex of one index, compared with the spec. */
  def s3Vectors(store: S3VectorsStore, index: VectorIndexKind, ticker: Ticker): DependencyProbe =
    of("s3vectors", ticker)(() => store.verifyIndex(index))

  /** The served-run pointer of the graph. */
  def neptune(store: NeptuneGraphStore, ticker: Ticker): DependencyProbe =
    of("neptune", ticker)(() => store.graphRun())
