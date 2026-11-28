package scholarchain.core

import scala.io.Source

import scholarchain.core.Fixtures.{orcidResearcher, right, runId}
import scholarchain.core.P6Fixtures.*
import scholarchain.core.enums.*
import scholarchain.core.id.*
import scholarchain.core.model.*

/** Synthetic SPEC-P6-SCALE-V2 fixtures and their goldens under wire/p6-scale and schema/p6-scale
  * (the frozen wire/v1 and schema/v1 sets are untouched).
  */
object ScaleFixtures:
  def golden(name: String): String =
    val src = Source.fromResource(s"wire/p6-scale/$name.json")(using scala.io.Codec.UTF8)
    try src.mkString.stripSuffix("\n")
    finally src.close()

  def frozenSchema(name: String): String =
    val src = Source.fromResource(s"schema/p6-scale/$name.txt")(using scala.io.Codec.UTF8)
    try src.mkString.stripSuffix("\n")
    finally src.close()

  val violationV2: IntegrityViolationV2 = IntegrityViolationV2(
    code = IntegrityViolationCode.DANGLING_ENDPOINT,
    cause = IntegrityCause.INVARIANTS_DANGLING_REFERENCE,
    scope = Some("authored_edge.workId"),
    subjectId = Some(ref(workId2.value)),
    count = 2,
    detail = "authored_edge.workId references a row absent from work_node.workId",
    provenance = sparkProvenance
  )

  /** SHA-256 of the three bytes "abc" (FIPS 180-2 example). */
  val abcSha: String = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
  val emptySha: String = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
  val dataPath = "coauthored_with_edge/windowPartition=all/part-00000-c000.zstd.parquet"

  val crcCrossCheck: NativeChecksum = NativeChecksum(
    NativeChecksumAlgorithm.CRC64NVME,
    NativeChecksumType.FULL_OBJECT,
    "AAAAAAAAAAA=",
    None,
    NativeChecksumSource.S3_HEAD_OBJECT,
    None
  )

  val fileChecksum: FileChecksum = FileChecksum(
    path = dataPath,
    tableName = "coauthored_with_edge",
    partitionValues = Vector(ExportPartitionValue("windowKey", key.value)),
    rowCount = 7,
    sizeBytes = 3,
    sha256 = abcSha,
    algorithm = FileChecksumAlgorithm.SHA256_FILE_BYTES,
    computedBy = ChecksumComputation.EXECUTOR_STREAM,
    nativeCrossCheck = Some(crcCrossCheck),
    provenance = sparkProvenance
  )

  val fileSet1: String = right(FileSetSha256.of(Vector(FileChecksum.entry(fileChecksum))))
  val fileSet0: String = right(FileSetSha256.of(Vector.empty))

  val exportTableV2: ExportTableV2 = ExportTableV2(
    tableName = exportTable.tableName,
    schemaVersion = exportTable.schemaVersion,
    outputKind = exportTable.outputKind,
    format = exportTable.format,
    columns = exportTable.columns,
    partitionKeys = exportTable.partitionKeys,
    partitionKeysPathOnly = exportTable.partitionKeysPathOnly,
    keyColumns = exportTable.keyColumns,
    partitions = Vector(
      ExportPartitionV2(Vector(ExportPartitionValue("windowKey", key.value)), 7, 1, fileSet1)
    ),
    rowCount = 7,
    fileCount = 1,
    fileSetDigest = fileSet1,
    logicalContentDigestVersion = LogicalContentDigestV2.Version,
    logicalContentDigest = hexB,
    intendedConsumers = exportTable.intendedConsumers
  )

  val topicTableV2: ExportTableV2 = exportTableV2.copy(
    tableName = topicTable.tableName,
    schemaVersion = topicTable.schemaVersion,
    columns = topicTable.columns,
    partitionKeys = Vector.empty,
    partitionKeysPathOnly = false,
    keyColumns = topicTable.keyColumns,
    partitions = Vector.empty,
    rowCount = 0,
    fileCount = 0,
    fileSetDigest = fileSet0,
    emptyReason = topicTable.emptyReason,
    intendedConsumers = Vector.empty
  )

  val checksumFile: ChecksumFileRef = ChecksumFileRef(
    "_checksums/part-00000.jsonl",
    512,
    "c" * 64,
    ChecksumComputation.DRIVER_BOUNDED,
    1
  )

  val manifestV2: ExportManifestV2 = ExportManifestV2(
    runId = runId,
    scratchCandidate = true,
    dataScope = DataScope.SYNTHETIC_FIXTURE,
    layout = exportManifest.layout,
    windows = exportManifest.windows,
    tables = Vector(exportTableV2, topicTableV2),
    checksumFiles = Vector(checksumFile),
    checksumEntryCount = 1,
    conventions = exportManifest.conventions,
    provenance = sparkProvenance
  )

  val edgeFrom: StableRef = ref(orcidResearcher.value)
  val edgeTo: StableRef = ref("institution:ror:05dxps055")
  val edgePolicy = "enrichment-v1"
  val edgeV2Id: GraphEdgeIdV2 =
    GraphEdgeIdV2.of(EdgeClass.AFFILIATED_WITH, edgeFrom, edgeTo, edgePolicy, None)
  val evidence: Vector[StableRef] = Vector(ref("orcid-person:p1"), ref("orcid-person:p2"))

  val edgeV2: GraphEdgeV2 = GraphEdgeV2(
    edgeId = edgeV2Id,
    fromId = edgeFrom,
    edgeType = EdgeClass.AFFILIATED_WITH,
    toId = edgeTo,
    properties = Map(
      "assertionBasis" -> "ORCID_EMPLOYMENT_RECORD",
      "temporalScope" -> "NOT_PUBLICATION_TIME"
    ),
    policyVersion = edgePolicy,
    evidenceCount = 2,
    representativeLimit = GraphEdgeV2.DefaultRepresentativeLimit,
    representativeEvidenceIds = evidence,
    evidenceSetDigest = right(GraphEdgeV2.evidenceSetDigest(evidence)),
    evidenceRef = GraphEdgeV2.evidenceRefFor(edgeV2Id),
    provenance = sparkProvenance
  )

  val evidenceRow: GraphEdgeEvidence =
    GraphEdgeEvidence(edgeV2Id, EdgeClass.AFFILIATED_WITH, None, evidence.head, sparkProvenance)

  val entries: Vector[Entry[?]] = Vector(
    Entry("graph-integrity-violation-v2", violationV2),
    Entry("file-checksum-v1", fileChecksum),
    Entry("export-manifest-v2", manifestV2),
    Entry("graph-edge-v2", edgeV2),
    Entry("graph-edge-evidence-v1", evidenceRow)
  )
