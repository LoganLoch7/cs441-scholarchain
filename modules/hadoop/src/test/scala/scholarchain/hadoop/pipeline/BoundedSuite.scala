package scholarchain.hadoop.pipeline

import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.{Await, Future}
import scala.concurrent.duration.*
import scala.util.Try

/** Base of the LocalJobRunner integration suites: a per-test bound that STOPS the work.
  *
  *   - Every test body runs on its own worker thread. The pipeline runs it starts (through
  *     [[PipelineFixtures.run]]) carry a [[RunControl]] whose deadline is `testBound - cleanupWait -
  *     DeadlineMargin` from the test start, so a slow pipeline is stopped by LocalPipeline itself:
  *     it kills the active job, confirms termination and starts no further job.
  *   - If the body is still running at `testBound - cleanupWait`, the control's token is cancelled
  *     and the worker is awaited for at most `cleanupWait`. The test fails either way; it returns
  *     only after the worker has ended.
  *   - If the worker does not end, the suite fails closed (every later test fails immediately) and
  *     the JVM's LocalPipeline is quarantined, so no later test runs alongside abandoned work.
  *   - A TerminationUnconfirmed raised by a pipeline already quarantines the JVM; later tests of
  *     any suite then fail at their start.
  */
abstract class BoundedSuite extends munit.FunSuite:
  def testBound: FiniteDuration = 5.minutes
  def cleanupWait: FiniteDuration = 60.seconds

  /** Synchronous bodies are bounded by the transform below; this is a backstop only. */
  override val munitTimeout: Duration = testBound + 1.minute

  @volatile private var abandoned: Option[String] = None

  private def bounded(t: Test): Test =
    t.withBody { () =>
      abandoned.foreach(r => fail(s"suite failed closed: $r"))
      LocalPipeline.quarantined.foreach(r => fail(s"LocalPipeline quarantined in this JVM: $r"))
      val budget = testBound - cleanupWait
      val control = RunControl(
        deadline = Some(Deadline.now + (budget - BoundedSuite.DeadlineMargin)),
        terminationWait = BoundedSuite.TerminationWait
      )
      val outcome = new AtomicReference[Try[Any]](null)
      val worker = new Thread(
        () =>
          // munit's body runs a synchronous test here and returns a completed Future; an
          // asynchronous one is awaited within the budget
          outcome.set(
            Try(
              Await.result(PipelineFixtures.currentControl.withValue(control)(t.body()), budget)
            )
          ),
        s"bounded-test-${getClass.getSimpleName}"
      )
      worker.setDaemon(true)
      worker.start()
      worker.join(budget.toMillis)
      if worker.isAlive then
        control.token.cancel(s"test '${t.name}' exceeded $budget")
        worker.join(cleanupWait.toMillis)
        if worker.isAlive then
          val r = s"test '${t.name}' did not end within $cleanupWait after cancellation"
          abandoned = Some(r)
          LocalPipeline.quarantine(r)
          fail(r)
        val cause = Option(outcome.get).flatMap(_.failed.toOption)
        fail(s"test '${t.name}' exceeded $budget; cancelled and ended", cause.orNull)
      // Try does not catch fatal errors (or InterruptedException): then there is no outcome
      Future.fromTry(
        Option(outcome.get).getOrElse(
          scala.util.Failure(IllegalStateException(s"test '${t.name}' ended without an outcome"))
        )
      )
    }

  override def munitTestTransforms: List[TestTransform] =
    super.munitTestTransforms :+ new TestTransform("bounded-and-stopped", bounded)

object BoundedSuite:
  /** Time between the pipeline deadline and the cancellation point, for the bounded kill wait. */
  val DeadlineMargin: FiniteDuration = 15.seconds
  val TerminationWait: FiniteDuration = 30.seconds
