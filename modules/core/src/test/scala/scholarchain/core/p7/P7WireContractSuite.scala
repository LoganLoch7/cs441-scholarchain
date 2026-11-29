package scholarchain.core.p7

import scholarchain.core.{P6Fixtures, P7Fixtures, RepairFixtures, ScaleFixtures, UpstreamFixtures}
import scholarchain.core.P7Fixtures.*
import scholarchain.core.json.CodecRegistrySuite.{getAt, jsonPaths, mapPaths, optionPaths, setAt}
import scholarchain.core.id.CodePointOrder
import scholarchain.core.model.SparkRunParameters
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.FindingCode

/** Frozen Phase 7 wire contracts: one golden per new record version under wire/p7, byte-identical
  * encoding, round trip, version gate, provenance gate, missing-field and malformed-line rejection,
  * the null rule, sorted maps, and additivity (every earlier version and list unchanged).
  */
class P7WireContractSuite extends munit.FunSuite:
  private val provenanceRequired = Set("load-exchange-manifest-v1", "run-ledger-entry-v1")

  test("one fixture per new version, each under its own schema version"):
    assertEquals(
      P7Fixtures.entries.map(_.name),
      Vector(
        "load-exchange-manifest-v1",
        "run-ledger-entry-v1",
        "artifact-record-v1",
        "entity-link-entry-v1",
        "query-session-v1"
      )
    )
    P7Fixtures.entries.foreach(e => assertEquals(e.codec.schemaVersion.value, e.name))
    assertEquals(
      P7Fixtures.entries.filter(_.codec.requiresProvenance).map(_.name).toSet,
      provenanceRequired
    )

  P7Fixtures.entries.foreach { e =>
    test(s"${e.name}: encode is byte-identical to the frozen golden and decodes back"):
      val g = golden(e.name)
      assertEquals(e.encode, Right(g))
      assertEquals(e.decode(g), Right(e.value))
      assert(g.startsWith(s"""{"schemaVersion":"${e.name}","""))
      assert(!g.contains(":null") && !g.contains(": ") && !g.contains(", "), "compact, no nulls")

    test(s"${e.name}: another, missing or non-string schema version is rejected"):
      val other = ujson.read(golden(e.name)).obj
      other("schemaVersion") = e.name.replace("-v1", "-v2")
      val missing = ujson.read(golden(e.name)).obj
      missing.remove("schemaVersion")
      val number = ujson.read(golden(e.name)).obj
      number("schemaVersion") = 1
      for obj <- Vector(other, missing, number) do
        assertEquals(
          e.decode(ujson.write(obj)).left.map(_.map(_.code)),
          Left(Vector(FindingCode.UNSUPPORTED_SCHEMA_VERSION))
        )

    test(s"${e.name}: every required top-level field is required (removing it rejects the line)"):
      val optional = optionPaths(e.value, "$")
      val keys = ujson.read(golden(e.name)).obj.keys.toVector.filter(_ != "schemaVersion")
      assert(keys.nonEmpty)
      for key <- keys do
        val obj = ujson.read(golden(e.name)).obj
        obj.remove(key)
        val result = e.decode(ujson.write(obj))
        if optional(s"$$.$key") then assert(result.isRight, s"$key is optional: $result")
        else assert(result.isLeft, s"decoded without required field '$key'")

    test(s"${e.name}: malformed lines are rejected, never thrown"):
      val g = golden(e.name)
      val duplicate = g.dropRight(1) + s""","schemaVersion":"${e.name}"}"""
      val cases = Vector(
        "" -> FindingCode.UNPARSEABLE_RECORD,
        "not json" -> FindingCode.UNPARSEABLE_RECORD,
        g.dropRight(1) -> FindingCode.UNPARSEABLE_RECORD,
        s"[$g]" -> FindingCode.UNPARSEABLE_RECORD,
        "\"" + e.name + "\"" -> FindingCode.UNPARSEABLE_RECORD,
        duplicate -> FindingCode.DUPLICATE_KEY
      )
      for (line, code) <- cases do
        assertEquals(e.decode(line).left.map(_.map(_.code)), Left(Vector(code)), line.take(40))

    test(s"${e.name}: null at every non-Option position is NULL_VALUE; Option positions accept it"):
      val g = golden(e.name)
      val optional = optionPaths(e.value, "$")
      for path <- jsonPaths(ujson.read(g), "$") if path != "$.schemaVersion" do
        val root = ujson.read(g)
        setAt(root, path, ujson.Null)
        val codes = e.decode(ujson.write(root)).left.map(_.map(_.code))
        if path == "$.provenance" then
          assertEquals(codes, Left(Vector(FindingCode.MISSING_PROVENANCE)), path)
        else if optional(path) then
          assert(!codes.left.exists(_.contains(FindingCode.NULL_VALUE)), s"$path is Option")
        else assert(codes.left.exists(_.contains(FindingCode.NULL_VALUE)), s"$path: $codes")

    test(s"${e.name}: every map field is written with keys in code-point order"):
      for path <- mapPaths(e.value, "$") do
        val root = ujson.read(golden(e.name))
        val obj = getAt(root, path).obj
        val sample = obj.values.head
        obj("zz-guard") = sample
        obj("aa-guard") = sample
        reencode(e, ujson.write(root)) match
          case Right(line) =>
            val keys = getAt(ujson.read(line), path).obj.keys.toVector
            assertEquals(keys, keys.sorted(using CodePointOrder.ordering), path)
            assert(keys.contains("aa-guard") && keys.contains("zz-guard"))
          case Left(f) => fail(s"${e.name} $path did not round-trip: $f")
  }

  private def reencode[T](e: P6Fixtures.Entry[T], line: String) =
    e.decode(line).flatMap(v => scholarchain.core.json.Wire.encode(v)(using e.codec))

  test("only run-ledger-entry-v1 has a map field (its counters)"):
    assertEquals(
      P7Fixtures.entries.filter(e => mapPaths(e.value, "$").nonEmpty).map(_.name),
      Vector("run-ledger-entry-v1")
    )

  P7Fixtures.entries.filter(e => provenanceRequired(e.name)).foreach { e =>
    test(s"${e.name}: decoding without provenance is rejected"):
      val obj = ujson.read(golden(e.name)).obj
      obj.remove("provenance")
      assertEquals(
        e.decode(ujson.write(obj)).left.map(_.map(_.code)),
        Left(Vector(FindingCode.MISSING_PROVENANCE))
      )
  }

  test("artifact-record-v1 writes its artifact's schema as artifactSchemaVersion"):
    val obj = ujson.read(golden("artifact-record-v1")).obj
    assertEquals(obj("schemaVersion").str, "artifact-record-v1")
    assertEquals(obj("artifactSchemaVersion").str, "load-exchange-manifest-v1")

  test("unknown keys are ignored (forward compatibility within the major version)"):
    P7Fixtures.entries.foreach { e =>
      val obj = ujson.read(golden(e.name)).obj
      obj("addedLater") = "x"
      assertEquals(e.decode(ujson.write(obj)), Right(e.value), e.name)
    }

  test("new schema versions are added; no earlier version, list or golden changes"):
    assertEquals(SchemaVersion.LoadExchangeManifest.value, "load-exchange-manifest-v1")
    assertEquals(SchemaVersion.RunLedgerEntry.value, "run-ledger-entry-v1")
    assertEquals(SchemaVersion.ArtifactRecord.value, "artifact-record-v1")
    assertEquals(SchemaVersion.EntityLinkEntry.value, "entity-link-entry-v1")
    assertEquals(SchemaVersion.QuerySession.value, "query-session-v1")
    // the name of the never-accepted earlier format is NOT reused for the new one
    assertNotEquals(SchemaVersion.LoadExchangeManifest.value, "load-export-v1")
    // spot checks of earlier contracts: values, the frozen Spark output list, earlier goldens
    assertEquals(SchemaVersion.ExportManifestV2.value, "export-manifest-v2")
    assertEquals(SchemaVersion.ConsumerHandoffManifest.value, "consumer-handoff-manifest-v1")
    assertEquals(SchemaVersion.RunManifest.value, "run-manifest-v1")
    assertEquals(SparkRunParameters.OutputSchemaVersions.size, 40)
    assertEquals(
      SparkRunParameters.OutputSchemaVersions.last,
      SchemaVersion.ConsumerHandoffManifest
    )
    assert(
      !SparkRunParameters.OutputSchemaVersions.exists(v => entries.map(_.name).contains(v.value))
    )
    val earlier = P6Fixtures.entries.map(e => e -> scholarchain.core.Fixtures.golden(e.name)) ++
      ScaleFixtures.entries.map(e => e -> ScaleFixtures.golden(e.name)) ++
      UpstreamFixtures.entries.map(e => e -> UpstreamFixtures.golden(e.name)) ++
      RepairFixtures.entries.map(e => e -> RepairFixtures.golden(e.name))
    assert(earlier.size >= 40, earlier.size.toString)
    earlier.foreach((e, g) => assertEquals(e.encode, Right(g), e.name))
