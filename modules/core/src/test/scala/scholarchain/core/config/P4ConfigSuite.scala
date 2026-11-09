package scholarchain.core.config

import scala.io.Source

import scholarchain.core.blocking.Blocking
import scholarchain.core.model.PairRules

/** Phase 4 configuration contract (D-g and scholarchain.blocking): explicit, positive, no default.
  */
class P4ConfigSuite extends munit.FunSuite:

  private val base =
    val src = Source.fromResource("config/base-fixture.conf")(using scala.io.Codec.UTF8)
    try "base-fixture.conf" -> src.mkString
    finally src.close()

  private def envFile(body: String) =
    "env-fixture.conf" -> s"scholarchain { configVersion = 1\n$body\n}"

  private def load(body: Option[String] = None, withBase: Boolean = true) =
    ConfigLoader.load(
      ConfigLoader.Sources(
        environmentFile = body.map(envFile),
        baseFile = Option.when(withBase)(base)
      )
    )

  private def errors(body: String): Vector[(String, ConfigErrorCode)] =
    load(Some(body)).left.toOption.get.map(e => e.path -> e.code)

  test("the base fixture loads the Phase 4 values"):
    val c = load().fold(e => fail(e.mkString("\n")), identity)
    assertEquals(c.ingestion.maxPairExpansionTeamSize, 40)
    assertEquals(c.blocking, BlockingConfig("blocking-v1", 7, 9))

  test("the Phase 4 keys have no default and must be supplied"):
    val missing = load(withBase = false).left.toOption.get
      .filter(_.code == ConfigErrorCode.MISSING)
      .map(_.path)
      .toSet
    for key <- Vector(
        "ingestion.maxPairExpansionTeamSize",
        "blocking.version",
        "blocking.maxBlockSize",
        "blocking.coauthorContextMaxTeamSize"
      )
    do
      assert(missing.contains(s"scholarchain.$key"), key)
      assert(ConfigLoader.NoDefaultPaths.contains(s"scholarchain.$key"), key)

  test("limits must be positive integers"):
    assertEquals(
      errors("ingestion.maxPairExpansionTeamSize = 0"),
      Vector("scholarchain.ingestion.maxPairExpansionTeamSize" -> ConfigErrorCode.INVALID_VALUE)
    )
    assertEquals(
      errors("blocking.maxBlockSize = -1"),
      Vector("scholarchain.blocking.maxBlockSize" -> ConfigErrorCode.INVALID_VALUE)
    )
    assertEquals(
      errors("blocking.coauthorContextMaxTeamSize = many"),
      Vector("scholarchain.blocking.coauthorContextMaxTeamSize" -> ConfigErrorCode.WRONG_TYPE)
    )

  test("a blocking version other than Blocking.Version fails the configuration"):
    assertEquals(Blocking.Version, "blocking-v1")
    assertEquals(
      errors("blocking.version = \"blocking-v2\""),
      Vector("scholarchain.blocking.version" -> ConfigErrorCode.INVALID_VALUE)
    )

  test("pair expansion is allowed up to and including maxPairExpansionTeamSize"):
    assert(PairRules.pairExpansionAllowed(40, 40))
    assert(!PairRules.pairExpansionAllowed(41, 40))
