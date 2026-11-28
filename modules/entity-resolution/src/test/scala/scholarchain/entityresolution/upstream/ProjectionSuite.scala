package scholarchain.entityresolution.upstream

import java.nio.file.Paths

import scholarchain.core.blocking.{CandidateEntityKind, RefKind}
import scholarchain.core.enums.{IdentifierScheme, MatchOutcome, SourceRefKind, SourceType}
import scholarchain.core.enums.{UpstreamDataset, UpstreamRefOutcome}
import scholarchain.core.id.*
import scholarchain.core.model.{CanonicalResearcher, MatchDecision, SourceRefMembership, WorkLink}
import scholarchain.core.provenance.{Provenance, RunManifest}
import scholarchain.entityresolution.resolve.*
import scholarchain.entityresolution.review.ReviewFixtures.right

/** The pure projection on hand-built ER outputs (tests only): the categories, cluster-constraint
  * blocking, source-only clusters, status copying and the fail-closed consistency checks.
  */
class ProjectionSuite extends munit.FunSuite:
  private val erRun = right(RunId.parse("run-33333333-3333-4333-8333-333333333333"))
  private val projRun = right(RunId.parse("run-66666666-6666-4666-8666-666666666666"))
  private val input = right(RunId.parse("run-11111111-1111-4111-8111-111111111111"))
  private val wPolicy = "er-resolution-v1.p0r12.work"
  private val rPolicy = "er-resolution-v1.p0r12.researcher"

  private def prov(support: String) = Provenance(
    SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(input),
    supportRef = Some(support),
    step = ErVersions.ClusterStep,
    stepVersion = ErVersions.StepVersion,
    runId = erRun
  )

  private def ref(s: String): StableRef = right(StableRef.parse(s))

  private def dec(
      a: String,
      b: String,
      outcome: MatchOutcome,
      policy: String,
      rules: Vector[String] = Vector("path:EXACT_ID", "exact-id.DOI.match"),
      confidence: Double = 0.99
  ): MatchDecision =
    MatchDecision(
      decisionId = MatchDecisionId.of(ref(a), ref(b), policy, erRun),
      sourceId = ref(a),
      targetId = ref(b),
      features = Map.empty,
      rulesFired = rules,
      decision = outcome,
      confidence = confidence,
      reasonCodes = Vector.empty,
      policyVersion = policy,
      decidedAt = "2026-11-08T12:00:00Z",
      runId = erRun,
      provenance = prov("cand:x")
    )

  private def violation(d: MatchDecision, c: ClusterConstraint, kind: CandidateEntityKind) =
    ClusterViolation(
      ClusterViolation.Schema,
      s"v-${d.decisionId.value.takeRight(8)}-$c",
      kind,
      "pair:x",
      d.decisionId.value,
      c,
      Vector(d.sourceId.value, d.targetId.value),
      "test",
      d.policyVersion,
      erRun.value,
      prov("v")
    )

  private def manifest = RunManifest(
    runId = erRun,
    parentRunIds = Vector(input),
    step = ErVersions.RunStep,
    stepVersion = ErVersions.StepVersion,
    codeRevision = "0" * 40,
    configVersion = 1,
    configHash = "sha256:" + "0" * 64,
    inputs = Vector.empty,
    parameters = Map.empty,
    outputSchemaVersions = Vector.empty,
    createdAt = "2026-11-08T12:00:00Z"
  )

  // ------------------------------------------------------------------ works

  private val W1 = "dblp:conf/fix/W1"
  private val W2 = "dblp:conf/fix/W2"
  private val W3 = "dblp:conf/fix/W3"
  private val O1 = "openalex:W1000000001"
  private val O2 = "openalex:W1000000002"
  private val O3 = "openalex:W1000000003"
  private val O4 = "openalex:W1000000004"
  private val O5 = "openalex:W1000000005"
  private val C1 = "crossref:10.1000/c1"
  private val C2 = "crossref:10.1000/c2"

  private val d1 = dec(O1, W1, MatchOutcome.ACCEPTED, wPolicy)
  private val d2 = dec(O2, W1, MatchOutcome.ACCEPTED, wPolicy) // MULTI_ANCHOR
  private val d3 = dec(O2, W2, MatchOutcome.ACCEPTED, wPolicy) // MULTI_ANCHOR
  private val d4 = dec(O3, W3, MatchOutcome.ACCEPTED, wPolicy) // C5
  private val d5 = dec(O1, W2, MatchOutcome.ACCEPTED, wPolicy) // C5, O1 stays with W1
  private val dU = dec(C1, W1, MatchOutcome.UNRESOLVED, wPolicy, Vector("path:PROBABILISTIC"), 0.7)
  private val dS = dec(O4, C2, MatchOutcome.ACCEPTED, wPolicy) // source-only cluster
  private val dC = dec(O5, W2, MatchOutcome.CONFLICT, wPolicy, Vector("path:EXACT_ID"))

  private def cluster(
      w: String,
      ms: Vector[(String, MatchDecision)],
      status: MatchOutcome,
      confidence: Double = 0.99
  ) =
    WorkCluster(
      WorkCluster.Schema,
      w,
      WorkClusterMember(w, RefKind.DBLP_WORK) +: ms.map((r, d) =>
        WorkClusterMember(r, RefKind.SOURCE_WORK, Some(d.decisionId.value))
      ),
      status,
      confidence,
      wPolicy,
      erRun.value,
      prov(s"er-work-cluster:$w")
    )

  /** A hand-built run with these decisions: their facts, and every one of them available as a
    * joinedBy decision (the reader keeps only those that a cluster row names).
    */
  private def withDecisions(r: ErRun, ds: Vector[MatchDecision]): ErRun =
    r.copy(
      decisions = ds.map(DecisionFacts.of),
      joined = ds.map(d => d.decisionId.value -> d).toMap
    )

  private val workDecisions = Vector(d1, d2, d3, d4, d5, dU, dS, dC)

  private val workRunWithoutDecisions = ErRun(
    CandidateEntityKind.WORK,
    Paths.get("/nonexistent"),
    manifest,
    "",
    "",
    wPolicy,
    Vector.empty,
    Vector.empty,
    Vector(
      violation(d2, ClusterConstraint.MULTI_ANCHOR, CandidateEntityKind.WORK),
      violation(d3, ClusterConstraint.MULTI_ANCHOR, CandidateEntityKind.WORK),
      violation(d4, ClusterConstraint.C5_DISTINCT_PUBLICATION_OBJECT, CandidateEntityKind.WORK),
      violation(d5, ClusterConstraint.C5_DISTINCT_PUBLICATION_OBJECT, CandidateEntityKind.WORK)
    ),
    workClusters = Vector(
      cluster(W1, Vector(O1 -> d1), MatchOutcome.UNRESOLVED),
      cluster(W2, Vector.empty, MatchOutcome.CONFLICT, 1.0),
      cluster(W3, Vector.empty, MatchOutcome.UNRESOLVED, 1.0)
    )
  )

  private val workRun = withDecisions(workRunWithoutDecisions, workDecisions)

  private def outcome(p: Projected[?], o: UpstreamRefOutcome): Long =
    p.outcomes.find(_._1 == o).get._2

  private def diag(p: Projected[?], key: String*): Int =
    p.diagnostics.find(_.key == key.toVector).fold(0)(_.count)

  test("work links: only actual members; every category counted, zeros included") {
    val p = right(Projection.works(workRun, projRun))
    assertEquals(p.rows.map(_.linkedRef.value), Vector(O1))
    assertEquals(p.outcomes.map(_._1), UpstreamRefOutcome.values.toVector)
    assertEquals(outcome(p, UpstreamRefOutcome.LINKED), 1L)
    assertEquals(outcome(p, UpstreamRefOutcome.CLUSTER_CONSTRAINT_BLOCKED), 2L) // O2, O3
    assertEquals(outcome(p, UpstreamRefOutcome.AMBIGUOUS), 0L)
    assertEquals(outcome(p, UpstreamRefOutcome.CONFLICTING), 1L) // O5
    assertEquals(outcome(p, UpstreamRefOutcome.UNMATCHED), 3L) // C1, O4, C2
  }

  test("an ACCEPTED pair decision never overrides cluster membership") {
    val p = right(Projection.works(workRun, projRun))
    val l = p.rows.head
    // O1 has an ACCEPTED decision to W2 (blocked by C5); the row is its actual W1 membership
    assertEquals(l.workId.value, W1)
    assertEquals(l.matchDecisionId, d1.decisionId)
    assertEquals(diag(p, "workLink", "LINKED", "also-blocked:C5_DISTINCT_PUBLICATION_OBJECT"), 1)
    // O2 (MULTI_ANCHOR) and O3 (C5) are ACCEPTED for a DBLP work but have no row
    assert(!p.rows.exists(r => r.linkedRef.value == O2 || r.linkedRef.value == O3))
    assertEquals(diag(p, "workLink", "CLUSTER_CONSTRAINT_BLOCKED", "constraint:MULTI_ANCHOR"), 1)
    val c5 = "constraint:C5_DISTINCT_PUBLICATION_OBJECT"
    assertEquals(diag(p, "workLink", "CLUSTER_CONSTRAINT_BLOCKED", c5), 1)
  }

  test("UNRESOLVED-only and source-only-cluster source works are excluded and counted") {
    val p = right(Projection.works(workRun, projRun))
    assertEquals(diag(p, "workLink", "UNMATCHED", "decisions:UNRESOLVED"), 1) // C1
    assertEquals(diag(p, "workLink", "UNMATCHED", "source-only-cluster"), 2) // O4, C2
    assertEquals(diag(p, "workLink", "SOURCE_ONLY_CLUSTERS"), 1)
    assertEquals(diag(p, "workLink", "DECISION", "ACCEPTED", "constraint-blocked"), 4)
  }

  test("a source-only chain of 200000 ACCEPTED links projects identically in both link orders") {
    // stack safety of the component computation (review round 7, finding 1); the reverse order
    // made the earlier recursive find build one parent chain of depth n - 1. Each projection runs
    // on a thread with a fixed 1 MiB stack, never on the runner's thread (review round 8, minor 5)
    val n = 200000
    def o(i: Int) = s"openalex:W${1000000000L + i}"
    val chain = Vector.tabulate(n - 1)(i => dec(o(i), o(i + 1), MatchOutcome.ACCEPTED, wPolicy))
    def project(ds: Vector[MatchDecision]): Projected[WorkLink] =
      val r = BoundedStack.onThread(BoundedStack.OneMiB)(
        Projection.works(
          withDecisions(workRun, ds).copy(violations = Vector.empty, workClusters = Vector.empty),
          projRun
        )
      )
      r match
        case Right(Right(p)) => p
        case other           => fail(s"projection on a 1 MiB stack failed: $other")
    val fwd = project(chain)
    val rev = project(chain.reverse)
    assertEquals(fwd.rows, Vector.empty[WorkLink])
    assertEquals(outcome(fwd, UpstreamRefOutcome.UNMATCHED), n.toLong)
    assertEquals(diag(fwd, "workLink", "UNMATCHED", "source-only-cluster"), n)
    assertEquals(diag(fwd, "workLink", "SOURCE_ONLY_CLUSTERS"), 1)
    assertEquals(rev, fwd)
  }

  test("work link fields: path, scheme, cluster status copied (never promoted), provenance") {
    val l = right(Projection.works(workRun, projRun)).rows.head
    val expected =
      WorkLinkId.of(right(WorkId.parse(W1)), right(SourceRecordId.parse(O1)), wPolicy)
    assertEquals(l.linkId, expected)
    assertEquals(l.matchPath, "EXACT_ID")
    assertEquals(l.identifierScheme, Some(IdentifierScheme.DOI))
    assertEquals(l.clusterIdentityStatus, MatchOutcome.UNRESOLVED)
    assertEquals(l.linkedSource, SourceType.OPENALEX)
    assertEquals(l.erRunId, erRun)
    assertEquals(l.provenance.inputRunIds, Vector(erRun))
    assertEquals(l.provenance.supportRef, Some(d1.decisionId.value))
    assertEquals(l.provenance.runId, projRun)
    assertEquals(l.provenance.step, Projection.Step)
    assertEquals(WorkLink.validate(l), Vector.empty)
  }

  private def failsWith(r: Either[Vector[String], ?], expect: String): Unit =
    r match
      case Right(_)   => fail(s"expected a failure containing '$expect'")
      case Left(errs) => assert(errs.exists(_.contains(expect)), errs.mkString("\n"))

  test("fail closed: an ACCEPTED decision neither applied nor blocked") {
    val dX = dec(O5, W1, MatchOutcome.ACCEPTED, wPolicy)
    val run = withDecisions(workRun, workDecisions :+ dX)
    failsWith(Projection.works(run, projRun), "differs from the component")
  }

  test("fail closed: a reference in two clusters") {
    val twice = cluster(W2, Vector(O1 -> d1), MatchOutcome.CONFLICT)
    val run = workRun.copy(workClusters =
      workRun.workClusters.map(w => if w.workId == W2 then twice else w)
    )
    failsWith(Projection.works(run, projRun), "at most one cluster")
  }

  test("fail closed: an anchored cluster missing from the output") {
    val run = workRun.copy(workClusters = workRun.workClusters.filterNot(_.workId == W1))
    failsWith(Projection.works(run, projRun), "anchored cluster is missing")
  }

  test("fail closed: joinedBy missing, unknown or with its other endpoint outside the cluster") {
    def withMember(m: WorkClusterMember) = workRun.copy(workClusters =
      workRun.workClusters.map(w =>
        if w.workId == W1 then w.copy(members = w.members.map(x => if x.ref == O1 then m else x))
        else w
      )
    )
    failsWith(
      Projection.works(withMember(WorkClusterMember(O1, RefKind.SOURCE_WORK, None)), projRun),
      "no joinedBy"
    )
    failsWith(
      Projection.works(
        withMember(WorkClusterMember(O1, RefKind.SOURCE_WORK, Some(d5.decisionId.value))),
        projRun
      ),
      "other endpoint is not in the work's cluster"
    )
    failsWith(
      Projection.works(
        withMember(WorkClusterMember(O1, RefKind.SOURCE_WORK, Some(dU.decisionId.value))),
        projRun
      ),
      "not ACCEPTED"
    )
  }

  test("fail closed: a violation naming a non-ACCEPTED decision; an EXACT_ID without a scheme") {
    val v = violation(dU, ClusterConstraint.C3_CANNOT_LINK, CandidateEntityKind.WORK)
    val run = workRun.copy(violations = workRun.violations :+ v)
    failsWith(Projection.works(run, projRun), "names a UNRESOLVED decision")
    val bare = dec(O1, W1, MatchOutcome.ACCEPTED, wPolicy, Vector("path:EXACT_ID"))
    val withBare = withDecisions(workRun, workDecisions.map(d => if d == d1 then bare else d))
    val run2 = withBare.copy(
      workClusters = workRun.workClusters.map(w =>
        if w.workId == W1 then cluster(W1, Vector(O1 -> bare), MatchOutcome.UNRESOLVED) else w
      )
    )
    failsWith(Projection.works(run2, projRun), "exactly one required")
  }

  test("every mapped ER identifier scheme exists") {
    Projection.CoreSchemeOf.keys.foreach(k => assert(ErScheme.values.exists(_.toString == k), k))
  }

  // ------------------------------------------------------------------ researchers

  private val M1 = "mention:dblp:conf/fix/W1#1"
  private val M2 = "mention:dblp:conf/fix/W2#1"
  private val SA1 = "source-author:openalex:W1000000001#1"
  private val SA2 = "source-author:openalex:W1000000002#1"
  private val SA3 = "source-author:crossref:10.1000/c1#2"
  private val SA4 = "source-author:openalex:W1000000003#1"
  private val P1 = "orcid-record:0000-0002-1825-0097"
  private val R1 = ResearcherId.scholarChain(rPolicy, right(AuthorMentionId.parse(M1)))
  private val R2 = ResearcherId.scholarChain(rPolicy, right(AuthorMentionId.parse(M2)))

  private val e1 = dec(M1, SA1, MatchOutcome.ACCEPTED, rPolicy, Vector("path:PROBABILISTIC"), 0.98)
  private val e2 = dec(M1, P1, MatchOutcome.ACCEPTED, rPolicy, Vector("path:EXACT_ID"), 0.99)
  private val e3 = dec(M2, SA2, MatchOutcome.ACCEPTED, rPolicy, Vector("path:EXACT_ID"), 0.99)
  private val e4 = dec(M2, SA3, MatchOutcome.CONFLICT, rPolicy, Vector("path:EXACT_ID"), 0.99)
  private val e5 = dec(M1, SA4, MatchOutcome.ACCEPTED, rPolicy, Vector("path:EXACT_ID"), 0.99)

  private def member(rid: ResearcherId, r: String, kind: RefKind, src: String, jb: Option[String]) =
    ResearcherClusterMember(
      ResearcherClusterMember.Schema,
      rid.value,
      s"er-cluster-members:${rid.value}@${erRun.value}",
      r,
      kind,
      src,
      jb,
      rPolicy,
      erRun.value,
      prov("m")
    )

  private def canon(rid: ResearcherId, mention: String, status: MatchOutcome, conf: Double) =
    CanonicalResearcher(
      researcherId = rid,
      displayName = "Invented Name",
      externalIds = Vector.empty,
      memberMentionIds = Vector(right(AuthorMentionId.parse(mention))),
      identityConfidence = conf,
      identityStatus = status,
      policyVersion = rPolicy,
      provenance = prov("c")
    )

  private val researcherRunWithoutDecisions = ErRun(
    CandidateEntityKind.RESEARCHER,
    Paths.get("/nonexistent"),
    manifest,
    "",
    "",
    rPolicy,
    Vector.empty,
    Vector.empty,
    Vector(violation(e5, ClusterConstraint.C2_SAME_RECORD_SLOT, CandidateEntityKind.RESEARCHER)),
    canonical = Vector(
      canon(R1, M1, MatchOutcome.ACCEPTED, 0.98),
      canon(R2, M2, MatchOutcome.CONFLICT, 0.99)
    ),
    members = Vector(
      member(R1, M1, RefKind.DBLP_MENTION, "dblp:conf/fix/W1", Some(e1.decisionId.value)),
      member(R1, SA1, RefKind.SOURCE_AUTHOR, "openalex:W1000000001", Some(e1.decisionId.value)),
      member(R1, P1, RefKind.SOURCE_PERSON, "orcid:0000-0002-1825-0097", Some(e2.decisionId.value)),
      member(R2, M2, RefKind.DBLP_MENTION, "dblp:conf/fix/W2", Some(e3.decisionId.value)),
      member(R2, SA2, RefKind.SOURCE_AUTHOR, "openalex:W1000000002", Some(e3.decisionId.value))
    )
  )

  private val researcherRun =
    withDecisions(researcherRunWithoutDecisions, Vector(e1, e2, e3, e4, e5))

  test("memberships: only source member rows; CONFLICT researcher kept with its status") {
    val p = right(Projection.researchers(researcherRun, projRun))
    assertEquals(p.rows.map(_.ref.value).toSet, Set(SA1, P1, SA2))
    val byRef = p.rows.map(m => m.ref.value -> m).toMap
    assertEquals(byRef(SA2).researcherIdentityStatus, MatchOutcome.CONFLICT)
    assertEquals(byRef(SA1).researcherIdentityConfidence, 0.98)
    assertEquals(byRef(SA1).position, Some(1))
    assertEquals(byRef(P1).refKind, SourceRefKind.SOURCE_PERSON)
    assertEquals(byRef(P1).position, None)
    assertEquals(
      byRef(SA1).membershipId,
      SourceRefMembershipId.of(R1, ref(SA1), rPolicy)
    )
    p.rows.foreach(m => assertEquals(SourceRefMembership.validate(m), Vector.empty))
    assertEquals(diag(p, "sourceRefMembership", "DROPPED", "DBLP_MENTION-member-rows"), 2)
  }

  test("memberships: CONFLICTING and CLUSTER_CONSTRAINT_BLOCKED references get no row") {
    val p = right(Projection.researchers(researcherRun, projRun))
    assertEquals(outcome(p, UpstreamRefOutcome.LINKED), 3L)
    assertEquals(outcome(p, UpstreamRefOutcome.CONFLICTING), 1L) // SA3
    assertEquals(outcome(p, UpstreamRefOutcome.CLUSTER_CONSTRAINT_BLOCKED), 1L) // SA4
    assertEquals(outcome(p, UpstreamRefOutcome.AMBIGUOUS), 0L)
    assertEquals(outcome(p, UpstreamRefOutcome.UNMATCHED), 0L)
    assert(!p.rows.exists(m => m.ref.value == SA3 || m.ref.value == SA4))
    assertEquals(diag(p, "sourceRefMembership", "DECISION", "ACCEPTED", "same-cluster"), 3)
    assertEquals(
      diag(p, "sourceRefMembership", "DECISION", "CONFLICT", "endpoint-without-output-cluster"),
      1
    )
  }

  test("fail closed: researcher joinedBy that does not name the ref; mention set mismatch") {
    val bad = researcherRun.copy(members =
      researcherRun.members.map(m =>
        if m.ref == SA2 then m.copy(joinedBy = Some(e1.decisionId.value)) else m
      )
    )
    failsWith(Projection.researchers(bad, projRun), "not an endpoint")
    val bad2 = researcherRun.copy(members = researcherRun.members.filterNot(_.ref == M2))
    failsWith(Projection.researchers(bad2, projRun), "memberMentionIds")
  }

  test("dataset prefixes are the core counter prefixes") {
    assertEquals(UpstreamDataset.WORK_LINK.prefix, "workLink")
    assertEquals(UpstreamDataset.SOURCE_REF_MEMBERSHIP.prefix, "sourceRefMembership")
  }
