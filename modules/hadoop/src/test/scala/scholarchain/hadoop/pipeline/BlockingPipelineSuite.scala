package scholarchain.hadoop.pipeline

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.blocking.{BlockStatus, CandidateBlock, MatchCandidate}
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.format.MemberWithoutCandidates

/** LocalJobRunner runs of the blocking passes on GENERATED synthetic DBLP XML. Every expected
  * block, status and count below is derived by hand from the generated author lists and the
  * blocking-v1 rules (ER specification sections 1 and 3).
  */
class BlockingPipelineSuite extends BoundedSuite:

  private val out = TestSupport.tempDir("blocking-")

  private def decodeAll[T](r: PipelineResult, job: PipelineJob, ds: Dataset)(using
      RecordCodec[T]
  ): Vector[T] =
    PipelineFixtures
      .lines(r, job, ds)
      .map(l => Wire.decode[T](l).fold(f => fail(s"$l: ${f.mkString}"), identity))

  private def blocks(r: PipelineResult): Vector[CandidateBlock] =
    PipelineJob.BlockingLevels.flatMap(j => decodeAll[CandidateBlock](r, j, Dataset.Block))

  // Five works, each by "Wei Wang 000<i>" and "Bob Smith", maxBlockSize = 3:
  //   level 1: rn:wang|w (5) and rn:smith|b (5) are OVERSIZE_FALLBACK; the 10 title keys
  //            (wt:2020|... and wt:2019|... per work) are singletons;
  //   level 2: rng:wang|wei (5) and rng:smith|bob (5) are OVERSIZE_FALLBACK again;
  //   level 3: rnc:wang|w/smith|b (5) and rnc:smith|b/wang|w (5) have no lower level:
  //            OVERSIZE_UNRESOLVED, members in full, no pairs.
  // No candidate at all, so all 10 mentions and 5 works are members without candidates.
  test("oversize ladder rn -> rng -> rnc ends OVERSIZE_UNRESOLVED, written in full"):
    val teams = (1 to 5).map(i => Seq(s"Wei Wang 000$i", "Bob Smith"))
    val (root, file) = Generated.write("ladder-", "ladder.xml", Generated.authorsXml(teams))
    val base = TestSupport.settings
    val settings = base.copy(blocking = base.blocking.copy(maxBlockSize = 3))
    val seed = PipelineFixtures.xmlSeed(root, file, "synthetic-ladder", UTF_8, withDtd = false)
    val r = PipelineFixtures.run(seed, out, settings)
    val byKey = blocks(r).map(b => b.renderedKey -> b).toMap
    assertEquals(
      byKey.keySet,
      Set(
        "rn:wang|w",
        "rn:smith|b",
        "rng:wang|wei",
        "rng:smith|bob",
        "rnc:wang|w/smith|b",
        "rnc:smith|b/wang|w"
      )
    )
    assertEquals(byKey("rn:wang|w").status, BlockStatus.OVERSIZE_FALLBACK)
    assertEquals(byKey("rng:wang|wei").status, BlockStatus.OVERSIZE_FALLBACK)
    assertEquals(byKey("rnc:wang|w/smith|b").status, BlockStatus.OVERSIZE_UNRESOLVED)
    assertEquals(byKey("rnc:smith|b/wang|w").status, BlockStatus.OVERSIZE_UNRESOLVED)
    // membership is in the member dataset: every block's member lines pass the core Verifier
    val members = BlockMemberChecks.verifyAll(r)
    assertEquals(members.problems, Vector.empty)
    blocks(r).foreach { b =>
      assertEquals(b.memberCount, 5L, b.renderedKey)
      assertEquals(members.memberLines.get(b.blockId), Some(5L), b.renderedKey)
      assertEquals(b.emittedPairCount, 0L)
      assertEquals(b.maxBlockSize, 3)
    }
    assertEquals(members.blocksVerified, 6)
    assert(r.blockStats.peakBufferedMembers <= 4L, "maxBlockSize + 1")
    assertEquals(
      PipelineJob.BlockingLevels.map(r.job(_).count(CounterName.BLOCK_MEMBERS_WRITTEN)).sum,
      30L,
      "six blocks of five members"
    )
    assertEquals(byKey("rng:wang|wei").parentBlockId, Some(byKey("rn:wang|w").blockId))
    assertEquals(byKey("rnc:wang|w/smith|b").parentBlockId, Some(byKey("rng:wang|wei").blockId))
    assertEquals(byKey("rn:wang|w").parentBlockId, None)
    val l1 = r.job(PipelineJob.BlockingLevel1)
    val l3 = r.job(PipelineJob.BlockingLevel3)
    assertEquals(l1.countName(BlockingCounters.oversize(1)), 2L)
    assertEquals(l1.count(CounterName.BLOCK_SINGLETON), 10L)
    assertEquals(r.job(PipelineJob.BlockingLevel2).countName(BlockingCounters.oversize(2)), 2L)
    assertEquals(l3.countName(BlockingCounters.oversize(3)), 2L)
    assertEquals(l3.count(CounterName.BLOCK_OVERSIZE_UNRESOLVED), 2L)
    assertEquals(
      decodeAll[MatchCandidate](r, PipelineJob.CandidateJoin, Dataset.Candidate),
      Vector.empty
    )
    val uncovered =
      decodeAll[MemberWithoutCandidates](r, PipelineJob.MemberCoverage, Dataset.Uncovered)
    assertEquals(uncovered.size, 15)
    assertEquals(
      r.job(PipelineJob.MemberCoverage).count(CounterName.MEMBER_WITHOUT_CANDIDATES),
      15L
    )
    assertEquals(r.blockStats.largestBlockSize, 5L)

  // Two works: B0 by "Wei Wang 0001" and "Ada Lovelace", B1 by "Wei Wang 0002" and "Carl Gauss".
  // rn:wang|w has 2 members of different works: EMITTED, 1 eligible pair, 1 candidate.
  // Features (spec section 4): both names fold to "wei wang", so name.jw = name.tokenJaccard =
  // name.familyEqual = name.initialsCompatible = name.firstGivenFull = 1; the coauthor sets
  // {lovelace|a} and {gauss|c} share nothing: coauthor.shared = 0, coauthor.jaccard = 0; no DOI,
  // so no work.doiEqual / position.absDiff.
  test("a two-member block yields one hand-checked candidate with its features"):
    val teams = Seq(Seq("Wei Wang 0001", "Ada Lovelace"), Seq("Wei Wang 0002", "Carl Gauss"))
    val (root, file) = Generated.write("pair-", "pair.xml", Generated.authorsXml(teams))
    val seed = PipelineFixtures.xmlSeed(root, file, "synthetic-pair", UTF_8, withDtd = false)
    val r = PipelineFixtures.run(seed, out)
    val wang = blocks(r).filter(_.renderedKey == "rn:wang|w")
    assertEquals(
      wang.map(b => (b.status, b.eligiblePairCount, b.emittedPairCount)),
      Vector((BlockStatus.EMITTED, 1L, 1L))
    )
    val members = BlockMemberChecks.verifyAll(r)
    assertEquals(members.problems, Vector.empty)
    assertEquals(members.memberLines.get(wang.head.blockId), Some(2L))
    val cands = decodeAll[MatchCandidate](r, PipelineJob.CandidateJoin, Dataset.Candidate)
    assertEquals(cands.size, 1)
    val c = cands.head
    assertEquals(c.refA.value, "mention:dblp:journals/gen/B0#1")
    assertEquals(c.refB.value, "mention:dblp:journals/gen/B1#1")
    assertEquals(c.blockKeys, Vector("rn:wang|w"))
    assertEquals(
      c.features,
      Map(
        "coauthor.jaccard" -> 0.0,
        "coauthor.shared" -> 0.0,
        "name.familyEqual" -> 1.0,
        "name.firstGivenFull" -> 1.0,
        "name.initialsCompatible" -> 1.0,
        "name.jw" -> 1.0,
        "name.tokenJaccard" -> 1.0
      )
    )
    assertEquals(c.provenance.inputRunIds, Vector(r.ingest.layout.runId))
    assertEquals(r.job(PipelineJob.CandidateJoin).count(CounterName.PAIR_EMITTED), 1L)
    // members without candidates: B0#2, B1#2 and the two works
    assertEquals(r.job(PipelineJob.MemberCoverage).count(CounterName.MEMBER_WITHOUT_CANDIDATES), 4L)
