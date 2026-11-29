package scholarchain.storage.neptune

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.config.{S3LayoutConfig, S3LocationConfig}
import scholarchain.core.enums.DataScope
import scholarchain.core.id.Hashing
import scholarchain.core.json.Wire
import scholarchain.storage.load.{GraphEmit, GraphParams, GraphValidator}
import scholarchain.storage.neptune.NeptuneGraphModel as M
import scholarchain.storage.testkit.{CsvReader, LoadFixture, MemoryRows, Samples}
import scholarchain.storage.testkit.TestKit.right

class GremlinCsvSuite extends munit.FunSuite:
  private val Nasty =
    "comma, \"quote\", semi;colon, back\\slash, line\nbreak, café 漢字 😀 "

  test("headers are exactly the Gremlin CSV headers of the model") {
    assertEquals(
      M.Researcher.csvHeader,
      Vector(
        "~id",
        "~label",
        "researcherId:String(single)",
        "displayName:String(single)",
        "normalizedName:String(single)",
        "identityStatus:String(single)",
        "identityConfidence:Double(single)",
        "memberMentionCount:Long(single)",
        "policyVersion:String(single)",
        "sourceExportRunId:String(single)",
        "record:String(single)"
      )
    )
    assertEquals(
      M.CoauthoredWith.csvHeader,
      Vector(
        "~id",
        "~from",
        "~to",
        "~label",
        "edgeId:String",
        "researcherA:String",
        "researcherB:String",
        "windowKey:String",
        "jointPublicationCount:Long",
        "firstCollaborationYear:Int",
        "lastCollaborationYear:Int",
        "supportRef:String",
        "graphCompleteness:String",
        "policyVersion:String",
        "sourceExportRunId:String",
        "record:String"
      )
    )
    assertEquals(
      M.SupportedBy.csvHeader,
      Vector(
        "~id",
        "~from",
        "~to",
        "~label",
        "edgeId:String",
        "workId:String",
        "sourceExportRunId:String"
      )
    )
    assertEquals(M.GraphRun.csvHeader(6), "scratchCandidate:Bool(single)")
    M.Vertices.foreach { d =>
      assertEquals(d.csvHeader.take(2), Vector("~id", "~label"))
      assert(d.csvHeader.drop(2).forall(_.endsWith("(single)")), d.label)
    }
  }

  test("no edge file has an array column or a cardinality; every type is a scalar loader type") {
    val scalar = Set("String", "Int", "Long", "Double", "Bool")
    M.Edges.foreach { d =>
      assertEquals(d.csvHeader.take(4), Vector("~id", "~from", "~to", "~label"))
      d.csvHeader.drop(4).foreach { h =>
        assert(!h.contains("[]") && !h.contains("("), s"${d.label} $h")
        assert(scalar(h.split(':')(1)), s"${d.label} $h")
      }
    }
    assert(
      GraphEmit.Groups
        .filter(_.kind == GraphEmit.EdgeKind)
        .forall(_.header.forall(!_.contains("[]")))
    )
  }

  test(
    "RFC 4180 quoting: only fields that need it are quoted, quotes are doubled, nothing else changes"
  ) {
    assertEquals(GremlinCsv.field("plain"), "plain")
    assertEquals(GremlinCsv.field("semi;colon"), "semi;colon")
    assertEquals(GremlinCsv.field("back\\slash"), "back\\slash")
    assertEquals(GremlinCsv.field("a,b"), "\"a,b\"")
    assertEquals(GremlinCsv.field("say \"hi\""), "\"say \"\"hi\"\"\"")
    assertEquals(GremlinCsv.field("two\nlines"), "\"two\nlines\"")
    assertEquals(GremlinCsv.field(" padded "), "\" padded \"")
    assertEquals(GremlinCsv.field(""), "")
    assertEquals(GremlinCsv.line(Vector("a", "b,c", "")), "a,\"b,c\",\n")
    assertEquals(
      CsvReader.parse(GremlinCsv.line(Vector(Nasty, "", "x"))),
      Vector(Vector(Nasty, "", "x"))
    )
  }

  test("typed values: plain decimals, whole numbers, true / false") {
    assertEquals(GremlinCsv.value(PropValue.Real(0.98)), "0.98")
    assertEquals(GremlinCsv.value(PropValue.Real(1.0e-7)), "0.00000010")
    assertEquals(GremlinCsv.value(PropValue.Real(1.0)), "1.0")
    assert(!GremlinCsv.value(PropValue.Real(1.0e22)).contains("E"))
    assertEquals(GremlinCsv.value(PropValue.Whole(Long.MaxValue)), "9223372036854775807")
    assertEquals(GremlinCsv.value(PropValue.Flag(true)), "true")
    assertEquals(GremlinCsv.value(PropValue.Flag(false)), "false")
    Vector(0.98, 1.0e-7, 0.625, 1.0e22, 123456.789).foreach { d =>
      assertEquals(GremlinCsv.number(d).toDouble, d)
    }
  }

  test("round trip: a vertex and an edge with hostile text come back as the same model rows") {
    val researcher = right(M.work(Samples.workNode(Samples.workIds(0)).copy(title = Nasty.trim)))
    val file = GremlinCsv
      .files(
        "vertex",
        M.Work.label,
        M.Work.csvHeader,
        Vector(GremlinCsv.vertexLine(M.Work, researcher).getBytes(UTF_8)),
        1 << 20,
        gzip = false
      )
      .head
    assertEquals(
      CsvReader.vertices(M.Work, CsvReader.text(file.bytes, gzip = false)),
      Vector(researcher)
    )
    // the record is JSON: its quotes are doubled and its backslashes are verbatim in the file
    val text = new String(file.bytes, UTF_8)
    assert(text.contains("\"\"schemaVersion\"\""))
    assert(text.contains("\\\\slash"), "the JSON escape of a backslash is kept byte for byte")
    val edge = right(M.coauthoredWith(LoadFixture.edges.head))
    val edgeText = GremlinCsv
      .headerLine(M.CoauthoredWith.csvHeader) + GremlinCsv.edgeLine(M.CoauthoredWith, edge)
    assertEquals(CsvReader.edges(M.CoauthoredWith, edgeText), Vector(edge))
  }

  test("optional values are empty fields and come back absent") {
    val work = right(M.work(Samples.workNode(Samples.workIds(0), year = None).copy(venueId = None)))
    assert(!work.props.contains("year") && !work.props.contains("venueId"))
    val line = GremlinCsv.vertexLine(M.Work, work)
    val fields = CsvReader.parse(line).head
    assertEquals(fields(M.Work.csvHeader.indexOf("year:Int(single)")), "")
    assertEquals(fields(M.Work.csvHeader.indexOf("venueId:String(single)")), "")
    assertEquals(
      CsvReader.vertices(M.Work, GremlinCsv.headerLine(M.Work.csvHeader) + line),
      Vector(work)
    )
  }

  test("the whole fixture graph round-trips through the files of every label") {
    val rows = MemoryRows(LoadFixture.data)
    val validation = right(
      GraphValidator.validate(
        rows,
        GraphParams(Samples.loadRun, Samples.exportRun, true, DataScope.SYNTHETIC_FIXTURE)
      )
    )
    GraphEmit.Groups.foreach { group =>
      val (lines, stats) = right(GraphEmit.lines(group, rows, validation))
      val files = GremlinCsv.files(
        group.kind,
        group.label,
        group.header,
        GremlinCsv.sorted(lines).map(_._2),
        1 << 20,
        gzip = false
      )
      assertEquals(files.map(_.rows).sum, lines.size.toLong)
      assertEquals(stats.rows, lines.size.toLong)
      val ids = files.flatMap { f =>
        val text = CsvReader.text(f.bytes, gzip = false)
        if group.kind == GraphEmit.VertexKind then
          val d = M.Vertices.find(_.label == group.label).get
          val back = CsvReader.vertices(d, text)
          back.foreach(r => assert(M.check(r).isRight, r.id))
          back.map(_.id)
        else
          val d = M.Edges.find(_.label == group.label).get
          val back = CsvReader.edges(d, text)
          back.foreach(r => assert(M.check(r).isRight, r.id))
          back.map(_.id)
      }
      assertEquals(ids, lines.map(_._1).sorted, group.label)
    }
  }

  test("files: deterministic names and bytes, a size bound, a header in every file, gzip") {
    val lines = (1 to 10).toVector.map(i =>
      GremlinCsv.line(Vector(f"id-$i%02d", "Venue", "x" * 50)).getBytes(UTF_8)
    )
    val header = Vector("~id", "~label", "name:String(single)")
    val one = GremlinCsv.files("vertex", "Venue", header, lines, 1 << 20, gzip = false)
    assertEquals(one.map(_.name), Vector("vertex-Venue-00001.csv"))
    assertEquals(one.head.rows, 10L)
    assertEquals(one.head.sha256Hex, Hashing.sha256Hex(one.head.bytes))
    val again = GremlinCsv.files("vertex", "Venue", header, lines, 1 << 20, gzip = false)
    assertEquals(again.map(_.sha256Hex), one.map(_.sha256Hex))
    val split = GremlinCsv.files("vertex", "Venue", header, lines, 200, gzip = false)
    assert(split.size > 1)
    assertEquals(
      split.map(_.name).take(2),
      Vector("vertex-Venue-00001.csv", "vertex-Venue-00002.csv")
    )
    assertEquals(split.map(_.rows).sum, 10L)
    split.foreach { f =>
      assert(new String(f.bytes, UTF_8).startsWith("~id,~label,name:String(single)\n"))
      assert(f.bytes.length <= 200 || f.rows == 1)
    }
    assertEquals(
      GremlinCsv.files("vertex", "Venue", header, Vector.empty, 200, gzip = false),
      Vector.empty
    )
    val zipped = GremlinCsv.files("edge", "AUTHORED", header, lines, 1 << 20, gzip = true)
    assertEquals(zipped.map(_.name), Vector("edge-AUTHORED-00001.csv.gz"))
    assertEquals(CsvReader.text(zipped.head.bytes, gzip = true), new String(one.head.bytes, UTF_8))
    assertEquals(
      GremlinCsv.files("edge", "AUTHORED", header, lines, 1 << 20, gzip = true).head.sha256Hex,
      zipped.head.sha256Hex
    )
    val unordered = Vector("b" -> Array[Byte](2), "a" -> Array[Byte](1), "é" -> Array[Byte](3))
    assertEquals(GremlinCsv.sorted(unordered).map(_._1), Vector("a", "b", "é"))
  }

  test("statistics count what a live loader would have to accept") {
    val researcher = right(M.work(Samples.workNode(Samples.workIds(0)).copy(title = Nasty.trim)))
    val s = GremlinCsv.Stats().plus(researcher.props).plus(Map("name" -> PropValue.Str("")))
    assertEquals(s.rows, 2L)
    assertEquals(s.emptyStrings, 1L)
    assert(s.valuesWithBackslash >= 1 && s.valuesWithSemicolon >= 1 && s.valuesWithNonAscii >= 1)
    assert(s.valuesWithLineBreak >= 1)
    val record = researcher.props(M.Record) match
      case PropValue.Str(v) => v
      case _                => ""
    assertEquals(s.maxRecordBytes, record.getBytes(UTF_8).length)
  }

  // ---------------------------------------------------------------- loader request and manifest

  private val settings = BulkLoadSettings(
    Some("s3://sample-load/graph/"),
    Some("arn:aws:iam::000000000000:role/sample-neptune-loader"),
    Some("us-east-2")
  )

  test("the loader request has the documented keys and the chosen values") {
    val json = LoaderRequest.json(settings, "runs/run-x/neptune/csv/")
    assertEquals(
      ujson.write(json),
      """{"source":"s3://sample-load/graph/runs/run-x/neptune/csv/","format":"csv",""" +
        """"iamRoleArn":"arn:aws:iam::000000000000:role/sample-neptune-loader","region":"us-east-2",""" +
        """"failOnError":"TRUE","parallelism":"MEDIUM","updateSingleCardinalityProperties":"FALSE",""" +
        """"queueRequest":"FALSE"}"""
    )
    val placeholder = LoaderRequest.json(BulkLoadSettings.Placeholders, "runs/run-x/neptune/csv/")
    assertEquals(
      placeholder("source").str,
      "<UNSET:neptune.bulkLoadS3Prefix>runs/run-x/neptune/csv/"
    )
    assertEquals(placeholder("iamRoleArn").str, "<UNSET:neptune.loaderRoleArn>")
    assertEquals(placeholder("region").str, "<UNSET:application.region>")
    assert(settings.complete && !BulkLoadSettings.Placeholders.complete)
  }

  test("settings from configuration require the loader keys and the graph area as the prefix") {
    import scholarchain.core.config.*
    val loaded = ScholarChainConfig(
      configVersion = 1,
      application = ApplicationConfig("test", "us-east-2"),
      storage = StorageConfig("sample-raw", "sample-curated", "sample-graph", "sample-rag", None),
      neptune = NeptuneConfig("neptune.emulator.test", 8182, 3000, iamAuth = Some(true)),
      s3Vectors = S3VectorsConfig("sample-vectors", VectorIndexes("a", "b", "c", "d", "e")),
      entityResolution = EntityResolutionConfig("er-v1", 0.9, 0.1, 0.4, 0.6),
      retrieval = RetrievalConfig(20, 10, 1000, "fusion-v1"),
      models = ModelsConfig("sample-embed", "sample-synthesis", "sample-verification"),
      operations = OperationsConfig(1000, 1, 1),
      graph = GraphConfig(Vector.empty, "participation", Map.empty, 5),
      ingestion = IngestionConfig(50, 1900, 50),
      blocking = BlockingConfig("blocking-v1", 100, 50),
      secretRefs = Map.empty
    )
    assertEquals(BulkLoadSettings.fromConfig(loaded).left.toOption.nonEmpty, true)
    def at(prefix: String) = S3LocationConfig("sample-load", prefix)
    val layout = S3LayoutConfig(
      at("raw/"),
      at("curated/"),
      at("graph/"),
      at("semantic-context/"),
      at("reports/"),
      at("logs/")
    )
    val configured = loaded.copy(
      storage = loaded.storage.copy(layout = Some(layout)),
      neptune = loaded.neptune.copy(
        bulkLoadS3Prefix = Some("s3://sample-load/graph/"),
        loaderRoleArn = Some("arn:aws:iam::000000000000:role/sample-neptune-loader")
      )
    )
    assertEquals(
      BulkLoadSettings.fromConfig(configured),
      Right(settings.copy(region = Some(loaded.application.region)))
    )
    val elsewhere = configured.copy(neptune =
      configured.neptune.copy(bulkLoadS3Prefix = Some("s3://other/graph/"))
    )
    assert(BulkLoadSettings.fromConfig(elsewhere).isLeft)
  }

  private def manifest(files: Vector[BulkLoadFile]): NeptuneBulkLoadManifest =
    NeptuneBulkLoadManifest(
      dryRun = true,
      scratchCandidate = true,
      dataScope = DataScope.SYNTHETIC_FIXTURE,
      loadStatus = NeptuneBulkLoadManifest.PreparedNotSubmitted,
      reloadIdempotency = NeptuneBulkLoadManifest.Unverified,
      bulkLoadId = NeptuneBulkLoadManifest.idOf(Samples.exportRun, "a" * 64, files),
      readSideStatus = NeptuneBulkLoadManifest.ReadSideUnverified,
      graphRunId = M.graphContentRunId(Samples.exportRun, "a" * 64),
      loadRunId = Samples.loadRun,
      sourceExportRunId = Samples.exportRun,
      sourceExportManifestSha256 = "b" * 64,
      exchangeRunId = Samples.converterRun,
      exchangeManifestSha256 = "a" * 64,
      policyVersion = Samples.Policy,
      windows = Vector(Samples.early, Samples.late),
      csvDialect = GremlinCsv.Dialect,
      csvPrefixUri = "s3://sample-load/graph/runs/run-x/neptune/csv/",
      files = files,
      totals = Vector(
        BulkLoadLabelTotal("vertex", "Venue", 2, 1, 120, 90, 0, 0, 0, 0, 0),
        BulkLoadLabelTotal("vertex", "Topic", 0, 0, 0, 0, 0, 0, 0, 0, 0)
      ),
      checks = Vector(
        BulkLoadCheck("vertex-ids-unique", "FAIL", 2, 0),
        BulkLoadCheck("published-in-venue-exists", "WARN", 8, 4)
      ),
      worksWithVenueId = 8,
      worksWithoutVenueId = 0,
      worksWithVenueIdButNoVenueRow = 4,
      loaderRequestJson =
        ujson.write(LoaderRequest.json(BulkLoadSettings.Placeholders, "runs/run-x/neptune/csv/")),
      loaderRequestComplete = false,
      provenance = Samples.loadProvenance.copy(step = "storage.load.neptune-csv")
    )

  private val file =
    BulkLoadFile("vertex-Venue-00001.csv", "vertex", "Venue", 2, 120, "c" * 64, gzip = false)

  test("the bulk-load manifest round-trips, states its flags first and never claims a load") {
    val m = manifest(Vector(file))
    val line = right(Wire.encode(m))
    assert(
      line.startsWith(
        """{"schemaVersion":"neptune-bulk-load-manifest-v1","dryRun":true,"scratchCandidate":true,""" +
          """"dataScope":"SYNTHETIC_FIXTURE","loadStatus":"PREPARED_NOT_SUBMITTED","reloadIdempotency":"UNVERIFIED",""" +
          """"readSideStatus":"openCypher templates UNVERIFIED against Neptune""""
      ),
      line.take(200)
    )
    assertEquals(Wire.decode[NeptuneBulkLoadManifest](line), Right(m))
    assertEquals(m.totalRows, 2L)
    assertEquals(m.totalBytes, 120L)
    assert(m.bulkLoadId.startsWith("neptune-bulk-load:v1:"))
  }

  test("the bulk-load ID names the sources and the exact file bytes") {
    val id = NeptuneBulkLoadManifest.idOf(Samples.exportRun, "a" * 64, Vector(file))
    assertEquals(NeptuneBulkLoadManifest.idOf(Samples.exportRun, "a" * 64, Vector(file)), id)
    assertNotEquals(
      NeptuneBulkLoadManifest
        .idOf(Samples.exportRun, "a" * 64, Vector(file.copy(sha256Hex = "d" * 64))),
      id
    )
    assertNotEquals(NeptuneBulkLoadManifest.idOf(Samples.otherRun, "a" * 64, Vector(file)), id)
    assertNotEquals(NeptuneBulkLoadManifest.idOf(Samples.exportRun, "e" * 64, Vector(file)), id)
  }

  test(
    "an inconsistent manifest is not encodable: totals, hashes, status, failed checks, request"
  ) {
    val m = manifest(Vector(file))
    def rejected(x: NeptuneBulkLoadManifest) = Wire.encode(x).isLeft
    assert(rejected(m.copy(loadStatus = "LOAD_COMPLETED")))
    assert(rejected(m.copy(reloadIdempotency = "VERIFIED")))
    assert(
      rejected(m.copy(files = Vector(file.copy(rows = 3)))),
      "the ID and the totals name the files"
    )
    assert(rejected(m.copy(totals = m.totals.take(0))))
    assert(rejected(m.copy(bulkLoadId = "neptune-bulk-load:v1:" + "0" * 64)))
    assert(rejected(m.copy(checks = Vector(BulkLoadCheck("edge-ids-unique", "FAIL", 3, 1)))))
    assert(
      rejected(m.copy(loaderRequestComplete = true)),
      "placeholders are not a complete request"
    )
    assert(rejected(m.copy(loaderRequestJson = "[]")))
    assert(rejected(m.copy(csvPrefixUri = "s3://sample-load/graph")))
    assert(rejected(m.copy(loadRunId = Samples.exportRun)))
    assert(rejected(m.copy(graphRunId = Samples.loadRun)), "the graph run is the CONTENT id")
    assert(rejected(m.copy(readSideStatus = "VERIFIED")), "the read side is never called verified")
    assertEquals(m.readSideStatus, "openCypher templates UNVERIFIED against Neptune")
  }

  test(
    "the graph content id depends on the export run and the exchange manifest, on nothing else"
  ) {
    val id = M.graphContentRunId(Samples.exportRun, "a" * 64)
    assertEquals(M.graphContentRunId(Samples.exportRun, "a" * 64), id)
    assertNotEquals(M.graphContentRunId(Samples.exportRun, "b" * 64), id)
    assertNotEquals(M.graphContentRunId(Samples.otherRun, "a" * 64), id)
    assert(scholarchain.core.id.RunId.parse(id.value).isRight, id.value)
    assertNotEquals(id, Samples.exportRun)
  }

  test("the model fingerprint is a stable digest; endpoint labels follow the handoff descriptor") {
    assert(M.fingerprint.matches("[0-9a-f]{64}"))
    assertEquals(M.fingerprint, M.fingerprint)
    assertEquals(M.HasTopic.fromLabels, Vector("Work"))
    assertEquals(M.AffiliatedWith.fromLabels, Vector("Researcher"))
  }
