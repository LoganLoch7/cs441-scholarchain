package scholarchain.core.blocking

import scholarchain.core.id.{CodePointOrder, Orcid}

/** One blocking key: `<kind>:<payload>`; payload fields are separated by `|` and a context sub-key
  * is appended after `/`. A DOI or pid is the last field and may itself contain `|` or `/`. `level`
  * 0 is an identifier group, 1 to 3 are K1 to K3.
  */
final case class BlockKey(kind: String, level: Int, payload: String):
  def render: String = s"$kind:$payload"

/** The keys of one entity. `degenerate` is set when no name (or title) key could be derived; the
  * entity then gets a BlockingExclusion record, and keeps only its identifier keys (and, for
  * researchers, its `rdp` key).
  */
final case class KeyResult(keys: Vector[BlockKey], degenerate: Option[DegenerateReason] = None)

/** Blocking keys, fallback and eligibility of blocking-v1 (entity-resolution-engineer
  * specification, sections 1 to 3). Changing `Version` or any rule here is a match-policy change
  * requiring entity-resolution-engineer review. Block sizes, oversize detection, pair enumeration
  * and counters are the producing stage's mechanics; it calls only these functions.
  */
object Blocking:
  val Version = "blocking-v1"

  /** The level of every blocking-v1 key kind. */
  val Levels: Map[String, Int] = Map(
    "rn" -> 1,
    "rng" -> 2,
    "rnc" -> 3,
    "rt" -> 1,
    "rtc" -> 2,
    "rdp" -> 1,
    "id-orcid" -> 0,
    "id-dblp-pid" -> 0,
    "wt" -> 1,
    "wtf" -> 2,
    "wtv" -> 3,
    "id-doi" -> 0,
    "id-arxiv" -> 0,
    "id-openalex-work" -> 0
  )

  val ResearcherKinds: Set[String] =
    Set("rn", "rng", "rnc", "rt", "rtc", "rdp", "id-orcid", "id-dblp-pid")

  /** Kinds whose oversize blocks fall back one level down (OVERSIZE_FALLBACK); every other
    * non-identifier kind is OVERSIZE_UNRESOLVED when oversize.
    */
  val FallbackKinds: Set[String] = Set("rn", "rng", "rt", "wt", "wtf")

  def entityKindOf(kind: String): Option[CandidateEntityKind] =
    if !Levels.contains(kind) then None
    else if ResearcherKinds(kind) then Some(CandidateEntityKind.RESEARCHER)
    else Some(CandidateEntityKind.WORK)

  def blockId(key: BlockKey): BlockId = BlockId.of(Version, key.render)

  private def sorted(keys: Vector[BlockKey]): Vector[BlockKey] =
    keys.distinct.sortBy(_.render)(using CodePointOrder.ordering)

  private def names(displayNames: Vector[String]): Vector[ParsedName] =
    displayNames.map(NameFold.parseName).collect { case Right(p) => p }.distinct

  private def degenerateOf(displayNames: Vector[String]): DegenerateReason =
    displayNames
      .map(NameFold.parseName)
      .collectFirst { case Left(r) => r }
      .getOrElse(DegenerateReason.NAME_EMPTY)

  /** The distinct P keys of the coauthors (degenerate coauthor names give none). */
  def coauthorKeys(s: ResearcherSignature): Vector[String] =
    names(s.coauthorDisplayNames).map(NameFold.primaryPayload).distinct

  /** K1 and identifier keys of a researcher signature: `rn` / `rt` per parsed display name, `rdp`
    * for a mention or source author whose work has a DOI, `id-orcid` per valid ORCID and
    * `id-dblp-pid` per DBLP person ID of a DBLP mention. Sorted by rendered key.
    */
  def researcherKeys(s: ResearcherSignature): KeyResult =
    val parsed = names(s.displayNames)
    val nameKeys = parsed.map(p =>
      if p.multiToken then BlockKey("rn", 1, NameFold.primaryPayload(p))
      else BlockKey("rt", 1, p.tokens.head)
    )
    val rdp =
      if s.refKind == RefKind.SOURCE_PERSON then Vector.empty
      else
        for
          doi <- s.workDoi.toVector
          pos <- s.position.toVector
        yield BlockKey("rdp", 1, s"$pos|$doi")
    val orcids = s.orcids.filter(Orcid.isValid).map(BlockKey("id-orcid", 0, _))
    val pids =
      if s.refKind == RefKind.DBLP_MENTION then s.dblpPids.map(BlockKey("id-dblp-pid", 0, _))
      else Vector.empty
    val degenerate = Option.when(parsed.isEmpty)(degenerateOf(s.displayNames))
    KeyResult(sorted(nameKeys ++ rdp ++ orcids ++ pids), degenerate)

  /** Coauthor-context keys `<kind>:<payload>/<P(coauthor)>`: none for an ORCID person, and none
    * when the team size is unknown or exceeds `coauthorContextMaxTeamSize`.
    */
  private def context(
      s: ResearcherSignature,
      kind: String,
      level: Int,
      payload: String,
      coauthorContextMaxTeamSize: Int
  ): Vector[BlockKey] =
    if s.refKind == RefKind.SOURCE_PERSON || !s.teamSize.exists(_ <= coauthorContextMaxTeamSize)
    then Vector.empty
    else coauthorKeys(s).map(c => BlockKey(kind, level, s"$payload/$c"))

  /** The keys one level below an oversize researcher key, for the names of `s` that produced it:
    * `rn` to `rng` (first given name of at least 2 code points) or directly to `rnc`; `rng` to
    * `rnc`; `rt` to `rtc`. Empty when the key has no lower level (the block is unresolved).
    */
  def researcherFallback(
      s: ResearcherSignature,
      oversize: BlockKey,
      coauthorContextMaxTeamSize: Int
  ): Vector[BlockKey] =
    val parsed = names(s.displayNames)
    val multi = parsed.filter(_.multiToken)
    val keys = oversize.kind match
      case "rn" =>
        multi.filter(NameFold.primaryPayload(_) == oversize.payload).flatMap { p =>
          val first = p.givenNames.head
          if NameFold.codePointLength(first) >= 2 then
            Vector(BlockKey("rng", 2, s"${p.family}|$first"))
          else context(s, "rnc", 3, oversize.payload, coauthorContextMaxTeamSize)
        }
      case "rng" =>
        val max = coauthorContextMaxTeamSize
        multi
          .filter(p => s"${p.family}|${p.givenNames.head}" == oversize.payload)
          .flatMap(p => context(s, "rnc", 3, NameFold.primaryPayload(p), max))
      case "rt" =>
        if parsed.exists(p => !p.multiToken && p.tokens.head == oversize.payload) then
          context(s, "rtc", 2, oversize.payload, coauthorContextMaxTeamSize)
        else Vector.empty
      case _ => Vector.empty
    sorted(keys)

  private def yearFields(s: WorkSignature): Vector[String] =
    s.year.fold(Vector("-"))(y => Vector(y.toString, (y - 1).toString))

  /** K1 and identifier keys of a work signature: `wt:<yf>|<first 3 significant tokens>` for each
    * year field of a non-degenerate title, and `id-doi`, `id-arxiv`, `id-openalex-work`.
    */
  def workKeys(s: WorkSignature): KeyResult =
    val degenerate = NameFold.titleDegenerate(s.title)
    val titleKeys =
      if degenerate.nonEmpty then Vector.empty
      else
        val first3 = NameFold.significantTokens(s.title).take(3).mkString(" ")
        yearFields(s).map(yf => BlockKey("wt", 1, s"$yf|$first3"))
    val dois = s.dois.map(BlockKey("id-doi", 0, _))
    val arxiv = s.arxivIds.map(BlockKey("id-arxiv", 0, _))
    val openalex = s.openalexIds.map(BlockKey("id-openalex-work", 0, _))
    KeyResult(sorted(titleKeys ++ dois ++ arxiv ++ openalex), degenerate)

  /** The keys one level below an oversize work key: `wt` to `wtf` (same year field, all significant
    * tokens), `wtf` to `wtv` (plus P of the first author). Empty when there is no lower level.
    */
  def workFallback(s: WorkSignature, oversize: BlockKey): Vector[BlockKey] =
    if NameFold.titleDegenerate(s.title).nonEmpty then Vector.empty
    else
      val tokens = NameFold.significantTokens(s.title)
      val yf = oversize.payload.takeWhile(_ != '|')
      val first3 = s"$yf|${tokens.take(3).mkString(" ")}"
      val all = s"$yf|${tokens.mkString(" ")}"
      val own = yearFields(s).contains(yf)
      oversize.kind match
        case "wt" if own && oversize.payload == first3 => Vector(BlockKey("wtf", 2, all))
        case "wtf" if own && oversize.payload == all   =>
          s.authorDisplayNames.headOption
            .flatMap(n => NameFold.parseName(n).toOption)
            .map(p => BlockKey("wtv", 3, s"$all/${NameFold.primaryPayload(p)}"))
            .toVector
        case _ => Vector.empty

  /** blocking-v1 researcher eligibility: at least one DBLP mention; two DBLP mentions of the same
    * work are excluded; SOURCE_AUTHOR and SOURCE_PERSON pairs among themselves are not eligible.
    * Cross-source pairs on the same DOI-linked work are eligible.
    */
  def eligibleResearcher(a: ResearcherSignature, b: ResearcherSignature): Boolean =
    val researchers = a.refKind.entityKind == CandidateEntityKind.RESEARCHER &&
      b.refKind.entityKind == CandidateEntityKind.RESEARCHER
    val oneDblp = a.refKind == RefKind.DBLP_MENTION || b.refKind == RefKind.DBLP_MENTION
    val sameWork = a.refKind == RefKind.DBLP_MENTION && b.refKind == RefKind.DBLP_MENTION &&
      a.workRef.nonEmpty && a.workRef == b.workRef
    a.ref != b.ref && researchers && oneDblp && !sameWork

  /** blocking-v1 work eligibility: at least one DBLP work (DBLP x DBLP allowed). */
  def eligibleWork(a: WorkSignature, b: WorkSignature): Boolean =
    val works = a.refKind.entityKind == CandidateEntityKind.WORK &&
      b.refKind.entityKind == CandidateEntityKind.WORK
    a.ref != b.ref && works && (a.refKind == RefKind.DBLP_WORK || b.refKind == RefKind.DBLP_WORK)

  /** Suppression rule: true iff some scheme has an equal value on both sides AND no scheme in which
    * both sides have values is disjoint (a conflict). Conflicting pairs are always emitted.
    */
  private def covered(schemes: Vector[(Vector[String], Vector[String])]): Boolean =
    val both = schemes.filter((x, y) => x.nonEmpty && y.nonEmpty)
    both.nonEmpty && both.forall((x, y) => x.exists(y.contains))

  def coveredByIdentifierGroup(a: ResearcherSignature, b: ResearcherSignature): Boolean =
    covered(Vector(a.orcids -> b.orcids, a.dblpPids -> b.dblpPids))

  def coveredByIdentifierGroup(a: WorkSignature, b: WorkSignature): Boolean =
    covered(Vector(a.dois -> b.dois, a.arxivIds -> b.arxivIds, a.openalexIds -> b.openalexIds))
