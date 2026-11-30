package scholarchain.core.port

import scholarchain.core.enums.{DataScope, EdgeClass, PathStatus}
import scholarchain.core.id.{AuthorMentionId, CoauthorEdgeId, CodePointOrder, GraphEdgeIdV2}
import scholarchain.core.id.{ResearcherId, RunId, StableRef, WorkId}
import scholarchain.core.json.ScholarJson
import scholarchain.core.model.{
  AuthorMentionNode,
  AuthoredEdge,
  CoauthorEdgeSupport,
  CoauthoredWithEdge,
  GraphEdgeEvidence,
  GraphEdgeV2,
  Institution,
  PathEvidence,
  ResearcherNode,
  Topic,
  Venue,
  WorkNode
}
import scholarchain.core.time.WindowKey
import scholarchain.core.validation.ValidationFinding

/** The loaded graph the store serves (the served-graph pointer).
  *
  *   - `graphRunId`: an identifier of the served graph CONTENT. It is NOT the ID of a load run and
  *     NOT a run that has a run manifest. THE DERIVATION RULE, shared by every `GraphStore`
  *     implementation and its loader:
  *     - inputs: exactly the source export run ID (`sourceExportRunId`) and the SHA-256 (64
  *       lowercase hex) of the bytes of the load-exchange manifest the graph was built from;
  *     - it is DETERMINISTIC: the same two inputs always give the same value, on every machine and
  *       in every load attempt, and nothing else (no load run ID, no time, no randomness) enters
  *       it. Loading the same exchange again, under whatever load run ID, therefore yields the
  *       IDENTICAL pointer, which is what makes a reload idempotent;
  *     - it has the `run-<uuid4>` grammar the `RunId` type requires, but is a digest, not a random
  *       UUID; different inputs give different values (barring a digest collision);
  *     - it MUST DIFFER from `sourceExportRunId` (checked by [[GraphRunInfo.validate]]). The
  *       reference derivation is storage's `NeptuneGraphModel.graphContentRunId`
  *       (`Hashing.digest("graph-run-content", sourceExportRunId, exchangeManifestSha256)` shaped
  *       as a version-4 UUID); a second implementation uses the same function, never its own. The
  *       LOAD run that prepared and loaded the files is recorded elsewhere: in the bulk-load
  *       manifest, the run ledger (`RunLedgerEntry.runId`) and the artifact registry, not in this
  *       pointer;
  *   - `sourceExportRunId`: the Phase 6 export run whose rows it holds (`provenance.runId` of every
  *     served row), so every graph element traces to its source export;
  *   - `windows`: the materialised windows (COAUTHORED_WITH exists per window only);
  *   - `policyVersion`: the graph policy version of the rows;
  *   - `dataScope` and `scratchCandidate`: carried unchanged from the export manifest. A graph
  *     loaded from a scratch candidate says so here; a caller must not present it as accepted.
  */
final case class GraphRunInfo(
    graphRunId: RunId,
    sourceExportRunId: RunId,
    windows: Vector[WindowKey],
    policyVersion: String,
    dataScope: DataScope,
    scratchCandidate: Boolean
):
  def materialized(w: WindowKey): Boolean = windows.contains(w)

object GraphRunInfo:
  given ScholarJson.ReadWriter[GraphRunInfo] = ScholarJson.macroRW

  def validate(g: GraphRunInfo): Vector[ValidationFinding] =
    PortChecks.label("policyVersion", g.policyVersion) ++
      PortChecks.distinct("windows", g.windows) ++
      Option
        .when(g.graphRunId == g.sourceExportRunId)(
          PortChecks.bad("graphRunId", "the graph run id is not the export run")
        )
        .toVector

/** A shortest collaboration path as a graph fact: researchers in order, the COAUTHORED_WITH edges
  * between consecutive researchers, the window (a coauthor edge exists per window only) and
  * `producingRunId`: the `GraphRunInfo.graphRunId` of the served graph it was read from, i.e. the
  * served graph's CONTENT identifier (not a load run, not the export run). A path from a researcher
  * to itself has one researcher and no edge.
  */
final case class GraphPathFact(
    researcherIds: Vector[ResearcherId],
    edgeIds: Vector[CoauthorEdgeId],
    windowKey: WindowKey,
    producingRunId: RunId
):
  def hops: Int = edgeIds.size

object GraphPathFact:
  given ScholarJson.ReadWriter[GraphPathFact] = ScholarJson.macroRW

  def validate(p: GraphPathFact): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if p.researcherIds.isEmpty then b += PortChecks.bad("researcherIds", "empty path")
    else if p.edgeIds.size != p.researcherIds.size - 1 then
      b += PortChecks.bad("edgeIds", "a path of n researchers has n - 1 edges")
    b ++= PortChecks.distinct("researcherIds", p.researcherIds)
    b.result()

  /** The fact of a FOUND precomputed [[PathEvidence]] row; None for any other status. */
  def fromEvidence(e: PathEvidence, producingRunId: RunId): Option[GraphPathFact] =
    if e.status != PathStatus.FOUND then None
    else Some(GraphPathFact(e.researcherPath, e.edgePath, e.windowKey, producingRunId))

/** Read access to the collaboration graph, sized to the ACCEPTED Phase 6 graph model. rag and
  * services read the graph ONLY through this port.
  *
  * GRAPH MODEL served (rows are the accepted core records, returned unchanged):
  *   - nodes: Researcher ([[ResearcherNode]]), Work ([[WorkNode]]), AuthorMention
  *     ([[AuthorMentionNode]], unresolved mentions only), Venue, Institution, Topic;
  *   - AUTHORED ([[AuthoredEdge]]): Researcher or AuthorMention -> Work, unwindowed;
  *   - COAUTHORED_WITH ([[CoauthoredWithEdge]]): undirected, ONE EDGE PER (pair, window), with
  *     `jointPublicationCount`, `firstCollaborationYear`, `lastCollaborationYear`, `windowKey` and
  *     `supportRef`; its support relationship is the [[CoauthorEdgeSupport]] rows of the edge (the
  *     works behind the count);
  *   - AFFILIATED_WITH and HAS_TOPIC ([[GraphEdgeV2]]); their support relationship is the
  *     [[GraphEdgeEvidence]] rows of the edge;
  *   - PUBLISHED_IN: DERIVED from `WorkNode.venueId` (Work -> Venue). It has no exported row and no
  *     edge ID of its own; it is read forwards from the work row and backwards with
  *     [[worksPublishedIn]].
  *
  * BOUNDS. Every method runs a fixed, versioned query template (`Retrieved.templateId`); caller
  * values are PARAMETERS, never query text. `limit` and `limitPerEdge` are 1..the configured
  * `retrieval.graphLimit`; an ID batch has 1..[[GraphStore.MaxBatchIds]] distinct IDs; a violated
  * bound is `PortError.Rejected` (never a silently clamped result). Unknown IDs are omitted from a
  * batch result. No method traverses an unbounded neighbourhood.
  */
trait GraphStore:
  def graphRun(): Either[PortError, GraphRunInfo]

  def researchers(ids: Vector[ResearcherId]): Either[PortError, Retrieved[ResearcherNode]]

  /** Researchers whose normalised display name equals `normalizedName` (the adapter stores the
    * normalised name; the caller normalises its input the same way), by researcherId code point.
    */
  def researchersByName(
      normalizedName: String,
      limit: Int
  ): Either[PortError, Retrieved[ResearcherNode]]

  def works(ids: Vector[WorkId]): Either[PortError, Retrieved[WorkNode]]
  def authorMentions(ids: Vector[AuthorMentionId]): Either[PortError, Retrieved[AuthorMentionNode]]
  def venues(ids: Vector[StableRef]): Either[PortError, Retrieved[Venue]]
  def institutions(ids: Vector[StableRef]): Either[PortError, Retrieved[Institution]]
  def topics(ids: Vector[StableRef]): Either[PortError, Retrieved[Topic]]

  /** The AUTHORED edges leaving `fromId` (a researcher or an unresolved author mention), by edgeId
    * code point.
    */
  def authoredBy(fromId: StableRef, limit: Int): Either[PortError, Retrieved[AuthoredEdge]]

  /** The AUTHORED edges entering a work, by edgeId code point. */
  def authorsOf(workId: WorkId, limit: Int): Either[PortError, Retrieved[AuthoredEdge]]

  /** A researcher's COAUTHORED_WITH edges of one window, in [[GraphStore.edgeOrdering]]. */
  def coauthorEdges(
      id: ResearcherId,
      window: WindowKey,
      limit: Int
  ): Either[PortError, Retrieved[CoauthoredWithEdge]]

  /** The COAUTHORED_WITH edge of an unordered pair in one window, None when there is none. */
  def coauthorEdge(
      a: ResearcherId,
      b: ResearcherId,
      window: WindowKey
  ): Either[PortError, Option[CoauthoredWithEdge]]

  /** The support rows of COAUTHORED_WITH edges: at most `limitPerEdge` per edge, by workId code
    * point; `truncated` when any edge had more.
    */
  def edgeSupport(
      edgeIds: Vector[CoauthorEdgeId],
      limitPerEdge: Int
  ): Either[PortError, Retrieved[CoauthorEdgeSupport]]

  /** The AFFILIATED_WITH or HAS_TOPIC edges leaving `fromId` ([[GraphStore.RelationEdgeTypes]]; any
    * other type is `Rejected("UNSUPPORTED_EDGE_TYPE", ...)`), by edgeId code point.
    */
  def relations(
      fromId: StableRef,
      edgeType: EdgeClass,
      limit: Int
  ): Either[PortError, Retrieved[GraphEdgeV2]]

  /** The evidence rows of AFFILIATED_WITH / HAS_TOPIC edges: at most `limitPerEdge` per edge, by
    * evidenceId code point; `truncated` when any edge had more.
    */
  def edgeEvidence(
      edgeIds: Vector[GraphEdgeIdV2],
      limitPerEdge: Int
  ): Either[PortError, Retrieved[GraphEdgeEvidence]]

  /** The works whose `venueId` is `venueId` (derived PUBLISHED_IN, read backwards), by workId code
    * point.
    */
  def worksPublishedIn(venueId: StableRef, limit: Int): Either[PortError, Retrieved[WorkNode]]

  /** A shortest path of at most `maxHops` (1..[[GraphStore.MaxPathHops]]) COAUTHORED_WITH edges of
    * one window.
    *
    * HOW IT IS COMPUTED. Neptune openCypher has NO shortest-path function (`shortestPath()` and
    * `allShortestPaths()` are unsupported; AWS documentation fact sheet 2026-11-28, section 2). The
    * adapter therefore implements a BOUNDED BREADTH-FIRST EXPANSION over the per-window
    * COAUTHORED_WITH edges: level by level from `from` (or from both ends), each level one bounded,
    * parameterised lookup of the frontier's edges in `window`, stopping at `to` or after `maxHops`
    * levels.
    *
    * EXPANSION BUDGET. Hops alone do not bound the work (a hub has thousands of coauthors), so one
    * call may expand at most [[GraphStore.MaxPathExpansionEdges]] edges in total (edges read from
    * the store while expanding frontiers, counted with repeats). Outcomes:
    *   - `Right(Some(path))`: a shortest path within `maxHops`, found within the budget;
    *   - `Right(None)`: the expansion COMPLETED within the budget and no path of at most `maxHops`
    *     exists in this window (a definite negative);
    *   - `Left(GraphStore.budgetExceeded)` = `Rejected("BUDGET_EXCEEDED", ...)`: the budget ran out
    *     before the expansion completed. It is NEVER reported as `None`: "not found" and "gave up"
    *     stay distinguishable, and a caller must not turn the latter into a claim that no path
    *     exists.
    * `from == to` is the one-researcher path without any expansion.
    */
  def shortestPath(
      from: ResearcherId,
      to: ResearcherId,
      maxHops: Int,
      window: WindowKey
  ): Either[PortError, Option[GraphPathFact]]

object GraphStore:
  val MaxPathHops = 6

  /** Contract maximum of edges one `shortestPath` call may expand (see the method). An adapter may
    * be configured with a LOWER budget, never a higher one.
    *
    * OWNER-CHOSEN VALUE (domain-engineer, Phase 7), not a documented service limit: 20,000 was
    * picked as a bound that a 6-hop search over the accepted sample graph stays far below while
    * still stopping a hub-driven blow-up. It has not been measured against a live store. The same
    * holds for [[MaxPathHops]], [[MaxBatchIds]] and [[MaxNameLength]].
    */
  val MaxPathExpansionEdges = 20000

  /** The error of a `shortestPath` call whose expansion budget ran out. */
  val budgetExceeded: PortError =
    PortError.Rejected(
      "BUDGET_EXCEEDED",
      "the path expansion budget ran out before the search completed; no path claim is made"
    )

  /** The budget an adapter configured with `configured` uses: 1..[[MaxPathExpansionEdges]]. */
  def requireExpansionBudget(configured: Int): Either[PortError, Int] =
    if configured >= 1 && configured <= MaxPathExpansionEdges then Right(configured)
    else
      Left(
        PortError.Rejected(
          "BUDGET_OUT_OF_RANGE",
          s"the expansion budget must be within 1..$MaxPathExpansionEdges"
        )
      )

  val MaxBatchIds = 100
  val MaxNameLength = 512

  /** The edge types served as [[GraphEdgeV2]] rows by [[GraphStore.relations]]. */
  val RelationEdgeTypes: Set[EdgeClass] = Set(EdgeClass.AFFILIATED_WITH, EdgeClass.HAS_TOPIC)

  /** Edge order of [[GraphStore.coauthorEdges]]: jointPublicationCount descending, then edgeId in
    * code-point order ascending (total and stable).
    */
  val edgeOrdering: Ordering[CoauthoredWithEdge] =
    (x: CoauthoredWithEdge, y: CoauthoredWithEdge) =>
      val byCount = java.lang.Long.compare(y.jointPublicationCount, x.jointPublicationCount)
      if byCount != 0 then byCount else CodePointOrder.compare(x.edgeId.value, y.edgeId.value)

  /** `Rejected` unless 1 <= limit <= max. */
  def requireLimit(limit: Int, max: Int): Either[PortError, Int] =
    PortError.requireLimit(limit, max)

  /** `Rejected` unless the batch has 1..[[MaxBatchIds]] distinct IDs. */
  def requireIds[A](ids: Vector[A]): Either[PortError, Vector[A]] =
    if ids.isEmpty || ids.size > MaxBatchIds then
      Left(PortError.Rejected("BATCH_OUT_OF_RANGE", s"1..$MaxBatchIds IDs per call"))
    else if ids.distinct.size != ids.size then
      Left(PortError.Rejected("DUPLICATE_KEY", "an ID occurs twice in the batch"))
    else Right(ids)

  /** `Rejected` unless `edgeType` is one of [[RelationEdgeTypes]]. */
  def requireRelationType(edgeType: EdgeClass): Either[PortError, EdgeClass] =
    if RelationEdgeTypes(edgeType) then Right(edgeType)
    else Left(PortError.Rejected("UNSUPPORTED_EDGE_TYPE", s"$edgeType is not served as a relation"))

  /** `Rejected` unless 1 <= maxHops <= [[MaxPathHops]]. */
  def requireHops(maxHops: Int): Either[PortError, Int] =
    if maxHops >= 1 && maxHops <= MaxPathHops then Right(maxHops)
    else Left(PortError.Rejected("HOPS_OUT_OF_RANGE", s"maxHops must be within 1..$MaxPathHops"))

  /** `Rejected` unless the lookup name is 1..[[MaxNameLength]] characters without control
    * characters (it is a query PARAMETER; the adapter never splices it into query text).
    */
  def requireName(normalizedName: String): Either[PortError, String] =
    if normalizedName.isBlank || normalizedName.length > MaxNameLength ||
      normalizedName.exists(_.isControl)
    then Left(PortError.Rejected("NAME_OUT_OF_RANGE", s"1..$MaxNameLength printable characters"))
    else Right(normalizedName)

  /** A port error carrying validation findings (adapters that validate their input). */
  def rejected(findings: Vector[ValidationFinding]): PortError = PortError.rejected(findings)
