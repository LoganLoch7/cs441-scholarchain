# Phase 6 - Test and validation report

Assembled by the main orchestrator session from observed logs and sealed evidence, for the human architect's review. Every result names its raw log or evidence directory. Sealed evidence is identified by the SHA-256 of its `SHA256SUMS` file.

Paths: `W` = `/home/logan/scholarchain-recovery/p6-2026-11-11-wiEM73lD/work`; `D` = `W/accept/phase06-drafts-20261124-fresh`; `E` = `/home/logan/scholarchain-evidence`.

## 1. `sbt check` (the repository definition of done)
| Tree | Result | Tests | Log |
|---|---|---|---|
| **Repair-02 candidate** (identity 9baa51c9…), in the isolated clone | **PASSED**, rc=0, 8,218 s | **2,405**: core 923; hadoop 269; entity-resolution 717 (4 skipped); spark and tests/spark 496 (31 skipped). 0 failed | `W/logs/p6r2-full-check-01.log`, sha256 be87a04df5b42ea5341450bbc032fa805af0882c2156df1d8c7ed8841571959e |
| Repair-01 final (history) | PASSED, rc=0, 6,264 s (check 03) | 2,395; 0 failed | `p6r1-orch-sbt-check-03.log`, sha256 0c871717… (`D/77`) |
| Repair-01 history | check 01 failed, on a tree before a test-only fix; check 02 timed out at 7,200 s | - | `D/72`, `D/75` |

- All checks ran offline in a loopback-only network namespace, through the bounded wrapper `p6sbt-check-10800.sh` (sha256 98986947…).
- **`sbt check` in the accepted repository after adoption:** by the human's D3 decision it is skipped only if the adopted tree is proven identical to this tested candidate (identity 9baa51c9…). See human-gate.md, "Adoption".
- **Not met here:** the final submission's clean-checkout `sbt clean check`. The human preserved it as a later requirement.

## 2. Focused tests for repair-02 (`D/110`; logs `W/logs/p6r2-*.log`, copied into `D/repair02-backups/final-01/test-evidence/`)
- **Unfixed code:** the new output tests pass on Apache Spark 4.1.1 (`p6r2-a2`, `p6r2-e2`). **Local Spark does not reproduce the EMR failure.**
- **No-alias variants:** the column-ID tests and the plan-level tests fail (`p6r2-b`, `p6r2-f`, `p6r2-g`). These runs used earlier revisions of the test files.
- **Fixed code, final files:** scalafmt clean; **119 tests, 0 failed** across 14 suites (`p6r2-h`).
- **Runs that tested nothing:** `p6r2-a` (wrong sbt project id) and `p6r2-e` (a compile error in the new suite). `p6r2-c` reported a formatting failure, fixed afterwards.

## 3. Local integration, four windows (data `integration-kdd-2021-2023`)
| Run | Code | Result | Evidence |
|---|---|---|---|
| Reference run-b3d0d46b (interval 4) | repair-01 working tree | Gate PASSED; 0 integrity violations; components equal the independent oracle | `D/repair01-evidence/tmp-runs-copy-01` (`D/69`, `D/82`) |
| CI1 run-240e64a7 (interval 1) | repair-01 final | CompareLogicalRows **EQUAL** to the reference | `D/repair01-evidence/ci1-local-01`, SHA256SUMS b59560df… (`D/104`) |
| Repair-02 run-1afd927c (interval 1) | **repair-02** | **EQUAL** to the reference and to CI1; 34/34 checks per pair | `D/repair02-evidence/fourwindow-local-01`, SHA256SUMS 6e7e109955da387867d7474948ff520274fe35b31c1c9a1c23bb74c2ffe3558a (`D/114`) |

Allowed differences in these comparisons: run identity and provenance fields, file-byte digests, and the enumerated parameters (checkpoint interval, code inventory). Row counts, logical content digests, schemas, partitions, windows, iterations and mismatch counts are identical.

## 4. Bounded EMR Spark runs (EMR Serverless, us-east-2, release emr-spark-8.1.0)
| Run | Code / jar | Result | Evidence |
|---|---|---|---|
| J1 | M17R-era packet | FAILED (history; job run 00gag2v3p3pvco0f) | `D/81` |
| J2 | M17R (older code) | SUCCESS; does not exercise the repaired jobs | `D/81`, `D/88` |
| J3 | repair-01 jar e09bbad5…, interval 4 | **CANCELLED at the 60-minute timeout**; cause **unconfirmed** | `D/94`-`D/97`; archive SUMS f50cc6cb… |
| J4 | repair-01 jar, interval 1 | **START_FAILED**: an unsupported Spark override was rejected; no job ran | `D/106` |
| J4b | repair-01 jar, interval 1 | **FAILED** after 316 s: observed `Conflicting attributes: "communityId"` analysis error at `Summaries.scala:153`. It reached summary construction and passed the earlier stall point. It did not complete export | `D/109`; archive SUMS b6227c25… |
| **J5** | **repair-02 jar 3d071f27…, interval 1** | **SUCCESS**, attempt 1, 382 s | `D/120`; below |

**J5 in detail (job run 00gal555ndru5o0f; Spark run run-6cb0853e-508d-4cc9-bb41-bd4c56c1356b; 2026-11-28)**
- **Authorization:** one attempt, approved by the human as a separate run-limit and budget exception. Record `E/p6-emr-job5-authorization-draft02-20261128T070600Z.txt`, sha256 a5b3617e….
- **Post-check: 26 pass, 0 fail.**
  - Job history is exactly J1-J3, J4b and J5.
  - The four ledgers are consistent.
  - EMR echoed the pinned configuration.
  - Pre-existing bucket objects are unchanged.
  - Evidence SUMS 1f9b408714f234a73a2236170aab05d2c60b1b208876b7f147862ac3de1d505d.
- **Archive:** `E/p6-emr-job5-archive-20261128T074131Z`, SUMS deba1faf62f6ce116a215c287d3fc746898b648bf5cc31375855f3986ea387e8. 185 objects; **export verification PASS (1 checksum file, 81 data files)**.
- **Diagnostics: 7 pass, 0 fail.** The event log is complete; no driver gap over 20 s; 0 OutOfMemoryError lines; the EMR session extensions are set.
- **Manifest check: 181 pass, 0 fail,** against the reference, CI1 and the repair-02 local run. Only the enumerated provenance, parameter and platform differences. Identical: row counts, logical content digests, schemas, **file counts**, partitions, windows, iterations and mismatch counts.
- **CompareLogicalRows: EQUAL** against the reference, **EQUAL** against CI1, **EQUAL** against the repair-02 local run (each rc 0).
- Comparison evidence: `E/p6-emr-job5-compare-p6emr-20261128T071305Z-01a91ef4`, SUMS 4c87e5cb88e90abfeb44e33ae629c135818fc9592fc7282a55ec8c05db294e93.
- **Compute cost:** USD 0.0919 before credits (1.262 vCPU-hours, 4.418 GB-hours). S3 and transfer charges are not included.
- **Disclosed:** the comparisons ran through a corrected standalone copy of the packet's comparison wrapper (sha256 2aa191da…). The copy has two executable-line changes; the launched wrapper lost a timestamp. The comparison rules, the comparator and the launched packet are unchanged.
- **Before launch:** the packet's changed logic passed 42 of 42 offline fixture cases (`/home/logan/scholarchain-fixture-tests/p6-j5-fixture-20261128T065034Z`, SUMS c6a15421…), and a read-only preflight ended READY.

## 5. What the gate items rest on
| Gate item | Evidence |
|---|---|
| Real distributed transformations and graph analytics | J5 on EMR; the local runs |
| No complete graph collected to the driver | Review; 59 bounded driver collects in the reference run metrics |
| Coauthor counts and pair weights on known graphs | Module suites in `sbt check` |
| Components, communities, paths and k-core on hand-checkable fixtures | Module suites in `sbt check`, including the repair-02 lineage suites |
| Bridge measures defined, with limitations | `modules/spark/JOBS.md`; review |
| Time windows explicit in outputs | Export tables and descriptors (windows identical across runs) |
| Partition and shuffle behaviour documented | `modules/spark/JOBS.md`; agent-report.md |
| Code review returns APPROVE | review-report.md (APPROVE WITH MINORS, accepted by the human as passing) |

## 6. Not demonstrated
- Scale beyond four windows of the real sample.
- Driver heap on EMR (not measured).
- The cause of J3's timeout.
- A local reproduction of the EMR analysis failure. No verified matching EMR container image was found.
