package scholarchain.spark.independent

import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import scholarchain.core.enums.MatchOutcome

import Fixtures.{FDecision, FResearcher, FWork, Fixture, Params, scId}
import Views.{EdgeView, MetricView, close, closeOpt, num}

/** SYNTHETIC fixture F1 (attribution, D1 metrics, D2 CONFLICT, D6 windows, D7 cap and
  * reconciliation). Researchers r1..r8 (`scId(n)`, code-point order = number order); Spark cap 3,
  * Hadoop cap 10, K = 1, maximum-team representative limit 1.
  *
  * | work | year    | mentions (position order) | note                                 |
  * |:-----|:--------|:--------------------------|:-------------------------------------|
  * | W01  | 2019    | r1 r2 r3                  | written twice (identical duplicate)  |
  * | W02  | 2020    | r1 r1 r4                  | two mentions resolve to r1           |
  * | W03  | 2021    | r2 r4 U                   | U = unresolved mention               |
  * | W04  | unknown | r1 r3                     | excluded from every numeric window   |
  * | W05  | 2021    | r1 r2 r5                  | r5 is a CONFLICT identity            |
  * | W06  | 2021    | r2 r6 r7 r8 U             | 4 resolved > cap 3: capped, no edges |
  *
  * Windows: "all known years" 2019-2022, "early" 2019-2020, "late" 2021-2022 (early + late is a
  * non-overlapping partition of all known years).
  */
object F1:
  def r(n: Int): String = scId(n)
  def wk(n: Int): String = f"dblp:conf/tef1/W$n%02d"

  val All: Oracle.Window = Oracle.Window("all known years", 2019, 2022)
  val Early: Oracle.Window = Oracle.Window("early", 2019, 2020)
  val Late: Oracle.Window = Oracle.Window("late", 2021, 2022)
  val windows: Vector[Oracle.Window] = Vector(All, Early, Late)
  val SparkCap = 3
  val HadoopCap = 10

  val fixture: Fixture = Fixture(
    works = Vector(
      FWork(wk(1), Some(2019), Vector(Some(r(1)), Some(r(2)), Some(r(3))), lines = 2),
      FWork(wk(2), Some(2020), Vector(Some(r(1)), Some(r(1)), Some(r(4)))),
      FWork(wk(3), Some(2021), Vector(Some(r(2)), Some(r(4)), None)),
      FWork(wk(4), None, Vector(Some(r(1)), Some(r(3)))),
      FWork(wk(5), Some(2021), Vector(Some(r(1)), Some(r(2)), Some(r(5)))),
      FWork(wk(6), Some(2021), Vector(Some(r(2)), Some(r(6)), Some(r(7)), Some(r(8)), None))
    ),
    researchers = (1 to 8).toVector.map { n =>
      if n == 5 then FResearcher(r(5), MatchOutcome.CONFLICT, 0.5) else FResearcher(r(n))
    },
    hadoopCap = HadoopCap,
    runSeed = 1,
    decisions = Vector(
      // D1: both endpoints resolve to r1: JOINED for both mentions
      FDecision(mention(1, 1), mention(2, 1), MatchOutcome.ACCEPTED),
      // D2: r1 versus r2: ACCEPTED across researchers, not linked
      FDecision(mention(1, 1), mention(1, 2), MatchOutcome.ACCEPTED),
      // D3: CONFLICTING for r5's and r1's mention
      FDecision(mention(5, 3), mention(5, 1), MatchOutcome.CONFLICT),
      // D4: ACCEPTED, counterpart an UNRESOLVED mention: ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE
      // for r2's W03#1 (the unresolved W03#3 itself gets no row)
      FDecision(mention(3, 3), mention(3, 1), MatchOutcome.ACCEPTED),
      // D5: REJECTED: not linked
      FDecision(mention(2, 2), mention(4, 1), MatchOutcome.REJECTED),
      // D6: ISSUED researcher-ID endpoint equal to the mention's researcher r1: JOINED
      FDecision(mention(4, 1), r(1), MatchOutcome.ACCEPTED),
      // D7: CONFLICTING for r2's mention; the unresolved counterpart gets no row
      FDecision(mention(6, 5), mention(6, 1), MatchOutcome.CONFLICT),
      // D8: well-formed but NOT issued researcher ID (r99 is no canonical researcher of the run):
      // not resolvable, ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE for r4's W03#2 (prefix never decides)
      FDecision(mention(3, 2), r(99), MatchOutcome.ACCEPTED),
      // D9: OpenAlex source-author counterpart: not resolvable in core, for r2's W05#2
      FDecision(mention(5, 2), "source-author:openalex:W4300000001#1", MatchOutcome.ACCEPTED),
      // D10: ORCID person-record counterpart: not resolvable in core, for r3's W01#3
      FDecision(mention(1, 3), "orcid-record:0000-0002-1825-0097", MatchOutcome.ACCEPTED),
      // D11: ISSUED researcher ID of ANOTHER researcher (r2) for r4's W02#3: not linked
      FDecision(mention(2, 3), r(2), MatchOutcome.ACCEPTED)
    ),
    // one candidate emitted twice although W05 has a single line: no duplicate-line evidence
    extraCandidates = Vector((wk(5), 1, 2))
  )

  /** Mention `position` of work number `w`. */
  def mention(w: Int, position: Int): String = s"mention:${wk(w)}#$position"

  val params: Params = Params(
    windows,
    cap = SparkCap,
    representativeLimit = 1,
    maximumTeamLimit = 1,
    maxDepth = 2
  )

  /** P, T, T_res, T_unres, M, M_res, maxCount, representative (work number), capped, capped
    * resolved occurrences, C, W.
    */
  private def m(
      p: Long,
      t: Long,
      tRes: Long,
      tUnres: Long,
      max: Long,
      maxRes: Long,
      maxCount: Long,
      rep: Int,
      capped: Long,
      cappedOcc: Long,
      c: Long,
      w: Long
  ): MetricView =
    MetricView(p, t, tRes, tUnres, max, maxRes, maxCount, Vector(wk(rep)), capped, cappedOcc, c, w)

  private val cappedMember = m(1, 4, 3, 1, 4, 3, 1, 6, 1, 3, 0, 0)

  /** Hand-computed D1 expectations, (windowKey, researcher number) -> metrics. */
  val expectedMetrics: Map[(String, Int), MetricView] = Map(
    (All.key, 1) -> m(3, 5, 5, 0, 2, 2, 2, 1, 0, 0, 4, 5),
    (All.key, 2) -> m(4, 10, 8, 2, 4, 3, 1, 6, 1, 3, 4, 5),
    (All.key, 3) -> m(1, 2, 2, 0, 2, 2, 1, 1, 0, 0, 2, 2),
    (All.key, 4) -> m(2, 3, 2, 1, 2, 1, 1, 3, 0, 0, 2, 2),
    (All.key, 5) -> m(1, 2, 2, 0, 2, 2, 1, 5, 0, 0, 2, 2),
    (All.key, 6) -> cappedMember,
    (All.key, 7) -> cappedMember,
    (All.key, 8) -> cappedMember,
    (Early.key, 1) -> m(2, 3, 3, 0, 2, 2, 1, 1, 0, 0, 3, 3),
    (Early.key, 2) -> m(1, 2, 2, 0, 2, 2, 1, 1, 0, 0, 2, 2),
    (Early.key, 3) -> m(1, 2, 2, 0, 2, 2, 1, 1, 0, 0, 2, 2),
    (Early.key, 4) -> m(1, 1, 1, 0, 1, 1, 1, 2, 0, 0, 1, 1),
    (Late.key, 1) -> m(1, 2, 2, 0, 2, 2, 1, 5, 0, 0, 2, 2),
    (Late.key, 2) -> m(3, 8, 6, 2, 4, 3, 1, 6, 1, 3, 3, 3),
    (Late.key, 4) -> m(1, 2, 1, 1, 2, 1, 1, 3, 0, 0, 1, 1),
    (Late.key, 5) -> m(1, 2, 2, 0, 2, 2, 1, 5, 0, 0, 2, 2),
    (Late.key, 6) -> cappedMember,
    (Late.key, 7) -> cappedMember,
    (Late.key, 8) -> cappedMember
  )

  /** (windowKey, a, b) -> (weight, first year, last year, representatives with K = 1). */
  val expectedEdges: Map[(String, Int, Int), EdgeView] = Map(
    (All.key, 1, 2) -> EdgeView(2L, 2019, 2021, Vector(wk(1))),
    (All.key, 1, 3) -> EdgeView(1L, 2019, 2019, Vector(wk(1))),
    (All.key, 1, 4) -> EdgeView(1L, 2020, 2020, Vector(wk(2))),
    (All.key, 1, 5) -> EdgeView(1L, 2021, 2021, Vector(wk(5))),
    (All.key, 2, 3) -> EdgeView(1L, 2019, 2019, Vector(wk(1))),
    (All.key, 2, 4) -> EdgeView(1L, 2021, 2021, Vector(wk(3))),
    (All.key, 2, 5) -> EdgeView(1L, 2021, 2021, Vector(wk(5))),
    (Early.key, 1, 2) -> EdgeView(1L, 2019, 2019, Vector(wk(1))),
    (Early.key, 1, 3) -> EdgeView(1L, 2019, 2019, Vector(wk(1))),
    (Early.key, 1, 4) -> EdgeView(1L, 2020, 2020, Vector(wk(2))),
    (Early.key, 2, 3) -> EdgeView(1L, 2019, 2019, Vector(wk(1))),
    (Late.key, 1, 2) -> EdgeView(1L, 2021, 2021, Vector(wk(5))),
    (Late.key, 1, 5) -> EdgeView(1L, 2021, 2021, Vector(wk(5))),
    (Late.key, 2, 4) -> EdgeView(1L, 2021, 2021, Vector(wk(3))),
    (Late.key, 2, 5) -> EdgeView(1L, 2021, 2021, Vector(wk(5)))
  )

  lazy val oracle: Map[String, Oracle.WindowOutcome] =
    windows.map(x => x.key -> Oracle.window(fixture.oracleWorks, x, SparkCap)).toMap

  lazy val recon: Oracle.Recon = Oracle.reconcile(
    fixture.candidates,
    fixture.resolution,
    fixture.oracleWorks,
    SparkCap,
    HadoopCap,
    fixture.removedLines
  )

class AttributionMetricsSuite extends IndependentSparkSuite:
  import F1.*

  private lazy val run: RunOutput = runAnalysis(fixture, params, "f1", Fixtures.runId(1001L))

  private val Incomplete = "INCOMPLETE_EXPANSION_CAP"

  test("S1 oracle reproduces the hand-computed D1 expectations (no Spark involved)") {
    val fromOracle = for
      (key, o) <- oracle.toVector
      (id, x) <- o.metrics.toVector
    yield (key, num(id)) -> Views.metric(x, 1)
    assertEquals(fromOracle.toMap, expectedMetrics)
    val edges = for
      (key, o) <- oracle.toVector
      (_, e) <- o.edges.toVector
    yield (key, num(e.a), num(e.b)) -> Views.edge(e, 1)
    assertEquals(edges.toMap, expectedEdges)
  }

  test("S1 gate fails (exit 4): two EXPANSION_CAP violations, one unexplained repeat (HA2)") {
    assertEquals(run.exitCode, 4, run.gateReasons.mkString("; "))
    assert(!run.gatePassed)
    assertEquals(
      run.completeness,
      Map(All.key -> Incomplete, Early.key -> "COMPLETE", Late.key -> Incomplete)
    )
    val codes = run.violations.map(v => (v._1, v._2, v._3, v._4)).sorted
    val expected = Vector(
      ("EXPANSION_CAP_INCOMPLETE", Some(All.key), None, 1L),
      ("EXPANSION_CAP_INCOMPLETE", Some(Late.key), None, 1L),
      // the extra W05 candidate has no removed duplicate line behind it
      ("UNEXPLAINED_PAIR_DIFFERENCE", None, Some(wk(5)), 1L)
    )
    assertEquals(codes, expected)
    // HA2: an unexplained repeat makes the status UNEXPLAINED_DIFFERENCE, although the distinct
    // pair sets are equal (a separate fact that never overrides the status)
    assertEquals(run.summary("reconciliationStatus").str, "UNEXPLAINED_DIFFERENCE")
    assertEquals(recon.status, "UNEXPLAINED_DIFFERENCE")
    val facts = run.summaryReconciliation
    assertEquals(facts("distinctPairSetsEqual"), 1L, facts.toString)
    assertEquals(facts("onlyInCandidates"), 0L)
    assertEquals(facts("onlyInCanonical"), 0L)
    assertEquals(facts("unexplainedRepeatedCandidates"), 1L)
    assertEquals(facts("danglingCandidates"), 0L)
    assertEquals(facts("duplicateWorkLine"), 3L)
    assertEquals(
      run.violationsByCode,
      Vector(("EXPANSION_CAP_INCOMPLETE", 2L, 2L), ("UNEXPLAINED_PAIR_DIFFERENCE", 1L, 1L))
    )
    // the exact reasons: per code (ascending wire name), then the reconciliation reason
    val handWritten = Vector(
      "integrity violation EXPANSION_CAP_INCOMPLETE: 2 rows, 2 occurrences",
      "integrity violation UNEXPLAINED_PAIR_DIFFERENCE: 1 rows, 1 occurrences",
      "pair reconciliation UNEXPLAINED_DIFFERENCE: onlyInCandidates=0, onlyInCanonical=0, " +
        "unexplainedRepeatedCandidates=1, danglingCandidates=0"
    )
    assertEquals(run.gateReasons, handWritten)
    assertEquals(Oracle.gateReasons(expected.map(v => v._1 -> v._4), recon), handWritten)
  }

  test("S1 window populations: unknown-year work excluded from every window and counted") {
    val summaryWindows = run.summary("windows").arr.toVector
    val got = summaryWindows.map { x =>
      x("windowKey").str -> (x("worksInWindow").num, x("worksCapped").num)
    }
    assertEquals(
      got.toMap,
      Map(All.key -> (5.0, 1.0), Early.key -> (2.0, 0.0), Late.key -> (3.0, 1.0))
    )
    val defs = run.rows("window_definition").map { x =>
      (
        R.lng(x, "canonicalWorks"),
        R.lng(x, "worksInWindow"),
        R.lng(x, "excludedUnknownYear"),
        R.lng(x, "worksOutsideWindow")
      )
    }
    assertEquals(defs.sorted, Vector((6L, 2L, 1L, 3L), (6L, 3L, 1L, 2L), (6L, 5L, 1L, 0L)))
    assertEquals(run.counter("worksExcludedUnknownYear"), Vector(1L))
    assertEquals(run.counter("duplicateWorkLinesRemoved"), Vector(1L))
    // the unknown-year work stays in the unwindowed tables
    val w4 = run.rows("work_node").filter(x => R.str(x, "workId") == wk(4))
    assertEquals(w4.size, 1)
    assertEquals(R.optLng(w4.head, "year"), None)
  }

  test("S1 canonical work nodes: per-work deduplication and observed team (R + U)") {
    val got = run.rows("work_node").map { x =>
      R.str(x, "workId") -> (
        R.optLng(x, "year"),
        R.lng(x, "mentionCount"),
        R.lng(x, "distinctResolvedResearchers"),
        R.lng(x, "duplicateResolvedMentions"),
        R.lng(x, "unresolvedMentions"),
        R.lng(x, "teamObserved")
      )
    }
    assertEquals(got.size, 6, "one node per canonical work (identical duplicate line removed)")
    val expected = Map(
      wk(1) -> (Some(2019L), 3L, 3L, 0L, 0L, 3L),
      wk(2) -> (Some(2020L), 3L, 2L, 1L, 0L, 2L),
      wk(3) -> (Some(2021L), 3L, 2L, 0L, 1L, 3L),
      wk(4) -> (None, 2L, 2L, 0L, 0L, 2L),
      wk(5) -> (Some(2021L), 3L, 3L, 0L, 0L, 3L),
      wk(6) -> (Some(2021L), 5L, 4L, 0L, 1L, 5L)
    )
    assertEquals(got.toMap, expected)
  }

  test("S1 AUTHORED: one edge per (author node, work); unresolved mentions stay mentions") {
    val got = run.rows("authored_edge").map { x =>
      (
        R.str(x, "fromId"),
        R.str(x, "workId"),
        R.lng(x, "mentionCount"),
        R.str(x, "primaryMentionId"),
        R.str(x, "resolution")
      )
    }
    def res(n: Int, w: Int, pos: Int, count: Long = 1L) =
      (r(n), wk(w), count, s"mention:${wk(w)}#$pos", "RESOLVED")
    def unres(w: Int, pos: Int) =
      (s"mention:${wk(w)}#$pos", wk(w), 1L, s"mention:${wk(w)}#$pos", "UNRESOLVED")
    val expected = Vector(
      res(1, 1, 1),
      res(2, 1, 2),
      res(3, 1, 3),
      res(1, 2, 1, 2L),
      res(4, 2, 3),
      res(2, 3, 1),
      res(4, 3, 2),
      unres(3, 3),
      res(1, 4, 1),
      res(3, 4, 2),
      res(1, 5, 1),
      res(2, 5, 2),
      res(5, 5, 3),
      res(2, 6, 1),
      res(6, 6, 2),
      res(7, 6, 3),
      res(8, 6, 4),
      unres(6, 5)
    )
    assertEquals(got.size, 18)
    assertEquals(got.sorted, expected.sorted)
    val conflict = run.rows("authored_edge").filter(x => R.str(x, "fromId") == r(5))
    assertEquals(conflict.map(x => R.optStr(x, "identityStatus")), Vector(Some("CONFLICT")))
  }

  test("S1 D2: the CONFLICT researcher keeps its ID and status; no merge, no promotion") {
    val nodes = run.rows("researcher_node")
    assertEquals(nodes.size, 8)
    val r5 = nodes.filter(x => R.str(x, "researcherId") == r(5))
    assertEquals(r5.map(x => R.str(x, "identityStatus")), Vector("CONFLICT"))
    assert(close(R.dbl(r5.head, "identityConfidence"), 0.5))
    val members = nodes.map(x => num(R.str(x, "researcherId")) -> R.lng(x, "memberMentionCount"))
    assertEquals(
      members.toMap,
      Map(1 -> 5L, 2 -> 4L, 3 -> 2L, 4 -> 2L, 5 -> 1L, 6 -> 1L, 7 -> 1L, 8 -> 1L)
    )
    val metricsR5 = run
      .rows("researcher_collaboration_metrics")
      .filter(x => R.str(x, "researcherId") == r(5))
    assertEquals(metricsR5.map(x => R.str(x, "identityStatus")).distinct, Vector("CONFLICT"))
    val resolution = run.rows("mention_resolution")
    assertEquals(resolution.size, 19)
    assertEquals(resolution.count(x => R.str(x, "status") == "RESOLVED"), 17)
    val unresolved = resolution.filter(x => R.str(x, "status") == "UNRESOLVED")
    assertEquals(
      unresolved.map(x => R.str(x, "mentionId")).sorted,
      Vector(s"mention:${wk(3)}#3", s"mention:${wk(6)}#5")
    )
    assert(unresolved.forall(x => R.optStr(x, "researcherId").isEmpty))
    assertEquals(
      unresolved.map(x => R.str(x, "unresolvedReason")).distinct,
      Vector("NOT_IN_ANY_CANONICAL_RESEARCHER")
    )
    val mentionNodes = run.rows("author_mention_node").map(x => R.str(x, "mentionId")).sorted
    assertEquals(mentionNodes, Vector(s"mention:${wk(3)}#3", s"mention:${wk(6)}#5"))
  }

  test("S1 decision links: three roles from public decisions (HA1); count JOINED only") {
    def id(i: Int): String = Fixtures.decisionId(fixture.decisions(i - 1), fixture)
    val Unres = "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE"
    // (mention, researcher, decision, outcome, role, counterpart), hand-derived:
    //   JOINED 3 (D1 seen from both mentions, D6 issued r1);
    //   ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE 4 (D4 unresolved mention, D8 non-issued
    //   researcher ID, D9 source-author, D10 orcid-record);
    //   CONFLICTING 3 (D3 from both mentions, D7 from the resolved end only);
    //   not linked: D2 and D11 (other researcher), D5 (REJECTED), unresolved endpoints.
    val expected = Vector(
      (mention(1, 1), r(1), id(1), "ACCEPTED", "JOINED", mention(2, 1)),
      (mention(2, 1), r(1), id(1), "ACCEPTED", "JOINED", mention(1, 1)),
      (mention(5, 3), r(5), id(3), "CONFLICT", "CONFLICTING", mention(5, 1)),
      (mention(5, 1), r(1), id(3), "CONFLICT", "CONFLICTING", mention(5, 3)),
      (mention(3, 1), r(2), id(4), "ACCEPTED", Unres, mention(3, 3)),
      (mention(4, 1), r(1), id(6), "ACCEPTED", "JOINED", r(1)),
      (mention(6, 1), r(2), id(7), "CONFLICT", "CONFLICTING", mention(6, 5)),
      (mention(3, 2), r(4), id(8), "ACCEPTED", Unres, r(99)),
      (mention(5, 2), r(2), id(9), "ACCEPTED", Unres, "source-author:openalex:W4300000001#1"),
      (mention(1, 3), r(3), id(10), "ACCEPTED", Unres, "orcid-record:0000-0002-1825-0097")
    ).sorted
    val byRole = expected.groupBy(_._5).map((k, v) => k -> v.size)
    assertEquals(byRole, Map("JOINED" -> 3, Unres -> 4, "CONFLICTING" -> 3))
    val issued = fixture.researchers.map(_.id).toSet
    val fromOracle = Oracle
      .decisionLinks(fixture.oracleDecisions, fixture.resolution, issued)
      .map(l => (l.mentionId, l.researcherId, l.decisionId, l.decision, l.role, l.counterpart))
      .sorted
    assertEquals(fromOracle, expected)
    val got = run.rows("mention_decision_link").map { x =>
      (
        R.str(x, "mentionId"),
        R.str(x, "researcherId"),
        R.str(x, "matchDecisionId"),
        R.str(x, "decision"),
        R.str(x, "linkRole"),
        R.str(x, "counterpartId")
      )
    }
    assertEquals(got.sorted, expected)
    // separate counter: ACCEPTED links whose counterpart is a DBLP mention the lookup could not
    // map (only D4 here: W03#3 is unresolved); r99, source-author and orcid-record do not count
    val unresolvedMention = fromOracle.count(l => l._5 == Unres && Oracle.isMentionRef(l._6))
    assertEquals(unresolvedMention, 1)
    assertEquals(
      run.counter("acceptedLinksCounterpartUnresolvedMention"),
      Vector(unresolvedMention.toLong)
    )
    val counts = run
      .rows("mention_resolution")
      .map(x => R.str(x, "mentionId") -> R.lng(x, "matchDecisionCount"))
      .toMap
    val joined = Map(mention(1, 1) -> 1L, mention(2, 1) -> 1L, mention(4, 1) -> 1L)
    assertEquals(counts.filter(_._2 != 0L), joined)
    assertEquals(counts.size, 19)
  }

  test("S1 layout: windowKey is stored in every file; windowPartition is its path-only copy") {
    val raw = run.rawTable("coauthored_with")
    val names = raw.schema.fieldNames.toSet
    assert(names("windowKey") && names("windowPartition"), names.toString)
    val rows = raw.select("windowKey", "windowPartition").collect().toVector
    assertEquals(rows.size, expectedEdges.size)
    rows.foreach(x => assertEquals(R.str(x, "windowKey"), R.str(x, "windowPartition")))
    // a single partition directory read on its own still carries windowKey (inside the files)
    val dir = Path.of(run.tableDir("coauthored_with"))
    val listing = Files.list(dir)
    val sub =
      try listing.iterator().asScala.toVector
      finally listing.close()
    val partitionDirs = sub.filter(_.getFileName.toString.startsWith("windowPartition="))
    assertEquals(partitionDirs.size, 3)
    partitionDirs.foreach { p =>
      val inFile = spark.read.parquet(p.toString)
      assert(inFile.schema.fieldNames.contains("windowKey"), p.toString)
      assertEquals(inFile.select("windowKey").distinct().count(), 1L, p.toString)
    }
  }

  test("S1 COAUTHORED_WITH: resolved pairs of uncapped works only, A < B, K-bounded") {
    val edges = run.rows("coauthored_with")
    edges.foreach { e =>
      assert(R.str(e, "researcherA") < R.str(e, "researcherB"), s"A < B violated: $e")
      assertEquals(R.lng(e, "representativeWorkLimit"), 1L)
      assertEquals(R.str(e, "supportRef"), "coauthor-edge-support:" + R.str(e, "edgeId"))
      assertEquals(R.str(e, "graphCompleteness"), run.completeness(R.str(e, "windowKey")))
    }
    val got = edges.map { e =>
      (R.str(e, "windowKey"), num(R.str(e, "researcherA")), num(R.str(e, "researcherB"))) ->
        Views.edge(e)
    }
    assertEquals(got.size, expectedEdges.size, "one edge per (pair, window)")
    assertEquals(got.toMap, expectedEdges)
  }

  test("S1 coauthor_edge_support holds the full support list of every edge") {
    val ends = run
      .rows("coauthored_with")
      .map(e => R.str(e, "edgeId") -> (R.str(e, "researcherA"), R.str(e, "researcherB")))
      .toMap
    val support = run.rows("coauthor_edge_support")
    val got = support
      .groupBy(s => (R.str(s, "windowKey"), ends(R.str(s, "edgeId"))))
      .map((k, rows) => k -> rows.map(s => R.str(s, "workId") -> R.lng(s, "year").toInt).sorted)
    val expected = for
      (key, o) <- oracle
      (pair, e) <- o.edges
    yield (key, pair) -> e.support.sorted
    assertEquals(got, expected)
    val perWindow = support.groupBy(s => R.str(s, "windowKey")).map((k, v) => k -> v.size)
    assertEquals(perWindow, Map(All.key -> 8, Early.key -> 4, Late.key -> 4))
  }

  test("S1 researcher metrics: P, T, T_res, T_unres, A, A_res, M, M_res, C, W per window") {
    val rows = run.rows("researcher_collaboration_metrics")
    val got = rows.map { x =>
      (R.str(x, "windowKey"), num(R.str(x, "researcherId"))) -> Views.metric(x)
    }
    assertEquals(got.size, expectedMetrics.size, "absent researchers have no row, never zeros")
    assertEquals(got.toMap, expectedMetrics)
    rows.foreach { x =>
      val p = R.lng(x, "publicationCount").toDouble
      val t = R.lng(x, "coauthorOccurrencesObserved").toDouble
      val tRes = R.lng(x, "coauthorOccurrencesResolved").toDouble
      assert(close(R.dbl(x, "averageCoauthorsObserved"), t / p))
      assert(close(R.dbl(x, "averageCoauthorsResolved"), tRes / p))
      assertEquals(R.str(x, "graphCompleteness"), run.completeness(R.str(x, "windowKey")))
      assertEquals(R.lng(x, "maximumTeamRepresentativeLimit"), 1L)
    }
    def avg(key: String, n: Int): (Double, Double) =
      val x = rows.find(y => R.str(y, "windowKey") == key && R.str(y, "researcherId") == r(n)).get
      (R.dbl(x, "averageCoauthorsObserved"), R.dbl(x, "averageCoauthorsResolved"))
    val checks = Vector(
      avg(All.key, 1) -> (5.0 / 3.0, 5.0 / 3.0),
      avg(All.key, 2) -> (2.5, 2.0),
      avg(All.key, 4) -> (1.5, 1.0),
      avg(Late.key, 2) -> (8.0 / 3.0, 2.0),
      avg(Late.key, 4) -> (2.0, 1.0)
    )
    checks.foreach { (got, want) =>
      assert(close(got._1, want._1) && close(got._2, want._2), s"$got != $want")
    }
  }

  test("S1 D1 identities: T = T_res + T_unres, W = T_res - capped, C <= W; T = W not required") {
    val rows = run.rows("researcher_collaboration_metrics").map(x => Views.metric(x))
    rows.foreach { x =>
      assertEquals(x.t, x.tRes + x.tUnres)
      assertEquals(x.w, x.tRes - x.cappedOcc)
      assert(x.c <= x.w)
      assertEquals(x.c == 0L, x.w == 0L)
    }
    assert(rows.exists(x => x.t != x.w), "the fixture must contain a researcher with T != W")
    Vector(All, Early, Late).foreach { x =>
      val ws =
        run.windowRows("researcher_collaboration_metrics", x.key).map(y => Views.metric(y))
      val weights =
        run.windowRows("coauthored_with", x.key).map(e => R.lng(e, "jointPublicationCount"))
      assertEquals(ws.map(_.w).sum, 2L * weights.sum, s"sum W = 2 x sum weights in ${x.label}")
    }
  }

  test("S1 maximum-team works (full list) and capped works are distributed tables") {
    val got = run.rows("maximum_team_work").map { x =>
      (
        R.str(x, "windowKey"),
        num(R.str(x, "researcherId")),
        R.str(x, "workId"),
        R.lng(x, "coauthorsObserved"),
        R.lng(x, "coauthorsResolved")
      )
    }
    val expected = for
      (key, o) <- oracle.toVector
      (id, x) <- o.metrics.toVector
      work <- x.maxWorks
    yield
      val t = o.teams.find(_.workId == work).get
      (key, num(id), work, x.m, (t.r - 1).toLong)
    assertEquals(got.sorted, expected.sorted)
    assertEquals(
      got.groupBy(_._1).map((k, v) => k -> v.size),
      Map(All.key -> 9, Early.key -> 4, Late.key -> 7)
    )
    val capped = run.rows("capped_work").map { x =>
      (
        R.str(x, "windowKey"),
        R.str(x, "workId"),
        R.lng(x, "year"),
        R.lng(x, "distinctResolvedResearchers"),
        R.lng(x, "maxPairExpansionTeamSize"),
        R.lng(x, "excludedResolvedPairs")
      )
    }
    assertEquals(
      capped.sorted,
      Vector((All.key, wk(6), 2021L, 4L, 3L, 6L), (Late.key, wk(6), 2021L, 4L, 3L, 6L)).sorted
    )
  }

  test("S1 pair reconciliation: classes per candidate; an unexplained repeat is a difference") {
    val got = run.rows("pair_reconciliation")
    assertEquals(got.size, 1)
    val x = got.head
    val view = Vector(
      "candidatesTotal",
      "duplicateWorkLine",
      "unresolvedEndpoint",
      "sameResearcher",
      "cappedWork",
      "eligible",
      "eligibleDistinctTriples",
      "canonicalTriples",
      "matchedTriples",
      "onlyInCandidates",
      "onlyInCanonical",
      "worksNotExpandedByHadoop",
      "hadoopMaxPairExpansionTeamSize",
      "sparkMaxPairExpansionTeamSize",
      "unexplainedRepeatedCandidates",
      "danglingCandidates"
    ).map(f => f -> R.lng(x, f))
    val o = recon
    val fromOracle = Vector(
      o.total,
      o.duplicate,
      o.unresolved,
      o.same,
      o.capped,
      o.eligible,
      o.eligibleDistinct,
      o.canonical,
      o.matched,
      o.onlyCandidates,
      o.onlyCanonical,
      o.notExpanded,
      HadoopCap.toLong,
      SparkCap.toLong,
      o.repeated,
      o.dangling
    )
    // 27 = 26 Hadoop-style candidates + 1 repeat; DUPLICATE_WORK_LINE = 3 (W01's removed line);
    // the repeat of (W05#1, W05#2) is classified by its endpoints (ELIGIBLE: 10 + 1); one
    // unexplained repeat, no dangling candidate (every candidate names a canonical mention)
    val handComputed = Vector(27L, 3L, 6L, 1L, 6L, 11L, 9L, 9L, 9L, 0L, 0L, 0L, 10L, 3L, 1L, 0L)
    assertEquals(fromOracle, handComputed)
    assertEquals(view.map(_._2), handComputed, view.mkString(", "))
    // the distinct pair sets are equal, but the status is decided by all four conditions (HA2)
    assertEquals(R.bool(x, "distinctPairSetsEqual"), true)
    assertEquals(o.distinctPairSetsEqual, true)
    assertEquals(R.str(x, "status"), "UNEXPLAINED_DIFFERENCE")
    assertEquals(o.status, "UNEXPLAINED_DIFFERENCE")
    assertEquals(R.str(x, "status"), o.status)
    assertEquals(run.counter("repeatedCandidatesWithoutDuplicateLine"), Vector(o.repeated))
    assertEquals(run.counter("danglingCandidateGroups"), Vector(o.danglingGroups))
    assertEquals(o.danglingGroups, 0L)
  }

  test("S1 D5: the Topic table is empty with a missing-source reason") {
    val topic = run.exportTable("topic")
    assertEquals(topic("rowCount").num, 0.0)
    assert(topic("emptyReason").str.startsWith("missing source"), topic.toString)
    assertEquals(run.table("topic").count(), 0L)
    run.exportManifest("tables").arr.foreach { t =>
      if t("rowCount").num == 0.0 then
        assert(t.obj.get("emptyReason").exists(_.strOpt.exists(_.nonEmpty)), t.toString)
    }
  }

  // ---------------------------------------------------------------- S6 temporal windows (F4)

  private val Metrics = Vector(
    "PUBLICATION_COUNT" -> false,
    "TOTAL_COAUTHOR_OCCURRENCES" -> false,
    "AVERAGE_COAUTHORS_PER_PAPER" -> false,
    "MAXIMUM_COAUTHORS_ON_ONE_PAPER" -> false,
    "DISTINCT_COAUTHOR_COUNT" -> true,
    "WEIGHTED_DEGREE" -> true
  )

  private def value(x: Oracle.Metric, metric: String): Double = metric match
    case "PUBLICATION_COUNT"              => x.p.toDouble
    case "TOTAL_COAUTHOR_OCCURRENCES"     => x.t.toDouble
    case "AVERAGE_COAUTHORS_PER_PAPER"    => x.a
    case "MAXIMUM_COAUTHORS_ON_ONE_PAPER" => x.m.toDouble
    case "DISTINCT_COAUTHOR_COUNT"        => x.c.toDouble
    case "WEIGHTED_DEGREE"                => x.w.toDouble
    case other                            => throw IllegalArgumentException(other)

  private final case class Delta(
      earlier: Option[Double],
      later: Option[Double],
      delta: Option[Double],
      comparable: Boolean,
      limitations: Vector[String]
  )

  private def deltas: Map[(String, String, String, String), Delta] =
    run
      .rows("temporal_delta")
      .map { x =>
        (
          R.str(x, "subjectId"),
          R.str(x, "metric"),
          R.str(x, "earlierWindowKey"),
          R.str(x, "laterWindowKey")
        ) -> Delta(
          R.optDbl(x, "earlierValue"),
          R.optDbl(x, "laterValue"),
          R.optDbl(x, "delta"),
          R.bool(x, "comparable"),
          R.strs(x, "limitations")
        )
      }
      .toMap

  test("S6 temporal deltas equal the per-window oracle values; absent is None, never 0") {
    val got = deltas
    // window pairs with earlier.start < later.start: (all, late) and (early, late) only
    val pairs = Vector((All, Late), (Early, Late))
    val expected = for
      (e, l) <- pairs
      id <- (oracle(e.key).metrics.keySet ++ oracle(l.key).metrics.keySet).toVector.sorted
      (metric, graph) <- Metrics
    yield
      val ev = oracle(e.key).metrics.get(id).map(value(_, metric))
      val lv = oracle(l.key).metrics.get(id).map(value(_, metric))
      // early/late: same width, no overlap -> comparable; late is incomplete -> C, W are not
      val comparable = e == Early && !graph
      val delta = if comparable then ev.zip(lv).map((a, b) => b - a) else None
      (id, metric, e.key, l.key) -> (ev, lv, delta, comparable, graph)
    assertEquals(got.size, 96)
    assertEquals(got.keySet, expected.map(_._1).toSet)
    expected.foreach { (k, want) =>
      val (ev, lv, delta, comparable, graph) = want
      val g = got(k)
      assert(closeOpt(g.earlier, ev), s"$k earlier ${g.earlier} != $ev")
      assert(closeOpt(g.later, lv), s"$k later ${g.later} != $lv")
      assert(closeOpt(g.delta, delta), s"$k delta ${g.delta} != $delta")
      assertEquals(g.comparable, comparable, k.toString)
      if graph then assert(g.limitations.contains("INCOMPLETE_GRAPH"), s"$k ${g.limitations}")
      assertEquals(g.limitations.isEmpty, comparable, s"$k ${g.limitations}")
    }
  }

  test("S6 explicit deltas: early -> late") {
    val got = deltas
    def at(n: Int, metric: String) = got((r(n), metric, Early.key, Late.key))
    assertEquals(at(1, "PUBLICATION_COUNT").delta, Some(-1.0))
    assertEquals(at(1, "TOTAL_COAUTHOR_OCCURRENCES").delta, Some(-1.0))
    assert(closeOpt(at(1, "AVERAGE_COAUTHORS_PER_PAPER").delta, Some(0.5)))
    assert(closeOpt(at(2, "AVERAGE_COAUTHORS_PER_PAPER").delta, Some(8.0 / 3.0 - 2.0)))
    // r3 has no work in "late": absent (None), never 0, and no delta
    assertEquals(at(3, "PUBLICATION_COUNT"), Delta(Some(1.0), None, None, true, Vector.empty))
    // r5 has no work in "early"
    assertEquals(at(5, "PUBLICATION_COUNT").earlier, None)
    assertEquals(at(5, "PUBLICATION_COUNT").later, Some(1.0))
    // C and W of an incomplete window are not compared
    val c = at(1, "DISTINCT_COAUTHOR_COUNT")
    assertEquals((c.earlier, c.later, c.delta, c.comparable), (Some(3.0), Some(2.0), None, false))
  }

  test("S6 additivity is asserted for the non-overlapping partition early + late") {
    assertEquals(run.counter("additivityPartitionChecked"), Vector(1L))
    assertEquals(run.counter("additivityMismatches"), Vector(0L))
    assert(!run.violations.exists(_._1 == "WINDOW_POPULATION_MISMATCH"))
    // the oracle agrees: works and every researcher's P add up over the partition
    val partWorks = oracle(Early.key).teams.size + oracle(Late.key).teams.size
    assertEquals(partWorks, oracle(All.key).teams.size)
    oracle(All.key).metrics.foreach { (id, x) =>
      val parts = Vector(Early, Late).map(w => oracle(w.key).metrics.get(id).fold(0L)(_.p)).sum
      assertEquals(parts, x.p, id)
    }
  }
