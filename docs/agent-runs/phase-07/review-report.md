# Phase 7 - Review report (code-reviewer) (DRAFT, outside the repository)

**Status: DRAFT assembled by the main orchestrator session from the code-reviewer's reports as returned, for the
human architect's review. Not a gate record. A reviewer verdict is not human acceptance.**

The reviewer is read-only: it wrote no file and executed nothing (no compilation, no `sbt`, no `terraform`, no hash).
Facts that need a command (test totals, hashes, file identity) were checked by the orchestrator and are in
test-report.md. Condensed verdicts as recorded at the time: `P/reports/10-…` to `P/reports/15-…`, with
`P` = `/home/logan/scholarchain-recovery/p7-2026-11-28`.

## Verdicts
| # | Scope | Verdict | Record |
|---|---|---|---|
| 01 | core additions (ports, records, config, `core.aws` HTTP / SigV4 / credentials) | **REQUEST CHANGES (narrow)**: 2 MAJOR (load-exchange consumer cross-check; row provenance run id), 15 MINOR, notes. `core.aws` security work: no blocker | `P/reports/10-review-core-01.md` |
| 02 | storage adapter layer | **REQUEST CHANGES**: 3 MAJOR (M1 stale served-run provenance; M2 second load breaks the GraphRun pointer; M3 Cypher never evaluated by an engine), 13 MINOR. No blocker | `P/reports/11-review-storage-adapters-02.md` |
| 03 | core fixes (re-review) and the Spark load-exchange converter | core **APPROVE WITH MINORS**; converter **APPROVE WITH MINORS** | `P/reports/12-review-core-fixes-and-converter-03.md` |
| 04 | storage loader; offline Terraform stack | loader **REQUEST CHANGES** (1 MAJOR: step content hashes omit loader version, model fingerprint, dryRun); Terraform **APPROVE WITH MINORS** | `P/reports/13-review-loader-and-terraform-04.md` |
| 05 | re-review of all fix rounds and the new live suites, before the freeze | **REQUEST CHANGES = READY AFTER MUST-FIX ITEMS** (MF1 core doc text; MF2 NeptuneLiveIT cluster precondition) | `P/reports/14-rereview-fix-rounds-05.md` |
| 06 | confirmation of the last fix round (ckpt-06 vs ckpt-07), run in parallel with full check 01 | **APPROVE = CONFIRMED WITH NOTES. No MUST-FIX. Nothing found that invalidates the frozen candidate** | `P/reports/15-confirmation-review-last-round-06.md` |

**Reading of the gate item "The reviewer approves schema and failure-handling behavior":** the last verdict on the
frozen candidate is review 06 (APPROVE, with notes), following review 05's conditional verdict whose two must-fix
items review 06 confirmed fixed. Review 06 covered only the last round; the full candidate was read in reviews 02-05,
and review 05 did not read every file in full (list below). There is no single review that reads the whole frozen
candidate and returns a plain APPROVE. Whether this passes the gate item is the human's decision.

## Checks common to the reviews
- **Ownership:** PASS. Changed paths only under `modules/core/**`, `modules/storage/**`, the converter files under
  `modules/spark/**` and `infra/terraform/**`.
- **Module boundaries:** PASS. storage depends on core only; no AWS SDK; no cross-module import. (Check 01's
  `graphCheck` shows the same edges.)
- **Secrets:** PASS. Documentation example keys, sentinel values and `.invalid` hosts only; the J5 manifest test
  resource contains no `s3://`, ARN, bucket name or account id (pattern search).
- **Provenance:** FAIL in reviews 01 and 02 (findings below), fixed and confirmed in 03 and 05.
- **Tests:** no test count dropped between snapshots; no new assume/ignore outside `live/`.

## MAJOR findings and their final status
| Finding | Owner | Final status |
|---|---|---|
| 01-1 consumer must cross-check the exchange manifest against the source export manifest | domain-engineer | FIXED (mandatory step 0 `verifyAgainstSource`); confirmed review 03 |
| 01-2 row `provenance.runId` never compared with `sourceExportRunId` | domain-engineer | FIXED (`checkLine(…, sourceExportRunId)`); confirmed review 03 |
| 02-M1 served-run provenance cached forever | storage-engineer | FIXED (every template returns `sourceExportRunId`; a differing row is Malformed; pointer re-read after 30 s); confirmed review 05 |
| 02-M2 GraphRun vertex keyed by the load run | storage-engineer | FIXED (content id from `sourceExportRunId` + exchange-manifest hash); confirmed review 05; core wording fixed (MF1), confirmed review 06 |
| 02-M3 openCypher templates never evaluated by a Cypher engine | storage-engineer | **CANNOT BE FIXED LOCALLY.** Labelled "UNVERIFIED against Neptune" in docs, bulk-load manifest and load report; a smoke check exists and has never run against Neptune |
| 04-A1 step content hashes omit loader version, model fingerprint, dryRun | storage-engineer | FIXED; confirmed review 05 |
| 05-MF1, 05-MF2 | domain-engineer, storage-engineer | FIXED; confirmed review 06 |

## Open findings on the frozen candidate (none rated blocking by the reviewer)
- **Review 06 notes:** credential waiter bound measured from entry (a queued waiter can get "refresh timed out"
  without a hung transport; fails closed); no back-off recorded when an injected env/readFile function throws;
  `liveInflaters` is a process-wide test-observability counter incremented by production reads; `LiveKit` `-1`
  sentinel ambiguity; `isLetterOrDigit` admits non-ASCII letters left of the host suffix (no bypass found); stale
  comment wording in `S3LiveIT.scala:14-16`, `VectorsLiveIT.scala:18-20`; `LIVE-INTEGRATION.md:82-84` retry-budget
  count slightly low.
- **Partly fixed:** 02-m9 (DynamoDB multi-call reads have no overall deadline); 02-m13 (one bad key still fails a
  listing page; fails closed); 03-17 (frozen Phase 6 `json/Wire.scala:171` echoes an unsupported schemaVersion raw);
  04-A11.
- **Not fixed, by design or pending the human:** 01-20 SigV4 path-normalisation / duplicate-header vectors (no
  published known-answer vectors; none invented); 03-B7 absolute home paths in `modules/spark/LOAD-EXCHANGE.md` and
  in the conversion manifest/summary; 04-A9 RESOLVES_TO reification; 04-A10 `sourceDataset`; 01-18 WORK_SUMMARY in
  `paper-abstract-v1`; 01-19 package cycles inside core; 01-23 loopback-socket suite.
- **Terraform notes:** B5 loader policy allows PutItem on all six tables (the loader writes three); B6 lock file has
  one platform hash; B7 no audit-log parameter group, flow logs or S3 access logging (test stack). The ListBucket
  `StringLike` narrowing (04-B2) is applied and awaits a human security decision.

## Limitations the reviewer asked to have recorded (review 05)
- Cypher templates unevaluated by any engine. Live suites never run; S3-only is not cross-store evidence.
- A 403 for a missing S3 key under the prefix-strict policy is LIKELY; expected to be the first live blocker;
  fallback `StringLikeIfExists` for the loader policy only (human security decision).
- "A different exchange into a non-empty cluster" is a documented human decision, not refused in code (unreachable
  today: `dryRun = false` is refused). A re-conversion of the same export has another manifest hash and graphRunId.
- The model fingerprint covers labels, id rules, endpoint label sets and CSV headers, not how a property value is
  computed (relies on a manual StepVersion bump). The ledger content key has no target identity.
- SERVICE_REJECTED_BATCH vectors may already be written; reported as retryable.
- The retry budget does not cover the credential fetch (≤ 10 s). Gzip reader: FHCRC skipped; FNAME/FCOMMENT scans
  bounded only by maxStoredBytes. Converter: glob metacharacters in an export path would be misread (fails closed).
- The real dry runs came from a dirty tree: regenerate from a committed tree before citing the numbers as results.
- Bulk-loader behaviour for a backslash before a doubled quote (2 Work values) is NOT guaranteed to fail closed:
  the first thing to check on a live load.

## What the reviewer could not verify
Compilation; `sbt check` and the marker; `terraform test`; flakiness of the real-time threaded credential tests;
munit's handling of the hand-caught LinkageError; byte-level equality of files compared by line count; assertion-level
weakening inside test bodies; all live-service behaviour.
Not read in full in review 05: GraphBuild, LoadReport, VectorPrep, StateStores, DynamoClient, S3ObjectStore, RunLoad,
the non-IAM Terraform files, the stack README, most test bodies (GraphBuild and the loader were read in review 04,
the adapters in review 02).
