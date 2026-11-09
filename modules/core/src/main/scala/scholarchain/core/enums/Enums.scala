package scholarchain.core.enums

import scholarchain.core.json.ScholarJson

/** Source of a record. v1 values follow the human ruling: DBLP (mandatory seed, README:437) and the
  * enrichments OpenAlex, Crossref and ORCID (README:451), plus SCHOLARCHAIN for records derived by
  * the pipeline. Semantic Scholar and OpenCitations are deferred; adding a value is a minor change.
  * `namespace` is the stable-ID namespace of the source's native identifiers.
  */
enum SourceType(val namespace: String):
  case DBLP extends SourceType("dblp")
  case OPENALEX extends SourceType("openalex")
  case CROSSREF extends SourceType("crossref")
  case ORCID extends SourceType("orcid")
  case SCHOLARCHAIN extends SourceType("scholarchain")

object SourceType:
  given ScholarJson.ReadWriter[SourceType] =
    ScholarJson.enumReadWriter("SourceType", SourceType.values)

/** Entity-match outcomes, exactly README:531-534. */
enum MatchOutcome:
  case ACCEPTED, REJECTED, UNRESOLVED, CONFLICT

object MatchOutcome:
  given ScholarJson.ReadWriter[MatchOutcome] =
    ScholarJson.enumReadWriter("MatchOutcome", MatchOutcome.values)

/** Schemes of external identifiers kept next to (never folded into) ScholarChain IDs. These are
  * identifier roles, not record sources: `crossref:<DOI>` is a Crossref SOURCE record ID
  * ([[SourceType]]), while a DOI value is an ExternalIdentifier of scheme DOI. `token` is the
  * lowercase scheme name used in manifests (`doi`, `dblp-pid`, ...); the wire name is the case
  * name. ARXIV is kept because WorkRecord carries arXiv IDs (README:445, README:566). ISSN and ISBN
  * identify venues and books. OpenAlex is one scheme: the W/A/I/S prefix of an OpenAlex ID tells
  * the entity kinds apart.
  */
enum IdentifierScheme(val token: String):
  case DOI extends IdentifierScheme("doi")
  case DBLP_PID extends IdentifierScheme("dblp-pid")
  case OPENALEX extends IdentifierScheme("openalex")
  case ORCID extends IdentifierScheme("orcid")
  case ROR extends IdentifierScheme("ror")
  case CROSSREF_MEMBER extends IdentifierScheme("crossref-member")
  case ARXIV extends IdentifierScheme("arxiv")
  case ISSN extends IdentifierScheme("issn")
  case ISBN extends IdentifierScheme("isbn")

  /** Ringgold organization identifier (Phase 4): ORCID employments name Ringgold as a
    * disambiguation source next to ROR (observed in the committed ORCID sample).
    */
  case RINGGOLD extends IdentifierScheme("ringgold")

object IdentifierScheme:
  given ScholarJson.ReadWriter[IdentifierScheme] =
    ScholarJson.enumReadWriter("IdentifierScheme", IdentifierScheme.values)

/** Evidence item types. TEXT_CHUNK is README:2503; the others name the deterministic evidence kinds
  * of README:1533 (PROPOSED names).
  */
enum EvidenceType:
  case WORK_RECORD, COAUTHOR_EDGE, GRAPH_PATH, METRIC, MATCH_DECISION, TEXT_CHUNK

  /** Semantic context, which must never be treated as proof of a graph fact (README:1530). */
  def isSemantic: Boolean = this == TEXT_CHUNK

object EvidenceType:
  given ScholarJson.ReadWriter[EvidenceType] =
    ScholarJson.enumReadWriter("EvidenceType", EvidenceType.values)

/** Collaboration metrics (README:70-76, README:93-98, README:1515), kept separate (README:79). */
enum CollaborationMetric:
  case PUBLICATION_COUNT, DISTINCT_COAUTHOR_COUNT, TOTAL_COAUTHOR_OCCURRENCES,
    AVERAGE_COAUTHORS_PER_PAPER, MAXIMUM_COAUTHORS_ON_ONE_PAPER, WEIGHTED_DEGREE,
    SHORTEST_PATH_LENGTH, COMPONENT_SIZE, COMMUNITY, BRIDGE_SCORE, CROSS_COMMUNITY_DEGREE,
    PARTICIPATION_COEFFICIENT, CORENESS

object CollaborationMetric:
  given ScholarJson.ReadWriter[CollaborationMetric] =
    ScholarJson.enumReadWriter("CollaborationMetric", CollaborationMetric.values)

/** Allowlisted query-plan operations, the README:1503 list. */
enum QueryOperation:
  case RESEARCHER_RANKING, MAXIMUM_TEAM_SIZE, DIRECT_COAUTHORS, SHORTEST_PATH, COMPONENT_LOOKUP,
    COMMUNITY_COMPARISON, BRIDGE_RANKING, TEMPORAL_COMPARISON, TOPIC_FILTER, INSTITUTION_FILTER,
    SEMANTIC_EXPLANATION

object QueryOperation:
  given ScholarJson.ReadWriter[QueryOperation] =
    ScholarJson.enumReadWriter("QueryOperation", QueryOperation.values)

/** Claim verification outcomes, exactly README:1546. */
enum VerificationStatus:
  case VERIFIED, PARTIALLY_SUPPORTED, UNSUPPORTED, CONFLICTING

object VerificationStatus:
  given ScholarJson.ReadWriter[VerificationStatus] =
    ScholarJson.enumReadWriter("VerificationStatus", VerificationStatus.values)

/** Graph node classes, README:644-651 (wire names exactly as written there). */
enum NodeClass:
  case Researcher, AuthorMention, Work, Venue, Institution, Topic, TextChunk, DatasetSnapshot

object NodeClass:
  given ScholarJson.ReadWriter[NodeClass] =
    ScholarJson.enumReadWriter("NodeClass", NodeClass.values)

/** Graph edge classes, README:655-662. Only COAUTHORED_WITH is undirected (README:664). */
enum EdgeClass:
  case AUTHORED, RESOLVES_TO, COAUTHORED_WITH, PUBLISHED_IN, AFFILIATED_WITH, HAS_TOPIC,
    DERIVED_FROM, SUPPORTED_BY

  def undirected: Boolean = this == COAUTHORED_WITH

object EdgeClass:
  given ScholarJson.ReadWriter[EdgeClass] =
    ScholarJson.enumReadWriter("EdgeClass", EdgeClass.values)

/** Types of explicit identity links between researcher identities (human ruling): SAME_AS links two
  * ScholarChain identities found to be one researcher; HAS_EXTERNAL_ID links an identity to an
  * external identifier. Neither rewrites a previously issued ResearcherId.
  */
enum IdentityLinkType:
  case SAME_AS, HAS_EXTERNAL_ID

object IdentityLinkType:
  given ScholarJson.ReadWriter[IdentityLinkType] =
    ScholarJson.enumReadWriter("IdentityLinkType", IdentityLinkType.values)
