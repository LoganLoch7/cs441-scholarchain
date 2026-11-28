package scholarchain.core.model

import scholarchain.core.enums.{AffiliationEvidenceBasis, AffiliationOutcome}
import scholarchain.core.enums.RawAffiliationExclusion
import scholarchain.core.enums.{AffiliationTargetStatus, CounterpartOutcome, DecisionLinkRole}
import scholarchain.core.enums.{IdentifierScheme, MatchOutcome, SourceRefKind, SourceType}
import scholarchain.core.id.{AuthorMentionId, AuthorshipAffiliationId, CodePointOrder}
import scholarchain.core.id.{MatchDecisionId, OpenAlexId, OpenAlexKind, ReferenceEntityIds}
import scholarchain.core.id.{RefTarget, ResearcherId, RunId, SourceRecordId, SourceRefMembershipId}
import scholarchain.core.id.{SourceRefs, StableRef, UpstreamInstitutionIds, WorkId, WorkLinkId}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.{ColumnSchema, SchemaVersion}
import scholarchain.core.validation.{FindingCode, ValidationFinding}

// SPEC-P6-UPSTREAM-LINKS (modules/core/SPEC-P6-UPSTREAM-LINKS.md; Phase 6, HA8).
// Additive contracts: work-link-v1, source-ref-membership-v1, authorship-affiliation-v1, the
// counterpart lookup over memberships and the producers' outcome categories. No existing record,
// codec, golden or stable-ID formula changes.

/** Shared checks of the upstream link records. */
private[model] object UpstreamChecks:
  private val PathLabel = "[A-Z][A-Z0-9_]{0,63}".r

  def pathLabel(field: String, s: String): Vector[ValidationFinding] =
    if PathLabel.matches(s) then Vector.empty
    else Vector(Checks.invariant(field, s"'$s' is not an upper-case path label [A-Z][A-Z0-9_]*"))

  /** A record derived from an entity-resolution run: SCHOLARCHAIN provenance whose input runs
    * include `erRunId` and whose `supportRef` is exactly the supporting decision.
    */
  def derivedFromEr(
      p: Provenance,
      erRunId: RunId,
      decision: MatchDecisionId,
      decisionField: String
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if p.sourceType != SourceType.SCHOLARCHAIN then
      b += Checks.invariant("provenance.sourceType", "an upstream link is pipeline-derived")
    if !p.inputRunIds.contains(erRunId) then
      b += Checks.invariant("provenance.inputRunIds", "must include erRunId")
    if p.supportRef != Some(decision.value) then
      b += Checks.invariant("provenance.supportRef", s"must equal $decisionField")
    b ++= Checks.provenance(p)
    b.result()

  def notRejected(field: String, s: MatchOutcome): Vector[ValidationFinding] =
    if s == MatchOutcome.REJECTED then
      Vector(Checks.invariant(field, "a REJECTED identity links nothing"))
    else Vector.empty

  /** The other endpoint of a decision that names `ref`, or None when `ref` is not an endpoint. */
  def otherEndpoint(d: MatchDecision, ref: String): Option[StableRef] =
    if d.sourceId.value == ref then Some(d.targetId)
    else if d.targetId.value == ref then Some(d.sourceId)
    else None

  def duplicates[A, K](rows: Iterable[A])(key: A => K): Vector[K] =
    rows.groupBy(key).collect { case (k, vs) if vs.size > 1 => k }.toVector

/** work-link-v1: one canonical DBLP work linked to one OpenAlex or Crossref source work.
  *
  *   - `linkedRef` is the source work's SourceRecordId (`openalex:W...` or `crossref:<DOI>`);
  *     `linkedSource` its SourceType (OPENALEX or CROSSREF).
  *   - `matchDecisionId` (REQUIRED) is the applied ACCEPTED work match decision that joined
  *     `linkedRef` to the work's cluster; `decision` is always ACCEPTED and `decisionConfidence` is
  *     the decision's confidence. `provenance.supportRef` equals it.
  *   - `matchPath` is a core-safe upper-case label of the decision path as the producer reports it
  *     (for example `EXACT_ID`); core does not interpret it. `identifierScheme` names the
  *     identifier that supported an identifier match (for example DOI), when there was one.
  *   - `clusterIdentityStatus` / `clusterIdentityConfidence` are copied unchanged from the work
  *     cluster (never REJECTED; a CONFLICT or UNRESOLVED cluster keeps its status).
  *   - `erRunId` is the entity-resolution work run that made the decision; it is in
  *     `provenance.inputRunIds`. `provenance.runId` is the producing (projection) run.
  *
  * Invariants (table-wide, [[WorkLink.checkTable]]): `linkId` unique, (workId, linkedRef) unique,
  * each `linkedRef` at most once across the table, no self row. `linkId` is run-independent
  * ([[WorkLinkId]]).
  */
final case class WorkLink(
    linkId: WorkLinkId,
    workId: WorkId,
    linkedRef: SourceRecordId,
    linkedSource: SourceType,
    matchDecisionId: MatchDecisionId,
    decision: MatchOutcome,
    decisionConfidence: Double,
    matchPath: String,
    identifierScheme: Option[IdentifierScheme] = None,
    clusterIdentityStatus: MatchOutcome,
    clusterIdentityConfidence: Double,
    policyVersion: String,
    erRunId: RunId,
    provenance: Provenance
)

object WorkLink:
  given rw: ScholarJson.ReadWriter[WorkLink] = ScholarJson.macroRW

  val LinkedSources: Set[SourceType] = Set(SourceType.OPENALEX, SourceType.CROSSREF)

  def validate(l: WorkLink): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val label = Checks.label("policyVersion", l.policyVersion)
    b ++= label
    if label.isEmpty && WorkLinkId.of(l.workId, l.linkedRef, l.policyVersion) != l.linkId then
      b += Checks.reject(FindingCode.MALFORMED_STABLE_ID, "linkId", "linkId != formula")
    if !LinkedSources(l.linkedSource) then
      b += Checks.invariant("linkedSource", "must be OPENALEX or CROSSREF")
    if l.linkedRef.namespace != l.linkedSource.namespace then
      b += Checks.invariant("linkedRef", "namespace must match linkedSource")
    if l.linkedRef.value == l.workId.value then
      b += Checks.invariant("linkedRef", "a work cannot link to itself")
    if l.decision != MatchOutcome.ACCEPTED then
      b += Checks.invariant("decision", "a work link is supported by an ACCEPTED decision only")
    b ++= Checks.confidence("decisionConfidence", l.decisionConfidence)
    b ++= UpstreamChecks.pathLabel("matchPath", l.matchPath)
    b ++= UpstreamChecks.notRejected("clusterIdentityStatus", l.clusterIdentityStatus)
    b ++= Checks.confidence("clusterIdentityConfidence", l.clusterIdentityConfidence)
    b ++= UpstreamChecks.derivedFromEr(
      l.provenance,
      l.erRunId,
      l.matchDecisionId,
      "matchDecisionId"
    )
    b.result()

  /** Table invariants of a set of links (pure oracle; producers enforce them distributedly). */
  def checkTable(links: Iterable[WorkLink]): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    UpstreamChecks
      .duplicates(links)(_.linkId.value)
      .sorted
      .foreach(k => b += Checks.invariant("linkId", s"duplicate linkId $k"))
    UpstreamChecks
      .duplicates(links)(l => (l.workId.value, l.linkedRef.value))
      .sorted
      .foreach((w, r) => b += Checks.invariant("linkedRef", s"duplicate ($w, $r)"))
    links
      .groupBy(_.linkedRef.value)
      .collect { case (r, ls) if ls.map(_.workId.value).toSet.size > 1 => r }
      .toVector
      .sorted
      .foreach(r => b += Checks.invariant("linkedRef", s"$r is linked to more than one work"))
    b.result()

  /** Checks a link against its supporting decision: same ID, ACCEPTED, `linkedRef` is an endpoint,
    * the other endpoint is in the same work cluster (`clusterMembers`: the workId and the cluster's
    * member refs), and confidence, policy and run agree.
    */
  def checkDecision(
      l: WorkLink,
      d: MatchDecision,
      clusterMembers: Set[String]
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if d.decisionId != l.matchDecisionId then
      b += Checks.invariant("matchDecisionId", "is not the given decision")
    if d.decision != MatchOutcome.ACCEPTED then
      b += Checks.invariant("matchDecisionId", s"the decision is ${d.decision}, not ACCEPTED")
    UpstreamChecks.otherEndpoint(d, l.linkedRef.value) match
      case None    => b += Checks.invariant("linkedRef", "is not an endpoint of the decision")
      case Some(o) =>
        if !clusterMembers(o.value) then
          b += Checks.invariant(
            "matchDecisionId",
            "the other endpoint is not in the work's cluster"
          )
    if d.confidence != l.decisionConfidence then
      b += Checks.invariant("decisionConfidence", "differs from the decision's confidence")
    if d.policyVersion != l.policyVersion then
      b += Checks.invariant("policyVersion", "differs from the decision's policyVersion")
    if d.runId != l.erRunId then b += Checks.invariant("erRunId", "differs from the decision's run")
    b.result()

  given codec: RecordCodec[WorkLink] = RecordCodec(SchemaVersion.WorkLink, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[WorkLink](SchemaVersion.WorkLink)

/** source-ref-membership-v1: one non-DBLP reference that is an ACTUAL member of one researcher's
  * cluster.
  *
  *   - `ref`: `source-author:<openalex|crossref SourceRecordId>#<position>` (refKind SOURCE_AUTHOR,
  *     `sourceRecordId` the source work, `position` present) or `orcid-record:<iD>` (refKind
  *     SOURCE_PERSON, `sourceRecordId` = `orcid:<iD>`, no position).
  *   - `joinedBy` (REQUIRED): the ACCEPTED decision that APPLIED this member to this cluster. An
  *     ACCEPTED pair decision alone never establishes membership: rows come only from the
  *     clustering's actual membership output, and the other endpoint of `joinedBy` belongs to the
  *     same researcher ([[SourceRefMembership.checkJoinedBy]]). `provenance.supportRef` equals it.
  *   - `researcherIdentityStatus` / `researcherIdentityConfidence`: copied unchanged from the
  *     canonical researcher. CONFLICT researchers are included with their status; they are never
  *     merged or promoted.
  *
  * Invariants ([[SourceRefMembership.checkTable]]): each `ref` belongs to at most one researcher
  * (at most one row per ref), `membershipId` unique, and one researcher's rows agree on its
  * identity status and confidence.
  */
final case class SourceRefMembership(
    membershipId: SourceRefMembershipId,
    researcherId: ResearcherId,
    ref: StableRef,
    refKind: SourceRefKind,
    sourceRecordId: SourceRecordId,
    position: Option[Int] = None,
    joinedBy: MatchDecisionId,
    researcherIdentityStatus: MatchOutcome,
    researcherIdentityConfidence: Double,
    policyVersion: String,
    erRunId: RunId,
    provenance: Provenance
)

object SourceRefMembership:
  given rw: ScholarJson.ReadWriter[SourceRefMembership] = ScholarJson.macroRW

  def validate(m: SourceRefMembership): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val label = Checks.label("policyVersion", m.policyVersion)
    b ++= label
    if label.isEmpty &&
      SourceRefMembershipId.of(m.researcherId, m.ref, m.policyVersion) != m.membershipId
    then
      b += Checks.reject(FindingCode.MALFORMED_STABLE_ID, "membershipId", "membershipId != formula")
    SourceRefs.classify(m.ref) match
      case Some(RefTarget.SourceAuthor(work, position)) =>
        if m.refKind != SourceRefKind.SOURCE_AUTHOR then
          b += Checks.invariant("refKind", "a source-author ref is SOURCE_AUTHOR")
        if m.sourceRecordId != work then
          b += Checks.invariant("sourceRecordId", "must be the ref's source work")
        if m.position != Some(position) then
          b += Checks.invariant("position", "must be the ref's author position")
      case Some(RefTarget.Person(orcid)) =>
        if m.refKind != SourceRefKind.SOURCE_PERSON then
          b += Checks.invariant("refKind", "an orcid-record ref is SOURCE_PERSON")
        if m.sourceRecordId.value != s"${SourceType.ORCID.namespace}:$orcid" then
          b += Checks.invariant("sourceRecordId", "must be orcid:<iD> of the ref")
        if m.position.nonEmpty then
          b += Checks.invariant("position", "an ORCID person record has no position")
      case _ =>
        b += Checks.invariant(
          "ref",
          "must be source-author:<openalex|crossref record>#<position> or orcid-record:<iD>"
        )
    b ++= UpstreamChecks.notRejected("researcherIdentityStatus", m.researcherIdentityStatus)
    b ++= Checks.confidence("researcherIdentityConfidence", m.researcherIdentityConfidence)
    b ++= UpstreamChecks.derivedFromEr(m.provenance, m.erRunId, m.joinedBy, "joinedBy")
    b.result()

  /** Table invariants (pure oracle; producers enforce them distributedly). */
  def checkTable(rows: Iterable[SourceRefMembership]): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    UpstreamChecks
      .duplicates(rows)(_.membershipId.value)
      .sorted
      .foreach(k => b += Checks.invariant("membershipId", s"duplicate membershipId $k"))
    rows
      .groupBy(_.ref.value)
      .collect { case (r, ms) if ms.size > 1 => r }
      .toVector
      .sorted
      .foreach(r => b += Checks.invariant("ref", s"$r belongs to more than one row"))
    rows
      .groupBy(_.researcherId.value)
      .collect {
        case (r, ms)
            if ms
              .map(m => (m.researcherIdentityStatus, m.researcherIdentityConfidence))
              .toSet
              .size > 1 =>
          r
      }
      .toVector
      .sorted
      .foreach(r =>
        b += Checks.invariant("researcherIdentityStatus", s"$r has inconsistent identity fields")
      )
    b.result()

  /** Checks that `joinedBy` is the decision that applied the member to THIS cluster: same ID,
    * ACCEPTED, `ref` is an endpoint, and the other endpoint belongs to the same researcher by
    * `owner` (a DBLP mention through canonical-researcher-v1 `memberMentionIds`, another source
    * reference through its membership). Run and policy agree with the decision.
    */
  def checkJoinedBy(
      m: SourceRefMembership,
      d: MatchDecision,
      owner: StableRef => Option[ResearcherId]
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if d.decisionId != m.joinedBy then
      b += Checks.invariant("joinedBy", "is not the given decision")
    if d.decision != MatchOutcome.ACCEPTED then
      b += Checks.invariant("joinedBy", s"the decision is ${d.decision}, not ACCEPTED")
    UpstreamChecks.otherEndpoint(d, m.ref.value) match
      case None => b += Checks.invariant("joinedBy", "the ref is not an endpoint of the decision")
      case Some(o) =>
        if owner(o) != Some(m.researcherId) then
          b += Checks.invariant(
            "joinedBy",
            "the decision's other endpoint is not a member of the same researcher"
          )
    if d.policyVersion != m.policyVersion then
      b += Checks.invariant("policyVersion", "differs from the decision's policyVersion")
    if d.runId != m.erRunId then b += Checks.invariant("erRunId", "differs from the decision's run")
    b.result()

  given codec: RecordCodec[SourceRefMembership] =
    RecordCodec(SchemaVersion.SourceRefMembership, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[SourceRefMembership](SchemaVersion.SourceRefMembership)

/** The documented counterpart rule of mention-decision-link-v1 once source-ref-membership-v1 exists
  * (SPEC-P6-UPSTREAM-LINKS section 4). It builds the lookup passed to
  * [[MentionDecisionLink.resolveCounterpart]] and maps the role to the reported
  * [[CounterpartOutcome]].
  */
object CounterpartLookup:
  /** The actual-membership lookup:
    *   - a DBLP mention: its unique canonical researcher (`mentionOwner`, RESOLVED mentions only);
    *   - a source-author or orcid-record reference: its source-ref-membership-v1 researcher
    *     (`membershipOwner`); never the identifier prefix, never an ACCEPTED pair decision;
    *   - a ResearcherId: itself, when it is an issued researcher (`issued`);
    *   - anything else: None (NotResolvableInCore).
    */
  def of(
      mentionOwner: AuthorMentionId => Option[ResearcherId],
      membershipOwner: StableRef => Option[ResearcherId],
      issued: ResearcherId => Boolean
  ): StableRef => Option[ResearcherId] =
    ref =>
      SourceRefs.classify(ref) match
        case Some(RefTarget.Mention(m))                                     => mentionOwner(m)
        case Some(RefTarget.SourceAuthor(_, _)) | Some(RefTarget.Person(_)) => membershipOwner(ref)
        case _ => ResearcherId.parse(ref.value).toOption.filter(issued)

  /** ref -> researcher of a membership table; Left when a ref has more than one row. */
  def membershipIndex(
      rows: Iterable[SourceRefMembership]
  ): Either[String, Map[String, ResearcherId]] =
    val byRef = rows.groupBy(_.ref.value)
    byRef.collectFirst { case (r, ms) if ms.size > 1 => r } match
      case Some(r) => Left(s"$r belongs to more than one membership row")
      case None    => Right(byRef.view.mapValues(_.head.researcherId).toMap)

  /** The reported outcome of one decision for a RESOLVED mention of `mentionResearcher`. */
  def outcome(
      decision: MatchOutcome,
      mentionResearcher: ResearcherId,
      counterpart: MentionDecisionLink.CounterpartResolution
  ): CounterpartOutcome =
    MentionDecisionLink.roleFor(decision, mentionResearcher, counterpart) match
      case Left(_)                                   => CounterpartOutcome.INVALID_COUNTERPART
      case Right(Some(DecisionLinkRole.JOINED))      => CounterpartOutcome.JOINED
      case Right(Some(DecisionLinkRole.CONFLICTING)) => CounterpartOutcome.CONFLICTING
      case Right(Some(DecisionLinkRole.ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE)) =>
        CounterpartOutcome.ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE
      case Right(None) =>
        if decision == MatchOutcome.ACCEPTED then CounterpartOutcome.NOT_JOINED_DIFFERENT_RESEARCHER
        else CounterpartOutcome.NOT_LINKED_OTHER_DECISION

/** authorship-affiliation-v1: one affiliation printed for one source authorship of one canonical
  * work.
  *
  * It states that an OpenAlex or Crossref source work lists, for author position `position`, the
  * affiliation `institutionId` (or the raw string). It is per publication evidence. It is NOT an
  * ORCID employment, NOT an AFFILIATED_WITH edge, and does NOT imply current (or any other period
  * of) employment; it carries no dates.
  *
  *   - Work: `workId` (canonical DBLP work) and `workLinkId`, the work-link-v1 row that ties the
  *     source work `sourceWorkId` to it (its cluster status must be ACCEPTED).
  *   - Source authorship: `sourceAuthorRef` = `source-author:<sourceWorkId>#<position>`.
  *   - Researcher: `researcherId`, `researcherIdentityStatus` and `membershipId` are present
  *     together, only when the authorship ref has a source-ref-membership-v1 row; otherwise all
  *     absent (never inferred from names or positions).
  *   - Target: MATCHED_BY_IDENTIFIER with `institutionId` and `institutionScheme` (ROR:
  *     `institution:ror:<ROR>`, OPENALEX: `institution:openalex:<I ID>`), derived from identifiers
  *     only ([[AuthorshipAffiliation.targetsFor]]); or UNMATCHED_RAW_STRING_ONLY with
  *     `rawAffiliationIndex` (1-based in the source's raw strings) and `rawAffiliation` as given.
  *     Raw strings are reported, never name-matched; strings failing the `rawAffiliation` rule
  *     ([[AuthorshipAffiliation.rawAffiliationFindings]]) yield no row and are reported as
  *     excluded.
  *   - `evidenceBasis`: OPENALEX_AUTHORSHIP or CROSSREF_AUTHORSHIP, matching `sourceWorkId`.
  */
final case class AuthorshipAffiliation(
    affiliationId: AuthorshipAffiliationId,
    workId: WorkId,
    workLinkId: WorkLinkId,
    sourceWorkId: SourceRecordId,
    sourceAuthorRef: StableRef,
    position: Int,
    researcherId: Option[ResearcherId] = None,
    researcherIdentityStatus: Option[MatchOutcome] = None,
    membershipId: Option[SourceRefMembershipId] = None,
    targetStatus: AffiliationTargetStatus,
    institutionId: Option[StableRef] = None,
    institutionScheme: Option[IdentifierScheme] = None,
    rawAffiliationIndex: Option[Int] = None,
    rawAffiliation: Option[String] = None,
    evidenceBasis: AffiliationEvidenceBasis,
    policyVersion: String,
    provenance: Provenance
)

object AuthorshipAffiliation:
  given rw: ScholarJson.ReadWriter[AuthorshipAffiliation] = ScholarJson.macroRW

  val MaxRawAffiliationLength = 2048
  val TargetSchemes: Set[IdentifierScheme] = Set(IdentifierScheme.ROR, IdentifierScheme.OPENALEX)

  /** One affiliation target of a source authorship. */
  enum Target:
    case Identified(institutionId: StableRef, scheme: IdentifierScheme)
    case RawOnly(index: Int, raw: String)

    def key: String = this match
      case Identified(id, _) => id.value
      case RawOnly(i, _)     => AuthorshipAffiliationId.rawTargetKey(i)

  /** One raw affiliation string that was a candidate (no identifier target) but fails the
    * `rawAffiliation` record rule ([[rawAffiliationFindings]]), so it yields no row.
    *
    * @param sourceIndex
    *   1-based index of the string in the source's raw strings (the same numbering as
    *   `rawAffiliationIndex`)
    * @param reasons
    *   diagnostic reasons ([[rawAffiliationExclusions]]); never empty, in enum order
    */
  final case class ExcludedRawAffiliation(
      sourceIndex: Int,
      reasons: Vector[RawAffiliationExclusion]
  )

  /** Targets of one authorship, its outcome, the institution identifiers that were skipped because
    * they were not normalized or not institution identifiers, and the candidate raw strings that
    * were excluded because they fail the `rawAffiliation` rule (all reported by the producer).
    * `excludedRawAffiliations` is non-empty only when raw strings were candidates (no identifier
    * target), in source order.
    */
  final case class Targets(
      outcome: AffiliationOutcome,
      targets: Vector[Target],
      skippedIdentifiers: Int,
      excludedRawAffiliations: Vector[ExcludedRawAffiliation] = Vector.empty
  )

  /** The `rawAffiliation` record rule of authorship-affiliation-v1, as findings for one string:
    * rejected when blank (`String.isBlank`), longer than [[MaxRawAffiliationLength]] UTF-16 code
    * units (`String.length`), or containing any `Char.isControl` character
    * (`Character.isISOControl`: U+0000-U+001F and U+007F-U+009F). [[validate]] applies exactly this
    * function to `rawAffiliation`, and [[targetsFor]] selects a raw string exactly when it yields
    * no rejecting finding, so selection and validation cannot drift.
    */
  def rawAffiliationFindings(s: String): Vector[ValidationFinding] =
    AnalyticsChecks.bounded("rawAffiliation", s, MaxRawAffiliationLength)

  /** True when `s` may be emitted as `rawAffiliation` (no rejecting [[rawAffiliationFindings]]). */
  def isValidRawAffiliation(s: String): Boolean =
    !rawAffiliationFindings(s).exists(_.rejects)

  /** Diagnostic reasons why `s` is not a valid `rawAffiliation`; empty exactly when
    * [[isValidRawAffiliation]] holds. The decision is [[rawAffiliationFindings]] alone; the reasons
    * only explain it. Fail-closed: a rejected string that matches none of BLANK, TOO_LONG and
    * CONTROL_CHARACTER gets UNCLASSIFIED, so an excluded string always has at least one reason.
    * Several reasons can apply to one string (for example "\r\n" is BLANK and CONTROL_CHARACTER).
    */
  def rawAffiliationExclusions(s: String): Vector[RawAffiliationExclusion] =
    if isValidRawAffiliation(s) then Vector.empty
    else
      val reasons = Vector(
        Option.when(s.isBlank)(RawAffiliationExclusion.BLANK),
        Option.when(s.length > MaxRawAffiliationLength)(RawAffiliationExclusion.TOO_LONG),
        Option.when(s.exists(_.isControl))(RawAffiliationExclusion.CONTROL_CHARACTER)
      ).flatten
      if reasons.isEmpty then Vector(RawAffiliationExclusion.UNCLASSIFIED) else reasons

  /** The institution ID of a ROR or OpenAlex institution identifier value, if valid. */
  def institutionIdFor(scheme: IdentifierScheme, normalized: String): Option[StableRef] =
    scheme match
      case IdentifierScheme.ROR      => ReferenceEntityIds.rorInstitution(normalized).toOption
      case IdentifierScheme.OPENALEX =>
        UpstreamInstitutionIds.openAlexInstitution(normalized).toOption
      case _ => None

  /** Identifier-only target rule (no name matching):
    *   1. each OPENALEX institution identifier with a valid normalized short ID `I...`: target
    *      `institution:ror:<r>` (scheme ROR) when `rorOfOpenAlex(I)` gives a valid normalized ROR
    *      `r` (the source's institution record for that ID), else `institution:openalex:<I>`;
    *   2. each ROR identifier with a valid normalized value `r`: `institution:ror:<r>`;
    *   3. other or unnormalized identifiers are skipped (counted);
    *   4. targets are distinct by institutionId, in code-point order -> MATCHED_BY_IDENTIFIER;
    *   5. no target: each raw affiliation string is a candidate. A candidate passing
    *      [[rawAffiliationFindings]] (no rejecting finding) is a target `RawOnly(i, s)` with its
    *      ORIGINAL 1-based index `i` in the source list and the string exactly as given (no
    *      trimming, replacement or renumbering; gaps are allowed). Every other candidate is
    *      excluded with its [[rawAffiliationExclusions]] (blank strings included, reason BLANK).
    *      Outcome: at least one target -> UNMATCHED_RAW_STRING_ONLY; no target but at least one
    *      non-blank string -> ONLY_INVALID_RAW_STRINGS; no non-blank string -> NO_AFFILIATION_DATA.
    *
    * When identifier targets exist, the raw strings are not candidates (none is emitted, excluded
    * or counted): pairing a string with an identifier would need name matching.
    */
  def targetsFor(author: SourceAuthor, rorOfOpenAlex: String => Option[String]): Targets =
    var skipped = 0
    val identified = author.affiliations.flatMap { e =>
      val t = (e.scheme, e.normalized) match
        case (IdentifierScheme.OPENALEX, Some(short))
            if OpenAlexId.kindOf(short).contains(OpenAlexKind.INSTITUTION) =>
          rorOfOpenAlex(short)
            .flatMap(r => institutionIdFor(IdentifierScheme.ROR, r))
            .map(Target.Identified(_, IdentifierScheme.ROR))
            .orElse(
              institutionIdFor(IdentifierScheme.OPENALEX, short)
                .map(Target.Identified(_, IdentifierScheme.OPENALEX))
            )
        case (IdentifierScheme.ROR, Some(r)) =>
          institutionIdFor(IdentifierScheme.ROR, r).map(Target.Identified(_, IdentifierScheme.ROR))
        case _ => None
      if t.isEmpty then skipped += 1
      t
    }
    val distinct =
      identified.distinctBy(_.key).sortBy(_.key)(using CodePointOrder.ordering)
    if distinct.nonEmpty then Targets(AffiliationOutcome.MATCHED_BY_IDENTIFIER, distinct, skipped)
    else
      val indexed = author.rawAffiliations.zipWithIndex.map((s, i) => (s, i + 1))
      val raw = indexed.collect {
        case (s, i) if isValidRawAffiliation(s) => Target.RawOnly(i, s)
      }
      val excluded = indexed.collect {
        case (s, i) if !isValidRawAffiliation(s) =>
          ExcludedRawAffiliation(i, rawAffiliationExclusions(s))
      }
      val outcome =
        if raw.nonEmpty then AffiliationOutcome.UNMATCHED_RAW_STRING_ONLY
        else if author.rawAffiliations.exists(s => !s.isBlank) then
          AffiliationOutcome.ONLY_INVALID_RAW_STRINGS
        else AffiliationOutcome.NO_AFFILIATION_DATA
      Targets(outcome, raw, skipped, excluded)

  /** Builds one row for a target of the authorship at `position` of the linked source work. */
  def build(
      link: WorkLink,
      position: Int,
      membership: Option[SourceRefMembership],
      target: Target,
      policyVersion: String,
      provenance: Provenance
  ): Either[String, AuthorshipAffiliation] =
    for
      basis <- AffiliationEvidenceBasis
        .forSource(link.linkedSource)
        .toRight(s"no authorship basis for ${link.linkedSource}")
      authorRef <- SourceRefs.author(link.linkedRef, position)
    yield
      val base = AuthorshipAffiliation(
        affiliationId =
          AuthorshipAffiliationId.of(link.workId, authorRef, target.key, policyVersion),
        workId = link.workId,
        workLinkId = link.linkId,
        sourceWorkId = link.linkedRef,
        sourceAuthorRef = authorRef,
        position = position,
        researcherId = membership.map(_.researcherId),
        researcherIdentityStatus = membership.map(_.researcherIdentityStatus),
        membershipId = membership.map(_.membershipId),
        targetStatus = AffiliationTargetStatus.MATCHED_BY_IDENTIFIER,
        evidenceBasis = basis,
        policyVersion = policyVersion,
        provenance = provenance
      )
      target match
        case Target.Identified(id, scheme) =>
          base.copy(institutionId = Some(id), institutionScheme = Some(scheme))
        case Target.RawOnly(i, raw) =>
          base.copy(
            targetStatus = AffiliationTargetStatus.UNMATCHED_RAW_STRING_ONLY,
            rawAffiliationIndex = Some(i),
            rawAffiliation = Some(raw)
          )

  def validate(a: AuthorshipAffiliation): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val label = Checks.label("policyVersion", a.policyVersion)
    b ++= label
    if a.evidenceBasis.source.namespace != a.sourceWorkId.namespace then
      b += Checks.invariant("evidenceBasis", "must match the source of sourceWorkId")
    SourceRefs.author(a.sourceWorkId, a.position) match
      case Left(err)  => b += Checks.invariant("sourceWorkId", err)
      case Right(ref) =>
        if ref != a.sourceAuthorRef then
          b += Checks.invariant(
            "sourceAuthorRef",
            "must be source-author:<sourceWorkId>#<position>"
          )
    val researcherFields =
      Vector(a.researcherId.nonEmpty, a.researcherIdentityStatus.nonEmpty, a.membershipId.nonEmpty)
    if researcherFields.distinct.size > 1 then
      b += Checks.invariant(
        "researcherId",
        "researcherId, researcherIdentityStatus and membershipId are present together"
      )
    a.researcherIdentityStatus.foreach(s =>
      b ++= UpstreamChecks.notRejected("researcherIdentityStatus", s)
    )
    a.targetStatus match
      case AffiliationTargetStatus.MATCHED_BY_IDENTIFIER =>
        (a.institutionId, a.institutionScheme) match
          case (Some(id), Some(scheme)) =>
            val prefix = scheme match
              case IdentifierScheme.ROR      => UpstreamInstitutionIds.RorPrefix
              case IdentifierScheme.OPENALEX => UpstreamInstitutionIds.OpenAlexPrefix
              case _                         => ""
            val ok = prefix.nonEmpty && id.value.startsWith(prefix) &&
              institutionIdFor(scheme, id.value.substring(prefix.length)).contains(id)
            if !ok then
              b += Checks.invariant(
                "institutionId",
                "must be institution:ror:<ROR> (ROR) or institution:openalex:<I ID> (OPENALEX)"
              )
          case _ =>
            b += Checks.invariant(
              "institutionId",
              "MATCHED_BY_IDENTIFIER needs institutionId and scheme"
            )
        if a.rawAffiliationIndex.nonEmpty || a.rawAffiliation.nonEmpty then
          b += Checks.invariant("rawAffiliation", "only for UNMATCHED_RAW_STRING_ONLY")
      case AffiliationTargetStatus.UNMATCHED_RAW_STRING_ONLY =>
        if a.institutionId.nonEmpty || a.institutionScheme.nonEmpty then
          b += Checks.invariant("institutionId", "an unmatched raw string names no institution")
        a.rawAffiliationIndex match
          case Some(i) if i >= 1 => ()
          case _ => b += Checks.invariant("rawAffiliationIndex", "must be present and >= 1")
        a.rawAffiliation match
          case Some(s) => b ++= rawAffiliationFindings(s)
          case None => b += Checks.invariant("rawAffiliation", "UNMATCHED_RAW_STRING_ONLY needs it")
    val targetKey = a.targetStatus match
      case AffiliationTargetStatus.MATCHED_BY_IDENTIFIER     => a.institutionId.map(_.value)
      case AffiliationTargetStatus.UNMATCHED_RAW_STRING_ONLY =>
        a.rawAffiliationIndex.map(AuthorshipAffiliationId.rawTargetKey)
    targetKey.foreach { k =>
      if label.isEmpty &&
        AuthorshipAffiliationId.of(a.workId, a.sourceAuthorRef, k, a.policyVersion) !=
          a.affiliationId
      then
        b += Checks.reject(
          FindingCode.MALFORMED_STABLE_ID,
          "affiliationId",
          "affiliationId != formula"
        )
    }
    if a.provenance.sourceType != SourceType.SCHOLARCHAIN then
      b += Checks.invariant(
        "provenance.sourceType",
        "an authorship affiliation is pipeline-derived"
      )
    b ++= Checks.provenance(a.provenance)
    b.result()

  /** Table invariants: `affiliationId` unique (so (sourceAuthorRef, target) is unique). */
  def checkTable(rows: Iterable[AuthorshipAffiliation]): Vector[ValidationFinding] =
    UpstreamChecks
      .duplicates(rows)(_.affiliationId.value)
      .sorted
      .map(k => Checks.invariant("affiliationId", s"duplicate affiliationId $k"))

  given codec: RecordCodec[AuthorshipAffiliation] =
    RecordCodec(SchemaVersion.AuthorshipAffiliation, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[AuthorshipAffiliation](SchemaVersion.AuthorshipAffiliation)

/** Output schema versions of the entity-resolution projection run (producer of work-link-v1 and
  * source-ref-membership-v1).
  */
object UpstreamSchemas:
  val ErProjectionOutputSchemaVersions: Vector[SchemaVersion] =
    Vector(SchemaVersion.WorkLink, SchemaVersion.SourceRefMembership)
