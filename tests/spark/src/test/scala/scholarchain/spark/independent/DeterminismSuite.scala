package scholarchain.spark.independent

import org.apache.spark.sql.functions.col

import scholarchain.spark.output.Tables

/** S8: the SYNTHETIC fixture F1 (with configured path pairs) is analysed twice in one session, with
  * spark.sql.shuffle.partitions 1 and 7 and two different run IDs. Every table must have identical
  * LOGICAL contents: the rows, sorted, with only `provenance.runId` removed. Parquet bytes are
  * never compared.
  */
class DeterminismSuite extends IndependentSparkSuite:
  private val params = F1.params.copy(pathPairs = Vector((1, 4), (3, 5), (6, 1), (2, 7)).map {
    (s, t) => (F1.r(s), F1.r(t))
  })

  private lazy val runs: (RunOutput, RunOutput) =
    val key = "spark.sql.shuffle.partitions"
    val previous = spark.conf.getOption(key)
    try
      spark.conf.set(key, "1")
      val one = runAnalysis(F1.fixture, params, "det-1", Fixtures.runId(8001L))
      spark.conf.set(key, "7")
      val seven = runAnalysis(F1.fixture, params, "det-7", Fixtures.runId(8002L))
      (one, seven)
    finally previous.fold(spark.conf.unset(key))(v => spark.conf.set(key, v))

  private def logical(run: RunOutput, table: String): Vector[String] =
    run
      .table(table)
      .withColumn("provenance", col("provenance").dropFields("runId"))
      .toJSON
      .collect()
      .toVector
      .sorted

  test("S8 both runs complete with the same exit code and different run IDs") {
    val (one, seven) = runs
    assertEquals(one.exitCode, seven.exitCode)
    assertNotEquals(one.runId, seven.runId)
    assertEquals(one.summary("runId").str, one.runId)
    assertEquals(seven.summary("runId").str, seven.runId)
  }

  test("S8 every table has identical logical contents across shuffle partitions and run IDs") {
    val (one, seven) = runs
    Tables.all.foreach { t =>
      val a = logical(one, t.name)
      val b = logical(seven, t.name)
      assertEquals(a.size, b.size, t.name)
      assertEquals(a, b, t.name)
      // the run ID appears nowhere else in a row
      assert(!a.exists(_.contains(one.runId)), s"${t.name} embeds its run ID outside provenance")
    }
    assert(logical(one, "path_evidence").nonEmpty, "path pairs were configured")
  }

  test("S8 the published logical-content digests agree") {
    val (one, seven) = runs
    def digests(r: RunOutput): Map[String, String] =
      r.summary("tables")
        .arr
        .toVector
        .map { t =>
          t("table").str -> ujson.write(t("logicalContentDigest"))
        }
        .toMap
    assertEquals(digests(one), digests(seven))
  }
