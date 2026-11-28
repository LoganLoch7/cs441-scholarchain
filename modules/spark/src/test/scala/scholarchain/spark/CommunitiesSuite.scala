package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.col
import org.apache.spark.sql.types.{StringType, StructField, StructType}

import scholarchain.core.enums.{CommunityStatus, GraphCompleteness, IntegrityCause}
import scholarchain.core.enums.{IntegrityViolationCode, ParticipationWeighting}
import scholarchain.core.id.{CommunityId, ResearcherId}
import scholarchain.core.model.{BridgeMeasure, IntegrityViolationV2, LabelPropagation}
import scholarchain.core.model.LabelPropagationParameters
import scholarchain.spark.Ids.r
import scholarchain.spark.jobs.{Bridges, Communities, Components, Graph}
import scholarchain.spark.output.{Export, Tables, Validation}
import scholarchain.spark.schema.SparkSchemas

/** Job 6 (label-propagation-v1) checked against the core oracle `LabelPropagation.run` on small
  * graphs, including a 2-cycle (K2 with self weight 0), a cap, and K2; job 7 (bridge measures)
  * checked separately on an INJECTED community assignment, then end to end.
  */
class CommunitiesSuite extends SparkSuite:
  private val W = Params.Y2020.windowKey.value
  private val complete = Map(W -> GraphCompleteness.COMPLETE)
  private def rows(df: DataFrame): Vector[Row] = df.collect().toVector

  private def spark(
      nodes: Seq[String],
      edges: Seq[(String, String, Long)],
      p: LabelPropagationParameters
  ): (Map[String, String], CommunityStatus, Int) =
    val (labels, outcome) = Communities.propagate(
      GraphFrames.nodes(W, nodes),
      Graph.adjacency(GraphFrames.edges(W, edges)),
      p,
      interval = 2
    )
    val m = rows(labels).map(x => x.getAs[String]("researcherId") -> x.getAs[String]("label")).toMap
    (m, outcome(W).status, outcome(W).iterations)

  private def oracle(
      nodes: Seq[String],
      edges: Seq[(String, String, Long)],
      p: LabelPropagationParameters
  ): (Map[String, String], CommunityStatus, Int) =
    val res = LabelPropagation.run(nodes, edges.map((a, b, w) => (a, b, w.toDouble)), p)
    (res.labels, res.status, res.iterations)

  private def both(
      nodes: Seq[String],
      edges: Seq[(String, String, Long)],
      p: LabelPropagationParameters
  ) =
    val s = spark(nodes, edges, p)
    assertEquals(s, oracle(nodes, edges, p))
    s

  test("K2 with self weight 1 converges to the smaller label in 2 updates (oracle-equal)") {
    val (labels, status, it) =
      both(Seq("a", "b"), Seq(("a", "b", 1L)), LabelPropagationParameters(1.0, 10, 2))
    assertEquals((labels, status, it), (Map("a" -> "a", "b" -> "a"), CommunityStatus.CONVERGED, 2))
  }

  test("K2 with self weight 0 oscillates: CYCLE_DETECTED with lookback 2 (oracle-equal)") {
    val (labels, status, it) =
      both(Seq("a", "b"), Seq(("a", "b", 1L)), LabelPropagationParameters(0.0, 10, 2))
    assertEquals(
      (labels, status, it),
      (Map("a" -> "a", "b" -> "b"), CommunityStatus.CYCLE_DETECTED, 2)
    )
  }

  test("the same oscillation with lookback 1 runs into the cap: CAP_REACHED (oracle-equal)") {
    val (labels, status, it) =
      both(Seq("a", "b"), Seq(("a", "b", 1L)), LabelPropagationParameters(0.0, 5, 1))
    assertEquals(
      (labels, status, it),
      (Map("a" -> "b", "b" -> "a"), CommunityStatus.CAP_REACHED, 5)
    )
  }

  test("two K4 joined by one edge: two communities in one component (oracle-equal)") {
    val a = Seq("a1", "a2", "a3", "a4")
    val b = Seq("b1", "b2", "b3", "b4")
    def clique(xs: Seq[String]) = for i <- xs.indices; j <- (i + 1) until xs.size
    yield (xs(i), xs(j), 1L)
    val (labels, status, it) =
      both(
        a ++ b,
        clique(a) ++ clique(b) :+ ("a1", "b1", 1L),
        LabelPropagationParameters(1.0, 10, 2)
      )
    assertEquals((status, it), (CommunityStatus.CONVERGED, 3))
    assertEquals(labels.values.toSet, Set("a1", "b1"))
  }

  test("weighted graph and a generated 24-node graph match the oracle exactly") {
    both(
      Seq("a", "b", "c", "d"),
      Seq(("a", "b", 3L), ("b", "c", 1L), ("a", "c", 1L), ("c", "d", 5L)),
      LabelPropagationParameters(1.0, 10, 2)
    )
    val ns = (0 until 24).map(i => f"n$i%02d")
    val es = (0 until 24)
      .flatMap(i => Seq((i, (i * 7 + 3) % 24), (i, (i + 1) % 24)))
      .filter((x, y) => x != y)
      .map((x, y) => if x < y then (x, y) else (y, x))
      .distinct
      .map((x, y) => (ns(x), ns(y), (x + y) % 3 + 1L))
    both(ns, es, LabelPropagationParameters(1.0, 15, 3))
    both(ns, es, LabelPropagationParameters(0.0, 6, 1))
  }

  // valid researcher IDs: K4 {r1..r4}, K4 {r5..r8}, bridge edge r1-r5
  private val ka = (1 to 4).map(r)
  private val kb = (5 to 8).map(r)
  private def clique(xs: Seq[String]) = for i <- xs.indices; j <- (i + 1) until xs.size
  yield (xs(i), xs(j), 1L)
  private lazy val nodes = GraphFrames.nodes(W, ka ++ kb)
  private lazy val edges = GraphFrames.edges(W, clique(ka) ++ clique(kb) :+ (r(1), r(5), 1L))

  test(
    "community tables: IDs from (window, version, parameters, minimum member); not = components"
  ) {
    val ctx = Params.ctx(Params.params(windows = Vector(Params.Y2020)))
    val adj = Graph.adjacency(edges)
    val comm = Communities.run(ctx, nodes, edges, adj, complete)
    assertEquals(comm.outcome(W), Communities.WindowOutcome(CommunityStatus.CONVERGED, 3))
    val p = ctx.params.community
    def cid(m: Int) = CommunityId
      .of(
        Collaboration2.key(W),
        LabelPropagation.AlgorithmVersion,
        p.digest,
        ResearcherId.parse(r(m)).toOption.get
      )
      .value
    val cs = rows(comm.tables(Tables.CommunityT.name))
      .map(x =>
        x.getAs[String]("communityId") -> (
          x.getAs[Long]("size"),
          x.getAs[Long]("internalEdgeCount"),
          x.getAs[String]("status")
        )
      )
      .toMap
    assertEquals(cs, Map(cid(1) -> (4L, 6L, "CONVERGED"), cid(5) -> (4L, 6L, "CONVERGED")))
    val cross = rows(comm.tables(Tables.CrossCommunityEdgeT.name))
    assertEquals(
      cross.map(x => (x.getAs[String]("researcherA"), x.getAs[String]("researcherB"))),
      Vector((r(1), r(5)))
    )
    val comps = Components.run(ctx, nodes, edges, adj, complete)
    assertEquals(
      rows(comps.tables(Tables.ComponentSummaryT.name)).size,
      1
    ) // one component, two communities
    comm.tables.foreach((n, df) =>
      assertEquals(Validation.check(df, Tables.byName(n)).rejected, 0L, n)
    )
    val bridges = Bridges.run(ctx, Bridges.assignmentOf(comm), adj, complete)
    val r1 = rows(bridges).find(_.getAs[String]("researcherId") == r(1)).get
    assertEqualsDouble(r1.getAs[Double]("participationCoefficient"), 0.375, 1e-12)
    assertEquals(r1.getAs[String]("assignmentSource"), "LABEL_PROPAGATION")
  }

  test("bridge measures on an INJECTED assignment equal core BridgeMeasure.compute") {
    val a = Seq(31, 32, 33, 34).map(r)
    val b = Seq(41, 42, 43, 44).map(r)
    val be =
      GraphFrames.edges(W, clique(a) ++ clique(b) ++ Seq((r(50), r(31), 1L), (r(50), r(41), 1L)))
    val digest = LabelPropagationParameters(1.0, 10, 2).digest
    def cid(m: Int) = CommunityId
      .of(Collaboration2.key(W), "injected-fixture", digest, ResearcherId.parse(r(m)).toOption.get)
      .value
    val community: Map[String, String] =
      (a.map(_ -> cid(31)) ++ b.map(_ -> cid(41)) ++ Seq(r(50) -> cid(50), r(70) -> cid(70))).toMap
    val assignment = SparkSchemas.rowsToFrame(
      TestSpark.spark,
      community.toSeq.map((n, c) => Row(W, n, c, "CONVERGED", "INJECTED_FIXTURE")),
      StructType(
        Seq("windowKey", "researcherId", "communityId", "communityStatus", "assignmentSource").map(
          StructField(_, StringType)
        )
      )
    )
    val out = Bridges.run(Params.ctx(), assignment, Graph.adjacency(be), complete)
    val got = rows(out).map { x =>
      x.getAs[String]("researcherId") -> (
        x.getAs[Long]("degree"),
        x.getAs[Long]("crossCommunityDegree"),
        x.getAs[Long]("distinctNeighbouringCommunities"),
        Option(x.getAs[java.lang.Double]("participationCoefficient")).map(_.doubleValue),
        x.getAs[String]("participationStatus")
      )
    }.toMap
    assertEquals(got(r(50)), (2L, 2L, 2L, Some(0.5), "DEFINED"))
    assertEquals(got(r(31)), (4L, 1L, 1L, Some(0.375), "DEFINED"))
    assertEquals(got(r(32)), (3L, 0L, 0L, Some(0.0), "DEFINED"))
    assertEquals(got(r(70)), (0L, 0L, 0L, None, "UNDEFINED_ZERO_DEGREE"))
    val neighbours = (clique(a) ++ clique(b) ++ Seq((r(50), r(31), 1L), (r(50), r(41), 1L)))
      .flatMap((x, y, _) => Seq(x -> y, y -> x))
      .groupMap(_._1)(_._2)
    community.keys.foreach { n =>
      val (d, cross, distinct, pc) = BridgeMeasure.compute(
        community(n),
        neighbours.getOrElse(n, Seq.empty).map(m => (community(m), 1L)),
        ParticipationWeighting.UNWEIGHTED_EDGE_COUNT
      )
      val g = got(n)
      assertEquals((g._1, g._2, g._3), (d, cross, distinct), n)
      (g._4, pc) match
        case (Some(x), Some(y)) => assertEqualsDouble(x, y, 1e-12, n)
        case (x, y)             => assertEquals(x, y, n)
    }
    val check = Validation.check(out, Tables.BridgeMeasureT)
    assertEquals(check.rejected, 0L, check.rejectSamples)
  }

  test("HA2: CYCLE_DETECTED and CAP_REACHED windows yield one COMMUNITY_UNCONVERGED row each") {
    val k2n = GraphFrames.nodes(W, Seq(r(1), r(2)))
    val k2e = GraphFrames.edges(W, Seq((r(1), r(2), 1L)))
    val adj = Graph.adjacency(k2e)
    Seq(
      LabelPropagationParameters(0.0, 10, 2) -> (CommunityStatus.CYCLE_DETECTED, 2),
      LabelPropagationParameters(0.0, 5, 1) -> (CommunityStatus.CAP_REACHED, 5)
    ).foreach { case (p, (status, iterations)) =>
      val ctx = Params.ctx(Params.params(windows = Vector(Params.Y2020), community = p))
      val comm = Communities.run(ctx, k2n, k2e, adj, complete)
      assertEquals(comm.outcome(W), Communities.WindowOutcome(status, iterations))
      val detail = LabelPropagation.nonconvergenceDetail(status, iterations, p).get
      assertEquals(
        comm.violations.map(v =>
          (
            v.code,
            v.cause,
            v.windowKey.map(_.value),
            v.scope,
            v.subjectId.map(_.value),
            v.count,
            v.detail
          )
        ),
        Vector(
          (
            IntegrityViolationCode.COMMUNITY_UNCONVERGED,
            IntegrityCause.COMMUNITIES_UNCONVERGED,
            Some(W),
            None,
            None,
            1L,
            detail
          )
        )
      )
      comm.violations.foreach(v => assertEquals(IntegrityViolationV2.validate(v), Vector.empty))
      // the labels are still written with their status, as diagnostics
      val statuses = rows(comm.tables(Tables.CommunityT.name)).map(_.getAs[String]("status")).toSet
      assertEquals(statuses, Set(status.toString))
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
    val converged = Communities.run(
      Params.ctx(Params.params(windows = Vector(Params.Y2020))),
      k2n,
      k2e,
      adj,
      complete
    )
    assertEquals(converged.outcome(W).status, CommunityStatus.CONVERGED)
    assertEquals(converged.violations, Vector.empty)
  }

  test("HA2: a pipeline run with unconverged community windows fails the gate (exit 4)") {
    // self weight 0 and cap 1: every window with an edge changes in update 1 and hits the cap
    val p = LabelPropagationParameters(0.0, 1, 1)
    val ctx = Params.ctx(Params.params(cap = 10, community = p))
    val out = Pipeline.run(ctx, F1.fixture.frames)
    val unconverged =
      out.communities.toVector.filter(_._2.status != CommunityStatus.CONVERGED).sortBy(_._1)
    assert(unconverged.nonEmpty, out.communities)
    val v = out.violations
      .where(col("code") === IntegrityViolationCode.COMMUNITY_UNCONVERGED.toString)
      .collect()
      .toVector
      .map(x =>
        (
          x.getAs[String]("windowKey"),
          Option(x.getAs[String]("subjectId")),
          x.getAs[Long]("count"),
          x.getAs[String]("detail")
        )
      )
      .sortBy(_._1)
    assertEquals(
      v,
      unconverged.map((w, o) =>
        (w, None, 1L, LabelPropagation.nonconvergenceDetail(o.status, o.iterations, p).get)
      )
    )
    val g = RunCollaborationAnalysis.gate(
      Export.violationSummary(out.violations),
      out.reconciliation,
      0
    )
    val n = unconverged.size
    assert(
      g.reasons.contains(s"integrity violation COMMUNITY_UNCONVERGED: $n rows, $n occurrences"),
      g.reasons
    )
    assertEquals(RunCollaborationAnalysis.exitCode(g), 4)
  }
