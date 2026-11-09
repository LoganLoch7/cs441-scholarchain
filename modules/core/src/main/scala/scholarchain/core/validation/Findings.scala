package scholarchain.core.validation

import scholarchain.core.json.ScholarJson

/** Whether a finding rejects a record (no record is produced; the producing stage writes a reject
  * in its own layout) or only annotates it (the record is kept and carries the finding).
  */
enum Disposition:
  case REJECT, ANNOTATE

/** Stable validation-finding codes (core contract). The code strings are a wire contract: Hadoop
  * counters and reject outputs (hadoop-engineer's layouts) refer to them, so renaming a code is a
  * BREAKING change.
  *
  * REJECT codes: the record cannot be identified, would corrupt identity, team or graph structure,
  * or violates a README:1081 contract rule. ANNOTATE codes: one attribute is unusable but the
  * record still serves the collaboration questions; the raw source value is kept so that a later
  * run can reprocess it. The REJECT/ANNOTATE assignment is a PROPOSED policy, not a course
  * requirement.
  */
enum FindingCode(val disposition: Disposition):
  // decoding and contract rules (README:1081)
  case UNPARSEABLE_RECORD extends FindingCode(Disposition.REJECT)
  case UNSUPPORTED_SCHEMA_VERSION extends FindingCode(Disposition.REJECT)
  case MISSING_PROVENANCE extends FindingCode(Disposition.REJECT)
  case PROVENANCE_INCOMPLETE extends FindingCode(Disposition.REJECT)
  case MALFORMED_STABLE_ID extends FindingCode(Disposition.REJECT)
  case UNKNOWN_ENUM_VALUE extends FindingCode(Disposition.REJECT)
  case CONFIDENCE_OUT_OF_RANGE extends FindingCode(Disposition.REJECT)
  case PAIR_ORDER_INVALID extends FindingCode(Disposition.REJECT)
  case SELF_PAIR extends FindingCode(Disposition.REJECT)
  case TIME_WINDOW_INVERTED extends FindingCode(Disposition.REJECT)
  case INVARIANT_VIOLATED extends FindingCode(Disposition.REJECT)
  // source-record rejections
  case MISSING_SOURCE_ID extends FindingCode(Disposition.REJECT)
  case MISSING_TITLE extends FindingCode(Disposition.REJECT)
  case AUTHOR_SEQUENCE_CORRUPT extends FindingCode(Disposition.REJECT)
  // wire strictness (decoding)
  /** A JSON `null` where the contract has a non-Option field (absent means `None`; `null` is never
    * a valid value of a required field, a collection element or a map value).
    */
  case NULL_VALUE extends FindingCode(Disposition.REJECT)

  /** The same key twice in one JSON object of a wire line. */
  case DUPLICATE_KEY extends FindingCode(Disposition.REJECT)
  // source-record rejections (Phase 4)
  /** A source record whose SourceRecordId already occurred in the same dataset snapshot: identity
    * would be ambiguous. Which occurrence, if any, is still produced is the producing stage's
    * documented policy (recorded in its stepVersion), never a silent overwrite.
    */
  case DUPLICATE_SOURCE_RECORD extends FindingCode(Disposition.REJECT)

  /** A source record that exceeds a size limit of the producing stage (bytes, authors, members).
    * The limit is producer configuration, never a core constant.
    */
  case RECORD_TOO_LARGE extends FindingCode(Disposition.REJECT)
  // annotations (record kept, raw value kept)
  case YEAR_MISSING extends FindingCode(Disposition.ANNOTATE)
  case YEAR_MALFORMED extends FindingCode(Disposition.ANNOTATE)
  case YEAR_IMPLAUSIBLE extends FindingCode(Disposition.ANNOTATE)
  case DOI_MALFORMED extends FindingCode(Disposition.ANNOTATE)
  case ARXIV_MALFORMED extends FindingCode(Disposition.ANNOTATE)
  case ORCID_MALFORMED extends FindingCode(Disposition.ANNOTATE)
  case NO_AUTHORS extends FindingCode(Disposition.ANNOTATE)
  case DUPLICATE_AUTHOR_NAME extends FindingCode(Disposition.ANNOTATE)
  case LARGE_TEAM extends FindingCode(Disposition.ANNOTATE)
  // annotations (Phase 4)
  /** An OpenAlex ID that fails `Normalize.openAlex` or has the wrong W/A/I kind for its field. */
  case OPENALEX_ID_MALFORMED extends FindingCode(Disposition.ANNOTATE)

  /** An organization identifier unusable as a normalized identifier: a ROR or Ringgold ID failing
    * its rule, an ORCID disambiguation source with no core scheme, or an ID without a source (or a
    * source without an ID). The raw values are kept.
    */
  case ORGANIZATION_ID_MALFORMED extends FindingCode(Disposition.ANNOTATE)

  /** A DBLP person ID (pid) that fails `Normalize.dblpPid`. */
  case DBLP_PID_MALFORMED extends FindingCode(Disposition.ANNOTATE)

object FindingCode:
  given ScholarJson.ReadWriter[FindingCode] =
    ScholarJson.enumReadWriter("FindingCode", FindingCode.values)

/** One validation finding: a stable code, the field path it concerns (for example `year` or
  * `authors[2]`) and a bounded human-readable detail.
  */
final case class ValidationFinding(code: FindingCode, field: String, detail: String):
  def disposition: Disposition = code.disposition
  def rejects: Boolean = code.disposition == Disposition.REJECT

object ValidationFinding:
  val MaxDetailLength = 256

  given ScholarJson.ReadWriter[ValidationFinding] = ScholarJson.macroRW

  /** Builds a finding with the detail truncated to at most [[MaxDetailLength]] UTF-16 characters,
    * never splitting a surrogate pair: a code point that would be cut in half is dropped whole.
    */
  def of(code: FindingCode, field: String, detail: String): ValidationFinding =
    val cut =
      if detail.length <= MaxDetailLength then detail.length
      else if Character.isHighSurrogate(detail.charAt(MaxDetailLength - 1)) then MaxDetailLength - 1
      else MaxDetailLength
    ValidationFinding(code, field, detail.substring(0, cut))

/** Thrown by core readers (stable IDs, enums) so that the decoder can report the exact finding. */
final class ContractViolation(val finding: ValidationFinding)
    extends RuntimeException(s"${finding.code}: ${finding.field}: ${finding.detail}")
