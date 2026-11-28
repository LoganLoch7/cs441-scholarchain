package scholarchain.spark

import scala.collection.mutable

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.col

import scholarchain.core.enums.GraphCompleteness
import scholarchain.spark.Ids.r
import scholarchain.spark.jobs.{Components, Graph, IterationStatus, Paths}
import scholarchain.spark.output.{Tables, Validation}

/** c14 (HA42): the path-search BFS loops (evidence and statistics) cut the FRONTIER, not only the
  * visited set, on the existing `checkpointInterval` schedule, and the next hop consumes the cut
  * frames. Before c14 only the visited set was checkpointed, so every hop's frontier plan contained
  * all earlier hops (M13 integration attempt: statistics plans kept growing across checkpoint
  * hops).
  *
  * A chain r1 - r2 - ... - r32 (one window), components cap 50, evidence depth 11, every scope
  * EXACT (exact limit 40). For intervals 2 and 4, adaptive execution on and off:
  *   - lineage: through `Paths.HopProbe`, the frontier and visited frames every hop hands to the
  *     next one. At every checkpoint hop both are a single plan leaf (the checkpoint); every
  *     analysed plan stays below a generous bound (checked at each hop, so a regression fails at
  *     the first oversized hop instead of running on); and after the first checkpoint the plan size
  *     at hop h + interval never exceeds the size at hop h (no growth across checkpoint
  *     boundaries). No exact node count is asserted. The visited set the evidence path
  *     reconstruction reads is a single plan leaf too (depth 11 is not a checkpoint hop).
  *   - results: evidence and statistics equal a Scala BFS oracle (minimum-parent paths, distances,
  *     NOT_WITHIN_BOUND beyond the depth; reachable pairs, average, nearest-rank effective
  *     diameter, maximum, exact diameter only for the component scope), no violation, and every row
  *     passes the table validation.
  */
class PathFrontierLineageSuite extends SparkSuite:
  private def spark = TestSpark.spark
  private val AdaptiveKey = "spark.sql.adaptive.enabled"
  private val W = Params.Y2020.windowKey.value
  private val N = 32
  private val MaxDepth = 11
  private val Q = 0.9
  // analysed-plan nodes; the repaired loops stay below it. The unrepaired frontier is EXPECTED
  // (estimated, never observed: no HopProbe exists in M13) to pass it within the first few
  // checkpoint periods of this chain; the leaf assertions catch it regardless
  private val PlanBound = 5000
  private val complete = Map(W -> GraphCompleteness.COMPLETE)

  private val ids = (1 to N).map(r)
  private val chain = ids.zip(ids.drop(1)).map((a, b) => (a, b, 1L))
  private lazy val nodes = GraphFrames.nodes(W, ids)
  private lazy val edges = GraphFrames.edges(W, chain)
  private lazy val adj = Graph.adjacency(edges)

  // (source, target): FOUND at depth 11 (the bound), beyond the bound, reverse direction, middle,
  // one hop
  private val Pairs =
    Vector((r(1), r(12)), (r(1), r(13)), (r(32), r(22)), (r(20), r(10)), (r(5), r(6)))

  private def ctx(interval: Int) =
    Params.ctx(
      Params.params(
        windows = Vector(Params.Y2020),
        componentCap = 50,
        pathMaxDepth = MaxDepth,
        q = Q
      ),
      interval = interval,
      exactMax = 40,
      pairs = Pairs
    )

  private def withAdaptive[A](adaptive: Boolean)(body: => A): A =
    val previous = spark.conf.getOption(AdaptiveKey)
    try
      spark.conf.set(AdaptiveKey, adaptive.toString)
      body
    finally previous.fold(spark.conf.unset(AdaptiveKey))(v => spark.conf.set(AdaptiveKey, v))

  private def plan(df: DataFrame) = df.queryExecution.analyzed

  private def planSize(df: DataFrame): Int =
    var n = 0
    plan(df).foreach(_ => n += 1)
    n

  // ---- Scala oracle ----
  private val neighbours: Map[String, Vector[String]] =
    chain
      .flatMap((a, b, _) => Seq(a -> b, b -> a))
      .groupBy(_._1)
      .map((k, vs) => k -> vs.map(_._2).toVector)

  /** BFS from `s`: node -> (distance, minimum parent among the predecessors one hop closer). */
  private def bfs(s: String): Map[String, (Int, Option[String])] =
    val seen = mutable.Map(s -> (0, Option.empty[String]))
    var frontier = Vector(s)
    var d = 0
    while frontier.nonEmpty do
      d += 1
      val next = frontier
        .flatMap(u => neighbours.getOrElse(u, Vector.empty).map(v => v -> u))
        .filterNot((v, _) => seen.contains(v))
        .groupBy(_._1)
        .map((v, ps) => v -> ps.map(_._2).min)
      next.foreach((v, p) => seen(v) = (d, Some(p)))
      frontier = next.keys.toVector
    seen.toMap

  private def expectedPath(s: String, t: String): Option[Vector[String]] =
    val tree = bfs(s)
    tree.get(t).filter(_._1 <= MaxDepth).map { _ =>
      Iterator
        .iterate(Option(t))(_.flatMap(x => tree(x)._2))
        .takeWhile(_.isDefined)
        .flatten
        .toVector
        .reverse
    }

  private val allDistances: Vector[Int] =
    ids.toVector.flatMap(s => bfs(s).values.map(_._1).filter(_ >= 1))

  private def nearestRank(ds: Vector[Int], q: Double): Double =
    val total = ds.size
    val counts = ds.groupBy(identity).view.mapValues(_.size).toVector.sortBy(_._1)
    val cumulative = counts.scanLeft((0, 0L))((acc, dc) => (dc._1, acc._2 + dc._2)).drop(1)
    cumulative.find(_._2.toDouble >= total.toDouble * q).get._1.toDouble

  // ---- the check ----
  private def check(interval: Int, adaptive: Boolean): Unit = withAdaptive(adaptive) {
    assertEquals(spark.conf.get(AdaptiveKey), adaptive.toString)
    val c = ctx(interval)
    val comps = Components.run(c, nodes, edges, adj, complete)
    assertEquals(comps.status(W), IterationStatus(true, N)) // label r1 needs 31 hops, then 1 quiet

    // loop -> hop -> (frontier plan size, visited plan size, frontier leaf, visited leaf)
    val seen = mutable.Map[String, mutable.Map[Int, (Int, Int, Boolean, Boolean)]]()
    val observer: Paths.HopProbe.Observer = (loop, hop, frontier, visited) =>
      val (f, v) = (planSize(frontier), planSize(visited))
      assert(
        f <= PlanBound && v <= PlanBound,
        s"$loop hop $hop (interval $interval, adaptive $adaptive): frontier plan $f, visited " +
          s"plan $v nodes exceed $PlanBound"
      )
      val hops = seen.getOrElseUpdate(loop, mutable.Map[Int, (Int, Int, Boolean, Boolean)]())
      hops(hop) = (f, v, plan(frontier).children.isEmpty, plan(visited).children.isEmpty)
    val ((evidence, counters), (stats, violations)) = Paths.HopProbe.observing(observer) {
      val ev = Paths.evidence(c, nodes, adj, comps, complete)
      val st = Paths.statistics(c, nodes, adj, comps, complete)
      (ev, st)
    }

    // ---- lineage ----
    // evidence: depth 11 hops (r1's frontier is never empty before); statistics: hop 31 reaches
    // the chain ends, hop 32 is empty and exhausts the BFS
    assertEquals(seen("evidence").keySet.toSet, (1 to MaxDepth).toSet)
    assertEquals(seen("statistics").keySet.toSet, (1 to N).toSet)
    // the evidence reconstruction reads a cut visited set even though hop 11 is not a checkpoint
    // hop for interval 2 or 4 (e122: interval 4, AQE off failed in the reconstruction collect
    // when it read the visited set persisted over the 3 hops after the hop-8 checkpoint)
    assertEquals(seen("evidence-reconstruction").keySet.toSet, Set(MaxDepth))
    assert(
      seen("evidence-reconstruction")(MaxDepth)._4,
      s"reconstruction visited plan (${seen("evidence-reconstruction")(MaxDepth)._2} nodes) is " +
        "not cut"
    )
    seen.foreach { (loop, hops) =>
      hops.foreach { case (h, (f, v, fLeaf, vLeaf)) =>
        if h % interval == 0 then
          assert(fLeaf, s"$loop hop $h: frontier plan ($f nodes) is not cut at a checkpoint hop")
          assert(vLeaf, s"$loop hop $h: visited plan ($v nodes) is not cut at a checkpoint hop")
        val later = h + interval
        if h > interval && hops.contains(later) then
          val (f2, v2, _, _) = hops(later)
          assert(f2 <= f, s"$loop: frontier plan grew from $f (hop $h) to $f2 (hop $later)")
          assert(v2 <= v, s"$loop: visited plan grew from $v (hop $h) to $v2 (hop $later)")
      }
    }

    // ---- evidence results ----
    val got = evidence
      .collect()
      .map { x =>
        val key = (x.getAs[String]("sourceResearcherId"), x.getAs[String]("targetResearcherId"))
        val value = (
          x.getAs[String]("status"),
          Option(x.getAs[Integer]("distance")).map(_.intValue),
          x.getSeq[String](x.fieldIndex("researcherPath")).toVector
        )
        key -> value
      }
      .toMap
    assertEquals(got.size, Pairs.size)
    Pairs.foreach { (s, t) =>
      val expected: (String, Option[Int], Vector[String]) = expectedPath(s, t) match
        case Some(p) => ("FOUND", Some(p.size - 1), p)
        case None    => ("NOT_WITHIN_BOUND", None, Vector.empty[String])
      assertEquals(got((s, t)), expected, s"$s -> $t")
    }
    assertEquals(got((r(1), r(12)))._2, Some(11))
    assertEquals(got((r(1), r(13)))._1, "NOT_WITHIN_BOUND")
    assertEquals(counters.toMap.apply("pathsFound"), 4L)
    val evCheck = Validation.check(evidence, Tables.PathEvidenceT)
    assertEquals(evCheck.rejected, 0L, evCheck.rejectSamples)

    // ---- statistics results ----
    assertEquals(violations, Vector.empty)
    val rows = stats.where(col("windowKey") === W).collect().toVector
    assertEquals(rows.size, 2) // the window scope and its one component
    val pairs = allDistances.size.toLong
    assertEquals(pairs, N.toLong * (N - 1))
    rows.foreach { x =>
      val component = !x.isNullAt(x.fieldIndex("componentId"))
      val label = if component then "component scope" else "window scope"
      assertEquals(x.getAs[String]("method"), "EXACT_ALL_SOURCES", label)
      assertEquals(x.getAs[Long]("scopeComponentCount"), 1L, label)
      assertEquals(x.getAs[Long]("reachablePairs"), pairs, label)
      assertEqualsDouble(
        x.getAs[Double]("averageDistance"),
        allDistances.map(_.toDouble).sum / pairs.toDouble,
        1e-12,
        label
      )
      assertEquals(x.getAs[Double]("effectiveDiameter"), nearestRank(allDistances, Q), label)
      assertEquals(x.getAs[Int]("maxObservedDistance"), N - 1, label)
      if component then assertEquals(x.getAs[Int]("exactDiameter"), N - 1, label)
      else assert(x.isNullAt(x.fieldIndex("exactDiameter")), "a window scope has no diameter")
    }
    val stCheck = Validation.check(stats, Tables.PathStatisticsT)
    assertEquals(stCheck.rejected, 0L, stCheck.rejectSamples)
  }

  test("interval 2, AQE on: frontier and visited cut at checkpoint hops; results equal oracle") {
    check(interval = 2, adaptive = true)
  }

  test("interval 2, AQE off: frontier and visited cut at checkpoint hops; results equal oracle") {
    check(interval = 2, adaptive = false)
  }

  test("interval 4, AQE on: frontier and visited cut at checkpoint hops; results equal oracle") {
    check(interval = 4, adaptive = true)
  }

  test("interval 4, AQE off: frontier and visited cut at checkpoint hops; results equal oracle") {
    check(interval = 4, adaptive = false)
  }
