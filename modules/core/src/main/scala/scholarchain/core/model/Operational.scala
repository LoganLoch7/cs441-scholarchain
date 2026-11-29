package scholarchain.core.model

import scholarchain.core.enums.RunStepStatus
import scholarchain.core.id.{Hashing, RunId}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.port.ObjectKey
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.ValidationFinding

/** One step of a load run in the run ledger (storage loader; `run-ledger-entry-v1`).
  *
  *   - Key: `(runId, step, loadKey)`. `runId` is the LOAD run; `step` a dotted step name (for
  *     example `storage.load.neptune`); `loadKey` names what is loaded (for example a table name).
  *   - `contentHash` (`sha256:<hex>`) is the hash of the loaded input, so a later run over
  *     identical content (found with `RunLedger.succeededWithContent`, any run) may record
  *     SKIPPED_UNCHANGED.
  *   - `version` is the optimistic-concurrency version (>= 1; `RunLedger.finish` replaces an entry
  *     only at the expected version); `attempt` counts from 1.
  *   - `counts` are named non-negative counters (for example `rowsLoaded`); `failures` are bounded
  *     failure codes / messages WITHOUT payloads, provider response bodies or secrets.
  *   - `provenance.runId == runId`, and `provenance.inputRunIds` names the runs whose output is
  *     loaded (the converter run and the source export run), so a load traces to its sources.
  */
final case class RunLedgerEntry(
    runId: RunId,
    step: String,
    attempt: Int,
    loadKey: String,
    contentHash: String,
    status: RunStepStatus,
    counts: Map[String, Long],
    retries: Int,
    failures: Vector[String],
    version: Long,
    provenance: Provenance
)

object RunLedgerEntry:
  val MaxFailures = 20
  val MaxFailureLength = 512
  val MaxCounts = 64

  /** Bounds of the key parts (ASCII, so characters = bytes). They keep every derived store key
    * below the DynamoDB key limits (partition key <= 2048 bytes, sort key <= 1024 bytes; AWS
    * documentation fact sheet 2026-11-28, section 3): [[sortKey]] is at most 128 + 1 + 512 = 641
    * bytes and [[contentKey]] at most 641 + 1 + 71 = 713 bytes.
    */
  val MaxStepLength = 128
  val MaxLoadKeyLength = 512
  private val LoadKey = "[A-Za-z0-9._:/=-]{1,512}".r

  /** Separator of the derived keys; it occurs in neither a step name nor a load key. */
  val KeySeparator = "|"

  /** Left unless `step` and `loadKey` are valid key parts: `step` a dotted step name of at most
    * [[MaxStepLength]] characters, `loadKey` 1..[[MaxLoadKeyLength]] characters of
    * `[A-Za-z0-9._:/=-]`. [[sortKey]] and [[contentKey]] concatenate their arguments WITHOUT
    * checking them, so a LOOKUP with a raw caller string that contains the separator, or exceeds a
    * bound, could alias another entry's key or exceed the store's key limit. Every adapter and fake
    * therefore calls this (through `RunLedger.checkLookup` / `checkContentLookup`) on every lookup
    * before deriving a key. Error texts never repeat the input.
    */
  def checkKeyParts(step: String, loadKey: String): Either[String, Unit] =
    if step.length > MaxStepLength || !Provenance.isStep(step) then
      Left(s"step is not a dotted step name of at most $MaxStepLength characters")
    else if !LoadKey.matches(loadKey) then
      Left(s"loadKey is not 1..$MaxLoadKeyLength characters of [A-Za-z0-9._:/=-]")
    else Right(())

  /** [[checkKeyParts]] plus `contentHash` = `sha256:<64 lowercase hex>`. */
  def checkContentKeyParts(
      step: String,
      loadKey: String,
      contentHash: String
  ): Either[String, Unit] =
    checkKeyParts(step, loadKey).flatMap { _ =>
      if contentHash.startsWith("sha256:") && Hashing.isHex64(contentHash.drop(7)) then Right(())
      else Left("contentHash is not sha256:<64 lowercase hex>")
    }

  /** THE derived sort key of an entry under its partition key `runId`: `<step>|<loadKey>`.
    * Unambiguous (the separator is outside both grammars) and at most 641 bytes FOR VALID PARTS:
    * the arguments are not checked here, so call [[checkKeyParts]] first unless they come from a
    * validated [[RunLedgerEntry]]. Adapters and fakes use this function, never their own
    * concatenation.
    */
  def sortKey(step: String, loadKey: String): String = s"$step$KeySeparator$loadKey"

  /** THE derived lookup key of `RunLedger.succeededWithContent`: `<step>|<loadKey>|<contentHash>`,
    * at most 713 bytes for valid parts (call [[checkContentKeyParts]] first on a lookup).
    */
  def contentKey(step: String, loadKey: String, contentHash: String): String =
    s"$step$KeySeparator$loadKey$KeySeparator$contentHash"

  given ScholarJson.ReadWriter[Map[String, Long]] = ScholarJson.sortedMapReadWriter[Long]
  given rw: ScholarJson.ReadWriter[RunLedgerEntry] = ScholarJson.macroRW

  def validate(e: RunLedgerEntry): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if !Provenance.isStep(e.step) then b += Checks.invariant("step", "is not a dotted step name")
    if e.step.length > MaxStepLength then
      b += Checks.invariant("step", s"longer than $MaxStepLength characters")
    if e.attempt < 1 then b += Checks.invariant("attempt", "must be >= 1")
    if !LoadKey.matches(e.loadKey) then
      b += Checks.invariant("loadKey", "must be 1..512 characters of [A-Za-z0-9._:/=-]")
    if !(e.contentHash.startsWith("sha256:") && Hashing.isHex64(e.contentHash.drop(7))) then
      b += Checks.invariant("contentHash", "is not sha256:<64 lowercase hex>")
    if e.counts.size > MaxCounts then b += Checks.invariant("counts", s"> $MaxCounts counters")
    e.counts.foreach { (k, n) =>
      if !Provenance.isLabel(k) then b += Checks.invariant("counts", "a counter name is no label")
      else if n < 0 then b += Checks.invariant(s"counts.$k", "negative")
    }
    if e.retries < 0 then b += Checks.invariant("retries", "negative")
    if e.failures.size > MaxFailures then b += Checks.invariant("failures", s"> $MaxFailures")
    if e.failures.exists(f => f.isBlank || f.length > MaxFailureLength || f.exists(_.isControl))
    then b += Checks.invariant("failures", s"each must be 1..$MaxFailureLength printable chars")
    if e.status == RunStepStatus.FAILED && e.failures.isEmpty then
      b += Checks.invariant("failures", "a FAILED step names its failure")
    if e.version < 1 then b += Checks.invariant("version", "must be >= 1")
    if e.provenance.runId != e.runId then
      b += Checks.invariant("provenance.runId", "must equal runId")
    b ++= Checks.provenance(e.provenance)
    b.result()

  /** Whether `next` may replace `prev` in `RunLedger.finish`. Pure; an adapter rejects a
    * replacement that fails it (`PortError.Rejected`). Rules:
    *   - the key `(runId, step, loadKey)` and the content hash are kept, and the version is exactly
    *     one higher;
    *   - a SUCCEEDED or SKIPPED_UNCHANGED entry is final and is never replaced;
    *   - a FAILED entry is replaced only by the next attempt (`attempt + 1`);
    *   - a STARTED entry is replaced EITHER by the RESULT of the same attempt (same `attempt`, a
    *     terminal status: SUCCEEDED, FAILED or SKIPPED_UNCHANGED) OR by the next attempt (`attempt
    *     + 1`, any status; a resumed step whose earlier attempt never reported). STARTED -> STARTED
    *     with the same attempt is refused: it would change nothing but the version and counters,
    *     and would let two writers of one attempt overwrite each other.
    *
    * A RETRY of a finish that was already applied is not judged here: `RunLedger.decideFinish`
    * recognises it first (stored entry equals the request) and returns the stored entry.
    */
  def checkFinish(prev: RunLedgerEntry, next: RunLedgerEntry): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if (prev.runId, prev.step, prev.loadKey) != (next.runId, next.step, next.loadKey) then
      b += Checks.invariant("loadKey", "finish must keep (runId, step, loadKey)")
    if prev.contentHash != next.contentHash then
      b += Checks.invariant("contentHash", "finish must keep the content hash")
    if next.version != prev.version + 1 then
      b += Checks.invariant("version", "must be the stored version + 1")
    prev.status match
      case RunStepStatus.SUCCEEDED | RunStepStatus.SKIPPED_UNCHANGED =>
        b += Checks.invariant("status", s"a ${prev.status} entry is final")
      case RunStepStatus.FAILED =>
        if next.attempt != prev.attempt + 1 then
          b += Checks.invariant("attempt", "a FAILED entry is replaced only by attempt + 1")
      case RunStepStatus.STARTED =>
        if next.attempt != prev.attempt && next.attempt != prev.attempt + 1 then
          b += Checks.invariant("attempt", "must be the stored attempt or attempt + 1")
        else if next.attempt == prev.attempt && !next.status.terminal then
          b += Checks.invariant("status", "the same attempt is finished with a terminal status")
    b.result()

  given codec: RecordCodec[RunLedgerEntry] =
    RecordCodec(SchemaVersion.RunLedgerEntry, rw, validate)

/** One registered artifact of a run (an immutable S3 object; `artifact-record-v1`): where it is,
  * its SHA-256 and size, the schema version of its records, the run it was derived from and its
  * kind (a label such as `load-exchange-manifest`). It is itself the provenance link (`runId` ->
  * `sourceRunId`), so the codec does not require a `provenance` field.
  *
  * Registry identity: `(runId, s3Uri)`. An `s3://` URI can be up to 1093 bytes (63-byte bucket,
  * 1024-byte key), MORE than a DynamoDB sort key holds (1024 bytes; AWS documentation fact sheet
  * 2026-11-28, section 3). The STORE KEY is therefore `(runId, ArtifactRecord.uriKey(s3Uri))`: the
  * derived, fixed-size [[ArtifactRecord.uriKey]] is the sort key, and the full `s3Uri` is kept as
  * an ordinary attribute of the record. Adapters and fakes use that function, never the raw URI.
  *
  * Wire key: the field `schemaVersion` (the schema of the artifact's records) is written as
  * `artifactSchemaVersion`, because the top-level `schemaVersion` key is the record's own wire
  * version (written by [[scholarchain.core.json.Wire]]).
  */
final case class ArtifactRecord(
    runId: RunId,
    s3Uri: String,
    sha256Hex: String,
    sizeBytes: Long,
    @upickle.implicits.key("artifactSchemaVersion") schemaVersion: String,
    sourceRunId: Option[RunId] = None,
    kind: String
)

object ArtifactRecord:
  given rw: ScholarJson.ReadWriter[ArtifactRecord] = ScholarJson.macroRW

  /** THE derived registry sort key of an artifact URI: `s3uri-sha256:` + the lowercase hex SHA-256
    * of the URI's UTF-8 bytes (77 bytes, whatever the URI's length). Deterministic; two different
    * URIs collide only through a SHA-256 collision, and the stored record still carries the full
    * URI, so an adapter compares it on read.
    */
  def uriKey(s3Uri: String): String =
    UriKeyPrefix + Hashing.sha256Hex(s3Uri.getBytes(java.nio.charset.StandardCharsets.UTF_8))

  val UriKeyPrefix = "s3uri-sha256:"

  def validate(a: ArtifactRecord): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if ObjectKey.parseS3Uri(a.s3Uri).isLeft then
      b += Checks.invariant("s3Uri", "is not a valid s3://<bucket>/<key> URI")
    if !Hashing.isHex64(a.sha256Hex) then b += Checks.invariant("sha256Hex", "not 64 lowercase hex")
    if a.sizeBytes < 0 then b += Checks.invariant("sizeBytes", "negative")
    if SchemaVersion.parse(a.schemaVersion).isLeft then
      b += Checks.invariant("schemaVersion", "is not <record>-v<major>")
    if a.sourceRunId.contains(a.runId) then
      b += Checks.invariant("sourceRunId", "a run is not its own source")
    b ++= Checks.label("kind", a.kind)
    b.result()

  given codec: RecordCodec[ArtifactRecord] =
    RecordCodec(SchemaVersion.ArtifactRecord, rw, validate, provenanceRequired = false)
