package scholarchain.core.id

import scholarchain.core.{Fixtures, S2Fixtures}
import scholarchain.core.enums.{EdgeClass, EvidenceType, IdentityLinkType}

class GraphIdSuite extends munit.FunSuite:
  private val sc =
    "sc-researcher:v1:c4e812f0160a99db770b08fea6f077793278dd71f694ba4285b2420e522951a5"
  private val orcid = "orcid:0000-0002-1825-0097"
  private val run = "run-3f1c2a4e-8b7d-4c6a-9e5f-0123456789ab"

  //   printf '%s\000%s\000%s\000%s\000%s' 'identity-link' "$SC_R" \
  //     'orcid:0000-0002-1825-0097' 'SAME_AS' 'er-v1' | sha256sum
  //   (SC_R = the sc-researcher ID above)
  //   => eea7743720b4268a40f9e4dfc241099b4e1e76e2ed77fad480a16be7e17da7a9
  test("IdentityLinkId matches the golden vector"):
    assertEquals(
      S2Fixtures.link.linkId.value,
      "link:v1:eea7743720b4268a40f9e4dfc241099b4e1e76e2ed77fad480a16be7e17da7a9"
    )
    assertNotEquals(
      IdentityLinkId
        .of(Fixtures.scResearcher, Fixtures.orcidRef, IdentityLinkType.HAS_EXTERNAL_ID, "er-v1"),
      S2Fixtures.link.linkId
    )

  //   E=$(printf '%s\000%s' 'evidence-set' 'dblp:conf/example/Example2024' | sha256sum | cut -c1-64)
  //   => 4e4fadb600bd4c0fbd8f8900686450c0586c38840dde72089e9234cbb4d19eae
  //   printf '%s\000%s\000%s\000%s\000%s\000%s' 'graph-edge' 'COAUTHORED_WITH' \
  //     'orcid:0000-0002-1825-0097' "$SC_R" 'er-v1' "$E" | sha256sum
  //   => 132f26456eab1d2a13a5bc3c3cbf27a05a8c6165888e7aa7f69644860a8667ac
  test("GraphEdgeId matches the golden vector; undirected endpoints are canonicalised"):
    assertEquals(
      GraphEdgeId.evidenceDigest(Vector(Fixtures.workId.value)),
      "4e4fadb600bd4c0fbd8f8900686450c0586c38840dde72089e9234cbb4d19eae"
    )
    val expected = "edge:v1:132f26456eab1d2a13a5bc3c3cbf27a05a8c6165888e7aa7f69644860a8667ac"
    val support = Vector(Fixtures.workId.value)
    assertEquals(
      GraphEdgeId
        .of(EdgeClass.COAUTHORED_WITH, Fixtures.orcidRef, S2Fixtures.scRef, "er-v1", support)
        .value,
      expected
    )
    assertEquals(
      GraphEdgeId
        .of(EdgeClass.COAUTHORED_WITH, S2Fixtures.scRef, Fixtures.orcidRef, "er-v1", support)
        .value,
      expected,
      "COAUTHORED_WITH is undirected"
    )

  test("GraphEdgeId keeps direction for directed edge types and depends on the evidence set"):
    val a = Fixtures.orcidRef
    val b = S2Fixtures.workRef
    assertNotEquals(
      GraphEdgeId.of(EdgeClass.AUTHORED, a, b, "er-v1", Vector("x")),
      GraphEdgeId.of(EdgeClass.AUTHORED, b, a, "er-v1", Vector("x"))
    )
    assertEquals(
      GraphEdgeId.of(EdgeClass.AUTHORED, a, b, "er-v1", Vector("y", "x", "x")),
      GraphEdgeId.of(EdgeClass.AUTHORED, a, b, "er-v1", Vector("x", "y")),
      "the evidence set is order- and duplicate-insensitive"
    )
    assertNotEquals(
      GraphEdgeId.of(EdgeClass.AUTHORED, a, b, "er-v1", Vector("x")),
      GraphEdgeId.of(EdgeClass.AUTHORED, a, b, "er-v1", Vector("x", "y"))
    )

  //   H=$(printf '%s' 'A bounded supporting excerpt.' | sha256sum | cut -c1-64)
  //   => 6778ec8c1d707ebe19e49d2dd60c679293691ba6358387044dd1409dce91d0be
  //   printf '%s\000%s\000%s\000%s\000%s\000%s' 'chunk' 'dblp:conf/example/Example2024' \
  //     'fixture-snapshot-1' 'abstract' '0' "sha256:$H" | sha256sum
  //   => aa2e81bd02647851fde39546c365eb4858e630515b56add3cfe6f54aec39b9c0
  test("ChunkId matches the golden vector and changes with ordinal, version and text"):
    assertEquals(
      S2Fixtures.chunkId.value,
      "chunk:v1:aa2e81bd02647851fde39546c365eb4858e630515b56add3cfe6f54aec39b9c0"
    )
    val w = S2Fixtures.workRef
    val t = S2Fixtures.chunkText
    assertNotEquals(ChunkId.of(w, "fixture-snapshot-1", "abstract", Some(1), t), S2Fixtures.chunkId)
    assertNotEquals(ChunkId.of(w, "fixture-snapshot-1", "abstract", None, t), S2Fixtures.chunkId)
    assertNotEquals(ChunkId.of(w, "fixture-snapshot-2", "abstract", Some(0), t), S2Fixtures.chunkId)
    assertNotEquals(
      ChunkId.of(w, "fixture-snapshot-1", "abstract", Some(0), t + "!"),
      S2Fixtures.chunkId
    )

  //   printf '%s\000%s\000%s\000%s\000%s\000%s' 'evidence' 'TEXT_CHUNK' '1' \
  //     'dblp:conf/example/Example2024' "sha256:$H" "$RUN" | sha256sum
  //   => b2d25079cec596cf667f0761ece2f04df6e629d90c7ca91983bf5e7dabd9a349
  //   printf '%s\000%s\000%s\000%s\000%s\000%s' 'evidence' 'METRIC' '1' \
  //     'orcid:0000-0002-1825-0097' '-' "$RUN" | sha256sum
  //   => ba23ed79b7e66bccfb18d6a49be69a3568d8381ddb840dbfc502bbddeda97412
  test("EvidenceId matches the golden vectors and ignores subject order"):
    assertEquals(
      S2Fixtures.chunkEvidence.evidenceId.value,
      "ev:v1:b2d25079cec596cf667f0761ece2f04df6e629d90c7ca91983bf5e7dabd9a349"
    )
    assertEquals(
      S2Fixtures.metricEvidence.evidenceId.value,
      "ev:v1:ba23ed79b7e66bccfb18d6a49be69a3568d8381ddb840dbfc502bbddeda97412"
    )
    val subjects = Vector(Fixtures.orcidRef, S2Fixtures.workRef)
    assertEquals(
      EvidenceId.of(EvidenceType.GRAPH_PATH, subjects, None, Fixtures.runId),
      EvidenceId.of(EvidenceType.GRAPH_PATH, subjects.reverse, None, Fixtures.runId)
    )
    assertNotEquals(
      EvidenceId.of(EvidenceType.METRIC, Vector(Fixtures.orcidRef), None, Fixtures.upstreamRunId),
      S2Fixtures.metricEvidence.evidenceId,
      "the same metric from another run is different evidence"
    )

  test("the constants in this suite match the fixtures they describe"):
    assertEquals(Fixtures.scResearcher.value, sc)
    assertEquals(Fixtures.orcidResearcher.value, orcid)
    assertEquals(Fixtures.runId.value, run)
