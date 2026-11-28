package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.{col, concat, lit}
import org.apache.spark.sql.types.{StringType, StructField, StructType}

import scholarchain.core.enums.{CommunityStatus, TemporalLimitation}
import scholarchain.core.model.{LargestComponentFlows, PairOverlap, PartitionComparison}
import scholarchain.core.model.PeerOverlap
import scholarchain.spark.jobs.*
import scholarchain.spark.output.{Tables, Validation}
import scholarchain.spark.schema.SparkSchemas

/** repair-01 job 9: component, community, bridge and coreness change between windows (core
  * researcher-structure-change-v1, window-partition-comparison-v1) on the hand fixture F3 (see
  * Fixtures.scala), with injected communities (exact hand values), with the label propagation of
  * the pipeline (checked against the core oracle `PartitionComparison.compare`), under a bijective
  * relabelling of every block, and with each kind of limitation.
  */
class TemporalStructureSuite extends SparkSuite:
  import F3.R

  private def spark = TestSpark.spark
  private val W1 = Params.Y2020.windowKey.value
  private val W2 = Params.Y2021.windowKey.value

  private final case class Graphs(
      ctx: AnalysisContext,
      collab: Collaboration.Result,
      comps: Components.Result,
      kcore: KCore.Result,
      adj: DataFrame
  )

  private def graphs(ctx: AnalysisContext, fx: scholarchain.spark.Fixture = F3.fixture): Graphs =
    val collab = Collaboration.run(ctx, Canonical.run(ctx, fx.frames), 0L)
    val adj = Graph.adjacency(collab.edges)
    val comps = Components.run(ctx, collab.nodes, collab.edges, adj, collab.completeness)
    val kcore = KCore.run(ctx, collab.nodes, adj, collab.completeness)
    Graphs(ctx, collab, comps, kcore, adj)

  private lazy val g = graphs(F3.ctx())

  private val AssignmentSchema = StructType(
    Seq(
      StructField("windowKey", StringType),
      StructField("researcherId", StringType),
      StructField("communityId", StringType),
      StructField("communityStatus", StringType),
      StructField("assignmentSource", StringType)
    )
  )

  /** Injected communities: 2020 X = {r1, r2, r3}, Y = {r4, r5, r6}, Z = {r7}; 2021 X' = {r1, r2,
    * r3}, Y' = {r4, r5, r6, r8}; all CONVERGED.
    */
  private lazy val injected: DataFrame =
    def rows(w: String, blocks: (String, Seq[Int])*) =
      blocks.flatMap((b, ms) =>
        ms.map(i => Row(w, R(i), s"community:$b", "CONVERGED", "INJECTED_FIXTURE"))
      )
    SparkSchemas.rowsToFrame(
      spark,
      rows(W1, "x1" -> Seq(1, 2, 3), "y1" -> Seq(4, 5, 6), "z1" -> Seq(7)) ++
        rows(W2, "x2" -> Seq(1, 2, 3), "y2" -> Seq(4, 5, 6, 8)),
      AssignmentSchema
    )

  private val converged = Map(W1 -> CommunityStatus.CONVERGED, W2 -> CommunityStatus.CONVERGED)

  private def structure(
      g: Graphs,
      componentMembership: DataFrame,
      assignment: DataFrame,
      communityStatus: Map[String, CommunityStatus]
  ): TemporalStructure.Result =
    val bridges = Bridges.run(g.ctx, assignment, g.adj, g.collab.completeness)
    TemporalStructure.run(
      g.ctx,
      componentMembership,
      assignment.select("windowKey", "researcherId", "communityId"),
      bridges,
      g.kcore.core.select("windowKey", "researcherId", "core"),
      g.comps.windowSummaries,
      communityStatus,
      g.kcore.status,
      g.collab.completeness
    )

  private lazy val injectedResult = structure(g, g.comps.membership, injected, converged)

  private def changeRows(r: TemporalStructure.Result): Map[String, Row] =
    r.changes.collect().toVector.map(x => x.getAs[String]("researcherId") -> x).toMap

  private def opt[A](x: Row, struct: String, field: String): Option[A] =
    val s = x.getAs[Row](struct)
    if s == null || s.isNullAt(s.fieldIndex(field)) then None else Some(s.getAs[A](field))

  private def change(x: Row, struct: String): (Option[Any], Option[Any], Option[Any]) =
    (opt[Any](x, struct, "earlier"), opt[Any](x, struct, "later"), opt[Any](x, struct, "delta"))

  private def peers(x: Row, struct: String): Option[PeerOverlap] =
    Option(x.getAs[Row](struct)).map { s =>
      def d(f: String) = if s.isNullAt(s.fieldIndex(f)) then None else Some(s.getAs[Double](f))
      PeerOverlap(
        s.getAs[Long]("earlier"),
        s.getAs[Long]("later"),
        s.getAs[Long]("retained"),
        d("retention"),
        d("jaccard")
      )
    }

  private def flag(x: Row, c: String): Option[Boolean] =
    if x.isNullAt(x.fieldIndex(c)) then None else Some(x.getAs[Boolean](c))

  test("F3, injected communities: component ARI 0, community ARI 1, flows and population") {
    val r = injectedResult
    assertEquals(r.comparisons.size, 1)
    val c = r.comparisons.head
    assertEquals((c.earlierWindowKey.value, c.laterWindowKey.value), (W1, W2))
    assertEquals(
      (
        c.researchersEarlier,
        c.researchersLater,
        c.researchersInBoth,
        c.researchersEntered,
        c.researchersLeft
      ),
      (7L, 7L, 6L, 1L, 1L)
    )
    assertEquals((c.comparable, c.limitations), (true, Vector.empty))
    // stayed r4, r5, r6 (largest in both); exited r1, r2, r3 (2021 largest is the K4)
    assertEquals(c.largestComponent, Some(LargestComponentFlows(3L, 0L, 3L)))
    assertEquals(c.componentPairs, Some(PairOverlap.of(15L, 6L, 6L, 6L)))
    assertEquals(c.componentPairs.flatMap(_.adjustedRandIndex), Some(0.0))
    assertEquals(c.communityPairs, Some(PairOverlap.of(6L, 6L, 6L, 6L)))
    assertEquals(c.communityPairs.flatMap(_.adjustedRandIndex), Some(1.0))
    // the core oracle over the same memberships
    val compE = (1 to 6).map(i => R(i) -> "a").toMap + (R(7) -> "b")
    val compL = (1 to 3).map(i => R(i) -> "c").toMap ++ Seq(4, 5, 6, 8).map(i => R(i) -> "d")
    val oracle = PartitionComparison.compare(compE, compL)
    assertEquals(c.componentPairs, Some(oracle.pairs))
    assertEquals(c.largestComponent, Some(oracle.largest))
    assertEquals(
      scholarchain.core.model.WindowPartitionComparison.validate(c),
      Vector.empty
    )
    assertEquals(
      r.counters.toMap,
      Map("structureChangeRows" -> 6L, "partitionComparisonRows" -> 1L)
    )
    val check = Validation.check(r.changes, Tables.ResearcherStructureChangeT)
    assertEquals(check.rejected, 0L, check.rejectSamples)
    val cmp = Validation.check(
      TemporalStructure.comparisonFrame(r, spark),
      Tables.WindowPartitionComparisonT
    )
    assertEquals(cmp.rejected, 0L, cmp.rejectSamples)
  }

  test("F3, injected communities: per-researcher values of r1, r3, r4 and r6") {
    val rows = changeRows(injectedResult)
    assertEquals(rows.keySet, (1 to 6).map(R).toSet) // N: r7 left, r8 entered
    val p = 1.0 - 5.0 / 9.0 // participation of a bridge end: 1 - ((2/3)^2 + (1/3)^2)
    val compPeers = Some(PeerOverlap.of(5L, 2L, 2L)) // 0.4 retention and Jaccard
    val commPeers = Some(PeerOverlap.of(2L, 2L, 2L))
    def check(
        i: Int,
        size: (Long, Long),
        largest: (Boolean, Boolean),
        cross: (Long, Long),
        pc: (Double, Double),
        core: (Long, Long)
    ) =
      val x = rows(R(i))
      assertEquals(
        change(x, "componentSize"),
        (Some(size._1), Some(size._2), Some(size._2 - size._1)),
        s"r$i"
      )
      assertEquals(
        (flag(x, "inLargestComponentEarlier"), flag(x, "inLargestComponentLater")),
        (Some(largest._1), Some(largest._2)),
        s"r$i"
      )
      assertEquals(peers(x, "componentPeers"), compPeers, s"r$i")
      assertEquals(peers(x, "communityPeers"), commPeers, s"r$i")
      assertEquals(
        change(x, "crossCommunityDegree"),
        (Some(cross._1), Some(cross._2), Some(cross._2 - cross._1)),
        s"r$i"
      )
      assertEquals(
        change(x, "neighbouringCommunities"),
        (Some(cross._1), Some(cross._2), Some(cross._2 - cross._1)),
        s"r$i"
      )
      val pcv = change(x, "participationCoefficient")
      assertEquals((pcv._1, pcv._2), (Some(pc._1), Some(pc._2)), s"r$i")
      assert(math.abs(pcv._3.get.asInstanceOf[Double] - (pc._2 - pc._1)) < 1e-12, s"r$i")
      assertEquals(
        change(x, "coreness"),
        (Some(core._1), Some(core._2), Some(core._2 - core._1)),
        s"r$i"
      )
      assertEquals(x.getAs[Boolean]("comparable"), true)
      assertEquals(x.getAs[String]("metricVersion"), Versions.StructureMetricVersion)
      assertEquals(x.getAs[String]("dataScope"), "SYNTHETIC_FIXTURE")
    check(1, (6L, 3L), (true, false), (0L, 0L), (0.0, 0.0), (2L, 2L))
    check(3, (6L, 3L), (true, false), (1L, 0L), (p, 0.0), (2L, 2L))
    check(4, (6L, 4L), (true, true), (1L, 0L), (p, 0.0), (2L, 3L))
    check(6, (6L, 4L), (true, true), (0L, 0L), (0.0, 0.0), (2L, 3L))
  }

  test("ID invariance: a bijective relabelling of every component and community -> same output") {
    val relabelled = structure(
      g,
      g.comps.membership.withColumn("componentId", concat(lit("relabel:"), col("componentId"))),
      injected.withColumn("communityId", concat(lit("q"), col("communityId"))),
      converged
    )
    def lines(df: DataFrame) =
      df.toJSON.collect().toVector.sorted
    assertEquals(lines(relabelled.changes), lines(injectedResult.changes))
    assertEquals(relabelled.comparisons, injectedResult.comparisons)
  }

  test("pipeline (label propagation) on F3: community comparison equals the core oracle") {
    val ctx = F3.ctx()
    val out = Pipeline.run(ctx, F3.fixture.frames)
    assert(out.communities.values.forall(_.status == CommunityStatus.CONVERGED), out.communities)
    def membership(w: String) = out
      .tables(Tables.CommunityMembershipT.name)
      .where(col("windowKey") === w)
      .collect()
      .toVector
      .map(x => x.getAs[String]("researcherId") -> x.getAs[String]("communityId"))
      .toMap
    val oracle = PartitionComparison.compare(membership(W1), membership(W2))
    val cmp = out
      .tables(Tables.WindowPartitionComparisonT.name)
      .collect()
      .toVector
    assertEquals(cmp.size, 1)
    val row = cmp.head
    def pair(s: String) =
      val p = row.getAs[Row](s)
      (p.getAs[Long]("earlier"), p.getAs[Long]("later"), p.getAs[Long]("retained"))
    assertEquals(
      pair("communityPairs"),
      (oracle.pairs.earlier, oracle.pairs.later, oracle.pairs.retained)
    )
    val ari = row.getAs[Row]("communityPairs")
    val ariValue =
      if ari.isNullAt(ari.fieldIndex("adjustedRandIndex")) then None
      else Some(ari.getAs[Double]("adjustedRandIndex"))
    assertEquals(ariValue, oracle.pairs.adjustedRandIndex)
    assertEquals(pair("componentPairs"), (15L, 6L, 6L))
    val changes = out
      .tables(Tables.ResearcherStructureChangeT.name)
      .collect()
      .toVector
      .map(x => x.getAs[String]("researcherId") -> peers(x, "communityPeers"))
      .toMap
    assertEquals(changes, oracle.peers.map((k, v) => k -> Some(v)))
    val counters = out.stageCounts
      .filter(_.stage == Steps.TemporalStructure)
      .map(s => s.counter -> s.value)
      .toMap
    assertEquals(counters, Map("structureChangeRows" -> 6L, "partitionComparisonRows" -> 1L))
    Seq(Tables.ResearcherStructureChangeT, Tables.WindowPartitionComparisonT).foreach { t =>
      val c = Validation.check(out.tables(t.name), t)
      assertEquals(c.rejected, 0L, c.rejectSamples)
    }
  }

  test(
    "limitations: overlapping windows (all known years vs 2021) -> not comparable, no overlaps"
  ) {
    val ctx = F3.ctx(windows = Vector(Params.AllKnown, Params.Y2021))
    val gg = graphs(ctx)
    val comm =
      Communities.run(ctx, gg.collab.nodes, gg.collab.edges, gg.adj, gg.collab.completeness)
    val r = structure(
      gg,
      gg.comps.membership,
      Bridges.assignmentOf(comm),
      comm.outcome.map((w, o) => w -> o.status)
    )
    val c = r.comparisons.head
    assertEquals(c.comparable, false)
    assertEquals(
      c.limitations.toSet,
      Set(TemporalLimitation.DIFFERENT_WIDTH, TemporalLimitation.OVERLAPPING_WINDOWS)
    )
    assertEquals((c.largestComponent, c.componentPairs, c.communityPairs), (None, None, None))
    val x = changeRows(r)(R(4))
    assertEquals(peers(x, "componentPeers"), None)
    assertEquals(change(x, "componentSize")._3, None) // values present, no delta
    assert(change(x, "componentSize")._1.nonEmpty && change(x, "componentSize")._2.nonEmpty)
    assertEquals(x.getAs[Boolean]("comparable"), false)
    val check = Validation.check(r.changes, Tables.ResearcherStructureChangeT)
    assertEquals(check.rejected, 0L, check.rejectSamples)
  }

  test("limitations: F1 with the capped 2021 window -> INCOMPLETE_GRAPH") {
    val ctx = Params.ctx(Params.params(windows = Vector(Params.Y2020, Params.Y2021)))
    val gg = graphs(ctx, F1.fixture)
    val comm =
      Communities.run(ctx, gg.collab.nodes, gg.collab.edges, gg.adj, gg.collab.completeness)
    val r = structure(
      gg,
      gg.comps.membership,
      Bridges.assignmentOf(comm),
      comm.outcome.map((w, o) => w -> o.status)
    )
    val c = r.comparisons.head
    assertEquals(
      (c.comparable, c.limitations),
      (false, Vector(TemporalLimitation.INCOMPLETE_GRAPH))
    )
    assertEquals(c.componentPairs, None)
    val check = Validation.check(r.changes, Tables.ResearcherStructureChangeT)
    assertEquals(check.rejected, 0L, check.rejectSamples)
  }

  test("limitations: componentCap = 1 -> UNCONVERGED_INPUT, no component sizes") {
    val gg = graphs(F3.ctx(componentCap = 1))
    assert(gg.comps.status.values.forall(!_.converged), gg.comps.status)
    val r = structure(gg, gg.comps.membership, injected, converged)
    val c = r.comparisons.head
    assertEquals(c.limitations, Vector(TemporalLimitation.UNCONVERGED_INPUT))
    assertEquals(c.comparable, false)
    val x = changeRows(r)(R(1))
    assertEquals(change(x, "componentSize"), (None, None, None))
    assertEquals(
      (flag(x, "inLargestComponentEarlier"), flag(x, "inLargestComponentLater")),
      (None, None)
    )
    assertEquals(peers(x, "componentPeers"), None)
    assertEquals(peers(x, "communityPeers"), None)
    val check = Validation.check(r.changes, Tables.ResearcherStructureChangeT)
    assertEquals(check.rejected, 0L, check.rejectSamples)
  }

  test(
    "pair specifications: only earlier.startYear < later.startYear pairs; order of limitations"
  ) {
    val ctx = F3.ctx(windows = Vector(Params.Y2021, Params.AllKnown, Params.Y2020))
    val specs = TemporalStructure.pairSpecs(
      ctx,
      Map(),
      Map(),
      Map(Params.Y2021.windowKey.value -> CommunityStatus.CAP_REACHED)
    )
    assertEquals(
      specs.map(s => (s.earlier.value, s.later.value)).toSet,
      Set(
        (Params.Y2020.windowKey.value, W2),
        (Params.AllKnown.windowKey.value, W2)
      )
    )
    val plain = specs.find(_.earlier.value == Params.Y2020.windowKey.value).get
    assertEquals(plain.limitations, Vector(TemporalLimitation.UNCONVERGED_INPUT))
  }
