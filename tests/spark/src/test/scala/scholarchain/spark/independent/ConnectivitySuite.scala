package scholarchain.spark.independent

import Fixtures.{FResearcher, FWork, Fixture, Params, scId}
import Views.{close, closeOpt, num}

/** SYNTHETIC fixture F2 (connectivity and paths), all works in 2020, one window.
  *
  * Component A: diamond r1-r2, r1-r3, r2-r4, r3-r4 plus tail r4-r5; component B: r6-r7; r8 is a
  * singleton (a solo work). Path max depth 2, path sample size 3 (seed 42), exact all-sources
  * statistics only for scopes of at most 5 researchers, effective-diameter percentile 0.9.
  */
object F2:
  def r(n: Int): String = scId(n)
  def wk(n: Int): String = f"dblp:conf/tef2/W$n%02d"
  val All: Oracle.Window = Oracle.Window("all known years", 2020, 2020)

  private val pairs = Vector((1, 2), (1, 3), (2, 4), (3, 4), (4, 5), (6, 7))
  val fixture: Fixture = Fixture(
    works = pairs.zipWithIndex.map { case ((a, b), i) =>
      FWork(wk(i + 1), Some(2020), Vector(Some(r(a)), Some(r(b))))
    } :+ FWork(wk(7), Some(2020), Vector(Some(r(8)))),
    researchers = (1 to 8).toVector.map(n => FResearcher(r(n))),
    hadoopCap = 10,
    runSeed = 2
  )

  /** (source, target): r99 is not in the window graph (skipped and counted). */
  val pathPairs: Vector[(Int, Int)] =
    Vector((1, 4), (2, 3), (5, 2), (1, 5), (1, 7), (8, 1), (1, 99))
  val params: Params = Params(
    Vector(All),
    cap = 3,
    maxDepth = 2,
    sampleSize = 3,
    seed = 42L,
    percentile = 0.9,
    exactMax = 5,
    pathPairs = pathPairs.map((s, t) => (r(s), r(t)))
  )

class ConnectivitySuite extends IndependentSparkSuite:
  import F2.*

  private lazy val run: RunOutput = runAnalysis(fixture, params, "f2", Fixtures.runId(2001L))
  private lazy val o: Oracle.WindowOutcome = Oracle.window(fixture.oracleWorks, All, 3)

  test("S2 the run passes every gate (exit 0, no integrity violation)") {
    assertEquals(run.exitCode, 0, run.gateReasons.mkString("; "))
    assertEquals(run.violations, Vector.empty)
  }

  test("S2 components: sizes {5, 2, 1}, singleton, largest fraction 0.625, minimum-member IDs") {
    val summary = run.rows("component_summary")
    val got = summary.map { x =>
      num(R.str(x, "minimumMember")) -> (R.lng(x, "size"), R.lng(x, "edgeCount"))
    }
    assertEquals(got.toMap, Map(1 -> (5L, 5L), 6 -> (2L, 1L), 8 -> (1L, 0L)))
    summary.foreach { x =>
      assertEquals(R.str(x, "status"), "CONVERGED")
      assertEquals(R.lng(x, "iterations"), 4L, "ecc(r1) = 3, so the 4th iteration changes nothing")
    }
    val sizes = summary.map(x => R.lng(x, "size"))
    assertEquals(sizes.count(_ == 1L), 1)
    assert(close(sizes.max.toDouble / sizes.sum.toDouble, 0.625))
    // membership agrees with union-find (component = minimum member)
    val comp = Oracle.components(o.graph)
    val idToMin = summary.map(x => R.str(x, "componentId") -> R.str(x, "minimumMember")).toMap
    val membership = run.rows("component_membership")
    assertEquals(membership.size, 8)
    membership.foreach { x =>
      assertEquals(idToMin(R.str(x, "componentId")), comp(R.str(x, "researcherId")))
    }
    val sim = Oracle.minLabelIterations(o.graph, 30)
    assertEquals((sim.converged, sim.iterations), (true, 4))
  }

  test(
    "S2 path evidence: FOUND / NOT_WITHIN_BOUND / DIFFERENT_COMPONENT with the min-parent rule"
  ) {
    val edgeIds = run
      .rows("coauthored_with")
      .map(e => (R.str(e, "researcherA"), R.str(e, "researcherB")) -> R.str(e, "edgeId"))
      .toMap
    val got = run.rows("path_evidence").map { x =>
      (num(R.str(x, "sourceResearcherId")), num(R.str(x, "targetResearcherId"))) -> (
        R.str(x, "status"),
        R.optLng(x, "distance"),
        R.strs(x, "researcherPath").map(num),
        R.strs(x, "edgePath")
      )
    }
    def edgesOf(path: Vector[Int]): Vector[String] =
      path.zip(path.drop(1)).map((a, b) => edgeIds((r(math.min(a, b)), r(math.max(a, b)))))
    def found(path: Int*) =
      ("FOUND", Some((path.size - 1).toLong), path.toVector, edgesOf(path.toVector))
    val expected: Map[(Int, Int), (String, Option[Long], Vector[Int], Vector[String])] = Map(
      (1, 4) -> found(1, 2, 4),
      (2, 3) -> found(2, 1, 3),
      (5, 2) -> found(5, 4, 2),
      (1, 5) -> ("NOT_WITHIN_BOUND", None, Vector.empty, Vector.empty),
      (1, 7) -> ("DIFFERENT_COMPONENT", None, Vector.empty, Vector.empty),
      (8, 1) -> ("DIFFERENT_COMPONENT", None, Vector.empty, Vector.empty)
    )
    assertEquals(got.toMap, expected)
    // the oracle (written tie rule) agrees
    val comp = Oracle.components(o.graph)
    expected.keys.foreach { (s, t) =>
      val p = Oracle.pathEvidence(o.graph, comp, true, r(s), r(t), 2)
      assertEquals(p.status, expected((s, t))._1)
      assertEquals(p.path.map(num), expected((s, t))._3)
    }
    assertEquals(run.counter("pathQueriesSkippedNotInWindowGraph"), Vector(1L))
    assertEquals(run.counter("pathsFound"), Vector(3L))
    run.rows("path_evidence").foreach(x => assertEquals(R.lng(x, "maxDepth"), 2L))
  }

  test("S2 exact all-sources statistics only for small converged scopes; sampled rows have none") {
    val stats = run.rows("path_statistics")
    val minOf = run
      .rows("component_summary")
      .map(x => R.str(x, "componentId") -> num(R.str(x, "minimumMember")))
      .toMap
    val byScope = stats.map(x => R.optStr(x, "componentId").map(minOf) -> x).toMap
    assertEquals(byScope.keySet, Set(None, Some(1), Some(6)), "singletons get no scope")
    // component A (5 researchers): EXACT_ALL_SOURCES over 20 ordered pairs
    val a = byScope(Some(1))
    assertEquals(R.str(a, "method"), "EXACT_ALL_SOURCES")
    assertEquals(R.lng(a, "scopeSize"), 5L)
    assertEquals(R.lng(a, "sampleSize"), 5L)
    assertEquals(R.optLng(a, "sampleSeed"), None)
    assertEquals(R.lng(a, "reachablePairs"), 20L)
    assert(close(R.dbl(a, "averageDistance"), 1.6))
    assert(close(R.dbl(a, "effectiveDiameter"), 2.0))
    assertEquals(R.lng(a, "maxObservedDistance"), 3L)
    assertEquals(R.optLng(a, "exactDiameter"), Some(3L))
    assertEquals(R.optLng(a, "scopeComponentCount"), Some(1L))
    // component B (2 researchers)
    val b = byScope(Some(6))
    assertEquals(R.str(b, "method"), "EXACT_ALL_SOURCES")
    assertEquals(R.lng(b, "reachablePairs"), 2L)
    assertEquals(R.optLng(b, "exactDiameter"), Some(1L))
    assertEquals(R.optLng(b, "scopeComponentCount"), Some(1L))
    // whole window (8 > 5 researchers, 3 components {1..5}, {6, 7}, {8}): SAMPLED_SOURCES with 3
    // sources; a window scope never carries an exact diameter
    val w = byScope(None)
    assertEquals(R.str(w, "method"), "SAMPLED_SOURCES")
    assertEquals(R.lng(w, "scopeSize"), 8L)
    assertEquals(R.lng(w, "sampleSize"), 3L)
    assertEquals(R.optLng(w, "sampleSeed"), Some(42L))
    assertEquals(R.optLng(w, "exactDiameter"), None)
    assertEquals(R.optLng(w, "scopeComponentCount"), Some(3L))
    assertEquals(Oracle.components(o.graph).values.toSet.size, 3)
    stats.foreach { x =>
      assert(close(R.dbl(x, "effectiveDiameterPercentile"), 0.9))
      if R.str(x, "method") == "SAMPLED_SOURCES" then
        assertEquals(R.optLng(x, "exactDiameter"), None)
    }
    // the sampled statistics are exactly those of SOME 3-subset of the window's researchers, and
    // the maximum observed distance is a lower bound of the exact diameter (3)
    val g = o.graph
    val observed = (
      R.lng(w, "reachablePairs"),
      R.optDbl(w, "averageDistance"),
      R.optDbl(w, "effectiveDiameter"),
      R.optLng(w, "maxObservedDistance").map(_.toInt)
    )
    val candidates = g.nodes.combinations(3).map(s => Oracle.pathStats(g, s, 0.9)).toVector
    val matching = candidates.filter { c =>
      c.reachablePairs == observed._1 && closeOpt(c.average, observed._2) &&
      closeOpt(c.effective, observed._3) && c.maxObserved == observed._4
    }
    assert(matching.nonEmpty, s"no 3-source sample yields $observed")
    assert(observed._4.forall(_ <= 3))
    // the oracle's exact statistics of the two components equal the published exact rows
    val comp = Oracle.components(g)
    val exactA = Oracle.pathStats(g, g.nodes.filter(comp(_) == r(1)), 0.9)
    assertEquals(exactA, Oracle.PathStats(20L, Some(1.6), Some(2.0), Some(3)))
  }

  test("S6 no additivity assertion without a partition") {
    assertEquals(run.counter("additivityPartitionChecked"), Vector(0L))
  }
