package scholarchain.spark.jobs

import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*

import org.apache.spark.api.java.function.MapPartitionsFunction
import org.apache.spark.sql.{Column, DataFrame, Encoders, Row}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.{ArrayType, IntegerType, StringType, StructField, StructType}

import scholarchain.core.enums.{EdgeClass, IdentifierScheme}
import scholarchain.core.id.{ReferenceEntityIds, RunId, SourceRecordId}
import scholarchain.core.json.{ScholarJson, Wire}
import scholarchain.core.model.{ExternalIdentifier, GraphEdgeV2, Institution}
import scholarchain.spark.{AnalysisContext, IdUdfs, Prov, Steps, Versions}
import scholarchain.spark.digest.DistributedDigest
import scholarchain.spark.io.InputFrames
import scholarchain.spark.metrics.RunMetrics
import scholarchain.spark.output.{TableSpec, Tables}
import scholarchain.spark.schema.{EnrichmentSchemas, RowJson}
import scholarchain.spark.schema.SparkSchemas.conform

/** Job 1b: enrichment nodes and links (D5).
  *
  *   - Institution nodes: verified institution-v1 records (core codec) with a normalized ROR are
  *     re-keyed to `institution:ror:<ror>` (core `ReferenceEntityIds.rorInstitution`); the OpenAlex
  *     ID stays an external identifier and the provenance source record. Records without ROR get no
  *     node (counted). The records of one ROR are ranked in a TOTAL order (OpenAlex ID, then the
  *     whole line) by a row_number window; the first is the representative. Of the others only
  *     their OpenAlex external identifiers are extracted on the executors and collected per ROR
  *     (never whole JSON lines), and added to the representative's external IDs (counted:
  *     institutionRorsWithMultipleRecords, institutionRecordsMergedIntoRor). A record that cannot
  *     be re-keyed is counted (institutionRecordsUnusable), never silently dropped.
  *   - AFFILIATED_WITH (graph-edge-v2): ONLY from an ORCID source-person-v1 employment with a
  *     normalized ROR, for a canonical researcher whose externalIds hold that ORCID, and only when
  *     the institution node exists. Labelled as an ORCID-asserted employment affiliation, NOT an
  *     affiliation at publication time (properties `assertionBasis`, `temporalScope`). Coverage and
  *     unmatched records are counted.
  *   - Topic (topic-v1) and HAS_TOPIC (graph-edge-v2): no Phase 4/5 input has topics, so a real run
  *     passes an empty assignment frame and the tables are empty with an emptyReason. The code path
  *     is tested with SYNTHETIC fixtures only.
  *
  * graph-edge-v2 edges ([[edgesV2]]): the ID is the evidence-independent `GraphEdgeIdV2` of the
  * identity tuple (edgeType, fromId, toId, policyVersion, unwindowed); `evidenceCount` is the full
  * number of distinct evidence IDs; `representativeEvidenceIds` are exactly the min(K, n)
  * code-point-smallest of them ([[SmallestK]]: spread by (edgeId, evidenceId), partial top-K per
  * spread partition, exact merge per edge, so a hub edge is never sorted in one task; K =
  * `--edge-evidence-representative-limit`, default 8, 1..32); `evidenceSetDigest` is the
  * graph-edge-evidence-set-v1 bucketed digest computed distributedly (groupBy(edge, bucket)
  * streams, then a per-edge combine over at most 4096 bucket rows); EVERY evidence ID is a row of
  * the graph-edge-evidence-v1 side table (no silent truncation).
  *
  * Shuffles: the ROR row_number window, groupBy(ror) of OpenAlex IDs, the person/researcher join on
  * ORCID, the institution semi-join, per edge table: distinct evidence, groupBy(edge), the
  * SmallestK spread and merge, the digest buckets. Driver: counters only.
  */
object Enrichment:
  final case class Result(
      tables: Map[String, DataFrame],
      topicSupport: DataFrame,
      counters: Vector[(String, Long)]
  )

  /** graph-edge-v2 edges and their evidence side table from distinct (fromId, toId, evidenceId)
    * triples (columns `fromId`, `toId`, `evidenceId`). `properties` is a fixed-key map column and
    * `supportRef` the provenance pointer of an edge (both evaluated per edge row).
    */
  def edgesV2(
      ctx: AnalysisContext,
      triples: DataFrame,
      edgeType: EdgeClass,
      policy: String,
      properties: Column,
      supportRef: Column,
      edgeSpec: TableSpec,
      evidenceSpec: TableSpec
  ): (DataFrame, DataFrame) =
    val k = ctx.representativeLimit
    val evidence = triples
      .select("fromId", "toId", "evidenceId")
      .distinct()
      .withColumn(
        "edgeId",
        IdUdfs.graphEdgeIdV2(
          lit(edgeType.toString),
          col("fromId"),
          col("toId"),
          lit(policy),
          Common.nullString
        )
      )
      .transform(Common.cut)
    val counts =
      evidence.groupBy("edgeId", "fromId", "toId").agg(count(lit(1)).as("evidenceCount"))
    // bounded smallest-K (review round 4 finding 3, round 5 finding 6): spread by (edge, evidence),
    // partial top-K per spread partition, exact merge per edge; no per-edge window or sort
    val representatives = SmallestK.of(
      evidence.select("edgeId", "evidenceId"),
      "edgeId",
      "evidenceId",
      k,
      "representativeEvidenceIds"
    )
    // an edge whose evidence IDs are all null has no SmallestK row: empty array, as before
    val noRepresentatives: Column = array().cast(ArrayType(StringType, containsNull = false))
    val digests = DistributedDigest
      .perGroup(
        evidence.select(col("edgeId").as("g"), IdUdfs.evidenceHash(col("evidenceId")).as("h")),
        GraphEdgeV2.EvidenceSetProfile
      )
      .select(
        col("g").as("edgeId"),
        // a failed digest stays null: core validation rejects the row and the gate fails
        when(col("error").isNull, concat(lit("sha256:"), col("hex"))).as("evidenceSetDigest")
      )
    val edges = conform(
      counts
        .join(representatives, Seq("edgeId"), "left")
        .join(digests, Seq("edgeId"), "left")
        .select(
          col("edgeId"),
          col("fromId"),
          lit(edgeType.toString).as("edgeType"),
          col("toId"),
          Common.nullString.as("windowKey"),
          properties.as("properties"),
          lit(policy).as("policyVersion"),
          col("evidenceCount"),
          lit(k).as("representativeLimit"),
          coalesce(col("representativeEvidenceIds"), noRepresentatives)
            .as("representativeEvidenceIds"),
          col("evidenceSetDigest"),
          concat(lit(GraphEdgeV2.EvidenceRefPrefix), col("edgeId")).as("evidenceRef"),
          Prov.derived(ctx, Steps.Enrichment, supportRef).as("provenance")
        ),
      edgeSpec.struct
    ).transform(Common.cut)
    val side = conform(
      evidence.select(
        col("edgeId"),
        lit(edgeType.toString).as("edgeType"),
        Common.nullString.as("windowKey"),
        col("evidenceId"),
        Prov.derived(ctx, Steps.Enrichment, supportRef).as("provenance")
      ),
      evidenceSpec.struct
    )
    (edges, side)

  def run(ctx: AnalysisContext, in: InputFrames, canonical: Canonical.Result): Result =
    // institutions: representative per ROR by row_number in a TOTAL order (OpenAlex ID, line)
    val withRor = in.institutions.where(col("ror").isNotNull)
    val ranked = withRor
      .withColumn(
        "rn",
        row_number().over(
          Window.partitionBy("ror").orderBy(col("sourceInstitutionId"), col("line"))
        )
      )
      .transform(Common.cut)
    // the OpenAlex identifiers of the other records of each ROR (no whole lines collected)
    val mergedIds = ranked
      .where(col("rn") > 1)
      .select(col("ror"), col("rn"), col("line"))
      .mapPartitions(OpenAlexIdsFn(), Encoders.row(OpenAlexIdsFn.schema))
      .groupBy("ror")
      .agg(sort_array(collect_list(struct(col("rn"), col("ord"), col("idJson")))).as("ids"))
    val built = ranked
      .where(col("rn") === 1)
      .select("ror", "line")
      .join(mergedIds, Seq("ror"), "left")
      .select(col("line"), col("ids"))
      .mapPartitions(
        InstitutionFn(ctx.runId, ctx.inputRunIds.mkString(",")),
        Encoders.row(InstitutionFn.schema)
      )
      .transform(Common.cut)
    val institution = conform(built.where(col("error").isNull), Tables.InstitutionT.struct)
      .transform(Common.cut)
    val unusable = built.where(col("error").isNotNull).count()
    val rankStats = ranked
      .agg(count(when(col("rn") === 2, 1)), count(when(col("rn") > 1, 1)))
      .first()

    // ORCID-asserted employment affiliations
    val employments = in.persons
      .where(col("orcid").isNotNull)
      .select(col("orcid"), col("personRef"), explode(col("employments")).as("e"))
      .select(
        col("orcid"),
        col("personRef"),
        col("e.scheme").as("scheme"),
        col("e.normalizedId").as("ror")
      )
    val researcherOrcids = canonical.researchers
      .select(col("researcherId"), explode(col("orcids")).as("orcid"))
    val rorEmployments =
      employments.where(col("scheme") === "ROR" && col("ror").isNotNull)
    val matched = rorEmployments
      .join(researcherOrcids, Seq("orcid"))
      .withColumn("institutionId", IdUdfs.rorInstitution(col("ror")))
    val linked = matched.join(
      institution.select("institutionId"),
      Seq("institutionId"),
      "left_semi"
    )
    val (affiliation, affiliationEvidence) = edgesV2(
      ctx,
      linked.select(
        col("researcherId").as("fromId"),
        col("institutionId").as("toId"),
        col("personRef").as("evidenceId")
      ),
      EdgeClass.AFFILIATED_WITH,
      Versions.EnrichmentPolicy,
      map(
        lit("assertionBasis"),
        lit("ORCID_EMPLOYMENT_RECORD"),
        lit("temporalScope"),
        lit("NOT_PUBLICATION_TIME"),
        lit("label"),
        lit("ORCID-asserted employment affiliation; not an affiliation at publication time")
      ),
      concat(lit("orcid-employment:"), col("fromId"), lit("|"), col("toId")),
      Tables.AffiliatedWithT,
      Tables.AffiliatedWithEvidenceT
    )

    // topics (synthetic fixtures only in Phase 6)
    val assignments = in.topicAssignments
      .withColumn("topicRef", IdUdfs.openAlexTopic(col("topicId")))
      .join(canonical.works.select("workId"), Seq("workId"), "left_semi")
      .transform(Common.cut)
    val topicSupport = assignments
      .groupBy("topicRef")
      .agg(count_distinct(col("workId")).as("works"), min(col("topicName")).as("name"))
      .transform(Common.cut)
    val topic = conform(
      topicSupport.select(
        col("topicRef").as("topicId"),
        col("name"),
        IdUdfs.normalizeName(col("name")).as("normalizedName"),
        array().cast(ArrayType(SparkSchemasRef.externalIdentifier)).as("externalIds"),
        Prov
          .derived(ctx, Steps.Enrichment, concat(lit("topic-works:"), col("topicRef")))
          .as("provenance")
      ),
      Tables.TopicT.struct
    )
    val (hasTopic, hasTopicEvidence) = edgesV2(
      ctx,
      assignments.select(
        col("workId").as("fromId"),
        col("topicRef").as("toId"),
        col("sourceRecordId").as("evidenceId")
      ),
      EdgeClass.HAS_TOPIC,
      Versions.EnrichmentPolicy,
      map(lit("assignmentSource"), lit("openalex-topic")),
      concat(lit("topic-assignment:"), col("fromId"), lit("|"), col("toId")),
      Tables.HasTopicT,
      Tables.HasTopicEvidenceT
    )
    if RunMetrics.active then
      Seq(affiliation -> "affiliated_with", hasTopic -> "has_topic").foreach { (df, t) =>
        val r = df.agg(max(col("evidenceCount"))).first()
        RunMetrics.note(s"edges.maxEvidencePerEdge.$t", if r.isNullAt(0) then 0L else r.getLong(0))
      }

    val ic = in.institutions
      .agg(count(lit(1)), count(when(col("ror").isNotNull, 1)))
      .first()
    val counters = Vector(
      "institutionRecords" -> ic.getLong(0),
      "institutionRecordsWithRor" -> ic.getLong(1),
      "institutionRecordsWithoutRor" -> (ic.getLong(0) - ic.getLong(1)),
      "institutionNodes" -> institution.count(),
      "institutionRorsWithMultipleRecords" -> rankStats.getLong(0),
      "institutionRecordsMergedIntoRor" -> rankStats.getLong(1),
      "institutionRecordsUnusable" -> unusable,
      "orcidPersonRecords" -> in.persons.count(),
      "researchersWithOrcid" -> researcherOrcids.select("researcherId").distinct().count(),
      "orcidRecordsMatchedToResearchers" ->
        in.persons.join(researcherOrcids, Seq("orcid"), "left_semi").count(),
      "orcidEmployments" -> employments.count(),
      "orcidEmploymentsWithRor" -> rorEmployments.count(),
      "orcidRorEmploymentsMatchedToResearcher" -> matched.count(),
      "orcidRorEmploymentsWithoutInstitutionNode" ->
        matched
          .join(institution.select("institutionId"), Seq("institutionId"), "left_anti")
          .count(),
      "affiliationEdges" -> affiliation.count(),
      "topicAssignments" -> in.topicAssignments.count(),
      "topicAssignmentsOnCanonicalWorks" -> assignments.count(),
      "topicNodes" -> topicSupport.count()
    )
    Result(
      Map(
        Tables.InstitutionT.name -> institution,
        Tables.AffiliatedWithT.name -> affiliation,
        Tables.AffiliatedWithEvidenceT.name -> affiliationEvidence,
        Tables.TopicT.name -> topic,
        Tables.HasTopicT.name -> hasTopic,
        Tables.HasTopicEvidenceT.name -> hasTopicEvidence
      ),
      topicSupport,
      counters
    )

/** Extracts the OpenAlex external identifiers of non-representative institution-v1 lines (rows ror,
  * rn, line): one output row per identifier (ror, rn, ord = position among the record's OpenAlex
  * identifiers, idJson = the identifier's core JSON). An undecodable line contributes nothing
  * (inputs were decoded by the core codec already).
  */
final class OpenAlexIdsFn extends MapPartitionsFunction[Row, Row]:
  override def call(it: java.util.Iterator[Row]): java.util.Iterator[Row] =
    it.asScala.flatMap { r =>
      val ror = r.getString(0)
      val rn = r.getInt(1)
      Wire.decode[Institution](r.getString(2)) match
        case Left(_)  => Iterator.empty
        case Right(i) =>
          i.externalIds
            .filter(_.scheme == IdentifierScheme.OPENALEX)
            .zipWithIndex
            .iterator
            .map((e, ord) => Row(ror, rn, ord, ScholarJson.write(e)))
    }.asJava

object OpenAlexIdsFn:
  val schema: StructType = StructType(
    Seq(
      StructField("ror", StringType),
      StructField("rn", IntegerType),
      StructField("ord", IntegerType),
      StructField("idJson", StringType)
    )
  )

/** Re-keys the representative institution-v1 line of a ROR (row: line, ids = sorted (rn, ord,
  * idJson) OpenAlex identifiers of the other records, or null) to an `institution:ror:<ror>`
  * institution-v1 row.
  */
final class InstitutionFn(runId: String, inputRunIds: String)
    extends MapPartitionsFunction[Row, Row]:
  override def call(it: java.util.Iterator[Row]): java.util.Iterator[Row] =
    val run = RunId.parse(runId).fold(e => throw IllegalArgumentException(e), identity)
    val inputs = inputRunIds
      .split(',')
      .toVector
      .filter(_.nonEmpty)
      .map(s => RunId.parse(s).fold(e => throw IllegalArgumentException(e), identity))
    val width = Tables.InstitutionT.struct.fields.length
    def error(msg: String) = Row.fromSeq(Seq.fill[Any](width)(null) :+ msg.take(512))
    it.asScala.map { r =>
      val others =
        if r.isNullAt(1) then Vector.empty[ExternalIdentifier]
        else
          val buf = ArrayBuffer[ExternalIdentifier]()
          r.getSeq[Row](1).foreach(x => buf += ScholarJson.read[ExternalIdentifier](x.getString(2)))
          buf.toVector
      Wire.decode[Institution](r.getString(0)) match
        case Left(fs) => error(s"kept record undecodable: ${fs.map(_.detail).mkString("; ")}")
        case Right(i) =>
          val ror = i.externalIds
            .find(_.scheme == IdentifierScheme.ROR)
            .flatMap(_.normalized)
          val built = for
            rorValue <- ror.toRight("no normalized ROR")
            id <- ReferenceEntityIds.rorInstitution(rorValue)
            source <- SourceRecordId.parse(i.institutionId.value)
          yield
            val known = i.externalIds.map(e => (e.scheme, e.normalized.getOrElse(e.raw))).toSet
            val extra = others
              .filterNot(e => known((e.scheme, e.normalized.getOrElse(e.raw))))
              .distinctBy(e => e.normalized.getOrElse(e.raw))
            val rekeyed = i.copy(
              institutionId = id,
              externalIds = i.externalIds ++ extra,
              provenance = i.provenance.copy(
                sourceRecordId = Some(source),
                inputRunIds = inputs,
                supportRef = None,
                step = Steps.Enrichment,
                stepVersion = Versions.StepVersion,
                policyVersion = Some(Versions.EnrichmentPolicy),
                runId = run
              )
            )
            Row.fromSeq(RowJson.recordRow(rekeyed, EnrichmentSchemas.institution).toSeq :+ null)
          built.fold(error, identity)
    }.asJava

object InstitutionFn:
  /** The institution-v1 columns plus `error` (a record that could not be re-keyed). */
  val schema: StructType =
    StructType(Tables.InstitutionT.struct.fields :+ StructField("error", StringType))
