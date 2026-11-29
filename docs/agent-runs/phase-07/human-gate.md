# Phase 7 - Human gate (storage adapters and loading)

- **Decided by:** Logan Loch, human architect
- **Decision:** **ACCEPT WITH RECORDED DEVIATIONS**
- **Decision date and time:** 2026-11-28 about 20:50 CST (2026-11-29 about 02:50 UTC), given in the orchestrator session
- **Recorded by:** the main orchestrator session, at the human architect's explicit request ("Prepare the exact human-run commands for the phase commit and completed acceptance records"). This record restates decisions the human already made and adds none. Reviewer verdicts and test results are not human acceptance. The human adopts this record by committing it.
- **Content:** the human's statements are quoted verbatim where marked. The orchestrator's contemporaneous record is `P/reports/00-running-log.md`, with `P` = `/home/logan/scholarchain-recovery/p7-2026-11-28` (outside the repository).

## Acceptance (verbatim)
> My decision is ACCEPT WITH RECORDED DEVIATIONS for checkpoint 08, conditional on the final identity proof and reviewed adoption packet.

## What was reviewed and accepted
- **Accepted base:** `75fccfd767d666ee04f35c86dded4b2afa9edf29` (record commit on accepted Phase 6 `bd25f882061f0074e36be32d510aedd79d61bb6b`).
- **Candidate ("checkpoint 08"):** 133 paths (5 modified, 128 new) under `modules/core/**`, `modules/storage/**`, the load-exchange converter files under `modules/spark/**`, and `infra/terraform/**`; frozen copy `P/backups/ckpt-08-frozen-candidate`, checksum-manifest sha256 `464261d1a0ddd2b9c36b94a54f6aef9b96bde821a55b0b2e7864773dc366e976`.
- **Final identity proof:** `candidate-manifest.tsv` in this directory (sha256 `1635fc3d95d6be4fa89bb46344eb6e6a698b12bec66759c294ee177213a81c13`): status, mode, git blob id and SHA-256 of each of the 133 paths, every file byte-identical to checkpoint 08. Accepted base plus exactly this manifest is git tree `8a8c735c0b708178e6aa7968d0f005af9ba23048`. The adoption helper (`P/adoption/adopt-phase-07.sh`) commits only that tree; it and the record helper (`P/adoption/record-phase-07.sh`) were reviewed by code-reviewer at their final hashes, which appear in the human's commands and in the helpers' evidence folders. The accepted commit is recorded in `commit.txt`.
- **Scope:** storage adapters (S3, DynamoDB, S3 Vectors, Neptune), the loader with a dry run and a gated live path, and their tests; additive core ports, contracts and AWS support; an additive Spark load-exchange converter; a Terraform stack with every tier default OFF. It accepts no later phase.
- **Not part of the accepted candidate:** the operator tooling used for the live runs (`P/cloud-packet/**`, incl. the credential broker) and all evidence folders.

## Decisions (verbatim)
- **Evidence relied on:** "Rely on full check 02, the closure review, the four live fixture suites, the successful brokered J5 load, both read-back verifications, and confirmed manual shutdown. Do not repeat tests merely to replace the dirty-tree label with a commit hash."
- **Limitations preserved:** "Preserve the limitations: DERIVED_FROM remains unimplemented; live reload/idempotency is untested; read-back checked counts rather than all content; generated work summaries are not abstracts; topics and topic/institution summaries lack source data; real embeddings belong to Phase 8. Disclosure does not waive a course requirement."
- **Candidate unchanged; follow-ups; deviations:** "Keep the frozen candidate unchanged, including the Terraform lock file, reviewed sourceDataset rule and strict defaults. Leave unused fallback switches disabled. Carry the named nonblocking review findings and historical documentation paths as explicit follow-ups. Record process deviations without retroactive approval."
- **Operator tooling and cloud resources:** "Keep the operator tooling outside the candidate as preserved evidence. Retain the stopped graph and other resources for the handoff pending a separate cleanup decision; no restart or deletion is authorized."
- **Adoption:** "Finish rehearsing and independently reviewing the adoption helper. Prepare the exact human-run commands for the phase commit and completed acceptance records. Push remains a separate step. Prepare the fresh Phase 8 prompt against the resulting accepted commit."

## Recorded deviations and limitations (not approved retroactively)
- **Process deviations and hook blocks:** `deviations.md` (DEV-1 … DEV-9; HB-1 … HB-18; corrections and notes of the cloud steps and of the adoption preparation), recorded as deviations.
- **Limitations (in the human's words above, with the detail in `completion-addendum.md` sections 5, 8 and 9):**
  - DERIVED_FROM is not built (the export carries decision link rows, not match-decision records);
  - the live evidence is one first load into empty targets; reload, step skipping, redo of a partial step, the resume decisions and the single-submission rule are tested locally only;
  - the read-back compared counts, not property values;
  - `paper-abstract-v1` is fed by generated work summaries, not abstracts;
  - topics are empty and `topic-institution-summary-v1` has no source;
  - no embeddings exist; nothing of the load is in S3 Vectors.
- **Explicit follow-ups carried forward (named by the human: "Carry the named nonblocking review findings and historical documentation paths as explicit follow-ups"):** the named non-blocking findings of the closure review (`review-closure.md`: 01-17, 01-19, 01-20, 02 m9, 02 m13, 02 n3, 03-B2, 04 A8 / N6, 04 A11, 04-B5/B6/B7, 05 model-fingerprint scope, review-06 notes); the historical absolute paths in `modules/spark/LOAD-EXCHANGE.md` (03-B7) and the dirty-tree labels of the J5 figures in the checked-in documents.
- **Other open items noted by the orchestrator (not decisions of the human; listed so they are not lost):** the two bulk-loader fallback variables, left disabled as the human ruled ("Leave unused fallback switches disabled."); the unused 4-hour test-role session limit; the Terraform security scan (not run); the MCP tool-name probe.

## Manual intervention by the human
All cloud actions were decided and run by the human in their own terminal: the read-only preflight; plan and apply of Tiers 1-3 and the test roles; the post-apply verification; the three fixture suites; plan and apply of the Neptune tier; its verification, tunnel and probes; the Neptune fixture suite; the reset of the fixture cluster; the brokered J5 live load; both read-back verifications; the manual shutdown. The human also ran their own reviewed wrappers and a session-limit diagnostic. No agent made an AWS call, held a credential, ran Terraform against the provider or opened the Terraform state.

## Validation relied on
- `sbt check` PASSED on checkpoint 08 (full check 02: 3,136 tests, 0 failed, 0 errors, 58 skipped). `test-report.md`, `completion-addendum.md` section 6.
- Closure review: "APPROVE WITH NAMED NON-BLOCKING NOTES". `review-closure.md`.
- Live: S3LiveIT 4/4, DynamoLiveIT 5/5, VectorsLiveIT 5/5, NeptuneLiveIT 6/6; the brokered J5 live load PASSED (63 minutes, 91,858 requests; 72,615 vertices and 126,375 edges; 18,153 texts; 73,500 metric items); both read-back verifications matched; manual shutdown confirmed 2026-11-29T02:49:43Z. `evidence-index.md`.
- The data is the J5 export chosen at the Phase 6 gate: a four-window REAL_SAMPLE scratch candidate. What is loaded in AWS is test data.

## Adoption
One phase commit of exactly the manifest (helper `P/adoption/adopt-phase-07.sh`), then this record commit; the push is a separate step by the human. No test was repeated after the commit: the committed tree is the tree that was checked and run, by the identity proof above.

## Remaining risks and follow-ups
- Cloud resources of the `p7-storage-test` stack still exist: Tiers 1-3 with test data; the Neptune tier stopped, not removed. While stopped, the interface endpoints, the access host's volume and cluster storage bill (about USD 0.72 per day by list rates), and Neptune starts a stopped cluster again by itself after seven days (documented), i.e. on or about 2026-12-06. Cleanup is a separate, pending decision (`cleanup-proposal.md`).
- The scheduled stop was pre-empted by the manual stop and is unverified.
- Phase 8 inherits: no embeddings, the synthetic index dimension, the missing abstract and topic sources, the DERIVED_FROM gap (`phase-08-handoff.md`).

## Boundaries
- Nothing in this record accepts a later phase, authorizes a push, a restart, a deletion or any cleanup.
- Phase 6 records, frozen candidates and the J5 archive are unchanged.

## Commit
- Accepted Phase 7 commit: see `commit.txt`.
