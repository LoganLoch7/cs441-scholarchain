package scholarchain.storage.live

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.config.ConfigSection
import scholarchain.core.id.{Hashing, RunId}
import scholarchain.core.port.{ObjectKey, PortError, PutMode, WriteOutcome}
import scholarchain.storage.StorageFactory
import scholarchain.storage.s3.{S3Area, S3Endpoints}
import scholarchain.storage.testkit.TestKit.right

/** (a) ADAPTER-FIXTURE VALIDATION, LIVE S3 (tier `s3`). NEVER RUN so far; skipped unless enabled
  * (see [[LiveKit]]). Tiny labelled synthetic objects only; it loads no export.
  *
  * BOUNDS: at most 12 objects and 1 MiB in total, at most 80 requests, and the transport deadline
  * of [[LiveKit.SuiteDeadlineMs]] counted from the first request (munit's per-test timeout is not
  * what bounds the suite). Every key is under `<reports prefix>runs/<fresh run id>/live-it/`, so
  * reruns never collide. NOTHING IS DELETED (the test policy has no delete): the suite prints every
  * key it wrote OR TRIED to write (an entry is recorded before its write); cleanup is by that
  * run-scoped prefix.
  *
  * MISSING OBJECTS. The test of a missing key REPORTS which answer the service gave (404, or 403
  * confirmed by one exact-key listing) and passes in either mode: the adapter must say "absent"
  * both ways. It fails only when a 403 could not be confirmed (the exact-key listing was denied),
  * which would mean the policy does not allow what the loader needs; see `LIVE-INTEGRATION.md`.
  *
  * An S3-only run is evidence about S3 only; it says nothing about the other stores or about a load
  * across them.
  */
class S3LiveIT extends munit.FunSuite:
  override def munitTimeout: scala.concurrent.duration.Duration = LiveKit.SuiteTimeout

  private val MaxObjects = 12
  private val MaxBytes = 1024 * 1024
  private val MaxRequests = 80

  private def gate(): Unit =
    val skip = LiveKit.skipReason("s3")
    assume(skip.isEmpty, skip.getOrElse(""))

  private lazy val cfg = LiveKit.config(Set(ConfigSection.S3_LAYOUT))
  private lazy val layout = right(StorageFactory.layout(cfg))
  private lazy val run: RunId = RunId.fresh()
  private lazy val written = LiveKit.Written("S3LiveIT")
  private lazy val (store, transport) =
    val location = layout.location(S3Area.REPORTS)
    val host =
      S3Endpoints(cfg.application.region).bucketUri(location.bucket, "list-type=2").getHost
    val (rt, capped) = LiveKit.runtime(Set(host), MaxRequests)
    (right(StorageFactory.objectStore(cfg, LiveKit.credentials(), rt)), capped)

  private var objects = 0
  private var bytes = 0L

  private def key(name: String): ObjectKey =
    right(layout.runKey(S3Area.REPORTS, run, s"live-it/$name"))

  /** A create-only put inside the suite's object and byte caps. */
  private def put(name: String, content: Array[Byte]): Either[PortError, WriteOutcome] =
    assert(objects < MaxObjects && bytes + content.length <= MaxBytes, "the suite's caps")
    written.add("s3-object", key(name).s3Uri) // recorded BEFORE the write is attempted
    val outcome = store.put(key(name), content, "text/plain; charset=utf-8", PutMode.CreateOnly)
    if outcome.contains(WriteOutcome.Created) then
      objects += 1
      bytes += content.length
    outcome

  override def afterAll(): Unit =
    if LiveKit.skipReason("s3").isEmpty then
      written.print()
      println(s"LIVE-WROTE S3LiveIT: ${transport.requests} requests sent (cap $MaxRequests)")

  test("LIVE s3: create-only put, idempotent re-put, conditional conflict, read-back equality") {
    gate()
    val content = "live integration object one\n".getBytes(UTF_8)
    assertEquals(put("one.txt", content), Right(WriteOutcome.Created))
    assertEquals(put("one.txt", content), Right(WriteOutcome.AlreadyPresentSameContent))
    put("one.txt", "another content\n".getBytes(UTF_8)) match
      case Right(WriteOutcome.ConflictDifferentContent(existing)) =>
        assertEquals(existing, Hashing.sha256Hex(content))
      case other => fail(s"expected a conflict that overwrites nothing, got $other")
    assertEquals(right(store.get(key("one.txt"), 1024)).map(_.toVector), Some(content.toVector))
    val head = right(store.head(key("one.txt"))).get
    assertEquals(head.sizeBytes, content.length.toLong)
    assertEquals(head.sha256Hex, Some(Hashing.sha256Hex(content)))
  }

  test("LIVE s3: listing under the run prefix returns exactly the keys written, paged") {
    gate()
    (1 to 4).foreach { i =>
      assertEquals(put(s"page/$i.txt", s"object $i\n".getBytes(UTF_8)), Right(WriteOutcome.Created))
    }
    val location = layout.location(S3Area.REPORTS)
    val prefix = layout.runPrefix(S3Area.REPORTS, run) + "live-it/page/"
    val first = right(store.list(location.bucket, prefix, 3, None))
    assertEquals(first.refs.size, 3)
    val second = right(store.list(location.bucket, prefix, 3, first.next))
    assertEquals(
      (first.refs ++ second.refs).map(_.key.key),
      (1 to 4).toVector.map(i => s"${prefix}$i.txt")
    )
    assertEquals(second.next, None)
  }

  test(
    "LIVE s3: a missing object is reported absent whether the service answers 404 or 403"
  ) {
    gate()
    // UNVERIFIED question (404 versus 403 for a missing key when ListBucket is prefix-scoped): the
    // adapter must report "absent" in BOTH modes (a 403 is confirmed by one exact-key listing),
    // and this test REPORTS which answer the service actually gave
    val before = store.missingObjectAnswers
    val missing = key("never-written.txt")
    val got = store.get(missing, 1024)
    val head = store.head(missing)
    val after = store.missingObjectAnswers
    val by404 = after.absentBy404 - before.absentBy404
    val by403 = after.absentBy403AndListing - before.absentBy403AndListing
    val denied = after.denied403 - before.denied403
    val seen =
      s"get=${got.map(_.isEmpty)} head=${head.map(_.isEmpty)}; the service answered 404 " +
        s"$by404 time(s), 403 confirmed absent by an exact-key listing $by403 time(s), " +
        s"403 kept as AccessDenied $denied time(s)"
    println(s"LIVE-OBSERVED S3LiveIT missing-object behaviour: $seen")
    written.add("observation", s"missing-object behaviour: $seen")
    // absent in either mode; an AccessDenied here means the exact-key listing was not allowed
    assertEquals(got.map(_.isEmpty), Right(true), seen)
    assertEquals(head.map(_.isEmpty), Right(true), seen)
    assertEquals(by404 + by403, 2, seen)
    // and an object that EXISTS is never reported absent
    assertEquals(put("present.txt", "present\n".getBytes(UTF_8)), Right(WriteOutcome.Created))
    assert(right(store.head(key("present.txt"))).nonEmpty)
  }

  test("LIVE s3: the suite stayed inside its bounds") {
    gate()
    assert(objects <= MaxObjects, s"$objects objects")
    assert(bytes <= MaxBytes, s"$bytes bytes")
    assert(transport.requests <= MaxRequests, s"${transport.requests} requests")
  }
