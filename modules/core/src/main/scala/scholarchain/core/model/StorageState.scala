package scholarchain.core.model

import scholarchain.core.enums.{CommunityStatus, MatchOutcome, ResearcherMetricKind}
import scholarchain.core.id.{ResearcherId, RunId, SessionId, StableRef}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.port.Retrieved
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.time.WindowKey
import scholarchain.core.validation.ValidationFinding

// Phase 7 minimal persistence contracts of the operational stores (human decision, 2026-11-28:
// "define minimal persistence contracts now; service endpoints remain later work"). Times are
// whole seconds since the Unix epoch (UTC), the unit of a store-native expiry attribute.

/** One candidate of an entity-link cache entry: a researcher of the graph run, with the fields a
  * caller needs to show or rank it (copied from that run's `researcher-node-v1` row).
  */
final case class EntityLinkCandidate(
    researcherId: ResearcherId,
    displayName: String,
    identityStatus: MatchOutcome,
    identityConfidence: Double
)

object EntityLinkCandidate:
  given ScholarJson.ReadWriter[EntityLinkCandidate] = ScholarJson.macroRW

/** One entry of the entity-link cache (`entity-link-entry-v1`): the researchers a normalised name
  * resolved to in ONE graph run.
  *
  *   - Key: `(graphRunId, nameKey)`. `nameKey` is the normalised lookup name (the same
  *     normalisation the graph lookup uses), 1..[[EntityLinkEntry.MaxNameKeyLength]] characters
  *     without control characters. An entry of another graph run is never an answer for this one.
  *   - `candidates`: at most [[EntityLinkEntry.MaxCandidates]], distinct by `researcherId`, in the
  *     order the lookup returned them; EMPTY is a valid, cached "no researcher has this name".
  *     `truncated` is true when the lookup bound dropped further candidates.
  *   - Provenance (the entry is derived data): `graphRunId` equals `GraphRunInfo.graphRunId` of the
  *     served graph the candidates were read from, i.e. that graph's CONTENT identifier
  *     (deterministic from the source export run and the load-exchange manifest SHA-256; not a load
  *     run), so a reload of the same content keeps every cached entry valid and a different graph
  *     never answers from this one's cache; `templateId` is the versioned lookup template that
  *     produced them ([[Retrieved.validTemplateId]]), `resolvedAtEpochSeconds` when. A cache entry
  *     is not the output of a batch run, so it carries these explicit fields instead of a
  *     `Provenance`.
  *   - `expiresAtEpochSeconds` (> `resolvedAtEpochSeconds`): the entry is DISPOSABLE (it can always
  *     be recomputed from the graph), so it has an expiry. A reader must ignore an entry that is
  *     not [[EntityLinkEntry.liveAt]]; a store-native expiry may delete it later than that.
  *
  * An entry is a cache of a graph lookup, never evidence: an answer cites the graph rows.
  */
final case class EntityLinkEntry(
    graphRunId: RunId,
    nameKey: String,
    candidates: Vector[EntityLinkCandidate],
    truncated: Boolean,
    templateId: String,
    resolvedAtEpochSeconds: Long,
    expiresAtEpochSeconds: Long
):
  def liveAt(nowEpochSeconds: Long): Boolean = nowEpochSeconds < expiresAtEpochSeconds

object EntityLinkEntry:
  val MaxNameKeyLength = 256
  val MaxCandidates = 50
  val MaxDisplayNameLength = 512

  given rw: ScholarJson.ReadWriter[EntityLinkEntry] = ScholarJson.macroRW

  def nameKeyError(nameKey: String): Option[String] =
    Option.when(
      nameKey.isBlank || nameKey.length > MaxNameKeyLength || nameKey.exists(_.isControl)
    )(s"must be 1..$MaxNameKeyLength characters without control characters")

  def validate(e: EntityLinkEntry): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    nameKeyError(e.nameKey).foreach(d => b += Checks.invariant("nameKey", d))
    if e.candidates.size > MaxCandidates then
      b += Checks.invariant("candidates", s"more than $MaxCandidates")
    if e.candidates.map(_.researcherId).distinct.size != e.candidates.size then
      b += Checks.invariant("candidates", "duplicate researcherId")
    e.candidates.zipWithIndex.foreach { (c, i) =>
      if c.displayName.isBlank || c.displayName.length > MaxDisplayNameLength ||
        c.displayName.exists(_.isControl)
      then b += Checks.invariant(s"candidates[$i].displayName", "blank, too long or control")
      b ++= Checks.confidence(s"candidates[$i].identityConfidence", c.identityConfidence)
    }
    if !Retrieved.validTemplateId(e.templateId) then
      b += Checks.invariant("templateId", "is not a template id")
    if e.resolvedAtEpochSeconds < 0 then b += Checks.invariant("resolvedAtEpochSeconds", "negative")
    if e.expiresAtEpochSeconds <= e.resolvedAtEpochSeconds then
      b += Checks.invariant("expiresAtEpochSeconds", "must be after resolvedAtEpochSeconds")
    b.result()

  given codec: RecordCodec[EntityLinkEntry] =
    RecordCodec(SchemaVersion.EntityLinkEntry, rw, validate, provenanceRequired = false)

/** One turn of a query session: the query (its stable reference, as in `EvidenceBundle.queryId`),
  * the evidence bundle the turn produced when it produced one, and when the turn was recorded. The
  * turn holds REFERENCES only: no question text, no answer text, no model output.
  */
final case class SessionTurn(
    queryId: StableRef,
    bundleId: Option[StableRef] = None,
    atEpochSeconds: Long
)

object SessionTurn:
  given ScholarJson.ReadWriter[SessionTurn] = ScholarJson.macroRW

/** A query session (`query-session-v1`): the ordered turns of one conversation, pinned to one graph
  * run so that follow-up questions are answered from the same data.
  *
  *   - Key: `sessionId`. `version` is the optimistic-concurrency version: 1 when created, exactly
  *     one higher on every update ([[QuerySession.checkUpdate]]).
  *   - `turns`: at most [[QuerySession.MaxTurns]], append-only, `queryId` distinct, times not
  *     decreasing and within `[createdAtEpochSeconds, updatedAtEpochSeconds]`.
  *   - `expiresAtEpochSeconds` (> `updatedAtEpochSeconds`): a session is DISPOSABLE conversational
  *     state (nothing is derived from it and no answer depends on it after it ends), so it has an
  *     expiry; a reader must ignore a session that is not [[QuerySession.liveAt]].
  *   - Provenance: a session is not derived data; it only references queries and bundles, whose own
  *     records carry provenance. `graphRunId` names the data it is pinned to: it equals
  *     `GraphRunInfo.graphRunId` of the served graph, that graph's CONTENT identifier (not a load
  *     run), so the pin survives an idempotent reload of the same content.
  */
final case class QuerySession(
    sessionId: SessionId,
    version: Long,
    graphRunId: RunId,
    turns: Vector[SessionTurn],
    createdAtEpochSeconds: Long,
    updatedAtEpochSeconds: Long,
    expiresAtEpochSeconds: Long
):
  def liveAt(nowEpochSeconds: Long): Boolean = nowEpochSeconds < expiresAtEpochSeconds

object QuerySession:
  val MaxTurns = 100

  given rw: ScholarJson.ReadWriter[QuerySession] = ScholarJson.macroRW

  def validate(s: QuerySession): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if s.version < 1 then b += Checks.invariant("version", "must be >= 1")
    if s.turns.size > MaxTurns then b += Checks.invariant("turns", s"more than $MaxTurns")
    if s.turns.map(_.queryId).distinct.size != s.turns.size then
      b += Checks.invariant("turns", "duplicate queryId")
    val times = s.turns.map(_.atEpochSeconds)
    if times.zip(times.drop(1)).exists((a, z) => a > z) then
      b += Checks.invariant("turns", "turn times decrease")
    if times.exists(t => t < s.createdAtEpochSeconds || t > s.updatedAtEpochSeconds) then
      b += Checks.invariant("turns", "a turn is outside [createdAt, updatedAt]")
    if s.createdAtEpochSeconds < 0 then b += Checks.invariant("createdAtEpochSeconds", "negative")
    if s.updatedAtEpochSeconds < s.createdAtEpochSeconds then
      b += Checks.invariant("updatedAtEpochSeconds", "before createdAtEpochSeconds")
    if s.expiresAtEpochSeconds <= s.updatedAtEpochSeconds then
      b += Checks.invariant("expiresAtEpochSeconds", "must be after updatedAtEpochSeconds")
    b.result()

  /** Whether `next` may replace the stored `prev` in `QuerySessionStore.update`. Pure. The session,
    * its creation time and its graph run are kept; the version is exactly one higher; the stored
    * turns are a prefix of the new ones (append-only); the update time does not go back.
    */
  def checkUpdate(prev: QuerySession, next: QuerySession): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if next.sessionId != prev.sessionId then b += Checks.invariant("sessionId", "must not change")
    if next.graphRunId != prev.graphRunId then
      b += Checks.invariant("graphRunId", "a session stays pinned to its graph run")
    if next.createdAtEpochSeconds != prev.createdAtEpochSeconds then
      b += Checks.invariant("createdAtEpochSeconds", "must not change")
    if next.version != prev.version + 1 then
      b += Checks.invariant("version", "must be the stored version + 1")
    if next.turns.take(prev.turns.size) != prev.turns then
      b += Checks.invariant("turns", "stored turns are append-only")
    if next.updatedAtEpochSeconds < prev.updatedAtEpochSeconds then
      b += Checks.invariant("updatedAtEpochSeconds", "must not go back")
    b.result()

  given codec: RecordCodec[QuerySession] =
    RecordCodec(SchemaVersion.QuerySession, rw, validate, provenanceRequired = false)

/** One exported row of one of the five per-researcher, per-window tables of the DynamoDB handoff
  * descriptor. The row is the accepted Phase 6 record, UNCHANGED (IDs, window, nulls, statuses and
  * provenance preserved); its wire form is the record's own canonical Wire line. Cache key:
  * `(sourceExportRunId, researcherId, windowKey, kind)`.
  */
enum ResearcherMetricRow:
  case Metrics(row: CollaborationMetrics)
  case Component(row: ComponentMembership)
  case CommunityMember(row: CommunityMembership)
  case Bridge(row: BridgeMeasure)
  case Core(row: KCore)

  def kind: ResearcherMetricKind = this match
    case _: Metrics         => ResearcherMetricKind.COLLABORATION_METRICS
    case _: Component       => ResearcherMetricKind.COMPONENT_MEMBERSHIP
    case _: CommunityMember => ResearcherMetricKind.COMMUNITY_MEMBERSHIP
    case _: Bridge          => ResearcherMetricKind.BRIDGE_MEASURE
    case _: Core            => ResearcherMetricKind.K_CORE

  def researcherId: ResearcherId = this match
    case Metrics(r)         => r.researcherId
    case Component(r)       => r.researcherId
    case CommunityMember(r) => r.researcherId
    case Bridge(r)          => r.researcherId
    case Core(r)            => r.researcherId

  def windowKey: WindowKey = this match
    case Metrics(r)         => r.windowKey
    case Component(r)       => r.windowKey
    case CommunityMember(r) => r.windowKey
    case Bridge(r)          => r.windowKey
    case Core(r)            => r.windowKey

  def provenance: Provenance = this match
    case Metrics(r)         => r.provenance
    case Component(r)       => r.provenance
    case CommunityMember(r) => r.provenance
    case Bridge(r)          => r.provenance
    case Core(r)            => r.provenance

  /** The export run that produced the row (`provenance.runId`). */
  def sourceExportRunId: RunId = provenance.runId

/** Everything the metric cache holds for one researcher in one window of one export run: at most
  * one row per kind (a kind is absent when the export has no such row for the researcher and
  * window). It is an in-memory VIEW composed from stored rows; it has no wire form of its own.
  *
  * NON-CONVERGED COMMUNITY RESULTS STAY DISTINGUISHABLE. `community` and `bridge` are returned
  * exactly as exported, whatever their status, because a CAP_REACHED or CYCLE_DETECTED row is a
  * DIAGNOSTIC of an unconverged label propagation, never an accepted community (export
  * conventions). A caller that wants results uses [[acceptedCommunity]] and [[acceptedBridge]],
  * which are defined only for CONVERGED rows; [[communityStatus]] says which case holds.
  * `component.status` and `kCore.status` (ConvergenceStatus) and every `graphCompleteness` are
  * likewise part of the rows and are never dropped.
  */
final case class ResearcherWindowMetrics(
    sourceExportRunId: RunId,
    researcherId: ResearcherId,
    windowKey: WindowKey,
    metrics: Option[CollaborationMetrics] = None,
    component: Option[ComponentMembership] = None,
    community: Option[CommunityMembership] = None,
    bridge: Option[BridgeMeasure] = None,
    kCore: Option[KCore] = None
):
  def rows: Vector[ResearcherMetricRow] =
    metrics.map(ResearcherMetricRow.Metrics(_)).toVector ++
      component.map(ResearcherMetricRow.Component(_)) ++
      community.map(ResearcherMetricRow.CommunityMember(_)) ++
      bridge.map(ResearcherMetricRow.Bridge(_)) ++
      kCore.map(ResearcherMetricRow.Core(_))

  /** The status of the community assignment; None when there is no community row. */
  def communityStatus: Option[CommunityStatus] = community.map(_.status)

  /** The community membership, ONLY when it is an accepted (CONVERGED) result. */
  def acceptedCommunity: Option[CommunityMembership] =
    community.filter(_.status == CommunityStatus.CONVERGED)

  /** The bridge measure, ONLY when its community assignment is an accepted (CONVERGED) result. */
  def acceptedBridge: Option[BridgeMeasure] =
    bridge.filter(_.communityStatus == CommunityStatus.CONVERGED)

object ResearcherWindowMetrics:
  /** Every row is of this view's researcher, window and export run. */
  def validate(v: ResearcherWindowMetrics): Vector[ValidationFinding] =
    v.rows.flatMap { r =>
      val f = r.kind.toString
      Vector(
        Option.when(r.researcherId != v.researcherId)(
          Checks.invariant(s"$f.researcherId", "is not the view's researcher")
        ),
        Option.when(r.windowKey != v.windowKey)(
          Checks.invariant(s"$f.windowKey", "is not the view's window")
        ),
        Option.when(r.sourceExportRunId != v.sourceExportRunId)(
          Checks.invariant(s"$f.provenance.runId", "is not the view's export run")
        )
      ).flatten
    }

  /** Composes the views of `rows` (any order). Left when a key `(researcher, window, kind)` occurs
    * twice or a row is of another export run: the cache never silently picks one of two rows.
    */
  def compose(
      sourceExportRunId: RunId,
      rows: Iterable[ResearcherMetricRow]
  ): Either[Vector[ValidationFinding], Vector[ResearcherWindowMetrics]] =
    val all = rows.toVector
    val foreign = all.filter(_.sourceExportRunId != sourceExportRunId)
    val duplicate = all
      .groupBy(r => (r.researcherId, r.windowKey, r.kind))
      .collect { case (k, rs) if rs.size > 1 => k }
      .toVector
    if foreign.nonEmpty then
      Left(Vector(Checks.invariant("rows", s"${foreign.size} rows are of another export run")))
    else if duplicate.nonEmpty then
      Left(
        Vector(
          Checks.invariant("rows", s"${duplicate.size} (researcher, window, kind) keys repeat")
        )
      )
    else
      val keys = all.map(r => (r.researcherId, r.windowKey)).distinct
      val byKey = all.groupBy(r => (r.researcherId, r.windowKey))
      Right(keys.map { (researcher, window) =>
        byKey((researcher, window)).foldLeft(
          ResearcherWindowMetrics(sourceExportRunId, researcher, window)
        ) { (v, r) =>
          r match
            case ResearcherMetricRow.Metrics(x)         => v.copy(metrics = Some(x))
            case ResearcherMetricRow.Component(x)       => v.copy(component = Some(x))
            case ResearcherMetricRow.CommunityMember(x) => v.copy(community = Some(x))
            case ResearcherMetricRow.Bridge(x)          => v.copy(bridge = Some(x))
            case ResearcherMetricRow.Core(x)            => v.copy(kCore = Some(x))
        }
      })
