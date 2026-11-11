package scholarchain.entityresolution.resolve

import scholarchain.core.blocking.CandidateEntityKind.{RESEARCHER, WORK}
import scholarchain.core.enums.{IdentityLinkType, MatchOutcome}
import scholarchain.core.enums.MatchOutcome.{ACCEPTED, CONFLICT, REJECTED, UNRESOLVED}
import scholarchain.core.id.{AuthorMentionId, ResearcherId, RunId}
import scholarchain.core.json.Wire
import scholarchain.entityresolution.resolve.ErFixtures.*
import scholarchain.entityresolution.resolve.MatchPath.{EXACT_ID, PROBABILISTIC}
import scholarchain.entityresolution.review.ReviewFixtures.{orcidAda, right}

/** Cluster constraints and the mapping to CanonicalResearcher / IdentityLink / ResearcherId. */
class ClusteringSuite extends munit.FunSuite:
  private val m1 = "mention:dblp:conf/fix/K1#1"
  private val m2 = "mention:dblp:conf/fix/K2#1"
  private val m3 = "mention:dblp:conf/fix/K3#1"
  private val m1b = "mention:dblp:conf/fix/K1#2"

  /** Three DBLP mentions on three works (ids per scenario), and a second author on K1. */
  private def data(
      ids1: Vector[(scholarchain.core.enums.IdentifierScheme, String)],
      ids3: Vector[(scholarchain.core.enums.IdentifierScheme, String)]
  ) =
    Data(
      Vector(
        work(
          "conf/fix/K1",
          "K one.",
          Some("10.1000/k1"),
          Vector("Ada Example" -> ids1, "Ada Exampel" -> Vector.empty)
        ),
        work("conf/fix/K2", "K two.", Some("10.1000/k2"), Vector("Ada Example" -> Vector.empty)),
        work("conf/fix/K3", "K three.", Some("10.1000/k3"), Vector("Ada Example" -> ids3))
      )
    )
  private lazy val plain = verified(data(Vector.empty, Vector.empty))

  private def clusterOf(cs: Vector[Vector[String]], r: String) = cs.find(_.contains(r)).get

  private def run(v: VerifiedInputs, ds: Vector[Decided]) =
    Clustering.cluster(
      RESEARCHER,
      v.in.signatures.map(_.value).filter(_.researcher.nonEmpty),
      ds,
      Vector.empty
    )

  test("C3: no transitive closure through a CONFLICT or REJECTED decision") {
    Vector(CONFLICT, REJECTED).foreach { bad =>
      val ds = Vector(
        fake(plain, m1, m2, ACCEPTED, EXACT_ID, 0.99),
        fake(plain, m2, m3, ACCEPTED, EXACT_ID, 0.99),
        fake(plain, m1, m3, bad, EXACT_ID, 0.5)
      )
      val (cs, applied, viol) = run(plain, ds)
      assertEquals(applied.size, 1)
      assertEquals(viol.map(_.constraint), Vector(ClusterConstraint.C3_CANNOT_LINK))
      assert(!clusterOf(cs, m1).contains(m3))
    }
  }

  test("C1: a chain never joins two different ORCIDs (cluster-level cannot-link)") {
    val v = verified(data(Vector(orcidOf(orcidAda)), Vector(orcidOf(orcidX))))
    val ds = Vector(
      fake(v, m1, m2, ACCEPTED, PROBABILISTIC, 0.99),
      fake(v, m2, m3, ACCEPTED, PROBABILISTIC, 0.98),
      fake(v, m1, m3, UNRESOLVED, PROBABILISTIC, 0.5)
    )
    val (cs, _, viol) = run(v, ds)
    assertEquals(viol.map(_.constraint), Vector(ClusterConstraint.C1_DISJOINT_AUTHORITATIVE_ID))
    assert(!clusterOf(cs, m1).contains(m3))
    assert(viol.head.conflictingRefs.contains(m1) && viol.head.conflictingRefs.contains(m3))
  }

  test("C2: two mentions of one work never share a cluster") {
    val ds = Vector(
      fake(plain, m1, m2, ACCEPTED, EXACT_ID, 0.99),
      fake(plain, m1b, m2, ACCEPTED, EXACT_ID, 0.99)
    )
    val (cs, _, viol) = run(plain, ds)
    assertEquals(viol.map(_.constraint), Vector(ClusterConstraint.C2_SAME_RECORD_SLOT))
    assert(!clusterOf(cs, m1).contains(m1b))
  }

  test("C4: no closure through a chain of weak links; a direct link allows the merge") {
    val chain = Vector(
      fake(plain, m1, m2, ACCEPTED, PROBABILISTIC, 0.99),
      fake(plain, m2, m3, ACCEPTED, PROBABILISTIC, 0.98)
    )
    val (cs, _, viol) = run(plain, chain)
    assertEquals(viol.map(_.constraint), Vector(ClusterConstraint.C4_WEAK_CHAIN))
    assert(!clusterOf(cs, m1).contains(m3))
    val (cs2, _, viol2) = run(plain, chain :+ fake(plain, m1, m3, ACCEPTED, PROBABILISTIC, 0.97))
    assertEquals(viol2, Vector.empty)
    assertEquals(clusterOf(cs2, m1), Vector(m1, m2, m3))
    // strong (exact-ID) chains are identifier-transitive and merge
    val (cs3, _, viol3) = run(
      plain,
      chain.map(d => fake(plain, d.pair.a.ref.value, d.pair.b.ref.value, ACCEPTED, EXACT_ID, 0.99))
    )
    assertEquals(viol3, Vector.empty)
    assertEquals(clusterOf(cs3, m1), Vector(m1, m2, m3))
  }

  test("UNRESOLVED edges never merge; the edge order is path rank, confidence, pairId") {
    val (cs, applied, _) = run(plain, Vector(fake(plain, m1, m2, UNRESOLVED, EXACT_ID, 0.99)))
    assertEquals(applied, Vector.empty)
    assertEquals(clusterOf(cs, m1), Vector(m1))
    val a = fake(plain, m1, m2, ACCEPTED, PROBABILISTIC, 0.99)
    val b = fake(plain, m2, m3, ACCEPTED, EXACT_ID, 0.5)
    assertEquals(
      Vector(a, b).sortBy(Clustering.edgeOrder).map(_.path),
      Vector(EXACT_ID, PROBABILISTIC)
    )
  }

  test(
    "works: DBLP x DBLP never merges; a source work accepted for two DBLP works attaches to neither"
  ) {
    val wd = Data(
      Vector(
        work(
          "conf/fix/X1",
          "Same Title.",
          Some("10.1000/x1"),
          Vector("Ada Example" -> Vector.empty)
        ),
        work(
          "conf/fix/X2",
          "Same Title.",
          Some("10.1000/x2"),
          Vector("Ada Example" -> Vector.empty)
        )
      ),
      Vector(oaWork("W1000000061", "Same Title", None, Vector("Ada Example" -> Vector.empty)))
    )
    val v = verified(wd)
    val sigs = v.in.signatures.map(_.value).filter(_.work.nonEmpty)
    val ds = Vector(
      fake(v, "dblp:conf/fix/X1", "dblp:conf/fix/X2", ACCEPTED, PROBABILISTIC, 0.99, workPolicy),
      fake(
        v,
        "dblp:conf/fix/X1",
        "openalex:W1000000061",
        ACCEPTED,
        PROBABILISTIC,
        0.99,
        workPolicy
      ),
      fake(v, "dblp:conf/fix/X2", "openalex:W1000000061", ACCEPTED, PROBABILISTIC, 0.98, workPolicy)
    )
    val (cs, applied, viol) = Clustering.cluster(WORK, sigs, ds, Vector.empty)
    assertEquals(applied, Vector.empty)
    assertEquals(
      viol.map(_.constraint).sortBy(_.ordinal),
      Vector(
        ClusterConstraint.MULTI_ANCHOR,
        ClusterConstraint.MULTI_ANCHOR,
        ClusterConstraint.DBLP_DUPLICATE_CANDIDATE
      )
    )
    assert(cs.forall(_.size == 1))
    val cr = Clustering.works(v, ctx(WORK), ds)
    assert(cr.workClusters.forall(_.identityStatus == MatchOutcome.UNRESOLVED))
  }

  // ------------------------------------------------------------------ mapping on the base fixture

  private lazy val baseV = verified(base)
  private lazy val baseDs = Resolver.decide(baseV, ctx(RESEARCHER))
  private lazy val baseCr = Clustering.researchers(baseV, ctx(RESEARCHER), baseDs, Vector.empty)

  test("canonical researchers: ORCID-based ID only when one ORCID is asserted by DBLP or ORCID") {
    val ada = baseCr.canonical
      .find(_.memberMentionIds.map(_.value).contains("mention:dblp:conf/fix/Example23a#1"))
      .get
    assertEquals(ada.researcherId.value, s"orcid:$orcidAda")
    assertEquals(ada.identityStatus, MatchOutcome.ACCEPTED)
    assertEquals(ada.memberSupportRef, Some(s"er-cluster-members:orcid:$orcidAda@${runId.value}"))
    val members = baseCr.members.filter(_.researcherId == ada.researcherId.value).map(_.ref)
    assertEquals(
      members.toSet,
      Set(
        "mention:dblp:conf/fix/Example23a#1",
        "source-author:openalex:W1000000001#1",
        s"orcid-record:$orcidAda"
      )
    )
    val crossref = baseCr.canonical
      .find(_.memberMentionIds.map(_.value).contains("mention:dblp:conf/fix/Example23b#1"))
      .get
    val anchor = right(AuthorMentionId.parse("mention:dblp:conf/fix/Example23b#1"))
    assertEquals(
      crossref.researcherId,
      ResearcherId.scholarChain(researcherPolicy.policyVersion, anchor)
    )
    baseCr.canonical.foreach(c => assert(Wire.encode(c).isRight, c.toString))
    assertEquals(baseCr.canonical.size, 6, "one per DBLP mention cluster")
  }

  test("identity links: HAS_EXTERNAL_ID to the ORCID record, citing the decision that joined it") {
    val l = baseCr.links.find(_.linkType == IdentityLinkType.HAS_EXTERNAL_ID).get
    assertEquals(l.toId.value, s"orcid-record:$orcidAda")
    val d = byRefs(baseDs, "mention:dblp:conf/fix/Example23a#1", s"orcid-record:$orcidAda")
    assertEquals(l.matchDecisionId, d.decision.decisionId)
    baseCr.links.foreach(x => assert(Wire.encode(x).isRight))
  }

  test("an ORCID claimed by two clusters is issued to neither (the split goes to review)") {
    val v = verified(data(Vector(orcidOf(orcidAda)), Vector(orcidOf(orcidAda))))
    // the two ORCID mentions are kept apart by a rejection
    val ds = Vector(fake(v, m1, m3, REJECTED, PROBABILISTIC, 0.05))
    val cr = Clustering.researchers(v, ctx(RESEARCHER), ds, Vector.empty)
    assertEquals(cr.orcidSplits, Vector(orcidAda))
    val ids = cr.canonical.filter(c => c.memberMentionIds.map(_.value).exists(Set(m1, m3)))
    assertEquals(ids.size, 2)
    assert(ids.forall(c => !c.researcherId.value.startsWith("orcid:")))
    assert(ids.forall(_.identityStatus == MatchOutcome.UNRESOLVED))
  }

  test("issued IDs are reused, never rewritten; a merge of two issued IDs is a SAME_AS link") {
    val first = Clustering.researchers(plain, ctx(RESEARCHER), Vector.empty, Vector.empty)
    val idOf = first.issued.map(i => i.anchorMentionId -> i.researcherId).toMap
    val ds = Vector(fake(plain, m1, m2, ACCEPTED, EXACT_ID, 0.99))
    val second = Clustering.researchers(plain, ctx(RESEARCHER), ds, first.issued)
    val merged = second.canonical.find(_.memberMentionIds.map(_.value).contains(m2)).get
    assertEquals(merged.researcherId.value, Vector(idOf(m1), idOf(m2)).min)
    val same = second.links.filter(_.linkType == IdentityLinkType.SAME_AS)
    assertEquals(same.size, 1)
    assertEquals(same.head.matchDecisionId, ds.head.decision.decisionId)
    assert(second.issued.forall(_.basis == "reused"), "nothing new is issued")
    assertEquals(second.issued.map(_.researcherId).toSet, first.issued.map(_.researcherId).toSet)
    // a split: the part without the issued anchor gets a new ID
    val third = Clustering.researchers(plain, ctx(RESEARCHER), Vector.empty, first.issued)
    assertEquals(
      third.canonical.find(_.memberMentionIds.map(_.value).contains(m2)).get.researcherId.value,
      idOf(m2)
    )
  }

  test("a cluster party to an open CONFLICT has identity status CONFLICT") {
    val ds = Vector(fake(plain, m1, m2, CONFLICT, EXACT_ID, 0.9))
    val cr = Clustering.researchers(plain, ctx(RESEARCHER), ds, Vector.empty)
    assertEquals(
      cr.canonical.find(_.memberMentionIds.map(_.value).contains(m1)).get.identityStatus,
      MatchOutcome.CONFLICT
    )
  }

  // ------------------------------------------------------------------ F1 / F2 / F9: the registry

  private def runCtx(policy: KindPolicy, run: String) =
    ctx(RESEARCHER, Some(policy)).copy(runId = right(RunId.parse(run)))
  private val run1 = "run-a1111111-1111-4111-8111-111111111111"
  private val run2 = "run-a2222222-2222-4222-8222-222222222222"
  private val run3 = "run-a3333333-3333-4333-8333-333333333333"
  private val p1 = researcherPolicy.copy(
    policyVersion = "er-resolution-v1.p1.researcher",
    thresholdSet = "p1"
  )

  private def withoutK2 = verified(
    Data(
      Vector(
        work(
          "conf/fix/K1",
          "K one.",
          Some("10.1000/k1"),
          Vector("Ada Example" -> Vector.empty, "Ada Exampel" -> Vector.empty)
        ),
        work("conf/fix/K3", "K three.", Some("10.1000/k3"), Vector("Ada Example" -> Vector.empty))
      )
    )
  )

  test("F1: the registry is cumulative; p0 -> p0 -> p1 never rewrites an issued ID") {
    val r1 =
      Clustering.researchers(plain, runCtx(researcherPolicy, run1), Vector.empty, Vector.empty)
    assertEquals(r1.findings, Vector.empty)
    val ids1 = r1.issued.map(i => i.anchorMentionId -> i.researcherId).toMap
    assertEquals(ids1.keySet, Set(m1, m1b, m2, m3))
    assert(r1.issued.forall(i => i.basis == "anchor" && i.issuedRunId == run1))
    // run 2 (p0): K2 is absent; its issued ID is carried forward, never dropped, and reported
    val r2 =
      Clustering.researchers(withoutK2, runCtx(researcherPolicy, run2), Vector.empty, r1.issued)
    assertEquals(r2.findings, Vector.empty)
    assertEquals(r2.registryAbsent, Vector(m2))
    assertEquals(r2.issued.map(i => i.anchorMentionId -> i.researcherId).toMap, ids1)
    assert(r2.issued.forall(i => i.basis == "reused" && i.issuedRunId == run1))
    assert(r2.issued.forall(_.originalBasis.contains("anchor")))
    assert(
      r2.issued.forall(_.provenance.exists(_.runId.value == run2)),
      "provenance names the writer"
    )
    assertEquals(IssuedResearcherId.validate(r2.issued), Vector.empty)
    // run 3 (p1 threshold label): every ID is the p0 ID, although p1 would compute other IDs
    val r3 = Clustering.researchers(plain, runCtx(p1, run3), Vector.empty, r2.issued)
    assertEquals(r3.findings, Vector.empty)
    assertEquals(r3.registryAbsent, Vector.empty)
    assertEquals(r3.issued.map(i => i.anchorMentionId -> i.researcherId).toMap, ids1)
    assert(
      r3.issued.forall(i =>
        i.issuedRunId == run1 && i.policyVersion == researcherPolicy.policyVersion
      )
    )
    r3.canonical.foreach { c =>
      val anchor = ResearcherId.anchorOf(c.memberMentionIds).get.value
      assertEquals(c.researcherId.value, ids1(anchor))
      assertNotEquals(
        c.researcherId,
        ResearcherId.scholarChain(p1.policyVersion, right(AuthorMentionId.parse(anchor)))
      )
    }
    // a new anchor in run 3 would get a p1 ID; the p0 IDs stay
    assertEquals(r3.issued.count(_.basis != "reused"), 0)
  }

  test("ER-5: a p0r2 registry continues under p0r12 (real decisions); absent anchors carried") {
    val p0r2 = researcherPolicy.copy(
      policyVersion = "er-resolution-v1.p0r2.researcher",
      thresholdSet = "p0r2"
    )
    val p0r12 = researcherPolicy.copy(
      policyVersion = "er-resolution-v1.p0r12.researcher",
      thresholdSet = "p0r12"
    )
    def runWith(v: VerifiedInputs, p: KindPolicy, run: String, prior: Vector[IssuedResearcherId]) =
      val c = runCtx(p, run)
      Clustering.researchers(v, c, Resolver.decide(v, c), prior)
    // issued under p0r2 (history: a retired label stays valid in a registry)
    val r1 = runWith(plain, p0r2, run1, Vector.empty)
    assertEquals(r1.findings, Vector.empty)
    val ids1 = r1.issued.map(i => i.anchorMentionId -> i.researcherId).toMap
    assert(ids1.nonEmpty)
    // p0r12, K2 absent: carried forward unchanged, reported absent
    val r2 = runWith(withoutK2, p0r12, run2, r1.issued)
    assertEquals(r2.findings, Vector.empty)
    assertEquals(r2.registryAbsent, Vector(m2))
    assertEquals(r2.issued.map(i => i.anchorMentionId -> i.researcherId).toMap, ids1)
    // p0r12 again with K2 back: every ID is still the p0r2 ID, issued by run 1
    val r3 = runWith(plain, p0r12, run3, r2.issued)
    assertEquals(r3.findings, Vector.empty)
    assertEquals(r3.issued.map(i => i.anchorMentionId -> i.researcherId).toMap, ids1)
    assert(r3.issued.forall(i => i.issuedRunId == run1 && i.policyVersion == p0r2.policyVersion))
    r3.canonical.foreach(c => assert(ids1.values.toSet.contains(c.researcherId.value), c))
  }

  /** K1 (first author with `ids1`) and K2 only: K3's mention is new in a later run. */
  private def withoutK3(ids1: Vector[(scholarchain.core.enums.IdentifierScheme, String)]) =
    verified(data(ids1, Vector.empty).copy(works = data(ids1, Vector.empty).works.take(2)))

  test("F2: a computed orcid: ID already issued to another anchor is refused (anchor present)") {
    val first = Clustering.researchers(
      withoutK3(Vector(orcidOf(orcidX))),
      runCtx(researcherPolicy, run1),
      Vector.empty,
      Vector.empty
    )
    assert(first.issued.exists(i => i.anchorMentionId == m1 && i.researcherId == s"orcid:$orcidX"))
    // now K3's mention asserts the same ORCID and K1's no longer does
    val second = Clustering.researchers(
      verified(data(Vector.empty, Vector(orcidOf(orcidX)))),
      runCtx(researcherPolicy, run2),
      Vector.empty,
      first.issued
    )
    assertEquals(second.findings, Vector.empty)
    val ids = second.canonical.map(c => c.memberMentionIds.head.value -> c.researcherId.value).toMap
    assertEquals(ids(m1), s"orcid:$orcidX", "the issued ID stays with its anchor")
    assert(!ids(m3).startsWith("orcid:"), ids(m3))
    assertEquals(ids.values.toVector.distinct.size, ids.size, "every output ID is unique")
    assert(second.idCollisions.exists(_.contains(s"orcid:$orcidX")), second.idCollisions.toString)
    val status = second.canonical.map(c => c.memberMentionIds.head.value -> c.identityStatus).toMap
    assertEquals(status(m3), MatchOutcome.UNRESOLVED)
    assertEquals(status(m1), MatchOutcome.UNRESOLVED)
  }

  test("F2: a computed orcid: ID equal to a carried-forward ID is refused (anchor absent)") {
    val first = Clustering.researchers(
      withoutK3(Vector(orcidOf(orcidX))),
      runCtx(researcherPolicy, run1),
      Vector.empty,
      Vector.empty
    )
    val noK1 = verified(
      Data(
        Vector(
          work("conf/fix/K2", "K two.", Some("10.1000/k2"), Vector("Ada Example" -> Vector.empty)),
          work(
            "conf/fix/K3",
            "K three.",
            Some("10.1000/k3"),
            Vector("Ada Example" -> Vector(orcidOf(orcidX)))
          )
        )
      )
    )
    val second =
      Clustering.researchers(noK1, runCtx(researcherPolicy, run2), Vector.empty, first.issued)
    assertEquals(second.findings, Vector.empty)
    assert(second.registryAbsent.contains(m1))
    val k3 = second.canonical.find(_.memberMentionIds.map(_.value).contains(m3)).get
    assert(!k3.researcherId.value.startsWith("orcid:"))
    assertEquals(k3.identityStatus, MatchOutcome.UNRESOLVED)
    assertEquals(second.issued.count(_.researcherId == s"orcid:$orcidX"), 1)
    assertEquals(
      second.issued.find(_.researcherId == s"orcid:$orcidX").get.anchorMentionId,
      m1,
      "the carried entry keeps its anchor"
    )
    assertEquals(Clustering.uniquenessFindings(second.canonical, second.issued), Vector.empty)
  }

  test("F2: uniqueness is asserted before writing") {
    val cr = Clustering.researchers(plain, ctx(RESEARCHER), Vector.empty, Vector.empty)
    val c = cr.canonical.head
    assert(
      Clustering.uniquenessFindings(cr.canonical :+ c, cr.issued).exists(_.contains("not unique"))
    )
    assert(
      Clustering
        .uniquenessFindings(cr.canonical, cr.issued :+ cr.issued.head)
        .exists(_.contains("registry researcherId"))
    )
    assert(
      Clustering
        .uniquenessFindings(cr.canonical, cr.issued.tail)
        .exists(_.contains("not in the issued registry"))
    )
  }

  test("F9: a malformed registry gives findings, never an exception or a silent collapse") {
    val good = Clustering
      .researchers(plain, runCtx(researcherPolicy, run1), Vector.empty, Vector.empty)
      .issued
    val e = good.head
    val cases = Vector(
      "schemaVersion" -> Vector(e.copy(schemaVersion = "er-issued-researcher-id-v1")),
      "researcherId" -> Vector(e.copy(researcherId = "not-an-id")),
      "anchorMentionId" -> Vector(e.copy(anchorMentionId = "mention:nope")),
      "basis" -> Vector(e.copy(basis = "guess")),
      "originalBasis" -> Vector(e.copy(basis = "reused", originalBasis = None)),
      "is not an orcid" -> Vector(e.copy(basis = "orcid")),
      "issuedRunId" -> Vector(e.copy(issuedRunId = "run-x")),
      "anchor '" -> (good :+ e.copy(researcherId = s"orcid:$orcidY", basis = "orcid")),
      "researcherId '" -> (good :+ e.copy(anchorMentionId = "mention:dblp:conf/fix/K9#1"))
    )
    cases.foreach { (needle, reg) =>
      val cr = Clustering.researchers(plain, runCtx(researcherPolicy, run2), Vector.empty, reg)
      assert(cr.findings.exists(_.contains(needle)), s"$needle: ${cr.findings}")
      assertEquals(cr.canonical, Vector.empty)
      assertEquals(cr.issued, Vector.empty, "nothing is written from a malformed registry")
    }
  }

  test("F7: module cluster records carry provenance (step, input runs, run ID)") {
    val cr = Clustering.researchers(plain, ctx(RESEARCHER), Vector.empty, Vector.empty)
    assert(cr.issued.forall(_.provenance.nonEmpty))
    (cr.members.map(_.provenance) ++ cr.issued.flatMap(_.provenance)).foreach { p =>
      assertEquals(p.step, ErVersions.ClusterStep)
      assertEquals(p.inputRunIds, plain.parents)
      assertEquals(p.runId, runId)
    }
    val ds = Vector(
      fake(plain, m1, m2, ACCEPTED, EXACT_ID, 0.99),
      fake(plain, m1, m1b, ACCEPTED, EXACT_ID, 0.99)
    )
    val (_, _, viol) = run(plain, ds)
    assert(viol.nonEmpty)
    viol.foreach(v => assertEquals(v.provenance.step, ErVersions.ClusterStep))
  }
