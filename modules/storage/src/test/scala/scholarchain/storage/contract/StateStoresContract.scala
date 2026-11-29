package scholarchain.storage.contract

import scholarchain.core.config.DynamoTablesConfig
import scholarchain.core.enums.{CommunityStatus, RunStepStatus}
import scholarchain.core.model.{ResearcherMetricRow, RunLedgerEntry}
import scholarchain.core.port.{MetricPutResult, PortError, ResearcherMetricCache, WriteOutcome}
import scholarchain.storage.dynamo.{DynamoClient, DynamoItemStore, DynamoLayout, StateStores}
import scholarchain.storage.memory.InMemoryState
import scholarchain.storage.testkit.{DynamoEmulator, FakeTicker, Samples, SteppingClock, TestKit}
import scholarchain.storage.testkit.TestKit.right

/** The backend of a state-store contract run: the six stores over the fake or over DynamoDB. */
trait StateBackend:
  def stores(clock: SteppingClock): StateStores

trait InMemoryBackend extends StateBackend:
  def stores(clock: SteppingClock): StateStores = InMemoryState.stores(clock, FakeTicker())

object DynamoBackend:
  val Tables: DynamoTablesConfig = DynamoTablesConfig(
    "sample-run-ledger",
    "sample-artifact-registry",
    "sample-evidence",
    "sample-entity-link-cache",
    "sample-query-sessions",
    "sample-researcher-metrics"
  )

  /** An emulator with the six tables of the layout (the ledger with its GSI). */
  def emulator(): DynamoEmulator =
    val e = DynamoEmulator()
    DynamoLayout.Tables.foreach { spec =>
      val name = DynamoLayout.tableName(Tables, spec.configKey).get
      e.createTable(name, spec.gsi.map(g => g.name -> g.keyAttribute))
    }
    e

  def stores(e: DynamoEmulator, clock: SteppingClock): StateStores =
    val client = DynamoClient(TestKit.http(e, "dynamodb"), e.endpoint, TestKit.quickRetry)
    StateStores.over(DynamoItemStore(client), Tables, clock, FakeTicker())

trait DynamoBackend extends StateBackend:
  def stores(clock: SteppingClock): StateStores =
    DynamoBackend.stores(DynamoBackend.emulator(), clock)

abstract class StateContract extends munit.FunSuite with StateBackend:
  protected def clock(): SteppingClock = SteppingClock(TestKit.T0)

  protected def rejected(r: Either[PortError, Any], code: String): Unit = r match
    case Left(PortError.Rejected(c, _)) if c == code => ()
    case other => fail(s"expected Rejected($code), got $other")

  protected def failsWith(r: Either[PortError, Any], errorCode: String): Unit = r match
    case Left(e) if e.errorCode == errorCode => ()
    case other                               => fail(s"expected $errorCode, got $other")

// ---------------------------------------------------------------- RunLedger

abstract class RunLedgerContract extends StateContract:
  import Samples.{ledgerStarted, ledgerSucceeded}

  test("ledger: begin creates, repeats as same content, and conflicts on another content hash") {
    val ledger = stores(clock()).runLedger
    assertEquals(ledger.begin(ledgerStarted), Right(WriteOutcome.Created))
    assertEquals(ledger.begin(ledgerStarted), Right(WriteOutcome.AlreadyPresentSameContent))
    val other = ledgerStarted.copy(contentHash = "sha256:" + "a" * 64)
    assertEquals(
      ledger.begin(other),
      Right(WriteOutcome.ConflictDifferentContent(ledgerStarted.contentHash))
    )
    assertEquals(
      ledger.get(ledgerStarted.runId, ledgerStarted.step, ledgerStarted.loadKey),
      Right(Some(ledgerStarted))
    )
  }

  test("ledger: an entry round-trips unchanged and an unknown key is None") {
    val ledger = stores(clock()).runLedger
    val entry = ledgerStarted.copy(counts = Map("b" -> 2L, "a" -> 1L), retries = 3)
    right(ledger.begin(entry))
    assertEquals(ledger.get(entry.runId, entry.step, entry.loadKey), Right(Some(entry)))
    assertEquals(ledger.get(entry.runId, entry.step, "another-table"), Right(None))
    assertEquals(ledger.get(Samples.otherRun, entry.step, entry.loadKey), Right(None))
  }

  test("ledger: finish replaces at the expected version and a retried finish is a success") {
    val ledger = stores(clock()).runLedger
    right(ledger.begin(ledgerStarted))
    assertEquals(ledger.finish(ledgerSucceeded, 1), Right(ledgerSucceeded))
    // the same request again (its acknowledgement was lost): the stored entry, not an error
    assertEquals(ledger.finish(ledgerSucceeded, 1), Right(ledgerSucceeded))
    assertEquals(
      ledger.get(ledgerStarted.runId, ledgerStarted.step, ledgerStarted.loadKey),
      Right(Some(ledgerSucceeded))
    )
  }

  test("ledger: finish refuses a stale version, a missing entry and a forbidden transition") {
    val ledger = stores(clock()).runLedger
    failsWith(ledger.finish(ledgerSucceeded, 1), "NOT_FOUND")
    right(ledger.begin(ledgerStarted))
    failsWith(ledger.finish(ledgerSucceeded.copy(version = 6), 5), "CONDITION_FAILED")
    // STARTED -> STARTED with the same attempt is refused by RunLedgerEntry.checkFinish
    failsWith(ledger.finish(ledgerStarted.copy(version = 2), 1), "REJECTED")
    right(ledger.finish(ledgerSucceeded, 1))
    // a SUCCEEDED entry is final
    val failed =
      ledgerSucceeded.copy(status = RunStepStatus.FAILED, failures = Vector("x"), version = 3)
    failsWith(ledger.finish(failed, 2), "REJECTED")
  }

  test("ledger: succeededWithContent finds only a SUCCEEDED entry of the same content") {
    val ledger = stores(clock()).runLedger
    val (step, key, hash) = (ledgerStarted.step, ledgerStarted.loadKey, ledgerStarted.contentHash)
    assertEquals(ledger.succeededWithContent(step, key, hash), Right(None))
    right(ledger.begin(ledgerStarted))
    assertEquals(ledger.succeededWithContent(step, key, hash), Right(None))
    right(ledger.finish(ledgerSucceeded, 1))
    assertEquals(ledger.succeededWithContent(step, key, hash), Right(Some(ledgerSucceeded)))
    assertEquals(ledger.succeededWithContent(step, key, "sha256:" + "a" * 64), Right(None))
    assertEquals(ledger.succeededWithContent(step, "another-table", hash), Right(None))
  }

  test("ledger: an invalid entry is rejected and never stored") {
    val ledger = stores(clock()).runLedger
    val invalid: RunLedgerEntry = ledgerStarted.copy(loadKey = "has a space")
    failsWith(ledger.begin(invalid), "REJECTED")
    val longStep = ledgerStarted.copy(step = "a" * 129)
    failsWith(ledger.begin(longStep), "REJECTED")
  }

final class InMemoryRunLedgerContractSuite extends RunLedgerContract with InMemoryBackend
final class DynamoRunLedgerContractSuite extends RunLedgerContract with DynamoBackend

// ---------------------------------------------------------------- ArtifactRegistry

abstract class ArtifactRegistryContract extends StateContract:
  import Samples.artifact

  test("artifacts: register is create-only and idempotent; another record is a conflict") {
    val registry = stores(clock()).artifacts
    assertEquals(registry.register(artifact), Right(WriteOutcome.Created))
    assertEquals(registry.register(artifact), Right(WriteOutcome.AlreadyPresentSameContent))
    registry.register(artifact.copy(sizeBytes = 1)) match
      case Right(WriteOutcome.ConflictDifferentContent(h)) => assert(h.startsWith("sha256:"))
      case other => fail(s"expected a conflict, got $other")
    assertEquals(registry.byRun(artifact.runId), Right(Vector(artifact)))
  }

  test("artifacts: byRun returns the run's records by s3Uri and nothing of another run") {
    val registry = stores(clock()).artifacts
    val uris = Vector(
      "s3://sample-graph/graph/b",
      "s3://sample-graph/graph/a",
      "s3://sample-graph/curated/z"
    )
    uris.foreach(u => right(registry.register(artifact.copy(s3Uri = u))))
    right(registry.register(artifact.copy(runId = Samples.loadRun, sourceRunId = None)))
    assertEquals(right(registry.byRun(artifact.runId)).map(_.s3Uri), uris.sorted)
    assertEquals(registry.byRun(Samples.otherRun), Right(Vector.empty))
  }

  test("artifacts: a URI longer than a sort key is stored under its derived key") {
    val registry = stores(clock()).artifacts
    val long = artifact.copy(s3Uri = "s3://sample-graph/" + ("k" * 1020))
    assert(long.s3Uri.length > 1024)
    assertEquals(registry.register(long), Right(WriteOutcome.Created))
    assertEquals(registry.byRun(long.runId), Right(Vector(long)))
  }

  test("artifacts: an invalid record is rejected") {
    failsWith(
      stores(clock()).artifacts.register(artifact.copy(s3Uri = "http://not-s3/x")),
      "REJECTED"
    )
  }

final class InMemoryArtifactRegistryContractSuite
    extends ArtifactRegistryContract
    with InMemoryBackend
final class DynamoArtifactRegistryContractSuite extends ArtifactRegistryContract with DynamoBackend

// ---------------------------------------------------------------- EvidenceStore

abstract class EvidenceStoreContract extends StateContract:
  test("evidence: a bundle round-trips, repeats as same content and conflicts when different") {
    val evidence = stores(clock()).evidence
    val bundle = Samples.bundle("bundle:sample-1")
    assertEquals(evidence.putBundle(bundle), Right(WriteOutcome.Created))
    assertEquals(evidence.putBundle(bundle), Right(WriteOutcome.AlreadyPresentSameContent))
    assertEquals(evidence.getBundle(bundle.bundleId), Right(Some(bundle)))
    evidence.putBundle(Samples.bundle("bundle:sample-1", score = 0.5)) match
      case Right(WriteOutcome.ConflictDifferentContent(_)) => ()
      case other => fail(s"expected a conflict, got $other")
    assertEquals(evidence.getBundle(bundle.bundleId), Right(Some(bundle)))
    assertEquals(evidence.getBundle(Samples.ref("bundle:none")), Right(None))
  }

  test("evidence: a bundle too large for one item is refused, not truncated") {
    val evidence = stores(clock()).evidence
    val item = Samples.metricEvidence.copy(sourceUri = "s3://sample-graph/" + ("x" * 400000))
    val big = Samples.bundle("bundle:big").copy(graphEvidence = Vector(item))
    rejected(evidence.putBundle(big), "ITEM_TOO_LARGE")
    assertEquals(evidence.getBundle(big.bundleId), Right(None))
  }

final class InMemoryEvidenceStoreContractSuite extends EvidenceStoreContract with InMemoryBackend
final class DynamoEvidenceStoreContractSuite extends EvidenceStoreContract with DynamoBackend

// ---------------------------------------------------------------- EntityLinkCache

abstract class EntityLinkCacheContract extends StateContract:
  import Samples.entityLink

  test("entity links: put then get; the last writer wins; another run or name is absent") {
    val cache = stores(clock()).entityLinks
    assertEquals(cache.put(entityLink), Right(()))
    assertEquals(cache.get(entityLink.graphRunId, entityLink.nameKey), Right(Some(entityLink)))
    val replaced = entityLink.copy(candidates = Vector.empty, truncated = true)
    assertEquals(cache.put(replaced), Right(()))
    assertEquals(cache.get(entityLink.graphRunId, entityLink.nameKey), Right(Some(replaced)))
    assertEquals(cache.get(Samples.otherRun, entityLink.nameKey), Right(None))
    assertEquals(cache.get(entityLink.graphRunId, "someone else"), Right(None))
  }

  test("entity links: an expired entry is absent even though the store still holds it") {
    val c = clock()
    val cache = stores(c).entityLinks
    right(cache.put(entityLink))
    c.advanceSeconds(3599)
    assert(right(cache.get(entityLink.graphRunId, entityLink.nameKey)).isDefined)
    c.advanceSeconds(1)
    assertEquals(cache.get(entityLink.graphRunId, entityLink.nameKey), Right(None))
  }

  test(
    "entity links: the longest name key (256 three-byte characters = 768 bytes) is a valid key"
  ) {
    val cache = stores(clock()).entityLinks
    val entry = entityLink.copy(nameKey = "€" * 256)
    assertEquals(entry.nameKey.length, 256)
    assertEquals(cache.put(entry), Right(()))
    assertEquals(cache.get(entry.graphRunId, entry.nameKey), Right(Some(entry)))
  }

  test("entity links: an invalid entry or name key is rejected") {
    val cache = stores(clock()).entityLinks
    failsWith(cache.put(entityLink.copy(nameKey = " ")), "REJECTED")
    failsWith(
      cache.put(entityLink.copy(expiresAtEpochSeconds = entityLink.resolvedAtEpochSeconds)),
      "REJECTED"
    )
    failsWith(cache.get(entityLink.graphRunId, "x" * 257), "REJECTED")
  }

final class InMemoryEntityLinkCacheContractSuite
    extends EntityLinkCacheContract
    with InMemoryBackend
final class DynamoEntityLinkCacheContractSuite extends EntityLinkCacheContract with DynamoBackend

// ---------------------------------------------------------------- QuerySessionStore

abstract class QuerySessionContract extends StateContract:
  import Samples.{nextTurn, session}

  test("sessions: create is conditional; the same session repeats; another one conflicts") {
    val sessions = stores(clock()).sessions
    assertEquals(sessions.create(session), Right(WriteOutcome.Created))
    assertEquals(sessions.create(session), Right(WriteOutcome.AlreadyPresentSameContent))
    sessions.create(session.copy(graphRunId = Samples.otherRun)) match
      case Right(WriteOutcome.ConflictDifferentContent(_)) => ()
      case other => fail(s"expected a conflict, got $other")
    assertEquals(sessions.get(session.sessionId), Right(Some(session)))
    rejected(sessions.create(nextTurn(session, 1)), "INVALID_VERSION")
  }

  test("sessions: update needs the expected version; a retried update is a success") {
    val sessions = stores(clock()).sessions
    right(sessions.create(session))
    val v2 = nextTurn(session, 1)
    assertEquals(sessions.update(v2, 1), Right(v2))
    assertEquals(sessions.update(v2, 1), Right(v2))
    assertEquals(sessions.get(session.sessionId), Right(Some(v2)))
    // a second writer that still believes in version 1
    val competing = nextTurn(session, 2)
    failsWith(sessions.update(competing, 1), "CONDITION_FAILED")
    val v3 = nextTurn(v2, 3)
    assertEquals(sessions.update(v3, 2), Right(v3))
  }

  test("sessions: update refuses a missing session and a change that is not append-only") {
    val sessions = stores(clock()).sessions
    failsWith(sessions.update(nextTurn(session, 1), 1), "NOT_FOUND")
    right(sessions.create(session))
    val rewritten = nextTurn(session, 1).copy(turns = Vector.empty)
    failsWith(sessions.update(rewritten, 1), "REJECTED")
  }

  test("sessions: an expired session is absent for get and update, and may be created again") {
    val c = clock()
    val sessions = stores(c).sessions
    right(sessions.create(session))
    c.advanceSeconds(1800)
    assertEquals(sessions.get(session.sessionId), Right(None))
    failsWith(sessions.update(nextTurn(session, 1), 1), "NOT_FOUND")
    val again = session.copy(
      createdAtEpochSeconds = session.createdAtEpochSeconds + 1800,
      updatedAtEpochSeconds = session.updatedAtEpochSeconds + 1800,
      expiresAtEpochSeconds = session.expiresAtEpochSeconds + 1800,
      turns = Vector.empty
    )
    assertEquals(sessions.create(again), Right(WriteOutcome.Created))
    assertEquals(sessions.get(session.sessionId), Right(Some(again)))
  }

final class InMemoryQuerySessionContractSuite extends QuerySessionContract with InMemoryBackend
final class DynamoQuerySessionContractSuite extends QuerySessionContract with DynamoBackend

// ---------------------------------------------------------------- ResearcherMetricCache

abstract class ResearcherMetricCacheContract extends StateContract:
  import Samples.{early, exportRun, late, metricRows, researcherIds}

  test("metrics: put writes, repeats as skippedUnchanged, and get returns the rows unchanged") {
    val cache = stores(clock()).metrics
    val rows = metricRows(researcherIds(0), early)
    assertEquals(cache.put(exportRun, rows), Right(MetricPutResult(5, 0)))
    assertEquals(cache.put(exportRun, rows), Right(MetricPutResult(0, 5)))
    val view = right(cache.get(exportRun, researcherIds(0), early)).get
    assertEquals(view.rows.toSet, rows.toSet)
    assertEquals(view.sourceExportRunId, exportRun)
    assertEquals(cache.get(exportRun, researcherIds(0), late), Right(None))
    assertEquals(cache.get(exportRun, researcherIds(1), early), Right(None))
    assertEquals(cache.get(Samples.otherRun, researcherIds(0), early), Right(None))
  }

  test("metrics: a different row under an existing key is ConditionFailed and overwrites nothing") {
    val cache = stores(clock()).metrics
    val rows = metricRows(researcherIds(0), early)
    right(cache.put(exportRun, rows))
    val changed = ResearcherMetricRow.Metrics(
      Samples.metrics(researcherIds(0), early).copy(identityConfidence = 0.8)
    )
    failsWith(cache.put(exportRun, Vector(changed)), "CONDITION_FAILED")
    assertEquals(right(cache.get(exportRun, researcherIds(0), early)).get.rows.toSet, rows.toSet)
  }

  test(
    "metrics: non-CONVERGED community and bridge rows are stored, returned and distinguishable"
  ) {
    val cache = stores(clock()).metrics
    val rows = metricRows(researcherIds(2), early, CommunityStatus.CAP_REACHED)
    assertEquals(cache.put(exportRun, rows), Right(MetricPutResult(5, 0)))
    val view = right(cache.get(exportRun, researcherIds(2), early)).get
    assertEquals(view.rows.toSet, rows.toSet)
    assertEquals(view.communityStatus, Some(CommunityStatus.CAP_REACHED))
    assert(view.community.isDefined && view.bridge.isDefined)
    assertEquals(view.acceptedCommunity, None)
    assertEquals(view.acceptedBridge, None)
  }

  test("metrics: windows and kinds are separate keys; a partial set is a partial view") {
    val cache = stores(clock()).metrics
    right(cache.put(exportRun, metricRows(researcherIds(0), early).take(2)))
    right(cache.put(exportRun, metricRows(researcherIds(0), late)))
    val partial = right(cache.get(exportRun, researcherIds(0), early)).get
    assertEquals(partial.rows.size, 2)
    assertEquals(partial.kCore, None)
    assertEquals(right(cache.get(exportRun, researcherIds(0), late)).get.rows.size, 5)
  }

  test("metrics: getMany answers in request order and omits researchers without rows") {
    val cache = stores(clock()).metrics
    right(
      cache.put(
        exportRun,
        metricRows(researcherIds(0), early) ++ metricRows(researcherIds(3), early)
      )
    )
    val asked = Vector(researcherIds(3), researcherIds(1), researcherIds(0))
    val got = right(cache.getMany(exportRun, asked, early))
    assertEquals(got.items.map(_.researcherId), Vector(researcherIds(3), researcherIds(0)))
    assertEquals(got.producingRunId, exportRun)
    assertEquals(got.truncated, false)
    assert(scholarchain.core.port.Retrieved.validTemplateId(got.templateId))
  }

  test("metrics: batch bounds, duplicate keys and rows of another run are rejected") {
    val cache = stores(clock()).metrics
    val rows = metricRows(researcherIds(0), early)
    rejected(cache.put(exportRun, Vector.empty), "BATCH_OUT_OF_RANGE")
    failsWith(cache.put(exportRun, rows ++ rows.take(1)), "REJECTED")
    failsWith(cache.put(Samples.otherRun, rows), "REJECTED")
    rejected(cache.getMany(exportRun, Vector.empty, early), "BATCH_OUT_OF_RANGE")
    rejected(
      cache.getMany(exportRun, Vector(researcherIds(0), researcherIds(0)), early),
      "DUPLICATE_KEY"
    )
    val tooMany = Vector.fill(ResearcherMetricCache.MaxBatchGet + 1)(researcherIds(0))
    rejected(cache.getMany(exportRun, tooMany, early), "BATCH_OUT_OF_RANGE")
    assertEquals(cache.get(exportRun, researcherIds(0), early), Right(None))
  }

final class InMemoryResearcherMetricCacheContractSuite
    extends ResearcherMetricCacheContract
    with InMemoryBackend
final class DynamoResearcherMetricCacheContractSuite
    extends ResearcherMetricCacheContract
    with DynamoBackend
