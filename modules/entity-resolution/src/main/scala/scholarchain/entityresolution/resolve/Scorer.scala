package scholarchain.entityresolution.resolve

import scholarchain.core.blocking.{CandidateEntityKind, Similarity}

/** One bin of a scored feature: `lo` / `hi` bounds (inclusive or not; `None` is unbounded) and the
  * points it contributes. `label` names the bin in the fired rule ID.
  */
final case class Bin(
    label: String,
    lo: Option[Double],
    loInclusive: Boolean,
    hi: Option[Double],
    hiInclusive: Boolean,
    points: Double
):
  def contains(v: Double): Boolean =
    lo.forall(l => if loInclusive then v >= l else v > l) &&
      hi.forall(h => if hiInclusive then v <= h else v < h)

object Bin:
  def eq(v: Double, points: Double): Bin = Bin(s"eq$v", Some(v), true, Some(v), true, points)
  def ge(v: Double, points: Double): Bin = Bin(s"ge$v", Some(v), true, None, false, points)
  def lt(v: Double, points: Double): Bin = Bin(s"lt$v", None, false, Some(v), false, points)
  def range(lo: Double, hi: Double, points: Double): Bin =
    Bin(s"[$lo,$hi)", Some(lo), true, Some(hi), false, points)

/** A scored feature with its bins (first containing bin wins). */
final case class FeatureRule(feature: String, bins: Vector[Bin])

/** One contribution to a score: the fired rule ID and its points. */
final case class Contribution(rule: String, points: Double)

/** The er-score-v1 result: raw score `s`, confidence `1/(1+exp(-s))` rounded HALF_EVEN to 6
  * decimals, and every contribution.
  */
final case class Score(raw: Double, confidence: Double, contributions: Vector[Contribution])

/** er-score-v1 (SPEC.md section 6): an additive points model over the PRESENT features-v1 values. A
  * missing feature contributes exactly 0 and fires no rule (neither agreement nor disagreement).
  * All weights are PROVISIONAL. Every weight other than the affiliation bins (the p0 values,
  * unchanged through p0r7, plus the p0 revision 2 coauthor and DUPLICATE-group rules) was set
  * before any label existed. The affiliation bins were chosen without opening labels in p0r8 (+0.5
  * / 0 / -0.5) and set to 0 in p0r11; both choices were made after calibration outcomes and
  * held-out exposure (records closeout E5, SPEC.md section 27.12). This states value provenance
  * only; no claim of blindness or independence is made.
  */
object Scorer:
  val Base: Double = -2.0

  val Researcher: Vector[FeatureRule] = Vector(
    FeatureRule(
      "name.jw",
      Vector(
        Bin.ge(0.97, 2.0),
        Bin.range(0.90, 0.97, 1.0),
        Bin.range(0.80, 0.90, 0.0),
        Bin.lt(0.80, -3.0)
      )
    ),
    FeatureRule("name.familyEqual", Vector(Bin.eq(1.0, 1.0), Bin.eq(0.0, -3.0))),
    FeatureRule("name.initialsCompatible", Vector(Bin.eq(1.0, 0.5), Bin.eq(0.0, -1.5))),
    FeatureRule("name.firstGivenFull", Vector(Bin.eq(1.0, 1.0), Bin.eq(0.0, -2.0))),
    FeatureRule("person.claimsWorkDoi", Vector(Bin.eq(1.0, 3.0), Bin.eq(0.0, -0.5)))
  )

  /** `coauthor.jaccard` when at least [[CoauthorSharedMin]] coauthors are shared. */
  val Coauthor: Vector[Bin] = Vector(
    Bin.ge(0.5, 3.0),
    Bin.range(0.2, 0.5, 1.5),
    Bin("(0.0,0.2)", Some(0.0), false, Some(0.2), false, 0.5),
    Bin.eq(0.0, -0.5)
  )

  /** `coauthor.jaccard` when fewer than [[CoauthorSharedMin]] coauthors are shared (or
    * `coauthor.shared` is absent): a high Jaccard over a tiny coauthor set is weak evidence, so the
    * +1.5 / +3.0 bins never apply (p0 revision 2, ER-3). +0.25 keeps maximal name agreement plus
    * one shared coauthor (s = 2.75, c = 0.939913) below the p0 researcher accept threshold 0.95.
    */
  val CoauthorSmall: Vector[Bin] = Vector(
    Bin("gt0.0", Some(0.0), false, None, false, 0.25),
    Bin.eq(0.0, -0.5)
  )

  /** The module-local affiliation feature [[AffiliationFeature.Key]] (best-pair Jaccard of
    * affiliation-compat-v1), present only when both sides have usable affiliations. p0r8 (ER-9)
    * scored it +0.5 / 0 / -0.5. Since p0r11 (ER-9d, human ruling) EVERY bin contributes 0: the
    * comparison is computed and recorded, but its influence on matching decisions is disabled
    * pending a validated matching policy (SPEC.md section 27.10). The bins stay so that the
    * recorded contribution (`w:er-affiliation.bestPairJaccard:<bin>:+0.0`) shows which bin the
    * computed value fell in.
    */
  val Affiliation: FeatureRule = FeatureRule(
    AffiliationFeature.Key,
    Vector(Bin.ge(0.5, 0.0), Bin.range(0.2, 0.5, 0.0), Bin.lt(0.2, 0.0))
  )

  /** Minimum `coauthor.shared` for the [[Coauthor]] bins. */
  val CoauthorSharedMin: Double = 2.0

  /** `work.doiEqual` with `position.absDiff` (only scored together). */
  val SameWorkPosition: Vector[Bin] =
    Vector(Bin.eq(0.0, 3.0), Bin.eq(1.0, -3.0), Bin.ge(2.0, -5.0))

  val Work: Vector[FeatureRule] = Vector(
    FeatureRule("title.exactEqual", Vector(Bin.eq(1.0, 1.0), Bin.eq(0.0, 0.0))),
    FeatureRule(
      "title.tokenJaccard",
      Vector(
        Bin.ge(0.9, 3.0),
        Bin.range(0.7, 0.9, 1.5),
        Bin.range(0.4, 0.7, -1.0),
        Bin.lt(0.4, -4.0)
      )
    ),
    FeatureRule("year.absDiff", Vector(Bin.eq(0.0, 0.5), Bin.eq(1.0, 0.0), Bin.ge(2.0, -2.0))),
    FeatureRule(
      "authors.keyJaccard",
      Vector(Bin.ge(0.8, 2.0), Bin.range(0.5, 0.8, 0.5), Bin.lt(0.5, -2.0))
    ),
    FeatureRule("authors.firstKeyEqual", Vector(Bin.eq(1.0, 0.5), Bin.eq(0.0, -0.5))),
    FeatureRule(
      "authors.countAbsDiff",
      Vector(
        Bin.eq(0.0, 0.5),
        Bin("[1.0,2.0]", Some(1.0), true, Some(2.0), true, 0.0),
        Bin.ge(3.0, -1.0)
      )
    ),
    FeatureRule(
      "venue.tokenJaccard",
      Vector(Bin.ge(0.5, 0.5), Bin.range(0.1, 0.5, 0.0), Bin.lt(0.1, -0.5))
    )
  )

  // HA18: every contribution er-score-v1 can fire is an immutable policy constant, built ONCE here
  // (rule string and points, exactly as the per-call construction built them before) and reused
  // by `score` for every decision, instead of a new rule string per decision. Weights, bins, bin
  // selection (first containing bin) and order are unchanged. These vals must stay after every
  // weight val above (object initialization order).
  private type Fired = Vector[(FeatureRule, Vector[(Bin, Contribution)])]

  // the contribution of bin `b` of `rule`: rule ID `w:<rule>:<bin label>:<signed points>`
  private def weight(rule: String, b: Bin): Contribution =
    Contribution(s"w:$rule:${b.label}:${sign(b.points)}", b.points)

  private def fired(rules: Vector[FeatureRule]): Fired =
    rules.map(r => r -> r.bins.map(b => b -> weight(r.feature, b)))

  private val ResearcherFired: Fired = fired(Researcher)
  private val AffiliationFired: Fired = fired(Vector(Affiliation))
  private val WorkFired: Fired = fired(Work)

  // coauthor.jaccard bins, the rule ID suffixed with the coauthor.shared tag
  private def tagged(bins: Vector[Bin], tag: String): Vector[(Bin, Contribution)] =
    bins.map(b => b -> Contribution(s"${weight("coauthor.jaccard", b).rule}:$tag", b.points))

  private val CoauthorFired = tagged(Coauthor, s"shared>=$CoauthorSharedMin")
  private val CoauthorSmallFired = tagged(CoauthorSmall, s"shared<$CoauthorSharedMin")

  private val SameWorkRule = "work.doiEqual=1&position.absDiff"

  // the same-work bonus withheld for a DUPLICATE DOI group (the bin is recorded with +0.0)
  private def withheld(b: Bin): Contribution =
    Contribution(s"w:$SameWorkRule:${b.label}:+0.0:doi-group-duplicate", 0.0)

  // per same-work bin: the regular contribution and the withheld-bonus form
  private val SameWorkFired: Vector[(Bin, Contribution, Contribution)] =
    SameWorkPosition.map(b => (b, weight(SameWorkRule, b), withheld(b)))

  // every constant contribution (tests: equal to the per-call formula)
  private[resolve] def constantContributions: Vector[Contribution] =
    val weights = (ResearcherFired ++ AffiliationFired ++ WorkFired).flatMap(_._2.map(_._2))
    val coauthor = (CoauthorFired ++ CoauthorSmallFired).map(_._2)
    weights ++ coauthor ++ SameWorkFired.flatMap((_, c, d) => Vector(c, d))

  private def render(rules: Vector[FeatureRule]): Vector[String] =
    rules.flatMap(r => r.bins.map(b => s"${r.feature}:${b.label}:${b.points}"))

  /** Every weight, rendered, for the policy digest. */
  def rendered: Vector[String] =
    Vector(s"base=$Base") ++ render(Researcher).map("R:" + _) ++
      render(Vector(Affiliation)).map("R:" + _) ++
      Coauthor.map(b => s"R:coauthor.jaccard[shared>=$CoauthorSharedMin]:${b.label}:${b.points}") ++
      CoauthorSmall.map(b =>
        s"R:coauthor.jaccard[shared<$CoauthorSharedMin]:${b.label}:${b.points}"
      ) ++
      SameWorkPosition.map(b => s"R:work.doiEqual=1&position.absDiff:${b.label}:${b.points}") ++
      Vector(
        "R:work.doiEqual=1&position.absDiff:eq0.0[doi-group DUPLICATE]:0.0 (bonus withheld; " +
          "penalties apply)"
      ) ++
      render(Work).map("W:" + _)

  private def sign(p: Double): String = if p >= 0 then s"+$p" else p.toString

  def sigmoid(s: Double): Double = Similarity.round6(1.0 / (1.0 + math.exp(-s)))

  /** Scores the PRESENT features. `doiGroupDuplicate`: the shared DOI's verified identifier group
    * is DUPLICATE (two DBLP works carry it), so "same DOI, same position" is not evidence of one
    * author slot and the same-work bonus is withheld, as in the deterministic rule (p0 revision 2,
    * ER-3); the position penalties still apply.
    */
  def score(
      kind: CandidateEntityKind,
      f: Map[String, Double],
      doiGroupDuplicate: Boolean = false
  ): Score =
    val contributions = Vector.newBuilder[Contribution]
    def apply(rules: Fired): Unit =
      rules.foreach { (r, bins) =>
        f.get(r.feature).foreach { v =>
          bins.find(_._1.contains(v)).foreach((_, c) => contributions += c)
        }
      }
    kind match
      case CandidateEntityKind.RESEARCHER =>
        apply(ResearcherFired)
        apply(AffiliationFired)
        f.get("coauthor.jaccard").foreach { v =>
          val big = f.get("coauthor.shared").exists(_ >= CoauthorSharedMin)
          val bins = if big then CoauthorFired else CoauthorSmallFired
          bins.find(_._1.contains(v)).foreach((_, c) => contributions += c)
        }
        if f.get("work.doiEqual").contains(1.0) then
          f.get("position.absDiff").foreach { d =>
            SameWorkFired.find(_._1.contains(d)).foreach { (b, regular, held) =>
              if doiGroupDuplicate && b.points > 0 then contributions += held
              else contributions += regular
            }
          }
      case CandidateEntityKind.WORK => apply(WorkFired)
    val cs = contributions.result()
    val raw = Similarity.round6(Base + cs.map(_.points).sum)
    Score(raw, sigmoid(raw), cs)
