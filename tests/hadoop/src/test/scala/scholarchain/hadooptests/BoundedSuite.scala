package scholarchain.hadooptests

import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.duration.*

import scholarchain.hadoop.pipeline.{LocalPipeline, RunControl, Termination}

// Integration suites (LocalJobRunner): every test is bounded by 5 minutes (human ruling), and its
// work is confirmed terminated before the test returns. Proof never rests on a daemon thread or
// a failed Future; the test thread itself waits for the worker to END and for every
// LocalJobRunner thread to be gone (pipeline.Termination).
//
// Time budget of one test (from its start):
//   - every pipeline run made through HtSupport carries a RunControl with a run deadline at
//     RunBudget (3 min 15 s) and a 30 s termination wait, so a run that hits its deadline has
//     confirmed its own termination by about 3 min 45 s;
//   - at CancelAt (4 min) the test thread cancels the run token and waits up to CleanupWait
//     (45 s) for the worker thread to end, then up to PostWait (5 s) for runner threads to go;
//   - worst case about 4 min 50 s plus StartWait (5 s): within the 5-minute bound.
// If the worker does not end, or runner threads stay alive, the suite fails closed: this and
// every later test of the suite fail immediately, and the JVM's LocalPipeline is quarantined, so
// no later suite starts a pipeline run either.
object BoundedSuite:
  val TestBound: FiniteDuration = 5.minutes
  val StartWait: FiniteDuration = 5.seconds
  val CancelAt: FiniteDuration = 4.minutes
  val CleanupWait: FiniteDuration = 45.seconds
  val PostWait: FiniteDuration = 5.seconds
  val TerminationWait: FiniteDuration = 30.seconds
  val RunBudget: FiniteDuration = CancelAt - TerminationWait - 15.seconds

  // Polls until no LocalJobRunner thread is alive or `wait` passes; the threads still alive.
  def awaitNoRunnerThreads(wait: FiniteDuration): Vector[String] =
    val end = System.nanoTime() + wait.toNanos
    var live = Termination.localRunnerThreads()
    while live.nonEmpty && System.nanoTime() < end do
      Thread.sleep(50)
      live = Termination.localRunnerThreads()
    live

trait BoundedSuite extends munit.FunSuite:
  import BoundedSuite.*

  @volatile private var failClosed: Option[String] = None
  @volatile private var startNanos: Long = 0L

  // System.nanoTime at the start of the current test body (after the start checks).
  protected def currentTestStartNanos: Long = startNanos

  private def quarantineAndFail(reason: String)(using munit.Location): Nothing =
    failClosed = Some(reason)
    LocalPipeline.quarantine(s"hadooptests.BoundedSuite: $reason")
    fail(s"fail-closed: $reason")

  def bounded(name: String)(body: => Any)(using munit.Location): Unit =
    test(name) {
      failClosed.orElse(LocalPipeline.quarantined).foreach(r => fail(s"fail-closed earlier: $r"))
      val leftover = awaitNoRunnerThreads(StartWait)
      if leftover.nonEmpty then quarantineAndFail(s"runner threads alive at test start: $leftover")
      startNanos = System.nanoTime()
      val control = RunControl(
        deadline = Some(Deadline.now + RunBudget),
        terminationWait = TerminationWait
      )
      val outcome = new AtomicReference[Either[Throwable, Unit]](null)
      val task: Runnable = () =>
        val r: Either[Throwable, Unit] =
          try
            HtSupport.withControl(control)(body)
            Right(())
          catch case t: Throwable => Left(t)
        outcome.set(r)
      val worker = new Thread(task, s"bounded-test-${getClass.getSimpleName}")
      worker.start()
      worker.join(CancelAt.toMillis)
      val timedOut = worker.isAlive
      if timedOut then
        control.token.cancel(s"test bound reached: $name")
        worker.join(CleanupWait.toMillis)
      if worker.isAlive then quarantineAndFail(s"worker of '$name' did not end after cancel")
      val live = awaitNoRunnerThreads(PostWait)
      if live.nonEmpty then quarantineAndFail(s"runner threads alive after '$name': $live")
      if timedOut then fail(s"'$name' exceeded ${CancelAt.toSeconds} s; cancelled and cleaned up")
      val result = Option(outcome.get).getOrElse(fail("the worker ended without an outcome"))
      result.left.foreach(t => throw t)
    }
