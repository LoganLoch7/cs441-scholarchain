# 94: Final operational handoff, runtime shutdown (2026-11-24, ~19:20 CST)

This file closes the operational session. It accepts no phase, ratifies nothing and backdates nothing. Every acceptance decision stays with the human, in fresh sessions. It supplements 87-handoff-fresh-phase6-session-r2.md; where the two differ, this file is newer.

W = <HOME>/scholarchain-recovery/p6-2026-11-11-wiEM73lD/work · E = <HOME>/scholarchain-evidence · R = <HOME>/projects/cs441-scholarchain

## 1. Fixed facts
- **R** is at `4a9bcc3` (Phase 5 accepted) with a clean tree; nothing after Phase 5 is ratified. No commit or push was made in this session.
- **Deadline:** officially extended to **2026-11-30 20:00 CST**. The 2026-11-25 23:00 CST deadline is historical. Requirements:
  - final commit pushed before the deadline;
  - repository link submitted through the Teams assignment;
  - a fresh-directory clone, build and reproduction check.
- **Standing rulings:**
  - budget USD 25 cumulative, pre-credit (the extension authorizes no new cloud spending);
  - c8 NO-GO and NOT RUN;
  - live-query counter **4/10** on E/p6-runtime-live-queries/ledger.jsonl (never reset).
- **Phase 6 review candidate** (human decision 2026-11-24): M17R `59df25f0dbfda9a2bbf806f2542237c5f3c5fd93` (W/cand/m17r-ckpt). Deployed image: M26, digest `sha256:f8d05fdd9fc59c374b7f87095d1b45d62511e83c0120431efaf60876ec2341f6`.

## 2. Shutdown (teardown r3d; all human-run, each plan independently reviewed before apply)
- **Scheduled start 17:00 CST; actual start ~17:50 CST.**
- **Plan 1** stopped at the count check: change=15, the extra update being `aws_iam_role_policy.execution`, whose policy JSON was deferred.
  - Fixed by **r3d**: SHA256SUMS-r3d `56f5b8a7…`, teardown-r3d.sh `56ceb58b…`, lib `4c2f1d74…`; r3c untouched. r3d requires exact permission equivalence for that one named update; code-review APPROVE WITH MINORS.
  - The saved plan was reused through `resume-plan1`, and the blocks are in p6-plan/91.
- **Step 1** applied 18:24: 4 added, 14 changed, 4 destroyed. The execution policy proved a no-op, so no IAM write occurred. Services went to 0, the API has been down since then, and deletion protection came off. verify 1 OK at 18:26.
- **Step 2** applied 18:50: 22 destroyed (Neptune instance and cluster, ALB, listener, rules and target groups, ECS services, cluster and task definitions, 3 inline policies, Cloud Map). verify 2 OK at 18:52.
  - **No hourly compute has billed since 18:50 CST.**
- **Step 3** (optional, run) applied 19:04: 6 changed, which re-enabled deletion protection on the 6 kept tables. verify 3 OK at 19:06. Codex independently confirmed all 6 are ACTIVE with protection on.
- Gate markers 01–11 exist in gates-r3 (there is no 04, by design).
- **Never run an untargeted terraform plan or apply on the runtime stack:** it would re-create the 22 destroyed resources.

## 3. Evidence (sealed; `sha256sum -c --strict` OK, orchestrator 19:15 CST)
| Directory under E | SHA256SUMS digest |
|---|---|
| p6-runtime-teardown-preflight-20261124T234851Z (baseline) | 18c250559785d5a863ffe8d0c770b93d3f11f07680259136b0495073601e7225 |
| p6-runtime-teardown-verify1-20261125T002444Z | be318f1ab8382d1b642f4989686bd69eac381b19d238b0550034b3797b24cdb7 |
| p6-runtime-teardown-verify2-20261125T005036Z | 9b90ed84ba5af7c81dc5f57f201292464b296b6c6db761afea44e803ab845fde |
| p6-runtime-teardown-verify3-20261125T010442Z | 3d47416685295083c5f8a3c6e4d33d898f9cc954367a0d1bd8753845a89d6a96 (Codex matched) |
| p6-runtime-health-alarms-20261124T212816Z (pre-teardown health; no alarms configured) | 8fb4652de80bd5b62cbf4f3a9ac43de0d6788ed82c6c506fbedac6a6b63c0a89 |

Plan records, kept private and never bundled because the plan files contain the operator's /32:
- gates-r3/plan1.sha256 `ff5a1bb3…` (tfplan `1a9bd1b7…`)
- plan2.sha256 `376f7416…` (tfplan `00a029c4…`)
- plan3.sha256 `567cb222…` (tfplan `85eb3973…`)

## 4. Retained resources and protection
The full list is in **p6-plan/92-retained-resource-inventory.md** (sha256 f35676b6005bbbf2040bea485a8e725c6e486db2e8a3a22d977e648625b1cd27). It covers the defined retained set and is **not a complete AWS account inventory**.
- **Kept and verified:**
  - S3 runtime bucket: 16,300 objects, about 338 MB, unchanged.
  - S3 Vectors: 5 indexes.
  - DynamoDB ×6: ACTIVE, PITR on, **deletion protection on**.
  - ECR: 6 images.
  - 4 secrets.
  - 4 log groups (30 days).
  - Neptune final snapshot `scholarchain-p6-runtime-final` (1 GiB, unmanaged, tagged ManagedBy=terraform).
- **Kept but not asserted live:** IAM roles ×5, the execution and query-api inline policies, security groups, the Neptune subnet group, and the ACM certificate (now unused).
- **Outside the defined set:**
  - network and emr-ec2 stacks, with the emr-ec2 KMS CMK at about USD 1/month (ASSUMED);
  - gateway VPC endpoints (free);
  - the EMR Serverless root stack (not inventoried).

## 5. DNS cleanup (human, 2026-11-24 evening)
- The Namecheap CNAME with Host `api` is **deleted**.
- The ACM validation CNAME is **retained**.
- Codex checked both DNS responses. The orchestrator did not query DNS.

## 6. Unfinished work (honest status; none of it blocks the initial isolated Phase 6 review)
1. **Bundle r6c:** not authored.
   - An infra-engineer run was started at about 19:10 and stopped by the orchestrator at about 19:16 on the human's close request. It wrote no files (checked).
   - r6b (`a544953d…`) is preserved as reviewed. It has no teardown evidence and is **not** the complete post-teardown bundle.
   - r6c still needs:
     - authoring: r6b plus the four teardown directories, 92, 94 and the cost snapshot; IPv4 redaction of the inventory JSON; plans-r3, gates-r3 and var-files never included;
     - code-review;
     - an orchestrator e2e run outside W;
     - the human creating the private deny-list;
     - the human real run;
     - inspection of BUNDLE.txt and REDACTION.tsv.
   - The r3d and r6b deferred minors are still open.
2. **Cost:**
   - The post-teardown Cost Explorer command is ready in **p6-plan/93** (`73c34164…`; 3 calls, about USD 0.03). It is **NOT run**.
   - Cost Explorer lags by about 24 h, so run it after 2026-11-26 for a settled figure, and check the Billing page.
   - The final cost (pre-credit vs net) against USD 25 is **unknown until then**. The extra runtime from the late start, roughly 1h50m beyond 17:00 at about USD 0.6–0.7/h, was not separately measured.
3. **Documents** (W/delivery/submission/r8-staging): placeholders remain for final costs, the shutdown evidence (now available: sections 2–5 above) and the recording link. These are documentation-engineer edits with review. The teardown-plan-r3.md §10.3 and r3d usage text still name r3, a deferred doc minor.
4. **Video:** the recording link is the human's. The A1 attestation "demo RECORDED" was typed by the human; the link is not yet in the documents.
5. **Not done, and must not be described as done:**
   - the complete smoke gate (scripts/smoke-test.sh never run and not to be run unchanged; no auth-refusal, idempotency-replay or 400/404 check, see p6-plan/89);
   - CloudWatch alarms (none configured; Phase 14 unmet);
   - c8 (NOT RUN);
   - any phase acceptance after Phase 5.
6. **Open human rulings:**
   - **B205:** infra-engineer re-made hook-blocked edits with the Edit tool, a possible deviation from rule 9 (hooks are law). It is flagged and not ratified.
   - **B201:** a guard false-positive candidate.
7. **Delete-after-grading** (human; separate, reviewed, targeted actions; never automatic): list in p6-plan/92.

## 7. Exact next actions
1. **Fresh session, initial isolated Phase 6 review:** start from 87-r2 §1 and this file. Review M17R `59df25f` against the Phase 6 matrix. Accept nothing without the human.
2. **When convenient (no cloud spend beyond the 3 Cost Explorer calls):** run p6-plan/93 after 2026-11-26 and send the CS path and SUMS hash.
3. **Separate session or later:**
   - author and review r6c, which consumes 92, 94 and the cost directory;
   - the human real assembly;
   - fill the r8 placeholders through documentation-engineer and review;
   - add the recording link.
4. **Before 2026-11-30 20:00 CST:**
   - the human commits and pushes the final reviewed state;
   - submits the repository link via Teams;
   - performs a fresh-directory clone, `sbt check` and reproduction check, and records the result.

## 8. Session state at close
- No background agents running: the last one (r6c) was stopped, and every review agent has completed.
- No shell jobs were started by this session; no terraform, aws or sbt process was started by the orchestrator.
- **Observed at close (`ps`, 19:20 CST):** three `terraform-provider-aws_v6.73.0_x5` plugin processes (PIDs 2057206, 2174549, 2175208), each running for about 3 days, so they predate this evening's teardown. They are likely orphaned provider plugins from earlier plan or apply runs. No terraform CLI or aws command is running, and the orchestrator did not start or stop them. The human may inspect them and end them (`kill <pid>`) after confirming no terraform command is active.
- R is clean at 4a9bcc3.
- Logs: p6-plan/81 (day log), p6-plan/05 (hook log, last entry B205), 91 (r3d blocks), 92, 93, this file.
