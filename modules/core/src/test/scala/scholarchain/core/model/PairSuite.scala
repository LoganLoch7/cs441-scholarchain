package scholarchain.core.model

import scholarchain.core.Fixtures
import scholarchain.core.id.{CanonicalPair, CodePointOrder, WorkId}
import scholarchain.core.validation.FindingCode

class PairSuite extends munit.FunSuite:

  test("pairCount is n(n-1)/2 for hand-checkable team sizes (README:102, README:1193)"):
    assertEquals(PairRules.pairCount(0), 0L)
    assertEquals(PairRules.pairCount(1), 0L)
    assertEquals(PairRules.pairCount(2), 1L)
    assertEquals(PairRules.pairCount(3), 3L)
    assertEquals(PairRules.pairCount(5), 10L)
    assertEquals(PairRules.pairCount(3000), 4498500L)
    assertEquals(PairRules.pairCount(100000), 4999950000L, "no Int overflow")
    intercept[IllegalArgumentException](PairRules.pairCount(-1))

  test("code-point order differs from Java UTF-16 order for supplementary characters"):
    val bmp = "�"
    val astral = new String(Character.toChars(0x1f600))
    assert(astral.compareTo(bmp) < 0, "UTF-16 order puts the surrogate first")
    assert(CodePointOrder.compare(astral, bmp) > 0, "code-point (UTF-8) order does not")
    assertEquals(CodePointOrder.compare("ab", "abc"), -1)
    assertEquals(CodePointOrder.compare("abc", "abc"), 0)

  test("CanonicalPair orders its arguments and refuses self-pairs"):
    val p = CanonicalPair.of(Fixtures.scResearcher, Fixtures.orcidResearcher).get
    assertEquals(p.a, Fixtures.orcidResearcher)
    assertEquals(p.b, Fixtures.scResearcher)
    assertEquals(CanonicalPair.of(Fixtures.orcidResearcher, Fixtures.scResearcher), Some(p))
    assertEquals(CanonicalPair.of(Fixtures.orcidResearcher, Fixtures.orcidResearcher), None)

  test("a reversed coauthor edge is rejected, never silently swapped (README:1081)"):
    assertEquals(CoauthorEdge.validate(Fixtures.edge), Vector.empty)
    val reversed = Fixtures.edge.copy(
      researcherA = Fixtures.edge.researcherB,
      researcherB = Fixtures.edge.researcherA
    )
    assertEquals(
      CoauthorEdge.validate(reversed).map(_.code),
      Vector(FindingCode.PAIR_ORDER_INVALID)
    )
    val self = Fixtures.edge.copy(researcherB = Fixtures.edge.researcherA)
    assertEquals(CoauthorEdge.validate(self).map(_.code), Vector(FindingCode.SELF_PAIR))

  test("an edge whose ID does not match the formula is rejected"):
    val other = Fixtures.edge.copy(policyVersion = "er-v2")
    assert(CoauthorEdge.validate(other).map(_.code).contains(FindingCode.MALFORMED_STABLE_ID))

  test("edge invariants: joint count, year order, window bounds, representatives"):
    def codes(e: CoauthorEdge) = CoauthorEdge.validate(e).map(_.code).toSet
    val e = Fixtures.edge
    assert(codes(e.copy(jointPublicationCount = 0)).contains(FindingCode.INVARIANT_VIOLATED))
    assert(codes(e.copy(firstCollaborationYear = 2025)).contains(FindingCode.INVARIANT_VIOLATED))
    assert(codes(e.copy(firstCollaborationYear = 2010)).contains(FindingCode.INVARIANT_VIOLATED))
    assert(codes(e.copy(representativeWorkIds = Vector.empty)).nonEmpty)
    val w2 = Fixtures.right(WorkId.dblp("conf/example/Aaa2020"))
    val unsorted = e.copy(representativeWorkIds = Vector(Fixtures.workId, w2))
    assert(codes(unsorted).contains(FindingCode.INVARIANT_VIOLATED))
    assertEquals(codes(e.copy(representativeWorkIds = Vector(w2, Fixtures.workId))), Set.empty)

  test("pair candidates: positionA < positionB, both mentions of the same work"):
    val c = Fixtures.candidate
    assertEquals(CoauthorPairCandidate.validate(c), Vector.empty)
    val swapped = c.copy(
      mentionA = c.mentionB,
      positionA = c.positionB,
      mentionB = c.mentionA,
      positionB = c.positionA
    )
    assertEquals(
      CoauthorPairCandidate.validate(swapped).map(_.code),
      Vector(FindingCode.PAIR_ORDER_INVALID)
    )
    val self = c.copy(mentionB = c.mentionA, positionB = c.positionA)
    assertEquals(CoauthorPairCandidate.validate(self).map(_.code), Vector(FindingCode.SELF_PAIR))
    val mismatched = c.copy(positionB = 3)
    assert(CoauthorPairCandidate.validate(mismatched).nonEmpty)

  private def partial(count: Long, first: Int, last: Int, keys: String*): CoauthorEdge =
    Fixtures.edge.copy(
      jointPublicationCount = count,
      firstCollaborationYear = first,
      lastCollaborationYear = last,
      representativeWorkIds = keys.toVector.map(k => Fixtures.right(WorkId.dblp(k))).sortBy(_.value)
    )

  private val x = partial(2, 2016, 2018, "conf/a/X1", "conf/a/X2")
  private val y = partial(1, 2020, 2020, "conf/a/Y1")
  private val z = partial(4, 2015, 2024, "conf/a/A0", "conf/a/Z9")

  private def merge(a: CoauthorEdge, b: CoauthorEdge): CoauthorEdge =
    CoauthorEdge.mergePartial(a, b, 3).fold(f => fail(f.detail), identity)

  test("mergePartial is commutative"):
    assertEquals(merge(x, y), merge(y, x))
    assertEquals(merge(x, z), merge(z, x))

  test("mergePartial is associative"):
    assertEquals(merge(merge(x, y), z), merge(x, merge(y, z)))

  test("mergePartial adds counts, takes min/max years and the K smallest representatives"):
    val m = merge(merge(x, y), z)
    assertEquals(m.jointPublicationCount, 7L)
    assertEquals(m.firstCollaborationYear, 2015)
    assertEquals(m.lastCollaborationYear, 2024)
    assertEquals(
      m.representativeWorkIds.map(_.value),
      Vector("dblp:conf/a/A0", "dblp:conf/a/X1", "dblp:conf/a/X2")
    )
    assertEquals(CoauthorEdge.validate(m), Vector.empty)

  test("mergePartial refuses partials of different edges or provenance"):
    assert(CoauthorEdge.mergePartial(x, x.copy(policyVersion = "er-v2"), 3).isLeft)
    assert(CoauthorEdge.mergePartial(x, x.copy(window = x.window.copy(endYear = 2025)), 3).isLeft)
    assert(CoauthorEdge.mergePartial(x, x.copy(supportRef = Some("other")), 3).isLeft)
    assert(CoauthorEdge.mergePartial(x, y, 0).isLeft)
