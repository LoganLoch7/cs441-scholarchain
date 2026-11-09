package scholarchain.hadoop.sources

import scala.util.Try

import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.id.{OpenAlexId, OpenAlexKind, RunId, SourceRecordId, StableRef}
import scholarchain.core.model.{ExternalIdentifier, Institution, SourceAuthor, SourceEmployment}
import scholarchain.core.model.{SourcePerson, SourceWork}
import scholarchain.core.provenance.Provenance
import scholarchain.core.validation.{FindingCode, IdentifierRules, Normalize, SourceText}
import scholarchain.core.validation.{ValidationFinding, YearPolicy}

/** Per-source normalization context (one source snapshot of one run). */
final case class SourceContext(
    source: SourceType,
    snapshot: String,
    step: String,
    stepVersion: String,
    runId: RunId,
    yearPolicy: YearPolicy,
    largeTeamThreshold: Int
)

/** Source item -> core Phase 4 source records (SourceWork, SourcePerson, Institution), using only
  * core types and core normalization rules. A `Left` holds REJECT findings. These are field
  * mappings of the committed API-response samples (the schema notes under datasets/schemas), not
  * domain policy.
  */
object SourceNormalizers:
  private type Findings = Vector[ValidationFinding]

  /** A non-null, non-blank string at `path` (JSON null and blank are absent). */
  def str(v: ujson.Value, path: String*): Option[String] =
    Try(path.foldLeft(v)((x, k) => x(k))).toOption
      .flatMap(_.strOpt)
      .filterNot(_.isBlank)

  def arr(v: ujson.Value, path: String*): Vector[ujson.Value] =
    Try(path.foldLeft(v)((x, k) => x(k))).toOption
      .flatMap(_.arrOpt)
      .map(_.toVector)
      .getOrElse(
        Vector.empty
      )

  private def reject(code: FindingCode, field: String, detail: String): Findings =
    Vector(ValidationFinding.of(code, field, detail))

  private def provenance(ctx: SourceContext, srid: SourceRecordId): Provenance =
    Provenance(
      sourceType = ctx.source,
      sourceRecordId = Some(srid),
      snapshot = Some(ctx.snapshot),
      inputRunIds = Vector.empty,
      step = ctx.step,
      stepVersion = ctx.stepVersion,
      runId = ctx.runId
    )

  private def identifier(
      scheme: IdentifierScheme,
      raw: String,
      field: String,
      prov: Provenance,
      kind: Option[OpenAlexKind] = None
  ): (ExternalIdentifier, Findings) =
    IdentifierRules.normalize(scheme, raw, field, kind) match
      case Some((t, f)) => (ExternalIdentifier(scheme, raw, t.value, prov), f)
      case None         => (ExternalIdentifier(scheme, raw, None, prov), Vector.empty)

  private def yearOf(raw: Option[String], ctx: SourceContext) = Normalize.year(raw, ctx.yearPolicy)

  private def teamFindings(names: Vector[String], ctx: SourceContext): Findings =
    Normalize.authorList(names) ++ Normalize.teamSize(names.size, ctx.largeTeamThreshold)

  private def checked(w: SourceWork): Either[Findings, SourceWork] =
    val rejects = SourceWork.validate(w).filter(_.rejects)
    if rejects.nonEmpty then Left(rejects) else Right(w)

  /** Numbers and strings as source text (OpenAlex `publication_year` is a JSON number). */
  private def numberOrString(v: ujson.Value, path: String*): Option[String] =
    Try(path.foldLeft(v)((x, k) => x(k))).toOption.flatMap {
      case ujson.Num(n) if n.isWhole  => Some(n.toLong.toString)
      case ujson.Str(s) if !s.isBlank => Some(s)
      case _                          => None
    }

  /** One OpenAlex work object -> SourceWork plus the Institution records it names. */
  def openAlexWork(
      w: ujson.Value,
      ctx: SourceContext
  ): Either[Findings, (SourceWork, Vector[Institution])] =
    str(w, "id") match
      case None => Left(reject(FindingCode.MISSING_SOURCE_ID, "id", "OpenAlex work without id"))
      case Some(rawId) =>
        OpenAlexId
          .normalize(rawId)
          .filter(n => OpenAlexId.kindOf(n).contains(OpenAlexKind.WORK))
          .toRight(reject(FindingCode.MALFORMED_STABLE_ID, "id", s"'${rawId.take(80)}'"))
          .flatMap(short =>
            SourceRecordId
              .of(SourceType.OPENALEX, short)
              .left
              .map(e => reject(FindingCode.MALFORMED_STABLE_ID, "id", e))
          )
          .flatMap(srid => openAlexBody(w, rawId, srid, ctx))

  private def openAlexBody(
      w: ujson.Value,
      rawId: String,
      srid: SourceRecordId,
      ctx: SourceContext
  ): Either[Findings, (SourceWork, Vector[Institution])] =
    val prov = provenance(ctx, srid)
    val title = str(w, "display_name").getOrElse("")
    val authorships = arr(w, "authorships")
    val blank = authorships.indexWhere(a => str(a, "author", "display_name").isEmpty)
    if title.isBlank then Left(reject(FindingCode.MISSING_TITLE, "title", "display_name is blank"))
    else if blank >= 0 then
      Left(reject(FindingCode.AUTHOR_SEQUENCE_CORRUPT, s"authors[$blank]", "author without name"))
    else
      val (year, yearF) = yearOf(numberOrString(w, "publication_year"), ctx)
      val (doi, doiF) = str(w, "doi").map(d => Normalize.doi(d, "doi")) match
        case Some((t, f)) => (Some(t), f)
        case None         => (Option.empty[SourceText], Vector.empty)
      val (workId, workIdF) =
        identifier(
          IdentifierScheme.OPENALEX,
          rawId,
          "externalIds[0]",
          prov,
          Some(OpenAlexKind.WORK)
        )
      val built = authorships.zipWithIndex.map { (a, i) =>
        val ids = Vector(
          str(a, "author", "id").map(r =>
            (IdentifierScheme.OPENALEX, r, Some(OpenAlexKind.AUTHOR))
          ),
          str(a, "author", "orcid").map(r => (IdentifierScheme.ORCID, r, None))
        ).flatten.zipWithIndex.map { case ((s, r, k), j) =>
          identifier(s, r, s"authors[$i].sourceAuthorIds[$j]", prov, k)
        }
        val insts = arr(a, "institutions")
        val affRaw = insts.flatMap(inst =>
          Vector(
            str(inst, "id").map(r =>
              (IdentifierScheme.OPENALEX, r, Some(OpenAlexKind.INSTITUTION))
            ),
            str(inst, "ror").map(r => (IdentifierScheme.ROR, r, None))
          ).flatten
        )
        val affs = affRaw.zipWithIndex.map { case ((s, r, k), j) =>
          identifier(s, r, s"authors[$i].affiliations[$j]", prov, k)
        }
        val name = str(a, "author", "display_name").getOrElse("")
        val author = SourceAuthor(
          position = i + 1,
          name = name,
          normalizedName = Normalize.name(name),
          sourceAuthorIds = ids.map(_._1),
          affiliations = affs.map(_._1),
          rawAffiliations = arr(a, "raw_affiliation_strings").flatMap(_.strOpt),
          rawName = str(a, "raw_author_name")
        )
        (author, ids.flatMap(_._2) ++ affs.flatMap(_._2), insts)
      }
      val authors = built.map(_._1)
      val work = SourceWork(
        sourceRecordId = srid,
        source = SourceType.OPENALEX,
        title = title,
        normalizedTitle = Normalize.title(title),
        year = year,
        doi = doi,
        externalIds = Vector(workId),
        venueText = str(w, "primary_location", "source", "display_name"),
        authors = authors,
        findings = yearF ++ doiF ++ workIdF ++ built.flatMap(_._2) ++
          teamFindings(authors.map(_.normalizedName), ctx),
        provenance = prov
      )
      checked(work).map(ok => (ok, built.flatMap(_._3).flatMap(institution(_, ctx)).distinct))

  /** An OpenAlex institution object -> Institution (`openalex:<I ID>`), when it has a valid ID and
    * a name; otherwise None (the caller counts it).
    */
  def institution(inst: ujson.Value, ctx: SourceContext): Option[Institution] =
    for
      rawId <- str(inst, "id")
      short <- OpenAlexId.normalize(rawId)
      if OpenAlexId.kindOf(short).contains(OpenAlexKind.INSTITUTION)
      name <- str(inst, "display_name")
      srid <- SourceRecordId.of(SourceType.OPENALEX, short).toOption
      ref <- StableRef.parse(srid.value).toOption
      prov = provenance(ctx, srid)
      ids = Vector(
        Some(
          identifier(
            IdentifierScheme.OPENALEX,
            rawId,
            "externalIds[0]",
            prov,
            Some(OpenAlexKind.INSTITUTION)
          )
        ),
        str(inst, "ror").map(r => identifier(IdentifierScheme.ROR, r, "externalIds[1]", prov))
      ).flatten.map(_._1)
      i = Institution(ref, name, Normalize.name(name), str(inst, "country_code"), ids, prov)
      if Institution.codec.validate(i).forall(!_.rejects)
    yield i

  /** One Crossref work item -> SourceWork (`crossref:<DOI as given>`). */
  def crossrefWork(item: ujson.Value, ctx: SourceContext): Either[Findings, SourceWork] =
    str(item, "DOI") match
      case None => Left(reject(FindingCode.MISSING_SOURCE_ID, "DOI", "Crossref item without DOI"))
      case Some(doiRaw) =>
        SourceRecordId
          .of(SourceType.CROSSREF, doiRaw)
          .left
          .map(e => reject(FindingCode.MALFORMED_STABLE_ID, "DOI", e))
          .flatMap(srid => crossrefBody(item, doiRaw, srid, ctx))

  private def crossrefBody(
      item: ujson.Value,
      doiRaw: String,
      srid: SourceRecordId,
      ctx: SourceContext
  ): Either[Findings, SourceWork] =
    val prov = provenance(ctx, srid)
    val title = arr(item, "title").flatMap(_.strOpt).find(!_.isBlank).getOrElse("")
    val people = arr(item, "author")
    def nameOf(a: ujson.Value): Option[String] =
      str(a, "family") match
        case Some(f) => Some(str(a, "given").fold(f)(g => s"$g $f"))
        case None    => str(a, "name")
    val blank = people.indexWhere(a => nameOf(a).isEmpty)
    if title.isBlank then Left(reject(FindingCode.MISSING_TITLE, "title", "title is missing"))
    else if blank >= 0 then
      Left(reject(FindingCode.AUTHOR_SEQUENCE_CORRUPT, s"authors[$blank]", "author without name"))
    else
      val yearRaw = Try(item("issued")("date-parts")(0)(0)).toOption.flatMap {
        case ujson.Num(n) if n.isWhole => Some(n.toLong.toString)
        case _                         => None
      }
      val (year, yearF) = yearOf(yearRaw, ctx)
      val (doi, doiF) = Normalize.doi(doiRaw, "doi")
      val built = people.zipWithIndex.map { (a, i) =>
        val ids = str(a, "ORCID").toVector.map(r =>
          identifier(IdentifierScheme.ORCID, r, s"authors[$i].sourceAuthorIds[0]", prov)
        )
        val family = str(a, "family")
        val name = nameOf(a).getOrElse("")
        val author = SourceAuthor(
          position = i + 1,
          name = name,
          normalizedName = Normalize.name(name),
          sourceAuthorIds = ids.map(_._1),
          affiliations = Vector.empty,
          rawAffiliations = arr(a, "affiliation").flatMap(x => str(x, "name")),
          givenName = family.flatMap(_ => str(a, "given")),
          familyName = family
        )
        (author, ids.flatMap(_._2))
      }
      val authors = built.map(_._1)
      checked(
        SourceWork(
          sourceRecordId = srid,
          source = SourceType.CROSSREF,
          title = title,
          normalizedTitle = Normalize.title(title),
          year = year,
          doi = Some(doi),
          externalIds = Vector.empty,
          venueText = arr(item, "container-title").flatMap(_.strOpt).find(!_.isBlank),
          authors = authors,
          findings = yearF ++ doiF ++ built.flatMap(_._2) ++
            teamFindings(authors.map(_.normalizedName), ctx),
          provenance = prov
        )
      )

  /** One record of the minimised ORCID sample -> SourcePerson (`orcid:<iD as given>`). */
  def orcidPerson(rec: ujson.Value, ctx: SourceContext): Either[Findings, SourcePerson] =
    str(rec, "orcid") match
      case None      => Left(reject(FindingCode.MISSING_SOURCE_ID, "orcid", "record without iD"))
      case Some(raw) =>
        SourceRecordId
          .of(SourceType.ORCID, raw)
          .left
          .map(e => reject(FindingCode.MALFORMED_STABLE_ID, "orcid", e))
          .flatMap { srid =>
            val prov = provenance(ctx, srid)
            val (orcid, orcidF) = Normalize.orcid(raw, "orcid")
            val dois = arr(rec, "work_dois").flatMap(_.strOpt).zipWithIndex.map { (d, i) =>
              Normalize.doi(d, s"workDois[$i]")
            }
            val employments = arr(rec, "employments").zipWithIndex.map { (e, i) =>
              SourceEmployment.of(
                str(e, "organization_name"),
                str(e, "organization_id"),
                str(e, "organization_id_source"),
                s"employments[$i]",
                prov
              )
            }
            val person = SourcePerson(
              sourceRecordId = srid,
              orcid = orcid,
              givenNames = str(rec, "name", "given_names"),
              familyName = str(rec, "name", "family_name"),
              creditName = str(rec, "name", "credit_name"),
              workDois = dois.map(_._1),
              employments = employments.map(_._1),
              findings = orcidF ++ dois.flatMap(_._2) ++ employments.flatMap(_._2),
              provenance = prov
            )
            val rejects = SourcePerson.validate(person).filter(_.rejects)
            if rejects.nonEmpty then Left(rejects) else Right(person)
          }
