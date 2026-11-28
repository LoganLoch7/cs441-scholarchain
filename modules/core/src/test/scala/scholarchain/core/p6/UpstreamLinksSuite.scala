package scholarchain.core.p6

import scholarchain.core.Fixtures.{dblpProvenance, mentionId, orcidResearcher, right, runId}
import scholarchain.core.Fixtures.{scResearcher, workId}
import scholarchain.core.P6Fixtures.{ref, sparkProvenance}
import scholarchain.core.UpstreamFixtures.*
import scholarchain.core.enums.*
import scholarchain.core.id.*
import scholarchain.core.model.*
import scholarchain.core.validation.{FindingCode, ValidationFinding}

/** Semantics of SPEC-P6-UPSTREAM-LINKS: record rules, table invariants, decision checks, the
  * membership-based counterpart rule, outcome categories and the identifier-only affiliation rule.
  */
class UpstreamLinksSuite extends munit.FunSuite:
  private def fields(fs: Vector[ValidationFinding]): Vector[String] = fs.map(_.field)
  private def assertClean(fs: Vector[ValidationFinding])(using munit.Location): Unit =
    assertEquals(fs, Vector.empty)
  private def assertFlags(fs: Vector[ValidationFinding], field: String)(using
      munit.Location
  ): Unit = assert(fields(fs).contains(field), s"expected a finding on $field, got $fs")

  // ---------------------------------------------------------------- work-link-v1

  test("work-link: fixture is valid and consistent with its supporting decision"):
    assertClean(WorkLink.validate(workLink))
    assertClean(WorkLink.checkDecision(workLink, workDecision, Set(workId.value, oaWork.value)))
    assertClean(WorkLink.checkTable(Vector(workLink)))

  test("work-link: linkId is run-independent and policy-scoped"):
    val otherRun = right(RunId.parse("run-11111111-2222-4333-8444-555555555555"))
    assertEquals(WorkLinkId.of(workId, oaWork, workPolicy), workLink.linkId)
    val rerun = workLink.copy(
      erRunId = otherRun,
      provenance = workLink.provenance.copy(inputRunIds = Vector(otherRun))
    )
    assertClean(WorkLink.validate(rerun))
    assertEquals(rerun.linkId, workLink.linkId)
    assertNotEquals(WorkLinkId.of(workId, oaWork, "er-v2.work"), workLink.linkId)
    assertNotEquals(WorkLinkId.of(workId, crWork, workPolicy), workLink.linkId)

  test("work-link: record rules reject every documented violation"):
    def flags(l: WorkLink, field: String)(using munit.Location) =
      assertFlags(WorkLink.validate(l), field)
    flags(workLink.copy(decision = MatchOutcome.CONFLICT), "decision")
    flags(workLink.copy(matchPath = "exact-id"), "matchPath")
    flags(workLink.copy(matchPath = ""), "matchPath")
    flags(workLink.copy(linkedSource = SourceType.DBLP), "linkedSource")
    flags(workLink.copy(linkedSource = SourceType.CROSSREF), "linkedRef")
    flags(workLink.copy(clusterIdentityStatus = MatchOutcome.REJECTED), "clusterIdentityStatus")
    flags(workLink.copy(decisionConfidence = 1.5), "decisionConfidence")
    flags(
      workLink.copy(provenance = workLink.provenance.copy(supportRef = None)),
      "provenance.supportRef"
    )
    val unrelatedRun = right(RunId.parse("run-11111111-2222-4333-8444-555555555555"))
    flags(
      workLink.copy(provenance = workLink.provenance.copy(inputRunIds = Vector(unrelatedRun))),
      "provenance.inputRunIds"
    )
    flags(workLink.copy(provenance = dblpProvenance), "provenance.sourceType")
    val wrongId = workLink.copy(linkId = WorkLinkId.of(workId, crWork, workPolicy))
    assert(WorkLink.validate(wrongId).exists(_.code == FindingCode.MALFORMED_STABLE_ID))
    // the linked DBLP work itself as linkedRef is never a valid link
    val dblpSelf = right(SourceRecordId.parse(workId.value))
    flags(workLink.copy(linkedRef = dblpSelf), "linkedRef")

  test("work-link: CONFLICT and UNRESOLVED clusters keep their status (never promoted)"):
    Vector(MatchOutcome.CONFLICT, MatchOutcome.UNRESOLVED).foreach { s =>
      assertClean(WorkLink.validate(workLink.copy(clusterIdentityStatus = s)))
    }

  test("work-link: table invariants (pair unique, linkedRef at most once, linkId unique)"):
    val crLink = workLink.copy(
      linkId = WorkLinkId.of(workId, crWork, workPolicy),
      linkedRef = crWork,
      linkedSource = SourceType.CROSSREF
    )
    assertClean(WorkLink.checkTable(Vector(workLink, crLink)))
    assertFlags(WorkLink.checkTable(Vector(workLink, workLink)), "linkedRef")
    assertFlags(WorkLink.checkTable(Vector(workLink, workLink)), "linkId")
    val work2 = right(WorkId.dblp("journals/example/Sample2021"))
    val sameRefOtherWork =
      workLink.copy(workId = work2, linkId = WorkLinkId.of(work2, oaWork, workPolicy))
    val found = WorkLink.checkTable(Vector(workLink, sameRefOtherWork))
    assert(found.exists(_.detail.contains("more than one work")), found)

  test("work-link: decision check (ACCEPTED, endpoint, same cluster, confidence, policy, run)"):
    val members = Set(workId.value, oaWork.value)
    val conflict = decision(workRef, oaRef, workPolicy, MatchOutcome.CONFLICT)
    assertFlags(
      WorkLink
        .checkDecision(workLink.copy(matchDecisionId = conflict.decisionId), conflict, members),
      "matchDecisionId"
    )
    val notEndpoint = decision(workRef, ref(crWork.value), workPolicy)
    assertFlags(
      WorkLink.checkDecision(
        workLink.copy(matchDecisionId = notEndpoint.decisionId),
        notEndpoint,
        members
      ),
      "linkedRef"
    )
    val otherWork = decision(ref("dblp:conf/example/Other2024"), oaRef, workPolicy)
    assertFlags(
      WorkLink
        .checkDecision(workLink.copy(matchDecisionId = otherWork.decisionId), otherWork, members),
      "matchDecisionId"
    )
    assertFlags(
      WorkLink.checkDecision(workLink.copy(decisionConfidence = 0.5), workDecision, members),
      "decisionConfidence"
    )
    assertFlags(
      WorkLink.checkDecision(workLink, workDecision.copy(runId = runId), members),
      "erRunId"
    )
    assertFlags(
      WorkLink.checkDecision(workLink, workDecision.copy(policyVersion = "er-v2.work"), members),
      "policyVersion"
    )

  // ---------------------------------------------------------------- source-ref-membership-v1

  test("membership: fixture (CONFLICT researcher kept with status) is valid"):
    assertClean(SourceRefMembership.validate(membership))
    assertEquals(membership.researcherIdentityStatus, MatchOutcome.CONFLICT)
    assertClean(SourceRefMembership.checkTable(Vector(membership)))

  test("membership: ORCID person record is SOURCE_PERSON with orcid:<iD> and no position"):
    val person = membership.copy(
      membershipId = SourceRefMembershipId.of(orcidResearcher, personRef, researcherPolicy),
      ref = personRef,
      refKind = SourceRefKind.SOURCE_PERSON,
      sourceRecordId = right(SourceRecordId.of(SourceType.ORCID, "0000-0002-1825-0097")),
      position = None
    )
    assertClean(SourceRefMembership.validate(person))
    assertFlags(SourceRefMembership.validate(person.copy(position = Some(1))), "position")
    assertFlags(
      SourceRefMembership.validate(person.copy(refKind = SourceRefKind.SOURCE_AUTHOR)),
      "refKind"
    )

  test(
    "membership: only source-author and orcid-record refs; DBLP mentions, works and IDs refused"
  ):
    Vector(mention1, oaRef, ref(orcidResearcher.value), ref("source-author:dblp:conf/x/Y#1"))
      .foreach { r =>
        val m = membership.copy(
          ref = r,
          membershipId = SourceRefMembershipId.of(orcidResearcher, r, researcherPolicy)
        )
        assertFlags(SourceRefMembership.validate(m), "ref")
      }

  test("membership: kind, work, position, status and ID rules"):
    def flags(m: SourceRefMembership, field: String)(using munit.Location) =
      assertFlags(SourceRefMembership.validate(m), field)
    flags(membership.copy(refKind = SourceRefKind.SOURCE_PERSON), "refKind")
    flags(membership.copy(position = Some(2)), "position")
    flags(membership.copy(position = None), "position")
    flags(membership.copy(sourceRecordId = crWork), "sourceRecordId")
    flags(
      membership.copy(researcherIdentityStatus = MatchOutcome.REJECTED),
      "researcherIdentityStatus"
    )
    flags(
      membership.copy(provenance = membership.provenance.copy(supportRef = Some("x:y"))),
      "provenance.supportRef"
    )
    val moved = membership.copy(researcherId = scResearcher)
    assert(SourceRefMembership.validate(moved).exists(_.code == FindingCode.MALFORMED_STABLE_ID))
    assertNotEquals(
      SourceRefMembershipId.of(scResearcher, author1, researcherPolicy),
      membership.membershipId,
      "another researcher never reuses the ID"
    )

  test("membership: each ref belongs to at most one researcher; identity fields consistent"):
    val other = membership.copy(
      researcherId = scResearcher,
      membershipId = SourceRefMembershipId.of(scResearcher, author1, researcherPolicy)
    )
    assertFlags(SourceRefMembership.checkTable(Vector(membership, other)), "ref")
    val second = membership.copy(
      ref = author2,
      position = Some(2),
      membershipId = SourceRefMembershipId.of(orcidResearcher, author2, researcherPolicy),
      researcherIdentityStatus = MatchOutcome.ACCEPTED
    )
    assertFlags(
      SourceRefMembership.checkTable(Vector(membership, second)),
      "researcherIdentityStatus"
    )
    assertClean(
      SourceRefMembership.checkTable(
        Vector(membership, second.copy(researcherIdentityStatus = MatchOutcome.CONFLICT))
      )
    )

  test("membership: joinedBy is the decision that applied the member to THIS cluster"):
    val owners = Map(mention1.value -> orcidResearcher)
    val owner: StableRef => Option[ResearcherId] = r => owners.get(r.value)
    assertClean(SourceRefMembership.checkJoinedBy(membership, memberDecision, owner))
    // an ACCEPTED pair decision whose other endpoint belongs to another researcher never
    // establishes membership
    val elsewhere: StableRef => Option[ResearcherId] = _ => Some(scResearcher)
    assertFlags(
      SourceRefMembership.checkJoinedBy(membership, memberDecision, elsewhere),
      "joinedBy"
    )
    assertFlags(
      SourceRefMembership.checkJoinedBy(membership, memberDecision, _ => None),
      "joinedBy"
    )
    val conflict = decision(mention1, author1, researcherPolicy, MatchOutcome.CONFLICT)
    assertFlags(
      SourceRefMembership
        .checkJoinedBy(membership.copy(joinedBy = conflict.decisionId), conflict, owner),
      "joinedBy"
    )
    val unrelated = decision(mention1, author2, researcherPolicy)
    assertFlags(
      SourceRefMembership
        .checkJoinedBy(membership.copy(joinedBy = unrelated.decisionId), unrelated, owner),
      "joinedBy"
    )
    assertFlags(
      SourceRefMembership
        .checkJoinedBy(membership.copy(policyVersion = "er-v2.researcher"), memberDecision, owner),
      "policyVersion"
    )

  // ---------------------------------------------------------------- counterpart rule

  private val mentionOwner: AuthorMentionId => Option[ResearcherId] =
    m => Option.when(m == mentionId(1))(orcidResearcher)
  private val memberIndex = right(CounterpartLookup.membershipIndex(Vector(membership)))
  private val lookup = CounterpartLookup.of(
    mentionOwner,
    r => memberIndex.get(r.value),
    r => r == orcidResearcher || r == scResearcher
  )
  private def outcomeOf(d: MatchOutcome, mentionResearcher: ResearcherId, counterpart: String) =
    CounterpartLookup.outcome(
      d,
      mentionResearcher,
      MentionDecisionLink.resolveCounterpart(counterpart, lookup)
    )

  test("counterpart: JOINED only when the counterpart's ACTUAL membership is the same researcher"):
    assertEquals(
      outcomeOf(MatchOutcome.ACCEPTED, orcidResearcher, author1.value),
      CounterpartOutcome.JOINED
    )
    assertEquals(
      outcomeOf(MatchOutcome.ACCEPTED, scResearcher, author1.value),
      CounterpartOutcome.NOT_JOINED_DIFFERENT_RESEARCHER
    )
    assertEquals(
      outcomeOf(MatchOutcome.ACCEPTED, orcidResearcher, author2.value),
      CounterpartOutcome.ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE
    )
    assertEquals(
      outcomeOf(MatchOutcome.CONFLICT, orcidResearcher, author1.value),
      CounterpartOutcome.CONFLICTING
    )
    assertEquals(
      outcomeOf(MatchOutcome.CONFLICT, scResearcher, author2.value),
      CounterpartOutcome.CONFLICTING
    )
    assertEquals(
      outcomeOf(MatchOutcome.REJECTED, orcidResearcher, author1.value),
      CounterpartOutcome.NOT_LINKED_OTHER_DECISION
    )
    assertEquals(
      outcomeOf(MatchOutcome.UNRESOLVED, orcidResearcher, author1.value),
      CounterpartOutcome.NOT_LINKED_OTHER_DECISION
    )
    assertEquals(
      outcomeOf(MatchOutcome.ACCEPTED, orcidResearcher, "mention:not-a-work#1"),
      CounterpartOutcome.INVALID_COUNTERPART
    )

  test("counterpart: mentions use canonical membership; the identifier prefix never decides"):
    assertEquals(lookup(mention1), Some(orcidResearcher))
    assertEquals(lookup(ref(mentionId(2).value)), None)
    // orcid-record of the same iD as the researcher, but without a membership row: not resolved
    assertEquals(lookup(personRef), None)
    assertEquals(
      outcomeOf(MatchOutcome.ACCEPTED, orcidResearcher, personRef.value),
      CounterpartOutcome.ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE
    )
    assertEquals(lookup(ref(orcidResearcher.value)), Some(orcidResearcher))
    val unissued = right(ResearcherId.fromValidatedOrcid("0000-0003-1415-9269"))
    assertEquals(lookup(ref(unissued.value)), None)
    assertEquals(lookup(oaRef), None)

  test("counterpart: a duplicate membership ref fails the index (fail closed)"):
    val other = membership.copy(researcherId = scResearcher)
    assert(CounterpartLookup.membershipIndex(Vector(membership, other)).isLeft)

  test("counterpart: outcome roles and counter names"):
    assertEquals(
      CounterpartOutcome.values.toVector.flatMap(_.linkRole),
      Vector(
        DecisionLinkRole.JOINED,
        DecisionLinkRole.ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE,
        DecisionLinkRole.CONFLICTING
      )
    )
    assertEquals(CounterpartOutcome.JOINED.counter, "decisionLinkJoined")
    assertEquals(
      CounterpartOutcome.NOT_JOINED_DIFFERENT_RESEARCHER.counter,
      "decisionLinkNotJoinedDifferentResearcher"
    )

  // ---------------------------------------------------------------- outcome categories

  test("ref outcome classification: precedence and fail-closed inconsistencies"):
    import UpstreamRefOutcome.*
    assertEquals(classify(1, true, 3, 2), Right(LINKED))
    assertEquals(classify(0, true, 1, 0), Right(CLUSTER_CONSTRAINT_BLOCKED))
    assertEquals(classify(0, false, 2, 1), Right(AMBIGUOUS))
    assertEquals(classify(0, false, 0, 1), Right(CONFLICTING))
    assertEquals(classify(0, false, 0, 0), Right(UNMATCHED))
    assert(classify(2, false, 0, 0).isLeft, "a ref in two clusters")
    assert(classify(0, false, 1, 0).isLeft, "an accepted decision neither applied nor blocked")
    assert(classify(-1, false, 0, 0).isLeft)

  test("every producer counter is a distinct valid StageCount counter"):
    val counters =
      UpstreamDataset.values.toVector.flatMap(d =>
        UpstreamRefOutcome.values.toVector.map(_.counter(d))
      ) ++
        CounterpartOutcome.values.toVector.map(_.counter) ++
        AffiliationOutcome.values.toVector.map(_.counter) ++
        Vector(
          AffiliationOutcome.ResearcherUnresolvedRowsCounter,
          RawAffiliationExclusion.ExcludedStringsCounter
        ) ++
        RawAffiliationExclusion.values.toVector.map(_.counter)
    assertEquals(counters.distinct, counters)
    assertEquals(
      AffiliationOutcome.ONLY_INVALID_RAW_STRINGS.counter,
      "authorshipAffiliationOnlyInvalidRawStrings"
    )
    assertEquals(
      RawAffiliationExclusion.values.toVector.map(_.counter),
      Vector(
        "authorshipAffiliationRawStringsExcludedBlank",
        "authorshipAffiliationRawStringsExcludedTooLong",
        "authorshipAffiliationRawStringsExcludedControlCharacter",
        "authorshipAffiliationRawStringsExcludedUnclassified"
      )
    )
    assertEquals(
      RawAffiliationExclusion.ExcludedStringsCounter,
      "authorshipAffiliationRawStringsExcluded"
    )
    // the existing outcomes keep their order (new value appended)
    assertEquals(
      AffiliationOutcome.values.toVector.map(_.toString),
      Vector(
        "MATCHED_BY_IDENTIFIER",
        "UNMATCHED_RAW_STRING_ONLY",
        "NO_AFFILIATION_DATA",
        "SOURCE_WORK_NOT_LINKED",
        "SOURCE_WORK_LINK_NOT_ACCEPTED",
        "ONLY_INVALID_RAW_STRINGS"
      )
    )
    assertEquals(
      UpstreamRefOutcome.UNMATCHED.counter(UpstreamDataset.WORK_LINK),
      "workLinkUnmatched"
    )
    assertEquals(
      UpstreamRefOutcome.CLUSTER_CONSTRAINT_BLOCKED.counter(UpstreamDataset.SOURCE_REF_MEMBERSHIP),
      "sourceRefMembershipClusterConstraintBlocked"
    )
    counters.foreach { c =>
      assertClean(
        StageCount.validate(
          StageCount("entity-resolution.upstream-projection", c, None, 0, sparkProvenance)
        )
      )
    }

  // ---------------------------------------------------------------- authorship-affiliation-v1

  private def ext(scheme: IdentifierScheme, raw: String, normalized: Option[String]) =
    ExternalIdentifier(scheme, raw, normalized, dblpProvenance)
  private def author(affs: Vector[ExternalIdentifier], raw: Vector[String]) =
    SourceAuthor(
      1,
      "Ada Example",
      scholarchain.core.validation.Normalize.name("Ada Example"),
      Vector.empty,
      affs,
      raw
    )
  private val rorOf: String => Option[String] = Map("I27837315" -> "05dxps055").get
  private def excludedAt(i: Int, reasons: RawAffiliationExclusion*) =
    AuthorshipAffiliation.ExcludedRawAffiliation(i, reasons.toVector)

  test("affiliation: fixture row is valid; no researcher is allowed (fields absent together)"):
    assertClean(AuthorshipAffiliation.validate(affiliation))
    val noResearcher =
      affiliation.copy(researcherId = None, researcherIdentityStatus = None, membershipId = None)
    assertClean(AuthorshipAffiliation.validate(noResearcher))
    assertFlags(
      AuthorshipAffiliation.validate(affiliation.copy(membershipId = None)),
      "researcherId"
    )

  test(
    "affiliation targets: identifiers only, ROR preferred via the institution record, dedup, order"
  ):
    val a = author(
      Vector(
        ext(IdentifierScheme.OPENALEX, "https://openalex.org/I27837315", Some("I27837315")),
        ext(IdentifierScheme.ROR, "https://ror.org/05dxps055", Some("05dxps055")),
        ext(IdentifierScheme.OPENALEX, "https://openalex.org/I99", Some("I99")),
        ext(IdentifierScheme.ROR, "not-a-ror", None),
        ext(IdentifierScheme.OPENALEX, "W1", Some("W1"))
      ),
      Vector("Example University, Somewhere")
    )
    val t = AuthorshipAffiliation.targetsFor(a, rorOf)
    assertEquals(t.outcome, AffiliationOutcome.MATCHED_BY_IDENTIFIER)
    assertEquals(
      t.targets,
      Vector(
        AuthorshipAffiliation.Target
          .Identified(ref("institution:openalex:I99"), IdentifierScheme.OPENALEX),
        AuthorshipAffiliation.Target
          .Identified(ref("institution:ror:05dxps055"), IdentifierScheme.ROR)
      )
    )
    assertEquals(t.skippedIdentifiers, 2)

  test("affiliation targets: raw strings unmatched (1-based; blanks excluded with reason BLANK)"):
    val t = AuthorshipAffiliation.targetsFor(
      author(Vector.empty, Vector("  ", "Example University")),
      rorOf
    )
    assertEquals(t.outcome, AffiliationOutcome.UNMATCHED_RAW_STRING_ONLY)
    assertEquals(t.targets, Vector(AuthorshipAffiliation.Target.RawOnly(2, "Example University")))
    assertEquals(t.excludedRawAffiliations, Vector(excludedAt(1, RawAffiliationExclusion.BLANK)))
    val row = right(
      AuthorshipAffiliation.build(
        workLink,
        1,
        None,
        t.targets.head,
        affiliationPolicy,
        sparkProvenance
      )
    )
    assertClean(AuthorshipAffiliation.validate(row))
    assertEquals(row.affiliationId.value, RawAffiliationVector)
    assertEquals(row.institutionId, None)
    assertEquals(row.rawAffiliation, Some("Example University"))
    // c13: a blank string still gives NO_AFFILIATION_DATA, and is now reported as excluded (BLANK)
    val none = AuthorshipAffiliation.targetsFor(author(Vector.empty, Vector(" ")), rorOf)
    assertEquals(
      none,
      AuthorshipAffiliation.Targets(
        AffiliationOutcome.NO_AFFILIATION_DATA,
        Vector.empty,
        0,
        Vector(excludedAt(1, RawAffiliationExclusion.BLANK))
      )
    )

  test("affiliation: target, basis, authorship and ID rules"):
    def flags(a: AuthorshipAffiliation, field: String)(using munit.Location) =
      assertFlags(AuthorshipAffiliation.validate(a), field)
    flags(affiliation.copy(institutionScheme = Some(IdentifierScheme.OPENALEX)), "institutionId")
    flags(affiliation.copy(institutionScheme = Some(IdentifierScheme.RINGGOLD)), "institutionId")
    flags(affiliation.copy(institutionId = Some(ref("institution:ringgold:123"))), "institutionId")
    flags(affiliation.copy(institutionId = None), "institutionId")
    flags(affiliation.copy(rawAffiliation = Some("x")), "rawAffiliation")
    flags(
      affiliation.copy(evidenceBasis = AffiliationEvidenceBasis.CROSSREF_AUTHORSHIP),
      "evidenceBasis"
    )
    flags(affiliation.copy(sourceAuthorRef = author2), "sourceAuthorRef")
    flags(
      affiliation.copy(researcherIdentityStatus = Some(MatchOutcome.REJECTED)),
      "researcherIdentityStatus"
    )
    flags(affiliation.copy(provenance = dblpProvenance), "provenance.sourceType")
    val unmatched = affiliation.copy(
      targetStatus = AffiliationTargetStatus.UNMATCHED_RAW_STRING_ONLY,
      institutionId = None,
      institutionScheme = None
    )
    flags(unmatched, "rawAffiliationIndex")
    flags(unmatched, "rawAffiliation")
    flags(
      unmatched.copy(rawAffiliationIndex = Some(0), rawAffiliation = Some("U")),
      "rawAffiliationIndex"
    )
    flags(
      unmatched.copy(rawAffiliationIndex = Some(1), rawAffiliation = Some("a\u0001b")),
      "rawAffiliation"
    )
    val moved = affiliation.copy(position = 2, sourceAuthorRef = author2)
    assert(AuthorshipAffiliation.validate(moved).exists(_.code == FindingCode.MALFORMED_STABLE_ID))

  test("affiliation: Crossref links give CROSSREF_AUTHORSHIP; duplicates are a table violation"):
    val crLink = workLink.copy(
      linkId = WorkLinkId.of(workId, crWork, workPolicy),
      linkedRef = crWork,
      linkedSource = SourceType.CROSSREF
    )
    val row = right(
      AuthorshipAffiliation.build(
        crLink,
        3,
        None,
        AuthorshipAffiliation.Target.RawOnly(1, "Dept. X"),
        affiliationPolicy,
        sparkProvenance
      )
    )
    assertEquals(row.evidenceBasis, AffiliationEvidenceBasis.CROSSREF_AUTHORSHIP)
    assertEquals(row.sourceAuthorRef.value, "source-author:crossref:10.1234/EXAMPLE#3")
    assertClean(AuthorshipAffiliation.validate(row))
    assertFlags(AuthorshipAffiliation.checkTable(Vector(affiliation, affiliation)), "affiliationId")
    assertClean(AuthorshipAffiliation.checkTable(Vector(affiliation, row)))

  test("affiliation is not employment: no temporal columns, distinct from AFFILIATED_WITH bases"):
    val names = AuthorshipAffiliation.columns.names.map(_.toLowerCase)
    val temporal =
      Set("year", "startyear", "endyear", "startdate", "enddate", "validfrom", "validto")
    assert(!names.exists(temporal), names)
    assertEquals(
      AffiliationEvidenceBasis.values.toVector.map(_.toString),
      Vector("OPENALEX_AUTHORSHIP", "CROSSREF_AUTHORSHIP")
    )
