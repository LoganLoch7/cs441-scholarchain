package scholarchain.entityresolutiontests

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.enums.MatchOutcome
import scholarchain.entityresolution.resolve.{MatchPath, Scorer}
import scholarchain.entityresolutiontests.ErKit.*

// Requirement 2: missing evidence is neither agreement nor disagreement. A missing feature
// contributes exactly 0, fires no rule, and never satisfies a rule that needs the feature.
class MissingEvidenceSuite extends munit.FunSuite:
  private val R = CandidateEntityKind.RESEARCHER
  private val W = CandidateEntityKind.WORK
  private val eps = 1e-9

  private def raw(kind: CandidateEntityKind, f: Map[String, Double]): Double =
    Scorer.score(kind, f).raw

  test("with no evidence the score is exactly the base and no rule fires") {
    Vector(R, W).foreach { k =>
      val s = Scorer.score(k, Map.empty)
      assertEquals(s.raw, Scorer.Base)
      assert(s.contributions.isEmpty, s)
      assertEquals(s.confidence, Scorer.sigmoid(Scorer.Base))
    }
  }

  test("a missing feature lies strictly between its agreeing and disagreeing values") {
    val cases = Vector(
      (R, "name.jw", 1.0, 0.0),
      (R, "name.familyEqual", 1.0, 0.0),
      (R, "name.initialsCompatible", 1.0, 0.0),
      (R, "name.firstGivenFull", 1.0, 0.0),
      (R, "coauthor.jaccard", 0.6, 0.0),
      (R, "person.claimsWorkDoi", 1.0, 0.0),
      (W, "title.tokenJaccard", 1.0, 0.0),
      (W, "year.absDiff", 0.0, 5.0),
      (W, "authors.keyJaccard", 1.0, 0.0),
      (W, "authors.firstKeyEqual", 1.0, 0.0),
      (W, "authors.countAbsDiff", 0.0, 5.0),
      (W, "venue.tokenJaccard", 0.9, 0.0)
    )
    cases.foreach { (kind, key, agree, disagree) =>
      val missing = raw(kind, Map.empty)
      val yes = raw(kind, Map(key -> agree))
      val no = raw(kind, Map(key -> disagree))
      assert(no < missing && missing < yes, s"$key: disagree $no, missing $missing, agree $yes")
    }
  }

  test("removing one feature removes exactly its own contribution and nothing else") {
    val researcher = Map(
      "name.jw" -> 0.85,
      "name.familyEqual" -> 1.0,
      "name.initialsCompatible" -> 0.0,
      "name.firstGivenFull" -> 1.0,
      "coauthor.jaccard" -> 0.1,
      "person.claimsWorkDoi" -> 0.0,
      "work.doiEqual" -> 1.0,
      "position.absDiff" -> 2.0,
      "name.tokenJaccard" -> 0.5,
      "coauthor.shared" -> 1.0,
      "id.orcid.match" -> 1.0,
      "affiliation.tokenJaccard" -> 0.3
    )
    val work = Map(
      "title.exactEqual" -> 0.0,
      "title.jw" -> 0.9,
      "title.tokenJaccard" -> 0.75,
      "year.absDiff" -> 1.0,
      "authors.countAbsDiff" -> 3.0,
      "authors.keyJaccard" -> 0.6,
      "authors.keyLcsRatio" -> 0.5,
      "authors.firstKeyEqual" -> 0.0,
      "venue.tokenJaccard" -> 0.05,
      "doi.conflict" -> 1.0
    )
    val combined = "w:work.doiEqual=1&position.absDiff:"
    def owns(key: String, rule: String): Boolean =
      rule.startsWith(s"w:$key:") ||
        ((key == "work.doiEqual" || key == "position.absDiff") && rule.startsWith(combined))
    Vector(R -> researcher, W -> work).foreach { (kind, full) =>
      val all = Scorer.score(kind, full)
      full.keys.foreach { key =>
        val without = Scorer.score(kind, full - key)
        val kept = all.contributions.filterNot(c => owns(key, c.rule))
        assertEquals(without.contributions, kept, s"$kind without $key")
        val removed = all.contributions.filter(c => owns(key, c.rule)).map(_.points).sum
        assertEqualsDouble(all.raw - without.raw, removed, eps, s"$kind without $key")
      }
    }
  }

  test("unscored features contribute nothing, whether present or absent") {
    val unscored = Vector(
      R -> "name.tokenJaccard",
      R -> "coauthor.shared",
      R -> "id.orcid.match",
      R -> "id.orcid.conflict",
      R -> "id.dblpPid.match",
      R -> "id.dblpPid.conflict",
      R -> "affiliation.tokenJaccard",
      W -> "title.jw",
      W -> "authors.keyLcsRatio",
      W -> "doi.match",
      W -> "doi.conflict",
      W -> "arxiv.match",
      W -> "arxiv.conflict"
    )
    for
      (kind, key) <- unscored
      v <- Vector(0.0, 1.0)
    do
      val s = Scorer.score(kind, Map(key -> v))
      assertEquals(s.raw, Scorer.Base, s"$kind $key=$v")
      assert(s.contributions.isEmpty, s"$kind $key=$v fired ${s.contributions}")
  }

  test("same-work position is scored only with both features; different works are neutral") {
    val base = Scorer.Base
    def sameWork(doiEqual: Double, absDiff: Double): Double =
      raw(R, Map("work.doiEqual" -> doiEqual, "position.absDiff" -> absDiff))
    assertEquals(raw(R, Map("work.doiEqual" -> 1.0)), base)
    assertEquals(raw(R, Map("position.absDiff" -> 0.0)), base)
    assertEquals(sameWork(0.0, 0.0), base)
    assertEqualsDouble(sameWork(1.0, 0.0), base + 3, eps)
    assertEqualsDouble(sameWork(1.0, 1.0), base - 3, eps)
    assertEqualsDouble(sameWork(1.0, 7.0), base - 5, eps)
  }

  test("a missing year never satisfies the deterministic work rule") {
    val title = "Missing Years Are Not Agreement"
    val authors = Vector("Lu Example" -> Vector.empty, "Mo Example" -> Vector.empty)
    val dw = "dblp:conf/et/My1"
    val ow = "openalex:W8100000001"
    def data(dblpYear: Option[Int]) = Data(
      Vector(dblpWork("conf/et/My1", title, None, authors, year = dblpYear)),
      sourceWorks = Vector(oaWork("W8100000001", title, None, authors)),
      candidatePairs = Vector(dw -> ow)
    )
    val both = byRefs(decide(data(Some(2023)), ctx(W)), dw, ow)
    assertEquals(both.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC, "control: every field present")
    assertEquals(both.decision.decision, MatchOutcome.ACCEPTED)
    val gap = byRefs(decide(data(None), ctx(W)), dw, ow)
    assert(!gap.features.contains("year.absDiff"), s"precondition: ${gap.features}")
    assertNotEquals(gap.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC)
    assertEquals(gap.path, MatchPath.PROBABILISTIC)
  }

  test("single-token names give no family evidence, so the same-work rule does not fire") {
    val title = "Single Token Names"
    val doi = Some("10.5555/st1")
    val m = mention("conf/et/St1")
    val a = oaAuthor("W8100000002")
    def data(name: String) = Data(
      Vector(dblpWork("conf/et/St1", title, doi, Vector(name -> Vector.empty))),
      sourceWorks = Vector(oaWork("W8100000002", title, doi, Vector(name -> Vector.empty))),
      candidatePairs = Vector(m -> a)
    )
    val full = byRefs(decide(data("Ann Hopperton"), ctx(R)), m, a)
    assertEquals(full.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC, "control: full names")
    val single = byRefs(decide(data("Hopperton"), ctx(R)), m, a)
    assert(!single.features.contains("name.familyEqual"), s"precondition: ${single.features}")
    assertNotEquals(single.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC)
  }
