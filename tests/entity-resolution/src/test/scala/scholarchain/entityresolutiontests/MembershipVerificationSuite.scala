package scholarchain.entityresolutiontests

import scholarchain.core.blocking.{BlockId, BlockStatus, Blocking, CandidateBlock}
import scholarchain.core.blocking.{CandidateBlockMember, CandidateBlockMembers}
import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.enums.IdentifierScheme
import scholarchain.core.id.RunId
import scholarchain.core.model.ExactIdentifierGroup
import scholarchain.entityresolution.io.{Loaded, Origin}
import scholarchain.entityresolution.resolve.Resolver
import scholarchain.entityresolution.review.{ReviewInputs, VerifiedMembership}
import scholarchain.entityresolutiontests.ErKit.*

// Requirement 5: block membership is used only after CandidateBlockMembers.Verifier ran to
// completion over every block; every defect fails closed for the WHOLE input, and a truncated
// ExactIdentifierGroup is never used as complete membership.
class MembershipVerificationSuite extends munit.FunSuite:
  private val key = "id-doi:10.5555/members"
  private val refs: Vector[String] = (1 to 12).map(i => f"dblp:conf/et/M$i%02d").toVector

  private def block(
      rs: Vector[String],
      renderedKey: String = key,
      version: String = Blocking.Version,
      run: RunId = blockingRunId,
      count: Option[Long] = None,
      digestRefs: Option[Vector[String]] = None
  ): CandidateBlock =
    val id = BlockId.of(version, renderedKey)
    val digest = CandidateBlockMembers.digest(version, id, digestRefs.getOrElse(rs).map(ref))
    CandidateBlock(
      blockId = id,
      blockingVersion = version,
      entityKind = CandidateEntityKind.WORK,
      kind = renderedKey.takeWhile(_ != ':'),
      level = 0,
      renderedKey = renderedKey,
      status = BlockStatus.IDENTIFIER_GROUP,
      memberCount = count.getOrElse(rs.size.toLong),
      membersDigest = digest,
      eligiblePairCount = 0,
      emittedPairCount = 0,
      coveredPairCount = 0,
      maxBlockSize = 200,
      runId = run,
      provenance = derivedProv.copy(runId = run)
    )

  private def lines(b: CandidateBlock, rs: Vector[String], ordinals: Vector[Long]) =
    rs.zip(ordinals).map { (r, o) =>
      CandidateBlockMember(b.blockId, o, ref(r), b.blockingVersion, b.runId, b.provenance)
    }

  private def inOrder(b: CandidateBlock, rs: Vector[String]): Vector[CandidateBlockMember] =
    lines(b, rs, rs.indices.map(_ + 1L).toVector)

  private def lb(bs: CandidateBlock*): Vector[Loaded[CandidateBlock]] = loaded(bs.toVector)

  private def lm(ms: Vector[CandidateBlockMember]): Vector[Loaded[CandidateBlockMember]] =
    ms.zipWithIndex.map((m, i) => Loaded(m, Origin("et", "members", "0" * 64, i + 1L)))

  private def check(bs: Vector[CandidateBlock], ms: Vector[CandidateBlockMember]) =
    VerifiedMembership.verify(loaded(bs), lm(ms))

  private def rejected(
      bs: Vector[CandidateBlock],
      ms: Vector[CandidateBlockMember],
      why: String
  ): Unit =
    val r = check(bs, ms)
    assert(r.isLeft, s"$why: accepted $r")

  private val good = block(refs)

  test("a complete, ordered block of 12 members verifies; membership is in ordinal order") {
    val vm = right(VerifiedMembership.verify(lb(good), lm(inOrder(good, refs))))
    assertEquals(vm.members(good.blockId).map(_.value), refs)
    assertEquals(vm.memberCount, 12)
  }

  test("members fed in lexicographic ordinal order (1, 10, 11, 12, 2, ...) are rejected") {
    val lexical = (1 to 12).map(_.toString).sorted.map(_.toLong).toVector
    assertEquals(lexical.take(5), Vector(1L, 10L, 11L, 12L, 2L), "precondition")
    val byOrdinal = lexical.map(o => refs((o - 1).toInt))
    rejected(Vector(good), lines(good, byOrdinal, lexical), "lexicographic ordinal order")
    rejected(Vector(good), lines(good, refs, lexical), "ordinals out of numeric order")
  }

  test("a missing, extra, duplicate or swapped member is rejected") {
    val all = inOrder(good, refs)
    rejected(Vector(good), all.patch(5, Nil, 1), "missing member")
    val extra = lines(good, Vector("dblp:conf/et/M13"), Vector(13L))
    rejected(Vector(good), all ++ extra, "extra member")
    rejected(Vector(good), all.patch(6, Vector(all(5)), 0), "duplicate member line")
    rejected(Vector(good), all.updated(3, all(4)).updated(4, all(3)), "swapped members")
    rejected(Vector(good), Vector.empty, "a block without member lines")
  }

  test("an ordinal gap is rejected even when the refs are complete and ordered") {
    val gap = (1L to 5L).toVector ++ (7L to 13L).toVector
    rejected(Vector(good), lines(good, refs, gap), "ordinal gap")
  }

  test("a wrong run, blockingVersion, blockId or provenance on a member is rejected") {
    val all = inOrder(good, refs)
    val m = all(2)
    def bad(x: CandidateBlockMember, why: String) =
      rejected(Vector(good), all.updated(2, x), why)
    bad(m.copy(runId = otherRunId, provenance = m.provenance.copy(runId = otherRunId)), "run")
    bad(m.copy(blockingVersion = "blocking-v0"), "blockingVersion")
    bad(m.copy(provenance = m.provenance.copy(inputRunIds = Vector(otherRunId))), "provenance")
    bad(m.copy(blockId = BlockId.of(Blocking.Version, "id-doi:10.5555/other")), "blockId")
  }

  test("a count or digest mismatch is rejected") {
    rejected(Vector(block(refs, count = Some(11L))), inOrder(good, refs), "count 11")
    val wrongDigest = block(refs, digestRefs = Some(refs.reverse))
    rejected(Vector(wrongDigest), inOrder(wrongDigest, refs), "digest of other refs")
  }

  test("duplicate block records are rejected") {
    rejected(Vector(good, good), inOrder(good, refs), "duplicate CandidateBlock")
  }

  test("one bad block rejects the whole input; nothing is partially verified") {
    val other = block(refs.take(3), renderedKey = "id-doi:10.5555/second")
    val ms = inOrder(good, refs) ++ inOrder(other, refs.take(3)).patch(1, Nil, 1)
    val r = check(Vector(good, other), ms)
    assert(r.isLeft, s"a partially valid input was accepted: $r")
  }

  // ------------------------------------------------------------------ verified inputs

  private val title = "Truncated Group Paper"
  private val nia = Vector("Nia Example" -> Vector.empty[(IdentifierScheme, String)])
  private val doiData = Data(
    Vector(dblpWork("conf/et/G1", title, Some("10.5555/g1"), nia)),
    sourceWorks = Vector(
      oaWork("W8400000001", title, Some("10.5555/g1"), nia),
      crossrefWork("10.5555/g1", title, Vector("Nia" -> "Example"))
    )
  )
  private val g1Refs = Vector("crossref:10.5555/g1", "dblp:conf/et/G1", "openalex:W8400000001")

  private def isDoiG1(g: ExactIdentifierGroup): Boolean =
    g.scheme == IdentifierScheme.DOI && g.normalizedValue == "10.5555/g1"

  private def withGroup(in: ReviewInputs, g: Option[ExactIdentifierGroup]): ReviewInputs =
    in.copy(groups = in.groups.filterNot(x => isDoiG1(x.value)) ++ loaded(g.toVector))

  private def truncated(limit: Int): ExactIdentifierGroup =
    val members = g1Refs.map(ref)
    right(ExactIdentifierGroup.of(IdentifierScheme.DOI, "10.5555/g1", members, limit, derivedProv))

  test("precondition: the DOI group block has three verified members") {
    val v = verified(doiData)
    val b = v.vm.blocks.values.find(_.renderedKey == "id-doi:10.5555/g1").get
    assertEquals(v.vm.members(b.blockId).map(_.value), g1Refs)
  }

  test("a truncated group listing the smallest prefix is consistent; pairs use full membership") {
    val g = truncated(1)
    assert(g.truncated && g.members.size == 1, s"precondition: $g")
    val v = right(verifyInputs(withGroup(inputs(doiData), Some(g))))
    val pairs = Resolver.pairs(v, CandidateEntityKind.WORK)
    val refPairs = pairs.map(p => Set(p.a.ref.value, p.b.ref.value))
    assert(refPairs.contains(Set("dblp:conf/et/G1", "openalex:W8400000001")), refPairs)
    assert(refPairs.contains(Set("crossref:10.5555/g1", "dblp:conf/et/G1")), refPairs)
  }

  test("a truncated group whose members are not the verified prefix is rejected") {
    val g = truncated(1).copy(members = Vector(ref("openalex:W8400000001")))
    assert(verifyInputs(withGroup(inputs(doiData), Some(g))).isLeft)
  }

  test("a group whose memberCount differs from the verified block is rejected") {
    val g = truncated(2).copy(memberCount = 4L)
    assert(verifyInputs(withGroup(inputs(doiData), Some(g))).isLeft)
  }

  test("a verified identifier block without its exact-identifier group is rejected") {
    assert(verifyInputs(withGroup(inputs(doiData), None)).isLeft)
  }

  test("a truncated group without a verified block (OpenAlex author IDs) fails closed") {
    val members = Vector(oaAuthor("W8400000001"), "source-author:crossref:10.5555/g1#1").map(ref)
    val scheme = IdentifierScheme.OPENALEX
    val g = right(ExactIdentifierGroup.of(scheme, "A9000000001", members, 1, derivedProv))
    assert(g.truncated, "precondition")
    val in = inputs(doiData)
    assert(verifyInputs(in.copy(groups = in.groups ++ loaded(Vector(g)))).isLeft)
  }

  private def rewriteBlock(
      in: ReviewInputs,
      renderedKey: String,
      f: CandidateBlock => CandidateBlock
  ): ReviewInputs =
    val old = in.blocks.find(_.value.renderedKey == renderedKey).get.value
    val nb = f(old)
    val oldMembers = in.members.filter(_.value.blockId == old.blockId).map(_.value)
    val memberRefs = oldMembers.map(_.ref)
    val digest = CandidateBlockMembers.digest(nb.blockingVersion, nb.blockId, memberRefs)
    val fixed = nb.copy(membersDigest = digest)
    val newMembers = oldMembers.map(m =>
      m.copy(
        blockId = fixed.blockId,
        blockingVersion = fixed.blockingVersion,
        runId = fixed.runId,
        provenance = fixed.provenance
      )
    )
    in.copy(
      blocks = in.blocks.filterNot(_.value.blockId == old.blockId) ++ loaded(Vector(fixed)),
      members = in.members.filterNot(_.value.blockId == old.blockId) ++ loaded(newMembers)
    )

  test("a self-consistent block of another run passes the Verifier but not the input checks") {
    def otherRun(b: CandidateBlock) =
      b.copy(runId = otherRunId, provenance = b.provenance.copy(runId = otherRunId))
    val in = rewriteBlock(inputs(doiData), "id-doi:10.5555/g1", otherRun)
    assert(VerifiedMembership.verify(in.blocks, in.members).isRight, "precondition")
    assert(verifyInputs(in).isLeft, "a block of another run was used")
  }

  test("a self-consistent block of another blockingVersion is rejected") {
    def v0(b: CandidateBlock) =
      b.copy(blockingVersion = "blocking-v0", blockId = BlockId.of("blocking-v0", b.renderedKey))
    val in = rewriteBlock(inputs(doiData), "id-doi:10.5555/g1", v0)
    assert(VerifiedMembership.verify(in.blocks, in.members).isRight, "precondition")
    assert(verifyInputs(in).isLeft, "a block of another blocking version was used")
  }
