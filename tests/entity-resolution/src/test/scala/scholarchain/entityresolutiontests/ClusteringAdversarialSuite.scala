package scholarchain.entityresolutiontests

import scholarchain.core.blocking.{CandidateEntityKind, CandidateSignature}
import scholarchain.core.enums.{IdentifierScheme, IdentityLinkType, MatchOutcome}
import scholarchain.core.id.{AuthorMentionId, ResearcherId, RunId}
import scholarchain.entityresolution.resolve.{ClusterConstraint, ClusterResult, ClusterViolation}
import scholarchain.entityresolution.resolve.{Clustering, Decided, IssuedResearcherId, MatchPath}
import scholarchain.entityresolution.resolve.Resolver
import scholarchain.entityresolutiontests.ErKit.*

// Requirement 4: no merge across distinct authoritative IDs; no transitive closure through a
// CONFLICT, a REJECTED pair or a chain of weak links; deterministic IDs independent of input
// order; an issued ResearcherId is never rewritten.
class ClusteringAdversarialSuite extends munit.FunSuite:
  private val R = CandidateEntityKind.RESEARCHER
  private val W = CandidateEntityKind.WORK
  private val ACCEPTED = MatchOutcome.ACCEPTED
  private val zed = "Zed Alpha"

  private def k(i: Int): String = mention(s"conf/et/K$i")
  private val oaA = oaAuthor("W8300000001")

  private def kw(i: Int, ids: Vector[(IdentifierScheme, String)]) =
    dblpWork(
      s"conf/et/K$i",
      s"Cluster Paper Number $i",
      Some(s"10.5555/k$i"),
      Vector(zed -> ids)
    )

  private val data = Data(
    Vector(
      kw(1, Vector(orc -> orcidA)),
      kw(2, Vector.empty),
      kw(3, Vector(orc -> orcidB)),
      kw(4, Vector.empty),
      kw(5, Vector.empty),
      kw(6, Vector(orc -> orcidA))
    ),
    sourceWorks = Vector(
      oaWork(
        "W8300000001",
        "Cluster Paper From A Source",
        Some("10.5555/k7"),
        Vector(zed -> Vector(orc -> orcidC))
      )
    )
  )

  private lazy val v = verified(data)
  private lazy val rsigs: Vector[CandidateSignature] =
    v.in.signatures.map(_.value).filter(_.researcher.nonEmpty)

  private def edge(
      x: String,
      y: String,
      outcome: MatchOutcome = ACCEPTED,
      path: MatchPath = MatchPath.EXACT_ID,
      confidence: Double = 0.99
  ): Decided = fake(v, x, y, outcome, path, confidence)

  private def weak(x: String, y: String): Decided =
    edge(x, y, path = MatchPath.PROBABILISTIC, confidence = 0.96)

  private def run(ds: Vector[Decided]) = Clustering.cluster(R, rsigs, ds, Vector.empty)

  private def together(clusters: Vector[Vector[String]], xs: String*): Boolean =
    clusters.exists(c => xs.forall(c.contains))

  private def constraints(vs: Vector[ClusterViolation]): Vector[ClusterConstraint] =
    vs.map(_.constraint)

  test("an ACCEPTED edge between disjoint ORCIDs is not applied (C1)") {
    val (clusters, applied, violations) = run(Vector(edge(k(1), k(3))))
    assert(!together(clusters, k(1), k(3)), clusters)
    assert(applied.isEmpty, applied)
    assertEquals(constraints(violations), Vector(ClusterConstraint.C1_DISJOINT_AUTHORITATIVE_ID))
  }

  test("no closure through a chain A~B~C when A and C carry different ORCIDs (C1)") {
    val (clusters, _, violations) = run(Vector(edge(k(1), k(2)), edge(k(2), k(3))))
    assert(!together(clusters, k(1), k(3)), clusters)
    assertEquals(constraints(violations), Vector(ClusterConstraint.C1_DISJOINT_AUTHORITATIVE_ID))
  }

  test("no closure through a CONFLICT or REJECTED pair (C3)") {
    Vector(MatchOutcome.CONFLICT, MatchOutcome.REJECTED).foreach { o =>
      val ds = Vector(edge(k(2), k(4)), edge(k(4), k(5)), edge(k(2), k(5), outcome = o))
      val (clusters, _, violations) = run(ds)
      assert(!together(clusters, k(2), k(5)), s"$o: $clusters")
      assertEquals(constraints(violations), Vector(ClusterConstraint.C3_CANNOT_LINK), o.toString)
    }
  }

  test("UNRESOLVED and CONFLICT decisions are never merge edges") {
    val ds = Vector(
      edge(k(2), k(4), outcome = MatchOutcome.UNRESOLVED),
      edge(k(4), k(5), outcome = MatchOutcome.CONFLICT)
    )
    val (clusters, applied, _) = run(ds)
    assert(applied.isEmpty, applied)
    assert(clusters.forall(_.size == 1), clusters)
  }

  test("no closure through a chain of weak links (C4); a direct weak link completes it") {
    val (chain, _, violations) = run(Vector(weak(k(2), k(4)), weak(k(4), k(5))))
    assert(!together(chain, k(2), k(4), k(5)), chain)
    assertEquals(constraints(violations), Vector(ClusterConstraint.C4_WEAK_CHAIN))
    val (closed, _, none) = run(Vector(weak(k(2), k(4)), weak(k(4), k(5)), weak(k(2), k(5))))
    assert(together(closed, k(2), k(4), k(5)), closed)
    assert(none.isEmpty, none)
  }

  test("clusters and violations do not depend on decision or signature order") {
    val ds = Vector(
      edge(k(1), k(2)),
      edge(k(2), k(3)),
      edge(k(2), k(4)),
      edge(k(4), k(5)),
      edge(k(2), k(5), outcome = MatchOutcome.CONFLICT),
      weak(k(5), k(6)),
      weak(k(6), oaA)
    )
    def norm(r: (Vector[Vector[String]], Vector[Decided], Vector[ClusterViolation])) =
      (r._1, r._2.map(_.pair.pairId.value).sorted, r._3.sortBy(_.violationId))
    val expected = norm(run(ds))
    val orders = Vector(ds.reverse, ds.drop(3) ++ ds.take(3), ds.sortBy(_.pair.pairId.value))
    orders.foreach { o =>
      assertEquals(norm(Clustering.cluster(R, rsigs.reverse, o, Vector.empty)), expected)
    }
  }

  test("works: two DBLP works never merge; a source work ACCEPTED for two attaches to neither") {
    val yu = Vector("Yu Example" -> Vector.empty[(IdentifierScheme, String)])
    val wd = Data(
      Vector(
        dblpWork("conf/et/M1", "Work Cluster Paper One", Some("10.5555/m1"), yu),
        dblpWork("conf/et/M2", "Work Cluster Paper Two", Some("10.5555/m2"), yu)
      ),
      sourceWorks = Vector(
        oaWork("W8300000002", "Work Cluster Source A", Some("10.5555/m3"), yu),
        // same DOI as M1: a source work with a disjoint DOI is blocked by C1 (SPEC 9.2)
        oaWork("W8300000003", "Work Cluster Source B", Some("10.5555/m1"), yu),
        oaWork("W8300000004", "Work Cluster Source C", Some("10.5555/m5"), yu)
      )
    )
    val wv = verified(wd)
    val (m1, m2) = ("dblp:conf/et/M1", "dblp:conf/et/M2")
    val (s2, s3) = ("openalex:W8300000002", "openalex:W8300000003")
    val s4 = "openalex:W8300000004"
    def acc(x: String, y: String) = fake(wv, x, y, ACCEPTED, MatchPath.EXACT_ID, 0.99, workP0)
    val ds = Vector(acc(m1, m2), acc(s2, m1), acc(s2, m2), acc(s3, m1), acc(s4, m1))
    val wsigs = wv.in.signatures.map(_.value).filter(_.work.nonEmpty)
    val (clusters, _, violations) = Clustering.cluster(W, wsigs, ds, Vector.empty)
    assert(!together(clusters, m1, m2), clusters)
    assert(!together(clusters, s2, m1) && !together(clusters, s2, m2), clusters)
    assert(together(clusters, s3, m1), clusters)
    assert(!together(clusters, s4, m1), clusters)
    assertEquals(
      constraints(violations).sortBy(_.ordinal),
      Vector(
        ClusterConstraint.C1_DISJOINT_AUTHORITATIVE_ID,
        ClusterConstraint.MULTI_ANCHOR,
        ClusterConstraint.MULTI_ANCHOR,
        ClusterConstraint.DBLP_DUPLICATE_CANDIDATE
      )
    )
  }

  // ------------------------------------------------------------------ ResearcherId

  private def researchers(ds: Vector[Decided], prior: Vector[IssuedResearcherId]): ClusterResult =
    Clustering.researchers(v, ctx(R), ds, prior)

  private def clusterOf(res: ClusterResult, m: String) =
    res.canonical.find(_.memberMentionIds.map(_.value).contains(m)).get

  private def idOf(res: ClusterResult, m: String): String = clusterOf(res, m).researcherId.value

  private def scFor(m: String): String =
    ResearcherId.scholarChain(researcherP0.policyVersion, right(AuthorMentionId.parse(m))).value

  private def issued(id: String, anchor: String): IssuedResearcherId =
    IssuedResearcherId(
      IssuedResearcherId.Schema,
      id,
      anchor,
      "anchor",
      researcherP0.policyVersion,
      sourceRunId.value
    )

  test("a cluster without a reliable ORCID gets the sc-researcher formula of its anchor") {
    val res = researchers(Vector.empty, Vector.empty)
    assertEquals(idOf(res, k(2)), scFor(k(2)))
    assertEquals(idOf(res, k(3)), s"orcid:$orcidB")
  }

  test("an ORCID asserted only by OpenAlex never becomes the ResearcherId") {
    val res = researchers(Vector(edge(k(4), oaA)), Vector.empty)
    assertEquals(idOf(res, k(4)), scFor(k(4)))
  }

  test("two clusters claiming one ORCID both fall back to sc-researcher IDs (ORCID split)") {
    val res = researchers(Vector.empty, Vector.empty)
    assertEquals(idOf(res, k(1)), scFor(k(1)))
    assertEquals(idOf(res, k(6)), scFor(k(6)))
    assertEquals(clusterOf(res, k(1)).identityStatus, MatchOutcome.UNRESOLVED)
    assertEquals(clusterOf(res, k(6)).identityStatus, MatchOutcome.UNRESOLVED)
  }

  test("an issued ID is reused and never rewritten, even when an ORCID would now apply") {
    val old = "sc-researcher:v1:" + "ab" * 32
    val res = researchers(Vector.empty, Vector(issued(old, k(3))))
    assertEquals(idOf(res, k(3)), old)
    // ER-3 F1 (SPEC 10.3): the registry is cumulative; the prior entry is carried forward
    // unchanged as `reused` (original run, policy and basis kept), never re-issued
    val k3 = res.issued.filter(_.anchorMentionId == k(3))
    assertEquals(k3.map(_.researcherId), Vector(old))
    assertEquals(k3.map(_.basis), Vector("reused"))
    assertEquals(k3.map(_.originalBasis), Vector(Some("anchor")))
    assertEquals(k3.map(_.issuedRunId), Vector(sourceRunId.value))
    assertEquals(k3.map(_.policyVersion), Vector(researcherP0.policyVersion))
    val k2 = res.issued.filter(_.anchorMentionId == k(2))
    assertEquals(k2.map(_.basis), Vector("anchor"), "a new cluster gets a new issued ID")
    assertEquals(k2.map(_.issuedRunId), Vector(erRunId.value))
  }

  test("a prior registry entry whose anchor is absent from the run is carried forward") {
    val absent = "sc-researcher:v1:" + "cd" * 32
    val res = researchers(Vector.empty, Vector(issued(absent, mention("conf/et/Gone", 1))))
    assert(res.findings.isEmpty, res.findings)
    val kept = res.issued.filter(_.researcherId == absent)
    assertEquals(kept.map(_.anchorMentionId), Vector(mention("conf/et/Gone", 1)))
    assertEquals(kept.map(_.basis), Vector("reused"))
    assert(!res.canonical.exists(_.researcherId.value == absent), "an absent anchor got a cluster")
  }

  test("two issued IDs found to be one researcher: the smaller stays and SAME_AS links them") {
    val idA = "sc-researcher:v1:" + "1" * 64
    val idB = "sc-researcher:v1:" + "2" * 64
    val res = researchers(Vector(edge(k(2), k(4))), Vector(issued(idA, k(2)), issued(idB, k(4))))
    assertEquals(idOf(res, k(2)), idA)
    assertEquals(idOf(res, k(4)), idA)
    val sameAs = res.links.filter(_.linkType == IdentityLinkType.SAME_AS)
    assert(sameAs.exists(l => l.fromId.value == idB && l.toId.value == idA), sameAs)
    assert(!res.canonical.exists(_.researcherId.value == idB), "issued ID B was rewritten")
  }

  test("ResearcherIds do not depend on input order or on the ER run ID") {
    def ids(d: Data, runId: RunId) =
      val vv = verified(d)
      val c = ctx(R, runId = runId)
      val res = Clustering.researchers(vv, c, Resolver.decide(vv, c), Vector.empty)
      res.canonical.map(x => x.researcherId.value -> x.memberMentionIds.map(_.value))
    val expected = ids(data, erRunId)
    val reversed = data.copy(works = data.works.reverse, sourceWorks = data.sourceWorks.reverse)
    assertEquals(ids(reversed, erRunId), expected)
    assertEquals(ids(data, otherRunId), expected)
    assert(expected.exists(_._1 == s"orcid:$orcidA"), s"precondition: K1+K6 merge: $expected")
  }
