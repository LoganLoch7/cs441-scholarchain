# Phase 7 - Test and validation report (DRAFT, outside the repository)

**Status: DRAFT prepared by the main orchestrator session for the human architect's review. Not a gate record. No
acceptance field is filled anywhere. Test results are not human acceptance.**

Paths: `P` = `/home/logan/scholarchain-recovery/p7-2026-11-28`; `R` = `/home/logan/projects/cs441-scholarchain`;
`J5` = `/home/logan/scholarchain-evidence/p6-emr-job5-archive-20261128T074131Z/s3/outputs/p6emr-20261128T071305Z-01a91ef4`.

Candidate under test: uncommitted working tree on main `75fccfd767d666ee04f35c86dded4b2afa9edf29`, frozen as
`P/backups/ckpt-07-frozen-candidate` (348 entries; checksum-manifest sha256
`d70ad40045c8853def4a0cf07b3a4e4056e2fbb77bb046944a53587d831058ec`).

## 1. `sbt check` (the repository definition of done)
| Run | Tree | Result | Tests | Log |
|---|---|---|---|---|
| **Full check 01** (the only intended full check) | frozen candidate (ckpt-07), in the repository working tree | **PASSED**, `sbt rc=0`, 6,808 s (01:53:28); 2026-11-28T13:20:34Z to 15:14:09Z | **3,071 tests, 0 failed, 0 errors, 56 skipped**: storage 411 (21 skipped); core 1,161; spark 513 (31 skipped); hadoop 269; entity-resolution 717 (4 skipped) | `P/evidence/full-check-01/sbt-check.log`, sha256 `7b6a4013b96447a9ce9a317ee5c00b8194705b89c09fcb36eb69bf75b983df8e`; `exit-code.txt`, `start-utc.txt`, `end-utc.txt`, `marker-before.txt` alongside |
| Premature run (history; **counts for nothing**) | a changing tree | **INCOMPLETE - stopped before any result** (DEV-4, deviations.md) | none | `P/evidence/premature-full-check-20261128T1123Z/` |

- Pre-steps in check 01: `ledgerCheck` (15 keys, ledger sha256 8d819995…4ebf), `graphCheck` (storage -> {core};
  sparkAnalytics -> {core}; services -> {core, rag, storage}; no module-local build code), `scalafmtVersionCheck`: all success.
- Marker: `markTestRun: wrote R/.claude/.last-test-run`; mtime 2026-11-28 09:14:07 -0600 (before: 2026-11-11 13:14:33
  -0600). Written only by the sbt task. No session touched it.
- Candidate held unchanged during the run: no source file under `modules/` or `infra/terraform` is newer than the
  start stamp; after the run, core, storage, the converter files and the Terraform stack compare identical to ckpt-07.
- Module attribution of the five sbt summary lines was made by tallying suite packages in the log.
- The 21 storage skips are the gated live suites (20 `*LiveIT` tests) and 1 opt-in real-artifact suite. The 31 spark
  and 4 entity-resolution skips are the same counts as in the accepted Phase 6 check.
- Check 01 did not run offline in a network namespace (Phase 6's checks did). The build sets none of the live-test
  properties; the reviewer confirmed by reading that a plain `sbt check` cannot contact AWS (review 05).
- **Not met here:** the final submission's clean-checkout `sbt clean check`. Check 01 ran on an uncommitted tree.

## 2. Focused tests during development (owner-reported; superseded by check 01)
| Owner / round | Command (abridged) | Final result | Failures seen on the way |
|---|---|---|---|
| domain-engineer, core, last round | `sbt -batch core/scalafmtCheck core/Test/scalafmtCheck core/test Test/compile` | Passed: Total 1161, Failed 0 | 2 failures in its own two new tests (munit `intercept` vs a JVM-fatal error; tests rewritten with try/catch; no production change). Earlier round: 1 failure (own older assertion on an error text; expectation updated to the stricter message) |
| spark-engineer, converter | `sbt -batch "sparkAnalytics/testOnly scholarchain.spark.LoadExchangeSuite"` | Passed: Total 17, Failed 0 | none reported |
| storage-engineer, last round | `sbt -batch storage/scalafmtCheck storage/Test/scalafmtCheck storage/test Test/compile` | Passed: Total 411, Failed 0, Passed 390, Skipped 21 | S2 first run: 339 total, 6 failed (test expectations plus ONE REAL DEFECT: a resumed report step wrote different bytes under its create-only key; fixed) |
| storage-engineer, S1 | mutation spot check, 3 deliberate breakages | 32 tests failed, then reverted | - |

No test was reported weakened or deleted to pass. The reviewer found no dropped test count and no new assume/ignore
outside `live/` (reviews 05, 06). Assertion-level weakening inside test bodies was not verifiable by reading alone.

## 3. Course-required tests and where they are
| Required test | Where (module suites run in check 01) | Note |
|---|---|---|
| Serialization and deserialization | core wire/golden suites under `core/{p7,port,enums}`; storage `dynamo` item suites, `vectors`, `neptune/GremlinCsvSuite` | |
| Idempotent reload | storage `load/LoaderSuite`, `BoundedLoadIntegrationSuite` (same run id and new run id) | against in-memory stores and local emulators only |
| Missing and malformed metadata | storage `vectors` planning/store suites, `RejectedVectors` | |
| Duplicate vector keys | storage `vectors` suites | |
| Neptune coauthor-edge endpoint and evidence validation | storage `load/GraphValidatorSuite` (failing-row tests per named check) | |
| DynamoDB conditional-write behaviour | storage `dynamo` contract suites over the local emulator | emulator written by storage-engineer, not DynamoDB |
| Local fakes or test containers | in-memory stores (`memory/*`) and in-process HTTP emulators (test kit) | no containers used |
| Bounded AWS integration tests behind an explicit profile | storage `live/{S3LiveIT, DynamoLiveIT, VectorsLiveIT, NeptuneLiveIT}`; `modules/storage/LIVE-INTEGRATION.md` | **WRITTEN, NEVER RUN AGAINST AWS.** Skipped in check 01 |

## 4. Bounded local integration suite and real-artifact dry runs (no AWS)
- `BoundedLoadIntegrationSuite` (in check 01): the loader over the live adapter code talking to local emulators,
  with explicit caps. Its CSV read-back uses the test kit's own reader, so it does **not** prove acceptance by the
  Neptune bulk loader.
- **Converter run on J5** (run once, exit 0): converter run `run-dd213dd4-d4af-4076-9f7a-d6095fd338c0`; source Spark
  run `run-6cb0853e-508d-4cc9-bb41-bd4c56c1356b`; source export-manifest sha256 `059f0c55…9350`.
  Output `P/evidence/j5-load-exchange/run-dd213dd4-…/` (+ `.log`); `load-exchange-manifest.json` sha256
  `1678557fa881df9a7abf6a9a8ef402954e2ecc6802b5efc61e6c783c3511f699`. 26 tables, 341,725 rows, 347,442,618 bytes;
  every table digest MATCH with the source manifest.
- **Dry-run load 2 on J5** (fixed code; run once; exit 0; "COMPLETED"): load run
  `run-75cee361-78dd-4f06-82e4-09d24c6c1461`; output `P/evidence/j5-dry-run-load/run-75cee361-…/` (+ log).
  26 tables / 341,725 rows verified through the strict core reader; 63,682 vertices, 117,442 edges, 13 CSV files,
  209,225,015 bytes; 25 named validation checks, 0 violations; 73,500 metric rows; 18,153 text objects;
  18,153 SYNTHETIC-TEST-ONLY vectors into the fake store, 0 rejected; ledger 16 SUCCEEDED; 44 artifact records;
  bulk-load manifest `PREPARED_NOT_SUBMITTED`.
- Dry-run load 1 (history, pre-fix code): `run-361242c5-9781-4adc-81cb-fbe729ac4320`; same counts; 12 of 13 CSV files
  byte-identical to run 2 (the GraphRun file differs by design: content id `run-90041c77-fe61-4ebf-9202-d0be0a195e4f`).
- **Limits of this evidence:** both dry runs and the conversion recorded `--tree-state dirty` at 75fccfd (the code
  that produced them is not identified by a commit). The export is a four-window REAL_SAMPLE **scratch candidate**.
  **Nothing was loaded into any AWS store.**

## 5. Offline Terraform (stack `infra/terraform/stacks/storage`; owner-reported; not in `sbt check`)
`terraform fmt -check -recursive` PASS; `terraform validate` PASS (aws provider 6.74.0); `terraform test`
"18 passed, 0 failed" (mocked, plan mode; assertions not mutation-tested). `terraform plan`: NOT RUN.
Security scan: NOT RUN (no scanner installed). `terraform apply`: never run (human-only).

## 6. What the gate items rest on
| Gate item | Evidence | Strength |
|---|---|---|
| Long text is not stuffed into vector metadata | vector planning suites; dry run 2 (18,153 texts in S3-layout keys, references only in metadata); review 04 "no text in vector inputs" | local |
| Neptune graph identifiers match Spark output identifiers | converter digests MATCH; graph validation checks; review 04 | local; ids never seen by Neptune |
| COAUTHORED_WITH edges trace to supporting work evidence | SUPPORTED_BY 54,546 = CoauthorSupport 54,546; support-count check is strict equality (review 04) | local |
| DynamoDB keys support stated access patterns | `DynamoLayout`, contract suites, storage-design-reference.md | emulator only |
| Loaders are idempotent | LoaderSuite, BoundedLoadIntegrationSuite, step-hash tests (review 04 A1 fixed) | in-memory / emulator only |
| AWS integration tests bounded and separately enabled | live gate confirmed by reading (review 05, 06); 21 visible skips in check 01 | never executed against AWS |
| The reviewer approves schema and failure-handling behaviour | review-report.md | see verdicts; not a plain APPROVE on every part |

## 7. Not demonstrated
- Any behaviour of S3, DynamoDB, S3 Vectors or Neptune. No live suite has run. **No cross-store integration
  evidence against AWS exists**; an S3-only run would not supply it.
- The 18 openCypher templates on any engine. Acceptance of the CSV by the Neptune bulk loader (backslash and `;`
  values: 2 Work, 4 AFFILIATED_WITH rows at risk). Reload of existing ids by the bulk loader.
- Whether S3 answers 403 instead of 404 for a missing key under the prefix-strict ListBucket policy (LIKELY 403).
- Real embeddings (Phase 8); every vector here is synthetic. Topic data (empty in J5).
- A non-dry-run load: `dryRun = false` is refused in code.
- Results from a committed tree; scale beyond the four-window sample.
