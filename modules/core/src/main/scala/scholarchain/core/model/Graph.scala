package scholarchain.core.model

import scholarchain.core.enums.{EdgeClass, NodeClass}
import scholarchain.core.id.{BucketedMultisetDigest, CodePointOrder, GraphEdgeId}
import scholarchain.core.id.{GraphEdgeIdV2, Hashing, StableRef}
import scholarchain.core.schema.ColumnSchema
import scholarchain.core.time.WindowKey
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

/** A graph edge, version 2 (SPEC-P6-SCALE-V2 section 5; graph-edge-v1 [[GraphEdge]] is untouched).
  *
  *   - `edgeId = GraphEdgeIdV2.of(edgeType, fromId, toId, policyVersion, windowKey)`: the explicit
  *     identity tuple; evidence never enters it.
  *   - Directionality: only COAUTHORED_WITH is undirected and must be written with `fromId < toId`
  *     in code-point order; every other type is directed as given. A self-loop is rejected for
  *     every type.
  *   - Evidence: `evidenceCount` is the FULL number of distinct evidence IDs (never truncated); the
  *     full list is the graph-edge-evidence-v1 side table, referenced by `evidenceRef`
  *     (`graph-edge-evidence:<edgeId>`); `representativeEvidenceIds` holds exactly the min(K,
  *     evidenceCount) code-point-smallest of them, K = `representativeLimit` (1..32, default 8 by
  *     configuration); `evidenceSetDigest` is [[GraphEdgeV2.evidenceSetDigest]] of the set.
  *   - `properties`: fixed-key map as in v1; COAUTHORED_WITH keeps the v1 property checks except
  *     that supporting works are evidence, so the unbounded key `supportingWorkIds` is rejected.
  */
final case class GraphEdgeV2(
    edgeId: GraphEdgeIdV2,
    fromId: StableRef,
    edgeType: EdgeClass,
    toId: StableRef,
    windowKey: Option[WindowKey] = None,
    properties: Map[String, String],
    policyVersion: String,
    evidenceCount: Long,
    representativeLimit: Int,
    representativeEvidenceIds: Vector[StableRef],
    evidenceSetDigest: String,
    evidenceRef: String,
    provenance: Provenance
)

object GraphEdgeV2:
  given ScholarJson.ReadWriter[Map[String, String]] = ScholarJson.sortedMapReadWriter[String]
  given rw: ScholarJson.ReadWriter[GraphEdgeV2] = ScholarJson.macroRW

  val DefaultRepresentativeLimit = 8
  val MaxRepresentativeLimit = 32
  val EvidenceRefPrefix = "graph-edge-evidence:"

  /** graph-edge-evidence-set-v1 profile (B = 4096). */
  val EvidenceSetProfile: BucketedMultisetDigest.Profile = BucketedMultisetDigest.Profile(
    "graph-edge-evidence-set-v1-element",
    "graph-edge-evidence-set-v1-bucket",
    "graph-edge-evidence-set-v1",
    BucketedMultisetDigest.StandardBucketCount
  )

  def evidenceRefFor(edgeId: GraphEdgeIdV2): String = EvidenceRefPrefix + edgeId.value

  /** Element hash of one evidence ID. */
  def evidenceHash(evidenceId: StableRef): String =
    Hashing.digest(EvidenceSetProfile.elementDomain, evidenceId.value)

  /** `sha256:<hex>` of a SET of evidence IDs (any order); a repeated ID is a failure (Left). */
  def evidenceSetDigest(evidenceIds: Iterable[StableRef]): Either[String, String] =
    val ids = evidenceIds.toVector
    if ids.distinct.size != ids.size then Left("an evidence ID occurs twice for one edge")
    else
      BucketedMultisetDigest
        .ofHashes(EvidenceSetProfile, ids.map(evidenceHash))
        .map(r => "sha256:" + r.hex)

  /** The min(limit, n) code-point-smallest distinct evidence IDs, ascending. */
  def representativesFor(evidenceIds: Iterable[StableRef], limit: Int): Vector[StableRef] =
    evidenceIds.toVector.distinct.sortBy(_.value)(using CodePointOrder.ordering).take(limit)

  val CoauthorRequired: Vector[String] = GraphEdge.CoauthorRequired

  def validate(e: GraphEdgeV2): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    val label = Checks.label("policyVersion", e.policyVersion)
    b ++= label
    val order =
      if e.edgeType.undirected then PairRules.checkWireOrder(e.fromId.value, e.toId.value, "fromId")
      else if e.fromId.value == e.toId.value then
        Vector(
          ValidationFinding.of(FindingCode.SELF_PAIR, "fromId", "a graph edge is no self-loop")
        )
      else Vector.empty
    b ++= order
    if label.isEmpty &&
      GraphEdgeIdV2.of(e.edgeType, e.fromId, e.toId, e.policyVersion, e.windowKey) != e.edgeId
    then b += Checks.reject(FindingCode.MALFORMED_STABLE_ID, "edgeId", "edgeId != formula")
    b ++= AnalyticsChecks.positive("evidenceCount", e.evidenceCount)
    if e.representativeLimit < 1 || e.representativeLimit > MaxRepresentativeLimit then
      b += Checks.invariant("representativeLimit", s"must be within 1..$MaxRepresentativeLimit")
    val reps = e.representativeEvidenceIds.map(_.value)
    b ++= AnalyticsChecks.sortedDistinct("representativeEvidenceIds", reps)
    if reps.size.toLong != math.min(e.representativeLimit.toLong, math.max(e.evidenceCount, 0L))
    then
      b += Checks.invariant(
        "representativeEvidenceIds",
        "must hold min(representativeLimit, evidenceCount) IDs"
      )
    if !(e.evidenceSetDigest.startsWith("sha256:") && Hashing.isHex64(e.evidenceSetDigest.drop(7)))
    then b += Checks.invariant("evidenceSetDigest", "not sha256:<64 hex>")
    if e.evidenceRef != evidenceRefFor(e.edgeId) then
      b += Checks.invariant("evidenceRef", "must be graph-edge-evidence:<edgeId>")
    if e.properties.contains("supportingWorkIds") then
      b += Checks.invariant(
        "properties.supportingWorkIds",
        "unbounded in graph-edge-v2; supporting records are evidence"
      )
    if e.edgeType == EdgeClass.COAUTHORED_WITH then
      CoauthorRequired
        .filterNot(e.properties.contains)
        .foreach(k =>
          b += Checks.invariant(s"properties.$k", "required COAUTHORED_WITH property is missing")
        )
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

  /** Cross-table oracle for one edge (section 5.4, invariants 2-5) against its evidence IDs. */
  def checkAgainstEvidence(
      e: GraphEdgeV2,
      evidenceIds: Iterable[StableRef]
  ): Vector[ValidationFinding] =
    val ids = evidenceIds.toVector
    val b = Vector.newBuilder[ValidationFinding]
    if ids.distinct.size != ids.size then
      b += Checks.invariant("evidence", "duplicate (edgeId, evidenceId) evidence rows")
    if ids.isEmpty then b += Checks.invariant("evidence", "an edge needs at least one evidence row")
    if ids.distinct.size.toLong != e.evidenceCount then
      b += Checks.invariant("evidenceCount", "!= distinct evidence rows")
    if representativesFor(ids, e.representativeLimit) != e.representativeEvidenceIds then
      b += Checks.invariant(
        "representativeEvidenceIds",
        "!= the min(K, n) code-point-smallest evidence IDs"
      )
    if evidenceSetDigest(ids.distinct) != Right(e.evidenceSetDigest) then
      b += Checks.invariant("evidenceSetDigest", "!= recomputed evidence-set digest")
    b.result()

  given codec: RecordCodec[GraphEdgeV2] = RecordCodec(SchemaVersion.GraphEdgeV2, rw, validate)
  val columns: ColumnSchema = ColumnSchema.derive[GraphEdgeV2](SchemaVersion.GraphEdgeV2)

/** One evidence ID of a graph-edge-v2 edge (side table graph-edge-evidence-v1), one row per
  * distinct (edgeId, evidenceId). `edgeType` and `windowKey` must equal the edge's
  * ([[GraphEdgeEvidence.matchesEdge]]).
  */
final case class GraphEdgeEvidence(
    edgeId: GraphEdgeIdV2,
    edgeType: EdgeClass,
    windowKey: Option[WindowKey] = None,
    evidenceId: StableRef,
    provenance: Provenance
)

object GraphEdgeEvidence:
  given rw: ScholarJson.ReadWriter[GraphEdgeEvidence] = ScholarJson.macroRW

  def validate(v: GraphEdgeEvidence): Vector[ValidationFinding] = Checks.provenance(v.provenance)

  /** Whether an evidence row belongs to the edge: same edgeId, edgeType and windowKey. */
  def matchesEdge(v: GraphEdgeEvidence, e: GraphEdgeV2): Boolean =
    v.edgeId == e.edgeId && v.edgeType == e.edgeType && v.windowKey == e.windowKey

  given codec: RecordCodec[GraphEdgeEvidence] =
    RecordCodec(SchemaVersion.GraphEdgeEvidence, rw, validate)
  val columns: ColumnSchema =
    ColumnSchema.derive[GraphEdgeEvidence](SchemaVersion.GraphEdgeEvidence)
