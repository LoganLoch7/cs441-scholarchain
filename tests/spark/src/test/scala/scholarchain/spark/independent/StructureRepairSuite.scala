package scholarchain.spark.independent

import Fixtures.{FResearcher, FWork, Fixture, Params, scId}

/** SYNTHETIC fixture FS (repair-01 jobs 4, 9s, 10, 11 and minor 6), by test-engineer. Every work is
  * repeated so that every within-team pair weighs 2 or more:
  *   - 2020: A {r1,r2,r3} x2, B {r4,r5,r6} x2, C {r3,r4} x1, D {r7} (single author);
  *   - 2021: E {r1,r2,r3} x2, F {r4,r5,r6,r8} x2;
  *   - windows "all known years" 2020-2021, y2020, y2021; Spark cap 10 (every window COMPLETE);
  *     label-propagation-v2, self weight 1, cap 40 (v2 converges within floor(W / 1) + 1 rounds;
  *     the largest window weight W is 31), lookback 4;
  *   - path pairs (r1, r6) and (r1, r8).
  *
  * Hand derivation (definitions at the top of core `AnalyticsStructure.scala`, recomputed here,
  * never read from core or Spark):
  *   - components: 2020 {r1..r6} {r7}; 2021 {r1,r2,r3} {r4,r5,r6,r8}; all years {r1..r6,r8} {r7};
  *   - component_window_summary (n, k, L, t, s, L / n): all (8, 2, 7, 1, 1, 7/8), y2020 (7, 2, 6,
  *     1, 1, 6/7), y2021 (7, 2, 4, 1, 0, 4/7);
  *   - pairs with earlier.start < later.start: (all, y2021) and (y2020, y2021); (all, y2021)
  *     overlaps and is never comparable;
  *   - (y2020, y2021): N = {r1..r6}; population 7 / 7 / 6 / 1 / 1; component pairs a = C(6,2) = 15,
  *     b = 3 + 3 = 6, r = 6, T = 15: retention 0.4, Jaccard 0.4, ARI (6 - 15*6/15) / (21/2 - 6) =
  *     0.0; largest-component flows (stayed 3, entered 0, exited 3);
  *   - researcher r3: component size 6 -> 3 (delta -3), in the largest component earlier only,
  *     peers (5, 2, 2); r4: 6 -> 4 (delta -2), largest in both, peers (5, 2, 2);
  *   - researcher_structure_change rows: |N| = 6 for (y2020, y2021) plus 7 for (all, y2021) = 13.
  *
  * The community comparison is computed from test-engineer's independent [[LpaV2Reference]]
  * partitions with this suite's own pair-count and ARI formulas ([[StructureEvidence]]).
  */
object FR01:
  def r(n: Int): String = scId(n)
  def wk(n: Int): String = f"dblp:conf/tefs/W$n%02d"

  val All: Oracle.Window = Oracle.Window("all known years", 2020, 2021)
  val Y2020: Oracle.Window = Oracle.Window("y2020", 2020, 2020)
  val Y2021: Oracle.Window = Oracle.Window("y2021", 2021, 2021)
  val windows: Vector[Oracle.Window] = Vector(All, Y2020, Y2021)
  val Cap = 10
  val CommunityCap = 40
  val V2 = "label-propagation-v2"

  private val teams: Vector[(Int, Vector[Int])] = Vector(
    2020 -> Vector(1, 2, 3),
    2020 -> Vector(1, 2, 3),
    2020 -> Vector(4, 5, 6),
    2020 -> Vector(4, 5, 6),
    2020 -> Vector(3, 4),
    2020 -> Vector(7),
    2021 -> Vector(1, 2, 3),
    2021 -> Vector(1, 2, 3),
    2021 -> Vector(4, 5, 6, 8),
    2021 -> Vector(4, 5, 6, 8)
  )

  val fixture: Fixture = Fixture(
    works = teams.zipWithIndex.map { case ((y, t), i) =>
      FWork(wk(i + 1), Some(y), t.map(n => Some(r(n))))
    },
    researchers = (1 to 8).toVector.map(n => FResearcher(r(n))),
    hadoopCap = 10,
    runSeed = 83
  )

  val pathPairs: Vector[(String, String)] = Vector(r(1) -> r(6), r(1) -> r(8))

  val params: Params = Params(
    windows,
    cap = Cap,
    communityCap = CommunityCap,
    pathPairs = pathPairs,
    communityAlgorithm = Some(V2)
  )

  def outcome(w: Oracle.Window): Oracle.WindowOutcome = Oracle.window(fixture.oracleWorks, w, Cap)

  /** researcher -> community (the reference's minimum member) of label-propagation-v2. */
  def referenceCommunities(w: Oracle.Window): (String, Map[String, String]) =
    val o = outcome(w)
    val result = LpaV2Reference
      .build(o.nodes, o.edges.values.map(e => (e.a, e.b, e.weight)))
      .flatMap(g => LpaV2Reference.run(g, params.selfWeight, CommunityCap, params.lookback))
      .fold(m => throw IllegalStateException(s"${w.label}: reference failed: $m"), identity)
    val byMin = result.communities.toVector.flatMap { c =>
      val min = c.min(using ScaleOracle.CodePointOrdering)
      c.toVector.map(_ -> min)
    }
    (result.status, byMin.toMap)

class StructureRepairSuite extends IndependentSparkSuite:
  import FR01.r

  private lazy val run: RunOutput =
    runAnalysis(FR01.fixture, FR01.params, "fs-structure", Fixtures.runId(8301L))

  private def components(w: Oracle.Window): Map[String, String] =
    Oracle.components(FR01.outcome(w).graph)

  private def sizes(w: Oracle.Window): Vector[Int] =
    components(w).groupBy(_._2).values.map(_.size).toVector.sorted

  private def pairRow(e: Oracle.Window, l: Oracle.Window): ujson.Obj =
    val (rows, rejected) = StructureEvidence.records(run, "window_partition_comparison")
    assertEquals(rejected, Vector.empty)
    rows
      .find(x => x("earlierWindowKey").str == e.key && x("laterWindowKey").str == l.key)
      .getOrElse(fail(s"no window_partition_comparison row for (${e.label}, ${l.label})"))

  private def long(o: ujson.Value, path: String*): Option[Long] =
    path.init
      .foldLeft(Option(o))((acc, k) => acc.flatMap(StructureEvidence.optObj(_, k)))
      .flatMap(StructureEvidence.optLong(_, path.last))

  private def dbl(o: ujson.Value, path: String*): Option[Double] =
    path.init
      .foldLeft(Option(o))((acc, k) => acc.flatMap(StructureEvidence.optObj(_, k)))
      .flatMap(StructureEvidence.optDouble(_, path.last))

  private def assertClose(got: Option[Double], want: Double, clue: String): Unit =
    assert(StructureEvidence.closeOpt(got, Some(want)), s"$clue: $got != $want")

  // ---------------------------------------------------------------- preconditions (oracle only)

  test("FS preconditions: components, completeness and label-propagation-v2 convergence") {
    assertEquals(sizes(FR01.All), Vector(1, 7))
    assertEquals(sizes(FR01.Y2020), Vector(1, 6))
    assertEquals(sizes(FR01.Y2021), Vector(3, 4))
    assertEquals(FR01.outcome(FR01.Y2020).nodes.toSet, (1 to 7).map(r).toSet)
    assertEquals(FR01.outcome(FR01.Y2021).nodes.toSet, Vector(1, 2, 3, 4, 5, 6, 8).map(r).toSet)
    FR01.windows.foreach { w =>
      assertEquals(FR01.outcome(w).completeness, "COMPLETE", w.label)
      assertEquals(FR01.referenceCommunities(w)._1, "CONVERGED", w.label)
    }
    // the hand ARI by this suite's expected-index formula, and the degenerate cases of the contract
    assertEquals(StructureEvidence.PairCounts(15, 6, 6, 6).adjustedRandIndex, Some(0.0))
    assertEquals(StructureEvidence.PairCounts(6, 6, 6, 6).adjustedRandIndex, Some(1.0))
    assertEquals(StructureEvidence.PairCounts(15, 15, 15, 6).adjustedRandIndex, None)
    assertEquals(StructureEvidence.PairCounts(0, 0, 0, 6).adjustedRandIndex, None)
    assertEquals(StructureEvidence.PairCounts(0, 0, 0, 1).adjustedRandIndex, None)
  }

  // ---------------------------------------------------------------- run, export, evidence

  test("FS run: exit 0, gate passed; 37 tables with verified file and logical evidence") {
    assertEquals(run.exitCode, 0, run.gateReasons.mkString("; "))
    assertEquals(run.gatePassed, true)
    assertEquals(run.communityStatus, FR01.windows.map(_.key -> "CONVERGED").toMap)
    assertEquals(ExportEvidence.fileProblems(run), Vector.empty)
    assertEquals(ExportEvidence.inputProblems(run), Vector.empty)
    val (problems, digests) = ExportEvidence.logicalProblems(run)
    assertEquals(problems, Vector.empty)
    assertEquals(digests.size, 37)
    val names = run.exportManifest("tables").arr.toVector.map(_("tableName").str)
    assertEquals(names, ExportEvidence.PreRepairTableOrder ++ ExportEvidence.StructureTableOrder)
    // run manifest declarations and run summary v3
    assertEquals(ExportEvidence.repairEra(run.runManifest), Right(true))
    val top = run.summary.obj.values.flatMap(_.strOpt).toSet
    assert(top.contains("spark-run-summary-v3"), top.toString)
  }

  // ---------------------------------------------------------------- job 4

  test("FS job 4: component_window_summary equals the hand values and the recomputation") {
    assertEquals(StructureEvidence.componentWindowProblems(run), Vector.empty)
    val (rows, rejected) = StructureEvidence.records(run, "component_window_summary")
    assertEquals(rejected, Vector.empty)
    val got = rows.map { x =>
      x("windowKey").str -> Vector(
        "researcherCount",
        "componentCount",
        "largestComponentSize",
        "largestComponentCount",
        "singletonResearcherCount"
      ).map(k => StructureEvidence.optLong(x, k).getOrElse(-1L))
    }.toMap
    assertEquals(
      got,
      Map(
        FR01.All.key -> Vector(8L, 2L, 7L, 1L, 1L),
        FR01.Y2020.key -> Vector(7L, 2L, 6L, 1L, 1L),
        FR01.Y2021.key -> Vector(7L, 2L, 4L, 1L, 0L)
      )
    )
    val fractions =
      Map(FR01.All.key -> 7.0 / 8, FR01.Y2020.key -> 6.0 / 7, FR01.Y2021.key -> 4.0 / 7)
    rows.foreach { x =>
      val w = x("windowKey").str
      assertEquals(x("componentStatus").str, "CONVERGED", w)
      assertEquals(x("graphCompleteness").str, "COMPLETE", w)
      assertClose(StructureEvidence.optDouble(x, "largestComponentFraction"), fractions(w), w)
    }
  }

  // ---------------------------------------------------------------- job 9s

  test("FS job 9s: window_partition_comparison (y2020, y2021) equals the hand values") {
    assertEquals(StructureEvidence.temporalStructureProblems(run), Vector.empty)
    val x = pairRow(FR01.Y2020, FR01.Y2021)
    assertEquals(x("comparable").bool, true, x.toString)
    assertEquals(x("limitations").arr.size, 0)
    assertEquals(
      Vector(
        "researchersEarlier",
        "researchersLater",
        "researchersInBoth",
        "researchersEntered",
        "researchersLeft"
      ).map(k => StructureEvidence.optLong(x, k)),
      Vector(7L, 7L, 6L, 1L, 1L).map(Option(_))
    )
    assertEquals(
      Vector("earlier", "later", "retained").map(k => long(x, "componentPairs", k)),
      Vector(15L, 6L, 6L).map(Option(_))
    )
    assertClose(dbl(x, "componentPairs", "retention"), 0.4, "component retention")
    assertClose(dbl(x, "componentPairs", "jaccard"), 0.4, "component Jaccard")
    assertClose(dbl(x, "componentPairs", "adjustedRandIndex"), 0.0, "component ARI")
    assertEquals(
      Vector("stayed", "entered", "exited").map(k => long(x, "largestComponent", k)),
      Vector(3L, 0L, 3L).map(Option(_))
    )
    // communities: from the independent label-propagation-v2 reference partitions
    val (_, ce) = FR01.referenceCommunities(FR01.Y2020)
    val (_, cl) = FR01.referenceCommunities(FR01.Y2021)
    val n = (1 to 6).map(r).toSet
    val want = StructureEvidence.pairCounts(ce, cl, n)
    assertEquals(
      Vector("earlier", "later", "retained").map(k => long(x, "communityPairs", k)),
      Vector(want.a, want.b, want.r).map(Option(_))
    )
    val communityAri = dbl(x, "communityPairs", "adjustedRandIndex")
    assert(
      StructureEvidence.closeOpt(communityAri, want.adjustedRandIndex),
      s"community ARI $communityAri != ${want.adjustedRandIndex}"
    )
    // the overlapping pair (all known years, y2021) is never comparable and carries no values
    val o = pairRow(FR01.All, FR01.Y2021)
    assertEquals(o("comparable").bool, false, o.toString)
    assert(o("limitations").arr.nonEmpty, o.toString)
    Vector("largestComponent", "componentPairs", "communityPairs").foreach { k =>
      assertEquals(StructureEvidence.optObj(o, k), None, k)
    }
    assertEquals(StructureEvidence.rowCount(run, "window_partition_comparison"), 2L)
  }

  test("FS job 9s: researcher_structure_change rows and the hand values of r3 and r4") {
    assertEquals(StructureEvidence.rowCount(run, "researcher_structure_change"), 13L)
    val (rows, rejected) = StructureEvidence.records(run, "researcher_structure_change")
    assertEquals(rejected, Vector.empty)
    def row(id: String): ujson.Obj = rows
      .find { x =>
        x("researcherId").str == id && x("earlierWindowKey").str == FR01.Y2020.key &&
        x("laterWindowKey").str == FR01.Y2021.key
      }
      .getOrElse(fail(s"no researcher_structure_change row for $id"))
    val pairIds = rows
      .filter(x => x("earlierWindowKey").str == FR01.Y2020.key)
      .map(_("researcherId").str)
      .sorted
    assertEquals(pairIds, (1 to 6).map(r).toVector.sorted)
    Vector(
      (3, (6L, 3L, -3L), (true, false)),
      (4, (6L, 4L, -2L), (true, true))
    ).foreach { case (n, (e, l, d), (inE, inL)) =>
      val x = row(r(n))
      val clue = s"r$n"
      assertEquals(x("comparable").bool, true, clue)
      assertEquals(
        Vector("earlier", "later", "delta").map(k => long(x, "componentSize", k)),
        Vector(e, l, d).map(Option(_)),
        clue
      )
      assertEquals(StructureEvidence.optBool(x, "inLargestComponentEarlier"), Some(inE), clue)
      assertEquals(StructureEvidence.optBool(x, "inLargestComponentLater"), Some(inL), clue)
      assertEquals(
        Vector("earlier", "later", "retained").map(k => long(x, "componentPeers", k)),
        Vector(5L, 2L, 2L).map(Option(_)),
        clue
      )
      assertClose(dbl(x, "componentPeers", "retention"), 0.4, clue)
      assertClose(dbl(x, "componentPeers", "jaccard"), 0.4, clue)
    }
    // r7 (2020 only) and r8 (2021 only) are no row of (y2020, y2021)
    assert(!pairIds.contains(r(7)) && !pairIds.contains(r(8)))
  }

  // ---------------------------------------------------------------- job 10, job 11, minor 6

  test("FS job 10: community profiles and path explanations follow their tables") {
    assertEquals(StructureEvidence.summaryProblems(run), Vector.empty)
    // every reference community of size >= 2 in every window has one COMMUNITY_PROFILE
    val profiles = run.counter("communityProfileSummaries")
    val want = FR01.windows.map { w =>
      FR01.referenceCommunities(w)._2.groupBy(_._2).values.count(_.size >= 2)
    }.sum
    assertEquals(profiles, Vector(want.toLong))
    val paths = StructureEvidence.rowCount(run, "path_evidence")
    assertEquals(run.counter("pathExplanationSummaries"), Vector(paths))
  }

  test("FS job 11: four consumer-handoff descriptors bound to the export (37 tables)") {
    assertEquals(run.exitCode, 0, run.gateReasons.mkString("; "))
    assertEquals(StructureEvidence.handoffProblems(run), Vector.empty)
  }

  test("FS minor 6: _manifest/path-pairs.txt and spark.pathPairsDigest") {
    assertEquals(StructureEvidence.pathPairsProblems(run, FR01.pathPairs), Vector.empty)
  }
