package scholarchain.spark.output

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import org.apache.spark.api.java.function.MapPartitionsFunction
import org.apache.spark.sql.{DataFrame, Encoders, Row}
import org.apache.spark.sql.functions.{col, count, lit, when}
import org.apache.spark.sql.types.{StringType, StructField, StructType}
import org.apache.spark.storage.StorageLevel

import scholarchain.core.model.LogicalContentDigestV2
import scholarchain.spark.digest.DistributedDigest
import scholarchain.spark.metrics.RunMetrics
import scholarchain.spark.schema.RowJson

/** Result of validating one table: rows, rows rejected by the core codec (with up to three sample
  * reasons), the logical-content digest of the accepted rows with its version
  * (`logical-content-v2`), and the largest digest bucket (elements; a measurement only).
  */
final case class TableCheck(
    table: String,
    rows: Long,
    rejected: Long,
    rejectSamples: String,
    logicalContentDigestVersion: String,
    logicalContentDigest: String,
    maxRowsPerDigestBucket: Long = 0L
)

/** Validation and logical-content-v2 digest (SPEC-P6-SCALE-V2 section 1) of an output table without
  * bringing table rows to the driver and without any single-task stage:
  *
  *   1. executors map every row to its run-independent wire line ([[LineFn]]: core `Wire.decode`,
  *      validation, `Wire.encode`, `LogicalContentDigest.runIndependentLine`), and the line to its
  *      core line hash (`LogicalContentDigestV2.lineHash`), or to a reject reason;
  *   2. the accepted hashes go through the distributed bucketed multiset digest
  *      ([[DistributedDigest]]: groupBy(h).count, bucket, repartition by (group, bucket),
  *      sortWithinPartitions, a streamed core `BucketBuilder` per bucket); a bucket split across
  *      tasks is rejected by the core `combine`;
  *   3. the driver receives at most 4096 small bucket rows per table and runs the core `combine`;
  *      its element total must equal the accepted row count (else the run fails).
  *
  * The v1 single-partition digest is not computed for new runs (core keeps v1 frozen to read
  * i01-i08). Equal v2 digests imply equal multisets of run-independent lines; the digest is
  * independent of order and partitioning, duplicate-sensitive, and does NOT prove correctness,
  * completeness or single-row membership.
  */
object Validation:
  val LineSchema: StructType =
    StructType(Seq(StructField("h", StringType), StructField("error", StringType)))

  /** (h, error) per row: the line hash of the accepted row, or the reject reason. */
  def lines(df: DataFrame, spec: TableSpec): DataFrame =
    df.mapPartitions(LineFn(spec.name), Encoders.row(LineSchema))

  def check(df: DataFrame, spec: TableSpec): TableCheck =
    val hashed = lines(df, spec).persist(StorageLevel.MEMORY_AND_DISK)
    try
      val counts = hashed
        .agg(count(when(col("h").isNotNull, 1)), count(when(col("error").isNotNull, 1)))
        .first()
      val (accepted, rejected) = (counts.getLong(0), counts.getLong(1))
      val samples =
        if rejected == 0 then ""
        else
          hashed
            .where(col("error").isNotNull)
            .select("error")
            .limit(3)
            .collect()
            .map(_.getString(0))
            .mkString(" | ")
      val elements = hashed.where(col("h").isNotNull).select(lit("t").as("g"), col("h"))
      val buckets = DistributedDigest.bucketResults(
        elements,
        LogicalContentDigestV2.Profile,
        DistributedDigest.partitionsFor(df)
      )
      val (result, maxBucket) = DistributedDigest.combineOnDriver(
        buckets,
        LogicalContentDigestV2.Profile,
        s"${spec.name} logical-content-v2"
      )
      if result.elements != accepted then
        throw IllegalStateException(
          s"${spec.name}: digest covers ${result.elements} rows, $accepted accepted"
        )
      RunMetrics.note(s"digest.maxRowsPerBucket.${spec.name}", maxBucket)
      TableCheck(
        spec.name,
        accepted + rejected,
        rejected,
        samples,
        LogicalContentDigestV2.Version,
        "sha256:" + result.hex,
        maxBucket
      )
    finally hashed.unpersist()

/** Executor side of [[Validation.lines]]; looks the table up by name (no driver state captured). */
final class LineFn(table: String) extends MapPartitionsFunction[Row, Row]:
  override def call(it: java.util.Iterator[Row]): java.util.Iterator[Row] =
    val spec = Tables.byName(table)
    val cols = spec.schema.columns
    it.asScala.map { r =>
      val res =
        try spec.lines.line(RowJson.toJson(r, cols)).flatMap(LogicalContentDigestV2.lineHash)
        catch case NonFatal(e) => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}")
      res match
        case Right(h) => Row(h, null)
        case Left(e)  => Row(null, e.take(512))
    }.asJava
