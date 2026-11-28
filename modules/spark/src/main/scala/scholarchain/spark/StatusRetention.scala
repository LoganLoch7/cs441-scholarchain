package scholarchain.spark

/** Bounded retention of Spark's in-memory application status store.
  *
  * Spark keeps live status data even when the UI is disabled (`spark.ui.enabled=false` removes only
  * the web UI). The SQL listener retains up to `spark.sql.ui.retainedExecutions` (default 1000)
  * executions, each with its physical-plan description and plan graph, and the core listener keeps
  * jobs, stages and tasks up to similar defaults. A Phase 6 run issues hundreds of queries with
  * wide plans.
  *
  * Observed (GC logs of the module test JVM, -Xmx1536m, log s41): the SQL store reached its 1000
  * cap by the first full GC (1000 SQLExecutionUIData, 992 SparkPlanGraphWrapper, about 400 MB of
  * byte arrays). Post-full-GC live heap stayed at 840-940 MB. One full test JVM then failed
  * nondeterministically with an OutOfMemoryError (orchestrator run f02).
  *
  * These values are applied to a session that RunCollaborationAnalysis creates, each one unless the
  * key is already configured (system property). They are static SparkContext settings: a session
  * that already exists keeps its own values. They affect only diagnostics retention, never results.
  * The module test session uses the same values.
  */
object StatusRetention:
  val Defaults: Seq[(String, String)] = Seq(
    "spark.sql.ui.retainedExecutions" -> "50",
    "spark.ui.retainedJobs" -> "100",
    "spark.ui.retainedStages" -> "100",
    "spark.ui.retainedTasks" -> "5000",
    "spark.ui.retainedDeadExecutors" -> "10"
  )

  /** Bounded plan strings (runtime SQL setting; not part of [[Defaults]], which mirrors the build's
    * -D keys). Spark builds a formatted physical-plan description for every SQL execution start and
    * every adaptive re-plan and keeps it in the status store. The formatted plan prints the cached
    * plan of every InMemoryRelation in full at each occurrence, so a query over frames persisted on
    * top of other persisted frames unfolds the whole reuse DAG into a tree.
    *
    * Observed (c2, log s70, heap dump during CollaborationSuite): one live execution description of
    * 107 MB (28,855 InMemoryRelation occurrences; the Validation.check count over an output table),
    * plus a 238 MB ArrayList of string pieces for the next description being built, while the full
    * GCs of DriverGuardConfigSuite left 530-780 MB live in a 1536 MB heap; the repo-wide `check`
    * died there with an OutOfMemoryError (c06). Spark's documentation of the key recommends a low
    * value for exactly this case. Plan strings are diagnostics only; results, plans and execution
    * are unchanged. A system property for the key is respected.
    */
  val PlanStringKey = "spark.sql.maxPlanStringLength"
  val PlanStringLimit = "262144"

  /** The decision of [[boundPlanStrings]], pure: given the system property for the key (if any) and
    * the session's current runtime value (if any), the value to set, or None to leave the session
    * as it is. A system property is respected (the session already took it from SparkConf); a
    * session that already carries the limit is left unchanged.
    */
  def planStringUpdate(property: Option[String], current: Option[String]): Option[String] =
    if property.nonEmpty || current.contains(PlanStringLimit) then None
    else Some(PlanStringLimit)

  /** Applies [[PlanStringLimit]] to the session unless the key is set as a system property
    * (`property`, by default the JVM system property).
    */
  def boundPlanStrings(
      spark: org.apache.spark.sql.SparkSession,
      property: Option[String] = sys.props.get(PlanStringKey)
  ): Unit =
    planStringUpdate(property, spark.conf.getOption(PlanStringKey))
      .foreach(v => spark.conf.set(PlanStringKey, v))
