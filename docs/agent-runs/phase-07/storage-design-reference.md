# Phase 7 - Storage design reference (DRAFT, outside the repository)

**Status: DRAFT by the main orchestrator session for the human architect's review. Not a gate record.**
The course asks to "Report schemas, keys, indexes, metadata fields, batch sizes, retry policy, idempotency strategy,
service limits captured from current documentation, and cleanup procedures." Every design fact below was extracted
from the frozen candidate's source by a read-only agent on 2026-11-28 and carries a `file:line` location; the
orchestrator spot-checked the coauthor-edge properties only. **Nothing here has been observed against an AWS
service.** Service limits and their sources: `../evidence/aws-docs-facts-20261128.md` (official AWS pages read
2026-11-28; NOT FOUND items listed there).

Abbreviations: `ST` = `modules/storage/src/main/scala/scholarchain/storage/`,
`CO` = `modules/core/src/main/scala/scholarchain/core/`, `TF` = `infra/terraform/stacks/storage/`.

## 1. Ordinary S3
- **Areas and prefixes:** `raw/`, `curated/`, `graph/`, `semantic-context/`, `reports/`, `logs/`
  (`CO/port/ObjectStore.scala:70-77`; `ST/s3/S3Layout.scala:20-26`). Bucket and prefix per area come only from
  configuration `scholarchain.storage.layout` (`S3Layout.scala:16-18`). Two areas may share a bucket only under
  non-nesting prefixes (:85-93).
- **Versioned key:** `s3://<area bucket>/<area prefix>runs/<runId>/<relative path>`; `runId` = `run-<uuid4>`; the
  version of an artifact is its run (`S3Layout.scala:30-54`). Key grammar `[A-Za-z0-9/._-]+`, at most 1,024 bytes
  (`CO/port/ObjectStore.scala:23-25`).
- **What the loader writes** (`ST/load/Loader.scala:94-114`):
  - `raw/`, `logs/`: RESERVED, nothing written.
  - `curated/`: `load-exchange/<converterRunId>/…`, `source-export/<exportRunId>/export-manifest.json`.
  - `graph/`: `neptune/csv/<kind>-<Label>-<n>.csv[.gz]`, `neptune/neptune-bulk-load-manifest.json`.
  - `semantic-context/`: `texts/chunk-v1-<hex>.txt` (one object per chunk), `texts-index.jsonl`,
    `vector-input/vector-inputs.jsonl`, `vector-input/vector-input-manifest.json`.
  - `reports/`: `run-manifest.json`, `load-report.json`, `load-report.txt`, `rejected/<name>.jsonl`.
- **Idempotency:** create-only writes send `If-None-Match: *` (`ST/s3/S3ObjectStore.scala:56-60, 98`). 200 =
  created; 412 = exists, then SHA-256 is compared and the result is `AlreadyPresentSameContent` or
  `ConflictDifferentContent` (never overwritten); 409 is retried. Plain overwrite is used for mutable pointers only
  (:61). `RunArtifacts.put` validates the `ArtifactRecord`, writes create-only, then registers the record
  (`S3Layout.scala:108-149`).
- **Content hashes:** every PUT carries `x-amz-checksum-sha256` and user metadata `x-amz-meta-sha256`; a GET whose
  bytes do not match is `Malformed` (`S3ObjectStore.scala:52-55, 91-95, 154-155, 172`).
- **Bounds:** GET bounded by the caller's `maxBytes` (`TOO_LARGE` otherwise) (:72-73, 136-151); list page 1,000 keys
  (:215-217). A maximum PUT object size: NOT FOUND in code.
- **Missing object:** only 404 is "absent"; 403 is `AccessDenied` (`S3ObjectStore.scala:63-70`). See limitation L4.

## 2. DynamoDB
All six tables: `pk` (S), `sk` (S); each item holds the full canonical wire line in `record` plus `schemaVersion`
(`ST/dynamo/DynamoLayout.scala:9-34, 101-144`). The offline Terraform stack matches (`TF/dynamodb.tf`, `TF/variables.tf:125-142`).

| Table | pk / sk | Other attributes | Write condition | Access pattern |
|---|---|---|---|---|
| runLedger | `<runId>` / `<step>\|<loadKey>` | `version`, `status`, `contentHash`, `succeededContentKey` (only when SUCCEEDED) | begin `attribute_not_exists(pk)`; finish `version = :expected` | steps of a run; "has this content already succeeded?" through the GSI |
| artifactRegistry | `<runId>` / `s3uri-sha256:<hex>` (fixed 77 bytes, because a URI can exceed the 1,024-byte sort-key limit) | `s3Uri` | `attribute_not_exists(pk)` | artifacts of a run; one artifact by URI |
| evidence | `<bundleId>` / `"bundle"` | - | `attribute_not_exists(pk)`; no expiry (evidence stays citable) | bundle by id |
| entityLinkCache | `<graphRunId>` / `<nameKey>` (≤ 256 UTF-16 units) | `expiresAtEpochSeconds` | unconditional (last writer wins; disposable) | name lookup within a served graph |
| querySessions | `<sessionId>` / `"session"` | `version`, `expiresAtEpochSeconds` | create `attribute_not_exists(pk) OR expiresAtEpochSeconds <= :now`; update `version = :expected AND expiresAtEpochSeconds > :now` | session by id |
| researcherMetrics | `<sourceExportRunId>\|<researcherId>` / `<windowKey>\|<kind>` | `kind`, `researcherId`, `windowKey`, `sourceExportRunId`, `communityStatus` | `attribute_not_exists(pk)`; a different stored row is ConditionFailed | all metrics of a researcher; one window by `begins_with` |

- **Index:** one GSI, `bySucceededContent` on runLedger: partition key `succeededContentKey`, no sort key,
  projection ALL, sparse, eventually consistent (a miss costs a redundant load, never a wrong skip)
  (`DynamoLayout.scala:37-43, 89`). At most 5 candidates read (`ST/dynamo/StateStores.scala:210`).
- **TTL:** `expiresAtEpochSeconds` on entityLinkCache and querySessions only; readers also filter expired items
  because DynamoDB deletes late (`DynamoLayout.scala:61-63`; `TF/dynamodb.tf:57-64`).
- **Writes:** one conditional PutItem per item; BatchWriteItem deliberately not used (no conditions)
  (`ST/dynamo/DynamoClient.scala:26-27`). A failed condition is returned as `ConditionFailed` and never retried (:29-30, 65-68).
- **Size handling:** checked before sending: pk ≤ 2,048 bytes, sk ≤ 1,024 bytes, item ≤ 380,000 bytes (the 400 KB
  service limit minus a 20,000-byte margin; estimated size). Codes `ITEM_TOO_LARGE`, `KEY_OUT_OF_RANGE`,
  `INVALID_ITEM` (`ST/dynamo/Items.scala:99-161`). An evidence bundle over the limit is refused; overflow to S3 is
  NOT built (`StateStores.scala:248-251`).
- **Reads:** GetItem and base-table Query with `ConsistentRead: true`; the GSI query is eventually consistent
  (`DynamoClient.scala:70-78, 93-96`). Query page 500 items, at most 1,000 rounds; a partition query asks for
  `maxItems + 1` and answers `RESULT_TOO_LARGE` rather than truncate (:120-123, 218-225, 267-268).
- **Batch sizes:** metric cache port `MaxBatchGet = 100`, `MaxBatchPut = 1000` (`CO/port/StatePorts.scala:219-220`);
  loader metric batch 500 (`ST/load/Loader.scala:1244`); `MaxArtifactsPerRun = 10000` (`StateStores.scala:245`).
- **Terraform:** PAY_PER_REQUEST; SSE `aws/dynamodb`; deletion protection = `!allow_destroy`; PITR default off;
  names `scholarchain-<env>-<suffix>` (`TF/dynamodb.tf:18-73`).
- UNVERIFIED in code: the SigV4 service name `dynamodb` and host form (`DynamoClient.scala:21-33`).

## 3. S3 Vectors
- **Indexes (fixed constants):** `researcher-profile-v1`, `collaboration-community-v1`, `paper-abstract-v1`,
  `collaboration-path-v1`, `topic-institution-summary-v1` (`CO/enums/StorageEnums.scala:75-80`). The factory fails
  closed if configured names differ (`ST/vectors/S3VectorsStore.scala:167-168`).
- **Document type to index:** RESEARCHER_PROFILE → researcher-profile-v1; WORK_SUMMARY → paper-abstract-v1;
  COMMUNITY_PROFILE → collaboration-community-v1; PATH_EXPLANATION → collaboration-path-v1; COMPONENT_PROFILE and
  TEMPORAL_COMPARISON not indexed; topic-institution-summary-v1 NO SOURCE (`ST/load/VectorPrep.scala:267-270`).
- **Dimension / metric:** configuration `s3Vectors.dimension` (1-4096) and `s3Vectors.distanceMetric`
  (`cosine`|`euclidean`), no default (`CO/config/ScholarChainConfig.scala:82-92`); data type `float32`. Before the
  first write the adapter calls GetIndex and checks all three (`S3VectorsStore.scala:169-172`). Index creation is
  Terraform, not adapter code (`TF/s3vectors.tf`).
- **Vector key:** the ChunkId `chunk:v1:<64 hex>`, content-derived, the same in every run (`CO/port/Vectors.scala:72-84`).
- **Metadata fields** (one record for every index; `Vectors.scala:86-148`):
  - filterable (10): `subjectId`, `documentType`, `researcherIds`, `windowKey`, `windowStartYear`, `windowEndYear`,
    `topicIds`, `institutionIds`, `communityId`, `sourceDataset`;
  - non-filterable (4): `textS3Uri`, `textHash`, `embeddingModel`, `runId`;
  - lists capped at 16 ids; empty lists omitted on the wire; **the text itself is never metadata**.
  - In J5: `topicIds` always empty; `sourceDataset` = the row's `dataScope` (ruling Q4) (`VectorPrep.scala:232-265`).
- **Metadata budget:** filterable ≤ 2,048 bytes (the CLASSIC limit, chosen although ENHANCED allows 40 KB)
  (`Vectors.scala:20-23, 128-132`).
- **Batch sizes:** PutVectors 500 per call; GetVectors 100 keys; payload capped at 16 MiB (service 20 MiB); 64
  isolation calls; 64 query pages (`Vectors.scala:367, 398`; `S3VectorsStore.scala:139-150`).
- **Query:** `topK` within 1..min(`retrieval.vectorLimit`, 100); out-of-range is rejected, never clamped. 100 is
  an owner-chosen one-page bound (the service allows 10,000 with paging). Filter depth ≤ 4, ≤ 50 values
  (`Vectors.scala:248-250, 339-382`).
- **Idempotency:** read-before-write: same key with the same `textHash` and `embeddingModel` → skip; different text
  or model → reject (`KEY_CONFLICT`); new key → write. Not atomic; assumes one loader per index
  (`Vectors.scala:400-423`; `S3VectorsStore.scala:174-199`).
- **Rejected vectors:** a sub-batch refused with 400 `ValidationException` is halved until the bad vectors are
  isolated. Record `rejected-vector-v1` (JSON lines): `loadRunId`, `sourceExportRunId`, `index`, `key`,
  `reasonCode`, `reason`, optional `textHash` (`ST/vectors/RejectedVectors.scala:19-63`). Reason codes:
  `DIMENSION_MISMATCH`, `NON_FINITE_VALUE`, `ZERO_VECTOR`, `METADATA_TOO_LARGE`, `INVALID_RECORD`, `KEY_CONFLICT`,
  `PAYLOAD_TOO_LARGE`, `SERVICE_REJECTED`, `SERVICE_REJECTED_BATCH`, `DUPLICATE_KEY_IN_INPUT`
  (`ST/vectors/VectorPlanning.scala:25-52`). SERVICE_REJECTED_BATCH vectors may already be written (retryable).

## 4. Neptune
- **Vertices** (`ST/neptune/NeptuneGraphModel.scala:134-244`): `Researcher`, `Work`, `AuthorMention`, `Venue`,
  `Institution`, `Topic` with `~id` = the Spark export id; `CoauthorSupport`
  (`coauthor-edge-support:<edgeId>|<workId>`), `EdgeEvidence` (`graph-edge-evidence:<edgeId>|<evidenceId>`),
  `GraphRun` (`graph-run:<graphRunId>`, exactly one).
- **Edges** (:248-330): `AUTHORED` Researcher|AuthorMention → Work; `COAUTHORED_WITH` Researcher → Researcher
  (stored once per window with researcherA < researcherB, matched undirected); `AFFILIATED_WITH` Researcher →
  Institution; `HAS_TOPIC` Work → Topic (ids = export edge ids); derived `SUPPORTED_BY`
  (`supported-by:<edgeId>|<workId>`) CoauthorSupport → Work; derived `PUBLISHED_IN` (`published-in:<workId>`)
  Work → Venue. **Reserved, not built: `RESOLVES_TO`, `DERIVED_FROM`** (:333-334).
- **COAUTHORED_WITH properties** (:272-276): `windowKey`, `jointPublicationCount` (Long),
  `firstCollaborationYear`, `lastCollaborationYear` (Int), `supportRef` (the scalar evidence pointer). Array fields
  such as `representativeWorkIds` live only inside `record`, because Neptune edge properties must be scalar.
- **Provenance:** every element carries `record` (the full source wire line) and `sourceExportRunId` (:89-94).
  `graphRunId` is a content id from the export run and the exchange-manifest SHA-256 (:351-375).
- **CSV** (`ST/neptune/GremlinCsv.scala:12-40`): dialect `gremlin-csv-rfc4180-v1`; vertex header
  `~id,~label,<name>:<Type>(single),…`; edge header `~id,~from,~to,~label,<name>:<Type>,…`; types String, Int,
  Long, Double, Bool; RFC 4180 quoting; UTF-8 without BOM; `\n`; absent value = empty field; file size default 64 MiB.
- **Loader request** (`ST/neptune/NeptuneBulkLoad.scala:55-99`): `format=csv`, `failOnError=TRUE`,
  `parallelism=MEDIUM`, `updateSingleCardinalityProperties=FALSE`, `queueRequest=FALSE`, `mode` not sent (service
  default AUTO), plus `source`, `iamRoleArn`, `region`. **The client is never invoked against AWS in Phase 7** (:312).
- **Manifest `neptune-bulk-load-manifest-v1`** (:146-209): `loadStatus` always `PREPARED_NOT_SUBMITTED`;
  `reloadIdempotency` always `UNVERIFIED`; `readSideStatus`; `dryRun`, `scratchCandidate`, `dataScope`; ids
  (`bulkLoadId`, `graphRunId`, `loadRunId`, source export and exchange run ids and manifest hashes); per-file key,
  kind, label, rows, size, SHA-256; totals; checks; venue counters; the loader request JSON; provenance.
- **Read side:** 18 read-only openCypher templates, all starting with MATCH, values passed as parameters
  (`ST/neptune/OpenCypherClient.scala:70-189`): `graph.run.v1`; six by-id lookups (`researchers`, `works`,
  `author-mentions`, `venues`, `institutions`, `topics`); `researchers-by-name`; `authored-by`; `authors-of`;
  `coauthor-edges`; `coauthor-edge`; `edge-support`; `relations.affiliated-with`; `relations.has-topic`;
  `edge-evidence`; `works-published-in`; `path-frontier`. Static LIMIT literals only; write words, LIMIT/SKIP
  parameters and SHORTESTPATH are forbidden in template text (:33-34, 192-208). **UNVERIFIED against Neptune.**
- **Bounds:** `MaxGraphLimit = 5000`; pointer re-read after 30 s; call deadline 30 s
  (`ST/neptune/NeptuneGraphStore.scala:423-429`); `MaxPathHops = 6`, `MaxPathExpansionEdges = 20000`,
  `MaxBatchIds = 100` (`CO/port/GraphStore.scala:226-256`); request timeout = `neptune.queryTimeoutMs`.
  Timeouts and memory-limit errors are not retried (`OpenCypherClient.scala:249-252`).

## 5. Retry policy and credentials
- **Default:** 4 attempts, 100 ms base, 5,000 ms cap, 20,000 ms total; equal jitter (wait = ceiling/2 + jitter,
  ceiling = min(cap, base·2^(n-1))); `Retry-After` honoured up to 3,600 s; a wait that would exceed the total is not
  started; an interrupt stops the loop (`ST/aws/AwsSupport.scala:62-157, 269-290`).
- **Retryable:** Throttled (429 or a throttle code), Unavailable (5xx, S3 409 and conflict codes), Timeout (408 or
  a timeout code). **Not retried:** AccessDenied (401/403), ConditionFailed (412 or a condition code), NotFound
  (404), Rejected (everything else) (`AwsSupport.scala:232-314`; `CO/port/Common.scala:29-31`).
- **Request timeout:** injected (`StorageRuntime.httpTimeout`), no default in code (`ST/StorageFactory.scala:33-43`).
- **Credentials** (`CO/aws/Credentials.scala:89-251, 454-490`): refresh margin 5 min, expiry guard 30 s, fetch
  timeout ≤ 10 s, failure back-off 5 s; single-flight refresh; a reply without `Expiration` is not cached.
  Endpoints: the relative URI always goes to `http://169.254.170.2`; a full URI may be `https` to any host (an
  accepted risk) or `http` only to loopback and the two container addresses; host names are never resolved.
  This allow-list is an owner's conservative choice: it was NOT FOUND in the AWS documentation read. The retry
  budget does not cover the credential fetch.

## 6. Loader and idempotency strategy
- **Steps** (`ST/load/Loader.scala:116-124, 1198-1206`): 1 `verify`; 2 `run-manifest`; 3 `archive`; 4 `neptune-csv`;
  5 `metric-cache` (one per metric table); 6 `semantic-text`; 7 `vector-input`; 8 `vectors` (one per index, only
  with an injected vector source); 9 `report`. All named `storage.load.<step>`.
- **Step content hash** (:1222-1235): SHA-256 of the step name, `StepVersion = "storage-loader-v1"`, `dryRun`, and
  the step's inputs (manifest hashes, graph-model fingerprint, CSV dialect and loader-request constants, table
  digests, text format, vector mapping version and model label, config hash). It never includes the load run id.
- **Ledger** (`ST/load/LoadSteps.scala:63-226`): STARTED → SUCCEEDED | FAILED, versioned conditional writes. An
  earlier SUCCEEDED entry for the same (step, loadKey, hash) gives SKIPPED_UNCHANGED; a STARTED or FAILED entry of
  this run is re-attempted; a different hash under the same run is `LEDGER_CONTENT_CONFLICT`; a begin race is
  `LEDGER_CONCURRENT_WRITER`. Rejected vectors mark the step FAILED and the load ends
  `COMPLETED_WITH_FAILED_STEPS`; such a run cannot be resumed under the same id (`RUN_ENDED_WITH_FAILED_STEPS`).
- **Re-run of the same exchange** writes nothing new: no object, metric row, artifact record or vector (:145-153).
- **Identifiers:** Spark export ids are used unchanged; derived ids are deterministic functions of them.
- **Validation checks** (`ST/load/GraphBuild.scala:79-125, 176-220`): 23 FAIL-level (`model-conformance`,
  `record-is-source-line`, `vertex-ids-unique`, `vertex-id-namespaces-disjoint`, `edge-ids-unique`,
  `window-definitions-unique`, `author-mention-work-exists`, `authored-endpoints`, `coauthor-endpoints`,
  `coauthor-canonical-pair`, `coauthor-window-defined`, `coauthor-support-ref`, `coauthor-support-count`,
  `coauthor-support-years`, `coauthor-representative-works`, `support-edge-exists`, `support-work-exists`,
  `relation-endpoints`, `relation-evidence`, `evidence-edge-exists`, `graph-policy-single`, `graph-run-valid`,
  `empty-string-required-properties`) and 2 WARN-level (`published-in-venue-exists`, `empty-string-properties`).
- **Bounds** (`ST/load/LoadModel.scala:97-132`): 512 files; 256 MiB per file; 512 MiB decompressed per file; 1 MiB
  per line; 1,000,000 rows per table; 5,000,000 rows total; 2,048 MiB total; 30 min. Bounds refuse, never truncate.
- **CLI** (`ST/load/RunLoad.scala:137-192`): required `--exchange-dir`, `--source-export-manifest`,
  `--expect-exchange-manifest-sha256`, `--out`, `--code-revision`, `--dry-run`. Without `--dry-run`, or with
  `dryRun = false`, the load is refused (`LIVE_LOAD_NOT_AVAILABLE`, `Loader.scala:192-198`).

## 7. Configuration
`reference.conf` sets no storage default. Keys (`CO/config/ScholarChainConfig.scala:33-108`):
`storage.layout.{raw,curated,graph,semanticContext,reports,logs}.{bucket,prefix}`; `neptune.{endpoint, port,
queryTimeoutMs, iamAuth, loaderRoleArn, bulkLoadS3Prefix}`; `s3Vectors.{vectorBucket, indexes.*, dimension,
distanceMetric}`; `dynamoTables.{runLedger, artifactRegistry, evidence, entityLinkCache, querySessions,
researcherMetrics}`; also `retrieval.{graphLimit, vectorLimit}` and `application.region`. No secret value is a key.

## 8. Cleanup procedures (nothing exists in AWS today; nothing to clean up)
- **Tiers** (`TF/variables.tf:46-65`; `TF/README.md:16-25`): Tier 1 S3 bucket and policies; `enable_dynamodb`
  (Tier 2), `enable_s3_vectors` (Tier 3), `enable_neptune` (Tier 4, the only hourly-billed tier): all default false.
- **Protections:** `allow_destroy` defaults false: DynamoDB and Neptune deletion protection ON, S3 / S3 Vectors
  `force_destroy` OFF (`TF/variables.tf:69-78`).
- **Teardown is human-only, two steps** (`TF/README.md:181-210`): (1) plan and apply with `allow_destroy=true` to
  release protections; (2) `plan -destroy`, review that it lists only this stack's resources, apply. Removed: object
  versions and the bucket, the tables (no backups remain), vector indexes and bucket (provider force-destroy
  behaviour UNVERIFIED), the Neptune cluster, network and loader role (no final snapshot by default), the three IAM
  policies and attachments. Retained: human-managed roles; local state and plan files. Cross-check: a final sweep by
  tag `Environment=p7-storage-test`.
- **Adapters and tests delete nothing.** The loader policy has no delete action. Each live suite prints
  `LIVE-WROTE <suite>: …` lines listing what it wrote, for the human teardown; test items in entityLinkCache and
  querySessions carry a 10-minute TTL; the Neptune fixture graph stays in the cluster
  (`modules/storage/LIVE-INTEGRATION.md:96-108`).
- Local artifacts of this phase (evidence, backups) are outside the repository under
  `/home/logan/scholarchain-recovery/p7-2026-11-28/` and are kept.

## Limitations referenced above
- L4: under the prefix-strict ListBucket policy a missing key will LIKELY answer 403; the loader paths
  `Loader.runManifest`, `readBack` and `refuseIfEndedWithFailedSteps` depend on 404.
