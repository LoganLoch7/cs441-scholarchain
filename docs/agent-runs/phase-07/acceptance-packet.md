# Phase 7 - Final acceptance packet (DRAFT for the human architect's decision; outside the repository)

**Status: consolidated by the main orchestrator session, 2026-11-29. It gathers what the human ruled and approved
during the session, what was observed, and what the candidate is. After it was first drafted the human gave their
decision (section 7, verbatim): ACCEPT WITH RECORDED DEVIATIONS for checkpoint 08, conditional on the final
identity proof and the reviewed adoption packet. The commit, the record commit, the push and any cleanup remain
the human's own separate steps. Quotations are the human's words as given in the session; the contemporaneous
source is `../reports/00-running-log.md`.**

## 1. The candidate and the proof that binds the evidence to it
- **Base:** `main` at `75fccfd767d666ee04f35c86dded4b2afa9edf29` (record commit on accepted Phase 6 `bd25f88…`).
- **Candidate:** 133 paths (5 modified, 128 new; no executable file, no symlink) under `modules/core/**`,
  `modules/storage/**`, the converter files under `modules/spark/**`, and `infra/terraform/**`.
- **Complete manifest:** `../adoption/candidate-manifest.tsv` (sha256 `1635fc3d…1c13`): for every path its git
  status, file mode, git blob id and SHA-256. Every one of the 133 files is byte-identical to its copy in the
  frozen checkpoint `../backups/ckpt-08-frozen-candidate` (checksum-manifest sha256 `464261d1…e976`).
- **Tree identity:** base + exactly the manifest = git tree `8a8c735c0b708178e6aa7968d0f005af9ba23048` (computed in
  a throwaway clone; the adoption helper refuses any other tree).
- **Why no further run is needed to bind the evidence** (human direction: "Use complete unchanged-tree proof to
  bind the existing dry-run, full-check and live evidence to adoption; do not add another dry run merely to change
  the commit label"):
  | Evidence | What it ran on | Link to the manifest |
  |---|---|---|
  | Full check 02 (`sbt check` PASSED) | the working tree frozen as ckpt-08; after the run the status list and the core, storage and converter sources were compared with ckpt-08: identical | manifest == ckpt-08, path by path |
  | Local J5 dry run 3 (`run-6967e44c-…`) | the final-round Scala code, before the Markdown-only touch-up of two storage documents (no `.scala` file changed after it) | same Scala sources as ckpt-08; the two later Markdown edits are documentation |
  | Fixture suites and the J5 live load | each runner refused to start unless HEAD, the complete status list and the core and storage source trees equalled ckpt-08 | same; the Spark converter and Terraform files were covered by the status list (names) and, for Terraform, by the pinned stack copy the plans were made from |
  | Terraform plan / apply | the 14 stack files pinned by SHA-256 from the working tree (= ckpt-08) | same files, same hashes |
  The dry-run, conversion and live figures were produced from an uncommitted tree at `75fccfd`; the label
  "dirty tree" in those records stays true. What changes at adoption is only that the identical content gets a
  commit id.
- Not covered by this proof (and not part of the candidate): git-ignored build output; the operator scripts under
  `../cloud-packet/**`; the evidence folders.

## 2. What was validated (observations; not acceptance)
| Layer | Result | Where |
|---|---|---|
| Definition of done | `sbt check` PASSED on the candidate: 3,136 tests, 0 failed, 0 errors, 58 skipped; ledger, module-graph and formatter checks green | addendum section 6 |
| Independent review | "APPROVE WITH NAMED NON-BLOCKING NOTES" for the whole candidate; N1-N9 and D1-D7 closed | `../reports/16-review-07-closure.md` |
| Terraform (offline) | fmt, validate, 59 mocked tests | addendum section 3 |
| Terraform (real) | Tiers 1-3 + test roles: 26 added; Tier 4: 33 added, 4 changed; a no-change plan after apply 01; Tier 4 verified read-only | evidence-index.md |
| Adapters live, single store | S3LiveIT 4/4, DynamoLiveIT 5/5, VectorsLiveIT 5/5, NeptuneLiveIT 6/6 | evidence-index.md |
| **End-to-end live load** | J5 artifact into S3 + DynamoDB + Neptune: PASSED in one run (63 min, 91,858 requests); read-back equals the local dry run in every compared count | addendum section 8 |
| Shutdown | cluster and access host confirmed stopped 2026-11-29T02:49:43Z | addendum section 9 |

## 3. Limits that the human should have in front of them when deciding
1. **First load, not replay.** The live evidence is one successful FIRST load into empty targets. Idempotent
   reload, step skipping, redo of a partial step, the resume decisions and the "never submit twice" rule are
   proven only locally (in-memory stores and emulators, inside `sbt check`) and by code review; the bulk loader's
   behaviour for existing ids was not tested (addendum section 9 has the table).
2. The data is a four-window REAL_SAMPLE **scratch candidate**; what is loaded is test data, not accepted data.
3. No embeddings exist; nothing of the load is in S3 Vectors; index dimension 8 is a synthetic test value.
4. The read-back compares counts; no property value, text or metric row was independently checked.
5. DERIVED_FROM is not built; topics are empty; `topic-institution-summary-v1` has no source;
   `paper-abstract-v1` holds generated summaries, not abstracts.
6. Not exercised against AWS: the adapter's 403 exact-key probe (S3 answered 404); the scheduled stop.
7. The live runs depended on operator tooling outside the repository (runners, a credential broker); it is
   reviewed but not part of the candidate and has no owning agent.
8. Named deferred minors of the closure review; Terraform security scan not run; MCP tool-name probe open.
9. Process deviations and 15 hook blocks are recorded in deviations.md; none is authorized by this packet.

## 4. Rulings and directions the human gave during the session (consolidated)
| When | Subject | The human's words (essentials) |
|---|---|---|
| Message 2 | scope of the local implementation | nine decisions: additive converter, core ports and AWS support with fake credentials; Neptune bulk-loader CSV, windows not folded, no fabricated vertices; all five DynamoDB stores plus a justified metric cache; five vector indexes with synthetic vectors; OpenSearch out of scope; offline Terraform; "Do not mark cross-store integration evidence satisfied by an S3-only test." |
| Message 3 | hook block HB-6 | one corrected checkpoint backup with literal absolute paths; "If another hook blocks it, stop and report rather than switching tools." |
| Message 4 | premature check (DEV-4) | "Treat this as a premature, non-acceptance run"; "Run the intended full check only after the integrated candidate is ready, reviewed, backed up and held unchanged." |
| Message 5 | completion round | gated live path; "Never treat arbitrary AccessDenied as NotFound."; "REAL_SAMPLE is data scope, not a dataset identifier"; "Prefer a minimal, evidence-backed RESOLVES_TO representation ... Do not ... fabricate missing DERIVED_FROM source records."; summaries may use `paper-abstract-v1` "only with explicit WORK_SUMMARY metadata and documentation that these are not actual abstracts"; "Keep the empty topic/institution-summary source limitation explicit"; "Allow bounded, credential-free loopback HTTP tests."; "Preserve process deviations without retroactive authorization."; "Defer only specifically named nonblocking minors"; "Do not repeat runs merely to replace a dirty-tree label with a commit hash" |
| In session | HB-12 / HB-13 | "Yes, use Edit/Write" |
| In session | HB-14 | "Yes, literal paths" |
| Message 6 | before the cloud packet | resolve credential lifetime, deletion-protection release, regional costs and enforceable controls; preflight first; "Present resource creation, paid tests and cleanup separately for approval." |
| Verify 01 | drift entries | "The wrapper's blanket drift rejection was too strict." (accepted in substance; the failed wrapper result preserved) |
| Neptune packet | scheduler spelling; hook block HB-15 | "Don't change the current spelling speculatively."; "Keep the blocked documentation command unrun and preserve the hook-block record. Prose and official links are sufficient; do not work around the hook." |
| Neptune packet | corrections | step 02 must distinguish confirmed absence from failed reads and compare schedule target, parsed input and role; step 08 must distinguish accepted / pending / confirmed / unknown: "don't treat exit 0 alone as proof that billing resources stopped." |
| After the session-limit failure | credential broker | "prepare and independently review an operator-only fix using the frozen loader's existing ContainerCredentialsProvider ... Never give the loader administrator credentials ... Do not change the frozen Scala source or permissions" |
| This message | acceptance packet | first load vs replay; shutdown evidence only after the stop; unchanged-tree proof, no extra dry run; a reviewed, hash-checked adoption helper; consult the Phase 8 work order before proposing deletion of Tier 4; "stopping has not authorized deletion." |

## 5. Approvals the human gave for single executions (each run by the human)
| Action | The human's approval (essentials) | Result |
|---|---|---|
| Read-only preflight | run by the human with their own wrapper | exit 0 after sign-in |
| Plan 01 (plan only) | run by the human | 26 to add |
| Apply 01 (Tiers 1-3 + test roles) | the human's own reviewed script; typed `CREATE-P7-TIERS123` | 26 added |
| Fixtures 01 | "I approve one execution of fixtures 01 at runner SHA-256 e7491086… ... Stop on the first failure. No automatic rerun, Neptune, J5 load, cleanup or ratification is authorized by this approval." | 14 of 14 tests |
| Plan 02 (Tier 4, plan only) | the human's own helper; "This is not approval to create resources or run Neptune/J5 tests." | 33 creates, 4 updates |
| Apply 02 (Tier 4) | run at the reviewed hash; typed `CREATE-P7-NEPTUNE-TIER4` | 33 added, 4 changed |
| NeptuneLiveIT | run at the reviewed hash | 6 of 6 |
| Reset of the fixture cluster | "I will approve the concrete reset separately"; run with typed `DELETE-ALL-DATA-IN-scholarchain-p7-storage-test` | verified empty |
| J5 live load (brokered) | "I approve one run of the reviewed brokered J5 load at runner hash 0b1e88f0… within the stated write scope and bounds. I will run it myself. No automatic retry or reset." | PASSED |
| Manual shutdown | "Proceed with manual shutdown now; leave the scheduled stop unverified."; typed `STOP-P7-NEPTUNE` | confirmed |
Standing throughout: "No commit, push or ratification is authorized"; no agent made an AWS call or held a
credential; "Acceptance and adoption remain pending my final decision."

## 6. What remained for the human to decide when this packet was drafted
1. **Acceptance** of Phase 7 - since decided, see section 7.
2. **Adoption:** `../adoption/adopt-phase-07.sh` (one local commit of exactly the manifest; expected tree
   `8a8c735c…3048`; no push) once its independent review is in and the human has decided; then the human's own
   record commit under `docs/agent-runs/phase-07/` and the push. `adoption-commands.md` describes the sequence.
3. **Cleanup and preservation of Tier 4** (`cleanup-proposal.md`). The orchestrator has NOT seen the Phase 8 work
   order and therefore cannot say whether Phase 8 needs the loaded graph; no deletion is proposed until the human
   supplies it or decides. Until then the stopped tier costs about USD 0.72 per day and the cluster restarts by
   itself on or about 2026-12-06.

## 7. The human's decision (2026-11-29 about 02:50 UTC; verbatim)
> My decision is ACCEPT WITH RECORDED DEVIATIONS for checkpoint 08, conditional on the final identity proof and
> reviewed adoption packet.
> Rely on full check 02, the closure review, the four live fixture suites, the successful brokered J5 load, both
> read-back verifications, and confirmed manual shutdown. Do not repeat tests merely to replace the dirty-tree label
> with a commit hash.
> Preserve the limitations: DERIVED_FROM remains unimplemented; live reload/idempotency is untested; read-back
> checked counts rather than all content; generated work summaries are not abstracts; topics and topic/institution
> summaries lack source data; real embeddings belong to Phase 8. Disclosure does not waive a course requirement.
> Keep the frozen candidate unchanged, including the Terraform lock file, reviewed sourceDataset rule and strict
> defaults. Leave unused fallback switches disabled. Carry the named nonblocking review findings and historical
> documentation paths as explicit follow-ups. Record process deviations without retroactive approval.
> Keep the operator tooling outside the candidate as preserved evidence. Retain the stopped graph and other
> resources for the handoff pending a separate cleanup decision; no restart or deletion is authorized.
> Finish rehearsing and independently reviewing the adoption helper. Prepare the exact human-run commands for the
> phase commit and completed acceptance records. Push remains a separate step. Prepare the fresh Phase 8 prompt
> against the resulting accepted commit.

**How the two conditions were met.**
- *Final identity proof:* the complete manifest of section 1 (133 of 133 paths byte-identical to checkpoint 08; tree
  `8a8c735c0b708178e6aa7968d0f005af9ba23048`). Supporting observations of 2026-11-29: no candidate source or
  resource file has a modification time later than the log of local dry run 3, and no candidate file at all has one
  later than the start of full check 02 (file-time checks on the working tree); full check 02's own evidence
  records the post-run comparison with checkpoint 08 (`../evidence/full-check-02/`, running log).
- *Reviewed adoption packet:* two human-run helpers, `../adoption/adopt-phase-07.sh` (the phase commit of exactly the
  manifest; expected tree pinned) and `../adoption/record-phase-07.sh` (the record commit of these files). Both were
  rehearsed in a throwaway clone and reviewed by code-reviewer at their final hashes: the adoption helper "SAFE TO
  PRESENT" with no required fix; the record helper after three required fixes (copied files checked against their
  pinned hashes; exact post-commit path comparison without a pipeline; a pinned tree checked after the commit). The
  reviewer spot-checked 33 manifest rows against checkpoint 08 and matched the full path set; it could not itself
  compute the helper hashes or the pinned tree id. The final hashes are in the running log and in the human's commands.

