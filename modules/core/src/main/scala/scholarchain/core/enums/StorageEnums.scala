package scholarchain.core.enums

import scholarchain.core.config.VectorIndexes
import scholarchain.core.json.ScholarJson
import scholarchain.core.port.PortChecks
import scholarchain.core.validation.{ContractViolation, FindingCode, ValidationFinding}

// Phase 7 (storage adapters and loading) enums. Wire value = case name unless a `token` codec is
// documented. Adding a value is additive; renaming or removing one is BREAKING.

private[enums] object TokenCodec:
  /** Enum codec whose wire string is a lowercase token; unknown tokens are `UNKNOWN_ENUM_VALUE`. */
  def apply[E](kind: String, values: Array[E], token: E => String): ScholarJson.ReadWriter[E] =
    val byToken = values.iterator.map(v => token(v) -> v).toMap
    ScholarJson
      .readwriter[String]
      .bimap[E](
        token,
        s =>
          byToken.getOrElse(
            s,
            throw ContractViolation(
              ValidationFinding.of(
                FindingCode.UNKNOWN_ENUM_VALUE,
                kind,
                // the token is untrusted input (a manifest): echo it bounded and sanitised
                s"unknown $kind '${PortChecks.shown(String.valueOf(s), 32)}'"
              )
            )
          )
      )

/** Status of one load step in the run ledger. STARTED is the only non-terminal value. */
enum RunStepStatus:
  case STARTED, SUCCEEDED, FAILED, SKIPPED_UNCHANGED

  def terminal: Boolean = this != RunStepStatus.STARTED

object RunStepStatus:
  given ScholarJson.ReadWriter[RunStepStatus] =
    ScholarJson.enumReadWriter("RunStepStatus", RunStepStatus.values)

/** Vector distance metric of an index. Configuration token (`s3Vectors.distanceMetric`): `cosine` |
  * `euclidean`.
  *
  * UNVERIFIED service fact: that Amazon S3 Vectors accepts exactly the distance metrics `cosine`
  * and `euclidean` was not confirmed against the service documentation in this change (no network).
  */
enum VectorDistance(val token: String):
  case COSINE extends VectorDistance("cosine")
  case EUCLIDEAN extends VectorDistance("euclidean")

object VectorDistance:
  given ScholarJson.ReadWriter[VectorDistance] =
    ScholarJson.enumReadWriter("VectorDistance", VectorDistance.values)
  def fromToken(s: String): Option[VectorDistance] = values.find(_.token == s)

/** Vector element type. Token: `float32` (UNVERIFIED service fact: the only S3 Vectors data type).
  */
enum VectorDataType(val token: String):
  case FLOAT32 extends VectorDataType("float32")

object VectorDataType:
  given ScholarJson.ReadWriter[VectorDataType] =
    ScholarJson.enumReadWriter("VectorDataType", VectorDataType.values)
  def fromToken(s: String): Option[VectorDataType] = values.find(_.token == s)

/** The five vector indexes. `indexName` is the FIXED, REQUIRED index name (human decision,
  * 2026-11-28); it is a contract constant, not configuration. The wire value is the case name.
  *
  * The pre-existing configuration keys `scholarchain.s3Vectors.indexes.*` still parse as before;
  * [[VectorIndexKind.configuredNameMismatches]] reports where a configured name differs from the
  * required one, so a loader can fail closed instead of writing to a differently named index.
  */
enum VectorIndexKind(val indexName: String):
  case RESEARCHER_PROFILE extends VectorIndexKind("researcher-profile-v1")
  case COLLABORATION_COMMUNITY extends VectorIndexKind("collaboration-community-v1")
  case PAPER_ABSTRACT extends VectorIndexKind("paper-abstract-v1")
  case COLLABORATION_PATH extends VectorIndexKind("collaboration-path-v1")
  case TOPIC_INSTITUTION_SUMMARY extends VectorIndexKind("topic-institution-summary-v1")

  /** The name configured for this kind under `scholarchain.s3Vectors.indexes`. */
  def configuredName(indexes: VectorIndexes): String = this match
    case VectorIndexKind.RESEARCHER_PROFILE        => indexes.researchers
    case VectorIndexKind.COLLABORATION_COMMUNITY   => indexes.communities
    case VectorIndexKind.PAPER_ABSTRACT            => indexes.abstracts
    case VectorIndexKind.COLLABORATION_PATH        => indexes.paths
    case VectorIndexKind.TOPIC_INSTITUTION_SUMMARY => indexes.topicInstitutions

object VectorIndexKind:
  given ScholarJson.ReadWriter[VectorIndexKind] =
    ScholarJson.enumReadWriter("VectorIndexKind", VectorIndexKind.values)

  def fromIndexName(name: String): Option[VectorIndexKind] = values.find(_.indexName == name)

  /** `(kind, configured name)` of every kind whose configured name is not its required name. */
  def configuredNameMismatches(indexes: VectorIndexes): Vector[(VectorIndexKind, String)] =
    values.toVector.map(k => k -> k.configuredName(indexes)).filter((k, n) => n != k.indexName)

  /** Where the documents of one [[SummaryDocumentType]] go. */
  enum Assignment:
    /** Documents of the type are embedded into `kind`. */
    case Index(kind: VectorIndexKind)

    /** Documents of the type are deliberately not embedded into any of the five indexes. */
    case NotIndexed(reason: String)

  /** The mapping from the accepted summary document types to an index. Total over
    * [[SummaryDocumentType]] (a new document type does not compile until it is assigned here), and
    * explicit about what is NOT indexed:
    *   - RESEARCHER_PROFILE -> researcher-profile-v1;
    *   - WORK_SUMMARY -> paper-abstract-v1 (the Phase 6 work summary is the only per-paper text; no
    *     source abstract text exists in the export);
    *   - COMMUNITY_PROFILE -> collaboration-community-v1;
    *   - PATH_EXPLANATION -> collaboration-path-v1;
    *   - COMPONENT_PROFILE and TEMPORAL_COMPARISON -> not indexed: none of the five required
    *     indexes is defined for them (a component is not a community; a temporal comparison is not
    *     a profile, an abstract or a path).
    */
  def assignmentOf(t: SummaryDocumentType): Assignment = t match
    case SummaryDocumentType.RESEARCHER_PROFILE => Assignment.Index(RESEARCHER_PROFILE)
    case SummaryDocumentType.WORK_SUMMARY       => Assignment.Index(PAPER_ABSTRACT)
    case SummaryDocumentType.COMMUNITY_PROFILE  => Assignment.Index(COLLABORATION_COMMUNITY)
    case SummaryDocumentType.PATH_EXPLANATION   => Assignment.Index(COLLABORATION_PATH)
    case SummaryDocumentType.COMPONENT_PROFILE  =>
      Assignment.NotIndexed("no required index is defined for component profiles")
    case SummaryDocumentType.TEMPORAL_COMPARISON =>
      Assignment.NotIndexed("no required index is defined for temporal comparisons")

  /** The index of a document type, None when it is not indexed. */
  def indexOf(t: SummaryDocumentType): Option[VectorIndexKind] = assignmentOf(t) match
    case Assignment.Index(k)      => Some(k)
    case Assignment.NotIndexed(_) => None

  /** What feeds one index. */
  enum Source:
    /** The index is fed by `semantic_summary` rows of these document types (never empty). */
    case Documents(types: Vector[SummaryDocumentType])

    /** The index is REQUIRED but nothing in the accepted export can feed it. A loader must report
      * it as having no source; it must never fill it from another document type.
      */
    case NoSource(reason: String)

  /** The source of every index, derived from [[assignmentOf]]. `topic-institution-summary-v1` has
    * no source: no topic or institution summary document type exists, and the accepted export has
    * no topic evidence (`topic` and `has_topic` are empty for a missing source).
    */
  def sourceOf(kind: VectorIndexKind): Source =
    val types = SummaryDocumentType.values.toVector.filter(t => indexOf(t).contains(kind))
    if types.nonEmpty then Source.Documents(types)
    else Source.NoSource(s"no summary document type is assigned to ${kind.indexName}")

/** Compression of one load-exchange file. Wire token: `none` | `gzip` (both readable with the JDK
  * alone; storage has no other codec).
  */
enum LoadCompression(val token: String):
  case NONE extends LoadCompression("none")
  case GZIP extends LoadCompression("gzip")

object LoadCompression:
  given ScholarJson.ReadWriter[LoadCompression] =
    TokenCodec("LoadCompression", LoadCompression.values, (c: LoadCompression) => c.token)
  def fromToken(s: String): Option[LoadCompression] = values.find(_.token == s)

/** The five per-researcher, per-window tables of the DynamoDB handoff descriptor that the
  * `ResearcherMetricCache` port serves, with the exported table name and row schema version.
  */
enum ResearcherMetricKind(val tableName: String, val rowSchemaVersion: String):
  case COLLABORATION_METRICS
      extends ResearcherMetricKind(
        "researcher_collaboration_metrics",
        "researcher-collaboration-metrics-v1"
      )
  case COMPONENT_MEMBERSHIP
      extends ResearcherMetricKind("component_membership", "component-membership-v1")
  case COMMUNITY_MEMBERSHIP
      extends ResearcherMetricKind("community_membership", "community-membership-v1")
  case BRIDGE_MEASURE extends ResearcherMetricKind("bridge_measure", "bridge-measure-v1")
  case K_CORE extends ResearcherMetricKind("k_core", "k-core-v1")

object ResearcherMetricKind:
  given ScholarJson.ReadWriter[ResearcherMetricKind] =
    ScholarJson.enumReadWriter("ResearcherMetricKind", ResearcherMetricKind.values)

  def fromTableName(name: String): Option[ResearcherMetricKind] = values.find(_.tableName == name)
