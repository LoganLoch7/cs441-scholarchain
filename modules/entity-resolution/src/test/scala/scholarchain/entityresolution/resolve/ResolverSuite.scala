package scholarchain.entityresolution.resolve

import scholarchain.core.blocking.CandidateEntityKind.{RESEARCHER, WORK}
import scholarchain.core.enums.{IdentifierScheme, MatchOutcome}
import scholarchain.core.id.MatchDecisionId
import scholarchain.core.json.Wire
import scholarchain.core.model.{ExternalIdentifier, MatchDecision}
import scholarchain.core.validation.SourceText
import scholarchain.entityresolution.resolve.ErFixtures.*
import scholarchain.entityresolution.review.GeneratedBy
import scholarchain.entityresolution.review.ReviewFixtures.{orcidAda, orcidOther, right}

/** Decision rules on synthetic verified inputs: every path, guard and conflict. */
class ResolverSuite extends munit.FunSuite:
  private lazy val baseR = decide(base, ctx(RESEARCHER))
  private lazy val baseW = decide(base, ctx(WORK))

  test("every decision is a valid core MatchDecision with the full audit trail") {
    (baseR ++ baseW).foreach { d =>
      val m = d.decision
      val line = right(Wire.encode(m))
      assertEquals(right(Wire.decode[MatchDecision](line)), m)
      assertEquals(m.decisionId, MatchDecisionId.of(m.sourceId, m.targetId, m.policyVersion, runId))
      assertEquals(m.provenance.supportRef, Some(d.pair.pairId.value))
      assertEquals(m.provenance.inputRunIds.size, 2)
      assertEquals(m.decidedAt, createdAt)
      assertEquals(
        m.rulesFired.take(5),
        Vector(
          s"path:${d.path}",
          s"entity:${d.pair.kind}",
          "features:features-v1",
          "score:er-score-v1",
          s"thresholds:${m.policyVersion}"
        )
      )
      assert(m.rulesFired.exists(_.startsWith("score=")))
      assert(m.rulesFired.contains(s"candidate:${d.pair.pairId.value}"))
      assertEquals(m.features, d.features)
      assertEquals(m.reasonCodes, m.reasonCodes.sorted)
    }
  }

  test(
    "exact-ID pairs come from verified identifier groups, with features recomputed from signatures"
  ) {
    val d =
      byRefs(baseR, "mention:dblp:conf/fix/Example23a#1", "source-author:openalex:W1000000001#1")
    assertEquals(d.pair.generatedBy, GeneratedBy.IDENTIFIER_GROUP)
    assertEquals(d.path, MatchPath.EXACT_ID)
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED)
    assertEquals(d.decision.reasonCodes, Vector("ORCID_MATCH"))
    assertEquals(d.decision.confidence, PolicyConstants.ExactIdConfidence)
    assert(d.decision.features.contains("id.orcid.match"))
    assert(d.decision.rulesFired.contains(s"group:id-orcid:$orcidAda"))
    val person = byRefs(baseR, "mention:dblp:conf/fix/Example23a#1", s"orcid-record:$orcidAda")
    assertEquals(person.decision.decision, MatchOutcome.ACCEPTED)
    val eve =
      byRefs(baseR, "mention:dblp:conf/fix/Fourth23#2", "source-author:openalex:W1000000003#2")
    assertEquals(eve.decision.reasonCodes, Vector("ORCID_MATCH"))
  }

  test("the deterministic researcher rule: same DOI, same position, compatible name") {
    val d =
      byRefs(baseR, "mention:dblp:conf/fix/Example23b#1", "source-author:crossref:10.1000/b2#1")
    assertEquals(d.pair.generatedBy, GeneratedBy.MATCH_CANDIDATE)
    assertEquals(d.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC)
    assertEquals(d.decision.reasonCodes, Vector("DET_SAME_WORK_POSITION"))
    assertEquals(d.decision.confidence, PolicyConstants.DeterministicConfidence)
  }

  test("work exact-ID by DOI; the title guard fires on incompatible titles") {
    val d = byRefs(baseW, "dblp:conf/fix/Example23a", "openalex:W1000000001")
    assertEquals(d.decision.reasonCodes, Vector("DOI_MATCH"))
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED)
    val data = Data(
      Vector(
        work(
          "conf/fix/T1",
          "Graph Neural Processes for Extrapolation.",
          Some("10.1000/t1"),
          Vector("Ada Example" -> Vector.empty)
        )
      ),
      Vector(
        oaWork(
          "W1000000009",
          "A Completely Different Survey of Databases",
          Some("10.1000/t1"),
          Vector("Ada Example" -> Vector.empty)
        )
      )
    )
    val g = byRefs(decide(data, ctx(WORK)), "dblp:conf/fix/T1", "openalex:W1000000009")
    assertEquals(g.decision.decision, MatchOutcome.UNRESOLVED)
    assert(g.decision.reasonCodes.contains("ID_TITLE_INCOMPATIBLE"))
  }

  test("an authoritative ORCID conflict is CONFLICT whatever the names say") {
    val data = Data(
      Vector(
        work(
          "conf/fix/C1",
          "Some Title Here.",
          Some("10.1000/c1"),
          Vector("Ada Example" -> Vector(orcidOf(orcidAda)), "Bob Sample" -> Vector.empty)
        )
      ),
      Vector(
        oaWork(
          "W1000000011",
          "Some Title Here",
          Some("10.1000/c1"),
          Vector("Ada Example" -> Vector(orcidOf(orcidX)), "Bob Sample" -> Vector.empty)
        )
      ),
      candidatePairs =
        Vector("mention:dblp:conf/fix/C1#1" -> "source-author:openalex:W1000000011#1")
    )
    val d = byRefs(
      decide(data, ctx(RESEARCHER)),
      "mention:dblp:conf/fix/C1#1",
      "source-author:openalex:W1000000011#1"
    )
    assertEquals(d.decision.decision, MatchOutcome.CONFLICT)
    assertEquals(d.decision.reasonCodes, Vector("ORCID_CONFLICT"))
    assertEquals(d.path, MatchPath.EXACT_ID)
    assert(d.score.confidence > 0.95, "names and work agree, which does not matter")
  }

  test("a conflict inside a verified group: different DBLP pids on members of one ORCID group") {
    val data = Data(
      Vector(
        work(
          "conf/fix/G1",
          "First Paper Title.",
          Some("10.1000/g1"),
          Vector("Ada Example" -> Vector(orcidOf(orcidAda), pidOf(1)))
        ),
        work(
          "conf/fix/G2",
          "Second Paper Title.",
          Some("10.1000/g2"),
          Vector("Ada Example" -> Vector(orcidOf(orcidAda), pidOf(2)))
        )
      ),
      Vector(
        oaWork(
          "W1000000021",
          "First Paper Title",
          Some("10.1000/g1"),
          Vector("Ada Example" -> Vector(orcidOf(orcidAda)))
        )
      )
    )
    val v = verified(data)
    assertEquals(v.groups(s"id-orcid:$orcidAda").internalConflicts, Vector(ErScheme.DBLP_PID))
    val ds = Resolver.decide(v, ctx(RESEARCHER))
    val mm = byRefs(ds, "mention:dblp:conf/fix/G1#1", "mention:dblp:conf/fix/G2#1")
    assertEquals(mm.decision.decision, MatchOutcome.CONFLICT)
    assertEquals(mm.decision.reasonCodes, Vector("DBLP_PID_CONFLICT", "ORCID_MATCH"))
    val ms = byRefs(ds, "mention:dblp:conf/fix/G1#1", "source-author:openalex:W1000000021#1")
    assertEquals(ms.decision.decision, MatchOutcome.UNRESOLVED)
    assert(ms.decision.reasonCodes.contains("ID_GROUP_INTERNAL_CONFLICT"))
  }

  test(
    "group status CONFLICT (one ORCID on two positions of one record) blocks exact-ID acceptance"
  ) {
    val data = Data(
      Vector(
        work(
          "conf/fix/S1",
          "Shared Title Here.",
          Some("10.1000/s1"),
          Vector("Ada Example" -> Vector(orcidOf(orcidAda)), "Bob Sample" -> Vector.empty)
        )
      ),
      Vector(
        oaWork(
          "W1000000031",
          "Shared Title Here",
          Some("10.1000/s1"),
          Vector(
            "Ada Example" -> Vector(orcidOf(orcidAda)),
            "Bob Sample" -> Vector(orcidOf(orcidAda))
          )
        )
      )
    )
    val ds = decide(data, ctx(RESEARCHER))
    val d1 = byRefs(ds, "mention:dblp:conf/fix/S1#1", "source-author:openalex:W1000000031#1")
    assertEquals(d1.decision.decision, MatchOutcome.UNRESOLVED)
    assert(d1.decision.reasonCodes.contains("ID_GROUP_CONFLICT"))
    val d2 = byRefs(ds, "mention:dblp:conf/fix/S1#1", "source-author:openalex:W1000000031#2")
    assert(d2.decision.reasonCodes.contains("ID_POSITION_MISMATCH"))
    assertEquals(d2.decision.decision, MatchOutcome.UNRESOLVED)
  }

  test("group status DUPLICATE (one DOI on two DBLP records) blocks exact-ID work acceptance") {
    val data = Data(
      Vector(
        work(
          "conf/fix/D1",
          "Duplicated Paper Title.",
          Some("10.1000/d1"),
          Vector("Ada Example" -> Vector.empty)
        ),
        work(
          "journals/fix/D1",
          "Duplicated Paper Title.",
          Some("10.1000/d1"),
          Vector("Ada Example" -> Vector.empty)
        )
      )
    )
    val d = byRefs(decide(data, ctx(WORK)), "dblp:conf/fix/D1", "dblp:journals/fix/D1")
    assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED)
    assert(d.decision.reasonCodes.contains("ID_GROUP_DUPLICATE"))
  }

  test("the name guard: a shared ORCID with an incompatible name is UNRESOLVED") {
    val data = Data(
      Vector(
        work(
          "conf/fix/N1",
          "Paper One.",
          Some("10.1000/n1"),
          Vector("Ada Example" -> Vector(orcidOf(orcidY)))
        )
      ),
      Vector(
        oaWork(
          "W1000000041",
          "Other Paper",
          Some("10.1000/n2"),
          Vector("Zed Quorum" -> Vector(orcidOf(orcidY)))
        )
      )
    )
    val d = byRefs(
      decide(data, ctx(RESEARCHER)),
      "mention:dblp:conf/fix/N1#1",
      "source-author:openalex:W1000000041#1"
    )
    assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED)
    assert(d.decision.reasonCodes.contains("ID_NAME_INCOMPATIBLE"))
  }

  test("the deterministic work rule: exact title, year, author list") {
    val data = Data(
      Vector(
        work(
          "conf/fix/W1",
          "Counting Sketches Quickly.",
          None,
          Vector("Ada Example" -> Vector.empty, "Bob Sample" -> Vector.empty)
        )
      ),
      Vector(
        oaWork(
          "W1000000051",
          "Counting Sketches Quickly",
          None,
          Vector("Ada Example" -> Vector.empty, "Bob Sample" -> Vector.empty)
        )
      ),
      candidatePairs = Vector("dblp:conf/fix/W1" -> "openalex:W1000000051")
    )
    val d = byRefs(decide(data, ctx(WORK)), "dblp:conf/fix/W1", "openalex:W1000000051")
    assertEquals(d.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC)
    assertEquals(d.decision.reasonCodes, Vector("DET_TITLE_YEAR_AUTHORS"))
  }

  test("probabilistic: score bands give ACCEPTED, REJECTED and UNRESOLVED") {
    val data = Data(
      Vector(
        work(
          "conf/fix/A1",
          "Streaming Graph Sketches.",
          Some("10.1000/a01"),
          Vector(
            "Ada Example" -> Vector.empty,
            "Bob Sample" -> Vector.empty,
            "Dee Fourth" -> Vector.empty
          )
        ),
        work(
          "conf/fix/A2",
          "Sketching Dynamic Graphs.",
          Some("10.1000/a02"),
          Vector(
            "Ada Example" -> Vector.empty,
            "Bob Sample" -> Vector.empty,
            "Dee Fourth" -> Vector.empty
          )
        ),
        work(
          "conf/fix/A3",
          "Unrelated Matters.",
          Some("10.1000/a03"),
          Vector("Adam Exemplar" -> Vector.empty, "Cy Third" -> Vector.empty)
        )
      ),
      candidatePairs = Vector(
        "mention:dblp:conf/fix/A1#1" -> "mention:dblp:conf/fix/A2#1",
        "mention:dblp:conf/fix/A1#1" -> "mention:dblp:conf/fix/A3#1"
      )
    )
    val ds = decide(data, ctx(RESEARCHER))
    val hi = byRefs(ds, "mention:dblp:conf/fix/A1#1", "mention:dblp:conf/fix/A2#1")
    assertEquals(hi.path, MatchPath.PROBABILISTIC)
    // p0r3 common-name cap: identical name + two shared coauthors alone is not enough
    assert(ErFixtures.researcherPolicy.band(hi.score.confidence) == Band.ACCEPT, hi.score)
    assertEquals(hi.decision.decision, MatchOutcome.UNRESOLVED)
    assertEquals(hi.decision.reasonCodes, Vector("LLM_UNAVAILABLE", "NO_INDEPENDENT_EVIDENCE"))
    assertEquals(hi.decision.confidence, hi.score.confidence)
    assert(hi.decision.rulesFired.exists(_.startsWith("w:coauthor.jaccard:ge0.5")))
    assertEquals(hi.features.get("coauthor.shared"), Some(2.0))
    val lo = byRefs(ds, "mention:dblp:conf/fix/A1#1", "mention:dblp:conf/fix/A3#1")
    assertEquals(lo.path, MatchPath.PROBABILISTIC)
    val expected = ErFixtures.researcherPolicy.band(lo.score.confidence) match
      case Band.REJECT => MatchOutcome.REJECTED
      case Band.ACCEPT => MatchOutcome.ACCEPTED
      case _           => MatchOutcome.UNRESOLVED
    assertEquals(lo.decision.decision, expected)
    // the same pair under a reject threshold above its confidence is REJECTED
    val strict = ErFixtures.researcherPolicy.copy(reject = 0.5, llmMin = 0.5)
    val lo2 = byRefs(
      decide(data, ctx(RESEARCHER, Some(strict))),
      "mention:dblp:conf/fix/A1#1",
      "mention:dblp:conf/fix/A3#1"
    )
    if lo.score.confidence <= 0.5 then
      assertEquals(lo2.decision.decision, MatchOutcome.REJECTED)
      assertEquals(lo2.decision.reasonCodes, Vector("SCORE_REJECT"))
    val mid = ErFixtures.researcherPolicy.copy(
      reject = 0.0,
      llmMin = 0.9999,
      llmMax = 0.9999,
      accept = 0.9999
    )
    val m = byRefs(
      decide(data, ctx(RESEARCHER, Some(mid))),
      "mention:dblp:conf/fix/A1#1",
      "mention:dblp:conf/fix/A3#1"
    )
    assertEquals(m.decision.decision, MatchOutcome.UNRESOLVED)
    assertEquals(m.decision.reasonCodes, Vector("BAND_UNRESOLVED"))
  }

  test("pairs that blocking did not generate get no decision") {
    val pairs = baseR.map(d => Set(d.pair.a.ref.value, d.pair.b.ref.value))
    assert(
      !pairs.contains(Set("mention:dblp:conf/fix/Example23a#2", "mention:dblp:conf/fix/Fourth23#1"))
    )
  }

  test("an oversize identifier group is decided as star pairs around its smallest DBLP member") {
    val data = Data(
      Vector(
        work(
          "conf/fix/O1",
          "One.",
          Some("10.1000/o1"),
          Vector("Ada Example" -> Vector(orcidOf(orcidAda)))
        ),
        work(
          "conf/fix/O2",
          "Two.",
          Some("10.1000/o2"),
          Vector("Ada Example" -> Vector(orcidOf(orcidAda)))
        ),
        work(
          "conf/fix/O3",
          "Three.",
          Some("10.1000/o3"),
          Vector("Ada Example" -> Vector(orcidOf(orcidAda)))
        )
      ),
      maxBlockSize = 2
    )
    val ps = Resolver.pairs(verified(data), RESEARCHER)
    assertEquals(ps.size, 2)
    assert(ps.forall(p => p.a.ref.value == "mention:dblp:conf/fix/O1#1"))
  }

  test("decisions are deterministic") {
    assertEquals(decide(base, ctx(RESEARCHER)).map(_.decision), baseR.map(_.decision))
  }

  test("an orcid conflict pair carries orcidOther fixtures consistently") {
    assertNotEquals(orcidOther, orcidAda)
  }

  // ------------------------------------------------------------------ ER-3

  private def arxivWork(key: String, arxiv: String) =
    work(key, "Versioned Preprint Title.", None, Vector("Ada Example" -> Vector.empty))
      .copy(arxivId = Some(SourceText(arxiv, Some(arxiv))))

  test("F5: two DBLP works with one arXiv base (any versions) are guarded like a DUPLICATE group") {
    Vector("2301.00001v1" -> "2301.00001v2", "2301.00001v1" -> "2301.00001v1").foreach { (x, y) =>
      val data = Data(
        Vector(arxivWork("conf/fix/X1", x), arxivWork("journals/fix/X1", y)),
        candidatePairs = Option
          .when(x != y)("dblp:conf/fix/X1" -> "dblp:journals/fix/X1")
          .toVector
      )
      val d = byRefs(decide(data, ctx(WORK)), "dblp:conf/fix/X1", "dblp:journals/fix/X1")
      assertEquals(d.path, MatchPath.EXACT_ID)
      assert(d.decision.reasonCodes.contains("ARXIV_MATCH"), d.decision.reasonCodes.toString)
      assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED, s"$x / $y")
      assert(d.decision.reasonCodes.contains("ID_GROUP_DUPLICATE"))
      assert(
        d.decision.rulesFired.exists(_.startsWith("guard.group-duplicate:arxiv-base:2301.00001"))
      )
    }
  }

  test("F5: a DBLP work and an OpenAlex version of one arXiv base are still an exact-ID match") {
    val oa = oaWork(
      "W1000000071",
      "Versioned Preprint Title.",
      None,
      Vector("Ada Example" -> Vector.empty)
    )
    val withArxiv = oa.copy(externalIds =
      oa.externalIds :+ ExternalIdentifier(
        IdentifierScheme.ARXIV,
        "2301.00001v2",
        Some("2301.00001v2"),
        oa.provenance
      )
    )
    // p0r6: the DBLP side is a CoRR record (a preprint record); a DBLP inproceedings record whose
    // only identifier is the arXiv ID is mixed evidence (WorkVersionSuite, ER-7)
    val data = Data(
      Vector(arxivWork("journals/corr/X1", "2301.00001v1")),
      Vector(withArxiv),
      candidatePairs = Vector("dblp:journals/corr/X1" -> "openalex:W1000000071")
    )
    val d = byRefs(decide(data, ctx(WORK)), "dblp:journals/corr/X1", "openalex:W1000000071")
    assertEquals(d.path, MatchPath.EXACT_ID)
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED)
    assert(d.decision.rulesFired.contains("id-source:ARXIV:DBLP+OPENALEX"))
  }

  test("p0r3: a probabilistic researcher ACCEPT needs independent evidence (same author slot)") {
    // same DOI, same position, but initials incompatible: the deterministic rule refuses, the
    // score accepts, and same-work-same-position is independent evidence
    val authors = Vector(
      "Ada B. Example" -> Vector.empty,
      "Bob Sample" -> Vector.empty,
      "Dee Fourth" -> Vector.empty
    )
    val data = Data(
      Vector(work("conf/fix/G1", "Graph Sessions.", Some("10.1000/g1"), authors)),
      Vector(
        oaWork(
          "W1000000071",
          "Graph Sessions",
          Some("10.1000/g1"),
          ("Ada C. Example" -> Vector.empty) +: authors.tail
        )
      ),
      candidatePairs =
        Vector("mention:dblp:conf/fix/G1#1" -> "source-author:openalex:W1000000071#1")
    )
    val d = byRefs(
      decide(data, ctx(RESEARCHER)),
      "mention:dblp:conf/fix/G1#1",
      "source-author:openalex:W1000000071#1"
    )
    assertEquals(d.features.get("name.initialsCompatible"), Some(0.0))
    assertEquals(d.path, MatchPath.PROBABILISTIC)
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED, d.decision.rulesFired)
    assert(d.decision.rulesFired.contains("independent-evidence:same-work-same-position"))
    // the same pair without the shared DOI (other works) has no independent evidence
    val other = data.copy(
      works = Vector(work("conf/fix/G1", "Graph Sessions.", Some("10.1000/g1"), authors)),
      sourceWorks = Vector(
        oaWork(
          "W1000000071",
          "Graph Sessions",
          Some("10.1000/g2"),
          ("Ada C. Example" -> Vector.empty) +: authors.tail
        )
      )
    )
    val u = byRefs(
      decide(other, ctx(RESEARCHER)),
      "mention:dblp:conf/fix/G1#1",
      "source-author:openalex:W1000000071#1"
    )
    assertNotEquals(u.decision.decision, MatchOutcome.ACCEPTED)
    assert(IndependentEvidence.of(u.features, false).isEmpty)
    assertEquals(
      IndependentEvidence.of(Map("person.claimsWorkDoi" -> 1.0), false),
      Vector("person.claimsWorkDoi")
    )
    assertEquals(
      IndependentEvidence.of(Map("affiliation.tokenJaccard" -> 0.5), false),
      Vector("affiliation")
    )
    assert(IndependentEvidence.of(Map("affiliation.tokenJaccard" -> 0.49), false).isEmpty)
    assert(
      IndependentEvidence.of(Map("work.doiEqual" -> 1.0, "position.absDiff" -> 0.0), true).isEmpty,
      "a DUPLICATE DOI group is not one author slot"
    )
  }

  test("normalisation reaches decisions: Unicode, title markup, punctuation, DOI prefix and case") {
    val data = Data(
      Vector(
        work(
          "conf/fix/N1",
          "<i>Counting</i>   Sketches: Quickly!",
          Some("https://doi.org/10.1000/N1"),
          Vector("João Exämple" -> Vector.empty, "Bob Sample" -> Vector.empty)
        )
      ),
      Vector(
        oaWork(
          "W1000000091",
          "Counting Sketches Quickly",
          Some("10.1000/n1"),
          Vector("Joao Example" -> Vector.empty, "Bob Sample" -> Vector.empty)
        )
      ),
      candidatePairs =
        Vector("mention:dblp:conf/fix/N1#1" -> "source-author:openalex:W1000000091#1")
    )
    val w = byRefs(decide(data, ctx(WORK)), "dblp:conf/fix/N1", "openalex:W1000000091")
    assertEquals(w.features.get("title.exactEqual"), Some(1.0), "markup, punctuation, spaces")
    assertEquals(w.path, MatchPath.EXACT_ID)
    assert(w.decision.reasonCodes.contains("DOI_MATCH"), "DOI resolver prefix and case")
    val r = byRefs(
      decide(data, ctx(RESEARCHER)),
      "mention:dblp:conf/fix/N1#1",
      "source-author:openalex:W1000000091#1"
    )
    assertEquals(r.features.get("name.familyEqual"), Some(1.0), "Latin diacritics fold")
    assertEquals(r.features.get("name.jw"), Some(1.0))
    assertEquals(r.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC)
  }

  test("p0 revision 2: the probabilistic same-work bonus respects a DUPLICATE DOI group") {
    val data = Data(
      Vector(
        work(
          "conf/fix/D1",
          "Duplicated Paper.",
          Some("10.1000/d1"),
          Vector("Ada Example" -> Vector.empty)
        ),
        work(
          "journals/fix/D1",
          "Duplicated Paper.",
          Some("10.1000/d1"),
          Vector("Ada Example" -> Vector.empty)
        )
      ),
      candidatePairs = Vector("mention:dblp:conf/fix/D1#1" -> "mention:dblp:journals/fix/D1#1")
    )
    val d = byRefs(
      decide(data, ctx(RESEARCHER)),
      "mention:dblp:conf/fix/D1#1",
      "mention:dblp:journals/fix/D1#1"
    )
    assertEquals(d.features.get("work.doiEqual"), Some(1.0))
    assertEquals(d.features.get("position.absDiff"), Some(0.0))
    assertEquals(
      d.path,
      MatchPath.PROBABILISTIC,
      "the deterministic rule refuses a DUPLICATE group"
    )
    assert(
      d.decision.rulesFired
        .contains("w:work.doiEqual=1&position.absDiff:eq0.0:+0.0:doi-group-duplicate"),
      d.decision.rulesFired.toString
    )
    assert(!d.decision.rulesFired.contains("w:work.doiEqual=1&position.absDiff:eq0.0:+3.0"))
    assertNotEquals(d.decision.decision, MatchOutcome.ACCEPTED)
  }

  test("exact-ID decisions record the sources asserting the matched identifier") {
    val exact = baseR.filter(_.path == MatchPath.EXACT_ID).filter(_.ids.matches.nonEmpty)
    assert(exact.nonEmpty)
    exact.foreach { d =>
      val rules = d.decision.rulesFired.filter(_.startsWith("id-source:"))
      assertEquals(rules.size, d.ids.matches.size, d.decision.rulesFired.toString)
      rules.foreach(r => assert(r.matches("id-source:[A-Z_]+:[A-Z]+\\+[A-Z]+"), r))
    }
  }
