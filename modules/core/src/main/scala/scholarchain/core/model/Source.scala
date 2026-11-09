package scholarchain.core.model

import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.id.{OpenAlexId, OpenAlexKind, SourceRecordId, SourceRefs, StableRef}
import scholarchain.core.id.WorkId
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{Disposition, FindingCode, IdentifierRules, Normalize}
import scholarchain.core.validation.{SourceText, SourceYear, ValidationFinding}

/** Shared checks of the Phase 4 source records. */
private[model] object SourceChecks:
  def annotateOnly(findings: Vector[ValidationFinding]): Vector[ValidationFinding] =
    if findings.exists(_.disposition == Disposition.REJECT) then
      Vector(Checks.invariant("findings", "a record may carry ANNOTATE findings only"))
    else Vector.empty

  def notBlank(field: String, value: Option[String]): Vector[ValidationFinding] =
    if value.exists(_.isBlank) then Vector(Checks.invariant(field, "blank; use an absent value"))
    else Vector.empty

  def identifier(
      e: ExternalIdentifier,
      field: String,
      findings: Vector[ValidationFinding],
      kind: Option[OpenAlexKind]
  ): Vector[ValidationFinding] =
    ExternalIdentifier.validate(e, field) ++
      IdentifierRules.check(e.scheme, e.raw, e.normalized, field, findings, kind)

  def sourceProvenance(
      p: Provenance,
      source: SourceType,
      id: SourceRecordId
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if p.sourceType != source then
      b += Checks.invariant("provenance.sourceType", s"must be $source")
    if p.sourceRecordId != Some(id) then
      b += Checks.invariant("provenance.sourceRecordId", "must equal sourceRecordId")
    b ++= Checks.provenance(p)
    b.result()

/** One author position of an OpenAlex or Crossref work, in source order (Phase 4, D-a).
  *
  *   - `name`: OpenAlex `author.display_name`; Crossref `given + " " + family`, `family` alone, or
  *     the Crossref `name` of an organizational author. `normalizedName` is [[Normalize.name]] of
  *     it.
  *   - `sourceAuthorIds`: OPENALEX author IDs (`A...`) and ORCID iDs exactly as the source reports
  *     them for this position (OpenAlex: `author.id` and `author.orcid`; never `observed_orcids`;
  *     Crossref: `ORCID`). Raw kept, normalized only when valid, invalid values annotated.
  *   - `affiliations`: OPENALEX institution IDs (`I...`) and ROR IDs; `rawAffiliations`: the raw
  *     affiliation strings as given, in source order.
  *   - `rawName`: OpenAlex `raw_author_name` (as printed), when present.
  *   - `givenName` / `familyName`: Crossref `given` / `family` as given, when present.
  *
  * The author's reference is [[SourceRefs.author]] of the work and position; it is derived, not
  * stored.
  */
final case class SourceAuthor(
    position: Int,
    name: String,
    normalizedName: String,
    sourceAuthorIds: Vector[ExternalIdentifier],
    affiliations: Vector[ExternalIdentifier],
    rawAffiliations: Vector[String],
    rawName: Option[String] = None,
    givenName: Option[String] = None,
    familyName: Option[String] = None
)

object SourceAuthor:
  given ScholarJson.ReadWriter[SourceAuthor] = ScholarJson.macroRW

  def validate(
      a: SourceAuthor,
      field: String,
      findings: Vector[ValidationFinding]
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if a.name.isBlank then
      b += Checks.reject(FindingCode.AUTHOR_SEQUENCE_CORRUPT, field, "author name is blank")
    else if a.normalizedName != Normalize.name(a.name) then
      b += Checks.invariant(s"$field.normalizedName", "normalizedName != Normalize.name(name)")
    a.familyName.foreach { family =>
      val composed = a.givenName.fold(family)(g => s"$g $family")
      if a.name != composed then
        b += Checks.invariant(s"$field.name", "name must be given + \" \" + family (or family)")
    }
    b ++= SourceChecks.notBlank(s"$field.rawName", a.rawName)
    b ++= SourceChecks.notBlank(s"$field.givenName", a.givenName)
    b ++= SourceChecks.notBlank(s"$field.familyName", a.familyName)
    a.sourceAuthorIds.zipWithIndex.foreach { (e, i) =>
      val f = s"$field.sourceAuthorIds[$i]"
      if e.scheme != IdentifierScheme.OPENALEX && e.scheme != IdentifierScheme.ORCID then
        b += Checks.invariant(f, s"${e.scheme} is not an author identifier scheme")
      b ++= SourceChecks.identifier(e, f, findings, Some(OpenAlexKind.AUTHOR))
    }
    a.affiliations.zipWithIndex.foreach { (e, i) =>
      val f = s"$field.affiliations[$i]"
      if e.scheme != IdentifierScheme.OPENALEX && e.scheme != IdentifierScheme.ROR then
        b += Checks.invariant(f, s"${e.scheme} is not an institution identifier scheme")
      b ++= SourceChecks.identifier(e, f, findings, Some(OpenAlexKind.INSTITUTION))
    }
    b.result()

/** An OpenAlex or Crossref work (Phase 4, D-a), kept beside (never folded into) the DBLP-seeded
  * [[WorkRecord]].
  *
  *   - `sourceRecordId`: `openalex:<short W ID>` (the raw `id` URL is kept in `externalIds` as an
  *     OPENALEX identifier), or `crossref:<DOI as given>` (equal to `doi.raw`).
  *   - `title` / `normalizedTitle`, `year`, `doi`, `findings`: as in [[WorkRecord]] (raw kept,
  *     normalized when valid, invalid values annotated; a blank title is `MISSING_TITLE`, a blank
  *     author inside a non-empty list is `AUTHOR_SEQUENCE_CORRUPT`, an empty list is `NO_AUTHORS`).
  *   - `venueText`: OpenAlex `primary_location.source.display_name` or Crossref
  *     `container-title[0]`, as given.
  *   - `authors`: positions 1..n in source order.
  */
final case class SourceWork(
    sourceRecordId: SourceRecordId,
    source: SourceType,
    title: String,
    normalizedTitle: String,
    year: Option[SourceYear] = None,
    doi: Option[SourceText] = None,
    externalIds: Vector[ExternalIdentifier],
    venueText: Option[String] = None,
    abstractTextRef: Option[String] = None,
    authors: Vector[SourceAuthor],
    findings: Vector[ValidationFinding],
    provenance: Provenance
):
  def validYear: Option[Int] = year.flatMap(_.value)

  /** The stable reference of the author at `position` (1-based). */
  def authorRef(position: Int): Either[String, StableRef] =
    SourceRefs.author(sourceRecordId, position)

object SourceWork:
  given rw: ScholarJson.ReadWriter[SourceWork] = ScholarJson.macroRW

  def validate(w: SourceWork): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    def annotated(field: String): Boolean = w.findings.exists(_.field == field)
    val native = w.sourceRecordId.value.substring(w.sourceRecordId.namespace.length + 1)
    w.source match
      case SourceType.OPENALEX =>
        if OpenAlexId.normalize(native) != Some(native) ||
          OpenAlexId.kindOf(native) != Some(OpenAlexKind.WORK)
        then
          b += Checks.reject(
            FindingCode.MALFORMED_STABLE_ID,
            "sourceRecordId",
            "an OpenAlex work must be openalex:<short W ID>"
          )
        else if !w.externalIds.exists(e =>
            e.scheme == IdentifierScheme.OPENALEX && e.normalized.contains(native)
          )
        then b += Checks.invariant("externalIds", "must keep the raw OpenAlex work ID")
      case SourceType.CROSSREF =>
        if !w.doi.exists(_.raw == native) then
          b += Checks.invariant("doi", "a Crossref work's doi.raw must equal its native ID")
      case other =>
        b += Checks.invariant("source", s"SourceWork v1 is OPENALEX or CROSSREF, not $other")
    if w.sourceRecordId.namespace != w.source.namespace then
      b += Checks.invariant("sourceRecordId", "namespace must match source")
    if w.title.isBlank then b += Checks.reject(FindingCode.MISSING_TITLE, "title", "title is blank")
    else if w.normalizedTitle != Normalize.title(w.title) then
      b += Checks.invariant("normalizedTitle", "normalizedTitle != Normalize.title(title)")
    if w.year.exists(_.value.isEmpty) && !annotated("year") then
      b += Checks.invariant("year", "an invalid year must be annotated")
    w.doi.foreach(d =>
      b ++= IdentifierRules.check(IdentifierScheme.DOI, d.raw, d.value, "doi", w.findings)
    )
    w.externalIds.zipWithIndex.foreach((e, i) =>
      b ++= SourceChecks.identifier(e, s"externalIds[$i]", w.findings, Some(OpenAlexKind.WORK))
    )
    b ++= SourceChecks.notBlank("venueText", w.venueText)
    b ++= SourceChecks.notBlank("abstractTextRef", w.abstractTextRef)
    w.authors.zipWithIndex.foreach { (a, i) =>
      val field = s"authors[$i]"
      if a.position != i + 1 then
        b += Checks.reject(
          FindingCode.AUTHOR_SEQUENCE_CORRUPT,
          field,
          s"position ${a.position} at index $i; positions must be 1..n in order"
        )
      b ++= SourceAuthor.validate(a, field, w.findings)
    }
    if w.authors.isEmpty && !w.findings.exists(_.code == FindingCode.NO_AUTHORS) then
      b += Checks.invariant("authors", "an authorless work must carry NO_AUTHORS")
    if w.authors.nonEmpty && w.findings.exists(_.code == FindingCode.NO_AUTHORS) then
      b += Checks.invariant("findings", "NO_AUTHORS on a work with authors")
    b ++= SourceChecks.annotateOnly(w.findings)
    b ++= SourceChecks.sourceProvenance(w.provenance, w.source, w.sourceRecordId)
    b.result()

  given codec: RecordCodec[SourceWork] = RecordCodec(SchemaVersion.SourceWork, rw, validate)

/** One ORCID employment (Phase 4, D-b): the organization name and its disambiguated identifier, raw
  * beside normalized.
  *
  *   - `organizationIdSource` / `organizationIdRaw`: ORCID `disambiguation-source` and
  *     `disambiguated-organization-identifier` exactly as given (both absent when ORCID has none,
  *     as for an undisambiguated organization).
  *   - `organizationId`: present only for a supported source, `ROR` (scheme ROR, [[Normalize.ror]])
  *     or `RINGGOLD` (scheme RINGGOLD, [[Normalize.ringgold]]); source names are matched exactly.
  *   - Any other source (for example GRID, FUNDREF, LEI), an ID without a source or a source
  *     without an ID keeps the raw values, has no `organizationId` and is annotated
  *     `ORGANIZATION_ID_MALFORMED`.
  */
final case class SourceEmployment(
    organizationName: Option[String] = None,
    organizationIdSource: Option[String] = None,
    organizationIdRaw: Option[String] = None,
    organizationId: Option[ExternalIdentifier] = None
)

object SourceEmployment:
  given ScholarJson.ReadWriter[SourceEmployment] = ScholarJson.macroRW

  val SchemeBySource: Map[String, IdentifierScheme] =
    Map("ROR" -> IdentifierScheme.ROR, "RINGGOLD" -> IdentifierScheme.RINGGOLD)

  private def malformed(field: String, detail: String) =
    ValidationFinding.of(FindingCode.ORGANIZATION_ID_MALFORMED, field, detail)

  /** Builds an employment from the raw ORCID values, with its ANNOTATE findings. */
  def of(
      organizationName: Option[String],
      organizationIdRaw: Option[String],
      organizationIdSource: Option[String],
      field: String,
      provenance: Provenance
  ): (SourceEmployment, Vector[ValidationFinding]) =
    val base = SourceEmployment(organizationName, organizationIdSource, organizationIdRaw)
    (organizationIdRaw, organizationIdSource) match
      case (None, None)           => (base, Vector.empty)
      case (Some(raw), Some(src)) =>
        SchemeBySource.get(src) match
          case Some(scheme) =>
            val idField = s"$field.organizationId"
            val (text, fs) =
              if scheme == IdentifierScheme.ROR then Normalize.ror(raw, idField)
              else Normalize.ringgold(raw, idField)
            val id = ExternalIdentifier(scheme, raw, text.value, provenance)
            (base.copy(organizationId = Some(id)), fs)
          case None =>
            val detail = s"unsupported disambiguation source '$src'"
            (base, Vector(malformed(s"$field.organizationIdSource", detail)))
      case (Some(_), None) =>
        val detail = "organization ID without a source"
        (base, Vector(malformed(s"$field.organizationIdSource", detail)))
      case (None, Some(_)) =>
        val detail = "source without an organization ID"
        (base, Vector(malformed(s"$field.organizationIdRaw", detail)))

  def validate(
      e: SourceEmployment,
      field: String,
      findings: Vector[ValidationFinding]
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= SourceChecks.notBlank(s"$field.organizationName", e.organizationName)
    val supported = e.organizationIdSource.flatMap(SchemeBySource.get)
    e.organizationId match
      case Some(id) =>
        val f = s"$field.organizationId"
        if !supported.contains(id.scheme) then
          b += Checks.invariant(f, "scheme must match a supported organizationIdSource")
        if !e.organizationIdRaw.contains(id.raw) then
          b += Checks.invariant(f, "raw must equal organizationIdRaw")
        b ++= SourceChecks.identifier(id, f, findings, None)
      case None =>
        if supported.nonEmpty && e.organizationIdRaw.nonEmpty then
          b += Checks.invariant(s"$field.organizationId", "a supported source needs an identifier")
        else if (e.organizationIdRaw.nonEmpty || e.organizationIdSource.nonEmpty) &&
          !findings.exists(f =>
            f.code == FindingCode.ORGANIZATION_ID_MALFORMED && f.field.startsWith(s"$field.")
          )
        then b += Checks.invariant(field, "an unusable organization ID must be annotated")
    b.result()

/** An ORCID person record (Phase 4, D-b), minimised per human ruling 7.
  *
  *   - `sourceRecordId`: `orcid:<iD as given>`; `orcid` keeps that raw iD and its normalized value
  *     ([[Normalize.orcid]]). A record without a valid iD is rejected (`MALFORMED_STABLE_ID`). In
  *     untyped StableRef positions the record is referenced as [[SourceRefs.person]]
  *     (`orcid-record:<iD>`), never `orcid:<iD>` (the ResearcherId form).
  *   - Names: ORCID `given-names`, `family-name`, `credit-name` as given.
  *   - `workDois`: the self DOIs as given, each normalized by [[Normalize.doi]]. A value that is
  *     not a DOI (for example the source-reported `11589/246923`) is KEPT raw with `value = None`
  *     and annotated `DOI_MALFORMED` at `workDois[i]`; it is never dropped or rewritten. No
  *     source-specific unescaping is applied (a LaTeX-escaped `\_` stays as given).
  */
final case class SourcePerson(
    sourceRecordId: SourceRecordId,
    orcid: SourceText,
    givenNames: Option[String] = None,
    familyName: Option[String] = None,
    creditName: Option[String] = None,
    workDois: Vector[SourceText],
    employments: Vector[SourceEmployment],
    findings: Vector[ValidationFinding],
    provenance: Provenance
):
  /** The person's StableRef, `orcid-record:<normalized iD>`. */
  def ref: Option[StableRef] = orcid.value.flatMap(o => SourceRefs.person(o).toOption)

object SourcePerson:
  given rw: ScholarJson.ReadWriter[SourcePerson] = ScholarJson.macroRW

  def validate(p: SourcePerson): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val ns = p.sourceRecordId.namespace
    if ns != SourceType.ORCID.namespace then
      b += Checks.invariant("sourceRecordId", "an ORCID person record must be orcid:<iD>")
    if p.sourceRecordId.value.substring(ns.length + 1) != p.orcid.raw then
      b += Checks.invariant("orcid", "orcid.raw must equal the native source record ID")
    if p.orcid.value.isEmpty then
      b += Checks.reject(FindingCode.MALFORMED_STABLE_ID, "orcid", "the record has no valid iD")
    else
      b ++= IdentifierRules.check(
        IdentifierScheme.ORCID,
        p.orcid.raw,
        p.orcid.value,
        "orcid",
        p.findings
      )
    b ++= SourceChecks.notBlank("givenNames", p.givenNames)
    b ++= SourceChecks.notBlank("familyName", p.familyName)
    b ++= SourceChecks.notBlank("creditName", p.creditName)
    p.workDois.zipWithIndex.foreach((d, i) =>
      b ++= IdentifierRules.check(IdentifierScheme.DOI, d.raw, d.value, s"workDois[$i]", p.findings)
    )
    p.employments.zipWithIndex.foreach((e, i) =>
      b ++= SourceEmployment.validate(e, s"employments[$i]", p.findings)
    )
    b ++= SourceChecks.annotateOnly(p.findings)
    b ++= SourceChecks.sourceProvenance(p.provenance, SourceType.ORCID, p.sourceRecordId)
    b.result()

  given codec: RecordCodec[SourcePerson] = RecordCodec(SchemaVersion.SourcePerson, rw, validate)

/** DBLP publication record types (DTD element names, `element`) that yield a [[WorkRecord]]. */
enum DblpRecordType(val element: String):
  case ARTICLE extends DblpRecordType("article")
  case INPROCEEDINGS extends DblpRecordType("inproceedings")
  case PROCEEDINGS extends DblpRecordType("proceedings")
  case BOOK extends DblpRecordType("book")
  case INCOLLECTION extends DblpRecordType("incollection")
  case PHDTHESIS extends DblpRecordType("phdthesis")
  case MASTERSTHESIS extends DblpRecordType("mastersthesis")
  case DATA extends DblpRecordType("data")

object DblpRecordType:
  given ScholarJson.ReadWriter[DblpRecordType] =
    ScholarJson.enumReadWriter("DblpRecordType", DblpRecordType.values)

  def fromElement(element: String): Option[DblpRecordType] = values.find(_.element == element)

/** DBLP record detail kept in a versioned sidecar keyed by the DBLP WorkId (Phase 4, D-f), so that
  * [[WorkRecord]] v1 and its goldens stay unchanged. `workId == sourceRecordId == dblp:<key>`.
  *
  *   - `recordType`: the record's element name;
  *   - `booktitle`, `journal`: venue text as given;
  *   - `ee`: electronic-edition URLs and `urls`: `<url>` values, as given, in source order;
  *   - `crossref`: the dblp `crossref` key (the parent proceedings record) as given.
  *
  * [[venueText]] (booktitle, else journal) is the DBLP venue text used by candidate signatures.
  */
final case class DblpWorkMetadata(
    workId: WorkId,
    sourceRecordId: SourceRecordId,
    recordType: DblpRecordType,
    booktitle: Option[String] = None,
    journal: Option[String] = None,
    ee: Vector[String],
    urls: Vector[String],
    crossref: Option[String] = None,
    provenance: Provenance
):
  def venueText: Option[String] = booktitle.orElse(journal)

object DblpWorkMetadata:
  given rw: ScholarJson.ReadWriter[DblpWorkMetadata] = ScholarJson.macroRW

  def validate(m: DblpWorkMetadata): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if m.workId.value != m.sourceRecordId.value then
      b += Checks.invariant("workId", "workId must equal the DBLP source record ID")
    b ++= SourceChecks.notBlank("booktitle", m.booktitle)
    b ++= SourceChecks.notBlank("journal", m.journal)
    b ++= SourceChecks.notBlank("crossref", m.crossref)
    m.ee.zipWithIndex.foreach((u, i) => if u.isBlank then b += Checks.invariant(s"ee[$i]", "blank"))
    m.urls.zipWithIndex.foreach((u, i) =>
      if u.isBlank then b += Checks.invariant(s"urls[$i]", "blank")
    )
    b ++= SourceChecks.sourceProvenance(m.provenance, SourceType.DBLP, m.sourceRecordId)
    b.result()

  given codec: RecordCodec[DblpWorkMetadata] =
    RecordCodec(SchemaVersion.DblpWorkMetadata, rw, validate)
