package scholarchain.core.model

import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.id.{AuthorMentionId, ResearcherId, SourceRecordId, StableRef, WorkId}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{Disposition, FindingCode, Normalize, SourceText, SourceYear}
import scholarchain.core.validation.ValidationFinding

private[model] object Checks:
  def reject(code: FindingCode, field: String, detail: String): ValidationFinding =
    ValidationFinding.of(code, field, detail)

  def invariant(field: String, detail: String): ValidationFinding =
    reject(FindingCode.INVARIANT_VIOLATED, field, detail)

  def confidence(field: String, d: Double): Vector[ValidationFinding] =
    if d.isNaN || d < 0.0 || d > 1.0 then
      Vector(reject(FindingCode.CONFIDENCE_OUT_OF_RANGE, field, s"$d is outside [0, 1]"))
    else Vector.empty

  def finite(field: String, d: Double): Vector[ValidationFinding] =
    if d.isNaN || d.isInfinite then Vector(invariant(field, s"$d is not finite")) else Vector.empty

  def nonNegative(field: String, n: Long): Vector[ValidationFinding] =
    if n < 0 then Vector(invariant(field, s"$n is negative")) else Vector.empty

  def label(field: String, s: String): Vector[ValidationFinding] =
    if Provenance.isLabel(s) then Vector.empty else Vector(invariant(field, s"'$s' is not a label"))

  def provenance(p: Provenance): Vector[ValidationFinding] = Provenance.validate(p, "provenance")

/** An identifier from a source (DOI, ORCID, OpenAlex, ROR, ...), kept separately from ScholarChain
  * IDs with its own provenance: `raw` as given, `normalized` when valid.
  */
final case class ExternalIdentifier(
    scheme: IdentifierScheme,
    raw: String,
    normalized: Option[String] = None,
    provenance: Provenance
)

object ExternalIdentifier:
  given ScholarJson.ReadWriter[ExternalIdentifier] = ScholarJson.macroRW

  def validate(e: ExternalIdentifier, field: String): Vector[ValidationFinding] =
    Provenance.validate(e.provenance, s"$field.provenance") ++
      (if e.raw.isEmpty then Vector(Checks.invariant(field, "raw identifier is empty"))
       else Vector.empty)

/** One author occurrence on a work, in source order (README:1128, README:1151). `name` is the
  * preserved source value; `normalizedName` is [[Normalize.name]] of it.
  */
final case class AuthorMention(
    mentionId: AuthorMentionId,
    workId: WorkId,
    position: Int,
    name: String,
    normalizedName: String,
    sourceAuthorIds: Vector[ExternalIdentifier],
    provenance: Provenance
)

object AuthorMention:
  given rw: ScholarJson.ReadWriter[AuthorMention] = ScholarJson.macroRW

  def validate(m: AuthorMention, field: String): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if m.mentionId.workId != m.workId || m.mentionId.position != m.position then
      b += Checks.invariant(s"$field.mentionId", "mentionId must be mention:<workId>#<position>")
    if m.name.isBlank then
      b += Checks.reject(FindingCode.AUTHOR_SEQUENCE_CORRUPT, field, "author name is blank")
    else if m.normalizedName != Normalize.name(m.name) then
      b += Checks.invariant(s"$field.normalizedName", "normalizedName != Normalize.name(name)")
    m.sourceAuthorIds.zipWithIndex.foreach((e, i) =>
      b ++= ExternalIdentifier.validate(e, s"$field.sourceAuthorIds[$i]")
    )
    b ++= Provenance.validate(m.provenance, s"$field.provenance")
    b.result()

  given codec: RecordCodec[AuthorMention] =
    RecordCodec(SchemaVersion.AuthorMention, rw, m => validate(m, "$"))

/** A DBLP-seeded work (README:557-570, README:1128).
  *
  * Raw, normalized and findings are kept side by side: `title` is the preserved source value and
  * `normalizedTitle` is [[Normalize.title]] of it; `year`, `doi` and `arxivId` keep the raw source
  * text and carry a normalized value only when it is valid. `findings` holds ANNOTATE findings
  * only; a REJECT finding means no WorkRecord exists (the producer writes a reject instead).
  *
  * Behaviour for incomplete data:
  *   - invalid attribute (year, DOI, arXiv ID): annotated, raw value kept, normalized value `None`;
  *   - missing year: annotated `YEAR_MISSING`; the work is kept but excluded from every windowed
  *     coauthor edge and metric, and the consuming stage counts it;
  *   - no authors: the work is kept with `NO_AUTHORS`, but it produces no AuthorshipRecord, no
  *     PublicationTeam, no pair candidate and no graph edge;
  *   - a blank author inside a non-empty author list is a REJECT (`AUTHOR_SEQUENCE_CORRUPT`),
  *     because dropping it would change positions, team size and pair counts.
  */
final case class WorkRecord(
    workId: WorkId,
    source: SourceType,
    sourceRecordId: SourceRecordId,
    title: String,
    normalizedTitle: String,
    year: Option[SourceYear] = None,
    venueId: Option[StableRef] = None,
    doi: Option[SourceText] = None,
    arxivId: Option[SourceText] = None,
    authors: Vector[AuthorMention],
    externalIds: Vector[ExternalIdentifier],
    abstractTextRef: Option[String] = None,
    findings: Vector[ValidationFinding],
    provenance: Provenance
):
  def validYear: Option[Int] = year.flatMap(_.value)

object WorkRecord:
  given rw: ScholarJson.ReadWriter[WorkRecord] = ScholarJson.macroRW

  def validate(w: WorkRecord): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    def annotated(field: String): Boolean = w.findings.exists(_.field == field)
    if w.source != SourceType.DBLP then
      b += Checks.invariant("source", "WorkRecord v1 is DBLP-seeded; source must be DBLP")
    if w.workId.value != w.sourceRecordId.value then
      b += Checks.invariant("workId", "workId must equal the DBLP source record ID")
    if w.title.isBlank then b += Checks.reject(FindingCode.MISSING_TITLE, "title", "title is blank")
    else if w.normalizedTitle != Normalize.title(w.title) then
      b += Checks.invariant("normalizedTitle", "normalizedTitle != Normalize.title(title)")
    w.authors.zipWithIndex.foreach { (m, i) =>
      val field = s"authors[$i]"
      if m.workId != w.workId then b += Checks.invariant(field, "mention of another work")
      if m.position != i + 1 then
        b += Checks.reject(
          FindingCode.AUTHOR_SEQUENCE_CORRUPT,
          field,
          s"position ${m.position} at index $i; positions must be 1..n in order"
        )
      b ++= AuthorMention.validate(m, field)
    }
    if w.authors.isEmpty && !w.findings.exists(_.code == FindingCode.NO_AUTHORS) then
      b += Checks.invariant("authors", "an authorless work must carry NO_AUTHORS")
    if w.authors.nonEmpty && w.findings.exists(_.code == FindingCode.NO_AUTHORS) then
      b += Checks.invariant("findings", "NO_AUTHORS on a work with authors")
    if w.year.exists(_.value.isEmpty) && !annotated("year") then
      b += Checks.invariant("year", "an invalid year must be annotated")
    if w.doi.exists(_.value.isEmpty) && !annotated("doi") then
      b += Checks.invariant("doi", "an invalid DOI must be annotated")
    if w.arxivId.exists(_.value.isEmpty) && !annotated("arxivId") then
      b += Checks.invariant("arxivId", "an invalid arXiv ID must be annotated")
    if w.findings.exists(_.disposition == Disposition.REJECT) then
      b += Checks.invariant("findings", "a record may carry ANNOTATE findings only")
    if w.provenance.sourceRecordId != Some(w.sourceRecordId) then
      b += Checks.invariant("provenance.sourceRecordId", "must equal sourceRecordId")
    w.externalIds.zipWithIndex.foreach((e, i) =>
      b ++= ExternalIdentifier.validate(e, s"externalIds[$i]")
    )
    b ++= Checks.provenance(w.provenance)
    b.result()

  given codec: RecordCodec[WorkRecord] = RecordCodec(SchemaVersion.Work, rw, validate)

/** Ordered author mentions of one work with at least one author (README:1150). */
final case class PublicationTeam(
    workId: WorkId,
    year: Option[Int] = None,
    memberMentionIds: Vector[AuthorMentionId],
    teamSize: Int,
    provenance: Provenance
)

object PublicationTeam:
  given rw: ScholarJson.ReadWriter[PublicationTeam] = ScholarJson.macroRW

  /** The team of a work, or `None` for an authorless work. */
  def of(work: WorkRecord, provenance: Provenance): Option[PublicationTeam] =
    Option.when(work.authors.nonEmpty)(
      PublicationTeam(
        work.workId,
        work.validYear,
        work.authors.map(_.mentionId),
        work.authors.size,
        provenance
      )
    )

  def validate(t: PublicationTeam): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if t.memberMentionIds.isEmpty then
      b += Checks.invariant("memberMentionIds", "team has no members")
    if t.teamSize != t.memberMentionIds.size then
      b += Checks.invariant("teamSize", "teamSize must equal the number of members")
    t.memberMentionIds.zipWithIndex.foreach { (m, i) =>
      if m.workId != t.workId || m.position != i + 1 then
        b += Checks.invariant(s"memberMentionIds[$i]", "members must be this work's mentions 1..n")
    }
    b ++= Checks.provenance(t.provenance)
    b.result()

  given codec: RecordCodec[PublicationTeam] =
    RecordCodec(SchemaVersion.PublicationTeam, rw, validate)

/** One author-paper record keyed by mention and work (README:1151). `researcherId` is filled only
  * after entity resolution.
  */
final case class AuthorshipRecord(
    mentionId: AuthorMentionId,
    workId: WorkId,
    position: Int,
    year: Option[Int] = None,
    researcherId: Option[ResearcherId] = None,
    provenance: Provenance
)

object AuthorshipRecord:
  given rw: ScholarJson.ReadWriter[AuthorshipRecord] = ScholarJson.macroRW

  /** Authorship records of a work; empty for an authorless work. */
  def forWork(work: WorkRecord, provenance: Provenance): Vector[AuthorshipRecord] =
    work.authors.map(m =>
      AuthorshipRecord(m.mentionId, work.workId, m.position, work.validYear, None, provenance)
    )

  def validate(a: AuthorshipRecord): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if a.mentionId.workId != a.workId || a.mentionId.position != a.position then
      b += Checks.invariant("mentionId", "mentionId must be mention:<workId>#<position>")
    b ++= Checks.provenance(a.provenance)
    b.result()

  given codec: RecordCodec[AuthorshipRecord] =
    RecordCodec(SchemaVersion.Authorship, rw, validate)
