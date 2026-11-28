package scholarchain.spark.independent

import UpstreamOracle.AffId

/** The independent upstream oracle ([[UpstreamOracle]]) against the pinned vectors of
  * SPEC-P6-UPSTREAM-LINKS Appendix A (computed there by an independent Python reference), and its
  * counterpart, target and outcome rules on hand-built cases. Pure: no Spark session, no core or
  * Spark implementation under test is called.
  */
class UpstreamOracleSuite extends munit.FunSuite:
  private val Er = "run-0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
  private val W = "dblp:conf/example/Example2024"
  private val OA = "openalex:W1234567"
  private val SA = "source-author:openalex:W1234567#1"
  private val R = "orcid:0000-0002-1825-0097"

  test("U1 Appendix A: the three new ID formulas and the two decision IDs") {
    import UpstreamOracle.*
    assertEquals(
      matchDecisionId(W, OA, "er-v1.work", Er),
      "match:v1:5a58e7033a099b8bd74220b98c7233ecde36c8491ec84f8830da3255e9816c38"
    )
    assertEquals(
      matchDecisionId("mention:" + W + "#1", SA, "er-v1.researcher", Er),
      "match:v1:bd0fe2844f04e02fd36e382cf7cdd8b0c01e778ec8635e7b64ae1ca6574615d4"
    )
    assertEquals(
      workLinkId(W, OA, "er-v1.work"),
      "work-link:v1:629edd6c6864585cc41b2bc86435e2390c473db39f8b1d141f2ae7a27a4d949b"
    )
    assertEquals(
      membershipId(R, SA, "er-v1.researcher"),
      "source-ref-membership:v1:ad3bde98fb2f821a3df87d60438d563b67b632bfab1b69df3e670cb330742700"
    )
    assertEquals(
      affiliationId(W, SA, "institution:ror:05dxps055", "enrichment-v1"),
      "authorship-affiliation:v1:ba76d6c9b9bf8c1b5c28de46bc4b20f72d79d4a00f5aacc2dfe84ba8ae4a3ff4"
    )
    assertEquals(
      affiliationId(W, SA, "raw:2", "enrichment-v1"),
      "authorship-affiliation:v1:09263824dbe950f20ec8cc82988dea914ba75cc33b53adf67d72c29057f116db"
    )
    // the researcher is in the membership formula: a moved ref gets a new ID
    assertNotEquals(
      membershipId("orcid:0000-0003-1415-9269", SA, "er-v1.researcher"),
      membershipId(R, SA, "er-v1.researcher")
    )
    assertEquals(sourceAuthorRef(OA, 1), SA)
    assertEquals(
      camel("ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE"),
      "AcceptedCounterpartUnresolvedInCore"
    )
  }

  test("U3 counterpart rule: JOINED only for the same researcher; never by a pair decision alone") {
    import UpstreamOracle.*
    // well-formed issued researcher IDs (sc-researcher:v1:<hex64>)
    val r1 = Fixtures.scId(1)
    val r2 = Fixtures.scId(2)
    val mentionOwner = Map("mention:dblp:x#1" -> r1, "mention:dblp:x#2" -> r2)
    val membership =
      Map("source-author:openalex:W1#1" -> r1, "orcid-record:0000-0002-1825-0097" -> r2)
    val issued = Set(r1, r2)
    def out(decision: String, counterpart: String) =
      counterpartOutcome(
        decision,
        r1,
        counterpart,
        lookup(counterpart, mentionOwner, membership, issued)
      )
    assertEquals(out("ACCEPTED", "source-author:openalex:W1#1"), "JOINED")
    assertEquals(out("ACCEPTED", "mention:dblp:x#1"), "JOINED")
    assertEquals(out("ACCEPTED", r1), "JOINED")
    assertEquals(out("ACCEPTED", r2), "NOT_JOINED_DIFFERENT_RESEARCHER")
    // a malformed researcher ID (wrong digest length, or no namespace) is INVALID_COUNTERPART
    assertEquals(out("ACCEPTED", "sc-researcher:v1:abc"), "INVALID_COUNTERPART")
    assertEquals(out("ACCEPTED", "r1"), "INVALID_COUNTERPART")
    assertEquals(
      out("ACCEPTED", "orcid-record:0000-0002-1825-0097"),
      "NOT_JOINED_DIFFERENT_RESEARCHER"
    )
    assertEquals(out("ACCEPTED", "mention:dblp:x#2"), "NOT_JOINED_DIFFERENT_RESEARCHER")
    // a well-formed ref without membership stays unresolved (an ACCEPTED pair alone never joins)
    assertEquals(
      out("ACCEPTED", "source-author:openalex:W9#3"),
      "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE"
    )
    assertEquals(out("CONFLICT", "source-author:openalex:W1#1"), "CONFLICTING")
    assertEquals(out("REJECTED", "source-author:openalex:W1#1"), "NOT_LINKED_OTHER_DECISION")
    assertEquals(out("UNRESOLVED", "mention:dblp:x#1"), "NOT_LINKED_OTHER_DECISION")
    assertEquals(out("ACCEPTED", "mention:not-a-mention"), "INVALID_COUNTERPART")
    // the prefix never decides: an unissued, well-formed researcher ID is not resolvable
    assertEquals(lookup("orcid:0000-0003-1415-9269", mentionOwner, membership, issued), None)
  }

  test("U4 affiliation targets: identifiers only; raw strings never name-matched") {
    import UpstreamOracle.*
    val rorOf = Map("I27837315" -> "00jmfr291")
    // OpenAlex ID with an institution ROR -> ROR; without -> openalex; listed ROR; skipped ones
    val (ts, skipped) = targets(
      Vector(
        AffId("OPENALEX", Some("I27837315")),
        AffId("OPENALEX", Some("I999")),
        AffId("ROR", Some("00jmfr291")),
        AffId("ROR", None),
        AffId("OPENALEX", Some("W123")),
        AffId("RINGGOLD", Some("4617"))
      ),
      rorOf
    )
    assertEquals(ts, Vector("institution:openalex:I999", "institution:ror:00jmfr291"))
    assertEquals(skipped, 3)
    // identifier targets exist: raw strings are not emitted
    assertEquals(
      affiliationRows(Vector(AffId("ROR", Some("05dxps055"))), Vector("Univ X"), rorOf),
      Left(Vector("institution:ror:05dxps055"))
    )
    // no identifier: every non-blank raw string, 1-based index, even when it equals an
    // institution's name exactly (never name-matched)
    val institutionName = "Synthetic Hub Institute X"
    assertEquals(
      affiliationRows(Vector(AffId("ROR", None)), Vector(institutionName, " ", "Dept Y"), rorOf),
      Right(Vector(1 -> institutionName, 3 -> "Dept Y"))
    )
    // nothing at all: no row (NO_AFFILIATION_DATA)
    assertEquals(affiliationRows(Vector.empty, Vector(""), rorOf), Right(Vector.empty))
  }

  test("U6 raw-string rule (c13): validity, reasons, original indices, six-way outcome") {
    import UpstreamOracle.*
    val none = Map.empty[String, String]
    // validity and reasons, boundaries included
    assertEquals(rawReasons("Dept A"), Vector())
    assertEquals(rawReasons(""), Vector("BLANK"))
    assertEquals(rawReasons(" \t "), Vector("BLANK", "CONTROL_CHARACTER"))
    assertEquals(rawReasons("   "), Vector("BLANK"))
    assertEquals(rawReasons("\r\n"), Vector("BLANK", "CONTROL_CHARACTER"))
    assertEquals(rawReasons("a\u0096b"), Vector("CONTROL_CHARACTER"))
    assertEquals(rawReasons("\u007f"), Vector("CONTROL_CHARACTER"))
    assertEquals(rawReasons("\u009f"), Vector("CONTROL_CHARACTER"))
    assertEquals(rawReasons(" "), Vector()) // NBSP: not whitespace, not a control unit
    assertEquals(rawReasons("x" * 2048), Vector())
    assertEquals(rawReasons("x" * 2049), Vector("TOO_LONG"))
    assertEquals(rawReasons("😀" * 1024), Vector()) // 2048 UTF-16 units
    assertEquals(rawReasons("😀" * 1025), Vector("TOO_LONG")) // 1025 code points
    assertEquals(rawReasons("q" * 2048 + "\u0000"), Vector("TOO_LONG", "CONTROL_CHARACTER"))
    // the independent control predicate agrees with the JDK definition on every char
    (0 to 0xffff).foreach(c =>
      assertEquals(isControlUnit(c.toChar), Character.isISOControl(c.toChar), c.toString)
    )
    // outcomes and original indices
    val mixed = authorship(Vector(), Vector("A", "", "\r", "  B  ", "y" * 2049), none)
    assertEquals(mixed.outcome, "UNMATCHED_RAW_STRING_ONLY")
    assertEquals(mixed.raw, Vector(1 -> "A", 4 -> "  B  "))
    assertEquals(
      mixed.excluded,
      Vector(
        2 -> Vector("BLANK"),
        3 -> Vector("BLANK", "CONTROL_CHARACTER"),
        5 -> Vector("TOO_LONG")
      )
    )
    val onlyInvalid = authorship(Vector(), Vector("", "x\ny"), none)
    assertEquals(onlyInvalid.outcome, "ONLY_INVALID_RAW_STRINGS")
    assertEquals(onlyInvalid.raw, Vector())
    assertEquals(authorship(Vector(), Vector("", "\r\n"), none).outcome, "NO_AFFILIATION_DATA")
    assertEquals(authorship(Vector(), Vector(), none).outcome, "NO_AFFILIATION_DATA")
    // identifier targets: raw strings are not candidates, nothing excluded
    val ided = authorship(Vector(AffId("ROR", Some("05dxps055"))), Vector("\u0096", ""), none)
    assertEquals(ided.outcome, "MATCHED_BY_IDENTIFIER")
    assertEquals(ided.excluded, Vector())
    // only skipped identifiers: the raw rule decides
    val skipped = authorship(Vector(AffId("ROR", None)), Vector("\u0096"), none)
    assertEquals(skipped.outcome, "ONLY_INVALID_RAW_STRINGS")
    assertEquals(skipped.excluded, Vector(1 -> Vector("CONTROL_CHARACTER")))
    // counters: strings per reason (a string with two reasons adds 1 to each), authorships
    val (total, byReason, withExcluded) = exclusionCounts(Vector(mixed, onlyInvalid, ided))
    assertEquals(total, 5L)
    assertEquals(
      byReason,
      Map("BLANK" -> 3L, "TOO_LONG" -> 1L, "CONTROL_CHARACTER" -> 2L, "UNCLASSIFIED" -> 0L)
    )
    assertEquals(withExcluded, 2L)
    assertEquals(AffiliationOutcomes.size, 6)
  }

  test("U5 ref outcome precedence and fail-closed cases") {
    import UpstreamOracle.*
    assertEquals(classify(1, 1, 2, 1), Right("LINKED"))
    assertEquals(classify(0, 1, 2, 1), Right("CLUSTER_CONSTRAINT_BLOCKED"))
    assertEquals(classify(0, 0, 2, 1), Right("AMBIGUOUS"))
    assertEquals(classify(0, 0, 0, 1), Right("CONFLICTING"))
    assertEquals(classify(0, 0, 1, 1), Right("CONFLICTING"))
    assertEquals(classify(0, 0, 0, 0), Right("UNMATCHED"))
    assert(classify(2, 0, 0, 0).isLeft)
    assert(classify(0, 0, 1, 0).isLeft)
  }
