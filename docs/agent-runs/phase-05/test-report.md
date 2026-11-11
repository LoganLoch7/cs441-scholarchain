# Phase 5 - Test and evaluation report

- **Assembled by:** the main orchestrator session (2026-11-11). Every result cites its log. Logs are under `/home/logan/scholarchain-recovery/p5-recovery-2026-11-10/logs/` unless noted. No evaluation was rerun to assemble this record.

## Repository validation (accepted repository, after human application)
- **Human application (2026-11-11):** `PHASE5-PACKAGE-APPLIED-AND-VERIFIED: 111 paths (6 modified, 105 new), hashes and modes match; nothing staged; HEAD 33fe10bf1bd15d0e0443a6b7473fea8a3823f0f5`.
- **Orchestrator pre-check:**
  - the path set was exactly the 111 package paths;
  - all hashes and modes matched;
  - HEAD was unchanged and the index was empty;
  - no sbt JVM was running.
- **Repository `sbt check`** (`r40-repo-sbt-check.log`, sha256 `eacaa19128d7d77a081fc9e8b5e8eb03e9f63687e05892410bd36ca9fdf0017f`):
  - rc 0;
  - core 328/328, hadoop 232/232, entityResolution 535/535: **1,095 tests**;
  - loopback-only network namespace and the offline durable cache;
  - ledger `8d819995...` and the module graph unchanged.
- **Test marker:** the check's `markTestRun` step wrote `sbt check: PASS 2026-11-11T19:14:33.166420547Z`. Its mtime moved from 1794189714 to 1794424473. Before-state record: `records-closeout/repo-validation/marker-pre.txt`.
- **After the check:**
  - inventory, modes, path set, HEAD and empty index unchanged;
  - dependency cache content unchanged;
  - Phase 4 sample-run inputs unchanged.

## Candidate validation (c13 = the package tree)
- **`r35`, isolated `sbt check` on c13:** rc 0, 1,095 tests. It includes the errata tests: `EndToEndSuite` (E1 wording, and pins on the p0r12 descriptor and digest) and `RunReportProvenanceSuite`.
- **`r36`, resolution runs from c13:**
  - 183 researcher and 30 work decisions, identical to the clean p0r12 runs except for decision/run IDs, timestamps and provenance;
  - all 84 canonical researcher IDs and the issued-ID registry identical;
  - the frozen queue byte-identical;
  - the run-report wording corrected.

## Evaluation provenance (metrics attributed to the code that produced them)
- **p0r7 at `b127859`:** calibration and the single original held-out evaluation (report `c3c3be3f...`).
- **p0r12 at `b68059c1`:**
  - calibration: `r24`, report sha256 `3a345bd43e27a3e9ce4839a3afb42ecff2313ee0717ac68091e7bca61190ffc3`;
  - freeze: `56a72a1f...`, `r25`;
  - one **EXPOSED-SET re-evaluation** of the same 118 held-out pairs: `r26`, report sha256 `b60e431edb4b81f48ef913b707c9325dbbd0a94412da5255bc584f99d43ad03f`. This is not an independent holdout.
  - Code identity in these reports: revision `b68059c1`, module code digest `fa006a47...`. Both reports state that their overall and by-path results are identical to p0r7.
- **c13:** it was not run against that freeze. Its module code digest (`7b401dc8...` in the r36 run reports) differs from the frozen `fa006a47...`. The human accepted the evidence relationship on two grounds: the policy and configuration are unchanged, and the decisions are identical on all 213 real pairs.

### Calibration (p0r12 at `b68059c1`, report `3a345bd4...`)
| Kind | Pairs | SAME / DIFFERENT / UNSURE | Accepted (all SAME) | Precision | Recall (end-to-end) | F1 | CONFLICT (by label) | NOT_GENERATED | Active rejections | Coverage |
|---|---|---|---|---|---|---|---|---|---|---|
| Researcher | 134 | 52 / 79 / 3 | 52 | 52/52 = 1 (Wilson 95% lower 0.931) | 52/52 = 1 | 1 | 8 (5 DIFFERENT, 3 UNSURE) | 74 (all DIFFERENT) | 0 | 52/131 = 0.397 |
| Work | 51 | 18 / 33 / 0 | 18 | 18/18 = 1 (lower 0.824) | 18/18 = 1 | 1 | 0 | 33 (all DIFFERENT) | 0 | 18/51 = 0.353 |

### Exposed-set re-evaluation (p0r12 at `b68059c1`, freeze `56a72a1f...`, report `b60e431e...`)
| Kind | Pairs | SAME / DIFFERENT / UNSURE | Accepted (all SAME) | Precision | Recall (end-to-end) | F1 | CONFLICT (by label) | NOT_GENERATED | Active rejections | Coverage |
|---|---|---|---|---|---|---|---|---|---|---|
| Researcher | 84 | 32 / 51 / 1 | 32 | 32/32 = 1 (lower 0.893) | 32/32 = 1 | 1 | 1 (UNSURE) | 51 (all DIFFERENT) | 0 | 32/83 = 0.386 |
| Work | 34 | 12 / 22 / 0 | 12 | 12/12 = 1 (lower 0.758) | 12/12 = 1 | 1 | 0 | 22 (all DIFFERENT) | 0 | 12/34 = 0.353 |

### Reading the tables
- **Denominators:**
  - Coverage = labelled SAME/DIFFERENT pairs decided ACCEPTED, divided by all labelled SAME/DIFFERENT pairs.
  - UNSURE pairs (3, 0, 1, 0) are excluded from every precision, recall, F1 and coverage denominator. They are never counted as negatives.
- **Not active rejections:**
  - NOT_GENERATED means blocking did not produce the pair. It is NOT an active rejection.
  - CONFLICT is a distinct outcome and is not a rejection either.
  - The REJECTED and UNRESOLVED counts are 0 in all four rows, so true negatives from active rejection are 0.
- **By path:**
  - EXACT_ID decided almost every accepted pair.
  - The deterministic-bibliographic path decided 3 researcher pairs and the probabilistic path 1, in calibration only.
  - The **LLM-path evaluated count is 0**, so its metrics are UNDEFINED. They are neither zero nor perfect.
- **Errors:** no false positives and no false negatives are available for error analysis. The threshold sweep is effectively flat.
- **Scope:**
  - These are small, single-sample results: one KDD 2023 sample.
  - The labels are AI-assisted and human-approved by a single reviewer.
  - The held-out split is exposed.
  - They do not establish broad matching accuracy beyond this sample.

## Whitespace (applied package)
- **Frozen queue CSVs keep their CRLF bytes:**
  - `datasets/review/er-review-v1/review-calibration.csv`: 186 CR on 186 lines;
  - `review-held-out.csv`: 119 CR on 119 lines.
- **`modules/entity-resolution/SPEC.md`:** lines 1838 and 1934 contain only two spaces each (accepted exception).
- **All other package files:** no CR, trailing whitespace or tab in the remaining 109 files.
