package scholarchain.entityresolution.review

import java.nio.file.{Files, Path}
import java.time.{Instant, LocalDate, OffsetDateTime}

import scala.util.Try
import scala.util.control.NonFatal

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.id.Hashing
import scholarchain.core.json.ScholarJson
import scholarchain.entityresolution.io.RunInputs

/** A human label. UNSURE is its own value: it is never a negative and never DIFFERENT. */
enum ReviewLabel:
  case SAME, DIFFERENT, UNSURE

object ReviewLabel:
  given ScholarJson.ReadWriter[ReviewLabel] =
    ScholarJson.enumReadWriter("ReviewLabel", ReviewLabel.values)

/** One validated label row with its provenance (labels file SHA-256 and row number). */
final case class HumanLabel(
    reviewPairId: String,
    entityKind: CandidateEntityKind,
    split: ReviewSplit,
    label: ReviewLabel,
    uncertainty: Int,
    reviewer: String,
    reviewedAt: String,
    notes: String,
    queueVersion: String,
    labelsFileSha256: String,
    row: Int
)

/** The labels of one split read from one labels file. `unlabelled`: queue pairs of the split with
  * no label in this file (they are NOT negatives).
  */
final case class LabelSet(
    split: ReviewSplit,
    queueVersion: String,
    labelsFileSha256: String,
    labels: Vector[HumanLabel],
    unlabelled: Vector[String]
)

/** Held-out completeness of one kind: never a label value or distribution (ER-6, m-4). */
final case class HeldOutKindCount(
    entityKind: CandidateEntityKind,
    pairs: Int,
    labelled: Int,
    unlabelled: Int
)

/** What any caller may learn from a held-out labels file before the logged evaluation. */
final case class HeldOutCompleteness(
    queueVersion: String,
    labelsFileSha256: String,
    kinds: Vector[HeldOutKindCount]
)

/** A loaded, integrity-checked queue: every output digest in the manifest matches the files. */
final case class LoadedQueue(manifest: QueueManifest, pairs: Vector[ReviewPair]):
  val byId: Map[String, ReviewPair] = pairs.map(p => p.reviewPairId -> p).toMap

object LoadedQueue:
  private def read(dir: Path, name: String): Either[String, Array[Byte]] =
    try Right(Files.readAllBytes(dir.resolve(name)))
    catch case NonFatal(e) => Left(s"$name: cannot read (${e.getClass.getSimpleName})")

  def load(dir: Path): Either[Vector[String], LoadedQueue] =
    val r = for
      mBytes <- read(dir, QueueDesign.ManifestFile)
      mText <- RunInputs.utf8(mBytes)
      manifest <- Try(ScholarJson.read[QueueManifest](mText)).toEither.left.map(e =>
        s"${QueueDesign.ManifestFile}: ${e.getMessage}"
      )
      _ <- Either.cond(
        manifest.schemaVersion == QueueDesign.ManifestSchema,
        (),
        s"unsupported manifest ${manifest.schemaVersion}"
      )
      _ <- manifest.outputs.foldLeft[Either[String, Unit]](Right(())) { (acc, o) =>
        acc.flatMap(_ =>
          read(dir, o.name).flatMap(bytes =>
            Either.cond(
              Hashing.sha256Hex(bytes) == o.sha256,
              (),
              s"${o.name}: SHA-256 differs from the manifest (queue modified?)"
            )
          )
        )
      }
      qBytes <- read(dir, QueueDesign.QueueFile)
      qText <- RunInputs.utf8(qBytes)
      lines <- RunInputs.lines(qText)
      pairs <- lines.zipWithIndex.foldLeft[Either[String, Vector[ReviewPair]]](
        Right(Vector.empty)
      ) { case (acc, (l, i)) =>
        acc.flatMap(done =>
          Try(ScholarJson.read[ReviewPair](l)).toEither.left
            .map(e => s"${QueueDesign.QueueFile}:${i + 1}: ${e.getMessage}")
            .flatMap(p =>
              Either.cond(
                p.schemaVersion == QueueDesign.PairSchema &&
                  p.queueVersion == manifest.queueVersion,
                done :+ p,
                s"${QueueDesign.QueueFile}:${i + 1}: wrong schema or queue version"
              )
            )
        )
      }
      _ <- Either.cond(
        pairs.map(_.reviewPairId).distinct.size == pairs.size,
        (),
        "duplicate reviewPairId in the queue"
      )
      // p0r7 (ER-8, m1): evaluation keys the strata by (kind, stratum, split) for the sampling
      // weights; a duplicate stratum row would silently keep one of them
      strataDups = InputChecks.duplicateKeys(
        QueueDesign.ManifestFile,
        "strata entityKind/stratum/split",
        manifest.strata
      )(s => s"${s.entityKind}/${s.stratum}/${s.split}")
      _ <- Either.cond(strataDups.isEmpty, (), strataDups.mkString("; "))
    yield LoadedQueue(manifest, pairs)
    r.left.map(Vector(_))

/** Labels-file validation (SPEC.md section 13.6). Fail closed: any finding rejects the whole file.
  *
  *   - required columns: `review_pair_id` and the five label columns; other columns are ignored
  *     except `entity_kind`, which must match the queue when present;
  *   - every row names a pair of the queue AND of the requested split; unknown pair IDs, pairs of
  *     the other split and duplicate rows are rejected;
  *   - `label` blank: unlabelled (then `uncertainty` and `reviewed_at` must be blank too);
  *     otherwise exactly SAME, DIFFERENT or UNSURE, with `uncertainty` 1..3, a non-blank `reviewer`
  *     and a `reviewed_at` date (YYYY-MM-DD) or ISO-8601 date-time.
  */
object Labels:
  /** A `VERSION:` note (ER-5, work-version semantics v1, SPEC.md section 13.6): an EXPLANATORY note
    * only. It never changes or excludes the human's label: SAME = the same publication object;
    * DIFFERENT = evidenced distinct publication versions, or different works; UNSURE = insufficient
    * evidence.
    */
  val VersionNotePrefix = "VERSION:"

  /** The label metrics use: the human's label, always (ER-5 removed the rule that turned every
    * `VERSION:` row into UNSURE). Kept for API stability.
    */
  def effectiveLabel(l: HumanLabel): ReviewLabel = l.label

  /** Findings of the retired version-pair rule: always none since ER-5 (a `VERSION:` note is
    * explanatory and may accompany any label). Kept for API stability.
    */
  def versionRuleFindings(ls: LabelSet, reveal: Boolean = true): Vector[String] =
    val _ = (ls, reveal)
    Vector.empty

  /** One finding of the labels validator: its type (aggregated for held-out files, SPEC.md section
    * 13.6, m5) and its row-specific message (calibration files only).
    */
  final case class LabelFinding(kind: String, message: String)

  /** Finding types (closed list). */
  val FindingTypes: Vector[String] = Vector(
    "FILE_UNREADABLE",
    "NO_HEADER",
    "COLUMN_MISSING",
    "COLUMN_DUPLICATED",
    "CELL_COUNT",
    "UNKNOWN_PAIR",
    "OTHER_SPLIT",
    "DUPLICATE_ROW",
    "ENTITY_KIND_MISMATCH",
    "UNCERTAINTY_OR_DATE_WITHOUT_LABEL",
    "LABEL_NOT_IN_VOCABULARY",
    "UNCERTAINTY_INVALID",
    "REVIEWER_MISSING",
    "DATE_INVALID"
  )

  /** Held-out findings are reported only as counts per type: no row number, pair ID or cell value
    * of a held-out file is revealed before the authorized evaluation (m5).
    */
  def aggregate(split: ReviewSplit, fs: Vector[LabelFinding]): Vector[String] =
    FindingTypes.flatMap { t =>
      val n = fs.count(_.kind == t)
      Option.when(n > 0)(s"$split labels file: $n finding(s) of type $t")
    }

  private def dateOk(s: String): Boolean =
    Try(LocalDate.parse(s)).isSuccess || Try(Instant.parse(s)).isSuccess ||
      Try(OffsetDateTime.parse(s)).isSuccess

  /** Calibration validation with row-specific findings. HELD_OUT is refused (ER-6, m-3): held-out
    * labels are read only by [[readHeldOutLabels]] inside the logged held-out evaluation.
    */
  private[review] def validate(
      queue: LoadedQueue,
      split: ReviewSplit,
      bytes: Array[Byte]
  ): Either[Vector[String], LabelSet] =
    if split == ReviewSplit.HELD_OUT then
      Left(
        Vector(
          "held-out labels stay sealed: Labels.validate never reads HELD_OUT; held-out labels " +
            "are read only inside the logged held-out evaluation"
        )
      )
    else validateTyped(queue, split, bytes).left.map(_.map(_.message))

  private def validateTyped(
      queue: LoadedQueue,
      split: ReviewSplit,
      bytes: Array[Byte]
  ): Either[Vector[LabelFinding], LabelSet] =
    val sha = Hashing.sha256Hex(bytes)
    RunInputs.utf8(bytes).flatMap(ReviewCsv.parse) match
      case Left(e) => Left(Vector(LabelFinding("FILE_UNREADABLE", s"labels file: $e")))
      case Right(rows) if rows.isEmpty =>
        Left(Vector(LabelFinding("NO_HEADER", "labels file: no header")))
      case Right(rows) =>
        val header = rows.head.map(_.trim)
        val required = "review_pair_id" +: ReviewCsv.LabelColumns
        val missing = required.filterNot(header.contains)
        val dupCols = header.diff(header.distinct).distinct
        if missing.nonEmpty || dupCols.nonEmpty then
          Left(
            missing.map(c => LabelFinding("COLUMN_MISSING", s"labels file: column '$c' missing")) ++
              dupCols.map(c =>
                LabelFinding("COLUMN_DUPLICATED", s"labels file: column '$c' appears twice")
              )
          )
        else
          val col = header.zipWithIndex.toMap
          val errors = Vector.newBuilder[LabelFinding]
          def err(kind: String, m: String): Unit = errors += LabelFinding(kind, m)
          val labels = Vector.newBuilder[HumanLabel]
          val seen = scala.collection.mutable.Set.empty[String]
          rows.tail.zipWithIndex.foreach { (cells, i) =>
            val rowNo = i + 2
            def get(name: String): String = col.get(name).flatMap(cells.lift).getOrElse("").trim
            if cells.size != header.size && !(cells.size == 1 && cells.head.isEmpty) then
              err("CELL_COUNT", s"row $rowNo: ${cells.size} cells, header has ${header.size}")
            else if cells.size == 1 && cells.head.isEmpty then () // blank line
            else
              val id = get("review_pair_id")
              queue.byId.get(id) match
                case None => err("UNKNOWN_PAIR", s"row $rowNo: unknown review_pair_id '$id'")
                case Some(p) if p.split != split =>
                  err("OTHER_SPLIT", s"row $rowNo: pair $id belongs to ${p.split}, not $split")
                case Some(p) =>
                  if !seen.add(id) then err("DUPLICATE_ROW", s"row $rowNo: duplicate row for $id")
                  val kind = get("entity_kind")
                  if col.contains("entity_kind") && kind != p.entityKind.toString then
                    err(
                      "ENTITY_KIND_MISMATCH",
                      s"row $rowNo: entity_kind '$kind' != ${p.entityKind}"
                    )
                  val label = get("label")
                  val unc = get("uncertainty")
                  val reviewer = get("reviewer")
                  val at = get("reviewed_at")
                  if label.isEmpty then
                    if unc.nonEmpty || at.nonEmpty then
                      err(
                        "UNCERTAINTY_OR_DATE_WITHOUT_LABEL",
                        s"row $rowNo: uncertainty or reviewed_at without a label"
                      )
                  else
                    val l = ReviewLabel.values.find(_.toString == label)
                    val u = unc.toIntOption.filter(n => n >= 1 && n <= 3)
                    if l.isEmpty then
                      err(
                        "LABEL_NOT_IN_VOCABULARY",
                        s"row $rowNo: label '$label' is not SAME, DIFFERENT or UNSURE"
                      )
                    if u.isEmpty then
                      err("UNCERTAINTY_INVALID", s"row $rowNo: uncertainty must be 1, 2 or 3")
                    if reviewer.isEmpty then
                      err("REVIEWER_MISSING", s"row $rowNo: reviewer missing")
                    if !dateOk(at) then
                      err("DATE_INVALID", s"row $rowNo: reviewed_at '$at' is not a date")
                    for
                      lv <- l
                      uv <- u
                      if reviewer.nonEmpty && dateOk(at)
                    do
                      labels += HumanLabel(
                        id,
                        p.entityKind,
                        split,
                        lv,
                        uv,
                        reviewer,
                        at,
                        get("notes"),
                        queue.manifest.queueVersion,
                        sha,
                        rowNo
                      )
          }
          val errs = errors.result()
          if errs.nonEmpty then Left(errs)
          else
            val ls = labels.result()
            val labelled = ls.map(_.reviewPairId).toSet
            val unlabelled = queue.pairs
              .filter(p => p.split == split && !labelled(p.reviewPairId))
              .map(_.reviewPairId)
            Right(LabelSet(split, queue.manifest.queueVersion, sha, ls, unlabelled))

  private def readFile(path: Path): Either[Vector[String], Array[Byte]] =
    try Right(Files.readAllBytes(path))
    catch case NonFatal(e) => Left(Vector(s"$path: cannot read (${e.getClass.getSimpleName})"))

  /** Calibration labels: the only labels policy development may read. */
  def readCalibration(queue: LoadedQueue, path: Path): Either[Vector[String], LabelSet] =
    readFile(path).flatMap(validate(queue, ReviewSplit.CALIBRATION, _))

  /** Held-out validation for any caller (ER-6, m-4): after the freeze verified by
    * [[scholarchain.entityresolution.eval.Evaluation.verifyFreeze]], this returns COMPLETENESS only
    * (pairs, labelled and unlabelled per kind, and the labels-file SHA-256), never a label;
    * findings are counts per type (m5). The full held-out label set is reachable only through
    * [[readHeldOutLabels]], inside the logged held-out evaluation.
    */
  def readHeldOut(
      queue: LoadedQueue,
      path: Path,
      frozen: scholarchain.entityresolution.eval.Evaluation.VerifiedFreeze
  ): Either[Vector[String], HeldOutCompleteness] =
    readHeldOutLabels(queue, path, frozen).map { ls =>
      HeldOutCompleteness(
        ls.queueVersion,
        ls.labelsFileSha256,
        CandidateEntityKind.values.toVector.map { k =>
          val pairs = queue.pairs.count(p => p.split == ReviewSplit.HELD_OUT && p.entityKind == k)
          val labelled = ls.labels.count(_.entityKind == k)
          HeldOutKindCount(k, pairs, labelled, pairs - labelled)
        }
      )
    }

  /** The full held-out label set (ER-6, m-4): visible only inside `scholarchain.entityresolution`
    * (outside callers, such as the independent tests, cannot call it). Its only caller is
    * `Evaluation.evaluateHeldOut`, which checks the ER runs' code identity and writes the report
    * and the append-only log entry. Requires a verified freeze (ER-5, m3).
    */
  private[entityresolution] def readHeldOutLabels(
      queue: LoadedQueue,
      path: Path,
      frozen: scholarchain.entityresolution.eval.Evaluation.VerifiedFreeze
  ): Either[Vector[String], LabelSet] =
    if frozen.verified.queueVersion != queue.manifest.queueVersion ||
      frozen.calibrationLabels.queueVersion != queue.manifest.queueVersion
    then
      Left(
        Vector(
          s"frozen policy ${frozen.verified.policyVersion} was frozen for another queue version"
        )
      )
    else
      readFile(path).flatMap(b =>
        validateTyped(queue, ReviewSplit.HELD_OUT, b).left
          .map(fs => aggregate(ReviewSplit.HELD_OUT, fs))
      )

  /** A [[FrozenPolicy.Verified]] alone no longer unseals held-out labels (ER-5, m3): it only proves
    * that a record matches given digests, which any caller can supply. Always refused; kept so that
    * older callers fail closed instead of failing to compile.
    */
  def readHeldOut(
      queue: LoadedQueue,
      path: Path,
      frozen: FrozenPolicy.Verified
  ): Either[Vector[String], LabelSet] =
    val _ = (queue, path, frozen)
    Left(
      Vector(
        "held-out labels stay sealed: a FrozenPolicy.Verified does not unseal held-out labels; " +
          "only Evaluation.verifyFreeze (every freeze precondition against the actual files) does"
      )
    )

/** The frozen-policy guard of held-out labels. A policy is frozen (policy version, the digest of
  * its thresholds, weights, rules, prompt and model versions, the SHA-256 of the calibration labels
  * it was developed on, and the time) BEFORE held-out labels are read; held-out labels never feed
  * back into it. The freeze record is written create-only by `eval.PolicyFreeze`.
  */
object FrozenPolicy:
  /** The record a caller presents. */
  final case class Record(
      policyVersion: String,
      policyDigest: String,
      queueVersion: String,
      calibrationLabelsSha256: String,
      frozenAt: String
  )

  object Record:
    given ScholarJson.ReadWriter[Record] = ScholarJson.macroRW

  /** Proof that a Record was verified against the CURRENT policy; only [[verify]] can create one.
    */
  final class Verified private[FrozenPolicy] (
      val policyVersion: String,
      val policyDigest: String,
      val queueVersion: String,
      val calibrationLabelsSha256: String
  )

  /** Verifies a freeze record against the current policy (version and digest recomputed by the
    * caller from the policy in force) and the queue version. Any mismatch refuses: a policy changed
    * after the freeze cannot read held-out labels.
    */
  def verify(
      r: Record,
      currentPolicyVersion: String,
      currentPolicyDigest: String,
      queueVersion: String
  ): Either[Vector[String], Verified] =
    val errs = Vector(
      Option.when(!Hashing.isHex64(r.policyDigest))("policyDigest is not 64 lowercase hex"),
      Option.when(!Hashing.isHex64(r.calibrationLabelsSha256))(
        "calibrationLabelsSha256 is not 64 lowercase hex"
      ),
      Option.when(Try(Instant.parse(r.frozenAt)).isFailure)("frozenAt is not an ISO-8601 instant"),
      Option.when(r.policyVersion != currentPolicyVersion)(
        s"frozen policy ${r.policyVersion} is not the current policy $currentPolicyVersion"
      ),
      Option.when(r.policyDigest != currentPolicyDigest)(
        s"frozen policy digest ${r.policyDigest} != current policy digest $currentPolicyDigest " +
          "(the policy changed after the freeze)"
      ),
      Option.when(r.queueVersion != queueVersion)(
        s"frozen for queue ${r.queueVersion}, not $queueVersion"
      )
    ).flatten
    if errs.nonEmpty then Left(errs.map(e => s"held-out labels stay sealed: $e"))
    else Right(Verified(r.policyVersion, r.policyDigest, r.queueVersion, r.calibrationLabelsSha256))
