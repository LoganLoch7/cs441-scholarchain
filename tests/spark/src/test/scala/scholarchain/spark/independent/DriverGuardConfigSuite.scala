package scholarchain.spark.independent

import scala.collection.mutable

import org.apache.spark.sql.functions.{col, count, lit, sum}

import Fixtures.{FResearcher, FWork, Params, hashedId}

/** S9 and S10. The session runs with spark.driver.maxResultSize = 1m. A generated SYNTHETIC graph
  * (2 000 works of 6 distinct researchers drawn from 3 000 hash-like researcher IDs, seed 20261111,
  * all in 2020) gives about 30 000 COAUTHORED_WITH rows, far more than 1 MiB of results. The
  * complete run must succeed under that limit, while a plain `collect()` of the edge table must
  * fail, which proves the limit is active.
  */
// HA2 choice (S9): the graph and the community parameters (self weight 1.0, iteration cap 3,
// lookback 2) are KEPT, because S9 is about driver safety on a graph-sized run, and a larger cap
// would only lengthen the run without a guarantee of convergence. "Succeed" means: the run
// completes and writes every output with the gate decided by the data (exit 0 or 4), never the
// unexpected-error exit 1. Under HA2 a window whose label propagation does not converge fails the
// gate with exactly one COMMUNITY_UNCONVERGED row, so the exit code and the exact gate reasons are
// PREDICTED from the independent oracle (label propagation and reconciliation over the same
// generated graph), not assumed: exit 0 with no reason if the oracle converges, else exit 4 with
// exactly the COMMUNITY_UNCONVERGED reason. Every driver-safety assertion of S9 is kept.
class DriverGuardConfigSuite extends IndependentSparkSuite:
  // spark.driver.maxResultSize = 1m comes from the shared session (IndependentSparkSuite creates it
  // with 1m; the module-local suites use 1m too). S10 asserts the effective value.

  private val Works = 2000
  private val TeamSize = 6
  private val Pool = 3000
  private val SelfWeight = 1.0
  private val CommunityCap = 3
  private val Lookback = 2

  /** The fixture, and the pair -> joint-work count of its graph (generated alongside). */
  private lazy val generated: (Fixtures.Fixture, Map[(String, String), Long]) =
    val rnd = java.util.Random(20261111L)
    val weights = mutable.Map[(String, String), Long]()
    val works = (1 to Works).toVector.map { w =>
      val team = mutable.LinkedHashSet[Int]()
      while team.size < TeamSize do team += rnd.nextInt(Pool)
      val ids = team.toVector.map(hashedId)
      for
        i <- ids.indices
        j <- (i + 1) until ids.size
      do
        val pair = if ids(i) < ids(j) then (ids(i), ids(j)) else (ids(j), ids(i))
        weights(pair) = weights.getOrElse(pair, 0L) + 1L
      FWork(f"dblp:conf/teguard/W$w%05d", Some(2020), ids.map(Some(_)))
    }
    val used = works.flatMap(_.authors.flatten).distinct
    val fixture = Fixtures.Fixture(works, used.map(FResearcher(_)), hadoopCap = 10, runSeed = 9)
    (fixture, weights.toMap)

  private val All = Oracle.Window("all known years", 2020, 2020)
  private val params = Params(
    Vector(All),
    cap = TeamSize,
    componentCap = 100,
    kcoreCap = 100,
    selfWeight = SelfWeight,
    communityCap = CommunityCap,
    lookback = Lookback,
    maxDepth = 2,
    sampleSize = 2,
    exactMax = 1
  )

  /** The independent label propagation over the generated graph (built from the pair counts). */
  private lazy val lpa: Oracle.Lpa =
    val (fixture, weights) = generated
    val graph = Oracle.OGraph.of(
      fixture.researchers.map(_.id),
      weights.map((p, w) => (p._1, p._2, w))
    )
    Oracle.labelPropagation(graph, SelfWeight, CommunityCap, Lookback)

  private lazy val run: RunOutput =
    runAnalysis(generated._1, params, "guard", Fixtures.runId(9101L))

  test("S10 effective Spark configuration: local[2], UI off, loopback bind and host, 1m results") {
    val conf = spark.sparkContext.getConf
    assertEquals(spark.sparkContext.master, "local[2]")
    assertEquals(conf.get("spark.ui.enabled"), "false")
    assertEquals(spark.sparkContext.uiWebUrl, None)
    assertEquals(conf.get("spark.driver.bindAddress"), "127.0.0.1")
    assertEquals(conf.get("spark.driver.host"), "127.0.0.1")
    assertEquals(conf.get("spark.driver.maxResultSize"), "1m")
    assert(spark.sparkContext.getCheckpointDir.nonEmpty)
  }

  test("S9 a run over a graph larger than maxResultSize completes; the gate follows the data") {
    // driver safety: the run finished and wrote every output (exit 1 = unexpected error)
    assertNotEquals(run.exitCode, 1, "the run failed instead of completing")
    assertEquals(spark.conf.get("spark.sql.autoBroadcastJoinThreshold"), "-1")
    assertEquals(run.runManifest("parameters")("spark.master").str, "local[2]")
    val (fixture, weights) = generated
    val edges = run.table("coauthored_with")
    assertEquals(edges.count(), weights.size.toLong)
    val total = edges.agg(sum(col("jointPublicationCount"))).first().getLong(0)
    assertEquals(total, Works.toLong * (TeamSize * (TeamSize - 1) / 2).toLong)
    assertEquals(total, weights.values.sum)
    val researchers = fixture.researchers.size.toLong
    assertEquals(run.table("researcher_collaboration_metrics").count(), researchers)
    assertEquals(run.completeness, Map(All.key -> "COMPLETE"))

    // the gate, predicted from the independent oracles (HA2): reconciliation over the generated
    // candidates, and one COMMUNITY_UNCONVERGED row iff label propagation does not converge
    val recon = Oracle.reconcile(
      fixture.candidates,
      fixture.resolution,
      fixture.oracleWorks,
      TeamSize,
      fixture.hadoopCap,
      fixture.removedLines
    )
    assertEquals(recon.status, "RECONCILED")
    assertEquals(run.summary("reconciliationStatus").str, recon.status)
    val window: Option[String] = Some(All.key)
    val detail = Oracle.communityDetail(lpa.status, lpa.iterations, CommunityCap, Lookback)
    val row = ("COMMUNITY_UNCONVERGED", window, Option.empty[String], 1L, detail)
    val expectedRows = Option.when(lpa.status != "CONVERGED")(row).toVector
    assertEquals(run.violationsWithDetail, expectedRows, run.gateReasons.mkString("; "))
    val reasons = Oracle.gateReasons(expectedRows.map(v => v._1 -> v._4), recon)
    assertEquals(run.gateReasons, reasons)
    assertEquals(run.gatePassed, reasons.isEmpty)
    assertEquals(run.exitCode, if reasons.isEmpty then 0 else 4, reasons.mkString("; "))
    assertEquals(run.communityStatus(All.key), lpa.status)
  }

  test("S9 community labels are written with their status (diagnostics when unconverged)") {
    assume(run.exitCode != 1, "the run itself failed; see the previous test")
    // aggregated on the executors: the membership table is graph-sized
    val byStatus = run
      .table("community_membership")
      .groupBy(col("status"))
      .agg(count(lit(1)).as("n"))
      .collect()
      .toVector
      .map(x => R.str(x, "status") -> R.lng(x, "n"))
      .toMap
    assertEquals(byStatus, Map(lpa.status -> generated._1.researchers.size.toLong))
    val communities = run
      .table("community")
      .groupBy(col("status"), col("iterations"))
      .agg(count(lit(1)).as("n"))
      .collect()
      .toVector
      .map(x => (R.str(x, "status"), R.lng(x, "iterations")))
    assertEquals(communities, Vector((lpa.status, lpa.iterations.toLong)))
  }

  test("S9 a plain collect of the edge table fails under the 1m driver guard") {
    assume(run.exitCode != 1, "the run itself failed; see the previous test")
    val error = intercept[Exception](run.table("coauthored_with").collect())
    val messages = Iterator
      .iterate[Throwable](error)(_.getCause)
      .takeWhile(_ != null)
      .map(e => String.valueOf(e.getMessage))
      .mkString(" | ")
    assert(messages.contains("maxResultSize"), messages)
  }
