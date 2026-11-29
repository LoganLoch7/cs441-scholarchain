package scholarchain.storage.load

import scala.util.control.NonFatal

import scholarchain.core.enums.{RunStepStatus, SourceType}
import scholarchain.core.id.RunId
import scholarchain.core.json.ScholarJson
import scholarchain.core.model.RunLedgerEntry
import scholarchain.core.port.{PortError, RunLedger, WriteOutcome}
import scholarchain.core.provenance.Provenance

/** How a step of THIS invocation ended. */
enum StepDisposition:
  /** The step ran in this invocation (its ledger status says how it ended). */
  case EXECUTED

  /** The ledger of THIS run already held a final entry for the step (a resumed or repeated run):
    * nothing was done and nothing was written.
    */
  case ALREADY_DONE_THIS_RUN

  /** An EARLIER run succeeded with the same content (`RunLedger.succeededWithContent`): this run
    * recorded SKIPPED_UNCHANGED naming that run and wrote nothing else.
    */
  case SKIPPED_UNCHANGED_EARLIER_RUN

object StepDisposition:
  given ScholarJson.ReadWriter[StepDisposition] =
    ScholarJson.enumReadWriter("StepDisposition", StepDisposition.values)

/** One step of a load as reported: its ledger key, the ledger status, what this invocation did, the
  * counters and the bounded failure texts. `producedBy` is the load run whose writes satisfy the
  * step: this run, or the earlier run a skipped step relies on.
  */
final case class StepReport(
    step: String,
    loadKey: String,
    contentHash: String,
    status: RunStepStatus,
    disposition: StepDisposition,
    attempt: Int,
    counts: Map[String, Long],
    retries: Int,
    failures: Vector[String],
    producedBy: RunId
):
  def done: Boolean =
    status == RunStepStatus.SUCCEEDED || status == RunStepStatus.SKIPPED_UNCHANGED

object StepReport:
  given ScholarJson.ReadWriter[Map[String, Long]] = ScholarJson.sortedMapReadWriter[Long]
  given ScholarJson.ReadWriter[StepReport] = ScholarJson.macroRW

/** What the body of a step reports. `softFailures` (for example rejected vectors) make the ledger
  * entry FAILED WITHOUT stopping the load: later steps still run and the report says so.
  */
final case class StepResult(
    counts: Map[String, Long] = Map.empty,
    retries: Int = 0,
    softFailures: Vector[String] = Vector.empty
)

/** The ledger step machine of a load (core `RunLedger` / `RunLedgerEntry` rules).
  *
  * One step is one entry `(loadRunId, step, loadKey)` with the hash of the step's input:
  *   - no entry yet, and `crossRunSkip`: when an earlier run has a SUCCEEDED entry of the same
  *     `(step, loadKey, contentHash)` the step is recorded SKIPPED_UNCHANGED (its provenance names
  *     that run) and its body does not run;
  *   - no entry yet otherwise: `begin` STARTED (attempt 1, version 1), run the body, `finish`
  *     SUCCEEDED or FAILED at version 2;
  *   - an entry of this run that is SUCCEEDED or SKIPPED_UNCHANGED: final, nothing runs
  *     (`AlreadyPresentSameContent` says nothing about the status, so the entry is always READ);
  *   - an entry of this run that is STARTED (an attempt that never reported) or FAILED: the next
  *     attempt is recorded (`attempt + 1`, STARTED, `version + 1`) and the body runs again. Every
  *     write a body makes is create-only or idempotent, so a repeated body is safe;
  *   - an entry of this run with ANOTHER content hash: the step is refused
  *     (`LEDGER_CONTENT_CONFLICT`); a run never loads two different inputs under one key.
  *
  * LIMIT OF A CROSS-RUN SKIP: the ledger proves that the content was written once; it cannot see an
  * out-of-band deletion. Forcing a rewrite is a human decision (it needs a new target).
  *
  * A failure text is `CODE: bounded detail`; it never holds a row, a payload or a provider reply.
  */
final class StepRunner(
    ledger: RunLedger,
    loadRunId: RunId,
    inputRunIds: Vector[RunId],
    supportRef: String
):
  import StepRunner.*

  private def provenance(step: String, extra: Vector[RunId]): Provenance =
    Provenance(
      SourceType.SCHOLARCHAIN,
      inputRunIds = (inputRunIds ++ extra).distinct,
      supportRef = Some(supportRef),
      step = step,
      stepVersion = StepVersion,
      runId = loadRunId
    )

  private def port[A](what: String)(r: Either[PortError, A]): Either[LoadFailure, A] =
    r.left.map(LoadFailure.ofPort(s"run ledger $what", _))

  private def report(e: RunLedgerEntry, disposition: StepDisposition): StepReport =
    StepReport(
      e.step,
      e.loadKey,
      e.contentHash,
      e.status,
      disposition,
      e.attempt,
      e.counts,
      e.retries,
      e.failures,
      // a skipped entry names the earlier run after this run's own inputs
      if e.status == RunStepStatus.SKIPPED_UNCHANGED then
        e.provenance.inputRunIds.filterNot(inputRunIds.contains).lastOption.getOrElse(loadRunId)
      else loadRunId
    )

  /** Runs one step. Left = the load stops (the entry, if one could be written, is FAILED). */
  def run(step: String, loadKey: String, contentHash: String, crossRunSkip: Boolean)(
      body: () => Either[LoadFailure, StepResult]
  ): Either[LoadFailure, StepReport] =
    port("get")(ledger.get(loadRunId, step, loadKey)).flatMap {
      case Some(e) if e.contentHash != contentHash =>
        Left(
          LoadFailure.step(
            "LEDGER_CONTENT_CONFLICT",
            s"$step $loadKey is recorded for other content in this run; nothing was written"
          )
        )
      case Some(e) if e.status.terminal && e.status != RunStepStatus.FAILED =>
        Right(report(e, StepDisposition.ALREADY_DONE_THIS_RUN))
      case Some(e) =>
        val next = e.copy(
          attempt = e.attempt + 1,
          status = RunStepStatus.STARTED,
          counts = Map.empty,
          retries = 0,
          failures = Vector.empty,
          version = e.version + 1
        )
        port("finish")(ledger.finish(next, e.version)).flatMap(execute(_, body))
      case None =>
        val earlier =
          if crossRunSkip then
            port("succeededWithContent")(ledger.succeededWithContent(step, loadKey, contentHash))
              .map(_.filter(_.runId != loadRunId))
          else Right(None)
        earlier.flatMap {
          case Some(prev) =>
            val skipped = entry(step, loadKey, contentHash, Vector(prev.runId)).copy(
              status = RunStepStatus.SKIPPED_UNCHANGED,
              counts = Map("skippedUnchanged" -> 1L)
            )
            begin(skipped).map(report(_, StepDisposition.SKIPPED_UNCHANGED_EARLIER_RUN))
          case None =>
            begin(entry(step, loadKey, contentHash, Vector.empty)).flatMap(execute(_, body))
        }
    }

  private def entry(
      step: String,
      loadKey: String,
      contentHash: String,
      extra: Vector[RunId]
  ): RunLedgerEntry =
    RunLedgerEntry(
      loadRunId,
      step,
      1,
      loadKey,
      contentHash,
      RunStepStatus.STARTED,
      Map.empty,
      0,
      Vector.empty,
      1,
      provenance(step, extra)
    )

  private def begin(e: RunLedgerEntry): Either[LoadFailure, RunLedgerEntry] =
    port("begin")(ledger.begin(e)).flatMap {
      case WriteOutcome.Created => Right(e)
      // another writer of this run created the entry between the read and the write
      case _ =>
        Left(
          LoadFailure.step(
            "LEDGER_CONCURRENT_WRITER",
            s"${e.step} ${e.loadKey} was begun by another writer of this run"
          )
        )
    }

  private def execute(
      started: RunLedgerEntry,
      body: () => Either[LoadFailure, StepResult]
  ): Either[LoadFailure, StepReport] =
    val outcome =
      try body()
      catch
        case NonFatal(e) =>
          Left(LoadFailure.step("UNEXPECTED", s"the step threw ${e.getClass.getSimpleName}"))
    outcome match
      case Right(result) =>
        val failed = result.softFailures.nonEmpty
        val done = started.copy(
          status = if failed then RunStepStatus.FAILED else RunStepStatus.SUCCEEDED,
          counts = result.counts,
          retries = result.retries,
          failures = result.softFailures.take(RunLedgerEntry.MaxFailures).map(failureText),
          version = started.version + 1
        )
        port("finish")(ledger.finish(done, started.version))
          .map(report(_, StepDisposition.EXECUTED))
      case Left(failure) =>
        val done = started.copy(
          status = RunStepStatus.FAILED,
          failures = Vector(failureText(s"${failure.code}: ${failure.detail}")),
          version = started.version + 1
        )
        // the step's own failure is what the caller sees, whatever the ledger answers
        ledger.finish(done, started.version)
        Left(failure)

object StepRunner:
  val StepVersion = "storage-loader-v1"

  def failureText(s: String): String =
    val text = LoadText.bounded(s, RunLedgerEntry.MaxFailureLength)
    if text.isBlank then "UNSPECIFIED" else text
