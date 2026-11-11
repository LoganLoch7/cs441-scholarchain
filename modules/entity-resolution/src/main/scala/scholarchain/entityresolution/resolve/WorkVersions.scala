package scholarchain.entityresolution.resolve

import scholarchain.core.blocking.{CandidateSignature, RefKind}
import scholarchain.core.model.{DblpRecordType, DblpWorkMetadata}

/** How strongly two work records are evidenced to be DISTINCT publication objects (work-version
  * semantics v1, introduced in p0r3; publication-type rules as revised in p0r6, in force unchanged
  * under p0r7, which only renames the provisional rule's LLM rule strings; SPEC.md sections 24.3,
  * 24.10, 24.11, 25.2 and 26.3).
  */
enum VersionLevel:
  /** No version evidence: the ordinary rules decide. */
  case NONE

  /** Partial publication-type evidence: the pair is never ACCEPTED (UNRESOLVED,
    * `WORK_VERSION_POSSIBLE`).
    */
  case POSSIBLE

  /** Established publication-type distinction: the pair is REJECTED (`WORK_VERSION_DISTINCT`) on
    * every path.
    */
  case DISTINCT

  /** p0r6: the documented PROVISIONAL rule "year AND venue disagree" (with a highly similar title
    * and no exact-identifier match). It is NOT established version identity: the pair is only never
    * ACCEPTED (UNRESOLVED, `WORK_YEAR_AND_VENUE_DISAGREE`).
    */
  case YEAR_AND_VENUE

final case class VersionEvidence(
    level: VersionLevel,
    reason: String,
    /** p0r6: the publication-type evidence of both sides (`publication-type:a:...`, `...:b:...`).
      */
    evidence: Vector[String] = Vector.empty
):
  def present: Boolean = level != VersionLevel.NONE

  def code: Option[String] = level match
    case VersionLevel.NONE           => None
    case VersionLevel.POSSIBLE       => Some("WORK_VERSION_POSSIBLE")
    case VersionLevel.DISTINCT       => Some("WORK_VERSION_DISTINCT")
    case VersionLevel.YEAR_AND_VENUE => Some("WORK_YEAR_AND_VENUE_DISAGREE")

  /** The rule family (p0r7, ER-8 m3): `work-provisional` for the provisional year-and-venue rule,
    * which is NOT established version identity, so none of its rule strings says "work-version";
    * `work-version` for the publication-type levels (DISTINCT, POSSIBLE).
    */
  def family: String =
    if level == VersionLevel.YEAR_AND_VENUE then "work-provisional" else "work-version"

  def rule: Option[String] = level match
    case VersionLevel.NONE           => None
    case VersionLevel.YEAR_AND_VENUE => Some(s"guard.$family:$reason")
    case l                           => Some(s"guard.$family:${l.toString.toLowerCase}:$reason")

  /** The rule recorded when the pair is kept out of the LLM band (p0r7: provisional pairs record
    * `llm:not-sent:work-provisional`, publication-type pairs `llm:not-sent:work-version`).
    */
  def notSentRule: String = s"llm:not-sent:$family"

  /** The rule recorded when an LLM accept is overridden (defense in depth; p0r7 names the
    * provisional case `guard.work-provisional:llm-accept-overridden`).
    */
  def llmOverrideRule: String = s"guard.$family:llm-accept-overridden"

  /** Every rule to record: the guard rule, then the evidence of both sides. */
  def rules: Vector[String] = rule.toVector ++ evidence

object VersionEvidence:
  val Absent: VersionEvidence = VersionEvidence(VersionLevel.NONE, "")

/** Record-level publication-type facts of a work record that its signature does not carry (p0r6,
  * SPEC.md section 25.2): the DBLP record classification from the DBLP sidecar
  * (`dblp-work-metadata`). Source works (OpenAlex, Crossref) carry no record type in the core
  * contract (`SourceWork` v1), so for them only identifiers are publication-type evidence.
  */
final case class RecordEvidence(
    dblpRecordType: Option[DblpRecordType] = None,
    dblpJournal: Option[String] = None
)

object RecordEvidence:
  val Empty: RecordEvidence = RecordEvidence()

  def of(m: DblpWorkMetadata): RecordEvidence =
    RecordEvidence(Some(m.recordType), m.journal.map(_.trim).filter(_.nonEmpty))

/** The publication-type class of one work record (p0r6, SPEC.md section 25.2). `preprint` and
  * `published` are the ESTABLISHED classes; `tags` lists the evidence found (also when no class is
  * established).
  */
final case class PublicationType(
    preprintIds: Vector[String],
    preprintRecord: Vector[String],
    publisherDoi: Boolean,
    publishedRecord: Vector[String],
    venuePreprintLabel: Boolean,
    venuePublishedLabel: Boolean
):
  def preprintIdOrRecord: Boolean = preprintIds.nonEmpty || preprintRecord.nonEmpty
  def publishedIdOrRecord: Boolean = publisherDoi || publishedRecord.nonEmpty

  /** Established preprint: preprint evidence (identifier or record) and NO published evidence. */
  def preprint: Boolean = preprintIdOrRecord && !publishedIdOrRecord

  /** Established published: published evidence and no contradicting preprint evidence. A record
    * with a publisher DOI that also lists an arXiv ID is published (the publisher DOI names the
    * published object); a published DBLP record type alone is published only when the record
    * carries no preprint-only identifier; a preprint RECORD (DBLP CoRR) is never published.
    */
  def published: Boolean =
    publishedIdOrRecord && preprintRecord.isEmpty && (publisherDoi || preprintIds.isEmpty)

  /** Contradictory evidence (for example a DBLP `inproceedings` record whose only identifier is an
    * arXiv ID, or a CoRR record with a publisher DOI): no class is established; it counts as
    * partial evidence on both sides for the POSSIBLE rule.
    */
  def mixed: Boolean = !preprint && !published && preprintIdOrRecord && publishedIdOrRecord

  def established: Option[String] =
    if preprint then Some("preprint") else if published then Some("published") else None

  def tags: Vector[String] =
    preprintIds ++ preprintRecord ++ Option.when(publisherDoi)("publisher-doi").toVector ++
      publishedRecord ++ Option.when(venuePreprintLabel)("venue-label:preprint").toVector ++
      Option.when(venuePublishedLabel)("venue-label:published").toVector

  def rendered(side: String): String =
    s"publication-type:$side:${established.getOrElse(if mixed then "mixed" else "none")}" +
      (if tags.isEmpty then "" else tags.mkString("[", ",", "]"))

/** Work-version semantics v1 (SPEC.md sections 24.3 and 25.2). Distinct publication objects are
  * distinct works: a preprint and its published article; a conference paper and its extended
  * journal article. arXiv revisions of one arXiv base are ONE preprint work, and formatting
  * differences or duplicate catalog records of one publication never create distinct works.
  * Identifiers, record classifications and venue labels are evidence, not infallible truth.
  *
  * Publication-type evidence (p0r6, the exact list):
  *   - preprint by identifier: an arXiv identifier (signature arXiv IDs, a DataCite
  *     `10.48550/arxiv.*` DOI, an arxiv.org repository URL) or a preprint-server DOI
  *     ([[PreprintDoiPrefixes]]);
  *   - preprint by record: a DBLP record whose key is `journals/corr/...`, or whose DBLP sidecar
  *     classifies it as an `article` in the journal `CoRR`;
  *   - published by identifier: a publisher DOI (any other DOI);
  *   - published by record: a DBLP record (not CoRR) whose sidecar record type is `inproceedings`,
  *     `article`, `incollection` or `book`;
  *   - venue labels (weak, never establish a class): a venue text with a preprint token
  *     ([[PreprintVenueTokens]]) or any other venue text, on a record with no DOI, no arXiv ID and
  *     no DBLP record class.
  *
  * Classes: ESTABLISHED preprint = preprint evidence and no published evidence; ESTABLISHED
  * published = published evidence without contradicting preprint evidence (see
  * [[PublicationType.published]]); MIXED = both, contradictory: never established.
  *
  * Levels:
  *   - DISTINCT: one side ESTABLISHED preprint, the other ESTABLISHED published, WHATEVER the title
  *     similarity (the reason records the title band). REJECTED on every path.
  *   - POSSIBLE (only with `title.tokenJaccard` >= 0.9): one side preprint (established, mixed or
  *     by venue label), the other published (established, mixed or by venue label), not both
  *     established.
  *   - YEAR_AND_VENUE (provisional rule; only with `title.tokenJaccard` >= 0.9 and no exact-ID
  *     match): `year.absDiff` >= 1 AND `venue.tokenJaccard` < 0.1, both present.
  *   - NONE otherwise. An arXiv record and a preprint-server-DOI record are BOTH preprints: they
  *     are never automatically distinct and never automatically one (the ordinary rules decide).
  *     Year or venue disagreement alone establishes nothing. A missing feature establishes nothing.
  *     Two different publisher DOIs stay an authoritative DOI CONFLICT (decided first).
  */
object WorkVersions:
  /** DOI prefixes of preprint servers (DataCite arXiv DOIs `10.48550/arxiv.*` are mapped to the
    * arXiv scheme before this check): bioRxiv/medRxiv, SSRN, Research Square, Preprints.org,
    * TechRxiv, OSF preprint services.
    */
  val PreprintDoiPrefixes: Vector[String] = Vector(
    "10.1101/",
    "10.2139/",
    "10.21203/",
    "10.20944/",
    "10.36227/",
    "10.31219/",
    "10.31234/",
    "10.31235/",
    "10.31222/"
  )

  /** Venue-label tokens of preprint venues (weak evidence only). */
  val PreprintVenueTokens: Set[String] =
    Set("corr", "arxiv", "biorxiv", "medrxiv", "ssrn", "techrxiv", "preprint", "preprints")

  /** DBLP record types that classify a non-CoRR DBLP record as a published object. */
  val PublishedDblpRecordTypes: Set[DblpRecordType] = Set(
    DblpRecordType.INPROCEEDINGS,
    DblpRecordType.ARTICLE,
    DblpRecordType.INCOLLECTION,
    DblpRecordType.BOOK
  )

  def isPreprintDoi(doi: String): Boolean = PreprintDoiPrefixes.exists(doi.startsWith)

  /** Whether two sides' disjoint DOI sets are one side's preprint-server DOIs only against the
    * other side's publisher DOI(s): evidence of two publication objects (SPEC.md section 24.3), not
    * an authoritative identity conflict. Two different publisher DOIs are never this.
    */
  def doiDisjointnessIsVersion(a: SideIds, b: SideIds): Boolean =
    def preprintOnly(s: SideIds) =
      s.get(ErScheme.DOI).nonEmpty && s.get(ErScheme.DOI).forall(isPreprintDoi)
    def hasPublisher(s: SideIds) = s.get(ErScheme.DOI).exists(d => !isPreprintDoi(d))
    (preprintOnly(a) && hasPublisher(b)) || (preprintOnly(b) && hasPublisher(a))

  private def tokens(s: String): Set[String] =
    s.toLowerCase.split("[^a-z0-9]+").iterator.filter(_.nonEmpty).toSet

  /** The publication-type evidence of one work record (p0r6). */
  def publicationType(
      sig: CandidateSignature,
      ids: SideIds,
      rec: RecordEvidence = RecordEvidence.Empty
  ): PublicationType =
    val dois = ids.get(ErScheme.DOI)
    val arxiv = ids.get(ErScheme.ARXIV)
    val isDblp = sig.work.exists(_.refKind == RefKind.DBLP_WORK)
    val corrKey = isDblp && sig.ref.value.startsWith("dblp:journals/corr/")
    val corrJournal = isDblp && rec.dblpRecordType.contains(DblpRecordType.ARTICLE) &&
      rec.dblpJournal.exists(_.equalsIgnoreCase("CoRR"))
    val preprintRecord =
      Option.when(corrKey)("dblp-corr-key").toVector ++
        Option.when(corrJournal)("dblp-corr-journal").toVector
    val publishedRecord =
      if !isDblp || preprintRecord.nonEmpty then Vector.empty
      else
        rec.dblpRecordType
          .filter(PublishedDblpRecordTypes)
          .map(t => s"dblp-record-type:${t.element}")
          .toVector
    val preprintIds = Option.when(arxiv.nonEmpty)("arxiv-id").toVector ++
      Option.when(dois.exists(isPreprintDoi))("preprint-doi").toVector
    val publisherDoi = dois.exists(d => !isPreprintDoi(d))
    val noClassEvidence = dois.isEmpty && arxiv.isEmpty && preprintRecord.isEmpty &&
      publishedRecord.isEmpty
    val venue = sig.work.flatMap(_.venueText).map(tokens).getOrElse(Set.empty)
    val preprintVenue = venue.exists(PreprintVenueTokens)
    PublicationType(
      preprintIds,
      preprintRecord,
      publisherDoi,
      publishedRecord,
      venuePreprintLabel = noClassEvidence && preprintVenue,
      venuePublishedLabel = noClassEvidence && venue.nonEmpty && !preprintVenue
    )

  /** The ESTABLISHED publication-object class of a work (`preprint`, `published` or None), from
    * identifiers and, since p0r6, the DBLP record classification. Used by the work-cluster
    * constraint C5 (SPEC.md sections 9.2 and 25.2).
    */
  def publicationClass(
      sig: CandidateSignature,
      ids: SideIds,
      rec: RecordEvidence = RecordEvidence.Empty
  ): Option[String] = publicationType(sig, ids, rec).established

  /** The p0r5 name of [[publicationClass]] (kept for API stability; since p0r6 it also uses the
    * record evidence when given).
    */
  def identifierClass(
      sig: CandidateSignature,
      ids: SideIds,
      rec: RecordEvidence = RecordEvidence.Empty
  ): Option[String] = publicationClass(sig, ids, rec)

  /** The version evidence of a WORK pair. `exactMatch`: the pair shares an exact identifier. `ra`,
    * `rb`: the record evidence of the two sides (DBLP sidecar; empty for source works).
    *
    * p0r6 (ER-7, SPEC.md section 25.2): an ESTABLISHED publication-type distinction (preprint by
    * identifier or record against published by publisher DOI or DBLP record type) is DISTINCT
    * WHATEVER the title similarity; only the partial and provisional rules keep the title
    * condition.
    */
  def of(
      a: CandidateSignature,
      b: CandidateSignature,
      ia: SideIds,
      ib: SideIds,
      f: Map[String, Double],
      exactMatch: Boolean,
      ra: RecordEvidence = RecordEvidence.Empty,
      rb: RecordEvidence = RecordEvidence.Empty
  ): VersionEvidence =
    val x = publicationType(a, ia, ra)
    val y = publicationType(b, ib, rb)
    val evidence = Vector(x.rendered("a"), y.rendered("b"))
    val tj = f.get("title.tokenJaccard")
    val similar = tj.exists(_ >= PolicyConstants.VersionTitleJaccardMin)
    def label(p: PublicationType): String =
      if p.preprint then (if p.preprintIds.nonEmpty then "preprint" else "preprint-record")
      else if p.publisherDoi then "publisher-doi"
      else "published-record"
    if (x.preprint && y.published) || (y.preprint && x.published) then
      val (pre, pub) = if x.preprint then (x, y) else (y, x)
      val band = tj match
        case None                                                   => "title-absent"
        case Some(v) if v >= PolicyConstants.VersionTitleJaccardMin => "title-similar"
        case Some(_)                                                => "title-dissimilar"
      VersionEvidence(VersionLevel.DISTINCT, s"${label(pre)}-vs-${label(pub)}:$band", evidence)
    else if !similar then VersionEvidence.Absent
    else
      val xPre = x.preprint || x.venuePreprintLabel || x.mixed
      val yPre = y.preprint || y.venuePreprintLabel || y.mixed
      val xPub = x.published || x.venuePublishedLabel || x.mixed
      val yPub = y.published || y.venuePublishedLabel || y.mixed
      if (xPre && yPub) || (yPre && xPub) then
        VersionEvidence(VersionLevel.POSSIBLE, "preprint-vs-published-partial", evidence)
      else if !exactMatch && f.get("year.absDiff").exists(_ >= 1.0) &&
        f.get("venue.tokenJaccard").exists(_ < 0.1)
      then VersionEvidence(VersionLevel.YEAR_AND_VENUE, "year-and-venue-disagree", evidence)
      else VersionEvidence.Absent

/** Independent disambiguating evidence for a researcher pair (common-name risk, p0r3, SPEC.md
  * section 24.4). An identical normalised name plus shared coauthors alone is not sufficient for an
  * automatic PROBABILISTIC acceptance; one of these must be present (a missing feature is not
  * evidence):
  *   - `person.claimsWorkDoi` = 1 (an ORCID record claims the mention's work DOI);
  *   - `work.doiEqual` = 1 and `position.absDiff` = 0, the DOI group not DUPLICATE (same author
  *     slot of one work);
  *   - `affiliation.tokenJaccard` >= 0.5 (compatible affiliations; absent for every v1-eligible
  *     pair, since DBLP mentions carry no affiliation).
  * A matching authoritative identifier is the EXACT_ID path and never reaches the scorer.
  */
object IndependentEvidence:
  def of(f: Map[String, Double], doiGroupDuplicate: Boolean): Vector[String] =
    Vector(
      Option.when(f.get("person.claimsWorkDoi").contains(1.0))("person.claimsWorkDoi"),
      Option.when(
        f.get("work.doiEqual").contains(1.0) && f.get("position.absDiff").contains(0.0) &&
          !doiGroupDuplicate
      )("same-work-same-position"),
      Option.when(
        f.get("affiliation.tokenJaccard").exists(_ >= PolicyConstants.AffiliationCompatibleMin)
      )("affiliation")
    ).flatten
