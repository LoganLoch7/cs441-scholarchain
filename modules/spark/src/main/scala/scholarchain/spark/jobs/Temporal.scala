package scholarchain.spark.jobs

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.spark.schema.SparkSchemas

import scholarchain.core.enums.{CollaborationMetric, GraphCompleteness, IntegrityCause}
import scholarchain.core.enums.TemporalLimitation
import scholarchain.core.model.{GraphCoverage, IntegrityViolationV2}
import scholarchain.core.time.WindowKey
import scholarchain.spark.{AnalysisContext, Prov, Steps, Versions}
import scholarchain.spark.output.Tables
import scholarchain.spark.schema.SparkSchemas.conform

/** Job 9: temporal deltas between configured windows, and the additivity check (D4, D6).
  *
  *   - Window pairs: every (earlier, later) pair of configured windows with earlier.startYear <
  *     later.startYear. Metrics: P, T (observed), A (observed), M (observed), C and W.
  *   - A researcher absent from a window has value None ("absent"), never 0.
  *   - limitations = core `WindowKey.comparability` (different rule or width, overlap) plus
  *     INCOMPLETE_GRAPH for the graph metrics C and W when either window is
  *     INCOMPLETE_EXPANSION_CAP; `comparable` iff none; `delta` iff comparable and both present.
  *   - `dataScope` is copied from the run: REAL_SAMPLE deltas are descriptive only (D4).
  *   - Additivity: asserted ONLY when the non-"all known years" windows form a core
  *     `WindowKey.isPartition` of the "all known years" window: per-window work counts and every
  *     researcher's P must add up; any mismatch is a WINDOW_POPULATION_MISMATCH violation.
  *
  * One plan regardless of the window count: a small (earlier, later, metric) specification frame
  * (comparability decided from the configured windows) is joined with the long-form metrics on each
  * side and the two sides are full-outer-joined. (The first version built one join plan per window
  * pair; with 31 windows that was 464 joined plans in one union and exhausted the heap.)
  *
  * Bound: output rows = 6 x sum over window pairs of |researchers(earlier) U researchers(later)|,
  * i.e. quadratic in the number of windows with distinct start years; each metric row of a window
  * is replicated once per pair it takes part in. Configure few windows for large data.
  *
  * Shuffles: two joins of the spec with the long-form metrics, one full outer join, one join back
  * to the spec; one groupBy/join for additivity. Driver: counts only.
  */
object Temporal:
  /** (metric, metrics column, graph-based) */
  val Metrics: Vector[(CollaborationMetric, String, Boolean)] = Vector(
    (CollaborationMetric.PUBLICATION_COUNT, "publicationCount", false),
    (CollaborationMetric.TOTAL_COAUTHOR_OCCURRENCES, "coauthorOccurrencesObserved", false),
    (CollaborationMetric.AVERAGE_COAUTHORS_PER_PAPER, "averageCoauthorsObserved", false),
    (CollaborationMetric.MAXIMUM_COAUTHORS_ON_ONE_PAPER, "maximumCoauthorsObserved", false),
    (CollaborationMetric.DISTINCT_COAUTHOR_COUNT, "distinctResolvedCoauthors", true),
    (CollaborationMetric.WEIGHTED_DEGREE, "weightedDegree", true)
  )

  def deltas(
      ctx: AnalysisContext,
      metrics: DataFrame,
      completeness: Map[String, GraphCompleteness]
  ): DataFrame =
    val spark = metrics.sparkSession
    val windows = ctx.params.windows.sortBy(w => (w.startYear, w.endYear))
    val pairs = for
      e <- windows
      l <- windows
      if e.startYear < l.startYear
    yield (e.windowKey, l.windowKey)
    // (earlier, later, metric) specification rows: comparability is decided on the driver from the
    // configured windows only (pairs x 6 small rows, no data)
    val specRows = pairs.flatMap { (e, l) =>
      val base = WindowKey.comparability(e, l)
      val incomplete = Seq(e, l).exists(k => completeness(k.value) != GraphCompleteness.COMPLETE)
      val graphLimits = if incomplete then base :+ TemporalLimitation.INCOMPLETE_GRAPH else base
      Metrics.map { (m, _, graph) =>
        val ls = if graph then graphLimits else base
        Row(e.value, l.value, m.toString, ls.isEmpty, ls.map(_.toString))
      }
    }
    val spec = SparkSchemas.rowsToFrame(
      spark,
      specRows,
      StructType(
        Seq(
          StructField("earlierWindowKey", StringType),
          StructField("laterWindowKey", StringType),
          StructField("metric", StringType),
          StructField("comparable", BooleanType),
          StructField("limitations", ArrayType(StringType))
        )
      )
    )
    // long form: one row per (researcher, window, metric)
    val long = metrics
      .select(
        col("researcherId"),
        col("windowKey"),
        explode(array(Metrics.map { (m, c, _) =>
          struct(lit(m.toString).as("metric"), col(c).cast(DoubleType).as("value"))
        }*)).as("m")
      )
      .select(col("researcherId"), col("windowKey"), col("m.metric"), col("m.value"))
      .transform(Common.cut)
    val keys = SideKeys
    val (earlier, later) = deltaSides(spec, long)
    val joined = earlier
      .join(later, keys :+ "researcherId", "full_outer")
      .join(spec, keys)
    conform(
      joined.select(
        col("researcherId").as("subjectId"),
        col("metric"),
        col("earlierWindowKey"),
        col("laterWindowKey"),
        col("ev").as("earlierValue"),
        col("lv").as("laterValue"),
        when(col("comparable") && col("ev").isNotNull && col("lv").isNotNull, col("lv") - col("ev"))
          .as("delta"),
        col("comparable"),
        col("limitations"),
        lit(ctx.dataScope).as("dataScope"),
        lit(Versions.MetricVersion).as("metricVersion"),
        Prov
          .derived(
            ctx,
            Steps.Temporal,
            concat(
              lit("collab-metrics:"),
              col("researcherId"),
              lit("|"),
              col("earlierWindowKey"),
              lit("|"),
              col("laterWindowKey")
            )
          )
          .as("provenance")
      ),
      Tables.TemporalDeltaT.struct
    )

  private val SideKeys = Seq("earlierWindowKey", "laterWindowKey", "metric")

  /** The two inputs of the full outer join of [[deltas]]: the earlier-window and the later-window
    * metric values per (earlierWindowKey, laterWindowKey, metric, researcherId), from the
    * specification frame `spec` and the long-form metrics `long` (researcherId, windowKey, metric,
    * value). Both sides derive their keys from the same `spec` and `long` attributes, so the keys
    * of the later side are re-aliased (fresh attributes, same names, types and values): the full
    * outer join then never relies on the analyzer renewing one side (HA81).
    */
  private[spark] def deltaSides(spec: DataFrame, long: DataFrame): (DataFrame, DataFrame) =
    val earlier = spec
      .select(SideKeys.map(col)*)
      .join(
        long.withColumnRenamed("windowKey", "earlierWindowKey"),
        Seq("earlierWindowKey", "metric")
      )
      .select(
        col("earlierWindowKey"),
        col("laterWindowKey"),
        col("metric"),
        col("researcherId"),
        col("value").as("ev")
      )
    val later = spec
      .select(SideKeys.map(col)*)
      .join(long.withColumnRenamed("windowKey", "laterWindowKey"), Seq("laterWindowKey", "metric"))
      .select(
        col("earlierWindowKey").as("earlierWindowKey"),
        col("laterWindowKey").as("laterWindowKey"),
        col("metric").as("metric"),
        col("researcherId").as("researcherId"),
        col("value").as("lv")
      )
    (earlier, later)

  /** The two inputs of the additivity full outer join: per researcher, `sp` = the summed
    * publication count over the partition windows `parts`, and `pw` = the publication count in the
    * whole window `whole`. Both derive `researcherId` from `metrics`, so `pw` re-aliases it (fresh
    * attribute, same name, type and values; HA81).
    */
  private[spark] def additivitySides(
      metrics: DataFrame,
      parts: Seq[String],
      whole: String
  ): (DataFrame, DataFrame) =
    val sp = metrics
      .where(col("windowKey").isin(parts*))
      .groupBy("researcherId")
      .agg(sum(col("publicationCount")).as("sp"))
    val pw = metrics
      .where(col("windowKey") === whole)
      .select(col("researcherId").as("researcherId"), col("publicationCount").as("pw"))
    (sp, pw)

  /** D6 additivity over a partition of the "all known years" window (see the object doc). */
  def additivity(
      ctx: AnalysisContext,
      metrics: DataFrame,
      coverage: Vector[GraphCoverage]
  ): (Vector[IntegrityViolationV2], Vector[(String, Long)]) =
    val whole = ctx.params.windows.find(_.isAllKnownYears)
    val parts = ctx.params.windows.filterNot(_.isAllKnownYears)
    whole match
      case Some(w)
          if parts.nonEmpty && WindowKey.isPartition(parts.map(_.windowKey), w.windowKey) =>
        val works = coverage.map(c => c.windowKey.value -> c.worksInWindow).toMap
        val partWorks = parts.map(p => works(p.windowKey.value)).sum
        val wholeWorks = works(w.windowKey.value)
        val (sp, pw) =
          additivitySides(metrics, parts.map(_.windowKey.value), w.windowKey.value)
        val mismatches = sp
          .join(pw, Seq("researcherId"), "full_outer")
          .where(coalesce(col("sp"), lit(0L)) =!= coalesce(col("pw"), lit(0L)))
          .count()
        val v = Vector(
          Option.when(partWorks != wholeWorks)(
            Common.violation(
              ctx,
              IntegrityCause.TEMPORAL_PARTITION_WORK_COUNT,
              Some(w.windowKey.value),
              None,
              None,
              1L,
              s"partition windows hold $partWorks works, the whole window $wholeWorks"
            )
          ),
          Option.when(mismatches > 0)(
            Common.violation(
              ctx,
              IntegrityCause.TEMPORAL_PUBLICATION_COUNT_ADDITIVITY,
              Some(w.windowKey.value),
              None,
              None,
              mismatches,
              "researcher publication counts over the partition windows do not add up"
            )
          )
        ).flatten
        (v, Vector("additivityPartitionChecked" -> 1L, "additivityMismatches" -> mismatches))
      case _ => (Vector.empty, Vector("additivityPartitionChecked" -> 0L))
