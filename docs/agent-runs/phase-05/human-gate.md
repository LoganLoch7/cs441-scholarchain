# Phase 5 - Human gate (entity resolution)

- **Decided by:** Logan Loch, human architect
- **Acceptance date:** 2026-11-11
- **Recorded by:** the main orchestrator session, at the human architect's request. This record restates decisions the human already made; it adds none. Reviewer verdicts (review-report.md) are not human acceptance.
- **Content:** RECONSTRUCTED SUMMARY, not verbatim quotation. The ratification below was restated from the orchestrator's contemporaneous record `/home/logan/scholarchain-recovery/p5-recovery-2026-11-10/records-closeout/ratification-2026-11-11.md` ("recorded verbatim in substance") and the session summary. The package identities are copied exactly from the pinned package files.

## Ratification (RECONSTRUCTED SUMMARY)
The human ratified the exact Phase 5 application package as one indivisible unit:
- Accepted base: `33fe10bf1bd15d0e0443a6b7473fea8a3823f0f5`
- Combined diff SHA-256: `d04dd6bab26fa0d5cbfc254ecf39cb08741e281b03825fe8375722eaab017164`
- Package inventory SHA-256: `67c647445f3a855bf3f6f8db400d9c6250d96fa482846f6c0bbef52d220ad396`
- Package path-list SHA-256: `07a93b45a6dc85cabe8a6aced02a98209c00cd96e698dd974849988e2e718995`
- Package modes/hashes SHA-256: `38b46fb6c1e173e182db1997f7906a132f6684cd7e5a327c4247214e5c1ec48a`
- Scope: 111 paths; 105 added, 6 modified; no deletions or mode changes.

In substance, the human also:
- **Accepted the limitations** recorded in the backed-up ratification statement:
  - provisional thresholds;
  - disabled affiliation scoring;
  - an unconfigured LLM;
  - AI-assisted, human-approved annotations;
  - exposed-set evaluation;
  - limited matching-path coverage;
  - the recovery history;
  - the documented residual risks.
- **Stated** that:
  - this is the human's project acceptance, not an instructor waiver;
  - historical evaluation metrics remain attributed to `b68059c1`;
  - the corrected package is supported separately by its 1,095-test check, reviewer approval and verified decision equivalence;
  - process deviations remain recorded, not retroactively approved;
  - O2, O6 and R1-R7 remain open.

## Human project decisions (2026-11-11; RECONSTRUCTED SUMMARY of `records-closeout/decisions-2026-11-11.md`)
- **Affiliation compatibility:**
  - The comparison is implemented and its score influence is zero.
  - The course (README line 1218) is read as requiring a feature function, not nonzero influence.
  - Known limitations: comparator weaknesses, no real two-sided pairs, and influence never validated.
  - Not an instructor approval or waiver.
- **LLM adjudication:**
  - The adapter is unconfigured, the default is none-unavailable, and there are no live calls.
  - The LLM-path evaluated count is 0 and its metrics are undefined.
  - Whether a configured LLM should receive affiliation text is deferred.
- **Annotations:**
  - 303 AI-assisted annotations, explicitly reviewed and approved by Logan Loch: 185 calibration and 118 held-out.
  - Limitations: batch approval, a single reviewer, exposure to the sampling design.
  - Not independently generated and not fully blinded.
- **Evidence relationship:**
  - Calibration and the exposed-set re-evaluation, measured at `b68059c1`, remain attributed to `b68059c1`.
  - The package (the c13 tree) is supported separately.

## Application and repository validation (test-report.md)
- **Application:** the human ran the hash-pinned script `human-apply-phase5.sh` (sha256 `f85f1a8a85257235e4c89c3e64e5e5171864a24018591afb9f9bcda1cf3fdfe1`; `git apply --whitespace=nowarn`, no staging). Reported result: all 111 paths verified by hash and mode, nothing staged, HEAD `33fe10b`.
- **Repository `sbt check` (r40):** rc 0, 1,095 tests (core 328, hadoop 232, entityResolution 535). It ran offline with loopback-only networking. The inventory was unchanged before and after.
- **Accepted whitespace exceptions:**
  - the frozen queue CSVs keep their CRLF bytes (186 and 119 CR);
  - `SPEC.md` lines 1838 and 1934 are whitespace-only.

## Durable evidence
- Ratified package backup: `/home/logan/scholarchain-evidence/p5-final-package-2026-11-11`. It holds:
  - the bundle to `b68059c1`;
  - the 111 candidate files with their modes;
  - the combined diff and inventories;
  - the ratification statement and application plan;
  - the closeout records and logs.
- Closeout evidence backup (human-run, verified `CLOSEOUT-EVIDENCE-BACKUP-VERIFIED ... records=6 closeout-files=13`): `/home/logan/scholarchain-evidence/p5-closeout-evidence-2026-11-11`. SHA256SUMS verified (all 7 entries OK; SHA256SUMS sha256 `8d7996f75f6b2410f6cb5257ede74499cdf753ce796702b445dc1414f9fd4c0e`); `phase05-evidence-records.tar.gz` `c8518e711dcd991e012c2be18980bcec23bf5633483a8a91b96b3958efda9dff`; `closeout-validation.tar.gz` `8798504c3ac708bd22fd4921ff5b21abd00c2368f8de153e55d70fe050f8c981`. It captures pre-commit evidence (the six records as committed, the r40 log, repository-validation and marker-provenance records, pins, verifier and staging/commit script); it excludes this later commit-pointer update and commit.txt.
- Earlier backups: see repair-01.md.

## Boundaries
- None of the following occurred: a live LLM call, credential use, AWS or MCP use, a deployment, Spark execution, a full-corpus run, or any Phase 6 work.
- O2, O6 and R1-R7 remain OPEN.
- Process deviations (agent-report.md) remain recorded, not retroactively approved.

## Commit
- Accepted Phase 5 commit: 68fed10e4303edea33fbd073c7e80d50df51e9c9
