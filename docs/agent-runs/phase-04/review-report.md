# Phase 4 - Review report

- **Assembled by:** the main orchestrator session, at the human architect's request (2026-11-09), without subagents
- **Reviewer:** project code-reviewer (read-only: Read, Grep, Glob; no Bash, no writes). One instance, resumed for each review. Policy reviews by entity-resolution-engineer (report-only).
- **Scope:** every code review covered the scratch candidate (`P4/repo`, a clone of `73a3059`). Repository equivalence was verified afterwards by the orchestrator: all 136 repository files match the frozen inventory byte for byte and by mode (test-report.md).
- **Reviewer verdicts are dispositions, not human acceptance.** Human decisions are in human-gate.md.

## Review sequence and verdicts (code-reviewer)
| # | Review | Verdict |
|---|---|---|
| 1 | Whole candidate (build, core, hadoop, tests/hadoop) | REQUEST CHANGES: 1 blocking (DblpRecordScanner start-tag loop did not stop at a record start; a malformed start tag could swallow or duplicate later records), 12 nonblocking |
| 2 | Re-review of the fixes | APPROVE; one new nonblocking (timed-out worker not stopped) |
| 3 | Corrections 1 (bounded block memory via the approved block-member contract) and 2 (deadline stops execution) | APPROVE; nonblocking 1-4 (emitted-pair Vector bounded by configuration; J03 buffered all members; no thread wait on failed jobs; thread-model claim unverified) |
| 4 | Fixes for findings 2 (bounded exact-identifier aggregation) and 3 (termination on every exit path) | APPROVE; nonblocking 1-4 (validation tightening; stack bound relies on the 512-character ref limit; successful jobs checked only at run end; post-launch failures wrapped as PipelineAborted) |
| 5 | Completion-status defect fix | APPROVE; nonblocking: a fatal error escaping cleanup could reach thread-only settlement |
| 6 | Fatal-error escape fix | APPROVE; nonblocking: a fatal error escaping cleanup of an already-observed-complete unsuccessful job is settled once more and wrapped as a PipelineAborted cause; the gate stays quarantined (no safety impact) |

## Findings and resolutions
| Finding | Resolution |
|---|---|
| R1-1 BLOCKING scanner start-tag loop | fixed: start-tag loop stops at any record start and emits Truncated; every-split tests by both owners (malformed quote, `<` in quoted value; only a record start truncates, other malformed tags are rejected by the parser) |
| R1-2 truncated OpenAlex author groups not recoverable | documented (core and hadoop docs) |
| R1-3/4/9 doc mismatches | fixed |
| R1-5 silent branches (J03/J04/J06) | fixed: fail loudly or count and reject |
| R1-6 counter-only predicate duplication | accepted residual |
| R1-7 munit timeout not enforced for synchronous suites | fixed (BoundedSuite), then strengthened by correction 2 |
| R1-8 concurrency verified via configuration | accepted residual |
| R1-10 new required config keys | accepted residual |
| R1-11 block member list held in memory | fixed by correction 1 (block-member contract; buffer <= maxBlockSize + 1) |
| R1-12 coauthor names from raw name vs SignatureNames | entity-resolution-engineer ruling R6 (primary SignatureNames); implemented |
| R3-1 emitted-pair Vector | accepted residual (bounded by configuration) |
| R3-2 J03 buffered all members | fixed (core streaming Aggregator; schema unchanged) |
| R3-3 no thread wait on failed jobs | fixed (cleanup on every post-submit exit; RunGate permit retained when unconfirmed) |
| R3-4 LocalJobRunner thread model | accepted residual (unverified class-file reading) |
| R4-1 validation tightening | approved by the human (human-gate.md) |
| human-found: unavailable completion status counted as complete | fixed: unknown is not true; confirmation needs a returned `true` plus no runner threads |
| R5-1 fatal escape -> thread-only settlement | fixed: `inDoubt` marker; gate quarantined first; permit retained; same Error rethrown |
| R6-1 fatal-error wrapping after observed completion | accepted residual ("fatal-error wrapping that preserves quarantine") |

## entity-resolution-engineer policy reviews
- Specification blocking-v1 / features-v1 (keys, fallback ladder, oversize policy, features, identity, core/hadoop split), delivered by report.
- Review of domain-engineer's implementation: REQUIRE CHANGE R1-R5 (DBLP pid normalisation, venue/title/firstKeyEqual definitions, ExactIdentifierGroup OVERSIZE separated from status); all implemented; R6 (coauthor primary names) implemented; no version change because nothing had been emitted.
- Block-member representation: members always in the separate dataset (no inline mode); blocking-v1 semantics unchanged.

## Explicitly accepted residuals (human, 2026-11-09)
configured emitted-pair buffering; producer checks distinguished from complete membership verification; the requirement for Phase 5 to verify membership before use; LocalJobRunner thread-model evidence not independently verified; counter-only predicate duplication; configuration-based concurrency verification; the new required configuration keys; fatal-error wrapping that preserves quarantine; native XML evidence remains synthetic.

## What the reviewer could not verify
Inventory hashes (recomputed by the orchestrator instead), the LocalJobRunner class-file claims, and some test bodies and documentation sections reviewed only through their test results.
