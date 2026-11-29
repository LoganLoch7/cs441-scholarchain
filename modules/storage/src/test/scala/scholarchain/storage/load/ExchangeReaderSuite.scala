package scholarchain.storage.load

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import scholarchain.core.enums.DataScope
import scholarchain.core.id.Hashing
import scholarchain.core.model.{LoadExchangeManifest, ResearcherNode, WindowDefinition}
import scholarchain.storage.testkit.{
  BuiltExchange,
  FakeTicker,
  LoadFixture,
  MemoryExchangeSource,
  Samples
}
import scholarchain.storage.testkit.TestKit.right

class ExchangeReaderSuite extends munit.FunSuite:
  private val built = LoadFixture.exchange

  private def verify(
      source: MemoryExchangeSource,
      b: BuiltExchange = built,
      sourceManifest: Option[Array[Byte]] = None,
      expected: Option[String] = None,
      bounds: LoadBounds = LoadBounds.Default
  ): Either[LoadFailure, VerifiedExchange] =
    ExchangeReader.verify(
      source,
      sourceManifest.getOrElse(b.sourceManifestBytes),
      expected.getOrElse(Hashing.sha256Hex(source.manifest)),
      bounds,
      FakeTicker()
    )

  private def refused(r: Either[LoadFailure, Any], kind: FailureKind, code: String): Unit =
    r match
      case Left(f) =>
        assertEquals(f.kind, kind, f.shown)
        assertEquals(f.code, code, f.shown)
      case Right(_) => fail(s"expected $kind/$code")

  /** The manifest with one JSON edit, re-serialised (so only the edited fact differs). */
  private def edited(b: BuiltExchange)(f: ujson.Value => Unit): Array[Byte] =
    val json = ujson.read(new String(b.manifestBytes, UTF_8))
    f(json)
    (ujson.write(json) + "\n").getBytes(UTF_8)

  test("a valid exchange verifies: run IDs, hashes, flags, every table with its rows") {
    val x = right(verify(built.source()))
    assertEquals(x.converterRunId, Samples.converterRun)
    assertEquals(x.sourceExportRunId, Samples.exportRun)
    assertEquals(x.manifestSha256, built.manifestSha256)
    assertEquals(x.sourceExportManifestSha256, Hashing.sha256Hex(built.sourceManifestBytes))
    assertEquals(x.scratchCandidate, true)
    assertEquals(x.dataScope, DataScope.SYNTHETIC_FIXTURE)
    assertEquals(x.tables.map(_.tableName), LoadFixture.data.tables.map(_.name))
    assertEquals(x.stats.map(_.rows), LoadFixture.data.tables.map(_.lines.size.toLong))
    assertEquals(x.totalRows, LoadFixture.data.tables.map(_.lines.size.toLong).sum)
    assert(x.stats.forall(s => s.rows == 0 || s.maxLineBytes > 0))
    assert(x.require(ExchangeTables.Required).isRight)
  }

  test("the fixture covers two windows, a multi-file table, a gzip table and nullable columns") {
    val x = right(verify(built.source()))
    assertEquals(x.manifest.table("window_definition").get.rowCount, 2L)
    assert(x.manifest.table("researcher_node").get.files.size > 1)
    assert(x.manifest.table("institution").get.files.forall(_.path.endsWith(".jsonl.gz")))
    assertEquals(x.manifest.table("coauthored_with").get.pathOnlyColumns, Vector("windowPartition"))
    var windows = Vector.empty[WindowDefinition]
    right(x.rows(ExchangeTables.Windows) { (_, w) =>
      windows = windows :+ w
      Right(())
    })
    assertEquals(windows.map(_.window.windowKey), Vector(Samples.early, Samples.late))
    // a nullable column: the unwindowed work summary has no windowKey key at all
    var withoutWindow = 0
    right(x.rows(ExchangeTables.Summaries) { (line, s) =>
      if s.windowKey.isEmpty then
        withoutWindow += 1
        assert(!line.contains("\"windowKey\""))
      Right(())
    })
    assertEquals(withoutWindow, 1)
  }

  test("rows are streamed as the decoded core records with their canonical lines") {
    val x = right(verify(built.source()))
    var seen = Vector.empty[(String, ResearcherNode)]
    val n = right(x.rows(ExchangeTables.Researchers) { (line, r) =>
      seen = seen :+ (line -> r)
      Right(())
    })
    assertEquals(n, Samples.researchers.size.toLong)
    assertEquals(seen.map(_._2), Samples.researchers)
    assertEquals(seen.map(_._1), LoadFixture.lines(Samples.researchers))
  }

  test("empty tables verify and stream no row (the J5 shape)") {
    val b = LoadFixture.build(LoadFixture.data.j5Like.tables)
    val x = right(verify(b.source(), b))
    assertEquals(x.manifest.table("topic").get.files, Vector.empty)
    assertEquals(right(x.rows(ExchangeTables.Topics)((_, _) => fail("no row expected"))), 0L)
  }

  test("refused: the expected manifest SHA-256 is wrong or malformed, before anything is read") {
    val source = built.source()
    refused(
      verify(source, expected = Some("0" * 64)),
      FailureKind.VERIFICATION,
      "EXCHANGE_MANIFEST_SHA_MISMATCH"
    )
    refused(verify(source, expected = Some("abc")), FailureKind.REFUSED, "EXPECTED_SHA_REQUIRED")
    assertEquals(source.opened, Vector.empty)
  }

  test("refused: the source export manifest bytes are altered") {
    val altered = new String(built.sourceManifestBytes, UTF_8)
      .replace("synthetic fixture", "synthetic fixturE")
      .getBytes(UTF_8)
    refused(
      verify(built.source(), sourceManifest = Some(altered)),
      FailureKind.VERIFICATION,
      "SOURCE_BINDING_FAILED"
    )
  }

  test("refused: scratchCandidate or dataScope flipped in the exchange manifest") {
    val source = built.source()
    source.manifest = edited(built)(_("scratchCandidate") = false)
    refused(verify(source), FailureKind.VERIFICATION, "SOURCE_BINDING_FAILED")
    val scope = built.source()
    scope.manifest = edited(built)(_("dataScope") = "REAL_SAMPLE")
    refused(verify(scope), FailureKind.VERIFICATION, "SOURCE_BINDING_FAILED")
  }

  test("refused: a table's row count or digest differs from the source manifest") {
    val source = built.source()
    source.manifest = edited(built) { m =>
      m("tables")(1)("logicalContentDigest") = "sha256:" + "0" * 64
    }
    refused(verify(source), FailureKind.VERIFICATION, "SOURCE_BINDING_FAILED")
  }

  test("refused: an altered file (same size, other bytes)") {
    val source = built.source()
    val path = "researcher_node/part-00000.jsonl"
    val bytes = source.files(path)
    source.files(path) =
      new String(bytes, UTF_8).replace("Ada Example", "Ada Exampla").getBytes(UTF_8)
    val r = verify(source)
    assert(r.left.exists(_.kind == FailureKind.VERIFICATION), r.toString)
    assert(
      r.left.exists(f => Set("FILE_MISMATCH", "TABLE_CONTENT_MISMATCH").contains(f.code)),
      r.toString
    )
  }

  test("refused: an extra file and a missing file; documented converter side files are allowed") {
    val extra = built.source()
    extra.files("researcher_node/part-99999.jsonl") = Array.emptyByteArray
    refused(verify(extra), FailureKind.VERIFICATION, "UNLISTED_FILE_PRESENT")
    val missing = built.source()
    missing.files.remove("work_node/part-00001.jsonl")
    refused(verify(missing), FailureKind.VERIFICATION, "LISTED_FILE_MISSING")
    val side = built.source()
    ExchangeReader.SideFiles.foreach(side.files(_) = "not read".getBytes(UTF_8))
    assert(verify(side).isRight)
    assert(side.opened.forall(!ExchangeReader.SideFiles(_)), "side files are never opened")
  }

  /** A fixture whose researcher table holds `lines` instead of the valid lines, with matching file
    * hashes and digest, so only the line rule can refuse it.
    */
  private def withResearcherLines(change: Vector[String] => Vector[String]): BuiltExchange =
    LoadFixture.build(LoadFixture.data.tables.map { t =>
      if t.name == "researcher_node" then t.copy(lines = change(t.lines)) else t
    })

  test("refused: a line that is valid JSON but not the canonical wire line") {
    val source = built.source()
    val path = "researcher_node/part-00000.jsonl"
    val text = new String(source.files(path), UTF_8)
      .replaceFirst("\\{\"schemaVersion\"", "{ \"schemaVersion\"")
    source.files(path) = text.getBytes(UTF_8)
    val r = verify(source)
    refused(r, FailureKind.VERIFICATION, "FILE_CONTENT_INVALID")
    assert(r.left.exists(_.detail.contains("line 1")), r.toString)
  }

  test("refused: a blank line, a carriage return, a missing final newline") {
    val path = "researcher_node/part-00000.jsonl"
    def tampered(f: String => String) =
      val source = built.source()
      source.files(path) = f(new String(source.files(path), UTF_8)).getBytes(UTF_8)
      verify(source)
    refused(
      tampered(t => t.replaceFirst("\n", "\n\n")),
      FailureKind.VERIFICATION,
      "FILE_CONTENT_INVALID"
    )
    refused(
      tampered(t => t.replaceFirst("\n", "\r\n")),
      FailureKind.VERIFICATION,
      "FILE_CONTENT_INVALID"
    )
    refused(tampered(_.stripSuffix("\n")), FailureKind.VERIFICATION, "FILE_CONTENT_INVALID")
  }

  test("refused: rows whose provenance.runId was rewritten (digest and file hashes still match)") {
    // the logical-content digest ignores provenance.runId, so only the per-line run check sees it
    val other = Samples.otherRun.value
    val b = withResearcherLines(_.map(_.replace(Samples.exportRun.value, other)))
    val r = verify(b.source(), b)
    refused(r, FailureKind.VERIFICATION, "FILE_CONTENT_INVALID")
    assert(r.left.exists(_.detail.contains("PROVENANCE_INCOMPLETE")), r.toString)
  }

  test("refused: the table digest does not match its lines (a row replaced by another valid row)") {
    val source = built.source()
    val m = built.manifest
    val table = m.table("researcher_node").get
    // swap the content of two equally valid files of ANOTHER build with one researcher renamed
    val renamed = withResearcherLines(_.map(_.replace("Sample Person 3", "Sample Person X")))
    source.files.keys.toVector.filter(_.startsWith("researcher_node/")).foreach(source.files.remove)
    renamed.files.foreach((p, bytes) =>
      if p.startsWith("researcher_node/") then source.files(p) = bytes
    )
    source.manifest = edited(built) { json =>
      val i = m.tables.indexOf(table)
      json("tables")(i)("files") =
        ujson.read(new String(renamed.manifestBytes, UTF_8))("tables")(i)("files")
    }
    refused(verify(source), FailureKind.VERIFICATION, "TABLE_CONTENT_MISMATCH")
  }

  test("bounds refuse and never truncate: rows per table, total rows, files, bytes, line size") {
    def bounded(change: LoadBounds => LoadBounds) =
      val source = built.source()
      val r = verify(source, bounds = change(LoadBounds.Default))
      (r, source)
    val (rows, rowsSource) = bounded(_.copy(maxRowsPerTable = 3))
    refused(rows, FailureKind.BOUNDS, "BOUNDS_EXCEEDED")
    assertEquals(rowsSource.opened, Vector.empty, "declared bounds are checked before any file")
    refused(bounded(_.copy(maxTotalRows = 10))._1, FailureKind.BOUNDS, "BOUNDS_EXCEEDED")
    refused(bounded(_.copy(maxFiles = 2))._1, FailureKind.BOUNDS, "BOUNDS_EXCEEDED")
    refused(bounded(_.copy(maxFileBytes = 100))._1, FailureKind.BOUNDS, "BOUNDS_EXCEEDED")
    refused(bounded(_.copy(maxTotalBytes = 1000))._1, FailureKind.BOUNDS, "BOUNDS_EXCEEDED")
    refused(bounded(_.copy(maxLineBytes = 64))._1, FailureKind.VERIFICATION, "FILE_CONTENT_INVALID")
    refused(bounded(_.copy(maxFiles = 0))._1, FailureKind.REFUSED, "INVALID_BOUNDS")
  }

  test("a decompression bound stops a gzip table") {
    val r = verify(built.source(), bounds = LoadBounds.Default.copy(maxDecompressedFileBytes = 64))
    refused(r, FailureKind.VERIFICATION, "FILE_CONTENT_INVALID")
  }

  test("a file changed AFTER verification yields no row and no bytes") {
    val source = built.source()
    val x = right(verify(source))
    val path = "researcher_node/part-00000.jsonl"
    source.files(path) = new String(source.files(path), UTF_8).replace("Ada", "Eve").getBytes(UTF_8)
    var rows = 0
    val r = x.rows(ExchangeTables.Researchers) { (_, _) =>
      rows += 1
      Right(())
    }
    refused(r, FailureKind.VERIFICATION, "FILE_CHANGED_AFTER_VERIFICATION")
    assertEquals(rows, 0)
    val ref = x.manifest.table("researcher_node").get.files.head
    refused(x.fileBytes(ref), FailureKind.VERIFICATION, "FILE_CHANGED_AFTER_VERIFICATION")
  }

  test("a table of another row schema version is refused for a typed read") {
    val b = LoadFixture.build(LoadFixture.data.tables.filterNot(_.name == "topic"))
    val x = right(verify(b.source(), b))
    refused(x.require(ExchangeTables.Required), FailureKind.REFUSED, "REQUIRED_TABLE_MISSING")
    refused(
      x.rows(ExchangeTables.Topics)((_, _) => Right(())),
      FailureKind.REFUSED,
      "REQUIRED_TABLE_MISSING"
    )
  }

  test("a local directory source reads the same artifact and refuses symbolic links") {
    val dir = Files.createTempDirectory("scholarchain-exchange-fixture")
    try
      built.files.foreach { (path, bytes) =>
        val p = path.split('/').foldLeft(dir)(_.resolve(_))
        Files.createDirectories(p.getParent)
        Files.write(p, bytes)
      }
      Files.write(dir.resolve(LoadExchangeManifest.FileName), built.manifestBytes)
      Files.write(dir.resolve("verification-summary.txt"), "side file".getBytes(UTF_8))
      val local = LocalExchangeSource(dir)
      val x = right(
        ExchangeReader.verify(
          local,
          built.sourceManifestBytes,
          built.manifestSha256,
          LoadBounds.Default,
          FakeTicker()
        )
      )
      assertEquals(x.totalRows, LoadFixture.data.tables.map(_.lines.size.toLong).sum)
      assert(local.open("../outside").isLeft)
      val link = dir.resolve("topic").resolve("link.jsonl")
      Files.createSymbolicLink(link, dir.resolve("topic").resolve("part-00000.jsonl"))
      val again = ExchangeReader.verify(
        local,
        built.sourceManifestBytes,
        built.manifestSha256,
        LoadBounds.Default,
        FakeTicker()
      )
      refused(again, FailureKind.VERIFICATION, "LISTING_FAILED")
    finally
      val all = Files.walk(dir)
      try all.sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.delete(p))
      finally all.close()
  }
