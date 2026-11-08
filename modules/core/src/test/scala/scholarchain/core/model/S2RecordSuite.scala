package scholarchain.core.model

import scholarchain.core.{Fixtures, S2Fixtures}
import scholarchain.core.enums.*
import scholarchain.core.id.{IdentityLinkId, ResearcherId}
import scholarchain.core.time.TimeWindow
import scholarchain.core.validation.FindingCode

class S2RecordSuite extends munit.FunSuite:
  import S2Fixtures.*

  private def codes(fs: Vector[scholarchain.core.validation.ValidationFinding]) =
    fs.map(_.code).toSet

  test("all S2 fixtures are valid"):
    assertEquals(CanonicalResearcher.validate(researcher), Vector.empty)
    assertEquals(IdentityLink.validate(link), Vector.empty)
    assertEquals(ResearcherMetrics.validate(metrics), Vector.empty)
    assertEquals(GraphEdge.validate(graphEdge), Vector.empty)
    assertEquals(EvidenceBundle.validate(bundle), Vector.empty)
    assertEquals(QueryPlan.validate(plan), Vector.empty)
    assertEquals(AnswerResponse.validate(answer), Vector.empty)

  test("CanonicalResearcher: confidence range and ORCID evidence for an ORCID-based ID"):
    assert(
      codes(CanonicalResearcher.validate(researcher.copy(identityConfidence = 1.2)))
        .contains(FindingCode.CONFIDENCE_OUT_OF_RANGE)
    )
    assert(CanonicalResearcher.validate(researcher.copy(externalIds = Vector.empty)).nonEmpty)
    assert(
      CanonicalResearcher.validate(researcher.copy(identityStatus = MatchOutcome.REJECTED)).nonEmpty
    )
    val sc = researcher.copy(researcherId = Fixtures.scResearcher, externalIds = Vector.empty)
    assertEquals(CanonicalResearcher.validate(sc), Vector.empty, "a ScholarChain ID needs no ORCID")

  test("identity evidence arriving later is a link record; the issued ID is not rewritten"):
    // The ScholarChain identity issued first stays as it is; the ORCID is linked to it.
    assertEquals(link.fromId, Fixtures.scResearcher)
    assert(ResearcherId.parse(link.fromId.value).isRight)
    val tampered = link.copy(fromId = Fixtures.orcidResearcher)
    assert(codes(IdentityLink.validate(tampered)).contains(FindingCode.MALFORMED_STABLE_ID))
    val sameAsNonResearcher = link.copy(
      toId = S2Fixtures.workRef,
      linkId = IdentityLinkId.of(link.fromId, S2Fixtures.workRef, IdentityLinkType.SAME_AS, "er-v1")
    )
    assert(
      codes(IdentityLink.validate(sameAsNonResearcher)).contains(FindingCode.INVARIANT_VIOLATED)
    )
    assert(IdentityLink.validate(link.copy(runId = Fixtures.upstreamRunId)).nonEmpty)

  test("ResearcherMetrics: inverted window, impossible counts, non-finite values"):
    val inverted = metrics.copy(windowStartYear = 2027)
    assert(codes(ResearcherMetrics.validate(inverted)).contains(FindingCode.TIME_WINDOW_INVERTED))
    assert(
      ResearcherMetrics.validate(metrics.copy(distinctCoauthorCount = 4)).nonEmpty,
      "C_r > T_r"
    )
    assert(ResearcherMetrics.validate(metrics.copy(maximumCoauthorsOnOnePaper = 9)).nonEmpty)
    assert(ResearcherMetrics.validate(metrics.copy(weightedDegree = Double.NaN)).nonEmpty)
    assert(ResearcherMetrics.validate(metrics.copy(maximumTeamWorkIds = Vector.empty)).nonEmpty)

  test("COAUTHORED_WITH graph edges: canonical endpoints and required properties (README:664)"):
    val reversed = graphEdge.copy(fromId = graphEdge.toId, toId = graphEdge.fromId)
    assert(codes(GraphEdge.validate(reversed)).contains(FindingCode.PAIR_ORDER_INVALID))
    for key <- GraphEdge.CoauthorRequired do
      val e = graphEdge.copy(properties = graphEdge.properties - key)
      assert(codes(GraphEdge.validate(e)).contains(FindingCode.INVARIANT_VIOLATED), key)
    val noSupport = graphEdge.copy(properties = graphEdge.properties - "supportRef")
    assert(GraphEdge.validate(noSupport).nonEmpty)
    val badYears =
      graphEdge.copy(properties = graphEdge.properties + ("firstCollaborationYear" -> "2025"))
    assert(GraphEdge.validate(badYears).nonEmpty)
    val zero = graphEdge.copy(properties = graphEdge.properties + ("jointPublicationCount" -> "0"))
    assert(GraphEdge.validate(zero).nonEmpty)
    val otherEvidence =
      graphEdge.copy(evidenceIds = Vector(S2Fixtures.ref("dblp:conf/example/Other")))
    assert(codes(GraphEdge.validate(otherEvidence)).contains(FindingCode.MALFORMED_STABLE_ID))

  test("EvidenceItem: text hash, chunk and path requirements"):
    val tampered = chunkEvidence.copy(text = Some("changed"))
    assert(EvidenceItem.validate(tampered).nonEmpty)
    assert(EvidenceItem.validate(chunkEvidence.copy(chunkId = None)).nonEmpty)
    val path = metricEvidence.copy(evidenceType = EvidenceType.GRAPH_PATH)
    assert(codes(EvidenceItem.validate(path)).contains(FindingCode.MALFORMED_STABLE_ID))
    assert(EvidenceItem.validate(path).exists(_.field == "graphPath"))

  test("EvidenceBundle keeps graph evidence and semantic context apart (README:1530, 1534)"):
    val mixed =
      bundle.copy(graphEvidence = Vector(chunkEvidence), semanticContext = Vector(metricEvidence))
    assertEquals(EvidenceBundle.validate(mixed).count(_.code == FindingCode.INVARIANT_VIOLATED), 2)
    val dup = bundle.copy(graphEvidence = Vector(metricEvidence, metricEvidence))
    assert(EvidenceBundle.validate(dup).nonEmpty)

  test("QueryPlan: operations, limit, window and ranking metric"):
    assert(QueryPlan.validate(plan.copy(operations = Vector.empty)).nonEmpty)
    assert(QueryPlan.validate(plan.copy(limit = 0)).nonEmpty)
    val inverted = plan.copy(window = Some(TimeWindow(2026, 2015)))
    assert(codes(QueryPlan.validate(inverted)).contains(FindingCode.TIME_WINDOW_INVERTED))
    assert(QueryPlan.validate(plan.copy(rankingMetric = None)).nonEmpty)

  test("AnswerClaim and AnswerResponse: evidence citation and uncertainty"):
    assert(AnswerClaim.validate(claim.copy(evidenceIds = Vector.empty)).nonEmpty)
    val unsupported = claim.copy(
      evidenceIds = Vector.empty,
      verificationStatus = VerificationStatus.UNSUPPORTED,
      uncertainty = Some("No evidence found.")
    )
    assertEquals(AnswerClaim.validate(unsupported), Vector.empty)
    val partial =
      claim.copy(verificationStatus = VerificationStatus.PARTIALLY_SUPPORTED, uncertainty = None)
    assert(AnswerClaim.validate(partial).nonEmpty)
    val dangling = answer.copy(evidenceIds = Vector.empty)
    assert(AnswerResponse.validate(dangling).exists(_.field.startsWith("claims[0]")))
