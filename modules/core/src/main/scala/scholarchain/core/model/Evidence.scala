package scholarchain.core.model

import scholarchain.core.enums.EvidenceType
import scholarchain.core.id.{ChunkId, EvidenceId, Hashing, RunId, StableRef, WorkId}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{FindingCode, ValidationFinding}

/** One evidence item (README:592-601, README:2500-2516). `subjectIds` are the stable IDs the item
  * is about; `textHash` is [[Hashing.textHash]] of `text` when text is present.
  */
final case class EvidenceItem(
    evidenceId: EvidenceId,
    evidenceType: EvidenceType,
    subjectIds: Vector[StableRef],
    workId: Option[WorkId] = None,
    sourceUri: String,
    chunkId: Option[ChunkId] = None,
    graphPath: Option[Vector[StableRef]] = None,
    score: Double,
    text: Option[String] = None,
    textHash: Option[String] = None,
    producingRunId: RunId,
    provenance: Provenance
)

object EvidenceItem:
  given rw: ScholarJson.ReadWriter[EvidenceItem] = ScholarJson.macroRW

  def validate(e: EvidenceItem): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val hashOk = e.textHash.forall(h => h.startsWith("sha256:") && Hashing.isHex64(h.drop(7)))
    if !hashOk then b += Checks.invariant("textHash", "textHash is not sha256:<64 hex>")
    // formula inputs are validated first (textHash format; stable refs by their readers)
    if hashOk &&
      EvidenceId.of(e.evidenceType, e.subjectIds, e.textHash, e.producingRunId) != e.evidenceId
    then b += Checks.reject(FindingCode.MALFORMED_STABLE_ID, "evidenceId", "evidenceId != formula")
    if e.subjectIds.isEmpty then
      b += Checks.invariant("subjectIds", "evidence must be about something")
    if e.sourceUri.isBlank then b += Checks.invariant("sourceUri", "blank")
    b ++= Checks.finite("score", e.score)
    (e.text, e.textHash) match
      case (Some(t), Some(h)) if Hashing.textHash(t) != h =>
        b += Checks.invariant("textHash", "textHash != sha256 of text")
      case (Some(_), None) => b += Checks.invariant("textHash", "text without textHash")
      case _               => ()
    if e.evidenceType == EvidenceType.TEXT_CHUNK && e.chunkId.isEmpty then
      b += Checks.invariant("chunkId", "TEXT_CHUNK evidence needs a chunkId")
    if e.evidenceType == EvidenceType.GRAPH_PATH && !e.graphPath.exists(_.size >= 2) then
      b += Checks.invariant("graphPath", "GRAPH_PATH evidence needs a path of at least two nodes")
    b ++= Checks.provenance(e.provenance)
    b.result()

  given codec: RecordCodec[EvidenceItem] = RecordCodec(SchemaVersion.EvidenceItem, rw, validate)

/** A bounded evidence bundle (README:1533-1534) that keeps deterministic graph evidence separate
  * from descriptive semantic context (README:1530: vector similarity is never proof).
  */
final case class EvidenceBundle(
    bundleId: StableRef,
    queryId: StableRef,
    graphEvidence: Vector[EvidenceItem],
    semanticContext: Vector[EvidenceItem],
    provenance: Provenance
):
  def allIds: Vector[EvidenceId] = (graphEvidence ++ semanticContext).map(_.evidenceId)

object EvidenceBundle:
  given rw: ScholarJson.ReadWriter[EvidenceBundle] = ScholarJson.macroRW

  def validate(bundle: EvidenceBundle): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    bundle.graphEvidence.zipWithIndex.foreach { (e, i) =>
      if e.evidenceType.isSemantic then
        b += Checks.invariant(s"graphEvidence[$i]", "semantic context is not graph evidence")
      b ++= validate1(e, s"graphEvidence[$i]")
    }
    bundle.semanticContext.zipWithIndex.foreach { (e, i) =>
      if !e.evidenceType.isSemantic then
        b += Checks.invariant(s"semanticContext[$i]", "graph evidence is not semantic context")
      b ++= validate1(e, s"semanticContext[$i]")
    }
    if bundle.allIds.distinct.size != bundle.allIds.size then
      b += Checks.invariant("evidence", "duplicate evidence IDs")
    b ++= Checks.provenance(bundle.provenance)
    b.result()

  private def validate1(e: EvidenceItem, field: String): Vector[ValidationFinding] =
    EvidenceItem.validate(e).map(f => f.copy(field = s"$field.${f.field}"))

  given codec: RecordCodec[EvidenceBundle] =
    RecordCodec(SchemaVersion.EvidenceBundle, rw, validate)
