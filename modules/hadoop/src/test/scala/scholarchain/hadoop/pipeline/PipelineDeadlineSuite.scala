package scholarchain.hadoop.pipeline

import java.nio.file.{Files, Path}
import java.util.concurrent.TimeUnit

import scala.concurrent.duration.*

import scholarchain.core.id.RunId
import scholarchain.hadoop.TestSupport

/** Run-level deadline and cancellation of LocalPipeline (JOBS.md, "Run deadline and cancellation").
  * A test-only mapper that blocks until it is killed stands in for a slow job. The proof of
  * termination is the pipeline's own evidence (the job reported completion and no LocalJobRunner
  * thread is alive), never a failed Future or daemon status.
  *
  * The tests run in declaration order; "the next test starts only after ..." reads the confirmation
  * time recorded by the test before it.
  */
class PipelineDeadlineSuite extends BoundedSuite:
  private val snapshot = "synthetic-basic"
  private def seed = PipelineFixtures.fixtureSeed("dblp/basic.xml", snapshot)

  @volatile private var confirmedAt: Option[Long] = None

  private final case class Req(req: PipelineRequest, out: Path):
    def ingestRoot: Path = OutputLayout(out, snapshot, req.ingestRunId).runRoot
    def derivedRoot: Path = OutputLayout(out, snapshot, req.derivedRunId).runRoot
    def jobDir(j: PipelineJob): Path = OutputLayout(out, snapshot, req.ingestRunId).jobDir(j)

  private def request(control: RunControl): Req =
    val out = TestSupport.tempDir("deadline-")
    val r = PipelineRequest(
      TestSupport.settings,
      seed,
      None,
      out,
      RunId.fresh(),
      RunId.fresh(),
      TestSupport.CodeRevision,
      control
    )
    Req(r, out)

  /** Cancels `token` once a substituted mapper has started (or after 120 s, so nothing hangs). */
  private def cancelWhenStarted(token: CancellationToken): Unit =
    val t = new Thread(
      () =>
        val ok = StopTestMappers.started.await(120, TimeUnit.SECONDS)
        token.cancel(if ok then "test: mapper started" else "test: mapper never started")
      ,
      "cancel-when-started"
    )
    t.setDaemon(true)
    t.start()

  private def assertConfirmed(ev: StopEvidence): Unit =
    assert(ev.terminationConfirmed, ev.summary)
    assertEquals(ev.liveRunnerThreads, Vector.empty)
    assert(ev.terminationConfirmedNanos.exists(_ >= ev.stopDetectedNanos), ev.summary)
    assertEquals(Termination.localRunnerThreads(), Vector.empty, "no LocalJobRunner thread after")

  test("a passed deadline starts no job and writes no run directory"):
    val r = request(RunControl(deadline = Some(Deadline.now - 1.second)))
    val ev = intercept[DeadlineExceeded](LocalPipeline.run(r.req)).evidence
    assertEquals(ev.cause, StopCause.Deadline)
    assertEquals(ev.stopped, None)
    assertEquals(ev.launched, Vector.empty)
    assertEquals(ev.notStarted, LocalPipeline.plan(r.req))
    assertEquals(ev.jobReportedComplete, None)
    assertConfirmed(ev)
    assert(!Files.exists(r.ingestRoot) && !Files.exists(r.derivedRoot))

  test("a deadline during a job kills it, confirms termination and starts nothing after it"):
    StopTestMappers.reset()
    val target = PipelineJob.DblpXmlExtract
    val r = request(
      RunControl(deadline = Some(Deadline.now + 10.seconds), terminationWait = 30.seconds)
        .withBeforeSubmit(StopTestMappers.substitute(target, classOf[BlockUntilKilledMapper]))
    )
    val ev = intercept[DeadlineExceeded](LocalPipeline.run(r.req)).evidence
    assertEquals(StopTestMappers.started.getCount, 0L, "the blocking mapper ran")
    assertEquals(ev.cause, StopCause.Deadline)
    assertEquals(ev.stopped, Some(target), ev.summary)
    assertEquals(ev.launched, Vector(target))
    assertEquals(ev.completed, Vector.empty)
    assertEquals(ev.notStarted, LocalPipeline.plan(r.req).tail)
    assert(ev.killRequested, ev.killError.toString)
    assertEquals(ev.jobReportedComplete, Some(true))
    assertConfirmed(ev)
    // nothing after the stopped job: no later job directory, no derived run, no run report
    val ingest = OutputLayout(r.out, snapshot, r.req.ingestRunId)
    assert(Files.exists(ingest.manifestFile), "the ingestion run was created before the job")
    assert(!Files.exists(r.jobDir(PipelineJob.PublicationTeam)))
    assert(!Files.exists(r.derivedRoot))
    assert(!Files.exists(ingest.reportFile), "a stopped run has no run report")
    confirmedAt = ev.terminationConfirmedNanos

  test("the next test starts only after the stopped job's termination was confirmed"):
    val start = System.nanoTime()
    assert(confirmedAt.exists(_ < start), s"confirmedAt=$confirmedAt start=$start")
    assertEquals(Termination.localRunnerThreads(), Vector.empty)
    assertEquals(LocalPipeline.quarantined, None)

  test("a cancellation during a mid-chain job stops it; earlier jobs completed, later not started"):
    StopTestMappers.reset()
    val target = PipelineJob.PublicationTeam
    val token = new CancellationToken
    val r = request(
      RunControl(token = token)
        .withBeforeSubmit(StopTestMappers.substitute(target, classOf[BlockUntilKilledMapper]))
    )
    cancelWhenStarted(token)
    val ev = intercept[PipelineCancelled](LocalPipeline.run(r.req)).evidence
    assertEquals(ev.cause, StopCause.Cancelled)
    assertEquals(ev.stopped, Some(target), ev.summary)
    assertEquals(ev.completed, Vector(PipelineJob.DblpXmlExtract))
    assertEquals(ev.launched, Vector(PipelineJob.DblpXmlExtract, target))
    assertEquals(ev.notStarted, LocalPipeline.plan(r.req).drop(2))
    assertEquals(ev.jobReportedComplete, Some(true))
    assertConfirmed(ev)
    assert(!Files.exists(r.jobDir(PipelineJob.CoauthorPairExpansion)))
    assert(!Files.exists(r.derivedRoot))

  test("unconfirmed termination fails closed and the quarantine refuses the next run"):
    StopTestMappers.reset()
    val gate = new RunGate
    val q = gate.quarantine
    val token = new CancellationToken
    val target = PipelineJob.DblpXmlExtract
    val r = request(
      RunControl(token = token, terminationWait = 2.seconds)
        .withBeforeSubmit(StopTestMappers.substitute(target, classOf[IgnoreInterruptMapper]))
    )
    try
      cancelWhenStarted(token)
      val ev = intercept[TerminationUnconfirmed](LocalPipeline.runIn(r.req, gate)).evidence
      assertEquals(ev.stopped, Some(target))
      assert(!ev.terminationConfirmed)
      assertEquals(ev.terminationConfirmedNanos, None)
      assert(ev.liveRunnerThreads.nonEmpty, ev.summary)
      assert(q.reason.isDefined)
      assertEquals(LocalPipeline.quarantined, None, "the test's own quarantine, not the JVM's")
      val next = request(RunControl())
      assert(gate.busy, "the gate keeps its permit after unconfirmed termination")
      intercept[PipelineQuarantined](LocalPipeline.runIn(next.req, gate))
      assert(!Files.exists(next.ingestRoot), "a refused run writes nothing")
    finally
      // end the abandoned task; if it does not end, quarantine the JVM (fail closed)
      StopTestMappers.release.set(true)
      val end = System.nanoTime() + 60.seconds.toNanos
      while Termination.localRunnerThreads().nonEmpty && System.nanoTime() < end do
        Thread.sleep(100)
      val live = Termination.localRunnerThreads()
      if live.nonEmpty then
        LocalPipeline.quarantine(s"released test task did not end: ${live.mkString(", ")}")
        fail(s"released test task did not end: $live")
