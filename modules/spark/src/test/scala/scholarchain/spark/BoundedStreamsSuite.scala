package scholarchain.spark

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.fs.Path
import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.core.id.{BucketedMultisetDigest, CodePointOrder, Hashing}
import scholarchain.core.model.LogicalContentDigestV2
import scholarchain.spark.digest.{BucketStreamFn, DistributedDigest}
import scholarchain.spark.jobs.{MergeFn, PartialFn, SmallestK}
import scholarchain.spark.output.{Checksums, ListingBudget}
import scholarchain.spark.schema.SparkSchemas

/** HA6 (review round 4) repairs, each against an independent expectation:
  *   - finding 2: the digest bucket stream emits each bucket's row before the partition is
  *     exhausted (counting iterator), and its results equal core;
  *   - finding 3: bounded smallest-K equals the exact K code-point-smallest distinct values (brute
  *     force with core CodePointOrder) and the previous row_number formulation, on a hub key spread
  *     over many partitions; since c4 (review r5 finding 6) a hub key co-located in ONE input
  *     partition is spread by (key, value) before the partial step, with results equal to brute
  *     force for every spread partition count;
  *   - finding 4 (local part; r5 finding 3): the driver-retained file metadata of a run has ONE
  *     run-wide bound, enforced during accumulation, and fails closed.
  */
class BoundedStreamsSuite extends SparkSuite:
  private def spark = TestSpark.spark

  /** A java iterator that counts how many rows were pulled from it. */
  final class Counting(rows: Vector[Row]) extends java.util.Iterator[Row]:
    var pulled = 0
    override def hasNext: Boolean = pulled < rows.size
    override def next(): Row =
      val r = rows(pulled)
      pulled += 1
      r

  // ---------------------------------------------------------------- finding 2

  private val profile = LogicalContentDigestV2.Profile

  /** (g, h, m, b) rows sorted by (g, b, h): 3 groups, elements spread over many buckets. */
  private def bucketRows(): (Vector[Row], Map[String, Vector[(String, Long)]]) =
    val elements = for
      g <- Vector("g1", "g2", "g3")
      i <- 0 until 400
    yield (g, Hashing.digest("t", s"$g-$i"), 1L + (i % 3).toLong)
    val rows = elements
      .map((g, h, m) => (g, BucketedMultisetDigest.bucketOf(h).toOption.get, h, m))
      .sortBy((g, b, h, _) => (g, b, h))
      .map((g, b, h, m) => Row(g, h, m, b))
    (rows, elements.groupBy(_._1).view.mapValues(_.map(e => (e._2, e._3))).toMap)

  test("digest stream (finding 2): emits each bucket before the partition is exhausted") {
    val (rows, byGroup) = bucketRows()
    val firstKey = (rows.head.getString(0), rows.head.getInt(3))
    val firstBucketRows =
      rows.takeWhile(r => (r.getString(0), r.getInt(3)) == firstKey).size
    val in = Counting(rows)
    val out = BucketStreamFn(profile).call(in)
    assertEquals(in.pulled, 0, "nothing may be pulled before the first hasNext/next")
    val first = out.next()
    // the first bucket's row is available after reading that bucket plus ONE look-ahead row; a
    // buffering implementation would have pulled all rows of the partition here
    assert(in.pulled <= firstBucketRows + 1, s"pulled ${in.pulled}, bucket $firstBucketRows")
    assert(in.pulled < rows.size, s"pulled ${in.pulled} of ${rows.size}")
    assertEquals((first.getString(0), first.getInt(1)), firstKey)
    // every further row is yielded before the input ends (never more than one row ahead)
    val rest = scala.collection.mutable.ArrayBuffer[Row](first)
    var beforeEnd = 1 // the first row was yielded before the end (asserted above)
    while out.hasNext do
      rest += out.next()
      if in.pulled < rows.size then beforeEnd += 1
    // only the last bucket (and at most the one before it) may complete at the end of the input
    assert(beforeEnd >= rest.size - 2, s"$beforeEnd of ${rest.size} rows before the input ended")
    assertEquals(in.pulled, rows.size)
    assert(rest.size > 100, rest.size)
    assert(rest.forall(_.isNullAt(5)), rest.find(!_.isNullAt(5)).toString)
    // equals core: per group, combine(bucket rows) == core ofCounts of the elements
    byGroup.foreach { (g, elems) =>
      val results = rest.toVector
        .filter(_.getString(0) == g)
        .map(r =>
          BucketedMultisetDigest
            .BucketResult(r.getInt(1), r.getString(2), r.getLong(3), r.getLong(4))
        )
      assertEquals(
        BucketedMultisetDigest.combine(profile, results),
        BucketedMultisetDigest.ofCounts(profile, elems),
        g
      )
    }
  }

  test("digest stream (finding 2): error rows unchanged; empty partition yields nothing") {
    val h = Hashing.digest("t", "x")
    val b = BucketedMultisetDigest.bucketOf(h).toOption.get
    val out = BucketStreamFn(profile)
      .call(Vector(Row("g", null, 1L, -1), Row("g", h, 1L, b), Row("g", h, 1L, b)).iterator.asJava)
      .asScala
      .toVector
    assertEquals(out.size, 2)
    assertEquals(out(0).getString(5), "missing or malformed element hash in group 'g'")
    assert(!out(1).isNullAt(5), "a repeated hash must be rejected by the core builder")
    assert(!BucketStreamFn(profile).call(Vector.empty[Row].iterator.asJava).hasNext)
    intercept[NoSuchElementException](
      BucketStreamFn(profile).call(Vector.empty[Row].iterator.asJava).next()
    )
  }

  test("digest stream (finding 2): Spark per-group digests equal core for several groups") {
    val (rows, byGroup) = bucketRows()
    val gh = rows.flatMap(r => Vector.fill(r.getLong(2).toInt)(Row(r.getString(0), r.getString(1))))
    val df = SparkSchemas.rowsToFrame(
      spark,
      gh,
      StructType(Seq(StructField("g", StringType), StructField("h", StringType)))
    )
    val got = DistributedDigest
      .perGroup(df.repartition(5), profile)
      .collect()
      .map(r => r.getString(0) -> r.getString(1))
      .toMap
    val expected =
      byGroup.view.mapValues(e => BucketedMultisetDigest.ofCounts(profile, e).toOption.get.hex)
    assertEquals(got, expected.toMap)
  }

  // ---------------------------------------------------------------- finding 3

  private val KV = StructType(
    Seq(StructField("edgeId", StringType), StructField("evidenceId", StringType))
  )

  /** Brute force: the k code-point-smallest distinct non-null values per key. */
  private def expected(pairs: Vector[(String, String)], k: Int): Map[String, Vector[String]] =
    pairs
      .filter(_._2 != null)
      .groupBy(_._1)
      .view
      .mapValues(_.map(_._2).distinct.sorted(using CodePointOrder.ordering).take(k))
      .toMap

  private def collectK(df: DataFrame): Map[String, Vector[String]] =
    df.collect()
      .map(r => r.getString(0) -> r.getSeq[String](1).toVector)
      .toMap

  /** The M2 formulation (row_number window over the key), kept here as a reference only. */
  private def windowed(df: DataFrame, k: Int): DataFrame =
    df.withColumn("rn", row_number().over(Window.partitionBy("edgeId").orderBy(col("evidenceId"))))
      .where(col("rn") <= k)
      .groupBy("edgeId")
      .agg(array_sort(collect_list(col("evidenceId"))).as("reps"))

  test("smallest-K (finding 3): hub edge over 16 partitions equals the exact K smallest") {
    // one hub edge with 6000 evidence IDs (each repeated twice, spread round-robin over 16
    // partitions), names chosen so that UTF-16 order and code-point order differ
    // (U+FF21 > U+D83D as UTF-16 units, but U+FF21 < U+1F600 as code points), plus small edges
    val tricky = Vector("ev-Ａ", "ev-😀", "ev-é", "ev-A", "ev-")
    val hub = (0 until 6000).map(i => ("hub", f"ev-$i%05d")).toVector ++ tricky.map(("hub", _))
    val small = Vector(("e1", "ev-b"), ("e1", "ev-a"), ("e2", "ev-z"), ("e3", "ev-😀"))
    val pairs = hub ++ hub ++ small
    val df = SparkSchemas
      .rowsToFrame(spark, scala.util.Random(7).shuffle(pairs).map(Row.fromTuple), KV)
      .repartition(16)
    assertEquals(df.rdd.getNumPartitions, 16)
    Seq(1, 3, 8, 32).foreach { k =>
      val got = collectK(SmallestK.of(df, "edgeId", "evidenceId", k, "reps"))
      assertEquals(got, expected(pairs, k), s"k=$k")
      assertEquals(got, collectK(windowed(df.distinct(), k)), s"k=$k vs row_number")
    }
    val k8 = collectK(SmallestK.of(df, "edgeId", "evidenceId", 8, "reps"))
    assertEquals(k8("hub").take(5), Vector("ev-", "ev-00000", "ev-00001", "ev-00002", "ev-00003"))
    assertEquals(k8("e1"), Vector("ev-a", "ev-b")) // min(K, n)
    // the tricky values sort by code point: U+00E9 < U+FF21 < U+1F600
    val all = collectK(
      SmallestK.of(df.where(col("evidenceId").isin(tricky*)), "edgeId", "evidenceId", 32, "reps")
    )
    assertEquals(all("hub"), Vector("ev-", "ev-A", "ev-é", "ev-Ａ", "ev-😀"))
    intercept[IllegalArgumentException](SmallestK.of(df, "edgeId", "evidenceId", 0, "reps"))
  }

  test(
    "smallest-K (finding 3): partial step keeps <= K distinct per key, lazily; merge checks order"
  ) {
    val rows = (Vector.tabulate(50)(i => Row("a", f"v$i%02d")) ++ Vector(Row("a", "v49")) ++
      Vector.tabulate(5)(i => Row("b", f"v$i%02d"))).sortBy(r => (r.getString(0), r.getString(1)))
    val in = Counting(rows)
    val out = PartialFn(3).call(in)
    val firstA = out.next()
    assertEquals(firstA, Row("a", "v00"))
    assert(in.pulled < rows.size, s"partial step pulled ${in.pulled} of ${rows.size} for one row")
    val all = firstA +: out.asScala.toVector
    assertEquals(
      all,
      Vector(
        Row("a", "v00"),
        Row("a", "v01"),
        Row("a", "v02"),
        Row("b", "v00"),
        Row("b", "v01"),
        Row("b", "v02")
      )
    )
    // merge: duplicates across partitions collapse; an out-of-order input fails
    val merged = MergeFn(2)
      .call(
        Vector(
          Row("a", "x"),
          Row("a", "x"),
          Row("a", "y"),
          Row("a", "z"),
          Row("b", "q")
        ).iterator.asJava
      )
      .asScala
      .toVector
    assertEquals(
      merged.map(r => (r.getString(0), r.getSeq[String](1))),
      Vector(("a", Seq("x", "y")), ("b", Seq("q")))
    )
    intercept[IllegalStateException](
      MergeFn(2).call(Vector(Row("a", "y"), Row("a", "x")).iterator.asJava).next()
    )
  }

  test(
    "smallest-K (r5 finding 6): a hub key in ONE input partition is spread; equals brute force " +
      "for 1, 2, 7, 16 and 64 partitions with duplicates; empty input"
  ) {
    val hub = (0 until 4000).map(i => ("hub", f"ev-$i%05d")).toVector
    val small =
      Vector(("e1", "ev-b"), ("e1", "ev-a"), ("e1", "ev-a"), ("e2", null), ("e3", "ev-z"))
    val pairs = hub ++ hub ++ hub.take(100) ++ small // duplicates, also across the input
    val df = SparkSchemas
      .rowsToFrame(spark, scala.util.Random(11).shuffle(pairs).map(Row.fromTuple), KV)
      .repartition(4, col("edgeId"))
    def partitionsOf(frame: DataFrame, keyCol: String, key: String): Long =
      frame.where(col(keyCol) === key).select(spark_partition_id()).distinct().count()
    // precondition (the skew of review r5 finding 6): every hub row is in one input partition
    assertEquals(partitionsOf(df, "edgeId", "hub"), 1L)
    // step 0 spreads the hub's values over every spread partition ...
    val spread = SmallestK.spread(df, "edgeId", "evidenceId", Some(8))
    assertEquals(spread.rdd.getNumPartitions, 8)
    assertEquals(partitionsOf(spread, "key", "hub"), 8L)
    // ... and keeps equal (key, value) pairs together, so duplicates collapse in step 1
    val split = spread
      .withColumn("pid", spark_partition_id())
      .groupBy("key", "value")
      .agg(countDistinct(col("pid")).as("p"))
      .where(col("p") > 1)
      .count()
    assertEquals(split, 0L)
    Seq(1, 2, 7, 16, 64).foreach { p =>
      Seq(1, 8, 33).foreach { k =>
        val got = collectK(SmallestK.of(df, "edgeId", "evidenceId", k, "reps", Some(p)))
        assertEquals(got, expected(pairs, k), s"partitions=$p k=$k")
      }
    }
    // the default spread (spark.sql.shuffle.partitions) gives the same result
    val byDefault = collectK(SmallestK.of(df, "edgeId", "evidenceId", 8, "reps"))
    assertEquals(byDefault, expected(pairs, 8))
    assert(!byDefault.contains("e2"), "a key with only null values has no row")
    // empty input: no rows
    val empty = SparkSchemas.rowsToFrame(spark, Vector.empty[Row], KV)
    assertEquals(SmallestK.of(empty, "edgeId", "evidenceId", 8, "reps", Some(4)).count(), 0L)
    intercept[IllegalArgumentException](
      SmallestK.of(df, "edgeId", "evidenceId", 8, "reps", Some(0))
    )
  }

  // ---------------------------------------------------------------- finding 4 (local part)

  private def filesIn(prefix: String, n: Int): Path =
    val dir = TestSpark.newDir(prefix)
    (0 until n).foreach(i => java.nio.file.Files.writeString(dir.resolve(s"f$i.txt"), s"$i"))
    Path(dir.toString)

  test("listing bound (r5 finding 3): ONE run-wide budget; listings that fit alone fail together") {
    val a = filesIn("listing-a-", 4)
    val b = filesIn("listing-b-", 3)
    val c = filesIn("listing-c-", 2)
    val fs = a.getFileSystem(spark.sparkContext.hadoopConfiguration)
    // each listing alone fits a budget of 6 entries
    Seq(a, b, c).foreach(d =>
      assert(Checksums.list(fs, d, _ => true, ListingBudget(6L)).size <= 6, d.toString)
    )
    // one run: 4 + 3 = 7 > 6 fails on the second listing, before its 3rd entry is retained
    val run = ListingBudget(6L)
    assertEquals(Checksums.list(fs, a, _ => true, run).size, 4)
    assertEquals(run.retained, 4L)
    val e = intercept[IllegalStateException](Checksums.list(fs, b, _ => true, run))
    assert(e.getMessage.contains("exceed 6 entries"), e.getMessage)
    assert(e.getMessage.contains("6 already retained"), e.getMessage)
    assertEquals(run.retained, 6L) // the bound is enforced during accumulation, never exceeded
    // every other channel charges the same budget: listAll, side-file enumeration, single stats
    intercept[IllegalStateException](Checksums.listAll(fs, c, run))
    intercept[IllegalStateException](run.reserve("a stat'ed file"))
    // a budget that holds the run total accepts the same listings
    val enough = ListingBudget(9L)
    Seq(a, b, c).foreach(d => Checksums.list(fs, d, _ => true, enough))
    assertEquals(enough.retained, 9L)
    // hidden and metadata files are skipped by list (not retained, not charged); listAll keeps them
    java.nio.file.Files.writeString(java.nio.file.Paths.get(c.toString).resolve("_SUCCESS"), "")
    val counted = ListingBudget(100L)
    assertEquals(Checksums.list(fs, c, _ => true, counted).size, 2)
    assertEquals(counted.retained, 2L)
    assertEquals(Checksums.listAll(fs, c, counted).size, 3)
    assertEquals(counted.retained, 5L)
    // the production budget is one per run with the documented bound
    assertEquals(ListingBudget.forRun().maxEntries, Checksums.MaxDriverListedFiles.toLong)
    intercept[IllegalArgumentException](ListingBudget(0L))
  }
