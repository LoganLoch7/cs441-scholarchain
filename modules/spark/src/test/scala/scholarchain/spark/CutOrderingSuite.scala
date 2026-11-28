package scholarchain.spark

import org.apache.spark.sql.Row
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.core.enums.EdgeClass
import scholarchain.core.id.ReferenceEntityIds
import scholarchain.spark.jobs.{Common, Enrichment}
import scholarchain.spark.output.Tables
import scholarchain.spark.schema.SparkSchemas

/** c4 M4 failure (repo-wide check, HA7Suite after EndToEndSuite):
  * `java.util.NoSuchElementException: key not found: edgeId#N` from `InMemoryRelation.withOutput`
  * when a frame produced by `Common.cut` (reliable checkpoint, then persisted) is reused.
  *
  * Mechanism (Spark 4.1): with adaptive execution OFF and no implicit broadcast (this module's and
  * the production setting `autoBroadcastJoinThreshold = -1`), a sort-merge join leaves an output
  * ordering on the join key. `SparkSchemas.conform` used to alias every column, including a
  * same-type pass-through (`edgeId AS edgeId`); the optimizer removes such a redundant root alias,
  * so the optimized output carries the join key's original attribute ID while the checkpoint's
  * `LogicalRDD` keeps the logical (alias) IDs as its output and the executed plan's ordering (old
  * ID). Persisting it gives an `InMemoryRelation` whose ordering names an attribute outside its
  * output, and every cache substitution of that frame fails in `withOutput`. With adaptive
  * execution on (the default) the executed plan reports no ordering, which is why the production
  * measurement runs and the standalone HA7 run (session created with implicit broadcast) passed.
  *
  * Each test sets adaptive execution off (restored afterwards) and checks that the cut frame can be
  * reused, with unchanged content.
  */
class CutOrderingSuite extends SparkSuite:
  private def spark = TestSpark.spark
  private val AdaptiveKey = "spark.sql.adaptive.enabled"
  private val ShuffleKey = "spark.sql.shuffle.partitions"

  private def withSettings[A](settings: (String, String)*)(body: => A): A =
    val previous = settings.map((k, _) => k -> spark.conf.getOption(k))
    try
      settings.foreach((k, v) => spark.conf.set(k, v))
      body
    finally previous.foreach((k, v) => v.fold(spark.conf.unset(k))(x => spark.conf.set(k, x)))

  private def strings(names: String*): StructType =
    StructType(names.map(StructField(_, StringType)))

  test("cut of a conformed sort-merge join can be reused with adaptive execution off") {
    assertEquals(spark.conf.get("spark.sql.autoBroadcastJoinThreshold"), "-1")
    withSettings(AdaptiveKey -> "false", ShuffleKey -> "3") {
      val left = SparkSchemas.rowsToFrame(
        spark,
        (1 to 20).map(i => Row(f"k$i%02d", s"a$i")),
        strings("k", "a")
      )
      val right = SparkSchemas.rowsToFrame(
        spark,
        (1 to 20 by 2).map(i => Row(f"k$i%02d", s"b$i")),
        strings("k", "b")
      )
      val target = StructType(
        Seq(
          StructField("k", StringType),
          StructField("a", StringType),
          StructField("b", StringType),
          StructField("tag", StringType)
        )
      )
      val joined =
        left.join(right, Seq("k"), "left").select(col("k"), col("a"), col("b"), lit("t").as("tag"))
      val cut = Common.cut(SparkSchemas.conform(joined, target))
      try
        val rows = cut.collect().toVector.map(r => (r.getString(0), r.getString(1), r.getString(2)))
        val expected =
          (1 to 20).toVector.map(i => (f"k$i%02d", s"a$i", if i % 2 == 1 then s"b$i" else null))
        assertEquals(rows.sortBy(_._1), expected)
        // reuse through the cache in a further query (a second cache substitution)
        assertEquals(cut.where(col("b").isNotNull).count(), 10L)
        // names and types as the target (nullability follows the source, as before the fix)
        assertEquals(
          cut.schema.fields.toVector.map(f => f.name -> f.dataType),
          target.fields.toVector.map(f => f.name -> f.dataType)
        )
      finally cut.unpersist(blocking = true)
    }
  }

  test(
    "c5: a cut self-join with a renamed key (Collaboration pairs) is reused with adaptive " +
      "execution off; the stale layout is detected exactly and dropped"
  ) {
    def run(adaptive: Boolean) =
      withSettings(AdaptiveKey -> adaptive.toString, ShuffleKey -> "3") {
        val wr = SparkSchemas.rowsToFrame(
          spark,
          (1 to 12).flatMap(w => Seq(Row(f"w$w%02d", s"r${w % 4}"), Row(f"w$w%02d", s"r${w % 5}"))),
          strings("workId", "researcherId")
        )
        // the Collaboration.run pattern: self-join, then col("x.workId").as("workId")
        val joined = wr
          .as("x")
          .join(
            wr.as("y"),
            col("x.workId") === col("y.workId") && col("x.researcherId") < col("y.researcherId")
          )
          .select(
            col("x.workId").as("workId"),
            col("x.researcherId").as("researcherA"),
            col("y.researcherId").as("researcherB")
          )
        val checkpoint = joined.checkpoint(true)
        val repaired = Common.withoutStaleLayout(checkpoint)
        val pairs = Common.keep(repaired)
        try
          val windows = SparkSchemas.rowsToFrame(
            spark,
            (1 to 12).map(w => Row(f"w$w%02d", s"k${w % 2}")),
            strings("workId", "windowKey")
          )
          // reuse of the cached frame in a further join (a cache substitution)
          val support = pairs.join(windows, Seq("workId")).select("windowKey", "workId")
          val n = support.count()
          (repaired ne checkpoint, n, pairs.count())
        finally pairs.unpersist(blocking = true)
      }
    val (offRepaired, offSupport, offPairs) = run(adaptive = false)
    val (onRepaired, onSupport, onPairs) = run(adaptive = true)
    assert(offRepaired, "adaptive off: the sort-merge layout names the removed alias's attribute")
    assert(!onRepaired, "adaptive on: no layout is reported, the checkpoint is kept as is")
    assertEquals((offSupport, offPairs), (onSupport, onPairs))
    assert(offPairs > 0L)
  }

  test(
    "repair-01 minor 8: Graph.materialize at a checkpoint iteration drops a stale layout, so the " +
      "materialized self-join can be reused with adaptive execution off"
  ) {
    withSettings(AdaptiveKey -> "false", ShuffleKey -> "3") {
      val wr = SparkSchemas.rowsToFrame(
        spark,
        (1 to 12).flatMap(w => Seq(Row(f"w$w%02d", s"r${w % 4}"), Row(f"w$w%02d", s"r${w % 5}"))),
        strings("workId", "researcherId")
      )
      val joined = wr
        .as("x")
        .join(
          wr.as("y"),
          col("x.workId") === col("y.workId") && col("x.researcherId") < col("y.researcherId")
        )
        .select(
          col("x.workId").as("workId"),
          col("x.researcherId").as("researcherA"),
          col("y.researcherId").as("researcherB")
        )
      // iteration 1 with interval 1: the reliable-checkpoint branch
      val m = scholarchain.spark.jobs.Graph.materialize(joined, 1, 1)
      try
        val windows = SparkSchemas.rowsToFrame(
          spark,
          (1 to 12).map(w => Row(f"w$w%02d", s"k${w % 2}")),
          strings("workId", "windowKey")
        )
        // a second use through the cache (a cache substitution); fails with "key not found"
        // when the stale layout is kept
        val n = m.join(windows, Seq("workId")).count()
        assertEquals(n, m.count())
        assert(n > 0L)
      finally m.unpersist(blocking = true)
    }
  }

  private lazy val institution = ReferenceEntityIds.rorInstitution("03bqmcz70").toOption.get.value
  private def evidenceId(i: Int) = s"orcid-record:${Ids.r(i).stripPrefix("orcid:")}"

  test(
    "Enrichment.edgesV2 edges can be collected with adaptive execution off, 1 and 7 partitions"
  ) {
    val triples = SparkSchemas.rowsToFrame(
      spark,
      (1 to 12).map(i => Row(Ids.r(4), institution, evidenceId(13 - i))) ++
        Vector(
          Row(Ids.r(4), institution, evidenceId(1)),
          Row(Ids.r(5), institution, evidenceId(2))
        ),
      strings("fromId", "toId", "evidenceId")
    )
    Seq("1", "7").foreach { p =>
      withSettings(AdaptiveKey -> "false", ShuffleKey -> p) {
        val c = Params.ctx(Params.params().copy(edgeEvidenceRepresentativeLimit = Some(3)))
        val (edges, side) = Enrichment.edgesV2(
          c,
          triples,
          EdgeClass.AFFILIATED_WITH,
          Versions.EnrichmentPolicy,
          map(lit("assertionBasis"), lit("ORCID_EMPLOYMENT_RECORD")),
          concat(lit("orcid-employment:"), col("fromId"), lit("|"), col("toId")),
          Tables.AffiliatedWithT,
          Tables.AffiliatedWithEvidenceT
        )
        try
          val byFrom = edges.collect().toVector.map(r => r.getAs[String]("fromId") -> r).toMap
          assertEquals(byFrom.keySet, Set(Ids.r(4), Ids.r(5)), s"p=$p")
          val hub = byFrom(Ids.r(4))
          assertEquals(hub.getAs[Long]("evidenceCount"), 12L, s"p=$p")
          assertEquals(
            hub.getAs[scala.collection.Seq[String]]("representativeEvidenceIds").toVector,
            Vector(evidenceId(1), evidenceId(2), evidenceId(3)),
            s"p=$p"
          )
          assertEquals(
            byFrom(Ids.r(5))
              .getAs[scala.collection.Seq[String]]("representativeEvidenceIds")
              .toVector,
            Vector(evidenceId(2)),
            s"p=$p"
          )
          assertEquals(side.count(), 13L, s"p=$p")
          // a second query over the cached edges
          assertEquals(edges.where(col("evidenceCount") > 1).count(), 1L, s"p=$p")
        finally edges.unpersist(blocking = true)
      }
    }
  }
