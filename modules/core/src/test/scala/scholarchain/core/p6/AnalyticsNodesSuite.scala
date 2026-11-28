package scholarchain.core.p6

import scholarchain.core.Fixtures
import scholarchain.core.P6Fixtures.*
import scholarchain.core.enums.*
import scholarchain.core.id.*
import scholarchain.core.model.*
import scholarchain.core.validation.FindingCode

/** Mention resolution (D1, D2), nodes, AUTHORED edges, reference-entity IDs, reconciliation (D7)
  * and integrity records.
  */
class AnalyticsNodesSuite extends munit.FunSuite:
  private def fields(fs: Vector[scholarchain.core.validation.ValidationFinding]) =
    fs.map(_.field).toSet
  private val owner = MentionResolution.Owner(researcherA, MatchOutcome.CONFLICT, 0.62)

  test("resolution rule: one owner resolves and keeps CONFLICT status and confidence unchanged"):
    val r =
      MentionResolution.resolve(Fixtures.mentionId(1), Vector(owner), 1, "er-v1", sparkProvenance)
    assertEquals(r, resolution)
    assertEquals(MentionResolution.validate(r), Vector.empty)

  test("resolution rule: no owner and several owners are UNRESOLVED with their reason"):
    val none = MentionResolution.resolve(mention3, Vector.empty, 0, "er-v1", sparkProvenance)
    assertEquals(none.status, MentionResolutionStatus.UNRESOLVED)
    assertEquals(none.unresolvedReason, Some(UnresolvedReason.NOT_IN_ANY_CANONICAL_RESEARCHER))
    assertEquals(none.researcherId, None)
    val other = MentionResolution.Owner(researcherB, MatchOutcome.ACCEPTED, 0.9)
    val two = MentionResolution.resolve(mention3, Vector(owner, other), 0, "er-v1", sparkProvenance)
    assertEquals(two.unresolvedReason, Some(UnresolvedReason.AMBIGUOUS_MEMBERSHIP))
    val same =
      MentionResolution.resolve(mention3, Vector(owner, owner), 0, "er-v1", sparkProvenance)
    assertEquals(same.status, MentionResolutionStatus.RESOLVED)
    Vector(none, two).foreach(r => assertEquals(MentionResolution.validate(r), Vector.empty))

  test("resolution invariants: identity fields iff RESOLVED; REJECTED never resolves"):
    assert(fields(MentionResolution.validate(resolution.copy(researcherId = None)))("researcherId"))
    val rejected = resolution.copy(identityStatus = Some(MatchOutcome.REJECTED))
    assert(fields(MentionResolution.validate(rejected))("identityStatus"))
    val unresolvedWithId = resolution.copy(
      status = MentionResolutionStatus.UNRESOLVED,
      unresolvedReason = Some(UnresolvedReason.NOT_IN_ANY_CANONICAL_RESEARCHER)
    )
    assert(fields(MentionResolution.validate(unresolvedWithId))("researcherId"))
    val otherWork = resolution.copy(workId = workId2)
    assert(fields(MentionResolution.validate(otherWork))("workId"))

  test("researcher and work nodes"):
    assertEquals(ResearcherNode.validate(researcherNode), Vector.empty)
    val rejected = researcherNode.copy(identityStatus = MatchOutcome.REJECTED)
    assert(fields(ResearcherNode.validate(rejected))("identityStatus"))
    assertEquals(WorkNode.validate(workNode), Vector.empty)
    assert(fields(WorkNode.validate(workNode.copy(teamObserved = 5)))("teamObserved"))
    assert(fields(WorkNode.validate(workNode.copy(mentionCount = 4)))("mentionCount"))
    val unknownYear = workNode.copy(year = None)
    assertEquals(WorkNode.validate(unknownYear), Vector.empty)

  test("unresolved mention node keeps the observed name and its normalization"):
    assertEquals(AuthorMentionNode.validate(mentionNode), Vector.empty)
    assert(AuthorMentionNode.validate(mentionNode.copy(normalizedName = "x")).nonEmpty)
    assert(AuthorMentionNode.validate(mentionNode.copy(position = 4)).nonEmpty)

  test("AUTHORED: from = ResearcherId iff RESOLVED, else the mention itself"):
    assertEquals(AuthoredEdge.validate(authoredResolved), Vector.empty)
    assertEquals(AuthoredEdge.validate(authoredUnresolved), Vector.empty)
    val f = (e: AuthoredEdge) => fields(AuthoredEdge.validate(e))
    val mentionAsResolved = authoredUnresolved.copy(
      resolution = MentionResolutionStatus.RESOLVED,
      identityStatus = Some(MatchOutcome.ACCEPTED),
      identityConfidence = Some(0.9)
    )
    assert(f(mentionAsResolved)("fromId"))
    val researcherAsUnresolved = authoredResolved.copy(
      resolution = MentionResolutionStatus.UNRESOLVED,
      identityStatus = None,
      identityConfidence = None,
      mentionCount = 1
    )
    assert(f(researcherAsUnresolved)("fromId"))
    assert(
      f(authoredUnresolved.copy(identityStatus = Some(MatchOutcome.ACCEPTED)))("identityStatus")
    )
    assert(f(authoredResolved.copy(primaryMentionId = mentionId2OnOtherWork))("primaryMentionId"))
    val wrongId = authoredResolved.copy(workId = workId2, primaryMentionId = mentionId2OnOtherWork)
    assert(AuthoredEdge.validate(wrongId).exists(_.code == FindingCode.MALFORMED_STABLE_ID))

  private def mentionId2OnOtherWork: AuthorMentionId =
    Fixtures.right(AuthorMentionId.of(workId2, 1))

  test("AUTHORED edge ID is one per (author node, work, policy)"):
    assertEquals(
      AuthoredEdgeId.of(researcherRef, Fixtures.workId, "er-v1"),
      authoredResolved.edgeId
    )
    assertNotEquals(
      AuthoredEdgeId.of(mention3Ref, Fixtures.workId, "er-v1"),
      authoredResolved.edgeId
    )

  test("reference entity IDs come from source identifiers only"):
    assertEquals(
      ReferenceEntityIds.dblpVenue(Fixtures.workId).map(_.value),
      Some("venue:dblp:conf/example")
    )
    assertEquals(
      ReferenceEntityIds.dblpVenue(workId2).map(_.value),
      Some("venue:dblp:journals/example")
    )
    val thesis = Fixtures.right(WorkId.dblp("phd/Example2020"))
    assertEquals(ReferenceEntityIds.dblpVenue(thesis), None)
    assertEquals(
      ReferenceEntityIds.rorInstitution("05dxps055").map(_.value),
      Right("institution:ror:05dxps055")
    )
    assert(ReferenceEntityIds.rorInstitution("https://ror.org/05dxps055").isLeft)
    assertEquals(
      ReferenceEntityIds.ringgoldInstitution("6429").map(_.value),
      Right("institution:ringgold:6429")
    )
    assertEquals(
      ReferenceEntityIds.openAlexTopic("T10001").map(_.value),
      Right("topic:openalex:T10001")
    )
    assert(ReferenceEntityIds.openAlexTopic("W10001").isLeft)

  test("pair candidate classification precedence"):
    import PairReconciliation.classify
    val a = Some(researcherA)
    val b = Some(researcherB)
    assertEquals(classify(true, a, b, false), PairCandidateClass.DUPLICATE_WORK_LINE)
    assertEquals(classify(false, a, None, true), PairCandidateClass.UNRESOLVED_ENDPOINT)
    assertEquals(classify(false, a, a, true), PairCandidateClass.SAME_RESEARCHER)
    assertEquals(classify(false, a, b, true), PairCandidateClass.CAPPED_WORK)
    assertEquals(classify(false, a, b, false), PairCandidateClass.ELIGIBLE)

  test("reconciliation: classes add up; only unexplained triples fail"):
    assertEquals(PairReconciliation.validate(reconciliation), Vector.empty)
    val f = (r: PairReconciliation) => fields(PairReconciliation.validate(r))
    assert(f(reconciliation.copy(eligible = 10))("candidatesTotal"))
    val missing = reconciliation.copy(
      matchedTriples = 9,
      onlyInCandidates = 1,
      onlyInCanonical = 1,
      distinctPairSetsEqual = false
    )
    assert(f(missing)("status"))
    assertEquals(
      PairReconciliation.validate(
        missing.copy(status = ReconciliationStatus.UNEXPLAINED_DIFFERENCE)
      ),
      Vector.empty
    )
    assert(f(reconciliation.copy(onlyInCandidates = 1))("onlyInCandidates"))

  // HA2 (review round 2 BLOCKING): unexplained repeats and dangling candidates are part of the
  // status; explained duplicates never fail; pair-set equality never overrides the status
  private val unexplained = ReconciliationStatus.UNEXPLAINED_DIFFERENCE
  private def recFields(r: PairReconciliation) = fields(PairReconciliation.validate(r))

  test("HA2 status rule: clean match is RECONCILED"):
    assertEquals(PairReconciliation.statusFor(0, 0, 0, 0), ReconciliationStatus.RECONCILED)
    assertEquals(reconciliation.status, ReconciliationStatus.RECONCILED)
    assert(reconciliation.distinctPairSetsEqual)
    assertEquals(PairReconciliation.validate(reconciliation), Vector.empty)

  test("HA2 status rule: onlyIn* triples give UNEXPLAINED_DIFFERENCE, sets not equal"):
    assertEquals(PairReconciliation.statusFor(1, 0, 0, 0), unexplained)
    assertEquals(PairReconciliation.statusFor(0, 2, 0, 0), unexplained)
    assert(!PairReconciliation.distinctPairSetsEqual(1, 0))
    assert(!PairReconciliation.distinctPairSetsEqual(0, 2))
    val r = reconciliation.copy(
      matchedTriples = 9,
      onlyInCandidates = 1,
      onlyInCanonical = 1,
      distinctPairSetsEqual = false,
      status = unexplained
    )
    assertEquals(PairReconciliation.validate(r), Vector.empty)
    assert(recFields(r.copy(status = ReconciliationStatus.RECONCILED))("status"))

  test("HA2 status rule: unexplained repeats alone give UNEXPLAINED_DIFFERENCE, sets equal"):
    assertEquals(PairReconciliation.statusFor(0, 0, 1, 0), unexplained)
    val repeats = reconciliation.copy(unexplainedRepeatedCandidates = 3)
    // the clean-match status alongside an unexplained repeat is rejected
    assert(recFields(repeats)("status"))
    val ok = repeats.copy(status = unexplained)
    assertEquals(PairReconciliation.validate(ok), Vector.empty)
    // the separate pair-set fact stays true and does not override the status
    assert(ok.distinctPairSetsEqual)
    assertEquals(ok.status, unexplained)

  test("HA2 status rule: dangling candidates alone give UNEXPLAINED_DIFFERENCE"):
    assertEquals(PairReconciliation.statusFor(0, 0, 0, 1), unexplained)
    val dangling = reconciliation.copy(danglingCandidates = 2)
    assert(recFields(dangling)("status"))
    val ok = dangling.copy(status = unexplained)
    assertEquals(PairReconciliation.validate(ok), Vector.empty)
    assert(ok.distinctPairSetsEqual)

  test("HA2 status rule: explained duplicates alone stay RECONCILED"):
    // 20 = 5 duplicates + 2 + 2 + 0 + 11; only explained duplicates differ from the clean match
    val dups = reconciliation.copy(duplicateWorkLine = 5, unresolvedEndpoint = 2)
    assertEquals(PairReconciliation.validate(dups), Vector.empty)
    assertEquals(dups.status, ReconciliationStatus.RECONCILED)
    assert(recFields(dups.copy(status = unexplained))("status"))

  test("HA2 validator: negative and out-of-bound counts, inconsistent pair-set fact"):
    assert(
      recFields(reconciliation.copy(unexplainedRepeatedCandidates = -1))(
        "unexplainedRepeatedCandidates"
      )
    )
    assert(recFields(reconciliation.copy(danglingCandidates = -1))("danglingCandidates"))
    // dangling candidates have an unresolved endpoint: at most unresolvedEndpoint (6) +
    // duplicateWorkLine (1)
    assertEquals(
      PairReconciliation.validate(
        reconciliation.copy(danglingCandidates = 7, status = unexplained)
      ),
      Vector.empty
    )
    assert(
      recFields(reconciliation.copy(danglingCandidates = 8, status = unexplained))(
        "danglingCandidates"
      )
    )
    // repeats are non-duplicate candidates (19 here) and need a first occurrence
    assertEquals(
      PairReconciliation.validate(
        reconciliation.copy(unexplainedRepeatedCandidates = 18, status = unexplained)
      ),
      Vector.empty
    )
    assert(
      recFields(reconciliation.copy(unexplainedRepeatedCandidates = 19, status = unexplained))(
        "unexplainedRepeatedCandidates"
      )
    )
    // distinctPairSetsEqual must match the onlyIn* counts
    assert(recFields(reconciliation.copy(distinctPairSetsEqual = false))("distinctPairSetsEqual"))
    val unequal = reconciliation.copy(
      matchedTriples = 9,
      onlyInCandidates = 1,
      onlyInCanonical = 1,
      status = unexplained
    )
    assert(recFields(unequal)("distinctPairSetsEqual"))

  test("HA2 wire: new fields round trip; an inconsistent status is rejected on decode"):
    val r = reconciliation.copy(unexplainedRepeatedCandidates = 2, status = unexplained)
    val line = scholarchain.core.json.Wire.encode(r)
    val s = line.toOption.get
    assert(s.contains("\"distinctPairSetsEqual\":true"), s)
    assert(s.contains("\"unexplainedRepeatedCandidates\":2"), s)
    assert(s.contains("\"danglingCandidates\":0"), s)
    assert(s.contains("\"status\":\"UNEXPLAINED_DIFFERENCE\""), s)
    assertEquals(scholarchain.core.json.Wire.decode[PairReconciliation](s), Right(r))
    val forged = s.replace("\"UNEXPLAINED_DIFFERENCE\"", "\"RECONCILED\"")
    val decoded = scholarchain.core.json.Wire.decode[PairReconciliation](forged)
    assert(decoded.left.exists(_.exists(_.field == "status")), decoded.toString)
    // the new fields are required
    val withoutField = s.replace("\"danglingCandidates\":0,", "")
    assert(scholarchain.core.json.Wire.decode[PairReconciliation](withoutField).isLeft)

  test("integrity violations and stage counts"):
    assertEquals(IntegrityViolation.validate(violation), Vector.empty)
    assert(IntegrityViolation.validate(violation.copy(count = 0)).nonEmpty)
    assert(IntegrityViolation.validate(violation.copy(detail = "x" * 300)).nonEmpty)
    assertEquals(StageCount.validate(stageCount), Vector.empty)
    assert(StageCount.validate(stageCount.copy(counter = "works.excluded")).nonEmpty)
    assert(StageCount.validate(stageCount.copy(stage = "Spark Graph")).nonEmpty)
    assert(StageCount.validate(stageCount.copy(value = -1)).nonEmpty)

  // MALFORMED_REFERENCE: a malformed reference is not a dangling endpoint
  private val malformedRef = violation.copy(
    code = IntegrityViolationCode.MALFORMED_REFERENCE,
    subjectId = Some(ref(Fixtures.matchDecision.decisionId.value)),
    count = 2,
    detail = "sourceId and targetId fail the counterpart form check"
  )

  test("MALFORMED_REFERENCE is its own stable code, distinct from DANGLING_ENDPOINT"):
    assert(IntegrityViolationCode.values.contains(IntegrityViolationCode.MALFORMED_REFERENCE))
    assertNotEquals(
      IntegrityViolationCode.MALFORMED_REFERENCE,
      IntegrityViolationCode.DANGLING_ENDPOINT
    )
    assertEquals(IntegrityViolationCode.MALFORMED_REFERENCE.toString, "MALFORMED_REFERENCE")

  test("MALFORMED_REFERENCE violation: validation and wire round trip"):
    assertEquals(IntegrityViolation.validate(malformedRef), Vector.empty)
    val line = scholarchain.core.json.Wire.encode(malformedRef)
    assert(line.exists(_.contains("\"code\":\"MALFORMED_REFERENCE\"")), line.toString)
    assertEquals(
      line.flatMap(l => scholarchain.core.json.Wire.decode[IntegrityViolation](l)),
      Right(malformedRef)
    )
    // count must be >= 1 and the detail bounded, as for every code
    assert(fields(IntegrityViolation.validate(malformedRef.copy(count = 0)))("count"))
    assert(fields(IntegrityViolation.validate(malformedRef.copy(detail = "x" * 300)))("detail"))
    // an unknown code on the wire is still rejected
    val bad = line.toOption.get.replace("MALFORMED_REFERENCE", "MALFORMED_REF")
    assertEquals(
      scholarchain.core.json.Wire
        .decode[IntegrityViolation](bad)
        .left
        .map(_.map(_.code)),
      Left(Vector(FindingCode.UNKNOWN_ENUM_VALUE))
    )

  // HA2: community nonconvergence has its own stable code
  test("COMMUNITY_UNCONVERGED: stable wire name, validation and round trip"):
    assert(IntegrityViolationCode.values.contains(IntegrityViolationCode.COMMUNITY_UNCONVERGED))
    assertEquals(IntegrityViolationCode.COMMUNITY_UNCONVERGED.toString, "COMMUNITY_UNCONVERGED")
    assertNotEquals(
      IntegrityViolationCode.COMMUNITY_UNCONVERGED,
      IntegrityViolationCode.UNCONVERGED_OUTPUT
    )
    val r = LabelPropagation.run(
      Vector("x", "y"),
      Vector(("x", "y", 1.0)),
      LabelPropagationParameters(0.0, 3, 1)
    )
    val detail =
      LabelPropagation.nonconvergenceDetail(r.status, r.iterations, lpaParameters).get
    val v = violation.copy(
      code = IntegrityViolationCode.COMMUNITY_UNCONVERGED,
      windowKey = Some(key),
      subjectId = None,
      count = 1,
      detail = detail
    )
    assertEquals(IntegrityViolation.validate(v), Vector.empty)
    val line = scholarchain.core.json.Wire.encode(v)
    assert(line.exists(_.contains("\"code\":\"COMMUNITY_UNCONVERGED\"")), line.toString)
    assertEquals(
      line.flatMap(l => scholarchain.core.json.Wire.decode[IntegrityViolation](l)),
      Right(v)
    )
    val bad = line.toOption.get.replace("COMMUNITY_UNCONVERGED", "COMMUNITY_UNCONVERGE")
    assertEquals(
      scholarchain.core.json.Wire.decode[IntegrityViolation](bad).left.map(_.map(_.code)),
      Left(Vector(FindingCode.UNKNOWN_ENUM_VALUE))
    )

  // review r1 finding 3: decision links ------------------------------------------------------

  // B8 (HA1): roles are decided from the ACTUAL lookup result, never from an identifier prefix.
  import MentionDecisionLink.{CounterpartResolution, resolveCounterpart, roleFor}
  import CounterpartResolution.{Invalid, NotResolvableInCore, Resolved}

  private val sharedLookup: Map[String, ResearcherId] = Map(
    Fixtures.mentionId(1).value -> researcherA,
    Fixtures.mentionId(2).value -> researcherB,
    researcherA.value -> researcherA,
    researcherB.value -> researcherB
  )
  private def lookup(r: StableRef): Option[ResearcherId] = sharedLookup.get(r.value)
  private val unresolvedRole = DecisionLinkRole.ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE

  // guards: resolveCounterpart uses the lookup (Resolved / NotResolvableInCore) and rejects
  // malformed references as Invalid before any lookup
  test("counterpart classification uses the lookup; malformed references are Invalid"):
    assertEquals(resolveCounterpart(Fixtures.mentionId(1).value, lookup), Resolved(researcherA))
    assertEquals(resolveCounterpart(researcherB.value, lookup), Resolved(researcherB))
    assertEquals(resolveCounterpart("openalex:A5000000001", lookup), NotResolvableInCore)
    // a well-formed DBLP mention and a well-formed ResearcherId the lookup cannot map are not
    // resolvable: the prefix alone decides nothing
    assertEquals(resolveCounterpart(mention3.value, lookup), NotResolvableInCore)
    val unknownResearcher = ResearcherId.scholarChain("er-v1", mention3)
    assertEquals(resolveCounterpart(unknownResearcher.value, lookup), NotResolvableInCore)
    // the same openalex reference resolves once the lookup establishes it
    val withOpenAlex =
      (r: StableRef) => if r.value == "openalex:A5000000001" then Some(researcherA) else lookup(r)
    assertEquals(resolveCounterpart("openalex:A5000000001", withOpenAlex), Resolved(researcherA))
    for bad <- Vector("not a ref", "mention:dblp:conf/x/Y#0", "orcid:1234", "sc-researcher:v1:xyz")
    do assert(resolveCounterpart(bad, lookup).isInstanceOf[Invalid], bad)

  // guards: each roleFor branch (JOINED, other researcher, new role, CONFLICTING, not linked,
  // Invalid -> Left)
  test("role rule: positive and negative cases for every role"):
    // same researcher -> JOINED
    assertEquals(
      roleFor(MatchOutcome.ACCEPTED, researcherA, Resolved(researcherA)),
      Right(Some(DecisionLinkRole.JOINED))
    )
    // counterpart resolves to ANOTHER researcher -> not linked
    assertEquals(roleFor(MatchOutcome.ACCEPTED, researcherA, Resolved(researcherB)), Right(None))
    // unavailable source-reference mapping -> the new non-joining role
    assertEquals(
      roleFor(MatchOutcome.ACCEPTED, researcherA, NotResolvableInCore),
      Right(Some(unresolvedRole))
    )
    // conflict evidence -> CONFLICTING whatever the counterpart
    for c <- Vector(Resolved(researcherA), Resolved(researcherB), NotResolvableInCore) do
      assertEquals(
        roleFor(MatchOutcome.CONFLICT, researcherA, c),
        Right(Some(DecisionLinkRole.CONFLICTING))
      )
    // REJECTED / UNRESOLVED decisions -> never linked
    for
      d <- Vector(MatchOutcome.REJECTED, MatchOutcome.UNRESOLVED);
      c <- Vector(Resolved(researcherA), NotResolvableInCore)
    do assertEquals(roleFor(d, researcherA, c), Right(None))
    // a malformed counterpart is a failure, never "unresolved" evidence
    for d <- MatchOutcome.values do
      assertEquals(roleFor(d, researcherA, Invalid("bad")), Left("bad"))

  // guards: matchDecisionCount counts JOINED only (joinedCount) and the resolution record accepts it
  test("the new role and CONFLICTING are never counted in matchDecisionCount"):
    val unresolvedLink = decisionLink.copy(
      linkRole = unresolvedRole,
      counterpartId = ref("openalex:A5000000001")
    )
    val conflicting = decisionLink.copy(
      decision = MatchOutcome.CONFLICT,
      linkRole = DecisionLinkRole.CONFLICTING,
      counterpartId = ref(researcherB.value)
    )
    val links = Vector(decisionLink, unresolvedLink, unresolvedLink, conflicting)
    assertEquals(MentionDecisionLink.joinedCount(links), 1L)
    assertEquals(MentionDecisionLink.joinedCount(Vector(unresolvedLink, conflicting)), 0L)
    // the new role changes neither membership nor identity status of the resolution
    val r = MentionResolution.resolve(
      Fixtures.mentionId(1),
      Vector(owner),
      MentionDecisionLink.joinedCount(links),
      "er-v1",
      sparkProvenance
    )
    assertEquals(r, resolution)
    assertEquals(r.identityStatus, Some(MatchOutcome.CONFLICT))

  // guards: validate's role/decision rule for the new role, the JOINED-equality rule, and the
  // counterpart form check (MALFORMED_STABLE_ID on counterpartId)
  test("new-role validation: ACCEPTED only, not the researcher itself, well-formed counterpart"):
    val unresolvedLink = decisionLink.copy(
      linkRole = unresolvedRole,
      counterpartId = ref("openalex:A5000000001")
    )
    assertEquals(MentionDecisionLink.validate(unresolvedLink), Vector.empty)
    // a well-formed DBLP mention counterpart is allowed (lookup could not map it)
    assertEquals(
      MentionDecisionLink.validate(unresolvedLink.copy(counterpartId = mention3Ref)),
      Vector.empty
    )
    val notAccepted = unresolvedLink.copy(decision = MatchOutcome.CONFLICT)
    assertEquals(
      MentionDecisionLink.validate(notAccepted).map(f => (f.code, f.field, f.detail)),
      Vector(
        (
          FindingCode.INVARIANT_VIOLATED,
          "linkRole",
          "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE links ACCEPTED decisions only"
        )
      )
    )
    val itself = unresolvedLink.copy(counterpartId = researcherRef)
    assertEquals(
      MentionDecisionLink.validate(itself).map(f => (f.code, f.field, f.detail)),
      Vector(
        (
          FindingCode.INVARIANT_VIOLATED,
          "counterpartId",
          "a counterpart equal to researcherId is resolved: the link is JOINED"
        )
      )
    )
    for bad <- Vector("mention:dblp:conf/x/Y#0", "orcid:1234") do
      val malformed = unresolvedLink.copy(counterpartId = ref(bad))
      val findings = MentionDecisionLink.validate(malformed)
      assertEquals(
        findings.map(f => (f.code, f.field)),
        Vector((FindingCode.MALFORMED_STABLE_ID, "counterpartId")),
        bad
      )

  test("a malformed counterpart is rejected on the wire"):
    val obj = ujson.read(Fixtures.golden("mention-decision-link-v1")).obj
    obj("counterpartId") = ujson.Str("mention:dblp:conf/x/Y#0")
    assertEquals(
      scholarchain.core.json.Wire
        .decode[MentionDecisionLink](ujson.write(obj))
        .left
        .map(_.map(_.code)),
      Left(Vector(FindingCode.MALFORMED_STABLE_ID))
    )
    obj("counterpartId") = ujson.Str("not a ref")
    assertEquals(
      scholarchain.core.json.Wire
        .decode[MentionDecisionLink](ujson.write(obj))
        .left
        .map(_.map(_.code)),
      Left(Vector(FindingCode.MALFORMED_STABLE_ID))
    )

  test("decision link validation: role matches the decision; JOINED counterpart is consistent"):
    assertEquals(MentionDecisionLink.validate(decisionLink), Vector.empty)
    val f = (l: MentionDecisionLink) => fields(MentionDecisionLink.validate(l))
    assert(f(decisionLink.copy(decision = MatchOutcome.CONFLICT))("linkRole"))
    val conflicting = decisionLink.copy(
      decision = MatchOutcome.CONFLICT,
      linkRole = DecisionLinkRole.CONFLICTING,
      counterpartId = researcherRefB
    )
    assertEquals(MentionDecisionLink.validate(conflicting), Vector.empty)
    assert(f(conflicting.copy(decision = MatchOutcome.ACCEPTED))("linkRole"))
    assert(f(decisionLink.copy(counterpartId = researcherRefB))("counterpartId"))
    assert(f(decisionLink.copy(counterpartId = ref(Fixtures.mentionId(1).value)))("counterpartId"))
    // a mention counterpart cannot be checked locally; the producing stage resolves it
    assertEquals(
      MentionDecisionLink.validate(decisionLink.copy(counterpartId = mention3Ref)),
      Vector.empty
    )

  private def researcherRefB: StableRef = ref(researcherB.value)

  // HA2 minor 3: accepted links whose counterpart is an unresolved DBLP mention are counted
  // separately, without changing role, membership or the JOINED count
  test("HA2 minor 3: separate counter rule for unresolved DBLP mention counterparts"):
    import MentionDecisionLink.isAcceptedCounterpartUnresolvedMention as counted
    assertEquals(
      MentionDecisionLink.AcceptedCounterpartUnresolvedMentionCounter,
      "acceptedLinksCounterpartUnresolvedMention"
    )
    val counter = stageCount.copy(
      counter = MentionDecisionLink.AcceptedCounterpartUnresolvedMentionCounter,
      value = 1
    )
    assertEquals(StageCount.validate(counter), Vector.empty)
    val mentionLink = decisionLink.copy(linkRole = unresolvedRole, counterpartId = mention3Ref)
    val openAlexLink =
      decisionLink.copy(linkRole = unresolvedRole, counterpartId = ref("openalex:A5000000001"))
    val conflictingMention = decisionLink.copy(
      decision = MatchOutcome.CONFLICT,
      linkRole = DecisionLinkRole.CONFLICTING,
      counterpartId = mention3Ref
    )
    assert(counted(mentionLink))
    assert(!counted(openAlexLink))
    assert(!counted(conflictingMention))
    assert(!counted(decisionLink))
    // the counted link keeps its role and is never JOINED
    assertEquals(mentionLink.linkRole, unresolvedRole)
    assertEquals(MentionDecisionLink.validate(mentionLink), Vector.empty)
    assertEquals(MentionDecisionLink.joinedCount(Vector(decisionLink, mentionLink)), 1L)

  test("UNRESOLVED mentions and AUTHORED edges carry no JOINED decision count"):
    val unresolved = MentionResolution.resolve(mention3, Vector.empty, 0, "er-v1", sparkProvenance)
    assert(
      fields(MentionResolution.validate(unresolved.copy(matchDecisionCount = 1)))(
        "matchDecisionCount"
      )
    )
    assert(
      fields(AuthoredEdge.validate(authoredUnresolved.copy(matchDecisionCount = 1)))(
        "matchDecisionCount"
      )
    )
