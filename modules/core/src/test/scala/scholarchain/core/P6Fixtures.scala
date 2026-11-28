package scholarchain.core

import scholarchain.core.Fixtures.*
import scholarchain.core.enums.*
import scholarchain.core.id.*
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.*
import scholarchain.core.provenance.Provenance
import scholarchain.core.time.{TimeWindow, WindowInclusionRule, WindowKey, WindowSpec}
import scholarchain.core.validation.Normalize

/** Synthetic Phase 6 fixtures; every identifier is invented for tests (SYNTHETIC_FIXTURE). */
object P6Fixtures:
  def ref(s: String): StableRef = right(StableRef.parse(s))
  def spec(start: Int, end: Int, label: String): WindowSpec =
    WindowSpec
      .of(WindowInclusionRule.VALID_YEAR_INCLUSIVE_V1, TimeWindow(start, end), label)
      .fold(f => throw AssertionError(f.toString), identity)

  val allYears: WindowSpec = spec(2015, 2026, WindowSpec.AllKnownYearsLabel)
  val early: WindowSpec = spec(2015, 2020, "2015-2020")
  val late: WindowSpec = spec(2021, 2026, "2021-2026")
  val key: WindowKey = allYears.windowKey

  val sparkProvenance: Provenance = derivedProvenance.copy(step = "spark.collaboration-graph")

  val workId2: WorkId = right(WorkId.dblp("journals/example/Sample2021"))
  val mention3: AuthorMentionId = mentionId(3)
  val researcherA: ResearcherId = pair.a
  val researcherB: ResearcherId = pair.b
  val coauthorEdgeId: CoauthorEdgeId = CoauthorEdgeId.of(pair, key.window, "er-v1")

  val windowDefinition: WindowDefinition = WindowDefinition(
    window = allYears,
    canonicalWorks = 10,
    worksInWindow = 8,
    excludedUnknownYear = 2,
    worksOutsideWindow = 0,
    duplicateWorkLinesRemoved = 1,
    dataScope = DataScope.SYNTHETIC_FIXTURE,
    provenance = sparkProvenance
  )

  val coverage: GraphCoverage = GraphCoverage(
    windowKey = key,
    graphCompleteness = GraphCompleteness.INCOMPLETE_EXPANSION_CAP,
    worksInWindow = 8,
    worksCapped = 1,
    resolvedWorkPairs = 20,
    resolvedWorkPairsCapped = 10,
    maxPairExpansionTeamSize = 4,
    researcherCount = 9,
    edgeCount = 7,
    provenance = sparkProvenance
  )

  val cappedWork: CappedWork = CappedWork(key, workId2, 2021, 5, 4, 10, sparkProvenance)

  val resolution: MentionResolution = MentionResolution(
    mentionId = mentionId(1),
    workId = workId,
    status = MentionResolutionStatus.RESOLVED,
    researcherId = Some(researcherA),
    identityStatus = Some(MatchOutcome.CONFLICT),
    identityConfidence = Some(0.62),
    matchDecisionCount = 1,
    policyVersion = "er-v1",
    provenance = sparkProvenance
  )

  val decisionLink: MentionDecisionLink = MentionDecisionLink(
    mentionId(1),
    researcherA,
    matchDecision.decisionId,
    MatchOutcome.ACCEPTED,
    DecisionLinkRole.JOINED,
    ref(researcherA.value),
    sparkProvenance
  )

  val researcherNode: ResearcherNode = ResearcherNode(
    researcherA,
    "Ada Example",
    MatchOutcome.CONFLICT,
    0.62,
    3,
    "er-v1",
    sparkProvenance
  )

  val workNode: WorkNode = WorkNode(
    workId = workId,
    title = title,
    year = Some(2024),
    venueId = ReferenceEntityIds.dblpVenue(workId),
    mentionCount = 5,
    distinctResolvedResearchers = 3,
    duplicateResolvedMentions = 1,
    unresolvedMentions = 1,
    teamObserved = 4,
    provenance = sparkProvenance
  )

  val mentionNode: AuthorMentionNode = AuthorMentionNode(
    mention3,
    workId,
    3,
    "C. Unmatched",
    Normalize.name("C. Unmatched"),
    UnresolvedReason.NOT_IN_ANY_CANONICAL_RESEARCHER,
    sparkProvenance
  )

  val researcherRef: StableRef = ref(researcherA.value)

  val authoredResolved: AuthoredEdge = AuthoredEdge(
    edgeId = AuthoredEdgeId.of(researcherRef, workId, "er-v1"),
    fromId = researcherRef,
    workId = workId,
    primaryMentionId = mentionId(1),
    mentionCount = 2,
    resolution = MentionResolutionStatus.RESOLVED,
    identityStatus = Some(MatchOutcome.CONFLICT),
    identityConfidence = Some(0.62),
    year = Some(2024),
    matchDecisionCount = 1,
    policyVersion = "er-v1",
    provenance = sparkProvenance
  )

  val mention3Ref: StableRef = ref(mention3.value)

  val authoredUnresolved: AuthoredEdge = AuthoredEdge(
    edgeId = AuthoredEdgeId.of(mention3Ref, workId, "er-v1"),
    fromId = mention3Ref,
    workId = workId,
    primaryMentionId = mention3,
    mentionCount = 1,
    resolution = MentionResolutionStatus.UNRESOLVED,
    year = Some(2024),
    matchDecisionCount = 0,
    policyVersion = "er-v1",
    provenance = sparkProvenance
  )

  // Work 1: R = {r, x, y}, U = {u}; work 2: R = {r, x}, U = {u2}.
  val metrics: CollaborationMetrics = CollaborationMetrics(
    researcherId = researcherA,
    windowKey = key,
    identityStatus = MatchOutcome.CONFLICT,
    identityConfidence = 0.62,
    publicationCount = 2,
    coauthorOccurrencesObserved = 5,
    coauthorOccurrencesResolved = 3,
    unresolvedMentionContribution = 2,
    averageCoauthorsObserved = 2.5,
    averageCoauthorsResolved = 1.5,
    maximumCoauthorsObserved = 3,
    maximumCoauthorsResolved = 2,
    maximumTeamWorkCount = 1,
    maximumTeamRepresentativeWorkIds = Vector(workId),
    maximumTeamRepresentativeLimit = 5,
    cappedWorkCount = 0,
    cappedResolvedCoauthorOccurrences = 0,
    distinctResolvedCoauthors = 2,
    weightedDegree = 3,
    graphCompleteness = GraphCompleteness.COMPLETE,
    metricVersion = "collaboration-metrics-v1",
    policyVersion = "er-v1",
    provenance = sparkProvenance
  )

  val maxTeamWork: MaximumTeamWork =
    MaximumTeamWork(researcherA, key, workId, 2024, 3, 2, sparkProvenance)

  val coauthoredEdge: CoauthoredWithEdge = CoauthoredWithEdge(
    edgeId = coauthorEdgeId,
    researcherA = researcherA,
    researcherB = researcherB,
    windowKey = key,
    jointPublicationCount = 2,
    firstCollaborationYear = 2021,
    lastCollaborationYear = 2024,
    representativeWorkIds = Vector(workId, workId2),
    representativeWorkLimit = 5,
    supportRef = CoauthoredWithEdge.supportRefFor(coauthorEdgeId),
    graphCompleteness = GraphCompleteness.COMPLETE,
    policyVersion = "er-v1",
    provenance = sparkProvenance
  )

  val edgeSupport: CoauthorEdgeSupport =
    CoauthorEdgeSupport(coauthorEdgeId, key, workId2, 2021, sparkProvenance)

  val reconciliation: PairReconciliation = PairReconciliation(
    candidatesTotal = 20,
    duplicateWorkLine = 1,
    unresolvedEndpoint = 6,
    sameResearcher = 2,
    cappedWork = 0,
    eligible = 11,
    eligibleDistinctTriples = 10,
    canonicalTriples = 10,
    matchedTriples = 10,
    onlyInCandidates = 0,
    onlyInCanonical = 0,
    distinctPairSetsEqual = true,
    unexplainedRepeatedCandidates = 0,
    danglingCandidates = 0,
    worksNotExpandedByHadoop = 1,
    hadoopMaxPairExpansionTeamSize = 50,
    sparkMaxPairExpansionTeamSize = 50,
    status = ReconciliationStatus.RECONCILED,
    provenance = sparkProvenance
  )

  val violation: IntegrityViolation = IntegrityViolation(
    IntegrityViolationCode.MENTION_IN_MULTIPLE_RESEARCHERS,
    None,
    Some(ref(mention3.value)),
    1,
    "mention listed by two canonical researchers",
    sparkProvenance
  )

  val stageCount: StageCount =
    StageCount(
      "spark.collaboration-graph",
      "worksExcludedUnknownYear",
      Some(key),
      2,
      sparkProvenance
    )

  val componentId: ComponentId = ComponentId.of(key, "min-label-v1", researcherA)

  val componentMembership: ComponentMembership = ComponentMembership(
    researcherB,
    key,
    componentId,
    ConvergenceStatus.CONVERGED,
    GraphCompleteness.COMPLETE,
    sparkProvenance
  )

  val componentSummary: ComponentSummary = ComponentSummary(
    componentId = componentId,
    windowKey = key,
    minimumMember = researcherA,
    size = 2,
    edgeCount = 1,
    status = ConvergenceStatus.CONVERGED,
    iterations = 2,
    iterationCap = 20,
    algorithmVersion = "min-label-v1",
    graphCompleteness = GraphCompleteness.COMPLETE,
    provenance = sparkProvenance
  )

  val lpaParameters: LabelPropagationParameters = LabelPropagationParameters(1.0, 20, 4)

  val communityId: CommunityId =
    CommunityId.of(key, LabelPropagation.AlgorithmVersion, lpaParameters.digest, researcherA)
  val otherCommunityId: CommunityId =
    CommunityId.of(key, LabelPropagation.AlgorithmVersion, lpaParameters.digest, researcherB)

  val communityMembership: CommunityMembership = CommunityMembership(
    researcherA,
    key,
    communityId,
    CommunityStatus.CONVERGED,
    CommunityAssignmentSource.INJECTED_FIXTURE,
    GraphCompleteness.COMPLETE,
    sparkProvenance
  )

  val community: Community = Community(
    communityId = communityId,
    windowKey = key,
    algorithmVersion = LabelPropagation.AlgorithmVersion,
    parametersDigest = lpaParameters.digest,
    minimumMember = researcherA,
    size = 3,
    internalEdgeCount = 2,
    internalWeight = 3,
    status = CommunityStatus.CONVERGED,
    iterations = 3,
    iterationCap = 20,
    cycleLookback = 4,
    assignmentSource = CommunityAssignmentSource.LABEL_PROPAGATION,
    graphCompleteness = GraphCompleteness.COMPLETE,
    provenance = sparkProvenance
  )

  val crossEdge: CrossCommunityEdge = CrossCommunityEdge(
    coauthorEdgeId,
    researcherA,
    researcherB,
    key,
    communityId,
    otherCommunityId,
    2,
    CommunityStatus.CONVERGED,
    GraphCompleteness.COMPLETE,
    "er-v1",
    sparkProvenance
  )

  // degree 4: two neighbours in the own community, two in two other communities
  val bridge: BridgeMeasure = BridgeMeasure(
    researcherId = researcherA,
    windowKey = key,
    communityId = communityId,
    communityStatus = CommunityStatus.CONVERGED,
    assignmentSource = CommunityAssignmentSource.INJECTED_FIXTURE,
    weighting = ParticipationWeighting.UNWEIGHTED_EDGE_COUNT,
    degree = 4,
    crossCommunityDegree = 2,
    distinctNeighbouringCommunities = 2,
    participationCoefficient = Some(0.625),
    participationStatus = ParticipationStatus.DEFINED,
    graphCompleteness = GraphCompleteness.COMPLETE,
    provenance = sparkProvenance
  )

  val kcore: KCore = KCore(
    researcherId = researcherA,
    windowKey = key,
    coreness = Some(2),
    degree = 4,
    status = ConvergenceStatus.CONVERGED,
    iterations = 3,
    iterationCap = 20,
    algorithmVersion = "kcore-hindex-v1",
    graphCompleteness = GraphCompleteness.COMPLETE,
    provenance = sparkProvenance
  )

  val pathEvidence: PathEvidence = PathEvidence(
    pathId = PathId.of(key, researcherA, researcherB, 3, "bounded-bfs-v1"),
    windowKey = key,
    sourceResearcherId = researcherA,
    targetResearcherId = researcherB,
    maxDepth = 3,
    status = PathStatus.FOUND,
    distance = Some(1),
    researcherPath = Vector(researcherA, researcherB),
    edgePath = Vector(coauthorEdgeId),
    componentStatus = ConvergenceStatus.CONVERGED,
    algorithmVersion = "bounded-bfs-v1",
    graphCompleteness = GraphCompleteness.COMPLETE,
    policyVersion = "er-v1",
    provenance = sparkProvenance
  )

  val pathStatistics: PathStatistics = PathStatistics(
    windowKey = key,
    componentId = Some(componentId),
    scopeSize = 40,
    scopeComponentCount = Some(1L),
    componentStatus = ConvergenceStatus.CONVERGED,
    method = PathStatisticsMethod.SAMPLED_SOURCES,
    sampleSize = 8,
    sampleSeed = Some(42L),
    effectiveDiameterPercentile = 0.9,
    reachablePairs = 312,
    averageDistance = Some(2.75),
    effectiveDiameter = Some(4.0),
    maxObservedDistance = Some(6),
    algorithmVersion = "sampled-bfs-v1",
    graphCompleteness = GraphCompleteness.COMPLETE,
    provenance = sparkProvenance
  )

  val temporalDelta: TemporalDelta = TemporalDelta(
    subjectId = researcherRef,
    metric = CollaborationMetric.PUBLICATION_COUNT,
    earlierWindowKey = early.windowKey,
    laterWindowKey = late.windowKey,
    earlierValue = None,
    laterValue = Some(2.0),
    comparable = true,
    limitations = Vector.empty,
    dataScope = DataScope.SYNTHETIC_FIXTURE,
    metricVersion = "collaboration-metrics-v1",
    provenance = sparkProvenance
  )

  val summaryText = "Synthetic researcher A has 2 publications in all known years 2015-2026."
  val summaryFacts: Vector[StableRef] =
    Vector(ref(coauthorEdgeId.value), researcherRef).sortBy(_.value)(using CodePointOrder.ordering)

  val summary: SemanticSummary = SemanticSummary(
    chunkId = ChunkId.of(
      researcherRef,
      "p6-fixture-1",
      SummaryDocumentType.RESEARCHER_PROFILE.token,
      None,
      summaryText
    ),
    subjectId = researcherRef,
    documentType = SummaryDocumentType.RESEARCHER_PROFILE,
    windowKey = Some(key),
    sourceVersion = "p6-fixture-1",
    text = summaryText,
    textHash = Hashing.textHash(summaryText),
    factIds = summaryFacts,
    generatorVersion = "summary-template-v1",
    templateVersion = "researcher-profile-v1",
    dataScope = DataScope.SYNTHETIC_FIXTURE,
    provenance = sparkProvenance
  )

  val hexA: String = "sha256:" + "a" * 64
  val hexB: String = "sha256:" + "b" * 64

  val exportTable: ExportTable = ExportTable(
    tableName = "coauthored_with_edge",
    schemaVersion = "coauthored-with-edge-v1",
    outputKind = OutputKind.ANALYTICAL_PARQUET,
    format = "parquet",
    columns = ExportColumn.fromSchema(CoauthoredWithEdge.columns),
    partitionKeys = Vector("windowKey"),
    partitionKeysPathOnly = true,
    keyColumns = Vector(
      ExportKeyColumn("edgeId", KeyRole.PRIMARY_ID, "COAUTHORED_WITH"),
      ExportKeyColumn("researcherA", KeyRole.FOREIGN_KEY, "Researcher"),
      ExportKeyColumn("researcherB", KeyRole.FOREIGN_KEY, "Researcher")
    ),
    partitions = Vector(
      ExportPartition(
        Vector(ExportPartitionValue("windowKey", key.value)),
        7,
        Vector(ExportFile("coauthored_with_edge/windowKey=all/part-00000.parquet", 7, hexA))
      )
    ),
    rowCount = 7,
    logicalContentDigest = hexB,
    intendedConsumers = Vector(
      IntendedConsumer(
        ConsumerTarget.NEPTUNE,
        ConsumerFormatStatus.NOT_CONVERTED,
        ConsumerVerificationStatus.UNVERIFIED
      ),
      IntendedConsumer(
        ConsumerTarget.S3_ANALYTICS,
        ConsumerFormatStatus.NOT_CONVERTED,
        ConsumerVerificationStatus.UNVERIFIED
      )
    )
  )

  val topicTable: ExportTable = exportTable.copy(
    tableName = "topic",
    schemaVersion = "topic-v1",
    columns = Vector(
      ExportColumn("topicId", "STRING", nullable = false),
      ExportColumn("name", "STRING", nullable = false)
    ),
    partitionKeys = Vector.empty,
    partitionKeysPathOnly = false,
    keyColumns = Vector(ExportKeyColumn("topicId", KeyRole.PRIMARY_ID, "Topic")),
    partitions = Vector.empty,
    rowCount = 0,
    emptyReason = Some("MISSING_SOURCE: the pinned sample has no topic source"),
    intendedConsumers = Vector.empty
  )

  val exportManifest: ExportManifest = ExportManifest(
    runId = runId,
    scratchCandidate = true,
    dataScope = DataScope.SYNTHETIC_FIXTURE,
    layout = "<root>/run_id=<runId>/<tableName>/windowKey=<windowKey>/part-*.parquet",
    windows = Vector(ExportWindow(allYears, 10, 8, 2, 0)),
    tables = Vector(exportTable, topicTable),
    conventions = Vector(
      "COAUTHORED_WITH is undirected; stored with researcherA < researcherB in code-point order",
      "undefined values are null plus a status column; never NaN or Infinity"
    ),
    provenance = sparkProvenance
  )

  /** Every Phase 6 record fixture with its golden name. */
  final class Entry[T](val name: String, val value: T)(using val codec: RecordCodec[T]):
    def encode: Either[Vector[scholarchain.core.validation.ValidationFinding], String] =
      Wire.encode(value)
    def decode(line: String): Either[Vector[scholarchain.core.validation.ValidationFinding], T] =
      Wire.decode[T](line)

  val entries: Vector[Entry[?]] = Vector(
    Entry("window-definition-v1", windowDefinition),
    Entry("graph-coverage-v1", coverage),
    Entry("capped-work-v1", cappedWork),
    Entry("mention-resolution-v1", resolution),
    Entry("mention-decision-link-v1", decisionLink),
    Entry("researcher-node-v1", researcherNode),
    Entry("work-node-v1", workNode),
    Entry("author-mention-node-v1", mentionNode),
    Entry("authored-edge-v1", authoredResolved),
    Entry("researcher-collaboration-metrics-v1", metrics),
    Entry("maximum-team-work-v1", maxTeamWork),
    Entry("coauthored-with-edge-v1", coauthoredEdge),
    Entry("coauthor-edge-support-v1", edgeSupport),
    Entry("pair-reconciliation-v1", reconciliation),
    Entry("graph-integrity-violation-v1", violation),
    Entry("stage-count-v1", stageCount),
    Entry("component-membership-v1", componentMembership),
    Entry("component-summary-v1", componentSummary),
    Entry("community-membership-v1", communityMembership),
    Entry("community-v1", community),
    Entry("cross-community-edge-v1", crossEdge),
    Entry("bridge-measure-v1", bridge),
    Entry("k-core-v1", kcore),
    Entry("path-evidence-v1", pathEvidence),
    Entry("path-statistics-v1", pathStatistics),
    Entry("temporal-delta-v1", temporalDelta),
    Entry("semantic-summary-v1", summary),
    Entry("export-manifest-v1", exportManifest)
  )
