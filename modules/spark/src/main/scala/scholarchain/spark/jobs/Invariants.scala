package scholarchain.spark.jobs

import org.apache.spark.sql.{Column, DataFrame}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.{ArrayType, LongType, StringType}

import scholarchain.core.enums.IntegrityCause
import scholarchain.core.model.GraphEdgeV2
import scholarchain.spark.{AnalysisContext, IdUdfs}
import scholarchain.spark.digest.DistributedDigest
import scholarchain.spark.output.Tables

/** Output invariants, stated and enforced independently of how the tables were produced (they pass
  * by construction; a failure fails the gate):
  *
  *   1. "No dangling edges": every reference column of the published graph tables is anti-joined
  *      with the table it points to. Each referencing column with dangling references yields one
  *      `invariants.dangling-reference` (DANGLING_ENDPOINT) row: scope `<table>.<column>` of the
  *      REFERENCING column, subject = the code-point-smallest dangling value (a sample), count =
  *      the dangling rows. Distinct columns therefore never share a key, even with the same sample.
  *      Evidence side tables reference their edge table (`<evidence table>.edgeId`). Since
  *      repair-01 (minor 7) the analytics foreign keys are checked too (component and community
  *      membership, cross-community edge communities, bridge measure, k-core, path statistics, path
  *      evidence endpoints, researcher_structure_change.researcherId), and every element of the
  *      ARRAY references path_evidence.researcherPath and path_evidence.edgePath
  *      ([[ArrayReferences]], exploded).
  *   2. graph-edge-v2 evidence (SPEC-P6-SCALE-V2 5.4), per (edge table, evidence table), each as at
  *      most one row (scope = the table named, subject = the smallest offending edgeId, count = the
  *      offending edges or evidence rows):
  *      - `invariants.edge-evidence-count` (edge table): edges whose `evidenceCount` differs from
  *        their distinct evidence rows (an edge without evidence included);
  *      - `invariants.edge-evidence-scope` (evidence table): evidence rows whose edgeType or
  *        windowKey differ from their edge, plus every repeated (edgeId, evidenceId) row;
  *      - `invariants.edge-evidence-representatives` (edge table): edges whose representatives are
  *        not exactly the min(K, n) code-point-smallest evidence IDs (K = the edge's
  *        `representativeLimit`), recomputed with the bounded [[SmallestK]] (the 32 smallest per
  *        edge, sliced to K); an edge whose K is null or outside 1..32 is always reported (it
  *        cannot be verified with 32 values; the core codec rejects it too);
  *      - `invariants.edge-evidence-digest` (edge table): edges whose `evidenceSetDigest` differs
  *        from the digest recomputed distributedly from the evidence rows.
  *
  * Shuffles: one anti-join and one aggregation per reference; per evidence pair a few joins, the
  * SmallestK spread and merge, and the digest buckets. Driver: nothing (violations stay a
  * DataFrame).
  */
object Invariants:
  /** (table, column, target table, target column) */
  val References: Vector[(String, String, String, String)] = Vector(
    (Tables.AuthoredEdgeT.name, "workId", Tables.WorkNodeT.name, "workId"),
    (
      Tables.AuthoredEdgeT.name,
      "fromId",
      "researcher_node|author_mention_node",
      "researcherId|mentionId"
    ),
    (Tables.MentionResolutionT.name, "researcherId", Tables.ResearcherNodeT.name, "researcherId"),
    (Tables.MentionDecisionLinkT.name, "mentionId", Tables.MentionResolutionT.name, "mentionId"),
    (Tables.WorkNodeT.name, "venueId", Tables.VenueT.name, "venueId"),
    (Tables.CoauthoredWithT.name, "researcherA", Tables.ResearcherNodeT.name, "researcherId"),
    (Tables.CoauthoredWithT.name, "researcherB", Tables.ResearcherNodeT.name, "researcherId"),
    (Tables.EdgeSupportT.name, "edgeId", Tables.CoauthoredWithT.name, "edgeId"),
    (Tables.EdgeSupportT.name, "workId", Tables.WorkNodeT.name, "workId"),
    (Tables.MetricsT.name, "researcherId", Tables.ResearcherNodeT.name, "researcherId"),
    (Tables.ComponentMembershipT.name, "researcherId", Tables.ResearcherNodeT.name, "researcherId"),
    (Tables.CommunityMembershipT.name, "researcherId", Tables.ResearcherNodeT.name, "researcherId"),
    (Tables.CrossCommunityEdgeT.name, "edgeId", Tables.CoauthoredWithT.name, "edgeId"),
    (Tables.AffiliatedWithT.name, "fromId", Tables.ResearcherNodeT.name, "researcherId"),
    (Tables.AffiliatedWithT.name, "toId", Tables.InstitutionT.name, "institutionId"),
    (Tables.AffiliatedWithEvidenceT.name, "edgeId", Tables.AffiliatedWithT.name, "edgeId"),
    (Tables.HasTopicT.name, "fromId", Tables.WorkNodeT.name, "workId"),
    (Tables.HasTopicT.name, "toId", Tables.TopicT.name, "topicId"),
    (Tables.HasTopicEvidenceT.name, "edgeId", Tables.HasTopicT.name, "edgeId"),
    // repair-01 minor 7: the analytics tables' foreign keys
    (Tables.ComponentMembershipT.name, "componentId", Tables.ComponentSummaryT.name, "componentId"),
    (Tables.CommunityMembershipT.name, "communityId", Tables.CommunityT.name, "communityId"),
    (Tables.CrossCommunityEdgeT.name, "communityA", Tables.CommunityT.name, "communityId"),
    (Tables.CrossCommunityEdgeT.name, "communityB", Tables.CommunityT.name, "communityId"),
    (Tables.BridgeMeasureT.name, "researcherId", Tables.ResearcherNodeT.name, "researcherId"),
    (Tables.BridgeMeasureT.name, "communityId", Tables.CommunityT.name, "communityId"),
    (Tables.KCoreT.name, "researcherId", Tables.ResearcherNodeT.name, "researcherId"),
    (Tables.PathStatisticsT.name, "componentId", Tables.ComponentSummaryT.name, "componentId"),
    (Tables.PathEvidenceT.name, "sourceResearcherId", Tables.ResearcherNodeT.name, "researcherId"),
    (Tables.PathEvidenceT.name, "targetResearcherId", Tables.ResearcherNodeT.name, "researcherId")
  )

  /** repair-01 minor 7: ARRAY columns whose every element references a row (exploded; one violation
    * per column, scope `<table>.<column>`, subject = the smallest dangling element).
    */
  val ArrayReferences: Vector[(String, String, String, String)] = Vector(
    (Tables.PathEvidenceT.name, "researcherPath", Tables.ResearcherNodeT.name, "researcherId"),
    (Tables.PathEvidenceT.name, "edgePath", Tables.CoauthoredWithT.name, "edgeId")
  )

  /** References of the repair-01 tables (checked when the table exists). */
  val StructureReferences: Vector[(String, String, String, String)] = Vector(
    (
      Tables.ResearcherStructureChangeT.name,
      "researcherId",
      Tables.ResearcherNodeT.name,
      "researcherId"
    )
  )

  /** References of the tables produced only with `--er-link-run`; checked when the table exists. */
  val UpstreamReferences: Vector[(String, String, String, String)] = Vector(
    (Tables.AuthorshipAffiliationT.name, "workId", Tables.WorkNodeT.name, "workId"),
    (
      Tables.AuthorshipAffiliationT.name,
      "researcherId",
      Tables.ResearcherNodeT.name,
      "researcherId"
    )
  )

  def check(ctx: AnalysisContext, tables: Map[String, DataFrame]): DataFrame =
    val references =
      (References ++ (UpstreamReferences ++ StructureReferences).filter(r => tables.contains(r._1)))
        .map(r => (r, false)) ++ ArrayReferences.map(r => (r, true))
    val frames = references.map { case ((table, column, target, targetColumn), isArray) =>
      val keys = target
        .split('|')
        .zip(targetColumn.split('|'))
        .map((t, c) => tables(t).select(col(c).as("k")))
        .reduce(_.unionByName(_))
      val values =
        if isArray then tables(table).select(explode(col(column)).as("k"))
        else tables(table).select(col(column).as("k"))
      val dangling = values
        .where(col("k").isNotNull)
        .join(keys, Seq("k"), "left_anti")
        .agg(min(col("k")).as("subject"), count(lit(1)).as("n"))
        .where(col("n") > 0)
      Common.violations(
        ctx,
        dangling,
        IntegrityCause.INVARIANTS_DANGLING_REFERENCE,
        Common.nullString,
        lit(s"$table.$column"),
        col("subject"),
        col("n").cast(LongType),
        s"$table.$column references a row absent from $target.$targetColumn"
      )
    }
    val evidence = Tables.EdgeEvidence.flatMap { (edgeSpec, evidenceSpec) =>
      edgeEvidence(
        ctx,
        tables(edgeSpec.name),
        edgeSpec.name,
        tables(evidenceSpec.name),
        evidenceSpec.name
      )
    }
    Common.unionAll(frames ++ evidence, Common.emptyViolations(tables.head._2.sparkSession))

  /** One row (scope, smallest offending edgeId, count) when `offending` (column `edgeId`, and `n`
    * per offending row) is non-empty.
    */
  private def report(
      ctx: AnalysisContext,
      offending: DataFrame,
      cause: IntegrityCause,
      scope: String,
      detail: String
  ): DataFrame =
    Common.violations(
      ctx,
      offending
        .agg(min(col("edgeId")).as("subject"), coalesce(sum(col("n")), lit(0L)).as("n"))
        .where(col("n") > 0),
      cause,
      Common.nullString,
      lit(scope),
      col("subject"),
      col("n").cast(LongType),
      detail
    )

  /** The (left, right) inputs of the five joins of [[edgeEvidence]] (evidence count, scope,
    * representatives recomputation, representatives, digest) and the evidence frame its
    * evidence-side checks read (`edgeId`, `edgeType`, `windowKey`, `evidenceId`).
    */
  private[spark] final case class EvidenceJoins(
      evidence: DataFrame,
      count: (DataFrame, DataFrame),
      scope: (DataFrame, DataFrame),
      recompute: (DataFrame, DataFrame),
      representatives: (DataFrame, DataFrame),
      digest: (DataFrame, DataFrame)
  )

  /** The join inputs of [[edgeEvidence]] for one edge table and its evidence table.
    *
    * The evidence side's `edgeId` is re-aliased first (a fresh attribute, same name, type and
    * values), and every evidence-side frame is derived from it. In a run, both tables come from
    * `Enrichment.edgesV2`, which passes the `edgeId` of its evidence checkpoint (`Common.cut`; the
    * LogicalRDD keeps the origin's attributes) unaliased into the edge table (through a groupBy and
    * a second cut) and into the evidence table, so without the re-alias the count and scope joins
    * would have inputs sharing that ExprId: the shape EMR Serverless (Spark 4.1.1-amzn-0) was
    * OBSERVED to reject in `Summaries.communityProfiles` (job run 00gaksh20fcugo0f) and in HA81
    * (repair-02). Apache Spark 4.1.1 deduplicates such inputs locally; whether EMR rejects these
    * joins is UNPROVED.
    */
  private[spark] def edgeEvidenceJoinInputs(edges: DataFrame, evidence: DataFrame): EvidenceJoins =
    val ev = evidence.select(
      col("edgeId").as("edgeId"),
      col("edgeType"),
      col("windowKey"),
      col("evidenceId")
    )
    val distinctEvidence = ev.select("edgeId", "evidenceId").distinct()
    val evidenceCounts =
      distinctEvidence.groupBy("edgeId").agg(count(lit(1)).as("distinctEvidence"))
    val e = edges.select(
      col("edgeId"),
      col("edgeType").as("eType"),
      col("windowKey").as("eWindow")
    )
    // bounded smallest-K (SmallestK, spread by (edge, evidence)): the MaxK = 32 smallest per edge,
    // then each row's own K. A K outside 1..32 (or null) cannot be verified against 32 values and is
    // rejected by the core codec anyway: such a row is reported, never silently treated as 32.
    val maxK = GraphEdgeV2.MaxRepresentativeLimit
    val smallest = SmallestK.of(distinctEvidence, "edgeId", "evidenceId", maxK, "smallest")
    val limits = edges.select(col("edgeId"), col("representativeLimit").as("k"))
    val recomputed = smallest
      .join(limits, Seq("edgeId"))
      .select(
        col("edgeId"),
        when(col("k").between(1, maxK), slice(col("smallest"), lit(1), col("k"))).as("expected")
      )
    val digests = DistributedDigest
      .perGroup(
        distinctEvidence.select(
          col("edgeId").as("g"),
          IdUdfs.evidenceHash(col("evidenceId")).as("h")
        ),
        GraphEdgeV2.EvidenceSetProfile
      )
      .select(
        col("g").as("edgeId"),
        when(col("error").isNull, concat(lit("sha256:"), col("hex"))).as("recomputedDigest")
      )
    EvidenceJoins(
      ev,
      (edges, evidenceCounts),
      (ev, e),
      (smallest, limits),
      (edges, recomputed),
      (edges, digests)
    )

  /** The four graph-edge-v2 evidence invariants of one edge table and its evidence table. */
  def edgeEvidence(
      ctx: AnalysisContext,
      edges: DataFrame,
      edgeTable: String,
      evidence: DataFrame,
      evidenceTable: String
  ): Vector[DataFrame] =
    val j = edgeEvidenceJoinInputs(edges, evidence)
    val countBad = j.count._1
      .join(j.count._2, Seq("edgeId"), "left")
      .where(coalesce(col("distinctEvidence"), lit(0L)) =!= col("evidenceCount"))
      .select(col("edgeId"), lit(1L).as("n"))
    val scopeMismatch = j.scope._1
      .join(j.scope._2, Seq("edgeId"))
      .where(!(col("edgeType") <=> col("eType")) || !(col("windowKey") <=> col("eWindow")))
      .select(col("edgeId"), lit(1L).as("n"))
    val duplicates = j.evidence
      .groupBy("edgeId", "evidenceId")
      .agg(count(lit(1)).as("c"))
      .where(col("c") > 1)
      .select(col("edgeId"), (col("c") - 1).as("n"))
    val maxK = GraphEdgeV2.MaxRepresentativeLimit
    val emptyArray: Column = array().cast(ArrayType(StringType))
    val k = col("representativeLimit")
    val repsBad = j.representatives._1
      .join(j.representatives._2, Seq("edgeId"), "left")
      .where(
        k.isNull || k < 1 || k > maxK ||
          !(coalesce(col("expected"), emptyArray) <=>
            coalesce(col("representativeEvidenceIds"), emptyArray))
      )
      .select(col("edgeId"), lit(1L).as("n"))
    val digestBad = j.digest._1
      .join(j.digest._2, Seq("edgeId"), "left")
      .where(
        col("recomputedDigest").isNull ||
          !(col("recomputedDigest") <=> col("evidenceSetDigest"))
      )
      .select(col("edgeId"), lit(1L).as("n"))
    Vector(
      report(
        ctx,
        countBad,
        IntegrityCause.INVARIANTS_EDGE_EVIDENCE_COUNT,
        edgeTable,
        s"$edgeTable.evidenceCount differs from the distinct rows of $evidenceTable"
      ),
      report(
        ctx,
        scopeMismatch.unionByName(duplicates),
        IntegrityCause.INVARIANTS_EDGE_EVIDENCE_SCOPE,
        evidenceTable,
        s"$evidenceTable rows differ from their edge (edgeType/windowKey) or repeat " +
          "(edgeId, evidenceId)"
      ),
      report(
        ctx,
        repsBad,
        IntegrityCause.INVARIANTS_EDGE_EVIDENCE_REPRESENTATIVES,
        edgeTable,
        s"$edgeTable.representativeEvidenceIds are not the min(K, n) smallest evidence IDs"
      ),
      report(
        ctx,
        digestBad,
        IntegrityCause.INVARIANTS_EDGE_EVIDENCE_DIGEST,
        edgeTable,
        s"$edgeTable.evidenceSetDigest differs from the digest of $evidenceTable"
      )
    )
