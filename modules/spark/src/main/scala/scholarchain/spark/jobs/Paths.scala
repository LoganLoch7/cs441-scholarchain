package scholarchain.spark.jobs

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.core.enums.*
import scholarchain.core.id.{CanonicalPair, CoauthorEdgeId, PathId, ResearcherId}
import scholarchain.core.model.{IntegrityViolationV2, PathEvidence}
import scholarchain.spark.{AnalysisContext, Prov, Steps, Versions}
import scholarchain.spark.output.Tables
import scholarchain.spark.schema.SparkSchemas
import scholarchain.spark.schema.SparkSchemas.conform

/** Job 5: bounded BFS path evidence for configured pairs, and path statistics (D7).
  *
  * Evidence: for every window and configured (source, target) pair with both researchers in the
  * window graph, a multi-query BFS keyed by pathId expands one hop per iteration up to `maxDepth`;
  * a newly reached node records the code-point-smallest predecessor as parent, so the published
  * shortest path is deterministic. Status: FOUND (exact pair distance, path and the windowed edge
  * IDs), DIFFERENT_COMPONENT (not found AND components CONVERGED AND different components), else
  * NOT_WITHIN_BOUND. Paths of configured pairs (<= pairs x windows rows of <= maxDepth+1 IDs) are
  * the only rows brought to the driver.
  *
  * Statistics, per scope (the whole window graph; and every component of size >= 2 of a CONVERGED
  * window), kept strictly apart (D7). Pair population: ordered (source, target) pairs at FINITE
  * distance >= 1; pairs in different components are excluded, never infinite.
  *   - `scopeComponentCount`: components in the scope (1 for a component scope, the window's
  *     component count for the window scope); absent when the window's components are UNCONVERGED;
  *   - EXACT_ALL_SOURCES: only for a CONVERGED scope of at most `exactPathMaxScopeSize`
  *     researchers; BFS from every source; average and effective diameter are then exact over the
  *     reachable pairs;
  *   - `exactDiameter`: ONLY for an exact component scope (componentId present, one component,
  *     reachable pairs > 0), never for a window scope (a window may be disconnected and then has no
  *     finite diameter);
  *   - otherwise SAMPLED_SOURCES: BFS from min(pathSampleSize, scope) sources ranked by
  *     sha256(seed, windowKey, scope, researcherId); averageDistance and effectiveDiameter are
  *     sampled estimates, maxObservedDistance is a lower bound, no exactDiameter.
  *   - effectiveDiameter: nearest-rank `effectiveDiameterPercentile` quantile of observed finite
  *     distances (smallest d with cumulative share >= q).
  * The statistics BFS is capped at `componentIterationCap` hops; a window whose frontier is not
  * exhausted gets no statistics and an UNCONVERGED_OUTPUT violation.
  *
  * Shuffles per BFS hop: frontier/adjacency join, anti-join with visited, groupBy for the minimum
  * parent. In both BFS loops the frontier (the hop's newly reached rows) and the visited set are
  * persisted every hop and, every `checkpointInterval` hops, both are cut by [[Common.cut]] (eager
  * reliable checkpoint, stale-layout check, persist): first the frontier, then the visited set
  * built from the cut frontier. The next hop's adjacency join reads the cut frontier and its
  * anti-join reads the cut visited set, so the plan lineage of the frontier is truncated at
  * checkpoint hops (before c14 only the visited set was checkpointed, and every hop's frontier plan
  * contained all earlier hops). After the evidence BFS, a visited set whose last hop was not a
  * checkpoint hop is cut once more before the path reconstruction, which reads it once per
  * reconstruction step. Checkpoints do not change values.
  */
object Paths:
  /** One BFS hop result (frontier or visited set): persisted; on the checkpoint schedule (every
    * `interval` hops, the same schedule as `Graph.materialize`) cut by [[Common.cut]] instead, so
    * the returned frame's analysed plan is the checkpoint alone. `Common.cut` (not
    * `Graph.materialize`) is used because it passes the checkpoint through
    * [[Common.withoutStaleLayout]], which drops a recorded layout only when it names an attribute
    * outside the checkpoint's output (the adaptive-execution-off hazard described there) and
    * otherwise returns the checkpoint unchanged.
    */
  private def hopState(df: DataFrame, hop: Int, interval: Int): DataFrame =
    if hop % interval == 0 then Common.cut(df) else Common.keep(df)

  /** Test-only observation hook. When an observer is installed on the calling thread (module tests
    * via [[HopProbe.observing]]), it receives, after every hop of both BFS loops, the loop name
    * ("evidence" or "statistics"), the hop number, and the exact `frontier` and `visited` frames
    * the next hop (or, after the last statistics hop, the aggregation) consumes; and once more, as
    * "evidence-reconstruction" with the last evidence hop, the `visited` frame the evidence path
    * reconstruction reads. Without an observer (production) it does nothing.
    */
  private[spark] object HopProbe:
    type Observer = (String, Int, DataFrame, DataFrame) => Unit
    private val current = ThreadLocal[Observer]()

    def observing[T](observer: Observer)(body: => T): T =
      val previous = current.get()
      current.set(observer)
      try body
      finally current.set(previous)

    private[jobs] def emit(loop: String, hop: Int, frontier: DataFrame, visited: DataFrame): Unit =
      val observer = current.get()
      if observer != null then observer(loop, hop, frontier, visited)

  private val QuerySchema = StructType(
    Seq(
      StructField("queryId", StringType),
      StructField("windowKey", StringType),
      StructField("source", StringType),
      StructField("target", StringType)
    )
  )

  /** Defects of configured path pairs (repair-01 minor 5): a pair whose source equals its target,
    * or whose source or target is not a well-formed core ResearcherId. The entry point refuses a
    * path-pairs file with any defect (InputDefect, exit 3); [[evidence]] still skips such pairs and
    * counts them (`pathPairsSelf`, `pathPairsMalformed`) for direct callers.
    */
  def pairDefects(pairs: Vector[(String, String)]): Vector[String] =
    pairs.zipWithIndex.flatMap { case ((s, t), i) =>
      val malformed = Seq(s, t).filter(x => ResearcherId.parse(x).isLeft)
      if malformed.nonEmpty then
        Some(s"path pair ${i + 1} ('$s $t'): not a ResearcherId: ${malformed.mkString(", ")}")
      else if s == t then Some(s"path pair ${i + 1} ('$s $t'): source equals target")
      else None
    }

  def evidence(
      ctx: AnalysisContext,
      nodes: DataFrame,
      adj: DataFrame,
      components: Components.Result,
      completeness: Map[String, GraphCompleteness]
  ): (DataFrame, Vector[(String, Long)]) =
    val spark = nodes.sparkSession
    val maxDepth = ctx.params.pathMaxDepth
    val queries = for
      w <- ctx.params.windows
      (s, t) <- ctx.pathPairs
      if s != t
      rs <- ResearcherId.parse(s).toOption
      rt <- ResearcherId.parse(t).toOption
    yield Row(
      PathId.of(w.windowKey, rs, rt, maxDepth, Versions.PathAlgorithm).value,
      w.windowKey.value,
      s,
      t
    )
    val qdf = SparkSchemas.rowsToFrame(spark, queries, QuerySchema)
    val valid = qdf
      .join(
        nodes.select(col("windowKey"), col("researcherId").as("source")),
        Seq("windowKey", "source"),
        "left_semi"
      )
      .join(
        nodes.select(col("windowKey"), col("researcherId").as("target")),
        Seq("windowKey", "target"),
        "left_semi"
      )
      .select("queryId", "windowKey", "source", "target") // USING joins move the keys first
      .transform(Common.cut)
    var visited = valid
      .select(
        col("queryId"),
        col("windowKey"),
        col("source").as("node"),
        lit(0).as("dist"),
        Common.nullString.as("parent")
      )
      .transform(Common.keep)
    var frontier = visited
    var d = 0
    while d < maxDepth && !frontier.isEmpty do
      d += 1
      // `frontier` and `visited` are the previous hop's states: cut frames at checkpoint hops
      val hopRows = frontier
        .select(col("queryId"), col("windowKey"), col("node").as("src"))
        .join(adj, Seq("windowKey", "src"))
        .select(col("queryId"), col("windowKey"), col("dst").as("node"), col("src").as("parent"))
        .join(visited.select("queryId", "node"), Seq("queryId", "node"), "left_anti")
        .groupBy("queryId", "windowKey", "node")
        .agg(min(col("parent")).as("parent"))
        .withColumn("dist", lit(d))
      val step = hopState(hopRows, d, ctx.checkpointInterval)
      // built from the (possibly cut) step, then cut on the same schedule
      visited = hopState(visited.unionByName(step), d, ctx.checkpointInterval)
      frontier = step
      HopProbe.emit("evidence", d, frontier, visited)
    // the reconstruction below reads `visited` 1 + sum(k + 1, k = 1..maxDepth) times; when the
    // last hop was not a checkpoint hop, cut it once more so that every one of those reads is the
    // checkpoint. Observed correlation only (e122, AQE off, depth 11): interval 4 (3 uncut hops)
    // failed in this collect with 3.9 MiB task results against the test-only 1 MiB limit,
    // interval 2 (1 uncut hop) passed; the mechanism behind the result size is unproven.
    if d % ctx.checkpointInterval != 0 then visited = Common.cut(visited)
    HopProbe.emit("evidence-reconstruction", d, frontier, visited)
    val reached = visited
      .join(valid.select(col("queryId"), col("target").as("node")), Seq("queryId", "node"))
      .select(col("queryId"), col("node"), col("dist").as("pos"))
    var cur = reached
    var acc = reached
    (1 to maxDepth).foreach { _ =>
      cur = cur
        .join(visited.select("queryId", "node", "parent"), Seq("queryId", "node"))
        .where(col("parent").isNotNull)
        .select(col("queryId"), col("parent").as("node"), (col("pos") - 1).as("pos"))
      acc = acc.unionByName(cur)
    }
    val found = acc
      .groupBy("queryId")
      .agg(sort_array(collect_list(struct(col("pos"), col("node")))).as("p"))
      .select(col("queryId"), col("p.node").as("path"))
      .collect()
      .map(r => r.getString(0) -> r.getSeq[String](1).toVector)
      .toMap
    val labelOf = components.membership
      .join(
        valid
          .select(col("windowKey"), col("source").as("researcherId"))
          .unionByName(
            valid.select(col("windowKey"), col("target").as("researcherId"))
          ),
        Seq("windowKey", "researcherId"),
        "left_semi"
      )
      .collect()
      .map(r => (r.getString(0), r.getString(1)) -> r.getString(2))
      .toMap
    val validRows = valid.collect().toVector
    val records = validRows.map { q =>
      val (id, w, s, t) = (q.getString(0), q.getString(1), q.getString(2), q.getString(3))
      val key = Collaboration.key(w)
      val compStatus = components.status(w).status
      val src = ResearcherId.parse(s).toOption.get
      val tgt = ResearcherId.parse(t).toOption.get
      val base = PathEvidence(
        pathId = PathId.parse(id).toOption.get,
        windowKey = key,
        sourceResearcherId = src,
        targetResearcherId = tgt,
        maxDepth = maxDepth,
        status = PathStatus.NOT_WITHIN_BOUND,
        researcherPath = Vector.empty,
        edgePath = Vector.empty,
        componentStatus = compStatus,
        algorithmVersion = Versions.PathAlgorithm,
        graphCompleteness = completeness(w),
        policyVersion = Versions.Policy,
        provenance = Prov.record(ctx, Steps.Paths, Some(s"path-edges:$id"))
      )
      found.get(id) match
        case Some(path) =>
          val ids = path.map(x => ResearcherId.parse(x).toOption.get)
          val edgeIds = ids.zip(ids.drop(1)).map { (x, y) =>
            CoauthorEdgeId.of(CanonicalPair.of(x, y).get, key.window, Versions.Policy)
          }
          base.copy(
            status = PathStatus.FOUND,
            distance = Some(path.size - 1),
            researcherPath = ids,
            edgePath = edgeIds
          )
        case None =>
          val different = compStatus == ConvergenceStatus.CONVERGED &&
            labelOf.get((w, s)) != labelOf.get((w, t))
          if different then base.copy(status = PathStatus.DIFFERENT_COMPONENT) else base
    }
    val df = SparkSchemas.recordsToFrame(spark, records, Tables.PathEvidenceT.schema)
    val counters = Vector(
      "pathQueries" -> queries.size.toLong,
      "pathQueriesSkippedNotInWindowGraph" -> (queries.size - validRows.size).toLong,
      "pathsFound" -> records.count(_.status == PathStatus.FOUND).toLong,
      // repair-01 minor 5: skipped configured pairs are counted, never dropped silently
      "pathPairsMalformed" -> ctx.pathPairs
        .count((s, t) => ResearcherId.parse(s).isLeft || ResearcherId.parse(t).isLeft)
        .toLong,
      "pathPairsSelf" -> ctx.pathPairs
        .count((s, t) => s == t && ResearcherId.parse(s).isRight)
        .toLong
    )
    (df, counters)

  private val ScopeSchema = StructType(
    Seq(
      StructField("windowKey", StringType),
      StructField("scopeId", StringType),
      StructField("componentId", StringType),
      StructField("scopeSize", LongType),
      StructField("method", StringType),
      StructField("componentStatus", StringType),
      StructField("scopeComponentCount", LongType)
    )
  )

  def statistics(
      ctx: AnalysisContext,
      nodes: DataFrame,
      adj: DataFrame,
      components: Components.Result,
      completeness: Map[String, GraphCompleteness]
  ): (DataFrame, Vector[IntegrityViolationV2]) =
    val spark = nodes.sparkSession
    val exactMax = ctx.exactPathMaxScopeSize.toLong
    val sample = ctx.params.pathSampleSize
    val seed = ctx.params.pathSampleSeed
    val q = ctx.params.effectiveDiameterPercentile
    val statsCap = ctx.params.componentIterationCap
    val converged = components.status.collect { case (w, s) if s.converged => w }.toSet

    // scopes: whole window graphs, and components (size >= 2) of converged windows
    val windowSizes =
      nodes.groupBy("windowKey").count().collect().map(r => r.getString(0) -> r.getLong(1))
    // components per window (one row per window; meaningful only when converged)
    val componentCounts = components.membership
      .groupBy("windowKey")
      .agg(count_distinct(col("componentId")))
      .collect()
      .map(r => r.getString(0) -> r.getLong(1))
      .toMap
    val windowScopes = windowSizes.toVector.sortBy(_._1).map { (w, n) =>
      val exact = converged(w) && n <= exactMax
      Row(
        w,
        s"window:$w",
        null,
        n,
        if exact then PathStatisticsMethod.EXACT_ALL_SOURCES.toString
        else PathStatisticsMethod.SAMPLED_SOURCES.toString,
        components.status(w).status.toString,
        if converged(w) then Long.box(componentCounts(w)) else null
      )
    }
    val componentScopes = components.membership
      .where(col("windowKey").isin(converged.toSeq*))
      .groupBy("windowKey", "componentId")
      .agg(count(lit(1)).as("scopeSize"))
      .where(col("scopeSize") >= 2)
      .select(
        col("windowKey"),
        col("componentId").as("scopeId"),
        col("componentId"),
        col("scopeSize"),
        when(col("scopeSize") <= exactMax, lit(PathStatisticsMethod.EXACT_ALL_SOURCES.toString))
          .otherwise(lit(PathStatisticsMethod.SAMPLED_SOURCES.toString))
          .as("method"),
        lit(ConvergenceStatus.CONVERGED.toString).as("componentStatus"),
        lit(1L).as("scopeComponentCount")
      )
    val scopes = SparkSchemas
      .rowsToFrame(spark, windowScopes, ScopeSchema)
      .unionByName(SparkSchemas.conform(componentScopes, ScopeSchema))
      .transform(Common.cut)

    // sources of every scope
    val windowMembers = nodes.select("windowKey", "researcherId")
    val componentMembers = components.membership.select("windowKey", "componentId", "researcherId")
    val members = scopes
      .where(col("componentId").isNull)
      .join(windowMembers, Seq("windowKey"))
      .unionByName(
        scopes
          .where(col("componentId").isNotNull)
          .join(componentMembers, Seq("windowKey", "componentId"))
      )
      .withColumn(
        "rank",
        row_number().over(
          Window
            .partitionBy("windowKey", "scopeId")
            .orderBy(
              sha2(
                concat_ws(
                  "\u0000",
                  lit(seed.toString),
                  col("windowKey"),
                  col("scopeId"),
                  col("researcherId")
                ),
                256
              ),
              col("researcherId")
            )
        )
      )
    val sources = members
      .where(
        col("method") === PathStatisticsMethod.EXACT_ALL_SOURCES.toString || col("rank") <= sample
      )
      .select(col("windowKey"), col("scopeId"), col("researcherId").as("source"))
      .transform(Common.cut)
    val sampleSizes = sources.groupBy("windowKey", "scopeId").agg(count(lit(1)).as("sampleSize"))

    // multi-source BFS (distinct (windowKey, source))
    val starts = sources.select("windowKey", "source").distinct()
    var visited = starts
      .select(col("windowKey"), col("source"), col("source").as("node"), lit(0).as("dist"))
      .transform(Common.keep)
    var frontier = visited
    var hop = 0
    while hop < statsCap && !frontier.isEmpty do
      hop += 1
      // `frontier` and `visited` are the previous hop's states: cut frames at checkpoint hops
      val hopRows = frontier
        .select(col("windowKey"), col("source"), col("node").as("src"))
        .join(adj.select("windowKey", "src", "dst"), Seq("windowKey", "src"))
        .select(col("windowKey"), col("source"), col("dst").as("node"))
        .distinct()
        .join(
          visited.select("windowKey", "source", "node"),
          Seq("windowKey", "source", "node"),
          "left_anti"
        )
        .withColumn("dist", lit(hop))
      val step = hopState(hopRows, hop, ctx.checkpointInterval)
      // built from the (possibly cut) step, then cut on the same schedule
      visited = hopState(visited.unionByName(step), hop, ctx.checkpointInterval)
      frontier = step
      HopProbe.emit("statistics", hop, frontier, visited)
    val truncated = frontier.select("windowKey").distinct().collect().map(_.getString(0)).toSet

    val dists = sources
      .join(visited.where(col("dist") >= 1), Seq("windowKey", "source"))
      .select("windowKey", "scopeId", "dist")
    val agg = dists
      .groupBy("windowKey", "scopeId")
      .agg(
        count(lit(1)).as("reachablePairs"),
        avg(col("dist")).as("averageDistance"),
        max(col("dist")).as("maxObservedDistance")
      )
    val hist = dists.groupBy("windowKey", "scopeId", "dist").agg(count(lit(1)).as("n"))
    val effective = hist
      .withColumn(
        "cum",
        sum(col("n")).over(
          Window
            .partitionBy("windowKey", "scopeId")
            .orderBy(col("dist"))
            .rowsBetween(Window.unboundedPreceding, Window.currentRow)
        )
      )
      .withColumn("total", sum(col("n")).over(Window.partitionBy("windowKey", "scopeId")))
      .where(col("cum").cast(DoubleType) >= col("total").cast(DoubleType) * lit(q))
      .groupBy("windowKey", "scopeId")
      .agg(min(col("dist")).cast(DoubleType).as("effectiveDiameter"))
    val exact = col("method") === PathStatisticsMethod.EXACT_ALL_SOURCES.toString
    val reachable = coalesce(col("reachablePairs"), lit(0L))
    val compF = broadcast(Common.completenessFrame(spark, completeness))
    val table = conform(
      scopes
        .where(!col("windowKey").isin(truncated.toSeq*))
        .join(sampleSizes, Seq("windowKey", "scopeId"))
        .join(agg, Seq("windowKey", "scopeId"), "left")
        .join(effective, Seq("windowKey", "scopeId"), "left")
        .join(compF, Seq("windowKey"))
        .select(
          col("windowKey"),
          col("componentId"),
          col("scopeSize"),
          col("scopeComponentCount"),
          col("componentStatus"),
          col("method"),
          col("sampleSize"),
          when(!exact, lit(seed)).as("sampleSeed"),
          lit(q).as("effectiveDiameterPercentile"),
          reachable.as("reachablePairs"),
          when(reachable > 0, col("averageDistance")).as("averageDistance"),
          when(reachable > 0, col("effectiveDiameter")).as("effectiveDiameter"),
          when(reachable > 0, col("maxObservedDistance")).as("maxObservedDistance"),
          // a diameter exists only for exactly one converged component (core PathStatistics)
          when(
            exact && reachable > 0 && col("componentId").isNotNull &&
              col("scopeComponentCount") === 1L,
            col("maxObservedDistance")
          ).as("exactDiameter"),
          lit(Versions.PathStatisticsAlgorithm).as("algorithmVersion"),
          col("graphCompleteness"),
          Prov
            .derived(ctx, Steps.Paths, concat(lit("path-statistics-sources:"), col("scopeId")))
            .as("provenance")
        ),
      Tables.PathStatisticsT.struct
    )
    val violations = truncated.toVector.sorted.map { w =>
      Common.violation(
        ctx,
        IntegrityCause.PATHS_STATISTICS_TRUNCATED,
        Some(w),
        None,
        None,
        1L,
        s"path-statistics BFS was not exhausted within $statsCap hops; no statistics published"
      )
    }
    (table, violations)
