package scholarchain.entityresolutiontests

import scholarchain.core.blocking.{CandidateEntityKind, CandidateFeatures}
import scholarchain.core.enums.{MatchOutcome, SourceType}
import scholarchain.core.id.{CodePointOrder, MatchDecisionId}
import scholarchain.core.json.Wire
import scholarchain.core.model.{ExactGroupStatus, MatchDecision}
import scholarchain.entityresolution.eval.ErRun
import scholarchain.entityresolution.resolve.{AdjudicatorReply, Decided, ExtraIdentifier}
import scholarchain.entityresolution.resolve.{ExtraScheme, MatchPath, PolicyConstants, Resolver}
import scholarchain.entityresolution.resolve.{RunContext, Scorer}
import scholarchain.entityresolutiontests.ErKit.*

// Requirement 7: every MatchDecision validates under the core codec and records its features,
// confidence, rules / path, policy version and provenance (run ID, input runs, candidate pair).
class DecisionContractSuite extends munit.FunSuite:
  private val R = CandidateEntityKind.RESEARCHER
  private val W = CandidateEntityKind.WORK

  // Closed reason-code vocabulary of SPEC.md section 8 (with the Semantic Scholar codes listed
  // there since ER-3, D2), plus the section 17 additions.
  private val vocabulary: Set[String] = Set(
    "ORCID_MATCH",
    "DBLP_PID_MATCH",
    "DOI_MATCH",
    "ARXIV_MATCH",
    "OPENALEX_WORK_MATCH",
    "SEMANTIC_SCHOLAR_PAPER_MATCH",
    "SEMANTIC_SCHOLAR_CORPUS_MATCH",
    "HANDLE_MATCH",
    "ORCID_CONFLICT",
    "DBLP_PID_CONFLICT",
    "DOI_CONFLICT",
    "ARXIV_CONFLICT",
    "OPENALEX_WORK_CONFLICT",
    "SEMANTIC_SCHOLAR_PAPER_CONFLICT",
    "SEMANTIC_SCHOLAR_CORPUS_CONFLICT",
    "ID_GROUP_CONFLICT",
    "ID_GROUP_DUPLICATE",
    "ID_NAME_INCOMPATIBLE",
    "ID_TITLE_INCOMPATIBLE",
    "ID_POSITION_MISMATCH",
    "ID_GROUP_INTERNAL_CONFLICT",
    "DET_SAME_WORK_POSITION",
    "DET_TITLE_YEAR_AUTHORS",
    "SCORE_ACCEPT",
    "SCORE_REJECT",
    "BAND_UNRESOLVED",
    "LLM_ACCEPT",
    "LLM_ACCEPT_LOW_CONFIDENCE",
    "LLM_REJECT",
    "LLM_ABSTAINED",
    "LLM_INVALID_OUTPUT",
    "LLM_INVENTED_IDENTIFIER",
    "LLM_UNAVAILABLE",
    "LLM_TIMEOUT",
    "LLM_CONFLICTING_EVIDENCE",
    "LLM_BUDGET",
    "CLUSTER_CONSTRAINT",
    "MULTI_ANCHOR",
    "DBLP_DUPLICATE_CANDIDATE"
  )

  private def outside(r: String): String = s"$r is outside the closed vocabulary"

  private def t(i: Int) = s"Decision Contract Paper $i"
  private def one(name: String, ids: Ids = noIds): Vector[Author] = Vector(name -> ids)
  private def doi(s: String): Option[String] = Some(s"10.5555/$s")

  private val una = one("Una Exacta", Vector(orc -> orcidA))
  private val yanB = one("Yan Conflicted", Vector(orc -> orcidB))
  private val yanE = one("Yan Conflicted", Vector(orc -> orcidE))
  private val vic = "Vic Position" -> Vector(orc -> orcidD)
  private val wes = "Wes Other" -> noIds

  private val data = Data(
    Vector(
      dblpWork("conf/et/Dc1", t(1), doi("dc1"), una),
      dblpWork("conf/et/Dc2", t(2), doi("dc2"), Vector(vic, wes)),
      dblpWork("conf/et/Dc3", t(3), doi("dc3"), one("Xia Determined")),
      dblpWork("conf/et/Dc4", t(4), doi("dc4"), yanB),
      dblpWork("conf/et/Dc5", t(5), doi("dc5"), one("Zoe Bandwidth")),
      dblpWork("conf/et/Dc6", t(6), doi("dc6"), one("Ann Smithson")),
      // two DBLP records with one DOI: a DUPLICATE DOI group (same-work bonus withheld)
      dblpWork("conf/et/Dc7", t(7), doi("dc7"), one("Hal Duplicated")),
      dblpWork("conf/et/Dc8", t(8), doi("dc7"), one("Ivo Duplicated"))
    ),
    sourceWorks = Vector(
      oaWork("W8600000001", t(1), doi("dc9"), una),
      oaWork("W8600000002", t(2), doi("dc2"), Vector(wes, vic)),
      crossrefWork("10.5555/dc3", t(3), Vector("Xia" -> "Determined")),
      oaWork("W8600000004", t(4), doi("dc4"), yanE),
      oaWork("W8600000005", "A Different Band Paper", doi("dc95"), one("Zoe Bandwidth")),
      oaWork("W8600000006", "A Different Reject Paper", doi("dc96"), one("Bob Smithson")),
      oaWork("W8600000008", t(7), doi("dc7"), one("Hal Duplicated"))
    ),
    candidatePairs = Vector(
      mention("conf/et/Dc3") -> "source-author:crossref:10.5555/dc3#1",
      mention("conf/et/Dc4") -> oaAuthor("W8600000004"),
      mention("conf/et/Dc5") -> oaAuthor("W8600000005"),
      mention("conf/et/Dc6") -> oaAuthor("W8600000006"),
      mention("conf/et/Dc7") -> oaAuthor("W8600000008"),
      "dblp:conf/et/Dc5" -> "openalex:W8600000005"
    )
  )

  private def acceptAll(model: String) =
    ScriptedAdjudicator(
      model,
      in =>
        AdjudicatorReply.Output(
          s"""{"schemaVersion":"er-adjudicate-output-v1","pairId":"${in.pairId}",""" +
            """"decision":"accept","confidence":0.95,"citedFields":["sideA.displayNames"],""" +
            """"reasonCodes":["NAME_VARIANT"],"identifiers":[]}"""
        )
    )

  private lazy val rCtx: RunContext = ctx(R, adjudicator = acceptAll("et-double-accept"))
  private lazy val wCtx: RunContext = ctx(W)
  private lazy val decided: Vector[(RunContext, Decided)] =
    decide(data, rCtx).map(rCtx -> _) ++ decide(data, wCtx).map(wCtx -> _)

  private def recomputed(d: Decided): Map[String, Double] =
    val (a, b) = (d.pair.a, d.pair.b)
    if a.researcher.isEmpty then CandidateFeatures.work(a.work.get, b.work.get)
    else CandidateFeatures.researcher(a.researcher.get, b.researcher.get, 50)

  // The er-score-v1 score, recomputed independently: the same-work bonus is withheld when side A's
  // verified DOI group is DUPLICATE (SPEC 19.1, p0 revision 2).
  private lazy val groups = verified(data).groups
  private def doiDuplicate(d: Decided): Boolean =
    d.pair.a.researcher
      .flatMap(_.workDoi)
      .flatMap(x => groups.get(s"id-doi:$x"))
      .exists(_.status == ExactGroupStatus.DUPLICATE)
  private def scoreOf(d: Decided) = Scorer.score(d.pair.kind, d.decision.features, doiDuplicate(d))

  test("precondition: the scenario covers every outcome and every path") {
    val ds = decided.map(_._2)
    assertEquals(ds.map(_.decision.decision).toSet, MatchOutcome.values.toSet)
    assertEquals(ds.map(_.path).toSet, MatchPath.values.toSet)
    val u = byRefs(ds, mention("conf/et/Dc1"), oaAuthor("W8600000001"))
    assertEquals(u.decision.reasonCodes, Vector("ORCID_MATCH"))
    val v = byRefs(ds, mention("conf/et/Dc2"), oaAuthor("W8600000002", 2))
    assert(v.decision.reasonCodes.contains("ID_POSITION_MISMATCH"), v.decision.reasonCodes)
    val h = byRefs(ds, mention("conf/et/Dc7"), oaAuthor("W8600000008"))
    assert(doiDuplicate(h), "precondition: a DUPLICATE DOI group scenario")
    val rules = h.decision.rulesFired
    assert(rules.exists(_.endsWith(":doi-group-duplicate")), rules)
    assertNotEquals(h.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC)
  }

  test("every decision round-trips through the core codec and its ID formula") {
    decided.foreach { (c, d) =>
      val m = d.decision
      val line = Wire.encode(m)
      assert(line.isRight, s"${d.pair.pairId.value}: $line")
      assertEquals(Wire.decode[MatchDecision](right(line)), Right(m))
      val id = MatchDecisionId.of(m.sourceId, m.targetId, m.policyVersion, c.runId)
      assertEquals(m.decisionId, id)
      assert(CodePointOrder.compare(m.sourceId.value, m.targetId.value) < 0, m)
      assertEquals((m.sourceId, m.targetId), (d.pair.a.ref, d.pair.b.ref))
    }
  }

  test("every decision records exactly the features-v1 map and its confidence") {
    decided.foreach { (_, d) =>
      val m = d.decision
      assertEquals(m.features, recomputed(d), d.pair.pairId.value)
      val score = scoreOf(d)
      val exactAccept = d.path == MatchPath.EXACT_ID && m.decision == MatchOutcome.ACCEPTED
      val expected =
        if exactAccept then PolicyConstants.ExactIdConfidence
        else if d.path == MatchPath.DETERMINISTIC_BIBLIOGRAPHIC then
          PolicyConstants.DeterministicConfidence
        else score.confidence
      assertEquals(m.confidence, expected, s"${d.path} ${m.decision}")
    }
  }

  test("every decision records its path, versions, score and every fired score rule") {
    decided.foreach { (c, d) =>
      val m = d.decision
      val score = scoreOf(d)
      val header = Vector(
        s"path:${d.path}",
        s"entity:${d.pair.kind}",
        "features:features-v1",
        "score:er-score-v1",
        s"thresholds:${c.policy.policyVersion}"
      )
      assertEquals(m.rulesFired.take(5), header)
      assert(m.rulesFired.contains(s"score=${Resolver.fmt6(score.raw)}"), m.rulesFired)
      assert(m.rulesFired.contains(s"scoreConfidence=${Resolver.fmt6(score.confidence)}"), m)
      assert(m.rulesFired.contains(s"candidate:${d.pair.pairId.value}"), m.rulesFired)
      score.contributions.foreach(x => assert(m.rulesFired.contains(x.rule), s"${x.rule}: $m"))
      assert(m.reasonCodes.nonEmpty, m)
      assertEquals(m.reasonCodes, m.reasonCodes.sorted(using CodePointOrder.ordering))
      m.reasonCodes.foreach(r => assert(vocabulary(r), outside(r)))
      assertEquals(m.modelOrPromptVersion.nonEmpty, d.path == MatchPath.LLM_ADJUDICATED, m)
      assertEquals(ErRun.parse(m).map(_.path), Right(d.path))
    }
  }

  test("every decision records its policy version and complete provenance") {
    val parents = Vector(sourceRunId, blockingRunId).sortBy(_.value)(using CodePointOrder.ordering)
    decided.foreach { (c, d) =>
      val m = d.decision
      val p = m.provenance
      assertEquals(m.policyVersion, c.policy.policyVersion)
      assertEquals(p.policyVersion, Some(c.policy.policyVersion))
      assertEquals(p.sourceType, SourceType.SCHOLARCHAIN)
      assertEquals(p.step, "entity-resolution.decide")
      assertEquals(p.supportRef, Some(d.pair.pairId.value))
      assertEquals(p.inputRunIds, parents)
      assertEquals((m.runId, p.runId), (c.runId, c.runId))
      assertEquals(m.decidedAt, createdAt)
    }
  }

  test("Semantic Scholar match reason codes are in the closed vocabulary") {
    val hex = "0123456789abcdef0123456789abcdef01234567"
    val title = "Semantic Scholar Only Paper"
    val (dw, ow) = ("dblp:conf/et/Ss1", "openalex:W8600000007")
    val s2 = Data(
      Vector(dblpWork("conf/et/Ss1", title, None, one("Ivo Example"))),
      sourceWorks = Vector(oaWork("W8600000007", title, None, one("Ivo Example"))),
      candidatePairs = Vector(dw -> ow)
    )
    val extras =
      Vector(dw, ow).map(r => ExtraIdentifier(ref(r), ExtraScheme.SEMANTIC_SCHOLAR_PAPER, hex, "t"))
    val d = byRefs(decide(s2, ctx(W, extras = extras)), dw, ow)
    assertEquals(d.path, MatchPath.EXACT_ID, "precondition: an exact Semantic Scholar match")
    assertEquals(d.decision.reasonCodes, Vector("SEMANTIC_SCHOLAR_PAPER_MATCH"))
    d.decision.reasonCodes.foreach(r => assert(vocabulary(r), outside(r)))
  }

  // ER-3 D3: adjudicator model versions are capped at 40 characters, so
  // `er-adjudicate-prompt-v1:<model>` always fits the 64-character core label; a longer model
  // version is LLM_UNAVAILABLE and the adjudicator is never called.
  // The scenario has exactly two LLM-band pairs (p0r2 researcher band [0.50, 0.95)), both with
  // identical names (+4.5) and no coauthor evidence, so s = 2.5 and c = 0.924142:
  //   - Zoe Bandwidth (Dc5): different DOIs, so the same-work rule is neutral;
  //   - Hal Duplicated (Dc7): same DOI and position, but the DOI group is DUPLICATE, so the
  //     deterministic rule is refused and the same-work bonus is withheld.
  private val bandRefs = Vector(
    mention("conf/et/Dc5") -> oaAuthor("W8600000005"),
    mention("conf/et/Dc7") -> oaAuthor("W8600000008")
  )

  private def bandPairs(model: String): (Vector[Decided], ScriptedAdjudicator) =
    val adj = acceptAll(model)
    val ds = decide(data, ctx(R, adjudicator = adj))
    ds.foreach(d => assert(Wire.encode(d.decision).isRight, s"$model: ${d.decision}"))
    (bandRefs.map((x, y) => byRefs(ds, x, y)), adj)

  test("a 40-character model label is the longest accepted, and its decision passes the codec") {
    val (band, adj) = bandPairs("a" * 40)
    band.foreach { d =>
      assertEquals(d.path, MatchPath.LLM_ADJUDICATED)
      assertEquals(d.decision.decision, MatchOutcome.ACCEPTED)
      assertEquals(d.decision.modelOrPromptVersion, Some("er-adjudicate-prompt-v1:" + "a" * 40))
    }
    // exactly one call per band pair, and no call for any other pair
    assertEquals(adj.seen.map(_.pairId).sorted.toVector, band.map(_.pair.pairId.value).sorted)
  }

  test("a 41-character model label is LLM_UNAVAILABLE, never called; every decision is valid") {
    val (band, adj) = bandPairs("a" * 41)
    band.foreach { d =>
      assertEquals(d.path, MatchPath.PROBABILISTIC)
      assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED)
      assertEquals(d.decision.reasonCodes, Vector("LLM_UNAVAILABLE"))
      assertEquals(d.decision.modelOrPromptVersion, None)
    }
    assert(adj.seen.isEmpty, "an over-long model label was called")
  }
