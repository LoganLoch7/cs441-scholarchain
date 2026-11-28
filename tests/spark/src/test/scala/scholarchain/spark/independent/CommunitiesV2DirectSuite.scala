package scholarchain.spark.independent

import java.nio.file.Files

import scala.jdk.CollectionConverters.*
import scala.util.Random

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.types.{DataType, DoubleType, LongType, StringType}
import org.apache.spark.sql.types.{StructField, StructType}

import scholarchain.core.model.{LabelPropagationAlgorithm, LabelPropagationParameters}
import scholarchain.spark.jobs.{Communities, RunScope}

/** HA51 (4): the Spark label-propagation-v2 job called DIRECTLY (`Communities.propagateV2`,
  * `desireV2`, `movesV2`, `v2PrePass`) against test-engineer's independent [[LpaV2Reference]]
  * (written from modules/core/SPEC-P6-LPA-V2.md; validated by [[LpaV2GoldenSuite]] and
  * [[LpaV2PropertySuite]]). Every expected value comes from the reference (or, where stated, from
  * the hand derivations of [[LpaV2GoldenSuite]]); no core or Spark label-propagation code is used
  * to compute an expectation.
  *
  * Each case is one WINDOW of one call (windows terminate independently), so one Spark call checks
  * many graphs at once; calls are grouped by (selfWeight, iterationCap, cycleLookback). Frames:
  * nodes (windowKey, researcherId); adjacency (windowKey, src, dst, weight: LONG), both directions
  * of every edge, exactly as the job documents them.
  *
  * Resources: every call runs inside `RunScope.run` (what the job persists is released) with the
  * SparkContext checkpoint directory pointed at this suite's temporary directory (restored after
  * the call; the temporary directory is deleted after the suite). Adaptive execution is changed
  * only temporarily and restored (DeterminismSuite pattern).
  */
class CommunitiesV2DirectSuite extends IndependentSparkSuite:
  private val Interval = 2

  // ------------------------------------------------------------------ cases

  private final case class WCase(
      name: String,
      nodes: Vector[String],
      edges: Vector[(String, String, Long)]
  ):
    lazy val g: LpaV2Reference.Graph =
      LpaV2Reference
        .build(nodes, edges)
        .fold(m => throw IllegalArgumentException(s"$name: $m"), x => x)

  /** A case bound to its window key (one window per case within a call). */
  private final case class Keyed(key: String, c: WCase):
    def clue: String = s"${c.name} [$key]"

  /** Distinct valid window keys (years 1901..2099). */
  private def keyed(cases: Seq[WCase]): Vector[Keyed] =
    require(cases.size < 199, "too many windows for distinct keys")
    cases.toVector.zipWithIndex.map { (c, i) =>
      val y = 1901 + i
      Keyed(s"window:valid-year-inclusive-v1:$y-$y", c)
    }

  private def id(n: Int): String = Fixtures.scId(n)

  private def clique(ns: Vector[String], w: Long = 1L): Vector[(String, String, Long)] =
    for i <- ns.indices.toVector; j <- ((i + 1) until ns.size).toVector yield (ns(i), ns(j), w)

  private def path(ns: Vector[String], w: Long = 1L): Vector[(String, String, Long)] =
    ns.zip(ns.drop(1)).map((a, b) => (a, b, w))

  private val P51: Long = 1L << 51

  // goldens of LpaV2GoldenSuite that fit the DataFrame API (graph + selfWeight + cap + lookback)
  private val K2w2 = WCase("K2 w=2", Vector(id(1), id(2)), Vector((id(1), id(2), 2L)))
  private val K2w1 = WCase("K2 w=1", Vector(id(1), id(2)), Vector((id(1), id(2), 1L)))
  private val PathW2 =
    WCase("path a-b-c w=2,2", Vector(id(1), id(2), id(3)), path(Vector(id(1), id(2), id(3)), 2L))
  private val P5 =
    WCase("ID-ordered P5", (1 to 5).map(id).toVector, path((1 to 5).map(id).toVector))
  private val K5 = WCase("K5", (1 to 5).map(id).toVector, clique((1 to 5).map(id).toVector))
  private val K3 = WCase("K3", (1 to 3).map(id).toVector, clique((1 to 3).map(id).toVector))
  private val Star = WCase(
    "star z-{a,b,c}",
    Vector(id(1), id(2), id(3), id(9)),
    Vector((id(9), id(1), 1L), (id(9), id(2), 1L), (id(9), id(3), 1L))
  )
  private val Iso1 = WCase("isolated node", Vector(id(7)), Vector.empty)
  private val Iso3 = WCase("three isolated nodes", Vector(id(3), id(1), id(2)), Vector.empty)
  private val Union = WCase(
    "disconnected union (path, K2, isolated)",
    (0 to 5).map(id).toVector,
    Vector((id(1), id(3), 2L), (id(3), id(5), 2L), (id(2), id(4), 2L))
  )
  private val OddEven = WCase(
    "K5 on odd IDs + K3 on even IDs",
    Vector(1, 3, 5, 7, 9, 2, 4, 6).map(id),
    clique(Vector(1, 3, 5, 7, 9).map(id)) ++ clique(Vector(2, 4, 6).map(id))
  )
  // the reachable Double trap x < b < a < o (s = 0.1)
  private val TrapX = id(1)
  private val TrapB = id(2)
  private val TrapA = id(3)
  private val TrapO = id(4)
  private val Trap = WCase(
    "reachable Double trap x<b<a<o",
    Vector(TrapX, TrapB, TrapA, TrapO),
    Vector((TrapA, TrapO, P51), (TrapB, TrapO, P51), (TrapB, TrapX, P51 + 1L))
  )

  /** The trap's A_1 = final assignment (LpaV2GoldenSuite hand derivation). */
  private val TrapA1: Map[String, String] =
    Map(TrapX -> TrapB, TrapB -> TrapB, TrapA -> TrapO, TrapO -> TrapO)

  // ------------------------------------------------------------------ seeded graphs

  private def seeded(seed: Long): WCase =
    val r = new Random(seed)
    val n = 1 + r.nextInt(8)
    val ids = r.shuffle((0 until 300).toVector).take(n).map(id)
    val maxW = Vector(1, 1, 2, 3)(r.nextInt(4))
    val pairs: Vector[(String, String)] = r.nextInt(4) match
      case 0 => // adversarial: path in ascending ID order
        val sorted = ids.sorted(using ScaleOracle.CodePointOrdering)
        sorted.zip(sorted.drop(1))
      case 1 =>
        for i <- ids.indices.toVector; j <- ((i + 1) until n).toVector yield (ids(i), ids(j))
      case _ =>
        val p = Vector(0.3, 0.5, 0.8)(r.nextInt(3))
        for
          i <- ids.indices.toVector
          j <- ((i + 1) until n).toVector
          if r.nextDouble() < p
        yield (ids(i), ids(j))
    WCase(s"seeded $seed", ids, pairs.map((a, b) => (a, b, 1L + r.nextInt(maxW).toLong)))

  /** Weights near 2^51 (at most 3 edges: W < 3 * (2^51 + 1) < 2^53), for a fractional s. */
  private def heavy(seed: Long): WCase =
    val r = new Random(seed)
    val n = 2 + r.nextInt(5)
    val ids = r.shuffle((0 until 100).toVector).take(n).map(id)
    val all = for i <- ids.indices.toVector; j <- ((i + 1) until n).toVector yield (ids(i), ids(j))
    val chosen = r.shuffle(all).take(1 + r.nextInt(3))
    val ws = Vector(P51, P51 + 1L, P51 - 1L, 1L << 50, 1L)
    WCase(s"heavy $seed", ids, chosen.map((a, b) => (a, b, ws(r.nextInt(ws.size)))))

  private val SeededS1: Vector[WCase] = (101L to 120L).toVector.map(seeded)
  private val SeededS0: Vector[WCase] = (201L to 206L).toVector.map(seeded)
  private val SeededS15: Vector[WCase] = (301L to 306L).toVector.map(seeded)
  private val Heavy: Vector[WCase] = (401L to 408L).toVector.map(heavy)

  // ------------------------------------------------------------------ frames and calls

  private val NodeSchema = StructType(
    Seq(StructField("windowKey", StringType), StructField("researcherId", StringType))
  )

  private def adjSchema(weight: DataType) = StructType(
    Seq(
      StructField("windowKey", StringType),
      StructField("src", StringType),
      StructField("dst", StringType),
      StructField("weight", weight)
    )
  )

  private val LabelSchema = StructType(
    Seq(
      StructField("windowKey", StringType),
      StructField("researcherId", StringType),
      StructField("label", StringType)
    )
  )

  private def frame(rows: Seq[Row], schema: StructType): DataFrame =
    spark.createDataFrame(rows.asJava, schema)

  private def nodesFrame(ks: Seq[Keyed]): DataFrame =
    frame(ks.flatMap(k => k.c.g.nodes.map(v => Row(k.key, v))), NodeSchema)

  /** Both directions of every edge of every case. */
  private def adjFrame(ks: Seq[Keyed]): DataFrame =
    val rows = ks.flatMap { k =>
      k.c.g.edges.flatMap((a, b, w) => Vector(Row(k.key, a, b, w), Row(k.key, b, a, w)))
    }
    frame(rows, adjSchema(LongType))

  /** Raw adjacency rows (windowKey, src, dst, weight) as given: NOT validated, for the pre-pass. */
  private def rawAdj(rows: Seq[(String, String, String, Long)]): DataFrame =
    frame(rows.map((k, s, d, w) => Row(k, s, d, w)), adjSchema(LongType))

  /** Both directions of each listed edge, duplicates kept (the pre-pass input of an edge list). */
  private def bothWays(
      key: String,
      edges: Seq[(String, String, Long)]
  ): Seq[(String, String, String, Long)] =
    edges.flatMap((a, b, w) => Vector((key, a, b, w), (key, b, a, w)))

  private def params(s: Double, cap: Int, lookback: Int): LabelPropagationParameters =
    LabelPropagationParameters(s, cap, lookback, algorithm = Some(LabelPropagationAlgorithm.V2))

  /** Runs `body` with this suite's checkpoint directory and inside a RunScope (both restored). */
  private def scoped[T](body: => T): T =
    val sc = spark.sparkContext
    val previous = sc.getCheckpointDir
    val dir = Files.createDirectories(tmpRoot.resolve("checkpoint"))
    sc.setCheckpointDir(dir.toString)
    try RunScope.run(body)
    finally
      // setCheckpointDir adds a UUID subdirectory; restore its parent (as the entry point does)
      previous.foreach { p =>
        sc.setCheckpointDir(new org.apache.hadoop.fs.Path(p).getParent.toString)
      }

  private def withAqe[T](on: Boolean)(body: => T): T =
    val key = "spark.sql.adaptive.enabled"
    val previous = spark.conf.getOption(key)
    try
      spark.conf.set(key, on.toString)
      body
    finally previous.fold(spark.conf.unset(key))(v => spark.conf.set(key, v))

  /** windowKey -> (status, iterations, labels) of one propagateV2 call. */
  private type Got = Map[String, (String, Int, Map[String, String])]

  private def sparkV2(ks: Seq[Keyed], s: Double, cap: Int, lookback: Int): Got =
    scoped {
      val (labels, outcome) =
        Communities.propagateV2(nodesFrame(ks), adjFrame(ks), params(s, cap, lookback), Interval)
      val rows = labels
        .select("windowKey", "researcherId", "label")
        .collect()
        .toVector
        .map(r => (r.getString(0), r.getString(1), r.getString(2)))
      val byWindow = rows.groupBy(_._1)
      outcome.map { (w, o) =>
        val ls = byWindow.getOrElse(w, Vector.empty)
        assertEquals(ls.map(_._2).distinct.size, ls.size, s"$w: a node has more than one label")
        w -> (o.status.toString, o.iterations, ls.map(x => x._2 -> x._3).toMap)
      }
    }

  /** Every case: Spark status, iterations and labels equal the reference run. */
  private def assertMatches(ks: Seq[Keyed], got: Got, s: Double, cap: Int, lookback: Int): Unit =
    assertEquals(got.keySet, ks.map(_.key).toSet, "one outcome per window")
    ks.foreach { k =>
      val want = LpaV2Reference
        .run(k.c.g, s, cap, lookback)
        .fold(m => fail(s"${k.clue}: reference failed: $m"), x => x)
      val (status, iterations, labels) = got(k.key)
      assertEquals((status, iterations), (want.status, want.iterations), k.clue)
      assertEquals(labels, want.labels, k.clue)
    }

  /** One propagateV2 call over `cases` (one window each), checked against the reference; returns
    * the outcomes in case order.
    */
  private def checkCall(
      cases: Vector[WCase],
      s: Double,
      cap: Int,
      lookback: Int = 4
  ): Vector[(String, Int, Map[String, String])] =
    val ks = keyed(cases)
    val got = sparkV2(ks, s, cap, lookback)
    assertMatches(ks, got, s, cap, lookback)
    ks.map(k => got(k.key))

  // ------------------------------------------------------------------ propagateV2 == reference

  private val GoldensS1: Vector[WCase] =
    Vector(K2w2, K2w1, PathW2, P5, K5, K3, Star, Iso1, Iso3, Union, OddEven)

  test("propagateV2 == reference: goldens (s=1) and 20 seeded graphs, AQE ON") {
    val got = withAqe(true)(checkCall(GoldensS1 ++ SeededS1, 1.0, 50))
    // spot checks against the hand derivations of LpaV2GoldenSuite (not only the reference)
    def at(c: WCase) = got(GoldensS1.indexOf(c))
    assertEquals((at(K2w2)._1, at(K2w2)._2), ("CONVERGED", 2))
    assertEquals(at(K2w2)._3, Map(id(1) -> id(2), id(2) -> id(2)))
    assertEquals((at(PathW2)._1, at(PathW2)._2), ("CONVERGED", 3))
    assertEquals((at(P5)._1, at(P5)._2), ("CONVERGED", 5))
    assertEquals(at(K5)._3.values.toSet, Set(id(1)))
    assertEquals((at(Iso3)._1, at(Iso3)._2), ("CONVERGED", 1))
  }

  test("propagateV2 == reference: the same goldens and seeded graphs, AQE OFF") {
    withAqe(false)(checkCall(GoldensS1 ++ SeededS1, 1.0, 50))
  }

  test("propagateV2 == reference: reachable Double trap x<b<a<o (s=0.1), heavy seeded graphs") {
    val got = checkCall(Trap +: K2w2 +: Heavy, 0.1, 50)
    // hand derivation (LpaV2GoldenSuite): CONVERGED@2, communities {x,b} label b and {a,o} label o
    assertEquals((got(0)._1, got(0)._2), ("CONVERGED", 2))
    assertEquals(got(0)._3, TrapA1)
  }

  test("propagateV2 == reference: P5 with cap 4 is CAP_REACHED@4 while K5 converges (cap 4)") {
    val got = checkCall(Vector(P5, K5), 1.0, 4)
    assertEquals((got(0)._1, got(0)._2), ("CAP_REACHED", 4))
    assertEquals(got(0)._3.values.toSet, Set(id(1)))
    assertEquals((got(1)._1, got(1)._2), ("CONVERGED", 2))
  }

  test("propagateV2 == reference: s=0 (K2 w=1, isolated nodes, seeded) and lookback 1") {
    checkCall(Vector(K2w1, Iso3) ++ SeededS0, 0.0, 50)
    checkCall(Vector(K2w2, PathW2, Star), 1.0, 50, lookback = 1)
  }

  test("propagateV2 == reference: non-integer and integer s (1.5; 2.0 tie; 2.5 no move)") {
    checkCall(Vector(K2w2, K2w1, PathW2) ++ SeededS15, 1.5, 50)
    val g2 = checkCall(Vector(K2w2), 2.0, 50)
    assertEquals(g2(0)._3, Map(id(1) -> id(1), id(2) -> id(1))) // d == s: tie to a
    val g25 = checkCall(Vector(K2w2), 2.5, 50)
    assertEquals((g25(0)._1, g25(0)._2), ("CONVERGED", 1))
  }

  // ------------------------------------------------------------------ v2PrePass rejections

  private def rejected(adj: DataFrame, words: String*): String =
    val e = intercept[IllegalStateException](scoped(Communities.v2PrePass(adj)))
    val m = e.getMessage
    words.foreach(w => assert(m.contains(w), s"pre-pass message '$m' should mention '$w'"))
    m

  test("v2PrePass rejects weight < 1, self-loops, duplicates (either orientation), W >= 2^53") {
    val key = keyed(Vector(K2w1, K2w1)).map(_.key)
    val (a, b, c) = (id(1), id(2), id(3))
    // A1: weight 0 and a negative weight
    rejected(rawAdj(bothWays(key(0), Seq((a, b, 0L)))), key(0), "weight < 1")
    rejected(rawAdj(bothWays(key(0), Seq((a, b, -3L)))), key(0), "weight < 1")
    assert(LpaV2Reference.build(Seq(a, b), Seq((a, b, 0L))).isLeft)
    // self-loop
    rejected(rawAdj(Seq((key(0), a, a, 1L))), key(0), "self-loop")
    assert(LpaV2Reference.build(Seq(a), Seq((a, a, 1L))).isLeft)
    // A3: the same edge twice, and the same pair in both orientations
    rejected(rawAdj(bothWays(key(0), Seq((a, b, 1L), (a, b, 2L)))), key(0), "duplicate")
    rejected(rawAdj(bothWays(key(0), Seq((a, b, 1L), (b, a, 1L)))), key(0), "duplicate")
    assert(LpaV2Reference.build(Seq(a, b), Seq((a, b, 1L), (b, a, 1L))).isLeft)
    // A2: W = 2^53 exactly (two edges of 2^52), and one edge of 2^53
    val two52 = 1L << 52
    rejected(rawAdj(bothWays(key(0), Seq((a, b, two52), (b, c, two52)))), key(0), "2^53")
    rejected(rawAdj(bothWays(key(0), Seq((a, b, LpaV2Reference.Two53)))), key(0), "2^53")
    assert(LpaV2Reference.build(Seq(a, b, c), Seq((a, b, two52), (b, c, two52))).isLeft)
    // only the failing window is named; a valid window beside it is not
    val m = rejected(
      rawAdj(bothWays(key(0), Seq((a, b, 1L))) ++ Seq((key(1), c, c, 1L))),
      key(1),
      "self-loop"
    )
    assert(!m.contains(key(0)), s"the valid window ${key(0)} is reported: $m")
    // a non-integral weight column (A1: weights are integers)
    val doubles =
      frame(Seq(Row(key(0), a, b, 1.0), Row(key(0), b, a, 1.0)), adjSchema(DoubleType))
    intercept[IllegalStateException](scoped(Communities.v2PrePass(doubles)))
  }

  test("v2PrePass accepts W = 2^53 - 1; propagateV2 fails before any round on a rejected graph") {
    val key = keyed(Vector(K2w1)).head.key
    val (a, b, c) = (id(1), id(2), id(3))
    val two52 = 1L << 52
    val edges = Seq((a, b, two52), (b, c, two52 - 1L))
    scoped(Communities.v2PrePass(rawAdj(bothWays(key, edges))))
    assertEquals(
      LpaV2Reference.build(Seq(a, b, c), edges).map(_.totalWeight),
      Right(LpaV2Reference.Two53 - 1L)
    )
    val nodes = frame(Seq(Row(key, a), Row(key, b)), NodeSchema)
    val bad = rawAdj(bothWays(key, Seq((a, b, 0L))))
    val e = intercept[IllegalStateException](
      scoped(Communities.propagateV2(nodes, bad, params(1.0, 50, 4), Interval))
    )
    assert(e.getMessage.contains("weight < 1"), e.getMessage)
  }

  // ------------------------------------------------------------------ one round

  /** A seeded assignment of a case: labels drawn from its node IDs and one foreign ID. */
  private def assignment(c: WCase, seed: Long): LpaV2Reference.Assignment =
    val r = new Random(seed)
    val pool = c.g.nodes ++ Vector(id(500))
    r.nextInt(4) match
      case 0 => c.g.identity
      case _ => c.g.nodes.map(v => v -> pool(r.nextInt(pool.size))).toMap

  /** desireV2 + movesV2 on the given (case, assignment)s: (own, target) and the moved label of
    * every node equal A(v), the reference's D(v) and the reference's round.
    */
  private def checkRound(items: Vector[(WCase, LpaV2Reference.Assignment)], s: Double): Unit =
    val ks = keyed(items.map(_._1))
    val as = ks.map(_.key).zip(items.map(_._2)).toMap
    val labels = frame(
      ks.flatMap(k => k.c.g.nodes.map(v => Row(k.key, v, as(k.key)(v)))),
      LabelSchema
    )
    val (desire, moved) = scoped {
      val adj = adjFrame(ks)
      val d = Communities.desireV2(labels, adj, s)
      val m = Communities.movesV2(d, adj)
      (
        d.select("windowKey", "researcherId", "own", "target").collect().toVector,
        m.select("windowKey", "researcherId", "label").collect().toVector
      )
    }
    val nodeCount = ks.map(_.c.g.nodes.size).sum
    assertEquals(desire.size, nodeCount, "desireV2: one row per node")
    assertEquals(moved.size, nodeCount, "movesV2: one row per node")
    val d = desire.map { r =>
      (r.getString(0), r.getString(1)) -> (r.getString(2), r.getString(3))
    }.toMap
    val mv = moved.map(r => (r.getString(0), r.getString(1)) -> r.getString(2)).toMap
    ks.foreach { k =>
      val a = as(k.key)
      val next = LpaV2Reference.round(k.c.g, a, s)
      k.c.g.nodes.foreach { v =>
        val clue = s"${k.clue} node $v s=$s"
        assertEquals(d((k.key, v)), (a(v), LpaV2Reference.desired(k.c.g, a, v, s)), clue)
        assertEquals(mv((k.key, v)), next(v), clue)
      }
    }

  test("desireV2 + movesV2: one round equals the reference round on seeded assignments") {
    val cases = (501L to 524L).toVector.map(seeded).filter(_.g.edges.nonEmpty) ++
      Vector(K2w2, PathW2, P5, K5, Star, Union, OddEven)
    for (s, salt) <- Vector(0.0 -> 1L, 0.5 -> 2L, 1.0 -> 3L, 2.0 -> 4L) do
      checkRound(cases.zipWithIndex.map((c, i) => c -> assignment(c, salt * 1000L + i)), s)
  }

  test("desireV2 + movesV2: Double trap rounds and multi-maximal ties (T1 incl. own label)") {
    // single-round trap a<b<c<d, s=0.1: the exact round is a fixed point (LpaV2GoldenSuite)
    val (a, b, c, d) = (id(1), id(2), id(3), id(4))
    val trap1 = WCase(
      "single-round trap",
      Vector(a, b, c, d),
      Vector((a, b, P51), (a, d, P51), (c, d, P51))
    )
    val s0 = Map(a -> a, b -> a, c -> c, d -> c)
    assertEquals(LpaV2Reference.round(trap1.g, s0, 0.1), s0)
    checkRound(Vector(trap1 -> s0, Trap -> TrapA1, Trap -> Trap.g.identity), 0.1)
    // multi-maximal ties around v = id(9) (LpaV2GoldenSuite cases B, A, C), s = 0.5, 1, 1.5
    val (u1, u2, u3, u4, v) = (id(5), id(6), id(7), id(8), id(9))
    val tie = WCase(
      "multi-maximal ties",
      Vector(v),
      Vector((v, u1, 2L), (v, u2, 2L), (v, u3, 1L), (v, u4, 1L))
    )
    def at(o: String, l1: String, l2: String): LpaV2Reference.Assignment =
      Map(v -> o, u1 -> l1, u2 -> l2, u3 -> o, u4 -> id(1))
    val tieCases = Vector(at(id(8), id(6), id(5)), at(id(2), id(6), id(5)), at(id(5), id(7), id(3)))
    for s <- Vector(0.5, 1.0, 1.5) do checkRound(tieCases.map(tie -> _), s)
  }
