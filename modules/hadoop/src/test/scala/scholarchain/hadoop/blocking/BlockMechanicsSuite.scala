package scholarchain.hadoop.blocking

import scholarchain.core.blocking.{BlockKey, BlockStatus, CandidateEntityKind, CandidateSignature}
import scholarchain.core.blocking.ResearcherSignature
import scholarchain.core.enums.SourceType
import scholarchain.core.id.RunId
import scholarchain.core.model.WorkRecord
import scholarchain.core.provenance.Provenance
import scholarchain.core.validation.YearPolicy
import scholarchain.hadoop.dblp.{DblpAuthorRaw, DblpNormalizer, DblpRawRecord, NormalizeContext}

/** Hand-checked blocking mechanics on small blocks. Keys follow the entity-resolution test vectors
  * (spec section 6); pair counts are counted by hand from the member lists.
  */
class BlockMechanicsSuite extends munit.FunSuite:

  private val ingest = RunId.parse("run-0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d").toOption.get
  private val derived = RunId.parse("run-3f1c2a4e-8b7d-4c6a-9e5f-0123456789ab").toOption.get
  private val ctx = NormalizeContext(
    "synthetic-blocking",
    "hadoop.dblp-xml-extract",
    "0.2.0:normalize-v1",
    ingest,
    YearPolicy(1936, 2026),
    50
  )
  private val Orcid = "0000-0002-1825-0097"

  private def work(key: String, authors: DblpAuthorRaw*): WorkRecord =
    DblpNormalizer
      .toWork(
        DblpRawRecord(
          "article",
          Some(key),
          title = Some(s"Title of $key."),
          year = Some("2020"),
          authors = authors.toVector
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
      blockingVersion = "blocking-v1",
      runId = derived,
      provenance = Provenance(
        sourceType = SourceType.SCHOLARCHAIN,
        inputRunIds = Vector(ingest),
        step = "hadoop.candidate-signature",
        stepVersion = "0.2.0:normalize-v1",
        runId = derived
      )
    )

  test("K1 keys and the fallback ladder follow the specification vectors"):
    val w = work("journals/gen/K1", DblpAuthorRaw("Wei Wang 0001"), DblpAuthorRaw("Ada Lovelace"))
    val s = sig(w, 1)
    assert(BlockMechanics.keysOf(s).keys.map(_.render).contains("rn:wang|w"))
    assertEquals(
      BlockMechanics.fallbackOf(s, BlockKey("rn", 1, "wang|w"), 50).map(_.render),
      Vector("rng:wang|wei")
    )
    assertEquals(
      BlockMechanics.fallbackOf(s, BlockKey("rng", 2, "wang|wei"), 50).map(_.render),
      Vector("rnc:wang|w/lovelace|a")
    )
    val j = work("journals/gen/K2", DblpAuthorRaw("J. Smith"), DblpAuthorRaw("Ada Lovelace"))
    assertEquals(
      BlockMechanics.fallbackOf(sig(j, 1), BlockKey("rn", 1, "smith|j"), 50).map(_.render),
      Vector("rnc:smith|j/lovelace|a"),
      "no K2 for a one-letter given name: straight to K3"
    )
    assert(BlockMechanics.fallbackOf(s, BlockKey("rnc", 3, "wang|w/lovelace|a"), 50).isEmpty)

  test("coauthor context is withheld above coauthorContextMaxTeamSize (counted, not silent)"):
    val w = work("journals/gen/K3", DblpAuthorRaw("Wei Wang"), DblpAuthorRaw("Ada Lovelace"))
    val key = BlockKey("rng", 2, "wang|wei")
    assert(BlockMechanics.fallbackOf(sig(w, 1), key, 1).isEmpty)
    assert(BlockMechanics.contextDegenerate(sig(w, 1), key, 1))
    assert(!BlockMechanics.contextDegenerate(sig(w, 1), key, 50))

  test("block status from the member count (maxBlockSize 3)"):
    assertEquals(
      BlockMechanics.status(BlockKey("id-orcid", 0, Orcid), 1, 3),
      Some(BlockStatus.IDENTIFIER_GROUP)
    )
    assertEquals(
      BlockMechanics.status(BlockKey("id-orcid", 0, Orcid), 9, 3),
      Some(BlockStatus.IDENTIFIER_GROUP)
    )
    assertEquals(BlockMechanics.status(BlockKey("rn", 1, "wang|w"), 1, 3), None)
    assertEquals(
      BlockMechanics.status(BlockKey("rn", 1, "wang|w"), 2, 3),
      Some(BlockStatus.EMITTED)
    )
    assertEquals(
      BlockMechanics.status(BlockKey("rn", 1, "wang|w"), 3, 3),
      Some(BlockStatus.EMITTED)
    )
    assertEquals(
      BlockMechanics.status(BlockKey("rn", 1, "wang|w"), 4, 3),
      Some(BlockStatus.OVERSIZE_FALLBACK)
    )
    assertEquals(
      BlockMechanics.status(BlockKey("rdp", 1, "1|10.1234/x"), 4, 3),
      Some(BlockStatus.OVERSIZE_UNRESOLVED)
    )
    assertEquals(
      BlockMechanics.status(BlockKey("rnc", 3, "wang|w/lovelace|a"), 4, 3),
      Some(BlockStatus.OVERSIZE_UNRESOLVED)
    )

  // Members: W1#1, W2#1, W3#1, W3#2 (W3 has two authors). Six pairs by hand:
  // (W1#1,W2#1) (W1#1,W3#1) (W1#1,W3#2) (W2#1,W3#1) (W2#1,W3#2) emitted; (W3#1,W3#2) same work.
  test("pair enumeration of a 4-member block: 5 emitted, 1 same-work, hand-counted"):
    val w1 = work("journals/gen/W1", DblpAuthorRaw("Wei Wang 0001"))
    val w2 = work("journals/gen/W2", DblpAuthorRaw("Wei Wang 0002"))
    val w3 = work("journals/gen/W3", DblpAuthorRaw("Wei Wang"), DblpAuthorRaw("Wen Wang"))
    val e = BlockMechanics.enumerate(Vector(sig(w3, 2), sig(w1, 1), sig(w3, 1), sig(w2, 1)))
    assertEquals(e.emitted.size, 5)
    assertEquals(e.eligible, 5L)
    assertEquals(e.sameWork, 1L)
    assertEquals(e.covered, 0L)
    assertEquals(e.ineligible, 0L)
    assert(e.emitted.forall((a, b) => a.ref.value < b.ref.value), "canonical order")

  test("a pair sharing an ORCID (no conflict) is covered by the identifier group, not emitted"):
    val w1 = work("journals/gen/W1", DblpAuthorRaw("Wei Wang 0001", Some(Orcid)))
    val w2 = work("journals/gen/W2", DblpAuthorRaw("Wei Wang 0002", Some(Orcid)))
    val w3 = work("journals/gen/W3", DblpAuthorRaw("Wei Wang"), DblpAuthorRaw("Wen Wang"))
    val e = BlockMechanics.enumerate(Vector(sig(w1, 1), sig(w2, 1), sig(w3, 1), sig(w3, 2)))
    assertEquals(e.emitted.size, 4)
    assertEquals(e.covered, 1L)
    assertEquals(e.eligible, 5L)
    assertEquals(e.sameWork, 1L)

  test("pair IDs use the core formula and canonical order"):
    val w1 = work("journals/gen/W1", DblpAuthorRaw("Wei Wang 0001"))
    val w2 = work("journals/gen/W2", DblpAuthorRaw("Wei Wang 0002"))
    assertEquals(
      BlockMechanics.pairId(sig(w1, 1), sig(w2, 1)),
      BlockMechanics.pairId(sig(w2, 1), sig(w1, 1))
    )
    assertEquals(BlockMechanics.pairId(sig(w1, 1), sig(w1, 1)), None, "a self-pair has no ID")
