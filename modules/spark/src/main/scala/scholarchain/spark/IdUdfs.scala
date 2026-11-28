package scholarchain.spark

import org.apache.spark.sql.api.java.{UDF1, UDF2, UDF3, UDF4, UDF5, UDF6}
import org.apache.spark.sql.expressions.UserDefinedFunction
import org.apache.spark.sql.functions.udf
import org.apache.spark.sql.types.{BooleanType, StringType}

import scholarchain.core.enums.{CounterpartOutcome, DecisionLinkRole, EdgeClass, MatchOutcome}
import scholarchain.core.id.*
import scholarchain.core.model.{CounterpartLookup, MentionDecisionLink, PairReconciliation}
import scholarchain.core.time.WindowKey
import scholarchain.core.validation.Normalize

/** Stable-ID formulas as Spark UDFs. Every UDF calls the core formula (never a re-implementation),
  * returns null when an input is null or malformed (the row then fails core validation and is
  * reported), and is deterministic. The functions are Java UDF interfaces (serializable SAM lambdas
  * over static core code); they capture no driver state.
  */
object IdUdfs:
  private def researcher(s: String): Option[ResearcherId] =
    Option(s).flatMap(x => ResearcherId.parse(x).toOption)

  private def window(s: String): Option[WindowKey] =
    Option(s).flatMap(x => WindowKey.parse(x).toOption)

  private val formErrorFn: UDF1[String, String] =
    s => Option(s).fold("null reference")(x => MentionDecisionLink.counterpartFormError(x).orNull)

  /** counterpartFormError(ref): core `MentionDecisionLink.counterpartFormError`, null when well
    * formed.
    */
  val counterpartFormError: UserDefinedFunction = udf(formErrorFn, StringType)

  /** Kinds of the rows of the decision-link lookup frame (column `lookupKind`): which table of this
    * run produced the (lookupRef -> lookupResearcher) row.
    */
  val LookupMention = "mention"
  val LookupResearcher = "researcher"
  val LookupMembership = "membership"

  /** The counterpart lookup of ONE viewed decision row, built with core [[CounterpartLookup.of]]
    * from this run's lookup row for the counterpart (`lookupRef`, `lookupResearcher`, `lookupKind`,
    * all null when the counterpart matched no lookup row): a DBLP mention resolves through the
    * RESOLVED-mention rows, a source-author / orcid-record reference through the
    * source-ref-membership-v1 rows, an issued ResearcherId through the canonical researcher rows.
    * Core `classify` decides which table applies, never the lookup row's kind alone, and the row
    * must name exactly the counterpart.
    */
  private def lookupFor(
      lookupRef: String,
      lookupResearcher: String,
      lookupKind: String
  ): StableRef => Option[ResearcherId] =
    val r = researcher(lookupResearcher)
    def from(kind: String, ref: String) =
      if lookupKind == kind && lookupRef == ref then r else None
    CounterpartLookup.of(
      m => from(LookupMention, m.value),
      ref => from(LookupMembership, ref.value),
      id => lookupKind == LookupResearcher && lookupRef == id.value && r.contains(id)
    )

  private def resolution(
      counterpartRef: String,
      lookupRef: String,
      lookupResearcher: String,
      lookupKind: String
  ): MentionDecisionLink.CounterpartResolution =
    MentionDecisionLink.resolveCounterpart(
      Option(counterpartRef).getOrElse(""),
      lookupFor(lookupRef, lookupResearcher, lookupKind)
    )

  private def decisionAndMention(decision: String, mentionR: String) =
    (Option(decision).flatMap(x => MatchOutcome.values.find(_.toString == x)), researcher(mentionR))

  private val outcomeFn: UDF6[String, String, String, String, String, String, String] =
    (decision, mentionR, counterpartRef, lookupRef, lookupResearcher, lookupKind) =>
      decisionAndMention(decision, mentionR) match
        case (Some(d), Some(m)) =>
          val res = resolution(counterpartRef, lookupRef, lookupResearcher, lookupKind)
          MentionDecisionLink.roleFor(d, m, res) match
            case Left(reason)      => s"INVALID:$reason"
            case Right(Some(role)) => s"ROLE:$role"
            case Right(None)       => "NONE"
        case _ => "INVALID:decision outcome or mention researcher malformed"

  /** decisionLinkOutcome(decision, mentionResearcher, counterpartRef, lookupRef?,
    * lookupResearcher?, lookupKind?): core `resolveCounterpart` with the [[CounterpartLookup.of]]
    * lookup of this run's lookup row for the counterpart, then `roleFor`: `ROLE:<role>`, `NONE`
    * (not linked) or `INVALID:<reason>` (a failure, never a link).
    */
  val decisionLinkOutcome: UserDefinedFunction = udf(outcomeFn, StringType)

  private val counterpartOutcomeFn: UDF6[String, String, String, String, String, String, String] =
    (decision, mentionR, counterpartRef, lookupRef, lookupResearcher, lookupKind) =>
      decisionAndMention(decision, mentionR) match
        case (Some(d), Some(m)) =>
          CounterpartLookup
            .outcome(d, m, resolution(counterpartRef, lookupRef, lookupResearcher, lookupKind))
            .toString
        case _ => CounterpartOutcome.INVALID_COUNTERPART.toString

  /** counterpartOutcome(same arguments as [[decisionLinkOutcome]]): the reported core
    * [[CounterpartOutcome]] name ([[CounterpartLookup.outcome]]).
    */
  val counterpartOutcome: UserDefinedFunction = udf(counterpartOutcomeFn, StringType)

  def coauthorEdgeIdOf(a: String, b: String, windowKey: String, policy: String): String =
    (for
      ra <- researcher(a)
      rb <- researcher(b)
      pair <- CanonicalPair.of(ra, rb)
      w <- window(windowKey)
      p <- Option(policy)
    yield CoauthorEdgeId.of(pair, w.window, p).value).orNull

  private val coauthorFn: UDF4[String, String, String, String, String] =
    (a, b, w, p) => coauthorEdgeIdOf(a, b, w, p)

  /** coauthorEdgeId(researcherA, researcherB, windowKey, policyVersion) */
  val coauthorEdgeId: UserDefinedFunction = udf(coauthorFn, StringType)

  private val authoredFn: UDF3[String, String, String, String] = (from, work, policy) =>
    (for
      f <- Option(from).flatMap(x => StableRef.parse(x).toOption)
      w <- Option(work).flatMap(x => WorkId.parse(x).toOption)
      p <- Option(policy)
    yield AuthoredEdgeId.of(f, w, p).value).orNull

  /** authoredEdgeId(fromId, workId, policyVersion) */
  val authoredEdgeId: UserDefinedFunction = udf(authoredFn, StringType)

  private val componentFn: UDF3[String, String, String, String] = (w, alg, min) =>
    (for
      k <- window(w)
      a <- Option(alg)
      m <- researcher(min)
    yield ComponentId.of(k, a, m).value).orNull

  /** componentId(windowKey, algorithmVersion, minimumMember) */
  val componentId: UserDefinedFunction = udf(componentFn, StringType)

  private val communityFn: UDF4[String, String, String, String, String] = (w, alg, digest, min) =>
    (for
      k <- window(w)
      a <- Option(alg)
      d <- Option(digest)
      m <- researcher(min)
    yield CommunityId.of(k, a, d, m).value).orNull

  /** communityId(windowKey, algorithmVersion, parametersDigest, minimumMember) */
  val communityId: UserDefinedFunction = udf(communityFn, StringType)

  private val classifyFn: UDF4[java.lang.Boolean, String, String, java.lang.Boolean, String] =
    (dup, a, b, capped) =>
      if dup == null || capped == null then null
      else
        PairReconciliation
          .classify(dup.booleanValue, researcher(a), researcher(b), capped.booleanValue)
          .toString

  /** classify(fromDuplicateLine, researcherA?, researcherB?, workCappedBySpark): the core
    * [[PairReconciliation.classify]] precedence.
    */
  val classifyCandidate: UserDefinedFunction = udf(classifyFn, StringType)

  private val graphEdgeV2Fn: UDF5[String, String, String, String, String, String] =
    (edgeType, from, to, policy, windowKey) =>
      val scope: Option[Option[WindowKey]] =
        if windowKey == null then Some(None) else WindowKey.parse(windowKey).toOption.map(Some(_))
      (for
        t <- Option(edgeType).flatMap(x => EdgeClass.values.find(_.toString == x))
        f <- Option(from).flatMap(x => StableRef.parse(x).toOption)
        o <- Option(to).flatMap(x => StableRef.parse(x).toOption)
        p <- Option(policy)
        w <- scope
      yield GraphEdgeIdV2.of(t, f, o, p, w).value).orNull

  /** graphEdgeIdV2(edgeType, fromId, toId, policyVersion, windowKey?): core [[GraphEdgeIdV2.of]]
    * over the identity tuple; evidence never enters the ID.
    */
  val graphEdgeIdV2: UserDefinedFunction = udf(graphEdgeV2Fn, StringType)

  private val evidenceHashFn: UDF1[String, String] =
    s =>
      Option(s)
        .flatMap(x => StableRef.parse(x).toOption)
        .map(scholarchain.core.model.GraphEdgeV2.evidenceHash)
        .orNull

  /** evidenceHash(evidenceId): core `GraphEdgeV2.evidenceHash` (element hash of the
    * graph-edge-evidence-set-v1 digest); null for a malformed ID (the digest then fails closed).
    */
  val evidenceHash: UserDefinedFunction = udf(evidenceHashFn, StringType)

  private val acceptedUnresolvedFn: UDF2[String, String, java.lang.Boolean] =
    (role, counterpart) =>
      (
        Option(role).flatMap(r => DecisionLinkRole.values.find(_.toString == r)),
        Option(counterpart)
      ) match
        case (Some(r), Some(c)) =>
          java.lang.Boolean.valueOf(
            MentionDecisionLink.isAcceptedCounterpartUnresolvedMention(r, c)
          )
        case _ => java.lang.Boolean.FALSE

  /** acceptedCounterpartUnresolvedMention(linkRole, counterpartId): the field-level core predicate
    * `MentionDecisionLink.isAcceptedCounterpartUnresolvedMention(DecisionLinkRole, String)`; the
    * column-to-enum mapping is by enum name (an unknown or null role is false).
    */
  val acceptedCounterpartUnresolvedMention: UserDefinedFunction =
    udf(acceptedUnresolvedFn, BooleanType)

  private val sourceAuthorRefFn: UDF2[String, Integer, String] = (work, position) =>
    (for
      w <- Option(work).flatMap(x => SourceRecordId.parse(x).toOption)
      p <- Option(position)
      ref <- SourceRefs.author(w, p.intValue).toOption
    yield ref.value).orNull

  /** sourceAuthorRef(sourceWorkId, position): core `SourceRefs.author`
    * (`source-author:<work>#<position>`); null when malformed.
    */
  val sourceAuthorRef: UserDefinedFunction = udf(sourceAuthorRefFn, StringType)

  private val normalizeNameFn: UDF1[String, String] = s => Option(s).map(Normalize.name).orNull

  /** core `Normalize.name` */
  val normalizeName: UserDefinedFunction = udf(normalizeNameFn, StringType)

  private val rorFn: UDF1[String, String] =
    s => Option(s).flatMap(x => ReferenceEntityIds.rorInstitution(x).toOption).map(_.value).orNull

  /** `institution:ror:<ror>` (core [[ReferenceEntityIds.rorInstitution]]) */
  val rorInstitution: UserDefinedFunction = udf(rorFn, StringType)

  private val topicFn: UDF1[String, String] =
    s => Option(s).flatMap(x => ReferenceEntityIds.openAlexTopic(x).toOption).map(_.value).orNull

  /** `topic:openalex:<T id>` (core [[ReferenceEntityIds.openAlexTopic]]) */
  val openAlexTopic: UserDefinedFunction = udf(topicFn, StringType)
