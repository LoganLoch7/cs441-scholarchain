# Phase 7 - Review of the human's saved plan 02 (Tier 4: Neptune + private SSM access) (DRAFT, outside the repository)

**Status: review by the main orchestrator session, 2026-11-29, of a plan the human produced with their own helper.
Not an approval and not a request to apply. No agent ran anything against AWS. Source: the change lists of
`/home/logan/scholarchain-evidence/p7-storage-neptune-plan02-20261128T235908Z-zriJH9/plan/neptune-plan02.json`
(evidence checksums verified; the state file was not opened).**

## 1. What the plan does
33 creates, 4 in-place updates, 22 unchanged, 0 deletes or replacements. Variables: `enable_neptune = true`,
engine `1.5.0.1`, `db.t4g.medium`, `neptune_client_access = "ssm_port_forward"`, host `t4g.nano`,
`neptune_stop_deadline_utc = 2026-11-29T07:59:08`, `test_role_max_session_seconds = 14400`, both bulk-loader
fallbacks strict, `allow_destroy = false`, budget off.

| Area | Planned attributes |
|---|---|
| Neptune cluster `scholarchain-p7-storage-test` | engine 1.5.0.1, port 8182, IAM database authentication ON, storage encrypted, **deletion protection ON**, backup retention 1 day, no final snapshot on delete, changes applied immediately |
| Neptune instance `…-1` | `db.t4g.medium`, **not publicly accessible**, no automatic minor upgrades |
| Network | VPC 10.71.0.0/24, two /26 subnets (us-east-2a, 2b), no public IPs, **no internet gateway, no NAT**; default security group emptied; rules are group-to-group only: client -> Neptune 8182, host -> SSM endpoints 443, Neptune -> S3 prefix list 443 |
| S3 gateway endpoint | policy allows only `s3:GetObject` and `s3:ListBucket` on the data bucket |
| Interface endpoints | `ssm`, `ssmmessages`, `ec2messages`, private DNS on |
| SSM host | `t4g.nano`, AL2023 arm64 image `ami-0764618e562d41deb`, no public IP, no key pair, IMDSv2 required, encrypted gp3 root volume; role with `AmazonSSMManagedInstanceCore` only |
| Roles | `…-neptune-loader`: trusted by `rds.amazonaws.com` with `aws:SourceAccount`; reads `graph/runs/*` only, listing conditioned on that prefix. `…-deadline-stop`: trusted by `scheduler.amazonaws.com` with `aws:SourceAccount` |
| Schedules | two one-time schedules at `at(2026-11-29T07:59:08)` UTC, retry 5 times within one hour, kept after completion |

## 2. The four IAM updates
- `aws_iam_role.test_loader`, `aws_iam_role.test_runtime_read`: `max_session_duration` 3600 -> 14400. Nothing else.
- `aws_iam_policy.loader`, `aws_iam_policy.runtime_read`: the new policy text is **"known after apply"** (it embeds
  the cluster's resource id), so it cannot be read from the plan. By the stack source (`iam.tf`), the loader policy
  gains `neptune-db:ReadDataViaQuery` (condition `neptune-db:QueryLanguage = OpenCypher`) and
  `neptune-db:StartLoaderJob`, `neptune-db:GetLoaderJobStatus` on this cluster; runtime-read gains
  `neptune-db:ReadDataViaQuery` only. The applied text should be read back after apply.
- Also not readable from the plan: the deadline-stop role's inline policy and the host-stop schedule's input (both
  depend on ids created by the apply). By source: `rds:StopDBCluster` on this cluster and `ec2:StopInstances` on
  this instance only.

## 3. Shutdown compatibility: NOT confirmed
The cluster-stop schedule targets `arn:aws:scheduler:::aws-sdk:neptune:stopDBCluster` with input
`{"DbClusterIdentifier":"scholarchain-p7-storage-test"}`. Four documentation reads found the ARN pattern but:
- no official example of a database-stop or instance-stop universal target;
- nothing saying `neptune` is an accepted service identifier (the alternative would be `rds`);
- nothing fixing the input key spelling (the API parameter is written `DBClusterIdentifier`);
- nothing on whether a stop needs the cluster to be in a particular state, or on a past `at()` time.
A wrong identifier or key may be rejected at apply (visible) or may fail only when the schedule fires (silent: no
dead-letter queue, no alarm). **The deadline stop must be treated as an unverified backstop.** Enforceable facts:
the schedule exists or not (read it back after apply); the cluster state after the deadline (read it).
Also: the planned deadline is fixed in the saved plan. It must still be in the future, with the whole intended
operating window before it, at the moment of apply; otherwise a new plan is needed.

## 4. Cost estimate (us-east-2 list rates read 2026-11-28; an estimate, not a cap)
| Item | Rate | 8 hours |
|---|---|---|
| Neptune `db.t4g.medium` | USD 0.093/h (partial hours billed as full) | 0.74 |
| Three interface endpoints | USD 0.01/h each (partial hours billed as full) | 0.24 |
| SSM host `t4g.nano` + gp3 volume | rates NOT FOUND for us-east-2 | unpriced (small) |
| Neptune storage, I/O, backup | USD 0.10/GB-month, USD 0.20 per million I/O; backup free up to cluster size | cents; I/O count unknown |
| Burstable CPU credits | "unlimited mode"; USD 0.15 per vCPU-hour only if the 24-hour average CPU exceeds the baseline | 0 expected; worst case 2 vCPU x 8 h = 2.40 |
| J5 load requests | DynamoDB about 73,600 writes (0.05); S3 about 18,300 PUT-class (0.10) | 0.15 |
| Fixture suite, schedules, IAM, VPC, gateway endpoint | negligible / free | about 0 |
**About USD 1.1-1.2 plus the unpriced host for an 8-hour window; up to about USD 3.6 in the CPU-credit worst case.**
After the window:
- if the stop fires: the Neptune instance stops billing, but the three interface endpoints (USD 0.72/day), the
  volume and cluster storage keep billing until teardown, and the cluster restarts by itself after seven days;
- if it does not fire: about USD 0.123/h, i.e. about USD 2.95 per day, until a human acts.

## 5. Teardown: order, timing, and one conflict with "preserve protections"
- No documentation read states creation or deletion times for a Neptune cluster or instance. Terraform's default
  ceilings are 90 minutes for instance create and delete. Plan for tens of minutes each way, unverified.
- Documented: deletion protection is cluster-level and blocks only the cluster deletion; a cluster cannot be
  deleted while it still has instances; a stopped cluster cannot have instances removed.
- **Conflict.** The stack has ONE release switch, `allow_destroy`. Removing only Tier 4 needs the cluster's
  protection off, and that switch also turns off deletion protection on the six tables and makes both buckets
  force-destroyable. So a Tier-4-only removal is three reviewed applies: (1) `allow_destroy = true` (in-place
  updates only; nothing deleted), (2) `enable_neptune = false`, `neptune_client_access = "none"` (deletes the 33
  Tier 4 resources and reverts the 4 updates), (3) `allow_destroy = false` again. Between (1) and (3) the tables and
  buckets are less protected, although no plan deletes them. A Neptune-only release variable would avoid this but
  is a change to the frozen stack (new review chain). Decision for the human.
- If the deadline stop has fired first, the cluster must be started again before removal.

## 6. Operational risks found in this review
1. **Tunnel idle timeout vs the J5 load.** Session Manager's idle timeout defaults to 20 minutes (documented). The
   loader contacts Neptune only in its last step, after an estimated 0.5-2.5 hours of S3 and DynamoDB writes that do
   not pass through the tunnel. An idle tunnel would be closed before the bulk-load submission. A submission that
   cannot connect leaves the journal at "intent recorded, outcome unknown", which needs a human resume decision.
   Options: keep the tunnel active by hand, raise the account's session idle timeout (max 60 minutes), restart the
   tunnel before the last step, or use the `public_endpoint` mode instead. The access mode must be chosen before
   this apply.
2. **Bulk-loader S3 access.** Documentation says the loader needs get and list permission "to the bucket"; the role
   lists only under `graph/runs/*`. Whether that suffices is unverified; the first loader job shows it (a
   documented status word exists for S3 access denial). The two fallback switches stay strict in this plan.
3. **Query-language condition value** `OpenCypher` is unverified; if wrong, every graph read is denied and the
   Neptune fixture suite fails (safe direction).
4. **Image agent.** That the AL2023 image starts a working SSM agent is "likely" per documentation, not checked.
5. **Reset between the fixture suite and the J5 load.** The loader refuses a cluster that already has a graph
   pointer, and the fixture graph cannot be removed by project code. Neptune's database reset API (IAM action
   `neptune-db:ResetDatabase`, a two-step token flow, "completes within couple of minutes" in most cases, restarts
   all instances, removes all data) is the scoped alternative to re-creating the cluster; it is a destructive data
   action for the human only, and neither test role has that permission.

## 7. Points the plan cannot show (verify after apply, read-only)
The applied loader / runtime-read policy text; the deadline-stop policy; both schedules read back (state ENABLED,
expression, target, input); cluster and instance status `available`; the SSM host registered as a managed node.
