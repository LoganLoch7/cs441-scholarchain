package scholarchain.hadoop.pipeline

import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.duration.{Deadline, FiniteDuration, SECONDS}
import scala.jdk.CollectionConverters.*
import scala.util.Try

import org.apache.hadoop.mapreduce.Job

/** Cooperative cancellation of a pipeline run. Any thread may cancel; the first reason wins. */
final class CancellationToken:
  private val why = new AtomicReference[String](null)

  def cancel(reason: String): Unit = { why.compareAndSet(null, reason); () }

  def reason: Option[String] = Option(why.get)

  def isCancelled: Boolean = why.get != null

/** The run-level stop conditions of one [[LocalPipeline]] execution (both runs of a request).
  *
  *   - `deadline`: no job is started once it has passed, and the active job is killed when it
  *     passes;
  *   - `token`: the same for an explicit cancellation;
  *   - `terminationWait`: after a kill, how long the pipeline waits for the job to report
  *     completion AND for every LocalJobRunner thread to end ([[Termination]]);
  *   - `pollMillis`: the monitoring interval;
  *   - `beforeSubmit`: a TEST HOOK, called with each configured job just before it is submitted.
  *     Only code in package `scholarchain.hadoop.pipeline` can set or read it (`withBeforeSubmit`):
  *     the constructor, the synthesized `apply` and `copy` are package-private, and the public
  *     `RunControl.apply` always installs `NoHook`. The deadline tests use it to substitute a
  *     mapper that blocks until it is killed.
  */
final case class RunControl private[pipeline] (
    deadline: Option[Deadline],
    token: CancellationToken,
    terminationWait: FiniteDuration,
    pollMillis: Long,
    private[pipeline] val beforeSubmit: (PipelineJob, Job) => Unit,
    private[pipeline] val wrapJob: (PipelineJob, JobHandle) => JobHandle
):
  /** This control with a test hook (package-private: production callers cannot set it). */
  private[pipeline] def withBeforeSubmit(hook: (PipelineJob, Job) => Unit): RunControl =
    copy(beforeSubmit = hook)

  /** This control with a TEST seam wrapping each submitted job's operations (fault injection;
    * package-private, inert unless set).
    */
  private[pipeline] def withJobWrapper(wrap: (PipelineJob, JobHandle) => JobHandle): RunControl =
    copy(wrapJob = wrap)

  /** The first applicable stop condition: cancellation, then the run deadline. */
  def stopCause: Option[(StopCause, String)] =
    token.reason
      .map(r => StopCause.Cancelled -> s"cancelled: $r")
      .orElse(deadline.filter(_.isOverdue()).map(_ => StopCause.Deadline -> "run deadline passed"))

  def problems: Vector[String] =
    Vector(
      Option.when(terminationWait.toMillis <= 0)("terminationWait must be positive"),
      Option.when(pollMillis < 1)("pollMillis must be >= 1")
    ).flatten

object RunControl:
  val NoHook: (PipelineJob, Job) => Unit = (_, _) => ()
  val NoWrap: (PipelineJob, JobHandle) => JobHandle = (_, h) => h

  /** The public constructor: never a test hook or seam. */
  def apply(
      deadline: Option[Deadline] = None,
      token: CancellationToken = new CancellationToken,
      terminationWait: FiniteDuration = FiniteDuration(60, SECONDS),
      pollMillis: Long = 100L
  ): RunControl = new RunControl(deadline, token, terminationWait, pollMillis, NoHook, NoWrap)

/** The operations LocalPipeline performs on a job from submission on. Production uses
  * [[HadoopJobHandle]]; tests wrap it (`RunControl.withJobWrapper`) to inject faults.
  */
trait JobHandle:
  def submit(): Unit
  def isComplete: Boolean
  def isSuccessful: Boolean
  def counters: org.apache.hadoop.mapreduce.Counters
  def failureInfo: String
  def kill(): Unit

/** The real job. */
final class HadoopJobHandle(val job: Job) extends JobHandle:
  def submit(): Unit = job.submit()
  def isComplete: Boolean = job.isComplete
  def isSuccessful: Boolean = job.isSuccessful
  def counters: org.apache.hadoop.mapreduce.Counters = job.getCounters
  def failureInfo: String = String.valueOf(job.getStatus.getFailureInfo)
  def kill(): Unit = job.killJob()

enum StopCause:
  /** The run deadline of [[RunControl]] passed. */
  case Deadline

  /** The [[CancellationToken]] was cancelled. */
  case Cancelled

  /** The per-job bound `limits.jobTimeoutSeconds` passed. */
  case JobTimeout

  /** The job completed unsuccessfully (failed or killed by LocalJobRunner). */
  case JobUnsuccessful

  /** An exception after submission began: submit, monitoring, status or counter retrieval, output
    * inspection, or any later step of the run.
    */
  case Error

/** What a stopped run did and how it ended, for the caller to inspect.
  *
  *   - `plan`: every job the request would run, in order;
  *   - `launched`: the jobs submitted (submission attempted), in order;
  *   - `completed`: the launched jobs that finished successfully;
  *   - `stopped`: the job that was active when the stop was detected (None: the stop was detected
  *     between jobs, and nothing was running);
  *   - `notStarted`: `plan` minus `launched`; none of them was configured or submitted;
  *   - `killRequested`: `Job.killJob()` returned normally for `stopped` (`killError` otherwise; no
  *     kill is attempted when the job already reported completion);
  *   - `jobReportedComplete`: the last `Job.isComplete` of `stopped` that RETURNED during the
  *     cleanup (None: no job, or every call threw: completion unknown);
  *   - `liveRunnerThreads`: the LocalJobRunner threads still alive at the end of the wait;
  *   - `terminationConfirmed`: within `terminationWait`, an `isComplete` call of the stopped job
  *     returned true AND, at that poll or later, no LocalJobRunner thread was alive (without a
  *     stopped job: no thread alive). Unknown completion is never confirmed;
  *   - `originalFailure`: the failure that started the cleanup (JobUnsuccessful, Error);
  *   - `cleanupErrors`: exceptions raised by the cleanup itself (kill, completion checks, thread
  *     inspection), also attached as suppressed exceptions to the thrown one;
  *   - `stopDetectedNanos` / `terminationConfirmedNanos`: `System.nanoTime` of the detection and of
  *     the confirmation (None when unconfirmed).
  */
final case class StopEvidence(
    cause: StopCause,
    detail: String,
    plan: Vector[PipelineJob],
    launched: Vector[PipelineJob],
    completed: Vector[PipelineJob],
    stopped: Option[PipelineJob],
    notStarted: Vector[PipelineJob],
    killRequested: Boolean,
    killError: Option[String],
    jobReportedComplete: Option[Boolean],
    liveRunnerThreads: Vector[String],
    terminationConfirmed: Boolean,
    stopDetectedNanos: Long,
    terminationConfirmedNanos: Option[Long],
    originalFailure: Option[Throwable] = None,
    cleanupErrors: Vector[String] = Vector.empty
):
  def summary: String =
    val names = (js: Vector[PipelineJob]) => js.map(_.dirName).mkString("[", ", ", "]")
    s"$cause ($detail); stopped=${stopped.fold("none")(_.dirName)}; " +
      s"completed=${names(completed)}; notStarted=${names(notStarted)}; " +
      s"terminationConfirmed=$terminationConfirmed; live=${liveRunnerThreads.mkString("[", ", ", "]")}"

/** A run stopped by its [[RunControl]] or the per-job timeout. */
sealed abstract class PipelineStopped(val evidence: StopEvidence, prefix: String)
    extends RuntimeException(s"$prefix: ${evidence.summary}")

/** The run deadline passed; termination of the active job (if any) was confirmed. */
final class DeadlineExceeded(evidence: StopEvidence)
    extends PipelineStopped(evidence, "pipeline deadline exceeded")

/** The run was cancelled; termination of the active job (if any) was confirmed. */
final class PipelineCancelled(evidence: StopEvidence)
    extends PipelineStopped(evidence, "pipeline cancelled")

/** An exception after submission began (StopCause.Error); termination was confirmed. The original
  * exception is the cause (and `evidence.originalFailure`).
  */
final class PipelineAborted(evidence: StopEvidence)
    extends PipelineStopped(evidence, "pipeline aborted after an error")

/** A stop (any cause) whose termination could NOT be confirmed within `terminationWait`. The run
  * gate is quarantined and keeps its permit: every later run on it refuses immediately. The
  * original failure, if any, is the cause.
  */
final class TerminationUnconfirmed(evidence: StopEvidence)
    extends PipelineStopped(evidence, "termination unconfirmed; LocalPipeline quarantined")

/** One-run-at-a-time gate: a quarantine plus a NON-reentrant permit. A run takes the permit and
  * gives it back only if the quarantine is not tripped, i.e. only after every job it started was
  * confirmed terminated. The process uses one gate; tests use their own.
  */
final class RunGate(val quarantine: Quarantine = new Quarantine):
  private val permit = new java.util.concurrent.Semaphore(1)
  private[pipeline] def tryEnter(): Boolean = permit.tryAcquire()
  private[pipeline] def leave(): Unit = permit.release()

  /** True while a run holds the permit, or forever after unconfirmed termination. */
  def busy: Boolean = permit.availablePermits() == 0

/** A run refused because earlier work in this JVM could not be confirmed terminated. */
final class PipelineQuarantined(val reason: String)
    extends RuntimeException(s"LocalPipeline refuses to run: $reason")

/** A fail-closed latch: once tripped it stays tripped for the life of the instance. The process
  * uses one instance ([[LocalPipeline.quarantined]]); tests use their own.
  */
final class Quarantine:
  private val why = new AtomicReference[String](null)

  def trip(reason: String): Unit = { why.compareAndSet(null, reason); () }

  def reason: Option[String] = Option(why.get)

  def check(): Unit = reason.foreach(r => throw PipelineQuarantined(r))

/** Observing the end of LocalJobRunner work.
  *
  * Thread evidence is NECESSARY, never sufficient on its own. Bytecode of `LocalJobRunner$Job`
  * (3.4.2): the constructor, called from `submitJob`, calls `start()`, and tasks are submitted to
  * the executors only in `runTasks`, called from the job thread's `run`; so once a job has been
  * observed complete, no live job or task thread means no task can start later. A throwing
  * `submit`, a throwing or interrupted `isComplete` and an empty thread scan do not establish that
  * the job was never submitted or has ended: LocalPipeline confirms the termination of a job whose
  * submission may have begun only after an `isComplete` call returned true AND no thread is alive
  * (decision rule in `LocalPipeline.Ctx.abort` and JOBS.md).
  *
  * Verified against the hadoop-client-api 3.4.2 class files: each job runs in a
  * `org.apache.hadoop.mapred.LocalJobRunner$Job` thread; map tasks run in an executor whose threads
  * are named `LocalJobRunner Map Task Executor #N`; reduce tasks run in an UNNAMED fixed pool (its
  * threads are recognised by their `LocalJobRunner$Job$ReduceTaskRunnable` frames). On `killJob`,
  * the job thread is interrupted and calls `shutdownNow` on the executor, which only interrupts the
  * task threads: a task that ignores the interrupt keeps running after the job reports completion.
  * Termination is therefore confirmed only when the job reports completion AND no such thread is
  * alive. One pipeline runs at a time per JVM ([[LocalPipeline]] run lock), so every such thread
  * belongs to the run being stopped or to earlier, already quarantined work.
  */
object Termination:
  val MapExecutorPrefix = "LocalJobRunner Map Task Executor"
  val JobThreadClass = "org.apache.hadoop.mapred.LocalJobRunner$Job"
  val RunnerFramePrefix = "org.apache.hadoop.mapred.LocalJobRunner"

  /** The live LocalJobRunner threads other than the calling thread, as `name (state)`, sorted. */
  def localRunnerThreads(): Vector[String] =
    val me = Thread.currentThread
    Thread.getAllStackTraces.asScala.toVector.collect {
      case (t, frames) if t != me && t.isAlive && isRunner(t, frames) =>
        s"${t.getName} (${t.getState})"
    }.sorted

  private def isRunner(t: Thread, frames: Array[StackTraceElement]): Boolean =
    t.getName.startsWith(MapExecutorPrefix) || t.getClass.getName == JobThreadClass ||
      frames.exists(_.getClassName.startsWith(RunnerFramePrefix))

  final case class Observation(
      complete: Boolean,
      live: Vector[String],
      confirmedAtNanos: Option[Long]
  ):
    def confirmed: Boolean = confirmedAtNanos.isDefined

  /** Polls until `isComplete()` is true and `live()` is empty, for at most `wait`. A throwing
    * `isComplete` counts as not complete; an interrupt ends the wait (unconfirmed unless already
    * confirmed) and is re-asserted on the calling thread.
    */
  def await(
      isComplete: () => Boolean,
      live: () => Vector[String],
      wait: FiniteDuration,
      pollMillis: Long
  ): Observation =
    val end = System.nanoTime() + wait.toNanos
    def complete = Try(isComplete()).getOrElse(false)
    var c = complete
    var l = live()
    var interrupted = false
    while !(c && l.isEmpty) && !interrupted && System.nanoTime() < end do
      try Thread.sleep(pollMillis)
      catch case _: InterruptedException => interrupted = true
      c = complete
      l = live()
    if interrupted then Thread.currentThread.interrupt()
    Observation(c, l, Option.when(c && l.isEmpty)(System.nanoTime()))
