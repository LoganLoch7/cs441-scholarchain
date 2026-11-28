package scholarchain.core.p6

import scala.util.Random

import scholarchain.core.enums.CommunityStatus
import scholarchain.core.id.CodePointOrder
import scholarchain.core.model.{LabelPropagation, LabelPropagationAlgorithm}
import scholarchain.core.model.LabelPropagationParameters

/** label-propagation-v2 (core SPEC-P6-LPA-V2): hand-derived goldens, the exact arithmetic contract,
  * the v2 preconditions, and seeded properties against a test-local exact reference (BigDecimal
  * scores, written here independently of the implementation's Long/Double comparison).
  */
class LabelPropagationV2Suite extends munit.FunSuite:
  import CommunityStatus.{CAP_REACHED, CONVERGED, CYCLE_DETECTED}

  private type Edge = (String, String, Long)
  private type Adjacency = Map[String, Vector[(String, Long)]]

  private val Pow51: Long = 1L << 51
  private val Pow52: Long = 1L << 52

  private def v2(self: Double, cap: Int = 10, lookback: Int = 2) =
    LabelPropagationParameters(self, cap, lookback, Some(LabelPropagationAlgorithm.V2))

  private def v1(self: Double, cap: Int = 10, lookback: Int = 2) =
    LabelPropagationParameters(self, cap, lookback)

  private def run(nodes: Seq[String], edges: Seq[Edge], p: LabelPropagationParameters) =
    LabelPropagation.run(nodes, edges.map((a, b, w) => (a, b, w.toDouble)), p)

  private def result(labels: Map[String, String], status: CommunityStatus, iterations: Int) =
    LabelPropagation.Result(labels, status, iterations)

  private def adjacency(edges: Seq[Edge]): Adjacency =
    edges
      .flatMap((a, b, w) => Vector(a -> (b, w), b -> (a, w)))
      .groupMap(_._1)(_._2)
      .map((k, v) => k -> v.toVector)

  private def own(nodes: Seq[String]): Map[String, String] = nodes.map(n => n -> n).toMap
  private def same(nodes: Seq[String], l: String): Map[String, String] = nodes.map(_ -> l).toMap

  // hand-derived goldens ---------------------------------------------------------------------

  private val k2 = Vector("a", "b")

  test("K2 w=2 s=1: v2 CONVERGED@2 as one community; v1 CYCLE_DETECTED@2"):
    // round 1: a wants b (d = 2 > 1), b wants a; b is blocked by a (a <cp b, other target)
    val edges = Vector(("a", "b", 2L))
    assertEquals(LabelPropagation.stepV2(own(k2), adjacency(edges), 1.0), same(k2, "b"))
    assertEquals(run(k2, edges, v2(1.0)), result(same(k2, "b"), CONVERGED, 2))
    val r1 = run(k2, edges, v1(1.0))
    assertEquals((r1.status, r1.iterations), (CYCLE_DETECTED, 2))

  test("K2 w=1 s=0: v2 CONVERGED@2 as one community; v1 CYCLE_DETECTED@2"):
    val edges = Vector(("a", "b", 1L))
    assertEquals(run(k2, edges, v2(0.0)), result(same(k2, "b"), CONVERGED, 2))
    val r1 = run(k2, edges, v1(0.0))
    assertEquals((r1.status, r1.iterations), (CYCLE_DETECTED, 2))

  test("K2 w=1 s=1: T1 tie d == s goes to the smaller label; v1 and v2 CONVERGED@2"):
    // a: B = b, d = 1 == s, min(b, a) = a (no move); b: B = a, d = 1 == s, min(a, b) = a (moves)
    val edges = Vector(("a", "b", 1L))
    assertEquals(LabelPropagation.stepV2(own(k2), adjacency(edges), 1.0), same(k2, "a"))
    assertEquals(run(k2, edges, v2(1.0)), result(same(k2, "a"), CONVERGED, 2))
    assertEquals(run(k2, edges, v1(1.0)), result(same(k2, "a"), CONVERGED, 2))

  test("path a-b-c w=2,2 s=1: v2 CONVERGED@3 (one mover per round); v1 CYCLE_DETECTED@3"):
    // r1: all want (a->b, b->a, c->b); only a moves. r2: c wants b and moves. r3: no want.
    val nodes = Vector("a", "b", "c")
    val edges = Vector(("a", "b", 2L), ("b", "c", 2L))
    val adj = adjacency(edges)
    val a1 = Map("a" -> "b", "b" -> "b", "c" -> "c")
    assertEquals(LabelPropagation.stepV2(own(nodes), adj, 1.0), a1)
    assertEquals(LabelPropagation.stepV2(a1, adj, 1.0), same(nodes, "b"))
    assertEquals(run(nodes, edges, v2(1.0)), result(same(nodes, "b"), CONVERGED, 3))
    // v1: A1 = {b, a, b}, A2 = {a, b, a}, A3 = A1 (period 2)
    val r1 = run(nodes, edges, v1(1.0))
    assertEquals((r1.status, r1.iterations), (CYCLE_DETECTED, 3))

  private val p5 = Vector("a", "b", "c", "d", "e")
  private val p5Edges = Vector(("a", "b", 1L), ("b", "c", 1L), ("c", "d", 1L), ("d", "e", 1L))

  test("ID-ordered unit path of 5 nodes, s=1: one label front per round, CONVERGED@5"):
    val adj = adjacency(p5Edges)
    val expected = Vector(
      Map("a" -> "a", "b" -> "a", "c" -> "c", "d" -> "d", "e" -> "e"),
      Map("a" -> "a", "b" -> "a", "c" -> "a", "d" -> "d", "e" -> "e"),
      Map("a" -> "a", "b" -> "a", "c" -> "a", "d" -> "a", "e" -> "e"),
      same(p5, "a"),
      same(p5, "a")
    )
    var current = own(p5)
    expected.zipWithIndex.foreach { (e, i) =>
      current = LabelPropagation.stepV2(current, adj, 1.0)
      assertEquals(current, e, s"round ${i + 1}")
    }
    assertEquals(run(p5, p5Edges, v2(1.0, cap = 5)), result(same(p5, "a"), CONVERGED, 5))

  test("ID-ordered unit path of 5 nodes, s=1, cap 4: CAP_REACHED@4 (not yet confirmed)"):
    assertEquals(run(p5, p5Edges, v2(1.0, cap = 4)), result(same(p5, "a"), CAP_REACHED, 4))

  test("isolated K5 and K3, w=1 s=1: same-target movers move together, CONVERGED@2 like v1"):
    for n <- Vector(5, 3) do
      val nodes = p5.take(n)
      val edges = for i <- 0 until n; j <- i + 1 until n yield (nodes(i), nodes(j), 1L)
      val adj = adjacency(edges)
      assertEquals(LabelPropagation.stepV2(own(nodes), adj, 1.0), same(nodes, "a"), s"K$n")
      assertEquals(run(nodes, edges, v2(1.0)), result(same(nodes, "a"), CONVERGED, 2), s"K$n")
      assertEquals(run(nodes, edges, v1(1.0)), result(same(nodes, "a"), CONVERGED, 2), s"K$n")

  test("F1: isolated nodes keep their own label with s=0, CONVERGED@1 under v1 and v2"):
    val nodes = Vector("x", "y")
    assertEquals(LabelPropagation.stepV2(own(nodes), Map.empty, 0.0), own(nodes))
    assertEquals(run(nodes, Vector.empty, v2(0.0)), result(own(nodes), CONVERGED, 1))
    assertEquals(run(nodes, Vector.empty, v1(0.0)), result(own(nodes), CONVERGED, 1))

  test("Double trap a<b<c<d, weights 2^51, s=0.1: stepV2 exact no move; v1 Double moves d"):
    val edges = Vector(("a", "b", Pow51), ("a", "d", Pow51), ("c", "d", Pow51))
    val assignment = Map("a" -> "a", "b" -> "a", "c" -> "c", "d" -> "c")
    // exact: d has N(c) = N(a) = 2^51, d = 0 < 0.1, keeps c; a likewise keeps a
    assertEquals(LabelPropagation.stepV2(assignment, adjacency(edges), 0.1), assignment)
    // v1 Double: 0.1 + 2^51 rounds to 2^51, so d ties a and c and takes a
    assert(0.1 + Pow51.toDouble == Pow51.toDouble)
    val doubleAdj = adjacency(edges).map((k, v) => k -> v.map((u, w) => u -> w.toDouble))
    assertEquals(
      LabelPropagation.step(assignment, doubleAdj, 0.1),
      Map("a" -> "a", "b" -> "a", "c" -> "c", "d" -> "a")
    )

  test("path r2-r1-r4-r3, weights 2^51, s=0.1: v2 CONVERGED@2 with two communities"):
    // r1 moves to r2 and r3 to r4 in round 1 (r2 and r4 are blocked); round 2: every d = 0 < 0.1
    val nodes = Vector("r1", "r2", "r3", "r4")
    val edges = Vector(("r2", "r1", Pow51), ("r1", "r4", Pow51), ("r4", "r3", Pow51))
    val expected = Map("r1" -> "r2", "r2" -> "r2", "r3" -> "r4", "r4" -> "r4")
    assertEquals(run(nodes, edges, v2(0.1)), result(expected, CONVERGED, 2))

  test("non-integer s is compared exactly: d > s moves, d < s keeps, never a tie"):
    val one = Vector(("a", "b", 1L))
    val two = Vector(("a", "b", 2L))
    assertEquals(run(k2, one, v2(0.5)), result(same(k2, "b"), CONVERGED, 2))
    assertEquals(run(k2, one, v2(1.5)), result(own(k2), CONVERGED, 1))
    assertEquals(run(k2, two, v2(1.5)), result(same(k2, "b"), CONVERGED, 2))
    // only c can want to move (d = N(a) - N(c) = 2); a (B = c, d = -1) and b (no other label)
    // keep their labels: s = 2.5 keeps c, s = 1.5 moves c, s = 2.0 ties and goes to min(a, c)
    val star = Vector(("a", "b", 3L), ("a", "c", 2L))
    val labels = Map("a" -> "a", "b" -> "a", "c" -> "c")
    val adj = adjacency(star)
    assertEquals(LabelPropagation.stepV2(labels, adj, 2.5), labels)
    assertEquals(LabelPropagation.stepV2(labels, adj, 1.5), same(labels.keys.toSeq, "a"))
    assertEquals(LabelPropagation.stepV2(labels, adj, 2.0), same(labels.keys.toSeq, "a"))

  test("s = 0.5 exactness boundary: W + 0.5 <= 2^52 keeps every v1 Double sum exact"):
    // the largest integer W with W + 0.5 <= 2^52 is 2^52 - 1; above it the sum rounds
    assert((Pow52 - 1).toDouble + 0.5 - (Pow52 - 1).toDouble == 0.5)
    assert(Pow52.toDouble + 0.5 == Pow52.toDouble)
    // inside the bound (W = 2^52 - 2): v1 Double scoring and v2 take the same step
    val n = Pow51 - 1
    val edges = Vector(("v", "m", n), ("v", "a", n))
    val labels = Map("a" -> "a", "m" -> "v", "v" -> "v")
    val expected = Map("a" -> "v", "m" -> "v", "v" -> "v")
    val doubleAdj = adjacency(edges).map((k, x) => k -> x.map((u, w) => u -> w.toDouble))
    assertEquals(LabelPropagation.stepV2(labels, adjacency(edges), 0.5), expected)
    assertEquals(LabelPropagation.step(labels, doubleAdj, 0.5), expected)

  // preconditions -------------------------------------------------------------------------------

  test("v2 preconditions: integer weights >= 1, no self-loop, no duplicate, W < 2^53"):
    val nodes = Vector("a", "b", "c")
    def bad(edges: Vector[(String, String, Double)]) =
      intercept[IllegalArgumentException](LabelPropagation.run(nodes, edges, v2(1.0)))
    bad(Vector(("a", "b", 1.5)))
    bad(Vector(("a", "b", 0.5)))
    bad(Vector(("a", "b", 0.0)))
    bad(Vector(("a", "b", Double.NaN)))
    bad(Vector(("a", "b", Double.PositiveInfinity)))
    bad(Vector(("a", "a", 1.0)))
    bad(Vector(("a", "b", 1.0), ("a", "b", 1.0)))
    bad(Vector(("a", "b", 1.0), ("b", "a", 1.0)))
    bad(Vector(("a", "b", Pow52.toDouble), ("b", "c", Pow52.toDouble)))
    // W = 2^53 - 1 is accepted: r1 a -> b; r2 c -> b (b keeps b: d = -1); r3 no want
    val edges = Vector(("a", "b", Pow52), ("b", "c", Pow52 - 1))
    assertEquals(run(nodes, edges, v2(1.0)), result(same(nodes, "b"), CONVERGED, 3))
    // Some(V1) is not a valid encoding
    intercept[IllegalArgumentException](
      LabelPropagation.run(
        nodes,
        Vector.empty,
        LabelPropagationParameters(1.0, 10, 2, Some(LabelPropagationAlgorithm.V1))
      )
    )

  test("v1 gets no new precondition: fractional weights and duplicate edges still run"):
    // s = 2 beats the neighbour score 1.5 + 0.25 at both nodes: CONVERGED@1
    val nodes = Vector("a", "b")
    val r = LabelPropagation.run(nodes, Vector(("a", "b", 1.5), ("b", "a", 0.25)), v1(2.0))
    assertEquals(r, result(own(nodes), CONVERGED, 1))

  test("stepV2 preconditions: weight >= 1, known distinct neighbour, |d| < 2^53, valid s"):
    val labels = own(k2)
    intercept[IllegalArgumentException](
      LabelPropagation.stepV2(labels, Map("a" -> Vector("b" -> 0L)), 1.0)
    )
    intercept[IllegalArgumentException](
      LabelPropagation.stepV2(labels, Map("a" -> Vector("a" -> 1L)), 1.0)
    )
    intercept[IllegalArgumentException](
      LabelPropagation.stepV2(labels, Map("a" -> Vector("z" -> 1L)), 1.0)
    )
    intercept[IllegalArgumentException](
      LabelPropagation.stepV2(labels, Map("a" -> Vector("b" -> (1L << 53))), 1.0)
    )
    intercept[IllegalArgumentException](
      LabelPropagation.stepV2(labels, Map("a" -> Vector("b" -> 1L)), -1.0)
    )
    intercept[IllegalArgumentException](
      LabelPropagation.stepV2(labels, Map("a" -> Vector("b" -> 1L)), Double.NaN)
    )

  // seeded properties against a test-local exact reference ----------------------------------------

  private val selfWeights = Vector(0.0, 0.1, 0.5, 1.0, 1.5, 2.0, 3.0)
  private val Zero = BigDecimal(0)

  /** T1 desired label of v by the mathematical rule: candidates are v's own label and the labels of
    * its neighbours; exact scores N(x) (+ s for the own label); ties to the smallest label.
    */
  private def exactDesired(
      v: String,
      labels: Map[String, String],
      adj: Adjacency,
      s: Double
  ): String =
    val o = labels(v)
    val sums = adj
      .getOrElse(v, Vector.empty)
      .groupMapReduce((u, _) => labels(u))((_, w) => BigDecimal(w))(_ + _)
    val exactS = BigDecimal(new java.math.BigDecimal(s))
    def score(x: String): BigDecimal = sums.getOrElse(x, Zero) + (if x == o then exactS else Zero)
    val candidates = (sums.keySet + o).toVector
    val best = candidates.map(score).max
    candidates.filter(x => score(x).compare(best) == 0).min(using CodePointOrder.ordering)

  /** One reference round: (desired labels, next assignment) by SPEC-P6-LPA-V2 section 1. */
  private def refRound(
      labels: Map[String, String],
      adj: Adjacency,
      s: Double
  ): (Map[String, String], Map[String, String]) =
    val desired = labels.map((v, _) => v -> exactDesired(v, labels, adj, s))
    def wants(u: String) = desired(u) != labels(u)
    val next = labels.map { (v, o) =>
      val conflict = adj.getOrElse(v, Vector.empty).exists { (u, _) =>
        CodePointOrder.compare(u, v) < 0 && wants(u) && desired(u) != desired(v)
      }
      v -> (if wants(v) && !conflict then desired(v) else o)
    }
    (desired, next)

  /** Reference run: the full trace A_0 .. A_i and the final status (no cycle rule). */
  private def refRun(
      nodes: Vector[String],
      edges: Vector[Edge],
      s: Double,
      cap: Int
  ): (Vector[Map[String, String]], CommunityStatus) =
    val adj = adjacency(edges)
    var trace = Vector(own(nodes))
    var status: Option[CommunityStatus] = None
    while status.isEmpty do
      val next = refRound(trace.last, adj, s)._2
      if next == trace.last then status = Some(CONVERGED)
      else if trace.size == cap then status = Some(CAP_REACHED)
      trace = trace :+ next
    (trace, status.get)

  private def randomGraph(rnd: Random): (Vector[String], Vector[Edge]) =
    val n = 1 + rnd.nextInt(9)
    val names = rnd.shuffle(Vector.tabulate(n)(i => s"n$i"))
    val edges = for
      i <- 0 until n
      j <- i + 1 until n
      if rnd.nextDouble() < 0.45
    yield (names(i), names(j), 1L + rnd.nextInt(3))
    (names, edges.toVector)

  private def randomLabels(rnd: Random, nodes: Vector[String]): Map[String, String] =
    nodes.map(v => v -> nodes(rnd.nextInt(nodes.size))).toMap

  private def phi(labels: Map[String, String], edges: Vector[Edge]): Long =
    edges.collect { case (a, b, w) if labels(a) == labels(b) => w }.sum

  private def rankSum(labels: Map[String, String], nodes: Vector[String]): Long =
    val rank = nodes.sorted(using CodePointOrder.ordering).zipWithIndex.toMap
    labels.values.map(l => rank(l).toLong).sum

  test("property: stepV2 equals the exact reference round; adjacent movers share targets"):
    val rnd = Random(20261119L)
    var conflicts = 0
    for _ <- 1 to 400 do
      val (nodes, edges) = randomGraph(rnd)
      val labels = randomLabels(rnd, nodes)
      val s = selfWeights(rnd.nextInt(selfWeights.size))
      val adj = adjacency(edges)
      val (desired, next) = refRound(labels, adj, s)
      val clue = s"$edges $labels $s"
      assertEquals(LabelPropagation.stepV2(labels, adj, s), next, clue)
      for (a, b, _) <- edges if next(a) != labels(a) && next(b) != labels(b) do
        assertEquals(next(a), next(b), clue)
      // without adjacent wanting nodes of different targets, a round is one exact v1 update
      val conflict = edges.exists { (a, b, _) =>
        desired(a) != labels(a) && desired(b) != labels(b) && desired(a) != desired(b)
      }
      if conflict then conflicts += 1 else assertEquals(next, desired, clue)
    assert(conflicts > 0, "the sample must contain conflicting rounds")

  test("property: movers applied one at a time in seeded orders are valid T1 steps"):
    val rnd = Random(20261120L)
    for _ <- 1 to 300 do
      val (nodes, edges) = randomGraph(rnd)
      val labels = randomLabels(rnd, nodes)
      val s = selfWeights(rnd.nextInt(selfWeights.size))
      val adj = adjacency(edges)
      val next = LabelPropagation.stepV2(labels, adj, s)
      val movers = nodes.filter(v => next(v) != labels(v))
      for _ <- 1 to 3 do
        var current = labels
        for v <- rnd.shuffle(movers) do
          val clue = s"step $v of $edges $labels $s"
          assertEquals(exactDesired(v, current, adj, s), next(v), clue)
          val gain = phi(current.updated(v, next(v)), edges) - phi(current, edges)
          if s > 0 then assert(gain >= math.ceil(s).toLong, clue)
          else
            val smaller = CodePointOrder.compare(next(v), current(v)) < 0
            assert(gain > 0 || (gain == 0 && smaller), clue)
          current = current.updated(v, next(v))
        assertEquals(current, next)

  test("property: v2 runs equal the reference, never repeat, raise Phi/Psi, end at fixed points"):
    val rnd = Random(20261121L)
    var converged = 0
    for _ <- 1 to 300 do
      val (nodes, edges) = randomGraph(rnd)
      val s = selfWeights(rnd.nextInt(selfWeights.size))
      val cap = 1 + rnd.nextInt(12)
      val p = v2(s, cap, 1 + rnd.nextInt(cap))
      val (trace, status) = refRun(nodes, edges, s, cap)
      val clue = s"$edges $p"
      val r = run(nodes, edges, p)
      assertEquals(r, result(trace.last, status, trace.size - 1), clue)
      assertNotEquals(r.status, CYCLE_DETECTED)
      val repeats = if status == CONVERGED then 1 else 0
      assertEquals(trace.distinct.size, trace.size - repeats, clue)
      trace.zip(trace.drop(1)).foreach { (a, b) =>
        val movers = nodes.count(v => a(v) != b(v)).toLong
        val gain = phi(b, edges) - phi(a, edges)
        if s > 0 then assert(gain >= math.ceil(s).toLong * movers, clue)
        else if movers > 0 then assert(gain > 0 || rankSum(b, nodes) < rankSum(a, nodes), clue)
      }
      if status == CONVERGED then
        converged += 1
        val adj = adjacency(edges)
        nodes.foreach(v => assertEquals(exactDesired(v, trace.last, adj, s), trace.last(v), clue))
    assert(converged > 30, s"only $converged converged")

  test("property: s = 0 runs never cycle (finiteness only; no round bound is claimed)"):
    val rnd = Random(20261122L)
    for _ <- 1 to 200 do
      val (nodes, edges) = randomGraph(rnd)
      val r = run(nodes, edges, v2(0.0, cap = 100, lookback = 100))
      assert(r.status == CONVERGED || r.status == CAP_REACHED, s"$edges ${r.status}")

  test("property: for s > 0 a v2 run converges within floor(W / ceil(s)) + 1 rounds"):
    val rnd = Random(20261123L)
    for _ <- 1 to 300 do
      val (nodes, edges) = randomGraph(rnd)
      val s = selfWeights.filter(_ > 0)(rnd.nextInt(selfWeights.size - 1))
      val w = edges.map(_._3).sum
      val bound = (w / math.ceil(s).toLong + 1).toInt
      val r = run(nodes, edges, v2(s, cap = bound, lookback = 1))
      assertEquals(r.status, CONVERGED, s"$edges $s bound $bound")
      assert(r.iterations <= bound)

  test("property: v2 results do not depend on node order, edge order or orientation"):
    val rnd = Random(20261124L)
    for _ <- 1 to 200 do
      val (nodes, edges) = randomGraph(rnd)
      val p = v2(selfWeights(rnd.nextInt(selfWeights.size)), cap = 30, lookback = 3)
      val flipped = rnd.shuffle(edges).map { (a, b, w) =>
        if rnd.nextBoolean() then (b, a, w) else (a, b, w)
      }
      assertEquals(run(rnd.shuffle(nodes), flipped, p), run(nodes, edges, p), s"$edges $p")
