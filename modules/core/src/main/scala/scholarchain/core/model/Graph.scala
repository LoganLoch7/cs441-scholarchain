package scholarchain.core.model

import scholarchain.core.enums.{EdgeClass, NodeClass}
import scholarchain.core.id.{GraphEdgeId, StableRef}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{FindingCode, ValidationFinding}

/** Graph provenance rule (README:668; CLAUDE.md rule 4): every graph element must locate the source
  * records that support it, not only the runs that produced it.
  *
  *   - Source-derived element (sourceType other than SCHOLARCHAIN): `provenance.sourceRecordId`
  *     plus `provenance.snapshot` ([[Provenance.validate]]).
  *   - SCHOLARCHAIN-derived element: `inputRunIds` alone do not identify the supporting records, so
  *     a GraphNode must carry `provenance.supportRef`, and a GraphEdge must carry explicit
  *     supporting-record references in `evidenceIds` (always required for edges).
  *
  * Making `supportRef` resolvable is the producing stage's job, not core's: the Spark stage (or the
  * Storage loader) writes an immutable support-set object listing the supporting source record IDs,
  * keys it by the producing run ID plus the SHA-256 of its canonical content (for example
  * `support:<runId>:sha256:<hex>`), and Storage can dereference it. Core only requires that the
  * reference is present and non-blank.
  */
object GraphProvenance:
  def derivedNodeSupport(p: Provenance): Vector[ValidationFinding] =
    if p.sourceType == scholarchain.core.enums.SourceType.SCHOLARCHAIN &&
      p.supportRef.forall(_.isBlank)
    then
      Vector(
        ValidationFinding.of(
          FindingCode.PROVENANCE_INCOMPLETE,
          "provenance.supportRef",
          "a derived graph node must name its supporting source records (supportRef)"
        )
      )
    else Vector.empty

/** A graph node (README:642-651). `nodeId` is the entity's own stable ID. Its provenance follows
  * the [[GraphProvenance]] rule.
  */
final case class GraphNode(
    nodeId: StableRef,
    nodeClass: NodeClass,
    label: Option[String] = None,
    properties: Map[String, String],
    provenance: Provenance
)

object GraphNode:
  /** Maps are written in code-point key order (canonical bytes). */
  given ScholarJson.ReadWriter[Map[String, String]] = ScholarJson.sortedMapReadWriter[String]
  given rw: ScholarJson.ReadWriter[GraphNode] = ScholarJson.macroRW

  def validate(n: GraphNode): Vector[ValidationFinding] =
    Checks.provenance(n.provenance) ++ GraphProvenance.derivedNodeSupport(n.provenance)

  given codec: RecordCodec[GraphNode] = RecordCodec(SchemaVersion.GraphNode, rw, validate)

/** A graph edge (README:583-590, README:653-668). `evidenceIds` lists the supporting source IDs
  * that enter the edge-ID formula. A COAUTHORED_WITH edge is undirected: its endpoints must be in
  * canonical order and its properties must include `jointPublicationCount`,
  * `firstCollaborationYear`, `lastCollaborationYear` and either `supportingWorkIds` or `supportRef`
  * (README:664). Provenance follows the [[GraphProvenance]] rule: `evidenceIds` must be non-empty
  * for every edge, which gives SCHOLARCHAIN-derived edges their explicit supporting-record
  * references.
  */
final case class GraphEdge(
    edgeId: GraphEdgeId,
    fromId: StableRef,
    edgeType: EdgeClass,
    toId: StableRef,
    properties: Map[String, String],
    policyVersion: String,
    evidenceIds: Vector[StableRef],
    provenance: Provenance
)

object GraphEdge:
  /** Maps are written in code-point key order (canonical bytes). */
  given ScholarJson.ReadWriter[Map[String, String]] = ScholarJson.sortedMapReadWriter[String]
  given rw: ScholarJson.ReadWriter[GraphEdge] = ScholarJson.macroRW

  val CoauthorRequired: Vector[String] =
    Vector("jointPublicationCount", "firstCollaborationYear", "lastCollaborationYear")

  def validate(e: GraphEdge): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val label = Checks.label("policyVersion", e.policyVersion)
    b ++= label
    if e.edgeType.undirected then
      b ++= PairRules.checkWireOrder(e.fromId.value, e.toId.value, "fromId")
    if e.evidenceIds.isEmpty then
      b += Checks.invariant("evidenceIds", "a graph edge must cite its supporting source IDs")
    // formula inputs are validated first (label, stable refs), so the digest cannot fail
    if label.isEmpty &&
      GraphEdgeId.of(e.edgeType, e.fromId, e.toId, e.policyVersion, e.evidenceIds.map(_.value)) !=
        e.edgeId
    then b += Checks.reject(FindingCode.MALFORMED_STABLE_ID, "edgeId", "edgeId != formula")
    if e.edgeType == EdgeClass.COAUTHORED_WITH then
      CoauthorRequired
        .filterNot(e.properties.contains)
        .foreach(k =>
          b += Checks.invariant(s"properties.$k", "required COAUTHORED_WITH property is missing")
        )
      if !e.properties.contains("supportingWorkIds") && !e.properties.contains("supportRef") then
        b += Checks.invariant("properties", "supportingWorkIds or supportRef is required")
      val count = e.properties.get("jointPublicationCount").flatMap(_.toLongOption)
      if e.properties.contains("jointPublicationCount") && !count.exists(_ >= 1) then
        b += Checks.invariant("properties.jointPublicationCount", "must be an integer >= 1")
      val first = e.properties.get("firstCollaborationYear").flatMap(_.toIntOption)
      val last = e.properties.get("lastCollaborationYear").flatMap(_.toIntOption)
      (first, last) match
        case (Some(f), Some(l)) if f > l =>
          b += Checks.invariant("properties.firstCollaborationYear", "first year exceeds last")
        case (Some(_), Some(_)) => ()
        case _                  =>
          if CoauthorRequired.drop(1).forall(e.properties.contains) then
            b += Checks.invariant("properties", "collaboration years must be integers")
    b ++= Checks.provenance(e.provenance)
    b.result()

  given codec: RecordCodec[GraphEdge] = RecordCodec(SchemaVersion.GraphEdge, rw, validate)
