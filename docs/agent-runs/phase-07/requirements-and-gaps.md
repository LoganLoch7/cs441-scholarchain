# Phase 7 - Requirements map and gap statement (DRAFT, outside the repository)

**Status: DRAFT by the main orchestrator session for the human architect's review. Not a gate record.**
Each line of the course work order and each gate item, against what the frozen candidate provides.
"Local" means proven only against in-memory stores, the storage-engineer's own HTTP emulators or files on disk.
**No line below is proven against an AWS service.** Details and code locations: storage-design-reference.md.

Status words: **BUILT (local)**; **PARTLY**; **GAP**; **OUT OF SCOPE** (human decision 7); **NOT RUN**.

## 1. Ordinary S3
| Requirement | Status | What exists / what is missing |
|---|---|---|
| Raw, curated, graph, semantic-context, reports, logs prefixes | BUILT (local) | `S3Layout` area prefixes; the loader writes the curated, graph, semantic-context and reports areas; raw and logs are RESERVED (defined, nothing written) |
| Versioned object keys and run manifests | BUILT (local) | keys `<area prefix>runs/<runId>/…`; create-only writes; load manifest and bulk-load manifest per run |
| Content hashes and source references | BUILT (local) | SHA-256 per object; artifact-registry records; source export run id and manifest hashes carried through |

## 2. Neptune
| Requirement | Status | What exists / what is missing |
|---|---|---|
| Bulk-loader manifests for Researcher, Work, Venue, Institution, Topic and selected context nodes | BUILT (local) | Gremlin CSV + `neptune-bulk-load-manifest-v1`, state `PREPARED_NOT_SUBMITTED`. J5: Researcher 6,875; Work 1,580; Venue 1; Institution 675; Topic 0 (empty in J5); context nodes CoauthorSupport 54,546, EdgeEvidence 4, GraphRun 1; AuthorMention 0. **Never submitted to a bulk loader** |
| AUTHORED, COAUTHORED_WITH, PUBLISHED_IN, AFFILIATED_WITH, HAS_TOPIC, SUPPORTED_BY | BUILT (local) | J5: 8,933; 52,379 (per window, not folded); 1,580 (derived only where the venue row exists); 4; 0; 54,546 |
| **RESOLVES_TO, DERIVED_FROM** "as required by the implemented graph model" | **GAP** | **NOT BUILT.** `mention_resolution` has 8,933 rows (all RESOLVED) but AuthorMention vertices are exported only for unresolved mentions (0 rows); DERIVED_FROM needs MatchDecision vertices, which no exported table provides. No vertex was fabricated. The reviewer notes RESOLVES_TO could be built by reifying `mention_resolution` rows (human ruling Q3) |
| Coauthor-edge properties: jointPublicationCount, firstCollaborationYear, lastCollaborationYear, selected time window, evidence pointer | BUILT (local) | on each per-window COAUTHORED_WITH edge; the evidence pointer is the scalar `supportRef` plus reified CoauthorSupport vertices (Neptune edge properties must be scalar). Properties `windowKey`, `jointPublicationCount`, `firstCollaborationYear`, `lastCollaborationYear`, `supportRef` (`NeptuneGraphModel.scala:272-276`) |
| Researcher collaboration metrics for bounded runtime lookup "when appropriate" | BUILT (local), in DynamoDB | placed in the ResearcherMetricCache table rather than as Neptune properties (73,500 rows for J5) |
| Idempotent identifiers | BUILT (local) | ids are the Spark export ids; derived ids are deterministic; GraphRun vertex id is a content id. Reload behaviour of the bulk loader for existing ids: UNVERIFIED |
| Parameterized openCypher queries | PARTLY | 18 fixed read-only templates, values passed as parameters, LIMIT literals static. **Never evaluated by any Cypher engine** (the emulator dispatches on template text) |
| Read-only graph credentials for runtime services | PARTLY (offline) | Terraform runtime-read policy (`neptune-db:ReadDataViaQuery` only), never applied; a live read-only-principal test exists, never run. The Neptune tier has no authored client access path |

## 3. DynamoDB
| Requirement | Status | What exists / what is missing |
|---|---|---|
| RunLedger, EntityLinkCache, QuerySession, EvidenceBundle, ArtifactRegistry | BUILT (local) | five stores over six tables (with ResearcherMetricCache); service endpoints that use QuerySession / EvidenceBundle are later phases |
| Optional ResearcherMetricCache when justified | BUILT (local) | justification: single-item lookup by (export run, researcher, window, kind) without a graph query |
| Explicit partition and sort keys | BUILT (local) | `DynamoLayout`; the offline Terraform stack matches it |
| Conditional writes for idempotency | BUILT (local) | per-item conditional PutItem; BatchWriteItem not used (it takes no conditions) |
| TTL only where data is genuinely disposable | BUILT (local) | `expiresAtEpochSeconds` on entityLinkCache and querySessions only |

## 4. S3 Vectors
| Requirement | Status | What exists / what is missing |
|---|---|---|
| Vector-bucket and index abstractions (create, query) | PARTLY | put / get / query adapters and index verification; index CREATION is Terraform (offline), not adapter code |
| Stable vector keys, compact filterable metadata | BUILT (local) | designed to the stricter CLASSIC 2 KB filterable budget |
| Long text in ordinary S3, references only in metadata | BUILT (local) | 18,153 text objects in the semantic-context area for J5; no text in vector inputs |
| Filters: researcher, year window, source, topic, institution, community, document type | PARTLY | supported by real source fields: researcher, window, source, institution (identifier-matched: 12,246 researcher profiles, 1,396 work summaries), community, document type. **topicIds present on 0 rows** (topics empty in J5). `sourceDataset` meaning pending (Q4) |
| Batch writes, retry transient failures, record rejected vectors | BUILT (local) | storage-design-reference.md sections 3 and 5 |
| **Embeddings** | **NOT IN THIS PHASE** | every vector is `SYNTHETIC-TEST-ONLY`; real embedding generation is Phase 8. No index is populated |

### Required vector indexes
| Index | Status | Source in J5 |
|---|---|---|
| researcher-profile-v1 | BUILT (local; synthetic vectors) | 14,700 researcher profiles |
| collaboration-community-v1 | BUILT (local; synthetic vectors) | 1,868 community profiles |
| paper-abstract-v1 | BUILT (local; synthetic vectors) | 1,580 **generated WORK_SUMMARY texts; no abstract text exists in the export** (Q5) |
| collaboration-path-v1 | BUILT (local; synthetic vectors) | 5 path explanations |
| topic-institution-summary-v1 | **GAP: abstraction only, NO SOURCE** | no topic or institution-summary documents in the export (Q6) |

## 5. Optional OpenSearch
OUT OF SCOPE (human decision 7). Nothing built; no second source of truth exists.

## 6. Required tests
| Test | Status |
|---|---|
| Serialization and deserialization; idempotent reload; missing and malformed metadata; duplicate vector keys; coauthor-edge endpoint and evidence validation; DynamoDB conditional-write behaviour; local fakes | BUILT and PASSED in full check 01 (test-report.md section 3) |
| Bounded AWS integration tests behind an explicit profile | BUILT, **NOT RUN** (21 visible skips). Gate: `scholarchain.storage.live=true` + a tier property + `scholarchain.storage.live.config` |
| "Run sbt check" | PASSED, full check 01 |
| "and the bounded storage integration suite" | local bounded suite PASSED inside check 01; **live bounded suite NOT RUN** (Q2) |

## 7. Report items
Schemas, keys, indexes, metadata fields, batch sizes, retry policy, idempotency strategy, cleanup procedures:
storage-design-reference.md. Service limits from current documentation, with sources and NOT FOUND items:
`/home/logan/scholarchain-recovery/p7-2026-11-28/evidence/aws-docs-facts-20261128.md` (read 2026-11-28).

## 8. Gate items
| Gate item | Status |
|---|---|
| Long text is not stuffed into vector metadata | met locally |
| Neptune graph identifiers match Spark output identifiers | met locally (identifiers never seen by Neptune) |
| COAUTHORED_WITH edges can be traced to supporting work evidence | met locally |
| DynamoDB keys support stated access patterns | met locally (emulator) |
| Loaders are idempotent | met locally (in-memory ledger / emulators; `dryRun = false` refused) |
| AWS integration tests are bounded and separately enabled | bounded and gated by reading; never executed |
| The reviewer approves schema and failure-handling behavior | see review-report.md (Q1) |

## 9. Gaps and limitations in one list
1. **No AWS evidence of any kind.** No live suite, no load, no query. Not cross-store integration evidence.
2. RESOLVES_TO and DERIVED_FROM not built (source coverage; Q3).
3. openCypher templates unverified on Neptune; bulk-loader acceptance and reload behaviour unverified
   (2 Work values with a backslash, 2 Work and 4 AFFILIATED_WITH values with `;`).
4. A missing S3 key will LIKELY answer 403 under the prefix-strict ListBucket policy; three loader paths depend on 404.
5. No embeddings; all vectors synthetic. Topics empty; `topic-institution-summary-v1` has no source;
   `paper-abstract-v1` is fed by generated summaries.
6. The loader runs only as a dry run; no live composition exists.
7. Dry-run and conversion evidence recorded a dirty tree at 75fccfd; the export is a four-window REAL_SAMPLE scratch candidate.
8. The Neptune test tier has no authored client access path. AWS budget remaining is unknown.
9. Owner-chosen values that are not documented service values: MaxPathExpansionEdges 20000, MaxTopK 100 (one
   page), FailureBackoff 5 s, MaxFetchTimeout 10 s; the container-credential host allow-list (not found in AWS docs).
10. Heap: the J5 dry run peaked above the 1 GiB default pools by a thin margin (no build change made).
11. Not built on purpose: delete code of any kind; cross-module tests under `tests/**`; user-facing docs beyond the
    module docs.
