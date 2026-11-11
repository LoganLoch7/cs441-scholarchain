package scholarchain.core.blocking

import scholarchain.core.P4Fixtures
import scholarchain.core.blocking.AffiliationCompat.{Compared, Missing}
import scholarchain.core.blocking.AffiliationMissingSide.{BOTH, LEFT, RIGHT}

/** affiliation-compat-v1 (additive; not part of features-v1 or blocking-v1). */
class AffiliationCompatibilitySuite extends munit.FunSuite:
  import AffiliationCompatibility.{compare, significantTokens, usable}

  private def compared(c: AffiliationCompat): Compared = c match
    case x: Compared => x
    case other       => fail(s"expected Compared, got $other")

  private def best(a: Vector[String], b: Vector[String]): Double =
    compared(compare(a, b)).bestPairJaccard

  test("version id"):
    assertEquals(AffiliationCompatibility.Version, "affiliation-compat-v1")

  test("significant tokens: case, diacritics, punctuation, stop tokens, Latin initials"):
    val zurich = "Dept. of Computer Science, Universität Zürich, Switzerland"
    assertEquals(significantTokens(zurich), Vector("computer", "science", "zurich", "switzerland"))
    assertEquals(significantTokens("King's College London"), Vector("king", "london"))
    val paris = Vector("paris", "1", "pantheon", "sorbonne")
    assertEquals(significantTokens("Université Paris 1 Panthéon-Sorbonne"), paris)
    assertEquals(significantTokens("Łódź University of Technology"), Vector("lodz", "technology"))
    val msr = Vector("microsoft", "redmond", "wa")
    assertEquals(significantTokens("Microsoft Research, Redmond, WA"), msr)

  test("significant tokens: duplicates removed, first occurrence kept"):
    assertEquals(significantTokens("Oxford, Oxford, UK oxford"), Vector("oxford", "uk"))

  test("significant tokens: non-Latin letters are kept, including single ones"):
    assertEquals(significantTokens("清華大學"), Vector("清華大學"))
    assertEquals(significantTokens("学 a"), Vector("学"))

  private val unusable: Vector[String] = Vector(
    "",
    "   ",
    "\t\n",
    "---",
    "., ; ()",
    "University",
    "Dept. of the Institute",
    "Univ.",
    "Universidad de la",
    "A. B. C.",
    "Inc",
    "Lab & Ctr"
  )

  test("blank, punctuation-only, initials-only and stop-token-only strings are not usable"):
    unusable.foreach(s => assertEquals(significantTokens(s), Vector.empty[String], s))
    val expected = Vector(UsableAffiliation(2, "MIT", Vector("mit")))
    assertEquals(usable(Vector("", "University", "MIT", "  ")), expected)

  test("matching affiliations score 1.0"):
    val c = compared(compare(Vector("University of Toronto"), Vector("University of Toronto")))
    assertEquals(c.bestPairJaccard, 1.0)
    assertEquals(c.setJaccard, 1.0)
    assertEquals(c.bestPairs, Vector(AffiliationPair(0, 0, 1.0, Vector("toronto"))))

  test("normalised variants match: case, diacritics, punctuation, word order"):
    val a = Vector("Dept. of Computer Science, Universität Zürich")
    val b = Vector("ZURICH UNIVERSITAT -- computer science department")
    val c = compared(compare(a, b))
    assertEquals(c.bestPairJaccard, 1.0)
    assertEquals(c.setJaccard, 1.0)
    assertEquals(c.bestPairs.map(_.sharedTokens), Vector(Vector("computer", "science", "zurich")))

  test("differing affiliations score 0.0 and are compared (disagreement, not missing)"):
    val c = compared(compare(Vector("University of Toronto"), Vector("Stanford University")))
    assertEquals(c.bestPairJaccard, 0.0)
    assertEquals(c.setJaccard, 0.0)
    assertEquals(c.bestPairs, Vector(AffiliationPair(0, 0, 0.0, Vector.empty)))

  test("partial overlap: Jaccard over significant tokens, rounded to 6 decimals"):
    val a = Vector("Department of Computer Science, Stanford University")
    val b = Vector("Stanford Linear Accelerator Center")
    val c = compared(compare(a, b))
    // {computer, science, stanford} vs {stanford, linear, accelerator}: 1 / 5
    assertEquals(c.bestPairJaccard, 0.2)
    assertEquals(c.bestPairs.map(_.sharedTokens), Vector(Vector("stanford")))
    // {oxford, uk} vs {oxford}: 1 / 2; the initial J is not a token
    assertEquals(best(Vector("Oxford, UK"), Vector("J. Oxford")), 0.5)
    // {a, b, c} vs {a, b}: 2 / 3 for non-Latin single letters
    assertEquals(best(Vector("α β γ"), Vector("β α")), 0.666667)

  test("acronyms are not expanded"):
    assertEquals(best(Vector("MIT"), Vector("Massachusetts Institute of Technology")), 0.0)

  test("one side missing: empty, blank or stop-token-only"):
    assertEquals(compare(Vector.empty, Vector("ETH Zurich")), Missing(LEFT))
    assertEquals(compare(Vector("ETH Zurich"), Vector.empty), Missing(RIGHT))
    assertEquals(compare(Vector("  ", "University"), Vector("ETH Zurich")), Missing(LEFT))
    assertEquals(compare(Vector("ETH Zurich"), Vector("-", "Dept. of the")), Missing(RIGHT))
    assertEquals(compare(Vector("a b c"), Vector("Oxford")), Missing(LEFT))

  test("both sides missing"):
    assertEquals(compare(Vector.empty, Vector.empty), Missing(BOTH))
    assertEquals(compare(Vector(""), Vector("Institute")), Missing(BOTH))

  test("multi-affiliation sides: best pair, set Jaccard, unusable entries keep their indices"):
    val left = Vector("", "Google Research, Zurich", "ETH Zurich, Switzerland")
    val right = Vector("Department of Computer Science, ETH Zürich", "Univ.")
    val c = compared(compare(left, right))
    // {google, zurich} vs {computer, science, eth, zurich} = 1 / 5
    // {eth, zurich, switzerland} vs {computer, science, eth, zurich} = 2 / 5
    assertEquals(c.bestPairJaccard, 0.4)
    assertEquals(c.bestPairs, Vector(AffiliationPair(2, 0, 0.4, Vector("eth", "zurich"))))
    // {google, zurich, eth, switzerland} vs {computer, science, eth, zurich} = 2 / 6
    assertEquals(c.setJaccard, 0.333333)
    assertEquals(c.left.map(_.index), Vector(1, 2))
    assertEquals(c.right.map(_.index), Vector(0))

  test("ties: every best pair is reported, sorted by indices"):
    val c = compared(compare(Vector("Oxford", "Cambridge"), Vector("Cambridge", "Oxford")))
    assertEquals(c.bestPairJaccard, 1.0)
    val expected = Vector(
      AffiliationPair(0, 1, 1.0, Vector("oxford")),
      AffiliationPair(1, 0, 1.0, Vector("cambridge"))
    )
    assertEquals(c.bestPairs, expected)
    assertEquals(c.setJaccard, 1.0)

  private val samples: Vector[Vector[String]] = Vector(
    Vector.empty,
    Vector(""),
    Vector("University"),
    Vector("University of Toronto"),
    Vector("Oxford", "Cambridge"),
    Vector("Cambridge", "Oxford", "MIT"),
    Vector("Dept. of Computer Science, Universität Zürich", "Google Research, Zurich"),
    Vector("ETH Zurich, Switzerland", "", "Stanford University"),
    Vector("清華大學", "Tsinghua University")
  )

  test("symmetry: compare(b, a) == compare(a, b).mirror, and mirror is an involution"):
    for
      a <- samples
      b <- samples
    do
      val ab = compare(a, b)
      assertEquals(compare(b, a), ab.mirror, s"$a / $b")
      assertEquals(ab.mirror.mirror, ab, s"$a / $b")

  test("determinism and range: repeated calls are equal; scores in [0, 1]"):
    for
      a <- samples
      b <- samples
    do
      val first = compare(a, b)
      assertEquals(compare(a.map(identity), b.map(identity)), first)
      first match
        case Compared(top, set, pairs, l, r) =>
          assert(top >= 0.0 && top <= 1.0)
          assert(set >= 0.0 && set <= 1.0)
          assert(pairs.nonEmpty && pairs.forall(_.jaccard == top))
          assert(l.nonEmpty && r.nonEmpty)
        case Missing(_) => ()

  test("features-v1 is unchanged: affiliation.tokenJaccard stays absent with affiliations"):
    val brown = Vector("Brown University")
    val mention = P4Fixtures.mentionSignature.copy(affiliations = brown)
    val person = ResearcherSignature.forPerson(P4Fixtures.person).get.copy(affiliations = brown)
    assertEquals(CandidateFeatures.Version, "features-v1")
    val f = CandidateFeatures.researcher(mention, person, 50)
    assert(!f.contains("affiliation.tokenJaccard"))
    val bare = CandidateFeatures.researcher(
      mention.copy(affiliations = Vector.empty),
      person.copy(affiliations = Vector.empty),
      50
    )
    assertEquals(f, bare)
