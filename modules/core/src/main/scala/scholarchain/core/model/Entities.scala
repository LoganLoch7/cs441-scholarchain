package scholarchain.core.model

import scholarchain.core.enums.{IdentifierScheme, IdentityLinkType, MatchOutcome}
import scholarchain.core.id.{AuthorMentionId, IdentityLinkId, MatchDecisionId, ResearcherId}
import scholarchain.core.id.{RunId, StableRef}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{FindingCode, Normalize, ValidationFinding}

/** A resolved researcher identity (README:1075, README:61). `identityConfidence` and
  * `identityStatus` carry the identity uncertainty; entity resolution decides them. Members are
  * listed directly or through `memberSupportRef` (a stable pointer) for very large clusters.
  */
final case class CanonicalResearcher(
    researcherId: ResearcherId,
    displayName: String,
    externalIds: Vector[ExternalIdentifier],
    memberMentionIds: Vector[AuthorMentionId],
    memberSupportRef: Option[String] = None,
    identityConfidence: Double,
    identityStatus: MatchOutcome,
    policyVersion: String,
    provenance: Provenance
)

object CanonicalResearcher:
  given rw: ScholarJson.ReadWriter[CanonicalResearcher] = ScholarJson.macroRW

  def validate(r: CanonicalResearcher): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= Checks.confidence("identityConfidence", r.identityConfidence)
    b ++= Checks.label("policyVersion", r.policyVersion)
    if r.displayName.isBlank then b += Checks.invariant("displayName", "blank")
    if r.memberMentionIds.isEmpty && r.memberSupportRef.isEmpty then
      b += Checks.invariant("memberMentionIds", "members or a memberSupportRef are required")
    if r.memberMentionIds.distinct.size != r.memberMentionIds.size then
      b += Checks.invariant("memberMentionIds", "duplicate members")
    if r.identityStatus == MatchOutcome.REJECTED then
      b += Checks.invariant("identityStatus", "a rejected identity is not a canonical researcher")
    if r.researcherId.value.startsWith("orcid:") then
      val orcid = r.researcherId.value.stripPrefix("orcid:")
      if !r.externalIds.exists(e =>
          e.scheme == IdentifierScheme.ORCID && e.normalized.contains(orcid)
        )
      then b += Checks.invariant("externalIds", "an ORCID-based ID must carry its ORCID evidence")
    r.externalIds.zipWithIndex.foreach((e, i) =>
      b ++= ExternalIdentifier.validate(e, s"externalIds[$i]")
    )
    b ++= Checks.provenance(r.provenance)
    b.result()

  given codec: RecordCodec[CanonicalResearcher] =
    RecordCodec(SchemaVersion.CanonicalResearcher, rw, validate)

/** An explicit, versioned identity link (human ruling). Later identity evidence never rewrites an
  * issued ResearcherId; it is recorded as a link from the issued ID to another identity or an
  * external identifier, citing the match decision that justified it.
  */
final case class IdentityLink(
    linkId: IdentityLinkId,
    fromId: ResearcherId,
    toId: StableRef,
    linkType: IdentityLinkType,
    policyVersion: String,
    matchDecisionId: MatchDecisionId,
    runId: RunId,
    provenance: Provenance
)

object IdentityLink:
  given rw: ScholarJson.ReadWriter[IdentityLink] = ScholarJson.macroRW

  def validate(l: IdentityLink): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val label = Checks.label("policyVersion", l.policyVersion)
    b ++= label
    if label.isEmpty &&
      IdentityLinkId.of(l.fromId, l.toId, l.linkType, l.policyVersion) != l.linkId
    then b += Checks.reject(FindingCode.MALFORMED_STABLE_ID, "linkId", "linkId != formula")
    if l.fromId.value == l.toId.value then b += Checks.invariant("toId", "a link to itself")
    if l.linkType == IdentityLinkType.SAME_AS && ResearcherId.parse(l.toId.value).isLeft then
      b += Checks.invariant("toId", "SAME_AS must link two researcher IDs")
    if l.provenance.runId != l.runId then
      b += Checks.invariant("runId", "must equal provenance.runId")
    b ++= Checks.provenance(l.provenance)
    b.result()

  given codec: RecordCodec[IdentityLink] = RecordCodec(SchemaVersion.IdentityLink, rw, validate)

/** Shared check for named reference entities: raw `name` kept, `normalizedName` derived. */
private[model] def namedEntity(
    name: String,
    normalizedName: String,
    externalIds: Vector[ExternalIdentifier],
    provenance: Provenance
): Vector[ValidationFinding] =
  val b = Vector.newBuilder[ValidationFinding]
  if name.isBlank then b += Checks.invariant("name", "blank")
  else if normalizedName != Normalize.name(name) then
    b += Checks.invariant("normalizedName", "normalizedName != Normalize.name(name)")
  externalIds.zipWithIndex.foreach((e, i) =>
    b ++= ExternalIdentifier.validate(e, s"externalIds[$i]")
  )
  b ++= Checks.provenance(provenance)
  b.result()

/** A publication venue (README:1075, README:647). */
final case class Venue(
    venueId: StableRef,
    name: String,
    normalizedName: String,
    externalIds: Vector[ExternalIdentifier],
    provenance: Provenance
)

object Venue:
  given rw: ScholarJson.ReadWriter[Venue] = ScholarJson.macroRW
  given codec: RecordCodec[Venue] = RecordCodec(
    SchemaVersion.Venue,
    rw,
    v => namedEntity(v.name, v.normalizedName, v.externalIds, v.provenance)
  )

/** An institution (README:1075, README:648); `countryCode` is optional source data. */
final case class Institution(
    institutionId: StableRef,
    name: String,
    normalizedName: String,
    countryCode: Option[String] = None,
    externalIds: Vector[ExternalIdentifier],
    provenance: Provenance
)

object Institution:
  given rw: ScholarJson.ReadWriter[Institution] = ScholarJson.macroRW
  given codec: RecordCodec[Institution] = RecordCodec(
    SchemaVersion.Institution,
    rw,
    i => namedEntity(i.name, i.normalizedName, i.externalIds, i.provenance)
  )

/** A research topic (README:1075, README:649). */
final case class Topic(
    topicId: StableRef,
    name: String,
    normalizedName: String,
    externalIds: Vector[ExternalIdentifier],
    provenance: Provenance
)

object Topic:
  given rw: ScholarJson.ReadWriter[Topic] = ScholarJson.macroRW
  given codec: RecordCodec[Topic] = RecordCodec(
    SchemaVersion.Topic,
    rw,
    t => namedEntity(t.name, t.normalizedName, t.externalIds, t.provenance)
  )
