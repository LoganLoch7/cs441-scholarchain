package scholarchain.core.model

import scholarchain.core.enums.{CollaborationMetric, QueryOperation, VerificationStatus}
import scholarchain.core.id.{EvidenceId, RunId, StableRef}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.time.TimeWindow
import scholarchain.core.validation.ValidationFinding

/** A typed query plan (README:1502-1505): only allowlisted operations, extracted names, an optional
  * time window and filters, an optional ranking metric and a result limit. The limit's upper bound
  * is configuration (README:1078), so only `limit >= 1` is checked here.
  */
final case class QueryPlan(
    queryId: StableRef,
    operations: Vector[QueryOperation],
    researcherNames: Vector[String],
    window: Option[TimeWindow] = None,
    topic: Option[String] = None,
    venue: Option[String] = None,
    institution: Option[String] = None,
    rankingMetric: Option[CollaborationMetric] = None,
    limit: Int,
    planVersion: String,
    provenance: Provenance
)

object QueryPlan:
  given rw: ScholarJson.ReadWriter[QueryPlan] = ScholarJson.macroRW

  def validate(p: QueryPlan): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if p.operations.isEmpty then b += Checks.invariant("operations", "a plan needs an operation")
    if p.limit < 1 then b += Checks.invariant("limit", "must be >= 1")
    p.window.foreach(w => b ++= TimeWindow.validate(w, "window"))
    if p.operations.contains(QueryOperation.RESEARCHER_RANKING) && p.rankingMetric.isEmpty then
      b += Checks.invariant("rankingMetric", "a ranking needs a metric")
    b ++= Checks.label("planVersion", p.planVersion)
    b ++= Checks.provenance(p.provenance)
    b.result()

  given codec: RecordCodec[QueryPlan] = RecordCodec(SchemaVersion.QueryPlan, rw, validate)

/** One typed answer claim (README:629-635, README:1538-1541). A claim cites at least one evidence
  * ID unless it is labelled UNSUPPORTED; a claim that is not VERIFIED states its uncertainty.
  */
final case class AnswerClaim(
    claimId: StableRef,
    text: String,
    evidenceIds: Vector[EvidenceId],
    verificationStatus: VerificationStatus,
    uncertainty: Option[String] = None,
    provenance: Provenance
)

object AnswerClaim:
  given rw: ScholarJson.ReadWriter[AnswerClaim] = ScholarJson.macroRW

  def validate(c: AnswerClaim): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if c.text.isBlank then b += Checks.invariant("text", "blank")
    if c.evidenceIds.isEmpty && c.verificationStatus != VerificationStatus.UNSUPPORTED then
      b += Checks.invariant("evidenceIds", "a claim must cite evidence unless UNSUPPORTED")
    if c.verificationStatus != VerificationStatus.VERIFIED && c.uncertainty.forall(_.isBlank) then
      b += Checks.invariant(
        "uncertainty",
        "a claim that is not VERIFIED must state its uncertainty"
      )
    b ++= Checks.provenance(c.provenance)
    b.result()

  given codec: RecordCodec[AnswerClaim] = RecordCodec(SchemaVersion.AnswerClaim, rw, validate)

/** A complete answer (README:2426-2464, README:1549): summary, claims, the cited evidence IDs,
  * prompt and model versions, and the graph run it was computed from.
  */
final case class AnswerResponse(
    queryId: StableRef,
    summary: String,
    claims: Vector[AnswerClaim],
    evidenceIds: Vector[EvidenceId],
    promptVersions: Map[String, String],
    modelVersions: Map[String, String],
    graphRunId: RunId,
    provenance: Provenance
)

object AnswerResponse:
  /** Maps are written in code-point key order (canonical bytes). */
  given ScholarJson.ReadWriter[Map[String, String]] = ScholarJson.sortedMapReadWriter[String]
  given rw: ScholarJson.ReadWriter[AnswerResponse] = ScholarJson.macroRW

  def validate(r: AnswerResponse): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val known = r.evidenceIds.toSet
    r.claims.zipWithIndex.foreach { (c, i) =>
      AnswerClaim.validate(c).foreach(f => b += f.copy(field = s"claims[$i].${f.field}"))
      c.evidenceIds
        .filterNot(known)
        .foreach(id =>
          b += Checks.invariant(s"claims[$i].evidenceIds", s"'${id.value}' is not in the answer")
        )
    }
    if r.claims.map(_.claimId).distinct.size != r.claims.size then
      b += Checks.invariant("claims", "duplicate claim IDs")
    b ++= Checks.provenance(r.provenance)
    b.result()

  given codec: RecordCodec[AnswerResponse] =
    RecordCodec(SchemaVersion.AnswerResponse, rw, validate)
