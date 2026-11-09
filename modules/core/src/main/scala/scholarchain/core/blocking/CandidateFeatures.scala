package scholarchain.core.blocking

/** Candidate features of features-v1 (entity-resolution-engineer specification, section 4). Every
  * value is finite and rounded HALF_EVEN to 6 decimals; a missing feature is an ABSENT key, never
  * NaN or a sentinel. Features carry no score, confidence, threshold or decision. Changing
  * `Version`, a key or a rule is a match-policy change requiring entity-resolution-engineer review.
  */
object CandidateFeatures:
  val Version = "features-v1"

  val ResearcherKeys: Set[String] = Set(
    "name.jw",
    "name.tokenJaccard",
    "name.familyEqual",
    "name.initialsCompatible",
    "name.firstGivenFull",
    "id.orcid.match",
    "id.orcid.conflict",
    "id.dblpPid.match",
    "id.dblpPid.conflict",
    "coauthor.shared",
    "coauthor.jaccard",
    "work.doiEqual",
    "position.absDiff",
    "person.claimsWorkDoi",
    "affiliation.tokenJaccard"
  )

  val WorkKeys: Set[String] = Set(
    "title.exactEqual",
    "title.jw",
    "title.tokenJaccard",
    "year.absDiff",
    "doi.match",
    "doi.conflict",
    "arxiv.match",
    "arxiv.conflict",
    "authors.countAbsDiff",
    "authors.keyJaccard",
    "authors.keyLcsRatio",
    "authors.firstKeyEqual",
    "venue.tokenJaccard"
  )

  def keysFor(kind: CandidateEntityKind): Set[String] = kind match
    case CandidateEntityKind.RESEARCHER => ResearcherKeys
    case CandidateEntityKind.WORK       => WorkKeys

  private def flag(c: Boolean): Double = if c then 1.0 else 0.0

  private final class Features:
    private val values = Map.newBuilder[String, Double]
    def put(key: String, value: Double): Unit = values += key -> Similarity.round6(value)
    def result(): Map[String, Double] = values.result()

    /** `<prefix>.match` / `<prefix>.conflict` when both sides have at least one value. */
    def idSets(prefix: String, a: Vector[String], b: Vector[String]): Unit =
      if a.nonEmpty && b.nonEmpty then
        val intersect = a.exists(b.contains)
        put(s"$prefix.match", flag(intersect))
        put(s"$prefix.conflict", flag(!intersect))

  /** initialsCompatible: for every `i < min(len)`, the given names are equal, or one has length 1
    * and equals the other's first code point.
    */
  def initialsCompatible(g1: Vector[String], g2: Vector[String]): Boolean =
    def initialOf(x: String, y: String) =
      NameFold.codePointLength(x) == 1 && NameFold.firstCodePoint(y) == x
    g1.zip(g2).forall((x, y) => x == y || initialOf(x, y) || initialOf(y, x))

  private def parsed(displayNames: Vector[String]): Vector[ParsedName] =
    displayNames.map(NameFold.parseName).collect { case Right(p) => p }.distinct

  private def hasFullFirstGiven(p: ParsedName): Boolean =
    p.givenNames.headOption.exists(NameFold.codePointLength(_) >= 2)

  def researcher(
      a: ResearcherSignature,
      b: ResearcherSignature,
      coauthorContextMaxTeamSize: Int
  ): Map[String, Double] =
    val f = Features()
    val pairs = for
      x <- parsed(a.displayNames)
      y <- parsed(b.displayNames)
    yield (x, y)
    pairs
      .map((x, y) => Similarity.jaroWinkler(x.nameString, y.nameString))
      .maxOption
      .foreach(f.put("name.jw", _))
    pairs
      .flatMap((x, y) => Similarity.jaccard(x.tokens.toSet, y.tokens.toSet))
      .maxOption
      .foreach(f.put("name.tokenJaccard", _))
    val multi = pairs.filter((x, y) => x.multiToken && y.multiToken)
    if multi.nonEmpty then
      f.put("name.familyEqual", flag(multi.exists((x, y) => x.family == y.family)))
    val withGiven = pairs.filter((x, y) => x.givenNames.nonEmpty && y.givenNames.nonEmpty)
    if withGiven.nonEmpty then
      val compatible =
        withGiven.exists((x, y) => initialsCompatible(x.givenNames, y.givenNames))
      f.put("name.initialsCompatible", flag(compatible))
    pairs
      .find((x, y) => hasFullFirstGiven(x) && hasFullFirstGiven(y))
      .foreach((x, y) => f.put("name.firstGivenFull", flag(x.givenNames(0) == y.givenNames(0))))
    f.idSets("id.orcid", a.orcids, b.orcids)
    f.idSets("id.dblpPid", a.dblpPids, b.dblpPids)
    val ca = Blocking.coauthorKeys(a).toSet
    val cb = Blocking.coauthorKeys(b).toSet
    val smallTeams = a.teamSize.exists(_ <= coauthorContextMaxTeamSize) &&
      b.teamSize.exists(_ <= coauthorContextMaxTeamSize)
    if ca.nonEmpty && cb.nonEmpty && smallTeams then
      f.put("coauthor.shared", ca.intersect(cb).size.toDouble)
      Similarity.jaccard(ca, cb).foreach(f.put("coauthor.jaccard", _))
    for
      da <- a.workDoi
      db <- b.workDoi
    do
      f.put("work.doiEqual", flag(da == db))
      if da == db then
        for
          pa <- a.position
          pb <- b.position
        do f.put("position.absDiff", math.abs(pa - pb).toDouble)
    val mentionAndPerson =
      if a.refKind == RefKind.DBLP_MENTION && b.refKind == RefKind.SOURCE_PERSON then Some((a, b))
      else if b.refKind == RefKind.DBLP_MENTION && a.refKind == RefKind.SOURCE_PERSON then
        Some((b, a))
      else None
    for
      (mention, person) <- mentionAndPerson
      doi <- mention.workDoi
      if person.claimedWorkDois.nonEmpty
    do f.put("person.claimsWorkDoi", flag(person.claimedWorkDois.contains(doi)))
    // affiliation.tokenJaccard is defined for v2 and always absent for v1-eligible pairs.
    f.result()

  private def authorKey(displayName: String): Option[String] =
    NameFold.parseName(displayName).toOption.map(NameFold.primaryPayload)

  def work(a: WorkSignature, b: WorkSignature): Map[String, Double] =
    val f = Features()
    val ta = NameFold.titleFold(a.title)
    val tb = NameFold.titleFold(b.title)
    if ta.nonEmpty && tb.nonEmpty then
      f.put("title.exactEqual", flag(ta == tb))
      f.put("title.jw", Similarity.jaroWinkler(ta, tb))
    val sa = NameFold.significantTokens(a.title).toSet
    val sb = NameFold.significantTokens(b.title).toSet
    Similarity.jaccard(sa, sb).foreach(f.put("title.tokenJaccard", _))
    for
      ya <- a.year
      yb <- b.year
    do f.put("year.absDiff", math.abs(ya - yb).toDouble)
    f.idSets("doi", a.dois, b.dois)
    f.idSets("arxiv", a.arxivIds, b.arxivIds)
    val na = a.authorDisplayNames.size
    val nb = b.authorDisplayNames.size
    if na >= 1 && nb >= 1 then
      val ka = a.authorDisplayNames.flatMap(authorKey)
      val kb = b.authorDisplayNames.flatMap(authorKey)
      f.put("authors.countAbsDiff", math.abs(na - nb).toDouble)
      Similarity.jaccard(ka.toSet, kb.toSet).foreach(f.put("authors.keyJaccard", _))
      f.put("authors.keyLcsRatio", Similarity.lcsLength(ka, kb).toDouble / math.max(na, nb))
      for
        fa <- authorKey(a.authorDisplayNames.head)
        fb <- authorKey(b.authorDisplayNames.head)
      do f.put("authors.firstKeyEqual", flag(fa == fb))
    for
      va <- a.venueText
      vb <- b.venueText
      j <- Similarity.jaccard(
        NameFold.significantTokens(va).toSet,
        NameFold.significantTokens(vb).toSet
      )
    do f.put("venue.tokenJaccard", j)
    f.result()
