package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.col

import scholarchain.core.enums.{GraphCompleteness, ReconciliationStatus}
import scholarchain.core.id.WorkId
import scholarchain.core.model.{CollaborationReference, MentionDecisionLink, PairReconciliation}
import scholarchain.spark.jobs.{Canonical, Collaboration, Enrichment, Integrity, Reconciliation}
import scholarchain.spark.output.{Export, Tables, Validation}

/** Jobs 1-3 on fixture F1 (hand-checkable, FINAL D1 semantics: observed and resolved columns
  * separately, T = W never assumed). Expected values are written out below and the metrics are also
  * compared with the core oracle `CollaborationReference.compute`.
  */
class CollaborationSuite extends SparkSuite:
  import F1.{R, m}

  private lazy val ctx = Params.ctx()
  private lazy val frames = F1.fixture.frames
  private lazy val canonical = Canonical.run(ctx, frames)
  private lazy val collab =
    Collaboration.run(ctx, canonical, canonical.counters.toMap.apply("duplicateWorkLinesRemoved"))
  private val A = Params.AllKnown.windowKey.value
  private val B = Params.Y2020.windowKey.value
  private val C = Params.Y2021.windowKey.value

  private def rows(df: DataFrame): Vector[Row] = df.collect().toVector
  private def w(n: Int) = Ids.work(n)

  test("canonical works: identical duplicate line removed and counted; mention counts") {
    val c = canonical.counters.toMap
    assertEquals(c("workLines"), 8L)
    assertEquals(c("duplicateWorkLinesRemoved"), 1L)
    assertEquals(c("conflictingWorkLines"), 0L)
    assertEquals(c("canonicalWorks"), 7L)
    assertEquals(c("mentions"), 21L)
    assertEquals(c("resolvedMentions"), 18L)
    assertEquals(c("unresolvedMentions"), 3L)
    assertEquals(c("matchDecisionLinks"), 6L)
    assertEquals(c("matchDecisionLinksJoined"), 3L) // m12, m13 (each other), m23 (issued R4)
    // m11 vs a source author; m21 vs a well-formed but NOT issued ResearcherId
    assertEquals(c("matchDecisionLinksAcceptedCounterpartUnresolvedInCore"), 2L)
    assertEquals(c("matchDecisionLinksConflicting"), 1L)
    assertEquals(c("decisionsNotLinkedAcceptedOtherResearcher"), 2L) // (m11, m12) from both ends
    assertEquals(c("decisionsNotLinkedRejectedOrUnresolved"), 1L) // REJECTED naming m23
    assertEquals(c("decisionsNotLinkedInvalidCounterpart"), 0L)
    assertEquals(c("decisionsWithMalformedReference"), 0L)
  }

  test("work nodes: |R(w)|, duplicate resolved mentions, |U(w)| and teamObserved per work") {
    val ws = rows(canonical.tables(Tables.WorkNodeT.name)).map { r =>
      r.getAs[String]("workId") -> (
        r.getAs[Int]("mentionCount"),
        r.getAs[Int]("distinctResolvedResearchers"),
        r.getAs[Int]("duplicateResolvedMentions"),
        r.getAs[Int]("unresolvedMentions"),
        r.getAs[Int]("teamObserved")
      )
    }.toMap
    assertEquals(ws.size, 7)
    assertEquals(ws(w(1)), (4, 2, 1, 1, 3)) // same researcher twice + one unresolved mention
    assertEquals(ws(w(2)), (3, 3, 0, 0, 3))
    assertEquals(ws(w(3)), (2, 2, 0, 0, 2))
    assertEquals(ws(w(4)), (5, 5, 0, 0, 5))
    assertEquals(ws(w(5)), (4, 2, 0, 2, 4)) // two distinct unresolved mentions
    assertEquals(ws(w(6)), (1, 1, 0, 0, 1))
    val w3 = rows(canonical.tables(Tables.WorkNodeT.name).where(col("workId") === w(3))).head
    assert(w3.isNullAt(w3.fieldIndex("year")), "unknown year is kept as null")
    assertEquals(w3.getAs[String]("venueId"), "venue:dblp:conf/test")
  }

  test("mention resolution keeps CONFLICT identities and marks unresolved mentions") {
    val res = rows(canonical.tables(Tables.MentionResolutionT.name))
      .map(r => r.getAs[String]("mentionId") -> r)
      .toMap
    val conflict = res(m(2, 2))
    assertEquals(conflict.getAs[String]("status"), "RESOLVED")
    assertEquals(conflict.getAs[String]("researcherId"), R(3))
    assertEquals(conflict.getAs[String]("identityStatus"), "CONFLICT")
    assertEquals(conflict.getAs[Double]("identityConfidence"), 0.6)
    val unres = res(m(1, 4))
    assertEquals(unres.getAs[String]("status"), "UNRESOLVED")
    assertEquals(unres.getAs[String]("unresolvedReason"), "NOT_IN_ANY_CANONICAL_RESEARCHER")
    assert(unres.isNullAt(unres.fieldIndex("researcherId")))
    // matchDecisionCount counts JOINED links only
    // the new role never increases matchDecisionCount
    assertEquals(res(m(1, 1)).getAs[Long]("matchDecisionCount"), 0L)
    assertEquals(res(m(2, 1)).getAs[Long]("matchDecisionCount"), 0L)
    assertEquals(res(m(1, 2)).getAs[Long]("matchDecisionCount"), 1L)
    assertEquals(res(m(1, 3)).getAs[Long]("matchDecisionCount"), 1L)
    assertEquals(res(m(2, 2)).getAs[Long]("matchDecisionCount"), 0L) // CONFLICTING not counted
    assertEquals(res(m(2, 3)).getAs[Long]("matchDecisionCount"), 1L) // JOINED via R4 endpoint
    val node =
      rows(canonical.tables(Tables.ResearcherNodeT.name).where(col("researcherId") === R(3))).head
    assertEquals(node.getAs[String]("identityStatus"), "CONFLICT")
    val links = rows(canonical.tables(Tables.MentionDecisionLinkT.name))
      .map(r =>
        (
          r.getAs[String]("mentionId"),
          r.getAs[String]("researcherId"),
          r.getAs[String]("linkRole"),
          r.getAs[String]("counterpartId")
        )
      )
      .toSet
    assertEquals(
      links,
      Set(
        (m(2, 2), R(3), "CONFLICTING", "source-author:openalex:W2#2"),
        (m(1, 1), R(1), "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE", "source-author:openalex:W1#1"),
        (m(2, 1), R(1), "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE", Ids.r(98)),
        (m(1, 2), R(2), "JOINED", m(1, 3)),
        (m(1, 3), R(2), "JOINED", m(1, 2)),
        (m(2, 3), R(4), "JOINED", R(4))
      )
    )
    val r2w1 = rows(canonical.tables(Tables.AuthoredEdgeT.name))
      .find(r => r.getAs[String]("fromId") == R(2) && r.getAs[String]("workId") == w(1))
      .get
    assertEquals(r2w1.getAs[Long]("matchDecisionCount"), 2L)
    val unresolvedNodes =
      rows(canonical.tables(Tables.AuthorMentionNodeT.name)).map(_.getAs[String]("mentionId")).toSet
    assertEquals(unresolvedNodes, Set(m(1, 4), m(5, 2), m(5, 3)))
  }

  test("AUTHORED edges: one per (author node, work); same-researcher mentions collapse") {
    val es = rows(canonical.tables(Tables.AuthoredEdgeT.name))
    assertEquals(es.size, 20)
    val r2w1 =
      es.find(r => r.getAs[String]("fromId") == R(2) && r.getAs[String]("workId") == w(1)).get
    assertEquals(r2w1.getAs[Int]("mentionCount"), 2)
    assertEquals(r2w1.getAs[String]("primaryMentionId"), m(1, 2))
    val unresolved = es.filter(_.getAs[String]("resolution") == "UNRESOLVED")
    assertEquals(unresolved.map(_.getAs[String]("fromId")).toSet, Set(m(1, 4), m(5, 2), m(5, 3)))
  }

  test("every canonical and enrichment table passes core validation (0 rejected rows)") {
    canonical.tables.foreach { (name, df) =>
      val check = Validation.check(df, Tables.byName(name))
      assertEquals(check.rejected, 0L, s"$name: ${check.rejectSamples}")
    }
  }

  test("window definitions: unknown-year works excluded and counted; populations add up") {
    val d = collab.windowDefinitions.map(x => x.window.windowKey.value -> x).toMap
    assertEquals(
      (d(A).canonicalWorks, d(A).worksInWindow, d(A).excludedUnknownYear, d(A).worksOutsideWindow),
      (7L, 6L, 1L, 0L)
    )
    assertEquals((d(B).worksInWindow, d(B).worksOutsideWindow), (4L, 2L))
    assertEquals((d(C).worksInWindow, d(C).worksOutsideWindow), (2L, 4L))
    assertEquals(d(A).duplicateWorkLinesRemoved, 1L)
    assertEquals(d(A).window.label, "all known years")
  }

  test("coverage: the capped team makes 'all known years' and 2021 INCOMPLETE, 2020 COMPLETE") {
    val c = collab.coverage.map(x => x.windowKey.value -> x).toMap
    assertEquals(c(A).graphCompleteness, GraphCompleteness.INCOMPLETE_EXPANSION_CAP)
    assertEquals(
      (c(A).worksInWindow, c(A).worksCapped, c(A).resolvedWorkPairs, c(A).resolvedWorkPairsCapped),
      (6L, 1L, 16L, 10L)
    )
    assertEquals((c(A).researcherCount, c(A).edgeCount), (7L, 5L))
    assertEquals(c(B).graphCompleteness, GraphCompleteness.COMPLETE)
    assertEquals((c(B).resolvedWorkPairs, c(B).researcherCount, c(B).edgeCount), (3L, 3L, 2L))
    assertEquals(c(C).graphCompleteness, GraphCompleteness.INCOMPLETE_EXPANSION_CAP)
    assertEquals(
      (c(C).resolvedWorkPairs, c(C).resolvedWorkPairsCapped, c(C).edgeCount),
      (13L, 10L, 3L)
    )
    assertEquals(
      collab.violations.map(v => (v.code.toString, v.windowKey.map(_.value))).toSet,
      Set(("EXPANSION_CAP_INCOMPLETE", Some(A)), ("EXPANSION_CAP_INCOMPLETE", Some(C)))
    )
    val capped = rows(collab.tables(Tables.CappedWorkT.name))
      .map(r =>
        (
          r.getAs[String]("windowKey"),
          r.getAs[String]("workId"),
          r.getAs[Int]("distinctResolvedResearchers"),
          r.getAs[Long]("excludedResolvedPairs")
        )
      )
      .toSet
    assertEquals(capped, Set((A, w(4), 5, 10L), (C, w(4), 5, 10L)))
  }

  test("edges: resolved pairs only, weights, years, K representatives, full support table") {
    val es = rows(collab.tables(Tables.CoauthoredWithT.name)).map { r =>
      (
        r.getAs[String]("windowKey"),
        r.getAs[String]("researcherA"),
        r.getAs[String]("researcherB")
      ) -> r
    }.toMap
    assertEquals(es.keySet.count(_._1 == A), 5)
    assertEquals(es.keySet.count(_._1 == B), 2)
    assertEquals(es.keySet.count(_._1 == C), 3)
    val e12 = es((A, R(1), R(2)))
    assertEquals(e12.getAs[Long]("jointPublicationCount"), 2L)
    assertEquals(
      (e12.getAs[Int]("firstCollaborationYear"), e12.getAs[Int]("lastCollaborationYear")),
      (2020, 2020)
    )
    assertEquals(e12.getSeq[String](e12.fieldIndex("representativeWorkIds")).toVector, Vector(w(1)))
    assertEquals(e12.getAs[String]("graphCompleteness"), "INCOMPLETE_EXPANSION_CAP")
    val edgeId = e12.getAs[String]("edgeId")
    assertEquals(e12.getAs[String]("supportRef"), s"coauthor-edge-support:$edgeId")
    val support = rows(collab.tables(Tables.EdgeSupportT.name).where(col("edgeId") === edgeId))
      .map(_.getAs[String]("workId"))
      .sorted
    assertEquals(support, Vector(w(1), w(8)))
    assertEquals(es((B, R(1), R(2))).getAs[String]("graphCompleteness"), "COMPLETE")
    assert(!es.keySet.exists((_, a, b) => a == R(5) || b == R(5)), "capped work yields no edge")
  }

  /** (P, T, T_res, T_unres, M, M_res, maxCount, capped, cappedRes, C, W) */
  private type M = (Long, Long, Long, Long, Long, Long, Long, Long, Long, Long, Long)

  private val expected: Map[(String, String), M] = Map(
    (A, R(1)) -> (4L, 9L, 8L, 1L, 4L, 4L, 1L, 1L, 4L, 3L, 4L),
    (A, R(2)) -> (4L, 10L, 7L, 3L, 4L, 4L, 1L, 1L, 4L, 2L, 3L),
    (A, R(3)) -> (2L, 6L, 6L, 0L, 4L, 4L, 1L, 1L, 4L, 2L, 2L),
    (A, R(4)) -> (1L, 2L, 2L, 0L, 2L, 2L, 1L, 0L, 0L, 2L, 2L),
    (A, R(5)) -> (1L, 4L, 4L, 0L, 4L, 4L, 1L, 1L, 4L, 0L, 0L),
    (A, R(6)) -> (1L, 4L, 4L, 0L, 4L, 4L, 1L, 1L, 4L, 0L, 0L),
    (A, R(7)) -> (2L, 3L, 1L, 2L, 3L, 1L, 1L, 0L, 0L, 1L, 1L),
    (B, R(1)) -> (2L, 3L, 2L, 1L, 2L, 1L, 1L, 0L, 0L, 1L, 2L),
    (B, R(2)) -> (3L, 6L, 3L, 3L, 3L, 1L, 1L, 0L, 0L, 2L, 3L),
    (B, R(7)) -> (2L, 3L, 1L, 2L, 3L, 1L, 1L, 0L, 0L, 1L, 1L),
    (C, R(1)) -> (2L, 6L, 6L, 0L, 4L, 4L, 1L, 1L, 4L, 2L, 2L),
    (C, R(2)) -> (1L, 4L, 4L, 0L, 4L, 4L, 1L, 1L, 4L, 0L, 0L),
    (C, R(3)) -> (2L, 6L, 6L, 0L, 4L, 4L, 1L, 1L, 4L, 2L, 2L),
    (C, R(4)) -> (1L, 2L, 2L, 0L, 2L, 2L, 1L, 0L, 0L, 2L, 2L),
    (C, R(5)) -> (1L, 4L, 4L, 0L, 4L, 4L, 1L, 1L, 4L, 0L, 0L),
    (C, R(6)) -> (1L, 4L, 4L, 0L, 4L, 4L, 1L, 1L, 4L, 0L, 0L)
  )

  private lazy val metricRows = rows(collab.tables(Tables.MetricsT.name))
  private lazy val actual: Map[(String, String), M] = metricRows.map { r =>
    def l(c: String) = r.getAs[Long](c)
    (r.getAs[String]("windowKey"), r.getAs[String]("researcherId")) -> (
      l("publicationCount"),
      l("coauthorOccurrencesObserved"),
      l("coauthorOccurrencesResolved"),
      l("unresolvedMentionContribution"),
      l("maximumCoauthorsObserved"),
      l("maximumCoauthorsResolved"),
      l("maximumTeamWorkCount"),
      l("cappedWorkCount"),
      l("cappedResolvedCoauthorOccurrences"),
      l("distinctResolvedCoauthors"),
      l("weightedDegree")
    )
  }.toMap

  test("metrics: hand-computed D1 values (observed vs resolved, capped, C, W) per window") {
    assertEquals(actual, expected)
    val r1 = metricRows
      .find(r => r.getAs[String]("windowKey") == A && r.getAs[String]("researcherId") == R(1))
      .get
    assertEquals(r1.getAs[Double]("averageCoauthorsObserved"), 2.25)
    assertEquals(r1.getAs[Double]("averageCoauthorsResolved"), 2.0)
    assertEquals(
      r1.getSeq[String](r1.fieldIndex("maximumTeamRepresentativeWorkIds")).toVector,
      Vector(w(4))
    )
    val r3 = metricRows.find(r => r.getAs[String]("researcherId") == R(3)).get
    assertEquals(r3.getAs[String]("identityStatus"), "CONFLICT")
  }

  test("metrics agree with the core oracle CollaborationReference.compute in every window") {
    Vector(A, B, C).foreach { key =>
      val oracle = CollaborationReference.compute(F1.fixture.oracleWorks, Collaboration.key(key), 4)
      val fromOracle = oracle.researchers.map { (r, t) =>
        (key, r.value) -> (
          t.publicationCount,
          t.coauthorOccurrencesObserved,
          t.coauthorOccurrencesResolved,
          t.unresolvedMentionContribution,
          t.maximumCoauthorsObserved,
          t.maximumCoauthorsResolved,
          t.maximumTeamWorkIds.size.toLong,
          t.cappedWorkCount,
          t.cappedResolvedCoauthorOccurrences,
          t.distinctResolvedCoauthors,
          t.weightedDegree
        )
      }
      assertEquals(actual.filter(_._1._1 == key), fromOracle, key)
      val edges = rows(collab.tables(Tables.CoauthoredWithT.name).where(col("windowKey") === key))
        .map(r =>
          (r.getAs[String]("researcherA"), r.getAs[String]("researcherB")) -> r
            .getAs[Long]("jointPublicationCount")
        )
        .toMap
      assertEquals(
        edges,
        oracle.edges.map((p, ws) => (p.a.value, p.b.value) -> ws.size.toLong),
        key
      )
      assertEquals(
        oracle.cappedWorks.map(_.value).toSet,
        if key == B then Set.empty[String] else Set(w(4))
      )
    }
  }

  test("maximum-team-work rows: every work attaining M, distributed (not an array)") {
    val mt = rows(collab.tables(Tables.MaximumTeamWorkT.name))
      .map(r =>
        (
          r.getAs[String]("windowKey"),
          r.getAs[String]("researcherId"),
          r.getAs[String]("workId"),
          r.getAs[Long]("coauthorsObserved"),
          r.getAs[Long]("coauthorsResolved")
        )
      )
      .toSet
    assert(mt.contains((A, R(1), w(4), 4L, 4L)))
    assert(mt.contains((B, R(2), w(5), 3L, 1L)))
    assertEquals(mt.size, expected.size) // one attaining work per researcher-window here
  }

  test("collaboration tables pass core validation") {
    collab.tables.foreach { (name, df) =>
      val check = Validation.check(df, Tables.byName(name))
      assertEquals(check.rejected, 0L, s"$name: ${check.rejectSamples}")
    }
  }

  /** The gate of a reconciliation result alone (its violations summarised per code, no rejects). */
  private def reconGate(res: Reconciliation.Result) =
    RunCollaborationAnalysis.gate(Export.violationSummary(res.violations), res.record, 0L)

  test("reconciliation: every candidate classified; eligible triples equal canonical triples") {
    val res = Reconciliation.run(ctx, frames.candidates, canonical, collab.pairs)
    val r = res.record
    assertEquals(r.candidatesTotal, 33L)
    assertEquals(
      (r.duplicateWorkLine, r.unresolvedEndpoint, r.sameResearcher, r.cappedWork, r.eligible),
      (6L, 8L, 1L, 10L, 8L)
    )
    assertEquals((r.eligibleDistinctTriples, r.canonicalTriples, r.matchedTriples), (7L, 7L, 7L))
    assertEquals((r.onlyInCandidates, r.onlyInCanonical), (0L, 0L))
    assertEquals(r.status, ReconciliationStatus.RECONCILED)
    assertEquals((r.hadoopMaxPairExpansionTeamSize, r.sparkMaxPairExpansionTeamSize), (500, 4))
    assertEquals(PairReconciliation.validate(r), Vector.empty)
  }

  test("reconciliation: explained duplicates only -> RECONCILED, no violation, gate passes") {
    // F1's W1 has one removed duplicate line: its 6 repeated candidates are explained
    val res = Reconciliation.run(ctx, frames.candidates, canonical, collab.pairs)
    val r = res.record
    assertEquals(r.duplicateWorkLine, 6L)
    assertEquals((r.unexplainedRepeatedCandidates, r.danglingCandidates), (0L, 0L))
    assertEquals(r.distinctPairSetsEqual, true)
    assertEquals(r.status, ReconciliationStatus.RECONCILED)
    assertEquals(rows(res.violations), Vector.empty)
    val g = reconGate(res)
    assertEquals((g.passed, g.reasons), (true, Vector.empty))
    assertEquals(RunCollaborationAnalysis.exitCode(g), 0)
  }

  test("reconciliation: a clean fixture (no duplicate line, nothing dangling) -> RECONCILED") {
    val fx = Fixture(
      works = Vector(FixtureWork(1, Some(2020), 3)),
      duplicateLines = Vector(),
      researchers = Vector(
        FixtureResearcher(R(1), Vector(m(1, 1))),
        FixtureResearcher(R(2), Vector(m(1, 2))),
        FixtureResearcher(R(3), Vector(m(1, 3)))
      )
    )
    val clean = fx.copy(candidates = fx.allCandidates)
    val f = clean.frames
    val c = Canonical.run(ctx, f)
    val co = Collaboration.run(ctx, c, c.counters.toMap.apply("duplicateWorkLinesRemoved"))
    val res = Reconciliation.run(ctx, f.candidates, c, co.pairs)
    val r = res.record
    assertEquals((r.candidatesTotal, r.eligible, r.duplicateWorkLine), (3L, 3L, 0L))
    assertEquals((r.eligibleDistinctTriples, r.canonicalTriples, r.matchedTriples), (3L, 3L, 3L))
    assertEquals(
      (
        r.onlyInCandidates,
        r.onlyInCanonical,
        r.unexplainedRepeatedCandidates,
        r.danglingCandidates
      ),
      (0L, 0L, 0L, 0L)
    )
    assertEquals((r.distinctPairSetsEqual, r.status), (true, ReconciliationStatus.RECONCILED))
    assertEquals(PairReconciliation.validate(r), Vector.empty)
    assertEquals(rows(res.violations), Vector.empty)
    assertEquals(RunCollaborationAnalysis.exitCode(reconGate(res)), 0)
  }

  test("reconciliation: a missing candidate and a dangling mention are unexplained / dangling") {
    val missing = (w(2), m(2, 1), m(2, 3))
    val bogus = (w(6), m(6, 1), m(6, 2))
    val altered =
      F1.fixture.copy(candidates = F1.fixture.candidates.filterNot(_ == missing) :+ bogus)
    val res = Reconciliation.run(ctx, altered.frames.candidates, canonical, collab.pairs)
    assertEquals(res.record.status, ReconciliationStatus.UNEXPLAINED_DIFFERENCE)
    assertEquals((res.record.onlyInCandidates, res.record.onlyInCanonical), (0L, 1L))
    assertEquals(res.record.distinctPairSetsEqual, false)
    assertEquals(res.record.danglingCandidates, 1L)
    assertEquals(res.record.unresolvedEndpoint, 9L)
    assertEquals(PairReconciliation.validate(res.record), Vector.empty)
    val v = rows(res.violations)
      .map(r =>
        (
          r.getAs[String]("code"),
          r.getAs[String]("cause"),
          r.getAs[String]("subjectId"),
          r.getAs[Long]("count")
        )
      )
      .toSet
    assertEquals(
      v,
      Set(
        ("UNEXPLAINED_PAIR_DIFFERENCE", "reconciliation.only-in-canonical", w(2), 1L),
        ("DANGLING_ENDPOINT", "reconciliation.dangling-candidate", w(6), 1L)
      )
    )
    // the per-cause totals equal the pair-reconciliation-v1 counts
    Integrity.checkReconciliation(res.violations, res.record)
    assertEquals(
      reconGate(res).reasons,
      Vector(
        "integrity violation DANGLING_ENDPOINT: 1 rows, 1 occurrences",
        "integrity violation UNEXPLAINED_PAIR_DIFFERENCE: 1 rows, 1 occurrences",
        "pair reconciliation UNEXPLAINED_DIFFERENCE: onlyInCandidates=0, onlyInCanonical=1, " +
          "unexplainedRepeatedCandidates=0, danglingCandidates=1"
      )
    )
  }

  test("reconciliation: repeats without a removed duplicate line are not DUPLICATE_WORK_LINE") {
    // W2 has no duplicate line; its 3 candidates are emitted twice
    val w2 = F1.fixture.candidates.filter(_._1 == w(2))
    val altered = F1.fixture.copy(candidates = F1.fixture.candidates ++ w2)
    val res = Reconciliation.run(ctx, altered.frames.candidates, canonical, collab.pairs)
    val r = res.record
    assertEquals(r.candidatesTotal, 36L)
    assertEquals(
      (r.duplicateWorkLine, r.unresolvedEndpoint, r.sameResearcher, r.cappedWork, r.eligible),
      (6L, 8L, 1L, 10L, 11L) // W1's 6 repeats are explained by its removed duplicate line
    )
    assertEquals((r.eligibleDistinctTriples, r.matchedTriples), (7L, 7L))
    assertEquals(res.counters.toMap.apply("repeatedCandidatesWithoutDuplicateLine"), 3L)
    val v = rows(res.violations)
      .map(x => (x.getAs[String]("code"), x.getAs[String]("subjectId"), x.getAs[Long]("count")))
      .toSet
    assertEquals(v, Set(("UNEXPLAINED_PAIR_DIFFERENCE", w(2), 3L)))
    assertEquals(
      rows(res.violations).map(_.getAs[String]("cause")),
      Vector("reconciliation.unexplained-repeat")
    )
    Integrity.checkReconciliation(res.violations, res.record)
  }

  test("reconciliation: unexplained repeats only -> UNEXPLAINED_DIFFERENCE with equal pair sets") {
    // the same W2 repeats as above: the distinct pair sets are still equal, but the repeats have
    // no removed duplicate line, so the status is UNEXPLAINED_DIFFERENCE and the gate fails
    val w2 = F1.fixture.candidates.filter(_._1 == w(2))
    val altered = F1.fixture.copy(candidates = F1.fixture.candidates ++ w2)
    val res = Reconciliation.run(ctx, altered.frames.candidates, canonical, collab.pairs)
    val r = res.record
    assertEquals((r.onlyInCandidates, r.onlyInCanonical), (0L, 0L))
    assertEquals(r.distinctPairSetsEqual, true)
    assertEquals((r.unexplainedRepeatedCandidates, r.danglingCandidates), (3L, 0L))
    assertEquals(r.status, ReconciliationStatus.UNEXPLAINED_DIFFERENCE)
    assertEquals(PairReconciliation.validate(r), Vector.empty)
    val g = reconGate(res)
    assertEquals(
      g.reasons,
      Vector(
        "integrity violation UNEXPLAINED_PAIR_DIFFERENCE: 1 rows, 3 occurrences",
        "pair reconciliation UNEXPLAINED_DIFFERENCE: onlyInCandidates=0, onlyInCanonical=0, " +
          "unexplainedRepeatedCandidates=3, danglingCandidates=0"
      )
    )
    assertEquals(g.passed, false)
    assertEquals(RunCollaborationAnalysis.exitCode(g), 4)
  }

  test(
    "reconciliation: dangling candidates only -> UNEXPLAINED_DIFFERENCE; counted per candidate"
  ) {
    // W6 has one author (m(6,2) does not exist); W1 has a removed duplicate line, so the second
    // identical occurrence of its dangling candidate is an EXPLAINED duplicate and still dangling
    val bogus6 = (w(6), m(6, 1), m(6, 2))
    val bogus1 = (w(1), m(1, 1), m(1, 99))
    val altered =
      F1.fixture.copy(candidates = F1.fixture.candidates ++ Vector(bogus6, bogus1, bogus1))
    val res = Reconciliation.run(ctx, altered.frames.candidates, canonical, collab.pairs)
    val r = res.record
    assertEquals((r.onlyInCandidates, r.onlyInCanonical), (0L, 0L))
    assertEquals(r.distinctPairSetsEqual, true)
    assertEquals(r.unexplainedRepeatedCandidates, 0L)
    assertEquals(r.danglingCandidates, 3L) // candidates (occurrences), not groups
    assertEquals(res.counters.toMap.apply("danglingCandidateGroups"), 2L)
    assertEquals((r.duplicateWorkLine, r.unresolvedEndpoint), (7L, 10L))
    assertEquals(r.status, ReconciliationStatus.UNEXPLAINED_DIFFERENCE)
    assertEquals(PairReconciliation.validate(r), Vector.empty)
    val v = rows(res.violations)
      .map(x => (x.getAs[String]("code"), x.getAs[String]("subjectId"), x.getAs[Long]("count")))
      .toSet
    assertEquals(v, Set(("DANGLING_ENDPOINT", w(6), 1L), ("DANGLING_ENDPOINT", w(1), 2L)))
    Integrity.checkReconciliation(res.violations, res.record)
    // the DANGLING_ENDPOINT occurrences equal danglingCandidates
    assertEquals(v.toVector.map(_._3).sum, r.danglingCandidates)
    val g = reconGate(res)
    assertEquals(
      g.reasons,
      Vector(
        "integrity violation DANGLING_ENDPOINT: 2 rows, 3 occurrences",
        "pair reconciliation UNEXPLAINED_DIFFERENCE: onlyInCandidates=0, onlyInCanonical=0, " +
          "unexplainedRepeatedCandidates=0, danglingCandidates=3"
      )
    )
    assertEquals(RunCollaborationAnalysis.exitCode(g), 4)
  }

  test("institutions: several records per ROR -> one node, total order, merged OpenAlex IDs") {
    val fx = F1.fixture.copy(institutions = Vector(3 -> Some(F1.Ror), 1 -> Some(F1.Ror), 2 -> None))
    val f = fx.frames
    val e = Enrichment.run(ctx, f, Canonical.run(ctx, f))
    val inst = rows(e.tables(Tables.InstitutionT.name))
    assertEquals(inst.size, 1)
    val node = inst.head
    assertEquals(node.getAs[String]("name"), "Institution 1") // I1 < I3: I1 kept
    val ids = node
      .getSeq[org.apache.spark.sql.Row](node.fieldIndex("externalIds"))
      .map(x => (x.getAs[String]("scheme"), x.getAs[String]("normalized")))
      .toSet
    assertEquals(ids, Set(("OPENALEX", "I1"), ("ROR", F1.Ror), ("OPENALEX", "I3")))
    val c = e.counters.toMap
    assertEquals(c("institutionRorsWithMultipleRecords"), 1L)
    assertEquals(c("institutionRecordsMergedIntoRor"), 1L)
    assertEquals(c("institutionRecordsUnusable"), 0L)
    assertEquals(
      Validation.check(e.tables(Tables.InstitutionT.name), Tables.InstitutionT).rejected,
      0L
    )
  }

  test("decision links: a malformed counterpart is an integrity failure, never a link (gate 4)") {
    val fx = Fixture(
      works = Vector(FixtureWork(1, Some(2020), 2)),
      duplicateLines = Vector(),
      researchers = Vector(FixtureResearcher(R(1), Vector(m(1, 1), m(1, 2)))),
      decisions = Vector(
        (m(1, 1), "mention:bogus", "ACCEPTED"), // targetId: a StableRef, not an AuthorMentionId
        (m(1, 1), m(1, 2), "ACCEPTED"),
        ("mention:bad1", "mention:bad2", "ACCEPTED"), // both endpoints malformed
        ("orcid:not-an-orcid", m(1, 2), "CONFLICT") // sourceId: not a ResearcherId
      )
    )
    val c = Canonical.run(ctx, fx.frames)
    val links = rows(c.tables(Tables.MentionDecisionLinkT.name))
      .map(r => (r.getAs[String]("mentionId"), r.getAs[String]("linkRole")))
      .toSet
    assertEquals(links, Set((m(1, 1), "JOINED"), (m(1, 2), "JOINED")))
    // MALFORMED_REFERENCE (v2): one row per (decision, field); subject = the decision, scope =
    // match_decision.<field>, count 1; the decision with two malformed fields has two rows
    val v = rows(c.violations)
      .map(r =>
        (
          r.getAs[String]("code"),
          r.getAs[String]("cause"),
          r.getAs[String]("subjectId"),
          r.getAs[String]("scope"),
          r.getAs[Long]("count"),
          r.getAs[String]("detail").split(" fails ")(0)
        )
      )
    assertEquals(v.size, 4)
    assert(v.forall(x => x._1 == "MALFORMED_REFERENCE" && x._3.startsWith("match:v1:")), v)
    assert(v.forall(x => x._2 == "canonical.malformed-decision-reference" && x._5 == 1L), v)
    assertEquals(
      v.map(x => (x._4, x._6)).groupMapReduce(identity)(_ => 1)(_ + _),
      Map(
        ("match_decision.sourceId", "match-decision sourceId") -> 2,
        ("match_decision.targetId", "match-decision targetId") -> 2
      )
    )
    // the both-field decision: two rows, same subject, distinct scopes (distinct keys)
    val bothFields = v.groupBy(_._3).collect { case (d, xs) if xs.size == 2 => d }
    assertEquals(bothFields.size, 1)
    val counters = c.counters.toMap
    // viewed from m11 (bogus target) and from m12 (malformed source of the CONFLICT decision)
    assertEquals(counters("decisionsNotLinkedInvalidCounterpart"), 2L)
    assertEquals(counters("decisionsWithMalformedReference"), 3L)
    val gate =
      RunCollaborationAnalysis.gate(Export.violationSummary(c.violations), ReconFixture(), 0L)
    assertEquals(
      gate.reasons,
      Vector("integrity violation MALFORMED_REFERENCE: 4 rows, 4 occurrences")
    )
    assertEquals(RunCollaborationAnalysis.exitCode(gate), 4)
    // no link of this fixture has an unresolved DBLP mention as counterpart
    assertEquals(counters(MentionDecisionLink.AcceptedCounterpartUnresolvedMentionCounter), 0L)
    c.tables.foreach((n, df) =>
      assertEquals(Validation.check(df, Tables.byName(n)).rejected, 0L, n)
    )
  }

  test("decision links: accepted links to an unresolved DBLP mention are counted separately") {
    val fx = Fixture(
      works = Vector(FixtureWork(1, Some(2020), 4)),
      duplicateLines = Vector(),
      researchers = Vector(
        FixtureResearcher(R(1), Vector(m(1, 1))),
        FixtureResearcher(R(2), Vector(m(1, 2), m(1, 4))),
        FixtureResearcher(R(3), Vector(m(1, 4))) // m14 ambiguous; m13 in no researcher
      ),
      decisions = Vector(
        (m(1, 1), m(1, 3), "ACCEPTED"), // counterpart an unresolved mention: counted
        (m(1, 4), m(1, 2), "ACCEPTED"), // seen from m12, counterpart ambiguous m14: counted
        (m(1, 2), "source-author:openalex:W1#2", "ACCEPTED"), // not a mention: not counted
        (m(1, 1), R(1), "ACCEPTED") // issued orcid: ResearcherId of the same researcher: JOINED
      )
    )
    val c = Canonical.run(ctx, fx.frames)
    val links = rows(c.tables(Tables.MentionDecisionLinkT.name))
      .map(r =>
        (
          r.getAs[String]("mentionId"),
          r.getAs[String]("linkRole"),
          r.getAs[String]("counterpartId")
        )
      )
      .toSet
    val unresolved = "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE"
    assertEquals(
      links,
      Set(
        (m(1, 1), unresolved, m(1, 3)),
        (m(1, 2), unresolved, m(1, 4)),
        (m(1, 2), unresolved, "source-author:openalex:W1#2"),
        (m(1, 1), "JOINED", R(1))
      )
    )
    val counters = c.counters.toMap
    assertEquals(counters(MentionDecisionLink.AcceptedCounterpartUnresolvedMentionCounter), 2L)
    // the counter changes no role, membership or JOINED count
    assertEquals(counters("matchDecisionLinksAcceptedCounterpartUnresolvedInCore"), 3L)
    assertEquals(counters("matchDecisionLinksJoined"), 1L)
    val decisionCounts = rows(c.tables(Tables.MentionResolutionT.name))
      .map(r => r.getAs[String]("mentionId") -> r.getAs[Long]("matchDecisionCount"))
      .toMap
    assertEquals(decisionCounts(m(1, 1)), 1L)
    assertEquals(decisionCounts(m(1, 2)), 0L)
    // F1 has ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE links, but none to a DBLP mention
    assertEquals(
      canonical.counters.toMap
        .apply(MentionDecisionLink.AcceptedCounterpartUnresolvedMentionCounter),
      0L
    )
    assert(
      canonical.counters.toMap.apply("matchDecisionLinksAcceptedCounterpartUnresolvedInCore") > 0L
    )
  }

  test("ambiguous membership and dangling members are violations; the mention stays UNRESOLVED") {
    val fx = Fixture(
      works = Vector(FixtureWork(1, Some(2020), 2)),
      duplicateLines = Vector(),
      researchers = Vector(
        FixtureResearcher(R(1), Vector(m(1, 1), m(1, 2))),
        FixtureResearcher(R(2), Vector(m(1, 2))),
        FixtureResearcher(R(3), Vector(m(9, 1)))
      )
    )
    val c = Canonical.run(ctx, fx.frames)
    val v = rows(c.violations)
      .map(r => (r.getAs[String]("code"), r.getAs[String]("subjectId"), r.getAs[Long]("count")))
      .toSet
    assertEquals(
      v,
      Set(("MENTION_IN_MULTIPLE_RESEARCHERS", m(1, 2), 1L), ("DANGLING_ENDPOINT", R(3), 1L))
    )
    val res =
      rows(c.tables(Tables.MentionResolutionT.name).where(col("mentionId") === m(1, 2))).head
    assertEquals(res.getAs[String]("unresolvedReason"), "AMBIGUOUS_MEMBERSHIP")
  }

  test("conflicting duplicate work lines are a violation (code-point-smallest line kept)") {
    val fx = Fixture(
      works = Vector(FixtureWork(1, Some(2020), 2), FixtureWork(1, Some(2020), 2, title = "other")),
      duplicateLines = Vector(),
      researchers = Vector(FixtureResearcher(R(1), Vector(m(1, 1))))
    )
    val c = Canonical.run(ctx, fx.frames)
    val v =
      rows(c.violations).map(r => (r.getAs[String]("code"), r.getAs[String]("subjectId"))).toSet
    assertEquals(v, Set(("CONFLICTING_DUPLICATE_WORK_LINE", w(1))))
    assertEquals(c.counters.toMap.apply("canonicalWorks"), 1L)
  }

  test("enrichment: ROR institution node and ORCID-asserted AFFILIATED_WITH with coverage") {
    val e = Enrichment.run(ctx, frames, canonical)
    val inst = rows(e.tables(Tables.InstitutionT.name))
    assertEquals(inst.map(_.getAs[String]("institutionId")), Vector(s"institution:ror:${F1.Ror}"))
    val aff = rows(e.tables(Tables.AffiliatedWithT.name))
    assertEquals(aff.size, 1)
    assertEquals(aff.head.getAs[String]("fromId"), R(4))
    assertEquals(aff.head.getAs[String]("toId"), s"institution:ror:${F1.Ror}")
    val props = aff.head.getMap[String, String](aff.head.fieldIndex("properties"))
    assertEquals(props("temporalScope"), "NOT_PUBLICATION_TIME")
    assertEquals(props("assertionBasis"), "ORCID_EMPLOYMENT_RECORD")
    val c = e.counters.toMap
    assertEquals(c("institutionRecords"), 2L)
    assertEquals(c("institutionRecordsWithoutRor"), 1L)
    assertEquals(c("orcidPersonRecords"), 2L)
    assertEquals(c("orcidRecordsMatchedToResearchers"), 1L)
    assertEquals(c("orcidEmployments"), 4L)
    assertEquals(c("orcidEmploymentsWithRor"), 3L)
    assertEquals(c("orcidRorEmploymentsMatchedToResearcher"), 2L)
    assertEquals(c("orcidRorEmploymentsWithoutInstitutionNode"), 1L)
    assertEquals(rows(e.tables(Tables.TopicT.name)).size, 0)
    e.tables.foreach { (name, df) =>
      assertEquals(Validation.check(df, Tables.byName(name)).rejected, 0L, name)
    }
  }

  test("work IDs of the fixture are valid core WorkIds") {
    F1.fixture.works.foreach(x => assert(WorkId.parse(w(x.n)).isRight))
  }
