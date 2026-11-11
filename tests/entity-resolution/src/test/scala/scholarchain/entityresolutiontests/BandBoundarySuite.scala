package scholarchain.entityresolutiontests

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.config.EntityResolutionConfig
import scholarchain.core.enums.MatchOutcome
import scholarchain.entityresolution.resolve.{Band, KindPolicy, MatchPath, Scorer}
import scholarchain.entityresolutiontests.ErKit.*

// Requirement 3: confidences exactly at the reject / LLM-band / accept boundaries, per kind
// (SPEC.md section 7: c >= accept ACCEPT; c <= reject REJECT; llmMin <= c < llmMax LLM).
class BandBoundarySuite extends munit.FunSuite:
  private val R = CandidateEntityKind.RESEARCHER
  private val W = CandidateEntityKind.WORK

  test("researcher p0 bands at and next to every boundary") {
    val expected = Vector(
      0.0 -> Band.REJECT,
      0.10 -> Band.REJECT,
      0.100001 -> Band.UNRESOLVED,
      0.499999 -> Band.UNRESOLVED,
      0.50 -> Band.LLM,
      0.949999 -> Band.LLM,
      0.95 -> Band.ACCEPT,
      1.0 -> Band.ACCEPT
    )
    expected.foreach((x, b) => assertEquals(researcherP0.band(x), b, s"c=$x"))
  }

  test("work p0 bands at and next to every boundary") {
    val expected = Vector(
      0.10 -> Band.REJECT,
      0.100001 -> Band.UNRESOLVED,
      0.599999 -> Band.UNRESOLVED,
      0.60 -> Band.LLM,
      0.969999 -> Band.LLM,
      0.97 -> Band.ACCEPT
    )
    expected.foreach((x, b) => assertEquals(workP0.band(x), b, s"c=$x"))
  }

  test("one confidence falls in different bands for the two kinds") {
    assertEquals(researcherP0.band(0.96), Band.ACCEPT)
    assertEquals(workP0.band(0.96), Band.LLM)
    assertEquals(researcherP0.band(0.55), Band.LLM)
    assertEquals(workP0.band(0.55), Band.UNRESOLVED)
  }

  test("a kind policy is accepted only from a config naming that kind") {
    // SPEC 27.11: the control uses the in-force set p0r12 (p0 to p0r11 retired)
    def er(v: String) = EntityResolutionConfig(v, 0.95, 0.10, 0.50, 0.95)
    val ok = KindPolicy.fromConfig(R, er("er-resolution-v1.p0r12.researcher"))
    assertEquals(ok.map(_.thresholdSet), Right("p0r12"))
    assertEquals(ok.map(_.accept), Right(0.95))
    assert(KindPolicy.fromConfig(W, er("er-resolution-v1.p0r12.researcher")).isLeft)
    assert(KindPolicy.fromConfig(R, er("er-resolution-v1.p0r12.work")).isLeft)
    assert(KindPolicy.fromConfig(R, er("er-resolution-v1.p0r12")).isLeft)
    assert(KindPolicy.fromConfig(R, er("er-resolution-v1..researcher")).isLeft)
    assert(KindPolicy.fromConfig(R, er("er-resolution-v2.p0r12.researcher")).isLeft)
    val retired =
      Vector("p0", "p0r2", "p0r3", "p0r4", "p0r5", "p0r6", "p0r7", "p0r8", "p0r9", "p0r10", "p0r11")
    retired.foreach { s =>
      val v = s"er-resolution-v1.$s.researcher"
      assert(KindPolicy.fromConfig(R, er(v)).isLeft, s"retired $s accepted")
    }
  }

  // ------------------------------------------------------------------ decisions at the boundary

  // ER-5 (SPEC 24.4): a researcher pair in the accept band needs independent evidence, so the
  // boundary pair is a DBLP mention and an ORCID person record that claims the mention's work DOI
  // (person.claimsWorkDoi = 1); a name-only pair would be capped to the LLM band.
  private val m = mention("conf/et/Bd1")
  private val a = s"orcid-record:$orcidD"
  private val data = Data(
    Vector(
      dblpWork(
        "conf/et/Bd1",
        "Boundary Paper One",
        Some("10.5555/bd1"),
        Vector("Ada Lovelacey" -> Vector.empty)
      )
    ),
    persons = Vector(person(orcidD, "Ada", "Lovelacey", Vector("10.5555/bd1"))),
    candidatePairs = Vector(m -> a)
  )

  test("precondition: the boundary pair carries independent evidence") {
    val d = byRefs(decide(data, ctx(R)), m, a)
    assertEquals(d.features.get("person.claimsWorkDoi"), Some(1.0))
  }

  private lazy val c: Double =
    val d = byRefs(decide(data, ctx(R)), m, a)
    assertEquals(d.path, MatchPath.PROBABILISTIC, "precondition: a probabilistic pair")
    Scorer.score(R, d.features).confidence

  private def at(accept: Double, reject: Double, llmMin: Double, llmMax: Double) =
    val kp = KindPolicy(R, "er-resolution-v1.t1.researcher", "t1", accept, reject, llmMin, llmMax)
    byRefs(decide(data, ctx(R, policy = Some(kp))), m, a).decision

  test("precondition: the boundary pair's confidence is strictly inside (0.02, 0.999)") {
    assert(c > 0.02 && c < 0.999, s"c=$c")
  }

  test("c equal to accept is ACCEPTED; one millionth below accept is not") {
    val exact = at(c, 0.01, 0.02, c)
    assertEquals(exact.decision, MatchOutcome.ACCEPTED)
    assertEquals(exact.reasonCodes, Vector("SCORE_ACCEPT"))
    val up = c + 0.000001
    val below = at(up, 0.01, 0.02, up)
    assertNotEquals(below.decision, MatchOutcome.ACCEPTED)
    assertEquals(below.reasonCodes, Vector("LLM_UNAVAILABLE"))
  }

  test("c equal to reject is REJECTED; one millionth above reject is UNRESOLVED") {
    val exact = at(0.999, c, 0.999, 0.999)
    assertEquals(exact.decision, MatchOutcome.REJECTED)
    assertEquals(exact.reasonCodes, Vector("SCORE_REJECT"))
    val above = at(0.999, c - 0.000001, 0.999, 0.999)
    assertEquals(above.decision, MatchOutcome.UNRESOLVED)
    assertEquals(above.reasonCodes, Vector("BAND_UNRESOLVED"))
  }

  test("c equal to llmMin is in the band; c equal to llmMax is not") {
    val atMin = at(0.999, 0.01, c, 0.999)
    assertEquals(atMin.decision, MatchOutcome.UNRESOLVED)
    assertEquals(atMin.reasonCodes, Vector("LLM_UNAVAILABLE"))
    val atMax = at(0.999, 0.01, 0.02, c)
    assertEquals(atMax.decision, MatchOutcome.UNRESOLVED)
    assertEquals(atMax.reasonCodes, Vector("BAND_UNRESOLVED"))
    val belowMin = at(0.999, 0.01, c + 0.000001, 0.999)
    assertEquals(belowMin.reasonCodes, Vector("BAND_UNRESOLVED"))
  }
