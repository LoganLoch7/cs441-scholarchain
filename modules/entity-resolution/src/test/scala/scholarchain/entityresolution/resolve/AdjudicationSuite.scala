package scholarchain.entityresolution.resolve

import scholarchain.core.blocking.CandidateEntityKind.RESEARCHER
import scholarchain.core.enums.MatchOutcome
import scholarchain.core.id.CodePointOrder

/** Deterministic offline test doubles (tests only). No client, network or credential. Each model
  * version says it is a test double.
  */
final class FixedAdjudicator(
    val modelVersion: String,
    reply: AdjudicationInput => AdjudicatorReply
) extends Adjudicator:
  var calls = 0
  def adjudicate(prompt: String, input: AdjudicationInput): AdjudicatorReply =
    calls += 1
    reply(input)

object Doubles:
  def output(text: AdjudicationInput => String): FixedAdjudicator =
    FixedAdjudicator("test-double-fixed-v1", i => AdjudicatorReply.Output(text(i)))

  def valid(
      i: AdjudicationInput,
      decision: String = "accept",
      confidence: String = "0.9",
      cited: String = "[\"sideA.displayNames\"]",
      codes: String = "[\"NAME_VARIANT\"]",
      ids: String = "[]"
  ): String =
    s"""{"schemaVersion":"er-adjudicate-output-v1","pairId":"${i.pairId}","decision":"$decision",""" +
      s""""confidence":$confidence,"citedFields":$cited,"reasonCodes":$codes,"identifiers":$ids}"""

class AdjudicationSuite extends munit.FunSuite:
  // every probabilistic pair falls in the LLM band under this policy
  private val bandAll = ErFixtures.researcherPolicy.copy(
    policyVersion = "er-resolution-v1.t1.researcher",
    thresholdSet = "t1",
    accept = 1.0,
    reject = 0.0,
    llmMin = 0.0,
    llmMax = 1.0
  )

  /** Two DBLP mentions on different works without identifiers: a PROBABILISTIC pair. */
  private val data = ErFixtures.Data(
    Vector(
      ErFixtures.work(
        "conf/fix/P1",
        "Streaming Graph Sketches.",
        Some("10.1000/p1"),
        Vector("Ada Example" -> Vector.empty, "Bob Sample" -> Vector.empty)
      ),
      ErFixtures.work(
        "conf/fix/P2",
        "Sketching Dynamic Graphs.",
        Some("10.1000/p2"),
        Vector("Ada Example" -> Vector.empty, "Bob Sample" -> Vector.empty)
      )
    ),
    candidatePairs = Vector("mention:dblp:conf/fix/P1#1" -> "mention:dblp:conf/fix/P2#1")
  )
  private val pairRefs = ("mention:dblp:conf/fix/P1#1", "mention:dblp:conf/fix/P2#1")
  private lazy val v = ErFixtures.verified(data)
  private def run(a: Adjudicator, max: Int = 200, cache: LlmCache = LlmCache()): Decided =
    val ds = Resolver.decide(
      v,
      ErFixtures.ctx(RESEARCHER, Some(bandAll), a, llmMaxPairs = max, cache = cache)
    )
    ErFixtures.byRefs(ds, pairRefs._1, pairRefs._2)

  private lazy val input: AdjudicationInput =
    val p = Resolver.pairs(v, RESEARCHER).head
    val f = p.candidate.get.value.features
    Resolver.adjudicationInput(
      v,
      ErFixtures.ctx(RESEARCHER, Some(bandAll)),
      p,
      f,
      IdComparison.of(RESEARCHER, SideIds.of(p.a, Vector.empty), SideIds.of(p.b, Vector.empty))
    )

  private def code(raw: String): String = Adjudication.validate(input, raw).code
  private def outcome(raw: String): MatchOutcome = Adjudication.validate(input, raw).outcome

  test("a valid accept at or above the minimum confidence is ACCEPTED on the LLM path") {
    val a = Doubles.output(Doubles.valid(_))
    val d = run(a)
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED)
    assertEquals(d.path, MatchPath.LLM_ADJUDICATED)
    assertEquals(d.decision.reasonCodes, Vector("LLM_ACCEPT"))
    assertEquals(
      d.decision.modelOrPromptVersion,
      Some("er-adjudicate-prompt-v1:test-double-fixed-v1")
    )
    assert(d.decision.rulesFired.contains("llm.model:test-double-fixed-v1"))
    assertEquals(outcome(Doubles.valid(input, confidence = "0.8")), MatchOutcome.ACCEPTED)
  }

  test("reject, abstain and a low-confidence accept never become ACCEPTED") {
    assertEquals(outcome(Doubles.valid(input, decision = "reject")), MatchOutcome.REJECTED)
    assertEquals(code(Doubles.valid(input, decision = "abstain")), "LLM_ABSTAINED")
    assertEquals(outcome(Doubles.valid(input, decision = "abstain")), MatchOutcome.UNRESOLVED)
    assertEquals(outcome(Doubles.valid(input, confidence = "0.799999")), MatchOutcome.UNRESOLVED)
  }

  test("every invalid output form is UNRESOLVED with LLM_INVALID_OUTPUT") {
    val ok = Doubles.valid(input)
    val bad = Vector(
      "not json",
      "[1,2]",
      "\"accept\"",
      ok.replace("}", ",\"extra\":1}"),
      ok.replace(",\"identifiers\":[]", ""),
      ok.replace("\"decision\":\"accept\"", "\"decision\":\"accept\",\"decision\":\"reject\""),
      ok.replace("er-adjudicate-output-v1", "er-adjudicate-output-v2"),
      ok.replace(input.pairId, "cand:v1:" + "0" * 64),
      Doubles.valid(input, decision = "maybe"),
      ok.replace("\"decision\":\"accept\"", "\"decision\":1"),
      Doubles.valid(input, confidence = "1.5"),
      Doubles.valid(input, confidence = "-0.1"),
      Doubles.valid(input, confidence = "\"0.9\""),
      Doubles.valid(input, confidence = "true"),
      Doubles.valid(input, cited = "\"sideA.displayNames\""),
      Doubles.valid(input, cited = "[1]"),
      Doubles.valid(input, cited = "[\"sideA.noSuchField\"]"),
      Doubles.valid(input, cited = "[\"sideA.orcids\"]"), // present but empty
      Doubles.valid(input, cited = "[\"features.no.such\"]"),
      Doubles.valid(input, codes = "[\"I_THINK_SO\"]"),
      Doubles.valid(input, ids = "[3]")
    )
    bad.foreach { raw =>
      val r = Adjudication.validate(input, raw)
      assertEquals(r.outcome, MatchOutcome.UNRESOLVED, raw)
      assertEquals(r.code, "LLM_INVALID_OUTPUT", raw)
    }
  }

  test("an identifier not in the candidate's evidence is LLM_INVENTED_IDENTIFIER") {
    val r =
      Adjudication.validate(input, Doubles.valid(input, ids = "[\"ORCID:0000-0002-1825-0097\"]"))
    assertEquals(r.code, "LLM_INVENTED_IDENTIFIER")
    assertEquals(r.outcome, MatchOutcome.UNRESOLVED)
    assert(input.identifiers.isEmpty, "these mentions carry no identifier at all")
  }

  test("an identifier from the input may be cited") {
    val withIds = input.copy(identifiers = Vector("DOI:10.1000/p1", "10.1000/p1"))
    val r = Adjudication.validate(withIds, Doubles.valid(withIds, ids = "[\"DOI:10.1000/p1\"]"))
    assertEquals(r.outcome, MatchOutcome.ACCEPTED)
  }

  test(
    "an accept contradicting an authoritative-ID conflict is rejected; such pairs are never sent"
  ) {
    val conflicted = input.copy(authoritativeConflicts = Vector("ORCID"))
    assertEquals(
      Adjudication.validate(conflicted, Doubles.valid(conflicted)).code,
      "LLM_CONFLICTING_EVIDENCE"
    )
    val a = Doubles.output(Doubles.valid(_))
    val r = Adjudication.run(a, LlmCache(), conflicted)
    assertEquals(r.outcome, MatchOutcome.UNRESOLVED)
    assertEquals(a.calls, 0)
  }

  test("unavailable, timeout and a throwing adjudicator are UNRESOLVED on the PROBABILISTIC path") {
    val replies = Vector(
      FixedAdjudicator(
        "test-double-unavailable-v1",
        _ => AdjudicatorReply.Unavailable("down")
      ) -> "LLM_UNAVAILABLE",
      FixedAdjudicator("test-double-timeout-v1", _ => AdjudicatorReply.Timeout) -> "LLM_TIMEOUT",
      FixedAdjudicator(
        "test-double-throws-v1",
        _ => throw IllegalStateException("boom")
      ) -> "LLM_UNAVAILABLE"
    )
    replies.foreach { (a, c) =>
      val cache = LlmCache()
      val d = run(a, cache = cache)
      assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED)
      assertEquals(d.decision.reasonCodes, Vector(c))
      assertEquals(d.path, MatchPath.PROBABILISTIC)
      assertEquals(d.decision.modelOrPromptVersion, None)
      assertEquals(cache.all, Vector.empty, "failures are not cached")
    }
    val real = run(Adjudicator.Unavailable)
    assertEquals(real.decision.reasonCodes, Vector("LLM_UNAVAILABLE"))
  }

  test("the per-run budget: excess band pairs are UNRESOLVED (LLM_BUDGET) and never sent") {
    val a = Doubles.output(Doubles.valid(_))
    val d = run(a, max = 0)
    assertEquals(d.decision.reasonCodes, Vector("LLM_BUDGET"))
    assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED)
    assertEquals(a.calls, 0)
  }

  test("pairs outside the band are never sent") {
    val a = Doubles.output(Doubles.valid(_))
    val rejectAll = // every probabilistic pair is in the reject band
      bandAll.copy(reject = 0.999999, llmMin = 1.0, llmMax = 1.0, accept = 1.0)
    val ds = Resolver.decide(v, ErFixtures.ctx(RESEARCHER, Some(rejectAll), a))
    assert(ds.forall(_.path != MatchPath.LLM_ADJUDICATED))
    assert(ds.forall(_.decision.decision == MatchOutcome.REJECTED), ds.map(_.decision.decision))
    assertEquals(a.calls, 0)
  }

  test("p0r3 common-name cap: an accept-band pair without independent evidence is LLM-eligible") {
    // the two mentions share the identical name and one coauthor, nothing else
    val a = Doubles.output(Doubles.valid(_))
    val acceptAll = bandAll.copy(llmMin = 0.0, llmMax = 0.0, accept = 0.0)
    val d = ErFixtures.byRefs(
      Resolver.decide(v, ErFixtures.ctx(RESEARCHER, Some(acceptAll), a)),
      pairRefs._1,
      pairRefs._2
    )
    assertEquals(a.calls, 1, "the capped pair is sent to the adjudicator")
    assertEquals(d.path, MatchPath.LLM_ADJUDICATED, "an LLM accept is a weak (C4) link")
    assert(d.decision.reasonCodes.contains("NO_INDEPENDENT_EVIDENCE"), d.decision.reasonCodes)
    assert(d.decision.rulesFired.contains("cap.researcher.no-independent-evidence"))
    // without an adjudicator the capped pair stays UNRESOLVED, never ACCEPTED
    val u = ErFixtures.byRefs(
      Resolver.decide(v, ErFixtures.ctx(RESEARCHER, Some(acceptAll))),
      pairRefs._1,
      pairRefs._2
    )
    assertEquals(u.decision.decision, MatchOutcome.UNRESOLVED)
    assertEquals(u.decision.reasonCodes, Vector("LLM_UNAVAILABLE", "NO_INDEPENDENT_EVIDENCE"))
  }

  test("a cache hit replays without calling the adjudicator") {
    val cache = LlmCache()
    val a = Doubles.output(Doubles.valid(_))
    val d1 = run(a, cache = cache)
    val d2 = run(a, cache = cache)
    assertEquals(a.calls, 1)
    assertEquals(d1.decision.decision, d2.decision.decision)
    assertEquals(cache.all.size, 1)
    assertEquals(cache.all.head.validation, "LLM_ACCEPT")
  }

  test("the cache key depends on each of input, prompt version, model version and policy version") {
    val d = Adjudication.inputDigest(input)
    val k = Adjudication.cacheKey(d, "p", "m", "v")
    val variants = Vector(
      Adjudication
        .cacheKey(Adjudication.inputDigest(input.copy(band = "[0.1,0.2)")), "p", "m", "v"),
      Adjudication.cacheKey(d, "p2", "m", "v"),
      Adjudication.cacheKey(d, "p", "m2", "v"),
      Adjudication.cacheKey(d, "p", "m", "v2")
    )
    variants.foreach(x => assertNotEquals(x, k))
    assertEquals(Adjudication.cacheKey(d, "p", "m", "v"), k)
    // a different model version is a cache miss
    val cache = LlmCache()
    val a = Doubles.output(Doubles.valid(_))
    val b = FixedAdjudicator("test-double-fixed-v2", i => AdjudicatorReply.Output(Doubles.valid(i)))
    run(a, cache = cache)
    run(b, cache = cache)
    assertEquals((a.calls, b.calls), (1, 1))
    assertEquals(
      cache.all.map(_.modelVersion).sorted(using CodePointOrder.ordering),
      Vector("test-double-fixed-v1", "test-double-fixed-v2")
    )
  }

  test("the adjudicator receives copies: source records and signatures are unchanged") {
    val before = (v.in.works.map(_.value), v.sigs)
    var seen: Option[AdjudicationInput] = None
    val a = FixedAdjudicator(
      "test-double-observer-v1",
      i => { seen = Some(i); AdjudicatorReply.Output(Doubles.valid(i)) }
    )
    val d = run(a)
    assertEquals((v.in.works.map(_.value), v.sigs), before)
    assertEquals(seen.map(_.features), Some(d.features))
    assertEquals(seen.map(_.pairId), Some(d.pair.pairId.value))
  }

  // ------------------------------------------------------------------ F6 / F7 (ER-3)

  test("F6: an invalid output is never cached; it is kept only as an uncached failure record") {
    val cache = LlmCache()
    val a = Doubles.output(_ => "not json")
    val d1 = run(a, cache = cache)
    val d2 = run(a, cache = cache)
    assertEquals(a.calls, 2, "a failure is asked again, never replayed")
    assertEquals((d1.decision.decision, d2.decision.decision), (UNR, UNR))
    assertEquals(cache.all, Vector.empty)
    assertEquals(cache.failures.size, 2)
    assert(cache.failures.forall(e => !e.cached && e.validation == "LLM_INVALID_OUTPUT"))
    assertEquals(cache.records, cache.failures)
    // an invented identifier is a failure too
    val inv = LlmCache()
    run(Doubles.output(i => Doubles.valid(i, ids = "[\"ORCID:0000-0000-0000-0000\"]")), cache = inv)
    assertEquals(inv.all, Vector.empty)
    assertEquals(inv.failures.map(_.validation), Vector("LLM_INVENTED_IDENTIFIER"))
  }

  test("F6: a cache hit is re-validated; a tampered or foreign entry is evicted and re-asked") {
    val cache = LlmCache()
    val a = Doubles.output(Doubles.valid(_, decision = "reject"))
    run(a, cache = cache)
    val stored = cache.all.head
    assertEquals(stored.outcome, MatchOutcome.REJECTED)
    // tamper: the stored mapping says ACCEPTED, the raw output says reject
    val tampered =
      LlmCache(Vector(stored.copy(outcome = MatchOutcome.ACCEPTED, validation = "LLM_ACCEPT")))
    val b = Doubles.output(Doubles.valid(_, decision = "reject"))
    val d = run(b, cache = tampered)
    assertEquals(b.calls, 1, "the tampered entry was not replayed")
    assertEquals(d.decision.decision, MatchOutcome.REJECTED)
    // a raw output that no longer validates (for example an invented identifier) is not replayed
    val bad = LlmCache(
      Vector(stored.copy(rawOutput = Doubles.valid(input, ids = "[\"DOI:10.9/x\"]")))
    )
    val c = Doubles.output(Doubles.valid(_, decision = "reject"))
    run(c, cache = bad)
    assertEquals(c.calls, 1)
    // an entry under the right key but for another pair or input digest is not used
    val foreign = LlmCache(Vector(stored.copy(inputDigest = "0" * 64)))
    val e = Doubles.output(Doubles.valid(_, decision = "reject"))
    run(e, cache = foreign)
    assertEquals(e.calls, 1)
    // an untampered entry replays
    val ok = LlmCache(Vector(stored))
    val f = Doubles.output(Doubles.valid(_, decision = "reject"))
    assertEquals(run(f, cache = ok).decision.decision, MatchOutcome.REJECTED)
    assertEquals(f.calls, 0)
  }

  test("F6: failure entries offered as an initial cache are never loaded") {
    val failure = LlmCacheEntry(
      LlmCacheEntry.Schema,
      "k",
      "p",
      "d",
      "pv",
      "mv",
      "pol",
      "not json",
      "LLM_INVALID_OUTPUT",
      MatchOutcome.UNRESOLVED,
      detail = "x",
      cached = true
    )
    assertEquals(LlmCache(Vector(failure)).get("k"), None)
  }

  test("F7: adjudication records carry provenance (step, input runs, run ID, pair)") {
    val cache = LlmCache()
    val d = run(Doubles.output(Doubles.valid(_)), cache = cache)
    run(Doubles.output(_ => "not json"), cache = LlmCache())
    val p = cache.all.head.provenance.get
    assertEquals(p.step, ErVersions.AdjudicateStep)
    assertEquals(p.inputRunIds, v.parents)
    assertEquals(p.runId, ErFixtures.runId)
    assertEquals(p.supportRef, Some(d.pair.pairId.value))
  }

  test("D3: a model label whose modelOrPromptVersion exceeds the core label is unavailable") {
    assertEquals(Adjudication.MaxModelVersionLength, 40)
    def model(m: String) = FixedAdjudicator(m, i => AdjudicatorReply.Output(Doubles.valid(i)))
    val ok = run(model("t" * 40))
    assertEquals(ok.path, MatchPath.LLM_ADJUDICATED)
    assert(scholarchain.core.json.Wire.encode(ok.decision).isRight)
    Vector(41, 64).foreach { n =>
      val a = model("t" * n)
      val d = run(a)
      assertEquals(d.decision.reasonCodes, Vector("LLM_UNAVAILABLE"), s"length $n")
      assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED)
      assertEquals(a.calls, 0)
      assert(scholarchain.core.json.Wire.encode(d.decision).isRight, s"length $n")
    }
  }

  private val UNR = MatchOutcome.UNRESOLVED
