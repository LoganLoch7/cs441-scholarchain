package scholarchain.hadoop.pipeline

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

import org.apache.hadoop.mapreduce.{Job, Mapper}

/** Test-only mappers for the deadline tests, substituted through `RunControl.withBeforeSubmit`.
  * They read nothing and write nothing. Suites run one at a time in one forked JVM, so the shared
  * state below is reset by each test before use.
  */
object StopTestMappers:
  @volatile var started: CountDownLatch = new CountDownLatch(1)
  val release = new AtomicBoolean(false)

  def reset(): Unit =
    started = new CountDownLatch(1)
    release.set(false)

  /** A hook replacing the mapper of `target` (and of no other job). */
  def substitute(
      target: PipelineJob,
      mapper: Class[? <: Mapper[?, ?, ?, ?]]
  ): (PipelineJob, Job) => Unit =
    (pj, job) => if pj == target then job.setMapperClass(mapper)

/** Fails its task at once: an ordinary unsuccessful job. */
class ThrowingMapper extends Mapper[Object, Object, Object, Object]:
  override def run(context: Mapper[Object, Object, Object, Object]#Context): Unit =
    throw IllegalStateException("test: mapper failure")

/** Faults a [[FaultyHandle]] injects; counts are consumed once each. */
final class Faults(
    val submitThrowsBefore: Boolean = false,
    val submitThrowsAfter: Boolean = false,
    completeThrows: Int = 0,
    val countersThrow: Boolean = false,
    val killThrowsWithoutKilling: Boolean = false,
    val killThrowsAfterKilling: Boolean = false,
    val killInterrupts: Boolean = false,
    val killFatalAfterKilling: Boolean = false,
    val onKill: () => Unit = () => (),
    /** Fire the submit-after / isComplete faults only once a substituted mapper has signalled that
      * it is running (deterministic: the fault hits a job with a live task).
      */
    val afterMapperStart: Boolean = false
):
  /** Whether the gated faults may fire now (waits up to 120 s for the mapper when `wait`). */
  def armed(wait: Boolean): Boolean =
    !afterMapperStart ||
      (if wait then StopTestMappers.started.await(120, java.util.concurrent.TimeUnit.SECONDS)
       else StopTestMappers.started.getCount == 0)
  @volatile var firedWithMapperRunning: Option[Boolean] = None
  val completeFailures = new java.util.concurrent.atomic.AtomicInteger(completeThrows)
  val real = new java.util.concurrent.atomic.AtomicReference[JobHandle](null)

/** A job handle that injects `faults` around the real one (for one target job). */
final class FaultyHandle(real: JobHandle, f: Faults) extends JobHandle:
  f.real.set(real)
  def submit(): Unit =
    if f.submitThrowsBefore then throw java.io.IOException("test: submit refused")
    real.submit()
    if f.submitThrowsAfter then
      f.firedWithMapperRunning = Some(f.armed(wait = true))
      throw java.io.IOException("test: submit failed after start")
  def isComplete: Boolean =
    if f.completeFailures.get > 0 && f.armed(wait = false) then
      f.completeFailures.decrementAndGet()
      f.firedWithMapperRunning = Some(StopTestMappers.started.getCount == 0)
      throw java.io.IOException("test: status unavailable")
    real.isComplete
  def isSuccessful: Boolean = real.isSuccessful
  def counters: org.apache.hadoop.mapreduce.Counters =
    if f.countersThrow then throw java.io.IOException("test: counters unavailable")
    real.counters
  def failureInfo: String = real.failureInfo
  def kill(): Unit =
    f.onKill()
    if f.killThrowsWithoutKilling then throw java.io.IOException("test: kill refused")
    real.kill()
    if f.killInterrupts then throw InterruptedException("test: interrupted during kill")
    if f.killFatalAfterKilling then throw LinkageError("test: fatal error during cleanup")
    if f.killThrowsAfterKilling then throw java.io.IOException("test: kill reported failure")

object FaultyHandle:
  def wrap(target: PipelineJob, f: Faults): (PipelineJob, JobHandle) => JobHandle =
    (pj, h) => if pj == target then FaultyHandle(h, f) else h

/** Blocks until its task thread is interrupted (LocalJobRunner's kill path), then ends. */
class BlockUntilKilledMapper extends Mapper[Object, Object, Object, Object]:
  override def run(context: Mapper[Object, Object, Object, Object]#Context): Unit =
    StopTestMappers.started.countDown()
    while true do Thread.sleep(50) // InterruptedException ends the task

/** Ignores interrupts and blocks until the test sets `release`: a task the kill cannot stop. */
class IgnoreInterruptMapper extends Mapper[Object, Object, Object, Object]:
  override def run(context: Mapper[Object, Object, Object, Object]#Context): Unit =
    StopTestMappers.started.countDown()
    while !StopTestMappers.release.get do
      try Thread.sleep(50)
      catch case _: InterruptedException => ()
