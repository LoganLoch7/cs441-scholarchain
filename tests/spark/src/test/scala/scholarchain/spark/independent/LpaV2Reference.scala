package scholarchain.spark.independent

import scala.collection.mutable

/** test-engineer's INDEPENDENT reference of label-propagation-v2, written from the specification
  * TEXT only (modules/core/SPEC-P6-LPA-V2.md: section 1 rule with the same-target exemption,
  * section 2 arithmetic contract, section 1.1 rule 2' of decide).
  *
  * It never calls the core or Spark implementations (`LabelPropagation`, `stepV2`, `decide`,
  * `propagateV2`, ...). It reuses only test-engineer's own helpers: [[ScaleOracle.cpCompare]] /
  * [[ScaleOracle.CodePointOrdering]] for code-point order and, for v1 contrasts only, [[Oracle]] /
  * [[ScaleOracle.lpaExact]] (whose Double scorers are NOT used for v2).
  *
  * Rule (one round = one iteration, A_0 = own IDs):
  *   - for each node v with current label o, N(x) = exact Long sum of the weights of v's edges to
  *     neighbours currently labelled x; the candidate labels are o and the labels currently held by
  *     v's neighbours (F1); own score N(o) + s, any other label N(x);
  *   - T1: D(v) = code-point-smallest candidate of maximal score, own label included;
  *   - Want = {v : D(v) != o}; v MOVES iff v in Want and no neighbour u <cp v with u in Want and
  *     D(u) != D(v) (same-target exemption); all movers take D(v) simultaneously;
  *   - decide as label-propagation-v1 (mismatch_k over the last L assignments; mismatch_1 == 0 ->
  *     CONVERGED; else i == cap -> CAP_REACHED) except rule 2': a zero mismatch at some k >= 2 is a
  *     FAILURE (Left "label-propagation-v2 invariant violated: CYCLE_DETECTED"), never a status.
  *
  * Arithmetic: the main path [[desired]] uses the floor formulation (B = code-point-smallest label
  * of maximal N among the neighbour labels other than o; d = N(B) - N(o) as a Long; B iff d >
  * floor(s); tie iff s is an integer and d == s; no score N(o) + s is ever formed). Two further
  * formulations exist so the suites can check them against each other: [[desiredByDifference]] (the
  * contract's d.toDouble vs s text) and [[desiredExactScores]] (the mathematical rule with every
  * score formed exactly as a java.math.BigDecimal). [[v1ExactStep]] (the exact v1 synchronous rule)
  * uses the BigDecimal formulation, so fixed-point checks compare distinct code paths.
  *
  * Preconditions (A1-A4): every weight an integer >= 1, no self-loops, no duplicate edges (either
  * orientation), W < 2^53, s finite and >= 0, cap >= 1, lookback >= 1. Violations are `Left`s.
  */
object LpaV2Reference:
  val Two53: Long = 1L << 53
  val CycleInvariant: String = "label-propagation-v2 invariant violated: CYCLE_DETECTED"

  type Assignment = Map[String, String]

  private def cpLess(a: String, b: String): Boolean = ScaleOracle.cpCompare(a, b) < 0

  def cpMin(a: String, b: String): String = if ScaleOracle.cpCompare(a, b) <= 0 then a else b

  /** A validated window graph: nodes in code-point order, each undirected edge once as (smaller,
    * larger, weight), adjacency both ways, exact total weight W < 2^53.
    */
  final case class Graph(
      nodes: Vector[String],
      edges: Vector[(String, String, Long)],
      adj: Map[String, Vector[(String, Long)]],
      totalWeight: Long
  ):
    lazy val rank: Map[String, Int] = nodes.zipWithIndex.toMap
    def neighbours(v: String): Vector[(String, Long)] = adj.getOrElse(v, Vector.empty)
    def identity: Assignment = nodes.map(v => v -> v).toMap

    /** The same graph for the v1 contrasts in [[Oracle]] / [[ScaleOracle]]. */
    def toOGraph: Oracle.OGraph = Oracle.OGraph.of(nodes, edges)

  // ---------------------------------------------------------------- preconditions

  /** Builds a graph; the node set is `nodes` plus every edge endpoint. */
  def build(
      nodes: Iterable[String],
      edges: Iterable[(String, String, Long)]
  ): Either[String, Graph] =
    val seen = mutable.Set[(String, String)]()
    val kept = Vector.newBuilder[(String, String, Long)]
    var total = 0L
    var problem: Option[String] = None
    val it = edges.iterator
    while problem.isEmpty && it.hasNext do
      val (a, b, w) = it.next()
      if a == null || b == null || a.isEmpty || b.isEmpty then
        problem = Some("an edge endpoint is empty")
      else if a == b then problem = Some(s"self-loop at $a")
      else if w < 1L then problem = Some(s"edge $a-$b has weight $w < 1")
      else
        val key = if cpLess(a, b) then (a, b) else (b, a)
        if !seen.add(key) then problem = Some(s"duplicate edge ${key._1}-${key._2}")
        // total < 2^53 holds here, so 2^53 - total does not overflow
        else if w >= Two53 - total then problem = Some("window weight total W >= 2^53")
        else
          total += w
          kept += ((key._1, key._2, w))
    val ns = nodes.toVector
    if problem.isEmpty && ns.exists(n => n == null || n.isEmpty) then
      problem = Some("a node ID is empty")
    problem match
      case Some(p) => Left(p)
      case None    =>
        val es = kept.result()
        val all = (ns ++ es.flatMap((a, b, _) => Vector(a, b))).distinct
          .sorted(using ScaleOracle.CodePointOrdering)
        val adj = mutable.Map[String, Vector[(String, Long)]]()
        es.foreach { (a, b, w) =>
          adj(a) = adj.getOrElse(a, Vector.empty) :+ (b -> w)
          adj(b) = adj.getOrElse(b, Vector.empty) :+ (a -> w)
        }
        Right(Graph(all, es, adj.toMap, total))

  /** Builds a graph from Double weights, rejecting non-finite and non-integral weights (A1). */
  def buildIntegral(
      nodes: Iterable[String],
      edges: Iterable[(String, String, Double)]
  ): Either[String, Graph] =
    edges.find((_, _, w) => w.isNaN || w.isInfinite) match
      case Some((a, b, w)) => Left(s"edge $a-$b has non-finite weight $w")
      case None            =>
        edges.find((_, _, w) => w != Math.rint(w)) match
          case Some((a, b, w)) => Left(s"edge $a-$b has non-integral weight $w")
          case None            =>
            edges.find((_, _, w) => w < 1.0 || w >= Two53.toDouble) match
              case Some((a, b, w)) if w < 1.0 => Left(s"edge $a-$b has weight $w < 1")
              case Some((a, b, w))            => Left(s"edge $a-$b has weight $w >= 2^53")
              case None => build(nodes, edges.map((a, b, w) => (a, b, w.toLong)))

  def checkSelfWeight(s: Double): Either[String, Double] =
    if s.isNaN || s.isInfinite then Left(s"selfWeight $s is not finite")
    else if s < 0.0 then Left(s"selfWeight $s < 0")
    else Right(s)

  private def requireS(s: Double): Unit =
    checkSelfWeight(s).left.foreach(m => throw IllegalArgumentException(m))

  // ---------------------------------------------------------------- scoring (one node)

  /** N(x) for every label x held by a neighbour of v (exact Long sums). */
  def neighbourSums(g: Graph, a: Assignment, v: String): Map[String, Long] =
    g.neighbours(v).foldLeft(Map.empty[String, Long]) { case (acc, (u, w)) =>
      val l = a(u)
      acc.updated(l, Math.addExact(acc.getOrElse(l, 0L), w))
    }

  /** (B, d) of the contract: B = code-point-smallest label of maximal N among the labels held by
    * v's neighbours other than o, d = N(B) - N(o); None when there is no such label.
    */
  def challenger(g: Graph, a: Assignment, v: String): Option[(String, Long)] =
    val o = a(v)
    val sums = neighbourSums(g, a, v)
    val others = sums.removed(o)
    if others.isEmpty then None
    else
      val top = others.values.max
      val b = others.iterator.filter(_._2 == top).map(_._1).min(using ScaleOracle.CodePointOrdering)
      Some(b -> (top - sums.getOrElse(o, 0L)))

  /** D(v), main path: floor formulation (B iff d > floor(s); tie iff s integer and d == s). */
  def desired(g: Graph, a: Assignment, v: String, s: Double): String =
    requireS(s)
    val o = a(v)
    challenger(g, a, v) match
      case None         => o
      case Some((b, d)) =>
        val fs = Math.floor(s) // exact; not a rounding of s, only the equivalent strictness bound
        if d.toDouble > fs then b
        else if fs == s && d.toDouble == s then cpMin(b, o)
        else o

  /** D(v) as the contract's implementation text: d.toDouble > s -> B, == s -> smaller of B and o,
    * else o (|d| < 2^53, so d.toDouble is exact; both comparisons are exact IEEE comparisons).
    */
  def desiredByDifference(g: Graph, a: Assignment, v: String, s: Double): String =
    requireS(s)
    val o = a(v)
    challenger(g, a, v) match
      case None         => o
      case Some((b, d)) =>
        if d.toDouble > s then b else if d.toDouble == s then cpMin(b, o) else o

  /** D(v) as the contract's mathematical text: every candidate score formed EXACTLY (BigDecimal;
    * `new java.math.BigDecimal(double)` is the exact binary64 value, unlike scala.BigDecimal(d)),
    * maximum, ties to the code-point-smallest candidate (o and the neighbours' labels).
    */
  def desiredExactScores(g: Graph, a: Assignment, v: String, s: Double): String =
    requireS(s)
    val o = a(v)
    val sums = neighbourSums(g, a, v)
    val sExact = new java.math.BigDecimal(s)
    val scored = (sums.keySet + o).toVector.map { x =>
      val n = java.math.BigDecimal.valueOf(sums.getOrElse(x, 0L))
      x -> (if x == o then n.add(sExact) else n)
    }
    val top = scored.map(_._2).reduce((p, q) => if p.compareTo(q) >= 0 then p else q)
    scored.filter(_._2.compareTo(top) == 0).map(_._1).min(using ScaleOracle.CodePointOrdering)

  // ---------------------------------------------------------------- one round

  def targets(g: Graph, a: Assignment, s: Double): Assignment =
    g.nodes.map(v => v -> desired(g, a, v, s)).toMap

  /** Want with targets: v -> D(v) for every v with D(v) != A(v). */
  def want(g: Graph, a: Assignment, s: Double): Map[String, String] =
    wanting(a, targets(g, a, s))

  private def wanting(a: Assignment, ts: Assignment): Map[String, String] =
    ts.filter((v, t) => t != a(v))

  /** Movers of a want map: no smaller wanting neighbour with a DIFFERENT target. */
  def moversOf(g: Graph, w: Map[String, String]): Set[String] =
    w.keySet.filter { v =>
      !g.neighbours(v).exists((u, _) => cpLess(u, v) && w.get(u).exists(_ != w(v)))
    }

  def movers(g: Graph, a: Assignment, s: Double): Set[String] = moversOf(g, want(g, a, s))

  /** One filtered synchronous round from an arbitrary target function (used by the Double control
    * in the golden suite; [[round]] passes the exact targets).
    */
  def roundFromTargets(g: Graph, a: Assignment, ts: Assignment): Assignment =
    val w = wanting(a, ts)
    a ++ moversOf(g, w).iterator.map(v => v -> w(v))

  def round(g: Graph, a: Assignment, s: Double): Assignment =
    roundFromTargets(g, a, targets(g, a, s))

  /** One synchronous step of the label-propagation-v1 update rule in EXACT arithmetic. */
  def v1ExactStep(g: Graph, a: Assignment, s: Double): Assignment =
    g.nodes.map(v => v -> desiredExactScores(g, a, v, s)).toMap

  // ---------------------------------------------------------------- potentials

  /** Phi = sum of w over edges whose endpoints carry equal labels. */
  def phi(g: Graph, a: Assignment): Long =
    g.edges.iterator.filter((x, y, _) => a(x) == a(y)).map(_._3).sum

  /** R = sum over nodes of the code-point rank (among the node IDs) of the node's label. */
  def rankSum(g: Graph, a: Assignment): Long = g.nodes.iterator.map(v => g.rank(a(v)).toLong).sum

  /** Psi = (Phi, -R), compared lexicographically. */
  def psi(g: Graph, a: Assignment): (Long, Long) = (phi(g, a), -rankSum(g, a))

  def psiLess(p: (Long, Long), q: (Long, Long)): Boolean =
    p._1 < q._1 || (p._1 == q._1 && p._2 < q._2)

  /** One single-node step of a sequential application. */
  final case class Step(
      node: String,
      from: String,
      to: String,
      gain: Long,
      desiredAtStep: String,
      phiBefore: Long,
      phiAfter: Long
  )

  /** Applies the movers' targets one node at a time in `order`, recording each step: its gain N(to) -
    * N(from) and D(v) under the partially updated assignment.
    */
  def applySequential(
      g: Graph,
      a: Assignment,
      s: Double,
      moves: Map[String, String],
      order: Seq[String]
  ): (Assignment, Vector[Step]) =
    require(
      order.distinct.size == order.size && order.toSet == moves.keySet,
      "order must be a permutation of the moving nodes"
    )
    var cur = a
    val steps = Vector.newBuilder[Step]
    order.foreach { v =>
      val from = cur(v)
      val to = moves(v)
      val sums = neighbourSums(g, cur, v)
      val gain = sums.getOrElse(to, 0L) - sums.getOrElse(from, 0L)
      val d = desired(g, cur, v, s)
      val before = phi(g, cur)
      cur = cur.updated(v, to)
      steps += Step(v, from, to, gain, d, before, phi(g, cur))
    }
    (cur, steps.result())

  // ---------------------------------------------------------------- decide and run

  /** decide (v1 rule, precedence CONVERGED first) with v2 rule 2': Right(Some(status)) stops,
    * Right(None) continues, Left is the v2 invariant failure.
    */
  def decide(mismatch: Vector[Long], i: Int, cap: Int): Either[String, Option[String]] =
    require(mismatch.nonEmpty, "mismatch_1 is always present")
    if mismatch.head == 0L then Right(Some("CONVERGED"))
    else if mismatch.drop(1).contains(0L) then Left(CycleInvariant)
    else if i == cap then Right(Some("CAP_REACHED"))
    else Right(None)

  final case class Result(
      status: String,
      iterations: Int,
      labels: Assignment,
      mismatches: Vector[Vector[Long]],
      assignments: Vector[Assignment] // A_0 .. A_iterations
  ):
    def communities: Set[Set[String]] = labels.groupBy(_._2).values.map(_.keySet).toSet

    /** The nodes that changed label in round i (1-based). */
    def moved(i: Int): Set[String] =
      val (p, n) = (assignments(i - 1), assignments(i))
      n.keySet.filter(v => n(v) != p(v))

  /** Iterates `step` from A_0 = own IDs under [[decide]] with history L = `lookback`. */
  def runWith(g: Graph, cap: Int, lookback: Int)(
      step: Assignment => Assignment
  ): Either[String, Result] =
    if cap < 1 then Left(s"iterationCap $cap < 1")
    else if lookback < 1 then Left(s"cycleLookback $lookback < 1")
    else
      var history = Vector(g.identity) // newest first: A_{i-1}, A_{i-2}, ...
      val all = Vector.newBuilder[Assignment]
      all += g.identity
      val trace = Vector.newBuilder[Vector[Long]]
      var i = 0
      var out: Option[Either[String, Result]] = None
      while out.isEmpty do
        i += 1
        val next = step(history.head)
        all += next
        val depth = math.min(lookback, i)
        val mismatch = (1 to depth).toVector.map { k =>
          val older = history(k - 1)
          g.nodes.count(v => next(v) != older(v)).toLong
        }
        trace += mismatch
        decide(mismatch, i, cap) match
          case Left(m)         => out = Some(Left(m))
          case Right(Some(st)) =>
            out = Some(Right(Result(st, i, next, trace.result(), all.result())))
          case Right(None) => history = (next +: history).take(lookback)
      out.get

  /** label-propagation-v2 on a validated graph. */
  def run(g: Graph, s: Double, cap: Int, lookback: Int): Either[String, Result] =
    checkSelfWeight(s).flatMap(sw => runWith(g, cap, lookback)(a => round(g, a, sw)))

  def runEdges(
      nodes: Iterable[String],
      edges: Iterable[(String, String, Long)],
      s: Double,
      cap: Int,
      lookback: Int
  ): Either[String, Result] =
    build(nodes, edges).flatMap(g => run(g, s, cap, lookback))

  /** The sufficient round bound for s > 0: floor(W / ceil(s)) + 1. */
  def roundBound(g: Graph, s: Double): Long =
    require(s > 0.0, "the bound needs s > 0")
    g.totalWeight / Math.ceil(s).toLong + 1L
