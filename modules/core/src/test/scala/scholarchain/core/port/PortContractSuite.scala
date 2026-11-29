package scholarchain.core.port

import scholarchain.core.{Fixtures, P6Fixtures, P7Fixtures, S2Fixtures}
import scholarchain.core.Fixtures.right
import scholarchain.core.enums.{CommunityStatus, DataScope, EdgeClass, PathStatus, VectorIndexKind}
import scholarchain.core.id.{ChunkId, CodePointOrder, ResearcherId}
import scholarchain.core.json.ScholarJson
import scholarchain.core.model.{ResearcherMetricRow, ResearcherWindowMetrics}
import scholarchain.core.validation.FindingCode

/** Port-level contracts: the pure rules the port traits rely on (keys, bounds, metadata size,
  * rejection results). The traits themselves are implemented and contract-tested in storage.
  */
class PortContractSuite extends munit.FunSuite:
  import P7Fixtures.*

  // ---------- common ----------

  test("PortError: only throttling, unavailability and timeouts are retryable; codes are stable"):
    val all = Vector(
      PortError.NotFound("x") -> ("NOT_FOUND", false),
      PortError.ConditionFailed("x") -> ("CONDITION_FAILED", false),
      PortError.Throttled("x", Some(10)) -> ("THROTTLED", true),
      PortError.Unavailable("d", "x") -> ("UNAVAILABLE", true),
      PortError.Timeout("d") -> ("TIMEOUT", true),
      PortError.AccessDenied("d") -> ("ACCESS_DENIED", false),
      PortError.Rejected("C", "x") -> ("REJECTED", false),
      PortError.Malformed("x") -> ("MALFORMED", false)
    )
    all.foreach { case (e, (code, retry)) =>
      assertEquals(e.errorCode, code)
      assertEquals(e.retryable, retry, code)
    }
    assertEquals(PortError.requireLimit(1, 5), Right(1))
    assertEquals(PortError.requireLimit(5, 5), Right(5))
    assert(PortError.requireLimit(0, 5).isLeft && PortError.requireLimit(6, 5).isLeft)

  test("Retrieved.bounded truncates to the limit and says so; template IDs are labels"):
    val r = Retrieved.bounded(Vector(1, 2, 3), 2, "graph.coauthor-edges.v1", Fixtures.runId, 7)
    assertEquals((r.items, r.truncated), (Vector(1, 2), true))
    assertEquals(Retrieved.bounded(Vector(1, 2), 2, "t.v1", Fixtures.runId, 0).truncated, false)
    assertEquals(r.map(_ * 2).items, Vector(2, 4))
    assert(Retrieved.validTemplateId("graph.coauthor-edges.v1"))
    assert(!Retrieved.validTemplateId("MATCH (n) RETURN n") && !Retrieved.validTemplateId(""))

  // ---------- object store ----------

  test("ObjectKey: bucket and key rules; s3 URI round trip; errors do not echo the input"):
    val k = right(ObjectKey.of("fixture-graph", "graph/run-1/part-00000.jsonl.gz"))
    assertEquals(k.s3Uri, "s3://fixture-graph/graph/run-1/part-00000.jsonl.gz")
    assertEquals(ObjectKey.parseS3Uri(k.s3Uri), Right(k))
    val badBuckets = Vector("ab", "Upper", "a..b", "-ab", "ab-", "a_b", "a" * 64, "")
    badBuckets.foreach(b => assert(ObjectKey.of(b, "k").isLeft, b))
    val badKeys = Vector(
      "",
      "/lead",
      "trail/",
      "a//b",
      "a/./b",
      "a/../b",
      "..",
      "a b",
      "run_id=x/part",
      "windowPartition=window%3Ax/part",
      "a\nb",
      String.valueOf(233.toChar),
      "a" * 1025
    )
    badKeys.foreach(key => assert(ObjectKey.of("fixture-graph", key).isLeft, key))
    assert(ObjectKey.of("fixture-graph", "a" * 1024).isRight)
    for uri <- Vector("http://b/k", "s3://bucket-only", "s3:///k", "s3://fixture-graph/") do
      assert(ObjectKey.parseS3Uri(uri).isLeft, uri)
    val e = ObjectKey.parseS3Uri("s3://SENTINEL_BUCKET/key").left.toOption.getOrElse(fail("ok"))
    assert(!e.contains("SENTINEL"), e)

  test("ObjectKey.checkPrefix: empty or ending with one '/'"):
    for ok <- Vector("", "graph/", "semantic-context/texts/") do
      assertEquals(ObjectKey.checkPrefix(ok), Right(ok))
    for bad <- Vector("graph", "/", "graph//", "/graph/", "a/../", "a b/") do
      assert(ObjectKey.checkPrefix(bad).isLeft, bad)
    assertEquals(S3Prefixes.All.map(ObjectKey.checkPrefix(_).isRight), Vector.fill(6)(true))
    assertEquals(
      S3Prefixes.All,
      Vector("raw/", "curated/", "graph/", "semantic-context/", "reports/", "logs/")
    )

  test("ObjectKey codec writes the s3 URI and rejects malformed keys; ObjectRef validation"):
    val k = right(ObjectKey.of("fixture-graph", "graph/x.jsonl"))
    assertEquals(ScholarJson.write(k), "\"s3://fixture-graph/graph/x.jsonl\"")
    assertEquals(ScholarJson.read[ObjectKey]("\"s3://fixture-graph/graph/x.jsonl\""), k)
    intercept[Exception](ScholarJson.read[ObjectKey]("\"s3://fixture-graph/a//b\""))
    assertEquals(ObjectRef.validate(ObjectRef(k, 3, Some("a" * 64))), Vector.empty)
    assertEquals(
      ObjectRef.validate(ObjectRef(k, -1, Some("9b2cf535f27731c974343645a3985328"))).size,
      2
    )

  // ---------- graph ----------

  test("GraphStore bounds: limits, ID batches, hops, relation types and names are rejected"):
    assertEquals(GraphStore.requireLimit(3, 5), Right(3))
    assert(GraphStore.requireLimit(0, 5).left.exists(_.errorCode == "REJECTED"))
    val ids = Vector(P6Fixtures.researcherA, P6Fixtures.researcherB)
    assertEquals(GraphStore.requireIds(ids), Right(ids))
    assert(GraphStore.requireIds(Vector.empty[ResearcherId]).isLeft)
    assert(GraphStore.requireIds(ids :+ P6Fixtures.researcherA).isLeft, "duplicate")
    assert(GraphStore.requireIds(Vector.tabulate(GraphStore.MaxBatchIds + 1)(identity)).isLeft)
    assert(GraphStore.requireIds(Vector.tabulate(GraphStore.MaxBatchIds)(identity)).isRight)
    assertEquals(GraphStore.requireHops(1), Right(1))
    assertEquals(GraphStore.requireHops(GraphStore.MaxPathHops), Right(6))
    assert(GraphStore.requireHops(0).isLeft && GraphStore.requireHops(7).isLeft)
    assertEquals(
      EdgeClass.values.toVector.filter(t => GraphStore.requireRelationType(t).isRight),
      Vector(EdgeClass.AFFILIATED_WITH, EdgeClass.HAS_TOPIC)
    )
    assertEquals(GraphStore.requireName("ada example"), Right("ada example"))
    for bad <- Vector("", "  ", "a\nb", "a\u0000", "x" * (GraphStore.MaxNameLength + 1)) do
      assert(GraphStore.requireName(bad).isLeft)

  test("coauthor edge order: jointPublicationCount descending, ties by edgeId code point"):
    val e = P6Fixtures.coauthoredEdge
    val more = e.copy(jointPublicationCount = e.jointPublicationCount + 5)
    val sorted = Vector(e, more).sorted(using GraphStore.edgeOrdering)
    assertEquals(sorted, Vector(more, e))
    assertEquals(GraphStore.edgeOrdering.compare(e, e), 0)
    val tie = Vector(e, e).sorted(using GraphStore.edgeOrdering).map(_.edgeId.value)
    assertEquals(tie, tie.sorted(using CodePointOrder.ordering))

  test("GraphPathFact: n researchers need n - 1 edges; from a FOUND PathEvidence only"):
    val found = P6Fixtures.pathEvidence
    assertEquals(found.status, PathStatus.FOUND)
    val fact = GraphPathFact.fromEvidence(found, loadRunId).getOrElse(fail("no fact"))
    assertEquals(GraphPathFact.validate(fact), Vector.empty)
    assertEquals((fact.hops, fact.windowKey), (found.edgePath.size, found.windowKey))
    assertEquals(fact.producingRunId, loadRunId)
    val broken = fact.copy(edgeIds = Vector.empty)
    assert(GraphPathFact.validate(broken).nonEmpty)
    assert(GraphPathFact.validate(fact.copy(researcherIds = Vector.empty)).nonEmpty)
    val notFound = found.copy(status = PathStatus.NOT_WITHIN_BOUND)
    assertEquals(GraphPathFact.fromEvidence(notFound, loadRunId), None)

  test("GraphRunInfo carries the export run, the scratch flag and the data scope"):
    val info = GraphRunInfo(
      loadRunId,
      exportRunId,
      Vector(P6Fixtures.key),
      "spark-graph-v1",
      DataScope.REAL_SAMPLE,
      scratchCandidate = true
    )
    assertEquals(GraphRunInfo.validate(info), Vector.empty)
    assert(info.materialized(P6Fixtures.key) && !info.materialized(P6Fixtures.early.windowKey))
    val json = ScholarJson.write(info)
    assertEquals(ScholarJson.read[GraphRunInfo](json), info)
    assert(json.contains("\"scratchCandidate\":true") && json.contains("\"sourceExportRunId\""))
    // graphRunId identifies the served graph CONTENT; it must differ from the export run
    assertEquals(
      GraphRunInfo
        .validate(info.copy(sourceExportRunId = info.graphRunId))
        .map(f => (f.field, f.detail)),
      Vector(("graphRunId", "the graph run id is not the export run"))
    )
    assert(
      GraphRunInfo.validate(info.copy(windows = Vector(P6Fixtures.key, P6Fixtures.key))).nonEmpty
    )
    assert(GraphRunInfo.validate(info.copy(policyVersion = "not a label")).nonEmpty)

  // ---------- vectors ----------

  test("EmbeddingSpec: compatible ignores the descriptive label only; bounds"):
    assertEquals(EmbeddingSpec.validate(spec, "spec"), Vector.empty)
    assert(spec.compatible(spec.copy(specVersion = "other-label")))
    assert(!spec.compatible(spec.copy(dimension = 8)))
    assert(!spec.compatible(spec.copy(modelId = "other")))
    assert(!spec.compatible(spec.copy(normalized = false)))
    assertEquals(spec.modelLabel, "fixture-embed:4")
    for bad <- Vector(0, -1, EmbeddingSpec.MaxDimension + 1) do
      assert(EmbeddingSpec.validate(spec.copy(dimension = bad), "spec").nonEmpty, bad.toString)
    assertEquals(EmbeddingSpec.validate(spec.copy(dimension = 4096), "spec"), Vector.empty)
    assert(EmbeddingSpec.validate(spec.copy(modelId = "has space"), "spec").nonEmpty)
    assert(EmbeddingSpec.validate(spec.copy(modelId = ""), "spec").nonEmpty)
    assertEquals(ScholarJson.read[EmbeddingSpec](ScholarJson.write(spec)), spec)

  test("VectorKey is exactly a ChunkId"):
    val chunk = P6Fixtures.summary.chunkId
    assertEquals(VectorKey.parse(chunk.value).map(_.value), Right(chunk.value))
    assertEquals(VectorKey.fromChunk(chunk).chunkId, chunk)
    assert(VectorKey.parse("chunk:v1:short").isLeft && VectorKey.parse("work:x").isLeft)
    assert(ChunkId.parse(vectorKey.value).isRight)

  test("VectorMetadata: the valid fixture; the window comes as key plus years, all or none"):
    assertEquals(VectorMetadata.validate(vectorMetadata, "m"), Vector.empty)
    val noWindow =
      vectorMetadata.copy(windowKey = None, windowStartYear = None, windowEndYear = None)
    assertEquals(VectorMetadata.validate(noWindow, "m"), Vector.empty)
    assert(VectorMetadata.validate(vectorMetadata.copy(windowKey = None), "m").nonEmpty)
    assert(VectorMetadata.validate(vectorMetadata.copy(windowEndYear = None), "m").nonEmpty)
    assert(VectorMetadata.validate(vectorMetadata.copy(windowStartYear = Some(2016)), "m").nonEmpty)
    val inverted = vectorMetadata.copy(windowStartYear = Some(2027))
    assertEquals(
      VectorMetadata.validate(inverted, "m").map(_.code),
      Vector(FindingCode.TIME_WINDOW_INVERTED)
    )

  test("VectorMetadata: text is referenced, never embedded; references are validated"):
    val json = ScholarJson.writeJs(vectorMetadata).obj
    assertEquals(
      json.keySet.toSet,
      VectorMetadata.FilterableKeys ++ VectorMetadata.NonFilterableKeys
    )
    assert(!json.keySet.exists(k => k == "text" || k == "content" || k == "body"))
    assert(!ScholarJson.write(vectorMetadata).contains(P6Fixtures.summaryText))
    assertEquals(
      VectorMetadata.NonFilterableKeys,
      Vector("textS3Uri", "textHash", "embeddingModel", "runId")
    )
    assert(VectorMetadata.FilterableKeys.intersect(VectorMetadata.NonFilterableKeys.toSet).isEmpty)
    for bad <- Vector("https://h/x", "s3://fixture-rag/", "inline text instead of a reference") do
      assert(VectorMetadata.validate(vectorMetadata.copy(textS3Uri = bad), "m").nonEmpty, bad)
    for bad <- Vector("a" * 64, "sha256:xyz", "") do
      assert(VectorMetadata.validate(vectorMetadata.copy(textHash = bad), "m").nonEmpty, bad)
    assert(
      VectorMetadata
        .validate(vectorMetadata.copy(documentType = "Researcher Profile"), "m")
        .nonEmpty
    )
    assert(
      VectorMetadata.validate(vectorMetadata.copy(sourceDataset = "not a label"), "m").nonEmpty
    )

  test("VectorMetadata: dataset identity, source version and data scope are three distinct facts"):
    val keys = Set("sourceDataset", "sourceVersion", "dataScope")
    assert(keys.subsetOf(VectorMetadata.FilterableKeys))
    assert(keys.intersect(VectorMetadata.NumericKeys).isEmpty)
    val json = ScholarJson.writeJs(vectorMetadata).obj
    assertEquals(json("sourceDataset").str, "fixture-snapshot-1")
    assertEquals(json("sourceVersion").str, "collab-metrics-v1")
    assertEquals(json("dataScope").str, "SYNTHETIC_FIXTURE")
    assert(keys.subsetOf(VectorMetadata.serviceKeys(vectorMetadata).toSet))
    val real = vectorMetadata.copy(dataScope = DataScope.REAL_SAMPLE)
    assertEquals(VectorMetadata.validate(real, "m"), Vector.empty)
    assertEquals(ScholarJson.read[VectorMetadata](ScholarJson.write(real)), real)
    // none of the three may be omitted or carry an unknown scope on the wire
    for k <- keys do
      val without = ujson.Obj.from(json.filterNot((n, _) => n == k))
      assert(scala.util.Try(ScholarJson.read[VectorMetadata](ujson.write(without))).isFailure, k)
    val unknownScope = ujson.Obj.from(json.toSeq)
    unknownScope("dataScope") = "PRODUCTION"
    assert(scala.util.Try(ScholarJson.read[VectorMetadata](ujson.write(unknownScope))).isFailure)
    // a data scope is not a dataset identity, and the version is a label
    for scope <- DataScope.values do
      val confused =
        VectorMetadata.validate(vectorMetadata.copy(sourceDataset = scope.toString), "m")
      assertEquals(confused.map(_.field), Vector("m.sourceDataset"), scope.toString)
    for bad <- Vector("", "not a label") do
      val findings = VectorMetadata.validate(vectorMetadata.copy(sourceVersion = bad), "m")
      assertEquals(findings.map(_.field), Vector("m.sourceVersion"), bad)
    // all three count towards the filterable size
    val size = VectorMetadata.filterableBytes(vectorMetadata)
    val longer = vectorMetadata.copy(sourceVersion = vectorMetadata.sourceVersion + "-x")
    assertEquals(VectorMetadata.filterableBytes(longer), size + 2)
    assertEquals(
      VectorMetadata.filterableBytes(real),
      size + "REAL_SAMPLE".length - "SYNTHETIC_FIXTURE".length
    )

  test("VectorMetadata size rule: capped ID lists and at most 2048 bytes of filterable metadata"):
    assertEquals(VectorMetadata.MaxFilterableBytes, 2048)
    val size = VectorMetadata.filterableBytes(vectorMetadata)
    assert(size > 0 && size <= VectorMetadata.MaxFilterableBytes, size.toString)
    // the non-filterable part does not count
    val longUri = vectorMetadata.copy(textS3Uri = "s3://fixture-rag/" + "k" * 1000)
    assertEquals(VectorMetadata.filterableBytes(longUri), size)
    def refs(n: Int) = Vector.tabulate(n)(i => S2Fixtures.ref(s"topic:fixture-$i"))
    assertEquals(
      VectorMetadata.validate(vectorMetadata.copy(topicIds = refs(16)), "m"),
      Vector.empty
    )
    assert(VectorMetadata.validate(vectorMetadata.copy(topicIds = refs(17)), "m").nonEmpty)
    assert(VectorMetadata.validate(vectorMetadata.copy(institutionIds = refs(17)), "m").nonEmpty)
    val dup =
      vectorMetadata.copy(researcherIds = Vector(P6Fixtures.researcherA, P6Fixtures.researcherA))
    assert(VectorMetadata.validate(dup, "m").nonEmpty)
    // 16 long IDs per list stay within every list bound but exceed the byte bound
    def longRefs(prefix: String) =
      Vector.tabulate(16)(i => S2Fixtures.ref(s"$prefix:${"x" * 100}-$i"))
    val big =
      vectorMetadata.copy(topicIds = longRefs("topic"), institutionIds = longRefs("institution"))
    assert(VectorMetadata.filterableBytes(big) > VectorMetadata.MaxFilterableBytes)
    val findings = VectorMetadata.validate(big, "m")
    assertEquals(findings.size, 1)
    assert(findings.head.detail.contains("filterable metadata"), findings.toString)

  test("VectorRecord: dimension, finiteness, unit norm and model label are checked"):
    assertEquals(VectorRecord.validate(vectorRecord, spec), Vector.empty)
    def invalid(r: VectorRecord, s: EmbeddingSpec = spec) = VectorRecord.validate(r, s).nonEmpty
    assert(invalid(vectorRecord.copy(values = Vector(1f, 0f, 0f))), "dimension")
    assert(invalid(vectorRecord.copy(values = Vector(Float.NaN, 0f, 0f, 0f))), "NaN")
    assert(invalid(vectorRecord.copy(values = Vector(Float.PositiveInfinity, 0f, 0f, 0f))))
    assert(invalid(vectorRecord.copy(values = Vector(0f, 0f, 0f, 0f))), "zero vector")
    assert(invalid(vectorRecord.copy(values = Vector(1f, 1f, 1f, 1f))), "norm 2")
    assert(
      !invalid(vectorRecord.copy(values = Vector(1f, 1f, 1f, 1f)), spec.copy(normalized = false))
    )
    assert(invalid(vectorRecord, spec.copy(modelId = "other-model")), "model label")
    assertEquals(ScholarJson.read[VectorRecord](ScholarJson.write(vectorRecord)), vectorRecord)

  test("VectorFilter: filterable keys only, ranges on numeric keys, bounded nesting and values"):
    import VectorFilter.*
    val ok = And(
      Vector(
        Eq("documentType", "researcher-profile"),
        In("researcherIds", Vector(P6Fixtures.researcherA.value)),
        In("topicIds", Vector("topic:a", "topic:b")),
        Eq("communityId", P6Fixtures.communityId.value),
        Eq("windowKey", P6Fixtures.key.value),
        Eq("sourceDataset", "fixture-snapshot-1"),
        Eq("sourceVersion", "collab-metrics-v1"),
        In("dataScope", Vector("REAL_SAMPLE", "SYNTHETIC_FIXTURE")),
        In("institutionIds", Vector("institution:ror:05dxps055")),
        Range("windowStartYear", Some(2015), None),
        Range("windowEndYear", None, Some(2026))
      )
    )
    assertEquals(VectorFilter.validate(ok), Vector.empty)
    val bad = Vector[VectorFilter](
      Eq("textS3Uri", "s3://b/k"), // not filterable
      Eq("runId", "run-x"),
      Eq("unknownKey", "v"),
      Eq("windowStartYear", "2015"), // numeric key needs a range
      Range("documentType", Some(1), Some(2)),
      Range("windowStartYear", None, None),
      Range("windowStartYear", Some(2020), Some(2019)),
      In("topicIds", Vector.empty),
      In("topicIds", Vector.fill(VectorFilter.MaxValues + 1)("topic:a")),
      Eq("documentType", ""),
      Eq("documentType", "a\nb"),
      And(Vector.empty),
      And(Vector(And(Vector(And(Vector(And(Vector(Eq("documentType", "x")))))))))
    )
    bad.foreach(f => assert(VectorFilter.validate(f).nonEmpty, f.toString))

  test("VectorWriter.decide: new -> write; same text and model -> skip; else reject"):
    assertEquals(VectorWriter.decide(None, vectorMetadata), VectorPutDecision.Write)
    assertEquals(
      VectorWriter.decide(Some(vectorMetadata), vectorMetadata),
      VectorPutDecision.SkipUnchanged
    )
    val otherRun = vectorMetadata.copy(runId = converterRunId)
    assertEquals(
      VectorWriter.decide(Some(otherRun), vectorMetadata),
      VectorPutDecision.SkipUnchanged
    )
    val otherText = vectorMetadata.copy(textHash = "sha256:" + "0" * 64)
    assert(
      VectorWriter.decide(Some(otherText), vectorMetadata).isInstanceOf[VectorPutDecision.Reject]
    )
    val otherModel = vectorMetadata.copy(embeddingModel = "other:4")
    assert(
      VectorWriter.decide(Some(otherModel), vectorMetadata).isInstanceOf[VectorPutDecision.Reject]
    )

  test("put results: every submitted vector is accounted for; rejections are per vector"):
    val k1 = vectorKey
    val k2 =
      VectorKey.fromChunk(ChunkId.of(S2Fixtures.ref("work:x"), "s", "abstract", Some(1), "t"))
    val submitted = Vector(k1, k2)
    val partial = VectorPutResult(1, 0, Vector(VectorRejection(k2, "metadata too large")))
    assertEquals(VectorPutResult.validate(partial, submitted), Vector.empty)
    assertEquals(partial.total, 2)
    assertEquals(
      VectorPutResult.validate(VectorPutResult(1, 1, Vector.empty), submitted),
      Vector.empty
    )
    val invalid = Vector(
      VectorPutResult(2, 0, Vector(VectorRejection(k2, "x"))), // counts do not add up
      VectorPutResult(1, 0, Vector.empty), // one vector unaccounted for
      VectorPutResult(0, 0, Vector(VectorRejection(k2, "x"), VectorRejection(k2, "y"))),
      VectorPutResult(1, 0, Vector(VectorRejection(k2, ""))),
      VectorPutResult(1, 0, Vector(VectorRejection(k2, "x" * 300))),
      VectorPutResult(-1, 2, Vector(VectorRejection(k2, "x")))
    )
    invalid.foreach(r => assert(VectorPutResult.validate(r, submitted).nonEmpty, r.toString))
    val foreign = VectorPutResult(1, 0, Vector(VectorRejection(k2, "x")))
    assert(VectorPutResult.validate(foreign, Vector(k1, k1)).nonEmpty, "rejected key not submitted")

  test("VectorWriter.checkBatch: 1..MaxBatch records with distinct keys"):
    assertEquals(VectorWriter.checkBatch(Vector(vectorRecord)), Right(Vector(vectorRecord)))
    assert(VectorWriter.checkBatch(Vector.empty).isLeft)
    assert(VectorWriter.checkBatch(Vector(vectorRecord, vectorRecord)).isLeft)
    assert(VectorWriter.checkBatch(Vector.fill(VectorWriter.MaxBatch + 1)(vectorRecord)).isLeft)

  // ---------- researcher metric cache ----------

  // the five rows of ONE researcher in ONE window (the shared fixtures use different researchers)
  private val who = P6Fixtures.researcherA
  private val metricsRow = P6Fixtures.metrics.copy(researcherId = who)
  private val componentRow = P6Fixtures.componentMembership.copy(researcherId = who)
  private val communityRow = P6Fixtures.communityMembership.copy(researcherId = who)
  private val bridgeRow = P6Fixtures.bridge.copy(researcherId = who)
  private val coreRow = P6Fixtures.kcore.copy(researcherId = who)
  private val rows: Vector[ResearcherMetricRow] = Vector(
    ResearcherMetricRow.Metrics(metricsRow),
    ResearcherMetricRow.Component(componentRow),
    ResearcherMetricRow.CommunityMember(communityRow),
    ResearcherMetricRow.Bridge(bridgeRow),
    ResearcherMetricRow.Core(coreRow)
  )

  test("metric rows: one kind per descriptor table, keyed by researcher and window"):
    assertEquals(
      rows.map(_.kind.tableName),
      Vector(
        "researcher_collaboration_metrics",
        "component_membership",
        "community_membership",
        "bridge_measure",
        "k_core"
      )
    )
    rows.foreach { r =>
      assertEquals(r.researcherId, P6Fixtures.researcherA)
      assertEquals(r.windowKey, P6Fixtures.key)
      assertEquals(r.sourceExportRunId, exportRunId)
    }
    assertEquals(ResearcherMetricCache.checkPut(exportRunId, rows), Right(rows))

  test("metric cache put rules: one export run, no repeated key, bounded batch"):
    def code(r: Either[PortError, ?]) = r.left.toOption.map(_.errorCode)
    assertEquals(code(ResearcherMetricCache.checkPut(converterRunId, rows)), Some("REJECTED"))
    assertEquals(
      code(ResearcherMetricCache.checkPut(exportRunId, rows :+ rows.head)),
      Some("REJECTED")
    )
    assertEquals(code(ResearcherMetricCache.checkPut(exportRunId, Vector.empty)), Some("REJECTED"))
    val tooMany = Vector.fill(ResearcherMetricCache.MaxBatchPut + 1)(rows.head)
    assertEquals(code(ResearcherMetricCache.checkPut(exportRunId, tooMany)), Some("REJECTED"))
    val ids = Vector(P6Fixtures.researcherA, P6Fixtures.researcherB)
    assertEquals(ResearcherMetricCache.checkGetMany(ids), Right(ids))
    assert(ResearcherMetricCache.checkGetMany(Vector.empty).isLeft)
    assert(ResearcherMetricCache.checkGetMany(ids :+ ids.head).isLeft)
    assert(ResearcherMetricCache.checkGetMany(Vector.fill(101)(ids.head)).isLeft)

  test("the composed view keeps every row unchanged, per researcher and window"):
    val otherWindow = metricsRow.copy(windowKey = P6Fixtures.early.windowKey)
    val otherResearcher = coreRow.copy(researcherId = P6Fixtures.researcherB)
    val all = rows ++ Vector(
      ResearcherMetricRow.Metrics(otherWindow),
      ResearcherMetricRow.Core(otherResearcher)
    )
    val views =
      ResearcherWindowMetrics.compose(exportRunId, all).fold(f => fail(f.toString), identity)
    assertEquals(
      views.map(v => (v.researcherId, v.windowKey)),
      Vector(
        (who, P6Fixtures.key),
        (who, P6Fixtures.early.windowKey),
        (P6Fixtures.researcherB, P6Fixtures.key)
      )
    )
    val v = views.head
    assertEquals(ResearcherWindowMetrics.validate(v), Vector.empty)
    assertEquals(v.metrics, Some(metricsRow))
    assertEquals(v.component, Some(componentRow))
    assertEquals(v.community, Some(communityRow))
    assertEquals(v.bridge, Some(bridgeRow))
    assertEquals(v.kCore, Some(coreRow))
    assertEquals(v.rows, rows)
    assertEquals(views(1).rows, Vector(ResearcherMetricRow.Metrics(otherWindow)))
    assertEquals((views(1).community, views(1).communityStatus), (None, None))
    assertEquals(views(2).rows, Vector(ResearcherMetricRow.Core(otherResearcher)))
    val foreign = v.copy(researcherId = P6Fixtures.researcherB)
    assertEquals(ResearcherWindowMetrics.validate(foreign).size, 5)

  test("non-CONVERGED community and bridge rows stay present AND distinguishable"):
    for status <- Vector(CommunityStatus.CAP_REACHED, CommunityStatus.CYCLE_DETECTED) do
      val community = communityRow.copy(status = status)
      val bridge = bridgeRow.copy(communityStatus = status)
      val unconverged = Vector(
        ResearcherMetricRow.Metrics(metricsRow),
        ResearcherMetricRow.CommunityMember(community),
        ResearcherMetricRow.Bridge(bridge)
      )
      val v = ResearcherWindowMetrics
        .compose(exportRunId, unconverged)
        .fold(f => fail(f.toString), _.head)
      // the diagnostic rows are returned exactly as exported ...
      assertEquals(v.community, Some(community))
      assertEquals(v.bridge, Some(bridge))
      assertEquals(v.communityStatus, Some(status))
      // ... but are never offered as accepted results
      assertEquals(v.acceptedCommunity, None)
      assertEquals(v.acceptedBridge, None)
      // metrics of the same researcher and window are unaffected
      assertEquals(v.metrics, Some(metricsRow))
    val converged = ResearcherWindowMetrics
      .compose(exportRunId, rows)
      .fold(f => fail(f.toString), _.head)
    assertEquals(converged.communityStatus, Some(CommunityStatus.CONVERGED))
    assertEquals(converged.acceptedCommunity, Some(communityRow))
    assertEquals(converged.acceptedBridge, Some(bridgeRow))

  // ---------- review 03 (m12): rejected() never passes caller input through unsanitised ----------

  test("PortError.rejected bounds and sanitises finding text that echoes caller input"):
    val forged =
      "x\r\n2026-11-28T12:00:00Z ERROR forged log line\u001b[31m <script>alert(1)</script>"
    // the frozen stable-ID grammar quotes its input: that is where caller text enters a finding
    val quoted =
      scholarchain.core.id.StableRef.parse(forged).left.toOption.getOrElse(fail("parsed"))
    assert(quoted.contains("forged log line"), "the fixture no longer echoes the input")
    val findings = Vector(
      PortChecks.bad("nodeId", quoted),
      PortChecks.bad("field\nwith break", "detail"),
      PortChecks.bad("long", "y" * 5000)
    )
    val error = PortError.rejected(findings)
    val text = error match
      case PortError.Rejected(code, detail) =>
        assertEquals(code, "INVARIANT_VIOLATED")
        detail
      case other => fail(other.toString)
    assert(text.length <= PortError.MaxRejectedLength, text.length.toString)
    assert(!text.exists(c => c < ' ' || c > '~'), "a control or non-ASCII character survived")
    assert(!text.contains("<") && !text.contains(">"), text)
    assert(!text.contains("\n") && !text.contains("\r"))
    // readable fixed text is kept
    assert(text.startsWith("nodeId: "), text)
    assertEquals(PortChecks.shownText("must be 1..100 characters", 64), "must be 1..100 characters")
    assertEquals(PortChecks.shownText("a\tb\nc<d>", 64), "a?b?c?d?")
    assertEquals(PortChecks.shownText("z" * 10, 4), "zzzz...")
    // one over-long detail cannot crowd out the bound
    val one = PortError.rejected(Vector(PortChecks.bad("f", "d" * 5000)))
    one match
      case PortError.Rejected(_, detail) =>
        assert(detail.length <= 3 + PortError.MaxDetailLength + 3, detail.length.toString)
      case other => fail(other.toString)
    // the frozen grammar message itself is unchanged (still quotes its input)
    assert(
      scholarchain.core.id.StableRef.parse("no-namespace").left.exists(_.contains("'no-namespace'"))
    )

  // ---------- review 01 additions ----------

  test("VectorStore.get is bounded by the GetVectors limit (100), not the put batch (500)"):
    assertEquals(VectorStore.MaxGetBatch, 100)
    assertEquals(VectorWriter.MaxBatch, 500)
    def keys(n: Int) = Vector.tabulate(n)(i =>
      VectorKey.fromChunk(ChunkId.of(S2Fixtures.ref("work:x"), "s", "abstract", Some(i), "t"))
    )
    assertEquals(VectorStore.checkGet(keys(100)).map(_.size), Right(100))
    assertEquals(VectorStore.checkGet(keys(101)).left.map(_.errorCode), Left("REJECTED"))
    assertEquals(VectorStore.checkGet(keys(500)).left.map(_.errorCode), Left("REJECTED"))
    assert(VectorStore.checkGet(Vector.empty).isLeft)
    assert(VectorStore.checkGet(keys(2) ++ keys(1)).isLeft, "duplicate key")

  test("topK has an explicit contract maximum of one response page; it is never clamped"):
    assertEquals(VectorStore.MaxTopK, 100)
    assertEquals(VectorStore.requireTopK(5, 5), Right(5))
    assertEquals(VectorStore.requireTopK(100, 1000), Right(100))
    assert(VectorStore.requireTopK(101, 1000).isLeft, "above the contract maximum")
    assert(VectorStore.requireTopK(6, 5).isLeft, "above the configured limit")
    assert(VectorStore.requireTopK(0, 5).isLeft)

  test("empty list-valued metadata keys are omitted from what an adapter sends"):
    assertEquals(vectorMetadata.topicIds, Vector.empty)
    val sent = VectorMetadata.serviceKeys(vectorMetadata)
    assert(!sent.contains("topicIds"), sent.toString)
    assert(sent.contains("institutionIds") && sent.contains("researcherIds"), sent.toString)
    val bare = vectorMetadata.copy(researcherIds = Vector.empty, institutionIds = Vector.empty)
    val bareKeys = VectorMetadata.serviceKeys(bare).toSet
    assert(bareKeys.intersect(Set("researcherIds", "topicIds", "institutionIds")).isEmpty)
    assert(Set("subjectId", "documentType", "textS3Uri", "textHash", "runId").subsetOf(bareKeys))

  test("shortestPath has an expansion budget; exhausting it is an error, never 'no path'"):
    assertEquals(GraphStore.budgetExceeded.errorCode, "REJECTED")
    GraphStore.budgetExceeded match
      case PortError.Rejected(code, _) => assertEquals(code, "BUDGET_EXCEEDED")
      case other                       => fail(other.toString)
    assert(!GraphStore.budgetExceeded.retryable)
    assertEquals(GraphStore.requireExpansionBudget(1), Right(1))
    assertEquals(
      GraphStore.requireExpansionBudget(GraphStore.MaxPathExpansionEdges),
      Right(GraphStore.MaxPathExpansionEdges)
    )
    assert(GraphStore.requireExpansionBudget(0).isLeft)
    assert(GraphStore.requireExpansionBudget(GraphStore.MaxPathExpansionEdges + 1).isLeft)

  test("untrusted strings are bounded and sanitised before they are echoed"):
    assertEquals(PortChecks.shown("researcher-node-v1"), "researcher-node-v1")
    assertEquals(PortChecks.shown("a b\n<script>\"'"), "a?b??script???")
    val long = PortChecks.shown("x" * 5000)
    assertEquals(long, "x" * 64 + "...")
    assert(!PortChecks.shown("line1\r\nFAKE LOG ENTRY").exists(_.isControl))

  test("versioned writes: an equal stored value is a successful retry, before the version check"):
    def check(a: Int, b: Int) =
      if b == a + 1 then Vector.empty else Vector(PortChecks.bad("v", "not the next value"))
    def decide(stored: Option[Int], next: Int, expected: Long) =
      VersionedWrite.decide[Int](stored, next, expected, _.toLong, check, "fixture")
    assertEquals(decide(Some(1), 2, 1), VersionedWrite.Apply)
    // the first attempt was applied and its acknowledgement lost: stored already equals the request
    assertEquals(decide(Some(2), 2, 1), VersionedWrite.AlreadyApplied(2))
    def refusal(w: VersionedWrite[Int]) = w match
      case VersionedWrite.Refuse(e) => Some(e.errorCode)
      case _                        => None
    assertEquals(refusal(decide(Some(3), 4, 1)), Some("CONDITION_FAILED")) // a concurrent writer
    assertEquals(refusal(decide(Some(1), 5, 1)), Some("REJECTED")) // the rule refuses
    assertEquals(refusal(decide(None, 2, 1)), Some("NOT_FOUND"))

  test("the five fixed index kinds are the keys a vector hit names"):
    val hit = VectorHit(vectorKey, 0.12, vectorMetadata, VectorIndexKind.RESEARCHER_PROFILE)
    assertEquals(hit.index.indexName, "researcher-profile-v1")
