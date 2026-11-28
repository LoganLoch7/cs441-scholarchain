package scholarchain.spark.independent

import scala.jdk.CollectionConverters.*

import org.apache.spark.scheduler.{SparkListener, SparkListenerTaskEnd}
import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.{col, count, count_distinct, lit}
import org.apache.spark.sql.types.{LongType, StringType, StructField, StructType}

/** Task result sizes seen during one run (test-engineer's own listener; the module-local metrics
  * listener is NOT used for this bound).
  */
final class ResultSizeListener extends SparkListener:
  @volatile private var last = System.nanoTime()
  private var maxResult = 0L
  private var tasks = 0L

  override def onTaskEnd(e: SparkListenerTaskEnd): Unit = synchronized {
    last = System.nanoTime()
    tasks += 1
    Option(e.taskMetrics).foreach(m => maxResult = math.max(maxResult, m.resultSize))
  }

  def maxTaskResultBytes: Long = synchronized(maxResult)
  def taskCount: Long = synchronized(tasks)

  /** Waits (bounded) until no task event arrived for 300 ms (the listener bus is asynchronous). */
  def awaitQuiet(): Unit =
    val deadline = System.nanoTime() + 10000000000L
    while System.nanoTime() < deadline && System.nanoTime() - last < 300000000L do Thread.sleep(50L)

/** Plan A6: a bounded LARGER SYNTHETIC case (2000 planted 6-cliques of weight 2, 1000 weight-1
  * bridges; 12 000 researchers, 5 000 works, 31 000 COAUTHORED_WITH edges) that converges and
  * exports, plus failure paths. Driver memory: local[2], spark.driver.maxResultSize = 1m (the
  * shared session), heap as configured for the forked test JVM (D8).
  *
  * Every expected property is computed by test-engineer's oracles from the generated works
  * ([[ScaleFixture.expected]]) and asserted as a PRECONDITION with assertEquals (convergence,
  * iterations, partition, components, k-core, edge count and weights, reconciliation, gate). The
  * run is then compared with those values through executor-side aggregates only; the graph tables
  * are never collected (a plain collect must fail). The existing S9 exit-4 path
  * (DriverGuardConfigSuite) is unchanged.
  */
class LargeScaleSuite extends IndependentSparkSuite:
  import ScaleFixture.{A6, All, CommunitySize}

  private lazy val gen = ScaleFixture.generate(A6)
  private lazy val params = ScaleFixture.params()
  private lazy val expected = ScaleFixture.expected(gen, params)
  private val listener = ResultSizeListener()

  private lazy val run: RunOutput =
    val sc = spark.sparkContext
    sc.addSparkListener(listener)
    val started = System.nanoTime()
    try runAnalysis(gen.fixture, params, "a6", Fixtures.runId(6601L))
    finally
      listener.awaitQuiet()
      sc.removeSparkListener(listener)
      val seconds = (System.nanoTime() - started) / 1000000000L
      println(s"A6 run: ${seconds}s wall clock, ${listener.taskCount} tasks")

  private val N = A6.communities
  private val M = A6.bridges

  test("A6 oracle preconditions: convergence, partition, components, k-core, edges, gate") {
    val e = expected
    // hand derivation (pinned): every internal pair weighs 2 > any bridge sum a node can see; in
    // update 1 each node takes the smallest neighbour label of its clique (its own label scores
    // only the self weight 1), the minimum member takes the second smallest; update 2 makes the
    // whole clique the minimum member's label; update 3 changes nothing
    assertEquals((e.lpa.status, e.lpa.iterations), ("CONVERGED", 3))
    assert(e.plantedRecovered, "the oracle's partition is the planted one")
    assertEquals(e.lpa.labels.values.toSet.size, N)
    // bridges join communities (2b, 2b+1): 1000 components of two cliques (12 researchers)
    assert(e.componentIterations.converged)
    assertEquals(e.components.values.toSet.size, N - M)
    assertEquals(
      e.components.groupBy(_._2).values.map(_.size).groupMapReduce(identity)(_ => 1)(_ + _),
      Map(2 * CommunitySize -> M)
    )
    // a 6-clique is a 5-core; bridges never lift a node to a 6-core
    assert(e.kcoreIterations.converged)
    assertEquals(e.coreness.values.toSet, Set(CommunitySize - 1))
    assertEquals(e.kcoreIterations.values, e.coreness)
    // edges: 15 pairs per clique (weight 2) plus one per bridge (distinct here, weight 1)
    assertEquals(gen.bridgeEnds.distinct.size, M)
    assertEquals(e.edges, 15 * N + M)
    assertEquals(e.weightHistogram, Map(2L -> 15L * N, 1L -> M.toLong))
    assertEquals(e.totalWeight, 30L * N + M)
    assertEquals(e.recon.status, "RECONCILED")
    assertEquals(e.violations, Vector.empty)
    assertEquals(e.gateReasons, Vector.empty)
  }

  test("A6 the run converges and exports: exit 0, gate passed, no violation, RECONCILED") {
    assertEquals(run.exitCode, 0, run.gateReasons.mkString("; "))
    assert(run.gatePassed)
    assertEquals(run.gateReasons, Vector.empty)
    assertEquals(run.table("integrity_violation").count(), 0L)
    assertEquals(run.summary("reconciliationStatus").str, expected.recon.status)
    assertEquals(run.completeness, Map(All.key -> "COMPLETE"))
    assertEquals(run.communityStatus, Map(All.key -> "CONVERGED"))
  }

  private def frame(rows: Seq[Row], fields: (String, org.apache.spark.sql.types.DataType)*) =
    spark.createDataFrame(rows.asJava, StructType(fields.map((n, t) => StructField(n, t))))

  /** Rows of `a` absent from `b` plus rows of `b` absent from `a` (on the given columns). */
  private def symmetricDifference(a: DataFrame, b: DataFrame, on: Seq[String]): Long =
    a.join(b, on, "left_anti").count() + b.join(a, on, "left_anti").count()

  test("A6 edges and weights equal the oracle (executor-side comparison, nothing collected)") {
    val edges = run.table("coauthored_with")
    assertEquals(edges.count(), expected.edges.toLong)
    val total = edges.agg(org.apache.spark.sql.functions.sum(col("jointPublicationCount")))
    assertEquals(total.first().getLong(0), expected.totalWeight)
    val histogram = edges
      .groupBy(col("jointPublicationCount").cast(LongType).as("w"))
      .agg(count(lit(1)).as("n"))
      .collect()
      .toVector
      .map(x => x.getLong(0) -> x.getLong(1))
      .toMap
    assertEquals(histogram, expected.weightHistogram)
    val want = frame(
      expected.graph.adj.toVector.flatMap { (a, ns) =>
        ns.toVector.collect { case (b, w) if a < b => Row(a, b, w) }
      },
      "a" -> StringType,
      "b" -> StringType,
      "w" -> LongType
    )
    val got = edges.select(
      col("researcherA").as("a"),
      col("researcherB").as("b"),
      col("jointPublicationCount").cast(LongType).as("w")
    )
    assertEquals(symmetricDifference(want, got, Seq("a", "b", "w")), 0L)
  }

  test("A6 communities: the planted partition, CONVERGED after 3 updates, in every row") {
    val planted = frame(
      expected.planted.toVector.map((r, c) => Row(r, c)),
      "researcherId" -> StringType,
      "planted" -> StringType
    )
    val membership = run.table("community_membership")
    assertEquals(membership.count(), expected.graph.nodes.size.toLong)
    val joined = membership.join(planted, Seq("researcherId"))
    assertEquals(joined.count(), expected.graph.nodes.size.toLong)
    // a bijection between communityId and the planted community
    val split = joined
      .groupBy("communityId")
      .agg(count_distinct(col("planted")).as("n"))
      .where(col("n") =!= 1)
    val merged = joined
      .groupBy("planted")
      .agg(count_distinct(col("communityId")).as("n"))
      .where(col("n") =!= 1)
    assertEquals((split.count(), merged.count()), (0L, 0L))
    val statuses = membership.groupBy("status").count().collect().toVector
    val researchers = (CommunitySize * N).toLong
    val byStatus = statuses.map(x => x.getString(0) -> x.getLong(1))
    assertEquals(byStatus, Vector("CONVERGED" -> researchers))
    val community = run
      .table("community")
      .groupBy(col("status"), col("iterations").cast(LongType))
      .count()
      .collect()
      .toVector
      .map(x => (x.getString(0), x.getLong(1), x.getLong(2)))
    assertEquals(community, Vector(("CONVERGED", 3L, N.toLong)))
  }

  test("A6 components and k-core equal the oracle (executor-side comparison)") {
    val comp = frame(
      expected.components.toVector.map((r, c) => Row(r, c)),
      "researcherId" -> StringType,
      "expected" -> StringType
    )
    val joined = run.table("component_membership").join(comp, Seq("researcherId"))
    assertEquals(joined.count(), expected.graph.nodes.size.toLong)
    val split = joined
      .groupBy("componentId")
      .agg(count_distinct(col("expected")).as("n"))
      .where(col("n") =!= 1)
    val merged = joined
      .groupBy("expected")
      .agg(count_distinct(col("componentId")).as("n"))
      .where(col("n") =!= 1)
    assertEquals((split.count(), merged.count()), (0L, 0L))
    assertEquals(run.table("component_summary").count(), (N - M).toLong)
    val core = frame(
      expected.coreness.toVector.map((r, k) => Row(r, k.toLong, expected.graph.degree(r).toLong)),
      "researcherId" -> StringType,
      "coreness" -> LongType,
      "degree" -> LongType
    )
    val got = run
      .table("k_core")
      .select(
        col("researcherId"),
        col("coreness").cast(LongType).as("coreness"),
        col("degree").cast(LongType).as("degree")
      )
    assertEquals(symmetricDifference(core, got, Seq("researcherId", "coreness", "degree")), 0L)
    val status = run.table("k_core").groupBy("status").count().collect().toVector
    val researchers = (CommunitySize * N).toLong
    val byStatus = status.map(x => x.getString(0) -> x.getLong(1))
    assertEquals(byStatus, Vector("CONVERGED" -> researchers))
  }

  test("A6 export-manifest-v2, _checksums, input labels and logical-content-v2 verified") {
    assertEquals(ExportEvidence.fileProblems(run), Vector.empty)
    assertEquals(ExportEvidence.inputProblems(run), Vector.empty)
    val (problems, digests) = ExportEvidence.logicalProblems(run)
    assertEquals(problems, Vector.empty)
    assertEquals(digests.size, 37)
    assertEquals(digests("coauthored_with")._1, expected.edges.toLong)
    assertEquals(digests("researcher_collaboration_metrics")._1, expected.graph.nodes.size.toLong)
  }

  test("A6 repair-01: component_window_summary equals the oracle; one window, no pair rows") {
    // recomputed from the run's component_summary / component_membership (and run summary v3,
    // spark.components counters) ...
    assertEquals(StructureEvidence.componentWindowProblems(run), Vector.empty)
    // ... and equal to the oracle's components: 1000 components of 12 researchers
    val sizes = expected.components.groupBy(_._2).values.map(_.size.toLong).toVector
    val n = expected.graph.nodes.size.toLong
    val (rows, rejected) = StructureEvidence.records(run, "component_window_summary")
    assertEquals(rejected, Vector.empty)
    assertEquals(rows.size, 1)
    val r = rows.head
    assertEquals(r("windowKey").str, All.key)
    assertEquals(r("componentStatus").str, "CONVERGED")
    assertEquals(StructureEvidence.optLong(r, "researcherCount"), Some(n))
    assertEquals(StructureEvidence.optLong(r, "componentCount"), Some(sizes.size.toLong))
    assertEquals(StructureEvidence.optLong(r, "largestComponentSize"), Some(sizes.max))
    assertEquals(
      StructureEvidence.optLong(r, "largestComponentCount"),
      Some(sizes.count(_ == sizes.max).toLong)
    )
    assertEquals(StructureEvidence.optLong(r, "singletonResearcherCount"), Some(0L))
    assertEquals((sizes.size, sizes.max), (N - M, 2L * CommunitySize))
    val fraction = StructureEvidence.optDouble(r, "largestComponentFraction")
    assert(StructureEvidence.closeOpt(fraction, Some(sizes.max.toDouble / n)), fraction.toString)
    // a single window has no window pair: both job-9s tables are empty (manifest rowCount 0)
    assertEquals(StructureEvidence.rowCount(run, "researcher_structure_change"), 0L)
    assertEquals(StructureEvidence.rowCount(run, "window_partition_comparison"), 0L)
    assertEquals(StructureEvidence.temporalStructureProblems(run), Vector.empty)
  }

  test("A6 repair-01: the gate-passed run writes four consumer-handoff descriptors bound to it") {
    assertEquals(run.exitCode, 0, run.gateReasons.mkString("; "))
    assertEquals(StructureEvidence.handoffProblems(run), Vector.empty)
  }

  test("A6 driver safety: local[2], no auto-broadcast, result sizes bounded, collect fails") {
    assertEquals(run.exitCode, 0)
    assertEquals(spark.sparkContext.master, "local[2]")
    assertEquals(run.runManifest("parameters")("spark.master").str, "local[2]")
    assertEquals(spark.conf.get("spark.sql.autoBroadcastJoinThreshold"), "-1")
    assertEquals(spark.sparkContext.getConf.get("spark.driver.maxResultSize"), "1m")
    // every task result of the run (own listener) and every stage (module metrics) stays below 1m
    val limit = 1024L * 1024L
    assert(listener.maxTaskResultBytes <= limit, s"${listener.maxTaskResultBytes} bytes")
    val metrics = ujson.read(
      java.nio.file.Files.readString(run.out.resolve("_metrics").resolve("run-metrics.json"))
    )
    val stageMax = metrics("stages").arr.map(_("resultSizeMaxBytes").num.toLong).maxOption
    assert(stageMax.forall(_ <= limit), stageMax.toString)
    println(
      s"A6 max task result ${listener.maxTaskResultBytes} bytes over ${listener.taskCount} tasks; " +
        s"module metrics stage max ${stageMax.getOrElse(-1L)} bytes"
    )
    val error = intercept[Exception](run.table("coauthored_with").collect())
    val messages = Iterator
      .iterate[Throwable](error)(_.getCause)
      .takeWhile(_ != null)
      .map(e => String.valueOf(e.getMessage))
      .mkString(" | ")
    assert(messages.contains("maxResultSize"), messages)
  }

  // ---------------------------------------------------------------- failure path

  // The same construction at N = 300, M = 150 with the community iteration cap 2: the oracle needs
  // 3 updates, so the window ends CAP_REACHED; outputs are written (diagnostic labels), exactly one
  // communities.unconverged row fails the gate (exit 4), and the evidence is still verifiable.
  private val SmallSpec = ScaleFixture.Spec(300, 150, 7L)
  private lazy val small = ScaleFixture.generate(SmallSpec)
  private lazy val capped = ScaleFixture.params(communityCap = 2)
  private lazy val cappedExpected = ScaleFixture.expected(small, capped)
  private lazy val cappedRun =
    runAnalysis(small.fixture, capped, "a6-cap", Fixtures.runId(6602L))

  test("A6 failure path: cap 2 -> CAP_REACHED, exactly one COMMUNITY_UNCONVERGED, exit 4") {
    val e = cappedExpected
    assertEquals((e.lpa.status, e.lpa.iterations), ("CAP_REACHED", 2))
    val detail = Oracle.communityDetail("CAP_REACHED", 2, 2, 2)
    assertEquals(
      e.violations,
      Vector(
        ScaleOracle.Violation(
          "COMMUNITY_UNCONVERGED",
          "communities.unconverged",
          Some(All.key),
          None,
          None,
          1L,
          detail
        )
      )
    )
    assertEquals(
      e.gateReasons,
      Vector("integrity violation COMMUNITY_UNCONVERGED: 1 rows, 1 occurrences")
    )
    val got = cappedRun.rows("integrity_violation").map { x =>
      (R.str(x, "cause"), R.optStr(x, "windowKey"), R.optStr(x, "scope"), R.lng(x, "count"))
    }
    assertEquals(got, Vector(("communities.unconverged", Some(All.key), None, 1L)))
    assertEquals(cappedRun.violationsWithDetail.map(_._5), Vector(detail))
    assertEquals(cappedRun.gateReasons, e.gateReasons)
    assertEquals(cappedRun.exitCode, 4)
    assertEquals(cappedRun.communityStatus, Map(All.key -> "CAP_REACHED"))
    // the labels are kept as diagnostics with their status, never as CONVERGED
    val statuses = cappedRun.table("community_membership").groupBy("status").count().collect()
    assertEquals(
      statuses.toVector.map(x => x.getString(0) -> x.getLong(1)),
      Vector("CAP_REACHED" -> e.graph.nodes.size.toLong)
    )
    assertEquals(ExportEvidence.fileProblems(cappedRun), Vector.empty)
    assertEquals(ExportEvidence.logicalProblems(cappedRun)._1, Vector.empty)
    // repair-01: a gate-failed run writes no consumer-handoff descriptor; job 4 is unaffected by
    // the community cap (components converged)
    assertEquals(StructureEvidence.noHandoffProblems(cappedRun), Vector.empty)
    assertEquals(StructureEvidence.componentWindowProblems(cappedRun), Vector.empty)
  }
