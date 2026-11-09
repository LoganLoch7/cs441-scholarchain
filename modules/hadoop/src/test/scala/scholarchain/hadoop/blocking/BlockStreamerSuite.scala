package scholarchain.hadoop.blocking

import scholarchain.core.blocking.{BlockId, BlockKey, BlockStatus, CandidateBlock}
import scholarchain.core.blocking.{CandidateBlockMember, CandidateBlockMembers}
import scholarchain.core.blocking.{CandidateEntityKind, CandidateSignature, ResearcherSignature}
import scholarchain.core.enums.SourceType
import scholarchain.core.id.{CodePointOrder, RunId, StableRef}
import scholarchain.core.model.WorkRecord
import scholarchain.core.provenance.Provenance
import scholarchain.core.validation.YearPolicy
import scholarchain.hadoop.dblp.{DblpAuthorRaw, DblpNormalizer, DblpRawRecord, NormalizeContext}

/** The J05 block streamer without Hadoop: membership is streamed, never retained.
  *
  * Members are generated lazily in code-point order (zero-padded work keys), so the test itself
  * holds no block either. Expected values are counted by hand from the generator: N works by "Wei
  * Wang" and "Bob Smith" form one `rn:wang|w` block; each member re-keys to `rng:wang|wei`.
  */
class BlockStreamerSuite extends munit.FunSuite:

  private val ingest = RunId.parse("run-0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d").toOption.get
  private val derived = RunId.parse("run-3f1c2a4e-8b7d-4c6a-9e5f-0123456789ab").toOption.get
  private val ctx = NormalizeContext(
    "synthetic-streamer",
    "hadoop.dblp-xml-extract",
    "0.2.0:normalize-v1",
    ingest,
    YearPolicy(1936, 2026),
    50
  )
  private val provenance = Provenance(
    sourceType = SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(ingest),
    step = "hadoop.blocking-l1",
    stepVersion = "0.2.0:normalize-v1",
    runId = derived
  )
  private val Version = "blocking-v1"
  private val Wang = BlockKey("rn", 1, "wang|w")

  private def work(key: String, authors: String*): WorkRecord =
    DblpNormalizer
      .toWork(
        DblpRawRecord(
          "article",
          Some(key),
          title = Some(s"Title of $key."),
          year = Some("2020"),
          authors = authors.toVector.map(DblpAuthorRaw(_))
        ),
        ctx
      )
      .fold(f => fail(f.mkString), identity)

  private def sig(w: WorkRecord, position: Int): CandidateSignature =
    val s = ResearcherSignature.forDblpMention(w, position).get
    CandidateSignature(
      ref = s.ref,
      entityKind = CandidateEntityKind.RESEARCHER,
      researcher = Some(s),
      signatureDigest = CandidateSignature.digestOf(s),
      blockingVersion = Version,
      runId = derived,
      provenance = provenance
    )

  /** Member i (1-based) of the generated block, in code-point ref order. */
  private def member(i: Int): CandidateSignature =
    sig(work(f"journals/gen/W$i%06d", "Wei Wang", "Bob Smith"), 1)

  private def members(n: Int): Iterator[CandidateSignature] = Iterator.range(1, n + 1).map(member)

  /** Records what the streamer emits, checking order as it goes; keeps only counters. */
  private final class CountingSink extends BlockStreamer.Sink:
    var members = 0L
    var lastOrdinal = 0L
    var lastRef: Option[String] = None
    var fallbacks = 0L
    var fallbackKeys = Set.empty[String] // distinct keys only (one here)
    var degenerate = 0L

    def member(ordinal: Long, ref: StableRef): Unit =
      assertEquals(ordinal, lastOrdinal + 1, "ordinals are 1..N in stream order")
      lastRef.foreach(p => assert(CodePointOrder.compare(p, ref.value) < 0, "refs increase"))
      lastOrdinal = ordinal
      lastRef = Some(ref.value)
      members += 1

    def fallback(key: BlockKey, parent: BlockId, sig: CandidateSignature): Unit =
      fallbacks += 1
      fallbackKeys += key.render

    def degenerateContext(): Unit = degenerate += 1

  private def stream(
      key: BlockKey,
      sigs: Iterator[CandidateSignature],
      max: Int,
      sink: CountingSink
  ) =
    val s = BlockStreamer(key, Version, max, 50, sink)
    sigs.foreach(x => s.offer(x, None))
    s.finish()

  private def block(key: BlockKey, r: BlockStreamer.Result, status: BlockStatus, max: Int) =
    CandidateBlock(
      blockId = BlockStreamer(key, Version, max, 50, CountingSink()).blockId,
      blockingVersion = Version,
      entityKind = CandidateEntityKind.RESEARCHER,
      kind = key.kind,
      level = key.level,
      renderedKey = key.render,
      status = status,
      memberCount = r.memberCount,
      membersDigest = r.membersDigest,
      eligiblePairCount = 0L,
      emittedPairCount = 0L,
      coveredPairCount = 0L,
      maxBlockSize = max,
      runId = derived,
      provenance = provenance
    )

  test("N = 20000 members, maxBlockSize 50: bounded buffering, complete membership, no pairs"):
    val n = 20000
    val max = 50
    val sink = CountingSink()
    val r = stream(Wang, members(n), max, sink)
    assertEquals(r.status, Some(BlockStatus.OVERSIZE_FALLBACK))
    assertEquals(r.memberCount, n.toLong)
    assertEquals(sink.members, n.toLong, "every member written exactly once")
    assertEquals(r.peakBuffered, max + 1, "at most maxBlockSize + 1 held at once")
    assertEquals(r.pairs, None, "an oversize block enumerates no pair")
    assertEquals(sink.fallbacks, n.toLong, "each member re-keyed one level down")
    assertEquals(sink.fallbackKeys, Set("rng:wang|wei"))
    // the core one-shot digest over the regenerated refs, and the core Verifier over the
    // regenerated member lines (streamed again; nothing retained)
    val b = block(Wang, r, BlockStatus.OVERSIZE_FALLBACK, max)
    assertEquals(
      r.membersDigest,
      CandidateBlockMembers.digest(Version, b.blockId, members(n).map(_.ref))
    )
    val lines = members(n).zipWithIndex.map((s, i) =>
      CandidateBlockMember(b.blockId, i + 1L, s.ref, Version, derived, provenance)
    )
    assertEquals(CandidateBlockMembers.verify(b, lines), Vector.empty)

  test("a non-fallback oversize block is OVERSIZE_UNRESOLVED, streamed and re-keyed nowhere"):
    val key = BlockKey("rnc", 3, "wang|w/smith|b")
    val sink = CountingSink()
    val r = stream(key, members(200), 10, sink)
    assertEquals(r.status, Some(BlockStatus.OVERSIZE_UNRESOLVED))
    assertEquals((sink.members, sink.fallbacks, r.peakBuffered), (200L, 0L, 11))
    assertEquals(r.pairs, None)

  test("exactly maxBlockSize members is EMITTED with its pairs; one more is oversize"):
    val at = CountingSink()
    val r = stream(Wang, members(5), 5, at)
    assertEquals(r.status, Some(BlockStatus.EMITTED))
    assertEquals(r.pairs.map(_.eligible), Some(10L), "5 * 4 / 2 pairs of distinct works")
    assertEquals((at.members, at.fallbacks, r.peakBuffered), (5L, 0L, 5))
    val over = CountingSink()
    val o = stream(Wang, members(6), 5, over)
    assertEquals(o.status, Some(BlockStatus.OVERSIZE_FALLBACK))
    assertEquals((over.members, over.fallbacks, o.pairs, o.peakBuffered), (6L, 6L, None, 6))

  test("repeated refs count once; the smallest parent wins; a decreasing ref is a defect"):
    val sink = CountingSink()
    val s = BlockStreamer(Wang, Version, 5, 50, sink)
    val (a, b) = (member(1), member(2))
    s.offer(a, Some("blk-b"))
    s.offer(a, Some("blk-a"))
    s.offer(b, None)
    val r = s.finish()
    assertEquals((r.memberCount, sink.members, r.parent), (2L, 2L, Some("blk-a")))
    val bad = BlockStreamer(Wang, Version, 5, 50, CountingSink())
    bad.offer(b, None)
    intercept[IllegalStateException](bad.offer(a, None))

  test("singletons: level >= 1 writes nothing; a level-0 identifier group writes its member"):
    val one = CountingSink()
    val r = stream(Wang, members(1), 5, one)
    assertEquals((r.status, r.memberCount, one.members, r.peakBuffered), (None, 1L, 0L, 1))
    val id = CountingSink()
    val g = stream(BlockKey("id-orcid", 0, "0000-0002-1825-0097"), members(1), 5, id)
    assertEquals(
      (g.status, g.memberCount, id.members),
      (Some(BlockStatus.IDENTIFIER_GROUP), 1L, 1L)
    )
    val big = CountingSink()
    val l = stream(BlockKey("id-orcid", 0, "0000-0002-1825-0097"), members(300), 5, big)
    assertEquals((l.memberCount, big.members, l.peakBuffered, big.fallbacks), (300L, 300L, 1, 0L))
