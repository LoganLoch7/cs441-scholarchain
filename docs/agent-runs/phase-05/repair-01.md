# Phase 5 - Repair record 01 (scratch loss recovery and errata)

- **Assembled by:** the main orchestrator session (2026-11-11).

## R-1: scratch loss (2026-11-10)
A machine restart ran `systemd-tmpfiles --boot`, which deleted the session scratch under /tmp, including candidate 2 (p0r11, never backed up), its runs and logs, and the offline dependency cache. The accepted repository and `/home/logan/scholarchain-evidence` were unaffected.

## Recovery (human-authorized)
- Durable root `/home/logan/scholarchain-recovery/p5-recovery-2026-11-10`; owner agents worked under a durable TMPDIR scratch (human option A).
- Transcripts preserved (67 files, hashed); `b127859` restored from the verified bundle and checked against its 88-file inventory; evidence archives restored and verified by the human.
- Dependency cache restored once from Maven Central (the only repository used; 878/878 artifacts match published SHA-1), then offline isolated builds only; baseline check of b127859 reproduced 978 tests.
- Owner-routed reconstruction by replaying each owner's recorded Write/Edit operations (345 edits; 11 needed whitespace/comment-aware matching) onto b127859, then owner Edits for formatting. 26 of 28 files with surviving pre-loss hashes matched byte-for-byte before relabelling; `Policy.scala` is reconstructed content; test-engineer files had no surviving hashes. New unused label `p0r12`; treated as a new, unvalidated recovery candidate, then validated (final check 1,092 tests), reviewed and checkpointed by the human as `b68059c108d6e3f96c614717420c1763c1e22bfe`.

## Errata R2 (2026-11-11)
E1-E6 from the closeout review: false run-report provenance ("no labels exist") replaced with what a run reads and a pointer to SPEC 27.12; affiliation invariance scoped to the none-unavailable configuration; stale SPEC text; inert rule-ladder route described; exposure wording; recovery-validation history. No matching, scoring, threshold, configuration, adapter or prompt change; policy descriptor and digests unchanged, so p0r12 kept. Validated: 1,095 tests; decision equivalence on all 213 real pairs.

## Backups (human-run, verified)
`p5-p0r7-2026-11-09`, `p5-p0r7-freeze-2026-11-09`, `p5-p0r7-heldout-labels-2026-11-09`, `p5-p0r7-heldout-eval-2026-11-09`, `p5-recovery-p0r12-runs-2026-11-10`, `p5-recovery-p0r12-clean-2026-11-10`, `p5-recovery-p0r12-closeout-2026-11-11`, `p5-final-package-2026-11-11` (all under `/home/logan/scholarchain-evidence/`).
