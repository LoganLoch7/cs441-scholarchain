package scholarchain.entityresolutiontests

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.enums.MatchOutcome
import scholarchain.entityresolution.eval.{EvalItem, Evaluation, Prediction}
import scholarchain.entityresolution.resolve.{AdjudicatorReply, Clustering, MatchPath, Resolver}
import scholarchain.entityresolution.resolve.Scorer
import scholarchain.entityresolution.review.{GeneratedBy, ReviewLabel, ReviewSplit, Stratum}
import scholarchain.entityresolutiontests.ErKit.*

// ER-5 human ruling (SPEC 24.4): an identical normalised full name plus shared coauthors ALONE is
// never an automatic acceptance (scoring, deterministic rules, clustering); independent evidence
// (an ORCID record claiming the work DOI, the same author slot of a non-DUPLICATE DOI) can make it
// one. Threshold sweeps never re-band a capped pair to ACCEPTED.
class CommonNameSuite extends munit.FunSuite:
  private val R = CandidateEntityKind.RESEARCHER
  private val name = "Lee Common"
  private val team = Vector(name -> noIds, "Ann Coauthorone" -> noIds, "Bob Coauthortwo" -> noIds)

  private def work(i: Int) =
    dblpWork(s"conf/et/Cn$i", s"Common Name Paper Number $i", Some(s"10.5555/cn$i"), team)

  private def m(i: Int) = mention(s"conf/et/Cn$i")

  // three works of one team, candidates 1-2 and 2-3 only (never 1-3)
  private val data = Data(
    Vector(work(1), work(2), work(3)),
    candidatePairs = Vector(m(1) -> m(2), m(2) -> m(3))
  )

  private def acceptAll(model: String) =
    ScriptedAdjudicator(
      model,
      in =>
        AdjudicatorReply.Output(
          s"""{"schemaVersion":"er-adjudicate-output-v1","pairId":"${in.pairId}",""" +
            """"decision":"accept","confidence":0.95,"citedFields":["sideA.displayNames"],""" +
            """"reasonCodes":["SAME_COAUTHORS"],"identifiers":[]}"""
        )
    )

  test("identical name and two shared coauthors alone are never ACCEPTED automatically") {
    val ds = decide(data, ctx(R))
    val d = byRefs(ds, m(1), m(2))
    assertEquals(d.features.get("coauthor.shared"), Some(2.0), "precondition: two coauthors")
    assertEquals(d.features.get("name.familyEqual"), Some(1.0), "precondition: identical name")
    val c = Scorer.score(R, d.features).confidence
    assert(c >= researcherP0.accept, s"precondition: the score alone is in the accept band ($c)")
    assertNotEquals(d.decision.decision, MatchOutcome.ACCEPTED)
    assertNotEquals(d.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC)
    assert(d.decision.reasonCodes.contains("NO_INDEPENDENT_EVIDENCE"), d.decision.reasonCodes)
    assert(ds.forall(_.decision.decision != MatchOutcome.ACCEPTED), ds.map(_.decision))
  }

  test("an LLM-accepted capped pair is a weak link: no closure through a chain") {
    val adj = acceptAll("et-double-accept")
    val c = ctx(R, adjudicator = adj)
    val v = verified(data)
    val ds = Resolver.decide(v, c)
    val links = Vector(byRefs(ds, m(1), m(2)), byRefs(ds, m(2), m(3)))
    links.foreach { d =>
      assertEquals(d.decision.decision, MatchOutcome.ACCEPTED, "precondition: LLM accepted")
      assertEquals(d.path, MatchPath.LLM_ADJUDICATED)
      assert(!d.path.strong, "a capped pair became a strong link")
    }
    val rsigs = v.in.signatures.map(_.value).filter(_.researcher.nonEmpty)
    val (clusters, _, _) = Clustering.cluster(R, rsigs, ds, Vector.empty)
    assert(!clusters.exists(cl => cl.contains(m(1)) && cl.contains(m(3))), clusters)
  }

  test("with independent evidence (an ORCID record claiming the DOI) it can be ACCEPTED") {
    val withPerson = Data(
      Vector(work(4)),
      persons = Vector(person(orcidE, "Lee", "Common", Vector("10.5555/cn4"))),
      candidatePairs = Vector(m(4) -> s"orcid-record:$orcidE")
    )
    val d = byRefs(decide(withPerson, ctx(R)), m(4), s"orcid-record:$orcidE")
    assertEquals(d.features.get("person.claimsWorkDoi"), Some(1.0), "precondition")
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED, d.decision.reasonCodes)
    assertEquals(d.path, MatchPath.PROBABILISTIC)
    assert(!d.decision.reasonCodes.contains("NO_INDEPENDENT_EVIDENCE"), d.decision.reasonCodes)
  }

  test("the same author slot of a DUPLICATE DOI group is not independent evidence") {
    // two DBLP records with one DOI: "same DOI, same position" is not one author slot
    val dup = dblpWork("conf/et/Cn6", "Common Name Paper Number 5", Some("10.5555/cn5"), team)
    val other = oaWork("W9200000005", "Common Name Paper Number 5", Some("10.5555/cn5"), team)
    val dd = Data(
      Vector(work(5), dup),
      sourceWorks = Vector(other),
      candidatePairs = Vector(m(5) -> oaAuthor("W9200000005"))
    )
    val d = byRefs(decide(dd, ctx(R)), m(5), oaAuthor("W9200000005"))
    assertEquals(d.features.get("position.absDiff"), Some(0.0), "precondition: same position")
    assertNotEquals(d.decision.decision, MatchOutcome.ACCEPTED, d.decision.reasonCodes)
  }

  test("threshold sweeps never re-band a capped pair to ACCEPTED") {
    val capped = EvalItem(
      "cand:v1:" + "c" * 64,
      R,
      Stratum.R_BLOCKED_CANDIDATE,
      ReviewSplit.CALIBRATION,
      GeneratedBy.MATCH_CANDIDATE,
      Some(ReviewLabel.SAME),
      Prediction.UNRESOLVED,
      Some(MatchPath.PROBABILISTIC),
      Some(0.999),
      1.0,
      acceptBlocked = true
    )
    val rows = Evaluation.sweep(Vector(capped), Vector(researcherP0))
    assert(rows.nonEmpty, "precondition")
    assert(rows.forall(_.truePositives == 0), rows.filter(_.truePositives > 0))
    val free = capped.copy(acceptBlocked = false)
    val control = Evaluation.sweep(Vector(free), Vector(researcherP0))
    assert(control.exists(_.truePositives == 1), "control: an uncapped pair is re-banded")
  }
