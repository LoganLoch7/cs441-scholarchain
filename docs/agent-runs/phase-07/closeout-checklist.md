# Phase 7 - Closeout checklist (DRAFT, outside the repository)

**Status: prepared by the main orchestrator session, 2026-11-29, while the human's approved J5 live load was
running. A checklist, not a record: nothing here is an acceptance. Every cloud step is the human's own decision and
is run in the human's terminal. "Done" below means observed in evidence the orchestrator read; boxes that are open
are open.**

`P` = `/home/logan/scholarchain-recovery/p7-2026-11-28`; `E` = `/home/logan/scholarchain-evidence`;
`N` = `P/cloud-packet/neptune-01`.

## A. Local candidate (no cloud)
- [x] Frozen candidate ckpt-08 (checksum-manifest sha256 `464261d1…e976`); working tree identical to it (re-checked
      by every runner before each suite).
- [x] Full check 02: `sbt check` PASSED on ckpt-08 (3,136 tests, 0 failed, 58 skipped). `P/evidence/full-check-02/`.
- [x] Closure review 07 / 07b / 07c: "APPROVE WITH NAMED NON-BLOCKING NOTES". `P/reports/16-review-07-closure.md`.
- [x] Local J5 dry run 3 (`run-6967e44c-…`), dirty tree at 75fccfd.
- [ ] No source change since ckpt-08. (If any becomes necessary: new freeze, review and full check.)

## B. Cloud steps observed so far (all human-run)
| Step | Result | Evidence under `E` |
|---|---|---|
| Preflight (read-only) | exit 0 | `p7-preflight-setup-20261128T210535Z-jb11G0` |
| Plan 01 / apply 01 (Tiers 1-3 + test roles) | 26 added | `p7-storage-plan01-20261128T233224Z-x9Xey0` (+ `apply-01/`; holds the Terraform state) |
| Verify 01 + completion | no changes; presence checks fire | `p7-storage-verify01-…f8CJs8`, `…-completion-…esmWcA` |
| Fixtures 01: S3LiveIT 4/4, DynamoLiveIT 5/5, VectorsLiveIT 5/5 | exit 0 | `p7-storage-fixtures01-20261128T235301Z-FR3Rm3` |
| Plan 02 (human's helper) / apply 02 (Tier 4) | 33 added, 4 changed | `p7-storage-neptune-plan02-…zriJH9`, `p7-neptune-apply02-20261129T002922Z-v1NvWc` |
| Verify Tier 4 (step 02) | all passed, nothing unknown | `p7-neptune-verify02-20261129T004831Z-k4ADR4` |
| Tunnel + probes (steps 03, 04) | empty cluster, healthy writer | `p7-neptune-probe-20261129T005335Z-XNPkCz` |
| NeptuneLiveIT (step 05) | 6/6; loader job LOAD_COMPLETED | `p7-neptune-fixture-20261129T005751Z-2locnG` |
| Reset of the fixture cluster (step 06) | 35 vertices / 28 edges -> verified empty | `p7-neptune-reset-20261129T010050Z-wv9ogm` |
| J5 load, first launch (step 07, 4-hour session) | exit 1 BEFORE any load request (role-chaining limit) | `p7-j5-live-load-20261129T010527Z-uzJSFQ`; diagnostic `p7-j5-session-diagnostic-20261129T010906Z-iLQpfk` |
| **J5 load with the credential broker (step 07b)** | **started 2026-11-29T01:24Z; RESULT PENDING** | `p7-j5-live-load-20261129T012403Z-KrWpmZ` |

## C. After the J5 load ends
- [ ] Read the runner's last lines and `results.txt`. PASSED needs: sbt exit 0, 1 test passed, 0 skipped, a
      LIVE-REPORT line, no credential-like value in the logs.
- [ ] If it FAILED: do not rerun. Read the failure code in the LIVE-REPORT lines; send the output for review. A
      resume is a new, separately approved command (`--continue`, or a resume flag only for
      `BULK_LOAD_OUTCOME_UNKNOWN`).
- [ ] If it PASSED: run the read-only probe (step 04, hash `3e330709…46a6`) with
      `--expect-nodes=72615 --expect-edges=126375`.
- [ ] Run the read-only result verification (step 09) once it is reviewed: per-label counts, the loader job's
      status, S3 object counts per run prefix, DynamoDB item counts.
- [ ] Record the load run id, the loader job id, duration and requests sent (LIVE-WROTE line).
- [ ] State plainly what the result is and is not: one end-to-end load of a four-window REAL_SAMPLE scratch
      candidate into S3 + DynamoDB + Neptune; no embeddings and nothing in S3 Vectors; DERIVED_FROM not built;
      topics empty; the graph content is not independently validated beyond counts and the loader's own checks.

## D. Stop the hourly resources (the fixed deadline stays 2026-11-29T07:59:08Z)
The scheduled stop is an UNVERIFIED backstop. The reliable path is by hand, as soon as the tests are done:
- [ ] Close the tunnel (Ctrl-C in the second terminal).
- [ ] Manual stop, typed confirmation `STOP-P7-NEPTUNE`, with read-back for up to 15 minutes:
      `bash N/08-manual-stop.sh` (hash `4b03dd03e186d59eb7ee68ee6398254edd9cce59e6f8c6fc672e29adfcc92d87`).
      Exit 0 only when both the cluster and the host are confirmed stopped; 4 = not yet confirmed; 1 = refused or
      unknown.
- [ ] If the manual stop is not run before the deadline: after 07:59:08Z run
      `bash N/08-manual-stop.sh --status-only` to see whether the schedule worked, and record the answer either
      way (it settles whether `neptune` is an accepted scheduler target name).
- [ ] Stopped is not removed: the three interface endpoints (about USD 0.72/day), the host's volume and cluster
      storage keep billing, and Neptune restarts a stopped cluster after seven days.

## E. Cleanup (each step a separate plan, review and approval; nothing prepared as a command yet)
- [ ] Decide scope: remove only Tier 4 now (keep Tiers 1-3 for later phases) or tear down everything.
- [ ] Tier-4-only removal = three applies around the single `allow_destroy` switch: release (in-place only) ->
      remove Tier 4 (33 destroys, 4 updates back) -> re-protect. A stopped cluster must be started first.
- [ ] Data left by the tests (nothing deletes it; the test roles cannot): fixture objects, items and vectors
      (inventories in the fixtures-01 and Neptune-fixture evidence); the J5 load's four S3 run prefixes, its ledger
      and registry partitions, 73,500 researcher-metrics items; partial objects of any interrupted run. Bucket
      versioning keeps deleted versions for 7 days (lifecycle).
- [ ] After any teardown: read-only preflight again (all "exists" checks back to "none found" for what was
      removed), a no-change plan, remove the hosts-file line, read the cost console the next day.
- [ ] Keep the Terraform state folder until the last resource is gone.

## F. Records and adoption (no commit, push or ratification is authorized)
- [ ] Update the drafts in `P/gate-drafts/` with the final cloud results: `10-completion-round-addendum.md`
      (section 7), `cloud-test-proposal.md` (progress table), `deviations.md` (add HB-15; the wrong "non-chained
      caller" conclusion; the assume-role error text that was discarded; the hooks-and-tools notes of the cloud
      steps), `human-gate.md` (questions answered in session are to be recorded by the human).
- [ ] Re-cite the J5 figures in the checked-in docs after adoption (review N6 / 04 A8).
- [ ] Human fills `human-gate.md`; adoption per `adoption-commands.md` (phase commit, record commit, push) only on
      the human's decision. The candidate to adopt is ckpt-08; the cloud packet, the broker and all runner scripts
      are outside the repository and are not part of it.
- [ ] Decide what to do with the operator tooling in `P/cloud-packet/` (keep as evidence only, or route a
      reviewed version into the repository through the owning agents in a later phase).

## G. Open items that the cloud run does not close
DERIVED_FROM gap; no embeddings (Phase 8); `topic-institution-summary-v1` without a source; the adapter's 403
exact-key probe never exercised against AWS (S3 answered 404); reload behaviour of the bulk loader for existing ids
(not tested by design); the deferred named minors of the closure review; Terraform security scan not run; MCP
tool-name probe open; the two bulk-loader fallback switches (unused; human decision); the three optional
hardenings of the broker and runner offered by the reviewer (not applied).
