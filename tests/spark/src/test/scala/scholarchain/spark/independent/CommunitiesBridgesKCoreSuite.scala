package scholarchain.spark.independent

import scala.jdk.CollectionConverters.*

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.types.{LongType, StringType, StructField, StructType}

import scholarchain.core.enums.GraphCompleteness
import scholarchain.core.model.LabelPropagationParameters
import scholarchain.spark.{AnalysisContext, RunCollaborationAnalysis}
import scholarchain.spark.jobs.{Bridges, Communities, Components, KCore}
import scholarchain.spark.jobs.Graph as SparkGraph

import Fixtures.{FResearcher, FWork, Fixture, Params, scId}
import Views.{close, num}

/** SYNTHETIC fixture F3: two K4 cliques A = r1..r4 and B = r5..r8, a bridge x = r9 adjacent to r1,
  * r2, r5, r6, a star with hub h = r10 and leaves r11..r15, and an isolated researcher r16 (a solo
  * work). All edge weights are 1; every work is in 2020. Windows "all known years" 2020-2021 and
  * "y2020" 2020-2020 hold the same graph and are NOT a partition (2021 is uncovered).
  */
object F3:
  def r(n: Int): String = scId(n)
  def wk(n: Int): String = f"dblp:conf/tef3/W$n%02d"
  val All: Oracle.Window = Oracle.Window("all known years", 2020, 2021)
  val Y2020: Oracle.Window = Oracle.Window("y2020", 2020, 2020)
  val windows: Vector[Oracle.Window] = Vector(All, Y2020)

  private val teams: Vector[Vector[Int]] = Vector(
    Vector(1, 2, 3, 4),
    Vector(5, 6, 7, 8),
    Vector(9, 1),
    Vector(9, 2),
    Vector(9, 5),
    Vector(9, 6)
  ) ++ (11 to 15).map(l => Vector(10, l)) :+ Vector(16)

  val fixture: Fixture = Fixture(
    works = teams.zipWithIndex.map { (t, i) =>
      FWork(wk(i + 1), Some(2020), t.map(n => Some(r(n))))
    },
    researchers = (1 to 16).toVector.map(n => FResearcher(r(n))),
    hadoopCap = 10,
    runSeed = 3
  )
  val params: Params = Params(windows, cap = 4, selfWeight = 1.0, communityCap = 20, lookback = 4)

  /** Every edge of the graph (a < b), weight 1. */
  val edges: Vector[(Int, Int)] =
    (for
      t <- teams
      i <- t.indices
      j <- (i + 1) until t.size
    yield (math.min(t(i), t(j)), math.max(t(i), t(j)))).distinct

  val graph: Oracle.OGraph =
    Oracle.OGraph.of((1 to 16).map(r), edges.map((a, b) => (r(a), r(b), 1L)))

class CommunitiesBridgesKCoreSuite extends IndependentSparkSuite:
  import F3.*

  private lazy val run: RunOutput = runAnalysis(fixture, params, "f3", Fixtures.runId(3001L))
  private val Window = "window:valid-year-inclusive-v1:2020-2020"

  private def groups(rows: Vector[Row], key: String): Set[Set[Int]] =
    val byKey = rows.groupBy(x => R.str(x, key)).values
    byKey.map(_.map(x => num(R.str(x, "researcherId"))).toSet).toSet

  test("S3 the end-to-end run passes every gate (exit 0)") {
    assertEquals(run.exitCode, 0, run.gateReasons.mkString("; "))
    assertEquals(run.violations, Vector.empty)
  }

  test("S3 communities (real algorithm) equal the written LPA spec; they are not the components") {
    val expected: Set[Set[Int]] =
      Set(Set(1, 2, 3, 4, 9), Set(5, 6, 7, 8), (10 to 15).toSet, Set(16))
    val lpa = Oracle.labelPropagation(graph, 1.0, 20, 4)
    assertEquals((lpa.status, lpa.iterations), ("CONVERGED", 2))
    assertEquals(lpa.communities.map(_.map(num).toSet), expected)
    windows.foreach { w =>
      val membership = run.windowRows("community_membership", w.key)
      assertEquals(membership.size, 16)
      assertEquals(groups(membership, "communityId"), expected)
      membership.foreach { x =>
        assertEquals(R.str(x, "status"), "CONVERGED")
        assertEquals(R.str(x, "assignmentSource"), "LABEL_PROPAGATION")
      }
      val components = groups(run.windowRows("component_membership", w.key), "componentId")
      assertEquals(components, Set((1 to 9).toSet, (10 to 15).toSet, Set(16)))
      assertNotEquals(components, expected)
    }
  }

  test("S3 community table: size, minimum member, internal edges, status, iterations") {
    windows.foreach { w =>
      val got = run.windowRows("community", w.key).map { x =>
        num(R.str(x, "minimumMember")) -> (
          R.lng(x, "size"),
          R.lng(x, "internalEdgeCount"),
          R.lng(x, "internalWeight"),
          R.str(x, "status"),
          R.lng(x, "iterations")
        )
      }
      val expected = Map(
        1 -> (5L, 8L, 8L, "CONVERGED", 2L),
        5 -> (4L, 6L, 6L, "CONVERGED", 2L),
        10 -> (6L, 5L, 5L, "CONVERGED", 2L),
        16 -> (1L, 0L, 0L, "CONVERGED", 2L)
      )
      assertEquals(got.toMap, expected)
      val cross = run.windowRows("cross_community_edge", w.key).map { x =>
        (num(R.str(x, "researcherA")), num(R.str(x, "researcherB")))
      }
      assertEquals(cross.sorted, Vector((5, 9), (6, 9)))
    }
  }

  // ---------------------------------------------------------------- direct public-API calls

  private val NodeSchema =
    StructType(Seq(StructField("windowKey", StringType), StructField("researcherId", StringType)))
  private val EdgeSchema = StructType(
    Seq(
      StructField("windowKey", StringType),
      StructField("researcherA", StringType),
      StructField("researcherB", StringType),
      StructField("edgeId", StringType),
      StructField("weight", LongType)
    )
  )

  /** (nodes, adjacency) frames of a graph given by researcher numbers, for one window. */
  private def frames(nodes: Seq[Int], es: Seq[(Int, Int)]): (DataFrame, DataFrame) =
    val n = spark.createDataFrame(nodes.map(v => Row(Window, r(v))).asJava, NodeSchema)
    val e = spark.createDataFrame(
      es.map((a, b) => Row(Window, r(a), r(b), s"te-edge:$a-$b", 1L)).asJava,
      EdgeSchema
    )
    (n, SparkGraph.adjacency(e))

  private def labelsOf(df: DataFrame, value: String): Map[Int, Int] =
    df.collect().toVector.map(x => num(R.str(x, "researcherId")) -> num(R.str(x, value))).toMap

  test("S3 LPA termination on K2: CONVERGED, CYCLE_DETECTED and CAP_REACHED as specified") {
    val (n, adj) = frames(Vector(1, 2), Vector((1, 2)))
    val k2 = Oracle.OGraph.of(Vector(r(1), r(2)), Vector((r(1), r(2), 1L)))
    // (self weight, cap, lookback) -> (status, iterations, labels)
    val cases = Vector(
      (1.0, 10, 2) -> ("CONVERGED", 2, Map(1 -> 1, 2 -> 1)),
      (0.0, 10, 2) -> ("CYCLE_DETECTED", 2, Map(1 -> 1, 2 -> 2)),
      (0.0, 2, 1) -> ("CAP_REACHED", 2, Map(1 -> 1, 2 -> 2)),
      (0.0, 3, 1) -> ("CAP_REACHED", 3, Map(1 -> 2, 2 -> 1))
    )
    cases.foreach { (p, want) =>
      val (selfWeight, cap, lookback) = p
      val o = Oracle.labelPropagation(k2, selfWeight, cap, lookback)
      assertEquals((o.status, o.iterations, o.labels.map((k, v) => num(k) -> num(v))), want)
      val (labels, outcome) =
        Communities.propagate(n, adj, LabelPropagationParameters(selfWeight, cap, lookback), 4)
      val got = outcome(Window)
      assertEquals((got.status.toString, got.iterations, labelsOf(labels, "label")), want, p)
    }
  }

  test("S3 LPA on the star with self weight 0 oscillates and is detected as a cycle at 3") {
    val star = (10 to 15).toVector
    val es = (11 to 15).map(l => (10, l))
    val (n, adj) = frames(star, es)
    val g = Oracle.OGraph.of(star.map(r), es.map((a, b) => (r(a), r(b), 1L)))
    val o = Oracle.labelPropagation(g, 0.0, 20, 2)
    val want = ("CYCLE_DETECTED", 3, (Map(10 -> 11) ++ (11 to 15).map(_ -> 10)))
    assertEquals((o.status, o.iterations, o.labels.map((k, v) => num(k) -> num(v))), want)
    val (labels, outcome) =
      Communities.propagate(n, adj, LabelPropagationParameters(0.0, 20, 2), 4)
    assertEquals(
      (outcome(Window).status.toString, outcome(Window).iterations, labelsOf(labels, "label")),
      want
    )
  }

  private def context(kcoreCap: Int): AnalysisContext =
    val args = Vector(
      "--ingest-run" -> "unused",
      "--derive-run" -> "unused",
      "--er-researcher-run" -> "unused",
      "--er-work-run" -> "unused",
      "--out" -> "unused",
      "--code-revision" -> "0" * 40,
      "--tree-state" -> "unknown",
      "--windows" -> "all known years=2020-2020",
      "--max-pair-expansion-team-size" -> "4",
      "--representative-work-limit" -> "2",
      "--maximum-team-representative-limit" -> "2",
      "--component-iteration-cap" -> "30",
      "--kcore-iteration-cap" -> kcoreCap.toString,
      "--community-self-weight" -> "1.0",
      "--community-iteration-cap" -> "20",
      "--community-cycle-lookback" -> "4",
      "--path-max-depth" -> "4",
      "--path-sample-size" -> "10",
      "--path-sample-seed" -> "1",
      "--effective-diameter-percentile" -> "0.9",
      "--exact-path-max-scope-size" -> "100",
      "--data-scope" -> "SYNTHETIC_FIXTURE",
      "--scratch-candidate" -> "true"
    ).flatMap((k, v) => Vector(k, v))
    RunCollaborationAnalysis.parseArgs(args) match
      case Right(a) =>
        AnalysisContext(
          Fixtures.runId(9001L),
          Vector(Fixtures.runId(9002L)),
          a.params,
          10,
          4,
          a.exactPathMaxScopeSize,
          Vector.empty
        )
      case Left(errs) => fail(errs.mkString("; "))

  test("S4 bridge measures with an INJECTED community assignment (independent of LPA)") {
    val (_, adj) = frames(1 to 16, edges)
    val injected = Map(
      "A" -> Vector(1, 2, 3, 4),
      "X" -> Vector(9),
      "B" -> Vector(5, 6, 7, 8),
      "S" -> Vector(10, 11, 12),
      "T" -> Vector(13, 14, 15),
      "I" -> Vector(16)
    )
    val community = for
      (c, ms) <- injected.toVector
      m <- ms
    yield m -> s"te-community:$c"
    val schema = StructType(
      Vector("windowKey", "researcherId", "communityId", "communityStatus", "assignmentSource")
        .map(StructField(_, StringType))
    )
    val assignment = spark.createDataFrame(
      community.map((m, c) => Row(Window, r(m), c, "CONVERGED", "INJECTED_FIXTURE")).asJava,
      schema
    )
    val out = Bridges
      .run(context(30), assignment, adj, Map(Window -> GraphCompleteness.COMPLETE))
      .drop("provenance")
      .collect()
      .toVector
    val got = out.map { x =>
      num(R.str(x, "researcherId")) -> (
        R.lng(x, "degree"),
        R.lng(x, "crossCommunityDegree"),
        R.lng(x, "distinctNeighbouringCommunities"),
        R.optDbl(x, "participationCoefficient"),
        R.str(x, "participationStatus")
      )
    }.toMap
    def d(deg: Long, cross: Long, distinct: Long, p: Double) =
      (deg, cross, distinct, Some(p), "DEFINED")
    val expected = Map(
      9 -> d(4, 4, 2, 0.5),
      1 -> d(4, 1, 1, 0.375),
      2 -> d(4, 1, 1, 0.375),
      3 -> d(3, 0, 0, 0.0),
      4 -> d(3, 0, 0, 0.0),
      5 -> d(4, 1, 1, 0.375),
      6 -> d(4, 1, 1, 0.375),
      7 -> d(3, 0, 0, 0.0),
      8 -> d(3, 0, 0, 0.0),
      10 -> d(5, 3, 1, 0.48),
      11 -> d(1, 0, 0, 0.0),
      12 -> d(1, 0, 0, 0.0),
      13 -> d(1, 1, 1, 0.0),
      14 -> d(1, 1, 1, 0.0),
      15 -> d(1, 1, 1, 0.0),
      16 -> (0L, 0L, 0L, None, "UNDEFINED_ZERO_DEGREE")
    )
    assertEquals(got.keySet, expected.keySet)
    expected.foreach { (k, want) =>
      val g = got(k)
      assertEquals((g._1, g._2, g._3, g._5), (want._1, want._2, want._3, want._5), k)
      assert(Views.closeOpt(g._4, want._4), s"$k participation ${g._4} != ${want._4}")
    }
    out.foreach { x =>
      assertEquals(R.str(x, "assignmentSource"), "INJECTED_FIXTURE")
      assertEquals(R.str(x, "weighting"), "UNWEIGHTED_EDGE_COUNT")
    }
    // the oracle agrees with the hand-computed values
    val o = Oracle.bridges(graph, community.map((m, c) => r(m) -> c).toMap)
    expected.foreach { (k, want) =>
      val b = o(r(k))
      val counts = (b.degree.toLong, b.cross.toLong, b.distinctCommunities.toLong)
      assertEquals(counts, (want._1, want._2, want._3))
      assert(Views.closeOpt(b.participation, want._4))
    }
  }

  test("S4 bridge measures of the end-to-end LPA communities (no betweenness column)") {
    val lpa = Oracle.labelPropagation(graph, 1.0, 20, 4)
    val o = Oracle.bridges(graph, lpa.labels)
    assert(close(o(r(9)).participation.get, 0.5))
    assert(close(o(r(5)).participation.get, 0.375))
    windows.foreach { w =>
      val rows = run.windowRows("bridge_measure", w.key)
      assertEquals(rows.size, 16)
      rows.foreach { x =>
        val b = o(R.str(x, "researcherId"))
        assertEquals(R.lng(x, "degree"), b.degree.toLong)
        assertEquals(R.lng(x, "crossCommunityDegree"), b.cross.toLong)
        assertEquals(R.lng(x, "distinctNeighbouringCommunities"), b.distinctCommunities.toLong)
        assert(Views.closeOpt(R.optDbl(x, "participationCoefficient"), b.participation), x.toString)
        val status = if b.degree == 0 then "UNDEFINED_ZERO_DEGREE" else "DEFINED"
        assertEquals(R.str(x, "participationStatus"), status)
        assertEquals(R.str(x, "assignmentSource"), "LABEL_PROPAGATION")
      }
      assert(!rows.head.schema.fieldNames.exists(_.toLowerCase.contains("betweenness")))
    }
  }

  test("S5 k-core: exact coreness on convergence (two K4 + bridge + star + isolated)") {
    val expected: Map[Int, (Long, Long)] = // researcher -> (coreness, degree)
      Map(1 -> (3L, 4L), 2 -> (3L, 4L), 3 -> (3L, 3L), 4 -> (3L, 3L)) ++
        Map(5 -> (3L, 4L), 6 -> (3L, 4L), 7 -> (3L, 3L), 8 -> (3L, 3L), 9 -> (3L, 4L)) ++
        Map(10 -> (1L, 5L), 16 -> (0L, 0L)) ++ (11 to 15).map(_ -> (1L, 1L))
    val peel = Oracle.coreness(graph)
    assertEquals(peel.map((k, v) => num(k) -> v.toLong), expected.map((k, v) => k -> v._1))
    val sim = Oracle.kcoreIterations(graph, 30)
    assertEquals((sim.converged, sim.iterations), (true, 3))
    assertEquals(sim.values, peel)
    windows.foreach { w =>
      val rows = run.windowRows("k_core", w.key)
      val got = rows.map { x =>
        num(R.str(x, "researcherId")) -> (R.lng(x, "coreness"), R.lng(x, "degree"))
      }
      assertEquals(got.toMap, expected)
      rows.foreach { x =>
        assertEquals(R.str(x, "status"), "CONVERGED")
        assertEquals(R.lng(x, "iterations"), 3L)
        assertEquals(R.optLng(x, "corenessUpperBound"), None)
        assert(R.lng(x, "coreness") <= R.lng(x, "degree"))
      }
    }
  }

  test("S5 k-core at the cap: UNCONVERGED, no exact coreness, only upper bounds") {
    val (n, adj) = frames(1 to 16, edges)
    val (core1, status1) = KCore.iterate(n, adj, 1, 4)
    assertEquals((status1(Window).converged, status1(Window).iterations), (false, 1))
    val after1 = labelsOfInt(core1)
    val sim1 = Oracle.kcoreIterations(graph, 1)
    assertEquals(after1, sim1.values.map((k, v) => num(k) -> v))
    assertEquals(after1(9), 4, "after one update x still has its degree, an upper bound of 3")
    val exact = Oracle.coreness(graph)
    after1.foreach((k, v) => assert(v >= exact(r(k)), s"$k: $v < coreness ${exact(r(k))}"))
    val result = KCore.run(context(2), n, adj, Map(Window -> GraphCompleteness.COMPLETE))
    val table = result.table.drop("provenance").collect().toVector
    assertEquals(table.size, 16)
    table.foreach { x =>
      assertEquals(R.str(x, "status"), "UNCONVERGED")
      assertEquals(R.optLng(x, "coreness"), None, "never published as exact")
      val bound = R.lng(x, "corenessUpperBound")
      assert(bound >= exact(R.str(x, "researcherId")).toLong)
    }
    assertEquals(result.violations.map(_.code.toString), Vector("UNCONVERGED_OUTPUT"))
  }

  private def labelsOfInt(df: DataFrame): Map[Int, Int] =
    df.collect().toVector.map(x => num(R.str(x, "researcherId")) -> R.lng(x, "core").toInt).toMap

  test("S5 components at the cap: UNCONVERGED; labels are not components") {
    val (n, adj) = frames(1 to 16, edges)
    val (labels, status) = Components.propagate(n, adj, 2, 4)
    assertEquals((status(Window).converged, status(Window).iterations), (false, 2))
    val got = labelsOf(labels, "label")
    val sim = Oracle.minLabelIterations(graph, 2)
    assertEquals(got, sim.values.map((k, v) => num(k) -> num(v)))
    assertEquals(got(7), 5, "b3 has not received the component minimum r1 after 2 iterations")
    val full = Oracle.minLabelIterations(graph, 30)
    assertEquals((full.converged, full.iterations), (true, 4))
  }

  test("S6 additivity is not asserted when the windows are not a partition") {
    assertEquals(run.counter("additivityPartitionChecked"), Vector(0L))
    assert(!run.violations.exists(_._1 == "WINDOW_POPULATION_MISMATCH"))
  }

  test("S2 a DISCONNECTED window scope: exact over reachable pairs, no exact diameter") {
    // 16 researchers in 3 components ({r1..r9}, star {r10..r15}, {r16}); every scope is EXACT
    val comp = Oracle.components(graph)
    assertEquals(comp.values.toSet.size, 3)
    val all = Oracle.pathStats(graph, graph.nodes, 0.9)
    assertEquals((all.reachablePairs, all.maxObserved), (102L, Some(4))) // 9*8 + 6*5 pairs
    windows.foreach { w =>
      val minOf = run
        .windowRows("component_summary", w.key)
        .map(x => R.str(x, "componentId") -> num(R.str(x, "minimumMember")))
        .toMap
      val stats = run.windowRows("path_statistics", w.key)
      val byScope = stats.map(x => R.optStr(x, "componentId").map(minOf) -> x).toMap
      assertEquals(byScope.keySet, Set(None, Some(1), Some(10)), "the singleton has no scope")
      val ws = byScope(None)
      assertEquals(R.str(ws, "method"), "EXACT_ALL_SOURCES")
      assertEquals(R.lng(ws, "scopeSize"), 16L)
      assertEquals(R.lng(ws, "sampleSize"), 16L)
      assertEquals(R.optLng(ws, "scopeComponentCount"), Some(3L))
      assertEquals(R.lng(ws, "reachablePairs"), 102L)
      assert(Views.closeOpt(R.optDbl(ws, "averageDistance"), all.average))
      assert(Views.closeOpt(R.optDbl(ws, "effectiveDiameter"), all.effective))
      assertEquals(R.optLng(ws, "maxObservedDistance"), Some(4L))
      assertEquals(R.optLng(ws, "exactDiameter"), None, "a disconnected scope has no diameter")
      // single components: exact diameter 4 (a3 -> a1 -> x -> b1 -> b3) and 2 (leaf-hub-leaf)
      Vector(1 -> (9L, 4L), 10 -> (6L, 2L)).foreach { (min, want) =>
        val x = byScope(Some(min))
        assertEquals(R.str(x, "method"), "EXACT_ALL_SOURCES")
        assertEquals(R.lng(x, "scopeSize"), want._1)
        assertEquals(R.optLng(x, "scopeComponentCount"), Some(1L))
        assertEquals(R.optLng(x, "exactDiameter"), Some(want._2))
        assertEquals(R.optLng(x, "maxObservedDistance"), Some(want._2))
      }
    }
  }
