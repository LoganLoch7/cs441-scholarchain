package scholarchain.core.provenance

import scholarchain.core.enums.SourceType
import scholarchain.core.id.{RunId, SourceRecordId}
import scholarchain.core.json.ScholarJson
import scholarchain.core.validation.{FindingCode, ValidationFinding}

/** Provenance of one record (CLAUDE.md rule 4; README:668, README:1100).
  *
  * A source-derived record (sourceType other than SCHOLARCHAIN) names the source record and the
  * dataset snapshot it came from. A pipeline-derived record (SCHOLARCHAIN) names the runs whose
  * outputs it consumed (`inputRunIds`), optionally with a stable pointer to its full support list
  * (`supportRef`). Every record names the transformation step, its version, an optional policy
  * version and the run that produced it.
  */
final case class Provenance(
    sourceType: SourceType,
    sourceRecordId: Option[SourceRecordId] = None,
    snapshot: Option[String] = None,
    inputRunIds: Vector[RunId],
    supportRef: Option[String] = None,
    step: String,
    stepVersion: String,
    policyVersion: Option[String] = None,
    runId: RunId
)

object Provenance:
  given ScholarJson.ReadWriter[Provenance] = ScholarJson.macroRW

  private val StepPattern = """[a-z][a-z0-9-]*(\.[a-z][a-z0-9-]*)*""".r
  private val LabelPattern = """[0-9A-Za-z][0-9A-Za-z._:-]{0,63}""".r

  def isLabel(s: String): Boolean = LabelPattern.matches(s)
  def isStep(s: String): Boolean = StepPattern.matches(s)

  def validate(p: Provenance, field: String): Vector[ValidationFinding] =
    def bad(detail: String) = ValidationFinding.of(FindingCode.PROVENANCE_INCOMPLETE, field, detail)
    val b = Vector.newBuilder[ValidationFinding]
    if !isStep(p.step) then b += bad(s"step '${p.step}' is not a dotted lowercase name")
    if !isLabel(p.stepVersion) then b += bad(s"stepVersion '${p.stepVersion}' is not a label")
    p.snapshot.filterNot(isLabel).foreach(s => b += bad(s"snapshot '$s' is not a label"))
    p.policyVersion.filterNot(isLabel).foreach(s => b += bad(s"policyVersion '$s' is not a label"))
    p.supportRef.filter(_.isBlank).foreach(_ => b += bad("supportRef is blank"))
    if p.sourceType == SourceType.SCHOLARCHAIN then
      if p.inputRunIds.isEmpty then b += bad("a derived record must name its input runs")
    else
      p.sourceRecordId match
        case None => b += bad("a source-derived record must name its source record")
        case Some(id) if id.namespace != p.sourceType.namespace =>
          b += bad(s"sourceRecordId namespace '${id.namespace}' does not match ${p.sourceType}")
        case Some(_) => ()
      if p.snapshot.isEmpty then b += bad("a source-derived record must name its snapshot")
    if p.inputRunIds.contains(p.runId) then b += bad("a run cannot be its own input")
    b.result()
