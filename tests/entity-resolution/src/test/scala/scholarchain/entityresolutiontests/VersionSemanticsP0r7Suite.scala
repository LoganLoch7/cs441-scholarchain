package scholarchain.entityresolutiontests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.enums.MatchOutcome
import scholarchain.core.model.{DblpRecordType, WorkRecord}
import scholarchain.entityresolution.eval.{ErRun, EvalItem, Metric, MetricBlock, Metrics}
import scholarchain.entityresolution.eval.Prediction
import scholarchain.entityresolution.resolve.{AdjudicatorReply, Decided, KindPolicy, MatchPath}
import scholarchain.entityresolution.resolve.RunResolution
import scholarchain.entityresolution.review.{GeneratedBy, ReviewLabel, ReviewSplit, Stratum}
import scholarchain.entityresolutiontests.ErKit.*

// ER-8 (SPEC 26.3, 26.6), independent adversarial coverage on SYNTHETIC records and labels:
//   - m3: a provisional year-and-venue decision carries no "work-version" rule string or reason on
//     any band (accept, reject, LLM with an offline double, the p0r7 bands); established DISTINCT
//     decisions keep `guard.work-version:`; evaluation never re-bands either to ACCEPTED;
//   - record type: DBLP inproceedings vs a non-CoRR article ALONE is never DISTINCT /
//     WORK_VERSION_* / REJECTED-by-version and never a C5 violation; a CoRR record vs a published
//     record still is DISTINCT;
//   - a resolver CONFLICT is never TP / FP / TN / REJECTED-SAME and never a DIFFERENT prediction;
//     UNSURE pairs are outside every denominator.
class VersionSemanticsP0r7Suite extends munit.FunSuite:
  private val W = CandidateEntityKind.WORK
  private val names = Vector("Ola Version" -> noIds, "Per Version" -> noIds)

  // accept-all, reject-all and LLM-band policies (synthetic labels, never loaded from a file)
  private val acceptAll = KindPolicy(W, "er-resolution-v1.etacc.work", "etacc", 0.0, -1.0, 2.0, 2.0)
  private val rejectAll = KindPolicy(W, "er-resolution-v1.etrej.work", "etrej", 2.0, 1.0, 2.0, 2.0)

  private def double() = ScriptedAdjudicator("et-double-v1", _ => AdjudicatorReply.Timeout)

  private def strings(d: Decided): Vector[String] =
    d.decision.rulesFired ++ d.decision.reasonCodes

  private def mentionsWorkVersion(d: Decided): Boolean =
    strings(d).exists(_.toLowerCase.contains("work-version"))

  private def article(w: WorkRecord, journal: String) =
    meta(w).copy(recordType = DblpRecordType.ARTICLE, booktitle = None, journal = Some(journal))

  // ------------------------------------------------------------------ m3: provisional

  private val pvTitle = "Provisional Year And Venue Paper"
  private val pvD = dblpWork("conf/et/Pv1", pvTitle, None, names, year = Some(2021))
  private val pvS = oaWork("W9800000001", pvTitle, None, names, year = Some(2023))
  private val provisional = Data(
    Vector(pvD),
    sourceWorks = Vector(pvS),
    candidatePairs = Vector("dblp:conf/et/Pv1" -> "openalex:W9800000001")
  )

  private def pv(policy: Option[KindPolicy], adj: ScriptedAdjudicator = double()): Decided =
    byRefs(
      decide(provisional, ctx(W, policy = policy, adjudicator = adj)),
      "dblp:conf/et/Pv1",
      "openalex:W9800000001"
    )

  test("precondition: the fixture pair is on the provisional year-and-venue rule") {
    val d = pv(None)
    assert(d.decision.reasonCodes.contains("WORK_YEAR_AND_VENUE_DISAGREE"), strings(d))
    assert(d.features.get("year.absDiff").exists(_ >= 1.0), d.features)
    assert(d.features.get("venue.tokenJaccard").exists(_ < 0.1), d.features)
  }

  test("m3: no provisional decision records 'work-version' on any band; none is ACCEPTED") {
    val cases = Vector(
      "p0r7 bands" -> None,
      "accept band" -> Some(acceptAll),
      "reject band" -> Some(rejectAll),
      "LLM band" -> Some(widePolicy(W))
    )
    // The provisional rule only forbids ACCEPTED (SPEC 25.2 / 26.3). A score at or below the
    // reject threshold is still REJECTED by the score (SCORE_REJECT); the guard rule is recorded on
    // every band, and the guard's reason code wherever the guard decides the outcome (UNRESOLVED).
    cases.foreach { (why, policy) =>
      val adj = double()
      val d = pv(policy, adj)
      assert(
        d.decision.rulesFired.contains("guard.work-provisional:year-and-venue-disagree"),
        s"$why: ${d.decision.rulesFired}"
      )
      assert(
        !mentionsWorkVersion(d),
        s"$why: a provisional decision says work-version: ${strings(d)}"
      )
      assertNotEquals(d.decision.decision, MatchOutcome.ACCEPTED, s"$why: provisional ACCEPTED")
      d.decision.decision match
        case MatchOutcome.REJECTED =>
          assert(d.decision.reasonCodes.contains("SCORE_REJECT"), s"$why: ${strings(d)}")
        case other =>
          assertEquals(other, MatchOutcome.UNRESOLVED, s"$why: ${strings(d)}")
          assert(
            d.decision.reasonCodes.contains("WORK_YEAR_AND_VENUE_DISAGREE"),
            s"$why: ${strings(d)}"
          )
      val ev = ErRun.parse(d.decision)
      assert(ev.exists(_.acceptBlocked), s"$why: evaluation could re-band it to ACCEPTED: $ev")
    }
    // the accept band and the LLM band are exactly where the guard must act
    Vector(Some(acceptAll), Some(widePolicy(W))).foreach { policy =>
      val d = pv(policy)
      assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED, strings(d))
      assert(d.decision.reasonCodes.contains("WORK_YEAR_AND_VENUE_DISAGREE"), strings(d))
    }
  }

  test("m3: in the LLM band the provisional pair is not sent and records the provisional rule") {
    val adj = double()
    val d = pv(Some(widePolicy(W)), adj)
    assert(adj.seen.isEmpty, s"a provisional pair was sent to the adjudicator: ${adj.seen}")
    assert(d.decision.rulesFired.contains("llm:not-sent:work-provisional"), d.decision.rulesFired)
    assert(!d.decision.rulesFired.contains("llm:not-sent:work-version"), d.decision.rulesFired)
    assertNotEquals(d.path, MatchPath.LLM_ADJUDICATED)
  }

  test("m3: a shared identifier is no provisional case (exact-ID present)") {
    val withDoi = Data(
      Vector(dblpWork("conf/et/Pv2", pvTitle, Some("10.5555/pv2"), names, year = Some(2021))),
      sourceWorks = Vector(oaWork("W9800000002", pvTitle, Some("10.5555/pv2"), names, Some(2023)))
    )
    val ds = decide(withDoi, ctx(W))
    val d = byRefs(ds, "dblp:conf/et/Pv2", "openalex:W9800000002")
    assert(!d.decision.reasonCodes.contains("WORK_YEAR_AND_VENUE_DISAGREE"), strings(d))
    assert(!strings(d).exists(_.contains("work-provisional")), strings(d))
  }

  // ------------------------------------------------------------------ established DISTINCT

  private val corrW = dblpWork("journals/corr/abs-2301-00001", "Corr Versus Published", None, names)
  private val pubW = dblpWork("conf/et/CorrPub1", "Corr Versus Published", None, names)
  private val corr = Data(
    Vector(corrW, pubW),
    candidatePairs = Vector("dblp:journals/corr/abs-2301-00001" -> "dblp:conf/et/CorrPub1"),
    metadata = Vector(article(corrW, "CoRR"))
  )

  test(
    "a CoRR record vs a published record is DISTINCT and keeps guard.work-version: on every band"
  ) {
    Vector(None, Some(acceptAll), Some(rejectAll), Some(widePolicy(W))).foreach { policy =>
      val adj = double()
      val ds = decide(corr, ctx(W, policy = policy, adjudicator = adj))
      val d = byRefs(ds, "dblp:journals/corr/abs-2301-00001", "dblp:conf/et/CorrPub1")
      val why = policy.fold("p0r7")(_.thresholdSet)
      assertEquals(d.decision.decision, MatchOutcome.REJECTED, s"$why: ${strings(d)}")
      assert(d.decision.reasonCodes.contains("WORK_VERSION_DISTINCT"), s"$why: ${strings(d)}")
      assert(
        d.decision.rulesFired.exists(_.startsWith("guard.work-version:")),
        s"$why: ${strings(d)}"
      )
      assert(!strings(d).exists(_.contains("work-provisional")), s"$why: ${strings(d)}")
      val ev = ErRun.parse(d.decision)
      assert(ev.exists(e => e.acceptBlocked && e.ruleFixed), s"$why: $ev")
      assert(adj.seen.isEmpty, s"$why: a DISTINCT pair was sent to the adjudicator")
    }
  }

  // ------------------------------------------------------------------ record type alone

  private val rt1a = dblpWork("conf/et/Rt1", "Record Type Paper Alpha", None, names)
  private val rt1b = dblpWork("journals/etj/Rt1", "Record Type Paper Alpha", None, names)
  // title variant (token Jaccard 0.8 < 0.9): not deterministic, reaches the score and the LLM band
  private val rt2a = dblpWork("conf/et/Rt2", "Record Type Paper Beta", None, names)
  private val rt2b = dblpWork("journals/etj/Rt2", "Record Type Paper Beta Extended", None, names)
  // one DOI on both records: an exact-identifier DUPLICATE group
  private val rt3a = dblpWork("conf/et/Rt3", "Record Type Paper Gamma", Some("10.5555/rt3"), names)
  private val rt3b =
    dblpWork("journals/etj/Rt3", "Record Type Paper Gamma", Some("10.5555/rt3"), names)
  private val recordType = Data(
    Vector(rt1a, rt1b, rt2a, rt2b, rt3a, rt3b),
    candidatePairs = Vector(
      "dblp:conf/et/Rt1" -> "dblp:journals/etj/Rt1",
      "dblp:conf/et/Rt2" -> "dblp:journals/etj/Rt2"
    ),
    metadata = Vector(rt1b, rt2b, rt3b).map(article(_, "Journal of Examples"))
  )
  private val rtPairs = Vector(
    ("dblp:conf/et/Rt1", "dblp:journals/etj/Rt1"),
    ("dblp:conf/et/Rt2", "dblp:journals/etj/Rt2"),
    ("dblp:conf/et/Rt3", "dblp:journals/etj/Rt3")
  )

  private def assertNoVersion(why: String, d: Decided): Unit =
    val codes = d.decision.reasonCodes
    assert(!codes.exists(_.startsWith("WORK_VERSION_")), s"$why: ${strings(d)}")
    assert(!codes.contains("WORK_YEAR_AND_VENUE_DISAGREE"), s"$why: ${strings(d)}")
    assert(
      !d.decision.rulesFired.exists(_.startsWith("guard.work-version:")),
      s"$why: ${strings(d)}"
    )
    assert(
      !d.decision.rulesFired.exists(_.startsWith("llm:not-sent:work-")),
      s"$why: ${strings(d)}"
    )

  test("record type alone (inproceedings vs non-CoRR article) is never version evidence") {
    val policies = Vector(None, Some(acceptAll), Some(rejectAll), Some(widePolicy(W)))
    policies.foreach { policy =>
      val ds = decide(recordType, ctx(W, policy = policy, adjudicator = double()))
      rtPairs.foreach { (x, y) =>
        val d = byRefs(ds, x, y)
        assertNoVersion(s"${policy.fold("p0r7")(_.thresholdSet)} $x x $y", d)
      }
    }
    val det = byRefs(decide(recordType, ctx(W)), "dblp:conf/et/Rt1", "dblp:journals/etj/Rt1")
    assertEquals(det.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC, strings(det))
    val exact = byRefs(decide(recordType, ctx(W)), "dblp:conf/et/Rt3", "dblp:journals/etj/Rt3")
    assertEquals(exact.path, MatchPath.EXACT_ID, strings(exact))
    assertNotEquals(exact.decision.decision, MatchOutcome.REJECTED, strings(exact))
    val acc = byRefs(
      decide(recordType, ctx(W, Some(acceptAll))),
      "dblp:conf/et/Rt2",
      "dblp:journals/etj/Rt2"
    )
    assertEquals(acc.path, MatchPath.PROBABILISTIC, strings(acc))
    assertEquals(acc.decision.decision, MatchOutcome.ACCEPTED, strings(acc))
  }

  test("record type alone: an LLM-band pair is sent to the adjudicator like any band pair") {
    val adj = double()
    val ds = decide(recordType, ctx(W, policy = Some(widePolicy(W)), adjudicator = adj))
    val d = byRefs(ds, "dblp:conf/et/Rt2", "dblp:journals/etj/Rt2")
    assert(adj.seen.nonEmpty, s"the record-type pair was kept out of the LLM band: ${strings(d)}")
    assertNoVersion("LLM band", d)
  }

  // ------------------------------------------------------------------ end to end (clustering)

  private def runWork(d: Data): Path =
    val (s, b) = writeRuns(Files.createTempDirectory("et-version-runs"), d)
    val out = Files.createTempDirectory("et-version-out").resolve("work")
    val args = Vector(
      "--kind",
      "WORK",
      "--config",
      policyFile("er-resolution-v1.p0r12.work.conf").toString,
      "--out",
      out.toString,
      "--code-revision",
      codeRevision,
      "--run-id",
      "run-f1111111-1111-4111-8111-111111111111",
      "--created-at",
      "2026-11-09T12:00:00Z",
      s.toString,
      b.toString
    )
    right(RunResolution.run(args))
    out

  private def files(out: Path): Vector[(String, String)] =
    Files
      .walk(out)
      .iterator()
      .asScala
      .filter(Files.isRegularFile(_))
      .toVector
      .map(p => out.relativize(p).toString -> new String(Files.readAllBytes(p), UTF_8))

  test("end to end: record type alone yields no version decision and no C5 violation") {
    val out = files(runWork(recordType))
    val decisions = out.filter(_._1.startsWith("match-decision"))
    assert(decisions.nonEmpty, out.map(_._1))
    decisions.foreach { (n, t) =>
      assert(!t.contains("WORK_VERSION_"), s"$n carries a WORK_VERSION_ code")
      assert(!t.contains("guard.work-version:"), s"$n carries a guard.work-version: rule")
    }
    out.filter(_._1.toLowerCase.contains("violation")).foreach { (n, t) =>
      assert(!t.contains("C5_DISTINCT_PUBLICATION_OBJECT"), s"$n: a C5 violation from record type")
    }
  }

  test("end to end control: a CoRR record vs a published record is still DISTINCT") {
    val out = files(runWork(corr))
    val decisions = out.filter(_._1.startsWith("match-decision")).map(_._2).mkString
    assert(decisions.contains("WORK_VERSION_DISTINCT"), decisions)
  }

  // ------------------------------------------------------------------ CONFLICT scoring

  private def item(label: Option[ReviewLabel], p: Prediction, i: Int = 0): EvalItem =
    EvalItem(
      f"cand:v1:$i%064x",
      W,
      Stratum.values.find(_.kind == W).get,
      ReviewSplit.CALIBRATION,
      GeneratedBy.MATCH_CANDIDATE,
      label,
      p,
      Some(MatchPath.EXACT_ID),
      Some(0.99),
      1.0
    )

  private val same = Some(ReviewLabel.SAME)
  private val different = Some(ReviewLabel.DIFFERENT)
  private val unsure = Some(ReviewLabel.UNSURE)

  test(
    "CONFLICT on a SAME pair: no TP / FP / TN / REJECTED-SAME; recall miss and abstention only"
  ) {
    val b = Metrics.block("t", Vector(item(same, Prediction.CONFLICT)))
    assertEquals((b.truePositives, b.falsePositives, b.trueNegatives, b.rejectedSame), (0, 0, 0, 0))
    assertEquals(b.precision.value, None, "precision counted the CONFLICT")
    assertEquals(b.decidedRecall.value, None, "decided recall counted the CONFLICT")
    assertEquals((b.endToEndRecall.numerator, b.endToEndRecall.denominator), (0.0, 1.0))
    assertEquals(b.decisionCoverage.value, Some(0.0))
    assertEquals(b.conflictRate.value, Some(1.0))
    assertEquals(b.abstentionRate.value, Some(1.0))
    val row = b.confusion.find(_.prediction == Prediction.CONFLICT).get
    assertEquals((row.same, row.different), (1, 0))
    val rejected = b.confusion.find(_.prediction == Prediction.REJECTED).get
    assertEquals((rejected.same, rejected.different), (0, 0), "CONFLICT counted as REJECTED")
  }

  test("CONFLICT on a DIFFERENT pair is not a true negative") {
    val b = Metrics.block("t", Vector(item(different, Prediction.CONFLICT)))
    assertEquals((b.truePositives, b.falsePositives, b.trueNegatives, b.rejectedSame), (0, 0, 0, 0))
    assertEquals(b.decisionCoverage.value, Some(0.0))
    assertEquals(b.abstentionRate.value, Some(1.0))
    // control: a REJECTED DIFFERENT pair IS a true negative
    val c = Metrics.block("t", Vector(item(different, Prediction.REJECTED)))
    assertEquals(c.trueNegatives, 1)
  }

  test("CONFLICT changes no decided metric; UNSURE and unlabelled pairs are in no denominator") {
    val base = Vector(
      item(same, Prediction.ACCEPTED, 1),
      item(different, Prediction.ACCEPTED, 2),
      item(same, Prediction.REJECTED, 3),
      item(different, Prediction.REJECTED, 4)
    )
    val withConflict = base ++ Vector(item(same, Prediction.CONFLICT, 5))
    val a = Metrics.block("t", base)
    val b = Metrics.block("t", withConflict)
    assertEquals(b.precision, a.precision)
    assertEquals(b.decidedRecall, a.decidedRecall)
    assertEquals((b.truePositives, b.falsePositives, b.trueNegatives), (1, 1, 1))
    assertEquals(b.endToEndRecall.denominator, a.endToEndRecall.denominator + 1)
    val noise = Vector(
      item(unsure, Prediction.CONFLICT, 6),
      item(unsure, Prediction.REJECTED, 7),
      item(unsure, Prediction.ACCEPTED, 8),
      item(None, Prediction.CONFLICT, 9)
    )
    val c = Metrics.block("t", withConflict ++ noise)
    def view(m: MetricBlock): Vector[(String, Metric)] = Vector(
      "precision" -> m.precision,
      "decidedRecall" -> m.decidedRecall,
      "endToEndRecall" -> m.endToEndRecall,
      "decisionCoverage" -> m.decisionCoverage,
      "conflictRate" -> m.conflictRate,
      "abstentionRate" -> m.abstentionRate,
      "unresolvedRate" -> m.unresolvedRate
    )
    view(c).zip(view(b)).foreach { case ((n, x), (_, y)) =>
      assertEquals(x, y, s"$n changed with UNSURE / unlabelled pairs")
    }
    assertEquals((c.unsure, c.unlabelled), (3, 1))
    val w1 = Metrics.weighted(withConflict)
    val w2 = Metrics.weighted(withConflict ++ noise)
    assertEquals(w2, w1, "weighted metrics changed with UNSURE / unlabelled pairs")
  }
