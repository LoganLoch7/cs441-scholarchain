# Phase 7 - Completion round addendum (DRAFT, outside the repository)

**Status: DRAFT by the main orchestrator session, 2026-11-28. It records what changed after full check 01 under the
human's messages 5 and 6, and SUPERSEDES the earlier drafts where they differ (agent-report.md, test-report.md,
review-report.md, requirements-and-gaps.md, storage-design-reference.md describe the candidate frozen as ckpt-07).
Not a gate record; no acceptance is claimed. Nothing was run against AWS.**

`P` = `/home/logan/scholarchain-recovery/p7-2026-11-28`.

## 1. Candidate identity
- Base: main `75fccfd767d666ee04f35c86dded4b2afa9edf29`, uncommitted working tree, **133 changed or untracked paths**
  (was 123): core 41, storage 69, Spark converter 4, Terraform 19 (incl. the root `infra/terraform/README.md`).
- Frozen copy: `P/backups/ckpt-08-frozen-candidate` (359 files), checksum-manifest sha256
  `464261d1a0ddd2b9c36b94a54f6aef9b96bde821a55b0b2e7864773dc366e976`, verified with `sha256sum -c`.
- The Spark converter files and the Phase 6 code and export are unchanged in this round.

## 2. What changed, by owner
**storage-engineer (`modules/storage/**`), three rounds + a Markdown touch-up**
- Live path. `Loader` accepts `dryRun = false` only with a composed live part; gates refuse before any write. A live
  load never writes vectors (stage `NOT_EMBEDDED_PHASE_8`); synthetic vectors remain in dry runs and labelled tests
  (`VectorsLiveIT` is the one gated fixture exception). New step `storage.load.neptune-submit` with a create-only
  submission journal keyed by **graph content id + cluster**; one `POST /loader`; bounded polling; states
  SUBMIT_INTENT / SUBMITTED / SUBMIT_REFUSED / SUBMIT_OUTCOME_UNKNOWN / IN_PROGRESS / LOADED / LOAD_FAILED /
  LOAD_CANCELLED / SUBMIT_ABANDONED; a job in doubt, failed or loaded from other files needs an explicit human resume
  decision; at most three attempts. `RunLoad --live`: mode flag exclusive with `--dry-run`, enablement environment
  variable, configuration sections, human-written authorization file, explicit `--tree-state`, REQUIRED
  `--max-duration-ms` and `--max-requests`, Neptune host check; gated suite `J5LiveLoadIT` (never run).
- S3 missing object. On GET `AccessDenied` or any HEAD 403: one listing with prefix = the exact key, `max-keys=1`,
  equality compare. Absent only if the listing succeeds and the key is not there; anything else keeps the original
  access error. The IAM policy stays prefix-strict. Which answer the service gives remains UNVERIFIED; both are handled.
- Vector source facts. `sourceDataset` = the source export run id (the only dataset identity the artifact
  establishes; checked per row); `sourceVersion` and `dataScope` are separate filterable fields copied from the
  summary row; a scope name is rejected as a dataset identity. No source-system dataset name is claimed (snapshot
  labels exist only on work and institution rows and are reported per table). Mapping `vector-metadata-mapping-v3`.
- RESOLVES_TO. One `MentionResolution` vertex (`mention-resolution:<mentionId>`) and one `RESOLVES_TO` edge
  (`resolves-to:<mentionId>`) per RESOLVED `mention_resolution` row, with the row's provenance; six new FAIL-severity
  checks. **DERIVED_FROM stays an explicit gap**: `mention_decision_link` rows (95,388 in J5) are link rows, not
  match-decision records; they are checked and counted, not loaded; nothing fabricated. Per-window COAUTHORED_WITH
  ids and SUPPORTED_BY links unchanged (the 13 earlier CSV files are byte-identical).
- `paper-abstract-v1` only with `documentType = work-summary` (hard check) and "NOT abstracts" in report and docs;
  `topic-institution-summary-v1` NO SOURCE stated; nothing invented.
- Credential expiry: fails closed and is resumable (CredentialExpirySuite). With expired credentials the ledger
  FAILED entry and the report cannot be written; the step stays STARTED and the CLI exits 1.
- New docs: `modules/storage/README.md`; `LIVE-INTEGRATION.md` rewritten (fixture validation vs end-to-end load).

**domain-engineer (`modules/core/**`)**: `VectorMetadata` gains `sourceVersion: String` and `dataScope: DataScope`
(no defaults, both filterable, inside the 2,048-byte budget); `sourceDataset` may not be a data-scope name. No
schema-version bump (port type, uncommitted, no stored data).

**infra-engineer (`infra/terraform/stacks/storage/**`)**, all default OFF, never planned or applied:
`neptune_access.tf` (modes `none` / `ssm_port_forward` / `public_endpoint`, the latter requiring engine >= 1.4.6.0);
`test_roles.tf` (session length 3600-14400 s); `runtime_controls.tf` (REQUIRED Tier 4 deadline with one-time stop
schedules - an UNVERIFIED backstop - and an optional budget notification); outputs incl. `storage_live_config`;
two bulk-loader fallback variables (strict by default; added unrequested); README (handoff, protections and ordered
teardown, failure cleanup, OPEN FACTS); `preflight/preflight-readonly.sh` (never executed), sha256
`e7638cfc0575ebe0c54b434e143b3e44240cfb33d1d8df96ecdba12da93ee426`. ListBucket policy unchanged (prefix-strict).

## 3. Tests and runs
| Run | Result | Raw output |
|---|---|---|
| Focused storage, final | `sbt storage/test`: 475 total, 452 passed, 23 skipped (gated live / opt-in), 0 failed | `P/evidence/round3-focused/storage-test-round3-final.log` |
| Focused core | port + exchange suites 128 passed, 0 failed (rest of core not run then) | `P/evidence/round2-focused/core-port2.log` |
| Terraform | fmt rc 0; validate Success; mocked `terraform test` 59 passed, 0 failed; no plan; no security scan | `P/evidence/round3-focused/tftest-round3c.log` (final), `tftest-round3b.log`, `tftest-round3.log` |
| **Dry-run load 3** (local; in-memory fakes + local mirror; NO AWS) | run `run-6967e44c-752e-415b-a4bb-50232011d5ce`, rc 0, "DRY RUN COMPLETED"; code = final-round storage before the Markdown touch-up, tree dirty at 75fccfd; input = J5 exchange `run-dd213dd4-…` (manifest sha256 `1678557f…f699`, unchanged) | `P/evidence/j5-dry-run-load/run-6967e44c-…/` and `.log` (sha256 `c537961e…b888`) |
| Premature check 2 (infra-engineer; DEV-9) | FAILED rc 1 after 11 s at scalafmtCheck on files mid-edit; counts for nothing | `P/evidence/premature-full-check-2-infra/` |
| **Full check 02** (frozen candidate ckpt-08) | **PENDING - see section 6** | `P/evidence/full-check-02/` |
Earlier evidence is preserved unchanged: full check 01 (candidate ckpt-07), dry-run loads 1 and 2, the J5 conversion.
They describe the earlier candidate and are not replaced.

Dry-run load 3 figures (from its log): 72,615 vertices, 126,375 edges, 15 CSV files, 222,651,447 bytes;
MentionResolution 8,933; RESOLVES_TO 8,933; COAUTHORED_WITH 52,379 (per window); SUPPORTED_BY 54,546; AUTHORED 8,933;
PUBLISHED_IN 1,580; AFFILIATED_WITH 4; HAS_TOPIC 0; checks=31, warnings=0; vector inputs 18,153, rejected 0;
18,153 `SYNTHETIC-TEST-ONLY` vectors to the FAKE store; researcherMetrics 73,500; ledger 16; registry 46; graph
content id `run-90041c77-fe61-4ebf-9202-d0be0a195e4f` (same as load 2). Wall 63 s; heap max 3 GiB by `-J-Xmx3g`,
peak pools 1.195 GB. The input is a four-window REAL_SAMPLE **scratch candidate**.

## 4. Review
`P/reports/16-review-07-closure.md` (reviews 07, 07b, 07c condensed). Final statement: **"APPROVE WITH NAMED
NON-BLOCKING NOTES, conditional on the full `sbt check` running on the frozen candidate passing. A failure reopens
it."** N1-N9 and D1-D7 closed. Gate items per the reviewer: long text not in vector metadata - met; Neptune ids,
COAUTHORED_WITH evidence, DynamoDB keys, loader idempotency - met locally only; AWS tests bounded and separately
enabled - met by reading, never executed; schema and failure handling - approved with the named notes.
What the reviewer did not do: it cannot run anything or hash; test suites were read mostly by title; `terraform
test` was verified from the log.
Deferred, named, non-blocking: 01-17, 01-19, 01-20, 02 m9, 02 m13, 02 n3, 03-B2, 03-B7, 04 A8 / N6 (re-cite J5
figures after adoption), 04 A11 (in-memory CSV and texts), 04-B5/B6/B7, 05 model-fingerprint scope, review-06
notes. N5 (the two fallback switches) awaits the human's decision.

## 5. Requirements and gaps: changes to requirements-and-gaps.md
| Item | Before | Now |
|---|---|---|
| RESOLVES_TO | GAP | BUILT (local): 8,933 vertices + edges from `mention_resolution` |
| DERIVED_FROM | GAP | GAP (explicit; no source records; nothing fabricated) |
| Loader runs only as a dry run | limitation | live path BUILT, disabled by default, **never run against AWS** |
| S3 403 vs 404 | likely incompatibility | handled in code for both answers; service answer UNVERIFIED |
| `sourceDataset` meaning | pending | three distinct facts; export run id as dataset identity |
| Neptune client access path | none | two authored options, offline only |
| Gate figures | 63,682 vertices / 117,442 edges / 13 files / 25 checks | 72,615 / 126,375 / 15 / 31 checks |
Unchanged gaps: no AWS evidence of any kind (no live suite, load or query; nothing here is cross-store integration
evidence); no embeddings (Phase 8); topics empty; `topic-institution-summary-v1` no source; openCypher templates and
bulk-loader behaviour unverified; dry-run evidence from a dirty tree.

## 7. After full check 02: human-run cloud steps (2026-11-28 evening)
This supersedes every "no AWS evidence of any kind" statement above and in the earlier drafts. All steps were
decided, approved and executed by the human in their own terminal; no agent made an AWS call. Details, hashes and
evidence folders: cloud-test-proposal.md, "Progress".
- Read-only preflight: exit 0. Plan 01 (Tiers 1-3 + test roles): 26 to add. **Apply 01: 26 added, 0 changed, 0
  destroyed.** Verify 01: Terraform "No changes" (bookkeeping drift entries accepted by the human); presence checks
  observed.
- **Fixtures 01: S3LiveIT 4/4, DynamoLiveIT 5/5, VectorsLiveIT 5/5; 0 failed, 0 errors, 0 skipped**, as the
  test-loader role, run from the working tree verified equal to ckpt-08. This is the first AWS evidence for the S3,
  DynamoDB and S3 Vectors adapters: conditional writes, read-back, listing, the GSI query, TTL attributes, vector
  put / get / filtered query. S3 answered 404 for a missing key under the prefix-strict policy.
- **What it is not:** it is single-store fixture evidence for three stores. It is NOT cross-store integration
  evidence and NOT a load. Nothing of the J5 export is in AWS. Neptune, the bulk loader, the openCypher templates,
  the loader's live path and the 403 exact-key probe remain never run against AWS. No embeddings exist.
- Resources and fixture data exist in the account and are not cleaned up; cleanup is a separate decision.

## 6. Full check 02 - PASSED
- Command `sbt check` in the repository working tree, on the candidate frozen as ckpt-08; one run, sequential (no
  other JVM running at start or end). Start 2026-11-28T20:33:40Z, end 2026-11-28T22:40:21Z; sbt reports
  "Total time: 7590 s (02:06:30.0)". **`sbt rc=0`.**
- Tests: **3,136 total, 0 failed, 0 errors, 58 skipped** - core 1,162; storage 475 (23 skipped: gated live and
  opt-in suites); entity-resolution 717 (4 skipped); spark 513 (31 skipped); hadoop 269.
- `ledgerCheck` (15 keys, exact key set, unchanged), `graphCheck` (storage -> {core}; no module-local build code),
  `scalafmtVersionCheck`: success.
- Marker: `.claude/.last-test-run` written by the sbt `markTestRun` task (mtime 2026-11-28 16:40:18 -0600; before:
  09:14:07 from check 01). Not touched by any agent.
- Identity after the run: `git status` listing identical to the ckpt-08 `status-all.txt`; `modules/core/src`,
  `modules/storage/src`, the converter directory and `LoadExchangeSuite.scala` compare identical to ckpt-08; HEAD
  unchanged; 28 porcelain lines.
- Raw: `P/evidence/full-check-02/` (`sbt-check.log` sha256
  `fe6070c61d29c0faab745b58849dacf3e67baa80f0a35170a2d300126b91cf0f`, `exit-code.txt`, `start-utc.txt`,
  `end-utc.txt`, `marker-before.txt`).
- Not shown by this check: anything against AWS (every live suite is a visible skip); Terraform (separate mocked
  tests). It ran in the working tree without network isolation, as check 01 did.
- The reviewer's condition ("conditional on the full `sbt check` ... passing") is met by this result; the reviewer
  itself has not read this log.

## 8. Neptune tier and the end-to-end J5 load (2026-11-29, human-run; supersedes the "never run" statements above)
All steps were decided, approved and executed by the human in their own terminal with hash-checked scripts kept
outside the repository (`P/cloud-packet/neptune-01/`, each independently reviewed by code-reviewer before use). No
agent made an AWS call. Evidence folders are under `/home/logan/scholarchain-evidence/`.
| Step | Result | Evidence folder |
|---|---|---|
| Apply 02: Tier 4 (private Neptune, engine 1.5.0.1, db.t4g.medium, SSM access path, stop schedules) | 33 added, 4 changed, 0 destroyed | `p7-neptune-apply02-20261129T002922Z-v1NvWc` |
| Read-only verification of Tier 4 | all passed, nothing unknown | `p7-neptune-verify02-20261129T004831Z-k4ADR4` |
| NeptuneLiveIT (fixture suite, both test roles) | 6/6 passed; loader job LOAD_COMPLETED; read-only principal denied | `p7-neptune-fixture-20261129T005751Z-2locnG` |
| Reset of the fixture cluster (human identity, typed confirmation) | 35 vertices / 28 edges -> verified empty | `p7-neptune-reset-20261129T010050Z-wv9ogm` |
| J5 load, first launch | exit 1 before any load request: AWS's one-hour role-chaining limit on the session | `p7-j5-live-load-20261129T010527Z-uzJSFQ`, `p7-j5-session-diagnostic-20261129T010906Z-iLQpfk` |
| **J5 live load with a local credential broker** (frozen loader, its own container-credentials provider) | **PASSED in one run: 63 minutes, 91,858 requests, load report COMPLETED, bulk load LOADED (job `2d26a885-…`)**; load run `run-23af5b4f-6e99-4088-8b9a-0c7e365ff600` | `p7-j5-live-load-20261129T012403Z-KrWpmZ` |
| Independent read-back (totals and per-label counts, loader job status, S3 and DynamoDB counts) | every compared value equals the local dry run; loader job 1,604,111 records, 0 errors, 0 duplicates | `p7-neptune-probe-20261129T023143Z-OCKUxQ`, `p7-j5-verify-20261129T023211Z-3SATAa` |

**What this is.** One end-to-end load of the J5 artifact - a four-window REAL_SAMPLE **scratch candidate**, not
accepted or production data - by the frozen candidate (ckpt-08, working tree verified identical before every run)
into S3, DynamoDB and Neptune: 72,615 vertices and 126,375 edges in Neptune (per-window COAUTHORED_WITH 52,379 with
54,546 SUPPORTED_BY evidence links, RESOLVES_TO 8,933), 18,153 texts in S3, 73,500 metric items in DynamoDB. It is
cross-store integration evidence for those three stores. All five gated live suites have now passed once against
AWS (S3, DynamoDB, S3 Vectors, Neptune fixtures; the J5 load).
**What it is not.** Nothing of the load is in S3 Vectors (no embeddings exist; the stage is recorded
`NOT_EMBEDDED_PHASE_8`; only 10 labelled synthetic fixture vectors were ever written). The read-back compares
counts, not property values. Reload of an already loaded graph was not tested (by design). DERIVED_FROM is not
built; topics are empty; `topic-institution-summary-v1` has no source. The adapter's 403 exact-key probe was not
exercised (S3 answered 404). The scheduled stop is unverified until the deadline passes. The resources and all test
data still exist and bill; cleanup is undecided.
**Corrections recorded.** The preflight's and the orchestrator's conclusion that the caller could hold a 4-hour
test-role session was wrong for this sign-in (role chaining; one hour). The first version of the runner discarded
the STS error text; the brokered runner keeps a sanitized broker log.

## 9. Shutdown (2026-11-29, human-run) and what the live load does and does not show about idempotency
- **Shutdown confirmed.** Manual stop (step 08, hash `4b03dd03…2d87`, typed confirmation): both stop requests
  accepted at 02:43:55Z and 02:44:00Z; read-back shows the access host `stopped` from 02:44:38Z and the Neptune
  cluster `stopped` at 02:49:43Z. Evidence `p7-neptune-manual-stop-20261129T024320Z-AlJnh2` (seal `0c1a7640…4999`).
  Nothing was deleted. The three interface endpoints, the host's volume and cluster storage still exist and bill;
  Neptune starts a stopped cluster again by itself after seven days (documented), i.e. on or about 2026-12-06. The
  scheduled stop of 07:59:08Z was pre-empted and remains unverified.
- **First load versus replay.** The live evidence is ONE successful FIRST load into empty targets (an empty graph,
  no earlier run of this content in the ledger). It does not exercise the loader's idempotency:
  | Behaviour | Live (AWS) | Local only (in-memory stores / emulators, in `sbt check`) |
  |---|---|---|
  | First load of the artifact end to end | **yes - passed once** | yes |
  | Create-only objects and conditional writes refuse a conflicting second write | per adapter, in the four fixture suites (a handful of fixtures each) | yes |
  | A second load run of the same content skips completed steps | **no** | yes |
  | A partly written step is redone and identical writes count as done | **no** | yes (incl. expiry injected at every request of a fixture load) |
  | A succeeded bulk load is never submitted again; in-doubt or failed submissions need a human decision | **no** (the journal was written once, start to LOADED) | yes |
  | Resume flags (`--continue`, adopt, confirm-no-job, resubmit) | **no** (never used) | yes |
  | Bulk loader's behaviour for element ids that already exist | **no** - not tested by design; not documented on the pages read | not modelled |
  The gate item "Loaders are idempotent" therefore rests on the local tests and the code review; the live run adds
  that the first load works and that the per-adapter conditional-write primitives behave as modelled.
