package scholarchain.core.id

import java.util.UUID

import scholarchain.core.json.ScholarJson

/** Run identifier: `run-<lowercase UUID version 4>` (README:1095: timestamp-independent, stored
  * with an immutable run manifest).
  *
  * A random v4 UUID is chosen over a manifest content hash because the manifest contains the run ID
  * (a content hash would be circular) and because two legitimate runs with identical inputs and
  * configuration must still be distinguishable. Time-based UUID versions (1, 6, 7) are rejected.
  * Consequence: comparisons of "equivalent logical output" across runs (README:1195) must ignore
  * `provenance.runId`.
  */
opaque type RunId = String

object RunId:
  private val Pattern =
    "run-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}".r

  def parse(s: String): Either[String, RunId] =
    if Pattern.matches(s) then Right(s)
    else Left(s"'$s' is not run-<lowercase UUIDv4>")

  def fromUuid(uuid: UUID): Either[String, RunId] = parse("run-" + uuid.toString)

  /** A fresh run ID from `UUID.randomUUID` (a SecureRandom-backed version 4 UUID). Called once per
    * run, by the stage driver that writes the run manifest.
    */
  def fresh(): RunId =
    fromUuid(UUID.randomUUID()) match
      case Right(id) => id
      case Left(err) => throw IllegalStateException(err)

  extension (id: RunId) def value: String = id

  given ScholarJson.ReadWriter[RunId] =
    ScholarJson.validatedString[RunId]("RunId", r => r, parse)
