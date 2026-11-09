package scholarchain.hadoop.format

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.enums.SourceType
import scholarchain.core.id.RunId
import scholarchain.core.json.Wire
import scholarchain.core.validation.{FindingCode, ValidationFinding}
import scholarchain.hadoop.TestSupport.cp

class HadoopFormatsSuite extends munit.FunSuite:

  private val runId = RunId.parse("run-3f1c2a4e-8b7d-4c6a-9e5f-0123456789ab").toOption.get

  // Golden IDs computed independently (Python hashlib) from the documented formula.
  test("rejectId formula: golden values"):
    assertEquals(
      HadoopReject.idOf(
        "hadoop.dblp-xml-extract",
        "synthetic-basic",
        "fixtures/basic.xml",
        123L,
        None,
        "0" * 64
      ),
      "reject:v1:d8383085b12646e65c63fbbdd0cd05bf0228d334faae10ee934435dd0d735be4"
    )
    assertEquals(
      HadoopReject.idOf(
        "hadoop.dblp-sparql-extract",
        "dblp-sparql-kdd2023",
        "samples/dblp/x.json",
        0L,
        Some("results.bindings[3]"),
        "a" * 64
      ),
      "reject:v1:c3c863dd4cb628811a93dec6b9fff87122685ec95886c1ad2c13d65689b92f99"
    )

  private def reject(nativeId: Option[String]) = HadoopReject.of(
    step = "hadoop.dblp-xml-extract",
    stepVersion = "0.1.0:normalize-v1",
    sourceType = SourceType.DBLP,
    nativeId = nativeId,
    snapshot = "synthetic-basic",
    charset = Some("ISO-8859-1"),
    inputPath = "fixtures/basic.xml",
    byteOffset = 123L,
    locator = None,
    rawSha256 = "0" * 64,
    rawLength = 17L,
    rawExcerpt = "<article>J" + cp(0xfc),
    findings = Vector(ValidationFinding.of(FindingCode.MISSING_SOURCE_ID, "key", "no key")),
    runId = runId
  )

  test("a reject without any valid domain ID keeps location, hash, snapshot, run and reason"):
    val line = Wire.encode(reject(None)).fold(f => fail(f.mkString), identity)
    val back = Wire.decode[HadoopReject](line).fold(f => fail(f.mkString), identity)
    assertEquals(back, reject(None))
    val json = ujson.read(line)
    assertEquals(json("schemaVersion").str, "hadoop-reject-v1")
    assertEquals(json("inputPath").str, "fixtures/basic.xml")
    assertEquals(json("byteOffset").num, 123.0)
    assertEquals(json("snapshot").str, "synthetic-basic")
    assertEquals(json("runId").str, runId.value)
    assertEquals(json("findings")(0)("code").str, "MISSING_SOURCE_ID")
    assert(!json.obj.contains("nativeId"), "absent native ID is omitted, never invented")

  test("a reject with a tampered ID or no reason does not encode"):
    assert(Wire.encode(reject(None).copy(rejectId = "reject:v1:" + "1" * 64)).isLeft)
    assert(Wire.encode(reject(None).copy(findings = Vector.empty)).isLeft)

  test("excerpts are cut on code points, never inside a surrogate pair"):
    val s = "ab" + cp(0x1f600) + "cd"
    assertEquals(Excerpt.cut(s, 3), "ab" + cp(0x1f600))
    assertEquals(Excerpt.of(s.getBytes(UTF_8), UTF_8, 10), s)

  test("an oversize record always reports zero emitted items"):
    val o = HadoopOversize(
      "author-team",
      "hadoop.coauthor-pair-expansion",
      "s",
      "dblp:x",
      7,
      5,
      21,
      0,
      Vector.empty,
      runId
    )
    assert(Wire.encode(o).isRight)
    assert(Wire.encode(o.copy(emitted = 1)).isLeft)
    assert(Wire.encode(o.copy(size = 5)).isLeft)

  test("task statistics merge with max and sum"):
    val m = TaskStats.merge(TaskStats(2, 9, 36, 0, 40), TaskStats(3, 7, 21, 12, 30))
    assertEquals(m, TaskStats(5, 9, 36, 12, 70))
