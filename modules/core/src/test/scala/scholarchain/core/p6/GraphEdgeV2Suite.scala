package scholarchain.core.p6

import scholarchain.core.P6Fixtures.{key, ref}
import scholarchain.core.ScaleFixtures.*
import scholarchain.core.enums.EdgeClass
import scholarchain.core.id.{BucketedMultisetDigest, GraphEdgeId, GraphEdgeIdV2, StableRef}
import scholarchain.core.model.{GraphEdgeEvidence, GraphEdgeV2}
import scholarchain.core.time.WindowKey
import scholarchain.core.validation.FindingCode

/** graph-edge-v2 and graph-edge-evidence-v1 (SPEC-P6-SCALE-V2 section 5). Vectors from the
  * independent Python reference (Appendix A).
  */
class GraphEdgeV2Suite extends munit.FunSuite:
  private val orcidA = ref("orcid:0000-0002-1825-0097")
  private val orcidB = ref("orcid:0000-0003-1415-9269")

  private def ok(e: GraphEdgeV2) = GraphEdgeV2.validate(e).isEmpty
  private def codes(e: GraphEdgeV2) = GraphEdgeV2.validate(e).map(_.code).toSet

  test("golden edge IDs"):
    assertEquals(
      GraphEdgeIdV2.of(EdgeClass.AFFILIATED_WITH, orcidA, edgeTo, "enrichment-v1", None).value,
      "edge:v2:3a36a73cd3021ea86eb3030add093f8c024d5de49e16faf8c71174829a6c449a"
    )
    val w = WindowKey.parse("window:valid-year-inclusive-v1:2015-2026").toOption
    assertEquals(
      GraphEdgeIdV2.of(EdgeClass.COAUTHORED_WITH, orcidA, orcidB, "p-v1", w).value,
      "edge:v2:2e03837d02baf80c39e9d35bbb8c2b5def5b015121399cb4d25f2856ae283cbe"
    )

  test("the ID depends on the identity tuple only, never on evidence"):
    val id = GraphEdgeIdV2.of(EdgeClass.AFFILIATED_WITH, orcidA, edgeTo, "enrichment-v1", None)
    assertEquals(id, edgeV2Id)
    assertNotEquals(
      GraphEdgeIdV2.of(EdgeClass.AFFILIATED_WITH, orcidA, edgeTo, "enrichment-v1", Some(key)),
      id
    )
    assertNotEquals(
      GraphEdgeIdV2.of(EdgeClass.AFFILIATED_WITH, orcidA, edgeTo, "enrichment-v2", None),
      id
    )
    assertNotEquals(
      GraphEdgeIdV2.of(EdgeClass.HAS_TOPIC, orcidA, edgeTo, "enrichment-v1", None),
      id
    )
    assertNotEquals(
      GraphEdgeIdV2.of(EdgeClass.AFFILIATED_WITH, edgeTo, orcidA, "enrichment-v1", None),
      id,
      "a directed edge keeps its direction"
    )
    assert(GraphEdgeId.parse(id.value).isLeft, "v1 and v2 IDs never coincide")

  test("growth keeps the ID, increments the count and changes the digest"):
    val more = evidence :+ ref("orcid-person:p3")
    val grown = edgeV2.copy(
      evidenceCount = 3,
      representativeEvidenceIds = GraphEdgeV2.representativesFor(more, 8),
      evidenceSetDigest = GraphEdgeV2.evidenceSetDigest(more).toOption.get
    )
    assert(ok(grown))
    assertEquals(grown.edgeId, edgeV2.edgeId)
    assertNotEquals(grown.evidenceSetDigest, edgeV2.evidenceSetDigest)
    assertEquals(GraphEdgeV2.checkAgainstEvidence(grown, more), Vector.empty)
    assert(GraphEdgeV2.checkAgainstEvidence(edgeV2, more).nonEmpty, "the old edge is stale")

  test("evidence-set digest vectors, order independence, set semantics"):
    assertEquals(
      GraphEdgeV2.evidenceSetDigest(Vector(ref("orcid-person:p1"))),
      Right("sha256:bce5fba838d20514166e73d6703d869e1b9a3bab263e66de14712a10b9b564a3")
    )
    assertEquals(
      GraphEdgeV2.evidenceSetDigest(evidence),
      Right("sha256:9d5fe6feb41d2c91652ec8a4b4db7c75192f95407762a90f9e75a22cdef4e106")
    )
    assertEquals(
      GraphEdgeV2.evidenceSetDigest(evidence.reverse),
      GraphEdgeV2.evidenceSetDigest(evidence)
    )
    assert(GraphEdgeV2.evidenceSetDigest(evidence :+ evidence.head).isLeft)

  test("directionality: undirected must be ordered, self-loops rejected for every type"):
    EdgeClass.values.foreach { t =>
      val loop = edgeV2.copy(edgeType = t, toId = edgeV2.fromId)
      assert(codes(loop)(FindingCode.SELF_PAIR), s"$t self-loop")
    }
    def coauthor(a: StableRef, b: StableRef) =
      val id = GraphEdgeIdV2.of(EdgeClass.COAUTHORED_WITH, a, b, "p-v1", Some(key))
      edgeV2.copy(
        edgeId = id,
        fromId = a,
        toId = b,
        edgeType = EdgeClass.COAUTHORED_WITH,
        windowKey = Some(key),
        policyVersion = "p-v1",
        properties = Map(
          "jointPublicationCount" -> "2",
          "firstCollaborationYear" -> "2019",
          "lastCollaborationYear" -> "2021"
        ),
        evidenceRef = GraphEdgeV2.evidenceRefFor(id)
      )
    assert(ok(coauthor(orcidA, orcidB)), GraphEdgeV2.validate(coauthor(orcidA, orcidB)).toString)
    assert(codes(coauthor(orcidB, orcidA))(FindingCode.PAIR_ORDER_INVALID))
    val years = coauthor(orcidA, orcidB)
    assert(!ok(years.copy(properties = years.properties - "jointPublicationCount")))
    assert(!ok(years.copy(properties = years.properties.updated("firstCollaborationYear", "2022"))))
    assert(!ok(years.copy(properties = years.properties.updated("supportingWorkIds", "w1,w2"))))
    val directed = edgeV2.copy(fromId = edgeTo, toId = edgeFrom)
    assert(
      codes(directed)(FindingCode.MALFORMED_STABLE_ID),
      "reversed directed edge needs its own ID"
    )

  test("record rules: ID formula, evidenceRef, counts, representatives, digest form"):
    assert(ok(edgeV2))
    assert(codes(edgeV2.copy(policyVersion = "enrichment-v2"))(FindingCode.MALFORMED_STABLE_ID))
    assert(!ok(edgeV2.copy(evidenceRef = "graph-edge-evidence:other")))
    assert(!ok(edgeV2.copy(evidenceCount = 0, representativeEvidenceIds = Vector.empty)))
    assert(!ok(edgeV2.copy(representativeLimit = 0)))
    assert(!ok(edgeV2.copy(representativeLimit = 33)))
    assert(ok(edgeV2.copy(representativeLimit = 32)))
    assert(!ok(edgeV2.copy(representativeEvidenceIds = evidence.reverse)))
    assert(!ok(edgeV2.copy(representativeEvidenceIds = evidence.take(1))))
    assert(ok(edgeV2.copy(representativeLimit = 1, representativeEvidenceIds = evidence.take(1))))
    assert(!ok(edgeV2.copy(evidenceSetDigest = "sha256:abc")))
    assert(!ok(edgeV2.copy(properties = edgeV2.properties.updated("supportingWorkIds", "x"))))

  test("representatives: the min(K, n) code-point-smallest IDs"):
    val ids = (1 to 100).map(i => ref(f"orcid-person:p$i%03d")).toVector.reverse
    assertEquals(GraphEdgeV2.representativesFor(ids, 8), ids.reverse.take(8))
    assertEquals(GraphEdgeV2.representativesFor(ids.take(3), 8), ids.take(3).reverse)
    assertEquals(GraphEdgeV2.representativesFor(ids.take(8), 8).size, 8)

  test("checkAgainstEvidence reports count, representatives, digest and duplicates"):
    assertEquals(GraphEdgeV2.checkAgainstEvidence(edgeV2, evidence.reverse), Vector.empty)
    val fields =
      (es: Vector[StableRef]) => GraphEdgeV2.checkAgainstEvidence(edgeV2, es).map(_.field).toSet
    assert(fields(evidence :+ evidence.head)("evidence"))
    assert(fields(Vector.empty)("evidence"))
    assert(fields(evidence.take(1))("evidenceCount"))
    val swapped = Vector(evidence.head, ref("orcid-person:p0"))
    assert(fields(swapped)("representativeEvidenceIds"))
    assert(fields(swapped)("evidenceSetDigest"))

  test("hub edge: 100000 evidence IDs stay consistent and spread over at most 4096 buckets"):
    val ids = (0 until 100000).map(i => ref(s"orcid-person:hub$i")).toVector
    val digest = GraphEdgeV2.evidenceSetDigest(ids).toOption.get
    val hub = edgeV2.copy(
      evidenceCount = ids.size.toLong,
      representativeEvidenceIds = GraphEdgeV2.representativesFor(ids, 8),
      evidenceSetDigest = digest
    )
    assert(ok(hub))
    assertEquals(GraphEdgeV2.checkAgainstEvidence(hub, ids), Vector.empty)
    val buckets =
      ids.map(i => BucketedMultisetDigest.bucketOf(GraphEdgeV2.evidenceHash(i))).distinct
    assert(buckets.size <= 4096 && buckets.size > 4000, buckets.size.toString)

  test("evidence rows belong to their edge by edgeId, edgeType and windowKey"):
    assert(GraphEdgeEvidence.matchesEdge(evidenceRow, edgeV2))
    assert(!GraphEdgeEvidence.matchesEdge(evidenceRow.copy(edgeType = EdgeClass.HAS_TOPIC), edgeV2))
    assert(!GraphEdgeEvidence.matchesEdge(evidenceRow.copy(windowKey = Some(key)), edgeV2))
    assertEquals(GraphEdgeEvidence.validate(evidenceRow), Vector.empty)
