package scholarchain.storage.dynamo

import scholarchain.core.aws.HttpOutcome
import scholarchain.core.enums.{CommunityStatus, RunStepStatus}
import scholarchain.core.model.RunLedgerEntry
import scholarchain.core.port.{PortError, WriteOutcome}
import scholarchain.storage.contract.DynamoBackend
import scholarchain.storage.memory.InMemoryItemStore
import scholarchain.storage.testkit.{DynamoEmulator, FakeTicker, Samples, SteppingClock, TestKit}
import scholarchain.storage.testkit.TestKit.right

class DynamoStoresSuite extends munit.FunSuite:
  import DynamoBackend.Tables
  import Samples.{ledgerStarted, ledgerSucceeded, session}

  private def fixture(): (DynamoEmulator, StateStores, SteppingClock) =
    val emulator = DynamoBackend.emulator()
    val clock = SteppingClock(TestKit.T0)
    (emulator, DynamoBackend.stores(emulator, clock), clock)

  private def target(e: DynamoEmulator, i: Int): String =
    e.requests(i).header("x-amz-target").getOrElse("")

  // ---------------------------------------------------------------- wire shapes

  test("wire: PutItem with a create-only condition, the protocol headers and the layout keys") {
    val (emulator, stores, _) = fixture()
    right(stores.runLedger.begin(ledgerStarted))
    val req = emulator.requests.head
    assertEquals(req.method, "POST")
    assertEquals(req.uri, emulator.endpoint)
    assertEquals(req.header("x-amz-target"), Some("DynamoDB_20120810.PutItem"))
    assertEquals(req.header("content-type"), Some("application/x-amz-json-1.0"))
    assert(TestKit.signedFor(req, "dynamodb"))
    val body = TestKit.bodyJson(req)
    assertEquals(body("TableName").str, Tables.runLedger)
    assertEquals(body("ConditionExpression").str, "attribute_not_exists(#pk)")
    assertEquals(body("ExpressionAttributeNames"), ujson.Obj("#pk" -> "pk"))
    assert(!body.obj.contains("ExpressionAttributeValues"))
    val item = body("Item")
    assertEquals(item("pk"), ujson.Obj("S" -> ledgerStarted.runId.value))
    assertEquals(
      item("sk"),
      ujson.Obj("S" -> "storage.load.dynamodb|researcher_collaboration_metrics")
    )
    assertEquals(
      item("sk")("S").str,
      RunLedgerEntry.sortKey(ledgerStarted.step, ledgerStarted.loadKey)
    )
    assertEquals(item("version"), ujson.Obj("N" -> "1"))
    assertEquals(item("status"), ujson.Obj("S" -> "STARTED"))
    assertEquals(item("schemaVersion"), ujson.Obj("S" -> "run-ledger-entry-v1"))
    assert(!item.obj.contains("succeededContentKey"), "only a SUCCEEDED entry is in the index")
    assert(!item.obj.contains("expiresAtEpochSeconds"), "the ledger has no TTL")
    assert(item("record")("S").str.startsWith("""{"schemaVersion":"run-ledger-entry-v1","""))
  }

  test(
    "wire: finish reads consistently, then writes under the expected version and joins the index"
  ) {
    val (emulator, stores, _) = fixture()
    right(stores.runLedger.begin(ledgerStarted))
    emulator.requests.clear()
    right(stores.runLedger.finish(ledgerSucceeded, 1))
    assertEquals(
      (target(emulator, 0), target(emulator, 1)),
      ("DynamoDB_20120810.GetItem", "DynamoDB_20120810.PutItem")
    )
    val get = TestKit.bodyJson(emulator.requests(0))
    assertEquals(get("ConsistentRead").bool, true)
    assertEquals(get("Key")("pk"), ujson.Obj("S" -> ledgerStarted.runId.value))
    val put = TestKit.bodyJson(emulator.requests(1))
    assertEquals(put("ConditionExpression").str, "#version = :expected")
    assertEquals(put("ExpressionAttributeNames"), ujson.Obj("#version" -> "version"))
    assertEquals(put("ExpressionAttributeValues"), ujson.Obj(":expected" -> ujson.Obj("N" -> "1")))
    assertEquals(
      put("Item")("succeededContentKey")("S").str,
      RunLedgerEntry.contentKey(
        ledgerStarted.step,
        ledgerStarted.loadKey,
        ledgerStarted.contentHash
      )
    )
  }

  test("wire: succeededWithContent queries the GSI without ConsistentRead") {
    val (emulator, stores, _) = fixture()
    right(stores.runLedger.succeededWithContent("storage.load.x", "table", "sha256:" + "a" * 64))
    val body = TestKit.bodyJson(emulator.requests.head)
    assertEquals(target(emulator, 0), "DynamoDB_20120810.Query")
    assertEquals(body("IndexName").str, "bySucceededContent")
    assertEquals(body("KeyConditionExpression").str, "#gk = :gk")
    assertEquals(body("ExpressionAttributeNames"), ujson.Obj("#gk" -> "succeededContentKey"))
    assertEquals(
      body("ExpressionAttributeValues")(":gk")("S").str,
      s"storage.load.x|table|sha256:${"a" * 64}"
    )
    assert(!body.obj.contains("ConsistentRead"))
  }

  test("wire: the metric cache keys are (run|researcher, window|kind); get is one prefix Query") {
    val (emulator, stores, _) = fixture()
    val id = Samples.researcherIds(0)
    right(
      stores.metrics
        .put(Samples.exportRun, Samples.metricRows(id, Samples.early, CommunityStatus.CAP_REACHED))
    )
    val items = emulator.requests.toVector.map(r => TestKit.bodyJson(r)("Item"))
    assertEquals(
      items.map(_("pk")("S").str).distinct,
      Vector(s"${Samples.exportRun.value}|${id.value}")
    )
    assertEquals(
      items.map(_("sk")("S").str),
      Vector(
        "COLLABORATION_METRICS",
        "COMPONENT_MEMBERSHIP",
        "COMMUNITY_MEMBERSHIP",
        "BRIDGE_MEASURE",
        "K_CORE"
      )
        .map(k => s"${Samples.early.value}|$k")
    )
    assertEquals(items(2)("communityStatus"), ujson.Obj("S" -> "CAP_REACHED"))
    assertEquals(items(3)("communityStatus"), ujson.Obj("S" -> "CAP_REACHED"))
    assert(
      !items(0).obj.contains("communityStatus") && !items(0).obj.contains("expiresAtEpochSeconds")
    )
    emulator.requests.clear()
    right(stores.metrics.get(Samples.exportRun, id, Samples.early))
    assertEquals(emulator.requests.size, 1)
    val query = TestKit.bodyJson(emulator.requests.head)
    assertEquals(query("KeyConditionExpression").str, "#pk = :pk AND begins_with(#sk, :sk)")
    assertEquals(query("ExpressionAttributeValues")(":sk")("S").str, s"${Samples.early.value}|")
    assertEquals(query("ConsistentRead").bool, true)
    assert(!query.obj.contains("IndexName"))
  }

  test(
    "begins_with: a window whose key is a PREFIX of a neighbouring window's key reads only its own rows"
  ) {
    val (emulator, stores, _) = fixture()
    val id = Samples.researcherIds(0)
    // "window:...:1-2" is a string prefix of "window:...:1-20" and of "window:...:1-200"
    val narrow = Samples.window(1, 2)
    val neighbours = Vector(Samples.window(1, 20), Samples.window(1, 200))
    assert(neighbours.forall(_.value.startsWith(narrow.value)))
    (narrow +: neighbours).foreach { w =>
      right(stores.metrics.put(Samples.exportRun, Samples.metricRows(id, w)))
    }
    assertEquals(emulator.itemCount(Tables.researcherMetrics), 15)
    emulator.requests.clear()
    val view = right(stores.metrics.get(Samples.exportRun, id, narrow)).get
    assertEquals(view.windowKey, narrow)
    assertEquals(view.rows.toSet, Samples.metricRows(id, narrow).toSet)
    // the sort-key prefix ends with the separator, so the neighbours do not match it
    val query = TestKit.bodyJson(emulator.requests.head)
    assertEquals(query("ExpressionAttributeValues")(":sk")("S").str, s"${narrow.value}|")
    assertEquals(right(stores.metrics.get(Samples.exportRun, id, neighbours.head)).get.rows.size, 5)
  }

  test("GSI paging: succeededWithContent follows LastEvaluatedKey across index pages") {
    val (emulator, stores, _) = fixture()
    // three runs succeeded with the same content: three items under one index key
    val runs = Vector(Samples.loadRun, Samples.otherRun, Samples.upstreamRun)
    runs.foreach { run =>
      val started =
        ledgerStarted.copy(runId = run, provenance = ledgerStarted.provenance.copy(runId = run))
      right(stores.runLedger.begin(started))
      right(
        stores.runLedger
          .finish(started.copy(status = RunStepStatus.SUCCEEDED, version = 2), expectedVersion = 1)
      )
    }
    emulator.pageCap = 1
    emulator.requests.clear()
    val found = right(
      stores.runLedger
        .succeededWithContent(ledgerStarted.step, ledgerStarted.loadKey, ledgerStarted.contentHash)
    )
    assert(found.exists(e => runs.contains(e.runId) && e.status == RunStepStatus.SUCCEEDED))
    val queries = emulator.requests.toVector.map(TestKit.bodyJson)
    assert(queries.size >= 3, s"${queries.size} index pages")
    assert(queries.forall(_("IndexName").str == "bySucceededContent"))
    assert(!queries.head.obj.contains("ExclusiveStartKey"))
    assert(
      queries.tail.forall(_.obj.contains("ExclusiveStartKey")),
      "later pages continue the first"
    )
  }

  test("ledger lookups check their raw key parts before any request (core checkLookup)") {
    val (emulator, stores, _) = fixture()
    def invalid(r: Either[PortError, Any]) = r match
      case Left(PortError.Rejected("INVALID_KEY", _)) => ()
      case other                                      => fail(s"expected INVALID_KEY, got $other")
    invalid(stores.runLedger.get(Samples.loadRun, "storage.load.x|y", "table"))
    invalid(stores.runLedger.get(Samples.loadRun, "storage.load.x", "ta|ble"))
    invalid(stores.runLedger.succeededWithContent("storage.load.x", "ta|ble", "sha256:" + "a" * 64))
    invalid(stores.runLedger.succeededWithContent("storage.load.x", "table", "not-a-hash"))
    assertEquals(emulator.requests.size, 0)
    // the in-memory fake is the same store class over another item store
    val fake =
      scholarchain.storage.memory.InMemoryState.stores(SteppingClock(TestKit.T0), FakeTicker())
    invalid(fake.runLedger.get(Samples.loadRun, "storage.load.x|y", "table"))
    invalid(fake.runLedger.succeededWithContent("storage.load.x", "table", "not-a-hash"))
  }

  test("getMany has one overall deadline: Timeout, and no query after it (m9)") {
    val emulator = DynamoBackend.emulator()
    val items = DynamoItemStore(
      DynamoClient(TestKit.http(emulator, "dynamodb"), emulator.endpoint, TestKit.quickRetry)
    )
    val ids = Samples.researcherIds.take(6)
    val inTime = ResearcherMetricStore(items, Tables.researcherMetrics, FakeTicker(), 50)
    ids.foreach(id => right(inTime.put(Samples.exportRun, Samples.metricRows(id, Samples.early))))
    assertEquals(right(inTime.getMany(Samples.exportRun, ids, Samples.early)).items.size, 6)
    // a ticker that moves 20 ms at every reading: the 50 ms deadline passes after two queries
    val base = FakeTicker()
    val moving: scholarchain.storage.aws.Ticker = () =>
      base.advanceMs(20)
      base.nanos()
    val slow = ResearcherMetricStore(items, Tables.researcherMetrics, moving, 50)
    emulator.requests.clear()
    assertEquals(
      slow.getMany(Samples.exportRun, ids, Samples.early),
      Left(PortError.Timeout("dynamodb"))
    )
    assert(emulator.requests.size < ids.size, s"${emulator.requests.size} queries")
  }

  test("wire: TTL is a Number of epoch seconds, on the entity-link cache and the sessions only") {
    val (emulator, stores, _) = fixture()
    right(stores.entityLinks.put(Samples.entityLink))
    right(stores.sessions.create(session))
    right(stores.artifacts.register(Samples.artifact))
    right(stores.evidence.putBundle(Samples.bundle("bundle:sample-1")))
    val bodies = emulator.requests.toVector.map(TestKit.bodyJson)
    val ttl =
      bodies.map(b => b("TableName").str -> b("Item").obj.get("expiresAtEpochSeconds")).toMap
    assertEquals(ttl(Tables.entityLinkCache), Some(ujson.Obj("N" -> (Samples.T0 + 3600).toString)))
    assertEquals(ttl(Tables.querySessions), Some(ujson.Obj("N" -> (Samples.T0 + 1800).toString)))
    assertEquals(ttl(Tables.artifactRegistry), None)
    assertEquals(ttl(Tables.evidence), None)
    // the entity-link cache is the one unconditional write; the session create tolerates expiry
    assert(!bodies(0).obj.contains("ConditionExpression"))
    assertEquals(bodies(1)("ConditionExpression").str, "attribute_not_exists(#pk) OR #exp <= :now")
    assertEquals(
      bodies(1)("ExpressionAttributeValues"),
      ujson.Obj(":now" -> ujson.Obj("N" -> Samples.T0.toString))
    )
    assertEquals(
      DynamoLayout.Tables.filter(_.ttlAttribute.isDefined).map(_.configKey),
      Vector("entityLinkCache", "querySessions")
    )
    assertEquals(DynamoLayout.Tables.flatMap(_.gsi).map(_.name), Vector("bySucceededContent"))
    assertEquals(
      DynamoLayout.Tables.flatMap(t => DynamoLayout.tableName(Tables, t.configKey)).distinct.size,
      6
    )
  }

  test("wire: a session update is conditional on the version AND on the session being live") {
    val (emulator, stores, _) = fixture()
    right(stores.sessions.create(session))
    emulator.requests.clear()
    right(stores.sessions.update(Samples.nextTurn(session, 1), 1))
    val put = TestKit.bodyJson(emulator.requests(1))
    assertEquals(put("ConditionExpression").str, "#version = :expected AND #exp > :now")
    assertEquals(
      put("ExpressionAttributeValues"),
      ujson.Obj(
        ":expected" -> ujson.Obj("N" -> "1"),
        ":now" -> ujson.Obj("N" -> Samples.T0.toString)
      )
    )
  }

  // ---------------------------------------------------------------- conditional writes

  test(
    "lost acknowledgement: a retried create answers same content; a retried finish and update succeed"
  ) {
    val (emulator, stores, _) = fixture()
    emulator.commitThenFail.enqueue(HttpOutcome.TimedOut("HttpTimeoutException"))
    assertEquals(
      stores.runLedger.begin(ledgerStarted),
      Right(WriteOutcome.AlreadyPresentSameContent)
    )
    emulator.commitThenFail.enqueue(TestKit.json(500, ujson.Obj("__type" -> "InternalServerError")))
    assertEquals(stores.runLedger.finish(ledgerSucceeded, 1), Right(ledgerSucceeded))
    assertEquals(emulator.itemCount(Tables.runLedger), 1)
    right(stores.sessions.create(session))
    val v2 = Samples.nextTurn(session, 1)
    emulator.commitThenFail.enqueue(HttpOutcome.Failed("IOException"))
    assertEquals(stores.sessions.update(v2, 1), Right(v2))
    assertEquals(stores.sessions.get(session.sessionId), Right(Some(v2)))
    emulator.commitThenFail.enqueue(HttpOutcome.TimedOut("HttpTimeoutException"))
    assertEquals(
      stores.metrics.put(
        Samples.exportRun,
        Samples.metricRows(Samples.researcherIds(0), Samples.early).take(1)
      ),
      Right(scholarchain.core.port.MetricPutResult(0, 1))
    )
  }

  test(
    "concurrent conflict: a writer that gets in between read and write wins; the loser is ConditionFailed"
  ) {
    val (emulator, stores, clock) = fixture()
    val other = DynamoBackend.stores(emulator, clock)
    right(stores.runLedger.begin(ledgerStarted))
    val theirs = ledgerSucceeded.copy(counts = Map("rowsLoaded" -> 99L))
    emulator.beforeNextPut = Some(() => right(other.runLedger.finish(theirs, 1)))
    assertEquals(
      stores.runLedger.finish(ledgerSucceeded, 1).left.map(_.errorCode),
      Left("CONDITION_FAILED")
    )
    assertEquals(
      stores.runLedger.get(ledgerStarted.runId, ledgerStarted.step, ledgerStarted.loadKey),
      Right(Some(theirs))
    )

    right(stores.sessions.create(session))
    val mine = Samples.nextTurn(session, 1)
    val competing = Samples.nextTurn(session, 2)
    emulator.beforeNextPut = Some(() => right(other.sessions.update(competing, 1)))
    assertEquals(stores.sessions.update(mine, 1).left.map(_.errorCode), Left("CONDITION_FAILED"))
    assertEquals(stores.sessions.get(session.sessionId), Right(Some(competing)))

    // two concurrent creates of different content: exactly one is stored, the other is a conflict
    val a = Samples.bundle("bundle:race", 1.0)
    val b = Samples.bundle("bundle:race", 0.5)
    emulator.beforeNextPut = Some(() => right(other.evidence.putBundle(b)))
    stores.evidence.putBundle(a) match
      case Right(WriteOutcome.ConflictDifferentContent(_)) => ()
      case unexpected => fail(s"expected a conflict, got $unexpected")
    assertEquals(stores.evidence.getBundle(a.bundleId), Right(Some(b)))
  }

  test("TTL liveness: an expired item is still stored but never served; a create may replace it") {
    val (emulator, stores, clock) = fixture()
    right(stores.entityLinks.put(Samples.entityLink))
    right(stores.sessions.create(session))
    clock.advanceSeconds(4000)
    assertEquals(
      emulator.itemCount(Tables.entityLinkCache),
      1,
      "DynamoDB deletes expired items late"
    )
    assertEquals(
      stores.entityLinks.get(Samples.entityLink.graphRunId, Samples.entityLink.nameKey),
      Right(None)
    )
    assertEquals(stores.sessions.get(session.sessionId), Right(None))
    assertEquals(
      stores.sessions.update(Samples.nextTurn(session, 1), 1).left.map(_.errorCode),
      Left("NOT_FOUND")
    )
  }

  test("the GSI is eventually consistent: a fresh success may be invisible, never wrong") {
    val (emulator, stores, _) = fixture()
    emulator.gsiLag = true
    right(stores.runLedger.begin(ledgerStarted))
    right(stores.runLedger.finish(ledgerSucceeded, 1))
    val lookup = () =>
      stores.runLedger.succeededWithContent(
        ledgerStarted.step,
        ledgerStarted.loadKey,
        ledgerStarted.contentHash
      )
    assertEquals(lookup(), Right(None))
    emulator.syncIndexes()
    assertEquals(lookup(), Right(Some(ledgerSucceeded)))
  }

  test("an index item whose record is not a success for that content is ignored") {
    val (emulator, stores, _) = fixture()
    right(stores.runLedger.begin(ledgerStarted))
    val raw = emulator
      .rawItem(
        Tables.runLedger,
        ledgerStarted.runId.value,
        RunLedgerEntry.sortKey(ledgerStarted.step, ledgerStarted.loadKey)
      )
      .get
    // a stale index attribute on a STARTED entry
    raw("succeededContentKey") = ujson.Obj(
      "S" -> RunLedgerEntry.contentKey(
        ledgerStarted.step,
        ledgerStarted.loadKey,
        ledgerStarted.contentHash
      )
    )
    emulator.putRaw(Tables.runLedger, raw)
    assertEquals(
      stores.runLedger
        .succeededWithContent(ledgerStarted.step, ledgerStarted.loadKey, ledgerStarted.contentHash),
      Right(None)
    )
    assertEquals(ledgerStarted.status, RunStepStatus.STARTED)
  }

  // ---------------------------------------------------------------- limits

  test("item size: an oversize item is refused before any request, counting attribute names") {
    val (emulator, stores, _) = fixture()
    val huge = Samples.metricEvidence.copy(sourceUri = "s3://sample-graph/" + ("x" * 390000))
    val bundle = Samples.bundle("bundle:big").copy(graphEvidence = Vector(huge))
    stores.evidence.putBundle(bundle) match
      case Left(PortError.Rejected("ITEM_TOO_LARGE", _)) => ()
      case other => fail(s"expected ITEM_TOO_LARGE, got $other")
    assertEquals(emulator.requests.size, 0)
    val base = Item("p", "s", Map.empty)
    assertEquals(ItemLimits.sizeBytes(base), "pk".length + 1 + "sk".length + 1)
    val named =
      Item("p", "s", Map("attribute" -> Attr.S("é"), "n" -> Attr.n(12345), "b" -> Attr.BOOL(true)))
    assertEquals(ItemLimits.sizeBytes(named), 6 + ("attribute".length + 2) + (1 + 5) + (1 + 1))
    val atLimit = Item("p", "s", Map("record" -> Attr.S("x" * (ItemLimits.MaxItemBytes - 6 - 6))))
    assert(ItemLimits.check(atLimit).isRight)
    val over = Item("p", "s", Map("record" -> Attr.S("x" * (ItemLimits.MaxItemBytes - 6 - 5))))
    assert(ItemLimits.check(over).isLeft)
    assert(ItemLimits.MaxItemBytes < ItemLimits.ServiceItemBytes)
  }

  test("key bounds: partition key 1..2048 bytes, sort key 1..1024 bytes, checked before sending") {
    val (emulator, _, _) = fixture()
    val items = DynamoItemStore(
      DynamoClient(TestKit.http(emulator, "dynamodb"), emulator.endpoint, TestKit.quickRetry)
    )
    def put(pk: String, sk: String) =
      items.put(Tables.evidence, Item(pk, sk, Map.empty), PutCondition.Unconditional)
    assert(put("p" * 2048, "s" * 1024).isRight)
    Vector(
      put("p" * 2049, "s"),
      put("p", "s" * 1025),
      put("", "s"),
      put("p", ""),
      put("é" * 1025, "s")
    ).foreach {
      case Left(PortError.Rejected("KEY_OUT_OF_RANGE", _)) => ()
      case other => fail(s"expected KEY_OUT_OF_RANGE, got $other")
    }
    assertEquals(emulator.requests.size, 1)
    assert(items.get(Tables.evidence, "p", "s" * 1025).isLeft)
    // the derived keys of the core records stay inside the bounds
    assert(RunLedgerEntry.sortKey("a" * 128, "b" * 512).length <= ItemLimits.MaxSortKeyBytes)
    assertEquals(scholarchain.core.model.ArtifactRecord.uriKey("s3://b/" + "k" * 1024).length, 77)
    val reserved = Item("p", "s", Map("pk" -> Attr.S("shadow")))
    assert(InMemoryItemStore().put("t", reserved, PutCondition.Unconditional).isLeft)
    assert(
      items
        .put(Tables.evidence, Item("p", "s", Map("n" -> Attr.N("NaN"))), PutCondition.Unconditional)
        .isLeft
    )
  }

  test("query pagination: every page is followed; an oversize partition is refused") {
    val (emulator, stores, _) = fixture()
    emulator.pageCap = 2
    val uris = (1 to 5).toVector.map(i => s"s3://sample-graph/graph/k$i")
    uris.foreach(u => right(stores.artifacts.register(Samples.artifact.copy(s3Uri = u))))
    emulator.requests.clear()
    assertEquals(right(stores.artifacts.byRun(Samples.artifact.runId)).map(_.s3Uri), uris)
    assertEquals(emulator.requests.size, 3)
    assert(TestKit.bodyJson(emulator.requests(1)).obj.contains("ExclusiveStartKey"))
    val items = DynamoItemStore(
      DynamoClient(TestKit.http(emulator, "dynamodb"), emulator.endpoint, TestKit.quickRetry)
    )
    items.query(Tables.artifactRegistry, Samples.artifact.runId.value, None, 4) match
      case Left(PortError.Rejected("RESULT_TOO_LARGE", _)) => ()
      case other => fail(s"expected RESULT_TOO_LARGE, got $other")
  }

  // ---------------------------------------------------------------- malformed stored items

  test(
    "a stored item without a record, with a record of the wrong type or of another key is Malformed"
  ) {
    val (emulator, stores, _) = fixture()
    val (pk, sk) =
      DynamoLayout.ledgerKey(ledgerStarted.runId, ledgerStarted.step, ledgerStarted.loadKey)
    def stored(attrs: (String, ujson.Value)*): Unit =
      val fields = Vector[(String, ujson.Value)](
        "pk" -> ujson.Obj("S" -> pk),
        "sk" -> ujson.Obj("S" -> sk)
      ) ++ attrs
      emulator.putRaw(Tables.runLedger, ujson.Obj.from(fields))
    def read() =
      stores.runLedger.get(ledgerStarted.runId, ledgerStarted.step, ledgerStarted.loadKey)
    val line = right(StateRecords.encode(ledgerStarted))
    stored("version" -> ujson.Obj("N" -> "1"))
    assertEquals(read().left.map(_.errorCode), Left("MALFORMED"))
    stored("record" -> ujson.Obj("N" -> "7"), "version" -> ujson.Obj("N" -> "1"))
    assertEquals(read().left.map(_.errorCode), Left("MALFORMED"))
    stored(
      "record" -> ujson.Obj("S" -> line.replace("\"attempt\":1", "\"attempt\":\"one\"")),
      "version" -> ujson.Obj("N" -> "1")
    )
    assertEquals(read().left.map(_.errorCode), Left("MALFORMED"))
    stored("record" -> ujson.Obj("S" -> line), "version" -> ujson.Obj("N" -> "4"))
    assertEquals(
      read().left.map(_.errorCode),
      Left("MALFORMED"),
      "the version attribute must be the record's"
    )
    val elsewhere = right(StateRecords.encode(ledgerStarted.copy(loadKey = "another-table")))
    stored("record" -> ujson.Obj("S" -> elsewhere), "version" -> ujson.Obj("N" -> "1"))
    assertEquals(read().left.map(_.errorCode), Left("MALFORMED"))
    stored("record" -> ujson.Obj("S" -> line), "version" -> ujson.Obj("N" -> "1"))
    assertEquals(read(), Right(Some(ledgerStarted)))
    // an attribute of an unsupported type is an error, not silently dropped
    stored(
      "record" -> ujson.Obj("S" -> line),
      "version" -> ujson.Obj("N" -> "1"),
      "extra" -> ujson.Obj("SS" -> ujson.Arr("a"))
    )
    assertEquals(read().left.map(_.errorCode), Left("MALFORMED"))
  }

  test("a malformed stored record is reported without its content") {
    val (emulator, stores, _) = fixture()
    val (pk, sk) = DynamoLayout.bundleKey(Samples.ref("bundle:bad"))
    emulator.putRaw(
      Tables.evidence,
      ujson.Obj(
        "pk" -> ujson.Obj("S" -> pk),
        "sk" -> ujson.Obj("S" -> sk),
        "record" -> ujson.Obj("S" -> s"{${TestKit.SentinelSecret}")
      )
    )
    val error = stores.evidence.getBundle(Samples.ref("bundle:bad"))
    assertEquals(error.left.map(_.errorCode), Left("MALFORMED"))
    assert(!TestKit.leaks(error.toString))
  }

  // ---------------------------------------------------------------- retry and errors

  test("throttling and 5xx are retried; a validation error and a failed condition are not") {
    val (emulator, stores, _) = fixture()
    emulator.faults.enqueue(
      TestKit.json(
        400,
        ujson.Obj(
          "__type" -> "com.amazonaws.dynamodb.v20120810#ProvisionedThroughputExceededException"
        )
      ),
      TestKit.json(500, ujson.Obj("__type" -> "InternalServerError"))
    )
    assertEquals(stores.artifacts.register(Samples.artifact), Right(WriteOutcome.Created))
    assertEquals(emulator.requests.size, 3)
    emulator.requests.clear()
    emulator.faults.enqueue(
      TestKit.json(400, ujson.Obj("__type" -> "com.amazon.coral.validate#ValidationException"))
    )
    assertEquals(
      stores.artifacts.byRun(Samples.converterRun).left.map(_.errorCode),
      Left("REJECTED")
    )
    assertEquals(emulator.requests.size, 1)
    emulator.requests.clear()
    assertEquals(
      stores.artifacts.register(Samples.artifact),
      Right(WriteOutcome.AlreadyPresentSameContent)
    )
    assertEquals(
      emulator.requests.size,
      2,
      "one failed conditional put, one read; no retry of the condition"
    )
  }

  test(
    "exhausted retries, access denial and an unknown table surface as port errors without secrets"
  ) {
    val (emulator, stores, _) = fixture()
    (1 to 4).foreach(_ =>
      emulator.faults.enqueue(TestKit.json(503, ujson.Obj("message" -> TestKit.SentinelSecret)))
    )
    val unavailable = stores.evidence.getBundle(Samples.ref("bundle:x"))
    assertEquals(unavailable.left.map(_.errorCode), Left("UNAVAILABLE"))
    assertEquals(emulator.requests.size, 4)
    emulator.faults.enqueue(
      TestKit.json(
        400,
        ujson.Obj("__type" -> "AccessDeniedException", "message" -> TestKit.SentinelSecret)
      )
    )
    val denied = stores.evidence.getBundle(Samples.ref("bundle:x"))
    assertEquals(denied, Left(PortError.AccessDenied("dynamodb")))
    val unknownTable = DynamoItemStore(
      DynamoClient(TestKit.http(emulator, "dynamodb"), emulator.endpoint, TestKit.quickRetry)
    )
      .get("no-such-table", "p", "s")
    assertEquals(unknownTable.left.map(_.errorCode), Left("REJECTED"))
    emulator.faults.enqueue(HttpOutcome.Response(200, Map.empty, "not json".getBytes))
    val garbled = stores.evidence.getBundle(Samples.ref("bundle:x"))
    assertEquals(garbled.left.map(_.errorCode), Left("MALFORMED"))
    Vector(unavailable, denied, unknownTable, garbled).foreach(e =>
      assert(!TestKit.leaks(e.toString), e.toString)
    )
  }

  test("the in-memory item store applies the same conditions and limits as DynamoDB") {
    val memory = InMemoryItemStore()
    val item = Item("p", "s", Map("version" -> Attr.n(1), "expiresAtEpochSeconds" -> Attr.n(100)))
    assertEquals(memory.put("t", item, PutCondition.NotExists), Right(PutResult.Applied))
    assertEquals(memory.put("t", item, PutCondition.NotExists), Right(PutResult.ConditionFailed))
    assertEquals(
      memory.put("t", item, PutCondition.NotExistsOrExpired(99)),
      Right(PutResult.ConditionFailed)
    )
    assertEquals(
      memory.put("t", item, PutCondition.NotExistsOrExpired(100)),
      Right(PutResult.Applied)
    )
    assertEquals(memory.put("t", item, PutCondition.VersionIs(2)), Right(PutResult.ConditionFailed))
    assertEquals(memory.put("t", item, PutCondition.VersionIs(1)), Right(PutResult.Applied))
    assertEquals(
      memory.put("t", item, PutCondition.VersionIsAndLive(1, 100)),
      Right(PutResult.ConditionFailed)
    )
    assertEquals(
      memory.put("t", item, PutCondition.VersionIsAndLive(1, 99)),
      Right(PutResult.Applied)
    )
    assert(memory.put("t", Item("p", "s" * 1025, Map.empty), PutCondition.Unconditional).isLeft)
    assertEquals(memory.query("t", "p", Some("x"), 10), Right(Vector.empty))
    assertEquals(memory.query("t", "p", None, 10).map(_.size), Right(1))
    assert(memory.query("t", "p", None, 0).isLeft)
    val state =
      scholarchain.storage.memory.InMemoryState.stores(SteppingClock(TestKit.T0), FakeTicker())
    assertEquals(state.runLedger.begin(ledgerStarted), Right(WriteOutcome.Created))
  }
