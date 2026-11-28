package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.{array, col, lit}
import org.apache.spark.sql.types.{ArrayType, DoubleType, LongType, StringType}
import org.apache.spark.sql.types.{StructField, StructType}

import scholarchain.core.model.{LabelPropagationAlgorithm, LabelPropagationParameters}
import scholarchain.spark.Ids.r
import scholarchain.spark.jobs.{Canonical, Collaboration, Common, Communities, Graph, Temporal}
import scholarchain.spark.schema.SparkSchemas

/** HA81 (label-propagation-v2). OBSERVED on EMR Serverless emr-spark-8.1.0 (Spark 4.1.1-amzn-0),
  * job run 00gag2v3p3pvco0f: `[INTERNAL_ERROR] Failure when resolving conflicting references in
  * Join ... Conflicting attributes: "windowKey"` at the full outer comparison join of
  * `Communities.propagateV2`. The two inputs of that join shared key ExprIds; Apache Spark 4.1.1
  * deduplicates such inputs locally (the same code and inputs succeeded on local[2]). Amazon's
  * internal reason for the failure is UNPROVED.
  *
  * Invariant tested here, independent of any analyzer's deduplication: the two analysed inputs
  * share NO output attribute (ExprId) for the Communities comparison join (`propagate` and
  * `propagateV2`, through `Communities.compareSides`) and for the two Temporal full outer joins
  * (`Temporal.deltas`, `Temporal.additivity`). The module's fourth full outer join,
  * `Reconciliation.scala:134`, is not covered by this suite; code review found that its two inputs
  * share no key attributes, and it ran on EMR before the failure. Before the fix, the
  * label-propagation-v2 comparison inputs shared `windowKey`: `cur.windowKey` flows unaliased
  * through `desireV2`, the reliable checkpoint of `Common.cut` (whose LogicalRDD keeps the origin's
  * attributes) and `movesV2`, so `moved.windowKey` IS `cur.windowKey`, in round 1 and in every
  * later round.
  */
class JoinAttributeSuite extends SparkSuite:
  private def spark = TestSpark.spark
  private val W = Params.Y2020.windowKey.value

  /** The output attributes of `left` whose ExprId also occurs in the output of `right`. */
  private def shared(left: DataFrame, right: DataFrame): Seq[String] =
    val ids = right.queryExecution.analyzed.output.map(_.exprId).toSet
    left.queryExecution.analyzed.output.filter(a => ids.contains(a.exprId)).map(_.name)

  private def exprId(df: DataFrame, name: String) =
    df.queryExecution.analyzed.output.find(_.name == name).get.exprId

  /** The initial propagation state, exactly as `propagate` / `propagateV2` build it. */
  private def initialState(nodes: DataFrame): DataFrame =
    nodes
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

  test("label-propagation-v2: comparison join inputs share no attribute (real round 1)") {
    // path 1-2-3-4, one window; round 1 of propagateV2 built through the real code path
    val ids = (1 to 4).map(r)
    val nodes = GraphFrames.nodes(W, ids)
    val adj = Graph.adjacency(
      GraphFrames.edges(W, Seq((ids(0), ids(1), 1L), (ids(1), ids(2), 2L), (ids(2), ids(3), 1L)))
    )
    val active = Vector(W)
    val cur = Graph.activeOnly(initialState(nodes), active)
    val activeAdj = Graph.activeOnly(adj, active)
    val desire = Communities
      .desireV2(cur.select(col("windowKey"), col("researcherId"), col("label")), activeAdj, 1.0)
      .transform(Common.cut)
    val moved = Communities.movesV2(desire, activeAdj)
    // the mechanism: windowKey passes unaliased through desireV2, the checkpoint and movesV2
    assertEquals(exprId(moved, "windowKey"), exprId(cur, "windowKey"))
    val (left, right) = Communities.compareSides(moved, cur)
    assertEquals(shared(left, right), Seq.empty[String])
    // the comparison itself: one row per node, both sides present, history (A_1, A_0)
    val cmp = Communities.compareStates(moved, cur, 4).collect().toVector
    assertEquals(cmp.size, 4)
    assert(cmp.forall(x => x.getAs[Any]("inNext") != null && x.getAs[Any]("inPrev") != null))
    assert(cmp.forall(x => x.getSeq[String](x.fieldIndex("hist")).size == 2))
  }

  /** The propagateV2 state columns (`Communities.stateColumns` is private; same list). */
  private val StateColumns =
    Vector("windowKey", "researcherId", "label", "hist", "prevHist", "inNext", "inPrev")

  for interval <- Seq(1, 2) do
    test(s"v2: round-2 comparison inputs share no attribute (interval $interval)") {
      // round 2 built from round 1 exactly as propagateV2 does: compareStates, union with the
      // inactive windows' state, Graph.materialize (interval 1: reliable checkpoint at round 1;
      // interval 2: persisted only), activeOnly; then desireV2, Common.cut, movesV2 again
      val ids = (1 to 4).map(r)
      val nodes = GraphFrames.nodes(W, ids)
      val adj = Graph.adjacency(
        GraphFrames.edges(W, Seq((ids(0), ids(1), 1L), (ids(1), ids(2), 2L), (ids(2), ids(3), 1L)))
      )
      val active = Vector(W)
      val activeAdj = Graph.activeOnly(adj, active)
      def round(cur: DataFrame): DataFrame =
        val desire = Communities
          .desireV2(cur.select(col("windowKey"), col("researcherId"), col("label")), activeAdj, 1.0)
          .transform(Common.cut)
        Communities.movesV2(desire, activeAdj)
      val current1 = initialState(nodes)
      val cur1 = Graph.activeOnly(current1, active)
      val moved1 = round(cur1)
      val next1 = Graph.materialize(
        Communities
          .compareStates(moved1, cur1, 4)
          .unionByName(
            current1.where(!col("windowKey").isin(active*)).select(StateColumns.map(col)*)
          ),
        1,
        interval
      )
      val cur2 = Graph.activeOnly(next1, active)
      val moved2 = round(cur2)
      // the mechanism at round 2: windowKey of the round-1 state flows through to moved2
      assertEquals(exprId(moved2, "windowKey"), exprId(cur2, "windowKey"))
      val (left, right) = Communities.compareSides(moved2, cur2)
      assertEquals(shared(left, right), Seq.empty[String])
      val cmp = Communities.compareStates(moved2, cur2, 4).collect().toVector
      assertEquals(cmp.size, 4)
      assert(cmp.forall(x => x.getAs[Any]("inNext") != null && x.getAs[Any]("inPrev") != null))
      assert(cmp.forall(x => x.getSeq[String](x.fieldIndex("hist")).size == 3))
    }

  test("production lineage: nodes and adjacency share windowKey; v1 comparison inputs do not") {
    // Collaboration builds nodes and edges from one windowKey attribute (workWindows), so the
    // adjacency's windowKey IS the nodes' windowKey; label-propagation-v1's new labels take
    // windowKey from the adjacency, so its comparison join (round 1) would share it as well
    val ctx = Params.ctx()
    val collab = Collaboration.run(ctx, Canonical.run(ctx, F1.fixture.frames), 1L)
    val adj = Graph.adjacency(collab.edges)
    assertEquals(exprId(adj, "windowKey"), exprId(collab.nodes, "windowKey"))
    val cur = initialState(collab.nodes)
    val labelsFromAdj =
      adj.select(col("windowKey"), col("src").as("researcherId"), col("dst").as("label"))
    val (left, right) = Communities.compareSides(labelsFromAdj, cur)
    assertEquals(shared(left, right), Seq.empty[String])
    // both algorithms run to completion on these frames
    val v1 = LabelPropagationParameters(1.0, 10, 2)
    val v2 = LabelPropagationParameters(1.0, 10, 2, Some(LabelPropagationAlgorithm.V2))
    val n = collab.nodes.count()
    assertEquals(Communities.propagate(collab.nodes, adj, v1, 2)._1.count(), n)
    assertEquals(Communities.propagateV2(collab.nodes, adj, v2, 2)._1.count(), n)
  }

  test("temporal deltas: the full outer join inputs share no attribute") {
    val spec = SparkSchemas.rowsToFrame(
      spark,
      Seq(Row("e", "l", "PUBLICATION_COUNT")),
      StructType(
        Seq(
          StructField("earlierWindowKey", StringType),
          StructField("laterWindowKey", StringType),
          StructField("metric", StringType)
        )
      )
    )
    val long = SparkSchemas.rowsToFrame(
      spark,
      Seq(Row(r(1), "e", "PUBLICATION_COUNT", 1.0), Row(r(1), "l", "PUBLICATION_COUNT", 2.0)),
      StructType(
        Seq(
          StructField("researcherId", StringType),
          StructField("windowKey", StringType),
          StructField("metric", StringType),
          StructField("value", DoubleType)
        )
      )
    )
    val (earlier, later) = Temporal.deltaSides(spec, long)
    assertEquals(shared(earlier, later), Seq.empty[String])
  }

  test("temporal additivity: the full outer join inputs share no attribute") {
    val metrics = SparkSchemas.rowsToFrame(
      spark,
      Seq(Row(r(1), "a", 1L), Row(r(1), "b", 1L), Row(r(1), "all", 2L)),
      StructType(
        Seq(
          StructField("researcherId", StringType),
          StructField("windowKey", StringType),
          StructField("publicationCount", LongType)
        )
      )
    )
    val (sp, pw) = Temporal.additivitySides(metrics, Seq("a", "b"), "all")
    assertEquals(shared(sp, pw), Seq.empty[String])
  }

  test("repair-01 temporal structure: the earlier/later side join inputs share no attribute") {
    val spec = SparkSchemas.rowsToFrame(
      spark,
      Seq(Row("e", "l")),
      StructType(
        Seq(StructField("earlierWindowKey", StringType), StructField("laterWindowKey", StringType))
      )
    )
    val membership = SparkSchemas.rowsToFrame(
      spark,
      Seq(Row("e", r(1), "b1"), Row("e", r(2), "b1"), Row("l", r(1), "b2"), Row("l", r(2), "b3")),
      StructType(
        Seq(
          StructField("windowKey", StringType),
          StructField("researcherId", StringType),
          StructField("block", StringType)
        )
      )
    )
    val (earlier, later) =
      scholarchain.spark.jobs.TemporalStructure.structureSides(spec, membership)
    assertEquals(shared(earlier, later), Seq.empty[String])
    // the contingency counts over the joined sides: r1 and r2 together before, apart after
    val c = scholarchain.spark.jobs.TemporalStructure
      .contingency(spec, membership)
      .collect()
      .toVector
      .map(x => (x.getAs[String]("researcherId"), x.getAs[Long]("nE"), x.getAs[Long]("nL")))
      .toSet
    assertEquals(c, Set((r(1), 2L, 1L), (r(2), 2L, 1L)))
  }
