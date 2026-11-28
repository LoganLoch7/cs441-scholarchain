package scholarchain.spark

import org.apache.spark.sql.Column
import org.apache.spark.sql.functions.{array, lit, struct}
import org.apache.spark.sql.types.StringType

import scholarchain.core.enums.SourceType
import scholarchain.core.id.RunId
import scholarchain.core.model.{GraphEdgeV2, SparkRunParameters}
import scholarchain.core.provenance.Provenance

/** Fixed versions of the Phase 6 Spark stage. Every value enters outputs, so changing one is a new
  * version, never an edit.
  */
object Versions:
  /** Graph policy of every Spark-derived graph row (enters CoauthorEdgeId and AuthoredEdgeId). */
  val Policy = "spark-graph-v1"
  val StepVersion = "spark-analytics-v1"
  val MetricVersion = "collab-metrics-v1"
  val ComponentAlgorithm = "min-label-propagation-v1"
  val KCoreAlgorithm = "kcore-hindex-v1"
  val PathAlgorithm = "bounded-bfs-min-parent-v1"
  val PathStatisticsAlgorithm = "bfs-path-statistics-v1"
  val SummaryGenerator = "spark-summary-generator-v1"
  val ResearcherTemplate = "researcher-profile-v1"
  val WorkTemplate = "work-summary-v1"
  val SummarySourceVersion = "collab-metrics-v1"
  val EnrichmentPolicy = "spark-enrichment-v1"

  // repair-01 (jobs 9, 10, 11): new versions; every value above is unchanged
  /** metricVersion of researcher-structure-change-v1 and window-partition-comparison-v1 rows. */
  val StructureMetricVersion = "structure-change-v1"
  val CommunityTemplate = "community-profile-v1"
  val PathTemplate = "path-explanation-v1"

  /** stepVersion of the consumer-handoff descriptors (job 11). */
  val ConsumerHandoffStepVersion = "spark-consumer-handoff-v1"

/** Step names (dotted, `spark.` prefix) of the provenance of every output row. */
object Steps:
  val Canonical = "spark.canonical"
  val Enrichment = "spark.enrichment"
  val Collaboration = "spark.collaboration"
  val Reconciliation = "spark.reconciliation"
  val Components = "spark.components"
  val KCore = "spark.kcore"
  val Communities = "spark.communities"
  val Bridges = "spark.bridges"
  val Paths = "spark.paths"
  val Temporal = "spark.temporal"

  /** repair-01 job 9: researcher-structure-change-v1 and window-partition-comparison-v1. */
  val TemporalStructure = "spark.temporal-structure"
  val Summaries = "spark.summaries"

  /** repair-01 job 11: consumer-handoff-manifest-v1 descriptors (their own provenance step). */
  val ConsumerHandoff = "spark.consumer-handoff"
  val Integrity = "spark.integrity"
  val Export = "spark.export"

  /** Provenance step of file-checksum-v1 rows (SPEC-P6-SCALE-V2 4.1 "spark.export.checksums"). */
  val Checksums = "spark.export.checksums"
  val Run = "spark.collaboration-analysis"

/** Everything a job needs besides its DataFrames. Small, immutable and serializable (strings and
  * numbers only), so executor-side functions may take its fields as constructor arguments.
  *
  *   - `runId`: this run; `inputRunIds`: the Phase 4 and ER runs consumed (code-point order);
  *   - `params`: the core-validated SparkRunParameters;
  *   - `hadoopMaxPairExpansionTeamSize`: the cap of the Phase 4 run that produced the pair
  *     candidates (read from its manifest), for reconciliation;
  *   - `checkpointInterval`: iterative jobs checkpoint every N iterations (reliable checkpoint);
  *   - `exactPathMaxScopeSize`: exact all-sources path statistics only for converged scopes of at
  *     most this many researchers;
  *   - `pathPairs`: configured (source, target) researcher pairs for bounded BFS evidence.
  */
final case class AnalysisContext(
    runId: String,
    inputRunIds: Vector[String],
    params: SparkRunParameters,
    hadoopMaxPairExpansionTeamSize: Int,
    checkpointInterval: Int,
    exactPathMaxScopeSize: Int,
    pathPairs: Vector[(String, String)]
):
  require(RunId.parse(runId).isRight, s"bad runId $runId")
  require(checkpointInterval >= 1, "checkpointInterval must be >= 1")
  require(exactPathMaxScopeSize >= 1, "exactPathMaxScopeSize must be >= 1")

  def runIdValue: RunId = RunId.parse(runId).toOption.get
  def inputRunIdValues: Vector[RunId] = inputRunIds.map(s => RunId.parse(s).toOption.get)
  def dataScope: String = params.dataScope.toString

  /** K of graph-edge-v2 representatives: the configured value, else the core default (8). */
  def representativeLimit: Int =
    params.edgeEvidenceRepresentativeLimit.getOrElse(GraphEdgeV2.DefaultRepresentativeLimit)

  /** R of the rows-per-file layout; None = the legacy layout (one file per window / table). */
  def rowsPerFile: Option[Long] = params.rowsPerFile

/** Provenance struct columns and records. Field order and names follow core [[Provenance]]. */
object Prov:
  private def nullString: Column = lit(null).cast(StringType)

  private def build(
      ctx: AnalysisContext,
      sourceType: String,
      sourceRecordId: Column,
      snapshot: Column,
      supportRef: Column,
      step: String,
      policy: Column
  ): Column =
    struct(
      lit(sourceType).as("sourceType"),
      sourceRecordId.as("sourceRecordId"),
      snapshot.as("snapshot"),
      array(ctx.inputRunIds.map(lit)*).as("inputRunIds"),
      supportRef.as("supportRef"),
      lit(step).as("step"),
      lit(Versions.StepVersion).as("stepVersion"),
      policy.as("policyVersion"),
      lit(ctx.runId).as("runId")
    )

  /** A SCHOLARCHAIN-derived row with a run-independent pointer to its supporting rows. */
  def derived(ctx: AnalysisContext, step: String, supportRef: Column): Column =
    build(ctx, "SCHOLARCHAIN", nullString, nullString, supportRef, step, lit(Versions.Policy))

  /** A row derived from one source record (the record's own snapshot). */
  def source(
      ctx: AnalysisContext,
      sourceType: SourceType,
      sourceRecordId: Column,
      snapshot: Column,
      step: String
  ): Column =
    build(
      ctx,
      sourceType.toString,
      sourceRecordId,
      snapshot,
      nullString,
      step,
      lit(Versions.Policy)
    )

  /** The same as [[derived]], as a core record (driver-side rows). */
  def record(ctx: AnalysisContext, step: String, supportRef: Option[String]): Provenance =
    Provenance(
      sourceType = SourceType.SCHOLARCHAIN,
      inputRunIds = ctx.inputRunIdValues,
      supportRef = supportRef,
      step = step,
      stepVersion = Versions.StepVersion,
      policyVersion = Some(Versions.Policy),
      runId = ctx.runIdValue
    )
