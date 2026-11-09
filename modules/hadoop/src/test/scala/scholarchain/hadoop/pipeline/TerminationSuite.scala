package scholarchain.hadoop.pipeline

import scala.concurrent.duration.*

/** The bounded termination wait, the quarantine latch and the stop conditions, without Hadoop. */
class TerminationSuite extends munit.FunSuite:
  private val none = () => Vector.empty[String]

  test("complete with no live thread is confirmed at once"):
    val o = Termination.await(() => true, none, 5.seconds, 10)
    assert(o.confirmed)
    assert(o.complete)

  test("never complete: unconfirmed after the bounded wait, not before"):
    val t0 = System.nanoTime()
    val o = Termination.await(() => false, none, 300.millis, 10)
    assert((System.nanoTime() - t0) >= 300.millis.toNanos)
    assert(!o.confirmed && !o.complete)
    assertEquals(o.confirmedAtNanos, None)

  test("complete but a live runner thread: unconfirmed, the thread is reported"):
    val thread = Vector("LocalJobRunner Map Task Executor #0")
    val o = Termination.await(() => true, () => thread, 200.millis, 10)
    assert(!o.confirmed)
    assertEquals(o.live, thread)

  test("a throwing completion probe counts as not complete"):
    val o = Termination.await(() => throw new java.io.IOException("x"), none, 100.millis, 10)
    assert(!o.confirmed && !o.complete)

  test("completion after some polls is confirmed"):
    var n = 0
    val o = Termination.await(() => { n += 1; n > 3 }, none, 5.seconds, 10)
    assert(o.confirmed)

  test("the quarantine keeps its first reason and refuses"):
    val q = new Quarantine
    q.check()
    q.trip("first")
    q.trip("second")
    assertEquals(q.reason, Some("first"))
    assertEquals(intercept[PipelineQuarantined](q.check()).reason, "first")

  test("stop conditions: cancellation first, then an overdue deadline; invalid waits refused"):
    val t = new CancellationToken
    val c = RunControl(deadline = Some(Deadline.now - 1.second), token = t)
    assertEquals(c.stopCause.map(_._1), Some(StopCause.Deadline))
    t.cancel("why")
    t.cancel("ignored")
    assertEquals(c.stopCause, Some(StopCause.Cancelled -> "cancelled: why"))
    assertEquals(RunControl().stopCause, None)
    assertEquals(RunControl(deadline = Some(Deadline.now + 1.hour)).stopCause, None)
    assertEquals(RunControl(terminationWait = 0.seconds, pollMillis = 0).problems.size, 2)

  test("the public constructor never installs a test hook"):
    val c = RunControl(deadline = Some(Deadline.now + 1.hour), pollMillis = 5)
    assert(c.beforeSubmit eq RunControl.NoHook)
    assert(RunControl().beforeSubmit eq RunControl.NoHook)
    val hooked = c.withBeforeSubmit((_, _) => ())
    assert(!(hooked.beforeSubmit eq RunControl.NoHook))
    assertEquals(hooked.deadline, c.deadline)
    assertEquals(hooked.pollMillis, 5L)
