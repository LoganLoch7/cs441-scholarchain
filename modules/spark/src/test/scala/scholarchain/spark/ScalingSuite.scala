package scholarchain.spark

import org.apache.spark.sql.Row
import org.apache.spark.sql.types.*

import scholarchain.core.enums.GraphCompleteness
import scholarchain.spark.jobs.{Common, RunScope, Temporal}
import scholarchain.spark.output.{Tables, Validation}
import scholarchain.spark.schema.SparkSchemas

/** Repeated runs and many windows: RunScope releases everything persisted inside it, and temporal
  * deltas over 40 windows (780 window pairs) are one plan with the exact expected row count.
  */
class ScalingSuite extends SparkSuite:
  private def spark = TestSpark.spark

  test("RunScope unpersists every frame kept inside it, also when the body throws") {
    val sc = spark.sparkContext
    val before = sc.getPersistentRDDs.size
    val n = RunScope.run {
      val a = Common.keep(spark.range(10).toDF())
      val b = Common.cut(spark.range(20).toDF())
      assertEquals(a.count() + b.count(), 30L)
      assert(sc.getPersistentRDDs.size > before)
      RunScope.trackedCount
    }
    assertEquals(n, 2)
    assertEquals(sc.getPersistentRDDs.size, before)
    intercept[IllegalStateException] {
      RunScope.run {
        Common.keep(spark.range(5).toDF()).count()
        throw IllegalStateException("boom")
      }
    }
    assertEquals(sc.getPersistentRDDs.size, before)
    assertEquals(RunScope.trackedCount, 0)
  }

  test("temporal deltas over 40 windows: one plan, exact row count and values") {
    val years = 1981 to 2020
    val windows = years.toVector.map(y => Params.window(y.toString, y, y))
    val ctx = Params.ctx(Params.params(windows = windows))
    val r1 = Ids.r(1)
    val r2 = Ids.r(2)
    val metricCols = Temporal.Metrics.map(_._2)
    val schema = StructType(
      Seq(StructField("researcherId", StringType), StructField("windowKey", StringType)) ++
        metricCols.map(c =>
          StructField(c, if c.startsWith("average") then DoubleType else LongType)
        )
    )
    def row(r: String, y: Int, p: Long) =
      Row.fromSeq(
        Seq(r, Params.window(y.toString, y, y).windowKey.value) ++
          metricCols.map(c => if c.startsWith("average") then p.toDouble else p)
      )
    val rows = years.map(y => row(r1, y, (y - 1980).toLong)) ++
      years.filter(_ % 2 == 0).map(y => row(r2, y, 1L))
    val metrics = SparkSchemas.rowsToFrame(spark, rows, schema)
    val completeness = windows.map(_.windowKey.value -> GraphCompleteness.COMPLETE).toMap
    val d = Temporal.deltas(ctx, metrics, completeness)
    // 780 pairs contain r1; 590 of them contain an even year and so r2; 6 metrics each
    assertEquals(d.count(), 6L * (780 + 590))
    val k1981 = windows.head.windowKey.value
    val k2020 = windows.last.windowKey.value
    val p = d
      .where(
        s"subjectId = '$r1' and metric = 'PUBLICATION_COUNT' and " +
          s"earlierWindowKey = '$k1981' and laterWindowKey = '$k2020'"
      )
      .collect()
      .toVector
    assertEquals(p.map(x => x.getAs[Double]("delta")), Vector(39.0))
    val absent = d
      .where(s"subjectId = '$r2' and metric = 'PUBLICATION_COUNT' and earlierWindowKey = '$k1981'")
      .collect()
      .toVector
    assertEquals(absent.size, 20) // the 20 even later years; r2 absent in 1981 -> no delta
    assert(
      absent.forall(x =>
        x.isNullAt(x.fieldIndex("earlierValue")) && x.isNullAt(x.fieldIndex("delta"))
      )
    )
    val check = Validation.check(d, Tables.TemporalDeltaT)
    assertEquals((check.rows, check.rejected), (8220L, 0L), check.rejectSamples)
  }
