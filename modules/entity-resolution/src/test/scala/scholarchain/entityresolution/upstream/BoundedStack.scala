package scholarchain.entityresolution.upstream

import java.util.concurrent.atomic.AtomicReference

/** Runs test code on a fresh thread with a fixed stack size, so a stack-safety test does not depend
  * on the (uncontrolled) stack of the test runner's thread (tests only).
  */
object BoundedStack:
  val OneMiB: Long = 1L << 20

  /** Runs `body` on a fresh thread with the given stack size; a Throwable is returned as Left. */
  def onThread[A](stackBytes: Long)(body: => A): Either[Throwable, A] =
    val out = new AtomicReference[Either[Throwable, A]](Left(new IllegalStateException("not run")))
    val run: Runnable = () =>
      try out.set(Right(body))
      catch case e: Throwable => out.set(Left(e))
    val t = new Thread(null, run, "bounded-stack-test", stackBytes)
    t.start()
    t.join()
    out.get
