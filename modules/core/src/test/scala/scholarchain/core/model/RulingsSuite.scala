package scholarchain.core.model

import scholarchain.core.{Fixtures, S2Fixtures}
import scholarchain.core.json.Wire
import scholarchain.core.provenance.RunManifest
import scholarchain.core.validation.FindingCode

/** Human revision rulings: mergePartial safety (2), RunManifest anchor (4), graph provenance (5)
  * and the schema-version / unknown-field policy (6).
  */
class RulingsSuite extends munit.FunSuite:

  private val e = Fixtures.edge

  private def merge(x: CoauthorEdge, y: CoauthorEdge) = CoauthorEdge.mergePartial(x, y, 3)

  test("mergePartial: Long overflow is a Left, never a wrapped negative count"):
    val big = e.copy(jointPublicationCount = Long.MaxValue)
    val r = merge(big, e)
    assert(r.isLeft, s"$r")
    assertEquals(r.left.map(_.field), Left("jointPublicationCount"))
    assertEquals(merge(big, big).map(_.jointPublicationCount).isLeft, true)
    val nearMax = e.copy(jointPublicationCount = Long.MaxValue - 3)
    assertEquals(merge(nearMax, e).map(_.jointPublicationCount), Right(Long.MaxValue))

  test("mergePartial: negative or zero counts in an input are a Left"):
    for n <- Vector(-1L, 0L, Long.MinValue) do
      val r = merge(e.copy(jointPublicationCount = n), e)
      assert(r.left.exists(_.field.startsWith("x.")), s"$n -> $r")
      assert(merge(e, e.copy(jointPublicationCount = n)).left.exists(_.field.startsWith("y.")))

  test("mergePartial: inconsistent years in an input are a Left"):
    val inverted = e.copy(firstCollaborationYear = 2024, lastCollaborationYear = 2016)
    assert(merge(inverted, e).isLeft)
    val outside = e.copy(lastCollaborationYear = 2030)
    assert(merge(e, outside).isLeft)

  test("mergePartial: mismatched pair, window, policy or provenance is a Left"):
    val swapped = e.copy(researcherA = e.researcherB, researcherB = e.researcherA)
    assert(merge(e, swapped).isLeft, "pair (and order)")
    val otherWindow = e.copy(window = e.window.copy(endYear = 2025))
    assert(merge(e, otherWindow).isLeft, "window")
    val otherPolicy = e.copy(policyVersion = "er-v2")
    assert(merge(e, otherPolicy).isLeft, "policy")
    val otherProvenance = e.copy(provenance = e.provenance.copy(stepVersion = "0.2.0"))
    assertEquals(merge(e, otherProvenance).left.map(_.field), Left("provenance"))
    val otherSupport = e.copy(supportRef = Some("support:other"))
    assertEquals(merge(e, otherSupport).left.map(_.field), Left("provenance"))

  test("mergePartial: a valid merge is itself valid"):
    val r = merge(e, e.copy(firstCollaborationYear = 2015, jointPublicationCount = 2))
    assertEquals(r.map(CoauthorEdge.validate), Right(Vector.empty))
    assertEquals(r.map(_.jointPublicationCount), Right(5L))

  test("RunManifest anchor: each required identity field missing from the wire is rejected"):
    val required = Vector(
      "runId",
      "parentRunIds",
      "step",
      "stepVersion",
      "codeRevision",
      "configVersion",
      "configHash",
      "inputs"
    )
    for k <- required do
      val obj = ujson.read(Fixtures.golden("run-manifest-v1")).obj
      obj.remove(k)
      assert(Wire.decode[RunManifest](ujson.write(obj)).isLeft, k)
    val inputObj = ujson.read(Fixtures.golden("run-manifest-v1"))
    inputObj("inputs")(0).obj.remove("checksum")
    assert(Wire.decode[RunManifest](ujson.write(inputObj)).isLeft, "inputs[0].checksum")

  test("RunManifest anchor: no dataset inputs and no parent runs is rejected"):
    val orphan = Fixtures.manifest.copy(inputs = Vector.empty, parentRunIds = Vector.empty)
    assert(RunManifest.validate(orphan).exists(_.field == "inputs"))
    val child = orphan.copy(parentRunIds = Vector(Fixtures.upstreamRunId))
    assertEquals(
      RunManifest.validate(child),
      Vector.empty,
      "parent runs alone anchor a derived run"
    )

  test("graph provenance: a derived node without supportRef is rejected"):
    val p = S2Fixtures.node.provenance.copy(supportRef = None)
    val r = Wire.encode(S2Fixtures.node.copy(provenance = p))
    assertEquals(
      r.left.map(_.map(f => f.code -> f.field)),
      Left(
        Vector(
          FindingCode.PROVENANCE_INCOMPLETE -> "provenance.supportRef"
        )
      )
    )
    val blank = S2Fixtures.node.provenance.copy(supportRef = Some(" "))
    assert(Wire.encode(S2Fixtures.node.copy(provenance = blank)).isLeft)

  test("graph provenance: a derived node with only inputRunIds fails on the wire too"):
    val obj = ujson.read(Fixtures.golden("graph-node-v1"))
    obj("provenance").obj.remove("supportRef")
    assert(
      Wire
        .decode[GraphNode](ujson.write(obj))
        .left
        .exists(_.map(_.code).contains(FindingCode.PROVENANCE_INCOMPLETE))
    )

  test("graph provenance: a source-derived node needs no supportRef"):
    val n = S2Fixtures.node.copy(provenance = Fixtures.dblpProvenance)
    assertEquals(GraphNode.validate(n), Vector.empty)

  test("graph provenance: a derived edge needs explicit supporting-record references"):
    assertEquals(S2Fixtures.graphEdge.provenance.sourceType.toString, "SCHOLARCHAIN")
    val obj = ujson.read(Fixtures.golden("graph-edge-v1"))
    obj("evidenceIds") = ujson.Arr()
    assert(Wire.decode[GraphEdge](ujson.write(obj)).isLeft)

  test("schema policy: an unknown key is ignored and its value is lost on re-encode"):
    val obj = ujson.read(Fixtures.golden("coauthor-edge-v1")).obj
    obj("unknownOptionalField") = ujson.Str("lost-value")
    val decoded = Wire.decode[CoauthorEdge](ujson.write(obj))
    assertEquals(decoded, Right(Fixtures.edge))
    val reencoded = decoded.flatMap(Wire.encode(_))
    assertEquals(reencoded, Right(Fixtures.golden("coauthor-edge-v1")))
    assert(reencoded.exists(!_.contains("lost-value")))

  test("schema policy: exactly the declared version is accepted; anything else is rejected"):
    val golden = Fixtures.golden("coauthor-edge-v1")
    assert(Wire.decode[CoauthorEdge](golden).isRight)
    for v <- Vector(
        "coauthor-edge-v2",
        "coauthor-edge-v0",
        "Coauthor-Edge-v1",
        "coauthor-edge-v1.1",
        "work-v1",
        ""
      )
    do
      val line =
        golden.replace("\"schemaVersion\":\"coauthor-edge-v1\"", s"\"schemaVersion\":\"$v\"")
      assertEquals(
        Wire.decode[CoauthorEdge](line).left.map(_.map(_.code)),
        Left(Vector(FindingCode.UNSUPPORTED_SCHEMA_VERSION)),
        v
      )
