package scholarchain.hadoop.pipeline

import java.nio.file.{Files, Path}

import scala.concurrent.duration.*

import scholarchain.core.id.RunId
import scholarchain.hadoop.TestSupport

/** Cleanup on every exit after a submission (JOBS.md "Run deadline and cancellation", "Every exit
  * after submission"). Faults are injected through the package-private job-handle seam
  * (`RunControl.withJobWrapper`, [[FaultyHandle]]) and test mappers; each test uses its own
  * [[RunGate]], so an unconfirmed termination quarantines only that gate.
  *
  * Every test asserts: the original failure is preserved, no later job started, and termination was
  * confirmed (gate free) or the gate is quarantined and keeps its permit. Tests run in declaration
  * order; the last one starts a full run only after the recorded confirmations.
  */
class PipelineCleanupSuite extends BoundedSuite:
  private val snapshot = "synthetic-basic"
  private def seed = PipelineFixtures.fixtureSeed("dblp/basic.xml", snapshot)

  @volatile private var lastConfirmed: Option[Long] = None

  private final case class Req(req: PipelineRequest, out: Path):
    def layout: OutputLayout = OutputLayout(out, snapshot, req.ingestRunId)
    def derivedRoot: Path = OutputLayout(out, snapshot, req.derivedRunId).runRoot

  private def request(control: RunControl): Req =
    val out = TestSupport.tempDir("cleanup-")
    Req(
      PipelineRequest(
        TestSupport.settings,
        seed,
        None,
        out,
        RunId.fresh(),
        RunId.fresh(),
        TestSupport.CodeRevision,
        control
      ),
      out
    )

  private def blocking(
      target: PipelineJob,
      mapper: Class[? <: org.apache.hadoop.mapreduce.Mapper[?, ?, ?, ?]]
  ) = StopTestMappers.substitute(target, mapper)

  /** Confirmed termination: no live runner thread, gate free, nothing after the stopped job. */
  private def assertConfirmed(ev: StopEvidence, gate: RunGate, r: Req): Unit =
    assert(ev.terminationConfirmed, ev.summary)
    assertEquals(ev.liveRunnerThreads, Vector.empty)
    assertEquals(Termination.localRunnerThreads(), Vector.empty)
    assert(!gate.busy, "the permit is given back after confirmed termination")
    assertEquals(gate.quarantine.reason, None)
    assertEquals(ev.notStarted, LocalPipeline.plan(r.req).filterNot(ev.launched.contains))
    ev.notStarted.foreach(j => assert(!Files.exists(r.layout.jobDir(j)), j.dirName))
    assert(!Files.exists(r.layout.reportFile), "a stopped run has no run report")
    lastConfirmed = ev.terminationConfirmedNanos

  /** Ends an abandoned test task and waits for it; if it does not end, quarantines the JVM. */
  private def endAbandoned(stop: () => Unit): Unit =
    StopTestMappers.release.set(true)
    try stop()
    catch case scala.util.control.NonFatal(_) => ()
    val end = System.nanoTime() + 60.seconds.toNanos
    while Termination.localRunnerThreads().nonEmpty && System.nanoTime() < end do Thread.sleep(100)
    val live = Termination.localRunnerThreads()
    if live.nonEmpty then
      LocalPipeline.quarantine(s"abandoned test task did not end: ${live.mkString(", ")}")
      fail(s"abandoned test task did not end: $live")

  test("an ordinary job failure (a mapper that throws) is cleaned up; later jobs never start"):
    val gate = new RunGate
    val target = PipelineJob.PublicationTeam
    val r = request(RunControl().withBeforeSubmit(blocking(target, classOf[ThrowingMapper])))
    val e = intercept[JobFailed](LocalPipeline.runIn(r.req, gate))
    val ev = e.stop.getOrElse(fail("JobFailed without cleanup evidence"))
    assertEquals(ev.cause, StopCause.JobUnsuccessful)
    assertEquals(e.job, target)
    assertEquals(ev.stopped, Some(target))
    assertEquals(ev.completed, Vector(PipelineJob.DblpXmlExtract))
    assert(ev.originalFailure.exists(_.isInstanceOf[JobFailed]), "the original failure is kept")
    assertEquals(ev.killRequested, false, "a completed job is not killed")
    assertEquals(ev.jobReportedComplete, Some(true))
    assertConfirmed(ev, gate, r)
    assert(!Files.exists(r.derivedRoot))

  // The seam throws before calling the real submit, so the real Job stays in state DEFINE and
  // every `isComplete` on it throws IllegalStateException: no successful completion observation
  // can be obtained. A throwing submit and an empty thread scan are not evidence that the job never
  // started, so the outcome is UNCONFIRMED (conservative), not confirmed.
  test("a submission exception before the real submit: completion unknown -> unconfirmed"):
    val gate = new RunGate
    val f = Faults(submitThrowsBefore = true)
    val r = request(
      RunControl(terminationWait = 2.seconds)
        .withJobWrapper(FaultyHandle.wrap(PipelineJob.DblpXmlExtract, f))
    )
    val e = intercept[TerminationUnconfirmed](LocalPipeline.runIn(r.req, gate))
    val ev = e.evidence
    assertEquals(ev.cause, StopCause.Error)
    assert(e.getCause.getMessage.contains("submit refused"), "the original failure is the cause")
    assert(ev.originalFailure.exists(_ eq e.getCause))
    assertEquals(ev.launched, Vector(PipelineJob.DblpXmlExtract))
    assertEquals(ev.jobReportedComplete, None, "no completion observation succeeded")
    assertEquals(ev.liveRunnerThreads, Vector.empty, "an empty thread scan alone confirms nothing")
    assert(!ev.terminationConfirmed)
    assert(ev.killError.isDefined, "killJob of an unsubmitted job throws; recorded")
    assert(ev.cleanupErrors.nonEmpty && e.getSuppressed.nonEmpty)
    assert(gate.busy && gate.quarantine.reason.isDefined, "permit retained, gate quarantined")
    intercept[PipelineQuarantined](LocalPipeline.runIn(request(RunControl()).req, gate))
    assertEquals(LocalPipeline.quarantined, None, "only this test's gate")

  test("completion status keeps throwing with no thread alive: unconfirmed, quarantined"):
    StopTestMappers.reset()
    val gate = new RunGate
    val target = PipelineJob.DblpXmlExtract
    // after the mapper runs, every status call throws; the real kill works, so the threads end
    val f = Faults(completeThrows = Int.MaxValue, afterMapperStart = true)
    val r = request(
      RunControl(terminationWait = 3.seconds)
        .withBeforeSubmit(blocking(target, classOf[BlockUntilKilledMapper]))
        .withJobWrapper(FaultyHandle.wrap(target, f))
    )
    try
      val e = intercept[TerminationUnconfirmed](LocalPipeline.runIn(r.req, gate))
      val ev = e.evidence
      assertEquals(f.firedWithMapperRunning, Some(true))
      assert(ev.killRequested, "the job was killed")
      assertEquals(ev.liveRunnerThreads, Vector.empty, "no thread alive at the deadline")
      assertEquals(ev.jobReportedComplete, None, "no cleanup observation of completion succeeded")
      assert(!ev.terminationConfirmed, "thread evidence alone never confirms")
      assert(ev.cleanupErrors.exists(_.contains("status unavailable")))
      assert(e.getCause.getMessage.contains("status unavailable"), "the original is the cause")
      assert(gate.busy && gate.quarantine.reason.isDefined, "permit retained, gate quarantined")
      intercept[PipelineQuarantined](LocalPipeline.runIn(request(RunControl()).req, gate))
      assertEquals(LocalPipeline.quarantined, None, "only this test's gate")
    finally endAbandoned(() => ())

  test("a submission exception after the job started: the job is killed and awaited"):
    StopTestMappers.reset()
    val gate = new RunGate
    val target = PipelineJob.DblpXmlExtract
    val f = Faults(submitThrowsAfter = true, afterMapperStart = true)
    val r = request(
      RunControl()
        .withBeforeSubmit(blocking(target, classOf[BlockUntilKilledMapper]))
        .withJobWrapper(FaultyHandle.wrap(target, f))
    )
    val e = intercept[PipelineAborted](LocalPipeline.runIn(r.req, gate))
    val ev = e.evidence
    assertEquals(f.firedWithMapperRunning, Some(true), "the fault hit a job with a running task")
    assert(e.getCause.getMessage.contains("after start"))
    assert(ev.killRequested, ev.summary)
    assertEquals(ev.jobReportedComplete, Some(true))
    assertConfirmed(ev, gate, r)

  test("a transient status failure followed by a successful true observation is confirmed"):
    StopTestMappers.reset()
    val gate = new RunGate
    val target = PipelineJob.DblpXmlExtract
    val f = Faults(completeThrows = 1, afterMapperStart = true)
    val r = request(
      RunControl()
        .withBeforeSubmit(blocking(target, classOf[BlockUntilKilledMapper]))
        .withJobWrapper(FaultyHandle.wrap(target, f))
    )
    val e = intercept[PipelineAborted](LocalPipeline.runIn(r.req, gate))
    assertEquals(f.firedWithMapperRunning, Some(true), "the fault hit a job with a running task")
    assert(e.getCause.getMessage.contains("status unavailable"))
    assert(e.evidence.killRequested)
    assertEquals(e.evidence.jobReportedComplete, Some(true), "positive completion evidence")
    assertConfirmed(e.evidence, gate, r)

  test("a counter-retrieval exception after a completed job: no kill, confirmed, nothing later"):
    val gate = new RunGate
    val f = Faults(countersThrow = true)
    val r = request(RunControl().withJobWrapper(FaultyHandle.wrap(PipelineJob.DblpXmlExtract, f)))
    val e = intercept[PipelineAborted](LocalPipeline.runIn(r.req, gate))
    val ev = e.evidence
    assert(e.getCause.getMessage.contains("counters unavailable"))
    assertEquals(
      ev.completed,
      Vector.empty,
      "a job whose outcome could not be read is not completed"
    )
    assertEquals(ev.killRequested, false)
    assertConfirmed(ev, gate, r)

  test("killJob throws after killing: the kill error is recorded, termination still confirmed"):
    StopTestMappers.reset()
    val gate = new RunGate
    val target = PipelineJob.DblpXmlExtract
    val f = Faults(completeThrows = 1, killThrowsAfterKilling = true, afterMapperStart = true)
    val r = request(
      RunControl()
        .withBeforeSubmit(blocking(target, classOf[BlockUntilKilledMapper]))
        .withJobWrapper(FaultyHandle.wrap(target, f))
    )
    val e = intercept[PipelineAborted](LocalPipeline.runIn(r.req, gate))
    val ev = e.evidence
    assertEquals(f.firedWithMapperRunning, Some(true), "the fault hit a job with a running task")
    assert(ev.killError.exists(_.contains("kill reported failure")), ev.killError.toString)
    assert(e.getSuppressed.exists(_.getMessage.contains("kill reported failure")))
    assert(e.getCause.getMessage.contains("status unavailable"), "the original stays the cause")
    assertConfirmed(ev, gate, r)

  test("killJob throws without killing: unconfirmed, gate quarantined and never reusable"):
    StopTestMappers.reset()
    val gate = new RunGate
    val target = PipelineJob.DblpXmlExtract
    val reentry = new java.util.concurrent.atomic.AtomicReference[Option[Throwable]](None)
    val other = request(RunControl())
    val f = Faults(
      completeThrows = 1,
      killThrowsWithoutKilling = true,
      afterMapperStart = true,
      onKill = () =>
        // while cleanup is in progress the permit is held: a second run is refused
        reentry.set(Some(intercept[PipelineException](LocalPipeline.runIn(other.req, gate))))
    )
    val r = request(
      RunControl(terminationWait = 2.seconds)
        .withBeforeSubmit(blocking(target, classOf[BlockUntilKilledMapper]))
        .withJobWrapper(FaultyHandle.wrap(target, f))
    )
    try
      val e = intercept[TerminationUnconfirmed](LocalPipeline.runIn(r.req, gate))
      val ev = e.evidence
      assertEquals(f.firedWithMapperRunning, Some(true))
      assert(!ev.terminationConfirmed)
      assert(ev.liveRunnerThreads.nonEmpty, ev.summary)
      assert(ev.killError.exists(_.contains("kill refused")))
      assert(e.getCause.getMessage.contains("status unavailable"), "the original is the cause")
      assert(reentry.get.exists(_.getMessage.contains("another LocalPipeline run")))
      assert(!Files.exists(other.layout.runRoot))
      assert(gate.quarantine.reason.isDefined)
      assert(gate.busy, "the permit is kept while earlier work may still run")
      intercept[PipelineQuarantined](LocalPipeline.runIn(request(RunControl()).req, gate))
      assertEquals(LocalPipeline.quarantined, None, "only this test's gate is quarantined")
    finally endAbandoned(() => f.real.get.kill())

  test("a worker ignoring interruption on a failure path: unconfirmed and quarantined"):
    StopTestMappers.reset()
    val gate = new RunGate
    val target = PipelineJob.DblpXmlExtract
    // o34: without gating, the fault fired on the first status poll, before the task reached
    // the mapper; the kill then truly ended the job (no LocalJobRunner thread left, and only the
    // job thread launches tasks), so "confirmed" was correct and the TEST was non-deterministic.
    // The fault now fires only once the interrupt-ignoring mapper runs.
    val f = Faults(completeThrows = 1, afterMapperStart = true)
    val r = request(
      RunControl(terminationWait = 2.seconds)
        .withBeforeSubmit(blocking(target, classOf[IgnoreInterruptMapper]))
        .withJobWrapper(FaultyHandle.wrap(target, f))
    )
    try
      val e = intercept[TerminationUnconfirmed](LocalPipeline.runIn(r.req, gate))
      assertEquals(f.firedWithMapperRunning, Some(true))
      assert(e.evidence.killRequested)
      assert(e.evidence.liveRunnerThreads.nonEmpty)
      assert(e.evidence.originalFailure.exists(_.getMessage.contains("status unavailable")))
      assert(gate.busy && gate.quarantine.reason.isDefined)
      intercept[PipelineQuarantined](LocalPipeline.runIn(request(RunControl()).req, gate))
    finally endAbandoned(() => ())

  test("an interrupt raised during cleanup is restored and never claims termination early"):
    StopTestMappers.reset()
    val gate = new RunGate
    val target = PipelineJob.DblpXmlExtract
    // deterministic: the kill really happens, but the task ignores the interrupt and stays
    // alive, so the interrupted wait can only end unconfirmed
    val f = Faults(completeThrows = 1, killInterrupts = true, afterMapperStart = true)
    val r = request(
      RunControl()
        .withBeforeSubmit(blocking(target, classOf[IgnoreInterruptMapper]))
        .withJobWrapper(FaultyHandle.wrap(target, f))
    )
    try
      val t0 = System.nanoTime()
      val e = intercept[TerminationUnconfirmed](LocalPipeline.runIn(r.req, gate))
      assert(Thread.interrupted(), "the interrupt flag is restored (and cleared here)")
      assertEquals(f.firedWithMapperRunning, Some(true))
      val ev = e.evidence
      assert(ev.cleanupErrors.exists(_.contains("InterruptedException")), ev.cleanupErrors.toString)
      assert(ev.liveRunnerThreads.nonEmpty, ev.summary)
      assert(
        System.nanoTime() - t0 < RunControl().terminationWait.toNanos,
        "the interrupt ended the wait early"
      )
      assert(gate.busy && gate.quarantine.reason.isDefined)
    finally
      Thread.interrupted()
      endAbandoned(() => ())

  // Reviewer finding: a fatal error inside the cleanup used to escape to the outer handler, which
  // settled it as "no active job" and could confirm from an empty thread scan alone.
  test("a fatal error inside cleanup leaves the run uncertain: rethrown, never thread-confirmed"):
    StopTestMappers.reset()
    val gate = new RunGate
    val target = PipelineJob.DblpXmlExtract
    // original: status throws once (mapper running); the real kill works, then LinkageError
    val f = Faults(completeThrows = 1, killFatalAfterKilling = true, afterMapperStart = true)
    val r = request(
      RunControl()
        .withBeforeSubmit(blocking(target, classOf[BlockUntilKilledMapper]))
        .withJobWrapper(FaultyHandle.wrap(target, f))
    )
    try
      // munit's intercept handles non-fatal throwables only; catch the fatal error explicitly
      val caught =
        try
          LocalPipeline.runIn(r.req, gate)
          None
        catch case e: LinkageError => Some(e)
      val fatal = caught.getOrElse(fail("the fatal error was not propagated"))
      assertEquals(fatal.getMessage, "test: fatal error during cleanup", "rethrown unchanged")
      assertEquals(f.firedWithMapperRunning, Some(true))
      val suppressed = fatal.getSuppressed.toVector
      assert(
        suppressed.exists(_.getMessage == "test: status unavailable"),
        "the original failure is preserved"
      )
      val unconfirmed = suppressed.collect { case u: TerminationUnconfirmed => u }
      assertEquals(unconfirmed.size, 1, "the uncertain evidence is attached")
      val ev = unconfirmed.head.evidence
      assert(!ev.terminationConfirmed, "no confirmation claimed")
      assertEquals(ev.stopped, Some(target))
      assert(ev.originalFailure.exists(_.getMessage == "test: status unavailable"))
      assert(ev.cleanupErrors.exists(_.contains("LinkageError")))
      assertEquals(unconfirmed.head.getCause.getMessage, "test: status unavailable")
      assert(gate.busy && gate.quarantine.reason.isDefined, "permit retained, gate quarantined")
      intercept[PipelineQuarantined](LocalPipeline.runIn(request(RunControl()).req, gate))
      assertEquals(LocalPipeline.quarantined, None, "the JVM-wide quarantine is untouched")
    finally endAbandoned(() => ())
    // the job was really killed: the thread scan is empty now, which confirmed nothing above
    assertEquals(Termination.localRunnerThreads(), Vector.empty)
    assert(gate.busy, "an empty thread scan later does not release the permit")

  test("the next run begins only after confirmed termination and runs normally"):
    val start = System.nanoTime()
    assert(lastConfirmed.exists(_ < start), s"lastConfirmed=$lastConfirmed start=$start")
    assertEquals(Termination.localRunnerThreads(), Vector.empty)
    assertEquals(LocalPipeline.quarantined, None)
    val r = request(RunControl())
    val result = LocalPipeline.run(r.req)
    assert(Files.isRegularFile(result.derived.layout.reportFile))
    assertEquals(result.derived.jobs.size, 7)
