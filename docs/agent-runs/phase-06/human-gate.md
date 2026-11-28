# Phase 6 - Human gate (Spark collaboration analysis; corrective phase)

- **Decided by:** Logan Loch, human architect
- **Decision:** **ACCEPT WITH RECORDED DEVIATIONS**
- **Decision date and time:** 2026-11-28 02:04 CST (08:04 UTC)
- **Recorded by:** the main orchestrator session, at the human architect's explicit request. This record restates decisions the human already made and adds none. Reviewer verdicts (review-report.md) and test results (test-report.md) are not human acceptance.
- **Content:** the human's statements are quoted verbatim where marked. The orchestrator's contemporaneous record is `D/100-final-decision-packet.md`, with `D` = `/home/logan/scholarchain-recovery/p6-2026-11-11-wiEM73lD/work/accept/phase06-drafts-20261124-fresh` (outside the repository).

## Acceptance (verbatim)
> I ACCEPT WITH RECORDED DEVIATIONS the repair-02 Phase 6 candidate with tree identity:
> 9baa51c95532d8f495f58a2c2678d0b3301c2c565d6ccf194a36104512bf0394

## What was reviewed and accepted
- **Accepted base:** `4a9bcc3f151d4148df4db08f8fbdd3f22dd1df60` (accepted Phase 5).
- **Candidate:** the content of the provisional checkpoint M17R `59df25f0dbfda9a2bbf806f2542237c5f3c5fd93`, plus the repair-02 overlay of 77 paths (48 modified, 29 new).
- **Tree identity** (tool `p6-tree-identity.sh`, sha256 01a46843…): `9baa51c95532d8f495f58a2c2678d0b3301c2c565d6ccf194a36104512bf0394`, 721 paths, not counting this `docs/agent-runs/phase-06/` directory.
- **Code inventory:** `49b8eee6be7f29c8138678d1c928e4066d5124da679db4c0621b34215e523d47`.
- **Jar built from it:** sha256 `3d071f275b09b5b2731feaf8478d9fede458d6e453c6fe95125cc508ef547383`.
- **Scope:** corrective Phase 6. It includes:
  - the disclosed corrections to earlier phases' modules (hadoop, entity-resolution, datasets);
  - early-adopted infrastructure support for the bounded EMR validation, with its cost-control harnesses.
  - It accepts no later phase.

## Decisions (verbatim)
- **D1 (EMR requirement):** "Accept the bounded EMR requirement as met by J5: SUCCESS, passing post-check, verified archive/export, passing manifest checks, and all three row comparisons EQUAL. Preserve the historical failures, the unconfirmed J3 cause, the four-window scope, and the comparison-helper correction."
- **D2 (review gate):** "Accept APPROVE WITH MINORS as passing the review gate, with the proposed dispositions in record 100 §4 recorded explicitly. I explicitly accept Hadoop m6: the Git probe can execute repository filter drivers. Accept the disclosed J5 comparison-wrapper defect and its reviewed standalone correction. Preserve process deviations as deviations; this does not authorize them retrospectively."
- **D3 (adoption):** "Choose one squashed phase commit plus the record commit. You may assemble the Phase 6 gate records for my review. Skip the optional duplicate post-adoption sbt check only if the adopted tree is proven identical to the tested candidate. Preserve the final submission's clean-checkout sbt clean check requirement."
- **D4 (k-core comparability):** "Choose A—retain the current k-core semantics; fix the contradictory comment in the next separately assigned core change, without changing this frozen candidate."
- **D5 (heap):** "Accept the documented heap limitations, with the proposed documentation follow-up. Do not claim measured EMR heap or a proven J3 cause."
- **D6 (checkpoint interval):** "Recommend checkpoint interval 1 for future bounded EMR argument files; leave the code default unchanged. This authorizes no additional cloud run."
- **D7 (unused contracts):** "Keep the unused v1 contracts."
- **Phase 7 input:**
  > For Phase 7, choose the validated J5 archived export, Spark run run-6cb0853e-508d-4cc9-bb41-bd4c56c1356b, whose export-manifest SHA256 is:
  > 059f0c5523d73a4ab2648f6861cdf852874497fce0f0ccd2c070bf42776c9350
  >
  > Accept its existing four descriptors once the adopted source identity is proven. Preserve its historical scratch-candidate provenance.

## Recorded deviations and accepted limitations
- **EMR history:**
  - J1 failed (an M17R-era run).
  - J2 succeeded on older code (M17R).
  - J3 (repair-01 jar) was cancelled at the 60-minute timeout. Its underlying cause is **unconfirmed**.
  - J4 ended START_FAILED on an unsupported override.
  - J4b (repair-01 jar) failed with an observed conflicting-column analysis error.
  - J5 (repair-02 jar) is one successful run, at four windows of a real sample.
- **J5 comparisons:** they ran through a corrected standalone copy of the packet's comparison wrapper. The comparison rules, the comparator and the launched packet are unchanged.
- **Review:** APPROVE WITH MINORS. The open minors and their follow-ups are listed in review-report.md.
- **Hadoop m6, explicitly accepted:** the git probe's `git status` can execute repository filter drivers.
- **Heap:** little local headroom on the four-window sample. Driver heap on EMR was not measured. No J3 cause is claimed.
- **Scope of results:** a four-window REAL_SAMPLE scratch candidate. Topic tables are empty. Larger scale is not demonstrated.
- **Corrective process:**
  - the implementation began in one prolonged provisional session (disclosed);
  - two repair loops (repair-01.md, repair-02.md);
  - human-authorized exceptions for EMR: a one-run budget exception for J3 (inside the original three-run limit), then the separate run-4, run-4b and run-5 run-limit and budget exceptions for J4, J4b and J5.
- **Process deviations** (agent-report.md, repair-01.md, repair-02.md): preserved as deviations. **Not authorized retrospectively.**

## Manual intervention by the human
- The human ran every human-only step in their own terminal:
  - the EMR launches, post-checks, archives and comparisons;
  - the backups;
  - the offline fixture tests;
  - the four-window local comparison;
  - the adoption and the commits. The push and the fresh-clone check follow this record.
- The human authorized each EMR attempt separately.
  - For J4b and J5 the launcher output shows the typed authorization words (`D/106`, `D/120`).
  - Before the second J5 preflight the human re-authenticated to AWS, after the first preflight found the session expired (`D/119`).
- An external assistant (Codex) supplied hash-checked launcher wrappers and the corrected comparison helper. As the human reported to the orchestrator, it also independently verified several results.

## Validation relied on (test-report.md)
- **`sbt check` on the candidate:** PASSED; 2,405 tests, 0 failed.
- **Four-window local run of the candidate:** logically EQUAL to the reference and to CI1.
- **J5 on EMR Serverless:**
  - SUCCESS;
  - post-check 26/0;
  - archive verified, with export verification PASS;
  - manifest check 181/0;
  - CompareLogicalRows EQUAL against three local runs.

## Adoption
- **Shape:** one squashed phase commit on `4a9bcc3`, then a record commit (D3).
- **Identity proof:** the adopted tree must reproduce tree identity `9baa51c9…` in the repository before the phase commit, and again on a fresh clone from the remote after the push.
- **Post-adoption `sbt check`:** skipped only because that identity proof shows the adopted tree is the tested candidate (D3). If the proof fails, the adoption stops.
- **Still required later, not met by this gate:** the final submission's clean-checkout `sbt clean check`.

## Remaining risks and follow-ups (separately assigned; none is Phase 7 storage work)
- The CR-1 comment fix (domain-engineer), and the other minors in review-report.md.
- Heap documentation for runs with more than four windows (spark-engineer).
- Checkpoint interval 1 as the documented setting for bounded EMR argument files (D6).
- Other EMR-only join rejections cannot be ruled out beyond the audit, the review and J5's success.
- No further cloud run is authorized.

## Durable evidence (outside the repository)
- **Candidate backup:** `D/repair02-backups/final-01` (SHA256SUMS `6935667be9049bfe3e9b7829292e61e2ade72e5521bf2f940617f498aed37b6d`), with the M17R bundle `…/work/backup-m17r-59df25f.bundle` (sha256 `48b65865ee5fe237a373e8827fed4490ebe7832aad62912083f10ce729e70ff4`).
- **Four-window local evidence:** `D/repair02-evidence/fourwindow-local-01` (SHA256SUMS `6e7e109955da387867d7474948ff520274fe35b31c1c9a1c23bb74c2ffe3558a`).
- **J5:**
  - archive `/home/logan/scholarchain-evidence/p6-emr-job5-archive-20261128T074131Z` (SHA256SUMS `deba1faf62f6ce116a215c287d3fc746898b648bf5cc31375855f3986ea387e8`);
  - comparisons `/home/logan/scholarchain-evidence/p6-emr-job5-compare-p6emr-20261128T071305Z-01a91ef4` (SHA256SUMS `4c87e5cb88e90abfeb44e33ae629c135818fc9592fc7282a55ec8c05db294e93`).
- **Decision and run records:** `D/100` to `D/121`.

## Boundaries
- No deployment, no storage loading and no Phase 7 work occurred.
- The only cloud actions recorded for this phase are the human-run bounded EMR validation runs and their read-only checks and archives. No agent session ran an AWS-mutating command.
- The run-limit and budget exceptions are consumed. No further cloud run is authorized.

## Commit
- Accepted Phase 6 commit: bd25f882061f0074e36be32d510aedd79d61bb6b
