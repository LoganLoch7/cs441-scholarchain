# Phase 6 - Repair 01 (corrective implementation after the fresh review of M17R)

Assembled by the main orchestrator session for the human architect's review. Evidence directory: `D` = `/home/logan/scholarchain-recovery/p6-2026-11-11-wiEM73lD/work/accept/phase06-drafts-20261124-fresh`.

## Why
- The fresh review session of 2026-11-24 found that the provisional checkpoint M17R (`59df25f0…`) did not meet the full work order:
  - gaps in jobs 4, 9, 10 and 11;
  - provenance defects;
  - documentation and report gaps;
  - missing infrastructure cost-control tests (`D/10`-`D/13`, `D/40`).
- The human authorized repair-01 as corrective implementation scope only, not as acceptance. The verbatim text is in prompt.md section 3 (`D/41`).

## How
- **Isolation:** the work was done in an isolated clone of M17R under `/tmp`, never in the accepted repository. Each owner wrote only its own paths, routed through the orchestrator.
- **Job 11:** storage-engineer was consulted before the contracts were implemented (`D/50`).
- **Scope included, and disclosed:**
  - corrections to earlier phases' modules (hadoop, entity-resolution, datasets);
  - early-adopted infrastructure support for the bounded EMR validation: Terraform for EMR Serverless, S3 and IAM, the run and archive scripts, and cost-control harnesses.
  - This does not accept any later phase.
- **Result:** frozen as "interim-09 = final".
  - 75 paths over M17R (48 modified, 27 new).
  - Manifest digest 44f2c381….
  - Tree identity 79b55ea7deb384e0c7ea23547dafba9dc03c99fffe2089775054bed98c738e93.
  - Jar e09bbad52b898be8b154178a2f041c35aea5aad7f132d7d374a3ebbcfe8295cb.
  - Durable copy: `D/repair01-backups/final`.

## Validation of repair-01
- **`sbt check`:**
  - check 01 failed, on a tree before a test-only fix;
  - check 02 timed out at 7,200 s;
  - **check 03 PASSED:** rc=0, 6,264 s, 2,395 tests, 0 failed (`D/72`, `D/75`, `D/77`).
- **Cumulative review:** APPROVE WITH MINORS, 0 blocking (`D/78`).
- **Local integration:** one-window and four-window runs. The tables equal M17R's or the independent oracle where applicable (`D/69`, `D/81`, `D/87`).
- **Bounded Phase 4/5 comparisons** on identical verified inputs, with discrepancies explained (`D/66`, `D/69`).
- **Infrastructure harnesses:** credential-free, run by the human (`D/64`).

## EMR attempts with the repair-01 jar (each human-authorized; none succeeded), and the local interval-1 check between them
| Run | Outcome | Record |
|---|---|---|
| J3 (EMR, checkpoint interval 4) | CANCELLED at the 60-minute timeout. USD 0.8737 compute before credits. Diagnosis: probable driver-side plan growth in the label-propagation loop, **inferred and unconfirmed** | `D/94`-`D/99` |
| CI1 (**local, not EMR**; interval 1) | PASS: logically EQUAL to the reference. This shows equivalence only | `D/104` |
| J4 (interval 1) | START_FAILED: EMR rejected an unsupported Spark override after the inputs were uploaded. No job ran | `D/105`, `D/106` |
| J4b (interval 1, corrected packet) | **FAILED** after 316 s: an observed analysis error, `Conflicting attributes: "communityId"`, at `Summaries.scala:153`. It reached summary construction and passed the earlier stall point. It did not complete export | `D/109` |

## Outcome
- **Repair-01 is superseded.** Its code is observed to fail on EMR at job 10, so it was not adopted. Its evidence is kept as history.
- Repair-02 (repair-02.md) carries all of repair-01 plus two narrow fixes.

## Process deviations during repair-01 (recorded, not retroactively approved)
Hook blocks, agent deviations and an ownership violation by a `fork` agent are recorded in `D/60`, `D/62`, `D/63`, `D/67`, `D/68`, `D/69`, `D/73`, `D/74`, `D/86`, `D/103` and `D/106`.
