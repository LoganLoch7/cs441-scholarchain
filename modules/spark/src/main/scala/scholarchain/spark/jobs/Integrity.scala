package scholarchain.spark.jobs

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.DecimalType

import scholarchain.core.enums.IntegrityCause
import scholarchain.core.model.{IntegrityViolationV2, PairReconciliation}
import scholarchain.spark.metrics.RunMetrics
import scholarchain.spark.output.Tables
import scholarchain.spark.schema.SparkSchemas

/** graph-integrity-violation-v2 handling of the run (SPEC-P6-SCALE-V2 section 3):
  *
  *   - [[aggregate]]: after the union of every producer, rows with an IDENTICAL complete key (code,
  *     cause, windowKey, scope, subjectId; an absent value is its own "none" component) are merged
  *     exactly as core `IntegrityViolationV2.merge`: counts summed exactly (overflow fails), the
  *     code-point-smallest detail kept (Spark string order is UTF-8 byte order = code-point order),
  *     provenance required identical (else the run fails). Rows differing in any key component are
  *     never merged.
  *   - [[assertUniqueKeys]]: a distributed assertion that every key occurs once; a repeated key is
  *     a run failure (exception), never a violation row.
  *   - [[checkReconciliation]]: the per-cause totals of the four reconciliation causes, computed
  *     distributedly (one row per cause to the driver), must satisfy core
  *     `IntegrityViolationV2.reconciliationConsistency` with the pair-reconciliation-v1 record; any
  *     finding fails the run.
  */
object Integrity:
  val KeyColumns: Vector[String] = Vector("code", "cause", "windowKey", "scope", "subjectId")

  /** Merged rows, one per complete key, conformed to the integrity table. Throws when rows of one
    * key carry different provenance or a summed count leaves the Long range.
    */
  def aggregate(violations: DataFrame): DataFrame =
    val grouped = violations
      .groupBy(KeyColumns.map(col)*)
      .agg(
        sum(col("count").cast(DecimalType(38, 0))).as("total"),
        min(col("detail")).as("detail"),
        min(col("provenance")).as("provenance"),
        count_distinct(to_json(col("provenance"))).as("provenances")
      )
      .transform(Common.keep)
    val bad = grouped
      .where(col("provenances") > 1 || col("total") > lit(BigDecimal(Long.MaxValue)))
      .select(
        concat_ws("/", KeyColumns.map(c => coalesce(col(c), lit("-")))*).as("key"),
        col("provenances")
      )
      .limit(3)
      .collect()
    RunMetrics.collected("integrity.aggregate.bad", bad.length.toLong)
    if bad.nonEmpty then
      throw IllegalStateException(
        "integrity rows of one key cannot be merged (different provenance or count overflow): " +
          bad.map(_.getString(0)).mkString(", ")
      )
    SparkSchemas.conform(
      grouped.withColumn("count", col("total").cast("long")),
      Tables.IntegrityViolationT.struct
    )

  /** Fails (exception) when any complete key occurs more than once. */
  def assertUniqueKeys(violations: DataFrame): Unit =
    val dup = violations
      .groupBy(KeyColumns.map(col)*)
      .count()
      .where(col("count") > 1)
      .select(concat_ws("/", KeyColumns.map(c => coalesce(col(c), lit("-")))*))
      .limit(3)
      .collect()
    RunMetrics.collected("integrity.uniqueKeys", dup.length.toLong)
    if dup.nonEmpty then
      throw IllegalStateException(
        s"integrity violation key occurs more than once: ${dup.map(_.getString(0)).mkString(", ")}"
      )

  val ReconciliationCauses: Vector[IntegrityCause] = Vector(
    IntegrityCause.RECONCILIATION_ONLY_IN_CANDIDATES,
    IntegrityCause.RECONCILIATION_ONLY_IN_CANONICAL,
    IntegrityCause.RECONCILIATION_UNEXPLAINED_REPEAT,
    IntegrityCause.RECONCILIATION_DANGLING_CANDIDATE
  )

  /** Per-cause totals of the reconciliation causes (one row per cause to the driver). */
  def reconciliationTotals(violations: DataFrame): Map[IntegrityCause, Long] =
    val rows = violations
      .where(col("cause").isin(ReconciliationCauses.map(_.token)*))
      .groupBy("cause")
      .agg(sum(col("count")).as("n"))
      .collect()
    RunMetrics.collected("integrity.reconciliationTotals", rows.length.toLong)
    rows.toVector.map { r =>
      IntegrityCause.fromToken(r.getString(0)).get -> r.getLong(1)
    }.toMap

  /** Fails (exception) unless the reconciliation cause totals equal the record's counts. */
  def checkReconciliation(violations: DataFrame, record: PairReconciliation): Unit =
    val findings =
      IntegrityViolationV2.reconciliationConsistency(record, reconciliationTotals(violations))
    if findings.nonEmpty then
      throw IllegalStateException(
        "reconciliation violations disagree with pair-reconciliation-v1: " +
          findings.map(f => s"${f.field}: ${f.detail}").mkString("; ")
      )
