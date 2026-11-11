package scholarchain.entityresolutiontests

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.enums.MatchOutcome
import scholarchain.core.id.Hashing
import scholarchain.core.json.Wire
import scholarchain.core.model.WorkRecord
import scholarchain.entityresolution.resolve.{Adjudication, AdjudicationInput, AdjudicatorReply}
import scholarchain.entityresolution.resolve.{Decided, KindPolicy, LlmCache, MatchPath, Resolver}
import scholarchain.entityresolution.resolve.Scorer
import scholarchain.entityresolutiontests.ErKit.*

// Requirement 6: LLM adjudication is band-only and capped per run; output is strict JSON; any
// invalid, invented, contradicting, timed-out or unavailable answer is never ACCEPTED; abstain is
// UNRESOLVED; the cache key covers input, prompt, model and policy versions and never replays a
// stale verdict; source records are unchanged. Only offline test doubles are used.
class AdjudicationAdversarialSuite extends munit.FunSuite:
  private val R = CandidateEntityKind.RESEARCHER

  private val bandNames = Vector("Ada Lovelacey", "Bo Quinterra", "Cy Rendleman")
  private def bm(i: Int) = mention(s"conf/et/Lb$i")
  private def ba(i: Int) = oaAuthor(s"W850000000$i")

  private def dw(i: Int, name: String, ids: Ids) =
    dblpWork(s"conf/et/Lb$i", s"Band Paper Number $i", Some(s"10.5555/lb$i"), Vector(name -> ids))
  private def ow(i: Int, name: String, ids: Ids) =
    oaWork(s"W850000000$i", s"Other Band Paper $i", Some(s"10.5555/lo$i"), Vector(name -> ids))

  private val data = Data(
    bandNames.zipWithIndex.map((n, i) => dw(i + 1, n, noIds)) ++ Vector(
      dw(4, "Di Conflictson", Vector(orc -> orcidA)),
      dw(5, "Ed Exactly", Vector(orc -> orcidC))
    ),
    sourceWorks = bandNames.zipWithIndex.map((n, i) => ow(i + 1, n, noIds)) ++ Vector(
      ow(4, "Di Conflictson", Vector(orc -> orcidB)),
      ow(5, "Ed Exactly", Vector(orc -> orcidC))
    ),
    candidatePairs = (1 to 4).toVector.map(i => bm(i) -> ba(i))
  )

  // ------------------------------------------------------------------ output text builders

  private def q(s: String): String = "\"" + s + "\""
  private def arr(xs: String*): String = xs.map(q).mkString("[", ",", "]")
  private def obj(fields: Vector[(String, String)]): String =
    fields.map((k, v) => s"${q(k)}:$v").mkString("{", ",", "}")

  private def fields(
      pairId: String,
      decision: String = "accept",
      confidence: String = "0.9"
  ): Vector[(String, String)] = Vector(
    "schemaVersion" -> q("er-adjudicate-output-v1"),
    "pairId" -> q(pairId),
    "decision" -> q(decision),
    "confidence" -> confidence,
    "citedFields" -> arr("sideA.displayNames", "features.name.jw"),
    "reasonCodes" -> arr("NAME_VARIANT"),
    "identifiers" -> "[]"
  )

  private def out(pairId: String, decision: String = "accept", confidence: String = "0.9") =
    obj(fields(pairId, decision, confidence))

  private def double(model: String, decision: String = "accept", confidence: String = "0.9") =
    ScriptedAdjudicator(
      model,
      in => AdjudicatorReply.Output(out(in.pairId, decision, confidence))
    )

  private def bandDecisions(ds: Vector[Decided]): Vector[Decided] =
    (1 to 3).toVector.map(i => byRefs(ds, bm(i), ba(i)))

  // a real er-adjudicate-input-v1 captured from a run (band pair 1)
  private lazy val input: AdjudicationInput =
    val rec = double("et-double-recorder")
    decide(data, ctx(R, adjudicator = rec))
    rec.seen.find(i => Set(i.sideA.ref, i.sideB.ref) == Set(bm(1), ba(1))).get

  // ------------------------------------------------------------------ invocation

  test("only probabilistic pairs inside the band are sent; each with the fixed prompt") {
    val rec = double("et-double-accept")
    val ds = decide(data, ctx(R, adjudicator = rec))
    val sent = rec.seen.map(_.pairId).toSet
    val band = bandDecisions(ds)
    assertEquals(sent, band.map(_.pair.pairId.value).toSet)
    band.foreach { d =>
      val c = Scorer.score(R, d.features).confidence
      assert(c >= researcherP0.llmMin && c < researcherP0.llmMax, s"precondition: c=$c")
      assertEquals(d.path, MatchPath.LLM_ADJUDICATED)
    }
    val conflict = byRefs(ds, bm(4), ba(4))
    val exact = byRefs(ds, bm(5), ba(5))
    assertEquals(conflict.decision.decision, MatchOutcome.CONFLICT)
    assertEquals(exact.path, MatchPath.EXACT_ID)
    assert(!sent(conflict.pair.pairId.value) && !sent(exact.pair.pairId.value), sent)
    assert(rec.seen.forall(_.authoritativeConflicts.isEmpty), rec.seen)
    assert(rec.prompts.forall(_ == Adjudication.PromptText), "a prompt was altered")
  }

  test("with an empty band nothing is sent") {
    val kp = KindPolicy(R, "er-resolution-v1.nb.researcher", "nb", 0.95, 0.10, 0.95, 0.95)
    val rec = double("et-double-accept")
    val ds = decide(data, ctx(R, policy = Some(kp), adjudicator = rec))
    assert(rec.seen.isEmpty, rec.seen.map(_.pairId))
    bandDecisions(ds).foreach(d => assertEquals(d.decision.reasonCodes, Vector("BAND_UNRESOLVED")))
  }

  test("the per-run budget caps calls, in digest(er-llm-budget, pairId) order") {
    val rec = double("et-double-accept")
    val ds = decide(data, ctx(R, adjudicator = rec, llmMaxPairs = 1))
    val band = bandDecisions(ds)
    val first = band.map(_.pair.pairId.value).minBy(id => Hashing.digest("er-llm-budget", id))
    assertEquals(rec.seen.map(_.pairId).toVector, Vector(first))
    band.filterNot(_.pair.pairId.value == first).foreach { d =>
      assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED)
      assertEquals(d.decision.reasonCodes, Vector("LLM_BUDGET"))
      assertEquals(d.path, MatchPath.PROBABILISTIC)
    }
    val zero = double("et-double-accept")
    val none = bandDecisions(decide(data, ctx(R, adjudicator = zero, llmMaxPairs = 0)))
    assert(zero.seen.isEmpty, zero.seen)
    assert(none.forall(_.decision.reasonCodes == Vector("LLM_BUDGET")), none.map(_.decision))
  }

  // ------------------------------------------------------------------ strict validation

  test("control: a fully valid accept at confidence 0.9 is ACCEPTED") {
    val r = Adjudication.validate(input, out(input.pairId))
    assertEquals(r.outcome, MatchOutcome.ACCEPTED)
    assertEquals(r.code, "LLM_ACCEPT")
  }

  test("malformed, non-strict or out-of-vocabulary output is never ACCEPTED") {
    val id = input.pairId
    val f = fields(id)
    def without(k: String) = obj(f.filterNot(_._1 == k))
    def replace(k: String, v: String) = obj(f.map((x, y) => x -> (if x == k then v else y)))
    val renamed = obj(f.map((k, v) => (if k == "schemaVersion" then "schema" else k) -> v))
    val cases = Vector(
      "extra key" -> obj(f :+ ("note" -> q("x"))),
      "missing key" -> without("identifiers"),
      "SPEC key name schema" -> renamed,
      "confidence as string" -> replace("confidence", q("0.9")),
      "decision as number" -> replace("decision", "1"),
      "citedFields as string" -> replace("citedFields", q("sideA.displayNames")),
      "identifiers of numbers" -> replace("identifiers", "[1]"),
      "reasonCodes null" -> replace("reasonCodes", "null"),
      "pairId null" -> replace("pairId", "null"),
      "duplicate key, same value" -> obj(f :+ ("decision" -> q("accept"))),
      "duplicate key, other value" -> obj(f :+ ("decision" -> q("reject"))),
      "trailing text" -> (out(id) + " trailing"),
      "two objects" -> (out(id) + out(id)),
      "array root" -> ("[" + out(id) + "]"),
      "non-JSON" -> "accept",
      "empty" -> "",
      "unterminated" -> out(id).dropRight(1),
      "NaN confidence" -> replace("confidence", "NaN"),
      "huge confidence" -> replace("confidence", "1e400"),
      "confidence above 1" -> replace("confidence", "1.5"),
      "negative confidence" -> replace("confidence", "-0.1"),
      "upper-case decision" -> replace("decision", q("ACCEPT")),
      "unknown decision" -> replace("decision", q("merge")),
      "other pairId" -> replace("pairId", q("cand:v1:" + "0" * 64)),
      "other schema version" -> replace("schemaVersion", q("er-adjudicate-output-v0")),
      "unknown reason code" -> replace("reasonCodes", arr("SAME_PERSON")),
      "cited field absent" -> replace("citedFields", arr("sideA.noSuchField")),
      "cited field empty" -> replace("citedFields", arr("sideA.affiliations")),
      "cited feature absent" -> replace("citedFields", arr("features.no.such"))
    )
    cases.foreach { (label, text) =>
      val r = Adjudication.validate(input, text)
      assertNotEquals(r.outcome, MatchOutcome.ACCEPTED, s"$label: $text")
      assertEquals(r.code, "LLM_INVALID_OUTPUT", s"$label: $text")
    }
  }

  test("an identifier not present in the input is LLM_INVENTED_IDENTIFIER, never ACCEPTED") {
    val f = fields(input.pairId)
    def ids(xs: String*) = obj(f.map((k, v) => k -> (if k == "identifiers" then arr(xs*) else v)))
    val invented = Adjudication.validate(input, ids(s"ORCID:$orcidA"))
    assertEquals(invented.outcome, MatchOutcome.UNRESOLVED)
    assertEquals(invented.code, "LLM_INVENTED_IDENTIFIER")
    val bare = Adjudication.validate(input, ids(orcidA))
    assertEquals(bare.code, "LLM_INVENTED_IDENTIFIER")
    val known = input.copy(identifiers = Vector(s"ORCID:$orcidA"))
    val cited = Adjudication.validate(known, ids(s"ORCID:$orcidA"))
    assertEquals(cited.outcome, MatchOutcome.ACCEPTED)
  }

  test("accept needs confidence >= 0.80; reject is REJECTED; abstain is UNRESOLVED") {
    val id = input.pairId
    assertEquals(Adjudication.validate(input, out(id, confidence = "0.8")).code, "LLM_ACCEPT")
    val low = Adjudication.validate(input, out(id, confidence = "0.799999"))
    assertEquals(low.outcome, MatchOutcome.UNRESOLVED)
    assertEquals(low.code, "LLM_ACCEPT_LOW_CONFIDENCE")
    val rej = Adjudication.validate(input, out(id, decision = "reject"))
    assertEquals((rej.outcome, rej.code), (MatchOutcome.REJECTED, "LLM_REJECT"))
    val abs = Adjudication.validate(input, out(id, decision = "abstain", confidence = "1.0"))
    assertEquals((abs.outcome, abs.code), (MatchOutcome.UNRESOLVED, "LLM_ABSTAINED"))
  }

  test("an accept contradicting an authoritative-ID conflict is never ACCEPTED or sent") {
    val conflicted = input.copy(authoritativeConflicts = Vector("ORCID"))
    val r = Adjudication.validate(conflicted, out(conflicted.pairId))
    assertEquals(r.outcome, MatchOutcome.UNRESOLVED)
    assertEquals(r.code, "LLM_CONFLICTING_EVIDENCE")
    val rec = double("et-double-accept")
    val run = Adjudication.run(rec, LlmCache(), conflicted)
    assertNotEquals(run.outcome, MatchOutcome.ACCEPTED)
    assert(rec.seen.isEmpty, "a pair with an authoritative conflict was sent")
  }

  // ------------------------------------------------------------------ failures

  test("timeout, unavailability, an exception or a bad model label is never ACCEPTED") {
    val timeout = ScriptedAdjudicator("et-double-timeout", _ => AdjudicatorReply.Timeout)
    val down = ScriptedAdjudicator("et-double-down", _ => AdjudicatorReply.Unavailable("down"))
    val thrower = ScriptedAdjudicator("et-double-throws", _ => throw IllegalStateException("x"))
    val doubles = Vector(
      timeout -> "LLM_TIMEOUT",
      down -> "LLM_UNAVAILABLE",
      thrower -> "LLM_UNAVAILABLE"
    )
    doubles.foreach { (adj, code) =>
      val cache = LlmCache()
      val r = Adjudication.run(adj, cache, input)
      assertEquals((r.outcome, r.code, r.answered), (MatchOutcome.UNRESOLVED, code, false))
      assert(cache.all.isEmpty, s"${adj.modelVersion}: a failure was cached")
    }
    val badLabel = double("bad model label")
    val r = Adjudication.run(badLabel, LlmCache(), input)
    assertEquals(r.outcome, MatchOutcome.UNRESOLVED)
    assert(badLabel.seen.isEmpty, "an adjudicator without a valid model label was called")
  }

  test("in a run, timeouts and invalid output leave every band pair unaccepted") {
    val timeout = ScriptedAdjudicator("et-double-timeout", _ => AdjudicatorReply.Timeout)
    bandDecisions(decide(data, ctx(R, adjudicator = timeout))).foreach { d =>
      assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED)
      assertEquals(d.decision.reasonCodes, Vector("LLM_TIMEOUT"))
      assertEquals(d.path, MatchPath.PROBABILISTIC)
    }
    val garbage = ScriptedAdjudicator("et-double-garbage", _ => AdjudicatorReply.Output("yes!"))
    bandDecisions(decide(data, ctx(R, adjudicator = garbage))).foreach { d =>
      assertEquals(d.decision.decision, MatchOutcome.UNRESOLVED)
      assertEquals(d.decision.reasonCodes, Vector("LLM_INVALID_OUTPUT"))
    }
  }

  test("a failure is not cached: the next adjudicator is asked") {
    val cache = LlmCache()
    val first = ScriptedAdjudicator("et-double-a", _ => AdjudicatorReply.Timeout)
    assertEquals(Adjudication.run(first, cache, input).code, "LLM_TIMEOUT")
    val later = double("et-double-a")
    assertEquals(Adjudication.run(later, cache, input).outcome, MatchOutcome.ACCEPTED)
    assertEquals(later.seen.size, 1)
  }

  // ------------------------------------------------------------------ cache

  test("the cache key changes with each of input digest, prompt, model and policy version") {
    val d = Adjudication.inputDigest(input)
    val d2 = Adjudication.inputDigest(input.copy(band = "[0.0,1.0)"))
    val keys = Vector(
      Adjudication.cacheKey(d, "p1", "m1", "v1"),
      Adjudication.cacheKey(d2, "p1", "m1", "v1"),
      Adjudication.cacheKey(d, "p2", "m1", "v1"),
      Adjudication.cacheKey(d, "p1", "m2", "v1"),
      Adjudication.cacheKey(d, "p1", "m1", "v2")
    )
    assertEquals(keys.distinct.size, keys.size)
    val changed = Vector(
      input.copy(features = input.features.updated("name.jw", 0.5)),
      input.copy(identifiers = Vector(s"ORCID:$orcidA")),
      input.copy(sideB = input.sideB.copy(displayNames = Vector("Someone Else")))
    )
    changed.foreach(i => assertNotEquals(Adjudication.inputDigest(i), d))
  }

  test("a cache hit replays without a call; any key change asks again, never a stale verdict") {
    val cache = LlmCache()
    val acc = double("et-double-a")
    assertEquals(Adjudication.run(acc, cache, input).outcome, MatchOutcome.ACCEPTED)
    val hit = Adjudication.run(acc, cache, input)
    assertEquals(hit.outcome, MatchOutcome.ACCEPTED)
    assertEquals(acc.seen.size, 1, "a cache hit called the adjudicator")
    val variants = Vector(
      ("model", "et-double-b", input),
      ("policy", "et-double-a", input.copy(policyVersion = "er-resolution-v1.p1.researcher")),
      ("prompt", "et-double-a", input.copy(promptVersion = "er-adjudicate-prompt-v2")),
      ("input", "et-double-a", input.copy(features = input.features.updated("name.jw", 0.91)))
    )
    variants.foreach { (label, model, in) =>
      val adj = double(model, decision = "reject")
      val r = Adjudication.run(adj, cache, in)
      assertEquals(adj.seen.size, 1, s"$label change was served from the cache")
      assertEquals(r.outcome, MatchOutcome.REJECTED, s"$label change replayed a stale verdict")
    }
  }

  // ------------------------------------------------------------------ immutability and contract

  test("adjudication never alters the source records") {
    val in = inputs(data)
    val before = in.works.map(w => right(Wire.encode[WorkRecord](w.value)))
    val v = verified(data)
    val rec = double("et-double-accept")
    val ds = Resolver.decide(v, ctx(R, adjudicator = rec))
    assert(ds.nonEmpty && rec.seen.nonEmpty, "precondition: the adjudicator was called")
    assertEquals(v.in, in)
    assertEquals(v.in.works.map(w => right(Wire.encode[WorkRecord](w.value))), before)
  }

  test("an LLM-adjudicated decision records the prompt and model version") {
    val ds = bandDecisions(decide(data, ctx(R, adjudicator = double("et-double-accept"))))
    val expected = Some("er-adjudicate-prompt-v1:et-double-accept")
    ds.foreach { d =>
      assertEquals(d.decision.decision, MatchOutcome.ACCEPTED)
      assertEquals(d.decision.modelOrPromptVersion, expected)
      assert(d.decision.rulesFired.contains("llm.model:et-double-accept"), d.decision.rulesFired)
    }
  }
