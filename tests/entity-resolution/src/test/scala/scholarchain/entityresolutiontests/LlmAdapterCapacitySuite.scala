package scholarchain.entityresolutiontests

import java.time.Duration
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.jdk.CollectionConverters.*

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.enums.MatchOutcome
import scholarchain.entityresolution.resolve.{Adjudication, AdjudicationInput, AdjudicationResult}
import scholarchain.entityresolution.resolve.{AdjudicatorReply, BedrockConverseAdjudicator}
import scholarchain.entityresolution.resolve.{HttpCall, HttpOutcome, LlmCache, LlmTransport}
import scholarchain.entityresolution.resolve.MatchPath
import scholarchain.entityresolutiontests.AdapterKit.*
import scholarchain.entityresolutiontests.ErKit.*

// ER-9d (SPEC 27.10), independent adversarial coverage of the adapter's worker capacity: a slot is
// held by a worker until the worker itself finishes; a caller waits for a slot at most until the
// attempt deadline and then fails with LLM_CAPACITY_EXHAUSTED (UNRESOLVED, not retried, not
// cached). OFFLINE fixture transports only (no sockets), fake injected credentials. Every test
// releases its blocked fixture threads and waits for the adapter's workers before it ends. No test
// asserts that a cancellation terminates a worker.
class LlmAdapterCapacitySuite extends munit.FunSuite:
  private val R = CandidateEntityKind.RESEARCHER
  private val m = mention("conf/et/Ca1")
  private val a = oaAuthor("W9930000001")

  private val data = Data(
    Vector(dblpWork("conf/et/Ca1", "Capacity Paper One", None, Vector("Uma Capacity" -> noIds))),
    sourceWorks = Vector(
      oaWork("W9930000001", "Another Capacity Title", None, Vector("Uma Capacity" -> noIds))
    ),
    candidatePairs = Vector(m -> a)
  )

  private lazy val input: AdjudicationInput =
    val adj = ScriptedAdjudicator("et-capture-double", _ => AdjudicatorReply.Timeout)
    decide(data, ctx(R, policy = Some(widePolicy(R)), adjudicator = adj))
    assertEquals(adj.seen.size, 1, "precondition: the pair is in the LLM band")
    adj.seen.head

  private def accept = ok(envelope(output(input, "accept")))

  // 1000 ms is the smallest allowed attempt deadline; connect timeout must not exceed it
  private def cfg(retries: Int, timeoutMs: Int) =
    config.copy(timeoutMs = timeoutMs, connectTimeoutMs = 500, maxRetries = retries)

  private def capped(t: LlmTransport, bound: Int, retries: Int, timeoutMs: Int = 1000) =
    BedrockConverseAdjudicator(cfg(retries, timeoutMs), t, provider, bound, () => at, _ => ())

  /** A transport that IGNORES cancellation: it swallows every interrupt and returns only when
    * released, then answers `accept`.
    */
  final class Stubborn extends LlmTransport:
    val release = CountDownLatch(1)
    val calls = AtomicInteger(0)
    val inFlight = AtomicInteger(0)
    val peak = AtomicInteger(0)
    val interruptsSwallowed = AtomicInteger(0)
    def send(call: HttpCall, timeout: Duration): HttpOutcome =
      calls.incrementAndGet()
      val n = inFlight.incrementAndGet()
      peak.accumulateAndGet(n, (x, y) => math.max(x, y))
      try
        var done = false
        while !done do
          try
            release.await()
            done = true
          catch case _: InterruptedException => interruptsSwallowed.incrementAndGet()
        accept
      finally inFlight.decrementAndGet()

  /** A transport that delays `ms` and honours cancellation (an interrupt ends it at once). */
  final class Delaying(ms: Long) extends LlmTransport:
    val calls = AtomicInteger(0)
    val inFlight = AtomicInteger(0)
    val peak = AtomicInteger(0)
    def send(call: HttpCall, timeout: Duration): HttpOutcome =
      calls.incrementAndGet()
      val n = inFlight.incrementAndGet()
      peak.accumulateAndGet(n, (x, y) => math.max(x, y))
      try
        Thread.sleep(ms)
        accept
      catch case _: InterruptedException => HttpOutcome.Failed("et: cancelled")
      finally inFlight.decrementAndGet()

  /** Samples `liveWorkers` every few ms while `body` runs; returns (result, max sampled). */
  private def sampling[A](ad: BedrockConverseAdjudicator)(body: => A): (A, Int) =
    val max = AtomicInteger(0)
    val stop = AtomicBoolean(false)
    val sampler = Thread { () =>
      while !stop.get do
        max.accumulateAndGet(ad.liveWorkers, (x, y) => math.max(x, y))
        Thread.sleep(2)
    }
    sampler.setDaemon(true)
    sampler.start()
    try (body, max.get)
    finally
      stop.set(true)
      sampler.join(2000)

  private def awaitIdle(ad: BedrockConverseAdjudicator, bound: Int): Unit =
    val deadline = System.nanoTime() + 10000L * 1000000
    while (ad.liveWorkers > 0 || ad.availableSlots < bound) && System.nanoTime() < deadline do
      Thread.sleep(10)

  private def concurrently(n: Int)(f: => AdjudicationResult): Vector[AdjudicationResult] =
    val out = ConcurrentLinkedQueue[AdjudicationResult]()
    val go = CountDownLatch(1)
    val ts = (1 to n).map(_ =>
      Thread { () =>
        go.await()
        out.add(f)
        ()
      }
    )
    ts.foreach(_.start())
    go.countDown()
    ts.foreach(_.join(30000))
    assert(ts.forall(!_.isAlive), "a caller did not return")
    out.asScala.toVector

  test("LLM_CAPACITY_EXHAUSTED is an adapter failure code") {
    assert(Adjudication.AdapterFailureCodes.contains("LLM_CAPACITY_EXHAUSTED"))
  }

  test("an occupied worker that ignores cancellation exhausts capacity; recovery after release") {
    val t = Stubborn()
    val ad = capped(t, bound = 1, retries = 2)
    try
      val cache = LlmCache()
      val (r1, max1) = sampling(ad)(Adjudication.run(ad, cache, input))
      // attempt 1 timed out at the deadline (its worker ignores the cancellation and keeps the
      // slot); the retry found no free slot within its own deadline
      assertEquals((r1.outcome, r1.code), (MatchOutcome.UNRESOLVED, "LLM_CAPACITY_EXHAUSTED"))
      assertEquals(t.calls.get, 1, "a capacity failure started a new transport call")
      assert(max1 <= 1, s"liveWorkers exceeded the bound: $max1")
      assertEquals(ad.liveWorkers, 1, "the abandoned worker should still hold its slot")
      assertEquals(ad.availableSlots, 0)
      assertEquals(cache.all, Vector.empty, "a capacity failure was cached")
      // further callers fail fast at their own deadline: no new call, no new worker
      val started = System.nanoTime()
      val (r2, max2) = sampling(ad)(Adjudication.run(ad, cache, input))
      val waitedMs = (System.nanoTime() - started) / 1000000
      assertEquals(r2.code, "LLM_CAPACITY_EXHAUSTED")
      assert(waitedMs < 5000, s"the caller waited $waitedMs ms for a slot")
      assertEquals(t.calls.get, 1)
      assert(max2 <= 1, s"liveWorkers exceeded the bound: $max2")
      assertEquals(cache.all, Vector.empty)
      // the occupied worker finishes: its slot comes back and the adapter recovers
      t.release.countDown()
      awaitIdle(ad, 1)
      assertEquals((ad.liveWorkers, ad.availableSlots), (0, 1))
      val r3 = Adjudication.run(ad, cache, input)
      assertEquals(r3.code, "LLM_ACCEPT", "the adapter did not recover after the worker finished")
      assertEquals(t.calls.get, 2)
      assertEquals(cache.all.size, 1)
    finally
      t.release.countDown()
      awaitIdle(ad, 1)
  }

  test("concurrent callers never exceed the bound, even with stuck workers") {
    val t = Stubborn()
    val bound = 2
    val ad = capped(t, bound, retries = 1)
    try
      val (rs, max) = sampling(ad)(concurrently(5)(Adjudication.run(ad, LlmCache(), input)))
      assertEquals(rs.size, 5)
      assert(max <= bound, s"liveWorkers exceeded the bound: $max")
      assert(t.peak.get <= bound, s"${t.peak.get} transport calls ran at once")
      assert(t.calls.get <= bound, s"${t.calls.get} transport calls for $bound slots")
      rs.foreach { r =>
        assertEquals(r.outcome, MatchOutcome.UNRESOLVED, r.toString)
        assert(Set("LLM_CAPACITY_EXHAUSTED", "LLM_TIMEOUT")(r.code), r.toString)
      }
      assert(rs.exists(_.code == "LLM_CAPACITY_EXHAUSTED"), rs.map(_.code))
      assert(ad.liveWorkers <= bound)
    finally
      t.release.countDown()
      awaitIdle(ad, bound)
  }

  test("repeated timeouts of a cancellation-honouring transport give no false capacity failure") {
    val t = Delaying(30000)
    val ad = capped(t, bound = 1, retries = 2)
    try
      val (r, max) = sampling(ad)(Adjudication.run(ad, LlmCache(), input))
      assertEquals((r.outcome, r.code), (MatchOutcome.UNRESOLVED, "LLM_TIMEOUT"))
      assertEquals(t.calls.get, 3, "every attempt should have reached the transport")
      assert(max <= 1, s"liveWorkers exceeded the bound: $max")
    finally awaitIdle(ad, 1)
  }

  test("a delaying transport within the deadline: concurrent callers all succeed, bound kept") {
    val t = Delaying(150)
    val bound = 2
    val ad = capped(t, bound, retries = 0, timeoutMs = 5000)
    try
      val (rs, max) = sampling(ad)(concurrently(6)(Adjudication.run(ad, LlmCache(), input)))
      assertEquals(rs.map(_.code).distinct, Vector("LLM_ACCEPT"), rs.map(_.code))
      assertEquals(t.calls.get, 6)
      assert(t.peak.get <= bound, s"${t.peak.get} transport calls ran at once")
      assert(max <= bound, s"liveWorkers exceeded the bound: $max")
    finally awaitIdle(ad, bound)
  }

  test("a capacity failure through the resolver is UNRESOLVED on the PROBABILISTIC path") {
    val t = Stubborn()
    val ad = capped(t, bound = 1, retries = 1)
    try
      val d = byRefs(decide(data, ctx(R, policy = Some(widePolicy(R)), adjudicator = ad)), m, a)
      assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED, d.decision.reasonCodes)
      assertEquals(d.path, MatchPath.PROBABILISTIC)
      assert(d.decision.reasonCodes.contains("LLM_CAPACITY_EXHAUSTED"), d.decision.reasonCodes)
      assertEquals(t.calls.get, 1)
    finally
      t.release.countDown()
      awaitIdle(ad, 1)
  }
