package scholarchain.core.blocking

import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.id.{OpenAlexKind, Orcid, RefTarget, SourceRecordId, SourceRefs}
import scholarchain.core.id.StableRef
import scholarchain.core.json.ScholarJson
import scholarchain.core.model.{AuthorMention, DblpWorkMetadata, ExternalIdentifier, SourceAuthor}
import scholarchain.core.model.{SourcePerson, SourceWork, WorkRecord}
import scholarchain.core.provenance.Provenance
import scholarchain.core.validation.{FindingCode, IdentifierRules, ValidationFinding}

private[blocking] object BlockingChecks:
  def invariant(field: String, detail: String): ValidationFinding =
    ValidationFinding.of(FindingCode.INVARIANT_VIOLATED, field, detail)

  def label(field: String, s: String): Vector[ValidationFinding] =
    if Provenance.isLabel(s) then Vector.empty else Vector(invariant(field, s"'$s' is not a label"))

  def noNul(field: String, values: Iterable[String]): Vector[ValidationFinding] =
    if values.exists(_.indexOf('\u0000') >= 0) then Vector(invariant(field, "contains NUL"))
    else Vector.empty

  def normalized(
      field: String,
      scheme: IdentifierScheme,
      values: Vector[String],
      kind: Option[OpenAlexKind] = None
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if values.exists(v => !IdentifierRules.isNormalized(scheme, v, kind)) then
      b += invariant(field, s"not normalized $scheme values")
    if values.distinct.size != values.size then b += invariant(field, "duplicate values")
    b.result()

/** The display names of an entity used by blocking-v1 and features-v1 (specification section 0):
  * Crossref given/family; ORCID given names and family name plus the credit name as a second
  * display name; OpenAlex display name plus the raw author name when different; DBLP signature
  * name. Duplicates are removed, order kept.
  */
object SignatureNames:
  def dblpMention(m: AuthorMention): Vector[String] = Vector(m.name)

  /** OpenAlex authors have no given/family parts; Crossref authors are named from their parts. */
  def sourceAuthor(a: SourceAuthor): Vector[String] =
    if a.givenName.isDefined || a.familyName.isDefined then
      NameFold.displayOf(a.givenName, a.familyName, Some(a.name)).toVector
    else (Vector(a.name) ++ a.rawName.filter(_ != a.name)).distinct

  def person(p: SourcePerson): Vector[String] =
    val main = NameFold.displayOf(p.givenNames, p.familyName, None).toVector
    (main ++ p.creditName.toVector).distinct

  /** The primary display name of a source author: the head of [[sourceAuthor]], else `name`. Used
    * for the author as a coauthor or work author of OTHER signatures.
    */
  def primary(a: SourceAuthor): String = sourceAuthor(a).headOption.getOrElse(a.name)

  /** The primary display name of a DBLP mention: its signature name. */
  def primary(m: AuthorMention): String = m.name

/** Blocking and feature input of one researcher-side reference (blocking-v1), assembled by the
  * producing stage (hadoop joins) or by the builders below.
  *
  *   - `workRef`, `workDoi`, `position`, `teamSize`: the work the mention or author position
  *     belongs to (absent for SOURCE_PERSON); `workDoi` is a normalized DOI.
  *   - `orcids`: normalized ORCID iDs (OpenAlex: `author.orcid` only); `dblpPids`: DBLP person IDs
  *     (DBLP mentions only).
  *   - `coauthorDisplayNames`: the primary display name (SignatureNames head) of each OTHER author
  *     of the same work, in source order (own position excluded).
  *   - `affiliations`: raw affiliation or employment names (unused by features-v1).
  *   - `claimedWorkDois`: an ORCID person's valid normalized work DOIs.
  */
final case class ResearcherSignature(
    ref: StableRef,
    refKind: RefKind,
    sourceRecordId: SourceRecordId,
    displayNames: Vector[String],
    workRef: Option[StableRef] = None,
    workDoi: Option[String] = None,
    position: Option[Int] = None,
    orcids: Vector[String],
    dblpPids: Vector[String],
    coauthorDisplayNames: Vector[String],
    teamSize: Option[Int] = None,
    affiliations: Vector[String],
    claimedWorkDois: Vector[String]
)

object ResearcherSignature:
  given ScholarJson.ReadWriter[ResearcherSignature] = ScholarJson.macroRW

  private def ref(s: String): Option[StableRef] = StableRef.parse(s).toOption

  private def normalizedOf(ids: Vector[ExternalIdentifier], scheme: IdentifierScheme) =
    ids.filter(_.scheme == scheme).flatMap(_.normalized).distinct

  /** The signature of the DBLP mention at `position` (1-based) of `work`. Only normalized ORCID iDs
    * and DBLP person IDs (`Normalize.dblpPid`) are used; invalid ones are left out.
    */
  def forDblpMention(work: WorkRecord, position: Int): Option[ResearcherSignature] =
    for
      m <- work.authors.lift(position - 1)
      mentionRef <- ref(m.mentionId.value)
      workRef <- ref(work.workId.value)
    yield ResearcherSignature(
      ref = mentionRef,
      refKind = RefKind.DBLP_MENTION,
      sourceRecordId = work.sourceRecordId,
      displayNames = SignatureNames.dblpMention(m),
      workRef = Some(workRef),
      workDoi = work.doi.flatMap(_.value),
      position = Some(m.position),
      orcids = normalizedOf(m.sourceAuthorIds, IdentifierScheme.ORCID),
      dblpPids = normalizedOf(m.sourceAuthorIds, IdentifierScheme.DBLP_PID),
      coauthorDisplayNames =
        work.authors.filter(_.position != m.position).map(o => SignatureNames.primary(o)),
      teamSize = Some(work.authors.size),
      affiliations = Vector.empty,
      claimedWorkDois = Vector.empty
    )

  /** The signature of the OpenAlex or Crossref author at `position` (1-based) of `work`. */
  def forSourceAuthor(work: SourceWork, position: Int): Option[ResearcherSignature] =
    for
      a <- work.authors.lift(position - 1)
      authorRef <- work.authorRef(a.position).toOption
      workRef <- ref(work.sourceRecordId.value)
    yield ResearcherSignature(
      ref = authorRef,
      refKind = RefKind.SOURCE_AUTHOR,
      sourceRecordId = work.sourceRecordId,
      displayNames = SignatureNames.sourceAuthor(a),
      workRef = Some(workRef),
      workDoi = work.doi.flatMap(_.value),
      position = Some(a.position),
      orcids = normalizedOf(a.sourceAuthorIds, IdentifierScheme.ORCID),
      dblpPids = Vector.empty,
      coauthorDisplayNames =
        work.authors.filter(_.position != a.position).map(o => SignatureNames.primary(o)),
      teamSize = Some(work.authors.size),
      affiliations = a.rawAffiliations,
      claimedWorkDois = Vector.empty
    )

  /** The signature of an ORCID person record; `None` without a valid iD. */
  def forPerson(p: SourcePerson): Option[ResearcherSignature] =
    for
      personRef <- p.ref
      orcid <- p.orcid.value
    yield ResearcherSignature(
      ref = personRef,
      refKind = RefKind.SOURCE_PERSON,
      sourceRecordId = p.sourceRecordId,
      displayNames = SignatureNames.person(p),
      orcids = Vector(orcid),
      dblpPids = Vector.empty,
      coauthorDisplayNames = Vector.empty,
      affiliations = p.employments.flatMap(_.organizationName),
      claimedWorkDois = p.workDois.flatMap(_.value).distinct
    )

  def validate(s: ResearcherSignature, field: String): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    def bad(detail: String) = b += BlockingChecks.invariant(field, detail)
    if s.refKind.entityKind != CandidateEntityKind.RESEARCHER then bad("not a researcher ref kind")
    (s.refKind, SourceRefs.classify(s.ref)) match
      case (RefKind.DBLP_MENTION, Some(RefTarget.Mention(id))) =>
        if s.sourceRecordId.value != id.workId.value then bad("sourceRecordId != mention work")
        if !s.workRef.exists(_.value == id.workId.value) then bad("workRef != mention work")
        if !s.position.contains(id.position) then bad("position != mention position")
      case (RefKind.SOURCE_AUTHOR, Some(RefTarget.SourceAuthor(w, p))) =>
        if s.sourceRecordId != w then bad("sourceRecordId != author work")
        if !s.workRef.exists(_.value == w.value) then bad("workRef != author work")
        if !s.position.contains(p) then bad("position != author position")
      case (RefKind.SOURCE_PERSON, Some(RefTarget.Person(o))) =>
        if s.sourceRecordId.namespace != SourceType.ORCID.namespace then bad("not an ORCID record")
        if !s.orcids.contains(o) then bad("orcids must contain the person's iD")
        if s.workRef.nonEmpty || s.position.nonEmpty || s.teamSize.nonEmpty then
          bad("a person has no work, position or team")
      case _ => bad("ref does not match refKind")
    if s.refKind != RefKind.DBLP_MENTION && s.dblpPids.nonEmpty then bad("dblpPids: DBLP only")
    if s.position.exists(_ < 1) then bad("position must be >= 1")
    if s.teamSize.exists(_ < 1) then bad("teamSize must be >= 1")
    if s.orcids.exists(o => !Orcid.isValid(o)) || s.orcids.distinct.size != s.orcids.size then
      bad("orcids must be distinct valid iDs")
    b ++= BlockingChecks.normalized(s"$field.dblpPids", IdentifierScheme.DBLP_PID, s.dblpPids)
    b ++= BlockingChecks.normalized(s"$field.workDoi", IdentifierScheme.DOI, s.workDoi.toVector)
    b ++= BlockingChecks.normalized(
      s"$field.claimedWorkDois",
      IdentifierScheme.DOI,
      s.claimedWorkDois
    )
    b ++= BlockingChecks.noNul(field, s.dblpPids ++ s.orcids ++ s.workDoi)
    b.result()

/** Blocking and feature input of one work-side reference (blocking-v1).
  *
  *   - `title`: the raw source title (markup is removed by `NameFold.titleFold`);
  *   - `year`: the valid year only;
  *   - `dois`, `arxivIds`, `openalexIds`: normalized identifiers (OpenAlex work IDs only);
  *   - `venueText`: DBLP booktitle/journal ([[DblpWorkMetadata.venueText]]) or the source venue;
  *   - `authorDisplayNames`: the primary display name (SignatureNames head) of each author, in
  *     source order.
  */
final case class WorkSignature(
    ref: StableRef,
    refKind: RefKind,
    sourceRecordId: SourceRecordId,
    title: String,
    year: Option[Int] = None,
    dois: Vector[String],
    arxivIds: Vector[String],
    openalexIds: Vector[String],
    venueText: Option[String] = None,
    authorDisplayNames: Vector[String]
)

object WorkSignature:
  given ScholarJson.ReadWriter[WorkSignature] = ScholarJson.macroRW

  private def openAlexWorks(ids: Vector[ExternalIdentifier]): Vector[String] =
    ids
      .filter(_.scheme == IdentifierScheme.OPENALEX)
      .flatMap(_.normalized)
      .filter(_.startsWith("W"))
      .distinct

  /** The signature of a DBLP work; venue text comes from its sidecar when it has the same WorkId.
    */
  def forDblpWork(w: WorkRecord, meta: Option[DblpWorkMetadata]): Option[WorkSignature] =
    StableRef.parse(w.workId.value).toOption.map { r =>
      WorkSignature(
        ref = r,
        refKind = RefKind.DBLP_WORK,
        sourceRecordId = w.sourceRecordId,
        title = w.title,
        year = w.validYear,
        dois = w.doi.flatMap(_.value).toVector,
        arxivIds = w.arxivId.flatMap(_.value).toVector,
        openalexIds = openAlexWorks(w.externalIds),
        venueText = meta.filter(_.workId == w.workId).flatMap(_.venueText),
        authorDisplayNames = w.authors.map(_.name)
      )
    }

  def forSourceWork(w: SourceWork): Option[WorkSignature] =
    StableRef.parse(w.sourceRecordId.value).toOption.map { r =>
      WorkSignature(
        ref = r,
        refKind = RefKind.SOURCE_WORK,
        sourceRecordId = w.sourceRecordId,
        title = w.title,
        year = w.validYear,
        dois = w.doi.flatMap(_.value).toVector,
        arxivIds = w.externalIds
          .filter(_.scheme == IdentifierScheme.ARXIV)
          .flatMap(_.normalized)
          .distinct,
        openalexIds = openAlexWorks(w.externalIds),
        venueText = w.venueText,
        authorDisplayNames = w.authors.map(a => SignatureNames.primary(a))
      )
    }

  def validate(s: WorkSignature, field: String): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    def bad(detail: String) = b += BlockingChecks.invariant(field, detail)
    if s.refKind.entityKind != CandidateEntityKind.WORK then bad("not a work ref kind")
    if s.ref.value != s.sourceRecordId.value then bad("a work's ref is its sourceRecordId")
    val ns = s.sourceRecordId.namespace
    s.refKind match
      case RefKind.DBLP_WORK =>
        if ns != SourceType.DBLP.namespace then bad("DBLP_WORK must be a dblp record")
      case _ =>
        if ns != SourceType.OPENALEX.namespace && ns != SourceType.CROSSREF.namespace then
          bad("SOURCE_WORK must be an OpenAlex or Crossref record")
    if s.title.isBlank then bad("title is blank")
    b ++= BlockingChecks.normalized(s"$field.dois", IdentifierScheme.DOI, s.dois)
    b ++= BlockingChecks.normalized(s"$field.arxivIds", IdentifierScheme.ARXIV, s.arxivIds)
    b ++= BlockingChecks.normalized(
      s"$field.openalexIds",
      IdentifierScheme.OPENALEX,
      s.openalexIds,
      Some(OpenAlexKind.WORK)
    )
    b ++= BlockingChecks.noNul(field, s.dois ++ s.arxivIds ++ s.openalexIds)
    b.result()
