package scholarchain.storage.live

import scholarchain.core.aws.Clock
import scholarchain.core.config.ConfigSection
import scholarchain.core.enums.{RunStepStatus, SourceType}
import scholarchain.core.id.{RunId, SessionId}
import scholarchain.core.model.{ResearcherMetricRow, RunLedgerEntry}
import scholarchain.core.port.{PortError, WriteOutcome}
import scholarchain.core.provenance.Provenance
import scholarchain.storage.StorageFactory
import scholarchain.storage.aws.Sleeper
import scholarchain.storage.dynamo.{DynamoClient, DynamoLayout, StateStores}
import scholarchain.storage.testkit.Samples
import scholarchain.storage.testkit.TestKit.right

/** LIVE DynamoDB integration (tier `dynamodb`). NEVER RUN so far; skipped unless enabled (see
  * [[LiveKit]]).
  *
  * BOUNDS: at most 60 items (the suite writes 5), at most 200 requests, the transport deadline of
  * [[LiveKit.SuiteDeadlineMs]]. The items are small fixture records, expected to be well under 4 KB
  * each; their size is NOT measured or enforced by the suite. Every item key holds a FRESH run id
  * or session id, so reruns never collide. NOTHING IS DELETED: the suite prints every item key it
  * wrote or tried to write (recorded BEFORE each write). The two TTL tables expire their items by
  * themselves; the other items stay until a human removes them.
  */
class DynamoLiveIT extends munit.FunSuite:
  override def munitTimeout: scala.concurrent.duration.Duration = LiveKit.SuiteTimeout

  private val MaxItems = 60
  private val MaxRequests = 200

  private def gate(): Unit =
    val skip = LiveKit.skipReason("dynamodb")
    assume(skip.isEmpty, skip.getOrElse(""))

  private lazy val cfg = LiveKit.config(Set(ConfigSection.DYNAMO_TABLES))
  private lazy val tables = cfg.dynamoTables.get
  private lazy val written = LiveKit.Written("DynamoLiveIT")
  private lazy val (runtime, transport) =
    LiveKit.runtime(Set(DynamoClient.endpointFor(cfg.application.region).getHost), MaxRequests)
  private lazy val creds = LiveKit.credentials()
  private lazy val items = right(StorageFactory.itemStore(cfg, creds, runtime))
  private lazy val stores: StateStores = right(StorageFactory.stateStores(cfg, creds, runtime))

  // fresh, never reused identifiers: the "export run" of the metric rows is a fresh run too
  private lazy val loadRun: RunId = RunId.fresh()
  private lazy val exportRun: RunId = RunId.fresh()
  private lazy val upstreamRun: RunId = RunId.fresh()

  private def wrote(table: String, pk: String, sk: String): Unit =
    written.add("dynamodb-item", s"$table pk=$pk sk=$sk")
    assert(written.size <= MaxItems, "the suite's item cap")

  override def afterAll(): Unit =
    if LiveKit.skipReason("dynamodb").isEmpty then
      written.print()
      println(s"LIVE-WROTE DynamoLiveIT: ${transport.requests} requests sent (cap $MaxRequests)")

  private def ledgerEntry(hash: String): RunLedgerEntry =
    RunLedgerEntry(
      loadRun,
      "storage.load.live-it",
      1,
      "live-it",
      hash,
      RunStepStatus.STARTED,
      Map.empty,
      0,
      Vector.empty,
      1,
      Provenance(
        SourceType.SCHOLARCHAIN,
        inputRunIds = Vector(exportRun),
        step = "storage.load.live-it",
        stepVersion = "live-it-v1",
        runId = loadRun
      )
    )

  private val Hash = "sha256:" + "a" * 64

  test(
    "LIVE dynamodb: ledger create-only, idempotent begin, conflict, versioned finish, read-back"
  ) {
    gate()
    val started = ledgerEntry(Hash)
    wrote(tables.runLedger, loadRun.value, RunLedgerEntry.sortKey(started.step, started.loadKey))
    assertEquals(stores.runLedger.begin(started), Right(WriteOutcome.Created))
    assertEquals(stores.runLedger.begin(started), Right(WriteOutcome.AlreadyPresentSameContent))
    stores.runLedger.begin(ledgerEntry("sha256:" + "b" * 64)) match
      case Right(WriteOutcome.ConflictDifferentContent(existing)) => assertEquals(existing, Hash)
      case other => fail(s"expected a content conflict, got $other")
    val done = started.copy(status = RunStepStatus.SUCCEEDED, version = 2)
    assertEquals(stores.runLedger.finish(done, expectedVersion = 1), Right(done))
    // a stale writer loses: the stored version is no longer the expected one
    val stale = started.copy(status = RunStepStatus.FAILED, failures = Vector("X"), version = 2)
    assert(stores.runLedger.finish(stale, expectedVersion = 1).isLeft)
    assertEquals(stores.runLedger.get(loadRun, started.step, started.loadKey), Right(Some(done)))
  }

  test("LIVE dynamodb: the GSI finds the succeeded entry (bounded wait for index lag)") {
    gate()
    val entry = ledgerEntry(Hash)
    // at most 20 polls, 500 ms apart: a GSI is eventually consistent
    val found = Iterator
      .continually {
        val r = right(stores.runLedger.succeededWithContent(entry.step, entry.loadKey, Hash))
        if r.isEmpty then Sleeper.thread.sleepMs(500)
        r
      }
      .take(20)
      .collectFirst { case Some(e) => e }
    assert(found.exists(e => e.status == RunStepStatus.SUCCEEDED), "not visible within 10 s")
    // every match proves the same thing; any run that succeeded with this content may be returned
    assert(found.exists(_.contentHash == Hash))
  }

  test("LIVE dynamodb: metric rows conditional put, idempotent re-put, conflict, read-back") {
    gate()
    val provenance = Samples.spark.copy(runId = exportRun, inputRunIds = Vector(upstreamRun))
    val id = Samples.researcherIds(0)
    val rows = Vector[ResearcherMetricRow](
      ResearcherMetricRow.Metrics(Samples.metrics(id, Samples.early).copy(provenance = provenance)),
      ResearcherMetricRow.Core(Samples.kCore(id, Samples.early).copy(provenance = provenance))
    )
    rows.foreach { r =>
      wrote(
        tables.researcherMetrics,
        DynamoLayout.metricPk(exportRun, id),
        DynamoLayout.metricSk(Samples.early, r.kind)
      )
    }
    val first = right(stores.metrics.put(exportRun, rows))
    assertEquals((first.written, first.skippedUnchanged), (2, 0))
    val again = right(stores.metrics.put(exportRun, rows))
    assertEquals((again.written, again.skippedUnchanged), (0, 2))
    val changed = ResearcherMetricRow.Core(
      Samples.kCore(id, Samples.early).copy(degree = 5, provenance = provenance)
    )
    stores.metrics.put(exportRun, Vector(changed)) match
      case Left(_: PortError.ConditionFailed) => ()
      case other => fail(s"a different row under an existing key must fail, got $other")
    val view = right(stores.metrics.get(exportRun, id, Samples.early)).get
    assertEquals(view.rows.toSet, rows.toSet, "nothing was overwritten")
  }

  test("LIVE dynamodb: the two TTL tables carry the TTL attribute as a Number of epoch seconds") {
    gate()
    val now = Clock.system.now().getEpochSecond
    val link = Samples.entityLink.copy(
      graphRunId = loadRun,
      resolvedAtEpochSeconds = now,
      expiresAtEpochSeconds = now + 600
    )
    val (linkPk, linkSk) = DynamoLayout.entityLinkKey(loadRun, link.nameKey)
    wrote(tables.entityLinkCache, linkPk, linkSk)
    right(stores.entityLinks.put(link))
    val storedLink = right(items.get(tables.entityLinkCache, linkPk, linkSk)).get
    assertEquals(storedLink.long(DynamoLayout.ExpiresAt), Some(now + 600))
    assertEquals(right(stores.entityLinks.get(loadRun, link.nameKey)), Some(link))

    val sessionId = SessionId.fresh()
    val session = Samples.session.copy(
      sessionId = sessionId,
      graphRunId = loadRun,
      turns = Vector.empty,
      createdAtEpochSeconds = now,
      updatedAtEpochSeconds = now,
      expiresAtEpochSeconds = now + 600
    )
    val (sessionPk, sessionSk) = DynamoLayout.sessionKey(sessionId)
    wrote(tables.querySessions, sessionPk, sessionSk)
    assertEquals(stores.sessions.create(session), Right(WriteOutcome.Created))
    val storedSession = right(items.get(tables.querySessions, sessionPk, sessionSk)).get
    assertEquals(storedSession.long(DynamoLayout.ExpiresAt), Some(now + 600))
    assertEquals(stores.sessions.create(session), Right(WriteOutcome.AlreadyPresentSameContent))
    // the tables WITHOUT a TTL carry no such attribute
    val ledger = right(
      items.get(
        tables.runLedger,
        loadRun.value,
        RunLedgerEntry.sortKey("storage.load.live-it", "live-it")
      )
    )
    assert(ledger.forall(_.long(DynamoLayout.ExpiresAt).isEmpty))
  }

  test("LIVE dynamodb: the suite stayed inside its bounds") {
    gate()
    assert(written.size <= MaxItems, s"${written.size} items")
    assert(transport.requests <= MaxRequests, s"${transport.requests} requests")
  }
