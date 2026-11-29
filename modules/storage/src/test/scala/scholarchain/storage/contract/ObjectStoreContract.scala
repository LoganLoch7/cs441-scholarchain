package scholarchain.storage.contract

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.id.Hashing
import scholarchain.core.port.{ObjectKey, ObjectStore, PortError, PutMode, WriteOutcome}
import scholarchain.storage.memory.InMemoryObjectStore
import scholarchain.storage.s3.{S3Endpoints, S3ObjectStore}
import scholarchain.storage.testkit.{S3Emulator, TestKit}
import scholarchain.storage.testkit.TestKit.right

/** The ObjectStore port contract, run against the in-memory fake and the S3 adapter over its
  * emulator. `fresh()` returns an empty store in which the two buckets exist.
  */
abstract class ObjectStoreContract extends munit.FunSuite:
  val Bucket = "sample-graph"
  val Other = "sample-rag"
  def fresh(): ObjectStore

  private def key(k: String, bucket: String = Bucket): ObjectKey = right(ObjectKey.of(bucket, k))
  private def bytes(s: String): Array[Byte] = s.getBytes(UTF_8)
  private val Json = "application/json"

  test("create-only: created, then the same content is AlreadyPresentSameContent") {
    val store = fresh()
    val k = key("graph/runs/a/manifest.json")
    assertEquals(store.put(k, bytes("one"), Json, PutMode.CreateOnly), Right(WriteOutcome.Created))
    assertEquals(
      store.put(k, bytes("one"), Json, PutMode.CreateOnly),
      Right(WriteOutcome.AlreadyPresentSameContent)
    )
    assertEquals(right(store.get(k, 100)).map(new String(_, UTF_8)), Some("one"))
  }

  test(
    "create-only: different content is a conflict naming the existing hash; nothing is overwritten"
  ) {
    val store = fresh()
    val k = key("graph/runs/a/manifest.json")
    right(store.put(k, bytes("one"), Json, PutMode.CreateOnly))
    assertEquals(
      store.put(k, bytes("two"), Json, PutMode.CreateOnly),
      Right(WriteOutcome.ConflictDifferentContent(Hashing.sha256Hex(bytes("one"))))
    )
    assertEquals(right(store.get(k, 100)).map(new String(_, UTF_8)), Some("one"))
  }

  test("overwrite replaces the content") {
    val store = fresh()
    val k = key("graph/latest")
    right(store.put(k, bytes("one"), "text/plain", PutMode.Overwrite))
    assertEquals(
      store.put(k, bytes("two"), "text/plain", PutMode.Overwrite),
      Right(WriteOutcome.Created)
    )
    assertEquals(right(store.get(k, 100)).map(new String(_, UTF_8)), Some("two"))
  }

  test("absent objects are None, never an error") {
    val store = fresh()
    assertEquals(store.get(key("graph/none"), 10).map(_.isEmpty), Right(true))
    assertEquals(store.head(key("graph/none")), Right(None))
  }

  test("head reports size and the SHA-256 of a written object") {
    val store = fresh()
    val k = key("reports/runs/a/r.jsonl")
    right(store.put(k, bytes("hello"), Json, PutMode.CreateOnly))
    val ref = right(store.head(k)).get
    assertEquals(ref.key, k)
    assertEquals(ref.sizeBytes, 5L)
    assertEquals(ref.sha256Hex, Some(Hashing.sha256Hex(bytes("hello"))))
  }

  test("a bounded get refuses an object above maxBytes with TOO_LARGE") {
    val store = fresh()
    val k = key("raw/big.bin")
    right(store.put(k, new Array[Byte](64), "application/octet-stream", PutMode.CreateOnly))
    assert(right(store.get(k, 64)).isDefined)
    store.get(k, 63) match
      case Left(PortError.Rejected("TOO_LARGE", _)) => ()
      case other                                    => fail(s"expected TOO_LARGE, got $other")
    assert(store.get(k, -1).isLeft)
  }

  test("an unusable content type is rejected and nothing is written") {
    val store = fresh()
    val k = key("raw/x")
    assert(store.put(k, bytes("x"), "", PutMode.CreateOnly).isLeft)
    assert(store.put(k, bytes("x"), "text/plain\r\nx-injected: 1", PutMode.CreateOnly).isLeft)
    assertEquals(store.head(k), Right(None))
  }

  test("list pages through a prefix in key order and ends without a token") {
    val store = fresh()
    val keys = Vector("graph/c", "graph/a", "graph/e", "graph/b", "graph/d", "curated/z")
    keys.foreach(k => right(store.put(key(k), bytes(k), Json, PutMode.CreateOnly)))
    right(store.put(key("graph/a", Other), bytes("other bucket"), Json, PutMode.CreateOnly))
    val p1 = right(store.list(Bucket, "graph/", 2, None))
    val p2 = right(store.list(Bucket, "graph/", 2, p1.next))
    val p3 = right(store.list(Bucket, "graph/", 2, p2.next))
    assertEquals(p1.refs.map(_.key.key), Vector("graph/a", "graph/b"))
    assertEquals(p2.refs.map(_.key.key), Vector("graph/c", "graph/d"))
    assertEquals(p3.refs.map(_.key.key), Vector("graph/e"))
    assert(p1.next.isDefined && p2.next.isDefined)
    assertEquals(p3.next, None)
    assertEquals(p3.refs.map(_.sizeBytes), Vector(7L))
    assertEquals(right(store.list(Bucket, "", 1000, None)).refs.size, 6)
    assertEquals(right(store.list(Bucket, "logs/", 10, None)).refs, Vector.empty)
  }

  test("list rejects a limit outside 1..1000, a bad prefix, a bad bucket and a bad token") {
    val store = fresh()
    assert(store.list(Bucket, "graph/", 0, None).isLeft)
    assert(store.list(Bucket, "graph/", 1001, None).isLeft)
    assert(store.list(Bucket, "graph", 10, None).isLeft)
    assert(store.list("Not_A_Bucket", "graph/", 10, None).isLeft)
    assert(store.list(Bucket, "graph/", 10, Some("")).isLeft)
  }

final class InMemoryObjectStoreContractSuite extends ObjectStoreContract:
  def fresh(): ObjectStore = InMemoryObjectStore()

final class S3ObjectStoreContractSuite extends ObjectStoreContract:
  def fresh(): ObjectStore =
    val emulator = S3Emulator()
    emulator.createBucket(Bucket)
    emulator.createBucket(Other)
    S3ObjectStore(
      TestKit.http(emulator, "s3", s3Mode = true),
      S3Endpoints(TestKit.Region, Some(emulator.endpoint)),
      TestKit.quickRetry
    )
