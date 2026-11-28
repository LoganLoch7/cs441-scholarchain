package scholarchain.core.p6

import scholarchain.core.Fixtures
import scholarchain.core.P6Fixtures.*
import scholarchain.core.enums.*
import scholarchain.core.id.{ChunkId, Hashing, RunId}
import scholarchain.core.json.Wire
import scholarchain.core.model.*
import scholarchain.core.time.{TimeWindow, WindowInclusionRule, WindowSpec}
import scholarchain.core.validation.{FindingCode, Normalize}

/** Temporal deltas, semantic summaries, the export manifest (D9), logical-content digests and Spark
  * run parameters.
  */
class AnalyticsOutputsSuite extends munit.FunSuite:
  private def fields(fs: Vector[scholarchain.core.validation.ValidationFinding]) =
    fs.map(_.field).toSet

  // temporal deltas ---------------------------------------------------------------------------

  test("absent is distinct from 0: no delta when a value is absent"):
    assertEquals(TemporalDelta.validate(temporalDelta), Vector.empty)
    assertEquals(temporalDelta.earlierValue, None)
    val zero = temporalDelta.copy(earlierValue = Some(0.0), delta = Some(2.0))
    assertEquals(TemporalDelta.validate(zero), Vector.empty)
    val invented = temporalDelta.copy(delta = Some(2.0))
    assert(fields(TemporalDelta.validate(invented))("delta"))
    assert(fields(TemporalDelta.validate(zero.copy(delta = Some(1.0))))("delta"))

  test("a non-comparable delta must state its limitation and carries no delta"):
    val overlapping = temporalDelta.copy(laterWindowKey = spec(2018, 2023, "2018-2023").windowKey)
    assert(fields(TemporalDelta.validate(overlapping))("limitations"))
    val stated = overlapping.copy(
      comparable = false,
      limitations = Vector(TemporalLimitation.OVERLAPPING_WINDOWS)
    )
    assertEquals(TemporalDelta.validate(stated), Vector.empty)
    val silent = stated.copy(limitations = Vector.empty)
    assert(fields(TemporalDelta.validate(silent))("limitations"))
    val extra = temporalDelta.copy(
      comparable = false,
      limitations = Vector(TemporalLimitation.INCOMPLETE_GRAPH)
    )
    assertEquals(TemporalDelta.validate(extra), Vector.empty)
    assert(fields(TemporalDelta.validate(extra.copy(comparable = true)))("comparable"))

  test("the earlier window starts first"):
    val swapped =
      temporalDelta.copy(earlierWindowKey = late.windowKey, laterWindowKey = early.windowKey)
    assert(fields(TemporalDelta.validate(swapped))("earlierWindowKey"))

  // semantic summaries ------------------------------------------------------------------------

  test("summary: chunk ID and text hash follow the formulas; facts are required"):
    assertEquals(SemanticSummary.validate(summary), Vector.empty)
    val edited = summary.copy(text = summary.text + " Edited.")
    val codes = SemanticSummary.validate(edited).map(_.code).toSet
    assert(codes(FindingCode.MALFORMED_STABLE_ID))
    assert(fields(SemanticSummary.validate(edited))("textHash"))
    assert(fields(SemanticSummary.validate(summary.copy(factIds = Vector.empty)))("factIds"))
    assert(
      fields(SemanticSummary.validate(summary.copy(factIds = summary.factIds.reverse)))("factIds")
    )
    val otherType = summary.copy(documentType = SummaryDocumentType.COMMUNITY_PROFILE)
    assert(SemanticSummary.validate(otherType).exists(_.code == FindingCode.MALFORMED_STABLE_ID))
    assertEquals(
      summary.chunkId,
      ChunkId.of(researcherRef, "p6-fixture-1", "researcher-profile", None, summaryText)
    )
    assertEquals(summary.textHash, Hashing.textHash(summaryText))

  // export manifest ------------------------------------------------------------------------------

  private def manifestFields(m: ExportManifest) = fields(ExportManifest.validate(m))
  private def withTable(t: ExportTable) = exportManifest.copy(tables = Vector(t, topicTable))

  test("manifest fixture is valid: analytical Parquet, NOT_CONVERTED, UNVERIFIED, empty Topic"):
    assertEquals(ExportManifest.validate(exportManifest), Vector.empty)
    assert(exportManifest.scratchCandidate)
    assertEquals(topicTable.rowCount, 0L)
    assert(topicTable.emptyReason.nonEmpty)

  test("VERIFIED needs a verification reference; a scratch candidate is never verified"):
    val verifiedNoRef = exportTable.intendedConsumers.head
      .copy(verificationStatus = ConsumerVerificationStatus.VERIFIED)
    val t = exportTable.copy(intendedConsumers = Vector(verifiedNoRef))
    assert(
      manifestFields(withTable(t).copy(scratchCandidate = false)).exists(_.contains("NEPTUNE"))
    )
    val withRef = verifiedNoRef.copy(verificationRef = Some("reports/consumer-check/neptune.md"))
    val tRef = exportTable.copy(intendedConsumers = Vector(withRef))
    assertEquals(
      ExportManifest.validate(withTable(tRef).copy(scratchCandidate = false)),
      Vector.empty
    )
    assert(manifestFields(withTable(tRef)).exists(_.contains("NEPTUNE")))
    val refUnverified = exportTable.intendedConsumers.head.copy(verificationRef = Some("x"))
    assert(
      manifestFields(withTable(exportTable.copy(intendedConsumers = Vector(refUnverified))))
        .exists(_.contains("NEPTUNE"))
    )

  test("only a SERVICE_NATIVE_LOAD table can be CONVERTED; analytical tables are parquet"):
    val converted = exportTable.intendedConsumers.head
      .copy(consumerFormatStatus = ConsumerFormatStatus.CONVERTED)
    val t = exportTable.copy(intendedConsumers = Vector(converted))
    assert(manifestFields(withTable(t)).exists(_.contains("NEPTUNE")))
    val native = t.copy(outputKind = OutputKind.SERVICE_NATIVE_LOAD, format = "neptune-gremlin-csv")
    assertEquals(ExportManifest.validate(withTable(native)), Vector.empty)
    assert(manifestFields(withTable(exportTable.copy(format = "csv")))("tables[0].format"))

  test("row counts add up per file, partition and table; empty reason iff empty"):
    assert(manifestFields(withTable(exportTable.copy(rowCount = 8)))("tables[0].rowCount"))
    assert(
      manifestFields(withTable(exportTable.copy(emptyReason = Some("x"))))("tables[0].emptyReason")
    )
    assert(
      manifestFields(
        exportManifest.copy(tables =
          Vector(
            exportTable,
            topicTable.copy(
              emptyReason = None
            )
          )
        )
      )("tables[1].emptyReason")
    )
    val p = exportTable.partitions.head
    val badFile = p.copy(files = p.files.map(_.copy(rowCount = 6)))
    assert(
      manifestFields(withTable(exportTable.copy(partitions = Vector(badFile))))(
        "tables[0].partitions[0].rowCount"
      )
    )

  test("columns, partition keys, key columns, digests and paths are checked"):
    val f = (t: ExportTable) => manifestFields(withTable(t))
    assert(f(exportTable.copy(partitionKeys = Vector("window.key")))("tables[0].partitionKeys"))
    assert(f(exportTable.copy(partitionKeysPathOnly = false))("tables[0].partitionKeysPathOnly"))
    assert(f(exportTable.copy(logicalContentDigest = "md5:00"))("tables[0].logicalContentDigest"))
    val badCol = exportTable.columns :+ ExportColumn("~id", "STRING", false)
    assert(f(exportTable.copy(columns = badCol))("tables[0].columns"))
    val badKey = Vector(ExportKeyColumn("nope", KeyRole.PRIMARY_ID, "X"))
    assert(f(exportTable.copy(keyColumns = badKey))("tables[0].keyColumns"))
    val p = exportTable.partitions.head
    val absolute = p.copy(files = p.files.map(_.copy(path = "/tmp/x.parquet")))
    assert(
      f(exportTable.copy(partitions = Vector(absolute)))
        .exists(_.startsWith("tables[0].partitions"))
    )
    assert(manifestFields(exportManifest.copy(tables = Vector(exportTable, exportTable)))("tables"))

  test("manifest windows carry the population with excludedUnknownYear"):
    val w = exportManifest.windows.head
    assertEquals(w.excludedUnknownYear, 2L)
    val bad = exportManifest.copy(windows = Vector(w.copy(excludedUnknownYear = 3)))
    assert(manifestFields(bad)("windows[0]"))

  // logical-content digest -------------------------------------------------------------------

  test("logical digest ignores row order and the producing run, but not content"):
    val other = Fixtures.right(RunId.parse("run-11111111-2222-4333-8444-555555555555"))
    def lines(es: Vector[CoauthorEdgeSupport]) =
      es.map(e => LogicalContentDigest.runIndependentLine(Wire.encode(e).toOption.get).toOption.get)
    val rows = Vector(edgeSupport, edgeSupport.copy(workId = Fixtures.workId, year = 2024))
    val rerun = rows.map(r => r.copy(provenance = r.provenance.copy(runId = other))).reverse
    assertEquals(LogicalContentDigest.of(lines(rows)), LogicalContentDigest.of(lines(rerun)))
    val changed = rows.updated(0, rows(0).copy(year = 2022))
    assertNotEquals(LogicalContentDigest.of(lines(rows)), LogicalContentDigest.of(lines(changed)))
    assertNotEquals(
      LogicalContentDigest.of(lines(rows)),
      LogicalContentDigest.of(lines(rows :+ rows(0)))
    )
    assert(LogicalContentDigest.of(Vector.empty).matches("sha256:[0-9a-f]{64}"))

  test("the streaming builder rejects unsorted input and equals the batch digest"):
    val b = LogicalContentDigest.Builder()
    assertEquals(b.add("{\"a\":1}"), Right(()))
    assert(b.add("{\"a\":0}").isLeft)
    val c = LogicalContentDigest.Builder()
    Vector("{\"a\":0}", "{\"a\":1}").foreach(c.add)
    assertEquals(c.result(), LogicalContentDigest.of(Vector("{\"a\":1}", "{\"a\":0}")))

  // Spark run parameters ----------------------------------------------------------------------

  private val params = SparkRunParameters(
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
    dataScope = DataScope.REAL_SAMPLE,
    scratchCandidate = true
  )

  test("run parameters round-trip through RunManifest.parameters"):
    assertEquals(SparkRunParameters.validate(params), Vector.empty)
    assertEquals(
      SparkRunParameters.fromParameters(SparkRunParameters.toParameters(params)),
      Right(params)
    )

  test("run parameters: missing or malformed keys are findings"):
    val m = SparkRunParameters.toParameters(params)
    val missing = SparkRunParameters.fromParameters(m - SparkRunParameters.Keys.PathSampleSeed)
    assertEquals(missing.left.map(fields), Left(Set("parameters.spark.pathSampleSeed")))
    val bad = SparkRunParameters.fromParameters(m.updated(SparkRunParameters.Keys.Windows, "[{"))
    assertEquals(bad.left.map(fields), Left(Set("parameters.spark.windows")))

  test("run parameters: windows, caps, seeds and percentiles are validated"):
    val f = (p: SparkRunParameters) => fields(SparkRunParameters.validate(p))
    assert(f(params.copy(windows = Vector.empty))("windows"))
    assert(f(params.copy(windows = Vector(early, early)))("windows"))
    val second = WindowSpec
      .allKnownYears(WindowInclusionRule.VALID_YEAR_INCLUSIVE_V1, TimeWindow(2010, 2026))
      .toOption
      .get
    assert(f(params.copy(windows = Vector(allYears, second)))("windows"))
    val wider = spec(2010, 2014, "2010-2014")
    assert(f(params.copy(windows = Vector(allYears, wider)))("windows"))
    assert(f(params.copy(maxPairExpansionTeamSize = 0))("maxPairExpansionTeamSize"))
    assert(f(params.copy(pathSampleSize = 0))("pathSampleSize"))
    assert(f(params.copy(effectiveDiameterPercentile = 1.5))("effectiveDiameterPercentile"))
    assert(
      f(params.copy(community = lpaParameters.copy(cycleLookback = 0)))("community.cycleLookback")
    )

  test("a Phase 6 run manifest is validated with its parameters and declared outputs"):
    val manifest = Fixtures.manifest.copy(
      step = "spark.collaboration-graph",
      parameters = SparkRunParameters.toParameters(params),
      outputSchemaVersions =
        Vector("researcher-collaboration-metrics-v1", "coauthored-with-edge-v1")
    )
    assertEquals(SparkRunParameters.validateManifest(manifest), Vector.empty)
    assert(fields(SparkRunParameters.validateManifest(Fixtures.manifest))("step"))
    val unknown = manifest.copy(outputSchemaVersions = Vector("work-v1"))
    assert(fields(SparkRunParameters.validateManifest(unknown))("outputSchemaVersions"))
    val noParams = manifest.copy(parameters = Map.empty)
    assert(SparkRunParameters.validateManifest(noParams).size >= 15)

  // B2/B3 (HA1): LogicalContentDigest.runIndependentLine branches ------------------------------

  private val otherRun = Fixtures.right(RunId.parse("run-11111111-2222-4333-8444-555555555555"))
  private def encoded[T](v: T)(using scholarchain.core.json.RecordCodec[T]): String =
    Wire.encode(v).fold(f => throw AssertionError(f.toString), identity)
  private def embedsOwnRun(runId: RunId): Either[String, String] =
    Left(s"the row embeds its own run ID ${runId.value} outside provenance.runId")

  // Guards: removal of provenance.runId (without it the two lines and digests differ).
  test("digest: two otherwise-valid rows identical except their runId agree"):
    val a = coauthoredEdge
    val b = coauthoredEdge.copy(provenance = coauthoredEdge.provenance.copy(runId = otherRun))
    assertNotEquals(encoded(a), encoded(b))
    val la = LogicalContentDigest.runIndependentLine(encoded(a))
    val lb = LogicalContentDigest.runIndependentLine(encoded(b))
    assert(la.isRight, la.toString)
    assertEquals(la, lb)
    assert(!la.toOption.get.contains("\"runId\""))
    assertEquals(
      LogicalContentDigest.of(la.toOption.toVector),
      LogicalContentDigest.of(lb.toOption.toVector)
    )

  // Guards: only the row's OWN run ID is refused; input run IDs are stable input references.
  test("digest: input run IDs elsewhere in the row are allowed"):
    assert(edgeSupport.provenance.inputRunIds.nonEmpty)
    assert(LogicalContentDigest.runIndependentLine(encoded(edgeSupport)).isRight)
    val citesInput = violation.copy(detail = s"seen in input run ${Fixtures.upstreamRunId.value}")
    assert(LogicalContentDigest.runIndependentLine(encoded(citesInput)).isRight)

  // Guards: the `rest.contains(runId)` branch. Each row is otherwise valid (it encodes).
  test("digest: a row embedding its own runId outside provenance.runId is rejected"):
    val inSupportRef = edgeSupport.copy(provenance =
      edgeSupport.provenance.copy(supportRef = Some(s"support:${Fixtures.runId.value}:sha256:ab"))
    )
    assertEquals(
      LogicalContentDigest.runIndependentLine(encoded(inSupportRef)),
      embedsOwnRun(Fixtures.runId)
    )
    val inDetail = violation.copy(detail = s"found during ${Fixtures.runId.value}")
    assertEquals(
      LogicalContentDigest.runIndependentLine(encoded(inDetail)),
      embedsOwnRun(Fixtures.runId)
    )
    val name = s"Mention seen in ${Fixtures.runId.value}"
    val inName = mentionNode.copy(name = name, normalizedName = Normalize.name(name))
    assertEquals(
      LogicalContentDigest.runIndependentLine(encoded(inName)),
      embedsOwnRun(Fixtures.runId)
    )
    // the check follows the row's own run, whichever it is
    val otherOwn = inDetail.copy(
      detail = s"found during ${otherRun.value}",
      provenance = inDetail.provenance.copy(runId = otherRun)
    )
    assertEquals(
      LogicalContentDigest.runIndependentLine(encoded(otherOwn)),
      embedsOwnRun(otherRun)
    )

  // Guards: the bare-UUID branch (`rest.contains(uuid)`); the "run-" prefixed form is absent here,
  // so removing only that branch makes this test fail.
  test("digest: a row embedding its own run UUID without the run- prefix is rejected"):
    val uuid = Fixtures.runId.value.stripPrefix("run-")
    val bare =
      stageCount.copy(provenance = stageCount.provenance.copy(supportRef = Some(s"support/$uuid")))
    val withoutOwnKey = encoded(bare).replace(s"\"runId\":\"${Fixtures.runId.value}\"", "")
    assert(!withoutOwnKey.contains(Fixtures.runId.value))
    assertEquals(
      LogicalContentDigest.runIndependentLine(encoded(bare)),
      embedsOwnRun(Fixtures.runId)
    )

  // Guards: the structural branches (not an object, no provenance object, no string runId,
  // unparseable).
  test("digest: rows without an object, a provenance object or a string runId are rejected"):
    assertEquals(
      LogicalContentDigest.runIndependentLine("[1,2]"),
      Left("the row is not a JSON object")
    )
    assertEquals(
      LogicalContentDigest.runIndependentLine("""{"a":1}"""),
      Left("the row has no provenance object")
    )
    val noRun = ujson.read(encoded(edgeSupport)).obj
    noRun("provenance").obj.remove("runId")
    assertEquals(
      LogicalContentDigest.runIndependentLine(ujson.write(noRun)),
      Left("the row has no string provenance.runId")
    )
    val numericRun = ujson.read(encoded(edgeSupport)).obj
    numericRun("provenance").obj("runId") = ujson.Num(7)
    assertEquals(
      LogicalContentDigest.runIndependentLine(ujson.write(numericRun)),
      Left("the row has no string provenance.runId")
    )
    assert(LogicalContentDigest.runIndependentLine("{not json").isLeft)
