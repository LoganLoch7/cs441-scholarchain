package scholarchain.storage

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration

import scholarchain.core.aws.HttpOutcome
import scholarchain.core.config.*
import scholarchain.core.enums.{VectorDistance, VectorIndexKind}
import scholarchain.core.port.{ObjectKey, ProbeStatus, PutMode, WriteOutcome}
import scholarchain.core.time.TimeWindow
import scholarchain.storage.aws.RetryPolicy
import scholarchain.storage.contract.{DynamoBackend, NeptuneFixture, S3VectorsFixture}
import scholarchain.storage.testkit.{FakeTicker, S3Emulator, Samples, TestKit}
import scholarchain.storage.testkit.TestKit.right

class StorageFactorySuite extends munit.FunSuite:
  private val indexes = VectorIndexes(
    researchers = "researcher-profile-v1",
    communities = "collaboration-community-v1",
    abstracts = "paper-abstract-v1",
    paths = "collaboration-path-v1",
    topicInstitutions = "topic-institution-summary-v1"
  )

  /** A complete synthetic configuration (every value invented for tests). */
  private val config: ScholarChainConfig = ScholarChainConfig(
    configVersion = 1,
    application = ApplicationConfig("test", TestKit.Region),
    storage = StorageConfig(
      "sample-raw",
      "sample-curated",
      "sample-graph",
      "sample-rag",
      Some(
        S3LayoutConfig(
          S3LocationConfig("sample-raw", "raw/"),
          S3LocationConfig("sample-curated", "curated/"),
          S3LocationConfig("sample-graph", "graph/"),
          S3LocationConfig("sample-rag", "semantic-context/"),
          S3LocationConfig("sample-rag", "reports/"),
          S3LocationConfig("sample-rag", "logs/")
        )
      )
    ),
    neptune = NeptuneConfig("neptune.emulator.test", 8182, 3000, iamAuth = Some(true)),
    s3Vectors =
      S3VectorsConfig(S3VectorsFixture.Bucket, indexes, Some(4), Some(VectorDistance.COSINE)),
    entityResolution = EntityResolutionConfig("er-v1", 0.9, 0.1, 0.4, 0.6),
    retrieval =
      RetrievalConfig(graphLimit = 20, vectorLimit = 10, contextTokenBudget = 1000, "fusion-v1"),
    models = ModelsConfig("sample-embed", "sample-synthesis", "sample-verification"),
    operations = OperationsConfig(1000, 1, 1),
    graph = GraphConfig(Vector(TimeWindow(2015, 2020)), "participation", Map.empty, 5),
    ingestion = IngestionConfig(50, 1900, 50),
    blocking = BlockingConfig("blocking-v1", 100, 50),
    secretRefs = Map.empty,
    dynamoTables = Some(DynamoBackend.Tables)
  )

  test("the factory builds every live adapter from configuration and injected dependencies") {
    val s3 = S3Emulator()
    s3.createBucket("sample-graph")
    val dynamo = DynamoBackend.emulator()
    val vectors = S3VectorsFixture.emulator()
    val neptune = NeptuneFixture.emulator()
    def runtime(transport: scholarchain.core.aws.HttpTransport, endpoints: EndpointOverrides) =
      TestKit.runtime(transport).copy(endpoints = endpoints)

    val objects = right(
      StorageFactory.objectStore(
        config,
        TestKit.creds,
        runtime(s3, EndpointOverrides(s3 = Some(s3.endpoint)))
      )
    )
    val key = right(
      right(StorageFactory.layout(config))
        .runKey(scholarchain.storage.s3.S3Area.GRAPH, Samples.loadRun, "x.json")
    )
    assertEquals(
      objects.put(key, "{}".getBytes(UTF_8), "application/json", PutMode.CreateOnly),
      Right(WriteOutcome.Created)
    )

    val state = right(
      StorageFactory.stateStores(
        config,
        TestKit.creds,
        runtime(dynamo, EndpointOverrides(dynamodb = Some(dynamo.endpoint)))
      )
    )
    assertEquals(state.artifacts.register(Samples.artifact), Right(WriteOutcome.Created))
    assertEquals(dynamo.itemCount(DynamoBackend.Tables.artifactRegistry), 1)

    val vectorStore = right(
      StorageFactory.vectors(
        config,
        TestKit.creds,
        Samples.spec,
        Samples.loadRun,
        runtime(vectors, EndpointOverrides(s3Vectors = Some(vectors.endpoint)))
      )
    )
    assertEquals(
      right(vectorStore.put(VectorIndexKind.RESEARCHER_PROFILE, Vector(Samples.vector(1)))).written,
      1
    )
    assert(
      vectorStore
        .query(VectorIndexKind.RESEARCHER_PROFILE, Samples.unit(1.0, 0.0, 0.0, 0.0), 11, None)
        .isLeft,
      "retrieval.vectorLimit binds"
    )

    val graph = right(
      StorageFactory.graph(config, TestKit.creds, runtime(neptune, EndpointOverrides()), 1000)
    )
    assertEquals(graph.graphRun(), Right(Samples.graphInfo))
    assertEquals(
      neptune.requests.head.uri.toString,
      "https://neptune.emulator.test:8182/openCypher"
    )
    assert(graph.researchersByName("x", 21).isLeft, "retrieval.graphLimit binds")
  }

  test("the factory builds the bulk-loader client, signed for neptune-db, only with iamAuth set") {
    import scholarchain.storage.neptune.{BulkLoadSettings, LoaderRequest}
    import scholarchain.storage.testkit.NeptuneLoaderEmulator
    val emulator = NeptuneLoaderEmulator()
    val rt = TestKit.runtime(emulator)
    val cfg = config.copy(neptune =
      config.neptune.copy(
        loaderRoleArn = Some("arn:aws:iam::000000000000:role/sample-loader"),
        bulkLoadS3Prefix = Some("s3://sample-graph/graph/")
      )
    )
    val client = right(StorageFactory.bulkLoader(cfg, TestKit.creds, rt))
    val request =
      LoaderRequest.json(right(BulkLoadSettings.fromConfig(cfg)), "runs/run-x/neptune/csv/")
    assertEquals(client.start(request), Right(emulator.LoadId))
    assertEquals(emulator.requests.head.uri.toString, "https://neptune.emulator.test:8182/loader")
    assert(TestKit.signedFor(emulator.requests.head, "neptune-db"))
    val noAuth = cfg.copy(neptune = cfg.neptune.copy(iamAuth = None))
    assert(StorageFactory.bulkLoader(noAuth, TestKit.creds, rt).isLeft)
  }

  test("default endpoints are the regional AWS hosts of the configured region") {
    val seen = scala.collection.mutable.Buffer.empty[String]
    val transport = scholarchain.storage.testkit.RecordingTransport { req =>
      seen += req.uri.getHost
      HttpOutcome.Failed("offline")
    }
    val rt = TestKit.runtime(transport).copy(retryPolicy = RetryPolicy.Once)
    right(StorageFactory.objectStore(config, TestKit.creds, rt))
      .head(right(ObjectKey.of("sample-graph", "k")))
    right(StorageFactory.stateStores(config, TestKit.creds, rt)).evidence
      .getBundle(Samples.ref("bundle:x"))
    right(StorageFactory.vectors(config, TestKit.creds, Samples.spec, Samples.loadRun, rt))
      .verifyIndex(VectorIndexKind.PAPER_ABSTRACT)
    right(StorageFactory.graph(config, TestKit.creds, rt, 100)).graphRun()
    assertEquals(
      seen.toVector,
      Vector(
        "sample-graph.s3.us-east-2.amazonaws.com",
        "dynamodb.us-east-2.amazonaws.com",
        "s3vectors.us-east-2.api.aws",
        "neptune.emulator.test"
      )
    )
  }

  test(
    "fail closed: a configured index name that differs from the fixed name builds no vector adapter"
  ) {
    val renamed = config.copy(s3Vectors =
      config.s3Vectors.copy(indexes = indexes.copy(abstracts = "paper-abstract-v2"))
    )
    val rt = TestKit.runtime(S3VectorsFixture.emulator())
    val error = StorageFactory.vectors(renamed, TestKit.creds, Samples.spec, Samples.loadRun, rt)
    assert(error.left.exists(_.contains("PAPER_ABSTRACT")), error.toString)
  }

  test(
    "fail closed: missing sections, a spec that disagrees with the configuration, bad settings"
  ) {
    val rt = TestKit.runtime(S3VectorsFixture.emulator())
    def vectors(c: ScholarChainConfig, spec: scholarchain.core.port.EmbeddingSpec = Samples.spec) =
      StorageFactory.vectors(c, TestKit.creds, spec, Samples.loadRun, rt)
    assert(vectors(config).isRight)
    assert(vectors(config.copy(s3Vectors = config.s3Vectors.copy(dimension = None))).isLeft)
    assert(vectors(config.copy(s3Vectors = config.s3Vectors.copy(distanceMetric = None))).isLeft)
    assert(vectors(config.copy(s3Vectors = config.s3Vectors.copy(dimension = Some(8)))).isLeft)
    assert(vectors(config, Samples.spec.copy(distance = VectorDistance.EUCLIDEAN)).isLeft)
    assert(vectors(config, Samples.spec.copy(dimension = 5000)).isLeft)
    assert(
      vectors(config.copy(s3Vectors = config.s3Vectors.copy(vectorBucket = "Bad_Bucket"))).isLeft
    )
    assert(StorageFactory.stateStores(config.copy(dynamoTables = None), TestKit.creds, rt).isLeft)
    assert(StorageFactory.layout(config.copy(storage = config.storage.copy(layout = None))).isLeft)
    assert(
      StorageFactory
        .graph(config.copy(neptune = config.neptune.copy(iamAuth = None)), TestKit.creds, rt, 100)
        .isLeft
    )
    assert(
      StorageFactory
        .graph(
          config.copy(neptune = config.neptune.copy(endpoint = "bad host/")),
          TestKit.creds,
          rt,
          100
        )
        .isLeft
    )
    assert(StorageFactory.graph(config, TestKit.creds, rt, 0).isLeft)
    assert(
      StorageFactory
        .graph(
          config.copy(retrieval = config.retrieval.copy(graphLimit = 9000)),
          TestKit.creds,
          rt,
          100
        )
        .isLeft
    )
    assert(
      StorageFactory
        .objectStore(
          config.copy(application = ApplicationConfig("test", "not a region")),
          TestKit.creds,
          rt
        )
        .isLeft
    )
    assert(
      StorageFactory
        .objectStore(config, TestKit.creds, rt.copy(retryPolicy = RetryPolicy(0, 0, 0, 0)))
        .isLeft
    )
    assert(
      StorageFactory.objectStore(config, TestKit.creds, rt.copy(httpTimeout = Duration.ZERO)).isLeft
    )
  }

  test("probes are read-only, never throw, and report UP only for a working dependency in time") {
    val s3 = S3Emulator()
    s3.createBucket("sample-graph")
    val ticker = FakeTicker()
    val objects = right(
      StorageFactory.objectStore(
        config,
        TestKit.creds,
        TestKit.runtime(s3).copy(endpoints = EndpointOverrides(s3 = Some(s3.endpoint)))
      )
    )
    val layout = right(StorageFactory.layout(config))
    val probe = StorageProbes.s3(objects, layout, scholarchain.storage.s3.S3Area.GRAPH, ticker)
    assertEquals(probe.name, "s3")
    assertEquals(probe.probe(Duration.ofSeconds(1)), ProbeStatus.UP)
    // the raw area's bucket does not exist in this emulator
    assertEquals(
      StorageProbes
        .s3(objects, layout, scholarchain.storage.s3.S3Area.RAW, ticker)
        .probe(Duration.ofSeconds(1)),
      ProbeStatus.DOWN
    )
    assertEquals(s3.requests.map(_.method).distinct.toVector, Vector("GET"))
    // never an unprefixed listing: the probe lists under <area prefix>runs/
    assertEquals(
      s3.requests.map(_.uri.getRawQuery).flatMap(_.split('&').find(_.startsWith("prefix="))).toSet,
      Set("prefix=graph%2Fruns%2F", "prefix=raw%2Fruns%2F")
    )

    val dynamo = DynamoBackend.emulator()
    val items = right(
      StorageFactory.itemStore(
        config,
        TestKit.creds,
        TestKit
          .runtime(dynamo)
          .copy(endpoints = EndpointOverrides(dynamodb = Some(dynamo.endpoint)))
      )
    )
    assertEquals(
      StorageProbes
        .dynamodb(items, DynamoBackend.Tables.evidence, ticker)
        .probe(Duration.ofSeconds(1)),
      ProbeStatus.UP
    )
    assertEquals(
      StorageProbes.dynamodb(items, "no-such-table", ticker).probe(Duration.ofSeconds(1)),
      ProbeStatus.DOWN
    )
    assertEquals(dynamo.itemCount(DynamoBackend.Tables.evidence), 0)

    val neptune = NeptuneFixture.emulator()
    assertEquals(
      StorageProbes.neptune(NeptuneFixture.store(neptune), ticker).probe(Duration.ofSeconds(1)),
      ProbeStatus.UP
    )
    val vectors = S3VectorsFixture.emulator()
    val vectorStore = S3VectorsFixture.store(vectors)
    assertEquals(
      StorageProbes
        .s3Vectors(vectorStore, VectorIndexKind.COLLABORATION_PATH, ticker)
        .probe(Duration.ofSeconds(1)),
      ProbeStatus.UP
    )
    assertEquals(vectors.callsOf("PutVectors").size, 0)

    val slow = StorageProbes.of("slow", ticker) { () => ticker.advanceMs(1500); Right(()) }
    assertEquals(slow.probe(Duration.ofSeconds(1)), ProbeStatus.DOWN)
    val throwing = StorageProbes.of("throwing", ticker)(() =>
      throw IllegalStateException(TestKit.SentinelSecret)
    )
    assertEquals(throwing.probe(Duration.ofSeconds(1)), ProbeStatus.DOWN)
  }
