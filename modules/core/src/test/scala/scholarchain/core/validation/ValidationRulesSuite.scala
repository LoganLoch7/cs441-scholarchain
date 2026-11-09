package scholarchain.core.validation

import scholarchain.core.Fixtures
import scholarchain.core.json.Wire
import scholarchain.core.model.{CoauthorEdge, MatchDecision, WorkRecord}
import scholarchain.core.time.TimeWindow

/** The six README:1081 validation rules, one test group per rule. */
class ValidationRulesSuite extends munit.FunSuite:

  private def decodeCodes[T](line: String)(using c: scholarchain.core.json.RecordCodec[T]) =
    Wire.decode[T](line).left.map(_.map(_.code))

  private def withoutKey(line: String, key: String): String =
    val obj = ujson.read(line).obj
    obj.remove(key)
    ujson.write(obj)

  test("rule 1: missing provenance is rejected (absent key and null)"):
    val line = Fixtures.golden("work-v1")
    assertEquals(
      decodeCodes[WorkRecord](withoutKey(line, "provenance")),
      Left(Vector(FindingCode.MISSING_PROVENANCE))
    )
    val nulled = ujson.read(line).obj
    nulled("provenance") = ujson.Null
    assertEquals(
      decodeCodes[WorkRecord](ujson.write(nulled)),
      Left(Vector(FindingCode.MISSING_PROVENANCE))
    )

  test("rule 1: incomplete provenance is rejected"):
    val p = Fixtures.dblpProvenance.copy(snapshot = None)
    val codes = WorkRecord.validate(Fixtures.work.copy(provenance = p)).map(_.code)
    assert(codes.contains(FindingCode.PROVENANCE_INCOMPLETE))
    val derived = Fixtures.derivedProvenance.copy(inputRunIds = Vector.empty)
    assert(
      CoauthorEdge
        .validate(Fixtures.edge.copy(provenance = derived))
        .map(_.code)
        .contains(FindingCode.PROVENANCE_INCOMPLETE)
    )

  test("rule 2: confidence must be finite and within [0, 1]"):
    def codes(c: Double) = MatchDecision.validate(Fixtures.matchDecision.copy(confidence = c))
    assertEquals(codes(0.0), Vector.empty)
    assertEquals(codes(1.0), Vector.empty)
    for bad <- Vector(-0.01, 1.01, Double.NaN, Double.PositiveInfinity, Double.NegativeInfinity) do
      assertEquals(codes(bad).map(_.code), Vector(FindingCode.CONFIDENCE_OUT_OF_RANGE), s"$bad")

  test("rule 3: unsupported, missing or non-string schema versions are rejected"):
    val line = Fixtures.golden("work-v1")
    val v2 = line.replace("\"schemaVersion\":\"work-v1\"", "\"schemaVersion\":\"work-v2\"")
    assertEquals(decodeCodes[WorkRecord](v2), Left(Vector(FindingCode.UNSUPPORTED_SCHEMA_VERSION)))
    val other =
      line.replace("\"schemaVersion\":\"work-v1\"", "\"schemaVersion\":\"coauthor-edge-v1\"")
    assertEquals(
      decodeCodes[WorkRecord](other),
      Left(Vector(FindingCode.UNSUPPORTED_SCHEMA_VERSION))
    )
    assertEquals(
      decodeCodes[WorkRecord](withoutKey(line, "schemaVersion")),
      Left(Vector(FindingCode.UNSUPPORTED_SCHEMA_VERSION))
    )
    val numeric = line.replace("\"schemaVersion\":\"work-v1\"", "\"schemaVersion\":1")
    assertEquals(
      decodeCodes[WorkRecord](numeric),
      Left(Vector(FindingCode.UNSUPPORTED_SCHEMA_VERSION))
    )

  test("rule 4: malformed stable IDs on the wire are rejected with MALFORMED_STABLE_ID"):
    val line = Fixtures.golden("coauthor-edge-v1")
    val badOrcid = line.replace("orcid:0000-0002-1825-0097", "orcid:0000-0002-1825-0098")
    assertEquals(
      decodeCodes[CoauthorEdge](badOrcid),
      Left(Vector(FindingCode.MALFORMED_STABLE_ID))
    )
    val badEdgeId = line.replace("coauthor:v1:c116", "coauthor:v1:C116")
    assertEquals(
      decodeCodes[CoauthorEdge](badEdgeId),
      Left(Vector(FindingCode.MALFORMED_STABLE_ID))
    )
    val wrongDigest = line.replace("coauthor:v1:c116", "coauthor:v1:d116")
    assertEquals(
      decodeCodes[CoauthorEdge](wrongDigest),
      Left(Vector(FindingCode.MALFORMED_STABLE_ID)),
      "a well-formed ID that does not match its formula is rejected too"
    )
    val workLine = Fixtures.golden("work-v1")
    assertEquals(
      decodeCodes[WorkRecord](workLine.replace("\"runId\":\"run-3f1c", "\"runId\":\"run-3F1C")),
      Left(Vector(FindingCode.MALFORMED_STABLE_ID))
    )

  test("rule 5: undirected pairs out of canonical order are rejected on the wire"):
    val line = Fixtures.golden("coauthor-edge-v1")
    val obj = ujson.read(line).obj
    val a = obj("researcherA")
    obj("researcherA") = obj("researcherB")
    obj("researcherB") = a
    assertEquals(
      decodeCodes[CoauthorEdge](ujson.write(obj)),
      Left(Vector(FindingCode.PAIR_ORDER_INVALID))
    )

  test("rule 6: a time window whose start year exceeds its end year is rejected"):
    assertEquals(
      TimeWindow.validate(TimeWindow(2010, 2005), "w").map(_.code),
      Vector(
        FindingCode.TIME_WINDOW_INVERTED
      )
    )
    assertEquals(TimeWindow.validate(TimeWindow(2005, 2005), "w"), Vector.empty)
    assert(TimeWindow.of(2010, 2005).isLeft)
    val line = Fixtures.golden("coauthor-edge-v1")
    val inverted =
      line.replace("\"startYear\":2015,\"endYear\":2026", "\"startYear\":2027,\"endYear\":2026")
    assert(
      decodeCodes[CoauthorEdge](inverted).left.exists(_.contains(FindingCode.TIME_WINDOW_INVERTED))
    )

  test("the finding-code strings and their dispositions are pinned (hadoop counters use them)"):
    val reject = FindingCode.values.filter(_.disposition == Disposition.REJECT).map(_.toString)
    val annotate = FindingCode.values.filter(_.disposition == Disposition.ANNOTATE).map(_.toString)
    assertEquals(
      reject.toVector,
      Vector(
        "UNPARSEABLE_RECORD",
        "UNSUPPORTED_SCHEMA_VERSION",
        "MISSING_PROVENANCE",
        "PROVENANCE_INCOMPLETE",
        "MALFORMED_STABLE_ID",
        "UNKNOWN_ENUM_VALUE",
        "CONFIDENCE_OUT_OF_RANGE",
        "PAIR_ORDER_INVALID",
        "SELF_PAIR",
        "TIME_WINDOW_INVERTED",
        "INVARIANT_VIOLATED",
        "MISSING_SOURCE_ID",
        "MISSING_TITLE",
        "AUTHOR_SEQUENCE_CORRUPT",
        "NULL_VALUE",
        "DUPLICATE_KEY",
        "DUPLICATE_SOURCE_RECORD",
        "RECORD_TOO_LARGE"
      )
    )
    assertEquals(
      annotate.toVector,
      Vector(
        "YEAR_MISSING",
        "YEAR_MALFORMED",
        "YEAR_IMPLAUSIBLE",
        "DOI_MALFORMED",
        "ARXIV_MALFORMED",
        "ORCID_MALFORMED",
        "NO_AUTHORS",
        "DUPLICATE_AUTHOR_NAME",
        "LARGE_TEAM",
        "OPENALEX_ID_MALFORMED",
        "ORGANIZATION_ID_MALFORMED",
        "DBLP_PID_MALFORMED"
      )
    )
