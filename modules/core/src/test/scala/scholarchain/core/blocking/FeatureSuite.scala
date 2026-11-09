package scholarchain.core.blocking

import scholarchain.core.{Fixtures, P4Fixtures}
import scholarchain.core.validation.Normalize

/** features-v1 test vectors of the entity-resolution-engineer specification (section 6). */
class FeatureSuite extends munit.FunSuite:
  import Similarity.round6

  private def jw(a: String, b: String, jaro: Double, jaroWinkler: Double)(implicit
      loc: munit.Location
  ): Unit =
    test(s"Jaro-Winkler '$a' / '$b' = $jaro, $jaroWinkler"):
      assertEquals(round6(Similarity.jaro(a, b)), jaro)
      assertEquals(round6(Similarity.jaroWinkler(a, b)), jaroWinkler)

  jw("martha", "marhta", 0.944444, 0.961111)
  jw("dwayne", "duane", 0.822222, 0.84)
  jw("dixon", "dicksonx", 0.766667, 0.813333)
  jw("j smith", "john smith", 0.757143, 0.781429)
  jw("min zhou", "zhou min", 0.416667, 0.416667)

  test("Jaro-Winkler edge cases: identical, disjoint, empty"):
    assertEquals(Similarity.jaroWinkler("abc", "abc"), 1.0)
    assertEquals(Similarity.jaroWinkler("abc", "xyz"), 0.0)
    assertEquals(Similarity.jaroWinkler("", ""), 0.0)

  test("name.tokenJaccard vectors"):
    assertEquals(Similarity.jaccard(Set("wei", "wang"), Set("wang", "wei")).map(round6), Some(1.0))
    assertEquals(
      Similarity.jaccard(Set("j", "smith"), Set("john", "smith")).map(round6),
      Some(0.333333)
    )
    assertEquals(Similarity.jaccard(Set.empty[String], Set.empty[String]), None)

  test("name.initialsCompatible vectors"):
    def ic(a: Vector[String], b: Vector[String]) = CandidateFeatures.initialsCompatible(a, b)
    assert(ic(Vector("christian", "m", "m"), Vector("christian")))
    assert(ic(Vector("gabriel", "de", "souza", "p"), Vector("g")))
    assert(ic(Vector("m"), Vector("menglin")))
    assert(!ic(Vector("john", "a"), Vector("j", "b")))
    assert(!ic(Vector("wei"), Vector("wenjie")))

  test("round6 is HALF_EVEN on the decimal form"):
    assertEquals(round6(0.0000005), 0.0)
    assertEquals(round6(0.0000015), 0.000002)
    assertEquals(round6(2.0 / 3.0), 0.666667)
    intercept[IllegalArgumentException](round6(Double.NaN))

  private def wsig(title: String, year: Option[Int], authors: Vector[String]) =
    WorkSignature(
      ref = P4Fixtures.ref("dblp:conf/example/Example2024"),
      refKind = RefKind.DBLP_WORK,
      sourceRecordId = Fixtures.dblpRecord,
      title = title,
      year = year,
      dois = Vector.empty,
      arxivIds = Vector.empty,
      openalexIds = Vector.empty,
      authorDisplayNames = authors
    )

  test("authors.keyLcsRatio [yang|m, zhou|m, pan|l, king|i] vs [yang|m, pan|l, zhou|m, king|i]"):
    assertEquals(
      Similarity.lcsLength(
        Vector("yang|m", "zhou|m", "pan|l", "king|i"),
        Vector("yang|m", "pan|l", "zhou|m", "king|i")
      ),
      3
    )
    val a = wsig("A B", None, Vector("Menglin Yang", "Min Zhou", "Lujia Pan", "Irwin King"))
    val b =
      a.copy(authorDisplayNames = Vector("Menglin Yang", "Lujia Pan", "Min Zhou", "Irwin King"))
    val f = CandidateFeatures.work(a, b)
    assertEquals(f.get("authors.keyLcsRatio"), Some(0.75))
    assertEquals(f.get("authors.keyJaccard"), Some(1.0))
    assertEquals(f.get("authors.firstKeyEqual"), Some(1.0))
    assertEquals(f.get("authors.countAbsDiff"), Some(0.0))

  test("title.tokenJaccard = 4/7 = 0.571429 and title.exactEqual = 0; year.absDiff = 1"):
    val ta = "Graph Neural Processes for Spatio-Temporal Extrapolation"
    val tb = "Graph neural processes for spatiotemporal extrapolation."
    val a = wsig(ta, Some(2023), Vector.empty)
    val b = wsig(tb, Some(2022), Vector.empty)
    val f = CandidateFeatures.work(a, b)
    assertEquals(f.get("title.tokenJaccard"), Some(0.571429))
    assertEquals(f.get("title.exactEqual"), Some(0.0))
    assertEquals(f.get("year.absDiff"), Some(1.0))
    assert(!f.contains("authors.countAbsDiff"), "no authors: author features absent")
    val noYear = CandidateFeatures.work(a, b.copy(year = None))
    assert(!noYear.contains("year.absDiff"), "absent when an input is missing")

  private def rsig(coauthors: Vector[String], team: Option[Int]) =
    P4Fixtures.mentionSignature.copy(
      displayNames = Vector("Menglin Yang"),
      workDoi = None,
      coauthorDisplayNames = coauthors,
      teamSize = team
    )

  test("coauthor.shared / coauthor.jaccard = 3, 0.75; absent when a team is missing"):
    val a = rsig(Vector("Min Zhou", "Lujia Pan", "Irwin King"), Some(4))
    val b = rsig(Vector("Min Zhou", "Lujia Pan", "Irwin King", "Xin Li"), Some(5))
    val f = CandidateFeatures.researcher(a, b, 50)
    assertEquals(f.get("coauthor.shared"), Some(3.0))
    assertEquals(f.get("coauthor.jaccard"), Some(0.75))
    val missing = CandidateFeatures.researcher(a, b.copy(teamSize = None), 50)
    assert(!missing.contains("coauthor.shared") && !missing.contains("coauthor.jaccard"))
    val large = CandidateFeatures.researcher(a, b, 4)
    assert(!large.contains("coauthor.shared"), "team 5 > coauthorContextMaxTeamSize 4")

  test("name features of 'J. Smith' vs 'John Smith'"):
    val a = rsig(Vector.empty, None).copy(displayNames = Vector("J. Smith"))
    val b = a.copy(displayNames = Vector("John Smith"))
    val f = CandidateFeatures.researcher(a, b, 50)
    assertEquals(f.get("name.jw"), Some(0.781429))
    assertEquals(f.get("name.tokenJaccard"), Some(0.333333))
    assertEquals(f.get("name.familyEqual"), Some(1.0))
    assertEquals(f.get("name.initialsCompatible"), Some(1.0))
    assert(!f.contains("name.firstGivenFull"), "'j' has fewer than 2 code points")

  test("identifier and person features; no score, confidence or decision keys"):
    val mention = P4Fixtures.mentionSignature.copy(orcids = Vector("0000-0002-1825-0097"))
    val person = ResearcherSignature.forPerson(P4Fixtures.person).get
    val f = CandidateFeatures.researcher(mention, person, 50)
    assertEquals(f.get("id.orcid.match"), Some(1.0))
    assertEquals(f.get("id.orcid.conflict"), Some(0.0))
    assertEquals(f.get("person.claimsWorkDoi"), Some(1.0))
    assert(!f.contains("work.doiEqual"), "a person has no work DOI")
    assert(!f.contains("affiliation.tokenJaccard"), "always absent in v1")
    assert(f.keySet.subsetOf(CandidateFeatures.ResearcherKeys))
    assert(f.values.forall(v => !v.isNaN && round6(v) == v))

  test("R1: id.dblpPid.conflict = 0 for the URI and the short form of the same pid"):
    val uri = Normalize.dblpPid("https://dblp.org/pid/249/8541-1", "p")._1.value.toVector
    val a = P4Fixtures.mentionSignature.copy(dblpPids = uri)
    val b = P4Fixtures.mentionSignature.copy(
      ref = P4Fixtures.ref("mention:dblp:conf/x/Other#1"),
      workRef = Some(P4Fixtures.ref("dblp:conf/x/Other")),
      dblpPids = Vector("249/8541-1")
    )
    val f = CandidateFeatures.researcher(a, b, 50)
    assertEquals(f.get("id.dblpPid.match"), Some(1.0))
    assertEquals(f.get("id.dblpPid.conflict"), Some(0.0))

  private val kddVenue =
    "Proceedings of the 29th ACM SIGKDD Conference on Knowledge Discovery and Data Mining"

  test("R2: venue.tokenJaccard on significant tokens: 'KDD' = 0.0, 'ACM SIGKDD Conference' = 3/9"):
    def venue(x: String, y: String) =
      val a = wsig("A Title Here", None, Vector.empty).copy(venueText = Some(x))
      CandidateFeatures.work(a, a.copy(venueText = Some(y))).get("venue.tokenJaccard")
    assertEquals(venue(kddVenue, "KDD"), Some(0.0))
    assertEquals(venue(kddVenue, "ACM SIGKDD Conference"), Some(0.333333))

  test("R3: no title.exactEqual or title.jw when a title folds to empty"):
    val a = wsig("???", None, Vector.empty)
    val b = wsig("Graph Neural Processes", None, Vector.empty)
    val f = CandidateFeatures.work(a, b)
    assert(!f.contains("title.exactEqual"))
    assert(!f.contains("title.jw"))

  test("R4: no authors.firstKeyEqual when a first author has no key"):
    val a = wsig("A Title Here", None, Vector("?"))
    val b = wsig("A Title Here", None, Vector("Wei Wang"))
    val f = CandidateFeatures.work(a, b)
    assert(!f.contains("authors.firstKeyEqual"))
    assertEquals(f.get("authors.countAbsDiff"), Some(0.0))

  test("the fixture pair's features equal the hand-derived values"):
    val f = CandidateFeatures.researcher(P4Fixtures.mentionSignature, P4Fixtures.authorSignature, 9)
    assertEquals(f, P4Fixtures.pairFeatures)
