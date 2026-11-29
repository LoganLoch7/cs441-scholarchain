package scholarchain.storage.contract

import scholarchain.core.enums.VectorIndexKind
import scholarchain.core.port.{
  PortError,
  VectorFilter,
  VectorPutResult,
  VectorRecord,
  VectorStore,
  VectorWriter
}
import scholarchain.storage.memory.InMemoryVectors
import scholarchain.storage.testkit.{FakeTicker, S3VectorsEmulator, Samples, TestKit}
import scholarchain.storage.testkit.TestKit.right
import scholarchain.storage.vectors.{
  S3VectorsSettings,
  S3VectorsStore,
  VectorBulkWriter,
  VectorFilters,
  VectorPlanning
}

/** The VectorStore / VectorWriter port contract, run against the in-memory fake and the S3 Vectors
  * adapter over its emulator. `fresh(limit)` returns an empty store whose five indexes use
  * `Samples.spec` and whose configured `retrieval.vectorLimit` is `limit`.
  */
abstract class VectorStoreContract extends munit.FunSuite:
  val Profiles: VectorIndexKind = VectorIndexKind.RESEARCHER_PROFILE
  val Abstracts: VectorIndexKind = VectorIndexKind.PAPER_ABSTRACT
  def fresh(vectorLimit: Int = 50): VectorStore & VectorWriter

  import Samples.{unit, vector}

  private def put(store: VectorWriter, records: VectorRecord*): VectorPutResult =
    val result = right(store.put(Profiles, records.toVector))
    assertEquals(VectorPutResult.validate(result, records.toVector.map(_.key)), Vector.empty)
    result

  private def codes(r: VectorPutResult): Vector[String] =
    r.rejected.map(x => VectorPlanning.codeOf(x.reason))

  test(
    "put writes new vectors; get returns them unchanged, in request order, omitting unknown keys"
  ) {
    val store = fresh()
    val (a, b, c) = (vector(1), vector(2), vector(3))
    assertEquals(put(store, a, b), VectorPutResult(2, 0, Vector.empty))
    assertEquals(store.get(Profiles, Vector(b.key, c.key, a.key)), Right(Vector(b, a)))
    assertEquals(store.get(Abstracts, Vector(a.key)), Right(Vector.empty))
    assertEquals(store.indexSpec(Profiles), Samples.spec)
  }

  test("an empty list in the metadata round-trips as the empty list") {
    val store = fresh()
    val a = vector(1)
    assertEquals(a.metadata.topicIds, Vector.empty)
    assertEquals(a.metadata.institutionIds, Vector.empty)
    put(store, a)
    assertEquals(right(store.get(Profiles, Vector(a.key))).map(_.metadata), Vector(a.metadata))
  }

  test("idempotent put: the same vector again is skippedUnchanged") {
    val store = fresh()
    put(store, vector(1), vector(2))
    assertEquals(put(store, vector(1), vector(2), vector(3)), VectorPutResult(1, 2, Vector.empty))
  }

  test("a stored key with another text is rejected and never overwritten") {
    val store = fresh()
    val original = vector(1)
    put(store, original)
    val changed = vector(1, text = "another text under the same key")
    assertEquals(changed.key, original.key)
    val result = put(store, changed, vector(2))
    assertEquals(result.written, 1)
    assertEquals(codes(result), Vector(VectorPlanning.KeyConflict))
    assertEquals(result.rejected.map(_.key), Vector(changed.key))
    assertEquals(store.get(Profiles, Vector(original.key)), Right(Vector(original)))
  }

  test("invalid vectors are rejected one by one; the valid ones of the batch are written") {
    val store = fresh()
    val good = vector(1)
    val wrongDimension = vector(2, values = Vector(1.0f, 0.0f, 0.0f))
    val notFinite = vector(3, values = Vector(Float.NaN, 0.0f, 0.0f, 1.0f))
    val infinite = vector(4, values = Vector(Float.PositiveInfinity, 0.0f, 0.0f, 1.0f))
    val zero = vector(5, values = Vector(0.0f, 0.0f, 0.0f, 0.0f))
    val oversize =
      vector(6, topics = (0 until 16).toVector.map(i => Samples.ref("topic:" + ("t" * 180) + i)))
    val badUri = vector(7)
    val badUriRecord =
      badUri.copy(metadata = badUri.metadata.copy(textS3Uri = "https://not-s3/text"))
    val notUnit = vector(8, values = Vector(3.0f, 0.0f, 0.0f, 0.0f))
    val result =
      put(store, good, wrongDimension, notFinite, infinite, zero, oversize, badUriRecord, notUnit)
    assertEquals(result.written, 1)
    assertEquals(result.skippedUnchanged, 0)
    assertEquals(
      result.rejected.map(r => r.key -> VectorPlanning.codeOf(r.reason)),
      Vector(
        wrongDimension.key -> VectorPlanning.DimensionMismatch,
        notFinite.key -> VectorPlanning.NonFinite,
        infinite.key -> VectorPlanning.NonFinite,
        zero.key -> VectorPlanning.ZeroVector,
        oversize.key -> VectorPlanning.MetadataTooLarge,
        badUriRecord.key -> VectorPlanning.InvalidRecord,
        notUnit.key -> VectorPlanning.InvalidRecord
      )
    )
    assertEquals(
      right(store.get(Profiles, Vector(good.key, zero.key, oversize.key))).map(_.key),
      Vector(good.key)
    )
  }

  test("the port refuses a batch with a repeated key, an empty batch and more than 500 vectors") {
    val store = fresh()
    store.put(Profiles, Vector(vector(1), vector(1))) match
      case Left(PortError.Rejected("DUPLICATE_KEY", _)) => ()
      case other => fail(s"expected DUPLICATE_KEY, got $other")
    assert(store.put(Profiles, Vector.empty).isLeft)
    val many = (0 until VectorWriter.MaxBatch + 1).toVector.map(i => vector(100 + i))
    store.put(Profiles, many) match
      case Left(PortError.Rejected("BATCH_OUT_OF_RANGE", _)) => ()
      case other => fail(s"expected BATCH_OUT_OF_RANGE, got $other")
    assertEquals(store.get(Profiles, Vector(vector(1).key)), Right(Vector.empty))
  }

  test("the bulk writer keeps the first occurrence of a repeated key and rejects every later one") {
    val store = fresh()
    val first = vector(1)
    val laterSame = vector(1)
    val laterOther = vector(1, text = "another text")
    val result = right(
      VectorBulkWriter.putAll(store, Profiles, Vector(first, vector(2), laterSame, laterOther))
    )
    assertEquals(result.result, VectorPutResult(2, 0, Vector.empty))
    assertEquals(result.duplicateInputs.map(_.key), Vector(first.key, first.key))
    assert(
      result.duplicateInputs.forall(r =>
        VectorPlanning.codeOf(r.reason) == VectorPlanning.DuplicateInput
      )
    )
    assertEquals(result.submitted, 4)
    assertEquals(
      VectorPutResult.validate(result.result, Vector(first.key, vector(2).key)),
      Vector.empty
    )
    assertEquals(store.get(Profiles, Vector(first.key)), Right(Vector(first)))
  }

  test("the bulk writer splits more than 500 vectors into port-sized batches") {
    val store = fresh()
    val many = (0 until 620).toVector.map(i => vector(1000 + i))
    val result = right(VectorBulkWriter.putAll(store, Profiles, many))
    assertEquals(result.batches, 2)
    assertEquals(result.result, VectorPutResult(620, 0, Vector.empty))
    assertEquals(
      right(VectorBulkWriter.putAll(store, Profiles, many)).result,
      VectorPutResult(0, 620, Vector.empty)
    )
  }

  test("get refuses more than 100 keys, no key and a repeated key") {
    val store = fresh()
    val keys = (0 until 101).toVector.map(i => vector(i).key)
    assert(store.get(Profiles, keys).isLeft)
    assert(store.get(Profiles, Vector.empty).isLeft)
    assert(store.get(Profiles, Vector(keys.head, keys.head)).isLeft)
    assertEquals(store.get(Profiles, keys.take(100)), Right(Vector.empty))
  }

  test("query returns the nearest vectors first and at most topK") {
    val store = fresh()
    val near = vector(1, values = unit(1.0, 0.0, 0.0, 0.0))
    val mid = vector(2, values = unit(1.0, 1.0, 0.0, 0.0))
    val far = vector(3, values = unit(0.0, 0.0, 1.0, 0.0))
    put(store, far, near, mid)
    val hits = right(store.query(Profiles, unit(1.0, 0.0, 0.0, 0.0), 2, None))
    assertEquals(hits.items.map(_.key), Vector(near.key, mid.key))
    assert(hits.items.head.distance <= hits.items(1).distance)
    assertEquals(hits.items.head.metadata, near.metadata)
    assertEquals(hits.items.map(_.index), Vector(Profiles, Profiles))
    assertEquals(hits.templateId, VectorPlanning.QueryTemplateId)
    assertEquals(hits.producingRunId, Samples.loadRun)
    assertEquals(
      right(store.query(Abstracts, unit(1.0, 0.0, 0.0, 0.0), 2, None)).items,
      Vector.empty
    )
  }

  test("query filters: researcher, window, year range, source, topic, document type, conjunction") {
    val store = fresh()
    val t1 = Samples.ref("topic:openalex:T1")
    val t2 = Samples.ref("topic:openalex:T2")
    val a = vector(1, topics = Vector(t1, t2))
    val b = vector(2, topics = Vector(t2), key = Samples.late)
    val c = vector(3, dataset = "sample-snapshot-2")
    put(store, a, b, c)
    val q = unit(1.0, 1.0, 1.0, 1.0)
    def keys(f: VectorFilter) = right(store.query(Profiles, q, 10, Some(f))).items.map(_.key).toSet
    assertEquals(keys(VectorFilters.researcher(Samples.researcherIds(1))), Set(a.key))
    assertEquals(keys(VectorFilters.window(Samples.late)), Set(b.key))
    assertEquals(keys(VectorFilters.yearWindow(2015, 2020)), Set(a.key, c.key))
    assertEquals(keys(VectorFilters.yearWindow(2015, 2026)), Set(a.key, b.key, c.key))
    assertEquals(keys(VectorFilters.source("sample-snapshot-2")), Set(c.key))
    assertEquals(keys(VectorFilters.topic(t2)), Set(a.key, b.key))
    assertEquals(
      keys(VectorFilter.In("topicIds", Vector(t1.value, "topic:openalex:T9"))),
      Set(a.key)
    )
    assertEquals(
      keys(VectorFilter.In("sourceDataset", Vector("sample-snapshot-2", "x"))),
      Set(c.key)
    )
    assertEquals(keys(VectorFilters.documentType("researcher-profile")), Set(a.key, b.key, c.key))
    assert(keys(VectorFilters.documentType("work-summary")).isEmpty)
    assert(keys(VectorFilters.institution(Samples.institutionId)).isEmpty)
    assertEquals(
      keys(VectorFilters.all(VectorFilters.topic(t2), VectorFilters.window(Samples.early))),
      Set(a.key)
    )
  }

  test(
    "query rejects, never clamps: topK above the configured limit or 100, wrong dimension, bad filter"
  ) {
    val store = fresh(vectorLimit = 5)
    val q = unit(1.0, 0.0, 0.0, 0.0)
    assert(store.query(Profiles, q, 5, None).isRight)
    assert(store.query(Profiles, q, 6, None).isLeft)
    assert(store.query(Profiles, q, 0, None).isLeft)
    assert(fresh(vectorLimit = 1000).query(Profiles, q, VectorStore.MaxTopK + 1, None).isLeft)
    assert(store.query(Profiles, Vector(1.0f, 0.0f), 1, None).isLeft)
    assert(store.query(Profiles, Vector(Float.NaN, 0.0f, 0.0f, 0.0f), 1, None).isLeft)
    assert(store.query(Profiles, q, 1, Some(VectorFilter.Eq("textS3Uri", "s3://x/y"))).isLeft)
    assert(
      store.query(Profiles, q, 1, Some(VectorFilter.Range("windowStartYear", None, None))).isLeft
    )
  }

final class InMemoryVectorStoreContractSuite extends VectorStoreContract:
  def fresh(vectorLimit: Int): VectorStore & VectorWriter =
    InMemoryVectors(
      VectorIndexKind.values.map(_ -> Samples.spec).toMap,
      vectorLimit,
      Samples.loadRun,
      FakeTicker()
    )

object S3VectorsFixture:
  val Bucket = "sample-vectors"

  /** An emulator holding the five fixed indexes with the sample dimension and metric. */
  def emulator(): S3VectorsEmulator =
    val e = S3VectorsEmulator()
    VectorIndexKind.values.foreach(k =>
      e.createIndex(Bucket, k.indexName, Samples.spec.dimension, "cosine")
    )
    e

  def store(
      e: S3VectorsEmulator,
      vectorLimit: Int = 50,
      settings: S3VectorsSettings = S3VectorsSettings()
  ): S3VectorsStore =
    S3VectorsStore(
      TestKit.http(e, "s3vectors"),
      e.endpoint,
      Bucket,
      VectorIndexKind.values.map(_ -> Samples.spec).toMap,
      vectorLimit,
      Samples.loadRun,
      TestKit.quickRetry,
      FakeTicker(),
      settings
    )

final class S3VectorsStoreContractSuite extends VectorStoreContract:
  def fresh(vectorLimit: Int): VectorStore & VectorWriter =
    S3VectorsFixture.store(S3VectorsFixture.emulator(), vectorLimit)
