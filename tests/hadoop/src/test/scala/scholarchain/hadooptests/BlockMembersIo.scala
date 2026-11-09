package scholarchain.hadooptests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path

import scholarchain.core.blocking.{CandidateBlock, CandidateBlockMember}
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.hadoop.pipeline.{Dataset, PipelineJob, PipelineResult}
import scholarchain.hadooptests.HtSupport.partLines

// Reading block membership (candidate-block-member dataset) and independent membership checks.
//
// hadoop names: the member dataset (Dataset.BlockMember) and the peakBufferedMembers field of
// hadoop-block-stats-v2 are confirmed against the wave-2 sources; the BLOCK_MEMBERS_WRITTEN
// counter name is as relayed by the orchestrator. They are kept in this one place only.
object BlockMembersIo:
  val MembersWrittenCounter = "BLOCK_MEMBERS_WRITTEN"
  val PeakField = "peakBufferedMembers"

  // NUL separator of core's digest grammar, built from its code point (no escape in source).
  private val Nul: String = 0.toChar.toString

  // test-engineer's own SHA-256 (java.security.MessageDigest, not core Hashing) of
  // domain NUL field_1 NUL ... NUL field_n, as specified for membersDigest and blockId.
  def ownDigest(domain: String, fields: Seq[String]): String =
    HtSupport.sha256Hex((domain +: fields).mkString(Nul).getBytes(UTF_8))

  def ownMembersDigest(blockingVersion: String, blockId: String, refs: Seq[String]): String =
    ownDigest("candidate-block-members", Vector(blockingVersion, blockId) ++ refs)

  def ownBlockId(blockingVersion: String, renderedKey: String): String =
    "block:v1:" + ownDigest("candidate-block", Vector(blockingVersion, renderedKey))

  // Dataset.BlockMember (dirName "candidate-block-member", confirmed in OutputLayout.scala).
  def memberDir(r: PipelineResult, j: PipelineJob): Path =
    r.datasetDir(j, Dataset.BlockMember)

  private def decodeOrThrow[T](line: String)(using RecordCodec[T]): T =
    Wire.decode[T](line).fold(f => throw AssertionError(s"undecodable: ${f.mkString}"), identity)

  def blocks(r: PipelineResult): Vector[CandidateBlock] =
    PipelineJob.BlockingLevels
      .flatMap(j => partLines(r.datasetDir(j, Dataset.Block)))
      .map(l => decodeOrThrow[CandidateBlock](l))

  // Every member line of every blocking pass, in file order (part files by name).
  def members(r: PipelineResult): Vector[CandidateBlockMember] =
    PipelineJob.BlockingLevels
      .flatMap(j => partLines(memberDir(r, j)))
      .map(l => decodeOrThrow[CandidateBlockMember](l))

  // Member lines grouped by blockId, each group in stream (file) order: NOT re-sorted, so the
  // ordinal and ref order checks see what a consumer would read.
  def byBlock(r: PipelineResult): Map[String, Vector[CandidateBlockMember]] =
    members(r).groupBy(_.blockId.value)

  def refsOf(r: PipelineResult, b: CandidateBlock): Vector[String] =
    byBlock(r).getOrElse(b.blockId.value, Vector.empty).map(_.ref.value)

  // The largest peakBufferedMembers of the block statistics lines of all passes, if any.
  def peakBufferedMembers(r: PipelineResult): Option[Long] =
    val values = PipelineJob.BlockingLevels
      .flatMap(j => partLines(r.datasetDir(j, Dataset.BlockStatsData)))
      .flatMap(l => ujson.read(l).obj.get(PeakField).map(_.num.toLong))
    values.maxOption
