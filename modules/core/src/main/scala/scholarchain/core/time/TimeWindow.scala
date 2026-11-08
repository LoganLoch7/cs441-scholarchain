package scholarchain.core.time

import scholarchain.core.json.ScholarJson
import scholarchain.core.validation.{FindingCode, ValidationFinding}

/** An inclusive year window `[startYear, endYear]`. Windows are configuration, never hard-coded
  * (README:1078); README:100 asks for yearly snapshots or configurable windows.
  */
final case class TimeWindow(startYear: Int, endYear: Int):
  def contains(year: Int): Boolean = year >= startYear && year <= endYear

object TimeWindow:
  given ScholarJson.ReadWriter[TimeWindow] = ScholarJson.macroRW

  /** README:1081: a window whose start year exceeds its end year is rejected. */
  def validate(w: TimeWindow, field: String): Vector[ValidationFinding] =
    if w.startYear > w.endYear then
      Vector(
        ValidationFinding.of(
          FindingCode.TIME_WINDOW_INVERTED,
          field,
          s"startYear ${w.startYear} exceeds endYear ${w.endYear}"
        )
      )
    else Vector.empty

  def of(startYear: Int, endYear: Int): Either[ValidationFinding, TimeWindow] =
    val w = TimeWindow(startYear, endYear)
    validate(w, "window").headOption.toLeft(w)
