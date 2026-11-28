package scholarchain.spark.output

import org.apache.spark.sql.types.StructType

import scholarchain.core.enums.{ConsumerTarget, KeyRole}
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.*
import scholarchain.core.schema.ColumnSchema
import scholarchain.spark.schema.{EnrichmentSchemas, SparkSchemas}

/** Validation of one output row by its core codec: the row's JSON is decoded with `Wire.decode`
  * (every REJECT rule of the record applies), re-encoded canonically and reduced to the
  * run-independent line of [[LogicalContentDigest.runIndependentLine]] (the canonical row encoding
  * shared by logical-content-v1 and v2; new runs digest it with logical-content-v2). Left = the
  * reason.
  */
trait RecordLines:
  def line(json: ujson.Obj): Either[String, String]

final class CodecLines[T](using codec: RecordCodec[T]) extends RecordLines:
  def line(json: ujson.Obj): Either[String, String] =
    val withVersion = ujson.Obj.from(
      (Wire.SchemaVersionKey -> ujson.Str(codec.schemaVersion.value)) +: json.value.toSeq
    )
    def show(fs: Vector[scholarchain.core.validation.ValidationFinding]) =
      fs.map(f => s"${f.code}@${f.field}: ${f.detail}").mkString("; ")
    Wire.decode[T](ujson.write(withVersion)) match
      case Left(fs) => Left(show(fs))
      case Right(v) =>
        Wire.encode(v).left.map(show).flatMap(LogicalContentDigest.runIndependentLine)

/** One exported table: its name, core column descriptor, whether it is partitioned by window, key
  * columns, intended consumers (always NOT_CONVERTED / UNVERIFIED in Phase 6) and the reason
  * recorded when it is empty.
  */
final case class TableSpec(
    name: String,
    schema: ColumnSchema,
    windowed: Boolean,
    keys: Vector[ExportKeyColumn],
    consumers: Vector[ConsumerTarget],
    emptyReason: String,
    lines: RecordLines
):
  def struct: StructType = SparkSchemas.struct(schema)
  def schemaVersion: String = schema.schemaVersion.value
  def partitionKeys: Vector[String] = if windowed then Vector(Tables.PartitionColumn) else Vector()

object Tables:
  val WindowColumn = "windowKey"

  /** Path-only duplicate of `windowKey` used for the partition directories, so that `windowKey`
    * itself stays inside every Parquet file (Spark's partitionBy removes the partition column from
    * the files). Listed in the manifest columns as an extra, path-only column.
    */
  val PartitionColumn = "windowPartition"

  private def pk(c: String, label: String) = ExportKeyColumn(c, KeyRole.PRIMARY_ID, label)
  private def fk(c: String, label: String) = ExportKeyColumn(c, KeyRole.FOREIGN_KEY, label)
  private val window = fk(WindowColumn, "window_definition")
  private val graph = Vector(ConsumerTarget.NEPTUNE, ConsumerTarget.S3_ANALYTICS)
  private val keyed = Vector(ConsumerTarget.DYNAMODB, ConsumerTarget.S3_ANALYTICS)
  private val analytics = Vector(ConsumerTarget.S3_ANALYTICS)
  private val computedNone = "computed: no row satisfies the table's condition in this run"

  private def spec[T](
      name: String,
      schema: ColumnSchema,
      windowed: Boolean,
      keys: Vector[ExportKeyColumn],
      consumers: Vector[ConsumerTarget],
      emptyReason: String = computedNone
  )(using RecordCodec[T]): TableSpec =
    TableSpec(name, schema, windowed, keys, consumers, emptyReason, CodecLines[T]())

  val WindowDefinitionT: TableSpec = spec[WindowDefinition](
    "window_definition",
    WindowDefinition.columns,
    false,
    Vector(),
    analytics,
    "no window configured"
  )
  val GraphCoverageT: TableSpec =
    spec[GraphCoverage]("graph_coverage", GraphCoverage.columns, true, Vector(window), analytics)
  val CappedWorkT: TableSpec = spec[CappedWork](
    "capped_work",
    CappedWork.columns,
    true,
    Vector(window, fk("workId", "work_node")),
    analytics,
    "computed: no work of any window exceeded maxPairExpansionTeamSize"
  )
  val MentionResolutionT: TableSpec = spec[MentionResolution](
    "mention_resolution",
    MentionResolution.columns,
    false,
    Vector(
      pk("mentionId", "AuthorMention"),
      fk("workId", "work_node"),
      fk("researcherId", "researcher_node")
    ),
    analytics,
    "computed: the canonical works have no author mention"
  )
  val MentionDecisionLinkT: TableSpec = spec[MentionDecisionLink](
    "mention_decision_link",
    MentionDecisionLink.columns,
    false,
    Vector(
      fk("mentionId", "mention_resolution"),
      fk("researcherId", "researcher_node"),
      fk("matchDecisionId", "MatchDecision")
    ),
    analytics,
    "computed: no ACCEPTED or CONFLICT match decision names a resolved mention"
  )
  val ResearcherNodeT: TableSpec = spec[ResearcherNode](
    "researcher_node",
    ResearcherNode.columns,
    false,
    Vector(pk("researcherId", "Researcher")),
    graph,
    "computed: the ER run has no canonical researcher"
  )
  val WorkNodeT: TableSpec = spec[WorkNode](
    "work_node",
    WorkNode.columns,
    false,
    Vector(pk("workId", "Work"), fk("venueId", "Venue")),
    graph,
    "computed: the Phase 4 run has no work"
  )
  val AuthorMentionNodeT: TableSpec = spec[AuthorMentionNode](
    "author_mention_node",
    AuthorMentionNode.columns,
    false,
    Vector(pk("mentionId", "AuthorMention"), fk("workId", "Work")),
    graph,
    "computed: every author mention resolved to exactly one canonical researcher"
  )
  val AuthoredEdgeT: TableSpec = spec[AuthoredEdge](
    "authored_edge",
    AuthoredEdge.columns,
    false,
    Vector(
      pk("edgeId", "AUTHORED"),
      fk("fromId", "Researcher|AuthorMention"),
      fk("workId", "Work"),
      fk("primaryMentionId", "mention_resolution")
    ),
    graph,
    "computed: the canonical works have no author mention"
  )
  val MetricsT: TableSpec = spec[CollaborationMetrics](
    "researcher_collaboration_metrics",
    CollaborationMetrics.columns,
    true,
    Vector(window, fk("researcherId", "researcher_node")),
    keyed,
    "computed: no resolved researcher has a work in any window"
  )
  val MaximumTeamWorkT: TableSpec = spec[MaximumTeamWork](
    "maximum_team_work",
    MaximumTeamWork.columns,
    true,
    Vector(window, fk("researcherId", "researcher_node"), fk("workId", "work_node")),
    analytics
  )
  val CoauthoredWithT: TableSpec = spec[CoauthoredWithEdge](
    "coauthored_with",
    CoauthoredWithEdge.columns,
    true,
    Vector(
      pk("edgeId", "COAUTHORED_WITH"),
      window,
      fk("researcherA", "Researcher"),
      fk("researcherB", "Researcher")
    ),
    graph,
    "computed: no uncapped work of any window has two distinct resolved researchers"
  )
  val EdgeSupportT: TableSpec = spec[CoauthorEdgeSupport](
    "coauthor_edge_support",
    CoauthorEdgeSupport.columns,
    true,
    Vector(window, fk("edgeId", "coauthored_with"), fk("workId", "work_node")),
    analytics,
    "computed: no coauthor edge"
  )
  val PairReconciliationT: TableSpec = spec[PairReconciliation](
    "pair_reconciliation",
    PairReconciliation.columns,
    false,
    Vector(),
    analytics,
    "reconciliation not computed"
  )
  val IntegrityViolationT: TableSpec = spec[IntegrityViolationV2](
    "integrity_violation",
    IntegrityViolationV2.columns,
    false,
    Vector(fk("subjectId", "any")),
    analytics,
    "computed: no integrity violation was found"
  )
  val StageCountT: TableSpec = spec[StageCount](
    "stage_count",
    StageCount.columns,
    false,
    Vector(),
    analytics,
    "no counter recorded"
  )
  val ComponentMembershipT: TableSpec = spec[ComponentMembership](
    "component_membership",
    ComponentMembership.columns,
    true,
    Vector(window, fk("researcherId", "researcher_node"), fk("componentId", "component_summary")),
    keyed,
    "computed: no window has a researcher"
  )
  val ComponentSummaryT: TableSpec = spec[ComponentSummary](
    "component_summary",
    ComponentSummary.columns,
    true,
    Vector(pk("componentId", "Component"), window),
    analytics,
    "computed: no window has a researcher"
  )
  val CommunityMembershipT: TableSpec = spec[CommunityMembership](
    "community_membership",
    CommunityMembership.columns,
    true,
    Vector(window, fk("researcherId", "researcher_node"), fk("communityId", "community")),
    keyed,
    "computed: no window has a researcher"
  )
  val CommunityT: TableSpec = spec[Community](
    "community",
    Community.columns,
    true,
    Vector(pk("communityId", "Community"), window),
    analytics,
    "computed: no window has a researcher"
  )
  val CrossCommunityEdgeT: TableSpec = spec[CrossCommunityEdge](
    "cross_community_edge",
    CrossCommunityEdge.columns,
    true,
    Vector(window, fk("edgeId", "coauthored_with")),
    analytics,
    "computed: no coauthor edge joins two different communities"
  )
  val BridgeMeasureT: TableSpec = spec[BridgeMeasure](
    "bridge_measure",
    BridgeMeasure.columns,
    true,
    Vector(window, fk("researcherId", "researcher_node"), fk("communityId", "community")),
    keyed,
    "computed: no window has a researcher"
  )
  val KCoreT: TableSpec = spec[KCore](
    "k_core",
    KCore.columns,
    true,
    Vector(window, fk("researcherId", "researcher_node")),
    keyed,
    "computed: no window has a researcher"
  )
  val PathEvidenceT: TableSpec = spec[PathEvidence](
    "path_evidence",
    PathEvidence.columns,
    true,
    Vector(pk("pathId", "Path"), window),
    analytics,
    "no path pair configured, or no configured pair has both researchers in a window"
  )
  val PathStatisticsT: TableSpec = spec[PathStatistics](
    "path_statistics",
    PathStatistics.columns,
    true,
    Vector(window, fk("componentId", "component_summary")),
    analytics,
    "computed: no scope has a reachable pair"
  )
  val TemporalDeltaT: TableSpec = spec[TemporalDelta](
    "temporal_delta",
    TemporalDelta.columns,
    false,
    Vector(fk("subjectId", "researcher_node")),
    analytics,
    "fewer than two windows with different start years are configured"
  )
  val SemanticSummaryT: TableSpec = spec[SemanticSummary](
    "semantic_summary",
    SemanticSummary.columns,
    false,
    Vector(pk("chunkId", "TextChunk"), fk("subjectId", "any")),
    Vector(ConsumerTarget.S3_VECTORS, ConsumerTarget.S3_ANALYTICS),
    "computed: no metric row and no work to summarise"
  )
  val VenueT: TableSpec = spec[Venue](
    "venue",
    EnrichmentSchemas.venue,
    false,
    Vector(pk("venueId", "Venue")),
    graph,
    "no DBLP conf/ or journals/ work key with DBLP venue text (venue-v1 needs a name)"
  )
  val InstitutionT: TableSpec = spec[Institution](
    "institution",
    EnrichmentSchemas.institution,
    false,
    Vector(pk("institutionId", "Institution")),
    graph,
    "no verified institution-v1 record carries a normalized ROR identifier"
  )
  val AffiliatedWithT: TableSpec = spec[GraphEdgeV2](
    "affiliated_with",
    GraphEdgeV2.columns,
    false,
    Vector(pk("edgeId", "AFFILIATED_WITH"), fk("fromId", "Researcher"), fk("toId", "Institution")),
    graph,
    "no ORCID employment with a ROR identifier matches both a canonical researcher's ORCID " +
      "and an institution node"
  )
  val AffiliatedWithEvidenceT: TableSpec = spec[GraphEdgeEvidence](
    "affiliated_with_evidence",
    GraphEdgeEvidence.columns,
    false,
    Vector(fk("edgeId", "affiliated_with"), fk("evidenceId", "ORCID person record")),
    analytics,
    "no affiliated_with edge (each edge has at least one evidence row)"
  )
  val TopicT: TableSpec = spec[Topic](
    "topic",
    EnrichmentSchemas.topic,
    false,
    Vector(pk("topicId", "Topic")),
    graph,
    TopicEmptyReason
  )

  /** The `topic` table's emptyReason (all runs, with and without `--er-link-run`; c5, HA8). */
  lazy val TopicEmptyReason: String =
    "missing source: no pinned source carries topic evidence (the OpenAlex sample selection " +
      "excluded topics and concepts, and Crossref records carry no subject); work-link-v1 now " +
      "links source works to canonical works but carries no topics, so the topic table stays " +
      "empty"
  val HasTopicT: TableSpec = spec[GraphEdgeV2](
    "has_topic",
    GraphEdgeV2.columns,
    false,
    Vector(pk("edgeId", "HAS_TOPIC"), fk("fromId", "Work"), fk("toId", "Topic")),
    graph,
    "missing source: no topic assignment exists in the Phase 4 / Phase 5 inputs"
  )
  val HasTopicEvidenceT: TableSpec = spec[GraphEdgeEvidence](
    "has_topic_evidence",
    GraphEdgeEvidence.columns,
    false,
    Vector(fk("edgeId", "has_topic"), fk("evidenceId", "topic assignment source record")),
    analytics,
    "missing source: no topic assignment exists in the Phase 4 / Phase 5 inputs"
  )

  /** authorship-affiliation-v1 (SPEC-P6-UPSTREAM-LINKS section 3): produced ONLY by a run with
    * `--er-link-run`; per-publication affiliation evidence of a source authorship, distinct from
    * the ORCID employment edges of `affiliated_with`.
    */
  val AuthorshipAffiliationT: TableSpec = spec[AuthorshipAffiliation](
    "authorship_affiliation",
    AuthorshipAffiliation.columns,
    false,
    Vector(
      pk("affiliationId", "AuthorshipAffiliation"),
      fk("workId", "work_node"),
      fk("researcherId", "researcher_node"),
      fk("workLinkId", "work-link-v1 (ER projection input)"),
      fk("membershipId", "source-ref-membership-v1 (ER projection input)")
    ),
    analytics,
    "computed: no authorship of a source work linked by a work-link-v1 row with an ACCEPTED " +
      "cluster carries an institution identifier or a raw affiliation string"
  )

  // ------------------------------------------------------------------ repair-01 (jobs 4 and 9)

  /** component-window-summary-v1 (job 4): one row per window with researchers; the five structure
    * values only when the window's components CONVERGED.
    */
  val ComponentWindowSummaryT: TableSpec = spec[ComponentWindowSummary](
    "component_window_summary",
    ComponentWindowSummary.columns,
    true,
    Vector(window),
    analytics,
    "computed: no window has a researcher"
  )

  /** researcher-structure-change-v1 (job 9): one row per researcher present in both windows of a
    * configured window pair (earlier.startYear < later.startYear).
    */
  val ResearcherStructureChangeT: TableSpec = spec[ResearcherStructureChange](
    "researcher_structure_change",
    ResearcherStructureChange.columns,
    false,
    Vector(
      fk("researcherId", "researcher_node"),
      fk("earlierWindowKey", "window_definition"),
      fk("laterWindowKey", "window_definition")
    ),
    analytics,
    "computed: fewer than two windows with different start years are configured, or no " +
      "researcher is present in both windows of any configured pair"
  )

  /** window-partition-comparison-v1 (job 9): one row per configured window pair. */
  val WindowPartitionComparisonT: TableSpec = spec[WindowPartitionComparison](
    "window_partition_comparison",
    WindowPartitionComparison.columns,
    false,
    Vector(
      fk("earlierWindowKey", "window_definition"),
      fk("laterWindowKey", "window_definition")
    ),
    analytics,
    "fewer than two windows with different start years are configured"
  )

  /** (edge table, its graph-edge-evidence-v1 side table). */
  val EdgeEvidence: Vector[(TableSpec, TableSpec)] =
    Vector(AffiliatedWithT -> AffiliatedWithEvidenceT, HasTopicT -> HasTopicEvidenceT)

  val all: Vector[TableSpec] = Vector(
    WindowDefinitionT,
    GraphCoverageT,
    CappedWorkT,
    MentionResolutionT,
    MentionDecisionLinkT,
    ResearcherNodeT,
    WorkNodeT,
    AuthorMentionNodeT,
    AuthoredEdgeT,
    MetricsT,
    MaximumTeamWorkT,
    CoauthoredWithT,
    EdgeSupportT,
    PairReconciliationT,
    IntegrityViolationT,
    StageCountT,
    ComponentMembershipT,
    ComponentSummaryT,
    CommunityMembershipT,
    CommunityT,
    CrossCommunityEdgeT,
    BridgeMeasureT,
    KCoreT,
    PathEvidenceT,
    PathStatisticsT,
    TemporalDeltaT,
    SemanticSummaryT,
    VenueT,
    InstitutionT,
    AffiliatedWithT,
    AffiliatedWithEvidenceT,
    TopicT,
    HasTopicT,
    HasTopicEvidenceT,
    // repair-01: appended after the 34 earlier tables (whose order is unchanged)
    ComponentWindowSummaryT,
    ResearcherStructureChangeT,
    WindowPartitionComparisonT
  )

  /** The 34 tables exported before repair-01 (M17R), in their order; [[all]] = these + the three
    * repair-01 tables.
    */
  val PreRepairTableNames: Vector[String] = all.take(34).map(_.name)

  /** Tables produced only by a run with `--er-link-run` (never part of [[all]], so a run without it
    * exports exactly the 37 tables of [[all]]).
    */
  val upstream: Vector[TableSpec] = Vector(AuthorshipAffiliationT)

  /** The exported tables of a run whose produced tables are `produced`: [[all]], then the
    * [[upstream]] tables the run produced.
    */
  def forRun(produced: String => Boolean): Vector[TableSpec] =
    all ++ upstream.filter(t => produced(t.name))

  private lazy val index: Map[String, TableSpec] = (all ++ upstream).map(t => t.name -> t).toMap

  def byName(name: String): TableSpec =
    index.getOrElse(name, throw IllegalArgumentException(s"unknown table $name"))

/** Job 11 (repair-01): the table-spec declarations of the consumer-handoff-manifest-v1 descriptors
  * (core `ConsumerHandoffManifest.TableDeclaration`). Only facts that the export manifest cannot
  * carry are declared here: graph element kinds, edge endpoints and direction, the one polymorphic
  * discriminator per polymorphic key, the vector text columns, the DynamoDB candidate identity
  * columns (uniqueness NOT_ASSERTED), the in-file column a path-only column duplicates, and the
  * explicit remaining requirements (storage-engineer consultation, repair-01; service facts are
  * UNVERIFIED). Everything else (membership, columns, keys, partitions, digests, derivable foreign
  * keys, references) is copied or derived from the export by core `ConsumerHandoffManifest`.
  *
  * Nothing here says that a service can load a table: the descriptors are DESCRIBED / NOT_LOADED.
  * PUBLISHED_IN, RESOLVES_TO, DERIVED_FROM and SUPPORTED_BY are NOT exported as edge tables
  * (requirement N11); no ID is invented for them.
  */
object HandoffDeclarations:
  import scholarchain.core.enums.{DesignationBasis, EdgeDirection, ForeignKeyResolution}
  import scholarchain.core.enums.{IdentityUniqueness, NeptuneElement, RequirementAction}
  import scholarchain.core.enums.{RequirementBasis, SummaryDocumentType}
  import ConsumerHandoffManifest.TableDeclaration

  /** Parquet codec named in the export layout. */
  val Compression = "zstd"

  /** Path of the export manifest relative to the export output root. */
  val ExportManifestPath = "export-manifest.json"

  /** Descriptor file name of each consumer under `<out>/consumer-handoff/`. */
  val FileNames: Vector[(ConsumerTarget, String)] = Vector(
    ConsumerTarget.NEPTUNE -> "neptune.json",
    ConsumerTarget.DYNAMODB -> "dynamodb.json",
    ConsumerTarget.S3_VECTORS -> "s3-vectors.json",
    ConsumerTarget.S3_ANALYTICS -> "s3-analytics.json"
  )
  val Directory = "consumer-handoff"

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
    declared(column, label, ForeignKeyResolution.POLYMORPHIC)
      .copy(discriminatorColumn = Some(by), cases = cases.toVector.map(PolymorphicCase(_, _)))

  /** The foreign keys whose target cannot be derived from the key metadata, by table and column.
    *   - authored_edge.fromId: polymorphic, discriminated by `resolution` (RESOLVED -> a canonical
    *     researcher, UNRESOLVED -> an author mention node);
    *   - semantic_summary.subjectId: polymorphic by `documentType` (only the document types this
    *     stage produces);
    *   - integrity_violation.subjectId: polymorphic without a discriminator (any stable ID);
    *   - match decisions, ORCID and topic source records, ER projection rows: EXTERNAL.
    */
  val DeclaredForeignKeys: Map[String, Map[String, HandoffForeignKey]] =
    import ForeignKeyResolution.*
    Map(
      Tables.AuthoredEdgeT.name -> Map(
        "fromId" -> polymorphic(
          "fromId",
          "Researcher|AuthorMention",
          "resolution",
          "RESOLVED" -> Tables.ResearcherNodeT.name,
          "UNRESOLVED" -> Tables.AuthorMentionNodeT.name
        )
      ),
      Tables.SemanticSummaryT.name -> Map(
        "subjectId" -> polymorphic(
          "subjectId",
          "any",
          "documentType",
          SummaryDocumentType.RESEARCHER_PROFILE.toString -> Tables.ResearcherNodeT.name,
          SummaryDocumentType.WORK_SUMMARY.toString -> Tables.WorkNodeT.name,
          SummaryDocumentType.COMMUNITY_PROFILE.toString -> Tables.CommunityT.name,
          SummaryDocumentType.PATH_EXPLANATION.toString -> Tables.PathEvidenceT.name
        )
      ),
      Tables.IntegrityViolationT.name -> Map(
        "subjectId" -> declared("subjectId", "any", POLYMORPHIC)
      ),
      Tables.MentionDecisionLinkT.name -> Map(
        "matchDecisionId" -> declared("matchDecisionId", "MatchDecision", EXTERNAL)
      ),
      Tables.AffiliatedWithEvidenceT.name -> Map(
        "evidenceId" -> declared("evidenceId", "ORCID person record", EXTERNAL)
      ),
      Tables.HasTopicEvidenceT.name -> Map(
        "evidenceId" -> declared("evidenceId", "topic assignment source record", EXTERNAL)
      ),
      Tables.AuthorshipAffiliationT.name -> Map(
        "workLinkId" -> declared("workLinkId", "work-link-v1 (ER projection input)", EXTERNAL),
        "membershipId" -> declared(
          "membershipId",
          "source-ref-membership-v1 (ER projection input)",
          EXTERNAL
        )
      )
    )

  type Element = (NeptuneElement, Option[String], Option[String], Option[EdgeDirection])

  /** NEPTUNE graph elements: (element, from column, to column, direction). COAUTHORED_WITH is
    * undirected (researcherA < researcherB in code-point order; windowKey is part of its identity).
    */
  val NeptuneElements: Map[String, Element] =
    import EdgeDirection.*
    import NeptuneElement.*
    val vertex: Element = (VERTEX, None, None, None)
    Map(
      Tables.ResearcherNodeT.name -> vertex,
      Tables.WorkNodeT.name -> vertex,
      Tables.AuthorMentionNodeT.name -> vertex,
      Tables.VenueT.name -> vertex,
      Tables.InstitutionT.name -> vertex,
      Tables.TopicT.name -> vertex,
      Tables.AuthoredEdgeT.name -> (EDGE, Some("fromId"), Some("workId"), Some(DIRECTED)),
      Tables.CoauthoredWithT.name ->
        (EDGE, Some("researcherA"), Some("researcherB"), Some(UNDIRECTED)),
      Tables.AffiliatedWithT.name -> (EDGE, Some("fromId"), Some("toId"), Some(DIRECTED)),
      Tables.HasTopicT.name -> (EDGE, Some("fromId"), Some("toId"), Some(DIRECTED))
    )

  /** DYNAMODB candidate identity columns (key columns of the export; uniqueness NOT_ASSERTED). */
  val DynamoDbIdentity: Vector[String] = Vector("researcherId", Tables.WindowColumn)

  /** S3_VECTORS columns of semantic_summary. */
  val VectorMetadataColumns: Vector[String] = Vector(
    "subjectId",
    "documentType",
    "windowKey",
    "sourceVersion",
    "generatorVersion",
    "templateVersion",
    "dataScope",
    "provenance.runId"
  )

  private def req(
      id: String,
      text: String,
      basis: RequirementBasis,
      action: RequirementAction,
      columns: Vector[String] = Vector.empty,
      phase: Int = 7
  ) = HandoffRequirement(id, text, phase, basis, action, columns)

  import RequirementAction.*
  import RequirementBasis.*

  /** Consumer-wide remaining requirements (storage-engineer consultation, repair-01). Every
    * SERVICE_FORMAT_UNVERIFIED requirement states a service fact that has NOT been verified.
    */
  def consumerRequirements(c: ConsumerTarget): Vector[HandoffRequirement] = c match
    case ConsumerTarget.NEPTUNE =>
      Vector(
        req(
          "N1",
          "Parquet is not a Neptune bulk-loader format: convert to a bulk-loader CSV format " +
            "(Gremlin or openCypher CSV; UNVERIFIED service fact)",
          SERVICE_FORMAT_UNVERIFIED,
          CONVERT_FORMAT
        ),
        req(
          "N2",
          "choose vertex and edge labels (sourceLabel is the raw export label only)",
          OPEN_DESIGN_DECISION,
          DESIGN_DECISION
        ),
        req(
          "N3",
          "choose property types for the logical column types (UNVERIFIED service fact)",
          SERVICE_FORMAT_UNVERIFIED,
          DESIGN_DECISION
        ),
        req(
          "N7",
          "decide how undirected COAUTHORED_WITH edges load (stored once with researcherA < " +
            "researcherB; the direction has no meaning)",
          OPEN_DESIGN_DECISION,
          DESIGN_DECISION
        ),
        req(
          "N8",
          "decide between per-window COAUTHORED_WITH edges (windowKey is part of the edge " +
            "identity) and folding windows",
          OPEN_DESIGN_DECISION,
          DESIGN_DECISION
        ),
        req(
          "N9",
          "check that vertex ID spaces are disjoint and IDs unique across vertex tables " +
            "(not asserted by this descriptor)",
          OPEN_DESIGN_DECISION,
          DESIGN_DECISION
        ),
        req(
          "N10",
          "preserve the graphCompleteness, status and method qualifiers on loaded elements; " +
            "UNCONVERGED and INCOMPLETE_EXPANSION_CAP values are not exact",
          OPEN_DESIGN_DECISION,
          DESIGN_DECISION
        ),
        req(
          "N11",
          "PUBLISHED_IN, RESOLVES_TO, DERIVED_FROM and SUPPORTED_BY are not exported as edge " +
            "tables; no IDs are invented for them",
          OPEN_DESIGN_DECISION,
          DESIGN_DECISION
        ),
        req(
          "N12",
          "use read-only credentials and parameterized openCypher for queries",
          OPEN_DESIGN_DECISION,
          OPERATIONAL
        )
      )
    case ConsumerTarget.DYNAMODB =>
      Vector(
        req(
          "D1",
          "build items: import-from-S3 accepts CSV, DynamoDB JSON or Ion into a NEW table only, " +
            "which conflicts with Terraform-managed tables (UNVERIFIED service fact; route the " +
            "table lifecycle to infra-engineer)",
          SERVICE_FORMAT_UNVERIFIED,
          CONVERT_FORMAT
        ),
        req(
          "D2",
          "design partition and sort keys per access pattern; only candidate identity columns " +
            "are given here",
          OPEN_DESIGN_DECISION,
          DESIGN_DECISION
        ),
        req(
          "D3",
          "measure item sizes against the item size limit (400 KB; UNVERIFIED service fact), " +
            "including array and STRUCT columns",
          SERVICE_FORMAT_UNVERIFIED,
          DESIGN_DECISION
        ),
        req(
          "D4",
          "map null values (absent attributes) and keep doubles finite",
          OPEN_DESIGN_DECISION,
          DESIGN_DECISION
        ),
        req(
          "D5",
          "filter or label community and bridge rows whose community status is not CONVERGED " +
            "(diagnostics, not accepted results)",
          OPEN_DESIGN_DECISION,
          DESIGN_DECISION
        ),
        req(
          "D6",
          "choose an idempotency key for repeated writes of the same run",
          OPEN_DESIGN_DECISION,
          OPERATIONAL
        )
      )
    case ConsumerTarget.S3_VECTORS =>
      Vector(
        req(
          "V1",
          "compute embeddings of the text column; no embedding model exists in Phase 6",
          OPEN_DESIGN_DECISION,
          DESIGN_DECISION,
          phase = 8
        ),
        req(
          "V2",
          "write the text to S3 and store its URI (textS3Uri) as vector metadata",
          OPEN_DESIGN_DECISION,
          DESIGN_DECISION
        ),
        req(
          "V3",
          "assign documentType values to vector indexes (no topic or institution summary " +
            "source exists)",
          OPEN_DESIGN_DECISION,
          DESIGN_DECISION
        ),
        req(
          "V4",
          "check vector metadata size and key limits (UNVERIFIED service fact)",
          SERVICE_FORMAT_UNVERIFIED,
          DESIGN_DECISION
        ),
        req(
          "V5",
          "remove or supersede stale vectors of earlier runs",
          OPEN_DESIGN_DECISION,
          OPERATIONAL
        ),
        req(
          "V6",
          "record load failures in the run ledger",
          OPEN_DESIGN_DECISION,
          OPERATIONAL
        )
      )
    case _ =>
      Vector(
        req(
          "S1",
          "no Glue or Athena table definitions exist; partition directories carry Spark " +
            "path-escaped windowKey values",
          OPEN_DESIGN_DECISION,
          DESIGN_DECISION
        ),
        req(
          "S2",
          "map tables to the Phase 7 prefix and object-key layout",
          OPEN_DESIGN_DECISION,
          DESIGN_DECISION
        ),
        req(
          "S3",
          "the export is a scratch candidate unless scratchCandidate is false; nothing is " +
            "verified for any consumer",
          OPEN_DESIGN_DECISION,
          OPERATIONAL
        ),
        req(
          "S4",
          "Parquet bytes are not reproducible across reruns; compare runs by " +
            "logical-content-v2 digests",
          OPEN_DESIGN_DECISION,
          OPERATIONAL
        )
      )

  /** Table-level requirements of one member table for consumer `c`:
    *   - NEPTUNE N4 (DECLARED_DEVIATION): flatten or drop the declared-deviation columns;
    *   - NEPTUNE N5: flatten or drop every other non-scalar column (the provenance STRUCT,
    *     externalIds ARRAY<STRUCT>, other arrays and maps);
    *   - NEPTUNE N6 / DYNAMODB D7 (DECLARED_DEVIATION): drop the path-only windowPartition;
    *   - DYNAMODB D8 (DECLARED_DEVIATION): flatten or drop declared-deviation columns, if any.
    */
  def tableRequirements(t: ExportTableV2, c: ConsumerTarget): Vector[HandoffRequirement] =
    val names = t.columns.map(_.name)
    val deviations = ConsumerHandoffManifest.DeclaredDeviationColumns.filter(names.contains)
    val nested = t.columns
      .filterNot(col => ConsumerHandoffManifest.isScalar(col.logicalType))
      .map(_.name)
      .filterNot(deviations.contains)
    val pathOnly = if t.partitionKeysPathOnly then t.partitionKeys else Vector.empty
    val deviationText =
      "flatten or drop the declared-deviation columns (bounded arrays, fixed-key properties map)"
    val dropText = "drop the path-only windowPartition column; use the in-file windowKey"
    c match
      case ConsumerTarget.NEPTUNE =>
        Vector(
          Option.when(deviations.nonEmpty)(
            req("N4", deviationText, DECLARED_DEVIATION, FLATTEN_OR_DROP_COLUMNS, deviations)
          ),
          Option.when(nested.nonEmpty)(
            req(
              "N5",
              "flatten or drop the nested columns (provenance STRUCT, externalIds ARRAY<STRUCT>, " +
                "other ARRAY, MAP or STRUCT columns)",
              OPEN_DESIGN_DECISION,
              FLATTEN_OR_DROP_COLUMNS,
              nested
            )
          ),
          Option.when(pathOnly.nonEmpty)(
            req("N6", dropText, DECLARED_DEVIATION, DROP_PATH_ONLY_COLUMNS, pathOnly)
          )
        ).flatten
      case ConsumerTarget.DYNAMODB =>
        Vector(
          Option.when(pathOnly.nonEmpty)(
            req("D7", dropText, DECLARED_DEVIATION, DROP_PATH_ONLY_COLUMNS, pathOnly)
          ),
          Option.when(deviations.nonEmpty)(
            req("D8", deviationText, DECLARED_DEVIATION, FLATTEN_OR_DROP_COLUMNS, deviations)
          )
        ).flatten
      case ConsumerTarget.S3_VECTORS =>
        Vector(
          Option.when(pathOnly.nonEmpty)(
            req("V7", dropText, DECLARED_DEVIATION, DROP_PATH_ONLY_COLUMNS, pathOnly)
          )
        ).flatten
      case _ => Vector.empty

  private def designations(
      t: ExportTableV2,
      c: ConsumerTarget
  ): (Option[NeptuneDesignation], Option[DynamoDbDesignation], Option[S3VectorsDesignation]) =
    val primary = t.keyColumns.find(_.role == KeyRole.PRIMARY_ID)
    def neptune =
      NeptuneElements.get(t.tableName).zip(primary).map { case ((element, from, to, dir), pk) =>
        NeptuneDesignation(
          element = element,
          idColumn = pk.column,
          sourceLabel = pk.targetLabel,
          fromColumn = from,
          toColumn = to,
          direction = dir,
          idBasis = DesignationBasis.DERIVED_FROM_KEY_COLUMNS,
          elementBasis = DesignationBasis.DECLARED_BY_TABLE_SPEC,
          labelAndPropertyMapping = DesignationBasis.OPEN_PHASE7
        )
      }
    def dynamo = DynamoDbDesignation(
      candidateIdentityColumns = DynamoDbIdentity.filter(c => t.keyColumns.exists(_.column == c)),
      uniqueness = IdentityUniqueness.NOT_ASSERTED,
      identityBasis = DesignationBasis.DERIVED_FROM_KEY_COLUMNS,
      keySchema = DesignationBasis.OPEN_PHASE7
    )
    def vectors = primary.map { pk =>
      S3VectorsDesignation(
        vectorKeyColumn = pk.column,
        textColumn = "text",
        textHashColumn = "textHash",
        subjectColumn = "subjectId",
        candidateMetadataColumns = VectorMetadataColumns,
        vectorKeyBasis = DesignationBasis.DERIVED_FROM_KEY_COLUMNS,
        contentBasis = DesignationBasis.DECLARED_BY_TABLE_SPEC,
        embedding = DesignationBasis.OPEN_PHASE8
      )
    }
    c match
      case ConsumerTarget.NEPTUNE    => (neptune, None, None)
      case ConsumerTarget.DYNAMODB   => (None, Some(dynamo), None)
      case ConsumerTarget.S3_VECTORS => (None, None, vectors)
      case _                         => (None, None, None)

  /** The declarations of every member table of consumer `c` in the export `source`. A declared
    * polymorphic case whose target table is not exported is dropped (core requires exported case
    * targets).
    */
  def declarationsFor(source: ExportManifestV2, c: ConsumerTarget): Map[String, TableDeclaration] =
    val exported = source.tables.map(_.tableName).toSet
    def keep(f: HandoffForeignKey) = f.copy(cases = f.cases.filter(k => exported(k.targetTable)))
    ConsumerHandoffManifest
      .memberTables(source, c)
      .map { t =>
        val (n, d, v) = designations(t, c)
        val keys = DeclaredForeignKeys
          .getOrElse(t.tableName, Map.empty)
          .filter((col, _) => t.keyColumns.exists(_.column == col))
        val inFile =
          if t.partitionKeysPathOnly && t.columns.exists(_.name == Tables.WindowColumn) then
            t.partitionKeys.map(_ -> Tables.WindowColumn).toMap
          else Map.empty[String, String]
        t.tableName -> TableDeclaration(
          foreignKeys = keys.map((col, f) => col -> keep(f)),
          inFileColumns = inFile,
          neptune = n,
          dynamoDb = d,
          s3Vectors = v,
          remainingRequirements = tableRequirements(t, c)
        )
      }
      .toMap
