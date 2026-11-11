package scholarchain.entityresolution.eval

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.id.CodePointOrder
import scholarchain.core.json.ScholarJson
import scholarchain.entityresolution.resolve.MatchPath
import scholarchain.entityresolution.review.{GeneratedBy, ReviewLabel, ReviewSplit, Stratum}

/** The prediction for one queue pair under the evaluated policy. NOT_GENERATED: blocking did not
  * generate the pair (no decision: a candidate-generation miss). NOT_DECIDED: blocking generated it
  * but the ER run has no decision (for example a non-star pair of an oversized group).
  */
enum Prediction:
  case ACCEPTED, REJECTED, UNRESOLVED, CONFLICT, NOT_DECIDED, NOT_GENERATED

object Prediction:
  given ScholarJson.ReadWriter[Prediction] =
    ScholarJson.enumReadWriter("Prediction", Prediction.values)

/** One queue pair joined with its label (None: unlabelled) and prediction. */
final case class EvalItem(
    pairId: String,
    kind: CandidateEntityKind,
    stratum: Stratum,
    split: ReviewSplit,
    generatedBy: GeneratedBy,
    label: Option[ReviewLabel],
    prediction: Prediction,
    path: Option[MatchPath],
    scoreConfidence: Option[Double],
    weight: Double,
    /** `<SCHEME>:<source A>+<source B>` of each matched identifier (EXACT_ID decisions). */
    idSources: Vector[String] = Vector.empty,
    /** p0r3: a rule (not a threshold) forbids ACCEPTED; sweeps never re-band it to ACCEPTED. */
    acceptBlocked: Boolean = false,
    /** p0r3: the outcome is fixed by a rule; sweeps keep it. */
    ruleFixed: Boolean = false
):
  def same: Boolean = label.contains(ReviewLabel.SAME)
  def different: Boolean = label.contains(ReviewLabel.DIFFERENT)
  def labelled: Boolean = same || different
  def generated: Boolean = generatedBy != GeneratedBy.NOT_GENERATED

/** A ratio with explicit numerator and denominator. A zero denominator is `undefined` with a
  * reason, never 0 or 1. Wilson 95% bounds are given for unweighted defined ratios.
  */
final case class Metric(
    value: Option[Double] = None,
    numerator: Double,
    denominator: Double,
    undefined: Option[String] = None,
    wilson95Low: Option[Double] = None,
    wilson95High: Option[Double] = None
)

object Metric:
  given ScholarJson.ReadWriter[Metric] = ScholarJson.macroRW

  private def r6(d: Double): Double =
    BigDecimal(d).setScale(6, BigDecimal.RoundingMode.HALF_EVEN).toDouble

  def wilson(k: Double, n: Double): (Double, Double) =
    val z = 1.959963984540054
    val p = k / n
    val denom = 1 + z * z / n
    val centre = (p + z * z / (2 * n)) / denom
    val half = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / denom
    (r6(math.max(0.0, centre - half)), r6(math.min(1.0, centre + half)))

  def ratio(num: Double, den: Double, ifZero: String, withWilson: Boolean = true): Metric =
    if den == 0 then Metric(None, num, den, Some(ifZero))
    else
      val (lo, hi) = if withWilson then wilson(num, den) else (Double.NaN, Double.NaN)
      Metric(
        Some(r6(num / den)),
        num,
        den,
        None,
        Option.when(withWilson)(lo),
        Option.when(withWilson)(hi)
      )

  /** F1 = 2PR/(P+R); undefined if P or R is undefined or P + R = 0. */
  def f1(p: Metric, r: Metric): Metric =
    (p.value, r.value) match
      case (Some(x), Some(y)) if x + y > 0 =>
        Metric(Some(r6(2 * x * y / (x + y))), 2 * x * y, x + y)
      case (Some(_), Some(_)) => Metric(None, 0, 0, Some("P + R = 0"))
      case _                  =>
        Metric(
          None,
          0,
          0,
          Some(s"P or R undefined (${(p.undefined ++ r.undefined).mkString("; ")})")
        )

final case class ConfusionRow(
    prediction: Prediction,
    same: Int,
    different: Int,
    unsure: Int,
    unlabelled: Int
)

object ConfusionRow:
  given ScholarJson.ReadWriter[ConfusionRow] = ScholarJson.macroRW

/** Metrics of one scope (a kind, a kind x stratum, ...). Denominators: SAME/DIFFERENT pairs only;
  * UNSURE and unlabelled pairs are counted separately and are never negatives.
  */
final case class MetricBlock(
    scope: String,
    pairs: Int,
    same: Int,
    different: Int,
    unsure: Int,
    unlabelled: Int,
    confusion: Vector[ConfusionRow],
    truePositives: Int,
    falsePositives: Int,
    rejectedSame: Int,
    trueNegatives: Int,
    precision: Metric,
    decidedRecall: Metric,
    endToEndRecall: Metric,
    f1: Metric,
    f1Decided: Metric,
    decisionCoverage: Metric,
    unresolvedRate: Metric,
    conflictRate: Metric,
    abstentionRate: Metric,
    candidateGenerationCoverage: Metric,
    generatedPrecision: Metric,
    generatedRecall: Metric,
    generatedF1: Metric
)

object MetricBlock:
  given ScholarJson.ReadWriter[MetricBlock] = ScholarJson.macroRW

/** Metrics of one decision path: precision over the path's ACCEPTED labelled pairs, recall over the
  * SAME pairs the path decided.
  */
final case class PathBlock(
    path: MatchPath,
    decidedLabelled: Int,
    accepted: Int,
    rejected: Int,
    unresolved: Int,
    conflict: Int,
    truePositives: Int,
    falsePositives: Int,
    sameRouted: Int,
    precision: Metric,
    recall: Metric,
    f1: Metric
)

object PathBlock:
  given ScholarJson.ReadWriter[PathBlock] = ScholarJson.macroRW

/** Inverse-inclusion-probability weighted estimates (weight = available / selected per kind x
  * stratum x split).
  */
final case class WeightedBlock(precision: Metric, endToEndRecall: Metric, f1: Metric)

object WeightedBlock:
  given ScholarJson.ReadWriter[WeightedBlock] = ScholarJson.macroRW

final case class KindReport(
    entityKind: CandidateEntityKind,
    overall: MetricBlock,
    byPath: Vector[PathBlock],
    byStratum: Vector[MetricBlock],
    weighted: WeightedBlock,
    /** EXACT_ID-path pairs by the sources asserting the matched identifier (one block per
      * `<SCHEME>:<source A>+<source B>`; a pair matched on two schemes is in both blocks).
      */
    byIdSource: Vector[MetricBlock] = Vector.empty
)

object KindReport:
  given ScholarJson.ReadWriter[KindReport] = ScholarJson.macroRW

object Metrics:
  def block(scope: String, xs: Vector[EvalItem]): MetricBlock =
    def n(p: EvalItem => Boolean) = xs.count(p)
    val labelled = xs.filter(_.labelled)
    val same = labelled.count(_.same)
    val diff = labelled.count(_.different)
    val lab = labelled.size
    val tp = n(x => x.same && x.prediction == Prediction.ACCEPTED)
    val fp = n(x => x.different && x.prediction == Prediction.ACCEPTED)
    val rejSame = n(x => x.same && x.prediction == Prediction.REJECTED)
    val tn = n(x => x.different && x.prediction == Prediction.REJECTED)
    val unresolved = labelled.count(_.prediction == Prediction.UNRESOLVED)
    val conflict = labelled.count(_.prediction == Prediction.CONFLICT)
    val decided = labelled.count(x =>
      x.prediction == Prediction.ACCEPTED || x.prediction == Prediction.REJECTED
    )
    val abstained = lab - decided
    val p = Metric.ratio(tp, tp + fp, "no ACCEPTED labelled pair (TP + FP = 0)")
    val rd = Metric.ratio(tp, tp + rejSame, "no decided SAME pair (TP + REJECTED-SAME = 0)")
    val re = Metric.ratio(tp, same, "no SAME pair")
    val gen = labelled.filter(_.generated)
    val gTp = gen.count(x => x.same && x.prediction == Prediction.ACCEPTED)
    val gFp = gen.count(x => x.different && x.prediction == Prediction.ACCEPTED)
    val gSame = gen.count(_.same)
    val gp = Metric.ratio(gTp, gTp + gFp, "no ACCEPTED generated labelled pair")
    val gr = Metric.ratio(gTp, gSame, "no generated SAME pair")
    MetricBlock(
      scope = scope,
      pairs = xs.size,
      same = same,
      different = diff,
      unsure = n(_.label.contains(ReviewLabel.UNSURE)),
      unlabelled = n(_.label.isEmpty),
      confusion = Prediction.values.toVector.map(pr =>
        ConfusionRow(
          pr,
          n(x => x.prediction == pr && x.same),
          n(x => x.prediction == pr && x.different),
          n(x => x.prediction == pr && x.label.contains(ReviewLabel.UNSURE)),
          n(x => x.prediction == pr && x.label.isEmpty)
        )
      ),
      truePositives = tp,
      falsePositives = fp,
      rejectedSame = rejSame,
      trueNegatives = tn,
      precision = p,
      decidedRecall = rd,
      endToEndRecall = re,
      f1 = Metric.f1(p, re),
      f1Decided = Metric.f1(p, rd),
      decisionCoverage = Metric.ratio(decided, lab, "no SAME/DIFFERENT pair"),
      unresolvedRate = Metric.ratio(unresolved, lab, "no SAME/DIFFERENT pair"),
      conflictRate = Metric.ratio(conflict, lab, "no SAME/DIFFERENT pair"),
      abstentionRate = Metric.ratio(abstained, lab, "no SAME/DIFFERENT pair"),
      candidateGenerationCoverage =
        Metric.ratio(labelled.count(x => x.same && x.generated), same, "no SAME pair"),
      generatedPrecision = gp,
      generatedRecall = gr,
      generatedF1 = Metric.f1(gp, gr)
    )

  def paths(xs: Vector[EvalItem]): Vector[PathBlock] =
    MatchPath.values.toVector.map { path =>
      val ys = xs.filter(x => x.labelled && x.path.contains(path))
      def n(pr: Prediction) = ys.count(_.prediction == pr)
      val tp = ys.count(x => x.same && x.prediction == Prediction.ACCEPTED)
      val fp = ys.count(x => x.different && x.prediction == Prediction.ACCEPTED)
      val sameRouted = ys.count(_.same)
      val p = Metric.ratio(tp, tp + fp, s"no ACCEPTED labelled pair on $path")
      val r = Metric.ratio(tp, sameRouted, s"no SAME pair decided by $path")
      PathBlock(
        path,
        ys.size,
        n(Prediction.ACCEPTED),
        n(Prediction.REJECTED),
        n(Prediction.UNRESOLVED),
        n(Prediction.CONFLICT),
        tp,
        fp,
        sameRouted,
        p,
        r,
        Metric.f1(p, r)
      )
    }

  def weighted(xs: Vector[EvalItem]): WeightedBlock =
    val labelled = xs.filter(_.labelled)
    val tp = labelled.filter(x => x.same && x.prediction == Prediction.ACCEPTED).map(_.weight).sum
    val fp =
      labelled.filter(x => x.different && x.prediction == Prediction.ACCEPTED).map(_.weight).sum
    val same = labelled.filter(_.same).map(_.weight).sum
    val p = Metric.ratio(tp, tp + fp, "no ACCEPTED labelled pair", withWilson = false)
    val r = Metric.ratio(tp, same, "no SAME pair", withWilson = false)
    WeightedBlock(p, r, Metric.f1(p, r))

  def kind(k: CandidateEntityKind, items: Vector[EvalItem]): KindReport =
    val xs = items.filter(_.kind == k)
    KindReport(
      k,
      block(k.toString, xs),
      paths(xs),
      Stratum.values.toVector
        .filter(_.kind == k)
        .map(s => block(s"$k/$s", xs.filter(_.stratum == s))),
      weighted(xs),
      idSources(k, xs)
    )

  /** Exact-ID metrics by asserting source. */
  def idSources(k: CandidateEntityKind, xs: Vector[EvalItem]): Vector[MetricBlock] =
    val exact = xs.filter(_.path.contains(MatchPath.EXACT_ID))
    sortedIds(exact.flatMap(_.idSources).distinct).map(src =>
      block(s"$k/EXACT_ID/$src", exact.filter(_.idSources.contains(src)))
    )

  def all(items: Vector[EvalItem]): Vector[KindReport] =
    CandidateEntityKind.values.toVector.map(kind(_, items))

  def sortedIds(xs: Iterable[String]): Vector[String] =
    xs.toVector.sorted(using CodePointOrder.ordering)
