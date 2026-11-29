package scholarchain.storage.testkit

import scholarchain.core.enums.*
import scholarchain.core.id.*
import scholarchain.core.model.*
import scholarchain.core.port.{EmbeddingSpec, GraphRunInfo, VectorKey, VectorMetadata, VectorRecord}
import scholarchain.core.provenance.Provenance
import scholarchain.core.time.{TimeWindow, WindowInclusionRule, WindowKey}
import scholarchain.core.validation.Normalize
import scholarchain.storage.graph.GraphData
import scholarchain.storage.testkit.TestKit.right

/** Synthetic sample records. Every identifier, name, bucket and run is invented for these tests
  * (SYNTHETIC_FIXTURE); none names a real record.
  */
object Samples:
  val Policy = "er-v1"

  val exportRun: RunId = right(RunId.parse("run-3f1c2a4e-8b7d-4c6a-9e5f-0123456789ab"))
  val upstreamRun: RunId = right(RunId.parse("run-0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"))
  val converterRun: RunId = right(RunId.parse("run-7a1b2c3d-4e5f-4a6b-8c7d-0e1f2a3b4c5d"))
  val loadRun: RunId = right(RunId.parse("run-9f8e7d6c-5b4a-4c3d-9e2f-1a0b9c8d7e6f"))
  val otherRun: RunId = right(RunId.parse("run-11111111-2222-4333-8444-555555555555"))

  def ref(s: String): StableRef = right(StableRef.parse(s))

  val spark: Provenance = Provenance(
    SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(upstreamRun),
    step = "spark.collaboration-graph",
    stepVersion = "0.1.0",
    policyVersion = Some(Policy),
    runId = exportRun
  )

  val loadProvenance: Provenance = Provenance(
    SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(converterRun, exportRun),
    step = "storage.load.dynamodb",
    stepVersion = "storage-loader-v1",
    runId = loadRun
  )

  val ragProvenance: Provenance = Provenance(
    SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(upstreamRun),
    step = "rag.answer",
    stepVersion = "0.1.0",
    runId = exportRun
  )

  def window(start: Int, end: Int): WindowKey =
    right(WindowKey.of(WindowInclusionRule.VALID_YEAR_INCLUSIVE_V1, TimeWindow(start, end)))

  val early: WindowKey = window(2015, 2020)
  val late: WindowKey = window(2021, 2026)

  // ---- works, venues, mentions ----

  /** Eight works in two venues, in code-point order. */
  val workIds: Vector[WorkId] =
    (0 until 8).toVector
      .map(i => right(WorkId.dblp(s"conf/sample${i % 2}/Paper$i")))
      .sortBy(_.value)(using CodePointOrder.ordering)

  def workNode(id: WorkId, year: Option[Int] = Some(2018)): WorkNode = WorkNode(
    workId = id,
    title = s"Sample title of ${id.value}",
    year = year,
    venueId = ReferenceEntityIds.dblpVenue(id),
    mentionCount = 3,
    distinctResolvedResearchers = 2,
    duplicateResolvedMentions = 0,
    unresolvedMentions = 1,
    teamObserved = 3,
    provenance = spark
  )

  val works: Vector[WorkNode] = workIds.map(workNode(_))
  val venueIds: Vector[StableRef] = workIds.flatMap(ReferenceEntityIds.dblpVenue).distinct

  val venues: Vector[Venue] = venueIds.map { id =>
    val name = s"Sample Venue ${id.value.takeRight(7)}"
    Venue(id, name, Normalize.name(name), Vector.empty, spark)
  }

  def mentionId(work: WorkId, position: Int): AuthorMentionId = right(
    AuthorMentionId.of(work, position)
  )

  // ---- researchers ----

  /** Eight researchers; `researcher(i)` is anchored at mention 1 of work `i`. */
  val researcherIds: Vector[ResearcherId] =
    workIds.map(w => ResearcherId.scholarChain(Policy, mentionId(w, 1)))

  def researcherNode(id: ResearcherId, name: String): ResearcherNode =
    ResearcherNode(id, name, MatchOutcome.ACCEPTED, 0.9, 2, Policy, spark)

  /** Researchers 0 and 1 share the display name "Ada Example" (a name lookup returns both). */
  val researchers: Vector[ResearcherNode] = researcherIds.zipWithIndex.map { (id, i) =>
    researcherNode(id, if i < 2 then "Ada Example" else s"Sample Person $i")
  }

  val unresolvedMention: AuthorMentionNode = AuthorMentionNode(
    mentionId(workIds(0), 3),
    workIds(0),
    3,
    "C. Unmatched",
    Normalize.name("C. Unmatched"),
    UnresolvedReason.NOT_IN_ANY_CANONICAL_RESEARCHER,
    spark
  )

  // ---- authored ----

  def authoredResolved(researcher: ResearcherId, work: WorkId): AuthoredEdge =
    val from = ref(researcher.value)
    AuthoredEdge(
      edgeId = AuthoredEdgeId.of(from, work, Policy),
      fromId = from,
      workId = work,
      primaryMentionId = mentionId(work, 1),
      mentionCount = 1,
      resolution = MentionResolutionStatus.RESOLVED,
      identityStatus = Some(MatchOutcome.ACCEPTED),
      identityConfidence = Some(0.9),
      year = Some(2018),
      matchDecisionCount = 1,
      policyVersion = Policy,
      provenance = spark
    )

  val authoredUnresolved: AuthoredEdge =
    val from = ref(unresolvedMention.mentionId.value)
    AuthoredEdge(
      edgeId = AuthoredEdgeId.of(from, workIds(0), Policy),
      fromId = from,
      workId = workIds(0),
      primaryMentionId = unresolvedMention.mentionId,
      mentionCount = 1,
      resolution = MentionResolutionStatus.UNRESOLVED,
      year = Some(2018),
      matchDecisionCount = 0,
      policyVersion = Policy,
      provenance = spark
    )

  /** Researcher 0 authored works 0..3; researcher 1 authored work 0; plus the unresolved mention.
    */
  val authored: Vector[AuthoredEdge] =
    (0 until 4).toVector.map(i => authoredResolved(researcherIds(0), workIds(i))) ++
      Vector(authoredResolved(researcherIds(1), workIds(0)), authoredUnresolved)

  // ---- coauthorship ----

  def coauthored(x: ResearcherId, y: ResearcherId, key: WindowKey, count: Int): CoauthoredWithEdge =
    val pair = CanonicalPair.of(x, y).getOrElse(throw AssertionError("self pair"))
    val id = CoauthorEdgeId.of(pair, key.window, Policy)
    CoauthoredWithEdge(
      edgeId = id,
      researcherA = pair.a,
      researcherB = pair.b,
      windowKey = key,
      jointPublicationCount = count.toLong,
      firstCollaborationYear = key.window.startYear,
      lastCollaborationYear = key.window.endYear,
      representativeWorkIds = workIds.take(math.min(5, count)),
      representativeWorkLimit = 5,
      supportRef = CoauthoredWithEdge.supportRefFor(id),
      graphCompleteness = GraphCompleteness.COMPLETE,
      policyVersion = Policy,
      provenance = spark
    )

  def supportOf(e: CoauthoredWithEdge): Vector[CoauthorEdgeSupport] =
    workIds.take(e.jointPublicationCount.toInt).map { w =>
      CoauthorEdgeSupport(e.edgeId, e.windowKey, w, e.windowKey.window.startYear, spark)
    }

  private def r(i: Int): ResearcherId = researcherIds(i)

  /** EARLY window: the chain 0-1-2-3-4 (counts 3, 1, 2, 1), the shortcut 0-2 (count 1) and the
    * extra edge 0-5 (count 3); researchers 6 and 7 are isolated. LATE window: only 0-1 (count 2).
    */
  val coauthoredEarly: Vector[CoauthoredWithEdge] = Vector(
    coauthored(r(0), r(1), early, 3),
    coauthored(r(1), r(2), early, 1),
    coauthored(r(2), r(3), early, 2),
    coauthored(r(3), r(4), early, 1),
    coauthored(r(0), r(2), early, 1),
    coauthored(r(0), r(5), early, 3)
  )
  val coauthoredLate: Vector[CoauthoredWithEdge] = Vector(coauthored(r(0), r(1), late, 2))
  val coauthoredAll: Vector[CoauthoredWithEdge] = coauthoredEarly ++ coauthoredLate

  def edgeBetween(i: Int, j: Int, key: WindowKey): CoauthoredWithEdge =
    coauthoredAll
      .find(e => e.windowKey == key && Set(e.researcherA, e.researcherB) == Set(r(i), r(j)))
      .getOrElse(throw AssertionError(s"no sample edge $i-$j"))

  // ---- affiliation / topic ----

  val institutionId: StableRef = right(ReferenceEntityIds.rorInstitution("05dxps055"))
  val institution: Institution = Institution(
    institutionId = institutionId,
    name = "Example Institute",
    normalizedName = Normalize.name("Example Institute"),
    countryCode = Some("US"),
    externalIds = Vector.empty,
    provenance = spark
  )

  val topicId: StableRef = right(ReferenceEntityIds.openAlexTopic("T10001"))
  val topic: Topic =
    Topic(
      topicId,
      "Distributed Systems",
      Normalize.name("Distributed Systems"),
      Vector.empty,
      spark
    )

  def relation(
      from: StableRef,
      edgeType: EdgeClass,
      to: StableRef,
      evidence: Vector[StableRef]
  ): GraphEdgeV2 =
    val id = GraphEdgeIdV2.of(edgeType, from, to, "enrichment-v1", None)
    val sorted = evidence.sortBy(_.value)(using CodePointOrder.ordering)
    GraphEdgeV2(
      edgeId = id,
      fromId = from,
      edgeType = edgeType,
      toId = to,
      properties = Map("assertionBasis" -> "SYNTHETIC"),
      policyVersion = "enrichment-v1",
      evidenceCount = sorted.size.toLong,
      representativeLimit = GraphEdgeV2.DefaultRepresentativeLimit,
      representativeEvidenceIds =
        GraphEdgeV2.representativesFor(sorted, GraphEdgeV2.DefaultRepresentativeLimit),
      evidenceSetDigest = right(GraphEdgeV2.evidenceSetDigest(sorted)),
      evidenceRef = GraphEdgeV2.evidenceRefFor(id),
      provenance = spark
    )

  val evidenceIds: Vector[StableRef] =
    Vector(ref("orcid-person:p1"), ref("orcid-person:p2"), ref("orcid-person:p3"))

  val affiliation: GraphEdgeV2 =
    relation(ref(r(0).value), EdgeClass.AFFILIATED_WITH, institutionId, evidenceIds)
  val hasTopic: GraphEdgeV2 =
    relation(ref(r(0).value), EdgeClass.HAS_TOPIC, topicId, evidenceIds.take(1))

  def evidenceOf(e: GraphEdgeV2, ids: Vector[StableRef]): Vector[GraphEdgeEvidence] =
    ids.map(GraphEdgeEvidence(e.edgeId, e.edgeType, e.windowKey, _, spark))

  // ---- the sample graph ----

  val graphInfo: GraphRunInfo = GraphRunInfo(
    graphRunId = loadRun,
    sourceExportRunId = exportRun,
    windows = Vector(early, late),
    policyVersion = Policy,
    dataScope = DataScope.SYNTHETIC_FIXTURE,
    scratchCandidate = true
  )

  val graph: GraphData = GraphData(
    info = graphInfo,
    researchers = researchers,
    works = works,
    authorMentions = Vector(unresolvedMention),
    venues = venues,
    institutions = Vector(institution),
    topics = Vector(topic),
    authored = authored,
    coauthored = coauthoredAll,
    support = coauthoredAll.flatMap(supportOf),
    relations = Vector(affiliation, hasTopic),
    evidence = evidenceOf(affiliation, evidenceIds) ++ evidenceOf(hasTopic, evidenceIds.take(1))
  )

  // ---- operational records ----

  val ledgerStarted: RunLedgerEntry = RunLedgerEntry(
    runId = loadRun,
    step = "storage.load.dynamodb",
    attempt = 1,
    loadKey = "researcher_collaboration_metrics",
    contentHash = "sha256:" + "d" * 64,
    status = RunStepStatus.STARTED,
    counts = Map.empty,
    retries = 0,
    failures = Vector.empty,
    version = 1,
    provenance = loadProvenance
  )

  val ledgerSucceeded: RunLedgerEntry =
    ledgerStarted.copy(
      status = RunStepStatus.SUCCEEDED,
      counts = Map("rowsLoaded" -> 5L),
      version = 2
    )

  val artifact: ArtifactRecord = ArtifactRecord(
    runId = converterRun,
    s3Uri = "s3://sample-graph/graph/runs/exchange/load-exchange-manifest.json",
    sha256Hex = "e" * 64,
    sizeBytes = 2048,
    schemaVersion = "load-exchange-manifest-v1",
    sourceRunId = Some(exportRun),
    kind = "load-exchange-manifest"
  )

  val T0: Long = TestKit.T0.getEpochSecond

  val entityLink: EntityLinkEntry = EntityLinkEntry(
    graphRunId = loadRun,
    nameKey = "ada example",
    candidates = Vector(EntityLinkCandidate(r(0), "Ada Example", MatchOutcome.ACCEPTED, 0.9)),
    truncated = false,
    templateId = "graph.researchers-by-name.v1",
    resolvedAtEpochSeconds = T0,
    expiresAtEpochSeconds = T0 + 3600
  )

  val sessionId: SessionId = right(SessionId.parse("ses-2b3c4d5e-6f70-4a1b-8c2d-3e4f5a6b7c8d"))

  val session: QuerySession = QuerySession(
    sessionId = sessionId,
    version = 1,
    graphRunId = loadRun,
    turns = Vector(SessionTurn(ref("qry:sample-1"), Some(ref("bundle:sample-1")), T0)),
    createdAtEpochSeconds = T0,
    updatedAtEpochSeconds = T0,
    expiresAtEpochSeconds = T0 + 1800
  )

  def nextTurn(s: QuerySession, n: Int): QuerySession =
    s.copy(
      version = s.version + 1,
      turns =
        s.turns :+ SessionTurn(ref(s"qry:sample-follow-$n"), None, s.updatedAtEpochSeconds + 10),
      updatedAtEpochSeconds = s.updatedAtEpochSeconds + 10,
      expiresAtEpochSeconds = s.expiresAtEpochSeconds + 10
    )

  private val subject: StableRef = ref(r(0).value)

  val metricEvidence: EvidenceItem = EvidenceItem(
    evidenceId = EvidenceId.of(EvidenceType.METRIC, Vector(subject), None, exportRun),
    evidenceType = EvidenceType.METRIC,
    subjectIds = Vector(subject),
    sourceUri = "s3://sample-graph/metrics/sample",
    score = 1.0,
    producingRunId = exportRun,
    provenance = spark
  )

  def bundle(id: String, score: Double = 1.0): EvidenceBundle = EvidenceBundle(
    ref(id),
    ref("qry:sample-1"),
    Vector(metricEvidence.copy(score = score)),
    Vector.empty,
    ragProvenance
  )

  // ---- researcher metric rows (shapes of the accepted Phase 6 records) ----

  def metrics(id: ResearcherId, key: WindowKey): CollaborationMetrics = CollaborationMetrics(
    researcherId = id,
    windowKey = key,
    identityStatus = MatchOutcome.ACCEPTED,
    identityConfidence = 0.9,
    publicationCount = 2,
    coauthorOccurrencesObserved = 5,
    coauthorOccurrencesResolved = 3,
    unresolvedMentionContribution = 2,
    averageCoauthorsObserved = 2.5,
    averageCoauthorsResolved = 1.5,
    maximumCoauthorsObserved = 3,
    maximumCoauthorsResolved = 2,
    maximumTeamWorkCount = 1,
    maximumTeamRepresentativeWorkIds = Vector(workIds(0)),
    maximumTeamRepresentativeLimit = 5,
    cappedWorkCount = 0,
    cappedResolvedCoauthorOccurrences = 0,
    distinctResolvedCoauthors = 2,
    weightedDegree = 3,
    graphCompleteness = GraphCompleteness.COMPLETE,
    metricVersion = "collaboration-metrics-v1",
    policyVersion = Policy,
    provenance = spark
  )

  def component(id: ResearcherId, key: WindowKey): ComponentMembership = ComponentMembership(
    id,
    key,
    ComponentId.of(key, "min-label-v1", r(0)),
    ConvergenceStatus.CONVERGED,
    GraphCompleteness.COMPLETE,
    spark
  )

  private val lpa = LabelPropagationParameters(1.0, 20, 4)

  def communityId(key: WindowKey, minimumMember: ResearcherId): CommunityId =
    CommunityId.of(key, LabelPropagation.AlgorithmVersion, lpa.digest, minimumMember)

  def community(id: ResearcherId, key: WindowKey, status: CommunityStatus): CommunityMembership =
    CommunityMembership(
      id,
      key,
      communityId(key, r(0)),
      status,
      CommunityAssignmentSource.LABEL_PROPAGATION,
      GraphCompleteness.COMPLETE,
      spark
    )

  def bridge(id: ResearcherId, key: WindowKey, status: CommunityStatus): BridgeMeasure =
    BridgeMeasure(
      researcherId = id,
      windowKey = key,
      communityId = communityId(key, r(0)),
      communityStatus = status,
      assignmentSource = CommunityAssignmentSource.LABEL_PROPAGATION,
      weighting = ParticipationWeighting.UNWEIGHTED_EDGE_COUNT,
      degree = 4,
      crossCommunityDegree = 2,
      distinctNeighbouringCommunities = 2,
      participationCoefficient = Some(0.625),
      participationStatus = ParticipationStatus.DEFINED,
      graphCompleteness = GraphCompleteness.COMPLETE,
      provenance = spark
    )

  def kCore(id: ResearcherId, key: WindowKey): KCore = KCore(
    researcherId = id,
    windowKey = key,
    coreness = Some(2),
    degree = 4,
    status = ConvergenceStatus.CONVERGED,
    iterations = 3,
    iterationCap = 20,
    algorithmVersion = "kcore-hindex-v1",
    graphCompleteness = GraphCompleteness.COMPLETE,
    provenance = spark
  )

  /** All five kinds of one researcher and window. */
  def metricRows(
      id: ResearcherId,
      key: WindowKey,
      status: CommunityStatus = CommunityStatus.CONVERGED
  ): Vector[ResearcherMetricRow] = Vector(
    ResearcherMetricRow.Metrics(metrics(id, key)),
    ResearcherMetricRow.Component(component(id, key)),
    ResearcherMetricRow.CommunityMember(community(id, key, status)),
    ResearcherMetricRow.Bridge(bridge(id, key, status)),
    ResearcherMetricRow.Core(kCore(id, key))
  )

  // ---- vectors ----

  val spec: EmbeddingSpec = EmbeddingSpec(
    modelId = "sample-embed",
    dimension = 4,
    dataType = VectorDataType.FLOAT32,
    distance = VectorDistance.COSINE,
    normalized = true,
    specVersion = "embedding-spec-sample-1"
  )

  def unit(values: Double*): Vector[Float] =
    val norm = math.sqrt(values.map(v => v * v).sum)
    values.toVector.map(v => (v / norm).toFloat)

  /** A valid profile vector of researcher `i`; `text` distinguishes content under one key. */
  def vector(
      i: Int,
      values: Vector[Float] = Vector.empty,
      text: String = "",
      topics: Vector[StableRef] = Vector.empty,
      key: WindowKey = early,
      dataset: String = "sample-snapshot-1"
  ): VectorRecord =
    val subjectId = ref(r(i % researcherIds.size).value)
    val body = if text.isEmpty then s"Synthetic profile text number $i." else text
    val chunk = ChunkId.of(
      subjectId,
      s"sample-$i",
      SummaryDocumentType.RESEARCHER_PROFILE.token,
      None,
      s"profile $i"
    )
    VectorRecord(
      VectorKey.fromChunk(chunk),
      if values.isEmpty then unit(1.0, (i % 7).toDouble + 1.0, (i % 3).toDouble, 0.5) else values,
      VectorMetadata(
        subjectId = subjectId,
        documentType = SummaryDocumentType.RESEARCHER_PROFILE.token,
        researcherIds = Vector(r(i % researcherIds.size)),
        windowKey = Some(key),
        windowStartYear = Some(key.window.startYear),
        windowEndYear = Some(key.window.endYear),
        topicIds = topics,
        institutionIds = Vector.empty,
        communityId = None,
        sourceDataset = dataset,
        sourceVersion = "sample-analysis-v1",
        dataScope = DataScope.SYNTHETIC_FIXTURE,
        textS3Uri = s"s3://sample-rag/semantic-context/runs/texts/chunk-$i.txt",
        textHash = Hashing.textHash(body),
        embeddingModel = spec.modelLabel,
        runId = loadRun
      )
    )
