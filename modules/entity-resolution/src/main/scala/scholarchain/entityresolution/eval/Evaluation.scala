package scholarchain.entityresolution.eval

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.time.Instant

import scala.util.Try
import scala.util.control.NonFatal

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.enums.MatchOutcome
import scholarchain.core.id.{CodePointOrder, Hashing}
import scholarchain.core.json.{ScholarJson, Wire}
import scholarchain.core.model.MatchDecision
import scholarchain.core.provenance.RunManifest
import scholarchain.entityresolution.io.{Origin, RunInputs}
import scholarchain.entityresolution.resolve.*
import scholarchain.entityresolution.review.*

/** A decision with the fields the evaluation needs (parsed from its rulesFired). */
final case class EvalDecision(
    decision: MatchDecision,
    path: MatchPath,
    scoreConfidence: Double,
    idSources: Vector[String] = Vector.empty,
    /** p0r3: a rule, not a threshold, forbids ACCEPTED (common-name cap, work-version guard). */
    acceptBlocked: Boolean = false,
    /** p0r3: the outcome is fixed by a rule (`WORK_VERSION_DISTINCT`), not by a threshold. */
    ruleFixed: Boolean = false
)

/** One ER run's outputs, integrity-checked against its run report. */
final case class ErRun(
    manifest: RunManifest,
    kind: CandidateEntityKind,
    byPair: Map[String, EvalDecision]
)

object ErRun:
  private def read(p: Path): Either[String, Array[Byte]] =
    try Right(Files.readAllBytes(p))
    catch case NonFatal(e) => Left(s"$p: cannot read (${e.getClass.getSimpleName})")

  def parse(d: MatchDecision): Either[String, EvalDecision] =
    val path = d.rulesFired.collectFirst {
      case r if r.startsWith("path:") => MatchPath.values.find(_.toString == r.drop(5))
    }.flatten
    val score = d.rulesFired.collectFirst {
      case r if r.startsWith("scoreConfidence=") => r.drop(16).toDoubleOption
    }.flatten
    val sources = d.rulesFired.filter(_.startsWith("id-source:")).map(_.drop(10))
    val blocked = d.rulesFired.exists(r =>
      r == "cap.researcher.no-independent-evidence" || r.startsWith("guard.work-version:") ||
        r.startsWith("guard.work-provisional:")
    )
    val fixed = d.reasonCodes.contains("WORK_VERSION_DISTINCT")
    (path, score) match
      case (Some(p), Some(s)) => Right(EvalDecision(d, p, s, sources, blocked, fixed))
      case _ => Left(s"decision ${d.decisionId.value}: no path or scoreConfidence in rulesFired")

  def load(dir: Path): Either[Vector[String], ErRun] =
    val r = for
      reportBytes <- read(dir.resolve(RunOutputs.ReportFile))
      report <- Try(ScholarJson.read[RunReport](new String(reportBytes, UTF_8))).toEither.left
        .map(e => s"run report: ${e.getMessage}")
      _ <- report.outputs.foldLeft[Either[String, Unit]](Right(())) { (acc, o) =>
        acc.flatMap(_ =>
          read(dir.resolve(o.name)).flatMap(b =>
            Either.cond(Hashing.sha256Hex(b) == o.sha256, (), s"${o.name}: SHA-256 differs")
          )
        )
      }
      mBytes <- read(dir.resolve(RunOutputs.ManifestFile))
      mText <- RunInputs.utf8(mBytes)
      manifest <- Wire
        .decode[RunManifest](mText.stripSuffix("\n"))
        .left
        .map(fs => s"run manifest: ${fs.mkString("; ")}")
      dBytes <- read(dir.resolve(RunOutputs.part("match-decision")))
      dText <- RunInputs.utf8(dBytes)
      lines <- RunInputs.lines(dText)
      decisions <- lines.zipWithIndex.foldLeft[Either[String, Vector[EvalDecision]]](
        Right(Vector.empty)
      ) { case (acc, (l, i)) =>
        acc.flatMap(done =>
          Wire
            .decode[MatchDecision](l)
            .left
            .map(fs => s"match-decision:${i + 1}: ${fs.mkString("; ")}")
            .flatMap(d =>
              Either.cond(d.runId == manifest.runId, d, s"match-decision:${i + 1}: another run")
            )
            .flatMap(parse)
            .map(done :+ _)
        )
      }
      pairIds = decisions.flatMap(_.decision.provenance.supportRef)
      _ <- Either.cond(
        pairIds.size == decisions.size && pairIds.distinct.size == pairIds.size,
        (),
        "every decision must name one distinct candidate pair (provenance.supportRef)"
      )
    yield ErRun(
      manifest,
      report.entityKind,
      decisions.map(d => d.decision.provenance.supportRef.get -> d).toMap
    )
    r.left.map(Vector(_))

/** Representative errors: real queue pairs only, with full context; never manufactured. */
final case class ErrorCase(
    reviewPairId: String,
    entityKind: CandidateEntityKind,
    stratum: Stratum,
    generatedBy: GeneratedBy,
    label: ReviewLabel,
    uncertainty: Int,
    reviewer: String,
    notes: String,
    prediction: Prediction,
    path: Option[MatchPath] = None,
    confidence: Option[Double] = None,
    reasonCodes: Vector[String],
    rulesFired: Vector[String],
    sideA: SideContext,
    sideB: SideContext,
    evidence: Vector[Origin]
)

object ErrorCase:
  given ScholarJson.ReadWriter[ErrorCase] = ScholarJson.macroRW

final case class SweepRow(
    entityKind: CandidateEntityKind,
    accept: Double,
    reject: Double,
    truePositives: Int,
    falsePositives: Int,
    rejectedSame: Int,
    abstainedSame: Int,
    precision: Metric,
    endToEndRecall: Metric,
    f1: Metric
)

object SweepRow:
  given ScholarJson.ReadWriter[SweepRow] = ScholarJson.macroRW

final case class EvaluationReport(
    schemaVersion: String,
    split: ReviewSplit,
    datasetVersion: String,
    labelsFileSha256: String,
    reviewers: Vector[String],
    policyVersions: Vector[String],
    erRunIds: Vector[String],
    kinds: Vector[KindReport],
    falsePositives: Vector[ErrorCase],
    falseNegatives: Vector[ErrorCase],
    sweeps: Vector[SweepRow],
    notes: Vector[String],
    /** Digest of the combined policy descriptor of the evaluated ER runs (both kinds). */
    policyDigest: Option[String] = None,
    adjudicatorModelVersion: Option[String] = None,
    /** Code identity shared by every evaluated ER run (and the evaluating code). */
    code: Option[CodeIdentity] = None,
    extraIdentifiersDigest: Option[String] = None,
    /** Held-out only: SHA-256 of the freeze file, the calibration report and the acknowledgement of
      * a repeated held-out evaluation.
      */
    freezeFileSha256: Option[String] = None,
    calibrationReportSha256: Option[String] = None,
    repeatAcknowledgement: Option[String] = None,
    /** How `code.treeState` was obtained: `attested-by-caller` (never verified by the tool). */
    treeStateSource: Option[String] = None,
    /** ER-7 (ruling D): the adjudicator implementation every evaluated ER run recorded (class name
      * produced by the code, covered by the module code digest); only
      * [[AdjudicatorIdentity.UnavailableImplementation]] is accepted for the current evaluation.
      */
    adjudicatorImplementation: Option[String] = None
)

object EvaluationReport:
  /** `er-evaluation-report-v4` (ER-8, m7): ER-7 added `adjudicatorImplementation` and the
    * configuration-resource digest of the embedded code identity without a schema bump; v4 names
    * that content (and the `er-code-digest-v4` identity it embeds). Readers require exactly this
    * schema, so v1-v3 reports are refused fail closed; historical reports are never rewritten.
    */
  val Schema = "er-evaluation-report-v4"

  /** Earlier report schemas: never accepted by calibration, freeze or held-out evaluation. */
  val RetiredSchemas: Vector[String] =
    Vector("er-evaluation-report-v1", "er-evaluation-report-v2", "er-evaluation-report-v3")

  given ScholarJson.ReadWriter[EvaluationReport] = ScholarJson.macroRW

/** The freeze record file (`er-policy-freeze-v4` since ER-8, m7: the embedded code identity gained
  * the configuration-resource digest in ER-7 and the `er-code-digest-v4` method in ER-8, so v3
  * freeze files are refused fail closed; earlier forms were v1/v2): the record, the full policy
  * descriptor, the calibration report SHA-256, the code identity, the extra-identifier digest, the
  * held-out evaluation log bound to this freeze (`heldOutLog`: the absolute real path of
  * `held-out-evaluations.jsonl` in the freeze file's own directory, fixed at freeze time) and how
  * the tree state was obtained (`treeStateSource` = `attested-by-caller`).
  */
final case class FreezeFile(
    schemaVersion: String,
    record: FrozenPolicy.Record,
    descriptor: PolicyDescriptor,
    calibrationReportSha256: Option[String] = None,
    code: Option[CodeIdentity] = None,
    extraIdentifiersDigest: Option[String] = None,
    heldOutLog: Option[String] = None,
    treeStateSource: Option[String] = None
)

object FreezeFile:
  val Schema = "er-policy-freeze-v4"

  /** Earlier freeze schemas: never accepted (ER-8, m7). */
  val RetiredSchemas: Vector[String] =
    Vector("er-policy-freeze-v1", "er-policy-freeze-v2", "er-policy-freeze-v3")
  given ScholarJson.ReadWriter[FreezeFile] = ScholarJson.macroRW

/** One line of the append-only held-out evaluation log (`held-out-evaluations.jsonl` in the log
  * directory given to the held-out evaluator).
  */
final case class HeldOutLogEntry(
    schemaVersion: String,
    sequence: Int,
    queueVersion: String,
    policyVersion: String,
    policyDigest: String,
    freezeFileSha256: String,
    calibrationLabelsSha256: String,
    heldOutLabelsSha256: String,
    erRunIds: Vector[String],
    report: String,
    reportSha256: String,
    evaluatedAt: String,
    repeatAcknowledgement: Option[String] = None
)

object HeldOutLogEntry:
  val Schema = "er-held-out-evaluation-log-v1"
  val FileName = "held-out-evaluations.jsonl"
  given ScholarJson.ReadWriter[HeldOutLogEntry] = ScholarJson.macroRW

object Evaluation:
  private val ord = CodePointOrder.ordering
  val MaxErrors = 10

  /** A freeze record whose every freeze precondition was repeated against the actual files. Only
    * [[verifyFreeze]] can create one (the constructor is private to this object; ER-5, m3), and
    * [[Labels.readHeldOut]] requires one: no public way exists to mint the token that unseals
    * held-out labels.
    */
  final class VerifiedFreeze private[Evaluation] (
      val file: FreezeFile,
      val freezeFileSha256: String,
      val calibrationReportSha256: String,
      val calibrationLabels: LabelSet,
      val verified: FrozenPolicy.Verified
  )

  /** Joins queue pairs, labels and ER decisions. Fails closed when a decision's refs differ from
    * the queue pair, or the ER runs consumed other input runs than the queue.
    */
  def join(
      queue: LoadedQueue,
      labels: LabelSet,
      runs: Vector[ErRun]
  ): Either[Vector[String], Vector[EvalItem]] =
    val byKind = runs.groupBy(_.kind)
    val dupKinds = byKind.filter(_._2.size > 1).keys.toVector.map(k => s"two ER runs for $k")
    val queueRuns = queue.manifest.inputRuns.map(_.runId).sorted(using ord)
    val runErrs = runs.flatMap { r =>
      val parents = r.manifest.parentRunIds.map(_.value).sorted(using ord)
      Option.when(parents != queueRuns)(
        s"ER run ${r.manifest.runId.value} consumed ${parents.mkString(",")}, the queue " +
          s"${queueRuns.mkString(",")}"
      )
    }
    val weight = queue.manifest.strata
      .map(s => (s.entityKind, s.stratum, s.split) -> s)
      .toMap
    val labelOf = labels.labels.map(l => l.reviewPairId -> l).toMap
    val items = queue.pairs.filter(_.split == labels.split).map { p =>
      val run = byKind.get(p.entityKind).flatMap(_.headOption)
      val d = run.flatMap(_.byPair.get(p.reviewPairId))
      val refErr = d.flatMap(x =>
        Option.when(
          x.decision.sourceId.value != p.refA || x.decision.targetId.value != p.refB
        )(s"pair ${p.reviewPairId}: decision refs differ from the queue")
      )
      val missingRun = Option.when(run.isEmpty)(s"no ER run for ${p.entityKind}")
      val prediction = d match
        case Some(x) =>
          x.decision.decision match
            case MatchOutcome.ACCEPTED   => Prediction.ACCEPTED
            case MatchOutcome.REJECTED   => Prediction.REJECTED
            case MatchOutcome.UNRESOLVED => Prediction.UNRESOLVED
            case MatchOutcome.CONFLICT   => Prediction.CONFLICT
        case None =>
          if p.generatedBy == GeneratedBy.NOT_GENERATED then Prediction.NOT_GENERATED
          else Prediction.NOT_DECIDED
      val w = weight.get((p.entityKind, p.stratum, p.split)) match
        case Some(s) if s.selected > 0 => s.available.toDouble / s.selected
        case _                         => 1.0
      (
        EvalItem(
          p.reviewPairId,
          p.entityKind,
          p.stratum,
          p.split,
          p.generatedBy,
          labelOf.get(p.reviewPairId).map(_.label),
          prediction,
          d.map(_.path),
          d.map(_.scoreConfidence),
          w,
          d.map(_.idSources).getOrElse(Vector.empty),
          d.exists(_.acceptBlocked),
          d.exists(_.ruleFixed)
        ),
        refErr.toVector ++ missingRun.toVector
      )
    }
    val errs = dupKinds ++ runErrs ++ items.flatMap(_._2).distinct
    if errs.nonEmpty then Left(errs) else Right(items.map(_._1))

  def errors(
      queue: LoadedQueue,
      labels: LabelSet,
      runs: Vector[ErRun],
      items: Vector[EvalItem]
  ): (Vector[ErrorCase], Vector[ErrorCase]) =
    val labelOf = labels.labels.map(l => l.reviewPairId -> l).toMap
    val decision = runs.flatMap(_.byPair).toMap
    def ec(x: EvalItem): ErrorCase =
      val p = queue.byId(x.pairId)
      val l = labelOf(x.pairId)
      val d = decision.get(x.pairId)
      ErrorCase(
        x.pairId,
        x.kind,
        x.stratum,
        x.generatedBy,
        l.label,
        l.uncertainty,
        l.reviewer,
        l.notes,
        x.prediction,
        x.path,
        d.map(_.decision.confidence),
        d.map(_.decision.reasonCodes).getOrElse(Vector.empty),
        d.map(_.decision.rulesFired).getOrElse(Vector.empty),
        p.sideA,
        p.sideB,
        p.evidence
      )
    val sorted = items.sortBy(_.pairId)(using ord)
    val fp = sorted.filter(x => x.different && x.prediction == Prediction.ACCEPTED)
    val fnRejected = sorted.filter(x => x.same && x.prediction == Prediction.REJECTED)
    val fnOther = sorted.filter(x =>
      x.same && x.prediction != Prediction.ACCEPTED && x.prediction != Prediction.REJECTED
    )
    (fp.take(MaxErrors).map(ec), (fnRejected ++ fnOther).take(MaxErrors).map(ec))

  /** Threshold sensitivity on CALIBRATION labels: probabilistic-path pairs (PROBABILISTIC and
    * LLM_ADJUDICATED decisions, by their er-score-v1 confidence) are re-banded at each candidate
    * threshold, with the LLM band treated as UNRESOLVED (no adjudicator); every other path keeps
    * its decision. Rules are not thresholds (p0r3): a decision fixed by a rule
    * (`WORK_VERSION_DISTINCT`) keeps its outcome, and a pair a rule forbids to accept (common-name
    * cap, work-version guard) is never re-banded to ACCEPTED. A sweep never changes the policy: a
    * new threshold set needs a new version, this recorded calibration run and match-policy review.
    */
  def sweep(items: Vector[EvalItem], policies: Vector[KindPolicy]): Vector[SweepRow] =
    val grid = (1 to 99).map(_ / 100.0).toVector
    policies.flatMap { kp =>
      val xs = items.filter(x => x.kind == kp.kind && x.labelled)
      def row(a: Double, r: Double): SweepRow =
        val pred = xs.map { x =>
          val prob =
            x.path.exists(p => p == MatchPath.PROBABILISTIC || p == MatchPath.LLM_ADJUDICATED)
          val p =
            if !prob || x.ruleFixed then x.prediction
            else
              x.scoreConfidence match
                case Some(c) if c >= a && !x.acceptBlocked => Prediction.ACCEPTED
                case Some(c) if c <= r                     => Prediction.REJECTED
                case _                                     => Prediction.UNRESOLVED
          x -> p
        }
        val tp = pred.count((x, p) => x.same && p == Prediction.ACCEPTED)
        val fp = pred.count((x, p) => x.different && p == Prediction.ACCEPTED)
        val rejSame = pred.count((x, p) => x.same && p == Prediction.REJECTED)
        val same = xs.count(_.same)
        val pm = Metric.ratio(tp, tp + fp, "no ACCEPTED labelled pair")
        val rm = Metric.ratio(tp, same, "no SAME pair")
        SweepRow(kp.kind, a, r, tp, fp, rejSame, same - tp - rejSame, pm, rm, Metric.f1(pm, rm))
      grid.filter(a => a > kp.reject).map(row(_, kp.reject)) ++
        grid.filter(r => r < kp.accept).map(row(kp.accept, _))
    }

  def report(
      queue: LoadedQueue,
      labels: LabelSet,
      runs: Vector[ErRun],
      items: Vector[EvalItem],
      sweeps: Vector[SweepRow],
      notes: Vector[String]
  ): EvaluationReport =
    val (fp, fn) = errors(queue, labels, runs, items)
    EvaluationReport(
      EvaluationReport.Schema,
      labels.split,
      labels.queueVersion,
      labels.labelsFileSha256,
      labels.labels.map(_.reviewer).distinct.sorted(using ord),
      runs.map(_.manifest.parameters.getOrElse("er.policyVersion", "?")).sorted(using ord),
      runs.map(_.manifest.runId.value).sorted(using ord),
      Metrics.all(items),
      fp,
      fn,
      sweeps,
      notes ++ Vector(
        "UNSURE and unlabelled pairs are excluded from every P/R/F1 denominator and counted " +
          "separately; they are never negatives",
        "a zero denominator is reported as undefined with its reason, never as 0 or 1",
        "candidateGenerationCoverage = generated SAME / all SAME; generated* metrics are " +
          "classification on the pairs blocking generated",
        "byIdSource: EXACT_ID-path pairs by the sources asserting the matched identifier",
        s"representative errors: at most $MaxErrors false positives and $MaxErrors false " +
          "negatives, real pairs only (fewer when fewer exist)"
      )
    )

  private def writeNew(p: Path, bytes: Array[Byte]): Either[Vector[String], Path] =
    try
      Option(p.toAbsolutePath.getParent).foreach(Files.createDirectories(_))
      Files.write(p, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
      p.toFile.setWritable(false, false)
      Right(p)
    catch case NonFatal(e) => Left(Vector(s"$p: not written (${e.getClass.getSimpleName})"))

  private def readBytes(p: Path): Either[Vector[String], Array[Byte]] =
    try Right(Files.readAllBytes(p))
    catch case NonFatal(e) => Left(Vector(s"$p: cannot read (${e.getClass.getSimpleName})"))

  private def sha(p: Path): Either[Vector[String], String] = readBytes(p).map(Hashing.sha256Hex)

  def loadPolicies(r: Path, w: Path): Either[Vector[String], Vector[KindPolicy]] =
    loadKinds(r, w).map(_.map(_.policy))

  /** Both kind configuration files, loaded and checked (researcher first). */
  def loadKinds(r: Path, w: Path): Either[Vector[String], Vector[LoadedPolicy]] =
    for
      a <- LoadedPolicy.load(CandidateEntityKind.RESEARCHER, r)
      b <- LoadedPolicy.load(CandidateEntityKind.WORK, w)
    yield Vector(a, b)

  /** `er-resolution-v1.<set>` when both kinds use one threshold set. */
  def combinedVersion(ps: Vector[KindPolicy]): Either[Vector[String], String] =
    ps.map(_.thresholdSet).distinct match
      case Vector(s) if KindPolicy.isRetired(s) => Left(Vector(KindPolicy.retiredMessage(s)))
      case Vector(s)                            => Right(s"${ErVersions.Policy}.$s")
      case other => Left(Vector(s"kinds use different threshold sets: ${other.mkString(",")}"))

  private def one(runs: Vector[ErRun], key: String, what: String): Either[Vector[String], String] =
    runs.map(_.manifest.parameters.get(key)).distinct match
      case Vector(Some(m)) => Right(m)
      case other           => Left(Vector(s"ER runs disagree on (or lack) the $what: $other"))

  private def modelVersion(runs: Vector[ErRun]): Either[Vector[String], String] =
    one(runs, "er.adjudicatorModelVersion", "adjudicator")

  /** The kind policy and blocking parameters recorded in a run manifest. A run of a retired
    * threshold set (any of [[KindPolicy.RetiredThresholdSets]], any casing) is history and is
    * refused for evaluation (m6).
    */
  private def kindOf(r: ErRun): Either[Vector[String], (KindPolicy, KindBlocking)] =
    val m = r.manifest.parameters
    (for
      v <- m.get("er.policyVersion")
      s <- m.get("er.thresholdSet")
      a <- m.get("er.acceptThreshold").flatMap(_.toDoubleOption)
      j <- m.get("er.rejectThreshold").flatMap(_.toDoubleOption)
      lo <- m.get("er.llmBandMin").flatMap(_.toDoubleOption)
      hi <- m.get("er.llmBandMax").flatMap(_.toDoubleOption)
      bv <- m.get("blocking.version")
      mb <- m.get("blocking.maxBlockSize").flatMap(_.toIntOption)
      ct <- m.get("blocking.coauthorContextMaxTeamSize").flatMap(_.toIntOption)
    yield (KindPolicy(r.kind, v, s, a, j, lo, hi), KindBlocking(r.kind, bv, mb, ct)))
      .toRight(Vector(s"ER run ${r.manifest.runId.value}: manifest lacks the kind policy"))
      .flatMap { (kp, kb) =>
        Either.cond(
          !KindPolicy.isRetired(kp.thresholdSet) && !KindPolicy.isRetiredVersion(kp.policyVersion),
          (kp, kb),
          Vector(s"ER run ${r.manifest.runId.value}: ${KindPolicy.retiredMessage(kp.thresholdSet)}")
        )
      }

  /** The code identity shared by every run (codeRevision, er.treeState, the method
    * [[CodeIdentity.MethodId]] and its four digests: module, core, libraries, configuration
    * resources).
    */
  private def runsCode(runs: Vector[ErRun]): Either[Vector[String], CodeIdentity] =
    val ids = runs.map { r =>
      val p = r.manifest.parameters
      (
        r.manifest.codeRevision,
        p.get("er.treeState"),
        p.get("er.codeDigestMethod"),
        p.get("er.codeDigest"),
        p.get("er.coreCodeDigest"),
        p.get("er.libraryDigest"),
        p.get("er.configResourceDigest")
      )
    }
    ids.distinct match
      case Vector(
            (rev, Some(t), Some(CodeIdentity.MethodId), Some(d), Some(c), Some(l), Some(g))
          ) =>
        Right(CodeIdentity(rev, t, d, CodeIdentity.Method, c, l, g))
      case other =>
        Left(
          Vector(
            s"ER runs disagree on (or lack) their ${CodeIdentity.MethodId} code identity: $other"
          )
        )

  /** The running code (module, core and libraries, computed from the loaded classes) must be the
    * code recorded in `c`. The caller-supplied revision and tree state play no part here.
    */
  private def sameRunningCode(c: CodeIdentity): Either[Vector[String], Unit] =
    CodeIdentity.runningFindings(c) match
      case Vector() => Right(())
      case errs     => Left(errs)

  /** One run of each kind, each self-consistent: the kind policy and blocking parameters in its
    * manifest reproduce its `er.kindPolicyDigest` with the current code's weights and rules.
    * Returns the combined descriptor of the runs.
    */
  private def runsDescriptor(runs: Vector[ErRun]): Either[Vector[String], PolicyDescriptor] =
    val kinds = runs.map(_.kind)
    for
      _ <- Either.cond(
        kinds.sortBy(_.ordinal) == CandidateEntityKind.values.toVector,
        (),
        Vector(s"exactly one ER run per entity kind is required (got ${kinds.mkString(",")})")
      )
      _ <- runs.flatMap(llmBudgetFinding) match
        case Vector() => Right(())
        case errs     => Left(errs)
      // ER-7 (ruling D): only Adjudicator.Unavailable, identified by the code, is allowed
      _ <- runs.flatMap(r =>
        AdjudicatorIdentity.evaluationFindings(r.manifest.runId.value, r.manifest.parameters)
      ) match
        case Vector() => Right(())
        case errs     => Left(errs)
      model <- modelVersion(runs)
      parts <- runs.foldLeft[Either[Vector[String], Vector[(KindPolicy, KindBlocking)]]](
        Right(Vector.empty)
      )((acc, r) => acc.flatMap(xs => kindOf(r).map(xs :+ _)))
      _ <- runs.zip(parts).foldLeft[Either[Vector[String], Unit]](Right(())) {
        case (acc, (r, (kp, kb))) =>
          acc.flatMap(_ =>
            val want = PolicyDescriptor.of(Vector(kp), Vector(kb), model).digest
            Either.cond(
              r.manifest.parameters.get("er.kindPolicyDigest").contains(want),
              (),
              Vector(
                s"ER run ${r.manifest.runId.value}: its manifest does not reproduce its " +
                  "er.kindPolicyDigest with the current code"
              )
            )
          )
      }
    yield PolicyDescriptor.of(parts.map(_._1), parts.map(_._2), model)

  private def loadRuns(dirs: Vector[Path]): Either[Vector[String], Vector[ErRun]] =
    dirs.foldLeft[Either[Vector[String], Vector[ErRun]]](Right(Vector.empty))((acc, d) =>
      acc.flatMap(rs => ErRun.load(d).map(rs :+ _))
    )

  /** Calibration tool: reads CALIBRATION labels only (never held-out), reports metrics and sweeps
    * at the current thresholds, and writes the report create-only. The report records the combined
    * policy digest of the ER runs (one per kind), their code identity and extra-identifier digest,
    * so that a freeze can be tied to it. Returns the report and its path.
    */
  def calibrate(
      queueDir: Path,
      labelsCsv: Path,
      runDirs: Vector[Path],
      out: Path
  ): Either[Vector[String], (EvaluationReport, Path)] =
    for
      queue <- LoadedQueue.load(queueDir)
      labels <- Labels.readCalibration(queue, labelsCsv)
      runs <- loadRuns(runDirs)
      descriptor <- runsDescriptor(runs)
      code <- runsCode(runs)
      _ <- sameRunningCode(code)
      extras <- one(runs, "er.extraIdentifiersDigest", "extra-identifier digest")
      items <- join(queue, labels, runs)
      ps = runs.flatMap(r => kindOf(r).toOption.map(_._1))
      rep = report(
        queue,
        labels,
        runs,
        items,
        sweep(items, ps),
        Vector("calibration split; thresholds are PROVISIONAL until a freeze record exists")
      ).copy(
        policyDigest = Some(descriptor.digest),
        adjudicatorModelVersion = Some(descriptor.adjudicatorModelVersion),
        code = Some(code),
        extraIdentifiersDigest = Some(extras),
        treeStateSource = Some(ErVersions.TreeStateSource),
        adjudicatorImplementation = Some(AdjudicatorIdentity.UnavailableImplementation)
      )
      p <- writeNew(out, (ScholarJson.write(rep, indent = 2) + "\n").getBytes(UTF_8))
    yield (rep, p)

  private def readReport(p: Path): Either[Vector[String], (EvaluationReport, String)] =
    readBytes(p).flatMap(b =>
      Try(ScholarJson.read[EvaluationReport](new String(b, UTF_8))).toEither.left
        .map(e => Vector(s"$p: not an evaluation report (${e.getMessage})"))
        .map(_ -> Hashing.sha256Hex(b))
    )

  /** Writes the policy freeze record create-only (SPEC.md section 19, F3). Refuses unless:
    *   - the calibration labels file passes [[Labels.readCalibration]] against THIS queue and has
    *     at least one label (so neither an empty file nor a held-out file can be frozen on);
    *   - the calibration report is a CALIBRATION report of this queue version produced from exactly
    *     these labels (SHA-256), with the policy digest recomputed now from the two configuration
    *     files and the adjudicator model version;
    *   - the report's code identity is the running code.
    * The freeze binds the held-out evaluation log: `held-out-evaluations.jsonl` in the real
    * directory of `out` (recorded as `heldOutLog`). Held-out labels are never read. One freeze per
    * queue version is a human-enforced rule; the tooling enforces create-only freeze files and the
    * held-out evaluation log.
    */
  def freeze(
      queueDir: Path,
      researcherConfig: Path,
      workConfig: Path,
      adjudicatorModelVersion: String,
      calibrationLabels: Path,
      calibrationReport: Path,
      frozenAt: String,
      out: Path
  ): Either[Vector[String], FreezeFile] =
    for
      queue <- LoadedQueue.load(queueDir)
      lps <- loadKinds(researcherConfig, workConfig)
      ps = lps.map(_.policy)
      version <- combinedVersion(ps)
      _ <- Either.cond(
        Try(Instant.parse(frozenAt)).isSuccess,
        (),
        Vector("frozenAt is not an instant")
      )
      labels <- Labels.readCalibration(queue, calibrationLabels)
      _ <- Either.cond(
        labels.labels.nonEmpty,
        (),
        Vector("the calibration labels file has no label; a policy is frozen on calibration labels")
      )
      loadedReport <- readReport(calibrationReport)
      (rep, reportSha) = loadedReport
      descriptor = PolicyDescriptor.ofLoaded(lps, adjudicatorModelVersion)
      _ <- reportFindings(
        rep,
        queue,
        labels.labelsFileSha256,
        descriptor.digest,
        adjudicatorModelVersion
      ) match
        case Vector() => Right(())
        case errs     => Left(errs.map(e => s"freeze refused: $e"))
      code = rep.code.get
      _ <- sameRunningCode(code)
      log <- logOf(out)
      file = FreezeFile(
        FreezeFile.Schema,
        FrozenPolicy.Record(
          version,
          descriptor.digest,
          queue.manifest.queueVersion,
          labels.labelsFileSha256,
          frozenAt
        ),
        descriptor,
        Some(reportSha),
        Some(code),
        rep.extraIdentifiersDigest,
        Some(log.toString),
        Some(ErVersions.TreeStateSource)
      )
      _ <- writeNew(out, (ScholarJson.write(file, indent = 2) + "\n").getBytes(UTF_8))
    yield file

  /** The held-out evaluation log bound to a freeze file at `freeze`: `held-out-evaluations.jsonl`
    * in the real (symlink-resolved) directory of the freeze file. Creates that directory.
    */
  private def logOf(freeze: Path): Either[Vector[String], Path] =
    try
      val dir = Option(freeze.toAbsolutePath.normalize.getParent)
        .getOrElse(Paths.get("/"))
      Files.createDirectories(dir)
      Right(dir.toRealPath().resolve(HeldOutLogEntry.FileName))
    catch case NonFatal(e) => Left(Vector(s"$freeze: no directory (${e.getClass.getSimpleName})"))

  /** Every check freeze() makes on a calibration report (shared with [[verifyFreeze]]). */
  private def reportFindings(
      rep: EvaluationReport,
      queue: LoadedQueue,
      labelsSha: String,
      policyDigest: String,
      model: String
  ): Vector[String] =
    Vector(
      Option.when(rep.schemaVersion != EvaluationReport.Schema)(
        s"calibration report schema ${rep.schemaVersion} is not ${EvaluationReport.Schema}"
      ),
      Option.when(rep.split != ReviewSplit.CALIBRATION)("the report is not a calibration report"),
      Option.when(rep.datasetVersion != queue.manifest.queueVersion)(
        s"the report is for queue ${rep.datasetVersion}, not ${queue.manifest.queueVersion}"
      ),
      Option.when(rep.labelsFileSha256 != labelsSha)(
        "the report was not produced from this calibration labels file (SHA-256 differs)"
      ),
      Option.when(!rep.policyDigest.contains(policyDigest))(
        s"the report's policy digest ${rep.policyDigest.getOrElse("(none)")} is not the " +
          s"current policy digest $policyDigest"
      ),
      Option.when(!rep.adjudicatorModelVersion.contains(model))(
        "the report was produced with another adjudicator model version"
      ),
      // ER-7 (ruling D): the current human evaluation allows only the unavailable adjudicator
      Option.when(model != AdjudicatorIdentity.UnavailableModelVersion)(
        s"adjudicator model '$model' is not ${AdjudicatorIdentity.UnavailableModelVersion}, the " +
          "only adjudicator the current evaluation allows"
      ),
      Option.when(
        !rep.adjudicatorImplementation.contains(AdjudicatorIdentity.UnavailableImplementation)
      )(
        "the report does not record the adjudicator implementation " +
          s"${AdjudicatorIdentity.UnavailableImplementation} (produced by the code)"
      ),
      Option.when(rep.code.isEmpty || rep.extraIdentifiersDigest.isEmpty)(
        "the report lacks its code identity or extra-identifier digest"
      ),
      Option.when(rep.policyVersions.exists(KindPolicy.isRetiredVersion))(
        "the report evaluated runs of a retired threshold set (KindPolicy.RetiredThresholdSets)"
      )
    ).flatten

  /** Repeats EVERY freeze() precondition against the ACTUAL files (ER-4, Major 1), so a
    * hand-written freeze file can never unseal held-out labels:
    *   - the freeze file parses as [[FreezeFile.Schema]] (`er-policy-freeze-v4` since ER-8) and its
    *     descriptor hashes to its digest ([[readFreeze]]); its descriptor IS the current descriptor
    *     (configuration files, blocking parameters, adjudicator `model`) and its record verifies
    *     against the current policy version and digest and this queue version
    *     ([[FrozenPolicy.verify]]);
    *   - the calibration labels file has the frozen SHA-256, passes [[Labels.readCalibration]]
    *     against this queue and has at least one label;
    *   - the calibration report has the frozen SHA-256 and passes every freeze() check against
    *     those labels, the current digest and `model`, and records the freeze's code identity and
    *     extra-identifier digest;
    *   - the freeze's code identity is the running code (digest and method).
    * Held-out labels are not read here.
    */
  def verifyFreeze(
      queue: LoadedQueue,
      lps: Vector[LoadedPolicy],
      model: String,
      freezeFile: Path,
      calibrationLabels: Path,
      calibrationReport: Path
  ): Either[Vector[String], VerifiedFreeze] =
    val sealedMsg = (es: Vector[String]) => es.map(e => s"held-out labels stay sealed: $e")
    for
      ffBytes <- readBytes(freezeFile)
      ff <- readFreeze(freezeFile)
      version <- combinedVersion(lps.map(_.policy))
      descriptor = PolicyDescriptor.ofLoaded(lps, model)
      calSha <- sha(calibrationLabels)
      repSha <- sha(calibrationReport)
      _ <- Vector(
        Option.when(calSha != ff.record.calibrationLabelsSha256)(
          "the calibration labels file changed after the freeze (SHA-256 differs)"
        ),
        Option.when(!ff.calibrationReportSha256.contains(repSha))(
          "the calibration report changed after the freeze, or is another report (SHA-256 differs)"
        ),
        Option.when(ff.descriptor != descriptor)(
          "the freeze's policy descriptor is not the current policy descriptor"
        )
      ).flatten match
        case Vector() => Right(())
        case errs     => Left(sealedMsg(errs))
      labels <- Labels
        .readCalibration(queue, calibrationLabels)
        .left
        .map(_.map("calibration: " + _))
      loaded <- readReport(calibrationReport)
      (rep, _) = loaded
      _ <- (Vector(
        Option.when(labels.labels.isEmpty)(
          "the calibration labels file has no label; a policy is frozen on calibration labels"
        ),
        // ER-9c: the JVM-arguments digest is informational and never compared
        Option.when(rep.code.map(_.comparable) != ff.code.map(_.comparable))(
          "the calibration report's code identity is not the freeze's code identity"
        ),
        Option.when(rep.extraIdentifiersDigest != ff.extraIdentifiersDigest)(
          "the calibration report's extra-identifier digest is not the freeze's"
        )
      ).flatten ++ reportFindings(
        rep,
        queue,
        labels.labelsFileSha256,
        descriptor.digest,
        model
      )) match
        case Vector() => Right(())
        case errs     => Left(sealedMsg(errs))
      _ <- sameRunningCode(ff.code.get).left.map(sealedMsg)
      verified <- FrozenPolicy.verify(
        ff.record,
        version,
        descriptor.digest,
        queue.manifest.queueVersion
      )
    yield new VerifiedFreeze(ff, Hashing.sha256Hex(ffBytes), repSha, labels, verified)

  def readFreeze(p: Path): Either[Vector[String], FreezeFile] =
    Try(new String(Files.readAllBytes(p), UTF_8)).toEither.left
      .map(e => Vector(s"$p: ${e.getClass.getSimpleName}"))
      .flatMap(t =>
        Try(ScholarJson.read[FreezeFile](t)).toEither.left.map(e => Vector(s"$p: ${e.getMessage}"))
      )
      .flatMap(f =>
        Either.cond(
          f.schemaVersion == FreezeFile.Schema && f.descriptor.digest == f.record.policyDigest &&
            f.calibrationReportSha256.exists(Hashing.isHex64) && f.code.nonEmpty &&
            f.extraIdentifiersDigest.nonEmpty,
          f,
          Vector(
            s"$p: not an ${FreezeFile.Schema} record, its descriptor does not match its digest, " +
              "or it lacks the calibration report SHA-256, code identity or extra-identifier digest"
          )
        )
      )
      .flatMap(f =>
        Either.cond(
          !KindPolicy.isRetiredVersion(f.record.policyVersion) &&
            !f.descriptor.kinds.exists(k => KindPolicy.isRetired(k.thresholdSet)),
          f,
          Vector(
            s"$p: the freeze names a retired threshold set " +
              s"(${KindPolicy.RetiredThresholdSets.toVector.sorted.mkString(", ")}; any casing)"
          )
        )
      )

  /** The entries of the append-only held-out evaluation log (empty when it does not exist). */
  def readLog(logDir: Path): Either[Vector[String], Vector[HeldOutLogEntry]] =
    val f = logDir.resolve(HeldOutLogEntry.FileName)
    if !Files.exists(f) then Right(Vector.empty)
    else
      readBytes(f)
        .flatMap(b => RunInputs.utf8(b).flatMap(RunInputs.lines).left.map(e => Vector(s"$f: $e")))
        .flatMap { ls =>
          val parsed = ls.zipWithIndex.map((l, i) =>
            Try(ScholarJson.read[HeldOutLogEntry](l)).toEither.left
              .map(e => s"$f:${i + 1}: ${e.getMessage}")
              .flatMap(e =>
                Either.cond(
                  e.schemaVersion == HeldOutLogEntry.Schema && e.sequence == i + 1,
                  e,
                  s"$f:${i + 1}: wrong schema or sequence (log modified?)"
                )
              )
          )
          val errs = parsed.collect { case Left(e) => e }
          if errs.nonEmpty then Left(errs) else Right(parsed.collect { case Right(e) => e })
        }

  /** Appends one entry to the held-out log in `logDir` (the default appender of
    * [[evaluateHeldOut]]).
    */
  def appendLog(logDir: Path, e: HeldOutLogEntry): Either[Vector[String], Unit] =
    try
      Files.createDirectories(logDir)
      Files.write(
        logDir.resolve(HeldOutLogEntry.FileName),
        (ScholarJson.write(e) + "\n").getBytes(UTF_8),
        StandardOpenOption.CREATE,
        StandardOpenOption.APPEND,
        StandardOpenOption.WRITE
      )
      Right(())
    catch
      case NonFatal(x) => Left(Vector(s"evaluation log not appended (${x.getClass.getSimpleName})"))

  /** Held-out evaluator (SPEC.md sections 19.3 and 22). Refuses to read held-out labels unless:
    *   - [[verifyFreeze]] passes: every freeze() precondition is repeated against the actual freeze
    *     file, calibration labels and calibration report, with the CURRENT policy (configuration
    *     files, blocking parameters, the ER runs' adjudicator) and the running code;
    *   - every ER run (one per kind) was produced by the current kind policy from the queue's input
    *     runs, with the frozen code revision, an attested `clean` tree, the frozen code digest, the
    *     configuration's `blocking.maxBlockSize` and the frozen extra-identifier digest;
    *   - the freeze's bound log (`heldOutLog`) is `held-out-evaluations.jsonl` in the freeze file's
    *     own real directory (so a copied or moved freeze file is refused, and no caller chooses the
    *     log), and that log has no earlier held-out evaluation of this queue version, unless
    *     `acknowledgeRepeat` gives a reason (then reported prominently).
    * The report is written (create-only) BEFORE its log entry is appended, so a log entry never
    * names a missing report. If appending fails, the evaluation fails loudly and names the written,
    * unlogged report (it still counts as an evaluation; SPEC.md section 22).
    */
  def evaluateHeldOut(
      queueDir: Path,
      heldOutLabels: Path,
      freezeFile: Path,
      researcherConfig: Path,
      workConfig: Path,
      calibrationLabels: Path,
      calibrationReport: Path,
      runDirs: Vector[Path],
      out: Path,
      acknowledgeRepeat: Option[String] = None,
      evaluatedAt: () => String = () => Instant.now().toString,
      append: (Path, HeldOutLogEntry) => Either[Vector[String], Unit] = appendLog
  ): Either[Vector[String], (EvaluationReport, Path)] =
    for
      _ <- Either.cond(!Files.exists(out), (), Vector(s"$out exists; reports are create-only"))
      _ <- Either.cond(
        acknowledgeRepeat.forall(_.trim.nonEmpty),
        (),
        Vector("--acknowledge-repeat needs a non-blank reason")
      )
      queue <- LoadedQueue.load(queueDir)
      runs <- loadRuns(runDirs)
      lps <- loadKinds(researcherConfig, workConfig)
      ps = lps.map(_.policy)
      version <- combinedVersion(ps)
      model <- modelVersion(runs)
      current = PolicyDescriptor.ofLoaded(lps, model).digest
      _ <- runsMatch(runs, lps, model)
      vf <- verifyFreeze(queue, lps, model, freezeFile, calibrationLabels, calibrationReport)
      ff = vf.file
      freezeSha = vf.freezeFileSha256
      repSha = vf.calibrationReportSha256
      code = ff.code.get
      _ <- runsCodeMatch(runs, code, ff.extraIdentifiersDigest.get)
      boundLog <- boundLogOf(freezeFile, ff)
      logDir = boundLog.getParent
      log <- readLog(logDir)
      earlier = log.filter(_.queueVersion == queue.manifest.queueVersion)
      _ <- Either.cond(
        earlier.isEmpty || acknowledgeRepeat.nonEmpty,
        (),
        Vector(
          s"held-out labels stay sealed: queue ${queue.manifest.queueVersion} was already " +
            s"evaluated on held-out ${earlier.size} time(s) (log $boundLog" +
            "); a repeat needs --acknowledge-repeat <reason>"
        )
      )
      labels <- Labels.readHeldOutLabels(queue, heldOutLabels, vf)
      items <- join(queue, labels, runs)
      repeat = acknowledgeRepeat.map(r =>
        s"REPEATED HELD-OUT EVALUATION (${earlier.size} earlier for this queue version), " +
          s"acknowledged: $r"
      )
      rep = report(
        queue,
        labels,
        runs,
        items,
        Vector.empty,
        repeat.toVector ++ Vector(
          s"held-out split, evaluated at frozen policy $version digest $current " +
            s"(frozen ${ff.record.frozenAt}, calibration labels ${ff.record.calibrationLabelsSha256}" +
            s", freeze file $freezeSha)"
        )
      ).copy(
        policyDigest = Some(current),
        adjudicatorModelVersion = Some(model),
        code = Some(code),
        extraIdentifiersDigest = ff.extraIdentifiersDigest,
        freezeFileSha256 = Some(freezeSha),
        calibrationReportSha256 = Some(repSha),
        repeatAcknowledgement = repeat,
        treeStateSource = Some(ErVersions.TreeStateSource),
        adjudicatorImplementation = Some(AdjudicatorIdentity.UnavailableImplementation)
      )
      bytes = (ScholarJson.write(rep, indent = 2) + "\n").getBytes(UTF_8)
      p <- writeNew(out, bytes)
      _ <- append(
        logDir,
        HeldOutLogEntry(
          HeldOutLogEntry.Schema,
          log.size + 1,
          queue.manifest.queueVersion,
          version,
          current,
          freezeSha,
          ff.record.calibrationLabelsSha256,
          labels.labelsFileSha256,
          runs.map(_.manifest.runId.value).sorted(using ord),
          out.toAbsolutePath.normalize.toString,
          Hashing.sha256Hex(bytes),
          evaluatedAt(),
          acknowledgeRepeat
        )
      ).left.map(
        _ :+ (s"HELD-OUT REPORT $p WAS WRITTEN BUT NOT LOGGED in $boundLog: it counts as a " +
          "held-out evaluation; record it in the log by hand before any other evaluation")
      )
    yield (rep, p)

  /** The log bound to a freeze file: the freeze must record `heldOutLog`, and it must be
    * `held-out-evaluations.jsonl` in the real directory where the freeze file is now.
    */
  private def boundLogOf(freezeFile: Path, ff: FreezeFile): Either[Vector[String], Path] =
    val here =
      try Right(freezeFile.toRealPath().getParent.resolve(HeldOutLogEntry.FileName))
      catch case NonFatal(e) => Left(Vector(s"$freezeFile: ${e.getClass.getSimpleName}"))
    here.flatMap(h =>
      ff.heldOutLog match
        case None =>
          Left(Vector("held-out labels stay sealed: the freeze record names no held-out log"))
        case Some(l) if l != h.toString =>
          Left(
            Vector(
              s"held-out labels stay sealed: the freeze is bound to the log $l, but the freeze " +
                s"file is now in ${h.getParent} (a freeze file is never copied or moved)"
            )
          )
        case Some(_) => Right(h)
    )

  /** Every ER run must have been produced by the given kind configuration (digest and
    * `blocking.maxBlockSize` in its manifest).
    */
  private def runsMatch(runs: Vector[ErRun], lps: Vector[LoadedPolicy], model: String) =
    val kinds = runs.map(_.kind)
    val shape = Option.when(kinds.sortBy(_.ordinal) != CandidateEntityKind.values.toVector)(
      s"exactly one ER run per entity kind is required (got ${kinds.mkString(",")})"
    )
    val errs = shape.toVector ++ runs.flatMap { r =>
      lps.find(_.policy.kind == r.kind) match
        case None     => Vector(s"no policy for ${r.kind}")
        case Some(lp) =>
          val want = PolicyDescriptor.ofLoaded(Vector(lp), model).digest
          Vector(
            Option.when(!r.manifest.parameters.get("er.kindPolicyDigest").contains(want))(
              s"ER run ${r.manifest.runId.value} was not produced by the current ${r.kind} policy"
            ),
            Option.when(
              !r.manifest.parameters
                .get("blocking.maxBlockSize")
                .contains(lp.blocking.maxBlockSize.toString)
            )(
              s"ER run ${r.manifest.runId.value}: blocking.maxBlockSize differs from the " +
                "configuration"
            )
          ).flatten ++ llmBudgetFinding(r).toVector ++
            AdjudicatorIdentity.evaluationFindings(r.manifest.runId.value, r.manifest.parameters)
    }
    if errs.nonEmpty then Left(errs) else Right(())

  /** m-2 (ER-6): the per-run LLM budget a run recorded must be the policy constant (a run with
    * another `llmMaxPairs` decided its band pairs differently).
    */
  private def llmBudgetFinding(r: ErRun): Option[String] =
    Option.when(
      !r.manifest.parameters
        .get("er.llmMaxPairsPerRun")
        .contains(PolicyConstants.LlmMaxPairsPerRun.toString)
    )(
      s"ER run ${r.manifest.runId.value}: er.llmMaxPairsPerRun " +
        s"${r.manifest.parameters.getOrElse("er.llmMaxPairsPerRun", "missing")} is not the policy " +
        s"constant ${PolicyConstants.LlmMaxPairsPerRun}"
    )

  /** Every ER run must carry the frozen code identity (clean tree only) and extra identifiers. */
  private def runsCodeMatch(runs: Vector[ErRun], code: CodeIdentity, extras: String) =
    val errs = Option
      .when(code.treeState != "clean")(
        s"the freeze records tree state '${code.treeState}'; held-out evaluation needs a clean tree"
      )
      .toVector ++ runs.flatMap { r =>
      val m = r.manifest
      val id = m.runId.value
      Vector(
        Option.when(m.codeRevision != code.codeRevision)(
          s"ER run $id has code revision ${m.codeRevision}, the freeze ${code.codeRevision}"
        ),
        Option.when(!m.parameters.get("er.treeState").contains("clean"))(
          s"ER run $id was not produced from a clean tree"
        ),
        Option.when(!m.parameters.get("er.codeDigestMethod").contains(CodeIdentity.MethodId))(
          s"ER run $id has no ${CodeIdentity.MethodId} code identity"
        ),
        Option.when(!m.parameters.get("er.codeDigest").contains(code.moduleCodeDigest))(
          s"ER run $id was produced by other module code than the frozen code"
        ),
        Option.when(!m.parameters.get("er.coreCodeDigest").contains(code.coreCodeDigest))(
          s"ER run $id was produced by other core code than the frozen code (core normalisation, " +
            "identifier rules, features, blocking or codecs changed)"
        ),
        Option.when(!m.parameters.get("er.libraryDigest").contains(code.libraryDigest))(
          s"ER run $id was produced with other runtime libraries than the frozen code"
        ),
        Option.when(
          !m.parameters.get("er.configResourceDigest").contains(code.configResourceDigest)
        )(
          s"ER run $id was produced with other configuration resources (reference.conf / " +
            "application.*) than the frozen code"
        ),
        Option.when(!m.parameters.get("er.extraIdentifiersDigest").contains(extras))(
          s"ER run $id used other extra identifiers than the frozen calibration"
        )
      ).flatten
    }
    if errs.nonEmpty then Left(errs.map(e => s"held-out labels stay sealed: $e")) else Right(())

/** Command-line entry points of the evaluation tooling (never run on er-review-v1 without
  * human-approved labels; the labels and their exposure history are recorded separately, SPEC.md
  * section 27.12).
  */
object EvaluationMain:
  final class EvaluationFailed(m: String) extends RuntimeException(m)

  private def fail(errs: Vector[String]): Nothing =
    errs.foreach(e => Console.err.println(s"REJECTED: $e"))
    throw EvaluationFailed(s"${errs.size} finding(s)")

  private def opts(
      rest: Vector[String],
      known: Set[String]
  ): Either[Vector[String], (Map[String, String], Vector[String])] =
    def loop(
        xs: List[String],
        o: Map[String, String],
        pos: Vector[String]
    ): Either[Vector[String], (Map[String, String], Vector[String])] =
      xs match
        case Nil                               => Right((o, pos))
        case k :: v :: t if k.startsWith("--") =>
          if !known(k) then Left(Vector(s"unknown option $k"))
          else if o.contains(k) then Left(Vector(s"$k given twice"))
          else loop(t, o + (k -> v), pos)
        case k :: Nil if k.startsWith("--") => Left(Vector(s"$k needs a value"))
        case p :: t                         => loop(t, o, pos :+ p)
    loop(rest.toList, Map.empty, Vector.empty)

  private def need(o: Map[String, String], ks: Vector[String]): Either[Vector[String], Unit] =
    ks.filterNot(o.contains) match
      case Vector() => Right(())
      case missing  => Left(missing.map(k => s"$k is required"))

  /** {{{
    * calibrate <queueDir> <calibrationLabels.csv> <outReport.json> <erRunDir> <erRunDir>
    * freeze --queue DIR --researcher-config FILE --work-config FILE --adjudicator-model M
    *   --calibration-labels FILE --calibration-report FILE --frozen-at INSTANT --out FILE
    * held-out --queue DIR --held-out-labels FILE --freeze FILE --researcher-config FILE
    *   --work-config FILE --calibration-labels FILE --calibration-report FILE
    *   --out FILE [--acknowledge-repeat REASON] <erRunDir> <erRunDir>
    * (the held-out log is the one bound to the freeze file: no --log-dir)
    * }}}
    */
  def main(args: Array[String]): Unit =
    val p = (s: String) => Paths.get(s)
    args.toVector match
      case "calibrate" +: q +: l +: o +: runs if runs.nonEmpty =>
        Evaluation
          .calibrate(p(q), p(l), runs.map(p), p(o))
          .fold(fail, (_, x) => println(s"wrote $x"))
      case "freeze" +: rest =>
        val ks = Vector(
          "--queue",
          "--researcher-config",
          "--work-config",
          "--adjudicator-model",
          "--calibration-labels",
          "--calibration-report",
          "--frozen-at",
          "--out"
        )
        (for
          parsed <- opts(rest, ks.toSet)
          (o, pos) = parsed
          _ <- need(o, ks)
          _ <- Either.cond(pos.isEmpty, (), Vector("freeze takes no positional arguments"))
          f <- Evaluation.freeze(
            p(o("--queue")),
            p(o("--researcher-config")),
            p(o("--work-config")),
            o("--adjudicator-model"),
            p(o("--calibration-labels")),
            p(o("--calibration-report")),
            o("--frozen-at"),
            p(o("--out"))
          )
        yield f)
          .fold(fail, f => println(s"frozen ${f.record.policyVersion} ${f.record.policyDigest}"))
      case "held-out" +: rest =>
        val ks = Vector(
          "--queue",
          "--held-out-labels",
          "--freeze",
          "--researcher-config",
          "--work-config",
          "--calibration-labels",
          "--calibration-report",
          "--out"
        )
        (for
          parsed <- opts(rest, ks.toSet + "--acknowledge-repeat")
          (o, runs) = parsed
          _ <- need(o, ks)
          r <- Evaluation.evaluateHeldOut(
            p(o("--queue")),
            p(o("--held-out-labels")),
            p(o("--freeze")),
            p(o("--researcher-config")),
            p(o("--work-config")),
            p(o("--calibration-labels")),
            p(o("--calibration-report")),
            runs.map(p),
            p(o("--out")),
            o.get("--acknowledge-repeat")
          )
        yield r).fold(
          fail,
          (rep, x) =>
            rep.repeatAcknowledgement.foreach(a => println(s"WARNING: $a"))
            println(s"wrote $x")
        )
      case _ => fail(Vector("usage: calibrate ... | freeze ... | held-out ... (see scaladoc)"))
