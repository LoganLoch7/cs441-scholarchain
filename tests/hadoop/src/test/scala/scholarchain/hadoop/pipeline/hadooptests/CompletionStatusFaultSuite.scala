package scholarchain.hadoop.pipeline.hadooptests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.concurrent.duration.*

import org.apache.hadoop.mapreduce.{Job, Mapper}

import scholarchain.core.id.RunId
import scholarchain.hadoop.pipeline.{DblpXmlSeed, JobHandle, LocalPipeline, PipelineAborted}
import scholarchain.hadoop.pipeline.{PipelineJob, PipelineQuarantined, PipelineRequest}
import scholarchain.hadoop.pipeline.{RunControl, RunGate, StopCause, Termination}
import scholarchain.hadoop.pipeline.TerminationUnconfirmed
import scholarchain.hadooptests.{BoundedSuite, HtSupport, Synth}

// test-engineer's own mapper for the completion-status fault tests: setup records that the task
// has really started, then blocks until the task thread is interrupted (a real kill).
object StartSignallingMapper:
  val started = new AtomicBoolean(false)

class StartSignallingMapper extends Mapper[AnyRef, AnyRef, AnyRef, AnyRef]:
  override def setup(context: Mapper[AnyRef, AnyRef, AnyRef, AnyRef]#Context): Unit =
    StartSignallingMapper.started.set(true)
    while true do Thread.sleep(50)

// test-engineer's own fault-injecting JobHandle (not hadoop-engineer's FaultyHandle). Before the
// mapper has started, every call delegates; afterwards `isComplete` throws `injected` while
// `failuresLeft` is positive (or always when `persistent`), and delegates otherwise. All other
// operations, including kill, always delegate to the real HadoopJobHandle. With
// `linkageOnKill`, kill first performs the REAL kill and then throws the single pre-built
// `linkage` error (a fatal error escaping the cleanup; nothing is allocated in a loop).
final class StatusFaultHandle(
    inner: JobHandle,
    persistent: Boolean,
    transientFailures: Int,
    linkageOnKill: Boolean = false
) extends JobHandle:
  val injected = new IllegalStateException("injected isComplete failure (test-engineer)")
  val linkage = new LinkageError("injected LinkageError from kill (test-engineer)")
  val thrown = new AtomicInteger(0)
  val delegatedAfterStart = new AtomicInteger(0)
  val kills = new AtomicInteger(0)
  private val failuresLeft = new AtomicInteger(transientFailures)

  def submit(): Unit = inner.submit()

  def isComplete: Boolean =
    if !StartSignallingMapper.started.get then inner.isComplete
    else if persistent || failuresLeft.getAndDecrement() > 0 then
      thrown.incrementAndGet()
      throw injected
    else
      delegatedAfterStart.incrementAndGet()
      inner.isComplete

  def isSuccessful: Boolean = inner.isSuccessful
  def counters: org.apache.hadoop.mapreduce.Counters = inner.counters
  def failureInfo: String = inner.failureInfo

  def kill(): Unit =
    kills.incrementAndGet()
    inner.kill()
    if linkageOnKill then throw linkage

// Independent verification of the published cleanup decision rule (orchestrator relay):
// termination is confirmed only when an isComplete call has RETURNED true and, at that or a
// later poll, no LocalJobRunner thread is alive; a throwing isComplete is unknown; a throwing
// submit or kill and an empty thread scan are never evidence; without a true observation before
// terminationWait ends: TerminationUnconfirmed, the gate's quarantine tripped and its permit
// kept, every later run on that gate refused (PipelineQuarantined). Each test uses its OWN
// RunGate, so the process quarantine is never tripped.
class CompletionStatusFaultSuite extends BoundedSuite:

  private val J01 = PipelineJob.DblpXmlExtract

  // A one-record run whose J01 uses StartSignallingMapper and is wrapped in a StatusFaultHandle
  // (`persistent`, or `transientFailures` failures); also returns the installed handle.
  private def request(
      out: Path,
      ingest: RunId,
      derived: RunId,
      persistent: Boolean,
      transientFailures: Int,
      linkageOnKill: Boolean = false
  ): (PipelineRequest, () => Option[StatusFaultHandle]) =
    val doc = Vector(
      Synth.prolog("UTF-8"),
      "\n",
      Synth.article("st/1", Seq("Ann Lee"), "Status Probe.", "2020"),
      "\n",
      Synth.Epilog
    ).mkString.getBytes(UTF_8)
    val in = HtSupport.writeInput("status.xml", doc, None)
    val s = HtSupport.settings(100, 500, HtSupport.limits(8192, 1, None))
    val seed = DblpXmlSeed(in.root, in.file, "dblp-synthetic-status", 2026, UTF_8, None)
    var made: Option[StatusFaultHandle] = None
    def slowMapper(pj: PipelineJob, job: Job): Unit =
      if pj == J01 then job.setMapperClass(classOf[StartSignallingMapper])
    def wrap(pj: PipelineJob, h: JobHandle): JobHandle =
      if pj != J01 then h
      else
        val f = StatusFaultHandle(h, persistent, transientFailures, linkageOnKill)
        made = Some(f)
        f
    val control = RunControl(
      token = HtSupport.currentControl.token,
      terminationWait = 3.seconds,
      pollMillis = 50L
    ).withBeforeSubmit(slowMapper).withJobWrapper(wrap)
    val req = PipelineRequest(s, seed, None, out, ingest, derived, HtSupport.CodeRevision, control)
    (req, () => made)

  bounded("persistent status failure, empty thread scan: unconfirmed, gate quarantined"):
    StartSignallingMapper.started.set(false)
    val gate = new RunGate()
    val out = HtSupport.newTempDir("ht-out-status-p-")
    val (req, handleOf) = request(out, HtSupport.RunA, HtSupport.RunB, true, 0)
    val e = intercept[TerminationUnconfirmed](LocalPipeline.runIn(req, gate))
    val ev = e.evidence
    val h = handleOf().getOrElse(fail("the fault handle was never installed"))
    assert(StartSignallingMapper.started.get, "the mapper never started")
    assertEquals(ev.cause, StopCause.Error)
    assertEquals(ev.stopped, Some(J01))
    assertEquals(ev.terminationConfirmed, false)
    assertEquals(ev.terminationConfirmedNanos, None)
    assertEquals(ev.jobReportedComplete, None, "every completion call threw: unknown")
    assert(ev.killRequested, s"the real kill must work: ${ev.killError}")
    assertEquals(h.kills.get, 1)
    assertEquals(h.delegatedAfterStart.get, 0)
    assert(h.thrown.get >= 2, s"monitoring and cleanup both observed: ${h.thrown.get}")
    // the killed task ends: the thread scan is empty, yet that is never evidence
    assertEquals(ev.liveRunnerThreads, Vector.empty)
    assert(ev.originalFailure.exists(_ eq h.injected), "the original error is preserved")
    assert(e.getCause eq h.injected, "the original error is the cause")
    assert(gate.busy, "the permit stays taken after unconfirmed termination")
    assert(gate.quarantine.reason.isDefined, "the test gate is quarantined")
    val out2 = HtSupport.newTempDir("ht-out-status-p2-")
    val (req2, _) = request(out2, HtSupport.RunC, HtSupport.RunD, true, 0)
    intercept[PipelineQuarantined](LocalPipeline.runIn(req2, gate))
    assertEquals(HtSupport.allFiles(out2), Vector.empty, "a refused run writes nothing")
    assertEquals(LocalPipeline.quarantined, None, "the process gate is untouched")
    assertEquals(Termination.localRunnerThreads(), Vector.empty)

  bounded("transient status failure, then a true observation: confirmed, gate released"):
    StartSignallingMapper.started.set(false)
    val gate = new RunGate()
    val out = HtSupport.newTempDir("ht-out-status-t-")
    val (req, handleOf) = request(out, HtSupport.RunE, HtSupport.RunF, false, 3)
    val e = intercept[PipelineAborted](LocalPipeline.runIn(req, gate))
    val ev = e.evidence
    val h = handleOf().getOrElse(fail("the fault handle was never installed"))
    assert(StartSignallingMapper.started.get, "the mapper never started")
    assertEquals(ev.cause, StopCause.Error)
    assertEquals(ev.stopped, Some(J01))
    assertEquals(h.thrown.get, 3, "exactly the injected transient failures")
    assert(h.delegatedAfterStart.get >= 1, "a later call delegated")
    assert(ev.killRequested, s"kill: ${ev.killError}")
    assertEquals(ev.jobReportedComplete, Some(true))
    assert(ev.terminationConfirmed, ev.summary)
    assertEquals(ev.liveRunnerThreads, Vector.empty)
    assert(ev.terminationConfirmedNanos.exists(_ >= ev.stopDetectedNanos))
    assert(ev.originalFailure.exists(_ eq h.injected), "the original error is preserved")
    assert(!gate.busy, "the permit is given back after confirmed termination")
    assertEquals(gate.quarantine.reason, None)
    assertEquals(LocalPipeline.quarantined, None)
    assertEquals(Termination.localRunnerThreads(), Vector.empty)

  // Published behaviour (JOBS.md "Submission in doubt", relayed by the orchestrator): a FATAL
  // error escaping the cleanup while a submission is in doubt is rethrown as the SAME Error
  // instance, with suppressed [original failure, TerminationUnconfirmed]; the
  // TerminationUnconfirmed has terminationConfirmed false, stopped = the job, cause = the
  // original failure; the gate stays busy and quarantined; an empty thread scan never releases.
  // Here isComplete throws once after the mapper started (the original failure), then kill
  // performs the real kill and throws the pre-built LinkageError (so no runner thread is left).
  bounded("a fatal LinkageError escaping cleanup: same Error rethrown, gate stays in doubt"):
    StartSignallingMapper.started.set(false)
    val gate = new RunGate()
    val out = HtSupport.newTempDir("ht-out-status-l-")
    val (req, handleOf) =
      request(out, HtSupport.RunG, HtSupport.RunH, false, 1, linkageOnKill = true)
    // intercept does not catch fatal errors, so the LinkageError is caught explicitly
    val caught: Option[Throwable] =
      try
        LocalPipeline.runIn(req, gate)
        None
      catch case t: LinkageError => Some(t)
    val h = handleOf().getOrElse(fail("the fault handle was never installed"))
    assert(StartSignallingMapper.started.get, "the mapper never started")
    assert(caught.exists(_ eq h.linkage), s"expected the injected LinkageError, got $caught")
    assertEquals(h.kills.get, 1, "the real kill ran once before the LinkageError")
    val suppressed = h.linkage.getSuppressed.toVector
    assertEquals(suppressed.size, 2, s"suppressed: $suppressed")
    assert(suppressed(0) eq h.injected, "suppressed[0] is the original failure")
    assert(suppressed(1).isInstanceOf[TerminationUnconfirmed], s"suppressed[1]: ${suppressed(1)}")
    val tu = suppressed(1).asInstanceOf[TerminationUnconfirmed]
    assertEquals(tu.evidence.terminationConfirmed, false)
    assertEquals(tu.evidence.stopped, Some(J01))
    assert(tu.getCause eq h.injected, "the TerminationUnconfirmed's cause is the original")
    assert(gate.busy, "the permit stays taken while in doubt")
    assert(gate.quarantine.reason.isDefined, "the test gate is quarantined")
    val out2 = HtSupport.newTempDir("ht-out-status-l2-")
    val (req2, _) = request(out2, HtSupport.RunC, HtSupport.RunD, false, 1)
    intercept[PipelineQuarantined](LocalPipeline.runIn(req2, gate))
    assertEquals(HtSupport.allFiles(out2), Vector.empty, "a refused run writes nothing")
    assertEquals(LocalPipeline.quarantined, None, "the process gate is untouched")
    // the job was really killed: its threads end; an empty scan must still release nothing
    assertEquals(BoundedSuite.awaitNoRunnerThreads(10.seconds), Vector.empty)
    assert(gate.busy, "an empty thread scan released the in-doubt gate")
    assert(gate.quarantine.reason.isDefined, "the quarantine stays tripped")
