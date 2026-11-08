package scholarchain.core.validation

class NormalizeSuite extends munit.FunSuite:

  private val policy = YearPolicy(minYear = 1900, maxYear = 2027) // test configuration only

  test("title and name keys: NFC, lowercase, punctuation runs to one space, trimmed"):
    assertEquals(
      Normalize.title("  Graph-Based   Collaboration: A Study! "),
      "graph based collaboration a study"
    )
    assertEquals(Normalize.name("Bö Sample"), "bö sample")
    assertEquals(Normalize.name("Bö Sample"), Normalize.name("Bö Sample"))
    assertEquals(Normalize.title("İSTANBUL"), "i̇stanbul", "Locale.ROOT lowercasing")

  test("year: valid value keeps raw text and normalized value"):
    assertEquals(
      Normalize.year(Some(" 2019 "), policy),
      (Some(SourceYear(" 2019 ", Some(2019))), Vector.empty)
    )

  test("year: missing is annotated, never rejected"):
    val (v, f) = Normalize.year(None, policy)
    assertEquals(v, None)
    assertEquals(f.map(_.code), Vector(FindingCode.YEAR_MISSING))
    assert(f.forall(!_.rejects))
    assertEquals(
      Normalize.year(Some("  "), policy)._2.map(_.code),
      Vector(FindingCode.YEAR_MISSING)
    )

  test("year: malformed and implausible values keep the raw text, drop the value, annotate"):
    assertEquals(
      Normalize.year(Some("19x9"), policy),
      (
        Some(SourceYear("19x9")),
        Vector(ValidationFinding.of(FindingCode.YEAR_MALFORMED, "year", "'19x9'"))
      )
    )
    val (v, f) = Normalize.year(Some("2101"), policy)
    assertEquals(v, Some(SourceYear("2101")))
    assertEquals(f.map(_.code), Vector(FindingCode.YEAR_IMPLAUSIBLE))
    assertEquals(
      Normalize.year(Some("1899"), policy)._2.map(_.code),
      Vector(FindingCode.YEAR_IMPLAUSIBLE)
    )
    assertEquals(Normalize.year(Some("1900"), policy)._2, Vector.empty, "bounds are inclusive")

  test("DOI: prefixes stripped, ASCII lowercased; malformed DOIs annotated with raw kept"):
    assertEquals(
      Normalize.doi("https://doi.org/10.1234/ABC.Def")._1,
      SourceText("https://doi.org/10.1234/ABC.Def", Some("10.1234/abc.def"))
    )
    assertEquals(Normalize.doi("DOI:10.1234/x")._1.value, Some("10.1234/x"))
    assertEquals(
      Normalize.doi("10.1234/Ü")._1.value,
      Some("10.1234/Ü"),
      "non-ASCII is not case-folded"
    )
    for bad <- Vector("10.1/x", "10.1234/", "11.1234/x", "doi 10.1234/x", "") do
      val (t, f) = Normalize.doi(bad)
      assertEquals(t, SourceText(bad), bad)
      assertEquals(f.map(_.code), Vector(FindingCode.DOI_MALFORMED), bad)

  test("arXiv and ORCID normalization"):
    assertEquals(Normalize.arxiv("arXiv:2101.01234v2")._1.value, Some("2101.01234v2"))
    assertEquals(Normalize.arxiv("hep-th/9901001")._1.value, Some("hep-th/9901001"))
    assertEquals(Normalize.arxiv("2101.1")._2.map(_.code), Vector(FindingCode.ARXIV_MALFORMED))
    assertEquals(
      Normalize.orcid("https://orcid.org/0000-0002-1694-233x")._1.value,
      Some("0000-0002-1694-233X")
    )
    assertEquals(
      Normalize.orcid("0000-0002-1825-0098")._2.map(_.code),
      Vector(FindingCode.ORCID_MALFORMED)
    )

  test("author list findings: NO_AUTHORS and duplicate names"):
    assertEquals(Normalize.authorList(Vector.empty).map(_.code), Vector(FindingCode.NO_AUTHORS))
    val dup = Normalize.authorList(Vector("a b", "c", "a b"))
    assertEquals(dup.map(_.code), Vector(FindingCode.DUPLICATE_AUTHOR_NAME))
    assert(dup.head.detail.contains("1,3"))
    assertEquals(Normalize.authorList(Vector("a", "b")), Vector.empty)

  test("large team annotation uses the configured threshold"):
    assertEquals(Normalize.teamSize(51, 50).map(_.code), Vector(FindingCode.LARGE_TEAM))
    assertEquals(Normalize.teamSize(50, 50), Vector.empty)

  test("finding details are bounded"):
    val f = ValidationFinding.of(FindingCode.DOI_MALFORMED, "doi", "x" * 1000)
    assertEquals(f.detail.length, ValidationFinding.MaxDetailLength)
