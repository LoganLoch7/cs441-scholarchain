package scholarchain.entityresolution.resolve

import scholarchain.core.blocking.{AffiliationCompat, AffiliationCompatibility, CandidateSignature}

/** Module-local affiliation compatibility `er-affiliation-v1` (p0r8, ER-9; SPEC.md section 27.2).
  *
  * p0r11 (ER-9d, human ruling; SPEC.md section 27.10): affiliation comparison is implemented; its
  * influence on matching decisions is DISABLED pending a validated matching policy. Every score bin
  * contributes 0 ([[Scorer.Affiliation]]): the explicit affiliation SCORE contribution is zero.
  * Scope of that statement (records closeout E2, SPEC.md section 27.12): the invariance of
  * decisions, confidences and band selection with and without affiliations is TESTED ONLY with the
  * default adjudicator `none-unavailable` (`Adjudicator.Unavailable`). A configured LLM adjudicator
  * (`bedrock-converse`) receives the raw affiliation text of both sides in its input
  * (`AdjudicationInput.sideA` / `sideB`, the review `SideContext.affiliations`, built by the review
  * QueueBuilder from source-author raw affiliations and ORCID employments) and may use it:
  * `AFFILIATION_MATCH` is an allowed LLM reason code. No evaluated decision is affected (evaluation
  * refuses adapter runs). On the PROBABILISTIC path a COMPUTED comparison is still recorded
  * (`affiliation:er-affiliation-v1:compared`, the values and [[InfluenceDisabled]]); MISSING
  * evidence still records nothing. Affiliation comparison is NOT validated affiliation matching and
  * does not by itself satisfy the course's affiliation-compatibility requirement (an open human /
  * course decision).
  *
  * Computed for RESEARCHER pairs from the two sides' `ResearcherSignature.affiliations` with the
  * additive pure core function [[AffiliationCompatibility.compare]] (`affiliation-compat-v1`). It
  * does NOT change features-v1 or blocking-v1: the decision's recorded `features` stay exactly the
  * features-v1 map (whose own `affiliation.tokenJaccard` key is never computed in v1 and keeps that
  * meaning), and candidate generation is unchanged.
  *
  *   - `Missing` (either side has no usable affiliation): absence of evidence. No effective
  *     feature, no rule string, contributes exactly 0.
  *   - `Compared`: the best-pair Jaccard is added to the EFFECTIVE feature map (the map er-score-v1
  *     reads) under the module-local key [[Key]], which is never a features-v1 key, and the rule
  *     strings `affiliation:er-affiliation-v1:compared` and `er-affiliation:bestPairJaccard=<v>`,
  *     `er-affiliation:setJaccard=<v>` and [[InfluenceDisabled]] are recorded.
  *
  * How it participates (p0r11): er-score-v1 bins only ([[Scorer.Affiliation]]: >= 0.5, [0.2, 0.5)
  * and < 0.2), and EVERY bin contributes 0, so it never changes a score, a confidence or a band,
  * nor a rule-path decision (an LLM adjudicator's answer may still reflect the affiliation text it
  * reads, see above); the recorded `w:er-affiliation.bestPairJaccard:<bin>:+0.0` contribution only
  * shows the bin. Why the influence is disabled: affiliation-compat-v1 has documented false
  * agreements (for example "Virginia Tech" vs "University of Virginia" = {virginia, tech} vs
  * {virginia} = 0.5) and false disagreements (for example "MIT" vs "Massachusetts Institute of
  * Technology"); SPEC.md sections 27.9 and 27.10 list them. It is NOT independent evidence for the
  * common-name cap. It is not read by the exact-ID or deterministic rules: every EXACT_ID (match,
  * conflict, guard) and DETERMINISTIC decision records the score, confidence and rules computed
  * without it and no affiliation rule string (since p0r9). The authoritative-identifier rules stay
  * above it.
  *
  * Real data: under blocking-v1 every eligible researcher pair has a DBLP-mention side, and DBLP
  * mentions carry no affiliation, so every real pair is `Missing` and real decisions are unchanged.
  * No affiliation is ever transferred onto a DBLP mention here (a human decision).
  */
object AffiliationFeature:
  val Version = "er-affiliation-v1"

  /** The explicit marker that a computed comparison has no influence (p0r11, ER-9d). */
  val InfluenceDisabled = "affiliation:influence-disabled"

  /** The module-local effective feature key (not a features-v1 key). */
  val Key = "er-affiliation.bestPairJaccard"

  /** The effective features (`f` plus [[Key]] when compared) and the rule strings to record. */
  final case class Effective(features: Map[String, Double], rules: Vector[String])

  def compare(a: CandidateSignature, b: CandidateSignature): Option[AffiliationCompat] =
    (a.researcher, b.researcher) match
      case (Some(x), Some(y)) =>
        Some(AffiliationCompatibility.compare(x.affiliations, y.affiliations))
      case _ => None

  def effective(a: CandidateSignature, b: CandidateSignature, f: Map[String, Double]): Effective =
    compare(a, b) match
      case Some(AffiliationCompat.Compared(best, set, _, _, _)) =>
        Effective(
          f + (Key -> best),
          Vector(
            s"affiliation:$Version:compared",
            s"er-affiliation:bestPairJaccard=${Resolver.fmt6(best)}",
            s"er-affiliation:setJaccard=${Resolver.fmt6(set)}",
            // p0r11 (ER-9d): computed and recorded, never used to decide
            InfluenceDisabled
          )
        )
      case _ => Effective(f, Vector.empty)
