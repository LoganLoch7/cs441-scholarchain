package scholarchain.core

import scholarchain.core.Fixtures.*
import scholarchain.core.enums.*
import scholarchain.core.id.*
import scholarchain.core.model.*
import scholarchain.core.provenance.Provenance
import scholarchain.core.time.TimeWindow
import scholarchain.core.validation.Normalize

/** Synthetic S2 fixtures; every identifier is invented for tests. */
object S2Fixtures:
  def ref(s: String): StableRef = right(StableRef.parse(s))

  val erProvenance: Provenance = matchDecision.provenance

  val orcidProvenance: Provenance = Provenance(
    SourceType.ORCID,
    sourceRecordId = Some(right(SourceRecordId.of(SourceType.ORCID, "0000-0002-1825-0097"))),
    snapshot = Some("fixture-snapshot-1"),
    inputRunIds = Vector.empty,
    step = "hadoop.orcid-normalize",
    stepVersion = "0.1.0",
    runId = runId
  )

  val ragProvenance: Provenance = Provenance(
    SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(upstreamRunId),
    step = "rag.answer",
    stepVersion = "0.1.0",
    runId = runId
  )

  val orcidId: ExternalIdentifier = ExternalIdentifier(
    IdentifierScheme.ORCID,
    "https://orcid.org/0000-0002-1825-0097",
    Some("0000-0002-1825-0097"),
    orcidProvenance
  )

  val researcher: CanonicalResearcher = CanonicalResearcher(
    researcherId = orcidResearcher,
    displayName = "Ada Example",
    externalIds = Vector(orcidId),
    memberMentionIds = Vector(mentionId(1)),
    identityConfidence = 0.95,
    identityStatus = MatchOutcome.ACCEPTED,
    policyVersion = "er-v1",
    provenance = erProvenance
  )

  val scRef: StableRef = ref(scResearcher.value)

  val link: IdentityLink = IdentityLink(
    linkId = IdentityLinkId.of(scResearcher, orcidRef, IdentityLinkType.SAME_AS, "er-v1"),
    fromId = scResearcher,
    toId = orcidRef,
    linkType = IdentityLinkType.SAME_AS,
    policyVersion = "er-v1",
    matchDecisionId = matchDecision.decisionId,
    runId = runId,
    provenance = erProvenance
  )

  val metrics: ResearcherMetrics = ResearcherMetrics(
    researcherId = orcidResearcher,
    publicationCount = 2,
    distinctCoauthorCount = 2,
    totalCoauthorOccurrences = 3,
    averageCoauthorsPerPaper = 1.5,
    maximumCoauthorsOnOnePaper = 2,
    maximumTeamWorkIds = Vector(workId),
    weightedDegree = 3.0,
    componentId = "cc-1",
    communityId = Some("community-17"),
    bridgeScore = Some(0.812),
    coreness = Some(2),
    windowStartYear = 2015,
    windowEndYear = 2026,
    metricVersion = "metrics-v1",
    provenance = derivedProvenance
  )

  val venue: Venue = Venue(
    ref("venue:conf/example"),
    "Example Conference",
    Normalize.name("Example Conference"),
    Vector.empty,
    dblpProvenance
  )

  val institution: Institution = Institution(
    institutionId = ref("institution:fixture-1"),
    name = "Example Institute",
    normalizedName = Normalize.name("Example Institute"),
    externalIds = Vector.empty,
    provenance = orcidProvenance
  )

  val topic: Topic = Topic(
    ref("topic:fixture-distributed-systems"),
    "Distributed Systems",
    Normalize.name("Distributed Systems"),
    Vector.empty,
    derivedProvenance
  )

  val node: GraphNode = GraphNode(
    nodeId = orcidRef,
    nodeClass = NodeClass.Researcher,
    label = Some("Ada Example"),
    properties = Map("componentId" -> "cc-1"),
    provenance = derivedProvenance
  )

  val coauthorProperties: Map[String, String] = Map(
    "jointPublicationCount" -> "3",
    "firstCollaborationYear" -> "2016",
    "lastCollaborationYear" -> "2024",
    "supportRef" -> "support:coauthor-fixture"
  )

  val graphEdge: GraphEdge = GraphEdge(
    edgeId = GraphEdgeId.of(
      EdgeClass.COAUTHORED_WITH,
      orcidRef,
      scRef,
      "er-v1",
      Vector(workId.value)
    ),
    fromId = orcidRef,
    edgeType = EdgeClass.COAUTHORED_WITH,
    toId = scRef,
    properties = coauthorProperties,
    policyVersion = "er-v1",
    evidenceIds = Vector(ref(workId.value)),
    provenance = derivedProvenance
  )

  val workRef: StableRef = ref(workId.value)
  val chunkText = "A bounded supporting excerpt."
  val chunkId: ChunkId = ChunkId.of(workRef, "fixture-snapshot-1", "abstract", Some(0), chunkText)

  val chunkEvidence: EvidenceItem = EvidenceItem(
    evidenceId = EvidenceId.of(
      EvidenceType.TEXT_CHUNK,
      Vector(workRef),
      Some(Hashing.textHash(chunkText)),
      runId
    ),
    evidenceType = EvidenceType.TEXT_CHUNK,
    subjectIds = Vector(workRef),
    workId = Some(workId),
    sourceUri = "s3://example-rag/chunks/fixture-0",
    chunkId = Some(chunkId),
    score = 0.842,
    text = Some(chunkText),
    textHash = Some(Hashing.textHash(chunkText)),
    producingRunId = runId,
    provenance = ragProvenance
  )

  val metricEvidence: EvidenceItem = EvidenceItem(
    evidenceId = EvidenceId.of(EvidenceType.METRIC, Vector(orcidRef), None, runId),
    evidenceType = EvidenceType.METRIC,
    subjectIds = Vector(orcidRef),
    sourceUri = "s3://example-graph/metrics/fixture",
    score = 1.0,
    producingRunId = runId,
    provenance = derivedProvenance
  )

  val bundle: EvidenceBundle = EvidenceBundle(
    ref("bundle:fixture-1"),
    ref("qry:fixture-1"),
    Vector(metricEvidence),
    Vector(chunkEvidence),
    ragProvenance
  )

  val plan: QueryPlan = QueryPlan(
    queryId = ref("qry:fixture-1"),
    operations = Vector(QueryOperation.RESEARCHER_RANKING, QueryOperation.BRIDGE_RANKING),
    researcherNames = Vector.empty,
    window = Some(TimeWindow(2015, 2026)),
    topic = Some("distributed systems"),
    rankingMetric = Some(CollaborationMetric.DISTINCT_COAUTHOR_COUNT),
    limit = 10,
    planVersion = "plan-v1",
    provenance = ragProvenance
  )

  val claim: AnswerClaim = AnswerClaim(
    claimId = ref("claim:fixture-1"),
    text = "The researcher has 2 distinct coauthors in the selected 2015 to 2026 window.",
    evidenceIds = Vector(metricEvidence.evidenceId),
    verificationStatus = VerificationStatus.VERIFIED,
    uncertainty = Some("Depends on the identity-resolution policy er-v1."),
    provenance = ragProvenance
  )

  val answer: AnswerResponse = AnswerResponse(
    queryId = ref("qry:fixture-1"),
    summary = "Fixture summary.",
    claims = Vector(claim),
    evidenceIds = Vector(metricEvidence.evidenceId),
    promptVersions = Map("synthesis" -> "prompt-v1"),
    modelVersions = Map("synthesis" -> "model-fixture"),
    graphRunId = upstreamRunId,
    provenance = ragProvenance
  )
