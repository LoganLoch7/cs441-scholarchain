package scholarchain.core.p6

import scholarchain.core.Fixtures.{dblpProvenance, right}
import scholarchain.core.P6Fixtures.{ref, sparkProvenance}
import scholarchain.core.UpstreamFixtures.{affiliationPolicy, membership, RawAffiliationVector}
import scholarchain.core.UpstreamFixtures.workLink
import scholarchain.core.enums.{AffiliationOutcome, IdentifierScheme, RawAffiliationExclusion}
import scholarchain.core.id.AuthorshipAffiliationId
import scholarchain.core.model.{AuthorshipAffiliation, ExternalIdentifier, SourceAuthor}
import scholarchain.core.model.SourceRefMembership
import scholarchain.core.validation.{Normalize, ValidationFinding}

/** Phase 6 (HA35): raw affiliation strings are selected by the authorship-affiliation-v1
  * `rawAffiliation` rule itself (`AuthorshipAffiliation.rawAffiliationFindings`). Valid strings
  * keep their original 1-based index and exact text; failing strings are excluded with diagnostic
  * reasons; an authorship with only invalid non-blank strings gets ONLY_INVALID_RAW_STRINGS.
  */
class RawAffiliationSelectionSuite extends munit.FunSuite:
  import AuthorshipAffiliation.{ExcludedRawAffiliation, Target, Targets}
  import RawAffiliationExclusion.{BLANK, CONTROL_CHARACTER, TOO_LONG, UNCLASSIFIED}

  private val Max = AuthorshipAffiliation.MaxRawAffiliationLength
  private val rorOf: String => Option[String] = Map("I27837315" -> "05dxps055").get

  private def ext(scheme: IdentifierScheme, raw: String, normalized: Option[String]) =
    ExternalIdentifier(scheme, raw, normalized, dblpProvenance)
  private def authorWith(affs: Vector[ExternalIdentifier], raw: Vector[String]) =
    SourceAuthor(1, "Ada Example", Normalize.name("Ada Example"), Vector.empty, affs, raw)
  private def rawOnly(raw: String*): Targets =
    AuthorshipAffiliation.targetsFor(authorWith(Vector.empty, raw.toVector), rorOf)
  private def excludedAt(i: Int, reasons: RawAffiliationExclusion*) =
    ExcludedRawAffiliation(i, reasons.toVector)
  private def reasonsOf(s: String) = AuthorshipAffiliation.rawAffiliationExclusions(s)
  private def findingsOf(s: String) = AuthorshipAffiliation.rawAffiliationFindings(s)
  private def buildRaw(t: Target, m: Option[SourceRefMembership] = None) =
    right(AuthorshipAffiliation.build(workLink, 1, m, t, affiliationPolicy, sparkProvenance))
  private def ch(c: Int): String = c.toChar.toString

  /** U+1D400: one code point, two UTF-16 code units. */
  private val supplementary = new String(Character.toChars(0x1d400))

  private val boundary: Vector[String] = Vector(
    "",
    " ",
    "   ",
    "\t",
    ch(0xa0),
    ch(0x2003),
    ch(0x3000),
    " " + ch(0x2003) + ch(0x3000) + " ",
    "Example University",
    "\r",
    "\n",
    "\r\n",
    "Dept. A\rB",
    "Dept. A\nB",
    "Dept. A\r\nB",
    "Dept.\tA",
    "Uni" + ch(0x96) + "B",
    "Uni" + ch(0x7f) + "B",
    ch(0),
    "Uni" + ch(0x9f) + "B",
    "Uni" + ch(0xa0) + "B",
    "a" * (Max - 1),
    "a" * Max,
    "a" * (Max + 1),
    "a" * (Max - 2) + supplementary,
    "a" * (Max - 1) + supplementary,
    "\n" * (Max + 1),
    " " * (Max + 1),
    "\n" + "a" * Max,
    ch(0xd800),
    ch(0xdc00),
    "a" + ch(0xd800) + "b",
    supplementary
  )

  /** Boundary set plus every char U+0000..U+00FF (alone, inside text, between spaces), surrogates,
    * non-ASCII spaces and separators, and lengths 0, 1, 2047, 2048, 2049 of several characters.
    */
  private val corpus: Vector[String] =
    val surrogates = Vector(0xd800, 0xdbff, 0xdc00, 0xdfff)
    val spaces = Vector(0x1680, 0x2003, 0x2028, 0x2029, 0x200b, 0x3000, 0xfeff)
    val codes = (0x0000 to 0x00ff).toVector ++ surrogates ++ spaces
    val lengths =
      for
        c <- Vector("a", " ", "\n", ch(0x96), ch(0xa0), ch(0x2003))
        n <- Vector(0, 1, Max - 1, Max, Max + 1)
      yield c * n
    val supplementaryLengths =
      Vector(Max - 3, Max - 2, Max - 1, Max).map(n => "a" * n + supplementary)
    Vector(
      boundary,
      codes.map(ch),
      codes.map(c => "a" + ch(c) + "b"),
      codes.map(c => " " + ch(c) + " "),
      lengths,
      supplementaryLengths
    ).flatten

  /** Independent statement of the rule (not using core): reasons a string is rejected for. */
  private def oracleReasons(s: String): Set[RawAffiliationExclusion] =
    val blank = s.codePoints.allMatch(cp => Character.isWhitespace(cp))
    val tooLong = s.length > 2048
    val control = s.exists(c => c.toInt <= 0x1f || (c.toInt >= 0x7f && c.toInt <= 0x9f))
    Set(BLANK -> blank, TOO_LONG -> tooLong, CONTROL_CHARACTER -> control).collect {
      case (r, true) => r
    }

  test("rule: rawAffiliationFindings is exactly what validate applies to rawAffiliation"):
    corpus.zipWithIndex.foreach { (s, i) =>
      val row = buildRaw(Target.RawOnly(1, s))
      assertEquals(AuthorshipAffiliation.validate(row), findingsOf(s), s"corpus #$i")
    }

  test("reasons: empty exactly when rawAffiliationFindings is empty (boundary set and corpus)"):
    corpus.zipWithIndex.foreach { (s, i) =>
      val fs = findingsOf(s)
      val rs = reasonsOf(s)
      assert(fs.forall(_.rejects), s"corpus #$i")
      assertEquals(rs.isEmpty, fs.isEmpty, s"corpus #$i")
      assertEquals(AuthorshipAffiliation.isValidRawAffiliation(s), fs.isEmpty, s"corpus #$i")
      assertEquals(rs.toSet, oracleReasons(s), s"corpus #$i")
      assert(!rs.contains(UNCLASSIFIED), s"corpus #$i")
      assertEquals(rs, rs.distinct.sortBy(_.ordinal), s"corpus #$i")
    }
    // the corpus exercises every outcome of the rule
    val all = corpus.flatMap(reasonsOf).toSet
    assertEquals(all, Set(BLANK, TOO_LONG, CONTROL_CHARACTER))
    assert(corpus.exists(AuthorshipAffiliation.isValidRawAffiliation))

  test("reasons: blank, whitespace-only, CR, LF, CRLF, tab, U+0096, U+007F, length boundaries"):
    def check(s: String, expected: RawAffiliationExclusion*)(using munit.Location): Unit =
      assertEquals(reasonsOf(s), expected.toVector, s.take(40))
      assertEquals(findingsOf(s).isEmpty, expected.isEmpty, s.take(40))
    check("Example University")
    check("", BLANK)
    check("   ", BLANK)
    check(ch(0x2003) + ch(0x3000), BLANK) // non-ASCII spaces (Character.isWhitespace)
    check(ch(0xa0)) // NO-BREAK SPACE is not whitespace for Java: valid, as before
    check("Dept. A\rB", CONTROL_CHARACTER)
    check("Dept. A\nB", CONTROL_CHARACTER)
    check("Dept. A\r\nB", CONTROL_CHARACTER)
    check("Dept.\tA", CONTROL_CHARACTER)
    check("Uni" + ch(0x96) + "B", CONTROL_CHARACTER)
    check("Uni" + ch(0x7f) + "B", CONTROL_CHARACTER)
    check("Uni" + ch(0x9f) + "B", CONTROL_CHARACTER)
    check("\r\n", BLANK, CONTROL_CHARACTER)
    check("\t", BLANK, CONTROL_CHARACTER)
    check("a" * (Max - 1))
    check("a" * Max)
    check("a" * (Max + 1), TOO_LONG)
    // a supplementary character counts 2 UTF-16 code units
    assertEquals(("a" * (Max - 2) + supplementary).length, Max)
    check("a" * (Max - 2) + supplementary)
    check("a" * (Max - 1) + supplementary, TOO_LONG)
    // several reasons for one string
    check("\n" + "a" * Max, TOO_LONG, CONTROL_CHARACTER)
    check("\n" * (Max + 1), BLANK, TOO_LONG, CONTROL_CHARACTER)

  test("selection: mixed strings keep original indices, exact text and IDs; invalid excluded"):
    val valid2 = "Example University"
    val valid5 = " Dept. B " // surrounding spaces are part of the string as given
    val t = rawOnly(
      "Dept. A\r\nB",
      valid2,
      "  ",
      "Uni" + ch(0x96) + "B",
      valid5,
      "x" * (Max + 1)
    )
    assertEquals(t.outcome, AffiliationOutcome.UNMATCHED_RAW_STRING_ONLY)
    assertEquals(t.targets, Vector(Target.RawOnly(2, valid2), Target.RawOnly(5, valid5)))
    assertEquals(t.skippedIdentifiers, 0)
    assertEquals(
      t.excludedRawAffiliations,
      Vector(
        excludedAt(1, CONTROL_CHARACTER),
        excludedAt(3, BLANK),
        excludedAt(4, CONTROL_CHARACTER),
        excludedAt(6, TOO_LONG)
      )
    )
    // index 2 keeps the affiliationId of the pre-c13 fixture; the researcher is kept
    val row2 = buildRaw(t.targets(0), Some(membership))
    assertEquals(row2.affiliationId.value, RawAffiliationVector)
    assertEquals(row2.rawAffiliationIndex, Some(2))
    assertEquals(row2.rawAffiliation, Some(valid2))
    assertEquals(row2.researcherId, Some(membership.researcherId))
    assertEquals(AuthorshipAffiliation.validate(row2), Vector.empty[ValidationFinding])
    val row5 = buildRaw(t.targets(1))
    assertEquals(row5.rawAffiliationIndex, Some(5))
    assertEquals(row5.rawAffiliation, Some(valid5))
    assertEquals(
      row5.affiliationId,
      AuthorshipAffiliationId.of(
        workLink.workId,
        row5.sourceAuthorRef,
        AuthorshipAffiliationId.rawTargetKey(5),
        affiliationPolicy
      )
    )
    assertEquals(AuthorshipAffiliation.validate(row5), Vector.empty[ValidationFinding])

  test("selection: only invalid non-blank strings -> ONLY_INVALID_RAW_STRINGS, no target"):
    assertEquals(
      rawOnly("Dept. A\rB", "  ", "x" * (Max + 1)),
      Targets(
        AffiliationOutcome.ONLY_INVALID_RAW_STRINGS,
        Vector.empty,
        0,
        Vector(excludedAt(1, CONTROL_CHARACTER), excludedAt(2, BLANK), excludedAt(3, TOO_LONG))
      )
    )
    assertEquals(
      rawOnly("Uni" + ch(0x96) + "B"),
      Targets(
        AffiliationOutcome.ONLY_INVALID_RAW_STRINGS,
        Vector.empty,
        0,
        Vector(excludedAt(1, CONTROL_CHARACTER))
      )
    )
    // skipped identifiers are still reported
    val skippedOnly = AuthorshipAffiliation.targetsFor(
      authorWith(Vector(ext(IdentifierScheme.ROR, "not-a-ror", None)), Vector("a\nb")),
      rorOf
    )
    assertEquals(
      skippedOnly,
      Targets(
        AffiliationOutcome.ONLY_INVALID_RAW_STRINGS,
        Vector.empty,
        1,
        Vector(excludedAt(1, CONTROL_CHARACTER))
      )
    )

  test("selection: only blank strings or none -> NO_AFFILIATION_DATA; blanks excluded (BLANK)"):
    assertEquals(
      rawOnly("", " ", "\r\n", ch(0x2003)),
      Targets(
        AffiliationOutcome.NO_AFFILIATION_DATA,
        Vector.empty,
        0,
        Vector(
          excludedAt(1, BLANK),
          excludedAt(2, BLANK),
          excludedAt(3, BLANK, CONTROL_CHARACTER),
          excludedAt(4, BLANK)
        )
      )
    )
    assertEquals(rawOnly(), Targets(AffiliationOutcome.NO_AFFILIATION_DATA, Vector.empty, 0))

  test("selection: with identifier targets, raw strings are not candidates (none excluded)"):
    val t = AuthorshipAffiliation.targetsFor(
      authorWith(
        Vector(ext(IdentifierScheme.ROR, "https://ror.org/05dxps055", Some("05dxps055"))),
        Vector("Dept. A\rB", " ", "x" * (Max + 1), "Example University")
      ),
      rorOf
    )
    assertEquals(
      t,
      Targets(
        AffiliationOutcome.MATCHED_BY_IDENTIFIER,
        Vector(Target.Identified(ref("institution:ror:05dxps055"), IdentifierScheme.ROR)),
        0,
        Vector.empty
      )
    )

  test("selection: valid inputs are unchanged (same targets, nothing excluded)"):
    assertEquals(
      rawOnly("Example University"),
      Targets(
        AffiliationOutcome.UNMATCHED_RAW_STRING_ONLY,
        Vector(Target.RawOnly(1, "Example University")),
        0
      )
    )
    assertEquals(
      rawOnly("Dept. A", ch(0xa0) + "Dept. B"),
      Targets(
        AffiliationOutcome.UNMATCHED_RAW_STRING_ONLY,
        Vector(Target.RawOnly(1, "Dept. A"), Target.RawOnly(2, ch(0xa0) + "Dept. B")),
        0
      )
    )

  test("property: every selected target passes validate after build (one authorship per string)"):
    corpus.zipWithIndex.foreach { (s, i) =>
      val t = rawOnly(s)
      if AuthorshipAffiliation.isValidRawAffiliation(s) then
        assertEquals(
          t,
          Targets(AffiliationOutcome.UNMATCHED_RAW_STRING_ONLY, Vector(Target.RawOnly(1, s)), 0),
          s"corpus #$i"
        )
        val row = buildRaw(t.targets(0))
        assertEquals(row.rawAffiliation, Some(s), s"corpus #$i")
        assertEquals(
          AuthorshipAffiliation.validate(row),
          Vector.empty[ValidationFinding],
          s"corpus #$i"
        )
      else
        val outcome =
          if s.isBlank then AffiliationOutcome.NO_AFFILIATION_DATA
          else AffiliationOutcome.ONLY_INVALID_RAW_STRINGS
        assertEquals(
          t,
          Targets(outcome, Vector.empty, 0, Vector(excludedAt(1, reasonsOf(s)*))),
          s"corpus #$i"
        )
    }

  test("property: one authorship with the whole corpus partitions the source indices"):
    val t = rawOnly(corpus*)
    assertEquals(t.outcome, AffiliationOutcome.UNMATCHED_RAW_STRING_ONLY)
    val raws = t.targets.map {
      case Target.RawOnly(i, s) => (i, s)
      case other                => fail(s"unexpected target $other")
    }
    assertEquals(
      (raws.map(_._1) ++ t.excludedRawAffiliations.map(_.sourceIndex)).sorted,
      (1 to corpus.size).toVector
    )
    val rows = raws.map { (i, s) =>
      assertEquals(s, corpus(i - 1))
      val row = buildRaw(Target.RawOnly(i, s))
      assertEquals(AuthorshipAffiliation.validate(row), Vector.empty[ValidationFinding], s"#$i")
      row
    }
    assertEquals(AuthorshipAffiliation.checkTable(rows), Vector.empty[ValidationFinding])
    t.excludedRawAffiliations.foreach { e =>
      assert(e.reasons.nonEmpty, s"#${e.sourceIndex}")
      assertEquals(e.reasons, reasonsOf(corpus(e.sourceIndex - 1)), s"#${e.sourceIndex}")
      assert(!AuthorshipAffiliation.isValidRawAffiliation(corpus(e.sourceIndex - 1)))
    }
