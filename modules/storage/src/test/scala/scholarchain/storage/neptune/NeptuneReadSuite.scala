package scholarchain.storage.neptune

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.aws.{AwsCredentialsProvider, HttpOutcome}
import scholarchain.core.enums.EdgeClass
import scholarchain.core.port.{GraphStore, PortError}
import scholarchain.storage.contract.NeptuneFixture
import scholarchain.storage.testkit.{FakeTicker, NeptuneEmulator, Samples, TestKit}
// (PropValue, NeptuneGraphStore, NeptuneGraphModel and CypherTemplates are of this package)
import scholarchain.storage.testkit.TestKit.right

class NeptuneReadSuite extends munit.FunSuite:
  import Samples.{early, researcherIds as r}

  /** Runs every read method of the port once. */
  private def exercise(store: GraphStore): Unit =
    right(store.graphRun())
    right(store.researchers(Vector(r(0), r(1))))
    right(store.researchersByName("ada example", 5))
    right(store.works(Samples.workIds.take(2)))
    right(store.authorMentions(Vector(Samples.unresolvedMention.mentionId)))
    right(store.venues(Samples.venueIds))
    right(store.institutions(Vector(Samples.institutionId)))
    right(store.topics(Vector(Samples.topicId)))
    right(store.authoredBy(Samples.ref(r(0).value), 5))
    right(store.authorsOf(Samples.workIds(0), 5))
    right(store.coauthorEdges(r(0), early, 5))
    right(store.coauthorEdge(r(0), r(1), early))
    right(store.edgeSupport(Vector(Samples.edgeBetween(0, 1, early).edgeId), 5))
    right(store.relations(Samples.ref(r(0).value), EdgeClass.AFFILIATED_WITH, 5))
    right(store.relations(Samples.ref(r(0).value), EdgeClass.HAS_TOPIC, 5))
    right(store.edgeEvidence(Vector(Samples.affiliation.edgeId), 5))
    right(store.worksPublishedIn(Samples.venueIds(0), 5))
    right(store.shortestPath(r(0), r(4), 6, early))

  // ---------------------------------------------------------------- wire shape

  test(
    "wire: POST /openCypher on port 8182, form-encoded query and parameters, signed for neptune-db"
  ) {
    val emulator = NeptuneFixture.emulator()
    val store = NeptuneFixture.store(emulator)
    right(store.researchers(Vector(r(0))))
    val req = emulator.requests.last
    assertEquals(req.method, "POST")
    assertEquals(req.uri.toString, "https://neptune.emulator.test:8182/openCypher")
    assertEquals(req.header("content-type"), Some("application/x-www-form-urlencoded"))
    assert(TestKit.signedFor(req, "neptune-db"))
    assert(
      req.header("host").contains("neptune.emulator.test:8182"),
      "the signed host keeps the port"
    )
    val form = TestKit.form(new String(req.body, UTF_8))
    assertEquals(form.keySet, Set("query", "parameters"))
    assertEquals(
      form("query"),
      "MATCH (n:Researcher) WHERE id(n) IN $ids " +
        "RETURN n.record AS record, n.sourceExportRunId AS sourceExportRunId LIMIT 101"
    )
    assertEquals(ujson.read(form("parameters")), ujson.Obj("ids" -> ujson.Arr(r(0).value)))
  }

  test("wire: with IAM authentication off the request is unsigned and no credentials are read") {
    val emulator = NeptuneFixture.emulator(signed = false)
    val exploding: AwsCredentialsProvider =
      () => throw AssertionError("credentials must not be read")
    val http = TestKit.http(emulator, "neptune-db", sign = false, credentials = exploding)
    val store = right(
      NeptuneGraphStore.of(
        OpenCypherClient(http, emulator.endpoint, TestKit.quickRetry),
        20,
        100,
        FakeTicker()
      )
    )
    assertEquals(store.graphRun(), Right(Samples.graphInfo))
    assertEquals(emulator.requests.head.header("authorization"), None)
    // with IAM authentication ON, an unsigned request is refused by the service
    val strict = NeptuneFixture.emulator()
    val unsigned = OpenCypherClient(
      TestKit.http(strict, "neptune-db", sign = false),
      strict.endpoint,
      TestKit.quickRetry
    )
    assertEquals(
      unsigned.run(CypherTemplates.GraphRun, 2, Map.empty),
      Left(PortError.AccessDenied("neptune"))
    )
  }

  test("endpoint: built from the configured host and port only") {
    assertEquals(
      OpenCypherClient.endpointFor("db.cluster.example", 8182).map(_.toString),
      Right("https://db.cluster.example:8182")
    )
    assertEquals(
      OpenCypherClient.endpointFor("https://db.cluster.example/", 8182).map(_.toString),
      Right("https://db.cluster.example:8182")
    )
    assert(OpenCypherClient.endpointFor("db.example/openCypher?x=1", 8182).isLeft)
    assert(OpenCypherClient.endpointFor("user@db.example", 8182).isLeft)
    assert(OpenCypherClient.endpointFor("db.example", 0).isLeft)
  }

  // ---------------------------------------------------------------- parameterization

  test(
    "every query the adapter sends is a fixed template with a static LIMIT; values travel as parameters"
  ) {
    val emulator = NeptuneFixture.emulator()
    exercise(NeptuneFixture.store(emulator))
    val texts = emulator.queries.map(_._1).toVector
    assert(texts.size >= 18)
    texts.foreach(t => assert(CypherTemplates.allTexts(t), t))
    val callerValues = Samples.researcherIds.map(_.value) ++ Samples.workIds.map(_.value) ++
      Vector(
        early.value,
        "ada example",
        Samples.institutionId.value,
        Samples.topicId.value,
        Samples.loadRun.value
      )
    texts.foreach(t =>
      callerValues.foreach(v => assert(!t.contains(v), s"$v is interpolated into: $t"))
    )
    texts.foreach { t =>
      val limit = t.substring(t.lastIndexOf(" LIMIT ") + 7)
      assert(limit.forall(_.isDigit) && CypherLimits.Allowed.contains(limit.toInt), t)
      assert(!t.contains("$limit") && !t.toUpperCase.contains("SKIP"), t)
      assertEquals(t.split(" LIMIT ").length, 2, t)
    }
    assertEquals(texts.toSet.map((t: String) => t.takeWhile(_ != '(')).toSet, Set("MATCH "))
    // every parameter value is a string or a list of strings
    emulator.queries.foreach { (_, parameters) =>
      assert(
        parameters.obj.values.forall(v =>
          v.strOpt.isDefined || v.arrOpt.exists(_.forall(_.strOpt.isDefined))
        )
      )
    }
  }

  test("a hostile name is a parameter value, never query text") {
    val emulator = NeptuneFixture.emulator()
    val store = NeptuneFixture.store(emulator)
    val hostile = "x' OR 1=1 MATCH (n) DETACH DELETE n //"
    assertEquals(right(store.researchersByName(hostile, 5)).items, Vector.empty)
    val (text, parameters) = emulator.queries.last
    assertEquals(text, CypherTemplates.ResearchersByName.text + " LIMIT 11")
    assertEquals(parameters, ujson.Obj("name" -> hostile))
    assert(!text.contains("DELETE") && !text.contains("'"))
    assertEquals(emulator.vertexCount, NeptuneFixture.emulator().vertexCount)
  }

  test(
    "the limit is the smallest static literal above the caller's bound, never the bound itself"
  ) {
    val emulator = NeptuneFixture.emulator()
    val store = NeptuneFixture.store(emulator, graphLimit = 600)
    def limitOf(n: Int): String =
      right(store.authorsOf(Samples.workIds(0), n))
      emulator.queries.last._1.split(" LIMIT ")(1)
    assertEquals(
      Vector(1, 10, 11, 50, 100, 101, 500, 600).map(limitOf),
      Vector("2", "11", "51", "51", "101", "501", "501", "1001")
    )
    assertEquals(CypherLimits.atLeast(20001), Some(20001))
    assertEquals(CypherLimits.atLeast(20002), None)
    assert(
      CypherTemplates.render(CypherTemplates.Works, 7).isLeft,
      "an arbitrary limit is not rendered"
    )
    assertEquals(
      CypherTemplates.render(CypherTemplates.Works, 11),
      Right(
        "MATCH (n:Work) WHERE id(n) IN $ids " +
          "RETURN n.record AS record, n.sourceExportRunId AS sourceExportRunId LIMIT 11"
      )
    )
    assert(NeptuneGraphStore.of(NeptuneFixture.client(emulator), 5001, 100, FakeTicker()).isLeft)
    assert(
      NeptuneGraphStore
        .of(NeptuneFixture.client(emulator), 20, GraphStore.MaxPathExpansionEdges + 1, FakeTicker())
        .isLeft
    )
    assert(NeptuneGraphStore.of(NeptuneFixture.client(emulator), 20, 0, FakeTicker()).isLeft)
  }

  test(
    "the path expansion asks for one more row than its remaining budget and stops when it gets it"
  ) {
    val emulator = NeptuneFixture.emulator()
    val store = NeptuneFixture.store(emulator, expansionBudget = 60)
    emulator.queries.clear()
    right(store.shortestPath(r(0), r(3), 2, early))
    val frontier =
      emulator.queries.toVector.filter(_._1.startsWith(CypherTemplates.PathFrontier.text))
    // budget 60: level 1 asks for at least 61 rows, level 2 (57 left) for at least 58
    assertEquals(frontier.map(_._1.split(" LIMIT ")(1)), Vector("101", "101"))
    assertEquals(frontier.head._2("frontier"), ujson.Arr(r(0).value))
    assertEquals(frontier.head._2("window").str, early.value)
    assertEquals(frontier(1)._2("frontier").arr.size, 3)
  }

  // ---------------------------------------------------------------- read-only path

  test(
    "every template is read-only; a write, an own LIMIT, a literal or a stray parameter is refused"
  ) {
    assertEquals(CypherTemplates.All.flatMap(CypherTemplates.checkReadOnly), Vector.empty)
    assertEquals(CypherTemplates.All.size, 18)
    def bad(text: String, parameters: String*) =
      CypherTemplates.checkReadOnly(CypherTemplate("test.bad.v1", text, parameters.toVector))
    assert(bad("MERGE (n:Researcher {researcherId: $id}) RETURN n", "id").isDefined)
    assert(bad("MATCH (n) SET n.x = $v RETURN n", "v").isDefined)
    assert(bad("MATCH (n) DETACH DELETE n").isDefined)
    assert(bad("MATCH (n) WHERE id(n) = $id RETURN n LIMIT $limit", "id", "limit").isDefined)
    assert(bad("MATCH (n) RETURN n SKIP 5").isDefined)
    assert(bad("MATCH (n) WHERE n.name = 'literal' RETURN n").isDefined)
    assert(bad("MATCH (n) RETURN n; MATCH (m) RETURN m").isDefined)
    assert(bad("MATCH p = shortestPath((a)-[*]-(b)) RETURN p").isDefined)
    assert(bad("MATCH (n) WHERE id(n) = $id RETURN n").isDefined, "an undeclared parameter")
    assert(bad("MATCH (n) RETURN n", "unused").isDefined, "a declared but unused parameter")
    assert(bad("CALL db.labels()").isDefined)
    assert(bad("MATCH (n) WHERE id(n) = $id RETURN n.record AS record", "id").isEmpty)
  }

  test("the client refuses parameters that are not exactly the template's") {
    val emulator = NeptuneFixture.emulator()
    val client = NeptuneFixture.client(emulator)
    val before = emulator.requests.size
    assert(client.run(CypherTemplates.Researchers, 101, Map.empty).isLeft)
    assert(client.run(CypherTemplates.GraphRun, 2, Map("x" -> CypherParam.Text("y"))).isLeft)
    assert(client.run(CypherTemplates.GraphRun, 3, Map.empty).isLeft)
    assertEquals(emulator.requests.size, before, "nothing is sent")
  }

  test("the template texts are pinned (a change here is a change of the graph contract)") {
    // every template returns the element's export run next to its payload (adapter review M1)
    assertEquals(
      CypherTemplates.GraphRun.text,
      "MATCH (g:GraphRun) RETURN g.record AS record, g.sourceExportRunId AS sourceExportRunId"
    )
    assertEquals(
      CypherTemplates.CoauthorEdges.text,
      "MATCH (r:Researcher)-[e:COAUTHORED_WITH]-(:Researcher) WHERE id(r) = $id AND e.windowKey = $window " +
        "RETURN e.record AS record, e.sourceExportRunId AS sourceExportRunId " +
        "ORDER BY e.jointPublicationCount DESC, e.edgeId"
    )
    assertEquals(
      CypherTemplates.PathFrontier.text,
      "MATCH (r:Researcher)-[e:COAUTHORED_WITH]-(n:Researcher) WHERE id(r) IN $frontier AND e.windowKey = $window " +
        "RETURN id(r) AS fromId, id(n) AS toId, e.edgeId AS edgeId, " +
        "e.sourceExportRunId AS sourceExportRunId ORDER BY e.edgeId, fromId"
    )
    assertEquals(
      CypherTemplates.WorksPublishedIn.text,
      "MATCH (w:Work)-[:PUBLISHED_IN]->(v:Venue) WHERE id(v) = $venue " +
        "RETURN w.record AS record, w.sourceExportRunId AS sourceExportRunId ORDER BY w.workId"
    )
    assertEquals(
      CypherTemplates.EdgeSupport.text,
      "MATCH (s:CoauthorSupport) WHERE s.edgeId = $edgeId " +
        "RETURN s.record AS record, s.sourceExportRunId AS sourceExportRunId ORDER BY s.workId"
    )
    assertEquals(CypherTemplates.All.size, 18)
    CypherTemplates.All.foreach(t =>
      assert(t.text.contains("sourceExportRunId AS sourceExportRunId"), t.id)
    )
    // every label and property a template names is defined by the model
    val labels =
      (NeptuneGraphModel.Vertices.map(_.label) ++ NeptuneGraphModel.Edges.map(_.label)).toSet
    val used = "\\(?[a-z]?:([A-Za-z_]+)".r
      .findAllMatchIn(CypherTemplates.All.map(_.text).mkString(" "))
      .map(_.group(1))
      .toSet
    assertEquals(used -- labels, Set.empty[String])
    assert(NeptuneGraphModel.Reserved.forall(l => !used(l) && !labels(l)))
  }

  test("the read path uses only the credentials provider it was built with") {
    val emulator = NeptuneFixture.emulator()
    var reads = 0
    val counting: AwsCredentialsProvider = () => { reads += 1; TestKit.creds.credentials() }
    val client = OpenCypherClient(
      TestKit.http(emulator, "neptune-db", credentials = counting),
      emulator.endpoint,
      TestKit.quickRetry
    )
    val store = right(NeptuneGraphStore.of(client, 20, 100, FakeTicker()))
    right(store.researchers(Vector(r(0))))
    assertEquals(reads, emulator.requests.size)
    assert(reads >= 2)
  }

  // ---------------------------------------------------------------- errors and malformed data

  test("server query limits are not retried; throttling and 5xx are") {
    val emulator = NeptuneFixture.emulator()
    val store = NeptuneFixture.store(emulator)
    right(store.graphRun())
    emulator.requests.clear()
    def fault(status: Int, code: String) =
      TestKit.json(
        status,
        ujson.Obj("code" -> code, "detailedMessage" -> TestKit.SentinelSecret, "requestId" -> "r")
      )
    emulator.faults.enqueue(fault(500, "TimeLimitExceededException"))
    assertEquals(store.researchers(Vector(r(0))), Left(PortError.Timeout("neptune")))
    assertEquals(emulator.requests.size, 1)
    emulator.faults.enqueue(fault(500, "MemoryLimitExceededException"))
    assertEquals(store.researchers(Vector(r(0))).left.map(_.errorCode), Left("REJECTED"))
    assertEquals(emulator.requests.size, 2)
    emulator.faults.enqueue(
      fault(429, "ThrottlingException"),
      fault(500, "InternalFailureException")
    )
    assertEquals(right(store.researchers(Vector(r(0)))).items, Vector(Samples.researchers(0)))
    assertEquals(emulator.requests.size, 5)
    emulator.faults.enqueue(fault(400, "MalformedQueryException"))
    val refused = store.researchers(Vector(r(0)))
    assertEquals(refused.left.map(_.errorCode), Left("REJECTED"))
    assertEquals(emulator.requests.size, 6)
    assert(!TestKit.leaks(refused.toString))
  }

  test("a client-side timeout is not retried on the read path (the query is not sent again)") {
    val emulator = NeptuneFixture.emulator()
    val store = NeptuneFixture.store(emulator)
    right(store.graphRun())
    emulator.requests.clear()
    emulator.faults.enqueue(HttpOutcome.TimedOut("t"))
    assertEquals(store.researchers(Vector(r(0))).left.map(_.errorCode), Left("TIMEOUT"))
    assertEquals(emulator.requests.size, 1, "one attempt: a slow cluster is not loaded four times")
    // HTTP 408 is a timeout too
    emulator.faults.enqueue(TestKit.json(408, ujson.Obj("code" -> "RequestTimeoutException")))
    assertEquals(store.researchers(Vector(r(0))).left.map(_.errorCode), Left("TIMEOUT"))
    assertEquals(emulator.requests.size, 2)
  }

  // ---------------------------------------------------------------- served graph (M1, M2)

  test("a row of another export run is refused, whatever the cached pointer says") {
    val emulator = NeptuneFixture.emulator()
    val store = NeptuneFixture.store(emulator)
    assertEquals(right(store.researchers(Vector(r(0), r(1)))).items.size, 2)
    // researcher 1's row now claims another export run (a later or partial load left it there)
    emulator.corruptVertex(
      r(1).value,
      NeptuneGraphModel.SourceExportRunId,
      PropValue.Str(Samples.otherRun.value)
    )
    val mixed = store.researchers(Vector(r(0), r(1)))
    assertEquals(
      mixed,
      Left(PortError.Malformed("a graph row is of another export run than the served graph"))
    )
    assertEquals(right(store.researchers(Vector(r(0)))).items, Vector(Samples.researchers(0)))
    // an edge row and a path frontier row are checked the same way
    val edge = Samples.edgeBetween(0, 1, Samples.early)
    emulator.corruptEdge(
      edge.edgeId.value,
      NeptuneGraphModel.SourceExportRunId,
      PropValue.Str(Samples.otherRun.value)
    )
    assertEquals(
      store.coauthorEdge(r(0), r(1), Samples.early).left.map(_.errorCode),
      Left("MALFORMED")
    )
    assertEquals(
      store.coauthorEdges(r(0), Samples.early, 10).left.map(_.errorCode),
      Left("MALFORMED")
    )
    assertEquals(
      store.shortestPath(r(0), r(3), 4, Samples.early).left.map(_.errorCode),
      Left("MALFORMED")
    )
    // a row without the column at all is refused too
    emulator.corruptVertex(r(2).value, NeptuneGraphModel.SourceExportRunId, PropValue.Whole(1))
    assertEquals(store.researchers(Vector(r(2))).left.map(_.errorCode), Left("MALFORMED"))
  }

  /** A store with an explicit pointer age bound and deadline on a ticker the test moves. */
  private def aged(
      emulator: NeptuneEmulator,
      ticker: FakeTicker,
      maxAgeMs: Long = 1000,
      deadlineMs: Long = 30000
  ): NeptuneGraphStore =
    right(
      NeptuneGraphStore.of(NeptuneFixture.client(emulator), 20, 1000, ticker, maxAgeMs, deadlineMs)
    )

  private def pointerReads(emulator: NeptuneEmulator): Int =
    emulator.queries.count(_._1.startsWith(CypherTemplates.GraphRun.text))

  test("the pointer is cached for a bounded age, then read again") {
    val emulator = NeptuneFixture.emulator()
    val ticker = FakeTicker()
    val store = aged(emulator, ticker)
    right(store.researchers(Vector(r(0))))
    right(store.researchers(Vector(r(1))))
    assertEquals(pointerReads(emulator), 1, "inside the bound the pointer is not re-read")
    ticker.advanceMs(999)
    right(store.researchers(Vector(r(0))))
    assertEquals(pointerReads(emulator), 1)
    ticker.advanceMs(1)
    right(store.researchers(Vector(r(0))))
    assertEquals(pointerReads(emulator), 2, "at the bound it is")
    right(store.graphRun())
    assertEquals(pointerReads(emulator), 3, "graphRun() always re-reads")
    // age 0: re-read on every call
    val always = aged(NeptuneFixture.emulator(), FakeTicker(), maxAgeMs = 0)
    assert(NeptuneGraphStore.of(NeptuneFixture.client(emulator), 20, 100, ticker, -1, 1).isLeft)
    assert(NeptuneGraphStore.of(NeptuneFixture.client(emulator), 20, 100, ticker, 0, 0).isLeft)
    right(always.researchers(Vector(r(0))))
    right(always.researchers(Vector(r(0))))
  }

  test("a second GraphRun vertex after the pointer is cached is noticed within the age bound") {
    val emulator = NeptuneFixture.emulator()
    val ticker = FakeTicker()
    val store = aged(emulator, ticker)
    right(store.researchers(Vector(r(0))))
    // a load of ANOTHER graph adds a second pointer vertex
    emulator.addVertex(
      NeptuneGraphModel.graphRun(Samples.graphInfo.copy(graphRunId = Samples.otherRun))
    )
    // rows of the first graph are still served inside the bound (each row is still cross-checked)
    assertEquals(
      right(store.researchers(Vector(r(0)))).producingRunId,
      Samples.graphInfo.graphRunId
    )
    ticker.advanceMs(1000)
    assertEquals(
      store.researchers(Vector(r(0))),
      Left(PortError.Malformed("more than one GraphRun vertex"))
    )
    assertEquals(store.graphRun().left.map(_.errorCode), Left("MALFORMED"))
  }

  test(
    "a changed pointer is noticed within the age bound; a GraphRun row of another run is refused"
  ) {
    val emulator = NeptuneFixture.emulator()
    val ticker = FakeTicker()
    val store = aged(emulator, ticker)
    right(store.researchers(Vector(r(0))))
    val id = NeptuneGraphModel.graphRunVertexId(Samples.graphInfo)
    // the pointer vertex now describes another export run: every element row then mismatches
    val replaced = Samples.graphInfo.copy(sourceExportRunId = Samples.otherRun)
    emulator.corruptVertex(
      id,
      NeptuneGraphModel.Record,
      PropValue.Str(scholarchain.core.json.ScholarJson.write(replaced))
    )
    emulator.corruptVertex(
      id,
      NeptuneGraphModel.SourceExportRunId,
      PropValue.Str(Samples.otherRun.value)
    )
    assert(store.researchers(Vector(r(0))).isRight, "inside the bound the cached pointer serves")
    ticker.advanceMs(1000)
    assertEquals(store.researchers(Vector(r(0))).left.map(_.errorCode), Left("MALFORMED"))
    // a pointer whose scalar column disagrees with its own record is refused outright
    emulator.corruptVertex(
      id,
      NeptuneGraphModel.SourceExportRunId,
      PropValue.Str(Samples.exportRun.value)
    )
    assertEquals(store.graphRun().left.map(_.errorCode), Left("MALFORMED"))
  }

  // ---------------------------------------------------------------- deadline and paths (m9, m10)

  test("a multi-query read has one overall deadline: Timeout, and no query after it") {
    val emulator = NeptuneFixture.emulator()
    val ticker = FakeTicker()
    val store = aged(emulator, ticker, maxAgeMs = 60000, deadlineMs = 50)
    right(store.graphRun())
    val edges = Samples.coauthoredEarly.map(_.edgeId)
    assertEquals(right(store.edgeSupport(edges, 5)).items.nonEmpty, true)
    // a ticker that moves 20 ms at every reading: the deadline passes after a few sub-queries
    val moving: scholarchain.storage.aws.Ticker = () =>
      ticker.advanceMs(20)
      ticker.nanos()
    val slow = right(
      NeptuneGraphStore.of(NeptuneFixture.client(emulator), 20, 1000, moving, 600000, 50)
    )
    right(slow.graphRun())
    val before = emulator.requests.size
    assertEquals(slow.edgeSupport(edges, 5), Left(PortError.Timeout("neptune")))
    assert(emulator.requests.size - before < edges.size, "the remaining edges were never queried")
    assertEquals(
      slow.shortestPath(r(0), r(4), 6, Samples.early),
      Left(PortError.Timeout("neptune"))
    )
  }

  test("a found path is returned only when each of its edges is the served edge of its pair") {
    val emulator = NeptuneFixture.emulator()
    val store = NeptuneFixture.store(emulator)
    val path = right(store.shortestPath(r(0), r(3), 4, Samples.early)).get
    assertEquals(path.hops, 2)
    // the verification read each edge of the path through the checked edge template
    val checks = emulator.queries.count(_._1.startsWith(CypherTemplates.CoauthorEdge.text))
    assertEquals(checks, 2)
    // the stored record of one path edge no longer answers for its pair: the path is refused
    val edge = Samples.edgeBetween(2, 3, Samples.early)
    val other = Samples.edgeBetween(0, 5, Samples.early)
    emulator.corruptEdge(
      edge.edgeId.value,
      NeptuneGraphModel.Record,
      PropValue.Str(right(scholarchain.core.json.Wire.encode(other)))
    )
    assertEquals(
      store.shortestPath(r(0), r(3), 4, Samples.early).left.map(_.errorCode),
      Left("MALFORMED")
    )
  }

  test("a vertex whose record is missing, undecodable or of another element is Malformed") {
    val emulator = NeptuneFixture.emulator()
    val store = NeptuneFixture.store(emulator)
    val id = r(0).value
    emulator.corruptVertex(id, "record", PropValue.Str(s"{not json ${TestKit.SentinelSecret}"))
    val undecodable = store.researchers(Vector(r(0)))
    assertEquals(undecodable.left.map(_.errorCode), Left("MALFORMED"))
    assert(!TestKit.leaks(undecodable.toString))
    emulator.corruptVertex(id, "record", PropValue.Whole(7))
    assertEquals(store.researchers(Vector(r(0))).left.map(_.errorCode), Left("MALFORMED"))
    // the record of ANOTHER researcher under this vertex: the row does not answer the query
    val other = right(NeptuneGraphModel.researcher(Samples.researchers(1))).props("record")
    emulator.corruptVertex(id, "record", other)
    assertEquals(store.researchers(Vector(r(0))).left.map(_.errorCode), Left("MALFORMED"))
    assertEquals(right(store.researchers(Vector(r(1)))).items, Vector(Samples.researchers(1)))
  }

  test("the served-run pointer must be exactly one valid GraphRun vertex") {
    val empty = NeptuneEmulator()
    assertEquals(NeptuneFixture.store(empty).graphRun().left.map(_.errorCode), Left("NOT_FOUND"))
    assertEquals(
      NeptuneFixture.store(empty).researchers(Vector(r(0))).left.map(_.errorCode),
      Left("NOT_FOUND")
    )
    val two = NeptuneFixture.emulator()
    two.addVertex(NeptuneGraphModel.graphRun(Samples.graphInfo.copy(graphRunId = Samples.otherRun)))
    assertEquals(NeptuneFixture.store(two).graphRun().left.map(_.errorCode), Left("MALFORMED"))
    val invalid = NeptuneEmulator()
    // a load run that names itself as its export run is not a valid pointer
    invalid.addVertex(
      NeptuneGraphModel.graphRun(Samples.graphInfo.copy(sourceExportRunId = Samples.loadRun))
    )
    assertEquals(NeptuneFixture.store(invalid).graphRun().left.map(_.errorCode), Left("MALFORMED"))
    assert(NeptuneGraphStore.readInfo("[" * 50).isLeft)
  }

  test("a reply with more rows than the LIMIT, or without a results array, is Malformed") {
    val rows = ujson.Arr.from((1 to 3).map(_ => ujson.Obj("record" -> "{}")))
    def client(reply: ujson.Value) = OpenCypherClient(
      TestKit.http(
        scholarchain.storage.testkit.RecordingTransport(_ => TestKit.json(200, reply)),
        "neptune-db"
      ),
      java.net.URI("https://neptune.emulator.test:8182"),
      TestKit.quickRetry
    )
    assertEquals(
      client(ujson.Obj("results" -> rows))
        .run(CypherTemplates.GraphRun, 2, Map.empty)
        .left
        .map(_.errorCode),
      Left("MALFORMED")
    )
    assertEquals(
      client(ujson.Obj("rows" -> rows))
        .run(CypherTemplates.GraphRun, 2, Map.empty)
        .left
        .map(_.errorCode),
      Left("MALFORMED")
    )
    assertEquals(
      client(ujson.Obj("results" -> ujson.Arr(1)))
        .run(CypherTemplates.GraphRun, 2, Map.empty)
        .left
        .map(_.errorCode),
      Left("MALFORMED")
    )
  }

  // ---------------------------------------------------------------- the graph model

  test(
    "model: every row built from a record conforms to its definition; an edge never holds an array"
  ) {
    val emulator = NeptuneFixture.emulator()
    // seeding checks every row with NeptuneGraphModel.check and every edge endpoint
    val g = Samples.graph
    val supports = g.support.size
    assertEquals(
      emulator.vertexCount,
      1 + g.researchers.size + g.works.size + g.authorMentions.size + g.venues.size + g.institutions.size +
        g.topics.size + supports + g.evidence.size
    )
    assertEquals(
      emulator.edgeCount,
      g.authored.size + g.coauthored.size + g.relations.size + supports + g.works.size
    )
    val edge = right(NeptuneGraphModel.coauthoredWith(Samples.edgeBetween(0, 1, early)))
    assertEquals(edge.id, Samples.edgeBetween(0, 1, early).edgeId.value)
    assertEquals(edge.label, "COAUTHORED_WITH")
    assertEquals(Set(edge.from, edge.to), Set(r(0).value, r(1).value))
    assertEquals(edge.props("jointPublicationCount"), PropValue.Whole(3))
    assertEquals(edge.props("windowKey"), PropValue.Str(early.value))
    assertEquals(edge.props("firstCollaborationYear"), PropValue.Whole(2015))
    assertEquals(edge.props("lastCollaborationYear"), PropValue.Whole(2020))
    assertEquals(edge.props("supportRef"), PropValue.Str("coauthor-edge-support:" + edge.id))
    assert(!edge.props.contains("representativeWorkIds"), "an array is never an edge property")
    assert(edge.props("record") match
      case PropValue.Str(line) => line.contains("\"representativeWorkIds\":[")
      case _                   => false)
    assert(NeptuneGraphModel.Edges.flatMap(_.csvHeader).forall(h => !h.contains("[]")))
    assert(NeptuneGraphModel.Vertices.flatMap(_.csvHeader).forall(h => !h.contains("[]")))
  }

  test(
    "model: support is reified with deterministic IDs; PUBLISHED_IN derives from the work's venue"
  ) {
    val support = Samples.supportOf(Samples.edgeBetween(0, 1, early)).head
    val (vertex, edge) = right(NeptuneGraphModel.coauthorSupport(support))
    assertEquals(
      vertex.id,
      s"coauthor-edge-support:${support.edgeId.value}|${support.workId.value}"
    )
    assertEquals(vertex.label, "CoauthorSupport")
    assertEquals(edge.id, s"supported-by:${support.edgeId.value}|${support.workId.value}")
    assertEquals(
      (edge.label, edge.from, edge.to),
      ("SUPPORTED_BY", vertex.id, support.workId.value)
    )
    assertEquals(right(NeptuneGraphModel.coauthorSupport(support)), (vertex, edge))
    val work = Samples.works(0)
    val published = NeptuneGraphModel.publishedIn(work).get
    assertEquals(published.id, s"published-in:${work.workId.value}")
    assertEquals(
      (published.label, published.from, published.to),
      ("PUBLISHED_IN", work.workId.value, work.venueId.get.value)
    )
    assertEquals(NeptuneGraphModel.publishedIn(work.copy(venueId = None)), None)
    val evidence = Samples.evidenceOf(Samples.affiliation, Samples.evidenceIds).head
    assertEquals(
      right(NeptuneGraphModel.edgeEvidence(evidence)).id,
      s"graph-edge-evidence:${evidence.edgeId.value}|${evidence.evidenceId.value}"
    )
    assert(
      NeptuneGraphModel
        .relationEdge(Samples.affiliation.copy(edgeType = EdgeClass.DERIVED_FROM))
        .isLeft
    )
  }

  test("model: definitions, CSV headers and reserved labels") {
    import NeptuneGraphModel as M
    assertEquals(
      M.Vertices.map(_.label),
      Vector(
        "Researcher",
        "Work",
        "AuthorMention",
        "Venue",
        "Institution",
        "Topic",
        "CoauthorSupport",
        "EdgeEvidence",
        "MentionResolution",
        "GraphRun"
      )
    )
    assertEquals(
      M.Edges.map(_.label),
      Vector(
        "AUTHORED",
        "COAUTHORED_WITH",
        "AFFILIATED_WITH",
        "HAS_TOPIC",
        "SUPPORTED_BY",
        "PUBLISHED_IN",
        "RESOLVES_TO"
      )
    )
    // DERIVED_FROM is the one explicit gap; RESOLVES_TO is built from mention_resolution rows
    assertEquals(M.Reserved, Vector("DERIVED_FROM"))
    assertEquals(M.ResolvesTo.fromLabels, Vector("MentionResolution"))
    assertEquals(M.ResolvesTo.toLabels, Vector("Researcher"))
    assertEquals(
      M.ResolvesTo.csvHeader,
      Vector(
        "~id",
        "~from",
        "~to",
        "~label",
        "mentionId:String",
        "workId:String",
        "researcherId:String",
        "identityStatus:String",
        "identityConfidence:Double",
        "matchDecisionCount:Long",
        "policyVersion:String",
        "sourceExportRunId:String"
      )
    )
    assertEquals(
      M.CoauthoredWith.csvHeader,
      Vector(
        "~id",
        "~from",
        "~to",
        "~label",
        "edgeId:String",
        "researcherA:String",
        "researcherB:String",
        "windowKey:String",
        "jointPublicationCount:Long",
        "firstCollaborationYear:Int",
        "lastCollaborationYear:Int",
        "supportRef:String",
        "graphCompleteness:String",
        "policyVersion:String",
        "sourceExportRunId:String",
        "record:String"
      )
    )
    assertEquals(
      M.Researcher.csvHeader.take(4),
      Vector("~id", "~label", "researcherId:String(single)", "displayName:String(single)")
    )
    assert(M.Researcher.csvHeader.contains("normalizedName:String(single)"))
    assert(M.Researcher.csvHeader.contains("identityConfidence:Double(single)"))
    assert(
      (M.Vertices.flatMap(_.props) ++ M.Edges.flatMap(_.props))
        .map(_.name)
        .forall(_.matches("[A-Za-z]+"))
    )
    // a row that strays from its definition is refused
    val row = right(M.researcher(Samples.researchers(0)))
    assertEquals(M.check(row), Right(()))
    assert(M.check(row.copy(props = row.props - "normalizedName")).isLeft)
    assert(M.check(row.copy(props = row.props + ("extra" -> PropValue.Str("x")))).isLeft)
    assert(
      M.check(row.copy(props = row.props + ("memberMentionCount" -> PropValue.Str("2")))).isLeft
    )
    assert(
      M.check(row.copy(props = row.props + ("identityConfidence" -> PropValue.Real(Double.NaN))))
        .isLeft
    )
    assert(M.check(row.copy(label = "Person")).isLeft)
    assertEquals(
      row.props("normalizedName"),
      PropValue.Str(M.normalizedResearcherName("Ada Example"))
    )
  }
