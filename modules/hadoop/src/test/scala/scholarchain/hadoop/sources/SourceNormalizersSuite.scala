package scholarchain.hadoop.sources

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.id.RunId
import scholarchain.core.validation.{FindingCode, YearPolicy}
import scholarchain.hadoop.pipeline.PipelineFixtures

/** The source normalizers on the REAL committed samples; expected values are read by hand from the
  * first record of each sample (and the ORCID record holding the non-DOI value of residual D1).
  */
class SourceNormalizersSuite extends munit.FunSuite:

  private val runId = RunId.parse("run-3f1c2a4e-8b7d-4c6a-9e5f-0123456789ab").toOption.get

  private def ctx(source: SourceType, snapshot: String) =
    SourceContext(
      source,
      snapshot,
      "hadoop.source-normalize",
      "0.2.0:normalize-v1",
      runId,
      YearPolicy(1936, 2027),
      50
    )

  private def sample(rel: String): ujson.Value =
    ujson.read(new String(Files.readAllBytes(PipelineFixtures.datasetsRoot.resolve(rel)), UTF_8))

  test("OpenAlex results[0]: work, ordered authors, OpenAlex/ORCID/ROR IDs, one institution"):
    val doc = sample("samples/openalex/openalex-works-by-dblp-doi.json")
    val c = ctx(SourceType.OPENALEX, PipelineFixtures.OpenAlexSnapshot)
    val (w, inst) =
      SourceNormalizers.openAlexWork(doc("results")(0), c).fold(f => fail(f.mkString), identity)
    assertEquals(w.sourceRecordId.value, "openalex:W4378942702")
    assertEquals(w.title, "Graph Neural Processes for Spatio-Temporal Extrapolation")
    assertEquals(w.validYear, Some(2023))
    assertEquals(w.doi.flatMap(_.value), Some("10.1145/3580305.3599372"))
    assertEquals(w.externalIds.map(_.normalized), Vector(Some("W4378942702")))
    assertEquals(
      w.venueText,
      Some("ACM SIGKDD Conference on Knowledge Discovery and Data Mining (KDD)")
    )
    assertEquals(w.authors.size, 6)
    val a = w.authors.head
    assertEquals((a.position, a.name, a.rawName), (1, "Junfeng Hu", Some("Junfeng Hu")))
    assertEquals(
      a.sourceAuthorIds.map(e => (e.scheme, e.normalized)),
      Vector(
        (IdentifierScheme.OPENALEX, Some("A5025524764")),
        (IdentifierScheme.ORCID, Some("0000-0003-1409-1495"))
      )
    )
    assertEquals(
      a.affiliations.map(e => (e.scheme, e.normalized)),
      Vector(
        (IdentifierScheme.OPENALEX, Some("I165932596")),
        (IdentifierScheme.ROR, Some("01tgyzw49"))
      )
    )
    val nus = inst.find(_.institutionId.value == "openalex:I165932596").get
    assertEquals(nus.countryCode, Some("SG"))
    assertEquals(nus.provenance.snapshot, Some(PipelineFixtures.OpenAlexSnapshot))

  test("Crossref items[0]: crossref:<DOI as given>, given/family names, ORCID, raw affiliation"):
    val doc = sample("samples/crossref/crossref-works-by-dblp-doi.json")
    val c = ctx(SourceType.CROSSREF, PipelineFixtures.CrossrefSnapshot)
    val w = SourceNormalizers
      .crossrefWork(doc("message")("items")(0), c)
      .fold(f => fail(f.mkString), identity)
    assertEquals(w.sourceRecordId.value, "crossref:10.1145/3580305.3599372")
    assertEquals(w.doi.map(_.raw), Some("10.1145/3580305.3599372"))
    assertEquals(w.validYear, Some(2023))
    assertEquals(w.authors.size, 6)
    val a = w.authors.head
    assertEquals((a.name, a.givenName, a.familyName), ("Junfeng Hu", Some("Junfeng"), Some("Hu")))
    assertEquals(a.sourceAuthorIds.map(_.normalized), Vector(Some("0000-0003-1409-1495")))
    assertEquals(
      a.rawAffiliations,
      Vector("National University of Singapore, Singapore, Singapore")
    )

  test("ORCID: D1 (11589/246923) is kept raw, not normalized, annotated DOI_MALFORMED"):
    val doc = sample("samples/orcid/orcid-minimised.json")
    val c = ctx(SourceType.ORCID, PipelineFixtures.OrcidSnapshot)
    val p =
      SourceNormalizers.orcidPerson(doc("records")(0), c).fold(f => fail(f.mkString), identity)
    assertEquals(p.sourceRecordId.value, "orcid:0000-0001-5206-3909")
    assertEquals(p.ref.map(_.value), Some("orcid-record:0000-0001-5206-3909"))
    assertEquals((p.givenNames, p.familyName, p.creditName), (Some("Claudio"), Some("Pomo"), None))
    assertEquals(p.workDois.size, 51)
    assertEquals(p.workDois(50).raw, "11589/246923")
    assertEquals(p.workDois(50).value, None)
    assertEquals(
      p.findings.map(f => (f.code, f.field)),
      Vector((FindingCode.DOI_MALFORMED, "workDois[50]"))
    )
    assertEquals(
      p.employments.flatMap(_.organizationId).map(_.normalized),
      Vector(Some("006maft66"), Some("03c44v465"))
    )

  test("missing IDs and titles are REJECT findings"):
    val c = ctx(SourceType.OPENALEX, PipelineFixtures.OpenAlexSnapshot)
    val codes = (v: ujson.Value) =>
      SourceNormalizers.openAlexWork(v, c).left.toOption.toVector.flatten.map(_.code)
    assertEquals(
      codes(ujson.Obj("display_name" -> ujson.Str("T"))),
      Vector(FindingCode.MISSING_SOURCE_ID)
    )
    assertEquals(
      codes(
        ujson.Obj("id" -> ujson.Str("https://openalex.org/A1"), "display_name" -> ujson.Str("T"))
      ),
      Vector(FindingCode.MALFORMED_STABLE_ID),
      "an author ID is not a work ID"
    )
    assertEquals(
      codes(ujson.Obj("id" -> ujson.Str("https://openalex.org/W1"))),
      Vector(FindingCode.MISSING_TITLE)
    )
    val cr = ctx(SourceType.CROSSREF, PipelineFixtures.CrossrefSnapshot)
    assertEquals(
      SourceNormalizers
        .crossrefWork(ujson.Obj("title" -> ujson.Arr(ujson.Str("T"))), cr)
        .left
        .toOption
        .toVector
        .flatten
        .map(_.code),
      Vector(FindingCode.MISSING_SOURCE_ID)
    )
