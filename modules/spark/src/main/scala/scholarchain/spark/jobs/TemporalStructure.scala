package scholarchain.spark.jobs

import org.apache.spark.sql.{Column, DataFrame, Row}
import org.apache.spark.sql.api.java.UDF2
import org.apache.spark.sql.expressions.UserDefinedFunction
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.core.enums.{CommunityStatus, ConvergenceStatus, GraphCompleteness}
import scholarchain.core.enums.TemporalLimitation
import scholarchain.core.model.{ComponentWindowSummary, LargestComponentFlows, PairOverlap}
import scholarchain.core.model.{PartitionComparison, WindowPartitionComparison}
import scholarchain.core.time.WindowKey
import scholarchain.spark.{AnalysisContext, Prov, Steps, Versions}
import scholarchain.spark.metrics.RunMetrics
import scholarchain.spark.output.Tables
import scholarchain.spark.schema.SparkSchemas
import scholarchain.spark.schema.SparkSchemas.conform

/** Job 9, structure part (repair-01): how component membership, community membership, bridge
  * measures and coreness change between configured windows (core researcher-structure-change-v1 and
  * window-partition-comparison-v1; every definition is the one stated at the top of core
  * `AnalyticsStructure.scala`). `Temporal` (coauthor and team-size deltas, temporal_delta) is
  * unchanged.
  *
  *   - Window pairs: every (earlier, later) pair of configured windows with earlier.startYear <
  *     later.startYear (the same pairs as `Temporal.deltas`).
  *   - N = researchers present (a component-membership row) in BOTH windows; every pair and peer
  *     count is over N, self excluded. Community and component IDs are never compared across
  *     windows: only co-membership is (ID-independent; a bijective relabelling of the blocks of
  *     either window leaves every output unchanged).
  *   - limitations = core `WindowKey.comparability(earlier, later)`, then INCOMPLETE_GRAPH when
  *     either window is not COMPLETE, then UNCONVERGED_INPUT when the components or the communities
  *     of either window are not CONVERGED (a window without researchers adds nothing); comparable
  *     iff none. Every comparison value (peer overlaps, pair overlaps, flows, deltas) is None on a
  *     non-comparable row. A side value is None when it is undefined in that window: componentSize
  *     when that window's components did not converge, bridge values when its communities are not
  *     CONVERGED (diagnostic labels are never measured), participation coefficient when undefined
  *     (degree 0), coreness when k-core did not converge. REAL_SAMPLE rows are descriptive only
  *     (D4).
  *   - Contingency counts, never pair enumeration: for each pair and partition kind, the rows of N
  *     (researcher, earlier block, later block) are grouped by earlier block (n_E), later block
  *     (n_L) and both (n_EL). Per researcher: peers e = n_E - 1, l = n_L - 1, n = n_EL - 1. Per
  *     pair: a = sum C(n_E, 2), b = sum C(n_L, 2), r = sum C(n_EL, 2), |N| = sum n_E (one aggregate
  *     per pair; the driver receives one row per pair and kind).
  *   - Largest component flows use each researcher's component size over ALL members of the window
  *     (the window's largestComponentSize from component-window-summary-v1; ties: every component
  *     of that size is largest).
  *
  * Joins: the earlier and the later side of a pair are joined on (earlierWindowKey, laterWindowKey,
  * researcherId); both derive their keys from the same specification frame and membership frame, so
  * every column of the later side is re-aliased (fresh attributes; HA81, as `Temporal.deltaSides`).
  * The contingency counts are joined back by (pair, block) keys; bridge and k-core values are
  * left-joined per side with every column re-aliased. Inputs reused across the sides are cut frames
  * ([[Common.cut]]: the memberships, the k-core state; the pipeline cuts the bridge table before
  * passing it).
  *
  * Shuffles: per partition kind one join of the spec with the membership per side, one inner join
  * of the sides, three groupBy aggregates (n_E, n_L, n_EL) and three joins back, one groupBy per
  * pair; per side one left join with the bridge table and one with the k-core state. Broadcast: the
  * specification frame (pairs x a few columns) only. Cache/checkpoint: the joined N rows of each
  * kind are cut ([[Common.cut]]) before they are aggregated and joined back. Output rows: sum over
  * pairs of |N| researcher rows plus one comparison row per pair (bounded like temporal_delta:
  * quadratic in the number of windows with distinct start years).
  */
object TemporalStructure:
  final case class Result(
      changes: DataFrame,
      comparisons: Vector[WindowPartitionComparison],
      counters: Vector[(String, Long)]
  )

  /** One window pair with its limitations (driver-side, from the configuration and the per-window
    * statuses only).
    */
  final case class PairSpec(
      earlier: WindowKey,
      later: WindowKey,
      limitations: Vector[TemporalLimitation]
  ):
    def comparable: Boolean = limitations.isEmpty

  private val E = "earlierWindowKey"
  private val L = "laterWindowKey"
  private val R = "researcherId"

  /** The configured window pairs (earlier.startYear < later.startYear) with their limitations. */
  def pairSpecs(
      ctx: AnalysisContext,
      completeness: Map[String, GraphCompleteness],
      componentStatus: Map[String, ConvergenceStatus],
      communityStatus: Map[String, CommunityStatus]
  ): Vector[PairSpec] =
    val windows = ctx.params.windows.sortBy(w => (w.startYear, w.endYear))
    def incomplete(k: WindowKey) =
      completeness.get(k.value).exists(_ != GraphCompleteness.COMPLETE)
    def unconverged(k: WindowKey) =
      componentStatus.get(k.value).exists(_ != ConvergenceStatus.CONVERGED) ||
        communityStatus.get(k.value).exists(_ != CommunityStatus.CONVERGED)
    for
      e <- windows
      l <- windows
      if e.startYear < l.startYear
    yield
      val (ek, lk) = (e.windowKey, l.windowKey)
      val base = WindowKey.comparability(ek, lk)
      val graph = Option.when(incomplete(ek) || incomplete(lk))(TemporalLimitation.INCOMPLETE_GRAPH)
      val input =
        Option.when(unconverged(ek) || unconverged(lk))(TemporalLimitation.UNCONVERGED_INPUT)
      PairSpec(ek, lk, (base ++ graph ++ input).distinct)

  private val fractionFn: UDF2[java.lang.Long, java.lang.Long, java.lang.Double] =
    (n, d) =>
      if n == null || d == null || d.longValue <= 0L then null
      else java.lang.Double.valueOf(PartitionComparison.fraction(n.longValue, d.longValue))

  /** num / den as core `PartitionComparison.fraction` (the exact fraction rounded once); null when
    * den <= 0.
    */
  private val fraction: UserDefinedFunction = udf(fractionFn, DoubleType)

  /** The earlier and the later side of every pair of `spec` (columns earlierWindowKey,
    * laterWindowKey) over the membership frame `m` (windowKey, researcherId, block): (pair,
    * researcherId, bE) and (pair, researcherId, bL). Every column of the later side is re-aliased
    * (fresh attributes, same names, types and values), so the join of the two never relies on the
    * analyzer renewing one side (HA81).
    */
  private[spark] def structureSides(spec: DataFrame, m: DataFrame): (DataFrame, DataFrame) =
    val earlier = spec
      .select(col(E), col(L))
      .join(m.withColumnRenamed("windowKey", E), Seq(E))
      .select(col(E), col(L), col(R), col("block").as("bE"))
    val later = spec
      .select(col(E), col(L))
      .join(m.withColumnRenamed("windowKey", L), Seq(L))
      .select(col(E).as(E), col(L).as(L), col(R).as(R), col("block").as("bL"))
    (earlier, later)

  /** Per researcher of N: (pair, researcherId, bE, bL, nE, nL, nEL) by contingency counts, cut. */
  private[spark] def contingency(spec: DataFrame, m: DataFrame): DataFrame =
    val (earlier, later) = structureSides(spec, m)
    val both = earlier.join(later, Seq(E, L, R)).transform(Common.cut)
    def counts(keys: Seq[String], name: String) =
      both
        .groupBy(keys.map(k => col(k).as(k))*)
        .agg(count(lit(1)).as(name))
    both
      .join(counts(Seq(E, L, "bE"), "nE"), Seq(E, L, "bE"))
      .join(counts(Seq(E, L, "bL"), "nL"), Seq(E, L, "bL"))
      .join(counts(Seq(E, L, "bE", "bL"), "nEL"), Seq(E, L, "bE", "bL"))
      .select(col(E), col(L), col(R), col("bE"), col("bL"), col("nE"), col("nL"), col("nEL"))
      .transform(Common.cut)

  /** Per pair (earlier, later): Vector(a, b, r, |N|) of one contingency frame, a = sum over earlier
    * blocks of C(n_E, 2) (exact Long arithmetic: the aggregate sums n (n - 1), halved on the
    * driver). Driver: one row per pair.
    */
  private[spark] def pairCounts(
      cont: DataFrame,
      site: String
  ): Map[(String, String), Vector[Long]] =
    def blockSum(keys: Seq[String], n: String) =
      cont
        .select((keys :+ n).map(col)*)
        .distinct()
        .groupBy(col(E).as(E), col(L).as(L))
        .agg(
          sum(col(n) * (col(n) - 1L)).cast(LongType).as(n + "Twice"),
          sum(col(n)).cast(LongType).as(n + "Members")
        )
    val rows = blockSum(Seq(E, L, "bE"), "nE")
      .join(blockSum(Seq(E, L, "bL"), "nL"), Seq(E, L))
      .join(blockSum(Seq(E, L, "bE", "bL"), "nEL"), Seq(E, L))
      .select(col(E), col(L), col("nETwice"), col("nLTwice"), col("nELTwice"), col("nEMembers"))
      .collect()
      .toVector
    RunMetrics.collected(site, rows.size.toLong)
    rows.map { r =>
      val counts = Vector(r.getLong(2) / 2, r.getLong(3) / 2, r.getLong(4) / 2, r.getLong(5))
      (r.getString(0), r.getString(1)) -> counts
    }.toMap

  private def specFrame(
      spark: org.apache.spark.sql.SparkSession,
      specs: Vector[PairSpec],
      componentWindows: Vector[ComponentWindowSummary],
      communityStatus: Map[String, CommunityStatus],
      kcoreStatus: Map[String, IterationStatus]
  ): DataFrame =
    val byWindow = componentWindows.map(s => s.windowKey.value -> s).toMap
    def compOk(w: String) = byWindow.get(w).exists(_.componentStatus == ConvergenceStatus.CONVERGED)
    def largest(w: String): java.lang.Long =
      byWindow.get(w).flatMap(_.largestComponentSize).map(java.lang.Long.valueOf).orNull
    def commOk(w: String) = communityStatus.get(w).contains(CommunityStatus.CONVERGED)
    def coreOk(w: String) = kcoreStatus.get(w).exists(_.converged)
    val rows = specs.map { s =>
      val (e, l) = (s.earlier.value, s.later.value)
      Row(
        e,
        l,
        s.comparable,
        s.limitations.map(_.toString),
        compOk(e),
        compOk(l),
        commOk(e),
        commOk(l),
        coreOk(e),
        coreOk(l),
        largest(e),
        largest(l)
      )
    }
    SparkSchemas.rowsToFrame(
      spark,
      rows,
      StructType(
        Seq(
          StructField(E, StringType),
          StructField(L, StringType),
          StructField("comparable", BooleanType),
          StructField("limitations", ArrayType(StringType)),
          StructField("eCompOk", BooleanType),
          StructField("lCompOk", BooleanType),
          StructField("eCommOk", BooleanType),
          StructField("lCommOk", BooleanType),
          StructField("eCoreOk", BooleanType),
          StructField("lCoreOk", BooleanType),
          StructField("eLargest", LongType),
          StructField("lLargest", LongType)
        )
      )
    )

  /** `df` with every column re-aliased (fresh attributes, same names, types and values), for a
    * second join with a frame whose attributes already occur on the other side (HA81).
    */
  private def fresh(df: DataFrame): DataFrame = df.select(df.columns.map(c => col(c).as(c))*)

  private def countChange(e: Column, l: Column, comparable: Column): Column =
    struct(
      e.cast(LongType).as("earlier"),
      l.cast(LongType).as("later"),
      when(comparable && e.isNotNull && l.isNotNull, (l - e).cast(LongType)).as("delta")
    )

  private def valueChange(e: Column, l: Column, comparable: Column): Column =
    struct(
      e.cast(DoubleType).as("earlier"),
      l.cast(DoubleType).as("later"),
      when(comparable && e.isNotNull && l.isNotNull, (l - e).cast(DoubleType)).as("delta")
    )

  /** PeerOverlap from contingency counts (present iff `comparable`). */
  private def peers(nE: Column, nL: Column, nEL: Column, comparable: Column): Column =
    val (e, l, r) = (nE - 1L, nL - 1L, nEL - 1L)
    when(
      comparable,
      struct(
        e.as("earlier"),
        l.as("later"),
        r.as("retained"),
        fraction(r, e).as("retention"),
        fraction(r, e + l - r).as("jaccard")
      )
    )

  /** One side's bridge and k-core values, every column re-aliased (fresh attributes). */
  private def side(
      bridges: DataFrame,
      kcore: DataFrame,
      window: String,
      prefix: String
  ): (DataFrame, DataFrame) =
    val b = bridges.select(
      col("windowKey").as(window),
      col(R).as(R),
      col("crossCommunityDegree").as(s"${prefix}Cross"),
      col("distinctNeighbouringCommunities").as(s"${prefix}Neighbours"),
      col("participationCoefficient").as(s"${prefix}Pc")
    )
    val k = kcore.select(
      col("windowKey").as(window),
      col(R).as(R),
      col("core").cast(LongType).as(s"${prefix}Core")
    )
    (b, k)

  /** Job 9 structure tables. `componentMembership` and `communityMembership`: (windowKey,
    * researcherId, componentId / communityId) of every researcher of every window (the cut
    * membership frames of the component and community jobs, or an injected assignment); `bridges`:
    * the bridge_measure table (cut); `kcoreState`: the k-core state (windowKey, researcherId, core;
    * cut); the statuses decide which side values exist.
    */
  def run(
      ctx: AnalysisContext,
      componentMembership: DataFrame,
      communityMembership: DataFrame,
      bridges: DataFrame,
      kcoreState: DataFrame,
      componentWindows: Vector[ComponentWindowSummary],
      communityStatus: Map[String, CommunityStatus],
      kcoreStatus: Map[String, IterationStatus],
      completeness: Map[String, GraphCompleteness]
  ): Result =
    val spark = componentMembership.sparkSession
    val componentStatus = componentWindows.map(s => s.windowKey.value -> s.componentStatus).toMap
    val specs = pairSpecs(ctx, completeness, componentStatus, communityStatus)
    val spec = broadcast(specFrame(spark, specs, componentWindows, communityStatus, kcoreStatus))
    val compM = componentMembership.select(col("windowKey"), col(R), col("componentId").as("block"))
    val commM = communityMembership.select(col("windowKey"), col(R), col("communityId").as("block"))
    val comp = contingency(spec, compM)
    val comm = contingency(spec, commM)
    // component sizes over ALL members of a window (the largest-component rule)
    val sizes = componentMembership
      .groupBy(col("windowKey"), col("componentId"))
      .agg(count(lit(1)).as("size"))
    val sizeE = sizes.select(
      col("windowKey").as(E),
      col("componentId").as("bE"),
      col("size").as("sizeE")
    )
    val sizeL = sizes.select(
      col("windowKey").as(L),
      col("componentId").as("bL"),
      col("size").as("sizeL")
    )
    val (bE, kE) = side(bridges, kcoreState, E, "e")
    val (bL, kL) = side(bridges, kcoreState, L, "l")
    val commCounts = comm.select(
      col(E).as(E),
      col(L).as(L),
      col(R).as(R),
      col("nE").as("cE"),
      col("nL").as("cL"),
      col("nEL").as("cEL")
    )
    val rows = comp
      .join(sizeE, Seq(E, "bE"))
      .join(sizeL, Seq(L, "bL"))
      .join(commCounts, Seq(E, L, R), "left")
      .join(bE, Seq(E, R), "left")
      .join(bL, Seq(L, R), "left")
      .join(kE, Seq(E, R), "left")
      .join(kL, Seq(L, R), "left")
      .join(fresh(spec), Seq(E, L))
    val cmp = col("comparable")
    val compSizeE = when(col("eCompOk"), col("sizeE"))
    val compSizeL = when(col("lCompOk"), col("sizeL"))
    def bridge(okE: String, okL: String, e: String, l: String) =
      (when(col(okE), col(e)), when(col(okL), col(l)))
    val (crossE, crossL) = bridge("eCommOk", "lCommOk", "eCross", "lCross")
    val (nbE, nbL) = bridge("eCommOk", "lCommOk", "eNeighbours", "lNeighbours")
    val (pcE, pcL) = bridge("eCommOk", "lCommOk", "ePc", "lPc")
    val (coreE, coreL) = bridge("eCoreOk", "lCoreOk", "eCore", "lCore")
    val changes = conform(
      rows.select(
        col(R),
        col(E),
        col(L),
        countChange(compSizeE, compSizeL, cmp).as("componentSize"),
        when(col("eCompOk"), col("sizeE") === col("eLargest")).as("inLargestComponentEarlier"),
        when(col("lCompOk"), col("sizeL") === col("lLargest")).as("inLargestComponentLater"),
        peers(col("nE"), col("nL"), col("nEL"), cmp).as("componentPeers"),
        peers(col("cE"), col("cL"), col("cEL"), cmp && col("cE").isNotNull).as("communityPeers"),
        countChange(crossE, crossL, cmp).as("crossCommunityDegree"),
        countChange(nbE, nbL, cmp).as("neighbouringCommunities"),
        valueChange(pcE, pcL, cmp).as("participationCoefficient"),
        countChange(coreE, coreL, cmp).as("coreness"),
        cmp,
        col("limitations"),
        lit(ctx.dataScope).as("dataScope"),
        lit(Versions.StructureMetricVersion).as("metricVersion"),
        Prov
          .derived(
            ctx,
            Steps.TemporalStructure,
            concat(lit("structure-sides:"), col(R), lit("|"), col(E), lit("|"), col(L))
          )
          .as("provenance")
      ),
      Tables.ResearcherStructureChangeT.struct
    )
    // per pair: pair counts of both kinds and the largest-component flows (one row per pair each)
    val compCounts = pairCounts(comp, "temporalStructure.componentPairs")
    val commPairCounts = pairCounts(comm, "temporalStructure.communityPairs")
    val flowRows = comp
      .join(sizeE, Seq(E, "bE"))
      .join(sizeL, Seq(L, "bL"))
      .join(fresh(spec.select(col(E), col(L), col("eLargest"), col("lLargest"))), Seq(E, L))
      .groupBy(col(E).as(E), col(L).as(L))
      .agg(
        sum(Common.flag(col("sizeE") === col("eLargest") && col("sizeL") === col("lLargest")))
          .as("stayed"),
        sum(Common.flag(!(col("sizeE") <=> col("eLargest")) && col("sizeL") === col("lLargest")))
          .as("entered"),
        sum(Common.flag(col("sizeE") === col("eLargest") && !(col("sizeL") <=> col("lLargest"))))
          .as("exited")
      )
      .collect()
      .toVector
    RunMetrics.collected("temporalStructure.largestFlows", flowRows.size.toLong)
    val flows = flowRows.map { r =>
      (r.getString(0), r.getString(1)) -> LargestComponentFlows(
        r.getLong(2),
        r.getLong(3),
        r.getLong(4)
      )
    }.toMap
    val researchers = componentWindows.map(s => s.windowKey.value -> s.researcherCount).toMap
    val comparisons = specs.map { s =>
      val key = (s.earlier.value, s.later.value)
      val counts = compCounts.getOrElse(key, Vector(0L, 0L, 0L, 0L))
      val (a, b, r, n) = (counts(0), counts(1), counts(2), counts(3))
      val earlierN = researchers.getOrElse(s.earlier.value, 0L)
      val laterN = researchers.getOrElse(s.later.value, 0L)
      val community = commPairCounts.getOrElse(key, Vector(0L, 0L, 0L, 0L))
      WindowPartitionComparison(
        earlierWindowKey = s.earlier,
        laterWindowKey = s.later,
        researchersEarlier = earlierN,
        researchersLater = laterN,
        researchersInBoth = n,
        researchersEntered = laterN - n,
        researchersLeft = earlierN - n,
        largestComponent = Option.when(s.comparable)(
          flows.getOrElse(key, LargestComponentFlows(0L, 0L, 0L))
        ),
        componentPairs = Option.when(s.comparable)(PairOverlap.of(a, b, r, n)),
        communityPairs = Option.when(s.comparable)(
          PairOverlap.of(community(0), community(1), community(2), n)
        ),
        comparable = s.comparable,
        limitations = s.limitations,
        dataScope = ctx.params.dataScope,
        metricVersion = Versions.StructureMetricVersion,
        provenance = Prov.record(
          ctx,
          Steps.TemporalStructure,
          Some(s"structure-pair:${s.earlier.value}|${s.later.value}")
        )
      )
    }
    val changeRows = comparisons.map(_.researchersInBoth).sum
    Result(
      changes,
      comparisons,
      Vector(
        "structureChangeRows" -> changeRows,
        "partitionComparisonRows" -> comparisons.size.toLong
      )
    )

  /** The comparison records as a frame of the window_partition_comparison table. */
  def comparisonFrame(r: Result, spark: org.apache.spark.sql.SparkSession): DataFrame =
    SparkSchemas.recordsToFrame(spark, r.comparisons, Tables.WindowPartitionComparisonT.schema)
