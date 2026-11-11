package scholarchain.entityresolutiontests

import scholarchain.core.blocking.{CandidateEntityKind, CandidateFeatures}
import scholarchain.core.enums.MatchOutcome
import scholarchain.entityresolution.resolve.{Decided, MatchPath}
import scholarchain.entityresolutiontests.ErKit.*

// ER-7 ruling E (SPEC 25.6), er-name-order-v1 on SUPPLIED researcher pairs: a comma form
// ("Zhang, Wei") or a swapped token order ("Zhang Wei") decides like the canonical order ("Wei
// Zhang"); swapped-name equality is name evidence only, so the common-name cap still applies.
class NameOrderSuite extends munit.FunSuite:
  private val R = CandidateEntityKind.RESEARCHER
  private val canonical = "Wei Zhang"
  private val variants = Vector("Zhang, Wei" -> "comma-form", "Zhang Wei" -> "swapped-order")

  // the DBLP mention "Wei Zhang" and an OpenAlex author named `name` at the same position of the
  // same DOI (the same author slot)
  private def sameSlot(name: String): Decided =
    val title = "Name Order Same Slot Paper"
    val doi = Some("10.5555/no1")
    val (m, a) = (mention("conf/et/No1"), oaAuthor("W9700000001"))
    val data = Data(
      Vector(dblpWork("conf/et/No1", title, doi, Vector(canonical -> noIds))),
      sourceWorks = Vector(oaWork("W9700000001", title, doi, Vector(name -> noIds))),
      candidatePairs = Vector(m -> a)
    )
    byRefs(decide(data, ctx(R)), m, a)

  // the same, on DIFFERENT works with two shared coauthors and no independent evidence
  private def differentWorks(name: String): Decided =
    val co = Vector("Ann Coauthorone" -> noIds, "Bob Coauthortwo" -> noIds)
    val (m, a) = (mention("conf/et/No2"), oaAuthor("W9700000002"))
    val (dblpTeam, oaTeam) = ((canonical -> noIds) +: co, (name -> noIds) +: co)
    val dw = dblpWork("conf/et/No2", "Name Order Paper Two", Some("10.5555/no2"), dblpTeam)
    val ow = oaWork("W9700000002", "Name Order Paper Three", Some("10.5555/no3"), oaTeam)
    val data = Data(Vector(dw), sourceWorks = Vector(ow), candidatePairs = Vector(m -> a))
    byRefs(decide(data, ctx(R)), m, a)

  test("control: the canonical order on one author slot is the deterministic rule") {
    val d = sameSlot(canonical)
    assertEquals(d.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC, d.decision.reasonCodes)
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED)
  }

  test("comma-form and swapped names on one author slot decide like the canonical order") {
    val expected = sameSlot(canonical)
    variants.foreach { (name, tag) =>
      val d = sameSlot(name)
      assertEquals(d.path, expected.path, s"$name: ${d.decision.reasonCodes}")
      assertEquals(d.decision.decision, expected.decision.decision, name)
      assertEquals(d.decision.reasonCodes, expected.decision.reasonCodes, name)
      val rule = s"name-order:er-name-order-v1:$tag"
      assert(d.decision.rulesFired.contains(rule), s"$name: ${d.decision.rulesFired}")
    }
  }

  test("a swapped common name on other works is not auto-accepted: the cap still applies") {
    val control = differentWorks(canonical)
    assertNotEquals(control.decision.decision, MatchOutcome.ACCEPTED, "precondition: capped")
    variants.foreach { (name, _) =>
      val d = differentWorks(name)
      assertNotEquals(d.decision.decision, MatchOutcome.ACCEPTED, s"$name: ${d.decision}")
      assertEquals(d.decision.decision, control.decision.decision, name)
      assert(d.decision.reasonCodes.contains("NO_INDEPENDENT_EVIDENCE"), d.decision.reasonCodes)
    }
  }

  test("the decision's features stay the features-v1 values; only the effective names change") {
    val d = sameSlot("Zhang, Wei")
    assert(d.decision.rulesFired.exists(_.startsWith("er-name:")), d.decision.rulesFired)
    val v1 = CandidateFeatures.researcher(d.pair.a.researcher.get, d.pair.b.researcher.get, 50)
    assertEquals(d.decision.features, v1)
  }
