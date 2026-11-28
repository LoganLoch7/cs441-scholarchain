package scholarchain.core

import scala.io.Source

import scholarchain.core.Fixtures.{mentionId, orcidResearcher, right, runId, upstreamRunId, workId}
import scholarchain.core.P6Fixtures.{Entry, ref, sparkProvenance}
import scholarchain.core.enums.*
import scholarchain.core.id.*
import scholarchain.core.model.*
import scholarchain.core.provenance.Provenance

/** Synthetic SPEC-P6-UPSTREAM-LINKS fixtures (every identifier invented) and their goldens under
  * wire/p6-upstream and schema/p6-upstream. The ID vectors below were computed independently with
  * the Python reference of SPEC-P6-UPSTREAM-LINKS Appendix A, not with the Scala code under test.
  */
object UpstreamFixtures:
  def golden(name: String): String =
    val src = Source.fromResource(s"wire/p6-upstream/$name.json")(using scala.io.Codec.UTF8)
    try src.mkString.stripSuffix("\n")
    finally src.close()

  def frozenSchema(name: String): String =
    val src = Source.fromResource(s"schema/p6-upstream/$name.txt")(using scala.io.Codec.UTF8)
    try src.mkString.stripSuffix("\n")
    finally src.close()

  // independent vectors (Appendix A)
  val WorkDecisionVector =
    "match:v1:5a58e7033a099b8bd74220b98c7233ecde36c8491ec84f8830da3255e9816c38"
  val MemberDecisionVector =
    "match:v1:bd0fe2844f04e02fd36e382cf7cdd8b0c01e778ec8635e7b64ae1ca6574615d4"
  val LinkVector =
    "work-link:v1:629edd6c6864585cc41b2bc86435e2390c473db39f8b1d141f2ae7a27a4d949b"
  val MembershipVector =
    "source-ref-membership:v1:ad3bde98fb2f821a3df87d60438d563b67b632bfab1b69df3e670cb330742700"
  val AffiliationVector =
    "authorship-affiliation:v1:ba76d6c9b9bf8c1b5c28de46bc4b20f72d79d4a00f5aacc2dfe84ba8ae4a3ff4"
  val RawAffiliationVector =
    "authorship-affiliation:v1:09263824dbe950f20ec8cc82988dea914ba75cc33b53adf67d72c29057f116db"

  val workPolicy = "er-v1.work"
  val researcherPolicy = "er-v1.researcher"
  val affiliationPolicy = "enrichment-v1"
  val projectionStep = "entity-resolution.upstream-projection"

  val oaWork: SourceRecordId = right(SourceRecordId.of(SourceType.OPENALEX, "W1234567"))
  val crWork: SourceRecordId = right(SourceRecordId.of(SourceType.CROSSREF, "10.1234/EXAMPLE"))
  val workRef: StableRef = ref(workId.value)
  val oaRef: StableRef = ref(oaWork.value)
  val author1: StableRef = right(SourceRefs.author(oaWork, 1))
  val author2: StableRef = right(SourceRefs.author(oaWork, 2))
  val personRef: StableRef = right(SourceRefs.person("0000-0002-1825-0097"))
  val mention1: StableRef = ref(mentionId(1).value)

  def projectionProvenance(support: String, policy: String): Provenance = Provenance(
    SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(upstreamRunId),
    supportRef = Some(support),
    step = projectionStep,
    stepVersion = "0.1.0",
    policyVersion = Some(policy),
    runId = runId
  )

  def decision(
      source: StableRef,
      target: StableRef,
      policy: String,
      outcome: MatchOutcome = MatchOutcome.ACCEPTED,
      confidence: Double = 0.99
  ): MatchDecision = MatchDecision(
    decisionId = MatchDecisionId.of(source, target, policy, upstreamRunId),
    sourceId = source,
    targetId = target,
    features = Map.empty,
    rulesFired = Vector("path:EXACT_ID"),
    decision = outcome,
    confidence = confidence,
    reasonCodes = Vector.empty,
    policyVersion = policy,
    decidedAt = "2026-11-11T20:31:53.582Z",
    runId = upstreamRunId,
    provenance = Fixtures.derivedProvenance.copy(
      step = "entity-resolution.resolve",
      supportRef = None,
      inputRunIds = Vector(runId),
      runId = upstreamRunId
    )
  )

  val workDecision: MatchDecision = decision(workRef, oaRef, workPolicy)
  val memberDecision: MatchDecision = decision(mention1, author1, researcherPolicy)

  val workLink: WorkLink = WorkLink(
    linkId = WorkLinkId.of(workId, oaWork, workPolicy),
    workId = workId,
    linkedRef = oaWork,
    linkedSource = SourceType.OPENALEX,
    matchDecisionId = workDecision.decisionId,
    decision = MatchOutcome.ACCEPTED,
    decisionConfidence = 0.99,
    matchPath = "EXACT_ID",
    identifierScheme = Some(IdentifierScheme.DOI),
    clusterIdentityStatus = MatchOutcome.ACCEPTED,
    clusterIdentityConfidence = 0.98,
    policyVersion = workPolicy,
    erRunId = upstreamRunId,
    provenance = projectionProvenance(workDecision.decisionId.value, workPolicy)
  )

  /** A CONFLICT researcher's membership: kept with its status, never merged. */
  val membership: SourceRefMembership = SourceRefMembership(
    membershipId = SourceRefMembershipId.of(orcidResearcher, author1, researcherPolicy),
    researcherId = orcidResearcher,
    ref = author1,
    refKind = SourceRefKind.SOURCE_AUTHOR,
    sourceRecordId = oaWork,
    position = Some(1),
    joinedBy = memberDecision.decisionId,
    researcherIdentityStatus = MatchOutcome.CONFLICT,
    researcherIdentityConfidence = 0.62,
    policyVersion = researcherPolicy,
    erRunId = upstreamRunId,
    provenance = projectionProvenance(memberDecision.decisionId.value, researcherPolicy)
  )

  val rorTarget: AuthorshipAffiliation.Target =
    AuthorshipAffiliation.Target.Identified(ref("institution:ror:05dxps055"), IdentifierScheme.ROR)

  val affiliation: AuthorshipAffiliation = right(
    AuthorshipAffiliation.build(
      workLink,
      1,
      Some(membership),
      rorTarget,
      affiliationPolicy,
      sparkProvenance
    )
  )

  val entries: Vector[Entry[?]] = Vector(
    Entry("work-link-v1", workLink),
    Entry("source-ref-membership-v1", membership),
    Entry("authorship-affiliation-v1", affiliation)
  )
