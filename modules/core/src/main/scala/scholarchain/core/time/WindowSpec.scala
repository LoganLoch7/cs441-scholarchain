package scholarchain.core.time

import scholarchain.core.enums.TemporalLimitation
import scholarchain.core.json.ScholarJson
import scholarchain.core.validation.{FindingCode, ValidationFinding}

/** Versioned rule deciding whether a work belongs to a numeric window (D6). `token` enters the
  * [[WindowKey]]; a different rule is a new case with a new token, never a redefinition.
  *
  * `VALID_YEAR_INCLUSIVE_V1`: a work is in `[startYear, endYear]` iff it has a VALID year (the
  * normalized `WorkRecord.validYear`) and `startYear <= year <= endYear`. A work with an unknown
  * (missing, malformed or implausible) year is in NO numeric window; it is counted as
  * `excludedUnknownYear` and stays in the unwindowed node and authorship tables.
  */
enum WindowInclusionRule(val token: String):
  case VALID_YEAR_INCLUSIVE_V1 extends WindowInclusionRule("valid-year-inclusive-v1")

  def includes(window: TimeWindow, validYear: Option[Int]): Boolean = this match
    case VALID_YEAR_INCLUSIVE_V1 => validYear.exists(window.contains)

object WindowInclusionRule:
  given ScholarJson.ReadWriter[WindowInclusionRule] =
    ScholarJson.enumReadWriter("WindowInclusionRule", WindowInclusionRule.values)

  def fromToken(token: String): Option[WindowInclusionRule] = values.find(_.token == token)

/** Stable window key: `window:<rule token>:<startYear>-<endYear>`, years 0..9999 without leading
  * zeros, `startYear <= endYear`. Example: `window:valid-year-inclusive-v1:2015-2026`. It is the
  * window column (and partition key) of every windowed Phase 6 row and an input of window-scoped
  * stable IDs. It contains no comma, quote, whitespace or control character.
  */
opaque type WindowKey = String

object WindowKey:
  private val Pattern = """window:([a-z][a-z0-9-]*):(0|[1-9][0-9]{0,3})-(0|[1-9][0-9]{0,3})""".r

  def parse(s: String): Either[String, WindowKey] = s match
    case Pattern(token, start, end) =>
      if WindowInclusionRule.fromToken(token).isEmpty then
        Left(s"WindowKey '$s' names an unknown inclusion rule '$token'")
      else if start.toInt > end.toInt then Left(s"WindowKey '$s' has startYear > endYear")
      else Right(s)
    case _ => Left(s"WindowKey '$s' is not window:<rule>:<startYear>-<endYear>")

  def of(rule: WindowInclusionRule, window: TimeWindow): Either[String, WindowKey] =
    parse(s"window:${rule.token}:${window.startYear}-${window.endYear}")

  extension (k: WindowKey)
    def value: String = k
    def rule: WindowInclusionRule =
      WindowInclusionRule.fromToken(k.split(':')(1)).getOrElse(throw IllegalStateException(k))
    def window: TimeWindow =
      val years = k.split(':')(2).split('-')
      TimeWindow(years(0).toInt, years(1).toInt)
    def includes(validYear: Option[Int]): Boolean = rule.includes(window, validYear)

  given ScholarJson.ReadWriter[WindowKey] =
    ScholarJson.validatedString[WindowKey]("WindowKey", k => k, parse)

  /** Why two windows cannot be compared as "earlier versus later" (empty = comparable): different
    * inclusion rules, different widths, the same window, or overlapping windows.
    */
  def comparability(a: WindowKey, b: WindowKey): Vector[TemporalLimitation] =
    val (wa, wb) = (a.window, b.window)
    val out = Vector.newBuilder[TemporalLimitation]
    if a.rule != b.rule then out += TemporalLimitation.DIFFERENT_INCLUSION_RULE
    if wa.endYear - wa.startYear != wb.endYear - wb.startYear then
      out += TemporalLimitation.DIFFERENT_WIDTH
    if wa == wb then out += TemporalLimitation.SAME_WINDOW
    else if wa.startYear <= wb.endYear && wb.startYear <= wa.endYear then
      out += TemporalLimitation.OVERLAPPING_WINDOWS
    out.result()

  def comparable(a: WindowKey, b: WindowKey): Boolean = comparability(a, b).isEmpty

  /** D6: additivity of counts over windows may be asserted ONLY when `parts` is a non-overlapping,
    * gap-free partition of `whole` under the same inclusion rule. Order of `parts` is irrelevant.
    */
  def isPartition(parts: Iterable[WindowKey], whole: WindowKey): Boolean =
    val ws = parts.toVector.sortBy(_.window.startYear)
    ws.nonEmpty && ws.forall(_.rule == whole.rule) &&
    ws.head.window.startYear == whole.window.startYear &&
    ws.last.window.endYear == whole.window.endYear &&
    ws.zip(ws.drop(1)).forall((x, y) => x.window.endYear + 1 == y.window.startYear)

/** A configured analysis window (D6): its key, inclusive years, inclusion rule and a human label.
  *
  *   - `windowKey` must equal `WindowKey.of(inclusionRule, [startYear, endYear])`.
  *   - The widest numeric window is labelled exactly [[WindowSpec.AllKnownYearsLabel]] ("all known
  *     years"); no label may claim "all time" (case-insensitive), because unknown-year works are
  *     never inside a numeric window. Run-level checks (at most one such window, and it contains
  *     every other window) are in [[scholarchain.core.model.SparkRunParameters]]; a window
  *     population check (no known-year work outside it) is in
  *     [[scholarchain.core.model.WindowDefinition]].
  */
final case class WindowSpec(
    windowKey: WindowKey,
    startYear: Int,
    endYear: Int,
    inclusionRule: WindowInclusionRule,
    label: String
):
  def window: TimeWindow = TimeWindow(startYear, endYear)
  def includes(validYear: Option[Int]): Boolean = inclusionRule.includes(window, validYear)
  def isAllKnownYears: Boolean = label == WindowSpec.AllKnownYearsLabel

object WindowSpec:
  given ScholarJson.ReadWriter[WindowSpec] = ScholarJson.macroRW

  val AllKnownYearsLabel = "all known years"
  val MaxLabelLength = 64

  def of(
      rule: WindowInclusionRule,
      window: TimeWindow,
      label: String
  ): Either[Vector[ValidationFinding], WindowSpec] =
    WindowKey.of(rule, window) match
      case Left(err) =>
        Left(Vector(ValidationFinding.of(FindingCode.INVARIANT_VIOLATED, "windowKey", err)))
      case Right(key) =>
        val spec = WindowSpec(key, window.startYear, window.endYear, rule, label)
        val findings = validate(spec, "window")
        if findings.isEmpty then Right(spec) else Left(findings)

  def allKnownYears(
      rule: WindowInclusionRule,
      window: TimeWindow
  ): Either[Vector[ValidationFinding], WindowSpec] = of(rule, window, AllKnownYearsLabel)

  def validate(s: WindowSpec, field: String): Vector[ValidationFinding] =
    def bad(f: String, d: String) =
      ValidationFinding.of(FindingCode.INVARIANT_VIOLATED, s"$field.$f", d)
    val b = Vector.newBuilder[ValidationFinding]
    val inverted = TimeWindow.validate(s.window, s"$field.startYear")
    b ++= inverted
    if inverted.isEmpty && !WindowKey.of(s.inclusionRule, s.window).contains(s.windowKey) then
      b += bad("windowKey", "windowKey != window:<rule>:<startYear>-<endYear>")
    if s.label.isBlank || s.label.length > MaxLabelLength || s.label.exists(_.isControl) then
      b += bad("label", s"label must be 1..$MaxLabelLength printable characters")
    if s.label.toLowerCase(java.util.Locale.ROOT).contains("all time") then
      b += bad("label", "a numeric window is never 'all time'; use 'all known years'")
    b.result()
