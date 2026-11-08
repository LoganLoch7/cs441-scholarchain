package scholarchain.core.id

import java.text.Normalizer

import scholarchain.core.enums.SourceType
import scholarchain.core.json.ScholarJson
import scholarchain.core.time.TimeWindow

/** Common stable-ID grammar: `<namespace>:<value>`, namespace `[a-z][a-z0-9-]*`, value of 1 or more
  * characters with no whitespace and no control character, whole ID NFC-normalized and at most 512
  * characters. Hash-based IDs are `<namespace>:v<N>:<64 lowercase hex>`; a formula change
  * introduces a new `vN` and never reissues an old ID to different inputs.
  */
object IdGrammar:
  val MaxLength = 512
  private val RefPattern = """[a-z][a-z0-9-]*:[^\s\p{Cc}]+""".r

  def ref(kind: String, s: String): Either[String, String] =
    if s.length > MaxLength then Left(s"$kind longer than $MaxLength characters")
    else if !Normalizer.isNormalized(s, Normalizer.Form.NFC) then Left(s"$kind '$s' is not NFC")
    else if !RefPattern.matches(s) then Left(s"$kind '$s' is not <namespace>:<value>")
    else Right(s)

  def hashed(kind: String, prefix: String, s: String): Either[String, String] =
    if s.startsWith(prefix) && Hashing.isHex64(s.substring(prefix.length)) then Right(s)
    else Left(s"$kind '$s' is not $prefix<64 lowercase hex>")

/** Any stable reference `<namespace>:<value>` (venue, institution, topic, query, claim, graph node
  * IDs, and MatchDecision source/target IDs).
  */
opaque type StableRef = String

object StableRef:
  def parse(s: String): Either[String, StableRef] = IdGrammar.ref("StableRef", s)
  extension (r: StableRef) def value: String = r
  given ScholarJson.ReadWriter[StableRef] =
    ScholarJson.validatedString[StableRef]("StableRef", r => r, parse)

/** Identifier of one source record: `<source namespace>:<native ID as given>`, for example
  * `dblp:conf/sosp/Example07`. The native ID is never trimmed, case-folded or re-normalized; a
  * record without a native ID is rejected (`MISSING_SOURCE_ID`), never given a content hash.
  */
opaque type SourceRecordId = String

object SourceRecordId:
  def parse(s: String): Either[String, SourceRecordId] =
    IdGrammar.ref("SourceRecordId", s).flatMap { v =>
      val ns = v.takeWhile(_ != ':')
      if SourceType.values.exists(_.namespace == ns) then Right(v)
      else Left(s"SourceRecordId namespace '$ns' is not a v1 SourceType namespace")
    }

  def of(source: SourceType, nativeId: String): Either[String, SourceRecordId] =
    parse(s"${source.namespace}:$nativeId")

  extension (id: SourceRecordId)
    def value: String = id
    def namespace: String = id.takeWhile(_ != ':')

  given ScholarJson.ReadWriter[SourceRecordId] =
    ScholarJson.validatedString[SourceRecordId]("SourceRecordId", r => r, parse)

/** Work identifier (human ruling): `dblp:<DBLP native key>`. Enrichment identifiers (DOI, OpenAlex,
  * Crossref, ...) are kept as separate external identifiers with their own provenance and are never
  * folded into the WorkId.
  */
opaque type WorkId = String

object WorkId:
  private val Prefix = "dblp:"

  def parse(s: String): Either[String, WorkId] =
    IdGrammar.ref("WorkId", s).flatMap { v =>
      if v.startsWith(Prefix) then Right(v) else Left(s"WorkId '$v' must start with '$Prefix'")
    }

  def dblp(nativeKey: String): Either[String, WorkId] = parse(Prefix + nativeKey)

  /** Only for substrings of already validated IDs. */
  private[id] def trusted(s: String): WorkId = s

  extension (id: WorkId) def value: String = id

  given ScholarJson.ReadWriter[WorkId] =
    ScholarJson.validatedString[WorkId]("WorkId", r => r, parse)

/** Author mention: `mention:<workId>#<position>`, position 1-based in source author order. */
opaque type AuthorMentionId = String

object AuthorMentionId:
  private val Pattern = """mention:(.+)#([1-9][0-9]{0,5})""".r

  def parse(s: String): Either[String, AuthorMentionId] =
    IdGrammar.ref("AuthorMentionId", s).flatMap {
      case Pattern(work, _) => WorkId.parse(work).map(_ => s)
      case other            => Left(s"AuthorMentionId '$other' is not mention:<workId>#<position>")
    }

  def of(workId: WorkId, position: Int): Either[String, AuthorMentionId] =
    if position < 1 then Left(s"author position $position must be >= 1")
    else parse(s"mention:${workId.value}#$position")

  extension (id: AuthorMentionId)
    def value: String = id
    def workId: WorkId = WorkId.trusted(id.substring("mention:".length, id.lastIndexOf('#')))
    def position: Int = id.substring(id.lastIndexOf('#') + 1).toInt

  given ScholarJson.ReadWriter[AuthorMentionId] =
    ScholarJson.validatedString[AuthorMentionId]("AuthorMentionId", r => r, parse)

/** ORCID iD syntax and ISO 7064 MOD 11-2 check digit. */
object Orcid:
  private val Pattern = """[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9X]""".r

  def isValid(s: String): Boolean =
    Pattern.matches(s) && {
      val digits = s.filter(_ != '-')
      val total = digits.take(15).foldLeft(0)((acc, c) => (acc + (c - '0')) * 2)
      val result = (12 - total % 11) % 11
      val check = if result == 10 then 'X' else ('0' + result).toChar
      digits(15) == check
    }

/** Researcher identifier (README:1091, human ruling).
  *
  * When an identity is first established: `orcid:<ORCID iD>` if a validated ORCID is available,
  * otherwise `sc-researcher:v1:<digest("researcher", policyVersion, anchorMentionId)>`, where the
  * anchor is the code-point-smallest member mention of the cluster. Entity resolution supplies the
  * cluster and decides matches; core only computes the formula. An issued ID is never rewritten:
  * later identity evidence is represented by explicit identity-link records.
  */
opaque type ResearcherId = String

object ResearcherId:
  private val OrcidPrefix = "orcid:"
  private val ScPrefix = "sc-researcher:v1:"

  def parse(s: String): Either[String, ResearcherId] =
    if s.startsWith(OrcidPrefix) then
      if Orcid.isValid(s.substring(OrcidPrefix.length)) then Right(s)
      else Left(s"ResearcherId '$s' has an invalid ORCID iD")
    else IdGrammar.hashed("ResearcherId", ScPrefix, s)

  def fromValidatedOrcid(orcid: String): Either[String, ResearcherId] = parse(OrcidPrefix + orcid)

  def scholarChain(policyVersion: String, anchor: AuthorMentionId): ResearcherId =
    ScPrefix + Hashing.digest("researcher", policyVersion, anchor.value)

  /** The anchor mention of a cluster: its code-point-smallest member. */
  def anchorOf(members: Iterable[AuthorMentionId]): Option[AuthorMentionId] =
    members.minByOption(_.value)(using CodePointOrder.ordering)

  extension (id: ResearcherId) def value: String = id

  given ScholarJson.ReadWriter[ResearcherId] =
    ScholarJson.validatedString[ResearcherId]("ResearcherId", r => r, parse)

/** Canonical undirected researcher pair: `a < b` in code-point order, `a != b`. */
final case class CanonicalPair private (a: ResearcherId, b: ResearcherId)

object CanonicalPair:
  /** Orders two distinct researcher IDs; `None` for a self-pair. */
  def of(x: ResearcherId, y: ResearcherId): Option[CanonicalPair] =
    val c = CodePointOrder.compare(x.value, y.value)
    if c == 0 then None
    else if c < 0 then Some(new CanonicalPair(x, y))
    else Some(new CanonicalPair(y, x))

/** Coauthor edge: `coauthor:v1:<digest("coauthor-edge", a, b, startYear, endYear, policyVersion)>`
  * with `(a, b)` the canonical pair (README:1092).
  */
opaque type CoauthorEdgeId = String

object CoauthorEdgeId:
  private val Prefix = "coauthor:v1:"

  def parse(s: String): Either[String, CoauthorEdgeId] =
    IdGrammar.hashed("CoauthorEdgeId", Prefix, s)

  def of(pair: CanonicalPair, window: TimeWindow, policyVersion: String): CoauthorEdgeId =
    Prefix + Hashing.digest(
      "coauthor-edge",
      pair.a.value,
      pair.b.value,
      window.startYear.toString,
      window.endYear.toString,
      policyVersion
    )

  extension (id: CoauthorEdgeId) def value: String = id

  given ScholarJson.ReadWriter[CoauthorEdgeId] =
    ScholarJson.validatedString[CoauthorEdgeId]("CoauthorEdgeId", r => r, parse)

/** Match decision: `match:v1:<digest("match-decision", sourceId, targetId, policyVersion, runId)>`.
  */
opaque type MatchDecisionId = String

object MatchDecisionId:
  private val Prefix = "match:v1:"

  def parse(s: String): Either[String, MatchDecisionId] =
    IdGrammar.hashed("MatchDecisionId", Prefix, s)

  def of(
      sourceId: StableRef,
      targetId: StableRef,
      policyVersion: String,
      runId: RunId
  ): MatchDecisionId =
    Prefix + Hashing.digest(
      "match-decision",
      sourceId.value,
      targetId.value,
      policyVersion,
      runId.value
    )

  extension (id: MatchDecisionId) def value: String = id

  given ScholarJson.ReadWriter[MatchDecisionId] =
    ScholarJson.validatedString[MatchDecisionId]("MatchDecisionId", r => r, parse)
