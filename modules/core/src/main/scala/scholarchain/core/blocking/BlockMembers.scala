package scholarchain.core.blocking

import scala.util.control.NonFatal

import scholarchain.core.id.{CodePointOrder, Hashing, RunId, SourceRefs, StableRef}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.ValidationFinding

/** One member of one [[CandidateBlock]] (candidate-block-member-v1): one line per member, so that
  * complete membership of any block can be written and read in constant memory.
  *
  *   - `ordinal`: 1..N, assigned after deduplication in canonical code-point order of `ref`;
  *   - `blockingVersion`, `runId`, `provenance`: those of the block.
  *
  * Consumers read the member dataset partitioned by `blockId` and, within a block, in NUMERIC
  * `ordinal` order (never lexicographic decimal order, which would put 10 before 2). Membership is
  * evidence only after [[CandidateBlockMembers.Verifier]] has accepted every member of the block
  * and `finish()` returned no finding; Phase 5 must consume only verified membership and fail
  * closed (never use a block whose verification failed) before using it for any decision.
  */
final case class CandidateBlockMember(
    blockId: BlockId,
    ordinal: Long,
    ref: StableRef,
    blockingVersion: String,
    runId: RunId,
    provenance: Provenance
)

object CandidateBlockMember:
  given rw: ScholarJson.ReadWriter[CandidateBlockMember] = ScholarJson.macroRW

  /** Per-record checks (the blockId format is checked by its reader). */
  def validate(m: CandidateBlockMember): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if m.ordinal < 1 then b += BlockingChecks.invariant("ordinal", "ordinals start at 1")
    if SourceRefs.classify(m.ref).isEmpty then
      b += BlockingChecks.invariant("ref", "not a source-level reference")
    b ++= BlockingChecks.label("blockingVersion", m.blockingVersion)
    b ++= RecordChecks.derived(m.provenance, m.runId)
    b.result()

  given codec: RecordCodec[CandidateBlockMember] =
    RecordCodec(SchemaVersion.CandidateBlockMember, rw, validate)

/** Membership digest and streaming verification of candidate blocks. */
object CandidateBlockMembers:
  val DigestDomain = "candidate-block-members"

  /** `membersDigest` = `Hashing.digest("candidate-block-members", blockingVersion, blockId, ref_1,
    * ..., ref_n)` with the refs in canonical code-point order, computed incrementally (constant
    * memory). For example, for the fixture block `rn:example|a` the hashed bytes are
    * `candidate-block-members NUL blocking-v1 NUL <blockId> NUL <ref_1> NUL <ref_2>`.
    */
  def digest(blockingVersion: String, blockId: BlockId, refs: IterableOnce[StableRef]): String =
    val d = Hashing.IncrementalDigest(DigestDomain)
    d.add(blockingVersion)
    d.add(blockId.value)
    refs.iterator.foreach(r => d.add(r.value))
    d.hex()

  /** Verifies the member lines of one block, in stream order, in constant memory: it keeps the next
    * expected ordinal, the previous ref, a count and the running digest, and never the membership.
    *
    * Call [[accept]] for every member line with the block's `blockId`, in numeric ordinal order,
    * then [[finish]] once. Each call returns its findings; the membership is verified only if no
    * call returned any ([[verified]] after `finish`). It rejects missing, extra, duplicate and
    * reordered members, ordinal gaps, a wrong blockId / blockingVersion / runId, provenance that is
    * inconsistent with the block's (source type, input runs, run), a count mismatch and a digest
    * mismatch. Every finding is INVARIANT_VIOLATED (REJECT), field `members[<i>].<field>` with `i`
    * the 0-based stream position, or `memberCount` / `membersDigest` from `finish`.
    */
  final class Verifier(block: CandidateBlock):
    private var running: Option[Hashing.IncrementalDigest] =
      try
        val d = Hashing.IncrementalDigest(DigestDomain)
        d.add(block.blockingVersion)
        d.add(block.blockId.value)
        Some(d)
      catch case NonFatal(_) => None
    private var nextOrdinal = 1L
    private var previous: Option[String] = None
    private var count = 0L
    private var failed = running.isEmpty
    private var finished = false

    private def finding(field: String, detail: String) =
      BlockingChecks.invariant(field, detail)

    def accept(m: CandidateBlockMember): Vector[ValidationFinding] =
      val b = Vector.newBuilder[ValidationFinding]
      val at = s"members[$count]"
      if finished then b += finding(at, "member after finish()")
      b ++= CandidateBlockMember.validate(m).map(f => f.copy(field = s"$at.${f.field}"))
      if m.blockId != block.blockId then b += finding(s"$at.blockId", "another block's member")
      if m.blockingVersion != block.blockingVersion then
        b += finding(s"$at.blockingVersion", "must equal the block's blockingVersion")
      if m.runId != block.runId then b += finding(s"$at.runId", "must equal the block's runId")
      val p = m.provenance
      val q = block.provenance
      if p.sourceType != q.sourceType || p.inputRunIds != q.inputRunIds || p.runId != q.runId then
        b += finding(s"$at.provenance", "inconsistent with the block's provenance")
      if m.ordinal != nextOrdinal then
        b += finding(s"$at.ordinal", s"expected ordinal $nextOrdinal, got ${m.ordinal}")
      if previous.exists(prev => CodePointOrder.compare(prev, m.ref.value) >= 0) then
        b += finding(s"$at.ref", "refs must strictly increase in code-point order")
      if count >= block.memberCount then b += finding(at, "more members than memberCount")
      try running.foreach(_.add(m.ref.value))
      catch
        case NonFatal(_) =>
          running = None
          b += finding(s"$at.ref", "not a digestible field")
      nextOrdinal = m.ordinal + 1
      previous = Some(m.ref.value)
      count += 1
      val result = b.result()
      if result.nonEmpty then failed = true
      result

    def finish(): Vector[ValidationFinding] =
      val b = Vector.newBuilder[ValidationFinding]
      if finished then b += finding("members", "finish() called twice")
      else
        finished = true
        if count != block.memberCount then
          b += finding("memberCount", s"memberCount ${block.memberCount}, saw $count members")
        if !running.map(_.hex()).contains(block.membersDigest) then
          b += finding("membersDigest", "membersDigest != digest of the member lines")
      val result = b.result()
      if result.nonEmpty then failed = true
      result

    /** True only after [[finish]] when no call returned a finding. */
    def verified: Boolean = finished && !failed

  /** Verifies a whole stream of member lines of `block`; empty means verified. */
  def verify(
      block: CandidateBlock,
      members: IterableOnce[CandidateBlockMember]
  ): Vector[ValidationFinding] =
    val v = Verifier(block)
    val b = Vector.newBuilder[ValidationFinding]
    members.iterator.foreach(m => b ++= v.accept(m))
    b ++= v.finish()
    b.result()
