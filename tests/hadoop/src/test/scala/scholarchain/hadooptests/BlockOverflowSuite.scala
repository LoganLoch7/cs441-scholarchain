package scholarchain.hadooptests

import java.nio.charset.StandardCharsets.UTF_8

import scala.util.Try

import scholarchain.core.blocking.{CandidateBlock, CandidateBlockMembers, MatchCandidate}
import scholarchain.core.json.Wire
import scholarchain.hadoop.pipeline.{Dataset, DblpXmlSeed, PipelineJob, PipelineResult}
import scholarchain.hadooptests.HtSupport.partLines

// Oversized blocks far above maxBlockSize (SYNTHETIC input, not DBLP data). maxBlockSize = 5,
// coauthorContextMaxTeamSize = 4. N = 3000 works o/1..o/3000, each with the two authors
// "Wei Wang" and "Ann Lee", plus 2 control works q/1, q/2 with "Zed Quill". Hand derivation from
// the ER specification (blocking-v1):
//   rn:wang|w   N members > 5 -> OVERSIZE_FALLBACK; rng:wang|wei (given "wei" has 2+ code points)
//   rng:wang|wei N > 5 -> OVERSIZE_FALLBACK, parent rn:wang|w; rnc:wang|w/lee|a (team 2 <= 4)
//   rnc:wang|w/lee|a N > 5, K3 has no lower level -> OVERSIZE_UNRESOLVED, parent rng:wang|wei
//   the same ladder for "Ann Lee": rn:lee|a -> rng:lee|ann -> rnc:lee|a/wang|w (UNRESOLVED)
//   rn:quill|z  2 members -> EMITTED, 1 pair (the only candidate of the run)
// Titles "Topic Item<n> Study." give unique work keys (singletons, no record). Every block's
// membership is checked against the generator's own sorted, distinct refs; membersDigest and
// blockId against test-engineer's own SHA-256 (java.security.MessageDigest), not core Hashing.
class BlockOverflowSuite extends BoundedSuite:

  private val N = 3000
  private val MaxBlockSize = 5

  private def mention(work: String, pos: Int): String = s"mention:dblp:$work#$pos"

  private val doc: Array[Byte] =
    val b = DocBuilder(UTF_8)
    b.text(Synth.prolog("UTF-8"))
    b.text("\n")
    val team = Seq("Wei Wang", "Ann Lee")
    (1 to N).foreach { i =>
      b.record(s"o$i", Synth.article(s"o/$i", team, s"Topic Item$i Study.", "2020"))
    }
    b.record("q1", Synth.article("q/1", Seq("Zed Quill"), "Topic Control One Study.", "2020"))
    b.record("q2", Synth.article("q/2", Seq("Zed Quill"), "Topic Control Two Study.", "2020"))
    b.text(Synth.Epilog)
    b.result

  private lazy val run: Try[PipelineResult] = Try {
    val in = HtSupport.writeInput("overflow.xml", doc, None)
    val l = HtSupport.limits(65536, 2, None)
    val s = HtSupport.settings(
      100,
      500,
      l,
      maxBlockSize = MaxBlockSize,
      coauthorContextMaxTeamSize = 4
    )
    val seed = DblpXmlSeed(in.root, in.file, "dblp-synthetic-overflow", 2026, UTF_8, None)
    val out = HtSupport.newTempDir("ht-out-ovf-")
    HtSupport.runFull(s, seed, None, out, HtSupport.RunE, HtSupport.RunF)
  }

  private def result: PipelineResult = run.get

  private lazy val blocks: Vector[CandidateBlock] = BlockMembersIo.blocks(result)
  private lazy val byKey: Map[String, CandidateBlock] = blocks.map(k => k.renderedKey -> k).toMap
  private lazy val members = BlockMembersIo.byBlock(result)

  // The generator's own membership of each block (sorted: all refs are ASCII, so String order
  // equals code-point order; distinct by construction).
  private val wangRefs: Vector[String] = (1 to N).map(i => mention(s"o/$i", 1)).toVector.sorted
  private val leeRefs: Vector[String] = (1 to N).map(i => mention(s"o/$i", 2)).toVector.sorted
  private val quillRefs: Vector[String] = Vector(mention("q/1", 1), mention("q/2", 1))

  // rendered key -> (status, level, members)
  private val expectedBlocks: Map[String, (String, Int, Vector[String])] = Map(
    ("rn:wang|w", ("OVERSIZE_FALLBACK", 1, wangRefs)),
    ("rng:wang|wei", ("OVERSIZE_FALLBACK", 2, wangRefs)),
    ("rnc:wang|w/lee|a", ("OVERSIZE_UNRESOLVED", 3, wangRefs)),
    ("rn:lee|a", ("OVERSIZE_FALLBACK", 1, leeRefs)),
    ("rng:lee|ann", ("OVERSIZE_FALLBACK", 2, leeRefs)),
    ("rnc:lee|a/wang|w", ("OVERSIZE_UNRESOLVED", 3, leeRefs)),
    ("rn:quill|z", ("EMITTED", 1, quillRefs))
  )

  bounded("exactly the hand-derived blocks, statuses, levels and exact member counts"):
    val observed = blocks.map(k => (k.renderedKey, (k.status.toString, k.level, k.memberCount)))
    val expected = expectedBlocks.map((key, v) => (key, (v._1, v._2, v._3.size.toLong)))
    assertEquals(observed.toMap, expected)
    assertEquals(observed.size, expected.size, "one record per block")

  bounded("complete membership: member lines equal the generator's refs, ordinals 1..N"):
    expectedBlocks.foreach { (key, v) =>
      val k = byKey(key)
      val ms = members.getOrElse(k.blockId.value, Vector.empty)
      assertEquals(ms.map(_.ref.value), v._3, key)
      assertEquals(ms.map(_.ordinal), (1L to v._3.size.toLong).toVector, s"$key ordinals")
      assertEquals(ms.map(_.ref.value).distinct.size, ms.size, s"$key duplicates")
    }

  bounded("membersDigest and blockId equal test-engineer's own NUL-joined SHA-256"):
    // cross-check vector from domain-engineer, re-verified by the orchestrator with sha256sum
    assertEquals(
      BlockMembersIo.ownMembersDigest(
        "blocking-v1",
        "block:v1:1d611af9742db320fd7936eea95cf9ec51ed1f82fd8d7793e3447fb141ea3b2a",
        Vector("mention:dblp:conf/example/Example2024#1", "source-author:openalex:W1000000001#1")
      ),
      "2dc86e495c6bf4bb280c3f83255850aef7d8d74688de5704791da76a500a0c0e"
    )
    expectedBlocks.foreach { (key, v) =>
      val k = byKey(key)
      assertEquals(k.blockId.value, BlockMembersIo.ownBlockId("blocking-v1", key), key)
      val own = BlockMembersIo.ownMembersDigest("blocking-v1", k.blockId.value, v._3)
      assertEquals(k.membersDigest, own, key)
    }

  bounded("core's streaming Verifier accepts every block's member stream"):
    blocks.foreach { k =>
      val v = CandidateBlockMembers.Verifier(k)
      val accepted = members.getOrElse(k.blockId.value, Vector.empty).flatMap(v.accept)
      val finished = v.finish()
      assertEquals(accepted ++ finished, Vector.empty, k.renderedKey)
      assert(v.verified, k.renderedKey)
    }

  bounded("fallback lineage: each lower block names its oversize parent"):
    def id(key: String): String = byKey(key).blockId.value
    assertEquals(byKey("rng:wang|wei").parentBlockId.map(_.value), Some(id("rn:wang|w")))
    assertEquals(byKey("rnc:wang|w/lee|a").parentBlockId.map(_.value), Some(id("rng:wang|wei")))
    assertEquals(byKey("rng:lee|ann").parentBlockId.map(_.value), Some(id("rn:lee|a")))
    assertEquals(byKey("rnc:lee|a/wang|w").parentBlockId.map(_.value), Some(id("rng:lee|ann")))
    Vector("rn:wang|w", "rn:lee|a", "rn:quill|z").foreach(k =>
      assertEquals(byKey(k).parentBlockId, None, k)
    )

  bounded("no pair from any oversize block; the control block yields its single candidate"):
    blocks.filter(_.status.toString != "EMITTED").foreach { k =>
      assertEquals((k.emittedPairCount, k.coveredPairCount), (0L, 0L), k.renderedKey)
    }
    val cands = partLines(result.datasetDir(PipelineJob.CandidateJoin, Dataset.Candidate))
      .map(l => Wire.decode[MatchCandidate](l).fold(f => fail(f.mkString), identity))
    assertEquals(
      cands.map(c => (c.refA.value, c.refB.value, c.blockKeys)),
      Vector((mention("q/1", 1), mention("q/2", 1), Vector("rn:quill|z")))
    )
    val occurrences = PipelineJob.BlockingLevels
      .flatMap(j => partLines(result.datasetDir(j, Dataset.Occurrence)))
      .map(l => ujson.read(l)("blockKey").str)
    assertEquals(occurrences, Vector("rn:quill|z"))

  bounded("member lines: every block has them, no orphans, counter equals the member total"):
    val blockIds = blocks.map(_.blockId.value).toSet
    assertEquals(members.keySet, blockIds, "orphan member lines or blocks without members")
    blocks.foreach(k =>
      assertEquals(members(k.blockId.value).size.toLong, k.memberCount, k.renderedKey)
    )
    val total = expectedBlocks.values.map(_._3.size.toLong).sum
    assertEquals(total, 6L * N + 2L)
    val counter = PipelineJob.BlockingLevels
      .map(j => result.job(j).countName(BlockMembersIo.MembersWrittenCounter))
      .sum
    assertEquals(counter, total)

  bounded("bounded storage: peakBufferedMembers <= maxBlockSize + 1"):
    val peak = BlockMembersIo.peakBufferedMembers(result)
    assert(peak.isDefined, "no peakBufferedMembers reported")
    assert(peak.get <= MaxBlockSize + 1L, s"peak ${peak.get} > ${MaxBlockSize + 1}")
