package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.col

import scholarchain.core.id.Hashing
import scholarchain.spark.jobs.*
import scholarchain.spark.output.{Tables, Validation}

/** repair-01 job 10: COMMUNITY_PROFILE (`community-profile-v1`) and PATH_EXPLANATION
  * (`path-explanation-v1`) summaries built only from computed rows, exact texts on F3; truncation
  * and incomplete-graph caveats on the pure templates; counters; and the researcher-profile and
  * work-summary rows of a pipeline run equal, row for row, the unchanged generator `Summaries.run`
  * (F1 subset test).
  */
class SummariesRepairSuite extends SparkSuite:
  import F3.R

  private val W1 = Params.Y2020.windowKey.value
  private val W2 = Params.Y2021.windowKey.value
  private val Scope = "SYNTHETIC_FIXTURE"

  private lazy val ctx = F3.ctx(pairs = Vector((R(1), R(6)), (R(1), R(7))))
  private lazy val out = Pipeline.run(ctx, F3.fixture.frames)
  private lazy val summaries: Vector[Row] =
    out.tables(Tables.SemanticSummaryT.name).collect().toVector

  private def ofType(t: String): Vector[Row] =
    summaries.filter(_.getAs[String]("documentType") == t)

  private def factIds(r: Row): Vector[String] = r.getSeq[String](r.fieldIndex("factIds")).toVector

  test("F3 community profiles: CONVERGED communities of size >= 2 only; exact text") {
    val profiles = ofType("COMMUNITY_PROFILE")
    assertEquals(profiles.size, 4) // 2020 {r1,r2,r3}, {r4,r5,r6}; 2021 {r1,r2,r3}, the K4
    val community = out.tables(Tables.CommunityT.name).collect().toVector
    val k4 =
      community.find(c => c.getAs[String]("windowKey") == W2 && c.getAs[Long]("size") == 4L).get
    val cid = k4.getAs[String]("communityId")
    val iterations = k4.getAs[Int]("iterations")
    val p = profiles.find(_.getAs[String]("subjectId") == cid).get
    val expected =
      s"Community profile (community-profile-v1; data scope $Scope). Community [$cid], window " +
        s"'2021' ($W2): 4 researchers, 6 internal coauthor edges, internal weight 6 (joint " +
        s"publications). Members with the highest internal degree: ${R(4)} (3), ${R(5)} (3), " +
        s"${R(6)} (3), ${R(8)} (3). Assigned by label-propagation-v1, status CONVERGED after " +
        s"$iterations iterations: a stable fixed point of label-propagation-v1, not an optimal " +
        "partition. Graph completeness: COMPLETE."
    assertEquals(p.getAs[String]("text"), expected)
    assertEquals(p.getAs[String]("textHash"), Hashing.textHash(expected))
    assertEquals(p.getAs[String]("templateVersion"), "community-profile-v1")
    assertEquals(p.getAs[String]("sourceVersion"), "label-propagation-v1")
    assertEquals(p.getAs[String]("windowKey"), W2)
    assertEquals(factIds(p), Vector(cid, W2, R(4), R(5), R(6), R(8)).sorted)
    assertEquals(
      p.getAs[Row]("provenance").getAs[String]("supportRef"),
      s"community-members:$cid"
    )
    // every profiled community exists, CONVERGED, size >= 2 (r7 alone in 2020 is not profiled)
    val profiled = profiles.map(_.getAs[String]("subjectId")).toSet
    val eligible = community
      .filter(c => c.getAs[String]("status") == "CONVERGED" && c.getAs[Long]("size") >= 2L)
      .map(_.getAs[String]("communityId"))
      .toSet
    assertEquals(profiled, eligible)
    val triangle2020 = community
      .find(c => c.getAs[String]("windowKey") == W1 && c.getAs[String]("minimumMember") == R(4))
      .get
    val t =
      profiles.find(_.getAs[String]("subjectId") == triangle2020.getAs[String]("communityId")).get
    assert(
      t.getAs[String]("text")
        .contains(s"highest internal degree: ${R(4)} (2), ${R(5)} (2), ${R(6)} (2)."),
      t.getAs[String]("text")
    )
  }

  test("F3 path explanations: FOUND and DIFFERENT_COMPONENT, exact text, one per evidence row") {
    val paths = ofType("PATH_EXPLANATION")
    val evidence = out.tables(Tables.PathEvidenceT.name).collect().toVector
    assertEquals(paths.size, evidence.size)
    assertEquals(paths.size, 3) // (r1, r6) in both windows; (r1, r7) only in 2020
    def pathId(w: String, t: String) = evidence
      .find(e => e.getAs[String]("windowKey") == w && e.getAs[String]("targetResearcherId") == t)
      .get
      .getAs[String]("pathId")
    val found = pathId(W1, R(6))
    val head = s"Path explanation (path-explanation-v1; data scope $Scope). "
    val search = "Search: bounded-bfs-min-parent-v1 with maxDepth 3"
    val f = paths.find(_.getAs[String]("subjectId") == found).get
    assertEquals(
      f.getAs[String]("text"),
      head + s"Shortest coauthor path from [${R(1)}] to [${R(6)}] in window '2020' ($W1): 3 " +
        s"hops: ${R(1)} -> ${R(3)} -> ${R(4)} -> ${R(6)}. Each hop is a COAUTHORED_WITH edge of " +
        s"the window (edge IDs in path_evidence [$found]). $search; the code-point-smallest " +
        "predecessor is kept, so this is one deterministic shortest path, not necessarily the " +
        "only one. Graph completeness: COMPLETE."
    )
    assertEquals(factIds(f), Vector(found, W1, R(1), R(6), R(3), R(4)).distinct.sorted)
    val different = pathId(W2, R(6))
    assertEquals(
      paths.find(_.getAs[String]("subjectId") == different).get.getAs[String]("text"),
      head + s"[${R(1)}] and [${R(6)}] are in different connected components of window '2021' " +
        s"($W2) (components CONVERGED; status DIFFERENT_COMPONENT): no coauthor path connects " +
        s"them in the window's published graph. $search. Graph completeness: COMPLETE."
    )
    paths.foreach { p =>
      assertEquals(p.getAs[String]("templateVersion"), "path-explanation-v1")
      assertEquals(p.getAs[String]("sourceVersion"), Versions.PathAlgorithm)
      val id = p.getAs[String]("subjectId")
      assertEquals(p.getAs[Row]("provenance").getAs[String]("supportRef"), s"path-evidence:$id")
    }
  }

  test("NOT_WITHIN_BOUND (maxDepth 2) explanation, exact text") {
    val c = F3.ctx(pairs = Vector((R(1), R(6))), pathMaxDepth = 2)
    val collab = Collaboration.run(c, Canonical.run(c, F3.fixture.frames), 0L)
    val adj = Graph.adjacency(collab.edges)
    val comps = Components.run(c, collab.nodes, collab.edges, adj, collab.completeness)
    val (evidence, _) = Paths.evidence(c, collab.nodes, adj, comps, collab.completeness)
    val rows = Summaries.pathExplanations(c, evidence).collect().toVector
    val id = evidence.where(col("windowKey") === W1).collect().head.getAs[String]("pathId")
    val text = rows.find(_.getAs[String]("subjectId") == id).get.getAs[String]("text")
    assertEquals(
      text,
      s"Path explanation (path-explanation-v1; data scope $Scope). No coauthor path of at most " +
        s"2 hops connects [${R(1)}] and [${R(6)}] in window '2020' ($W1) (status " +
        "NOT_WITHIN_BOUND); a longer path may exist. Search: bounded-bfs-min-parent-v1 with " +
        "maxDepth 2 (components CONVERGED). Graph completeness: COMPLETE."
    )
    val check = Validation.check(Summaries.pathExplanations(c, evidence), Tables.SemanticSummaryT)
    assertEquals(check.rejected, 0L, check.rejectSamples)
  }

  test("templates: a path longer than MaxExplainedHops is truncated; incomplete-graph caveats") {
    val ids = (1 to 11).map(Ids.r).toVector // 10 hops
    val base = StructureTemplates.PathFacts(
      "path:x",
      W1,
      "2020",
      ids.head,
      ids.last,
      12,
      "FOUND",
      Some(10),
      ids,
      "CONVERGED",
      Versions.PathAlgorithm,
      "INCOMPLETE_EXPANSION_CAP"
    )
    val text = StructureTemplates.path(base, Scope)
    assert(text.contains(ids.take(9).mkString(" -> ") + " -> ... (first 8 of 10 hops shown"), text)
    assert(!text.contains(ids(9)), text)
    assert(text.endsWith("so a shorter path may exist in the complete coauthorship graph."), text)
    assertEquals(StructureTemplates.shownPath(base), ids.take(9))
    val nwb =
      StructureTemplates.path(base.copy(status = "NOT_WITHIN_BOUND", distance = None), Scope)
    assert(nwb.endsWith("so a path within the bound may exist in the complete coauthorship graph."))
    val dc =
      StructureTemplates.path(base.copy(status = "DIFFERENT_COMPONENT", distance = None), Scope)
    assert(
      dc.endsWith("so the two researchers may be connected in the complete coauthorship graph.")
    )
    val complete = StructureTemplates.path(base.copy(completeness = "COMPLETE"), Scope)
    assert(!complete.contains("incomplete"), complete)
    // community: more members than listed
    val cf = StructureTemplates.CommunityFacts(
      "community:c",
      W1,
      "2020",
      "label-propagation-v2",
      7L,
      9L,
      11L,
      3,
      "COMPLETE",
      (1 to 5).toVector.map(i => Ids.r(i) -> (6L - i))
    )
    val ct = StructureTemplates.community(cf, Scope)
    assert(ct.contains(s"${Ids.r(1)} (5), ${Ids.r(2)} (4)"), ct)
    assert(ct.contains("(top 5 of 7)"), ct)
    assert(
      ct.contains("a stable fixed point of label-propagation-v2, not an optimal partition"),
      ct
    )
  }

  test(
    "counters: rows per document type, topicSummaries = 0; every summary passes core validation"
  ) {
    val counters = out.stageCounts
      .filter(_.stage == Steps.Summaries)
      .map(s => s.counter -> s.value)
      .toMap
    assertEquals(
      counters,
      Map(
        "researcherProfileSummaries" -> 14L,
        "workSummaries" -> 6L,
        "communityProfileSummaries" -> 4L,
        "pathExplanationSummaries" -> 3L,
        "topicSummaries" -> 0L
      )
    )
    val check = Validation.check(out.tables(Tables.SemanticSummaryT.name), Tables.SemanticSummaryT)
    assertEquals(check.rejected, 0L, check.rejectSamples)
    assert(
      summaries.forall(r =>
        Option(r.getAs[String]("windowKey")).isDefined ||
          r.getAs[String]("documentType") == "WORK_SUMMARY"
      )
    )
  }

  test("F1 subset: researcher-profile and work-summary rows equal the unchanged generator") {
    val c = Params.ctx(Params.params(cap = 10), pairs = Vector((F1.R(4), F1.R(7))))
    val pipeline = Pipeline.run(c, F1.fixture.frames).tables(Tables.SemanticSummaryT.name)
    val canonical = Canonical.run(c, F1.fixture.frames)
    val collab = Collaboration.run(c, canonical, 1L)
    val legacy = Summaries.run(
      c,
      collab.tables(Tables.MetricsT.name),
      canonical.researchers,
      canonical.tables(Tables.WorkNodeT.name)
    )
    def lines(df: DataFrame) = df.toJSON.collect().toVector.sorted
    val subset = pipeline.where(col("documentType").isin("RESEARCHER_PROFILE", "WORK_SUMMARY"))
    assertEquals(lines(subset), lines(legacy))
    assertEquals(lines(legacy).size, 16 + 7)
    // the new rows are additional document types only
    assertEquals(
      pipeline.select("documentType").distinct().collect().map(_.getString(0)).toSet,
      Set("RESEARCHER_PROFILE", "WORK_SUMMARY", "COMMUNITY_PROFILE", "PATH_EXPLANATION")
    )
  }
