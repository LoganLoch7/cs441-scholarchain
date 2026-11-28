package scholarchain.spark.output

import java.io.{Externalizable, ObjectInput, ObjectOutput}
import java.security.MessageDigest
import java.util.HexFormat

import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FileSystem, Path}
// FileSystem.getFileChecksum is deliberately never used (it may return an S3 ETag)
import org.apache.spark.api.java.function.MapPartitionsFunction
import org.apache.spark.sql.{DataFrame, Encoders, Row, SparkSession}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.core.enums.{ChecksumComputation, FileChecksumAlgorithm, SourceType}
import scholarchain.core.id.{FileSetSha256, RunId}
import scholarchain.core.json.Wire
import scholarchain.core.model.{ExportManifestV2, ExportPartitionValue, FileChecksum}
import scholarchain.core.provenance.Provenance
import scholarchain.spark.{AnalysisContext, Steps, Versions}
import scholarchain.spark.digest.DistributedDigest
import scholarchain.spark.metrics.RunMetrics
import scholarchain.spark.schema.SparkSchemas

/** A Hadoop Configuration shipped to executors (`Externalizable` through `Configuration.write`).
  * Its content is never printed or logged (`toString` hides it). The configuration carries only
  * what the session was configured with; this module adds no credential to it.
  */
final class HadoopConf() extends Externalizable:
  private var conf: Configuration = null

  def this(c: Configuration) =
    this()
    conf = c

  def value: Configuration = conf

  override def toString: String = "HadoopConf(<not shown>)"

  override def writeExternal(out: ObjectOutput): Unit = conf.write(out)

  override def readExternal(in: ObjectInput): Unit =
    conf = new Configuration(false)
    conf.readFields(in)

/** One listed file: absolute path, path relative to its root, table (or role), partition value (""
  * when unpartitioned), listed size and modification time.
  */
final case class ListedFile(
    abs: String,
    rel: String,
    table: String,
    partValue: String,
    size: Long,
    mtime: Long
)

/** The run-wide budget of file metadata entries the driver may retain (review round 5, finding 3;
  * HA7). ONE instance per run: every listing of the run (inputs, every table, the side files, the
  * present-file check, stat'ed single files) reserves one entry per retained file BEFORE retaining
  * it, so the bound holds for the run total, not per call, and crossing it fails (fail closed,
  * IllegalStateException) before more memory is allocated. Reservations are never returned: the
  * count is the cumulative number of entries retained during the run, an upper bound on what is
  * held at any moment. A safety limit, not a scalability claim (JOBS.md).
  *
  * Scope (review round 6, finding 2; HA8): the budget covers ONLY the file metadata this module
  * itself retains (the `ListedFile` / (path, size, mtime) entries of [[Checksums.list]],
  * [[Checksums.listAll]] and the stat'ed single files). It does NOT bound Spark's own driver-side
  * file index: `spark.read.text` in `Inputs.load`, `spark.read.parquet` in `Export.withRowCounts`
  * and `Checksums.readBackSummaries`, and the `InMemoryFileIndex` / `listStatus` calls Spark makes
  * for them, list and cache file statuses outside this count. Nor does it bound every transient
  * allocation of a listing (Hadoop iterator pages, `FileStatus` objects before they are reduced to
  * an entry, the local relations built from the entries). It is therefore NOT a complete
  * driver-memory bound.
  */
final class ListingBudget(val maxEntries: Long):
  require(maxEntries >= 1, s"maxEntries must be >= 1, got $maxEntries")
  private var used = 0L

  /** Entries reserved so far in this run. */
  def retained: Long = synchronized(used)

  /** Reserves one entry for `what` (the listing site); fails when the run total would exceed
    * [[maxEntries]].
    */
  def reserve(what: String): Unit = synchronized {
    if used >= maxEntries then
      throw IllegalStateException(
        s"$what: driver-retained file metadata of this run would exceed $maxEntries entries " +
          s"($used already retained by earlier listings of the run; run-wide bound " +
          "Checksums.MaxDriverListedFiles; a safety limit; a distributed listing is required " +
          "beyond it)"
      )
    used += 1
  }

object ListingBudget:
  /** A fresh budget of [[Checksums.MaxDriverListedFiles]] entries for one run. */
  def forRun(): ListingBudget = ListingBudget(Checksums.MaxDriverListedFiles.toLong)

/** File-byte evidence (SPEC-P6-SCALE-V2 section 4; human authorization HA5): the SHA-256 of exactly
  * the bytes READ BACK from storage, computed on the executors. Never an ETag, never
  * `FileSystem.getFileChecksum` (which may return an ETag on S3A), never a value from the write
  * path.
  *
  *   - The driver only LISTS files (path, size, modification time).
  *   - Executors ([[FileHashFn]]) stream each file through SHA-256 with a 1 MiB buffer, count the
  *     bytes (and newlines, for JSON Lines side files), then re-stat the file; a read error, a byte
  *     count different from the listed size, or a size or modification time that changed is a
  *     failure (the run fails; nothing is skipped).
  *   - Data files become file-checksum-v1 rows (core codec), written distributedly as JSON Lines
  *     directly under `run_id=<runId>/_checksums/` with the writer's own names, no rename
  *     ([[writeSideDataset]]; HA7, core SPEC 4.4.1); never one driver list. The side files
  *     themselves are hashed by read-back the same way (ChecksumFileRef, names verbatim).
  *   - Every file entry the driver retains is charged to one run-wide [[ListingBudget]]
  *     ([[MaxDriverListedFiles]]).
  *   - Per partition and per table, the file count, row sum and file-set-sha256-v1 digest are
  *     computed distributedly ([[summaries]]: core entry hash, bucketed digest per group); the
  *     driver receives one row per group.
  *   - [[readBackSummaries]] reads exactly the listed side files back, decodes every line with the
  *     core codec and recomputes the same summaries, which must equal the manifest's (core
  *     `ExportManifestV2.checkPartition`; the run fails otherwise).
  *
  * Cost: every output byte is read once more (on S3: one more GET per file).
  */
object Checksums:
  val BufferBytes: Int = 1 << 20

  val ToHashSchema: StructType = StructType(
    Seq(
      StructField("abs", StringType),
      StructField("rel", StringType),
      StructField("table", StringType),
      StructField("partValue", StringType),
      StructField("rowCount", LongType),
      StructField("size", LongType),
      StructField("mtime", LongType)
    )
  )

  val HashedSchema: StructType = StructType(
    Seq(
      StructField("abs", StringType),
      StructField("rel", StringType),
      StructField("table", StringType),
      StructField("partValue", StringType),
      StructField("rowCount", LongType),
      StructField("size", LongType),
      StructField("sha256", StringType),
      StructField("newlines", LongType),
      StructField("entryHash", StringType),
      StructField("line", StringType),
      StructField("error", StringType)
    )
  )

  /** Group key of a partition and of a whole table in [[summaries]]. */
  def partitionKey(table: String, partValue: String): String = s"P\u0001$table\u0001$partValue"
  def tableKey(table: String): String = s"T\u0001$table"

  /** Per-group observation: files, row sum, `file-set-sha256-v1:<hex>`. */
  final case class Summary(files: Long, rows: Long, fileSetDigest: String)

  /** RUN-WIDE bound on the file metadata entries the driver retains (review round 5, finding 3;
    * HA7; JOBS.md "File enumeration and S3 renames"): every listing of one run (input datasets,
    * every output table, the checksum side files and their present-file check, stat'ed manifests
    * and re-stat'ed side files) charges ONE [[ListingBudget]], one entry per retained file, before
    * the entry is retained. A fail-closed SAFETY value chosen from an estimate of the driver memory
    * per retained entry (path strings plus sizes, roughly 0.5-1 KiB, so about 50-100 MiB at the
    * bound against a 1536 MiB driver heap); it is NOT a calibrated or measured threshold and NOT a
    * scalability claim. Exceeding it fails the run with an explicit error instead of growing driver
    * memory; a distributed listing is the designed successor (not implemented). It counts
    * module-retained metadata only: Spark's internal file index (`Inputs.load`,
    * `spark.read.parquet` / `spark.read.text`) and transient listing allocations are outside it, so
    * it is not a complete driver-memory bound ([[ListingBudget]]).
    */
  val MaxDriverListedFiles: Int = 100000

  /** Regular, non-hidden files under `dir` (recursive) accepted by `accept(name)`, as listed. The
    * listing is consumed through Hadoop's `listFiles` iterator; every accepted file is first
    * reserved in the run's `budget` ([[ListingBudget.reserve]]), which fails
    * (IllegalStateException) as soon as the run-wide bound would be crossed, before the entry is
    * retained; never silently truncated.
    */
  def list(
      fs: FileSystem,
      dir: Path,
      accept: String => Boolean,
      budget: ListingBudget
  ): Vector[(Path, Long, Long)] =
    if !fs.exists(dir) then Vector.empty
    else
      val out = ArrayBuffer[(Path, Long, Long)]()
      val it = fs.listFiles(dir, true)
      while it.hasNext do
        val f = it.next()
        val name = f.getPath.getName
        if f.isFile && !name.startsWith("_") && !name.startsWith(".") && accept(name) then
          budget.reserve(s"listing of $dir")
          out += ((f.getPath, f.getLen, f.getModificationTime))
      out.toVector.sortBy(_._1.toString)

  /** EVERY regular file under `dir` (recursive, hidden and metadata files included), as listed;
    * each one reserved in `budget` before it is retained (see [[list]]).
    */
  def listAll(fs: FileSystem, dir: Path, budget: ListingBudget): Vector[(Path, Long, Long)] =
    if !fs.exists(dir) then Vector.empty
    else
      val out = ArrayBuffer[(Path, Long, Long)]()
      val it = fs.listFiles(dir, true)
      while it.hasNext do
        val f = it.next()
        if f.isFile then
          budget.reserve(s"listing of $dir")
          out += ((f.getPath, f.getLen, f.getModificationTime))
      out.toVector.sortBy(_._1.toString)

  /** `p` relative to `root` (both qualified by `fs`); fails when `p` is not under `root`. */
  def relative(fs: FileSystem, root: Path, p: Path): String =
    val r = fs.makeQualified(root).toUri.getPath.stripSuffix("/") + "/"
    val q = fs.makeQualified(p).toUri.getPath
    if !q.startsWith(r) then throw IllegalStateException(s"$p is not under $root")
    q.stripPrefix(r)

  def toHashFrame(spark: SparkSession, files: Seq[ListedFile]): DataFrame =
    SparkSchemas.rowsToFrame(
      spark,
      files.map(f => Row(f.abs, f.rel, f.table, f.partValue, 0L, f.size, f.mtime)),
      ToHashSchema
    )

  /** Executor hashing of `files` (columns of [[ToHashSchema]]); `dataFiles` = emit file-checksum-v1
    * lines. Partitions: at most 4 per default-parallelism slot, at least 1.
    */
  def hash(
      spark: SparkSession,
      ctx: AnalysisContext,
      files: DataFrame,
      fileCount: Long,
      dataFiles: Boolean,
      partitionColumn: String
  ): DataFrame =
    val parts =
      math.max(1L, math.min(fileCount, 4L * spark.sparkContext.defaultParallelism)).toInt
    files
      .repartition(parts)
      .mapPartitions(
        FileHashFn(
          HadoopConf(spark.sparkContext.hadoopConfiguration),
          dataFiles,
          ctx.runId,
          ctx.inputRunIds.mkString(","),
          partitionColumn
        ),
        Encoders.row(HashedSchema)
      )

  /** Fails (exception) when any hashed row carries an error. */
  def failOnErrors(hashed: DataFrame, what: String): Unit =
    val bad = hashed.where(col("error").isNotNull).select("rel", "error").limit(3).collect()
    RunMetrics.collected(s"checksums.errors:$what", bad.length.toLong)
    if bad.nonEmpty then
      throw IllegalStateException(
        s"$what: file read-back checksum failed: " +
          bad.map(r => s"${r.getString(0)}: ${r.getString(1)}").mkString("; ")
      )

  /** Per partition and per table of `entries` (columns table, partValue, rowCount, entryHash):
    * files, row sum and file-set digest. One row per group reaches the driver. A duplicate path
    * (the same entry twice in a group) fails.
    */
  def summaries(entries: DataFrame, what: String): Map[String, Summary] =
    val keyed = entries
      .select(
        concat(lit("P\u0001"), col("table"), lit("\u0001"), col("partValue")).as("g"),
        col("entryHash").as("h"),
        col("rowCount")
      )
      .unionByName(
        entries.select(
          concat(lit("T\u0001"), col("table")).as("g"),
          col("entryHash").as("h"),
          col("rowCount")
        )
      )
    val counts = keyed.groupBy("g").agg(count(lit(1)).as("files"), sum(col("rowCount")).as("rows"))
    val digests = DistributedDigest.perGroup(keyed.select("g", "h"), FileSetSha256.Profile)
    val rows = counts.join(digests, Seq("g"), "left").collect()
    RunMetrics.collected(s"checksums.summaries:$what", rows.length.toLong)
    rows.toVector.map { r =>
      val g = r.getAs[String]("g")
      val err = Option(r.getAs[String]("error"))
      val hex = Option(r.getAs[String]("hex"))
      if err.nonEmpty || hex.isEmpty then
        throw IllegalStateException(s"$what: file-set digest of $g failed: ${err.getOrElse("-")}")
      val files = r.getAs[Long]("files")
      if r.getAs[Long]("distinct") != r.getAs[Long]("elements") || r.getAs[Long](
          "elements"
        ) != files
      then throw IllegalStateException(s"$what: a path occurs twice in file set $g")
      g -> Summary(files, r.getAs[Long]("rows"), FileSetSha256.Prefix + hex.get)
    }.toMap

  /** Writes the `line` column of `hashed` as JSON Lines under `dir` (= `<runRoot>/_checksums`) with
    * Spark's text writer and returns the side files EXACTLY as the writer produced them (HA7; core
    * SPEC-P6-SCALE-V2 4.4.1): no rename, the writer's own names (Spark: `part-<n>-<uuid>-c000.txt`;
    * the content is still uncompressed UTF-8 JSON Lines, one file-checksum-v1 per line). At most
    * 4096 side files (`parts`), each about 100,000 lines or fewer. See [[sideFiles]] for the
    * enumeration and its fail-closed name check.
    */
  def writeSideDataset(
      hashed: DataFrame,
      dir: String,
      runRoot: String,
      entries: Long,
      budget: ListingBudget
  ): Vector[ListedFile] =
    val parts = math.max(1L, math.min(4096L, (entries + 99999L) / 100000L)).toInt
    hashed.select("line").repartition(parts).write.mode("errorifexists").text(dir)
    val path = Path(dir)
    val fs = path.getFileSystem(hashed.sparkSession.sparkContext.hadoopConfiguration)
    sideFiles(fs, path, Path(runRoot), budget)

  /** The produced checksum side files under `dir`, path relative to `runRoot`, sorted by path.
    * Hadoop/Spark hidden or metadata entries (core `ExportManifestV2.isHiddenChecksumEntry`: the
    * first segment below `_checksums/` starts with `.` or `_`, e.g. `_SUCCESS`, `.part-*.crc`) are
    * skipped; every other file must pass core `ExportManifestV2.checksumFileNameError` (one safe
    * segment directly under `_checksums/`), otherwise the run fails (IllegalStateException). Every
    * listed file is charged to `budget`.
    */
  def sideFiles(
      fs: FileSystem,
      dir: Path,
      runRoot: Path,
      budget: ListingBudget
  ): Vector[ListedFile] =
    listAll(fs, dir, budget).flatMap { (p, size, mtime) =>
      val rel = relative(fs, runRoot, p)
      if ExportManifestV2.isHiddenChecksumEntry(rel) then None
      else
        ExportManifestV2
          .checksumFileNameError(rel)
          .foreach(e => throw IllegalStateException(s"checksum side file '$rel' rejected: $e"))
        Some(ListedFile(fs.makeQualified(p).toString, rel, "_checksums", "", size, mtime))
    }

  /** Reads back EXACTLY the given side files (absolute paths; never a directory, glob or extension
    * filter), decodes each line with the core codec and returns the same summaries as [[summaries]]
    * (fail closed on any undecodable line). No file: no summaries.
    */
  def readBackSummaries(spark: SparkSession, files: Seq[String]): Map[String, Summary] =
    if files.isEmpty then Map.empty
    else
      val decoded = spark.read
        .text(files*)
        .mapPartitions(DecodeChecksumFn(), Encoders.row(DecodeChecksumFn.schema))
        .persist(org.apache.spark.storage.StorageLevel.MEMORY_AND_DISK)
      try
        val bad = decoded.where(col("error").isNotNull).select("error").limit(3).collect()
        if bad.nonEmpty then
          throw IllegalStateException(
            s"checksum side dataset: undecodable lines: ${bad.map(_.getString(0)).mkString("; ")}"
          )
        summaries(decoded.where(col("error").isNull), "read-back")
      finally decoded.unpersist()

  /** Provenance of a file-checksum-v1 row (as `Prov.record`, built on the executor). */
  def provenance(runId: String, inputRunIds: Vector[String]): Provenance =
    Provenance(
      sourceType = SourceType.SCHOLARCHAIN,
      inputRunIds =
        inputRunIds.map(s => RunId.parse(s).fold(e => throw IllegalArgumentException(e), identity)),
      step = Steps.Checksums,
      stepVersion = Versions.StepVersion,
      policyVersion = Some(Versions.Policy),
      runId = RunId.parse(runId).fold(e => throw IllegalArgumentException(e), identity)
    )

/** Executor side of [[Checksums.hash]]: streams each file's bytes through SHA-256 (1 MiB buffer),
  * counts bytes and newlines, re-stats the file, and (for data files) builds the file-checksum-v1
  * line with the core codec. Every failure becomes an `error` value.
  */
final class FileHashFn(
    conf: HadoopConf,
    dataFiles: Boolean,
    runId: String,
    inputRunIds: String,
    partitionColumn: String
) extends MapPartitionsFunction[Row, Row]:
  override def call(it: java.util.Iterator[Row]): java.util.Iterator[Row] =
    val inputs = inputRunIds.split(',').toVector.filter(_.nonEmpty)
    lazy val prov = Checksums.provenance(runId, inputs)
    val buf = new Array[Byte](Checksums.BufferBytes)
    it.asScala.map { r =>
      val abs = r.getString(0)
      val rel = r.getString(1)
      val table = r.getString(2)
      val part = r.getString(3)
      val rowCount = r.getLong(4)
      val listedSize = r.getLong(5)
      val listedMtime = r.getLong(6)
      def fail(e: String) =
        Row(abs, rel, table, part, rowCount, listedSize, null, null, null, null, e)
      try
        val p = new Path(abs)
        val fs = p.getFileSystem(conf.value)
        val md = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        var newlines = 0L
        val in = fs.open(p)
        try
          var n = in.read(buf)
          while n >= 0 do
            if n > 0 then
              md.update(buf, 0, n)
              bytes += n
              var i = 0
              while i < n do
                if buf(i) == '\n' then newlines += 1
                i += 1
            n = in.read(buf)
        finally in.close()
        val after = fs.getFileStatus(p)
        if bytes != listedSize then fail(s"read $bytes bytes, listed $listedSize")
        else if after.getLen != listedSize then fail("size changed after listing")
        else if after.getModificationTime != listedMtime then
          fail("modification time changed after listing")
        else
          val sha = HexFormat.of().formatHex(md.digest())
          val entry = FileSetSha256.entryHash(FileSetSha256.Entry(rel, bytes, sha))
          val line =
            if !dataFiles then Right(null)
            else
              val values =
                if part.isEmpty then Vector()
                else Vector(ExportPartitionValue(partitionColumn, part))
              Wire
                .encode(
                  FileChecksum(
                    rel,
                    table,
                    values,
                    rowCount,
                    bytes,
                    sha,
                    FileChecksumAlgorithm.SHA256_FILE_BYTES,
                    ChecksumComputation.EXECUTOR_STREAM,
                    None,
                    prov
                  )
                )
                .left
                .map(_.map(f => s"${f.field}: ${f.detail}").mkString("; "))
          (entry, line) match
            case (Left(e), _)         => fail(s"entry: $e")
            case (_, Left(e))         => fail(s"file-checksum-v1 rejected: $e")
            case (Right(h), Right(l)) =>
              Row(abs, rel, table, part, rowCount, bytes, sha, newlines, h, l, null)
      catch case NonFatal(e) => fail(s"${e.getClass.getSimpleName}: ${e.getMessage}".take(512))
    }.asJava

/** Decodes file-checksum-v1 lines (core codec) into (table, partValue, rowCount, entryHash). */
final class DecodeChecksumFn extends MapPartitionsFunction[Row, Row]:
  override def call(it: java.util.Iterator[Row]): java.util.Iterator[Row] =
    it.asScala.map { r =>
      val line = r.getString(0)
      Wire.decode[FileChecksum](line) match
        case Left(fs) =>
          Row(null, null, null, null, fs.map(f => s"${f.field}: ${f.detail}").mkString("; "))
        case Right(c) =>
          FileSetSha256.entryHash(FileChecksum.entry(c)) match
            case Left(e)  => Row(null, null, null, null, e)
            case Right(h) =>
              Row(c.tableName, c.partitionValues.headOption.fold("")(_.value), c.rowCount, h, null)
    }.asJava

object DecodeChecksumFn:
  val schema: StructType = StructType(
    Seq(
      StructField("table", StringType),
      StructField("partValue", StringType),
      StructField("rowCount", LongType),
      StructField("entryHash", StringType),
      StructField("error", StringType)
    )
  )
