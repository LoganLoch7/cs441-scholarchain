package scholarchain.core.blocking

import java.text.Normalizer

import scholarchain.core.validation.Normalize

/** A parsed personal name (blocking-v1): folded tokens without the DBLP homonym suffix and without
  * a generational suffix. `family` is the last token and `givenNames` the earlier ones (the
  * specification's `given`, renamed because `given` is a Scala 3 keyword). `homonymSuffix` is kept
  * as data and never used in any key or feature.
  */
final case class ParsedName(tokens: Vector[String], homonymSuffix: Option[String] = None):
  require(tokens.nonEmpty, "a parsed name has at least one token")
  def family: String = tokens.last
  def givenNames: Vector[String] = tokens.init
  def multiToken: Boolean = tokens.size > 1

  /** The name string of features-v1: the tokens joined by single spaces. */
  def nameString: String = tokens.mkString(" ")

/** Folding, name parsing and title primitives of blocking-v1 (entity-resolution-engineer
  * specification, section 0). [[Normalize]] stays `normalize-v1` and unchanged. Changing any list
  * or rule here is a match-policy change requiring entity-resolution-engineer review.
  */
object NameFold:
  private val Table: Map[Int, String] = Map(
    0x00df -> "ss",
    0x00e6 -> "ae",
    0x0153 -> "oe",
    0x00f8 -> "o",
    0x0142 -> "l",
    0x0111 -> "d",
    0x00f0 -> "d",
    0x00fe -> "th",
    0x0131 -> "i"
  )

  /** The general categories of `\p{M}`: Mn, Me and Mc. */
  private val MarkTypes: Set[Int] = Set(
    Character.NON_SPACING_MARK.toInt,
    Character.ENCLOSING_MARK.toInt,
    Character.COMBINING_SPACING_MARK.toInt
  )

  private def isMark(cp: Int): Boolean = MarkTypes(Character.getType(cp))

  def codePointLength(s: String): Int = s.codePointCount(0, s.length)

  def firstCodePoint(s: String): String = new String(Character.toChars(s.codePointAt(0)))

  /** fold(s): `Normalize.key`, NFD, removal of every mark whose nearest preceding non-mark code
    * point is of script LATIN (marks of other scripts are kept), the per-code-point table (sharp s
    * to `ss`, ae, oe, o with stroke, l with stroke, d with stroke, eth, thorn, dotless i), NFC,
    * then `Normalize.key` again. The result holds letters, marks, digits and single spaces only.
    */
  def fold(s: String): String =
    val decomposed = Normalizer.normalize(Normalize.key(s), Normalizer.Form.NFD)
    val out = new java.lang.StringBuilder
    var latinBase = false
    decomposed.codePoints().toArray.foreach { cp =>
      val mark = isMark(cp)
      if mark && !latinBase then out.appendCodePoint(cp)
      if !mark then
        latinBase = Character.UnicodeScript.of(cp) == Character.UnicodeScript.LATIN
        out.append(Table.getOrElse(cp, new String(Character.toChars(cp))))
    }
    Normalize.key(Normalizer.normalize(out.toString, Normalizer.Form.NFC))

  /** The display name of an entity: `given + " " + family` when both are present, `family` alone
    * when only it is present, otherwise the display name, reordered to `after + " " + before` when
    * it contains exactly one comma. Blank values count as absent.
    */
  def displayOf(
      givenName: Option[String],
      familyName: Option[String],
      display: Option[String]
  ): Option[String] =
    def present(o: Option[String]) = o.filterNot(_.isBlank)
    (present(givenName), present(familyName)) match
      case (Some(g), Some(f)) => Some(s"$g $f")
      case (None, Some(f))    => Some(f)
      case _                  =>
        present(display).map { d =>
          if d.count(_ == ',') == 1 then
            val i = d.indexOf(',')
            s"${d.substring(i + 1).trim} ${d.substring(0, i).trim}"
          else d
        }

  private val Stoplist: Set[String] =
    Set("et al", "anonymous", "anon", "unknown", "others", "n a", "nn", "no name")
  private val Generational: Set[String] = Set("jr", "sr", "ii", "iii", "iv")
  private val HomonymSuffix = "[0-9]{4}".r

  def parseName(display: String): Either[DegenerateReason, ParsedName] =
    val all = fold(display).split(" ").toVector.filter(_.nonEmpty)
    val (withoutSuffix, suffix) =
      if all.nonEmpty && HomonymSuffix.matches(all.last) then (all.init, Some(all.last))
      else (all, None)
    val tokens =
      if withoutSuffix.size > 1 && Generational(withoutSuffix.last) then withoutSuffix.init
      else withoutSuffix
    if tokens.isEmpty then Left(DegenerateReason.NAME_EMPTY)
    else if Stoplist(tokens.mkString(" ")) then Left(DegenerateReason.NAME_STOPLISTED)
    else if tokens.size > 1 && codePointLength(tokens.last) < 2 then
      Left(DegenerateReason.FAMILY_TOO_SHORT)
    else if tokens.size == 1 && codePointLength(tokens.head) < 2 then
      Left(DegenerateReason.NAME_EMPTY)
    else Right(ParsedName(tokens, suffix))

  /** P(name): `family|<first code point of the first given name>` for a multi-token name, the token
    * itself for a single-token name.
    */
  def primaryPayload(name: ParsedName): String =
    if name.multiToken then s"${name.family}|${firstCodePoint(name.givenNames.head)}"
    else name.tokens.head

  private val Markup = """</?[A-Za-z][A-Za-z0-9:-]*(\s[^<>]*)?/?>""".r

  def titleFold(title: String): String = fold(Markup.replaceAllIn(title, " "))

  private val Stopwords: Set[String] = Set(
    "a",
    "an",
    "the",
    "of",
    "for",
    "and",
    "in",
    "on",
    "to",
    "with",
    "via",
    "by",
    "from",
    "at",
    "as",
    "is",
    "are",
    "its",
    "into",
    "using",
    "towards",
    "toward"
  )

  def titleTokens(title: String): Vector[String] =
    titleFold(title).split(" ").toVector.filter(_.nonEmpty)

  def significantTokens(title: String): Vector[String] = titleTokens(title).filterNot(Stopwords)

  private val GenericTitles: Set[String] = Set(
    "preface",
    "foreword",
    "editorial",
    "introduction",
    "front matter",
    "frontmatter",
    "back matter",
    "index",
    "author index",
    "contents",
    "table of contents",
    "erratum",
    "corrigendum",
    "keynote",
    "keynote talk",
    "invited talk",
    "panel",
    "panel discussion",
    "obituary",
    "in memoriam",
    "guest editorial",
    "editors note",
    "editor s note"
  )

  def titleDegenerate(title: String): Option[DegenerateReason] =
    if GenericTitles(titleFold(title)) then Some(DegenerateReason.TITLE_GENERIC)
    else if significantTokens(title).size < 2 then Some(DegenerateReason.TITLE_TOO_FEW_TOKENS)
    else None
