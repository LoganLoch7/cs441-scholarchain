package scholarchain.hadoop.pipeline.hadooptests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration.*

import org.apache.hadoop.mapreduce.{Job, Mapper}

import scholarchain.hadoop.pipeline.{DblpXmlSeed, DeadlineExceeded, OutputLayout, PipelineJob}
import scholarchain.hadoop.pipeline.{RunControl, StopCause, StopEvidence, Termination}
import scholarchain.hadooptests.{BoundedSuite, HtSupport, Synth}

// test-engineer's own slow mapper (independent of hadoop-engineer's test mappers): its setup
// blocks until the task thread is interrupted, which is what Job.killJob does to a local task.
object BlockUntilKilledMapper:
  val setups = new AtomicInteger(0)
  val interrupted = new AtomicInteger(0)

class BlockUntilKilledMapper extends Mapper[AnyRef, AnyRef, AnyRef, AnyRef]:
  override def setup(context: Mapper[AnyRef, AnyRef, AnyRef, AnyRef]#Context): Unit =
    BlockUntilKilledMapper.setups.incrementAndGet()
    try while true do Thread.sleep(50)
    catch
      case e: InterruptedException =>
        BlockUntilKilledMapper.interrupted.incrementAndGet()
        throw e

// A short deterministic run-deadline test (SYNTHETIC input). This suite lives in package
// scholarchain.hadoop.pipeline.hadooptests only because RunControl.withBeforeSubmit is
// package-private to scholarchain.hadoop.pipeline (orchestrator instruction).
//   - J01 (the first job) gets BlockUntilKilledMapper, so it is certainly active when the 10 s
//     run deadline passes; nothing else can complete in between.
//   - Expected plan, hand-derived from the JOBS.md job graph for an XML seed without sources:
//     J01 dblp-xml-extract, J07 publication-team, J08 coauthor-pair-expansion, J03
//     exact-identifier, J04 candidate-signature, J05 blocking-level-1..3, J06 candidate-join,
//     J06b member-coverage. Only J01 is launched; the other nine are never started.
//   - The second test checks that it starts strictly after the confirmed termination of the
//     first one, with no LocalJobRunner thread alive.
class IndependentDeadlineSuite extends BoundedSuite:

  private val J01 = PipelineJob.DblpXmlExtract

  private val HandPlan: Vector[PipelineJob] = Vector(
    PipelineJob.DblpXmlExtract,
    PipelineJob.PublicationTeam,
    PipelineJob.CoauthorPairExpansion,
    PipelineJob.ExactIdentifier,
    PipelineJob.CandidateSignature,
    PipelineJob.BlockingLevel1,
    PipelineJob.BlockingLevel2,
    PipelineJob.BlockingLevel3,
    PipelineJob.CandidateJoin,
    PipelineJob.MemberCoverage
  )

  @volatile private var evidence: Option[StopEvidence] = None

  private def slowJ01(pj: PipelineJob, job: Job): Unit =
    if pj == J01 then job.setMapperClass(classOf[BlockUntilKilledMapper])

  bounded("run deadline: active job killed, termination confirmed, nothing later started"):
    val doc = Vector(
      Synth.prolog("UTF-8"),
      "\n",
      Synth.article("dl/1", Seq("Ann Lee"), "Deadline Probe.", "2020"),
      "\n",
      Synth.Epilog
    ).mkString.getBytes(UTF_8)
    val in = HtSupport.writeInput("deadline.xml", doc, None)
    val out = HtSupport.newTempDir("ht-out-deadline-")
    val s = HtSupport.settings(100, 500, HtSupport.limits(8192, 1, None))
    val seed = DblpXmlSeed(in.root, in.file, "dblp-synthetic-deadline", 2026, UTF_8, None)
    val control = RunControl(
      deadline = Some(Deadline.now + 10.seconds),
      token = HtSupport.currentControl.token,
      terminationWait = 30.seconds
    ).withBeforeSubmit(slowJ01)
    val t0 = System.nanoTime()
    val e = intercept[DeadlineExceeded](
      HtSupport.runFull(s, seed, None, out, HtSupport.RunA, HtSupport.RunB, control)
    )
    val elapsed = (System.nanoTime() - t0) / 1e9
    val ev = e.evidence
    evidence = Some(ev)
    assertEquals(ev.cause, StopCause.Deadline)
    assertEquals(ev.plan, HandPlan)
    assertEquals(ev.launched, Vector(J01))
    assertEquals(ev.completed, Vector.empty)
    assertEquals(ev.stopped, Some(J01))
    assertEquals(ev.notStarted, HandPlan.drop(1))
    assert(ev.killRequested, s"kill not requested: ${ev.killError}")
    assertEquals(ev.jobReportedComplete, Some(true))
    assert(ev.terminationConfirmed, ev.summary)
    assertEquals(ev.liveRunnerThreads, Vector.empty)
    assert(ev.terminationConfirmedNanos.exists(_ >= ev.stopDetectedNanos))
    assertEquals(Termination.localRunnerThreads(), Vector.empty)
    assert(BlockUntilKilledMapper.setups.get >= 1, "the slow mapper never ran")
    assertEquals(BlockUntilKilledMapper.interrupted.get, BlockUntilKilledMapper.setups.get)
    assert(elapsed < 60.0, s"the stopped run took $elapsed s")
    val ingest = OutputLayout(out, "dblp-synthetic-deadline", HtSupport.RunA)
    val derived = OutputLayout(out, "dblp-synthetic-deadline", HtSupport.RunB)
    assert(Files.isRegularFile(ingest.manifestFile), "the ingestion run had started")
    HandPlan.drop(1).foreach { j =>
      assert(!Files.exists(ingest.jobDir(j)), s"${j.dirName} has a job directory")
    }
    assert(!Files.exists(ingest.reportFile), "a stopped run writes no run report")
    assert(!Files.exists(derived.runRoot), "the derived run must never start")

  bounded("the next test starts after confirmed termination, with no runner thread alive"):
    val start = currentTestStartNanos
    assertEquals(Termination.localRunnerThreads(), Vector.empty)
    val confirmed = evidence.flatMap(_.terminationConfirmedNanos)
    assert(confirmed.isDefined, "the deadline test recorded no confirmed termination")
    assert(start > confirmed.get, s"overlap: start $start <= confirmed ${confirmed.get}")
