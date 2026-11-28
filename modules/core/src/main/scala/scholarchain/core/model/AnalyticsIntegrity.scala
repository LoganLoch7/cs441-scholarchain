package scholarchain.core.model

import scholarchain.core.enums.{IntegrityCause, IntegrityViolationCode, PairCandidateClass}
import scholarchain.core.enums.ReconciliationStatus
import scholarchain.core.id.CodePointOrder
import scholarchain.core.id.{ResearcherId, StableRef}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.{ColumnSchema, SchemaVersion}
import scholarchain.core.time.WindowKey
import scholarchain.core.validation.ValidationFinding

/** Reconciliation of Hadoop coauthor-pair candidates (mention level) with canonical-authorship
  * pairs (D7), one row per scope (`windowKey = None`: all works, including unknown-year works).
  *
  * Each candidate is classified by [[PairReconciliation.classify]] as exactly one class. The
  * ELIGIBLE candidates, mapped to (workId, a, b) with a < b and deduplicated
  * (`eligibleDistinctTriples`), are compared with the canonical triples of the same eligible
  * population (`canonicalTriples`): works that Hadoop expanded (mention team size <=
  * `hadoopMaxPairExpansionTeamSize`) and Spark did not cap (|R(w)| <=
  * `sparkMaxPairExpansionTeamSize`), canonical lines only. `worksNotExpandedByHadoop` records the
  * works outside the comparable population because of the Hadoop cap.
  *
  * matchedTriples + onlyInCandidates = eligibleDistinctTriples; matchedTriples + onlyInCanonical =
  * canonicalTriples.
  *
  * Duplicates and repeats (candidates are grouped by (workId, mentionA, mentionB)):
  *   - `duplicateWorkLine` counts the EXPLAINED duplicates: a further identical occurrence of a
  *     group, at most as many per group as the work has removed duplicate work lines. Explained
  *     duplicates alone never fail and never change the status.
  *   - `unexplainedRepeatedCandidates` counts the further identical occurrences BEYOND that
  *     evidence (identical pair candidates repeated more often than the work has removed duplicate
  *     lines). They are classified by their endpoints like a first occurrence (so the five classes
  *     still sum to `candidatesTotal`) and are therefore contained in the four non-duplicate
  *     classes; a repeat needs a first occurrence of its group, so when it is positive it is below
  *     `candidatesTotal - duplicateWorkLine`.
  *   - `danglingCandidates` counts the candidates (every occurrence, explained duplicates included)
  *     naming at least one mention absent from the canonical works. Such a candidate has no
  *     ResearcherId for that endpoint, so it is UNRESOLVED_ENDPOINT or DUPLICATE_WORK_LINE:
  *     `danglingCandidates <= unresolvedEndpoint + duplicateWorkLine`.
  *
  * Status ([[PairReconciliation.statusFor]]): RECONCILED iff `onlyInCandidates == 0 &&
  * onlyInCanonical == 0 && unexplainedRepeatedCandidates == 0 && danglingCandidates == 0`;
  * otherwise UNEXPLAINED_DIFFERENCE. There is no "reconciled with violations" state. Each failing
  * condition is ALSO reported by the producing stage as integrity violations (which fail the gate):
  *   - an onlyIn* triple: `UNEXPLAINED_PAIR_DIFFERENCE` (per work, count = triples);
  *   - an unexplained repeat: `UNEXPLAINED_PAIR_DIFFERENCE` (per work, count = repeats);
  *   - a dangling candidate: `DANGLING_ENDPOINT` (per work, count = candidates).
  *
  * So this stage emits `UNEXPLAINED_PAIR_DIFFERENCE` rows iff an onlyIn* count or
  * `unexplainedRepeatedCandidates` is positive, and `DANGLING_ENDPOINT` rows iff
  * `danglingCandidates > 0`; either implies UNEXPLAINED_DIFFERENCE, and UNEXPLAINED_DIFFERENCE
  * implies at least one of them.
  *
  * `distinctPairSetsEqual` is the separate fact "the distinct ELIGIBLE triples equal the canonical
  * triples" (true iff both onlyIn* counts are 0). It NEVER overrides the status: with unexplained
  * repeats or dangling candidates the sets may be equal while the status is UNEXPLAINED_DIFFERENCE.
  *
  * Every count is non-negative; the validator rejects a status, a `distinctPairSetsEqual` or a
  * count that is inconsistent with the rules above.
  */
final case class PairReconciliation(
    windowKey: Option[WindowKey] = None,
    candidatesTotal: Long,
    duplicateWorkLine: Long,
    unresolvedEndpoint: Long,
    sameResearcher: Long,
    cappedWork: Long,
    eligible: Long,
    eligibleDistinctTriples: Long,
    canonicalTriples: Long,
    matchedTriples: Long,
    onlyInCandidates: Long,
    onlyInCanonical: Long,
    distinctPairSetsEqual: Boolean,
    unexplainedRepeatedCandidates: Long,
    danglingCandidates: Long,
    worksNotExpandedByHadoop: Long,
    hadoopMaxPairExpansionTeamSize: Int,
    sparkMaxPairExpansionTeamSize: Int,
    status: ReconciliationStatus,
    provenance: Provenance
)

object PairReconciliation:
  given rw: ScholarJson.ReadWriter[PairReconciliation] = ScholarJson.macroRW

  /** Classification precedence: a candidate from a duplicate work line (not the canonical line of
    * its work) is DUPLICATE_WORK_LINE; else an endpoint without a ResearcherId is
    * UNRESOLVED_ENDPOINT; else equal endpoints are SAME_RESEARCHER; else a work Spark capped is
    * CAPPED_WORK (should not occur; counted); else ELIGIBLE.
    */
  def classify(
      fromDuplicateLine: Boolean,
      a: Option[ResearcherId],
      b: Option[ResearcherId],
      workCappedBySpark: Boolean
  ): PairCandidateClass =
    if fromDuplicateLine then PairCandidateClass.DUPLICATE_WORK_LINE
    else
      (a, b) match
        case (Some(x), Some(y)) =>
          if x == y then PairCandidateClass.SAME_RESEARCHER
          else if workCappedBySpark then PairCandidateClass.CAPPED_WORK
          else PairCandidateClass.ELIGIBLE
        case _ => PairCandidateClass.UNRESOLVED_ENDPOINT

  /** The separate pair-set fact: the distinct ELIGIBLE triples equal the canonical triples. Never
    * decides the status on its own.
    */
  def distinctPairSetsEqual(onlyInCandidates: Long, onlyInCanonical: Long): Boolean =
    onlyInCandidates == 0 && onlyInCanonical == 0

  /** RECONCILED iff no onlyIn* triple, no unexplained repeat and no dangling candidate; otherwise
    * UNEXPLAINED_DIFFERENCE. Explained duplicates (`duplicateWorkLine`) are not an input: they
    * never fail.
    */
  def statusFor(
      onlyInCandidates: Long,
      onlyInCanonical: Long,
      unexplainedRepeatedCandidates: Long,
      danglingCandidates: Long
  ): ReconciliationStatus =
    if distinctPairSetsEqual(onlyInCandidates, onlyInCanonical) &&
      unexplainedRepeatedCandidates == 0 && danglingCandidates == 0
    then ReconciliationStatus.RECONCILED
    else ReconciliationStatus.UNEXPLAINED_DIFFERENCE

  def validate(r: PairReconciliation): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= AnalyticsChecks.nonNegative(
      "candidatesTotal" -> r.candidatesTotal,
      "duplicateWorkLine" -> r.duplicateWorkLine,
      "unresolvedEndpoint" -> r.unresolvedEndpoint,
      "sameResearcher" -> r.sameResearcher,
      "cappedWork" -> r.cappedWork,
      "eligible" -> r.eligible,
      "eligibleDistinctTriples" -> r.eligibleDistinctTriples,
      "canonicalTriples" -> r.canonicalTriples,
      "matchedTriples" -> r.matchedTriples,
      "onlyInCandidates" -> r.onlyInCandidates,
      "onlyInCanonical" -> r.onlyInCanonical,
      "unexplainedRepeatedCandidates" -> r.unexplainedRepeatedCandidates,
      "danglingCandidates" -> r.danglingCandidates,
      "worksNotExpandedByHadoop" -> r.worksNotExpandedByHadoop
    )
    b ++= AnalyticsChecks.positive(
      "hadoopMaxPairExpansionTeamSize",
      r.hadoopMaxPairExpansionTeamSize.toLong
    )
    b ++= AnalyticsChecks.positive(
      "sparkMaxPairExpansionTeamSize",
      r.sparkMaxPairExpansionTeamSize.toLong
    )
    val classes = BigInt(r.duplicateWorkLine) + r.unresolvedEndpoint + r.sameResearcher +
      r.cappedWork + r.eligible
    if classes != BigInt(r.candidatesTotal) then
      b += Checks.invariant("candidatesTotal", "must equal the sum of the five classes")
    if r.eligibleDistinctTriples > r.eligible then
      b += Checks.invariant("eligibleDistinctTriples", "cannot exceed eligible candidates")
    if BigInt(r.matchedTriples) + r.onlyInCandidates != BigInt(r.eligibleDistinctTriples) then
      b += Checks.invariant("onlyInCandidates", "matched + onlyInCandidates != eligible triples")
    if BigInt(r.matchedTriples) + r.onlyInCanonical != BigInt(r.canonicalTriples) then
      b += Checks.invariant("onlyInCanonical", "matched + onlyInCanonical != canonical triples")
    val nonDuplicate = BigInt(r.candidatesTotal) - r.duplicateWorkLine
    if r.unexplainedRepeatedCandidates > 0 &&
      BigInt(r.unexplainedRepeatedCandidates) >= nonDuplicate
    then
      b += Checks.invariant(
        "unexplainedRepeatedCandidates",
        "repeats are non-duplicate candidates and need a first occurrence"
      )
    if BigInt(r.danglingCandidates) > BigInt(r.unresolvedEndpoint) + r.duplicateWorkLine then
      b += Checks.invariant(
        "danglingCandidates",
        "cannot exceed unresolvedEndpoint + duplicateWorkLine"
      )
    if r.distinctPairSetsEqual != distinctPairSetsEqual(r.onlyInCandidates, r.onlyInCanonical)
    then b += Checks.invariant("distinctPairSetsEqual", "true iff both onlyIn* counts are 0")
    val expected = statusFor(
      r.onlyInCandidates,
      r.onlyInCanonical,
      r.unexplainedRepeatedCandidates,
      r.danglingCandidates
    )
    if r.status != expected then
      b += Checks.invariant(
        "status",
        "RECONCILED iff no onlyIn* triple, unexplained repeat or dangling candidate"
      )
    b ++= Checks.provenance(r.provenance)
    b.result()

  given codec: RecordCodec[PairReconciliation] =
    RecordCodec(SchemaVersion.PairReconciliation, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[PairReconciliation](SchemaVersion.PairReconciliation)

/** One integrity violation found by a Phase 6 stage. Every violation fails the run's gate. One
  * subject per row (scalar); `count` aggregates identical (code, window, subject) occurrences.
  */
final case class IntegrityViolation(
    code: IntegrityViolationCode,
    windowKey: Option[WindowKey] = None,
    subjectId: Option[StableRef] = None,
    count: Long,
    detail: String,
    provenance: Provenance
)

object IntegrityViolation:
  given rw: ScholarJson.ReadWriter[IntegrityViolation] = ScholarJson.macroRW
  val MaxDetailLength = 256

  def validate(v: IntegrityViolation): Vector[ValidationFinding] =
    AnalyticsChecks.positive("count", v.count) ++
      AnalyticsChecks.bounded("detail", v.detail, MaxDetailLength) ++
      Checks.provenance(v.provenance)

  given codec: RecordCodec[IntegrityViolation] =
    RecordCodec(SchemaVersion.IntegrityViolation, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[IntegrityViolation](SchemaVersion.IntegrityViolation)

/** One integrity violation, version `graph-integrity-violation-v2` (SPEC-P6-SCALE-V2 section 3).
  * Every violation fails the run's gate. v1 ([[IntegrityViolation]]) is kept unchanged to decode
  * i01-i08.
  *
  *   - `cause`: a registered [[IntegrityCause]] whose code equals `code`; the cause fixes whether
  *     `windowKey`, `scope` and `subjectId` are present.
  *   - `scope`: the table (`<table>`) or column (`<table>.<column>`) the cause applies to.
  *   - Uniqueness key ([[IntegrityViolationV2.key]]): (code, cause, windowKey, scope, subjectId),
  *     unique per run after aggregation. `detail` is not part of the key.
  *   - Rows with an identical complete key are aggregated with [[IntegrityViolationV2.merge]]:
  *     counts summed exactly, the code-point-smallest detail kept, provenance must be equal. Rows
  *     that differ in any key component are never merged (distinct causes stay distinguishable).
  */
final case class IntegrityViolationV2(
    code: IntegrityViolationCode,
    cause: IntegrityCause,
    windowKey: Option[WindowKey] = None,
    scope: Option[String] = None,
    subjectId: Option[StableRef] = None,
    count: Long,
    detail: String,
    provenance: Provenance
)

object IntegrityViolationV2:
  given rw: ScholarJson.ReadWriter[IntegrityViolationV2] = ScholarJson.macroRW
  val MaxDetailLength = 256
  val ScopePattern: scala.util.matching.Regex =
    """[a-z][a-z0-9_]{0,63}(\.[a-z][A-Za-z0-9]{0,63})?""".r

  /** The uniqueness key of a row. */
  final case class Key(
      code: IntegrityViolationCode,
      cause: IntegrityCause,
      windowKey: Option[String],
      scope: Option[String],
      subjectId: Option[String]
  )

  def key(v: IntegrityViolationV2): Key =
    Key(v.code, v.cause, v.windowKey.map(_.value), v.scope, v.subjectId.map(_.value))

  def validate(v: IntegrityViolationV2): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if v.cause.code != v.code then
      b += Checks.invariant("cause", s"cause ${v.cause.token} belongs to ${v.cause.code}")
    if !IntegrityCause.TokenPattern.matches(v.cause.token) ||
      v.cause.token.length > IntegrityCause.MaxTokenLength
    then b += Checks.invariant("cause", "malformed cause token")
    if !v.cause.window.accepts(v.windowKey.nonEmpty) then
      b += Checks.invariant("windowKey", s"${v.cause.window} for ${v.cause.token}")
    if !v.cause.scope.accepts(v.scope.nonEmpty) then
      b += Checks.invariant("scope", s"${v.cause.scope} for ${v.cause.token}")
    if !v.cause.subject.accepts(v.subjectId.nonEmpty) then
      b += Checks.invariant("subjectId", s"${v.cause.subject} for ${v.cause.token}")
    v.scope
      .filterNot(ScopePattern.matches)
      .foreach(_ => b += Checks.invariant("scope", "not <table> or <table>.<column>"))
    b ++= AnalyticsChecks.positive("count", v.count)
    b ++= AnalyticsChecks.bounded("detail", v.detail, MaxDetailLength)
    b ++= Checks.provenance(v.provenance)
    b.result()

  /** Merges two rows with an identical complete key: exact count sum, smallest detail. */
  def merge(
      a: IntegrityViolationV2,
      b: IntegrityViolationV2
  ): Either[String, IntegrityViolationV2] =
    if key(a) != key(b) then Left("rows with different keys are never merged")
    else if a.provenance != b.provenance then Left("rows with one key must share provenance")
    else if a.count > Long.MaxValue - b.count then Left("count overflows a Long")
    else
      val detail = if CodePointOrder.compare(a.detail, b.detail) <= 0 then a.detail else b.detail
      Right(a.copy(count = a.count + b.count, detail = detail))

  /** Reference aggregation: one row per key (merged), ordered by key rendering. */
  def aggregate(
      rows: Iterable[IntegrityViolationV2]
  ): Either[String, Vector[IntegrityViolationV2]] =
    val grouped = rows.toVector.groupBy(key)
    val merged = grouped.values.toVector.map(vs =>
      vs.tail.foldLeft[Either[String, IntegrityViolationV2]](Right(vs.head))((acc, v) =>
        acc.flatMap(merge(_, v))
      )
    )
    merged.collectFirst { case Left(e) => e } match
      case Some(e) => Left(e)
      case None    =>
        Right(merged.collect { case Right(v) => v }.sortBy(v => key(v).toString))

  /** Totals of the reconciliation causes must equal the pair-reconciliation-v1 counts (a missing
    * cause counts as 0).
    */
  def reconciliationConsistency(
      r: PairReconciliation,
      causeTotals: Map[IntegrityCause, Long]
  ): Vector[ValidationFinding] =
    def total(c: IntegrityCause) = causeTotals.getOrElse(c, 0L)
    Vector(
      (IntegrityCause.RECONCILIATION_ONLY_IN_CANDIDATES, r.onlyInCandidates, "onlyInCandidates"),
      (IntegrityCause.RECONCILIATION_ONLY_IN_CANONICAL, r.onlyInCanonical, "onlyInCanonical"),
      (
        IntegrityCause.RECONCILIATION_UNEXPLAINED_REPEAT,
        r.unexplainedRepeatedCandidates,
        "unexplainedRepeatedCandidates"
      ),
      (IntegrityCause.RECONCILIATION_DANGLING_CANDIDATE, r.danglingCandidates, "danglingCandidates")
    ).collect {
      case (c, expected, field) if total(c) != expected =>
        Checks.invariant(field, s"${c.token} total ${total(c)} != $field $expected")
    }

  given codec: RecordCodec[IntegrityViolationV2] =
    RecordCodec(SchemaVersion.IntegrityViolationV2, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[IntegrityViolationV2](SchemaVersion.IntegrityViolationV2)

/** One named counter of a stage (for example `worksExcludedUnknownYear`), optionally per window.
  * `stage` is a dotted step name; `counter` is camelCase.
  */
final case class StageCount(
    stage: String,
    counter: String,
    windowKey: Option[WindowKey] = None,
    value: Long,
    provenance: Provenance
)

object StageCount:
  given rw: ScholarJson.ReadWriter[StageCount] = ScholarJson.macroRW
  private val Counter = "[a-z][A-Za-z0-9]{0,63}".r

  def validate(c: StageCount): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if !Provenance.isStep(c.stage) then b += Checks.invariant("stage", "not a dotted step name")
    if !Counter.matches(c.counter) then b += Checks.invariant("counter", "not a camelCase name")
    b ++= Checks.nonNegative("value", c.value)
    b ++= Checks.provenance(c.provenance)
    b.result()

  given codec: RecordCodec[StageCount] = RecordCodec(SchemaVersion.StageCount, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[StageCount](SchemaVersion.StageCount)
