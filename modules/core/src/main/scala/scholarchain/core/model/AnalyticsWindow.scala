package scholarchain.core.model

import scholarchain.core.enums.{DataScope, GraphCompleteness}
import scholarchain.core.id.{CodePointOrder, WorkId}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.{ColumnSchema, SchemaVersion}
import scholarchain.core.time.{WindowKey, WindowSpec}
import scholarchain.core.validation.ValidationFinding

/** Shared Phase 6 checks. */
private[model] object AnalyticsChecks:
  /** Relative tolerance for derived ratios (A = T / P). */
  val RatioTolerance = 1e-9

  def ratioMatches(actual: Double, numerator: Long, denominator: Long): Boolean =
    denominator > 0 && {
      val expected = numerator.toDouble / denominator.toDouble
      math.abs(actual - expected) <= RatioTolerance * math.max(1.0, math.abs(expected))
    }

  def yearInWindow(field: String, key: WindowKey, year: Int): Vector[ValidationFinding] =
    if key.window.contains(year) then Vector.empty
    else Vector(Checks.invariant(field, s"year $year is outside ${key.value}"))

  def sortedDistinct(field: String, values: Vector[String]): Vector[ValidationFinding] =
    if values == values.distinct.sorted(using CodePointOrder.ordering) then Vector.empty
    else Vector(Checks.invariant(field, "must be distinct and in code-point order"))

  def positive(field: String, n: Long): Vector[ValidationFinding] =
    if n >= 1 then Vector.empty else Vector(Checks.invariant(field, s"$n must be >= 1"))

  def nonNegative(fields: (String, Long)*): Vector[ValidationFinding] =
    fields.toVector.flatMap((f, n) => Checks.nonNegative(f, n))

  def bounded(field: String, s: String, max: Int): Vector[ValidationFinding] =
    if s.isBlank || s.length > max || s.exists(c => c.isControl) then
      Vector(Checks.invariant(field, s"must be 1..$max printable characters"))
    else Vector.empty

/** One configured window and its work population (D6), one row per window.
  *
  * Population: canonical DBLP works (one per workId, after identical duplicate lines are removed;
  * `duplicateWorkLinesRemoved` counts them). Every canonical work is exactly one of: inside the
  * window (`worksInWindow`), unknown year (`excludedUnknownYear`, in no numeric window but kept in
  * the unwindowed tables), or known year outside the window (`worksOutsideWindow`). The "all known
  * years" window must have `worksOutsideWindow == 0`.
  */
final case class WindowDefinition(
    window: WindowSpec,
    canonicalWorks: Long,
    worksInWindow: Long,
    excludedUnknownYear: Long,
    worksOutsideWindow: Long,
    duplicateWorkLinesRemoved: Long,
    dataScope: DataScope,
    provenance: Provenance
)

object WindowDefinition:
  given rw: ScholarJson.ReadWriter[WindowDefinition] = ScholarJson.macroRW

  def validate(d: WindowDefinition): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= WindowSpec.validate(d.window, "window")
    b ++= AnalyticsChecks.nonNegative(
      "canonicalWorks" -> d.canonicalWorks,
      "worksInWindow" -> d.worksInWindow,
      "excludedUnknownYear" -> d.excludedUnknownYear,
      "worksOutsideWindow" -> d.worksOutsideWindow,
      "duplicateWorkLinesRemoved" -> d.duplicateWorkLinesRemoved
    )
    if BigInt(d.worksInWindow) + d.excludedUnknownYear + d.worksOutsideWindow != d.canonicalWorks
    then
      b += Checks.invariant(
        "canonicalWorks",
        "must equal worksInWindow + excludedUnknownYear + worksOutsideWindow"
      )
    if d.window.isAllKnownYears && d.worksOutsideWindow != 0 then
      b += Checks.invariant("worksOutsideWindow", "'all known years' must contain every known year")
    b ++= Checks.provenance(d.provenance)
    b.result()

  given codec: RecordCodec[WindowDefinition] =
    RecordCodec(SchemaVersion.WindowDefinition, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[WindowDefinition](SchemaVersion.WindowDefinition)

/** Graph completeness and coverage of one window (D7), one row per window. Every other graph row of
  * the window carries the same `graphCompleteness` and refers here through `windowKey` for the
  * coverage numbers.
  *
  *   - `worksInWindow`: the window's work population; `worksCapped`: works with more distinct
  *     resolved researchers than `maxPairExpansionTeamSize` (they count toward P, T, A and M but
  *     produce no edges);
  *   - `resolvedWorkPairs`: sum over works of C(|R(w)|, 2); `resolvedWorkPairsCapped`: the same sum
  *     over capped works;
  *   - COMPLETE iff `worksCapped == 0`. A "complete graph" gate fails otherwise.
  */
final case class GraphCoverage(
    windowKey: WindowKey,
    graphCompleteness: GraphCompleteness,
    worksInWindow: Long,
    worksCapped: Long,
    resolvedWorkPairs: Long,
    resolvedWorkPairsCapped: Long,
    maxPairExpansionTeamSize: Int,
    researcherCount: Long,
    edgeCount: Long,
    provenance: Provenance
):
  def complete: Boolean = graphCompleteness == GraphCompleteness.COMPLETE

object GraphCoverage:
  given rw: ScholarJson.ReadWriter[GraphCoverage] = ScholarJson.macroRW

  def completenessFor(worksCapped: Long): GraphCompleteness =
    if worksCapped == 0 then GraphCompleteness.COMPLETE
    else GraphCompleteness.INCOMPLETE_EXPANSION_CAP

  def validate(c: GraphCoverage): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= AnalyticsChecks.nonNegative(
      "worksInWindow" -> c.worksInWindow,
      "worksCapped" -> c.worksCapped,
      "resolvedWorkPairs" -> c.resolvedWorkPairs,
      "resolvedWorkPairsCapped" -> c.resolvedWorkPairsCapped,
      "researcherCount" -> c.researcherCount,
      "edgeCount" -> c.edgeCount
    )
    b ++= AnalyticsChecks.positive("maxPairExpansionTeamSize", c.maxPairExpansionTeamSize.toLong)
    if c.worksCapped > c.worksInWindow then
      b += Checks.invariant("worksCapped", "more capped works than works")
    if c.resolvedWorkPairsCapped > c.resolvedWorkPairs then
      b += Checks.invariant("resolvedWorkPairsCapped", "more capped pairs than pairs")
    if c.graphCompleteness != completenessFor(c.worksCapped) then
      b += Checks.invariant("graphCompleteness", "COMPLETE iff worksCapped == 0")
    if (c.worksCapped == 0) != (c.resolvedWorkPairsCapped == 0) then
      b += Checks.invariant("resolvedWorkPairsCapped", "capped works always exclude pairs")
    if c.edgeCount > c.resolvedWorkPairs - c.resolvedWorkPairsCapped then
      b += Checks.invariant("edgeCount", "more edges than uncapped resolved work pairs")
    b ++= Checks.provenance(c.provenance)
    b.result()

  given codec: RecordCodec[GraphCoverage] = RecordCodec(SchemaVersion.GraphCoverage, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[GraphCoverage](SchemaVersion.GraphCoverage)

/** One work of a window excluded from pair expansion (D7): `distinctResolvedResearchers` (|R(w)|)
  * exceeds `maxPairExpansionTeamSize`; `excludedResolvedPairs = C(|R(w)|, 2)`.
  */
final case class CappedWork(
    windowKey: WindowKey,
    workId: WorkId,
    year: Int,
    distinctResolvedResearchers: Int,
    maxPairExpansionTeamSize: Int,
    excludedResolvedPairs: Long,
    provenance: Provenance
)

object CappedWork:
  given rw: ScholarJson.ReadWriter[CappedWork] = ScholarJson.macroRW

  def validate(c: CappedWork): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= AnalyticsChecks.yearInWindow("year", c.windowKey, c.year)
    b ++= AnalyticsChecks.positive("maxPairExpansionTeamSize", c.maxPairExpansionTeamSize.toLong)
    if c.distinctResolvedResearchers <= c.maxPairExpansionTeamSize then
      b += Checks.invariant("distinctResolvedResearchers", "a capped work exceeds the cap")
    else if c.excludedResolvedPairs != PairRules.pairCount(c.distinctResolvedResearchers) then
      b += Checks.invariant("excludedResolvedPairs", "must equal C(|R(w)|, 2)")
    b ++= Checks.provenance(c.provenance)
    b.result()

  given codec: RecordCodec[CappedWork] = RecordCodec(SchemaVersion.CappedWork, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[CappedWork](SchemaVersion.CappedWork)
