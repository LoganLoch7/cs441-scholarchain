package scholarchain.spark

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.zip.GZIPInputStream

import scala.jdk.CollectionConverters.*

import org.apache.spark.sql.Row
import org.apache.spark.sql.functions.col

import scholarchain.core.enums.LoadCompression
import scholarchain.core.id.{Hashing, RunId}
import scholarchain.core.json.Wire
import scholarchain.core.model.*
import scholarchain.core.provenance.RunManifest
import scholarchain.spark.exchange.{LoadExchange, RunLoadExchange}
import scholarchain.spark.jobs.{Canonical, Collaboration, Enrichment, RunScope}
import scholarchain.spark.output.{ConsumerHandoff, Export, ListingBudget, Tables}
import scholarchain.spark.schema.{RowJson, SparkSchemas}

/** Phase 7 dependency: the load-exchange converter ([[LoadExchange]], [[RunLoadExchange]]) on one
  * small SYNTHETIC export written by the accepted export writer (`Export.run`; fixture F1, three
  * windows): round trip of windowed, unwindowed and empty tables with nullable, LONG, DOUBLE,
  * array, map and struct columns; digest equality with the source manifest; the refusals;
  * determinism.
  */
class LoadExchangeSuite extends SparkSuite:
  private val ExportRun = Ids.RunId
  private val RunA = "run-aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
  private val RunB = "run-bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
  private val Revision = "4a9bcc3f151d4148df4db08f8fbdd3f22dd1df60"

  /** Several table kinds: unwindowed, windowed (path-only windowPartition), empty with one file
    * (topic), empty without a file (capped_work), arrays, a map (affiliated_with), structs. The
    * fixture export leaves k_core, path_evidence and semantic_summary empty.
    */
  private val Selected = Vector(
    "window_definition",
    "researcher_node",
    "work_node",
    "mention_resolution",
    "researcher_collaboration_metrics",
    "coauthored_with",
    "coauthor_edge_support",
    "k_core",
    "path_evidence",
    "semantic_summary",
    "institution",
    "affiliated_with",
    "topic",
    "capped_work"
  )

  /** The source export, written by the accepted `Export.run` (validation, logical-content-v2
    * digests, Parquet layout, checksum side dataset, manifest cross-check). To keep the suite
    * short, only the cheap jobs run (canonical tables, enrichment, collaboration); every other
    * table of the export is EMPTY. `export-manifest.json` is written as the entry point writes it
    * (one canonical Wire line and a newline).
    */
  private lazy val exp: Path =
    val spark = TestSpark.spark
    val ctx = Params.ctx(Params.params(cap = 10))
    val out = TestSpark.newDir("exchange-export-").resolve("run")
    RunScope.run {
      val in = F1.fixture.frames
      val canonical = Canonical.run(ctx, in)
      val enrichment = Enrichment.run(ctx, in, canonical)
      val removed = canonical.counters.toMap.getOrElse("duplicateWorkLinesRemoved", 0L)
      val collab = Collaboration.run(ctx, canonical, removed)
      val produced = canonical.tables ++ enrichment.tables ++ collab.tables +
        (Tables.WindowDefinitionT.name -> SparkSchemas.recordsToFrame(
          spark,
          collab.windowDefinitions,
          Tables.WindowDefinitionT.schema
        ))
      val tables = Tables.all
        .filterNot(t => t == Tables.IntegrityViolationT || t == Tables.StageCountT)
        .map(t =>
          t.name -> produced.getOrElse(t.name, SparkSchemas.rowsToFrame(spark, Seq.empty, t.struct))
        )
        .toMap
      val res = Export.run(
        spark,
        ctx,
        out.toString,
        tables,
        SparkSchemas.rowsToFrame(spark, Seq.empty, Tables.IntegrityViolationT.struct),
        Vector.empty,
        collab.windowDefinitions,
        ListingBudget.forRun()
      )
      assertEquals(res.integrityRows, 0L)
      val line = Wire.encode(res.manifest).fold(f => fail(f.toString), identity)
      Files.writeString(out.resolve("export-manifest.json"), line + "\n", UTF_8)
    }
    out

  private lazy val manifestBytes = Files.readAllBytes(exp.resolve("export-manifest.json"))
  private lazy val sha = Hashing.sha256Hex(manifestBytes)
  private lazy val em: ExportManifestV2 =
    ConsumerHandoff.decodeExportManifest(manifestBytes).fold(e => fail(e), identity)
  private def sourceTable(name: String): ExportTableV2 = em.tables.find(_.tableName == name).get

  private def newOut(): Path = TestSpark.newDir("exchange-out-").resolve("artifact")

  private def cli(
      exportDir: Path,
      out: Path,
      runId: String,
      tables: Vector[String] = Selected,
      expect: String = sha,
      extra: Vector[String] = Vector.empty
  ): Int =
    RunLoadExchange.run(
      Vector(
        "--export-dir",
        exportDir.toString,
        "--out",
        out.toString,
        "--tables",
        tables.mkString(","),
        "--expect-manifest-sha256",
        expect,
        "--code-revision",
        Revision,
        "--tree-state",
        "dirty",
        "--run-id",
        runId,
        "--created-at",
        "2026-11-28T00:00:00Z"
      ) ++ extra
    )

  private def config(out: Path, tables: Vector[String], afterWrite: Path => Unit) =
    LoadExchange.Config(
      exportDir = exp,
      outDir = out,
      tables = tables,
      selection = "tables",
      runId = RunId.parse(RunA).toOption.get,
      expectedManifestSha256 = sha,
      compression = LoadCompression.NONE,
      linesPerFile = 5L,
      codeRevision = Revision,
      treeState = "dirty",
      createdAt = "2026-11-28T00:00:00Z",
      afterWrite = afterWrite
    )

  private def manifestOf(out: Path): LoadExchangeManifest =
    val text = Files.readString(out.resolve(LoadExchangeManifest.FileName), UTF_8)
    assert(text.endsWith("\n") && text.count(_ == '\n') == 1, "one canonical line")
    Wire.decode[LoadExchangeManifest](text.stripSuffix("\n")).fold(f => fail(f.toString), identity)

  private def published(out: Path): Boolean =
    Files.exists(out.resolve(LoadExchangeManifest.FileName))

  private def gunzip(bytes: Array[Byte]): Array[Byte] =
    val in = GZIPInputStream(ByteArrayInputStream(bytes))
    try in.readAllBytes()
    finally in.close()

  /** The decompressed lines of one table, in file order. */
  private def linesOf(out: Path, t: LoadExchangeTable): Vector[String] =
    t.files.flatMap { f =>
      val stored = Files.readAllBytes(out.resolve(f.path))
      val text =
        String(if f.compression == LoadCompression.GZIP then gunzip(stored) else stored, UTF_8)
      assert(text.isEmpty || text.endsWith("\n"), f.path)
      text.split('\n').toVector.filter(_.nonEmpty)
    }

  /** Every regular file under `dir`, relative, sorted. */
  private def files(dir: Path): Vector[String] =
    val s = Files.walk(dir)
    try
      s.iterator()
        .asScala
        .filter(Files.isRegularFile(_))
        .map(dir.relativize(_).toString)
        .toVector
        .sorted
    finally s.close()

  private def copyTree(from: Path, prefix: String): Path =
    val to = TestSpark.newDir(prefix).resolve("run")
    val s = Files.walk(from)
    try
      s.iterator().asScala.foreach { p =>
        val target = to.resolve(from.relativize(p).toString)
        if Files.isDirectory(p) then Files.createDirectories(target)
        else
          Files.createDirectories(target.getParent)
          Files.copy(p, target)
      }
    finally s.close()
    to

  private def firstParquet(root: Path, table: String): Path =
    val dir = root.resolve(s"run_id=$ExportRun/$table")
    val s = Files.walk(dir)
    try s.iterator().asScala.filter(_.getFileName.toString.endsWith(".parquet")).toVector.min
    finally s.close()

  /** A value with its runtime numeric class, so that INT, LONG and DOUBLE never compare equal. */
  private def norm(v: Any): Any = v match
    case null                          => null
    case r: Row                        => r.toSeq.toList.map(norm)
    case s: scala.collection.Seq[?]    => s.toList.map(norm)
    case m: scala.collection.Map[?, ?] =>
      m.toList.map((k, x) => (k.toString, norm(x))).sortBy(_._1)
    case n: java.lang.Number => (n.getClass.getSimpleName, n.toString)
    case x                   => x

  /** The base conversion: files of at most 5 lines, uncompressed. */
  private lazy val base: Path =
    val out = newOut()
    assertEquals(cli(exp, out, RunA, extra = Vector("--lines-per-file", "5")), 0)
    out

  test("round trip: every table equals the source in rows, digest and content; manifest binds") {
    val m = manifestOf(base)
    assertEquals(LoadExchangeManifest.validate(m), Vector.empty)
    assertEquals(LoadExchangeManifest.crossCheck(m, em, sha), Vector.empty)
    assertEquals(m.runId.value, RunA)
    assertEquals(m.sourceExportRunId.value, ExportRun)
    assertEquals(m.sourceExportManifestSha256, sha)
    assertEquals(m.scratchCandidate, em.scratchCandidate)
    assertEquals(m.dataScope, em.dataScope)
    assertEquals(m.rowEncoding, "wire-line-v1")
    assertEquals(m.provenance.step, LoadExchange.StepName)
    assertEquals(m.provenance.stepVersion, LoadExchange.StepVersion)
    assertEquals(m.provenance.inputRunIds.map(_.value), Vector(ExportRun))
    // source-manifest order, exactly the selected tables
    assertEquals(m.tables.map(_.tableName), em.tables.map(_.tableName).filter(Selected.contains))
    assert(m.tables.exists(_.files.size > 1), "a table is split into several files")
    m.tables.foreach { t =>
      val s = sourceTable(t.tableName)
      assertEquals(t.rowCount, s.rowCount, t.tableName)
      assertEquals(t.logicalContentDigest, s.logicalContentDigest, t.tableName)
      assertEquals(t.columns, s.columns, t.tableName)
      assertEquals(t.pathOnlyColumns, s.partitionKeys, t.tableName)
      // every file read back; every line canonical, of the export run; the digest recomputed
      val digest = LoadExchangeRows.TableDigest()
      t.files.foreach { f =>
        val bytes = Files.readAllBytes(base.resolve(f.path))
        val observed = LoadExchangeManifest.ObservedFile(
          bytes.length.toLong,
          Hashing.sha256Hex(bytes),
          bytes.count(_ == '\n'.toByte).toLong
        )
        assertEquals(LoadExchangeManifest.checkFile(f, observed), Vector.empty)
        assert(f.lines >= 1 && f.lines <= 5, f.path)
        assert(f.path.matches(s"${t.tableName}/part-\\d{5}\\.jsonl"), f.path)
      }
      val lines = linesOf(base, t)
      assertEquals(lines, lines.sortWith((a, b) => LoadExchange.compareUtf8(a, b) < 0), t.tableName)
      lines.foreach { l =>
        assertEquals(LoadExchangeRows.checkLine(t.rowSchemaVersion, l), Right(()))
        assertEquals(LoadExchange.runIdOf(l), Some(ExportRun))
        assert(!ujson.read(l).obj.contains("windowPartition"), "path-only column in a line")
        assertEquals(digest.add(l), Right(()))
      }
      val content = digest.result().fold(e => fail(e), identity)
      assertEquals(LoadExchangeManifest.checkTableContent(t, content), Vector.empty)
      assertEquals(content.logicalContentDigest, s.logicalContentDigest, t.tableName)
      // independent content comparison: the lines decoded to typed rows = the Parquet rows
      val cols = LoadExchangeRows.schemaOf(t.rowSchemaVersion).get.columns
      val fromLines = lines.map(l => norm(RowJson.toRow(ujson.read(l), cols)).toString).sorted
      val dir = exp.resolve(s"run_id=$ExportRun/${t.tableName}")
      val fromParquet =
        if s.fileCount == 0 then Vector.empty
        else
          TestSpark.spark.read
            .parquet(dir.toString)
            .select(cols.map(c => col(c.name))*)
            .collect()
            .toVector
            .map(r => norm(r).toString)
            .sorted
      assertEquals(fromLines, fromParquet, t.tableName)
    }
    // nothing but the recorded files, the run manifest, the summary and the manifest
    assertEquals(
      files(base).toSet,
      m.tables.flatMap(_.files.map(_.path)).toSet ++ Set(
        LoadExchange.RunManifestPath,
        LoadExchange.SummaryFile,
        LoadExchangeManifest.FileName
      )
    )
  }

  test("windowed, empty, nullable and typed columns survive") {
    val m = manifestOf(base)
    def table(n: String) = m.table(n).getOrElse(fail(s"no table $n"))
    def objects(n: String) = linesOf(base, table(n)).map(l => ujson.read(l).obj)
    // windowed: the in-file windowKey is kept, every configured window occurs
    val metrics = table("researcher_collaboration_metrics")
    assertEquals(metrics.pathOnlyColumns, Vector("windowPartition"))
    assert(metrics.columns.exists(_.name == "windowPartition"))
    assert(metrics.rowCount > 0)
    assertEquals(
      objects("researcher_collaboration_metrics").map(_("windowKey").str).toSet,
      em.windows.map(_.window.windowKey.value).toSet
    )
    // empty tables: listed with zero rows, no file, the source's (empty) digest
    Vector("topic", "capped_work").foreach { n =>
      assertEquals(table(n).rowCount, 0L, n)
      assertEquals(table(n).files, Vector.empty, n)
      assertEquals(table(n).logicalContentDigest, sourceTable(n).logicalContentDigest, n)
    }
    assertEquals(sourceTable("topic").fileCount, 1L)
    assertEquals(sourceTable("capped_work").fileCount, 0L)
    // a nullable column is an absent key when null and present otherwise (never `null`)
    val nullable = for
      t <- m.tables
      c <- t.lineColumns if c.nullable
      os = linesOf(base, t).map(l => ujson.read(l).obj)
      if os.exists(_.contains(c.name)) && os.exists(!_.contains(c.name))
    yield s"${t.tableName}.${c.name}"
    assert(nullable.contains("work_node.year"), nullable.toString)
    m.tables.foreach(t => linesOf(base, t).foreach(l => assert(!l.contains(":null"), l)))
    // LONG, DOUBLE, ARRAY, MAP and STRUCT columns occur and keep their JSON form
    def typed(render: String => Boolean): Vector[(String, ExportColumn)] =
      m.tables
        .filter(_.rowCount > 0)
        .flatMap(t => t.lineColumns.filter(c => render(c.logicalType)).map(t.tableName -> _))
    val longs = typed(_ == "LONG")
    val doubles = typed(_ == "DOUBLE")
    val arrays = typed(_.startsWith("ARRAY<"))
    val maps = typed(_.startsWith("MAP<"))
    val structs = typed(_.startsWith("STRUCT<"))
    assert(
      longs.nonEmpty && doubles.nonEmpty && arrays.nonEmpty && maps.nonEmpty && structs.nonEmpty
    )
    def values(tc: (String, ExportColumn)) = objects(tc._1).flatMap(_.get(tc._2.name))
    longs.foreach { tc =>
      values(tc).foreach(v => assert(v.num == v.num.toLong.toDouble, s"$tc $v"))
      // written as an integer literal, never with a fraction or an exponent
      linesOf(base, table(tc._1)).foreach { l =>
        s""""${tc._2.name}":([^,}]*)""".r
          .findFirstMatchIn(l)
          .foreach(x => assert(x.group(1).matches("-?\\d+"), s"$tc ${x.group(1)}"))
      }
    }
    doubles.foreach(tc => values(tc).foreach(v => assert(v.numOpt.nonEmpty, s"$tc $v")))
    arrays.foreach(tc => values(tc).foreach(v => assert(v.arrOpt.nonEmpty, s"$tc $v")))
    maps.foreach(tc => values(tc).foreach(v => assert(v.objOpt.nonEmpty, s"$tc $v")))
    structs.foreach(tc => values(tc).foreach(v => assert(v.objOpt.nonEmpty, s"$tc $v")))
    assert(doubles.flatMap(values).nonEmpty && arrays.flatMap(values).exists(_.arr.nonEmpty))
  }

  test("the converter's run manifest and summary name the source, the inputs and the outputs") {
    val text = Files.readString(base.resolve(LoadExchange.RunManifestPath), UTF_8)
    val rm = Wire.decode[RunManifest](text.stripSuffix("\n")).fold(f => fail(f.toString), identity)
    assertEquals(RunManifest.validate(rm), Vector.empty)
    assertEquals(rm.runId.value, RunA)
    assertEquals(rm.parentRunIds.map(_.value), Vector(ExportRun))
    assertEquals(rm.step, LoadExchange.StepName)
    assertEquals(rm.stepVersion, LoadExchange.StepVersion)
    assertEquals(rm.codeRevision, Revision)
    assertEquals(rm.inputs.map(_.checksum), Vector(s"sha256:$sha"))
    assert(rm.inputs.head.uri.endsWith("/export-manifest.json"), rm.inputs.head.uri)
    assertEquals(rm.parameters("loadExchange.sourceExportRunId"), ExportRun)
    assertEquals(rm.parameters("loadExchange.manifestFile"), LoadExchangeManifest.FileName)
    assertEquals(rm.parameters("loadExchange.linesPerFile"), "5")
    assertEquals(rm.parameters("loadExchange.compression"), "none")
    assert(rm.outputSchemaVersions.contains("load-exchange-manifest-v1"))
    val summary = Files.readString(base.resolve(LoadExchange.SummaryFile), UTF_8)
    val m = manifestOf(base)
    m.tables.foreach { t =>
      val line = s"${t.tableName} ${t.rowCount} ${t.files.size} "
      assert(summary.linesIterator.exists(l => l.startsWith(line) && l.endsWith(" MATCH")), line)
    }
    assert(!summary.contains("MISMATCH"))
    assert(summary.contains(s"sourceExportManifestSha256 $sha"))
  }

  test("determinism: a second run writes identical JSONL bytes; only the manifests differ") {
    // windowed, unwindowed, map-carrying and empty tables (a subset keeps the suite short)
    val tables = Vector(
      "researcher_collaboration_metrics",
      "coauthored_with",
      "work_node",
      "affiliated_with",
      "topic"
    )
    val out = newOut()
    assertEquals(cli(exp, out, RunB, tables, extra = Vector("--lines-per-file", "5")), 0)
    val (first, b) = (manifestOf(base), manifestOf(out))
    val a = first.copy(tables = first.tables.filter(t => tables.contains(t.tableName)))
    assertEquals(a.tables, b.tables) // paths, sizes, SHA-256, lines, digests
    assert(b.tables.flatMap(_.files).size > b.tables.size, "several files per table")
    b.tables.flatMap(_.files).foreach { f =>
      assert(
        java.util.Arrays.equals(
          Files.readAllBytes(base.resolve(f.path)),
          Files.readAllBytes(out.resolve(f.path))
        ),
        f.path
      )
    }
    assertNotEquals(a.runId, b.runId)
    assertEquals(a.copy(runId = b.runId, provenance = b.provenance), b)
  }

  test("gzip and another split hold the same lines; file refs are of the stored bytes") {
    val out = newOut()
    val tables = Vector("researcher_collaboration_metrics", "work_node", "topic")
    assertEquals(cli(exp, out, RunB, tables, extra = Vector("--compression", "gzip")), 0)
    val (m, plain) = (manifestOf(out), manifestOf(base))
    assertEquals(LoadExchangeManifest.crossCheck(m, em, sha), Vector.empty)
    m.tables.foreach { t =>
      assertEquals(t.files.size, if t.rowCount == 0 then 0 else 1, t.tableName)
      t.files.foreach { f =>
        assertEquals(f.compression, LoadCompression.GZIP)
        assert(f.path.endsWith(".jsonl.gz"), f.path)
        val stored = Files.readAllBytes(out.resolve(f.path))
        assertEquals(f.sizeBytes, stored.length.toLong)
        assertEquals(f.sha256Hex, Hashing.sha256Hex(stored))
        assertEquals(f.lines, gunzip(stored).count(_ == '\n'.toByte).toLong)
      }
      assertEquals(linesOf(out, t), linesOf(base, plain.table(t.tableName).get), t.tableName)
    }
  }

  private def refused(code: Int, out: Path): Unit =
    assertEquals(code, 3)
    assert(!published(out), "a refused run publishes no manifest")

  test("refusal: the manifest SHA-256 differs from --expect-manifest-sha256") {
    val out = newOut()
    refused(cli(exp, out, RunB, expect = "0" * 64), out)
    assert(!Files.exists(out), "nothing is written")
  }

  test("refusal: an altered data file, a missing data file, an unlisted data file") {
    val altered = copyTree(exp, "exchange-altered-")
    val victim = firstParquet(altered, "work_node")
    val bytes = Files.readAllBytes(victim)
    bytes(bytes.length / 2) = (bytes(bytes.length / 2) ^ 0x01).toByte
    Files.write(victim, bytes)
    val out1 = newOut()
    refused(cli(altered, out1, RunB), out1)
    // the altered table is not selected: its bytes are not part of this conversion
    val out1b = newOut()
    assertEquals(cli(altered, out1b, RunB, Vector("researcher_node")), 0)

    val missing = copyTree(exp, "exchange-missing-")
    Files.delete(firstParquet(missing, "coauthored_with"))
    val out2 = newOut()
    refused(cli(missing, out2, RunB), out2)

    val extra = copyTree(exp, "exchange-extra-")
    val src = firstParquet(extra, "researcher_node")
    Files.copy(src, src.resolveSibling("part-99999-unlisted.zstd.parquet"))
    val out3 = newOut()
    refused(cli(extra, out3, RunB), out3)
    Vector(out1, out2, out3).foreach(o => assert(!Files.exists(o), "nothing is written"))
  }

  test("refusal: a checksum side file that differs from the manifest, or names other bytes") {
    def sideFile(root: Path): Path =
      root.resolve(s"run_id=$ExportRun/${em.checksumFiles.head.path}")
    // (a) the side file's bytes differ from checksumFiles
    val a = copyTree(exp, "exchange-side-a-")
    Files.writeString(sideFile(a), Files.readString(sideFile(a), UTF_8) + "\n", UTF_8)
    val outA = newOut()
    refused(cli(a, outA, RunB), outA)
    // (b) an unlisted side file
    val b = copyTree(exp, "exchange-side-b-")
    Files.writeString(sideFile(b).resolveSibling("part-99999-unlisted.txt"), "", UTF_8)
    val outB = newOut()
    refused(cli(b, outB, RunB), outB)
  }

  test("refusal: unknown or repeated table, a selection the export lacks, bad requests") {
    val out = newOut()
    refused(cli(exp, out, RunB, Vector("work_node", "no_such_table")), out)
    refused(cli(exp, out, RunB, Vector("work_node", "work_node")), out)
    // storage-v1 names authorship_affiliation, which an export without --er-link-run lacks
    assert(!em.tables.exists(_.tableName == "authorship_affiliation"))
    val storage = RunLoadExchange.run(
      Vector(
        "--export-dir",
        exp.toString,
        "--out",
        out.toString,
        "--selection",
        "storage-v1",
        "--expect-manifest-sha256",
        sha,
        "--code-revision",
        Revision
      )
    )
    refused(storage, out)
    // the converter run must be a new run
    refused(cli(exp, out, ExportRun), out)
    assert(!Files.exists(out), "nothing is written")
    // usage errors (exit 2): no selection, both, a non-local master, a remote path, no pinned SHA
    def usage(args: String*) = assertEquals(RunLoadExchange.run(args.toVector), 2, args.toString)
    val common =
      Vector("--export-dir", exp.toString, "--out", out.toString, "--code-revision", Revision)
    val pinned = common ++ Vector("--expect-manifest-sha256", sha)
    usage(pinned*)
    usage((pinned ++ Vector("--tables", "work_node", "--selection", "storage-v1"))*)
    usage((pinned ++ Vector("--tables", "work_node", "--master", "yarn"))*)
    usage((common ++ Vector("--tables", "work_node"))*)
    usage((pinned ++ Vector("--tables", "work_node", "--compression", "zstd"))*)
    usage(
      "--export-dir",
      "s3://bucket/export",
      "--out",
      out.toString,
      "--tables",
      "work_node",
      "--expect-manifest-sha256",
      sha,
      "--code-revision",
      Revision
    )
    assertEquals(LoadExchange.StorageV1.size, 26)
    assertEquals(LoadExchange.StorageV1.distinct.size, 26)
  }

  test("refusal: a non-empty output directory, or one inside the export") {
    val out = newOut()
    Files.createDirectories(out)
    Files.writeString(out.resolve("already-here.txt"), "x", UTF_8)
    refused(cli(exp, out, RunB, Vector("work_node")), out)
    assertEquals(files(out), Vector("already-here.txt"))
    val file = TestSpark.newDir("exchange-file-").resolve("a-file")
    Files.writeString(file, "x", UTF_8)
    assertEquals(cli(exp, file, RunB, Vector("work_node")), 3)
    assertEquals(cli(exp, exp.resolve("inside"), RunB, Vector("work_node")), 3)
    assert(!Files.exists(exp.resolve("inside")))
    // an existing but EMPTY directory is accepted
    val empty = newOut()
    Files.createDirectories(empty)
    assertEquals(cli(exp, empty, RunB, Vector("work_node")), 0)
  }

  test("a row whose provenance.runId is not the source export run is rejected") {
    val t = sourceTable("work_node")
    val cols = LoadExchangeRows.schemaOf(t.schemaVersion).get.columns
    val row = TestSpark.spark.read
      .parquet(exp.resolve(s"run_id=$ExportRun/work_node").toString)
      .select(cols.map(c => col(c.name))*)
      .head()
    assert(LoadExchange.lineOf(t.schemaVersion, cols, row, ExportRun).isRight)
    val other = LoadExchange.lineOf(t.schemaVersion, cols, row, RunB)
    assert(other.left.exists(_.contains("provenance.runId is not the source export run")), other)
    // a LONG that the Row -> JSON bridge cannot carry exactly is rejected, never rounded
    val wd = sourceTable("window_definition")
    val wcols = LoadExchangeRows.schemaOf(wd.schemaVersion).get.columns
    val wrow = TestSpark.spark.read
      .parquet(exp.resolve(s"run_id=$ExportRun/window_definition").toString)
      .select(wcols.map(c => col(c.name))*)
      .head()
    val longIndex = wcols.indexWhere(_.logicalType == scholarchain.core.schema.LogicalType.LONG)
    assert(longIndex >= 0)
    val huge = new org.apache.spark.sql.catalyst.expressions.GenericRowWithSchema(
      wrow.toSeq.updated(longIndex, (1L << 53) + 1L).toArray,
      wrow.schema
    )
    assert(LoadExchange.lineOf(wd.schemaVersion, wcols, wrow, ExportRun).isRight)
    val inexact = LoadExchange.lineOf(wd.schemaVersion, wcols, huge, ExportRun)
    assert(inexact.left.exists(_.contains("beyond +-2^53")), inexact)
  }

  test("non-ASCII text: the line order is the UTF-8 byte order; a line round-trips canonically") {
    // U+FFFF sorts BEFORE a supplementary character in UTF-8 bytes (after it in UTF-16 units)
    val texts = Vector("z", "a", "￿", "😀", "é", "Z", "ż", "数据", "~", "", "a b", "é")
    val frame = SparkSchemas.rowsToFrame(
      TestSpark.spark,
      texts.map(t => Row(t, null)),
      LoadExchange.LineSchema
    )
    val sorted = LoadExchange
      .sortedLines(frame, texts.size.toLong, rowsPerPartition = 3L)
      .toLocalIterator()
      .asScala
      .map(_.getString(0))
      .toVector
    assertEquals(sorted, texts.sortWith((a, b) => LoadExchange.compareUtf8(a, b) < 0))
    assert(sorted.indexOf("￿") < sorted.indexOf("😀"))
    // a row with non-ASCII text: canonical line, stable under checkLine and a UTF-8 round trip
    val t = sourceTable("work_node")
    val cols = LoadExchangeRows.schemaOf(t.schemaVersion).get.columns
    val row = TestSpark.spark.read
      .parquet(exp.resolve(s"run_id=$ExportRun/work_node").toString)
      .select(cols.map(c => col(c.name))*)
      .head()
    val title = "Żółć – 数据 😀 \"quoted\" back\\slash"
    val changed = new org.apache.spark.sql.catalyst.expressions.GenericRowWithSchema(
      row.toSeq.updated(cols.indexWhere(_.name == "title"), title).toArray,
      row.schema
    )
    val line =
      LoadExchange.lineOf(t.schemaVersion, cols, changed, ExportRun).fold(fail(_), identity)
    assertEquals(LoadExchangeRows.checkLine(t.schemaVersion, line), Right(()))
    assertEquals(String(line.getBytes(UTF_8), UTF_8), line)
    assertEquals(ujson.read(line)("title").str, title)
    assertEquals(LoadExchange.strictUtf8(line.getBytes(UTF_8)), Right(line))
  }

  test("read-back verification: a written file that changed fails and no manifest is published") {
    def tamper(edit: String => String)(out: Path): Unit =
      val f = out.resolve("work_node/part-00000.jsonl")
      Files.writeString(f, edit(Files.readString(f, UTF_8)), UTF_8)
    def failing(edit: String => String, expected: String): Unit =
      val out = newOut()
      val e = intercept[LoadExchange.VerificationFailure] {
        LoadExchange.run(TestSpark.spark, config(out, Vector("work_node"), tamper(edit)))
      }
      assert(e.getMessage.contains(expected), e.getMessage)
      assert(!published(out))
      assert(!Files.exists(out.resolve(LoadExchange.SummaryFile)))
    // another run in a row's provenance
    failing(_.replaceFirst(ExportRun, RunB), "provenance.runId is not the source export run")
    // a dropped line: the row count and the digest no longer equal the source manifest
    failing(s => s.substring(s.indexOf('\n') + 1), "lines")
    // a control: the untouched run publishes
    val ok = newOut()
    val r = LoadExchange.run(TestSpark.spark, config(ok, Vector("work_node"), _ => ()))
    assert(published(ok))
    assertEquals(r.manifestSha256, Hashing.sha256Hex(Files.readAllBytes(r.manifestPath)))
    // read-back of a consistent file whose rows name another run, and of a non-canonical line
    val src = LoadExchange.verifySource(config(ok, Vector("work_node"), _ => ()))
    val st = src.tables.head
    val table = r.manifest.table("work_node").get
    def rewrite(edit: String => String): (Path, LoadExchange.Written) =
      val dir = newOut()
      val refs = table.files.map { f =>
        val bytes = edit(Files.readString(ok.resolve(f.path), UTF_8)).getBytes(UTF_8)
        Files.createDirectories(dir.resolve(f.path).getParent)
        Files.write(dir.resolve(f.path), bytes)
        f.copy(sizeBytes = bytes.length.toLong, sha256Hex = Hashing.sha256Hex(bytes))
      }
      (dir, LoadExchange.Written(refs))
    val (same, sameRefs) = rewrite(identity)
    assertEquals(LoadExchange.readBack(same, st, sameRefs, src.runId).table, table)
    val (foreign, foreignRefs) = rewrite(_.replace(ExportRun, RunB))
    val e1 = intercept[LoadExchange.VerificationFailure] {
      LoadExchange.readBack(foreign, st, foreignRefs, src.runId)
    }
    assert(e1.getMessage.contains("provenance.runId is not the source export run"), e1.getMessage)
    val (spaced, spacedRefs) = rewrite(_.replace("{\"schemaVersion\":", "{ \"schemaVersion\":"))
    val e2 = intercept[LoadExchange.VerificationFailure] {
      LoadExchange.readBack(spaced, st, spacedRefs, src.runId)
    }
    assert(e2.getMessage.contains("not its canonical wire-line-v1 encoding"), e2.getMessage)
    def failsReadBack(edit: String => String, expected: String): Unit =
      val (dir, refs) = rewrite(edit)
      val e = intercept[LoadExchange.VerificationFailure] {
        LoadExchange.readBack(dir, st, refs, src.runId)
      }
      assert(e.getMessage.contains(expected), e.getMessage)
    // the digest branch in isolation: a canonical line of the right run with another VALUE, in
    // files whose refs are consistent, is caught only by the table's logical-content digest
    val title = "Synthetic work 1"
    assert(linesOf(ok, table).count(_.contains(s"\"title\":\"$title\"")) == 1)
    val (altered, alteredRefs) = rewrite(_.replace(title, "Synthetic work X"))
    alteredRefs.files.foreach { ref =>
      val in = Files.newInputStream(altered.resolve(ref.path))
      val seen =
        try
          LoadExchangeFiles.read(in, ref.compression, LoadExchange.ReadBackLimits)(l =>
            LoadExchangeRows.checkLine(st.table.schemaVersion, l, src.runId).left.map(_.toString)
          )
        finally in.close()
      // every file and every line is acceptable on its own
      assertEquals(seen.map(o => LoadExchangeManifest.checkFile(ref, o)), Right(Vector.empty))
    }
    failsReadBack(_.replace(title, "Synthetic work X"), "logical-content-v2 digest of the lines")
    // the strict file rules of core's reader: CR, an empty line, a missing final newline, a BOM
    failsReadBack(_.replaceFirst("\n", "\r\n"), "contains a carriage return")
    failsReadBack(_.replaceFirst("\n", "\n\n"), "is empty")
    failsReadBack(_.stripSuffix("\n"), "not terminated by a newline")
    failsReadBack(s => 0xfeff.toChar.toString + s, "byte-order mark")
  }

  test("gzip read-back uses the strict single-member reader") {
    val out = newOut()
    val cfg = config(out, Vector("work_node"), _ => ()).copy(compression = LoadCompression.GZIP)
    val r = LoadExchange.run(TestSpark.spark, cfg)
    val st = r.source.tables.head
    val table = r.manifest.table("work_node").get
    assert(table.files.nonEmpty && table.files.forall(_.compression == LoadCompression.GZIP))
    def read(bytes: Array[Byte]) =
      LoadExchangeFiles.read(
        ByteArrayInputStream(bytes),
        LoadCompression.GZIP,
        LoadExchange.ReadBackLimits
      )(l =>
        LoadExchangeRows.checkLine(table.rowSchemaVersion, l, r.source.runId).left.map(_.toString)
      )
    table.files.foreach { f =>
      val stored = Files.readAllBytes(out.resolve(f.path))
      // the converter's GZIPOutputStream output is exactly one member with a valid trailer
      assertEquals(read(stored).map(o => LoadExchangeManifest.checkFile(f, o)), Right(Vector.empty))
      assert(read(stored ++ stored).left.exists(_.contains("bytes follow the single gzip member")))
      assert(read(stored.dropRight(1)).isLeft)
    }
    assertEquals(
      LoadExchange.readBack(out, st, LoadExchange.Written(table.files), r.source.runId).table,
      table
    )
    // a file of two members with CONSISTENT refs: java.util.zip would read both; read-back refuses
    val doubled = newOut()
    val refs = table.files.map { f =>
      val stored = Files.readAllBytes(out.resolve(f.path))
      val bytes = stored ++ stored
      Files.createDirectories(doubled.resolve(f.path).getParent)
      Files.write(doubled.resolve(f.path), bytes)
      f.copy(
        sizeBytes = bytes.length.toLong,
        sha256Hex = Hashing.sha256Hex(bytes),
        lines = f.lines * 2
      )
    }
    val e = intercept[LoadExchange.VerificationFailure] {
      LoadExchange.readBack(doubled, st, LoadExchange.Written(refs), r.source.runId)
    }
    assert(e.getMessage.contains("bytes follow the single gzip member"), e.getMessage)
  }

  test("refusal: a source manifest that core's step 0 would not accept (UTF-8, size)") {
    def withManifest(bytes: Array[Byte], prefix: String): (Path, String) =
      val copy = copyTree(exp, prefix)
      Files.write(copy.resolve("export-manifest.json"), bytes)
      (copy, Hashing.sha256Hex(bytes))
    // one byte inside the layout text made invalid UTF-8: a lenient decoder would replace it and
    // still decode a valid manifest; the strict rule refuses before anything is read or written
    val invalid = manifestBytes.clone()
    val at = String(manifestBytes, UTF_8).indexOf("run_id=<runId>")
    assert(at > 0 && invalid(at) == 'r'.toByte)
    invalid(at) = 0xff.toByte
    assert(ConsumerHandoff.decodeExportManifest(invalid).isRight, "lenient decoding accepts it")
    val (bad, badSha) = withManifest(invalid, "exchange-utf8-")
    val out = newOut()
    refused(cli(bad, out, RunB, Vector("work_node"), expect = badSha), out)
    assert(!Files.exists(out), "nothing is written")
    val e = intercept[LoadExchange.Refusal] {
      LoadExchange.verifySource(
        config(out, Vector("work_node"), _ => ())
          .copy(exportDir = bad, expectedManifestSha256 = badSha)
      )
    }
    assert(e.getMessage.contains("not valid UTF-8"), e.getMessage)
    // larger than core's 16 MiB bound (padded with trailing spaces)
    val padded = manifestBytes ++ Array.fill(LoadExchangeManifest.MaxManifestBytes)(' '.toByte)
    val (big, bigSha) = withManifest(padded, "exchange-big-")
    val e2 = intercept[LoadExchange.Refusal] {
      LoadExchange.verifySource(
        config(out, Vector("work_node"), _ => ())
          .copy(exportDir = big, expectedManifestSha256 = bigSha)
      )
    }
    assert(e2.getMessage.contains("is larger than"), e2.getMessage)
    // the published manifest of a valid run passes the same step 0 on the exact bytes
    val published = Files.readAllBytes(base.resolve(LoadExchangeManifest.FileName))
    assert(LoadExchangeManifest.verifyAgainstSource(published, manifestBytes).isRight)
    assert(LoadExchangeManifest.verifyAgainstSource(published, invalid).isLeft)
  }

  test("refusal while encoding: path window != in-file window, a column type, the row count") {
    val src = LoadExchange.verifySource(
      config(newOut(), Vector("researcher_collaboration_metrics", "work_node"), _ => ())
    )
    def table(n: String) = src.tables.find(_.name == n).get
    def parquetUnder(dir: Path): Vector[Path] =
      val s = Files.walk(dir)
      try s.iterator().asScala.filter(_.getFileName.toString.endsWith(".parquet")).toVector.sorted
      finally s.close()
    // (a) the files of two window directories swapped: every path value differs from windowKey
    val swapped = copyTree(exp, "exchange-swap-").resolve(s"run_id=$ExportRun")
    val metricsDir = swapped.resolve("researcher_collaboration_metrics")
    val dirs = parquetUnder(metricsDir).map(_.getParent).distinct
    assert(dirs.size >= 2)
    val parked = metricsDir.resolve("parked")
    Files.move(dirs(0), parked)
    Files.move(dirs(1), dirs(0))
    Files.move(parked, dirs(1))
    val metrics = table("researcher_collaboration_metrics")
    assert(LoadExchange.frame(TestSpark.spark, src, metrics).count() == metrics.table.rowCount)
    val e1 = intercept[LoadExchange.Refusal] {
      LoadExchange.frame(
        TestSpark.spark,
        src.copy(runRoot = swapped),
        metrics.copy(files = parquetUnder(metricsDir))
      )
    }
    assert(e1.getMessage.contains("differs from the in-file windowKey"), e1.getMessage)
    // (b) a column written with another type (INT as LONG) is refused, never cast
    val retyped = TestSpark.newDir("exchange-retyped-").resolve(s"run_id=$ExportRun")
    val work = table("work_node")
    TestSpark.spark.read
      .parquet(LoadExchange.localUri(src.runRoot.resolve("work_node")))
      .withColumn("mentionCount", col("mentionCount").cast("long"))
      .write
      .parquet(LoadExchange.localUri(retyped.resolve("work_node")))
    val e2 = intercept[LoadExchange.Refusal] {
      LoadExchange.frame(
        TestSpark.spark,
        src.copy(runRoot = retyped),
        work.copy(files = parquetUnder(retyped.resolve("work_node")))
      )
    }
    assert(e2.getMessage.contains("Parquet type of mentionCount is bigint"), e2.getMessage)
    // (c) verified files that hold another number of rows than the manifest states
    val out = newOut()
    Files.createDirectories(out)
    val claimed = work.copy(table = work.table.copy(rowCount = work.table.rowCount + 1))
    val e3 = intercept[LoadExchange.Refusal] {
      LoadExchange.encodeAndWrite(
        TestSpark.spark,
        config(out, Vector("work_node"), _ => ()),
        src,
        claimed,
        out
      )
    }
    assert(e3.getMessage.contains("manifest rowCount"), e3.getMessage)
    assertEquals(files(out), Vector.empty)
  }

  test("refusal: an output directory that reaches the export through a symbolic link") {
    val link = TestSpark.newDir("exchange-link-").resolve("link")
    Files.createSymbolicLink(link, exp)
    assertEquals(cli(exp, link.resolve("inside"), RunB, Vector("work_node")), 3)
    assert(!Files.exists(exp.resolve("inside")))
    val nested = TestSpark.newDir("exchange-link-").resolve("deep")
    Files.createSymbolicLink(nested, exp.resolve(s"run_id=$ExportRun"))
    assertEquals(cli(exp, nested.resolve("a/b"), RunB, Vector("work_node")), 3)
    assert(!Files.exists(exp.resolve(s"run_id=$ExportRun/a")))
    // a link to a directory OUTSIDE the export is an ordinary output location
    val elsewhere = TestSpark.newDir("exchange-elsewhere-")
    val outside = TestSpark.newDir("exchange-link-").resolve("outside")
    Files.createSymbolicLink(outside, elsewhere)
    assertEquals(cli(exp, outside.resolve("artifact"), RunB, Vector("work_node")), 0)
    assert(published(elsewhere.resolve("artifact")))
  }
