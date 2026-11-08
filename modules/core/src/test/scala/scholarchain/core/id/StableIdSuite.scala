package scholarchain.core.id

import scholarchain.core.Fixtures
import scholarchain.core.Fixtures.right
import scholarchain.core.enums.SourceType
import scholarchain.core.time.TimeWindow

class StableIdSuite extends munit.FunSuite:

  // Golden vectors were computed independently of this code, in Bash:
  //   printf '%s\000%s\000%s' 'researcher' 'er-v1' \
  //     'mention:dblp:conf/example/Example2024#1' | sha256sum
  //   => c4e812f0160a99db770b08fea6f077793278dd71f694ba4285b2420e522951a5
  test("ResearcherId.scholarChain matches the independently computed golden vector"):
    assertEquals(
      ResearcherId.scholarChain("er-v1", Fixtures.mentionId(1)).value,
      "sc-researcher:v1:c4e812f0160a99db770b08fea6f077793278dd71f694ba4285b2420e522951a5"
    )

  //   R=c4e812f0160a99db770b08fea6f077793278dd71f694ba4285b2420e522951a5
  //   printf '%s\000%s\000%s\000%s\000%s\000%s' 'coauthor-edge' \
  //     'orcid:0000-0002-1825-0097' "sc-researcher:v1:$R" '2015' '2026' 'er-v1' | sha256sum
  //   => c116afa03ef9fe981eee505c507bd79ba787d91873cb23e47520c9fcff371caa
  test("CoauthorEdgeId matches the golden vector and ignores argument order of the pair"):
    val expected =
      "coauthor:v1:c116afa03ef9fe981eee505c507bd79ba787d91873cb23e47520c9fcff371caa"
    val p1 = CanonicalPair.of(Fixtures.scResearcher, Fixtures.orcidResearcher).get
    val p2 = CanonicalPair.of(Fixtures.orcidResearcher, Fixtures.scResearcher).get
    assertEquals(CoauthorEdgeId.of(p1, Fixtures.window, "er-v1").value, expected)
    assertEquals(CoauthorEdgeId.of(p2, Fixtures.window, "er-v1").value, expected)

  test("CoauthorEdgeId changes with the window and with the policy version"):
    val base = CoauthorEdgeId.of(Fixtures.pair, Fixtures.window, "er-v1")
    assertNotEquals(CoauthorEdgeId.of(Fixtures.pair, TimeWindow(2015, 2025), "er-v1"), base)
    assertNotEquals(CoauthorEdgeId.of(Fixtures.pair, TimeWindow(2014, 2026), "er-v1"), base)
    assertNotEquals(CoauthorEdgeId.of(Fixtures.pair, Fixtures.window, "er-v2"), base)

  //   printf '%s\000%s\000%s\000%s\000%s' 'match-decision' \
  //     'mention:dblp:conf/example/Example2024#1' 'orcid:0000-0002-1825-0097' 'er-v1' \
  //     'run-3f1c2a4e-8b7d-4c6a-9e5f-0123456789ab' | sha256sum
  //   => 87e47ec106c4ef5908b343c292738558b4ac257de05aeef1d4c346f240223be7
  test("MatchDecisionId matches the golden vector"):
    assertEquals(
      Fixtures.matchDecision.decisionId.value,
      "match:v1:87e47ec106c4ef5908b343c292738558b4ac257de05aeef1d4c346f240223be7"
    )

  //   printf '%s' 'Héllo' | sha256sum   (composed U+00E9, bytes 48 c3 a9 6c 6c 6f)
  //   => e55e74942644bbaa62a416dfbb15e22e466667011e0bea0be15207b4decb65e5
  test("textHash NFC-normalizes before hashing (decomposed and composed text agree)"):
    val expected = "sha256:e55e74942644bbaa62a416dfbb15e22e466667011e0bea0be15207b4decb65e5"
    assertEquals(Hashing.textHash("Héllo"), expected)
    assertEquals(Hashing.textHash("Héllo"), expected)

  test("digest separates fields unambiguously and refuses NUL inside a field"):
    assertNotEquals(Hashing.digest("d", "ab", "c"), Hashing.digest("d", "a", "bc"))
    assertNotEquals(Hashing.digest("d", "a"), Hashing.digest("e", "a"))
    intercept[IllegalArgumentException](Hashing.digest("d", "a\u0000b"))

  test("WorkId is dblp:<native key>, kept verbatim (no trimming or case folding)"):
    assertEquals(Fixtures.workId.value, "dblp:conf/example/Example2024")
    assertNotEquals(right(WorkId.dblp("conf/example/A")), right(WorkId.dblp("conf/example/a")))
    assert(WorkId.dblp(" conf/example/A").isLeft, "leading whitespace must be rejected")
    assert(WorkId.parse("doi:10.1234/example").isLeft, "enrichment IDs are not WorkIds")
    assert(WorkId.parse("openalex:W1").isLeft)

  test("SourceRecordId uses v1 source namespaces only"):
    assertEquals(right(SourceRecordId.of(SourceType.OPENALEX, "W1")).value, "openalex:W1")
    assert(SourceRecordId.parse("s2:abc").isLeft, "Semantic Scholar is deferred in v1")
    assert(SourceRecordId.parse("dblp:").isLeft)
    assert(SourceRecordId.parse("dblp:a b").isLeft)
    assert(SourceRecordId.parse("dblp:a\u0001b").isLeft)
    assert(SourceRecordId.parse("dblp:é").isLeft, "non-NFC IDs are rejected")
    assert(SourceRecordId.parse("dblp:" + "x" * 600).isLeft)

  test("AuthorMentionId is mention:<workId>#<position> with a 1-based position"):
    val m = Fixtures.mentionId(3)
    assertEquals(m.value, "mention:dblp:conf/example/Example2024#3")
    assertEquals(m.workId, Fixtures.workId)
    assertEquals(m.position, 3)
    assert(AuthorMentionId.of(Fixtures.workId, 0).isLeft)
    assert(AuthorMentionId.parse("mention:dblp:x#0").isLeft)
    assert(AuthorMentionId.parse("mention:openalex:W1#1").isLeft)

  test("ResearcherId accepts a checksum-valid ORCID or a versioned ScholarChain hash only"):
    assert(ResearcherId.fromValidatedOrcid("0000-0002-1825-0097").isRight)
    assert(ResearcherId.fromValidatedOrcid("0000-0002-1825-0098").isLeft, "bad check digit")
    assert(ResearcherId.parse("openalex:A123").isLeft, "OpenAlex IDs are external IDs in v1")
    assert(ResearcherId.parse("sc-researcher:v1:" + "A" * 64).isLeft, "uppercase hex")
    assert(ResearcherId.parse("sc-researcher:v1:" + "a" * 63).isLeft, "short hash")
    assert(ResearcherId.parse("sc-researcher:v2:" + "a" * 64).isLeft, "unknown formula version")

  test("Orcid check digit handles the X check character"):
    // 0000-0002-1694-233X is a published ORCID documentation example ending in X.
    assert(Orcid.isValid("0000-0002-1694-233X"))
    assert(!Orcid.isValid("0000-0002-1694-2330"))

  test("the researcher anchor is the code-point-smallest member mention"):
    val members = Vector(Fixtures.mentionId(2), Fixtures.mentionId(10), Fixtures.mentionId(1))
    assertEquals(ResearcherId.anchorOf(members), Some(Fixtures.mentionId(1)))
    assertEquals(ResearcherId.anchorOf(Vector.empty), None)

  test("hash-based IDs reject a wrong prefix or a malformed digest"):
    assert(CoauthorEdgeId.parse("coauthor:v1:" + "0" * 64).isRight)
    assert(CoauthorEdgeId.parse("edge:v1:" + "0" * 64).isLeft)
    assert(MatchDecisionId.parse("match:v1:" + "g" * 64).isLeft)
