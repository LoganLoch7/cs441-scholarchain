package scholarchain.core.enums

import scholarchain.core.json.ScholarJson

// SPEC-P6-UPSTREAM-LINKS (Phase 6, HA8): enums of work-link-v1, source-ref-membership-v1 and
// authorship-affiliation-v1, and the outcome categories the producers must report. Every value is
// a core contract value; none mirrors an entity-resolution-private enum.

/** Kind of a non-DBLP reference that belongs to a researcher (source-ref-membership-v1):
  *   - SOURCE_AUTHOR: one author position of an OpenAlex or Crossref source work,
  *     `source-author:<SourceRecordId>#<position>`;
  *   - SOURCE_PERSON: an ORCID person record, `orcid-record:<iD>`.
  *
  * DBLP mentions are not memberships: they are listed in canonical-researcher-v1
  * `memberMentionIds`.
  */
enum SourceRefKind:
  case SOURCE_AUTHOR, SOURCE_PERSON

object SourceRefKind:
  given ScholarJson.ReadWriter[SourceRefKind] =
    ScholarJson.enumReadWriter("SourceRefKind", SourceRefKind.values)

/** Target status of one authorship-affiliation-v1 row:
  *   - MATCHED_BY_IDENTIFIER: the source authorship carries an institution identifier (OpenAlex
  *     institution ID or ROR), and `institutionId` is derived from that identifier only;
  *   - UNMATCHED_RAW_STRING_ONLY: the authorship carries no usable institution identifier (none
  *     present, or only identifiers skipped as not normalisable or not an institution identifier,
  *     counted in `skippedIdentifiers`), only a raw affiliation string. The string is reported as
  *     given; it is never name-matched to an institution.
  */
enum AffiliationTargetStatus:
  case MATCHED_BY_IDENTIFIER, UNMATCHED_RAW_STRING_ONLY

object AffiliationTargetStatus:
  given ScholarJson.ReadWriter[AffiliationTargetStatus] =
    ScholarJson.enumReadWriter("AffiliationTargetStatus", AffiliationTargetStatus.values)

/** Evidence basis of an authorship-affiliation-v1 row: the authorship list of an OpenAlex or a
  * Crossref source work. It states what a source printed for one publication. It is distinct from
  * the ORCID employment basis of AFFILIATED_WITH edges and never implies current employment.
  */
enum AffiliationEvidenceBasis(val source: SourceType):
  case OPENALEX_AUTHORSHIP extends AffiliationEvidenceBasis(SourceType.OPENALEX)
  case CROSSREF_AUTHORSHIP extends AffiliationEvidenceBasis(SourceType.CROSSREF)

object AffiliationEvidenceBasis:
  given ScholarJson.ReadWriter[AffiliationEvidenceBasis] =
    ScholarJson.enumReadWriter("AffiliationEvidenceBasis", AffiliationEvidenceBasis.values)

  def forSource(source: SourceType): Option[AffiliationEvidenceBasis] =
    values.find(_.source == source)

/** The upstream dataset an [[UpstreamRefOutcome]] counter belongs to. `prefix` starts the
  * StageCount counter name.
  */
enum UpstreamDataset(val prefix: String):
  case WORK_LINK extends UpstreamDataset("workLink")
  case SOURCE_REF_MEMBERSHIP extends UpstreamDataset("sourceRefMembership")

/** Outcome of one distinct non-DBLP reference considered by a work-link-v1 or
  * source-ref-membership-v1 producer (one category per reference; the categories partition the
  * considered references). Classification is [[UpstreamRefOutcome.classify]]; the producer reports
  * one StageCount per (dataset, category), including zero counts.
  *
  *   - LINKED: the reference is a member of exactly one cluster; exactly one row is emitted.
  *   - CLUSTER_CONSTRAINT_BLOCKED: an ACCEPTED decision names the reference, but the clustering did
  *     not apply it because of a cluster constraint; no row.
  *   - AMBIGUOUS: not a member, and ACCEPTED decisions name it with two or more distinct clusters;
  *     no row.
  *   - CONFLICTING: not a member, not constraint-blocked, no ACCEPTED target cluster, and at least
  *     one CONFLICT decision names it; no row. ACCEPTED decisions may also name it (for example a
  *     reference in a source-only cluster), as long as none of them yields a target cluster.
  *   - UNMATCHED: none of the above (no CONFLICT decision names the reference); no row. Two cases:
  *     (a) no ACCEPTED or CONFLICT decision names it; or (b) ACCEPTED decisions name it, no
  *     CONFLICT decision does, and its only cluster is source-only (no researcher output cluster),
  *     so it has no membership and no ACCEPTED target cluster. Case (b) is distinguished by the
  *     producer's `source-only-cluster` diagnostic for the reference (that diagnostic can also
  *     accompany a CONFLICTING reference).
  *
  * An ACCEPTED pair decision alone never makes a reference LINKED: only actual cluster membership
  * does.
  */
enum UpstreamRefOutcome(val suffix: String):
  case LINKED extends UpstreamRefOutcome("Linked")
  case CLUSTER_CONSTRAINT_BLOCKED extends UpstreamRefOutcome("ClusterConstraintBlocked")
  case AMBIGUOUS extends UpstreamRefOutcome("Ambiguous")
  case CONFLICTING extends UpstreamRefOutcome("Conflicting")
  case UNMATCHED extends UpstreamRefOutcome("Unmatched")

  /** StageCount counter name, for example `workLinkUnmatched`. */
  def counter(dataset: UpstreamDataset): String = dataset.prefix + suffix

object UpstreamRefOutcome:
  given ScholarJson.ReadWriter[UpstreamRefOutcome] =
    ScholarJson.enumReadWriter("UpstreamRefOutcome", UpstreamRefOutcome.values)

  /** Classifies one reference from what the producer observed (precedence in the order of the
    * enum). Left = an inconsistency the producer must fail on (never a category):
    *   - `clusterMemberships > 1`: a reference belongs to at most one cluster;
    *   - exactly one distinct ACCEPTED target cluster, no membership and no recorded constraint: an
    *     accepted decision was neither applied nor explained.
    *
    * @param clusterMemberships
    *   distinct clusters that list the reference as a member
    * @param constraintBlocked
    *   an ACCEPTED decision naming the reference was refused by a cluster constraint
    * @param acceptedTargetClusters
    *   distinct clusters of the other endpoints of the ACCEPTED decisions naming the reference
    * @param conflictDecisions
    *   CONFLICT decisions naming the reference
    */
  def classify(
      clusterMemberships: Int,
      constraintBlocked: Boolean,
      acceptedTargetClusters: Int,
      conflictDecisions: Int
  ): Either[String, UpstreamRefOutcome] =
    if clusterMemberships < 0 || acceptedTargetClusters < 0 || conflictDecisions < 0 then
      Left("counts must be non-negative")
    else if clusterMemberships > 1 then
      Left(s"a reference belongs to at most one cluster ($clusterMemberships found)")
    else if clusterMemberships == 1 then Right(LINKED)
    else if constraintBlocked then Right(CLUSTER_CONSTRAINT_BLOCKED)
    else if acceptedTargetClusters >= 2 then Right(AMBIGUOUS)
    else if acceptedTargetClusters == 1 then
      Left("an ACCEPTED decision was neither applied nor blocked by a recorded cluster constraint")
    else if conflictDecisions > 0 then Right(CONFLICTING)
    else Right(UNMATCHED)

/** Outcome of one match decision that names a RESOLVED DBLP mention, once its counterpart is
  * resolved with [[scholarchain.core.model.CounterpartLookup]] (source-ref-membership-v1 included).
  * Producers of mention-decision-link-v1 report one StageCount per category (counter name
  * `decisionLink` + `suffix`), including zero counts.
  *
  *   - JOINED: ACCEPTED, counterpart resolves to the mention's researcher (row, counted in
  *     `matchDecisionCount`).
  *   - ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE: ACCEPTED, counterpart well formed but without a
  *     DBLP owner or a membership (row, never counted in `matchDecisionCount`).
  *   - CONFLICTING: CONFLICT decision (row).
  *   - NOT_JOINED_DIFFERENT_RESEARCHER: ACCEPTED, counterpart resolves to a DIFFERENT researcher
  *     (no row; counted; membership is never changed by the decision).
  *   - NOT_LINKED_OTHER_DECISION: REJECTED or UNRESOLVED decision (no row; counted).
  *   - INVALID_COUNTERPART: malformed counterpart (no row; an integrity failure).
  */
enum CounterpartOutcome(val suffix: String):
  case JOINED extends CounterpartOutcome("Joined")
  case ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE
      extends CounterpartOutcome("AcceptedCounterpartUnresolvedInCore")
  case CONFLICTING extends CounterpartOutcome("Conflicting")
  case NOT_JOINED_DIFFERENT_RESEARCHER extends CounterpartOutcome("NotJoinedDifferentResearcher")
  case NOT_LINKED_OTHER_DECISION extends CounterpartOutcome("NotLinkedOtherDecision")
  case INVALID_COUNTERPART extends CounterpartOutcome("InvalidCounterpart")

  def counter: String = "decisionLink" + suffix

  /** The link role written for this outcome; None when no link row is written. */
  def linkRole: Option[DecisionLinkRole] = this match
    case JOINED                                  => Some(DecisionLinkRole.JOINED)
    case ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE =>
      Some(DecisionLinkRole.ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE)
    case CONFLICTING => Some(DecisionLinkRole.CONFLICTING)
    case _           => None

object CounterpartOutcome:
  given ScholarJson.ReadWriter[CounterpartOutcome] =
    ScholarJson.enumReadWriter("CounterpartOutcome", CounterpartOutcome.values)

/** Outcome of one source authorship considered by the authorship-affiliation-v1 producer (one
  * category per (source work, position)); one StageCount per category (counter name
  * `authorshipAffiliation` + `suffix`), including zero counts.
  *
  *   - MATCHED_BY_IDENTIFIER: at least one institution identifier; one row per distinct target.
  *   - UNMATCHED_RAW_STRING_ONLY: no usable institution identifier (none present, or every
  *     identifier was skipped as not normalisable or not an institution identifier, counted in
  *     `skippedIdentifiers`), and at least one raw string that passes the `rawAffiliation` rule
  *     (`AuthorshipAffiliation.rawAffiliationFindings`); one row per such string, with its original
  *     1-based source index and the string exactly as given, never name-matched. Strings that fail
  *     the rule are excluded (no row) and counted per reason (`RawAffiliationExclusion`).
  *   - NO_AFFILIATION_DATA: no usable institution identifier (none present, or every identifier was
  *     skipped and counted in `skippedIdentifiers`) and no non-blank raw string; no row. Blank raw
  *     strings are still excluded and counted (reason BLANK).
  *   - SOURCE_WORK_NOT_LINKED: the source work has no work-link-v1 row (no canonical DBLP work); no
  *     row.
  *   - SOURCE_WORK_LINK_NOT_ACCEPTED: the work link's cluster status is not ACCEPTED; no row.
  *   - ONLY_INVALID_RAW_STRINGS: no usable institution identifier, at least one non-blank raw
  *     string, and every raw string fails the `rawAffiliation` rule; no row (no affiliation is
  *     invented). The excluded strings are counted per reason (`RawAffiliationExclusion`).
  *
  * Unit of the six category counters: AUTHORSHIPS, not rows. Each source authorship (source work,
  * position) considered gets exactly one outcome, so an authorship with several identifier targets
  * adds 1 to `authorshipAffiliationMatchedByIdentifier` even though it yields several rows. The six
  * counters sum to the number of authorships considered.
  *
  * Rows whose authorship has no source-ref-membership-v1 row are still emitted (researcher fields
  * absent). [[ResearcherUnresolvedRowsCounter]] counts those ROWS, not authorships.
  *
  * Row totals per `targetStatus` (for example the number of MATCHED_BY_IDENTIFIER rows) are counts
  * of the authorship-affiliation-v1 table. They are not these counters and may be larger.
  */
enum AffiliationOutcome(val suffix: String):
  case MATCHED_BY_IDENTIFIER extends AffiliationOutcome("MatchedByIdentifier")
  case UNMATCHED_RAW_STRING_ONLY extends AffiliationOutcome("UnmatchedRawStringOnly")
  case NO_AFFILIATION_DATA extends AffiliationOutcome("NoAffiliationData")
  case SOURCE_WORK_NOT_LINKED extends AffiliationOutcome("SourceWorkNotLinked")
  case SOURCE_WORK_LINK_NOT_ACCEPTED extends AffiliationOutcome("SourceWorkLinkNotAccepted")
  case ONLY_INVALID_RAW_STRINGS extends AffiliationOutcome("OnlyInvalidRawStrings")

  def counter: String = "authorshipAffiliation" + suffix

object AffiliationOutcome:
  given ScholarJson.ReadWriter[AffiliationOutcome] =
    ScholarJson.enumReadWriter("AffiliationOutcome", AffiliationOutcome.values)

  /** Rows emitted without a researcher (the authorship has no membership). */
  val ResearcherUnresolvedRowsCounter = "authorshipAffiliationResearcherUnresolvedRows"

/** Diagnostic reason why a candidate raw affiliation string (an authorship without identifier
  * targets) was excluded from authorship-affiliation-v1. The decision is the `rawAffiliation`
  * record rule alone (`AuthorshipAffiliation.rawAffiliationFindings`); these reasons only explain
  * it (`AuthorshipAffiliation.rawAffiliationExclusions`). A string may have several reasons; an
  * excluded string always has at least one.
  *
  *   - BLANK: `String.isBlank` (empty or only `Character.isWhitespace` characters).
  *   - TOO_LONG: more than `AuthorshipAffiliation.MaxRawAffiliationLength` (2048) UTF-16 code units
  *     (`String.length`; a supplementary character counts 2).
  *   - CONTROL_CHARACTER: at least one `Char.isControl` (`Character.isISOControl`) code unit:
  *     U+0000-U+001F or U+007F-U+009F (for example CR, LF, TAB, U+0096).
  *   - UNCLASSIFIED: fail-closed fallback for a rejected string that matches none of the above.
  *
  * The producer reports one StageCount per reason (`authorshipAffiliationRawStringsExcluded` +
  * `suffix`; the number of excluded STRINGS having that reason, zeros included) and the total of
  * excluded strings ([[ExcludedStringsCounter]]). A string with several reasons adds 1 to each of
  * its reasons, so the reason counters may sum to more than the total. The original strings are
  * never modified; valid strings keep their original 1-based source index.
  */
enum RawAffiliationExclusion(val suffix: String):
  case BLANK extends RawAffiliationExclusion("Blank")
  case TOO_LONG extends RawAffiliationExclusion("TooLong")
  case CONTROL_CHARACTER extends RawAffiliationExclusion("ControlCharacter")
  case UNCLASSIFIED extends RawAffiliationExclusion("Unclassified")

  def counter: String = RawAffiliationExclusion.ExcludedStringsCounter + suffix

object RawAffiliationExclusion:
  /** Total number of excluded candidate raw strings (each string counted once). */
  val ExcludedStringsCounter = "authorshipAffiliationRawStringsExcluded"
