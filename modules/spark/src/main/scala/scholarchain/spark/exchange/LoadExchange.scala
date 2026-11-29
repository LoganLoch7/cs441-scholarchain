package scholarchain.spark.exchange

import java.io.{BufferedOutputStream, FilterOutputStream, OutputStream}
import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardOpenOption}
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.GZIPOutputStream

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FileSystem, Path as HPath}
import org.apache.spark.SparkException
import org.apache.spark.api.java.function.MapPartitionsFunction
import org.apache.spark.sql.{AnalysisException, DataFrame, Encoders, Row, SparkSession}
import org.apache.spark.sql.functions.{col, count, when}
import org.apache.spark.sql.types.{ArrayType, DataType, MapType, StringType, StructField}
import org.apache.spark.sql.types.StructType
import org.apache.spark.storage.StorageLevel

import scholarchain.core.enums.{LoadCompression, SourceType}
import scholarchain.core.id.{FileSetSha256, Hashing, RunId}
import scholarchain.core.json.{JsonGuard, Wire}
import scholarchain.core.model.*
import scholarchain.core.provenance.{DatasetInput, Provenance, RunManifest}
import scholarchain.core.schema.{Column as LogicalColumn, ColumnSchema, LogicalType, SchemaVersion}
import scholarchain.core.validation.ValidationFinding
import scholarchain.spark.RunConsumerHandoff
import scholarchain.spark.output.{ConsumerHandoff, Tables}
import scholarchain.spark.schema.{RowJson, SparkSchemas}

/** Phase 7 dependency (human architect decision 2026-11-28): a narrow, additive LOCAL converter
  * from a Parquet export written by the accepted Phase 6 Spark code (export-manifest-v2; the export
  * itself may be a scratch candidate, and the artifact carries that flag unchanged) to the
  * core-defined JSON Lines "load exchange" artifact (`load-exchange-manifest-v1`, row encoding
  * `wire-line-v1`; core `scholarchain.core.model.LoadExchangeManifest`), which the storage module
  * reads (storage has no Parquet reader and depends on core only). The export is only READ: no
  * analysis is recomputed, no Phase 6 job, table, schema, descriptor, digest rule or parameter is
  * changed, nothing in the export directory is written, and no cluster or network is used.
  *
  * Steps (fail closed):
  *
  *   1. Source verification ([[verifySource]]; a refusal is [[Refusal]], exit 3, before any row is
  *      read):
  *      - `export-manifest.json` is read once; the SHA-256 of exactly those bytes must equal the
  *        REQUIRED `--expect-manifest-sha256` (a run names the export it converts); the bytes are
  *        at most 16 MiB, strict UTF-8 and nested at most 64 levels (the rules of core's
  *        `LoadExchangeManifest.verifyAgainstSource`), and decode and validate as
  *        export-manifest-v2 (accepted `ConsumerHandoff.decodeExportManifest`);
  *      - every selected table exists in the manifest, carries a `logical-content-v2` digest, has a
  *        core load-exchange row codec for its schema version, and its manifest columns are exactly
  *        the core column descriptor plus the path-only `windowPartition`;
  *      - the checksum side files are exactly the listed ones and each has the listed size, SHA-256
  *        and line count (accepted `RunConsumerHandoff.verifySideFiles`); every line decodes as
  *        file-checksum-v1 and the entry count equals the manifest's `checksumEntryCount`;
  *      - for every selected table, the `.parquet` files present under its directory are exactly
  *        the table's file-checksum-v1 entries (none missing, none extra); every file is read back
  *        and its size and SHA-256 equal its entry; per table and per partition the file count, row
  *        sum and file-set-sha256-v1 digest of the entries equal the manifest (core
  *        `ExportManifestV2.checkPartition`).
  *   2. Encoding (executors, [[ExchangeLineFn]]): exactly the verified files are read as written.
  *      The Parquet schema must have exactly the core columns with exactly the core types (no cast
  *      is ever applied); in a windowed table the path value `windowPartition` must equal the
  *      in-file `windowKey` of every row. Each row becomes its canonical `wire-line-v1` line: the
  *      accepted `RowJson.toJson` bridge (a null column is an absent key), then core
  *      `LoadExchangeRows.canonicalLine` (decode with the row's core codec, which validates, and
  *      `Wire.encode`). A row whose `provenance.runId` is not the source export run, or that holds
  *      a LONG beyond +-2^53 (which the accepted bridge cannot carry exactly), is rejected. Any
  *      rejected row, or a row count different from the manifest's, is a refusal (exit 3).
  *   3. Writing (driver, create-only): the lines of a table are sorted ascending (binary order of
  *      the UTF-8 line) and written as `<table>/part-<NNNNN>.jsonl[.gz]`, at most `linesPerFile`
  *      lines per file, every line terminated by one `\n`. An empty table has no file.
  *   4. Read-back verification ([[readBack]]; a failure is [[VerificationFailure]], exit 4, and the
  *      load-exchange manifest is then NOT written): every written file is read back from disk
  *      through core's single reader `LoadExchangeFiles.read` (bounds [[ReadBackLimits]]; strict
  *      UTF-8, no byte-order mark, no CR, no empty line, final newline; a gzip file is exactly one
  *      member); its stored size, SHA-256 and line count must equal what was recorded (core
  *      `LoadExchangeManifest.checkFile`); every line must pass core's 3-argument
  *      `LoadExchangeRows.checkLine` (canonical AND `provenance.runId` = the source export run);
  *      the table's row count and its `logical-content-v2` digest recomputed from those lines (core
  *      `LoadExchangeRows.TableDigest`) must equal the SOURCE manifest's `rowCount` and
  *      `logicalContentDigest`.
  *   5. The manifest is built from the read-back observations; the EXACT bytes about to be written
  *      and the EXACT source manifest bytes hashed in step 1 must pass core's consumer step 0,
  *      `LoadExchangeManifest.verifyAgainstSource` (hash, strict decode, `validate`, `crossCheck`);
  *      the output directory must hold exactly the recorded files. Then `verification-summary.txt`
  *      (so its MATCH lines are written only after every read-back succeeded) and, LAST,
  *      `load-exchange-manifest.json` are written (create-only; the manifest is read back and
  *      compared). Any finding: exit 4, nothing published.
  *
  * Failure classes: every `SparkException`, `AnalysisException` or `IOException` while a table is
  * read and encoded is reported as a [[Refusal]] (exit 3), whatever its cause (a source defect or a
  * local resource problem). A refusal during encoding can leave `_manifest/run-manifest.json` and
  * the data files of earlier tables in `--out`; it never leaves a load-exchange manifest.
  *
  * CONTENT PROOF. The export's `logicalContentDigest` of a table is the logical-content-v2 bucketed
  * multiset digest of `LogicalContentDigestV2.lineHash(LogicalContentDigest.runIndependentLine(l))`
  * over `l = Wire.encode(Wire.decode[T](row JSON))` of every row (accepted `CodecLines` /
  * `Validation.check`). Core `LoadExchangeRows.TableDigest.add(line)` applies the same two
  * functions to a line and `result()` the same bucketed digest (`LogicalContentDigestV2.Profile`),
  * and an emitted line IS `Wire.encode(Wire.decode[T](row JSON))` (`checkLine`). Equal digests
  * therefore mean the emitted lines are the same multiset of run-independent canonical rows as the
  * export recorded (barring a SHA-256 collision); `provenance.runId`, which the digest leaves out,
  * is checked separately on every line. The proof covers what the accepted Row -> JSON bridge
  * yields; it is the same bridge the export's own digest used.
  *
  * Layout of `--out` (paths relative to it):
  * {{{
  * _manifest/run-manifest.json          run-manifest-v1 of THIS converter run (written before data)
  * <table>/part-<NNNNN>.jsonl[.gz]      the rows (core LoadFileRef; none for an empty table)
  * verification-summary.txt             human-readable table / rows / digest / MATCH lines
  * load-exchange-manifest.json          LoadExchangeManifest, one canonical Wire line (written LAST)
  * }}}
  * A directory without `load-exchange-manifest.json` is NOT an artifact (a failed run leaves its
  * run manifest and possibly data files, never a load-exchange manifest).
  *
  * Determinism: for the same export bytes, table selection, compression and `linesPerFile`, the
  * data file names and the uncompressed JSON Lines bytes are identical between runs (sorted lines,
  * fixed split); only `_manifest/run-manifest.json`, the summary and the load-exchange manifest
  * differ (run ID, creation time). gzip output is the JDK `GZIPOutputStream` stream (no file name,
  * zero time): identical between runs on the same JDK and zlib build, NOT claimed across JDK or
  * zlib versions; the default is therefore `none`.
  *
  * Scale: the driver streams every output byte once (one sorted range partition at a time) and
  * reads it back once, keeping one 64-character hash per distinct line of the table being verified
  * (core `TableDigest`). A local converter for exports of this size (hundreds of thousands of
  * rows); it is not a distributed writer and makes no scalability claim.
  */
object LoadExchange:
  val StepName = "spark.load-exchange"
  val StepVersion = "spark-load-exchange-v1"
  val RunManifestPath = "_manifest/run-manifest.json"
  val SummaryFile = "verification-summary.txt"
  val ExportManifestFile = "export-manifest.json"
  val DefaultLinesPerFile: Long = 100000L
  val MaxSmallFileBytes: Long = 64L << 20

  /** Rows per sorted range partition handed to the driver at a time (approximate). */
  val RowsPerSortPartition: Long = 20000L
  private val Buffer = 1 << 16
  private val MaxExactLong = 1L << 53

  /** Selection `storage-v1`: the 26 export tables the Phase 7 storage loaders read (graph nodes and
    * edges, their evidence side tables, the per-researcher and per-window analytics, the window
    * definitions, the semantic summaries and the path evidence). Diagnostic and reconciliation
    * tables (graph_coverage, capped_work, maximum_team_work, pair_reconciliation,
    * integrity_violation, stage_count, cross_community_edge, path_statistics, temporal_delta and
    * the three repair-01 structure tables) are not part of it. Every name must be a table of the
    * source manifest, else the run is refused (`authorship_affiliation` exists only in an export of
    * a run with `--er-link-run`).
    */
  val StorageV1: Vector[String] = Vector(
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
    "researcher_collaboration_metrics",
    "component_membership",
    "community_membership",
    "bridge_measure",
    "k_core",
    "community",
    "component_summary",
    "window_definition",
    "semantic_summary",
    "path_evidence"
  )

  /** The named selections of `--selection`. */
  val Selections: Map[String, Vector[String]] = Map("storage-v1" -> StorageV1)

  /** The source export or the request is not acceptable (exit 3). */
  final class Refusal(message: String) extends RuntimeException(message)

  /** Output files exist but did not verify (exit 4); no load-exchange manifest is written. */
  final class VerificationFailure(message: String) extends RuntimeException(message)

  /** One conversion. `selection` is a label for the run manifest (`storage-v1` or `tables`);
    * `afterWrite` is a test seam called with the output directory after the data files of a table
    * were written and before they are read back (no-op by default).
    */
  final case class Config(
      exportDir: Path,
      outDir: Path,
      tables: Vector[String],
      selection: String,
      runId: RunId,
      expectedManifestSha256: String,
      compression: LoadCompression,
      linesPerFile: Long,
      codeRevision: String,
      treeState: String,
      createdAt: String,
      afterWrite: Path => Unit = _ => ()
  ):
    require(linesPerFile >= 1, "linesPerFile must be >= 1")

  /** One selected table of a verified source: its manifest entry, the core column descriptor of its
    * rows and its verified Parquet files (absolute paths; exactly the files that are read).
    */
  final case class SourceTable(table: ExportTableV2, schema: ColumnSchema, files: Vector[Path]):
    def name: String = table.tableName
    def pathOnly: Vector[String] =
      if table.partitionKeysPathOnly then table.partitionKeys else Vector.empty

  /** A verified source. `manifestBytes` are the EXACT bytes of the source `export-manifest.json`
    * that were hashed (`manifestSha256`) and decoded (`manifest`); they are the bytes
    * `LoadExchangeManifest.verifyAgainstSource` receives before the manifest is published.
    */
  final case class Source(
      manifest: ExportManifestV2,
      manifestSha256: String,
      manifestPath: Path,
      runRoot: Path,
      tables: Vector[SourceTable],
      manifestBytes: Array[Byte]
  ):
    def runId: RunId = manifest.runId

  /** Per-table outcome of a successful run. */
  final case class TableResult(
      table: LoadExchangeTable,
      sourceDigest: String,
      bytes: Long
  )

  final case class Result(
      manifest: LoadExchangeManifest,
      manifestPath: Path,
      manifestSha256: String,
      source: Source,
      tables: Vector[TableResult]
  ):
    def rows: Long = tables.map(_.table.rowCount).sum
    def files: Long = tables.map(_.table.files.size.toLong).sum
    def bytes: Long = tables.map(_.bytes).sum

  private def refuse(m: String): Nothing = throw Refusal(m)

  private def show(fs: Vector[ValidationFinding]): String =
    fs.map(f => s"${f.code}@${f.field}: ${f.detail}").mkString("; ")

  /** Runs every step (see the object doc) on `spark`. */
  def run(spark: SparkSession, cfg: Config): Result =
    val out = cfg.outDir.toAbsolutePath.normalize
    val src = cfg.exportDir.toAbsolutePath.normalize
    // lexically, and by the real paths of the nearest existing ancestors (symbolic links resolved)
    val (realOut, realSrc) = (resolved(out), resolved(src))
    if out.startsWith(src) || src.startsWith(out) || realOut.startsWith(realSrc) ||
      realSrc.startsWith(realOut)
    then refuse("--out must not be inside the source export (or contain it)")
    refuseUnlessNewOrEmpty(out)
    val source = verifySource(cfg)
    if source.runId == cfg.runId then
      refuse("--run-id equals the source export run (a conversion is a new run)")
    val runManifest = runManifestFor(cfg, source, spark)
    val runManifestLine = Wire
      .encode(runManifest)
      .fold(f => throw IllegalStateException(s"run manifest invalid: ${show(f)}"), identity)
    refuseUnlessNewOrEmpty(out)
    Files.createDirectories(out)
    writeNew(out.resolve(RunManifestPath), (runManifestLine + "\n").getBytes(UTF_8))
    val results = source.tables.map { st =>
      val written = encodeAndWrite(spark, cfg, source, st, out)
      cfg.afterWrite(out)
      readBack(out, st, written, source.runId)
    }
    publish(cfg, source, out, results)

  /** `p` with every symbolic link of its nearest EXISTING ancestor resolved (the part of `p` that
    * does not exist yet is appended unchanged), so that a path reached through a link is compared
    * by where it really is.
    */
  def resolved(p: Path): Path =
    val abs = p.toAbsolutePath.normalize
    var existing = abs
    while existing != null && !Files.exists(existing) do existing = existing.getParent
    if existing == null then abs
    else
      try existing.toRealPath().resolve(existing.relativize(abs)).normalize
      catch case e: java.io.IOException => refuse(s"$p cannot be resolved: ${e.getMessage}")

  private def refuseUnlessNewOrEmpty(out: Path): Unit =
    if Files.exists(out) then
      if !Files.isDirectory(out) then refuse(s"--out $out exists and is not a directory")
      val s = Files.list(out)
      val empty =
        try !s.iterator().hasNext
        finally s.close()
      if !empty then refuse(s"--out $out exists and is not empty")

  // ------------------------------------------------------------------ 1. source verification

  /** Resolves the selected table names against the source manifest (source-manifest order). */
  def select(m: ExportManifestV2, names: Vector[String]): Vector[ExportTableV2] =
    if names.isEmpty then refuse("no table selected")
    val dup = names.diff(names.distinct).distinct
    if dup.nonEmpty then refuse(s"table selected twice: ${dup.mkString(", ")}")
    val known = m.tables.map(_.tableName).toSet
    val unknown = names.filterNot(known)
    if unknown.nonEmpty then
      refuse(s"not a table of the source export manifest: ${unknown.mkString(", ")}")
    m.tables.filter(t => names.contains(t.tableName))

  def verifySource(cfg: Config): Source =
    val dir = cfg.exportDir.toAbsolutePath.normalize
    if !Files.isDirectory(dir) then refuse(s"--export-dir $dir is not a directory")
    val manifestPath = dir.resolve(ExportManifestFile)
    val bytes = readSmall(manifestPath)
    val sha = Hashing.sha256Hex(bytes)
    if sha != cfg.expectedManifestSha256 then
      refuse(
        s"$ExportManifestFile SHA-256 $sha != --expect-manifest-sha256 ${cfg.expectedManifestSha256}"
      )
    // the rules of core's step 0 (`LoadExchangeManifest.verifyAgainstSource`), applied before
    // anything is read or written: at most MaxManifestBytes, strict UTF-8, bounded nesting
    if bytes.length > LoadExchangeManifest.MaxManifestBytes then
      refuse(
        s"$ExportManifestFile is larger than ${LoadExchangeManifest.MaxManifestBytes} bytes"
      )
    val text = strictUtf8(bytes).fold(e => refuse(s"$ExportManifestFile is $e"), identity)
    if !JsonGuard.depthWithin(text, LoadExchangeManifest.MaxManifestNesting) then
      refuse(
        s"$ExportManifestFile is nested deeper than ${LoadExchangeManifest.MaxManifestNesting} levels"
      )
    val m = ConsumerHandoff
      .decodeExportManifest(bytes)
      .fold(e => refuse(s"$ExportManifestFile is not a valid export-manifest-v2: $e"), identity)
    val selected = select(m, cfg.tables)
    val schemas = selected.map(t => t -> rowSchema(t))
    val runRoot = dir.resolve(s"run_id=${m.runId.value}")
    if !Files.isDirectory(runRoot) then refuse(s"run root $runRoot is not a directory")
    val entries = checksumEntries(dir, runRoot, m)
    val tables = schemas.map((t, schema) => verifyTableFiles(runRoot, t, schema, entries))
    Source(m, sha, manifestPath, runRoot, tables, bytes)

  /** The core column descriptor of a selected table, after checking that the manifest describes
    * exactly that descriptor (plus the path-only `windowPartition` of a windowed table).
    */
  private def rowSchema(t: ExportTableV2): ColumnSchema =
    def bad(d: String) = refuse(s"table ${t.tableName}: $d")
    if t.logicalContentDigestVersion != LogicalContentDigestV2.Version then
      bad(
        s"digest version ${t.logicalContentDigestVersion} is not ${LogicalContentDigestV2.Version}"
      )
    val schema = LoadExchangeRows
      .schemaOf(t.schemaVersion)
      .getOrElse(bad(s"no core load-exchange row codec for schema version ${t.schemaVersion}"))
    val pathOnly = if t.partitionKeysPathOnly then t.partitionKeys else Vector.empty
    if t.partitionKeys.nonEmpty && !t.partitionKeysPathOnly then
      bad("partition keys that are not path-only are not supported")
    if pathOnly.nonEmpty && pathOnly != Vector(Tables.PartitionColumn) then
      bad(s"unknown path-only partition columns ${pathOnly.mkString(",")}")
    if pathOnly.nonEmpty && !schema.names.contains(Tables.WindowColumn) then
      bad(s"path-only ${Tables.PartitionColumn} without an in-file ${Tables.WindowColumn}")
    def shape(cs: Vector[ExportColumn]) = cs.map(c => (c.name, c.logicalType, c.nullable))
    val inLines = t.columns.filterNot(c => pathOnly.contains(c.name))
    if shape(inLines) != shape(ExportColumn.fromSchema(schema)) then
      bad(s"manifest columns differ from the core column descriptor of ${t.schemaVersion}")
    schema

  /** Verifies the checksum side files (accepted `RunConsumerHandoff.verifySideFiles`) and decodes
    * every file-checksum-v1 entry of exactly the listed files.
    */
  private def checksumEntries(
      dir: Path,
      runRoot: Path,
      m: ExportManifestV2
  ): Vector[FileChecksum] =
    val hdir = HPath(dir.toUri)
    // a private file system instance; its Hadoop `.crc` companions are not consulted: the SHA-256
    // of the bytes read back is the authority (as in RunConsumerHandoff)
    val fs = FileSystem.newInstance(hdir.toUri, Configuration())
    val findings =
      try
        fs.setVerifyChecksum(false)
        RunConsumerHandoff.verifySideFiles(fs, hdir, m)
      catch case e: java.io.IOException => Vector(s"read error ${e.getClass.getSimpleName}")
      finally fs.close()
    if findings.nonEmpty then refuse(s"checksum side files: ${findings.mkString("; ")}")
    val entries = m.checksumFiles.flatMap { ref =>
      val text = strictUtf8(readSmall(runRoot.resolve(ref.path)))
        .fold(e => refuse(s"checksum side file ${ref.path}: $e"), identity)
      text.split('\n').toVector.filter(_.nonEmpty).map { line =>
        Wire
          .decode[FileChecksum](line)
          .fold(
            f => refuse(s"checksum side file ${ref.path}: entry rejected: ${show(f)}"),
            identity
          )
      }
    }
    if entries.size.toLong != m.checksumEntryCount then
      refuse(s"checksum side files hold ${entries.size} entries, manifest ${m.checksumEntryCount}")
    if entries.map(_.path).distinct.size != entries.size then
      refuse("checksum side files list a data file twice")
    entries

  /** The data files of one selected table: present files = checksum entries, each read back (size,
    * SHA-256), and the manifest's table and partition summaries recomputed from the entries.
    */
  private def verifyTableFiles(
      runRoot: Path,
      t: ExportTableV2,
      schema: ColumnSchema,
      all: Vector[FileChecksum]
  ): SourceTable =
    def bad(d: String) = refuse(s"table ${t.tableName}: $d")
    val entries = all.filter(_.tableName == t.tableName).sortBy(_.path)
    val tableDir = runRoot.resolve(t.tableName)
    val present = parquetFiles(runRoot, tableDir)
    val listed = entries.map(_.path).toSet
    val missing = (listed -- present).toVector.sorted
    val extra = (present -- listed).toVector.sorted
    if missing.nonEmpty then bad(s"data file missing: ${missing.mkString(", ")}")
    if extra.nonEmpty then bad(s"data file without a checksum entry: ${extra.mkString(", ")}")
    entries.foreach { e =>
      if !e.path.startsWith(t.tableName + "/") then bad(s"entry ${e.path} is outside the table")
      val (size, sha) = sizeAndSha256(runRoot.resolve(e.path))
      if size != e.sizeBytes then bad(s"${e.path}: $size bytes, checksum entry ${e.sizeBytes}")
      if sha != e.sha256 then bad(s"${e.path}: SHA-256 $sha != checksum entry ${e.sha256}")
    }
    def fileSet(es: Vector[FileChecksum]): String =
      FileSetSha256.of(es.map(FileChecksum.entry)).fold(e => bad(s"file-set digest: $e"), identity)
    if entries.size.toLong != t.fileCount then
      bad(s"${entries.size} checksum entries, manifest fileCount ${t.fileCount}")
    if entries.map(_.rowCount).sum != t.rowCount then
      bad(s"checksum entries sum to ${entries.map(_.rowCount).sum} rows, manifest ${t.rowCount}")
    if fileSet(entries) != t.fileSetDigest then bad("file-set digest differs from the manifest")
    val byPartition = entries.groupBy(_.partitionValues)
    val declared = t.partitions.map(_.values).toSet
    if byPartition.keySet != declared then
      bad("partitions of the checksum entries differ from the manifest's partitions")
    t.partitions.foreach { p =>
      val es = byPartition(p.values)
      val observed =
        ExportManifestV2.Observed(es.size.toLong, es.map(_.rowCount).sum, fileSet(es))
      val f = ExportManifestV2.checkPartition(p, observed)
      if f.nonEmpty then bad(s"partition ${p.values.map(_.value).mkString(",")}: ${show(f)}")
    }
    SourceTable(t, schema, entries.map(e => runRoot.resolve(e.path)))

  /** Run-root-relative paths of the visible `.parquet` files under `tableDir` (any depth; names
    * starting with `_` or `.` are Hadoop/Spark metadata, as in the accepted `Checksums.list`).
    */
  private def parquetFiles(runRoot: Path, tableDir: Path): Set[String] =
    if !Files.isDirectory(tableDir) then Set.empty
    else
      val s = Files.walk(tableDir)
      try
        s.iterator()
          .asScala
          .filter(Files.isRegularFile(_))
          .filter { p =>
            val n = p.getFileName.toString
            n.endsWith(".parquet") && !n.startsWith("_") && !n.startsWith(".")
          }
          .map(p => runRoot.relativize(p).iterator().asScala.map(_.toString).mkString("/"))
          .toSet
      finally s.close()

  // ------------------------------------------------------------------ 2. encoding

  val LineSchema: StructType =
    StructType(Seq(StructField("line", StringType), StructField("error", StringType)))

  /** Whether two Spark types are the same apart from nullability and struct field order. */
  def sameShape(a: DataType, b: DataType): Boolean = (a, b) match
    case (x: StructType, y: StructType) =>
      x.fieldNames.toSet == y.fieldNames.toSet && x.length == y.length &&
      x.fields.forall(f => sameShape(f.dataType, y(f.name).dataType))
    case (ArrayType(x, _), ArrayType(y, _))       => sameShape(x, y)
    case (MapType(k1, v1, _), MapType(k2, v2, _)) => sameShape(k1, k2) && sameShape(v1, v2)
    case _                                        => a == b

  /** The absolute `file:` location of a local path in Hadoop's own string form, so that Spark never
    * resolves it against a non-local `fs.defaultFS`. Built through `org.apache.hadoop.fs.Path` of
    * the path's URI, NOT `Path.toUri.toString`: the latter percent-encodes a literal `%` (the
    * partition directories are named `windowPartition=window%3A...`), and Hadoop does not decode a
    * path string, so it would name another file.
    */
  def localUri(p: Path): String = HPath(p.toAbsolutePath.normalize.toUri).toString

  /** Exactly the verified Parquet files of a table, as written: the columns of the core descriptor
    * in descriptor order (types checked, never cast); the path-only partition column is checked
    * against the in-file window key and dropped.
    */
  def frame(spark: SparkSession, source: Source, st: SourceTable): DataFrame =
    def bad(d: String) = refuse(s"table ${st.name}: $d")
    val target = SparkSchemas.struct(st.schema)
    if st.files.isEmpty then spark.createDataFrame(java.util.List.of[Row](), target)
    else
      val raw = spark.read
        .option("basePath", localUri(source.runRoot.resolve(st.name)))
        .parquet(st.files.map(localUri)*)
      val expected = target.fieldNames.toSet ++ st.pathOnly
      if raw.schema.fieldNames.toSet != expected then
        bad(
          s"Parquet columns ${raw.schema.fieldNames.sorted.mkString(",")} differ from the " +
            s"core descriptor (plus path-only) ${expected.toVector.sorted.mkString(",")}"
        )
      target.fields.foreach { f =>
        if !sameShape(raw.schema(f.name).dataType, f.dataType) then
          bad(
            s"Parquet type of ${f.name} is ${raw.schema(f.name).dataType.simpleString}, core " +
              s"descriptor ${f.dataType.simpleString}"
          )
      }
      st.pathOnly.foreach { p =>
        val differing = raw
          .where(!(col(p).cast(StringType) <=> col(Tables.WindowColumn)))
          .limit(1)
          .count()
        if differing != 0 then bad(s"path value $p differs from the in-file ${Tables.WindowColumn}")
      }
      SparkSchemas.conform(raw, target)

  /** The first LONG of `row` beyond +-2^53 (the accepted Row -> JSON bridge carries a LONG as a
    * JSON number through a Double, exact only up to 2^53), as a reject reason.
    */
  def inexactLong(row: Row, cols: Vector[LogicalColumn], path: String = ""): Option[String] =
    val named = row.schema != null
    cols.iterator.zipWithIndex
      .flatMap { (c, position) =>
        val i = if named then row.fieldIndex(c.name) else position
        if row.isNullAt(i) then None else inexactValue(row.get(i), c.logicalType, path + c.name)
      }
      .nextOption()

  private def inexactValue(v: Any, t: LogicalType, path: String): Option[String] = t match
    case LogicalType.LONG =>
      val x = v.asInstanceOf[Long]
      Option.when(x > MaxExactLong || x < -MaxExactLong)(
        s"$path: LONG $x is beyond +-2^53 and cannot be carried exactly"
      )
    case LogicalType.ARRAY(e) =>
      v.asInstanceOf[scala.collection.Seq[Any]]
        .iterator
        .filter(_ != null)
        .flatMap(x => inexactValue(x, e, path + "[]"))
        .nextOption()
    case LogicalType.MAP(vt) =>
      v.asInstanceOf[scala.collection.Map[String, Any]]
        .iterator
        .filter(_._2 != null)
        .flatMap((k, x) => inexactValue(x, vt, s"$path.$k"))
        .nextOption()
    case LogicalType.STRUCT(cs) => inexactLong(v.asInstanceOf[Row], cs, path + ".")
    case _                      => None

  /** `provenance.runId` of a line (None when absent or not a string). */
  def runIdOf(line: String): Option[String] =
    try
      ujson.read(line).obj.get(Wire.ProvenanceKey).flatMap(_.obj.get("runId")).collect {
        case ujson.Str(s) => s
      }
    catch case NonFatal(_) => None

  /** The canonical `wire-line-v1` line of one row of a table with row schema `rowSchemaVersion`
    * (columns `cols`), or the reject reason. The row keeps its own provenance, which must name
    * `sourceRunId`.
    */
  def lineOf(
      rowSchemaVersion: String,
      cols: Vector[LogicalColumn],
      row: Row,
      sourceRunId: String
  ): Either[String, String] =
    inexactLong(row, cols) match
      case Some(e) => Left(e)
      case None    =>
        val json = RowJson.toJson(row, cols)
        val withVersion = ujson.Obj.from(
          (Wire.SchemaVersionKey -> ujson.Str(rowSchemaVersion)) +: json.value.toSeq
        )
        LoadExchangeRows
          .canonicalLine(rowSchemaVersion, ujson.write(withVersion))
          .left
          .map(show)
          .flatMap { line =>
            if line.isEmpty || line.exists(c => c == '\n' || c == '\r') then
              Left("the encoded line is empty or contains CR/LF")
            else if !runIdOf(line).contains(sourceRunId) then
              Left(s"provenance.runId is not the source export run $sourceRunId")
            else Right(line)
          }

  // ------------------------------------------------------------------ 3. writing

  /** The files of one table as written (writer-side size and SHA-256 of the stored bytes). */
  final case class Written(files: Vector[LoadFileRef])

  private def onSource[A](table: String)(body: => A): A =
    try body
    catch
      case e: Refusal             => throw e
      case e: AnalysisException   => refuse(s"table $table: ${e.getMessage}")
      case e: SparkException      => refuse(s"table $table: ${e.getMessage}")
      case e: java.io.IOException => refuse(s"table $table: ${e.getMessage}")

  /** Steps 2 and 3 for one table: encodes exactly its verified files and writes the sorted lines
    * under `out`. Nothing is written when a row is rejected or the row count differs from the
    * source manifest's (both are refusals).
    */
  def encodeAndWrite(
      spark: SparkSession,
      cfg: Config,
      source: Source,
      st: SourceTable,
      out: Path
  ): Written =
    val lines = onSource(st.name) {
      frame(spark, source, st)
        .mapPartitions(
          ExchangeLineFn(st.table.schemaVersion, source.runId.value),
          Encoders.row(LineSchema)
        )
        .persist(StorageLevel.MEMORY_AND_DISK)
    }
    try
      val (accepted, rejected) = onSource(st.name) {
        val c = lines
          .agg(count(when(col("line").isNotNull, 1)), count(when(col("error").isNotNull, 1)))
          .first()
        (c.getLong(0), c.getLong(1))
      }
      if rejected != 0 then
        val samples = lines.where(col("error").isNotNull).select("error").limit(3).collect()
        refuse(
          s"table ${st.name}: $rejected rows cannot be encoded: " +
            samples.map(_.getString(0)).mkString(" | ")
        )
      if accepted != st.table.rowCount then
        refuse(s"table ${st.name}: read $accepted rows, manifest rowCount ${st.table.rowCount}")
      val sink = FileSink(out, st.name, cfg.compression, cfg.linesPerFile)
      try
        if accepted > 0 then
          val it = sortedLines(lines.where(col("line").isNotNull), accepted).toLocalIterator()
          var previous: String = null
          while it.hasNext do
            val line = it.next().getString(0)
            // the documented order (ascending UTF-8 bytes) is asserted, never assumed
            if previous != null && compareUtf8(previous, line) > 0 then
              throw IllegalStateException(s"table ${st.name}: lines are not in ascending order")
            previous = line
            sink.add(line)
      finally sink.close()
      Written(sink.files)
    finally lines.unpersist()

  /** The `line` column of `lines` (`rows` rows) in ascending order: range partitions of about
    * [[RowsPerSortPartition]] rows, sorted within each partition; consumed partition by partition
    * (`toLocalIterator`) this is one total order, whatever the partition bounds are.
    */
  def sortedLines(
      lines: DataFrame,
      rows: Long,
      rowsPerPartition: Long = RowsPerSortPartition
  ): DataFrame =
    val parts = math.max(1L, (rows + rowsPerPartition - 1) / rowsPerPartition)
    lines
      .select("line")
      .repartitionByRange(parts.toInt, col("line"))
      .sortWithinPartitions(col("line"))

  /** Unsigned byte-wise comparison of the UTF-8 encodings (Spark's binary string order). */
  def compareUtf8(a: String, b: String): Int =
    java.util.Arrays.compareUnsigned(a.getBytes(UTF_8), b.getBytes(UTF_8))

  /** Rolling create-only writer of `<table>/part-<NNNNN>.jsonl[.gz]` under `out`. */
  final class FileSink(out: Path, table: String, compression: LoadCompression, linesPerFile: Long):
    private val done = mutable.ArrayBuffer[LoadFileRef]()
    private var current: Option[(String, CountingDigestStream, OutputStream)] = None
    private var lines = 0L

    def files: Vector[LoadFileRef] = done.toVector

    def add(line: String): Unit =
      if current.isEmpty || lines >= linesPerFile then roll()
      val stream = current.get._3
      stream.write(line.getBytes(UTF_8))
      stream.write('\n')
      lines += 1

    private def roll(): Unit =
      finish()
      if done.size >= LoadExchangeTable.MaxFiles then
        throw IllegalStateException(
          s"table $table needs more than ${LoadExchangeTable.MaxFiles} files; raise --lines-per-file"
        )
      val rel = f"$table/part-${done.size}%05d${LoadFileRef.suffixOf(compression)}"
      val path = out.resolve(rel)
      Files.createDirectories(path.getParent)
      val counting = CountingDigestStream(
        Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
      )
      val stored: OutputStream = compression match
        case LoadCompression.NONE => counting
        case LoadCompression.GZIP => GZIPOutputStream(counting, Buffer)
      current = Some((rel, counting, BufferedOutputStream(stored, Buffer)))
      lines = 0L

    private def finish(): Unit =
      current.foreach { (rel, counting, stream) =>
        stream.close()
        done += LoadFileRef(rel, counting.count, counting.hex, lines, compression)
      }
      current = None

    def close(): Unit = finish()

  /** Counts and SHA-256-hashes the bytes passed to the underlying (stored) stream. */
  final class CountingDigestStream(underlying: OutputStream) extends FilterOutputStream(underlying):
    private val md = MessageDigest.getInstance("SHA-256")
    var count = 0L
    override def write(b: Int): Unit =
      underlying.write(b)
      md.update(b.toByte)
      count += 1
    override def write(b: Array[Byte], off: Int, len: Int): Unit =
      underlying.write(b, off, len)
      md.update(b, off, len)
      count += len
    def hex: String = HexFormat.of().formatHex(md.digest())

  // ------------------------------------------------------------------ 4. read-back verification

  /** Reads every written file of one table back from disk and verifies it (object doc, step 4). The
    * returned table is built from the READ-BACK observations.
    */
  def readBack(out: Path, st: SourceTable, written: Written, sourceRun: RunId): TableResult =
    val problems = mutable.ArrayBuffer[String]()
    val version = st.table.schemaVersion
    val digest = LoadExchangeRows.TableDigest()
    // consumer steps 1 and 2 with core's own functions: the single bounded reader (strict UTF-8,
    // no BOM, no CR, no empty line, final newline; gzip = exactly one member) and the 3-argument
    // checkLine (canonical line AND provenance.runId = the source export run); then the digest
    def onLine(text: String): Either[String, Unit] =
      LoadExchangeRows
        .checkLine(version, text, sourceRun)
        .left
        .map(f => show(f).take(300))
        .flatMap(_ => digest.add(text))
    val observed = written.files.map { ref =>
      val seen =
        try
          val in = Files.newInputStream(out.resolve(ref.path))
          try LoadExchangeFiles.read(in, ref.compression, ReadBackLimits)(onLine)
          finally in.close()
        catch case e: java.io.IOException => Left(s"read error ${e.getMessage}")
      seen match
        case Left(reason) =>
          problems += s"${ref.path}: $reason"
          ref
        case Right(o) =>
          LoadExchangeManifest
            .checkFile(ref, o)
            .foreach(f => problems += s"${f.field}: ${f.detail}")
          LoadFileRef(ref.path, o.sizeBytes, o.sha256Hex, o.lines, ref.compression)
    }
    val content = digest
      .result()
      .fold(
        e => { problems += s"digest failed: $e"; LoadExchangeRows.ObservedContent(-1L, "") },
        identity
      )
    val rows = observed.map(_.lines).sum
    if rows != st.table.rowCount then
      problems += s"$rows lines read back, source manifest rowCount ${st.table.rowCount}"
    if content.rows != rows && problems.isEmpty then
      problems += s"digest covers ${content.rows} lines, $rows read back"
    if content.logicalContentDigest != st.table.logicalContentDigest then
      problems += s"logical-content-v2 digest of the lines ${content.logicalContentDigest} != the " +
        s"source manifest's ${st.table.logicalContentDigest}"
    val table = LoadExchangeTable(
      tableName = st.name,
      rowSchemaVersion = version,
      columns = st.table.columns,
      pathOnlyColumns = st.pathOnly,
      rowCount = rows,
      logicalContentDigestVersion = LogicalContentDigestV2.Version,
      logicalContentDigest = content.logicalContentDigest,
      files = observed
    )
    if problems.isEmpty then
      LoadExchangeManifest
        .checkTableContent(table, content)
        .foreach(f => problems += s"${f.field}: ${f.detail}")
    if problems.nonEmpty then
      throw VerificationFailure(
        s"table ${st.name}: read-back verification failed: ${problems.take(20).mkString("; ")}" +
          (if problems.size > 20 then s" (and ${problems.size - 20} more)" else "")
      )
    TableResult(table, st.table.logicalContentDigest, observed.map(_.sizeBytes).sum)

  /** The bounds of the read-back of one written file (core `LoadExchangeFiles.Limits`; chosen by
    * this converter, generous for its own valid output): at most 16 GiB stored, 16 GiB after
    * decompression and 64 MiB per line. A file beyond them fails read-back (exit 4, no manifest);
    * lower `--lines-per-file` then. The largest file of the recorded J5 conversion is 82 MB and its
    * longest lines are a few kilobytes.
    */
  val ReadBackLimits: LoadExchangeFiles.Limits =
    LoadExchangeFiles.Limits(
      maxStoredBytes = 16L << 30,
      maxDecompressedBytes = 16L << 30,
      maxLineBytes = 64 << 20
    )

  // ------------------------------------------------------------------ 5. manifests

  /** The provenance of the artifact: this converter step and run, input = the source export run. */
  def provenanceOf(runId: RunId, sourceRun: RunId): Provenance =
    Provenance(
      sourceType = SourceType.SCHOLARCHAIN,
      inputRunIds = Vector(sourceRun),
      step = StepName,
      stepVersion = StepVersion,
      runId = runId
    )

  def manifestFor(cfg: Config, source: Source, tables: Vector[LoadExchangeTable]) =
    LoadExchangeManifest(
      runId = cfg.runId,
      sourceExportRunId = source.runId,
      sourceExportManifestSha256 = source.manifestSha256,
      sourceExportManifestSchemaVersion = LoadExchangeManifest.SourceSchemaVersion,
      scratchCandidate = source.manifest.scratchCandidate,
      dataScope = source.manifest.dataScope,
      rowEncoding = LoadExchangeRows.RowEncoding,
      tables = tables,
      provenance = provenanceOf(cfg.runId, source.runId)
    )

  /** Run-manifest parameter keys that say where a run executed, not what it was configured to do:
    * never part of the configHash.
    */
  val ConfigHashExcludedKeys: Set[String] = Set(
    "spark.master",
    "spark.sparkVersion",
    "loadExchange.outDir",
    "loadExchange.sourceExportManifestPath"
  )

  def configHashOf(parameters: Map[String, String]): String =
    "sha256:" + Hashing.digest(
      "spark-load-exchange-config-v1",
      parameters.toVector
        .filterNot((k, _) => ConfigHashExcludedKeys(k))
        .sortBy(_._1)
        .flatMap((k, v) => Vector(k, v))*
    )

  /** The plain run-manifest-v1 of this converter run (core `RunManifest.validate`): parent = the
    * source export run; the one dataset input is the source export manifest (its path and the
    * SHA-256 of its bytes); the parameters name the selection, the encoding and the outputs.
    */
  def runManifestFor(cfg: Config, source: Source, spark: SparkSession): RunManifest =
    val tables = source.tables.map(_.name)
    val parameters = Map(
      "loadExchange.sourceExportRunId" -> source.runId.value,
      "loadExchange.sourceExportManifestSha256" -> s"sha256:${source.manifestSha256}",
      "loadExchange.sourceExportManifestPath" -> source.manifestPath.toUri.toString,
      "loadExchange.sourceExportManifestSchemaVersion" -> LoadExchangeManifest.SourceSchemaVersion,
      "loadExchange.selection" -> cfg.selection,
      "loadExchange.tables" -> tables.mkString(","),
      "loadExchange.rowEncoding" -> LoadExchangeRows.RowEncoding,
      "loadExchange.rowOrder" -> "ascending-utf8-bytes-of-the-canonical-line",
      "loadExchange.compression" -> cfg.compression.token,
      "loadExchange.linesPerFile" -> cfg.linesPerFile.toString,
      "loadExchange.outDir" -> cfg.outDir.toAbsolutePath.normalize.toUri.toString,
      "loadExchange.manifestFile" -> LoadExchangeManifest.FileName,
      "loadExchange.summaryFile" -> SummaryFile,
      "loadExchange.logicalContentDigestVersion" -> LogicalContentDigestV2.Version,
      "spark.treeState" -> cfg.treeState,
      "spark.codeRevisionSource" -> "attested-by-caller",
      "spark.master" -> spark.sparkContext.master,
      "spark.sparkVersion" -> spark.version
    )
    val m = RunManifest(
      runId = cfg.runId,
      parentRunIds = Vector(source.runId),
      step = StepName,
      stepVersion = StepVersion,
      codeRevision = cfg.codeRevision,
      configVersion = 1,
      configHash = configHashOf(parameters),
      inputs = Vector(
        DatasetInput(
          sourceType = SourceType.SCHOLARCHAIN,
          snapshot = source.runId.value,
          checksum = s"sha256:${source.manifestSha256}",
          uri = source.manifestPath.toUri.toString,
          selection = Some(s"tables: ${tables.mkString(",")}")
        )
      ),
      parameters = parameters,
      outputSchemaVersions = (SchemaVersion.LoadExchangeManifest.value +:
        source.tables.map(_.table.schemaVersion)).distinct,
      createdAt = cfg.createdAt
    )
    val findings = RunManifest.validate(m)
    if findings.nonEmpty then refuse(s"run manifest invalid: ${show(findings)}")
    m

  /** The human-readable verification summary (one line per table). */
  def summaryText(cfg: Config, source: Source, results: Vector[TableResult]): String =
    val b = StringBuilder()
    b ++= "ScholarChain load exchange: verification summary\n"
    b ++= s"converterRunId ${cfg.runId.value}\n"
    b ++= s"converterStep $StepName $StepVersion codeRevision ${cfg.codeRevision} " +
      s"treeState ${cfg.treeState}\n"
    b ++= s"sourceExportRunId ${source.runId.value}\n"
    b ++= s"sourceExportManifestSha256 ${source.manifestSha256}\n"
    b ++= s"sourceExportManifestPath ${source.manifestPath}\n"
    b ++= s"selection ${cfg.selection} compression ${cfg.compression.token} " +
      s"linesPerFile ${cfg.linesPerFile} rowEncoding ${LoadExchangeRows.RowEncoding}\n"
    b ++= "checks per table: rows = source rowCount; logical-content-v2 digest recomputed from " +
      "the lines read back = source logicalContentDigest; every line canonical (checkLine) with " +
      "provenance.runId = sourceExportRunId; every file re-read (size, SHA-256, lines)\n"
    b ++= "table rows files bytes logicalContentDigest result\n"
    results.foreach { r =>
      val t = r.table
      val ok = t.logicalContentDigest == r.sourceDigest
      b ++= s"${t.tableName} ${t.rowCount} ${t.files.size} ${r.bytes} ${t.logicalContentDigest} " +
        s"${if ok then "MATCH" else "MISMATCH"}\n"
    }
    b ++= s"total tables ${results.size} rows ${results.map(_.table.rowCount).sum} files " +
      s"${results.map(_.table.files.size).sum} bytes ${results.map(_.bytes).sum}\n"
    b.result()

  private def publish(cfg: Config, source: Source, out: Path, results: Vector[TableResult]) =
    val manifest = manifestFor(cfg, source, results.map(_.table))
    def fail(m: String): Nothing = throw VerificationFailure(m)
    val findings = LoadExchangeManifest.validate(manifest)
    if findings.nonEmpty then fail(s"load-exchange manifest invalid: ${show(findings)}")
    val cross = LoadExchangeManifest.crossCheck(manifest, source.manifest, source.manifestSha256)
    if cross.nonEmpty then fail(s"load-exchange manifest differs from the source: ${show(cross)}")
    val line = Wire
      .encode(manifest)
      .fold(f => fail(s"load-exchange manifest rejected: ${show(f)}"), identity)
    val bytes = (line + "\n").getBytes(UTF_8)
    // core's mandatory consumer step 0, on the EXACT bytes about to be written and the EXACT
    // source manifest bytes that were hashed: nothing is published on any finding
    val verified = LoadExchangeManifest
      .verifyAgainstSource(bytes, source.manifestBytes)
      .fold(
        f => fail(s"load-exchange manifest does not verify against the source: ${show(f)}"),
        identity
      )
    if verified.manifest != manifest then fail("the verified manifest decodes differently")
    // the directory holds exactly the run manifest and the recorded data files
    val expected = manifest.tables.flatMap(_.files.map(_.path)).toSet + RunManifestPath
    val present = filesUnder(out)
    if present != expected then
      fail(
        s"output directory content differs from the recorded files: unexpected " +
          s"${(present -- expected).toVector.sorted.take(5).mkString(",")}; missing " +
          s"${(expected -- present).toVector.sorted.take(5).mkString(",")}"
      )
    writeNew(out.resolve(SummaryFile), summaryText(cfg, source, results).getBytes(UTF_8))
    val path = out.resolve(LoadExchangeManifest.FileName)
    writeNew(path, bytes)
    val back = Files.readAllBytes(path)
    if !java.util.Arrays.equals(back, bytes) then fail("manifest read-back differs")
    val decoded = Wire
      .decode[LoadExchangeManifest](String(back, UTF_8).stripSuffix("\n"))
      .fold(f => fail(s"manifest read-back rejected: ${show(f)}"), identity)
    if decoded != manifest then fail("manifest read-back decodes differently")
    Result(manifest, path, Hashing.sha256Hex(back), source, results)

  // ------------------------------------------------------------------ helpers

  private def filesUnder(dir: Path): Set[String] =
    val s = Files.walk(dir)
    try
      s.iterator()
        .asScala
        .filter(Files.isRegularFile(_))
        .map(p => dir.relativize(p).iterator().asScala.map(_.toString).mkString("/"))
        .toSet
    finally s.close()

  private def writeNew(path: Path, bytes: Array[Byte]): Unit =
    Files.createDirectories(path.getParent)
    Files.write(path, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)

  private def readSmall(p: Path): Array[Byte] =
    if !Files.isRegularFile(p) then refuse(s"$p is missing or not a file")
    if Files.size(p) > MaxSmallFileBytes then refuse(s"$p is larger than $MaxSmallFileBytes bytes")
    try Files.readAllBytes(p)
    catch case e: java.io.IOException => refuse(s"$p cannot be read: ${e.getMessage}")

  /** Size and SHA-256 of exactly the bytes read from `p` (streamed). */
  def sizeAndSha256(p: Path): (Long, String) =
    val md = MessageDigest.getInstance("SHA-256")
    val buf = new Array[Byte](1 << 20)
    var size = 0L
    try
      val in = Files.newInputStream(p)
      try
        var n = in.read(buf)
        while n >= 0 do
          md.update(buf, 0, n)
          size += n
          n = in.read(buf)
      finally in.close()
    catch case e: java.io.IOException => refuse(s"$p cannot be read: ${e.getMessage}")
    (size, HexFormat.of().formatHex(md.digest()))

  def strictUtf8(bytes: Array[Byte]): Either[String, String] =
    try
      Right(
        UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString
      )
    catch case _: CharacterCodingException => Left("not valid UTF-8")

/** Executor side of the encoding step: the canonical line of every row, or its reject reason. No
  * driver state is captured (the row codec is looked up by schema version).
  */
final class ExchangeLineFn(rowSchemaVersion: String, sourceRunId: String)
    extends MapPartitionsFunction[Row, Row]:
  override def call(it: java.util.Iterator[Row]): java.util.Iterator[Row] =
    val cols = LoadExchangeRows
      .schemaOf(rowSchemaVersion)
      .getOrElse(throw IllegalStateException(s"no row codec for $rowSchemaVersion"))
      .columns
    it.asScala.map { r =>
      val res =
        try LoadExchange.lineOf(rowSchemaVersion, cols, r, sourceRunId)
        catch case NonFatal(e) => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}")
      res match
        case Right(l) => Row(l, null)
        case Left(e)  => Row(null, e.take(512))
    }.asJava
