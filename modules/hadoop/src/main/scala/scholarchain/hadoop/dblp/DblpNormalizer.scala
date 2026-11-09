package scholarchain.hadoop.dblp

import java.util.Locale

import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.id.{AuthorMentionId, RunId, SourceRecordId, WorkId}
import scholarchain.core.model.{AuthorMention, DblpRecordType, DblpWorkMetadata}
import scholarchain.core.model.{ExternalIdentifier, WorkRecord}
import scholarchain.core.provenance.Provenance
import scholarchain.core.validation.{FindingCode, IdentifierRules, Normalize, SourceText}
import scholarchain.core.validation.{ValidationFinding, YearPolicy}

/** Per-run normalization context. `step` names the producing job (for example
  * `hadoop.dblp-xml-extract`); `stepVersion` includes the core `Normalize.Version`.
  */
final case class NormalizeContext(
    snapshot: String,
    step: String,
    stepVersion: String,
    runId: RunId,
    yearPolicy: YearPolicy,
    largeTeamThreshold: Int
)

/** DBLP raw record -> core `WorkRecord` (with its `AuthorMention`s) and the core `DblpWorkMetadata`
  * sidecar, using only core types and core normalization rules. A `Left` holds REJECT findings; a
  * `Right` carries ANNOTATE findings only.
  *
  * Source mapping (hadoop's responsibility, not a domain policy):
  *   - work identity: `dblp:<key>` (core WorkId); a missing key is `MISSING_SOURCE_ID`, a key that
  *     violates the stable-ID grammar is `MALFORMED_STABLE_ID`;
  *   - `doi`: the first `ee` link with a doi.org resolver prefix (core `Normalize.doi`); further
  *     DOI links become `externalIds` of scheme DOI;
  *   - `arxivId`: the first `ee` link of the form `http(s)://arxiv.org/abs/<id>`;
  *   - authors: `author` elements in order (editors are not authors); the `orcid` attribute becomes
  *     an ORCID ExternalIdentifier, a SPARQL `creator` IRI a DBLP_PID ExternalIdentifier, each
  *     normalized by the core rule of its scheme (`IdentifierRules`);
  *   - no researcher identity is created or implied.
  */
object DblpNormalizer:
  private val DoiResolvers =
    Vector("https://doi.org/", "http://doi.org/", "https://dx.doi.org/", "http://dx.doi.org/")
  private val ArxivAbs = Vector("https://arxiv.org/abs/", "http://arxiv.org/abs/")

  def isDoiLink(ee: String): Boolean =
    val t = ee.trim.toLowerCase(Locale.ROOT)
    DoiResolvers.exists(t.startsWith)

  def arxivIdOf(ee: String): Option[String] =
    val t = ee.trim
    ArxivAbs
      .find(p => t.regionMatches(true, 0, p, 0, p.length))
      .map(p => t.substring(p.length))
      .filter(_.nonEmpty)

  /** An identifier normalized by the core rule of its scheme (raw kept; no rule: not normalized).
    */
  def identifier(
      scheme: IdentifierScheme,
      raw: String,
      field: String,
      prov: Provenance
  ): (ExternalIdentifier, Vector[ValidationFinding]) =
    IdentifierRules.normalize(scheme, raw, field) match
      case Some((text, findings)) => (ExternalIdentifier(scheme, raw, text.value, prov), findings)
      case None                   => (ExternalIdentifier(scheme, raw, None, prov), Vector.empty)

  def provenance(srcId: SourceRecordId, ctx: NormalizeContext): Provenance =
    Provenance(
      sourceType = SourceType.DBLP,
      sourceRecordId = Some(srcId),
      snapshot = Some(ctx.snapshot),
      inputRunIds = Vector.empty,
      step = ctx.step,
      stepVersion = ctx.stepVersion,
      runId = ctx.runId
    )

  def toWork(
      raw: DblpRawRecord,
      ctx: NormalizeContext
  ): Either[Vector[ValidationFinding], WorkRecord] =
    raw.key.filter(_.nonEmpty) match
      case None =>
        Left(
          Vector(
            ValidationFinding.of(
              FindingCode.MISSING_SOURCE_ID,
              "key",
              s"${raw.recordType} record has no key"
            )
          )
        )
      case Some(key) =>
        val ids =
          for
            workId <- WorkId.dblp(key)
            srcId <- SourceRecordId.of(SourceType.DBLP, key)
          yield (workId, srcId)
        ids match
          case Left(err) =>
            Left(Vector(ValidationFinding.of(FindingCode.MALFORMED_STABLE_ID, "key", err)))
          case Right((workId, srcId)) => build(raw, workId, srcId, ctx)

  /** The DBLP metadata sidecar of an accepted work (blank values are not carried). */
  def metadata(
      raw: DblpRawRecord,
      work: WorkRecord
  ): Either[Vector[ValidationFinding], DblpWorkMetadata] =
    DblpRecordType.fromElement(raw.recordType) match
      case None =>
        Left(
          Vector(
            ValidationFinding.of(
              FindingCode.INVARIANT_VIOLATED,
              "recordType",
              s"'${raw.recordType}' is not a DBLP publication record type"
            )
          )
        )
      case Some(t) =>
        val m = DblpWorkMetadata(
          workId = work.workId,
          sourceRecordId = work.sourceRecordId,
          recordType = t,
          booktitle = raw.booktitle.filterNot(_.isBlank),
          journal = raw.journal.filterNot(_.isBlank),
          ee = raw.ee.filterNot(_.isBlank),
          urls = raw.urls.filterNot(_.isBlank),
          crossref = raw.crossref.filterNot(_.isBlank),
          provenance = work.provenance
        )
        val rejects = DblpWorkMetadata.validate(m).filter(_.rejects)
        if rejects.nonEmpty then Left(rejects) else Right(m)

  private def build(
      raw: DblpRawRecord,
      workId: WorkId,
      srcId: SourceRecordId,
      ctx: NormalizeContext
  ): Either[Vector[ValidationFinding], WorkRecord] =
    val prov = provenance(srcId, ctx)
    val title = raw.title.getOrElse("")
    val blankAuthor = raw.authors.indexWhere(_.name.isBlank)
    if title.isBlank then
      Left(
        Vector(
          ValidationFinding.of(FindingCode.MISSING_TITLE, "title", "title is missing or blank")
        )
      )
    else if blankAuthor >= 0 then
      Left(
        Vector(
          ValidationFinding.of(
            FindingCode.AUTHOR_SEQUENCE_CORRUPT,
            s"authors[$blankAuthor]",
            "blank author name inside a non-empty author list"
          )
        )
      )
    else
      val (year, yearFindings) = Normalize.year(raw.year, ctx.yearPolicy)
      val doiLinks = raw.ee.filter(isDoiLink)
      val (doi, doiFindings) = doiLinks.headOption match
        case Some(link) =>
          val (t, f) = Normalize.doi(link, "doi")
          (Some(t), f)
        case None => (Option.empty[SourceText], Vector.empty[ValidationFinding])
      val (arxiv, arxivFindings) = raw.ee.flatMap(arxivIdOf).headOption match
        case Some(id) =>
          val (t, f) = Normalize.arxiv(id, "arxivId")
          (Some(t), f)
        case None => (Option.empty[SourceText], Vector.empty[ValidationFinding])
      val extraDois = doiLinks.drop(1).zipWithIndex.map { (link, i) =>
        identifier(IdentifierScheme.DOI, link, s"externalIds[$i]", prov)
      }
      val mentions = raw.authors.zipWithIndex.map { (a, i) =>
        AuthorMentionId.of(workId, i + 1).map { mid =>
          // field index j of sourceAuthorIds: the pid first, then the ORCID
          val pid = a.pid.toVector.map(p =>
            identifier(IdentifierScheme.DBLP_PID, p, s"authors[$i].sourceAuthorIds[0]", prov)
          )
          val orcid = a.orcid.toVector.map(o =>
            identifier(IdentifierScheme.ORCID, o, s"authors[$i].sourceAuthorIds[${pid.size}]", prov)
          )
          val mention = AuthorMention(
            mentionId = mid,
            workId = workId,
            position = i + 1,
            name = a.name,
            normalizedName = Normalize.name(a.name),
            sourceAuthorIds = (pid ++ orcid).map(_._1),
            provenance = prov
          )
          (mention, (pid ++ orcid).flatMap(_._2))
        }
      }
      mentions.collectFirst { case Left(err) => err } match
        case Some(err) =>
          Left(Vector(ValidationFinding.of(FindingCode.AUTHOR_SEQUENCE_CORRUPT, "authors", err)))
        case None =>
          val built = mentions.collect { case Right(m) => m }
          val authors = built.map(_._1)
          val authorFindings =
            built.flatMap(_._2) ++
              Normalize.authorList(authors.map(_.normalizedName)) ++
              Normalize.teamSize(authors.size, ctx.largeTeamThreshold)
          val work = WorkRecord(
            workId = workId,
            source = SourceType.DBLP,
            sourceRecordId = srcId,
            title = title,
            normalizedTitle = Normalize.title(title),
            year = year,
            venueId = None,
            doi = doi,
            arxivId = arxiv,
            authors = authors,
            externalIds = extraDois.map(_._1),
            abstractTextRef = None,
            findings = yearFindings ++ doiFindings ++ arxivFindings ++ extraDois.flatMap(_._2) ++
              authorFindings,
            provenance = prov
          )
          val rejects = WorkRecord.validate(work).filter(_.rejects)
          if rejects.nonEmpty then Left(rejects) else Right(work)
