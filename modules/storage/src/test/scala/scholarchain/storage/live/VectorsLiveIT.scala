package scholarchain.storage.live

import scholarchain.core.config.ConfigSection
import scholarchain.core.enums.{SummaryDocumentType, VectorIndexKind}
import scholarchain.core.id.{ChunkId, Hashing, RunId}
import scholarchain.core.port.{VectorFilter, VectorKey, VectorMetadata, VectorRecord}
import scholarchain.storage.StorageFactory
import scholarchain.storage.load.{EmbeddingInput, SyntheticVectors}
import scholarchain.storage.s3.S3Area
import scholarchain.storage.testkit.Samples
import scholarchain.storage.testkit.TestKit.right
import scholarchain.storage.vectors.{S3VectorsStore, VectorPlanning}

/** (a) ADAPTER-FIXTURE VALIDATION, LIVE S3 Vectors (tier `vectors`). NEVER RUN so far; skipped
  * unless enabled (see [[LiveKit]]).
  *
  * THIS IS THE ONLY CODE THAT WOULD PUT `SYNTHETIC-TEST-ONLY` VECTORS INTO A REAL INDEX, and only
  * as a clearly labelled adapter fixture in a TEST account: the loader's live path never writes a
  * vector at all. Run it only against an index that holds nothing else (the vectors stay there).
  *
  * BOUNDS: at most 50 vectors, all SYNTHETIC-TEST-ONLY (derived from text hashes, at the configured
  * index dimension; the model label says so), at most 25 queries, at most 120 requests, and the
  * transport deadline of [[LiveKit.SuiteDeadlineMs]] counted from the first request. Vector keys
  * are chunk IDs derived from a FRESH run id, so reruns never collide. NOTHING IS DELETED: the
  * suite prints every vector key it wrote OR TRIED to write (recorded before the write); cleanup is
  * by those keys. The `textS3Uri` of the test vectors names a run-scoped key that is NOT written
  * (no text object is created by this suite).
  */
class VectorsLiveIT extends munit.FunSuite:
  override def munitTimeout: scala.concurrent.duration.Duration = LiveKit.SuiteTimeout

  private val MaxVectors = 50
  private val MaxQueries = 25
  private val MaxRequests = 120
  private val Index = VectorIndexKind.RESEARCHER_PROFILE

  private def gate(): Unit =
    val skip = LiveKit.skipReason("vectors")
    assume(skip.isEmpty, skip.getOrElse(""))

  private lazy val cfg = LiveKit.config(Set(ConfigSection.VECTOR_RUNTIME, ConfigSection.S3_LAYOUT))
  private lazy val layout = right(StorageFactory.layout(cfg))
  private lazy val run: RunId = RunId.fresh()
  private lazy val source = SyntheticVectors.ofDimension(cfg.s3Vectors.dimension.get)
  private lazy val spec = source.spec.copy(distance = cfg.s3Vectors.distanceMetric.get)
  private lazy val written = LiveKit.Written("VectorsLiveIT")
  private lazy val (store, transport) =
    val host = S3VectorsStore.endpointFor(cfg.application.region).getHost
    val (rt, capped) = LiveKit.runtime(Set(host), MaxRequests)
    (right(StorageFactory.vectors(cfg, LiveKit.credentials(), spec, run, rt)), capped)

  private var queries = 0

  /** The i-th test record: a labelled synthetic vector of a text that names this run. */
  private def record(i: Int, text: String = ""): VectorRecord =
    val subject = Samples.ref(Samples.researcherIds(i % Samples.researcherIds.size).value)
    val body = if text.isEmpty then s"SYNTHETIC live-it text $i of ${run.value}" else text
    val chunk = ChunkId.of(
      subject,
      s"live-it-${run.value.take(12)}-$i",
      SummaryDocumentType.RESEARCHER_PROFILE.token,
      None,
      s"SYNTHETIC live-it text $i of ${run.value}"
    )
    val hash = Hashing.textHash(body)
    VectorRecord(
      VectorKey.fromChunk(chunk),
      right(source.embed(EmbeddingInput(chunk, hash, body))),
      VectorMetadata(
        subjectId = subject,
        documentType = SummaryDocumentType.RESEARCHER_PROFILE.token,
        researcherIds = Vector(Samples.researcherIds(i % Samples.researcherIds.size)),
        windowKey = Some(Samples.early),
        windowStartYear = Some(Samples.early.window.startYear),
        windowEndYear = Some(Samples.early.window.endYear),
        topicIds = Vector.empty,
        institutionIds = Vector.empty,
        communityId = None,
        // a dataset IDENTITY (this suite's run), never the name of a data scope
        sourceDataset = s"live-it-${run.value}",
        sourceVersion = "live-it-fixture-v1",
        dataScope = scholarchain.core.enums.DataScope.SYNTHETIC_FIXTURE,
        textS3Uri =
          right(layout.runKey(S3Area.SEMANTIC_CONTEXT, run, s"live-it/text-$i.txt")).s3Uri,
        textHash = hash,
        embeddingModel = spec.modelLabel,
        runId = run
      )
    )

  private lazy val records: Vector[VectorRecord] = (0 until 10).toVector.map(record(_))

  override def afterAll(): Unit =
    if LiveKit.skipReason("vectors").isEmpty then
      written.print()
      println(s"LIVE-WROTE VectorsLiveIT: ${transport.requests} requests (cap $MaxRequests)")

  test("LIVE vectors: the test vectors are labelled synthetic and the index matches the spec") {
    gate()
    assert(spec.modelLabel.contains("SYNTHETIC-TEST-ONLY"))
    assertEquals(right(store.verifyIndex(Index)), ())
    assert(records.size <= MaxVectors)
  }

  test("LIVE vectors: put, idempotent re-put, read-back equality") {
    gate()
    // recorded BEFORE the write is attempted
    records.foreach(r => written.add("vector", s"${Index.indexName} key=${r.key.value}"))
    val first = right(store.put(Index, records))
    assertEquals((first.written, first.rejected), (records.size, Vector.empty))
    val again = right(store.put(Index, records))
    assertEquals((again.written, again.skippedUnchanged), (0, records.size))
    val back = right(store.get(Index, records.map(_.key)))
    assertEquals(back.map(_.key), records.map(_.key))
    assertEquals(back.map(_.metadata), records.map(_.metadata))
    back.zip(records).foreach { (got, sent) =>
      assertEquals(got.values.size, sent.values.size)
      assert(got.values.zip(sent.values).forall((a, b) => math.abs(a - b) < 1e-6), got.key.value)
    }
  }

  test("LIVE vectors: a key with another text hash is rejected and nothing is overwritten") {
    gate()
    val conflicting = record(0, text = "another text under the same key")
    val result = right(store.put(Index, Vector(conflicting.copy(key = records.head.key))))
    assertEquals(result.written, 0)
    assertEquals(result.rejected.map(r => VectorPlanning.codeOf(r.reason)), Vector("KEY_CONFLICT"))
    val kept = right(store.get(Index, Vector(records.head.key))).head
    assertEquals(kept.metadata.textHash, records.head.metadata.textHash)
  }

  test("LIVE vectors: a query with one metadata filter returns the stored vector") {
    gate()
    assert(queries < MaxQueries)
    queries += 1
    val target = records(3)
    val hits = right(
      store.query(
        Index,
        target.values,
        5,
        Some(VectorFilter.Eq("researcherIds", target.metadata.researcherIds.head.value))
      )
    )
    assert(hits.items.exists(_.key == target.key), hits.items.map(_.key.value).toString)
    assert(
      hits.items.forall(_.metadata.researcherIds.contains(target.metadata.researcherIds.head)),
      "the filter was applied"
    )
  }

  test("LIVE vectors: the suite stayed inside its bounds") {
    gate()
    assert(written.size <= MaxVectors, s"${written.size} vectors")
    assert(queries <= MaxQueries)
    assert(transport.requests <= MaxRequests, s"${transport.requests} requests")
  }
