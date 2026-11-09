package scholarchain.core.blocking

import scholarchain.core.{Fixtures, P4Fixtures}
import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.id.SourceRecordId
import scholarchain.core.model.{ExternalIdentifier, SourceAuthor, SourceWork}
import scholarchain.core.validation.{Normalize, SourceText}
import scholarchain.core.validation.FindingCode

/** Signatures, candidate records, blocks and exclusions (specification section 7). */
class CandidateRecordSuite extends munit.FunSuite:
  import P4Fixtures.*

  private def fields(fs: Vector[scholarchain.core.validation.ValidationFinding]) =
    fs.map(_.field)

  test("signature builders reproduce the field-by-field fixtures"):
    assertEquals(ResearcherSignature.forDblpMention(Fixtures.work, 1), Some(mentionSignature))
    assertEquals(ResearcherSignature.forSourceAuthor(sourceWork, 1), Some(authorSignature))
    assertEquals(ResearcherSignature.forDblpMention(Fixtures.work, 3), None)
    val person = ResearcherSignature.forPerson(P4Fixtures.person).get
    assertEquals(person.ref.value, "orcid-record:0000-0002-1825-0097")
    assertEquals(person.claimedWorkDois, Vector("10.1234/example"), "11589/246923 is not a DOI")
    assertEquals(
      person.affiliations,
      Vector("Example University", "Example Institute", "Example Startup")
    )
    assertEquals(ResearcherSignature.validate(person, "s"), Vector.empty)

  test("R1: forDblpMention uses normalized DBLP pids only; validate requires normalized pids"):
    def pid(raw: String, normalized: Option[String]) =
      ExternalIdentifier(IdentifierScheme.DBLP_PID, raw, normalized, Fixtures.dblpProvenance)
    val ids = Vector(
      pid("https://dblp.org/pid/249/8541-1", Some("249/8541-1")),
      pid("not a pid", None)
    )
    val first = Fixtures.work.authors(0).copy(sourceAuthorIds = ids)
    val work = Fixtures.work.copy(authors = Vector(first, Fixtures.work.authors(1)))
    val s = ResearcherSignature.forDblpMention(work, 1).get
    assertEquals(s.dblpPids, Vector("249/8541-1"))
    assertEquals(ResearcherSignature.validate(s, "s"), Vector.empty)
    val raw = s.copy(dblpPids = Vector("https://dblp.org/pid/249/8541-1"))
    assertEquals(fields(ResearcherSignature.validate(raw, "s")), Vector("s.dblpPids"))

  /** A Crossref work whose `name` values differ from their given/family parts. */
  private val crossrefWork: SourceWork =
    val id = SourceRecordId.parse("crossref:10.1234/x").toOption.get
    def author(position: Int, g: String, f: String, name: String) = SourceAuthor(
      position,
      name,
      Normalize.name(name),
      Vector.empty,
      Vector.empty,
      Vector.empty,
      givenName = Some(g),
      familyName = Some(f)
    )
    val provenance = openAlexProvenance.copy(sourceType = SourceType.CROSSREF)
    SourceWork(
      sourceRecordId = id,
      source = SourceType.CROSSREF,
      title = "A Title Here",
      normalizedTitle = Normalize.title("A Title Here"),
      doi = Some(SourceText("10.1234/x", Some("10.1234/x"))),
      externalIds = Vector.empty,
      authors = Vector(
        author(1, "Wei", "Wang", "Wang Wei"),
        author(2, "Jan", "van der Berg", "J. van der Berg")
      ),
      findings = Vector.empty,
      provenance = provenance.copy(sourceRecordId = Some(id))
    )

  test("R6: coauthor names are the coauthors' primary SignatureNames (Crossref parts)"):
    val second = ResearcherSignature.forSourceAuthor(crossrefWork, 2).get
    assertEquals(second.coauthorDisplayNames, Vector("Wei Wang"))
    assertEquals(Blocking.coauthorKeys(second), Vector("wang|w"))
    val first = ResearcherSignature.forSourceAuthor(crossrefWork, 1).get
    val rn = Blocking.researcherKeys(first).keys.filter(_.kind == "rn").map(_.payload)
    assertEquals(rn, Vector("wang|w"), "equal to position 1's own rn payload")

  test("R6: an OpenAlex author without parts contributes only its name as a coauthor"):
    assertEquals(author1.rawName, Some("A. Example"))
    val second = ResearcherSignature.forSourceAuthor(sourceWork, 2).get
    assertEquals(second.coauthorDisplayNames, Vector("Ada Example"))
    assertEquals(SignatureNames.primary(author1), "Ada Example")
    assertEquals(SignatureNames.primary(Fixtures.work.authors(0)), "Ada Example")

  test("R6: forSourceWork author names are primary SignatureNames; firstKeyEqual with DBLP"):
    val source = WorkSignature.forSourceWork(crossrefWork).get
    assertEquals(source.authorDisplayNames, Vector("Wei Wang", "Jan van der Berg"))
    val dblp = WorkSignature.forDblpWork(Fixtures.work, None).get
    val weiWang = dblp.copy(authorDisplayNames = Vector("Wei Wang"))
    assertEquals(CandidateFeatures.work(weiWang, source).get("authors.firstKeyEqual"), Some(1.0))

  test("work signatures: DBLP venue text comes from the D-f sidecar"):
    val dblp = WorkSignature.forDblpWork(Fixtures.work, Some(dblpMetadata)).get
    assertEquals(dblp.venueText, Some("EXAMPLE"))
    assertEquals(dblp.dois, Vector("10.1234/example"))
    assertEquals(WorkSignature.forDblpWork(Fixtures.work, None).get.venueText, None)
    val source = WorkSignature.forSourceWork(sourceWork).get
    assertEquals(source.openalexIds, Vector("W1000000001"))
    assertEquals(source.venueText, Some("Example Conference"))
    assertEquals(WorkSignature.validate(dblp, "w"), Vector.empty)
    assertEquals(WorkSignature.validate(source, "w"), Vector.empty)
    val venue = CandidateFeatures.work(dblp, source.copy(venueText = Some("Example")))
    assertEquals(venue.get("venue.tokenJaccard"), Some(1.0))

  test("signature digests: digest(\"candidate-signature\", canonical JSON)"):
    assertEquals(CandidateSignature.digestOf(mentionSignature), mentionDigest)
    assertEquals(CandidateSignature.digestOf(authorSignature), authorDigest)

  test("the fixture candidate is consistent with blocking and features"):
    val keysA = Blocking.researcherKeys(mentionSignature).keys.map(_.render).toSet
    val keysB = Blocking.researcherKeys(authorSignature).keys.map(_.render).toSet
    assertEquals(keysA.intersect(keysB), Set(rdpKey, rnKey))
    assertEquals(candidate.blockIds, Vector(rdpKey, rnKey).map(BlockId.of("blocking-v1", _)))
    assertEquals(
      CandidatePair.canonical(sourceAuthorRef, mentionRef),
      Some((mentionRef, sourceAuthorRef))
    )
    val computed = CandidatePair.pairId(CandidateEntityKind.RESEARCHER, mentionRef, sourceAuthorRef)
    assertEquals(computed, pairId)
    assertEquals(
      MatchCandidate.inputDigest(pairId, mentionDigest, authorDigest, CandidateFeatures.Version),
      candidate.inputDigest
    )
    assertEquals(MatchCandidate.validate(candidate), Vector.empty)
    assert(Blocking.eligibleResearcher(mentionSignature, authorSignature))

  test("MatchCandidate validation: order, formula, id keys, features, no decision fields"):
    val swapped = candidate.copy(refA = sourceAuthorRef, refB = mentionRef)
    assert(MatchCandidate.validate(swapped).exists(_.code == FindingCode.PAIR_ORDER_INVALID))
    val idKey = candidate.copy(blockKeys = Vector("id-orcid:0000-0002-1825-0097"))
    assert(fields(MatchCandidate.validate(idKey)).contains("blockKeys[0]"))
    val unrounded = candidate.copy(features = candidate.features + ("name.jw" -> (1.0 / 3.0)))
    assertEquals(fields(MatchCandidate.validate(unrounded)), Vector("features.name.jw"))
    val unknown = candidate.copy(features = candidate.features + ("score" -> 0.5))
    assertEquals(fields(MatchCandidate.validate(unknown)), Vector("features.score"))
    val digest = candidate.copy(inputDigest = "0" * 64)
    assertEquals(fields(MatchCandidate.validate(digest)), Vector("inputDigest"))
    val keys = ujson.read(Fixtures.golden("match-candidate-v1")).obj.keys.toSet
    assert(!keys.exists(k => k.contains("confidence") || k.contains("decision") || k == "score"))

  test("CandidateSignature validation: one signature matching entityKind, digest checked"):
    assertEquals(CandidateSignature.validate(signature), Vector.empty)
    val both = signature.copy(work = WorkSignature.forSourceWork(sourceWork))
    assertEquals(fields(CandidateSignature.validate(both)), Vector("entityKind"))
    val tampered = signature.copy(researcher = Some(authorSignature.copy(teamSize = Some(3))))
    assertEquals(fields(CandidateSignature.validate(tampered)), Vector("signatureDigest"))

  test("CandidateBlock validation: status, levels, lineage and pair counts"):
    assertEquals(CandidateBlock.validate(block), Vector.empty)
    assert(!block.identifierGroupLarge)
    val oversize = block.copy(maxBlockSize = 1)
    assertEquals(fields(CandidateBlock.validate(oversize)), Vector("status"))
    val fallback = oversize.copy(
      status = BlockStatus.OVERSIZE_FALLBACK,
      eligiblePairCount = 0,
      emittedPairCount = 0
    )
    assertEquals(CandidateBlock.validate(fallback), Vector.empty)
    val rnc = BlockKey("rnc", 3, "example|a/sample|b")
    val unresolved = fallback.copy(
      blockId = Blocking.blockId(rnc),
      kind = "rnc",
      level = 3,
      renderedKey = rnc.render,
      status = BlockStatus.OVERSIZE_UNRESOLVED,
      parentBlockId = Some(rnBlockId)
    )
    assertEquals(CandidateBlock.validate(unresolved), Vector.empty)
    assertEquals(
      fields(CandidateBlock.validate(unresolved.copy(parentBlockId = None))),
      Vector("parentBlockId")
    )
    val idKey = BlockKey("id-orcid", 0, "0000-0002-1825-0097")
    val group = block.copy(
      blockId = Blocking.blockId(idKey),
      kind = idKey.kind,
      level = 0,
      renderedKey = idKey.render,
      status = BlockStatus.IDENTIFIER_GROUP,
      maxBlockSize = 1,
      eligiblePairCount = 0,
      emittedPairCount = 0
    )
    assertEquals(CandidateBlock.validate(group), Vector.empty)
    assert(group.identifierGroupLarge)
    val badId = block.copy(renderedKey = "rn:other|x")
    assert(CandidateBlock.validate(badId).exists(_.code == FindingCode.MALFORMED_STABLE_ID))
    val empty = block.copy(memberCount = 0)
    assert(fields(CandidateBlock.validate(empty)).contains("memberCount"))
    val badDigest = block.copy(membersDigest = "sha256:" + blockMembersDigest)
    assertEquals(fields(CandidateBlock.validate(badDigest)), Vector("membersDigest"))
    val tooManyPairs = block.copy(eligiblePairCount = 2)
    assertEquals(fields(CandidateBlock.validate(tooManyPairs)), Vector("eligiblePairCount"))
    val huge = block.copy(
      status = BlockStatus.OVERSIZE_FALLBACK,
      memberCount = 5000000000L,
      eligiblePairCount = 9000000000000000000L,
      emittedPairCount = 0
    )
    assertEquals(CandidateBlock.validate(huge), Vector.empty, "n(n-1)/2 beyond Long is exact")

  test("membership digest: the fixture value and the formula"):
    assertEquals(
      CandidateBlockMembers.digest("blocking-v1", rnBlockId, Vector(mentionRef, sourceAuthorRef)),
      blockMembersDigest
    )
    val formula = scholarchain.core.id.Hashing.digest(
      "candidate-block-members",
      "blocking-v1",
      rnBlockId.value,
      mentionRef.value,
      sourceAuthorRef.value
    )
    assertEquals(formula, blockMembersDigest)

  test("member verifier: the fixture group is verified"):
    val v = CandidateBlockMembers.Verifier(block)
    assertEquals(blockMembers.flatMap(v.accept), Vector.empty)
    assert(!v.verified, "not verified before finish")
    assertEquals(v.finish(), Vector.empty)
    assert(v.verified)
    assertEquals(CandidateBlockMembers.verify(block, blockMembers), Vector.empty)
    assertEquals(CandidateBlockMember.validate(blockMembers(0)), Vector.empty)

  private def rejected(members: Vector[CandidateBlockMember], b: CandidateBlock = block) =
    val v = CandidateBlockMembers.Verifier(b)
    val findings = members.flatMap(v.accept) ++ v.finish()
    assert(!v.verified)
    assert(findings.nonEmpty && findings.forall(_.rejects))
    findings.map(_.field)

  private val third = ref("source-author:openalex:W1000000001#2")

  test("member verifier rejects missing, extra, duplicate and reordered members"):
    val m1 = blockMembers(0)
    val m2 = blockMembers(1)
    assertEquals(rejected(Vector(m1)), Vector("memberCount", "membersDigest"))
    assert(rejected(Vector(m1, m2, member(3, third))).contains("members[2]"), "extra")
    assertEquals(
      rejected(Vector(m1, m1, m2)),
      Vector("members[1].ordinal", "members[1].ref", "members[2]", "memberCount", "membersDigest")
    )
    val reordered = Vector(m2.copy(ordinal = 1), m1.copy(ordinal = 2))
    assertEquals(rejected(reordered), Vector("members[1].ref", "membersDigest"))

  test("member verifier rejects ordinal gaps and ordinals below 1"):
    val gap = Vector(blockMembers(0), blockMembers(1).copy(ordinal = 3))
    assertEquals(rejected(gap), Vector("members[1].ordinal"))
    val zero = Vector(blockMembers(0).copy(ordinal = 0), blockMembers(1).copy(ordinal = 1))
    assertEquals(rejected(zero), Vector("members[0].ordinal", "members[0].ordinal"))

  test("member verifier rejects a wrong blockId, blockingVersion, runId or provenance"):
    val m1 = blockMembers(0)
    val m2 = blockMembers(1)
    val other = Blocking.blockId(BlockKey("rn", 1, "other|x"))
    assert(rejected(Vector(m1, m2.copy(blockId = other))).contains("members[1].blockId"))
    assert(
      rejected(Vector(m1, m2.copy(blockingVersion = "blocking-v9")))
        .contains("members[1].blockingVersion")
    )
    val otherRun = Fixtures.upstreamRunId
    val wrongRun = m2.copy(runId = otherRun, provenance = m2.provenance.copy(runId = otherRun))
    val runFields = rejected(Vector(m1, wrongRun))
    assert(runFields.contains("members[1].runId") && runFields.contains("members[1].provenance"))
    val inputs = m2.provenance.copy(inputRunIds = Vector(Fixtures.runId, Fixtures.upstreamRunId))
    assert(rejected(Vector(m1, m2.copy(provenance = inputs))).contains("members[1].provenance"))

  test("member verifier rejects a digest mismatch and a count mismatch"):
    val wrongDigest = block.copy(membersDigest = "0" * 64)
    assertEquals(rejected(blockMembers, wrongDigest), Vector("membersDigest"))
    val wrongCount = block.copy(memberCount = 3)
    assertEquals(rejected(blockMembers, wrongCount), Vector("memberCount"))
    val v = CandidateBlockMembers.Verifier(block)
    blockMembers.foreach(v.accept)
    assertEquals(v.finish(), Vector.empty)
    assertEquals(v.finish().map(_.field), Vector("members"), "finish twice")
    assert(!v.verified)

  test("BlockingExclusion: a source-level ref with a degenerate reason"):
    assertEquals(BlockingExclusion.validate(exclusion), Vector.empty)
    val researcher = exclusion.copy(ref = Fixtures.orcidRef)
    assertEquals(fields(BlockingExclusion.validate(researcher)), Vector("ref"))
