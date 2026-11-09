# Phase 4 - Human gate (raw ingestion and Hadoop MapReduce)

- **Decided by:** Logan Loch, human architect
- **Acceptance date:** 2026-11-09
- **Recorded by:** the main orchestrator session, at the human architect's request. This record restates decisions the human already made; it adds none. Reviewer verdicts (review-report.md) are not human acceptance.

## Acceptance (EXACT)
> I accept this exact 136-file Phase 4 candidate for application and bounded local repository validation. The final scratch check passed 543 tests: core 311 and Hadoop 232.

- **Base HEAD:** `73a305954a38776b2f46cbcf724bddac2f0a8807`
- **Inventory:** `final5-inventory-post.sha256` (durable copy: `/home/logan/scholarchain-evidence/p4-candidate-2026-11-08/final5-inventory-post.sha256`; path list `final5-paths.txt`)
- **Inventory SHA-256:** `ab74391e86b0ff39a577546f6f34338ae6984e0d4d1fc45d75abf054f270fcf1`
- **Files:** 136 = 2 build (build-engineer) + 45 core (domain-engineer) + 68 hadoop (hadoop-engineer) + 21 tests/hadoop (test-engineer); 15 modified, 121 new; all mode 644.

## Human design decisions recorded in Phase 4
- **Independent tests:** in `tests/hadoop/**` as extra Test directories of the existing hadoop project; no tests project, no new edges, no factory amendment.
- **Blocking ownership:** entity-resolution-engineer specifies semantics, domain-engineer owns shared contracts and pure functions, hadoop-engineer owns MapReduce mechanics; no decisions or thresholds in hadoop.
- **Bounded local execution** under the stated conditions, acknowledging the unresolved advisories; "this is not blanket acceptance of R1-R7."
- **Block-member contract (EXACT):** "I approve the proposed Phase 4 block-member contract change for implementation in scratch. This approves the design change, not acceptance of the completed Phase 4 candidate." CandidateBlock without inline members (exact memberCount, membersDigest); candidate-block-member-v1; ordinals 1..N; incremental digest; streaming Verifier; Phase 5 must consume verified membership; candidate-block-v1 revised in place because unaccepted.
- **Bounded exact-identifier aggregation:** output contract unchanged; status and sources from all members.
- **Validation tightening (EXACT):** "I approve the disclosed validation tightening: reject scheme-incompatible members anywhere in an exact-identifier group, including beyond the retained prefix. Preserve valid-input behavior and record this decision."
- **Termination and quarantine:** deadline and cancellation stop execution; cleanup on every post-submit exit; an unavailable completion status is unknown, never termination; a submission in doubt after an escaping cleanup error leaves the run uncertain (gate quarantined, permit retained).

## Accepted residuals (EXACT)
> I accept the documented residuals for this bounded scope: configured emitted-pair buffering; producer checks distinguished from complete membership verification; the requirement for Phase 5 to verify membership before use; LocalJobRunner thread-model evidence not independently verified; counter-only predicate duplication; configuration-based concurrency verification; the new required configuration keys; and fatal-error wrapping that preserves quarantine. Native XML evidence remains synthetic. Earlier process deviations remain recorded as deviations, not retroactively approved.

## Application and repository validation (test-report.md)
- Applied by the four owners with full-file Writes; one transcription error in `ConfigLoader.scala` was caught and corrected by its owner (agent-report.md).
- Verified: 136/136 by SHA-256 against the durable inventory and by `cmp`; all mode 644; change list exactly the 136 paths; nothing staged.
- **Scratch check** (o43, frozen candidate): rc 0, core 311/311, hadoop 232/232 (543).
- **Repository check** (r01, accepted repository): rc 0, core 311/311, hadoop 232/232 (543); loopback-only namespace, offline existing caches; markTestRun wrote `sbt check: PASS 2026-11-09T02:01:54.168432234Z`.
- Whitespace: `git diff --check` clean; 0 issues across the 121 new files.

## Durable evidence
- **Candidate backup (human-run, verified):** `/home/logan/scholarchain-evidence/p4-candidate-2026-11-08`
  - `p4-candidate-sources.tar.gz` `0687e9d9f01a25f28d2507334e947b38e2de8094bd9bad27a5a6951dc89f7245`
  - `p4-evidence.tar.gz` `38f277592d0e9363d0888c95fd69e585a28c838f32fcf343c44c28debbae3781`
  - `p4-agent-transcripts.tar.gz` `a77b73323b9a31472a6c8017ec89e309e334f6d092eac87cbc1fc678cff4b984`
  - `tracked-changes.diff` `2ed8a751a32f6fe74d71756890cbfaacc21710fbd6251a6970faaaa448364827`
  - `final5-inventory-post.sha256` `ab74391e86b0ff39a577546f6f34338ae6984e0d4d1fc45d75abf054f270fcf1`
  - plus `status.txt`, `PACKAGE-README.md`, `final5-paths.txt`, verified with `sha256sum -c --strict SHA256SUMS`.
- This backup **predates application**. It does not contain the repository validation logs, the repository's MapReduce outputs, the marker-provenance log or these evidence records; those are preserved by the supplemental closeout backup below.
- **Supplemental closeout backup (human-run, verified with `sha256sum -c --strict SHA256SUMS`):** `/home/logan/scholarchain-evidence/p4-closeout-2026-11-09`
  - `p4-evidence-records.tar.gz` `ebb8e89bc117618c7bb52a0177db6ecec2540b11a68fcb14d038cb13994b3c9b`
  - `p4-repo-mapreduce-outputs.tar.gz` `f4b80f3fd3f7bb66e9c768be2a0f01c9ae7a336d811f6b9f93a69d3da6fccdf6`
  - `p4-repo-validation-logs.tar.gz` `87c1fe47931959f37a6d2b375d2078e541b09c71172ac25b5e6da8fe7684be97`
  - plus `repo-status.txt` and `evidence-records.sha256` (equal to the committed evidence records' hashes).
  - It captures the pre-commit closeout evidence (repository validation logs, marker provenance, the five evidence records, the repository run's MapReduce outputs and test reports). It does not contain this later commit-pointer update.

## Boundaries
- No EMR, HDFS/YARN, Spark execution, Docker, AWS, MCP, deployment, full-corpus run or native DBLP XML acquisition occurred. No Phase 5 work occurred.
- O2 (approved deployment environments), O6 (MCP version pinning) and the advisory restrictions R1-R7 remain OPEN and fail-closed. This grants no deployment, full-corpus execution or blanket future toolchain authorization.
- Process deviations (agent-report.md) remain recorded as deviations, not retroactively approved.

## Commit
- Accepted Phase 4 commit: `3b0a68901c9fd4707d921bd8b56e8686730f7cd4`.
