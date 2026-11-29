package scholarchain.core.config

import scholarchain.core.enums.VectorDistance
import scholarchain.core.time.TimeWindow

/** Typed ScholarChain configuration. The key shape follows README:2633-2680 (under the HOCON root
  * `scholarchain`), plus `graph`, `ingestion` and `secretRefs`. No value of the README:1078 list
  * (bucket names, endpoints, thresholds, model IDs, AWS account IDs, graph windows, bridge
  * parameters) has a default in code or in core's reference.conf.
  */
final case class ScholarChainConfig(
    configVersion: Int,
    application: ApplicationConfig,
    storage: StorageConfig,
    neptune: NeptuneConfig,
    s3Vectors: S3VectorsConfig,
    entityResolution: EntityResolutionConfig,
    retrieval: RetrievalConfig,
    models: ModelsConfig,
    operations: OperationsConfig,
    graph: GraphConfig,
    ingestion: IngestionConfig,
    blocking: BlockingConfig,
    secretRefs: Map[String, String],
    dynamoTables: Option[DynamoTablesConfig] = None
)

final case class ApplicationConfig(environment: String, region: String)

/** The four bucket names (README:2639-2645) and, optionally (Phase 7), the bucket and key prefix of
  * each of the six data areas (`layout`).
  */
final case class StorageConfig(
    rawBucket: String,
    curatedBucket: String,
    graphBucket: String,
    ragBucket: String,
    layout: Option[S3LayoutConfig] = None
)

/** One S3 location: a bucket and a key prefix (empty, or ending with `/`; the key grammar of
  * `scholarchain.core.port.ObjectKey`).
  */
final case class S3LocationConfig(bucket: String, prefix: String)

/** The S3 layout of the six data areas (Phase 7; `scholarchain.storage.layout`). When the block is
  * present all six locations are required; none has a default. Config keys: `raw`, `curated`,
  * `graph`, `semanticContext`, `reports`, `logs`, each `{ bucket, prefix }`.
  */
final case class S3LayoutConfig(
    raw: S3LocationConfig,
    curated: S3LocationConfig,
    graph: S3LocationConfig,
    semanticContext: S3LocationConfig,
    reports: S3LocationConfig,
    logs: S3LocationConfig
)

/** `iamAuth` (Neptune IAM database authentication: requests are SigV4-signed for service
  * `neptune-db`), `loaderRoleArn` (the IAM role the Neptune bulk loader assumes to read S3) and
  * `bulkLoadS3Prefix` (`s3://<bucket>/<prefix>/`, where bulk-load files are staged) are optional
  * (Phase 7); `ConfigSection.NEPTUNE_RUNTIME` requires `iamAuth`, `ConfigSection.NEPTUNE_BULK_LOAD`
  * requires the other two. None has a default.
  */
final case class NeptuneConfig(
    endpoint: String,
    port: Int,
    queryTimeoutMs: Int,
    iamAuth: Option[Boolean] = None,
    loaderRoleArn: Option[String] = None,
    bulkLoadS3Prefix: Option[String] = None
)

final case class VectorIndexes(
    researchers: String,
    communities: String,
    abstracts: String,
    paths: String,
    topicInstitutions: String
)

/** `dimension` (1..4096) and `distanceMetric` (`cosine` | `euclidean`) describe the vector indexes
  * (Phase 7); optional, required by `ConfigSection.VECTOR_RUNTIME`, no default. The index NAMES are
  * fixed by `scholarchain.core.enums.VectorIndexKind`; `indexes` keeps parsing as before, and
  * `VectorIndexKind.configuredNameMismatches` reports a configured name that differs.
  */
final case class S3VectorsConfig(
    vectorBucket: String,
    indexes: VectorIndexes,
    dimension: Option[Int] = None,
    distanceMetric: Option[VectorDistance] = None
)

/** DynamoDB table names of the operational stores (Phase 7; `scholarchain.dynamoTables`). When the
  * block is present all six names are required; none has a default.
  */
final case class DynamoTablesConfig(
    runLedger: String,
    artifactRegistry: String,
    evidence: String,
    entityLinkCache: String,
    querySessions: String,
    researcherMetrics: String
)

/** Optional configuration sections a process may require ([[ConfigLoader.loadRequiring]]). */
enum ConfigSection:
  case NEPTUNE_RUNTIME, NEPTUNE_BULK_LOAD, VECTOR_RUNTIME, DYNAMO_TABLES, S3_LAYOUT

final case class EntityResolutionConfig(
    policyVersion: String,
    acceptThreshold: Double,
    rejectThreshold: Double,
    llmBandMin: Double,
    llmBandMax: Double
)

final case class RetrievalConfig(
    graphLimit: Int,
    vectorLimit: Int,
    contextTokenBudget: Int,
    fusionPolicyVersion: String
)

final case class ModelsConfig(
    embeddingModel: String,
    synthesisModel: String,
    verificationModel: String
)

final case class OperationsConfig(
    synchronousDeadlineMs: Int,
    maxWorkflowRetries: Int,
    maxConcurrentLlmCalls: Int
)

/** Graph windows, bridge algorithm and parameters, and the representative-work limit K of coauthor
  * edges; all configuration (README:1078).
  */
final case class GraphConfig(
    windows: Vector[TimeWindow],
    bridgeAlgorithm: String,
    bridgeParameters: Map[String, String],
    representativeWorkLimit: Int
)

/** Ingestion policy values: the LARGE_TEAM threshold (README:1155), the minimum plausible year
  * (PROPOSED policy; the maximum is the snapshot year plus one) and `maxPairExpansionTeamSize`
  * (Phase 4, D-g): a work with MORE authors than this is not expanded into author-mention pair
  * candidates (`PairRules.pairExpansionAllowed`); the work itself is kept. All three are explicit
  * evaluation configuration, never universal domain constants, and have no default.
  */
final case class IngestionConfig(
    largeTeamThreshold: Int,
    minYear: Int,
    maxPairExpansionTeamSize: Int
)

/** blocking-v1 bounds (entity-resolution-engineer specification, section 3). `version` must equal
  * `Blocking.Version`, so a job never runs one blocking version under another's configuration.
  * `maxBlockSize` (oversize iff more distinct members) and `coauthorContextMaxTeamSize` (no
  * coauthor-context keys or features for larger teams) are match-policy evaluation settings with no
  * default; the producing stage records `maxBlockSize` in its run manifest.
  */
final case class BlockingConfig(
    version: String,
    maxBlockSize: Int,
    coauthorContextMaxTeamSize: Int
)

enum ConfigErrorCode:
  case PARSE_ERROR, UNSUPPORTED_CONFIG_VERSION, MISSING, WRONG_TYPE, INVALID_VALUE,
    SECRET_VALUE_KEY

final case class ConfigError(path: String, code: ConfigErrorCode, detail: String)
