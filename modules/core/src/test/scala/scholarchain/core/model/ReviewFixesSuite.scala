package scholarchain.core.model

import scholarchain.core.{Fixtures, S2Fixtures}
import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.json.Wire
import scholarchain.core.provenance.{DatasetInput, RunManifest}
import scholarchain.core.validation.FindingCode

/** Review findings 4, 5, 9 and 17. */
class ReviewFixesSuite extends munit.FunSuite:

  test("finding 4: a graph edge must cite at least one supporting source ID"):
    val e = S2Fixtures.graphEdge.copy(evidenceIds = Vector.empty)
    assert(GraphEdge.validate(e).exists(_.field == "evidenceIds"))
    assert(Wire.encode(e).isLeft)

  test("finding 4: graph-node provenance must locate its source record or its input runs"):
    val derived = S2Fixtures.node.provenance
    assertEquals(derived.sourceType, SourceType.SCHOLARCHAIN)
    val noRuns = S2Fixtures.node.copy(provenance = derived.copy(inputRunIds = Vector.empty))
    assert(
      Wire.encode(noRuns).left.exists(_.map(_.code).contains(FindingCode.PROVENANCE_INCOMPLETE))
    )
    val src = S2Fixtures.node.copy(provenance = Fixtures.dblpProvenance)
    assertEquals(Wire.encode(src).map(_ => ()), Right(()))
    for p <- Vector(
        Fixtures.dblpProvenance.copy(sourceRecordId = None),
        Fixtures.dblpProvenance.copy(snapshot = None)
      )
    do
      val n = S2Fixtures.node.copy(provenance = p)
      assert(Wire.encode(n).left.exists(_.map(_.code).contains(FindingCode.PROVENANCE_INCOMPLETE)))

  test("finding 5: manifests built in different map insertion orders give the same bytes and hash"):
    val entries = Vector("zeta" -> "1", "alpha" -> "2", "mid" -> "3", "beta" -> "4", "omega" -> "5")
    val a = Fixtures.manifest.copy(parameters = entries.toMap)
    val b = Fixtures.manifest.copy(parameters = entries.reverse.toMap)
    val c = Fixtures.manifest.copy(parameters = scala.collection.immutable.ListMap.from(entries))
    assertEquals(Wire.encode(a), Wire.encode(b))
    assertEquals(Wire.encode(a), Wire.encode(c))
    assertEquals(RunManifest.hash(a), RunManifest.hash(c))
    assert(
      Wire
        .encode(a)
        .exists(
          _.contains(
            "\"parameters\":{\"alpha\":\"2\",\"beta\":\"4\",\"mid\":\"3\",\"omega\":\"5\",\"zeta\":\"1\"}"
          )
        )
    )

  test("finding 5: match-decision features are written in key order"):
    val d = Fixtures.matchDecision.copy(features = Map("z" -> 1.0, "a" -> 0.5))
    assert(Wire.encode(d).exists(_.contains("\"features\":{\"a\":0.5,\"z\":1}")))

  test("finding 9: identifier schemes are roles, distinct from source namespaces"):
    assertEquals(
      IdentifierScheme.values.toVector.map(_.token),
      Vector(
        "doi",
        "dblp-pid",
        "openalex",
        "orcid",
        "ror",
        "crossref-member",
        "arxiv",
        "issn",
        "isbn",
        "ringgold"
      )
    )
    assert(scholarchain.core.id.SourceRecordId.parse("doi:10.1234/example").isLeft)
    assert(scholarchain.core.id.SourceRecordId.parse("ror:0example").isLeft)
    assert(scholarchain.core.id.SourceRecordId.parse("crossref:10.1234/example").isRight)

  test("finding 17: DatasetInput may record retrievedAt and selection (additive, optional)"):
    val in = DatasetInput(
      SourceType.OPENALEX,
      "fixture-snapshot-1",
      "sha256:" + "0" * 64,
      "https://example.invalid/fixture",
      retrievedAt = Some("2026-11-07T12:00:00Z"),
      selection = Some("filter=fixture")
    )
    val m = Fixtures.manifest.copy(inputs = Vector(in))
    val line = Wire.encode(m).fold(f => fail(f.toString), identity)
    assert(
      line.contains("\"retrievedAt\":\"2026-11-07T12:00:00Z\",\"selection\":\"filter=fixture\"")
    )
    assertEquals(Wire.decode[RunManifest](line), Right(m))
    val bad = Fixtures.manifest.copy(inputs = Vector(in.copy(retrievedAt = Some("yesterday"))))
    assert(RunManifest.validate(bad).exists(_.field == "inputs[0].retrievedAt"))
    assertEquals(
      Wire.encode(Fixtures.manifest),
      Right(Fixtures.golden("run-manifest-v1")),
      "absent optional fields leave the frozen manifest bytes unchanged"
    )
