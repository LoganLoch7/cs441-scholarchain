package scholarchain.spark

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, ObjectInputStream, ObjectOutputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.HexFormat

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.core.enums.*
import scholarchain.core.id.*
import scholarchain.core.json.Wire
import scholarchain.core.model.*
import scholarchain.spark.digest.DistributedDigest
import scholarchain.spark.jobs.{Communities, Enrichment, Integrity, Invariants, KCore}
import scholarchain.spark.jobs.{Common, Reconciliation}
import scholarchain.spark.metrics.RunMetrics
import scholarchain.spark.output.{Checksums, Export, HadoopConf, ListedFile, ListingBudget}
import scholarchain.spark.output.{Tables, Validation}
import scholarchain.spark.schema.{RowJson, SparkSchemas}

/** SPEC-P6-SCALE-V2 obligations of this module (human authorization HA5), each checked against an
  * independent oracle (core pure functions, Java SHA-256, brute force) rather than against itself:
  * logical-content-v2, the distributed bucketed digest, graph-integrity-violation-v2 aggregation
  * and key uniqueness, exact LPA comparison, the histogram h-index, the field-level link counter,
  * graph-edge-v2 with its evidence side table and invariants, executor read-back checksums, the
  * rows-per-file layout and the module-local metrics listener.
  */
class ScaleV2Suite extends SparkSuite:
  private def spark = TestSpark.spark
  private lazy val ctx = Params.ctx()
  private def rows(df: DataFrame): Vector[Row] = df.collect().toVector
  private def sha(bytes: Array[Byte]) =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

  // ---------------------------------------------------------------- logical-content-v2

  private def stageCounts(values: Seq[Long]): DataFrame =
    SparkSchemas.recordsToFrame(
      spark,
      values.zipWithIndex.map((v, i) =>
        Common.stageCount(ctx, Steps.Export, s"c${i % 7}", None, v)
      ),
      Tables.StageCountT.schema
    )

  /** Core oracle: the run-independent lines of the collected rows digested by core `of`. */
  private def oracle(df: DataFrame): String =
    val spec = Tables.StageCountT
    val lines =
      rows(df).flatMap(r => spec.lines.line(RowJson.toJson(r, spec.schema.columns)).toOption)
    LogicalContentDigestV2.of(lines).fold(e => fail(e), identity)

  test("logical-content-v2: equals the core oracle for 1, 3 and 64 shuffle partitions") {
    // duplicates included: c0..c6 with values cycling over 3 values -> repeated identical rows
    val df = stageCounts((0 until 60).map(i => (i % 3).toLong))
    val expected = oracle(df)
    val got = Seq("1", "3", "64").map { p =>
      spark.conf.set("spark.sql.shuffle.partitions", p)
      try Validation.check(df, Tables.StageCountT)
      finally spark.conf.set("spark.sql.shuffle.partitions", "2")
    }
    got.foreach { c =>
      assertEquals(c.logicalContentDigestVersion, "logical-content-v2")
      assertEquals(c.logicalContentDigest, expected)
      assertEquals((c.rows, c.rejected), (60L, 0L))
    }
    // duplicate-sensitive: one copy of a repeated row less changes the digest
    val fewer = stageCounts((0 until 59).map(i => (i % 3).toLong))
    assertNotEquals(Validation.check(fewer, Tables.StageCountT).logicalContentDigest, expected)
    // never equal to (and never compared with) the v1 digest of the same lines
    val lines = rows(df).flatMap(r =>
      Tables.StageCountT.lines
        .line(RowJson.toJson(r, Tables.StageCountT.schema.columns))
        .toOption
    )
    assertNotEquals(LogicalContentDigest.of(lines), expected)
  }

  test("logical-content-v2: rejected rows never enter the digest; they are counted with samples") {
    val good = stageCounts(Seq(1L, 2L, 3L))
    val bad = stageCounts(Seq(-1L)) // StageCount.value must be >= 0
    val c = Validation.check(good.unionByName(bad), Tables.StageCountT)
    assertEquals((c.rows, c.rejected), (4L, 1L))
    assert(c.rejectSamples.contains("value"), c.rejectSamples)
    assertEquals(c.logicalContentDigest, oracle(good))
    // an empty table: the pinned empty-multiset value
    val empty = Validation.check(good.limit(0), Tables.StageCountT)
    assertEquals(empty.logicalContentDigest, LogicalContentDigestV2.of(Vector.empty).toOption.get)
  }

  // ---------------------------------------------------------------- distributed digest

  private val GH = StructType(Seq(StructField("g", StringType), StructField("h", StringType)))

  test("distributed digest: a heavily duplicated element is one (h, m) pair; equals core") {
    val h = Hashing.digest("t", "x")
    val other = Hashing.digest("t", "y")
    val df = spark
      .range(0, 20000)
      .select(lit("g").as("g"), when(col("id") === 7, lit(other)).otherwise(lit(h)).as("h"))
    val p = LogicalContentDigestV2.Profile
    val (r, maxBucket) =
      DistributedDigest.combineOnDriver(DistributedDigest.bucketResults(df, p, 8), p, "dup")
    val expected = BucketedMultisetDigest.ofCounts(p, Vector(h -> 19999L, other -> 1L))
    assertEquals(Right(r), expected)
    assertEquals((r.distinct, r.elements), (2L, 20000L))
    assert(maxBucket >= 19999L, maxBucket)
    // per group on the executors equals the driver combine
    val per = rows(DistributedDigest.perGroup(df, p))
    assertEquals(per.map(x => x.getAs[String]("hex")), Vector(r.hex))
  }

  test("distributed digest: a split bucket and a missing hash fail closed") {
    val p = LogicalContentDigestV2.Profile
    val h = "abc" + "0" * 61
    val split = SparkSchemas.rowsToFrame(
      spark,
      Seq(Row("g", 2748, h, 1L, 1L, null), Row("g", 2748, h, 1L, 1L, null)),
      DistributedDigest.BucketSchema
    )
    intercept[IllegalStateException](DistributedDigest.combineOnDriver(split, p, "split"))
    val missing = SparkSchemas.rowsToFrame(spark, Seq(Row("g", null)), GH)
    intercept[IllegalStateException](
      DistributedDigest.combineOnDriver(DistributedDigest.bucketResults(missing, p, 2), p, "null")
    )
  }

  // ---------------------------------------------------------------- integrity v2

  private def iv(
      cause: IntegrityCause,
      window: Option[String],
      scope: Option[String],
      subject: Option[String],
      n: Long,
      detail: String
  ) = Common.violation(ctx, cause, window, scope, subject, n, detail)

  private def ivFrame(vs: Seq[IntegrityViolationV2]): DataFrame =
    SparkSchemas.recordsToFrame(spark, vs, Tables.IntegrityViolationT.schema)

  test("integrity v2: identical keys merge (sum, smallest detail); distinct causes/scopes never") {
    val w = Ids.work(2)
    val ref = "invariants.dangling-reference"
    val sameId = Ids.r(9)
    val in = Vector(
      iv(IntegrityCause.RECONCILIATION_ONLY_IN_CANONICAL, None, None, Some(w), 2, "b detail"),
      iv(IntegrityCause.RECONCILIATION_ONLY_IN_CANONICAL, None, None, Some(w), 3, "a detail"),
      iv(IntegrityCause.RECONCILIATION_UNEXPLAINED_REPEAT, None, None, Some(w), 1, "repeat"),
      // the F-B collision class: same code and smallest ID, different columns / producers
      iv(IntegrityCause.INVARIANTS_DANGLING_REFERENCE, None, Some("t_a.x"), Some(sameId), 1, ref),
      iv(IntegrityCause.INVARIANTS_DANGLING_REFERENCE, None, Some("t_b.y"), Some(sameId), 4, ref),
      iv(IntegrityCause.CANONICAL_DANGLING_MEMBER, None, None, Some(sameId), 1, "member")
    )
    val merged = Integrity.aggregate(ivFrame(in))
    Integrity.assertUniqueKeys(merged)
    val got = rows(merged)
      .map(r =>
        (
          r.getAs[String]("cause"),
          Option(r.getAs[String]("scope")),
          r.getAs[String]("subjectId"),
          r.getAs[Long]("count"),
          r.getAs[String]("detail")
        )
      )
      .toSet
    assertEquals(
      got,
      Set(
        ("reconciliation.only-in-canonical", None, w, 5L, "a detail"),
        ("reconciliation.unexplained-repeat", None, w, 1L, "repeat"),
        (ref, Some("t_a.x"), sameId, 1L, ref),
        (ref, Some("t_b.y"), sameId, 4L, ref),
        ("canonical.dangling-member", None, sameId, 1L, "member")
      )
    )
    // the Spark aggregation equals the core oracle
    assertEquals(
      rows(merged).map(r => (r.getAs[String]("cause"), r.getAs[Long]("count"))).toSet,
      IntegrityViolationV2.aggregate(in).toOption.get.map(v => (v.cause.token, v.count)).toSet
    )
    assertEquals(Validation.check(merged, Tables.IntegrityViolationT).rejected, 0L)
  }

  test("integrity v2: different provenance under one key, and a repeated key, fail the run") {
    val w = Ids.work(1)
    val a = iv(IntegrityCause.RECONCILIATION_ONLY_IN_CANONICAL, None, None, Some(w), 1, "x")
    val b = a.copy(provenance = a.provenance.copy(step = "spark.other"))
    intercept[IllegalStateException](rows(Integrity.aggregate(ivFrame(Vector(a, b)))))
    intercept[IllegalStateException](Integrity.assertUniqueKeys(ivFrame(Vector(a, a))))
  }

  test("integrity v2: one work with an onlyIn triple AND an unexplained repeat -> two keys") {
    import F1.m
    val c = scholarchain.spark.jobs.Canonical.run(ctx, F1.fixture.frames)
    val co = scholarchain.spark.jobs.Collaboration
      .run(ctx, c, c.counters.toMap.apply("duplicateWorkLinesRemoved"))
    val w2 = Ids.work(2)
    val altered = F1.fixture.candidates.filterNot(_ == (w2, m(2, 1), m(2, 3))) :+
      (w2, m(2, 1), m(2, 2))
    val res =
      Reconciliation.run(ctx, F1.fixture.copy(candidates = altered).frames.candidates, c, co.pairs)
    val v = rows(Integrity.aggregate(res.violations))
      .map(r => (r.getAs[String]("cause"), r.getAs[String]("subjectId"), r.getAs[Long]("count")))
      .toSet
    assertEquals(
      v,
      Set(
        ("reconciliation.only-in-canonical", w2, 1L),
        ("reconciliation.unexplained-repeat", w2, 1L)
      )
    )
    Integrity.checkReconciliation(res.violations, res.record)
    // a record disagreeing with the cause totals fails closed
    intercept[IllegalStateException](
      Integrity.checkReconciliation(res.violations, res.record.copy(onlyInCanonical = 2))
    )
  }

  // ---------------------------------------------------------------- LPA exact comparison

  test("LPA: mismatch counts are exact per lookback; a node missing on one side is reported") {
    val schema = StructType(
      Seq(
        StructField("windowKey", StringType),
        StructField("researcherId", StringType),
        StructField("label", StringType),
        StructField("prevHist", ArrayType(StringType)),
        StructField("inNext", BooleanType),
        StructField("inPrev", BooleanType)
      )
    )
    val state = SparkSchemas.rowsToFrame(
      spark,
      Seq(
        Row("w", "a", "a", Seq("b", "a"), true, true), // differs from A_{i-1}, equals A_{i-2}
        Row("w", "b", "a", Seq("a", "b"), true, true), // equals A_{i-1}
        Row("w", "c", "c", Seq("c", "c"), true, true),
        Row("v", "x", null, Seq("x", "x"), null, true) // missing in the new assignment
      ),
      schema
    )
    val got = Communities.mismatchCounts(state, 2)
    assertEquals(got("w"), (0L, Vector(1L, 1L)))
    assertEquals(got("v")._1, 1L)
  }

  test("LPA: lookback 1 never detects a cycle; results equal the core oracle for L = 1, 2, 3") {
    val ns = (0 until 18).map(i => f"n$i%02d")
    val es = (0 until 18)
      .flatMap(i => Seq((i, (i * 5 + 2) % 18), (i, (i + 1) % 18)))
      .filter((x, y) => x != y)
      .map((x, y) => if x < y then (x, y) else (y, x))
      .distinct
      .map((x, y) => (ns(x), ns(y), (x * y) % 2 + 1L))
    val w = Params.Y2020.windowKey.value
    Seq(
      LabelPropagationParameters(0.0, 7, 1),
      LabelPropagationParameters(0.0, 7, 2),
      LabelPropagationParameters(1.0, 9, 3)
    ).foreach { p =>
      val (labels, outcome) = Communities.propagate(
        GraphFrames.nodes(w, ns),
        jobs.Graph.adjacency(GraphFrames.edges(w, es)),
        p,
        2
      )
      val o = LabelPropagation.run(ns, es.map((a, b, x) => (a, b, x.toDouble)), p)
      val got = rows(labels).map(r => r.getAs[String]("researcherId") -> r.getAs[String]("label"))
      assertEquals(
        (got.toMap, outcome(w).status, outcome(w).iterations),
        (o.labels, o.status, o.iterations),
        p
      )
      if p.cycleLookback == 1 then
        assertNotEquals(outcome(w).status, CommunityStatus.CYCLE_DETECTED)
    }
  }

  // ---------------------------------------------------------------- k-core histogram

  test("k-core: the histogram h-index equals a brute-force h-index (hub of 300 neighbours)") {
    val rnd = new scala.util.Random(42)
    val nodes = (0 until 40).map(i => s"v$i") :+ "hub"
    val msgs = nodes.flatMap { n =>
      val d = if n == "hub" then 300 else rnd.nextInt(12)
      (0 until d).map(_ => (n, rnd.nextInt(if n == "hub" then 400 else 15)))
    }
    val df = SparkSchemas.rowsToFrame(
      spark,
      msgs.map((n, c) => Row("w", n, c)),
      StructType(
        Seq(
          StructField("windowKey", StringType),
          StructField("researcherId", StringType),
          StructField("nc", IntegerType)
        )
      )
    )
    def brute(cs: Seq[Int]): Int =
      (0 to cs.size).filter(h => cs.count(_ >= h) >= h).max
    val expected = msgs.groupMap(_._1)(_._2).map((n, cs) => n -> brute(cs))
    val got = rows(KCore.hIndexFromHistogram(df)).map(r => r.getString(1) -> r.getInt(2)).toMap
    assertEquals(got, expected)
    // no degree-dependent array: the plan collects no neighbour list
    val plan = KCore.hIndexFromHistogram(df).queryExecution.optimizedPlan.toString
    assert(!plan.contains("collect_list"), plan)
  }

  // ---------------------------------------------------------------- decision-link counter

  test("decision-link counter: the column predicate equals the core field-level rule") {
    val refs = Vector(
      Ids.mention(1, 1),
      "mention:bogus",
      "sc-researcher:v1:" + "a" * 64,
      Ids.r(3),
      "source-author:openalex:W1#2"
    )
    val roles = DecisionLinkRole.values.toVector.map(_.toString) ++ Vector("UNKNOWN", null)
    val cases = for r <- roles; c <- refs yield (r, c)
    val df = SparkSchemas.rowsToFrame(
      spark,
      cases.map((r, c) => Row(r, c)),
      StructType(Seq(StructField("linkRole", StringType), StructField("counterpartId", StringType)))
    )
    val got = rows(
      df.select(
        col("linkRole"),
        col("counterpartId"),
        IdUdfs.acceptedCounterpartUnresolvedMention(col("linkRole"), col("counterpartId"))
      )
    ).map(r => (Option(r.getString(0)), r.getString(1)) -> r.getBoolean(2)).toMap
    cases.foreach { (r, c) =>
      val expected = DecisionLinkRole.values
        .find(_.toString == r)
        .exists(role => MentionDecisionLink.isAcceptedCounterpartUnresolvedMention(role, c))
      assertEquals(got((Option(r), c)), expected, (r, c))
    }
    // the one-aggregate counter over links
    val counts = scholarchain.spark.jobs.Canonical.linkCounts(df.where(col("linkRole").isNotNull))
    assertEquals(counts.acceptedCounterpartUnresolvedMention, 1L) // the well-formed mention only
    assertEquals(counts.total, (roles.size - 1).toLong * refs.size)
  }

  // ---------------------------------------------------------------- graph-edge-v2 evidence

  private val Ror = "03bqmcz70"
  private lazy val institution =
    ReferenceEntityIds.rorInstitution(Ror).toOption.get.value
  private def evidenceId(i: Int) = s"orcid-record:${Ids.r(i).stripPrefix("orcid:")}"

  private def triples(n: Int): DataFrame =
    SparkSchemas.rowsToFrame(
      spark,
      (1 to n).map(i => Row(Ids.r(4), institution, evidenceId(i))) :+
        Row(Ids.r(4), institution, evidenceId(1)), // a repeated source record: one evidence row
      StructType(Seq("fromId", "toId", "evidenceId").map(StructField(_, StringType)))
    )

  private def affiliation(c: AnalysisContext, n: Int) = Enrichment.edgesV2(
    c,
    triples(n),
    EdgeClass.AFFILIATED_WITH,
    Versions.EnrichmentPolicy,
    map(lit("assertionBasis"), lit("ORCID_EMPLOYMENT_RECORD")),
    concat(lit("orcid-employment:"), col("fromId"), lit("|"), col("toId")),
    Tables.AffiliatedWithT,
    Tables.AffiliatedWithEvidenceT
  )

  private def decodeEdge(r: Row): GraphEdgeV2 =
    val json = RowJson.toJson(r, Tables.AffiliatedWithT.schema.columns)
    val line = ujson.Obj.from(
      (Wire.SchemaVersionKey -> ujson.Str(Tables.AffiliatedWithT.schemaVersion)) +: json.value.toSeq
    )
    Wire.decode[GraphEdgeV2](ujson.write(line)).fold(e => fail(e.toString), identity)

  test("graph-edge-v2: evidence-independent ID, full count, K smallest representatives, digest") {
    val k3 = Params.ctx(Params.params().copy(edgeEvidenceRepresentativeLimit = Some(3)))
    val (edges, evidence) = affiliation(k3, 10)
    val e = decodeEdge(rows(edges).head)
    val ids = (1 to 10).map(i => StableRef.parse(evidenceId(i)).toOption.get)
    assertEquals(
      e.edgeId,
      GraphEdgeIdV2.of(
        EdgeClass.AFFILIATED_WITH,
        StableRef.parse(Ids.r(4)).toOption.get,
        StableRef.parse(institution).toOption.get,
        Versions.EnrichmentPolicy,
        None
      )
    )
    assertEquals(e.evidenceCount, 10L) // full count, never truncated
    assertEquals(e.representativeLimit, 3)
    assertEquals(e.representativeEvidenceIds, ids.take(3).toVector)
    assertEquals(Right(e.evidenceSetDigest), GraphEdgeV2.evidenceSetDigest(ids))
    assertEquals(e.evidenceRef, "graph-edge-evidence:" + e.edgeId.value)
    val ev = rows(evidence).map(_.getAs[String]("evidenceId")).sorted
    assertEquals(ev, ids.map(_.value).toVector) // every evidence ID is in the side table
    assertEquals(GraphEdgeV2.checkAgainstEvidence(e, ids), Vector.empty)
    Seq(Tables.AffiliatedWithT -> edges, Tables.AffiliatedWithEvidenceT -> evidence).foreach {
      (t, df) => assertEquals(Validation.check(df, t).rejected, 0L, t.name)
    }
    assert(
      Invariants
        .edgeEvidence(k3, edges, "affiliated_with", evidence, "affiliated_with_evidence")
        .forall(_.isEmpty)
    )
    // growth keeps the ID, increments the count and changes the digest
    val (grown, _) = affiliation(k3, 11)
    val g = decodeEdge(rows(grown).head)
    assertEquals(g.edgeId, e.edgeId)
    assertEquals(g.evidenceCount, 11L)
    assertNotEquals(g.evidenceSetDigest, e.evidenceSetDigest)
    // default K = 8
    assertEquals(decodeEdge(rows(affiliation(ctx, 10)._1).head).representativeEvidenceIds.size, 8)
  }

  test("graph-edge-v2 invariants: each corruption yields its own cause with its scope") {
    val (edges, evidence) = affiliation(ctx, 5)
    val edgeId = rows(edges).head.getAs[String]("edgeId")
    def check(e: DataFrame, ev: DataFrame) =
      Invariants
        .edgeEvidence(ctx, e, "affiliated_with", ev, "affiliated_with_evidence")
        .flatMap(rows)
        .map(r =>
          (
            r.getAs[String]("cause"),
            r.getAs[String]("scope"),
            r.getAs[String]("subjectId"),
            r.getAs[Long]("count")
          )
        )
        .toSet
    assertEquals(
      check(edges.withColumn("evidenceCount", lit(99L)), evidence),
      Set(("invariants.edge-evidence-count", "affiliated_with", edgeId, 1L))
    )
    assertEquals(
      check(
        edges.withColumn("representativeEvidenceIds", array(lit(evidenceId(5)))),
        evidence
      ),
      Set(("invariants.edge-evidence-representatives", "affiliated_with", edgeId, 1L))
    )
    assertEquals(
      check(edges.withColumn("evidenceSetDigest", lit("sha256:" + "0" * 64)), evidence),
      Set(("invariants.edge-evidence-digest", "affiliated_with", edgeId, 1L))
    )
    val wrongType = evidence
      .where(col("evidenceId") === evidenceId(1))
      .withColumn("edgeType", lit("HAS_TOPIC"))
      .unionByName(evidence.where(col("evidenceId") =!= evidenceId(1)))
    assertEquals(
      check(edges, wrongType),
      Set(("invariants.edge-evidence-scope", "affiliated_with_evidence", edgeId, 1L))
    )
    assertEquals(
      check(edges, evidence.unionByName(evidence.where(col("evidenceId") === evidenceId(2)))),
      Set(("invariants.edge-evidence-scope", "affiliated_with_evidence", edgeId, 1L))
    )
    // an edge without evidence: count (0 != 5), representatives and digest all fail
    assertEquals(
      check(edges, evidence.limit(0)).map(_._1),
      Set(
        "invariants.edge-evidence-count",
        "invariants.edge-evidence-representatives",
        "invariants.edge-evidence-digest"
      )
    )
    // dangling evidence -> edge references are covered by the reference invariant
    assert(
      Invariants.References.contains(
        ("affiliated_with_evidence", "edgeId", "affiliated_with", "edgeId")
      )
    )
  }

  test(
    "graph-edge-v2 (HA7): hub edge in one input partition; representatives equal brute force " +
      "for 1, 3 and 16 shuffle partitions; count and digest unchanged; K outside 1..32 reported"
  ) {
    val n = 3000
    val schema = StructType(Seq("fromId", "toId", "evidenceId").map(StructField(_, StringType)))
    // one hub edge with n evidence IDs (each twice) and a small edge; the input is partitioned by
    // the edge key, so every hub row sits in ONE input partition (the skew of review r5 finding 6)
    val hubIds = (1 to n).map(evidenceId)
    val rowsIn = hubIds.flatMap(e => Seq.fill(2)(Row(Ids.r(4), institution, e))) ++
      Seq(Row(Ids.r(5), institution, evidenceId(9)), Row(Ids.r(5), institution, evidenceId(2)))
    val input = SparkSchemas
      .rowsToFrame(spark, scala.util.Random(3).shuffle(rowsIn), schema)
      .repartition(4, col("fromId"))
    val hubPartitions = input
      .where(col("fromId") === Ids.r(4))
      .select(spark_partition_id())
      .distinct()
      .count()
    assertEquals(hubPartitions, 1L, "precondition: the hub edge is in one input partition")
    val ordered = hubIds.sorted(using CodePointOrder.ordering).toVector
    val expectedDigest = GraphEdgeV2.evidenceSetDigest(
      hubIds.map(e => StableRef.parse(e).toOption.get)
    )
    def edgesFor(c: AnalysisContext) = Enrichment.edgesV2(
      c,
      input,
      EdgeClass.AFFILIATED_WITH,
      Versions.EnrichmentPolicy,
      map(lit("assertionBasis"), lit("ORCID_EMPLOYMENT_RECORD")),
      concat(lit("orcid-employment:"), col("fromId"), lit("|"), col("toId")),
      Tables.AffiliatedWithT,
      Tables.AffiliatedWithEvidenceT
    )
    Seq("1", "3", "16").foreach { p =>
      spark.conf.set("spark.sql.shuffle.partitions", p)
      try
        Seq(1, 8, 32).foreach { k =>
          val c = Params.ctx(Params.params().copy(edgeEvidenceRepresentativeLimit = Some(k)))
          val (edges, evidence) = edgesFor(c)
          val byFrom = rows(edges).map(r => r.getAs[String]("fromId") -> decodeEdge(r)).toMap
          val hub = byFrom(Ids.r(4))
          assertEquals(hub.representativeEvidenceIds.map(_.value), ordered.take(k), s"p=$p k=$k")
          assertEquals(hub.evidenceCount, n.toLong, s"p=$p k=$k")
          assertEquals(Right(hub.evidenceSetDigest), expectedDigest, s"p=$p k=$k")
          assertEquals(
            byFrom(Ids.r(5)).representativeEvidenceIds.map(_.value),
            Vector(evidenceId(2), evidenceId(9)).take(k),
            s"p=$p k=$k"
          )
          assertEquals(evidence.count(), n + 2L, s"p=$p k=$k") // every distinct evidence ID
          assert(
            Invariants
              .edgeEvidence(c, edges, "affiliated_with", evidence, "affiliated_with_evidence")
              .forall(_.isEmpty),
            s"p=$p k=$k"
          )
        }
      finally spark.conf.set("spark.sql.shuffle.partitions", "2")
    }
    // the invariant: a K outside 1..32 cannot be verified with 32 values and is reported, even
    // when the representatives are the true K smallest (33 and 40), as is a K of 0
    val c8 = Params.ctx(Params.params().copy(edgeEvidenceRepresentativeLimit = Some(8)))
    val (edges, evidence) = edgesFor(c8)
    val hubEdgeId = rows(edges.where(col("fromId") === Ids.r(4))).head.getAs[String]("edgeId")
    Seq(33, 40, 0).foreach { k =>
      val corrupted = edges
        .withColumn(
          "representativeLimit",
          when(col("edgeId") === hubEdgeId, lit(k)).otherwise(col("representativeLimit"))
        )
        .withColumn(
          "representativeEvidenceIds",
          when(
            col("edgeId") === hubEdgeId,
            array(ordered.take(k).map(lit(_))*).cast(ArrayType(StringType))
          ).otherwise(col("representativeEvidenceIds"))
        )
      val found = Invariants
        .edgeEvidence(c8, corrupted, "affiliated_with", evidence, "affiliated_with_evidence")
        .flatMap(rows)
        .map(r => (r.getAs[String]("cause"), r.getAs[String]("subjectId"), r.getAs[Long]("count")))
        .toSet
      assertEquals(
        found,
        Set(("invariants.edge-evidence-representatives", hubEdgeId, 1L)),
        s"K=$k"
      )
    }
  }

  // ---------------------------------------------------------------- checksums

  private def write(dir: Path, name: String, text: String): Path =
    val p = dir.resolve(name)
    Files.createDirectories(p.getParent)
    Files.writeString(p, text, UTF_8)
    p

  private def listed(root: Path): Vector[ListedFile] =
    val r = org.apache.hadoop.fs.Path(root.toString)
    val fs = r.getFileSystem(spark.sparkContext.hadoopConfiguration)
    Checksums.list(fs, r, _ => true, ListingBudget.forRun()).map { (p, size, mtime) =>
      ListedFile(fs.makeQualified(p).toString, Checksums.relative(fs, r, p), "t", "", size, mtime)
    }

  test("checksums: executor read-back SHA-256 equals the bytes; newlines; file-checksum lines") {
    val root = TestSpark.newDir("cks-")
    val texts = Map("t/a.bin" -> "line1\nline2\n", "t/b.bin" -> "", "t/c.bin" -> ("x" * 3000000))
    texts.foreach((n, t) => write(root, n, t))
    write(root, "t/_SUCCESS", "")
    val files = listed(root)
    assertEquals(files.map(_.rel).sorted, texts.keys.toVector.sorted) // hidden files skipped
    val hashed = Checksums.hash(spark, ctx, Checksums.toHashFrame(spark, files), 3L, true, "p")
    Checksums.failOnErrors(hashed, "test")
    val got = rows(hashed).map(r => r.getAs[String]("rel") -> r).toMap
    texts.foreach { (n, t) =>
      val r = got(n)
      assertEquals(r.getAs[String]("sha256"), sha(t.getBytes(UTF_8)), n)
      assertEquals(r.getAs[Long]("size"), t.getBytes(UTF_8).length.toLong, n)
      assertEquals(r.getAs[Long]("newlines"), t.count(_ == '\n').toLong, n)
      val fc =
        Wire.decode[FileChecksum](r.getAs[String]("line")).fold(e => fail(e.toString), identity)
      assertEquals(
        (fc.path, fc.sha256, fc.computedBy),
        (n, sha(t.getBytes(UTF_8)), ChecksumComputation.EXECUTOR_STREAM)
      )
    }
    val s =
      Checksums.summaries(hashed.select("table", "partValue", "rowCount", "entryHash"), "test")
    val expected = FileSetSha256.of(
      texts.toVector.map((n, t) =>
        FileSetSha256.Entry(n, t.getBytes(UTF_8).length.toLong, sha(t.getBytes(UTF_8)))
      )
    )
    assertEquals(Right(s(Checksums.tableKey("t")).fileSetDigest), expected)
    assertEquals(s(Checksums.partitionKey("t", "")).files, 3L)
  }

  test("checksums: a file changed after listing fails closed; the configuration is not shown") {
    val root = TestSpark.newDir("cks-change-")
    val p = write(root, "t/a.bin", "before")
    val files = listed(root)
    Files.writeString(p, "after, longer", UTF_8)
    val hashed = Checksums.hash(spark, ctx, Checksums.toHashFrame(spark, files), 1L, false, "p")
    val e = intercept[IllegalStateException](Checksums.failOnErrors(hashed, "changed"))
    assert(e.getMessage.contains("listed"), e.getMessage)
    // HadoopConf survives Java serialization and never prints its content
    val conf = new org.apache.hadoop.conf.Configuration(false)
    conf.set("scholarchain.test.key", "value-1")
    val bytes = ByteArrayOutputStream()
    val out = ObjectOutputStream(bytes)
    out.writeObject(HadoopConf(conf))
    out.close()
    val back = ObjectInputStream(ByteArrayInputStream(bytes.toByteArray)).readObject()
    assertEquals(back.asInstanceOf[HadoopConf].value.get("scholarchain.test.key"), "value-1")
    assert(!back.toString.contains("value-1"))
  }

  test(
    "checksums: the read-back cross-check reads exactly the listed side files; listing, file and " +
      "summary mismatches fail closed"
  ) {
    val runRoot = TestSpark.newDir("cks-side-")
    val dir = runRoot.resolve("_checksums")
    val prov = Checksums.provenance(Ids.RunId, Ids.Inputs)
    val entries =
      Vector(("t/part-0.parquet", 10L, "a" * 64, 4L), ("t/part-1.parquet", 3L, "b" * 64, 1L))
    val lines = entries.map { (p, size, h, n) =>
      Wire
        .encode(
          FileChecksum(
            p,
            "t",
            Vector(),
            n,
            size,
            h,
            FileChecksumAlgorithm.SHA256_FILE_BYTES,
            ChecksumComputation.EXECUTOR_STREAM,
            None,
            prov
          )
        )
        .toOption
        .get
    }
    // the writer's own name (no extension is required or interpreted), plus Hadoop metadata files
    val sideName = "part-00000-0b1c2d3e-0000-4000-8000-000000000000-c000.txt"
    val sideText = lines.mkString("", "\n", "\n")
    val sideFile = write(dir, sideName, sideText)
    write(dir, "_SUCCESS", "")
    write(dir, ".keep", "hidden")
    val ref = ChecksumFileRef(
      s"_checksums/$sideName",
      sideText.getBytes(UTF_8).length.toLong,
      sha(sideText.getBytes(UTF_8)),
      ChecksumComputation.EXECUTOR_STREAM,
      2L
    )
    val digest = FileSetSha256
      .of(entries.map((p, s, h, _) => FileSetSha256.Entry(p, s, h)))
      .toOption
      .get
    def table(d: String, rowsInPartition: Long) = ExportTableV2(
      "t",
      "stage-count-v1",
      OutputKind.ANALYTICAL_PARQUET,
      "parquet",
      Vector(),
      Vector(),
      false,
      Vector(),
      Vector(ExportPartitionV2(Vector(), rowsInPartition, 2L, d)),
      5L,
      2L,
      d,
      "logical-content-v2",
      "sha256:" + "0" * 64,
      None,
      Vector()
    )
    val written = Map(
      Checksums.tableKey("t") -> Checksums.Summary(2L, 5L, digest),
      Checksums.partitionKey("t", "") -> Checksums.Summary(2L, 5L, digest)
    )
    def manifest(t: ExportTableV2, refs: Vector[ChecksumFileRef]) = ExportManifestV2(
      runId = ctx.runIdValue,
      scratchCandidate = true,
      dataScope = DataScope.SYNTHETIC_FIXTURE,
      layout = Export.Layout,
      windows = Vector(),
      tables = Vector(t),
      checksumFiles = refs,
      checksumEntryCount = 2L,
      conventions = Export.Conventions,
      provenance = Prov.record(ctx, Steps.Export, None)
    )
    def check(t: ExportTableV2, refs: Vector[ChecksumFileRef] = Vector(ref)): Unit =
      Export.crossCheck(
        spark,
        ctx,
        runRoot.toString,
        manifest(t, refs),
        written,
        ListingBudget.forRun()
      )
    def fails(t: ExportTableV2, refs: Vector[ChecksumFileRef] = Vector(ref)): String =
      intercept[IllegalStateException](check(t, refs)).getMessage
    check(table(digest, 5L))
    // summaries differ from the manifest
    fails(table(digest, 6L))
    val other = FileSetSha256.of(Vector(FileSetSha256.Entry("t/x", 1L, "c" * 64))).toOption.get
    fails(table(other, 5L))
    // a listed file whose recorded SHA-256 / entry count differs from the bytes read back
    val m1 = fails(table(digest, 5L), Vector(ref.copy(sha256 = "f" * 64)))
    assert(m1.contains("sha256"), m1)
    val m2 = fails(table(digest, 5L), Vector(ref.copy(entryCount = 3L)))
    assert(m2.contains("entryCount"), m2)
    // a listed file that is absent
    val absent = ref.copy(path = "_checksums/part-00001-missing-c000.txt")
    val m3 = fails(table(digest, 5L), Vector(ref, absent))
    assert(m3.contains("is not present"), m3)
    // a present file that is not listed (e.g. a renamed copy): the listing check fails, even
    // though the listed file alone is correct; nothing outside the listed paths is read
    val copy = write(dir, sideName.stripSuffix(".txt") + ".jsonl", sideText)
    val m4 = fails(table(digest, 5L))
    assert(m4.contains("is not listed"), m4)
    Files.delete(copy)
    check(table(digest, 5L))
    // a changed listed file fails the per-file check
    Files.writeString(sideFile, sideText + "\n", UTF_8)
    fails(table(digest, 5L))
  }

  test("checksums (HA7): side files keep the writer's names; bad names fail closed") {
    val runRoot = TestSpark.newDir("cks-names-")
    val dir = runRoot.resolve("_checksums")
    val rowsIn = (0 until 5).map(i => Row(s"line-$i"))
    val df = SparkSchemas.rowsToFrame(
      spark,
      rowsIn,
      StructType(Seq(StructField("line", StringType)))
    )
    val budget = ListingBudget.forRun()
    val produced =
      Checksums.writeSideDataset(df, dir.toString, runRoot.toString, 5L, budget)
    assertEquals(produced.size, 1)
    val rel = produced.head.rel
    assert(
      rel.matches("""_checksums/part-\d{5}-[0-9a-f-]{36}-c\d{3}\.txt"""),
      s"the Spark text writer's own name is kept: $rel"
    )
    assertEquals(ExportManifestV2.checksumFileNameError(rel), None)
    // the directory holds only the writer's file(s) plus hidden/metadata entries; no renamed copy
    val visible = Files
      .list(dir)
      .toArray
      .toVector
      .map(_.asInstanceOf[Path].getFileName.toString)
      .filterNot(n => n.startsWith(".") || n.startsWith("_"))
    assertEquals(visible.map("_checksums/" + _), Vector(rel))
    assert(!visible.exists(_.endsWith(".jsonl")), visible)
    assertEquals(Files.readAllLines(runRoot.resolve(rel), UTF_8).size, 5)
    assert(budget.retained >= 1L, budget.retained.toString)
    // enumeration of a directory with an inadmissible name or a nested file fails closed
    val fs = org.apache.hadoop.fs
      .Path(runRoot.toString)
      .getFileSystem(spark.sparkContext.hadoopConfiguration)
    def enumerate(): Vector[ListedFile] = Checksums.sideFiles(
      fs,
      org.apache.hadoop.fs.Path(dir.toString),
      org.apache.hadoop.fs.Path(runRoot.toString),
      ListingBudget.forRun()
    )
    assertEquals(enumerate().map(_.rel), Vector(rel))
    val bad = write(dir, "bad name.txt", "x\n")
    val e1 = intercept[IllegalStateException](enumerate())
    assert(e1.getMessage.contains("bad name.txt"), e1.getMessage)
    Files.delete(bad)
    val nested = write(dir, "sub/part-00000.txt", "x\n")
    val e2 = intercept[IllegalStateException](enumerate())
    assert(e2.getMessage.contains("sub/part-00000.txt"), e2.getMessage)
    Files.delete(nested)
    // hidden or metadata entries (first segment starts with '.' or '_') are skipped, as in core
    write(dir, "_temporary/0/part-00000.txt", "x\n")
    assertEquals(enumerate().map(_.rel), Vector(rel))
  }

  // ---------------------------------------------------------------- rows-per-file layout

  private def layoutFrame: DataFrame =
    val a = Params.AllKnown.windowKey.value
    val b = Params.Y2020.windowKey.value
    SparkSchemas.rowsToFrame(
      spark,
      (0 until 25).map(i => Row(a, s"id$i")) ++ (0 until 7).map(i => Row(b, s"id$i")),
      StructType(Seq(StructField("windowKey", StringType), StructField("rid", StringType)))
    )

  /** (window, sorted ids) per written file. */
  private def files(dir: String): Vector[(String, Vector[String])] =
    rows(
      spark.read
        .parquet(dir)
        .groupBy(col("_metadata.file_path").as("f"))
        .agg(first(col("windowKey")).as("w"), sort_array(collect_list(col("rid"))).as("ids"))
    ).map(r => (r.getAs[String]("w"), r.getSeq[String](2).toVector))

  test("rows-per-file: at most R rows per file, ceil(rows/R) or more files, deterministic") {
    val d1 = TestSpark.newDir("rpf-").resolve("t").toString
    val d2 = TestSpark.newDir("rpf-").resolve("t").toString
    Export.write(layoutFrame, Tables.MetricsT, d1, Some(4L))
    Export.write(layoutFrame.orderBy(col("rid").desc), Tables.MetricsT, d2, Some(4L))
    val f1 = files(d1)
    assert(f1.forall(_._2.size <= 4), f1)
    assertEquals(f1.map(_._2.size).sum, 32)
    val perWindow = f1.groupMapReduce(_._1)(_ => 1)(_ + _)
    assert(perWindow(Params.AllKnown.windowKey.value) >= 7, perWindow)
    assert(perWindow(Params.Y2020.windowKey.value) >= 2, perWindow)
    // file contents depend only on the rows (another input order gives the same files)
    assertEquals(f1.toSet, files(d2).toSet)
    // R >= rows of every window: one file per window (today's case)
    val one = TestSpark.newDir("rpf-").resolve("t").toString
    Export.write(layoutFrame, Tables.MetricsT, one, Some(100L))
    assertEquals(
      files(one).map(_._1).sorted,
      Vector(Params.AllKnown, Params.Y2020).map(_.windowKey.value).sorted
    )
    // unwindowed table: ceil(10 / 3) = 4 or more files of at most 3 rows
    val un = TestSpark.newDir("rpf-").resolve("t").toString
    Export.write(layoutFrame.limit(10), Tables.StageCountT, un, Some(3L))
    val fu = files(un)
    assert(fu.size >= 4 && fu.forall(_._2.size <= 3), fu)
    assertEquals(fu.map(_._2.size).sum, 10)
  }

  // ---------------------------------------------------------------- metrics

  test("metrics: the module-local listener records stages, collects and facts of one run") {
    val r = RunMetrics.start(spark.sparkContext)
    assert(RunMetrics.active)
    spark.range(0, 1000).repartition(3).selectExpr("sum(id)").collect()
    RunMetrics.collected("test.site", 3L)
    RunMetrics.note("test.fact", 5L)
    RunMetrics.note("test.fact", 2L)
    val doc = r.stop()
    assert(!RunMetrics.active)
    RunMetrics.collected("after.stop", 1L) // no-op
    val stages = doc("stages").arr
    assert(stages.nonEmpty)
    assert(stages.exists(_("shuffleWriteRecords").num > 0), stages)
    assertEquals(doc("facts")("test.fact").num.toLong, 5L)
    assertEquals(
      doc("driverCollects").arr.map(c => (c("site").str, c("rows").num.toLong)).toVector,
      Vector(("test.site", 3L))
    )
    assert(r.stop() eq doc) // idempotent
  }
