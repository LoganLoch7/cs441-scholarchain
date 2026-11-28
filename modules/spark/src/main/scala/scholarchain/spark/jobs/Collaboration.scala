package scholarchain.spark.jobs

import org.apache.spark.sql.{Column, DataFrame}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.{DoubleType, LongType}

import scholarchain.core.enums.{GraphCompleteness, IntegrityCause}
import scholarchain.core.model.*
import scholarchain.core.time.{WindowInclusionRule, WindowKey}
import scholarchain.spark.{AnalysisContext, IdUdfs, Prov, Steps, Versions}
import scholarchain.spark.output.Tables
import scholarchain.spark.schema.SparkSchemas.conform

/** Jobs 2 and 3: windowed populations, COAUTHORED_WITH edges, the edge-support table, capped works,
  * graph coverage and researcher-collaboration-metrics-v1 with maximum-team-work-v1 (D1, D6, D7).
  *
  * Populations and formulas are exactly those of core [[CollaborationReference]] (the test oracle):
  *   - work population of a window: canonical works whose VALID year lies in it
  *     (valid-year-inclusive-v1); unknown-year works are in no window and are counted;
  *   - per work: R(w) distinct resolved researchers, U(w) distinct unresolved mentions;
  *   - a work with |R(w)| > maxPairExpansionTeamSize is CAPPED: it counts toward P, T, A, M but
  *     yields no pair; the window becomes INCOMPLETE_EXPANSION_CAP (coverage row, a capped-work
  *     row, an EXPANSION_CAP_INCOMPLETE violation, and the completeness gate fails);
  *   - edges from resolved researchers only, one per (canonical pair, window), weight = distinct
  *     uncapped works; representatives = the K code-point-smallest workIds (bounded by a row_number
  *     window, never by collecting the full list); full list in coauthor_edge_support.
  *
  * Shuffles: the work-researcher self-join on workId (bounded by C(cap, 2) per work), groupBy
  * (windowKey, A, B), a row_number window per edge and per (researcher, window), groupBy
  * (windowKey, researcherId), the endpoint aggregation for C and W. The window frame (configured
  * windows) and the completeness frame are tiny and broadcast. Cached: workWindows, pairs, support,
  * edges, metric rows. Driver: one row per window (coverage aggregates).
  */
object Collaboration:
  final case class Result(
      workWindows: DataFrame,
      pairs: DataFrame,
      edges: DataFrame,
      nodes: DataFrame,
      completeness: Map[String, GraphCompleteness],
      coverage: Vector[GraphCoverage],
      windowDefinitions: Vector[WindowDefinition],
      tables: Map[String, DataFrame],
      violations: Vector[IntegrityViolationV2],
      counters: Vector[(String, Option[String], Long)]
  )

  private def pairsOf(r: Column): Column =
    (r.cast(LongType) * (r.cast(LongType) - 1) / 2).cast(LongType)

  def run(
      ctx: AnalysisContext,
      canonical: Canonical.Result,
      duplicateWorkLinesRemoved: Long
  ): Result =
    require(
      ctx.params.windows.forall(_.inclusionRule == WindowInclusionRule.VALID_YEAR_INCLUSIVE_V1),
      "only valid-year-inclusive-v1 windows are implemented"
    )
    val spark = canonical.works.sparkSession
    val cap = ctx.params.maxPairExpansionTeamSize
    val k = ctx.params.representativeWorkLimit
    val policy = lit(Versions.Policy)
    val teams = canonical.teams
    val wr = canonical.workResearchers
    val windows = Common.windowsFrame(spark, ctx)

    val workWindows = teams
      .where(col("year").isNotNull)
      .select("workId", "year")
      .join(
        broadcast(windows),
        col("year") >= col("startYear") && col("year") <= col("endYear")
      )
      .select("windowKey", "workId", "year")
      .transform(Common.cut)

    // resolved pairs of uncapped works (all years; reconciliation and windows both use it)
    val uncapped = teams.where(col("resolvedTeam") <= cap).select("workId")
    val wrUncapped = wr.join(uncapped, Seq("workId"), "left_semi")
    val pairs = wrUncapped
      .as("x")
      .join(
        wrUncapped.as("y"),
        col("x.workId") === col("y.workId") && col("x.researcherId") < col("y.researcherId")
      )
      .select(
        col("x.workId").as("workId"),
        col("x.researcherId").as("researcherA"),
        col("y.researcherId").as("researcherB")
      )
      .transform(Common.cut)

    val edgeKeys = Seq("windowKey", "researcherA", "researcherB")
    val support = pairs
      .join(workWindows, Seq("workId"))
      .select("windowKey", "researcherA", "researcherB", "workId", "year")
      .transform(Common.cut)
    val edgeAgg = support
      .groupBy(edgeKeys.map(col)*)
      .agg(
        count(lit(1)).as("jointPublicationCount"),
        min(col("year")).as("firstCollaborationYear"),
        max(col("year")).as("lastCollaborationYear")
      )
    val reps = support
      .withColumn(
        "rn",
        row_number().over(Window.partitionBy(edgeKeys.map(col)*).orderBy(col("workId")))
      )
      .where(col("rn") <= k)
      .groupBy(edgeKeys.map(col)*)
      .agg(array_sort(collect_list(col("workId"))).as("representativeWorkIds"))
    val edgeCore = edgeAgg
      .join(reps, edgeKeys)
      .withColumn(
        "edgeId",
        IdUdfs.coauthorEdgeId(col("researcherA"), col("researcherB"), col("windowKey"), policy)
      )
      .transform(Common.cut)

    // metric rows: one per (window, researcher, work)
    val metricRows = workWindows
      .join(teams.select("workId", "resolvedTeam", "unresolvedTeam"), Seq("workId"))
      .join(wr, Seq("workId"))
      .select(
        col("windowKey"),
        col("researcherId"),
        col("workId"),
        col("year"),
        (col("resolvedTeam") + col("unresolvedTeam") - 1).cast(LongType).as("coObs"),
        (col("resolvedTeam") - 1).cast(LongType).as("coRes"),
        col("unresolvedTeam").cast(LongType).as("unres"),
        (col("resolvedTeam") > cap).as("capped")
      )
      .transform(Common.cut)
    val rk = Seq("windowKey", "researcherId")
    val agg = metricRows
      .groupBy(rk.map(col)*)
      .agg(
        count(lit(1)).as("publicationCount"),
        sum(col("coObs")).as("coauthorOccurrencesObserved"),
        sum(col("coRes")).as("coauthorOccurrencesResolved"),
        sum(col("unres")).as("unresolvedMentionContribution"),
        max(col("coObs")).as("maximumCoauthorsObserved"),
        max(col("coRes")).as("maximumCoauthorsResolved"),
        sum(Common.flag(col("capped"))).as("cappedWorkCount"),
        sum(when(col("capped"), col("coRes")).otherwise(lit(0L)))
          .as("cappedResolvedCoauthorOccurrences")
      )
      .transform(Common.cut)
    val nodes = agg.select(rk.map(col)*).transform(Common.cut)

    // coverage (driver: one row per window)
    val inWindow = workWindows.join(teams.select("workId", "resolvedTeam"), Seq("workId"))
    val covRows = inWindow
      .groupBy("windowKey")
      .agg(
        count(lit(1)).as("works"),
        count(when(col("resolvedTeam") > cap, 1)).as("capped"),
        sum(pairsOf(col("resolvedTeam"))).as("pairs"),
        sum(when(col("resolvedTeam") > cap, pairsOf(col("resolvedTeam"))).otherwise(lit(0L)))
          .as("cappedPairs")
      )
      .collect()
      .map(r => r.getString(0) -> (r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4)))
      .toMap
    val researcherCounts = countBy(nodes)
    val edgeCounts = countBy(edgeCore)
    val totals = teams
      .agg(count(lit(1)), count(when(col("year").isNull, 1)))
      .first()
    val (canonicalWorks, unknownYear) = (totals.getLong(0), totals.getLong(1))

    val keys = ctx.params.windows.map(_.windowKey.value)
    val completeness = keys.map { w =>
      w -> GraphCoverage.completenessFor(covRows.get(w).fold(0L)(_._2))
    }.toMap
    val coverage = ctx.params.windows.map { spec =>
      val w = spec.windowKey.value
      val (works, capped, ps, cps) = covRows.getOrElse(w, (0L, 0L, 0L, 0L))
      GraphCoverage(
        spec.windowKey,
        completeness(w),
        works,
        capped,
        ps,
        cps,
        cap,
        researcherCounts.getOrElse(w, 0L),
        edgeCounts.getOrElse(w, 0L),
        Prov.record(ctx, Steps.Collaboration, Some(s"capped-work:$w"))
      )
    }
    val windowDefinitions = ctx.params.windows.map { spec =>
      val works = covRows.get(spec.windowKey.value).fold(0L)(_._1)
      WindowDefinition(
        spec,
        canonicalWorks,
        works,
        unknownYear,
        canonicalWorks - works - unknownYear,
        duplicateWorkLinesRemoved,
        ctx.params.dataScope,
        Prov.record(ctx, Steps.Collaboration, Some(s"work-node-years:${spec.windowKey.value}"))
      )
    }
    val compF = broadcast(Common.completenessFrame(spark, completeness))

    // tables
    val supportRef = concat(lit(CoauthoredWithEdge.SupportRefPrefix), col("edgeId"))
    val coauthoredWith = conform(
      edgeCore
        .join(compF, Seq("windowKey"))
        .select(
          col("edgeId"),
          col("researcherA"),
          col("researcherB"),
          col("windowKey"),
          col("jointPublicationCount"),
          col("firstCollaborationYear"),
          col("lastCollaborationYear"),
          col("representativeWorkIds"),
          lit(k).as("representativeWorkLimit"),
          supportRef.as("supportRef"),
          col("graphCompleteness"),
          policy.as("policyVersion"),
          Prov.derived(ctx, Steps.Collaboration, supportRef).as("provenance")
        ),
      Tables.CoauthoredWithT.struct
    )
    val edgeSupport = conform(
      support
        .join(edgeCore.select("windowKey", "researcherA", "researcherB", "edgeId"), edgeKeys)
        .select(
          col("edgeId"),
          col("windowKey"),
          col("workId"),
          col("year"),
          Prov.derived(ctx, Steps.Collaboration, supportRef).as("provenance")
        ),
      Tables.EdgeSupportT.struct
    )
    val cappedWork = conform(
      teams
        .where(col("resolvedTeam") > cap)
        .select("workId", "resolvedTeam")
        .join(workWindows, Seq("workId"))
        .select(
          col("windowKey"),
          col("workId"),
          col("year"),
          col("resolvedTeam").as("distinctResolvedResearchers"),
          lit(cap).as("maxPairExpansionTeamSize"),
          pairsOf(col("resolvedTeam")).as("excludedResolvedPairs"),
          Prov
            .derived(
              ctx,
              Steps.Collaboration,
              concat(lit("mention-resolution:work:"), col("workId"))
            )
            .as("provenance")
        ),
      Tables.CappedWorkT.struct
    )

    val maxRows = metricRows
      .join(agg.select("windowKey", "researcherId", "maximumCoauthorsObserved"), rk)
      .where(col("coObs") === col("maximumCoauthorsObserved"))
      .transform(Common.cut)
    val maxCounts = maxRows.groupBy(rk.map(col)*).agg(count(lit(1)).as("maximumTeamWorkCount"))
    val maxReps = maxRows
      .withColumn(
        "rn",
        row_number().over(Window.partitionBy(rk.map(col)*).orderBy(col("workId")))
      )
      .where(col("rn") <= ctx.params.maximumTeamRepresentativeLimit)
      .groupBy(rk.map(col)*)
      .agg(array_sort(collect_list(col("workId"))).as("maximumTeamRepresentativeWorkIds"))
    val endpointWeights = edgeCore
      .select(col("windowKey"), col("researcherA").as("researcherId"), col("jointPublicationCount"))
      .unionByName(
        edgeCore.select(
          col("windowKey"),
          col("researcherB").as("researcherId"),
          col("jointPublicationCount")
        )
      )
      .groupBy(rk.map(col)*)
      .agg(
        count(lit(1)).as("distinctResolvedCoauthors"),
        sum(col("jointPublicationCount")).as("weightedDegree")
      )
    val maxTeamRef = concat(
      lit(CollaborationMetrics.MaximumTeamSupportRefPrefix),
      col("researcherId"),
      lit("|"),
      col("windowKey")
    )
    val metrics = conform(
      agg
        .join(maxCounts, rk)
        .join(maxReps, rk)
        .join(endpointWeights, rk, "left")
        .join(
          canonical.researchers.select("researcherId", "identityStatus", "identityConfidence"),
          Seq("researcherId")
        )
        .join(compF, Seq("windowKey"))
        .select(
          col("researcherId"),
          col("windowKey"),
          col("identityStatus"),
          col("identityConfidence"),
          col("publicationCount"),
          col("coauthorOccurrencesObserved"),
          col("coauthorOccurrencesResolved"),
          col("unresolvedMentionContribution"),
          (col("coauthorOccurrencesObserved").cast(DoubleType) / col("publicationCount"))
            .as("averageCoauthorsObserved"),
          (col("coauthorOccurrencesResolved").cast(DoubleType) / col("publicationCount"))
            .as("averageCoauthorsResolved"),
          col("maximumCoauthorsObserved"),
          col("maximumCoauthorsResolved"),
          col("maximumTeamWorkCount"),
          col("maximumTeamRepresentativeWorkIds"),
          lit(ctx.params.maximumTeamRepresentativeLimit).as("maximumTeamRepresentativeLimit"),
          col("cappedWorkCount"),
          col("cappedResolvedCoauthorOccurrences"),
          coalesce(col("distinctResolvedCoauthors"), lit(0L)).as("distinctResolvedCoauthors"),
          coalesce(col("weightedDegree"), lit(0L)).as("weightedDegree"),
          col("graphCompleteness"),
          lit(Versions.MetricVersion).as("metricVersion"),
          policy.as("policyVersion"),
          Prov
            .derived(
              ctx,
              Steps.Collaboration,
              concat(lit("authored:"), col("researcherId"), lit("|"), col("windowKey"))
            )
            .as("provenance")
        ),
      Tables.MetricsT.struct
    )
    val maximumTeamWork = conform(
      maxRows.select(
        col("researcherId"),
        col("windowKey"),
        col("workId"),
        col("year"),
        col("coObs").as("coauthorsObserved"),
        col("coRes").as("coauthorsResolved"),
        Prov.derived(ctx, Steps.Collaboration, maxTeamRef).as("provenance")
      ),
      Tables.MaximumTeamWorkT.struct
    )

    val violations = coverage.filterNot(_.complete).map { c =>
      Common.violation(
        ctx,
        IntegrityCause.COLLABORATION_EXPANSION_CAP,
        Some(c.windowKey.value),
        None,
        None,
        c.worksCapped,
        s"${c.worksCapped} works exceed maxPairExpansionTeamSize=$cap; every graph output of " +
          "this window is INCOMPLETE_EXPANSION_CAP"
      )
    }
    val counters = coverage.flatMap { c =>
      val w = Some(c.windowKey.value)
      Vector(
        ("worksInWindow", w, c.worksInWindow),
        ("worksCapped", w, c.worksCapped),
        ("resolvedWorkPairs", w, c.resolvedWorkPairs),
        ("resolvedWorkPairsCapped", w, c.resolvedWorkPairsCapped),
        ("researchers", w, c.researcherCount),
        ("coauthorEdges", w, c.edgeCount)
      )
    } ++ Vector(
      ("canonicalWorks", None, canonicalWorks),
      ("worksExcludedUnknownYear", None, unknownYear),
      ("uncappedResolvedPairs", None, pairs.count())
    )
    Result(
      workWindows = workWindows,
      pairs = pairs,
      edges = edgeCore
        .select(
          col("windowKey"),
          col("researcherA"),
          col("researcherB"),
          col("edgeId"),
          col("jointPublicationCount").as("weight")
        )
        .transform(Common.cut),
      nodes = nodes,
      completeness = completeness,
      coverage = coverage,
      windowDefinitions = windowDefinitions,
      tables = Map(
        Tables.CoauthoredWithT.name -> coauthoredWith,
        Tables.EdgeSupportT.name -> edgeSupport,
        Tables.CappedWorkT.name -> cappedWork,
        Tables.MetricsT.name -> metrics,
        Tables.MaximumTeamWorkT.name -> maximumTeamWork
      ),
      violations = violations,
      counters = counters
    )

  private def countBy(df: DataFrame): Map[String, Long] =
    df.groupBy("windowKey")
      .count()
      .collect()
      .map(r => r.getString(0) -> r.getLong(1))
      .toMap

  /** The window keys of a run (code-point order). */
  def windowKeys(ctx: AnalysisContext): Vector[String] =
    ctx.params.windows.map(_.windowKey.value).sorted

  /** Parses a configured key (always valid: it comes from validated parameters). */
  def key(s: String): WindowKey =
    WindowKey.parse(s).fold(e => throw IllegalStateException(e), identity)
