package scholarchain.core.aws

import java.time.Instant

/** The time source of signing and credential expiry; tests use [[Clock.fixed]] or a stepping fake.
  */
trait Clock:
  def now(): Instant

object Clock:
  val system: Clock = () => Instant.now()

  def fixed(at: Instant): Clock = () => at
