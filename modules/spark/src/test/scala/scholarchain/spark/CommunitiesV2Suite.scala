package scholarchain.spark

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*
import scala.util.Random

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.types.{DoubleType, LongType, StringType, StructField, StructType}

import scholarchain.core.enums.{CommunityStatus, GraphCompleteness, IntegrityViolationCode}
import scholarchain.core.id.{CommunityId, ResearcherId}
import scholarchain.core.model.{LabelPropagation, LabelPropagationAlgorithm}
import scholarchain.core.model.LabelPropagationParameters
import scholarchain.spark.Ids.r
import scholarchain.spark.jobs.{Bridges, Communities, Graph}
import scholarchain.spark.output.{Export, Tables, Validation}
import scholarchain.spark.schema.SparkSchemas

/** label-propagation-v2 (core SPEC-P6-LPA-V2) in Spark: `Communities.propagateV2` equals the core
  * oracle `LabelPropagation.run` with algorithm Some(V2), and single rounds (`desireV2` +
  * `movesV2`) equal core `LabelPropagation.stepV2`.
  *
  * Every golden below is derived by hand from the rule (SPEC section 1 and the arithmetic contract
  * of section 2), round by round, in the comments; the oracle comparison is an additional check,
  * never the source of an expected value. Several graphs share one Spark call as separate windows
  * (windows are independent and stop independently), which keeps the number of Spark jobs small.
  */
class CommunitiesV2Suite extends SparkSuite:
  private def spark = TestSpark.spark
  private val W = Params.Y2020.windowKey.value
  private val complete = Map(W -> GraphCompleteness.COMPLETE)
  private val V2 = LabelPropagationAlgorithm.V2
  private val C = CommunityStatus.CONVERGED
  private val Cap = CommunityStatus.CAP_REACHED
  private val Two51: Long = 1L << 51

  private def p2(s: Double, cap: Int = 20, lookback: Int = 4) =
    LabelPropagationParameters(s, cap, lookback, Some(V2))

  private def rows(df: DataFrame): Vector[Row] = df.collect().toVector

  /** One window graph. */
  final case class Case(window: String, nodes: Seq[String], edges: Seq[(String, String, Long)])

  type Outcome = (Map[String, String], CommunityStatus, Int)

  private def oracle(c: Case, p: LabelPropagationParameters): Outcome =
    val res = LabelPropagation.run(c.nodes, c.edges.map((a, b, w) => (a, b, w.toDouble)), p)
    (res.labels, res.status, res.iterations)

  private val NodeSchema = GraphFrames.NodeSchema
  private val EdgeSchema = GraphFrames.EdgeSchema

  /** Edge rows; normally stored with researcherA < researcherB, reversed when `reverse`. */
  private def edgeRows(cases: Seq[Case], reverse: Boolean): Seq[Row] =
    cases.flatMap(c =>
      c.edges.zipWithIndex.map { case ((x, y, w), i) =>
        val ordered = x < y
        val (a, b) = if ordered != reverse then (x, y) else (y, x)
        Row(c.window, a, b, s"edge:${c.window}:$i", w)
      }
    )

  /** Spark `propagateV2` over all cases at once (one window per case). `permute`: rows shuffled
    * with that seed, edges stored in the reverse orientation and both frames repartitioned into 3.
    */
  private def sparkBatch(
      cases: Seq[Case],
      p: LabelPropagationParameters,
      interval: Int,
      permute: Option[Long]
  ): Map[String, Outcome] =
    val nodeRows0 = cases.flatMap(c => c.nodes.map(n => Row(c.window, n)))
    val edgeRows0 = edgeRows(cases, reverse = permute.nonEmpty)
    val (nodeRows, edgeRowsP) = permute.fold((nodeRows0, edgeRows0)) { seed =>
      val rnd = Random(seed)
      (rnd.shuffle(nodeRows0), rnd.shuffle(edgeRows0))
    }
    def frame(rs: Seq[Row], schema: StructType) =
      val df = SparkSchemas.rowsToFrame(spark, rs, schema)
      if permute.nonEmpty then df.repartition(3) else df
    val (labels, outcome) = Communities.propagateV2(
      frame(nodeRows, NodeSchema),
      Graph.adjacency(frame(edgeRowsP, EdgeSchema)),
      p,
      interval
    )
    val got = rows(labels)
      .groupMap(_.getAs[String]("windowKey"))(x =>
        x.getAs[String]("researcherId") -> x.getAs[String]("label")
      )
      .view
      .mapValues(_.toMap)
      .toMap
    cases.map { c =>
      val o = outcome(c.window)
      c.window -> (got.getOrElse(c.window, Map.empty), o.status, o.iterations)
    }.toMap

  /** Spark equals the oracle on every case; returns the Spark outcomes. */
  private def both(
      cases: Seq[Case],
      p: LabelPropagationParameters,
      interval: Int = 2,
      permute: Option[Long] = None
  ): Map[String, Outcome] =
    val s = sparkBatch(cases, p, interval, permute)
    cases.foreach(c => assertEquals(s(c.window), oracle(c, p), c.window))
    assertEquals(s.keySet, cases.map(_.window).toSet)
    s

  private def all(nodes: Seq[String], label: String) = nodes.map(_ -> label).toMap
  private def own(nodes: Seq[String]) = nodes.map(n => n -> n).toMap
  private def clique(xs: Seq[String], w: Long = 1L) =
    for i <- xs.indices; j <- (i + 1) until xs.size yield (xs(i), xs(j), w)
  private def path(xs: Seq[String], w: Long = 1L) = xs.zip(xs.tail).map((a, b) => (a, b, w))

  private val abc = Seq("a", "b", "c")
  private val p5 = Seq("n1", "n2", "n3", "n4", "n5")
  private val k4k4 = Seq("a1", "a2", "a3", "a4", "b1", "b2", "b3", "b4")

  // ---- hand-derived goldens, selfWeight 1 (cap 20, lookback 4) ----
  // k2w2: a: B=b, d=2 > 1, wants b; b wants a, blocked by a (target b != a); a moves.
  //   A1 = {b, b}; round 2 no node wants: CONVERGED@2.
  // k2w1: a: d=1 == 1, least(b, a) = a, no move; b: least(a, b) = a, wants a, a does not want:
  //   b moves. A1 = {a, a}; CONVERGED@2.
  // path a-b-c (2, 2): a wants b; b: N(a) = N(c) = 2, B = a, wants a; c wants b. a moves; b
  //   blocked by a (b != a); c blocked by b (a != b). A1 = {b, b, c}. Round 2: c wants b and moves
  //   (b does not want: B = c, d = 0). A2 = all b; CONVERGED@3.
  // K5 a..e: a: B = b, d = 1 == 1, least = a; b..e: B = a, least = a, all want a, same target, so
  //   no one is blocked. A1 = all a; CONVERGED@2. K3: likewise.
  // star a (leaves b, c, d): leaves want a (least(a, x) = a), a keeps a. CONVERGED@2, all a.
  // star z (leaves a, b, c): z: B = a, d = 1 == 1, least(a, z) = a, wants a and moves (no
  //   smaller neighbour wants); a keeps a (least(z, a)); b, c keep. A1 = {z: a}. Round 2: b and c
  //   see z labelled a: least(a, b) = a, want a, z (larger) is not a smaller blocker: both move.
  //   A2 = all a; CONVERGED@3.
  // heavy star z (a: 5, b: 1, c: 1): z: B = a, d = 5 > 1, wants a; a: d = 5 > 1, wants z; b, c:
  //   least(z, x) = x, keep. z blocked by a (z != a); a moves. A1 = {a: z}. Round 2: z: B = b,
  //   d = 1 - 5 < 1, keeps; b: d = 1 == 1, least(z, b) = b. CONVERGED@2.
  // disjoint (a-b 2; c-d 2, d-e 2): as k2w2 and the path: CONVERGED@3 (the window stops when its
  //   last component is stable), {a: b, b: b, c: d, d: d, e: d}.
  // isolated x, y, z: no candidate other than own: CONVERGED@1, own labels.
  // ID-ordered path n1..n5 (unit): round 1: n1 keeps (least(n2, n1)); n2..n5 want their smaller
  //   neighbour's label; only n2 moves (n3..n5 blocked by a smaller neighbour with another
  //   target). A1 = {n1, n1, n3, n4, n5}; A2 = {n1, n1, n1, n4, n5}; A3 = {n1, n1, n1, n1, n5};
  //   A4 = all n1; round 5 no want: CONVERGED@5.
  // k4k4 (a1..a4, b1..b4, bridge a1-b1, unit): round 1: a2..a4 want a1 and move; b1: B = a1,
  //   d = 1 == 1, least(a1, b1) = a1, wants a1 and moves (a1 does not want); b2..b4 want b1,
  //   blocked by b1 (a1 != b1). Round 2: b2..b4 see b1 labelled a1: B = a1, least = a1, all move
  //   (b2 wanting with the same target does not block b3, b4). A2 = all a1; CONVERGED@3.
  private val goldenS1: Vector[(Case, Outcome)] = Vector(
    Case("k2w2", Seq("a", "b"), Seq(("a", "b", 2L))) -> (all(Seq("a", "b"), "b"), C, 2),
    Case("k2w1", Seq("a", "b"), Seq(("a", "b", 1L))) -> (all(Seq("a", "b"), "a"), C, 2),
    Case("pathABC", abc, path(abc, 2L)) -> (all(abc, "b"), C, 3),
    Case("k5", Seq("a", "b", "c", "d", "e"), clique(Seq("a", "b", "c", "d", "e"))) ->
      (all(Seq("a", "b", "c", "d", "e"), "a"), C, 2),
    Case("k3", abc, clique(abc)) -> (all(abc, "a"), C, 2),
    Case("starA", Seq("a", "b", "c", "d"), Seq(("a", "b", 1L), ("a", "c", 1L), ("a", "d", 1L))) ->
      (all(Seq("a", "b", "c", "d"), "a"), C, 2),
    Case("starZ", Seq("z", "a", "b", "c"), Seq(("z", "a", 1L), ("z", "b", 1L), ("z", "c", 1L))) ->
      (all(Seq("z", "a", "b", "c"), "a"), C, 3),
    Case(
      "heavyStar",
      Seq("z", "a", "b", "c"),
      Seq(("z", "a", 5L), ("z", "b", 1L), ("z", "c", 1L))
    ) -> (Map("a" -> "z", "z" -> "z", "b" -> "b", "c" -> "c"), C, 2),
    Case(
      "disjoint",
      Seq("a", "b", "c", "d", "e"),
      Seq(("a", "b", 2L), ("c", "d", 2L), ("d", "e", 2L))
    ) -> (Map("a" -> "b", "b" -> "b", "c" -> "d", "d" -> "d", "e" -> "d"), C, 3),
    Case("isolated", Seq("x", "y", "z"), Seq()) -> (own(Seq("x", "y", "z")), C, 1),
    Case("p5", p5, path(p5)) -> (all(p5, "n1"), C, 5),
    Case("k4k4", k4k4, clique(k4k4.take(4)) ++ clique(k4k4.drop(4)) :+ ("a1", "b1", 1L)) ->
      (all(k4k4, "a1"), C, 3)
  )

  test("v2 goldens with self weight 1 (hand-derived; Spark == core oracle; windows independent)") {
    val got = both(goldenS1.map(_._1), p2(1.0))
    goldenS1.foreach((c, expected) => assertEquals(got(c.window), expected, c.window))
  }

  test("v2 ID-ordered 5-node path: cap 5 CONVERGED@5, cap 4 CAP_REACHED@4; K2 stops at 2") {
    val k2 = Case("k2w2", Seq("a", "b"), Seq(("a", "b", 2L)))
    val path5 = Case("p5", p5, path(p5))
    val five = both(Seq(path5, k2), p2(1.0, cap = 5))
    assertEquals(five("p5"), (all(p5, "n1"), C, 5))
    // A4 = all n1 (see the derivation above), but round 4 still moved n5: CAP_REACHED at cap 4
    val four = both(Seq(path5, k2), p2(1.0, cap = 4))
    assertEquals(four("p5"), (all(p5, "n1"), Cap, 4))
    // cap 3: A3 = {n1, n1, n1, n1, n5}
    val three = both(Seq(path5, k2), p2(1.0, cap = 3, lookback = 2))
    assertEquals(three("p5"), (all(p5.take(4), "n1") + ("n5" -> "n5"), Cap, 3))
    Seq(five, four, three).foreach(m => assertEquals(m("k2w2"), (all(Seq("a", "b"), "b"), C, 2)))
  }

  test("v2 self weight 0 (F1: isolated nodes keep their own label; K2; multi-maximal star)") {
    // k2w1s0: a: d = 1 > 0, wants b; b wants a, blocked by a; A1 = {b, b}; CONVERGED@2.
    // isolated: no candidate other than own, for s = 0 too: CONVERGED@1, own labels.
    // star m (leaves b, c, d; unit): m: N(b) = N(c) = N(d) = 1, B = b (smallest of three
    //   maximal labels), d = 1 > 0, wants b; every leaf wants m. m is blocked by b (m != b);
    //   the leaves have no smaller neighbour and move. A1 = all m; CONVERGED@2.
    val cases = Vector(
      Case("k2w1s0", Seq("a", "b"), Seq(("a", "b", 1L))) -> (all(Seq("a", "b"), "b"), C, 2),
      Case("isolatedS0", Seq("x", "y", "z"), Seq()) -> (own(Seq("x", "y", "z")), C, 1),
      Case("starM", Seq("m", "b", "c", "d"), Seq(("m", "b", 1L), ("m", "c", 1L), ("m", "d", 1L))) ->
        (all(Seq("m", "b", "c", "d"), "m"), C, 2)
    )
    val got = both(cases.map(_._1), p2(0.0))
    cases.foreach((c, expected) => assertEquals(got(c.window), expected, c.window))
    // the same isolated nodes under label-propagation-v1 (Spark job and oracle): CONVERGED@1
    val iso = cases(1)._1
    val (v1Labels, v1Outcome) = Communities.propagate(
      GraphFrames.nodes(W, iso.nodes),
      Graph.adjacency(GraphFrames.edges(W, Seq())),
      LabelPropagationParameters(0.0, 20, 4),
      2
    )
    assertEquals(
      rows(v1Labels).map(x => x.getAs[String]("researcherId") -> x.getAs[String]("label")).toMap,
      own(iso.nodes)
    )
    assertEquals(v1Outcome(W), Communities.WindowOutcome(C, 1))
  }

  test("v2 non-integer self weights are compared exactly, never rounded") {
    // s = 0.5: K2 w=1: d = 1 > 0.5: as k2w2 above, A1 = {b, b}; CONVERGED@2.
    val k2w1 = Case("k2w1", Seq("a", "b"), Seq(("a", "b", 1L)))
    val k2w2 = Case("k2w2", Seq("a", "b"), Seq(("a", "b", 2L)))
    assertEquals(both(Seq(k2w1), p2(0.5))("k2w1"), (all(Seq("a", "b"), "b"), C, 2))
    // s = 1.5: K2 w=1: d = 1 < 1.5, nobody wants: CONVERGED@1; K2 w=2: d = 2 > 1.5: {b, b}@2
    val s15 = both(Seq(k2w1, k2w2), p2(1.5))
    assertEquals(s15("k2w1"), (own(Seq("a", "b")), C, 1))
    assertEquals(s15("k2w2"), (all(Seq("a", "b"), "b"), C, 2))
    // s = 2.5: K2 w=2: d = 2 < 2.5: CONVERGED@1 (s = 2.5 is not rounded down to 2, which would
    // tie and move b to a)
    assertEquals(both(Seq(k2w2), p2(2.5))("k2w2"), (own(Seq("a", "b")), C, 1))
  }

  test("v2 reachable Double trap: path r2-r1-r4-r3, weights 2^51, s = 0.1: CONVERGED@2") {
    // Round 1: r1: B = r2 (N(r2) = N(r4) = 2^51), d = 2^51 > 0.1, wants r2, no smaller neighbour:
    //   moves; r2 wants r1, blocked by r1 (r2 != r1); r3: B = r4, moves (r4 is larger); r4 wants
    //   r1, blocked by r1 (r2 != r1). A1 = {r1: r2, r2: r2, r3: r4, r4: r4}.
    // Round 2: r1: own r2 N = 2^51, B = r4 N = 2^51, d = 0 < 0.1: keeps; r4: own r4 N = 2^51 (r3),
    //   B = r2, d = 0 < 0.1: keeps; r2, r3 see only their own label. CONVERGED@2, two
    //   communities. W = 3 * 2^51 < 2^53.
    val nodes = Seq("r1", "r2", "r3", "r4")
    val c = Case("trap", nodes, Seq(("r2", "r1", Two51), ("r1", "r4", Two51), ("r4", "r3", Two51)))
    val got = both(Seq(c), p2(0.1))
    assertEquals(got("trap"), (Map("r1" -> "r2", "r2" -> "r2", "r3" -> "r4", "r4" -> "r4"), C, 2))
  }

  // ---- single rounds against core stepV2 ----

  private val LabelSchema =
    StructType(Seq("windowKey", "researcherId", "label").map(StructField(_, StringType)))

  /** One Spark round over several windows: (window, assignment, edges) -> (desire, next). */
  private def sparkRound(
      cases: Seq[(String, Map[String, String], Seq[(String, String, Long)])],
      s: Double
  ): Map[String, (Map[String, String], Map[String, String])] =
    val labels = SparkSchemas.rowsToFrame(
      spark,
      cases.flatMap((w, a, _) => a.toSeq.map((n, l) => Row(w, n, l))),
      LabelSchema
    )
    val adj = Graph.adjacency(
      SparkSchemas.rowsToFrame(
        spark,
        cases.flatMap((w, _, es) => edgeRows(Seq(Case(w, Seq(), es)), reverse = false)),
        EdgeSchema
      )
    )
    val desire = Communities.desireV2(labels, adj, s)
    val next = Communities.movesV2(desire, adj)
    def byWindow(df: DataFrame, value: String) = rows(df)
      .groupMap(_.getAs[String]("windowKey"))(x =>
        x.getAs[String]("researcherId") -> x.getAs[String](value)
      )
      .view
      .mapValues(_.toMap)
      .toMap
    val (d, n) = (byWindow(desire, "target"), byWindow(next, "label"))
    cases.map((w, _, _) => w -> (d(w), n(w))).toMap

  private def adjacencyMap(es: Seq[(String, String, Long)]): Map[String, Vector[(String, Long)]] =
    es.flatMap((a, b, w) => Seq(a -> (b, w), b -> (a, w)))
      .groupMap(_._1)(_._2)
      .view
      .mapValues(_.toVector)
      .toMap

  test("v2 single round: the 2^51 / s = 0.1 Double trap keeps d exactly; v1 Double moves it") {
    // a < b < c < d; edges a-b, a-d, c-d of weight 2^51; assignment a, a, c, c; s = 0.1.
    // d: N(c) = 2^51 (own), B = a with N(a) = 2^51, d = 0 < 0.1: keeps c. a: own a N = 2^51,
    // B = c N = 2^51, d = 0: keeps. b and c see only their own label. Nobody wants.
    val es = Seq(("a", "b", Two51), ("a", "d", Two51), ("c", "d", Two51))
    val a0 = Map("a" -> "a", "b" -> "a", "c" -> "c", "d" -> "c")
    val got = sparkRound(Seq(("trap", a0, es)), 0.1)("trap")
    assertEquals(got, (a0, a0))
    assertEquals(LabelPropagation.stepV2(a0, adjacencyMap(es), 0.1), a0)
    // label-propagation-v1 floating point: 2^51 + 0.1 rounds to 2^51, the tie goes to a
    val v1 = LabelPropagation.step(
      a0,
      adjacencyMap(es).view.mapValues(_.map((u, w) => (u, w.toDouble))).toMap,
      0.1
    )
    assertEquals(v1("d"), "a")
  }

  test("v2 single round: multi-maximal labels and the tie with the own label (T1)") {
    // m (label m) with u1 (label y, w 2), u2 (label x, w 2), u3 (label m, w 1).
    // m: N(y) = N(x) = 2 (both maximal), B = x (smaller), N(m) = 1, d = 1.
    //   s = 1: d == s: least(x, m) = m, m keeps. u1, u2: B = m, d = 2 > 1, want m; their only
    //   neighbour m (smaller) does not want: both move. u3 sees its own label: keeps.
    //   next = {m: m, u1: m, u2: m, u3: m}.
    //   s = 0.5: m wants x (1 > 0.5) and moves (no smaller neighbour); u1 and u2 want m and are
    //   blocked by m (x != m). next = {m: x, u1: y, u2: x, u3: m}.
    val es = Seq(("m", "u1", 2L), ("m", "u2", 2L), ("m", "u3", 1L))
    val a0 = Map("m" -> "m", "u1" -> "y", "u2" -> "x", "u3" -> "m")
    val one = sparkRound(Seq(("ties", a0, es)), 1.0)("ties")
    assertEquals(one._1("m"), "m")
    assertEquals(one._2, Map("m" -> "m", "u1" -> "m", "u2" -> "m", "u3" -> "m"))
    val half = sparkRound(Seq(("ties", a0, es)), 0.5)("ties")
    assertEquals(half._1("m"), "x")
    assertEquals(half._2, Map("m" -> "x", "u1" -> "y", "u2" -> "x", "u3" -> "m"))
    Seq(1.0 -> one, 0.5 -> half).foreach((s, got) =>
      assertEquals(got._2, LabelPropagation.stepV2(a0, adjacencyMap(es), s), s)
    )
  }

  /** A seeded random graph with integer weights 1..3 and shuffled IDs. */
  private def randomCase(window: String, seed: Long): Case =
    val rnd = Random(seed)
    val n = 2 + rnd.nextInt(10)
    val ids = rnd.shuffle((0 until n).map(i => f"v$i%02d")).toVector
    val edges = for
      i <- 0 until n
      j <- (i + 1) until n
      if rnd.nextDouble() < 0.35
    yield (ids(i), ids(j), 1L + rnd.nextInt(3))
    Case(window, ids, edges)

  test("v2 single rounds on seeded random graphs and assignments equal core stepV2") {
    val selfWeights = Vector(0.0, 0.5, 1.0, 1.5, 2.0)
    selfWeights.zipWithIndex.foreach { (s, k) =>
      val cases = (0 until 6).map { i =>
        val c = randomCase(f"w$i%02d", 1000L * k + i)
        val rnd = Random(77L * k + i)
        // labels drawn from the node IDs (several nodes share a label)
        val a = c.nodes.map(n => n -> c.nodes(rnd.nextInt(c.nodes.size))).toMap
        (c.window, a, c.edges)
      }
      val got = sparkRound(cases, s)
      cases.foreach((w, a, es) =>
        assertEquals(got(w)._2, LabelPropagation.stepV2(a, adjacencyMap(es), s), s"$w s=$s")
      )
    }
  }

  private val randomCases = (0 until 12).map(i => randomCase(f"rnd$i%02d", 4242L + i))

  test("v2 on seeded random graphs equals the core oracle for several self weights") {
    Seq(0.0, 0.5, 1.0, 2.0).foreach(s => both(randomCases, p2(s, cap = 30, lookback = 3)))
  }

  test("v2 checkpoint intervals 1, 2 and 4 give identical results") {
    val cases = randomCases.take(6) :+ Case("p5", p5, path(p5))
    val p = p2(1.0)
    val results = Seq(1, 2, 4).map(i => both(cases, p, interval = i))
    assertEquals(results.distinct.size, 1)
  }

  test("v2 with adaptive execution ON and OFF equals the oracle") {
    val key = "spark.sql.adaptive.enabled"
    val previous = spark.conf.getOption(key)
    val cases = goldenS1.map(_._1).take(6) ++ randomCases.take(4)
    try
      val on = { spark.conf.set(key, "true"); both(cases, p2(1.0)) }
      val off = { spark.conf.set(key, "false"); both(cases, p2(1.0)) }
      assertEquals(off, on)
    finally previous.fold(spark.conf.unset(key))(v => spark.conf.set(key, v))
  }

  test("v2 is independent of row order, edge orientation and partitioning") {
    val cases = goldenS1.map(_._1) ++ randomCases.take(4)
    val plain = both(cases, p2(1.0))
    Seq(1L, 2L).foreach(seed => assertEquals(both(cases, p2(1.0), permute = Some(seed)), plain))
  }

  // ---- pre-pass ----

  private val AdjSchema = StructType(
    Seq(
      StructField("windowKey", StringType),
      StructField("src", StringType),
      StructField("dst", StringType),
      StructField("weight", LongType)
    )
  )

  private def adjFrame(rs: Seq[Row], schema: StructType = AdjSchema) =
    SparkSchemas.rowsToFrame(spark, rs, schema)

  private def prePassFailure(nodes: Seq[String], adj: DataFrame): String =
    intercept[IllegalStateException](
      Communities.propagateV2(GraphFrames.nodes(W, nodes), adj, p2(1.0), 2)
    ).getMessage

  test("v2 pre-pass fails the run on weight < 1, self-loop, duplicate edge and W >= 2^53") {
    val ab = Seq("a", "b")
    // weight 0 and a null weight
    val zero = prePassFailure(ab, adjFrame(Seq(Row(W, "a", "b", 0L), Row(W, "b", "a", 0L))))
    assert(zero.contains("weight < 1") && zero.contains(W), zero)
    val nul = prePassFailure(ab, adjFrame(Seq(Row(W, "a", "b", null), Row(W, "b", "a", null))))
    assert(nul.contains("weight < 1"), nul)
    // a self-loop a-a (both adjacency directions are (a, a))
    val loop = prePassFailure(ab, adjFrame(Seq(Row(W, "a", "a", 1L), Row(W, "a", "a", 1L))))
    assert(loop.contains("self-loop"), loop)
    // the same edge twice
    val dup = prePassFailure(
      ab,
      Graph.adjacency(GraphFrames.edges(W, Seq(("a", "b", 1L), ("a", "b", 1L))))
    )
    assert(dup.contains("duplicate"), dup)
    // the same pair in both orientations
    val reversed = prePassFailure(
      ab,
      Graph.adjacency(
        SparkSchemas.rowsToFrame(
          spark,
          Seq(Row(W, "a", "b", "e1", 1L), Row(W, "b", "a", "e2", 1L)),
          EdgeSchema
        )
      )
    )
    assert(reversed.contains("duplicate"), reversed)
    // W = 2^52 + 2^52 = 2^53
    val big = prePassFailure(
      abc,
      Graph.adjacency(GraphFrames.edges(W, Seq(("a", "b", 1L << 52), ("b", "c", 1L << 52))))
    )
    assert(big.contains("total edge weight 9007199254740992 >= 2^53"), big)
    // a non-integral weight column
    val dbl = prePassFailure(
      ab,
      adjFrame(
        Seq(Row(W, "a", "b", 1.0), Row(W, "b", "a", 1.0)),
        StructType(AdjSchema.fields.init :+ StructField("weight", DoubleType))
      )
    )
    assert(dbl.contains("must be integers"), dbl)
    // a defect in another window fails the whole run, naming that window
    val other = intercept[IllegalStateException](
      Communities.propagateV2(
        GraphFrames.nodes(W, ab),
        Graph
          .adjacency(GraphFrames.edges(W, Seq(("a", "b", 1L))))
          .unionByName(adjFrame(Seq(Row("other", "x", "x", 1L), Row("other", "x", "x", 1L)))),
        p2(1.0),
        2
      )
    ).getMessage
    assert(other.contains("window other") && !other.contains(s"window $W"), other)
  }

  test("v2 pre-pass boundary: W = 2^53 - 1 runs and equals the oracle; v1 has no pre-pass") {
    // a-b 2^52, b-c 2^52 - 1: a: d = 2^52 > 1, wants b; b: B = a (largest N), wants a, blocked
    // by a; c: wants b, blocked by b (a != b). A1 = {b, b, c}; round 2: c: B = b (2^52 - 1),
    // N(c) = 0, moves; A2 = all b; CONVERGED@3.
    val c = Case("edge", abc, Seq(("a", "b", 1L << 52), ("b", "c", (1L << 52) - 1)))
    assertEquals(both(Seq(c), p2(1.0))("edge"), (all(abc, "b"), C, 3))
    // label-propagation-v1 keeps accepting duplicate edges (no new precondition)
    val es = Seq(("a", "b", 1L), ("a", "b", 1L))
    val p1 = LabelPropagationParameters(1.0, 10, 2)
    val (labels, outcome) = Communities.propagate(
      GraphFrames.nodes(W, Seq("a", "b")),
      Graph.adjacency(GraphFrames.edges(W, es)),
      p1,
      2
    )
    val res = LabelPropagation.run(Seq("a", "b"), es.map((a, b, w) => (a, b, w.toDouble)), p1)
    assertEquals(
      rows(labels).map(x => x.getAs[String]("researcherId") -> x.getAs[String]("label")).toMap,
      res.labels
    )
    assertEquals(outcome(W), Communities.WindowOutcome(res.status, res.iterations))
  }

  test("propagateV2 refuses label-propagation-v1 parameters") {
    intercept[IllegalArgumentException](
      Communities.propagateV2(
        GraphFrames.nodes(W, Seq("a")),
        Graph.adjacency(GraphFrames.edges(W, Seq())),
        LabelPropagationParameters(1.0, 10, 2),
        2
      )
    )
  }

  // ---- community tables: provenance and references ----

  private val ka = (1 to 4).map(r)
  private val kb = (5 to 8).map(r)

  /** Every membership / bridge communityId and every cross-edge communityA / communityB exists in
    * community for the same window; every community.algorithmVersion is `version`.
    */
  private def assertReferences(comm: Communities.Result, bridges: DataFrame, version: String) =
    val community = rows(comm.tables(Tables.CommunityT.name))
    val ids = community.map(x => (x.getAs[String]("windowKey"), x.getAs[String]("communityId")))
    val known = ids.toSet
    assertEquals(ids.size, known.size, "communityId unique per window")
    assertEquals(community.map(_.getAs[String]("algorithmVersion")).toSet, Set(version))
    def refs(df: DataFrame, cols: String*) =
      rows(df).flatMap(x => cols.map(c => (x.getAs[String]("windowKey"), x.getAs[String](c))))
    val dependent = refs(comm.tables(Tables.CommunityMembershipT.name), "communityId") ++
      refs(comm.tables(Tables.CrossCommunityEdgeT.name), "communityA", "communityB") ++
      refs(bridges, "communityId")
    assert(dependent.nonEmpty)
    assertEquals(dependent.filterNot(known), Vector.empty)
    // every community has at least one member
    assertEquals(
      refs(comm.tables(Tables.CommunityMembershipT.name), "communityId").toSet,
      known
    )

  private def cid(version: String, p: LabelPropagationParameters, m: Int) = CommunityId
    .of(Collaboration2.key(W), version, p.digest, ResearcherId.parse(r(m)).toOption.get)
    .value

  test("v2 community tables: effective version stamped, IDs differ from v1, references hold") {
    // two K4 (r1..r4, r5..r8) joined by r1-r5, s = 1: as k4k4 above, one community, CONVERGED@3
    val nodes = GraphFrames.nodes(W, ka ++ kb)
    val edges = GraphFrames.edges(W, clique(ka) ++ clique(kb) :+ (r(1), r(5), 1L))
    val adj = Graph.adjacency(edges)
    val p = p2(1.0, cap = 10, lookback = 2)
    val ctx = Params.ctx(Params.params(windows = Vector(Params.Y2020), community = p))
    val comm = Communities.run(ctx, nodes, edges, adj, complete)
    assertEquals(comm.outcome(W), Communities.WindowOutcome(C, 3))
    assertEquals(comm.violations, Vector.empty)
    val community = rows(comm.tables(Tables.CommunityT.name)).map(x =>
      x.getAs[String]("communityId") -> (
        x.getAs[String]("algorithmVersion"),
        x.getAs[String]("parametersDigest"),
        x.getAs[Long]("size"),
        x.getAs[Long]("internalEdgeCount"),
        x.getAs[String]("status"),
        x.getAs[Int]("iterations")
      )
    )
    val v2 = "label-propagation-v2"
    assertEquals(community, Vector(cid(v2, p, 1) -> (v2, p.digest, 8L, 13L, "CONVERGED", 3)))
    assertEquals(rows(comm.tables(Tables.CrossCommunityEdgeT.name)), Vector.empty)
    val bridges = Bridges.run(ctx, Bridges.assignmentOf(comm), adj, complete)
    assertReferences(comm, bridges, "label-propagation-v2")
    comm.tables.foreach((n, df) =>
      assertEquals(Validation.check(df, Tables.byName(n)).rejected, 0L, n)
    )
    assertEquals(Validation.check(bridges, Tables.BridgeMeasureT).rejected, 0L)
    // the same graph under label-propagation-v1: two communities, other IDs, same row counts
    val p1 = LabelPropagationParameters(1.0, 10, 2)
    val ctx1 = Params.ctx(Params.params(windows = Vector(Params.Y2020), community = p1))
    val comm1 = Communities.run(ctx1, nodes, edges, adj, complete)
    val bridges1 = Bridges.run(ctx1, Bridges.assignmentOf(comm1), adj, complete)
    assertReferences(comm1, bridges1, "label-propagation-v1")
    val ids1 = rows(comm1.tables(Tables.CommunityT.name)).map(_.getAs[String]("communityId")).toSet
    assertEquals(ids1, Set(cid("label-propagation-v1", p1, 1), cid("label-propagation-v1", p1, 5)))
    assert(ids1.intersect(community.map(_._1).toSet).isEmpty)
    assertEquals(
      rows(comm1.tables(Tables.CommunityMembershipT.name)).size,
      rows(comm.tables(Tables.CommunityMembershipT.name)).size
    )
    assertEquals(rows(bridges1).size, rows(bridges).size)
  }

  test("v2 CAP_REACHED: diagnostics rows, references, one COMMUNITY_UNCONVERGED, exit 4") {
    // ID-ordered path r1..r5 (unit), s = 1, cap 3: A3 = {r1, r1, r1, r1, r5} (as p5 above):
    // communities {r1..r4} and {r5}, one cross edge r4-r5, status CAP_REACHED.
    val ids = (1 to 5).map(r)
    val nodes = GraphFrames.nodes(W, ids)
    val edges = GraphFrames.edges(W, path(ids))
    val adj = Graph.adjacency(edges)
    val p = p2(1.0, cap = 3, lookback = 2)
    val ctx = Params.ctx(Params.params(windows = Vector(Params.Y2020), community = p))
    val comm = Communities.run(ctx, nodes, edges, adj, complete)
    assertEquals(comm.outcome(W), Communities.WindowOutcome(Cap, 3))
    val community = rows(comm.tables(Tables.CommunityT.name))
      .map(x =>
        x.getAs[String]("communityId") -> (x.getAs[Long]("size"), x.getAs[String]("status"))
      )
      .toMap
    assertEquals(
      community,
      Map(
        cid("label-propagation-v2", p, 1) -> (4L, "CAP_REACHED"),
        cid("label-propagation-v2", p, 5) -> (1L, "CAP_REACHED")
      )
    )
    val cross = rows(comm.tables(Tables.CrossCommunityEdgeT.name))
      .map(x => (x.getAs[String]("researcherA"), x.getAs[String]("researcherB")))
    assertEquals(cross, Vector((r(4), r(5))))
    val bridges = Bridges.run(ctx, Bridges.assignmentOf(comm), adj, complete)
    assertReferences(comm, bridges, p.algorithmVersion)
    val expectedDetail = "label-propagation-v2 CAP_REACHED after 3 iterations (iterationCap 3, " +
      "cycleLookback 2); labels are diagnostics, not accepted communities"
    assertEquals(
      comm.violations.map(v => (v.code, v.windowKey.map(_.value), v.count, v.detail)),
      Vector((IntegrityViolationCode.COMMUNITY_UNCONVERGED, Some(W), 1L, expectedDetail))
    )
    val frame = SparkSchemas.recordsToFrame(
      TestSpark.spark,
      comm.violations,
      Tables.IntegrityViolationT.schema
    )
    val g = RunCollaborationAnalysis.gate(Export.violationSummary(frame), ReconFixture(), 0)
    assertEquals(
      g.reasons,
      Vector("integrity violation COMMUNITY_UNCONVERGED: 1 rows, 1 occurrences")
    )
    assertEquals(RunCollaborationAnalysis.exitCode(g), 4)
  }

  // ---- export conventions ----

  /** The pre-v2 element 4 of Export.Conventions, pinned (copied from the pre-v2 source). */
  private val OldCommunityConvention =
    "community, community_membership, cross_community_edge and bridge_measure rows of a window " +
      "whose community status is CYCLE_DETECTED or CAP_REACHED are DIAGNOSTICS of an unconverged " +
      "label propagation, never accepted communities; only CONVERGED rows are accepted results; " +
      "each such window has exactly one communities.unconverged (COMMUNITY_UNCONVERGED) " +
      "violation and the run's gate failed; CONVERGED means a stable fixed point of " +
      "label-propagation-v1, not an optimal or unique partition"

  test("conventions: v1 keeps Export.Conventions; v2 replaces element 4 only") {
    assertEquals(Export.Conventions(4), OldCommunityConvention)
    assertEquals(Export.CommunityV1Convention, OldCommunityConvention)
    val v1 = Export.conventionsFor(LabelPropagationParameters(1.0, 50, 4))
    assertEquals(v1, Export.Conventions)
    val v2 = Export.conventionsFor(p2(1.0))
    assertEquals(v2.size, Export.Conventions.size)
    assertEquals(v2(4), Export.CommunityV2Convention)
    assertEquals(v2.patch(4, Nil, 1), Export.Conventions.patch(4, Nil, 1))
    assert(!v2.exists(_.contains(OldCommunityConvention)))
    assert(!v2.exists(_.contains("CONVERGED means a stable fixed point of label-propagation-v1")))
    assert(Export.CommunityV2Convention.contains("label-propagation-v2"))
  }

  /** The approved v2 conventions element: a literal copy of text (2) of Part 9 of the
    * label-propagation-v2 proposal (identical to core SPEC-P6-LPA-V2 section 9), pinned here
    * independently of Export.CommunityV2Convention.
    */
  private val ApprovedV2Convention =
    "community, community_membership, cross_community_edge and bridge_measure rows of a window " +
      "whose community status is CAP_REACHED are DIAGNOSTICS of an unconverged label " +
      "propagation, never accepted communities; only CONVERGED rows are accepted results; " +
      "each such window has exactly one communities.unconverged (COMMUNITY_UNCONVERGED) " +
      "violation and the run's gate failed; a label-propagation-v2 window never has status " +
      "CYCLE_DETECTED (that would be an invariant failure that fails the run before export); " +
      "communities use label-propagation-v2 (core SPEC-P6-LPA-V2; run manifest " +
      "spark.community.algorithm; community.algorithmVersion): ID-priority filtered " +
      "synchronous rounds with the same-target exemption, one iteration per round; " +
      "CONVERGED means a round in which no node wanted to move, a stable fixed point of " +
      "label-propagation-v2 and, in exact arithmetic, of the label-propagation-v1 update rule; " +
      "not an optimal or unique partition; scores are compared exactly (integer neighbour " +
      "weights; selfWeight at the exact binary64 value recorded as spark.community.selfWeight, " +
      "never rounded or truncated); these fixed points equal those of label-propagation-v1 " +
      "floating-point scoring whenever every label-propagation-v1 Double score sum is exact, " +
      "which holds if selfWeight = m*2^-k with integers m, k >= 0 and (W + selfWeight)*2^k " +
      "<= 2^53, W the window's total edge weight (SPEC-P6-LPA-V2 exactness condition); " +
      "otherwise they can differ; label-propagation-v2 community IDs differ from " +
      "label-propagation-v1 community IDs"

  /** The text of the code block of section 9 of modules/core/SPEC-P6-LPA-V2.md, read from the file
    * found by walking up from the working directory to the directory that contains modules/core.
    */
  private def specSection9Block(): String =
    val rel = Paths.get("modules", "core", "SPEC-P6-LPA-V2.md")
    val start = Paths.get(sys.props("user.dir")).toAbsolutePath.normalize
    val spec: Path = Iterator
      .iterate(start)(_.getParent)
      .takeWhile(_ != null)
      .map(_.resolve(rel))
      .find(Files.isRegularFile(_))
      .getOrElse(fail(s"$rel not found in $start or any parent directory"))
    val lines = Files.readAllLines(spec, StandardCharsets.UTF_8).asScala.toVector
    val section = lines.dropWhile(!_.startsWith("## 9.")).drop(1).takeWhile(!_.startsWith("## "))
    assert(section.nonEmpty, s"section 9 not found in $spec")
    val fence = "```"
    val afterOpen = section.dropWhile(_.strip != fence)
    assert(afterOpen.nonEmpty, s"no code block in section 9 of $spec")
    val block = afterOpen.drop(1).takeWhile(_.strip != fence)
    assert(afterOpen.drop(1 + block.size).nonEmpty, s"unclosed code block in section 9 of $spec")
    block.mkString("\n")

  test("conventions: CommunityV2Convention is the approved text (2), equal to SPEC section 9") {
    assertEquals(Export.CommunityV2Convention, ApprovedV2Convention)
    assertEquals(specSection9Block(), ApprovedV2Convention)
  }
