package scholarchain.entityresolution.review

import scholarchain.core.blocking.*
import scholarchain.core.id.{RunId, StableRef}
import scholarchain.entityresolution.io.{Loaded, Origin}
import scholarchain.entityresolution.review.ReviewFixtures.*

/** Membership verification must run `CandidateBlockMembers.Verifier` to completion over every block
  * and fail closed on any defect.
  */
class MembershipSuite extends munit.FunSuite:
  private def loaded[T](xs: Vector[T]): Vector[Loaded[T]] =
    xs.zipWithIndex.map((x, i) => Loaded(x, Origin(blockingRunId.value, "f", "0" * 64, i + 1L)))

  private val (orcidBlock, orcidMembers) =
    idGroups.find(_._1.renderedKey == s"id-orcid:$orcidAda").get

  private val blocks = loaded(idGroups.map(_._1))
  private val allMembers = idGroups.flatMap(_._2)

  private def verify(
      members: Vector[CandidateBlockMember],
      bs: Vector[Loaded[CandidateBlock]] = blocks
  ) =
    VerifiedMembership.verify(bs, loaded(members))

  private def without(m: CandidateBlockMember) = allMembers.filterNot(_ eq m)

  private def replaced(m: CandidateBlockMember, by: Vector[CandidateBlockMember]) =
    allMembers.flatMap(x => if x eq m then by else Vector(x))

  test("complete, ordered membership verifies and is returned per block") {
    val vm = right(verify(allMembers))
    assertEquals(vm.members(orcidBlock.blockId), orcidMembers.map(_.ref))
    assertEquals(vm.memberCount, allMembers.size)
    assertEquals(orcidMembers.size, 3)
  }

  test("a missing member is rejected") {
    assert(verify(without(orcidMembers(1))).isLeft)
    assert(verify(without(orcidMembers(2))).isLeft)
  }

  test("an extra member is rejected (also one appended after the last ordinal)") {
    val extra = orcidMembers.last.copy(
      ordinal = 4,
      ref = right(StableRef.parse("source-author:openalex:W1000000003#9"))
    )
    assert(verify(replaced(orcidMembers.last, Vector(orcidMembers.last, extra))).isLeft)
  }

  test("a duplicate member is rejected") {
    val dup = orcidMembers(1).copy(ordinal = 3)
    assert(verify(replaced(orcidMembers(2), Vector(dup))).isLeft)
  }

  test("misordered member lines are rejected; lines are never re-sorted before verification") {
    val swapped = Vector(orcidMembers(1), orcidMembers(0), orcidMembers(2))
    val ms = allMembers.filterNot(orcidMembers.contains) ++ swapped
    assert(verify(ms).isLeft)
    // refs out of code-point order with correct ordinals
    val reordered = Vector(
      orcidMembers(0).copy(ref = orcidMembers(1).ref),
      orcidMembers(1).copy(ref = orcidMembers(0).ref),
      orcidMembers(2)
    )
    assert(verify(allMembers.filterNot(orcidMembers.contains) ++ reordered).isLeft)
  }

  test("a member of the wrong run is rejected") {
    val other = right(RunId.parse("run-33333333-3333-4333-8333-333333333333"))
    val m = orcidMembers(0)
    val wrong = m.copy(runId = other, provenance = m.provenance.copy(runId = other))
    assert(verify(replaced(m, Vector(wrong))).isLeft)
  }

  test("a block whose membersDigest does not match its member lines is rejected") {
    val tampered = orcidBlock.copy(membersDigest = "a" * 64)
    val bs = loaded(idGroups.map(_._1).map(b => if b eq orcidBlock then tampered else b))
    val r = verify(allMembers, bs)
    assert(r.left.exists(_.exists(_.contains("membersDigest"))), r)
  }

  test("a member line of an unknown block and a block without members are rejected") {
    val stray = orcidMembers(0).copy(blockId = BlockId.of(Blocking.Version, "id-orcid:none"))
    assert(verify(allMembers :+ stray).isLeft)
    assert(verify(allMembers.filterNot(orcidMembers.contains)).isLeft)
  }

  test("one bad block rejects the whole input (never partial membership)") {
    val r = verify(without(orcidMembers(1)))
    assert(r.isLeft)
    assert(r.left.exists(_.size == 1))
  }

  test("duplicate CandidateBlock records are rejected") {
    assert(verify(allMembers, blocks :+ blocks.head).isLeft)
  }
