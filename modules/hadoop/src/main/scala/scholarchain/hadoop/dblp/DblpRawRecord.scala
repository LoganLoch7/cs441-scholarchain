package scholarchain.hadoop.dblp

/** One author or editor as written in the source: `name` is the preserved text (with any DBLP
  * homonym suffix such as `0001`); `orcid` and `pid` are source-asserted identifiers as given.
  */
final case class DblpAuthorRaw(
    name: String,
    orcid: Option[String] = None,
    pid: Option[String] = None
)

/** A parsed DBLP record before normalization. This is a hadoop-internal parse result, not a shared
  * contract: [[DblpNormalizer]] converts it to core `WorkRecord`/`AuthorMention` and to the core
  * `DblpWorkMetadata` sidecar (record type, booktitle, journal, ee and url lists, crossref).
  *
  * @param titleCount
  *   number of `title` fields seen (more than one is annotated by the caller)
  * @param unknownFields
  *   number of child elements outside the known DBLP field set
  */
final case class DblpRawRecord(
    recordType: String,
    key: Option[String],
    mdate: Option[String] = None,
    publtype: Option[String] = None,
    title: Option[String] = None,
    titleCount: Int = 0,
    year: Option[String] = None,
    authors: Vector[DblpAuthorRaw] = Vector.empty,
    editors: Vector[DblpAuthorRaw] = Vector.empty,
    booktitle: Option[String] = None,
    journal: Option[String] = None,
    ee: Vector[String] = Vector.empty,
    urls: Vector[String] = Vector.empty,
    crossref: Option[String] = None,
    streams: Vector[String] = Vector.empty,
    unknownFields: Int = 0
):
  /** Venue text: booktitle, else journal. */
  def venueText: Option[String] = booktitle.orElse(journal)
