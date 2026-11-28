package scholarchain.core.model

import java.math.MathContext

import scholarchain.core.enums.{ConvergenceStatus, DataScope, GraphCompleteness, TemporalLimitation}
import scholarchain.core.id.ResearcherId
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.{ColumnSchema, ColumnType, SchemaVersion}
import scholarchain.core.time.WindowKey
import scholarchain.core.validation.ValidationFinding

// Phase 6 repair-01 (jobs 4 and 9): additive structure records. Every earlier record, field, ID
// formula and golden is unchanged.
//
// Shared definitions for the window-pair records (ResearcherStructureChange,
// WindowPartitionComparison):
//
//   - E = the earlier window, L = the later window, earlier.startYear < later.startYear.
//   - A researcher is PRESENT in a window when it has a component-membership row there (P >= 1).
//   - N = the researchers present in BOTH windows. Every pair and peer count below is taken over N
//     only (researchers that entered or left cannot be compared).
//   - A "block" is a component (componentId) or a community (communityId) of one window.
//   - Pair counts: a = number of unordered pairs {x, y} of N in the same E block; b = same for L;
//     retained r = pairs of N in the same E block AND the same L block. T = C(|N|, 2).
//   - Per researcher x in N (self excluded): earlier e = |B_E(x) ∩ N| - 1, later l = |B_L(x) ∩ N|
//     - 1, retained n = |B_E(x) ∩ B_L(x) ∩ N| - 1. Hence sum_x e = 2a, sum_x l = 2b and sum_x n =
//     2r.
//   - retention = r / a (pairs) or n / e (peers), defined iff the denominator is > 0; Jaccard = r /
//     (a + b - r) (pairs) or n / (e + l - n) (peers), defined iff that denominator is > 0.
//   - Adjusted Rand index (Hubert-Arabie, from pair counts): ARI = (2T r - 2ab) / (T(a + b) - 2ab),
//     undefined (None) iff T = 0 or the denominator is 0. It is recomputed EXACTLY with BigInt.
//     Note: two IDENTICAL partitions do NOT always give ARI 1. When both are a single block over
//     N (a = b = r = T > 0) the denominator is T * 2T - 2T^2 = 0, so ARI is None, not 1; the same
//     holds when both are all singletons (a = b = r = 0). Consumers must read None as
//     "undefined", never as "no agreement" or "perfect agreement".
//   - "largest component": a component whose size (over ALL members of the window, not only N)
//     equals the window's largest component size; with ties every such component is largest.
//   - comparable iff `limitations` is empty; `limitations` contains every limitation of
//     [[WindowKey.comparability]] and may add INCOMPLETE_GRAPH, UNCONVERGED_INPUT and
//     DIFFERENT_METRIC_VERSION. A comparable row is meant to have CONVERGED components and
//     accepted (CONVERGED) communities in both windows; every comparison value (overlaps, flows,
//     deltas) is None on a non-comparable row. REAL_SAMPLE rows are descriptive only (D4).
//   - What the validators cannot check: a record does not carry the convergence status of its
//     inputs, so comparability with respect to convergence relies on the PRODUCER adding
//     UNCONVERGED_INPUT to `limitations` whenever any input of either window (components,
//     communities, k-core) did not converge; a missing UNCONVERGED_INPUT is not detectable here.
//     In particular a comparable ResearcherStructureChange may carry a None side of `coreness` or
//     `participationCoefficient` (k-core not converged; coefficient undefined), and that change's
//     delta is then None.
//
// Ratio tolerance (AnalyticsChecks.RatioTolerance = 1e-9) against the exact fraction:
// |actual - expected| <= 1e-9 * max(1, |expected|), that is an ABSOLUTE tolerance of 1e-9 when
// |expected| <= 1 (every retention, Jaccard, fraction and ARI value here) and relative only when
// |expected| > 1.

/** Shared checks of the structure records. */
private[model] object StructureChecks:

  /** `actual` is finite and within 1e-9 * max(1, |expected|) of `expected` (absolute 1e-9 when
    * |expected| <= 1, relative above).
    */
  def doubleMatches(actual: Double, expected: Double): Boolean =
    val tolerance = AnalyticsChecks.RatioTolerance * math.max(1.0, math.abs(expected))
    !actual.isNaN && !actual.isInfinite && math.abs(actual - expected) <= tolerance

  /** `actual` equals the exact fraction num / den (den > 0) within the [[doubleMatches]] tolerance.
    */
  def fractionMatches(actual: Double, num: BigInt, den: BigInt): Boolean =
    den > 0 && doubleMatches(actual, PartitionComparison.fraction(num, den))

  /** Window-pair checks: strict start order, limitations and the comparable flag. */
  def windowPair(
      earlier: WindowKey,
      later: WindowKey,
      comparable: Boolean,
      limitations: Vector[TemporalLimitation]
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if earlier.window.startYear >= later.window.startYear then
      b += Checks.invariant("earlierWindowKey", "must start strictly before laterWindowKey")
    val required = WindowKey.comparability(earlier, later)
    if !required.forall(limitations.contains) then
      b += Checks.invariant("limitations", "must include every window limitation")
    if limitations.distinct.size != limitations.size then
      b += Checks.invariant("limitations", "duplicate limitation")
    if comparable != limitations.isEmpty then
      b += Checks.invariant("comparable", "comparable iff there is no limitation")
    b.result()

  /** A ratio num / den: present iff `defined` (the caller's presence rule, which includes den > 0),
    * equal to the exact fraction within the relative tolerance.
    */
  def ratio(
      field: String,
      defined: Boolean,
      num: BigInt,
      den: BigInt,
      actual: Option[Double]
  ): Vector[ValidationFinding] =
    (defined, actual) match
      case (true, Some(v)) =>
        if fractionMatches(v, num, den) then Vector.empty
        else Vector(Checks.invariant(field, s"must equal $num / $den"))
      case (false, None) => Vector.empty
      case _             => Vector(Checks.invariant(field, "present iff its denominator is > 0"))

  /** One overlap (earlier, later, retained, retention, jaccard): non-negative counts, retained at
    * most min(earlier, later), `bound` caps (earlier, later), retention r / e iff e is positive,
    * Jaccard r / (e + l - r) iff that denominator is positive; allowed only on a comparable row.
    */
  def overlap(
      field: String,
      e: Long,
      l: Long,
      r: Long,
      retention: Option[Double],
      jaccard: Option[Double],
      comparable: Boolean,
      bound: (Option[Long], Option[Long])
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if !comparable then b += Checks.invariant(field, "only on a comparable row")
    b ++= AnalyticsChecks.nonNegative(s"$field.earlier" -> e, s"$field.later" -> l)
    b ++= AnalyticsChecks.nonNegative(s"$field.retained" -> r)
    if r > math.min(e, l) then
      b += Checks.invariant(s"$field.retained", "cannot exceed min(earlier, later)")
    bound._1.filter(e > _).foreach(x => b += Checks.invariant(s"$field.earlier", s"exceeds $x"))
    bound._2.filter(l > _).foreach(x => b += Checks.invariant(s"$field.later", s"exceeds $x"))
    val ok = comparable && e >= 0 && l >= 0 && r >= 0
    b ++= ratio(s"$field.retention", ok && e > 0, r, e, retention)
    val union = BigInt(e) + l - r
    b ++= ratio(s"$field.jaccard", ok && union > 0, r, union, jaccard)
    b.result()

  /** An optional struct present iff the row is comparable. */
  def presentIffComparable[A](
      field: String,
      value: Option[A],
      comparable: Boolean
  )(check: A => Vector[ValidationFinding]): Vector[ValidationFinding] =
    value match
      case None =>
        if comparable then Vector(Checks.invariant(field, "required on a comparable row"))
        else Vector.empty
      case Some(v) => check(v)

/** Change of one count (or integer level) of one researcher between the two windows: a value is
  * None when it is undefined in that window (for example an unconverged computation); `delta` =
  * later - earlier is present iff the row is comparable and both values are present.
  */
final case class CountChange(
    earlier: Option[Long] = None,
    later: Option[Long] = None,
    delta: Option[Long] = None
)

object CountChange:
  given ScholarJson.ReadWriter[CountChange] = ScholarJson.macroRW

  /** Reference value; `delta` only when comparable and both values are present. */
  def of(earlier: Option[Long], later: Option[Long], comparable: Boolean): CountChange =
    val delta = for
      e <- earlier
      l <- later
      if comparable
    yield l - e
    CountChange(earlier, later, delta)

  def check(field: String, c: CountChange, comparable: Boolean): Vector[ValidationFinding] =
    (comparable, c.earlier, c.later, c.delta) match
      case (true, Some(e), Some(l), Some(d)) =>
        if BigInt(l) - e != BigInt(d) then
          Vector(Checks.invariant(s"$field.delta", "must equal later - earlier"))
        else Vector.empty
      case (true, Some(_), Some(_), None) | (_, _, _, Some(_)) =>
        Vector(
          Checks.invariant(s"$field.delta", "present iff comparable and both values are present")
        )
      case _ => Vector.empty

/** Change of one real-valued measure between the two windows; as [[CountChange]], with `delta`
  * equal to later - earlier within the relative tolerance 1e-9.
  */
final case class ValueChange(
    earlier: Option[Double] = None,
    later: Option[Double] = None,
    delta: Option[Double] = None
)

object ValueChange:
  given ScholarJson.ReadWriter[ValueChange] = ScholarJson.macroRW

  def of(earlier: Option[Double], later: Option[Double], comparable: Boolean): ValueChange =
    val delta = for
      e <- earlier
      l <- later
      if comparable
    yield l - e
    ValueChange(earlier, later, delta)

  def check(field: String, c: ValueChange, comparable: Boolean): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    Vector("earlier" -> c.earlier, "later" -> c.later, "delta" -> c.delta)
      .foreach((f, v) => v.foreach(x => b ++= Checks.finite(s"$field.$f", x)))
    (comparable, c.earlier, c.later, c.delta) match
      case (true, Some(e), Some(l), Some(d)) =>
        if !StructureChecks.doubleMatches(d, l - e) then
          b += Checks.invariant(s"$field.delta", "must equal later - earlier")
      case (true, Some(_), Some(_), None) | (_, _, _, Some(_)) =>
        b += Checks.invariant(s"$field.delta", "present iff comparable and both values are present")
      case _ => ()
    b.result()

/** Peer overlap of one researcher x of N between its blocks (component or community) of the two
  * windows, self excluded: `earlier` e = |B_E(x) ∩ N| - 1, `later` l = |B_L(x) ∩ N| - 1, `retained`
  * n = |B_E(x) ∩ B_L(x) ∩ N| - 1 (0 <= n <= min(e, l)); `retention` = n / e, present iff e > 0;
  * `jaccard` = n / (e + l - n), present iff e + l - n > 0.
  */
final case class PeerOverlap(
    earlier: Long,
    later: Long,
    retained: Long,
    retention: Option[Double] = None,
    jaccard: Option[Double] = None
)

object PeerOverlap:
  given ScholarJson.ReadWriter[PeerOverlap] = ScholarJson.macroRW

  /** Reference value from the three counts. */
  def of(earlier: Long, later: Long, retained: Long): PeerOverlap =
    PeerOverlap(
      earlier,
      later,
      retained,
      PartitionComparison.retention(retained, earlier),
      PartitionComparison.jaccard(retained, earlier, later)
    )

/** Pair overlap of two partitions of N (see the definitions at the top of this file): `earlier` a,
  * `later` b, `retained` r (r <= min(a, b), a and b <= C(|N|, 2)); `retention` = r / a iff a > 0;
  * `jaccard` = r / (a + b - r) iff that is > 0; `adjustedRandIndex` (exact BigInt recomputation)
  * iff T > 0 and its denominator is not 0.
  */
final case class PairOverlap(
    earlier: Long,
    later: Long,
    retained: Long,
    retention: Option[Double] = None,
    jaccard: Option[Double] = None,
    adjustedRandIndex: Option[Double] = None
)

object PairOverlap:
  given ScholarJson.ReadWriter[PairOverlap] = ScholarJson.macroRW

  /** Reference value from the three pair counts over n = |N| researchers. */
  def of(earlier: Long, later: Long, retained: Long, n: Long): PairOverlap =
    PairOverlap(
      earlier,
      later,
      retained,
      PartitionComparison.retention(retained, earlier),
      PartitionComparison.jaccard(retained, earlier, later),
      PartitionComparison.adjustedRandIndex(retained, earlier, later, n)
    )

  def check(
      field: String,
      p: PairOverlap,
      comparable: Boolean,
      researchersInBoth: Long
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val t = PartitionComparison.pairsOf(researchersInBoth)
    val bound = Option.when(t <= Long.MaxValue)(t.toLong)
    b ++= StructureChecks.overlap(
      field,
      p.earlier,
      p.later,
      p.retained,
      p.retention,
      p.jaccard,
      comparable,
      (bound, bound)
    )
    val counts = p.earlier >= 0 && p.later >= 0 && p.retained >= 0
    val n = researchersInBoth
    val exact =
      if comparable && counts then
        PartitionComparison.adjustedRandIndexExact(p.retained, p.earlier, p.later, n)
      else None
    (exact, p.adjustedRandIndex) match
      case (Some((num, den)), Some(v)) =>
        if !StructureChecks.fractionMatches(v, num, den) then
          b += Checks.invariant(s"$field.adjustedRandIndex", "!= (2Tr - 2ab) / (T(a + b) - 2ab)")
      case (None, None) => ()
      case _            =>
        b += Checks.invariant(
          s"$field.adjustedRandIndex",
          "present iff comparable, T > 0 and its denominator != 0"
        )
    b.result()

/** Researchers of N in a largest component of both windows (`stayed`), only of the later window
  * (`entered`) or only of the earlier window (`exited`); stayed + entered <= |N| and stayed +
  * exited <= |N|.
  */
final case class LargestComponentFlows(stayed: Long, entered: Long, exited: Long)

object LargestComponentFlows:
  given ScholarJson.ReadWriter[LargestComponentFlows] = ScholarJson.macroRW

/** Connected-component structure of one window (job 4), one row per window. It summarises the
  * window's component-summary rows (the same `algorithmVersion` and `graphCompleteness`).
  *
  *   - `researcherCount` n: researchers present in the window (component-membership rows), >= 1.
  *   - `componentStatus`: the window's component status. Only CONVERGED values are exact, so the
  *     five structure values are present iff CONVERGED (UNCONVERGED labels are not components and
  *     are never summarised, D7).
  *   - `componentCount` k; `largestComponentSize` L; `largestComponentCount` t: components of size
  *     L (ties); `singletonResearcherCount` s: researchers alone in their component (= the number
  *     of size-1 components); `largestComponentFraction` = L / n.
  *
  * Invariants, all checked when CONVERGED (with rest = k - s - t): L in 1..n; t at least 1 and t L
  * at most n; k in t..n; s in 0..k; n at least s + 2 (k - s); L = 1 implies s = k = t = n; L at
  * least 2 implies rest is not negative and n lies in s + L t + 2 rest .. s + L t + (L - 1) rest;
  * fraction = L / n. With INCOMPLETE_EXPANSION_CAP the values describe the window's published
  * (incomplete) graph.
  */
final case class ComponentWindowSummary(
    windowKey: WindowKey,
    researcherCount: Long,
    componentStatus: ConvergenceStatus,
    componentCount: Option[Long] = None,
    largestComponentSize: Option[Long] = None,
    largestComponentCount: Option[Long] = None,
    singletonResearcherCount: Option[Long] = None,
    largestComponentFraction: Option[Double] = None,
    algorithmVersion: String,
    graphCompleteness: GraphCompleteness,
    provenance: Provenance
)

object ComponentWindowSummary:
  given rw: ScholarJson.ReadWriter[ComponentWindowSummary] = ScholarJson.macroRW

  /** Reference structure values of one window. */
  final case class Counts(
      researcherCount: Long,
      componentCount: Long,
      largestComponentSize: Long,
      largestComponentCount: Long,
      singletonResearcherCount: Long
  ):
    def largestComponentFraction: Double =
      PartitionComparison.fraction(largestComponentSize, researcherCount)

  /** Pure reference computation from the sizes of every component of a window (each >= 1). */
  def counts(sizes: Iterable[Long]): Either[String, Counts] =
    val s = sizes.toVector
    if s.isEmpty then Left("a window with researchers has at least one component")
    else if s.exists(_ < 1) then Left("a component has at least one member")
    else
      val largest = s.max
      Right(
        Counts(
          researcherCount = s.sum,
          componentCount = s.size.toLong,
          largestComponentSize = largest,
          largestComponentCount = s.count(_ == largest).toLong,
          singletonResearcherCount = s.count(_ == 1L).toLong
        )
      )

  def validate(c: ComponentWindowSummary): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= Checks.label("algorithmVersion", c.algorithmVersion)
    b ++= AnalyticsChecks.positive("researcherCount", c.researcherCount)
    val converged = c.componentStatus == ConvergenceStatus.CONVERGED
    val longs = Vector(
      c.componentCount,
      c.largestComponentSize,
      c.largestComponentCount,
      c.singletonResearcherCount
    )
    val present = longs.count(_.nonEmpty) + c.largestComponentFraction.size
    if converged && present != 5 then
      b += Checks.invariant("componentStatus", "CONVERGED rows carry all five structure values")
    if !converged && present != 0 then
      b += Checks.invariant("componentStatus", "structure values exist only when CONVERGED")
    if converged && present == 5 then b ++= structure(c)
    b ++= Checks.provenance(c.provenance)
    b.result()

  private def structure(c: ComponentWindowSummary): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    def bad(f: String, d: String) = b += Checks.invariant(f, d)
    val n = BigInt(c.researcherCount)
    val k = BigInt(c.componentCount.get)
    val l = BigInt(c.largestComponentSize.get)
    val t = BigInt(c.largestComponentCount.get)
    val s = BigInt(c.singletonResearcherCount.get)
    if l < 1 || l > n then bad("largestComponentSize", "must be within 1..researcherCount")
    if t < 1 || t * l > n then
      bad("largestComponentCount", "must be >= 1 with count * size <= researcherCount")
    if k < t || k > n then
      bad("componentCount", "must be within largestComponentCount..researcherCount")
    if s < 0 || s > k then bad("singletonResearcherCount", "must be within 0..componentCount")
    if n < s + 2 * (k - s) then
      bad("researcherCount", "every non-singleton component has at least two members")
    if l == 1 && (s != k || k != n || t != k) then
      bad("largestComponentSize", "largest size 1 means every component is a singleton")
    if l >= 2 then
      val rest = k - s - t
      if rest < 0 then bad("componentCount", "must cover singletons and largest components")
      else if n < s + l * t + 2 * rest || n > s + l * t + (l - 1) * rest then
        bad("researcherCount", "inconsistent with the component structure")
    val f = c.largestComponentFraction.get
    if !StructureChecks.fractionMatches(f, l, n) then
      bad("largestComponentFraction", "must equal largestComponentSize / researcherCount")
    b.result()

  given codec: RecordCodec[ComponentWindowSummary] =
    RecordCodec(SchemaVersion.ComponentWindowSummary, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[ComponentWindowSummary](SchemaVersion.ComponentWindowSummary)

/** Change of one researcher's structural position between two windows (job 9), one row per
  * researcher present in BOTH windows of a configured window pair (definitions at the top of this
  * file; overlaps over N, self excluded).
  *
  *   - `componentSize`: size of the researcher's component over ALL its members (a side is None
  *     when that window's components did not converge; each size >= 1); a comparable row has both.
  *     `inLargestComponentEarlier` / `Later` are present iff that side's size is present.
  *   - `componentPeers` / `communityPeers`: [[PeerOverlap]] over the researcher's component /
  *     community, present iff the row is comparable; componentPeers earlier/later <= size - 1.
  *   - Bridge values (bridge-measure-v1 of each window, same weighting): `crossCommunityDegree`,
  *     `neighbouringCommunities` (= distinctNeighbouringCommunities; per side present iff
  *     crossCommunityDegree is, <= it, 0 iff it is 0) and `participationCoefficient` (a side is
  *     None when undefined; finite and within [0, 1)). `coreness`: exact k-core coreness (None when
  *     k-core did not converge; >= 0).
  *   - Every change's `delta` is present iff comparable and both values are present (later -
  *     earlier).
  *   - A COMPARABLE row may carry a None side of `coreness` or `participationCoefficient` (only
  *     `componentSize` must have both sides); it validates, with a None delta. That such a row is
  *     genuinely comparable relies on the producer adding UNCONVERGED_INPUT to `limitations` when
  *     k-core (or components or communities) did not converge in either window; the record cannot
  *     prove convergence (see the top of this file).
  */
final case class ResearcherStructureChange(
    researcherId: ResearcherId,
    earlierWindowKey: WindowKey,
    laterWindowKey: WindowKey,
    componentSize: CountChange,
    inLargestComponentEarlier: Option[Boolean] = None,
    inLargestComponentLater: Option[Boolean] = None,
    componentPeers: Option[PeerOverlap] = None,
    communityPeers: Option[PeerOverlap] = None,
    crossCommunityDegree: CountChange,
    neighbouringCommunities: CountChange,
    participationCoefficient: ValueChange,
    coreness: CountChange,
    comparable: Boolean,
    limitations: Vector[TemporalLimitation],
    dataScope: DataScope,
    metricVersion: String,
    provenance: Provenance
)

object ResearcherStructureChange:
  given rw: ScholarJson.ReadWriter[ResearcherStructureChange] = ScholarJson.macroRW

  def validate(c: ResearcherStructureChange): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= Checks.label("metricVersion", c.metricVersion)
    b ++= StructureChecks.windowPair(
      c.earlierWindowKey,
      c.laterWindowKey,
      c.comparable,
      c.limitations
    )
    val cmp = c.comparable
    // component size and largest-component flags
    val size = c.componentSize
    size.earlier.foreach(x => b ++= AnalyticsChecks.positive("componentSize.earlier", x))
    size.later.foreach(x => b ++= AnalyticsChecks.positive("componentSize.later", x))
    if cmp && (size.earlier.isEmpty || size.later.isEmpty) then
      b += Checks.invariant("componentSize", "a comparable row has both component sizes")
    b ++= CountChange.check("componentSize", size, cmp)
    if c.inLargestComponentEarlier.nonEmpty != size.earlier.nonEmpty then
      b += Checks.invariant("inLargestComponentEarlier", "present iff componentSize.earlier is")
    if c.inLargestComponentLater.nonEmpty != size.later.nonEmpty then
      b += Checks.invariant("inLargestComponentLater", "present iff componentSize.later is")
    // peer overlaps (over N, self excluded)
    val sizeBound = (size.earlier.map(_ - 1), size.later.map(_ - 1))
    b ++= StructureChecks.presentIffComparable("componentPeers", c.componentPeers, cmp) { p =>
      peerChecks("componentPeers", p, cmp, sizeBound)
    }
    b ++= StructureChecks.presentIffComparable("communityPeers", c.communityPeers, cmp) { p =>
      peerChecks("communityPeers", p, cmp, (None, None))
    }
    // bridge values
    val cross = c.crossCommunityDegree
    val neighbours = c.neighbouringCommunities
    b ++= CountChange.check("crossCommunityDegree", cross, cmp)
    b ++= CountChange.check("neighbouringCommunities", neighbours, cmp)
    b ++= bridgeSide("earlier", cross.earlier, neighbours.earlier)
    b ++= bridgeSide("later", cross.later, neighbours.later)
    val pc = c.participationCoefficient
    b ++= ValueChange.check("participationCoefficient", pc, cmp)
    Vector("earlier" -> pc.earlier, "later" -> pc.later).foreach { (side, v) =>
      v.filter(x => x.isNaN || x.isInfinite || x < 0.0 || x >= 1.0).foreach { x =>
        b += Checks.invariant(s"participationCoefficient.$side", s"$x must be within [0, 1)")
      }
    }
    b ++= CountChange.check("coreness", c.coreness, cmp)
    Vector("earlier" -> c.coreness.earlier, "later" -> c.coreness.later)
      .foreach((side, v) => v.foreach(x => b ++= Checks.nonNegative(s"coreness.$side", x)))
    b ++= Checks.provenance(c.provenance)
    b.result()

  private def peerChecks(
      field: String,
      p: PeerOverlap,
      comparable: Boolean,
      bound: (Option[Long], Option[Long])
  ): Vector[ValidationFinding] =
    StructureChecks.overlap(
      field,
      p.earlier,
      p.later,
      p.retained,
      p.retention,
      p.jaccard,
      comparable,
      bound
    )

  private def bridgeSide(
      side: String,
      cross: Option[Long],
      neighbours: Option[Long]
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val f = s"neighbouringCommunities.$side"
    cross.foreach(x => b ++= Checks.nonNegative(s"crossCommunityDegree.$side", x))
    neighbours.foreach(x => b ++= Checks.nonNegative(f, x))
    (cross, neighbours) match
      case (Some(x), Some(n)) =>
        if n > x then b += Checks.invariant(f, "cannot exceed crossCommunityDegree")
        if (n == 0) != (x == 0) then b += Checks.invariant(f, "0 iff crossCommunityDegree is 0")
      case (None, None) => ()
      case _            => b += Checks.invariant(f, "present iff crossCommunityDegree is")
    b.result()

  given codec: RecordCodec[ResearcherStructureChange] =
    RecordCodec(SchemaVersion.ResearcherStructureChange, rw, validate)

  private given ColumnType[CountChange] = ColumnType.struct[CountChange]
  private given ColumnType[ValueChange] = ColumnType.struct[ValueChange]
  private given ColumnType[PeerOverlap] = ColumnType.struct[PeerOverlap]
  val columns: ColumnSchema =
    ColumnSchema.derive[ResearcherStructureChange](SchemaVersion.ResearcherStructureChange)

/** Comparison of the component and community partitions of two windows (job 9), one row per
  * configured window pair (definitions at the top of this file; every pair count over N).
  *
  *   - Population: `researchersEarlier` / `researchersLater` present in each window,
  *     `researchersInBoth` = |N|, `researchersEntered` = later - both, `researchersLeft` = earlier
  *     - both (both <= min(earlier, later)).
  *   - `largestComponent`: [[LargestComponentFlows]] of N; `componentPairs` / `communityPairs`:
  *     [[PairOverlap]] of the component / community partitions. All three are present iff the row
  *     is comparable.
  */
final case class WindowPartitionComparison(
    earlierWindowKey: WindowKey,
    laterWindowKey: WindowKey,
    researchersEarlier: Long,
    researchersLater: Long,
    researchersInBoth: Long,
    researchersEntered: Long,
    researchersLeft: Long,
    largestComponent: Option[LargestComponentFlows] = None,
    componentPairs: Option[PairOverlap] = None,
    communityPairs: Option[PairOverlap] = None,
    comparable: Boolean,
    limitations: Vector[TemporalLimitation],
    dataScope: DataScope,
    metricVersion: String,
    provenance: Provenance
)

object WindowPartitionComparison:
  given rw: ScholarJson.ReadWriter[WindowPartitionComparison] = ScholarJson.macroRW

  def validate(w: WindowPartitionComparison): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= Checks.label("metricVersion", w.metricVersion)
    b ++= StructureChecks.windowPair(
      w.earlierWindowKey,
      w.laterWindowKey,
      w.comparable,
      w.limitations
    )
    val cmp = w.comparable
    b ++= AnalyticsChecks.nonNegative(
      "researchersEarlier" -> w.researchersEarlier,
      "researchersLater" -> w.researchersLater,
      "researchersInBoth" -> w.researchersInBoth,
      "researchersEntered" -> w.researchersEntered,
      "researchersLeft" -> w.researchersLeft
    )
    val both = w.researchersInBoth
    if both > math.min(w.researchersEarlier, w.researchersLater) then
      b += Checks.invariant("researchersInBoth", "cannot exceed min(earlier, later)")
    if BigInt(w.researchersEntered) != BigInt(w.researchersLater) - both then
      b += Checks.invariant("researchersEntered", "must equal researchersLater - InBoth")
    if BigInt(w.researchersLeft) != BigInt(w.researchersEarlier) - both then
      b += Checks.invariant("researchersLeft", "must equal researchersEarlier - InBoth")
    b ++= StructureChecks.presentIffComparable("largestComponent", w.largestComponent, cmp) { f =>
      flowChecks(f, cmp, both)
    }
    b ++= StructureChecks.presentIffComparable("componentPairs", w.componentPairs, cmp) { p =>
      PairOverlap.check("componentPairs", p, cmp, both)
    }
    b ++= StructureChecks.presentIffComparable("communityPairs", w.communityPairs, cmp) { p =>
      PairOverlap.check("communityPairs", p, cmp, both)
    }
    b ++= Checks.provenance(w.provenance)
    b.result()

  private def flowChecks(
      f: LargestComponentFlows,
      comparable: Boolean,
      both: Long
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if !comparable then b += Checks.invariant("largestComponent", "only on a comparable row")
    b ++= AnalyticsChecks.nonNegative(
      "largestComponent.stayed" -> f.stayed,
      "largestComponent.entered" -> f.entered,
      "largestComponent.exited" -> f.exited
    )
    if BigInt(f.stayed) + f.exited > both then
      b += Checks.invariant("largestComponent.exited", "stayed + exited exceeds InBoth")
    if BigInt(f.stayed) + f.entered > both then
      b += Checks.invariant("largestComponent.entered", "stayed + entered exceeds InBoth")
    b.result()

  given codec: RecordCodec[WindowPartitionComparison] =
    RecordCodec(SchemaVersion.WindowPartitionComparison, rw, validate)

  private given ColumnType[LargestComponentFlows] = ColumnType.struct[LargestComponentFlows]
  private given ColumnType[PairOverlap] = ColumnType.struct[PairOverlap]
  val columns: ColumnSchema =
    ColumnSchema.derive[WindowPartitionComparison](SchemaVersion.WindowPartitionComparison)

/** Pure reference oracle of the window-pair structure comparisons (definitions at the top of this
  * file). Inputs are the membership rows of two windows as `researcher -> block` maps (component or
  * community IDs, any string), covering EVERY researcher present in each window. It runs in memory
  * and is meant for tests and small fixtures, never for a Spark-scale graph.
  */
object PartitionComparison:
  /** C(n, 2) = n (n - 1) / 2 for n >= 0. */
  def pairsOf(n: Long): BigInt = if n < 2 then BigInt(0) else BigInt(n) * (n - 1) / 2

  /** The exact fraction num / den rounded once to the nearest Double (den != 0). */
  def fraction(num: BigInt, den: BigInt): Double =
    (BigDecimal(num, MathContext.DECIMAL128) / BigDecimal(den, MathContext.DECIMAL128)).toDouble

  /** Population counts of the two windows. */
  final case class Population(earlier: Long, later: Long, inBoth: Long, entered: Long, left: Long)

  final case class Result(
      population: Population,
      pairs: PairOverlap,
      peers: Map[String, PeerOverlap],
      largest: LargestComponentFlows
  )

  def retention(retained: Long, earlier: Long): Option[Double] =
    Option.when(earlier > 0)(fraction(retained, earlier))

  def jaccard(retained: Long, earlier: Long, later: Long): Option[Double] =
    val union = BigInt(earlier) + later - retained
    Option.when(union > 0)(fraction(retained, union))

  /** The exact ARI fraction (2T r - 2ab, T(a + b) - 2ab) with T = C(n, 2); None iff T = 0 or the
    * denominator is 0. Identical one-block partitions (a = b = r = T > 0) give None, NOT 1: the
    * denominator T * 2T - 2T^2 is 0. Identical all-singleton partitions (a = b = r = 0) give None
    * as well.
    */
  def adjustedRandIndexExact(retained: Long, a: Long, b: Long, n: Long): Option[(BigInt, BigInt)] =
    val t = pairsOf(n)
    val ab2 = BigInt(2) * a * b
    val num = BigInt(2) * t * retained - ab2
    val den = t * (BigInt(a) + b) - ab2
    if t == 0 || den == 0 then None
    else if den > 0 then Some((num, den))
    else Some((-num, -den))

  /** The adjusted Rand index from pair counts over n researchers, the exact fraction rounded once.
    */
  def adjustedRandIndex(retained: Long, a: Long, b: Long, n: Long): Option[Double] =
    adjustedRandIndexExact(retained, a, b, n).map((num, den) => fraction(num, den))

  def compare(earlier: Map[String, String], later: Map[String, String]): Result =
    val both = earlier.keySet.intersect(later.keySet)
    val population = Population(
      earlier.size.toLong,
      later.size.toLong,
      both.size.toLong,
      (later.size - both.size).toLong,
      (earlier.size - both.size).toLong
    )
    val sizeE = both.groupBy(earlier).view.mapValues(_.size.toLong).toMap
    val sizeL = both.groupBy(later).view.mapValues(_.size.toLong).toMap
    val sizeEL = both.groupBy(r => (earlier(r), later(r))).view.mapValues(_.size.toLong).toMap
    def pairs(sizes: Iterable[Long]): Long = sizes.map(pairsOf).sum.toLong
    val counts = PairOverlap.of(
      pairs(sizeE.values),
      pairs(sizeL.values),
      pairs(sizeEL.values),
      both.size.toLong
    )
    def peersOf(r: String): PeerOverlap =
      PeerOverlap.of(sizeE(earlier(r)) - 1, sizeL(later(r)) - 1, sizeEL((earlier(r), later(r))) - 1)
    val peers = both.iterator.map(r => r -> peersOf(r)).toMap
    def largestBlocks(m: Map[String, String]): Set[String] =
      val full = m.values.groupBy(identity).view.mapValues(_.size).toMap
      if full.isEmpty then Set.empty
      else
        val max = full.values.max
        full.collect { case (block, size) if size == max => block }.toSet
    val (le, ll) = (largestBlocks(earlier), largestBlocks(later))
    val inLargestE = both.filter(r => le(earlier(r)))
    val inLargestL = both.filter(r => ll(later(r)))
    Result(
      population,
      counts,
      peers,
      LargestComponentFlows(
        (inLargestE intersect inLargestL).size.toLong,
        (inLargestL diff inLargestE).size.toLong,
        (inLargestE diff inLargestL).size.toLong
      )
    )
