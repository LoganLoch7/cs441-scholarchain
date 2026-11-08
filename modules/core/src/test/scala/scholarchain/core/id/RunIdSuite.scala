package scholarchain.core.id

import java.util.UUID

class RunIdSuite extends munit.FunSuite:

  test("fresh run IDs are run-<UUIDv4>, distinct, and parse back"):
    val ids = Vector.fill(50)(RunId.fresh())
    assertEquals(ids.distinct.size, 50)
    ids.foreach { id =>
      assert(id.value.startsWith("run-"))
      assertEquals(UUID.fromString(id.value.drop(4)).version(), 4)
      assertEquals(RunId.parse(id.value), Right(id))
    }

  test("time-based UUID versions are rejected, so a run ID never encodes a timestamp"):
    // version 1 and version 7 layouts (time-based); the version nibble is the 13th hex digit
    assert(RunId.parse("run-3f1c2a4e-8b7d-1c6a-9e5f-0123456789ab").isLeft)
    assert(RunId.parse("run-3f1c2a4e-8b7d-7c6a-9e5f-0123456789ab").isLeft)
    assert(RunId.fromUuid(UUID.fromString("3f1c2a4e-8b7d-1c6a-9e5f-0123456789ab")).isLeft)

  test("malformed run IDs are rejected"):
    assert(RunId.parse("run-3F1C2A4E-8B7D-4C6A-9E5F-0123456789AB").isLeft, "uppercase")
    assert(RunId.parse("3f1c2a4e-8b7d-4c6a-9e5f-0123456789ab").isLeft, "missing prefix")
    assert(RunId.parse("run-20261107T120000Z-1a2b3c4d").isLeft, "timestamp form")
    assert(RunId.parse("run-3f1c2a4e-8b7d-4c6a-7e5f-0123456789ab").isLeft, "bad variant")
    assert(RunId.parse("run-3f1c2a4e-8b7d-4c6a-9e5f-0123456789ab").isRight)
