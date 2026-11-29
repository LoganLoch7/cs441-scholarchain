package scholarchain.core

import java.nio.charset.StandardCharsets.UTF_8

import scala.io.Source

import scholarchain.core.Fixtures.*
import scholarchain.core.P6Fixtures.Entry
import scholarchain.core.enums.{DataScope, LoadCompression, MatchOutcome, RunStepStatus}
import scholarchain.core.enums.{SourceType, VectorDataType, VectorDistance}
import scholarchain.core.id.{Hashing, RunId, SessionId}
import scholarchain.core.json.Wire
import scholarchain.core.model.*
import scholarchain.core.port.{EmbeddingSpec, VectorKey, VectorMetadata, VectorRecord}
import scholarchain.core.provenance.Provenance

/** Synthetic Phase 7 fixtures. Every identifier, bucket and table name is invented for tests. The
  * only real artifact is the J5 export MANIFEST (metadata of an accepted Phase 6 run; no rows),
  * copied byte for byte into `exchange/j5-export-manifest-v2.json`.
  */
object P7Fixtures:
  def resourceBytes(path: String): Array[Byte] =
    val in = getClass.getClassLoader.getResourceAsStream(path)
    require(in != null, s"missing test resource $path")
    try in.readAllBytes()
    finally in.close()

  def golden(name: String): String =
    val src = Source.fromResource(s"wire/p7/$name.json")(using scala.io.Codec.UTF8)
    try src.mkString.stripSuffix("\n")
    finally src.close()

  /** The export run the synthetic rows come from (`sparkProvenance.runId`). */
  val exportRunId: RunId = runId
  val converterRunId: RunId = right(RunId.parse("run-7a1b2c3d-4e5f-4a6b-8c7d-0e1f2a3b4c5d"))
  val loadRunId: RunId = right(RunId.parse("run-9f8e7d6c-5b4a-4c3d-9e2f-1a0b9c8d7e6f"))

  val converterProvenance: Provenance = Provenance(
    SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(exportRunId),
    step = "spark.load-exchange",
    stepVersion = "load-exchange-converter-v1",
    runId = converterRunId
  )

  val loadProvenance: Provenance = Provenance(
    SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(converterRunId, exportRunId),
    step = "storage.load.dynamodb",
    stepVersion = "storage-loader-v1",
    runId = loadRunId
  )

  // ---- load exchange ----

  /** One canonical line per row, and the file facts of an uncompressed file holding them. */
  def lines[T](rows: Vector[T])(using scholarchain.core.json.RecordCodec[T]): Vector[String] =
    rows.map(r => Wire.encode(r).fold(f => throw AssertionError(f.toString), identity))

  def fileBytes(ls: Vector[String]): Array[Byte] = ls.map(_ + "\n").mkString.getBytes(UTF_8)

  def fileRef(path: String, ls: Vector[String]): LoadFileRef =
    val bytes = fileBytes(ls)
    LoadFileRef(
      path,
      bytes.length.toLong,
      Hashing.sha256Hex(bytes),
      ls.size.toLong,
      LoadCompression.NONE
    )

  def digestOf(ls: Vector[String]): String =
    right(LogicalContentDigestV2.of(ls.map(l => right(LogicalContentDigest.runIndependentLine(l)))))

  val researcherLines: Vector[String] = lines(Vector(P6Fixtures.researcherNode))
  val metricsLines: Vector[String] = lines(Vector(P6Fixtures.metrics))

  val researcherTable: LoadExchangeTable = LoadExchangeTable(
    tableName = "researcher_node",
    rowSchemaVersion = "researcher-node-v1",
    columns = ExportColumn.fromSchema(ResearcherNode.columns),
    pathOnlyColumns = Vector.empty,
    rowCount = 1,
    logicalContentDigestVersion = LogicalContentDigestV2.Version,
    logicalContentDigest = digestOf(researcherLines),
    files = Vector(fileRef("researcher_node/part-00000.jsonl", researcherLines))
  )

  /** A windowed table: the source lists the path-only `windowPartition` column last. */
  val metricsTable: LoadExchangeTable = LoadExchangeTable(
    tableName = "researcher_collaboration_metrics",
    rowSchemaVersion = "researcher-collaboration-metrics-v1",
    columns = ExportColumn.fromSchema(CollaborationMetrics.columns) :+
      ExportColumn("windowPartition", "STRING", nullable = false),
    pathOnlyColumns = Vector("windowPartition"),
    rowCount = 1,
    logicalContentDigestVersion = LogicalContentDigestV2.Version,
    logicalContentDigest = digestOf(metricsLines),
    files = Vector(fileRef("researcher_collaboration_metrics/part-00000.jsonl", metricsLines))
  )

  val exchangeManifest: LoadExchangeManifest = LoadExchangeManifest(
    runId = converterRunId,
    sourceExportRunId = exportRunId,
    sourceExportManifestSha256 = "c" * 64,
    sourceExportManifestSchemaVersion = "export-manifest-v2",
    scratchCandidate = true,
    dataScope = DataScope.SYNTHETIC_FIXTURE,
    rowEncoding = "wire-line-v1",
    tables = Vector(researcherTable, metricsTable),
    provenance = converterProvenance
  )

  val J5ManifestPath = "exchange/j5-export-manifest-v2.json"
  val J5ManifestSha256 = "059f0c5523d73a4ab2648f6861cdf852874497fce0f0ccd2c070bf42776c9350"
  lazy val j5Bytes: Array[Byte] = resourceBytes(J5ManifestPath)
  lazy val j5Export: ExportManifestV2 =
    Wire
      .decode[ExportManifestV2](String(j5Bytes, UTF_8).stripSuffix("\n"))
      .fold(f => throw AssertionError(f.toString), identity)

  /** The exchange table of a J5 source table with no rows converted yet (files left empty). */
  def exchangeTableOf(t: ExportTableV2): LoadExchangeTable = LoadExchangeTable(
    tableName = t.tableName,
    rowSchemaVersion = t.schemaVersion,
    columns = t.columns,
    pathOnlyColumns = if t.partitionKeysPathOnly then t.partitionKeys else Vector.empty,
    rowCount = t.rowCount,
    logicalContentDigestVersion = t.logicalContentDigestVersion,
    logicalContentDigest = t.logicalContentDigest,
    files = Vector.empty
  )

  // ---- operational records ----

  val ledgerEntry: RunLedgerEntry = RunLedgerEntry(
    runId = loadRunId,
    step = "storage.load.dynamodb",
    attempt = 1,
    loadKey = "researcher_collaboration_metrics",
    contentHash = "sha256:" + "d" * 64,
    status = RunStepStatus.SUCCEEDED,
    counts = Map("rowsLoaded" -> 1L, "rowsSkipped" -> 0L),
    retries = 0,
    failures = Vector.empty,
    version = 2,
    provenance = loadProvenance
  )

  val artifact: ArtifactRecord = ArtifactRecord(
    runId = converterRunId,
    s3Uri = "s3://fixture-graph/graph/exchange/load-exchange-manifest.json",
    sha256Hex = "e" * 64,
    sizeBytes = 2048,
    schemaVersion = "load-exchange-manifest-v1",
    sourceRunId = Some(exportRunId),
    kind = "load-exchange-manifest"
  )

  val T0 = 1795996800L

  val entityLink: EntityLinkEntry = EntityLinkEntry(
    graphRunId = loadRunId,
    nameKey = "ada example",
    candidates = Vector(
      EntityLinkCandidate(P6Fixtures.researcherA, "Ada Example", MatchOutcome.CONFLICT, 0.62)
    ),
    truncated = false,
    templateId = "graph.researchers-by-name.v1",
    resolvedAtEpochSeconds = T0,
    expiresAtEpochSeconds = T0 + 3600
  )

  val sessionId: SessionId = right(SessionId.parse("ses-2b3c4d5e-6f70-4a1b-8c2d-3e4f5a6b7c8d"))

  val session: QuerySession = QuerySession(
    sessionId = sessionId,
    version = 2,
    graphRunId = loadRunId,
    turns = Vector(
      SessionTurn(S2Fixtures.ref("qry:fixture-1"), Some(S2Fixtures.ref("bundle:fixture-1")), T0),
      SessionTurn(S2Fixtures.ref("qry:fixture-2"), None, T0 + 30)
    ),
    createdAtEpochSeconds = T0,
    updatedAtEpochSeconds = T0 + 30,
    expiresAtEpochSeconds = T0 + 1830
  )

  val entries: Vector[Entry[?]] = Vector(
    Entry("load-exchange-manifest-v1", exchangeManifest),
    Entry("run-ledger-entry-v1", ledgerEntry),
    Entry("artifact-record-v1", artifact),
    Entry("entity-link-entry-v1", entityLink),
    Entry("query-session-v1", session)
  )

  // ---- vectors ----

  val spec: EmbeddingSpec = EmbeddingSpec(
    modelId = "fixture-embed",
    dimension = 4,
    dataType = VectorDataType.FLOAT32,
    distance = VectorDistance.COSINE,
    normalized = true,
    specVersion = "embedding-spec-fixture-1"
  )

  val vectorKey: VectorKey = VectorKey.fromChunk(P6Fixtures.summary.chunkId)

  val vectorMetadata: VectorMetadata = VectorMetadata(
    subjectId = P6Fixtures.summary.subjectId,
    documentType = P6Fixtures.summary.documentType.token,
    researcherIds = Vector(P6Fixtures.researcherA),
    windowKey = Some(P6Fixtures.key),
    windowStartYear = Some(2015),
    windowEndYear = Some(2026),
    topicIds = Vector.empty,
    institutionIds = Vector(S2Fixtures.ref("institution:ror:05dxps055")),
    communityId = Some(P6Fixtures.communityId),
    sourceDataset = "fixture-snapshot-1",
    sourceVersion = "collab-metrics-v1",
    dataScope = DataScope.SYNTHETIC_FIXTURE,
    textS3Uri = "s3://fixture-rag/semantic-context/texts/chunk-0001.txt",
    textHash = P6Fixtures.summary.textHash,
    embeddingModel = spec.modelLabel,
    runId = loadRunId
  )

  val vectorRecord: VectorRecord =
    VectorRecord(vectorKey, Vector(0.5f, 0.5f, 0.5f, 0.5f), vectorMetadata)
