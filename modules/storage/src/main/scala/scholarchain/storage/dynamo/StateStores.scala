package scholarchain.storage.dynamo

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.aws.Clock
import scholarchain.core.config.DynamoTablesConfig
import scholarchain.core.enums.{ResearcherMetricKind, RunStepStatus}
import scholarchain.core.id.{CodePointOrder, Hashing, ResearcherId, RunId, SessionId, StableRef}
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.{
  ArtifactRecord,
  BridgeMeasure,
  CollaborationMetrics,
  CommunityMembership,
  ComponentMembership,
  EntityLinkEntry,
  EvidenceBundle,
  KCore,
  QuerySession,
  ResearcherMetricRow,
  ResearcherWindowMetrics,
  RunLedgerEntry
}
import scholarchain.core.port.{
  ArtifactRegistry,
  EntityLinkCache,
  EvidenceStore,
  MetricPutResult,
  PortError,
  QuerySessionStore,
  ResearcherMetricCache,
  Retrieved,
  RunLedger,
  VersionedWrite,
  WriteOutcome
}
import scholarchain.core.time.WindowKey
import scholarchain.storage.aws.Ticker

// The six state stores, written ONCE against `ItemStore` (DynamoDB or in-memory). Key layout,
// attributes and conditions: `DynamoLayout`. Decisions: the core helpers (`RunLedger.decideFinish`,
// `QuerySessionStore.decideUpdate`, `ResearcherMetricCache.checkPut` ...), so the fake (the same
// classes over `InMemoryItemStore`) and the live adapter cannot diverge.

/** Record <-> item helpers shared by the stores. */
object StateRecords:
  import DynamoLayout as L

  /** The canonical wire line; an invalid record is `Rejected` (it is never stored). */
  def encode[T](value: T)(using RecordCodec[T]): Either[PortError, String] =
    Wire.encode(value).left.map(PortError.rejected)

  /** The record of a stored item. A missing `record` attribute, one of the wrong type or a line
    * that does not decode is `Malformed`; the text names finding CODES only, never stored content.
    */
  def decode[T](item: Item, what: String)(using RecordCodec[T]): Either[PortError, T] =
    item.attrs.get(L.Record) match
      case None            => Left(PortError.Malformed(s"stored $what has no record attribute"))
      case Some(Attr.S(l)) =>
        Wire.decode[T](l).left.map { fs =>
          val codes = fs.map(_.code.toString).distinct.sorted.take(4).mkString(",")
          PortError.Malformed(s"stored $what does not decode ($codes)")
        }
      case Some(_) => Left(PortError.Malformed(s"stored $what has a record of the wrong type"))

  def line(item: Item): Option[String] = item.string(L.Record)

  /** `sha256:<hex>` of a canonical line: the `existingHash` reported for a conflicting record. */
  def lineHash(line: String): String = "sha256:" + Hashing.sha256Hex(line.getBytes(UTF_8))

  def base[T](line: String)(using codec: RecordCodec[T]): Map[String, Attr] =
    Map(L.Record -> Attr.S(line), L.SchemaVersion -> Attr.S(codec.schemaVersion.value))

  /** Create-only write of `item`: `Created`; when the key exists, `AlreadyPresentSameContent` iff
    * the stored line equals the new line, else `ConflictDifferentContent(hash of the stored line)`.
    */
  def createOnly(
      items: ItemStore,
      table: String,
      item: Item,
      condition: PutCondition,
      what: String
  ): Either[PortError, WriteOutcome] =
    items.put(table, item, condition).flatMap {
      case PutResult.Applied         => Right(WriteOutcome.Created)
      case PutResult.ConditionFailed =>
        items.get(table, item.pk, item.sk).flatMap {
          case None         => Left(PortError.ConditionFailed(s"$what vanished during a create"))
          case Some(stored) =>
            line(stored) match
              case None    => Left(PortError.Malformed(s"stored $what has no record attribute"))
              case Some(l) =>
                if line(item).contains(l) then Right(WriteOutcome.AlreadyPresentSameContent)
                else Right(WriteOutcome.ConflictDifferentContent(lineHash(l)))
        }
    }

/** [[RunLedger]] (table `runLedger`). */
final class RunLedgerStore(items: ItemStore, table: String) extends RunLedger:
  import DynamoLayout as L
  import StateRecords.*

  private val what = "run ledger entry"

  private def itemOf(e: RunLedgerEntry, line: String): Item =
    val (pk, sk) = L.ledgerKey(e.runId, e.step, e.loadKey)
    val succeeded =
      if e.status == RunStepStatus.SUCCEEDED then
        Map(
          L.SucceededContentKey ->
            Attr.S(RunLedgerEntry.contentKey(e.step, e.loadKey, e.contentHash))
        )
      else Map.empty
    Item(
      pk,
      sk,
      base[RunLedgerEntry](line) ++ succeeded ++ Map(
        L.Version -> Attr.n(e.version),
        L.Status -> Attr.S(e.status.toString),
        L.ContentHash -> Attr.S(e.contentHash)
      )
    )

  private def read(item: Item): Either[PortError, RunLedgerEntry] =
    decode[RunLedgerEntry](item, what).flatMap { e =>
      if L.ledgerKey(e.runId, e.step, e.loadKey) != (item.pk, item.sk) then
        Left(PortError.Malformed(s"stored $what is under another key"))
      else if !item.long(L.Version).contains(e.version) then
        Left(PortError.Malformed(s"stored $what has a version attribute that is not its version"))
      else Right(e)
    }

  def begin(entry: RunLedgerEntry): Either[PortError, WriteOutcome] =
    encode(entry).flatMap { line =>
      val item = itemOf(entry, line)
      items.put(table, item, PutCondition.NotExists).flatMap {
        case PutResult.Applied         => Right(WriteOutcome.Created)
        case PutResult.ConditionFailed =>
          get(entry.runId, entry.step, entry.loadKey).flatMap {
            case None         => Left(PortError.ConditionFailed(s"$what vanished during begin"))
            case Some(stored) =>
              // the ledger's content identity is its content hash (see the RunLedger port)
              if stored.contentHash == entry.contentHash then
                Right(WriteOutcome.AlreadyPresentSameContent)
              else Right(WriteOutcome.ConflictDifferentContent(stored.contentHash))
          }
      }
    }

  def finish(entry: RunLedgerEntry, expectedVersion: Long): Either[PortError, RunLedgerEntry] =
    encode(entry).flatMap(line => finishOnce(entry, line, expectedVersion, rereads = 1))

  private def finishOnce(
      entry: RunLedgerEntry,
      line: String,
      expectedVersion: Long,
      rereads: Int
  ): Either[PortError, RunLedgerEntry] =
    get(entry.runId, entry.step, entry.loadKey).flatMap { stored =>
      RunLedger.decideFinish(stored, entry, expectedVersion) match
        case VersionedWrite.AlreadyApplied(s) => Right(s)
        case VersionedWrite.Refuse(e)         => Left(e)
        case VersionedWrite.Apply             =>
          items.put(table, itemOf(entry, line), PutCondition.VersionIs(expectedVersion)).flatMap {
            case PutResult.Applied => Right(entry)
            // the condition was lost between read and write (a concurrent writer, or this
            // write's own earlier attempt whose acknowledgement was lost): re-read and decide
            // once more, as `VersionedWrite.decide` prescribes
            case PutResult.ConditionFailed if rereads > 0 =>
              finishOnce(entry, line, expectedVersion, rereads - 1)
            case PutResult.ConditionFailed =>
              Left(PortError.ConditionFailed(s"$what: stored version is not the expected version"))
          }
    }

  def get(runId: RunId, step: String, loadKey: String): Either[PortError, Option[RunLedgerEntry]] =
    // raw caller strings: checked before a store key is derived (core `RunLedger.checkLookup`)
    RunLedger.checkLookup(step, loadKey).flatMap { _ =>
      val (pk, sk) = L.ledgerKey(runId, step, loadKey)
      items.get(table, pk, sk).flatMap {
        case None       => Right(None)
        case Some(item) => read(item).map(Some(_))
      }
    }

  def succeededWithContent(
      step: String,
      loadKey: String,
      contentHash: String
  ): Either[PortError, Option[RunLedgerEntry]] =
    // raw caller strings: checked first (core `RunLedger.checkContentLookup`)
    RunLedger.checkContentLookup(step, loadKey, contentHash).flatMap { _ =>
      val key = RunLedgerEntry.contentKey(step, loadKey, contentHash)
      items
        .queryIndex(table, L.BySucceededContent, key, RunLedgerStore.MaxIndexCandidates)
        .flatMap { found =>
          val decoded = found.map(read)
          decoded.collectFirst { case Left(e) => e } match
            case Some(e) => Left(e)
            case None    =>
              // the index is only a locator: the record itself must say SUCCEEDED for this content
              Right(decoded.collect { case Right(e) => e }.find { e =>
                e.status == RunStepStatus.SUCCEEDED && e.step == step && e.loadKey == loadKey &&
                e.contentHash == contentHash
              })
        }
    }

object RunLedgerStore:
  val MaxIndexCandidates = 5

/** [[ArtifactRegistry]] (table `artifactRegistry`). */
final class ArtifactRegistryStore(items: ItemStore, table: String) extends ArtifactRegistry:
  import DynamoLayout as L
  import StateRecords.*

  private val what = "artifact record"

  def register(record: ArtifactRecord): Either[PortError, WriteOutcome] =
    encode(record).flatMap { line =>
      val (pk, sk) = L.artifactKey(record.runId, record.s3Uri)
      val item = Item(pk, sk, base[ArtifactRecord](line) + (L.S3Uri -> Attr.S(record.s3Uri)))
      createOnly(items, table, item, PutCondition.NotExists, what)
    }

  def byRun(runId: RunId): Either[PortError, Vector[ArtifactRecord]] =
    items.query(table, runId.value, None, ArtifactRegistryStore.MaxArtifactsPerRun).flatMap {
      found =>
        val decoded = found.map { item =>
          decode[ArtifactRecord](item, what).flatMap { a =>
            if L.artifactKey(a.runId, a.s3Uri) == (item.pk, item.sk) then Right(a)
            else Left(PortError.Malformed(s"stored $what is under another key"))
          }
        }
        decoded.collectFirst { case Left(e) => e } match
          case Some(e) => Left(e)
          case None    =>
            Right(
              decoded.collect { case Right(a) => a }.sortBy(_.s3Uri)(using CodePointOrder.ordering)
            )
    }

object ArtifactRegistryStore:
  /** Bound of one `byRun` (a run registers a few artifacts per table; more is refused). */
  val MaxArtifactsPerRun = 10000

/** [[EvidenceStore]] (table `evidence`). A bundle is ONE item; a bundle whose item would exceed
  * [[ItemLimits.MaxItemBytes]] is refused with `Rejected("ITEM_TOO_LARGE")`. The port allows an
  * adapter to move such a bundle to the object store behind a reference; that is NOT built in this
  * step (where the overflow object lives is a layout decision that has not been taken).
  */
final class EvidenceBundleStore(items: ItemStore, table: String) extends EvidenceStore:
  import DynamoLayout as L
  import StateRecords.*

  private val what = "evidence bundle"

  def putBundle(bundle: EvidenceBundle): Either[PortError, WriteOutcome] =
    encode(bundle).flatMap { line =>
      val (pk, sk) = L.bundleKey(bundle.bundleId)
      createOnly(
        items,
        table,
        Item(pk, sk, base[EvidenceBundle](line)),
        PutCondition.NotExists,
        what
      )
    }

  def getBundle(bundleId: StableRef): Either[PortError, Option[EvidenceBundle]] =
    val (pk, sk) = L.bundleKey(bundleId)
    items.get(table, pk, sk).flatMap {
      case None       => Right(None)
      case Some(item) =>
        decode[EvidenceBundle](item, what).flatMap { b =>
          if b.bundleId == bundleId then Right(Some(b))
          else Left(PortError.Malformed(s"stored $what is under another key"))
        }
    }

/** [[EntityLinkCache]] (table `entityLinkCache`, TTL attribute `expiresAtEpochSeconds`). */
final class EntityLinkCacheStore(items: ItemStore, table: String, clock: Clock)
    extends EntityLinkCache:
  import DynamoLayout as L
  import StateRecords.*

  private val what = "entity link entry"

  def get(graphRunId: RunId, nameKey: String): Either[PortError, Option[EntityLinkEntry]] =
    EntityLinkEntry.nameKeyError(nameKey) match
      case Some(e) => Left(PortError.Rejected("INVALID_NAME_KEY", s"nameKey $e"))
      case None    =>
        val (pk, sk) = L.entityLinkKey(graphRunId, nameKey)
        items.get(table, pk, sk).flatMap {
          case None       => Right(None)
          case Some(item) =>
            decode[EntityLinkEntry](item, what).flatMap { e =>
              if e.graphRunId != graphRunId || e.nameKey != nameKey then
                Left(PortError.Malformed(s"stored $what is under another key"))
              // the store may still return an expired item (TTL deletion is late): honour liveAt
              else Right(Some(e).filter(_.liveAt(clock.now().getEpochSecond)))
            }
        }

  def put(entry: EntityLinkEntry): Either[PortError, Unit] =
    encode(entry).flatMap { line =>
      val (pk, sk) = L.entityLinkKey(entry.graphRunId, entry.nameKey)
      val attrs = base[EntityLinkEntry](line) + (L.ExpiresAt -> Attr.n(entry.expiresAtEpochSeconds))
      items.put(table, Item(pk, sk, attrs), PutCondition.Unconditional).map(_ => ())
    }

/** [[QuerySessionStore]] (table `querySessions`, TTL attribute `expiresAtEpochSeconds`). */
final class QuerySessionItemStore(items: ItemStore, table: String, clock: Clock)
    extends QuerySessionStore:
  import DynamoLayout as L
  import StateRecords.*

  private val what = "query session"

  private def now(): Long = clock.now().getEpochSecond

  private def itemOf(s: QuerySession, line: String): Item =
    val (pk, sk) = L.sessionKey(s.sessionId)
    Item(
      pk,
      sk,
      base[QuerySession](line) ++ Map(
        L.Version -> Attr.n(s.version),
        L.ExpiresAt -> Attr.n(s.expiresAtEpochSeconds)
      )
    )

  /** The stored session, expired or not. */
  private def stored(sessionId: SessionId): Either[PortError, Option[QuerySession]] =
    val (pk, sk) = L.sessionKey(sessionId)
    items.get(table, pk, sk).flatMap {
      case None       => Right(None)
      case Some(item) =>
        decode[QuerySession](item, what).flatMap { s =>
          if s.sessionId != sessionId then
            Left(PortError.Malformed(s"stored $what is under another key"))
          else if !item.long(L.Version).contains(s.version) ||
            !item.long(L.ExpiresAt).contains(s.expiresAtEpochSeconds)
          then Left(PortError.Malformed(s"stored $what has attributes that are not its fields"))
          else Right(Some(s))
        }
    }

  def create(session: QuerySession): Either[PortError, WriteOutcome] =
    if session.version != 1 then
      Left(PortError.Rejected("INVALID_VERSION", "a session is created with version 1"))
    else
      encode(session).flatMap { line =>
        createOnly(
          items,
          table,
          itemOf(session, line),
          PutCondition.NotExistsOrExpired(now()),
          what
        )
      }

  def get(sessionId: SessionId): Either[PortError, Option[QuerySession]] =
    val at = now()
    stored(sessionId).map(_.filter(_.liveAt(at)))

  def update(next: QuerySession, expectedVersion: Long): Either[PortError, QuerySession] =
    encode(next).flatMap(line => updateOnce(next, line, expectedVersion, rereads = 1))

  private def updateOnce(
      next: QuerySession,
      line: String,
      expectedVersion: Long,
      rereads: Int
  ): Either[PortError, QuerySession] =
    val at = now()
    stored(next.sessionId).flatMap { current =>
      QuerySessionStore.decideUpdate(current, next, expectedVersion, at) match
        case VersionedWrite.AlreadyApplied(s) => Right(s)
        case VersionedWrite.Refuse(e)         => Left(e)
        case VersionedWrite.Apply             =>
          val condition = PutCondition.VersionIsAndLive(expectedVersion, at)
          items.put(table, itemOf(next, line), condition).flatMap {
            case PutResult.Applied                        => Right(next)
            case PutResult.ConditionFailed if rereads > 0 =>
              updateOnce(next, line, expectedVersion, rereads - 1)
            case PutResult.ConditionFailed =>
              Left(PortError.ConditionFailed(s"$what: stored version is not the expected version"))
          }
    }

/** [[ResearcherMetricCache]] (table `researcherMetrics`). Rows are stored and returned UNCHANGED
  * (the item's `record` is the row's own canonical wire line), whatever their status: a
  * non-CONVERGED community or bridge row is stored like any other, stays distinguishable through
  * its own status field (also projected as the attribute `communityStatus`) and is never dropped.
  */
final class ResearcherMetricStore(
    items: ItemStore,
    table: String,
    ticker: Ticker,
    getManyDeadlineMs: Long = ResearcherMetricStore.DefaultGetManyDeadlineMs
) extends ResearcherMetricCache:
  import DynamoLayout as L
  import ResearcherMetricStore.*
  import StateRecords.*

  private val what = "researcher metric row"

  def put(
      sourceExportRunId: RunId,
      rows: Vector[ResearcherMetricRow]
  ): Either[PortError, MetricPutResult] =
    for
      checked <- ResearcherMetricCache.checkPut(sourceExportRunId, rows)
      // every row is encoded (validated) before the first write
      encoded <- sequence(checked.map(r => lineOf(r).map(r -> _)))
      result <- encoded.foldLeft[Either[PortError, MetricPutResult]](Right(MetricPutResult(0, 0))) {
        case (acc, (row, line)) => acc.flatMap(done => putOne(row, line, done))
      }
    yield result

  private def putOne(
      row: ResearcherMetricRow,
      line: String,
      done: MetricPutResult
  ): Either[PortError, MetricPutResult] =
    val item = itemOf(row, line)
    items.put(table, item, PutCondition.NotExists).flatMap {
      case PutResult.Applied         => Right(done.copy(written = done.written + 1))
      case PutResult.ConditionFailed =>
        items.get(table, item.pk, item.sk).flatMap {
          case Some(stored) if StateRecords.line(stored).contains(line) =>
            Right(done.copy(skippedUnchanged = done.skippedUnchanged + 1))
          case Some(_) =>
            Left(PortError.ConditionFailed(s"a different $what is stored under an existing key"))
          case None => Left(PortError.ConditionFailed(s"$what vanished during a put"))
        }
    }

  private def window(
      sourceExportRunId: RunId,
      researcherId: ResearcherId,
      windowKey: WindowKey
  ): Either[PortError, Option[ResearcherWindowMetrics]] =
    val pk = L.metricPk(sourceExportRunId, researcherId)
    items.query(table, pk, Some(L.metricWindowPrefix(windowKey)), MaxRowsPerWindow).flatMap {
      found =>
        sequence(found.map(rowOf)).flatMap { rows =>
          if rows.exists(r => r.researcherId != researcherId || r.windowKey != windowKey) then
            Left(PortError.Malformed(s"stored $what is under another key"))
          else
            ResearcherWindowMetrics.compose(sourceExportRunId, rows) match
              case Left(_)      => Left(PortError.Malformed(s"stored ${what}s do not compose"))
              case Right(views) => Right(views.headOption)
        }
    }

  def get(
      sourceExportRunId: RunId,
      researcherId: ResearcherId,
      windowKey: WindowKey
  ): Either[PortError, Option[ResearcherWindowMetrics]] =
    window(sourceExportRunId, researcherId, windowKey)

  def getMany(
      sourceExportRunId: RunId,
      researcherIds: Vector[ResearcherId],
      windowKey: WindowKey
  ): Either[PortError, Retrieved[ResearcherWindowMetrics]] =
    val started = ticker.nanos()
    // One query per researcher (at most 100), under ONE overall deadline on the injected ticker:
    // checked before each query, `Timeout` when passed, and nothing runs after the first failure.
    def inTime: Either[PortError, Unit] =
      if Ticker.elapsedMs(started, ticker.nanos()) > getManyDeadlineMs then
        Left(PortError.Timeout("dynamodb"))
      else Right(())
    for
      ids <- ResearcherMetricCache.checkGetMany(researcherIds)
      views <- ids
        .foldLeft[Either[PortError, Vector[Option[ResearcherWindowMetrics]]]](Right(Vector.empty)) {
          (acc, id) =>
            for
              done <- acc
              _ <- inTime
              view <- window(sourceExportRunId, id, windowKey)
            yield done :+ view
        }
    yield Retrieved(
      views.flatten,
      GetManyTemplateId,
      sourceExportRunId,
      truncated = false,
      Ticker.elapsedMs(started, ticker.nanos())
    )

  private def itemOf(row: ResearcherMetricRow, line: String): Item =
    val status = row match
      case ResearcherMetricRow.CommunityMember(r) => Some(r.status.toString)
      case ResearcherMetricRow.Bridge(r)          => Some(r.communityStatus.toString)
      case _                                      => None
    Item(
      L.metricPk(row.sourceExportRunId, row.researcherId),
      L.metricSk(row.windowKey, row.kind),
      Map(
        L.Record -> Attr.S(line),
        L.SchemaVersion -> Attr.S(row.kind.rowSchemaVersion),
        L.Kind -> Attr.S(row.kind.toString),
        L.ResearcherIdAttr -> Attr.S(row.researcherId.value),
        L.WindowKeyAttr -> Attr.S(row.windowKey.value),
        L.SourceExportRunId -> Attr.S(row.sourceExportRunId.value)
      ) ++ status.map(s => L.CommunityStatus -> Attr.S(s))
    )

  private def rowOf(item: Item): Either[PortError, ResearcherMetricRow] =
    item.string(L.Kind).flatMap(k => ResearcherMetricKind.values.find(_.toString == k)) match
      case None       => Left(PortError.Malformed(s"stored $what has no known kind attribute"))
      case Some(kind) =>
        val row: Either[PortError, ResearcherMetricRow] = kind match
          case ResearcherMetricKind.COLLABORATION_METRICS =>
            decode[CollaborationMetrics](item, what).map(ResearcherMetricRow.Metrics(_))
          case ResearcherMetricKind.COMPONENT_MEMBERSHIP =>
            decode[ComponentMembership](item, what).map(ResearcherMetricRow.Component(_))
          case ResearcherMetricKind.COMMUNITY_MEMBERSHIP =>
            decode[CommunityMembership](item, what).map(ResearcherMetricRow.CommunityMember(_))
          case ResearcherMetricKind.BRIDGE_MEASURE =>
            decode[BridgeMeasure](item, what).map(ResearcherMetricRow.Bridge(_))
          case ResearcherMetricKind.K_CORE =>
            decode[KCore](item, what).map(ResearcherMetricRow.Core(_))
        row.flatMap { r =>
          val expected =
            (L.metricPk(r.sourceExportRunId, r.researcherId), L.metricSk(r.windowKey, kind))
          if expected == (item.pk, item.sk) then Right(r)
          else Left(PortError.Malformed(s"stored $what is under another key"))
        }

object ResearcherMetricStore:
  val GetManyTemplateId = "dynamo.researcher-metrics.get-many.v1"

  /** Default overall deadline of one `getMany` (a design choice of this adapter). */
  val DefaultGetManyDeadlineMs = 30000L

  /** One window holds at most one row per kind (five); more is a corrupt partition. */
  val MaxRowsPerWindow = 16

  /** The canonical wire line of a row (the row's own record codec). */
  def lineOf(row: ResearcherMetricRow): Either[PortError, String] = row match
    case ResearcherMetricRow.Metrics(r)         => StateRecords.encode(r)
    case ResearcherMetricRow.Component(r)       => StateRecords.encode(r)
    case ResearcherMetricRow.CommunityMember(r) => StateRecords.encode(r)
    case ResearcherMetricRow.Bridge(r)          => StateRecords.encode(r)
    case ResearcherMetricRow.Core(r)            => StateRecords.encode(r)

  private[dynamo] def sequence[A](xs: Vector[Either[PortError, A]]): Either[PortError, Vector[A]] =
    xs.foldLeft[Either[PortError, Vector[A]]](Right(Vector.empty)) { (acc, x) =>
      acc.flatMap(v => x.map(v :+ _))
    }

/** The six state stores of one deployment. */
final case class StateStores(
    runLedger: RunLedger,
    artifacts: ArtifactRegistry,
    evidence: EvidenceStore,
    entityLinks: EntityLinkCache,
    sessions: QuerySessionStore,
    metrics: ResearcherMetricCache
)

object StateStores:
  /** The stores over one item store, with the configured table names. */
  def over(
      items: ItemStore,
      tables: DynamoTablesConfig,
      clock: Clock,
      ticker: Ticker
  ): StateStores =
    StateStores(
      RunLedgerStore(items, tables.runLedger),
      ArtifactRegistryStore(items, tables.artifactRegistry),
      EvidenceBundleStore(items, tables.evidence),
      EntityLinkCacheStore(items, tables.entityLinkCache, clock),
      QuerySessionItemStore(items, tables.querySessions, clock),
      ResearcherMetricStore(items, tables.researcherMetrics, ticker)
    )
