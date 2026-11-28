package scholarchain.spark.jobs

import org.apache.spark.api.java.function.MapPartitionsFunction
import org.apache.spark.sql.{DataFrame, Encoders, Row}
import org.apache.spark.sql.functions.col
import org.apache.spark.sql.types.{ArrayType, StringType, StructField, StructType}

import scholarchain.core.id.CodePointOrder

/** The K code-point-smallest DISTINCT values per key, computed with bounded memory (review round 4,
  * finding 3; replaces a `row_number` window over the key, which sends every value of a hub key to
  * one task and sorts it there). Wired into `Enrichment.edgesV2` (representativeEvidenceIds) and
  * `Invariants.edgeEvidence` (the representatives invariant) since c4 (HA7).
  *
  *   0. Spread (review round 5, finding 6): the (key, value) pairs are hash-partitioned by
  *      (key, value), into `partitions` partitions (default: `spark.sql.shuffle.partitions`). The
  *      distinct values of ONE key are therefore spread over all partitions, so a high-evidence
  *      (hub) key is never confined to one task merely because its rows share the key, whatever the
  *      partitioning of the input; equal (key, value) pairs land together, so duplicates collapse in
  *      step 1.
  *   1. Partial: inside each spread partition, `sortWithinPartitions(key, value)` (Spark's external
  *      sorter, spillable) and a streaming pass that keeps at most K distinct values per (key,
  *      partition); at most one key's state (a counter and the last value) is held.
  *   2. Exact merge: the partial rows (at most K x spread partitions per key) are hash-partitioned
  *      by key, sorted by (key, value) and streamed again, emitting per key the first K distinct
  *      values as one array; one key's array (at most K values) is held at a time.
  *
  * Exactness: a value among the global K smallest of a key is among the K smallest of the partition
  * holding it, so step 1 never drops it; step 2 takes the K smallest of a superset of them. The
  * result is independent of the input partitioning and of `partitions` (a deterministic function of
  * the multiset of pairs).
  * Ordering: Spark orders strings by their UTF-8 bytes, which is Unicode code-point order; step 2
  * re-checks every adjacent pair with core [[CodePointOrder]] and fails (exception) on a violation,
  * so the arrays are in core code-point order. Duplicates are removed (distinct values only). Null
  * values are ignored (never a slot, never an element); a null key is one key.
  *
  * Output: columns (`key` as the input key name, `values` as `out`), one row per key that has at
  * least one non-null value; `values` ascending in code-point order, size min(K, distinct values).
  */
object SmallestK:
  val PairSchema: StructType =
    StructType(Seq(StructField("key", StringType), StructField("value", StringType)))
  val ResultSchema: StructType = StructType(
    Seq(
      StructField("key", StringType),
      StructField("values", ArrayType(StringType, containsNull = false))
    )
  )

  /** The `k` smallest distinct `value`s per `key` (both string columns of `df`) as array `out`.
    * `partitions`: the number of spread partitions of step 0 (None = the session's
    * `spark.sql.shuffle.partitions`); it never changes the result.
    */
  def of(
      df: DataFrame,
      key: String,
      value: String,
      k: Int,
      out: String,
      partitions: Option[Int] = None
  ): DataFrame =
    require(k >= 1, s"k must be >= 1, got $k")
    val partial = spread(df, key, value, partitions)
      .sortWithinPartitions(col("key"), col("value"))
      .mapPartitions(PartialFn(k), Encoders.row(PairSchema))
    partial
      .repartition(col("key"))
      .sortWithinPartitions(col("key"), col("value"))
      .mapPartitions(MergeFn(k), Encoders.row(ResultSchema))
      .select(col("key").as(key), col("values").as(out))

  /** Step 0: the non-null (key, value) pairs of `df` (columns `key`, `value`), hash-partitioned by
    * (key, value) into `partitions` partitions (None = `spark.sql.shuffle.partitions`).
    */
  def spread(df: DataFrame, key: String, value: String, partitions: Option[Int]): DataFrame =
    require(partitions.forall(_ >= 1), s"partitions must be >= 1, got $partitions")
    val pairs = df
      .select(col(key).as("key"), col(value).as("value"))
      .where(col("value").isNotNull)
    partitions match
      case Some(n) => pairs.repartition(n, col("key"), col("value"))
      case None    => pairs.repartition(col("key"), col("value"))

/** Step 1 of [[SmallestK]]: rows (key, value) sorted by (key, value) inside the partition; yields
  * at most `k` distinct values per key, lazily (a filter, nothing buffered).
  */
final class PartialFn(k: Int) extends MapPartitionsFunction[Row, Row]:
  override def call(it: java.util.Iterator[Row]): java.util.Iterator[Row] =
    new java.util.Iterator[Row]:
      private var started = false
      private var key: String = null
      private var last: String = null
      private var taken = 0
      private var pending: Row = null

      private def advance(): Unit =
        while pending == null && it.hasNext do
          val r = it.next()
          val kk = r.getString(0)
          val v = r.getString(1)
          if !started || kk != key then
            started = true
            key = kk
            last = null
            taken = 0
          if taken < k && v != last then
            taken += 1
            last = v
            pending = Row(kk, v)

      override def hasNext: Boolean =
        advance()
        pending != null

      override def next(): Row =
        if !hasNext then throw java.util.NoSuchElementException("no more values")
        val r = pending
        pending = null
        r

/** Step 2 of [[SmallestK]]: rows (key, value) sorted by (key, value) inside the partition (every
  * row of a key in this partition); yields one (key, values) row per key as soon as the key ends.
  * Fails on an adjacent pair out of core code-point order.
  */
final class MergeFn(k: Int) extends MapPartitionsFunction[Row, Row]:
  override def call(it: java.util.Iterator[Row]): java.util.Iterator[Row] =
    new java.util.Iterator[Row]:
      private var hasPending = false
      private var pk: String = null
      private var pv: String = null

      private def pull(): Boolean =
        if it.hasNext then
          val r = it.next()
          pk = r.getString(0)
          pv = r.getString(1)
          hasPending = true
        else hasPending = false
        hasPending

      override def hasNext: Boolean = hasPending || pull()

      override def next(): Row =
        if !hasNext then throw java.util.NoSuchElementException("no more keys")
        val key = pk
        val values = scala.collection.mutable.ArrayBuffer[String]()
        var last: String = null
        var same = true
        while same do
          if last != null && CodePointOrder.compare(last, pv) > 0 then
            throw IllegalStateException(s"smallest-K: values of key '$key' not in code-point order")
          if values.size < k && pv != last then values += pv
          last = pv
          same = pull() && pk == key
        Row(key, values.toSeq)
