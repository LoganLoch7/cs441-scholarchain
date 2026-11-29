# Phase 7 - Evidence index (DRAFT, outside the repository)

**Prepared by the main orchestrator session, 2026-11-29. An index only: no evidence folder was modified to make
it. "Seal" = SHA-256 of the folder's own `SHA256SUMS` file at the time of indexing (for the plan-01 folder: of its
top-level `SHA256SUMS`, which predates the apply sub-folder). Folders under `/home/logan/scholarchain-evidence/` were
written by the human's own runs; folders under `/home/logan/scholarchain-recovery/p7-2026-11-28/` by the session.
The Terraform state lives in the plan-01 folder (`state/`) and was never opened by an agent.**

## A. Human-run cloud evidence (`/home/logan/scholarchain-evidence/`)
| Folder | What | Result | Seal |
|---|---|---|---|
| `p7-storage-preflight-20261128T205202Z-Ngxioz` | read-only preflight, first run (human wrapper) | exit 1: sign-in expired; no AWS check reached | `60df2dd8cf9a202d2e2daa6c8880385b040e355072f76ac7c82c6ddd6a8bec81` |
| `p7-preflight-setup-20261128T210535Z-jb11G0` | read-only preflight after sign-in | exit 0; 27 PASS | `2902a47614ffd2c71d0f9d1292db7276c8e7e2b7b69510098afbac2492726335` |
| `p7-storage-plan01-20261128T233224Z-x9Xey0` | plan 01 (Tiers 1-3 + test roles); holds stack copy, backend and STATE; apply-01/ inside | plan 26 to add; apply 26 added | `5b93247dacfade1b70c40590a87d22d70fd96361b1f134bcc75d16b4dc806efc` |
| `p7-storage-verify01-20261128T234325Z-f8CJs8` | post-apply verification (human wrapper) | Terraform: no changes; wrapper exit 1 on bookkeeping drift entries (preserved) | `ac278c7416f11720db93fbefe59865f258053a9c85bf5b174fc14f037f751b3c` |
| `p7-storage-verify01-completion-20261128T234836Z-esmWcA` | verification completion + presence check | exit 0; six expected detections | `b62019c730471ffc074e0f815e04d048979558c115ed7bf621a091b495004d2a` |
| `p7-storage-fixtures01-20261128T235301Z-FR3Rm3` | S3LiveIT, DynamoLiveIT, VectorsLiveIT | 4/4, 5/5, 5/5 | `9b56bf7ab0296baf817e0f2323ce50fd15d5fb7fba3265a61108a475c84c1729` |
| `p7-storage-neptune-plan02-20261128T235908Z-zriJH9` | plan 02 (Tier 4), human's helper | 33 creates, 4 updates | `064b60c5cd2a5cb86f814bb8b5522bee2896b420375c9dea00ac14da69f5f0f5` |
| `p7-neptune-apply02-20261129T002922Z-v1NvWc` | apply 02 | 33 added, 4 changed, 0 destroyed | `bc2b8bc0897a5001c62864e6470a71ff65abec39e68df73a7d5e89216d956597` |
| `p7-neptune-verify02-20261129T004831Z-k4ADR4` | read-only verification of Tier 4 | exit 0; nothing unknown | `315bf23fd7f3fd65b277a7094751478ac3c16c48515551e3e9f9af54139dca84` |
| `p7-neptune-probe-20261129T005335Z-XNPkCz` | probes through the tunnel, empty cluster | exit 0 | `a2d706355e47402352579b30023f6a5ceed1e57c3501dad4e12bf5a8bdb465bb` |
| `p7-neptune-fixture-20261129T005751Z-2locnG` | NeptuneLiveIT | 6/6; loader job LOAD_COMPLETED | `361c2fa118903f27187b2235e551d242d98f49753fdb9845c6d810c9b323e0e7` |
| `p7-neptune-reset-20261129T010050Z-wv9ogm` | reset of the fixture cluster | 35 / 28 -> verified empty | `1e3a2e78ce29eb5a3d978e23b0039c8fe1bdb0bcb22ec4092c4b3e2251da975b` |
| `p7-j5-live-load-20261129T010527Z-uzJSFQ` | J5 load, first launch (4-hour session) | exit 1 before any load request (role-chaining limit) | `3b0a76604e82906b5c322d38f9b3ebd9421193883baddfeb1eb544e346f9a5d6` |
| `p7-j5-session-diagnostic-20261129T010906Z-iLQpfk` | human's session diagnostic | one-hour limit confirmed | `c41972b223901bcbb36f0fb93cd958c3ff73259bcfd366db35c53d6f1f6da811` |
| `p7-j5-live-load-20261129T012403Z-KrWpmZ` | J5 LIVE LOAD with credential broker | PASSED; 63 min; 91,858 requests; LOADED | `0d0dd4072800032924d0a2398546835be7e2f68dc4811852752493631e4e2b7e` |
| `p7-neptune-probe-20261129T023143Z-OCKUxQ` | probe after the load | 72,615 vertices; 126,375 edges | `414325db4eeecbdfef5935959a88ec401aa9065cd7aca33a42accdab39833e1a` |
| `p7-neptune-manual-stop-20261129T024320Z-AlJnh2` | manual stop of the Neptune cluster and the access host (step 08) | exit 0: both stop requests accepted 02:43:55Z / 02:44:00Z; host `stopped` from 02:44:38Z; cluster `stopped` at 02:49:43Z: SHUTDOWN CONFIRMED for both | `0c1a7640afbd0dbc298b3eeaa450150adf57f4ed356b5a2256da9bdd44f04999` |
| `p7-j5-verify-20261129T023211Z-3SATAa` | independent read-back of the load | exit 0; all compared values match | `8c46f0d261d3e24830c608da151848a8dcaae8ad5ba480791915a5215d8f8b61` |

## B. Session evidence (`/home/logan/scholarchain-recovery/p7-2026-11-28/`)
| Path | What |
|---|---|
| `backups/ckpt-08-frozen-candidate` + `.sha256` | the frozen candidate that was checked and used for every live run; checksum-manifest sha256 `464261d1a0ddd2b9c36b94a54f6aef9b96bde821a55b0b2e7864773dc366e976` |
| `backups/ckpt-01 … ckpt-07` | earlier checkpoints (ckpt-07 = candidate of full check 01) |
| `evidence/full-check-02/` | `sbt check` PASSED on ckpt-08 (log sha256 `fe6070c6…cf0f`) |
| `evidence/full-check-01/` | `sbt check` PASSED on ckpt-07 |
| `evidence/premature-full-check-20261128T1123Z/`, `evidence/premature-full-check-2-infra/` | the two premature checks (count for nothing) |
| `evidence/j5-load-exchange/run-dd213dd4-…/` | the J5 load-exchange artifact (manifest sha256 `1678557f…f699`): input of every dry run and of the live load |
| `evidence/j5-dry-run-load/run-361242c5-…`, `run-75cee361-…`, `run-6967e44c-…` | local dry runs 1-3 (3 = final code; reference figures for the read-back) |
| `evidence/round2-focused/`, `evidence/round3-focused/` | focused test and Terraform test logs of the completion round |
| `evidence/broker-offline-tests/` | offline tests of the credential broker |
| `evidence/aws-docs-facts-20261128*.md`, `evidence/pricing-20261128/` | documentation fact sheets (three; the fourth is in prose in `gate-drafts/plan-02-neptune-review.md` after hook block HB-15) and public price files |
| `reports/00-running-log.md` | contemporaneous log of the whole phase |
| `reports/10…15-*.md`, `reports/16-review-07-closure.md` | code-reviewer verdicts 01-06 and the closure reviews 07 / 07b / 07c |
| `cloud-packet/plan-01/`, `fixtures-01/`, `neptune-01/` | the operator scripts the human ran (each reviewed; hashes in the running log and in the human's command lines) |
| `gate-drafts/` | the drafts listed in `00-README.md` |

## C. Not evidence of this phase
The Phase 6 records, frozen candidates and the J5 archive
(`/home/logan/scholarchain-evidence/p6-emr-job5-archive-20261128T074131Z/`) were read only and are unchanged; the
export manifest hashed `059f0c55…9350` in every runner that used it.
