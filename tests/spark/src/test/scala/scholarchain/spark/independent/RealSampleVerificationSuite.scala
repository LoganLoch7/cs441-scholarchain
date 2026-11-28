package scholarchain.spark.independent

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.{CanonicalResearcher, CoauthorPairCandidate, MatchDecision}
import scholarchain.core.model.WorkRecord

import Views.close

/** S11 (OPT-IN, REAL_SAMPLE). Verifies a COMPLETED run of RunCollaborationAnalysis on the pinned
  * real Phase 4 / ER sample against this suite's own oracle, computed independently from the raw
  * input JSON lines. Nothing is run here: the suite only reads.
  *
  * Enabled only when the output directory is given, as a system property of the test JVM or as an
  * environment variable (the forked test JVM inherits the environment of sbt):
  *   - `scholarchain.p6.realSample.out` / `SCHOLARCHAIN_P6_REAL_SAMPLE_OUT`: the run's `--out`;
  *   - `scholarchain.p6.realSample.ingest` / `SCHOLARCHAIN_P6_REAL_SAMPLE_INGEST`;
  *   - `scholarchain.p6.realSample.derive` / `SCHOLARCHAIN_P6_REAL_SAMPLE_DERIVE`;
  *   - `scholarchain.p6.realSample.erResearcher` / `SCHOLARCHAIN_P6_REAL_SAMPLE_ER_RESEARCHER`;
  *   - `scholarchain.p6.realSample.erWork` / `SCHOLARCHAIN_P6_REAL_SAMPLE_ER_WORK`;
  *   - `scholarchain.p6.realSample.erLinkRun` / `SCHOLARCHAIN_P6_REAL_SAMPLE_ER_LINK_RUN`: the ER
  *     projection run given to the run as `--er-link-run`. REQUIRED exactly when the run manifest
  *     declares an ER link run (`spark.erLinkRunId` or a `work-link` / `source-ref-membership`
  *     input; [[ErLinkRun]]), and must then be that recorded directory; set for a run that declares
  *     none, it is an explicit failure. With a link run, the decision-link roles are derived from
  *     the raw `source-ref-membership` rows and the ER decisions ([[LinkRunRoles]]) and the
  *     projection run is an allowed provenance root of the recorded inputs; without one, every
  *     expectation is exactly as before.
  *
  * Otherwise every test is skipped with an explicit message. D4: the real sample is integration
  * data only; no temporal, bridging or community-structure claim is asserted from it, and
  * communities are compared with the LPA oracle, never assumed to equal components. The oracle
  * follows the run manifest's `spark.community.algorithm` (HA51): absent -> the
  * label-propagation-v1 oracle ([[Oracle.labelPropagation]]); `label-propagation-v2` ->
  * test-engineer's independent [[LpaV2Reference]]; any other value fails the test explicitly.
  */
object RealSample:
  private val Settings = Map(
    "out" -> "OUT",
    "ingest" -> "INGEST",
    "derive" -> "DERIVE",
    "erResearcher" -> "ER_RESEARCHER",
    "erWork" -> "ER_WORK",
    "erLinkRun" -> "ER_LINK_RUN"
  )

  def setting(name: String): Option[String] =
    sys.props
      .get(s"scholarchain.p6.realSample.$name")
      .orElse(sys.env.get(s"SCHOLARCHAIN_P6_REAL_SAMPLE_${Settings(name)}"))
      .filter(_.trim.nonEmpty)

  def enabled: Boolean = setting("out").isDefined

  val SkipMessage: String =
    "RealSampleVerificationSuite is opt-in and was SKIPPED: set -Dscholarchain.p6.realSample.out " +
      "(and .ingest, .derive, .erResearcher, .erWork, and .erLinkRun for a run with " +
      "--er-link-run), or the SCHOLARCHAIN_P6_REAL_SAMPLE_* " +
      "environment variables, to a completed real-sample run and its input run directories"

class RealSampleVerificationSuite extends IndependentSparkSuite:
  override protected def needsSpark: Boolean = RealSample.enabled

  private def dir(name: String): Path =
    Path.of(
      RealSample.setting(name).getOrElse(fail(s"scholarchain.p6.realSample.$name is not set"))
    )

  /** Data lines of a dataset directory; `_*` and `.*` files are skipped, as Spark does. */
  private def dataLines(root: Path): Vector[String] =
    val walk = Files.walk(root)
    try
      walk
        .iterator()
        .asScala
        .filter(p => Files.isRegularFile(p))
        .filterNot { p =>
          val n = p.getFileName.toString
          n.startsWith("_") || n.startsWith(".")
        }
        .toVector
        .sortBy(_.toString)
        .flatMap(p => Files.readAllLines(p, UTF_8).asScala.toVector)
        .filter(_.trim.nonEmpty)
    finally walk.close()

  private def decode[T](lines: Vector[String])(using RecordCodec[T]): Vector[T] =
    lines.map(l => Wire.decode[T](l).fold(fs => fail(s"input line rejected: $fs"), identity))

  private lazy val workLines: Vector[String] =
    dataLines(dir("ingest").resolve("jobs/dblp-sparql-extract/work"))

  private lazy val works: Vector[WorkRecord] =
    val byId = decode[WorkRecord](workLines.distinct).groupBy(_.workId.value)
    byId.foreach((id, ws) => assertEquals(ws.size, 1, s"conflicting work lines for $id"))
    byId.values.map(_.head).toVector.sortBy(_.workId.value)

  private lazy val researchers: Vector[CanonicalResearcher] =
    val rs = decode[CanonicalResearcher](
      dataLines(dir("erResearcher").resolve("canonical-researcher")).distinct
    )
    rs.groupBy(_.researcherId.value).values.map(_.head).toVector.sortBy(_.researcherId.value)

  /** mentionId -> the only researcher listing it (None: no owner or ambiguous). */
  private lazy val resolution: Map[String, Option[String]] =
    val owners = researchers
      .flatMap(r => r.memberMentionIds.map(m => m.value -> r.researcherId.value))
      .groupBy(_._1)
      .map((m, rs) => m -> rs.map(_._2).distinct)
    works
      .flatMap(_.authors.map(_.mentionId.value))
      .map { m =>
        m -> owners.get(m).collect { case Vector(r) => r }
      }
      .toMap

  private lazy val oracleWorks: Vector[Oracle.Work] = works.map { w =>
    Oracle.Work(
      w.workId.value,
      w.validYear,
      w.authors.map(a => Oracle.Mention(a.mentionId.value, resolution(a.mentionId.value)))
    )
  }

  private lazy val run: RunOutput =
    val out = dir("out")
    val runId = ujson.read(Files.readString(out.resolve("run-summary.json"), UTF_8))("runId").str
    RunOutput(spark, out, runId, exitCode = -1)

  /** The run's `--er-link-run` projection directory as its manifest records it (None: the run has
    * no link run); a declared link run without the setting, an inconsistent setting, or a setting
    * for a run without a link run fails explicitly ([[ErLinkRun.resolve]]).
    */
  private lazy val linkRun: Option[Path] =
    ErLinkRun
      .resolve(run.runManifest, RealSample.setting("erLinkRun").map(Path.of(_)))
      .fold(m => fail(m), identity)

  private lazy val windows: Vector[Oracle.Window] =
    run.summary("windows").arr.toVector.map(w => Oracle.Window.parseKey(w("windowKey").str))

  private lazy val sparkCap: Int =
    R.lng(run.rows("pair_reconciliation").head, "sparkMaxPairExpansionTeamSize").toInt

  private lazy val oracle: Map[String, Oracle.WindowOutcome] =
    windows.map(w => w.key -> Oracle.window(oracleWorks, w, sparkCap)).toMap

  private def check(body: => Unit): Unit =
    assume(RealSample.enabled, RealSample.SkipMessage)
    body

  test("S11 real sample: 84 researchers, 15 works, 84 AUTHORED (inputs and outputs)") {
    check {
      Vector("ingest", "derive", "erResearcher", "erWork").foreach { n =>
        assert(Files.isDirectory(dir(n)), s"$n run directory ${dir(n)} does not exist")
        val manifest = dir(n).resolve("_manifest").resolve("run-manifest.json")
        assert(Files.isRegularFile(manifest), s"$manifest missing")
      }
      assertEquals(researchers.size, 84)
      assertEquals(works.size, 15)
      val resolved = works.flatMap(_.authors).count(a => resolution(a.mentionId.value).nonEmpty)
      val unresolved = works.flatMap(_.authors).size - resolved
      val expectedAuthored = oracleWorks.map(Oracle.team).map(t => t.r + t.u).sum
      assertEquals(expectedAuthored, 84, s"$resolved resolved, $unresolved unresolved mentions")
      assertEquals(run.rows("researcher_node").size, 84)
      assertEquals(run.rows("work_node").size, 15)
      assertEquals(run.rows("authored_edge").size, 84)
    }
  }

  test("S11 real sample: edges and per-pair counts equal the oracle in every window") {
    check {
      val k = run
        .rows("coauthored_with")
        .headOption
        .fold(1)(R.lng(_, "representativeWorkLimit").toInt)
      windows.foreach { w =>
        val got = run.windowRows("coauthored_with", w.key).map { e =>
          (R.str(e, "researcherA"), R.str(e, "researcherB")) -> Views.edge(e)
        }
        val want = oracle(w.key).edges.map((p, e) => p -> Views.edge(e, k))
        assertEquals(got.size, want.size, s"edge count in ${w.key}")
        assertEquals(got.toMap, want, w.key)
      }
    }
  }

  test("S11 real sample: every metric row equals the oracle; maximum M_r agrees") {
    check {
      val rows = run.rows("researcher_collaboration_metrics")
      val limit = rows.headOption.fold(1)(R.lng(_, "maximumTeamRepresentativeLimit").toInt)
      windows.foreach { w =>
        val got = rows.filter(x => R.str(x, "windowKey") == w.key).map { x =>
          R.str(x, "researcherId") -> Views.metric(x)
        }
        val want = oracle(w.key).metrics.map((id, m) => id -> Views.metric(m, limit))
        assertEquals(got.toMap, want, w.key)
        rows.filter(x => R.str(x, "windowKey") == w.key).foreach { x =>
          val m = oracle(w.key).metrics(R.str(x, "researcherId"))
          assert(close(R.dbl(x, "averageCoauthorsObserved"), m.a))
          assert(close(R.dbl(x, "averageCoauthorsResolved"), m.aRes))
        }
        val maxM = got.map(_._2.m).maxOption
        assertEquals(maxM, oracle(w.key).metrics.values.map(_.m).maxOption, w.key)
      }
    }
  }

  test("S11 real sample: components equal union-find (15 where a window holds all 15 works)") {
    check {
      windows.foreach { w =>
        val g = oracle(w.key).graph
        val comp = Oracle.components(g)
        val summary = run.windowRows("component_summary", w.key)
        val sizes = summary.map(x => R.str(x, "minimumMember") -> R.lng(x, "size")).toMap
        val want = comp.groupBy(_._2).map((min, ms) => min -> ms.size.toLong)
        assertEquals(sizes, want, w.key)
        summary.foreach(x => assertEquals(R.str(x, "status"), "CONVERGED"))
        if oracle(w.key).teams.size == 15 then assertEquals(summary.size, 15, w.key)
      }
    }
  }

  /** (communities, status, iterations) of label-propagation-v2 by test-engineer's independent
    * [[LpaV2Reference]] on an oracle window graph (HA51; never the core or Spark implementation).
    */
  private def lpaV2(
      g: Oracle.OGraph,
      selfWeight: Double,
      cap: Int,
      lookback: Int,
      clue: String
  ): (Set[Vector[String]], String, Int) =
    val edges = g.adj.toVector.flatMap { (a, m) =>
      m.toVector.collect { case (b, w) if a < b => (a, b, w) }
    }
    val result = LpaV2Reference
      .build(g.nodes, edges)
      .flatMap(rg => LpaV2Reference.run(rg, selfWeight, cap, lookback))
      .fold(m => fail(s"$clue: label-propagation-v2 reference failed: $m"), x => x)
    (result.communities.map(_.toVector.sorted), result.status, result.iterations)

  test("S11 real sample: communities as produced equal the LPA oracle (not assumed components)") {
    check {
      val params = run.runManifest("parameters").obj
      // documented manifest key (core SparkRunParameters.Keys.CommunitySelfWeight)
      val selfWeightKey = "spark.community.selfWeight"
      val selfWeight = params
        .get(selfWeightKey)
        .getOrElse(fail(s"no $selfWeightKey in the run manifest: ${params.keys}"))
        .str
        .toDouble
      // HA51 (routed S11 hazard): the run's community algorithm decides the oracle. The key is
      // absent for label-propagation-v1 (the v1 oracle, as before) and "label-propagation-v2" for
      // v2 (test-engineer's independent v2 reference); any other value fails explicitly, so a run
      // is never verified against the wrong algorithm.
      val algorithmKey = "spark.community.algorithm"
      val algorithm = params.get(algorithmKey).map(_.str)
      algorithm.foreach { a =>
        assert(
          a == "label-propagation-v2",
          s"$algorithmKey = '$a' in the run manifest: S11 verifies only label-propagation-v1 " +
            "(key absent) and label-propagation-v2"
        )
      }
      val version = algorithm.getOrElse("label-propagation-v1")
      windows.foreach { w =>
        val community = run.windowRows("community", w.key)
        val cap = R.lng(community.head, "iterationCap").toInt
        val lookback = R.lng(community.head, "cycleLookback").toInt
        val g = oracle(w.key).graph
        val (communities, status, iterations) =
          if algorithm.isEmpty then
            val lpa = Oracle.labelPropagation(g, selfWeight, cap, lookback)
            (lpa.communities, lpa.status, lpa.iterations)
          else lpaV2(g, selfWeight, cap, lookback, w.key)
        val got = run
          .windowRows("community_membership", w.key)
          .groupBy(x => R.str(x, "communityId"))
          .values
          .map(_.map(x => R.str(x, "researcherId")).sorted)
          .toSet
        assertEquals(got, communities, s"${w.key} ($version)")
        community.foreach { x =>
          val row = (R.str(x, "status"), R.lng(x, "iterations"), R.str(x, "algorithmVersion"))
          assertEquals(row, (status, iterations.toLong, version), s"${w.key} ($version)")
        }
      }
    }
  }

  test("S11 real sample: path evidence of the configured pairs equals bounded BFS") {
    check {
      val evidence = run.rows("path_evidence")
      val queries = run.counter("pathQueries").sum
      val skipped = run.counter("pathQueriesSkippedNotInWindowGraph").sum
      assertEquals(evidence.size.toLong, queries - skipped)
      evidence.foreach { x =>
        val key = R.str(x, "windowKey")
        val g = oracle(key).graph
        val want = Oracle.pathEvidence(
          g,
          Oracle.components(g),
          R.str(x, "componentStatus") == "CONVERGED",
          R.str(x, "sourceResearcherId"),
          R.str(x, "targetResearcherId"),
          R.lng(x, "maxDepth").toInt
        )
        assertEquals(R.str(x, "status"), want.status, x.toString)
        assertEquals(R.optLng(x, "distance"), want.distance.map(_.toLong), x.toString)
        assertEquals(R.strs(x, "researcherPath"), want.path, x.toString)
      }
    }
  }

  test("S11 real sample: path statistics; window scopes never carry an exact diameter") {
    check {
      windows.foreach { w =>
        val g = oracle(w.key).graph
        val comp = Oracle.components(g)
        val minOf = run
          .windowRows("component_summary", w.key)
          .map(x => R.str(x, "componentId") -> R.str(x, "minimumMember"))
          .toMap
        run.windowRows("path_statistics", w.key).foreach { x =>
          val componentScope = R.optStr(x, "componentId").nonEmpty
          val members = R.optStr(x, "componentId") match
            case Some(id) => g.nodes.filter(v => comp(v) == minOf(id))
            case None     => g.nodes
          assertEquals(R.lng(x, "scopeSize"), members.size.toLong, x.toString)
          val components = members.map(comp).distinct.size.toLong
          assertEquals(R.optLng(x, "scopeComponentCount"), Some(components), x.toString)
          if !componentScope then assertEquals(R.optLng(x, "exactDiameter"), None, x.toString)
          if R.str(x, "method") == "EXACT_ALL_SOURCES" then
            val s = Oracle.pathStats(g, members, R.dbl(x, "effectiveDiameterPercentile"))
            assertEquals(R.lng(x, "reachablePairs"), s.reachablePairs, x.toString)
            assert(Views.closeOpt(R.optDbl(x, "averageDistance"), s.average), x.toString)
            val diameter =
              if componentScope && s.reachablePairs > 0 then s.maxObserved.map(_.toLong)
              else None
            assertEquals(R.optLng(x, "exactDiameter"), diameter, x.toString)
          else assertEquals(R.optLng(x, "exactDiameter"), None, x.toString)
        }
      }
    }
  }

  test("S11 real sample: decision links (roles from public decisions) equal the oracle") {
    check {
      val decisions = decode[MatchDecision](
        dataLines(dir("erResearcher").resolve("match-decision")).distinct
      ).map { d =>
        Oracle.Decision(d.decisionId.value, d.sourceId.value, d.targetId.value, d.decision.toString)
      }.distinct
      // the run's lookup: membership of exactly one canonical researcher, or an ISSUED ID; with
      // --er-link-run also the projection's source-ref-membership rows, read raw from the
      // configured projection run (never from the run's output)
      val issued = researchers.map(_.researcherId.value).toSet
      val links = linkRun match
        case None             => Oracle.decisionLinks(decisions, resolution, issued)
        case Some(projection) =>
          val rows = UpstreamOracle.collectJson(projection.resolve("source-ref-membership")) { m =>
            Some(m("ref").str -> m("researcherId").str)
          }
          val membership = LinkRunRoles.membershipIndex(rows).fold(m => fail(m), identity)
          val notIssued = membership.values.filterNot(issued).toVector.distinct.sorted
          assert(notIssued.isEmpty, s"membership researchers not issued by ER: $notIssued")
          LinkRunRoles.decisionLinks(decisions, resolution, membership, issued)
      val want = links
        .map(l => (l.mentionId, l.researcherId, l.decisionId, l.decision, l.role, l.counterpart))
        .distinct
        .sorted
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
      // totals by role, computed by the oracle (reported in the clue, compared exactly)
      val wantByRole = want.groupBy(_._5).map((k, v) => k -> v.size)
      val gotByRole = got.groupBy(_._5).map((k, v) => k -> v.size)
      val clue = s"oracle roles $wantByRole from ${decisions.size} decisions" +
        linkRun.fold(" (no ER link run)")(p => s" with ER link run $p")
      assertEquals(gotByRole, wantByRole, clue)
      assertEquals(got.sorted, want, clue)
      // separate counter, derived from the pinned decisions: ACCEPTED links whose counterpart is
      // a well-formed DBLP mention the lookup could not map (whatever the data gives, maybe 0)
      val unresolvedMention = want.count { l =>
        l._5 == "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE" && Oracle.isMentionRef(l._6)
      }
      assertEquals(
        run.counter("acceptedLinksCounterpartUnresolvedMention"),
        Vector(unresolvedMention.toLong),
        s"$clue; oracle: $unresolvedMention links with an unmapped mention counterpart"
      )
      assert(!decisions.exists(d => Oracle.malformed(d.source) || Oracle.malformed(d.target)))
      val joined = want.filter(_._5 == "JOINED").groupBy(_._1).map((m, ls) => m -> ls.size.toLong)
      run.rows("mention_resolution").foreach { x =>
        val m = R.str(x, "mentionId")
        assertEquals(R.lng(x, "matchDecisionCount"), joined.getOrElse(m, 0L), m)
      }
    }
  }

  test("S11 real sample: reconciliation classes equal the oracle (duplicate-line evidence)") {
    check {
      val recon = run.rows("pair_reconciliation").head
      val candidates = decode[CoauthorPairCandidate](
        dataLines(dir("ingest").resolve("jobs/coauthor-pair-expansion/coauthor-pair-candidate"))
      ).map(c => (c.workId.value, c.mentionA.value, c.mentionB.value))
      val removed = decode[WorkRecord](workLines)
        .groupBy(_.workId.value)
        .map((id, ws) => id -> (ws.size - 1))
      val o = Oracle.reconcile(
        candidates,
        resolution,
        oracleWorks,
        sparkCap,
        R.lng(recon, "hadoopMaxPairExpansionTeamSize").toInt,
        removed
      )
      val names = Vector(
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
        "unexplainedRepeatedCandidates",
        "danglingCandidates"
      )
      val wantCounts = Vector(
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
        o.repeated,
        o.dangling
      )
      assertEquals(names.map(R.lng(recon, _)), wantCounts)
      assertEquals(R.bool(recon, "distinctPairSetsEqual"), o.distinctPairSetsEqual)
      assertEquals(R.str(recon, "status"), o.status)
      assertEquals(run.counter("repeatedCandidatesWithoutDuplicateLine"), Vector(o.repeated))
      assertEquals(run.counter("danglingCandidateGroups"), Vector(o.danglingGroups))
      assertEquals(o.status, "RECONCILED")
      assertEquals(o.distinctPairSetsEqual, true)
      assertEquals(o.repeated, 0L)
      assertEquals(o.dangling, 0L)
    }
  }

  test("S11 real sample (c2): integrity-v2, manifest-v2, checksums, file-set inputs, logical-v2") {
    check {
      // graph-integrity-violation-v2: the cause and scope columns exist; every row (none are
      // expected on the real sample) obeys the SPEC 3.3 registry; the per-cause summary agrees
      val integrity = run.table("integrity_violation")
      assert(
        Set("cause", "scope").subsetOf(integrity.columns.toSet),
        integrity.columns.mkString(",")
      )
      val v2 = run.rows("integrity_violation").map { x =>
        ScaleOracle.Violation(
          R.str(x, "code"),
          R.str(x, "cause"),
          R.optStr(x, "windowKey"),
          R.optStr(x, "scope"),
          R.optStr(x, "subjectId"),
          R.lng(x, "count"),
          R.str(x, "detail")
        )
      }
      v2.foreach(v => assertEquals(ScaleOracle.registryProblems(v), Vector.empty, v.toString))
      val byCause = run.summary("integrityViolationsByCause").arr.toVector.map { c =>
        (c("code").str, c("cause").str, c("rows").num.toLong, c("occurrences").num.toLong)
      }
      assertEquals(byCause, ScaleOracle.byCause(v2))
      assertEquals(v2, Vector.empty)
      // export-manifest-v2, the _checksums side dataset (every file re-hashed here), file sets
      assertEquals(run.exportManifest("schemaVersion").str, "export-manifest-v2")
      val p = run.runManifest("parameters")
      assertEquals(p("spark.logicalContentDigestVersion").str, "logical-content-v2")
      assertEquals(p("spark.inputChecksumAlgorithm").str, "file-set-sha256-v1")
      assertEquals(p("spark.fileChecksumSource").str, "executor-readback-sha256")
      assertEquals(ExportEvidence.fileProblems(run), Vector.empty)
      // input labels: file-set-sha256-v1 recomputed over the given input run directories
      assertEquals(ExportEvidence.inputProblems(run), Vector.empty)
      // with --er-link-run the recorded projection inputs lie below the configured projection run
      val givenDirs = Vector("ingest", "erResearcher").map(n => dir(n).toRealPath()) ++
        linkRun.map(_.toRealPath())
      run.runManifest("inputs").arr.foreach { i =>
        val uri = Path.of(i("uri").str.stripPrefix("file:")).toRealPath()
        assert(givenDirs.exists(g => uri.startsWith(g)), s"$uri is not below $givenDirs")
      }
      // logical-content-v2 recomputed from the rows of every table. The expected table set is
      // DERIVED from the run's own manifest (repair-01): a run declaring the repair-01 structure
      // and consumer-handoff versions must export the 37 tables (38 with --er-link-run); a
      // preserved pre-repair run (M15-era) declaring none of them is verified as historical
      // against its 34 tables (35 with --er-link-run); a run declaring only some fails.
      val repair = ExportEvidence.repairEra(run.runManifest).fold(m => fail(m), identity)
      val (problems, digests) = ExportEvidence.logicalProblems(
        run,
        withUpstream = linkRun.nonEmpty,
        historicalPreRepair = !repair
      )
      assertEquals(problems, Vector.empty)
      val tableCount = (if repair then 37 else 34) + (if linkRun.nonEmpty then 1 else 0)
      assertEquals(digests.size, tableCount, s"repair-01 run: $repair")
      assertEquals(digests("researcher_node")._1, 84L)
      assertEquals(digests("work_node")._1, 15L)
      assertEquals(digests("authored_edge")._1, 84L)
      // a repair-01 run: job 4 recomputed from its own component tables (D4: descriptive only),
      // the job-9s tables recomputed from its memberships
      if repair then
        assertEquals(StructureEvidence.componentWindowProblems(run), Vector.empty)
        assertEquals(StructureEvidence.temporalStructureProblems(run), Vector.empty)
    }
  }

  test("S11 real sample: RECONCILED, zero integrity violations, Topic empty with a reason") {
    check {
      val recon = run.rows("pair_reconciliation").head
      assertEquals(R.str(recon, "status"), "RECONCILED")
      assertEquals(R.lng(recon, "onlyInCandidates"), 0L)
      assertEquals(R.lng(recon, "onlyInCanonical"), 0L)
      assertEquals(R.bool(recon, "distinctPairSetsEqual"), true)
      assertEquals(R.lng(recon, "unexplainedRepeatedCandidates"), 0L)
      assertEquals(R.lng(recon, "danglingCandidates"), 0L)
      assertEquals(run.violations, Vector.empty)
      assertEquals(run.summary("reconciliationStatus").str, "RECONCILED")
      val facts = run.summaryReconciliation
      assertEquals(facts("distinctPairSetsEqual"), 1L, facts.toString)
      assertEquals(facts("onlyInCandidates"), 0L)
      assertEquals(facts("onlyInCanonical"), 0L)
      assertEquals(facts("unexplainedRepeatedCandidates"), 0L)
      assertEquals(facts("danglingCandidates"), 0L)
      assertEquals(facts("duplicateWorkLine"), R.lng(recon, "duplicateWorkLine"))
      assertEquals(run.violationsByCode, Vector.empty)
      assertEquals(run.gateReasons, Vector.empty)
      assertEquals(run.gatePassed, true)
      // every window's label propagation converged (the only accepted community result, HA2)
      windows.foreach { w =>
        assertEquals(run.communityStatus(w.key), "CONVERGED", w.key)
        run
          .windowRows("community", w.key)
          .foreach(x => assertEquals(R.str(x, "status"), "CONVERGED", w.key))
      }
      val topic = run.exportTable("topic")
      assertEquals(topic("rowCount").num, 0.0)
      assert(topic.obj.get("emptyReason").exists(_.strOpt.exists(_.nonEmpty)), topic.toString)
      assertEquals(run.table("topic").count(), 0L)
      assertEquals(run.summary("dataScope").str, "REAL_SAMPLE")
    }
  }
