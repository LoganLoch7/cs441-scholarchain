package scholarchain.entityresolution.resolve

import scholarchain.core.blocking.{Blocking, CandidateEntityKind}
import scholarchain.core.blocking.CandidateEntityKind.{RESEARCHER, WORK}
import scholarchain.core.enums.{IdentifierScheme, MatchOutcome}
import scholarchain.core.id.OpenAlexKind
import scholarchain.core.model.WorkRecord
import scholarchain.entityresolution.resolve.ErFixtures.*
import scholarchain.entityresolution.review.{GeneratedBy, ReviewFixtures}

/** ER-7 ruling E (p0r6, SPEC.md sections 25.6 and 25.7): OpenAlex work IDs through a supported
  * input path, and name order on SUPPLIED candidate pairs (synthetic decisions; tests only).
  */
class RequiredFeaturesSuite extends munit.FunSuite:
  private val title = "Streaming Graph Sketches."

  private def withOpenAlex(w: WorkRecord, wid: String): WorkRecord =
    w.copy(externalIds =
      w.externalIds :+ ReviewFixtures.ext(
        IdentifierScheme.OPENALEX,
        s"https://openalex.org/$wid",
        w.provenance,
        Some(OpenAlexKind.WORK)
      )
    )

  private val two = Vector("Ada Example" -> Vector.empty, "Bob Sample" -> Vector.empty)

  // ------------------------------------------------------------------ OpenAlex W

  test("ER-7 E: an OpenAlex W ID on a DBLP work (WorkRecord.externalIds) reaches EXACT_ID") {
    // the existing input path: core WorkRecord.externalIds (OPENALEX, W) -> WorkSignature
    // .openalexIds -> a blocking-v1 id-openalex-work IDENTIFIER_GROUP -> the normal resolver
    val dblp = withOpenAlex(work("conf/fix/O1", title, None, two), "W1000000061")
    val oa = oaWork("W1000000061", "Streaming Graph Sketches", None, two)
    val v = verified(Data(Vector(dblp), Vector(oa)))
    assert(v.groups.contains("id-openalex-work:W1000000061"), v.groups.keySet)
    val d = byRefs(Resolver.decide(v, ctx(WORK)), "dblp:conf/fix/O1", "openalex:W1000000061")
    assertEquals(d.pair.generatedBy, GeneratedBy.IDENTIFIER_GROUP)
    assertEquals(d.path, MatchPath.EXACT_ID)
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED, d.decision.rulesFired)
    assertEquals(d.decision.reasonCodes, Vector("OPENALEX_WORK_MATCH"))
    assert(d.decision.rulesFired.contains("group:id-openalex-work:W1000000061"))
    // different W IDs on a supplied candidate pair: an authoritative OpenAlex conflict
    val a = withOpenAlex(work("conf/fix/O2", title, None, two), "W1000000062")
    val b = oaWork("W1000000063", "Streaming Graph Sketches", None, two)
    val c = byRefs(
      decide(
        Data(
          Vector(a),
          Vector(b),
          candidatePairs = Vector("dblp:conf/fix/O2" -> "openalex:W1000000063")
        ),
        ctx(WORK)
      ),
      "dblp:conf/fix/O2",
      "openalex:W1000000063"
    )
    assertEquals(c.decision.decision, MatchOutcome.CONFLICT)
    assert(c.decision.reasonCodes.contains("OPENALEX_WORK_CONFLICT"), c.decision.reasonCodes)
  }

  test("ER-7 E: without a W ID on the DBLP side, blocking never pairs them by OpenAlex ID") {
    // real data: DBLP works carry no OpenAlex ID, so every id-openalex-work group has ONE member
    // (UNIQUE) and yields no pair; only title/name blocks can supply such a pair
    val dblp = work("conf/fix/O3", "Totally Different Topic Here.", None, two)
    val oa = oaWork("W1000000064", "Streaming Graph Sketches", None, two)
    val v = verified(Data(Vector(dblp), Vector(oa)))
    assertEquals(v.groups("id-openalex-work:W1000000064").members.size, 1)
    assertEquals(Resolver.pairs(v, WORK).size, 0)
  }

  // ------------------------------------------------------------------ name order

  private def slotPair(dblpName: String, oaName: String, orcid: Boolean): (Data, String, String) =
    val ids = if orcid then Vector(orcidOf(orcidX)) else Vector.empty
    val oaIds = if orcid then Vector(IdentifierScheme.ORCID -> orcidX) else Vector.empty
    val dblp = work("conf/fix/N1", title, Some("10.1000/n1"), Vector(dblpName -> ids) ++ two)
    val oa = oaWork(
      "W1000000051",
      "Streaming Graph Sketches",
      Some("10.1000/n1"),
      Vector(oaName -> oaIds) ++ two
    )
    val x = "mention:dblp:conf/fix/N1#1"
    val y = "source-author:openalex:W1000000051#1"
    val pairs = if orcid then Vector.empty else Vector(x -> y)
    (Data(Vector(dblp), Vector(oa), candidatePairs = pairs), x, y)

  test("ER-7 E: a swapped name order on a supplied exact-ID pair passes the name guard") {
    val (data, x, y) = slotPair("Wei Zhang", "Zhang Wei", orcid = true)
    val d = byRefs(decide(data, ctx(RESEARCHER)), x, y)
    // features-v1 (recorded unchanged) reads the names as different family names
    assertEquals(d.features.get("name.familyEqual"), Some(0.0))
    assert(d.features.get("name.jw").exists(_ < 0.8), d.features)
    assertEquals(d.path, MatchPath.EXACT_ID)
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED, d.decision.rulesFired)
    assert(!d.decision.reasonCodes.contains("ID_NAME_INCOMPATIBLE"))
    assert(d.decision.rulesFired.contains("name-order:er-name-order-v1:swapped-order"))
    assert(d.decision.rulesFired.contains("er-name:name.familyEqual=1.000000"))
    // control: really different names keep the guard
    val (other, x2, y2) = slotPair("Wei Zhang", "Min Zhou", orcid = true)
    val g = byRefs(decide(other, ctx(RESEARCHER)), x2, y2)
    assertEquals(g.decision.decision, MatchOutcome.UNRESOLVED)
    assert(g.decision.reasonCodes.contains("ID_NAME_INCOMPATIBLE"), g.decision.reasonCodes)
    assert(!g.decision.rulesFired.exists(_.startsWith("name-order:")))
  }

  test("ER-7 E: swapped and comma-form names on a supplied same-slot pair (deterministic rule)") {
    Vector("Zhang Wei" -> "swapped-order", "Zhang, Wei" -> "comma-form").foreach { (oaName, how) =>
      val (data, x, y) = slotPair("Wei Zhang", oaName, orcid = false)
      val d = byRefs(decide(data, ctx(RESEARCHER)), x, y)
      assertEquals(d.pair.generatedBy, GeneratedBy.MATCH_CANDIDATE, "a SUPPLIED candidate pair")
      assertEquals(d.features.get("name.familyEqual"), Some(0.0), oaName)
      assertEquals(d.path, MatchPath.DETERMINISTIC_BIBLIOGRAPHIC, d.decision.rulesFired)
      assertEquals(d.decision.decision, MatchOutcome.ACCEPTED)
      assert(
        d.decision.rulesFired.contains(s"name-order:er-name-order-v1:$how"),
        d.decision.rulesFired
      )
    }
    // a comma form with initials: "Zhang, W." reads "W. Zhang" (compatible initials)
    val (data, x, y) = slotPair("Wei Zhang", "Zhang, W.", orcid = false)
    val d = byRefs(decide(data, ctx(RESEARCHER)), x, y)
    assertEquals(d.decision.decision, MatchOutcome.ACCEPTED, d.decision.rulesFired)
    assert(d.decision.rulesFired.contains("name-order:er-name-order-v1:comma-form"))
  }

  test("ER-7 E: name-order handling is not candidate generation (blocking-v1 is unchanged)") {
    val (data, x, y) = slotPair("Wei Zhang", "Zhang Wei", orcid = false)
    val v = verified(data.copy(candidatePairs = Vector.empty))
    // blocking-v1 gives the two orders no common NAME key (rn, rng, rnc): a swapped pair is
    // generated only through another block (here the same DOI position, rdp) or an identifier
    // group; otherwise it stays a candidate-generation miss (gap G11). p0r6 does not change that.
    val nameKinds = Set("rn", "rng", "rnc")
    def nameKeys(r: String) =
      Blocking.researcherKeys(v.sigs(r).researcher.get).keys.filter(k => nameKinds(k.kind)).toSet
    assert(nameKeys(x).nonEmpty && nameKeys(y).nonEmpty)
    assertEquals(nameKeys(x).intersect(nameKeys(y)), Set.empty)
  }

  test("ER-7 E: NameOrder units: comma forms, suffixes, unchanged names") {
    assertEquals(NameOrder.commaReordered("Zhang, Wei"), "Wei Zhang")
    assertEquals(NameOrder.commaReordered("Smith, John A."), "John A. Smith")
    assertEquals(NameOrder.commaReordered("John Smith, Jr."), "John Smith, Jr.")
    assertEquals(NameOrder.commaReordered("A, B, C"), "A, B, C")
    assertEquals(NameOrder.commaReordered("Wei Zhang"), "Wei Zhang")
    assertEquals(NameOrder.commaReordered(", Wei"), ", Wei")
    // identical names: nothing is reoriented or recorded
    val (data, x, y) = slotPair("Wei Zhang", "Wei Zhang", orcid = false)
    val v = verified(data)
    val f = Map("name.familyEqual" -> 1.0)
    assertEquals(
      NameOrder.effective(v.sigs(x), v.sigs(y), 50, f),
      NameOrder.Effective(f, Vector.empty)
    )
    // works are never reoriented
    val w = v.sigs("dblp:conf/fix/N1")
    assertEquals(NameOrder.effective(w, w, 50, f).rules, Vector.empty)
    assertEquals(CandidateEntityKind.WORK, w.entityKind)
  }
