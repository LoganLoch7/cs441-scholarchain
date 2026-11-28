package scholarchain.spark.jobs

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.LongType

import scholarchain.core.enums.{IntegrityCause, PairCandidateClass}
import scholarchain.core.model.PairReconciliation
import scholarchain.spark.{AnalysisContext, IdUdfs, Prov, Steps}

/** Reconciliation of Hadoop coauthor-pair candidates with canonical-authorship pairs (D7), over ALL
  * canonical works (including unknown-year works; scope `windowKey = None`).
  *
  *   - Candidates are grouped by (workId, mentionA, mentionB). The first occurrence of a group is
  *     the canonical line's candidate. A further identical occurrence is DUPLICATE_WORK_LINE only
  *     with evidence: at most as many per group as the work has removed lines (identical or
  *     conflicting duplicates of its work-v1 line). These EXPLAINED duplicates
  *     (`duplicateWorkLine`) never fail and never change the status.
  *   - Repeats beyond that have no explanation: they are classified by their endpoints like a first
  *     occurrence (so the five classes still sum to candidatesTotal), recorded as
  *     `unexplainedRepeatedCandidates` (also the counter `repeatedCandidatesWithoutDuplicateLine`)
  *     and reported as an UNEXPLAINED_PAIR_DIFFERENCE violation per work (count = repeats).
  *   - Each first occurrence is classified by the core `PairReconciliation.classify` precedence
  *     (UNRESOLVED_ENDPOINT > SAME_RESEARCHER > CAPPED_WORK > ELIGIBLE) using the mention
  *     resolution and Spark's cap.
  *   - Comparable population: canonical works that Hadoop expanded (mentions <= the Phase 4
  *     `ingestion.maxPairExpansionTeamSize`, read from its manifest) and Spark did not cap. The
  *     distinct ELIGIBLE triples (workId, min, max) are compared with Spark's canonical triples
  *     there; `distinctPairSetsEqual` records whether they are equal (a separate fact that never
  *     overrides the status).
  *   - Every triple on only one side is UNEXPLAINED_PAIR_DIFFERENCE, split by side
  *     (graph-integrity-violation-v2 causes `reconciliation.only-in-candidates` and
  *     `reconciliation.only-in-canonical`, one row per work and side, count = triples); the
  *     unexplained repeats have their own cause `reconciliation.unexplained-repeat` and dangling
  *     candidates `reconciliation.dangling-candidate`, so one work can carry several rows with
  *     distinct keys. The per-cause totals equal onlyInCandidates, onlyInCanonical,
  *     unexplainedRepeatedCandidates and danglingCandidates (checked by `Integrity`).
  *   - A candidate naming a mention absent from the canonical works is dangling: every such
  *     occurrence (explained duplicates included) is counted in `danglingCandidates` and in a
  *     DANGLING_ENDPOINT violation per work (count = candidates), so the sum of the
  *     DANGLING_ENDPOINT counts equals `danglingCandidates`. The counter `danglingCandidateGroups`
  *     keeps the number of (workId, mentionA, mentionB) groups.
  *   - Status: core `PairReconciliation.statusFor(onlyInCandidates, onlyInCanonical,
  *     unexplainedRepeatedCandidates, danglingCandidates)`: RECONCILED iff all four are 0, else
  *     UNEXPLAINED_DIFFERENCE (no "reconciled with violations" state).
  *
  * Shuffles: groupBy of candidates, two joins with the resolution, a full outer join of triples.
  * Driver: one row of class counts and one row of comparison counts.
  */
object Reconciliation:
  final case class Result(
      record: PairReconciliation,
      violations: DataFrame,
      counters: Vector[(String, Long)]
  )

  def run(
      ctx: AnalysisContext,
      candidates: DataFrame,
      canonical: Canonical.Result,
      pairs: DataFrame
  ): Result =
    val sparkCap = ctx.params.maxPairExpansionTeamSize
    val hadoopCap = ctx.hadoopMaxPairExpansionTeamSize
    val groups = candidates.groupBy("workId", "mentionA", "mentionB").agg(count(lit(1)).as("n"))
    val res = canonical.resolution.select("mentionId", "status", "researcherId")
    val classified = groups
      .join(
        res.select(
          col("mentionId").as("mA"),
          col("status").as("statusA"),
          col("researcherId").as("a")
        ),
        col("mentionA") === col("mA"),
        "left"
      )
      .join(
        res.select(
          col("mentionId").as("mB"),
          col("status").as("statusB"),
          col("researcherId").as("b")
        ),
        col("mentionB") === col("mB"),
        "left"
      )
      .join(canonical.teams.select("workId", "resolvedTeam"), Seq("workId"), "left")
      .join(canonical.workLineExtras, Seq("workId"), "left")
      .withColumn("cappedBySpark", coalesce(col("resolvedTeam") > sparkCap, lit(false)))
      .withColumn(
        "class",
        IdUdfs.classifyCandidate(lit(false), col("a"), col("b"), col("cappedBySpark"))
      )
      // extra identical occurrences: explained by a removed duplicate line of the work (at most
      // one per extra line); the rest are repeats without evidence (unexplained)
      .withColumn("dup", least(col("n") - 1, coalesce(col("extraLines"), lit(0L))))
      .withColumn("repeats", col("n") - 1 - col("dup"))
      .transform(Common.cut)

    def weight(c: PairCandidateClass) =
      coalesce(sum(when(col("class") === c.toString, col("repeats") + 1)), lit(0L))
    val cc = classified
      .agg(
        coalesce(sum(col("n")), lit(0L)),
        coalesce(sum(col("dup")), lit(0L)),
        weight(PairCandidateClass.UNRESOLVED_ENDPOINT),
        weight(PairCandidateClass.SAME_RESEARCHER),
        weight(PairCandidateClass.CAPPED_WORK),
        weight(PairCandidateClass.ELIGIBLE),
        count(when(col("statusA").isNull || col("statusB").isNull, 1)),
        coalesce(sum(col("repeats")), lit(0L)),
        // dangling CANDIDATES (every occurrence of a dangling group, duplicates included); equals
        // the sum of the DANGLING_ENDPOINT violation counts below
        coalesce(sum(when(col("statusA").isNull || col("statusB").isNull, col("n"))), lit(0L))
      )
      .first()

    val eligible = classified
      .where(col("class") === PairCandidateClass.ELIGIBLE.toString)
      .select(
        col("workId"),
        least(col("a"), col("b")).as("researcherA"),
        greatest(col("a"), col("b")).as("researcherB")
      )
      .distinct()
      .withColumn("inCandidates", lit(true))
    val comparableWorks = canonical.teams
      .where(col("mentionCount") <= hadoopCap && col("resolvedTeam") <= sparkCap)
      .select("workId")
    val canonicalTriples = pairs
      .join(comparableWorks, Seq("workId"), "left_semi")
      .select("workId", "researcherA", "researcherB")
      .withColumn("inCanonical", lit(true))
    val compared = eligible
      .join(canonicalTriples, Seq("workId", "researcherA", "researcherB"), "full_outer")
      .transform(Common.cut)
    val cmp = compared
      .agg(
        count(when(col("inCandidates").isNotNull, 1)),
        count(when(col("inCanonical").isNotNull, 1)),
        count(when(col("inCandidates").isNotNull && col("inCanonical").isNotNull, 1)),
        count(when(col("inCanonical").isNull, 1)),
        count(when(col("inCandidates").isNull, 1))
      )
      .first()
    val notExpanded = canonical.teams.where(col("mentionCount") > hadoopCap).count()

    val onlyInCandidates = cmp.getLong(3)
    val onlyInCanonical = cmp.getLong(4)
    val unexplainedRepeats = cc.getLong(7)
    val danglingCandidates = cc.getLong(8)
    val record = PairReconciliation(
      windowKey = None,
      candidatesTotal = cc.getLong(0),
      duplicateWorkLine = cc.getLong(1),
      unresolvedEndpoint = cc.getLong(2),
      sameResearcher = cc.getLong(3),
      cappedWork = cc.getLong(4),
      eligible = cc.getLong(5),
      eligibleDistinctTriples = cmp.getLong(0),
      canonicalTriples = cmp.getLong(1),
      matchedTriples = cmp.getLong(2),
      onlyInCandidates = onlyInCandidates,
      onlyInCanonical = onlyInCanonical,
      distinctPairSetsEqual =
        PairReconciliation.distinctPairSetsEqual(onlyInCandidates, onlyInCanonical),
      unexplainedRepeatedCandidates = unexplainedRepeats,
      danglingCandidates = danglingCandidates,
      worksNotExpandedByHadoop = notExpanded,
      hadoopMaxPairExpansionTeamSize = hadoopCap,
      sparkMaxPairExpansionTeamSize = sparkCap,
      status = PairReconciliation.statusFor(
        onlyInCandidates,
        onlyInCanonical,
        unexplainedRepeats,
        danglingCandidates
      ),
      provenance = Prov.record(ctx, Steps.Reconciliation, Some("pair-reconciliation:all-works"))
    )

    // one producer per cause (graph-integrity-violation-v2); subject = workId, no window or scope
    def perWork(df: DataFrame, cause: IntegrityCause, detail: String) =
      Common.violations(
        ctx,
        df,
        cause,
        Common.nullString,
        Common.nullString,
        col("workId"),
        col("n").cast(LongType),
        detail
      )
    def onlyIn(side: String) =
      compared.where(col(side).isNull).groupBy("workId").agg(count(lit(1)).as("n"))
    val onlyCandidates = perWork(
      onlyIn("inCanonical"),
      IntegrityCause.RECONCILIATION_ONLY_IN_CANDIDATES,
      "resolved pair triples of this work occur only in the ELIGIBLE Hadoop candidates"
    )
    val onlyCanonical = perWork(
      onlyIn("inCandidates"),
      IntegrityCause.RECONCILIATION_ONLY_IN_CANONICAL,
      "canonical pair triples of this work are absent from the ELIGIBLE Hadoop candidates"
    )
    val dangling = perWork(
      classified
        .where(col("statusA").isNull || col("statusB").isNull)
        .groupBy("workId")
        .agg(sum(col("n")).as("n")),
      IntegrityCause.RECONCILIATION_DANGLING_CANDIDATE,
      "pair candidate names a mention that is absent from the canonical works"
    )
    val repeated = perWork(
      classified
        .where(col("repeats") > 0)
        .groupBy("workId")
        .agg(sum(col("repeats")).as("n")),
      IntegrityCause.RECONCILIATION_UNEXPLAINED_REPEAT,
      "identical pair candidates repeated more often than the work has removed duplicate lines"
    )
    Result(
      record,
      onlyCandidates.unionByName(onlyCanonical).unionByName(dangling).unionByName(repeated),
      Vector(
        "danglingCandidateGroups" -> cc.getLong(6),
        "repeatedCandidatesWithoutDuplicateLine" -> unexplainedRepeats
      )
    )
