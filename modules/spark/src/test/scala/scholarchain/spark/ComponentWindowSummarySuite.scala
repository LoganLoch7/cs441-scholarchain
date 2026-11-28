package scholarchain.spark

import org.apache.spark.sql.functions.col

import scholarchain.core.enums.{ConvergenceStatus, GraphCompleteness}
import scholarchain.core.model.{ComponentWindowSummary, PartitionComparison}
import scholarchain.spark.Ids.r
import scholarchain.spark.jobs.{Components, Graph}
import scholarchain.spark.output.{Tables, Validation}

/** repair-01 job 4: per-window largest-component fraction, singleton count, component count,
  * largest size and ties (core component-window-summary-v1), as a table, stage counters and
  * run-summary fields. Hand-computed graphs plus the F1 pipeline (values cross-checked against the
  * coverage figures of CollaborationSuite: researcherCount A 7, B 3; edges A 5, B 2, C 3).
  */
class ComponentWindowSummarySuite extends SparkSuite:
  private val W = Params.Y2020.windowKey.value
  private val complete = Map(W -> GraphCompleteness.COMPLETE)

  private def ctx(componentCap: Int) =
    Params.ctx(Params.params(windows = Vector(Params.Y2020), componentCap = componentCap))

  /** (n, k, L, t, s, fraction) of the single window of a graph. */
  private def summarize(
      ids: Seq[String],
      es: Seq[(String, String, Long)],
      componentCap: Int = 10
  ): ComponentWindowSummary =
    val nodes = GraphFrames.nodes(W, ids)
    val edges = GraphFrames.edges(W, es)
    val c = Components.run(ctx(componentCap), nodes, edges, Graph.adjacency(edges), complete)
    val table = c.tables(Tables.ComponentWindowSummaryT.name)
    val check = Validation.check(table, Tables.ComponentWindowSummaryT)
    assertEquals(check.rejected, 0L, check.rejectSamples)
    assertEquals(table.count(), 1L)
    assertEquals(c.windowSummaries.size, 1)
    c.windowSummaries.head

  private def frac(n: Long, d: Long): Double = PartitionComparison.fraction(n, d)

  private def values(s: ComponentWindowSummary) =
    (
      s.researcherCount,
      s.componentCount,
      s.largestComponentSize,
      s.largestComponentCount,
      s.singletonResearcherCount,
      s.largestComponentFraction
    )

  test("G1: path of 6, edge r7-r8, isolated r9 -> 9 / 3 / 6 / 1 / 1 / 6/9") {
    val s = summarize(
      (1 to 9).map(r),
      Seq(
        (r(1), r(2), 1L),
        (r(2), r(3), 1L),
        (r(3), r(4), 1L),
        (r(4), r(5), 1L),
        (r(5), r(6), 1L),
        (r(7), r(8), 1L)
      )
    )
    assertEquals(values(s), (9L, Some(3L), Some(6L), Some(1L), Some(1L), Some(frac(6, 9))))
    assert(math.abs(s.largestComponentFraction.get - 0.6666666666666666) < 1e-15)
    assertEquals(s.componentStatus, ConvergenceStatus.CONVERGED)
    assertEquals(s.graphCompleteness, GraphCompleteness.COMPLETE)
    assertEquals(s.algorithmVersion, Versions.ComponentAlgorithm)
    assertEquals(ComponentWindowSummary.validate(s), Vector.empty)
    // the core oracle over the component sizes agrees
    val oracle = ComponentWindowSummary.counts(Seq(6L, 2L, 1L)).toOption.get
    assertEquals(
      (oracle.researcherCount, oracle.componentCount, oracle.largestComponentSize),
      (9L, 3L, 6L)
    )
    assertEquals(s.largestComponentFraction, Some(oracle.largestComponentFraction))
  }

  test("a 4-cycle is one component: 4 / 1 / 4 / 1 / 0 / 1.0") {
    val ids = (1 to 4).map(r)
    val s = summarize(
      ids,
      Seq((r(1), r(2), 1L), (r(2), r(3), 1L), (r(3), r(4), 1L), (r(4), r(1), 1L))
    )
    assertEquals(values(s), (4L, Some(1L), Some(4L), Some(1L), Some(0L), Some(1.0)))
  }

  test("ties: a-b, c-d, e -> 5 / 3 / 2 / 2 / 1 / 0.4") {
    val s = summarize((1 to 5).map(r), Seq((r(1), r(2), 1L), (r(3), r(4), 1L)))
    assertEquals(values(s), (5L, Some(3L), Some(2L), Some(2L), Some(1L), Some(0.4)))
  }

  test("unconverged (componentCap = 1): researcherCount only, no structure value, no counter") {
    val s = summarize((1 to 3).map(r), Seq((r(1), r(2), 1L), (r(2), r(3), 1L)), componentCap = 1)
    assertEquals(s.componentStatus, ConvergenceStatus.UNCONVERGED)
    assertEquals(values(s), (3L, None, None, None, None, None))
    assertEquals(Components.windowCounters(Vector(s)), Vector.empty)
  }

  test("F1 pipeline: table rows and spark.components stage counters per window") {
    val c = Params.ctx() // windows all known years 2020-2021, 2020, 2021; cap 4
    val out = Pipeline.run(c, F1.fixture.frames)
    val A = Params.AllKnown.windowKey.value
    val B = Params.Y2020.windowKey.value
    val C = Params.Y2021.windowKey.value
    val rows = out
      .tables(Tables.ComponentWindowSummaryT.name)
      .collect()
      .toVector
      .map { x =>
        def l(n: String) = Option(x.getAs[java.lang.Long](n)).map(_.longValue)
        x.getAs[String]("windowKey") -> (
          x.getAs[Long]("researcherCount"),
          l("componentCount"),
          l("largestComponentSize"),
          l("largestComponentCount"),
          l("singletonResearcherCount"),
          Option(x.getAs[java.lang.Double]("largestComponentFraction")).map(_.doubleValue),
          x.getAs[String]("componentStatus"),
          x.getAs[String]("graphCompleteness")
        )
      }
      .toMap
    // A: {R1,R2,R3,R4,R7} + R5 + R6 (R5, R6 only on the capped work W4)
    assertEquals(
      rows(A),
      (
        7L,
        Some(3L),
        Some(5L),
        Some(1L),
        Some(2L),
        Some(frac(5, 7)),
        "CONVERGED",
        "INCOMPLETE_EXPANSION_CAP"
      )
    )
    // B (2020): R1-R2, R2-R7 -> one component of 3
    assertEquals(
      rows(B),
      (3L, Some(1L), Some(3L), Some(1L), Some(0L), Some(1.0), "CONVERGED", "COMPLETE")
    )
    // C (2021): {R1,R3,R4} + R2 + R5 + R6
    assertEquals(
      rows(C),
      (
        6L,
        Some(4L),
        Some(3L),
        Some(1L),
        Some(3L),
        Some(0.5),
        "CONVERGED",
        "INCOMPLETE_EXPANSION_CAP"
      )
    )
    // researcherCount equals the coverage researcherCount of the window
    out.coverage.foreach(cv => assertEquals(rows(cv.windowKey.value)._1, cv.researcherCount))
    val counters = out.stageCounts
      .filter(sc => sc.stage == Steps.Components && sc.counter != "iterations")
      .map(sc => (sc.counter, sc.windowKey.map(_.value).getOrElse(""), sc.value))
      .toSet
    assertEquals(
      counters,
      Set(
        ("componentResearchers", A, 7L),
        ("componentCount", A, 3L),
        ("largestComponentSize", A, 5L),
        ("largestComponentCount", A, 1L),
        ("singletonResearchers", A, 2L),
        ("componentResearchers", B, 3L),
        ("componentCount", B, 1L),
        ("largestComponentSize", B, 3L),
        ("largestComponentCount", B, 1L),
        ("singletonResearchers", B, 0L),
        ("componentResearchers", C, 6L),
        ("componentCount", C, 4L),
        ("largestComponentSize", C, 3L),
        ("largestComponentCount", C, 1L),
        ("singletonResearchers", C, 3L)
      )
    )
    assertEquals(out.componentWindows.map(_.windowKey.value), Vector(A, B, C).sorted)
    val check = Validation.check(
      out.tables(Tables.ComponentWindowSummaryT.name),
      Tables.ComponentWindowSummaryT
    )
    assertEquals(check.rejected, 0L, check.rejectSamples)
    // one row per window, windowed table
    assert(Tables.ComponentWindowSummaryT.windowed)
    assertEquals(
      out.tables(Tables.ComponentWindowSummaryT.name).where(col("windowKey") === A).count(),
      1L
    )
  }
