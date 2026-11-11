package scholarchain.entityresolution.review

import java.nio.file.Paths

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.entityresolution.eval.Evaluation

/** Read-only label validator:
  *
  * {{{
  * ValidateLabels <queueDir> <labelsCsv> --split calibration
  * ValidateLabels <queueDir> <labelsCsv> --split held-out --freeze <freeze.json>
  *   --researcher-config <conf> --work-config <conf> --adjudicator-model <model version>
  *   --calibration-labels <csv> --calibration-report <json>
  * }}}
  *
  * Calibration: prints counts per kind (labelled, unlabelled, SAME, DIFFERENT, UNSURE) and every
  * finding. Held-out: labels are read only after [[Evaluation.verifyFreeze]] has repeated every
  * freeze precondition against the actual freeze, calibration labels and calibration report, with
  * the current policy and the running code identity; then only completeness counts (pairs,
  * labelled, unlabelled) are printed, never the label distribution, and held-out findings are only
  * counts per finding type (no row number, pair ID or cell value; ER-5, m5). Fails (nonzero exit)
  * on any finding; never writes anything. The labels path is always an argument: labels are
  * human-owned and live outside the repository.
  */
object ValidateLabels:
  final class LabelsRejected(m: String) extends RuntimeException(m)

  final case class Summary(lines: Vector[String], findings: Vector[String]):
    def ok: Boolean = findings.isEmpty

  private val HeldOutOptions = Vector(
    "--freeze",
    "--researcher-config",
    "--work-config",
    "--adjudicator-model",
    "--calibration-labels",
    "--calibration-report"
  )

  private val Known = HeldOutOptions.toSet + "--split"

  private def options(rest: Vector[String]): Either[Vector[String], Map[String, String]] =
    if rest.size % 2 != 0 then Left(Vector("every option needs a value"))
    else
      val pairs = rest.grouped(2).map(g => g(0) -> g(1)).toVector
      val names = pairs.map(_._1)
      val unknown = names.filterNot(Known)
      val dup = names.diff(names.distinct).distinct
      if unknown.nonEmpty || dup.nonEmpty then
        Left(unknown.map(u => s"unknown option $u") ++ dup.map(d => s"$d given twice"))
      else Right(pairs.toMap)

  /** Counts only: never a per-pair label. */
  def counts(ls: LabelSet, queue: LoadedQueue): Vector[String] =
    CandidateEntityKind.values.toVector.map { k =>
      val pairs = queue.pairs.count(p => p.split == ls.split && p.entityKind == k)
      val labels = ls.labels.filter(_.entityKind == k)
      def n(l: ReviewLabel) = labels.count(_.label == l)
      s"$k ${ls.split}: pairs=$pairs labelled=${labels.size} unlabelled=${pairs - labels.size} " +
        s"SAME=${n(ReviewLabel.SAME)} DIFFERENT=${n(ReviewLabel.DIFFERENT)} " +
        s"UNSURE=${n(ReviewLabel.UNSURE)}"
    } :+ s"labels file sha256=${ls.labelsFileSha256} queue=${ls.queueVersion}"

  private def rejected(fs: Vector[String]) = Summary(Vector.empty, fs)

  private def calibration(q: String, l: String): Summary =
    val r = for
      queue <- LoadedQueue.load(Paths.get(q))
      ls <- Labels.readCalibration(queue, Paths.get(l))
    yield Summary(counts(ls, queue), Vector.empty)
    r.fold(rejected, identity)

  /** Held-out: completeness counts only (pairs, labelled, unlabelled per kind). The SAME /
    * DIFFERENT / UNSURE distribution of held-out labels is never printed (SPEC.md section 13.6): it
    * is information about the held-out split that could steer policy development.
    */
  def heldOutCounts(ls: LabelSet, queue: LoadedQueue): Vector[String] =
    CandidateEntityKind.values.toVector.map { k =>
      val pairs = queue.pairs.count(p => p.split == ls.split && p.entityKind == k)
      val labelled = ls.labels.count(_.entityKind == k)
      s"$k ${ls.split}: pairs=$pairs labelled=$labelled unlabelled=${pairs - labelled} " +
        "(label distribution sealed)"
    } :+ s"labels file sha256=${ls.labelsFileSha256} queue=${ls.queueVersion}"

  /** The same lines from held-out completeness (ER-6, m-4: no label set leaves `Labels`). */
  def heldOutLines(c: HeldOutCompleteness): Vector[String] =
    c.kinds.map(k =>
      s"${k.entityKind} ${ReviewSplit.HELD_OUT}: pairs=${k.pairs} labelled=${k.labelled} " +
        s"unlabelled=${k.unlabelled} (label distribution sealed)"
    ) :+ s"labels file sha256=${c.labelsFileSha256} queue=${c.queueVersion}"

  private def heldOut(q: String, l: String, o: Map[String, String]): Summary =
    val missing = HeldOutOptions.filterNot(o.contains)
    if missing.nonEmpty then
      rejected(missing.map(m => s"held-out labels are sealed: $m is required"))
    else
      val r = for
        queue <- LoadedQueue.load(Paths.get(q))
        lps <- Evaluation.loadKinds(
          Paths.get(o("--researcher-config")),
          Paths.get(o("--work-config"))
        )
        vf <- Evaluation.verifyFreeze(
          queue,
          lps,
          o("--adjudicator-model"),
          Paths.get(o("--freeze")),
          Paths.get(o("--calibration-labels")),
          Paths.get(o("--calibration-report"))
        )
        c <- Labels.readHeldOut(queue, Paths.get(l), vf)
      yield Summary(heldOutLines(c), Vector.empty)
      r.fold(rejected, identity)

  def run(args: Vector[String]): Summary =
    args match
      case q +: l +: rest =>
        options(rest) match
          case Left(fs) => rejected(fs)
          case Right(o) =>
            o.get("--split") match
              case Some("calibration") if o.size == 1 => calibration(q, l)
              case Some("calibration") => rejected(Vector("calibration takes no freeze options"))
              case Some("held-out")    => heldOut(q, l, o)
              case _ => rejected(Vector("--split must be calibration or held-out"))
      case _ =>
        rejected(Vector("usage: ValidateLabels <queueDir> <labelsCsv> --split SPLIT [options]"))

  def main(args: Array[String]): Unit =
    val s = run(args.toVector)
    s.lines.foreach(println)
    s.findings.foreach(f => println(s"FINDING: $f"))
    if !s.ok then throw LabelsRejected(s"${s.findings.size} finding(s)")
    println("labels file valid")
