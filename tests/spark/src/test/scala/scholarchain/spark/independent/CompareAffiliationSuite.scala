package scholarchain.spark.independent

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicInteger

import org.apache.spark.sql.Encoders
import org.apache.spark.sql.types.StructType

import scholarchain.core.json.Wire
import scholarchain.core.model.AuthorshipAffiliation
import scholarchain.spark.output.Tables

/** [[CompareLogicalRows]] on `authorship_affiliation` (authorship-affiliation-v1, the
  * `--er-link-run` table), one-sided tables, manifest problems, version gates and row counts, by
  * test-engineer, with small synthetic output directories (offline; no pipeline run):
  *   - fixture rows are the core golden row (SPEC-P6-UPSTREAM-LINKS appendix A vectors) and its
  *     raw-string variant; every row meant to be valid is decoded with the core codec first;
  *   - positive: identical tables with duplicate rows compare equal (multiset) across different
  *     producing run IDs; tables differing ONLY in `provenance.inputRunIds` differ by default and
  *     are equal with `ignoreInputRunIds`; an expected v1 -> v2 `*_evidence` table on one side;
  *   - negative: one substantive field changed in one row (also with the option, so no content
  *     field is normalized); invalid rows (decode-error path); a duplicate row removed or added; a
  *     mapped table on one side only; a manifest rowCount that disagrees with the files;
  *   - unsupported (exit 4): an unknown table (in both manifests or one), a schema version the
  *     mapping does not decode, an unmapped version pair, an incomplete manifest entry, a manifest
  *     without schemaVersion.
  * Files are written only under the suite's temporary directory.
  */
class CompareAffiliationSuite extends IndependentSparkSuite:
  import CompareAffiliationSuite.*

  private val counter = AtomicInteger(0)
  private def next(): Int = counter.incrementAndGet()

  /** One exported table of a synthetic run: rows as JSON (written with `struct` when present) and
    * the manifest rowCount (`claimedRows`, default the number of rows).
    */
  final case class TableData(
      name: String,
      version: String,
      rows: Vector[ujson.Obj],
      struct: Option[StructType],
      claimedRows: Option[Int] = None
  )

  private def aff(rows: ujson.Obj*): TableData =
    TableData(Table, Version, rows.toVector, Some(Tables.AuthorshipAffiliationT.struct))

  private def mystery: TableData =
    TableData("mystery_table", "mystery-v1", Vector(obj("v" -> ujson.Str("x"))), None)

  /** A manifest-only table (no data files) with `claimed` rows. */
  private def empty(name: String, version: String, claimed: Int = 0): TableData =
    TableData(name, version, Vector(), None, Some(claimed))

  private def writeRun(runId: String, tables: TableData*): Path =
    writeRunWith(runId, _ => ())(tables*)

  /** A minimal completed output directory: run summary, export manifest (then `edit`), Parquet. */
  private def writeRunWith(runId: String, edit: ujson.Obj => Unit)(tables: TableData*): Path =
    val out = Files.createDirectories(tmpRoot.resolve(s"cmp-aff-run-${next()}").resolve("out"))
    val summary = obj("runId" -> ujson.Str(runId))
    Files.writeString(out.resolve("run-summary.json"), ujson.write(summary), UTF_8)
    val entries = tables.map { t =>
      obj(
        "tableName" -> ujson.Str(t.name),
        "schemaVersion" -> ujson.Str(t.version),
        "rowCount" -> ujson.Num(t.claimedRows.getOrElse(t.rows.size).toDouble)
      )
    }
    val manifest = obj(
      "schemaVersion" -> ujson.Str("export-manifest-v2"),
      "runId" -> ujson.Str(runId),
      "dataScope" -> ujson.Str("te-synthetic-fixture"),
      "scratchCandidate" -> ujson.Bool(true),
      "windows" -> ujson.Arr(),
      "tables" -> ujson.Arr.from(entries)
    )
    edit(manifest)
    val manifestText = ujson.write(manifest, indent = 2)
    Files.writeString(out.resolve("export-manifest.json"), manifestText, UTF_8)
    tables.filter(_.rows.nonEmpty).foreach { t =>
      val dir = out.resolve(s"run_id=$runId").resolve(t.name).toString
      val lines = spark.createDataset(t.rows.map(r => ujson.write(r)))(Encoders.STRING)
      val df = t.struct.fold(lines.toDF("value"))(s => spark.read.schema(s).json(lines))
      df.coalesce(1).write.parquet(dir)
    }
    out

  final case class Result(code: Int, doc: ujson.Value, stdout: String):
    def entry(t: String): ujson.Value =
      doc("tables").arr.find(_("table").str == t).getOrElse(fail(s"no report entry for $t"))
    def summary: String =
      stdout.linesIterator.find(_.startsWith("allEqual=")).getOrElse(fail(s"no summary: $stdout"))

  private def compare(a: Path, b: Path, ignore: Boolean = false): Result =
    val report = tmpRoot.resolve(s"cmp-aff-report-${next()}.json")
    val buf = ByteArrayOutputStream()
    val code = Console.withOut(PrintStream(buf, true, UTF_8)) {
      CompareLogicalRows.compareRuns(spark, a, b, report, ignoreInputRunIds = ignore)
    }
    Result(code, ujson.read(Files.readString(report, UTF_8)), buf.toString(UTF_8))

  private def strings(v: ujson.Value): Vector[String] = v.arr.map(_.str).toVector

  private def assertEqualTable(r: Result, mode: String, lines: Int, distinct: Int): Unit =
    val e = r.entry(Table)
    assertEquals(e("mode").str, mode, e.toString)
    assertEquals(e("comparison")("equal").bool, true, e.toString)
    assertEquals(e("comparison")("linesA").num.toInt, lines, e.toString)
    assertEquals(e("comparison")("linesB").num.toInt, lines, e.toString)
    assertEquals(e("comparison")("distinctA").num.toInt, distinct, e.toString)
    assert(!e.obj.contains("rowCountProblems"), e.toString)

  /** The run is DIFFERENT (exit 3), `table` is listed as not equal, nothing is unsupported. */
  private def assertDifferentRun(r: Result, table: String, clue: String): Unit =
    assertEquals(r.code, CompareLogicalRows.ExitDifferent, s"$clue: ${r.stdout}")
    assertEquals(r.doc("outcome").str, "DIFFERENT", clue)
    assertEquals(r.doc("allEqual").bool, false, clue)
    assert(r.summary.contains(s"tables not equal: $table"), s"$clue: ${r.summary}")
    assert(r.summary.contains("unsupported tables: ;"), s"$clue: ${r.summary}")
    assertEquals(r.doc("unsupportedTables").arr.size, 0, clue)
    assertEquals(r.doc("manifestProblems").arr.size, 0, clue)

  private def assertDifferent(r: Result, onlyInA: Int, onlyInB: Int, clue: String): Unit =
    val e = r.entry(Table)
    assertDifferentRun(r, Table, clue)
    assert(r.summary.contains(s"tables not equal: $Table;"), s"$clue: ${r.summary}")
    assert(e("mode").str.startsWith("lines"), s"$clue: $e")
    assertEquals(e("comparison")("equal").bool, false, s"$clue: $e")
    assertEquals(e("comparison")("onlyInA").num.toInt, onlyInA, s"$clue: $e")
    assertEquals(e("comparison")("onlyInB").num.toInt, onlyInB, s"$clue: $e")

  private def assertUnsupported(r: Result, table: String, reason: String): Unit =
    val e = r.entry(table)
    assertEquals(r.code, CompareLogicalRows.ExitUnsupported, r.stdout)
    assertEquals(r.doc("outcome").str, "UNSUPPORTED")
    assertEquals(r.doc("allEqual").bool, false)
    assertEquals(e("mode").str, "unsupported", e.toString)
    assert(e("reason").str.contains(reason), e.toString)
    assert(!e.obj.contains("comparison"), e.toString)
    assertEquals(strings(r.doc("unsupportedTables")), Vector(table))
    assert(r.summary.contains(s"unsupported tables: $table;"), r.summary)
    assert(!r.summary.contains(s"tables not equal: $table"), r.summary)
    assert(r.stdout.contains("outcome=UNSUPPORTED (exit 4)"), r.stdout)

  // ---------------------------------------------------------------- fixtures

  test("fixture rows are valid authorship-affiliation-v1 records with SPEC appendix A IDs") {
    assertEquals(affiliationId(Ror), GoldenMatchedId)
    assertEquals(affiliationId("raw:2"), GoldenRawId)
    val valid = Vector(matched(RunA, Er1), raw(RunA, Er1), raw(RunB, Er2)) ++
      RawMutations.map((_, f) => mutated(raw(RunB, Er1))(f)) ++
      MatchedMutations.map((_, f) => mutated(matched(RunB, Er1))(f))
    valid.foreach { r =>
      Wire.decode[AuthorshipAffiliation](ujson.write(r)).swap.foreach { fs =>
        fail(s"fixture rejected by the core codec: ${fs.mkString("; ")}: $r")
      }
    }
    // the mapping: core codec version; ExportEvidence.Codecs holds exactly the always-exported
    // tables (repair-01: the 34 earlier tables plus the three structure tables), never the
    // --er-link-run table
    assertEquals(ExportEvidence.ComparisonEntries(Table).schemaVersion, Version)
    assertEquals(Tables.AuthorshipAffiliationT.schemaVersion, Version)
    assert(!ExportEvidence.Codecs.contains(Table))
    assertEquals(ExportEvidence.Codecs.size, 37)
    assertEquals(ExportEvidence.PreRepairCodecs.size, 34)
    assertEquals(
      ExportEvidence.Codecs.keySet,
      (ExportEvidence.PreRepairTableOrder ++ ExportEvidence.StructureTableOrder).toSet
    )
    assertEquals(ExportEvidence.ComparisonEntries.keySet, ExportEvidence.Codecs.keySet + Table)
    // the independent lists agree with the production table list (order included)
    val order = ExportEvidence.PreRepairTableOrder ++ ExportEvidence.StructureTableOrder
    assertEquals(Tables.all.map(_.name), order)
    assertEquals(Tables.PreRepairTableNames, ExportEvidence.PreRepairTableOrder)
    // every mapping decodes the version the production table spec declares
    Tables.all.foreach { t =>
      assertEquals(ExportEvidence.Codecs.contains(t.name), true, t.name)
      assertEquals(ExportEvidence.Entries(t.name).schemaVersion, t.schemaVersion, t.name)
    }
  }

  // ---------------------------------------------------------------- positive

  test("equal: identical affiliation tables with duplicate rows, different producing run IDs") {
    val a = writeRun(RunA, aff(matched(RunA, Er1), matched(RunA, Er1), raw(RunA, Er1)))
    val b = writeRun(RunB, aff(raw(RunB, Er1), matched(RunB, Er1), matched(RunB, Er1)))
    val r = compare(a, b)
    assertEquals(r.code, CompareLogicalRows.ExitEqual, r.stdout)
    assertEquals(r.doc("outcome").str, "EQUAL")
    assertEquals(r.doc("allEqual").bool, true)
    assertEquals(r.doc("schemaVersion").str, "te-compare-logical-rows-v2")
    assertEquals(strings(r.doc("normalizedFields")), Vector("provenance.runId"))
    assertEquals(r.doc("unsupportedTables").arr.size, 0)
    assertEquals(r.doc("manifestProblems").arr.size, 0)
    assertEqualTable(r, "lines", lines = 3, distinct = 2)
  }

  test("inputRunIds only: different by default, equal with ignoreInputRunIds") {
    val a = writeRun(RunA, aff(matched(RunA, Er1), raw(RunA, Er1), raw(RunA, Er1)))
    val b = writeRun(RunB, aff(matched(RunB, Er2), raw(RunB, Er2), raw(RunB, Er2)))
    val strict = compare(a, b)
    assertDifferent(strict, onlyInA = 3, onlyInB = 3, "strict")
    assert(!strict.doc.obj.contains("ignoreProvenanceInputRunIds"))
    val relaxed = compare(a, b, ignore = true)
    assertEquals(relaxed.code, CompareLogicalRows.ExitEqual, relaxed.stdout)
    assertEquals(relaxed.doc("outcome").str, "EQUAL")
    assertEquals(relaxed.doc("ignoreProvenanceInputRunIds").bool, true)
    assertEquals(
      strings(relaxed.doc("normalizedFields")),
      CompareLogicalRows.AlwaysNormalized ++ CompareLogicalRows.OptionNormalized
    )
    assertEqualTable(relaxed, "lines-without-inputRunIds", lines = 3, distinct = 2)
  }

  // ---------------------------------------------------------------- substantive fields

  test("different: one substantive field of the raw-string row changed (strict and relaxed)") {
    val a = writeRun(RunA, aff(matched(RunA, Er1), raw(RunA, Er1)))
    RawMutations.foreach { (label, f) =>
      val b = writeRun(RunB, aff(matched(RunB, Er2), mutated(raw(RunB, Er2))(f)))
      assertDifferent(compare(a, b), onlyInA = 2, onlyInB = 2, s"$label strict")
      assertDifferent(compare(a, b, ignore = true), onlyInA = 1, onlyInB = 1, s"$label relaxed")
    }
  }

  test("different: one substantive field of the matched row changed (strict and relaxed)") {
    val a = writeRun(RunA, aff(matched(RunA, Er1), raw(RunA, Er1)))
    MatchedMutations.foreach { (label, f) =>
      val b = writeRun(RunB, aff(mutated(matched(RunB, Er2))(f), raw(RunB, Er2)))
      assertDifferent(compare(a, b), onlyInA = 2, onlyInB = 2, s"$label strict")
      assertDifferent(compare(a, b, ignore = true), onlyInA = 1, onlyInB = 1, s"$label relaxed")
    }
  }

  test("different: changes that break the record's own rules (decode-error path) never equal") {
    val a = writeRun(RunA, aff(matched(RunA, Er1), raw(RunA, Er1)))
    InvalidMutations.foreach { (label, f) =>
      val b = writeRun(RunB, aff(mutated(matched(RunB, Er1))(f), raw(RunB, Er1)))
      val r = compare(a, b, ignore = true)
      assertDifferentRun(r, Table, label)
      val e = r.entry(Table)
      // rejected by the core codec -> mode error; a non-rejecting rule -> a differing line
      val nonEqual = e("mode").str match
        case "error"                     => e("error").str.contains("row rejected")
        case "lines-without-inputRunIds" => !e("comparison")("equal").bool
        case _                           => false
      assert(nonEqual, s"$label: $e")
    }
  }

  // ---------------------------------------------------------------- multiplicity

  test("different: a duplicate row removed or added (multiset, not set)") {
    val (ma, ra) = (matched(RunA, Er1), raw(RunA, Er1))
    val (mb, rb) = (matched(RunB, Er1), raw(RunB, Er1))
    val two = writeRun(RunA, aff(ma, ma, ra))
    val one = writeRun(RunB, aff(mb, rb))
    val three = writeRun(RunB, aff(mb, mb, mb, rb))
    assertDifferent(compare(two, one), onlyInA = 1, onlyInB = 0, "duplicate removed")
    assertDifferent(compare(two, three), onlyInA = 0, onlyInB = 1, "duplicate added")
    assertDifferent(compare(one, two, ignore = true), onlyInA = 0, onlyInB = 1, "relaxed")
  }

  // ---------------------------------------------------------------- one-sided tables

  test("different: authorship_affiliation in one manifest only (either side) is never equal") {
    val linked = writeRun(RunA, aff(matched(RunA, Er1), raw(RunA, Er1)))
    val unlinked = writeRun(RunB)
    Vector(
      ("A only", compare(linked, unlinked, ignore = true), "only-in-a", "A"),
      ("B only", compare(unlinked, linked), "only-in-b", "B")
    ).foreach { (label, r, mode, s) =>
      assertDifferentRun(r, Table, label)
      val e = r.entry(Table)
      assertEquals(e("mode").str, mode, s"$label: $e")
      assertEquals(e(s"rows$s").num.toInt, 2, s"$label: $e")
      assert(e("reason").str.contains("not an expected v1 -> v2 table"), s"$label: $e")
      assert(!e.obj.contains("expectedNew"), s"$label: $e")
    }
  }

  test("equal: an expected v1 -> v2 evidence table on the graph-edge-v2 side only") {
    val v1 = writeRun(RunA, empty("affiliated_with", "graph-edge-v1"))
    val v2 = writeRun(
      RunB,
      empty("affiliated_with", "graph-edge-v2"),
      empty("affiliated_with_evidence", "graph-edge-evidence-v1")
    )
    val r = compare(v1, v2)
    assertEquals(r.code, CompareLogicalRows.ExitEqual, r.stdout)
    val e = r.entry("affiliated_with_evidence")
    assertEquals(e("mode").str, "only-in-b", e.toString)
    assert(e("expectedNew").str.contains("side table of affiliated_with"), e.toString)
    val edges = r.entry("affiliated_with")
    assertEquals(edges("mode").str, "projection:edgeType,fromId,toId,evidenceId")
  }

  test("different: an exempt evidence table whose manifest rowCount has no rows on disk") {
    val v1 = writeRun(RunA, empty("affiliated_with", "graph-edge-v1"))
    val v2 = writeRun(
      RunB,
      empty("affiliated_with", "graph-edge-v2"),
      empty("affiliated_with_evidence", "graph-edge-evidence-v1", claimed = 2)
    )
    val r = compare(v1, v2)
    assertDifferentRun(r, "affiliated_with_evidence", "exempt row count")
    val e = r.entry("affiliated_with_evidence")
    assertEquals(strings(e("rowCountProblems")), Vector("B: 0 rows read, manifest rowCount 2"))
  }

  test("different: an evidence table on one side when both edge tables are graph-edge-v2") {
    val a = writeRun(RunA, empty("affiliated_with", "graph-edge-v2"))
    val b = writeRun(
      RunB,
      empty("affiliated_with", "graph-edge-v2"),
      empty("affiliated_with_evidence", "graph-edge-evidence-v1")
    )
    val r = compare(a, b)
    assertDifferentRun(r, "affiliated_with_evidence", "not exempt")
    val e = r.entry("affiliated_with_evidence")
    assertEquals(e("mode").str, "only-in-b", e.toString)
    assert(e("reason").str.contains("not an expected v1 -> v2 table"), e.toString)
  }

  // ---------------------------------------------------------------- row counts

  test("different: manifest rowCount disagrees with the rows on disk (lines and projection)") {
    // no table directory while the manifest claims rows: not "equal, 0 lines"
    val claimed = aff().copy(claimedRows = Some(2))
    val r1 = compare(writeRun(RunA, claimed), writeRun(RunB, claimed))
    assertDifferentRun(r1, Table, "missing directories")
    val e1 = r1.entry(Table)
    assertEquals(e1("mode").str, "lines", e1.toString)
    assertEquals(e1("comparison")("equal").bool, true, e1.toString)
    assertEquals(
      strings(e1("rowCountProblems")),
      Vector("A: 0 rows read, manifest rowCount 2", "B: 0 rows read, manifest rowCount 2")
    )
    // identical rows, one manifest overstates its count
    val a = writeRun(RunA, aff(matched(RunA, Er1), raw(RunA, Er1)).copy(claimedRows = Some(3)))
    val b = writeRun(RunB, aff(matched(RunB, Er1), raw(RunB, Er1)))
    val r2 = compare(a, b)
    assertDifferentRun(r2, Table, "overstated count")
    val e2 = r2.entry(Table)
    assertEquals(e2("comparison")("equal").bool, true, e2.toString)
    assertEquals(strings(e2("rowCountProblems")), Vector("A: 2 rows read, manifest rowCount 3"))
    // projection (integrity v1 <-> v2) with claimed rows and no files
    val r3 = compare(
      writeRun(RunA, empty("integrity_violation", "graph-integrity-violation-v1", claimed = 1)),
      writeRun(RunB, empty("integrity_violation", "graph-integrity-violation-v2"))
    )
    assertDifferentRun(r3, "integrity_violation", "projection count")
    assertEquals(
      strings(r3.entry("integrity_violation")("rowCountProblems")),
      Vector("A: 0 rows read, manifest rowCount 1")
    )
  }

  // ---------------------------------------------------------------- version gates

  test("integrity_violation: v1 <-> v2 is projected; any other version pair is unsupported") {
    val known = compare(
      writeRun(RunA, empty("integrity_violation", "graph-integrity-violation-v1")),
      writeRun(RunB, empty("integrity_violation", "graph-integrity-violation-v2"))
    )
    assertEquals(known.code, CompareLogicalRows.ExitEqual, known.stdout)
    assertEquals(
      known.entry("integrity_violation")("mode").str,
      "projection:code,windowKey,subjectId,sum(count)"
    )
    val unknown = compare(
      writeRun(RunA, empty("integrity_violation", "graph-integrity-violation-v2")),
      writeRun(RunB, empty("integrity_violation", "graph-integrity-violation-v3"))
    )
    assertUnsupported(unknown, "integrity_violation", "without a documented mapping")
  }

  test("unsupported: a schema version the mapping does not decode") {
    val v2 = "authorship-affiliation-v2"
    val a = writeRun(RunA, aff(matched(RunA, Er1)).copy(version = v2))
    val b = writeRun(RunB, aff(matched(RunB, Er1)).copy(version = v2))
    assertUnsupported(compare(a, b), Table, s"its mapping decodes $Version")
  }

  // ---------------------------------------------------------------- unknown tables

  test("unsupported: an unknown table in both manifests fails visibly with exit 4") {
    val a = writeRun(RunA, aff(matched(RunA, Er1)), mystery)
    val b = writeRun(RunB, aff(matched(RunB, Er1)), mystery)
    val r = compare(a, b)
    assertUnsupported(r, "mystery_table", "no logical-row mapping")
    assert(r.summary.contains("tables not equal: ;"), r.summary)
    assertEqualTable(r, "lines", lines = 1, distinct = 1)
  }

  test("unsupported: an unknown table in one manifest only is not silently listed") {
    val a = writeRun(RunA, aff(matched(RunA, Er1)), mystery)
    val b = writeRun(RunB, aff(matched(RunB, Er1)))
    val r = compare(a, b)
    assertUnsupported(r, "mystery_table", "only in A")
    assertEquals(r.entry("mystery_table")("schemaVersionA").str, "mystery-v1")
  }

  test("unsupported takes precedence over different; both are listed separately") {
    val a = writeRun(RunA, aff(matched(RunA, Er1), raw(RunA, Er1)), mystery)
    val b = writeRun(RunB, aff(matched(RunB, Er1)), mystery)
    val r = compare(a, b)
    assertEquals(r.code, CompareLogicalRows.ExitUnsupported, r.stdout)
    assertEquals(r.doc("outcome").str, "UNSUPPORTED")
    assertEquals(r.entry(Table)("comparison")("equal").bool, false)
    assertEquals(r.entry("mystery_table")("mode").str, "unsupported")
    assert(r.summary.contains(s"tables not equal: $Table;"), r.summary)
    assert(r.summary.contains("unsupported tables: mystery_table;"), r.summary)
  }

  // ---------------------------------------------------------------- manifest problems

  private def dropEntryField(table: String, key: String): ujson.Obj => Unit =
    (m: ujson.Obj) =>
      m.value("tables").arr.foreach { e =>
        if e("tableName").str == table then
          e.obj.remove(key)
          ()
      }

  test("unsupported: a manifest entry without schemaVersion or rowCount, with a report") {
    val b = writeRun(RunB, aff(matched(RunB, Er1)))
    Vector(
      ("schemaVersion", "A: no string schemaVersion"),
      ("rowCount", "A: no numeric rowCount")
    ).foreach { (key, reason) =>
      val a = writeRunWith(RunA, dropEntryField(Table, key))(aff(matched(RunA, Er1)))
      assertUnsupported(compare(a, b), Table, reason)
    }
    // the same for a table present in one manifest only
    val extra = writeRunWith(RunA, dropEntryField("has_topic", "schemaVersion"))(
      aff(matched(RunA, Er1)),
      empty("has_topic", "graph-edge-v2")
    )
    assertUnsupported(compare(extra, b), "has_topic", "A: no string schemaVersion")
  }

  test("unsupported: an export manifest without schemaVersion is reported, not a crash") {
    val a = writeRun(RunA, aff(matched(RunA, Er1)))
    val dropVersion: ujson.Obj => Unit = (m: ujson.Obj) =>
      m.value.remove("schemaVersion")
      ()
    val b = writeRunWith(RunB, dropVersion)(aff(matched(RunB, Er1)))
    val r = compare(a, b)
    assertEquals(r.code, CompareLogicalRows.ExitUnsupported, r.stdout)
    assertEquals(r.doc("outcome").str, "UNSUPPORTED")
    assertEquals(r.doc("allEqual").bool, false)
    assertEquals(
      strings(r.doc("manifestProblems")),
      Vector("B: export manifest: no string schemaVersion")
    )
    assertEquals(r.doc("b")("exportManifestSchemaVersion"), ujson.Null)
    assert(r.summary.contains("manifest problems: 1"), r.summary)
    assertEqualTable(r, "lines", lines = 1, distinct = 1)
  }

object CompareAffiliationSuite:
  val Table = "authorship_affiliation"
  val Version = "authorship-affiliation-v1"

  val RunA = "run-3f1c2a4e-8b7d-4c6a-9e5f-0123456789ab"
  val RunB = "run-7d2e4b1a-5c3f-4e8d-a1b2-c3d4e5f60718"
  val Er1 = "run-0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
  val Er2 = "run-9b8a7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d"

  val W = "dblp:conf/example/Example2024"
  val SourceWork = "openalex:W1234567"
  val SA = s"source-author:$SourceWork#1"
  val SA2 = s"source-author:$SourceWork#2"
  val Researcher = "orcid:0000-0002-1825-0097"
  val Policy = "enrichment-v1"
  val Ror = "institution:ror:05dxps055"
  val OtherRor = "institution:ror:042nb2s44"
  val OpenAlexInstitution = "institution:openalex:I63966007"

  def workLinkId(sourceWork: String): String =
    "work-link:v1:" + ScaleOracle.digest("work-link", W, sourceWork, "er-v1.work")

  def membershipId(researcher: String): String =
    "source-ref-membership:v1:" +
      ScaleOracle.digest("source-ref-membership", researcher, SA, "er-v1.researcher")

  /** SPEC-P6-UPSTREAM-LINKS appendix A vectors. */
  val GoldenMatchedId =
    "authorship-affiliation:v1:ba76d6c9b9bf8c1b5c28de46bc4b20f72d79d4a00f5aacc2dfe84ba8ae4a3ff4"
  val GoldenRawId =
    "authorship-affiliation:v1:09263824dbe950f20ec8cc82988dea914ba75cc33b53adf67d72c29057f116db"

  def affiliationId(targetKey: String, ref: String = SA, policy: String = Policy): String =
    "authorship-affiliation:v1:" +
      ScaleOracle.digest("authorship-affiliation", W, ref, targetKey, policy)

  def obj(fields: (String, ujson.Value)*): ujson.Obj = ujson.Obj.from(fields)

  def provenance(runId: String, inputs: Seq[String]): ujson.Obj = obj(
    "sourceType" -> ujson.Str("SCHOLARCHAIN"),
    "inputRunIds" -> ujson.Arr.from(inputs.map(ujson.Str(_))),
    "supportRef" -> ujson.Str(s"source-authorship:$SA|${workLinkId(SourceWork)}"),
    "step" -> ujson.Str("spark.collaboration-graph"),
    "stepVersion" -> ujson.Str("0.1.0"),
    "policyVersion" -> ujson.Str("er-v1"),
    "runId" -> ujson.Str(runId)
  )

  /** The core golden row (MATCHED_BY_IDENTIFIER, ROR), produced by `runId` from `inputs`. */
  def matched(runId: String, inputs: String*): ujson.Obj = obj(
    "schemaVersion" -> ujson.Str(Version),
    "affiliationId" -> ujson.Str(affiliationId(Ror)),
    "workId" -> ujson.Str(W),
    "workLinkId" -> ujson.Str(workLinkId(SourceWork)),
    "sourceWorkId" -> ujson.Str(SourceWork),
    "sourceAuthorRef" -> ujson.Str(SA),
    "position" -> ujson.Num(1),
    "researcherId" -> ujson.Str(Researcher),
    "researcherIdentityStatus" -> ujson.Str("CONFLICT"),
    "membershipId" -> ujson.Str(membershipId(Researcher)),
    "targetStatus" -> ujson.Str("MATCHED_BY_IDENTIFIER"),
    "institutionId" -> ujson.Str(Ror),
    "institutionScheme" -> ujson.Str("ROR"),
    "evidenceBasis" -> ujson.Str("OPENALEX_AUTHORSHIP"),
    "policyVersion" -> ujson.Str(Policy),
    "provenance" -> provenance(runId, inputs)
  )

  def mutated(row: ujson.Obj)(f: ujson.Obj => Unit): ujson.Obj =
    val copy = ujson.read(ujson.write(row)).obj
    val o = ujson.Obj.from(copy.toSeq)
    f(o)
    o

  private def set(key: String, v: ujson.Value): ujson.Obj => Unit =
    (o: ujson.Obj) => o.value(key) = v

  private def setProvenance(key: String, v: String): ujson.Obj => Unit =
    (o: ujson.Obj) => o.value("provenance").obj(key) = ujson.Str(v)

  private def remove(keys: String*): ujson.Obj => Unit =
    (o: ujson.Obj) => keys.foreach(k => o.value.remove(k))

  private def all(fs: (ujson.Obj => Unit)*): ujson.Obj => Unit =
    (o: ujson.Obj) => fs.foreach(f => f(o))

  /** The raw-string variant (UNMATCHED_RAW_STRING_ONLY, raw index 2). */
  def raw(runId: String, inputs: String*): ujson.Obj =
    mutated(matched(runId, inputs*))(
      all(
        remove("institutionId", "institutionScheme"),
        set("affiliationId", ujson.Str(affiliationId("raw:2"))),
        set("targetStatus", ujson.Str("UNMATCHED_RAW_STRING_ONLY")),
        set("rawAffiliationIndex", ujson.Num(2)),
        set("rawAffiliation", ujson.Str("Department of Examples, Example University"))
      )
    )

  /** Valid single substantive changes of the raw-string row (none is a run ID). */
  val RawMutations: Vector[(String, ujson.Obj => Unit)] = Vector(
    ("researcherIdentityStatus", set("researcherIdentityStatus", ujson.Str("ACCEPTED"))),
    ("rawAffiliation", set("rawAffiliation", ujson.Str("Dept. of Examples, Other University"))),
    (
      "rawAffiliationIndex (consistent ID)",
      all(
        set("rawAffiliationIndex", ujson.Num(3)),
        set("affiliationId", ujson.Str(affiliationId("raw:3")))
      )
    ),
    ("workLinkId", set("workLinkId", ujson.Str(workLinkId("openalex:W7654321")))),
    ("membershipId", set("membershipId", ujson.Str(membershipId("orcid:0000-0001-5109-3700")))),
    ("no researcher", remove("researcherId", "researcherIdentityStatus", "membershipId")),
    ("provenance.supportRef", setProvenance("supportRef", s"source-authorship:$SA|other")),
    ("provenance.stepVersion", setProvenance("stepVersion", "0.1.1"))
  )

  /** Valid single substantive changes of the matched row (IDs kept consistent with the formula).
    */
  val MatchedMutations: Vector[(String, ujson.Obj => Unit)] = Vector(
    (
      "institutionId (other ROR)",
      all(
        set("institutionId", ujson.Str(OtherRor)),
        set("affiliationId", ujson.Str(affiliationId(OtherRor)))
      )
    ),
    (
      "institutionId and institutionScheme (OPENALEX)",
      all(
        set("institutionId", ujson.Str(OpenAlexInstitution)),
        set("institutionScheme", ujson.Str("OPENALEX")),
        set("affiliationId", ujson.Str(affiliationId(OpenAlexInstitution)))
      )
    ),
    (
      "position and sourceAuthorRef",
      all(
        set("position", ujson.Num(2)),
        set("sourceAuthorRef", ujson.Str(SA2)),
        set("affiliationId", ujson.Str(affiliationId(Ror, ref = SA2)))
      )
    ),
    (
      "policyVersion",
      all(
        set("policyVersion", ujson.Str("enrichment-v2")),
        set("affiliationId", ujson.Str(affiliationId(Ror, policy = "enrichment-v2")))
      )
    ),
    ("provenance.step", setProvenance("step", "spark.enrichment")),
    ("provenance.policyVersion", setProvenance("policyVersion", "er-v2")),
    ("provenance.sourceRecordId", setProvenance("sourceRecordId", SourceWork)),
    ("provenance.snapshot", setProvenance("snapshot", "snapshot-1"))
  )

  /** Changes that break a rule of the record (evidence basis, scheme, source-author reference,
    * affiliationId formula, provenance source type): they may take the decode-error path.
    */
  val InvalidMutations: Vector[(String, ujson.Obj => Unit)] = Vector(
    ("evidenceBasis only", set("evidenceBasis", ujson.Str("CROSSREF_AUTHORSHIP"))),
    ("institutionScheme only", set("institutionScheme", ujson.Str("OPENALEX"))),
    ("position only", set("position", ujson.Num(2))),
    ("affiliationId not the formula", set("affiliationId", ujson.Str(affiliationId("raw:9")))),
    ("provenance.sourceType", setProvenance("sourceType", "OPENALEX"))
  )
