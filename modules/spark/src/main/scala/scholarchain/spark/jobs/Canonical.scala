package scholarchain.spark.jobs

import org.apache.spark.sql.{Column, DataFrame}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.{ArrayType, LongType, StructType}

import scholarchain.core.enums.{CounterpartOutcome, DecisionLinkRole, IntegrityCause, SourceType}
import scholarchain.core.model.MentionDecisionLink
import scholarchain.spark.{AnalysisContext, IdUdfs, Prov, Steps, Versions}
import scholarchain.spark.io.InputFrames
import scholarchain.spark.output.Tables
import scholarchain.spark.schema.SparkSchemas.conform

/** Raised when an input violates a precondition no output can represent (fail closed). */
final class InputDefect(message: String) extends RuntimeException(message)

/** Job 1: canonical tables (D1, D2, D3).
  *
  * Inputs: work-v1 lines (Phase 4 ingest), dblp-work-metadata-v1 venue text,
  * canonical-researcher-v1 and match-decision-v1 (ER researcher run), all decoded by core codecs.
  *
  * Rules:
  *   - canonical work: one per workId; identical duplicate lines are removed and counted; lines
  *     with the same workId and different content are a CONFLICTING_DUPLICATE_WORK_LINE violation
  *     (the code-point-smallest line is kept so downstream rows stay well-formed, and the gate
  *     fails);
  *   - canonical researcher: one per researcherId; identical duplicate lines removed; conflicting
  *     lines are an [[InputDefect]] (no core code; the run stops before any output);
  *   - mention resolution: core `MentionResolution.resolve` semantics in DataFrame form (0 owners:
  *     UNRESOLVED NOT_IN_ANY_CANONICAL_RESEARCHER; 1: RESOLVED with identity unchanged, including
  *     CONFLICT; >= 2: UNRESOLVED AMBIGUOUS_MEMBERSHIP plus a violation); a researcher listing a
  *     mention absent from the canonical works is a DANGLING_ENDPOINT violation;
  *   - decision links (core `MentionDecisionLink.resolveCounterpart` and `roleFor`, HA1): each
  *     decision is viewed from every endpoint that is a RESOLVED mention. Its counterpart (the
  *     other endpoint) is classified with this run's ACTUAL lookup: a DBLP mention in exactly one
  *     canonical researcher -> that researcher; an issued ResearcherId (a canonical researcher of
  *     the ER run) -> itself; with `--er-link-run`, a source-author / orcid-record reference -> its
  *     source-ref-membership-v1 researcher (core `CounterpartLookup.of`; actual membership only);
  *     another well-formed reference -> NotResolvableInCore; a malformed one -> Invalid. With
  *     `--er-link-run` one StageCount per core `CounterpartOutcome` is also reported
  *     (`decisionLink*`, [[counterpartCounts]]). Roles: JOINED (ACCEPTED, same researcher),
  *     ACCEPTED_COUNTERPART_UNRESOLVED_ IN_CORE (ACCEPTED, counterpart not resolvable from shared
  *     contracts; NOT a verified join), CONFLICTING (CONFLICT). Not linked and counted: ACCEPTED
  *     with another researcher, REJECTED or UNRESOLVED decisions, Invalid counterparts. Every
  *     malformed reference of any decision is also a MALFORMED_REFERENCE integrity violation, ONE
  *     ROW PER (decision, field) (graph-integrity-violation-v2 cause
  *     `canonical.malformed-decision-reference`, scope `match_decision.sourceId` or
  *     `match_decision.targetId`, subject = matchDecisionId, count 1). `matchDecisionCount` =
  *     JOINED rows only (core `joinedCount`); the ER-private `joinedBy` field is not read. The link
  *     counters (total, per role, and `acceptedLinksCounterpartUnresolvedMention`) are ONE
  *     column-expression aggregate over the cached links; the last uses the field-level core
  *     predicate `isAcceptedCounterpartUnresolvedMention(linkRole, counterpartId)` on two columns
  *     (no JSON round trip). It changes no membership, role, JOINED link or matchDecisionCount;
  *   - integrity causes (v2): `canonical.conflicting-duplicate-work-line` (subject workId),
  *     `canonical.dangling-member` (subject researcherId), `canonical.mention-in-multiple-
  *     researchers` (subject mentionId), `canonical.malformed-decision-reference` (above);
  *   - venue: `ReferenceEntityIds.dblpVenue` ID; name = the observed DBLP venue text of the
  *     stream's works (code-point minimum). A `conf/<x>` stream can include co-located events under
  *     one venue ID. A work's `venueId` is set only when that venue node exists.
  *
  * Shuffles: groupBy(workId) twice, groupBy(mentionId), groupBy(researcherId,workId), the
  * mention/owner join and the decision/mention join (sort-merge; the decision endpoint frame is the
  * larger side). No broadcast assumption. Cached: canonical works, resolution, teams,
  * workResearchers (all reused by later jobs). Driver: three single-row aggregates.
  */
object Canonical:
  final case class Result(
      works: DataFrame,
      resolution: DataFrame,
      researchers: DataFrame,
      teams: DataFrame,
      workResearchers: DataFrame,
      tables: Map[String, DataFrame],
      violations: DataFrame,
      counters: Vector[(String, Long)],
      /** workId, extraLines = work-v1 lines beyond the canonical one (identical or conflicting) */
      workLineExtras: DataFrame
  )

  /** One row per key: identical duplicates collapse, conflicting lines are reported. */
  private def dedupe(lines: DataFrame, key: String): (DataFrame, DataFrame) =
    val stats = lines
      .groupBy(key)
      .agg(
        count(lit(1)).as("lines"),
        count_distinct(col("line")).as("distinctLines"),
        min(col("line")).as("canonicalLine")
      )
      .transform(Common.cut)
    val kept = lines
      .join(stats.select(col(key), col("canonicalLine")), Seq(key))
      .where(col("line") === col("canonicalLine"))
      .dropDuplicates(key)
      .drop("line", "canonicalLine")
    (kept, stats)

  def run(ctx: AnalysisContext, in: InputFrames): Result =
    val policy = lit(Versions.Policy)

    // works
    val (works0, workStats) = dedupe(in.workLines, "workId")
    val works = works0.transform(Common.cut)
    val wt = workStats
      .agg(
        coalesce(sum(col("lines")), lit(0L)),
        coalesce(sum(col("lines") - col("distinctLines")), lit(0L)),
        coalesce(sum(col("distinctLines") - 1), lit(0L)),
        count(lit(1))
      )
      .first()
    val conflictingWorks = violationsFor(
      ctx,
      workStats.where(col("distinctLines") > 1),
      IntegrityCause.CANONICAL_CONFLICTING_DUPLICATE_WORK_LINE,
      col("workId"),
      col("distinctLines") - 1,
      "work lines share a workId but differ; the code-point-smallest line was kept"
    )

    // researchers
    val (researchers0, researcherStats) = dedupe(in.researchers, "researcherId")
    val rt = researcherStats
      .agg(
        coalesce(sum(col("lines")), lit(0L)),
        coalesce(sum(col("lines") - col("distinctLines")), lit(0L)),
        count(when(col("distinctLines") > 1, 1)),
        count(lit(1))
      )
      .first()
    if rt.getLong(2) > 0 then
      throw InputDefect(s"${rt.getLong(2)} canonical researchers have conflicting duplicate lines")
    val researchers = researchers0.transform(Common.cut)

    // mentions and owners
    val mentions = works
      .select(col("workId"), col("year"), col("snapshot"), explode(col("authors")).as("a"))
      .select(
        col("a.mentionId").as("mentionId"),
        col("workId"),
        col("a.position").as("position"),
        col("a.name").as("name"),
        col("a.normalizedName").as("normalizedName"),
        col("year"),
        col("snapshot")
      )
    val owners = researchers.select(
      col("researcherId"),
      col("identityStatus"),
      col("identityConfidence"),
      explode(col("memberMentionIds")).as("mentionId")
    )
    val ownerAgg = owners
      .groupBy("mentionId")
      .agg(
        count_distinct(col("researcherId")).as("owners"),
        min(struct(col("researcherId"), col("identityStatus"), col("identityConfidence"))).as("o")
      )
    val dangling = owners
      .join(mentions.select("mentionId"), Seq("mentionId"), "left_anti")
      .groupBy("researcherId")
      .agg(count(lit(1)).as("n"))
    val danglingViolations = violationsFor(
      ctx,
      dangling,
      IntegrityCause.CANONICAL_DANGLING_MEMBER,
      col("researcherId"),
      col("n"),
      "canonical researcher lists member mentions that are absent from the canonical works"
    )

    val one = col("owners") === 1
    val res0 = mentions
      .join(ownerAgg, Seq("mentionId"), "left")
      .select(
        col("mentionId"),
        col("workId"),
        col("position"),
        col("name"),
        col("normalizedName"),
        col("year"),
        col("snapshot"),
        when(one, lit(Common.Resolved)).otherwise(lit(Common.Unresolved)).as("status"),
        when(one, col("o.researcherId")).as("researcherId"),
        when(one, col("o.identityStatus")).as("identityStatus"),
        when(one, col("o.identityConfidence")).as("identityConfidence"),
        when(col("owners").isNull, lit("NOT_IN_ANY_CANONICAL_RESEARCHER"))
          .when(col("owners") > 1, lit("AMBIGUOUS_MEMBERSHIP"))
          .as("unresolvedReason")
      )
    val ambiguous = violationsFor(
      ctx,
      res0.where(col("unresolvedReason") === "AMBIGUOUS_MEMBERSHIP"),
      IntegrityCause.CANONICAL_MENTION_IN_MULTIPLE_RESEARCHERS,
      col("mentionId"),
      lit(1L),
      "mention is listed by two or more canonical researchers; kept UNRESOLVED"
    )

    // decision links (core MentionDecisionLink.resolveCounterpart + roleFor): every decision seen
    // from each endpoint that is a RESOLVED mention; the other endpoint (counterpart) is classified
    // with the ACTUAL lookup of this run: a DBLP mention in exactly one canonical researcher -> that
    // researcher; an issued ResearcherId (a canonical researcher of the ER run) -> itself; any
    // other well-formed reference -> NotResolvableInCore; a malformed one -> Invalid (an integrity
    // failure, never a link). The prefix never decides.
    // With --er-link-run (SPEC-P6-UPSTREAM-LINKS section 4) the lookup also holds the
    // source-ref-membership-v1 rows (source-author / orcid-record ref -> its researcher: ACTUAL
    // cluster membership, never an ACCEPTED pair decision); the per-row core lookup is
    // CounterpartLookup.of (IdUdfs). Without it the lookup is exactly the earlier one.
    val resolvedMentions =
      res0.where(col("status") === Common.Resolved).select("mentionId", "researcherId")
    val baseLookup = resolvedMentions
      .select(
        col("mentionId").as("lookupRef"),
        col("researcherId").as("lookupResearcher"),
        lit(IdUdfs.LookupMention).as("lookupKind")
      )
      .unionByName(
        researchers.select(
          col("researcherId").as("lookupRef"),
          col("researcherId").as("lookupResearcher"),
          lit(IdUdfs.LookupResearcher).as("lookupKind")
        )
      )
    val lookup = in.upstream.fold(baseLookup)(u =>
      baseLookup.unionByName(
        u.memberships.select(
          col("ref").as("lookupRef"),
          col("researcherId").as("lookupResearcher"),
          lit(IdUdfs.LookupMembership).as("lookupKind")
        )
      )
    )
    val sides = in.decisions
      .select(
        col("decisionId"),
        col("decision"),
        col("sourceId").as("endpoint"),
        col("targetId").as("counterpartId")
      )
      .unionByName(
        in.decisions.select(
          col("decisionId"),
          col("decision"),
          col("targetId").as("endpoint"),
          col("sourceId").as("counterpartId")
        )
      )
    val viewed = sides
      .join(resolvedMentions, col("endpoint") === col("mentionId"))
      .join(lookup, col("counterpartId") === col("lookupRef"), "left")
      .withColumn(
        "outcome",
        // (decision, mention researcher, counterpart ref, this run's lookup result for it); the
        // core resolveCounterpart applies the form check itself
        IdUdfs.decisionLinkOutcome(
          col("decision"),
          col("researcherId"),
          col("counterpartId"),
          col("lookupRef"),
          col("lookupResearcher"),
          col("lookupKind")
        )
      )
      .withColumn(
        "counterpartOutcome",
        IdUdfs.counterpartOutcome(
          col("decision"),
          col("researcherId"),
          col("counterpartId"),
          col("lookupRef"),
          col("lookupResearcher"),
          col("lookupKind")
        )
      )
      .withColumn(
        "linkRole",
        when(col("outcome").startsWith("ROLE:"), expr("substring(outcome, 6)"))
      )
      .transform(Common.cut)
    // malformed decision references (either endpoint of any decision): integrity failures
    val malformed = in.decisions
      .select(
        col("decisionId"),
        IdUdfs.counterpartFormError(col("sourceId")).as("e1"),
        IdUdfs.counterpartFormError(col("targetId")).as("e2")
      )
      .where(col("e1").isNotNull || col("e2").isNotNull)
      .transform(Common.cut)
    // MALFORMED_REFERENCE (v2): one row per (decision, malformed field); subject = the decision
    // carrying the reference (never the malformed value), scope = match_decision.<field>, count 1
    def malformedOf(error: Column, field: String) =
      Common.violations(
        ctx,
        malformed.where(error.isNotNull),
        IntegrityCause.CANONICAL_MALFORMED_DECISION_REFERENCE,
        Common.nullString,
        lit(s"match_decision.$field"),
        col("decisionId"),
        lit(1L),
        s"match-decision $field fails the core reference form check; never a link"
      )
    val malformedViolations =
      malformedOf(col("e1"), "sourceId").unionByName(malformedOf(col("e2"), "targetId"))
    val links = viewed
      .where(col("linkRole").isNotNull)
      .select(
        col("mentionId"),
        col("researcherId"),
        col("decisionId"),
        col("decision"),
        col("linkRole"),
        col("counterpartId")
      )
      .distinct()
      .transform(Common.cut)
    val decisionCounts = links
      .where(col("linkRole") === "JOINED")
      .groupBy("mentionId")
      .agg(count(lit(1)).as("matchDecisionCount"))
    val resolution = res0
      .join(decisionCounts, Seq("mentionId"), "left")
      .withColumn("matchDecisionCount", coalesce(col("matchDecisionCount"), lit(0L)))
      .transform(Common.cut)

    // teams per work (D1 per-work deduplication)
    val teamAgg = resolution
      .groupBy("workId")
      .agg(
        count_distinct(when(col("status") === Common.Resolved, col("researcherId"))).as("r"),
        count(when(col("status") === Common.Resolved, 1)).as("resolvedMentions"),
        count_distinct(when(col("status") === Common.Unresolved, col("mentionId"))).as("u")
      )
    val teams = works
      .select(col("workId"), col("year"), size(col("authors")).as("mentionCount"))
      .join(teamAgg, Seq("workId"), "left")
      .select(
        col("workId"),
        col("year"),
        col("mentionCount"),
        coalesce(col("r"), lit(0L)).cast("int").as("resolvedTeam"),
        coalesce(col("u"), lit(0L)).cast("int").as("unresolvedTeam"),
        (coalesce(col("resolvedMentions"), lit(0L)) - coalesce(col("r"), lit(0L)))
          .cast("int")
          .as("duplicateResolved")
      )
      .transform(Common.cut)
    val workResearchers = resolution
      .where(col("status") === Common.Resolved)
      .select("workId", "researcherId")
      .distinct()
      .transform(Common.cut)

    // venues
    val venueRows = works
      .where(col("venueId").isNotNull)
      .select("workId", "venueId")
      .join(in.venueTexts, Seq("workId"))
      .groupBy("venueId")
      .agg(min(col("venueText")).as("name"))
    val venue = conform(
      venueRows.select(
        col("venueId"),
        col("name"),
        IdUdfs.normalizeName(col("name")).as("normalizedName"),
        array().cast(ArrayType(SparkSchemasRef.externalIdentifier)).as("externalIds"),
        Prov
          .derived(ctx, Steps.Canonical, concat(lit("venue-works:"), col("venueId")))
          .as("provenance")
      ),
      Tables.VenueT.struct
    ).transform(Common.cut)

    // tables
    val mentionResolution = conform(
      resolution.select(
        col("mentionId"),
        col("workId"),
        col("status"),
        col("researcherId"),
        col("identityStatus"),
        col("identityConfidence"),
        col("unresolvedReason"),
        col("matchDecisionCount"),
        policy.as("policyVersion"),
        Prov
          .derived(ctx, Steps.Canonical, concat(lit("mention-decision-link:"), col("mentionId")))
          .as("provenance")
      ),
      Tables.MentionResolutionT.struct
    )
    val mentionDecisionLink = conform(
      links.select(
        col("mentionId"),
        col("researcherId"),
        col("decisionId").as("matchDecisionId"),
        col("decision"),
        col("linkRole"),
        col("counterpartId"),
        Prov
          .derived(ctx, Steps.Canonical, concat(lit("match-decision:"), col("decisionId")))
          .as("provenance")
      ),
      Tables.MentionDecisionLinkT.struct
    )
    val researcherNode = conform(
      researchers.select(
        col("researcherId"),
        col("displayName"),
        col("identityStatus"),
        col("identityConfidence"),
        size(col("memberMentionIds")).cast(LongType).as("memberMentionCount"),
        col("policyVersion"),
        Prov
          .derived(
            ctx,
            Steps.Canonical,
            concat(lit("mention-resolution:researcher:"), col("researcherId"))
          )
          .as("provenance")
      ),
      Tables.ResearcherNodeT.struct
    )
    val workNode = conform(
      works
        .join(teams.drop("year"), Seq("workId"))
        .join(
          venue.select(col("venueId").as("venueNode")),
          col("venueId") === col("venueNode"),
          "left"
        )
        .select(
          col("workId"),
          col("title"),
          col("year"),
          col("venueNode").as("venueId"),
          col("mentionCount"),
          col("resolvedTeam").as("distinctResolvedResearchers"),
          col("duplicateResolved").as("duplicateResolvedMentions"),
          col("unresolvedTeam").as("unresolvedMentions"),
          (col("resolvedTeam") + col("unresolvedTeam")).as("teamObserved"),
          Prov
            .source(ctx, SourceType.DBLP, col("workId"), col("snapshot"), Steps.Canonical)
            .as("provenance")
        ),
      Tables.WorkNodeT.struct
    )
    val authorMentionNode = conform(
      resolution
        .where(col("status") === Common.Unresolved)
        .select(
          col("mentionId"),
          col("workId"),
          col("position"),
          col("name"),
          col("normalizedName"),
          col("unresolvedReason"),
          Prov
            .source(ctx, SourceType.DBLP, col("workId"), col("snapshot"), Steps.Canonical)
            .as("provenance")
        ),
      Tables.AuthorMentionNodeT.struct
    )
    val resolvedEdges = resolution
      .where(col("status") === Common.Resolved)
      .groupBy("researcherId", "workId")
      .agg(
        min(col("mentionId")).as("primaryMentionId"),
        count(lit(1)).cast("int").as("mentionCount"),
        min(col("identityStatus")).as("identityStatus"),
        min(col("identityConfidence")).as("identityConfidence"),
        min(col("year")).as("year"),
        sum(col("matchDecisionCount")).as("matchDecisionCount")
      )
      .select(
        col("researcherId").as("fromId"),
        col("workId"),
        col("primaryMentionId"),
        col("mentionCount"),
        lit(Common.Resolved).as("resolution"),
        col("identityStatus"),
        col("identityConfidence"),
        col("year"),
        col("matchDecisionCount")
      )
    val unresolvedEdges = resolution
      .where(col("status") === Common.Unresolved)
      .select(
        col("mentionId").as("fromId"),
        col("workId"),
        col("mentionId").as("primaryMentionId"),
        lit(1).as("mentionCount"),
        lit(Common.Unresolved).as("resolution"),
        Common.nullString.as("identityStatus"),
        Common.nullDouble.as("identityConfidence"),
        col("year"),
        col("matchDecisionCount")
      )
    val authoredEdge = conform(
      resolvedEdges
        .unionByName(unresolvedEdges)
        .select(
          IdUdfs.authoredEdgeId(col("fromId"), col("workId"), policy).as("edgeId"),
          col("*"),
          policy.as("policyVersion"),
          Prov
            .derived(
              ctx,
              Steps.Canonical,
              concat(lit("authored-mentions:"), col("fromId"), lit("|"), col("workId"))
            )
            .as("provenance")
        ),
      Tables.AuthoredEdgeT.struct
    )

    val rc = resolution
      .agg(
        count(lit(1)),
        count(when(col("status") === Common.Resolved, 1)),
        count(when(col("status") === Common.Unresolved, 1)),
        count(when(col("unresolvedReason") === "AMBIGUOUS_MEMBERSHIP", 1))
      )
      .first()
    val lc = linkCounts(links)
    val counters = Vector(
      "workLines" -> wt.getLong(0),
      "duplicateWorkLinesRemoved" -> wt.getLong(1),
      "conflictingWorkLines" -> wt.getLong(2),
      "canonicalWorks" -> wt.getLong(3),
      "researcherLines" -> rt.getLong(0),
      "duplicateResearcherLinesRemoved" -> rt.getLong(1),
      "canonicalResearchers" -> rt.getLong(3),
      "mentions" -> rc.getLong(0),
      "resolvedMentions" -> rc.getLong(1),
      "unresolvedMentions" -> rc.getLong(2),
      "ambiguousMentions" -> rc.getLong(3),
      // one aggregate over the cached links (linkCounts): total, per role (one link per
      // (decision, resolved-mention endpoint)) and the field-level core predicate
      "matchDecisionLinks" -> lc.total,
      "matchDecisionLinksJoined" -> lc.joined,
      "matchDecisionLinksAcceptedCounterpartUnresolvedInCore" -> lc.acceptedUnresolvedInCore,
      "matchDecisionLinksConflicting" -> lc.conflicting,
      // ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE links whose counterpart is a well-formed DBLP
      // mention the lookup could not map (core isAcceptedCounterpartUnresolvedMention); a count
      // only: membership, roles, JOINED and matchDecisionCount are unchanged
      MentionDecisionLink.AcceptedCounterpartUnresolvedMentionCounter ->
        lc.acceptedCounterpartUnresolvedMention,
      // decisions naming a resolved mention that are NOT linked (core roleFor = Right(None) or Left)
      "decisionsNotLinkedAcceptedOtherResearcher" -> viewed
        .where(col("decision") === "ACCEPTED" && col("outcome") === "NONE")
        .count(),
      "decisionsNotLinkedRejectedOrUnresolved" ->
        viewed.where(!col("decision").isin("ACCEPTED", "CONFLICT")).count(),
      "decisionsNotLinkedInvalidCounterpart" ->
        viewed.where(col("outcome").startsWith("INVALID:")).count(),
      "decisionsWithMalformedReference" -> malformed.count(),
      "venues" -> venue.count(),
      "danglingResearcherMembers" ->
        Option(dangling.agg(sum(col("n"))).first().get(0)).fold(0L)(_.asInstanceOf[Long])
    ) ++ in.upstream.fold(Vector.empty[(String, Long)])(_ => counterpartCounts(viewed))

    Result(
      works = works,
      resolution = resolution,
      researchers = researchers,
      teams = teams,
      workResearchers = workResearchers,
      tables = Map(
        Tables.MentionResolutionT.name -> mentionResolution,
        Tables.MentionDecisionLinkT.name -> mentionDecisionLink,
        Tables.ResearcherNodeT.name -> researcherNode,
        Tables.WorkNodeT.name -> workNode,
        Tables.AuthorMentionNodeT.name -> authorMentionNode,
        Tables.AuthoredEdgeT.name -> authoredEdge,
        Tables.VenueT.name -> venue
      ),
      violations = conflictingWorks
        .unionByName(danglingViolations)
        .unionByName(ambiguous)
        .unionByName(malformedViolations),
      counters = counters,
      workLineExtras = workStats.select(col("workId"), (col("lines") - 1).as("extraLines"))
    )

  /** One StageCount per core [[CounterpartOutcome]] (counter `decisionLink<Suffix>`, zeros
    * included), from ONE aggregate over the viewed decisions: one unit per distinct (decision,
    * RESOLVED-mention endpoint), as `mention_decision_link` (only with `--er-link-run`). JOINED
    * equals `matchDecisionLinksJoined`; the categories partition the viewed decisions.
    */
  def counterpartCounts(viewed: DataFrame): Vector[(String, Long)] =
    val units = viewed.select("decisionId", "mentionId", "counterpartOutcome").distinct()
    val outcomes = CounterpartOutcome.values.toVector
    val r = units
      .agg(
        count(lit(1)),
        outcomes.map(o => count(when(col("counterpartOutcome") === o.toString, 1)))*
      )
      .first()
    outcomes.zipWithIndex.map((o, i) => o.counter -> r.getLong(i + 1))

  /** Link counters of one run, from ONE aggregate. */
  final case class LinkCounts(
      total: Long,
      joined: Long,
      acceptedUnresolvedInCore: Long,
      conflicting: Long,
      acceptedCounterpartUnresolvedMention: Long
  )

  /** One column-expression aggregate over links (columns `linkRole`, `counterpartId`): the total,
    * the count per role and the count of links for which the field-level core predicate
    * `MentionDecisionLink.isAcceptedCounterpartUnresolvedMention(linkRole, counterpartId)` holds
    * (role mapped to the core enum by name; no JSON round trip). The driver receives one row.
    */
  def linkCounts(links: DataFrame): LinkCounts =
    def role(r: DecisionLinkRole) = count(when(col("linkRole") === r.toString, 1))
    val r = links
      .agg(
        count(lit(1)),
        role(DecisionLinkRole.JOINED),
        role(DecisionLinkRole.ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE),
        role(DecisionLinkRole.CONFLICTING),
        count(
          when(
            IdUdfs.acceptedCounterpartUnresolvedMention(col("linkRole"), col("counterpartId")),
            1
          )
        )
      )
      .first()
    LinkCounts(r.getLong(0), r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4))

  private def violationsFor(
      ctx: AnalysisContext,
      df: DataFrame,
      cause: IntegrityCause,
      subject: Column,
      n: Column,
      detail: String
  ): DataFrame =
    Common.violations(
      ctx,
      df,
      cause,
      Common.nullString,
      Common.nullString,
      subject,
      n.cast(LongType),
      detail
    )

/** The STRUCT type of core ExternalIdentifier (element type of `externalIds`). */
object SparkSchemasRef:
  val externalIdentifier: StructType =
    Tables.InstitutionT
      .struct("externalIds")
      .dataType
      .asInstanceOf[ArrayType]
      .elementType
      .asInstanceOf[StructType]
