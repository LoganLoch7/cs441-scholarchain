package scholarchain.hadoop.dblp

import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.id.RunId
import scholarchain.core.model.DblpRecordType
import scholarchain.core.validation.{FindingCode, SourceText, SourceYear, YearPolicy}
import scholarchain.hadoop.TestSupport.cp

class DblpNormalizerSuite extends munit.FunSuite:

  private val runId = RunId.parse("run-3f1c2a4e-8b7d-4c6a-9e5f-0123456789ab").toOption.get
  private val ctx = NormalizeContext(
    snapshot = "synthetic-basic",
    step = "hadoop.dblp-xml-extract",
    stepVersion = "0.1.0:normalize-v1",
    runId = runId,
    yearPolicy = YearPolicy(1936, 2026),
    largeTeamThreshold = 50
  )

  private val alpha = DblpRawRecord(
    recordType = "article",
    key = Some("journals/synth/Alpha24"),
    title = Some("Graph Based Collaboration: A Study."),
    titleCount = 1,
    year = Some("2024"),
    authors = Vector(
      DblpAuthorRaw("Ada J" + cp(0xfc) + "rgens", Some("0000-0002-1825-0097")),
      DblpAuthorRaw("Bo Example 0001")
    ),
    journal = Some("Synthetic Journal"),
    ee = Vector(
      "https://doi.org/10.1234/EXAMPLE.1",
      "https://arxiv.org/abs/2401.01234",
      "https://doi.org/10.1234/OTHER.2"
    ),
    urls = Vector("db/journals/synth/synth24.html#Alpha24", " ")
  )

  private def codes(r: Either[Vector[scholarchain.core.validation.ValidationFinding], ?]) =
    r.left.toOption.toVector.flatten.map(_.code)

  test("a complete record maps to the hand-expected WorkRecord and mentions"):
    val w = DblpNormalizer.toWork(alpha, ctx).fold(f => fail(f.mkString), identity)
    assertEquals(w.workId.value, "dblp:journals/synth/Alpha24")
    assertEquals(w.sourceRecordId.value, "dblp:journals/synth/Alpha24")
    assertEquals(w.source, SourceType.DBLP)
    assertEquals(w.normalizedTitle, "graph based collaboration a study")
    assertEquals(w.year, Some(SourceYear("2024", Some(2024))))
    assertEquals(
      w.doi,
      Some(SourceText("https://doi.org/10.1234/EXAMPLE.1", Some("10.1234/example.1")))
    )
    assertEquals(w.arxivId, Some(SourceText("2401.01234", Some("2401.01234"))))
    assertEquals(
      w.externalIds.map(e => (e.scheme, e.raw, e.normalized)),
      Vector((IdentifierScheme.DOI, "https://doi.org/10.1234/OTHER.2", Some("10.1234/other.2")))
    )
    assertEquals(
      w.authors.map(_.mentionId.value),
      Vector("mention:dblp:journals/synth/Alpha24#1", "mention:dblp:journals/synth/Alpha24#2")
    )
    assertEquals(
      w.authors.map(_.normalizedName),
      Vector("ada j" + cp(0xfc) + "rgens", "bo example 0001")
    )
    assertEquals(
      w.authors.head.sourceAuthorIds.map(e => (e.scheme, e.normalized)),
      Vector((IdentifierScheme.ORCID, Some("0000-0002-1825-0097")))
    )
    assertEquals(w.findings, Vector.empty)
    assertEquals(w.provenance.snapshot, Some("synthetic-basic"))
    assertEquals(w.provenance.step, "hadoop.dblp-xml-extract")
    assertEquals(w.provenance.runId, runId)
    assertEquals(w.provenance.inputRunIds, Vector.empty)

  test("the DBLP metadata sidecar keeps record type, venue, ee and url lists (blank dropped)"):
    val w = DblpNormalizer.toWork(alpha, ctx).fold(f => fail(f.mkString), identity)
    val m = DblpNormalizer.metadata(alpha, w).fold(f => fail(f.mkString), identity)
    assertEquals(m.workId, w.workId)
    assertEquals(m.recordType, DblpRecordType.ARTICLE)
    assertEquals(m.journal, Some("Synthetic Journal"))
    assertEquals(m.booktitle, None)
    assertEquals(m.ee.size, 3)
    assertEquals(m.urls, Vector("db/journals/synth/synth24.html#Alpha24"))
    assertEquals(m.provenance, w.provenance)
    assert(DblpNormalizer.metadata(alpha.copy(recordType = "www"), w).isLeft)

  test("REJECT cases: missing key, malformed key, blank title, blank author"):
    assertEquals(
      codes(DblpNormalizer.toWork(alpha.copy(key = None), ctx)),
      Vector(FindingCode.MISSING_SOURCE_ID)
    )
    assertEquals(
      codes(DblpNormalizer.toWork(alpha.copy(key = Some("bad key/with space")), ctx)),
      Vector(FindingCode.MALFORMED_STABLE_ID)
    )
    assertEquals(
      codes(DblpNormalizer.toWork(alpha.copy(title = Some("  ")), ctx)),
      Vector(FindingCode.MISSING_TITLE)
    )
    assertEquals(
      codes(DblpNormalizer.toWork(alpha.copy(title = None), ctx)),
      Vector(FindingCode.MISSING_TITLE)
    )
    assertEquals(
      codes(DblpNormalizer.toWork(alpha.copy(authors = alpha.authors :+ DblpAuthorRaw(" ")), ctx)),
      Vector(FindingCode.AUTHOR_SEQUENCE_CORRUPT)
    )

  private def annotations(r: DblpRawRecord): Vector[FindingCode] =
    DblpNormalizer.toWork(r, ctx).fold(f => fail(f.mkString), _.findings.map(_.code))

  test("ANNOTATE cases: year missing, malformed, implausible"):
    assertEquals(annotations(alpha.copy(year = None)), Vector(FindingCode.YEAR_MISSING))
    assertEquals(annotations(alpha.copy(year = Some("21"))), Vector(FindingCode.YEAR_MALFORMED))
    assertEquals(annotations(alpha.copy(year = Some("2030"))), Vector(FindingCode.YEAR_IMPLAUSIBLE))

  test(
    "ANNOTATE cases: no authors (editors only), duplicate names, large team, bad ORCID, bad DOI"
  ):
    assertEquals(annotations(alpha.copy(authors = Vector.empty)), Vector(FindingCode.NO_AUTHORS))
    assertEquals(
      annotations(alpha.copy(authors = Vector(DblpAuthorRaw("A B"), DblpAuthorRaw("a-b")))),
      Vector(FindingCode.DUPLICATE_AUTHOR_NAME)
    )
    val big = (1 to 51).map(i => DblpAuthorRaw(s"Author $i")).toVector
    assertEquals(annotations(alpha.copy(authors = big)), Vector(FindingCode.LARGE_TEAM))
    assertEquals(
      annotations(alpha.copy(authors = Vector(DblpAuthorRaw("A", Some("0000-0002-1825-0098"))))),
      Vector(FindingCode.ORCID_MALFORMED)
    )
    assertEquals(
      annotations(alpha.copy(ee = Vector("https://doi.org/11589/246923"))),
      Vector(FindingCode.DOI_MALFORMED)
    )

  test("a SPARQL creator IRI becomes a DBLP_PID identifier (core rule); no researcher identity"):
    val r = alpha.copy(authors =
      Vector(DblpAuthorRaw("Menglin Yang 0001", None, Some("https://dblp.org/pid/249/8541-1")))
    )
    val w = DblpNormalizer.toWork(r, ctx).fold(f => fail(f.mkString), identity)
    assertEquals(
      w.authors.head.sourceAuthorIds.map(e => (e.scheme, e.raw, e.normalized)),
      Vector((IdentifierScheme.DBLP_PID, "https://dblp.org/pid/249/8541-1", Some("249/8541-1")))
    )
    assert(!w.authors.exists(_.sourceAuthorIds.exists(_.raw.startsWith("sc-researcher"))))

  test("an unusable DBLP person ID is kept raw and annotated DBLP_PID_MALFORMED"):
    val r = alpha.copy(authors = Vector(DblpAuthorRaw("Menglin Yang", None, Some("   "))))
    val w = DblpNormalizer.toWork(r, ctx).fold(f => fail(f.mkString), identity)
    assertEquals(w.authors.head.sourceAuthorIds.map(_.normalized), Vector(None))
    assertEquals(w.findings.map(_.code), Vector(FindingCode.DBLP_PID_MALFORMED))
