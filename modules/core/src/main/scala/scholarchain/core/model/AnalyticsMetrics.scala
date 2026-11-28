package scholarchain.core.model

import scholarchain.core.enums.{GraphCompleteness, MatchOutcome}
import scholarchain.core.id.{CanonicalPair, CoauthorEdgeId, ResearcherId, WorkId}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.{ColumnSchema, SchemaVersion}
import scholarchain.core.time.WindowKey
import scholarchain.core.validation.{FindingCode, ValidationFinding}

/** Collaboration metrics of one researcher in one window (D1), replacing researcher-metrics-v1 for
  * Phase 6 output (that record is unchanged and frozen; see the module notes).
  *
  * Population: works w in the window (`windowKey`, valid year inside it) with r in R(w). Per work,
  * mentions are deduplicated first: R(w) distinct resolved researchers, U(w) distinct unresolved
  * mentions.
  *
  *   - P `publicationCount` = |{w : r in R(w)}| (>= 1; researchers with no work are not emitted);
  *   - T `coauthorOccurrencesObserved` = sum (|R(w)| + |U(w)| - 1), observed authorship-based;
  *   - T_res `coauthorOccurrencesResolved` = sum (|R(w)| - 1);
  *   - T_unres `unresolvedMentionContribution` = sum |U(w)|; T = T_res + T_unres;
  *   - A `averageCoauthorsObserved` = T / P; A_res `averageCoauthorsResolved` = T_res / P;
  *   - M `maximumCoauthorsObserved` = max (|R(w)| + |U(w)| - 1); M_res `maximumCoauthorsResolved` =
  *     max (|R(w)| - 1);
  *   - `maximumTeamWorkCount`: works attaining M; `maximumTeamRepresentativeWorkIds`: the
  *     code-point-smallest min(limit, count) of them; full list in [[MaximumTeamWork]];
  *   - `cappedWorkCount`: r's works excluded from edges by the expansion cap;
  *     `cappedResolvedCoauthorOccurrences`: their contribution to T_res;
  *   - C `distinctResolvedCoauthors`: distinct neighbours over the window's edges (resolved only);
  *   - W `weightedDegree`: sum of jointPublicationCount of r's edges.
  *
  * Invariants (all checked): T = T_res + T_unres; A = T/P and A_res = T_res/P (relative tolerance
  * 1e-9); M_res <= M <= T; M_res <= T_res; T <= M*P; T_res <= M_res*P; 1 <= maximumTeamWorkCount <=
  * P; W = T_res - cappedResolvedCoauthorOccurrences (so W <= T_res, and W = T_res when nothing of r
  * is capped); C <= W; C = 0 iff W = 0; C >= M_res when nothing of r is capped; COMPLETE implies
  * cappedWorkCount = 0. T = W is never required (different populations).
  */
final case class CollaborationMetrics(
    researcherId: ResearcherId,
    windowKey: WindowKey,
    identityStatus: MatchOutcome,
    identityConfidence: Double,
    publicationCount: Long,
    coauthorOccurrencesObserved: Long,
    coauthorOccurrencesResolved: Long,
    unresolvedMentionContribution: Long,
    averageCoauthorsObserved: Double,
    averageCoauthorsResolved: Double,
    maximumCoauthorsObserved: Long,
    maximumCoauthorsResolved: Long,
    maximumTeamWorkCount: Long,
    maximumTeamRepresentativeWorkIds: Vector[WorkId],
    maximumTeamRepresentativeLimit: Int,
    cappedWorkCount: Long,
    cappedResolvedCoauthorOccurrences: Long,
    distinctResolvedCoauthors: Long,
    weightedDegree: Long,
    graphCompleteness: GraphCompleteness,
    metricVersion: String,
    policyVersion: String,
    provenance: Provenance
)

object CollaborationMetrics:
  given rw: ScholarJson.ReadWriter[CollaborationMetrics] = ScholarJson.macroRW

  val MaximumTeamSupportRefPrefix = "maximum-team-work:"

  /** Run-independent pointer to a researcher's rows of the [[MaximumTeamWork]] table in one window:
    * `maximum-team-work:<researcherId>|<windowKey>` (the rows with that researcherId and
    * windowKey). The metrics record carries no pointer field in v1; consumers that need one (for
    * example a support-set reference in provenance or evidence) must use exactly this formula.
    */
  def maximumTeamSupportRef(researcherId: ResearcherId, windowKey: WindowKey): String =
    s"$MaximumTeamSupportRefPrefix${researcherId.value}|${windowKey.value}"

  def validate(m: CollaborationMetrics): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val p = m.publicationCount
    val t = m.coauthorOccurrencesObserved
    val tRes = m.coauthorOccurrencesResolved
    val tUnres = m.unresolvedMentionContribution
    val mObs = m.maximumCoauthorsObserved
    val mRes = m.maximumCoauthorsResolved
    val c = m.distinctResolvedCoauthors
    val w = m.weightedDegree
    val capped = m.cappedResolvedCoauthorOccurrences
    b ++= Checks.confidence("identityConfidence", m.identityConfidence)
    if m.identityStatus == MatchOutcome.REJECTED then
      b += Checks.invariant("identityStatus", "a rejected identity has no metrics")
    b ++= AnalyticsChecks.positive("publicationCount", p)
    b ++= AnalyticsChecks.nonNegative(
      "coauthorOccurrencesObserved" -> t,
      "coauthorOccurrencesResolved" -> tRes,
      "unresolvedMentionContribution" -> tUnres,
      "maximumCoauthorsObserved" -> mObs,
      "maximumCoauthorsResolved" -> mRes,
      "cappedWorkCount" -> m.cappedWorkCount,
      "cappedResolvedCoauthorOccurrences" -> capped,
      "distinctResolvedCoauthors" -> c,
      "weightedDegree" -> w
    )
    b ++= Checks.finite("averageCoauthorsObserved", m.averageCoauthorsObserved)
    b ++= Checks.finite("averageCoauthorsResolved", m.averageCoauthorsResolved)
    b ++= Checks.label("metricVersion", m.metricVersion)
    b ++= Checks.label("policyVersion", m.policyVersion)
    if BigInt(tRes) + tUnres != BigInt(t) then
      b += Checks.invariant("coauthorOccurrencesObserved", "T must equal T_res + T_unres")
    if !AnalyticsChecks.ratioMatches(m.averageCoauthorsObserved, t, p) then
      b += Checks.invariant("averageCoauthorsObserved", "A must equal T / P")
    if !AnalyticsChecks.ratioMatches(m.averageCoauthorsResolved, tRes, p) then
      b += Checks.invariant("averageCoauthorsResolved", "A_res must equal T_res / P")
    if mObs > t then b += Checks.invariant("maximumCoauthorsObserved", "M cannot exceed T")
    if mRes > mObs then b += Checks.invariant("maximumCoauthorsResolved", "M_res cannot exceed M")
    if mRes > tRes then
      b += Checks.invariant("maximumCoauthorsResolved", "M_res cannot exceed T_res")
    if p >= 1 && BigInt(t) > BigInt(mObs) * p then
      b += Checks.invariant("maximumCoauthorsObserved", "T cannot exceed M * P")
    if p >= 1 && BigInt(tRes) > BigInt(mRes) * p then
      b += Checks.invariant("maximumCoauthorsResolved", "T_res cannot exceed M_res * P")
    if m.maximumTeamWorkCount < 1 || m.maximumTeamWorkCount > p then
      b += Checks.invariant("maximumTeamWorkCount", "must be within 1..P")
    b ++= AnalyticsChecks.positive(
      "maximumTeamRepresentativeLimit",
      m.maximumTeamRepresentativeLimit.toLong
    )
    val reps = m.maximumTeamRepresentativeWorkIds.map(_.value)
    b ++= AnalyticsChecks.sortedDistinct("maximumTeamRepresentativeWorkIds", reps)
    if reps.size.toLong != math.min(m.maximumTeamRepresentativeLimit.toLong, m.maximumTeamWorkCount)
    then
      b += Checks.invariant(
        "maximumTeamRepresentativeWorkIds",
        "must hold min(limit, maximumTeamWorkCount) work IDs"
      )
    if m.cappedWorkCount > p then b += Checks.invariant("cappedWorkCount", "cannot exceed P")
    if m.cappedWorkCount == 0 && capped != 0 then
      b += Checks.invariant("cappedResolvedCoauthorOccurrences", "no capped work, no capped pairs")
    if m.cappedWorkCount > 0 && capped == 0 then
      b += Checks.invariant("cappedResolvedCoauthorOccurrences", "a capped work excludes pairs")
    if capped > tRes then
      b += Checks.invariant("cappedResolvedCoauthorOccurrences", "cannot exceed T_res")
    if BigInt(w) != BigInt(tRes) - capped then
      b += Checks.invariant("weightedDegree", "W must equal T_res - capped resolved occurrences")
    if c > w then b += Checks.invariant("distinctResolvedCoauthors", "C cannot exceed W")
    if (c == 0) != (w == 0) then
      b += Checks.invariant("distinctResolvedCoauthors", "C = 0 iff W = 0")
    if m.cappedWorkCount == 0 && c < mRes then
      b += Checks.invariant("distinctResolvedCoauthors", "C >= M_res when nothing is capped")
    if m.graphCompleteness == GraphCompleteness.COMPLETE && m.cappedWorkCount != 0 then
      b += Checks.invariant("graphCompleteness", "a COMPLETE window has no capped work")
    b ++= Checks.provenance(m.provenance)
    b.result()

  given codec: RecordCodec[CollaborationMetrics] =
    RecordCodec(SchemaVersion.CollaborationMetrics, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[CollaborationMetrics](SchemaVersion.CollaborationMetrics)

/** One work attaining a researcher's M in a window (distributed table; the full list behind
  * `maximumTeamWorkCount`). `coauthorsObserved` equals the researcher's M.
  */
final case class MaximumTeamWork(
    researcherId: ResearcherId,
    windowKey: WindowKey,
    workId: WorkId,
    year: Int,
    coauthorsObserved: Long,
    coauthorsResolved: Long,
    provenance: Provenance
)

object MaximumTeamWork:
  given rw: ScholarJson.ReadWriter[MaximumTeamWork] = ScholarJson.macroRW

  def validate(w: MaximumTeamWork): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= AnalyticsChecks.yearInWindow("year", w.windowKey, w.year)
    b ++= AnalyticsChecks.nonNegative("coauthorsResolved" -> w.coauthorsResolved)
    if w.coauthorsResolved > w.coauthorsObserved then
      b += Checks.invariant("coauthorsResolved", "cannot exceed coauthorsObserved")
    b ++= Checks.provenance(w.provenance)
    b.result()

  given codec: RecordCodec[MaximumTeamWork] =
    RecordCodec(SchemaVersion.MaximumTeamWork, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[MaximumTeamWork](SchemaVersion.MaximumTeamWork)

/** Windowed COAUTHORED_WITH edge between two RESOLVED researchers (D1, D7).
  *
  * Undirected: stored with `researcherA < researcherB` in code-point order; the A -> B direction
  * has no meaning. One edge per (canonical pair, window); `edgeId = CoauthorEdgeId.of(pair,
  * windowKey.window, policyVersion)`, the coauthor-edge-v1 formula (the inclusion rule is not an
  * input: valid-year-inclusive-v1 is the only rule; a second rule needs a new edge-ID version).
  *
  *   - `jointPublicationCount`: distinct uncapped works of the window with both in R(w);
  *   - first/last collaboration years: min/max of those works' years (inside the window);
  *   - `representativeWorkIds`: the code-point-smallest min(K, count) of those works, K =
  *     `representativeWorkLimit` (bounded; Phase 7 conversion decides whether a service keeps it);
  *   - `supportRef`: run-independent pointer to the full list in the [[CoauthorEdgeSupport]] table,
  *     exactly `coauthor-edge-support:<edgeId>` ([[CoauthoredWithEdge.supportRefFor]]); the support
  *     rows are the rows of that table with this `edgeId`. Run IDs never enter it, so identical
  *     reruns produce identical rows (D7 logical-content determinism).
  */
final case class CoauthoredWithEdge(
    edgeId: CoauthorEdgeId,
    researcherA: ResearcherId,
    researcherB: ResearcherId,
    windowKey: WindowKey,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    representativeWorkIds: Vector[WorkId],
    representativeWorkLimit: Int,
    supportRef: String,
    graphCompleteness: GraphCompleteness,
    policyVersion: String,
    provenance: Provenance
)

object CoauthoredWithEdge:
  given rw: ScholarJson.ReadWriter[CoauthoredWithEdge] = ScholarJson.macroRW

  val SupportRefPrefix = "coauthor-edge-support:"

  /** The only valid `supportRef` of an edge: `coauthor-edge-support:<edgeId>`. */
  def supportRefFor(edgeId: CoauthorEdgeId): String = SupportRefPrefix + edgeId.value

  def validate(e: CoauthoredWithEdge): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val order = PairRules.checkWireOrder(e.researcherA.value, e.researcherB.value, "researcherA")
    b ++= order
    val label = Checks.label("policyVersion", e.policyVersion)
    b ++= label
    if order.isEmpty && label.isEmpty then
      CanonicalPair.of(e.researcherA, e.researcherB).foreach { pair =>
        if CoauthorEdgeId.of(pair, e.windowKey.window, e.policyVersion) != e.edgeId then
          b += Checks.reject(FindingCode.MALFORMED_STABLE_ID, "edgeId", "edgeId != formula")
      }
    b ++= AnalyticsChecks.positive("jointPublicationCount", e.jointPublicationCount)
    if e.firstCollaborationYear > e.lastCollaborationYear then
      b += Checks.invariant("firstCollaborationYear", "first year exceeds last year")
    b ++= AnalyticsChecks.yearInWindow(
      "firstCollaborationYear",
      e.windowKey,
      e.firstCollaborationYear
    )
    b ++= AnalyticsChecks.yearInWindow(
      "lastCollaborationYear",
      e.windowKey,
      e.lastCollaborationYear
    )
    b ++= AnalyticsChecks.positive("representativeWorkLimit", e.representativeWorkLimit.toLong)
    val reps = e.representativeWorkIds.map(_.value)
    b ++= AnalyticsChecks.sortedDistinct("representativeWorkIds", reps)
    if reps.size.toLong != math.min(e.representativeWorkLimit.toLong, e.jointPublicationCount) then
      b += Checks.invariant("representativeWorkIds", "must hold min(K, jointPublicationCount) IDs")
    if e.supportRef != supportRefFor(e.edgeId) then
      b += Checks.invariant("supportRef", "must be coauthor-edge-support:<edgeId>")
    b ++= Checks.provenance(e.provenance)
    b.result()

  given codec: RecordCodec[CoauthoredWithEdge] =
    RecordCodec(SchemaVersion.CoauthoredWithEdge, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[CoauthoredWithEdge](SchemaVersion.CoauthoredWithEdge)

/** One supporting work of a windowed coauthor edge (distributed table referenced by `supportRef`).
  */
final case class CoauthorEdgeSupport(
    edgeId: CoauthorEdgeId,
    windowKey: WindowKey,
    workId: WorkId,
    year: Int,
    provenance: Provenance
)

object CoauthorEdgeSupport:
  given rw: ScholarJson.ReadWriter[CoauthorEdgeSupport] = ScholarJson.macroRW

  def validate(s: CoauthorEdgeSupport): Vector[ValidationFinding] =
    AnalyticsChecks.yearInWindow("year", s.windowKey, s.year) ++ Checks.provenance(s.provenance)

  given codec: RecordCodec[CoauthorEdgeSupport] =
    RecordCodec(SchemaVersion.CoauthorEdgeSupport, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[CoauthorEdgeSupport](SchemaVersion.CoauthorEdgeSupport)
