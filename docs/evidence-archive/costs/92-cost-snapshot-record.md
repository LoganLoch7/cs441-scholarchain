# 92 Post-teardown cost snapshot (human-run, 2026-11-25)

**Status:** RECORD (orchestrator, 2026-11-25), from the human's pasted terminal output and a read-only check of the evidence.

## How it was run
- The human ran Codex's reviewed script `cost-snapshot.sh`.
  - Its sha256 `195c43c5328298799287822cabb41a4f0057b18f70ea03b17d77d136013a40d3` was verified by `sha256sum -c --strict` before the run.
- Login: `aws login --profile scholarchain`, then account check `<ACCOUNT_ID>` via profile scholarchain-tf. The caller account was not printed beyond that check.
- **Evidence:** `<HOME>/scholarchain-evidence/p6-cost-snapshot-postteardown-20261125T225907Z`.
  - SHA256SUMS: `0f1139add7a52b5b60703c7c3af7daad4d9a2c455a7c1841d77329cd48985e03`.
  - Orchestrator re-verified: all 3 files OK. The directory is read-only (dr-x------, files -r--------).

## Figures (Cost Explorer, UnblendedCost; every day flagged estimated=true; this is not a settled bill)
- **November by record type:**
  - Usage USD 20.0422061071;
  - Credit USD −20.0422062865;
  - net ≈ 0.
- **November by service:** net of credits, every service is ≈ 0. The by-service view nets credits, so it does not show usage.

| Day (UTC) | Usage (USD, pre-credit) |
|---|---|
| 2026-11-20 | 0.0000350 |
| 2026-11-21 | 0.000108 |
| 2026-11-22 | 0.5547 (J2 day) |
| 2026-11-23 | 2.9908 |
| 2026-11-24 | 16.0428 (runtime stack and teardown day) |
| 2026-11-25 | 0.4537 (partial day; retained resources) |

## Budget reading (corrected per the human, 2026-11-25)
- **Recorded figure:** November AWS usage **USD 20.0422061071 before credits**. It is estimated (Cost Explorer, every day flagged estimated=true) and lags by about 24 h.
- **The cap is not AWS alone.** The human accounting decision (p6-plan/81-day-2026-11-22.md:320, ~04:35Z) defines the USD 25 cap as **cumulative pre-credit AWS + Anthropic + Voyage**, with the domain disclosed separately and combined.
- **So 25 − 20.0422061071 = USD 4.9577938929 is NOT a confirmed remaining project allowance.** It is an upper bound on AWS-only headroom against an AWS-only reading. The headroom assessment must also subtract:
  - Anthropic and Voyage API charges (not in this snapshot);
  - AWS costs not yet posted: the lag, the retained resources accruing daily (2026-11-25 shows 0.4537 so far, partial), and anything after the snapshot;
  - any earlier-month project usage (October and before are not in this snapshot).
- **Status:** remaining allowance UNKNOWN until those are assembled. This is a human accounting task; the orchestrator has none of the API billing figures.
- **Implication for job 3 (RUNBOOK-job3):** (OUTCOME 2026-11-27: J3 cost USD 0.8737 compute pre-credit at list price, the 60-minute worst case, under the one-run exception in 94)
  - Its compute estimate is illustrative: about USD 0.05-0.20 expected, about USD 0.87 at the 60-minute timeout, at J2-era list rates for the runner's fixed 12 vCPU shape. S3 adds cents.
  - It is **not** a guaranteed ceiling: AWS enforces the job timeout and the capacity limits, not a dollar amount.
- This snapshot is **not launch authorization**.

## STATUS UPDATE 2026-11-27 (closeout; supersedes stale pending steps above, which are kept as history)
- The cumulative total must add J3's USD 0.8737 plus its S3 costs. The remaining allowance is still UNKNOWN.
- Descriptors and assembly at the final code: final-local-01, human-run 2026-11-25. Step A: 4 descriptors, no .crc; export unchanged. Step B: jar e09bbad5…95cb, 8,316,176 B, assembly check PASS. SHA256SUMS abfc91b0…84ac (93).
- Staged inputs (315dbe6b…), packet cb18028b…, and preflight p6-emr-job3-preflight-20261126T004903Z (SUMMARY READY) (93, 94).
- J3: job run <RESOURCE_ID:4>, **CANCELLED at the 60-minute execution timeout**.
  - 3601 s, attempt 1. Billed 11.993 vCPU-h / 41.977 GB-h, USD 0.8737 pre-credit.
  - Covered by the one-run budget exception (94). The application was STOPPED at 07:20:58Z (95).
- Post-check (human-run): 11 pass, 0 fail. Evidence p6-emr-job3-20261126T060828Z-post-20261127T044601Z, SHA256SUMS 9aa173c0….
  - Record 95 corrects the earlier command: its optional arguments are unit prices, not usage quantities.
- Archive p6-emr-job3-archive-20261126: SHA256SUMS f50cc6cb…, 52 log objects, outputs partial (3 manifest files only). Text log copies: 23888821… (96).
- Diagnosis: probable, **inferred and unconfirmed** driver-side query-plan growth / optimization overhead in the label-propagation loop after iteration 10 (96, 97).
- Intervention: the human approved option 1 (`--checkpoint-interval 1`, configuration only) on 2026-11-27 as the next validation approach (98, 99). ~~The local L1 command is prepared and under review, and has **not been run**.~~ CORRECTION 2026-11-27 (orchestrator, 103): the L1 command was reviewed (code-reviewer APPROVE, round 3; `W/bin/p6-ci1-local-run.sh` 285aa217…, `W/bin/p6-ci1-analyze.py` 63fda690…) and the human reported launching it on 2026-11-27. Its result is pending. It can show result equivalence only, not that the EMR timeout is resolved.
- Standing facts:
  - J2 stays historical (M17R).
  - J3 stays a timeout, and the candidate is **not cloud-validated**.
  - The run limit is exhausted (3 of 3). No further cloud run and no run-limit change is authorized.
  - Current decision packet: 100. Adoption identity procedure: 101. Phase 7 handoff: 102.
  - CORRECTION 2026-11-27 (orchestrator, 103): when this update was written, records 100-102 did not exist; the agent's writes of them were refused by the write-scope hook. The orchestrator wrote 100-102 afterwards, on 2026-11-27.
