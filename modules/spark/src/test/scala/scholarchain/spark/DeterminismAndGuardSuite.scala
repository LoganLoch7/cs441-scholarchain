package scholarchain.spark

import org.apache.spark.SparkException
import org.apache.spark.sql.functions.*

import scholarchain.core.enums.GraphCompleteness
import scholarchain.spark.jobs.{Bridges, Common, Communities, Components, Graph}
import scholarchain.spark.jobs.{IterationStatus, KCore, Paths}
import scholarchain.spark.output.{Tables, Validation}
import scholarchain.spark.schema.SparkSchemas

/** D7 determinism (logical contents, never Parquet bytes) and the driver-collect guard. */
class DeterminismAndGuardSuite extends SparkSuite:
  private def spark = TestSpark.spark

  private def digests(shufflePartitions: Int, runId: String): Map[String, String] =
    spark.conf.set("spark.sql.shuffle.partitions", shufflePartitions.toString)
    try
      val ctx =
        Params.ctx(pairs = Vector((F1.R(4), F1.R(7)), (F1.R(5), F1.R(1)))).copy(runId = runId)
      val out = Pipeline.run(ctx, F1.fixture.frames)
      val extra = Map(
        Tables.IntegrityViolationT.name -> out.violations,
        Tables.StageCountT.name ->
          SparkSchemas.recordsToFrame(spark, out.stageCounts, Tables.StageCountT.schema)
      )
      (out.tables ++ extra).map { (name, df) =>
        val c = Validation.check(df, Tables.byName(name))
        assertEquals(c.rejected, 0L, s"$name: ${c.rejectSamples}")
        name -> c.logicalContentDigest
      }
    finally spark.conf.set("spark.sql.shuffle.partitions", "2")

  test(
    "every table has the same logical content with 1 and 7 shuffle partitions and another run ID"
  ) {
    val one = digests(1, Ids.RunId)
    val seven = digests(7, "run-00000000-0000-4000-8000-0000000000aa")
    assertEquals(one.keySet, Tables.all.map(_.name).toSet)
    assertEquals(seven, one)
  }

  // A generated graph: 4000 disjoint K10 cliques (40 000 researchers, 180 000 edges, > 40 MB of
  // IDs), far above the session's spark.driver.maxResultSize = 1m.
  private val W = Params.Y2020.windowKey.value
  private lazy val ids = spark
    .range(0, 40000)
    .select(
      concat(lit("sc-researcher:v1:"), sha2(col("id").cast("string"), 256)).as("rid"),
      (col("id") / 10).cast("long").as("g")
    )
  private lazy val bigEdges = Common.cut(
    ids
      .as("x")
      .join(ids.as("y"), col("x.g") === col("y.g") && col("x.rid") < col("y.rid"))
      .select(
        lit(W).as("windowKey"),
        col("x.rid").as("researcherA"),
        col("y.rid").as("researcherB"),
        IdUdfs
          .coauthorEdgeId(col("x.rid"), col("y.rid"), lit(W), lit(Versions.Policy))
          .as("edgeId"),
        lit(1L).as("weight")
      )
  )
  private lazy val bigNodes =
    Common.cut(ids.select(lit(W).as("windowKey"), col("rid").as("researcherId")))

  test("negative control: collecting the generated graph exceeds spark.driver.maxResultSize") {
    // maxResultSize is fixed when a session is created; if another owner's suite created the live
    // session, the guard value of this module is not in force and the control is not meaningful
    assume(
      spark.sparkContext.getConf.get("spark.driver.maxResultSize", "1g") == "1m",
      "the live session was not created with this module's maxResultSize=1m"
    )
    val bytes = bigEdges
      .agg(sum(length(col("researcherA")) + length(col("researcherB")) + length(col("edgeId"))))
      .first()
      .getLong(0)
    assert(bytes > 40L * 1024 * 1024, bytes)
    val e = intercept[SparkException](bigEdges.collect())
    assert(String.valueOf(e.getMessage).contains("maxResultSize"), e.getMessage)
  }

  test("graph jobs and table validation run over that graph without a full collect") {
    val complete = Map(W -> GraphCompleteness.COMPLETE)
    val ctx = Params.ctx(
      Params.params(
        windows = Vector(Params.Y2020),
        community = scholarchain.core.model.LabelPropagationParameters(1.0, 5, 2)
      ),
      exactMax = 4
    )
    val adj = Graph.adjacency(bigEdges)
    val comps = Components.run(ctx, bigNodes, bigEdges, adj, complete)
    assertEquals(comps.status(W), IterationStatus(true, 2))
    val summary = comps.tables(Tables.ComponentSummaryT.name)
    val s = summary.agg(count(lit(1)), min(col("size")), max(col("size"))).first()
    assertEquals((s.getLong(0), s.getLong(1), s.getLong(2)), (4000L, 10L, 10L))
    val k = KCore.run(ctx, bigNodes, adj, complete)
    assertEquals(k.status(W), IterationStatus(true, 1))
    assertEquals(k.table.where(col("coreness") =!= 9).count(), 0L)
    val comm = Communities.run(ctx, bigNodes, bigEdges, adj, complete)
    assertEquals(comm.outcome(W).iterations, 2)
    assertEquals(comm.tables(Tables.CommunityT.name).count(), 4000L)
    val bridges = Bridges.run(ctx, Bridges.assignmentOf(comm), adj, complete)
    assertEquals(bridges.where(col("crossCommunityDegree") =!= 0).count(), 0L)
    // repair-01: the window structure (one driver row per window) and the community profiles
    // (bounded SmallestK top members) over the same graph, without a full collect
    assertEquals(comps.windowSummaries.map(_.componentCount), Vector(Some(4000L)))
    val profiles = scholarchain.spark.jobs.Summaries.communityProfiles(
      ctx,
      comm.tables(Tables.CommunityT.name),
      comm.membership,
      bigEdges
    )
    assertEquals(profiles.count(), 4000L)
    val (stats, violations) = Paths.statistics(ctx, bigNodes, adj, comps, complete)
    assertEquals(violations, Vector.empty)
    assertEquals(stats.where(col("method") === "EXACT_ALL_SOURCES").count(), 0L)
    Seq(
      Tables.ComponentMembershipT -> comps.tables(Tables.ComponentMembershipT.name),
      Tables.KCoreT -> k.table,
      Tables.BridgeMeasureT -> bridges
    ).foreach { (spec, df) =>
      val c = Validation.check(df, spec)
      assertEquals((c.rows, c.rejected), (40000L, 0L), spec.name)
    }
  }
