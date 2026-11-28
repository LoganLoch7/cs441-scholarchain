package scholarchain.spark

import org.apache.spark.sql.functions.{col, lit}

import org.apache.spark.sql.functions.when

import scholarchain.core.enums.CommunityStatus
import scholarchain.spark.jobs.Invariants
import scholarchain.spark.output.{Export, ListingBudget, Tables, ViolationCodeCount}

/** Output invariants over a full pipeline run of F1 with an uncapped team (cap 10): no integrity
  * violation at all (no dangling reference, reconciliation RECONCILED, every window COMPLETE and
  * converged); then two injected dangling references are reported as exactly two violations.
  */
class InvariantsSuite extends SparkSuite:
  private lazy val ctx = Params.ctx(Params.params(cap = 10), pairs = Vector((F1.R(4), F1.R(7))))
  private lazy val out = Pipeline.run(ctx, F1.fixture.frames)

  test("export: a row rejected by core validation -> METRIC_INVARIANT_VIOLATED and exit 4") {
    // one metric row corrupted: publicationCount 0 violates "P >= 1"
    val metrics = out.tables(Tables.MetricsT.name)
    val first =
      metrics.select("researcherId", "windowKey").orderBy("researcherId", "windowKey").first()
    val corrupted = metrics.withColumn(
      "publicationCount",
      when(
        col("researcherId") === first.getString(0) && col("windowKey") === first.getString(1),
        lit(0L)
      ).otherwise(col("publicationCount"))
    )
    val outDir = TestSpark.newDir("export-reject-").resolve("out").toString
    val res = scholarchain.spark.jobs.RunScope.run(
      Export.run(
        TestSpark.spark,
        ctx,
        outDir,
        out.tables + (Tables.MetricsT.name -> corrupted),
        out.violations,
        out.stageCounts,
        out.windowDefinitions,
        ListingBudget.forRun()
      )
    )
    assertEquals(res.checks(Tables.MetricsT.name).rejected, 1L)
    assertEquals(res.integrityRows, 1L)
    val iv = TestSpark.spark.read
      .parquet(s"$outDir/run_id=${ctx.runId}/${Tables.IntegrityViolationT.name}")
      .collect()
      .toVector
    assertEquals(iv.map(_.getAs[String]("code")), Vector("METRIC_INVARIANT_VIOLATED"))
    // v2: cause export.rows-rejected, scope = the table, no subject
    assertEquals(
      iv.map(r =>
        (r.getAs[String]("cause"), r.getAs[String]("scope"), r.getAs[String]("subjectId"))
      ),
      Vector(("export.rows-rejected", Tables.MetricsT.name, null))
    )
    assertEquals(
      res.violationsByCode,
      Vector(ViolationCodeCount("METRIC_INVARIANT_VIOLATED", 1, 1))
    )
    val g = RunCollaborationAnalysis.gate(
      res.violationsByCode,
      out.reconciliation,
      res.checks.values.map(_.rejected).sum
    )
    assertEquals(
      g.reasons,
      Vector(
        "integrity violation METRIC_INVARIANT_VIOLATED: 1 rows, 1 occurrences",
        "rows rejected by core validation"
      )
    )
    assertEquals(RunCollaborationAnalysis.exitCode(g), 4)
  }

  test("a clean run has no integrity violation and every window is COMPLETE and converged") {
    val v = out.violations.collect().toVector
    assertEquals(v.map(r => (r.getAs[String]("code"), r.getAs[String]("detail"))), Vector.empty)
    assert(out.coverage.forall(_.complete))
    assert(out.components.values.forall(_.converged))
    assert(out.kcore.values.forall(_.converged))
    assert(out.communities.values.forall(_.status == CommunityStatus.CONVERGED))
    assertEquals(out.reconciliation.status.toString, "RECONCILED")
    assertEquals(out.reconciliation.distinctPairSetsEqual, true)
    assertEquals(
      (out.reconciliation.unexplainedRepeatedCandidates, out.reconciliation.danglingCandidates),
      (0L, 0L)
    )
    val g =
      RunCollaborationAnalysis.gate(Export.violationSummary(out.violations), out.reconciliation, 0)
    assertEquals((g.passed, RunCollaborationAnalysis.exitCode(g)), (true, 0))
  }

  test(
    "repair-01 minor 7: one injected dangling row per analytics reference -> one violation each"
  ) {
    import org.apache.spark.sql.functions.array
    val researcher = Ids.r(99)
    def dangling(target: String): String = target match
      case "researcher_node"   => researcher
      case "component_summary" => "component:dangling"
      case "community"         => "community:dangling"
      case _                   => "coauthor-edge:dangling"
    val scalar = Invariants.References.drop(19) ++ Invariants.StructureReferences
    val injections = scalar.map((t, c, target, _) => (t, c, dangling(target), false)) ++
      Invariants.ArrayReferences.map((t, c, target, _) => (t, c, dangling(target), true))
    assertEquals(injections.size, 13)
    val broken = injections.groupBy(_._1).map { (table, cols) =>
      val base = out.tables(table)
      // an empty table (for example cross_community_edge) gets an all-null seed row
      val seed =
        if !base.isEmpty then base.limit(1)
        else
          TestSpark.spark
            .range(1)
            .select(base.schema.fields.toSeq.map(f => lit(null).cast(f.dataType).as(f.name))*)
      val rows = cols.map { (_, c, v, isArray) =>
        val value = if isArray then array(lit(v)) else lit(v)
        seed.withColumn(c, value.cast(base.schema(c).dataType))
      }
      table -> rows.foldLeft(base)(_.unionByName(_))
    }
    val v = Invariants
      .check(ctx, out.tables ++ broken)
      .collect()
      .toVector
      .map(r =>
        (
          r.getAs[String]("code"),
          r.getAs[String]("scope"),
          r.getAs[String]("subjectId"),
          r.getAs[Long]("count")
        )
      )
      .toSet
    assertEquals(
      v,
      injections.map((t, c, d, _) => ("DANGLING_ENDPOINT", s"$t.$c", d, 1L)).toSet
    )
    // the clean tables have none of them
    assertEquals(Invariants.check(ctx, out.tables).count(), 0L)
  }

  test("two injected dangling references are reported as two DANGLING_ENDPOINT violations") {
    val authored = out.tables(Tables.AuthoredEdgeT.name)
    val edges = out.tables(Tables.CoauthoredWithT.name)
    val broken = out.tables ++ Map(
      Tables.AuthoredEdgeT.name ->
        authored.unionByName(authored.limit(1).withColumn("workId", lit("dblp:conf/test/W77"))),
      Tables.CoauthoredWithT.name ->
        edges.unionByName(edges.limit(1).withColumn("researcherB", lit(Ids.r(99))))
    )
    val v = Invariants
      .check(ctx, broken)
      .collect()
      .toVector
      .map(r =>
        (
          r.getAs[String]("code"),
          r.getAs[String]("cause"),
          r.getAs[String]("scope"),
          r.getAs[String]("subjectId"),
          r.getAs[Long]("count")
        )
      )
      .toSet
    assertEquals(
      v,
      Set(
        (
          "DANGLING_ENDPOINT",
          "invariants.dangling-reference",
          "authored_edge.workId",
          "dblp:conf/test/W77",
          1L
        ),
        (
          "DANGLING_ENDPOINT",
          "invariants.dangling-reference",
          "coauthored_with.researcherB",
          Ids.r(99),
          1L
        )
      )
    )
    assert(broken(Tables.CoauthoredWithT.name).where(col("researcherB") === Ids.r(99)).count() == 1)
  }
