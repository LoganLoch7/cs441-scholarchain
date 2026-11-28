package scholarchain.spark.digest

import scala.jdk.CollectionConverters.*

import org.apache.spark.api.java.function.MapPartitionsFunction
import org.apache.spark.sql.{DataFrame, Encoders, Row}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.core.id.BucketedMultisetDigest
import scholarchain.core.id.BucketedMultisetDigest.{BucketResult, Profile}
import scholarchain.spark.metrics.RunMetrics

/** Distributed evaluation of the core bucketed multiset digest (SPEC-P6-SCALE-V2 section 0, "Spark
  * obligation"), for one or many independent groups at once:
  *
  *   1. the input has a group key `g` (string) and an element hash `h` (64 hex) per element;
  *   2. `groupBy(g, h).count()` gives the exact multiplicity `m` (map-side partial aggregation
  *      collapses duplicated elements before the shuffle, so a heavily duplicated element is ONE
  *      (h, m) pair);
  *   3. the bucket `b` = first three hex digits of `h`; `repartition(P, g, b)` (a (g, b) bucket is
  *      never split: hash partitioning on both keys) and `sortWithinPartitions(g, b, h)`;
  *   4. each (g, b) bucket is streamed through the core [[BucketedMultisetDigest.BucketBuilder]]
  *      (one small row per non-empty bucket; the builder itself rejects a wrong bucket, an unsorted
  *      or repeated hash and a multiplicity < 1);
  *   5. the at most 4096 bucket rows of a group are combined with the core `combine`, which rejects
  *      a bucket reported twice (a bucket split across tasks), on the driver for a single group
  *      ([[combineOnDriver]]) or on the executors per group ([[combinePerGroup]]).
  *
  * A bucket's work is bounded by its number of DISTINCT hashes; the result is independent of P, of
  * the partitioning and of the executor count. A missing hash, an invalid row or any core `Left`
  * becomes an `error` value that the callers treat as a failure (fail closed), never a silent
  * result.
  */
object DistributedDigest:
  val BucketSchema: StructType = StructType(
    Seq(
      StructField("g", StringType),
      StructField("bucket", IntegerType),
      StructField("digest", StringType),
      StructField("distinct", LongType),
      StructField("elements", LongType),
      StructField("error", StringType)
    )
  )

  val GroupSchema: StructType = StructType(
    Seq(
      StructField("g", StringType),
      StructField("hex", StringType),
      StructField("distinct", LongType),
      StructField("elements", LongType),
      StructField("error", StringType)
    )
  )

  /** Bucket results of every (g, b) of `df` (columns `g`, `h`). `partitions` (1..4096) is P. */
  def bucketResults(df: DataFrame, profile: Profile, partitions: Int): DataFrame =
    require(partitions >= 1 && partitions <= profile.bucketCount, s"P=$partitions out of range")
    df.select(col("g"), col("h"))
      .groupBy("g", "h")
      .agg(count(lit(1)).as("m"))
      .withColumn("b", conv(substring(col("h"), 1, 3), 16, 10).cast(IntegerType))
      .repartition(partitions, col("g"), col("b"))
      .sortWithinPartitions(col("g"), col("b"), col("h"))
      .mapPartitions(BucketStreamFn(profile), Encoders.row(BucketSchema))

  /** A partition count for [[bucketResults]]: the session's shuffle partitions, within 1..4096. */
  def partitionsFor(df: DataFrame): Int =
    val p = df.sparkSession.conf.get("spark.sql.shuffle.partitions").toInt
    math.max(1, math.min(BucketedMultisetDigest.StandardBucketCount, p))

  /** Combines the bucket rows of ONE group on the driver (at most 4096 small rows). Throws on any
    * bucket error or core `Left` (fail closed). Also returns the largest bucket (elements).
    */
  def combineOnDriver(
      buckets: DataFrame,
      profile: Profile,
      what: String
  ): (BucketedMultisetDigest.Result, Long) =
    val rows = buckets.collect().toVector
    RunMetrics.collected(s"digest.buckets:$what", rows.size.toLong)
    rows.find(!_.isNullAt(5)).foreach { r =>
      throw IllegalStateException(s"$what: digest bucket failed: ${r.getString(5)}")
    }
    if rows.map(_.getString(0)).distinct.size > 1 then
      throw IllegalStateException(s"$what: more than one digest group")
    val results =
      rows.map(r => BucketResult(r.getInt(1), r.getString(2), r.getLong(3), r.getLong(4)))
    BucketedMultisetDigest.combine(profile, results) match
      case Left(e)  => throw IllegalStateException(s"$what: digest combine failed: $e")
      case Right(r) => (r, results.map(_.elements).maxOption.getOrElse(0L))

  /** Digest of every group on the executors: one row per group (g, hex, distinct, elements, error).
    * Each group combines at most 4096 bucket rows.
    */
  def combinePerGroup(buckets: DataFrame, profile: Profile): DataFrame =
    buckets
      .groupBy("g")
      .agg(
        collect_list(
          struct(col("bucket"), col("digest"), col("distinct"), col("elements"), col("error"))
        ).as("bs")
      )
      .mapPartitions(CombineFn(profile), Encoders.row(GroupSchema))

  /** Convenience: per-group digests of (g, h) elements. */
  def perGroup(df: DataFrame, profile: Profile): DataFrame =
    combinePerGroup(bucketResults(df, profile, partitionsFor(df)), profile)

/** Executor side of [[DistributedDigest.bucketResults]]: input rows (g, h, m, b) sorted by (g, b,
  * h) inside the partition; one output row per (g, b).
  *
  * LAZY (review round 4, finding 2): the returned iterator pulls input rows only on demand and
  * yields a bucket's row as soon as that bucket ends (the first row of the next bucket, or the end
  * of the partition), so at most ONE bucket builder plus one look-ahead input row is held at a
  * time; no output row of the partition is buffered. Results are unchanged (same rows, same order,
  * same error texts).
  */
final class BucketStreamFn(profile: Profile) extends MapPartitionsFunction[Row, Row]:
  override def call(it: java.util.Iterator[Row]): java.util.Iterator[Row] =
    new BucketStreamFn.Stream(profile, it)

object BucketStreamFn:
  /** One-bucket-at-a-time digest stream over sorted (g, h, m, b) rows. */
  final class Stream(profile: Profile, in: java.util.Iterator[Row]) extends java.util.Iterator[Row]:
    // look-ahead: the first input row of the next bucket, already decoded
    private var hasPending = false
    private var pg: String = null
    private var ph: String = null
    private var pm: Long = 0L
    private var pb: Int = -1

    private def pull(): Boolean =
      if in.hasNext then
        val r = in.next()
        pg = r.getString(0)
        ph = if r.isNullAt(1) then null else r.getString(1)
        pm = r.getLong(2)
        pb = if r.isNullAt(3) then -1 else r.getInt(3)
        hasPending = true
      else hasPending = false
      hasPending

    override def hasNext: Boolean = hasPending || pull()

    override def next(): Row =
      if !hasNext then throw java.util.NoSuchElementException("no more digest buckets")
      val group = pg
      val bucket = pb
      var failure: String = null
      var builder: BucketedMultisetDigest.BucketBuilder = null
      if ph == null || bucket < 0 || bucket >= profile.bucketCount then
        failure = s"missing or malformed element hash in group '$group'"
      else builder = BucketedMultisetDigest.BucketBuilder(profile, bucket)
      var same = true
      while same do
        if failure == null then
          if ph == null then failure = s"missing element hash in group '$group'"
          else builder.add(ph, pm).left.foreach(e => failure = e)
        same = pull() && pg == group && pb == bucket
      if failure != null then Row(group, bucket, null, null, null, failure)
      else
        builder.result() match
          case Right(r) => Row(group, r.bucket, r.digest, r.distinct, r.elements, null)
          case Left(e)  => Row(group, bucket, null, null, null, e)

/** Executor side of [[DistributedDigest.combinePerGroup]]. */
final class CombineFn(profile: Profile) extends MapPartitionsFunction[Row, Row]:
  override def call(it: java.util.Iterator[Row]): java.util.Iterator[Row] =
    it.asScala.map { r =>
      val g = r.getString(0)
      val bs = r.getSeq[Row](1).toVector
      bs.find(b => !b.isNullAt(4)) match
        case Some(bad) => Row(g, null, null, null, bad.getString(4))
        case None      =>
          val results =
            bs.map(b => BucketResult(b.getInt(0), b.getString(1), b.getLong(2), b.getLong(3)))
          BucketedMultisetDigest.combine(profile, results) match
            case Right(x) => Row(g, x.hex, x.distinct, x.elements, null)
            case Left(e)  => Row(g, null, null, null, e)
    }.asJava
