package scholarchain.entityresolutiontests

import java.io.{ByteArrayInputStream, InputStream}
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

import scala.collection.mutable.ArrayBuffer

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.enums.MatchOutcome
import scholarchain.entityresolution.resolve.{Adjudication, AdjudicationInput, AdjudicationResult}
import scholarchain.entityresolution.resolve.{AdjudicatorReply, HttpCall, HttpOutcome}
import scholarchain.entityresolution.resolve.{JdkHttpTransport, LlmCache, LlmTransport}
import scholarchain.entityresolution.resolve.RunResolution
import scholarchain.entityresolutiontests.AdapterKit.*
import scholarchain.entityresolutiontests.ErKit.*

// ER-9c (SPEC 27.9), independent adversarial coverage of the bounded bedrock-converse adapter:
// response-size bound, hard per-attempt deadline, interrupts, redacted HttpCall.toString and the
// recorded bounds. OFFLINE ONLY (fixture transports, fake injected credentials); the JDK transport
// is used only through its pure readBounded helper on in-memory streams.
class LlmAdapterBoundsSuite extends munit.FunSuite:
  private val R = CandidateEntityKind.RESEARCHER
  private val m = mention("conf/et/Bo1")
  private val a = oaAuthor("W9920000001")

  private val data = Data(
    Vector(dblpWork("conf/et/Bo1", "Bounds Paper One", None, Vector("Ivo Bounds" -> noIds))),
    sourceWorks =
      Vector(oaWork("W9920000001", "Another Bounds Title", None, Vector("Ivo Bounds" -> noIds))),
    candidatePairs = Vector(m -> a)
  )

  private lazy val input: AdjudicationInput =
    val adj = ScriptedAdjudicator("et-capture-double", _ => AdjudicatorReply.Timeout)
    decide(data, ctx(R, policy = Some(widePolicy(R)), adjudicator = adj))
    assertEquals(adj.seen.size, 1, "precondition: the pair is in the LLM band")
    adj.seen.head

  private def body(decision: String) = ok(envelope(output(input, decision)))

  private def run(ad: scholarchain.entityresolution.resolve.Adjudicator): AdjudicationResult =
    Adjudication.run(ad, LlmCache(), input)

  /** Runs `f` and always clears the calling thread's interrupt flag; returns (result, flag). */
  private def withFlag[A](f: => A): (A, Boolean) =
    try
      val r = f
      (r, Thread.interrupted())
    finally Thread.interrupted()

  test("the new failure codes are adapter codes (recorded as such, never LLM_UNAVAILABLE)") {
    assert(Adjudication.AdapterFailureCodes.contains("LLM_RESPONSE_TOO_LARGE"))
    assert(Adjudication.AdapterFailureCodes.contains("LLM_INTERRUPTED"))
  }

  // ------------------------------------------------------------------ response size

  test("an oversize body is refused whatever the transport did; never retried, never cached") {
    val small = config.copy(maxResponseBytes = 1024)
    val good = envelope(output(input, "accept"))
    assert(good.length < 1024, s"precondition: fixture envelope is ${good.length} bytes")
    // exactly at the limit (valid JSON padded with whitespace): accepted
    val atLimit = good ++ Array.fill(1024 - good.length)(' '.toByte)
    val r0 = run(adapter(always(ok(atLimit)), cfg = small))
    assertEquals(r0.code, "LLM_ACCEPT", "a body of exactly maxResponseBytes was refused")
    // one byte over the limit, a VALID accept envelope: refused, not accepted
    val over = good ++ Array.fill(1025 - good.length)(' '.toByte)
    val cache = LlmCache()
    val t = always(ok(over))
    val r = Adjudication.run(adapter(t, cfg = small), cache, input)
    assertEquals((r.outcome, r.code), (MatchOutcome.UNRESOLVED, "LLM_RESPONSE_TOO_LARGE"))
    assertEquals(t.calls.size, 1)
    assertEquals(cache.all, Vector.empty)
    // an oversize 5xx body is not retried either
    val t5 = always(HttpOutcome.Response(503, Map.empty, Array.fill(4096)('x'.toByte)))
    assertEquals(run(adapter(t5, cfg = small)).code, "LLM_RESPONSE_TOO_LARGE")
    assertEquals(t5.calls.size, 1)
    // the transport's own TooLarge outcome
    val tl = always(HttpOutcome.TooLarge(1024))
    val r2 = run(adapter(tl, cfg = small))
    assertEquals((r2.outcome, r2.code), (MatchOutcome.UNRESOLVED, "LLM_RESPONSE_TOO_LARGE"))
    assertEquals(tl.calls.size, 1)
  }

  test("JdkHttpTransport.readBounded never reads far beyond the limit and closes the stream") {
    def bytes(n: Int) = ByteArrayInputStream(Array.fill(n)(1.toByte))
    assertEquals(JdkHttpTransport.readBounded(bytes(100), 100).map(_.length), Right(100))
    assert(JdkHttpTransport.readBounded(bytes(101), 100).isLeft)
    assertEquals(JdkHttpTransport.readBounded(bytes(0), 100).map(_.length), Right(0))
    final class Endless extends InputStream:
      var count = 0L
      var closed = false
      def read(): Int =
        count += 1
        7
      override def read(b: Array[Byte], off: Int, len: Int): Int =
        java.util.Arrays.fill(b, off, off + len, 7.toByte)
        count += len
        len
      override def close(): Unit = closed = true
    val s = Endless()
    assert(JdkHttpTransport.readBounded(s, 1024).isLeft)
    assert(s.closed, "the stream was not closed")
    assert(s.count <= 1024 + 8192, s"read ${s.count} bytes of an endless body")
  }

  // ------------------------------------------------------------------ hard deadline

  final class Sleeping(ms: Long) extends LlmTransport:
    val attempts = AtomicInteger(0)
    val interrupted = AtomicInteger(0)
    def send(call: HttpCall, timeout: Duration): HttpOutcome =
      attempts.incrementAndGet()
      try
        Thread.sleep(ms)
        ok(envelope(output(input, "accept")))
      catch
        case _: InterruptedException =>
          interrupted.incrementAndGet()
          HttpOutcome.Failed("et: worker interrupted")

  test("a slow transport is cut at the hard per-attempt deadline; attempts stay bounded") {
    val t = Sleeping(30000)
    val sleeps = ArrayBuffer.empty[Long]
    val cfg = config.copy(timeoutMs = 1000, connectTimeoutMs = 500, maxRetries = 1)
    val started = System.nanoTime()
    val r = run(adapter(t, cfg = cfg, sleeps = sleeps))
    val elapsedMs = (System.nanoTime() - started) / 1000000
    assertEquals((r.outcome, r.code), (MatchOutcome.UNRESOLVED, "LLM_TIMEOUT"))
    assertEquals(t.attempts.get, 2, "maxRetries 1 means 2 attempts")
    assert(elapsedMs < 8000, s"the deadline did not cut the slow transport: $elapsedMs ms")
    assertEquals(sleeps.toVector, Vector(10L))
    // the cancelled workers are interrupted (eventually)
    val deadline = System.nanoTime() + 5000L * 1000000
    while t.interrupted.get < 2 && System.nanoTime() < deadline do Thread.sleep(20)
    assertEquals(t.interrupted.get, 2, "a timed-out attempt kept running")
  }

  // ------------------------------------------------------------------ interrupts

  test("an interrupt before the call: nothing is sent, LLM_INTERRUPTED, flag restored") {
    val t = always(body("accept"))
    val (r, flag) = withFlag {
      Thread.currentThread().interrupt()
      run(adapter(t))
    }
    assertEquals((r.outcome, r.code), (MatchOutcome.UNRESOLVED, "LLM_INTERRUPTED"))
    assertEquals(t.calls.size, 0)
    assert(flag, "the interrupt flag was not restored")
  }

  test("an interrupt reported during the call: no retry, LLM_INTERRUPTED, flag restored") {
    val t = always(HttpOutcome.Interrupted("et"))
    val (r, flag) = withFlag(run(adapter(t)))
    assertEquals((r.outcome, r.code), (MatchOutcome.UNRESOLVED, "LLM_INTERRUPTED"))
    assertEquals(t.calls.size, 1, "an interrupted call was retried")
    assert(flag, "the interrupt flag was not restored")
  }

  test("an interrupt of the waiting caller stops the adapter at once") {
    val t = Sleeping(30000)
    val cfg = config.copy(timeoutMs = 60000, connectTimeoutMs = 1000, maxRetries = 3)
    val ad = adapter(t, cfg = cfg)
    val result = AtomicReference[AdjudicationResult]()
    val flagAfter = AtomicReference[java.lang.Boolean]()
    val started = CountDownLatch(1)
    val worker = Thread { () =>
      started.countDown()
      val r = Adjudication.run(ad, LlmCache(), input)
      flagAfter.set(Thread.currentThread().isInterrupted)
      result.set(r)
    }
    worker.start()
    started.await(5, TimeUnit.SECONDS)
    val deadline = System.nanoTime() + 5000L * 1000000
    while t.attempts.get < 1 && System.nanoTime() < deadline do Thread.sleep(10)
    worker.interrupt()
    worker.join(10000)
    assert(!worker.isAlive, "the adapter did not stop after the interrupt")
    assertEquals(result.get.code, "LLM_INTERRUPTED")
    assertEquals(result.get.outcome, MatchOutcome.UNRESOLVED)
    assertEquals(t.attempts.get, 1, "an interrupted call was retried")
    assertEquals(flagAfter.get, java.lang.Boolean.TRUE, "the interrupt flag was not restored")
  }

  test("an interrupt during the retry backoff: no further attempt, LLM_INTERRUPTED") {
    val t = always(status(500))
    val ad = scholarchain.entityresolution.resolve.BedrockConverseAdjudicator(
      config,
      t,
      provider,
      1,
      () => at,
      _ => throw InterruptedException("et backoff")
    )
    val (r, flag) = withFlag(run(ad))
    assertEquals((r.outcome, r.code), (MatchOutcome.UNRESOLVED, "LLM_INTERRUPTED"))
    assertEquals(t.calls.size, 1)
    assert(flag, "the interrupt flag was not restored")
  }

  test("an interrupted RunResolution writes nothing and leaves the flag set") {
    val (s, b) = writeRuns(Files.createTempDirectory("et-bounds-runs"), data)
    val out = Files.createTempDirectory("et-bounds").resolve("out")
    val args = Vector(
      "--kind",
      "RESEARCHER",
      "--config",
      policyFile("er-resolution-v1.p0r12.researcher.conf").toString,
      "--out",
      out.toString,
      "--code-revision",
      codeRevision,
      s.toString,
      b.toString
    )
    val (r, flag) = withFlag {
      Thread.currentThread().interrupt()
      RunResolution.run(args)
    }
    assert(r.isLeft, s"an interrupted run was accepted: $r")
    assert(!Files.exists(out), "an interrupted run wrote output")
    assert(flag, "the run cleared the interrupt flag")
  }

  // ------------------------------------------------------------------ redaction and identity

  test("HttpCall.toString redacts the signature and session token and omits the body") {
    val call = adapter(always(body("accept"))).signedCall(Adjudication.PromptText, input, fakeCreds)
    val s = call.toString
    val auth = call.headers.find(_._1 == "authorization").get._2
    val sig = auth.split("Signature=")(1)
    Vector(sig, FakeToken, FakeSecret, FakeAccessKey, Adjudication.PromptText.take(40))
      .foreach(x => assert(!s.contains(x), s"HttpCall.toString reveals '$x': $s"))
    assert(s.contains("<redacted>"), s)
    assert(s.contains(s"${call.body.length} bytes"), s)
    assert(s.contains("bedrock-runtime.us-east-1.amazonaws.com"), s)
    // also with upper-case header names
    val upper = call.copy(headers = call.headers.map((k, v) => k.toUpperCase -> v))
    assert(!upper.toString.contains(sig), upper.toString)
    assert(!upper.toString.contains(FakeToken), upper.toString)
  }

  test("the adapter identity records the config schema, connect timeout and response bound") {
    val p = adapter(always(body("accept"))).identityParameters
    assertEquals(p.get("er.adjudicatorConfigSchema"), Some("er-llm-adapter-config-v2"))
    assertEquals(p.get("er.adjudicatorConnectTimeoutMs"), Some("2000"))
    assertEquals(p.get("er.adjudicatorMaxResponseBytes"), Some("65536"))
    p.values.foreach { v =>
      Vector(FakeSecret, FakeAccessKey, FakeToken).foreach(x => assert(!v.contains(x), v))
    }
  }
