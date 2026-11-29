# Phase 7 - Agent report (storage adapters and loading) (DRAFT, outside the repository)

**Status: DRAFT assembled by the main orchestrator session from the owning agents' reports and raw run outputs, for
the human architect's review. Not a gate record. No acceptance is claimed.** Figures are copied from the raw output
named beside them. Reviewer verdicts are in review-report.md; test results in test-report.md.

`P` = `/home/logan/scholarchain-recovery/p7-2026-11-28` (outside the repository).

## Status
- **STATUS:** candidate FROZEN, reviewed, backed up; `sbt check` PASSED on it (full check 01). **Uncommitted.**
  Not accepted, not ratified. No cloud operation performed.
- **OWNER:** storage-engineer (`modules/storage/**`). Supporting owners, each within its own paths and by the
  human's prior authorization: domain-engineer (`modules/core/**`), spark-engineer (converter under
  `modules/spark/**`), infra-engineer (`infra/terraform/**`). code-reviewer read-only. build-engineer,
  dependency-updater, test-engineer, documentation-engineer: not used (no build, ledger, `tests/**` or docs change).
- **Base:** main `75fccfd767d666ee04f35c86dded4b2afa9edf29` (accepted Phase 6 `bd25f882061f0074e36be32d510aedd79d61bb6b`).
- **Candidate:** 123 changed or untracked paths (5 tracked files modified, the rest new). Frozen copy
  `P/backups/ckpt-07-frozen-candidate`, 348 entries, checksum-manifest sha256
  `d70ad40045c8853def4a0cf07b3a4e4056e2fbb77bb046944a53587d831058ec`.
- **Input:** the J5 archived export chosen at the Phase 6 gate: Spark run `run-6cb0853e-508d-4cc9-bb41-bd4c56c1356b`,
  export-manifest-v2, sha256 `059f0c5523d73a4ab2648f6861cdf852874497fce0f0ccd2c070bf42776c9350`, 38 zstd Parquet
  tables. A four-window REAL_SAMPLE **scratch candidate** (`scratchCandidate = true`). Read only; unchanged.

## What was built
1. **Core (domain-engineer; additive).** Ports ObjectStore, RunLedger, ArtifactRegistry, EvidenceStore,
   EntityLinkCache, QuerySessionStore, ResearcherMetricCache, VectorStore / VectorWriter, GraphStore; records
   RunLedgerEntry, ArtifactRecord, EntityLinkEntry, QuerySession; the `load-exchange-manifest-v1` contract (row
   encoding `wire-line-v1`) with the mandatory consumer verification (`verifyAgainstSource`, strict bounded
   single-member gzip reader, per-line provenance check, table digests); five new schema versions; storage
   configuration keys; `core.aws`: HTTP transport, hand-written SigV4, container/environment credential provider
   with endpoint restrictions, token-file rules and redacted diagnostics. No AWS SDK. Four existing files changed
   additively (`SchemaVersion`, `ScholarChainConfig`, `ConfigLoader`, `reference.conf`).
2. **Spark converter (spark-engineer; additive, all new files).** `scholarchain.spark.exchange.{LoadExchange,
   RunLoadExchange}`: reads a verified Parquet export and writes the JSONL load-exchange artifact with source
   hashes, run ids, schema information and per-table row/content verification. It does not recompute the analysis.
   Doc `modules/spark/LOAD-EXCHANGE.md`.
3. **Storage adapters (storage-engineer; all new).** S3 object store and key layout; DynamoDB client, layout and
   six state stores; S3 Vectors store, planning and rejected-vector records; Neptune graph model, Gremlin CSV
   writer, bulk-load manifest and loader client, read-only openCypher client (18 templates) and graph store;
   in-memory implementations of every port; `StorageFactory`.
4. **Loader (storage-engineer).** `load/{ExchangeReader, GraphBuild, LoadSteps, VectorPrep, LoadReport, Loader,
   RunLoad}`: verifies the exchange artifact against the source manifest, validates the graph (25 named checks),
   writes CSV, manifests, texts, metric rows, synthetic vectors and reports through the ports, with a run ledger and
   step content hashes. `RunLoad` requires `--dry-run`; `dryRun = false` is refused in code.
5. **Tests (owners' module suites).** Contract suites for every port against the in-memory store and the adapter
   over a local emulator; `BoundedLoadIntegrationSuite`; gated live suites `live/*LiveIT` (never run against AWS);
   doc `modules/storage/LIVE-INTEGRATION.md`.
6. **Offline Terraform (infra-engineer).** Stack `infra/terraform/stacks/storage`: S3 bucket, six DynamoDB tables,
   S3 Vectors bucket and indexes, Neptune cluster, IAM (loader, runtime-read, unattached runtime-state-write,
   bulk-loader role). Every tier defaults OFF. fmt / validate / mocked test only. A 5-line pointer was added to
   `infra/terraform/README.md`.

Selective reuse: the provisional storage implementation at checkpoint `4215274…` was used as reference and adapted
selectively by the owners; it was not merged. The provisional loader was replaced.

## Runs and raw-result paths
| Run | Run id | Code | Raw outputs |
|---|---|---|---|
| J5 conversion to the load-exchange artifact | `run-dd213dd4-d4af-4076-9f7a-d6095fd338c0` | converter, tree dirty at 75fccfd (before its review fixes) | `P/evidence/j5-load-exchange/run-dd213dd4-…/` and `.log`; manifest sha256 `1678557fa881df9a7abf6a9a8ef402954e2ecc6802b5efc61e6c783c3511f699` |
| Dry-run load 1 (history) | `run-361242c5-9781-4adc-81cb-fbe729ac4320` | storage before the fix rounds, tree dirty | `P/evidence/j5-dry-run-load/run-361242c5-…/` |
| **Dry-run load 2** | `run-75cee361-78dd-4f06-82e4-09d24c6c1461` | storage after the fix rounds (before the last doc/live-suite round), tree dirty | `P/evidence/j5-dry-run-load/run-75cee361-…/` |
| Full check 01 | - | frozen candidate | `P/evidence/full-check-01/` |

All figures below are from dry-run load 2 unless marked. **Nothing was loaded into AWS**: stores were in-memory
fakes plus a local directory mirror.

## Figures (dry-run load 2; load report in the run directory)
- Verified input: 26 tables, 341,725 rows, 347,442,618 bytes; every table digest MATCH (conversion summary).
  Empty in J5: topic, has_topic, has_topic_evidence, author_mention_node.
- Graph files (`PREPARED_NOT_SUBMITTED`): 63,682 vertices, 117,442 edges, 13 CSV files, 209,225,015 bytes.

| Vertex label | Rows | Edge label | Rows |
|---|---|---|---|
| Researcher | 6,875 | AUTHORED | 8,933 |
| Work | 1,580 | COAUTHORED_WITH (per window, not folded) | 52,379 |
| Venue | 1 | AFFILIATED_WITH | 4 |
| Institution | 675 | HAS_TOPIC | 0 |
| CoauthorSupport | 54,546 | SUPPORTED_BY | 54,546 |
| EdgeEvidence | 4 | PUBLISHED_IN (all to the single venue) | 1,580 |
| GraphRun | 1 | RESOLVES_TO, DERIVED_FROM | **not built** |
| AuthorMention, Topic | 0 | | |

- Validation: 25 named checks, 0 violations. Risk counters: Work 2 backslash and 2 semicolon values;
  AFFILIATED_WITH 4 semicolon values; non-ASCII values Researcher 216, Work 2, Institution 123.
- Researcher metric cache: 73,500 rows (14,700 x 5 kinds); community and bridge rows all CONVERGED in this export.
- Texts: 18,153 objects. Vector inputs: researcher-profile-v1 14,700; collaboration-community-v1 1,868;
  paper-abstract-v1 1,580 (WORK_SUMMARY); collaboration-path-v1 5; topic-institution-summary-v1 NO SOURCE.
  18,153 vectors written to the FAKE store with model `SYNTHETIC-TEST-ONLY-text-hash-v1:8`, 0 rejected.
  topicIds on 0 rows; institutionIds on 12,246 researcher profiles and 1,396 work summaries.
- Run ledger 16 entries SUCCEEDED; artifact registry 44 records. GraphRun content id
  `run-90041c77-fe61-4ebf-9202-d0be0a195e4f`. Wall time about 68 s (06:58:25-06:59:33 CST, single measurement).

## Service facts
Read on 2026-11-28 from official AWS documentation pages, with page keys and NOT FOUND items:
`P/evidence/aws-docs-facts-20261128.md`. Two provisional assumptions were contradicted and corrected (QueryVectors
topK is at most 10,000 with 100 per page; the 2 KB filterable budget is CLASSIC only). Prices there are list-price
estimate inputs, never measured costs. Read through web-fetch subagents because the `aws-docs` MCP tools were
unavailable (DEV-1).

## Backups (each with a sibling `.sha256`, verified with `sha256sum -c`)
`P/backups/ckpt-01-core-infra` … `ckpt-07-frozen-candidate` (07 is the tested candidate).

## Not done / open
See requirements-and-gaps.md section 9, deviations.md and the questions in human-gate.md. In short: no AWS evidence;
RESOLVES_TO / DERIVED_FROM not built; Cypher and bulk-loader behaviour unverified; no embeddings; evidence produced
from a dirty tree; no commit.

## Proposed next steps (none authorized)
1. Human review of these drafts and the rulings in human-gate.md.
2. If accepted: adoption by the human; then regenerate the conversion and dry-run evidence from the committed tree.
3. A separately authorized, tiered cloud test proposal (resources, tests, cost, cleanup) before any live run.
