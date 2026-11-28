package scholarchain.spark.output

import scala.collection.mutable

import org.apache.hadoop.fs.Path
import org.apache.spark.sql.{Column, DataFrame, Row, SparkSession}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.{LongType, MapType, StringType, StructField}
import org.apache.spark.sql.types.StructType
import org.apache.spark.storage.StorageLevel

import scholarchain.core.enums.*
import scholarchain.core.id.FileSetSha256
import scholarchain.core.model.*
import scholarchain.spark.{AnalysisContext, Prov, Steps}
import scholarchain.spark.jobs.{Common, Integrity}
import scholarchain.spark.metrics.RunMetrics
import scholarchain.spark.schema.SparkSchemas

/** Job 11: validated Parquet export plus the descriptive export-manifest-v2 (D9; SPEC-P6-SCALE-V2
  * section 4).
  *
  * Layout (relative to the output directory):
  * {{{
  * _manifest/run-manifest.json               RunManifest (written before any output)
  * _manifest/input-files.sha256              read-back SHA-256 of every input file and parent manifest
  * run_id=<runId>/<table>/part-<NNNNN>-<uuid>-c<NNN>.zstd.parquet     unwindowed tables
  * run_id=<runId>/<table>/windowPartition=<escaped windowKey>/part-<NNNNN>-<uuid>.c<NNN>.zstd.parquet
  *                                           windowed tables (windowPartition is NOT in the files)
  * run_id=<runId>/_checksums/<name>          file-checksum-v1 JSON Lines, one line per data file;
  *                                           <name> = the writer's own name (Spark text writer:
  *                                           part-<NNNNN>-<uuid>-c000.txt), no rename, listed
  *                                           verbatim in checksumFiles (core SPEC 4.4.1)
  * export-manifest.json                      ExportManifestV2 (written after the tables)
  * _manifest/path-pairs.txt                  the configured path pairs (repair-01 minor 6)
  * consumer-handoff/<consumer>.json          consumer-handoff-manifest-v1 (repair-01 job 11; only
  *                                           when the gate passed; [[ConsumerHandoff]])
  * run-summary.json                          gate summary (module-local, not a core contract)
  * _metrics/run-metrics.json                 measurements (module-local, not a core contract)
  * }}}
  * `windowKey` stays a column inside every file; the directories use `windowPartition`, a path-only
  * duplicate of it (Spark escapes `:` as `%3A`; the manifest lists the unescaped value and the
  * extra column). Parquet compression: `zstd` (a codec choice, NOT a remediation of any open
  * advisory).
  *
  * File sizing ([[write]]): with `--rows-per-file R`, a rows-based layout (file bucket = content
  * hash): per window w (or per unwindowed table) files_w = ceil(rows_w / R); rows are
  * hash-partitioned by (window, pmod(xxhash64(row content without provenance and maps), files_w))
  * into sum(files_w) partitions, sorted within each partition by (window, bucket, content), and
  * written with `maxRecordsPerFile = R`, so every file holds at most R rows. R >= rows of every
  * window gives one file per window (today's case). Without `--rows-per-file` the documented
  * DEFAULT is the legacy layout: windowed tables repartitioned by windowKey (one file per window),
  * unwindowed tables in one file.
  *
  * Reproducibility (review round 4, finding 5): the LOGICAL content of a table (its accepted rows,
  * logical-content-v2) is independent of the layout and of reruns. File BYTES are not claimed to be
  * reproducible across reruns: the layout hash and the within-file sort key exclude provenance
  * (run-dependent) and map columns, so rows equal in every content column but differing there may
  * land in another order, and Parquet bytes may differ for other writer reasons; file names carry
  * Spark's job UUID. Per-file SHA-256 values, file-set digests and `_checksums` are therefore
  * per-run EVIDENCE of the bytes this run wrote (read back), not a cross-run identity; compare runs
  * by logical-content-v2 digests.
  *
  * Every table is first validated row by row with its core codec ([[Validation.check]]): rejected
  * rows become one `export.rows-rejected` (METRIC_INVARIANT_VIOLATED, scope = the table) violation
  * per table and fail the gate; the logical-content-v2 digest covers accepted rows. The integrity
  * table is the union of every producer AGGREGATED by its complete key ([[Integrity.aggregate]]),
  * with a distributed uniqueness assertion. File evidence is the executor read-back SHA-256 of
  * every file ([[Checksums]]): the manifest carries per-table and per-partition file counts, row
  * sums and file-set-sha256-v1 digests; the per-file list is the `_checksums` side dataset, which
  * is read back and cross-checked against the manifest before the manifest is returned.
  */
object Export:
  /** `violationsByCode`: one entry per integrity violation code with at least one written row
    * (rows, and occurrences = sum of `count`), ascending by code wire name; `violationsByCause` the
    * same per (code, cause), ascending by (code, cause). Computed by one groupBy(code, cause)
    * aggregate over the written integrity table; the driver receives at most one row per cause.
    */
  final case class Result(
      checks: Map[String, TableCheck],
      tables: Vector[ExportTableV2],
      integrityRows: Long,
      manifest: ExportManifestV2,
      violationsByCode: Vector[ViolationCodeCount],
      violationsByCause: Vector[ViolationCauseCount] = Vector.empty
  )

  /** Per (code, cause) summary of integrity violations, ascending by (code, cause) (plain string
    * order). Null values (rejected rows) are listed under the name `null`.
    */
  def causeSummary(violations: DataFrame): Vector[ViolationCauseCount] =
    val rows = violations
      .groupBy(col("code"), col("cause"))
      .agg(count(lit(1)).as("rows"), coalesce(sum(col("count")), lit(0L)).as("occurrences"))
      .collect()
    RunMetrics.collected("export.causeSummary", rows.length.toLong)
    rows.toVector
      .map(r =>
        ViolationCauseCount(
          if r.isNullAt(0) then "null" else r.getString(0),
          if r.isNullAt(1) then "null" else r.getString(1),
          r.getLong(2),
          r.getLong(3)
        )
      )
      .filter(_.rows > 0)
      .sortBy(c => (c.code, c.cause))(using Ordering.Tuple2(Ordering.String, Ordering.String))

  /** Per-code summary of integrity violations, ascending by code (plain string order); the sums of
    * [[causeSummary]] per code.
    */
  def violationSummary(violations: DataFrame): Vector[ViolationCodeCount] =
    byCode(causeSummary(violations))

  def byCode(causes: Vector[ViolationCauseCount]): Vector[ViolationCodeCount] =
    causes
      .groupBy(_.code)
      .toVector
      .map((code, cs) => ViolationCodeCount(code, cs.map(_.rows).sum, cs.map(_.occurrences).sum))
      .sortBy(_.code)(using Ordering.String)

  val Layout: String =
    "run_id=<runId>/<table>/[windowPartition=<escaped windowKey>/]part-*.zstd.parquet " +
      "(part-<NNNNN>-<uuid>-c<NNN>.zstd.parquet unwindowed, " +
      "part-<NNNNN>-<uuid>.c<NNN>.zstd.parquet windowed); windowKey is stored inside every " +
      "file; windowPartition is a path-only duplicate of windowKey used for the directories and " +
      "is NOT inside the files (Spark escapes ':' as %3A); with spark.rowsPerFile R every file " +
      "holds at most R rows (files per window = ceil(rows/R) hash buckets, maxRecordsPerFile R); " +
      "without it one file per window (windowed) or per table (unwindowed); " +
      "run_id=<runId>/_checksums/<name> holds one file-checksum-v1 JSON Lines record per data " +
      "file; <name> is the writer's own file name (Spark text writer: " +
      "part-<NNNNN>-<uuid>-c000.txt; no rename), recorded verbatim in checksumFiles"

  /** The community element of [[Conventions]] (index 4) for label-propagation-v1 runs; the bytes
    * are the pre-v2 literal. Declared BEFORE [[Conventions]] (object initialisation order).
    */
  val CommunityV1Convention: String =
    "community, community_membership, cross_community_edge and bridge_measure rows of a window " +
      "whose community status is CYCLE_DETECTED or CAP_REACHED are DIAGNOSTICS of an unconverged " +
      "label propagation, never accepted communities; only CONVERGED rows are accepted results; " +
      "each such window has exactly one communities.unconverged (COMMUNITY_UNCONVERGED) " +
      "violation and the run's gate failed; CONVERGED means a stable fixed point of " +
      "label-propagation-v1, not an optimal or unique partition"

  /** The community element for label-propagation-v2 runs: the conventions string of core
    * SPEC-P6-LPA-V2 section 9, verbatim. It REPLACES [[CommunityV1Convention]] at the same position
    * ([[conventionsFor]]); nothing is appended. Declared BEFORE [[Conventions]].
    */
  val CommunityV2Convention: String =
    "community, community_membership, cross_community_edge and bridge_measure rows of a window " +
      "whose community status is CAP_REACHED are DIAGNOSTICS of an unconverged label " +
      "propagation, never accepted communities; only CONVERGED rows are accepted results; each " +
      "such window has exactly one communities.unconverged (COMMUNITY_UNCONVERGED) violation and " +
      "the run's gate failed; a label-propagation-v2 window never has status CYCLE_DETECTED " +
      "(that would be an invariant failure that fails the run before export); communities use " +
      "label-propagation-v2 (core SPEC-P6-LPA-V2; run manifest spark.community.algorithm; " +
      "community.algorithmVersion): ID-priority filtered synchronous rounds with the same-target " +
      "exemption, one iteration per round; CONVERGED means a round in which no node wanted to " +
      "move, a stable fixed point of label-propagation-v2 and, in exact arithmetic, of the " +
      "label-propagation-v1 update rule; not an optimal or unique partition; scores are compared " +
      "exactly (integer neighbour weights; selfWeight at the exact binary64 value recorded as " +
      "spark.community.selfWeight, never rounded or truncated); these fixed points equal those " +
      "of label-propagation-v1 floating-point scoring whenever every label-propagation-v1 Double " +
      "score sum is exact, which holds if selfWeight = m*2^-k with integers m, k >= 0 and " +
      "(W + selfWeight)*2^k <= 2^53, W the window's total edge weight (SPEC-P6-LPA-V2 exactness " +
      "condition); otherwise they can differ; label-propagation-v2 community IDs differ from " +
      "label-propagation-v1 community IDs"

  /** Index of the community element in [[Conventions]]. */
  val CommunityConventionIndex: Int = 4

  val Conventions: Vector[String] = Vector(
    "COAUTHORED_WITH is undirected: stored once per (pair, window) with researcherA < " +
      "researcherB in code-point order; the A -> B direction has no meaning",
    "coauthored_with.edgeId = CoauthorEdgeId.of(pair, window, policyVersion); supportRef = " +
      "coauthor-edge-support:<edgeId>, the rows of coauthor_edge_support with that edgeId",
    "an undefined value is null plus a status column (never NaN): participationCoefficient with " +
      "participationStatus, coreness with status, path statistics with method",
    "graphCompleteness, status and method columns qualify every graph value; UNCONVERGED, " +
      "INCOMPLETE_EXPANSION_CAP and SAMPLED_SOURCES values are not exact",
    CommunityV1Convention,
    "unresolved author mentions are observed authorship, never verified persons",
    "affiliated_with edges are ORCID-asserted employment affiliations, not affiliations at " +
      "publication time",
    "logicalContentDigest is logical-content-v2 (logicalContentDigestVersion): a bucketed " +
      "multiset digest (B = 4096) of the run-independent canonical lines of the accepted rows; " +
      "independent of order and partitioning, duplicate-sensitive; it says nothing about Parquet " +
      "bytes, correctness, completeness or single-row membership, and is never compared with a " +
      "logical-content-v1 digest (compare v1 and v2 outputs by logical rows)",
    "file evidence: sha256 in file-checksum-v1 (JSON Lines side files directly under " +
      "run_id=<runId>/_checksums/, named as the writer produced them and listed verbatim in " +
      "checksumFiles; consumers read exactly the listed paths) is the " +
      "SHA-256 of exactly the file bytes read back from storage by an executor after writing " +
      "(EXECUTOR_STREAM); never an ETag or a FileSystem checksum; fileSetDigest " +
      "(file-set-sha256-v1) commits to the exact set of (path, size, sha256) of a partition or " +
      "table, not to completeness or correctness",
    "graph integrity violations are graph-integrity-violation-v2: the key (code, cause, " +
      "windowKey, scope, subjectId) is unique per run; identical keys are aggregated (count " +
      "summed, smallest detail); distinct causes are never merged",
    "type hints are absent; consumer formats are NOT_CONVERTED and UNVERIFIED (Phase 7 work)",
    "windowKey is a column inside every file of a windowed table; consumers use that in-file " +
      "windowKey. The partition directories use windowPartition, a path-only duplicate of " +
      "windowKey that is NOT inside the files (the only path-only column); Phase 7 conversion " +
      "drops windowPartition",
    "DEVIATION from storage guidance (scalar edge properties): coauthored_with carries " +
      "representativeWorkIds, a bounded array of at most representativeWorkLimit (K) work IDs " +
      "(the full list is coauthor_edge_support); Phase 7 conversion MUST flatten or drop it for " +
      "Neptune and DynamoDB consumers",
    "affiliated_with and has_topic are graph-edge-v2: edgeId = GraphEdgeIdV2 of (edgeType, " +
      "fromId, toId, policyVersion, window or '-'), independent of evidence; evidenceCount is " +
      "the full number of distinct evidence IDs; representativeEvidenceIds holds exactly the " +
      "min(representativeLimit, evidenceCount) code-point-smallest of them (bounded, labelled; " +
      "representativeLimit 1..32, default 8); EVERY evidence ID is a row of the " +
      "graph-edge-evidence-v1 side table (affiliated_with_evidence, has_topic_evidence) " +
      "referenced by evidenceRef = graph-edge-evidence:<edgeId>; evidenceSetDigest is " +
      "graph-edge-evidence-set-v1 over that set; properties is a fixed-key MAP<STRING,STRING> " +
      "(affiliated_with {assertionBasis, temporalScope, label}, has_topic {assignmentSource}) " +
      "that Phase 7 conversion MUST flatten for Neptune and DynamoDB consumers",
    "venue.name is observed DBLP venue text (code-point minimum over the stream's works); a " +
      "conf/<x> stream may include co-located events under one venue ID"
  )

  /** The conventions of a run with community parameters `p` (before the `--er-link-run` append):
    * label-propagation-v1 (algorithm None) keeps exactly [[Conventions]]; label-propagation-v2
    * replaces the community element (index [[CommunityConventionIndex]]) by
    * [[CommunityV2Convention]], same length, every other element unchanged.
    */
  def conventionsFor(p: LabelPropagationParameters): Vector[String] =
    p.effectiveAlgorithm match
      case LabelPropagationAlgorithm.V1 => Conventions
      case LabelPropagationAlgorithm.V2 =>
        require(
          Conventions(CommunityConventionIndex) == CommunityV1Convention,
          "Export.Conventions: the community element is not at its index"
        )
        Conventions.updated(CommunityConventionIndex, CommunityV2Convention)

  /** Added to the conventions only by a run with `--er-link-run` (a run without it keeps exactly
    * [[conventionsFor]] of the run's community parameters).
    */
  val AuthorshipAffiliationConvention: String =
    "authorship_affiliation (authorship-affiliation-v1) is per-publication evidence of what an " +
      "OpenAlex or Crossref authorship lists, reached only through a work-link-v1 row whose " +
      "cluster status is ACCEPTED; it is NOT an ORCID employment, NOT an AFFILIATED_WITH edge " +
      "and implies no current employment; MATCHED_BY_IDENTIFIER targets come from institution " +
      "identifiers only (institution:ror:<ROR>, or institution:openalex:<I ID> when no ROR is " +
      "known) and need not have an institution node; UNMATCHED_RAW_STRING_ONLY rows carry the " +
      "raw string as given and are never name-matched; researcher fields are present only " +
      "through a source-ref-membership-v1 row"

  /** `%XX` unescaping of a Spark partition directory value. A `%` is decoded only when two hex
    * digits follow it inside the string (`i + 3 <= length`, so a trailing `%XX` is decoded); a
    * truncated (`%3` at the end) or non-hex (`%zz`) sequence is kept literally, never an error.
    */
  def unescape(s: String): String =
    def hex(c: Char) = Character.digit(c, 16) >= 0
    val b = StringBuilder()
    var i = 0
    while i < s.length do
      if s.charAt(i) == '%' && i + 3 <= s.length && hex(s.charAt(i + 1)) && hex(s.charAt(i + 2))
      then
        b += Integer.parseInt(s.substring(i + 1, i + 3), 16).toChar
        i += 3
      else
        b += s.charAt(i)
        i += 1
    b.result()

  /** Columns that enter the layout hash and the within-file order: every column except provenance
    * (run-dependent) and map columns (not hashable). Because these are excluded, rows that tie on
    * every content column are not totally ordered, so file bytes (and per-file SHA-256s) need not
    * repeat across reruns; logical content is unaffected (see the object doc).
    */
  def contentColumns(df: DataFrame): Vector[Column] =
    df.schema.fields.toVector
      .filterNot(f => f.name == "provenance" || f.dataType.isInstanceOf[MapType])
      .map(f => col(f.name))

  /** Number of files of a group of `rows` rows with R rows per file (at least 1). */
  def filesFor(rows: Long, r: Long): Long = math.max(1L, (rows + r - 1) / r)

  /** Writes one table (see the object doc for the layout). `rows` = the table's row count. */
  def write(df: DataFrame, spec: TableSpec, tableDir: String, rowsPerFile: Option[Long]): Unit =
    val writer = rowsPerFile match
      case None =>
        if spec.windowed then
          df.withColumn(Tables.PartitionColumn, col(Tables.WindowColumn))
            .repartition(col(Tables.PartitionColumn))
            .write
            .partitionBy(Tables.PartitionColumn)
        else df.repartition(1).write
      case Some(r) =>
        val content = contentColumns(df)
        val hash = xxhash64(content*)
        if spec.windowed then
          val counts = df.groupBy(Tables.WindowColumn).count().collect()
          RunMetrics.collected("export.rowsPerWindow", counts.length.toLong)
          val files = counts.toVector.map(c => (c.getString(0), filesFor(c.getLong(1), r)))
          val filesFrame = SparkSchemas.rowsToFrame(
            df.sparkSession,
            files.map((w, n) => Row(w, n)),
            StructType(
              Seq(StructField("__window", StringType), StructField("__files", LongType))
            )
          )
          val total = math.max(1L, files.map(_._2).sum).toInt
          df.join(broadcast(filesFrame), col(Tables.WindowColumn) === col("__window"))
            .withColumn("__bucket", pmod(hash, col("__files")))
            .withColumn(Tables.PartitionColumn, col(Tables.WindowColumn))
            .repartition(total, col(Tables.PartitionColumn), col("__bucket"))
            .sortWithinPartitions((col(Tables.PartitionColumn) +: col("__bucket") +: content)*)
            .drop("__bucket", "__files", "__window")
            .write
            .partitionBy(Tables.PartitionColumn)
            .option("maxRecordsPerFile", r)
        else
          val rows = df.count()
          val files = filesFor(rows, r)
          df.withColumn("__bucket", pmod(hash, lit(files)))
            .repartition(files.toInt, col("__bucket"))
            .sortWithinPartitions((col("__bucket") +: content)*)
            .drop("__bucket")
            .write
            .option("maxRecordsPerFile", r)
    writer.mode("errorifexists").option("compression", "zstd").parquet(tableDir)

  /** Lists the Parquet files of a written table (driver: path, size, modification time only). */
  def listTable(
      spark: SparkSession,
      spec: TableSpec,
      runRoot: String,
      tableDir: String,
      windowKeys: Set[String],
      budget: ListingBudget
  ): Vector[ListedFile] =
    val root = Path(runRoot)
    val fs = root.getFileSystem(spark.sparkContext.hadoopConfiguration)
    Checksums.list(fs, Path(tableDir), _.endsWith(".parquet"), budget).map { (p, size, mtime) =>
      val partValue =
        if spec.windowed then
          val dir = p.getParent.getName
          val prefix = s"${Tables.PartitionColumn}="
          if !dir.startsWith(prefix) then throw IllegalStateException(s"unexpected layout $p")
          val v = unescape(dir.stripPrefix(prefix))
          if !windowKeys(v) then throw IllegalStateException(s"unknown window partition $v")
          v
        else ""
      ListedFile(
        fs.makeQualified(p).toString,
        Checksums.relative(fs, root, p),
        spec.name,
        partValue,
        size,
        mtime
      )
    }

  /** The listed files of a table with their executor-side row counts (one aggregation over
    * `_metadata`, keyed by (window value INSIDE the file, file name): a file holding another
    * window's rows would not match its directory and the row-count check fails). Lazy.
    */
  def withRowCounts(
      spark: SparkSession,
      spec: TableSpec,
      tableDir: String,
      listed: Vector[ListedFile]
  ): DataFrame =
    val files = Checksums.toHashFrame(spark, listed).drop("rowCount")
    if listed.isEmpty then files.withColumn("rowCount", lit(0L))
    else
      val part = if spec.windowed then col(s"`${Tables.WindowColumn}`") else lit("")
      val counts = spark.read
        .parquet(tableDir)
        .select(part.as("__p"), col("_metadata.file_name").as("__file"))
        .groupBy("__p", "__file")
        .agg(count(lit(1)).as("rowCount"))
      files
        .withColumn("__name", element_at(split(col("abs"), "/"), -1))
        .join(
          counts,
          col("partValue") === col("__p") && col("__name") === col("__file"),
          "left"
        )
        .select(
          col("abs"),
          col("rel"),
          col("table"),
          col("partValue"),
          coalesce(col("rowCount"), lit(0L)).as("rowCount"),
          col("size"),
          col("mtime")
        )

  def consumers(spec: TableSpec): Vector[IntendedConsumer] =
    spec.consumers.map(c =>
      IntendedConsumer(
        c,
        ConsumerFormatStatus.NOT_CONVERTED,
        ConsumerVerificationStatus.UNVERIFIED
      )
    )

  /** Validates, writes, checksums and describes every table; builds (does not write) the manifest
    * and returns it only after the read-back cross-check of the checksum side dataset. Every file
    * entry the driver retains is charged to `budget` (the run's [[ListingBudget]]; the entry point
    * passes the one its input listings already charged; there is no default, so a caller cannot
    * silently start a second budget; review round 6, finding 4). The exported tables are
    * [[Tables.forRun]]: the 37 of [[Tables.all]] (34 before repair-01), plus
    * `authorship_affiliation` when the run produced it (`--er-link-run`). The consumer handoff
    * descriptors (job 11, [[ConsumerHandoff]]) are written by the entry point after this method
    * returned (crossCheck passed) and only when the run's gate passed.
    */
  def run(
      spark: SparkSession,
      ctx: AnalysisContext,
      outDir: String,
      tables: Map[String, DataFrame],
      violations: DataFrame,
      stageCounts: Vector[StageCount],
      windowDefinitions: Vector[WindowDefinition],
      budget: ListingBudget
  ): Result =
    val runRoot = s"$outDir/run_id=${ctx.runId}"
    val windowKeys = ctx.params.windows.map(_.windowKey.value).toSet
    val specs = Tables.forRun(tables.contains)
    val main = specs.filterNot(t => t == Tables.IntegrityViolationT || t == Tables.StageCountT)
    val missing = main.map(_.name).filterNot(tables.contains)
    if missing.nonEmpty then throw IllegalStateException(s"tables not produced: $missing")

    val checks = mutable.LinkedHashMap[String, TableCheck]()
    val listings = mutable.LinkedHashMap[String, Vector[ListedFile]]()
    val fileFrames = mutable.ArrayBuffer[DataFrame]()
    var byCause = Vector.empty[ViolationCauseCount]
    def process(spec: TableSpec, df0: DataFrame): Unit =
      val df = SparkSchemas.conform(df0, spec.struct).persist(StorageLevel.MEMORY_AND_DISK)
      try
        val check = Validation.check(df, spec)
        if spec == Tables.IntegrityViolationT then
          Integrity.assertUniqueKeys(df)
          byCause = causeSummary(df)
        val dir = s"$runRoot/${spec.name}"
        write(df, spec, dir, ctx.rowsPerFile)
        val listed = listTable(spark, spec, runRoot, dir, windowKeys, budget)
        RunMetrics.files(spec.name, listed.map(_.size))
        listings(spec.name) = listed
        fileFrames += withRowCounts(spark, spec, dir, listed)
        checks(spec.name) = check
      finally df.unpersist()

    main.foreach(spec => process(spec, tables(spec.name)))
    val rejected = checks.values.toVector.filter(_.rejected > 0).map { c =>
      Common.violation(
        ctx,
        IntegrityCause.EXPORT_ROWS_REJECTED,
        None,
        Some(c.table),
        None,
        c.rejected,
        s"table ${c.table}: ${c.rejected} rows rejected by core validation: ${c.rejectSamples}"
      )
    }
    val rowCounts = checks.values.toVector.map { c =>
      Common.stageCount(
        ctx,
        Steps.Export,
        "rows" + c.table.split('_').map(_.capitalize).mkString,
        None,
        c.rows
      )
    }
    val allViolations = Integrity.aggregate(
      violations.unionByName(
        SparkSchemas.recordsToFrame(spark, rejected, Tables.IntegrityViolationT.schema)
      )
    )
    process(Tables.IntegrityViolationT, allViolations)
    process(
      Tables.StageCountT,
      SparkSchemas.recordsToFrame(spark, stageCounts ++ rowCounts, Tables.StageCountT.schema)
    )

    // file evidence: executor read-back SHA-256 of every data file, summaries per partition/table
    val fileCount = listings.values.map(_.size.toLong).sum
    val hashed = Checksums
      .hash(
        spark,
        ctx,
        Common.unionAll(fileFrames.toSeq, Checksums.toHashFrame(spark, Vector.empty)),
        fileCount,
        dataFiles = true,
        Tables.PartitionColumn
      )
      .persist(StorageLevel.MEMORY_AND_DISK)
    val (summary, sideListed) =
      try
        Checksums.failOnErrors(hashed, "export")
        val s = Checksums.summaries(hashed, "export")
        val dir = s"$runRoot/${ExportManifestV2.ChecksumDirectory.stripSuffix("/")}"
        // the writer's own names, no rename (HA7); each checked with the core name grammar
        (s, Checksums.writeSideDataset(hashed, dir, runRoot, fileCount, budget))
      finally hashed.unpersist()

    // the side files themselves: read-back SHA-256, entry counts (lines)
    val sideHashed = Checksums.hash(
      spark,
      ctx,
      Checksums.toHashFrame(spark, sideListed),
      sideListed.size.toLong,
      dataFiles = false,
      Tables.PartitionColumn
    )
    Checksums.failOnErrors(sideHashed, "checksum side files")
    val sideRows = sideHashed.select("rel", "size", "sha256", "newlines").collect().toVector
    RunMetrics.collected("checksums.sideFiles", sideRows.size.toLong)
    RunMetrics.files("_checksums", sideRows.map(_.getLong(1)))
    val checksumFiles = sideRows
      .map(r =>
        ChecksumFileRef(
          r.getString(0),
          r.getLong(1),
          r.getString(2),
          ChecksumComputation.EXECUTOR_STREAM,
          r.getLong(3)
        )
      )
      .sortBy(_.path)

    def summaryOf(key: String): Checksums.Summary =
      summary.getOrElse(key, Checksums.Summary(0L, 0L, emptyFileSet))
    val exportTables = specs.map { spec =>
      val c = checks(spec.name)
      val t = summaryOf(Checksums.tableKey(spec.name))
      if t.rows != c.rows then
        throw IllegalStateException(s"${spec.name}: wrote ${t.rows} rows, validated ${c.rows}")
      val partitionValues = listings(spec.name).map(_.partValue).distinct.sorted
      val parts = partitionValues.map { v =>
        val s = summaryOf(Checksums.partitionKey(spec.name, v))
        ExportPartitionV2(
          if spec.windowed then Vector(ExportPartitionValue(Tables.PartitionColumn, v))
          else Vector(),
          s.rows,
          s.files,
          s.fileSetDigest
        )
      }
      ExportTableV2(
        tableName = spec.name,
        schemaVersion = spec.schemaVersion,
        outputKind = OutputKind.ANALYTICAL_PARQUET,
        format = "parquet",
        columns = ExportColumn.fromSchema(spec.schema) ++
          Option.when(spec.windowed)(ExportColumn(Tables.PartitionColumn, "STRING", false)),
        partitionKeys = spec.partitionKeys,
        partitionKeysPathOnly = spec.windowed,
        keyColumns = spec.keys,
        partitions = parts,
        rowCount = t.rows,
        fileCount = t.files,
        fileSetDigest = t.fileSetDigest,
        logicalContentDigestVersion = c.logicalContentDigestVersion,
        logicalContentDigest = c.logicalContentDigest,
        emptyReason = Option.when(t.rows == 0)(spec.emptyReason),
        intendedConsumers = consumers(spec)
      )
    }
    // the run's community algorithm decides element 4; --er-link-run appends one convention
    val runConventions = conventionsFor(ctx.params.community) ++
      Option.when(tables.contains(Tables.AuthorshipAffiliationT.name))(
        AuthorshipAffiliationConvention
      )
    val manifest = ExportManifestV2(
      runId = ctx.runIdValue,
      scratchCandidate = ctx.params.scratchCandidate,
      dataScope = ctx.params.dataScope,
      layout = Layout,
      windows = windowDefinitions.map { d =>
        ExportWindow(
          d.window,
          d.canonicalWorks,
          d.worksInWindow,
          d.excludedUnknownYear,
          d.worksOutsideWindow
        )
      },
      tables = exportTables,
      checksumFiles = checksumFiles,
      checksumEntryCount = fileCount,
      conventions = runConventions,
      provenance = Prov.record(ctx, Steps.Export, None)
    )
    crossCheck(spark, ctx, runRoot, manifest, summary, budget)
    RunMetrics.note("listing.driverRetainedEntries", budget.retained)
    val integrityRows = checks(Tables.IntegrityViolationT.name).rows
    val codes = byCode(byCause)
    if codes.map(_.rows).sum != integrityRows then
      throw IllegalStateException(
        s"integrity_violation: per-code rows ${codes.map(_.rows).sum} != $integrityRows"
      )
    Result(checks.toMap, exportTables, integrityRows, manifest, codes, byCause)

  private val emptyFileSet: String =
    FileSetSha256.of(Vector.empty).fold(e => throw IllegalStateException(e), identity)

  /** Consumer-side verification of the manifest's checksum side dataset (core SPEC-P6-SCALE-V2
    * 4.4.1), fail closed (IllegalStateException listing the findings), in this order:
    *   1. listing: every file found under `<runRoot>/_checksums/` (any depth) is compared with
    *      `manifest.checksumFiles` by core `ExportManifestV2.checkChecksumListing` (listed but
    *      absent, or present but unlisted, fails; hidden/metadata entries are ignored by core);
    *   2. each LISTED path (exactly as recorded, no glob or extension filter) is re-stat'ed and
    *      read back on the executors (SHA-256, bytes, lines) and checked with core
    *      `ExportManifestV2.checkChecksumFile`;
    *   3. exactly the listed files are decoded and every partition (core `checkPartition`) and
    *      table (file count, row sum, file-set digest) of the manifest is checked against them;
    *      also the in-memory summaries `written`.
    *
    * Every retained file entry is charged to `budget`.
    */
  def crossCheck(
      spark: SparkSession,
      ctx: AnalysisContext,
      runRoot: String,
      manifest: ExportManifestV2,
      written: Map[String, Checksums.Summary],
      budget: ListingBudget
  ): Unit =
    val root = Path(runRoot)
    val fs = root.getFileSystem(spark.sparkContext.hadoopConfiguration)
    val sideDir = Path(root, ExportManifestV2.ChecksumDirectory.stripSuffix("/"))
    val present =
      Checksums.listAll(fs, sideDir, budget).map(f => Checksums.relative(fs, root, f._1))
    val listing = ExportManifestV2.checkChecksumListing(manifest, present)
    if listing.nonEmpty then
      throw IllegalStateException(
        "checksum side files differ from checksumFiles: " +
          listing.map(f => s"${f.field}: ${f.detail}").mkString("; ")
      )
    val refs = manifest.checksumFiles
    val restated = refs.map { ref =>
      budget.reserve("checksum side file re-stat")
      val p = Path(root, ref.path)
      val st = fs.getFileStatus(p)
      ListedFile(
        fs.makeQualified(p).toString,
        ref.path,
        "_checksums",
        "",
        st.getLen,
        st.getModificationTime
      )
    }
    val rehashed = Checksums.hash(
      spark,
      ctx,
      Checksums.toHashFrame(spark, restated),
      restated.size.toLong,
      dataFiles = false,
      Tables.PartitionColumn
    )
    Checksums.failOnErrors(rehashed, "checksum side files (verification read-back)")
    val observedFiles = rehashed
      .select("rel", "size", "sha256", "newlines")
      .collect()
      .map(r =>
        r.getString(0) ->
          ExportManifestV2.ObservedChecksumFile(r.getLong(1), r.getString(2), r.getLong(3))
      )
      .toMap
    val fileFindings = refs.flatMap { ref =>
      observedFiles.get(ref.path) match
        case None    => Vector(s"checksumFiles[${ref.path}]: not read back")
        case Some(o) =>
          ExportManifestV2.checkChecksumFile(ref, o).map(f => s"${f.field}: ${f.detail}")
    }
    if fileFindings.nonEmpty then
      throw IllegalStateException(
        s"checksum side file verification failed: ${fileFindings.mkString("; ")}"
      )
    val tables = manifest.tables
    val observed = Checksums.readBackSummaries(spark, restated.map(_.abs))
    val findings = mutable.ArrayBuffer[String]()
    if observed.keySet != written.keySet then
      findings += s"groups differ: ${(observed.keySet diff written.keySet).size} only read back, " +
        s"${(written.keySet diff observed.keySet).size} only written"
    tables.foreach { t =>
      val tk = observed.get(Checksums.tableKey(t.tableName))
      val (files, rows, digest) =
        tk.fold((0L, 0L, emptyFileSet))(s => (s.files, s.rows, s.fileSetDigest))
      if files != t.fileCount || rows != t.rowCount || digest != t.fileSetDigest then
        findings += s"${t.tableName}: table file count, rows or file-set digest differ"
      t.partitions.foreach { p =>
        val key = Checksums.partitionKey(t.tableName, p.values.headOption.fold("")(_.value))
        val o = observed.getOrElse(key, Checksums.Summary(0L, 0L, emptyFileSet))
        ExportManifestV2
          .checkPartition(p, ExportManifestV2.Observed(o.files, o.rows, o.fileSetDigest))
          .foreach(f => findings += s"${t.tableName} $key: ${f.field}: ${f.detail}")
      }
    }
    if findings.nonEmpty then
      throw IllegalStateException(
        s"checksum read-back cross-check failed: ${findings.mkString("; ")}"
      )

/** Written integrity violations of one code: `rows` = row count, `occurrences` = sum of `count`. */
final case class ViolationCodeCount(code: String, rows: Long, occurrences: Long)

/** Written integrity violations of one (code, cause). */
final case class ViolationCauseCount(code: String, cause: String, rows: Long, occurrences: Long)
