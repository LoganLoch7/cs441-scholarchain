# Phase 7 - Bounded cloud test packet (DRAFT, outside the repository)

**Status: PROPOSAL by the main orchestrator session, 2026-11-28, for the human architect. It authorizes nothing.
Approvals are separate: (0) read-only preflight, (1) resource creation, (2) paid tests, (3) cleanup. No agent has
made any AWS call, plan or apply. Everything executed so far was run by the human in their own terminal under their
own decisions; see "Progress" below.**

## Progress (as of 2026-11-28 evening; all steps human-run, evidence under `/home/logan/scholarchain-evidence/`)
| Step | Result | Evidence folder |
|---|---|---|
| Preflight (read-only) | exit 0, 27 PASS, 0 FAIL; caller is a non-chained IAM user; nothing pre-existing | `p7-preflight-setup-20261128T210535Z-jb11G0` |
| Plan 01 (Tiers 1-3 + test roles; plan only) | exit 0; "Plan: 26 to add, 0 to change, 0 to destroy"; scope guard OK | `p7-storage-plan01-20261128T233224Z-x9Xey0` |
| **Apply 01** (the saved plan 01, once) | **exit 0; "Apply complete! Resources: 26 added, 0 changed, 0 destroyed"** (23:36:46-23:37:51 UTC) | same folder, `apply-01/` |
| Verify 01 (plan against the new state) | Terraform: "No changes. Your infrastructure matches the configuration" (plan exit 0, state unchanged); the human's wrapper exited 1 because the plan JSON lists `resource_drift` entries - see below | `p7-storage-verify01-20261128T234325Z-f8CJs8` |
| Verify 01 completion (human's reviewed continuation; no plan, no apply) | exit 0: saved no-change plan accepted by the human after two independent checks of the pinned JSON; preflight rerun showed the six expected "ALREADY EXISTS" detections (bucket, six tables, vector bucket, two roles, three policies, tag sweep) and no unrelated failure | `p7-storage-verify01-completion-20261128T234836Z-esmWcA` |
| **Fixtures 01 (stage A1-A3)**, one run approved and executed by the human at runner hash `e7491086…82a1`, as the test-loader role | **exit 0. S3LiveIT 4/4 (17 requests, 6 objects); DynamoLiveIT 5/5 (27 requests, 5 items); VectorsLiveIT 5/5 (8 requests, 10 `SYNTHETIC-TEST-ONLY` vectors); 0 failed, 0 errors, 0 skipped.** First adapter requests to AWS. Observed: S3 answered **404** for a missing key under the prefix-strict policy, so the 403 exact-key probe was not exercised live. Nothing deleted; fixture data remains (inventory in the evidence). Single-store evidence only | `p7-storage-fixtures01-20261128T235301Z-FR3Rm3` |
| Tier 4 (Neptune), access path, stage A4, stage B (J5), cleanup | not planned, not approved | - |

**Resources that now exist (Tiers 1-3 + test roles; none bills hourly):** bucket
`scholarchain-p7-storage-test-179571681911-us-east-2` with versioning, AES256, public-access block, TLS-only policy
and lifecycle; six on-demand DynamoDB tables (deletion protection on); vector bucket
`scholarchain-p7-storage-test-vectors` with five 8-dimensional cosine indexes; policies `…-loader`,
`…-runtime-read`, `…-runtime-state-write` (unattached); roles `…-test-loader` and `…-test-runtime-read` (1 h
sessions, trusted only by `user/logan-scholar-admin`). The Terraform state lives only in the plan-01 evidence
folder and is needed for teardown.

**Verify 01 reading (orchestrator; from the plan JSON's change lists, state file not opened):** zero resource
changes are proposed. The 12 `resource_drift` entries are refresh bookkeeping of a first apply: `tags` null -> {}
on all 12; `attachment_count` 0 -> 1 on the two attached policies; `managed_policy_arns` on the two roles; and the
bucket's computed `lifecycle_rule` / `policy` / `versioning` attributes, which mirror the separate lifecycle,
policy and versioning resources created after the bucket. Nothing indicates a change made outside Terraform.
The human accepted this as a pass in substance (message of 2026-11-28: "The wrapper's blanket drift rejection was
too strict"), keeping the original failed wrapper result on record. The preflight's "exists" checks have now been
observed to detect resources, which the post-teardown verification relies on.

Sources: Terraform stack `infra/terraform/stacks/storage` (offline: fmt rc 0, validate Success, mocked
`terraform test` 59 passed / 0 failed; real-provider plan and apply only for Tiers 1-3 + test roles, by the human);
`modules/storage/LIVE-INTEGRATION.md` and
`README.md`; rates `../evidence/pricing-20261128/rates.md`; documentation facts `../evidence/aws-docs-facts-20261128*.md`
(three sheets); code-reviewer reports `../reports/16-review-07-closure.md`.

**Budget statement.** This packet states no current spend and no remaining allowance; neither is known to this
session, and no earlier figure is repeated here as current. The human reads month-to-date cost in their own console
before approval 1 and sets the ceiling.

---
## 0. Read-only preflight (FIRST; approval 0)

**Command (human's own terminal, human's own credentials; no agent runs it):**
```
cd /home/logan/projects/cs441-scholarchain
sha256sum infra/terraform/stacks/storage/preflight/preflight-readonly.sh
#   must print: e7638cfc0575ebe0c54b434e143b3e44240cfb33d1d8df96ecdba12da93ee426
bash infra/terraform/stacks/storage/preflight/preflight-readonly.sh <ACCOUNT_ID> us-east-2 --no-ssm
#   drop --no-ssm if the ssm_port_forward access mode is planned; add --az=us-east-2a to name its zone
```
Do not run it if the hash differs. The file is uncommitted in the working tree; a copy with the same hash is in
`../backups/ckpt-08-frozen-candidate/infra-storage-preflight/`.

**Review status.** code-reviewer read the script line by line at hash `c7fce837…446a`: "SAFE TO PRESENT AS
READ-ONLY ... No line can create, modify, tag or delete an AWS resource", and asked for hardenings D1-D3, which were
then applied (new hash above). The reviewer re-read the whole final file (404 lines) and confirmed: D1-D3 correctly
closed, "still exactly the same 23 AWS operations", no new write, redirect, `eval` or unquoted input; verdict at the
final hash **"SAFE TO PRESENT AS READ-ONLY"**. The reviewer cannot compute hashes: the hash was computed by the
orchestrator and is identical in the tree and in the ckpt-08 backup. The script has never been executed by anyone;
every command in it is unverified until the first run (for example, that `CHECKPOINT_DISABLE=1` suppresses
Terraform's update call is the reviewer's knowledge, not an observation).

**Exact authorization scope (what approval 0 covers and nothing more):** one run of the script as written, which can
make only these AWS operations:
| Service | Operation(s) | IAM action |
|---|---|---|
| STS | get-caller-identity | none needed |
| EC2 | describe-availability-zones, describe-vpcs, describe-vpc-endpoints, describe-instances, describe-instance-type-offerings | `ec2:Describe…` (same names) |
| S3 | head-bucket on `scholarchain-p7-storage-test-<account>-us-east-2` | `s3:ListBucket` on that one bucket ARN |
| DynamoDB | list-tables | `dynamodb:ListTables` |
| S3 Vectors | list-vector-buckets | `s3vectors:ListVectorBuckets` |
| Neptune (management) | describe-db-clusters, -instances, -subnet-groups, -cluster-snapshots, -engine-versions, describe-orderable-db-instance-options | `rds:Describe…` |
| IAM | list-roles, list-policies --scope Local, list-instance-profiles | `iam:List…` |
| EventBridge Scheduler | list-schedules | `scheduler:ListSchedules` |
| Budgets | describe-budgets | `budgets:ViewBudget` |
| Tagging | get-resources | `tag:GetResources` |
| SSM | get-parameter (one AWS public image parameter) | `ssm:GetParameter` |
| Price List (ONLY with `--with-pricing`; not in the command above) | get-products x2 | `pricing:GetProducts` |
- It creates, modifies, tags and deletes nothing; writes no file; prints the caller's account id and ARN (the ARN may
  contain a session name) and up to 300 characters of any AWS error message; prints no credential.
- Cost: two ordinary storage-service requests (one S3 HeadBucket; one S3 Vectors list, USD 0.055 per 1,000 by the
  us-east-2 price file), i.e. a fraction of a cent. No Cost Explorer call. `--with-pricing` is excluded from this
  approval because its cost status is not documented.
- A minimal read-only IAM policy for it is in the stack README ("Read-only preflight"). Several action names there
  are from the author's memory (marked in the README); a missing permission shows as FAIL, never as PASS.
- Local side effects outside the script: the AWS CLI may refresh its own sign-in cache.
- What it tells us: right account and region; whether the caller is an assumed role (matters for section 4);
  nothing with the stack's names or tags already exists; Neptune engine versions and instance classes orderable;
  tool versions. Output is returned to the orchestrator as pasted text or a saved log, at the human's choice.

### Preflight result (run by the human, 2026-11-28; no agent ran it)
- Run 1 (20261128T205202Z): exit 1. The sign-in session had expired, so no AWS check was reached; the Session
  Manager plugin was missing.
- Run 2 (20261128T210535Z, through the human's own hash-checked setup script, which installed the signed plugin
  1.2.896.0 and refreshed the sign-in): script hash OK, **exit 0, 27 PASS, 0 FAIL, "all checks passed"**. Human's
  evidence: `/home/logan/scholarchain-evidence/p7-preflight-setup-20261128T210535Z-jb11G0/` (`preflight.log` sha256
  `94da2f6c…d5a8`).
- What it established: caller account equals the expected account; **the caller is an IAM user, not a chained
  role** (so a test-role session may be raised above one hour, up to the 4 h variable limit); us-east-2 and zone
  us-east-2a available; nothing with the stack's names or tags exists (bucket, tables, vector buckets, Neptune
  cluster / instance / subnet group / snapshots, VPC, endpoints, instances, IAM roles / policies / profiles,
  schedules, budgets, tag sweep); Neptune engine versions up to 1.5.0.1 are offered and both `db.t3.medium` and
  `db.t4g.medium` are orderable for 1.4.6.0 and later; `t4g.nano` is offered in us-east-2a; the AL2023 arm64 image
  parameter resolves.
- What it did not establish: any adapter or service behaviour; whether the image's agent works; the two missing
  rates (pricing was not requested). A "none found" line shows that the query returned nothing, which is what a
  correct query returns on an empty account; the same checks are only proven to detect resources once some exist
  (the post-teardown rerun in section 6 relies on them, so the human should also see them FAIL-as-exists once,
  after creation).
- This is read-only account state. It is **not** adapter, load or cross-store evidence.

---
## 1. Two separate things to prove
| | A. Adapter-fixture validation | B. End-to-end J5 load |
|---|---|---|
| Purpose | each adapter speaks the real service protocol; settles the unverified service behaviours | the loader's live path loads one whole verified artifact into S3 + DynamoDB + Neptune, bulk load included |
| Data | a handful of labelled SYNTHETIC fixtures per store | the J5 export: a four-window REAL_SAMPLE **scratch candidate** (not production data) |
| Suites | `S3LiveIT`, `DynamoLiveIT`, `VectorsLiveIT`, `NeptuneLiveIT` | `J5LiveLoadIT` (or `RunLoad --live`) |
| Cross-store evidence? | **No.** Four single-store results are not an end-to-end load | Yes for S3 + DynamoDB + Neptune. **S3 Vectors receives nothing** (no embeddings; stage `NOT_EMBEDDED_PHASE_8`) |
An S3-only run is evidence for S3 only.

## 2. Resource creation (approval 1) - `infra/terraform/stacks/storage`, environment `p7-storage-test`, us-east-2
Every tier is default OFF. `terraform plan` and `apply` are human-only; each apply is preceded by a plan the human
reads. Tiers 1-3 and the test roles (step 1a below) were planned and applied by the human on 2026-11-28; Tier 4
and the access path (step 1b) have never been planned against the real provider.
| Tier | Resources | Billing |
|---|---|---|
| 1 | one S3 bucket (versioned) + loader and runtime-read IAM policies | requests + GB-month |
| 2 | six DynamoDB on-demand tables (one GSI), deletion protection ON | request units |
| 3 | one S3 Vectors bucket, five indexes | PUT bytes, requests, GB-month; no hourly item |
| 4 | Neptune cluster (deletion protection ON) + ONE instance (`db.t3.medium` authored; `db.t4g.medium` allowed and cheaper), VPC, 2 subnets, S3 gateway endpoint, bulk-loader role, **deadline-stop schedules + their role** | **hourly instance** + storage + I/O |
| access `public_endpoint` | internet gateway, route, ingress TCP 8182 from one or two `/32`; needs engine >= 1.4.6.0 (documented; enforced by a variable check) | public IPv4-hour |
| access `ssm_port_forward` | `t4g.nano` host (no key pair, no public IP, no inbound rule), gp3 volume, three interface endpoints | **hourly** |
| test roles | `…-test-loader`, `…-test-runtime-read`; one human-named principal; session length variable 3600-14400 s | free |
| budget (optional) | one account-wide monthly cost budget with e-mail notifications | free (documented) |
No NAT gateway in any mode. Variables the human supplies at apply time (not recorded here): account id, trusted
principal ARN, client `/32`, deadline, budget limit and address.

Proposed order: 1a = Tier 1 + Tier 2 + Tier 3 + test roles (+ budget) - no hourly item; run stage A1-A3; then
1b = Tier 4 + access path (hourly billing starts) immediately before stage A4.

### Neptune client access path (choose before the Tier 4 apply)
| | `public_endpoint` | `ssm_port_forward` |
|---|---|---|
| Exposure | endpoint reachable from the listed `/32` only; IAM auth required (documented) | cluster stays private |
| Client setup | none | Session Manager port-forward in a second terminal + one hosts-file line (on WSL check `generateHosts`); AWS CLI v2 + plugin |
| Extra hourly cost | USD 0.005/h (public IPv4, if charged) | 3 endpoints x USD 0.01/h + host and volume (rates not found for us-east-2) |
| Risk | breaks if the human's public IP changes | session idle timeout default 20 min (documented); AL2023 agent "likely" preinstalled |
Orchestrator's lean (not a decision): `public_endpoint` for a multi-hour load - fewer moving parts and cheaper;
infra-engineer recommends `ssm_port_forward` for keeping the endpoint off the internet.

## 3. Runtime and failure controls (what is enforced, and by what)
| Control | Enforced by | Limits |
|---|---|---|
| Live path off by default | code: `RunLoad --live` needs the mode flag, an enablement environment variable, a configuration with all target sections, a human-written authorization file (exchange SHA-256, environment, region, graph bucket, Neptune endpoint, ledger table, `notAfter`), explicit `--tree-state`, and refuses synthetic vectors | tested with emulators only |
| Request and time bounds | code: live gate REQUIRES explicit `--max-duration-ms` and `--max-requests`; suites: per-suite request caps and 5-minute deadlines; `J5LiveLoadIT`: 400,000 requests, 4 h, 360 polls. Bounds refuse; they never truncate | duration is checked between requests, not inside one |
| Neptune host | code: only a bare `*.neptune.amazonaws.com` name; `confirmEndpoint` must equal the configured endpoint | - |
| One bulk load per graph | code: submission journal keyed by graph content + cluster; a job in doubt or failed needs an explicit human resume decision; cluster must show no `GraphRun` pointer | "no pointer" is not proof of an empty cluster: `NeptuneLiveIT` must pass first on a scratch cluster and the human names the cluster |
| Credential expiry | code: expiry fails closed (`ACCESS_DENIED`, exit 1), nothing claims success; resume redoes the interrupted step safely and never double-submits (tested at every request of a fixture load) | with expired credentials the ledger FAILED entry and the report cannot be written; expired-token answers are modelled, not observed |
| Hourly cost stops by itself | Terraform: REQUIRED `neptune_stop_deadline_utc`; one-time schedules stop the cluster (and the SSM host) at the deadline | **UNVERIFIED backstop**: the scheduler service identifier and parameter spelling are not documented on the pages read, and a failed stop is silent. After the Tier 4 apply the human reads the schedule back; ideally fire it once with a short first deadline. A stopped cluster still bills storage and restarts by itself after seven days (documented) |
| Spend alert | Terraform: optional budget e-mail at 50/80/100 % | notification only; data updates "up to three times a day" |
| Deletion protection | Terraform: ON by default for the cluster and the six tables; buckets not force-destroyable | released only by the explicit `allow_destroy` apply (section 6) |
Failure-cleanup rule (stack README table): on any failed stage - stop hourly items first, keep evidence, then the
ordered teardown. A partially applied stack is torn down by the same runbook.

## 4. Credentials and their lifetime
- The human applies with their own identity. Tests run as the **test-loader** role; the one read-only-principal
  check of `NeptuneLiveIT` uses **test-runtime-read** (variables prefixed `SCHOLARCHAIN_LIVE_READONLY_`).
- Handoff: the human assumes the role in their own terminal and exports the short-lived values as environment
  variables for the one process that runs a gated suite (stack README snippet; never run). **Agents never see,
  read or store credentials.** Recommended: the human runs each `sbt` command in their own terminal and hands over
  only the console log.
- **Lifetime (resolved as far as it can be offline):**
  - Documented: "Role chaining limits your AWS Management Console, AWS CLI or AWS API role session to a maximum of
    one hour." If the human's own identity is itself an assumed role (for example a single-sign-on role), the test
    session is capped at 1 h whatever the role allows. The preflight prints whether the caller is an assumed role.
  - From a non-chained principal (an IAM user) `test_role_max_session_seconds` can be raised to at most 4 h.
  - Stage A suites each finish within minutes: 1 h is enough.
  - Stage B: about 91,800 sequential requests (computed from the local run): roughly 30 min at 20 ms per request,
    75 min at 50 ms, 2.5 h at 100 ms; real latency unknown. Environment credentials are static inside one process.
    Plan: set `--max-duration-ms` below the session actually obtained; if the session ends first, the run stops
    with an access error and the human renews credentials and reruns with a new run id. Completed steps are skipped;
    a partly written step is redone (identical writes count as done); the bulk load is never submitted twice. With
    1 h sessions expect two to four resumes; the 73,500-item metric step is five steps of 14,700 items each.
  - Not built: in-process renewal of exported credentials (would need a core change; not required for the resume).

## 5. Paid tests (approval 2): stages, exact tests, bounds, time limits
Common gates: `-Dscholarchain.storage.live=true`, the tier property, `-Dscholarchain.storage.live.config=<file built
from the `storage_live_config` output>`. Commands as in `LIVE-INTEGRATION.md`. Each stage ends with a stop/go by the
human; the first failing stage stops the programme for a fix.
| Stage | Needs | Test | Hard bounds in code | Wall-time limit |
|---|---|---|---|---|
| A1 | apply 1a | `S3LiveIT` | 12 objects, 1 MiB, 80 requests, 5 min | 30 min |
| A2 | apply 1a | `DynamoLiveIT` | 5 items (cap 60), 200 requests, 5 min | 30 min |
| A3 | apply 1a | `VectorsLiveIT` | 10 `SYNTHETIC-TEST-ONLY` vectors (cap 50) in `researcher-profile-v1`, 120 requests, 5 min | 30 min |
| A4 | apply 1b | `NeptuneLiveIT` | 2 CSV objects (512 KiB; <= 200 vertices / 400 edges), ONE loader job, 400 requests, 60 polls | 2 h incl. cluster creation (creation time undocumented) |
| reset | - | the fixture graph cannot be removed by code and stage B needs a cluster without a pointer: destroy and re-create Tier 4 (recommended; it is also the first rehearsal of the teardown), or a human-run Neptune reset (destructive data action) | - | 1 h |
| B | 1a + 1b | `J5LiveLoadIT` | 400,000 requests, 4 h, 360 polls x 10 s | 5 h; abort if the Neptune submission step is not reached within 3 h |
What stage A settles (all unverified today): S3 answer for a missing key under the prefix-strict policy (the adapter
handles both 403 and 404); create-only writes; DynamoDB conditional writes and the GSI; S3 Vectors put / get / query
and the 2 KB filterable budget; the 18 openCypher read templates including the pointer read; bulk-loader CSV
acceptance, status words, role trust and S3 scope (two reviewed fallback switches, strict by default, each a
security decision); IAM auth; that the runtime-read principal cannot start a loader job.
What stage B writes (figures from the LOCAL dry run `run-6967e44c-…`, dirty tree at 75fccfd; not from AWS): 15 CSV
files (72,615 vertices, 126,375 edges, about 223 MB), 18,153 text objects, 73,500 metric items plus ledger and
registry records, ONE Neptune loader job, nothing in S3 Vectors.
Not tested by design: reloading a loaded graph (the loader's behaviour for existing ids is not documented).

### Rate-based estimate (us-east-2 list prices read 2026-11-28 from the public AWS price files; an estimate, not a bill)
| Item | Basis | Estimate |
|---|---|---|
| Neptune instance | USD 0.093/h (`db.t4g.medium`) or 0.098/h (`db.t3.medium`), partial hours billed as full; A4 2 h + reset 1 h + B 6 h + margin = 10 h | USD 0.93-0.98 |
| Neptune storage, I/O | USD 0.10/GB-month, USD 0.20 per million I/O; < 1 GB for hours; I/O count of the load unknown | cents; each million I/O = USD 0.20 |
| DynamoDB | USD 0.625 per million writes; about 73,600 writes (+ fixtures, reads at 0.125 per million) | about USD 0.05 |
| S3 | USD 0.005 per 1,000 PUT/LIST x about 18,300; GET USD 0.0004 per 1,000; < 1 GB at 0.023/GB-month for a day | about USD 0.10 |
| S3 Vectors | 10 small vectors, 25 queries (0.20/GB PUT; 0.055 per 1,000 requests) | < USD 0.01 |
| Access `public_endpoint` | public IPv4 USD 0.005/h x 10 h | USD 0.05 |
| Access `ssm_port_forward` | 3 endpoints x USD 0.01/h x 10 h = 0.30; `t4g.nano` and gp3 rates NOT FOUND | USD 0.30 + unpriced host |
| Scheduler, budget, IAM, VPC, gateway endpoint | documented free / free tier | 0 |
**About USD 1.2 with `public_endpoint`, about USD 1.5 plus the unpriced host with `ssm_port_forward`, at the proposed
10 Neptune-hours.** Unknowns: Neptune I/O count; any CPU-credit surcharge on burstable instances; real load
duration. The dominant risk is time: Neptune left running costs about USD 2.2-2.4 per day. Proposed ceiling and
teardown deadline are the human's to set (C5).

## 6. Cleanup (approval 3) - human-run; project code deletes nothing
Documented fact that fixes the order: deletion protection is cluster-level and via the API "Neptune blocks only the
DeleteDBCluster operation" - the instance can be deleted while the cluster is protected. A destroy attempted before
the release would therefore delete the instance and then fail on the cluster.
1. Save evidence: suite console logs (`LIVE-WROTE`, `LIVE-REPORT` lines), the load report and run manifest objects,
   the loader job status, plan and apply summaries.
2. Stop hourly charges at once if needed: apply with `enable_neptune=false` and `neptune_client_access="none"`
   (this removes Tier 4; with protection still ON the cluster deletion is refused - so use step 3 first when the
   aim is removal).
3. **Release apply:** `allow_destroy=true`, nothing else changed. The plan must show only in-place updates: cluster
   and six tables protection off, both buckets force-destroyable, and NO change on the Neptune instance.
4. Destroy plan, read it, apply. If the deadline stop has fired, the destroy may be refused on a stopped cluster
   (unverified): start the cluster, wait for `available`, make and review a new destroy plan. No deletion by hand.
5. Not removed by Terraform, check by hand: manual snapshots or DynamoDB backups a human made (no final snapshot is
   taken with the default setting); vectors if the provider does not empty the vector bucket (unverified); Session
   Manager logs if account-level logging is on; the hosts-file line; local state and plan files. CloudTrail events
   and service-linked roles remain by design.
6. Verify: re-run the read-only preflight (same hash) - every "exists" check must PASS again - plus the read-only
   list in the stack README; read the cost console the next day for residual charges.

## 7. Open points before any run
- Tier 4, both access modes, the deadline schedules and the budget have never been planned against the real
  provider (Tiers 1-3 and the test roles have: planned, applied, and reported unchanged by Terraform). No security
  scanner is installed locally (scan NOT RUN).
- The S3, DynamoDB and S3 Vectors adapters have each passed their fixture suite once against AWS (fixtures 01).
  Still never run against AWS: the Neptune adapter and bulk loader, the 18 openCypher templates, the loader's live
  path, and the adapter's 403 exact-key probe (the service answered 404).
- Unverified service facts listed in the stack README (OPEN FACTS), chiefly: scheduler target identifiers; whether a
  prefix-conditioned listing satisfies the bulk loader; whether `iam:PassRole` is needed for the loader call;
  whether a burstable cluster can be stopped; instance-class restrictions for public endpoints.
- The two bulk-loader fallback switches were added unrequested (strict by default); using either is a security
  decision.

## 8. Decisions requested (all BLANK)
| # | Decision | Answer |
|---|---|---|
| C0 | Approval 0: run the read-only preflight at the stated hash and scope | done by the human, 2026-11-28 (to be recorded by the human) |
| C1 | Approval 1a: create Tiers 1-3 + test roles (+ budget) | applied by the human, 2026-11-28, without the budget (to be recorded by the human) |
| C1v | Accept verify 01 (Terraform "No changes"; bookkeeping drift entries only) | accepted by the human in session, 2026-11-28 (to be recorded by the human) |
| C3a | Approval 2a: run fixtures 01 (S3LiveIT, DynamoLiveIT, VectorsLiveIT) at the reviewed hash | approved for one execution and run by the human, 2026-11-28 (to be recorded by the human) |
| C2 | Approval 1b: create Tier 4 + access path; which path; instance class; deadline | ______ |
| C3 | Approval 2: stage A (which sub-stages) and stage B (J5 end-to-end) | ______ |
| C4 | Who runs the suites (human terminal recommended) | ______ |
| C5 | Spending ceiling and calendar deadline for teardown | ______ |
| C6 | Reset between A4 and B: re-create Tier 4 (recommended) or human-run reset | ______ |
| C7 | Credential plan for stage B: non-chained principal with a longer session, or 1 h sessions with resumes | ______ |
| C8 | Approval 3: release apply and destroy; who verifies | ______ |
| C9 | The two bulk-loader fallback switches: keep available (strict default) or remove | ______ |
