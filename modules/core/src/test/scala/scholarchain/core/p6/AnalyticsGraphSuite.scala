package scholarchain.core.p6

import scholarchain.core.P6Fixtures.*
import scholarchain.core.enums.*
import scholarchain.core.id.{ComponentId, PathId}
import scholarchain.core.model.*
import scholarchain.core.validation.FindingCode

/** D7 algorithm contracts: label propagation (update, ties, termination), components, communities,
  * bridge measures, k-core and paths. Bridge tests use injected communities only.
  */
class AnalyticsGraphSuite extends munit.FunSuite:
  private def fieldsOf(fs: Vector[scholarchain.core.validation.ValidationFinding]) =
    fs.map(_.field).toSet

  // label propagation ------------------------------------------------------------------------

  test("LPA update: maximum incident weight plus self weight on the own label"):
    val labels = Map("v" -> "v", "u1" -> "z1", "u2" -> "a2", "u3" -> "a2")
    val adj = Map("v" -> Vector("u1" -> 3.0, "u2" -> 1.0, "u3" -> 1.0))
    assertEquals(LabelPropagation.step(labels, adj, 1.0)("v"), "z1")
    val selfWins = Map("v" -> Vector("u1" -> 1.5))
    assertEquals(LabelPropagation.step(labels, selfWins, 2.0)("v"), "v")

  test("LPA ties go to the code-point-smallest label"):
    val labels = Map("v" -> "v", "u1" -> "z1", "u2" -> "a2", "u3" -> "a2")
    val adj = Map("v" -> Vector("u1" -> 2.0, "u2" -> 1.0, "u3" -> 1.0))
    assertEquals(LabelPropagation.step(labels, adj, 0.0)("v"), "a2")
    val withSelf = Map("v" -> Vector("u1" -> 1.0))
    assertEquals(LabelPropagation.step(Map("v" -> "v", "u1" -> "b"), withSelf, 1.0)("v"), "b")

  test("LPA update is synchronous: every node reads the previous assignment"):
    val labels = Map("x" -> "x", "y" -> "y")
    val adj = Map("x" -> Vector("y" -> 1.0), "y" -> Vector("x" -> 1.0))
    assertEquals(LabelPropagation.step(labels, adj, 0.0), Map("x" -> "y", "y" -> "x"))

  test("LPA converges to a fixed point; iterations count the update without change"):
    val r = LabelPropagation.run(
      Vector("a", "b", "c", "d"),
      Vector(("a", "b", 1.0), ("c", "d", 1.0)),
      LabelPropagationParameters(1.0, 10, 2)
    )
    assertEquals(r.labels, Map("a" -> "a", "b" -> "a", "c" -> "c", "d" -> "c"))
    assertEquals(r.status, CommunityStatus.CONVERGED)
    assertEquals(r.iterations, 2)

  test("LPA detects a cycle within the lookback window"):
    val r = LabelPropagation.run(
      Vector("x", "y"),
      Vector(("x", "y", 1.0)),
      LabelPropagationParameters(0.0, 10, 2)
    )
    assertEquals(r.status, CommunityStatus.CYCLE_DETECTED)
    assertEquals(r.iterations, 2)

  test("LPA stops at the cap when the cycle is longer than the lookback"):
    val r = LabelPropagation.run(
      Vector("x", "y"),
      Vector(("x", "y", 1.0)),
      LabelPropagationParameters(0.0, 3, 1)
    )
    assertEquals(r.status, CommunityStatus.CAP_REACHED)
    assertEquals(r.iterations, 3)
    assertEquals(r.labels, Map("x" -> "y", "y" -> "x"))

  // HA2: convergence is required for acceptance; CAP_REACHED / CYCLE_DETECTED get an explicit
  // nonconvergence reason and are never accepted community results
  test("HA2: only CONVERGED labels are accepted community results"):
    assert(LabelPropagation.isAcceptedResult(CommunityStatus.CONVERGED))
    assert(!LabelPropagation.isAcceptedResult(CommunityStatus.CYCLE_DETECTED))
    assert(!LabelPropagation.isAcceptedResult(CommunityStatus.CAP_REACHED))
    assertEquals(
      CommunityStatus.values.filter(LabelPropagation.isAcceptedResult).toVector,
      Vector(CommunityStatus.CONVERGED)
    )

  test("HA2: CAP_REACHED and CYCLE_DETECTED runs yield an exact nonconvergence reason"):
    val edge = Vector(("x", "y", 1.0))
    val cap = LabelPropagationParameters(0.0, 3, 1)
    val capRun = LabelPropagation.run(Vector("x", "y"), edge, cap)
    assertEquals(
      LabelPropagation.nonconvergenceDetail(capRun.status, capRun.iterations, cap),
      Some(
        "label-propagation-v1 CAP_REACHED after 3 iterations (iterationCap 3, cycleLookback 1); " +
          "labels are diagnostics, not accepted communities"
      )
    )
    val cyc = LabelPropagationParameters(0.0, 10, 2)
    val cycRun = LabelPropagation.run(Vector("x", "y"), edge, cyc)
    assertEquals(
      LabelPropagation.nonconvergenceDetail(cycRun.status, cycRun.iterations, cyc),
      Some(
        "label-propagation-v1 CYCLE_DETECTED after 2 iterations (iterationCap 10, " +
          "cycleLookback 2); labels are diagnostics, not accepted communities"
      )
    )
    val conv = LabelPropagationParameters(1.0, 10, 2)
    val convRun = LabelPropagation.run(Vector("a", "b"), Vector(("a", "b", 1.0)), conv)
    assertEquals(convRun.status, CommunityStatus.CONVERGED)
    assertEquals(
      LabelPropagation.nonconvergenceDetail(convRun.status, convRun.iterations, conv),
      None
    )
    // the reason fits an integrity violation detail for any Int values
    val worst = LabelPropagation.nonconvergenceDetail(
      CommunityStatus.CYCLE_DETECTED,
      Int.MinValue,
      LabelPropagationParameters(0.0, Int.MinValue, Int.MinValue)
    )
    assert(worst.exists(_.length <= IntegrityViolation.MaxDetailLength), worst.toString)

  test("LPA results do not depend on node or edge input order"):
    val nodes = Vector("a", "b", "c", "d", "e")
    val edges = Vector(("a", "b", 2.0), ("b", "c", 1.0), ("c", "d", 1.0), ("d", "e", 2.0))
    val p = LabelPropagationParameters(1.0, 20, 3)
    assertEquals(
      LabelPropagation.run(nodes.reverse, edges.reverse.map((a, b, w) => (b, a, w)), p),
      LabelPropagation.run(nodes, edges, p)
    )

  test("assignment digest is order independent and changes with any label"):
    val a = Map("x" -> "1", "y" -> "2")
    val b = Map("y" -> "2", "x" -> "1")
    assertEquals(LabelPropagation.assignmentDigest(a), LabelPropagation.assignmentDigest(b))
    assertNotEquals(
      LabelPropagation.assignmentDigest(a),
      LabelPropagation.assignmentDigest(a.updated("y", "1"))
    )

  test("LPA parameters: digest is stable and parameter-sensitive; bad values are rejected"):
    assertEquals(lpaParameters.digest, LabelPropagationParameters(1.0, 20, 4).digest)
    assertNotEquals(lpaParameters.digest, lpaParameters.copy(selfWeight = 0.5).digest)
    assert(
      LabelPropagationParameters.validate(lpaParameters.copy(cycleLookback = 21), "p").nonEmpty
    )
    assert(LabelPropagationParameters.validate(lpaParameters.copy(selfWeight = -1), "p").nonEmpty)
    assert(
      LabelPropagationParameters.validate(lpaParameters.copy(selfWeight = Double.NaN), "p").nonEmpty
    )

  // components and communities ----------------------------------------------------------------

  test("component: ID formula, exact only when converged"):
    assertEquals(ComponentSummary.validate(componentSummary), Vector.empty)
    val wrongId = componentSummary.copy(minimumMember = researcherB)
    assert(ComponentSummary.validate(wrongId).exists(_.code == FindingCode.MALFORMED_STABLE_ID))
    val unconverged = componentSummary.copy(status = ConvergenceStatus.UNCONVERGED)
    assert(fieldsOf(ComponentSummary.validate(unconverged))("iterations"))
    assertEquals(
      ComponentSummary.validate(unconverged.copy(iterations = 20, edgeCount = 0)),
      Vector.empty
    )
    assert(fieldsOf(ComponentSummary.validate(componentSummary.copy(edgeCount = 0)))("edgeCount"))
    assertEquals(
      ComponentId.of(key, "min-label-v1", researcherA),
      ComponentId.of(key, "min-label-v1", researcherA)
    )
    assertNotEquals(componentId, ComponentId.of(early.windowKey, "min-label-v1", researcherA))

  test("community: ID formula over window, algorithm, parameters digest and minimum member"):
    assertEquals(Community.validate(community), Vector.empty)
    val otherParams =
      community.copy(parametersDigest = lpaParameters.copy(cycleLookback = 3).digest)
    assert(Community.validate(otherParams).exists(_.code == FindingCode.MALFORMED_STABLE_ID))
    val cap = community.copy(status = CommunityStatus.CAP_REACHED)
    assert(fieldsOf(Community.validate(cap))("iterations"))
    assertEquals(Community.validate(cap.copy(iterations = 20)), Vector.empty)
    assert(fieldsOf(Community.validate(community.copy(internalWeight = 1)))("internalWeight"))

  test("cross-community edge joins two different communities"):
    assertEquals(CrossCommunityEdge.validate(crossEdge), Vector.empty)
    val same = crossEdge.copy(communityB = communityId)
    assert(fieldsOf(CrossCommunityEdge.validate(same))("communityB"))

  // bridge measures (injected communities) ------------------------------------------------------

  test("bridge measures: cross degree, distinct communities, participation coefficient"):
    val n = Vector("c1" -> 1L, "c1" -> 1L, "c2" -> 1L, "c3" -> 1L)
    val (deg, cross, distinct, pc) =
      BridgeMeasure.compute("c1", n, ParticipationWeighting.UNWEIGHTED_EDGE_COUNT)
    assertEquals((deg, cross, distinct), (4L, 2L, 2L))
    assertEqualsDouble(pc.get, 0.625, 1e-12)
    val (_, _, _, wpc) = BridgeMeasure.compute(
      "c1",
      Vector("c1" -> 2L, "c2" -> 2L),
      ParticipationWeighting.WEIGHTED_JOINT_PUBLICATIONS
    )
    assertEqualsDouble(wpc.get, 0.5, 1e-12)
    val (_, _, _, inside) =
      BridgeMeasure.compute("c1", Vector("c1" -> 1L), ParticipationWeighting.UNWEIGHTED_EDGE_COUNT)
    assertEqualsDouble(inside.get, 0.0, 0.0)

  test("participation coefficient is undefined (None, never NaN) at degree 0"):
    assertEquals(
      BridgeMeasure.compute("c1", Vector.empty, ParticipationWeighting.UNWEIGHTED_EDGE_COUNT),
      (0L, 0L, 0L, None)
    )
    val isolated = bridge.copy(
      degree = 0,
      crossCommunityDegree = 0,
      distinctNeighbouringCommunities = 0,
      participationCoefficient = None,
      participationStatus = ParticipationStatus.UNDEFINED_ZERO_DEGREE
    )
    assertEquals(BridgeMeasure.validate(isolated), Vector.empty)
    val withValue = isolated.copy(participationCoefficient = Some(0.0))
    assert(fieldsOf(BridgeMeasure.validate(withValue))("participationStatus"))

  test("bridge invariants: bounds, zero without cross neighbours, positive with them"):
    assertEquals(BridgeMeasure.validate(bridge), Vector.empty)
    val f = (b: BridgeMeasure) => fieldsOf(BridgeMeasure.validate(b))
    assert(f(bridge.copy(participationCoefficient = Some(0.7)))("participationCoefficient"))
    assert(f(bridge.copy(crossCommunityDegree = 5))("crossCommunityDegree"))
    assert(f(bridge.copy(distinctNeighbouringCommunities = 3))("distinctNeighbouringCommunities"))
    val noCross =
      bridge.copy(crossCommunityDegree = 0, distinctNeighbouringCommunities = 0)
    assert(f(noCross)("participationCoefficient"))
    assertEquals(
      BridgeMeasure.validate(noCross.copy(participationCoefficient = Some(0.0))),
      Vector.empty
    )

  private def measured(
      own: String,
      neighbours: Seq[(String, Long)],
      weighting: ParticipationWeighting
  ): BridgeMeasure =
    val (deg, cross, distinct, pc) = BridgeMeasure.compute(own, neighbours, weighting)
    bridge.copy(
      weighting = weighting,
      degree = deg,
      crossCommunityDegree = cross,
      distinctNeighbouringCommunities = distinct,
      participationCoefficient = pc,
      participationStatus =
        if pc.isEmpty then ParticipationStatus.UNDEFINED_ZERO_DEGREE
        else ParticipationStatus.DEFINED
    )

  test("regression S7: degree 1, its only neighbour in a foreign community, P = 0 is valid"):
    val n = Seq("c2" -> 1L)
    assertEquals(
      BridgeMeasure.compute("c1", n, ParticipationWeighting.UNWEIGHTED_EDGE_COUNT),
      (1L, 1L, 1L, Some(0.0))
    )
    val m = measured("c1", n, ParticipationWeighting.UNWEIGHTED_EDGE_COUNT)
    assertEquals(BridgeMeasure.validate(m), Vector.empty)
    val positive = m.copy(participationCoefficient = Some(0.1))
    assert(fieldsOf(BridgeMeasure.validate(positive))("participationCoefficient"))

  test("all neighbours in one foreign community: P = 0 for both weightings; > 0 is rejected"):
    for w <- ParticipationWeighting.values do
      val m = measured("c1", Seq("c2" -> 1L, "c2" -> 3L, "c2" -> 2L), w)
      assertEquals(
        (m.degree, m.crossCommunityDegree, m.distinctNeighbouringCommunities),
        (3L, 3L, 1L)
      )
      assertEqualsDouble(m.participationCoefficient.get, 0.0, 1e-12)
      assertEquals(BridgeMeasure.validate(m), Vector.empty, w.toString)
      val bad = m.copy(participationCoefficient = Some(0.2))
      assert(fieldsOf(BridgeMeasure.validate(bad))("participationCoefficient"))
    val two =
      measured("c1", Seq("c2" -> 1L, "c3" -> 1L), ParticipationWeighting.UNWEIGHTED_EDGE_COUNT)
    assert(
      fieldsOf(BridgeMeasure.validate(two.copy(participationCoefficient = Some(0.0))))(
        "participationCoefficient"
      )
    )

  test("validate accepts every output of compute (exhaustive small configurations)"):
    val labels = Vector("c0", "c1", "c2", "c3")
    def sequences(n: Int): Vector[Vector[String]] =
      if n == 0 then Vector(Vector.empty)
      else sequences(n - 1).flatMap(s => labels.map(s :+ _))
    var checked = 0
    for
      n <- 0 to 4
      s <- sequences(n)
      weights <- Vector(s.map(_ => 1L), s.indices.map(i => (i % 3 + 1).toLong).toVector)
      w <- ParticipationWeighting.values
    do
      val m = measured("c0", s.zip(weights), w)
      assertEquals(BridgeMeasure.validate(m), Vector.empty, s"$s $weights $w")
      checked += 1
    assertEquals(checked, (1 + 4 + 16 + 64 + 256) * 2 * 2)

  // k-core -----------------------------------------------------------------------------------

  test("k-core: exact coreness only when converged"):
    assertEquals(KCore.validate(kcore), Vector.empty)
    val f = (k: KCore) => fieldsOf(KCore.validate(k))
    val unconverged = kcore.copy(status = ConvergenceStatus.UNCONVERGED, iterations = 20)
    assert(f(unconverged)("coreness"))
    assertEquals(
      KCore.validate(unconverged.copy(coreness = None, corenessUpperBound = Some(3))),
      Vector.empty
    )
    assert(f(unconverged.copy(coreness = None, iterations = 5))("iterations"))
    assert(f(kcore.copy(corenessUpperBound = Some(3)))("corenessUpperBound"))
    assert(f(kcore.copy(coreness = Some(5)))("coreness"))

  // paths --------------------------------------------------------------------------------------

  test("path evidence: FOUND carries an exact, consistent path within the bound"):
    assertEquals(PathEvidence.validate(pathEvidence), Vector.empty)
    val f = (p: PathEvidence) => PathEvidence.validate(p).map(_.field).toSet
    assert(f(pathEvidence.copy(maxDepth = 0))("maxDepth"))
    assert(f(pathEvidence.copy(distance = Some(2)))("researcherPath"))
    assert(f(pathEvidence.copy(policyVersion = "er-v2")).contains("edgePath[0]"))
    assert(f(pathEvidence.copy(targetResearcherId = researcherA)).contains("targetResearcherId"))

  test("path evidence: NOT_WITHIN_BOUND and DIFFERENT_COMPONENT carry no path"):
    val none = pathEvidence.copy(
      status = PathStatus.NOT_WITHIN_BOUND,
      distance = None,
      researcherPath = Vector.empty,
      edgePath = Vector.empty
    )
    assertEquals(PathEvidence.validate(none), Vector.empty)
    assert(PathEvidence.validate(none.copy(distance = Some(1))).nonEmpty)
    val different = none.copy(status = PathStatus.DIFFERENT_COMPONENT)
    assertEquals(PathEvidence.validate(different), Vector.empty)
    val unsure = different.copy(componentStatus = ConvergenceStatus.UNCONVERGED)
    assert(fieldsOf(PathEvidence.validate(unsure))("componentStatus"))

  test("path ID keeps query direction and the bound"):
    assertNotEquals(
      PathId.of(key, researcherA, researcherB, 3, "bounded-bfs-v1"),
      PathId.of(key, researcherB, researcherA, 3, "bounded-bfs-v1")
    )
    assertNotEquals(
      PathId.of(key, researcherA, researcherB, 3, "bounded-bfs-v1"),
      PathId.of(key, researcherA, researcherB, 4, "bounded-bfs-v1")
    )

  test("path statistics: sampled values never yield an exact diameter"):
    assertEquals(PathStatistics.validate(pathStatistics), Vector.empty)
    val f = (s: PathStatistics) => fieldsOf(PathStatistics.validate(s))
    assert(f(pathStatistics.copy(exactDiameter = Some(6)))("exactDiameter"))
    assert(f(pathStatistics.copy(sampleSeed = None))("sampleSeed"))
    assert(f(pathStatistics.copy(effectiveDiameter = Some(7.0)))("effectiveDiameter"))
    assert(f(pathStatistics.copy(effectiveDiameterPercentile = 0.0))("effectiveDiameterPercentile"))
    assert(f(pathStatistics.copy(reachablePairs = 0))("reachablePairs"))

  test("path statistics: exact diameter only over every source of a converged scope"):
    val exact = pathStatistics.copy(
      method = PathStatisticsMethod.EXACT_ALL_SOURCES,
      sampleSize = 40,
      sampleSeed = None,
      exactDiameter = Some(6)
    )
    assertEquals(PathStatistics.validate(exact), Vector.empty)
    val f = (s: PathStatistics) => fieldsOf(PathStatistics.validate(s))
    assert(f(exact.copy(sampleSize = 39))("sampleSize"))
    assert(f(exact.copy(componentStatus = ConvergenceStatus.UNCONVERGED))("componentStatus"))
    assert(f(exact.copy(exactDiameter = Some(7)))("exactDiameter"))
    // an exact single-component scope with reachable pairs must publish its diameter
    assert(f(exact.copy(exactDiameter = None))("exactDiameter"))

  // review r1 finding 1: the i03 shape, a whole-window scope of 15 disjoint cliques
  private val disconnectedExact = pathStatistics.copy(
    componentId = None,
    scopeSize = 45,
    scopeComponentCount = Some(15L),
    method = PathStatisticsMethod.EXACT_ALL_SOURCES,
    sampleSize = 45,
    sampleSeed = None,
    reachablePairs = 90,
    averageDistance = Some(1.0),
    effectiveDiameter = Some(1.0),
    maxObservedDistance = Some(1),
    exactDiameter = Some(1)
  )

  test("path statistics: a disconnected exact scope never carries an exact diameter"):
    val f = (s: PathStatistics) => fieldsOf(PathStatistics.validate(s))
    assert(f(disconnectedExact)("exactDiameter"))
    // the same scope without a diameter is valid: exact averages over reachable pairs only
    assertEquals(
      PathStatistics.validate(disconnectedExact.copy(exactDiameter = None)),
      Vector.empty
    )

  test("path statistics: a window scope that happens to be one component still has no componentId"):
    val f = (s: PathStatistics) => fieldsOf(PathStatistics.validate(s))
    val oneComponentWindow = disconnectedExact.copy(scopeComponentCount = Some(1L))
    assert(f(oneComponentWindow)("exactDiameter"))
    assertEquals(
      PathStatistics.validate(oneComponentWindow.copy(exactDiameter = None)),
      Vector.empty
    )

  test("path statistics: scopeComponentCount present iff converged, 1 for a component scope"):
    val f = (s: PathStatistics) => fieldsOf(PathStatistics.validate(s))
    assert(f(pathStatistics.copy(scopeComponentCount = Some(2L)))("scopeComponentCount"))
    assert(f(pathStatistics.copy(scopeComponentCount = None))("scopeComponentCount"))
    assert(f(disconnectedExact.copy(scopeComponentCount = Some(46L)))("scopeComponentCount"))
    val unconverged = pathStatistics.copy(componentStatus = ConvergenceStatus.UNCONVERGED)
    assert(f(unconverged)("scopeComponentCount"))
    assertEquals(
      PathStatistics.validate(unconverged.copy(scopeComponentCount = None)),
      Vector.empty
    )
    // sampled statistics never carry a diameter, even over a single component
    assert(f(pathStatistics.copy(exactDiameter = Some(6)))("exactDiameter"))
