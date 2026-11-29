# Review 07 - final coverage/closure review (code-reviewer, 2026-11-28) - condensed by the orchestrator

Scope: whole uncommitted Phase 7 candidate after completion round 2 (before the N-fix round), reviews 01-06, gate
drafts, both fact sheets, round-2 focused logs. Reviewer read the current tree (list of files read in full is in the
session report). Read-only; files written: NONE.

## Verdict
**APPROVE WITH NAMED NON-BLOCKING NOTES.** "The final implementation satisfies the gate item 'the reviewer approves
schema and failure-handling behavior' for everything that can be established without AWS. No finding is blocking for
the Phase 7 gate."
Conditions: (1) full `sbt check` had not run on the changed tree - a failure reopens the approval; (2) N1, N2, N3 to
be closed or explicitly accepted by the human before any live load is authorized (N1 rated non-blocking by the
reviewer's judgement; "the human may rate it differently").

## Gate items
| Gate item | Status |
|---|---|
| Long text not in vector metadata | met |
| Neptune ids match Spark output ids | met locally only |
| COAUTHORED_WITH traceable to evidence | met locally only |
| DynamoDB keys support access patterns | met locally only (not re-read this round) |
| Loaders idempotent | met locally only |
| AWS integration tests bounded and separately enabled | met by reading; never executed |
| Reviewer approves schema and failure handling | approved with the named notes |

## Findings on the new changes (all NON-BLOCKING for the gate)
- N1 storage: submission journal keyed by the run that prepared the files; a re-packaged load (changed csv options)
  gets a new empty journal and can submit without a resume decision when the earlier journal is in doubt or failed
  and the pointer is absent. Fix: key by graph content id + cluster, add a test (Loader.scala:1264-1275, 726-740,
  1368-1388).
- N2 storage (wording): "empty cluster" = no GraphRun pointer; a template that silently matches nothing, or rows
  without a pointer, read as empty. Correct the loader docs; keep NeptuneLiveIT-first as a precondition.
- N3 infra + storage (docs): one-hour test-role sessions vs a multi-hour load; expiry fails closed and is resumable
  but neither doc says so.
- N4 infra: public-endpoint mode - stale open fact F1 (README:334) and no engine-version >= 1.4.6 precondition
  (variables.tf:278-292).
- N5 infra / human: two unrequested bulk-loader fallback switches, strict by default, tested; need the human's
  explicit acknowledgement.
- N6 storage: J5 figures in checked-in docs without run id / raw-result path, from a dirty tree (04 A8 carried).
- N7 storage: small truthfulness slips (StorageFactory.scala:29-31; "before any request" vs the credentials chain;
  "two callers").
- N8 storage: RunLoad --live has no request cap (accepted) and no *.neptune.amazonaws.com host check.
- N9 storage: unknown LOAD_* status word maps to FAILED (fail-safe; 04 A11).

## What holds (reviewer's words, shortened)
Live path disabled by default; no shipped path writes synthetic vectors to a real target; journal sound within one
journal; no credential printed or stored; no arbitrary AccessDenied can become NotFound; export run id as
`sourceDataset` "honestly meets the human rule"; Spark `VectorMetadataColumns` consistent; RESOLVES_TO ids
deterministic, only RESOLVED rows, six FAIL checks, COAUTHORED_WITH / SUPPORTED_BY builders unchanged, Phase 6 Spark
code unmodified; paper-abstract hard check; infra least privilege holds, no secret in any file or output; no claim of
AWS verification found.

## Earlier findings
All MAJOR findings of reviews 01-05 closed. Deferred (accepted as named non-blocking): 01-17, 01-19, 01-20, 02 m9,
02 m13 (bad key fails the page), 02 n3, 03-B2, 03-B7 (home paths in LOAD-EXCHANGE.md:141,147 - human choice),
04 A8, 04 A11, 04-B5/B6/B7, 05 model-fingerprint scope, review 06 notes incl. onTestCluster call sites.
02 M3 (openCypher templates) cannot be fixed locally; labelled UNVERIFIED.

## Checklist
Ownership PASS by path; boundary PASS (storage depends on core only, no AWS SDK); tests/provenance/secrets PASS with
notes (N1 test gap, N6). Focused logs verified by reading: storage 461 / 438 passed / 23 skipped / 0 failed; core 128;
J5 real-artifact 2. `terraform test` 38 passed: UNVERIFIED by the reviewer (no log supplied). Plan and scan not run.

## Only an AWS run can remove
openCypher templates incl. the pointer read; bulk-loader CSV acceptance, status words, existing-id behaviour;
403 vs 404 under the prefix-conditioned grant; S3 conditional writes, S3 Vectors forms, DynamoDB conditions, SigV4;
IAM forms (neptune-db ARN, s3vectors ARN, loader trust, PassRole); SSM / public endpoint access; duration and cost of
a J5 live load and its fit with credential lifetime.

---
# Review 07b - delta review after the fix round (code-reviewer, 2026-11-28) - condensed by the orchestrator

**Verdict: APPROVE WITH NAMED NON-BLOCKING NOTES** ("unchanged in kind, stronger in substance"). N1-N9 closed; the
condition "close N1-N3 before any live authorization" is lifted. Still open: full `sbt check` not yet run on this
tree (approval assumes it passes on the frozen candidate); preflight hardenings D1, D2 before its hash is recorded.

N1 closed (journal keyed by graph content id + cluster; re-packaged tests). N2 closed. N3 closed locally (a STARTED
ledger entry left by expiry is handled soundly on resume; expired-token answers modelled, not observed). N4 closed.
N5 closed in docs, awaits the human's decision. N6 closed as labelled (re-citation after adoption remains 04 A8).
N7, N8, N9 closed.

New findings, all NON-BLOCKING:
- D1 infra: `terraform version` in the preflight may call HashiCorp's checkpoint service / write a cache file.
- D2 infra: `--az` accepts a value starting with `-` (could pass a CLI global option to one read call).
- D3 infra: Terraform tool check passes without comparing the version.
- D4 storage (doc): `--resubmit-bulk-load` on a graph LOADED from other files loads the same content again.
- D5 storage (doc): a request cap exhausted at POST /loader is journalled as an unknown outcome (fail-safe).
- D6 infra (doc): stale "30 minutes" sentence. D7 infra (doc): destroy may be refused on a stopped cluster.

Infra controls: scheduler role least privilege; defaults as described; docs do not overstate the deadline stop
(UNVERIFIED backstop); teardown order matches the documented deletion-protection fact.

Preflight script (sha256 c7fce837...446a at review time): **SAFE TO PRESENT AS READ-ONLY** with respect to AWS; "No
line can create, modify, tag or delete an AWS resource." 23 distinct read operations, matching the README scope
table in both directions; no eval, inputs validated and quoted; prints only caller account id and ARN (and up to 300
characters of an AWS error message); per-request-billed: one S3 HeadBucket, one S3 Vectors ListVectorBuckets, two
pricing calls only with --with-pricing; failed checks count as FAIL except D3; minimal IAM policy consistent.
Apply D1 and D2, then re-hash.

Gate-item table: no status change. Verified by reading logs: storage 475 / 452 passed / 23 skipped / 0 failed;
mocked terraform test 59 passed, 0 failed. Full `sbt check`: UNVERIFIED (not run). Files written: NONE.

---
# Review 07c - confirmation read of the final preflight script and D4-D7 (code-reviewer, 2026-11-28)
Script re-read in full (404 lines) at sha256 e7638cfc0575ebe0c54b434e143b3e44240cfb33d1d8df96ecdba12da93ee426 (hash
supplied by the orchestrator; the reviewer cannot hash). D1, D2, D3 "all correctly closed". "Still exactly the same
23 AWS operations"; no new write, file redirect, eval, command built from input or unquoted input; no new program.
**Script verdict at this hash: SAFE TO PRESENT AS READ-ONLY** (commands unexecuted and UNVERIFIED until the human's
first run). D4-D7 all closed (checked by searching the reworded lines, not a full re-read).
**Final overall verdict for the candidate: APPROVE WITH NAMED NON-BLOCKING NOTES, conditional on the full
`sbt check` running on the frozen candidate passing. A failure reopens it.** Gate-item table unchanged.
Files written: NONE.
