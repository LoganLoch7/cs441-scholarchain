package scholarchain.spark.independent

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Try

import org.apache.spark.sql.Row
import org.apache.spark.sql.functions.col
import org.apache.spark.sql.types.*

import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.{AuthorMentionNode, AuthoredEdge, AuthorshipAffiliation}
import scholarchain.core.model.{BridgeMeasure, CappedWork}
import scholarchain.core.model.{CoauthorEdgeSupport, CoauthoredWithEdge, CollaborationMetrics}
import scholarchain.core.model.{Community, CommunityMembership, ComponentMembership}
import scholarchain.core.model.{ComponentSummary, CrossCommunityEdge, ExportManifestV2}
import scholarchain.core.model.{ComponentWindowSummary, ResearcherStructureChange}
import scholarchain.core.model.WindowPartitionComparison
import scholarchain.core.model.{FileChecksum, GraphCoverage, GraphEdgeEvidence, GraphEdgeV2}
import scholarchain.core.model.{Institution, IntegrityViolationV2, KCore, MaximumTeamWork}
import scholarchain.core.model.{MentionDecisionLink, MentionResolution, PairReconciliation}
import scholarchain.core.model.{PathEvidence, PathStatistics, ResearcherNode, SemanticSummary}
import scholarchain.core.model.{StageCount, TemporalDelta, Topic, Venue, WindowDefinition}
import scholarchain.core.model.WorkNode

/** Independent verification of a completed c2 run's written evidence, by test-engineer:
  *
  *   - LOGICAL ROWS: every row of every table is read back from Parquet, turned into JSON by this
  *     file's own Row walker, decoded and re-encoded with the table's CORE CODEC (`Wire.decode` /
  *     `Wire.encode`, the shared serialization contract; the table -> record mapping below is this
  *     file's own, written from JOBS.md), reduced to its run-independent line by
  *     [[ScaleOracle.runIndependentLine]] and hashed by [[ScaleOracle.lineHash]]. Rows are streamed
  *     to the driver partition by partition (at most ~500 rows per partition), never collected as a
  *     whole, so graph-sized tables respect `spark.driver.maxResultSize = 1m`.
  *   - logical-content-v2: recomputed by [[ScaleOracle]] from those lines and compared with the
  *     manifest and the run summary.
  *   - FILE EVIDENCE: exactly the checksum side files listed in the manifest (`checksumFiles[*]
  *     .path`, SPEC 4.4.1; names checked by this file's own grammar, any extension) are read, every
  *     line decoded with the core codec; the listing must equal the non-hidden files under
  *     `_checksums/`; every data file on disk is hashed here with java.security SHA-256 and
  *     compared (path, size, sha256), the file set must be complete both ways, per-file row counts
  *     are recounted, file-set-sha256-v1 digests per table and partition are recomputed by
  *     [[ScaleOracle.fileSet]], the checksum side files are hashed too, and no ETag-shaped value
  *     may appear anywhere.
  *   - INPUT LABELS: every run-manifest input is `file-set-sha256-v1:` and equals the digest
  *     recomputed here over the files of its directory.
  *
  * No Spark-module helper (Validation, RowJson, CodecLines, Checksums, DistributedDigest) and no
  * core digest implementation is used. Every check returns problems as text; tests assert none.
  */
object ExportEvidence:
  // ---------------------------------------------------------------- rows -> canonical lines

  def rowJson(r: Row): ujson.Obj =
    val obj = ujson.Obj()
    r.schema.fields.zipWithIndex.foreach { (f, i) =>
      if !r.isNullAt(i) then obj(f.name) = value(r.get(i), f.dataType)
    }
    obj

  private def value(v: Any, t: DataType): ujson.Value = t match
    case _: StringType   => ujson.Str(v.asInstanceOf[String])
    case _: IntegerType  => ujson.Num(v.asInstanceOf[Int].toDouble)
    case _: LongType     => ujson.Num(v.asInstanceOf[Long].toDouble)
    case _: DoubleType   => ujson.Num(v.asInstanceOf[Double])
    case _: BooleanType  => ujson.Bool(v.asInstanceOf[Boolean])
    case ArrayType(e, _) =>
      ujson.Arr.from(v.asInstanceOf[scala.collection.Seq[Any]].map { x =>
        if x == null then ujson.Null else value(x, e)
      })
    case MapType(_, vt, _) =>
      val entries = v.asInstanceOf[scala.collection.Map[String, Any]].toVector
      ujson.Obj.from(entries.sortBy(_._1)(using ScaleOracle.CodePointOrdering).map { (k, x) =>
        k -> (if x == null then ujson.Null else value(x, vt))
      })
    case _: StructType => rowJson(v.asInstanceOf[Row])
    case other         => throw IllegalStateException(s"unsupported column type $other")

  type LineFn = ujson.Obj => Either[String, String]

  /** Decode with the record's core codec (every REJECT rule applies), re-encode canonically. */
  private def via[T](using c: RecordCodec[T]): LineFn = json =>
    val fields = json.value.toSeq.filterNot(_._1 == Wire.SchemaVersionKey)
    val line =
      ujson.Obj.from((Wire.SchemaVersionKey -> ujson.Str(c.schemaVersion.value)) +: fields)
    Wire.decode[T](ujson.write(line)) match
      case Left(fs) => Left(fs.mkString("; "))
      case Right(r) => Wire.encode(r).left.map(_.mkString("; "))

  /** A table's record mapping: the schema version its core codec decodes, and the line function. */
  final case class CodecEntry(schemaVersion: String, line: LineFn)

  private def entry[T](using c: RecordCodec[T]): CodecEntry =
    CodecEntry(c.schemaVersion.value, via[T])

  /** The 34 tables exported before repair-01 (M17R and earlier), in their export order (JOBS.md
    * "Repair-01": they keep their order and come first). Written here from the JOBS.md jobs table.
    */
  val PreRepairTableOrder: Vector[String] = Vector(
    "window_definition",
    "graph_coverage",
    "capped_work",
    "mention_resolution",
    "mention_decision_link",
    "researcher_node",
    "work_node",
    "author_mention_node",
    "authored_edge",
    "researcher_collaboration_metrics",
    "maximum_team_work",
    "coauthored_with",
    "coauthor_edge_support",
    "pair_reconciliation",
    "integrity_violation",
    "stage_count",
    "component_membership",
    "component_summary",
    "community_membership",
    "community",
    "cross_community_edge",
    "bridge_measure",
    "k_core",
    "path_evidence",
    "path_statistics",
    "temporal_delta",
    "semantic_summary",
    "venue",
    "institution",
    "affiliated_with",
    "affiliated_with_evidence",
    "topic",
    "has_topic",
    "has_topic_evidence"
  )

  /** The three repair-01 structure tables, appended after the 34 in this order (JOBS.md jobs 4 and
    * 9s).
    */
  val StructureTableOrder: Vector[String] = Vector(
    "component_window_summary",
    "researcher_structure_change",
    "window_partition_comparison"
  )

  /** Pre-repair exported table -> its record type (JOBS.md "Jobs" table; 34 tables), with the
    * codec's schema version.
    */
  val PreRepairEntries: Map[String, CodecEntry] = Map(
    "window_definition" -> entry[WindowDefinition],
    "graph_coverage" -> entry[GraphCoverage],
    "capped_work" -> entry[CappedWork],
    "mention_resolution" -> entry[MentionResolution],
    "mention_decision_link" -> entry[MentionDecisionLink],
    "researcher_node" -> entry[ResearcherNode],
    "work_node" -> entry[WorkNode],
    "author_mention_node" -> entry[AuthorMentionNode],
    "authored_edge" -> entry[AuthoredEdge],
    "researcher_collaboration_metrics" -> entry[CollaborationMetrics],
    "maximum_team_work" -> entry[MaximumTeamWork],
    "coauthored_with" -> entry[CoauthoredWithEdge],
    "coauthor_edge_support" -> entry[CoauthorEdgeSupport],
    "pair_reconciliation" -> entry[PairReconciliation],
    "integrity_violation" -> entry[IntegrityViolationV2],
    "stage_count" -> entry[StageCount],
    "component_membership" -> entry[ComponentMembership],
    "component_summary" -> entry[ComponentSummary],
    "community_membership" -> entry[CommunityMembership],
    "community" -> entry[Community],
    "cross_community_edge" -> entry[CrossCommunityEdge],
    "bridge_measure" -> entry[BridgeMeasure],
    "k_core" -> entry[KCore],
    "path_evidence" -> entry[PathEvidence],
    "path_statistics" -> entry[PathStatistics],
    "temporal_delta" -> entry[TemporalDelta],
    "semantic_summary" -> entry[SemanticSummary],
    "venue" -> entry[Venue],
    "institution" -> entry[Institution],
    "affiliated_with" -> entry[GraphEdgeV2],
    "affiliated_with_evidence" -> entry[GraphEdgeEvidence],
    "topic" -> entry[Topic],
    "has_topic" -> entry[GraphEdgeV2],
    "has_topic_evidence" -> entry[GraphEdgeEvidence]
  )

  /** The repair-01 structure tables -> their core records (core component-window-summary-v1,
    * researcher-structure-change-v1, window-partition-comparison-v1; independent core codecs, no
    * Spark-module code).
    */
  val StructureEntries: Map[String, CodecEntry] = Map(
    "component_window_summary" -> entry[ComponentWindowSummary],
    "researcher_structure_change" -> entry[ResearcherStructureChange],
    "window_partition_comparison" -> entry[WindowPartitionComparison]
  )

  /** Every always-exported table of a repair-01 run (37 = the 34 pre-repair tables + the three
    * structure tables) -> its record mapping.
    */
  val Entries: Map[String, CodecEntry] = PreRepairEntries ++ StructureEntries

  /** The 37 always-exported tables -> line function ([[logicalProblems]] requires a manifest of
    * exactly these tables, in [[PreRepairTableOrder]] then [[StructureTableOrder]] order).
    */
  val Codecs: Map[String, LineFn] = Entries.map((t, e) => t -> e.line)

  /** The 34 tables of a HISTORICAL pre-repair run -> line function (only for verifying preserved
    * pre-repair outputs, [[logicalProblems]] with `historicalPreRepair = true`).
    */
  val PreRepairCodecs: Map[String, LineFn] = PreRepairEntries.map((t, e) => t -> e.line)

  /** The output schema versions a repair-01 run manifest declares for the structure tables (the
    * core codecs' versions).
    */
  val StructureSchemaVersions: Vector[String] =
    StructureTableOrder.map(t => StructureEntries(t).schemaVersion)

  /** The descriptor version a repair-01 run manifest declares (JOBS.md "Output change ledger"). */
  val ConsumerHandoffSchemaVersion: String = "consumer-handoff-manifest-v1"

  /** Whether a run manifest is of a repair-01 run (Right(true): every structure version and the
    * consumer-handoff version are declared), of a historical pre-repair run (Right(false): none of
    * them is declared), or inconsistent (Left: only some are declared). The era is DERIVED from the
    * run's own manifest; a caller never chooses it.
    */
  def repairEra(runManifest: ujson.Value): Either[String, Boolean] =
    val declared = runManifest("outputSchemaVersions").arr.toVector.map(_.str).toSet
    val wanted = StructureSchemaVersions :+ ConsumerHandoffSchemaVersion
    val present = wanted.filter(declared)
    if present.size == wanted.size then Right(true)
    else if present.isEmpty then Right(false)
    else Left(s"run manifest declares only ${present.mkString(", ")} of ${wanted.mkString(", ")}")

  /** Tables exported only by a run with `--er-link-run` (SPEC-P6-UPSTREAM-LINKS section 3). They
    * are NOT in [[Codecs]], so the table-set checks of a run without the option stay unchanged.
    */
  val UpstreamEntries: Map[String, CodecEntry] = Map(
    "authorship_affiliation" -> entry[AuthorshipAffiliation]
  )

  /** Every table a logical-row comparison can decode ([[CompareLogicalRows]]): the 34 pre-repair
    * tables, the three repair-01 structure tables and the upstream table (38).
    */
  val ComparisonEntries: Map[String, CodecEntry] = Entries ++ UpstreamEntries

  /** The run-independent line of one row of `table` under `m`, or the rejection reason. */
  def canonicalLineWith(m: Map[String, LineFn], table: String, r: Row): Either[String, String] =
    m
      .get(table)
      .toRight(s"no record mapping for table $table")
      .flatMap(f => f(rowJson(r)))
      .flatMap(ScaleOracle.runIndependentLine)

  /** The run-independent line of one row of `table`, or the reason it is rejected. */
  def canonicalLine(table: String, r: Row): Either[String, String] =
    canonicalLineWith(Codecs, table, r)

  /** Streams every row of `table` to `f` as its run-independent line (fails on a rejected row). */
  def foreachLine(run: RunOutput, table: String)(f: String => Unit): Long =
    linesWith(Codecs, run, table)(f)

  /** [[foreachLine]] with an explicit table -> line function mapping `m`. */
  def linesWith(m: Map[String, LineFn], run: RunOutput, table: String)(f: String => Unit): Long =
    val df = run.table(table)
    val n = df.count()
    val parts = math.max(1L, (n + 499L) / 500L).toInt
    var seen = 0L
    df.repartition(parts).toLocalIterator().asScala.foreach { r =>
      canonicalLineWith(m, table, r) match
        case Right(line) => f(line); seen += 1
        case Left(e)     => throw IllegalStateException(s"$table: row rejected: $e")
    }
    if seen != n then throw IllegalStateException(s"$table: streamed $seen of $n rows")
    n

  /** (rows, line hash -> multiplicity) of a table. */
  def lineHashCounts(run: RunOutput, table: String): (Long, Map[String, Long]) =
    lineHashCountsWith(Codecs, run, table)

  /** [[lineHashCounts]] with an explicit table -> line function mapping `m`. */
  def lineHashCountsWith(
      m: Map[String, LineFn],
      run: RunOutput,
      table: String
  ): (Long, Map[String, Long]) =
    val counts = mutable.HashMap[String, Long]()
    val n = linesWith(m, run, table) { line =>
      val h = ScaleOracle.lineHash(line)
      counts(h) = counts.getOrElse(h, 0L) + 1L
    }
    (n, counts.toMap)

  /** The sorted run-independent lines of a SMALL table (fixture-sized runs only). */
  def lines(run: RunOutput, table: String): Vector[String] =
    val acc = Vector.newBuilder[String]
    foreachLine(run, table)(acc += _)
    acc.result().sorted(using ScaleOracle.CodePointOrdering)

  // ---------------------------------------------------------------- files

  def runRoot(run: RunOutput): Path = run.out.resolve(s"run_id=${run.runId}")

  private def hidden(rel: String): Boolean =
    rel.split('/').exists(s => s.startsWith(".") || s.startsWith("_"))

  /** Regular, non-hidden files below `root`, as '/'-separated relative paths. */
  def filesBelow(root: Path): Vector[String] =
    if !Files.isDirectory(root) then Vector.empty
    else
      val walk = Files.walk(root)
      try
        walk
          .iterator()
          .asScala
          .filter(p => Files.isRegularFile(p))
          .map(p => root.relativize(p).iterator().asScala.map(_.toString).mkString("/"))
          .filterNot(hidden)
          .toVector
          .sorted
      finally walk.close()

  def sha256Of(p: Path): String = ScaleOracle.sha256Hex(Files.readAllBytes(p))

  private val EtagLike = """"?[0-9a-fA-F]{32}(-[0-9]+)?"?""".r
  private val Quoted = """".*"""".r

  /** Every string inside a JSON value. */
  def strings(v: ujson.Value): Vector[String] = v match
    case ujson.Str(s) => Vector(s)
    case ujson.Arr(a) => a.toVector.flatMap(strings)
    case ujson.Obj(o) => o.values.toVector.flatMap(strings)
    case _            => Vector.empty

  def etagShaped(s: String): Boolean = EtagLike.matches(s) || Quoted.matches(s)

  final case class ChecksumRow(
      sideFile: String,
      path: String,
      table: String,
      partition: Vector[(String, String)],
      rowCount: Long,
      sizeBytes: Long,
      sha256: String,
      json: ujson.Obj
  )

  // ---------------------------------------------------------------- checksum side files (4.4.1)

  private val SafeName = """[A-Za-z0-9][A-Za-z0-9._-]{0,254}""".r

  /** The relative-path rule of SPEC 4.1 / 4.2, implemented here from the text: non-empty, at most
    * 1024 characters, no leading `/`, no empty, `.` or `..` segment, no control character, no
    * unpaired surrogate.
    */
  def relativePathError(path: String): Option[String] =
    def unpairedSurrogate: Boolean =
      var i = 0
      var bad = false
      while !bad && i < path.length do
        val c = path.charAt(i)
        if Character.isHighSurrogate(c) then
          if i + 1 < path.length && Character.isLowSurrogate(path.charAt(i + 1)) then i += 2
          else bad = true
        else if Character.isLowSurrogate(c) then bad = true
        else i += 1
      bad
    if path.isEmpty then Some("empty path")
    else if path.length > 1024 then Some("longer than 1024 characters")
    else if path.startsWith("/") then Some("absolute path")
    else if path.split("/", -1).exists(s => s.isEmpty || s == "." || s == "..") then
      Some("empty, '.' or '..' segment")
    else if path.exists(c => Character.isISOControl(c)) then Some("control character")
    else if unpairedSurrogate then Some("unpaired surrogate")
    else None

  /** SPEC 4.4.1 checksum side-file name grammar, implemented here from the text (core's
    * `checksumFileNameError` is NOT called): a valid relative path, `_checksums/` (exact case)
    * followed by ONE segment matching `[A-Za-z0-9][A-Za-z0-9._-]{0,254}`. No extension is required.
    */
  def checksumNameError(path: String): Option[String] =
    val prefix = "_checksums/"
    relativePathError(path).orElse {
      if !path.startsWith(prefix) then Some("not directly under _checksums/")
      else
        val name = path.substring(prefix.length)
        if SafeName.matches(name) then None else Some(s"unsafe checksum file name '$name'")
    }

  /** `checksumFiles[*].path` of the manifest in `out`, verbatim, in manifest order. */
  def listedChecksumFiles(out: Path): Vector[String] =
    val m = ujson.read(Files.readString(out.resolve("export-manifest.json"), UTF_8))
    m("checksumFiles").arr.toVector.map(_("path").str)

  /** EVERY regular file under `<root>/_checksums` (any depth, hidden ones included), as
    * `_checksums/<relative path>`.
    */
  def checksumDirFiles(root: Path): Vector[String] =
    val dir = root.resolve("_checksums")
    if !Files.isDirectory(dir) then Vector.empty
    else
      val walk = Files.walk(dir)
      try
        walk
          .iterator()
          .asScala
          .filter(p => Files.isRegularFile(p))
          .map(p => "_checksums/" + dir.relativize(p).iterator().asScala.mkString("/"))
          .toVector
          .sorted
      finally walk.close()

  /** SPEC 4.4.1 listing rule: every listed file is present; every other present file under
    * `_checksums/` whose first segment below `_checksums/` does not start with `.` or `_` is
    * unlisted; a path listed twice is reported.
    */
  def listingProblems(listed: Seq[String], present: Seq[String]): Vector[String] =
    def hiddenEntry(p: String): Boolean =
      val first = p.stripPrefix("_checksums/").takeWhile(_ != '/')
      first.startsWith(".") || first.startsWith("_")
    val p = Vector.newBuilder[String]
    listed.groupBy(identity).filter(_._2.size > 1).keys.toVector.sorted.foreach { l =>
      p += s"$l: listed twice"
    }
    val presentSet = present.toSet
    listed.distinct.filterNot(presentSet).foreach(l => p += s"$l: listed but missing")
    val listedSet = listed.toSet
    present.filterNot(hiddenEntry).filterNot(listedSet).sorted.foreach { f =>
      p += s"$f: present under _checksums but unlisted"
    }
    p.result()

  /** Every line of the checksum side dataset: exactly the files listed in the manifest
    * (`checksumFiles[*].path`, never a directory read or extension filter); a listed path that is
    * unsafe or missing contributes nothing here (fileProblems reports it).
    */
  def checksumRows(run: RunOutput): Vector[ChecksumRow] =
    val root = runRoot(run)
    listedChecksumFiles(run.out).distinct.filter(checksumNameError(_).isEmpty).flatMap { rel =>
      val f = root.resolve(rel)
      if !Files.isRegularFile(f) then Vector.empty
      else
        Files.readString(f, UTF_8).linesIterator.filter(_.nonEmpty).toVector.map { line =>
          val o = ujson.read(line).obj
          ChecksumRow(
            rel,
            o("path").str,
            o("tableName").str,
            o("partitionValues").arr.toVector.map(p => p("key").str -> p("value").str),
            o("rowCount").num.toLong,
            o("sizeBytes").num.toLong,
            o("sha256").str,
            ujson.Obj.from(o.toSeq)
          )
        }
    }

  /** Rows per data file of one table, recounted from the Parquet files (relative path -> rows). */
  private def rowsPerFile(run: RunOutput, table: String, rels: Vector[String]): Map[String, Long] =
    val dir = run.tableDir(table)
    if rels.isEmpty || !Files.isDirectory(Path.of(dir)) then Map.empty
    else
      val counted = run.spark.read
        .schema(scholarchain.spark.output.Tables.byName(table).struct)
        .parquet(dir)
        .groupBy(col("_metadata.file_path").as("f"))
        .count()
        .collect()
        .toVector
        .map(r => r.getString(0) -> r.getLong(1))
      counted.map { (f, n) =>
        val raw = f.stripPrefix("file:").replaceAll("^/+", "/")
        val decoded = Try(Path.of(URI.create(f)).toString).getOrElse(raw)
        val rel = rels.find(r => raw.endsWith("/" + r) || decoded.endsWith("/" + r))
        rel.getOrElse(throw IllegalStateException(s"$table: file $f is not in the checksums")) -> n
      }.toMap

  /** Every problem of the written file evidence and manifest v2 of `run` (empty = verified). */
  def fileProblems(run: RunOutput): Vector[String] =
    val p = Vector.newBuilder[String]
    val root = runRoot(run)
    val manifestText = Files.readString(run.out.resolve("export-manifest.json"), UTF_8)
    Wire.decode[ExportManifestV2](manifestText).swap.toOption.foreach(e => p += s"manifest: $e")
    val m = ujson.read(manifestText)
    if m("schemaVersion").str != "export-manifest-v2" then p += "manifest schemaVersion"
    if m("runId").str != run.runId then p += "manifest runId"
    val rows = checksumRows(run)
    // the checksum rows: grammar, provenance, no ETag, file bytes on disk
    rows.foreach { c =>
      val o = c.json
      if !ScaleOracle.isHex64(c.sha256) then p += s"${c.path}: sha256 not hex64"
      if o("algorithm").str != "SHA256_FILE_BYTES" then p += s"${c.path}: algorithm"
      if o("computedBy").str != "EXECUTOR_STREAM" then p += s"${c.path}: computedBy"
      if o.value.contains("nativeCrossCheck") then p += s"${c.path}: unexpected native value"
      if o("provenance")("step").str != "spark.export.checksums" then p += s"${c.path}: step"
      if o("provenance")("runId").str != run.runId then p += s"${c.path}: runId"
      if o("schemaVersion").str != "file-checksum-v1" then p += s"${c.path}: schemaVersion"
      strings(o).filter(etagShaped).foreach(s => p += s"${c.path}: ETag-shaped value $s")
      Wire.decode[FileChecksum](ujson.write(o)).swap.toOption.foreach { e =>
        p += s"${c.path}: codec $e"
      }
      if c.path.startsWith("/") || c.path.split('/').exists(s => s.isEmpty || s == "..") then
        p += s"${c.path}: not a clean relative path"
      val file = root.resolve(c.path)
      if !Files.isRegularFile(file) then p += s"${c.path}: missing on disk"
      else
        if Files.size(file) != c.sizeBytes then p += s"${c.path}: size"
        if sha256Of(file) != c.sha256 then p += s"${c.path}: sha256 differs from the bytes"
    }
    // completeness both ways (no duplicate entry; every data file listed)
    val listed = rows.map(_.path)
    if listed.distinct.size != listed.size then p += "a data file is listed twice"
    val onDisk = filesBelow(root)
    (onDisk.toSet -- listed).foreach(f => p += s"$f: data file without a checksum row")
    (listed.toSet -- onDisk).foreach(f => p += s"$f: checksum row without a data file")
    // rows per file
    rows.groupBy(_.table).foreach { (t, cs) =>
      val counted = rowsPerFile(run, t, cs.map(_.path))
      cs.foreach { c =>
        val n = counted.getOrElse(c.path, 0L)
        if n != c.rowCount then p += s"${c.path}: ${c.rowCount} rows recorded, $n in the file"
      }
    }
    // checksum side files (SPEC 4.4.1): exactly the listed paths, each name checked by this
    // file's own grammar; the listing equals the non-hidden files under _checksums/
    val refs = m("checksumFiles").arr.toVector
    refs.flatMap(strings).filter(etagShaped).foreach(s => p += s"checksumFiles: ETag-shaped $s")
    val listedPaths = refs.map(_("path").str)
    listedPaths.foreach(l => checksumNameError(l).foreach(e => p += s"checksumFiles: $l: $e"))
    listingProblems(listedPaths, checksumDirFiles(root)).foreach(p += _)
    refs.foreach { r =>
      val f = root.resolve(r("path").str)
      if checksumNameError(r("path").str).isEmpty && Files.isRegularFile(f) then
        if Files.size(f) != r("sizeBytes").num.toLong then p += s"${r("path").str}: size"
        if sha256Of(f) != r("sha256").str then p += s"${r("path").str}: sha256"
        val entries = Files.readString(f, UTF_8).linesIterator.count(_.nonEmpty).toLong
        if entries != r("entryCount").num.toLong then p += s"${r("path").str}: entryCount"
    }
    if m("checksumEntryCount").num.toLong != rows.size.toLong then p += "checksumEntryCount"
    // per table and partition: counts and file-set digests recomputed here
    def entries(cs: Seq[ChecksumRow]) =
      cs.map(c => ScaleOracle.FileEntry(c.path, c.sizeBytes, c.sha256))
    val tables = m("tables").arr.toVector
    val byTable = rows.groupBy(_.table)
    (byTable.keySet -- tables.map(_("tableName").str)).foreach(t => p += s"$t: not in manifest")
    tables.foreach { t =>
      val name = t("tableName").str
      val cs = byTable.getOrElse(name, Vector.empty)
      if t("fileCount").num.toLong != cs.size.toLong then p += s"$name: fileCount"
      if t("rowCount").num.toLong != cs.map(_.rowCount).sum then p += s"$name: rowCount"
      if t("fileSetDigest").str != ScaleOracle.fileSet(entries(cs)) then p += s"$name: fileSet"
      if t("logicalContentDigestVersion").str != "logical-content-v2" then p += s"$name: version"
      val parts = t("partitions").arr.toVector.map { q =>
        q("values").arr.toVector.map(v => v("key").str -> v("value").str) -> q
      }
      val groups = cs.groupBy(_.partition)
      (groups.keySet -- parts.map(_._1)).foreach(g => p += s"$name: partition $g not in manifest")
      parts.foreach { (values, q) =>
        val g = groups.getOrElse(values, Vector.empty)
        if q("fileCount").num.toLong != g.size.toLong then p += s"$name $values: fileCount"
        if q("rowCount").num.toLong != g.map(_.rowCount).sum then p += s"$name $values: rowCount"
        if q("fileSetDigest").str != ScaleOracle.fileSet(entries(g)) then
          p += s"$name $values: fileSetDigest"
      }
    }
    p.result()

  /** Every problem of the logical-content-v2 digests (manifest and run summary) of `run`; the
    * digests are recomputed here from the rows. Returns (problems, table -> (rows, digest)).
    *
    *   - Default (a repair-01 run): the manifest must hold EXACTLY the 37 tables of [[Codecs]], the
    *     34 pre-repair tables first in [[PreRepairTableOrder]], then [[StructureTableOrder]], and
    *     the run manifest must declare the repair-01 versions ([[repairEra]] = true).
    *   - `withUpstream` (a run with `--er-link-run`, decided by the caller from the run manifest):
    *     additionally exactly [[UpstreamEntries]] (authorship_affiliation), after the others.
    *   - `historicalPreRepair` (ONLY for preserved pre-repair outputs, for example the opt-in
    *     real-sample suite reading an M15-era run): exactly the 34 pre-repair tables (plus
    *     upstream), and the run's own manifest must declare NONE of the repair-01 versions
    *     ([[repairEra]] = false); a repair-01 run can therefore never be verified against the
    *     34-table set.
    *
    * Every listed table is recomputed, decoded with its core codec.
    */
  def logicalProblems(
      run: RunOutput,
      withUpstream: Boolean = false,
      historicalPreRepair: Boolean = false
  ): (Vector[String], Map[String, (Long, String)]) =
    val p = Vector.newBuilder[String]
    val m = ujson.read(Files.readString(run.out.resolve("export-manifest.json"), UTF_8))
    val tables = m("tables").arr.toVector
    val names = tables.map(_("tableName").str)
    val base: Map[String, LineFn] = if historicalPreRepair then PreRepairCodecs else Codecs
    val upstream: Map[String, LineFn] =
      if withUpstream then UpstreamEntries.map((t, e) => t -> e.line) else Map.empty
    val codecs: Map[String, LineFn] = base ++ upstream
    if names.toSet != codecs.keySet then
      val mapped = codecs.keySet.toVector.sorted
      p += s"manifest tables ${names.sorted} != the ${codecs.size} mapped tables $mapped"
    repairEra(run.runManifest) match
      case Left(e)       => p += e
      case Right(repair) =>
        if repair == historicalPreRepair then
          p += s"run manifest declares the repair-01 versions: $repair, but historicalPreRepair " +
            s"is $historicalPreRepair"
    if !historicalPreRepair then
      val order = PreRepairTableOrder ++ StructureTableOrder
      if names.take(order.size) != order then
        p += s"manifest table order ${names.take(order.size)} != $order"
    val summary = run.summary("tables").arr.toVector.map(t => t("table").str -> t).toMap
    val recomputed = tables.map { t =>
      val name = t("tableName").str
      val (n, counts) = lineHashCountsWith(codecs, run, name)
      val digest = ScaleOracle.logicalContentV2FromHashCounts(counts)
      if t("logicalContentDigest").str != digest then p += s"$name: manifest digest differs"
      if t("rowCount").num.toLong != n then p += s"$name: manifest rowCount $n"
      summary.get(name) match
        case None    => p += s"$name: missing from the run summary"
        case Some(s) =>
          if s("logicalContentDigest").str != digest then p += s"$name: summary digest"
          if s("logicalContentDigestVersion").str != "logical-content-v2" then
            p += s"$name: summary digest version"
      name -> (n, digest)
    }
    (p.result(), recomputed.toMap)

  /** Every problem of the run manifest's input labels (file-set-sha256-v1 recomputed here). */
  def inputProblems(run: RunOutput): Vector[String] =
    val p = Vector.newBuilder[String]
    val inputs = run.runManifest("inputs").arr.toVector
    if inputs.isEmpty then p += "no dataset input recorded"
    inputs.foreach { i =>
      val label = i("checksum").str
      val dir = Path.of(i("uri").str.stripPrefix("file:"))
      if !label.startsWith("file-set-sha256-v1:") then p += s"$dir: label $label"
      val files = filesBelow(dir)
      val expected = ScaleOracle.fileSet(files.map { f =>
        val path = dir.resolve(f)
        ScaleOracle.FileEntry(f, Files.size(path), sha256Of(path))
      })
      if label != expected then p += s"$dir: $label != recomputed $expected"
    }
    p.result()
