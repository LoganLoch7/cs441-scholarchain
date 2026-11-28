package scholarchain.core.p6

import scala.collection.mutable
import scala.util.Random

import scholarchain.core.enums.CommunityStatus
import scholarchain.core.model.{LabelPropagation, LabelPropagationAlgorithm}
import scholarchain.core.model.LabelPropagationParameters
import scholarchain.core.model.LabelPropagation.Decision

/** Exact convergence / cycle decision of label-propagation-v1 (SPEC-P6-SCALE-V2 section 2). */
class LabelPropagationDecideSuite extends munit.FunSuite:
  private def params(cap: Int, lookback: Int, self: Double = 1.0) =
    LabelPropagationParameters(self, cap, lookback)

  private def stop(s: CommunityStatus) = Right(Decision.Stop(s))

  test("precedence: CONVERGED, then CYCLE_DETECTED, then CAP_REACHED, else Continue"):
    val p = params(cap = 5, lookback = 3)
    assertEquals(LabelPropagation.decide(3, Vector(0L, 0L, 0L), p), stop(CommunityStatus.CONVERGED))
    assertEquals(LabelPropagation.decide(3, Vector(0L, 4L, 4L), p), stop(CommunityStatus.CONVERGED))
    assertEquals(
      LabelPropagation.decide(3, Vector(2L, 0L, 4L), p),
      stop(CommunityStatus.CYCLE_DETECTED)
    )
    assertEquals(
      LabelPropagation.decide(3, Vector(2L, 4L, 0L), p),
      stop(CommunityStatus.CYCLE_DETECTED)
    )
    assertEquals(LabelPropagation.decide(3, Vector(2L, 4L, 1L), p), Right(Decision.Continue))
    assertEquals(
      LabelPropagation.decide(5, Vector(2L, 4L, 1L), p),
      stop(CommunityStatus.CAP_REACHED)
    )
    assertEquals(LabelPropagation.decide(5, Vector(0L, 4L, 1L), p), stop(CommunityStatus.CONVERGED))
    assertEquals(
      LabelPropagation.decide(5, Vector(3L, 0L, 1L), p),
      stop(CommunityStatus.CYCLE_DETECTED)
    )

  test("cycleLookback = 1 can never yield CYCLE_DETECTED"):
    val p = params(cap = 4, lookback = 1)
    for i <- 1 to 4; m <- Vector(0L, 1L, 7L) do
      val d = LabelPropagation.decide(i, Vector(m), p)
      assert(d != stop(CommunityStatus.CYCLE_DETECTED), s"$i $m")
    assertEquals(LabelPropagation.decide(4, Vector(1L), p), stop(CommunityStatus.CAP_REACHED))

  test("a period-3 cycle is detectable with lookback 3 but not with lookback 2"):
    // after update 3: differs from A_2 and A_1, equals A_0
    assertEquals(
      LabelPropagation.decide(3, Vector(2L, 2L, 0L), params(10, 3)),
      stop(CommunityStatus.CYCLE_DETECTED)
    )
    // lookback 2 retains only A_2 and A_1: the same situation is not a cycle
    assertEquals(
      LabelPropagation.decide(3, Vector(2L, 2L), params(10, 2)),
      Right(Decision.Continue)
    )

  test("boundaries fail closed"):
    val p = params(cap = 5, lookback = 3)
    assert(LabelPropagation.decide(0, Vector(), p).isLeft, "iteration 0")
    assert(LabelPropagation.decide(6, Vector(1L, 1L, 1L), p).isLeft, "beyond the cap")
    assert(LabelPropagation.decide(3, Vector(1L, 1L), p).isLeft, "too short")
    assert(LabelPropagation.decide(3, Vector(1L, 1L, 1L, 1L), p).isLeft, "too long")
    assert(LabelPropagation.decide(1, Vector(1L, 1L), p).isLeft, "iteration < lookback")
    assertEquals(LabelPropagation.decide(1, Vector(1L), p), Right(Decision.Continue))
    assertEquals(LabelPropagation.decide(2, Vector(1L, 1L), p), Right(Decision.Continue))
    assert(LabelPropagation.decide(3, Vector(1L, -1L, 1L), p).isLeft, "negative")
    assert(LabelPropagation.decide(1, Vector(1L), params(cap = 2, lookback = 3)).isLeft, "params")

  private val pair = (Vector("a", "b"), Vector(("a", "b", 1.0)))

  test("two oscillating nodes: lookback 2 detects the period-2 cycle at update 2"):
    val r = LabelPropagation.run(pair._1, pair._2, params(cap = 10, lookback = 2, self = 0.0))
    assertEquals((r.status, r.iterations), (CommunityStatus.CYCLE_DETECTED, 2))

  test("two oscillating nodes: lookback 1 runs to the cap (documented)"):
    val r = LabelPropagation.run(pair._1, pair._2, params(cap = 10, lookback = 1, self = 0.0))
    assertEquals((r.status, r.iterations), (CommunityStatus.CAP_REACHED, 10))

  /** Frozen copy of the pre-refactor history-based oracle loop (reference for equivalence). */
  private def legacyRun(
      nodes: Vector[String],
      edges: Vector[(String, String, Double)],
      p: LabelPropagationParameters
  ): LabelPropagation.Result =
    val adjacency = mutable.Map[String, Vector[(String, Double)]]()
    edges.foreach { (a, b, w) =>
      adjacency(a) = adjacency.getOrElse(a, Vector.empty) :+ (b -> w)
      adjacency(b) = adjacency.getOrElse(b, Vector.empty) :+ (a -> w)
    }
    val adj = adjacency.toMap
    var current = nodes.map(n => n -> n).toMap
    var history = Vector(current)
    var i = 0
    var result: Option[LabelPropagation.Result] = None
    while result.isEmpty do
      i += 1
      val next = LabelPropagation.step(current, adj, p.selfWeight)
      if next == current then
        result = Some(LabelPropagation.Result(next, CommunityStatus.CONVERGED, i))
      else if history.takeRight(p.cycleLookback).contains(next) then
        result = Some(LabelPropagation.Result(next, CommunityStatus.CYCLE_DETECTED, i))
      else if i == p.iterationCap then
        result = Some(LabelPropagation.Result(next, CommunityStatus.CAP_REACHED, i))
      else
        history = (history :+ next).takeRight(p.cycleLookback)
        current = next
    result.get

  // rule 2' (label-propagation-v2, SPEC-P6-LPA-V2 section 1.1) ------------------------------------

  private def v2(cap: Int, lookback: Int) =
    LabelPropagationParameters(1.0, cap, lookback, Some(LabelPropagationAlgorithm.V2))

  private val invariant = Left("label-propagation-v2 invariant violated: CYCLE_DETECTED")

  test("rule 2': a v2 zero mismatch at k >= 2 is an invariant failure, never CYCLE_DETECTED"):
    val p = v2(cap = 5, lookback = 3)
    assertEquals(LabelPropagation.V2CycleInvariantMessage, invariant.value)
    assertEquals(LabelPropagation.decide(3, Vector(2L, 0L, 4L), p), invariant)
    assertEquals(LabelPropagation.decide(3, Vector(2L, 4L, 0L), p), invariant)
    assertEquals(LabelPropagation.decide(5, Vector(3L, 0L, 1L), p), invariant)
    assertEquals(LabelPropagation.decide(2, Vector(1L, 0L), p), invariant)

  test("rule 2': CONVERGED precedence, CAP_REACHED and Continue are unchanged for v2"):
    val p = v2(cap = 5, lookback = 3)
    assertEquals(LabelPropagation.decide(3, Vector(0L, 0L, 0L), p), stop(CommunityStatus.CONVERGED))
    assertEquals(LabelPropagation.decide(3, Vector(0L, 4L, 4L), p), stop(CommunityStatus.CONVERGED))
    assertEquals(LabelPropagation.decide(5, Vector(0L, 4L, 1L), p), stop(CommunityStatus.CONVERGED))
    assertEquals(LabelPropagation.decide(3, Vector(2L, 4L, 1L), p), Right(Decision.Continue))
    assertEquals(
      LabelPropagation.decide(5, Vector(2L, 4L, 1L), p),
      stop(CommunityStatus.CAP_REACHED)
    )
    val single = v2(cap = 4, lookback = 1)
    assertEquals(LabelPropagation.decide(4, Vector(1L), single), stop(CommunityStatus.CAP_REACHED))
    assertEquals(LabelPropagation.decide(2, Vector(0L), single), stop(CommunityStatus.CONVERGED))

  test("rule 2': boundaries still fail closed for v2; Some(V1) parameters are invalid"):
    val p = v2(cap = 5, lookback = 3)
    assertEquals(LabelPropagation.decide(0, Vector(), p), Left("iteration 0 is outside 1..5"))
    assert(LabelPropagation.decide(3, Vector(1L, 1L), p).isLeft, "too short")
    assert(LabelPropagation.decide(3, Vector(1L, -1L, 1L), p).isLeft, "negative")
    val explicitV1 = LabelPropagationParameters(1.0, 5, 3, Some(LabelPropagationAlgorithm.V1))
    assertEquals(LabelPropagation.decide(1, Vector(1L), explicitV1), Left("invalid parameters"))

  test("rule 2' leaves v1 unchanged: the same vectors still give CYCLE_DETECTED"):
    val p = params(cap = 5, lookback = 3)
    for m <- Vector(Vector(2L, 0L, 4L), Vector(2L, 4L, 0L)) do
      assertEquals(LabelPropagation.decide(3, m, p), stop(CommunityStatus.CYCLE_DETECTED))

  test("the refactored oracle equals the frozen history-based loop on seeded random graphs"):
    val rnd = Random(20261113L)
    var cycles = 0
    for _ <- 1 to 300 do
      val n = 2 + rnd.nextInt(8)
      val nodes = (0 until n).map(i => s"n$i").toVector
      val edges = for
        i <- 0 until n
        j <- i + 1 until n
        if rnd.nextDouble() < 0.4
      yield (nodes(i), nodes(j), (1 + rnd.nextInt(3)).toDouble)
      val cap = 1 + rnd.nextInt(8)
      val p = params(cap, 1 + rnd.nextInt(cap), Vector(0.0, 0.5, 1.0)(rnd.nextInt(3)))
      val expected = legacyRun(nodes, edges.toVector, p)
      assertEquals(LabelPropagation.run(nodes, edges, p), expected, s"$nodes $edges $p")
      if expected.status == CommunityStatus.CYCLE_DETECTED then cycles += 1
    assert(cycles > 0, "the sample must contain cycles")
