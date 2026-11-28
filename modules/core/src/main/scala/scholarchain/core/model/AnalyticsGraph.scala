package scholarchain.core.model

import scala.collection.mutable

import scholarchain.core.enums.{CommunityAssignmentSource, CommunityStatus, ConvergenceStatus}
import scholarchain.core.enums.{GraphCompleteness, ParticipationStatus, ParticipationWeighting}
import scholarchain.core.enums.{PathStatisticsMethod, PathStatus}
import scholarchain.core.id.{CanonicalPair, CoauthorEdgeId, CodePointOrder, CommunityId}
import scholarchain.core.id.{ComponentId, Hashing, PathId, ResearcherId}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.{ColumnSchema, SchemaVersion}
import scholarchain.core.time.WindowKey
import scholarchain.core.validation.{ContractViolation, FindingCode, ValidationFinding}

private[model] object IterationChecks:
  def apply(
      iterations: Int,
      iterationCap: Int,
      converged: Boolean
  ): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if iterationCap < 1 then b += Checks.invariant("iterationCap", "must be >= 1")
    if iterations < 0 || iterations > iterationCap then
      b += Checks.invariant("iterations", "must be within 0..iterationCap")
    if !converged && iterations != iterationCap then
      b += Checks.invariant("iterations", "an unconverged run stops at the cap")
    b.result()

/** Connected-component membership of one researcher in one window. `componentId` names an exact
  * connected component only when `status == CONVERGED`; with UNCONVERGED it is an intermediate
  * min-label and must never be presented as a component (D7). Every researcher with P >= 1 in the
  * window has one row (isolated researchers are singleton components).
  */
final case class ComponentMembership(
    researcherId: ResearcherId,
    windowKey: WindowKey,
    componentId: ComponentId,
    status: ConvergenceStatus,
    graphCompleteness: GraphCompleteness,
    provenance: Provenance
)

object ComponentMembership:
  given rw: ScholarJson.ReadWriter[ComponentMembership] = ScholarJson.macroRW

  def validate(m: ComponentMembership): Vector[ValidationFinding] = Checks.provenance(m.provenance)

  given codec: RecordCodec[ComponentMembership] =
    RecordCodec(SchemaVersion.ComponentMembership, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[ComponentMembership](SchemaVersion.ComponentMembership)

/** Summary of one component label (min-label propagation with an iteration cap). `componentId =
  * ComponentId.of(windowKey, algorithmVersion, minimumMember)`. CONVERGED: an exact component of
  * the window's (possibly INCOMPLETE) graph, so `size - 1 <= edgeCount <= C(size, 2)`. UNCONVERGED:
  * `iterations == iterationCap`, labels are not components and the gate fails.
  */
final case class ComponentSummary(
    componentId: ComponentId,
    windowKey: WindowKey,
    minimumMember: ResearcherId,
    size: Long,
    edgeCount: Long,
    status: ConvergenceStatus,
    iterations: Int,
    iterationCap: Int,
    algorithmVersion: String,
    graphCompleteness: GraphCompleteness,
    provenance: Provenance
)

object ComponentSummary:
  given rw: ScholarJson.ReadWriter[ComponentSummary] = ScholarJson.macroRW

  def validate(s: ComponentSummary): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val label = Checks.label("algorithmVersion", s.algorithmVersion)
    b ++= label
    if label.isEmpty &&
      ComponentId.of(s.windowKey, s.algorithmVersion, s.minimumMember) != s.componentId
    then
      b += Checks.reject(FindingCode.MALFORMED_STABLE_ID, "componentId", "componentId != formula")
    b ++= AnalyticsChecks.positive("size", s.size)
    b ++= Checks.nonNegative("edgeCount", s.edgeCount)
    b ++= IterationChecks(s.iterations, s.iterationCap, s.status == ConvergenceStatus.CONVERGED)
    if s.status == ConvergenceStatus.CONVERGED && s.size >= 1 &&
      (s.edgeCount < s.size - 1 || BigInt(s.edgeCount) > BigInt(s.size) * (s.size - 1) / 2)
    then b += Checks.invariant("edgeCount", "a component of n nodes has n-1..C(n,2) edges")
    b ++= Checks.provenance(s.provenance)
    b.result()

  given codec: RecordCodec[ComponentSummary] =
    RecordCodec(SchemaVersion.ComponentSummary, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[ComponentSummary](SchemaVersion.ComponentSummary)

/** The community label-propagation algorithm (core SPEC-P6-LPA-V2). `version` is the label recorded
  * as `Community.algorithmVersion`, hashed into [[LabelPropagationParameters.digest]] and the
  * CommunityId, and written as the run-manifest value of `spark.community.algorithm` (V2 only).
  *
  *   - V1 `label-propagation-v1`: synchronous updates of every node ([[LabelPropagation.step]]);
  *     the default, encoded as an ABSENT algorithm (`LabelPropagationParameters.algorithm` is
  *     None).
  *   - V2 `label-propagation-v2`: ID-priority filtered synchronous rounds with the same-target
  *     exemption under the exact arithmetic contract ([[LabelPropagation.stepV2]]); selected only
  *     explicitly (algorithm Some(V2)).
  *
  * JSON wire value: the `version` label (not the case name).
  */
enum LabelPropagationAlgorithm(val version: String):
  case V1 extends LabelPropagationAlgorithm("label-propagation-v1")
  case V2 extends LabelPropagationAlgorithm("label-propagation-v2")

object LabelPropagationAlgorithm:
  /** The algorithm whose `version` label is exactly `s`, if any. */
  def fromVersion(s: String): Option[LabelPropagationAlgorithm] = values.find(_.version == s)

  given ScholarJson.ReadWriter[LabelPropagationAlgorithm] =
    ScholarJson.readwriter[String].bimap[LabelPropagationAlgorithm](_.version, fromWire)

  private def fromWire(s: String): LabelPropagationAlgorithm =
    val unknown = ValidationFinding.of(
      FindingCode.UNKNOWN_ENUM_VALUE,
      "LabelPropagationAlgorithm",
      s"unknown LabelPropagationAlgorithm value '$s'"
    )
    fromVersion(s).getOrElse(throw ContractViolation(unknown))

/** Parameters of community label propagation; `digest` enters the CommunityId. The tie rule
  * (smallest label in code-point order) is part of the algorithm version label
  * ([[LabelPropagationParameters.algorithmVersion]]).
  *
  * `cycleLookback = L` (1..iterationCap) is the number of retained assignments, INCLUDING the
  * current one. `L = 1` is valid but can never yield CYCLE_DETECTED (the only retained assignment
  * is the current one, which is the convergence test); a cycle of period p >= 2 is detected iff
  * `p <= L` (see [[LabelPropagation.decide]]).
  *
  * `algorithm` (SPEC-P6-LPA-V2): None means label-propagation-v1, the default; Some(V2) selects
  * label-propagation-v2. Some(V1) is rejected by [[LabelPropagationParameters.validate]], so v1 has
  * exactly one encoding (absent), one digest and one run-manifest form. With None the JSON is
  * byte-identical to the pre-v2 record (serializeDefaults is false, so the field is omitted).
  */
final case class LabelPropagationParameters(
    selfWeight: Double,
    iterationCap: Int,
    cycleLookback: Int,
    algorithm: Option[LabelPropagationAlgorithm] = None
):
  /** The effective algorithm: `algorithm`, or V1 when absent. */
  def effectiveAlgorithm: LabelPropagationAlgorithm =
    algorithm.getOrElse(LabelPropagationAlgorithm.V1)

  /** The effective version label (`label-propagation-v1` or `label-propagation-v2`). */
  def algorithmVersion: String = effectiveAlgorithm.version

  /** `sha256:<digest("label-propagation-parameters", algorithmVersion, selfWeight, iterationCap,
    * cycleLookback)>` with `selfWeight` rendered by `java.lang.Double.toString` and
    * `algorithmVersion` the EFFECTIVE version label. For v1 (algorithm None) the hashed fields and
    * bytes are exactly those of the pre-v2 digest; a v2 digest, and hence every v2 CommunityId,
    * differs from the v1 one for the same numeric parameters.
    */
  def digest: String =
    "sha256:" + Hashing.digest(
      "label-propagation-parameters",
      algorithmVersion,
      java.lang.Double.toString(selfWeight),
      iterationCap.toString,
      cycleLookback.toString
    )

object LabelPropagationParameters:
  given ScholarJson.ReadWriter[LabelPropagationParameters] = ScholarJson.macroRW

  def validate(p: LabelPropagationParameters, field: String): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if p.selfWeight.isNaN || p.selfWeight.isInfinite || p.selfWeight < 0 then
      b += Checks.invariant(s"$field.selfWeight", "must be finite and >= 0")
    if p.iterationCap < 1 then b += Checks.invariant(s"$field.iterationCap", "must be >= 1")
    if p.cycleLookback < 1 || p.cycleLookback > p.iterationCap then
      b += Checks.invariant(s"$field.cycleLookback", "must be within 1..iterationCap")
    if p.algorithm.contains(LabelPropagationAlgorithm.V1) then
      b += Checks.invariant(
        s"$field.algorithm",
        "label-propagation-v1 is encoded as an absent algorithm (None), never Some(V1)"
      )
    b.result()

/** Reference (oracle) definition of community label propagation, label-propagation-v1 (D7) and
  * label-propagation-v2 (last paragraph). Spark implements the same rules with DataFrames; this
  * pure version fixes the semantics for tests.
  *
  *   - Initial label of every node: its own ID.
  *   - Synchronous update: every node computes, from the PREVIOUS assignment, score(l) = sum of the
  *     weights of its incident edges whose other end has label l, plus `selfWeight` added to its
  *     own current label; it adopts the label of maximum score, ties to the code-point-smallest
  *     label.
  *   - After update i (1-based): if the new assignment equals the previous one, status CONVERGED
  *     with `iterations = i`; else if it equals one of the previous `cycleLookback` assignments
  *     (the retained history includes the current assignment, so effectively assignments i-2 ..
  *     i-cycleLookback), CYCLE_DETECTED; else if `i == iterationCap`, CAP_REACHED. The published
  *     labels are the last computed assignment. Assignments are compared exactly, node by node
  *     ([[decide]] on exact mismatch counts); no digest is used for any decision.
  *   - `cycleLookback = 1` can never yield CYCLE_DETECTED; a cycle of period p >= 2 is detected iff
  *     `p <= cycleLookback`, otherwise the window runs to CAP_REACHED.
  *
  * Acceptance (Phase 6 gate, human authorization HA2): only a CONVERGED window yields accepted
  * community results ([[isAcceptedResult]]). CONVERGED means a stable fixed point under this rule;
  * label propagation is a heuristic, so it is NOT proof of an optimal, exact or unique partition.
  * CYCLE_DETECTED and CAP_REACHED are nonconvergence: the producing stage emits one
  * `COMMUNITY_UNCONVERGED` integrity violation per such window with detail [[nonconvergenceDetail]]
  * and the gate fails. Its labels may be kept as diagnostics with their status, never as accepted
  * communities.
  *
  * label-propagation-v2 (core SPEC-P6-LPA-V2; selected by LabelPropagationParameters.algorithm
  * Some(V2)): every iteration is one round of [[stepV2]], ID-priority filtered synchronous rounds
  * with the same-target exemption under the exact arithmetic contract; [[decide]] is shared, with
  * rule 2' (a repeated assignment is an invariant failure, never CYCLE_DETECTED). For v2 rows
  * CONVERGED means a round in which no node wanted to move: a stable fixed point of
  * label-propagation-v2 and, in exact arithmetic, of the label-propagation-v1 update rule; not an
  * optimal or unique partition. A v2 window ends CONVERGED or CAP_REACHED only. A CONVERGED
  * assignment is a fixed point of the algorithm named by its rows' `algorithmVersion`. The v1 rule
  * above (Double scores) is unchanged by v2.
  */
object LabelPropagation:
  /** The label-propagation-v1 version label, kept as an alias of
    * `LabelPropagationAlgorithm.V1.version` (v1 is the default algorithm).
    */
  val AlgorithmVersion: String = LabelPropagationAlgorithm.V1.version

  /** Exact message of the label-propagation-v2 invariant failure of [[decide]] (rule 2'). */
  val V2CycleInvariantMessage: String = "label-propagation-v2 invariant violated: CYCLE_DETECTED"

  /** Whether labels with this status are accepted community results (CONVERGED only). */
  def isAcceptedResult(status: CommunityStatus): Boolean = status == CommunityStatus.CONVERGED

  /** The explicit nonconvergence reason of a window, None when CONVERGED. Exact text (at most 256
    * characters for any Int values): `<version> <STATUS> after <iterations> iterations
    * (iterationCap <cap>, cycleLookback <lookback>); labels are diagnostics, not accepted
    * communities`, where the version is the effective version label `p.algorithmVersion`:
    * label-propagation-v1 (text byte-identical to the pre-v2 detail) or label-propagation-v2.
    */
  def nonconvergenceDetail(
      status: CommunityStatus,
      iterations: Int,
      p: LabelPropagationParameters
  ): Option[String] =
    Option.when(!isAcceptedResult(status))(
      s"${p.algorithmVersion} $status after $iterations iterations " +
        s"(iterationCap ${p.iterationCap}, " +
        s"cycleLookback ${p.cycleLookback}); labels are diagnostics, not accepted communities"
    )

  final case class Result(labels: Map[String, String], status: CommunityStatus, iterations: Int)

  /** Digest of a full assignment: `digest("lpa-assignment", n1, l1, n2, l2, ...)` with nodes in
    * code-point order. Diagnostic only: it is NOT used for any convergence or cycle decision
    * ([[decide]] compares exactly).
    */
  def assignmentDigest(labels: Map[String, String]): String =
    val sorted = labels.toVector.sortBy(_._1)(using CodePointOrder.ordering)
    Hashing.digest("lpa-assignment", sorted.flatMap((n, l) => Vector(n, l))*)

  /** Outcome of [[decide]] after one update of one window. */
  enum Decision:
    case Continue
    case Stop(status: CommunityStatus)

  /** The exact convergence / cycle / cap decision after update `iteration` (1-based) of one window.
    *
    * `mismatches(k - 1)` is the exact number of nodes of the window (a fixed node set) whose label
    * after update `iteration` differs from their label after update `iteration - k` (update 0 = the
    * initial assignment), for k = 1..min(cycleLookback, iteration); the vector must have exactly
    * that length and no negative value (else Left). Precedence:
    *   1. mismatches(0) == 0: Stop(CONVERGED);
    *   2. some k in 2..size with mismatches(k - 1) == 0: Stop(CYCLE_DETECTED);
    *   3. iteration == iterationCap: Stop(CAP_REACHED);
    *   4. otherwise Continue.
    *
    * With `cycleLookback = 1` rule 2 has an empty range: CYCLE_DETECTED is impossible.
    *
    * Rule 2' (label-propagation-v2, effective algorithm V2): rule 2 is replaced by "some k in
    * 2..size with mismatches(k - 1) == 0: Left([[V2CycleInvariantMessage]])". A repeated v2
    * assignment contradicts the v2 potential argument (SPEC-P6-LPA-V2 P3), so it is an invariant
    * failure that fails the run, never a CYCLE_DETECTED status. The precedence of rule 1
    * (CONVERGED) and of rules 3-4 is unchanged; v1 decisions are unchanged.
    */
  def decide(
      iteration: Int,
      mismatches: Vector[Long],
      p: LabelPropagationParameters
  ): Either[String, Decision] =
    if LabelPropagationParameters.validate(p, "p").nonEmpty then Left("invalid parameters")
    else if iteration < 1 || iteration > p.iterationCap then
      Left(s"iteration $iteration is outside 1..${p.iterationCap}")
    else if mismatches.size != math.min(p.cycleLookback, iteration) then
      Left(
        s"expected ${math.min(p.cycleLookback, iteration)} mismatch counts, got ${mismatches.size}"
      )
    else if mismatches.exists(_ < 0) then Left("mismatch counts must be >= 0")
    else if mismatches(0) == 0 then Right(Decision.Stop(CommunityStatus.CONVERGED))
    else if mismatches.drop(1).contains(0L) then
      if p.effectiveAlgorithm == LabelPropagationAlgorithm.V2 then Left(V2CycleInvariantMessage)
      else Right(Decision.Stop(CommunityStatus.CYCLE_DETECTED))
    else if iteration == p.iterationCap then Right(Decision.Stop(CommunityStatus.CAP_REACHED))
    else Right(Decision.Continue)

  def step(
      labels: Map[String, String],
      adjacency: Map[String, Vector[(String, Double)]],
      selfWeight: Double
  ): Map[String, String] =
    labels.map { (v, own) =>
      val scores = mutable.Map[String, Double](own -> selfWeight)
      adjacency.getOrElse(v, Vector.empty).foreach { (u, w) =>
        val l = labels(u)
        scores(l) = scores.getOrElse(l, 0.0) + w
      }
      val best = scores.values.max
      v -> scores.collect { case (l, s) if s == best => l }.min(using CodePointOrder.ordering)
    }

  /** 2^53: every integer of magnitude below it is exactly representable as a Double. */
  private val TwoPow53: Long = 1L << 53

  /** One label-propagation-v2 round (SPEC-P6-LPA-V2): ID-priority filtered synchronous update with
    * the same-target exemption, under the exact arithmetic contract.
    *
    * For every node v with current label o (read from `labels`, the PREVIOUS assignment):
    *   - N(x) is the exact Long sum of the weights of v's edges to neighbours currently labelled x;
    *     the candidate labels are o and the labels currently held by v's neighbours;
    *   - B is the code-point-smallest label of maximal N among the labels held by v's neighbours
    *     other than o; if there is none, D(v) = o;
    *   - d = N(B) - N(o), a Long (N(o) = 0 when no neighbour holds o); D(v) = B if d.toDouble >
    *     selfWeight, the code-point-smaller of B and o if d.toDouble == selfWeight, else o (tie
    *     rule T1); no score N(o) + selfWeight is ever formed in floating point;
    *   - v WANTS to move iff D(v) != o.
    *
    * v moves iff it wants to and no neighbour u with u <cp v (code-point order) wants to move to a
    * DIFFERENT target (D(u) != D(v)); all movers take D(v) simultaneously. A node absent from
    * `adjacency` has no neighbours and keeps its label.
    *
    * Preconditions (`require`, IllegalArgumentException): selfWeight finite and >= 0; every
    * adjacency entry names a node of `labels` other than v, with a weight >= 1; every |d| < 2^53,
    * so that d.toDouble is exact (implied by a window weight total W < 2^53). A symmetric
    * `adjacency` without duplicate edges is the caller's contract ([[run]] checks it for V2).
    */
  def stepV2(
      labels: Map[String, String],
      adjacency: Map[String, Vector[(String, Long)]],
      selfWeight: Double
  ): Map[String, String] =
    require(!selfWeight.isNaN && !selfWeight.isInfinite && selfWeight >= 0, "bad selfWeight")
    val desired: Map[String, String] = labels.map { (v, own) =>
      val sums = mutable.Map[String, Long]()
      adjacency.getOrElse(v, Vector.empty).foreach { (u, w) =>
        require(u != v && labels.contains(u), s"bad neighbour $u of $v")
        require(w >= 1, s"bad weight $w")
        val l = labels(u)
        sums(l) = Math.addExact(sums.getOrElse(l, 0L), w)
      }
      val nOwn = sums.getOrElse(own, 0L)
      val others = sums.iterator.filter(_._1 != own).toVector
      val target =
        if others.isEmpty then own
        else
          val maxN = others.iterator.map(_._2).max
          val maximal = others.collect { case (l, n) if n == maxN => l }
          val b = maximal.min(using CodePointOrder.ordering)
          val d = maxN - nOwn
          require(d > -TwoPow53 && d < TwoPow53, s"|d| must be < 2^53, got $d")
          val dd = d.toDouble
          if dd > selfWeight then b
          else if dd == selfWeight then if CodePointOrder.compare(b, own) < 0 then b else own
          else own
      v -> target
    }
    labels.map { (v, own) =>
      val t = desired(v)
      val blocked = t == own || adjacency.getOrElse(v, Vector.empty).exists { (u, _) =>
        CodePointOrder.compare(u, v) < 0 && desired(u) != labels(u) && desired(u) != t
      }
      v -> (if blocked then own else t)
    }

  /** Runs the rule of `p.effectiveAlgorithm` on an undirected weighted graph; edges must join
    * distinct listed nodes and have positive finite weights.
    *
    * label-propagation-v1 (algorithm None): exactly the pre-v2 loop over [[step]]; no further
    * precondition.
    *
    * label-propagation-v2 (algorithm Some(V2)): additionally requires (IllegalArgumentException
    * otherwise) every weight an integer >= 1, no self-loop, no duplicate edge in either orientation
    * (a-b twice, or a-b and b-a) and a total edge weight W < 2^53; then iterates [[stepV2]] with
    * the shared [[decide]]. A rule-2' invariant failure throws IllegalStateException.
    */
  def run(
      nodes: Iterable[String],
      edges: Iterable[(String, String, Double)],
      p: LabelPropagationParameters
  ): Result =
    require(LabelPropagationParameters.validate(p, "p").isEmpty, "invalid parameters")
    p.effectiveAlgorithm match
      case LabelPropagationAlgorithm.V1 => runV1(nodes, edges, p)
      case LabelPropagationAlgorithm.V2 => runV2(nodes, edges, p)

  private def runV2(
      nodes: Iterable[String],
      edges: Iterable[(String, String, Double)],
      p: LabelPropagationParameters
  ): Result =
    val nodeSet = nodes.toSet
    val adjacency = mutable.Map[String, Vector[(String, Long)]]()
    val seen = mutable.Set[(String, String)]()
    var total = 0L
    edges.foreach { (a, b, w) =>
      require(a != b && nodeSet(a) && nodeSet(b), s"bad edge $a-$b")
      require(
        !w.isNaN && !w.isInfinite && w >= 1 && w < TwoPow53.toDouble && w == math.rint(w),
        s"label-propagation-v2 needs integer weights >= 1, got $w"
      )
      val key = if CodePointOrder.compare(a, b) < 0 then (a, b) else (b, a)
      require(seen.add(key), s"label-propagation-v2: duplicate edge $a-$b")
      val lw = w.toLong
      total += lw
      require(total < TwoPow53, "label-propagation-v2 needs a total edge weight W < 2^53")
      adjacency(a) = adjacency.getOrElse(a, Vector.empty) :+ (b -> lw)
      adjacency(b) = adjacency.getOrElse(b, Vector.empty) :+ (a -> lw)
    }
    val adj = adjacency.toMap
    var history = Vector(nodeSet.iterator.map(n => n -> n).toMap)
    var i = 0
    var result: Option[Result] = None
    while result.isEmpty do
      i += 1
      val next = stepV2(history.head, adj, p.selfWeight)
      val mismatches =
        history.map(old => nodeSet.iterator.count(n => next(n) != old(n)).toLong)
      decide(i, mismatches, p) match
        case Left(err)                    => throw IllegalStateException(err)
        case Right(Decision.Stop(status)) => result = Some(Result(next, status, i))
        case Right(Decision.Continue)     => history = (next +: history).take(p.cycleLookback)
    result.get

  private def runV1(
      nodes: Iterable[String],
      edges: Iterable[(String, String, Double)],
      p: LabelPropagationParameters
  ): Result =
    val nodeSet = nodes.toSet
    val adjacency = mutable.Map[String, Vector[(String, Double)]]()
    edges.foreach { (a, b, w) =>
      require(a != b && nodeSet(a) && nodeSet(b), s"bad edge $a-$b")
      require(w > 0 && !w.isInfinite, s"bad weight $w")
      adjacency(a) = adjacency.getOrElse(a, Vector.empty) :+ (b -> w)
      adjacency(b) = adjacency.getOrElse(b, Vector.empty) :+ (a -> w)
    }
    val adj = adjacency.toMap
    // history(0) = the current assignment A_{i-1}, history(k-1) = A_{i-k}; at most cycleLookback
    var history = Vector(nodeSet.iterator.map(n => n -> n).toMap)
    var i = 0
    var result: Option[Result] = None
    while result.isEmpty do
      i += 1
      val next = step(history.head, adj, p.selfWeight)
      val mismatches =
        history.map(old => nodeSet.iterator.count(n => next(n) != old(n)).toLong)
      decide(i, mismatches, p) match
        case Left(err)                    => throw IllegalStateException(err)
        case Right(Decision.Stop(status)) => result = Some(Result(next, status, i))
        case Right(Decision.Continue)     => history = (next +: history).take(p.cycleLookback)
    result.get

/** Community membership of one researcher in one window. No claim that communities equal components
  * or cliques. Only rows with `status == CONVERGED` are accepted community results; other rows are
  * diagnostics of an unconverged run (see [[LabelPropagation]]).
  */
final case class CommunityMembership(
    researcherId: ResearcherId,
    windowKey: WindowKey,
    communityId: CommunityId,
    status: CommunityStatus,
    assignmentSource: CommunityAssignmentSource,
    graphCompleteness: GraphCompleteness,
    provenance: Provenance
)

object CommunityMembership:
  given rw: ScholarJson.ReadWriter[CommunityMembership] = ScholarJson.macroRW

  def validate(m: CommunityMembership): Vector[ValidationFinding] = Checks.provenance(m.provenance)

  given codec: RecordCodec[CommunityMembership] =
    RecordCodec(SchemaVersion.CommunityMembership, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[CommunityMembership](SchemaVersion.CommunityMembership)

/** One community of one window: `communityId = CommunityId.of(windowKey, algorithmVersion,
  * parametersDigest, minimumMember)`; `internalEdgeCount` / `internalWeight` count edges (and their
  * jointPublicationCount) with both ends inside. `iterations` counts synchronous updates (for
  * label-propagation-v2, rounds of `LabelPropagation.stepV2`). With `status` CYCLE_DETECTED or
  * CAP_REACHED the row is a diagnostic of an unconverged run, never an accepted community, and the
  * run's gate has failed (`COMMUNITY_UNCONVERGED`); CONVERGED is a stable fixed point of the row's
  * `algorithmVersion`, not an optimal or exact partition (for label-propagation-v2 also a fixed
  * point of the label-propagation-v1 update rule in exact arithmetic; SPEC-P6-LPA-V2).
  *
  * `validate` rejects a label-propagation-v2 row with status CYCLE_DETECTED (v2 has no such
  * outcome). Unknown `algorithmVersion` labels are NOT rejected: the label is bound into the
  * CommunityId formula, and rejecting unknown labels would be forward-incompatible.
  */
final case class Community(
    communityId: CommunityId,
    windowKey: WindowKey,
    algorithmVersion: String,
    parametersDigest: String,
    minimumMember: ResearcherId,
    size: Long,
    internalEdgeCount: Long,
    internalWeight: Long,
    status: CommunityStatus,
    iterations: Int,
    iterationCap: Int,
    cycleLookback: Int,
    assignmentSource: CommunityAssignmentSource,
    graphCompleteness: GraphCompleteness,
    provenance: Provenance
)

object Community:
  given rw: ScholarJson.ReadWriter[Community] = ScholarJson.macroRW

  def validate(c: Community): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val label = Checks.label("algorithmVersion", c.algorithmVersion)
    b ++= label
    val digestOk =
      c.parametersDigest.startsWith("sha256:") && Hashing.isHex64(c.parametersDigest.drop(7))
    if !digestOk then b += Checks.invariant("parametersDigest", "not sha256:<64 hex>")
    if label.isEmpty && digestOk && CommunityId.of(
        c.windowKey,
        c.algorithmVersion,
        c.parametersDigest,
        c.minimumMember
      ) != c.communityId
    then
      b += Checks.reject(FindingCode.MALFORMED_STABLE_ID, "communityId", "communityId != formula")
    b ++= AnalyticsChecks.positive("size", c.size)
    b ++= Checks.nonNegative("internalEdgeCount", c.internalEdgeCount)
    if c.internalWeight < c.internalEdgeCount then
      b += Checks.invariant("internalWeight", "every edge weighs at least 1")
    if c.internalEdgeCount == 0 && c.internalWeight != 0 then
      b += Checks.invariant("internalWeight", "no edge, no weight")
    if BigInt(c.internalEdgeCount) > BigInt(c.size) * (c.size - 1) / 2 then
      b += Checks.invariant("internalEdgeCount", "more edges than node pairs")
    if c.cycleLookback < 1 || c.cycleLookback > c.iterationCap then
      b += Checks.invariant("cycleLookback", "must be within 1..iterationCap")
    if c.iterationCap < 1 then b += Checks.invariant("iterationCap", "must be >= 1")
    if c.iterations < 1 || c.iterations > c.iterationCap then
      b += Checks.invariant("iterations", "must be within 1..iterationCap")
    if c.status == CommunityStatus.CAP_REACHED && c.iterations != c.iterationCap then
      b += Checks.invariant("iterations", "CAP_REACHED stops at the cap")
    if c.algorithmVersion == LabelPropagationAlgorithm.V2.version &&
      c.status == CommunityStatus.CYCLE_DETECTED
    then b += Checks.invariant("status", "label-propagation-v2 has no CYCLE_DETECTED outcome")
    b ++= Checks.provenance(c.provenance)
    b.result()

  given codec: RecordCodec[Community] = RecordCodec(SchemaVersion.Community, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[Community](SchemaVersion.Community)

/** A windowed coauthor edge whose endpoints are in different communities (A < B as stored;
  * `communityA` is A's community). Direction has no meaning.
  */
final case class CrossCommunityEdge(
    edgeId: CoauthorEdgeId,
    researcherA: ResearcherId,
    researcherB: ResearcherId,
    windowKey: WindowKey,
    communityA: CommunityId,
    communityB: CommunityId,
    jointPublicationCount: Long,
    communityStatus: CommunityStatus,
    graphCompleteness: GraphCompleteness,
    policyVersion: String,
    provenance: Provenance
)

object CrossCommunityEdge:
  given rw: ScholarJson.ReadWriter[CrossCommunityEdge] = ScholarJson.macroRW

  def validate(e: CrossCommunityEdge): Vector[ValidationFinding] =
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
    if e.communityA == e.communityB then
      b += Checks.invariant("communityB", "a cross-community edge joins two communities")
    b ++= AnalyticsChecks.positive("jointPublicationCount", e.jointPublicationCount)
    b ++= Checks.provenance(e.provenance)
    b.result()

  given codec: RecordCodec[CrossCommunityEdge] =
    RecordCodec(SchemaVersion.CrossCommunityEdge, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[CrossCommunityEdge](SchemaVersion.CrossCommunityEdge)

/** Bridge measures of one researcher given a community assignment (D7; only these three, no
  * betweenness):
  *
  *   - `degree`: distinct neighbours (C over the window's edges);
  *   - `crossCommunityDegree`: neighbours in a different community;
  *   - `distinctNeighbouringCommunities`: distinct communities among neighbours, own excluded;
  *   - `participationCoefficient` P_i = 1 - sum_s (k_is / k_i)^2 over all communities s (own
  *     included), k by `weighting`; undefined (None, UNDEFINED_ZERO_DEGREE) when degree is 0. With
  *     m the number of communities among the neighbours (own included iff some neighbour shares
  *     it): P = 0 iff m = 1 (also when every neighbour is in ONE foreign community, for example a
  *     degree-1 node in a singleton community), P > 0 iff m >= 2, and P <= 1 - 1/m.
  */
final case class BridgeMeasure(
    researcherId: ResearcherId,
    windowKey: WindowKey,
    communityId: CommunityId,
    communityStatus: CommunityStatus,
    assignmentSource: CommunityAssignmentSource,
    weighting: ParticipationWeighting,
    degree: Long,
    crossCommunityDegree: Long,
    distinctNeighbouringCommunities: Long,
    participationCoefficient: Option[Double] = None,
    participationStatus: ParticipationStatus,
    graphCompleteness: GraphCompleteness,
    provenance: Provenance
)

object BridgeMeasure:
  given rw: ScholarJson.ReadWriter[BridgeMeasure] = ScholarJson.macroRW
  private val Tolerance = 1e-9

  /** Pure reference computation from the node's own community and one (community, weight) entry per
    * distinct neighbour: (degree, crossCommunityDegree, distinctNeighbouringCommunities,
    * participation coefficient).
    */
  def compute(
      ownCommunity: String,
      neighbours: Seq[(String, Long)],
      weighting: ParticipationWeighting
  ): (Long, Long, Long, Option[Double]) =
    val degree = neighbours.size.toLong
    val cross = neighbours.count(_._1 != ownCommunity).toLong
    val distinct = neighbours.map(_._1).filter(_ != ownCommunity).distinct.size.toLong
    def k(w: Long): Double = weighting match
      case ParticipationWeighting.UNWEIGHTED_EDGE_COUNT       => 1.0
      case ParticipationWeighting.WEIGHTED_JOINT_PUBLICATIONS => w.toDouble
    val total = neighbours.map((_, w) => k(w)).sum
    val pc = Option.when(degree > 0 && total > 0) {
      val shares = neighbours.groupMapReduce(_._1)((_, w) => k(w))(_ + _).values
      1.0 - shares.map(s => (s / total) * (s / total)).sum
    }
    (degree, cross, distinct, pc)

  def validate(m: BridgeMeasure): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= AnalyticsChecks.nonNegative(
      "degree" -> m.degree,
      "crossCommunityDegree" -> m.crossCommunityDegree,
      "distinctNeighbouringCommunities" -> m.distinctNeighbouringCommunities
    )
    if m.crossCommunityDegree > m.degree then
      b += Checks.invariant("crossCommunityDegree", "cannot exceed degree")
    if m.distinctNeighbouringCommunities > m.crossCommunityDegree then
      b += Checks.invariant("distinctNeighbouringCommunities", "cannot exceed crossCommunityDegree")
    if (m.distinctNeighbouringCommunities == 0) != (m.crossCommunityDegree == 0) then
      b += Checks.invariant("distinctNeighbouringCommunities", "0 iff crossCommunityDegree is 0")
    (m.degree == 0, m.participationStatus, m.participationCoefficient) match
      case (true, ParticipationStatus.UNDEFINED_ZERO_DEGREE, None) => ()
      case (false, ParticipationStatus.DEFINED, Some(pc))          =>
        b ++= Checks.finite("participationCoefficient", pc)
        val communities = m.distinctNeighbouringCommunities +
          (if m.crossCommunityDegree < m.degree then 1 else 0)
        val upper = 1.0 - 1.0 / math.max(1L, communities).toDouble
        if pc < -Tolerance || pc > upper + Tolerance then
          b += Checks.invariant("participationCoefficient", s"must be within [0, $upper]")
        // m = `communities` (own counted iff some neighbour shares it). The shares k_s / k_i are
        // positive and sum to 1, so sum_s (k_s / k_i)^2 = 1 iff m == 1: P = 0 iff every neighbour
        // lies in ONE community (own or foreign), P > 0 iff m >= 2, P <= 1 - 1/m (equal shares).
        // Holds for both weightings since every neighbour weight is positive.
        if communities == 1 && math.abs(pc) > Tolerance then
          b += Checks.invariant(
            "participationCoefficient",
            "0 when all neighbours share one community"
          )
        if communities >= 2 && pc <= Tolerance then
          b += Checks.invariant("participationCoefficient", "> 0 with neighbours in 2+ communities")
      case _ =>
        b += Checks.invariant(
          "participationStatus",
          "UNDEFINED_ZERO_DEGREE with no value iff degree is 0; DEFINED with a value otherwise"
        )
    b ++= Checks.provenance(m.provenance)
    b.result()

  given codec: RecordCodec[BridgeMeasure] = RecordCodec(SchemaVersion.BridgeMeasure, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[BridgeMeasure](SchemaVersion.BridgeMeasure)

/** k-core of one researcher in one window. `coreness` (exact) is present iff `status == CONVERGED`;
  * an UNCONVERGED run (iterations == cap) may publish only `corenessUpperBound` (valid for
  * degree-initialized iterative algorithms, whose values only decrease). coreness <= degree.
  */
final case class KCore(
    researcherId: ResearcherId,
    windowKey: WindowKey,
    coreness: Option[Int] = None,
    corenessUpperBound: Option[Int] = None,
    degree: Long,
    status: ConvergenceStatus,
    iterations: Int,
    iterationCap: Int,
    algorithmVersion: String,
    graphCompleteness: GraphCompleteness,
    provenance: Provenance
)

object KCore:
  given rw: ScholarJson.ReadWriter[KCore] = ScholarJson.macroRW

  def validate(k: KCore): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= Checks.label("algorithmVersion", k.algorithmVersion)
    b ++= Checks.nonNegative("degree", k.degree)
    val converged = k.status == ConvergenceStatus.CONVERGED
    b ++= IterationChecks(k.iterations, k.iterationCap, converged)
    if converged != k.coreness.nonEmpty then
      b += Checks.invariant("coreness", "an exact coreness exists iff CONVERGED")
    if converged && k.corenessUpperBound.nonEmpty then
      b += Checks.invariant("corenessUpperBound", "only for UNCONVERGED")
    (k.coreness ++ k.corenessUpperBound).foreach { c =>
      if c < 0 || c.toLong > k.degree then
        b += Checks.invariant("coreness", "must be within 0..degree")
    }
    b ++= Checks.provenance(k.provenance)
    b.result()

  given codec: RecordCodec[KCore] = RecordCodec(SchemaVersion.KCore, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[KCore](SchemaVersion.KCore)

/** Bounded shortest-path evidence between two researchers of one window.
  *
  *   - FOUND: `distance` in 1..maxDepth (exact pair distance in the window's graph);
  *     `researcherPath` has distance+1 distinct researchers from source to target and `edgePath`
  *     the distance windowed coauthor edge IDs between consecutive researchers.
  *   - NOT_WITHIN_BOUND: no path of length <= maxDepth (a longer one may exist).
  *   - DIFFERENT_COMPONENT: no path at all; allowed only when `componentStatus == CONVERGED`.
  *
  * Every status describes THIS window's published graph. When `graphCompleteness` is
  * INCOMPLETE_EXPANSION_CAP, capped works contributed no edges, so DIFFERENT_COMPONENT and
  * NOT_WITHIN_BOUND mean "no (short enough) path in the published, incomplete graph", not "no
  * collaboration path exists", and a FOUND distance is an upper bound on the distance in the full
  * coauthorship. Consumers must carry `graphCompleteness` into any claim.
  */
final case class PathEvidence(
    pathId: PathId,
    windowKey: WindowKey,
    sourceResearcherId: ResearcherId,
    targetResearcherId: ResearcherId,
    maxDepth: Int,
    status: PathStatus,
    distance: Option[Int] = None,
    researcherPath: Vector[ResearcherId],
    edgePath: Vector[CoauthorEdgeId],
    componentStatus: ConvergenceStatus,
    algorithmVersion: String,
    graphCompleteness: GraphCompleteness,
    policyVersion: String,
    provenance: Provenance
)

object PathEvidence:
  given rw: ScholarJson.ReadWriter[PathEvidence] = ScholarJson.macroRW

  def validate(p: PathEvidence): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val labels = Checks.label("algorithmVersion", p.algorithmVersion) ++
      Checks.label("policyVersion", p.policyVersion)
    b ++= labels
    if labels.isEmpty && PathId.of(
        p.windowKey,
        p.sourceResearcherId,
        p.targetResearcherId,
        p.maxDepth,
        p.algorithmVersion
      ) != p.pathId
    then b += Checks.reject(FindingCode.MALFORMED_STABLE_ID, "pathId", "pathId != formula")
    if p.sourceResearcherId == p.targetResearcherId then
      b += Checks.invariant("targetResearcherId", "source and target must differ")
    if p.maxDepth < 1 then b += Checks.invariant("maxDepth", "must be >= 1")
    p.status match
      case PathStatus.FOUND =>
        p.distance match
          case None    => b += Checks.invariant("distance", "FOUND needs a distance")
          case Some(d) =>
            if d < 1 || d > p.maxDepth then
              b += Checks.invariant("distance", "must be within 1..maxDepth")
            val path = p.researcherPath
            if path.size != d + 1 || path.headOption != Some(p.sourceResearcherId) ||
              path.lastOption != Some(p.targetResearcherId) || path.distinct.size != path.size
            then
              b += Checks.invariant("researcherPath", "distance+1 distinct nodes, source to target")
            else if p.edgePath.size != d then
              b += Checks.invariant("edgePath", "must hold distance edges")
            else if labels.isEmpty then
              path.zip(path.drop(1)).zip(p.edgePath).zipWithIndex.foreach { case (((x, y), e), i) =>
                val expected = CanonicalPair
                  .of(x, y)
                  .map(CoauthorEdgeId.of(_, p.windowKey.window, p.policyVersion))
                if !expected.contains(e) then
                  b += Checks.invariant(s"edgePath[$i]", "not the edge between consecutive nodes")
              }
      case other =>
        if p.distance.nonEmpty || p.researcherPath.nonEmpty || p.edgePath.nonEmpty then
          b += Checks.invariant("distance", s"$other carries no path")
        if other == PathStatus.DIFFERENT_COMPONENT &&
          p.componentStatus != ConvergenceStatus.CONVERGED
        then
          b += Checks.invariant("componentStatus", "DIFFERENT_COMPONENT needs CONVERGED components")
    b ++= Checks.provenance(p.provenance)
    b.result()

  given codec: RecordCodec[PathEvidence] = RecordCodec(SchemaVersion.PathEvidence, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[PathEvidence](SchemaVersion.PathEvidence)

/** Path-length statistics of one scope: a single component (`componentId` present) or the whole
  * window graph (`componentId = None`), keeping the kinds apart (D7).
  *
  * Pair population: ordered pairs (source, target), source != target, source in the scope (all of
  * it for EXACT_ALL_SOURCES, `sampleSize` sources chosen with `sampleSeed` for SAMPLED_SOURCES),
  * target reachable from source at FINITE distance. Unreachable pairs (other components) are
  * excluded, never counted as infinite. `reachablePairs` is their number; with 0, no distance
  * statistic is present.
  *
  *   - `averageDistance`: mean distance over that pair population; `effectiveDiameter`: its
  *     `effectiveDiameterPercentile` quantile. Both are sample estimates with SAMPLED_SOURCES and
  *     exact over the population with EXACT_ALL_SOURCES.
  *   - `maxObservedDistance`: the largest distance in that population, a LOWER BOUND on the
  *     diameter of the component(s) it was observed in.
  *   - `scopeComponentCount`: number of connected components in the scope; present iff
  *     `componentStatus == CONVERGED` (unconverged labels cannot be counted as components); 1
  *     whenever `componentId` is present.
  *   - `exactDiameter`: present IFF the scope is exactly one converged connected component
  *     (`componentId` present and `scopeComponentCount == 1`), the method is EXACT_ALL_SOURCES
  *     (`sampleSize == scopeSize`) and `reachablePairs > 0`; then it equals `maxObservedDistance`.
  *     A disconnected scope has no finite diameter, so it never carries one, even when every source
  *     was used (its exact average and max over reachable pairs remain valid).
  */
final case class PathStatistics(
    windowKey: WindowKey,
    componentId: Option[ComponentId] = None,
    scopeSize: Long,
    scopeComponentCount: Option[Long] = None,
    componentStatus: ConvergenceStatus,
    method: PathStatisticsMethod,
    sampleSize: Long,
    sampleSeed: Option[Long] = None,
    effectiveDiameterPercentile: Double,
    reachablePairs: Long,
    averageDistance: Option[Double] = None,
    effectiveDiameter: Option[Double] = None,
    maxObservedDistance: Option[Int] = None,
    exactDiameter: Option[Int] = None,
    algorithmVersion: String,
    graphCompleteness: GraphCompleteness,
    provenance: Provenance
)

object PathStatistics:
  given rw: ScholarJson.ReadWriter[PathStatistics] = ScholarJson.macroRW

  def validate(s: PathStatistics): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= Checks.label("algorithmVersion", s.algorithmVersion)
    b ++= AnalyticsChecks.positive("scopeSize", s.scopeSize)
    b ++= AnalyticsChecks.positive("sampleSize", s.sampleSize)
    b ++= Checks.nonNegative("reachablePairs", s.reachablePairs)
    if s.sampleSize > s.scopeSize then b += Checks.invariant("sampleSize", "exceeds scopeSize")
    val q = s.effectiveDiameterPercentile
    if q.isNaN || q <= 0.0 || q > 1.0 then
      b += Checks.invariant("effectiveDiameterPercentile", "must be within (0, 1]")
    s.averageDistance.foreach(d => b ++= Checks.finite("averageDistance", d))
    s.effectiveDiameter.foreach(d => b ++= Checks.finite("effectiveDiameter", d))
    val present = Vector(s.averageDistance, s.effectiveDiameter, s.maxObservedDistance)
    if s.reachablePairs == 0 && present.exists(_.nonEmpty) then
      b += Checks.invariant("reachablePairs", "no reachable pair, no distance statistics")
    if s.reachablePairs > 0 && present.exists(_.isEmpty) then
      b += Checks.invariant("reachablePairs", "reachable pairs need all three statistics")
    (s.averageDistance, s.effectiveDiameter, s.maxObservedDistance) match
      case (Some(avg), Some(eff), Some(max)) =>
        if avg < 1.0 || avg > max then
          b += Checks.invariant("averageDistance", "must be within [1, maxObservedDistance]")
        if eff < 1.0 || eff > max then
          b += Checks.invariant("effectiveDiameter", "must be within [1, maxObservedDistance]")
      case _ => ()
    val converged = s.componentStatus == ConvergenceStatus.CONVERGED
    if converged != s.scopeComponentCount.nonEmpty then
      b += Checks.invariant("scopeComponentCount", "present iff components are CONVERGED")
    s.scopeComponentCount.foreach { n =>
      if n < 1 || n > s.scopeSize then
        b += Checks.invariant("scopeComponentCount", "must be within 1..scopeSize")
      if s.componentId.nonEmpty && n != 1 then
        b += Checks.invariant("scopeComponentCount", "a component scope is one component")
    }
    s.method match
      case PathStatisticsMethod.SAMPLED_SOURCES =>
        if s.sampleSeed.isEmpty then b += Checks.invariant("sampleSeed", "sampling needs a seed")
      case PathStatisticsMethod.EXACT_ALL_SOURCES =>
        if s.sampleSize != s.scopeSize then
          b += Checks.invariant("sampleSize", "EXACT_ALL_SOURCES uses every source")
        if !converged then
          b += Checks.invariant("componentStatus", "exact statistics need CONVERGED components")
        if s.sampleSeed.nonEmpty then b += Checks.invariant("sampleSeed", "no seed when exact")
    val singleComponent = converged && s.componentId.nonEmpty && s.scopeComponentCount.contains(1L)
    val diameterDefined = s.method == PathStatisticsMethod.EXACT_ALL_SOURCES &&
      s.sampleSize == s.scopeSize && singleComponent && s.reachablePairs > 0
    if diameterDefined then
      if s.exactDiameter.isEmpty || s.exactDiameter != s.maxObservedDistance then
        b += Checks.invariant("exactDiameter", "an exact single-component scope has its diameter")
    else if s.exactDiameter.nonEmpty then
      b += Checks.invariant(
        "exactDiameter",
        "only for EXACT_ALL_SOURCES over exactly one converged connected component"
      )
    b ++= Checks.provenance(s.provenance)
    b.result()

  given codec: RecordCodec[PathStatistics] =
    RecordCodec(SchemaVersion.PathStatistics, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[PathStatistics](SchemaVersion.PathStatistics)
