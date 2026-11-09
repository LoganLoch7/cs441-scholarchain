package scholarchain.core.validation

import java.text.Normalizer
import java.util.Locale

import scholarchain.core.id.{OpenAlexId, OpenAlexKind, Orcid}
import scholarchain.core.json.ScholarJson

/** A parsed source year: the raw source text as given, and the normalized value when it is valid.
  */
final case class SourceYear(raw: String, value: Option[Int] = None)

object SourceYear:
  given ScholarJson.ReadWriter[SourceYear] = ScholarJson.macroRW

/** A parsed source string attribute (DOI, arXiv ID, ...): raw text as given, normalized value when
  * valid.
  */
final case class SourceText(raw: String, value: Option[String] = None)

object SourceText:
  given ScholarJson.ReadWriter[SourceText] = ScholarJson.macroRW

/** Year plausibility bounds. PROPOSED policy, not a course requirement: `minYear` comes from
  * configuration and `maxYear` is the dataset snapshot year plus one, so the check never reads a
  * clock and stays deterministic for a given snapshot.
  */
final case class YearPolicy(minYear: Int, maxYear: Int)

/** Shared normalization functions, version [[Normalize.Version]]. Each returns the preserved raw
  * value, the normalized value and its ANNOTATE findings. Changing any function changes
  * `Normalize.Version`, which producers record in their provenance stepVersion.
  */
object Normalize:
  val Version = "normalize-v1"

  private def nfc(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC)

  /** Matching key for titles and names: NFC, lowercase (Locale.ROOT), NFC again, every run of
    * characters that are neither letters, combining marks nor digits replaced by one space,
    * trimmed.
    */
  def key(s: String): String =
    nfc(nfc(s).toLowerCase(Locale.ROOT)).replaceAll("""[^\p{L}\p{M}\p{N}]+""", " ").trim

  def title(raw: String): String = key(raw)
  def name(raw: String): String = key(raw)

  private def annotate(code: FindingCode, field: String, detail: String) =
    ValidationFinding.of(code, field, detail)

  /** Missing year: `None` plus `YEAR_MISSING`. Malformed (`YEAR_MALFORMED`) or implausible
    * (`YEAR_IMPLAUSIBLE`, see [[YearPolicy]]): raw kept, value `None`. A work without a valid year
    * is kept, but it is excluded from every windowed coauthor edge and metric, and the consuming
    * stage counts the exclusion.
    */
  def year(
      raw: Option[String],
      policy: YearPolicy
  ): (Option[SourceYear], Vector[ValidationFinding]) =
    raw match
      case None => (None, Vector(annotate(FindingCode.YEAR_MISSING, "year", "no year in source")))
      case Some(r) if r.isBlank =>
        (Some(SourceYear(r)), Vector(annotate(FindingCode.YEAR_MISSING, "year", "blank year")))
      case Some(r) =>
        val t = r.trim
        if !t.matches("[0-9]{4}") then
          (Some(SourceYear(r)), Vector(annotate(FindingCode.YEAR_MALFORMED, "year", s"'$r'")))
        else
          val y = t.toInt
          if y < policy.minYear || y > policy.maxYear then
            (
              Some(SourceYear(r)),
              Vector(
                annotate(
                  FindingCode.YEAR_IMPLAUSIBLE,
                  "year",
                  s"$y outside [${policy.minYear}, ${policy.maxYear}]"
                )
              )
            )
          else (Some(SourceYear(r, Some(y))), Vector.empty)

  private val DoiPrefixes =
    Vector(
      "https://doi.org/",
      "http://doi.org/",
      "https://dx.doi.org/",
      "http://dx.doi.org/",
      "doi:"
    )
  private val DoiPattern = """10\.[0-9]{4,9}/\S+""".r

  /** PROPOSED DOI rule (to be checked against Crossref guidance by review): strip one resolver or
    * `doi:` prefix (case-insensitive), trim, lowercase ASCII letters only (DOIs are ASCII
    * case-insensitive), then require `10.<4-9 digits>/<non-blank suffix>`.
    */
  def doi(raw: String, field: String = "doi"): (SourceText, Vector[ValidationFinding]) =
    val t = raw.trim
    val stripped = DoiPrefixes
      .find(p => t.regionMatches(true, 0, p, 0, p.length))
      .fold(t)(p => t.substring(p.length))
    val lowered = stripped.map(c => if c >= 'A' && c <= 'Z' then (c + 32).toChar else c)
    if DoiPattern.matches(lowered) then (SourceText(raw, Some(lowered)), Vector.empty)
    else (SourceText(raw), Vector(annotate(FindingCode.DOI_MALFORMED, field, s"'$raw'")))

  private val ArxivNew = """[0-9]{4}\.[0-9]{4,5}(v[0-9]+)?""".r
  private val ArxivOld = """[a-z-]+(\.[A-Z]{2})?/[0-9]{7}(v[0-9]+)?""".r

  /** PROPOSED arXiv rule: strip an `arXiv:` prefix, then accept the new (`2101.01234v2`) or old
    * (`hep-th/9901001`) identifier forms.
    */
  def arxiv(raw: String, field: String = "arxivId"): (SourceText, Vector[ValidationFinding]) =
    val t = raw.trim
    val stripped = if t.regionMatches(true, 0, "arxiv:", 0, 6) then t.substring(6) else t
    if ArxivNew.matches(stripped) || ArxivOld.matches(stripped) then
      (SourceText(raw, Some(stripped)), Vector.empty)
    else (SourceText(raw), Vector(annotate(FindingCode.ARXIV_MALFORMED, field, s"'$raw'")))

  /** ORCID iD: strip an `https://orcid.org/` prefix, uppercase a trailing `x`, validate the check
    * digit.
    */
  def orcid(raw: String, field: String = "orcid"): (SourceText, Vector[ValidationFinding]) =
    val t = raw.trim
    val stripped =
      Vector("https://orcid.org/", "http://orcid.org/")
        .find(p => t.regionMatches(true, 0, p, 0, p.length))
        .fold(t)(p => t.substring(p.length))
    val candidate = if stripped.endsWith("x") then stripped.dropRight(1) + "X" else stripped
    if Orcid.isValid(candidate) then (SourceText(raw, Some(candidate)), Vector.empty)
    else (SourceText(raw), Vector(annotate(FindingCode.ORCID_MALFORMED, field, s"'$raw'")))

  /** OpenAlex ID ([[OpenAlexId]] rule). When `kind` is given, the ID must be of that kind (W, A or
    * I); otherwise any v1 kind is accepted. Invalid: raw kept, `OPENALEX_ID_MALFORMED`.
    */
  def openAlex(
      raw: String,
      kind: Option[OpenAlexKind],
      field: String
  ): (SourceText, Vector[ValidationFinding]) =
    val accepted = OpenAlexId
      .normalize(raw)
      .filter(n => kind.forall(k => OpenAlexId.kindOf(n).contains(k)))
    accepted match
      case Some(n) => (SourceText(raw, Some(n)), Vector.empty)
      case None    =>
        val expected = kind.fold("")(k => s" (expected ${k.letter})")
        val detail = s"'$raw'$expected"
        (SourceText(raw), Vector(annotate(FindingCode.OPENALEX_ID_MALFORMED, field, detail)))

  private val RorPrefixes = Vector("https://ror.org/", "http://ror.org/")
  private val RorPattern = """0[0-9a-hjkmnp-tv-z]{6}[0-9]{2}""".r
  private val Crockford = "0123456789abcdefghjkmnpqrstvwxyz"

  /** PROPOSED ROR rule: strip one `https://ror.org/` or `http://ror.org/` prefix (case-insensitive)
    * and whitespace, lowercase ASCII letters, require `0` + 6 Crockford base32 characters + 2 check
    * digits, where the check digits equal `98 - (n * 100 mod 97)` for `n` the base32 value of the 6
    * characters (ISO/IEC 7064 MOD 97-10; checked against all 42 ROR IDs in the committed samples).
    * Normalized form: the bare 9-character ID. Invalid: raw kept, `ORGANIZATION_ID_MALFORMED`.
    */
  def ror(raw: String, field: String): (SourceText, Vector[ValidationFinding]) =
    val t = raw.trim
    val stripped = RorPrefixes
      .find(p => t.regionMatches(true, 0, p, 0, p.length))
      .fold(t)(p => t.substring(p.length))
    val lowered = stripped.map(c => if c >= 'A' && c <= 'Z' then (c + 32).toChar else c)
    val valid = RorPattern.matches(lowered) && {
      val n = lowered.substring(1, 7).foldLeft(0L)((acc, c) => acc * 32 + Crockford.indexOf(c))
      val check = 98 - ((n * 100) % 97)
      f"$check%02d" == lowered.substring(7)
    }
    if valid then (SourceText(raw, Some(lowered)), Vector.empty)
    else (SourceText(raw), Vector(organizationMalformed(field, raw)))

  private def organizationMalformed(field: String, raw: String): ValidationFinding =
    annotate(FindingCode.ORGANIZATION_ID_MALFORMED, field, s"'$raw'")

  private val DblpPidPrefixes = Vector("https://dblp.org/pid/", "http://dblp.org/pid/")
  private val DblpPidPattern = """[0-9a-z]+(/[0-9A-Za-z_-]+)+""".r

  /** DBLP person ID (pid) rule (entity-resolution-engineer, Phase 4): trim; strip one
    * `https://dblp.org/pid/` or `http://dblp.org/pid/` prefix (case-insensitive on the prefix
    * only); strip one trailing `.html` or `.xml`; then require `[0-9a-z]+(/[0-9A-Za-z_-]+)+`, case
    * kept (for example `249/8541-1`, `k/IrwinKing`). Invalid: raw kept, `DBLP_PID_MALFORMED`.
    */
  def dblpPid(raw: String, field: String): (SourceText, Vector[ValidationFinding]) =
    val t = raw.trim
    val stripped = DblpPidPrefixes
      .find(p => t.regionMatches(true, 0, p, 0, p.length))
      .fold(t)(p => t.substring(p.length))
    val bare = Vector(".html", ".xml")
      .find(s => stripped.endsWith(s))
      .fold(stripped)(s => stripped.stripSuffix(s))
    if DblpPidPattern.matches(bare) then (SourceText(raw, Some(bare)), Vector.empty)
    else (SourceText(raw), Vector(annotate(FindingCode.DBLP_PID_MALFORMED, field, s"'$raw'")))

  private val RinggoldPattern = """[1-9][0-9]{0,9}""".r

  /** PROPOSED Ringgold rule: trimmed, a positive decimal number without leading zeros, at most 10
    * digits. Invalid: raw kept, `ORGANIZATION_ID_MALFORMED`.
    */
  def ringgold(raw: String, field: String): (SourceText, Vector[ValidationFinding]) =
    val t = raw.trim
    if RinggoldPattern.matches(t) then (SourceText(raw, Some(t)), Vector.empty)
    else (SourceText(raw), Vector(organizationMalformed(field, raw)))

  /** `NO_AUTHORS` for an empty author list; `DUPLICATE_AUTHOR_NAME` for each normalized name that
    * occurs more than once (pair generation must still never pair a mention with itself).
    */
  def authorList(normalizedNames: Vector[String]): Vector[ValidationFinding] =
    if normalizedNames.isEmpty then
      Vector(annotate(FindingCode.NO_AUTHORS, "authors", "work has no authors in the source"))
    else
      normalizedNames.zipWithIndex
        .groupBy(_._1)
        .toVector
        .filter(_._2.size > 1)
        .sortBy(_._2.head._2)
        .map((n, occurrences) =>
          annotate(
            FindingCode.DUPLICATE_AUTHOR_NAME,
            "authors",
            s"'$n' at positions ${occurrences.map(_._2 + 1).mkString(",")}"
          )
        )

  /** `LARGE_TEAM` when a team exceeds the configured threshold (README:1155); the threshold is
    * configuration, never a constant.
    */
  def teamSize(size: Int, largeTeamThreshold: Int): Vector[ValidationFinding] =
    if size > largeTeamThreshold then
      Vector(
        annotate(
          FindingCode.LARGE_TEAM,
          "authors",
          s"$size authors > threshold $largeTeamThreshold"
        )
      )
    else Vector.empty
