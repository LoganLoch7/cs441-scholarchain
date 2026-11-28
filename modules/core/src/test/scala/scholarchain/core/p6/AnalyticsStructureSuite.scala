package scholarchain.core.p6

import scholarchain.core.P6Fixtures.spec
import scholarchain.core.RepairFixtures.*
import scholarchain.core.enums.{ConvergenceStatus, ParticipationWeighting, TemporalLimitation}
import scholarchain.core.model.*
import scholarchain.core.validation.ValidationFinding

/** Jobs 4 and 9 (repair-01): the hand fixture F3 verified independently of the oracle, the oracle
  * against brute force, and one rejection per validation rule of the three structure records.
  */
class AnalyticsStructureSuite extends munit.FunSuite:
  private def flags(found: Vector[ValidationFinding], field: String)(using munit.Location) =
    assert(found.exists(_.field == field), s"expected a finding on $field, got $found")

  private def clean(found: Vector[ValidationFinding])(using munit.Location) =
    assertEquals(found, Vector.empty)

  // ---------------------------------------------------------------- independent references

  /** Brute force over unordered pairs of N (no oracle code). */
  private def pairCounts(e: Map[String, String], l: Map[String, String]): (Long, Long, Long) =
    val n = e.keySet.intersect(l.keySet).toVector.sorted
    val pairs =
      for
        i <- n.indices
        j <- (i + 1) until n.size
      yield (n(i), n(j))
    val a = pairs.count((x, y) => e(x) == e(y)).toLong
    val b = pairs.count((x, y) => l(x) == l(y)).toLong
    val r = pairs.count((x, y) => e(x) == e(y) && l(x) == l(y)).toLong
    (a, b, r)

  /** Hubert-Arabie ARI from the contingency table, in Doubles (independent formula). */
  private def ariContingency(e: Map[String, String], l: Map[String, String]): Option[Double] =
    val n = e.keySet.intersect(l.keySet).toVector
    def c2(k: Int): Double = k.toDouble * (k - 1) / 2.0
    val index = n.groupBy(x => (e(x), l(x))).values.map(v => c2(v.size)).sum
    val rows = n.groupBy(e).values.map(v => c2(v.size)).sum
    val cols = n.groupBy(l).values.map(v => c2(v.size)).sum
    val total = c2(n.size)
    if total == 0 then None
    else
      val expected = rows * cols / total
      val max = (rows + cols) / 2.0
      if max - expected == 0 then None else Some((index - expected) / (max - expected))

  // ---------------------------------------------------------------- F3

  test("F3 components: every value verified by brute force and by the oracle"):
    assertEquals(pairCounts(componentsEarlier, componentsLater), (15L, 6L, 6L))
    assertEquals(ariContingency(componentsEarlier, componentsLater), Some(0.0))
    val result = PartitionComparison.compare(componentsEarlier, componentsLater)
    assertEquals(result.population, PartitionComparison.Population(7, 7, 6, 1, 1))
    assertEquals(result.pairs, PairOverlap(15, 6, 6, Some(0.4), Some(0.4), Some(0.0)))
    assertEquals(result.largest, LargestComponentFlows(3, 0, 3))
    assertEquals(result.peers("r1"), PeerOverlap(5, 2, 2, Some(0.4), Some(0.4)))
    // T = C(6, 2) = 15; numerator 2*15*6 - 2*15*6 = 0; denominator 15*21 - 180 = 135
    val exact = PartitionComparison.adjustedRandIndexExact(6, 15, 6, 6)
    assertEquals(exact, Some((BigInt(0), BigInt(135))))

  test("F3 communities: every value verified by brute force and by the oracle"):
    assertEquals(pairCounts(communitiesEarlier, communitiesLater), (6L, 6L, 6L))
    assertEquals(ariContingency(communitiesEarlier, communitiesLater), Some(1.0))
    val result = PartitionComparison.compare(communitiesEarlier, communitiesLater)
    assertEquals(result.pairs, PairOverlap(6, 6, 6, Some(1.0), Some(1.0), Some(1.0)))
    assertEquals(result.peers("r1"), PeerOverlap(2, 2, 2, Some(1.0), Some(1.0)))
    // T = 15; numerator 2*15*6 - 2*6*6 = 108; denominator 15*12 - 72 = 108
    val exact = PartitionComparison.adjustedRandIndexExact(6, 6, 6, 6)
    assertEquals(exact, Some((BigInt(108), BigInt(108))))

  test("F3 component window summaries and the participation-coefficient example 4/9"):
    val earlier = ComponentWindowSummary.counts(Vector(6L, 1L))
    assertEquals(earlier, Right(ComponentWindowSummary.Counts(7, 2, 6, 1, 1)))
    val later = ComponentWindowSummary.counts(Vector(3L, 4L))
    assertEquals(later, Right(ComponentWindowSummary.Counts(7, 2, 4, 1, 0)))
    val neighbours = Vector("CA" -> 1L, "CA" -> 1L, "CB" -> 1L)
    val weighting = ParticipationWeighting.UNWEIGHTED_EDGE_COUNT
    val (_, cross, distinct, pc) = BridgeMeasure.compute("CA", neighbours, weighting)
    assertEquals((cross, distinct), (1L, 1L))
    assert(math.abs(pc.get - 4.0 / 9.0) < 1e-15)

  test("F3 fixtures equal the oracle values and validate cleanly"):
    val comp = PartitionComparison.compare(componentsEarlier, componentsLater)
    val comm = PartitionComparison.compare(communitiesEarlier, communitiesLater)
    assertEquals(partitionComparison.componentPairs, Some(comp.pairs))
    assertEquals(partitionComparison.communityPairs, Some(comm.pairs))
    assertEquals(partitionComparison.largestComponent, Some(comp.largest))
    assertEquals(researcherChange.componentPeers, Some(comp.peers("r1")))
    assertEquals(researcherChange.communityPeers, Some(comm.peers("r1")))
    clean(ComponentWindowSummary.validate(componentSummaryEarlier))
    clean(ResearcherStructureChange.validate(researcherChange))
    clean(WindowPartitionComparison.validate(partitionComparison))

  test("oracle peer sums equal twice the pair counts; ARI agrees with the contingency formula"):
    val rnd = scala.util.Random(20261124L)
    for _ <- 1 to 200 do
      val members = (1 to (2 + rnd.nextInt(12))).map(i => s"x$i")
      val e = members.filter(_ => rnd.nextInt(5) > 0).map(m => m -> s"e${rnd.nextInt(3)}").toMap
      val l = members.filter(_ => rnd.nextInt(5) > 0).map(m => m -> s"l${rnd.nextInt(4)}").toMap
      val result = PartitionComparison.compare(e, l)
      val (a, b, r) = pairCounts(e, l)
      assertEquals((result.pairs.earlier, result.pairs.later, result.pairs.retained), (a, b, r))
      assertEquals(result.peers.values.map(_.earlier).sum, 2 * a)
      assertEquals(result.peers.values.map(_.later).sum, 2 * b)
      assertEquals(result.peers.values.map(_.retained).sum, 2 * r)
      (result.pairs.adjustedRandIndex, ariContingency(e, l)) match
        case (Some(x), Some(y)) => assert(math.abs(x - y) < 1e-9, s"$x vs $y")
        case (x, y)             => assertEquals(x, y)
      val both = e.keySet.intersect(l.keySet).size.toLong
      val row = partitionComparison.copy(
        researchersEarlier = e.size.toLong,
        researchersLater = l.size.toLong,
        researchersInBoth = both,
        researchersEntered = l.size - both,
        researchersLeft = e.size - both,
        largestComponent = Some(result.largest),
        componentPairs = Some(result.pairs),
        communityPairs = Some(result.pairs)
      )
      clean(WindowPartitionComparison.validate(row))

  // ---------------------------------------------------------------- component-window-summary-v1

  private def partitions(n: Int, max: Int): Vector[Vector[Long]] =
    if n == 0 then Vector(Vector.empty)
    else (1 to math.min(n, max)).toVector.flatMap(p => partitions(n - p, p).map(p.toLong +: _))

  private def structure(c: ComponentWindowSummary.Counts): (Long, Long, Long, Long) =
    (c.componentCount, c.largestComponentSize, c.largestComponentCount, c.singletonResearcherCount)

  test("component-window-summary: the validator accepts exactly the realizable structures"):
    for n <- 1 to 8 do
      val counts = partitions(n, n).map(s => ComponentWindowSummary.counts(s).toOption.get)
      val realizable = counts.map(structure).toSet
      for
        k <- 1 to n
        l <- 1 to n
        t <- 1 to n
        s <- 0 to n
      do
        val row = componentSummaryEarlier.copy(
          researcherCount = n.toLong,
          componentCount = Some(k.toLong),
          largestComponentSize = Some(l.toLong),
          largestComponentCount = Some(t.toLong),
          singletonResearcherCount = Some(s.toLong),
          largestComponentFraction = Some(l.toDouble / n)
        )
        val ok = ComponentWindowSummary.validate(row).isEmpty
        val expected = realizable((k.toLong, l.toLong, t.toLong, s.toLong))
        assertEquals(ok, expected, s"n=$n k=$k L=$l t=$t s=$s")

  test("component-window-summary: one rejection per rule"):
    val c = componentSummaryEarlier
    val v = ComponentWindowSummary.validate
    flags(v(c.copy(researcherCount = 0)), "researcherCount")
    flags(v(c.copy(componentStatus = ConvergenceStatus.UNCONVERGED)), "componentStatus")
    flags(v(c.copy(componentCount = None)), "componentStatus")
    flags(v(c.copy(largestComponentSize = Some(8))), "largestComponentSize")
    flags(v(c.copy(largestComponentCount = Some(2))), "largestComponentCount")
    flags(v(c.copy(componentCount = Some(8))), "componentCount")
    flags(v(c.copy(singletonResearcherCount = Some(3))), "singletonResearcherCount")
    flags(v(c.copy(largestComponentFraction = Some(0.5))), "largestComponentFraction")
    flags(v(c.copy(largestComponentFraction = Some(Double.NaN))), "largestComponentFraction")
    flags(v(c.copy(algorithmVersion = "bad label")), "algorithmVersion")
    flags(v(c.copy(provenance = c.provenance.copy(step = "Bad"))), "provenance")
    val singletons = c.copy(
      componentCount = Some(7),
      largestComponentSize = Some(1),
      largestComponentCount = Some(7),
      singletonResearcherCount = Some(6),
      largestComponentFraction = Some(1.0 / 7)
    )
    flags(v(singletons), "largestComponentSize")
    clean(v(singletons.copy(singletonResearcherCount = Some(7))))
    val unconverged = ComponentWindowSummary(
      c.windowKey,
      7,
      ConvergenceStatus.UNCONVERGED,
      algorithmVersion = c.algorithmVersion,
      graphCompleteness = c.graphCompleteness,
      provenance = c.provenance
    )
    clean(v(unconverged))
    assert(ComponentWindowSummary.counts(Vector.empty).isLeft)
    assert(ComponentWindowSummary.counts(Vector(0L)).isLeft)

  // ---------------------------------------------------------------- researcher-structure-change-v1

  private val wide = spec(2021, 2022, "2021-2022")

  private val nonComparable: ResearcherStructureChange = researcherChange.copy(
    laterWindowKey = wide.windowKey,
    componentSize = CountChange(Some(6), Some(3)),
    componentPeers = None,
    communityPeers = None,
    crossCommunityDegree = CountChange(Some(1), Some(0)),
    neighbouringCommunities = CountChange(Some(1), Some(0)),
    participationCoefficient = ValueChange(Some(4.0 / 9.0), Some(0.0)),
    coreness = CountChange(Some(2), None),
    comparable = false,
    limitations = Vector(TemporalLimitation.DIFFERENT_WIDTH)
  )

  test("researcher-structure-change: a non-comparable row keeps values and drops comparisons"):
    clean(ResearcherStructureChange.validate(nonComparable))
    val noDelta = CountChange.of(Some(6), Some(3), comparable = false)
    assertEquals(noDelta, CountChange(Some(6), Some(3), None))
    assertEquals(CountChange.of(Some(6), Some(3), comparable = true).delta, Some(-3L))
    assertEquals(ValueChange.of(Some(0.5), None, comparable = true).delta, None)

  test("researcher-structure-change: windows, limitations and component sizes"):
    val c = researcherChange
    val v = ResearcherStructureChange.validate
    val twice = Vector.fill(2)(TemporalLimitation.INCOMPLETE_GRAPH)
    flags(v(c.copy(laterWindowKey = earlierKey)), "earlierWindowKey")
    flags(v(c.copy(laterWindowKey = wide.windowKey)), "limitations")
    flags(v(c.copy(limitations = twice, comparable = false)), "limitations")
    flags(v(c.copy(limitations = Vector(TemporalLimitation.INCOMPLETE_GRAPH))), "comparable")
    flags(v(c.copy(componentSize = CountChange(Some(6), Some(3), Some(3)))), "componentSize.delta")
    flags(v(c.copy(componentSize = CountChange(Some(6), Some(3), None))), "componentSize.delta")
    val forcedDelta = nonComparable.copy(componentSize = CountChange(Some(6), Some(3), Some(-3)))
    flags(v(forcedDelta), "componentSize.delta")
    val zero = CountChange(Some(0), Some(3), Some(3))
    flags(v(c.copy(componentSize = zero)), "componentSize.earlier")
    flags(v(c.copy(componentSize = CountChange(None, Some(3), None))), "componentSize")
    val noEarlier = nonComparable.copy(componentSize = CountChange(None, Some(3)))
    flags(v(noEarlier), "inLargestComponentEarlier")
    flags(v(c.copy(inLargestComponentLater = None)), "inLargestComponentLater")
    flags(v(c.copy(metricVersion = "")), "metricVersion")
    flags(v(c.copy(provenance = c.provenance.copy(inputRunIds = Vector.empty))), "provenance")

  test("researcher-structure-change: peer overlaps"):
    val c = researcherChange
    val v = ResearcherStructureChange.validate
    def component(p: PeerOverlap) = v(c.copy(componentPeers = Some(p)))
    def community(p: PeerOverlap) = v(c.copy(communityPeers = Some(p)))
    flags(v(c.copy(componentPeers = None)), "componentPeers")
    flags(v(c.copy(communityPeers = None)), "communityPeers")
    flags(v(nonComparable.copy(componentPeers = c.componentPeers)), "componentPeers")
    flags(component(PeerOverlap(5, 2, 3, Some(0.6), Some(0.75))), "componentPeers.retained")
    flags(component(PeerOverlap.of(6, 2, 2)), "componentPeers.earlier")
    flags(component(PeerOverlap(5, 2, 2, Some(0.5), Some(0.4))), "componentPeers.retention")
    flags(component(PeerOverlap(5, 2, 2, None, Some(0.4))), "componentPeers.retention")
    flags(component(PeerOverlap(5, 2, 2, Some(0.4), Some(0.5))), "componentPeers.jaccard")
    flags(community(PeerOverlap(0, 0, 0, Some(0.0), None)), "communityPeers.retention")
    flags(community(PeerOverlap(0, 0, 0, None, Some(0.0))), "communityPeers.jaccard")
    flags(community(PeerOverlap(-1, 0, 0)), "communityPeers.earlier")
    clean(community(PeerOverlap.of(0, 0, 0)))

  test("researcher-structure-change: bridge values and coreness"):
    val c = researcherChange
    val v = ResearcherStructureChange.validate
    def neighbours(x: CountChange) = v(c.copy(neighbouringCommunities = x))
    def cross(x: CountChange) = v(c.copy(crossCommunityDegree = x))
    def pc(x: ValueChange) = v(c.copy(participationCoefficient = x))
    def coreness(x: CountChange) = v(c.copy(coreness = x))
    val earlierPc = "participationCoefficient.earlier"
    flags(neighbours(CountChange(Some(2), Some(0), Some(-2))), "neighbouringCommunities.earlier")
    flags(cross(CountChange(Some(1), Some(1), Some(0))), "neighbouringCommunities.later")
    flags(neighbours(CountChange(Some(1), None, None)), "neighbouringCommunities.later")
    flags(cross(CountChange(Some(1), Some(0), Some(1))), "crossCommunityDegree.delta")
    flags(pc(ValueChange(Some(1.0), Some(0.0), Some(-1.0))), earlierPc)
    flags(pc(ValueChange(Some(-0.1), Some(0.0), Some(0.1))), earlierPc)
    flags(pc(ValueChange(Some(Double.NaN), Some(0.0), None)), earlierPc)
    flags(pc(ValueChange(Some(0.5), Some(0.0), Some(0.5))), "participationCoefficient.delta")
    flags(coreness(CountChange(Some(-1), Some(2), Some(3))), "coreness.earlier")
    flags(coreness(CountChange(Some(1), Some(2), Some(0))), "coreness.delta")

  // ---------------------------------------------------------------- window-partition-comparison-v1

  test("window-partition-comparison: one rejection per rule"):
    val w = partitionComparison
    val v = WindowPartitionComparison.validate
    def pairs(p: PairOverlap) = v(w.copy(componentPairs = Some(p)))
    def flows(f: LargestComponentFlows) = v(w.copy(largestComponent = Some(f)))
    val tooMany = w.copy(researchersInBoth = 8, researchersEntered = -1, researchersLeft = -1)
    flags(v(w.copy(laterWindowKey = earlierKey)), "earlierWindowKey")
    flags(v(w.copy(researchersEntered = 2)), "researchersEntered")
    flags(v(w.copy(researchersLeft = 0)), "researchersLeft")
    flags(v(tooMany), "researchersInBoth")
    flags(v(w.copy(largestComponent = None)), "largestComponent")
    flags(flows(LargestComponentFlows(4, 0, 3)), "largestComponent.exited")
    flags(flows(LargestComponentFlows(3, 4, 3)), "largestComponent.entered")
    flags(v(w.copy(componentPairs = None)), "componentPairs")
    flags(v(w.copy(communityPairs = None)), "communityPairs")
    flags(pairs(PairOverlap.of(16, 6, 6, 6)), "componentPairs.earlier")
    flags(pairs(PairOverlap(15, 6, 7, None, None, None)), "componentPairs.retained")
    flags(pairs(PairOverlap(15, 6, 6, Some(0.5), Some(0.4), Some(0.0))), "componentPairs.retention")
    flags(pairs(PairOverlap(15, 6, 6, Some(0.4), Some(0.3), Some(0.0))), "componentPairs.jaccard")
    val ari = "componentPairs.adjustedRandIndex"
    flags(pairs(PairOverlap(15, 6, 6, Some(0.4), Some(0.4), Some(0.1))), ari)
    flags(pairs(PairOverlap(15, 6, 6, Some(0.4), Some(0.4), None)), ari)
    flags(v(w.copy(metricVersion = "bad label")), "metricVersion")
    val nc = w.copy(
      laterWindowKey = wide.windowKey,
      comparable = false,
      limitations = Vector(TemporalLimitation.DIFFERENT_WIDTH),
      largestComponent = None,
      componentPairs = None,
      communityPairs = None
    )
    clean(v(nc))
    flags(v(nc.copy(componentPairs = w.componentPairs)), "componentPairs")
    flags(v(nc.copy(largestComponent = w.largestComponent)), "largestComponent")

  test("window-partition-comparison: ARI is None when T = 0 or its denominator is 0"):
    // one researcher in both windows: T = 0
    assertEquals(PartitionComparison.adjustedRandIndex(0, 0, 0, 1), None)
    // everyone in one block in both windows: a = b = T, denominator T*2T - 2T^2 = 0
    assertEquals(PartitionComparison.adjustedRandIndex(15, 15, 15, 6), None)
    // all singletons in both windows: a = b = 0, denominator 0
    assertEquals(PartitionComparison.adjustedRandIndex(0, 0, 0, 6), None)
    val single = partitionComparison.copy(
      researchersEarlier = 1,
      researchersLater = 1,
      researchersInBoth = 1,
      researchersEntered = 0,
      researchersLeft = 0,
      largestComponent = Some(LargestComponentFlows(1, 0, 0)),
      componentPairs = Some(PairOverlap.of(0, 0, 0, 1)),
      communityPairs = Some(PairOverlap.of(0, 0, 0, 1))
    )
    clean(WindowPartitionComparison.validate(single))
    val forged = single.copy(componentPairs = Some(PairOverlap(0, 0, 0, None, None, Some(0.0))))
    flags(WindowPartitionComparison.validate(forged), "componentPairs.adjustedRandIndex")

  test("adjusted Rand index: exact BigInt fraction agrees with Double arithmetic on small counts"):
    for
      n <- 2L to 9L
      t = n * (n - 1) / 2
      a <- 0L to t
      b <- 0L to t
      r <- 0L to math.min(a, b)
    do
      val den = t.toDouble * (a + b) - 2.0 * a * b
      val expected = Option.when(den != 0)((2.0 * t * r - 2.0 * a * b) / den)
      (PartitionComparison.adjustedRandIndex(r, a, b, n), expected) match
        case (Some(x), Some(y)) => assert(math.abs(x - y) <= 1e-12 * math.max(1.0, math.abs(y)))
        case (x, y)             => assertEquals(x, y, s"n=$n a=$a b=$b r=$r")
