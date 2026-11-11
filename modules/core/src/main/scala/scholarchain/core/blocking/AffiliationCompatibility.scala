package scholarchain.core.blocking

/** Which side of a comparison has no usable affiliation (affiliation-compat-v1). */
enum AffiliationMissingSide:
  case LEFT, RIGHT, BOTH

  def mirror: AffiliationMissingSide = this match
    case LEFT  => RIGHT
    case RIGHT => LEFT
    case BOTH  => BOTH

/** One usable affiliation string of a side: its index in the input vector, the raw string as given,
  * and its significant tokens ([[AffiliationCompatibility.significantTokens]]).
  */
final case class UsableAffiliation(index: Int, raw: String, tokens: Vector[String])

/** One best-scoring pair: the input indices on the left and right sides, its token Jaccard
  * (rounded) and the shared significant tokens, sorted.
  */
final case class AffiliationPair(
    leftIndex: Int,
    rightIndex: Int,
    jaccard: Double,
    sharedTokens: Vector[String]
):
  def mirror: AffiliationPair = copy(leftIndex = rightIndex, rightIndex = leftIndex)

/** The result of [[AffiliationCompatibility.compare]].
  *
  *   - `Missing(side)`: at least one side has no usable affiliation. This is absence of evidence:
  *     it is neither agreement nor disagreement, and it carries no score.
  *   - `Compared(...)`: both sides have at least one usable affiliation.
  *     - `bestPairJaccard`: the maximum, over every (left, right) pair of usable affiliations, of
  *       the Jaccard similarity of their significant-token sets.
  *     - `setJaccard`: the Jaccard similarity of the union of all significant tokens of the left
  *       side and that of the right side.
  *     - `bestPairs`: EVERY pair reaching `bestPairJaccard`, sorted by (leftIndex, rightIndex). All
  *       ties are reported, so the result is exactly symmetric under [[mirror]].
  *     - `left`, `right`: the usable affiliations of each side, in input order.
  *
  * Both scores are in [0, 1] and rounded HALF_EVEN to 6 decimals ([[Similarity.round6]]).
  */
enum AffiliationCompat:
  case Missing(side: AffiliationMissingSide)
  case Compared(
      bestPairJaccard: Double,
      setJaccard: Double,
      bestPairs: Vector[AffiliationPair],
      left: Vector[UsableAffiliation],
      right: Vector[UsableAffiliation]
  )

  /** The result with the two sides swapped: `compare(b,a)` equals `compare(a,b).mirror`. */
  def mirror: AffiliationCompat = this match
    case Missing(side)                 => Missing(side.mirror)
    case Compared(best, set, ps, l, r) =>
      Compared(best, set, ps.map(_.mirror).sortBy(p => (p.leftIndex, p.rightIndex)), r, l)

/** Affiliation compatibility, version [[AffiliationCompatibility.Version]]
  * (`affiliation-compat-v1`). Pure and deterministic: no I/O, no clock, no configuration.
  *
  * ADDITIVE: it is not part of features-v1 or blocking-v1, changes no signature, feature, key or
  * serialized contract, and is not called by them. Using it as a feature is a separate
  * entity-resolution policy. Changing any rule or list below requires a new version id.
  *
  * Normalisation of one raw affiliation string ([[significantTokens]]):
  *
  *   1. [[NameFold.fold]] (built on `Normalize.key`, normalize-v1): NFC, lowercase (Locale.ROOT),
  *      removal of combining marks on Latin letters, the NameFold letter table (sharp s to `ss`,
  *      ae, oe, o/l/d with stroke, eth, thorn, dotless i), then every run of characters that are
  *      not letters, marks or digits (punctuation, symbols, whitespace) becomes one space. Marks on
  *      non-Latin scripts are kept.
  *   2. Split on spaces into tokens.
  *   3. Drop every token in [[StopTokens]] (generic organisational words, their listed
  *      abbreviations, legal-form suffixes and function words in several languages).
  *   4. Drop every single-code-point token whose code point is a Latin-script letter (initials and
  *      possessive fragments such as the `s` of `King's`). Single digits and single letters of
  *      other scripts are kept.
  *   5. Remove duplicates, keeping the first occurrence.
  *
  * Abbreviations: only those listed in [[StopTokens]] (for example `univ`, `dept`, `inst`, `lab`)
  * are handled, by dropping them like the words they abbreviate. Acronyms are NOT expanded: `MIT`
  * and `Massachusetts Institute of Technology` share no token. Word order does not matter (tokens
  * are compared as sets).
  *
  * A string is USABLE when its significant-token list is non-empty. A side is missing when it has
  * no usable string: an empty list, or only blank, punctuation-only or stop-token-only strings.
  */
object AffiliationCompatibility:
  val Version = "affiliation-compat-v1"

  /** Stop tokens of affiliation-compat-v1, in folded form (after [[NameFold.fold]]). */
  val StopTokens: Set[String] = Set(
    // organisational kinds and units (English) and their abbreviations
    "university",
    "univ",
    "uni",
    "college",
    "school",
    "faculty",
    "department",
    "dept",
    "dep",
    "division",
    "div",
    "institute",
    "inst",
    "laboratory",
    "laboratories",
    "lab",
    "labs",
    "center",
    "centre",
    "ctr",
    "research",
    "group",
    "program",
    "programme",
    "unit",
    // organisational kinds (other languages, folded)
    "universitat",
    "universitaet",
    "universite",
    "universidad",
    "universidade",
    "universita",
    "universiteit",
    "uniwersytet",
    "universitet",
    "hochschule",
    "fakultat",
    "institut",
    "instituto",
    "istituto",
    "laboratoire",
    "laboratorio",
    "centro",
    "zentrum",
    // legal forms
    "inc",
    "ltd",
    "llc",
    "corp",
    "corporation",
    "co",
    "gmbh",
    "ag",
    "sa",
    // function words (English and other languages, folded)
    "of",
    "the",
    "and",
    "for",
    "in",
    "at",
    "on",
    "an",
    "de",
    "del",
    "della",
    "di",
    "da",
    "do",
    "dos",
    "das",
    "der",
    "des",
    "du",
    "la",
    "le",
    "les",
    "el",
    "et",
    "und",
    "fur",
    "y"
  )

  private def latinLetter(cp: Int): Boolean =
    Character.isLetter(cp) && Character.UnicodeScript.of(cp) == Character.UnicodeScript.LATIN

  private def droppableSingle(t: String): Boolean =
    NameFold.codePointLength(t) == 1 && latinLetter(t.codePointAt(0))

  private def significant(t: String): Boolean =
    t.nonEmpty && !StopTokens(t) && !droppableSingle(t)

  /** The significant tokens of one raw affiliation string (steps 1-5 above). */
  def significantTokens(raw: String): Vector[String] =
    NameFold.fold(raw).split(" ").toVector.filter(significant).distinct

  /** The usable affiliations of one side, in input order, with their input indices. */
  def usable(affiliations: Vector[String]): Vector[UsableAffiliation] =
    affiliations.zipWithIndex.flatMap { (raw, i) =>
      val tokens = significantTokens(raw)
      Option.when(tokens.nonEmpty)(UsableAffiliation(i, raw, tokens))
    }

  /** Jaccard of two non-empty token sets, rounded; never undefined for usable affiliations. */
  private def jaccard(a: Set[String], b: Set[String]): Double =
    Similarity.round6(Similarity.jaccard(a, b).getOrElse(0.0))

  private def pair(a: UsableAffiliation, b: UsableAffiliation): AffiliationPair =
    val sa = a.tokens.toSet
    val sb = b.tokens.toSet
    AffiliationPair(a.index, b.index, jaccard(sa, sb), sa.intersect(sb).toVector.sorted)

  /** Compares the affiliation strings of two sides, for example the `affiliations` of the two
    * signatures of a candidate pair. See [[AffiliationCompat]] for the semantics.
    */
  def compare(left: Vector[String], right: Vector[String]): AffiliationCompat =
    val l = usable(left)
    val r = usable(right)
    (l.isEmpty, r.isEmpty) match
      case (true, true)   => AffiliationCompat.Missing(AffiliationMissingSide.BOTH)
      case (true, false)  => AffiliationCompat.Missing(AffiliationMissingSide.LEFT)
      case (false, true)  => AffiliationCompat.Missing(AffiliationMissingSide.RIGHT)
      case (false, false) =>
        val scored = l.flatMap(a => r.map(b => pair(a, b)))
        val best = scored.map(_.jaccard).max
        AffiliationCompat.Compared(
          bestPairJaccard = best,
          setJaccard = jaccard(l.flatMap(_.tokens).toSet, r.flatMap(_.tokens).toSet),
          bestPairs = scored.filter(_.jaccard == best).sortBy(p => (p.leftIndex, p.rightIndex)),
          left = l,
          right = r
        )
