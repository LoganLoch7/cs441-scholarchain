package scholarchain.core.p6

import scholarchain.core.{Fixtures, P6Fixtures}
import scholarchain.core.json.CodecRegistrySuite.{jsonPaths, optionPaths, setAt}
import scholarchain.core.json.Wire
import scholarchain.core.model.CollaborationMetrics
import scholarchain.core.validation.FindingCode

/** Frozen Phase 6 wire contracts: one golden per record version under wire/v1, byte-identical
  * encoding, round trip, provenance gate and the null rule at every position.
  */
class P6WireContractSuite extends munit.FunSuite:

  test("there is one fixture per Phase 6 record version (27 tables + the export manifest)"):
    assertEquals(P6Fixtures.entries.size, 28)
    assertEquals(P6Fixtures.entries.map(_.name).distinct.size, 28)
    P6Fixtures.entries.foreach(e => assertEquals(e.codec.schemaVersion.value, e.name))

  P6Fixtures.entries.foreach { e =>
    test(s"${e.name}: encode is byte-identical to the frozen golden and decodes back"):
      val golden = Fixtures.golden(e.name)
      assertEquals(e.encode, Right(golden))
      assertEquals(e.decode(golden), Right(e.value))
      assert(golden.startsWith(s"""{"schemaVersion":"${e.name}","""))

    test(s"${e.name}: decoding without provenance is rejected"):
      val obj = ujson.read(Fixtures.golden(e.name)).obj
      obj.remove("provenance")
      assertEquals(
        e.decode(ujson.write(obj)).left.map(_.map(_.code)),
        Left(Vector(FindingCode.MISSING_PROVENANCE))
      )

    test(s"${e.name}: null at every non-Option position is NULL_VALUE; Option positions accept it"):
      val golden = Fixtures.golden(e.name)
      val optional = optionPaths(e.value, "$")
      for path <- jsonPaths(ujson.read(golden), "$") if path != "$.schemaVersion" do
        val root = ujson.read(golden)
        setAt(root, path, ujson.Null)
        val codes = e.decode(ujson.write(root)).left.map(_.map(_.code))
        if path == "$.provenance" then
          assertEquals(codes, Left(Vector(FindingCode.MISSING_PROVENANCE)), path)
        else if optional(path) then
          assert(!codes.left.exists(_.contains(FindingCode.NULL_VALUE)), s"$path is Option")
        else assert(codes.left.exists(_.contains(FindingCode.NULL_VALUE)), s"$path: $codes")

    test(s"${e.name}: another record's schemaVersion is rejected"):
      val obj = ujson.read(Fixtures.golden(e.name)).obj
      obj("schemaVersion") = ujson.Str("researcher-metrics-v1")
      assertEquals(
        e.decode(ujson.write(obj)).left.map(_.map(_.code)),
        Left(Vector(FindingCode.UNSUPPORTED_SCHEMA_VERSION))
      )
  }

  test("an unknown additional key is ignored within the major version"):
    val obj = ujson.read(Fixtures.golden("researcher-collaboration-metrics-v1")).obj
    obj("futureOptionalField") = ujson.Num(1)
    assertEquals(Wire.decode[CollaborationMetrics](ujson.write(obj)), Right(P6Fixtures.metrics))

  test("a NaN or infinite ratio cannot be encoded (never NaN on the wire)"):
    val nan = P6Fixtures.metrics.copy(averageCoauthorsObserved = Double.NaN)
    assert(Wire.encode(nan).isLeft)
    val inf = P6Fixtures.metrics.copy(averageCoauthorsResolved = Double.PositiveInfinity)
    assert(Wire.encode(inf).isLeft)
