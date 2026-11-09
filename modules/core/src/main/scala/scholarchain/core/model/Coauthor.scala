package scholarchain.core.model

import scholarchain.core.id.{AuthorMentionId, CanonicalPair, CodePointOrder, CoauthorEdgeId}
import scholarchain.core.id.{ResearcherId, WorkId}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.time.TimeWindow
import scholarchain.core.validation.{FindingCode, ValidationFinding}

/** Pure pair-ordering and invariant helpers. Distributed pair generation, deduplication and
  * aggregation belong to the Hadoop and Spark stages (human ruling).
  */
object PairRules:
  /** Number of undirected pairs a team of `n` authors induces before consolidation (README:102). */
  def pairCount(n: Int): Long =
    require(n >= 0, "team size must be >= 0")
    if n < 2 then 0L else n.toLong * (n - 1) / 2

  /** Whether a team of `teamSize` authors is expanded into author-mention pair candidates: at most
    * `maxPairExpansionTeamSize` (configuration `ingestion.maxPairExpansionTeamSize`) authors. A
    * larger work is kept but yields no CoauthorPairCandidate; the producing stage counts it.
    */
  def pairExpansionAllowed(teamSize: Int, maxPairExpansionTeamSize: Int): Boolean =
    teamSize <= maxPairExpansionTeamSize

  /** README:1081: on the wire, an undirected pair must already be in canonical order. A reversed
    * pair is rejected, never silently swapped.
    */
  def checkWireOrder(a: String, b: String, field: String): Vector[ValidationFinding] =
    val c = CodePointOrder.compare(a, b)
    if c == 0 then
      Vector(ValidationFinding.of(FindingCode.SELF_PAIR, field, s"'$a' paired with itself"))
    else if c > 0 then
      Vector(
        ValidationFinding.of(
          FindingCode.PAIR_ORDER_INVALID,
          field,
          s"'$a' must precede '$b' in code-point order"
        )
      )
    else Vector.empty

/** One unordered coauthor pair of one work, before entity resolution (README:1152-1154): the two
  * mentions ordered by author position (`positionA < positionB`).
  */
final case class CoauthorPairCandidate(
    workId: WorkId,
    year: Option[Int] = None,
    mentionA: AuthorMentionId,
    positionA: Int,
    mentionB: AuthorMentionId,
    positionB: Int,
    provenance: Provenance
)

object CoauthorPairCandidate:
  given rw: ScholarJson.ReadWriter[CoauthorPairCandidate] = ScholarJson.macroRW

  def validate(p: CoauthorPairCandidate): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if p.mentionA.workId != p.workId || p.mentionB.workId != p.workId then
      b += Checks.invariant("mentionA/mentionB", "both mentions must belong to workId")
    if p.mentionA.position != p.positionA || p.mentionB.position != p.positionB then
      b += Checks.invariant("positionA/positionB", "positions must match the mention IDs")
    if p.positionA == p.positionB then
      b += Checks.reject(FindingCode.SELF_PAIR, "positionB", "a mention cannot pair with itself")
    else if p.positionA > p.positionB then
      b += Checks.reject(
        FindingCode.PAIR_ORDER_INVALID,
        "positionA",
        "positionA must be < positionB"
      )
    b ++= Checks.provenance(p.provenance)
    b.result()

  given codec: RecordCodec[CoauthorPairCandidate] =
    RecordCodec(SchemaVersion.CoauthorPairCandidate, rw, validate)

/** Consolidated undirected coauthorship for one canonical researcher pair and one time window
  * (README:603-611, README:664). `researcherA < researcherB` in code-point order.
  *
  *   - `jointPublicationCount`: distinct works coauthored within the window;
  *   - first/last collaboration years: min/max year of those works (works without a valid year are
  *     excluded from windowed edges and counted by the consuming stage);
  *   - `representativeWorkIds`: at most K (configuration) work IDs, distinct and in code-point
  *     order; `supportRef` optionally points to the full support list.
  */
final case class CoauthorEdge(
    edgeId: CoauthorEdgeId,
    researcherA: ResearcherId,
    researcherB: ResearcherId,
    window: TimeWindow,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    representativeWorkIds: Vector[WorkId],
    supportRef: Option[String] = None,
    policyVersion: String,
    provenance: Provenance
)

object CoauthorEdge:
  given rw: ScholarJson.ReadWriter[CoauthorEdge] = ScholarJson.macroRW

  def validate(e: CoauthorEdge): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val order = PairRules.checkWireOrder(e.researcherA.value, e.researcherB.value, "researcherA")
    b ++= order
    val window = TimeWindow.validate(e.window, "window")
    b ++= window
    val label = Checks.label("policyVersion", e.policyVersion)
    b ++= label
    // formula inputs are validated first, so the digest cannot fail
    if order.isEmpty && label.isEmpty then
      CanonicalPair.of(e.researcherA, e.researcherB).foreach { pair =>
        if CoauthorEdgeId.of(pair, e.window, e.policyVersion) != e.edgeId then
          b += Checks.reject(FindingCode.MALFORMED_STABLE_ID, "edgeId", "edgeId != formula")
      }
    if e.jointPublicationCount < 1 then
      b += Checks.invariant("jointPublicationCount", "an edge needs at least one joint work")
    if e.firstCollaborationYear > e.lastCollaborationYear then
      b += Checks.invariant("firstCollaborationYear", "first year exceeds last year")
    if window.isEmpty && !(e.window.contains(e.firstCollaborationYear) &&
        e.window.contains(e.lastCollaborationYear))
    then b += Checks.invariant("window", "collaboration years must lie inside the window")
    val reps = e.representativeWorkIds.map(_.value)
    if reps.isEmpty then b += Checks.invariant("representativeWorkIds", "must not be empty")
    if reps != reps.distinct.sorted(using CodePointOrder.ordering) then
      b += Checks.invariant("representativeWorkIds", "must be distinct and in code-point order")
    if reps.size.toLong > e.jointPublicationCount then
      b += Checks.invariant("representativeWorkIds", "more representatives than joint works")
    b ++= Checks.provenance(e.provenance)
    b.result()

  given codec: RecordCodec[CoauthorEdge] = RecordCodec(SchemaVersion.CoauthorEdge, rw, validate)

  /** Pure shared two-record operation (human ruling): merges two partial edges of the same pair,
    * window, policy, supportRef and provenance.
    *
    * PRECONDITION: the two partials were computed over DISJOINT sets of works. Counts are added, so
    * overlapping partials would double-count; this function cannot detect overlap. Distributed
    * aggregation and work deduplication belong to the Spark stage, not to core.
    *
    * Counts add (overflow-checked), years take min/max, and the representatives are the K
    * code-point-smallest distinct work IDs of the union. Associative and commutative for valid
    * inputs. Never returns an invalid edge: each input must pass [[validate]] with no REJECT
    * finding (so no negative or zero counts, no inconsistent years, no mismatched edge ID); the
    * edges must match; and the merged edge is validated again. Every failure is a `Left`.
    */
  def mergePartial(
      x: CoauthorEdge,
      y: CoauthorEdge,
      maxRepresentatives: Int
  ): Either[ValidationFinding, CoauthorEdge] =
    def firstReject(e: CoauthorEdge, which: String): Option[ValidationFinding] =
      validate(e).find(_.rejects).map(f => f.copy(field = s"$which.${f.field}"))
    if maxRepresentatives < 1 then Left(Checks.invariant("maxRepresentatives", "must be >= 1"))
    else
      firstReject(x, "x").orElse(firstReject(y, "y")) match
        case Some(f) => Left(f)
        case None    =>
          if x.edgeId != y.edgeId || x.researcherA != y.researcherA ||
            x.researcherB != y.researcherB || x.window != y.window ||
            x.policyVersion != y.policyVersion
          then Left(Checks.invariant("edgeId", "partials of different edges cannot be merged"))
          else if x.provenance != y.provenance || x.supportRef != y.supportRef then
            Left(Checks.invariant("provenance", "partials must share provenance and supportRef"))
          else
            val sum =
              try Right(Math.addExact(x.jointPublicationCount, y.jointPublicationCount))
              catch
                case _: ArithmeticException =>
                  Left(Checks.invariant("jointPublicationCount", "Long overflow while merging"))
            sum.flatMap { total =>
              val merged = x.copy(
                jointPublicationCount = total,
                firstCollaborationYear =
                  math.min(x.firstCollaborationYear, y.firstCollaborationYear),
                lastCollaborationYear = math.max(x.lastCollaborationYear, y.lastCollaborationYear),
                representativeWorkIds =
                  (x.representativeWorkIds ++ y.representativeWorkIds).distinct
                    .sortBy(_.value)(using CodePointOrder.ordering)
                    .take(maxRepresentatives)
              )
              firstReject(merged, "merged").toLeft(merged)
            }
