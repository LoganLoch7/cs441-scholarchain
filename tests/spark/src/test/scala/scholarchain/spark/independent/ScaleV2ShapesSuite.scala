package scholarchain.spark.independent

import scala.jdk.CollectionConverters.*

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.{col, concat, lit, map}

import scholarchain.core.enums.EdgeClass
import scholarchain.spark.{AnalysisContext, RunCollaborationAnalysis}
import scholarchain.spark.jobs.{Enrichment, Integrity, Invariants}
import scholarchain.spark.output.Tables

import Fixtures.{FResearcher, FWork, Fixture, Params, scId}
import ScaleOracle.Violation

/** SYNTHETIC fixture FI (HA5 integrity-v2 producers), one window "all known years" = 2020:
  *   - W01: triangle r1 r2 r3 (clean);
  *   - W02: four mentions r4..r7, ABOVE the Hadoop cap 3 (so no Hadoop candidate and no canonical
  *     triple), plus the extra candidate (W02#1, W02#2) TWICE: the first is an ELIGIBLE triple only
  *     in the candidates, the second an unexplained repeat -> ONE work with TWO reconciliation
  *     causes (only-in-candidates 1, unexplained-repeat 1);
  *   - W03: r1 r8, plus the extra candidate (W03#1, W03#9): W03#9 is no canonical mention ->
  *     reconciliation.dangling-candidate (count 1);
  *   - r8 additionally lists two members W99#1, W99#2 that no work has -> canonical.dangling-member
  *     (subject r8, count 2).
  *
  * Expected values are derived from SPEC-P6-SCALE-V2 section 3 by hand and cross-checked with the
  * independent reconciliation oracle ([[Oracle.reconcile]]).
  */
object FI:
  def r(n: Int): String = scId(n)
  def wk(n: Int): String = f"dblp:conf/tefi/W$n%02d"
  val All: Oracle.Window = Oracle.Window("all known years", 2020, 2020)
  val SparkCap = 4
  val HadoopCap = 3

  val fixture: Fixture = Fixture(
    works = Vector(
      FWork(wk(1), Some(2020), Vector(1, 2, 3).map(n => Some(r(n)))),
      FWork(wk(2), Some(2020), Vector(4, 5, 6, 7).map(n => Some(r(n)))),
      FWork(wk(3), Some(2020), Vector(1, 8).map(n => Some(r(n))))
    ),
    researchers = (1 to 8).toVector.map(n => FResearcher(r(n))),
    hadoopCap = HadoopCap,
    runSeed = 61,
    extraCandidates = Vector((wk(2), 1, 2), (wk(2), 1, 2), (wk(3), 1, 9)),
    extraMembers = Map(r(8) -> Vector(s"mention:${wk(99)}#1", s"mention:${wk(99)}#2"))
  )
  val params: Params = Params(Vector(All), cap = SparkCap)

  val recon: Oracle.Recon = Oracle.reconcile(
    fixture.candidates,
    fixture.resolution,
    fixture.oracleWorks,
    SparkCap,
    HadoopCap,
    fixture.removedLines
  )

  def graph: Oracle.OGraph = Oracle.window(fixture.oracleWorks, All, SparkCap).graph

  private def subj(cause: String, s: String, n: Long) =
    Violation(ScaleOracle.Causes(cause).code, cause, None, None, Some(s), n, "")

  /** The expected integrity rows (detail not compared here), before any community row. */
  val reconciliationAndCanonical: Vector[Violation] = Vector(
    subj("reconciliation.only-in-candidates", wk(2), 1L),
    subj("reconciliation.unexplained-repeat", wk(2), 1L),
    subj("reconciliation.dangling-candidate", wk(3), 1L),
    subj("canonical.dangling-member", r(8), 2L)
  )

/** SYNTHETIC fixture FL (LPA exactness through Spark), self weight 0, iteration cap 3:
  *   - 2001: K2 r1 r2 (period-2 oscillation);
  *   - 2002: star r10 with leaves r11..r15;
  *   - 2003: triangle r20 r21 r22 (fixed point exactly at update 3 = the cap);
  *   - 2004: hub star r100 with 300 leaves r101..r400 (k-core and degree hub);
  *   - "all known years" 2001-2004 holds all four (one disconnected graph).
  */
object FL:
  def r(n: Int): String = scId(n)
  def wk(n: Int): String = f"dblp:conf/tefl/W$n%04d"
  val All: Oracle.Window = Oracle.Window("all known years", 2001, 2004)
  val Years: Vector[Oracle.Window] = (2001 to 2004).toVector.map(y => Oracle.Window(s"y$y", y, y))
  val windows: Vector[Oracle.Window] = All +: Years
  val Cap = 3
  val SparkCap = 4

  private val teams: Vector[(Int, Vector[Int])] =
    Vector(2001 -> Vector(1, 2)) ++
      (11 to 15).map(l => 2002 -> Vector(10, l)) ++
      Vector(2003 -> Vector(20, 21, 22)) ++
      (101 to 400).map(l => 2004 -> Vector(100, l))

  val fixture: Fixture = Fixture(
    works = teams.zipWithIndex.map { case ((y, t), i) =>
      FWork(wk(i + 1), Some(y), t.map(n => Some(r(n))))
    },
    researchers = teams.flatMap(_._2).distinct.sorted.map(n => FResearcher(r(n))),
    hadoopCap = 10,
    runSeed = 62
  )

  def params(lookback: Int): Params = Params(
    windows,
    cap = SparkCap,
    selfWeight = 0.0,
    communityCap = Cap,
    lookback = lookback,
    componentCap = 30,
    kcoreCap = 30
  )

  def graph(w: Oracle.Window): Oracle.OGraph =
    Oracle.window(fixture.oracleWorks, w, SparkCap).graph

class ScaleV2ShapesSuite extends IndependentSparkSuite:
  private lazy val fi1: RunOutput = withPartitions("1")(
    runAnalysis(FI.fixture, FI.params, "fi-1", Fixtures.runId(6101L))
  )
  // another layout: 7 shuffle partitions and at most 2 rows per Parquet file
  private lazy val fi7: RunOutput = withPartitions("7") {
    val p = FI.params.copy(rowsPerFile = Some(2L))
    runAnalysis(FI.fixture, p, "fi-7", Fixtures.runId(6102L))
  }
  private lazy val fl1: RunOutput =
    runAnalysis(FL.fixture, FL.params(1), "fl-1", Fixtures.runId(6201L))
  private lazy val fl2: RunOutput =
    runAnalysis(FL.fixture, FL.params(2), "fl-2", Fixtures.runId(6202L))

  // logical-content-v2 recomputed once per run (problems, table -> (rows, digest))
  private lazy val fi1Logical = ExportEvidence.logicalProblems(fi1)
  private lazy val fi7Logical = ExportEvidence.logicalProblems(fi7)

  private def withPartitions[A](n: String)(body: => A): A =
    val key = "spark.sql.shuffle.partitions"
    val previous = spark.conf.getOption(key)
    try
      spark.conf.set(key, n)
      body
    finally previous.fold(spark.conf.unset(key))(v => spark.conf.set(key, v))

  private def v2Rows(run: RunOutput): Vector[Violation] =
    run.rows("integrity_violation").map { x =>
      Violation(
        R.str(x, "code"),
        R.str(x, "cause"),
        R.optStr(x, "windowKey"),
        R.optStr(x, "scope"),
        R.optStr(x, "subjectId"),
        R.lng(x, "count"),
        R.str(x, "detail")
      )
    }

  private def sortedNoDetail(vs: Seq[Violation]): Vector[Violation] =
    vs.map(_.copy(detail = "")).toVector.sortBy(_.key.toString)

  /** FI expected rows: the four reconciliation/canonical rows plus one community row iff the
    * independent LPA does not converge (precondition computed, never assumed).
    */
  private lazy val fiExpected: Vector[Violation] =
    val p = FI.params
    val lpa = ScaleOracle.lpaExact(FI.graph, p.selfWeight, p.communityCap, p.lookback)
    val community = Option.when(lpa.status != "CONVERGED")(
      Violation(
        "COMMUNITY_UNCONVERGED",
        "communities.unconverged",
        Some(FI.All.key),
        None,
        None,
        1L,
        Oracle.communityDetail(lpa.status, lpa.iterations, p.communityCap, p.lookback)
      )
    )
    FI.reconciliationAndCanonical ++ community

  // ---------------------------------------------------------------- integrity v2 (SPEC 3)

  test("IV2 FI preconditions: the independent reconciliation oracle agrees with the hand values") {
    val o = FI.recon
    assertEquals(
      (o.onlyCandidates, o.onlyCanonical, o.repeated, o.dangling, o.status),
      (1L, 0L, 1L, 1L, "UNEXPLAINED_DIFFERENCE")
    )
    val lpa = ScaleOracle.lpaExact(FI.graph, 1.0, FI.params.communityCap, FI.params.lookback)
    assertEquals(lpa.status, "CONVERGED")
  }

  test("IV2 exact integrity rows: causes, scopes, subjects and counts; keys unique") {
    val got = v2Rows(fi1)
    assertEquals(sortedNoDetail(got), sortedNoDetail(fiExpected), fi1.gateReasons.mkString("; "))
    got.foreach { v =>
      assertEquals(ScaleOracle.registryProblems(v), Vector.empty, v.toString)
      assert(v.detail.trim.nonEmpty && v.detail.length <= 256, v.toString)
    }
    // one work, two reconciliation causes: two rows with distinct keys, never merged
    val w2 = got.filter(_.subject.contains(FI.wk(2)))
    assertEquals(
      w2.map(_.cause).sorted,
      Vector("reconciliation.only-in-candidates", "reconciliation.unexplained-repeat")
    )
    assertEquals(got.map(_.key).distinct.size, got.size, "a key occurs twice")
    // aggregating identical complete keys is the identity on an aggregated table
    assertEquals(sortedNoDetail(ScaleOracle.aggregate(got)), sortedNoDetail(got))
    // community rows (if any) carry the exact HA2 detail
    fiExpected.filter(_.code == "COMMUNITY_UNCONVERGED").foreach { e =>
      assert(got.exists(g => g.key == e.key && g.detail == e.detail), e.toString)
    }
  }

  test("IV2 per-cause totals equal pair-reconciliation-v1 (SPEC 3.4)") {
    val got = v2Rows(fi1)
    def total(cause: String) = got.filter(_.cause == cause).map(_.count).sum
    val x = fi1.rows("pair_reconciliation").head
    assertEquals(total("reconciliation.only-in-candidates"), R.lng(x, "onlyInCandidates"))
    assertEquals(total("reconciliation.only-in-canonical"), R.lng(x, "onlyInCanonical"))
    assertEquals(
      total("reconciliation.unexplained-repeat"),
      R.lng(x, "unexplainedRepeatedCandidates")
    )
    assertEquals(total("reconciliation.dangling-candidate"), R.lng(x, "danglingCandidates"))
    val o = FI.recon
    assertEquals(
      Vector(o.onlyCandidates, o.onlyCanonical, o.repeated, o.dangling),
      Vector(
        "reconciliation.only-in-candidates",
        "reconciliation.only-in-canonical",
        "reconciliation.unexplained-repeat",
        "reconciliation.dangling-candidate"
      ).map(total)
    )
    assertEquals(R.str(x, "status"), o.status)
  }

  test("IV2 per-(code, cause) and per-code summaries, gate reasons and exit code") {
    val byCause = fi1.summary("integrityViolationsByCause").arr.toVector.map { c =>
      (c("code").str, c("cause").str, c("rows").num.toLong, c("occurrences").num.toLong)
    }
    assertEquals(byCause, ScaleOracle.byCause(fiExpected))
    val byCode = fiExpected
      .groupBy(_.code)
      .toVector
      .sortBy(_._1)
      .map((c, vs) => (c, vs.size.toLong, vs.map(_.count).sum))
    assertEquals(fi1.violationsByCode, byCode)
    val reasons = Oracle.gateReasons(fiExpected.map(v => v.code -> v.count), FI.recon)
    assertEquals(fi1.gateReasons, reasons)
    assertEquals(fi1.gatePassed, false)
    assertEquals(fi1.exitCode, 4, reasons.mkString("; "))
  }

  test("IV2 v1 field mapping: v2 rows projected to (code, window, subject) give the v1 view") {
    // graph-integrity-violation-v1 had one row per (code, windowKey, subjectId) with the summed
    // count (and MALFORMED_REFERENCE as one count-2 row per decision). Projecting v2 rows onto
    // that key and summing is the documented mapping; for FI the v1-era expectation is:
    val v1View = v2Rows(fi1)
      .groupBy(v => (v.code, v.window, v.subject))
      .toVector
      .map((k, vs) => (k._1, k._2, k._3, vs.map(_.count).sum))
      .sortBy(_.toString)
    val community = fiExpected
      .filter(_.code == "COMMUNITY_UNCONVERGED")
      .map(v => (v.code, v.window, Option.empty[String], 1L))
    val expected: Vector[(String, Option[String], Option[String], Long)] = Vector(
      ("DANGLING_ENDPOINT", None, Some(FI.r(8)), 2L),
      ("DANGLING_ENDPOINT", None, Some(FI.wk(3)), 1L),
      ("UNEXPLAINED_PAIR_DIFFERENCE", None, Some(FI.wk(2)), 2L)
    ) ++ community
    assertEquals(v1View, expected.sortBy(_.toString))
  }

  // ---------------------------------------------------------------- manifest v2, files, digests

  private def assertEvidence(
      run: RunOutput,
      logical: (Vector[String], Map[String, (Long, String)])
  ): Unit =
    assertEquals(ExportEvidence.fileProblems(run), Vector.empty)
    assertEquals(ExportEvidence.inputProblems(run), Vector.empty)
    assertEquals(logical._1, Vector.empty)
    // repair-01: 34 earlier tables + 3 structure tables (set and order checked by logicalProblems)
    assertEquals(logical._2.size, 37)
    assertEquals(logical._2.keySet, ExportEvidence.Codecs.keySet)

  test("EX2 export-manifest-v2, _checksums, file sets, input labels, logical-content-v2 (1 part)") {
    assertEvidence(fi1, fi1Logical)
    val p = fi1.runManifest("parameters")
    assertEquals(p("spark.logicalContentDigestVersion").str, "logical-content-v2")
    assertEquals(p("spark.inputChecksumAlgorithm").str, "file-set-sha256-v1")
    assertEquals(p("spark.fileChecksumSource").str, "executor-readback-sha256")
    assertEquals(p("spark.rowsPerFileLayout").str, "legacy-one-file-per-window")
    assert(!p.obj.contains("spark.rowsPerFile"), "absent --rows-per-file is not recorded")
    val declared = fi1.runManifest("outputSchemaVersions").arr.map(_.str).toSet
    Vector(
      "graph-integrity-violation-v2",
      "export-manifest-v2",
      "file-checksum-v1",
      "graph-edge-v2",
      "graph-edge-evidence-v1"
    ).foreach(v => assert(declared.contains(v), v))
    assert(!declared.contains("graph-integrity-violation-v1"))
    // legacy layout: at most one file per (table, partition)
    ExportEvidence.checksumRows(fi1).groupBy(c => (c.table, c.partition)).foreach { (k, cs) =>
      assert(cs.size <= 1, s"$k has ${cs.size} files")
    }
  }

  test("EX2 the same evidence holds with 7 partitions and at most 2 rows per file") {
    assertEvidence(fi7, fi7Logical)
    val p = fi7.runManifest("parameters")
    assertEquals(p("spark.rowsPerFile").str, "2")
    assertEquals(p("spark.rowsPerFileLayout").str, "at-most-2-rows-per-file")
    val rows = ExportEvidence.checksumRows(fi7)
    rows.foreach(c => assert(c.rowCount <= 2L, s"${c.path} holds ${c.rowCount} rows"))
    rows.groupBy(c => (c.table, c.partition)).foreach { (k, cs) =>
      val n = cs.map(_.rowCount).sum
      assert(cs.size.toLong >= (n + 1L) / 2L, s"$k: ${cs.size} files for $n rows")
    }
    assert(rows.exists(_.rowCount == 2L), "some file is full")
  }

  test("EX2 logical rows and logical-content-v2 are invariant across layouts and run IDs") {
    assertEquals(fi7Logical._2, fi1Logical._2)
    ExportEvidence.Codecs.keys.toVector.sorted.foreach { t =>
      assertEquals(ExportEvidence.lines(fi7, t), ExportEvidence.lines(fi1, t), t)
    }
    assertEquals(sortedNoDetail(v2Rows(fi7)), sortedNoDetail(v2Rows(fi1)))
    // the published digests agree too (manifest), and with the recomputation
    def published(r: RunOutput) = r
      .exportManifest("tables")
      .arr
      .toVector
      .map(t => t("tableName").str -> t("logicalContentDigest").str)
    assertEquals(published(fi7).toMap, published(fi1).toMap)
    assertEquals(published(fi1).toMap, fi1Logical._2.map((k, v) => k -> v._2))
  }

  test("EX2 unchanged-schema tables equal the oracle by logical rows (edges, metrics)") {
    // the v1-era expectations of the oracle (they matched i01-i08-shaped outputs); compared on the
    // run-independent fields of each row (provenance excluded)
    val o = Oracle.window(FI.fixture.oracleWorks, FI.All, FI.SparkCap)
    val edges = fi1.windowRows("coauthored_with", FI.All.key).map { x =>
      (R.str(x, "researcherA"), R.str(x, "researcherB")) -> Views.edge(x)
    }
    assertEquals(edges.toMap, o.edges.map((k, e) => k -> Views.edge(e, 2)))
    assertEquals(edges.size, o.edges.size)
    val metrics = fi1.windowRows("researcher_collaboration_metrics", FI.All.key).map { x =>
      R.str(x, "researcherId") -> Views.metric(x)
    }
    assertEquals(metrics.toMap, o.metrics.map((k, m) => k -> Views.metric(m, 2)))
    assertEquals(metrics.size, o.metrics.size)
  }

  test("CMP the logical-row comparison tool: equal layouts give 0, different data gives 3") {
    val same = tmpRoot.resolve("compare-fi1-fi7.json")
    assertEquals(CompareLogicalRows.compareRuns(spark, fi1.out, fi7.out, same), 0)
    val doc = ujson.read(java.nio.file.Files.readString(same))
    assertEquals(doc("allEqual").bool, true)
    val tables = doc("tables").arr.toVector
    assertEquals(tables.size, 37)
    assertEquals(tables.map(_("table").str).toSet, ExportEvidence.Codecs.keySet)
    tables.foreach { t =>
      assertEquals(t("mode").str, "lines", t.toString)
      assertEquals(t("comparison")("equal").bool, true, t.toString)
    }
    // a different fixture: not equal, with samples on both sides, exit 3; never overwrites
    val other = tmpRoot.resolve("compare-fi1-fl1.json")
    assertEquals(CompareLogicalRows.compareRuns(spark, fi1.out, fl1.out, other), 3)
    val d = ujson.read(java.nio.file.Files.readString(other))
    assertEquals(d("allEqual").bool, false)
    val metrics = d("tables").arr.find(_("table").str == "researcher_collaboration_metrics").get
    assert(metrics("comparison")("samplesOnlyInA").arr.nonEmpty)
    assert(metrics("comparison")("samplesOnlyInB").arr.nonEmpty)
    assertEquals(d("manifest")("equal").bool, false)
    intercept[java.nio.file.FileAlreadyExistsException](
      CompareLogicalRows.compareRuns(spark, fi1.out, fl1.out, other)
    )
  }

  // ---------------------------------------------------------------- repair-01 outputs

  test("R01 FI (gate failed, exit 4): no consumer-handoff descriptor; structure tables verified") {
    assertEquals(fi1.exitCode, 4)
    Vector(fi1, fi7).foreach { r =>
      assertEquals(StructureEvidence.noHandoffProblems(r), Vector.empty)
      assertEquals(StructureEvidence.componentWindowProblems(r), Vector.empty)
      assertEquals(StructureEvidence.temporalStructureProblems(r), Vector.empty)
      assertEquals(StructureEvidence.summaryProblems(r), Vector.empty)
    }
    assertEquals(ExportEvidence.repairEra(fi1.runManifest), Right(true))
  }

  test("R01 FL (5 windows, unconverged communities): job 4 and 9s recomputed from the run") {
    Vector(fl1 -> 1, fl2 -> 2).foreach { (run, lookback) =>
      val clue = s"FL L=$lookback"
      assertEquals(StructureEvidence.componentWindowProblems(run), Vector.empty, clue)
      assertEquals(StructureEvidence.temporalStructureProblems(run), Vector.empty, clue)
      assertEquals(StructureEvidence.summaryProblems(run), Vector.empty, clue)
      assertEquals(StructureEvidence.noHandoffProblems(run), Vector.empty, clue)
      // every configured pair (earlier.start < later.start) has one comparison row; with some
      // community window unconverged in every pair (the oracle preconditions of the LPA tests),
      // every row is non-comparable and carries UNCONVERGED_INPUT
      val pairs = for
        e <- FL.windows
        l <- FL.windows
        if e.start < l.start
      yield (e, l)
      assertEquals(pairs.size, 9, clue)
      val (rows, rejected) = StructureEvidence.records(run, "window_partition_comparison")
      assertEquals(rejected, Vector.empty, clue)
      assertEquals(rows.size, pairs.size, clue)
      pairs.foreach { (e, l) =>
        val statuses = Vector(e, l).map { w =>
          ScaleOracle.lpaExact(FL.graph(w), 0.0, FL.Cap, lookback).status
        }
        val row = rows
          .find(r => r("earlierWindowKey").str == e.key && r("laterWindowKey").str == l.key)
          .getOrElse(fail(s"$clue: no row for (${e.label}, ${l.label})"))
        if statuses.exists(_ != "CONVERGED") then
          assertEquals(row("comparable").bool, false, s"$clue ${e.label} ${l.label}")
          val limitations = row("limitations").arr.map(_.str).toSet
          assert(limitations.contains("UNCONVERGED_INPUT"), s"$clue $limitations")
        // population from the oracle graphs (component membership = every window node)
        val (ne, nl) = (FL.graph(e).nodes.toSet, FL.graph(l).nodes.toSet)
        val both = ne.intersect(nl)
        assertEquals(
          Vector("researchersEarlier", "researchersLater", "researchersInBoth")
            .map(k => StructureEvidence.optLong(row, k)),
          Vector(ne.size, nl.size, both.size).map(n => Option(n.toLong)),
          s"$clue ${e.label} ${l.label}"
        )
      }
      // researcher_structure_change: one row per researcher present in both windows of each pair
      val expectedRows = pairs.map { (e, l) =>
        FL.graph(e).nodes.toSet.intersect(FL.graph(l).nodes.toSet).size
      }.sum
      assertEquals(
        StructureEvidence.rowCount(run, "researcher_structure_change"),
        expectedRows.toLong,
        clue
      )
    }
  }

  // ---------------------------------------------------------------- direct job calls

  private def context(k: Int): AnalysisContext =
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
      "--kcore-iteration-cap" -> "30",
      "--community-self-weight" -> "1.0",
      "--community-iteration-cap" -> "20",
      "--community-cycle-lookback" -> "4",
      "--path-max-depth" -> "4",
      "--path-sample-size" -> "10",
      "--path-sample-seed" -> "1",
      "--effective-diameter-percentile" -> "0.9",
      "--exact-path-max-scope-size" -> "100",
      "--data-scope" -> "SYNTHETIC_FIXTURE",
      "--scratch-candidate" -> "true",
      "--edge-evidence-representative-limit" -> k.toString
    ).flatMap((key, v) => Vector(key, v))
    RunCollaborationAnalysis.parseArgs(args) match
      case Right(a) =>
        AnalysisContext(
          Fixtures.runId(6301L),
          Vector(Fixtures.runId(6302L)),
          a.params,
          10,
          4,
          a.exactPathMaxScopeSize,
          Vector.empty
        )
      case Left(errs) => fail(errs.mkString("; "))

  /** Runs `body` and unpersists exactly the RDDs it persisted (direct job calls). */
  private def released[A](body: => A): A =
    val sc = spark.sparkContext
    val before = sc.getPersistentRDDs.keySet.toSet
    try body
    finally
      sc.getPersistentRDDs.toVector
        .filterNot((id, _) => before.contains(id))
        .foreach((_, rdd) => rdd.unpersist(blocking = true))

  /** A frame of `table`'s descriptor; unnamed columns are null. */
  private def frame(table: String, rows: Seq[Map[String, Any]]): DataFrame =
    val struct = Tables.byName(table).struct
    val data = rows.map(m => Row.fromSeq(struct.fieldNames.toSeq.map(f => m.getOrElse(f, null))))
    spark.createDataFrame(data.asJava, struct)

  private type Found = (String, String, Option[String], String, Long)

  private def violationRows(df: DataFrame): Vector[Found] =
    df.select("code", "cause", "scope", "subjectId", "count")
      .collect()
      .toVector
      .map { x =>
        (
          R.str(x, "code"),
          R.str(x, "cause"),
          R.optStr(x, "scope"),
          R.str(x, "subjectId"),
          R.lng(x, "count")
        )
      }
      .sortBy(_.toString)

  test(
    "IV2 Invariants: one dangling-reference row per referencing column; same subject kept apart"
  ) {
    // r7 is dangling in coauthored_with.researcherA AND in the metrics table; r9 twice in
    // researcherB. Only r1 is a researcher node. Every other table is empty.
    val (r1, r7, r9) = (FI.r(1), FI.r(7), FI.r(9))
    val tables = Tables.all.map(t => t.name -> frame(t.name, Vector.empty)).toMap ++ Map(
      "researcher_node" -> frame("researcher_node", Vector(Map("researcherId" -> r1))),
      "coauthored_with" -> frame(
        "coauthored_with",
        Vector(
          Map("researcherA" -> r1, "researcherB" -> r9, "edgeId" -> "te:e1"),
          Map("researcherA" -> r7, "researcherB" -> r9, "edgeId" -> "te:e2")
        )
      ),
      "researcher_collaboration_metrics" -> frame(
        "researcher_collaboration_metrics",
        Vector(Map("researcherId" -> r7), Map("researcherId" -> r1))
      )
    )
    val dangling = "invariants.dangling-reference"
    val expected: Vector[Found] = Vector(
      ("DANGLING_ENDPOINT", dangling, Some("coauthored_with.researcherA"), r7, 1L),
      ("DANGLING_ENDPOINT", dangling, Some("coauthored_with.researcherB"), r9, 2L),
      ("DANGLING_ENDPOINT", dangling, Some("researcher_collaboration_metrics.researcherId"), r7, 1L)
    ).sortBy(_.toString)
    released {
      val ctx = context(8)
      val found = Invariants.check(ctx, tables)
      assertEquals(violationRows(found), expected)
      // the production aggregation keeps the three keys apart (same code and subject r7 twice)
      val merged = Integrity.aggregate(found)
      Integrity.assertUniqueKeys(merged)
      assertEquals(violationRows(merged), expected)
      // a repeated IDENTICAL complete key (the same rows twice) is merged with summed counts
      val doubled = Integrity.aggregate(found.unionByName(found))
      assertEquals(violationRows(doubled), expected.map(e => e.copy(_5 = e._5 * 2)))
      Integrity.assertUniqueKeys(doubled)
      intercept[IllegalStateException](Integrity.assertUniqueKeys(found.unionByName(found)))
      // every row is a valid graph-integrity-violation-v2 record (core codec)
      merged.collect().foreach { x =>
        val line = ExportEvidence.canonicalLine("integrity_violation", x)
        assert(line.isRight, line.toString)
      }
    }
  }

  // ---------------------------------------------------------------- graph-edge-v2 (SPEC 5)

  /** A valid ORCID iD (ISO 7064 MOD 11-2 check character) in the 0000-0002 block. */
  private def orcid(n: Int): String =
    val base = f"00000002$n%07d"
    var total = 0
    base.foreach(c => total = (total + (c - '0')) * 2)
    val result = (12 - total % 11) % 11
    val d = base + (if result == 10 then "X" else result.toString)
    s"${d.substring(0, 4)}-${d.substring(4, 8)}-${d.substring(8, 12)}-${d.substring(12, 16)}"

  private def evidence(n: Int): String = s"orcid-record:${orcid(n)}"

  private val Inst1 = "institution:ror:03bqmcz70"
  private val Inst2 = "institution:ror:05dxps055"
  private val Policy = "spark-enrichment-v1"
  private val Hub = 600

  /** (from, to) -> evidence IDs: a hub edge of 1000 evidence IDs, a 3-evidence edge, a 1-evidence
    * edge; the hub's first 10 triples are repeated (a repeated source record is one evidence row).
    */
  private def triples(extra: Seq[(String, String, String)]): Vector[(String, String, String)] =
    val hub = (1 to Hub).map(i => (FI.r(1), Inst1, evidence(i)))
    val small = (Hub + 1 to Hub + 3).map(i => (FI.r(2), Inst1, evidence(i)))
    (hub ++ hub.take(10) ++ small ++ Vector((FI.r(1), Inst2, evidence(Hub + 4))) ++ extra).toVector

  private def affiliation(k: Int, ts: Vector[(String, String, String)]) =
    val schema = org.apache.spark.sql.types.StructType(
      Vector("fromId", "toId", "evidenceId")
        .map(n => org.apache.spark.sql.types.StructField(n, org.apache.spark.sql.types.StringType))
    )
    val df = spark.createDataFrame(ts.map((a, b, c) => Row(a, b, c)).asJava, schema)
    val (edges, side) = Enrichment.edgesV2(
      context(k),
      df,
      EdgeClass.AFFILIATED_WITH,
      Policy,
      map(
        lit("assertionBasis"),
        lit("ORCID_EMPLOYMENT_RECORD"),
        lit("temporalScope"),
        lit("NOT_PUBLICATION_TIME"),
        lit("label"),
        lit("ORCID-asserted employment affiliation; not an affiliation at publication time")
      ),
      concat(lit("orcid-employment:"), col("fromId"), lit("|"), col("toId")),
      Tables.AffiliatedWithT,
      Tables.AffiliatedWithEvidenceT
    )
    (edges.collect().toVector, side.collect().toVector)

  /** Checks every graph-edge-v2 row and the side table against the oracle; returns edge rows. */
  private def checkEdges(k: Int, ts: Vector[(String, String, String)]): Map[(String, String), Row] =
    val (edges, side) = affiliation(k, ts)
    val evidenceOf = ts.groupMap(t => (t._1, t._2))(_._3).map((e, ids) => e -> ids.distinct)
    assertEquals(edges.size, evidenceOf.size)
    val byTuple = edges.map(x => (R.str(x, "fromId"), R.str(x, "toId")) -> x).toMap
    evidenceOf.foreach { case ((from, to), ids) =>
      val x = byTuple((from, to))
      val id = ScaleOracle.edgeIdV2("AFFILIATED_WITH", from, to, Policy, None)
      assertEquals(R.str(x, "edgeId"), id)
      assertEquals(R.str(x, "edgeType"), "AFFILIATED_WITH")
      assertEquals(R.optStr(x, "windowKey"), None)
      assertEquals(R.str(x, "policyVersion"), Policy)
      assertEquals(R.lng(x, "evidenceCount"), ids.size.toLong, "full count, never truncated")
      assertEquals(R.lng(x, "representativeLimit"), k.toLong)
      assertEquals(R.strs(x, "representativeEvidenceIds"), ScaleOracle.representatives(ids, k))
      assertEquals(R.str(x, "evidenceSetDigest"), ScaleOracle.evidenceSet(ids))
      assertEquals(R.str(x, "evidenceRef"), "graph-edge-evidence:" + id)
      val line = ExportEvidence.canonicalLine("affiliated_with", x)
      assert(line.isRight, line.toString)
    }
    // the side table: exactly one row per distinct (edgeId, evidenceId), complete
    val expectedSide = evidenceOf.toVector.flatMap { case ((from, to), ids) =>
      val id = ScaleOracle.edgeIdV2("AFFILIATED_WITH", from, to, Policy, None)
      ids.map(id -> _)
    }
    val gotSide = side.map(x => R.str(x, "edgeId") -> R.str(x, "evidenceId"))
    assertEquals(gotSide.size, expectedSide.size)
    assertEquals(gotSide.toSet, expectedSide.toSet)
    side.foreach { x =>
      assertEquals(R.str(x, "edgeType"), "AFFILIATED_WITH")
      assertEquals(R.optStr(x, "windowKey"), None)
    }
    side.take(50).foreach { x =>
      val line = ExportEvidence.canonicalLine("affiliated_with_evidence", x)
      assert(line.isRight, line.toString)
    }
    byTuple

  test("GE2 graph-edge-v2: IDs from the identity tuple, full counts, K representatives, digests") {
    released {
      Vector(8, 3, 32, 1).foreach(k => checkEdges(k, triples(Vector.empty)))
    }
  }

  test("GE2 evidence growth keeps the edge ID, increments the count and changes the digest") {
    released {
      val before = checkEdges(8, triples(Vector.empty))
      val grown = checkEdges(8, triples(Vector((FI.r(2), Inst1, evidence(Hub + 5)))))
      val key = (FI.r(2), Inst1)
      assertEquals(R.str(grown(key), "edgeId"), R.str(before(key), "edgeId"))
      assertEquals(R.lng(grown(key), "evidenceCount"), R.lng(before(key), "evidenceCount") + 1L)
      assertNotEquals(
        R.str(grown(key), "evidenceSetDigest"),
        R.str(before(key), "evidenceSetDigest")
      )
      // the other edges are unchanged
      Vector((FI.r(1), Inst1), (FI.r(1), Inst2)).foreach { t =>
        assertEquals(R.str(grown(t), "evidenceSetDigest"), R.str(before(t), "evidenceSetDigest"))
      }
    }
  }

  test("GE2 the end-to-end run writes empty edge and evidence tables consistently (no source)") {
    Vector("affiliated_with", "affiliated_with_evidence", "has_topic", "has_topic_evidence")
      .foreach { t =>
        assertEquals(fi1.table(t).count(), 0L, t)
        val entry = fi1.exportTable(t)
        assertEquals(entry("rowCount").num.toLong, 0L, t)
        assert(entry.obj.contains("emptyReason"), t)
      }
    assertEquals(fi1.exportTable("affiliated_with")("schemaVersion").str, "graph-edge-v2")
    assertEquals(
      fi1.exportTable("affiliated_with_evidence")("schemaVersion").str,
      "graph-edge-evidence-v1"
    )
  }

  // ---------------------------------------------------------------- LPA exactness through Spark

  private def lpaPreconditions(lookback: Int, want: Map[String, (String, Int)]): Unit =
    want.foreach { (label, expected) =>
      val w = FL.windows.find(_.label == label).get
      val g = FL.graph(w)
      val exact = ScaleOracle.lpaExact(g, 0.0, FL.Cap, lookback)
      val hist = Oracle.labelPropagation(g, 0.0, FL.Cap, lookback)
      assertEquals((exact.status, exact.iterations), expected, s"$label L=$lookback")
      assertEquals(
        (hist.status, hist.iterations, hist.labels),
        (exact.status, exact.iterations, exact.labels)
      )
    }

  /** Every window of an FL run equals the oracle: status, iterations, labels (as groups), the
    * community rows, exactly one communities.unconverged row per unconverged window (detail exact),
    * k-core and components; the gate follows.
    */
  private def assertLpaRun(run: RunOutput, lookback: Int): Unit =
    val p = FL.params(lookback)
    val expectedRows = FL.windows.flatMap { w =>
      val lpa = ScaleOracle.lpaExact(FL.graph(w), 0.0, FL.Cap, lookback)
      Option.when(lpa.status != "CONVERGED")(
        Violation(
          "COMMUNITY_UNCONVERGED",
          "communities.unconverged",
          Some(w.key),
          None,
          None,
          1L,
          Oracle.communityDetail(lpa.status, lpa.iterations, FL.Cap, lookback)
        )
      )
    }
    assertEquals(
      v2Rows(run).sortBy(_.key.toString),
      expectedRows.sortBy(_.key.toString),
      run.gateReasons.mkString("; ")
    )
    val recon = Oracle.reconcile(
      FL.fixture.candidates,
      FL.fixture.resolution,
      FL.fixture.oracleWorks,
      FL.SparkCap,
      FL.fixture.hadoopCap,
      FL.fixture.removedLines
    )
    assertEquals(recon.status, "RECONCILED")
    val reasons = Oracle.gateReasons(expectedRows.map(v => v.code -> v.count), recon)
    assertEquals(run.gateReasons, reasons)
    assertEquals(run.exitCode, if reasons.isEmpty then 0 else 4)
    FL.windows.foreach { w =>
      val g = FL.graph(w)
      val lpa = ScaleOracle.lpaExact(g, 0.0, FL.Cap, lookback)
      assertEquals(run.communityStatus(w.key), lpa.status, w.label)
      val membership = run.windowRows("community_membership", w.key)
      assertEquals(membership.size, g.nodes.size, w.label)
      membership.foreach(x => assertEquals(R.str(x, "status"), lpa.status))
      val groups = membership.groupBy(x => R.str(x, "communityId")).values
      assertEquals(
        groups.map(_.map(x => R.str(x, "researcherId")).toVector.sorted).toSet,
        lpa.communities,
        w.label
      )
      run.windowRows("community", w.key).foreach { x =>
        assertEquals(
          (R.str(x, "status"), R.lng(x, "iterations"), R.lng(x, "iterationCap")),
          (lpa.status, lpa.iterations.toLong, FL.Cap.toLong)
        )
        assertEquals(R.lng(x, "cycleLookback"), lookback.toLong)
      }
      // k-core (hub star included) and components equal the oracle
      val core = ScaleOracle.coreness(g)
      assertEquals(core, Oracle.coreness(g))
      val kc = run.windowRows("k_core", w.key).map { x =>
        R.str(x, "researcherId") -> (R.lng(x, "coreness"), R.lng(x, "degree"))
      }
      assertEquals(kc.toMap, g.nodes.map(v => v -> (core(v).toLong, g.degree(v).toLong)).toMap)
      val comps = run
        .windowRows("component_membership", w.key)
        .groupBy(x => R.str(x, "componentId"))
        .values
        .map(_.map(x => R.str(x, "researcherId")).toVector.sorted)
        .toSet
      val oc = Oracle.components(g).groupBy(_._2).values.map(_.keys.toVector.sorted).toSet
      assertEquals(comps, oc, w.label)
    }
    assertEquals(p.lookback, lookback)

  test("LPA L=2 through Spark: period-2 CYCLE at 2; CYCLE and CONVERGED AT the cap win") {
    lpaPreconditions(
      2,
      Map(
        "y2001" -> ("CYCLE_DETECTED", 2),
        "y2002" -> ("CYCLE_DETECTED", 3),
        "y2003" -> ("CONVERGED", 3),
        "y2004" -> ("CYCLE_DETECTED", 3)
      )
    )
    assertLpaRun(fl2, 2)
    // the hub has degree 300 and coreness 1
    val hub = fl2
      .windowRows("k_core", "window:valid-year-inclusive-v1:2004-2004")
      .find(x => R.str(x, "researcherId") == FL.r(100))
      .get
    assertEquals((R.lng(hub, "degree"), R.lng(hub, "coreness")), (300L, 1L))
  }

  test("LPA L=1 through Spark: a period-2 oscillation is never a cycle (CAP at the cap)") {
    lpaPreconditions(
      1,
      Map(
        "y2001" -> ("CAP_REACHED", 3),
        "y2002" -> ("CAP_REACHED", 3),
        "y2003" -> ("CONVERGED", 3),
        "y2004" -> ("CAP_REACHED", 3)
      )
    )
    assertLpaRun(fl1, 1)
    assert(!fl1.communityStatus.values.exists(_ == "CYCLE_DETECTED"))
  }
