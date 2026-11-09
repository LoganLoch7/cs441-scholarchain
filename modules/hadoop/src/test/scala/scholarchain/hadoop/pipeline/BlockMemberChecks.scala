package scholarchain.hadoop.pipeline

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.core.blocking.{BlockId, CandidateBlock, CandidateBlockMember}
import scholarchain.core.blocking.CandidateBlockMembers
import scholarchain.core.json.Wire

/** Cross-record checks of the blocking passes' block and member datasets (JOBS.md "Block members").
  * Member files are STREAMED in file order and grouped by blockId; each group goes through the core
  * Verifier (accept for every line, then finish). Block records are loaded (a test-side map of
  * blocks, never of members).
  *
  * Problems reported: a duplicate blockId (within or across passes), a member line whose block does
  * not exist (orphan), members of one block that are not contiguous, members in a different part
  * file than their block, a block without member lines, any Verifier finding, and
  * BLOCK_MEMBERS_WRITTEN differing from the sum of memberCount.
  */
object BlockMemberChecks:
  final case class Report(problems: Vector[String], memberLines: Map[BlockId, Long]):
    def blocksVerified: Int = memberLines.size

  private def decode[T](line: String)(using scholarchain.core.json.RecordCodec[T]): T =
    Wire.decode[T](line).fold(f => throw IllegalStateException(s"$line: ${f.mkString}"), identity)

  /** Streams the non-empty lines of a file to `f`. */
  private def each(file: Path)(f: String => Unit): Unit =
    val in = Files.newBufferedReader(file, UTF_8)
    try
      var line = in.readLine()
      while line != null do
        if line.nonEmpty then f(line)
        line = in.readLine()
    finally in.close()

  def verifyAll(r: PipelineResult): Report =
    val problems = Vector.newBuilder[String]
    val counts = scala.collection.mutable.Map.empty[BlockId, Long]
    val allBlocks = scala.collection.mutable.Set.empty[BlockId]
    PipelineJob.BlockingLevels.foreach { job =>
      val blocks = scala.collection.mutable.Map.empty[BlockId, (CandidateBlock, String)]
      LocalPipeline.partFiles(r.datasetDir(job, Dataset.Block)).foreach { f =>
        each(f) { line =>
          val b = decode[CandidateBlock](line)
          if !allBlocks.add(b.blockId) then problems += s"duplicate blockId ${b.blockId.value}"
          blocks(b.blockId) = (b, f.getFileName.toString)
        }
      }
      val seen = scala.collection.mutable.Set.empty[BlockId]
      LocalPipeline.partFiles(r.datasetDir(job, Dataset.BlockMember)).foreach { f =>
        var current: Option[(BlockId, CandidateBlockMembers.Verifier)] = None
        def close(): Unit = current.foreach { (id, v) =>
          v.finish().foreach(x => problems += s"${id.value}: $x")
          if !v.verified then problems += s"${id.value}: not verified"
        }
        each(f) { line =>
          val m = decode[CandidateBlockMember](line)
          if !current.exists(_._1 == m.blockId) then
            close()
            current = None
            if !seen.add(m.blockId) then problems += s"${m.blockId.value}: members not contiguous"
            blocks.get(m.blockId) match
              case None            => problems += s"orphan member line of ${m.blockId.value}"
              case Some((b, part)) =>
                if part != f.getFileName.toString then
                  problems += s"${m.blockId.value}: members in $f, block in $part"
                current = Some(m.blockId -> CandidateBlockMembers.Verifier(b))
          current.foreach { (id, v) =>
            v.accept(m).foreach(x => problems += s"${id.value}: $x")
            counts(id) = counts.getOrElse(id, 0L) + 1
          }
        }
        close()
      }
      blocks.keys.filterNot(seen).foreach(id => problems += s"block ${id.value} has no members")
      val written = r.job(job).count(CounterName.BLOCK_MEMBERS_WRITTEN)
      val total = blocks.values.map(_._1.memberCount).sum
      if written != total then
        problems += s"${job.dirName}: BLOCK_MEMBERS_WRITTEN $written != sum memberCount $total"
    }
    Report(problems.result(), counts.toMap)
