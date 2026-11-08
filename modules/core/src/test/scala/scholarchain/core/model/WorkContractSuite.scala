package scholarchain.core.model

import scholarchain.core.Fixtures
import scholarchain.core.enums.SourceType
import scholarchain.core.json.Wire
import scholarchain.core.validation.{FindingCode, Normalize, SourceText, SourceYear, YearPolicy}

class WorkContractSuite extends munit.FunSuite:

  private val work = Fixtures.work
  private def codes(w: WorkRecord) = WorkRecord.validate(w).map(_.code)

  test("the fixture work is valid"):
    assertEquals(WorkRecord.validate(work), Vector.empty)

  test("an authorless work is kept but yields no authorship, no team and no pair candidates"):
    val authorless =
      work.copy(authors = Vector.empty, findings = Normalize.authorList(Vector.empty))
    assertEquals(WorkRecord.validate(authorless), Vector.empty, "the preserved record stays valid")
    assertEquals(AuthorshipRecord.forWork(authorless, Fixtures.dblpProvenance), Vector.empty)
    assertEquals(PublicationTeam.of(authorless, Fixtures.dblpProvenance), None)
    assertEquals(PairRules.pairCount(authorless.authors.size), 0L)
    val memberless =
      PublicationTeam(work.workId, Some(2024), Vector.empty, 0, Fixtures.dblpProvenance)
    assert(
      PublicationTeam.validate(memberless).map(_.code).contains(FindingCode.INVARIANT_VIOLATED)
    )
    assert(Wire.encode(memberless).isLeft, "a memberless team can never be serialized")

  test("an authorless work must say so (NO_AUTHORS), and only an authorless work may"):
    assert(codes(work.copy(authors = Vector.empty)).contains(FindingCode.INVARIANT_VIOLATED))
    val wrong = work.copy(findings = Normalize.authorList(Vector.empty))
    assert(codes(wrong).contains(FindingCode.INVARIANT_VIOLATED))

  test("team and authorship records preserve order, positions and the valid year"):
    val team = PublicationTeam.of(work, Fixtures.dblpProvenance).get
    assertEquals(team.memberMentionIds, Vector(Fixtures.mentionId(1), Fixtures.mentionId(2)))
    assertEquals(team.teamSize, 2)
    assertEquals(team.year, Some(2024))
    assertEquals(PublicationTeam.validate(team), Vector.empty)
    val authorship = AuthorshipRecord.forWork(work, Fixtures.dblpProvenance)
    assertEquals(authorship.map(_.position), Vector(1, 2))
    assert(authorship.forall(a => AuthorshipRecord.validate(a).isEmpty))

  test("a work with an invalid year keeps the raw text and is excluded from windows"):
    val (year, findings) = Normalize.year(Some("19x9"), YearPolicy(1900, 2027))
    val w = work.copy(year = year, findings = findings)
    assertEquals(WorkRecord.validate(w), Vector.empty)
    assertEquals(w.year, Some(SourceYear("19x9")))
    assertEquals(w.validYear, None)
    assertEquals(PublicationTeam.of(w, Fixtures.dblpProvenance).flatMap(_.year), None)

  test("an invalid attribute must be annotated, never silently dropped"):
    val unannotated = work.copy(doi = Some(SourceText("not-a-doi")))
    assert(codes(unannotated).contains(FindingCode.INVARIANT_VIOLATED))
    val (doi, f) = Normalize.doi("not-a-doi")
    assertEquals(WorkRecord.validate(work.copy(doi = Some(doi), findings = f)), Vector.empty)

  test("REJECT findings: missing title, blank author, gap in author positions"):
    assert(codes(work.copy(title = "  ", normalizedTitle = "")).contains(FindingCode.MISSING_TITLE))
    val blank =
      work.copy(authors = Vector(Fixtures.mention(1, "Ada Example"), Fixtures.mention(2, " ")))
    assert(codes(blank).contains(FindingCode.AUTHOR_SEQUENCE_CORRUPT))
    val gap =
      work.copy(authors = Vector(Fixtures.mention(1, "Ada Example"), Fixtures.mention(3, "C")))
    assert(codes(gap).contains(FindingCode.AUTHOR_SEQUENCE_CORRUPT))
    val rejectFinding =
      Normalize.authorList(Vector.empty).map(_.copy(code = FindingCode.MISSING_TITLE))
    assert(codes(work.copy(findings = rejectFinding)).contains(FindingCode.INVARIANT_VIOLATED))

  test("normalized values must be the shared normalization of the raw values"):
    assert(
      codes(work.copy(normalizedTitle = "something else")).contains(FindingCode.INVARIANT_VIOLATED)
    )
    val m = Fixtures.mention(1, "Ada Example").copy(normalizedName = "ADA")
    assert(AuthorMention.validate(m, "m").map(_.code).contains(FindingCode.INVARIANT_VIOLATED))

  test("WorkRecord v1 is DBLP-seeded and its workId equals its DBLP source record ID"):
    assert(codes(work.copy(source = SourceType.OPENALEX)).contains(FindingCode.INVARIANT_VIOLATED))
    val other = Fixtures.right(scholarchain.core.id.WorkId.dblp("conf/example/Other"))
    assert(codes(work.copy(workId = other)).contains(FindingCode.INVARIANT_VIOLATED))

  test("enrichment identifiers stay separate, with their own provenance"):
    val crossrefProv = Fixtures.dblpProvenance.copy(
      sourceType = SourceType.CROSSREF,
      sourceRecordId =
        Some(Fixtures.right(scholarchain.core.id.SourceRecordId.parse("crossref:10.1234/example"))),
      step = "hadoop.crossref-normalize"
    )
    val (doi, _) = Normalize.doi("10.1234/EXAMPLE")
    val ext = ExternalIdentifier(
      scholarchain.core.enums.IdentifierScheme.DOI,
      doi.raw,
      doi.value,
      crossrefProv
    )
    val w = work.copy(externalIds = Vector(ext))
    assertEquals(WorkRecord.validate(w), Vector.empty)
    assertEquals(w.workId, Fixtures.workId, "the WorkId never absorbs the DOI")
    val badProv = ext.copy(provenance = crossrefProv.copy(sourceRecordId = None))
    assert(
      codes(work.copy(externalIds = Vector(badProv))).contains(FindingCode.PROVENANCE_INCOMPLETE)
    )
