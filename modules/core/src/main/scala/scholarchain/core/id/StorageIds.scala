package scholarchain.core.id

import java.util.UUID

import scholarchain.core.json.ScholarJson

/** Query-session identifier: `ses-<lowercase UUID version 4>`. A random v4 UUID is used for the
  * same reason as [[RunId]]: it is timestamp-independent, carries no user or content information
  * and is never reused. Derivation: `"ses-" + UUID.randomUUID()` (SecureRandom-backed), chosen once
  * when a session is created.
  */
opaque type SessionId = String

object SessionId:
  private val Pattern =
    "ses-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}".r

  def parse(s: String): Either[String, SessionId] =
    if Pattern.matches(s) then Right(s) else Left("SessionId is not ses-<lowercase UUIDv4>")

  def fromUuid(uuid: UUID): Either[String, SessionId] = parse("ses-" + uuid.toString)

  def fresh(): SessionId =
    fromUuid(UUID.randomUUID()).fold(e => throw IllegalStateException(e), identity)

  extension (id: SessionId) def value: String = id

  given ScholarJson.ReadWriter[SessionId] =
    ScholarJson.validatedString[SessionId]("SessionId", r => r, parse)
