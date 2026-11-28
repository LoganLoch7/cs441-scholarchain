package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.catalyst.expressions.{Alias, AttributeReference}
import org.apache.spark.sql.catalyst.plans.logical.Project
import org.apache.spark.sql.execution.LogicalRDD

import scholarchain.core.enums.{CommunityStatus, GraphCompleteness}
import scholarchain.core.id.{CommunityId, ResearcherId}
import scholarchain.core.model.{LabelPropagation, LabelPropagationAlgorithm}
import scholarchain.core.model.LabelPropagationParameters
import scholarchain.spark.Ids.r
import scholarchain.spark.jobs.{Communities, Graph, Summaries}
import scholarchain.spark.output.Tables

/** Phase 6 repair-02. OBSERVED on EMR Serverless (Spark 4.1.1-amzn-0, job run 00gaksh20fcugo0f):
  * `[INTERNAL_ERROR] Failure when resolving conflicting references in Join ... Conflicting
  * attributes: "communityId"` at the left-semi join of `Summaries.communityProfiles`. The community
  * table and the checkpointed membership of `Communities.run` share the `communityId` attribute:
  * `groups` creates it with an aliased `IdUdfs.communityId` UDF, the membership passes it through
  * the reliable checkpoint of `Common.cut` (whose LogicalRDD keeps the origin's attributes), and
  * the community table is built from the uncut `groups`. Apache Spark 4.1.1 deduplicates such join
  * inputs locally; Amazon's internal reason for the failure is UNPROVED.
  *
  * The inputs here are built by the REAL code path (`Communities.run`, label-propagation-v2, the
  * EMR algorithm), so the shared lineage is the production one, not simulated with fresh frames;
  * `communityProfiles` gets exactly what the pipeline passes it (the community table, the
  * membership, the same edges frame). Expected values are derived by hand below.
  *
  * Window 2020 (s = 1, cap 3, lookback 2):
  *   - K7 r1..r7 (unit weights). Round 1: every rk (k > 1) has B = r1 with d = 1 = s, so D = r1; r1
  *     keeps its label (d = 1 = s, r1 < r2); nobody is blocked (all movers target r1). Round 2: no
  *     move. One community {r1..r7}: 21 internal edges, every internal degree 6.
  *   - hub r13 with leaves r10, r11, r12, r14, r15, r16, plus r10-r11 and r15-r16 (unit). Round 1:
  *     r11 and r13 move to r10; r14, r15, r16 want r13 but are blocked by r13 (smaller, other
  *     target); r10 and r12 keep. Round 2: r12, r14, r15, r16 want r10 (d = 1 = s, r10 smaller),
  *     r13 keeps (N(r10) = 2); all move. Round 3: no move. One community {r10..r16}: 8 internal
  *     edges; internal degrees r13 6, r10 2, r11 2, r15 2, r16 2, r12 1, r14 1.
  *   - K2 r21-r22, weight 3: r21 moves to r22 (d = 3 > s; r22 is blocked by r21). One community
  *     {r21, r22} (minimum member r21): 1 internal edge, internal weight 3, degrees 1 and 1.
  *   - isolated r20: a CONVERGED singleton (size 1), never profiled.
  *   - the window converges after 3 iterations.
  *
  * Window 2021: the ID-ordered path r31..r35, cap 3: CAP_REACHED after 3 iterations with {r31..r34}
  * and {r35} (as the `CommunitiesV2Suite` CAP_REACHED golden on r1..r5); neither is profiled.
  *
  * Profiles: exactly the three CONVERGED communities of size >= 2 of 2020. Top members: degree
  * descending, ties to the code-point-smallest researcher ID, at most `Summaries.TopMembers` (5):
  * K7 -> r1..r5 (all degree 6; r6, r7 cut by the cap), hub -> r13, r10, r11, r15, r16 (r12 and r14,
  * degree 1, cut by the cap although r12 < r15).
  */
class CommunityProfileLineageSuite extends SparkSuite:
  private val W1 = Params.Y2020.windowKey.value
  private val W2 = Params.Y2021.windowKey.value
  private val Scope = "SYNTHETIC_FIXTURE"
  private val V2 = "label-propagation-v2"
  private val p = LabelPropagationParameters(1.0, 3, 2, Some(LabelPropagationAlgorithm.V2))
  private val ctx =
    Params.ctx(Params.params(windows = Vector(Params.Y2020, Params.Y2021), community = p))
  private val complete = Map(W1 -> GraphCompleteness.COMPLETE, W2 -> GraphCompleteness.COMPLETE)

  private def clique(xs: Seq[String]) =
    for i <- xs.indices; j <- (i + 1) until xs.size yield (xs(i), xs(j), 1L)

  private val k7 = (1 to 7).map(r)
  private val hub = (10 to 16).map(r)
  private val hubEdges =
    Seq(10, 11, 12, 14, 15, 16).map(n => (r(13), r(n), 1L)) ++
      Seq((r(10), r(11), 1L), (r(15), r(16), 1L))
  private val w1Nodes = k7 ++ hub ++ Seq(r(20), r(21), r(22))
  private val w1Edges = clique(k7) ++ hubEdges :+ (r(21), r(22), 3L)
  private val w2Nodes = (31 to 35).map(r)
  private val w2Edges = w2Nodes.zip(w2Nodes.tail).map((a, b) => (a, b, 1L))

  private lazy val nodes: DataFrame =
    GraphFrames.nodes(W1, w1Nodes).unionByName(GraphFrames.nodes(W2, w2Nodes))
  private lazy val edges: DataFrame =
    GraphFrames.edges(W1, w1Edges).unionByName(GraphFrames.edges(W2, w2Edges))
  private lazy val comm: Communities.Result =
    Communities.run(ctx, nodes, edges, Graph.adjacency(edges), complete)
  private lazy val community: DataFrame = comm.tables(Tables.CommunityT.name)

  private def cid(window: String, m: Int) = CommunityId
    .of(Collaboration2.key(window), V2, p.digest, ResearcherId.parse(r(m)).toOption.get)
    .value

  private def exprId(df: DataFrame, name: String) =
    df.queryExecution.analyzed.output.find(_.name == name).get.exprId

  test("fixture: Communities.run gives the hand-derived communities (and equals the core oracle)") {
    assertEquals(
      comm.outcome,
      Map(
        W1 -> Communities.WindowOutcome(CommunityStatus.CONVERGED, 3),
        W2 -> Communities.WindowOutcome(CommunityStatus.CAP_REACHED, 3)
      )
    )
    val rows = community.collect().toVector.map { x =>
      x.getAs[String]("communityId") -> (
        x.getAs[String]("windowKey"),
        x.getAs[Long]("size"),
        x.getAs[String]("status"),
        x.getAs[Long]("internalEdgeCount"),
        x.getAs[Long]("internalWeight")
      )
    }
    assertEquals(rows.size, 6)
    assertEquals(
      rows.toMap,
      Map(
        cid(W1, 1) -> (W1, 7L, "CONVERGED", 21L, 21L),
        cid(W1, 10) -> (W1, 7L, "CONVERGED", 8L, 8L),
        cid(W1, 20) -> (W1, 1L, "CONVERGED", 0L, 0L),
        cid(W1, 21) -> (W1, 2L, "CONVERGED", 1L, 3L),
        cid(W2, 31) -> (W2, 4L, "CAP_REACHED", 3L, 3L),
        cid(W2, 35) -> (W2, 1L, "CAP_REACHED", 0L, 0L)
      )
    )
    // independent cross-check of the labels against core (expected values are the ones above)
    val labels = comm.labels
      .collect()
      .toVector
      .map(x =>
        (x.getAs[String]("windowKey"), x.getAs[String]("researcherId")) -> x.getAs[String]("label")
      )
      .toMap
    def oracle(ns: Seq[String], es: Seq[(String, String, Long)]) =
      LabelPropagation.run(ns, es.map((a, b, w) => (a, b, w.toDouble)), p).labels
    val expected = oracle(w1Nodes, w1Edges).map((n, l) => (W1, n) -> l) ++
      oracle(w2Nodes, w2Edges).map((n, l) => (W2, n) -> l)
    assertEquals(labels, expected)
  }

  test("mechanism: the community table and the checkpointed membership share communityId") {
    // the membership is a reliable checkpoint (LogicalRDD) of a frame derived from `groups`, and
    // its communityId IS the community table's communityId (same ExprId): the shared lineage the
    // EMR analyzer rejected in both inputs of the communityProfiles left-semi join
    assert(
      comm.membership.queryExecution.analyzed.collectFirst { case x: LogicalRDD => x }.isDefined,
      comm.membership.queryExecution.analyzed.treeString
    )
    assertEquals(exprId(comm.membership, "communityId"), exprId(community, "communityId"))
  }

  test("supplement: the inputs of both communityProfiles joins share no attribute (ExprId)") {
    // independent of any analyzer's deduplication; this alone does not establish output
    // correctness (the exact-rows test below does)
    def shared(left: DataFrame, right: DataFrame): Seq[String] =
      val ids = right.queryExecution.analyzed.output.map(_.exprId).toSet
      left.queryExecution.analyzed.output.filter(a => ids.contains(a.exprId)).map(_.name)
    // communityProfiles builds both joins from profileJoinInputs only (it calls it and joins the
    // returned frames), so these are the inputs of its joins
    val ((degrees, eligible), (profiled, top)) =
      Summaries.profileJoinInputs(community, comm.membership, edges)
    assertEquals(
      Map("left-semi" -> shared(degrees, eligible), "top-members" -> shared(profiled, top)),
      Map("left-semi" -> Seq.empty[String], "top-members" -> Seq.empty[String])
    )
  }

  test("communityProfiles itself applies the communityId re-alias (analysed plan)") {
    // its analysed plan holds a same-name re-alias of communityId (an Alias of a communityId
    // attribute to a new communityId); no other step of the job re-aliases communityId to itself
    val plan = Summaries
      .communityProfiles(ctx, community, comm.membership, edges)
      .queryExecution
      .analyzed
    val reAliased = plan.collect { case p: Project => p.projectList }.flatten.exists {
      case a @ Alias(x: AttributeReference, "communityId") =>
        x.name == "communityId" && a.exprId != x.exprId
      case _ => false
    }
    assert(reAliased, plan.treeString)
  }

  test("communityProfiles over the shared lineage: exact rows, top members, exclusions") {
    val profiles = Summaries.communityProfiles(ctx, community, comm.membership, edges)
    val rows = profiles.collect().toVector.sortBy(_.getAs[String]("subjectId"))
    assertEquals(rows.size, 3)
    assertEquals(rows.map(_.getAs[String]("subjectId")).distinct.size, 3)
    // exclusions: the 2020 singleton and both CAP_REACHED communities of 2021 are not profiled
    val subjects = rows.map(_.getAs[String]("subjectId")).toSet
    assertEquals(subjects, Set(cid(W1, 1), cid(W1, 10), cid(W1, 21)))
    assert(!subjects.contains(cid(W1, 20)) && !subjects.contains(cid(W2, 31)))
    assert(!subjects.contains(cid(W2, 35)))

    def text(c: String, size: Int, edgesN: Int, weight: Int, top: String, shown: String) =
      s"Community profile (community-profile-v1; data scope $Scope). Community [$c], window " +
        s"'2020' ($W1): $size researchers, $edgesN internal coauthor edges, internal weight " +
        s"$weight (joint publications). Members with the highest internal degree: $top$shown. " +
        s"Assigned by $V2, status CONVERGED after 3 iterations: a stable fixed point of $V2, not " +
        "an optimal partition. Graph completeness: COMPLETE."
    def members(ms: (Int, Int)*) = ms.map((m, d) => s"${r(m)} ($d)").mkString(", ")
    val capped = " (top 5 of 7)"
    val expected = Map(
      cid(W1, 1) -> (
        text(cid(W1, 1), 7, 21, 21, members((1, 6), (2, 6), (3, 6), (4, 6), (5, 6)), capped),
        Seq(1, 2, 3, 4, 5)
      ),
      cid(W1, 10) -> (
        text(cid(W1, 10), 7, 8, 8, members((13, 6), (10, 2), (11, 2), (15, 2), (16, 2)), capped),
        Seq(13, 10, 11, 15, 16)
      ),
      cid(W1, 21) -> (text(cid(W1, 21), 2, 1, 3, members((21, 1), (22, 1)), ""), Seq(21, 22))
    )
    rows.foreach { x =>
      val c = x.getAs[String]("subjectId")
      val (t, top) = expected(c)
      assertEquals(x.getAs[String]("documentType"), "COMMUNITY_PROFILE", c)
      assertEquals(x.getAs[String]("windowKey"), W1, c)
      assertEquals(x.getAs[String]("text"), t, c)
      assertEquals(x.getAs[String]("sourceVersion"), V2, c)
      assertEquals(x.getAs[String]("templateVersion"), "community-profile-v1", c)
      assertEquals(x.getAs[String]("dataScope"), Scope, c)
      assertEquals(
        x.getSeq[String](x.fieldIndex("factIds")).toVector,
        (Vector(c, W1) ++ top.map(r)).sorted,
        c
      )
      val prov = x.getAs[Row]("provenance")
      assertEquals(prov.getAs[String]("supportRef"), s"community-members:$c", c)
      assertEquals(prov.getAs[String]("step"), Steps.Summaries, c)
      assertEquals(prov.getAs[String]("runId"), Ids.RunId, c)
      assertEquals(prov.getSeq[String](prov.fieldIndex("inputRunIds")).toVector, Ids.Inputs, c)
    }
  }
