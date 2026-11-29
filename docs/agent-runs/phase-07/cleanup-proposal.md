# Phase 7 - Remaining cleanup proposal (DRAFT, outside the repository)

**Status: PROPOSAL by the main orchestrator session, 2026-11-29. Nothing in it is prepared as a runnable command
yet, nothing has been executed, and nothing is authorized. Every step is a human decision, a human-run plan that
is reviewed, and a human-run apply. Deleting data and changing protections are human-approval items under the
project constitution.**

## 0. Human ruling of 2026-11-29 (verbatim) and what it means for this proposal
> Retain the stopped graph and other resources for the handoff pending a separate cleanup decision; no restart or
> deletion is authorized.

Earlier in the same session: "Before proposing deletion of Tier 4, consult the actual Phase 8 work order and explain
whether it needs this loaded graph. Make the snapshot/preservation choice explicit; stopping has not authorized
deletion."
- **Nothing below is proposed for execution now.** Sections 3 and 4 are options for the separate, later decision.
- **The Phase 8 work order, consulted** (course README archived at
  `/home/logan/scholarchain-evidence/p3-final-2026-11-08/course/README.md`, sha256 `6a0eddad…2695` verified; Phase 8
  "create embeddings and populate S3 Vectors", work order lines 1447-1472, gate lines 1475-1482; path supplied by
  the human). What it asks for: an embedding work queue; vector write batches through the S3 Vectors API;
  authoritative text and generated profile documents in ordinary S3; compact vector metadata; skipping unchanged
  text by content hash and model version; failures and retry counts in RunLedger; rendering templates, chunking,
  embedding model versioning, retrieval smoke tests and a semantic-context format; the five named indexes; local
  contract tests and "a bounded AWS ingestion of at least 10,000 vectors or an instructor-approved smaller corpus".
  **Does Phase 8 need the loaded Neptune graph? By the work order's text: no.** It names S3, S3 Vectors and
  RunLedger (DynamoDB); it does not name Neptune or any graph query. Its one gate item that touches the graph -
  "Exact counts, shortest paths, components, and bridge metrics come from graph or metric stores, not vector
  similarity" - says "graph OR metric stores"; the metric store (the DynamoDB researcher-metrics table, 73,500
  items) is in Tier 2. What Phase 8 DOES need from the retained resources: Tier 1 (the 18,153 texts and the vector
  inputs the load stored), Tier 2 (RunLedger, metric cache) and Tier 3 - with one catch: the five existing indexes
  have dimension 8, which is immutable, so a real embedding model needs replaced or new indexes (a Terraform change
  and a human apply).
  **The phase that needs a graph is Phase 9** ("implement the runtime collaboration-analysis agents": its purpose
  names "deterministic graph retrieval, path and community analysis", and its planner selects "allowlisted graph
  and vector operations"). This session read only the opening of the Phase 9 work order (README lines 1484 onward),
  not all of it, and does not know whether Phase 9 requires a live Neptune cluster or can be met with local stores.
  So: keeping the stopped cluster through Phase 8 serves Phase 9 at the earliest, at about USD 0.72 per day plus a
  forced restart every seven days.
- **Preservation choices (explicit):**
  | Choice | Keeps | Cost / effort | Risk |
  |---|---|---|---|
  | P1 keep the stopped cluster (current state) | the loaded graph as it is | about USD 0.72 per day (endpoints) plus cents | **AWS starts the cluster again by itself seven days after the stop, i.e. on or about 2026-12-06T02:49Z; the instance then bills (about USD 2.2 per day) until someone stops it again.** Re-stopping is a human action; "no restart" cannot be guaranteed by leaving it alone |
  | P2 manual cluster snapshot, then remove Tier 4 later | the graph as a snapshot | snapshot storage (list rate USD 0.021 per GB-month beyond the free allowance; the data is well under 1 GB); restoring needs a Terraform change (the stack has no restore-from-snapshot input) | restore path unbuilt and untested |
  | P3 no snapshot; rely on re-loading | everything needed to rebuild the graph already exists outside the cluster: the 15 CSV files and the bulk-load manifest in S3 (`graph/runs/run-23af5b4f-…/neptune/`), the exchange artifact locally, the loader | a new cluster plus one bulk-load submission (the first submission took minutes inside a 63-minute load; a re-submission to a NEW cluster starts a new journal) | re-load of prepared files into a fresh cluster is the first-load path already shown once; not a replay test |
  The stack's current setting takes NO final snapshot when the cluster is deleted (`neptune_skip_final_snapshot = true`).
- **The one time-bound item under the current ruling:** before 2026-12-06 the human needs to either stop the cluster
  again when AWS restarts it, or have made the cleanup decision.

## 1. What exists now (account 179571681911, us-east-2, stack `p7-storage-test`)
| Group | Resources | Bills while stopped? |
|---|---|---|
| Tier 4 compute | Neptune cluster `scholarchain-p7-storage-test` + instance (db.t4g.medium); SSM host `i-058aa17bc71e61225` (t4g.nano) | instance and host: NO once confirmed stopped. **Neptune restarts a stopped cluster by itself after seven days** (documented) and the instance then bills again (about USD 2.2 per day) |
| Tier 4 always-on | three interface VPC endpoints; the host's gp3 volume; Neptune cluster storage and its automated backup | **YES: about USD 0.72 per day for the endpoints** (list rate USD 0.01 per endpoint-hour), plus cents for the volume and storage |
| Tier 4 free | VPC, subnets, route table, security groups, S3 gateway endpoint, bulk-loader / deadline-stop / host roles, two one-time schedules | no |
| Tiers 1-3 | S3 bucket (versioned), six on-demand DynamoDB tables, S3 Vectors bucket + five indexes, three IAM policies, two test roles | storage only: about 0.6 GB in S3 (USD 0.023 per GB-month), 73,507 small items in DynamoDB (first 25 GB free), 10 tiny vectors: cents per month |
The human's manual stop of 2026-11-29T02:43Z was CONFIRMED by read-back at 02:49:43Z (cluster and host both `stopped`; evidence `p7-neptune-manual-stop-20261129T024320Z-AlJnh2`); the scheduled stop of 2026-11-29T07:59:08Z is thereby pre-empted and stays unverified; the two
schedules still exist and will fire once at that time against already stopped resources (expected to be a no-op or
a failed call; either is harmless; unverified).

## 2. Test data left behind (nothing deletes it; the test roles cannot delete)
| Store | Data | Identified by |
|---|---|---|
| S3 `reports/` | 6 fixture objects | `reports/runs/run-08aaa0ae-469b-4ba3-b4b7-b82830863527/live-it/` |
| S3 `graph/` | 2 fixture CSV objects; a refused write attempt | `graph/runs/run-92d7c489-499f-4437-964a-44e7bef5b781/live-it/` |
| S3, four areas | the J5 load: 24 + 16 + 18,156 + 3 objects (about 613 MB) and the submission journal | `<area>/runs/run-23af5b4f-6e99-4088-8b9a-0c7e365ff600/`; journal under `graph/runs/run-90041c77-fe61-4ebf-9202-d0be0a195e4f/neptune/submission/` |
| DynamoDB | 5 fixture items (two with a 10-minute TTL, already expired or expiring); the load's 13 ledger entries, 46 registry records, 73,500 metric items | fixture inventory in `p7-storage-fixtures01-…/cleanup-inventory.txt`; load run id above; metric partitions keyed by source export run `run-6cb0853e-…` |
| S3 Vectors | 10 `SYNTHETIC-TEST-ONLY` vectors in `researcher-profile-v1` | keys in the fixture inventory |
| Neptune | the J5 graph: 72,615 vertices, 126,375 edges | removed with the cluster |
All of it is test data of a scratch candidate. Whether to keep any of it for Phase 8 (the loaded texts and metric
items are exactly what a retrieval phase would read) is the main question of section 4.

## 3. Options
**Option A - remove Tier 4 only, keep Tiers 1-3 and their data (the orchestrator's lean, given that the Phase 8 work order does not use the graph; NOT proposed for execution - the human's ruling retains everything for now).** Ends every
hourly and daily charge; keeps the bucket, tables, vector indexes, test roles and the loaded S3 / DynamoDB data
for Phase 8; the graph is lost with the cluster and can be reloaded from the kept artifact (63 minutes, about
USD 0.25 plus cluster time) when a cluster is needed again.
Three reviewed applies, because the stack has ONE release switch (`allow_destroy`) that also lowers the protections
of the tables and buckets:
1. Start the stopped cluster and wait for `available` (a stopped cluster cannot be removed; documented). This
   restarts instance billing until step 3 completes.
2. Apply A: `allow_destroy = true`, nothing else. Expected plan: in-place updates only (cluster and six tables:
   deletion protection off; both buckets: force-destroy on); no change on the Neptune instance; 0 destroys.
3. Apply B: `enable_neptune = false`, `neptune_client_access = "none"`, `neptune_stop_deadline_utc` unset (and
   `test_role_max_session_seconds = 3600`, since the 4-hour value is unusable with this sign-in). Expected plan:
   33 destroys (exactly the Tier 4 addresses of apply 02), 4 updates back; NO destroy of any bucket, table, vector
   resource, policy or test role. A scope guard like plan 01's should enforce that list.
4. Apply C: `allow_destroy = false`. Expected plan: in-place updates restoring every protection; 0 destroys.
5. Verify: read-only preflight (Neptune, VPC, endpoint, instance, schedule checks back to "none found"; bucket,
   tables, vector bucket, roles, policies still present); a no-change plan; remove the hosts-file line; read the
   cost console the next day.
Between applies A and C the tables and buckets are less protected, although no plan deletes them. Keep that
window short (three applies in one sitting). Deletion times are undocumented; Terraform's ceiling is 90 minutes for
the instance.

**Option B - full teardown.** As A, but apply B is a destroy of the whole stack: every bucket object and version,
all table data, vectors and roles are deleted. Irreversible data destruction of the test data; the evidence folders
and the exchange artifact stay on the local machine. Phase 8 would start by re-creating Tiers 1-3 and re-loading.

**Option C - keep Tier 4 stopped for a short time.** Only sensible if more Neptune testing is planned within days:
costs about USD 0.72 per day and needs a manual stop again before day seven, or the cluster restarts and bills.

**Option D - a Neptune-only protection switch.** A change to the Terraform stack (infra-engineer, code review,
new candidate identity) so that removing Tier 4 never touches the other protections. Cleaner for later phases; not
needed to clean up now.

## 4. Decisions requested (all BLANK)
| # | Decision | Orchestrator's note | Answer |
|---|---|---|---|
| K1 | Option A, B, C or D-then-A | A: ends the charges, keeps what Phase 8 can use | ______ |
| K2 | When: before or after Phase 7 adoption | independent of adoption (the stack copy and state are in the plan-01 evidence folder); every day of delay costs about USD 0.72 | ______ |
| K3 | Keep or delete the fixture data and the J5 test data in Tiers 1-3 | deleting needs a principal with delete permission (not the test roles) and is data destruction | ______ |
| K4 | Who prepares the three plan-only / apply helpers | the orchestrator can prepare and have them reviewed, as for plan 01, or the human's own helper | ______ |
| K5 | The two unused bulk-loader fallback variables and the unused 4-hour session limit | remove in a later infra change, or leave | ______ |

## 5. Not part of cleanup
The Terraform state folder (keep until the last resource is gone); all evidence folders; the Phase 6 archive; the
repository (no cleanup step touches it).
