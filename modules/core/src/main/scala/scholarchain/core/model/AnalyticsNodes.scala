package scholarchain.core.model

import scholarchain.core.enums.{DecisionLinkRole, MatchOutcome, MentionResolutionStatus}
import scholarchain.core.enums.UnresolvedReason
import scholarchain.core.id.{AuthorMentionId, AuthoredEdgeId, MatchDecisionId, ResearcherId}
import scholarchain.core.id.{StableRef, WorkId}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.{ColumnSchema, SchemaVersion}
import scholarchain.core.validation.{FindingCode, Normalize, ValidationFinding}

/** Resolution of one DBLP author mention against the canonical researchers of an ER run (D1, D2).
  *
  *   - RESOLVED: the mention is in `memberMentionIds` of exactly one CanonicalResearcher;
  *     `researcherId`, `identityStatus` and `identityConfidence` are copied from it unchanged.
  *     CONFLICT (and UNRESOLVED) identities keep their ID and status: no merge, no promotion.
  *   - UNRESOLVED: the mention is in no canonical researcher, or in several
  *     (`AMBIGUOUS_MEMBERSHIP`, which is also an integrity violation). It is observed authorship,
  *     never a verified person; the identity fields are absent.
  *
  * The decisions linked to a RESOLVED mention are rows of the distributed [[MentionDecisionLink]]
  * table; `matchDecisionCount` is the number of its JOINED rows
  * ([[MentionDecisionLink.joinedCount]]; ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE and CONFLICTING
  * rows are never counted; 0 for an UNRESOLVED mention).
  */
final case class MentionResolution(
    mentionId: AuthorMentionId,
    workId: WorkId,
    status: MentionResolutionStatus,
    researcherId: Option[ResearcherId] = None,
    identityStatus: Option[MatchOutcome] = None,
    identityConfidence: Option[Double] = None,
    unresolvedReason: Option[UnresolvedReason] = None,
    matchDecisionCount: Long,
    policyVersion: String,
    provenance: Provenance
)

object MentionResolution:
  given rw: ScholarJson.ReadWriter[MentionResolution] = ScholarJson.macroRW

  /** One canonical researcher that lists a mention. */
  final case class Owner(researcherId: ResearcherId, status: MatchOutcome, confidence: Double)

  /** The pure resolution rule: 0 owners -> UNRESOLVED NOT_IN_ANY_CANONICAL_RESEARCHER; 1 owner ->
    * RESOLVED with its identity unchanged; 2 or more distinct owners -> UNRESOLVED
    * AMBIGUOUS_MEMBERSHIP.
    */
  def resolve(
      mentionId: AuthorMentionId,
      owners: Iterable[Owner],
      matchDecisionCount: Long,
      policyVersion: String,
      provenance: Provenance
  ): MentionResolution =
    val distinct = owners.toVector.distinctBy(_.researcherId)
    val base = MentionResolution(
      mentionId,
      mentionId.workId,
      MentionResolutionStatus.UNRESOLVED,
      matchDecisionCount = matchDecisionCount,
      policyVersion = policyVersion,
      provenance = provenance
    )
    distinct match
      case Vector(o) =>
        base.copy(
          status = MentionResolutionStatus.RESOLVED,
          researcherId = Some(o.researcherId),
          identityStatus = Some(o.status),
          identityConfidence = Some(o.confidence)
        )
      case Vector() =>
        base.copy(unresolvedReason = Some(UnresolvedReason.NOT_IN_ANY_CANONICAL_RESEARCHER))
      case _ => base.copy(unresolvedReason = Some(UnresolvedReason.AMBIGUOUS_MEMBERSHIP))

  def validate(r: MentionResolution): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if r.mentionId.workId != r.workId then
      b += Checks.invariant("workId", "must be the mention's work")
    b ++= Checks.nonNegative("matchDecisionCount", r.matchDecisionCount)
    b ++= Checks.label("policyVersion", r.policyVersion)
    r.status match
      case MentionResolutionStatus.RESOLVED =>
        if r.researcherId.isEmpty || r.identityStatus.isEmpty || r.identityConfidence.isEmpty then
          b += Checks.invariant("researcherId", "RESOLVED needs researcherId and identity fields")
        if r.unresolvedReason.nonEmpty then
          b += Checks.invariant("unresolvedReason", "only for UNRESOLVED")
        r.identityConfidence.foreach(c => b ++= Checks.confidence("identityConfidence", c))
        if r.identityStatus.contains(MatchOutcome.REJECTED) then
          b += Checks.invariant("identityStatus", "a REJECTED identity resolves nothing")
      case MentionResolutionStatus.UNRESOLVED =>
        if r.researcherId.nonEmpty || r.identityStatus.nonEmpty || r.identityConfidence.nonEmpty
        then b += Checks.invariant("researcherId", "UNRESOLVED carries no identity fields")
        if r.unresolvedReason.isEmpty then
          b += Checks.invariant("unresolvedReason", "UNRESOLVED needs a reason")
        if r.matchDecisionCount != 0 then
          b += Checks.invariant("matchDecisionCount", "an UNRESOLVED mention has no JOINED link")
    b ++= Checks.provenance(r.provenance)
    b.result()

  given codec: RecordCodec[MentionResolution] =
    RecordCodec(SchemaVersion.MentionResolution, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[MentionResolution](SchemaVersion.MentionResolution)

/** One match decision linked to a RESOLVED mention (distributed table; the decision list per
  * mention is unbounded, so it is never an array column). Derived only from the shared contracts
  * (match-decision-v1 endpoints and canonical-researcher-v1 membership; since
  * SPEC-P6-UPSTREAM-LINKS also source-ref-membership-v1, which states which researcher an
  * OpenAlex/Crossref source-author or ORCID person reference ACTUALLY belongs to; the lookup is
  * [[CounterpartLookup.of]]). Without a membership row such a reference stays NotResolvableInCore.
  * `counterpartId` is the decision's other endpoint (`sourceId` or `targetId`); with
  * `matchDecisionId` it keeps every link traceable.
  *
  * The counterpart is classified by the producing stage's ACTUAL resolution lookup
  * ([[MentionDecisionLink.resolveCounterpart]]), never by its identifier prefix alone:
  * `Resolved(r)` (membership established, or an issued ResearcherId the lookup knows),
  * `NotResolvableInCore` (a well-formed reference the lookup cannot map), or `Invalid` (malformed;
  * a failure, never "unresolved" evidence). Roles ([[MentionDecisionLink.roleFor]]):
  *
  *   - JOINED: `decision == ACCEPTED` and the counterpart is `Resolved(researcherId)`: both
  *     endpoints belong to the same researcher. The only role counted in `matchDecisionCount`.
  *   - ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE: `decision == ACCEPTED` and the counterpart is
  *     `NotResolvableInCore`. It records accepted evidence naming the mention, so that graph
  *     elements trace to the decisions behind the identity (project constitution rule 4). It is NOT
  *     a verified join: it never increases `matchDecisionCount`, never changes researcher
  *     membership, never clears a conflict, and must never be described as having established the
  *     identity.
  *   - CONFLICTING: `decision == CONFLICT`; the counterpart may be resolved to anyone or not
  *     resolvable. It records identity uncertainty (D2), never a successful join.
  *
  * Not linked (the producing stage counts them): ACCEPTED decisions whose counterpart resolves to a
  * DIFFERENT researcher, and every REJECTED or UNRESOLVED decision. An `Invalid` counterpart is a
  * producing-stage failure (integrity violation), never a link.
  *
  * Separate counter (review round 2, minor 3): an ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE link
  * whose counterpart is a well-formed DBLP AuthorMentionId (`mention:` namespace) keeps its role
  * and is ALSO counted by the producing stage. The rule inspects only the link role and the
  * identifier FORM of the counterpart; it does not inspect the counterpart mention's resolution
  * status. Such a link arises when the producing stage's lookup could not map the mention (in the
  * Phase 6 Spark stage, a mention that is not RESOLVED); that is a property of the producer's
  * lookup, not something the predicate checks. The link is counted by the producing stage in the
  * stage counter [[MentionDecisionLink.AcceptedCounterpartUnresolvedMentionCounter]] (rule
  * [[MentionDecisionLink.isAcceptedCounterpartUnresolvedMention]]). The counter changes neither
  * researcher membership, nor the role, nor the JOINED count / `matchDecisionCount`.
  */
final case class MentionDecisionLink(
    mentionId: AuthorMentionId,
    researcherId: ResearcherId,
    matchDecisionId: MatchDecisionId,
    decision: MatchOutcome,
    linkRole: DecisionLinkRole,
    counterpartId: StableRef,
    provenance: Provenance
)

object MentionDecisionLink:
  given rw: ScholarJson.ReadWriter[MentionDecisionLink] = ScholarJson.macroRW

  /** Result of the producing stage's resolution lookup for a decision's counterpart. */
  enum CounterpartResolution:
    /** The lookup established the counterpart's researcher. */
    case Resolved(researcherId: ResearcherId)

    /** A well-formed reference whose researcher the shared contracts cannot establish. */
    case NotResolvableInCore

    /** A malformed reference: a failure, never "unresolved" evidence. */
    case Invalid(reason: String)

  /** Form check of a counterpart reference: a StableRef, and a well-formed AuthorMentionId or
    * ResearcherId when it uses those namespaces. This detects malformed references only; it never
    * decides that a reference is unresolved.
    */
  def counterpartFormError(ref: String): Option[String] =
    StableRef.parse(ref) match
      case Left(err) => Some(err)
      case Right(_)  =>
        if ref.startsWith("mention:") then AuthorMentionId.parse(ref).left.toOption
        else if ref.startsWith("orcid:") || ref.startsWith("sc-researcher:") then
          ResearcherId.parse(ref).left.toOption
        else None

  /** Classifies a counterpart with the producing stage's ACTUAL lookup (`lookup` maps a reference
    * to the researcher the shared contracts establish for it: a DBLP mention through exactly one
    * canonical researcher's `memberMentionIds`, an issued ResearcherId to itself). The identifier
    * prefix never decides the outcome; only malformed references are classified without lookup.
    */
  def resolveCounterpart(
      ref: String,
      lookup: StableRef => Option[ResearcherId]
  ): CounterpartResolution =
    counterpartFormError(ref) match
      case Some(err) => CounterpartResolution.Invalid(err)
      case None      =>
        StableRef.parse(ref) match
          case Left(err) => CounterpartResolution.Invalid(err)
          case Right(r)  =>
            lookup(r).fold(CounterpartResolution.NotResolvableInCore)(
              CounterpartResolution.Resolved(_)
            )

  /** The role of a decision for a resolved mention (see the record documentation): Right(None) when
    * it is not linked, Left(reason) for an Invalid counterpart (a failure, never a link).
    */
  def roleFor(
      decision: MatchOutcome,
      mentionResearcher: ResearcherId,
      counterpart: CounterpartResolution
  ): Either[String, Option[DecisionLinkRole]] = (decision, counterpart) match
    case (_, CounterpartResolution.Invalid(reason))                 => Left(reason)
    case (MatchOutcome.ACCEPTED, CounterpartResolution.Resolved(r)) =>
      Right(Option.when(r == mentionResearcher)(DecisionLinkRole.JOINED))
    case (MatchOutcome.ACCEPTED, CounterpartResolution.NotResolvableInCore) =>
      Right(Some(DecisionLinkRole.ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE))
    case (MatchOutcome.CONFLICT, _) => Right(Some(DecisionLinkRole.CONFLICTING))
    case _                          => Right(None)

  /** StageCount counter name for links matching [[isAcceptedCounterpartUnresolvedMention]]. */
  val AcceptedCounterpartUnresolvedMentionCounter = "acceptedLinksCounterpartUnresolvedMention"

  /** An ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE link whose counterpart is a well-formed DBLP
    * AuthorMentionId that the producing stage's lookup did not map. The rule inspects only the role
    * and the identifier form, never the mention's resolution status. Counted separately; never
    * changes the role, membership or [[joinedCount]].
    */
  def isAcceptedCounterpartUnresolvedMention(l: MentionDecisionLink): Boolean =
    isAcceptedCounterpartUnresolvedMention(l.linkRole, l.counterpartId.value)

  /** Field-level form of the same rule, for a column-expression aggregate (no JSON round trip): the
    * role is ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE and the counterpart is a well-formed
    * AuthorMentionId. It inspects the role and the identifier form only.
    */
  def isAcceptedCounterpartUnresolvedMention(
      linkRole: DecisionLinkRole,
      counterpartId: String
  ): Boolean =
    linkRole == DecisionLinkRole.ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE &&
      AuthorMentionId.parse(counterpartId).isRight

  /** `matchDecisionCount` of a mention (and of AUTHORED edges): its JOINED links only. */
  def joinedCount(links: Iterable[MentionDecisionLink]): Long =
    links.count(_.linkRole == DecisionLinkRole.JOINED).toLong

  def validate(l: MentionDecisionLink): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    l.linkRole match
      case DecisionLinkRole.JOINED if l.decision != MatchOutcome.ACCEPTED =>
        b += Checks.invariant("linkRole", "JOINED links ACCEPTED decisions only")
      case DecisionLinkRole.ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE
          if l.decision != MatchOutcome.ACCEPTED =>
        b += Checks.invariant(
          "linkRole",
          "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE links ACCEPTED decisions only"
        )
      case DecisionLinkRole.CONFLICTING if l.decision != MatchOutcome.CONFLICT =>
        b += Checks.invariant("linkRole", "CONFLICTING links CONFLICT decisions only")
      case _ => ()
    counterpartFormError(l.counterpartId.value).foreach(err =>
      b += Checks.reject(FindingCode.MALFORMED_STABLE_ID, "counterpartId", err)
    )
    if l.counterpartId.value == l.mentionId.value then
      b += Checks.invariant("counterpartId", "the counterpart is the decision's other endpoint")
    if l.linkRole == DecisionLinkRole.JOINED &&
      ResearcherId.parse(l.counterpartId.value).exists(_ != l.researcherId)
    then b += Checks.invariant("counterpartId", "a JOINED counterpart resolves to researcherId")
    if l.linkRole == DecisionLinkRole.ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE &&
      l.counterpartId.value == l.researcherId.value
    then
      b += Checks.invariant(
        "counterpartId",
        "a counterpart equal to researcherId is resolved: the link is JOINED"
      )
    b ++= Checks.provenance(l.provenance)
    b.result()

  given codec: RecordCodec[MentionDecisionLink] =
    RecordCodec(SchemaVersion.MentionDecisionLink, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[MentionDecisionLink](SchemaVersion.MentionDecisionLink)

/** Researcher node (unwindowed): one per canonical researcher, identity status and confidence
  * unchanged from entity resolution (D2). `memberMentionCount` counts its DBLP mentions.
  */
final case class ResearcherNode(
    researcherId: ResearcherId,
    displayName: String,
    identityStatus: MatchOutcome,
    identityConfidence: Double,
    memberMentionCount: Long,
    policyVersion: String,
    provenance: Provenance
)

object ResearcherNode:
  given rw: ScholarJson.ReadWriter[ResearcherNode] = ScholarJson.macroRW

  def validate(n: ResearcherNode): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= AnalyticsChecks.bounded("displayName", n.displayName, 512)
    b ++= Checks.confidence("identityConfidence", n.identityConfidence)
    if n.identityStatus == MatchOutcome.REJECTED then
      b += Checks.invariant("identityStatus", "a rejected identity is not a researcher node")
    b ++= AnalyticsChecks.positive("memberMentionCount", n.memberMentionCount)
    b ++= Checks.label("policyVersion", n.policyVersion)
    b ++= Checks.provenance(n.provenance)
    b.result()

  given codec: RecordCodec[ResearcherNode] = RecordCodec(SchemaVersion.ResearcherNode, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[ResearcherNode](SchemaVersion.ResearcherNode)

/** Work node (unwindowed; unknown-year works included with `year = None`), with the observed team
  * after per-work deduplication (D1):
  *
  *   - `mentionCount`: author mentions of the work record;
  *   - `distinctResolvedResearchers` = |R(w)|; `duplicateResolvedMentions`: extra mentions that
  *     resolve to an already counted researcher; `unresolvedMentions` = |U(w)| (distinct by
  *     mentionId);
  *   - `teamObserved` = |R(w)| + |U(w)|, an observed authorship-based count (an unresolved mention
  *     is not proof of a distinct person).
  *
  * Hence `mentionCount = |R(w)| + duplicateResolvedMentions + |U(w)|`.
  */
final case class WorkNode(
    workId: WorkId,
    title: String,
    year: Option[Int] = None,
    venueId: Option[StableRef] = None,
    mentionCount: Int,
    distinctResolvedResearchers: Int,
    duplicateResolvedMentions: Int,
    unresolvedMentions: Int,
    teamObserved: Int,
    provenance: Provenance
)

object WorkNode:
  given rw: ScholarJson.ReadWriter[WorkNode] = ScholarJson.macroRW

  def validate(w: WorkNode): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if w.title.isBlank then b += Checks.invariant("title", "blank")
    b ++= AnalyticsChecks.nonNegative(
      "mentionCount" -> w.mentionCount.toLong,
      "distinctResolvedResearchers" -> w.distinctResolvedResearchers.toLong,
      "duplicateResolvedMentions" -> w.duplicateResolvedMentions.toLong,
      "unresolvedMentions" -> w.unresolvedMentions.toLong
    )
    if w.teamObserved.toLong != w.distinctResolvedResearchers.toLong + w.unresolvedMentions then
      b += Checks.invariant("teamObserved", "must equal |R(w)| + |U(w)|")
    if w.mentionCount.toLong !=
        w.distinctResolvedResearchers.toLong + w.duplicateResolvedMentions + w.unresolvedMentions
    then b += Checks.invariant("mentionCount", "must equal |R(w)| + duplicates + |U(w)|")
    if w.duplicateResolvedMentions > 0 && w.distinctResolvedResearchers == 0 then
      b += Checks.invariant("duplicateResolvedMentions", "duplicates need a resolved researcher")
    b ++= Checks.provenance(w.provenance)
    b.result()

  given codec: RecordCodec[WorkNode] = RecordCodec(SchemaVersion.WorkNode, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[WorkNode](SchemaVersion.WorkNode)

/** Node of an UNRESOLVED author mention (emitted only for UNRESOLVED mentions): the observed source
  * name, never a verified person.
  */
final case class AuthorMentionNode(
    mentionId: AuthorMentionId,
    workId: WorkId,
    position: Int,
    name: String,
    normalizedName: String,
    unresolvedReason: UnresolvedReason,
    provenance: Provenance
)

object AuthorMentionNode:
  given rw: ScholarJson.ReadWriter[AuthorMentionNode] = ScholarJson.macroRW

  def validate(n: AuthorMentionNode): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if n.mentionId.workId != n.workId || n.mentionId.position != n.position then
      b += Checks.invariant("mentionId", "mentionId must be mention:<workId>#<position>")
    if n.name.isBlank then b += Checks.invariant("name", "blank")
    else if n.normalizedName != Normalize.name(n.name) then
      b += Checks.invariant("normalizedName", "normalizedName != Normalize.name(name)")
    b ++= Checks.provenance(n.provenance)
    b.result()

  given codec: RecordCodec[AuthorMentionNode] =
    RecordCodec(SchemaVersion.AuthorMentionNode, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[AuthorMentionNode](SchemaVersion.AuthorMentionNode)

/** AUTHORED edge (directed: author node -> work), one per (author node, work), scalar columns only.
  *
  *   - `fromId` is the ResearcherId iff `resolution == RESOLVED`, else the AuthorMentionId;
  *   - `primaryMentionId`: the code-point-smallest mention behind the edge; `mentionCount`: the
  *     work's mentions that resolve to `fromId` (always 1 when UNRESOLVED); the full list is the
  *     [[MentionResolution]] table filtered by (researcherId, workId);
  *   - identity fields are copied from the researcher (RESOLVED only);
  *   - `matchDecisionCount`: JOINED rows of [[MentionDecisionLink]] for those mentions.
  */
final case class AuthoredEdge(
    edgeId: AuthoredEdgeId,
    fromId: StableRef,
    workId: WorkId,
    primaryMentionId: AuthorMentionId,
    mentionCount: Int,
    resolution: MentionResolutionStatus,
    identityStatus: Option[MatchOutcome] = None,
    identityConfidence: Option[Double] = None,
    year: Option[Int] = None,
    matchDecisionCount: Long,
    policyVersion: String,
    provenance: Provenance
)

object AuthoredEdge:
  given rw: ScholarJson.ReadWriter[AuthoredEdge] = ScholarJson.macroRW

  def validate(e: AuthoredEdge): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val label = Checks.label("policyVersion", e.policyVersion)
    b ++= label
    if label.isEmpty && AuthoredEdgeId.of(e.fromId, e.workId, e.policyVersion) != e.edgeId then
      b += Checks.reject(
        scholarchain.core.validation.FindingCode.MALFORMED_STABLE_ID,
        "edgeId",
        "edgeId != formula"
      )
    if e.primaryMentionId.workId != e.workId then
      b += Checks.invariant("primaryMentionId", "must be a mention of workId")
    b ++= AnalyticsChecks.positive("mentionCount", e.mentionCount.toLong)
    b ++= Checks.nonNegative("matchDecisionCount", e.matchDecisionCount)
    e.resolution match
      case MentionResolutionStatus.RESOLVED =>
        if ResearcherId.parse(e.fromId.value).isLeft then
          b += Checks.invariant("fromId", "a RESOLVED edge starts at a ResearcherId")
        if e.identityStatus.isEmpty || e.identityConfidence.isEmpty then
          b += Checks.invariant("identityStatus", "RESOLVED needs identity fields")
        e.identityConfidence.foreach(c => b ++= Checks.confidence("identityConfidence", c))
        if e.identityStatus.contains(MatchOutcome.REJECTED) then
          b += Checks.invariant("identityStatus", "a REJECTED identity resolves nothing")
      case MentionResolutionStatus.UNRESOLVED =>
        if e.fromId.value != e.primaryMentionId.value then
          b += Checks.invariant("fromId", "an UNRESOLVED edge starts at its mention")
        if e.mentionCount != 1 then
          b += Checks.invariant("mentionCount", "an UNRESOLVED edge has exactly one mention")
        if e.matchDecisionCount != 0 then
          b += Checks.invariant("matchDecisionCount", "an UNRESOLVED edge has no JOINED link")
        if e.identityStatus.nonEmpty || e.identityConfidence.nonEmpty then
          b += Checks.invariant("identityStatus", "UNRESOLVED carries no identity fields")
    b ++= Checks.provenance(e.provenance)
    b.result()

  given codec: RecordCodec[AuthoredEdge] = RecordCodec(SchemaVersion.AuthoredEdge, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[AuthoredEdge](SchemaVersion.AuthoredEdge)
