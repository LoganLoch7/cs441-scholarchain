package scholarchain.core.p6

import scala.util.Random

import scholarchain.core.Fixtures
import scholarchain.core.P6Fixtures.*
import scholarchain.core.enums.{GraphCompleteness, MatchOutcome}
import scholarchain.core.id.*
import scholarchain.core.model.*
import scholarchain.core.model.CollaborationReference.{Mention, Work}
import scholarchain.core.time.WindowKey
import scholarchain.core.validation.FindingCode

/** D1 / D7 metric contract: populations, per-work deduplication, formulas, invariants and the
  * windowed coauthor edge. Synthetic fixtures only.
  */
class AnalyticsMetricsSuite extends munit.FunSuite:
  private def wid(k: String): WorkId = Fixtures.right(WorkId.dblp(s"conf/synth/$k"))
  private def mid(w: WorkId, p: Int): AuthorMentionId = Fixtures.right(AuthorMentionId.of(w, p))
  private val anchorWork = wid("Anchor")
  private val ids: Vector[ResearcherId] = (1 to 5).toVector
    .map(i => ResearcherId.scholarChain("er-v1", mid(anchorWork, i)))
    .sortBy(_.value)(using CodePointOrder.ordering)
  private val (ra, rb, rc, rd, re) = (ids(0), ids(1), ids(2), ids(3), ids(4))

  private def work(k: String, year: Option[Int], rs: Option[ResearcherId]*): Work =
    val w = wid(k)
    Work(w, year, rs.toVector.zipWithIndex.map((r, i) => Mention(mid(w, i + 1), r)))

  // w1: A, B, C, unresolved, A again (duplicate); w2: A, B, unresolved; w3: five researchers
  // (capped at 4); w4: unknown year; w5: outside the window.
  private val works = Vector(
    work("W1", Some(2016), Some(ra), Some(rb), Some(rc), None, Some(ra)),
    work("W2", Some(2018), Some(ra), Some(rb), None),
    work("W3", Some(2021), Some(ra), Some(rb), Some(rc), Some(rd), Some(re)),
    work("W4", None, Some(ra), Some(rb)),
    work("W5", Some(2030), Some(ra), Some(rc))
  )
  private val result = CollaborationReference.compute(works, key, maxPairExpansionTeamSize = 4)

  private def toMetrics(r: ResearcherId, t: CollaborationReference.ResearcherTotals) =
    val limit = 2
    CollaborationMetrics(
      researcherId = r,
      windowKey = key,
      identityStatus = MatchOutcome.CONFLICT,
      identityConfidence = 0.5,
      publicationCount = t.publicationCount,
      coauthorOccurrencesObserved = t.coauthorOccurrencesObserved,
      coauthorOccurrencesResolved = t.coauthorOccurrencesResolved,
      unresolvedMentionContribution = t.unresolvedMentionContribution,
      averageCoauthorsObserved = t.coauthorOccurrencesObserved.toDouble / t.publicationCount,
      averageCoauthorsResolved = t.coauthorOccurrencesResolved.toDouble / t.publicationCount,
      maximumCoauthorsObserved = t.maximumCoauthorsObserved,
      maximumCoauthorsResolved = t.maximumCoauthorsResolved,
      maximumTeamWorkCount = t.maximumTeamWorkIds.size.toLong,
      maximumTeamRepresentativeWorkIds = t.maximumTeamWorkIds.take(limit),
      maximumTeamRepresentativeLimit = limit,
      cappedWorkCount = t.cappedWorkCount,
      cappedResolvedCoauthorOccurrences = t.cappedResolvedCoauthorOccurrences,
      distinctResolvedCoauthors = t.distinctResolvedCoauthors,
      weightedDegree = t.weightedDegree,
      graphCompleteness = GraphCoverage.completenessFor(result.cappedWorks.size.toLong),
      metricVersion = "collaboration-metrics-v1",
      policyVersion = "er-v1",
      provenance = sparkProvenance
    )

  test("per-work deduplication: R(w), U(w), duplicate resolved mentions, teamObserved"):
    val t = CollaborationReference.team(works(0))
    assertEquals(t.resolved, Vector(ra, rb, rc))
    assertEquals(t.unresolved, Vector(mid(wid("W1"), 4)))
    assertEquals(t.duplicateResolvedMentions, 1)
    assertEquals(t.teamObserved, 4)

  test("window population: unknown-year works excluded and counted; outside works counted"):
    assertEquals(result.worksInWindow, 3L)
    assertEquals(result.excludedUnknownYear, 1L)
    assertEquals(result.worksOutsideWindow, 1L)
    assertEquals(result.cappedWorks, Vector(wid("W3")))

  test("researcher A: P, T, T_res, T_unres, M, M_res, capped contribution, C and W"):
    val a = result.researchers(ra)
    assertEquals(a.publicationCount, 3L)
    assertEquals(a.coauthorOccurrencesObserved, 9L) // 3 + 2 + 4
    assertEquals(a.coauthorOccurrencesResolved, 7L) // 2 + 1 + 4
    assertEquals(a.unresolvedMentionContribution, 2L)
    assertEquals(a.maximumCoauthorsObserved, 4L)
    assertEquals(a.maximumCoauthorsResolved, 4L)
    assertEquals(a.maximumTeamWorkIds, Vector(wid("W3")))
    assertEquals(a.cappedWorkCount, 1L)
    assertEquals(a.cappedResolvedCoauthorOccurrences, 4L)
    assertEquals(a.distinctResolvedCoauthors, 2L) // B and C; W3 is capped
    assertEquals(a.weightedDegree, 3L) // AB twice, AC once
    assertNotEquals(a.coauthorOccurrencesObserved, a.weightedDegree) // T = W is never required

  test("edges: resolved only, canonical order, distinct works, capped works excluded"):
    val ab = CanonicalPair.of(ra, rb).get
    assertEquals(result.edges(ab), Vector((wid("W1"), 2016), (wid("W2"), 2018)))
    assertEquals(result.edges.size, 3)
    assert(result.edges.keys.forall(p => p.a != rd && p.b != rd))

  test("every reference metric row passes the contract invariants"):
    result.researchers.foreach((r, t) =>
      assertEquals(CollaborationMetrics.validate(toMetrics(r, t)), Vector.empty, r.value)
    )
    val a = toMetrics(ra, result.researchers(ra))
    assertEquals(a.graphCompleteness, GraphCompleteness.INCOMPLETE_EXPANSION_CAP)

  test("randomized synthetic populations always satisfy the invariants"):
    val rnd = Random(20261111L)
    val pool = Vector(ra, rb, rc, rd, re)
    for round <- 1 to 200 do
      val ws = (1 to rnd.between(1, 8)).toVector.map { i =>
        val n = rnd.between(1, 7)
        val year = Option.when(rnd.nextInt(6) != 0)(rnd.between(2013, 2029))
        work(
          s"R$round-$i",
          year,
          Vector.fill(n)(Option.when(rnd.nextInt(4) != 0)(pool(rnd.nextInt(5))))*
        )
      }
      val k: WindowKey = key
      val res = CollaborationReference.compute(ws, k, maxPairExpansionTeamSize = rnd.between(2, 5))
      val complete = res.cappedWorks.isEmpty
      res.researchers.foreach { (r, t) =>
        val m = toMetrics(r, t).copy(graphCompleteness =
          GraphCoverage.completenessFor(
            res.cappedWorks.size.toLong
          )
        )
        assertEquals(CollaborationMetrics.validate(m), Vector.empty, s"round $round ${r.value}")
        if complete then assertEquals(t.weightedDegree, t.coauthorOccurrencesResolved)
      }

  private def fields(m: CollaborationMetrics) = CollaborationMetrics.validate(m).map(_.field).toSet

  test("fixture is valid; T != W across populations is allowed"):
    assertEquals(CollaborationMetrics.validate(metrics), Vector.empty)
    assert(metrics.coauthorOccurrencesObserved != metrics.weightedDegree)

  test("each formula invariant is enforced"):
    assert(fields(metrics.copy(unresolvedMentionContribution = 1))("coauthorOccurrencesObserved"))
    assert(fields(metrics.copy(averageCoauthorsObserved = 2.4))("averageCoauthorsObserved"))
    assert(fields(metrics.copy(averageCoauthorsResolved = 1.0))("averageCoauthorsResolved"))
    assert(fields(metrics.copy(maximumCoauthorsResolved = 4))("maximumCoauthorsResolved"))
    assert(fields(metrics.copy(maximumCoauthorsObserved = 2))("maximumCoauthorsObserved"))
    assert(fields(metrics.copy(maximumTeamWorkCount = 3))("maximumTeamWorkCount"))
    assert(fields(metrics.copy(maximumTeamWorkCount = 2))("maximumTeamRepresentativeWorkIds"))
    assert(fields(metrics.copy(weightedDegree = 2))("weightedDegree"))
    assert(fields(metrics.copy(distinctResolvedCoauthors = 4))("distinctResolvedCoauthors"))
    assert(fields(metrics.copy(distinctResolvedCoauthors = 1))("distinctResolvedCoauthors"))
    assert(fields(metrics.copy(publicationCount = 0))("publicationCount"))
    assert(fields(metrics.copy(identityStatus = MatchOutcome.REJECTED))("identityStatus"))
    assert(fields(metrics.copy(identityConfidence = 1.5))("identityConfidence"))

  test("capped contribution: W = T_res - capped, and COMPLETE forbids capped works"):
    val capped = metrics.copy(
      cappedWorkCount = 1,
      cappedResolvedCoauthorOccurrences = 1,
      weightedDegree = 2,
      graphCompleteness = GraphCompleteness.INCOMPLETE_EXPANSION_CAP
    )
    assertEquals(CollaborationMetrics.validate(capped), Vector.empty)
    assert(fields(capped.copy(graphCompleteness = GraphCompleteness.COMPLETE))("graphCompleteness"))
    assert(
      fields(capped.copy(cappedResolvedCoauthorOccurrences = 0))(
        "cappedResolvedCoauthorOccurrences"
      )
    )

  test("maximum-team rows: resolved <= observed, year inside the window"):
    assertEquals(MaximumTeamWork.validate(maxTeamWork), Vector.empty)
    assert(MaximumTeamWork.validate(maxTeamWork.copy(coauthorsResolved = 4)).nonEmpty)
    assert(MaximumTeamWork.validate(maxTeamWork.copy(year = 2014)).nonEmpty)

  test("windowed edge ID is the coauthor-edge-v1 formula for the same pair, years and policy"):
    assertEquals(coauthoredEdge.edgeId, Fixtures.edge.edgeId)
    assertEquals(CoauthoredWithEdge.validate(coauthoredEdge), Vector.empty)

  test("windowed edge: canonical order, formula, years in window, K representatives"):
    def codes(e: CoauthoredWithEdge) = CoauthoredWithEdge.validate(e).map(_.code).toSet
    val reversed = coauthoredEdge.copy(researcherA = researcherB, researcherB = researcherA)
    assert(codes(reversed)(FindingCode.PAIR_ORDER_INVALID))
    val self = coauthoredEdge.copy(researcherB = researcherA)
    assert(codes(self)(FindingCode.SELF_PAIR))
    assert(codes(coauthoredEdge.copy(policyVersion = "er-v2"))(FindingCode.MALFORMED_STABLE_ID))
    val v = (e: CoauthoredWithEdge) => CoauthoredWithEdge.validate(e).map(_.field).toSet
    assert(v(coauthoredEdge.copy(firstCollaborationYear = 2014))("firstCollaborationYear"))
    assert(v(coauthoredEdge.copy(representativeWorkLimit = 1))("representativeWorkIds"))
    assert(
      v(coauthoredEdge.copy(representativeWorkIds = Vector(workId2, Fixtures.workId)))(
        "representativeWorkIds"
      )
    )
    assert(v(coauthoredEdge.copy(supportRef = " "))("supportRef"))

  test("edge support rows lie inside their window"):
    assertEquals(CoauthorEdgeSupport.validate(edgeSupport), Vector.empty)
    assert(CoauthorEdgeSupport.validate(edgeSupport.copy(year = 2027)).nonEmpty)

  private val supportRefRejection =
    Vector((FindingCode.INVARIANT_VIOLATED, "supportRef", "must be coauthor-edge-support:<edgeId>"))
  private def supportRefFindings(e: CoauthoredWithEdge) =
    CoauthoredWithEdge.validate(e).map(f => (f.code, f.field, f.detail))

  // B2/B3 (HA1). Guards: the `supportRef != supportRefFor(edgeId)` check in
  // CoauthoredWithEdge.validate. Without it both rejections below return Vector.empty.
  test("edge supportRef: only coauthor-edge-support:<edgeId> is accepted (run-independent)"):
    assertEquals(coauthoredEdge.supportRef, "coauthor-edge-support:" + coauthoredEdge.edgeId.value)
    assertEquals(supportRefFindings(coauthoredEdge), Vector.empty)
    // an otherwise-valid edge whose supportRef is run-scoped
    val runScoped = coauthoredEdge.copy(supportRef =
      s"support:${Fixtures.runId.value}:${coauthoredEdge.edgeId.value}"
    )
    assertEquals(supportRefFindings(runScoped), supportRefRejection)
    // an otherwise-valid edge pointing at ANOTHER edge's support rows (same pair, other window)
    val otherEdgeId = CoauthorEdgeId.of(Fixtures.pair, early.windowKey.window, "er-v1")
    val otherEdge = coauthoredEdge.copy(supportRef = CoauthoredWithEdge.supportRefFor(otherEdgeId))
    assertEquals(supportRefFindings(otherEdge), supportRefRejection)
    // and the encoder refuses the same record
    assert(scholarchain.core.json.Wire.encode(runScoped).isLeft)

  // Guards: the formula of CollaborationMetrics.maximumTeamSupportRef (researcher + window only).
  test("maximum-team pointer is keyed by researcher and window only, never by run"):
    val r = CollaborationMetrics.maximumTeamSupportRef(researcherA, key)
    assertEquals(r, s"maximum-team-work:${researcherA.value}|${key.value}")
    assertNotEquals(r, CollaborationMetrics.maximumTeamSupportRef(researcherA, early.windowKey))
    assertNotEquals(r, CollaborationMetrics.maximumTeamSupportRef(researcherB, key))
    assert(!r.contains(Fixtures.runId.value))
