# ScholarChain Phase 7: storage test stack (`p7-storage-test`)

Owner: infra-engineer (authoring only). Basis: human architect decision 2026-11-28 (offline
Terraform authoring and a cloud-test proposal).

**Status: authored offline. Nothing here has been planned or applied. No AWS call, credential
access, cloud loading, deployment or spending is authorized by that decision.** Every tier below
needs its own human approval before any `plan` against the account.

Completion round (2026-11-28, same limits: `fmt`, `validate` and the mocked `terraform test`
only): prefix-strict S3 listing kept and documented for the adapter's exact-key probe; the
Neptune bulk-load path checked and two strict-by-default fallback switches added; a default-OFF
Neptune client access path (`neptune_client_access`); default-OFF test roles
(`enable_test_roles`) with the credential handoff; the `storage_live_config` output; cost,
cleanup and verification tables.

`p7-storage-test` is a **planning environment name**. It is NOT an approved deployment
environment: open item O2 stays open.

This is a **separate root module with its own state**. It does not read, import or change the
accepted Phase 6 root module (`infra/terraform/*.tf`) or anything that module created.

## Tiers

Every enable flag defaults to OFF. With only the required variables, a plan is Tier 1.

| Tier | Flag | Creates | Idle cost |
|---|---|---|---|
| 1 | (always) | one versioned S3 data bucket; two IAM policies (loader, runtime-read) | storage only |
| 2 | `enable_dynamodb = true` | six on-demand DynamoDB tables; a third, unattached IAM policy (runtime-state-write) | storage only |
| 3 | `enable_s3_vectors = true` (+ `vector_dimension`) | one S3 Vectors bucket, five indexes | storage only |
| 4 | `enable_neptune = true` (+ `neptune_engine_version`) | isolated VPC, S3 gateway endpoint, two security groups, bulk-loader role, Neptune cluster + one instance | **hourly, while it exists** |

Options on top of the tiers (completion round 2026-11-28; each default OFF, each a separate human
decision):

| Option | Variable | Creates | Idle cost |
|---|---|---|---|
| Neptune client access, SSM | `neptune_client_access = "ssm_port_forward"` (needs Tier 4) | one `t4g.nano` instance + root volume, instance role/profile, three interface endpoints, two security groups | **hourly** (instance, volume, each endpoint) |
| Neptune client access, public | `neptune_client_access = "public_endpoint"` + `neptune_public_client_cidrs` (needs Tier 4) | internet gateway, default route, one `/32` ingress rule; the Neptune instance becomes publicly accessible | no extra resource charge known; see "Resource inventory" |
| Test roles | `enable_test_roles = true` + `test_role_trusted_principal_arn` (+ `test_role_max_session_seconds`) | two IAM roles (`test-loader`, `test-runtime-read`) with one policy attachment each | none (IAM) |
| Deadline stop | comes WITH Tier 4; `neptune_stop_deadline_utc` is required then | one or two one-time EventBridge Scheduler schedules, one scheduler role | none known (rate NEEDED) |
| Budget notification | `enable_budget = true` + `budget_limit_usd` + `budget_notification_email` | one account-wide monthly AWS Budgets budget, four e-mail notifications | none known (rate NEEDED) |

Before anything is created the human runs the read-only preflight (`preflight/preflight-readonly.sh`,
section "Read-only preflight").

**An S3-only run (Tier 1) is not cross-store integration evidence.** Cross-store evidence needs
the stores the claim names, exercised in the same run.

## What it creates

| Resource | Settings |
|---|---|
| S3 bucket `scholarchain-p7-storage-test-<account>-us-east-2` | Versioning ON; SSE-S3 (AES256); all four public-access blocks; BucketOwnerEnforced; TLS-only deny policy; `force_destroy` only with `allow_destroy`. Lifecycle: noncurrent versions expire after 7 days (variable), orphaned delete markers removed, incomplete multipart uploads aborted after 1 day. **Current versions never expire.** Lifecycle rules are whole-bucket, so they hold for any key shape. Prefixes `raw/`, `curated/`, `graph/`, `semantic-context/`, `reports/`, `logs/` exist as IAM scoping only (no marker objects). Object keys are `<area prefix>runs/<runId>/<relative path>`; IAM grants end in `<area prefix>runs/*` |
| DynamoDB tables (storage config key → table): `runLedger` → `…-run-ledger`, `artifactRegistry` → `…-artifact-registry`, `evidence` → `…-evidence`, `entityLinkCache` → `…-entity-link-cache`, `querySessions` → `…-query-sessions`, `researcherMetrics` → `…-researcher-metrics` (prefix `scholarchain-p7-storage-test`) | On-demand (`PAY_PER_REQUEST`); string `pk` / `sk` on all six; ONE GSI, `bySucceededContent` on runLedger (partition key `succeededContentKey` (S), no sort key, projection ALL); TTL attribute `expiresAtEpochSeconds` on entityLinkCache and querySessions ONLY; encryption at rest with the AWS managed key `aws/dynamodb`; deletion protection ON; point-in-time recovery OFF. Source of the layout: `modules/storage/.../dynamo/DynamoLayout.scala` |
| S3 Vectors bucket `scholarchain-p7-storage-test-vectors` | SSE-S3; `force_destroy` only with `allow_destroy` |
| S3 Vectors indexes `researcher-profile-v1`, `collaboration-community-v1`, `paper-abstract-v1`, `collaboration-path-v1`, `topic-institution-summary-v1` | `float32`; dimension and distance metric from variables (no embedding model assumed; they must equal the storage configuration); non-filterable metadata keys default to `textS3Uri`, `textHash`, `embeddingModel`, `runId`. Index mode: whatever the vector bucket's default is (see "S3 Vectors settings") |
| Neptune (Tier 4) | VPC `10.71.0.0/24` with two isolated `/26` subnets, **no internet gateway, no NAT, no public IP** (unless the `public_endpoint` access option is chosen); S3 gateway endpoint on the route table of both subnets, whose policy admits only the data bucket (read); cluster with IAM database authentication, encrypted storage, 1-day backup retention, deletion protection ON, no final snapshot; one `db.t3.medium` instance, `publicly_accessible = false`; security group `neptune` (TCP 8182 from `graph-client` only; egress 443 to the S3 prefix list) and a `graph-client` group attached to nothing by default; bulk-loader service role (trusted by `rds.amazonaws.com` with `aws:SourceAccount`, associated with the cluster, S3 read on `graph/runs/` only) |
| IAM policy `scholarchain-p7-storage-test-loader` | Loader / integration-test principal: exactly the actions the storage adapters call. S3 `PutObject`, `GetObject` (also HEAD) on the six run-scoped prefixes + `ListBucket`; DynamoDB `PutItem`, `GetItem`, `Query` on the six tables and the runLedger index `bySucceededContent`; S3 Vectors `PutVectors`, `GetVectors`, `QueryVectors`, `GetIndex` on the five indexes; Neptune `ReadDataViaQuery` (openCypher only), `StartLoaderJob`, `GetLoaderJobStatus`. `ListBucket` is limited by plain `StringLike` on `s3:prefix` to the six run-scoped prefixes. **No delete action in any store, and no graph write by query**: graph data enters only through the bulk loader. Statements exist only for enabled tiers |
| IAM policy `scholarchain-p7-storage-test-runtime-read` | READ-ONLY runtime principal; a strict subset of the loader policy. S3 `GetObject` on `curated/runs/`, `graph/runs/`, `semantic-context/runs/`, `reports/runs/` + `ListBucket` (plain `StringLike` on `s3:prefix`: a listing without one of those prefixes is denied); DynamoDB `GetItem`, `Query`; S3 Vectors `QueryVectors`, `GetVectors`, `GetIndex`; Neptune `ReadDataViaQuery` (openCypher only). Resource preconditions and the offline tests reject any other action |
| IAM policy `scholarchain-p7-storage-test-runtime-state-write` (Tier 2 only) | `dynamodb:PutItem` on the querySessions and entityLinkCache tables only. **Attached to nothing by default** (see "Runtime-written tables") |

Tags on every taggable resource (provider `default_tags`): `Project=ScholarChain`,
`Environment=p7-storage-test`, `Phase=7`, `Stack=storage`, `ManagedBy=terraform`,
`Lifetime=bounded-test`, `CostBudget=ScholarChain-Project-25`.

## What it does NOT create

- No IAM user, no access key, no secret, no KMS customer key. No principal role unless
  `enable_test_roles = true`.
- No compute: no ECS, Lambda, EMR, CloudShell environment, SSH bastion. No EC2 instance unless
  `neptune_client_access = "ssm_port_forward"` (one instance without key pair or inbound rule).
- No NAT gateway, load balancer or DNS record. No interface endpoint unless `ssm_port_forward`;
  no internet gateway or public endpoint unless `public_endpoint`.
- No OpenSearch.
- By default no path from a developer laptop to Neptune (see "Reaching Neptune").
- No data: it loads nothing and writes no object, item, vector or graph element.
- No CloudWatch alarm, budget or log group.
- Nothing in the accepted Phase 6 stack, and nothing from the provisional Phase 6 runtime stack
  is adopted or imported.

## Design notes

**Dedicated bucket instead of a prefix in the accepted EMR bucket.** The accepted bucket has no
versioning and has prefix expiry rules (its `logs/` expires after 14 days, a prefix Phase 7 also
uses). Reuse would need changes to the frozen Phase 6 root and would mix test objects into
Phase 6 evidence. A separate bucket in a separate state can be emptied and destroyed alone.

**DynamoDB protection settings (bounded test environment).**
- Deletion protection ON by default: it is free and stops an accidental or untargeted destroy.
  Teardown turns it off deliberately (`allow_destroy`).
- Point-in-time recovery OFF by default: the items are synthetic and the test re-creates them,
  so continuous backups protect nothing of value. Set `dynamodb_point_in_time_recovery = true`
  before any non-synthetic load. A scanner will flag PITR off; that is the accepted reason.

**Key design is a variable.** `dynamodb_tables` holds, per table, the name suffix, hash key,
range key, TTL attribute, attribute types and GSIs. Its default mirrors the final storage layout
(`DynamoLayout.scala`, 2026-11-28); a later layout change is a change of that default (or a
var-file override), not of `dynamodb.tf`.

**Runtime-written tables.** querySessions and entityLinkCache are written by the runtime, not
only by the loader. The runtime-read policy stays strictly read-only; the write grant is the
separate policy `…-runtime-state-write` (`PutItem` on those two tables only). It is created with
Tier 2 but attached to nothing: a later runtime gets it only when the human names its role in
`runtime_state_write_policy_role_names`, a separately approved security decision.

**S3 Vectors settings.** No embedding model is assumed: `vector_dimension` has no default and
must be set when Tier 3 is enabled, and it and `vector_distance_metric` must equal the values in
the storage configuration the test runs with. Per the orchestrator's documentation fact sheet of
2026-11-28 (`aws-docs-facts-20261128.md`, section 4; an unreviewed record of the official pages):
dimension 1–4096; `float32` only; `cosine` or `euclidean`; at most 10 non-filterable keys per
index; index name 3–63 characters; **immutable after creation: name, dimension, distance metric,
non-filterable metadata keys.** Changing any of them here REPLACES the index and deletes its
vectors. A small synthetic dimension is fine for the bounded test, but an index created that way
under a `-v1` name must be replaced (or the name versioned) when Phase 8 chooses the model.

*Index mode.* Per the same fact sheet, vector buckets created on or after 2026-09-30 default to
index mode ENHANCED, an index inherits its bucket's default, and CreateIndex has no mode field.
This stack sets no mode, so the indexes get **whatever the bucket default is** (expected:
ENHANCED). The storage adapter is designed for the stricter CLASSIC limits, so either mode works.
hashicorp/aws 6.74.0 does not accept an `index_mode` argument on `aws_s3vectors_index` or a
`default_index_mode` argument on `aws_s3vectors_vector_bucket` (`terraform validate`, 2026-11-28);
whether it exposes the setting under another name or resource is UNVERIFIED.

**Encryption.** S3 and S3 Vectors: SSE-S3. DynamoDB and Neptune: KMS-backed AWS managed keys
(`aws/dynamodb`, `aws/rds`). No customer-managed key, so no principal needs `kms:*` and there is
no key policy to review. A customer key is an open decision (monthly charge per key).

## S3 listing scope and missing objects

`s3:ListBucket` is prefix-strict in both policies (decision of the completion round, 2026-11-28:
keep least privilege; `StringLikeIfExists` is not used and is no longer a planned fallback). The
condition is plain `StringLike` on `s3:prefix` with one pattern `<area prefix>runs/*` per granted
area. A listing with no prefix, an empty prefix, `<area prefix>` alone or `<area prefix>runs`
(no slash) is denied.

Expected consequence (UNVERIFIED service behaviour): a GET/HEAD of a missing key answers **403**,
not 404, for these principals, because a GET/HEAD carries no `s3:prefix`. A 403 is therefore
ambiguous. The storage adapter (storage-engineer, same round) resolves it with **one
`ListObjectsV2` whose prefix is the exact object key**, and treats the object as absent only if
that listing succeeds and does not contain the key.

What the policy text gives that design (asserted by the offline test
`s3_exact_key_listing_probe_scope`; IAM evaluation itself is not tested):

| Principal | May GET | Exact-key listing allowed for | Denied (probe fails, 403 stays an access error) |
|---|---|---|---|
| loader | `<area>/runs/*` in all six areas | any key under `raw/runs/`, `curated/runs/`, `graph/runs/`, `semantic-context/runs/`, `reports/runs/`, `logs/runs/` | everything else, incl. an empty prefix |
| runtime-read | `runs/*` under `curated/`, `graph/`, `semantic-context/`, `reports/` | any key under those four `…/runs/` | `raw/…`, `logs/…`, everything else |
| Neptune bulk-loader role | `graph/runs/*` | any prefix under `graph/runs/` | everything else |

A full key is `<area prefix>runs/<runId>/<relative path>`, so it always matches its area's
pattern: every area a policy can read has the listing grant the probe needs (the object ARNs and
the listing patterns are built from the same list).

Least-privilege notes for the adapter and the reviewer:
- The probe returns keys that START with the probed key (`a.json` also lists `a.json.bak`). The
  adapter must compare for equality. `max-keys=1` is enough when no delimiter is sent: the exact
  key, if present, sorts first among the keys it prefixes.
- `s3:delimiter` and `s3:max-keys` are deliberately not constrained: they shape the response
  inside an already-allowed prefix and cannot widen it.
- The storage key grammar `[A-Za-z0-9/._-]+` has no `*`, `?` or character needing
  percent-encoding, so the `prefix` value compared by IAM is the key itself. `encoding-type`
  affects only the response. (ASSUMPTION, not read from documentation this round: there is no
  condition key for `encoding-type`; nothing here depends on it.)
- `ListObjectsV2` lists current versions only: a key whose current version is a delete marker is
  "absent" for the probe, as for GET. `s3:ListBucketVersions` is not granted.
- The probe is one extra request-billed LIST per ambiguous 403.
- Residual information exposure: a principal can learn which keys exist under its own
  `…/runs/` prefixes. It can read those objects anyway.

## Using the policies

A role cannot get both the loader and the runtime-read policy (variable validation): a principal
with the loader policy is not read-only. The read-only gate needs a role that has ONLY the
runtime-read policy. The loader policy has no delete action: a test cannot clean up after itself;
cleanup is the teardown below.

Two independent ways to get a principal, both without an ad hoc CLI or console change:

1. **Test roles (recommended for the bounded test).** `enable_test_roles = true` and
   `test_role_trusted_principal_arn` (next section).
2. **Existing roles.** The human names an EXISTING, human-managed IAM role in
   `loader_policy_role_names` or `runtime_read_policy_role_names` (role names, not ARNs). The
   plan then shows one `aws_iam_role_policy_attachment` per role.

## Test roles and credential handoff

`enable_test_roles = true` creates:

| Role | Policy | Trust | Session |
|---|---|---|---|
| `scholarchain-p7-storage-test-test-loader` | the loader policy only | `sts:AssumeRole` by `test_role_trusted_principal_arn` only | at most `test_role_max_session_seconds` (default 1 hour) |
| `scholarchain-p7-storage-test-test-runtime-read` | the runtime-read policy only | the same | the same |

### Credential lifetime (closure review N3)

- `test_role_max_session_seconds` is the MAXIMUM session length of both roles: default `3600`
  (IAM's minimum for a role), validated to `3600`-`14400` whole seconds. IAM itself allows up to
  43200. Why 4 hours: a live load has no built-in time bound any more; it runs only with an
  explicit `--max-duration-ms` and `--max-requests` chosen by the human. storage-engineer
  estimates about 91,800 SEQUENTIAL requests for the J5 load: roughly 30 minutes at 20 ms per
  request and about 2.5 hours at 100 ms per request. The real latency is UNKNOWN (never run
  against AWS). 4 hours covers the slow end of that estimate with a margin for the bulk-load
  polling and the live suites (each under 8 minutes), in ONE session, for a non-chained caller.
  It is not a promise that a load fits: if the latency is worse, or the caller is chained (one
  hour), the load ends with expired credentials and is resumed (below). A longer-lived test
  credential is a larger exposure, so the bound is not set higher on speculation; raising it
  is a reviewed change of the validation. `--max-duration-ms` should be set BELOW the session
  length actually obtained.
- The caller still asks for a duration (`--duration-seconds`); it must not exceed the maximum.
- **Role chaining (DOCUMENTED, fact sheet round 3; IAM User Guide `id_roles.html`, STS
  `API_AssumeRole.html`):** "Role chaining limits your AWS Management Console, AWS CLI or AWS API
  role session to a maximum of one hour." When the human's own identity is itself an
  assumed-role session (for example an IAM Identity Center sign-in), assuming a test role from
  it is role chaining: the session is limited to ONE HOUR whatever
  `test_role_max_session_seconds` is, and an `AssumeRole` call that asks for more than one hour
  FAILS (it is not silently shortened). A session longer than one hour is therefore possible
  only from a NON-chained principal (an IAM user), up to the role's maximum. The preflight
  prints which kind the caller is. Consequence for planning: with a chained identity keep
  `--duration-seconds 3600`, and expect a load longer than one hour to end with expired
  credentials and be resumed (next point). Not observed against AWS.
- **A load that outlives its session fails closed.** When the credentials expire the next
  request is refused; nothing is retried with stale credentials and no partial success is
  reported. The load is then RESUMED with fresh credentials and a NEW run id; what the earlier
  run completed is skipped by the idempotent run ledger. That behaviour is storage-engineer's
  (being tested and documented on that side in this round; see `modules/storage`); it is stated
  here, not implemented or verified here.
- A session cannot be revoked by this stack before it expires. Removing the role (teardown)
  makes its sessions useless (UNVERIFIED).

`test_role_trusted_principal_arn` has no default and must be ONE IAM role or user ARN in
`expected_account_id` (not the account root, no wildcard, no other account). With IAM Identity
Center it is the `AWSReservedSSO_…` role ARN including its path. That principal additionally
needs `sts:AssumeRole` on the two role ARNs in its own (human-managed) permissions.

No IAM user, access key or secret is created, and no output contains a credential. Outputs
`test_loader_role_arn` and `test_runtime_read_role_arn` are role ARNs only.

**Handoff rules (binding):**
- The HUMAN obtains the short-lived credentials in their OWN terminal and starts the gated live
  suites from that same shell. No agent runs the live suites, and no agent session ever sees,
  receives, stores or logs a credential.
- The credentials exist only as environment variables of that shell and of the test process it
  starts. They are **not written to any file**: no environment file, no credentials file, no
  configuration file, no var-file, no evidence record. They are not passed as command-line
  arguments or `-D` system properties (visible in process lists and shell history).
- They are not pasted into a chat, a prompt, an issue or a report. Evidence records the role ARN
  and the session name, never key material.
- They expire by themselves (after the requested duration, at most
  `test_role_max_session_seconds`). Close the shell, or `unset` the variables, when done.

The live suites read the standard AWS environment variables for the loader principal and, for
the optional read-only check of `NeptuneLiveIT`, a second set with the prefix
`SCHOLARCHAIN_LIVE_READONLY_` (`modules/storage/LIVE-INTEGRATION.md`).

```bash
# --- HUMAN ONLY, own terminal. Not run by any agent. Role ARNs come from `terraform output`. ---
# `read` fills shell variables straight from the command's output: no secret appears on a
# command line, in the shell history or in a file. (A CLI profile with `role_arn` is NOT used
# here, because the CLI caches such credentials in a file under its cache directory.)
LOADER_ROLE=<test_loader_role_arn>
READ_ROLE=<test_runtime_read_role_arn>

# 1. read-only set first (still with the human's own identity)
read -r SCHOLARCHAIN_LIVE_READONLY_AWS_ACCESS_KEY_ID SCHOLARCHAIN_LIVE_READONLY_AWS_SECRET_ACCESS_KEY \
        SCHOLARCHAIN_LIVE_READONLY_AWS_SESSION_TOKEN < <(
  aws sts assume-role --role-arn "$READ_ROLE" --role-session-name p7-live-read \
    --duration-seconds 3600 \
    --query 'Credentials.[AccessKeyId,SecretAccessKey,SessionToken]' --output text)
export SCHOLARCHAIN_LIVE_READONLY_AWS_ACCESS_KEY_ID SCHOLARCHAIN_LIVE_READONLY_AWS_SECRET_ACCESS_KEY \
       SCHOLARCHAIN_LIVE_READONLY_AWS_SESSION_TOKEN

# 2. loader set (after this, the shell acts as the loader test role)
read -r AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN < <(
  aws sts assume-role --role-arn "$LOADER_ROLE" --role-session-name p7-live-loader \
    --duration-seconds 3600 \
    --query 'Credentials.[AccessKeyId,SecretAccessKey,SessionToken]' --output text)
export AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN AWS_REGION=us-east-2

# 3. run the gated suites from THIS shell (modules/storage/LIVE-INTEGRATION.md, "Gate"), then:
unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN \
      SCHOLARCHAIN_LIVE_READONLY_AWS_ACCESS_KEY_ID SCHOLARCHAIN_LIVE_READONLY_AWS_SECRET_ACCESS_KEY \
      SCHOLARCHAIN_LIVE_READONLY_AWS_SESSION_TOKEN
```

`--duration-seconds 3600` is the default maximum; a larger value needs
`test_role_max_session_seconds` raised first and a non-chained caller: from a chained caller a
larger value makes the call fail ("Credential lifetime").

The commands above are UNVERIFIED (never run). The live configuration file the suites need holds
no secret; every value is in the output `storage_live_config` (`application.region`,
`storage.layout.*`, `dynamoTables`, `s3Vectors.*`, `neptune.*`), plus `vector_index_settings`,
`dynamodb_gsi_names` and `dynamodb_ttl_attributes`.

## Reaching Neptune

The cluster has IAM database authentication ON in every mode: every HTTPS request (`/loader`,
`/openCypher`) must be SigV4-signed for service `neptune-db`, region `us-east-2`, by a principal
with the loader or runtime-read policy. The network path only decides who can open the socket.

`neptune_client_access` selects the path (default `none`):

| Mode | Extra resources | Neptune exposure | Client side | Status |
|---|---|---|---|---|
| `none` (default) | none | VPC-only; nothing can reach it | - | Tier 4 can be created but not tested |
| `ssm_port_forward` (**recommended**) | 1 `t4g.nano` Amazon Linux 2023 instance (no key pair, no public IP, no inbound rule, IMDSv2, encrypted root volume), instance role with `AmazonSSMManagedInstanceCore` only, 3 interface endpoints (`ssm`, `ssmmessages`, `ec2messages`, one subnet), 2 security groups | still VPC-only; `publicly_accessible = false`; no internet gateway; no CIDR in any rule | Session Manager port forwarding to `127.0.0.1:8182` (below) | authored, mocked tests only |
| `public_endpoint` | internet gateway, default route, ingress TCP 8182 from `neptune_public_client_cidrs` (`/32` only, required, no default), `publicly_accessible = true` | internet-reachable from that one address; protected by the `/32` rule, TLS and IAM auth | none: the endpoint host name is used as is | authored, mocked tests only; **depends on OPEN FACTS** |

### Recommendation: `ssm_port_forward`

- It needs no Neptune service fact that is still open: Neptune is used exactly as in the default
  design. (Its own open points, F4 to F7 below, are about Systems Manager and are checkable by
  reading before the plan.)
- Neptune keeps no public address and no internet route; no rule names a CIDR; no inbound port
  is open on anything. The instance role has no access to any ScholarChain store: a tunnelled
  request is authorised by the client's own SigV4 credentials.
- Access is by the human's own IAM identity (`ssm:StartSession`), not by source address.
- Cost drivers (rates: NEEDED, see "Resource inventory"): one instance-hour, one small gp3
  volume, three interface-endpoint hours (one network interface each) plus their per-GB data
  processing, for as long as the option is applied. They can be removed alone by setting
  `neptune_client_access = "none"` and applying, without touching the cluster.

`public_endpoint` is the cheapest and simplest for the client (no tunnel, no host mapping, no
extra hourly resource known), and is the alternative if the human accepts an internet-reachable
graph endpoint for a synthetic, bounded test. Documented (round 2): it needs engine version
1.4.6.x or later (enforced here: `neptune_engine_version` below `1.4.6.0` is rejected in this
mode), IAM authentication (always on here), the per-instance setting, an internet-gateway route
and an inbound rule (all authored). Instance-class restrictions are still open (F1). Its ingress
is tied to the human's current public address: if that address changes, the rule must be
re-planned. The provider does not mark `publicly_accessible` as forcing replacement (F2), but
choose the mode before the first Tier 4 apply anyway.

Other paths considered, not authored:

| Path | Why not |
|---|---|
| SSM host in a public subnet (public IP, internet gateway, egress 443 to anywhere, no interface endpoints) | fewer hourly items than three interface endpoints, but adds an internet gateway, a public address and a `0.0.0.0/0` egress rule. A possible later cost optimisation; needs its own review |
| Run the suite inside the VPC (one-off task / function) | needs application packaging (ROUTE-TO build-engineer / storage-engineer) and more IAM |
| VPC CloudShell environment | console-created (rule 7), no Terraform, and not a place to run `sbt` |
| EC2 Instance Connect Endpoint | still needs an instance and SSH; no advantage over SSM here (ASSUMPTION: it tunnels only to instances on SSH/RDP ports) |
| SSH bastion, VPN, NAT gateway | an inbound port, or a far larger hourly item; rejected |

### What the client must configure

**`ssm_port_forward`.** Prerequisites on the human's machine: AWS CLI v2 and the Session Manager
plugin; the human's own identity needs `ssm:StartSession` on the host instance and on the
document `AWS-StartPortForwardingSessionToRemoteHost`.

1. In a SECOND terminal, with the human's OWN credentials (not the test role), the human starts a
   Session Manager session of document `AWS-StartPortForwardingSessionToRemoteHost` with the
   values of the output `neptune_ssm_port_forward`: `target` (the instance id), and the document
   parameters `host` = the Neptune endpoint, `portNumber` = `8182`, `localPortNumber` = `8182`.
   The session stays open while the suite runs. (The literal command line is not written in
   this file: see the infra-engineer report of the completion round.)
2. The client must then reach the tunnel at `127.0.0.1:8182` while still speaking to Neptune BY
   NAME. Two ways:
   - **Host mapping (no code change; what `NeptuneLiveIT` needs, because it refuses a host that
     is not `*.neptune.amazonaws.com`):** the human adds `127.0.0.1 <neptune_endpoint>` to the
     hosts file of the machine that runs `sbt`, for the duration of the test, and removes it
     afterwards. The configuration keeps `neptune.endpoint = <neptune_endpoint>`,
     `neptune.port = 8182`. TLS server name, certificate check, `Host` header and SigV4 host are
     then all the real name automatically. (On WSL the hosts file may be regenerated; check
     `generateHosts` in `/etc/wsl.conf`.)
   - **Endpoint override (needs client support; ROUTE-TO storage-engineer if wanted):** connect
     to `127.0.0.1:8182`, but (a) send TLS SNI and verify the certificate against the Neptune
     host name, (b) send `Host: <neptune_endpoint>:8182`, and (c) sign exactly that `host` value
     in SigV4 (service `neptune-db`, region `us-east-2`). Signing `localhost`, or sending a
     `Host` header that differs from the signed one, fails IAM authentication.
3. **Never disable TLS certificate or host-name verification** to make a tunnel work.
4. Only the Neptune calls go through the tunnel. The CSV upload goes from the client directly to
   S3; Neptune reads it inside the VPC through the gateway endpoint.

**`public_endpoint`.** `neptune.endpoint` = the output `neptune_endpoint`, port 8182, nothing
else: TLS name, `Host` and SigV4 host are the real name. The human supplies their current public
IPv4 address as `["a.b.c.d/32"]` in `neptune_public_client_cidrs`.

### OPEN FACTS (not confirmable offline; read the page before choosing)

| # | Fact needed | Where to read |
|---|---|---|
| F1 | Neptune public endpoint. **ANSWERED in part (round 2, `neptune-public-endpoints.html`):** "supported from Neptune engine release version 1.4.6.x"; "IAM authentication is required for clusters with public endpoints enabled"; enabled per INSTANCE; the subnets need an internet-gateway route; a security-group inbound rule is needed; no extra charge for the feature (data transfer may apply). The stack now REJECTS `public_endpoint` with an engine version below 1.4.6.0 (variable validation). **Still open:** instance-class restrictions (NOT FOUND: is `db.t3.medium` / `db.t4g.medium` allowed?) | same page; the preflight lists the engine versions and orderable classes |
| F2 | `publicly_accessible` in place or replacement. **ANSWERED in part (round 2):** the provider documentation does not mark the argument "Forces new resource" (GitHub mirror of the provider docs; the registry page did not render). **Still open:** what the service does on the change, and what a real plan shows | the human's plan |
| F3 | Public IPv4 charge. **ANSWERED (rates file):** USD 0.005 per hour per public IPv4 address, in use or idle, all commercial regions. **Still open:** whether a publicly accessible Neptune instance's address is billed under it (the public-endpoint page says only "no extra charge" for the feature) | `aws.amazon.com/vpc/pricing/` |
| F4 | Session Manager without internet. **ANSWERED (round 2, `setup-create-vpc.html`):** interface endpoints `ssm` and `ssmmessages` are required; `ec2messages` is still listed (agent 3.3.40.0 and later prefers `ssmmessages`); S3 is needed for agent UPDATES only. The stack creates all three; the S3 gateway endpoint here admits only the data bucket, so the agent cannot update itself (accepted for a host that lives hours). **Still open:** nothing blocking | - |
| F5 | Amazon Linux 2023 and the agent. **ANSWERED in part (round 2, `ami-preinstalled-agent.html`):** the agent is "likely ... already installed", not guaranteed. **Still open:** the public image parameter name (NOT FOUND in documentation; the preflight reads it), and that the agent registers | preflight; first apply |
| F6 | Port forwarding. **ANSWERED (round 2):** document `AWS-StartPortForwardingSessionToRemoteHost`; parameters `host`, `portNumber`, `localPortNumber`; agent 3.1.1374.0 or later; idle timeout default 20 minutes (1-60); maximum session duration 1-1,440 minutes with no default. Consequence: a tunnel idle for 20 minutes closes; the suite then fails on its next Neptune call and the human reopens the session | - |
| F7 | `t4g.nano` offered in the chosen zone, and that the agent runs in its memory | preflight (`ec2:DescribeInstanceTypeOfferings`); first apply |
| F8 | Bulk-loader role. **ANSWERED in part (round 2, `bulk-load-tutorial-IAM*.html`, `bulk-load-tutorial-vpc.html`):** trust principal `rds.amazonaws.com`; "The loader only requires s3:Get* and s3:List* permissions to the bucket you are loading from"; the load "requires a VPC endpoint of type Gateway for Amazon S3". **Still open (UNVERIFIED):** that sentence does not say whether a PREFIX-CONDITIONED `s3:ListBucket` (this stack's strict default) suffices, nor whether `s3:GetBucketLocation` or an unprefixed listing is called; and whether `aws:SourceAccount` is sent when the role is assumed | first bounded load; the two fallback switches below |
| F9 | `iam:PassRole` for `POST /loader`: **NOT FOUND** in round 2 (still assumed: not needed; the loader policy has none) | first bounded load |
| F10 | Role chaining. **ANSWERED (round 3):** "Role chaining limits your AWS Management Console, AWS CLI or AWS API role session to a maximum of one hour."; a chained `AssumeRole` asking for more than one hour fails; otherwise up to 43200 s. Closed ("Credential lifetime") | - |
| F11 | EventBridge Scheduler universal targets. **ANSWERED in part (round 3, `managing-targets-universal.html`, `schedule-types.html`):** the ARN form is `arn:aws:scheduler:::aws-sdk:{{service}}:{{apiAction}}`; the Input shape is "determined by the service API your schedule invokes" (examples PascalCase); a completed one-time schedule "still counts against your account quota". **NOT FOUND, still open:** the SDK service identifier for RDS/Neptune (this stack uses `neptune`; `rds` is the other candidate) and for EC2 (`ec2`); the exact Input key spelling (this stack sends `DbClusterIdentifier`; the API parameter is `DBClusterIdentifier`) and `InstanceIds`; what an `at()` time already in the past does; `ActionAfterCompletion`. **The deadline stop is therefore UNVERIFIED until the human sees the schedule accepted at apply and, ideally, fired once** | the human's apply and the read-back step of the runbook; EventBridge Scheduler API reference (`API_Target.html`, `API_CreateSchedule.html`) |
| F12 | Stopping Neptune. **ANSWERED (rounds 2 and 3):** API `StopDBCluster` (`DBClusterIdentifier`); IAM action `rds:StopDBCluster` (Neptune management actions use the `rds:` prefix); "While your DB cluster is stopped, you are charged only for cluster storage, manual snapshots, and automated backup storage"; "After seven days, Neptune automatically starts your DB cluster again". **NOT FOUND, still open:** a restriction by instance class (can a `db.t3` / `db.t4g` cluster be stopped?); the resource ARN form the action is checked against (this stack: `arn:aws:rds:<region>:<account>:cluster:<id>`); behaviour while the cluster is being created or modified | first apply (read the schedule and the cluster state back) |
| F13 | AWS Budgets. **ANSWERED (round 3):** "You can monitor and receive notifications on your budgets free of charge."; the first two ACTION-enabled budgets are free, then USD 0.10 per day each (this stack authors no action); "AWS Budgets information is updated up to three times a day." **Still open:** whether the e-mail subscriber must confirm | - |
| F14 | **ANSWERED in part (round 3):** EventBridge Scheduler: "You can make 14,000,000 invocations per month for free." (this stack makes one or two). **NOT FOUND:** whether the Price List Query API (`pricing:GetProducts`) is free: the preflight keeps it opt-in | - |
| F15 | Preflight action names. **ANSWERED (round 3, Service Authorization Reference):** `s3vectors:ListVectorBuckets` (List), `scheduler:ListSchedules` (List), `budgets:ViewBudget` (Read; `DescribeBudgets` maps to it), `tag:GetResources` (Read) | - |
| F16 | S3 HeadBucket. **ANSWERED in part (round 3):** "you must have permissions to perform the s3:ListBucket action". **NOT FOUND:** its billing class | `aws.amazon.com/s3/pricing/` |
| F17 | Neptune deletion protection. **ANSWERED (round 3, `manage-console-instances-delete.html`):** it is cluster-level; "When it is enabled, it prevents the DB cluster, along with its storage volume and data, from being deleted."; via API/CLI "Neptune blocks only the DeleteDBCluster operation, which fails until you disable deletion protection"; individual instances, INCLUDING THE LAST ONE, can still be deleted; default enabled in the console, disabled via CLI/API (this stack sets it explicitly) | - |

### Bulk-load path (Tier 4)

| Step | Who | Needs (authored) |
|---|---|---|
| PUT Gremlin CSV to `graph/runs/<runId>/neptune/csv/…` | loader principal, directly to S3 | loader policy: `s3:PutObject` on `graph/runs/*` |
| `POST /loader` with `source` = that prefix, `iamRoleArn` = output `neptune_loader_role_arn`, `region` = `us-east-2` | loader principal, through the client access path | loader policy: `neptune-db:StartLoaderJob` |
| assume the role | Neptune service | role trust: `rds.amazonaws.com` + `aws:SourceAccount`; role associated with the cluster (`iam_roles`) |
| list and read the files | Neptune, inside the VPC | role policy: `s3:GetObject` on `graph/runs/*`, `s3:ListBucket` with prefix `graph/runs/*`; S3 gateway endpoint on the route table of both Neptune subnets (endpoint policy: read on the data bucket only); Neptune security group egress 443 to the S3 prefix list; bucket SSE-S3 (no KMS permission needed) |
| `GET /loader/<loadId>` | loader principal | loader policy: `neptune-db:GetLoaderJobStatus` |

Two fallback switches, both STRICT by default, for the two UNVERIFIED points (F8). They were
added by infra-engineer without being requested (closure review N5). **Enabling either one is a
security change that needs the human architect's EXPLICIT decision, a reviewed plan, and a record
of the failure that justified it. Neither is enabled by any default, example or other variable.**
The documentation sentence "The loader only requires s3:Get* and s3:List* permissions to the
bucket you are loading from" does not say whether a prefix-conditioned `s3:ListBucket` suffices:
UNVERIFIED until the first bounded load.
- `neptune_loader_trust_require_source_account = false` removes only the `aws:SourceAccount`
  condition (use if the load fails because Neptune cannot ASSUME the role).
- `neptune_loader_bucket_wide_list_fallback = true` adds unprefixed `s3:ListBucket` and
  `s3:GetBucketLocation` on the data bucket to the role, and `s3:GetBucketLocation` to the
  endpoint policy (use if the load fails with an S3 access error). Object reads stay
  `graph/runs/*`.

## Runtime controls (act without a person watching)

Authored offline; mock-tested only. Each line says what the control does and what it does NOT
guarantee.

### A. Deadline stop (comes with Tier 4)

`neptune_stop_deadline_utc` is REQUIRED when `enable_neptune = true` (no default; a plan without
it is rejected). Format `YYYY-MM-DDTHH:MM:SS`, UTC, no zone suffix. Choose it as "latest time the
test may still be running".

| Created | What it does |
|---|---|
| EventBridge Scheduler schedule `scholarchain-p7-storage-test-neptune-stop` (default group), one-time `at(<deadline>)`, time zone UTC, no flexible window | calls `StopDBCluster` on this stack's cluster |
| schedule `…-ssm-host-stop` (only with `ssm_port_forward`) | calls `StopInstances` on the port-forwarding host |
| IAM role `…-deadline-stop` | trusted by `scheduler.amazonaws.com` with `aws:SourceAccount` = this account; may call `rds:StopDBCluster` on this cluster's ARN and `ec2:StopInstances` on this instance's ARN, and nothing else (a resource precondition rejects any other action) |

- **Status: a BACKSTOP, not a guarantee, and UNVERIFIED** until the human sees the schedules
  accepted at apply and, ideally, fired once ("After the Tier 4 apply: verify the deadline
  stop"). Documented (round 3): the target ARN form
  `arn:aws:scheduler:::aws-sdk:{{service}}:{{apiAction}}`, the action `rds:StopDBCluster`, the
  `rds:` prefix for Neptune management actions. NOT FOUND in documentation: the service
  identifier to use for Neptune (`neptune`, as authored, or `rds`), the Input key spelling
  (`DbClusterIdentifier`, as authored; the API parameter is `DBClusterIdentifier`), and whether
  a burstable cluster can be stopped. If the first apply or the first firing shows one of these
  wrong, the fix is a one-line reviewed change in `runtime_controls.tf`.
- **Does:** at the deadline, without anyone present, asks AWS to STOP the two hourly compute
  items; up to 5 retries within one hour. Stopping is non-destructive: no data, resource or
  Terraform state is removed, and the cluster can be started again. While stopped, the cluster
  is "charged only for cluster storage, manual snapshots, and automated backup storage"
  (documented, round 3).
- **Does NOT guarantee:**
  - It is not a teardown. A stopped cluster still bills storage (and backup beyond the free
    allowance); a stopped instance still bills its volume; the three interface endpoints keep
    billing by the hour; S3, DynamoDB and S3 Vectors are untouched.
  - **AWS starts a stopped cluster again after seven days** (documented, round 2). The teardown
    must follow within that time; nothing here stops it a second time.
  - The call can fail: the cluster is not in a stoppable state (still creating, modifying,
    already stopped), the target form or parameter name is wrong (F11), the action is not the
    one the role allows (F12), or a `db.t3` / `db.t4g` cluster cannot be stopped (F12). There is
    no dead-letter queue and no alarm: **a failure is silent**. The human checks the cluster and
    instance state after the deadline (read-only) and stops by hand if needed.
  - It fires once. Extending the test means changing the variable and a reviewed plan + apply
    BEFORE the old deadline. A deadline already in the past when applied is not assumed to fire
    (F11).
  - It does not stop a load in a clean way: a load running at the deadline fails on its next
    Neptune call (fail closed) and is resumed later with a new run id.
  - It bounds compute-hours, not money: it knows nothing about cost.
- A hard, unattended DELETE at a deadline is deliberately not authored: it would be an automatic
  data destruction, which needs a human (escalation rules).

### B. Budget notification (`enable_budget`, default OFF)

`enable_budget = true` needs `budget_limit_usd` and `budget_notification_email` (no default
address; pass it with `-var` or the out-of-repo var-file, never commit it). It creates ONE
account-wide monthly cost budget `scholarchain-p7-storage-test-account-monthly` with e-mail
notifications at 50 %, 80 % and 100 % of the limit (ACTUAL) and at 100 % (FORECASTED).

- **Does:** sends an e-mail when the account's month-to-date (or forecast) cost passes a
  threshold.
- **Does NOT:** stop, delete or block anything. It is a NOTIFICATION, not enforcement (and free
  of charge: "You can monitor and receive notifications on your budgets free of charge.").
  **Budget data lags** real usage: "AWS Budgets information is updated up to three times a
  day" (documented, round 3), so many hours of an hourly resource can accrue before any e-mail. It is account-wide (all services, the whole month, not
  only this stack): a tag-scoped budget needs the tags activated as cost-allocation tags in the
  billing console first, a human account-level action outside Terraform, and an inactive tag
  would make the budget see nothing. A forecast needs some history and may not fire in a new
  account. The address is stored in the Terraform state.
- A budget ACTION (automatic policy attachment or instance stop) is not authored: it needs
  extra IAM and cannot stop Neptune.

### C. What actually bounds the cost

In this order: the human's teardown; the deadline stop (compute-hours only, can fail silently);
the budget e-mail (late, informative). None of them is a spending cap. AWS offers no hard cap.

## Read-only preflight

`preflight/preflight-readonly.sh` is run by the HUMAN, in their own terminal, with their own
credentials, BEFORE anything is created (and again after teardown). No agent runs it. It was
authored offline, checked with `bash -n` only, and **never executed**: every check is UNVERIFIED
until the human's first run. The orchestrator records its SHA-256 after review; run only a copy
whose hash matches.

```bash
# --- HUMAN ONLY. Read-only. ---
bash infra/terraform/stacks/storage/preflight/preflight-readonly.sh <12-digit account id> us-east-2
#   optional: --az=us-east-2a   --no-ssm   --with-pricing
```

Properties: `set -euo pipefail`; prints to standard output only; writes no file and uses no
temporary file, here-document or here-string; creates, modifies and deletes nothing; never reads
or prints a credential, a credential file or the environment (it prints the caller's account id
and ARN, which are identifiers); every AWS call is a read (list / describe / get / head); no
Cost Explorer call. Each check prints `PASS`, `FAIL` or `INFO`; a check that could not be
carried out is a `FAIL`; exit status 1 if any check failed, 0 otherwise, 2 on a usage error.
"Writes no file" is a statement about the script itself (it has no file redirect). Two caveats
about the tools it starts: `terraform version` is run with `CHECKPOINT_DISABLE=1`, because
without it Terraform may contact HashiCorp's checkpoint service and write its cache under the
user's Terraform directory; and the AWS CLI itself may refresh its own sign-in cache while
resolving credentials, as for any CLI command. The Terraform check FAILS when the version call
fails or the version is outside the stack's `>= 1.10.0, < 2.0.0`. `--az` must be a zone of the
given region (the region name plus one letter); anything else is a usage error.

What it checks: tool presence and versions (AWS CLI v2, Terraform, Session Manager plugin); the
caller's account equals the expected one, and whether the caller is an assumed-role session
(role-chaining note) or the root user (FAIL); the region and the zone; that NOTHING with this
stack's names or tags exists yet (data bucket, tables, vector bucket, Neptune clusters,
instances, subnet groups and snapshots, VPCs, VPC endpoints and instances by tag, IAM roles,
policies and instance profiles by name, schedules, budgets, and a tag sweep); the Neptune engine
versions available and that `db.t3.medium` / `db.t4g.medium` are orderable; that `t4g.nano` is
offered in the zone; that the Amazon Linux 2023 image parameter resolves; and, only with
`--with-pricing`, the two missing list rates (EC2 `t4g.nano`, EBS gp3).

**Exact authorization scope** (every AWS API operation the script can call, and the IAM action
that authorises it):

| # | CLI call | API operation | IAM action | Billed per request |
|---|---|---|---|---|
| 1 | `sts get-caller-identity` | GetCallerIdentity | (needs no permission) | no |
| 2 | `ec2 describe-availability-zones` | DescribeAvailabilityZones | `ec2:DescribeAvailabilityZones` | no |
| 3 | `s3api head-bucket` | HeadBucket | `s3:ListBucket` on the one bucket ARN | one S3 request; its billing class is NOT FOUND (F16). At either S3 Standard request rate on record (USD 0.0004 or 0.005 per 1,000) one request is far below a cent |
| 4 | `dynamodb list-tables` | ListTables | `dynamodb:ListTables` | no |
| 5 | `s3vectors list-vector-buckets` | ListVectorBuckets | `s3vectors:ListVectorBuckets` | UNKNOWN (S3 Vectors API request tiers exist; one call) |
| 6 | `neptune describe-db-clusters` | DescribeDBClusters | `rds:DescribeDBClusters` | no |
| 7 | `neptune describe-db-instances` | DescribeDBInstances | `rds:DescribeDBInstances` | no |
| 8 | `neptune describe-db-subnet-groups` | DescribeDBSubnetGroups | `rds:DescribeDBSubnetGroups` | no |
| 9 | `neptune describe-db-cluster-snapshots` | DescribeDBClusterSnapshots | `rds:DescribeDBClusterSnapshots` | no |
| 10 | `neptune describe-db-engine-versions` | DescribeDBEngineVersions | `rds:DescribeDBEngineVersions` | no |
| 11 | `neptune describe-orderable-db-instance-options` (twice) | DescribeOrderableDBInstanceOptions | `rds:DescribeOrderableDBInstanceOptions` | no |
| 12 | `ec2 describe-vpcs` | DescribeVpcs | `ec2:DescribeVpcs` | no |
| 13 | `ec2 describe-vpc-endpoints` | DescribeVpcEndpoints | `ec2:DescribeVpcEndpoints` | no |
| 14 | `ec2 describe-instances` | DescribeInstances | `ec2:DescribeInstances` | no |
| 15 | `ec2 describe-instance-type-offerings` | DescribeInstanceTypeOfferings | `ec2:DescribeInstanceTypeOfferings` | no |
| 16 | `iam list-roles` | ListRoles | `iam:ListRoles` | no |
| 17 | `iam list-policies --scope Local` | ListPolicies | `iam:ListPolicies` | no |
| 18 | `iam list-instance-profiles` | ListInstanceProfiles | `iam:ListInstanceProfiles` | no |
| 19 | `scheduler list-schedules` | ListSchedules | `scheduler:ListSchedules` | no |
| 20 | `budgets describe-budgets` | DescribeBudgets | `budgets:ViewBudget` | no: monitoring budgets is documented as free of charge (F13); it is NOT the Cost Explorer API |
| 21 | `resourcegroupstaggingapi get-resources` | GetResources | `tag:GetResources` | no |
| 22 | `ssm get-parameter` (one AWS public parameter) | GetParameter | `ssm:GetParameter` on that parameter | no (standard public parameter; not a secret) |
| 23 | `pricing get-products` (twice; ONLY with `--with-pricing`; endpoint us-east-1) | GetProducts | `pricing:GetProducts` | NOT FOUND (F14): unconfirmed, therefore off by default, and the script prints that notice when the option is used |

"no" in the last column is the author's understanding of control-plane describe / list calls,
not a figure read from a pricing page.

Source of each IAM action name:

| Action names | Status |
|---|---|
| `s3vectors:ListVectorBuckets`, `scheduler:ListSchedules`, `budgets:ViewBudget` (`DescribeBudgets` maps to it), `tag:GetResources` | DOCUMENTED (round 3, Service Authorization Reference) |
| `s3:ListBucket` for HeadBucket | DOCUMENTED (round 3: "you must have permissions to perform the s3:ListBucket action"); its billing class NOT FOUND |
| the `rds:` prefix for the six Neptune management calls (rows 6-11) | prefix DOCUMENTED (round 3: Neptune management actions use the `rds:` prefix); the six individual `rds:Describe…` names are FROM MEMORY (the usual one-to-one mapping from the operation name) |
| `ec2:Describe…` (rows 2, 12-15), `dynamodb:ListTables`, `iam:List…` (rows 16-18), `ssm:GetParameter`, `pricing:GetProducts` | FROM MEMORY (one-to-one with the operation name); not read from the Service Authorization Reference |
| `sts:GetCallerIdentity` needing no permission | FROM MEMORY |

If a check answers "could NOT be checked ... AccessDenied", the service's message names the
missing action. `pricing:GetProducts`: whether the call is free is NOT FOUND (round 3), so it
stays opt-in and the script says so when the option is used.

Minimal read-only IAM policy for the identity that runs it (replace `<ACCOUNT>`; a policy
DOCUMENT for the human to use in their own identity management, not a resource of this stack):

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "PreflightReadOnlyNoResourceScope",
      "Effect": "Allow",
      "Action": [
        "ec2:DescribeAvailabilityZones",
        "ec2:DescribeVpcs",
        "ec2:DescribeVpcEndpoints",
        "ec2:DescribeInstances",
        "ec2:DescribeInstanceTypeOfferings",
        "dynamodb:ListTables",
        "s3vectors:ListVectorBuckets",
        "rds:DescribeDBClusters",
        "rds:DescribeDBInstances",
        "rds:DescribeDBSubnetGroups",
        "rds:DescribeDBClusterSnapshots",
        "rds:DescribeDBEngineVersions",
        "rds:DescribeOrderableDBInstanceOptions",
        "iam:ListRoles",
        "iam:ListPolicies",
        "iam:ListInstanceProfiles",
        "scheduler:ListSchedules",
        "budgets:ViewBudget",
        "tag:GetResources"
      ],
      "Resource": "*"
    },
    {
      "Sid": "PreflightHeadTheOneDataBucket",
      "Effect": "Allow",
      "Action": "s3:ListBucket",
      "Resource": "arn:aws:s3:::scholarchain-p7-storage-test-<ACCOUNT>-us-east-2"
    },
    {
      "Sid": "PreflightReadThePublicImageParameter",
      "Effect": "Allow",
      "Action": "ssm:GetParameter",
      "Resource": "arn:aws:ssm:us-east-2::parameter/aws/service/ami-amazon-linux-latest/*"
    },
    {
      "Sid": "PreflightOptionalPricing",
      "Effect": "Allow",
      "Action": "pricing:GetProducts",
      "Resource": "*"
    }
  ]
}
```

The last statement is needed only for `--with-pricing`; leave it out otherwise. The policy grants
no write, no delete, no data read (no object, item, vector or graph access) and no secret read.
Not checked by the preflight, by design: service quotas, the human's permissions to CREATE the
stack, that the image's agent works, and prices other than the two optional rates.

## State location and files

- State: local backend, **outside the repository**, path chosen by the human at init with a
  partial backend configuration. Never commit state. `.gitignore` already ignores `.terraform/`,
  `*.tfstate*` and `*.tfplan` under `infra/terraform/**`.
- `.terraform.lock.hcl` pins the provider (hashicorp/aws 6.74.0 at authoring) and stays tracked.
- Var-file: copy `p7-storage-test.tfvars.example` outside the repository and edit the copy.
  `expected_account_id` is passed with `-var`, never written into a committed file.
- No secret value appears in any file, variable or output of this stack.

## HUMAN-RUN commands (not run by any agent)

`scripts/plan.sh` accepts only `p6-emr-validation`, so this stack is driven with `terraform`
directly. `OUT` is an absolute directory outside the repository.

```bash
# --- HUMAN ONLY. Do not run from an agent session. ---
cd /path/to/cs441-scholarchain
OUT=/ABSOLUTE/DIR/OUTSIDE/THE/REPO
ACCOUNT=<12-digit account id>
TF="terraform -chdir=infra/terraform/stacks/storage"

# 1. init (once): local state outside the repository
$TF init -backend-config="path=$OUT/p7-storage-test.tfstate"

# 2. offline checks
$TF fmt -check -recursive
$TF validate
$TF test                      # mocked provider: no credentials, no AWS call

# 3. plan the approved tier (edit a COPY of the example var-file in $OUT first)
$TF plan -var-file="$OUT/p7-storage-test.tfvars" -var "expected_account_id=$ACCOUNT" \
  -out="$OUT/p7-storage-test.tfplan"
$TF show -no-color "$OUT/p7-storage-test.tfplan" > "$OUT/p7-storage-test.plan.txt"   # review this

# 4. apply exactly the reviewed plan file
$TF apply "$OUT/p7-storage-test.tfplan"
$TF output -json > "$OUT/p7-storage-test.outputs.json"                               # non-secret
```

Before a Tier 4 plan the human also reads the available Neptune engine versions and confirms the
instance class is orderable (`aws neptune describe-db-engine-versions`,
`aws neptune describe-orderable-db-instance-options`), and sets `neptune_engine_version`.

### Protections: what the stack sets, and what releases them

ONE variable controls every data protection: `allow_destroy` (default `false`). No other
variable changes any of them (asserted by the offline tests `protections_on_unless_allow_destroy`
and `allow_destroy_alone_releases_every_protection`).

| Resource | Setting | `allow_destroy = false` (default) | `allow_destroy = true` | A destroy attempted WITHOUT the release |
|---|---|---|---|---|
| Neptune cluster | `deletion_protection` | **ON** | off | DOCUMENTED (round 3): "Neptune blocks only the DeleteDBCluster operation, which fails until you disable deletion protection". The cluster delete fails; the cluster, its storage volume and data stay |
| Neptune instance | none: deletion protection is CLUSTER-level only | - | - | DOCUMENTED (round 3): individual instances, **including the last one, can still be deleted** while the cluster is protected. Terraform deletes the instance before the cluster, so a destroy without the release is expected to DELETE THE INSTANCE and then fail on the cluster: a protected cluster WITHOUT an instance (no instance-hours, storage still billed, data kept, not queryable until an instance is created again by an apply). Never run the destroy before the release |
| Neptune final snapshot | `skip_final_snapshot` (`neptune_skip_final_snapshot`, default `true`) | no final snapshot | no final snapshot | independent of `allow_destroy`. If set to `false`, the snapshot `scholarchain-p7-storage-test-final` is created at delete and is NOT managed or removed by Terraform |
| Neptune automated backups | `backup_retention_period = 1` | 1 day | 1 day | expected to go with the cluster (UNVERIFIED) |
| DynamoDB tables (six) | `deletion_protection_enabled` | **ON** | off | expected to FAIL for each table |
| DynamoDB backups | point-in-time recovery (`dynamodb_point_in_time_recovery`, default `false`) | off | off | no backup is made by the stack |
| S3 data bucket | `force_destroy` | **off**: a non-empty bucket is not deleted | on: every object VERSION and delete marker is deleted, then the bucket | expected to FAIL on a non-empty bucket (BucketNotEmpty); an EMPTY bucket is deleted even without the release |
| S3 Vectors bucket | `force_destroy` | **off** | on: indexes and vectors removed with the bucket (provider behaviour UNVERIFIED) | expected to FAIL while it holds indexes. NOTE: the five `aws_s3vectors_index` resources themselves have no protection: a destroy deletes the indexes (and their vectors) before it reaches the bucket |
| IAM, VPC, endpoints, schedules, budget, SSM host | none | - | - | deleted by a destroy; nothing protects them |

"Expected to fail" is the documented purpose of each setting, not an observed result: nothing
here has been applied. Protection guards the DATA (cluster volume, tables, buckets), not the
compute or the plumbing: a destroy without the release is only PARTLY refused (the Neptune
instance, including the last one, the vector indexes, IAM and the network are not protected).
So the rule is procedural as well: **the release is its own reviewed apply, and no destroy plan
is made before it.** In the release plan the Neptune instance must show NO change.

### After the Tier 4 apply: verify the deadline stop (human only; read-only)

The deadline stop is UNVERIFIED by construction (F11, F12). Directly after the apply that
creates Tier 4, the human reads it back; none of this changes anything.

1. The apply itself: both `aws_scheduler_schedule` resources were ACCEPTED by the service (a
   wrong target ARN form or Input may already be refused here; if so, stop and report: the
   backstop does not exist).
2. Read each schedule back (EventBridge Scheduler `GetSchedule`, schedule names in the output
   `deadline_stop_schedule_names`, group `default`) and confirm: `State` is `ENABLED`;
   `ScheduleExpression` is `at(<the deadline>)` with time zone `UTC`; the target ARN, role ARN
   and Input are the ones planned.
3. Confirm the cluster is `available` and note the deadline in the test log.
4. After the deadline: read the cluster status (expected `stopping`, then `stopped`) and the
   host's state (`stopped`). If either is still running, the stop FAILED silently: stop by hand
   ("Failure cleanup") and record it. A fired stop is the only evidence that the control works.
5. Ideally, prove it once BEFORE relying on it: set the first deadline a short time after the
   apply (still leaving the cluster time to become available), watch it fire, start the cluster
   again by a human action if the test continues, and then set the real deadline with a reviewed
   plan + apply. This costs one stop/start cycle of waiting.

### Teardown runbook (human only; ordered)

Never executed by an agent. Each plan is reviewed before its apply. `$TF`, `$OUT`, `$ACCOUNT` as
in "HUMAN-RUN commands". Keep the SAME var-file for every step (including
`neptune_stop_deadline_utc`, even after the deadline has passed: its validation does not require
a future time).

0. **Save the evidence first.** `terraform output -json` to `$OUT`; the suites' `LIVE-WROTE`
   lines; the load manifests and reports in the `reports/` area if they are to be kept (copy
   them out of the bucket; the bucket is deleted in step 3).
1. **If the hourly items must stop before the teardown can be reviewed:** stop the cluster and
   the host without deleting anything ("Failure cleanup", non-destructive), or rely on the
   deadline schedules. Removing Tier 4 alone (`enable_neptune = false`,
   `neptune_client_access = "none"`) is a DELETE of the cluster and is possible only AFTER the
   release of step 2.
2. **Release the protections: a separate, reviewed apply. It deletes nothing.** The plan must
   show ONLY in-place updates: `deletion_protection` true to false on the cluster,
   `deletion_protection_enabled` true to false on the six tables, `force_destroy` false to true
   on the two buckets. Anything else in that plan (a replacement, a delete, an unrelated change)
   means STOP and review.

   ```bash
   # --- HUMAN ONLY. Step 2: release (updates in place; destroys nothing). ---
   $TF plan -var-file="$OUT/p7-storage-test.tfvars" -var "expected_account_id=$ACCOUNT" \
     -var allow_destroy=true -out="$OUT/p7-teardown-release.tfplan"
   $TF show -no-color "$OUT/p7-teardown-release.tfplan" > "$OUT/p7-teardown-release.plan.txt"   # review
   $TF apply "$OUT/p7-teardown-release.tfplan"
   ```

   A STOPPED Neptune cluster may refuse the modification (UNVERIFIED): if the deadline stop has
   fired, start the cluster or expect this apply to fail on the cluster only.
3. **Destroy: a second reviewed plan.** It must list ONLY this stack's resources, all as
   deletes, and no resource of the accepted Phase 6 stack.

   ```bash
   # --- HUMAN ONLY. Step 3: destroy. Destroys data. ---
   $TF plan -destroy -var-file="$OUT/p7-storage-test.tfvars" -var "expected_account_id=$ACCOUNT" \
     -var allow_destroy=true -out="$OUT/p7-teardown-destroy.tfplan"
   $TF show -no-color "$OUT/p7-teardown-destroy.tfplan" > "$OUT/p7-teardown-destroy.plan.txt"   # review
   $TF apply "$OUT/p7-teardown-destroy.tfplan"
   ```

   If the deadline stop has fired (or the cluster was stopped by hand), the destroy may ALSO be
   refused on the STOPPED cluster or its instance (UNVERIFIED: whether a stopped Neptune cluster
   can be deleted was not read). If the apply fails on the cluster or the instance for that
   reason: (a) the human starts the cluster (a human-approved, non-destructive action; it bills
   instance-hours again from that moment); (b) waits until its status is `available` (read-only
   check); (c) makes a NEW destroy plan with the same variables, reviews it (it lists only what
   is left) and applies it. Do not delete the cluster by hand. Everything the failed apply had
   already removed stays removed; the state records it.
4. **Verify** with the read-only commands below, and run the preflight again: after a complete
   teardown every "exists" check of the preflight passes.
5. **Local cleanup:** remove the hosts-file line if one was added; keep or archive `$OUT`.

### Failure cleanup (a stage failed midway)

Order of priorities: stop the hourly charges, keep the evidence, then tear down in order. Do not
"fix forward" with console changes (rule 7); every change below is a reviewed Terraform plan or
a read-only command, except the two non-destructive STOP calls, which are a human-approved
incident action and are reconciled by the next plan (stopping changes no Terraform argument).

| Situation | What exists | What to do |
|---|---|---|
| A live suite or the load failed; infrastructure is fine | everything applied | 1. Save the output and `LIVE-WROTE` lines. 2. Decide: fix and re-run inside the deadline (a re-run uses fresh credentials and a new run id), or stop. 3. To stop the hourly items now without deleting: stop the cluster and the host (below), or wait for the deadline schedules. 4. Teardown runbook when the evidence is saved |
| Credentials expired mid-load | everything applied; a load partly done | the load has failed closed. Obtain fresh credentials, resume with a new run id (storage side). No infrastructure action |
| The tunnel closed (20-minute idle timeout) | everything applied | reopen the session; re-run the failed suite |
| `terraform apply` failed partway (a partially created stack) | whatever was created before the error; the STATE records it | 1. Do NOT delete anything by hand and do NOT remove the state. 2. `terraform plan` again with the same variables: it shows what is missing. 3. Either apply again (if the error was transient) or go to the teardown runbook: the release apply and the destroy work on a partial stack, since they act on what the state holds. 4. If the Neptune cluster exists but its instance does not, there are no instance-hours; storage is billed until the teardown |
| A resource exists that the state does not record (an apply interrupted before the state was written) | orphan | read-only: find it with the verification commands / the preflight. Removing it is a data-destruction or incident action for the human (rule 7), not an import by an agent |
| The deadline passed and the stop did not happen | cluster / host still running | check the schedule's state and the role (read-only); stop by hand (below); then teardown |
| A destroy was attempted without the release | protected cluster without instance; tables and buckets intact; IAM / network possibly gone | plan again with the same variables to see the difference; run the release apply, then the destroy |

Stopping the hourly compute by hand (HUMAN, own terminal; non-destructive; the same two calls
the deadline schedules make): `StopDBCluster` on cluster `scholarchain-p7-storage-test` and
`StopInstances` on the port-forwarding host (instance id in the output
`neptune_ssm_port_forward.target`). The literal command lines are not written in this file.
What stopping does NOT stop: Neptune storage, the EBS volume, and the three interface endpoints
(USD 0.01 per endpoint-hour each in us-east-2, rates file) keep billing; only removing
`neptune_client_access` (a plan + apply) or the teardown ends the endpoint charge. AWS starts a
stopped cluster again after seven days.

### After teardown: what is removed and what is not

What the destroy removes, and what to check afterwards:

| Store | Removed by destroy | Check afterwards (human, read-only) |
|---|---|---|
| S3 bucket | With `allow_destroy`, the provider deletes every object VERSION and delete marker, then the bucket. Without it, destroy fails on a non-empty bucket | bucket no longer exists |
| DynamoDB | Tables and items. PITR is off and the stack takes no on-demand backup, so no backup should remain | no table with the prefix; no backup listed |
| S3 Vectors | With `allow_destroy`, indexes, vectors and the bucket (provider `force_destroy` behaviour UNVERIFIED) | no vector bucket with the name |
| Neptune | Instance, cluster, automated backups, subnet group, VPC, endpoint, security groups, loader role. No final snapshot by default. If `neptune_skip_final_snapshot = false` was used, the final snapshot is UNMANAGED and must be deleted separately | no cluster, no instance, **no manual snapshot** with the prefix |
| IAM | The three policies (loader, runtime-read, and with Tier 2 runtime-state-write), every attachment this stack made, and with Tier 4 the Neptune bulk-loader service role with its inline policy. The human-managed roles the policies were attached to are NOT touched | the three policies and the `…-neptune-loader` role are gone |
| Client access path | `ssm_port_forward`: the instance and its root volume (`delete_on_termination`), instance profile and role, three interface endpoints and their network interfaces, two security groups. `public_endpoint`: the internet gateway, default route and ingress rule | no instance, volume, interface endpoint, network interface or internet gateway with the tag / in the VPC; the VPC itself is gone |
| Test roles | Both roles and their attachments. Sessions already issued are useless once the role is gone (UNVERIFIED) and expire within `test_role_max_session_seconds` anyway | no role with the prefix |
| Runtime controls | The deadline schedules and the scheduler role (with Tier 4); the budget (if enabled) | no schedule and no budget with the prefix |
| Local | The state file and plan files in `$OUT` stay; keep or archive them deliberately. With the host-mapping client option, the hosts-file line on the human's machine stays until the human removes it | - |

Anything a test wrote is inside the resources above; the stack creates nothing else that could be
left behind. A final sweep by tag (`Environment=p7-storage-test`) is the cross-check.

Order. Terraform orders the destroy by its dependency graph; no manual ordering is needed. In
effect: policy attachments and test roles; the port-forwarding host, then its endpoints and
groups; the Neptune instance, then the cluster, subnet group, security groups, S3 gateway
endpoint, route table, subnets, internet gateway (if any) and VPC; the tables; the vector indexes
and vector bucket; the bucket policy and settings, then the data bucket; the policies. To stop
the hourly charges first and keep the cheap tiers for evidence, apply once with
`enable_neptune = false` (and `neptune_client_access = "none"`) after step 1 instead of a full
destroy: that removes Tier 4 and the access path only.

What `terraform destroy` does NOT remove (check by hand):

| Leftover | When it exists | Billed |
|---|---|---|
| Neptune final snapshot `scholarchain-p7-storage-test-final` | only if `neptune_skip_final_snapshot = false` | yes (snapshot storage) |
| Manual Neptune snapshots, DynamoDB on-demand backups, exports | only if a human made one; the stack makes none | yes |
| Neptune automated backups | expected to go with the cluster (1-day retention); UNVERIFIED | - |
| Data-bucket object versions and delete markers | only if destroy is run WITHOUT `allow_destroy` (then the destroy fails and the bucket stays) | yes (storage) |
| Vector indexes / vectors | only if the provider's `force_destroy` does not empty the vector bucket (UNVERIFIED): destroy then fails and they stay | yes (storage) |
| CloudWatch log groups | none are created by this stack (no Neptune log export, no flow logs). Account-level Session Manager logging preferences, if the human has them on, write session logs outside this stack | per account settings |
| CloudTrail events, Cost Explorer history | always | no extra |
| Service-linked roles (for example the RDS/Neptune one), AWS managed keys `aws/rds`, `aws/dynamodb`, `aws/ebs` | created by AWS on first use (ASSUMPTION), not by Terraform | no |
| Human-managed IAM roles named in the `*_policy_role_names` variables, and the permissions of `test_role_trusted_principal_arn` | not managed here | no |
| Local state / plan files; the hosts-file line | human's machine | no |

Read-only verification after teardown (HUMAN, own terminal; each should return nothing for this
stack; names use the prefix `scholarchain-p7-storage-test`; UNVERIFIED, never run):

```bash
# --- HUMAN ONLY. Read-only. ---
R=us-east-2; P=scholarchain-p7-storage-test
aws resourcegroupstaggingapi get-resources --region $R --tag-filters Key=Environment,Values=p7-storage-test \
  --query 'ResourceTagMappingList[].ResourceARN'
aws s3api list-buckets --query "Buckets[?starts_with(Name, '$P')].Name"
aws s3vectors list-vector-buckets --region $R
aws dynamodb list-tables --region $R --query "TableNames[?starts_with(@, '$P')]"
aws dynamodb list-backups --region $R --query "BackupSummaries[?starts_with(TableName, '$P')].BackupName"
aws neptune describe-db-clusters --region $R --query "DBClusters[?starts_with(DBClusterIdentifier, '$P')].DBClusterIdentifier"
aws neptune describe-db-instances --region $R --query "DBInstances[?starts_with(DBInstanceIdentifier, '$P')].DBInstanceIdentifier"
aws neptune describe-db-cluster-snapshots --region $R --query "DBClusterSnapshots[?starts_with(DBClusterIdentifier, '$P')].[DBClusterSnapshotIdentifier,SnapshotType]"
aws neptune describe-db-subnet-groups --region $R --query "DBSubnetGroups[?starts_with(DBSubnetGroupName, '$P')].DBSubnetGroupName"
aws ec2 describe-vpcs --region $R --filters Name=tag:Environment,Values=p7-storage-test --query 'Vpcs[].VpcId'
aws ec2 describe-vpc-endpoints --region $R --filters Name=tag:Environment,Values=p7-storage-test --query 'VpcEndpoints[].[VpcEndpointId,State]'
aws ec2 describe-instances --region $R --filters Name=tag:Environment,Values=p7-storage-test \
  --query 'Reservations[].Instances[].[InstanceId,State.Name]'     # "terminated" entries linger for a while
aws ec2 describe-volumes --region $R --filters Name=tag:Environment,Values=p7-storage-test --query 'Volumes[].VolumeId'
aws ec2 describe-network-interfaces --region $R --filters Name=tag:Environment,Values=p7-storage-test --query 'NetworkInterfaces[].NetworkInterfaceId'
aws ec2 describe-internet-gateways --region $R --filters Name=tag:Environment,Values=p7-storage-test --query 'InternetGateways[].InternetGatewayId'
aws iam list-roles --query "Roles[?starts_with(RoleName, '$P')].RoleName"
aws iam list-policies --scope Local --query "Policies[?starts_with(PolicyName, '$P')].PolicyName"
aws iam list-instance-profiles --query "InstanceProfiles[?starts_with(InstanceProfileName, '$P')].InstanceProfileName"
aws logs describe-log-groups --region $R --log-group-name-prefix /aws/neptune/$P --query 'logGroups[].logGroupName'
```

The tag sweep does not see untagged or untaggable resources (IAM policies, S3 Vectors if it has
no tag support, snapshots made by hand), which is why the per-service commands are listed.

## Resource inventory and billing dimensions

Counts are exact for the authored defaults. The only prices stated are the list rates of the
orchestrator's rates file (table below the inventory); every other rate is marked NEEDED.

| Tier / option | Resource (type) | Count | Size / class | Billed by |
|---|---|---|---|---|
| 1 | S3 bucket (+ versioning, encryption, lifecycle, policy, ownership, public-access block) | 1 | - | request + GB-month (every version) |
| 1 | IAM policies (loader, runtime-read) | 2 | - | free |
| 2 | DynamoDB tables (one with one GSI) | 6 | on-demand | request (read/write request units) + GB-month |
| 2 | IAM policy (runtime-state-write) | 1 | - | free |
| 3 | S3 Vectors bucket | 1 | - | GB-month |
| 3 | S3 Vectors indexes | 5 | dimension from variable | PUT per GB written, query per request + data processed, GB-month |
| 4 | Neptune cluster (storage, 1-day backup) | 1 | - | GB-month + I/O requests; backup beyond the free allowance |
| 4 | Neptune instance | 1 | `db.t3.medium` (or `db.t4g.medium`) | **instance-hour** |
| 4 | VPC, subnets (2), route table, associations (2), security groups (2 + default), rules (3), subnet group, S3 GATEWAY endpoint | - | - | free (ASSUMPTION for the gateway endpoint: no hourly or data charge) |
| 4 | IAM role (bulk loader) + inline policy | 1 | - | free |
| access: ssm | EC2 instance | 1 | `t4g.nano` | **instance-hour** |
| access: ssm | EBS root volume | 1 | gp3, the image's default size | **GB-month (pro rata)** |
| access: ssm | Interface endpoints (`ssm`, `ssmmessages`, `ec2messages`) | 3, one AZ each | - | **endpoint-hour per AZ** + per GB processed |
| access: ssm | IAM role + instance profile, security groups (2), rules (2) | - | - | free |
| access: public | internet gateway, default route, ingress rule | 1 each | - | free; data transfer out per GB; public IPv4 address-hour if charged (F3) |
| test roles | IAM roles + attachments | 2 + 2 | - | free |
| deadline stop (with Tier 4) | EventBridge Scheduler one-time schedules; IAM role | 1 (2 with the SSM host); 1 | - | per invocation: one or two in total, inside the documented free tier of 14,000,000 invocations per month; role free |
| budget | AWS Budgets budget | 1 | monthly, account-wide | free (documented: monitoring and notifications are free of charge; no action is authored) |

List rates on record for us-east-2 (rates file `pricing-20261128/rates.md`, read 2026-11-28 from
the public AWS Price List files; estimate inputs only, not measured cost, not a cap):

| Item | Rate |
|---|---|
| Neptune `db.t3.medium` (stack default) / `db.t4g.medium` | USD 0.098 / h; USD 0.0930 / h |
| Neptune Serverless | USD 0.1608 per NCU-hour, minimum capacity 1.0 NCU: at its minimum already dearer per hour than either burstable class |
| Neptune storage / I/O / backup beyond the free allowance | USD 0.10 per GB-month / USD 0.20 per million requests / USD 0.021 per GB-month |
| Interface VPC endpoint | USD 0.01 per endpoint-hour (each partial hour billed as a full hour) + USD 0.01 per GB: three endpoints = USD 0.03 / h |
| S3 gateway endpoint | no hourly or data charge |
| Public IPv4 address | USD 0.005 / h |
| Session Manager to EC2 | no additional charge |
| S3 Standard | PUT/LIST USD 0.005 per 1,000; GET USD 0.0004 per 1,000; storage USD 0.023 per GB-month |
| DynamoDB on-demand | USD 0.625 per million write units; USD 0.125 per million read units; storage first 25 GB-month free |
| S3 Vectors | storage USD 0.06 per GB-month; PUT USD 0.20 per GB; query USD 0.0025 per 1,000 plus byte fees |
| EC2 `t4g.nano`, EBS gp3 | **still missing** (preflight `--with-pricing`, or the pricing pages) |
| T-class CPU-credit surcharge on Neptune | UNKNOWN |

`db.t4g.medium` is the cheaper allowed class by list price; the default stays `db.t3.medium`
until the preflight shows which class is orderable for the chosen engine version (changing the
default is a one-line reviewed change, or `neptune_instance_class` in the var-file).

Hourly-billed (cost accrues while the resource EXISTS, used or not): the Neptune instance; with
`ssm_port_forward` the EC2 instance, its volume and the three interface endpoints. Everything
else is request- or storage-billed and costs next to nothing when idle and empty.
There is no NAT gateway in any mode.

Neptune sizing for the bounded test: one on-demand burstable instance (`db.t3.medium` default,
`db.t4g.medium` allowed and cheaper by list price), no replica. By the rates above, Serverless
at its 1.0 NCU minimum costs more per hour than either class, adds a capacity range to review,
and is not authored. A cluster can be stopped (round 2: AWS starts it again after seven days);
storage keeps billing while it is stopped, and whether a burstable cluster can be stopped is
open (F12). The only way to END the Neptune charges is to remove Tier 4.

Rates still NEEDED: EC2 `t4g.nano` hour and EBS gp3 GB-month in us-east-2
(`aws.amazon.com/ec2/pricing/on-demand/`, `aws.amazon.com/ebs/pricing/`, or the preflight with
`--with-pricing`); any T-class CPU-credit surcharge on Neptune.

Provisioning and teardown durations: UNKNOWN. Round 2 found no Neptune creation time; the
provider's create timeout of 90 minutes is a ceiling, not an estimate. The instance creation and
deletion are expected to be the slowest steps, and the hourly charge runs meanwhile: set
`neptune_stop_deadline_utc` with that margin.

## Offline tests

`tests/storage.tftest.hcl` (`terraform test`, mocked provider, 59 runs: 57 `plan`, and two
`apply` against the mock, which create nothing real: one for the `neptune-db` ARN form and the
bulk-load wiring, one for the policy each test role carries). Added in the fix round after the
closure review (21 runs): the test-role session length as a bounded variable (3600-14400);
every protection ON unless `allow_destroy = true`, whatever else is set, and released by that
variable alone without removing a resource; the deadline stop (absent without Tier 4, a one-time
UTC `at()` schedule calling `StopDBCluster` on this cluster, a second one for the SSM host, the
scheduler role's trust and its stop-only actions, a required and validated deadline); the budget
(off by default, human-supplied limit and address, four notifications, no SNS); the public
endpoint engine floor 1.4.6.0. Added in the completion round:
the exact-key listing probe scope of both policies (allowed under every readable area, denied
for raw/ and logs/ under runtime-read and for every prefix outside `<area>/runs/`, object scope
equal to listing scope, one plain `StringLike` condition and no other key); the bulk-load path
(role trust, role associated with the cluster, graph-only read scope, S3 gateway endpoint on the
route table of both subnets, egress to its prefix list, the two fallbacks); the two client
access modes and their validations (no `/0`, no range, no CIDR without the mode, no mode without
Tier 4); the test roles (off by default, single-principal trust, 1-hour sessions, right policy,
rejected root / wildcard / other-account principals); the `storage_live_config` output.
The earlier runs assert:
six tables with `pk`/`sk` and on-demand billing; the single GSI `bySucceededContent`
(`succeededContentKey`, no sort key, ALL) on runLedger; TTL `expiresAtEpochSeconds` on
entityLinkCache and querySessions and on no other table; exactly the five index names and the
four default non-filterable keys; public-access block and the TLS-only policy; versioning and
SSE; run-scoped S3 grants; Neptune and its network absent when disabled and private when enabled;
the loader policy's exact action list with no delete; the read-only policy's exact action list,
a strict subset of the loader's, with no write/delete action; the unattached runtime-state-write
policy; the cleanup tags; the teardown switch; the variable validations; the `s3:ListBucket`
conditions (plain `StringLike` on `s3:prefix`); the S3 gateway endpoint policy; the Neptune
security-group egress rule; bucket ownership controls; the lifecycle rule set.

Not covered by a mocked provider: that `default_tags` reach every resource, any service-side
behaviour, and IAM policy evaluation. Also not assertable with a mock, and checked by reading
only: that the VPC's default security group has NO rules (the resource declares no `ingress` /
`egress` block; those attributes are provider-computed), that no security group has an inline
rule, and that no lifecycle `expiration` carries `days` / `date`. Those need the human's real
plan and the bounded test.

## Limitations

- **`s3:ListBucket` is prefix-strict (kept by decision of the completion round).** A listing
  without a prefix, or with an empty prefix, is DENIED for both principals; the core port allows
  an empty prefix, which is denied here by design. A missing key is expected to answer 403
  (UNVERIFIED); the adapter's exact-key listing probe decides "absent"
  ("S3 listing scope and missing objects"). Until that adapter change is in the tree, a
  missing-key read surfaces as an access error.
- **The client access path and the test roles are authored and mock-tested only.** Nothing was
  planned against AWS. The OPEN FACTS table lists what must be read first.
- **The mocked tests evaluate policy TEXT, not IAM.** The exact-key probe assertions emulate
  `StringLike` for `<literal>*` patterns; they say nothing about how S3 answers.
- **Provider lock is single-platform.** `.terraform.lock.hcl` holds one `h1:` hash, for
  `linux_amd64`. A human on another platform must run `terraform providers lock` for that
  platform (it contacts the registry) before `init`.
- **Bulk-load values with a backslash or `;` are unverified.** The first live bulk load must
  check String values containing a backslash or `;` (2 Work values and 4 AFFILIATED_WITH edge
  `record` values in the J5 sample): how the Neptune loader handles them is not verified.
- **The loader policy has no delete action**, so a test cannot remove what it wrote; cleanup is
  the teardown above.
- **Tier 4 has no client path by default** ("Reaching Neptune": choose `neptune_client_access`).

## UNVERIFIED (to check at the human's plan or first bounded test)

Documented per the orchestrator's fact sheet of 2026-11-28 (`aws-docs-facts-20261128.md`; an
unreviewed record, not re-read by infra-engineer) and therefore no longer listed below: the
S3 Vectors limits and immutability rules; the `neptune-db` action names and the existence of the
`neptune-db:QueryLanguage` condition key; that QueryVectors with a filter or `returnMetadata` also
needs `s3vectors:GetVectors`; that the bulk loader needs an S3 gateway endpoint and an IAM role.

- S3 Vectors: tag support on vector buckets and indexes; provider `force_destroy` behaviour;
  whether the provider exposes the index mode (not under `index_mode` / `default_index_mode` in
  6.74.0); the actual mode a new bucket gets.
- IAM: the VALUE `OpenCypher` of `neptune-db:QueryLanguage`; the `neptune-db` resource ARN form;
  the `s3vectors` index ARN form and the exact action name `s3vectors:GetIndex`.
- Neptune bulk-loader role: the trust policy details (the fact sheet marks them NOT FOUND), and
  whether the loader makes bucket-level S3 calls (OPEN FACT F8; two fallback switches exist).
- Plain `StringLike` on `s3:prefix` for `s3:ListBucket`: whether a GET/HEAD of a missing key then
  answers 403 instead of 404, and that an exact-key `ListObjectsV2` is then allowed
  ("S3 listing scope and missing objects").
- Client access path: every item of the OPEN FACTS table (F1 to F7, F9).
- Test roles: that the trusted principal ARN form matches the human's sign-in method, and the
  handoff commands.
- The teardown verification commands and the "not removed by destroy" table.
- Neptune: that the service sends `aws:SourceAccount` when assuming the bulk-loader role; whether
  the loader's S3 traffic needs the security-group egress rule to the S3 prefix list; the engine
  version and the availability of `db.t3.medium` in us-east-2; start-up and deletion times.
- S3 lifecycle: that an empty `filter {}` means the whole bucket (same form as the accepted root).
- The local backend's partial `path` configuration for the installed Terraform version.
- All prices. Cost figures are estimates from list prices, not caps.
