package scholarchain.spark.jobs

import scala.collection.mutable

import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.{ArrayType, DecimalType, DoubleType, IntegerType, LongType}
import org.apache.spark.sql.types.StringType
import org.apache.spark.sql.types.{StructField, StructType}

import scholarchain.core.enums.{CommunityAssignmentSource, CommunityStatus, GraphCompleteness}
import scholarchain.core.enums.{IntegrityCause, ParticipationStatus}
import scholarchain.core.model.{IntegrityViolationV2, LabelPropagation}
import scholarchain.core.model.{LabelPropagationAlgorithm, LabelPropagationParameters}
import scholarchain.spark.{AnalysisContext, IdUdfs, Prov, Steps, Versions}
import scholarchain.spark.metrics.RunMetrics
import scholarchain.spark.output.Tables
import scholarchain.spark.schema.SparkSchemas
import scholarchain.spark.schema.SparkSchemas.conform

/** Job 6: communities by label propagation, exactly core [[LabelPropagation]]. The algorithm is a
  * community parameter: label-propagation-v1 ([[propagate]]) by default, label-propagation-v2
  * ([[propagateV2]], core SPEC-P6-LPA-V2) only with `--community-algorithm label-propagation-v2`.
  * The effective version label `p.algorithmVersion` is stamped into `community.algorithmVersion`
  * and bound into every CommunityId, directly and through the parameters digest; dependent tables
  * reach it through their community references.
  *
  *   - Initial label = own researcher ID (both algorithms).
  *   - label-propagation-v1 ([[propagate]]): synchronous update from the PREVIOUS assignment:
  *     score(l) = sum of the weights (jointPublicationCount) of incident edges whose other end has
  *     label l, plus `selfWeight` for the node's own current label; adopt the maximum score, ties
  *     to the code-point-smallest label. Neighbour weight sums are exact Longs; the self weight is
  *     added once, so scores equal the oracle's whenever they are exactly representable (always for
  *     integer self weights).
  *   - label-propagation-v2 ([[propagateV2]]): ID-priority filtered synchronous rounds with the
  *     same-target exemption, one round per iteration. Every node v with label o computes its T1
  *     desired label D(v) from the PREVIOUS assignment under the exact arithmetic contract
  *     (SPEC-P6-LPA-V2 section 2): N(x) = exact Long neighbour weight sums; B = the
  *     code-point-smallest label of maximal N among the neighbour labels other than o; d = N(B) -
  *     N(o); D(v) = B if d > selfWeight, the code-point-smaller of B and o if d == selfWeight, else
  *     o (exact Double comparisons; no N(o) + selfWeight is formed). v moves iff D(v) != o and no
  *     neighbour u <cp v wants to move to a different target; movers apply simultaneously. A
  *     pre-pass ([[v2PrePass]]) fails the run on an edge weight < 1, a self-loop, a duplicate edge
  *     or a window weight total W >= 2^53.
  *   - After update i, per window, the decision is core `LabelPropagation.decide(i, mismatches, p)`
  *     on EXACT counts (no digest is used for any decision), for both algorithms: `mismatches(k-1)`
  *     = the number of nodes whose label after update i differs from their label after update i-k,
  *     k = 1..min(cycleLookback, i). CONVERGED beats CYCLE_DETECTED beats CAP_REACHED. With
  *     `cycleLookback = 1` CYCLE_DETECTED is impossible (core documentation); a cycle of period p
  *     >= 2 is detected iff p <= cycleLookback. Windows terminate independently.
  *     label-propagation-v2 uses rule 2': a repeated assignment is an invariant failure (decide
  *     returns Left), which throws and fails the run before export (exit 1); a v2 window is never
  *     CYCLE_DETECTED.
  *   - CONVERGED means only a stable fixed point of the update rule named by the row's
  *     `algorithmVersion` (label-propagation-v2: a round in which no node wanted to move, also a
  *     fixed point of the label-propagation-v1 update rule in exact arithmetic); it is NOT proof of
  *     an optimal, exact or unique partition. No claim that communities equal components or
  *     cliques.
  *   - Nonconvergence fails the acceptance gate (HA2): every window that ends CYCLE_DETECTED or
  *     CAP_REACHED (label-propagation-v1) or CAP_REACHED (label-propagation-v2) yields exactly one
  *     `COMMUNITY_UNCONVERGED` integrity violation (windowKey = the window, no subject, count 1,
  *     detail = core `LabelPropagation.nonconvergenceDetail`, which starts with the effective
  *     version label). The last computed labels of such a window are still written, with their
  *     status, as diagnostics only; they are not accepted community results (core
  *     `LabelPropagation.isAcceptedResult`).
  *
  * Bounded history, exact comparison (SPEC-P6-SCALE-V2 section 2), both algorithms: every node
  * carries `hist`, its last at most `cycleLookback` labels (`hist(0)` = the current label A_{i-1},
  * `hist(k-1)` = A_{i-k}). After an update the new labels are FULL-OUTER-joined with the previous
  * state over the window's whole node set (a node missing on either side is a run failure, never a
  * mismatch), and one aggregate per window (map-side partial aggregation, so no single task holds a
  * window) counts `mismatch_k` for k = 1..min(L, i). The driver receives one row per active window
  * with at most L Longs, never assignments or digests. The new history is `(A_i, hist...)`
  * truncated to L.
  *
  * Shuffles per iteration (label-propagation-v1): adjacency join, groupBy (windowKey, src, label),
  * a row_number window per node, one full outer join with the previous state, one
  * groupBy(windowKey) aggregate. Checkpointed every `checkpointInterval`. label-propagation-v2 per
  * round: see [[propagateV2]].
  */
object Communities:
  final case class WindowOutcome(status: CommunityStatus, iterations: Int)

  final case class Result(
      labels: DataFrame,
      outcome: Map[String, WindowOutcome],
      membership: DataFrame,
      tables: Map[String, DataFrame],
      violations: Vector[IntegrityViolationV2]
  )

  /** One `COMMUNITY_UNCONVERGED` violation (cause `communities.unconverged`) per window whose
    * outcome is not an accepted result (label-propagation-v1: CYCLE_DETECTED or CAP_REACHED;
    * label-propagation-v2: CAP_REACHED), in window-key order; empty when every window converged.
    * Built on the driver from the per-window outcomes.
    */
  def nonconvergenceViolations(
      ctx: AnalysisContext,
      outcome: Map[String, WindowOutcome]
  ): Vector[IntegrityViolationV2] =
    outcome.toVector.sortBy(_._1).flatMap { (w, o) =>
      LabelPropagation
        .nonconvergenceDetail(o.status, o.iterations, ctx.params.community)
        .map(detail =>
          Common.violation(
            ctx,
            IntegrityCause.COMMUNITIES_UNCONVERGED,
            Some(w),
            None,
            None,
            1L,
            detail
          )
        )
    }

  /** Exact per-window comparison on a state frame that holds, per node, the new `label`, the
    * previous history `prevHist` and the side flags `inNext` / `inPrev` of the full outer join: one
    * row per window with `missing` (nodes present on one side only) and the mismatch counts against
    * prevHist(0)..prevHist(m-1). Driver: one row per window with m + 1 Longs.
    */
  def mismatchCounts(state: DataFrame, m: Int): Map[String, (Long, Vector[Long])] =
    val diffs = (1 to m).map { k =>
      count(when(col("label") =!= col("prevHist").getItem(k - 1), 1)).as(s"d$k")
    }
    val rows = state
      .groupBy("windowKey")
      .agg(count(when(col("inNext").isNull || col("inPrev").isNull, 1)).as("missing"), diffs*)
      .collect()
    RunMetrics.collected("communities.mismatchCounts", rows.length.toLong)
    rows.toVector.map { r =>
      r.getString(0) -> (r.getLong(1), (1 to m).toVector.map(k => r.getLong(1 + k)))
    }.toMap

  def propagate(
      nodes: DataFrame,
      adj: DataFrame,
      p: LabelPropagationParameters,
      interval: Int
  ): (DataFrame, Map[String, WindowOutcome]) =
    require(LabelPropagationParameters.validate(p, "community").isEmpty, "invalid parameters")
    val lookback = p.cycleLookback
    // hist(0) = the current label; at most `lookback` labels per node
    var current = nodes
      .select(
        col("windowKey"),
        col("researcherId"),
        col("researcherId").as("label"),
        array(col("researcherId")).as("hist"),
        lit(null).cast(ArrayType(StringType)).as("prevHist"),
        lit(true).as("inNext"),
        lit(true).as("inPrev")
      )
      .transform(Common.keep)
    var active = Graph.windowsWithNodes(nodes)
    val outcome = mutable.Map[String, WindowOutcome]()
    var i = 0
    while active.nonEmpty do
      i += 1
      val cur = Graph.activeOnly(current, active)
      val own = cur.select(col("windowKey"), col("researcherId").as("src"), col("label").as("own"))
      val contrib = Graph
        .activeOnly(adj, active)
        .join(
          cur.select(col("windowKey"), col("researcherId").as("dst"), col("label")),
          Seq("windowKey", "dst")
        )
        .select(col("windowKey"), col("src"), col("label"), col("weight").as("nsum"))
      val candidates = contrib
        .unionByName(
          own.select(col("windowKey"), col("src"), col("own").as("label"), lit(0L).as("nsum"))
        )
        .groupBy("windowKey", "src", "label")
        .agg(sum(col("nsum")).as("nsum"))
        .join(own, Seq("windowKey", "src"))
        .withColumn(
          "score",
          col("nsum").cast(DoubleType) +
            when(col("label") === col("own"), lit(p.selfWeight)).otherwise(lit(0.0))
        )
      val best = candidates
        .withColumn(
          "rn",
          row_number().over(
            Window.partitionBy("windowKey", "src").orderBy(col("score").desc, col("label").asc)
          )
        )
        .where(col("rn") === 1)
        .select(col("windowKey"), col("src").as("researcherId"), col("label"))
      // the new labels against the previous state over the full node set of the active windows;
      // the new state keeps (A_i, hist...) truncated to the lookback, and the previous history
      // (`prevHist`) for this iteration's exact comparison
      val compared = compareStates(best, cur, lookback)
      val next = Graph.materialize(
        compared.unionByName(
          current
            .where(!col("windowKey").isin(active*))
            .select(stateColumns.map(col)*)
        ),
        i,
        interval
      )
      // every node of an active window had exactly min(lookback, i) history entries
      val m = math.min(lookback, i)
      val stats = mismatchCounts(Graph.activeOnly(next, active), m)
      active.foreach { w =>
        val (missing, mismatches) = stats.getOrElse(
          w,
          throw IllegalStateException(s"label propagation: window $w has no comparison row")
        )
        if missing != 0L then
          throw IllegalStateException(
            s"label propagation: $missing nodes of window $w are missing on one side of the " +
              s"comparison at update $i"
          )
        LabelPropagation.decide(i, mismatches, p) match
          case Left(e) =>
            throw IllegalStateException(s"label propagation: window $w update $i: $e")
          case Right(LabelPropagation.Decision.Stop(status)) =>
            outcome(w) = WindowOutcome(status, i)
          case Right(LabelPropagation.Decision.Continue) => ()
      }
      active = active.filterNot(outcome.contains)
      current.unpersist()
      current = next
    outcome.toVector
      .sortBy(_._1)
      .foreach((w, o) => RunMetrics.iterations("communities", w, o.iterations))
    (current.select("windowKey", "researcherId", "label"), outcome.toMap)

  /** The two inputs of the exact comparison join of [[compareStates]]: `next` = the new labels
    * (windowKey, researcherId, label) and `cur` = the previous state of the active windows.
    *
    * The keys of the `cur` side are re-aliased (fresh attributes, same names, types and values).
    * `next` may carry `cur`'s own key attributes: label-propagation-v2 passes `windowKey` unaliased
    * through [[desireV2]], the reliable checkpoint of `Common.cut` (its LogicalRDD keeps the
    * origin's attributes) and [[movesV2]]; label-propagation-v1 takes `windowKey` from the
    * adjacency, which the pipeline derives from the same attribute as the nodes. With shared key
    * ExprIds, EMR Serverless emr-spark-8.1.0 (Spark 4.1.1-amzn-0, job run 00gag2v3p3pvco0f) was
    * OBSERVED to fail this join with "Conflicting attributes: windowKey" (HA81), while Apache Spark
    * 4.1.1 deduplicates the inputs locally. Amazon's internal reason for the failure is UNPROVED.
    */
  private[spark] def compareSides(next: DataFrame, cur: DataFrame): (DataFrame, DataFrame) =
    (
      next.select(col("windowKey"), col("researcherId"), col("label"), lit(true).as("inNext")),
      cur.select(
        col("windowKey").as("windowKey"),
        col("researcherId").as("researcherId"),
        col("hist").as("prevHist"),
        lit(true).as("inPrev")
      )
    )

  /** The new labels against the previous state over the full node set of the active windows (both
    * algorithms): a FULL OUTER join on (windowKey, researcherId); the new state keeps (A_i,
    * hist...) truncated to the lookback, and the previous history (`prevHist`) and the side flags
    * for this iteration's exact comparison ([[mismatchCounts]]).
    */
  private[spark] def compareStates(next: DataFrame, cur: DataFrame, lookback: Int): DataFrame =
    val (left, right) = compareSides(next, cur)
    left
      .join(right, Seq("windowKey", "researcherId"), "full_outer")
      .select(
        col("windowKey"),
        col("researcherId"),
        col("label"),
        slice(concat(array(col("label")), col("prevHist")), 1, lookback).as("hist"),
        col("prevHist"),
        col("inNext"),
        col("inPrev")
      )

  /** Columns of the propagation state (see [[propagate]]). */
  private val stateColumns =
    Vector("windowKey", "researcherId", "label", "hist", "prevHist", "inNext", "inPrev")

  /** 2^53 (the label-propagation-v2 bound on a window's total edge weight W). */
  private val TwoPow53: BigInt = BigInt(1) << 53

  /** label-propagation-v2 pre-pass (core SPEC-P6-LPA-V2 assumptions A1-A3): over the adjacency
    * (both directions of every edge, columns windowKey, src, dst, weight), per window, the run
    * FAILS (IllegalStateException; exit 1, before any round) on
    *   - an edge weight that is null or < 1 (A1; the weight column must be integral, LongType or
    *     IntegerType, so every weight is an integer),
    *   - a self-loop (src == dst),
    *   - a duplicate edge: a (windowKey, src, dst) adjacency row more than once, which is a
    *     duplicate (windowKey, researcherA, researcherB) edge or the same pair in both orientations
    *     (A3),
    *   - a total edge weight W >= 2^53 (A2; W = half the adjacency weight sum, summed as
    *     DECIMAL(38,0), so the check itself cannot overflow).
    *
    * One aggregate per window; the driver receives one row per window with four numbers. Nothing is
    * merged or repaired. label-propagation-v1 has no such pre-pass.
    */
  def v2PrePass(adj: DataFrame): Unit =
    val weightType = adj.schema("weight").dataType
    if weightType != LongType && weightType != IntegerType then
      throw IllegalStateException(
        "label-propagation-v2 pre-pass: edge weights must be integers, the weight column is " +
          weightType.toString
      )
    val perWindow = adj
      .groupBy("windowKey")
      .agg(
        count(when(col("weight").isNull || col("weight") < 1, 1)).as("badWeights"),
        count(when(col("src") === col("dst"), 1)).as("selfLoops"),
        sum(col("weight").cast(DecimalType(38, 0))).as("twiceW")
      )
    val duplicates = adj
      .groupBy("windowKey", "src", "dst")
      .agg(count(lit(1)).as("c"))
      .where(col("c") > 1)
      .groupBy("windowKey")
      .agg(count(lit(1)).as("duplicates"))
    val rows = perWindow
      .join(duplicates, Seq("windowKey"), "left")
      .select(
        col("windowKey"),
        col("badWeights"),
        col("selfLoops"),
        coalesce(col("duplicates"), lit(0L)).as("duplicates"),
        col("twiceW")
      )
      .collect()
    RunMetrics.collected("communities.v2PrePass", rows.length.toLong)
    val failures = rows.toVector
      .map { r =>
        val w = r.getString(0)
        val twiceW = if r.isNullAt(4) then BigInt(0) else BigInt(r.getDecimal(4).toBigInteger)
        val (bad, loops, dups) = (r.getLong(1), r.getLong(2), r.getLong(3))
        val problems = Vector(
          Option.when(bad > 0)(s"$bad adjacency rows with a weight < 1 or null"),
          Option.when(loops > 0)(s"$loops self-loop adjacency rows"),
          Option.when(dups > 0)(s"$dups duplicate adjacency rows (windowKey, src, dst)"),
          Option.when(twiceW >= TwoPow53 * 2)(s"total edge weight ${twiceW / 2} >= 2^53")
        ).flatten
        w -> problems
      }
      .filter(_._2.nonEmpty)
      .sortBy(_._1)
    if failures.nonEmpty then
      throw IllegalStateException(
        "label-propagation-v2 pre-pass failed (SPEC-P6-LPA-V2 A1-A3): " +
          failures.map((w, ps) => s"window $w: ${ps.mkString(", ")}").mkString("; ")
      )

  /** The label-propagation-v2 desired label of every node (one round, core SPEC-P6-LPA-V2 section
    * 2, implementation form). `labels` = (windowKey, researcherId, label), the current assignment
    * A_{i-1} over the whole node set; `adj` = (windowKey, src, dst, weight), both directions of
    * every edge (integral weights). Result: (windowKey, researcherId, own, target), one row per
    * node of `labels`, `own` = A_{i-1}(v), `target` = D(v):
    *   - N(x) = the exact Long sum of the weights of v's edges to neighbours labelled x (groupBy
    *     (windowKey, src, label)); the candidate labels are own and the labels held by v's
    *     neighbours;
    *   - B = the first row of row_number over (windowKey, src) ordered by (label == own) ascending,
    *     N descending, label ascending (Spark binary string order = code-point order): the
    *     code-point-smallest label of maximal N among the neighbour labels other than own; null
    *     when there is none (no neighbour, or every neighbour holds own), and then D(v) = own;
    *   - nOwn = coalesce(N(own), 0L); d = N(B) - nOwn, a Long (|d| <= W < 2^53, pre-pass);
    *   - D(v) = B if d.cast(Double) > selfWeight, least(B, own) if d.cast(Double) == selfWeight,
    *     own otherwise. Both comparisons are exact; no N(own) + selfWeight is formed (null-safe: a
    *     null B gives own).
    */
  def desireV2(labels: DataFrame, adj: DataFrame, selfWeight: Double): DataFrame =
    val own =
      labels.select(col("windowKey"), col("researcherId").as("src"), col("label").as("own"))
    val sums = adj
      .join(
        labels.select(col("windowKey"), col("researcherId").as("dst"), col("label")),
        Seq("windowKey", "dst")
      )
      .groupBy("windowKey", "src", "label")
      .agg(sum(col("weight").cast(LongType)).as("n"))
      .join(own, Seq("windowKey", "src"))
    val node = Window.partitionBy("windowKey", "src")
    val isOwn = col("label") === col("own")
    val best = sums
      .withColumn("nOwnRaw", max(when(isOwn, col("n"))).over(node))
      .withColumn(
        "rn",
        row_number().over(node.orderBy(isOwn.asc, col("n").desc, col("label").asc))
      )
      .where(col("rn") === 1)
      .select(
        col("windowKey"),
        col("src"),
        when(!isOwn, col("label")).as("b"),
        when(!isOwn, col("n")).as("nB"),
        coalesce(col("nOwnRaw"), lit(0L)).as("nOwn")
      )
    val d = (col("nB") - col("nOwn")).cast(DoubleType)
    val s = lit(selfWeight)
    own
      .join(best, Seq("windowKey", "src"), "left")
      .select(
        col("windowKey"),
        col("src").as("researcherId"),
        col("own"),
        when(col("b").isNull, col("own"))
          .when(d > s, col("b"))
          .when(d === s, least(col("b"), col("own")))
          .otherwise(col("own"))
          .as("target")
      )

  /** The label-propagation-v2 movers of one round (same-target exemption): `desire` = the output of
    * [[desireV2]]; v WANTS iff target != own; v MOVES iff it wants and no neighbour u with u < v
    * (binary = code-point order) wants with a target different from D(v). The block join pairs
    * every wanting v (as src) with its wanting neighbours u (as dst) with u < v and aggregates min
    * and max of their targets per v; v is blocked iff either differs from D(v). Result: (windowKey,
    * researcherId, label) = A_i, one row per row of `desire` (movers take D(v), every other node
    * keeps own).
    */
  def movesV2(desire: DataFrame, adj: DataFrame): DataFrame =
    val wanting = desire.where(col("target") =!= col("own"))
    val blocked = adj
      .join(
        wanting.select(col("windowKey"), col("researcherId").as("src"), col("target")),
        Seq("windowKey", "src")
      )
      .join(
        wanting.select(col("windowKey"), col("researcherId").as("dst"), col("target").as("tu")),
        Seq("windowKey", "dst")
      )
      .where(col("dst") < col("src"))
      .groupBy("windowKey", "src", "target")
      .agg(min(col("tu")).as("tMin"), max(col("tu")).as("tMax"))
      .where(col("tMin") =!= col("target") || col("tMax") =!= col("target"))
      .select(col("windowKey"), col("src").as("researcherId"), lit(true).as("blocked"))
    desire
      .join(blocked, Seq("windowKey", "researcherId"), "left")
      .select(
        col("windowKey"),
        col("researcherId"),
        when(col("target") =!= col("own") && col("blocked").isNull, col("target"))
          .otherwise(col("own"))
          .as("label")
      )

  /** label-propagation-v2 (core SPEC-P6-LPA-V2): ID-priority filtered synchronous rounds with the
    * same-target exemption, exactly core `LabelPropagation.run` with algorithm Some(V2).
    *
    *   - [[v2PrePass]] first: weight < 1, self-loop, duplicate edge or W >= 2^53 in any window
    *     fails the run (IllegalStateException) before any round.
    *   - Round i (one iteration): [[desireV2]] on A_{i-1} of the active windows, cut (reliable
    *     checkpoint, so the block join and the next state read it once); [[movesV2]] gives A_i.
    *   - History, exact comparison and termination exactly as in [[propagate]]: the full outer join
    *     with the previous state, `hist` truncated to cycleLookback, [[mismatchCounts]], and core
    *     `LabelPropagation.decide(i, mismatches, p)` per window; a Left (for v2 also rule 2',
    *     `LabelPropagation.V2CycleInvariantMessage`) throws IllegalStateException and fails the run
    *     before export (exit 1). Windows stop independently (CONVERGED or CAP_REACHED); the state
    *     is materialized on the same checkpoint schedule (every `interval` rounds); the superseded
    *     state and desire frames are unpersisted every round.
    *   - `iterations` = rounds, recorded with `RunMetrics.iterations("communities", ...)`.
    *
    * Shuffles per round: adjacency join and groupBy (windowKey, src, label), one window per node
    * (two window functions), a left join with the node set (desire, then checkpointed); the block
    * join (adjacency x wanting x wanting) and its groupBy; a left join of the blocked nodes; the
    * full outer join with the previous state and one groupBy(windowKey) aggregate.
    */
  def propagateV2(
      nodes: DataFrame,
      adj: DataFrame,
      p: LabelPropagationParameters,
      interval: Int
  ): (DataFrame, Map[String, WindowOutcome]) =
    require(LabelPropagationParameters.validate(p, "community").isEmpty, "invalid parameters")
    require(
      p.effectiveAlgorithm == LabelPropagationAlgorithm.V2,
      "propagateV2 needs community parameters with algorithm label-propagation-v2"
    )
    v2PrePass(adj)
    val lookback = p.cycleLookback
    var current = nodes
      .select(
        col("windowKey"),
        col("researcherId"),
        col("researcherId").as("label"),
        array(col("researcherId")).as("hist"),
        lit(null).cast(ArrayType(StringType)).as("prevHist"),
        lit(true).as("inNext"),
        lit(true).as("inPrev")
      )
      .transform(Common.keep)
    var active = Graph.windowsWithNodes(nodes)
    val outcome = mutable.Map[String, WindowOutcome]()
    var i = 0
    while active.nonEmpty do
      i += 1
      val cur = Graph.activeOnly(current, active)
      val activeAdj = Graph.activeOnly(adj, active)
      val desire = desireV2(
        cur.select(col("windowKey"), col("researcherId"), col("label")),
        activeAdj,
        p.selfWeight
      ).transform(Common.cut)
      val moved = movesV2(desire, activeAdj)
      val compared = compareStates(moved, cur, lookback)
      val next = Graph.materialize(
        compared.unionByName(
          current
            .where(!col("windowKey").isin(active*))
            .select(stateColumns.map(col)*)
        ),
        i,
        interval
      )
      val m = math.min(lookback, i)
      val stats = mismatchCounts(Graph.activeOnly(next, active), m)
      active.foreach { w =>
        val (missing, mismatches) = stats.getOrElse(
          w,
          throw IllegalStateException(s"label propagation: window $w has no comparison row")
        )
        if missing != 0L then
          throw IllegalStateException(
            s"label propagation: $missing nodes of window $w are missing on one side of the " +
              s"comparison at update $i"
          )
        LabelPropagation.decide(i, mismatches, p) match
          case Left(e) =>
            throw IllegalStateException(s"label propagation: window $w update $i: $e")
          case Right(LabelPropagation.Decision.Stop(status)) =>
            outcome(w) = WindowOutcome(status, i)
          case Right(LabelPropagation.Decision.Continue) => ()
      }
      active = active.filterNot(outcome.contains)
      desire.unpersist()
      current.unpersist()
      current = next
    outcome.toVector
      .sortBy(_._1)
      .foreach((w, o) => RunMetrics.iterations("communities", w, o.iterations))
    (current.select("windowKey", "researcherId", "label"), outcome.toMap)

  def run(
      ctx: AnalysisContext,
      nodes: DataFrame,
      edges: DataFrame,
      adj: DataFrame,
      completeness: Map[String, GraphCompleteness]
  ): Result =
    val spark = nodes.sparkSession
    val p = ctx.params.community
    val (labels, outcome) = p.effectiveAlgorithm match
      case LabelPropagationAlgorithm.V1 => propagate(nodes, adj, p, ctx.checkpointInterval)
      case LabelPropagationAlgorithm.V2 => propagateV2(nodes, adj, p, ctx.checkpointInterval)
    val groups = labels
      .groupBy("windowKey", "label")
      .agg(min(col("researcherId")).as("minimumMember"), count(lit(1)).as("size"))
      .withColumn(
        "communityId",
        IdUdfs.communityId(
          col("windowKey"),
          lit(p.algorithmVersion),
          lit(p.digest),
          col("minimumMember")
        )
      )
    val membership = labels
      .join(groups, Seq("windowKey", "label"))
      .select("windowKey", "researcherId", "communityId")
      .transform(Common.cut)
    val statusF = broadcast(outcomeFrame(spark, outcome, completeness))
    val withCommunities = Bridges.edgeCommunities(edges, membership)
    val internal = withCommunities
      .where(col("communityA") === col("communityB"))
      .groupBy(col("windowKey"), col("communityA").as("communityId"))
      .agg(count(lit(1)).as("internalEdgeCount"), sum(col("weight")).as("internalWeight"))
    val community = conform(
      groups
        .join(internal, Seq("windowKey", "communityId"), "left")
        .join(statusF, Seq("windowKey"))
        .select(
          col("communityId"),
          col("windowKey"),
          lit(p.algorithmVersion).as("algorithmVersion"),
          lit(p.digest).as("parametersDigest"),
          col("minimumMember"),
          col("size"),
          coalesce(col("internalEdgeCount"), lit(0L)).as("internalEdgeCount"),
          coalesce(col("internalWeight"), lit(0L)).as("internalWeight"),
          col("communityStatus").as("status"),
          col("iterations"),
          lit(p.iterationCap).as("iterationCap"),
          lit(p.cycleLookback).as("cycleLookback"),
          lit(CommunityAssignmentSource.LABEL_PROPAGATION.toString).as("assignmentSource"),
          col("graphCompleteness"),
          Prov
            .derived(ctx, Steps.Communities, concat(lit("community-members:"), col("communityId")))
            .as("provenance")
        ),
      Tables.CommunityT.struct
    )
    val membershipTable = conform(
      membership
        .join(statusF, Seq("windowKey"))
        .select(
          col("researcherId"),
          col("windowKey"),
          col("communityId"),
          col("communityStatus").as("status"),
          lit(CommunityAssignmentSource.LABEL_PROPAGATION.toString).as("assignmentSource"),
          col("graphCompleteness"),
          Prov
            .derived(ctx, Steps.Communities, concat(lit("community:"), col("communityId")))
            .as("provenance")
        ),
      Tables.CommunityMembershipT.struct
    )
    val cross = conform(
      withCommunities
        .where(col("communityA") =!= col("communityB"))
        .join(statusF, Seq("windowKey"))
        .select(
          col("edgeId"),
          col("researcherA"),
          col("researcherB"),
          col("windowKey"),
          col("communityA"),
          col("communityB"),
          col("weight").as("jointPublicationCount"),
          col("communityStatus"),
          col("graphCompleteness"),
          lit(Versions.Policy).as("policyVersion"),
          Prov
            .derived(ctx, Steps.Communities, concat(lit("coauthored-with:"), col("edgeId")))
            .as("provenance")
        ),
      Tables.CrossCommunityEdgeT.struct
    )
    Result(
      labels,
      outcome,
      membership,
      Map(
        Tables.CommunityT.name -> community,
        Tables.CommunityMembershipT.name -> membershipTable,
        Tables.CrossCommunityEdgeT.name -> cross
      ),
      nonconvergenceViolations(ctx, outcome)
    )

  /** windowKey, communityStatus, iterations, graphCompleteness (small, broadcast). */
  def outcomeFrame(
      spark: SparkSession,
      outcome: Map[String, WindowOutcome],
      completeness: Map[String, GraphCompleteness]
  ): DataFrame =
    SparkSchemas.rowsToFrame(
      spark,
      outcome.toVector.sortBy(_._1).map { (w, o) =>
        Row(w, o.status.toString, o.iterations, completeness(w).toString)
      },
      StructType(
        Seq(
          StructField("windowKey", StringType),
          StructField("communityStatus", StringType),
          StructField("iterations", IntegerType),
          StructField("graphCompleteness", StringType)
        )
      )
    )

/** Job 7: bridge measures given a community assignment (D7; only these three, no betweenness):
  * cross-community degree, distinct neighbouring communities, and the UNWEIGHTED participation
  * coefficient P_i = 1 - sum_s (k_is / k_i)^2 with k = edge counts (core `BridgeMeasure.compute`
  * with UNWEIGHTED_EDGE_COUNT). Degree 0: no value, UNDEFINED_ZERO_DEGREE (never NaN).
  *
  * The assignment is a frame (windowKey, researcherId, communityId, communityStatus,
  * assignmentSource): LABEL_PROPAGATION output in a run, INJECTED_FIXTURE in tests that check the
  * measures independently of the community algorithm.
  *
  * Shuffles: adjacency join with the assignment, groupBy (windowKey, src, community), groupBy
  * (windowKey, src), join back to the assignment.
  */
object Bridges:
  def edgeCommunities(edges: DataFrame, membership: DataFrame): DataFrame =
    edges
      .join(
        membership.select(
          col("windowKey"),
          col("researcherId").as("researcherA"),
          col("communityId").as("communityA")
        ),
        Seq("windowKey", "researcherA")
      )
      .join(
        membership.select(
          col("windowKey"),
          col("researcherId").as("researcherB"),
          col("communityId").as("communityB")
        ),
        Seq("windowKey", "researcherB")
      )

  def run(
      ctx: AnalysisContext,
      assignment: DataFrame,
      adj: DataFrame,
      completeness: Map[String, GraphCompleteness]
  ): DataFrame =
    val spark = assignment.sparkSession
    val counts = adj
      .join(
        assignment
          .select(col("windowKey"), col("researcherId").as("dst"), col("communityId").as("nc")),
        Seq("windowKey", "dst")
      )
      .groupBy("windowKey", "src", "nc")
      .agg(count(lit(1)).as("k"))
    val perNode = counts
      .join(
        assignment
          .select(col("windowKey"), col("researcherId").as("src"), col("communityId").as("own")),
        Seq("windowKey", "src")
      )
      .groupBy(col("windowKey"), col("src").as("researcherId"))
      .agg(
        sum(col("k")).as("degree"),
        sum(when(col("nc") =!= col("own"), col("k")).otherwise(lit(0L))).as("crossCommunityDegree"),
        count(when(col("nc") =!= col("own"), 1)).as("distinctNeighbouringCommunities"),
        sum(col("k") * col("k")).as("sumSquares")
      )
    val compF = broadcast(Common.completenessFrame(spark, completeness))
    val degree = coalesce(col("degree"), lit(0L))
    conform(
      assignment
        .join(perNode, Seq("windowKey", "researcherId"), "left")
        .join(compF, Seq("windowKey"))
        .select(
          col("researcherId"),
          col("windowKey"),
          col("communityId"),
          col("communityStatus"),
          col("assignmentSource"),
          lit("UNWEIGHTED_EDGE_COUNT").as("weighting"),
          degree.as("degree"),
          coalesce(col("crossCommunityDegree"), lit(0L)).as("crossCommunityDegree"),
          coalesce(col("distinctNeighbouringCommunities"), lit(0L))
            .as("distinctNeighbouringCommunities"),
          when(
            degree > 0,
            lit(1.0) - col("sumSquares").cast(DoubleType) /
              (col("degree").cast(DoubleType) * col("degree").cast(DoubleType))
          ).as("participationCoefficient"),
          when(degree > 0, lit(ParticipationStatus.DEFINED.toString))
            .otherwise(lit(ParticipationStatus.UNDEFINED_ZERO_DEGREE.toString))
            .as("participationStatus"),
          col("graphCompleteness"),
          Prov
            .derived(
              ctx,
              Steps.Bridges,
              concat(lit("community-membership:"), col("researcherId"), lit("|"), col("windowKey"))
            )
            .as("provenance")
        ),
      Tables.BridgeMeasureT.struct
    )

  /** The LPA assignment in the form [[run]] expects. */
  def assignmentOf(communities: Communities.Result): DataFrame =
    val spark = communities.labels.sparkSession
    val statusRows =
      communities.outcome.toVector.sortBy(_._1).map((w, o) => Row(w, o.status.toString))
    val statusF = SparkSchemas.rowsToFrame(
      spark,
      statusRows,
      StructType(
        Seq(StructField("windowKey", StringType), StructField("communityStatus", StringType))
      )
    )
    communities.membership
      .join(broadcast(statusF), Seq("windowKey"))
      .withColumn("assignmentSource", lit(CommunityAssignmentSource.LABEL_PROPAGATION.toString))
