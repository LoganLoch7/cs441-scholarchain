package scholarchain.storage.testkit

import java.io.ByteArrayInputStream
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.util.zip.GZIPInputStream

import scala.collection.mutable

import scholarchain.core.aws.{HttpOutcome, HttpRequest}
import scholarchain.core.config.{S3LayoutConfig, S3LocationConfig}
import scholarchain.core.enums.VectorIndexKind
import scholarchain.core.id.RunId
import scholarchain.core.model.ResearcherMetricRow
import scholarchain.core.port.*
import scholarchain.storage.aws.{Retry, Ticker}
import scholarchain.storage.contract.DynamoBackend
import scholarchain.storage.dynamo.{ItemStore, StateStores}
import scholarchain.storage.load.*
import scholarchain.storage.memory.{InMemoryItemStore, InMemoryObjectStore, InMemoryVectors}
import scholarchain.storage.neptune.{
  EdgeDef,
  EdgeRow,
  PropDef,
  PropType,
  PropValue,
  VertexDef,
  VertexRow
}
import scholarchain.storage.s3.{S3Area, S3Endpoints, S3Layout, S3ObjectStore}
import scholarchain.storage.testkit.TestKit.right
import scholarchain.storage.vectors.{S3VectorsSettings, S3VectorsStore}

/** A strict RFC 4180 reader of the bulk-load CSV, used ONLY by tests: it parses the produced files
  * back into model rows, so a test can compare them with the rows the writer was given.
  */
object CsvReader:
  /** Records of fields; a quoted field may hold commas, doubled quotes and line breaks. */
  def parse(text: String): Vector[Vector[String]] =
    val records = Vector.newBuilder[Vector[String]]
    var fields = Vector.empty[String]
    val field = StringBuilder()
    var quoted = false
    var i = 0
    while i < text.length do
      val c = text.charAt(i)
      if quoted then
        if c == '"' then
          if i + 1 < text.length && text.charAt(i + 1) == '"' then
            field.append('"')
            i += 1
          else quoted = false
        else field.append(c)
      else if c == '"' then
        require(field.isEmpty, "a quote inside an unquoted field")
        quoted = true
      else if c == ',' then
        fields = fields :+ field.toString
        field.clear()
      else if c == '\n' then
        records += (fields :+ field.toString)
        fields = Vector.empty
        field.clear()
      else field.append(c)
      i += 1
    require(!quoted, "unterminated quoted field")
    require(fields.isEmpty && field.isEmpty, "the last line is not terminated")
    records.result()

  def text(bytes: Array[Byte], gzip: Boolean): String =
    if gzip then new String(GZIPInputStream(ByteArrayInputStream(bytes)).readAllBytes(), UTF_8)
    else new String(bytes, UTF_8)

  private def props(defs: Vector[PropDef], values: Vector[String]): Map[String, PropValue] =
    defs
      .zip(values)
      .collect {
        case (d, v) if v.nonEmpty =>
          d.name -> (d.tpe match
            case PropType.STRING              => PropValue.Str(v)
            case PropType.INT | PropType.LONG => PropValue.Whole(v.toLong)
            case PropType.DOUBLE              => PropValue.Real(v.toDouble)
            case PropType.BOOL                =>
              require(v == "true" || v == "false", "a Bool is true or false")
              PropValue.Flag(v == "true"))
      }
      .toMap

  def vertices(d: VertexDef, text: String): Vector[VertexRow] =
    val records = parse(text)
    require(records.head == d.csvHeader, s"header of ${d.label}")
    records.tail.map { f =>
      require(f.size == d.csvHeader.size, "field count")
      VertexRow(f(0), f(1), props(d.props, f.drop(2)))
    }

  def edges(d: EdgeDef, text: String): Vector[EdgeRow] =
    val records = parse(text)
    require(records.head == d.csvHeader, s"header of ${d.label}")
    records.tail.map { f =>
      require(f.size == d.csvHeader.size, "field count")
      EdgeRow(f(0), f(3), f(1), f(2), props(d.props, f.drop(4)))
    }

/** An object store that fails chosen puts with an injected error and counts what it stored. */
final class FaultyObjectStore(inner: ObjectStore) extends ObjectStore:
  /** A put whose key matches fails while this is set. */
  var failPut: Option[ObjectKey => Boolean] = None
  var error: PortError = PortError.AccessDenied("injected")
  var created = 0
  var puts = 0

  def put(key: ObjectKey, bytes: Array[Byte], contentType: String, mode: PutMode) =
    puts += 1
    if failPut.exists(_(key)) then Left(error)
    else
      inner.put(key, bytes, contentType, mode).map { o =>
        if o == WriteOutcome.Created then created += 1
        o
      }
  def get(key: ObjectKey, maxBytes: Long) = inner.get(key, maxBytes)
  def head(key: ObjectKey) = inner.head(key)
  def list(bucket: String, prefix: String, limit: Int, continuation: Option[String]) =
    inner.list(bucket, prefix, limit, continuation)

final class FaultyMetrics(inner: ResearcherMetricCache) extends ResearcherMetricCache:
  var failNext = 0

  /** The n-th call (1-based, counted over the life of this object) fails once. */
  var failAt: Option[Int] = None
  private var calls = 0
  var written = 0
  def put(sourceExportRunId: RunId, rows: Vector[ResearcherMetricRow]) =
    calls += 1
    if failAt.contains(calls) then Left(PortError.AccessDenied("injected"))
    else if failNext > 0 then
      failNext -= 1
      Left(PortError.AccessDenied("injected"))
    else
      inner.put(sourceExportRunId, rows).map { r =>
        written += r.written
        r
      }
  def get(
      sourceExportRunId: RunId,
      researcherId: scholarchain.core.id.ResearcherId,
      windowKey: scholarchain.core.time.WindowKey
  ) =
    inner.get(sourceExportRunId, researcherId, windowKey)
  def getMany(
      sourceExportRunId: RunId,
      researcherIds: Vector[scholarchain.core.id.ResearcherId],
      windowKey: scholarchain.core.time.WindowKey
  ) =
    inner.getMany(sourceExportRunId, researcherIds, windowKey)

/** A vector writer that fails its next calls with `error` and records every batch size. */
final class FaultyVectorWriter(inner: VectorWriter) extends VectorWriter:
  var failNext = 0

  /** The n-th call (1-based, counted over the life of this object) fails once. */
  var failAt: Option[Int] = None
  private var calls = 0
  var error: PortError = PortError.Throttled("injected", None)
  val batches: mutable.Buffer[Int] = mutable.ArrayBuffer.empty
  var written = 0
  def put(index: VectorIndexKind, records: Vector[VectorRecord]) =
    calls += 1
    if failAt.contains(calls) then Left(error)
    else if failNext > 0 then
      failNext -= 1
      Left(error)
    else
      batches += records.size
      inner.put(index, records).map { r =>
        written += r.written
        r
      }

/** The stores of one test load and the loader over them. */
final class LoadBench(
    val objects: FaultyObjectStore,
    val stores: StateStores,
    val metrics: FaultyMetrics,
    val vectorStore: VectorStore,
    val vectorWriter: FaultyVectorWriter,
    val description: String
):
  val clock: SteppingClock = SteppingClock(TestKit.T0)
  val ticker: FakeTicker = FakeTicker()

  def targets(withVectors: Boolean): LoadTargets =
    LoadTargets(
      objects,
      LoadBench.layout,
      stores.runLedger,
      stores.artifacts,
      metrics,
      Option.when(withVectors)(VectorTarget(SyntheticVectors, vectorWriter, vectorStore)),
      description
    )

  def options(run: RunId): LoadOptions =
    LoadOptions(
      loadRunId = run,
      codeRevision = "0123456789abcdef0123456789abcdef01234567",
      treeState = "dirty",
      dryRun = true,
      sourceExportManifestUri = "memory://fixture-export/export-manifest.json"
    )

  def loader(
      run: RunId = Samples.loadRun,
      withVectors: Boolean = true,
      retry: Retry = Retry.none,
      change: LoadOptions => LoadOptions = identity
  ): Loader =
    Loader(targets(withVectors), change(options(run)), clock, ticker, retry)

  def key(area: S3Area, run: RunId, relative: String): ObjectKey =
    right(LoadBench.layout.runKey(area, run, relative))

  def bytes(area: S3Area, run: RunId, relative: String): Array[Byte] =
    right(objects.get(key(area, run, relative), 64L * 1024 * 1024)).get

  def keys(area: S3Area): Vector[String] =
    val loc = LoadBench.layout.location(area)
    right(objects.list(loc.bucket, loc.prefix, 1000, None)).refs.map(_.key.key)

object LoadBench:
  val Bucket = "sample-load"
  val VectorBucket = "sample-load-vectors"

  val layout: S3Layout =
    def at(prefix: String) = S3LocationConfig(Bucket, prefix)
    right(
      S3Layout.of(
        S3LayoutConfig(
          at(S3Prefixes.Raw),
          at(S3Prefixes.Curated),
          at(S3Prefixes.Graph),
          at(S3Prefixes.SemanticContext),
          at(S3Prefixes.Reports),
          at(S3Prefixes.Logs)
        )
      )
    )

  private val specs = VectorIndexKind.values.map(_ -> SyntheticVectors.spec).toMap

  /** In-memory fakes of every store; `items` is returned for counting. */
  def fakes(): (LoadBench, InMemoryItemStore, InMemoryVectors) =
    val items = InMemoryItemStore()
    val vectors = InMemoryVectors(specs, 50, Samples.loadRun, FakeTicker())
    val bench = over(InMemoryObjectStore(), items, vectors, vectors, "TEST: in-memory fakes")
    (bench, items, vectors)

  def over(
      objects: ObjectStore,
      items: ItemStore,
      vectorStore: VectorStore,
      vectorWriter: VectorWriter,
      description: String
  ): LoadBench =
    val stores =
      StateStores.over(items, DynamoBackend.Tables, SteppingClock(TestKit.T0), FakeTicker())
    LoadBench(
      FaultyObjectStore(objects),
      stores,
      FaultyMetrics(stores.metrics),
      vectorStore,
      FaultyVectorWriter(vectorWriter),
      description
    )

  /** The LIVE adapters over the in-process emulators (no socket, no AWS). */
  final case class Emulated(
      bench: LoadBench,
      s3: S3Emulator,
      dynamo: DynamoEmulator,
      vectors: S3VectorsEmulator,
      vectorStore: S3VectorsStore,
      objects: S3ObjectStore
  )

  def emulated(): Emulated =
    val s3 = S3Emulator()
    s3.createBucket(Bucket)
    val objects = S3ObjectStore(
      TestKit.http(s3, "s3", s3Mode = true),
      S3Endpoints(TestKit.Region, Some(s3.endpoint)),
      TestKit.quickRetry
    )
    val dynamo = DynamoBackend.emulator()
    val items = scholarchain.storage.dynamo.DynamoItemStore(
      scholarchain.storage.dynamo.DynamoClient(
        TestKit.http(dynamo, "dynamodb"),
        dynamo.endpoint,
        TestKit.quickRetry
      )
    )
    val vectors = S3VectorsEmulator()
    VectorIndexKind.values.foreach { k =>
      vectors.createIndex(VectorBucket, k.indexName, SyntheticVectors.Dimension, "cosine")
    }
    val vectorStore = S3VectorsStore(
      TestKit.http(vectors, "s3vectors"),
      vectors.endpoint,
      VectorBucket,
      specs,
      50,
      Samples.loadRun,
      TestKit.quickRetry,
      FakeTicker(),
      S3VectorsSettings()
    )
    Emulated(
      over(
        objects,
        items,
        vectorStore,
        vectorStore,
        "TEST: live adapters over in-process emulators"
      ),
      s3,
      dynamo,
      vectors,
      vectorStore,
      objects
    )

  def verify(
      built: BuiltExchange = LoadFixture.exchange,
      bounds: LoadBounds = LoadBounds.Default,
      ticker: Ticker = FakeTicker()
  ): VerifiedExchange =
    right(
      ExchangeReader.verify(
        built.source(),
        built.sourceManifestBytes,
        built.manifestSha256,
        bounds,
        ticker
      )
    )

/** In-process emulator of the Neptune bulk-loader endpoints for the request and reply shapes this
  * module uses: `POST /loader` (JSON; answers a load ID) and `GET /loader/<loadId>`. It loads
  * nothing. ASSUMPTIONS (not on the fact sheet): the reply envelope `{"status", "payload"}`.
  */
final class NeptuneLoaderEmulator(signed: Boolean = true) extends Emulator:
  val service = "neptune-db"
  val endpoint: URI = URI("https://neptune.emulator.test:8182")
  override def requireSigned: Boolean = signed

  val started: mutable.Buffer[ujson.Value] = mutable.ArrayBuffer.empty
  var statusReply: ujson.Value = ujson.Obj()
  val LoadId = "ef478d76-d9da-4d94-8ff1-08d9d4863aa5"

  private def err(status: Int, code: String): HttpOutcome =
    TestKit.json(
      status,
      ujson.Obj("code" -> code, "detailedMessage" -> s"emulator ${TestKit.SentinelToken}")
    )

  protected def unsigned: HttpOutcome = err(403, "AccessDeniedException")

  protected def handle(req: HttpRequest): HttpOutcome =
    val path = req.uri.getPath
    if req.method == "POST" && path == "/loader" then
      if !req.header("content-type").contains("application/json") then
        err(400, "BadRequestException")
      else
        val body = TestKit.bodyJson(req)
        val ok = Vector("source", "format", "iamRoleArn", "region").forall(body.obj.contains)
        if !ok then err(400, "BadRequestException")
        else
          started += body
          TestKit.json(
            200,
            ujson.Obj("status" -> "200 OK", "payload" -> ujson.Obj("loadId" -> LoadId))
          )
    else if req.method == "GET" && path == s"/loader/$LoadId" then TestKit.json(200, statusReply)
    else if req.method == "GET" && path.startsWith("/loader/") then
      err(404, "LoadNotFoundException")
    else err(400, "BadRequestException")
