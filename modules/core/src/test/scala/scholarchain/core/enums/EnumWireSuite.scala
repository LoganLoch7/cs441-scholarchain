package scholarchain.core.enums

import scholarchain.core.json.ScholarJson
import scholarchain.core.validation.{ContractViolation, FindingCode}

/** The wire names of every contract enum are pinned: renaming or removing one is BREAKING. */
class EnumWireSuite extends munit.FunSuite:

  private def names[E](values: Array[E])(using ScholarJson.ReadWriter[E]): Vector[String] =
    values.toVector.map(v => ScholarJson.write(v).stripPrefix("\"").stripSuffix("\""))

  test("SourceType v1: DBLP, OPENALEX, CROSSREF, ORCID, SCHOLARCHAIN"):
    assertEquals(
      names(SourceType.values),
      Vector("DBLP", "OPENALEX", "CROSSREF", "ORCID", "SCHOLARCHAIN")
    )
    assertEquals(
      SourceType.values.toVector.map(_.namespace),
      Vector("dblp", "openalex", "crossref", "orcid", "scholarchain")
    )

  test("MatchOutcome is exactly README:531-534"):
    assertEquals(
      names(MatchOutcome.values),
      Vector("ACCEPTED", "REJECTED", "UNRESOLVED", "CONFLICT")
    )

  test("VerificationStatus is exactly README:1546"):
    assertEquals(
      names(VerificationStatus.values),
      Vector("VERIFIED", "PARTIALLY_SUPPORTED", "UNSUPPORTED", "CONFLICTING")
    )

  test("EvidenceType, CollaborationMetric and QueryOperation wire names"):
    assertEquals(
      names(EvidenceType.values),
      Vector("WORK_RECORD", "COAUTHOR_EDGE", "GRAPH_PATH", "METRIC", "MATCH_DECISION", "TEXT_CHUNK")
    )
    assertEquals(
      names(CollaborationMetric.values),
      Vector(
        "PUBLICATION_COUNT",
        "DISTINCT_COAUTHOR_COUNT",
        "TOTAL_COAUTHOR_OCCURRENCES",
        "AVERAGE_COAUTHORS_PER_PAPER",
        "MAXIMUM_COAUTHORS_ON_ONE_PAPER",
        "WEIGHTED_DEGREE",
        "SHORTEST_PATH_LENGTH",
        "COMPONENT_SIZE",
        "COMMUNITY",
        "BRIDGE_SCORE",
        "CROSS_COMMUNITY_DEGREE",
        "PARTICIPATION_COEFFICIENT",
        "CORENESS"
      )
    )
    assertEquals(
      names(QueryOperation.values),
      Vector(
        "RESEARCHER_RANKING",
        "MAXIMUM_TEAM_SIZE",
        "DIRECT_COAUTHORS",
        "SHORTEST_PATH",
        "COMPONENT_LOOKUP",
        "COMMUNITY_COMPARISON",
        "BRIDGE_RANKING",
        "TEMPORAL_COMPARISON",
        "TOPIC_FILTER",
        "INSTITUTION_FILTER",
        "SEMANTIC_EXPLANATION"
      )
    )

  test(
    "graph node and edge classes are exactly README:644-662; only COAUTHORED_WITH is undirected"
  ):
    assertEquals(
      names(NodeClass.values),
      Vector(
        "Researcher",
        "AuthorMention",
        "Work",
        "Venue",
        "Institution",
        "Topic",
        "TextChunk",
        "DatasetSnapshot"
      )
    )
    assertEquals(
      names(EdgeClass.values),
      Vector(
        "AUTHORED",
        "RESOLVES_TO",
        "COAUTHORED_WITH",
        "PUBLISHED_IN",
        "AFFILIATED_WITH",
        "HAS_TOPIC",
        "DERIVED_FROM",
        "SUPPORTED_BY"
      )
    )
    assertEquals(EdgeClass.values.toVector.filter(_.undirected), Vector(EdgeClass.COAUTHORED_WITH))

  test("an unknown enum value is rejected with UNKNOWN_ENUM_VALUE"):
    // Observed uPickle 4.4.3 behaviour: reader exceptions arrive wrapped in
    // upickle.core.TraceVisitor.TraceException; Wire.decode unwraps the cause chain.
    def finding(json: String) =
      val e = intercept[Exception](ScholarJson.read[SourceType](json))
      Iterator.iterate[Throwable](e)(_.getCause).takeWhile(_ != null).collectFirst {
        case v: ContractViolation => v.finding.code
      }
    assertEquals(finding("\"SEMANTIC_SCHOLAR\""), Some(FindingCode.UNKNOWN_ENUM_VALUE))
    assertEquals(
      finding("\"dblp\""),
      Some(FindingCode.UNKNOWN_ENUM_VALUE),
      "names are case-sensitive"
    )
