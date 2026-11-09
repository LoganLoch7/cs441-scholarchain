package scholarchain.core.id

import scholarchain.core.enums.SourceType

/** Kinds of OpenAlex entity IDs used by ScholarChain v1: works (W), authors (A), institutions (I).
  */
enum OpenAlexKind(val letter: Char):
  case WORK extends OpenAlexKind('W')
  case AUTHOR extends OpenAlexKind('A')
  case INSTITUTION extends OpenAlexKind('I')

/** OpenAlex ID syntax (PROPOSED rule, Phase 4): strip one `https://openalex.org/` or
  * `http://openalex.org/` prefix (case-insensitive) and surrounding whitespace, then require an
  * upper-case kind letter `W`, `A` or `I` followed by a decimal number without leading zeros (at
  * most 19 digits). The normalized form is the short ID, for example `W4378942702`. A lower-case
  * kind letter is not accepted (no case folding of IDs).
  */
object OpenAlexId:
  private val Prefixes = Vector("https://openalex.org/", "http://openalex.org/")
  private val Pattern = """([WAI])([1-9][0-9]{0,18})""".r

  /** The short form of a raw OpenAlex ID, or `None` when it is not valid. */
  def normalize(raw: String): Option[String] =
    val t = raw.trim
    val stripped = Prefixes
      .find(p => t.regionMatches(true, 0, p, 0, p.length))
      .fold(t)(p => t.substring(p.length))
    Option.when(Pattern.matches(stripped))(stripped)

  /** The kind of an already normalized short ID. */
  def kindOf(normalized: String): Option[OpenAlexKind] =
    if Pattern.matches(normalized) then OpenAlexKind.values.find(_.letter == normalized.head)
    else None

/** What a source-level StableRef points to (pre-entity-resolution references). */
enum RefTarget:
  /** A DBLP author mention, `mention:<workId>#<position>`. */
  case Mention(id: AuthorMentionId)

  /** One author position of an OpenAlex or Crossref source work. */
  case SourceAuthor(work: SourceRecordId, position: Int)

  /** An ORCID person record, referenced as `orcid-record:<normalized iD>`. */
  case Person(orcid: String)

  /** A DBLP, OpenAlex or Crossref work record, referenced by its SourceRecordId. */
  case Record(id: SourceRecordId)

  def source: SourceType = this match
    case Mention(_)         => SourceType.DBLP
    case SourceAuthor(w, _) => SourceRefs.sourceOf(w)
    case Person(_)          => SourceType.ORCID
    case Record(id)         => SourceRefs.sourceOf(id)

  /** `(record, position)` for references to one author position of one record. */
  def authorSlot: Option[(String, Int)] = this match
    case Mention(id)        => Some(id.workId.value -> id.position)
    case SourceAuthor(w, p) => Some(w.value -> p)
    case _                  => None

/** Stable references to source-level entities that have no ScholarChain ID of their own.
  *
  *   - OpenAlex/Crossref author position: `source-author:<SourceRecordId>#<position>` (1-based, in
  *     source author order), mirroring [[AuthorMentionId]], which requires a DBLP WorkId.
  *   - ORCID person record: `orcid-record:<normalized ORCID iD>`. The SourceRecordId of an ORCID
  *     record stays `orcid:<iD>` (typed field, frozen by existing goldens), but `orcid:<iD>` is
  *     ALSO the ResearcherId form. In untyped StableRef positions (identifier groups, blocks,
  *     candidate pairs, match decisions) a person record is therefore always written
  *     `orcid-record:<iD>`, so a source record can never be read as a resolved researcher.
  *   - DBLP mention: [[AuthorMentionId]]; work records: their SourceRecordId.
  */
object SourceRefs:
  val AuthorPrefix = "source-author:"
  val PersonPrefix = "orcid-record:"

  private val AuthorSources: Set[String] =
    Set(SourceType.OPENALEX.namespace, SourceType.CROSSREF.namespace)
  private val WorkSources: Set[String] =
    Set(SourceType.DBLP.namespace, SourceType.OPENALEX.namespace, SourceType.CROSSREF.namespace)
  private val AuthorPattern = """source-author:(.+)#([1-9][0-9]{0,5})""".r

  def sourceOf(id: SourceRecordId): SourceType =
    SourceType.values.find(_.namespace == id.namespace).getOrElse(SourceType.SCHOLARCHAIN)

  def author(work: SourceRecordId, position: Int): Either[String, StableRef] =
    if position < 1 then Left(s"author position $position must be >= 1")
    else if !AuthorSources(work.namespace) then
      Left(s"'${work.value}' is not an OpenAlex or Crossref source record")
    else StableRef.parse(s"$AuthorPrefix${work.value}#$position")

  def parseAuthor(ref: StableRef): Option[(SourceRecordId, Int)] = ref.value match
    case AuthorPattern(w, p) =>
      SourceRecordId.parse(w).toOption.filter(id => AuthorSources(id.namespace)).map(_ -> p.toInt)
    case _ => None

  def person(normalizedOrcid: String): Either[String, StableRef] =
    if Orcid.isValid(normalizedOrcid) then StableRef.parse(PersonPrefix + normalizedOrcid)
    else Left(s"'$normalizedOrcid' is not a valid ORCID iD")

  def parsePerson(ref: StableRef): Option[String] =
    Option
      .when(ref.value.startsWith(PersonPrefix))(ref.value.substring(PersonPrefix.length))
      .filter(Orcid.isValid)

  /** Classifies a source-level reference; `None` for anything else (including `orcid:<iD>`,
    * ScholarChain IDs and unknown namespaces).
    */
  def classify(ref: StableRef): Option[RefTarget] =
    val v = ref.value
    if v.startsWith("mention:") then AuthorMentionId.parse(v).toOption.map(RefTarget.Mention(_))
    else if v.startsWith(AuthorPrefix) then
      parseAuthor(ref).map((w, p) => RefTarget.SourceAuthor(w, p))
    else if v.startsWith(PersonPrefix) then parsePerson(ref).map(RefTarget.Person(_))
    else
      SourceRecordId
        .parse(v)
        .toOption
        .filter(id => WorkSources(id.namespace))
        .map(RefTarget.Record(_))
