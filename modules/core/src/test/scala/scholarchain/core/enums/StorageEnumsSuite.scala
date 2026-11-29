package scholarchain.core.enums

import scholarchain.core.config.VectorIndexes
import scholarchain.core.json.ScholarJson

/** Phase 7 enums: the five fixed vector index names, the document-type mapping (including "no
  * source"), and wire values.
  */
class StorageEnumsSuite extends munit.FunSuite:

  test("the five vector indexes have exactly the required names"):
    assertEquals(
      VectorIndexKind.values.toVector.map(k => k.toString -> k.indexName),
      Vector(
        "RESEARCHER_PROFILE" -> "researcher-profile-v1",
        "COLLABORATION_COMMUNITY" -> "collaboration-community-v1",
        "PAPER_ABSTRACT" -> "paper-abstract-v1",
        "COLLABORATION_PATH" -> "collaboration-path-v1",
        "TOPIC_INSTITUTION_SUMMARY" -> "topic-institution-summary-v1"
      )
    )
    VectorIndexKind.values.foreach { k =>
      assertEquals(VectorIndexKind.fromIndexName(k.indexName), Some(k))
      assertEquals(ScholarJson.write(k), s"\"$k\"")
      assertEquals(ScholarJson.read[VectorIndexKind](s"\"$k\""), k)
    }
    assertEquals(VectorIndexKind.fromIndexName("researcher-profile"), None)
    assertEquals(VectorIndexKind.fromIndexName("RESEARCHER_PROFILE"), None)
    intercept[Exception](ScholarJson.read[VectorIndexKind]("\"WORK_SUMMARIES\""))

  test("every accepted summary document type is assigned: to an index, or explicitly to none"):
    import VectorIndexKind.*
    assertEquals(
      SummaryDocumentType.values.toVector.map(t => t -> indexOf(t)),
      Vector(
        SummaryDocumentType.RESEARCHER_PROFILE -> Some(RESEARCHER_PROFILE),
        SummaryDocumentType.WORK_SUMMARY -> Some(PAPER_ABSTRACT),
        SummaryDocumentType.COMPONENT_PROFILE -> None,
        SummaryDocumentType.COMMUNITY_PROFILE -> Some(COLLABORATION_COMMUNITY),
        SummaryDocumentType.PATH_EXPLANATION -> Some(COLLABORATION_PATH),
        SummaryDocumentType.TEMPORAL_COMPARISON -> None
      )
    )
    SummaryDocumentType.values.foreach { t =>
      assignmentOf(t) match
        case Assignment.Index(k)           => assertEquals(indexOf(t), Some(k))
        case Assignment.NotIndexed(reason) =>
          assert(reason.nonEmpty)
          assertEquals(indexOf(t), None)
    }
    // no two document types share an index, so an index holds one kind of document
    val assigned = SummaryDocumentType.values.toVector.flatMap(indexOf)
    assertEquals(assigned.distinct, assigned)

  test("topic-institution-summary-v1 has NO SOURCE; it is never silently fed by another type"):
    import VectorIndexKind.*
    sourceOf(TOPIC_INSTITUTION_SUMMARY) match
      case Source.NoSource(reason) =>
        assert(reason.contains("topic-institution-summary-v1"), reason)
      case other => fail(s"expected NoSource, got $other")
    assert(!SummaryDocumentType.values.exists(t => indexOf(t).contains(TOPIC_INSTITUTION_SUMMARY)))
    assertEquals(
      VectorIndexKind.values.toVector.filter(k => sourceOf(k).isInstanceOf[Source.NoSource]),
      Vector(TOPIC_INSTITUTION_SUMMARY)
    )
    assertEquals(
      sourceOf(PAPER_ABSTRACT),
      Source.Documents(Vector(SummaryDocumentType.WORK_SUMMARY))
    )
    assertEquals(
      sourceOf(RESEARCHER_PROFILE),
      Source.Documents(Vector(SummaryDocumentType.RESEARCHER_PROFILE))
    )

  test("configured index names are compared with the required names, never substituted"):
    val required = VectorIndexes(
      researchers = "researcher-profile-v1",
      communities = "collaboration-community-v1",
      abstracts = "paper-abstract-v1",
      paths = "collaboration-path-v1",
      topicInstitutions = "topic-institution-summary-v1"
    )
    assertEquals(VectorIndexKind.configuredNameMismatches(required), Vector.empty)
    val other = required.copy(abstracts = "fixture-abstracts", paths = "collaboration-path-v2")
    assertEquals(
      VectorIndexKind.configuredNameMismatches(other),
      Vector(
        VectorIndexKind.PAPER_ABSTRACT -> "fixture-abstracts",
        VectorIndexKind.COLLABORATION_PATH -> "collaboration-path-v2"
      )
    )
    assertEquals(VectorIndexKind.PAPER_ABSTRACT.configuredName(other), "fixture-abstracts")
    assertEquals(VectorIndexKind.PAPER_ABSTRACT.indexName, "paper-abstract-v1")

  test("distance, data type, compression and step status: tokens and wire values"):
    assertEquals(VectorDistance.values.toVector.map(_.token), Vector("cosine", "euclidean"))
    assertEquals(VectorDistance.fromToken("cosine"), Some(VectorDistance.COSINE))
    assertEquals(VectorDistance.fromToken("COSINE"), None)
    assertEquals(VectorDistance.fromToken("dotproduct"), None)
    assertEquals(ScholarJson.write(VectorDistance.EUCLIDEAN), "\"EUCLIDEAN\"")
    assertEquals(VectorDataType.fromToken("float32"), Some(VectorDataType.FLOAT32))
    assertEquals(VectorDataType.fromToken("float64"), None)
    assertEquals(ScholarJson.write(LoadCompression.GZIP), "\"gzip\"")
    assertEquals(ScholarJson.read[LoadCompression]("\"none\""), LoadCompression.NONE)
    intercept[Exception](ScholarJson.read[LoadCompression]("\"NONE\""))
    assertEquals(
      RunStepStatus.values.toVector.map(_.toString),
      Vector("STARTED", "SUCCEEDED", "FAILED", "SKIPPED_UNCHANGED")
    )
    intercept[Exception](ScholarJson.read[RunStepStatus]("\"LOADED\""))

  test("the metric kinds name the five DynamoDB descriptor tables and their row versions"):
    assertEquals(
      ResearcherMetricKind.values.toVector.map(k => (k.toString, k.tableName, k.rowSchemaVersion)),
      Vector(
        (
          "COLLABORATION_METRICS",
          "researcher_collaboration_metrics",
          "researcher-collaboration-metrics-v1"
        ),
        ("COMPONENT_MEMBERSHIP", "component_membership", "component-membership-v1"),
        ("COMMUNITY_MEMBERSHIP", "community_membership", "community-membership-v1"),
        ("BRIDGE_MEASURE", "bridge_measure", "bridge-measure-v1"),
        ("K_CORE", "k_core", "k-core-v1")
      )
    )
    assertEquals(ResearcherMetricKind.fromTableName("k_core"), Some(ResearcherMetricKind.K_CORE))
    assertEquals(ResearcherMetricKind.fromTableName("community"), None)
