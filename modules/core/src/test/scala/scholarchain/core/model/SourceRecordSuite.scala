package scholarchain.core.model

import scholarchain.core.{Fixtures, P4Fixtures}
import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.id.{RefTarget, SourceRecordId, SourceRefs}
import scholarchain.core.json.Wire
import scholarchain.core.provenance.Provenance
import scholarchain.core.validation.{FindingCode, Normalize, SourceText, ValidationFinding}

/** Phase 4 source records (D-a, D-b, D-c, D-f): raw kept beside normalized values and findings. */
class SourceRecordSuite extends munit.FunSuite:
  import P4Fixtures.*

  private def codes(fs: Vector[ValidationFinding]) = fs.map(_.code)
  private def fields(fs: Vector[ValidationFinding]) = fs.map(_.field)
  private def srid(s: String): SourceRecordId = SourceRecordId.parse(s).toOption.get

  test("the fixtures are valid records"):
    assertEquals(SourceWork.validate(sourceWork), Vector.empty)
    assertEquals(SourcePerson.validate(person), Vector.empty)
    assertEquals(DblpWorkMetadata.validate(dblpMetadata), Vector.empty)
    assertEquals(ExactIdentifierGroup.validate(doiGroup), Vector.empty)

  test("SourceWork: an OpenAlex work must be openalex:<short W ID> and keep the raw ID"):
    val bad = sourceWork.copy(sourceRecordId = srid("openalex:A1000000002"))
    assert(codes(SourceWork.validate(bad)).contains(FindingCode.MALFORMED_STABLE_ID))
    val noRaw = sourceWork.copy(externalIds = Vector.empty)
    assertEquals(fields(SourceWork.validate(noRaw)), Vector("externalIds"))

  test("SourceWork: a Crossref work is crossref:<DOI as given>, equal to doi.raw"):
    val id = srid("crossref:10.1234/EXAMPLE")
    val p = Provenance(
      SourceType.CROSSREF,
      Some(id),
      Some("fixture-snapshot-1"),
      Vector.empty,
      step = "hadoop.crossref-normalize",
      stepVersion = "0.1.0",
      runId = Fixtures.runId
    )
    val crossrefAuthor = SourceAuthor(
      1,
      "Ada Example",
      "ada example",
      Vector.empty,
      Vector.empty,
      Vector.empty,
      givenName = Some("Ada"),
      familyName = Some("Example")
    )
    val w = SourceWork(
      sourceRecordId = id,
      source = SourceType.CROSSREF,
      title = "A Title",
      normalizedTitle = "a title",
      doi = Some(SourceText("10.1234/EXAMPLE", Some("10.1234/example"))),
      externalIds = Vector.empty,
      authors = Vector(crossrefAuthor),
      findings = Vector.empty,
      provenance = p
    )
    assertEquals(SourceWork.validate(w), Vector.empty)
    val otherDoi = w.copy(doi = Some(SourceText("10.1234/other", Some("10.1234/other"))))
    assertEquals(fields(SourceWork.validate(otherDoi)), Vector("doi"))
    val renamed = w.copy(authors = Vector(crossrefAuthor.copy(name = "Example, Ada")))
    assert(fields(SourceWork.validate(renamed)).contains("authors[0].name"))

  test("SourceWork: blank title and blank author are REJECT; positions must be 1..n"):
    val untitled = sourceWork.copy(title = " ")
    assert(codes(SourceWork.validate(untitled)).contains(FindingCode.MISSING_TITLE))
    val blank = sourceWork.copy(authors = Vector(author1.copy(name = " "), author2))
    assert(codes(SourceWork.validate(blank)).contains(FindingCode.AUTHOR_SEQUENCE_CORRUPT))
    val swapped = sourceWork.copy(authors = Vector(author2, author1))
    assert(codes(SourceWork.validate(swapped)).contains(FindingCode.AUTHOR_SEQUENCE_CORRUPT))

  test("SourceWork: an invalid identifier must be kept raw AND annotated"):
    val unannotated = sourceWork.copy(findings = Vector.empty)
    assertEquals(fields(SourceWork.validate(unannotated)), Vector("authors[1].sourceAuthorIds[0]"))
    val workId = oa(IdentifierScheme.OPENALEX, "https://openalex.org/W1", Some("W1"))
    val wrongKind = author1.copy(sourceAuthorIds = Vector(workId))
    val w = sourceWork.copy(authors = Vector(wrongKind, author2))
    assertEquals(fields(SourceWork.validate(w)), Vector("authors[0].sourceAuthorIds[0]"))

  test("SourceWork: authors keep their OpenAlex A-ID, ORCID, I-ID, ROR and raw affiliations"):
    val a = sourceWork.authors.head
    assertEquals(a.sourceAuthorIds.map(_.normalized), Vector(Some("A1000000002"), Some(orcid)))
    assertEquals(a.affiliations.map(_.normalized), Vector(Some("I1000000003"), Some("0abcdef23")))
    assertEquals(a.rawAffiliations, Vector("Example University, Example City"))
    val ref2 = sourceWork.authorRef(2).map(_.value)
    assertEquals(ref2, Right("source-author:openalex:W1000000001#2"))

  test("SourcePerson: source-reported 11589/246923 is kept raw, value None, DOI_MALFORMED"):
    val (text, findings) = Normalize.doi("11589/246923", "workDois[1]")
    assertEquals(text, SourceText("11589/246923", None))
    assertEquals(
      findings,
      Vector(ValidationFinding(FindingCode.DOI_MALFORMED, "workDois[1]", "'11589/246923'"))
    )
    assertEquals(person.workDois(1), text)
    assertEquals(person.findings, findings)
    val unannotated = person.copy(findings = Vector.empty)
    assertEquals(fields(SourcePerson.validate(unannotated)), Vector("workDois[1]"))
    assert(SourcePerson.validate(person).forall(!_.rejects), "not rejected")

  test("ORCID LaTeX-escaped underscores are kept as given (no source-specific rule)"):
    val raw = "10.1007/978-3-030-10928-8\\_5"
    assertEquals(raw.length, 28)
    val (text, findings) = Normalize.doi(raw)
    assertEquals(text, SourceText(raw, Some(raw)), "current behaviour: valid, backslash kept")
    assertEquals(findings, Vector.empty)
    assertNotEquals(text.value, Some("10.1007/978-3-030-10928-8_5"))

  test("SourcePerson: an ORCID record without a valid iD is rejected"):
    val bad = person.copy(
      sourceRecordId = srid("orcid:0000-0002-1825-0098"),
      orcid = SourceText("0000-0002-1825-0098")
    )
    assert(codes(SourcePerson.validate(bad)).contains(FindingCode.MALFORMED_STABLE_ID))

  test("SourcePerson ref is orcid-record:<iD>, never the ResearcherId form orcid:<iD>"):
    assertEquals(person.ref.map(_.value), Some(s"orcid-record:$orcid"))
    assertEquals(person.sourceRecordId.value, s"orcid:$orcid")
    assertEquals(SourceRefs.classify(person.ref.get), Some(RefTarget.Person(orcid)))
    assertEquals(SourceRefs.classify(Fixtures.orcidRef), None, "orcid:<iD> is not a source ref")

  test("SourceEmployment.of: ROR, RINGGOLD 4617 and no identifier"):
    val p = orcidProvenance
    val ror = "https://ror.org/0abcdef23"
    assertEquals(
      SourceEmployment.of(Some("Example University"), Some(ror), Some("ROR"), "e", p),
      (person.employments(0), Vector.empty)
    )
    assertEquals(
      SourceEmployment.of(Some("Example Institute"), Some("4617"), Some("RINGGOLD"), "e", p),
      (person.employments(1), Vector.empty)
    )
    assertEquals(
      SourceEmployment.of(Some("Example Startup"), None, None, "e", p),
      (SourceEmployment(Some("Example Startup")), Vector.empty)
    )

  test("SourceEmployment.of: unsupported source, bad ROR and an ID without a source"):
    val p = orcidProvenance
    val field = "employments[3]"
    val (grid, gridFindings) =
      SourceEmployment.of(Some("X"), Some("grid.1.2"), Some("GRID"), field, p)
    assertEquals(grid, SourceEmployment(Some("X"), Some("GRID"), Some("grid.1.2"), None))
    assertEquals(
      gridFindings.map(f => f.code -> f.field),
      Vector(FindingCode.ORGANIZATION_ID_MALFORMED -> s"$field.organizationIdSource")
    )
    assertEquals(SourceEmployment.validate(grid, field, gridFindings), Vector.empty)
    assertEquals(fields(SourceEmployment.validate(grid, field, Vector.empty)), Vector(field))
    val badRaw = "https://ror.org/0abcdef24"
    val (badRor, rorFindings) = SourceEmployment.of(None, Some(badRaw), Some("ROR"), "e", p)
    assertEquals(badRor.organizationId.map(_.normalized), Some(None))
    assertEquals(codes(rorFindings), Vector(FindingCode.ORGANIZATION_ID_MALFORMED))
    val (half, halfFindings) = SourceEmployment.of(None, Some("4617"), None, "e", p)
    assertEquals(half.organizationIdRaw, Some("4617"))
    assertEquals(fields(halfFindings), Vector("e.organizationIdSource"))

  test("DblpWorkMetadata: sidecar keyed by the DBLP WorkId; venue text booktitle, else journal"):
    assertEquals(dblpMetadata.workId.value, dblpMetadata.sourceRecordId.value)
    assertEquals(dblpMetadata.venueText, Some("EXAMPLE"))
    val journal = dblpMetadata.copy(booktitle = None, journal = Some("J. Ex."))
    assertEquals(journal.venueText, Some("J. Ex."))
    assertEquals(DblpRecordType.fromElement("inproceedings"), Some(DblpRecordType.INPROCEEDINGS))
    assertEquals(DblpRecordType.fromElement("www"), None)
    val other = dblpMetadata.copy(sourceRecordId = srid("dblp:conf/x/Y"))
    assert(fields(DblpWorkMetadata.validate(other)).contains("workId"))

  private val dblpA = "dblp:conf/x/A"
  private val dblpB = "dblp:conf/x/B"
  private val oaW = "openalex:W1000000001"
  private val doi = IdentifierScheme.DOI
  private val orcidScheme = IdentifierScheme.ORCID

  private def group(scheme: IdentifierScheme, value: String, refs: String*) =
    ExactIdentifierGroup.of(scheme, value, refs.map(ref), 10, blockingProvenance)

  private def status(scheme: IdentifierScheme, value: String, refs: String*) =
    group(scheme, value, refs*).map(_.status)

  test("ExactIdentifierGroup.of: UNIQUE, CROSS_SOURCE and DUPLICATE work groups"):
    assertEquals(status(doi, "10.1234/x", dblpA), Right(ExactGroupStatus.UNIQUE))
    assertEquals(status(doi, "10.1234/x", oaW, dblpA), Right(ExactGroupStatus.CROSS_SOURCE))
    assertEquals(status(doi, "10.1234/x", dblpA, dblpB, oaW), Right(ExactGroupStatus.DUPLICATE))

  test("ExactIdentifierGroup.of: author groups, CONFLICT within one work"):
    val m1 = "mention:dblp:conf/x/A#1"
    assertEquals(
      status(orcidScheme, orcid, m1, "mention:dblp:conf/x/B#2"),
      Right(ExactGroupStatus.UNIQUE),
      "one person on two works of one source"
    )
    assertEquals(
      status(orcidScheme, orcid, m1, "mention:dblp:conf/x/A#2"),
      Right(ExactGroupStatus.CONFLICT)
    )
    val author = "source-author:openalex:W1000000001#3"
    assertEquals(
      status(orcidScheme, orcid, m1, s"orcid-record:$orcid", author),
      Right(ExactGroupStatus.CROSS_SOURCE)
    )

  test("ExactIdentifierGroup.of: truncation keeps the smallest members, true count and status"):
    val refs = Vector(dblpB, oaW, dblpA).map(ref)
    val big = ExactIdentifierGroup.of(doi, "10.1234/x", refs, 2, blockingProvenance)
    assertEquals(big.map(_.status), Right(ExactGroupStatus.DUPLICATE))
    assertEquals(big.map(_.truncated), Right(true))
    assertEquals(big.map(_.members.map(_.value)), Right(Vector(dblpA, dblpB)))
    assertEquals(big.map(_.memberCount), Right(3L))
    assertEquals(big.map(_.sources), Right(Vector(SourceType.DBLP, SourceType.OPENALEX)))
    assertEquals(doiGroup.truncated, false)
    val flagged = doiGroup.copy(truncated = true)
    assertEquals(fields(ExactIdentifierGroup.validate(flagged)), Vector("truncated"))

  test("ExactIdentifierGroup.of: an oversize group with a same-work conflict reports CONFLICT"):
    val p = blockingProvenance
    def m(s: String) = s"mention:dblp:conf/x/$s"
    val listed = Vector(m("A#1"), m("A#2"), m("B#1"))
    val inList = ExactIdentifierGroup.of(orcidScheme, orcid, listed.map(ref), 2, p)
    assertEquals(inList.map(g => (g.status, g.truncated)), Right((ExactGroupStatus.CONFLICT, true)))
    val hidden = Vector(m("A#1"), m("Z#1"), m("Z#2"))
    val cut = ExactIdentifierGroup.of(orcidScheme, orcid, hidden.map(ref), 1, p)
    assertEquals(cut.map(g => (g.status, g.truncated)), Right((ExactGroupStatus.CONFLICT, true)))
    assertEquals(cut.map(_.members.map(_.value)), Right(Vector("mention:dblp:conf/x/A#1")))
    assertEquals(cut.map(_.memberCount), Right(3L))
    val contradicted = inList.map(_.copy(status = ExactGroupStatus.UNIQUE))
    val contradictions = contradicted.map(g => fields(ExactIdentifierGroup.validate(g)))
    assertEquals(contradictions, Right(Vector("status")))

  test("ExactIdentifierGroup: members must fit the scheme; orcid:<iD> is not a member"):
    assert(group(doi, "10.1234/x", "mention:dblp:conf/x/A#1").isLeft)
    assert(group(orcidScheme, orcid, dblpA).isLeft)
    assert(group(orcidScheme, orcid, s"orcid:$orcid").isLeft)
    assert(group(orcidScheme, orcid, "orcid-record:0000-0002-1694-233X").isLeft)
    assert(group(doi, "10.1234/X", dblpA).isLeft, "value not normalized")
    assert(group(IdentifierScheme.ROR, "0abcdef23", dblpA).isLeft, "no ROR groups in v1")
    val openAlexAuthor = "source-author:openalex:W1000000001#1"
    assert(group(IdentifierScheme.OPENALEX, "A1000000002", openAlexAuthor).isRight)
    val tampered = doiGroup.copy(status = ExactGroupStatus.UNIQUE)
    assertEquals(fields(ExactIdentifierGroup.validate(tampered)), Vector("status"))

  test("Phase 4 codecs never encode a record carrying a REJECT finding"):
    val w = sourceWork.copy(title = "")
    assertEquals(Wire.encode(w).left.map(codes), Left(Vector(FindingCode.MISSING_TITLE)))
