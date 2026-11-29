package scholarchain.storage.s3

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64

import scholarchain.core.aws.HttpOutcome
import scholarchain.core.config.{S3LayoutConfig, S3LocationConfig}
import scholarchain.core.id.Hashing
import scholarchain.core.port.{ObjectKey, PortError, PutMode, WriteOutcome}
import scholarchain.storage.memory.{InMemoryObjectStore, InMemoryState}
import scholarchain.storage.testkit.{
  FakeTicker,
  RecordingTransport,
  S3Emulator,
  Samples,
  SteppingClock,
  TestKit
}
import scholarchain.storage.testkit.TestKit.right

class S3ObjectStoreSuite extends munit.FunSuite:
  private val Bucket = "sample-graph"
  private def key(k: String): ObjectKey = right(ObjectKey.of(Bucket, k))
  private def bytes(s: String): Array[Byte] = s.getBytes(UTF_8)

  private def fixture(): (S3Emulator, S3ObjectStore) =
    val emulator = S3Emulator()
    emulator.createBucket(Bucket)
    val store = S3ObjectStore(
      TestKit.http(emulator, "s3", s3Mode = true),
      S3Endpoints(TestKit.Region, Some(emulator.endpoint)),
      TestKit.quickRetry
    )
    (emulator, store)

  test(
    "wire: a create-only PUT carries If-None-Match, the checksum, the hash metadata and is signed for s3"
  ) {
    val (emulator, store) = fixture()
    right(
      store.put(
        key("graph/runs/a/m.json"),
        bytes("payload"),
        "application/json",
        PutMode.CreateOnly
      )
    )
    val req = emulator.requests.head
    val sha = Hashing.sha256Hex(bytes("payload"))
    assertEquals(req.method, "PUT")
    assertEquals(req.uri, URI("https://s3.emulator.test/sample-graph/graph/runs/a/m.json"))
    assertEquals(req.header("if-none-match"), Some("*"))
    assertEquals(req.header("content-type"), Some("application/json"))
    assertEquals(req.header("x-amz-meta-sha256"), Some(sha))
    assertEquals(
      req.header("x-amz-checksum-sha256"),
      Some(Base64.getEncoder.encodeToString(java.util.HexFormat.of().parseHex(sha)))
    )
    assertEquals(req.header("x-amz-content-sha256"), Some(sha))
    assert(TestKit.signedFor(req, "s3"))
    assert(new String(req.body, UTF_8) == "payload")
  }

  test("wire: an overwrite PUT has no condition; GET, HEAD and LIST use the documented forms") {
    val (emulator, store) = fixture()
    val k = key("graph/latest")
    right(store.put(k, bytes("v"), "text/plain", PutMode.Overwrite))
    assertEquals(emulator.requests.head.header("if-none-match"), None)
    right(store.get(k, 10))
    right(store.head(k))
    // a token with every character that needs escaping in a query: "+", "/" and "="
    val token = "+//+AQ=="
    right(store.list(Bucket, "graph/", 7, Some(token)))
    val Seq(_, get, head, list) = emulator.requests.toSeq: @unchecked
    assertEquals((get.method, head.method, list.method), ("GET", "HEAD", "GET"))
    assertEquals(get.uri.getRawPath, "/sample-graph/graph/latest")
    assertEquals(list.uri.getRawPath, "/sample-graph/")
    assertEquals(
      TestKit.form(list.uri.getRawQuery),
      Map(
        "list-type" -> "2",
        "encoding-type" -> "url",
        "max-keys" -> "7",
        "prefix" -> "graph/",
        "continuation-token" -> token
      )
    )
    assert(
      list.uri.getRawQuery.contains("continuation-token=%2B%2F%2F%2BAQ%3D%3D"),
      list.uri.getRawQuery
    )
  }

  test("endpoints: virtual-hosted by default, path style for a dotted bucket and for an override") {
    val plain = S3Endpoints("us-east-2")
    assertEquals(
      plain.objectUri(key("a/b")),
      URI("https://sample-graph.s3.us-east-2.amazonaws.com/a/b")
    )
    val dotted = right(ObjectKey.of("sample.graph", "a/b"))
    assertEquals(
      plain.objectUri(dotted),
      URI("https://s3.us-east-2.amazonaws.com/sample.graph/a/b")
    )
    assertEquals(
      plain.bucketUri(Bucket, "list-type=2"),
      URI("https://sample-graph.s3.us-east-2.amazonaws.com/?list-type=2")
    )
  }

  test("412 on an existing key: the content hash decides between same content and conflict") {
    val (emulator, store) = fixture()
    val k = key("graph/runs/a/m.json")
    right(store.put(k, bytes("one"), "application/json", PutMode.CreateOnly))
    emulator.requests.clear()
    assertEquals(
      store.put(k, bytes("one"), "application/json", PutMode.CreateOnly),
      Right(WriteOutcome.AlreadyPresentSameContent)
    )
    // the conditional PUT (412) and one HEAD; the object is never downloaded when it has a hash
    assertEquals(emulator.requests.map(_.method).toVector, Vector("PUT", "HEAD"))
    assertEquals(
      store.put(k, bytes("two"), "application/json", PutMode.CreateOnly),
      Right(WriteOutcome.ConflictDifferentContent(Hashing.sha256Hex(bytes("one"))))
    )
    assertEquals(emulator.objectCount(Bucket), 1)
  }

  test("412 on an object without hash metadata: sizes, then bytes, are compared") {
    val (emulator, store) = fixture()
    emulator.putForeign(Bucket, "raw/foreign.bin", bytes("abc"))
    val k = key("raw/foreign.bin")
    assertEquals(
      store.put(k, bytes("abc"), "text/plain", PutMode.CreateOnly),
      Right(WriteOutcome.AlreadyPresentSameContent)
    )
    assertEquals(
      store.put(k, bytes("abd"), "text/plain", PutMode.CreateOnly),
      Right(WriteOutcome.ConflictDifferentContent(Hashing.sha256Hex(bytes("abc"))))
    )
    emulator.requests.clear()
    // another size cannot be the same content: a conflict without a download
    assertEquals(
      store.put(k, bytes("abcd"), "text/plain", PutMode.CreateOnly),
      Right(WriteOutcome.ConflictDifferentContent("size:3"))
    )
    assertEquals(emulator.requests.map(_.method).toVector, Vector("PUT", "HEAD"))
  }

  test("409 on a concurrent conditional write is retried and then succeeds") {
    val (emulator, store) = fixture()
    emulator.conflictNextConditionalPut = true
    assertEquals(
      store.put(key("graph/x"), bytes("one"), "text/plain", PutMode.CreateOnly),
      Right(WriteOutcome.Created)
    )
    assertEquals(emulator.requests.count(_.method == "PUT"), 2)
  }

  test("a lost acknowledgement: the retried create-only PUT finds its own object") {
    val (emulator, store) = fixture()
    emulator.commitThenFail.enqueue(HttpOutcome.TimedOut("HttpTimeoutException"))
    assertEquals(
      store.put(key("graph/x"), bytes("one"), "text/plain", PutMode.CreateOnly),
      Right(WriteOutcome.AlreadyPresentSameContent)
    )
    assertEquals(emulator.objectCount(Bucket), 1)
  }

  test("transient failures are retried; access denial and validation errors are not") {
    val (emulator, store) = fixture()
    emulator.faults.enqueue(
      TestKit.text(503, "<Error><Code>SlowDown</Code></Error>"),
      HttpOutcome.TimedOut("t")
    )
    assertEquals(store.head(key("graph/none")), Right(None))
    assertEquals(emulator.requests.size, 3)
    emulator.requests.clear()
    // a denial that the listing cannot clear (the listing is denied too) is never retried: one
    // GET and one probe listing, nothing more
    emulator.denyListing = true
    emulator.faults.enqueue(TestKit.text(403, "<Error><Code>AccessDenied</Code></Error>"))
    assertEquals(store.get(key("graph/none"), 10).left.map(_.errorCode), Left("ACCESS_DENIED"))
    assertEquals(emulator.requests.map(_.method).toVector, Vector("GET", "GET"))
    assert(emulator.requests(1).uri.getRawQuery.contains("list-type=2"))
    emulator.denyListing = false
    // a 403 that is NOT AccessDenied (credentials, signature) is not probed at all
    emulator.requests.clear()
    emulator.faults.enqueue(TestKit.text(403, "<Error><Code>SignatureDoesNotMatch</Code></Error>"))
    assert(store.get(key("graph/none"), 10).isLeft)
    assertEquals(emulator.requests.size, 1)
    emulator.requests.clear()
    emulator.faults.enqueue(TestKit.text(400, "<Error><Code>InvalidArgument</Code></Error>"))
    assertEquals(store.list(Bucket, "", 10, None).left.map(_.errorCode), Left("REJECTED"))
    assertEquals(emulator.requests.size, 1)
  }

  // ---------------------------------------------------------------- missing objects: 404 and 403

  private val Missing = "graph/runs/a/absent.json"

  test("missing object, 404 service mode: absent, with no listing at all") {
    val (emulator, store) = fixture()
    assertEquals(store.get(key(Missing), 10), Right(None))
    assertEquals(store.head(key(Missing)), Right(None))
    assertEquals(emulator.requests.map(_.method).toVector, Vector("GET", "HEAD"))
    assertEquals(store.missingObjectAnswers, MissingObjectAnswers(2, 0, 0))
  }

  test("missing object, prefix-strict 403 mode: ONE exact-key listing confirms that it is absent") {
    val (emulator, store) = fixture()
    emulator.missingKeyAnswers403 = true
    emulator.listablePrefixes = Some(Vector("graph/runs/"))
    assertEquals(store.get(key(Missing), 10), Right(None))
    val Seq(get, probe) = emulator.requests.toSeq: @unchecked
    assertEquals(get.uri.getRawPath, s"/$Bucket/$Missing")
    // the probe: ListObjectsV2, prefix = the exact key, max-keys=1, no delimiter, signed
    val query = TestKit.form(probe.uri.getRawQuery)
    assertEquals(
      query,
      Map("list-type" -> "2", "encoding-type" -> "url", "max-keys" -> "1", "prefix" -> Missing)
    )
    assert(TestKit.signedFor(probe, "s3"))
    emulator.requests.clear()
    assertEquals(store.head(key(Missing)), Right(None))
    assertEquals(emulator.requests.map(_.method).toVector, Vector("HEAD", "GET"))
    assertEquals(store.missingObjectAnswers, MissingObjectAnswers(0, 2, 0))
    // an object that exists is read normally in this mode, without any listing
    right(
      store.put(key("graph/runs/a/there.json"), bytes("x"), "application/json", PutMode.CreateOnly)
    )
    emulator.requests.clear()
    assertEquals(
      right(store.get(key("graph/runs/a/there.json"), 10)).map(_.toVector),
      Some(bytes("x").toVector)
    )
    assertEquals(emulator.requests.size, 1)
  }

  test("403 with the listing DENIED (or outside the listable prefixes): AccessDenied, unchanged") {
    val (emulator, store) = fixture()
    emulator.missingKeyAnswers403 = true
    emulator.denyListing = true
    val got = store.get(key(Missing), 10)
    assert(got.left.exists(_.isInstanceOf[PortError.AccessDenied]), got.toString)
    assert(store.head(key(Missing)).left.exists(_.isInstanceOf[PortError.AccessDenied]))
    assertEquals(store.missingObjectAnswers, MissingObjectAnswers(0, 0, 2))
    assert(!got.left.exists(e => TestKit.leaks(TestKit.shown(e))))
    // a key the policy does not let this caller list: the same, never "absent"
    emulator.denyListing = false
    emulator.listablePrefixes = Some(Vector("graph/runs/"))
    val outside = store.get(key("raw/other/secret.json"), 10)
    assert(outside.left.exists(_.isInstanceOf[PortError.AccessDenied]), outside.toString)
    // a listing that FAILS or is unparseable does not prove absence either
    emulator.listablePrefixes = None
    emulator.faults.enqueue(
      TestKit.text(403, "<Error><Code>AccessDenied</Code></Error>"),
      TestKit.text(200, "<NotAListing/>")
    )
    assert(store.get(key(Missing), 10).left.exists(_.isInstanceOf[PortError.AccessDenied]))
    emulator.faults.enqueue(
      TestKit.text(403, "<Error><Code>AccessDenied</Code></Error>"),
      TestKit.text(400, "<Error><Code>InvalidArgument</Code></Error>")
    )
    assert(store.get(key(Missing), 10).left.exists(_.isInstanceOf[PortError.AccessDenied]))
  }

  test("403 with the key PRESENT: an existing object that may not be read is never absent") {
    val (emulator, store) = fixture()
    val k = key("graph/runs/a/unreadable.json")
    right(store.put(k, bytes("x"), "application/json", PutMode.CreateOnly))
    emulator.unreadableKeys += k.key
    val got = store.get(k, 10)
    assert(got.left.exists(_.isInstanceOf[PortError.AccessDenied]), got.toString)
    assert(store.head(k).left.exists(_.isInstanceOf[PortError.AccessDenied]))
    assertEquals(store.missingObjectAnswers, MissingObjectAnswers(0, 0, 2))
    // so a create-only put over it reports the failure instead of "vanished" or a false create
    val again = store.put(k, bytes("y"), "application/json", PutMode.CreateOnly)
    assert(again.left.exists(_.isInstanceOf[PortError.AccessDenied]), again.toString)
    assertEquals(emulator.objectCount(Bucket), 1)
  }

  test(
    "403 with a LONGER SIBLING key present but the exact key absent: absent (equality, not prefix)"
  ) {
    val (emulator, store) = fixture()
    emulator.missingKeyAnswers403 = true
    // siblings that merely START with the probed key; the probe's listing returns one of them
    right(store.put(key(Missing + ".bak"), bytes("b"), "application/json", PutMode.CreateOnly))
    right(store.put(key(Missing + "/child"), bytes("c"), "application/json", PutMode.CreateOnly))
    emulator.requests.clear()
    assertEquals(store.get(key(Missing), 10), Right(None))
    assertEquals(store.head(key(Missing)), Right(None))
    val probe = emulator.requests(1)
    assertEquals(TestKit.form(probe.uri.getRawQuery)("prefix"), Missing)
    // and the reverse: with the exact key present next to its siblings, the first listed key IS it
    right(store.put(key(Missing), bytes("a"), "application/json", PutMode.CreateOnly))
    emulator.unreadableKeys += Missing
    assert(store.get(key(Missing), 10).left.exists(_.isInstanceOf[PortError.AccessDenied]))
  }

  test("NoSuchBucket stays an error in both modes; it is never an absent object") {
    val (emulator, store) = fixture()
    val other = right(ObjectKey.of("sample-nobucket", Missing))
    assertEquals(store.get(other, 10), Left(PortError.NotFound("s3 bucket")))
    emulator.missingKeyAnswers403 = true
    assertEquals(store.get(other, 10), Left(PortError.NotFound("s3 bucket")))
    assertEquals(store.missingObjectAnswers, MissingObjectAnswers(0, 0, 0))
  }

  test("checksum: S3 rejects a payload that does not match x-amz-checksum-sha256 (BadDigest)") {
    val (emulator, store) = fixture()
    // a transport that corrupts the body in transit, in front of the emulator
    val corrupting = RecordingTransport { req =>
      val damaged = if req.method == "PUT" then req.copy(body = bytes("damaged")) else req
      // the signed x-amz-content-sha256 is recomputed so that only the checksum header disagrees
      val resigned = damaged.withHeader("x-amz-content-sha256", Hashing.sha256Hex(damaged.body))
      emulator.send(resigned, java.time.Duration.ofSeconds(1))
    }
    val damagedStore = S3ObjectStore(
      TestKit.http(corrupting, "s3", s3Mode = true),
      S3Endpoints(TestKit.Region, Some(emulator.endpoint)),
      TestKit.quickRetry
    )
    damagedStore.put(key("graph/x"), bytes("intact"), "text/plain", PutMode.CreateOnly) match
      case Left(PortError.Rejected("BadDigest", detail)) => assert(!TestKit.leaks(detail))
      case other                                         => fail(s"expected BadDigest, got $other")
    assertEquals(emulator.objectCount(Bucket), 0)
    assertEquals(store.head(key("graph/x")), Right(None))
  }

  test("integrity: stored bytes that do not match their hash metadata are Malformed on get") {
    val (emulator, store) = fixture()
    val k = key("graph/x")
    right(store.put(k, bytes("intact"), "text/plain", PutMode.CreateOnly))
    emulator.tamper(Bucket, "graph/x", bytes("tamper"))
    assertEquals(store.get(k, 100).left.map(_.errorCode), Left("MALFORMED"))
  }

  test("bounded get: a larger Content-Length or a transport size refusal is TOO_LARGE") {
    val big = RecordingTransport { _ =>
      HttpOutcome.Response(200, Map("content-length" -> Vector("5000000")), Array.emptyByteArray)
    }
    val store = S3ObjectStore(
      TestKit.http(big, "s3", s3Mode = true),
      S3Endpoints(TestKit.Region),
      TestKit.quickRetry
    )
    store.get(key("raw/big"), 1000) match
      case Left(PortError.Rejected("TOO_LARGE", _)) => ()
      case other                                    => fail(s"expected TOO_LARGE, got $other")
    val refused = RecordingTransport(_ => HttpOutcome.TooLarge(1024))
    val bounded = S3ObjectStore(
      TestKit.http(refused, "s3", s3Mode = true),
      S3Endpoints(TestKit.Region),
      TestKit.quickRetry
    )
    bounded.get(key("raw/big"), 1000000) match
      case Left(PortError.Rejected("TOO_LARGE", _)) => ()
      case other                                    => fail(s"expected TOO_LARGE, got $other")
    assertEquals(refused.requests.size, 1, "a size refusal is not retried")
  }

  test("listing: pages are followed with the service token; a short page is not the end") {
    val (emulator, store) = fixture()
    (1 to 5).foreach(i =>
      right(store.put(key(s"graph/k$i"), bytes("x"), "text/plain", PutMode.CreateOnly))
    )
    emulator.pageCap = 2
    val first = right(store.list(Bucket, "graph/", 1000, None))
    assertEquals(first.refs.size, 2)
    val second = right(store.list(Bucket, "graph/", 1000, first.next))
    val third = right(store.list(Bucket, "graph/", 1000, second.next))
    assertEquals(
      (first.refs ++ second.refs ++ third.refs).map(_.key.key),
      (1 to 5).toVector.map(i => s"graph/k$i")
    )
    assertEquals(third.next, None)
    assert(first.refs.forall(_.sha256Hex.isEmpty), "a listing never reports an ETag as a digest")
  }

  private def listing(inner: String): Array[Byte] =
    bytes(s"<?xml version=\"1.0\"?><ListBucketResult>$inner</ListBucketResult>")

  test("XML hardening: a DOCTYPE, an entity or an external reference fails the listing") {
    val doctype = bytes(
      "<?xml version=\"1.0\"?><!DOCTYPE ListBucketResult [<!ENTITY x \"expanded\">]>" +
        "<ListBucketResult><Contents><Key>&x;</Key><Size>1</Size></Contents></ListBucketResult>"
    )
    val external = bytes(
      "<?xml version=\"1.0\"?><!DOCTYPE r [<!ENTITY x SYSTEM \"file:///etc/hostname\">]>" +
        "<ListBucketResult><Contents><Key>&x;</Key><Size>1</Size></Contents></ListBucketResult>"
    )
    val bomb = bytes(
      "<?xml version=\"1.0\"?><!DOCTYPE r [<!ENTITY a \"aaaaaaaaaa\"><!ENTITY b \"&a;&a;&a;&a;&a;&a;&a;&a;\">" +
        "<!ENTITY c \"&b;&b;&b;&b;&b;&b;&b;&b;\">]><ListBucketResult><Prefix>&c;</Prefix></ListBucketResult>"
    )
    Vector(doctype, external, bomb).foreach { body =>
      assertEquals(
        S3ObjectStore.parseListing(Bucket, body).left.map(_.errorCode),
        Left("MALFORMED")
      )
    }
    assertEquals(
      S3ObjectStore.parseListing(Bucket, bytes("not xml <")).left.map(_.errorCode),
      Left("MALFORMED")
    )
    assertEquals(
      S3ObjectStore.parseListing(Bucket, bytes("<Other/>")).left.map(_.errorCode),
      Left("MALFORMED")
    )
  }

  test(
    "listing: a key outside the ObjectKey grammar, a missing size or a missing token fails the page"
  ) {
    def parsed(inner: String) =
      S3ObjectStore.parseListing(Bucket, listing(inner)).left.map(_.errorCode)
    val ok = "<Contents><Key>graph/a%2Bb</Key><Size>3</Size></Contents>"
    assertEquals(parsed(ok), Left("MALFORMED"), "a decoded '+' is outside the key grammar")
    assertEquals(
      parsed("<Contents><Key>graph/../x</Key><Size>3</Size></Contents>"),
      Left("MALFORMED")
    )
    assertEquals(parsed("<Contents><Key>graph/a</Key></Contents>"), Left("MALFORMED"))
    assertEquals(
      parsed("<Contents><Key>graph/a</Key><Size>-1</Size></Contents>"),
      Left("MALFORMED")
    )
    assertEquals(parsed("<IsTruncated>true</IsTruncated>"), Left("MALFORMED"))
    val good = S3ObjectStore.parseListing(
      Bucket,
      listing(
        "<Contents><Key>graph/a</Key><Size>3</Size></Contents><IsTruncated>true</IsTruncated>" +
          "<NextContinuationToken>abc</NextContinuationToken>"
      )
    )
    assertEquals(
      good.map(p => (p.refs.map(_.key.key), p.next)),
      Right((Vector("graph/a"), Some("abc")))
    )
  }

  test(
    "listing: a key outside the REQUESTED prefix fails the page (the reply answers another question)"
  ) {
    val inner = "<Contents><Key>graph/runs/a</Key><Size>3</Size></Contents>" +
      "<Contents><Key>raw/runs/b</Key><Size>3</Size></Contents>"
    assertEquals(
      S3ObjectStore.parseListing(Bucket, listing(inner), "graph/runs/"),
      Left(PortError.Malformed("s3 listing: 1 keys are outside the requested prefix"))
    )
    val within = "<Contents><Key>graph/runs/a</Key><Size>3</Size></Contents>"
    assertEquals(
      S3ObjectStore.parseListing(Bucket, listing(within), "graph/runs/").map(_.refs.map(_.key.key)),
      Right(Vector("graph/runs/a"))
    )
    // end to end: the adapter passes its own prefix to the check, and one out-of-grammar key
    // (written by something else) fails every listing of that prefix until it is removed
    val (emulator, store) = fixture()
    right(store.put(key("graph/runs/x/a.txt"), bytes("a"), "text/plain", PutMode.CreateOnly))
    assertEquals(
      right(store.list(Bucket, "graph/runs/", 10, None)).refs.map(_.key.key),
      Vector("graph/runs/x/a.txt")
    )
    emulator.putForeign(Bucket, "graph/runs/x/a b.txt", bytes("z"))
    assertEquals(
      store.list(Bucket, "graph/runs/", 10, None).left.map(_.errorCode),
      Left("MALFORMED")
    )
    assertEquals(store.list(Bucket, "graph/other/", 10, None).map(_.refs.size), Right(0))
    // the readiness probe lists under an explicit prefix, never the whole bucket
    emulator.requests.clear()
    assert(store.ping(Bucket, "graph/other/").isRight)
    assert(emulator.requests.head.uri.getRawQuery.contains("prefix=graph%2Fother%2F"))
  }

  test("no error of a failing S3 call carries a credential or a reply message") {
    val (emulator, store) = fixture()
    val errors = Vector(
      store.get(right(ObjectKey.of("no-such-bucket", "a")), 10),
      store.list("no-such-bucket", "", 10, None), {
        emulator.faults.enqueue(
          TestKit.text(
            500,
            s"<Error><Code>InternalError</Code><Message>${TestKit.SentinelSecret}</Message></Error>"
          )
        )
        emulator.faults.enqueue(
          HttpOutcome.Failed("ConnectException"),
          HttpOutcome.TimedOut("x"),
          HttpOutcome.Interrupted("x")
        )
        store.head(key("graph/x"))
      }
    )
    errors.foreach { e =>
      assert(e.isLeft, e.toString)
      assert(!TestKit.leaks(e.toString), e.toString)
    }
  }

  // ---------------------------------------------------------------- layout

  private val layoutConfig = S3LayoutConfig(
    raw = S3LocationConfig("sample-raw", "raw/"),
    curated = S3LocationConfig("sample-curated", "curated/"),
    graph = S3LocationConfig("sample-graph", "graph/"),
    semanticContext = S3LocationConfig("sample-rag", "semantic-context/"),
    reports = S3LocationConfig("sample-rag", "reports/"),
    logs = S3LocationConfig("sample-logs", "")
  )

  test("layout: run-scoped keys under the six configured areas") {
    val layout = right(S3Layout.of(layoutConfig))
    val k = right(layout.runKey(S3Area.GRAPH, Samples.loadRun, "neptune/vertices-researcher.csv"))
    assertEquals(
      k.s3Uri,
      s"s3://sample-graph/graph/runs/${Samples.loadRun.value}/neptune/vertices-researcher.csv"
    )
    assertEquals(
      right(layout.runKey(S3Area.LOGS, Samples.loadRun, "load.log")).key,
      s"runs/${Samples.loadRun.value}/load.log"
    )
    assertEquals(
      layout.runPrefix(S3Area.REPORTS, Samples.loadRun),
      s"reports/runs/${Samples.loadRun.value}/"
    )
    assertEquals(layout.ownerOf(k), Some((S3Area.GRAPH, Samples.loadRun)))
    assertEquals(layout.ownerOf(right(ObjectKey.of("sample-graph", "graph/other/x"))), None)
    assert(layout.runKey(S3Area.GRAPH, Samples.loadRun, "../escape").isLeft)
    assert(layout.runKey(S3Area.GRAPH, Samples.loadRun, "run_id=1/x").isLeft)
    assertEquals(
      S3Area.values.map(_.conventionalPrefix).toVector,
      scholarchain.core.port.S3Prefixes.All
    )
  }

  test("layout: an invalid bucket or prefix and overlapping areas are refused") {
    assert(S3Layout.of(layoutConfig.copy(raw = S3LocationConfig("Bad_Bucket", "raw/"))).isLeft)
    assert(S3Layout.of(layoutConfig.copy(raw = S3LocationConfig("sample-raw", "raw"))).isLeft)
    assert(
      S3Layout
        .of(layoutConfig.copy(reports = S3LocationConfig("sample-rag", "semantic-context/")))
        .isLeft
    )
    assert(S3Layout.of(layoutConfig.copy(reports = S3LocationConfig("sample-rag", ""))).isLeft)
  }

  test("run artifacts: the object is created once and registered with its hash and source run") {
    val layout = right(S3Layout.of(layoutConfig))
    val store = InMemoryObjectStore()
    val registry = InMemoryState.stores(SteppingClock(TestKit.T0), FakeTicker()).artifacts
    val artifacts = RunArtifacts(store, registry, layout)
    def put(content: String) = artifacts.put(
      S3Area.REPORTS,
      Samples.loadRun,
      "vectors/rejected.jsonl",
      bytes(content),
      "application/x-ndjson",
      "rejected-vector-v1",
      "rejected-vectors",
      Some(Samples.exportRun)
    )
    val first = right(put("line\n"))
    assertEquals(first.objectOutcome, WriteOutcome.Created)
    assertEquals(first.registryOutcome, WriteOutcome.Created)
    assertEquals(first.record.sha256Hex, Hashing.sha256Hex(bytes("line\n")))
    assertEquals(first.record.sourceRunId, Some(Samples.exportRun))
    assertEquals(first.record.s3Uri, first.key.s3Uri)
    val again = right(put("line\n"))
    assertEquals(again.objectOutcome, WriteOutcome.AlreadyPresentSameContent)
    assertEquals(again.registryOutcome, WriteOutcome.AlreadyPresentSameContent)
    assertEquals(put("other\n").left.map(_.errorCode), Left("CONDITION_FAILED"))
    assertEquals(registry.byRun(Samples.loadRun), Right(Vector(first.record)))
    assertEquals(store.size, 1)
  }

  test("run artifacts: an invalid record is refused before anything is written") {
    val layout = right(S3Layout.of(layoutConfig))
    val store = InMemoryObjectStore()
    val registry = InMemoryState.stores(SteppingClock(TestKit.T0), FakeTicker()).artifacts
    val result = RunArtifacts(store, registry, layout).put(
      S3Area.REPORTS,
      Samples.loadRun,
      "x.jsonl",
      bytes("x"),
      "text/plain",
      "not a schema version",
      "kind",
      None
    )
    assertEquals(result.left.map(_.errorCode), Left("REJECTED"))
    assertEquals(store.size, 0)
  }

  test("requests are never built from unvalidated text") {
    val (emulator, store) = fixture()
    assert(ObjectKey.of(Bucket, "a b").isLeft && ObjectKey.of(Bucket, "a?x=1").isLeft)
    assert(store.list(Bucket, "graph/?x=1/", 10, None).isLeft)
    assert(store.list(Bucket, "graph/", 10, Some("a\nb")).isLeft)
    assertEquals(emulator.requests.size, 0)
  }
