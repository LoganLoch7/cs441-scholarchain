package scholarchain.core.json

import scala.util.Try

import scholarchain.core.{Fixtures, S2Fixtures}
import scholarchain.core.model.*
import scholarchain.core.provenance.RunManifest
import scholarchain.core.validation.FindingCode

/** Review findings 1 and 6: `Wire.decode` is total (never throws, never yields Scala nulls) and
  * rejects duplicate keys.
  */
class WireTotalitySuite extends munit.FunSuite:

  private val Nul = "\\u0000" // a JSON escape for U+0000 inside a JSON string literal

  private def set(name: String, path: Seq[String], value: ujson.Value): String =
    val root = ujson.read(Fixtures.golden(name))
    val parent = path.init.foldLeft(root)((v, k) => v(k))
    parent(path.last) = value
    ujson.write(root)

  private def codes[T](line: String)(using RecordCodec[T]) =
    val r = Try(Wire.decode[T](line))
    assert(r.isSuccess, s"decode threw: ${r.failed.map(_.toString).getOrElse("")}")
    r.get.left.map(_.map(_.code).toSet)

  test("NUL inside evidenceIds is rejected without an exception"):
    val line = set("graph-edge-v1", Seq("evidenceIds"), ujson.Arr(ujson.Str("dblp:a\u0000b")))
    assert(line.contains(Nul))
    assertEquals(codes[GraphEdge](line), Left(Set(FindingCode.MALFORMED_STABLE_ID)))

  test("NUL inside policyVersion is rejected without an exception"):
    val line = set("match-decision-v1", Seq("policyVersion"), ujson.Str("er-v1\u0000x"))
    assert(codes[MatchDecision](line).left.exists(_.contains(FindingCode.INVARIANT_VIOLATED)))
    val edge = set("coauthor-edge-v1", Seq("policyVersion"), ujson.Str("er\u0000"))
    assert(codes[CoauthorEdge](edge).isLeft)
    val link = set("identity-link-v1", Seq("policyVersion"), ujson.Str("er\u0000"))
    assert(codes[IdentityLink](link).isLeft)
    val graph = set("graph-edge-v1", Seq("policyVersion"), ujson.Str("er\u0000"))
    assert(codes[GraphEdge](graph).isLeft)

  test("NUL inside textHash is rejected without an exception"):
    val line = set("evidence-v1", Seq("textHash"), ujson.Str("sha256:\u0000"))
    assert(codes[EvidenceItem](line).left.exists(_.contains(FindingCode.INVARIANT_VIOLATED)))

  test("JSON null in required fields is rejected as NULL_VALUE"):
    assertEquals(
      codes[GraphNode](set("graph-node-v1", Seq("nodeId"), ujson.Null)),
      Left(Set(FindingCode.NULL_VALUE))
    )
    assertEquals(
      codes[Venue](set("venue-v1", Seq("venueId"), ujson.Null)),
      Left(Set(FindingCode.NULL_VALUE))
    )
    assertEquals(
      codes[WorkRecord](set("work-v1", Seq("title"), ujson.Null)),
      Left(Set(FindingCode.NULL_VALUE))
    )
    assertEquals(
      codes[WorkRecord](set("work-v1", Seq("workId"), ujson.Null)),
      Left(Set(FindingCode.NULL_VALUE))
    )
    assertEquals(
      codes[GraphNode](set("graph-node-v1", Seq("nodeClass"), ujson.Null)),
      Left(Set(FindingCode.NULL_VALUE)),
      "an enum field"
    )
    assertEquals(
      codes[CoauthorEdge](set("coauthor-edge-v1", Seq("provenance", "sourceType"), ujson.Null)),
      Left(Set(FindingCode.NULL_VALUE)),
      "a nested enum field"
    )
    assertEquals(
      codes[GraphEdge](set("graph-edge-v1", Seq("evidenceIds"), ujson.Arr(ujson.Null))),
      Left(Set(FindingCode.NULL_VALUE)),
      "a collection element"
    )
    assertEquals(
      codes[GraphNode](set("graph-node-v1", Seq("properties", "componentId"), ujson.Null)),
      Left(Set(FindingCode.NULL_VALUE)),
      "a map value"
    )

  test("JSON null in an Option field still reads as None"):
    val line = set("work-v1", Seq("doi"), ujson.Null)
    assertEquals(Wire.decode[WorkRecord](line), Right(Fixtures.work.copy(doi = None)))

  test("decode is total: nulling, NUL-ing or retyping any top-level field never throws"):
    def sweep[T](name: String)(using RecordCodec[T]): Unit =
      val keys = ujson.read(Fixtures.golden(name)).obj.keys.toVector
      for
        k <- keys
        v <- Vector(ujson.Null, ujson.Str("\u0000"), ujson.Num(-1), ujson.Arr(ujson.Null))
      do
        val line = set(name, Seq(k), v)
        val r = Try(Wire.decode[T](line))
        assert(r.isSuccess, s"$name.$k=$v threw ${r.failed.map(_.toString).getOrElse("")}")
    sweep[WorkRecord]("work-v1")
    sweep[CoauthorEdge]("coauthor-edge-v1")
    sweep[MatchDecision]("match-decision-v1")
    sweep[GraphEdge]("graph-edge-v1")
    sweep[GraphNode]("graph-node-v1")
    sweep[EvidenceItem]("evidence-v1")
    sweep[EvidenceBundle]("evidence-bundle-v1")
    sweep[IdentityLink]("identity-link-v1")
    sweep[AnswerResponse]("answer-response-v1")
    sweep[RunManifest]("run-manifest-v1")

  test("duplicate keys are rejected on the Wire path (top level and nested)"):
    val golden = Fixtures.golden("graph-node-v1")
    val top = golden.replaceFirst("\\{", "{\"nodeId\":\"orcid:0000-0002-1825-0097\",")
    assertEquals(codes[GraphNode](top), Left(Set(FindingCode.DUPLICATE_KEY)))
    val nested = golden.replace(
      "\"componentId\":\"cc-1\"",
      "\"componentId\":\"cc-1\",\"componentId\":\"cc-2\""
    )
    val r = Wire.decode[GraphNode](nested)
    assertEquals(r.left.map(_.map(_.code)), Left(Vector(FindingCode.DUPLICATE_KEY)))
    assertEquals(r.left.map(_.map(_.field)), Left(Vector("$.properties.componentId")))
    assertEquals(Wire.decode[GraphNode](golden), Right(S2Fixtures.node), "no false positives")

  test("encode never throws either"):
    val withNull = S2Fixtures.node.copy(label = Some(null))
    assert(Try(Wire.encode(withNull)).isSuccess)
    assertEquals(
      Wire.encode(withNull).left.map(_.map(_.code)),
      Left(Vector(FindingCode.NULL_VALUE))
    )
