package scholarchain.storage.neptune

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.id.{Hashing, RunId}
import scholarchain.core.json.{RecordCodec, ScholarJson, Wire}
import scholarchain.core.port.{ObjectKey, ObjectStore, PortError, PutMode, WriteOutcome}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{FindingCode, ValidationFinding}

/** The two calls of a Neptune bulk-load job as the loader orchestration uses them. The live
  * implementation is [[NeptuneBulkLoadClient]]; tests use a scripted one.
  *
  *   - `start` MUST be sent at most once per call (never retried inside): a repeated request could
  *     start a second job. Right = the loader's job ID;
  *   - `status` is a read.
  */
trait BulkLoader:
  def start(request: ujson.Obj): Either[PortError, String]
  def status(loadId: String): Either[PortError, BulkLoadStatus]

object BulkLoader:
  /** Whether a failed `start` PROVES that no job was started. Only an answer in which the service
    * itself refused the request does (4xx: rejected, denied, not found, a failed condition,
    * throttled). A timeout, a transport failure, a 5xx or an unreadable 200 reply leaves the
    * outcome UNKNOWN: a job may be running.
    */
  def provesNotStarted(e: PortError): Boolean = e match
    case _: PortError.Rejected | _: PortError.AccessDenied | _: PortError.NotFound |
        _: PortError.ConditionFailed | _: PortError.Throttled =>
      true
    case _: PortError.Unavailable | _: PortError.Timeout | _: PortError.Malformed => false

/** The states of the submission journal of one prepared bulk load (see [[BulkLoadTransition]]). */
object BulkLoadPhase:
  /** Recorded BEFORE `POST /loader` is sent: from here on a job may exist. */
  val SubmitIntent = "SUBMIT_INTENT"

  /** The loader answered with a job ID (`loadId`). */
  val Submitted = "SUBMITTED"

  /** The service refused the request; NO job was started ([[BulkLoader.provesNotStarted]]). */
  val SubmitRefused = "SUBMIT_REFUSED"

  /** The request was sent and its outcome is not known; a job MAY be running. */
  val SubmitOutcomeUnknown = "SUBMIT_OUTCOME_UNKNOWN"

  /** A human confirmed that an unknown submission started no job (explicit resume option). */
  val SubmitAbandoned = "SUBMIT_ABANDONED"

  /** A status poll saw the job queued or running. */
  val InProgress = "IN_PROGRESS"

  /** The job ended `LOAD_COMPLETED`. */
  val Loaded = "LOADED"

  /** The job ended in a failure status; with `failOnError` the rows before the failure STAY. */
  val LoadFailed = "LOAD_FAILED"
  val LoadCancelled = "LOAD_CANCELLED"

  val All: Vector[String] = Vector(
    SubmitIntent,
    Submitted,
    SubmitRefused,
    SubmitOutcomeUnknown,
    SubmitAbandoned,
    InProgress,
    Loaded,
    LoadFailed,
    LoadCancelled
  )

  /** A job exists (or may exist) and has not been seen to end. */
  def jobOpen(state: String): Boolean = state == Submitted || state == InProgress

  /** No job is known to exist and none can be running: a new attempt needs no human decision. */
  def freeToSubmit(state: String): Boolean = state == SubmitRefused || state == SubmitAbandoned

  /** A job ended without loading everything: submitting again is a HUMAN decision. */
  def endedBadly(state: String): Boolean = state == LoadFailed || state == LoadCancelled

  /** The outcome of the last request is unknown: a human has to look at the cluster. */
  def unknown(state: String): Boolean = state == SubmitIntent || state == SubmitOutcomeUnknown

/** ONE RECORD OF THE SUBMISSION JOURNAL of a prepared bulk load (`neptune-bulk-load-transition-v1`;
  * storage-local). The journal is what loads know about the loader jobs of ONE GRAPH CONTENT
  * (`graphRunId`) on ONE cluster, whichever prepared files a job was given; it is the state BEYOND
  * `PREPARED_NOT_SUBMITTED`, which the (immutable) bulk-load manifest never leaves.
  *
  *   - `seq`: 1, 2, 3, ... The record `seq` is the object `transition-<seq, 4 digits>.json`,
  *     written CREATE-ONLY: of two writers only one can create a given `seq`, so the journal is
  *     append-only and totally ordered, and its last record is the state;
  *   - `state`: a [[BulkLoadPhase]] word; `attempt`: the submission attempt (1..) it belongs to;
  *   - `graphRunId`: the graph content the journal is of; `bulkLoadId`, `preparedByLoadRunId`,
  *     `sourceUri`: the prepared FILES this record's attempt is about (re-packaged files of the
  *     same graph content have another `bulkLoadId` in the same journal); `cluster`: the Neptune
  *     endpoint the job was requested from;
  *   - `loaderStatus`: the loader's RAW status word; `detail` says so when the word is one this
  *     client does not know and recorded as a failure (fail-safe);
  *   - `recordedByLoadRunId`: the load run whose invocation wrote the record (a later run may
  *     continue the journal of files an earlier run prepared); `writer`: a value unique to the
  *     writing process, so that a record another process wrote is never taken for one's own;
  *   - `loadId`: the loader's job ID, from SUBMITTED on; `loaderStatus`, the counters and
  *     `errorCodes`: what a status reply said (status words and error codes only, never a message);
  *   - `adopted`: the job ID was supplied by a human, not returned to this journal's writer;
  *   - `dryRun` is always `false`: a dry run has no journal;
  *   - `at`: the wall clock of the writer (informative; the order is `seq`).
  */
final case class BulkLoadTransition(
    seq: Int,
    state: String,
    attempt: Int,
    dryRun: Boolean,
    bulkLoadId: String,
    graphRunId: RunId,
    preparedByLoadRunId: RunId,
    recordedByLoadRunId: RunId,
    cluster: String,
    sourceUri: String,
    writer: String,
    at: String,
    loadId: Option[String] = None,
    adopted: Boolean = false,
    loaderStatus: Option[String] = None,
    totalRecords: Option[Long] = None,
    totalDuplicates: Option[Long] = None,
    parsingErrors: Option[Long] = None,
    insertErrors: Option[Long] = None,
    errorCodes: Vector[String] = Vector.empty,
    detail: Option[String] = None,
    provenance: Provenance
)

object BulkLoadTransition:
  val Schema: SchemaVersion = SchemaVersion
    .parse("neptune-bulk-load-transition-v1")
    .fold(e => throw IllegalStateException(e), identity)
  val MaxDetail = 200

  given rw: ScholarJson.ReadWriter[BulkLoadTransition] = ScholarJson.macroRW

  def validate(t: BulkLoadTransition): Vector[ValidationFinding] =
    def bad(field: String, detail: String) =
      ValidationFinding.of(FindingCode.INVARIANT_VIOLATED, field, detail)
    val b = Vector.newBuilder[ValidationFinding]
    if t.seq < 1 || t.seq > BulkLoadJournal.MaxTransitions then
      b += bad("seq", s"must be within 1..${BulkLoadJournal.MaxTransitions}")
    if !BulkLoadPhase.All.contains(t.state) then b += bad("state", "unknown state")
    if t.attempt < 1 || t.attempt > BulkLoadJournal.MaxAttempts then
      b += bad("attempt", s"must be within 1..${BulkLoadJournal.MaxAttempts}")
    if t.dryRun then b += bad("dryRun", "a dry run has no submission journal")
    if !t.bulkLoadId.startsWith(NeptuneBulkLoadManifest.IdPrefix) then
      b += bad("bulkLoadId", "is not a bulk-load ID")
    val needsId = BulkLoadPhase.jobOpen(t.state) || t.state == BulkLoadPhase.Loaded ||
      BulkLoadPhase.endedBadly(t.state)
    if needsId != t.loadId.nonEmpty then
      b += bad("loadId", "present exactly from SUBMITTED to the end of the job")
    if t.loadId.exists(!NeptuneBulkLoadClient.isLoadId(_)) then
      b += bad("loadId", "is not a loader job ID")
    if t.loaderStatus.exists(!NeptuneBulkLoadClient.isWord(_)) ||
      t.errorCodes.exists(!NeptuneBulkLoadClient.isWord(_))
    then b += bad("loaderStatus", "status words and error codes only")
    if t.detail.exists(d => d.isBlank || d.length > MaxDetail || d.exists(_.isControl)) then
      b += bad("detail", s"1..$MaxDetail printable characters")
    if t.writer.isBlank || t.writer.length > 64 || t.cluster.isBlank || t.cluster.length > 300
    then b += bad("writer", "writer and cluster are bounded, non-empty text")
    if !t.sourceUri.startsWith("s3://") then b += bad("sourceUri", "must be an s3:// prefix")
    if t.provenance.runId != t.recordedByLoadRunId then
      b += bad("provenance.runId", "must be recordedByLoadRunId")
    b ++= Provenance.validate(t.provenance, "provenance")
    b.result()

  given codec: RecordCodec[BulkLoadTransition] = RecordCodec(Schema, rw, validate)

/** The journal as read: its records in order (empty = nothing was ever submitted). */
final case class BulkLoadJournalView(transitions: Vector[(BulkLoadTransition, String)]):
  def last: Option[BulkLoadTransition] = transitions.lastOption.map(_._1)
  def state: Option[String] = last.map(_.state)
  def attempts: Int = transitions.map(_._1.attempt).maxOption.getOrElse(0)
  def nextSeq: Int = transitions.size + 1
  def loadId: Option[String] = last.flatMap(_.loadId)

/** Reads and appends the submission journal of one prepared bulk load on one cluster.
  *
  * WHERE. `directory` is a key prefix chosen by the loader: `<graph prefix>runs/<graphRunId>/
  * neptune/submission/cluster-<hex>/`, where `graphRunId` is the graph CONTENT id (a deterministic
  * id, not a load run) and `<hex>` names the cluster. So the journal belongs to the GRAPH CONTENT
  * and the TARGET, not to a load run and not to one set of prepared files: every later load of the
  * same exchange into the same cluster finds it and continues it, re-packaged files included. No
  * loader job reads it (a job's source is the CSV directory of a load run).
  *
  * HOW. Records are `transition-0001.json`, `transition-0002.json`, ... `read` gets them in order
  * until the first absent one (no listing is needed); `append` creates the next one CREATE-ONLY. An
  * existing object with other content means another writer appended first: `append` then answers
  * `Left(ConditionFailed)` and the caller must stop, never overwrite. A record with a gap before
  * it, an undecodable record or more than [[BulkLoadJournal.MaxTransitions]] records is `Malformed`
  * (fail closed).
  */
final class BulkLoadJournal(objects: ObjectStore, bucket: String, directory: String):
  import BulkLoadJournal.*

  private def key(seq: Int): Either[PortError, ObjectKey] =
    ObjectKey
      .of(bucket, f"$directory$FilePrefix$seq%04d.json")
      .left
      .map(e => PortError.Rejected("INVALID_OBJECT_KEY", e))

  def read(): Either[PortError, BulkLoadJournalView] =
    def loop(
        seq: Int,
        acc: Vector[(BulkLoadTransition, String)]
    ): Either[PortError, BulkLoadJournalView] =
      if seq > MaxTransitions + 1 then
        Left(PortError.Malformed("the bulk-load journal is longer than its bound"))
      else
        key(seq).flatMap(k => objects.get(k, MaxRecordBytes).map(_.map(k -> _))).flatMap {
          case None             => Right(BulkLoadJournalView(acc))
          case Some((k, bytes)) =>
            Wire.decode[BulkLoadTransition](new String(bytes, UTF_8).stripSuffix("\n")) match
              case Right(t) if t.seq == seq => loop(seq + 1, acc :+ (t -> k.s3Uri))
              case _                        =>
                Left(PortError.Malformed(s"bulk-load journal record $seq is not readable"))
        }
    loop(1, Vector.empty)

  /** Appends `t` (whose `seq` must be the next one); Right = the `s3://` URI of the new record. */
  def append(t: BulkLoadTransition): Either[PortError, String] =
    for
      line <- Wire.encode(t).left.map(PortError.rejected)
      k <- key(t.seq)
      outcome <- objects.put(k, (line + "\n").getBytes(UTF_8), ContentType, PutMode.CreateOnly)
      uri <- outcome match
        case WriteOutcome.ConflictDifferentContent(_) =>
          Left(
            PortError.ConditionFailed(
              s"bulk-load journal record ${t.seq} was written by another writer"
            )
          )
        case _ => Right(k.s3Uri)
    yield uri

object BulkLoadJournal:
  val FilePrefix = "transition-"
  val ContentType = "application/json"

  /** Bound of one journal: three attempts with their polls' state changes fit many times over. */
  val MaxTransitions = 64

  /** Submission attempts of one set of files on one cluster, ever. */
  val MaxAttempts = 3
  val MaxRecordBytes: Long = 64L * 1024L

  /** The journal sub-directory of a cluster: 16 hex of its endpoint (a key cannot hold `:`). */
  def clusterSegment(cluster: String): String =
    "cluster-" + Hashing.digest("neptune-bulk-load-cluster", cluster).take(16)
