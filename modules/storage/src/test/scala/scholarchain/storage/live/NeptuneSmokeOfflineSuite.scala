package scholarchain.storage.live

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.storage.contract.NeptuneFixture
import scholarchain.storage.testkit.{CsvReader, NeptuneEmulator}

/** OFFLINE checks of everything the gated live suites share with ordinary code: the gate itself,
  * the two-file Neptune fixture and the expected answers of the 18-template smoke check, run here
  * against the in-process emulator. This proves that the live suites' fixture and expectations are
  * coherent with the adapter. It proves NOTHING about Neptune: the emulator answers by template
  * text. openCypher templates UNVERIFIED against Neptune.
  */
class NeptuneSmokeOfflineSuite extends munit.FunSuite:
  test("the live gate is closed in a plain run: every tier reports why it is skipped") {
    assertEquals(Option(System.getProperty(LiveKit.Master)), None, "this suite expects a plain run")
    Vector("s3", "dynamodb", "vectors", "neptune").foreach { tier =>
      val reason = LiveKit.skipReason(tier)
      assert(reason.exists(_.startsWith("SKIPPED")), s"$tier: $reason")
      assert(reason.exists(_.contains("scholarchain.storage.live=true")), s"$tier: $reason")
    }
  }

  // ---- the cluster precondition of NeptuneLiveIT (LiveKit.guarded), against the emulators ----

  /** One guarded "upload + loader start" over emulators: (result, uploads made, loader emulator).
    */
  private def guardedLoad(neptune: NeptuneEmulator) =
    import scholarchain.storage.neptune.{BulkLoadSettings, LoaderRequest, NeptuneBulkLoadClient}
    import scholarchain.storage.testkit.{NeptuneLoaderEmulator, TestKit}
    val loaderEmulator = NeptuneLoaderEmulator()
    val loader = NeptuneBulkLoadClient(
      TestKit.http(loaderEmulator, "neptune-db"),
      loaderEmulator.endpoint,
      TestKit.quickRetry
    )
    val settings = BulkLoadSettings(
      Some("s3://sample-graph/graph/"),
      Some("arn:aws:iam::000000000000:role/sample-loader"),
      Some(TestKit.Region)
    )
    var uploads = 0
    val graph = NeptuneFixture.store(neptune)
    val result = LiveKit.guarded(() => graph.graphRun(), NeptuneSmoke.validation.info) {
      uploads += 2
      loader.start(LoaderRequest.json(settings, "runs/run-x/live-it/neptune/csv/"))
    }
    (result, uploads, loaderEmulator)

  test("precondition: an EMPTY cluster accepts the fixture (upload and loader call happen)") {
    val (result, uploads, loader) = guardedLoad(NeptuneEmulator())
    assertEquals(result, Right(Right(loader.LoadId)))
    assertEquals((uploads, loader.requests.size), (2, 1))
  }

  test("precondition: a cluster that serves this suite's OWN fixture graph accepts it again") {
    val neptune = NeptuneEmulator()
    NeptuneSmoke.vertices.foreach(neptune.addVertex)
    NeptuneSmoke.edges.foreach(neptune.addEdge)
    val (result, uploads, loader) = guardedLoad(neptune)
    assertEquals(result, Right(Right(loader.LoadId)))
    assertEquals((uploads, loader.requests.size), (2, 1))
  }

  test("precondition: a cluster serving ANOTHER graph is refused: zero writes, zero loader calls") {
    val neptune = NeptuneFixture.emulator() // serves Samples.graph, not the smoke fixture
    val (result, uploads, loader) = guardedLoad(neptune)
    assert(result.left.exists(_.contains("the cluster is not an empty test cluster")), result)
    assert(result.left.exists(_.contains("REFUSED before any write")), result)
    assertEquals((uploads, loader.requests.size), (0, 0))
    // and the only thing sent to the cluster was the read of its pointer
    assertEquals(neptune.queries.size, 1)
  }

  test("precondition: an unreadable or ambiguous pointer is refused: zero writes, zero calls") {
    import scholarchain.core.port.PortError
    import scholarchain.storage.neptune.NeptuneGraphModel
    // two GraphRun vertices: the adapter answers Malformed
    val neptune = NeptuneFixture.emulator()
    neptune.addVertex(NeptuneGraphModel.graphRun(NeptuneSmoke.validation.info))
    val (result, uploads, loader) = guardedLoad(neptune)
    assert(result.left.exists(_.contains("the cluster is not an empty test cluster")), result)
    assertEquals((uploads, loader.requests.size), (0, 0))
    // every other error refuses too; only NotFound means "empty"
    val fixture = NeptuneSmoke.validation.info
    Vector[PortError](
      PortError.Timeout("neptune"),
      PortError.AccessDenied("neptune"),
      PortError.Unavailable("neptune", "down"),
      PortError.Malformed("x")
    ).foreach { e =>
      var ran = false
      assert(LiveKit.guarded(() => Left(e), fixture) { ran = true }.isLeft, e.toString)
      assert(!ran, e.toString)
    }
    assert(LiveKit.clusterAcceptsFixture(Left(PortError.NotFound("x")), fixture).isRight)
    assert(LiveKit.clusterAcceptsFixture(Right(fixture), fixture).isRight)
  }

  test("the Neptune host check accepts only a bare *.neptune.amazonaws.com host name") {
    assertEquals(
      LiveKit.neptuneHost("db.cluster-abc.us-east-2.neptune.amazonaws.com"),
      Right("db.cluster-abc.us-east-2.neptune.amazonaws.com")
    )
    Vector(
      "",
      "neptune.emulator.test",
      ".neptune.amazonaws.com",
      "db.neptune.amazonaws.com.example.org",
      "https://db.cluster-abc.us-east-2.neptune.amazonaws.com",
      "db.neptune.amazonaws.com/path",
      "db.neptune.amazonaws.com:8182",
      "user@db.neptune.amazonaws.com",
      "localhost"
    ).foreach(h => assert(LiveKit.neptuneHost(h).isLeft, h))
  }

  test("the capped transport: request cap, deadline from the first request, clipped timeouts") {
    import java.time.Duration
    import scholarchain.core.aws.{HttpOutcome, HttpRequest, HttpTransport}
    import scholarchain.storage.testkit.FakeTicker
    val seen = scala.collection.mutable.ArrayBuffer.empty[Duration]
    val inner = new HttpTransport:
      def send(req: HttpRequest, timeout: Duration): HttpOutcome =
        seen += timeout
        HttpOutcome.Failed("inner")
    val request = HttpRequest.get(java.net.URI("https://example.invalid/"))
    val ticker = FakeTicker()
    val capped = LiveKit.CappedTransport(inner, maxRequests = 4, deadlineMs = 1000, ticker)
    ticker.advanceMs(50000) // time before the first request does not count
    assertEquals(capped.send(request, Duration.ofSeconds(30)), HttpOutcome.Failed("inner"))
    ticker.advanceMs(900)
    capped.send(request, Duration.ofSeconds(30))
    capped.send(request, Duration.ofMillis(20))
    assertEquals(seen.toVector.map(_.toMillis), Vector(1000L, 100L, 20L), "clipped to time left")
    ticker.advanceMs(100)
    assertEquals(
      capped.send(request, Duration.ofSeconds(30)),
      HttpOutcome.Failed("the live suite's deadline has passed")
    )
    assertEquals(seen.size, 3, "nothing is sent after the deadline")
    assertEquals(
      capped.send(request, Duration.ofSeconds(30)),
      HttpOutcome.Failed("the live suite's request cap is exhausted")
    )
    assertEquals((seen.size, capped.requests), (3, 5))
  }

  test("the teardown list keeps one entry per thing, in order, recorded before the write") {
    val written = LiveKit.Written("X")
    written.add("s3-object", "s3://b/k1")
    written.add("s3-object", "s3://b/k1")
    written.add("s3-object", "s3://b/k2")
    assertEquals(written.entries, Vector("s3-object s3://b/k1", "s3-object s3://b/k2"))
    assertEquals(written.size, 2)
  }

  test(
    "synthetic vectors of another dimension: labelled, unit length, deterministic, same prefix"
  ) {
    import scholarchain.core.id.{ChunkId, Hashing}
    import scholarchain.core.enums.SummaryDocumentType
    import scholarchain.storage.load.{EmbeddingInput, SyntheticVectors}
    import scholarchain.storage.testkit.Samples
    import scholarchain.storage.testkit.TestKit.right
    val chunk = ChunkId.of(
      Samples.ref(Samples.researcherIds(0).value),
      "v1",
      SummaryDocumentType.RESEARCHER_PROFILE.token,
      None,
      "text"
    )
    val input = EmbeddingInput(chunk, Hashing.textHash("text"), "text")
    val wide = SyntheticVectors.ofDimension(1024)
    assert(wide.spec.modelLabel.contains("SYNTHETIC-TEST-ONLY"))
    assertEquals(wide.spec.dimension, 1024)
    val v = right(wide.embed(input))
    assertEquals(v.size, 1024)
    assert(v.forall(x => !x.isNaN && !x.isInfinite))
    assert(math.abs(math.sqrt(v.map(x => x.toDouble * x).sum) - 1.0) < 1e-4)
    assertEquals(right(wide.embed(input)), v)
    // the default dimension is unchanged by the generalisation (the first dry run's vectors)
    val same = SyntheticVectors.ofDimension(SyntheticVectors.spec.dimension)
    assertEquals(right(same.embed(input)), right(SyntheticVectors.embed(input)))
    intercept[IllegalArgumentException](SyntheticVectors.ofDimension(0))
  }

  test("the fixture is two files inside the live bounds, with scalar edge columns only") {
    val vertexRecords = CsvReader.parse(NeptuneSmoke.vertexFile)
    val edgeRecords = CsvReader.parse(NeptuneSmoke.edgeFile)
    assertEquals(vertexRecords.head.take(2), Vector("~id", "~label"))
    assertEquals(edgeRecords.head.take(4), Vector("~id", "~from", "~to", "~label"))
    assert(vertexRecords.head.drop(2).forall(_.endsWith("(single)")))
    assert(edgeRecords.head.drop(4).forall(h => !h.contains("[]") && !h.contains("(")))
    assertEquals(vertexRecords.head.distinct.size, vertexRecords.head.size, "one column per name")
    assert(vertexRecords.tail.forall(_.size == vertexRecords.head.size))
    assert(edgeRecords.tail.forall(_.size == edgeRecords.head.size))
    assertEquals(vertexRecords.size - 1, NeptuneSmoke.vertices.size)
    assertEquals(edgeRecords.size - 1, NeptuneSmoke.edges.size)
    assert(NeptuneSmoke.vertices.size <= 200 && NeptuneSmoke.edges.size <= 400)
    val bytes = (NeptuneSmoke.vertexFile + NeptuneSmoke.edgeFile).getBytes(UTF_8).length
    assert(bytes <= 512 * 1024, s"$bytes bytes")
    // every label of the model that the fixture has rows for is in the files
    assertEquals(
      vertexRecords.tail.map(_(1)).toSet,
      NeptuneSmoke.vertices.map(_.label).toSet
    )
    assertEquals(edgeRecords.tail.map(_(3)).toSet, NeptuneSmoke.edges.map(_.label).toSet)
  }

  test("the fixture carries the values whose loader handling is unverified: backslash and ';'") {
    assert(NeptuneSmoke.vertexFile.contains("back\\slash; semi;colon"))
    val affiliated = NeptuneSmoke.edges.filter(_.label == "AFFILIATED_WITH")
    assert(affiliated.nonEmpty)
    assert(NeptuneSmoke.edgeFile.contains("synthetic employment; not an affiliation"))
    // exactly one GraphRun pointer row
    assertEquals(NeptuneSmoke.vertices.count(_.label == "GraphRun"), 1)
    assert(NeptuneSmoke.validation.passed, NeptuneSmoke.validation.failed.toString)
  }

  test("SMOKE (emulator): all 18 read templates answer with the fixture's rows") {
    val neptune = NeptuneEmulator()
    NeptuneSmoke.vertices.foreach(neptune.addVertex)
    NeptuneSmoke.edges.foreach(neptune.addEdge)
    NeptuneSmoke.check(NeptuneFixture.store(neptune))
    // the check really ran every template of the adapter
    val asked = neptune.queries.map(_._1).toVector
    scholarchain.storage.neptune.CypherTemplates.All.foreach { t =>
      assert(asked.exists(_.startsWith(t.text)), s"${t.id} was not exercised by the smoke check")
    }
  }
