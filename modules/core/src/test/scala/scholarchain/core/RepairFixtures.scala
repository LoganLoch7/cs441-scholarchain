package scholarchain.core

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.Fixtures.{right, runId}
import scholarchain.core.P6Fixtures.{Entry, researcherA, sparkProvenance, spec}
import scholarchain.core.enums.*
import scholarchain.core.id.*
import scholarchain.core.json.Wire
import scholarchain.core.model.*
import scholarchain.core.model.ConsumerHandoffManifest.TableDeclaration
import scholarchain.core.provenance.Provenance

/** Phase 6 repair-01 fixtures (jobs 4, 9 and 11) and their goldens under wire/p6-repair01 and
  * schema/p6-repair01. Every identifier is invented, except the real J2 export manifest
  * (`handoff/j2-export-manifest-v2.json`, a byte-exact copy of the archived EMR job-2 export
  * manifest, SHA-256 [[J2ManifestSha256]], used read-only as an input).
  */
object RepairFixtures:
  def resourceBytes(path: String): Array[Byte] =
    val in = getClass.getResourceAsStream("/" + path)
    if in == null then throw AssertionError(s"missing test resource $path")
    try in.readAllBytes()
    finally in.close()

  def resource(path: String): String = String(resourceBytes(path), UTF_8).stripSuffix("\n")
  def golden(name: String): String = resource(s"wire/p6-repair01/$name.json")
  def frozenSchema(name: String): String = resource(s"schema/p6-repair01/$name.txt")

  // ------------------------------------------------------------------ hand fixture F3

  val w2020: scholarchain.core.time.WindowSpec = spec(2020, 2020, "2020")
  val w2021: scholarchain.core.time.WindowSpec = spec(2021, 2021, "2021")
  val earlierKey: scholarchain.core.time.WindowKey = w2020.windowKey
  val laterKey: scholarchain.core.time.WindowKey = w2021.windowKey

  private def r(i: Int): String = s"r$i"
  private def blocks(groups: (String, Seq[Int])*): Map[String, String] =
    groups.flatMap((block, members) => members.map(i => r(i) -> block)).toMap

  /** F3: W1 = 2020 components {r1..r6}, {r7}; W2 = 2021 components {r1,r2,r3}, {r4,r5,r6,r8}. */
  val componentsEarlier: Map[String, String] = blocks("cE1" -> (1 to 6), "cE7" -> Seq(7))
  val componentsLater: Map[String, String] = blocks("cL1" -> Seq(1, 2, 3), "cL4" -> Seq(4, 5, 6, 8))

  /** F3 injected communities: CA = {r1,r2,r3}, CB = {r4,r5,r6}, CC = {r7}; DA = {r1,r2,r3}, DB =
    * {r4,r5,r6,r8}.
    */
  val communitiesEarlier: Map[String, String] =
    blocks("CA" -> Seq(1, 2, 3), "CB" -> Seq(4, 5, 6), "CC" -> Seq(7))
  val communitiesLater: Map[String, String] = blocks("DA" -> Seq(1, 2, 3), "DB" -> Seq(4, 5, 6, 8))

  val structureProvenance: Provenance =
    sparkProvenance.copy(step = "spark.structure", supportRef = None)

  val componentSummaryEarlier: ComponentWindowSummary = ComponentWindowSummary(
    windowKey = earlierKey,
    researcherCount = 7,
    componentStatus = ConvergenceStatus.CONVERGED,
    componentCount = Some(2),
    largestComponentSize = Some(6),
    largestComponentCount = Some(1),
    singletonResearcherCount = Some(1),
    largestComponentFraction = Some(6.0 / 7.0),
    algorithmVersion = "min-label-v1",
    graphCompleteness = GraphCompleteness.COMPLETE,
    provenance = structureProvenance
  )

  /** Researcher r1 of F3 (stored under the invented researcherA ID). */
  val researcherChange: ResearcherStructureChange = ResearcherStructureChange(
    researcherId = researcherA,
    earlierWindowKey = earlierKey,
    laterWindowKey = laterKey,
    componentSize = CountChange(Some(6), Some(3), Some(-3)),
    inLargestComponentEarlier = Some(true),
    inLargestComponentLater = Some(false),
    componentPeers = Some(PeerOverlap(5, 2, 2, Some(0.4), Some(0.4))),
    communityPeers = Some(PeerOverlap(2, 2, 2, Some(1.0), Some(1.0))),
    crossCommunityDegree = CountChange(Some(1), Some(0), Some(-1)),
    neighbouringCommunities = CountChange(Some(1), Some(0), Some(-1)),
    participationCoefficient = ValueChange(Some(4.0 / 9.0), Some(0.0), Some(0.0 - 4.0 / 9.0)),
    coreness = CountChange(Some(2), Some(2), Some(0)),
    comparable = true,
    limitations = Vector.empty,
    dataScope = DataScope.SYNTHETIC_FIXTURE,
    metricVersion = "structure-change-v1",
    provenance = structureProvenance
  )

  val partitionComparison: WindowPartitionComparison = WindowPartitionComparison(
    earlierWindowKey = earlierKey,
    laterWindowKey = laterKey,
    researchersEarlier = 7,
    researchersLater = 7,
    researchersInBoth = 6,
    researchersEntered = 1,
    researchersLeft = 1,
    largestComponent = Some(LargestComponentFlows(3, 0, 3)),
    componentPairs = Some(PairOverlap(15, 6, 6, Some(0.4), Some(0.4), Some(0.0))),
    communityPairs = Some(PairOverlap(6, 6, 6, Some(1.0), Some(1.0), Some(1.0))),
    comparable = true,
    limitations = Vector.empty,
    dataScope = DataScope.SYNTHETIC_FIXTURE,
    metricVersion = "partition-comparison-v1",
    provenance = structureProvenance
  )

  // ------------------------------------------------------------------ synthetic export (job 11)

  private def consumers(cs: ConsumerTarget*): Vector[IntendedConsumer] =
    cs.toVector.map(c =>
      IntendedConsumer(c, ConsumerFormatStatus.NOT_CONVERTED, ConsumerVerificationStatus.UNVERIFIED)
    )

  private def fileSet(path: String, size: Long, shaChar: Char): String =
    right(FileSetSha256.of(Vector(FileSetSha256.Entry(path, size, shaChar.toString * 64))))

  private val emptySet: String = right(FileSetSha256.of(Vector.empty))
  private val windowPartition = ExportColumn("windowPartition", "STRING", nullable = false)
  private def digest(c: Char): String = "sha256:" + c.toString * 64

  private def table(
      name: String,
      schemaVersion: String,
      columns: Vector[ExportColumn],
      keys: Vector[ExportKeyColumn],
      rows: Long,
      windowed: Boolean,
      cs: Vector[IntendedConsumer],
      shaChar: Char
  ): ExportTableV2 =
    val values =
      if windowed then Vector(ExportPartitionValue("windowPartition", earlierKey.value))
      else Vector.empty
    val dir = if windowed then s"$name/windowPartition=window%3A2020/" else s"$name/"
    val files = if rows == 0 then 0L else 1L
    val path = s"${dir}part-00000.zstd.parquet"
    val set = if rows == 0 then emptySet else fileSet(path, 100, shaChar)
    val partitions =
      if rows == 0 then Vector.empty else Vector(ExportPartitionV2(values, rows, files, set))
    ExportTableV2(
      tableName = name,
      schemaVersion = schemaVersion,
      outputKind = OutputKind.ANALYTICAL_PARQUET,
      format = "parquet",
      columns = if windowed then columns :+ windowPartition else columns,
      partitionKeys = if windowed then Vector("windowPartition") else Vector.empty,
      partitionKeysPathOnly = windowed,
      keyColumns = keys,
      partitions = partitions,
      rowCount = rows,
      fileCount = files,
      fileSetDigest = set,
      logicalContentDigestVersion = LogicalContentDigestV2.Version,
      logicalContentDigest = digest(shaChar),
      emptyReason = Option.when(rows == 0)("computed: the fixture window has no rows"),
      intendedConsumers = cs
    )

  private def pk(c: String, l: String) = ExportKeyColumn(c, KeyRole.PRIMARY_ID, l)
  private def fk(c: String, l: String) = ExportKeyColumn(c, KeyRole.FOREIGN_KEY, l)

  private val Convention0 =
    "COAUTHORED_WITH is undirected: stored once per (pair, window) with researcherA < researcherB"
  private val Convention1 =
    "windowPartition is a path-only duplicate of windowKey; consumers use the in-file windowKey"
  private val Convention2 =
    "DEVIATION: coauthored_with carries representativeWorkIds; Phase 7 MUST flatten or drop it"

  val syntheticExport: ExportManifestV2 =
    import ConsumerTarget.*
    val tables = Vector(
      table(
        "window_definition",
        "window-definition-v1",
        ExportColumn.fromSchema(WindowDefinition.columns),
        Vector.empty,
        1,
        windowed = false,
        consumers(S3_ANALYTICS),
        'a'
      ),
      table(
        "researcher_node",
        "researcher-node-v1",
        ExportColumn.fromSchema(ResearcherNode.columns),
        Vector(pk("researcherId", "Researcher")),
        2,
        windowed = false,
        consumers(NEPTUNE, S3_ANALYTICS),
        'b'
      ),
      table(
        "coauthored_with",
        "coauthored-with-edge-v1",
        ExportColumn.fromSchema(CoauthoredWithEdge.columns),
        Vector(
          pk("edgeId", "COAUTHORED_WITH"),
          fk("windowKey", "window_definition"),
          fk("researcherA", "Researcher"),
          fk("researcherB", "Researcher")
        ),
        1,
        windowed = true,
        consumers(NEPTUNE, S3_ANALYTICS),
        'c'
      ),
      table(
        "k_core",
        "k-core-v1",
        ExportColumn.fromSchema(KCore.columns),
        Vector(fk("windowKey", "window_definition"), fk("researcherId", "researcher_node")),
        0,
        windowed = true,
        consumers(DYNAMODB, S3_ANALYTICS),
        'd'
      ),
      table(
        "semantic_summary",
        "semantic-summary-v1",
        ExportColumn.fromSchema(SemanticSummary.columns),
        Vector(pk("chunkId", "TextChunk"), fk("subjectId", "any")),
        2,
        windowed = false,
        consumers(S3_VECTORS, S3_ANALYTICS),
        'e'
      ),
      table(
        "mention_decision_link",
        "mention-decision-link-v1",
        ExportColumn.fromSchema(MentionDecisionLink.columns),
        Vector(fk("researcherId", "researcher_node"), fk("matchDecisionId", "MatchDecision")),
        3,
        windowed = false,
        consumers(S3_ANALYTICS),
        'f'
      )
    )
    val fileCount = tables.map(_.fileCount).sum
    ExportManifestV2(
      runId = runId,
      scratchCandidate = true,
      dataScope = DataScope.SYNTHETIC_FIXTURE,
      layout = "run_id=<runId>/<table>/[windowPartition=<escaped windowKey>/]part-*.zstd.parquet",
      windows = Vector(ExportWindow(w2020, 10, 8, 2, 0)),
      tables = tables,
      checksumFiles = Vector(
        ChecksumFileRef(
          "_checksums/part-00000-fixture-c000.txt",
          4096,
          "9" * 64,
          ChecksumComputation.EXECUTOR_STREAM,
          fileCount
        )
      ),
      checksumEntryCount = fileCount,
      conventions = Vector(Convention0, Convention1, Convention2),
      provenance = sparkProvenance.copy(step = "spark.export", supportRef = None)
    )

  private val syntheticExportLine: String =
    Wire.encode(syntheticExport).fold(f => throw AssertionError(f), identity)

  /** SHA-256 of the canonical encoding of [[syntheticExport]] (stands in for read-back bytes). */
  val syntheticExportSha256: String = Hashing.sha256Hex(syntheticExportLine.getBytes(UTF_8))

  val handoffRunId: RunId = right(RunId.parse("run-5d1e0c3a-7b2f-4e8d-9a6c-1f2e3d4c5b6a"))

  def handoffProvenance(exportRun: RunId): Provenance = Provenance(
    SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(exportRun),
    step = "spark.consumer-handoff",
    stepVersion = "0.1.0",
    runId = handoffRunId
  )

  // ------------------------------------------------------------------ table-spec declarations

  private def req(
      id: String,
      text: String,
      basis: RequirementBasis,
      action: RequirementAction,
      columns: Vector[String] = Vector.empty,
      phase: Int = 7
  ) = HandoffRequirement(id, text, phase, basis, action, columns)

  private def declared(column: String, label: String, resolution: ForeignKeyResolution) =
    HandoffForeignKey(
      column,
      label,
      resolution,
      cases = Vector.empty,
      candidateTables = Vector.empty,
      basis = DesignationBasis.DECLARED_BY_TABLE_SPEC
    )

  private def polymorphic(column: String, label: String, by: String, cases: (String, String)*) =
    val base = declared(column, label, ForeignKeyResolution.POLYMORPHIC)
    base.copy(discriminatorColumn = Some(by), cases = cases.toVector.map(PolymorphicCase(_, _)))

  /** The declared (not derivable) foreign keys of the Phase 6 table specs, by table. */
  val declaredForeignKeys: Map[String, Map[String, HandoffForeignKey]] =
    import ForeignKeyResolution.*
    val membership = "source-ref-membership-v1 (ER projection input)"
    Map(
      "authored_edge" -> Map(
        "fromId" -> polymorphic(
          "fromId",
          "Researcher|AuthorMention",
          "resolution",
          "RESOLVED" -> "researcher_node",
          "UNRESOLVED" -> "author_mention_node"
        )
      ),
      "semantic_summary" -> Map(
        "subjectId" -> polymorphic(
          "subjectId",
          "any",
          "documentType",
          "RESEARCHER_PROFILE" -> "researcher_node",
          "WORK_SUMMARY" -> "work_node",
          "COMPONENT_PROFILE" -> "component_summary",
          "COMMUNITY_PROFILE" -> "community",
          "PATH_EXPLANATION" -> "path_evidence"
        )
      ),
      "integrity_violation" -> Map("subjectId" -> declared("subjectId", "any", POLYMORPHIC)),
      "mention_decision_link" -> Map(
        "matchDecisionId" -> declared("matchDecisionId", "MatchDecision", EXTERNAL)
      ),
      "affiliated_with_evidence" -> Map(
        "evidenceId" -> declared("evidenceId", "ORCID person record", EXTERNAL)
      ),
      "has_topic_evidence" -> Map(
        "evidenceId" -> declared("evidenceId", "topic assignment source record", EXTERNAL)
      ),
      "authorship_affiliation" -> Map(
        "workLinkId" -> declared("workLinkId", "work-link-v1 (ER projection input)", EXTERNAL),
        "membershipId" -> declared("membershipId", membership, EXTERNAL)
      )
    )

  type Element = (NeptuneElement, Option[String], Option[String], Option[EdgeDirection])

  /** NEPTUNE element declarations: (element, from, to, direction). */
  val neptuneElements: Map[String, Element] =
    import EdgeDirection.*
    import NeptuneElement.*
    val vertex = (VERTEX, None, None, None)
    Map(
      "researcher_node" -> vertex,
      "work_node" -> vertex,
      "author_mention_node" -> vertex,
      "venue" -> vertex,
      "institution" -> vertex,
      "topic" -> vertex,
      "authored_edge" -> (EDGE, Some("fromId"), Some("workId"), Some(DIRECTED)),
      "coauthored_with" -> (EDGE, Some("researcherA"), Some("researcherB"), Some(UNDIRECTED)),
      "affiliated_with" -> (EDGE, Some("fromId"), Some("toId"), Some(DIRECTED)),
      "has_topic" -> (EDGE, Some("fromId"), Some("toId"), Some(DIRECTED))
    )

  private def tableRequirements(t: ExportTableV2, c: ConsumerTarget): Vector[HandoffRequirement] =
    import RequirementAction.*
    import RequirementBasis.*
    val names = t.columns.map(_.name)
    val deviations = ConsumerHandoffManifest.DeclaredDeviationColumns.filter(names.contains)
    val nested = t.columns
      .filterNot(col => ConsumerHandoffManifest.isScalar(col.logicalType))
      .map(_.name)
      .filterNot(deviations.contains)
    val pathOnly = if t.partitionKeysPathOnly then t.partitionKeys else Vector.empty
    val flatten = Option.when(deviations.nonEmpty && c != ConsumerTarget.S3_VECTORS)(
      req(
        "DEV1",
        "flatten or drop the declared-deviation columns (bounded arrays, properties map)",
        DECLARED_DEVIATION,
        FLATTEN_OR_DROP_COLUMNS,
        deviations
      )
    )
    val nestedReq = Option.when(nested.nonEmpty && c == ConsumerTarget.NEPTUNE)(
      req(
        "N5",
        "flatten or drop the nested provenance STRUCT and ARRAY<STRUCT> columns",
        OPEN_DESIGN_DECISION,
        FLATTEN_OR_DROP_COLUMNS,
        nested
      )
    )
    val drop = Option.when(pathOnly.nonEmpty && c != ConsumerTarget.S3_ANALYTICS)(
      req(
        "PATH1",
        "drop the path-only windowPartition column; use the in-file windowKey",
        DECLARED_DEVIATION,
        DROP_PATH_ONLY_COLUMNS,
        pathOnly
      )
    )
    (flatten ++ nestedReq ++ drop).toVector

  private def designation(
      t: ExportTableV2,
      c: ConsumerTarget
  ): (Option[NeptuneDesignation], Option[DynamoDbDesignation], Option[S3VectorsDesignation]) =
    val primary = t.keyColumns.find(_.role == KeyRole.PRIMARY_ID)
    c match
      case ConsumerTarget.NEPTUNE =>
        val (element, from, to, direction) = neptuneElements(t.tableName)
        val n = NeptuneDesignation(
          element = element,
          idColumn = primary.get.column,
          sourceLabel = primary.get.targetLabel,
          fromColumn = from,
          toColumn = to,
          direction = direction,
          idBasis = DesignationBasis.DERIVED_FROM_KEY_COLUMNS,
          elementBasis = DesignationBasis.DECLARED_BY_TABLE_SPEC,
          labelAndPropertyMapping = DesignationBasis.OPEN_PHASE7
        )
        (Some(n), None, None)
      case ConsumerTarget.DYNAMODB =>
        val d = DynamoDbDesignation(
          candidateIdentityColumns = Vector("researcherId", "windowKey"),
          uniqueness = IdentityUniqueness.NOT_ASSERTED,
          identityBasis = DesignationBasis.DERIVED_FROM_KEY_COLUMNS,
          keySchema = DesignationBasis.OPEN_PHASE7
        )
        (None, Some(d), None)
      case ConsumerTarget.S3_VECTORS =>
        val v = S3VectorsDesignation(
          vectorKeyColumn = "chunkId",
          textColumn = "text",
          textHashColumn = "textHash",
          subjectColumn = "subjectId",
          candidateMetadataColumns = Vector(
            "subjectId",
            "documentType",
            "windowKey",
            "sourceVersion",
            "generatorVersion",
            "templateVersion",
            "dataScope",
            "provenance.runId"
          ),
          vectorKeyBasis = DesignationBasis.DERIVED_FROM_KEY_COLUMNS,
          contentBasis = DesignationBasis.DECLARED_BY_TABLE_SPEC,
          embedding = DesignationBasis.OPEN_PHASE8
        )
        (None, None, Some(v))
      case _ => (None, None, None)

  /** Declarations of every member table of `c` in `export` (Phase 6 table specs). */
  def declarationsFor(
      source: ExportManifestV2,
      c: ConsumerTarget
  ): Map[String, TableDeclaration] =
    val exported = source.tables.map(_.tableName).toSet
    def keep(f: HandoffForeignKey) = f.copy(cases = f.cases.filter(k => exported(k.targetTable)))
    def declare(t: ExportTableV2): TableDeclaration =
      val names = t.columns.map(_.name)
      val (n, d, v) = designation(t, c)
      val declaredKeys = declaredForeignKeys.getOrElse(t.tableName, Map.empty)
      val keys = declaredKeys.filter((col, _) => t.keyColumns.exists(_.column == col))
      val windowed = t.partitionKeysPathOnly && names.contains("windowKey")
      val inFile = if windowed then t.partitionKeys.map(_ -> "windowKey").toMap else Map.empty
      TableDeclaration(
        foreignKeys = keys.map((col, f) => col -> keep(f)),
        inFileColumns = inFile,
        neptune = n,
        dynamoDb = d,
        s3Vectors = v,
        remainingRequirements = tableRequirements(t, c)
      )
    ConsumerHandoffManifest.memberTables(source, c).map(t => t.tableName -> declare(t)).toMap

  /** Consumer-wide requirements (storage-engineer consultation, repair-01; service facts are
    * UNVERIFIED).
    */
  def consumerRequirements(c: ConsumerTarget): Vector[HandoffRequirement] =
    import RequirementAction.*
    import RequirementBasis.*
    val unverified = SERVICE_FORMAT_UNVERIFIED
    val open = OPEN_DESIGN_DECISION
    c match
      case ConsumerTarget.NEPTUNE =>
        Vector(
          req("N1", "convert Parquet to a bulk-loader CSV format", unverified, CONVERT_FORMAT),
          req("N2", "choose vertex and edge labels", open, DESIGN_DECISION),
          req("N7", "decide how undirected COAUTHORED_WITH edges load", open, DESIGN_DECISION),
          req(
            "N11",
            "PUBLISHED_IN, RESOLVES_TO, DERIVED_FROM and SUPPORTED_BY are not exported as " +
              "edge tables; no IDs are invented",
            open,
            DESIGN_DECISION
          )
        )
      case ConsumerTarget.DYNAMODB =>
        Vector(
          req(
            "D1",
            "build items; import-from-S3 formats are unverified",
            unverified,
            CONVERT_FORMAT
          ),
          req("D2", "design partition and sort keys per access pattern", open, DESIGN_DECISION)
        )
      case ConsumerTarget.S3_VECTORS =>
        Vector(
          req(
            "V1",
            "compute embeddings; no model exists in Phase 6",
            open,
            DESIGN_DECISION,
            phase = 8
          ),
          req("V4", "check vector metadata and key limits", unverified, DESIGN_DECISION)
        )
      case _ =>
        Vector(req("S1", "no Glue or Athena table definitions exist", open, DESIGN_DECISION))

  def assembleFor(
      source: ExportManifestV2,
      sha: String,
      c: ConsumerTarget
  ): Either[Vector[scholarchain.core.validation.ValidationFinding], ConsumerHandoffManifest] =
    ConsumerHandoffManifest.assemble(
      source,
      sha,
      "export-manifest.json",
      c,
      "zstd",
      Vector(0),
      declarationsFor(source, c),
      consumerRequirements(c),
      handoffProvenance(source.runId)
    )

  def build(source: ExportManifestV2, sha: String, c: ConsumerTarget): ConsumerHandoffManifest =
    assembleFor(source, sha, c).fold(f => throw AssertionError(f.mkString("\n")), identity)

  val syntheticNeptune: ConsumerHandoffManifest =
    build(syntheticExport, syntheticExportSha256, ConsumerTarget.NEPTUNE)

  // ------------------------------------------------------------------ the real J2 export

  val J2ManifestPath = "handoff/j2-export-manifest-v2.json"
  val J2ManifestSha256 = "2b6e88f086a6c48f01b57739182de7c57563b52f568b7ce704835b92a5c2323c"

  lazy val j2Bytes: Array[Byte] = resourceBytes(J2ManifestPath)
  lazy val j2Export: ExportManifestV2 =
    val line = String(j2Bytes, UTF_8).stripSuffix("\n")
    Wire.decode[ExportManifestV2](line).fold(f => throw AssertionError(f.mkString("\n")), identity)

  val entries: Vector[Entry[?]] = Vector(
    Entry("component-window-summary-v1", componentSummaryEarlier),
    Entry("researcher-structure-change-v1", researcherChange),
    Entry("window-partition-comparison-v1", partitionComparison),
    Entry("consumer-handoff-manifest-v1", syntheticNeptune)
  )
