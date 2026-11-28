package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.col

import scholarchain.core.enums.GraphCompleteness
import scholarchain.core.id.{ComponentId, ResearcherId}
import scholarchain.spark.Ids.r
import scholarchain.spark.jobs.{Components, Graph, IterationStatus, KCore, Paths}
import scholarchain.spark.output.{Tables, Validation}

/** Jobs 4, 5 and 8 on SYNTHETIC graphs with hand-computed values.
  *
  * G1 (window 2020): path r1-r2-r3-r4-r5-r6, edge r7-r8, isolated r9. G2 (window 2021): diamond
  * r20-{r21,r22}-r23. K (window 2020 in its own context): two K4 {r31..r34}, {r41..r44}, a bridge
  * node r50 joined to r31 and r41, a star with hub r60 and leaves r61..r65, isolated r70.
  */
class GraphAlgorithmsSuite extends SparkSuite:
  private val W1 = Params.Y2020.windowKey.value
  private val W2 = Params.Y2021.windowKey.value
  private def rows(df: DataFrame): Vector[Row] = df.collect().toVector
  private val complete = Map(W1 -> GraphCompleteness.COMPLETE, W2 -> GraphCompleteness.COMPLETE)

  private val g1Nodes = (1 to 9).map(r)
  private val g1Edges = Seq(
    (r(1), r(2), 1L),
    (r(2), r(3), 1L),
    (r(3), r(4), 1L),
    (r(4), r(5), 1L),
    (r(5), r(6), 1L),
    (r(7), r(8), 1L)
  )
  private val g2Nodes = Seq(20, 21, 22, 23).map(r)
  private val g2Edges =
    Seq((r(20), r(21), 1L), (r(20), r(22), 1L), (r(21), r(23), 1L), (r(22), r(23), 1L))
  private lazy val nodes =
    GraphFrames.nodes(W1, g1Nodes).unionByName(GraphFrames.nodes(W2, g2Nodes))
  private lazy val edges =
    GraphFrames.edges(W1, g1Edges).unionByName(GraphFrames.edges(W2, g2Edges))
  private lazy val adj = Graph.adjacency(edges)

  private def ctx(componentCap: Int = 10, pairs: Vector[(String, String)] = Vector.empty) =
    Params.ctx(
      Params.params(windows = Vector(Params.Y2020, Params.Y2021), componentCap = componentCap),
      pairs = pairs
    )

  private lazy val comps = Components.run(ctx(), nodes, edges, adj, complete)

  test("components: sizes, edge counts, singleton, min-member IDs; converged iterations") {
    assertEquals(comps.status(W1), IterationStatus(true, 6)) // label r1 needs 5 hops, then 1 quiet
    assertEquals(comps.status(W2), IterationStatus(true, 3))
    val summary = rows(comps.tables(Tables.ComponentSummaryT.name).where(col("windowKey") === W1))
      .map(x =>
        (
          x.getAs[String]("minimumMember"),
          x.getAs[Long]("size"),
          x.getAs[Long]("edgeCount"),
          x.getAs[String]("status")
        )
      )
      .toSet
    assertEquals(
      summary,
      Set((r(1), 6L, 5L, "CONVERGED"), (r(7), 2L, 1L, "CONVERGED"), (r(9), 1L, 0L, "CONVERGED"))
    )
    val ids = rows(comps.membership.where(col("windowKey") === W1))
      .map(x => x.getString(1) -> x.getString(2))
      .toMap
    val expectedId = ComponentId
      .of(
        Collaboration2.key(W1),
        Versions.ComponentAlgorithm,
        ResearcherId.parse(r(1)).toOption.get
      )
      .value
    assertEquals(ids(r(6)), expectedId)
    assertEquals(
      ids(r(9)),
      ComponentId
        .of(
          Collaboration2.key(W1),
          Versions.ComponentAlgorithm,
          ResearcherId.parse(r(9)).toOption.get
        )
        .value
    )
    assertEquals(comps.violations, Vector.empty)
    comps.tables.foreach((n, df) =>
      assertEquals(Validation.check(df, Tables.byName(n)).rejected, 0L, n)
    )
  }

  test("components: a cap below the diameter is UNCONVERGED, never exact, and a violation") {
    val c = Components.run(ctx(componentCap = 3), nodes, edges, adj, complete)
    assertEquals(c.status(W1), IterationStatus(false, 3))
    assertEquals(c.status(W2), IterationStatus(true, 3))
    val st = rows(c.tables(Tables.ComponentMembershipT.name).where(col("windowKey") === W1))
      .map(_.getAs[String]("status"))
      .toSet
    assertEquals(st, Set("UNCONVERGED"))
    assertEquals(
      c.violations.map(v => (v.code.toString, v.windowKey.map(_.value))),
      Vector(("UNCONVERGED_OUTPUT", Some(W1)))
    )
    c.tables.foreach((n, df) =>
      assertEquals(Validation.check(df, Tables.byName(n)).rejected, 0L, n)
    )
  }

  test("paths: FOUND with min-parent path, NOT_WITHIN_BOUND, DIFFERENT_COMPONENT, skipped pairs") {
    val pairs = Vector((r(1), r(4)), (r(1), r(6)), (r(1), r(7)), (r(20), r(23)), (r(1), r(99)))
    val c = ctx(pairs = pairs)
    val (ev, counters) = Paths.evidence(c, nodes, adj, comps, complete)
    val got = rows(ev).map { x =>
      (
        x.getAs[String]("windowKey"),
        x.getAs[String]("sourceResearcherId"),
        x.getAs[String]("targetResearcherId")
      ) ->
        (
          x.getAs[String]("status"),
          Option(x.getAs[Integer]("distance")).map(_.intValue),
          x.getSeq[String](x.fieldIndex("researcherPath")).toVector
        )
    }.toMap
    assertEquals(got((W1, r(1), r(4))), ("FOUND", Some(3), Vector(r(1), r(2), r(3), r(4))))
    assertEquals(got((W1, r(1), r(6))), ("NOT_WITHIN_BOUND", None, Vector()))
    assertEquals(got((W1, r(1), r(7))), ("DIFFERENT_COMPONENT", None, Vector()))
    assertEquals(
      got((W2, r(20), r(23))),
      ("FOUND", Some(2), Vector(r(20), r(21), r(23)))
    ) // tie: smallest parent
    assertEquals(got.size, 4)
    assertEquals(counters.toMap.apply("pathQueries"), 10L)
    assertEquals(counters.toMap.apply("pathQueriesSkippedNotInWindowGraph"), 6L)
    val check = Validation.check(ev, Tables.PathEvidenceT)
    assertEquals(check.rejected, 0L, check.rejectSamples)
  }

  test("path statistics: EXACT only for small converged scopes; window scope SAMPLED; values") {
    val (stats, violations) = Paths.statistics(ctx(), nodes, adj, comps, complete)
    assertEquals(violations, Vector.empty)
    val all = rows(stats)
    def scope(w: String, minMember: Option[String]) =
      val cid = minMember.map(m =>
        ComponentId
          .of(
            Collaboration2.key(w),
            Versions.ComponentAlgorithm,
            ResearcherId.parse(m).toOption.get
          )
          .value
      )
      all
        .find(x =>
          x.getAs[String]("windowKey") == w && Option(x.getAs[String]("componentId")) == cid
        )
        .get
    val path6 = scope(W1, Some(r(1)))
    assertEquals(path6.getAs[String]("method"), "EXACT_ALL_SOURCES")
    assertEquals(path6.getAs[Long]("reachablePairs"), 30L)
    assertEqualsDouble(path6.getAs[Double]("averageDistance"), 70.0 / 30.0, 1e-12)
    assertEquals(path6.getAs[Double]("effectiveDiameter"), 4.0)
    assertEquals(path6.getAs[Int]("maxObservedDistance"), 5)
    assertEquals(path6.getAs[Int]("exactDiameter"), 5)
    assertEquals(path6.getAs[Long]("scopeComponentCount"), 1L)
    val window1 = scope(W1, None) // 9 researchers > exact limit 8
    assertEquals(window1.getAs[Long]("scopeComponentCount"), 3L)
    assertEquals(window1.getAs[String]("method"), "SAMPLED_SOURCES")
    assertEquals(window1.getAs[Long]("sampleSize"), 2L)
    assertEquals(window1.getAs[Long]("sampleSeed"), 7L)
    assert(
      window1.isNullAt(window1.fieldIndex("exactDiameter")),
      "never an exact diameter from samples"
    )
    assert(window1.getAs[Int]("maxObservedDistance") <= 5, "a sample can only under-estimate")
    val diamond = scope(W2, None)
    assertEquals(diamond.getAs[String]("method"), "EXACT_ALL_SOURCES")
    assertEquals(diamond.getAs[Long]("reachablePairs"), 12L)
    assertEqualsDouble(diamond.getAs[Double]("averageDistance"), 16.0 / 12.0, 1e-12)
    // a window scope never carries a diameter, even when it is one component
    assertEquals(diamond.getAs[Long]("scopeComponentCount"), 1L)
    assert(diamond.isNullAt(diamond.fieldIndex("exactDiameter")))
    val diamondComponent = scope(W2, Some(r(20)))
    assertEquals(diamondComponent.getAs[String]("method"), "EXACT_ALL_SOURCES")
    assertEquals(diamondComponent.getAs[Int]("exactDiameter"), 2)
    assertEquals(
      all.count(x => x.getAs[String]("windowKey") == W1),
      3
    ) // window + 2 components (no singleton)
    val check = Validation.check(stats, Tables.PathStatisticsT)
    assertEquals(check.rejected, 0L, check.rejectSamples)
  }

  test("path statistics: an EXACT disconnected window has exact averages but no diameter") {
    // exact limit 9 >= the 9 researchers of G1 (3 components: path of 6, an edge, a singleton)
    val c = Params.ctx(
      Params.params(windows = Vector(Params.Y2020, Params.Y2021)),
      exactMax = 9
    )
    val (stats, violations) = Paths.statistics(c, nodes, adj, comps, complete)
    assertEquals(violations, Vector.empty)
    val window1 = stats
      .where(col("windowKey") === W1 && col("componentId").isNull)
      .collect()
      .head
    assertEquals(window1.getAs[String]("method"), "EXACT_ALL_SOURCES")
    assertEquals(window1.getAs[Long]("scopeComponentCount"), 3L)
    // reachable ordered pairs only: 30 in the path (sum 70) + 2 in the edge (sum 2)
    assertEquals(window1.getAs[Long]("reachablePairs"), 32L)
    assertEqualsDouble(window1.getAs[Double]("averageDistance"), 72.0 / 32.0, 1e-12)
    assertEquals(window1.getAs[Int]("maxObservedDistance"), 5)
    assert(window1.isNullAt(window1.fieldIndex("exactDiameter")), "disconnected: no diameter")
    val check = Validation.check(stats, Tables.PathStatisticsT)
    assertEquals(check.rejected, 0L, check.rejectSamples)
  }

  test(
    "unconverged components: no DIFFERENT_COMPONENT, no exact statistics, truncated BFS reported"
  ) {
    val c = ctx(componentCap = 2, pairs = Vector((r(1), r(7))))
    val uc = Components.run(c, nodes, edges, adj, complete)
    val (ev, _) = Paths.evidence(c, nodes, adj, uc, complete)
    assertEquals(rows(ev).map(_.getAs[String]("status")), Vector("NOT_WITHIN_BOUND"))
    val (stats, violations) = Paths.statistics(c, nodes, adj, uc, complete)
    assert(!rows(stats).exists(_.getAs[String]("method") == "EXACT_ALL_SOURCES"))
    // both windows are unconverged at cap 2 and their BFS frontier is not shown exhausted in 2 hops
    assertEquals(violations.map(_.windowKey.map(_.value)), Vector(Some(W1), Some(W2)))
    assertEquals(rows(stats).size, 0)
  }

  // k-core: two K4, a bridge node, a star and an isolated researcher
  private val k4a = Seq(31, 32, 33, 34).map(r)
  private val k4b = Seq(41, 42, 43, 44).map(r)
  private val star = Seq(61, 62, 63, 64, 65).map(r)
  private def clique(xs: Seq[String]) = for i <- xs.indices; j <- (i + 1) until xs.size
  yield (xs(i), xs(j), 1L)
  private lazy val kNodes = GraphFrames.nodes(W1, k4a ++ k4b ++ Seq(r(50), r(60), r(70)) ++ star)
  private lazy val kEdges = GraphFrames.edges(
    W1,
    clique(k4a) ++ clique(k4b) ++ Seq((r(50), r(31), 1L), (r(50), r(41), 1L)) ++ star.map(l =>
      (r(60), l, 1L)
    )
  )

  test("k-core: K4 members 3, bridge node 2, star 1, isolated 0; converged in 2 iterations") {
    val k = KCore.run(Params.ctx(), kNodes, Graph.adjacency(kEdges), complete)
    assertEquals(k.status(W1), IterationStatus(true, 2))
    val core = rows(k.table)
      .map(x =>
        x.getAs[String]("researcherId") -> (
          Option(x.getAs[Integer]("coreness")).map(_.intValue),
          x.getAs[Long]("degree")
        )
      )
      .toMap
    (k4a ++ k4b).foreach(n => assertEquals(core(n)._1, Some(3), n))
    assertEquals(core(r(31)), (Some(3), 4L))
    assertEquals(core(r(50)), (Some(2), 2L))
    assertEquals(core(r(60)), (Some(1), 5L))
    star.foreach(n => assertEquals(core(n), (Some(1), 1L)))
    assertEquals(core(r(70)), (Some(0), 0L))
    assertEquals(Validation.check(k.table, Tables.KCoreT).rejected, 0L)
  }

  test("k-core: at the cap the values are only upper bounds, status UNCONVERGED") {
    val k =
      KCore.run(Params.ctx(Params.params(kcoreCap = 1)), kNodes, Graph.adjacency(kEdges), complete)
    assertEquals(k.status(W1), IterationStatus(false, 1))
    val rs = rows(k.table)
    assert(
      rs.forall(x => x.isNullAt(x.fieldIndex("coreness"))),
      "no exact coreness when unconverged"
    )
    val hub = rs.find(_.getAs[String]("researcherId") == r(60)).get
    assertEquals(hub.getAs[Int]("corenessUpperBound"), 1)
    assertEquals(k.violations.map(_.code.toString), Vector("UNCONVERGED_OUTPUT"))
    assertEquals(Validation.check(k.table, Tables.KCoreT).rejected, 0L)
  }

/** Window-key parsing shared by tests. */
object Collaboration2:
  def key(s: String) = scholarchain.spark.jobs.Collaboration.key(s)
