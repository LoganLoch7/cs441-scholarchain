package scholarchain.spark

import org.apache.spark.sql.DataFrame

import scholarchain.core.model.{ComponentWindowSummary, GraphCoverage, PairReconciliation}
import scholarchain.core.model.{StageCount, WindowDefinition}
import scholarchain.spark.io.InputFrames
import scholarchain.spark.jobs.*
import scholarchain.spark.output.Tables
import scholarchain.spark.schema.SparkSchemas

/** Runs jobs 1-10 over decoded inputs and returns every output table (not yet validated or written;
  * `authorship_affiliation` only when the inputs carry the `--er-link-run` upstream frames), the
  * pre-export integrity violations (graph-integrity-violation-v2, one row per producer occurrence;
  * [[output.Export]] aggregates identical keys) and the stage counters. Pure with respect to the
  * file system (export is [[output.Export]]); tests call it with synthetic frames. Fails
  * (exception) when the reconciliation cause totals disagree with the pair-reconciliation-v1 record
  * ([[jobs.Integrity.checkReconciliation]]).
  */
object Pipeline:
  final case class Output(
      tables: Map[String, DataFrame],
      violations: DataFrame,
      stageCounts: Vector[StageCount],
      coverage: Vector[GraphCoverage],
      windowDefinitions: Vector[WindowDefinition],
      reconciliation: PairReconciliation,
      components: Map[String, IterationStatus],
      kcore: Map[String, IterationStatus],
      communities: Map[String, Communities.WindowOutcome],
      topicSupport: DataFrame,
      componentWindows: Vector[ComponentWindowSummary] = Vector.empty
  )

  def run(ctx: AnalysisContext, in: InputFrames): Output =
    val spark = in.workLines.sparkSession
    val canonical = Canonical.run(ctx, in)
    val enrichment = Enrichment.run(ctx, in, canonical)
    // --er-link-run only: authorship-affiliation-v1 (core contracts; Upstream)
    val upstream = in.upstream.map(u =>
      Upstream.affiliations(ctx, in, u, enrichment.tables(Tables.InstitutionT.name))
    )
    val dupRemoved = canonical.counters.toMap.getOrElse("duplicateWorkLinesRemoved", 0L)
    val collab = Collaboration.run(ctx, canonical, dupRemoved)
    val recon = Reconciliation.run(ctx, in.candidates, canonical, collab.pairs)
    val adj = Graph.adjacency(collab.edges)
    val comps = Components.run(ctx, collab.nodes, collab.edges, adj, collab.completeness)
    val kcore = KCore.run(ctx, collab.nodes, adj, collab.completeness)
    val comm = Communities.run(ctx, collab.nodes, collab.edges, adj, collab.completeness)
    // cut: the bridge table is reused (export and both sides of the job-9 structure comparison)
    val bridges = Bridges
      .run(ctx, Bridges.assignmentOf(comm), adj, collab.completeness)
      .transform(Common.cut)
    val (pathEvidence, pathCounters) =
      Paths.evidence(ctx, collab.nodes, adj, comps, collab.completeness)
    val (pathStats, pathViolations) =
      Paths.statistics(ctx, collab.nodes, adj, comps, collab.completeness)
    val metrics = collab.tables(Tables.MetricsT.name)
    val deltas = Temporal.deltas(ctx, metrics, collab.completeness)
    val (additivityViolations, additivityCounters) =
      Temporal.additivity(ctx, metrics, collab.coverage)
    // job 9 structure (repair-01): component, community, bridge and coreness change
    val kcoreState =
      kcore.core.select("windowKey", "researcherId", "core").transform(Common.cut)
    val structure = TemporalStructure.run(
      ctx,
      comps.membership,
      comm.membership,
      bridges,
      kcoreState,
      comps.windowSummaries,
      comm.outcome.map((w, o) => w -> o.status),
      kcore.status,
      collab.completeness
    )
    // job 10: researcher and work summaries (unchanged) plus community and path summaries
    val summaries = Summaries
      .all(
        ctx,
        metrics,
        canonical.researchers,
        canonical.tables(Tables.WorkNodeT.name),
        comm.tables(Tables.CommunityT.name),
        comm.membership,
        collab.edges,
        pathEvidence
      )
      .transform(Common.keep)
    val summaryCounters = Summaries.counters(summaries)

    // comm.violations: one COMMUNITY_UNCONVERGED row per window that did not converge (HA2)
    val driverViolations = collab.violations ++ comps.violations ++ kcore.violations ++
      comm.violations ++ pathViolations ++ additivityViolations
    val violations = canonical.violations
      .unionByName(recon.violations)
      .unionByName(
        SparkSchemas.recordsToFrame(spark, driverViolations, Tables.IntegrityViolationT.schema)
      )
    // the reconciliation cause totals must equal the pair-reconciliation-v1 counts (fail closed)
    Integrity.checkReconciliation(violations, recon.record)

    def stage(name: String, cs: Vector[(String, Long)]) =
      cs.map((c, v) => Common.stageCount(ctx, name, c, None, v))
    val iterationCounts = comps.status.toVector.sortBy(_._1).map { (w, s) =>
      Common.stageCount(ctx, Steps.Components, "iterations", Some(w), s.iterations.toLong)
    } ++ kcore.status.toVector.sortBy(_._1).map { (w, s) =>
      Common.stageCount(ctx, Steps.KCore, "iterations", Some(w), s.iterations.toLong)
    } ++ comm.outcome.toVector.sortBy(_._1).map { (w, o) =>
      Common.stageCount(ctx, Steps.Communities, "iterations", Some(w), o.iterations.toLong)
    }
    val stageCounts = stage(Steps.Canonical, canonical.counters) ++
      stage(Steps.Enrichment, enrichment.counters) ++
      upstream.fold(Vector.empty[StageCount])(u => stage(Steps.Enrichment, u.counters)) ++
      collab.counters.map((c, w, v) => Common.stageCount(ctx, Steps.Collaboration, c, w, v)) ++
      stage(Steps.Reconciliation, recon.counters) ++
      stage(Steps.Paths, pathCounters) ++
      stage(Steps.Temporal, additivityCounters) ++
      iterationCounts ++
      // repair-01 (appended): job 4 window structure (CONVERGED windows), job 9 structure rows,
      // job 10 summaries per document type
      Components
        .windowCounters(comps.windowSummaries)
        .map((c, w, v) => Common.stageCount(ctx, Steps.Components, c, Some(w), v)) ++
      stage(Steps.TemporalStructure, structure.counters) ++
      stage(Steps.Summaries, summaryCounters)

    val tables: Map[String, DataFrame] =
      canonical.tables ++ enrichment.tables ++ collab.tables ++ comps.tables ++ comm.tables ++
        Map(
          Tables.KCoreT.name -> kcore.table,
          Tables.BridgeMeasureT.name -> bridges,
          Tables.PathEvidenceT.name -> pathEvidence,
          Tables.PathStatisticsT.name -> pathStats,
          Tables.TemporalDeltaT.name -> deltas,
          Tables.SemanticSummaryT.name -> summaries,
          Tables.WindowDefinitionT.name -> SparkSchemas.recordsToFrame(
            spark,
            collab.windowDefinitions,
            Tables.WindowDefinitionT.schema
          ),
          Tables.GraphCoverageT.name -> SparkSchemas.recordsToFrame(
            spark,
            collab.coverage,
            Tables.GraphCoverageT.schema
          ),
          Tables.PairReconciliationT.name -> SparkSchemas.recordsToFrame(
            spark,
            Vector(recon.record),
            Tables.PairReconciliationT.schema
          ),
          Tables.ResearcherStructureChangeT.name -> structure.changes,
          Tables.WindowPartitionComparisonT.name -> TemporalStructure.comparisonFrame(
            structure,
            spark
          )
        ) ++ upstream.map(u => Tables.AuthorshipAffiliationT.name -> u.table)
    Output(
      tables,
      violations.unionByName(Invariants.check(ctx, tables)),
      stageCounts,
      collab.coverage,
      collab.windowDefinitions,
      recon.record,
      comps.status,
      kcore.status,
      comm.outcome,
      enrichment.topicSupport,
      comps.windowSummaries
    )
