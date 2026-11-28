package scholarchain.core.p6

import scholarchain.core.{Fixtures, P6Fixtures, ScaleFixtures}
import scholarchain.core.enums.{CommunityStatus, DataScope}
import scholarchain.core.id.{CodePointOrder, CommunityId}
import scholarchain.core.ScaleFixtures.*
import scholarchain.core.json.CodecRegistrySuite.{getAt, jsonPaths, mapPaths, optionPaths, setAt}
import scholarchain.core.json.{ScholarJson, Wire}
import scholarchain.core.model.*
import scholarchain.core.schema.{ColumnSchema, SchemaVersion}
import scholarchain.core.validation.FindingCode

/** Frozen SPEC-P6-SCALE-V2 wire contracts: one golden per new record version under wire/p6-scale,
  * byte-identical encoding, round trip, provenance gate, null rule, sorted maps, frozen column
  * descriptors, and separation from the v1 versions they succeed.
  */
class ScaleWireContractSuite extends munit.FunSuite:
  private val schemas: Map[String, ColumnSchema] =
    (AnalyticsSchemas.scaleV2 :+ ExportManifestV2.columns)
      .map(s => s.schemaVersion.value -> s)
      .toMap

  private def roundTrip[T](e: P6Fixtures.Entry[T], line: String) =
    e.decode(line).flatMap(v => Wire.encode(v)(using e.codec))

  test("one fixture and one descriptor per new record version"):
    assertEquals(ScaleFixtures.entries.map(_.name).toSet, schemas.keySet)
    ScaleFixtures.entries.foreach(e => assertEquals(e.codec.schemaVersion.value, e.name))
    assertEquals(AnalyticsSchemas.all.size, 27, "the frozen v1 descriptor list is unchanged")

  ScaleFixtures.entries.foreach { e =>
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

    test(s"${e.name}: every Map field is written in code-point key order"):
      for path <- mapPaths(e.value, "$") do
        val root = ujson.read(golden(e.name))
        val obj = getAt(root, path).obj
        val sample = obj.values.head
        obj("zz-guard") = sample
        obj("aa-guard") = sample
        val keys = roundTrip(e, ujson.write(root)).map { line =>
          getAt(ujson.read(line), path).obj.keys.toVector
        }
        keys match
          case Right(ks) => assertEquals(ks, ks.sorted(using CodePointOrder.ordering), path)
          case Left(f)   => fail(s"$path did not round-trip: $f")
  }

  test("graph-edge-v2 has its one map field covered by the map-order sweep"):
    assertEquals(mapPaths(edgeV2, "$"), Vector("$.properties"))

  test("the v2 lines are rejected by the v1 codecs and the v1 goldens by the v2 codecs"):
    def code[T](r: Either[Vector[scholarchain.core.validation.ValidationFinding], T]) =
      r.left.map(_.map(_.code))
    val unsupported = Left(Vector(FindingCode.UNSUPPORTED_SCHEMA_VERSION))
    assertEquals(code(Wire.decode[ExportManifest](golden("export-manifest-v2"))), unsupported)
    assertEquals(
      code(Wire.decode[ExportManifestV2](Fixtures.golden("export-manifest-v1"))),
      unsupported
    )
    assertEquals(
      code(Wire.decode[IntegrityViolation](golden("graph-integrity-violation-v2"))),
      unsupported
    )
    assertEquals(
      code(Wire.decode[IntegrityViolationV2](Fixtures.golden("graph-integrity-violation-v1"))),
      unsupported
    )
    assertEquals(code(Wire.decode[GraphEdge](golden("graph-edge-v2"))), unsupported)

  test("the v1 goldens still decode with their unchanged v1 codecs (i08 stays readable)"):
    assert(Wire.decode[ExportManifest](Fixtures.golden("export-manifest-v1")).isRight)
    assert(Wire.decode[IntegrityViolation](Fixtures.golden("graph-integrity-violation-v1")).isRight)

  test("new schema versions are declarable outputs of a Spark run (additive)"):
    val known = SparkRunParameters.OutputSchemaVersions.map(_.value).toSet
    Vector(
      SchemaVersion.IntegrityViolationV2,
      SchemaVersion.ExportManifestV2,
      SchemaVersion.FileChecksum,
      SchemaVersion.GraphEdgeV2,
      SchemaVersion.GraphEdgeEvidence,
      SchemaVersion.IntegrityViolation,
      SchemaVersion.ExportManifest
    ).foreach(v => assert(known(v.value), v.value))
    assertEquals(SchemaVersion.IntegrityViolationV2.value, "graph-integrity-violation-v2")
    assertEquals(SchemaVersion.ExportManifestV2.value, "export-manifest-v2")
    assertEquals(SchemaVersion.FileChecksum.value, "file-checksum-v1")
    assertEquals(SchemaVersion.GraphEdgeV2.value, "graph-edge-v2")
    assertEquals(SchemaVersion.GraphEdgeEvidence.value, "graph-edge-evidence-v1")

  // label-propagation-v2 versioning matrix (SPEC-P6-LPA-V2 section 5) -----------------------------

  private val lpaV1 = LabelPropagationParameters(1.0, 20, 4)
  private val lpaV2 = lpaV1.copy(algorithm = Some(LabelPropagationAlgorithm.V2))
  private val explicitV1 = lpaV1.copy(algorithm = Some(LabelPropagationAlgorithm.V1))

  // digests computed independently of the implementation (Python hashlib over
  // "label-propagation-parameters" NUL version NUL "1.0" NUL "20" NUL "4")
  private val v1DigestGolden =
    "sha256:0dbdf3d1e13167fd14514722ebcda64a7459a17cacad177e7deceacc2d99754a"
  private val v2DigestGolden =
    "sha256:131af926101920b868e7dbb5cee265b2203ce789c9b9c5bb83c92ac0f20eb92f"

  test("LPA versions: two algorithms, v1 the effective default, AlgorithmVersion an alias"):
    assertEquals(
      LabelPropagationAlgorithm.values.toVector.map(_.version),
      Vector("label-propagation-v1", "label-propagation-v2")
    )
    assertEquals(LabelPropagation.AlgorithmVersion, "label-propagation-v1")
    assertEquals(lpaV1.effectiveAlgorithm, LabelPropagationAlgorithm.V1)
    assertEquals(lpaV1.algorithmVersion, "label-propagation-v1")
    assertEquals(lpaV2.effectiveAlgorithm, LabelPropagationAlgorithm.V2)
    assertEquals(lpaV2.algorithmVersion, "label-propagation-v2")
    assertEquals(
      LabelPropagationAlgorithm.fromVersion("label-propagation-v2"),
      Some(LabelPropagationAlgorithm.V2)
    )
    assertEquals(LabelPropagationAlgorithm.fromVersion("V2"), None)

  test("LPA versions: the v1 digest is pinned (pre-v2 bytes); the v2 digest differs"):
    assertEquals(lpaV1.digest, v1DigestGolden)
    assertEquals(P6Fixtures.lpaParameters.digest, v1DigestGolden)
    assertEquals(
      ujson.read(Fixtures.golden("community-v1"))("parametersDigest").str,
      v1DigestGolden
    )
    assertEquals(lpaV2.digest, v2DigestGolden)

  test("LPA versions: the v1 CommunityId is pinned to the frozen golden; the v2 one differs"):
    val idV1 = CommunityId.of(P6Fixtures.key, lpaV1.algorithmVersion, lpaV1.digest, researcherA)
    val v1Golden =
      "community:v1:96f3449922b8367ec0ff639519c461795c43a0763330af33b69082bb436704e2"
    assertEquals(idV1.value, v1Golden)
    assertEquals(ujson.read(Fixtures.golden("community-v1"))("communityId").str, v1Golden)
    assertEquals(idV1, P6Fixtures.communityId)
    val idV2 = CommunityId.of(P6Fixtures.key, lpaV2.algorithmVersion, lpaV2.digest, researcherA)
    // v2 golden: how it was first obtained is not recorded. It was recomputed on 2026-11-19
    // (HA52), independently of the implementation: Python hashlib, sha256 over "community" NUL
    // windowKey NUL "label-propagation-v2" NUL v2DigestGolden NUL minimumMember, with windowKey
    // and minimumMember taken from wire/v1/community-v1.json. The same script reproduced the
    // frozen v1 digest and CommunityId first. The recomputed value equals the golden below.
    assertEquals(
      idV2.value,
      "community:v1:461266a1e1bb47a1fbae12241a23fc1386c519972f755e9551cd32a0a39f775f"
    )

  private def researcherA = P6Fixtures.researcherA

  private val runParams = SparkRunParameters(
    windows = Vector(P6Fixtures.allYears, P6Fixtures.early, P6Fixtures.late),
    maxPairExpansionTeamSize = 50,
    representativeWorkLimit = 5,
    maximumTeamRepresentativeLimit = 5,
    componentIterationCap = 50,
    kcoreIterationCap = 50,
    community = lpaV1,
    pathMaxDepth = 6,
    pathSampleSize = 64,
    pathSampleSeed = 20261111L,
    effectiveDiameterPercentile = 0.9,
    dataScope = DataScope.REAL_SAMPLE,
    scratchCandidate = true
  )

  test("LPA versions: spark.community.algorithm is written only for v2 and round-trips"):
    val key = SparkRunParameters.Keys.CommunityAlgorithm
    assertEquals(key, "spark.community.algorithm")
    val m1 = SparkRunParameters.toParameters(runParams)
    assert(!m1.contains(key), "the v1 parameter map is unchanged")
    assertEquals(SparkRunParameters.fromParameters(m1), Right(runParams))
    val v2Params = runParams.copy(community = lpaV2)
    val m2 = SparkRunParameters.toParameters(v2Params)
    assertEquals(m2(key), "label-propagation-v2")
    assertEquals(m2 - key, m1)
    assertEquals(SparkRunParameters.fromParameters(m2), Right(v2Params))
    assertEquals(SparkRunParameters.validate(v2Params), Vector.empty)
    val explicit = runParams.copy(community = explicitV1)
    assert(!SparkRunParameters.toParameters(explicit).contains(key))

  test("LPA versions: fromParameters normalizes v1 to None and rejects any other value"):
    val key = SparkRunParameters.Keys.CommunityAlgorithm
    val m1 = SparkRunParameters.toParameters(runParams)
    assertEquals(
      SparkRunParameters.fromParameters(m1.updated(key, "label-propagation-v1")),
      Right(runParams)
    )
    for bad <- Vector("label-propagation-v3", "", "V2", "LABEL-PROPAGATION-V2") do
      assertEquals(
        SparkRunParameters.fromParameters(m1.updated(key, bad)).left.map(_.map(_.field)),
        Left(Vector("parameters.spark.community.algorithm")),
        bad
      )

  test("LPA versions: Some(V1) is rejected by validate; None and Some(V2) are valid"):
    assertEquals(LabelPropagationParameters.validate(lpaV1, "p"), Vector.empty)
    assertEquals(LabelPropagationParameters.validate(lpaV2, "p"), Vector.empty)
    val found = LabelPropagationParameters.validate(explicitV1, "p")
    assertEquals(
      found.map(f => (f.code, f.field)),
      Vector((FindingCode.INVARIANT_VIOLATED, "p.algorithm"))
    )
    assertEquals(
      SparkRunParameters.validate(runParams.copy(community = explicitV1)).map(_.field),
      Vector("community.algorithm")
    )

  test("LPA versions: parameters JSON omits a None algorithm and writes v2 as its label"):
    val j1 = ScholarJson.write(lpaV1)
    assertEquals(
      ujson.read(j1).obj.keys.toVector,
      Vector("selfWeight", "iterationCap", "cycleLookback")
    )
    assertEquals(ScholarJson.read[LabelPropagationParameters](j1), lpaV1)
    val j2 = ScholarJson.write(lpaV2)
    assertEquals(ujson.read(j2)("algorithm").str, "label-propagation-v2")
    assertEquals(ScholarJson.read[LabelPropagationParameters](j2), lpaV2)
    val unknown = j1.dropRight(1) + ""","algorithm":"label-propagation-v9"}"""
    intercept[Exception](ScholarJson.read[LabelPropagationParameters](unknown))

  test("LPA versions: nonconvergence detail text starts with the effective version"):
    assertEquals(
      LabelPropagation.nonconvergenceDetail(CommunityStatus.CAP_REACHED, 20, lpaV1),
      Some(
        "label-propagation-v1 CAP_REACHED after 20 iterations (iterationCap 20, " +
          "cycleLookback 4); labels are diagnostics, not accepted communities"
      )
    )
    assertEquals(
      LabelPropagation.nonconvergenceDetail(CommunityStatus.CAP_REACHED, 20, lpaV2),
      Some(
        "label-propagation-v2 CAP_REACHED after 20 iterations (iterationCap 20, " +
          "cycleLookback 4); labels are diagnostics, not accepted communities"
      )
    )
    assertEquals(LabelPropagation.nonconvergenceDetail(CommunityStatus.CONVERGED, 3, lpaV2), None)

  private def v2Community(status: CommunityStatus, iterations: Int): Community =
    P6Fixtures.community.copy(
      communityId =
        CommunityId.of(P6Fixtures.key, lpaV2.algorithmVersion, lpaV2.digest, researcherA),
      algorithmVersion = lpaV2.algorithmVersion,
      parametersDigest = lpaV2.digest,
      status = status,
      iterations = iterations
    )

  test("Community.validate backstop: a v2 row with CYCLE_DETECTED is rejected, v1 is not"):
    assertEquals(Community.validate(v2Community(CommunityStatus.CONVERGED, 3)), Vector.empty)
    assertEquals(Community.validate(v2Community(CommunityStatus.CAP_REACHED, 20)), Vector.empty)
    assertEquals(
      Community.validate(v2Community(CommunityStatus.CYCLE_DETECTED, 3)).map(_.field),
      Vector("status")
    )
    val v1Cycle = P6Fixtures.community.copy(status = CommunityStatus.CYCLE_DETECTED)
    assertEquals(Community.validate(v1Cycle), Vector.empty)

  test("Community.validate does not reject an unknown algorithmVersion label"):
    val label = "label-propagation-v9"
    val row = P6Fixtures.community.copy(
      communityId = CommunityId.of(P6Fixtures.key, label, lpaV1.digest, researcherA),
      algorithmVersion = label,
      status = CommunityStatus.CYCLE_DETECTED
    )
    assertEquals(Community.validate(row), Vector.empty)
