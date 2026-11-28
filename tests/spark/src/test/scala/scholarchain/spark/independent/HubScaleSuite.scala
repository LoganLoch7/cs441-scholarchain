package scholarchain.spark.independent

import scala.jdk.CollectionConverters.*

import org.apache.spark.SparkException
import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.{col, concat, lit, sha2}

import scholarchain.spark.RunCollaborationAnalysis

import ScaleOracle.Violation

/** HA6 bounded HUB runs ([[HubFixture]], D = 2000 co-authors of one hub, E = 3000 evidence records
  * on ONE affiliated_with edge, T = 4 triangles), through the public entry point in the shared
  * session (local[2], spark.driver.maxResultSize = 1m):
  *   - `hub-ok` (community cap 10, default K = 8): preconditions from the independent oracles, exit
  *     0 and gate passed, export-manifest-v2 / _checksums / file sets / input labels verified and
  *     logical-content-v2 recomputed by [[ExportEvidence]]; the hub's degree, coreness, community
  *     and component, every k-core row, community group, component group, coauthored_with edge and
  *     the hub's metric row equal the oracle; the hub edge's evidenceCount, K representatives and
  *     evidence-set digest, every graph-edge-v2 row and the COMPLETE side table equal the oracle;
  *     driver safety (local[2], maxResultSize 1m, no automatic broadcast, a plain collect of a
  *     large frame fails, streamed reads stay within the bound);
  *   - `hub-cap2` (failure path: community cap 2, K = 32): label propagation cannot converge within
  *     the cap, so exactly one COMMUNITY_UNCONVERGED row with the exact HA2 detail, the exact gate
  *     reason and exit 4; the evidence outputs are still exact with K = 32.
  *
  * Rows of graph-sized tables are streamed partition by partition (at most ~500 rows per job),
  * never collected whole, so every read respects the 1m bound. Expected runtime: two full runs of a
  * 2001-node graph plus the evidence checks; a few minutes on local[2] (estimate, not measured).
  */
class HubScaleSuite extends IndependentSparkSuite:
  private val spec: HubFixture.Spec = HubFixture.Default
  private val okParams: Fixtures.Params = HubFixture.params(communityCap = 10)
  private val capParams: Fixtures.Params =
    HubFixture.params(communityCap = 2, representativeLimit = Some(32))

  private lazy val generated: HubFixture.Generated = HubFixture.generate(spec)
  private lazy val expected: HubFixture.Expected = HubFixture.expected(generated, okParams)
  private lazy val capExpected: HubFixture.Expected = HubFixture.expected(generated, capParams)

  private lazy val hubRun: RunOutput =
    runAnalysis(generated.fixture, okParams, "hub-ok", Fixtures.runId(6801L))
  private lazy val capRun: RunOutput =
    runAnalysis(generated.fixture, capParams, "hub-cap2", Fixtures.runId(6802L))
  private lazy val hubLogical = ExportEvidence.logicalProblems(hubRun)

  private def hub: String = HubFixture.hub
  private def windowKey: String = HubFixture.All.key

  /** Every row of `df`, streamed partition by partition (at most ~500 rows per job). */
  private def stream(df: DataFrame): Vector[Row] =
    val n = df.count()
    val parts = math.max(1L, (n + 499L) / 500L).toInt
    df.repartition(parts).toLocalIterator().asScala.toVector

  private def windowFrame(run: RunOutput, table: String): DataFrame =
    run.table(table).where(col("windowKey") === windowKey)

  // ---------------------------------------------------------------- preconditions (oracle only)

  test("HUB preconditions: the independent oracles agree on degree, k-core, LPA and evidence") {
    val e = expected
    val g = e.graph
    // (a) high degree: the hub co-authors with every leaf and is the unique maximum
    assertEquals(g.nodes.size, spec.degree + 1)
    assertEquals(e.hubDegree, spec.degree)
    assertEquals(e.maxDegree, spec.degree)
    assertEquals(g.nodes.filter(v => g.degree(v) == e.maxDegree), Vector(hub))
    assertEquals(g.edgeCount, spec.degree + spec.triangles)
    assertEquals(e.hubWeightedDegree, (spec.degree + 2 * spec.triangles).toLong)
    assertEquals(e.outcome.complete, true)
    // coreness: two independent implementations; hub and the 2T triangle leaves are the 2-core
    assertEquals(e.coreness, Oracle.coreness(g))
    val twoCore = if spec.triangles > 0 then 1 + 2 * spec.triangles else 0
    assertEquals(e.coreness(hub), if spec.triangles > 0 then 2 else 1)
    assertEquals(e.coreness.values.count(_ == 2), twoCore)
    assertEquals(e.kcoreIterations.converged, true)
    assertEquals(e.kcoreIterations.values, e.coreness)
    // components: one component, converged
    assertEquals(e.componentIterations.converged, true)
    assertEquals(e.components.values.toSet, Set(hub))
    // LPA, both formulations: CONVERGED at update 3 (cap 10); CAP_REACHED at 2 (cap 2)
    Vector(okParams -> e, capParams -> capExpected).foreach { (p, ex) =>
      val h = Oracle.labelPropagation(g, p.selfWeight, p.communityCap, p.lookback)
      assertEquals(
        (h.status, h.iterations, h.labels),
        (ex.lpa.status, ex.lpa.iterations, ex.lpa.labels)
      )
    }
    assertEquals((e.lpa.status, e.lpa.iterations), ("CONVERGED", 3))
    assertEquals(e.hubCommunity.size, spec.degree + 1)
    assertEquals((capExpected.lpa.status, capExpected.lpa.iterations), ("CAP_REACHED", 2))
    // reconciliation and gates
    assertEquals(e.recon.status, "RECONCILED")
    assertEquals(e.violations, Vector.empty)
    assertEquals(e.gateReasons, Vector.empty)
    assertEquals(
      capExpected.gateReasons,
      Vector("integrity violation COMMUNITY_UNCONVERGED: 1 rows, 1 occurrences")
    )
    // (b) many evidence records on ONE edge; the other two edges and no edge to ROR Z
    val x = HubFixture.institutionId(HubFixture.RorX)
    val y = HubFixture.institutionId(HubFixture.RorY)
    assertEquals(e.affiliation.keySet, Set((hub, x), (HubFixture.leaf(1), x), (hub, y)))
    assertEquals(e.hubEvidence.size, spec.evidence)
    assertEquals(e.affiliation((HubFixture.leaf(1), x)).size, 3)
    val extra = HubFixture.evidenceId(HubFixture.hubExtraOrcid(spec))
    assertEquals(e.affiliation((hub, y)), Vector(extra))
    assertEquals(e.sideTableRows, spec.evidence + 4)
    assertEquals(e.institutions, Vector(x, y))
    // the K smallest are the first K hub iDs (fixed-width numbering), for K = 8 and 32
    def firstIds(k: Int) =
      (1 to math.min(k, spec.evidence)).toVector.map(i => HubFixture.evidenceId(Fixtures.orcid(i)))
    Vector(8, 32).foreach { k =>
      assertEquals(ScaleOracle.representatives(e.hubEvidence, k), firstIds(k))
    }
    // the digest is order-independent and changes with one more evidence ID
    val digest = ScaleOracle.evidenceSet(e.hubEvidence)
    assertEquals(ScaleOracle.evidenceSet(e.hubEvidence.reverse), digest)
    val unmatched = HubFixture.evidenceId(HubFixture.unmatchedOrcid(spec))
    assertNotEquals(ScaleOracle.evidenceSet(e.hubEvidence :+ unmatched), digest)
  }

  // ---------------------------------------------------------------- successful run and export

  test("HUB run: exit 0, gate passed, no integrity row, community status equals the oracle") {
    val run = hubRun
    assertEquals(run.exitCode, 0, run.gateReasons.mkString("; "))
    assertEquals(run.gatePassed, true)
    assertEquals(run.gateReasons, expected.gateReasons)
    assertEquals(run.table("integrity_violation").count(), 0L)
    assertEquals(run.communityStatus(windowKey), expected.lpa.status)
    assertEquals(run.completeness(windowKey), "COMPLETE")
  }

  test("HUB export: manifest v2, _checksums, file sets, input labels and logical-content-v2") {
    assertEquals(ExportEvidence.fileProblems(hubRun), Vector.empty)
    assertEquals(ExportEvidence.inputProblems(hubRun), Vector.empty)
    val (problems, tables) = hubLogical
    assertEquals(problems, Vector.empty)
    // repair-01: the 34 earlier tables plus the three structure tables (exact set and order are
    // checked by logicalProblems)
    assertEquals(tables.size, 37)
    assertEquals(tables.keySet, ExportEvidence.Codecs.keySet)
    val e = expected
    assertEquals(tables("affiliated_with")._1, e.affiliation.size.toLong)
    assertEquals(tables("affiliated_with_evidence")._1, e.sideTableRows.toLong)
    assertEquals(tables("institution")._1, e.institutions.size.toLong)
    assertEquals(tables("coauthored_with")._1, e.graph.edgeCount.toLong)
    assertEquals(tables("k_core")._1, e.graph.nodes.size.toLong)
    assertEquals(tables("researcher_node")._1, e.graph.nodes.size.toLong)
    Vector("affiliated_with", "affiliated_with_evidence", "institution").foreach { t =>
      assertEquals(hubRun.exportTable(t)("rowCount").num.toLong, tables(t)._1, t)
    }
    val p = hubRun.runManifest("parameters")
    assertEquals(p("spark.logicalContentDigestVersion").str, "logical-content-v2")
    assertEquals(p("spark.inputChecksumAlgorithm").str, "file-set-sha256-v1")
    assertEquals(p("spark.edgeEvidenceRepresentativeLimit").str, "8")
    assertEquals(hubRun.exportTable("affiliated_with")("schemaVersion").str, "graph-edge-v2")
    assertEquals(
      hubRun.exportTable("affiliated_with_evidence")("schemaVersion").str,
      "graph-edge-evidence-v1"
    )
  }

  test("HUB repair-01: one component of D + 1 researchers; descriptors bound to the export") {
    assertEquals(StructureEvidence.componentWindowProblems(hubRun), Vector.empty)
    val (rows, rejected) = StructureEvidence.records(hubRun, "component_window_summary")
    assertEquals(rejected, Vector.empty)
    val n = (spec.degree + 1).toLong
    val got = rows.map { r =>
      (
        r("windowKey").str,
        r("componentStatus").str,
        Vector(
          "researcherCount",
          "componentCount",
          "largestComponentSize",
          "largestComponentCount",
          "singletonResearcherCount"
        ).map(k => StructureEvidence.optLong(r, k))
      )
    }
    // the oracle: every node in the hub's component (precondition test)
    assertEquals(got, Vector((windowKey, "CONVERGED", Vector(n, 1L, n, 1L, 0L).map(Option(_)))))
    val fraction = StructureEvidence.optDouble(rows.head, "largestComponentFraction")
    assert(StructureEvidence.closeOpt(fraction, Some(1.0)), fraction.toString)
    assertEquals(StructureEvidence.temporalStructureProblems(hubRun), Vector.empty)
    assertEquals(StructureEvidence.handoffProblems(hubRun), Vector.empty)
  }

  // ---------------------------------------------------------------- (a) the high-degree hub

  test("HUB graph: degree, coreness, community and component of every node equal the oracle") {
    val e = expected
    val g = e.graph
    val kc = stream(windowFrame(hubRun, "k_core").select("researcherId", "coreness", "degree"))
      .map(x => R.str(x, "researcherId") -> (R.lng(x, "coreness"), R.lng(x, "degree")))
    assertEquals(kc.size, g.nodes.size)
    val oracleCore = g.nodes.map(v => v -> (e.coreness(v).toLong, g.degree(v).toLong)).toMap
    assertEquals(kc.toMap, oracleCore)
    assertEquals(kc.toMap.get(hub), Some((e.coreness(hub).toLong, spec.degree.toLong)))
    // communities: every node, groups equal the oracle's, the hub's community holds every node
    val members = stream(
      windowFrame(hubRun, "community_membership").select("researcherId", "communityId", "status")
    )
    assertEquals(members.size, g.nodes.size)
    members.foreach(x => assertEquals(R.str(x, "status"), e.lpa.status))
    val groups = members.groupBy(x => R.str(x, "communityId")).values
    assertEquals(
      groups.map(_.map(x => R.str(x, "researcherId")).sorted).toSet,
      e.lpa.communities
    )
    val hubCommunity =
      members.filter(x => R.str(x, "researcherId") == hub).map(R.str(_, "communityId"))
    assertEquals(hubCommunity.size, 1)
    assertEquals(
      members.count(x => R.str(x, "communityId") == hubCommunity.head),
      e.hubCommunity.size
    )
    val community = stream(windowFrame(hubRun, "community"))
    assert(community.nonEmpty, "no community row")
    community.foreach { x =>
      assertEquals(
        (R.str(x, "status"), R.lng(x, "iterations"), R.lng(x, "iterationCap")),
        (e.lpa.status, e.lpa.iterations.toLong, okParams.communityCap.toLong)
      )
      assertEquals(R.lng(x, "cycleLookback"), okParams.lookback.toLong)
    }
    // components
    val comps = stream(
      windowFrame(hubRun, "component_membership").select("researcherId", "componentId")
    )
    assertEquals(comps.size, g.nodes.size)
    val compGroups = comps
      .groupBy(x => R.str(x, "componentId"))
      .values
      .map(_.map(x => R.str(x, "researcherId")).sorted)
      .toSet
    assertEquals(compGroups, e.components.groupBy(_._2).values.map(_.keys.toVector.sorted).toSet)
    // coauthored_with: every edge with weight, years and representatives
    val edges = stream(windowFrame(hubRun, "coauthored_with").drop("provenance"))
      .map(x => (R.str(x, "researcherA"), R.str(x, "researcherB")) -> Views.edge(x))
    assertEquals(edges.size, g.edgeCount)
    assertEquals(
      edges.toMap,
      e.outcome.edges.map((k, a) => k -> Views.edge(a, okParams.representativeLimit))
    )
    // the hub's metric row (publications D + T, D distinct co-authors, weighted degree D + 2T)
    val metric = stream(
      windowFrame(hubRun, "researcher_collaboration_metrics")
        .where(col("researcherId") === hub)
        .drop("provenance")
    )
    assertEquals(metric.size, 1)
    assertEquals(
      Views.metric(metric.head),
      Views.metric(e.outcome.metrics(hub), okParams.maximumTeamLimit)
    )
    assertEquals(R.lng(metric.head, "distinctResolvedCoauthors"), spec.degree.toLong)
  }

  // ---------------------------------------------------------------- (b) evidence on one edge

  /** Every graph-edge-v2 row of `run` against the oracle, with representative limit `k`. */
  private def assertEdges(run: RunOutput, e: HubFixture.Expected, k: Int): Unit =
    val rows = run.rows("affiliated_with")
    assertEquals(rows.size, e.affiliation.size)
    val byTuple = rows.map(x => (R.str(x, "fromId"), R.str(x, "toId")) -> x).toMap
    assertEquals(byTuple.keySet, e.affiliation.keySet)
    e.affiliation.foreach { case ((from, to), ids) =>
      val x = byTuple((from, to))
      val id = HubFixture.edgeId(from, to)
      assertEquals(R.str(x, "edgeId"), id)
      assertEquals(R.str(x, "edgeType"), HubFixture.EdgeType)
      assertEquals(R.optStr(x, "windowKey"), None)
      assertEquals(R.str(x, "policyVersion"), HubFixture.Policy)
      assertEquals(R.lng(x, "evidenceCount"), ids.size.toLong, "full count, never truncated")
      assertEquals(R.lng(x, "representativeLimit"), k.toLong)
      assertEquals(R.strs(x, "representativeEvidenceIds"), ScaleOracle.representatives(ids, k))
      assertEquals(R.str(x, "evidenceSetDigest"), ScaleOracle.evidenceSet(ids))
      assertEquals(R.str(x, "evidenceRef"), "graph-edge-evidence:" + id)
      val props = x.getAs[scala.collection.Map[String, String]]("properties")
      assertEquals(props.get("assertionBasis"), Some("ORCID_EMPLOYMENT_RECORD"))
      assertEquals(props.get("temporalScope"), Some("NOT_PUBLICATION_TIME"))
    }

  private type SideRow = (String, String, Option[String], String, String, String, Option[String])

  /** Every side-table row of `run` (streamed): edge, type, window, evidence ID, provenance. */
  private def sideRows(run: RunOutput): Vector[SideRow] =
    val df = run
      .table("affiliated_with_evidence")
      .select(
        col("edgeId"),
        col("edgeType"),
        col("windowKey"),
        col("evidenceId"),
        col("provenance.sourceType").as("pSource"),
        col("provenance.step").as("pStep"),
        col("provenance.supportRef").as("pSupport")
      )
    stream(df)
      .map { x =>
        (
          R.str(x, "edgeId"),
          R.str(x, "edgeType"),
          R.optStr(x, "windowKey"),
          R.str(x, "evidenceId"),
          R.str(x, "pSource"),
          R.str(x, "pStep"),
          R.optStr(x, "pSupport")
        )
      }
      .sortBy(_.toString)

  /** The side table the oracle predicts: one row per (edge, distinct evidence ID). */
  private def expectedSide(e: HubFixture.Expected): Vector[SideRow] =
    e.affiliation.toVector
      .flatMap { case ((from, to), ids) =>
        val id = HubFixture.edgeId(from, to)
        val support = Some(s"orcid-employment:$from|$to")
        val step = "spark.enrichment"
        ids.map(ev => (id, HubFixture.EdgeType, None, ev, "SCHOLARCHAIN", step, support))
      }
      .sortBy(_.toString)

  test("HUB edge: the E-evidence hub edge and every graph-edge-v2 row equal the oracle (K = 8)") {
    assertEdges(hubRun, expected, 8)
    val (from, to) = expected.hubEdge
    val row = hubRun
      .rows("affiliated_with")
      .find(x => R.str(x, "fromId") == from && R.str(x, "toId") == to)
      .getOrElse(fail("no hub edge row"))
    assertEquals(R.lng(row, "evidenceCount"), spec.evidence.toLong)
    assertEquals(
      R.strs(row, "representativeEvidenceIds"),
      (1 to 8).toVector.map(i => HubFixture.evidenceId(Fixtures.orcid(i)))
    )
  }

  test("HUB side table: all E + 4 rows, one per (edge, evidence ID), equal the oracle") {
    val got = sideRows(hubRun)
    assertEquals(got.size, expected.sideTableRows)
    assertEquals(got.distinct.size, got.size, "a (edge, evidence) row occurs twice")
    assertEquals(got, expectedSide(expected))
    val hubEdgeId = HubFixture.edgeId(expected.hubEdge._1, expected.hubEdge._2)
    assertEquals(got.count(_._1 == hubEdgeId), spec.evidence)
    val institutions = stream(hubRun.table("institution").select("institutionId"))
      .map(R.str(_, "institutionId"))
      .sorted
    assertEquals(institutions, expected.institutions)
  }

  // ---------------------------------------------------------------- driver safety

  test("HUB driver safety: local[2], maxResultSize 1m, no auto-broadcast, large collect fails") {
    val run = hubRun
    assertEquals(run.exitCode, 0, run.gateReasons.mkString("; "))
    val sc = spark.sparkContext
    assertEquals(sc.master, "local[2]")
    assertEquals(sc.getConf.get("spark.driver.maxResultSize"), "1m")
    // the entry point disables automatic broadcast joins unless the key is configured explicitly
    if !sys.props.contains(RunCollaborationAnalysis.AutoBroadcastKey) then
      assertEquals(spark.conf.get(RunCollaborationAnalysis.AutoBroadcastKey), "-1")
    // the hub run's side table widened by 16 SHA-256 hex digests per row (1 KiB of nearly
    // incompressible text per row): a plain collect exceeds the 1m bound and fails ...
    val digests = (0 until 16).map { i =>
      sha2(concat(col("evidenceId"), lit(s"#$i")), 256).as(s"h$i")
    }
    val wide = run.table("affiliated_with_evidence").select(digests*)
    val n = wide.count()
    assertEquals(n, expected.sideTableRows.toLong)
    assert(n * 16L * 64L > 2L * 1024L * 1024L, s"$n rows are too few for the collect check")
    val err = intercept[SparkException](wide.collect())
    assert(err.getMessage.contains("maxResultSize"), err.getMessage)
    // ... while the same frame streamed partition by partition stays within the bound
    assertEquals(stream(wide).size.toLong, n)
    // a bounded collect (the graph-edge-v2 rows) succeeds
    assertEquals(run.table("affiliated_with").collect().length, expected.affiliation.size)
  }

  // ---------------------------------------------------------------- failure path

  test("HUB failure: community cap 2 -> exactly one COMMUNITY_UNCONVERGED row, exit 4; K = 32") {
    val run = capRun
    val e = capExpected
    val p = capParams
    val row = Violation(
      "COMMUNITY_UNCONVERGED",
      "communities.unconverged",
      Some(windowKey),
      None,
      None,
      1L,
      Oracle.communityDetail(e.lpa.status, e.lpa.iterations, p.communityCap, p.lookback)
    )
    assertEquals(e.violations, Vector(row))
    val got = run.rows("integrity_violation").map { x =>
      Violation(
        R.str(x, "code"),
        R.str(x, "cause"),
        R.optStr(x, "windowKey"),
        R.optStr(x, "scope"),
        R.optStr(x, "subjectId"),
        R.lng(x, "count"),
        R.str(x, "detail")
      )
    }
    assertEquals(got, Vector(row), run.gateReasons.mkString("; "))
    assertEquals(run.gateReasons, e.gateReasons)
    assertEquals(run.gatePassed, false)
    assertEquals(run.exitCode, 4)
    assertEquals(run.communityStatus(windowKey), "CAP_REACHED")
    stream(windowFrame(run, "community")).foreach { x =>
      assertEquals(
        (R.str(x, "status"), R.lng(x, "iterations"), R.lng(x, "iterationCap")),
        ("CAP_REACHED", 2L, 2L)
      )
    }
    // the evidence outputs do not depend on communities: exact with K = 32
    assertEquals(run.runManifest("parameters")("spark.edgeEvidenceRepresentativeLimit").str, "32")
    assertEdges(run, e, 32)
    assertEquals(sideRows(run), expectedSide(e))
    // repair-01: a gate-failed run writes no consumer-handoff descriptor
    assertEquals(StructureEvidence.noHandoffProblems(run), Vector.empty)
  }
