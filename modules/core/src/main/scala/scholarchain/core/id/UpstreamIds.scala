package scholarchain.core.id

import scholarchain.core.json.ScholarJson

// SPEC-P6-UPSTREAM-LINKS (Phase 6, HA8) stable IDs. Each formula uses only values that are
// independent of the run, the partitioning and the task order: no run ID, no match decision ID
// (a MatchDecisionId contains its run ID), no counter or row number. The policy version is part of
// each formula, so a different policy never reissues an ID to different content.

/** Work link: `work-link:v1:<digest("work-link", workId, linkedRef, policyVersion)>`. */
opaque type WorkLinkId = String

object WorkLinkId:
  private val Prefix = "work-link:v1:"

  def parse(s: String): Either[String, WorkLinkId] = IdGrammar.hashed("WorkLinkId", Prefix, s)

  def of(workId: WorkId, linkedRef: SourceRecordId, policyVersion: String): WorkLinkId =
    Prefix + Hashing.digest("work-link", workId.value, linkedRef.value, policyVersion)

  extension (id: WorkLinkId) def value: String = id

  given ScholarJson.ReadWriter[WorkLinkId] =
    ScholarJson.validatedString[WorkLinkId]("WorkLinkId", r => r, parse)

/** Source-reference membership: `source-ref-membership:v1:<digest("source-ref-membership",
  * researcherId, ref, policyVersion)>`. The researcher is part of the formula, so a reference that
  * later belongs to another researcher gets a new ID (an ID is never reused for other content).
  */
opaque type SourceRefMembershipId = String

object SourceRefMembershipId:
  private val Prefix = "source-ref-membership:v1:"

  def parse(s: String): Either[String, SourceRefMembershipId] =
    IdGrammar.hashed("SourceRefMembershipId", Prefix, s)

  def of(researcherId: ResearcherId, ref: StableRef, policyVersion: String): SourceRefMembershipId =
    Prefix + Hashing.digest("source-ref-membership", researcherId.value, ref.value, policyVersion)

  extension (id: SourceRefMembershipId) def value: String = id

  given ScholarJson.ReadWriter[SourceRefMembershipId] =
    ScholarJson.validatedString[SourceRefMembershipId]("SourceRefMembershipId", r => r, parse)

/** Authorship affiliation: `authorship-affiliation:v1:<digest("authorship-affiliation", workId,
  * sourceAuthorRef, targetKey, policyVersion)>`, where `targetKey` is the `institutionId` of a
  * MATCHED_BY_IDENTIFIER row and `raw:<n>` (n = 1-based index into the authorship's raw affiliation
  * strings) of an UNMATCHED_RAW_STRING_ONLY row. `raw:<n>` can never be an institution ID
  * (namespace `raw` versus `institution`).
  */
opaque type AuthorshipAffiliationId = String

object AuthorshipAffiliationId:
  private val Prefix = "authorship-affiliation:v1:"

  def parse(s: String): Either[String, AuthorshipAffiliationId] =
    IdGrammar.hashed("AuthorshipAffiliationId", Prefix, s)

  def rawTargetKey(index: Int): String = s"raw:$index"

  def of(
      workId: WorkId,
      sourceAuthorRef: StableRef,
      targetKey: String,
      policyVersion: String
  ): AuthorshipAffiliationId =
    Prefix + Hashing.digest(
      "authorship-affiliation",
      workId.value,
      sourceAuthorRef.value,
      targetKey,
      policyVersion
    )

  extension (id: AuthorshipAffiliationId) def value: String = id

  given ScholarJson.ReadWriter[AuthorshipAffiliationId] =
    ScholarJson.validatedString[AuthorshipAffiliationId]("AuthorshipAffiliationId", r => r, parse)

/** Institution ID derived from an OpenAlex institution identifier (additive to
  * [[ReferenceEntityIds]]): `institution:openalex:<short I ID>`. Used only when no ROR is known for
  * that OpenAlex institution; with a known ROR the ID is `institution:ror:<ROR>`.
  */
object UpstreamInstitutionIds:
  val OpenAlexPrefix = "institution:openalex:"
  val RorPrefix = "institution:ror:"

  def openAlexInstitution(shortId: String): Either[String, StableRef] =
    if OpenAlexId.kindOf(shortId).contains(OpenAlexKind.INSTITUTION) then
      StableRef.parse(OpenAlexPrefix + shortId)
    else Left(s"'$shortId' is not a short OpenAlex institution ID I<digits>")
