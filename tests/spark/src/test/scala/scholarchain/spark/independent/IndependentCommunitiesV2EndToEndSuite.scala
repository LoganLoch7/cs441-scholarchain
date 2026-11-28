package scholarchain.spark.independent

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import org.apache.spark.sql.Row

import scholarchain.core.model.{LabelPropagationAlgorithm, LabelPropagationParameters}
import scholarchain.spark.{RunCollaborationAnalysis, Steps}
import scholarchain.spark.output.Export

/** HA51 (5): label-propagation-v2 end to end through the PUBLIC entry point
  * (`RunCollaborationAnalysis.run`, `--community-algorithm label-propagation-v2`), against
  * test-engineer's independent [[LpaV2Reference]] (community tables) and [[Oracle]] (graph,
  * label-propagation-v1 contrast, bridge measures). Named `Independent...` so it never clashes with
  * spark-engineer's module suite.
  *
  * SYNTHETIC fixture (five works, all 2020), one window 2020-2020, selfWeight 1, cap 20, lookback
  * 4, three components:
  *   - K5 on k = sc(10) < sc(12) < sc(14) < sc(16) < sc(18) (one 5-author work: every weight 1);
  *   - a weight-2 pair p = sc(11) < sc(13) (two 2-author works);
  *   - an ID-ordered path sc(15) - sc(17) - sc(19) (two 2-author works, weights 1).
  * Hand derivation (LpaV2GoldenSuite rules): K5 -> all sc(10) after round 1; the pair -> both
  * sc(13) (the smaller node moves, the larger is blocked); the path -> sc(17) joins sc(15) in round
  * 1, sc(19) in round 2; round 3 has no want: the window is CONVERGED@3 with three communities and
  * no cross-community edge. label-propagation-v1 swaps the pair forever: the window ends
  * CYCLE_DETECTED (one COMMUNITY_UNCONVERGED violation, gate failed, exit 4).
  *
  * Four full runs (identical inputs): v1 without the flag, v1 with the explicit flag, v2 with
  * adaptive execution ON and v2 with it OFF (changed temporarily and restored). Run comparisons use
  * test-engineer's [[CompareLogicalRows]] report (identical inputs; only `provenance.runId`
  * normalized). An empty table has no Parquet files to read, so emptiness is asserted through the
  * export manifest's rowCount.
  */
class IndependentCommunitiesV2EndToEndSuite extends IndependentSparkSuite:
  private def id(n: Int): String = Fixtures.scId(n)

  private val K5 = Vector(10, 12, 14, 16, 18).map(id)
  private val Pair = Vector(11, 13).map(id)
  private val PathIds = Vector(15, 17, 19).map(id)

  private def work(n: Int, authors: Vector[String]): Fixtures.FWork =
    Fixtures.FWork(f"dblp:conf/tev2/W$n%02d", Some(2020), authors.map(Some(_)))

  private val fixture = Fixtures.Fixture(
    works = Vector(
      work(1, K5),
      work(2, Pair),
      work(3, Pair),
      work(4, PathIds.take(2)),
      work(5, PathIds.drop(1))
    ),
    researchers = (K5 ++ Pair ++ PathIds).map(r => Fixtures.FResearcher(r)),
    hadoopCap = 10,
    runSeed = 7301
  )

  private val window = Oracle.Window("2020", 2020, 2020)
  private val base = Fixtures.Params(windows = Vector(window), cap = 10)
  private val V1 = "label-propagation-v1"
  private val V2 = "label-propagation-v2"
  private val AlgorithmKey = "spark.community.algorithm"

  /** The tables (and their export-manifest entries) v1 and v2 may differ in (plan 68 Part 7.2 N3,
    * Part 9). Repair-01 (job 10): `semantic_summary` gained COMMUNITY_PROFILE rows, one per
    * CONVERGED community of size >= 2, so it depends on the community algorithm; the v1 vs v2 test
    * pins that ONLY those rows differ (none only in v1, exactly the reference's profiles only in
    * v2). The job-9s tables also depend on communities but this one-window fixture has no window
    * pair, so they are empty in every run and are NOT allowed to differ here.
    */
  private val AllowedTables = Set(
    "community",
    "community_membership",
    "cross_community_edge",
    "bridge_measure",
    "integrity_violation",
    "stage_count",
    "semantic_summary"
  )
  private val CommunityTables =
    Set("community", "community_membership", "cross_community_edge", "bridge_measure")

  /** The step of the job-10 summary counters (JOBS.md section 10, "step spark.summaries"). */
  private val SummariesStep = "spark.summaries"

  /** The stage counters v1 and v2 may differ in: (stage, counter). Repair-01: the number of
    * community profiles and, through it, the semantic_summary row count (values pinned below).
    */
  private val AllowedCounters = Set(
    (Steps.Communities, "iterations"),
    (Steps.Export, "rowsCommunity"),
    (Steps.Export, "rowsCrossCommunityEdge"),
    (SummariesStep, "communityProfileSummaries"),
    (Steps.Export, "rowsSemanticSummary")
  )

  // ------------------------------------------------------------------ independent expectations

  private lazy val outcome: Oracle.WindowOutcome =
    Oracle.window(fixture.oracleWorks, window, base.cap)

  private lazy val refGraph: LpaV2Reference.Graph =
    LpaV2Reference
      .build(outcome.nodes, outcome.edges.values.map(e => (e.a, e.b, e.weight)))
      .fold(m => fail(s"reference graph rejected: $m"), x => x)

  private lazy val ref: LpaV2Reference.Result =
    LpaV2Reference
      .run(refGraph, base.selfWeight, base.communityCap, base.lookback)
      .fold(m => fail(s"reference failed: $m"), x => x)

  private lazy val v1Oracle: Oracle.Lpa =
    Oracle.labelPropagation(outcome.graph, base.selfWeight, base.communityCap, base.lookback)

  private def cpMin(xs: Iterable[String]): String = xs.min(using ScaleOracle.CodePointOrdering)

  /** researcher -> minimum member of its reference community. */
  private lazy val minOf: Map[String, String] =
    ref.labels.groupBy(_._2).values.flatMap(m => m.keys.map(_ -> cpMin(m.keys))).toMap

  /** minimumMember -> (size, internalEdgeCount, internalWeight) of the reference communities. */
  private lazy val wantCommunities: Map[String, (Long, Long, Long)] =
    minOf.groupBy(_._2).map { (min, ms) =>
      val members = ms.keySet
      val inside = refGraph.edges.filter((a, b, _) => members(a) && members(b))
      min -> (members.size.toLong, inside.size.toLong, inside.map(_._3).sum)
    }

  private lazy val wantCross: Vector[(String, String, Long)] =
    refGraph.edges.filter((a, b, _) => minOf(a) != minOf(b))

  // ------------------------------------------------------------------ runs

  private def withAqe[T](on: Boolean)(body: => T): T =
    val key = "spark.sql.adaptive.enabled"
    val previous = spark.conf.getOption(key)
    try
      spark.conf.set(key, on.toString)
      body
    finally previous.fold(spark.conf.unset(key))(v => spark.conf.set(key, v))

  private def withAlgorithm(a: String): Fixtures.Params = base.copy(communityAlgorithm = Some(a))

  private lazy val v1Default: RunOutput =
    runAnalysis(fixture, base, "v1-default", Fixtures.runId(7311L))
  private lazy val v1Flag: RunOutput =
    runAnalysis(fixture, withAlgorithm(V1), "v1-flag", Fixtures.runId(7312L))
  private lazy val v2On: RunOutput =
    withAqe(true)(runAnalysis(fixture, withAlgorithm(V2), "v2-on", Fixtures.runId(7313L)))
  private lazy val v2Off: RunOutput =
    withAqe(false)(runAnalysis(fixture, withAlgorithm(V2), "v2-off", Fixtures.runId(7314L)))

  /** Rows of a table; an empty table (manifest rowCount 0, possibly no Parquet file) is empty. */
  private def rowsOf(r: RunOutput, t: String): Vector[Row] =
    if rowCount(r, t) == 0L then Vector.empty else r.rows(t)

  private def rowCount(r: RunOutput, t: String): Long = r.exportTable(t)("rowCount").num.toLong

  private var reportNo = 0

  /** CompareLogicalRows of two runs: (exit code, report). */
  private def compare(a: RunOutput, b: RunOutput): (Int, ujson.Value) =
    reportNo += 1
    val report = tmpRoot.resolve(s"compare-$reportNo.json")
    val code = CompareLogicalRows.compareRuns(spark, a.out, b.out, report)
    (code, ujson.read(Files.readString(report, UTF_8)))

  /** Tables of a report that are not equal (lines, row counts or one side only). */
  private def differing(report: ujson.Value): Set[String] =
    report("tables").arr.toVector
      .filter { e =>
        val o = e.obj
        val linesDiffer = o.get("comparison").exists(c => !c("equal").bool)
        linesDiffer || o.contains("rowCountProblems") || o("mode").str.startsWith("only-in") ||
        o("mode").str == "error" || o("mode").str == "unsupported"
      }
      .map(_("table").str)
      .toSet

  private def entry(report: ujson.Value, table: String): ujson.Value =
    report("tables").arr.find(_("table").str == table).getOrElse(fail(s"$table not in report"))

  /** An export-manifest table entry without its file evidence (fileSetDigest is per-run bytes). */
  private def runIndependent(v: ujson.Value): ujson.Value = v match
    case o: ujson.Obj =>
      val kept = o.value.toSeq.filter(_._1 != "fileSetDigest")
      ujson.Obj.from(kept.map((k, x) => k -> runIndependent(x)))
    case a: ujson.Arr => ujson.Arr.from(a.value.map(runIndependent))
    case x            => x

  private def without(v: ujson.Value, key: String): ujson.Value =
    ujson.Obj.from(v.obj.toSeq.filter(_._1 != key))

  private def manifestTables(r: RunOutput): Map[String, ujson.Value] =
    r.exportManifest("tables").arr.toVector.map(t => t("tableName").str -> runIndependent(t)).toMap

  private def parameters(r: RunOutput): Map[String, String] =
    r.runManifest("parameters").obj.toMap.map((k, v) => k -> v.str)

  private def conventions(r: RunOutput): Vector[String] =
    r.exportManifest("conventions").arr.toVector.map(_.str)

  // ------------------------------------------------------------------ fixture design (pure)

  test("fixture: reference v2 CONVERGED@3 with K5 / pair / path communities; v1 cycles") {
    assertEquals(refGraph.nodes.size, 10)
    assertEquals(refGraph.edges.size, 10 + 1 + 2)
    assertEquals(
      refGraph.edges.find((a, b, _) => a == Pair(0) && b == Pair(1)).map(_._3),
      Some(2L)
    )
    assertEquals((ref.status, ref.iterations), ("CONVERGED", 3))
    assertEquals(ref.communities, Set(K5.toSet, Pair.toSet, PathIds.toSet))
    assertEquals(ref.labels.filter((v, _) => Pair.contains(v)).values.toSet, Set(Pair(1)))
    assertEquals(ref.labels.filter((v, _) => PathIds.contains(v)).values.toSet, Set(PathIds(0)))
    assertEquals(wantCross, Vector.empty)
    assertEquals(v1Oracle.status, "CYCLE_DETECTED")
    // the argument vector without the flag is the milestone's (no --community-algorithm)
    val args = Fixtures.args(
      Fixtures.Layout(tmpRoot, tmpRoot, tmpRoot, tmpRoot),
      tmpRoot,
      tmpRoot,
      Fixtures.runId(1L),
      base,
      tmpRoot.resolve("unused-pairs.txt")
    )
    assert(!args.contains("--community-algorithm"), args.toString)
    assertEquals(base.optionalArgs, Vector.empty[String])
  }

  // ------------------------------------------------------------------ v2 == reference

  test("v2: exit 0, gate passed, manifest key and CONVERGED status from the run") {
    val r = v2On
    assertEquals(r.exitCode, 0)
    assertEquals(r.gatePassed, true)
    assertEquals(r.gateReasons, Vector.empty[String])
    assertEquals(parameters(r).get(AlgorithmKey), Some(V2))
    assertEquals(r.communityStatus, Map(window.key -> ref.status))
    assertEquals(rowCount(r, "integrity_violation"), 0L)
  }

  test("v2: community table equals the reference (members, sizes, internal edges, status)") {
    val rows = rowsOf(v2On, "community")
    assertEquals(rowCount(v2On, "community"), wantCommunities.size.toLong)
    val got = rows.map { x =>
      R.str(x, "minimumMember") ->
        (R.lng(x, "size"), R.lng(x, "internalEdgeCount"), R.lng(x, "internalWeight"))
    }
    assertEquals(got.size, wantCommunities.size)
    assertEquals(got.toMap, wantCommunities)
    rows.foreach { x =>
      val clue = x.toString
      assertEquals(R.str(x, "windowKey"), window.key, clue)
      assertEquals(R.str(x, "algorithmVersion"), V2, clue)
      assertEquals(R.str(x, "status"), ref.status, clue)
      assertEquals(R.lng(x, "iterations"), ref.iterations.toLong, clue)
      assertEquals(R.lng(x, "iterationCap"), base.communityCap.toLong, clue)
      assertEquals(R.lng(x, "cycleLookback"), base.lookback.toLong, clue)
      assertEquals(R.str(x, "assignmentSource"), "LABEL_PROPAGATION", clue)
      assertEquals(R.str(x, "graphCompleteness"), "COMPLETE", clue)
    }
    assertEquals(rows.map(x => R.str(x, "communityId")).distinct.size, rows.size)
  }

  test("v2: community_membership, cross_community_edge and bridge_measure equal the reference") {
    val r = v2On
    val idToMin = rowsOf(r, "community")
      .map(x => R.str(x, "communityId") -> R.str(x, "minimumMember"))
      .toMap
    // membership: every node once, in its reference community
    val membership = rowsOf(r, "community_membership")
    assertEquals(rowCount(r, "community_membership"), refGraph.nodes.size.toLong)
    assertEquals(
      membership.map(x => R.str(x, "researcherId") -> idToMin(R.str(x, "communityId"))).toMap,
      minOf
    )
    assertEquals(membership.size, refGraph.nodes.size)
    membership.foreach { x =>
      assertEquals(R.str(x, "status"), ref.status, x.toString)
      assertEquals(R.str(x, "windowKey"), window.key, x.toString)
    }
    // cross-community edges (empty in this fixture: asserted through the manifest rowCount)
    assertEquals(rowCount(r, "cross_community_edge"), wantCross.size.toLong)
    val cross = rowsOf(r, "cross_community_edge").map { x =>
      (R.str(x, "researcherA"), R.str(x, "researcherB")) -> (
        idToMin(R.str(x, "communityA")),
        idToMin(R.str(x, "communityB")),
        R.lng(x, "jointPublicationCount")
      )
    }
    assertEquals(
      cross.toMap,
      wantCross.map((a, b, w) => (a, b) -> (minOf(a), minOf(b), w)).toMap
    )
    // bridge measures from the independent oracle given the reference assignment
    val want = Oracle.bridges(outcome.graph, minOf)
    val bridges = rowsOf(r, "bridge_measure")
    assertEquals(rowCount(r, "bridge_measure"), refGraph.nodes.size.toLong)
    assertEquals(bridges.size, want.size)
    bridges.foreach { x =>
      val v = R.str(x, "researcherId")
      val w = want(v)
      val clue = x.toString
      assertEquals(idToMin(R.str(x, "communityId")), minOf(v), clue)
      assertEquals(R.str(x, "communityStatus"), ref.status, clue)
      assertEquals(R.lng(x, "degree"), w.degree.toLong, clue)
      assertEquals(R.lng(x, "crossCommunityDegree"), w.cross.toLong, clue)
      val distinct = R.lng(x, "distinctNeighbouringCommunities")
      assertEquals(distinct, w.distinctCommunities.toLong, clue)
      assert(Views.closeOpt(R.optDbl(x, "participationCoefficient"), w.participation), clue)
    }
  }

  // ------------------------------------------------------------------ v1: default == explicit

  test("v1: no flag == explicit label-propagation-v1 (logical rows, parameters, conventions)") {
    val (code, report) = compare(v1Default, v1Flag)
    assertEquals(code, CompareLogicalRows.ExitEqual, ujson.write(report("tables")))
    assertEquals(report("outcome").str, "EQUAL")
    assertEquals(parameters(v1Default), parameters(v1Flag))
    assertEquals(parameters(v1Default).get(AlgorithmKey), None)
    assertEquals(conventions(v1Default), conventions(v1Flag))
    val element4 = conventions(v1Default)(Export.CommunityConventionIndex)
    assertEquals(element4, Export.CommunityV1Convention)
    assertEquals(v1Default.exitCode, v1Flag.exitCode)
  }

  test("v1: the run matches the independent v1 oracle (CYCLE_DETECTED, exit 4, one violation)") {
    val r = v1Default
    assertEquals(r.exitCode, 4)
    assertEquals(
      r.gateReasons,
      Vector("integrity violation COMMUNITY_UNCONVERGED: 1 rows, 1 occurrences")
    )
    assertEquals(r.communityStatus, Map(window.key -> v1Oracle.status))
    val community = rowsOf(r, "community")
    community.foreach { x =>
      assertEquals(R.str(x, "algorithmVersion"), V1, x.toString)
      assertEquals(R.str(x, "status"), v1Oracle.status, x.toString)
      assertEquals(R.lng(x, "iterations"), v1Oracle.iterations.toLong, x.toString)
    }
    val members = rowsOf(r, "community_membership")
      .groupBy(x => R.str(x, "communityId"))
      .values
      .map(_.map(x => R.str(x, "researcherId")).sorted)
      .toSet
    assertEquals(members, v1Oracle.communities)
  }

  // ------------------------------------------------------------------ v2 AQE on == off

  test("v2: adaptive execution ON == OFF (logical rows, parameters)") {
    val (code, report) = compare(v2On, v2Off)
    assertEquals(code, CompareLogicalRows.ExitEqual, ujson.write(report("tables")))
    assertEquals(v2Off.exitCode, 0)
    assertEquals(parameters(v2On), parameters(v2Off))
  }

  // ------------------------------------------------------------------ v1 vs v2 allowlist

  test("v1 vs v2: logical-row differences only in the approved tables and stage counters") {
    val (code, report) = compare(v1Default, v2On)
    val clue = ujson.write(report, indent = 2).take(20000)
    assertEquals(code, CompareLogicalRows.ExitDifferent, clue)
    assertEquals(report("unsupportedTables").arr.toVector, Vector.empty[ujson.Value], clue)
    assertEquals(report("manifestProblems").arr.toVector, Vector.empty[ujson.Value], clue)
    assertEquals(report("manifest")("equal").bool, true, clue)
    val diff = differing(report)
    assert(diff.subsetOf(AllowedTables), s"outside the allowlist: ${diff -- AllowedTables}")
    // community IDs bind the algorithm version: every community table differs
    assert(CommunityTables.subsetOf(diff), s"$diff")
    // membership and bridge row counts are unchanged
    Vector("community_membership", "bridge_measure").foreach { t =>
      val e = entry(report, t)
      assertEquals(e("manifestRowsA").num, e("manifestRowsB").num, t)
      assertEquals(e("manifestRowsB").num.toLong, refGraph.nodes.size.toLong, t)
    }
    // integrity_violation: exactly v1's COMMUNITY_UNCONVERGED row is extra
    val iv = entry(report, "integrity_violation")("comparison")
    assertEquals(iv("onlyInB").num, 0.0, clue)
    assertEquals(iv("onlyInA").num, 1.0, clue)
    iv("samplesOnlyInA").arr.foreach(l => assert(l.str.contains("COMMUNITY_UNCONVERGED"), l.str))
    // stage counters: only communities/iterations, export/rowsCommunity, rowsCrossCommunityEdge
    val counters = report("stageCounterDifferences").arr.toVector
    val names = counters.map(c => (c("stage").str, c("counter").str)).toSet
    assert(names.subsetOf(AllowedCounters), s"counter differences outside the allowlist: $names")
    // the listed values: A from the independent v1 oracle, B from the v2 reference; a counter
    // whose two values agree is not listed
    def listed(stage: String, counter: String): Option[(String, String)] =
      counters
        .find(c => c("stage").str == stage && c("counter").str == counter)
        .map(c => (c("a").str, c("b").str))
    def expect(stage: String, counter: String, v1: Long, v2: Long): Unit =
      assertEquals(
        listed(stage, counter),
        Option.when(v1 != v2)((v1.toString, v2.toString)),
        s"$stage/$counter"
      )
    val v1Cross = refGraph.edges.count((a, b, _) => v1Oracle.labels(a) != v1Oracle.labels(b))
    expect(Steps.Communities, "iterations", v1Oracle.iterations.toLong, ref.iterations.toLong)
    expect(
      Steps.Export,
      "rowsCommunity",
      v1Oracle.communities.size.toLong,
      wantCommunities.size.toLong
    )
    expect(Steps.Export, "rowsCrossCommunityEdge", v1Cross.toLong, wantCross.size.toLong)
    // repair-01 job 10: COMMUNITY_PROFILE rows only for CONVERGED communities of size >= 2; v1
    // ends CYCLE_DETECTED (none), v2 has the reference's communities (K5, pair, path: 3)
    val v1Profiles =
      if v1Oracle.status == "CONVERGED" then v1Oracle.communities.count(_.size >= 2) else 0
    val v2Profiles = ref.communities.count(_.size >= 2)
    assertEquals((v1Profiles, v2Profiles), (0, 3))
    expect(SummariesStep, "communityProfileSummaries", v1Profiles.toLong, v2Profiles.toLong)
    val summaries = entry(report, "semantic_summary")
    val rowsA = summaries("manifestRowsA").num.toLong
    assertEquals(summaries("manifestRowsB").num.toLong, rowsA + v2Profiles - v1Profiles, clue)
    expect(Steps.Export, "rowsSemanticSummary", rowsA, rowsA + v2Profiles - v1Profiles)
    // the researcher-profile and work-summary rows (and any path explanation) are unchanged:
    // nothing only in v1, exactly the community profiles only in v2
    val ss = summaries("comparison")
    assertEquals(ss("onlyInA").num.toLong, 0L, clue)
    assertEquals(ss("onlyInB").num.toLong, v2Profiles.toLong, clue)
    ss("samplesOnlyInB").arr.foreach(l => assert(l.str.contains("COMMUNITY_PROFILE"), l.str))
    assertEquals(ss("samplesOnlyInB").arr.size, v2Profiles, clue)
    Vector(v1Default, v2On).foreach { r =>
      assertEquals(StructureEvidence.summaryProblems(r), Vector.empty)
      // one window, no window pair: both job-9s tables are empty in every run
      assertEquals(rowCount(r, "researcher_structure_change"), 0L)
      assertEquals(rowCount(r, "window_partition_comparison"), 0L)
    }
    assertNotEquals(v1Oracle.iterations, ref.iterations) // the fixture separates v1 and v2
    // community IDs of v1 and v2 are disjoint
    val ids1 = rowsOf(v1Default, "community").map(x => R.str(x, "communityId")).toSet
    val ids2 = rowsOf(v2On, "community").map(x => R.str(x, "communityId")).toSet
    assertEquals(ids1.intersect(ids2), Set.empty[String])
  }

  test("v1 vs v2: export manifest differs only in the allowed entries and conventions element 4") {
    val (m1, m2) = (manifestTables(v1Default), manifestTables(v2On))
    assertEquals(m1.keySet, m2.keySet)
    assertEquals(m1.keySet, ExportEvidence.Codecs.keySet)
    val changed = m1.keySet.filter(t => m1(t) != m2(t))
    assert(changed.subsetOf(AllowedTables), s"outside the allowlist: ${changed -- AllowedTables}")
    // repair-01: the semantic_summary entry differs (3 community profiles in v2 only)
    assert(changed.contains("semantic_summary"), changed.toString)
    val (c1, c2) = (conventions(v1Default), conventions(v2On))
    assertEquals(c1.size, c2.size)
    val differ = c1.indices.filter(i => c1(i) != c2(i)).toVector
    assertEquals(differ, Vector(Export.CommunityConventionIndex))
    assertEquals(c1(Export.CommunityConventionIndex), Export.CommunityV1Convention)
    assertEquals(c2(Export.CommunityConventionIndex), Export.CommunityV2Convention)
    val v2Params =
      LabelPropagationParameters(1.0, 20, 4, algorithm = Some(LabelPropagationAlgorithm.V2))
    assertEquals(Export.conventionsFor(v2Params), c2)
    Vector("schemaVersion", "dataScope", "scratchCandidate", "layout", "windows").foreach { k =>
      assertEquals(v1Default.exportManifest(k), v2On.exportManifest(k), k)
    }
  }

  test("v1 vs v2: the run manifest differs only in spark.community.algorithm") {
    val (p1, p2) = (parameters(v1Default), parameters(v2On))
    assertEquals(p1.get(AlgorithmKey), None)
    assertEquals(p2.get(AlgorithmKey), Some(V2))
    assertEquals(p2 - AlgorithmKey, p1)
    // configHash is derived from the parameters, so it differs with the key (not compared);
    // runId and createdAt are per run
    val same = Vector(
      "step",
      "stepVersion",
      "codeRevision",
      "configVersion",
      "outputSchemaVersions",
      "parentRunIds"
    )
    same.foreach(k => assertEquals(v1Default.runManifest(k), v2On.runManifest(k), k))
    // inputs: identical content; only the location (each run writes its own copy) differs
    def inputs(r: RunOutput): Vector[ujson.Value] =
      r.runManifest("inputs").arr.toVector.map(without(_, "uri"))
    assertEquals(inputs(v1Default), inputs(v2On))
  }

  // ------------------------------------------------------------------ usage errors

  test("--community-algorithm: an unknown value is a usage error (exit 2); v1/v2 parse") {
    val dir = Files.createDirectories(tmpRoot.resolve("usage"))
    val layout = Fixtures.write(dir.resolve("inputs"), fixture)
    def argsFor(algorithm: Option[String], name: String): Vector[String] =
      Fixtures.args(
        layout,
        dir.resolve(s"out-$name"),
        Files.createDirectories(dir.resolve(s"checkpoint-$name")),
        Fixtures.runId(7390L),
        base.copy(communityAlgorithm = algorithm),
        dir.resolve("pairs.txt")
      )
    Vector("label-propagation-v3", "v2", "LABEL-PROPAGATION-V2", "").zipWithIndex.foreach {
      (bad, i) =>
        val args = argsFor(Some(bad), s"bad-$i")
        assertEquals(RunCollaborationAnalysis.run(args), 2, s"'$bad'")
        assert(!Files.exists(dir.resolve(s"out-bad-$i")), s"'$bad' wrote output")
        RunCollaborationAnalysis.parseArgs(args) match
          case Left(errs) =>
            assert(errs.exists(_.contains("--community-algorithm")), errs.toString)
          case Right(_) => fail(s"'$bad' was accepted")
    }
    def algorithmOf(a: Option[String]) =
      RunCollaborationAnalysis
        .parseArgs(argsFor(a, "ok"))
        .fold(e => fail(e.toString), _.params.community.algorithm)
    assertEquals(algorithmOf(None), None)
    assertEquals(algorithmOf(Some(V1)), None)
    assertEquals(algorithmOf(Some(V2)), Some(LabelPropagationAlgorithm.V2))
  }
