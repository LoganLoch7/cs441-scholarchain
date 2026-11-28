package scholarchain.spark.independent

import Fixtures.{FResearcher, FWork, Fixture, Params, scId}
import Views.num

/** SYNTHETIC injection fixtures F9 for human authorization HA2 (one failure cause per run). */
// Each run is the public entry point on a tiny fixture in 2020, window "y2020"; every other
// condition is clean. Expectations are hand-computed and cross-checked with the independent oracle.
//   - clean: triangle r1 r2 r3, one line -> RECONCILED, exit 0
//   - explained duplicates: the triangle written twice (identical lines) -> RECONCILED, exit 0
//   - unexplained repeat: triangle + one extra (W01#1, W01#2) -> UNEXPLAINED_DIFFERENCE, exit 4
//   - dangling: triangle written twice + (W01#1, W01#9) twice -> UNEXPLAINED_DIFFERENCE, exit 4
//   - community cap: K2, self weight 0, cap 2, lookback 1 -> COMMUNITY_UNCONVERGED, exit 4
//   - community cycle: K2, self weight 0, cap 10, lookback 2 -> COMMUNITY_UNCONVERGED, exit 4
// W01#9 is a mention no canonical work has (W01 has three mentions), so a candidate naming it is
// dangling. In the dangling case the work line is duplicated, so the second dangling occurrence is
// an EXPLAINED duplicate and must still be counted as a dangling candidate (2, not 1).
object F9:
  def r(n: Int): String = scId(n)
  def wk(n: Int): String = f"dblp:conf/tef9/W$n%02d"
  val Y2020: Oracle.Window = Oracle.Window("y2020", 2020, 2020)
  val SparkCap = 4

  def triangle(lines: Int): FWork =
    FWork(wk(1), Some(2020), Vector(Some(r(1)), Some(r(2)), Some(r(3))), lines)

  def fixture(work: FWork, seed: Int, extra: Vector[(String, Int, Int)] = Vector.empty): Fixture =
    val ids = work.authors.flatten.distinct
    Fixture(
      Vector(work),
      ids.map(FResearcher(_)),
      hadoopCap = 10,
      runSeed = seed,
      extraCandidates = extra
    )

  val Clean: Fixture = fixture(triangle(1), 11)
  val Duplicates: Fixture = fixture(triangle(2), 12)
  val Repeat: Fixture = fixture(triangle(1), 13, Vector((wk(1), 1, 2)))
  val Dangling: Fixture = fixture(triangle(2), 14, Vector((wk(1), 1, 9), (wk(1), 1, 9)))
  val K2: Fixture = fixture(FWork(wk(1), Some(2020), Vector(Some(r(1)), Some(r(2)))), 15)

  val params: Params = Params(Vector(Y2020), cap = SparkCap)

  /** K2 with self weight 0: both nodes swap labels every update (see S3 in F3). */
  val CapParams: Params = params.copy(selfWeight = 0.0, communityCap = 2, lookback = 1)
  val CycleParams: Params = params.copy(selfWeight = 0.0, communityCap = 10, lookback = 2)

  def recon(fx: Fixture): Oracle.Recon = Oracle.reconcile(
    fx.candidates,
    fx.resolution,
    fx.oracleWorks,
    SparkCap,
    fx.hadoopCap,
    fx.removedLines
  )

  def graph(fx: Fixture): Oracle.OGraph = Oracle.window(fx.oracleWorks, Y2020, SparkCap).graph

class GateInjectionSuite extends IndependentSparkSuite:
  import F9.*

  private type Violation = (String, Option[String], Option[String], Long)

  private lazy val clean = runAnalysis(Clean, params, "clean", Fixtures.runId(1101L))
  private lazy val duplicates = runAnalysis(Duplicates, params, "dup", Fixtures.runId(1102L))
  private lazy val repeat = runAnalysis(Repeat, params, "repeat", Fixtures.runId(1103L))
  private lazy val dangling = runAnalysis(Dangling, params, "dangling", Fixtures.runId(1104L))
  private lazy val capped = runAnalysis(K2, CapParams, "lpa-cap", Fixtures.runId(1105L))
  private lazy val cycle = runAnalysis(K2, CycleParams, "lpa-cycle", Fixtures.runId(1106L))

  /** Hand-computed reconciliation facts of one case. */
  private final case class Facts(
      candidates: Long,
      duplicateWorkLine: Long,
      unresolved: Long,
      eligible: Long,
      repeats: Long,
      dangling: Long,
      danglingGroups: Long,
      distinctEqual: Boolean,
      status: String
  )

  // The pair_reconciliation row, the run summary and the counters equal the hand-computed facts,
  // and the independent oracle agrees with both.
  private def assertRecon(run: RunOutput, fx: Fixtures.Fixture, want: Facts): Unit =
    val o = recon(fx)
    val fromOracle = Facts(
      o.total,
      o.duplicate,
      o.unresolved,
      o.eligible,
      o.repeated,
      o.dangling,
      o.danglingGroups,
      o.distinctPairSetsEqual,
      o.status
    )
    assertEquals(fromOracle, want, "oracle versus hand computation")
    val rows = run.rows("pair_reconciliation")
    assertEquals(rows.size, 1)
    val x = rows.head
    val fromSpark = Facts(
      R.lng(x, "candidatesTotal"),
      R.lng(x, "duplicateWorkLine"),
      R.lng(x, "unresolvedEndpoint"),
      R.lng(x, "eligible"),
      R.lng(x, "unexplainedRepeatedCandidates"),
      R.lng(x, "danglingCandidates"),
      run.counter("danglingCandidateGroups").sum,
      R.bool(x, "distinctPairSetsEqual"),
      R.str(x, "status")
    )
    assertEquals(fromSpark, want, "pair_reconciliation versus hand computation")
    assertEquals(R.lng(x, "onlyInCandidates"), o.onlyCandidates)
    assertEquals(R.lng(x, "onlyInCanonical"), o.onlyCanonical)
    assertEquals(run.counter("repeatedCandidatesWithoutDuplicateLine"), Vector(want.repeats))
    assertEquals(run.counter("danglingCandidateGroups"), Vector(want.danglingGroups))
    assertEquals(run.summary("reconciliationStatus").str, want.status)
    val facts = run.summaryReconciliation
    val summaryView = Vector(
      facts("distinctPairSetsEqual"),
      facts("onlyInCandidates"),
      facts("onlyInCanonical"),
      facts("unexplainedRepeatedCandidates"),
      facts("danglingCandidates"),
      facts("duplicateWorkLine")
    )
    val wantView = Vector(
      if want.distinctEqual then 1L else 0L,
      o.onlyCandidates,
      o.onlyCanonical,
      want.repeats,
      want.dangling,
      want.duplicateWorkLine
    )
    assertEquals(summaryView, wantView, facts.toString)

  // The exact violation rows, the exact gate reasons (hand-written and oracle-derived), the
  // summary's per-code list, gatePassed and the exit code (0 iff no reason, else 4).
  private def assertGate(
      run: RunOutput,
      fx: Fixtures.Fixture,
      rows: Vector[Violation],
      reasons: Vector[String]
  ): Unit =
    assertEquals(run.violations.sorted, rows.sorted, run.gateReasons.mkString("; "))
    assertEquals(run.gateReasons, reasons)
    assertEquals(Oracle.gateReasons(rows.map(v => v._1 -> v._4), recon(fx)), reasons)
    val byCode = rows
      .groupBy(_._1)
      .toVector
      .sortBy(_._1)
      .map((c, vs) => (c, vs.size.toLong, vs.map(_._4).sum))
    assertEquals(run.violationsByCode, byCode)
    assertEquals(run.gatePassed, reasons.isEmpty)
    assertEquals(run.exitCode, if reasons.isEmpty then 0 else 4, reasons.mkString("; "))
    assertEquals(run.completeness, Map(Y2020.key -> "COMPLETE"))

  private val Converged = "CONVERGED"

  // Communities of a case whose label propagation converges (precondition of the
  // reconciliation-only cases: no community violation can mask or add a reason).
  private def assertConverged(run: RunOutput, fx: Fixtures.Fixture, p: Params): Unit =
    val lpa = Oracle.labelPropagation(graph(fx), p.selfWeight, p.communityCap, p.lookback)
    assertEquals(lpa.status, Converged)
    assertEquals(run.communityStatus(Y2020.key), Converged)
    run.rows("community").foreach(x => assertEquals(R.str(x, "status"), Converged))

  private val window: Option[String] = Some(Y2020.key)
  private val work: Option[String] = Some(wk(1))

  // ---------------------------------------------------------------- reconciliation (HA2)

  test("HA2 clean matching inputs: RECONCILED, no violation, gate passes (exit 0)") {
    assertRecon(clean, Clean, Facts(3L, 0L, 0L, 3L, 0L, 0L, 0L, true, "RECONCILED"))
    assertGate(clean, Clean, Vector.empty, Vector.empty)
    assertConverged(clean, Clean, params)
  }

  test("HA2 explained duplicates only: RECONCILED and the gate passes (they never fail)") {
    // 6 candidates (the triangle's 3 pairs on 2 identical lines); 1 removed line explains 1 extra
    // occurrence of each pair: DUPLICATE_WORK_LINE 3, ELIGIBLE 3, no repeat, nothing dangling
    assertRecon(duplicates, Duplicates, Facts(6L, 3L, 0L, 3L, 0L, 0L, 0L, true, "RECONCILED"))
    assertEquals(duplicates.counter("duplicateWorkLinesRemoved"), Vector(1L))
    assertGate(duplicates, Duplicates, Vector.empty, Vector.empty)
    assertConverged(duplicates, Duplicates, params)
  }

  test("HA2 unexplained repeated candidate: UNEXPLAINED_DIFFERENCE, gate fails (exit 4)") {
    // 4 candidates; (W01#1, W01#2) occurs twice without a removed line: 1 unexplained repeat,
    // classified by its endpoints (ELIGIBLE 3 + 1); the distinct pair sets are still equal
    assertRecon(repeat, Repeat, Facts(4L, 0L, 0L, 4L, 1L, 0L, 0L, true, "UNEXPLAINED_DIFFERENCE"))
    assertGate(
      repeat,
      Repeat,
      Vector(("UNEXPLAINED_PAIR_DIFFERENCE", None, work, 1L)),
      Vector(
        "integrity violation UNEXPLAINED_PAIR_DIFFERENCE: 1 rows, 1 occurrences",
        "pair reconciliation UNEXPLAINED_DIFFERENCE: onlyInCandidates=0, onlyInCanonical=0, " +
          "unexplainedRepeatedCandidates=1, danglingCandidates=0"
      )
    )
    assertConverged(repeat, Repeat, params)
  }

  test("HA2 dangling candidates (missing mention): UNEXPLAINED_DIFFERENCE, gate fails (exit 4)") {
    // 8 candidates: 6 from the two identical lines + (W01#1, W01#9) twice. The removed line
    // explains one extra occurrence per group: DUPLICATE_WORK_LINE 3 + 1 = 4. The first dangling
    // occurrence is UNRESOLVED_ENDPOINT (W01#9 has no researcher). Dangling counts BOTH occurrences
    // (explained duplicate included): 2 candidates in 1 group. No repeat.
    assertRecon(
      dangling,
      Dangling,
      Facts(8L, 4L, 1L, 3L, 0L, 2L, 1L, true, "UNEXPLAINED_DIFFERENCE")
    )
    assertGate(
      dangling,
      Dangling,
      Vector(("DANGLING_ENDPOINT", None, work, 2L)),
      Vector(
        "integrity violation DANGLING_ENDPOINT: 1 rows, 2 occurrences",
        "pair reconciliation UNEXPLAINED_DIFFERENCE: onlyInCandidates=0, onlyInCanonical=0, " +
          "unexplainedRepeatedCandidates=0, danglingCandidates=2"
      )
    )
    assertConverged(dangling, Dangling, params)
  }

  // ---------------------------------------------------------------- community nonconvergence

  // A nonconverged community window: exactly one COMMUNITY_UNCONVERGED row with the explicit
  // detail, exactly that gate reason (reconciliation is clean), exit 4, and the last labels kept
  // as diagnostics with their (non-CONVERGED) status.
  private def assertUnconverged(
      run: RunOutput,
      p: Params,
      status: String,
      iterations: Int,
      labels: Map[Int, Int]
  ): Unit =
    val lpa = Oracle.labelPropagation(graph(K2), p.selfWeight, p.communityCap, p.lookback)
    assertEquals((lpa.status, lpa.iterations), (status, iterations), "oracle")
    assertEquals(lpa.labels.map((k, v) => num(k) -> num(v)), labels, "oracle")
    assertRecon(run, K2, Facts(1L, 0L, 0L, 1L, 0L, 0L, 0L, true, "RECONCILED"))
    val detail = s"label-propagation-v1 $status after $iterations iterations (iterationCap " +
      s"${p.communityCap}, cycleLookback ${p.lookback}); labels are diagnostics, not accepted " +
      "communities"
    assertEquals(Oracle.communityDetail(status, iterations, p.communityCap, p.lookback), detail)
    assertEquals(
      run.violationsWithDetail,
      Vector(("COMMUNITY_UNCONVERGED", window, Option.empty[String], 1L, detail))
    )
    assertGate(
      run,
      K2,
      Vector(("COMMUNITY_UNCONVERGED", window, None, 1L)),
      Vector("integrity violation COMMUNITY_UNCONVERGED: 1 rows, 1 occurrences")
    )
    // the labels are present, as diagnostics with their status (not dropped, not CONVERGED)
    assertEquals(run.communityStatus(Y2020.key), status)
    val membership = run.rows("community_membership")
    assertEquals(membership.size, 2)
    membership.foreach { x =>
      assertEquals(R.str(x, "status"), status)
      assertEquals(R.str(x, "assignmentSource"), "LABEL_PROPAGATION")
    }
    val groups = membership
      .groupBy(x => R.str(x, "communityId"))
      .values
      .map(_.map(x => num(R.str(x, "researcherId"))).toSet)
      .toSet
    val wantGroups = labels.groupBy(_._2).values.map(_.keySet).toSet
    assertEquals(groups, wantGroups)
    val community = run.rows("community")
    assertEquals(community.size, wantGroups.size)
    community.foreach { x =>
      val got = (
        R.str(x, "status"),
        R.lng(x, "iterations"),
        R.lng(x, "iterationCap"),
        R.lng(x, "cycleLookback")
      )
      assertEquals(got, (status, iterations.toLong, p.communityCap.toLong, p.lookback.toLong))
    }

  test("HA2 community CAP_REACHED: COMMUNITY_UNCONVERGED, gate fails (exit 4), labels kept") {
    // K2, self weight 0, lookback 1: labels swap, then return to the initial assignment, which is
    // outside the lookback window of 1, at the cap 2
    assertUnconverged(capped, CapParams, "CAP_REACHED", 2, Map(1 -> 1, 2 -> 2))
  }

  test("HA2 community CYCLE_DETECTED: COMMUNITY_UNCONVERGED, gate fails (exit 4), labels kept") {
    // K2, self weight 0, lookback 2: the second update returns to the initial assignment
    assertUnconverged(cycle, CycleParams, "CYCLE_DETECTED", 2, Map(1 -> 1, 2 -> 2))
  }
