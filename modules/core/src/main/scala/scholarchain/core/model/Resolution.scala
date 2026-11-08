package scholarchain.core.model

import java.time.Instant

import scala.util.Try

import scholarchain.core.enums.MatchOutcome
import scholarchain.core.id.{MatchDecisionId, RunId, StableRef}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{FindingCode, ValidationFinding}

/** One entity-match decision (README:572-581; preserved fields README:537-550). Core defines the
  * wire contract only. Entity resolution owns the matching policy; `features`, `rulesFired` and
  * `reasonCodes` are opaque, policy-specific strings to core.
  */
final case class MatchDecision(
    decisionId: MatchDecisionId,
    sourceId: StableRef,
    targetId: StableRef,
    features: Map[String, Double],
    rulesFired: Vector[String],
    decision: MatchOutcome,
    confidence: Double,
    reasonCodes: Vector[String],
    policyVersion: String,
    modelOrPromptVersion: Option[String] = None,
    decidedAt: String,
    runId: RunId,
    provenance: Provenance
)

object MatchDecision:
  /** Feature maps are written in code-point key order (canonical bytes). */
  given ScholarJson.ReadWriter[Map[String, Double]] = ScholarJson.sortedMapReadWriter[Double]
  given rw: ScholarJson.ReadWriter[MatchDecision] = ScholarJson.macroRW

  def validate(d: MatchDecision): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= Checks.confidence("confidence", d.confidence)
    val label = Checks.label("policyVersion", d.policyVersion)
    b ++= label
    d.modelOrPromptVersion.foreach(v => b ++= Checks.label("modelOrPromptVersion", v))
    d.features.toVector.sortBy(_._1).foreach((k, v) => b ++= Checks.finite(s"features.$k", v))
    // formula inputs are validated first (label; stable refs and run ID by their readers)
    if label.isEmpty &&
      MatchDecisionId.of(d.sourceId, d.targetId, d.policyVersion, d.runId) != d.decisionId
    then
      b += Checks.reject(
        FindingCode.MALFORMED_STABLE_ID,
        "decisionId",
        "decisionId != formula"
      )
    if Try(Instant.parse(d.decidedAt)).isFailure then
      b += Checks.invariant("decidedAt", "not an ISO-8601 instant")
    if d.provenance.runId != d.runId then
      b += Checks.invariant("runId", "runId must equal provenance.runId")
    b ++= Checks.provenance(d.provenance)
    b.result()

  given codec: RecordCodec[MatchDecision] = RecordCodec(SchemaVersion.MatchDecision, rw, validate)
