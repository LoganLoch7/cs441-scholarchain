package scholarchain.spark

import scala.jdk.CollectionConverters.*

import org.apache.spark.sql.Row
import org.apache.spark.sql.functions.lit

import scholarchain.core.enums.*
import scholarchain.core.id.*
import scholarchain.core.json.ScholarJson
import scholarchain.core.model.*
import scholarchain.spark.io.InputFrames
import scholarchain.spark.jobs.{AffiliationFn, Canonical, Enrichment, Upstream}
import scholarchain.spark.output.{Tables, Validation}
import scholarchain.spark.schema.SparkSchemas

/** c13 (HA35): raw affiliation strings that fail the core `rawAffiliation` rule are excluded from
  * authorship-affiliation-v1 construction with explicit diagnostic counters instead of aborting the
  * run ("build: rawAffiliation: must be 1..2048 printable characters"). Fixture U2 (expected values
  * derived by hand in its doc).
  */
class RawAffiliationExclusionSuite extends SparkSuite:
  private lazy val ctx = Params.ctx(Params.params(cap = 10), pairs = Vector((F1.R(4), F1.R(7))))
  private lazy val plain = U1.fixture.frames
  private lazy val withU1 = plain.copy(upstream = Some(U1.frames()))
  private lazy val withU2 = plain.copy(upstream = Some(U1.frames(works = U2.sourceWorks)))

  private def counter(cs: Vector[(String, Long)], name: String): Long =
    cs.find(_._1 == name).getOrElse(fail(s"counter $name missing: ${cs.map(_._1)}"))._2

  private def affiliations(in: InputFrames) =
    val c = Canonical.run(ctx, in)
    val e = Enrichment.run(ctx, in, c)
    Upstream.affiliations(ctx, in, in.upstream.get, e.tables(Tables.InstitutionT.name))

  private val NewCounters: Vector[String] =
    Vector(
      RawAffiliationExclusion.ExcludedStringsCounter,
      Upstream.AuthorshipsWithExcludedRawStringsCounter
    ) ++ RawAffiliationExclusion.values.toVector.map(_.counter)

  test("counter names: distinct, valid StageCount names, new outcome and every reason reported") {
    assertEquals(
      NewCounters,
      Vector(
        "authorshipAffiliationRawStringsExcluded",
        "authorshipAffiliationAuthorshipsWithExcludedRawStrings",
        "authorshipAffiliationRawStringsExcludedBlank",
        "authorshipAffiliationRawStringsExcludedTooLong",
        "authorshipAffiliationRawStringsExcludedControlCharacter",
        "authorshipAffiliationRawStringsExcludedUnclassified"
      )
    )
    val cs = affiliations(withU1).counters
    val names = cs.map(_._1)
    assertEquals(names.distinct, names)
    assert(names.forall(_.matches("[a-z][A-Za-z0-9]{0,63}")), names)
    (NewCounters :+ AffiliationOutcome.ONLY_INVALID_RAW_STRINGS.counter).foreach(n =>
      assert(names.contains(n), n)
    )
    AffiliationOutcome.values.foreach(o => assert(names.contains(o.counter), o.counter))
  }

  test(
    "U1 (no invalid raw strings): the existing rows and counters are unchanged; every new counter " +
      "and ONLY_INVALID_RAW_STRINGS are 0"
  ) {
    val cs = affiliations(withU1).counters
    NewCounters.foreach(n => assertEquals(counter(cs, n), 0L, n))
    assertEquals(counter(cs, AffiliationOutcome.ONLY_INVALID_RAW_STRINGS.counter), 0L)
    assertEquals(counter(cs, "authorshipAffiliationRows"), 5L)
    assertEquals(counter(cs, "authorshipAffiliationAuthorships"), 9L)
  }

  test(
    "U2: invalid raw strings are excluded and counted per reason; valid strings keep their " +
      "original index and exact text; researcher fields kept; nothing aborts"
  ) {
    val res = affiliations(withU2) // before c13: IllegalStateException (build: rawAffiliation)
    val rows = res.table.collect().toVector
    def byPos(p: Int) = rows.filter(_.getAs[Int]("position") == p)
    val m1 = U1.memberships.head
    // #1 mixed: rows for indices 1, 5, 8 only, text exactly as given (2048 chars is valid)
    assertEquals(
      byPos(1)
        .map(r =>
          (
            r.getAs[String]("targetStatus"),
            r.getAs[Int]("rawAffiliationIndex"),
            r.getAs[String]("rawAffiliation")
          )
        )
        .sortBy(_._2),
      Vector(
        ("UNMATCHED_RAW_STRING_ONLY", 1, "Valid A"),
        ("UNMATCHED_RAW_STRING_ONLY", 5, U2.Long2048),
        ("UNMATCHED_RAW_STRING_ONLY", 8, "Valid B")
      )
    )
    assertEquals(U2.Long2048.length, AuthorshipAffiliation.MaxRawAffiliationLength)
    byPos(1).foreach { r =>
      assertEquals(r.getAs[String]("researcherId"), F1.R(1))
      assertEquals(r.getAs[String]("membershipId"), m1.membershipId.value)
      assertEquals(
        r.getAs[String]("researcherIdentityStatus"),
        m1.researcherIdentityStatus.toString
      )
      assertEquals(r.getAs[String]("sourceWorkId"), U1.W1.value)
      assertEquals(r.getAs[String]("sourceAuthorRef"), U1.author(U1.W1, 1))
      assertEquals(r.getAs[String]("workId"), Ids.work(1))
      assertEquals(r.getAs[String]("institutionId"), null)
    }
    // #2 identifier target: one row, raw strings (invalid ones included) not candidates
    assertEquals(
      byPos(2).map(r => (r.getAs[String]("targetStatus"), r.getAs[String]("rawAffiliation"))),
      Vector(("MATCHED_BY_IDENTIFIER", null))
    )
    // #3 only invalid strings: no row; #5 blank only: no row
    assertEquals(byPos(3), Vector.empty)
    assertEquals(byPos(5), Vector.empty)
    assertEquals(byPos(4).map(_.getAs[String]("rawAffiliation")), Vector("Institution 1"))
    assertEquals(byPos(6).size, 1)
    // only the ACCEPTED-cluster link produced rows
    assertEquals(rows.map(_.getAs[String]("sourceWorkId")).toSet, Set(U1.W1.value))
    // core oracle: targetsFor / build over the linked ACCEPTED source work
    val link = U1.workLinks.head
    val members = U1.memberships.map(m => m.ref.value -> m).toMap
    val sw = U2.sourceWorks.head
    val rorOf = Map("I1" -> F1.Ror)
    val oracle = sw.authors.map(a => a.position -> AuthorshipAffiliation.targetsFor(a, rorOf.get))
    val expectedIds = oracle.flatMap { (p, t) =>
      val ref = SourceRefs.author(sw.sourceRecordId, p).toOption.get
      t.targets.map(x =>
        AuthorshipAffiliationId.of(link.workId, ref, x.key, Versions.EnrichmentPolicy).value ->
          members.get(ref.value).map(_.researcherId.value).orNull
      )
    }.toSet
    assertEquals(
      rows.map(r => r.getAs[String]("affiliationId") -> r.getAs[String]("researcherId")).toSet,
      expectedIds
    )
    assertEquals(
      oracle.map((p, t) => p -> t.excludedRawAffiliations.map(_.sourceIndex)),
      Vector(
        1 -> Vector(2, 3, 4, 6, 7),
        2 -> Vector(),
        3 -> Vector(1, 2, 3),
        4 -> Vector(),
        5 -> Vector(1, 2),
        6 -> Vector()
      )
    )
    // every row passes core validation (logical content)
    val check = Validation.check(
      SparkSchemas.conform(res.table, Tables.AuthorshipAffiliationT.struct),
      Tables.AuthorshipAffiliationT
    )
    assertEquals((check.rows, check.rejected), (6L, 0L), check.rejectSamples)
    // counters (U2 doc), every value exact
    val cs = res.counters
    val outcomes = Vector(
      AffiliationOutcome.MATCHED_BY_IDENTIFIER -> 2L,
      AffiliationOutcome.UNMATCHED_RAW_STRING_ONLY -> 2L,
      AffiliationOutcome.NO_AFFILIATION_DATA -> 1L,
      AffiliationOutcome.SOURCE_WORK_NOT_LINKED -> 2L,
      AffiliationOutcome.SOURCE_WORK_LINK_NOT_ACCEPTED -> 1L,
      AffiliationOutcome.ONLY_INVALID_RAW_STRINGS -> 1L
    )
    assertEquals(outcomes.map(_._1), AffiliationOutcome.values.toVector)
    outcomes.foreach((o, n) => assertEquals(counter(cs, o.counter), n, o.counter))
    assertEquals(counter(cs, "authorshipAffiliationAuthorships"), outcomes.map(_._2).sum)
    Vector(
      AffiliationOutcome.ResearcherUnresolvedRowsCounter -> 3L,
      "authorshipAffiliationRows" -> 6L,
      "authorshipAffiliationAuthorships" -> 9L,
      "authorshipAffiliationSkippedIdentifiers" -> 0L,
      "authorshipAffiliationTargetsWithoutInstitutionNode" -> 1L,
      "authorshipAffiliationOpenAlexIdsWithConflictingRor" -> 0L,
      RawAffiliationExclusion.ExcludedStringsCounter -> 10L,
      Upstream.AuthorshipsWithExcludedRawStringsCounter -> 3L,
      RawAffiliationExclusion.BLANK.counter -> 5L,
      RawAffiliationExclusion.TOO_LONG.counter -> 2L,
      RawAffiliationExclusion.CONTROL_CHARACTER.counter -> 4L,
      RawAffiliationExclusion.UNCLASSIFIED.counter -> 0L,
      "upstreamWorkLinks" -> 2L,
      "upstreamWorkLinksClusterAccepted" -> 1L,
      "upstreamSourceRefMemberships" -> 5L,
      "upstreamSourceWorks" -> 3L
    ).foreach((n, v) => assertEquals(counter(cs, n), v, n))
    // the counters equal the core oracle's exclusions
    val excluded = oracle.flatMap(_._2.excludedRawAffiliations)
    assertEquals(excluded.size.toLong, 10L)
    RawAffiliationExclusion.values.foreach(x =>
      assertEquals(
        counter(cs, x.counter),
        excluded.count(_.reasons.contains(x)).toLong,
        x.counter
      )
    )
  }

  test(
    "U2 through the pipeline: no abort, every other table unchanged versus U1, no integrity " +
      "violation, exclusion counters reported as StageCounts"
  ) {
    def digests(out: Pipeline.Output): Map[String, String] =
      out.tables.map { (name, df) =>
        val spec = Tables.byName(name)
        val c = Validation.check(SparkSchemas.conform(df, spec.struct), spec)
        assertEquals(c.rejected, 0L, s"$name: ${c.rejectSamples}")
        name -> c.logicalContentDigest
      }
    val u1 = Pipeline.run(ctx, withU1)
    val u2 = Pipeline.run(ctx, withU2)
    val (d1, d2) = (digests(u1), digests(u2))
    assertEquals(d2.keySet, d1.keySet)
    // works, researchers, decision links and every other table are unaffected by the exclusions
    assertEquals(d2 - Tables.AuthorshipAffiliationT.name, d1 - Tables.AuthorshipAffiliationT.name)
    assertEquals(u2.tables(Tables.AuthorshipAffiliationT.name).count(), 6L)
    assertEquals(u2.violations.count(), 0L)
    def unwindowed(o: Pipeline.Output) =
      o.stageCounts.filter(_.windowKey.isEmpty).map(s => s.counter -> s.value).toMap
    val (s1, s2) = (unwindowed(u1), unwindowed(u2))
    Vector(
      RawAffiliationExclusion.ExcludedStringsCounter -> (0L, 10L),
      Upstream.AuthorshipsWithExcludedRawStringsCounter -> (0L, 3L),
      RawAffiliationExclusion.BLANK.counter -> (0L, 5L),
      RawAffiliationExclusion.TOO_LONG.counter -> (0L, 2L),
      RawAffiliationExclusion.CONTROL_CHARACTER.counter -> (0L, 4L),
      RawAffiliationExclusion.UNCLASSIFIED.counter -> (0L, 0L),
      AffiliationOutcome.ONLY_INVALID_RAW_STRINGS.counter -> (0L, 1L)
    ).foreach { case (n, (a, b)) =>
      assertEquals(s1.get(n), Some(a), n)
      assertEquals(s2.get(n), Some(b), n)
    }
    // every authorship-affiliation stage count passes core validation (counter names included)
    (u1.stageCounts ++ u2.stageCounts)
      .filter(_.counter.startsWith("authorshipAffiliation"))
      .foreach(s => assertEquals(StageCount.validate(s).filter(_.rejects), Vector.empty, s.counter))
  }

  test(
    "fail closed: any other build or decode failure is still an ERROR row and aborts " +
      "authorship-affiliation-v1 (an unreadable membership line of an ACCEPTED-linked authorship)"
  ) {
    // AffiliationFn directly (rows without a schema: read by AffiliationFn.schema index)
    def at(r: Row, name: String): Any = r.get(AffiliationFn.schema.fieldIndex(name))
    def call(membershipLine: String) =
      val linkLine = U1.lines(Seq(U1.workLinks.head)).head
      val author = U2.sourceWorks.head.authors.head // #1, the mixed authorship
      AffiliationFn(ctx.runId, ctx.inputRunIds.mkString(","))
        .call(Iterator(Row(1, ScholarJson.write(author), null, linkLine, membershipLine)).asJava)
        .asScala
        .toVector
    // an unreadable membership line: ERROR row, exclusion columns zero
    val out = call("{not a membership")
    assertEquals(out.map(at(_, "kind")), Vector(AffiliationFn.Error))
    assert(at(out.head, "detail").toString.startsWith("membership line"), out.head)
    assertEquals(at(out.head, AffiliationFn.ExcludedColumn), 0)
    // the same authorship with its valid membership: one OUTCOME row with the exclusion counts
    // (total, then BLANK, TOO_LONG, CONTROL_CHARACTER, UNCLASSIFIED) and three ROW rows
    val ok = call(U1.lines(Seq(U1.memberships.head)).head)
    val outcome = ok.filter(at(_, "kind") == AffiliationFn.OutcomeKind)
    assertEquals(outcome.map(at(_, "outcome")), Vector("UNMATCHED_RAW_STRING_ONLY"))
    assertEquals(at(outcome.head, AffiliationFn.ExcludedColumn), 5)
    assertEquals(
      RawAffiliationExclusion.values.toVector.map(x =>
        at(outcome.head, AffiliationFn.reasonColumn(x))
      ),
      Vector(2, 1, 3, 0)
    )
    assertEquals(ok.count(at(_, "kind") == AffiliationFn.RowKind), 3)
    ok.filter(at(_, "kind") == AffiliationFn.RowKind)
      .foreach(r => assertEquals(at(r, AffiliationFn.ExcludedColumn), 0))
    assertEquals(ok.count(at(_, "kind") == AffiliationFn.Error), 0)
    // through Upstream.affiliations: the run aborts as before
    val u = U1.frames(works = U2.sourceWorks)
    val broken = u.copy(memberships = u.memberships.withColumn("line", lit("{not a membership")))
    val err = intercept[IllegalStateException](
      affiliations(plain.copy(upstream = Some(broken)))
    )
    assert(
      err.getMessage.contains("authorship-affiliation-v1 could not be built from verified inputs"),
      err.getMessage
    )
  }
