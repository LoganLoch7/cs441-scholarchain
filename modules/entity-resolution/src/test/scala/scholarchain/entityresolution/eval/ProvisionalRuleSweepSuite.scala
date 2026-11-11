package scholarchain.entityresolution.eval

import scholarchain.core.blocking.CandidateEntityKind.WORK
import scholarchain.core.enums.MatchOutcome
import scholarchain.entityresolution.resolve.{ErFixtures, MatchPath}
import scholarchain.entityresolution.resolve.ErFixtures.*
import scholarchain.entityresolution.review.*
import scholarchain.entityresolution.review.ReviewFixtures.right

/** ER-7 follow-up (code review M1): the p0r6 provisional year-and-venue rule
  * (`guard.work-provisional:year-and-venue-disagree`) forbids ACCEPTED, so `ErRun.parse` marks such
  * a decision `acceptBlocked` and a calibration sweep never re-bands it to ACCEPTED at any
  * threshold (synthetic decisions; tests only).
  */
class ProvisionalRuleSweepSuite extends munit.FunSuite:
  private val title = "Streaming Graph Sketches."
  private val authors = Vector("Ada Example" -> Vector.empty, "Bob Sample" -> Vector.empty)
  private val provisional = "guard.work-provisional:year-and-venue-disagree"

  /** A REAL p0r6 decision with the provisional rule: no identifiers, a highly similar title, the
    * years differ by one and the venues disagree (PROBABILISTIC path, UNRESOLVED).
    */
  private lazy val decided =
    val dblp = work("conf/fix/V9", title, None, authors, year = 2022)
    val oa = oaWork("W1000000099", "Streaming Graph Sketches", None, authors)
    val pair = "dblp:conf/fix/V9" -> "openalex:W1000000099"
    byRefs(
      decide(Data(Vector(dblp), Vector(oa), candidatePairs = Vector(pair)), ctx(WORK)),
      pair._1,
      pair._2
    )

  /** The EvalItem that `Evaluation.join` builds from a parsed decision (same field mapping). */
  private def itemOf(d: EvalDecision, label: ReviewLabel): EvalItem =
    EvalItem(
      d.decision.provenance.supportRef.get,
      WORK,
      Stratum.W_BLOCKED_CANDIDATE,
      ReviewSplit.CALIBRATION,
      GeneratedBy.MATCH_CANDIDATE,
      Some(label),
      Prediction.UNRESOLVED,
      Some(d.path),
      Some(d.scoreConfidence),
      1.0,
      d.idSources,
      d.acceptBlocked,
      d.ruleFixed
    )

  private def sweepRows(d: EvalDecision, label: ReviewLabel) =
    Evaluation.sweep(Vector(itemOf(d, label)), Vector(ErFixtures.workPolicy))

  test("M1: ErRun.parse marks a guard.work-provisional decision acceptBlocked") {
    val d = decided.decision
    assert(d.rulesFired.contains(provisional), d.rulesFired)
    assertEquals(d.decision, MatchOutcome.UNRESOLVED)
    assert(d.reasonCodes.contains("WORK_YEAR_AND_VENUE_DISAGREE"), d.reasonCodes)
    // the provisional rule is the ONLY accept-blocking rule on this decision
    assert(!d.rulesFired.exists(_.startsWith("guard.work-version:")), d.rulesFired)
    assert(!d.rulesFired.contains("cap.researcher.no-independent-evidence"))
    val parsed = right(ErRun.parse(d))
    assertEquals(parsed.path, MatchPath.PROBABILISTIC)
    assert(parsed.acceptBlocked, "a guard.work-provisional decision must be acceptBlocked")
    assert(!parsed.ruleFixed, "UNRESOLVED by a provisional rule is not a rule-fixed outcome")
    // control: the same decision without the provisional rule is not accept-blocked
    val plain = d.copy(rulesFired = d.rulesFired.filterNot(_ == provisional))
    assert(!right(ErRun.parse(plain)).acceptBlocked)
  }

  test("M1: a calibration sweep never re-bands a provisional-rule pair to ACCEPTED") {
    val d = decided.decision
    val parsed = right(ErRun.parse(d))
    assert(
      parsed.scoreConfidence > ErFixtures.workPolicy.reject + 0.01,
      s"precondition: a score above the lowest swept accept threshold (${parsed.scoreConfidence})"
    )
    // guarded: at EVERY swept threshold the pair stays un-accepted, labelled SAME or DIFFERENT
    Vector(ReviewLabel.SAME, ReviewLabel.DIFFERENT).foreach { label =>
      val rows = sweepRows(parsed, label)
      assert(rows.nonEmpty)
      rows.foreach { r =>
        assertEquals(r.truePositives + r.falsePositives, 0, s"$label accepted at $r")
      }
    }
    // un-guarded control: the same decision without the rule IS re-banded to ACCEPTED at a
    // threshold at or below its score confidence
    val control = right(ErRun.parse(d.copy(rulesFired = d.rulesFired.filterNot(_ == provisional))))
    val sameRows = sweepRows(control, ReviewLabel.SAME)
    assert(sameRows.exists(_.truePositives == 1), "control was never re-banded to ACCEPTED")
    val diffRows = sweepRows(control, ReviewLabel.DIFFERENT)
    assert(diffRows.exists(_.falsePositives == 1), "control was never re-banded to ACCEPTED")
  }
