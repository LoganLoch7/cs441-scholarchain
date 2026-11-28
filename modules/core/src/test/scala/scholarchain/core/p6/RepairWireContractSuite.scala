package scholarchain.core.p6

import scholarchain.core.{Fixtures, RepairFixtures, ScaleFixtures, UpstreamFixtures}
import scholarchain.core.RepairFixtures.*
import scholarchain.core.json.CodecRegistrySuite.{jsonPaths, mapPaths, optionPaths, setAt}
import scholarchain.core.json.Wire
import scholarchain.core.model.*
import scholarchain.core.schema.{ColumnSchema, LogicalType, SchemaVersion}
import scholarchain.core.validation.FindingCode

/** Frozen repair-01 wire contracts (jobs 4, 9 and 11): one golden per new record version under
  * wire/p6-repair01, byte-identical encoding, round trip, provenance gate, version gate, null rule,
  * frozen column descriptors of the three structure tables, and additivity (every earlier list,
  * version and golden unchanged).
  */
class RepairWireContractSuite extends munit.FunSuite:
  private val schemas: Map[String, ColumnSchema] =
    AnalyticsSchemas.structureV1.map(s => s.schemaVersion.value -> s).toMap

  test("one fixture per new version; one descriptor per structure table; earlier lists unchanged"):
    assertEquals(
      RepairFixtures.entries.map(_.name).toSet,
      schemas.keySet + "consumer-handoff-manifest-v1"
    )
    RepairFixtures.entries.foreach(e => assertEquals(e.codec.schemaVersion.value, e.name))
    assertEquals(AnalyticsSchemas.all.size, 27, "the frozen v1 descriptor list is unchanged")
    assertEquals(AnalyticsSchemas.scaleV2.size, 4, "the scale-v2 descriptor list is unchanged")
    assertEquals(AnalyticsSchemas.upstreamV1.size, 3, "the upstream descriptor list is unchanged")
    assertEquals(
      schemas.keySet,
      Set(
        "component-window-summary-v1",
        "researcher-structure-change-v1",
        "window-partition-comparison-v1"
      )
    )

  RepairFixtures.entries.foreach { e =>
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

    test(s"${e.name}: no map field"):
      assertEquals(mapPaths(e.value, "$"), Vector.empty)
  }

  RepairFixtures.entries.filter(e => schemas.contains(e.name)).foreach { e =>
    test(s"${e.name}: descriptor = record fields in wire order; nullability; rendering frozen"):
      val schema = schemas(e.name)
      val product = e.value.asInstanceOf[Product]
      val fields = product.productElementNames.toVector
      assertEquals(schema.names, fields)
      val keys = ujson.read(golden(e.name)).obj.keys.toVector.filter(_ != "schemaVersion")
      assertEquals(schema.names.filter(keys.contains), keys)
      val values = product.productIterator.toVector
      val optionFields = fields.zip(values).filter(_._2.isInstanceOf[Option[?]]).map(_._1)
      assertEquals(schema.columns.filter(_.nullable).map(_.name), optionFields)
      assertEquals(schema.render, frozenSchema(e.name))
  }

  test("nested structure columns are STRUCTs of the shared overlap and change records"):
    val change = schemas("researcher-structure-change-v1").columns.map(c => c.name -> c).toMap
    assert(change("componentPeers").logicalType.isInstanceOf[LogicalType.STRUCT])
    assert(change("componentPeers").nullable)
    assert(!change("componentSize").nullable)
    val cmp = schemas("window-partition-comparison-v1").columns.map(c => c.name -> c).toMap
    assert(cmp("componentPairs").logicalType.render.contains("adjustedRandIndex?:DOUBLE"))

  test("new schema versions: names and declarable Spark outputs, appended after every earlier one"):
    assertEquals(SchemaVersion.ComponentWindowSummary.value, "component-window-summary-v1")
    assertEquals(SchemaVersion.ResearcherStructureChange.value, "researcher-structure-change-v1")
    assertEquals(SchemaVersion.WindowPartitionComparison.value, "window-partition-comparison-v1")
    assertEquals(SchemaVersion.ConsumerHandoffManifest.value, "consumer-handoff-manifest-v1")
    val known = SparkRunParameters.OutputSchemaVersions.map(_.value)
    val v1 = AnalyticsSchemas.all.map(_.schemaVersion) :+ SchemaVersion.ExportManifest
    val v2 = AnalyticsSchemas.scaleV2.map(_.schemaVersion) :+ SchemaVersion.ExportManifestV2
    val earlier = (v1 ++ v2 ++ AnalyticsSchemas.upstreamV1.map(_.schemaVersion)).map(_.value)
    assertEquals(known.take(earlier.size), earlier)
    assertEquals(
      known.drop(earlier.size),
      Vector(
        "component-window-summary-v1",
        "researcher-structure-change-v1",
        "window-partition-comparison-v1",
        "consumer-handoff-manifest-v1"
      )
    )
    assertEquals(known.size, 27 + 1 + 4 + 1 + 3 + 4)

  test("validateManifest accepts the new versions and still rejects unknown ones"):
    import scholarchain.core.P6Fixtures.{allYears, early, late, lpaParameters}
    val base = Fixtures.manifest
    val runParameters = SparkRunParameters(
      windows = Vector(allYears, early, late),
      maxPairExpansionTeamSize = 50,
      representativeWorkLimit = 5,
      maximumTeamRepresentativeLimit = 5,
      componentIterationCap = 50,
      kcoreIterationCap = 50,
      community = lpaParameters,
      pathMaxDepth = 6,
      pathSampleSize = 64,
      pathSampleSeed = 20261111L,
      effectiveDiameterPercentile = 0.9,
      dataScope = scholarchain.core.enums.DataScope.REAL_SAMPLE,
      scratchCandidate = true
    )
    val params = SparkRunParameters.toParameters(runParameters)
    val outputs = Vector("researcher-structure-change-v1", "consumer-handoff-manifest-v1")
    val m = base.copy(
      step = "spark.collaboration-graph",
      parameters = params,
      outputSchemaVersions = outputs
    )
    assertEquals(SparkRunParameters.validateManifest(m), Vector.empty)
    val unknown = m.copy(outputSchemaVersions = Vector("researcher-structure-change-v2"))
    assert(SparkRunParameters.validateManifest(unknown).exists(_.field == "outputSchemaVersions"))

  test("earlier goldens still decode unchanged"):
    assert(Wire.decode[ExportManifestV2](ScaleFixtures.golden("export-manifest-v2")).isRight)
    assert(Wire.decode[WorkLink](UpstreamFixtures.golden("work-link-v1")).isRight)
    assert(Wire.decode[ComponentSummary](Fixtures.golden("component-summary-v1")).isRight)
    assert(Wire.decode[TemporalDelta](Fixtures.golden("temporal-delta-v1")).isRight)
