package scholarchain.core.p7

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.{P6Fixtures, RepairFixtures, S2Fixtures, ScaleFixtures, UpstreamFixtures}
import scholarchain.core.P7Fixtures.*
import scholarchain.core.enums.{DataScope, LoadCompression, ResearcherMetricKind}
import scholarchain.core.id.Hashing
import scholarchain.core.json.Wire
import scholarchain.core.model.*
import scholarchain.core.validation.FindingCode

/** The load-exchange contract (`load-exchange-manifest-v1`, row encoding `wire-line-v1`): manifest
  * rules, the cross-check against the real J5 export manifest, row canonicalisation and content
  * verification.
  */
class LoadExchangeSuite extends munit.FunSuite:

  private def rejected(m: LoadExchangeManifest): Boolean = Wire.encode(m).isLeft
  private def withTable(f: LoadExchangeTable => LoadExchangeTable): LoadExchangeManifest =
    exchangeManifest.copy(tables = Vector(f(researcherTable), metricsTable))
  private def withFile(f: LoadFileRef => LoadFileRef): LoadExchangeManifest =
    withTable(t => t.copy(files = t.files.map(f)))

  // ---------- manifest rules ----------

  test("the fixture manifest is valid and names its row encoding and source"):
    assertEquals(LoadExchangeManifest.validate(exchangeManifest), Vector.empty)
    assertEquals(exchangeManifest.rowEncoding, LoadExchangeRows.RowEncoding)
    assertEquals(LoadExchangeRows.RowEncoding, "wire-line-v1")
    assertEquals(LoadExchangeManifest.SourceSchemaVersion, "export-manifest-v2")
    assertEquals(LoadExchangeManifest.FileName, "load-exchange-manifest.json")
    assertEquals(exchangeManifest.table("researcher_node"), Some(researcherTable))
    assertEquals(exchangeManifest.table("no_such_table"), None)

  test("manifest-level rules: new run, source binding, encoding, tables, provenance"):
    val bad = Vector(
      exchangeManifest.copy(sourceExportRunId = converterRunId),
      exchangeManifest.copy(sourceExportManifestSha256 = "C" * 64),
      exchangeManifest.copy(sourceExportManifestSha256 = "sha256:" + "c" * 64),
      exchangeManifest.copy(sourceExportManifestSchemaVersion = "export-manifest-v1"),
      exchangeManifest.copy(rowEncoding = "parquet"),
      exchangeManifest.copy(rowEncoding = "load-export-v1"),
      exchangeManifest.copy(tables = Vector.empty),
      exchangeManifest.copy(tables = Vector(researcherTable, researcherTable)),
      exchangeManifest.copy(provenance = converterProvenance.copy(runId = loadRunId)),
      exchangeManifest.copy(provenance = converterProvenance.copy(inputRunIds = Vector(loadRunId))),
      exchangeManifest.copy(provenance = converterProvenance.copy(step = "Not A Step"))
    )
    bad.foreach(m => assert(rejected(m), m.toString.take(200)))

  test("table rules: name, known row schema, columns of that schema, digest, counts"):
    val bad = Vector(
      withTable(_.copy(tableName = "Researcher-Node")),
      withTable(_.copy(rowSchemaVersion = "researcher-node-v2")), // no core codec
      withTable(_.copy(rowSchemaVersion = "work-node-v1")), // columns of another record
      withTable(t => t.copy(columns = t.columns.dropRight(1))),
      withTable(t => t.copy(columns = t.columns.reverse)),
      withTable(t => t.copy(columns = t.columns.map(c => c.copy(nullable = !c.nullable)))),
      withTable(t => t.copy(columns = t.columns :+ t.columns.head)),
      withTable(_.copy(pathOnlyColumns = Vector("windowPartition"))), // not a column
      withTable(t =>
        t.copy(pathOnlyColumns = Vector("displayName"))
      ), // a record field is not path-only
      withTable(_.copy(rowCount = -1)),
      withTable(_.copy(rowCount = 2)), // != sum of the files' lines
      withTable(_.copy(logicalContentDigestVersion = "logical-content-v1")),
      withTable(_.copy(logicalContentDigest = "a" * 64)),
      withTable(_.copy(files = Vector.empty)) // rowCount 1 without a file
    )
    bad.foreach(m => assert(rejected(m), m.tables.head.toString.take(200)))
    // an empty table needs no file
    val empty = withTable(
      _.copy(rowCount = 0, files = Vector.empty, logicalContentDigest = digestOf(Vector.empty))
    )
    assertEquals(LoadExchangeManifest.validate(empty), Vector.empty)

  test("path-only partition columns are listed but are not line fields"):
    assertEquals(metricsTable.pathOnlyColumns, Vector("windowPartition"))
    assertEquals(metricsTable.columns.last.name, "windowPartition")
    assertEquals(metricsTable.lineColumns.map(_.name), CollaborationMetrics.columns.names)
    assert(!metricsLines.head.contains("windowPartition"))
    assert(metricsLines.head.contains(s""""windowKey":"${P6Fixtures.key.value}""""))

  test("file rules: safe relative path under the table, suffix = compression, counts, SHA-256"):
    val bad = Vector(
      withFile(_.copy(path = "/researcher_node/part-00000.jsonl")),
      withFile(_.copy(path = "researcher_node/../work_node/part-00000.jsonl")),
      withFile(_.copy(path = "other_table/part-00000.jsonl")),
      withFile(_.copy(path = "part-00000.jsonl")),
      withFile(_.copy(path = "researcher_node/windowPartition=window%3Ax/part-00000.jsonl")),
      withFile(_.copy(path = "researcher_node/part-00000.parquet")),
      withFile(_.copy(path = "researcher_node/part-00000.jsonl.gz")), // suffix says gzip
      withFile(_.copy(compression = LoadCompression.GZIP)), // compression says gzip
      withFile(_.copy(sizeBytes = -1)),
      withFile(_.copy(sizeBytes = 0)), // a file with a line is not empty
      withFile(_.copy(lines = -1)),
      withFile(_.copy(sha256Hex = "9b2cf535f27731c974343645a3985328")), // an ETag
      withFile(_.copy(sha256Hex = "sha256:" + "a" * 64))
    )
    bad.foreach(m => assert(rejected(m), m.tables.head.files.toString))
    val gz = withFile(
      _.copy(path = "researcher_node/part-00000.jsonl.gz", compression = LoadCompression.GZIP)
    )
    assertEquals(LoadExchangeManifest.validate(gz), Vector.empty)
    assertEquals(LoadFileRef.suffixOf(LoadCompression.NONE), ".jsonl")
    assertEquals(LoadFileRef.suffixOf(LoadCompression.GZIP), ".jsonl.gz")

  test("a file path is listed once in the whole manifest; the manifest is never a data file"):
    val shared = exchangeManifest.copy(tables =
      Vector(
        researcherTable,
        researcherTable.copy(tableName = "researcher_node_copy")
      )
    )
    assert(LoadExchangeManifest.validate(shared).exists(_.detail.contains("duplicate file path")))
    val split = withTable(t =>
      t.copy(files =
        Vector(
          t.files.head,
          t.files.head.copy(path = "researcher_node/part-00001.jsonl", lines = 0, sizeBytes = 0)
        )
      )
    )
    assertEquals(
      LoadExchangeManifest.validate(split),
      Vector.empty,
      "an empty second file is valid"
    )

  test("compression tokens are none | gzip on the wire; anything else is rejected"):
    val g = ujson.read(golden("load-exchange-manifest-v1"))
    assertEquals(g("tables")(0)("files")(0)("compression").str, "none")
    g("tables")(0)("files")(0)("compression") = "zstd"
    assertEquals(
      Wire.decode[LoadExchangeManifest](ujson.write(g)).left.map(_.map(_.code)),
      Left(Vector(FindingCode.UNKNOWN_ENUM_VALUE))
    )
    assertEquals(LoadCompression.values.map(_.token).toVector, Vector("none", "gzip"))
    assertEquals(LoadCompression.fromToken("gzip"), Some(LoadCompression.GZIP))
    assertEquals(LoadCompression.fromToken("GZIP"), None)

  // ---------- the real J5 export manifest ----------

  test("the J5 export manifest fixture is the accepted bytes (SHA-256) and decodes"):
    assertEquals(Hashing.sha256Hex(j5Bytes), J5ManifestSha256)
    assertEquals(j5Export.tables.size, 38)
    assertEquals(j5Export.scratchCandidate, true)
    assertEquals(j5Export.dataScope, DataScope.REAL_SAMPLE)
    assertEquals(j5Export.runId.value, "run-6cb0853e-508d-4cc9-bb41-bd4c56c1356b")

  test("EVERY exported table has a core row codec whose columns equal the export's line columns"):
    assertEquals(j5Export.tables.map(_.schemaVersion).distinct.size, 36)
    assertEquals(LoadExchangeRows.supported.size, 36)
    assertEquals(j5Export.tables.map(_.schemaVersion).toSet, LoadExchangeRows.supported.toSet)
    for t <- j5Export.tables do
      val schema = LoadExchangeRows.schemaOf(t.schemaVersion).getOrElse(fail(t.tableName))
      val pathOnly = if t.partitionKeysPathOnly then t.partitionKeys else Vector.empty
      assertEquals(
        t.columns.filterNot(c => pathOnly.contains(c.name)),
        ExportColumn.fromSchema(schema),
        t.tableName
      )

  test("an exchange of ALL 38 J5 tables validates and cross-checks against the source manifest"):
    val all = exchangeManifest.copy(
      sourceExportRunId = j5Export.runId,
      sourceExportManifestSha256 = J5ManifestSha256,
      scratchCandidate = j5Export.scratchCandidate,
      dataScope = j5Export.dataScope,
      // empty J5 tables need no file; the others get one synthetic file reference each
      tables = j5Export.tables.map { t =>
        val e = exchangeTableOf(t)
        if t.rowCount == 0 then e
        else
          e.copy(files =
            Vector(
              LoadFileRef(
                s"${t.tableName}/part-00000.jsonl.gz",
                1,
                "f" * 64,
                t.rowCount,
                LoadCompression.GZIP
              )
            )
          )
      },
      provenance = converterProvenance.copy(inputRunIds = Vector(j5Export.runId))
    )
    assertEquals(LoadExchangeManifest.validate(all), Vector.empty)
    assertEquals(LoadExchangeManifest.crossCheck(all, j5Export, J5ManifestSha256), Vector.empty)
    assertEquals(Wire.encode(all).flatMap(Wire.decode[LoadExchangeManifest](_)), Right(all))
    // empty tables carry the empty-content digest of the source
    val emptyDigest = digestOf(Vector.empty)
    val emptyTables = all.tables.filter(_.rowCount == 0)
    assertEquals(
      emptyTables.map(_.tableName).toSet,
      Set(
        "capped_work",
        "author_mention_node",
        "integrity_violation",
        "topic",
        "has_topic",
        "has_topic_evidence"
      )
    )
    emptyTables.foreach(t => assertEquals(t.logicalContentDigest, emptyDigest, t.tableName))

  test("any subset of the export is a valid exchange: the three descriptor selections"):
    val neptune = Vector(
      "researcher_node",
      "work_node",
      "author_mention_node",
      "authored_edge",
      "coauthored_with",
      "venue",
      "institution",
      "affiliated_with",
      "topic",
      "has_topic",
      "coauthor_edge_support",
      "affiliated_with_evidence",
      "has_topic_evidence",
      "mention_resolution",
      "mention_decision_link",
      "authorship_affiliation",
      "window_definition"
    )
    val dynamo = ResearcherMetricKind.values.toVector.map(_.tableName) ++
      Vector("community", "component_summary", "window_definition")
    val vectors =
      Vector("semantic_summary", "community", "path_evidence", "researcher_node", "work_node")
    for names <- Vector(neptune, dynamo, vectors) do
      val tables = names.map(n => j5Export.tables.find(_.tableName == n).getOrElse(fail(n)))
      val subset = exchangeManifest.copy(
        sourceExportRunId = j5Export.runId,
        sourceExportManifestSha256 = J5ManifestSha256,
        dataScope = j5Export.dataScope,
        tables = tables.map(t =>
          exchangeTableOf(t).copy(rowCount = 0, logicalContentDigest = t.logicalContentDigest)
        ),
        provenance = converterProvenance.copy(inputRunIds = Vector(j5Export.runId))
      )
      // structure is valid for any subset; the row counts deliberately differ from the source here
      assertEquals(LoadExchangeManifest.validate(subset), Vector.empty)
    ResearcherMetricKind.values.foreach { k =>
      val t = j5Export.tables.find(_.tableName == k.tableName).getOrElse(fail(k.tableName))
      assertEquals(t.schemaVersion, k.rowSchemaVersion)
      assertEquals(ResearcherMetricKind.fromTableName(k.tableName), Some(k))
    }

  test("crossCheck reports every difference from the source manifest"):
    val t = j5Export.tables.find(_.tableName == "researcher_node").get
    val base = exchangeManifest.copy(
      sourceExportRunId = j5Export.runId,
      sourceExportManifestSha256 = J5ManifestSha256,
      scratchCandidate = true,
      dataScope = DataScope.REAL_SAMPLE,
      tables = Vector(exchangeTableOf(t))
    )
    assertEquals(LoadExchangeManifest.crossCheck(base, j5Export, J5ManifestSha256), Vector.empty)
    def fields(m: LoadExchangeManifest, sha: String = J5ManifestSha256) =
      LoadExchangeManifest.crossCheck(m, j5Export, sha).map(_.field)
    def table(f: LoadExchangeTable => LoadExchangeTable) =
      base.copy(tables = Vector(f(exchangeTableOf(t))))
    assertEquals(fields(base, "0" * 64), Vector("sourceExportManifestSha256"))
    assertEquals(fields(base.copy(sourceExportRunId = exportRunId)), Vector("sourceExportRunId"))
    // a scratch candidate can never be presented as accepted, nor a real sample as a fixture
    assertEquals(fields(base.copy(scratchCandidate = false)), Vector("scratchCandidate"))
    assertEquals(fields(base.copy(dataScope = DataScope.SYNTHETIC_FIXTURE)), Vector("dataScope"))
    assertEquals(fields(table(_.copy(tableName = "not_exported"))), Vector("tables[0].tableName"))
    assertEquals(
      fields(table(_.copy(rowSchemaVersion = "work-node-v1"))),
      Vector("tables[0].rowSchemaVersion")
    )
    assertEquals(fields(table(_.copy(rowCount = t.rowCount - 1))), Vector("tables[0].rowCount"))
    assertEquals(
      fields(table(_.copy(logicalContentDigest = "sha256:" + "0" * 64))),
      Vector("tables[0].logicalContentDigest")
    )
    assertEquals(
      fields(table(x => x.copy(columns = x.columns.reverse))),
      Vector("tables[0].columns")
    )
    val windowed = j5Export.tables.find(_.tableName == "k_core").get
    val dropped =
      base.copy(tables = Vector(exchangeTableOf(windowed).copy(pathOnlyColumns = Vector.empty)))
    assertEquals(fields(dropped), Vector("tables[0].pathOnlyColumns"))

  // ---------- rows ----------

  test("a line is the canonical Wire line of the row's core record"):
    val line = researcherLines.head
    assertEquals(Wire.encode(P6Fixtures.researcherNode), Right(line))
    assertEquals(LoadExchangeRows.canonicalLine("researcher-node-v1", line), Right(line))
    assertEquals(LoadExchangeRows.checkLine("researcher-node-v1", line), Right(()))
    assert(line.startsWith("""{"schemaVersion":"researcher-node-v1","researcherId":"""))
    assert(!line.contains("\n") && !line.contains(": "))
    // provenance is the row's own: the export run, never the converter run
    assertEquals(ujson.read(line)("provenance")("runId").str, exportRunId.value)

  test("canonicalLine accepts any key order and null for a null column, and normalises both"):
    val work = P6Fixtures.workNode.copy(year = None, venueId = None)
    val canonical = lines(Vector(work)).head
    assert(!canonical.contains("\"year\"") && !canonical.contains("null"), canonical)
    val obj = ujson.read(canonical).obj
    val shuffled = ujson.Obj.from(obj.toVector.reverse)
    shuffled("year") = ujson.Null
    shuffled("venueId") = ujson.Null
    val loose = ujson.write(shuffled, indent = 2)
    assertNotEquals(loose, canonical)
    assertEquals(LoadExchangeRows.canonicalLine("work-node-v1", loose), Right(canonical))
    // the loose form is a valid row but NOT a valid line of an exchange file
    val notCanonical = LoadExchangeRows.checkLine("work-node-v1", loose)
    assertEquals(notCanonical.left.map(_.map(_.code)), Left(Vector(FindingCode.INVARIANT_VIOLATED)))
    assertEquals(Wire.decode[WorkNode](canonical), Right(work))

  test("nulls, types and IDs are preserved or rejected, never coerced"):
    val line = researcherLines.head
    def changed(key: String, v: ujson.Value): String =
      val o = ujson.read(line).obj
      o(key) = v
      ujson.write(o)
    def codes(l: String) =
      LoadExchangeRows.canonicalLine("researcher-node-v1", l).left.map(_.map(_.code))
    assertEquals(codes(changed("displayName", ujson.Null)), Left(Vector(FindingCode.NULL_VALUE)))
    assertEquals(
      codes(changed("memberMentionCount", ujson.Null)),
      Left(Vector(FindingCode.NULL_VALUE))
    )
    assertEquals(
      codes(changed("researcherId", "not-an-id")),
      Left(Vector(FindingCode.MALFORMED_STABLE_ID))
    )
    assertEquals(
      codes(changed("identityStatus", "MAYBE")),
      Left(Vector(FindingCode.UNKNOWN_ENUM_VALUE))
    )
    assert(
      codes(changed("identityConfidence", 1.5)).left
        .exists(_.contains(FindingCode.CONFIDENCE_OUT_OF_RANGE))
    )
    assert(codes(changed("memberMentionCount", "three")).isLeft)
    val noProvenance = ujson.read(line).obj
    noProvenance.remove("provenance")
    assertEquals(codes(ujson.write(noProvenance)), Left(Vector(FindingCode.MISSING_PROVENANCE)))
    // two rows on one line, or trailing text, is never a valid line
    assert(LoadExchangeRows.checkLine("researcher-node-v1", line + line).isLeft)
    assert(LoadExchangeRows.checkLine("researcher-node-v1", line + " ").isLeft)
    assert(LoadExchangeRows.checkLine("researcher-node-v1", line + "\n").isLeft)

  test("a line of another table, or an unsupported row schema version, is rejected"):
    val line = researcherLines.head
    assertEquals(
      LoadExchangeRows.canonicalLine("work-node-v1", line).left.map(_.map(_.code)),
      Left(Vector(FindingCode.UNSUPPORTED_SCHEMA_VERSION))
    )
    for v <- Vector("researcher-node-v2", "load-exchange-manifest-v1", "export-manifest-v2", "") do
      assertEquals(
        LoadExchangeRows.canonicalLine(v, line).left.map(_.map(_.code)),
        Left(Vector(FindingCode.UNSUPPORTED_SCHEMA_VERSION)),
        v
      )
      assertEquals(LoadExchangeRows.schemaOf(v), None)

  test("every supported row schema version canonicalises its frozen golden line unchanged"):
    val goldens: Map[String, String] =
      (P6Fixtures.entries.map(e => e.name -> scholarchain.core.Fixtures.golden(e.name)) ++
        ScaleFixtures.entries.map(e => e.name -> ScaleFixtures.golden(e.name)) ++
        UpstreamFixtures.entries.map(e => e.name -> UpstreamFixtures.golden(e.name)) ++
        RepairFixtures.entries.map(e => e.name -> RepairFixtures.golden(e.name)) ++
        Vector("venue-v1", "institution-v1", "topic-v1")
          .map(n => n -> scholarchain.core.Fixtures.golden(n))).toMap
    assertEquals(LoadExchangeRows.supported.filterNot(goldens.contains), Vector.empty)
    for v <- LoadExchangeRows.supported do
      assertEquals(LoadExchangeRows.canonicalLine(v, goldens(v)), Right(goldens(v)), v)
      assertEquals(LoadExchangeRows.checkLine(v, goldens(v)), Right(()), v)
    assertEquals(lines(Vector(S2Fixtures.venue)).head, goldens("venue-v1"))

  // ---------- review 01: mandatory consumer step 0, row run check, bounded file reader ----------

  private lazy val j5Researcher = j5Export.tables.find(_.tableName == "researcher_node").get
  private lazy val j5Windowed = j5Export.tables.find(_.tableName == "k_core").get

  /** A structurally valid exchange of two J5 tables (rows not converted: no files, so the row
    * counts are set to 0 only where a test says so).
    */
  private lazy val j5Exchange: LoadExchangeManifest = exchangeManifest.copy(
    sourceExportRunId = j5Export.runId,
    sourceExportManifestSha256 = J5ManifestSha256,
    scratchCandidate = j5Export.scratchCandidate,
    dataScope = j5Export.dataScope,
    tables = Vector(j5Researcher, j5Windowed).map { t =>
      exchangeTableOf(t).copy(files =
        Vector(
          LoadFileRef(
            s"${t.tableName}/part-00000.jsonl.gz",
            1,
            "f" * 64,
            t.rowCount,
            LoadCompression.GZIP
          )
        )
      )
    },
    provenance = converterProvenance.copy(inputRunIds = Vector(j5Export.runId))
  )

  private def verify(m: LoadExchangeManifest, source: Array[Byte] = j5Bytes) =
    LoadExchangeManifest.verifyAgainstSource(m, source)
  private def fieldsOf(m: LoadExchangeManifest, source: Array[Byte] = j5Bytes): Vector[String] =
    verify(m, source).left.toOption.getOrElse(fail("verified")).map(_.field)
  private def j5Table(f: LoadExchangeTable => LoadExchangeTable): LoadExchangeManifest =
    j5Exchange.copy(tables = f(j5Exchange.tables.head) +: j5Exchange.tables.tail)

  test("step 0: a faithful manifest verifies against the source manifest BYTES"):
    val v = verify(j5Exchange).fold(f => fail(f.toString), identity)
    assertEquals(v.sourceManifestSha256, J5ManifestSha256)
    assertEquals(v.sourceExportRunId, j5Export.runId)
    assertEquals((v.scratchCandidate, v.dataScope), (true, DataScope.REAL_SAMPLE))
    assertEquals(v.source.tables.size, 38)
    assertEquals(v.manifest, j5Exchange)
    // from the manifest FILE bytes too (one canonical line, with or without the final newline)
    val line = Wire.encode(j5Exchange).fold(f => fail(f.toString), identity)
    for bytes <- Vector(line.getBytes(UTF_8), (line + "\n").getBytes(UTF_8)) do
      assert(LoadExchangeManifest.verifyAgainstSource(bytes, j5Bytes).isRight)

  test("step 0: the manifest VALIDATES on its own in every case below, yet does not verify"):
    // each of these passes `validate` (so a consumer that skips step 0 would accept it) ...
    val lies = Vector[(String, LoadExchangeManifest, String)](
      ("flipped scratchCandidate", j5Exchange.copy(scratchCandidate = false), "scratchCandidate"),
      ("altered dataScope", j5Exchange.copy(dataScope = DataScope.SYNTHETIC_FIXTURE), "dataScope"),
      (
        "altered digest",
        j5Table(_.copy(logicalContentDigest = "sha256:" + "0" * 64)),
        "tables[0].logicalContentDigest"
      ),
      (
        "altered rowCount",
        j5Table(t => t.copy(rowCount = 1, files = t.files.map(_.copy(lines = 1)))),
        "tables[0].rowCount"
      ),
      (
        "table not in the source",
        j5Table(t =>
          t.copy(
            tableName = "researcher_node_v2",
            files = t.files.map(_.copy(path = "researcher_node_v2/part-00000.jsonl.gz"))
          )
        ),
        "tables[0].tableName"
      ),
      (
        "another export run",
        j5Exchange.copy(
          sourceExportRunId = exportRunId,
          provenance = converterProvenance
        ),
        "sourceExportRunId"
      )
    )
    for (name, m, field) <- lies do
      assertEquals(LoadExchangeManifest.validate(m), Vector.empty, s"$name: validate alone passes")
      assertEquals(fieldsOf(m), Vector(field), name)

  test("step 0: a wrong row schema version for a table fails"):
    // work-node-v1 columns under the researcher_node table name: self-consistent, but not the source
    val work = j5Export.tables.find(_.tableName == "work_node").get
    val m = j5Table(t => t.copy(rowSchemaVersion = work.schemaVersion, columns = work.columns))
    assertEquals(LoadExchangeManifest.validate(m), Vector.empty)
    assertEquals(fieldsOf(m), Vector("tables[0].rowSchemaVersion", "tables[0].columns"))

  test("step 0: wrong, altered, truncated or non-manifest source bytes fail"):
    val tampered =
      String(j5Bytes, UTF_8).replace("\"scratchCandidate\":true", "\"scratchCandidate\":false")
    assertNotEquals(tampered, String(j5Bytes, UTF_8))
    // the altered source agrees with a manifest that lies about the flag, but its hash does not
    val lying = j5Exchange.copy(scratchCandidate = false)
    assertEquals(fieldsOf(lying, tampered.getBytes(UTF_8)), Vector("sourceExportManifestSha256"))
    assertEquals(fieldsOf(j5Exchange, tampered.getBytes(UTF_8)).head, "sourceExportManifestSha256")
    // another, self-consistent export manifest
    val otherLine = Wire.encode(ScaleFixtures.manifestV2).fold(f => fail(f.toString), identity)
    assert(fieldsOf(j5Exchange, otherLine.getBytes(UTF_8)).contains("sourceExportManifestSha256"))
    // not a manifest at all
    for bad <- Vector("", "{}", "not json", String(j5Bytes, UTF_8).dropRight(40)) do
      val fields = fieldsOf(j5Exchange, bad.getBytes(UTF_8))
      assert(fields.contains("sourceExportManifestSha256"), bad.take(20))
      assert(fields.exists(_.startsWith("source.")), s"${bad.take(20)}: $fields")
    assert(fieldsOf(j5Exchange, Array(0xff.toByte, 0xfe.toByte)).exists(_.startsWith("source")))
    val deep = ("[" * 100000).getBytes(UTF_8)
    assert(fieldsOf(j5Exchange, deep).exists(_.startsWith("source")), "deep nesting is refused")
    // the manifest bytes themselves are checked the same way
    assert(LoadExchangeManifest.verifyAgainstSource("{}".getBytes(UTF_8), j5Bytes).isLeft)
    assert(LoadExchangeManifest.verifyAgainstSource(deep, j5Bytes).isLeft)

  test("step 0: an invalid manifest does not verify even against its true source"):
    assert(fieldsOf(j5Exchange.copy(rowEncoding = "parquet")).contains("rowEncoding"))
    assert(verify(j5Exchange.copy(tables = Vector.empty)).isLeft)

  test("step 2: a row whose provenance.runId is not the source export run is rejected"):
    val line = researcherLines.head
    assertEquals(LoadExchangeRows.checkLine("researcher-node-v1", line, exportRunId), Right(()))
    // the same row, re-encoded canonically under ANOTHER run id
    val rewritten = lines(
      Vector(
        P6Fixtures.researcherNode.copy(provenance =
          P6Fixtures.sparkProvenance.copy(runId = converterRunId)
        )
      )
    ).head
    assertEquals(
      LoadExchangeRows.checkLine("researcher-node-v1", rewritten),
      Right(()),
      "canonical"
    )
    // the digest cannot see the difference ...
    assertEquals(digestOf(Vector(rewritten)), digestOf(Vector(line)))
    // ... the run check does
    assertEquals(
      LoadExchangeRows
        .checkLine("researcher-node-v1", rewritten, exportRunId)
        .left
        .map(_.map(f => (f.code, f.field))),
      Left(Vector((FindingCode.PROVENANCE_INCOMPLETE, "provenance.runId")))
    )
    assertEquals(
      LoadExchangeRows.checkLine("researcher-node-v1", rewritten, converterRunId),
      Right(())
    )
    // a non-canonical line still fails first
    assert(LoadExchangeRows.checkLine("researcher-node-v1", line + " ", exportRunId).isLeft)

  test("an untrusted row schema version is echoed bounded and sanitised"):
    val hostile = "x\n2026-11-28 ERROR forged log line <script>" + "A" * 5000
    val detail = LoadExchangeRows
      .canonicalLine(hostile, researcherLines.head)
      .left
      .toOption
      .getOrElse(fail("accepted"))
      .head
      .detail
    assert(detail.length < 160, detail.length.toString)
    assert(
      !detail.exists(_.isControl) && !detail.contains("<") && !detail.contains(" ERROR "),
      detail
    )
    val g = ujson.read(golden("load-exchange-manifest-v1"))
    g("tables")(0)("files")(0)("compression") = "zstd\n<script>" + "z" * 5000
    val enumDetail = Wire.decode[LoadExchangeManifest](ujson.write(g)).left.toOption.get.head.detail
    assert(
      enumDetail.length < 120 && !enumDetail.exists(_.isControl) && !enumDetail.contains("<"),
      enumDetail
    )

  // ---- step 1: the one bounded file reader ----

  private val limits = LoadExchangeFiles.Limits(1 << 20, 1 << 20, 1 << 16)

  private def gzip(bytes: Array[Byte]): Array[Byte] =
    val out = java.io.ByteArrayOutputStream()
    val gz = java.util.zip.GZIPOutputStream(out)
    gz.write(bytes)
    gz.close()
    out.toByteArray

  private def read(
      stored: Array[Byte],
      compression: LoadCompression,
      l: LoadExchangeFiles.Limits = limits
  ): (Either[String, LoadExchangeManifest.ObservedFile], Vector[String]) =
    val seen = Vector.newBuilder[String]
    val result = LoadExchangeFiles.read(java.io.ByteArrayInputStream(stored), compression, l) {
      line =>
        seen += line
        Right(())
    }
    (result, seen.result())

  test("the reader returns the lines and what checkFile needs, plain and gzip"):
    val twoLines = Vector(researcherLines.head, metricsLines.head)
    val plain = fileBytes(twoLines)
    val (plainResult, plainLines) = read(plain, LoadCompression.NONE)
    assertEquals(plainLines, twoLines)
    assertEquals(
      plainResult,
      Right(LoadExchangeManifest.ObservedFile(plain.length.toLong, Hashing.sha256Hex(plain), 2))
    )
    val stored = gzip(plain)
    val (gzResult, gzLines) = read(stored, LoadCompression.GZIP)
    assertEquals(gzLines, twoLines)
    // size and SHA-256 are of the STORED (compressed) bytes, as the manifest records them
    assertEquals(
      gzResult,
      Right(LoadExchangeManifest.ObservedFile(stored.length.toLong, Hashing.sha256Hex(stored), 2))
    )
    val ref = LoadFileRef(
      "researcher_node/x.jsonl.gz",
      stored.length.toLong,
      Hashing.sha256Hex(stored),
      2,
      LoadCompression.GZIP
    )
    assertEquals(LoadExchangeManifest.checkFile(ref, gzResult.toOption.get), Vector.empty)
    // an empty file is zero lines
    assertEquals(read(Array.emptyByteArray, LoadCompression.NONE)._1.map(_.lines), Right(0L))
    assertEquals(read(gzip(Array.emptyByteArray), LoadCompression.GZIP)._1.map(_.lines), Right(0L))

  test("the reader enforces the line rules: final newline, no CR, no blank line, strict UTF-8"):
    def error(text: String): String =
      read(text.getBytes(UTF_8), LoadCompression.NONE)._1.left.toOption
        .getOrElse(fail(s"read: $text"))
    assert(error("{\"a\":1}").contains("not terminated by a newline"))
    assert(error("{\"a\":1}\n{\"b\":2}").contains("not terminated by a newline"))
    assert(error("{\"a\":1}\r\n").contains("carriage return"))
    assert(error("{\"a\":1}\n\n{\"b\":2}\n").contains("line 2 is empty"))
    assert(error("\n").contains("line 1 is empty"))
    assert(error(String.valueOf(0xfeff.toChar) + "{\"a\":1}\n").contains("byte-order mark"))
    val invalidUtf8 = Array[Byte]('{', 0xc3.toByte, 0x28, '}', '\n')
    assert(read(invalidUtf8, LoadCompression.NONE)._1.left.exists(_.contains("not valid UTF-8")))
    val truncated = Array[Byte]('{', 0xe2.toByte, 0x82.toByte, '\n')
    assert(read(truncated, LoadCompression.NONE)._1.left.exists(_.contains("not valid UTF-8")))
    // nothing is replaced: valid multi-byte text is returned unchanged
    val name = "Zo" + String.valueOf(0xeb.toChar) + " " + String.valueOf(Character.toChars(0x1f600))
    assertEquals(read((name + "\n").getBytes(UTF_8), LoadCompression.NONE)._2, Vector(name))

  test("the reader is bounded: stored size, decompressed size (gzip bomb) and line length"):
    // 8 MiB of zeros compress to a few KiB: a bomb relative to the 1 MiB decompression bound
    val bomb = gzip(Array.fill(8 * 1024 * 1024)('0'.toByte))
    assert(bomb.length < 64 * 1024, bomb.length.toString)
    var delivered = 0
    val result =
      LoadExchangeFiles.read(java.io.ByteArrayInputStream(bomb), LoadCompression.GZIP, limits) {
        _ =>
          delivered += 1
          Right(())
      }
    assert(
      result.left.exists(e => e.contains("longer than") || e.contains("decompressed content")),
      result.toString
    )
    assertEquals(delivered, 0)
    // many short lines beyond the decompressed bound
    val many = gzip(("{\"a\":1}\n" * 200000).getBytes(UTF_8))
    assert(read(many, LoadCompression.GZIP)._1.left.exists(_.contains("decompressed content")))
    // one line beyond the line bound
    val longLine = ("x" * 70000 + "\n").getBytes(UTF_8)
    assert(
      read(longLine, LoadCompression.NONE)._1.left.exists(_.contains("longer than 65536 bytes"))
    )
    // stored bytes beyond the stored bound
    val small = LoadExchangeFiles.Limits(
      maxStoredBytes = 10,
      maxDecompressedBytes = 1 << 20,
      maxLineBytes = 1 << 16
    )
    assert(
      read(fileBytes(researcherLines), LoadCompression.NONE, small)._1.left
        .exists(_.contains("stored file"))
    )
    // limits must be positive; a stream that is not gzip is an error, not an exception
    val zero = LoadExchangeFiles.Limits(0, 1, 1)
    assert(read(Array.emptyByteArray, LoadCompression.NONE, zero)._1.isLeft)
    assert(
      read("plain text\n".getBytes(UTF_8), LoadCompression.GZIP)._1.left
        .exists(_.contains("not a gzip stream"))
    )

  test("the reader stops at the first line the caller refuses and names its number"):
    val three = fileBytes(Vector(researcherLines.head, "{\"not\":\"a row\"}", researcherLines.head))
    var calls = 0
    val result =
      LoadExchangeFiles.read(java.io.ByteArrayInputStream(three), LoadCompression.NONE, limits) {
        line =>
          calls += 1
          LoadExchangeRows
            .checkLine("researcher-node-v1", line, exportRunId)
            .left
            .map(_.map(_.code.toString).mkString(","))
      }
    assertEquals(calls, 2)
    assert(result.left.exists(_.startsWith("line 2: ")), result.toString)

  // ---- review 03 (A2): a gzip file is EXACTLY one member; pinned, both ways refused ----

  test("gzip: a second member is refused (the JDK decoder would silently concatenate it)"):
    val one = gzip(fileBytes(researcherLines))
    val two = one ++ gzip(fileBytes(metricsLines))
    // the JDK stream reads both members as one content: this is what the contract forbids
    val jdk = java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(two)).readAllBytes()
    assertEquals(jdk.length, fileBytes(researcherLines).length + fileBytes(metricsLines).length)
    val (result, _) = read(two, LoadCompression.GZIP)
    assertEquals(result.left.toOption, Some("bytes follow the single gzip member"))
    assertEquals(read(one ++ one, LoadCompression.GZIP)._1.left.toOption, result.left.toOption)
    assert(read(one, LoadCompression.GZIP)._1.isRight, "exactly one member is accepted")

  test("gzip: trailing bytes after the member are refused, however few"):
    val one = gzip(fileBytes(researcherLines))
    for extra <- Vector(1, 7, 8, 9, 100, 20000) do
      val stored = one ++ Array.fill(extra)('x'.toByte)
      // the JDK stream ignores them silently
      val jdk = java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(stored)).readAllBytes()
      assertEquals(jdk.toVector, fileBytes(researcherLines).toVector, extra.toString)
      assertEquals(
        read(stored, LoadCompression.GZIP)._1.left.toOption,
        Some("bytes follow the single gzip member"),
        extra.toString
      )
    val zeros = one ++ new Array[Byte](512) // zero padding is not a member either
    assertEquals(
      read(zeros, LoadCompression.GZIP)._1.left.toOption,
      Some("bytes follow the single gzip member")
    )

  test("gzip: truncated, corrupted and non-gzip streams are refused with a fixed reason"):
    val one = gzip(fileBytes(Vector.fill(50)(researcherLines.head)))
    for cut <- Vector(1, 4, 8, 9, one.length / 2, one.length - 1) do
      val r = read(one.take(one.length - cut), LoadCompression.GZIP)._1
      assert(r.isLeft, s"accepted a stream truncated by $cut bytes")
    assertEquals(
      read(one.dropRight(3), LoadCompression.GZIP)._1.left.toOption,
      Some("the gzip stream is truncated")
    )
    def flipped(at: Int) =
      val copy = one.clone()
      copy(at) = (copy(at) ^ 0x01).toByte
      copy
    // the stored CRC-32 (first trailer word) and the stored length (second trailer word)
    assertEquals(
      read(flipped(one.length - 8), LoadCompression.GZIP)._1.left.toOption,
      Some("the gzip CRC-32 does not match the content")
    )
    assertEquals(
      read(flipped(one.length - 4), LoadCompression.GZIP)._1.left.toOption,
      Some("the gzip length does not match the content")
    )
    assert(read(flipped(one.length / 2), LoadCompression.GZIP)._1.isLeft, "corrupt deflate data")
    assertEquals(
      read("plain\n".getBytes(UTF_8), LoadCompression.GZIP)._1.left.toOption,
      Some("the file is not a gzip stream")
    )
    assertEquals(
      read(Array.emptyByteArray, LoadCompression.GZIP)._1.left.toOption,
      Some("the gzip stream is truncated")
    )
    assertEquals(
      read(flipped(2), LoadCompression.GZIP)._1.left.toOption,
      Some("the gzip compression method is not deflate")
    )
    val reserved = one.clone()
    reserved(3) = 0x20.toByte
    assertEquals(
      read(reserved, LoadCompression.GZIP)._1.left.toOption,
      Some("reserved gzip header flags are set")
    )

  test("gzip: optional header fields (name, comment, extra, header CRC) are accepted"):
    val content = fileBytes(Vector(researcherLines.head, metricsLines.head))
    val plain = gzip(content)
    // rebuild the 10-byte header with all four optional fields, keeping deflate data and trailer
    val header = plain.take(10)
    header(3) = (0x04 | 0x08 | 0x10 | 0x02).toByte
    val extra = Array[Byte](3, 0, 'a', 'b', 'c') // XLEN = 3, then 3 bytes
    val name = "part-00000.jsonl".getBytes(UTF_8) :+ 0.toByte
    val comment = "fixture".getBytes(UTF_8) :+ 0.toByte
    val headerCrc = Array[Byte](0, 0) // not verified by this reader (it is not content)
    val stored = header ++ extra ++ name ++ comment ++ headerCrc ++ plain.drop(10)
    val (result, seen) = read(stored, LoadCompression.GZIP)
    assertEquals(seen, Vector(researcherLines.head, metricsLines.head))
    assertEquals(
      result,
      Right(LoadExchangeManifest.ObservedFile(stored.length.toLong, Hashing.sha256Hex(stored), 2))
    )

  test("gzip: a large single member is read to its trailer; size and hash cover the whole file"):
    val many = Vector.fill(3000)(researcherLines.head)
    val stored = gzip(fileBytes(many))
    val big = LoadExchangeFiles.Limits(1 << 24, 1 << 24, 1 << 16)
    val (result, seen) = read(stored, LoadCompression.GZIP, big)
    assertEquals(seen.size, 3000)
    assertEquals(
      result,
      Right(
        LoadExchangeManifest.ObservedFile(stored.length.toLong, Hashing.sha256Hex(stored), 3000)
      )
    )

  // ---- review 03 (A1): deeply nested input is a finding, never a StackOverflowError ----

  private def nestedArrays(depth: Int): String = ("[" * depth) + ("]" * depth)
  private def nestedObjects(depth: Int): String = ("{\"a\":" * depth) + "1" + ("}" * depth)

  /** A valid researcher row with one extra (unknown, ignored) key holding `value`. */
  private def rowWith(value: String): String =
    researcherLines.head.dropRight(1) + ",\"extra\":" + value + "}"

  test("a deeply nested line is a finding in every line function, not a thrown error"):
    val hostile = Vector(
      rowWith(nestedArrays(100000)),
      rowWith(nestedObjects(100000)),
      nestedArrays(200000),
      nestedObjects(200000),
      "{\"provenance\":" + nestedObjects(100000) + "}",
      "[" * 500000 // unbalanced
    )
    for line <- hostile do
      val canonical = LoadExchangeRows.canonicalLine("researcher-node-v1", line)
      assertEquals(
        canonical.left.map(_.map(_.code)),
        Left(Vector(FindingCode.UNPARSEABLE_RECORD)),
        line.take(40)
      )
      assert(canonical.left.exists(_.head.detail.contains("nested deeper than 64")))
      assert(LoadExchangeRows.checkLine("researcher-node-v1", line).isLeft)
      assert(LoadExchangeRows.checkLine("researcher-node-v1", line, exportRunId).isLeft)
      assert(LoadExchangeRows.TableDigest().add(line).isLeft)

  test("nesting up to the bound is still decoded; one level more is refused"):
    val bound = scholarchain.core.json.JsonGuard.MaxDocumentDepth
    assertEquals(bound, 64)
    // the row object is level 1, so the extra value may nest bound - 1 levels
    val within = rowWith(nestedArrays(bound - 1))
    assertEquals(
      LoadExchangeRows.canonicalLine("researcher-node-v1", within),
      Right(researcherLines.head),
      "an unknown key is ignored and dropped by canonicalisation"
    )
    val beyond = rowWith(nestedArrays(bound))
    assert(LoadExchangeRows.canonicalLine("researcher-node-v1", beyond).isLeft)
    // brackets inside string values are not nesting
    val inString = rowWith("\"" + ("[" * 1000) + "\"")
    assert(LoadExchangeRows.canonicalLine("researcher-node-v1", inString).isRight)

  test("a deeply nested line in a FILE ends the read with a Left, through the real checks"):
    val file = fileBytes(Vector(researcherLines.head, rowWith(nestedArrays(60000))))
    assert(file.length < (1 << 20))
    val wide = LoadExchangeFiles.Limits(1 << 22, 1 << 22, 1 << 20)
    val digest = LoadExchangeRows.TableDigest()
    val result =
      LoadExchangeFiles.read(java.io.ByteArrayInputStream(file), LoadCompression.NONE, wide) {
        line =>
          LoadExchangeRows
            .checkLine("researcher-node-v1", line, exportRunId)
            .left
            .map(_.map(_.detail).mkString("; "))
            .flatMap(_ => digest.add(line))
      }
    assert(result.left.exists(_.startsWith("line 2: ")), result.toString)
    assert(result.left.exists(_.contains("nested deeper")), result.toString)

  // ---- review 05 (S1): the gzip Inflater is released on EVERY path ----

  test("the gzip Inflater is released however a read ends"):
    def live = LoadExchangeFiles.liveInflaters.get
    assertEquals(live, 0, "an earlier read leaked an Inflater")
    val content = fileBytes(Vector.fill(200)(researcherLines.head))
    val one = gzip(content)
    def flipped(at: Int) =
      val copy = one.clone()
      copy(at) = (copy(at) ^ 0x01).toByte
      copy
    val tiny = LoadExchangeFiles.Limits(1 << 20, 100, 1 << 16)
    val smallStore = LoadExchangeFiles.Limits(64, 1 << 20, 1 << 16)
    def recurse(n: Int): Int = if n == Int.MinValue then 0 else 1 + recurse(n + 1)
    var during = -1
    val paths = Vector[(String, () => Either[String, LoadExchangeManifest.ObservedFile])](
      "success" -> (() => read(one, LoadCompression.GZIP)._1),
      "truncated deflate data" -> (() => read(one.take(one.length / 2), LoadCompression.GZIP)._1),
      "truncated trailer" -> (() => read(one.dropRight(3), LoadCompression.GZIP)._1),
      "corrupt deflate data" -> (() => read(flipped(one.length / 2), LoadCompression.GZIP)._1),
      "wrong CRC" -> (() => read(flipped(one.length - 8), LoadCompression.GZIP)._1),
      "trailing bytes" -> (() => read(one ++ one, LoadCompression.GZIP)._1),
      "not gzip" -> (() => read("plain\n".getBytes(UTF_8), LoadCompression.GZIP)._1),
      "empty stream" -> (() => read(Array.emptyByteArray, LoadCompression.GZIP)._1),
      "decompressed bound" -> (() => read(one, LoadCompression.GZIP, tiny)._1),
      "stored bound" -> (() => read(one, LoadCompression.GZIP, smallStore)._1),
      "onLine refusal" -> (() =>
        LoadExchangeFiles.read(java.io.ByteArrayInputStream(one), LoadCompression.GZIP, limits) {
          _ =>
            during = live
            Left("refused by the caller")
        }
      ),
      "onLine stack overflow" -> (() =>
        LoadExchangeFiles.read(java.io.ByteArrayInputStream(one), LoadCompression.GZIP, limits)(_ =>
          Right(recurse(0)).map(_ => ())
        )
      ),
      "onLine exception" -> (() =>
        LoadExchangeFiles.read(java.io.ByteArrayInputStream(one), LoadCompression.GZIP, limits)(_ =>
          throw IllegalStateException("fixture")
        )
      ),
      "invalid limits" -> (() =>
        read(one, LoadCompression.GZIP, LoadExchangeFiles.Limits(0, 1, 1))._1
      )
    )
    for (name, run) <- paths do
      val result = run()
      assertEquals(result.isRight, name == "success", s"$name: $result")
      assertEquals(live, 0, s"the Inflater was not released after: $name")
    assertEquals(during, 1, "the counter did not see the Inflater while a read was in progress")
    // a fatal error thrown by the caller still releases it (the finally runs)
    // (caught by hand: munit's `intercept` does not catch JVM-fatal errors)
    val thrown =
      try
        LoadExchangeFiles.read(java.io.ByteArrayInputStream(one), LoadCompression.GZIP, limits)(_ =>
          throw LinkageError("fixture fatal error")
        )
        None
      catch case e: LinkageError => Some(e.getMessage)
    assertEquals(thrown, Some("fixture fatal error"))
    assertEquals(live, 0)
    // an uncompressed read allocates none
    assert(read(content, LoadCompression.NONE)._1.isRight)
    assertEquals(live, 0)

  test("a caller's onLine that overflows the stack is reported, not propagated"):
    def recurse(n: Int): Int = if n == Int.MinValue then 0 else 1 + recurse(n + 1)
    val result = LoadExchangeFiles.read(
      java.io.ByteArrayInputStream(fileBytes(researcherLines)),
      LoadCompression.NONE,
      limits
    )(_ => Right(recurse(0)).map(_ => ()))
    assertEquals(result.left.toOption, Some("a line is nested too deeply to be processed"))

  test("deeply nested manifests are findings in verifyAgainstSource (both inputs)"):
    for deep <- Vector(
        nestedArrays(100000),
        nestedObjects(100000),
        "{\"tables\":" + nestedArrays(70) + "}"
      )
    do
      val bytes = deep.getBytes(UTF_8)
      assert(LoadExchangeManifest.verifyAgainstSource(j5Exchange, bytes).isLeft)
      assert(LoadExchangeManifest.verifyAgainstSource(bytes, j5Bytes).isLeft)

  // ---- review 03 (A8): the checks bound to a VerifiedSource ----

  test("VerifiedSource carries the consumer checks, so step 0 cannot be skipped by accident"):
    // a verified exchange of the synthetic researcher table against a synthetic source manifest
    val sourceTable = ScaleFixtures.exportTableV2.copy(
      tableName = researcherTable.tableName,
      schemaVersion = researcherTable.rowSchemaVersion,
      columns = researcherTable.columns,
      partitionKeys = Vector.empty,
      partitionKeysPathOnly = false,
      keyColumns = Vector.empty,
      partitions = Vector(ExportPartitionV2(Vector.empty, 1, 1, ScaleFixtures.fileSet1)),
      rowCount = 1,
      fileCount = 1,
      fileSetDigest = ScaleFixtures.fileSet1,
      logicalContentDigest = researcherTable.logicalContentDigest,
      emptyReason = None
    )
    val source = ScaleFixtures.manifestV2.copy(
      runId = exportRunId,
      scratchCandidate = true,
      dataScope = DataScope.SYNTHETIC_FIXTURE,
      tables = Vector(sourceTable),
      checksumEntryCount = 1,
      provenance = ScaleFixtures.manifestV2.provenance.copy(runId = exportRunId)
    )
    val sourceBytes =
      (Wire.encode(source).fold(f => fail(f.toString), identity) + "\n").getBytes(UTF_8)
    val m = exchangeManifest.copy(
      sourceExportManifestSha256 = Hashing.sha256Hex(sourceBytes),
      tables = Vector(researcherTable)
    )
    val v =
      LoadExchangeManifest.verifyAgainstSource(m, sourceBytes).fold(f => fail(f.toString), identity)
    val table = researcherTable.tableName
    val path = researcherTable.files.head.path
    assertEquals(v.table(table), Some(researcherTable))
    // step 1
    val bytes = fileBytes(researcherLines)
    val observed =
      LoadExchangeManifest.ObservedFile(bytes.length.toLong, Hashing.sha256Hex(bytes), 1)
    assertEquals(v.checkFile(table, path, observed), Vector.empty)
    assertEquals(v.checkFile(table, path, observed.copy(lines = 2)).size, 1)
    assertEquals(v.checkFile(table, "researcher_node/unlisted.jsonl", observed).size, 1)
    assertEquals(v.checkFile("work_node", path, observed).size, 1)
    // step 2: the table's schema version and the verified source run are supplied by the proof
    assertEquals(v.checkLine(table, researcherLines.head), Right(()))
    val otherRun = lines(
      Vector(
        P6Fixtures.researcherNode.copy(provenance =
          P6Fixtures.sparkProvenance.copy(runId = converterRunId)
        )
      )
    ).head
    assertEquals(
      v.checkLine(table, otherRun).left.map(_.map(_.code)),
      Left(Vector(FindingCode.PROVENANCE_INCOMPLETE))
    )
    assert(v.checkLine("work_node", researcherLines.head).isLeft, "not a table of the manifest")
    assert(v.checkLine(table, metricsLines.head).isLeft, "a row of another table")
    // step 3
    val d = LoadExchangeRows.TableDigest()
    researcherLines.foreach(d.add)
    val content = d.result().fold(e => fail(e), identity)
    assertEquals(v.checkTableContent(table, content), Vector.empty)
    assertEquals(v.checkTableContent(table, content.copy(rows = 9)).size, 1)
    assertEquals(v.checkTableContent("work_node", content).size, 1)

  // ---------- content verification ----------

  test("TableDigest recomputes the logical-content digest, in any order, counting duplicates"):
    val a = researcherLines.head
    val b = lines(Vector(P6Fixtures.researcherNode.copy(displayName = "Grace Example"))).head
    def digest(ls: Vector[String]) =
      val d = LoadExchangeRows.TableDigest()
      ls.foreach(l => assertEquals(d.add(l), Right(())))
      d.result().fold(e => fail(e), identity)
    assertEquals(digest(Vector(a, b)), LoadExchangeRows.ObservedContent(2, digestOf(Vector(a, b))))
    assertEquals(digest(Vector(b, a)), digest(Vector(a, b)))
    assertNotEquals(
      digest(Vector(a, a, b)).logicalContentDigest,
      digest(Vector(a, b)).logicalContentDigest
    )
    assertEquals(digest(Vector.empty), LoadExchangeRows.ObservedContent(0, digestOf(Vector.empty)))
    // the digest ignores provenance.runId only (the rows of two runs compare equal)
    val otherRun = lines(
      Vector(
        P6Fixtures.researcherNode.copy(provenance =
          P6Fixtures.sparkProvenance.copy(runId = converterRunId)
        )
      )
    ).head
    assertEquals(
      digest(Vector(otherRun)).logicalContentDigest,
      digest(Vector(a)).logicalContentDigest
    )
    assert(LoadExchangeRows.TableDigest().add("not json").isLeft)

  test("the empty-table digest equals the one the J5 export recorded for its empty tables"):
    val topic = j5Export.tables.find(_.tableName == "topic").get
    assertEquals(topic.rowCount, 0L)
    assertEquals(digestOf(Vector.empty), topic.logicalContentDigest)
    assertEquals(
      LoadExchangeRows.TableDigest().result().map(_.logicalContentDigest),
      Right(topic.logicalContentDigest)
    )

  test("checkFile and checkTableContent compare what was read back with the manifest"):
    val ref = researcherTable.files.head
    val bytes = fileBytes(researcherLines)
    val observed =
      LoadExchangeManifest.ObservedFile(bytes.length.toLong, Hashing.sha256Hex(bytes), 1)
    assertEquals(LoadExchangeManifest.checkFile(ref, observed), Vector.empty)
    assertEquals(new String(bytes, UTF_8), researcherLines.head + "\n", "every line ends with LF")
    assertEquals(LoadExchangeManifest.checkFile(ref, observed.copy(sizeBytes = 1)).size, 1)
    assertEquals(LoadExchangeManifest.checkFile(ref, observed.copy(sha256Hex = "0" * 64)).size, 1)
    assertEquals(LoadExchangeManifest.checkFile(ref, observed.copy(lines = 2)).size, 1)
    val d = LoadExchangeRows.TableDigest()
    researcherLines.foreach(d.add)
    val content = d.result().fold(e => fail(e), identity)
    assertEquals(LoadExchangeManifest.checkTableContent(researcherTable, content), Vector.empty)
    val tampered = lines(Vector(P6Fixtures.researcherNode.copy(memberMentionCount = 4)))
    val d2 = LoadExchangeRows.TableDigest()
    tampered.foreach(d2.add)
    val wrong = d2.result().fold(e => fail(e), identity)
    assertEquals(
      LoadExchangeManifest.checkTableContent(researcherTable, wrong).map(_.field),
      Vector("tables[researcher_node].logicalContentDigest")
    )
    assertEquals(
      LoadExchangeManifest.checkTableContent(researcherTable, content.copy(rows = 2)).map(_.field),
      Vector("tables[researcher_node].rowCount")
    )
