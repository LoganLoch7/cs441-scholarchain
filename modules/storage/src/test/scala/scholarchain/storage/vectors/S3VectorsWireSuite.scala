package scholarchain.storage.vectors

import java.net.URI

import scholarchain.core.aws.HttpOutcome
import scholarchain.core.enums.VectorIndexKind
import scholarchain.core.port.{
  PortError,
  VectorFilter,
  VectorMetadata,
  VectorPutResult,
  VectorRecord
}
import scholarchain.storage.contract.S3VectorsFixture
import scholarchain.storage.testkit.{S3VectorsEmulator, Samples, TestKit}
import scholarchain.storage.testkit.TestKit.right

class S3VectorsWireSuite extends munit.FunSuite:
  import S3VectorsFixture.Bucket
  import Samples.vector

  private val Profiles = VectorIndexKind.RESEARCHER_PROFILE
  private val ProfilesName = "researcher-profile-v1"

  private def fixture(
      settings: S3VectorsSettings = S3VectorsSettings()
  ): (S3VectorsEmulator, S3VectorsStore) =
    val emulator = S3VectorsFixture.emulator()
    (emulator, S3VectorsFixture.store(emulator, settings = settings))

  private def put(store: S3VectorsStore, records: Vector[VectorRecord]): VectorPutResult =
    val result = right(store.put(Profiles, records))
    assertEquals(VectorPutResult.validate(result, records.map(_.key)), Vector.empty)
    result

  // ---------------------------------------------------------------- wire shapes

  test("wire: a put verifies the index, reads the keys' metadata, then sends PutVectors") {
    val (emulator, store) = fixture()
    val a = vector(1, topics = Vector(Samples.ref("topic:openalex:T1")))
    put(store, Vector(a))
    assertEquals(emulator.calls.map(_._1).toVector, Vector("GetIndex", "GetVectors", "PutVectors"))
    val requests = emulator.requests.toVector
    assertEquals(requests.map(_.method).distinct, Vector("POST"))
    assertEquals(requests.map(_.uri.getPath), Vector("/GetIndex", "/GetVectors", "/PutVectors"))
    assert(requests.forall(_.header("content-type").contains("application/json")))
    assert(requests.forall(TestKit.signedFor(_, "s3vectors")))
    assertEquals(
      S3VectorsStore.endpointFor("us-east-2"),
      URI("https://s3vectors.us-east-2.api.aws")
    )
    val Vector(getIndex, getVectors, putVectors) = emulator.calls.map(_._2).toVector: @unchecked
    assertEquals(getIndex, ujson.Obj("vectorBucketName" -> Bucket, "indexName" -> ProfilesName))
    assertEquals(
      getVectors,
      ujson.Obj(
        "vectorBucketName" -> Bucket,
        "indexName" -> ProfilesName,
        "keys" -> ujson.Arr(a.key.value),
        "returnData" -> false,
        "returnMetadata" -> true
      )
    )
    assertEquals(putVectors.obj.keySet.toSet, Set("vectorBucketName", "indexName", "vectors"))
    val sent = putVectors("vectors")(0)
    assertEquals(sent.obj.keySet.toSet, Set("key", "data", "metadata"))
    assertEquals(sent("key").str, a.key.value)
    assertEquals(sent("data")("float32").arr.map(_.num.toFloat).toVector, a.values)
    val metadata = sent("metadata").obj
    assertEquals(metadata.keySet.toSet, VectorMetadata.serviceKeys(a.metadata).toSet)
    assertEquals(metadata("topicIds"), ujson.Arr("topic:openalex:T1"))
    assertEquals(metadata("windowStartYear"), ujson.Num(2015))
    assertEquals(metadata("textS3Uri").str, a.metadata.textS3Uri)
    assertEquals(metadata("textHash").str, a.metadata.textHash)
  }

  test("wire: empty lists and absent options are OMITTED from the metadata; no text is ever sent") {
    val (emulator, store) = fixture()
    val a = vector(1)
    val bare = a.copy(metadata =
      a.metadata.copy(windowKey = None, windowStartYear = None, windowEndYear = None)
    )
    put(store, Vector(bare))
    val metadata = emulator.callsOf("PutVectors").head("vectors")(0)("metadata").obj
    assertEquals(
      metadata.keySet.toSet,
      Set(
        "subjectId",
        "documentType",
        "researcherIds",
        "sourceDataset",
        "sourceVersion",
        "dataScope",
        "textS3Uri",
        "textHash",
        "embeddingModel",
        "runId"
      )
    )
    assert(!metadata.values.exists(v => v.arrOpt.exists(_.isEmpty) || v.isNull))
    assert(metadata.size <= 50)
    assert(!ujson.write(emulator.callsOf("PutVectors").head).contains("Synthetic profile text"))
  }

  test(
    "wire: a query sends topK, the vector, the translated filter and asks for metadata and distance"
  ) {
    val (emulator, store) = fixture()
    val q = Samples.unit(1.0, 0.0, 0.0, 0.0)
    right(store.query(Profiles, q, 3, Some(VectorFilters.researcher(Samples.researcherIds(0)))))
    assertEquals(
      emulator.calls.map(_._1).toVector,
      Vector("QueryVectors"),
      "a query does not call GetIndex"
    )
    val body = emulator.calls.head._2
    assertEquals(
      body,
      ujson.Obj(
        "vectorBucketName" -> Bucket,
        "indexName" -> ProfilesName,
        "topK" -> 3,
        "queryVector" -> ujson.Obj("float32" -> ujson.Arr(1.0, 0.0, 0.0, 0.0)),
        "returnMetadata" -> true,
        "returnDistance" -> true,
        "filter" -> ujson.Obj("researcherIds" -> ujson.Obj("$eq" -> Samples.researcherIds(0).value))
      )
    )
  }

  test("filter translation uses documented forms only and never drops a condition") {
    import S3VectorsWire.filterJson
    assertEquals(
      filterJson(VectorFilter.Eq("sourceDataset", "s1")),
      ujson.Obj("sourceDataset" -> ujson.Obj("$eq" -> "s1"))
    )
    assertEquals(
      filterJson(VectorFilter.In("documentType", Vector("a", "b"))),
      ujson.Obj("documentType" -> ujson.Obj("$in" -> ujson.Arr("a", "b")))
    )
    // `$in` on a list-valued key is not documented: `$or` of `$eq` (documented to match any element)
    assertEquals(
      filterJson(VectorFilter.In("topicIds", Vector("t:1", "t:2"))),
      ujson.Obj(
        "$or" -> ujson.Arr(
          ujson.Obj("topicIds" -> ujson.Obj("$eq" -> "t:1")),
          ujson.Obj("topicIds" -> ujson.Obj("$eq" -> "t:2"))
        )
      )
    )
    assertEquals(
      filterJson(VectorFilter.In("topicIds", Vector("t:1"))),
      ujson.Obj("topicIds" -> ujson.Obj("$eq" -> "t:1"))
    )
    assertEquals(
      filterJson(VectorFilter.Range("windowStartYear", Some(2015), Some(2020))),
      ujson.Obj(
        "$and" -> ujson.Arr(
          ujson.Obj("windowStartYear" -> ujson.Obj("$gte" -> 2015)),
          ujson.Obj("windowStartYear" -> ujson.Obj("$lte" -> 2020))
        )
      )
    )
    assertEquals(
      filterJson(VectorFilters.yearWindow(2015, 2020)),
      ujson.Obj(
        "$and" -> ujson.Arr(
          ujson.Obj("windowStartYear" -> ujson.Obj("$gte" -> 2015)),
          ujson.Obj("windowEndYear" -> ujson.Obj("$lte" -> 2020))
        )
      )
    )
    val operators = "\\$[a-z]+".r
      .findAllIn(
        ujson.write(
          filterJson(
            VectorFilters.all(
              VectorFilters.yearWindow(1, 2),
              VectorFilter.In("topicIds", Vector("a", "b")),
              VectorFilter.In("communityId", Vector("c"))
            )
          )
        )
      )
      .toSet
    assertEquals(operators, Set("$and", "$gte", "$lte", "$or", "$eq", "$in"))
    assertEquals(
      Vector(
        VectorFilters.window(Samples.early),
        VectorFilters.source("d"),
        VectorFilters.topic(Samples.topicId),
        VectorFilters.institution(Samples.institutionId),
        VectorFilters.community(Samples.communityId(Samples.early, Samples.researcherIds(0))),
        VectorFilters.documentType("researcher-profile")
      ).flatMap(VectorFilter.validate),
      Vector.empty
    )
  }

  // ---------------------------------------------------------------- batching

  test("put splits by count: every PutVectors call holds at most maxPutBatch vectors") {
    val (emulator, store) = fixture(S3VectorsSettings(maxPutBatch = 3))
    val records = (0 until 8).toVector.map(i => vector(10 + i))
    assertEquals(put(store, records), VectorPutResult(8, 0, Vector.empty))
    assertEquals(emulator.callsOf("PutVectors").map(_("vectors").arr.size), Vector(3, 3, 2))
    assertEquals(emulator.stored(Bucket, ProfilesName).size, 8)
    assert(S3VectorsSettings.check(S3VectorsSettings(maxPutBatch = 501)).isLeft)
    assert(S3VectorsSettings.check(S3VectorsSettings(maxGetKeys = 101)).isLeft)
    assert(S3VectorsSettings.check(S3VectorsSettings(maxPayloadBytes = 21 * 1024 * 1024)).isLeft)
    assertEquals(S3VectorsSettings().maxPutBatch, 500)
  }

  test("put splits by payload: no request body exceeds the payload bound") {
    val bound = 2048
    val (emulator, store) = fixture(S3VectorsSettings(maxPayloadBytes = bound))
    emulator.maxPayloadBytes = bound
    val records = (0 until 9).toVector.map(i => vector(20 + i))
    assertEquals(put(store, records), VectorPutResult(9, 0, Vector.empty))
    val puts = emulator.requests.toVector.filter(_.uri.getPath == "/PutVectors")
    assert(puts.size > 1, "nine vectors do not fit one 2 KiB request")
    assert(puts.forall(_.body.length <= bound))
    assertEquals(emulator.callsOf("PutVectors").map(_("vectors").arr.size).sum, 9)
  }

  test("a vector that cannot fit a request alone is rejected; the others are written") {
    val (emulator, store) = fixture(S3VectorsSettings(maxPayloadBytes = 1400))
    val big =
      vector(1, topics = (0 until 12).toVector.map(i => Samples.ref("topic:" + ("t" * 90) + i)))
    assert(S3VectorsWire.size(S3VectorsWire.vectorJson(big)) > 1400)
    assert(S3VectorsWire.size(S3VectorsWire.vectorJson(vector(2))) < 1200)
    val result = put(store, Vector(vector(2), big))
    assertEquals(result.written, 1)
    assertEquals(
      result.rejected.map(r => r.key -> VectorPlanning.codeOf(r.reason)),
      Vector(big.key -> VectorPlanning.PayloadTooLarge)
    )
    assertEquals(emulator.stored(Bucket, ProfilesName).keySet, Set(vector(2).key.value))
  }

  test("get and the existence read are chunked: at most maxGetKeys keys per GetVectors call") {
    val (emulator, store) = fixture(S3VectorsSettings(maxGetKeys = 4))
    val records = (0 until 10).toVector.map(i => vector(30 + i))
    put(store, records)
    assertEquals(emulator.callsOf("GetVectors").map(_("keys").arr.size), Vector(4, 4, 2))
    emulator.calls.clear()
    assertEquals(store.get(Profiles, records.reverse.map(_.key)), Right(records.reverse))
    assertEquals(emulator.callsOf("GetVectors").map(_("keys").arr.size), Vector(4, 4, 2))
    assert(emulator.callsOf("GetVectors").forall(_("returnData").bool))
    assertEquals(S3VectorsSettings().maxGetKeys, 100)
  }

  // ---------------------------------------------------------------- paging

  test("query follows nextToken until it has topK hits; a short first page is never the result") {
    val (emulator, store) = fixture()
    val records = (0 until 7).toVector.map(i =>
      vector(40 + i, values = Samples.unit(1.0, i.toDouble / 10.0, 0.0, 0.0))
    )
    put(store, records)
    emulator.pageSize = 2
    emulator.calls.clear()
    val hits = right(store.query(Profiles, Samples.unit(1.0, 0.0, 0.0, 0.0), 5, None))
    assertEquals(hits.items.map(_.key), records.take(5).map(_.key))
    assertEquals(hits.truncated, false)
    val queries = emulator.callsOf("QueryVectors")
    assertEquals(queries.map(_.obj.get("nextToken").map(_.str)), Vector(None, Some("2"), Some("4")))
    assertEquals(queries.map(_("topK").num.toInt).distinct, Vector(5))
    // fewer matches than topK: the token ends and everything found is returned
    emulator.calls.clear()
    val all = right(store.query(Profiles, Samples.unit(1.0, 0.0, 0.0, 0.0), 50, None))
    assertEquals(all.items.size, 7)
    assertEquals(emulator.callsOf("QueryVectors").size, 4)
  }

  test("query paging is bounded: a token that never ends is an error, not an endless loop") {
    val endless = scholarchain.storage.testkit.RecordingTransport { _ =>
      TestKit.json(200, ujson.Obj("vectors" -> ujson.Arr(), "nextToken" -> "again"))
    }
    val store = S3VectorsFixture.store(
      S3VectorsFixture.emulator(),
      settings = S3VectorsSettings(maxQueryPages = 5)
    )
    val looping = S3VectorsStore(
      TestKit.http(endless, "s3vectors"),
      URI("https://s3vectors.emulator.test"),
      Bucket,
      VectorIndexKind.values.map(_ -> Samples.spec).toMap,
      50,
      Samples.loadRun,
      TestKit.quickRetry,
      scholarchain.storage.testkit.FakeTicker(),
      S3VectorsSettings(maxQueryPages = 5)
    )
    assertEquals(
      looping.query(Profiles, Samples.unit(1.0, 0.0, 0.0, 0.0), 3, None).left.map(_.errorCode),
      Left("MALFORMED")
    )
    assertEquals(endless.requests.size, 5)
    assert(store.query(Profiles, Samples.unit(1.0, 0.0, 0.0, 0.0), 3, None).isRight)
  }

  // ---------------------------------------------------------------- idempotency and rejections

  test("a repeated put never re-sends a stored vector: the adapter does not rely on overwrite") {
    val (emulator, store) = fixture()
    val records = (0 until 4).toVector.map(i => vector(50 + i))
    put(store, records)
    emulator.calls.clear()
    assertEquals(put(store, records), VectorPutResult(0, 4, Vector.empty))
    assertEquals(emulator.callsOf("PutVectors").size, 0)
    val changed = vector(50, text = "changed text")
    assertEquals(put(store, Vector(changed)).rejected.map(_.key), Vector(changed.key))
    assertEquals(emulator.overwrites, 0)
    assertEquals(emulator.callsOf("GetIndex").size, 0, "the index is verified once per store")
  }

  test(
    "a service 400 on a batch is isolated to the refused vectors; the rest of the batch is written"
  ) {
    val (emulator, store) = fixture()
    val records = (0 until 8).toVector.map(i => vector(60 + i))
    val refused = Set(records(2).key, records(5).key)
    refused.foreach(k => emulator.rejectKeys += k.value)
    val result = put(store, records)
    assertEquals(result.written, 6)
    assertEquals(result.rejected.map(_.key), Vector(records(2).key, records(5).key))
    assert(
      result.rejected.forall(r => r.reason == "SERVICE_REJECTED: ValidationException"),
      result.rejected.toString
    )
    assertEquals(
      emulator.stored(Bucket, ProfilesName).keySet,
      records.map(_.key.value).toSet -- refused.map(_.value)
    )
    assert(!TestKit.leaks(result.toString))
  }

  test("a refused sub-batch does not lose the other sub-batches") {
    val (emulator, store) = fixture(S3VectorsSettings(maxPutBatch = 2))
    val records = (0 until 6).toVector.map(i => vector(70 + i))
    emulator.rejectKeys += records(3).key.value
    val result = put(store, records)
    assertEquals(result.written, 5)
    assertEquals(result.rejected.map(_.key), Vector(records(3).key))
    assertEquals(emulator.stored(Bucket, ProfilesName).size, 5)
  }

  test(
    "when the isolation budget is spent the refused remainder is rejected as a whole, deterministically"
  ) {
    val (emulator, store) = fixture(S3VectorsSettings(maxIsolationCalls = 2))
    val records = (0 until 8).toVector.map(i => vector(80 + i))
    emulator.rejectKeys += records(0).key.value
    val result = put(store, records)
    // one split is affordable: the half without the refused key is written, the other is rejected
    assertEquals(result.written, 4)
    assertEquals(result.rejected.map(_.key), records.take(4).map(_.key))
    assert(
      result.rejected.forall(r =>
        VectorPlanning.codeOf(r.reason) == VectorPlanning.ServiceRejectedBatch
      )
    )
    assertEquals(emulator.callsOf("PutVectors").size, 3)
  }

  test(
    "transient failures are retried; a put that fails as a whole is a Left and can be repeated"
  ) {
    val (emulator, store) = fixture()
    val records = (0 until 3).toVector.map(i => vector(90 + i))
    emulator.faults.enqueue(
      TestKit
        .json(503, ujson.Obj(), Map("x-amzn-errortype" -> Vector("ServiceUnavailableException"))),
      TestKit.json(
        429,
        ujson.Obj(),
        Map("x-amzn-errortype" -> Vector("TooManyRequestsException"), "retry-after" -> Vector("1"))
      )
    )
    assertEquals(put(store, records), VectorPutResult(3, 0, Vector.empty))
    val (failing, failingStore) = fixture()
    // scripted replies, in call order: GetIndex succeeds, GetVectors finds nothing, PutVectors is denied
    val index = """{"index":{"dimension":4,"distanceMetric":"cosine","dataType":"float32"}}"""
    failing.faults.enqueue(
      HttpOutcome.Response(200, Map.empty, index.getBytes),
      TestKit.json(200, ujson.Obj("vectors" -> ujson.Arr())),
      TestKit.json(403, ujson.Obj(), Map("x-amzn-errortype" -> Vector("AccessDeniedException")))
    )
    assertEquals(failingStore.put(Profiles, records), Left(PortError.AccessDenied("s3vectors")))
    assertEquals(put(failingStore, records), VectorPutResult(3, 0, Vector.empty))
  }

  // ---------------------------------------------------------------- review fixes m1 - m5

  test("only a ValidationException 400 is isolated; any other 400 on PutVectors fails the call") {
    val (emulator, store) = fixture()
    val records = (0 until 4).toVector.map(i => vector(300 + i))
    // scripted, in call order: GetIndex, GetVectors (nothing stored), PutVectors refused
    val index = """{"index":{"dimension":4,"distanceMetric":"cosine","dataType":"float32"}}"""
    emulator.faults.enqueue(
      HttpOutcome.Response(200, Map.empty, index.getBytes),
      TestKit.json(200, ujson.Obj("vectors" -> ujson.Arr())),
      TestKit.json(400, ujson.Obj(), Map("x-amzn-errortype" -> Vector("SerializationException")))
    )
    val result = store.put(Profiles, records)
    assertEquals(
      result,
      Left(
        PortError.Rejected("SerializationException", "s3vectors HTTP 400 SerializationException")
      )
    )
    assertEquals(emulator.requests.size, 3, "no halving: the request itself was refused")
    assertEquals(emulator.stored(Bucket, ProfilesName).size, 0)
    // a 400 without any error type is not a finding about a vector either
    emulator.faults.enqueue(
      TestKit.json(200, ujson.Obj("vectors" -> ujson.Arr())),
      TestKit.json(400, ujson.Obj())
    )
    assertEquals(store.put(Profiles, records).left.map(_.errorCode), Left("REJECTED"))
    // the same records still load afterwards
    assertEquals(put(store, records), VectorPutResult(4, 0, Vector.empty))
  }

  test("the isolation budget is per sub-batch: one bad sub-batch cannot starve the next") {
    val (emulator, store) = fixture(S3VectorsSettings(maxPutBatch = 4, maxIsolationCalls = 4))
    val records = (0 until 8).toVector.map(i => vector(320 + i))
    // one refused vector in EACH sub-batch of four: each needs 2 + 2 isolation calls
    emulator.rejectKeys += records(0).key.value
    emulator.rejectKeys += records(4).key.value
    val result = put(store, records)
    assertEquals(result.written, 6)
    assertEquals(result.rejected.map(_.key), Vector(records(0).key, records(4).key))
    assert(
      result.rejected.forall(r =>
        VectorPlanning.codeOf(r.reason) == VectorPlanning.ServiceRejected
      ),
      result.rejected.toString
    )
  }

  test("an unisolated group is reported as retryable, not as a finding about its vectors") {
    val (emulator, store) = fixture(S3VectorsSettings(maxIsolationCalls = 0))
    val records = (0 until 4).toVector.map(i => vector(340 + i))
    emulator.rejectKeys += records(1).key.value
    val result = put(store, records)
    assertEquals(result.written, 0)
    assertEquals(result.rejected.size, 4)
    result.rejected.foreach { r =>
      assertEquals(VectorPlanning.codeOf(r.reason), VectorPlanning.ServiceRejectedBatch)
      assert(r.reason.contains("retryable") && r.reason.contains("not a finding about this vector"))
    }
    // the three valid vectors of the group do load when submitted again with a budget
    val retried = S3VectorsFixture.store(emulator)
    val second = put(retried, records)
    assertEquals(second.written, 3)
    assertEquals(second.rejected.map(_.key), Vector(records(1).key))
    assertEquals(emulator.stored(Bucket, ProfilesName).size, 3)
  }

  test(
    "a lost PutVectors acknowledgement: the retry re-puts identical content and counts it once"
  ) {
    val (emulator, store) = fixture()
    val records = (0 until 3).toVector.map(i => vector(360 + i))
    // the vectors are stored, then the reply is lost (a 503 reaches the adapter)
    emulator.commitThenFail.enqueue(
      TestKit
        .json(503, ujson.Obj(), Map("x-amzn-errortype" -> Vector("ServiceUnavailableException")))
    )
    assertEquals(put(store, records), VectorPutResult(3, 0, Vector.empty))
    assertEquals(emulator.callsOf("PutVectors").size, 2)
    // the retry re-sent the same three keys: the service saw an overwrite with identical content
    assertEquals(emulator.overwrites, 3)
    assertEquals(emulator.callsOf("PutVectors").map(_("vectors")).distinct.size, 1)
    assertEquals(emulator.stored(Bucket, ProfilesName).keySet, records.map(_.key.value).toSet)
    // nothing is re-sent after that: a repeat reads first and skips
    assertEquals(put(store, records), VectorPutResult(0, 3, Vector.empty))
    assertEquals(emulator.overwrites, 3)
  }

  test("get: a stored vector with out-of-range values or another dimension is Malformed") {
    val (emulator, store) = fixture()
    val good = vector(380)
    put(store, Vector(good))
    val stored = emulator.stored(Bucket, ProfilesName)(good.key.value)
    def replaced(data: ujson.Value): Unit =
      val copy = ujson.Obj.from(stored.value)
      copy("data") = ujson.Obj("float32" -> data)
      emulator.putRaw(Bucket, ProfilesName, copy)
    // 1e39 is a finite JSON number that is not a float32
    replaced(ujson.Arr(1.0e39, 0.0, 0.0, 0.0))
    assertEquals(
      store.get(Profiles, Vector(good.key)),
      Left(PortError.Malformed("s3vectors non-finite vector element"))
    )
    replaced(ujson.Arr(0.5, 0.5, 0.5))
    assertEquals(
      store.get(Profiles, Vector(good.key)),
      Left(PortError.Malformed("s3vectors vector of another dimension than the index"))
    )
    replaced(ujson.Arr(0.5, 0.5, 0.5, 0.5))
    assertEquals(right(store.get(Profiles, Vector(good.key))).map(_.key), Vector(good.key))
  }

  test("GetVectors returning a key twice is Malformed, on get and on the pre-write read") {
    val (emulator, store) = fixture()
    val records = (0 until 2).toVector.map(i => vector(390 + i))
    put(store, records)
    emulator.duplicateNextGet = true
    assertEquals(
      store.get(Profiles, records.map(_.key)),
      Left(PortError.Malformed("s3vectors returned a key twice"))
    )
    emulator.duplicateNextGet = true
    assertEquals(store.put(Profiles, records).left.map(_.errorCode), Left("MALFORMED"))
    assertEquals(put(store, records), VectorPutResult(0, 2, Vector.empty))
  }

  // ---------------------------------------------------------------- index verification

  test("a put is refused when the live index does not match the spec; nothing is written") {
    val emulator = S3VectorsEmulator()
    emulator.createIndex(Bucket, ProfilesName, 8, "cosine")
    emulator.createIndex(Bucket, "paper-abstract-v1", 4, "euclidean")
    val store = S3VectorsFixture.store(emulator)
    store.put(Profiles, Vector(vector(1))) match
      case Left(PortError.Rejected("INDEX_SPEC_MISMATCH", _)) => ()
      case other => fail(s"expected INDEX_SPEC_MISMATCH, got $other")
    store.put(VectorIndexKind.PAPER_ABSTRACT, Vector(vector(1))) match
      case Left(PortError.Rejected("INDEX_SPEC_MISMATCH", _)) => ()
      case other => fail(s"expected INDEX_SPEC_MISMATCH, got $other")
    // an index that does not exist under the FIXED name is not found (no other name is tried)
    assertEquals(
      store.put(VectorIndexKind.COLLABORATION_PATH, Vector(vector(1))).left.map(_.errorCode),
      Left("NOT_FOUND")
    )
    assertEquals(emulator.callsOf("PutVectors").size, 0)
    assertEquals(
      emulator.callsOf("GetIndex").map(_("indexName").str),
      Vector(ProfilesName, "paper-abstract-v1", "collaboration-path-v1")
    )
    assertEquals(
      VectorIndexKind.values.map(_.indexName).toVector,
      Vector(
        "researcher-profile-v1",
        "collaboration-community-v1",
        "paper-abstract-v1",
        "collaboration-path-v1",
        "topic-institution-summary-v1"
      )
    )
  }

  test("a GetIndex reply without the expected fields is Malformed, not a pass") {
    val (emulator, store) = fixture()
    emulator.faults.enqueue(TestKit.json(200, ujson.Obj("index" -> ujson.Obj("dimension" -> 4))))
    assertEquals(store.verifyIndex(Profiles).left.map(_.errorCode), Left("MALFORMED"))
    assertEquals(store.verifyIndex(Profiles), Right(()))
  }

  // ---------------------------------------------------------------- malformed stored metadata

  private def raw(metadata: ujson.Obj, key: String = vector(1).key.value): ujson.Obj =
    ujson.Obj(
      "key" -> key,
      "data" -> ujson.Obj("float32" -> ujson.Arr(1.0, 0.0, 0.0, 0.0)),
      "metadata" -> metadata
    )

  test(
    "stored metadata with a missing key, a wrong type, an oversize value or a bad textS3Uri is Malformed"
  ) {
    val good = S3VectorsWire.metadataJson(vector(1).metadata)
    assertEquals(S3VectorsWire.readMetadata(good), Right(vector(1).metadata))
    def without(k: String) = ujson.Obj.from(good.value.filterNot(_._1 == k))
    def withValue(k: String, v: ujson.Value) =
      ujson.Obj.from(good.value.toVector.filterNot(_._1 == k) :+ (k -> v))
    val cases = Vector(
      "missing textHash" -> without("textHash"),
      "missing subjectId" -> without("subjectId"),
      "wrong type" -> withValue("windowStartYear", ujson.Str("2015")),
      "list of numbers" -> withValue("researcherIds", ujson.Arr(1, 2)),
      "bad textS3Uri" -> withValue("textS3Uri", ujson.Str("https://example.test/text")),
      "oversize" -> withValue(
        "topicIds",
        ujson.Arr.from((0 until 16).map(i => ujson.Str("topic:" + ("t" * 180) + i)))
      ),
      "bad hash" -> withValue("textHash", ujson.Str("md5:abc"))
    )
    cases.foreach { (name, metadata) =>
      assert(S3VectorsWire.readMetadata(metadata).isLeft, name)
      val (emulator, store) = fixture()
      emulator.putRaw(Bucket, ProfilesName, raw(metadata))
      assertEquals(
        store.get(Profiles, Vector(vector(1).key)).left.map(_.errorCode),
        Left("MALFORMED"),
        name
      )
      assertEquals(
        store.query(Profiles, Samples.unit(1.0, 0.0, 0.0, 0.0), 1, None).left.map(_.errorCode),
        Left("MALFORMED"),
        name
      )
      // a put would have to decide against that metadata: it fails instead of guessing
      assertEquals(
        store.put(Profiles, Vector(vector(1))).left.map(_.errorCode),
        Left("MALFORMED"),
        name
      )
    }
    assert(S3VectorsWire.readMetadata(ujson.Str("x")).isLeft)
  }

  test(
    "a stored key that is not a chunk id, a missing vector and a non-finite distance are Malformed"
  ) {
    val (emulator, store) = fixture()
    emulator.putRaw(
      Bucket,
      ProfilesName,
      raw(S3VectorsWire.metadataJson(vector(1).metadata), key = "not-a-chunk-id")
    )
    assertEquals(
      store.query(Profiles, Samples.unit(1.0, 0.0, 0.0, 0.0), 1, None).left.map(_.errorCode),
      Left("MALFORMED")
    )
    val key = vector(1).key
    def answering(reply: ujson.Value): S3VectorsStore =
      S3VectorsStore(
        TestKit.http(
          scholarchain.storage.testkit.RecordingTransport(_ => TestKit.json(200, reply)),
          "s3vectors"
        ),
        URI("https://s3vectors.emulator.test"),
        Bucket,
        VectorIndexKind.values.map(_ -> Samples.spec).toMap,
        50,
        Samples.loadRun,
        TestKit.quickRetry,
        scholarchain.storage.testkit.FakeTicker(),
        S3VectorsSettings()
      )
    val metadata = S3VectorsWire.metadataJson(vector(1).metadata)
    val noData =
      ujson.Obj("vectors" -> ujson.Arr(ujson.Obj("key" -> key.value, "metadata" -> metadata)))
    assertEquals(
      answering(noData).get(Profiles, Vector(key)).left.map(_.errorCode),
      Left("MALFORMED")
    )
    val unasked = ujson.Obj(
      "vectors" -> ujson.Arr(
        raw(S3VectorsWire.metadataJson(vector(2).metadata), vector(2).key.value)
      )
    )
    assertEquals(
      answering(unasked).get(Profiles, Vector(key)).left.map(_.errorCode),
      Left("MALFORMED")
    )
    val noDistance =
      ujson.Obj("vectors" -> ujson.Arr(ujson.Obj("key" -> key.value, "metadata" -> metadata)))
    assertEquals(
      answering(noDistance)
        .query(Profiles, Samples.unit(1.0, 0.0, 0.0, 0.0), 1, None)
        .left
        .map(_.errorCode),
      Left("MALFORMED")
    )
    assertEquals(
      answering(ujson.Obj("vectors" -> "x"))
        .query(Profiles, Samples.unit(1.0, 0.0, 0.0, 0.0), 1, None)
        .left
        .map(_.errorCode),
      Left("MALFORMED")
    )
  }

  // ---------------------------------------------------------------- errors

  test(
    "service errors map to port errors; none carries the reply message, field list or a credential"
  ) {
    val (emulator, store) = fixture()
    def fault(status: Int, t: String) = TestKit.json(
      status,
      ujson.Obj(
        "message" -> TestKit.SentinelSecret,
        "fieldList" -> ujson.Arr(ujson.Obj("path" -> TestKit.SentinelToken))
      ),
      Map("x-amzn-errortype" -> Vector(t), "x-amzn-requestid" -> Vector(TestKit.SentinelToken))
    )
    val q = Samples.unit(1.0, 0.0, 0.0, 0.0)
    val expected = Vector(
      (400, "ValidationException", "REJECTED", 1),
      (402, "ServiceQuotaExceededException", "REJECTED", 1),
      (403, "AccessDeniedException", "ACCESS_DENIED", 1),
      (404, "NotFoundException", "NOT_FOUND", 1),
      (408, "RequestTimeoutException", "TIMEOUT", 4),
      (429, "TooManyRequestsException", "THROTTLED", 4),
      (500, "InternalServerException", "UNAVAILABLE", 4),
      (503, "ServiceUnavailableException", "UNAVAILABLE", 4)
    )
    expected.foreach { (status, errorType, errorCode, attempts) =>
      emulator.requests.clear()
      (1 to attempts).foreach(_ => emulator.faults.enqueue(fault(status, errorType)))
      val result = store.query(Profiles, q, 1, None)
      assertEquals(result.left.map(_.errorCode), Left(errorCode), s"$status $errorType")
      assertEquals(emulator.requests.size, attempts, s"$status $errorType")
      assert(!TestKit.leaks(result.toString), result.toString)
    }
  }

  // ---------------------------------------------------------------- rejected-vector records

  test("rejected vectors have a durable record that round-trips as JSON lines") {
    val (emulator, store) = fixture()
    val good = vector(1)
    val bad = vector(2, values = Vector(0.0f, 0.0f, 0.0f, 0.0f))
    emulator.rejectKeys += vector(3).key.value
    val result = put(store, Vector(good, bad, vector(3)))
    val records = result.rejected.map { r =>
      RejectedVectorRecord.of(
        Samples.loadRun,
        Samples.exportRun,
        Profiles,
        r,
        Some(vector(2).metadata.textHash)
      )
    }
    assertEquals(records.map(_.reasonCode), Vector("ZERO_VECTOR", "SERVICE_REJECTED"))
    val bytes = right(RejectedVectorRecord.encodeLines(records))
    val lines = new String(bytes, "UTF-8").split("\n").toVector
    assertEquals(lines.size, 2)
    assert(lines.forall(_.startsWith("""{"schemaVersion":"rejected-vector-v1","loadRunId":"""")))
    assertEquals(RejectedVectorRecord.decodeLines(bytes), Right(records))
    assert(!lines.exists(_.contains("float32")), "a rejection record never holds vector values")
    val invalid = records.head.copy(reasonCode = "OTHER")
    assert(RejectedVectorRecord.encodeLines(Vector(invalid)).isLeft)
    assert(
      RejectedVectorRecord
        .decodeLines("{\"schemaVersion\":\"rejected-vector-v2\"}\n".getBytes)
        .isLeft
    )
    assert(
      RejectedVectorRecord
        .encodeLines(Vector(records.head.copy(sourceExportRunId = Samples.loadRun)))
        .isLeft
    )
  }
