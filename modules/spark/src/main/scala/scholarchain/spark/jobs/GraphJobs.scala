package scholarchain.spark.jobs

import scala.collection.mutable
import scala.util.chaining.*

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.{IntegerType, LongType}

import scholarchain.core.enums.{ConvergenceStatus, GraphCompleteness, IntegrityCause}
import scholarchain.core.model.{ComponentWindowSummary, IntegrityViolationV2, PartitionComparison}
import scholarchain.core.time.WindowKey
import scholarchain.spark.{AnalysisContext, IdUdfs, Prov, Steps, Versions}
import scholarchain.spark.metrics.RunMetrics
import scholarchain.spark.output.Tables
import scholarchain.spark.schema.SparkSchemas
import scholarchain.spark.schema.SparkSchemas.conform

/** Shared graph plumbing. A window graph is `nodes` (windowKey, researcherId: every researcher with
  * P >= 1 in the window, isolated ones included) and `edges` (windowKey, researcherA, researcherB,
  * edgeId, weight). Algorithms run over all windows at once with windowKey in every key; each
  * window terminates independently (per-window change counts, a few rows, go to the driver).
  */
object Graph:
  /** Both directions of every edge: windowKey, src, dst, weight. */
  def adjacency(edges: DataFrame): DataFrame =
    edges
      .select(
        col("windowKey"),
        col("researcherA").as("src"),
        col("researcherB").as("dst"),
        col("weight")
      )
      .unionByName(
        edges.select(
          col("windowKey"),
          col("researcherB").as("src"),
          col("researcherA").as("dst"),
          col("weight")
        )
      )
      .transform(Common.cut)

  /** Persists an iteration result; every `interval` iterations it is reliably checkpointed
    * (`Dataset.checkpoint`, eager) to truncate the growing lineage. Needs a checkpoint directory.
    * The checkpoint passes through [[Common.withoutStaleLayout]] before it is persisted, exactly as
    * [[Common.cut]] does (repair-01 minor 8): a checkpoint whose recorded layout names an attribute
    * outside its output is re-wrapped without that layout; otherwise it is unchanged.
    */
  def materialize(df: DataFrame, iteration: Int, interval: Int): DataFrame =
    if iteration % interval == 0 then
      Common.withoutStaleLayout(df.checkpoint(true)).transform(Common.keep)
    else df.transform(Common.keep)

  /** Number of rows per window whose `value` differs between two states keyed by (windowKey,
    * researcherId). Driver: one row per window.
    */
  def changedPerWindow(next: DataFrame, prev: DataFrame, value: String): Map[String, Long] =
    next
      .join(
        prev.select(col("windowKey"), col("researcherId"), col(value).as("previous")),
        Seq("windowKey", "researcherId")
      )
      .where(col(value) =!= col("previous"))
      .groupBy("windowKey")
      .count()
      .collect()
      .map(r => r.getString(0) -> r.getLong(1))
      .toMap
      .tap(m => RunMetrics.collected("graph.changedPerWindow", m.size.toLong))

  def windowsWithNodes(nodes: DataFrame): Vector[String] =
    nodes
      .select("windowKey")
      .distinct()
      .collect()
      .map(_.getString(0))
      .toVector
      .sorted
      .tap(ws => RunMetrics.collected("graph.windowsWithNodes", ws.size.toLong))

  def activeOnly(df: DataFrame, active: Vector[String]): DataFrame =
    df.where(col("windowKey").isin(active*))

/** Per-window termination of an iterative job: converged or not, and the iterations used. */
final case class IterationStatus(converged: Boolean, iterations: Int):
  def status: ConvergenceStatus =
    if converged then ConvergenceStatus.CONVERGED else ConvergenceStatus.UNCONVERGED

/** Job 4: connected components by min-label propagation (D7).
  *
  * Update (synchronous): label(v) := min(label(v), min over neighbours u of label(u)), initial
  * label = own ID. A window CONVERGES at the first iteration i in which no label of the window
  * changed (`iterations = i`); a window still changing at the cap is UNCONVERGED with `iterations =
  * cap` and its labels are published only with status UNCONVERGED (never as exact components) plus
  * an UNCONVERGED_OUTPUT violation (gate fails).
  *
  * Component ID = core `ComponentId.of(windowKey, algorithmVersion, minimumMember)`, minimumMember
  * the code-point-smallest member carrying the label (for CONVERGED it is the component's minimum).
  *
  * Shuffles per iteration: adjacency join on (windowKey, src) and groupBy (windowKey,
  * researcherId); plus one change-count join. Checkpoint every `checkpointInterval` iterations.
  * Driver: change counts per window per iteration.
  *
  * Window structure (repair-01, job 4; core component-window-summary-v1): per window with
  * researchers, from the component groups (label, size): researcherCount n = sum of sizes,
  * componentCount k, largestComponentSize L, largestComponentCount t (components of size L, ties),
  * singletonResearcherCount s (size-1 components) and largestComponentFraction L / n. One
  * groupBy(windowKey) aggregate plus one join of the groups with the per-window maximum; the driver
  * receives at most one row per window ([[RunMetrics.collected]] `components.windowSummary`). The
  * five structure values are present ONLY for a CONVERGED window (an UNCONVERGED label is not a
  * component, D7); researcherCount is always present. With INCOMPLETE_EXPANSION_CAP the values
  * describe the window's published (incomplete) graph.
  */
object Components:
  final case class Result(
      labels: DataFrame,
      status: Map[String, IterationStatus],
      membership: DataFrame,
      tables: Map[String, DataFrame],
      violations: Vector[IntegrityViolationV2],
      windowSummaries: Vector[ComponentWindowSummary] = Vector.empty
  )

  /** Stage counters (step spark.components) of the CONVERGED windows' structure values: one counter
    * per value and window (the fraction is a ratio and lives only in the table and the run
    * summary). Unconverged windows have no counters.
    */
  def windowCounters(summaries: Vector[ComponentWindowSummary]): Vector[(String, String, Long)] =
    summaries.sortBy(_.windowKey.value).flatMap { s =>
      val w = s.windowKey.value
      Vector(
        Some("componentResearchers" -> s.researcherCount),
        s.componentCount.map("componentCount" -> _),
        s.largestComponentSize.map("largestComponentSize" -> _),
        s.largestComponentCount.map("largestComponentCount" -> _),
        s.singletonResearcherCount.map("singletonResearchers" -> _)
      ).flatten
        .filter(_ => s.componentStatus == ConvergenceStatus.CONVERGED)
        .map((c, v) => (c, w, v))
    }

  /** Per-window structure records from the component groups (windowKey, label, size); see the
    * object doc. Driver: at most one row per window.
    */
  def windowSummaries(
      ctx: AnalysisContext,
      groups: DataFrame,
      status: Map[String, IterationStatus],
      completeness: Map[String, GraphCompleteness]
  ): Vector[ComponentWindowSummary] =
    val perWindow = groups
      .groupBy("windowKey")
      .agg(
        sum(col("size")).as("researchers"),
        count(lit(1)).as("components"),
        max(col("size")).as("largest"),
        sum(Common.flag(col("size") === 1L)).as("singletons")
      )
    val ties = groups
      .join(perWindow.select(col("windowKey"), col("largest").as("max")), Seq("windowKey"))
      .where(col("size") === col("max"))
      .groupBy("windowKey")
      .agg(count(lit(1)).as("ties"))
    val rows = perWindow
      .join(ties, Seq("windowKey"))
      .select("windowKey", "researchers", "components", "largest", "ties", "singletons")
      .collect()
      .toVector
    RunMetrics.collected("components.windowSummary", rows.size.toLong)
    rows.sortBy(_.getString(0)).map { r =>
      val w = r.getString(0)
      val (n, k, l, t, s) = (r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5))
      val st = status(w)
      def ifConverged[A](a: => A): Option[A] = Option.when(st.converged)(a)
      ComponentWindowSummary(
        windowKey = WindowKey.parse(w).fold(e => throw IllegalStateException(e), identity),
        researcherCount = n,
        componentStatus = st.status,
        componentCount = ifConverged(k),
        largestComponentSize = ifConverged(l),
        largestComponentCount = ifConverged(t),
        singletonResearcherCount = ifConverged(s),
        largestComponentFraction = ifConverged(PartitionComparison.fraction(l, n)),
        algorithmVersion = Versions.ComponentAlgorithm,
        graphCompleteness = completeness(w),
        provenance = Prov.record(ctx, Steps.Components, Some(s"component-summary-window:$w"))
      )
    }

  def propagate(
      nodes: DataFrame,
      adj: DataFrame,
      cap: Int,
      interval: Int
  ): (DataFrame, Map[String, IterationStatus]) =
    var current = nodes
      .select(col("windowKey"), col("researcherId"), col("researcherId").as("label"))
      .transform(Common.keep)
    var active = Graph.windowsWithNodes(nodes)
    val status = mutable.Map[String, IterationStatus]()
    var i = 0
    while active.nonEmpty && i < cap do
      i += 1
      val msgs = Graph
        .activeOnly(adj, active)
        .join(
          current.select(col("windowKey"), col("researcherId").as("src"), col("label")),
          Seq("windowKey", "src")
        )
        .select(col("windowKey"), col("dst").as("researcherId"), col("label"))
      val next = Graph.materialize(
        current
          .unionByName(msgs)
          .groupBy("windowKey", "researcherId")
          .agg(min(col("label")).as("label")),
        i,
        interval
      )
      val changed = Graph.changedPerWindow(next, current, "label")
      active.foreach(w =>
        if changed.getOrElse(w, 0L) == 0L then status(w) = IterationStatus(true, i)
      )
      active = active.filterNot(status.contains)
      current.unpersist()
      current = next
    active.foreach(w => status(w) = IterationStatus(false, cap))
    (current, status.toMap)

  def run(
      ctx: AnalysisContext,
      nodes: DataFrame,
      edges: DataFrame,
      adj: DataFrame,
      completeness: Map[String, GraphCompleteness]
  ): Result =
    val spark = nodes.sparkSession
    val cap = ctx.params.componentIterationCap
    val (labels, status) = propagate(nodes, adj, cap, ctx.checkpointInterval)
    val groups = labels
      .groupBy("windowKey", "label")
      .agg(min(col("researcherId")).as("minimumMember"), count(lit(1)).as("size"))
      .withColumn(
        "componentId",
        IdUdfs.componentId(col("windowKey"), lit(Versions.ComponentAlgorithm), col("minimumMember"))
      )
    val membership = labels
      .join(groups, Seq("windowKey", "label"))
      .select("windowKey", "researcherId", "componentId")
      .transform(Common.cut)
    val internalEdges = edges
      .join(
        membership.select(
          col("windowKey"),
          col("researcherId").as("researcherA"),
          col("componentId").as("cA")
        ),
        Seq("windowKey", "researcherA")
      )
      .join(
        membership.select(
          col("windowKey"),
          col("researcherId").as("researcherB"),
          col("componentId").as("cB")
        ),
        Seq("windowKey", "researcherB")
      )
      .where(col("cA") === col("cB"))
      .groupBy(col("windowKey"), col("cA").as("componentId"))
      .agg(count(lit(1)).as("edgeCount"))
    val statusF = broadcast(StatusFrames.convergence(spark, status, completeness))
    val summary = conform(
      groups
        .join(internalEdges, Seq("windowKey", "componentId"), "left")
        .join(statusF, Seq("windowKey"))
        .select(
          col("componentId"),
          col("windowKey"),
          col("minimumMember"),
          col("size"),
          coalesce(col("edgeCount"), lit(0L)).as("edgeCount"),
          col("status"),
          col("iterations"),
          lit(cap).as("iterationCap"),
          lit(Versions.ComponentAlgorithm).as("algorithmVersion"),
          col("graphCompleteness"),
          Prov
            .derived(ctx, Steps.Components, concat(lit("component-members:"), col("componentId")))
            .as("provenance")
        ),
      Tables.ComponentSummaryT.struct
    )
    val membershipTable = conform(
      membership
        .join(statusF, Seq("windowKey"))
        .select(
          col("researcherId"),
          col("windowKey"),
          col("componentId"),
          col("status"),
          col("graphCompleteness"),
          Prov
            .derived(ctx, Steps.Components, concat(lit("component-summary:"), col("componentId")))
            .as("provenance")
        ),
      Tables.ComponentMembershipT.struct
    )
    val violations = status.toVector.sortBy(_._1).collect {
      case (w, s) if !s.converged =>
        Common.violation(
          ctx,
          IntegrityCause.COMPONENTS_UNCONVERGED,
          Some(w),
          None,
          None,
          1L,
          s"connected components did not converge within $cap iterations; labels are not components"
        )
    }
    status.toVector
      .sortBy(_._1)
      .foreach((w, s) => RunMetrics.iterations("components", w, s.iterations))
    val perWindow = windowSummaries(ctx, groups, status, completeness)
    Result(
      labels,
      status,
      membership,
      Map(
        Tables.ComponentSummaryT.name -> summary,
        Tables.ComponentMembershipT.name -> membershipTable,
        Tables.ComponentWindowSummaryT.name -> SparkSchemas.recordsToFrame(
          spark,
          perWindow,
          Tables.ComponentWindowSummaryT.schema
        )
      ),
      violations,
      perWindow
    )

/** Small per-window status frames joined (broadcast) to per-researcher rows. */
object StatusFrames:
  import org.apache.spark.sql.{Row, SparkSession}
  import org.apache.spark.sql.types.{IntegerType as I, StringType as S, StructField, StructType}
  import scholarchain.spark.schema.SparkSchemas

  def convergence(
      spark: SparkSession,
      status: Map[String, IterationStatus],
      completeness: Map[String, GraphCompleteness]
  ): DataFrame =
    SparkSchemas.rowsToFrame(
      spark,
      status.toVector.sortBy(_._1).map { (w, s) =>
        Row(w, s.status.toString, s.iterations, completeness(w).toString)
      },
      StructType(
        Seq(
          StructField("windowKey", S),
          StructField("status", S),
          StructField("iterations", I),
          StructField("graphCompleteness", S)
        )
      )
    )

/** Job 8: k-core by the iterative h-index rule (Montresor et al.), synchronous (D7).
  *
  * core_0(v) = degree (distinct neighbours; isolated researchers 0). Update: core(v) :=
  * min(core(v), H(neighbour cores)), H = the largest h such that at least h neighbours have core >=
  *   h. Values only decrease and the fixed point is the exact coreness. A window CONVERGES at the
  *      first iteration with no change; at the cap it is UNCONVERGED: `coreness` is absent and only
  *      `corenessUpperBound` (the current value, a valid upper bound for this degree-initialized
  *      decreasing algorithm) is published, plus an UNCONVERGED_OUTPUT violation (cause
  *      `kcore.unconverged`).
  *
  * H is computed EXACTLY from a histogram, never from a collected neighbour list (no
  * degree-dependent array): `groupBy(windowKey, node, neighbourCore).count()` gives c_1 > c_2 > ...
  * with counts; a running sum in descending core order gives g_j = #{neighbours with core >= c_j};
  * then H = max_j min(c_j, g_j). (Each min(c_j, g_j) is feasible because #{core >= min(c_j, g_j)}
  * >= g_j; and for the true H, the interval (c_{j+1}, c_j] containing H has g_j >= H, so min(c_j,
  * g_j) >= H.) A node's rows number at most its distinct neighbour core values.
  *
  * Shuffles per iteration: adjacency join on (windowKey, dst), groupBy (windowKey, src, core), a
  * running-sum window per node over its histogram (spillable), groupBy (windowKey, src), one
  * change-count join. Checkpointed like components.
  */
object KCore:
  final case class Result(
      core: DataFrame,
      status: Map[String, IterationStatus],
      table: DataFrame,
      violations: Vector[IntegrityViolationV2]
  )

  /** Exact h-index per (windowKey, researcherId) of the neighbour core values `nc` in `msgs`
    * (columns windowKey, researcherId, nc), from the histogram (see the object doc); one row per
    * node with at least one neighbour: windowKey, researcherId, h (Int).
    */
  def hIndexFromHistogram(msgs: DataFrame): DataFrame =
    val node = Seq("windowKey", "researcherId")
    val descending = Window
      .partitionBy(node.map(col)*)
      .orderBy(col("nc").desc)
      .rowsBetween(Window.unboundedPreceding, Window.currentRow)
    msgs
      .groupBy((node :+ "nc").map(col)*)
      .agg(count(lit(1)).as("cnt"))
      .withColumn("ge", sum(col("cnt")).over(descending))
      .groupBy(node.map(col)*)
      .agg(max(least(col("nc").cast(LongType), col("ge"))).as("h"))
      .select(col("windowKey"), col("researcherId"), col("h").cast(IntegerType).as("h"))

  def iterate(
      nodes: DataFrame,
      adj: DataFrame,
      cap: Int,
      interval: Int
  ): (DataFrame, Map[String, IterationStatus]) =
    val degree = adj
      .groupBy(col("windowKey"), col("src").as("researcherId"))
      .agg(count(lit(1)).as("degree"))
    var current = nodes
      .join(degree, Seq("windowKey", "researcherId"), "left")
      .select(
        col("windowKey"),
        col("researcherId"),
        coalesce(col("degree"), lit(0L)).as("degree"),
        coalesce(col("degree"), lit(0L)).cast(IntegerType).as("core")
      )
      .transform(Common.keep)
    if RunMetrics.active then
      val d = current.agg(max(col("degree"))).first()
      RunMetrics.note("graph.maxDegree", if d.isNullAt(0) then 0L else d.getLong(0))
    var active = Graph.windowsWithNodes(nodes)
    val status = mutable.Map[String, IterationStatus]()
    var i = 0
    while active.nonEmpty && i < cap do
      i += 1
      val h = hIndexFromHistogram(
        Graph
          .activeOnly(adj, active)
          .join(
            current.select(col("windowKey"), col("researcherId").as("dst"), col("core").as("nc")),
            Seq("windowKey", "dst")
          )
          .select(col("windowKey"), col("src").as("researcherId"), col("nc"))
      )
      val next = Graph.materialize(
        current
          .join(h, Seq("windowKey", "researcherId"), "left")
          .select(
            col("windowKey"),
            col("researcherId"),
            col("degree"),
            least(col("core"), coalesce(col("h"), col("core"))).as("core")
          ),
        i,
        interval
      )
      val changed = Graph.changedPerWindow(next, current, "core")
      active.foreach(w =>
        if changed.getOrElse(w, 0L) == 0L then status(w) = IterationStatus(true, i)
      )
      active = active.filterNot(status.contains)
      current.unpersist()
      current = next
    active.foreach(w => status(w) = IterationStatus(false, cap))
    (current, status.toMap)

  def run(
      ctx: AnalysisContext,
      nodes: DataFrame,
      adj: DataFrame,
      completeness: Map[String, GraphCompleteness]
  ): Result =
    val cap = ctx.params.kcoreIterationCap
    val (core, status) = iterate(nodes, adj, cap, ctx.checkpointInterval)
    val statusF = broadcast(StatusFrames.convergence(nodes.sparkSession, status, completeness))
    val converged = col("status") === ConvergenceStatus.CONVERGED.toString
    val table = conform(
      core
        .join(statusF, Seq("windowKey"))
        .select(
          col("researcherId"),
          col("windowKey"),
          when(converged, col("core")).as("coreness"),
          when(!converged, col("core")).as("corenessUpperBound"),
          col("degree").cast(LongType).as("degree"),
          col("status"),
          col("iterations"),
          lit(cap).as("iterationCap"),
          lit(Versions.KCoreAlgorithm).as("algorithmVersion"),
          col("graphCompleteness"),
          Prov
            .derived(
              ctx,
              Steps.KCore,
              concat(lit("coauthored-with:"), col("researcherId"), lit("|"), col("windowKey"))
            )
            .as("provenance")
        ),
      Tables.KCoreT.struct
    )
    val violations = status.toVector.sortBy(_._1).collect {
      case (w, s) if !s.converged =>
        Common.violation(
          ctx,
          IntegrityCause.KCORE_UNCONVERGED,
          Some(w),
          None,
          None,
          1L,
          s"k-core did not converge within $cap iterations; only upper bounds are published"
        )
    }
    status.toVector.sortBy(_._1).foreach((w, s) => RunMetrics.iterations("kcore", w, s.iterations))
    Result(core, status, table, violations)
