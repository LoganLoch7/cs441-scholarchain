package scholarchain.core.json

import scholarchain.core.validation.{SourceText, SourceYear}

/** Pins the observed behaviour of the ledger-pinned uPickle version through [[ScholarJson]]. A
  * uPickle upgrade that changes any of these breaks this suite before it can change the wire.
  */
class UpickleBehaviourSuite extends munit.FunSuite:
  import UpickleBehaviourSuite.*

  test("Option with a None default: None omitted, Some(x) written as x"):
    assertEquals(ScholarJson.write(SourceYear("x")), """{"raw":"x"}""")
    assertEquals(
      ScholarJson.write(SourceYear("2024", Some(2024))),
      """{"raw":"2024","value":2024}"""
    )

  test("Option without a default: None written as null"):
    assertEquals(ScholarJson.write(NoDefault(None)), """{"a":null}""")
    assertEquals(ScholarJson.write(NoDefault(Some(1))), """{"a":1}""")
    assertEquals(ScholarJson.read[NoDefault]("""{"a":null}"""), NoDefault(None))

  test("absent key: Option with default reads None; required key fails"):
    assertEquals(ScholarJson.read[SourceText]("""{"raw":"r"}"""), SourceText("r"))
    intercept[Exception](ScholarJson.read[SourceText]("""{"value":"v"}"""))

  test("unknown keys are ignored"):
    assertEquals(
      ScholarJson.read[SourceText]("""{"raw":"r","extra":[1,{"x":2}]}"""),
      SourceText("r")
    )

  test("Long: small values are numbers, values beyond 2^53 are written as strings"):
    assertEquals(ScholarJson.write(Counts(42L)), """{"n":42}""")
    assertEquals(ScholarJson.write(Counts(9007199254740993L)), """{"n":"9007199254740993"}""")
    assertEquals(
      ScholarJson.read[Counts]("""{"n":"9007199254740993"}"""),
      Counts(9007199254740993L)
    )
    assertEquals(ScholarJson.read[Counts]("""{"n":9007199254740993}"""), Counts(9007199254740993L))

  test("Double formatting"):
    assertEquals(ScholarJson.write(Score(1.0)), """{"d":1}""")
    assertEquals(ScholarJson.write(Score(0.1)), """{"d":0.1}""")
    assertEquals(ScholarJson.write(Score(0.842)), """{"d":0.842}""")
    assertEquals(ScholarJson.write(Score(1e-7)), """{"d":1.0E-7}""")
    assertEquals(ScholarJson.write(Score(Double.NaN)), """{"d":"NaN"}""")

  test("Map[String, Double] is a JSON object in insertion order"):
    assertEquals(
      ScholarJson.write(Features(Map("b" -> 0.5, "a" -> 1.5))),
      """{"m":{"b":0.5,"a":1.5}}"""
    )

  test("non-ASCII is written raw; control characters are escaped; '/' is not escaped"):
    assertEquals(ScholarJson.write(SourceText("Bö/\u0001\"")), "{\"raw\":\"Bö/\\u0001\\\"\"}")

  test(
    "RAW uPickle path (not the Wire contract): duplicate keys, typed read from text, FIRST wins"
  ):
    assertEquals(
      ScholarJson.read[SourceText]("""{"raw":"first","raw":"last"}"""),
      SourceText("first")
    )

  test("RAW uPickle path (not the Wire contract): duplicate keys via ujson.Obj, LAST wins"):
    val obj = ujson.read("""{"raw":"first","raw":"last"}""").obj
    assertEquals(obj.keys.toVector, Vector("raw"))
    assertEquals(ScholarJson.read[SourceText](obj), SourceText("last"))

  test("fields are written in declaration order"):
    assertEquals(ScholarJson.write(Ordered(z = 1, a = 2)), """{"z":1,"a":2}""")

object UpickleBehaviourSuite:
  final case class NoDefault(a: Option[Int])
  object NoDefault:
    given ScholarJson.ReadWriter[NoDefault] = ScholarJson.macroRW

  final case class Counts(n: Long)
  object Counts:
    given ScholarJson.ReadWriter[Counts] = ScholarJson.macroRW

  final case class Score(d: Double)
  object Score:
    given ScholarJson.ReadWriter[Score] = ScholarJson.macroRW

  final case class Features(m: Map[String, Double])
  object Features:
    given ScholarJson.ReadWriter[Features] = ScholarJson.macroRW

  final case class Ordered(z: Int, a: Int)
  object Ordered:
    given ScholarJson.ReadWriter[Ordered] = ScholarJson.macroRW
