package scholarchain.spark.independent

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.{HexFormat, Locale}

import scala.collection.mutable
import scala.concurrent.duration.Duration
import scala.jdk.CollectionConverters.*

import scholarchain.core.json.Wire
import scholarchain.core.model.{CanonicalResearcher, WorkRecord}
import scholarchain.spark.output.Tables

import IntegrationParquet.{Row, Table}

// OPT-IN (integration sample). Independent verification of a PRESERVED, completed
// RunCollaborationAnalysis output (an integration-sample run) against test-engineer's own
// oracles, recomputed from the RAW inputs. Nothing is run and nothing is written: the suite only
// reads, and it never obtains a SparkSession (the exported Parquet files are read directly by
// IntegrationParquet).
//
// CONDITIONAL ON ER: every check verifies the Spark analytics CONDITIONAL on the canonical ER
// assignments (canonical-researcher memberMentionIds). The correctness of those ER assignments
// (CONFLICT / UNRESOLVED decisions, cluster membership) is NOT reviewed by this suite.
//
// NOT verified by this suite:
//   - ID formulas: edgeId, componentId, communityId, pathId and other identifiers are used only to
//     join rows (and for uniqueness); their values are never recomputed;
//   - provenance columns (never read), and algorithmVersion / graphCompleteness of k_core and
//     path_statistics, weighting / assignmentSource of bridge_measure;
//   - tables it does not read: researcher_node, work_node, author_mention_node, authored_edge,
//     mention_decision_link, capped_work, pair_reconciliation, integrity_violation, stage_count, cross_community_edge, temporal_delta,
//     semantic_summary, the enrichment tables, authorship_affiliation, and digests / checksums;
//   - SAMPLED_SOURCES path statistics: their sampled values (reachablePairs, averageDistance,
//     effectiveDiameter, maxObservedDistance) are not reproduced; only method, scope and sample
//     fields are checked;
//   - the I0 column check is self-consistency only: each file's columns are compared with the
//     production Tables descriptor, not with an independent schema;
//   - the DBLP XML extraction route is required (jobs/dblp-xml-extract); a SPARQL-route ingest run
//     is not supported.
//
// Inputs (all required once any is set; system property of the forked test JVM, or environment
// variable, which the forked JVM inherits from sbt):
//   - scholarchain.p6.integration.out / SCHOLARCHAIN_P6_INTEGRATION_OUT: the run's --out directory
//     (holds _manifest/run-manifest.json, export-manifest.json and run_id=<runId>/<table>);
//   - scholarchain.p6.integration.ingest / SCHOLARCHAIN_P6_INTEGRATION_INGEST: the Hadoop run
//     directory (jobs/dblp-xml-extract/work and jobs/dblp-xml-extract/author-mention);
//   - scholarchain.p6.integration.erResearcher / SCHOLARCHAIN_P6_INTEGRATION_ER_RESEARCHER: the
//     researcher ER run directory (canonical-researcher; match-decision is never read);
//   - scholarchain.p6.integration.erExport / SCHOLARCHAIN_P6_INTEGRATION_ER_EXPORT: the ER
//     upstream-projection run directory (its manifest pins the canonical-researcher file);
//   - scholarchain.p6.integration.pathPairs / SCHOLARCHAIN_P6_INTEGRATION_PATH_PAIRS: the path
//     pairs file given to the run.
// Otherwise every test is skipped with an explicit message.
//
// Oracles (never the Spark jobs or core LabelPropagation; core record decoders only): works from
// dblp-xml-extract/work, D1 resolution (a mention resolves to the only canonical researcher
// listing it), then per window (every window of spark.windows) Oracle.window (teams, edges,
// metrics), Oracle.components, Oracle.coreness / kcoreIterations, Oracle.minLabelIterations,
// Oracle.bridges, Oracle.pathEvidence, Oracle.pathStats, and for communities the reference named
// by the run manifest's spark.community.algorithm: label-propagation-v2 -> LpaV2Reference, key
// absent -> Oracle.labelPropagation (v1), any other value fails explicitly. Every mismatch of a
// test is collected (counts and samples); a test never stops at the first one.
object IntegrationSample:
  val Names: Vector[String] = Vector("out", "ingest", "erResearcher", "erExport", "pathPairs")

  def envName(name: String): String =
    val upper = name.replaceAll("([a-z])([A-Z])", "$1_$2").toUpperCase(Locale.ROOT)
    s"SCHOLARCHAIN_P6_INTEGRATION_$upper"

  def setting(name: String): Option[String] =
    sys.props
      .get(s"scholarchain.p6.integration.$name")
      .orElse(sys.env.get(envName(name)))
      .filter(_.trim.nonEmpty)

  def enabled: Boolean = Names.exists(n => setting(n).isDefined)

  val ErCaveat: String =
    "These checks verify the analytics CONDITIONAL on the canonical ER assignments " +
      "(canonical-researcher memberMentionIds); the correctness of those ER assignments " +
      "(CONFLICT/UNRESOLVED decisions) is NOT reviewed by this suite"

  val SkipMessage: String =
    "IntegrationSampleVerificationSuite is opt-in and was SKIPPED: set " +
      "-Dscholarchain.p6.integration.{out,ingest,erResearcher,erExport,pathPairs} (or the " +
      "SCHOLARCHAIN_P6_INTEGRATION_* environment variables) to a completed integration-sample " +
      "run and its input run directories. " + ErCaveat

class IntegrationSampleVerificationSuite extends munit.FunSuite:
  import IntegrationSample.ErCaveat

  // Driver-side oracles over a few thousand researchers per window; the suite only reads.
  override def munitTimeout: Duration = Duration(30, "min")

  private val V1 = "label-propagation-v1"
  private val V2 = "label-propagation-v2"

  private def check(body: => Unit): Unit =
    assume(IntegrationSample.enabled, IntegrationSample.SkipMessage)
    val missing = IntegrationSample.Names.filter(n => IntegrationSample.setting(n).isEmpty)
    val names = missing.map { n =>
      s"scholarchain.p6.integration.$n (${IntegrationSample.envName(n)})"
    }
    assert(
      missing.isEmpty,
      "IntegrationSampleVerificationSuite is enabled but required settings are missing: " +
        names.mkString(", ")
    )
    body

  private def verdict(title: String, mm: Mismatches): Unit =
    if !mm.isEmpty then fail(s"$title: ${mm.total} mismatches. $ErCaveat.${mm.summary}")

  // ---------------------------------------------------------------- inputs

  private def path(name: String): Path =
    val value = IntegrationSample
      .setting(name)
      .getOrElse(fail(s"scholarchain.p6.integration.$name is not set"))
    Path.of(value)

  private def json(p: Path): ujson.Value = ujson.read(Files.readString(p, UTF_8))

  private def manifestOf(dir: Path): ujson.Value =
    json(dir.resolve("_manifest").resolve("run-manifest.json"))

  private lazy val outDir: Path = path("out")
  private lazy val ingestDir: Path = path("ingest")
  private lazy val erDir: Path = path("erResearcher")
  private lazy val runManifest: ujson.Value = manifestOf(outDir)
  private lazy val exportManifest: ujson.Value = json(outDir.resolve("export-manifest.json"))
  private lazy val runId: String = runManifest("runId").str
  private lazy val runDir: Path = outDir.resolve(s"run_id=$runId")

  private lazy val params: Map[String, String] =
    runManifest("parameters").obj.toMap.map((k, v) => k -> v.str)

  private def param(key: String): String =
    params.getOrElse(key, fail(s"$key is missing from the run manifest parameters"))

  private def intParam(key: String): Int = param(key).toInt

  private def jsonFiles(root: Path): Vector[Path] =
    assert(Files.isDirectory(root), s"input directory $root does not exist")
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
    finally walk.close()

  // Streams the non-blank lines of every data file below `root` (inputs are never held whole).
  private def eachLine(root: Path)(f: String => Unit): Unit =
    jsonFiles(root).foreach { p =>
      val reader = Files.newBufferedReader(p, UTF_8)
      try
        var line = reader.readLine()
        while line != null do
          if line.trim.nonEmpty then f(line)
          line = reader.readLine()
      finally reader.close()
    }

  private def sha256(p: Path): String =
    val md = MessageDigest.getInstance("SHA-256")
    val in = Files.newInputStream(p)
    try
      val buffer = new Array[Byte](1 << 16)
      var n = in.read(buffer)
      while n >= 0 do
        md.update(buffer, 0, n)
        n = in.read(buffer)
    finally in.close()
    HexFormat.of().formatHex(md.digest())

  private def extractDir(dataset: String): Path =
    ingestDir.resolve("jobs").resolve("dblp-xml-extract").resolve(dataset)

  // Only the fields the oracles need are kept from each work line.
  private final case class WorkLite(workId: String, year: Option[Int], mentions: Vector[String])

  private final case class WorkLoad(
      works: Vector[WorkLite],
      duplicateLines: Long,
      conflicts: Vector[String]
  )

  private lazy val workLoad: WorkLoad =
    val byId = mutable.HashMap[String, WorkLite]()
    var duplicates = 0L
    val conflicts = Vector.newBuilder[String]
    eachLine(extractDir("work")) { line =>
      val w = Wire
        .decode[WorkRecord](line)
        .fold(fs => fail(s"work line rejected: $fs"), identity)
      val lite = WorkLite(w.workId.value, w.validYear, w.authors.map(_.mentionId.value))
      val previous = byId.get(lite.workId)
      if previous.isEmpty then byId(lite.workId) = lite
      else
        duplicates += 1
        if !previous.contains(lite) then conflicts += lite.workId
    }
    WorkLoad(byId.values.toVector.sortBy(_.workId), duplicates, conflicts.result())

  private def works: Vector[WorkLite] = workLoad.works

  // mentionId -> the distinct canonical researchers listing it in memberMentionIds.
  private lazy val owners: Map[String, Vector[String]] =
    val m = mutable.HashMap[String, Vector[String]]()
    eachLine(erDir.resolve("canonical-researcher")) { line =>
      val r = Wire
        .decode[CanonicalResearcher](line)
        .fold(fs => fail(s"canonical-researcher line rejected: $fs"), identity)
      val id = r.researcherId.value
      r.memberMentionIds.foreach { mention =>
        val current = m.getOrElse(mention.value, Vector.empty)
        if !current.contains(id) then m(mention.value) = current :+ id
      }
    }
    m.toMap

  // D1 resolution, CONDITIONAL on the canonical ER output: a mention resolves to the only canonical
  // researcher listing it; no owner or several owners -> unresolved.
  private lazy val resolution: Map[String, Option[String]] =
    val pairs = works.flatMap(_.mentions).map { m =>
      m -> owners.get(m).filter(_.size == 1).map(_.head)
    }
    pairs.toMap

  private lazy val oracleWorks: Vector[Oracle.Work] = works.map { w =>
    Oracle.Work(w.workId, w.year, w.mentions.map(m => Oracle.Mention(m, resolution(m))))
  }

  private lazy val windows: Vector[Oracle.Window] =
    ujson.read(param("spark.windows")).arr.toVector.map { w =>
      val window = Oracle.Window(w("label").str, w("startYear").num.toInt, w("endYear").num.toInt)
      assertEquals(window.key, w("windowKey").str, "window key of spark.windows")
      window
    }

  private lazy val sparkCap: Int = intParam("spark.maxPairExpansionTeamSize")

  private lazy val algorithm: String =
    val key = "spark.community.algorithm"
    val value = params.get(key)
    if value.isEmpty then V1
    else if value.contains(V2) then V2
    else
      fail(
        s"$key = '${value.get}' in the run manifest: this suite verifies only $V2 " +
          s"(LpaV2Reference) and $V1 (key absent; Oracle.labelPropagation)"
      )

  private final case class Communities(
      labels: Map[String, String],
      status: String,
      iterations: Int
  ):
    def parts: Set[Set[String]] = labels.groupBy(_._2).values.map(_.keySet).toSet

  // The community reference named by the run manifest, on an oracle window graph.
  private def runCommunities(g: Oracle.OGraph, clue: String): Communities =
    val selfWeight = param("spark.community.selfWeight").toDouble
    val cap = intParam("spark.community.iterationCap")
    val lookback = intParam("spark.community.cycleLookback")
    if algorithm == V2 then
      val edges = g.adj.toVector.flatMap { (a, m) =>
        m.toVector.collect { case (b, w) if a < b => (a, b, w) }
      }
      val result = LpaV2Reference
        .build(g.nodes, edges)
        .flatMap(rg => LpaV2Reference.run(rg, selfWeight, cap, lookback))
        .fold(m => fail(s"$clue: the $V2 reference failed: $m"), identity)
      Communities(result.labels, result.status, result.iterations)
    else
      val result = Oracle.labelPropagation(g, selfWeight, cap, lookback)
      Communities(result.labels, result.status, result.iterations)

  // Every oracle quantity of one window, computed once and only when a test needs it.
  private final class WindowOracle(val window: Oracle.Window):
    lazy val outcome: Oracle.WindowOutcome = Oracle.window(oracleWorks, window, sparkCap)
    lazy val graph: Oracle.OGraph = outcome.graph
    lazy val component: Map[String, String] = Oracle.components(graph)
    lazy val coreness: Map[String, Int] = Oracle.coreness(graph)
    lazy val teams: Map[String, Oracle.Team] = outcome.teams.map(t => t.workId -> t).toMap
    lazy val communities: Communities = runCommunities(graph, window.key)

  private lazy val oracles: Map[String, WindowOracle] =
    windows.map(w => w.key -> WindowOracle(w)).toMap

  private lazy val pathPairs: Vector[(String, String)] =
    val lines = Files.readAllLines(path("pathPairs"), UTF_8).asScala.toVector.map(_.trim)
    lines.filter(l => l.nonEmpty && !l.startsWith("#")).map { l =>
      val parts = l.split("\\s+")
      if parts.length != 2 then fail(s"path pair line '$l' does not name two researchers")
      (parts(0), parts(1))
    }

  // ---------------------------------------------------------------- exported tables

  private def descriptor(name: String): Set[String] =
    Tables.byName(name).struct.fieldNames.toSet - Tables.PartitionColumn

  // Exact column names; every read column must be in the table's Tables descriptor, else the test
  // fails explicitly with the descriptor's column list (no name is guessed or searched for).
  // bridge_measure: the columns of its Tables descriptor (assignmentSource, communityId,
  // communityStatus, crossCommunityDegree, degree, distinctNeighbouringCommunities,
  // graphCompleteness, participationCoefficient, participationStatus, provenance, researcherId,
  // weighting, windowKey). k_core: `coreness` (JOBS.md section 8: CONVERGED gives the exact
  // coreness).
  private val CoreCol = "coreness"
  private val DegreeCol = "degree"
  private val CrossCol = "crossCommunityDegree"
  private val DistinctCol = "distinctNeighbouringCommunities"
  private val ParticipationCol = "participationCoefficient"
  private val ParticipationStatusCol = "participationStatus"
  private val CommunityStatusCol = "communityStatus"

  // JOBS.md section 7: degree 0 has no participation value and this status (never NaN).
  private val ZeroDegreeStatus = "UNDEFINED_ZERO_DEGREE"

  private def read(name: String, columns: String*): Table =
    val cols = descriptor(name)
    val missing = columns.filterNot(cols.contains)
    if missing.nonEmpty then
      fail(s"$name has no column ${missing.mkString(", ")}; descriptor: ${cols.toVector.sorted}")
    IntegrationParquet.readTable(runDir, name, columns.toSet)

  private lazy val mentionResT: Table = read("mention_resolution", "mentionId", "researcherId")

  private lazy val windowDefT: Table = read("window_definition", "duplicateWorkLinesRemoved")

  private val CoverageColumns: Vector[String] = Vector(
    "worksInWindow",
    "worksCapped",
    "resolvedWorkPairs",
    "resolvedWorkPairsCapped",
    "maxPairExpansionTeamSize",
    "researcherCount",
    "edgeCount"
  )

  private lazy val coverageT: Table =
    val cols = Vector("windowKey", "graphCompleteness") ++ CoverageColumns
    read("graph_coverage", cols*)

  private lazy val edgesT: Table = read(
    "coauthored_with",
    "edgeId",
    "researcherA",
    "researcherB",
    "windowKey",
    "jointPublicationCount",
    "firstCollaborationYear",
    "lastCollaborationYear",
    "representativeWorkIds",
    "representativeWorkLimit",
    "graphCompleteness"
  )

  private lazy val supportT: Table =
    read("coauthor_edge_support", "edgeId", "windowKey", "workId", "year")

  private lazy val metricsT: Table = read(
    "researcher_collaboration_metrics",
    "researcherId",
    "windowKey",
    "publicationCount",
    "coauthorOccurrencesObserved",
    "coauthorOccurrencesResolved",
    "unresolvedMentionContribution",
    "averageCoauthorsObserved",
    "averageCoauthorsResolved",
    "maximumCoauthorsObserved",
    "maximumCoauthorsResolved",
    "maximumTeamWorkCount",
    "maximumTeamRepresentativeWorkIds",
    "maximumTeamRepresentativeLimit",
    "cappedWorkCount",
    "cappedResolvedCoauthorOccurrences",
    "distinctResolvedCoauthors",
    "weightedDegree",
    "graphCompleteness"
  )

  private lazy val maxTeamT: Table = read(
    "maximum_team_work",
    "researcherId",
    "windowKey",
    "workId",
    "year",
    "coauthorsObserved",
    "coauthorsResolved"
  )

  private lazy val compMemberT: Table =
    read("component_membership", "researcherId", "windowKey", "componentId", "status")

  private lazy val compSummaryT: Table = read(
    "component_summary",
    "componentId",
    "windowKey",
    "minimumMember",
    "size",
    "edgeCount",
    "status",
    "iterations",
    "iterationCap"
  )

  private lazy val commMemberT: Table =
    read("community_membership", "researcherId", "windowKey", "communityId", "status")

  private lazy val communityT: Table = read(
    "community",
    "communityId",
    "windowKey",
    "algorithmVersion",
    "minimumMember",
    "size",
    "internalEdgeCount",
    "internalWeight",
    "status",
    "iterations",
    "iterationCap",
    "cycleLookback"
  )

  private lazy val bridgeT: Table = read(
    "bridge_measure",
    "researcherId",
    "windowKey",
    "communityId",
    DegreeCol,
    CrossCol,
    DistinctCol,
    ParticipationCol,
    ParticipationStatusCol,
    CommunityStatusCol
  )

  // k_core descriptor (core AnalyticsGraph.scala, KCore): researcherId, windowKey, coreness,
  // corenessUpperBound, degree, status, iterations, iterationCap, algorithmVersion,
  // graphCompleteness, provenance.
  private lazy val kcoreT: Table = read(
    "k_core",
    "researcherId",
    "windowKey",
    CoreCol,
    "corenessUpperBound",
    "degree",
    "status",
    "iterations",
    "iterationCap"
  )

  private lazy val pathEvidenceT: Table = read(
    "path_evidence",
    "windowKey",
    "sourceResearcherId",
    "targetResearcherId",
    "componentStatus",
    "maxDepth",
    "status",
    "distance",
    "researcherPath"
  )

  private lazy val pathStatsT: Table = read(
    "path_statistics",
    "windowKey",
    "componentId",
    "scopeSize",
    "scopeComponentCount",
    "exactDiameter",
    "method",
    "effectiveDiameterPercentile",
    "reachablePairs",
    "averageDistance",
    "effectiveDiameter",
    "maxObservedDistance",
    "componentStatus",
    "sampleSize",
    "sampleSeed"
  )

  private def allTables: Vector[Table] = Vector(
    windowDefT,
    mentionResT,
    coverageT,
    edgesT,
    supportT,
    metricsT,
    maxTeamT,
    compMemberT,
    compSummaryT,
    commMemberT,
    communityT,
    bridgeT,
    kcoreT,
    pathEvidenceT,
    pathStatsT
  )

  private def exportTable(name: String): ujson.Value =
    val all = exportManifest("tables").arr.toVector
    all.find(_("tableName").str == name).getOrElse(fail(s"$name missing from export-manifest.json"))

  private def pairOf(r: Row): (String, String) =
    (IR.str(r, "researcherA"), IR.str(r, "researcherB"))

  private def edgeView(r: Row): Views.EdgeView =
    Views.EdgeView(
      IR.lng(r, "jointPublicationCount"),
      IR.lng(r, "firstCollaborationYear").toInt,
      IR.lng(r, "lastCollaborationYear").toInt,
      IR.strs(r, "representativeWorkIds")
    )

  private def metricView(r: Row): Views.MetricView =
    Views.MetricView(
      IR.lng(r, "publicationCount"),
      IR.lng(r, "coauthorOccurrencesObserved"),
      IR.lng(r, "coauthorOccurrencesResolved"),
      IR.lng(r, "unresolvedMentionContribution"),
      IR.lng(r, "maximumCoauthorsObserved"),
      IR.lng(r, "maximumCoauthorsResolved"),
      IR.lng(r, "maximumTeamWorkCount"),
      IR.strs(r, "maximumTeamRepresentativeWorkIds"),
      IR.lng(r, "cappedWorkCount"),
      IR.lng(r, "cappedResolvedCoauthorOccurrences"),
      IR.lng(r, "distinctResolvedCoauthors"),
      IR.lng(r, "weightedDegree")
    )

  private def coverageOf(o: WindowOracle): Vector[Long] =
    val x = o.outcome
    Vector(
      x.teams.size.toLong,
      x.capped.size.toLong,
      x.resolvedPairs,
      x.cappedPairs,
      sparkCap.toLong,
      x.nodes.size.toLong,
      x.edges.size.toLong
    )

  private def communityOf(mm: Mismatches, key: String): Map[String, String] =
    val entries = commMemberT.rowsIn(key).map { r =>
      IR.str(r, "researcherId") -> IR.str(r, "communityId")
    }
    mm.keyed("community_membership", key, entries)

  private type BridgeView = (Long, Long, Long, Option[Double])

  private def bridgeRow(r: Row): BridgeView =
    val participation = IR.optDbl(r, ParticipationCol)
    (IR.lng(r, DegreeCol), IR.lng(r, CrossCol), IR.lng(r, DistinctCol), participation)

  private def compareBridges(
      mm: Mismatches,
      category: String,
      key: String,
      want: Map[String, Oracle.Bridge],
      got: Map[String, BridgeView]
  ): Unit =
    want.toVector.sortBy(_._1).foreach { (v, b) =>
      val distinct = b.distinctCommunities.toLong
      val expected = (b.degree.toLong, b.cross.toLong, distinct, b.participation)
      val actual = got.get(v)
      if actual.isEmpty then mm.add(s"$category: missing", s"$key $v: expected $expected")
      else
        val a = actual.get
        val counts = (a._1, a._2, a._3) == (expected._1, expected._2, expected._3)
        if !counts || !Views.closeOpt(a._4, expected._4) then
          mm.add(s"$category: differs", s"$key $v: expected $expected, got $a")
    }
    got.keys.toVector.sorted.filterNot(want.contains).foreach { v =>
      mm.add(s"$category: unexpected", s"$key $v")
    }

  private def checkConvergence(
      mm: Mismatches,
      what: String,
      where: String,
      converged: Boolean,
      iterations: Int,
      status: String,
      gotIterations: Long
  ): Unit =
    // JOBS.md sections 4 and 8: CONVERGED at the first iteration without change; at the cap
    // UNCONVERGED with iterations = cap (the oracle reports iterations = cap there too).
    val expected = if converged then "CONVERGED" else "UNCONVERGED"
    mm.same(s"$what status", where, expected, status)
    mm.same(s"$what iterations", where, iterations.toLong, gotIterations)

  // ---------------------------------------------------------------- tests

  test("I0 exported tables: row counts (per window) equal the export manifest; columns = Tables") {
    check {
      val mm = Mismatches()
      allTables.foreach { t =>
        val entry = exportTable(t.name)
        mm.same("rowCount", t.name, entry("rowCount").num.toLong, t.rows.size.toLong)
        mm.same("fileCount", t.name, entry("fileCount").num.toLong, t.files.toLong)
        if t.files > 0 then mm.same("file columns", t.name, descriptor(t.name), t.fileColumns)
        t.problems.foreach(p => mm.add("file problems", s"${t.name}: $p"))
        if Tables.byName(t.name).windowed then
          val parts = entry("partitions").arr.toVector
          val want = parts.map(p => p("values").arr.head("value").str -> p("rowCount").num.toLong)
          val got = t.byWindow.map((k, v) => k -> v.size.toLong)
          mm.maps("partition rowCount", t.name, want.filter(_._2 > 0).toMap, got)
      }
      verdict("I0 exported tables", mm)
    }
  }

  test("I1 inputs: run identities, ER pin, works, author mentions, mention_resolution") {
    check {
      val mm = Mismatches()
      val ingestRun = manifestOf(ingestDir)("runId").str
      val erRun = manifestOf(erDir)("runId").str
      val projection = manifestOf(path("erExport"))
      val inputs = runManifest("inputs").arr.toVector
      def input(dataset: String): Vector[ujson.Value] =
        inputs.filter(_("selection").str.startsWith(s"dataset=$dataset;"))
      val parents = runManifest("parentRunIds").arr.toVector.map(_.str).toSet
      mm.same("ingest run is a parent of the Spark run", ingestRun, true, parents(ingestRun))
      mm.same("ER run is a parent of the Spark run", erRun, true, parents(erRun))
      val workInputs = input("work")
      mm.same("work input snapshot", "work", Vector(ingestRun), workInputs.map(_("snapshot").str))
      val workDir = extractDir("work")
      workInputs.foreach { i =>
        val uri = Path.of(i("uri").str.stripPrefix("file:"))
        val same = Files.exists(uri) && Files.exists(workDir) && Files.isSameFile(uri, workDir)
        mm.same("work input = the given ingest work directory", uri.toString, true, same)
      }
      val erInputs = input("canonical-researcher").map(_("snapshot").str)
      mm.same("canonical-researcher input snapshot", "ER", Vector(erRun), erInputs)
      val linkRun = param("spark.erLinkRunId")
      mm.same("projection run = spark.erLinkRunId", "erExport", linkRun, projection("runId").str)
      val projectedEr = projection("parameters")("projection.researcherErRunId").str
      mm.same("projection researcher ER run", "erExport", erRun, projectedEr)
      // the canonical-researcher files read here are the ones the projection pinned (SHA-256)
      val pinned = projection("inputs").arr.toVector.map(i => i("uri").str -> i("checksum").str)
      jsonFiles(erDir.resolve("canonical-researcher")).foreach { f =>
        val uri = s"$erRun/canonical-researcher/${f.getFileName}"
        val pins = pinned.filter(_._1 == uri).map(_._2)
        val digest = Vector(s"sha256:${sha256(f)}")
        mm.same("canonical-researcher file pinned by the projection", uri, digest, pins)
      }
      workLoad.conflicts.foreach(id => mm.add("conflicting duplicate work lines", id))
      windowDefT.rows.foreach { r =>
        val removed = IR.lng(r, "duplicateWorkLinesRemoved")
        mm.same("duplicateWorkLinesRemoved", "window_definition", workLoad.duplicateLines, removed)
      }
      val exportWindows = exportManifest("windows").arr.toVector
      val exportKeys = exportWindows.map(_("window")("windowKey").str).toSet
      val windowKeys = windows.map(_.key).toSet
      mm.same("export-manifest windows = spark.windows", "windows", windowKeys, exportKeys)
      mm.same("four windows", "windows", 4, windows.size)
      exportWindows.foreach { e =>
        val key = e("window")("windowKey").str
        val unknownYear = works.count(_.year.isEmpty).toLong
        mm.same("canonicalWorks", key, works.size.toLong, e("canonicalWorks").num.toLong)
        mm.same("excludedUnknownYear", key, unknownYear, e("excludedUnknownYear").num.toLong)
        oracles.get(key).foreach { o =>
          val inWindow = e("worksInWindow").num.toLong
          mm.same("worksInWindow", key, o.outcome.teams.size.toLong, inWindow)
        }
      }
      // the author-mention dataset agrees with the authors of the work records
      val fromWorks = works.flatMap(w => w.mentions.map(_ -> w.workId)).toSet
      val fromMentions = mutable.HashSet[(String, String)]()
      eachLine(extractDir("author-mention")) { line =>
        val m = ujson.read(line)
        val version = m("schemaVersion").str
        mm.same("author-mention schemaVersion", line.take(120), "author-mention-v1", version)
        fromMentions += (m("mentionId").str -> m("workId").str)
      }
      val category = "author-mention (mentionId, workId) vs work authors"
      mm.sets(category, "ingest", fromWorks, fromMentions.toSet)
      // mention_resolution as published equals the D1 resolution derived from canonical-researcher
      val entries = mentionResT.rows.map { r =>
        IR.str(r, "mentionId") -> IR.optStr(r, "researcherId")
      }
      val got = mm.keyed("mention_resolution", "run", entries)
      mm.maps("mention_resolution researcherId", "run", resolution, got)
      verdict("I1 inputs", mm)
    }
  }

  test("I2 coauthored_with (pair, joint count, first/last year), support, coverage per window") {
    check {
      val mm = Mismatches()
      val k = intParam("spark.representativeWorkLimit")
      windows.foreach { w =>
        val key = w.key
        val o = oracles(key)
        val rows = edgesT.rowsIn(key)
        val got = mm.keyed("coauthored_with", key, rows.map(r => pairOf(r) -> edgeView(r)))
        val want = o.outcome.edges.map((p, e) => p -> Views.edge(e, k))
        mm.maps("coauthored_with edge (weight, first, last, representatives)", key, want, got)
        rows.foreach { r =>
          val where = s"$key ${pairOf(r)}"
          val limit = IR.lng(r, "representativeWorkLimit")
          mm.same("representativeWorkLimit", where, k.toLong, limit)
          val completeness = IR.str(r, "graphCompleteness")
          mm.same("edge graphCompleteness", where, o.outcome.completeness, completeness)
        }
        val ids = rows.map(r => IR.str(r, "edgeId") -> pairOf(r))
        val edgeIds = mm.keyed("coauthored_with edgeId", key, ids)
        val support = supportT.rowsIn(key).flatMap { r =>
          val id = IR.str(r, "edgeId")
          if !edgeIds.contains(id) then
            mm.add("support row names no edge of its window", s"$key $id")
          edgeIds.get(id).map(p => (p, IR.str(r, "workId"), IR.lng(r, "year").toInt))
        }
        val wantSupport = o.outcome.edges.values.toVector.flatMap { e =>
          e.support.map((workId, year) => ((e.a, e.b), workId, year))
        }
        mm.sets("coauthor_edge_support (pair, work, year)", key, wantSupport.toSet, support.toSet)
        mm.same("coauthor_edge_support duplicate rows", key, support.size, support.toSet.size)
        val coverage = coverageT.rowsIn(key)
        mm.same("graph_coverage rows", key, 1, coverage.size)
        coverage.foreach { r =>
          val gotCounts = CoverageColumns.map(c => c -> IR.lng(r, c))
          mm.same("graph_coverage counts", key, CoverageColumns.zip(coverageOf(o)), gotCounts)
          val completeness = IR.str(r, "graphCompleteness")
          mm.same("graph_coverage completeness", key, o.outcome.completeness, completeness)
        }
      }
      verdict("I2 coauthor edges", mm)
    }
  }

  test("I3 researcher_collaboration_metrics (P, C, T, T_res, T_unres, A, M, W) and M_r works") {
    check {
      val mm = Mismatches()
      val limit = intParam("spark.maximumTeamRepresentativeLimit")
      windows.foreach { w =>
        val key = w.key
        val o = oracles(key)
        val rows = metricsT.rowsIn(key)
        val entries = rows.map(r => IR.str(r, "researcherId") -> metricView(r))
        val got = mm.keyed("metrics", key, entries)
        val want = o.outcome.metrics.map((id, m) => id -> Views.metric(m, limit))
        val category = "metric row (P, T, T_res, T_unres, M, M_res, M works, capped, C, W)"
        mm.maps(category, key, want, got)
        rows.foreach { r =>
          val id = IR.str(r, "researcherId")
          val where = s"$key $id"
          o.outcome.metrics.get(id).foreach { m =>
            val a = IR.dbl(r, "averageCoauthorsObserved")
            if !Views.close(a, m.a) then mm.add("A_r observed", s"$where: expected ${m.a}, got $a")
            val aRes = IR.dbl(r, "averageCoauthorsResolved")
            if !Views.close(aRes, m.aRes) then
              mm.add("A_r resolved", s"$where: expected ${m.aRes}, got $aRes")
          }
          val gotLimit = IR.lng(r, "maximumTeamRepresentativeLimit")
          mm.same("maximumTeamRepresentativeLimit", where, limit.toLong, gotLimit)
          val completeness = IR.str(r, "graphCompleteness")
          mm.same("metric graphCompleteness", where, o.outcome.completeness, completeness)
        }
        val wantMax = o.outcome.metrics.toVector.flatMap { (id, m) =>
          m.maxWorks.map { workId =>
            val t = o.teams(workId)
            (id, workId, t.year.getOrElse(0), (t.observed - 1).toLong, (t.r - 1).toLong)
          }
        }
        val gotMax = maxTeamT.rowsIn(key).map { r =>
          (
            IR.str(r, "researcherId"),
            IR.str(r, "workId"),
            IR.lng(r, "year").toInt,
            IR.lng(r, "coauthorsObserved"),
            IR.lng(r, "coauthorsResolved")
          )
        }
        mm.sets("maximum_team_work (r, work, year, obs, res)", key, wantMax.toSet, gotMax.toSet)
        mm.same("maximum_team_work duplicate rows", key, gotMax.size, gotMax.toSet.size)
      }
      verdict("I3 metrics", mm)
    }
  }

  test("I4 component_membership / component_summary equal union-find per window") {
    check {
      val mm = Mismatches()
      windows.foreach { w =>
        val key = w.key
        val o = oracles(key)
        val entries = compMemberT.rowsIn(key).map { r =>
          IR.str(r, "researcherId") -> IR.str(r, "componentId")
        }
        val compOf = mm.keyed("component_membership", key, entries)
        mm.sets("component_membership researchers", key, o.graph.nodes.toSet, compOf.keySet)
        val gotParts = compOf.groupBy(_._2).values.map(_.keySet).toSet
        val wantParts = o.component.groupBy(_._2).values.map(_.keySet).toSet
        mm.partitions("component partition", key, wantParts, gotParts)
        val byComponent = o.outcome.edges.keys.toVector.groupBy(p => o.component(p._1))
        val edgeCounts = byComponent.map((c, ps) => c -> ps.size.toLong)
        val want = o.component.groupBy(_._2).map { (min, ms) =>
          min -> (ms.size.toLong, edgeCounts.getOrElse(min, 0L))
        }
        val summary = compSummaryT.rowsIn(key)
        val sizes = summary.map { r =>
          IR.str(r, "minimumMember") -> (IR.lng(r, "size"), IR.lng(r, "edgeCount"))
        }
        val gotSizes = mm.keyed("component_summary minimumMember", key, sizes)
        mm.maps("component_summary (size, edgeCount) by minimumMember", key, want, gotSizes)
        val ids = summary.map(r => IR.str(r, "componentId") -> IR.str(r, "minimumMember"))
        val minOf = mm.keyed("component_summary componentId", key, ids)
        compOf.toVector.sortBy(_._1).foreach { (v, c) =>
          val expected = o.component.get(v)
          val category = "membership componentId -> summary minimumMember"
          if expected.nonEmpty then mm.same(category, s"$key $v", expected, minOf.get(c))
        }
      }
      verdict("I4 components", mm)
    }
  }

  test("I5 k_core coreness equals exact peeling per window") {
    check {
      val mm = Mismatches()
      val kcoreCap = intParam("spark.kcoreIterationCap")
      windows.foreach { w =>
        val key = w.key
        val o = oracles(key)
        // JOBS.md section 8: exact coreness only when the h-index update converges within the
        // cap; at the cap coreness is absent (only an upper bound is published).
        // At the cap the published corenessUpperBound is the h-index iterate after `cap`
        // synchronous updates (core_0 = degree), which Oracle.kcoreIterations returns; when the
        // oracle converges the upper bound is not asserted.
        val hIndex = Oracle.kcoreIterations(o.graph, kcoreCap)
        val converged = hIndex.converged
        val rows = kcoreT.rowsIn(key)
        val entries = rows.map(r => IR.str(r, "researcherId") -> IR.optLng(r, CoreCol))
        val got = mm.keyed("k_core", key, entries)
        val want = o.coreness.map((v, c) => v -> Option.when(converged)(c.toLong))
        mm.maps(s"k_core $CoreCol (oracle h-index converged: $converged)", key, want, got)
        rows.foreach { r =>
          val v = IR.str(r, "researcherId")
          val where = s"$key $v"
          if o.graph.nodes.contains(v) then
            mm.same("k_core degree", where, o.graph.degree(v).toLong, IR.lng(r, "degree"))
          if !converged then
            val bound = hIndex.values.get(v).map(_.toLong)
            val gotBound = IR.optLng(r, "corenessUpperBound")
            mm.same("k_core corenessUpperBound (h-index at the cap)", where, bound, gotBound)
        }
      }
      verdict("I5 k-core", mm)
    }
  }

  test("I6 component / k-core status and iterations equal the documented synchronous updates") {
    check {
      val mm = Mismatches()
      val componentCap = intParam("spark.componentIterationCap")
      val kcoreCap = intParam("spark.kcoreIterationCap")
      windows.foreach { w =>
        val key = w.key
        val o = oracles(key)
        val minLabel = Oracle.minLabelIterations(o.graph, componentCap)
        val summary = compSummaryT.rowsIn(key)
        summary.foreach { r =>
          val where = s"$key ${IR.str(r, "componentId")}"
          val cap = IR.lng(r, "iterationCap")
          mm.same("component iterationCap", where, componentCap.toLong, cap)
          val status = IR.str(r, "status")
          val iterations = IR.lng(r, "iterations")
          val (done, n) = (minLabel.converged, minLabel.iterations)
          checkConvergence(mm, "component", where, done, n, status, iterations)
        }
        val statusOf = summary.map(r => IR.str(r, "componentId") -> IR.str(r, "status")).toMap
        compMemberT.rowsIn(key).foreach { r =>
          val where = s"$key ${IR.str(r, "researcherId")}"
          val expected = statusOf.get(IR.str(r, "componentId"))
          val got = IR.optStr(r, "status")
          mm.same("component_membership status = summary status", where, expected, got)
        }
        val hIndex = Oracle.kcoreIterations(o.graph, kcoreCap)
        val selfCheck = "oracle self-check: h-index fixed point = peeling"
        if hIndex.converged then mm.maps(selfCheck, key, o.coreness, hIndex.values)
        kcoreT.rowsIn(key).foreach { r =>
          val where = s"$key ${IR.str(r, "researcherId")}"
          mm.same("k_core iterationCap", where, kcoreCap.toLong, IR.lng(r, "iterationCap"))
          val status = IR.str(r, "status")
          val iterations = IR.lng(r, "iterations")
          val (done, n) = (hIndex.converged, hIndex.iterations)
          checkConvergence(mm, "k_core", where, done, n, status, iterations)
        }
      }
      verdict("I6 convergence", mm)
    }
  }

  test("I7 community_membership / community equal the manifest's community reference") {
    check {
      val mm = Mismatches()
      val cap = intParam("spark.community.iterationCap")
      val lookback = intParam("spark.community.cycleLookback")
      windows.foreach { w =>
        val key = w.key
        val o = oracles(key)
        val c = o.communities
        val where = s"$key ($algorithm)"
        val commOf = communityOf(mm, key)
        mm.sets("community_membership researchers", key, o.graph.nodes.toSet, commOf.keySet)
        val gotParts = commOf.groupBy(_._2).values.map(_.keySet).toSet
        mm.partitions(s"community partition ($algorithm)", key, c.parts, gotParts)
        val rows = communityT.rowsIn(key)
        rows.foreach { r =>
          val id = s"$where ${IR.str(r, "communityId")}"
          mm.same("community status", id, c.status, IR.str(r, "status"))
          mm.same("community iterations", id, c.iterations.toLong, IR.lng(r, "iterations"))
          mm.same("community algorithmVersion", id, algorithm, IR.str(r, "algorithmVersion"))
          mm.same("community iterationCap", id, cap.toLong, IR.lng(r, "iterationCap"))
          mm.same("community cycleLookback", id, lookback.toLong, IR.lng(r, "cycleLookback"))
        }
        commMemberT.rowsIn(key).foreach { r =>
          val id = s"$where ${IR.str(r, "researcherId")}"
          mm.same("community_membership status", id, c.status, IR.str(r, "status"))
        }
        // the community rows describe the exported partition (internal counts on the window graph)
        val internal = mutable.HashMap[String, (Long, Long)]()
        o.outcome.edges.values.foreach { e =>
          val ca = commOf.get(e.a)
          if ca.nonEmpty && ca == commOf.get(e.b) then
            val (n, weight) = internal.getOrElse(ca.get, (0L, 0L))
            internal(ca.get) = (n + 1, weight + e.weight)
        }
        val members = commOf.groupBy(_._2).map((id, ms) => id -> ms.keySet)
        val want = members.map { (id, ms) =>
          val (n, weight) = internal.getOrElse(id, (0L, 0L))
          id -> (ms.min, ms.size.toLong, n, weight)
        }
        val entries = rows.map { r =>
          val size = IR.lng(r, "size")
          val edges = IR.lng(r, "internalEdgeCount")
          val weight = IR.lng(r, "internalWeight")
          IR.str(r, "communityId") -> (IR.str(r, "minimumMember"), size, edges, weight)
        }
        val got = mm.keyed("community", key, entries)
        val category = "community (minimumMember, size, internalEdgeCount, internalWeight)"
        mm.maps(category, key, want, got)
      }
      verdict(s"I7 communities ($algorithm)", mm)
    }
  }

  test("I8 bridge_measure equals the bridge oracle on exported AND on oracle communities") {
    check {
      val mm = Mismatches()
      windows.foreach { w =>
        val key = w.key
        val o = oracles(key)
        val g = o.graph
        val commOf = communityOf(mm, key)
        val rows = bridgeT.rowsIn(key)
        val entries = rows.map(r => IR.str(r, "researcherId") -> bridgeRow(r))
        val got = mm.keyed("bridge_measure", key, entries)
        val uncovered = g.nodes.filterNot(commOf.contains)
        val skipped = "no exported community (exported-community bridge check skipped)"
        uncovered.foreach(v => mm.add(skipped, s"$key $v"))
        if uncovered.isEmpty then
          val fromExported = Oracle.bridges(g, commOf)
          val category = "bridge_measure vs bridges(exported communities)"
          compareBridges(mm, category, key, fromExported, got)
        val fromOracle = Oracle.bridges(g, o.communities.labels)
        compareBridges(mm, s"bridge_measure vs bridges($algorithm reference)", key, fromOracle, got)
        val communityStatuses = communityT.rowsIn(key).map(r => IR.str(r, "status")).distinct
        rows.foreach { r =>
          val v = IR.str(r, "researcherId")
          val where = s"$key $v"
          val community = IR.optStr(r, "communityId")
          val category = "bridge_measure communityId = community_membership"
          mm.same(category, where, commOf.get(v), community)
          val status = Vector(IR.str(r, CommunityStatusCol))
          val statusCategory = "bridge_measure communityStatus = community status"
          mm.same(statusCategory, where, communityStatuses, status)
          // JOBS.md section 7: degree 0 -> no coefficient and UNDEFINED_ZERO_DEGREE, else defined
          val zero = IR.lng(r, DegreeCol) == 0L
          val absent = IR.optDbl(r, ParticipationCol).isEmpty
          val zeroStatus = IR.str(r, ParticipationStatusCol) == ZeroDegreeStatus
          mm.same(
            s"$ParticipationStatusCol $ZeroDegreeStatus iff degree 0",
            where,
            zero,
            zeroStatus
          )
          mm.same(s"$ParticipationCol absent iff degree 0", where, zero, absent)
        }
      }
      verdict("I8 bridges", mm)
    }
  }

  test("I9 path_evidence of the configured pairs equals bounded BFS (documented tie rule)") {
    check {
      val mm = Mismatches()
      val depth = intParam("spark.pathMaxDepth")
      val configured = intParam("spark.pathPairs")
      mm.same("configured pairs = spark.pathPairs", "pathPairs", configured, pathPairs.size)
      windows.foreach { w =>
        val key = w.key
        val o = oracles(key)
        val nodes = o.graph.nodes.toSet
        val want = pathPairs.filter((s, t) => nodes(s) && nodes(t)).toSet
        val rows = pathEvidenceT.rowsIn(key)
        val entries = rows.map { r =>
          (IR.str(r, "sourceResearcherId"), IR.str(r, "targetResearcherId")) -> r
        }
        val got = mm.keyed("path_evidence", key, entries)
        mm.sets("path_evidence pairs (both in the window graph)", key, want, got.keySet)
        val statuses = compSummaryT.rowsIn(key).map(r => IR.str(r, "status")).distinct
        got.toVector.sortBy(_._1.toString).foreach { (pair, r) =>
          val (s, t) = pair
          val where = s"$key $s -> $t"
          val componentStatus = IR.str(r, "componentStatus")
          val category = "componentStatus = component_summary status"
          mm.same(category, where, statuses, Vector(componentStatus))
          mm.same("maxDepth", where, depth.toLong, IR.lng(r, "maxDepth"))
          if nodes(s) && nodes(t) then
            val converged = componentStatus == "CONVERGED"
            val p = Oracle.pathEvidence(o.graph, o.component, converged, s, t, depth)
            val wantRow = (p.status, p.distance.map(_.toLong), p.path)
            val distance = IR.optLng(r, "distance")
            val gotRow = (IR.str(r, "status"), distance, IR.strs(r, "researcherPath"))
            mm.same("path_evidence (status, distance, researcherPath)", where, wantRow, gotRow)
        }
      }
      verdict("I9 path evidence", mm)
    }
  }

  test("I10 path_statistics: scope sizes, component counts, method selection, exact statistics") {
    check {
      val mm = Mismatches()
      val exactMax = intParam("spark.exactPathMaxScopeSize")
      val q = param("spark.effectiveDiameterPercentile").toDouble
      val sampleSize = intParam("spark.pathSampleSize")
      val sampleSeed = param("spark.pathSampleSeed").toLong
      windows.foreach { w =>
        val key = w.key
        val o = oracles(key)
        val g = o.graph
        val ids = compSummaryT.rowsIn(key).map { r =>
          IR.str(r, "componentId") -> IR.str(r, "minimumMember")
        }
        val minOf = ids.toMap
        // JOBS.md section 5: scopes = the window graph plus every component of size >= 2 of a
        // converged window; EXACT_ALL_SOURCES only for a converged scope of at most the bound,
        // every other scope SAMPLED_SOURCES; scopeComponentCount absent when unconverged.
        val statuses = compSummaryT.rowsIn(key).map(r => IR.str(r, "status")).distinct
        val converged = statuses == Vector("CONVERGED")
        val bigComponents = o.component.groupBy(_._2).filter(_._2.size >= 2).keySet
        val componentScopes: Set[Option[String]] =
          if converged then bigComponents.map(Option(_)) else Set.empty
        val wantScopes = componentScopes + None
        val rows = pathStatsT.rowsIn(key)
        val gotScopes = rows.map { r =>
          IR.optStr(r, "componentId").map(id => minOf.getOrElse(id, id))
        }
        val scopeCategory = "path_statistics scopes (None = window; else minimum member)"
        mm.sets(scopeCategory, key, wantScopes, gotScopes.toSet)
        mm.same("path_statistics duplicate scopes", key, gotScopes.size, gotScopes.toSet.size)
        rows.foreach { r =>
          val scope = IR.optStr(r, "componentId")
          val where = s"$key ${scope.getOrElse("window scope")}"
          val members =
            if scope.isEmpty then g.nodes
            else
              val min = minOf.get(scope.get)
              if min.isEmpty then mm.add("path_statistics names no component", where)
              g.nodes.filter(v => min.contains(o.component(v)))
          mm.same("scopeSize", where, members.size.toLong, IR.lng(r, "scopeSize"))
          val components = members.map(o.component).distinct.size.toLong
          val componentCount = IR.optLng(r, "scopeComponentCount")
          val wantCount = Option.when(converged)(components)
          mm.same("scopeComponentCount", where, wantCount, componentCount)
          val percentile = IR.dbl(r, "effectiveDiameterPercentile")
          mm.same("effectiveDiameterPercentile", where, q, percentile)
          val method = IR.str(r, "method")
          val exact = method == "EXACT_ALL_SOURCES"
          val selection = s"$where ($method, scopeSize ${members.size}, bound $exactMax)"
          val small = converged && members.size <= exactMax
          val wantMethod = if small then "EXACT_ALL_SOURCES" else "SAMPLED_SOURCES"
          mm.same("method (JOBS.md section 5)", selection, wantMethod, method)
          val diameter = IR.optLng(r, "exactDiameter")
          if scope.isEmpty then mm.same("window scope: no exact diameter", where, None, diameter)
          if exact then
            val s = Oracle.pathStats(g, members, q)
            mm.same("reachablePairs", where, s.reachablePairs, IR.lng(r, "reachablePairs"))
            val average = IR.optDbl(r, "averageDistance")
            if !Views.closeOpt(average, s.average) then
              mm.add("averageDistance", s"$where: expected ${s.average}, got $average")
            val wantDiameter =
              if scope.nonEmpty && s.reachablePairs > 0 then s.maxObserved.map(_.toLong) else None
            mm.same("exactDiameter", where, wantDiameter, diameter)
            val effective = IR.optDbl(r, "effectiveDiameter")
            if !Views.closeOpt(effective, s.effective) then
              mm.add("effectiveDiameter", s"$where: expected ${s.effective}, got $effective")
            val maxObserved = IR.optLng(r, "maxObservedDistance")
            val wantMax = s.maxObserved.map(_.toLong)
            mm.same("maxObservedDistance", where, wantMax, maxObserved)
          else
            // SAMPLED_SOURCES: the sampled values (reachablePairs, averageDistance,
            // effectiveDiameter, maxObservedDistance) are NOT independently reproduced; only the
            // method, scope and sample fields are checked (JOBS.md 5: min(S, scope) sources).
            mm.same("a sampled scope has no exact diameter", where, None, diameter)
            val wantSize = Some(math.min(sampleSize, members.size).toLong)
            mm.same("sampleSize = min(S, scopeSize)", where, wantSize, IR.optLng(r, "sampleSize"))
            mm.same("sampleSeed", where, Some(sampleSeed), IR.optLng(r, "sampleSeed"))
          val componentStatus = Vector(IR.str(r, "componentStatus"))
          mm.same("componentStatus = component_summary status", where, statuses, componentStatus)
        }
      }
      verdict("I10 path statistics", mm)
    }
  }
