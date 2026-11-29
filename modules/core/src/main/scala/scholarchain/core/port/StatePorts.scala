package scholarchain.core.port

import scholarchain.core.id.{ResearcherId, RunId, SessionId, StableRef}
import scholarchain.core.model.{
  ArtifactRecord,
  EntityLinkEntry,
  EvidenceBundle,
  QuerySession,
  ResearcherMetricRow,
  ResearcherWindowMetrics,
  RunLedgerEntry
}
import scholarchain.core.time.WindowKey

/** Run ledger of load steps (storage loader). Store key: partition `runId`, sort
  * `RunLedgerEntry.sortKey(step, loadKey)` (bounded; see `RunLedgerEntry`).
  *
  * `begin` is a conditional create of `(runId, step, loadKey)`:
  *   - `Created`: the entry was written;
  *   - `AlreadyPresentSameContent`: an entry with the same content hash EXISTS. This says nothing
  *     about its status: it may be STARTED (an earlier attempt is running or died), FAILED,
  *     SUCCEEDED or SKIPPED_UNCHANGED. The caller MUST read it with [[get]] and act on the status;
  *     only SUCCEEDED and SKIPPED_UNCHANGED mean "done, skip". STARTED and FAILED are continued
  *     with [[finish]] under the rules of `RunLedgerEntry.checkFinish`;
  *   - `ConflictDifferentContent`: the stored content hash differs; nothing is overwritten.
  *
  * `finish` is a versioned replace decided by [[RunLedger.decideFinish]] (every adapter and fake
  * uses it): a request EQUAL to the stored entry returns the stored entry as a success (a retry
  * after a lost acknowledgement), a stored version other than `expectedVersion` is
  * `ConditionFailed`, a transition `RunLedgerEntry.checkFinish` refuses is `Rejected`, a missing
  * entry is `NotFound`. On success it returns the stored entry.
  *
  * Skipping across runs: before loading, a NEW run asks [[succeededWithContent]] for an earlier
  * SUCCEEDED entry of the same `(step, loadKey, contentHash)`; when one exists it may record its
  * own entry as SKIPPED_UNCHANGED (naming the earlier run in `provenance.inputRunIds`) instead of
  * loading again. `begin` alone only detects repeats within one run.
  */
trait RunLedger:
  def begin(entry: RunLedgerEntry): Either[PortError, WriteOutcome]
  def finish(entry: RunLedgerEntry, expectedVersion: Long): Either[PortError, RunLedgerEntry]

  /** The entry of `(runId, step, loadKey)`. `step` and `loadKey` are RAW caller strings here: an
    * implementation MUST pass them through [[RunLedger.checkLookup]] before it derives a store key
    * and return its `Rejected("INVALID_KEY", ...)` when they are not valid key parts, so that a
    * lookup containing the key separator or exceeding a bound can never alias another entry.
    */
  def get(runId: RunId, step: String, loadKey: String): Either[PortError, Option[RunLedgerEntry]]

  /** ANY one SUCCEEDED entry, of any run, for this step, load key and content hash (lookup key
    * `RunLedgerEntry.contentKey`); None when there is none. The record has no timestamp, so "the
    * most recent" is not defined and not promised: when several runs succeeded with the same
    * content, which of them is returned is unspecified. All of them prove the same thing.
    *
    * The three arguments are RAW caller strings: an implementation MUST pass them through
    * [[RunLedger.checkContentLookup]] first and return its `Rejected("INVALID_KEY", ...)`.
    */
  def succeededWithContent(
      step: String,
      loadKey: String,
      contentHash: String
  ): Either[PortError, Option[RunLedgerEntry]]

object RunLedger:
  /** `Rejected("INVALID_KEY", ...)` unless `step` and `loadKey` are valid key parts
    * (`RunLedgerEntry.checkKeyParts`). Called by every implementation of [[RunLedger.get]].
    */
  def checkLookup(step: String, loadKey: String): Either[PortError, Unit] =
    RunLedgerEntry.checkKeyParts(step, loadKey).left.map(PortError.Rejected("INVALID_KEY", _))

  /** `Rejected("INVALID_KEY", ...)` unless the three parts are valid
    * (`RunLedgerEntry.checkContentKeyParts`). Called by every implementation of
    * [[RunLedger.succeededWithContent]].
    */
  def checkContentLookup(
      step: String,
      loadKey: String,
      contentHash: String
  ): Either[PortError, Unit] =
    RunLedgerEntry
      .checkContentKeyParts(step, loadKey, contentHash)
      .left
      .map(PortError.Rejected("INVALID_KEY", _))

  /** The decision of `finish(entry, expectedVersion)` against the currently stored entry. */
  def decideFinish(
      stored: Option[RunLedgerEntry],
      entry: RunLedgerEntry,
      expectedVersion: Long
  ): VersionedWrite[RunLedgerEntry] =
    VersionedWrite.decide(
      stored,
      entry,
      expectedVersion,
      _.version,
      RunLedgerEntry.checkFinish,
      "run ledger entry"
    )

/** Registry of immutable run artifacts. Identity `(runId, s3Uri)`; STORE KEY `(runId,
  * ArtifactRecord.uriKey(s3Uri))`, because a URI can exceed the sort-key limit (see
  * `ArtifactRecord`). Registration is create-only and idempotent: the same record again is
  * `AlreadyPresentSameContent`; another record under the same key is `ConflictDifferentContent`
  * (nothing is overwritten).
  */
trait ArtifactRegistry:
  def register(record: ArtifactRecord): Either[PortError, WriteOutcome]

  /** The artifacts of a run, by `s3Uri` in code-point order (the adapter orders them after reading:
    * the store key is the derived `uriKey`, which does not sort like the URI).
    */
  def byRun(runId: RunId): Either[PortError, Vector[ArtifactRecord]]

/** Evidence bundle persistence, keyed by `bundleId`. Writes are create-only and idempotent: the
  * same bundle again is `AlreadyPresentSameContent`; a different bundle under the same ID is
  * `ConflictDifferentContent` (never overwritten). Evidence has NO expiry: an answer's evidence
  * must stay citable.
  *
  * SIZE BOUND. A bundle is stored as ONE item of the store; no overflow store exists in Phase 7. A
  * bundle whose stored form exceeds the adapter's item bound (the store's item limit, 400 KB for
  * DynamoDB including attribute names; AWS documentation fact sheet 2026-11-28, section 3) is
  * REFUSED with `Rejected("ITEM_TOO_LARGE", ...)`; nothing is written and nothing is truncated.
  * Evidence bundles are bounded by construction (a bounded number of items, each with a bounded
  * excerpt), so a caller that receives this error has built an over-large bundle and must reduce
  * it; moving large bundles to the object store behind this port would be a later contract change.
  */
trait EvidenceStore:
  def putBundle(bundle: EvidenceBundle): Either[PortError, WriteOutcome]
  def getBundle(bundleId: StableRef): Either[PortError, Option[EvidenceBundle]]

/** The entity-link cache, keyed `(graphRunId, nameKey)`. DISPOSABLE data: `put` replaces whatever
  * is stored under the key (last writer wins; no version), and an entry that is not
  * `EntityLinkEntry.liveAt(now)` is treated as absent by `get` even when the store has not removed
  * it yet. `put` rejects an invalid entry (`Rejected`).
  */
trait EntityLinkCache:
  def get(graphRunId: RunId, nameKey: String): Either[PortError, Option[EntityLinkEntry]]
  def put(entry: EntityLinkEntry): Either[PortError, Unit]

/** Query sessions, keyed by `sessionId`, with optimistic concurrency.
  *   - `create`: conditional create of a version-1 session (`Created`); an existing session with
  *     the same content is `AlreadyPresentSameContent`, any other `ConflictDifferentContent`.
  *   - `get`: None when absent or when the session is not `QuerySession.liveAt(now)`.
  *   - `update`: a versioned replace decided by [[QuerySessionStore.decideUpdate]] (every adapter
  *     and fake uses it): a request EQUAL to the stored session returns the stored session as a
  *     success (a retry after a lost acknowledgement), a stored version other than
  *     `expectedVersion` is `ConditionFailed`, a change `QuerySession.checkUpdate` refuses is
  *     `Rejected`, a missing or expired session is `NotFound`. On success it returns the stored
  *     session.
  */
trait QuerySessionStore:
  def create(session: QuerySession): Either[PortError, WriteOutcome]
  def get(sessionId: SessionId): Either[PortError, Option[QuerySession]]
  def update(next: QuerySession, expectedVersion: Long): Either[PortError, QuerySession]

object QuerySessionStore:
  /** The decision of `update(next, expectedVersion)` against the currently stored session at
    * `nowEpochSeconds`; an expired stored session counts as absent.
    */
  def decideUpdate(
      stored: Option[QuerySession],
      next: QuerySession,
      expectedVersion: Long,
      nowEpochSeconds: Long
  ): VersionedWrite[QuerySession] =
    VersionedWrite.decide(
      stored.filter(_.liveAt(nowEpochSeconds)),
      next,
      expectedVersion,
      _.version,
      QuerySession.checkUpdate,
      "query session"
    )

/** The result of one batch write to the metric cache. */
final case class MetricPutResult(written: Int, skippedUnchanged: Int)

/** The researcher metric cache: the metrics and memberships of the DynamoDB handoff descriptor
  * (`researcher_collaboration_metrics`, `component_membership`, `community_membership`,
  * `bridge_measure`, `k_core`), keyed `(sourceExportRunId, researcherId, windowKey, kind)`.
  *
  *   - Rows of different export runs never mix: every method names the export run, and `put`
  *     rejects a row whose `provenance.runId` is another run (`Rejected`).
  *   - `put` is idempotent: an identical stored row is counted as `skippedUnchanged`; a DIFFERENT
  *     row under an existing key is `ConditionFailed` for the whole call (rows of one export run
  *     are immutable; nothing is overwritten).
  *   - `put` is NOT ATOMIC: a batch of up to [[ResearcherMetricCache.MaxBatchPut]] rows is written
  *     item by item with a per-item condition (a batch write cannot carry conditions and a
  *     transaction holds at most 100 actions; AWS documentation fact sheet 2026-11-28, section 3).
  *     When a call fails (`Left`), rows EARLIER in the batch may already be stored. That is
  *     harmless and needs no rollback: rows of one export run are immutable, so a stored row is
  *     exactly the row the caller meant to write, and repeating the same `put` skips it
  *     (`skippedUnchanged`). The caller simply retries the batch.
  *   - Rows are stored and returned UNCHANGED, including non-CONVERGED community and bridge rows;
  *     see [[ResearcherWindowMetrics]] for how those stay distinguishable.
  *   - This is a materialised read model of an immutable export, not disposable data: no expiry.
  */
trait ResearcherMetricCache:
  def put(
      sourceExportRunId: RunId,
      rows: Vector[ResearcherMetricRow]
  ): Either[PortError, MetricPutResult]

  def get(
      sourceExportRunId: RunId,
      researcherId: ResearcherId,
      windowKey: WindowKey
  ): Either[PortError, Option[ResearcherWindowMetrics]]

  /** The views of at most [[ResearcherMetricCache.MaxBatchGet]] distinct researchers in one window,
    * in the order of `researcherIds`; a researcher without any row is omitted.
    */
  def getMany(
      sourceExportRunId: RunId,
      researcherIds: Vector[ResearcherId],
      windowKey: WindowKey
  ): Either[PortError, Retrieved[ResearcherWindowMetrics]]

object ResearcherMetricCache:
  val MaxBatchGet = 100
  val MaxBatchPut = 1000

  /** `Rejected` unless the batch is 1..[[MaxBatchPut]] rows, all of `sourceExportRunId`, with no
    * `(researcher, window, kind)` key twice.
    */
  def checkPut(
      sourceExportRunId: RunId,
      rows: Vector[ResearcherMetricRow]
  ): Either[PortError, Vector[ResearcherMetricRow]] =
    if rows.isEmpty || rows.size > MaxBatchPut then
      Left(PortError.Rejected("BATCH_OUT_OF_RANGE", s"a batch has 1..$MaxBatchPut rows"))
    else
      ResearcherWindowMetrics
        .compose(sourceExportRunId, rows)
        .left
        .map(PortError.rejected)
        .map(_ => rows)

  /** `Rejected` unless 1..[[MaxBatchGet]] distinct researcher IDs are asked for. */
  def checkGetMany(ids: Vector[ResearcherId]): Either[PortError, Vector[ResearcherId]] =
    if ids.isEmpty || ids.size > MaxBatchGet then
      Left(PortError.Rejected("BATCH_OUT_OF_RANGE", s"1..$MaxBatchGet researcher IDs"))
    else if ids.distinct.size != ids.size then
      Left(PortError.Rejected("DUPLICATE_KEY", "a researcher ID is asked for twice"))
    else Right(ids)
