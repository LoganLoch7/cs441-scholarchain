package scholarchain.core.config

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
    secretRefs: Map[String, String]
)

final case class ApplicationConfig(environment: String, region: String)

final case class StorageConfig(
    rawBucket: String,
    curatedBucket: String,
    graphBucket: String,
    ragBucket: String
)

final case class NeptuneConfig(endpoint: String, port: Int, queryTimeoutMs: Int)

final case class VectorIndexes(
    researchers: String,
    communities: String,
    abstracts: String,
    paths: String,
    topicInstitutions: String
)

final case class S3VectorsConfig(vectorBucket: String, indexes: VectorIndexes)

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
