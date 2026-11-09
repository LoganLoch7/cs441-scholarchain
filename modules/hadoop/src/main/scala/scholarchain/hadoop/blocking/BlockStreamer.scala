package scholarchain.hadoop.blocking

import scala.collection.mutable.ArrayBuffer

import scholarchain.core.blocking.{BlockId, BlockKey, BlockStatus, Blocking, CandidateBlockMembers}
import scholarchain.core.blocking.CandidateSignature
import scholarchain.core.id.{CodePointOrder, Hashing, StableRef}

/** One block of one blocking pass, streamed in a single pass over its sorted values (J05; JOBS.md
  * "Block members"). Hadoop-free, so it is tested directly.
  *
  * Feed every value of the block with [[offer]] in the shuffle order (code-point order of the
  * member ref, repeats allowed), then call [[finish]] once.
  *
  *   - Repeated refs are dropped by comparing with the previous ref; a ref that decreases is a
  *     defect (the secondary sort guarantees the order) and throws.
  *   - Every distinct ref gets ordinal 1..N and is fed to the core incremental membership digest.
  *   - Members go to [[BlockStreamer.Sink.member]] as they stream. The first member is held back
  *     (one pending ref) until a second distinct ref arrives or [[finish]] knows a block record
  *     exists: a level >= 1 singleton writes nothing.
  *   - Level >= 1 only: up to maxBlockSize + 1 signatures are buffered for the EMITTED decision.
  *     When the count passes maxBlockSize the block is oversize: for a fallback kind the buffered
  *     signatures are re-keyed one level down (core fallback rules) and the buffer is released;
  *     later members are re-keyed as they arrive. An oversize block never enumerates pairs.
  *   - [[finish]] enumerates pairs only for an EMITTED block (from the buffer) and returns the
  *     status, exact member count, digest and smallest parent.
  *
  * Retained state: at most maxBlockSize + 1 signatures, or one pending ref, plus constant
  * bookkeeping (previous ref, count, smallest parent, digest state). `peakBuffered` reports the
  * maximum held at once.
  */
final class BlockStreamer(
    val key: BlockKey,
    blockingVersion: String,
    maxBlockSize: Int,
    coauthorContextMaxTeamSize: Int,
    sink: BlockStreamer.Sink
):
  val blockId: BlockId = Blocking.blockId(key)
  private val digest = Hashing.IncrementalDigest(CandidateBlockMembers.DigestDomain)
  digest.add(blockingVersion)
  digest.add(blockId.value)

  private val buffering = key.level > 0
  private val buffer = ArrayBuffer.empty[CandidateSignature]
  private var pending: Option[StableRef] = None
  private var previous: String = null
  private var count = 0L
  private var written = 0L
  private var oversize = false
  private var parent: Option[String] = None
  private var peak = 0
  private var finished = false

  /** Members held: buffered signatures, or the pending ref (which, at level >= 1, is the member of
    * the single buffered signature, so it is not counted twice).
    */
  private def held: Int = math.max(buffer.size, pending.size)

  private def write(ref: StableRef): Unit =
    written += 1
    sink.member(written, ref)

  private def fallback(sig: CandidateSignature): Unit =
    if Blocking.FallbackKinds(key.kind) then
      val keys = BlockMechanics.fallbackOf(sig, key, coauthorContextMaxTeamSize)
      if keys.isEmpty && BlockMechanics.contextDegenerate(sig, key, coauthorContextMaxTeamSize) then
        sink.degenerateContext()
      keys.foreach(f => sink.fallback(f, blockId, sig))

  /** One value of the block: its member signature and the parent block it was re-keyed from. */
  def offer(sig: CandidateSignature, parentBlock: Option[String]): Unit =
    require(!finished, "offer after finish")
    parentBlock.foreach(p =>
      if parent.forall(q => CodePointOrder.compare(p, q) < 0) then parent = Some(p)
    )
    val ref = sig.ref.value
    if previous != null && CodePointOrder.compare(ref, previous) < 0 then
      throw IllegalStateException(s"block ${key.render}: member $ref after $previous")
    if previous == null || ref != previous then
      previous = ref
      count += 1
      digest.add(ref)
      if count == 1 then pending = Some(sig.ref)
      else
        pending.foreach(write)
        pending = None
        write(sig.ref)
      if buffering then
        if !oversize then
          buffer += sig
          peak = math.max(peak, held)
          if count > maxBlockSize.toLong then
            oversize = true
            buffer.foreach(fallback)
            buffer.clear()
        else fallback(sig)
      peak = math.max(peak, held)

  /** Ends the block: writes a pending member if a record exists, and returns the outcome. */
  def finish(): BlockStreamer.Result =
    require(!finished, "finish called twice")
    finished = true
    val status = BlockMechanics.status(key, count, maxBlockSize)
    if status.isDefined then pending.foreach(write)
    pending = None
    val pairs =
      if status.contains(BlockStatus.EMITTED) then Some(BlockMechanics.enumerate(buffer.toVector))
      else None
    buffer.clear()
    if status.isDefined && written != count then
      throw IllegalStateException(s"block ${key.render}: wrote $written of $count members")
    if status.isEmpty && written != 0 then
      throw IllegalStateException(s"block ${key.render}: singleton wrote members")
    BlockStreamer.Result(status, count, digest.hex(), parent, pairs, peak)

object BlockStreamer:
  /** Where the streamed members and fallback keys go (the reducer writes them). */
  trait Sink:
    /** Member `ordinal` (1..N, ascending) of the block. */
    def member(ordinal: Long, ref: StableRef): Unit

    /** A fallback key one level below the oversize block `parent`, for `sig`. */
    def fallback(key: BlockKey, parent: BlockId, sig: CandidateSignature): Unit

    /** An empty researcher fallback caused by the coauthor-context bound. */
    def degenerateContext(): Unit

  /** `status` None: a singleton (no record, no member line). `pairs`: EMITTED blocks only. */
  final case class Result(
      status: Option[BlockStatus],
      memberCount: Long,
      membersDigest: String,
      parent: Option[String],
      pairs: Option[BlockMechanics.Enumerated],
      peakBuffered: Int
  )
