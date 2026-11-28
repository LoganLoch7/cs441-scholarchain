package scholarchain.spark

import org.apache.spark.sql.{Column, DataFrame, Row}
import org.apache.spark.sql.catalyst.expressions.{Alias, AttributeReference}
import org.apache.spark.sql.catalyst.plans.logical.Project
import org.apache.spark.sql.execution.LogicalRDD
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.{StringType, StructField, StructType}

import scholarchain.core.enums.{EdgeClass, IntegrityCause}
import scholarchain.core.id.ReferenceEntityIds
import scholarchain.spark.jobs.{Enrichment, Invariants}
import scholarchain.spark.output.{TableSpec, Tables}
import scholarchain.spark.schema.SparkSchemas

/** Phase 6 repair-02 (related defect). `Invariants.edgeEvidence` joins an edge table with frames
  * derived from its evidence table on `edgeId`. Both tables come from `Enrichment.edgesV2`: the
  * evidence frame is a reliable checkpoint (`Common.cut`, whose LogicalRDD keeps the origin's
  * attributes) carrying the UDF-created `edgeId`; the edge table passes that attribute unaliased
  * through a groupBy and its own cut, and the evidence table through a select. So the edge and the
  * evidence table share the `edgeId` ExprId, the shape EMR Serverless (Spark 4.1.1-amzn-0) was
  * OBSERVED to reject in `Summaries.communityProfiles` (job run 00gaksh20fcugo0f) and in the HA81
  * comparison join. Apache Spark 4.1.1 deduplicates such join inputs locally; whether EMR rejects
  * these particular joins is UNPROVED.
  *
  * The tables here are the REAL `edgesV2` output (both edge classes, exactly as `Enrichment.run`
  * calls it), so the shared lineage is the production one. Corruptions are applied with
  * `withColumn` / `unionByName`, which keep the `edgeId` attribute.
  *
  * Fixture per edge class: three edges X (3 evidence IDs, one repeated in the input), Y (2) and Z
  * (1). Corruption: X's evidenceCount 99 (count), Y's representatives replaced (representatives),
  * Z's digest zeroed (digest), one Y evidence row with the other edge class and one X evidence row
  * repeated (scope: 2 offending rows, subject the smaller of X and Y).
  */
class EdgeEvidenceLineageSuite extends SparkSuite:
  private def spark = TestSpark.spark
  private lazy val ctx = Params.ctx()
  private val TripleSchema =
    StructType(Seq("fromId", "toId", "evidenceId").map(StructField(_, StringType)))

  private lazy val institution = ReferenceEntityIds.rorInstitution("03bqmcz70").toOption.get.value

  /** One edge class: its edgesV2 arguments and the three edges' (fromId, toId, evidence IDs). */
  final case class Kind(
      edgeClass: EdgeClass,
      other: EdgeClass,
      properties: Column,
      supportRef: Column,
      edgeSpec: TableSpec,
      evidenceSpec: TableSpec,
      x: (String, String, Seq[String]),
      y: (String, String, Seq[String]),
      z: (String, String, Seq[String])
  ):
    def edgeTable: String = edgeSpec.name
    def evidenceTable: String = evidenceSpec.name

    def edges: DataFrame = tables._1
    def evidence: DataFrame = tables._2

    private lazy val tables: (DataFrame, DataFrame) =
      val rows = Seq(x, y, z).flatMap((f, t, evs) => evs.map(e => Row(f, t, e))) :+
        Row(x._1, x._2, x._3.head) // a repeated source record: one evidence row
      Enrichment.edgesV2(
        ctx,
        SparkSchemas.rowsToFrame(spark, rows, TripleSchema),
        edgeClass,
        Versions.EnrichmentPolicy,
        properties,
        supportRef,
        edgeSpec,
        evidenceSpec
      )

    lazy val idOf: Map[String, String] =
      edges
        .collect()
        .toVector
        .map(r => r.getAs[String]("fromId") -> r.getAs[String]("edgeId"))
        .toMap

  private def orcidRecord(i: Int) = s"orcid-record:${Ids.r(i).stripPrefix("orcid:")}"

  private lazy val affiliation = Kind(
    EdgeClass.AFFILIATED_WITH,
    EdgeClass.HAS_TOPIC,
    map(lit("assertionBasis"), lit("ORCID_EMPLOYMENT_RECORD")),
    concat(lit("orcid-employment:"), col("fromId"), lit("|"), col("toId")),
    Tables.AffiliatedWithT,
    Tables.AffiliatedWithEvidenceT,
    (Ids.r(4), institution, Seq(orcidRecord(11), orcidRecord(12), orcidRecord(13))),
    (Ids.r(5), institution, Seq(orcidRecord(21), orcidRecord(22))),
    (Ids.r(6), institution, Seq(orcidRecord(31)))
  )

  private lazy val topic = Kind(
    EdgeClass.HAS_TOPIC,
    EdgeClass.AFFILIATED_WITH,
    map(lit("assignmentSource"), lit("openalex-topic")),
    concat(lit("topic-assignment:"), col("fromId"), lit("|"), col("toId")),
    Tables.HasTopicT,
    Tables.HasTopicEvidenceT,
    (Ids.work(1), "topic:openalex:T10", Seq("openalex:I11", "openalex:I12", "openalex:I13")),
    (Ids.work(2), "topic:openalex:T10", Seq("openalex:I21", "openalex:I22")),
    (Ids.work(3), "topic:openalex:T20", Seq("openalex:I31"))
  )

  private def kinds = Seq(affiliation, topic)

  private def exprId(df: DataFrame, name: String) =
    df.queryExecution.analyzed.output.find(_.name == name).get.exprId

  /** Every violation row of `edgeEvidence`: (code, cause, windowKey, scope, subjectId, count,
    * detail, provenance step, provenance runId).
    */
  private def violations(k: Kind, edges: DataFrame, evidence: DataFrame) =
    Invariants
      .edgeEvidence(ctx, edges, k.edgeTable, evidence, k.evidenceTable)
      .flatMap(_.collect().toVector)
      .map { r =>
        val p = r.getAs[Row]("provenance")
        (
          r.getAs[String]("code"),
          r.getAs[String]("cause"),
          Option(r.getAs[String]("windowKey")),
          r.getAs[String]("scope"),
          r.getAs[String]("subjectId"),
          r.getAs[Long]("count"),
          r.getAs[String]("detail"),
          p.getAs[String]("step"),
          p.getAs[String]("runId")
        )
      }

  test("mechanism: the real edgesV2 edge and evidence tables share the edgeId attribute") {
    kinds.foreach { k =>
      assert(
        k.edges.queryExecution.analyzed.isInstanceOf[LogicalRDD],
        k.edges.queryExecution.analyzed.treeString
      )
      assertEquals(exprId(k.edges, "edgeId"), exprId(k.evidence, "edgeId"), k.edgeTable)
    }
  }

  test("supplement: the inputs of every edgeEvidence join share no attribute (ExprId)") {
    // independent of any analyzer's deduplication; this alone does not establish output
    // correctness (the exact-violations tests do). edgeEvidence builds all five joins from
    // edgeEvidenceJoinInputs only (it calls it and joins the returned pairs).
    def shared(pair: (DataFrame, DataFrame)): Seq[String] =
      val ids = pair._2.queryExecution.analyzed.output.map(_.exprId).toSet
      pair._1.queryExecution.analyzed.output.filter(a => ids.contains(a.exprId)).map(_.name)
    val found = kinds.flatMap { k =>
      val j = Invariants.edgeEvidenceJoinInputs(k.edges, k.evidence)
      Seq(
        "count" -> j.count,
        "scope" -> j.scope,
        "recompute" -> j.recompute,
        "representatives" -> j.representatives,
        "digest" -> j.digest
      ).map((n, pair) => s"${k.edgeTable}/$n" -> shared(pair))
    }.toMap
    assertEquals(found.size, 10)
    assertEquals(found, found.map((n, _) => n -> Seq.empty[String]))
  }

  test("edgeEvidence itself applies the edgeId re-alias (analysed plan, both edge classes)") {
    // the analysed plan of the count check holds a same-name re-alias of edgeId (an Alias of an
    // edgeId attribute to a new edgeId); no other step of the check re-aliases edgeId to itself
    val missing = kinds.filterNot { k =>
      val plan = Invariants
        .edgeEvidence(ctx, k.edges, k.edgeTable, k.evidence, k.evidenceTable)
        .head
        .queryExecution
        .analyzed
      plan.collect { case p: Project => p.projectList }.flatten.exists {
        case a @ Alias(x: AttributeReference, "edgeId") =>
          x.name == "edgeId" && a.exprId != x.exprId
        case _ => false
      }
    }
    assertEquals(missing.map(_.edgeTable), Seq.empty[String])
  }

  test("clean real edgesV2 output: no edge-evidence violation (both edge classes)") {
    kinds.foreach { k =>
      assertEquals(k.idOf.size, 3, k.edgeTable)
      assertEquals(k.evidence.count(), 6L, k.evidenceTable)
      assertEquals(violations(k, k.edges, k.evidence), Vector.empty, k.edgeTable)
    }
  }

  test("corrupted real edgesV2 output: exact violation rows of all four kinds (both classes)") {
    kinds.foreach { k =>
      val (xId, yId, zId) = (k.idOf(k.x._1), k.idOf(k.y._1), k.idOf(k.z._1))
      def at(id: String, v: Column, c: String) = when(col("edgeId") === id, v).otherwise(col(c))
      val edges = k.edges
        .withColumn("evidenceCount", at(xId, lit(99L), "evidenceCount"))
        .withColumn(
          "representativeEvidenceIds",
          at(yId, array(lit(k.y._3.last)), "representativeEvidenceIds")
        )
        .withColumn("evidenceSetDigest", at(zId, lit("sha256:" + "0" * 64), "evidenceSetDigest"))
      val evidence = k.evidence
        .withColumn(
          "edgeType",
          when(
            col("edgeId") === yId && col("evidenceId") === k.y._3.head,
            lit(k.other.toString)
          ).otherwise(col("edgeType"))
        )
        .unionByName(k.evidence.where(col("evidenceId") === k.x._3(1)))
      def row(cause: IntegrityCause, scope: String, subject: String, n: Long, detail: String) =
        (
          cause.code.toString,
          cause.token,
          Option.empty[String],
          scope,
          subject,
          n,
          detail,
          Steps.Integrity,
          Ids.RunId
        )
      val (et, vt) = (k.edgeTable, k.evidenceTable)
      val expected = Set(
        row(
          IntegrityCause.INVARIANTS_EDGE_EVIDENCE_COUNT,
          et,
          xId,
          1L,
          s"$et.evidenceCount differs from the distinct rows of $vt"
        ),
        row(
          IntegrityCause.INVARIANTS_EDGE_EVIDENCE_SCOPE,
          vt,
          Seq(xId, yId).min,
          2L,
          s"$vt rows differ from their edge (edgeType/windowKey) or repeat (edgeId, evidenceId)"
        ),
        row(
          IntegrityCause.INVARIANTS_EDGE_EVIDENCE_REPRESENTATIVES,
          et,
          yId,
          1L,
          s"$et.representativeEvidenceIds are not the min(K, n) smallest evidence IDs"
        ),
        row(
          IntegrityCause.INVARIANTS_EDGE_EVIDENCE_DIGEST,
          et,
          zId,
          1L,
          s"$et.evidenceSetDigest differs from the digest of $vt"
        )
      )
      val found = violations(k, edges, evidence)
      assertEquals(found.size, 4, et)
      assertEquals(found.toSet, expected, et)
    }
  }
