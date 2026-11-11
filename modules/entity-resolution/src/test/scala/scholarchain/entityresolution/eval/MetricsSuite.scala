package scholarchain.entityresolution.eval

import scholarchain.core.blocking.CandidateEntityKind.{RESEARCHER, WORK}
import scholarchain.entityresolution.resolve.MatchPath
import scholarchain.entityresolution.review.*

/** Metric definitions on SYNTHETIC evaluation items (tests only). */
class MetricsSuite extends munit.FunSuite:
  private var n = 0
  private def item(
      label: Option[ReviewLabel],
      prediction: Prediction,
      path: Option[MatchPath] = Some(MatchPath.PROBABILISTIC),
      generatedBy: GeneratedBy = GeneratedBy.MATCH_CANDIDATE,
      stratum: Stratum = Stratum.R_BLOCKED_CANDIDATE,
      weight: Double = 1.0
  ): EvalItem =
    n += 1
    EvalItem(
      s"p$n",
      stratum.kind,
      stratum,
      ReviewSplit.CALIBRATION,
      generatedBy,
      label,
      prediction,
      path,
      Some(0.5),
      weight
    )

  import ReviewLabel.*
  import Prediction.*

  test("ER-8: a resolver CONFLICT is an abstention, never a DIFFERENT label or a negative") {
    val conflicts = Vector(
      item(Some(SAME), CONFLICT, Some(MatchPath.EXACT_ID)),
      item(Some(DIFFERENT), CONFLICT, Some(MatchPath.EXACT_ID)),
      item(Some(UNSURE), CONFLICT, Some(MatchPath.EXACT_ID))
    )
    val b = Metrics.block("conflict", conflicts :+ item(Some(SAME), ACCEPTED))
    // no CONFLICT is a true positive, false positive, rejected-SAME or true negative
    assertEquals((b.truePositives, b.falsePositives, b.rejectedSame, b.trueNegatives), (1, 0, 0, 0))
    // a CONFLICT on a SAME pair lowers end-to-end recall only (1 of 2 SAME pairs accepted) ...
    assertEquals(b.endToEndRecall.value, Some(0.5))
    // ... and decided recall and precision ignore it
    assertEquals(b.decidedRecall.value, Some(1.0))
    assertEquals(b.precision.value, Some(1.0))
    // CONFLICT counts as not decided (abstention) over SAME/DIFFERENT pairs; UNSURE is outside
    assertEquals(b.conflictRate.numerator, 2.0)
    assertEquals(b.conflictRate.denominator, 3.0)
    assertEquals(b.abstentionRate.numerator, 2.0)
    val row = b.confusion.find(_.prediction == CONFLICT).get
    assertEquals((row.same, row.different, row.unsure, row.unlabelled), (1, 1, 1, 0))
  }

  test("precision, decided recall, end-to-end recall and F1 with explicit denominators") {
    val xs = Vector(
      item(Some(SAME), ACCEPTED),
      item(Some(SAME), ACCEPTED),
      item(Some(DIFFERENT), ACCEPTED),
      item(Some(SAME), REJECTED),
      item(Some(SAME), UNRESOLVED),
      item(Some(DIFFERENT), REJECTED),
      item(Some(DIFFERENT), CONFLICT)
    )
    val b = Metrics.block("x", xs)
    assertEquals((b.truePositives, b.falsePositives, b.rejectedSame, b.trueNegatives), (2, 1, 1, 1))
    assertEquals((b.precision.numerator, b.precision.denominator), (2.0, 3.0))
    assertEquals(b.precision.value, Some(0.666667))
    assertEquals(b.decidedRecall.value, Some(0.666667))
    assertEquals((b.endToEndRecall.numerator, b.endToEndRecall.denominator), (2.0, 4.0))
    assertEquals(b.f1.value, Some(0.571429))
    assertEquals(
      b.unresolvedRate.value,
      Some(1.0 / 7).map(d => BigDecimal(d).setScale(6, BigDecimal.RoundingMode.HALF_EVEN).toDouble)
    )
    assertEquals((b.conflictRate.numerator, b.conflictRate.denominator), (1.0, 7.0))
    assertEquals((b.decisionCoverage.numerator, b.decisionCoverage.denominator), (5.0, 7.0))
    assert(
      b.precision.wilson95Low.exists(_ < 0.666667) && b.precision.wilson95High.exists(_ > 0.666667)
    )
  }

  test("UNSURE and unlabelled pairs are never negatives and never in a P/R denominator") {
    val base = Vector(item(Some(SAME), ACCEPTED), item(Some(DIFFERENT), REJECTED))
    val noisy = base ++ Vector(
      item(Some(UNSURE), ACCEPTED),
      item(None, ACCEPTED),
      item(Some(UNSURE), REJECTED)
    )
    val a = Metrics.block("a", base)
    val b = Metrics.block("b", noisy)
    assertEquals(b.precision, a.precision)
    assertEquals(b.endToEndRecall, a.endToEndRecall)
    assertEquals((b.unsure, b.unlabelled), (2, 1))
    assertEquals(b.confusion.find(_.prediction == ACCEPTED).map(_.unsure), Some(1))
  }

  test("a zero denominator is undefined with a reason, never 0 or 1; F1 then undefined") {
    val b = Metrics.block("empty", Vector(item(Some(UNSURE), ACCEPTED)))
    assertEquals(b.precision.value, None)
    assert(b.precision.undefined.nonEmpty)
    assertEquals(b.endToEndRecall.value, None)
    assertEquals(b.f1.value, None)
    assert(b.f1.undefined.exists(_.contains("undefined")))
    val zero =
      Metrics.block("zero", Vector(item(Some(DIFFERENT), ACCEPTED), item(Some(SAME), REJECTED)))
    assertEquals(zero.precision.value, Some(0.0))
    assertEquals(zero.f1.undefined, Some("P + R = 0"))
  }

  test("ER-5: a VERSION: note is explanatory only; the human's label stands") {
    val l = HumanLabel(
      "p",
      RESEARCHER,
      ReviewSplit.CALIBRATION,
      DIFFERENT,
      1,
      "r",
      "2026-11-09",
      "VERSION: preprint vs published article",
      "er-review-v1",
      "0" * 64,
      2
    )
    Vector(SAME, DIFFERENT, UNSURE).foreach { lab =>
      assertEquals(Labels.effectiveLabel(l.copy(label = lab)), lab)
    }
    val ls = LabelSet(ReviewSplit.CALIBRATION, "er-review-v1", "0" * 64, Vector(l), Vector.empty)
    assertEquals(Labels.versionRuleFindings(ls), Vector.empty, "no VERSION: rule exists any more")
    // a DIFFERENT row with a VERSION: note is a labelled negative, not an exclusion
    val b = Metrics.block("v", Vector(item(Some(l.label), ACCEPTED), item(Some(SAME), ACCEPTED)))
    assertEquals(b.precision.denominator, 2.0)
  }

  test("p0r3: threshold sweeps never re-band a rule-capped pair to ACCEPTED or a fixed rejection") {
    val kp = scholarchain.entityresolution.resolve.KindPolicy(
      RESEARCHER,
      "er-resolution-v1.t1.researcher",
      "t1",
      0.95,
      0.1,
      0.5,
      0.95
    )
    def rowAt(xs: Vector[EvalItem], a: Double) =
      Evaluation.sweep(xs, Vector(kp)).find(r => r.accept == a && r.reject == 0.1).get
    val capped = item(Some(SAME), UNRESOLVED).copy(scoreConfidence = Some(0.99))
    // without the flag the sweep at accept 0.5 accepts it; with the flag it never does
    assertEquals(rowAt(Vector(capped), 0.5).truePositives, 1)
    assertEquals(rowAt(Vector(capped.copy(acceptBlocked = true)), 0.5).truePositives, 0)
    val fixed = item(Some(DIFFERENT), REJECTED).copy(scoreConfidence = Some(0.99), ruleFixed = true)
    assertEquals(rowAt(Vector(fixed), 0.5).falsePositives, 0, "a rule-fixed rejection is kept")
    assertEquals(rowAt(Vector(fixed.copy(ruleFixed = false)), 0.5).falsePositives, 1)
  }

  test("per path: precision over the path's accepted pairs, recall over SAME pairs it decided") {
    val xs = Vector(
      item(Some(SAME), ACCEPTED, Some(MatchPath.EXACT_ID)),
      item(Some(DIFFERENT), ACCEPTED, Some(MatchPath.EXACT_ID)),
      item(Some(SAME), UNRESOLVED, Some(MatchPath.PROBABILISTIC)),
      item(Some(SAME), NOT_GENERATED, None, GeneratedBy.NOT_GENERATED)
    )
    val ps = Metrics.paths(xs).map(p => p.path -> p).toMap
    assertEquals(ps(MatchPath.EXACT_ID).precision.value, Some(0.5))
    assertEquals(ps(MatchPath.EXACT_ID).recall.value, Some(1.0))
    assertEquals(ps(MatchPath.PROBABILISTIC).precision.value, None)
    assertEquals(ps(MatchPath.PROBABILISTIC).recall.value, Some(0.0))
    assertEquals(ps(MatchPath.LLM_ADJUDICATED).decidedLabelled, 0)
    assertEquals(ps(MatchPath.LLM_ADJUDICATED).recall.value, None)
  }

  test("candidate-generation coverage is separate from classification on generated pairs") {
    val xs = Vector(
      item(Some(SAME), ACCEPTED),
      item(Some(SAME), NOT_GENERATED, None, GeneratedBy.NOT_GENERATED),
      item(Some(SAME), NOT_GENERATED, None, GeneratedBy.NOT_GENERATED)
    )
    val b = Metrics.block("c", xs)
    assertEquals(
      (b.candidateGenerationCoverage.numerator, b.candidateGenerationCoverage.denominator),
      (1.0, 3.0)
    )
    assertEquals(b.generatedRecall.value, Some(1.0))
    assertEquals(b.endToEndRecall.value, Some(0.333333))
  }

  test("per-stratum blocks and inverse-inclusion weighted estimates show sampling effects") {
    val xs = Vector(
      item(Some(SAME), ACCEPTED, stratum = Stratum.R_EXACT_ID, weight = 1.0),
      item(Some(DIFFERENT), ACCEPTED, stratum = Stratum.R_RANDOM, weight = 9.0)
    )
    val k = Metrics.kind(RESEARCHER, xs)
    assertEquals(k.overall.precision.value, Some(0.5))
    assertEquals(k.weighted.precision.value, Some(0.1))
    assertEquals(k.weighted.precision.wilson95Low, None)
    val byS = k.byStratum.map(b => b.scope -> b).toMap
    assertEquals(byS("RESEARCHER/R_EXACT_ID").precision.value, Some(1.0))
    assertEquals(byS("RESEARCHER/R_RANDOM").precision.value, Some(0.0))
    assertEquals(Metrics.kind(WORK, xs).overall.pairs, 0)
    assertEquals(Metrics.kind(WORK, xs).overall.precision.value, None)
  }
