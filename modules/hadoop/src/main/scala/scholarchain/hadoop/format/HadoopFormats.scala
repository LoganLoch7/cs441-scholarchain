package scholarchain.hadoop.format

import java.nio.ByteBuffer
import java.nio.charset.{Charset, CodingErrorAction}

import scholarchain.core.enums.SourceType
import scholarchain.core.id.{Hashing, RunId}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{FindingCode, ValidationFinding}

private[format] object FormatChecks:
  def version(s: String): SchemaVersion =
    SchemaVersion.parse(s).fold(e => throw IllegalStateException(e), identity)

  def bad(field: String, detail: String): ValidationFinding =
    ValidationFinding.of(FindingCode.INVARIANT_VIOLATED, field, detail)

  def hex64(field: String, s: String): Vector[ValidationFinding] =
    if Hashing.isHex64(s) then Vector.empty else Vector(bad(field, "not 64 lowercase hex"))

/** A bounded, human-readable excerpt of raw input bytes (decoded leniently with the input's
  * charset; malformed bytes become U+FFFD), cut at `maxChars` code points.
  */
object Excerpt:
  def of(bytes: Array[Byte], charset: Charset, maxChars: Int): String =
    val dec = charset
      .newDecoder()
      .onMalformedInput(CodingErrorAction.REPLACE)
      .onUnmappableCharacter(CodingErrorAction.REPLACE)
    val s = dec.decode(ByteBuffer.wrap(bytes)).toString
    cut(s, maxChars)

  def cut(s: String, maxChars: Int): String =
    if s.codePointCount(0, s.length) <= maxChars then s
    else s.substring(0, s.offsetByCodePoints(0, maxChars))

/** One rejected input item, `hadoop-reject-v1` (hadoop-engineer's rejected-record format).
  *
  * It never needs a valid domain ID: `nativeId` is the source identifier AS GIVEN, when one could
  * be read. The location is always present: `inputPath` is relative to the job's input root (the
  * dataset root for source files, the run directory for curated inputs) and `byteOffset` is the
  * absolute offset of the item in that file; `locator` refines it inside a single-document input
  * (for example `results.bindings[3]`). `rawSha256` is the SHA-256 of the item's raw bytes (for
  * JSON bindings: of their compact re-serialisation, see JOBS.md). `findings` holds core codes.
  * `runId` is the only run-specific field.
  */
final case class HadoopReject(
    rejectId: String,
    step: String,
    stepVersion: String,
    sourceType: SourceType,
    nativeId: Option[String] = None,
    snapshot: String,
    charset: Option[String] = None,
    inputPath: String,
    byteOffset: Long,
    locator: Option[String] = None,
    rawSha256: String,
    rawLength: Long,
    rawExcerpt: String,
    findings: Vector[ValidationFinding],
    runId: RunId
)

object HadoopReject:
  val Version: SchemaVersion = FormatChecks.version("hadoop-reject-v1")
  val MaxExcerptChars = 1024
  val MaxNativeIdChars = 512

  given rw: ScholarJson.ReadWriter[HadoopReject] = ScholarJson.macroRW

  /** Stable, run-independent reject ID. */
  def idOf(
      step: String,
      snapshot: String,
      inputPath: String,
      byteOffset: Long,
      locator: Option[String],
      rawSha256: String
  ): String =
    "reject:v1:" + Hashing.digest(
      "hadoop-reject",
      step,
      snapshot,
      inputPath,
      byteOffset.toString,
      locator.getOrElse(""),
      rawSha256
    )

  def validate(r: HadoopReject): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if r.findings.isEmpty then b += FormatChecks.bad("findings", "a reject needs a reason")
    if r.byteOffset < 0 then b += FormatChecks.bad("byteOffset", "negative")
    if r.rawLength < 0 then b += FormatChecks.bad("rawLength", "negative")
    if r.inputPath.isBlank then b += FormatChecks.bad("inputPath", "blank")
    if r.rawExcerpt.codePointCount(0, r.rawExcerpt.length) > MaxExcerptChars then
      b += FormatChecks.bad("rawExcerpt", "too long")
    r.nativeId.foreach { n =>
      if n.codePointCount(0, n.length) > MaxNativeIdChars then
        b += FormatChecks.bad("nativeId", "too long")
    }
    b ++= FormatChecks.hex64("rawSha256", r.rawSha256)
    if r.rejectId != idOf(r.step, r.snapshot, r.inputPath, r.byteOffset, r.locator, r.rawSha256)
    then b += FormatChecks.bad("rejectId", "rejectId != formula")
    b.result()

  given codec: RecordCodec[HadoopReject] =
    RecordCodec(Version, rw, validate, provenanceRequired = false)

  /** Builds a reject with its formula ID; excerpt and native ID are bounded here. */
  def of(
      step: String,
      stepVersion: String,
      sourceType: SourceType,
      nativeId: Option[String],
      snapshot: String,
      charset: Option[String],
      inputPath: String,
      byteOffset: Long,
      locator: Option[String],
      rawSha256: String,
      rawLength: Long,
      rawExcerpt: String,
      findings: Vector[ValidationFinding],
      runId: RunId
  ): HadoopReject =
    HadoopReject(
      rejectId = idOf(step, snapshot, inputPath, byteOffset, locator, rawSha256),
      step = step,
      stepVersion = stepVersion,
      sourceType = sourceType,
      nativeId = nativeId.map(n => Excerpt.cut(n, MaxNativeIdChars)),
      snapshot = snapshot,
      charset = charset,
      inputPath = inputPath,
      byteOffset = byteOffset,
      locator = locator,
      rawSha256 = rawSha256,
      rawLength = rawLength,
      rawExcerpt = Excerpt.cut(rawExcerpt, MaxExcerptChars),
      findings = findings,
      runId = runId
    )

/** A source record that is well-formed but not selected (for example a DBLP `www` person page),
  * `hadoop-skip-v1`. Skips are counted (SKIPPED_TYPE) and listed, never silently dropped.
  */
final case class HadoopSkip(
    step: String,
    snapshot: String,
    inputPath: String,
    byteOffset: Long,
    recordType: String,
    nativeId: Option[String] = None,
    rawSha256: String,
    runId: RunId
)

object HadoopSkip:
  val Version: SchemaVersion = FormatChecks.version("hadoop-skip-v1")
  given rw: ScholarJson.ReadWriter[HadoopSkip] = ScholarJson.macroRW

  def validate(s: HadoopSkip): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if s.byteOffset < 0 then b += FormatChecks.bad("byteOffset", "negative")
    if s.recordType.isBlank then b += FormatChecks.bad("recordType", "blank")
    b ++= FormatChecks.hex64("rawSha256", s.rawSha256)
    b.result()

  given codec: RecordCodec[HadoopSkip] =
    RecordCodec(Version, rw, validate, provenanceRequired = false)

/** An oversize group that was NOT expanded, `hadoop-oversize-v1`. `kind` is `author-team` for pair
  * expansion (oversize blocking blocks are core CandidateBlock records). `size` is the group size,
  * `limit` the configured maximum, `wouldEmit` what full expansion would have produced (for a team:
  * n(n-1)/2 pairs), and `emitted` is always 0: an oversize group is never partially expanded.
  * `sampleMemberIds` lists the first members in group order, for inspection only.
  */
final case class HadoopOversize(
    kind: String,
    step: String,
    snapshot: String,
    subjectId: String,
    size: Long,
    limit: Long,
    wouldEmit: Long,
    emitted: Long,
    sampleMemberIds: Vector[String],
    runId: RunId
)

object HadoopOversize:
  val Version: SchemaVersion = FormatChecks.version("hadoop-oversize-v1")
  val AuthorTeam = "author-team"
  given rw: ScholarJson.ReadWriter[HadoopOversize] = ScholarJson.macroRW

  def validate(o: HadoopOversize): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if o.emitted != 0 then b += FormatChecks.bad("emitted", "oversize groups emit nothing")
    if o.size <= o.limit then b += FormatChecks.bad("size", "not larger than the limit")
    if o.wouldEmit < 0 then b += FormatChecks.bad("wouldEmit", "negative")
    b.result()

  given codec: RecordCodec[HadoopOversize] =
    RecordCodec(Version, rw, validate, provenanceRequired = false)

/** Per-map-task statistics of pair expansion, `hadoop-task-stats-v1`. The driver aggregates them
  * (max and sum are order-independent) into the run report.
  */
final case class TaskStats(
    teams: Long,
    maxTeamSize: Long,
    largestPairExpansion: Long,
    largestOversizeTeam: Long,
    pairsEmitted: Long
)

object TaskStats:
  val Version: SchemaVersion = FormatChecks.version("hadoop-task-stats-v1")
  val Zero: TaskStats = TaskStats(0, 0, 0, 0, 0)
  given rw: ScholarJson.ReadWriter[TaskStats] = ScholarJson.macroRW

  def merge(a: TaskStats, b: TaskStats): TaskStats =
    TaskStats(
      a.teams + b.teams,
      math.max(a.maxTeamSize, b.maxTeamSize),
      math.max(a.largestPairExpansion, b.largestPairExpansion),
      math.max(a.largestOversizeTeam, b.largestOversizeTeam),
      a.pairsEmitted + b.pairsEmitted
    )

  given codec: RecordCodec[TaskStats] =
    RecordCodec(Version, rw, _ => Vector.empty, provenanceRequired = false)

/** The largest block a blocking reducer saw, `hadoop-block-stats-v2` (spec section 3: LARGEST_BLOCK
  * is a report value, not a counter), and `peakBufferedMembers`: the most member signatures and
  * pending member refs the reducer held at once (bounded by maxBlockSize + 1; see
  * [[scholarchain.hadoop.blocking.BlockStreamer]]). Merged by the driver: largest size wins, ties
  * go to the code-point-smallest key; the peak is a maximum. The result is order-independent.
  */
final case class BlockStats(
    blocks: Long,
    largestBlockKey: Option[String] = None,
    largestBlockSize: Long,
    peakBufferedMembers: Long = 0L
)

object BlockStats:
  val Version: SchemaVersion = FormatChecks.version("hadoop-block-stats-v2")
  val Zero: BlockStats = BlockStats(0, None, 0, 0)
  given rw: ScholarJson.ReadWriter[BlockStats] = ScholarJson.macroRW

  def observe(s: BlockStats, key: String, size: Long): BlockStats =
    merge(s, BlockStats(1, Some(key), size))

  /** Records a buffering peak (no block counted). */
  def peak(s: BlockStats, buffered: Long): BlockStats =
    s.copy(peakBufferedMembers = math.max(s.peakBufferedMembers, buffered))

  def merge(a: BlockStats, b: BlockStats): BlockStats =
    val larger =
      if a.largestBlockSize != b.largestBlockSize then
        if a.largestBlockSize > b.largestBlockSize then a else b
      else
        (a.largestBlockKey, b.largestBlockKey) match
          case (Some(x), Some(y)) =>
            if scholarchain.core.id.CodePointOrder.compare(x, y) <= 0 then a else b
          case (Some(_), None) => a
          case _               => b
    BlockStats(
      a.blocks + b.blocks,
      larger.largestBlockKey,
      larger.largestBlockSize,
      math.max(a.peakBufferedMembers, b.peakBufferedMembers)
    )

  given codec: RecordCodec[BlockStats] =
    RecordCodec(Version, rw, _ => Vector.empty, provenanceRequired = false)

/** Per-reducer bookkeeping of J03, `hadoop-exact-group-stats-v1`: groups written, the most refs the
  * core `ExactIdentifierGroup.Aggregator` retained for one group (bounded by
  * `maxIdentifierGroupMembers`), the most author-record prefixes it held open at once
  * (`peakOpenRecords`, bounded by the ref length), and the largest group's memberCount. Merged by
  * the driver: sums for `groups`, maxima otherwise (order-independent).
  */
final case class ExactGroupStats(
    groups: Long,
    peakRetainedMembers: Long,
    peakOpenRecords: Long,
    largestGroupMemberCount: Long
)

object ExactGroupStats:
  val Version: SchemaVersion = FormatChecks.version("hadoop-exact-group-stats-v1")
  val Zero: ExactGroupStats = ExactGroupStats(0, 0, 0, 0)
  given rw: ScholarJson.ReadWriter[ExactGroupStats] = ScholarJson.macroRW

  def merge(a: ExactGroupStats, b: ExactGroupStats): ExactGroupStats =
    ExactGroupStats(
      a.groups + b.groups,
      math.max(a.peakRetainedMembers, b.peakRetainedMembers),
      math.max(a.peakOpenRecords, b.peakOpenRecords),
      math.max(a.largestGroupMemberCount, b.largestGroupMemberCount)
    )

  given codec: RecordCodec[ExactGroupStats] =
    RecordCodec(Version, rw, _ => Vector.empty, provenanceRequired = false)

/** A blocking signature that ended with no candidate pair from any block,
  * `hadoop-member-without-candidates-v1` (counter MEMBER_WITHOUT_CANDIDATES). Excluded (degenerate)
  * refs are listed here too when they had no candidate from their remaining keys.
  */
final case class MemberWithoutCandidates(
    ref: String,
    entityKind: String,
    refKind: String,
    runId: RunId
)

object MemberWithoutCandidates:
  val Version: SchemaVersion = FormatChecks.version("hadoop-member-without-candidates-v1")
  given rw: ScholarJson.ReadWriter[MemberWithoutCandidates] = ScholarJson.macroRW
  given codec: RecordCodec[MemberWithoutCandidates] =
    RecordCodec(Version, rw, _ => Vector.empty, provenanceRequired = false)
