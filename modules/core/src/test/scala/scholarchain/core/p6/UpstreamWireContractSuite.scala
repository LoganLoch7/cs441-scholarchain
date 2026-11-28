package scholarchain.core.p6

import scholarchain.core.{Fixtures, P6Fixtures, ScaleFixtures, UpstreamFixtures}
import scholarchain.core.UpstreamFixtures.*
import scholarchain.core.json.CodecRegistrySuite.{jsonPaths, mapPaths, optionPaths, setAt}
import scholarchain.core.json.Wire
import scholarchain.core.model.*
import scholarchain.core.schema.{ColumnSchema, SchemaVersion}
import scholarchain.core.validation.FindingCode

/** Frozen SPEC-P6-UPSTREAM-LINKS wire contracts: one golden per new record version under
  * wire/p6-upstream, byte-identical encoding, round trip, provenance gate, null rule, frozen column
  * descriptors, and additivity (every earlier list and golden unchanged).
  */
class UpstreamWireContractSuite extends munit.FunSuite:
  private val schemas: Map[String, ColumnSchema] =
    AnalyticsSchemas.upstreamV1.map(s => s.schemaVersion.value -> s).toMap

  test("one fixture and one descriptor per new record version; earlier lists unchanged"):
    assertEquals(UpstreamFixtures.entries.map(_.name).toSet, schemas.keySet)
    UpstreamFixtures.entries.foreach(e => assertEquals(e.codec.schemaVersion.value, e.name))
    assertEquals(AnalyticsSchemas.all.size, 27, "the frozen v1 descriptor list is unchanged")
    assertEquals(AnalyticsSchemas.scaleV2.size, 4, "the scale-v2 descriptor list is unchanged")
    assertEquals(
      schemas.keySet,
      Set("work-link-v1", "source-ref-membership-v1", "authorship-affiliation-v1")
    )

  UpstreamFixtures.entries.foreach { e =>
    test(s"${e.name}: encode is byte-identical to the frozen golden and decodes back"):
      val g = golden(e.name)
      assertEquals(e.encode, Right(g))
      assertEquals(e.decode(g), Right(e.value))
      assert(g.startsWith(s"""{"schemaVersion":"${e.name}","""))

    test(s"${e.name}: decoding without provenance is rejected"):
      val obj = ujson.read(golden(e.name)).obj
      obj.remove("provenance")
      assertEquals(
        e.decode(ujson.write(obj)).left.map(_.map(_.code)),
        Left(Vector(FindingCode.MISSING_PROVENANCE))
      )

    test(s"${e.name}: another schema version is rejected"):
      val obj = ujson.read(golden(e.name)).obj
      obj("schemaVersion") = e.name.replace("-v1", "-v2")
      assertEquals(
        e.decode(ujson.write(obj)).left.map(_.map(_.code)),
        Left(Vector(FindingCode.UNSUPPORTED_SCHEMA_VERSION))
      )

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

    test(s"${e.name}: descriptor = record fields in wire order; rendering frozen"):
      val schema = schemas(e.name)
      val fields = e.value.asInstanceOf[Product].productElementNames.toVector
      assertEquals(schema.names, fields)
      val keys = ujson.read(golden(e.name)).obj.keys.toVector.filter(_ != "schemaVersion")
      assertEquals(schema.names.filter(keys.contains), keys)
      assertEquals(schema.render, frozenSchema(e.name))
      assertEquals(mapPaths(e.value, "$"), Vector.empty, "no map columns")
  }

  test("stable IDs equal the independently computed vectors (Appendix A)"):
    assertEquals(workDecision.decisionId.value, WorkDecisionVector)
    assertEquals(memberDecision.decisionId.value, MemberDecisionVector)
    assertEquals(workLink.linkId.value, LinkVector)
    assertEquals(membership.membershipId.value, MembershipVector)
    assertEquals(affiliation.affiliationId.value, AffiliationVector)

  test("new schema versions: names, Spark-declarable outputs, ER projection outputs (additive)"):
    assertEquals(SchemaVersion.WorkLink.value, "work-link-v1")
    assertEquals(SchemaVersion.SourceRefMembership.value, "source-ref-membership-v1")
    assertEquals(SchemaVersion.AuthorshipAffiliation.value, "authorship-affiliation-v1")
    val known = SparkRunParameters.OutputSchemaVersions.map(_.value)
    Vector(
      SchemaVersion.WorkLink,
      SchemaVersion.SourceRefMembership,
      SchemaVersion.AuthorshipAffiliation
    )
      .foreach(v => assert(known.contains(v.value), v.value))
    // every earlier declarable version is still declared, in its earlier order (prefix)
    val earlier =
      ((AnalyticsSchemas.all.map(_.schemaVersion) :+ SchemaVersion.ExportManifest) ++
        AnalyticsSchemas.scaleV2.map(_.schemaVersion) :+ SchemaVersion.ExportManifestV2)
        .map(_.value)
    assertEquals(known.take(earlier.size), earlier)
    // the three upstream versions follow immediately (repair-01 appends four more after them; its
    // RepairWireContractSuite pins the total)
    assertEquals(
      known.slice(earlier.size, earlier.size + 3),
      Vector("work-link-v1", "source-ref-membership-v1", "authorship-affiliation-v1")
    )
    assertEquals(
      UpstreamSchemas.ErProjectionOutputSchemaVersions.map(_.value),
      Vector("work-link-v1", "source-ref-membership-v1")
    )

  test("earlier goldens still decode unchanged (MentionDecisionLink, graph-edge-v2)"):
    assertEquals(
      Wire.decode[MentionDecisionLink](Fixtures.golden("mention-decision-link-v1")),
      Right(P6Fixtures.decisionLink)
    )
    assert(Wire.decode[GraphEdgeV2](ScaleFixtures.golden("graph-edge-v2")).isRight)
