package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.{col, lit, when}

import scholarchain.core.id.Hashing
import scholarchain.spark.jobs.{Canonical, Collaboration, Enrichment, Summaries, Temporal}
import scholarchain.spark.output.{Tables, Validation}

/** Jobs 9 (temporal deltas, additivity), 10 (semantic summaries) and the SYNTHETIC topic path of
  * job 1b, on fixture F1 (windows: all known years 2020-2021, 2020, 2021).
  */
class TemporalSummariesSuite extends SparkSuite:
  import F1.R

  private lazy val ctx = Params.ctx()
  private lazy val frames = F1.fixture.frames
  private lazy val canonical = Canonical.run(ctx, frames)
  private lazy val collab = Collaboration.run(ctx, canonical, 1L)
  private lazy val metrics = collab.tables(Tables.MetricsT.name)
  private val A = Params.AllKnown.windowKey.value
  private val B = Params.Y2020.windowKey.value
  private val C = Params.Y2021.windowKey.value
  private def rows(df: DataFrame): Vector[Row] = df.collect().toVector

  test("deltas: absent is None (never 0); limitations; delta only when comparable") {
    val d = Temporal.deltas(ctx, metrics, collab.completeness)
    val all = rows(d)
    assertEquals(
      all.size,
      84
    ) // (2020 -> 2021) and (all known years -> 2021): 7 researchers x 6 metrics each
    def get(e: String, l: String, r: String, m: String) = all
      .find(x =>
        x.getAs[String]("earlierWindowKey") == e && x.getAs[String]("laterWindowKey") == l &&
          x.getAs[String]("subjectId") == r && x.getAs[String]("metric") == m
      )
      .get
    def opt(x: Row, c: String) = Option(x.getAs[java.lang.Double](c)).map(_.doubleValue)
    val p1 = get(B, C, R(1), "PUBLICATION_COUNT")
    assertEquals(
      (opt(p1, "earlierValue"), opt(p1, "laterValue"), opt(p1, "delta")),
      (Some(2.0), Some(2.0), Some(0.0))
    )
    assertEquals(p1.getAs[Boolean]("comparable"), true)
    val absent = get(B, C, R(7), "PUBLICATION_COUNT")
    assertEquals(
      (opt(absent, "earlierValue"), opt(absent, "laterValue"), opt(absent, "delta")),
      (Some(2.0), None, None)
    )
    val graph = get(B, C, R(1), "DISTINCT_COAUTHOR_COUNT")
    assertEquals(graph.getAs[Boolean]("comparable"), false) // 2021 is INCOMPLETE_EXPANSION_CAP
    assertEquals(
      graph.getSeq[String](graph.fieldIndex("limitations")).toVector,
      Vector("INCOMPLETE_GRAPH")
    )
    assertEquals(opt(graph, "delta"), None)
    val overlap = get(A, C, R(1), "PUBLICATION_COUNT")
    assertEquals(
      overlap.getSeq[String](overlap.fieldIndex("limitations")).toSet,
      Set("DIFFERENT_WIDTH", "OVERLAPPING_WINDOWS")
    )
    assertEquals(overlap.getAs[String]("dataScope"), "SYNTHETIC_FIXTURE")
    val check = Validation.check(d, Tables.TemporalDeltaT)
    assertEquals(check.rejected, 0L, check.rejectSamples)
  }

  test("additivity is asserted only for a partition; it holds on F1 and a mismatch is reported") {
    val (v, c) = Temporal.additivity(ctx, metrics, collab.coverage)
    assertEquals(v, Vector.empty)
    assertEquals(c.toMap, Map("additivityPartitionChecked" -> 1L, "additivityMismatches" -> 0L))
    val broken = metrics.withColumn(
      "publicationCount",
      when(col("windowKey") === B && col("researcherId") === R(1), lit(5L))
        .otherwise(col("publicationCount"))
    )
    val (v2, _) = Temporal.additivity(ctx, broken, collab.coverage)
    assertEquals(
      v2.map(x => (x.code.toString, x.cause.token, x.count)),
      Vector(("WINDOW_POPULATION_MISMATCH", "temporal.publication-count-additivity", 1L))
    )
    val noPartition = Params.ctx(Params.params(windows = Vector(Params.AllKnown, Params.Y2020)))
    assertEquals(
      Temporal.additivity(noPartition, metrics, collab.coverage)._2.toMap,
      Map("additivityPartitionChecked" -> 0L)
    )
  }

  test("summaries: text only from computed rows, versioned template, sorted factIds, scope flag") {
    val s =
      Summaries.run(ctx, metrics, canonical.researchers, canonical.tables(Tables.WorkNodeT.name))
    val all = rows(s)
    assertEquals(all.size, 16 + 7) // one per metric row, one per work
    val r1 =
      all.find(x => x.getAs[String]("subjectId") == R(1) && x.getAs[String]("windowKey") == A).get
    val text = r1.getAs[String]("text")
    assert(text.contains("Publications in the window: 4."), text)
    assert(
      text.contains(
        "coauthor occurrences: 9 (8 with resolved researchers, 1 from unresolved author mentions"
      ),
      text
    )
    assert(
      text.contains("Average observed coauthors per publication: 2.2500 (resolved only: 2.0000)"),
      text
    )
    assert(text.contains("Largest observed team: 4 coauthors (1 publications)"), text)
    assert(text.contains("Distinct resolved coauthors: 3; weighted degree: 4."), text)
    assert(text.contains("Graph completeness: INCOMPLETE_EXPANSION_CAP"), text)
    assert(text.contains("data scope SYNTHETIC_FIXTURE"), text)
    assertEquals(r1.getAs[String]("textHash"), Hashing.textHash(text))
    assertEquals(r1.getAs[String]("templateVersion"), "researcher-profile-v1")
    assertEquals(r1.getAs[String]("dataScope"), "SYNTHETIC_FIXTURE")
    assertEquals(
      r1.getSeq[String](r1.fieldIndex("factIds")).toVector,
      Vector(s"collab-metrics:${R(1)}|$A", R(1), A).sorted
    )
    val w1 = all.find(_.getAs[String]("subjectId") == Ids.work(1)).get
    assert(
      w1.getAs[String]("text")
        .contains(
          "Observed team: 3 (2 resolved researchers, 1 unresolved author mentions; 4 source author mentions)"
        )
    )
    val check = Validation.check(s, Tables.SemanticSummaryT)
    assertEquals(check.rejected, 0L, check.rejectSamples)
  }

  test(
    "SYNTHETIC topic fixtures: topic nodes, HAS_TOPIC edges and support; non-canonical work dropped"
  ) {
    val fx = F1.fixture.copy(topics =
      Vector(
        (Ids.work(1), "T10", "Graphs"),
        (Ids.work(2), "T10", "Graphs"),
        (Ids.work(2), "T20", "Ranking"),
        ("dblp:conf/test/W99", "T30", "Absent")
      )
    )
    val f = fx.frames
    val e = Enrichment.run(ctx, f, Canonical.run(ctx, f))
    val topics = rows(e.tables(Tables.TopicT.name))
      .map(x => x.getAs[String]("topicId") -> x.getAs[String]("name"))
      .toMap
    assertEquals(topics, Map("topic:openalex:T10" -> "Graphs", "topic:openalex:T20" -> "Ranking"))
    val support =
      rows(e.topicSupport).map(x => x.getAs[String]("topicRef") -> x.getAs[Long]("works")).toMap
    assertEquals(support, Map("topic:openalex:T10" -> 2L, "topic:openalex:T20" -> 1L))
    val has = rows(e.tables(Tables.HasTopicT.name))
      .map(x => (x.getAs[String]("fromId"), x.getAs[String]("toId")))
      .toSet
    assertEquals(
      has,
      Set(
        (Ids.work(1), "topic:openalex:T10"),
        (Ids.work(2), "topic:openalex:T10"),
        (Ids.work(2), "topic:openalex:T20")
      )
    )
    assertEquals(e.counters.toMap.apply("topicAssignments"), 4L)
    assertEquals(e.counters.toMap.apply("topicAssignmentsOnCanonicalWorks"), 3L)
    Seq(Tables.TopicT, Tables.HasTopicT, Tables.HasTopicEvidenceT).foreach(t =>
      assertEquals(Validation.check(e.tables(t.name), t).rejected, 0L, t.name)
    )
    // graph-edge-v2: one evidence row per (edge, assignment source record)
    assertEquals(rows(e.tables(Tables.HasTopicEvidenceT.name)).size, 3)
  }
