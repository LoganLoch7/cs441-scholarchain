package scholarchain.spark.jobs

import org.apache.spark.sql.{Column, DataFrame, Row, SparkSession}
import org.apache.spark.sql.functions.{lit, when}
import org.apache.spark.sql.types.*

import scholarchain.core.enums.{GraphCompleteness, IntegrityCause}
import scholarchain.core.id.StableRef
import scholarchain.core.model.{IntegrityViolationV2, StageCount}
import scholarchain.core.time.WindowKey
import scholarchain.spark.{AnalysisContext, Prov, Steps}
import scholarchain.spark.output.Tables
import scholarchain.spark.schema.SparkSchemas

/** Small helpers shared by the jobs. */
object Common:
  val Resolved = "RESOLVED"
  val Unresolved = "UNRESOLVED"

  def nullString: Column = lit(null).cast(StringType)
  def nullInt: Column = lit(null).cast(IntegerType)
  def nullDouble: Column = lit(null).cast(DoubleType)

  /** The configured windows as a small frame: windowKey, label, startYear, endYear. */
  def windowsFrame(spark: SparkSession, ctx: AnalysisContext): DataFrame =
    SparkSchemas.rowsToFrame(
      spark,
      ctx.params.windows.map(w => Row(w.windowKey.value, w.label, w.startYear, w.endYear)),
      StructType(
        Seq(
          StructField("windowKey", StringType),
          StructField("label", StringType),
          StructField("startYear", IntegerType),
          StructField("endYear", IntegerType)
        )
      )
    )

  /** windowKey -> graphCompleteness as a small frame (joined to graph rows of a window). */
  def completenessFrame(
      spark: SparkSession,
      completeness: Map[String, GraphCompleteness]
  ): DataFrame =
    SparkSchemas.rowsToFrame(
      spark,
      completeness.toVector.sortBy(_._1).map((k, c) => Row(k, c.toString)),
      StructType(
        Seq(StructField("windowKey", StringType), StructField("graphCompleteness", StringType))
      )
    )

  /** graph-integrity-violation-v2 rows computed distributedly (conformed to the core descriptor).
    * The code is the cause's registered code; `windowKey`, `scope` and `subject` must follow the
    * cause's registry presence rules (else core validation rejects the row and the gate fails).
    */
  def violations(
      ctx: AnalysisContext,
      df: DataFrame,
      cause: IntegrityCause,
      windowKey: Column,
      scope: Column,
      subject: Column,
      count: Column,
      detail: String
  ): DataFrame =
    SparkSchemas.conform(
      df.select(
        lit(cause.code.toString).as("code"),
        lit(cause.token).as("cause"),
        windowKey.as("windowKey"),
        scope.as("scope"),
        subject.as("subjectId"),
        count.as("count"),
        lit(detail.take(IntegrityViolationV2.MaxDetailLength)).as("detail"),
        Prov.derived(ctx, Steps.Integrity, nullString).as("provenance")
      ),
      Tables.IntegrityViolationT.struct
    )

  /** One driver-built violation record (for facts computed on the driver). */
  def violation(
      ctx: AnalysisContext,
      cause: IntegrityCause,
      windowKey: Option[String],
      scope: Option[String],
      subject: Option[String],
      count: Long,
      detail: String
  ): IntegrityViolationV2 =
    IntegrityViolationV2(
      cause.code,
      cause,
      windowKey.map(k => WindowKey.parse(k).fold(e => throw IllegalArgumentException(e), identity)),
      scope,
      subject.map(s => StableRef.parse(s).fold(e => throw IllegalArgumentException(e), identity)),
      count,
      detail.take(IntegrityViolationV2.MaxDetailLength),
      Prov.record(ctx, Steps.Integrity, None)
    )

  def stageCount(
      ctx: AnalysisContext,
      stage: String,
      counter: String,
      windowKey: Option[String],
      value: Long
  ): StageCount =
    StageCount(
      stage,
      counter,
      windowKey.map(k => WindowKey.parse(k).fold(e => throw IllegalArgumentException(e), identity)),
      value,
      Prov.record(ctx, stage, None)
    )

  def emptyViolations(spark: SparkSession): DataFrame =
    SparkSchemas.rowsToFrame(spark, Seq.empty, Tables.IntegrityViolationT.struct)

  def unionAll(frames: Seq[DataFrame], empty: => DataFrame): DataFrame =
    frames.reduceOption(_.unionByName(_)).getOrElse(empty)

  /** 1 when the condition holds, else 0 (for conditional sums). */
  def flag(c: Column): Column = when(c, lit(1L)).otherwise(lit(0L))

  /** Lineage cut at a stage boundary: an eager RELIABLE checkpoint (checkpoint directory), then
    * persisted. Needed because every reuse of a DataFrame copies its whole analyzed lineage into
    * the consuming plan (caching substitutes data only after analysis), so plans that reuse
    * intermediates across stages grow combinatorially and exhaust driver heap; observed in this
    * module's tests before the cuts. Every frame reused by a later job goes through here.
    *
    * The checkpoint is passed through [[withoutStaleLayout]] before it is persisted (c5, HA8; found
    * by `AqeOffEndToEndSuite`).
    */
  def cut(df: DataFrame): DataFrame = keep(withoutStaleLayout(df.checkpoint(true)))

  /** A reliable checkpoint is a `LogicalRDD` (Spark 4.1 `LogicalRDD.fromDataset`) whose output is
    * the origin's LOGICAL output, but whose output partitioning and ordering are copied from the
    * origin's EXECUTED plan. When the optimizer removed a redundant root alias (for example
    * `col("x.workId").as("workId")` after a self-join, `Collaboration` pairs), and the executed
    * plan reports a layout (adaptive execution OFF: a sort-merge join's ordering on its key), that
    * layout names an attribute OUTSIDE the checkpoint's output. Persisting such a frame gives an
    * `InMemoryRelation` whose every cache substitution fails in `withOutput` ("key not found:
    * workId#N"). The c4 fix of `SparkSchemas.conform` removed one source of such aliases; the c5
    * end-to-end AQE-off run showed others remain (`Collaboration.run`, cut of `support` over the
    * cached `pairs`). With adaptive execution ON the executed plan reports no layout, so this never
    * triggers there.
    *
    * Exact detection: when the checkpoint's partitioning or ordering references an attribute that
    * is not in its output, the checkpoint is re-wrapped as a DataFrame over the same checkpointed
    * rows with the same schema and NO layout (`createDataFrame(rdd, schema)`); otherwise it is
    * returned unchanged. Values, column names, types and the lineage cut are unchanged (the rows
    * are read from the reliable checkpoint); only a layout that could not be used is dropped.
    */
  def withoutStaleLayout(cp: DataFrame): DataFrame =
    cp.queryExecution.analyzed match
      case r: org.apache.spark.sql.execution.LogicalRDD =>
        val output = r.outputSet
        val layout = r.outputPartitioning match
          case e: org.apache.spark.sql.catalyst.expressions.Expression => e.references.toSeq
          case _                                                       => Seq.empty
        val stale =
          (layout ++ r.outputOrdering.flatMap(_.references)).exists(a => !output.contains(a))
        if stale then cp.sparkSession.createDataFrame(cp.rdd, cp.schema) else cp
      case _ => cp

  /** Persists MEMORY_AND_DISK and registers the frame with the current [[RunScope]], which
    * unpersists it when the run ends. Every persist of the jobs goes through here.
    */
  def keep(df: DataFrame): DataFrame =
    RunScope.track(df.persist(org.apache.spark.storage.StorageLevel.MEMORY_AND_DISK))

/** Run-scoped release of persisted data. Everything persisted through [[Common.keep]] (and so
  * [[Common.cut]] and every iteration state) inside `RunScope.run { ... }` on the calling thread is
  * unpersisted when the block ends, normally or not. Without it, repeated runs in one session or
  * JVM (an embedding caller, test suites) accumulate cached blocks and the CacheManager's cached
  * plans. Frames persisted outside a scope (module unit tests calling jobs directly) are not
  * tracked. Reliable checkpoint files are released by deleting the run's own checkpoint directory
  * (RunCollaborationAnalysis).
  */
object RunScope:
  private val current = ThreadLocal[scala.collection.mutable.ArrayBuffer[DataFrame]]()

  def track(df: DataFrame): DataFrame =
    val buf = current.get()
    if buf != null then buf += df
    df

  /** Number of frames tracked by the scope of the calling thread (tests). */
  def trackedCount: Int = Option(current.get()).fold(0)(_.size)

  def run[T](body: => T): T =
    val previous = current.get()
    val buf = scala.collection.mutable.ArrayBuffer[DataFrame]()
    current.set(buf)
    try body
    finally
      buf.foreach(_.unpersist(blocking = true))
      current.set(previous)
