package scholarchain.core.validation

import scholarchain.core.enums.IdentifierScheme
import scholarchain.core.id.{OpenAlexId, OpenAlexKind}

/** Phase 4 identifier rules and the finding-detail bound. */
class P4ValidationSuite extends munit.FunSuite:

  test("suspected defect: finding details must not end in half of a surrogate pair"):
    // 255 ASCII characters followed by U+1F600 (one code point, two UTF-16 chars), built from
    // code points so no non-ASCII literal is needed.
    val emoji = new String(Character.toChars(0x1f600))
    assertEquals(emoji.length, 2)
    val detail = "a" * 255 + emoji + "b"
    val bounded = ValidationFinding.of(FindingCode.DOI_MALFORMED, "doi", detail).detail
    assert(bounded.length <= ValidationFinding.MaxDetailLength)
    assert(
      !Character.isHighSurrogate(bounded.last),
      s"detail ends with a lone high surrogate (length ${bounded.length})"
    )
    assertEquals(bounded, "a" * 255, "the split code point is dropped whole")

  test("finding details of ASCII text are still cut at MaxDetailLength"):
    val f = ValidationFinding.of(FindingCode.DOI_MALFORMED, "doi", "x" * 1000)
    assertEquals(f.detail, "x" * 256)

  test("OpenAlex IDs: W/A/I with or without the openalex.org prefix; raw kept when invalid"):
    assertEquals(OpenAlexId.normalize("https://openalex.org/W4378942702"), Some("W4378942702"))
    assertEquals(OpenAlexId.normalize(" HTTP://OPENALEX.ORG/A5025524764 "), Some("A5025524764"))
    assertEquals(OpenAlexId.normalize("I165932596"), Some("I165932596"))
    for bad <- Vector("w123", "W0123", "S123", "W", "W12a", "https://openalex.org/", "") do
      assertEquals(OpenAlexId.normalize(bad), None, bad)
    assertEquals(OpenAlexId.kindOf("A1"), Some(OpenAlexKind.AUTHOR))
    assertEquals(
      Normalize.openAlex("https://openalex.org/I1", Some(OpenAlexKind.WORK), "f"),
      (
        SourceText("https://openalex.org/I1"),
        Vector(
          ValidationFinding(
            FindingCode.OPENALEX_ID_MALFORMED,
            "f",
            "'https://openalex.org/I1' (expected W)"
          )
        )
      )
    )

  test("ROR IDs: prefix stripped, lowercased, check digits verified"):
    // 0abcdef23: '0' + base32 'abcdef' (n = 347485647) + 98 - (n * 100 mod 97) = 23
    assertEquals(Normalize.ror("https://ror.org/0ABCDEF23", "r")._1.value, Some("0abcdef23"))
    assertEquals(Normalize.ror("https://ror.org/01tgyzw49", "r")._1.value, Some("01tgyzw49"))
    assertEquals(Normalize.ror("006maft66", "r")._1.value, Some("006maft66"))
    for bad <- Vector("0abcdef24", "1abcdef23", "0abcdeu23", "0abcdef2", "") do
      val (t, f) = Normalize.ror(bad, "r")
      assertEquals(t, SourceText(bad), bad)
      assertEquals(f.map(_.code), Vector(FindingCode.ORGANIZATION_ID_MALFORMED), bad)

  test("Ringgold IDs: positive decimal numbers; 4617 (ORCID sample) is valid"):
    assertEquals(Normalize.ringgold("4617", "r")._1, SourceText("4617", Some("4617")))
    assertEquals(Normalize.ringgold(" 4617 ", "r")._1.value, Some("4617"))
    for bad <- Vector("04617", "46a7", "", "12345678901") do
      val codes = Normalize.ringgold(bad, "r")._2.map(_.code)
      assertEquals(codes, Vector(FindingCode.ORGANIZATION_ID_MALFORMED), bad)

  test("IdentifierRules: rules per scheme; schemes without a rule are kept as given"):
    assertEquals(
      IdentifierRules.normalize(IdentifierScheme.DOI, "doi:10.1234/X", "f").map(_._1.value),
      Some(Some("10.1234/x"))
    )
    assertEquals(IdentifierRules.normalize(IdentifierScheme.ISSN, "1234-5678", "f"), None)
    assert(IdentifierRules.isNormalized(IdentifierScheme.ORCID, "0000-0002-1825-0097"))
    assert(!IdentifierRules.isNormalized(IdentifierScheme.DOI, "10.1234/X"))
    assertEquals(
      IdentifierRules.check(IdentifierScheme.ROR, "x", Some("x"), "f", Vector.empty).map(_.code),
      Vector(FindingCode.INVARIANT_VIOLATED)
    )
    val annotated = Vector(ValidationFinding.of(FindingCode.ORGANIZATION_ID_MALFORMED, "f", "'x'"))
    val ror = IdentifierRules.check(IdentifierScheme.ROR, "x", None, "f", annotated)
    assertEquals(ror, Vector.empty)
    val issn = IdentifierRules.check(IdentifierScheme.ISSN, "x", Some("y"), "f", Vector.empty)
    assertEquals(issn, Vector.empty, "no core rule: kept as given")

  test("DBLP pids: URI prefix and .html/.xml suffix stripped, case kept, invalid annotated"):
    def pid(raw: String) = Normalize.dblpPid(raw, "p")._1.value
    assertEquals(pid("https://dblp.org/pid/249/8541-1"), Some("249/8541-1"))
    assertEquals(pid("https://dblp.org/pid/k/IrwinKing"), Some("k/IrwinKing"))
    assertEquals(pid("10/2513-6"), Some("10/2513-6"))
    assertEquals(pid(" HTTP://DBLP.ORG/PID/10/2513-6.html "), Some("10/2513-6"))
    assertEquals(pid("https://dblp.org/pid/10/2513-6.xml"), Some("10/2513-6"))
    for bad <- Vector("K/IrwinKing", "249", "249/", "https://dblp.org/PID-x/1/2", "") do
      val (t, f) = Normalize.dblpPid(bad, "p")
      assertEquals(t, SourceText(bad), bad)
      assertEquals(f.map(_.code), Vector(FindingCode.DBLP_PID_MALFORMED), bad)
    val rule = IdentifierRules.normalize(IdentifierScheme.DBLP_PID, "https://dblp.org/pid/1/2", "f")
    assertEquals(rule.map(_._1.value), Some(Some("1/2")))
    assert(IdentifierRules.isNormalized(IdentifierScheme.DBLP_PID, "k/IrwinKing"))
    assert(!IdentifierRules.isNormalized(IdentifierScheme.DBLP_PID, "https://dblp.org/pid/1/2"))

  test("the Phase 4 finding codes and their dispositions"):
    assertEquals(FindingCode.DBLP_PID_MALFORMED.disposition, Disposition.ANNOTATE)
    assertEquals(FindingCode.DUPLICATE_SOURCE_RECORD.disposition, Disposition.REJECT)
    assertEquals(FindingCode.RECORD_TOO_LARGE.disposition, Disposition.REJECT)
    assertEquals(FindingCode.OPENALEX_ID_MALFORMED.disposition, Disposition.ANNOTATE)
    assertEquals(FindingCode.ORGANIZATION_ID_MALFORMED.disposition, Disposition.ANNOTATE)
