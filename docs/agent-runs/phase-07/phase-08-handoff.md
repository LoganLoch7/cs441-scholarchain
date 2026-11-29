# Handoff to a fresh Phase 8 session (DRAFT, outside the repository)

**Prepared by the Phase 7 orchestrator session, 2026-11-29. A briefing for a new session, not a work order: the
Phase 8 scope, decisions and authorizations come from the human architect and the course work order (archived at
`/home/logan/scholarchain-evidence/p3-final-2026-11-08/course/README.md`, sha256 `6a0eddad…2695`; Phase 8 work order
lines 1447-1472, gate 1475-1482), which this session read only to write section 8 below. Everything below describes the state at the end of Phase 7 work; verify it before relying on
it. The human accepted Phase 7 WITH RECORDED DEVIATIONS on 2026-11-29 (human-gate.md); whether the phase commit and the
record commit exist yet must be verified in the repository (section 2).**

## 1. Read first
1. `CLAUDE.md` and `docs/agents.md` (one owner per artifact; routing through the orchestrator; hooks are law;
   `docs/agent-runs/**` human-owned; `sbt check` is the definition of done; no secrets; apply is human-only).
2. In `/home/logan/scholarchain-recovery/p7-2026-11-28/gate-drafts/`: `00-README.md`,
   `10-completion-round-addendum.md` (sections 7 and 8 = the live results), `human-gate.md`, `deviations.md`,
   `evidence-index.md`, `cleanup-proposal.md`.
3. In the repository (once adopted): `modules/storage/README.md`, `modules/storage/LIVE-INTEGRATION.md`,
   `modules/spark/LOAD-EXCHANGE.md`, `infra/terraform/stacks/storage/README.md`.

## 2. Repository state to verify at the start
- `main`: expected HEAD `75fccfd767d666ee04f35c86dded4b2afa9edf29` if Phase 7 is still unadopted (then the Phase 7
  candidate is an uncommitted working tree of 133 paths, identical to
  `…/backups/ckpt-08-frozen-candidate`, checksum-manifest sha256 `464261d1…e976`), or the Phase 7 phase commit and
  record commit if the human has adopted it. Do not start Phase 8 edits on top of an unadopted Phase 7 tree
  without the human's instruction: every Phase 8 change would alter the candidate that was checked and run live.
- `.claude/.last-test-run` was written by full check 02 (2026-11-28 16:40 CST) for that candidate.

## 3. What Phase 7 leaves for Phase 8 to build on
| Area | State |
|---|---|
| Core ports | ObjectStore, RunLedger, ArtifactRegistry, EvidenceStore, EntityLinkCache, QuerySessionStore, ResearcherMetricCache, VectorStore / VectorWriter, GraphStore; `VectorMetadata` with `sourceDataset`, `sourceVersion`, `dataScope` (all filterable; 2,048-byte filterable budget, CLASSIC index design) |
| Storage adapters | S3, DynamoDB (six tables), S3 Vectors, Neptune (bulk load + 18 read-only openCypher templates); each passed its fixture suite once against AWS |
| Loader | dry run and gated live path; submission journal per graph content and cluster; the live path writes NO vectors |
| Vector inputs | prepared and stored in S3 by the load: 18,153 inputs with texts and metadata (researcher-profile-v1 14,700; collaboration-community-v1 1,868; paper-abstract-v1 1,580 generated WORK_SUMMARY texts, not abstracts; collaboration-path-v1 5; topic-institution-summary-v1 none) |
| Credentials | hand-written SigV4, environment and container providers; `aws-docs` MCP tools were unavailable in Phase 7 |
| Terraform | stack `infra/terraform/stacks/storage`, every tier default OFF; five vector indexes of dimension 8 (a synthetic test dimension) exist in the test stack |

## 4. Known gaps that Phase 8 inherits
- **No embeddings exist.** Every vector ever written is one of 10 `SYNTHETIC-TEST-ONLY` fixture vectors. The
  vector stage of the live load is recorded `NOT_EMBEDDED_PHASE_8`. Index dimension and distance metric are
  immutable per index: a real embedding model needs new or replaced indexes (Terraform, infra-engineer; human apply).
- `paper-abstract-v1` holds no abstract text (the export has none); `topic-institution-summary-v1` has no source;
  topics are empty in the J5 export; `topicIds` is set on no row.
- DERIVED_FROM is not built (the export carries decision LINK rows, not match-decision records).
- The data is the J5 export: a four-window REAL_SAMPLE **scratch candidate** (`scratchCandidate = true`). Never
  describe it, or anything loaded from it, as production or accepted data.
- Read-back of the live load compared counts only; no property value was independently checked.
- Never verified against AWS: reloading a loaded graph; the adapter's 403 exact-key probe; the scheduled stop.
- QuerySession, EvidenceBundle and EntityLinkCache stores exist and passed fixtures, but no service uses them yet.
- The deferred named minors of the Phase 7 closure review (addendum section 4).

## 5. Cloud state at handoff (account 179571681911, us-east-2, stack `p7-storage-test`) - verify, it may have changed
- Tiers 1-3 exist with test data: the bucket (J5 load under `<area>/runs/run-23af5b4f-6e99-4088-8b9a-0c7e365ff600/`),
  six tables (73,500 metric items keyed by source export run `run-6cb0853e-508d-4cc9-bb41-bd4c56c1356b`), the vector
  bucket and five 8-dimensional indexes, two test roles (sessions limited to ONE HOUR with the human's sign-in:
  role chaining).
- Tier 4 (Neptune `scholarchain-p7-storage-test`, graph of 72,615 vertices / 126,375 edges; SSM access host;
  endpoints): stopped by the human's manual stop, shutdown confirmed by read-back at 2026-11-29T02:49:43Z; it may since have been removed (cleanup-proposal.md) or, if left
  stopped for seven days, restarted by AWS. Check before assuming either.
- The Terraform working copy, backend and state are in
  `/home/logan/scholarchain-evidence/p7-storage-plan01-20261128T233224Z-x9Xey0/` (never open the state).
- Operator tooling used for the live runs (outside the repository, reviewed, human-run):
  `/home/logan/scholarchain-recovery/p7-2026-11-28/cloud-packet/` - plan / apply / verify runners, fixture runner,
  tunnel and probe scripts, the credential broker that renews one-hour sessions for the loader, the J5 runner and
  the read-back. Reusable as patterns; each has pinned hashes that a changed candidate invalidates.

## 6. Working rules that proved necessary in Phase 7
- No agent makes AWS calls, holds credentials or runs Terraform against the provider. The human runs every
  hash-checked command in their own terminal, one at a time, each with a stated scope, bounds, cost estimate and
  evidence location; plan, apply, paid tests, reset and cleanup are separate approvals.
- A hook block means: stop that action and report the exact text; no retry, no rewording, no tool switch. The
  guard's secret-path and data-plane rules match TEXT inside Bash commands (heredocs that merely mention an
  environment file, a session command or a reset command were blocked). Write file content with Edit / Write, and
  tell every subagent so in its brief.
- Tell every subagent explicitly NOT to run `sbt check`: the Stop gate asks for it whenever any Scala file is
  dirty, and two subagents ran premature checks in Phase 7. The orchestrator runs the one full check on the
  reviewed, frozen, backed-up candidate; heavy jobs are sequential.
- Freeze and back up the candidate (with a checksum manifest) before the full check and before any live run;
  live runners should verify the working tree against that backup.
- Record deviations as deviations; never write acceptance into a human-owned record; nothing goes under
  `docs/agent-runs/**` except by the human.
- Estimates are not caps; say what was verified and what was not; correct earlier statements openly when a
  result contradicts them (Phase 7 examples: the session-length conclusion; two inaccurate "not run" statements).

## 7. Open decisions the human had not yet made at handoff
The push; cleanup option and timing (ruling of 2026-11-29: "Retain the stopped graph and other resources for the
handoff pending a separate cleanup decision; no restart or deletion is authorized."); whether the operator tooling gets an owner in the
repository; the embedding model, its dimension and cost for Phase 8; whether Phase 8 runs on the J5 scratch
candidate or needs a new export.

## 8. The Phase 8 work order against what Phase 7 left (the orchestrator's reading; the work order governs)
Phase 8 is "create embeddings and populate S3 Vectors". Two owners in SEPARATE delegated work orders:
storage-engineer (queue or manifest-driven batches, vector write batches, text in ordinary S3, compact metadata,
skip unchanged text by content hash and model version, failures and retry counts in RunLedger) and rag-engineer
(deterministic rendering templates, chunking policies, embedding model versioning, retrieval smoke tests, a compact
semantic-context format). `rag` depends on `core` only and reaches storage through core ports.
| Work-order item | Phase 7 state | Gap to close in Phase 8 |
|---|---|---|
| Five named indexes | exist in the test stack, dimension 8 (synthetic), cosine | dimension and metric are immutable: a real model needs replaced or new indexes (infra-engineer; human apply) |
| Vector write batches through the S3 Vectors API | adapter `put` / `get` / `query` passed its fixture suite live (10 synthetic vectors) | never run at scale; batch size, throughput and rejected-record handling at 10,000+ vectors unmeasured |
| Authoritative text and generated profile documents in ordinary S3 | 18,153 text objects and the vector inputs are already in the test bucket (load run `run-23af5b4f-…`) | whether Phase 8 reuses them or re-renders through rag-engineer's templates is a design decision |
| Compact metadata: vector key, researcher or community id, time window, topic or institution ids, document type, source dataset, model version, text hash, run id | `VectorMetadata` carries all of these; `sourceDataset` = source export run id, plus `sourceVersion` and `dataScope` | topic ids are set on no row (topics empty in J5) |
| Detect and skip unchanged text by content hash and embedding model version | `VectorWriter.decide` compares `textHash` and `embeddingModel` (local tests) | not exercised live; a changed source fact with unchanged text is skipped (documented) |
| Failures and retry counts in RunLedger | run ledger with attempts exists | an embedding-stage ledger shape may be needed |
| Embedding work queue (SQS or manifest-driven) | none; the loader writes a vector-input manifest | to build; SQS would be new infrastructure |
| Rendering templates, chunking, model versioning, smoke tests, semantic-context format | summary texts are generated by Spark (Phase 6) with generator / template versions; no rag code for them | rag-engineer's work; "paper-abstract-v1" currently holds generated work summaries, not abstracts; no topic or institution summary source exists |
| "bounded AWS ingestion of at least 10,000 vectors or an instructor-approved smaller corpus" | 18,153 inputs exist: researcher profiles 14,700; communities 1,868; work summaries 1,580; paths 5 | an embedding model, its cost and the run are human decisions; the data is a REAL_SAMPLE scratch candidate |
| Gate: "The same vector key cannot silently refer to different text." | duplicate-key rejection passed live on fixtures | at scale: Phase 8 |
| Gate: text fetchable "through its ordinary S3 pointer" | `textS3Uri` + `textHash` in metadata; pointers written by the load | read-back through the pointer from a query result: Phase 8 |
| Gate: "Exact counts, shortest paths, components, and bridge metrics come from graph or metric stores, not vector similarity." | metric store loaded live (73,500 items); graph loaded live but the cluster is stopped | Phase 8 does not need Neptune by the work order's text; Phase 9 does |
| Gate: "Cost and object counts are reported." | list rates and the Phase 7 object counts are in the records | Phase 8's own |
The embedding model itself (which model, where it runs, its dimension, its price) is not decided anywhere in
Phase 7. Any call to a model provider or to AWS in Phase 8 is the human's to authorize, as in Phase 7.

