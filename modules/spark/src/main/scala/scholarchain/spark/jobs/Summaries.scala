package scholarchain.spark.jobs

import java.util.Locale

import scala.jdk.CollectionConverters.*

import org.apache.spark.api.java.function.MapPartitionsFunction
import org.apache.spark.sql.{DataFrame, Encoders, Row}
import org.apache.spark.sql.functions.*

import scholarchain.core.enums.{DataScope, SourceType, SummaryDocumentType}
import scholarchain.core.id.{ChunkId, CodePointOrder, Hashing, RunId, StableRef}
import scholarchain.core.model.SemanticSummary
import scholarchain.core.provenance.Provenance
import scholarchain.spark.{AnalysisContext, Steps, Versions}
import scholarchain.spark.metrics.RunMetrics
import scholarchain.spark.output.Tables
import scholarchain.spark.schema.RowJson

/** Job 10: deterministic template summaries (no LLM; not embeddings) built ONLY from computed rows
  * and source titles. Templates are versioned (`researcher-profile-v1`, `work-summary-v1`), every
  * summary lists the stable IDs of the facts it states (`factIds`) and carries the run's dataScope
  * (REAL_SAMPLE or SYNTHETIC_FIXTURE). Unresolved mentions are described as observed authorship,
  * never as persons.
  *
  * Shuffles: the metrics/researcher/window joins; generation is a narrow mapPartitions.
  *
  * repair-01 adds two document types (the researcher and work summaries of [[run]] are unchanged,
  * byte for byte; [[all]] is their union with the new ones):
  *   - COMMUNITY_PROFILE (`community-profile-v1`): one per community row with status CONVERGED and
  *     size >= 2 (an unconverged window's labels are diagnostics, never profiled; a singleton is
  *     not a community worth describing). Facts from the community table (size, internal edges and
  *     weight, algorithm, iterations, completeness) and the top members by internal degree (edges
  *     of the window with both ends in the community), at most [[TopMembers]], chosen with the
  *     bounded [[SmallestK]] (degree descending, then code-point-smallest researcher ID). The text
  *     states that CONVERGED is a stable fixed point of the algorithm, not an optimal partition.
  *     Joins: edges with the membership on both ends; one groupBy (communityId, researcherId); the
  *     SmallestK spread and merge; one join with the community table; the window labels broadcast.
  *   - PATH_EXPLANATION (`path-explanation-v1`): one per path_evidence row (configured pairs x
  *     windows, a small table); FOUND paths list at most [[MaxExplainedHops]] hops (longer paths
  *     are truncated with a pointer to path_evidence); NOT_WITHIN_BOUND and DIFFERENT_COMPONENT
  *     state what is and is not known, with an incomplete-graph caveat when the window is not
  *     COMPLETE. Joins: the window labels broadcast; narrow mapPartitions.
  *   - Topic summaries are NOT produced: the topic table is empty on every real run (D5) and no
  *     topic template exists (`topicSummaries` = 0).
  */
object Summaries:
  /** Top members listed in a community profile. */
  val TopMembers = 5

  /** Hops of a FOUND path listed in a path explanation; longer paths are truncated. */
  val MaxExplainedHops = 8

  def run(
      ctx: AnalysisContext,
      metrics: DataFrame,
      researchers: DataFrame,
      workNode: DataFrame
  ): DataFrame =
    val windows = Common.windowsFrame(metrics.sparkSession, ctx).select("windowKey", "label")
    val fn = (kind: String) =>
      SummaryFn(kind, ctx.runId, ctx.inputRunIds.mkString(","), ctx.dataScope)
    val researcherRows = metrics
      .join(researchers.select("researcherId", "displayName"), Seq("researcherId"))
      .join(broadcast(windows), Seq("windowKey"))
      .select(
        "researcherId",
        "displayName",
        "windowKey",
        "label",
        "identityStatus",
        "identityConfidence",
        "publicationCount",
        "coauthorOccurrencesObserved",
        "coauthorOccurrencesResolved",
        "unresolvedMentionContribution",
        "averageCoauthorsObserved",
        "averageCoauthorsResolved",
        "maximumCoauthorsObserved",
        "maximumTeamWorkCount",
        "distinctResolvedCoauthors",
        "weightedDegree",
        "graphCompleteness"
      )
    val workRows = workNode.select(
      "workId",
      "title",
      "year",
      "venueId",
      "teamObserved",
      "distinctResolvedResearchers",
      "unresolvedMentions",
      "mentionCount"
    )
    val schema = Tables.SemanticSummaryT.struct
    researcherRows
      .mapPartitions(fn(SummaryFn.Researcher), Encoders.row(schema))
      .unionByName(workRows.mapPartitions(fn(SummaryFn.Work), Encoders.row(schema)))

  private def structureFn(ctx: AnalysisContext, kind: String): StructureSummaryFn =
    StructureSummaryFn(kind, ctx.runId, ctx.inputRunIds.mkString(","), ctx.dataScope)

  /** Internal degree per (community, member): edges of the window whose two ends are both in the
    * community; members without an internal edge have degree 0. `membership`: (windowKey,
    * researcherId, communityId); `edges`: (windowKey, researcherA, researcherB, ...).
    */
  def internalDegrees(membership: DataFrame, edges: DataFrame): DataFrame =
    val internal = Bridges
      .edgeCommunities(edges, membership)
      .where(col("communityA") === col("communityB"))
    val ends = internal
      .select(col("communityA").as("communityId"), col("researcherA").as("researcherId"))
      .unionByName(
        internal.select(col("communityB").as("communityId"), col("researcherB").as("researcherId"))
      )
      .groupBy("communityId", "researcherId")
      .agg(count(lit(1)).as("internalDegree"))
    membership
      .select(col("communityId"), col("researcherId"))
      .join(ends, Seq("communityId", "researcherId"), "left")
      .select(
        col("communityId"),
        col("researcherId"),
        coalesce(col("internalDegree"), lit(0L)).as("internalDegree")
      )

  /** COMMUNITY_PROFILE summaries (see the object doc). `community`: the community table;
    * `membership`: (windowKey, researcherId, communityId); `edges`: the window graph edges.
    */
  def communityProfiles(
      ctx: AnalysisContext,
      community: DataFrame,
      membership: DataFrame,
      edges: DataFrame
  ): DataFrame =
    val spark = community.sparkSession
    val windows = Common.windowsFrame(spark, ctx).select("windowKey", "label")
    val (_, (profiled, top)) = profileJoinInputs(community, membership, edges)
    profiled
      .join(top, Seq("communityId"))
      .join(broadcast(windows), Seq("windowKey"))
      .mapPartitions(
        structureFn(ctx, StructureSummaryFn.Community),
        Encoders.row(Tables.SemanticSummaryT.struct)
      )

  /** The (left, right) inputs of the two joins of [[communityProfiles]]: the left-semi join of the
    * internal degrees with the profiled community IDs, and the join of the profiled communities
    * with their top members.
    *
    * The membership's `communityId` is re-aliased first (a fresh attribute, same name, type and
    * values). In a run, the community table and the membership share that attribute:
    * `Communities.run` creates it in `groups` (an aliased UDF), the membership passes it through
    * the reliable checkpoint of `Common.cut` (its LogicalRDD keeps the origin's attributes) and the
    * community table is built from the uncut `groups`. With the shared ExprId, EMR Serverless
    * (Spark 4.1.1-amzn-0, job run 00gaksh20fcugo0f) was OBSERVED to fail the left-semi join with
    * "Conflicting attributes: communityId" (repair-02, as HA81), while Apache Spark 4.1.1
    * deduplicates the inputs locally. Amazon's internal reason for the failure is UNPROVED.
    */
  private[spark] def profileJoinInputs(
      community: DataFrame,
      membership: DataFrame,
      edges: DataFrame
  ): ((DataFrame, DataFrame), (DataFrame, DataFrame)) =
    val members =
      membership.select(col("windowKey"), col("researcherId"), col("communityId").as("communityId"))
    val profiled = community
      .where(col("status") === "CONVERGED" && col("size") >= 2L)
      .select(
        col("communityId"),
        col("windowKey"),
        col("algorithmVersion"),
        col("size"),
        col("internalEdgeCount"),
        col("internalWeight"),
        col("iterations"),
        col("graphCompleteness")
      )
    // rank key: (Long.MaxValue - degree) zero-padded, then the researcher ID, so the code-point
    // smallest K keys are the K highest degrees, ties to the code-point-smallest ID
    val degrees = internalDegrees(members, edges)
    val eligible = profiled.select("communityId")
    val ranked = degrees
      .join(eligible, Seq("communityId"), "left_semi")
      .select(
        col("communityId"),
        format_string("%019d|%s", lit(Long.MaxValue) - col("internalDegree"), col("researcherId"))
          .as("rank")
      )
    val top = SmallestK.of(ranked, "communityId", "rank", TopMembers, "top")
    ((degrees, eligible), (profiled, top))

  /** PATH_EXPLANATION summaries, one per path_evidence row (see the object doc). */
  def pathExplanations(ctx: AnalysisContext, pathEvidence: DataFrame): DataFrame =
    val windows = Common.windowsFrame(pathEvidence.sparkSession, ctx).select("windowKey", "label")
    pathEvidence
      .select(
        "pathId",
        "windowKey",
        "sourceResearcherId",
        "targetResearcherId",
        "maxDepth",
        "status",
        "distance",
        "researcherPath",
        "componentStatus",
        "algorithmVersion",
        "graphCompleteness"
      )
      .join(broadcast(windows), Seq("windowKey"))
      .mapPartitions(
        structureFn(ctx, StructureSummaryFn.Path),
        Encoders.row(Tables.SemanticSummaryT.struct)
      )

  /** Every summary of the run: [[run]] (researcher profiles and work summaries, unchanged), then
    * community profiles and path explanations.
    */
  def all(
      ctx: AnalysisContext,
      metrics: DataFrame,
      researchers: DataFrame,
      workNode: DataFrame,
      community: DataFrame,
      membership: DataFrame,
      edges: DataFrame,
      pathEvidence: DataFrame
  ): DataFrame =
    run(ctx, metrics, researchers, workNode)
      .unionByName(communityProfiles(ctx, community, membership, edges))
      .unionByName(pathExplanations(ctx, pathEvidence))

  /** Stage counters (step spark.summaries): rows per document type, and `topicSummaries` = 0 (no
    * topic summary is produced). Driver: at most one row per document type.
    */
  def counters(summaries: DataFrame): Vector[(String, Long)] =
    val rows = summaries.groupBy("documentType").count().collect()
    RunMetrics.collected("summaries.byDocumentType", rows.length.toLong)
    val byType = rows.map(r => r.getString(0) -> r.getLong(1)).toMap
    def n(t: SummaryDocumentType) = byType.getOrElse(t.toString, 0L)
    Vector(
      "researcherProfileSummaries" -> n(SummaryDocumentType.RESEARCHER_PROFILE),
      "workSummaries" -> n(SummaryDocumentType.WORK_SUMMARY),
      "communityProfileSummaries" -> n(SummaryDocumentType.COMMUNITY_PROFILE),
      "pathExplanationSummaries" -> n(SummaryDocumentType.PATH_EXPLANATION),
      "topicSummaries" -> 0L
    )

/** The repair-01 templates (pure; also used by tests). */
object StructureTemplates:
  final case class CommunityFacts(
      communityId: String,
      windowKey: String,
      label: String,
      algorithmVersion: String,
      size: Long,
      internalEdgeCount: Long,
      internalWeight: Long,
      iterations: Int,
      completeness: String,
      top: Vector[(String, Long)]
  )

  def community(f: CommunityFacts, scope: String): String =
    val members = f.top.map((r, d) => s"$r ($d)").mkString(", ")
    val shown = if f.size > f.top.size then s" (top ${f.top.size} of ${f.size})" else ""
    s"Community profile (${Versions.CommunityTemplate}; data scope $scope). " +
      s"Community [${f.communityId}], window '${f.label}' (${f.windowKey}): ${f.size} " +
      s"researchers, ${f.internalEdgeCount} internal coauthor edges, internal weight " +
      s"${f.internalWeight} (joint publications). Members with the highest internal degree: " +
      s"$members$shown. Assigned by ${f.algorithmVersion}, status CONVERGED after " +
      s"${f.iterations} iterations: a stable fixed point of ${f.algorithmVersion}, not an optimal " +
      s"partition. Graph completeness: ${f.completeness}."

  def communityFacts(f: CommunityFacts): Vector[String] =
    Vector(f.communityId, f.windowKey) ++ f.top.map(_._1)

  final case class PathFacts(
      pathId: String,
      windowKey: String,
      label: String,
      source: String,
      target: String,
      maxDepth: Int,
      status: String,
      distance: Option[Int],
      path: Vector[String],
      componentStatus: String,
      algorithmVersion: String,
      completeness: String
  )

  private def incomplete(f: PathFacts): Boolean = f.completeness != "COMPLETE"

  /** The researchers a path explanation lists: the whole path, or its first MaxExplainedHops hops.
    */
  def shownPath(f: PathFacts): Vector[String] = f.path.take(Summaries.MaxExplainedHops + 1)

  def path(f: PathFacts, scope: String): String =
    val head = s"Path explanation (${Versions.PathTemplate}; data scope $scope). "
    val where = s"window '${f.label}' (${f.windowKey})"
    val search = s"Search: ${f.algorithmVersion} with maxDepth ${f.maxDepth}"
    val tail = s" Graph completeness: ${f.completeness}."
    f.status match
      case "FOUND" =>
        val d = f.distance.getOrElse(f.path.size - 1)
        val hops = shownPath(f).mkString(" -> ")
        val truncated =
          if d > Summaries.MaxExplainedHops then
            s" -> ... (first ${Summaries.MaxExplainedHops} of $d hops shown; the full path is " +
              s"path_evidence [${f.pathId}])"
          else ""
        val caveat =
          if incomplete(f) then
            " The window's graph is incomplete (capped works contribute no edges), so a shorter " +
              "path may exist in the complete coauthorship graph."
          else ""
        head + s"Shortest coauthor path from [${f.source}] to [${f.target}] in $where: $d " +
          s"hops: $hops$truncated. Each hop is a COAUTHORED_WITH edge of the window (edge IDs " +
          s"in path_evidence [${f.pathId}]). $search; the code-point-smallest predecessor is " +
          s"kept, so this is one deterministic shortest path, not necessarily the only one." +
          tail + caveat
      case "DIFFERENT_COMPONENT" =>
        val caveat =
          if incomplete(f) then
            " The window's graph is incomplete (capped works contribute no edges), so the two " +
              "researchers may be connected in the complete coauthorship graph."
          else ""
        head + s"[${f.source}] and [${f.target}] are in different connected components of " +
          s"$where (components ${f.componentStatus}; status DIFFERENT_COMPONENT): no coauthor " +
          s"path connects them in the window's published graph. $search." + tail + caveat
      case other =>
        val caveat =
          if incomplete(f) then
            " The window's graph is incomplete (capped works contribute no edges), so a path " +
              "within the bound may exist in the complete coauthorship graph."
          else ""
        head + s"No coauthor path of at most ${f.maxDepth} hops connects [${f.source}] and " +
          s"[${f.target}] in $where (status $other); a longer path may exist. $search " +
          s"(components ${f.componentStatus})." + tail + caveat

  def pathFacts(f: PathFacts): Vector[String] =
    Vector(f.pathId, f.windowKey, f.source, f.target) ++ shownPath(f)

/** Executor-side generator of the repair-01 document types (captures only strings). */
final class StructureSummaryFn(kind: String, runId: String, inputRunIds: String, dataScope: String)
    extends MapPartitionsFunction[Row, Row]:
  override def call(it: java.util.Iterator[Row]): java.util.Iterator[Row] =
    val run = RunId.parse(runId).fold(e => throw IllegalArgumentException(e), identity)
    val inputs = inputRunIds.split(',').toVector.filter(_.nonEmpty).map { s =>
      RunId.parse(s).fold(e => throw IllegalArgumentException(e), identity)
    }
    val scope = DataScope.values.find(_.toString == dataScope).get
    def ref(s: String): StableRef =
      StableRef.parse(s).fold(e => throw IllegalArgumentException(e), identity)
    def summary(
        subject: String,
        docType: SummaryDocumentType,
        window: String,
        sourceVersion: String,
        text: String,
        facts: Vector[String],
        template: String,
        support: String
    ): Row =
      val s = ref(subject)
      val record = SemanticSummary(
        chunkId = ChunkId.of(s, sourceVersion, docType.token, None, text),
        subjectId = s,
        documentType = docType,
        windowKey = Some(Collaboration.key(window)),
        sourceVersion = sourceVersion,
        text = text,
        textHash = Hashing.textHash(text),
        factIds = facts.distinct.sorted(using CodePointOrder.ordering).map(ref),
        generatorVersion = Versions.SummaryGenerator,
        templateVersion = template,
        dataScope = scope,
        provenance = Provenance(
          sourceType = SourceType.SCHOLARCHAIN,
          inputRunIds = inputs,
          supportRef = Some(support),
          step = Steps.Summaries,
          stepVersion = Versions.StepVersion,
          policyVersion = Some(Versions.Policy),
          runId = run
        )
      )
      RowJson.recordRow(record, Tables.SemanticSummaryT.schema)
    it.asScala.map { r =>
      kind match
        case StructureSummaryFn.Community =>
          val top = r.getSeq[String](r.fieldIndex("top")).toVector.map { k =>
            val bar = k.indexOf('|')
            (k.substring(bar + 1), Long.MaxValue - k.substring(0, bar).toLong)
          }
          val f = StructureTemplates.CommunityFacts(
            r.getAs[String]("communityId"),
            r.getAs[String]("windowKey"),
            r.getAs[String]("label"),
            r.getAs[String]("algorithmVersion"),
            r.getAs[Long]("size"),
            r.getAs[Long]("internalEdgeCount"),
            r.getAs[Long]("internalWeight"),
            r.getAs[Int]("iterations"),
            r.getAs[String]("graphCompleteness"),
            top
          )
          summary(
            f.communityId,
            SummaryDocumentType.COMMUNITY_PROFILE,
            f.windowKey,
            f.algorithmVersion,
            StructureTemplates.community(f, dataScope),
            StructureTemplates.communityFacts(f),
            Versions.CommunityTemplate,
            s"community-members:${f.communityId}"
          )
        case _ =>
          val distanceIdx = r.fieldIndex("distance")
          val f = StructureTemplates.PathFacts(
            r.getAs[String]("pathId"),
            r.getAs[String]("windowKey"),
            r.getAs[String]("label"),
            r.getAs[String]("sourceResearcherId"),
            r.getAs[String]("targetResearcherId"),
            r.getAs[Int]("maxDepth"),
            r.getAs[String]("status"),
            Option.when(!r.isNullAt(distanceIdx))(r.getInt(distanceIdx)),
            r.getSeq[String](r.fieldIndex("researcherPath")).toVector,
            r.getAs[String]("componentStatus"),
            r.getAs[String]("algorithmVersion"),
            r.getAs[String]("graphCompleteness")
          )
          summary(
            f.pathId,
            SummaryDocumentType.PATH_EXPLANATION,
            f.windowKey,
            f.algorithmVersion,
            StructureTemplates.path(f, dataScope),
            StructureTemplates.pathFacts(f),
            Versions.PathTemplate,
            s"path-evidence:${f.pathId}"
          )
    }.asJava

object StructureSummaryFn:
  val Community = "community"
  val Path = "path"

/** The versioned templates (pure; also used by tests). */
object SummaryTemplates:
  def fmt(d: Double): String = String.format(Locale.ROOT, "%.4f", Double.box(d))

  final case class ResearcherFacts(
      researcherId: String,
      displayName: String,
      windowKey: String,
      label: String,
      identityStatus: String,
      identityConfidence: Double,
      p: Long,
      t: Long,
      tRes: Long,
      tUnres: Long,
      a: Double,
      aRes: Double,
      m: Long,
      maxCount: Long,
      c: Long,
      w: Long,
      completeness: String
  )

  def researcher(f: ResearcherFacts, scope: String): String =
    s"Researcher profile (${Versions.ResearcherTemplate}; data scope $scope). " +
      s"${f.displayName} [${f.researcherId}], window '${f.label}' (${f.windowKey}). " +
      s"Identity status ${f.identityStatus} (confidence ${fmt(f.identityConfidence)}). " +
      s"Publications in the window: ${f.p}. Observed authorship-based coauthor occurrences: " +
      s"${f.t} (${f.tRes} with resolved researchers, ${f.tUnres} from unresolved author mentions, " +
      s"which are observed authorship and not verified persons). Average observed coauthors per " +
      s"publication: ${fmt(f.a)} (resolved only: ${fmt(f.aRes)}). Largest observed team: ${f.m} " +
      s"coauthors (${f.maxCount} publications). Distinct resolved coauthors: ${f.c}; weighted " +
      s"degree: ${f.w}. Graph completeness: ${f.completeness}."

  def researcherFacts(f: ResearcherFacts): Vector[String] =
    Vector(f.researcherId, f.windowKey, s"collab-metrics:${f.researcherId}|${f.windowKey}")

  final case class WorkFacts(
      workId: String,
      title: String,
      year: Option[Int],
      venueId: Option[String],
      teamObserved: Int,
      resolved: Int,
      unresolved: Int,
      mentions: Int
  )

  val MaxTitle = 512

  def work(f: WorkFacts, scope: String): String =
    s"Work summary (${Versions.WorkTemplate}; data scope $scope). " +
      s"\"${f.title.take(MaxTitle)}\" [${f.workId}], year ${f.year.fold("unknown")(_.toString)}, " +
      s"venue ${f.venueId.getOrElse("none")}. Observed team: ${f.teamObserved} " +
      s"(${f.resolved} resolved researchers, ${f.unresolved} unresolved author mentions; " +
      s"${f.mentions} source author mentions)."

  def workFacts(f: WorkFacts): Vector[String] = Vector(f.workId) ++ f.venueId

/** Executor-side generator (captures only strings). */
final class SummaryFn(kind: String, runId: String, inputRunIds: String, dataScope: String)
    extends MapPartitionsFunction[Row, Row]:
  override def call(it: java.util.Iterator[Row]): java.util.Iterator[Row] =
    val run = RunId.parse(runId).fold(e => throw IllegalArgumentException(e), identity)
    val inputs = inputRunIds.split(',').toVector.filter(_.nonEmpty).map { s =>
      RunId.parse(s).fold(e => throw IllegalArgumentException(e), identity)
    }
    val scope = DataScope.values.find(_.toString == dataScope).get
    def ref(s: String): StableRef =
      StableRef.parse(s).fold(e => throw IllegalArgumentException(e), identity)
    def summary(
        subject: String,
        docType: SummaryDocumentType,
        window: Option[String],
        text: String,
        facts: Vector[String],
        template: String,
        support: String
    ): Row =
      val s = ref(subject)
      val record = SemanticSummary(
        chunkId = ChunkId.of(s, Versions.SummarySourceVersion, docType.token, None, text),
        subjectId = s,
        documentType = docType,
        windowKey = window.map(Collaboration.key),
        sourceVersion = Versions.SummarySourceVersion,
        text = text,
        textHash = Hashing.textHash(text),
        factIds = facts.distinct.sorted(using CodePointOrder.ordering).map(ref),
        generatorVersion = Versions.SummaryGenerator,
        templateVersion = template,
        dataScope = scope,
        provenance = Provenance(
          sourceType = SourceType.SCHOLARCHAIN,
          inputRunIds = inputs,
          supportRef = Some(support),
          step = Steps.Summaries,
          stepVersion = Versions.StepVersion,
          policyVersion = Some(Versions.Policy),
          runId = run
        )
      )
      RowJson.recordRow(record, Tables.SemanticSummaryT.schema)
    it.asScala.map { r =>
      kind match
        case SummaryFn.Researcher =>
          val f = SummaryTemplates.ResearcherFacts(
            r.getAs[String]("researcherId"),
            r.getAs[String]("displayName"),
            r.getAs[String]("windowKey"),
            r.getAs[String]("label"),
            r.getAs[String]("identityStatus"),
            r.getAs[Double]("identityConfidence"),
            r.getAs[Long]("publicationCount"),
            r.getAs[Long]("coauthorOccurrencesObserved"),
            r.getAs[Long]("coauthorOccurrencesResolved"),
            r.getAs[Long]("unresolvedMentionContribution"),
            r.getAs[Double]("averageCoauthorsObserved"),
            r.getAs[Double]("averageCoauthorsResolved"),
            r.getAs[Long]("maximumCoauthorsObserved"),
            r.getAs[Long]("maximumTeamWorkCount"),
            r.getAs[Long]("distinctResolvedCoauthors"),
            r.getAs[Long]("weightedDegree"),
            r.getAs[String]("graphCompleteness")
          )
          summary(
            f.researcherId,
            SummaryDocumentType.RESEARCHER_PROFILE,
            Some(f.windowKey),
            SummaryTemplates.researcher(f, dataScope),
            SummaryTemplates.researcherFacts(f),
            Versions.ResearcherTemplate,
            s"collab-metrics:${f.researcherId}|${f.windowKey}"
          )
        case _ =>
          val yearIdx = r.fieldIndex("year")
          val venueIdx = r.fieldIndex("venueId")
          val f = SummaryTemplates.WorkFacts(
            r.getAs[String]("workId"),
            r.getAs[String]("title"),
            Option.when(!r.isNullAt(yearIdx))(r.getInt(yearIdx)),
            Option.when(!r.isNullAt(venueIdx))(r.getString(venueIdx)),
            r.getAs[Int]("teamObserved"),
            r.getAs[Int]("distinctResolvedResearchers"),
            r.getAs[Int]("unresolvedMentions"),
            r.getAs[Int]("mentionCount")
          )
          summary(
            f.workId,
            SummaryDocumentType.WORK_SUMMARY,
            None,
            SummaryTemplates.work(f, dataScope),
            SummaryTemplates.workFacts(f),
            Versions.WorkTemplate,
            s"work-node:${f.workId}"
          )
    }.asJava

object SummaryFn:
  val Researcher = "researcher"
  val Work = "work"
