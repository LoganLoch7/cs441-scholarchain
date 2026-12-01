# ScholarChain

> **Final submission logistics update:** See the [submission addendum](docs/submission-logistics-addendum.md). The final revision is tagged `submission-final-2026-11-30`; the earlier `submission-2026-11-30` tag remains the video-link revision. The human selected December 1, 2026, by 6 PM CST as the cleanup target; a current cloud inventory is still outstanding. This notice supersedes older final-revision and undecided-cleanup wording below. No implementation, phase acceptance, or cleanup execution is implied.




> **Status at submission (2026-11-30)**
> - **ACCEPTED:** Phases 1-7 only, on `main` at `00e109a`. Each has a human gate (`docs/agent-runs/phase-01` .. `phase-07`). Phases 6 and 7 were accepted **WITH RECORDED DEVIATIONS**.
> - **PROVISIONAL:** Phase 8 (embeddings; local commit `5a92f1e`) and Phase 9 (runtime collaboration-analysis agents; uncommitted candidate FREEZE-05). They are **not merged, not ratified and not part of the submitted commit**. Nothing in this README presents them as working deliverables.
> - **HISTORICAL:** the unaccepted Phase 6 scope-expansion work (checkpoints M18-M26), its 2026-11-24 AWS deployment, its live queries and its screen recordings. This code was never accepted and is not in this repository's history.
> - **FAILED / INTERRUPTED / TIMED OUT full checks:** every full `sbt clean check` of the Phase 9 candidate FREEZE-05 that was RUN failed, was interrupted or timed out. No full check of FREEZE-05 has passed ([Known limitations](#18-known-limitations)).
> - **PASSED focused diagnostics:** three focused test runs on FREEZE-05 passed on 2026-11-30. They are not full checks ([Known limitations](#18-known-limitations)).
> - **NOT MET:** minimum criteria 7, 8, 9 and 12 and several baseline items are not met by the submitted commit. Criteria 3, 10, 11, 13 and 14 are PARTIAL. Criterion 2 is MET for OpenAlex and Crossref; ORCID linkage is not evidenced ([Known limitations](#18-known-limitations)).
> - **Clean-checkout `sbt clean check` of the submitted commit: NOT RUN.** This is an absence, so no file can evidence it: no clean-checkout record exists among the archived checks.
> - **Deadline:** the Microsoft Teams assignment lists the due date as 2026-11-30 20:00 America/Chicago; multiple submissions are allowed; 2026-12-10 is the assignment's closing date (not an extension). The course README's original date, 2026-11-25 23:00 CST, is superseded by the assignment. (Source: the human's check of the Teams assignment, 2026-11-30; not archived.)

| Submission item | Value |
|---|---|
| Repository URL | `https://github.com/LoganLoch7/cs441-scholarchain` |
| Visibility | Public: anonymously viewable and clonable without credentials, as the instructor's Teams submission policy requires (saved announcement, retained privately, sha256 bb496c08…7447). This supersedes the course README's 'private until the instructor authorizes publication' (C 2955). |
| Final tag | `submission-2026-11-30`, created on commit Y |
| Final commit SHA | Y, the commit tagged `submission-2026-11-30` (link-only commit that adds the video link), and its parent, the documentation commit X. The video shows commit X; the submitted tag points to Y, which differs from X only by the video-link lines. Both commit SHAs are given in the Teams submission text (a commit cannot contain its own SHA). |
| Formatting fix (F-P9-1) | separate formatting-only commit `54ce4e616ff11727c36b9626777e2ef0355d79b2` before X (section 18) |
| Accepted base of the submission | `00e109a` (record commit of accepted Phase 7 `994ea00`) |
| Final report | `reports/final-report.md` in this repository |
| Demonstration video | [Watch the demonstration](https://youtu.be/tKNPwHFGBYM) (access: unlisted; anyone with the link can view without signing in). Recorded from a fresh clone of the pushed documentation commit X. The video shows commit X; the submitted tag points to Y, which differs from X only by the video-link lines. |
| Deployed application | **None.** The only deployment (HISTORICAL, unaccepted M26 code) was torn down on 2026-11-24; no runtime exists in accepted code (section 13). |
| Archived experiment results | `docs/evidence-archive/INDEX.md`, a redacted, text-only evidence archive ([Evidence archive](#evidence-archive)) |
| Resource inventory | last recorded inventory in section 17; current inventory not re-checked on 2026-11-30 (no AWS action was authorized); the last verified state is documented below |
| Planned cleanup date | not selected as of 2026-11-30; no AWS cleanup or deletion has been authorized (before the Neptune auto-restart on or about 2026-12-06T02:49Z, section 17) |
| Instructor-approved deviations | Instructor guidance approving a provider substitution for students blocked on Bedrock is recorded privately (not archived). It is **not used** in this submission: the provider decisions S1-S8 are undecided, so criteria 7-9 stay NOT MET. No other instructor-approved deviation is on record. |

---

## 1. Project title

**ScholarChain**: a Scala 3 scholarly-knowledge platform for collaboration analysis over DBLP and linked bibliographic sources.

## 2. Student identity

| Name | University email | Role |
|---|---|---|
| Logan Loch | `lloch3@uic.edu` | individual project: architect, human gates, all human-run cloud steps |

Individual project.

## 3. Problem statement

Bibliographic data about who works with whom is spread across sources: DBLP, OpenAlex, Crossref and ORCID. These sources disagree on identifiers and on name spellings. ScholarChain ingests bounded samples of these sources. It normalizes the records with Hadoop MapReduce, resolves duplicate researchers and works with an evaluated entity-resolution policy, and builds a coauthorship graph in Spark. On that graph it computes collaboration metrics: distinct coauthors, weighted degree, team size, components, communities, bridge measures, k-core, paths and temporal change. The results load into AWS stores so that a Graph-RAG service can answer collaboration questions with evidence-cited claims. Every derived record carries provenance back to its source records and run id. The project was built through a controlled agentic workflow with a human gate at every phase. In the submitted commit, the pipeline from ingestion through storage is accepted. The runtime question-answering layer is not.

## 4. Architecture summary

Module boundaries are acyclic (`CLAUDE.md`, enforced by the `graphCheck` task in `build.sbt`):

```
core  <-  hadoop, entity-resolution, spark, storage, rag
core, storage, rag  <-  services
```

| Layer | Module / path | What it does | Status in the submitted commit |
|---|---|---|---|
| Contracts | `modules/core` | domain records, stable ids, serialization and config contracts, provenance, ports | ACCEPTED (Phase 3 and later) |
| Datasets | `datasets/` | manifest, bounded samples (DBLP SPARQL, OpenAlex, Crossref, ORCID), checksums, licence records, acquisition and validation scripts | ACCEPTED (Phase 3) |
| Ingestion | `modules/hadoop` | MapReduce jobs J01-J08 on Hadoop LocalJobRunner (`modules/hadoop/JOBS.md`) | ACCEPTED (Phase 4); **local only, no EMR run in accepted history** |
| Entity resolution | `modules/entity-resolution` | blocking, features, policy files, evaluated match decisions | ACCEPTED (Phase 5); LLM adjudication path not evaluated (0 calls) |
| Graph analytics | `modules/spark` | coauthorship graph, metrics, components, communities, bridges, k-core, paths, temporal, export (`modules/spark/JOBS.md`) | ACCEPTED (Phase 6); one bounded EMR Serverless run (J5) succeeded |
| Storage | `modules/storage`, `infra/terraform/stacks/storage` | S3, DynamoDB, S3 Vectors and Neptune adapters and loader; Terraform tiers default OFF | ACCEPTED (Phase 7); live fixture suites and one J5 live load ran |
| Embeddings | (not on `main`) | embedding stage, Titan adapter | PROVISIONAL (Phase 8, `5a92f1e`, not ratified); **no live embedding exists** |
| Runtime agents, RAG | `modules/rag` (no files on `main`) | planner, resolver, metrics, paths, communities, semantic context, evidence, synthesis, claim verification, audit | PROVISIONAL (Phase 9, uncommitted, not ratified) |
| Services / API | `modules/services` (no files on `main`) | REST models and routes | **NOT MET** in the submitted commit |
| Infrastructure | `infra/terraform` (Phase 6 EMR Serverless stack), `infra/terraform/stacks/storage` (Phase 7 stack) | Terraform only; `apply` is human-only | ACCEPTED as authored; runtime, network and elasticity stacks are absent |

The architecture rationale is in the final report (`reports/final-report.md`).

## 5. Agentic workflow summary

- **Orchestrator.** The main Claude Code session receives human requests and routes each task to exactly one owning agent. Subagents never invoke one another; out-of-scope work comes back as `ROUTE-TO: <agent>`.
- **18 agents** under `.claude/agents/`. Each owns a disjoint write scope. The authority matrix and the one-writer audit are in `docs/agents.md` (sections 2-5). Only factory-engineer writes the control plane (`CLAUDE.md`, `docs/agents.md`, `.claude/agents|hooks|commands/*`, `.claude/settings.json`, `.mcp.json`).
- **Hooks** (`.claude/settings.json`, `.claude/hooks/`):
  - `guard-dangerous.sh` blocks dangerous Bash, AWS and GitHub actions and enforces per-agent Bash write ownership.
  - `enforce-write-scope.sh` enforces per-agent write globs.
  - `validate-agent-files.sh` validates agent files and runs the one-writer audit.
  - `verify-tests-ran.sh` is the Stop gate. It accepts only the `.claude/.last-test-run` marker that `sbt check` writes on success.
  - `format-scala.sh` formats Scala sources after writes.
- **Human gates.** Every phase has a prompt, agent report, review report, test report, human gate, optional repair records and the accepted commit under `docs/agent-runs/phase-NN/`. `terraform apply`, every AWS mutation, deployment and cleanup are human-only.
- **Evidence policy.** Records hold observable commands, outputs and decisions only. Hidden model reasoning is not stored (`docs/agent-runs/README.md`).
- **Recorded process mistake.** Phase 6 began as one prolonged session that absorbed later-phase work (M18-M26) before Phase 6 had a gate. This broke the one-fresh-session-per-phase rule. The work was not accepted. Phase 6 was redone correctively (`docs/agent-runs/phase-06/prompt.md`, `repair-01.md`, `repair-02.md`, `human-gate.md`). The gate preserves the deviations: they are not authorized retrospectively.

Step-by-step replay instructions are in [Reproducing the agentic workflow](#reproducing-the-agentic-workflow).

## 6. Required local software

| Tool | Version in the commit | Source |
|---|---|---|
| JDK | 17 (records used Ubuntu OpenJDK 17.0.20.1) | `build.sbt:56,112`; `docs/agent-runs/phase-02/test-report.md:6` |
| sbt | 1.13.0 (launcher 2.0.11 used in records) | `project/build.properties`; `docs/agent-runs/phase-02/test-report.md:6` |
| Scala | 3.3.7 (2.13.17 for the EMR Spark assembly) | `dependency-ledger/versions.properties`; `build.sbt:26` |
| scalafmt | 3.11.5 | `.scalafmt.conf` |
| Terraform | `>= 1.10.0, < 2.0.0` | `infra/terraform/versions.tf`, `infra/terraform/stacks/storage/versions.tf` |
| Python 3, bash, jq | for dataset scripts and hooks (hooks need bash >= 4) | `datasets/dataset-manifest.yaml` `validation`; `docs/agents.md` section 8 |
| AWS CLI v2 | only for human-run cloud steps | `infra/terraform/README.md` |
| Claude Code | to replay the agentic workflow | `docs/agent-runs/phase-01/r7j-post-ratification-probes.md` |

## 7. AWS prerequisites

Cloud steps are human-only. No agent holds credentials.
- An AWS account with a human operator principal, as described in `infra/terraform/README.md` ("Operator permission set").
- Region `us-east-2`. The scripts force it.
- EMR Serverless release `emr-spark-8.1.0` must be available in that region (`infra/terraform/README.md`, step 1).
- Terraform state is local and kept outside the repository (`-backend-config="path=..."`).
- Storage live suites need test roles from the Phase 7 stack (`enable_test_roles`) and the Neptune tier with client access (`infra/terraform/stacks/storage/README.md`).
- Bedrock Titan embeddings were unusable: the applied on-demand quota is 0 (`docs/evidence-archive/aws-phase8/p8-preflight01-20261129T034307Z-OnJp3G/20-quotas-applied.titan-embeddings.json`; running-log excerpt `docs/evidence-archive/records-excerpts/p8-00-running-log.EXCERPT.txt`, lines 79-86, secondary record). So Phase 8 has no live embedding.

## 8. Environment variable names (no values)

Secrets come only from human-managed environment variables or AWS Secrets Manager (`CLAUDE.md` rule 5). Never commit values.

| Name | Used by |
|---|---|
| `SCHOLARCHAIN_EXPECTED_ACCOUNT_ID` | `scripts/plan.sh`, `scripts/run-bounded-pipeline.sh`, `scripts/archive-evidence.sh`, `scripts/cleanup.sh` |
| `SCHOLARCHAIN_P6_BUCKET` | `scripts/archive-evidence.sh`, `scripts/run-bounded-pipeline.sh` (Terraform output `bucket_name`) |
| `SCHOLARCHAIN_P6_APPLICATION_ID` | `scripts/archive-evidence.sh`, `scripts/cleanup.sh`, `scripts/run-bounded-pipeline.sh` |
| `SCHOLARCHAIN_P6_RUNTIME_ROLE_ARN` | `scripts/run-bounded-pipeline.sh` (`infra/terraform/README.md` step 5) |
| `SCHOLARCHAIN_STORAGE_LIVE_LOAD` | storage loader live path (`modules/storage/README.md:120`) |
| `SCHOLARCHAIN_LIVE_READONLY_AWS_ACCESS_KEY_ID`, `SCHOLARCHAIN_LIVE_READONLY_AWS_SECRET_ACCESS_KEY`, `SCHOLARCHAIN_LIVE_READONLY_AWS_SESSION_TOKEN` | Neptune live suite read-only role (`infra/terraform/stacks/storage/README.md:267-284`) |
| `SCHOLARCHAIN_AWS_READONLY_PROFILE`, `AWS_REGION` | `aws-api` MCP server (`.mcp.json`) |
| `GITHUB_PERSONAL_ACCESS_TOKEN` | `github` MCP server, read-only (`.mcp.json`) |

The storage live suites are enabled by JVM system properties, not environment variables (`modules/storage/LIVE-INTEGRATION.md`, "Gate properties").

## 9. Format, compile, test and package

Run all commands from the repository root. "REPLAYED" means a cited record shows the command ran. "NOT REPLAYED" means no such record is cited here.

| Purpose | Command | Defined in | Replay |
|---|---|---|---|
| Definition of done: ledger, module graph, formatter version, then `markTestRun` (format check, compile with warnings as errors, all tests, marker) | `sbt check` | `build.sbt:218` | REPLAYED **in place** on the Phase 7 candidate (full check 02: 3,136 tests, 0 failed, 58 skipped; `docs/agent-runs/phase-07/human-gate.md:42`; log excerpt `docs/evidence-archive/checks/p7-full-check-02/sbt-check.log.EXCERPT.txt`; the full log is hash only, sha256 `fe6070c61d29c0faab745b58849dacf3e67baa80f0a35170a2d300126b91cf0f`). The committed tree was identity-proven equal to that candidate. **Clean checkout of the submitted commit: NOT RUN.** |
| Clean-checkout form required by the course | `sbt clean check` | `build.sbt:218` + sbt `clean` | **NOT RUN** for the submitted commit, and never run for any accepted commit (an absence: no file can evidence it; no clean-checkout record exists among the archived checks). On `00e109a` without a formatting fix it is expected to fail at `scalafmtCheckAll` (not run; F-P9-1, section 18). |
| Format build-definition files only | `sbt fmt` | `build.sbt:211` | NOT REPLAYED |
| Check formatting of all sources | `sbt scalafmtCheckAll` | `.claude/settings.json:13`; runs inside `check` | NOT REPLAYED as a standalone command |
| Compile | `sbt compile` | sbt built-in; runs inside `check` | NOT REPLAYED as a standalone command |
| Test | `sbt test` | `.claude/settings.json:12`; runs inside `check` | NOT REPLAYED as a standalone command |
| Package the two batch-job assemblies | `sbt packageJobs` | `build.sbt:222` (its comment says PROPOSED - PENDING human ratification) | NOT REPLAYED |
| Package and record the EMR Spark jar (clean tree required; no AWS calls) | `scripts/package.sh p6-emr-validation <new-evidence-dir-outside-repo>` | `scripts/package.sh` (usage block) | NOT REPLAYED |

No command for formatting module sources in place is defined in the commit. Module owners format their own sources, and `check` only verifies formatting (`build.sbt:209-211`).

## 10. Bounded local or cloud sample

**Local, inside the build.** The committed real samples are exercised end to end by test suites that run inside `sbt check`. One example is `tests/hadoop/src/test/scala/scholarchain/hadooptests/SparqlSampleE2ESuite.scala`: 15 KDD 2023 DBLP works read in place from `datasets/samples/dblp`. Results: the Phase 4 check (543 tests) is recorded in `docs/agent-runs/phase-04/human-gate.md:30-31`, and the Phase 7 check in section 9.

**Local Hadoop run, stand-alone.** The entry point `scholarchain.hadoop.RunIngestion` and its arguments are documented in `modules/hadoop/JOBS.md:271-273`. The sample run configuration is `modules/hadoop/conf/kdd2023-sample.run.conf`. **The commit contains no ready-to-run command line for it**, so none is given here (NOT REPLAYED).

**Dataset validation (local, no network):**

| Command | Defined in | Replay |
|---|---|---|
| `python3 -I datasets/scripts/validate_manifest.py --mode structural` | `datasets/dataset-manifest.yaml` `validation.structural` | REPLAYED at the Phase 3 gate (PASS; `docs/agent-runs/phase-03/human-gate.md:42`). Not re-run on `00e109a`. |
| `python3 -I datasets/scripts/validate_samples.py` | `validation.samples` | REPLAYED at the Phase 3 gate (PASS; same line). Not re-run on `00e109a`. |
| `(cd datasets && sha256sum -c checksums/SHA256SUMS)` | `validation.checksums` | REPLAYED at the Phase 3 gate (38/38; same line). The dataset files changed again in `68fed10` and `bd25f88`; not re-run on `00e109a`. |
| `bash datasets/scripts/check_scripts.sh` | `validation.scripts` | NOT REPLAYED here |

**Cloud (EMR Serverless, one bounded Spark job; HUMAN-ONLY).** Requires the approved Phase 6 stack (`infra/terraform/README.md`, steps 1-6):

```
scripts/run-bounded-pipeline.sh p6-emr-validation /ABS/OUTSIDE/runs/<name> <jar> <sha256> <inputs-dir> <job-args-file>
```

Source: `infra/terraform/README.md` step 7 and the script's usage block. Replay status: NOT REPLAYED as written; HUMAN-ONLY, and no further cloud run is authorized (`docs/agent-runs/phase-06/human-gate.md:90`). The accepted J5 run (Spark run `run-6cb0853e-508d-4cc9-bb41-bd4c56c1356b`; SUCCESS in 382 s) was launched by the human through a reviewed launcher packet (`docs/agent-runs/phase-06/test-report.md:41-56`). Its run record, post-check and comparison outputs are redacted copies in `docs/evidence-archive/aws-phase6-j5/`. Its roughly 600 MB of data files are hash only, through the copied `SHA256SUMS`, which describes the originals.

## 11. Terraform format, validate and plan

All HUMAN-RUN. `init` downloads the provider and writes state outside the repository. Agents never run `apply`.

**Phase 6 EMR Serverless stack** (`infra/terraform/README.md` steps 2-3):

```
terraform -chdir=infra/terraform init \
  -backend-config="path=/ABSOLUTE/OUTSIDE/REPO/p6-emr-validation.tfstate"
export SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=<12 digits>
scripts/plan.sh p6-emr-validation infra/terraform/p6-emr-validation.tfvars /ABS/OUTSIDE/p6.tfplan
```

`scripts/plan.sh` runs fmt-check, validate and plan. It exits 3 on any destroy or replace. Replay: NOT REPLAYED (no log cited here).

**Phase 7 storage stack** (`infra/terraform/stacks/storage/README.md`, "HUMAN-RUN commands"):

```
OUT=/ABSOLUTE/DIR/OUTSIDE/THE/REPO
ACCOUNT=<12-digit account id>
TF="terraform -chdir=infra/terraform/stacks/storage"
$TF init -backend-config="path=$OUT/p7-storage-test.tfstate"
$TF fmt -check -recursive
$TF validate
$TF test
$TF plan -var-file="$OUT/p7-storage-test.tfvars" -var "expected_account_id=$ACCOUNT" \
  -out="$OUT/p7-storage-test.tfplan"
```

`$TF test` uses a mocked provider: no credentials and no AWS calls (59 runs; stack README, "Offline tests"). Replay: the human's plans 01-02 and applies are sealed in evidence folders retained privately (`docs/agent-runs/phase-07/evidence-index.md` section A). Their plan and apply summary lines are excerpts in `docs/evidence-archive/terraform/p7-storage-plan01-20261128T233224Z-x9Xey0/`, `docs/evidence-archive/terraform/p7-storage-neptune-plan02-20261128T235908Z-zriJH9/` and `docs/evidence-archive/terraform/p7-neptune-apply02-20261129T002922Z-v1NvWc/`. Full plans are not copied, and the folder seals are hash only. Those records were made with the human's wrappers, so the commands above are NOT REPLAYED verbatim. **No Terraform security scan was run** (`docs/agent-runs/phase-07/human-gate.md`, open items).

## 12. Source-controlled automation commands

The course asks for ten scripts. **Five exist on `main` (criterion 11: partial).** Execution authority follows `docs/agents.md` section 5 (ruling O4).

| Script | Exists | Command (from its usage block) | Who may run it | Required variables | Replay |
|---|---|---|---|---|---|
| `scripts/plan.sh` | yes | `scripts/plan.sh p6-emr-validation <var-file> <new-plan-file>` | infra-engineer or human | `SCHOLARCHAIN_EXPECTED_ACCOUNT_ID` | NOT REPLAYED |
| `scripts/package.sh` | yes | `scripts/package.sh p6-emr-validation <new-evidence-dir>` | infra-engineer or human | none (no AWS) | NOT REPLAYED |
| `scripts/run-bounded-pipeline.sh` | yes | see section 10 | HUMAN-ONLY | `SCHOLARCHAIN_EXPECTED_ACCOUNT_ID`, `SCHOLARCHAIN_P6_BUCKET`, `SCHOLARCHAIN_P6_APPLICATION_ID`, `SCHOLARCHAIN_P6_RUNTIME_ROLE_ARN` | NOT REPLAYED |
| `scripts/archive-evidence.sh` | yes | `scripts/archive-evidence.sh p6-emr-validation <run-evidence-dir> <new-archive-dir>` or `... --job-run <job-run-id> <new-archive-dir>` | HUMAN-ONLY | `SCHOLARCHAIN_EXPECTED_ACCOUNT_ID`, `SCHOLARCHAIN_P6_BUCKET`, `SCHOLARCHAIN_P6_APPLICATION_ID` | NOT REPLAYED |
| `scripts/cleanup.sh` | yes | see section 17 | HUMAN-ONLY (destructive) | `SCHOLARCHAIN_EXPECTED_ACCOUNT_ID`, `SCHOLARCHAIN_P6_APPLICATION_ID` | NOT REPLAYED |
| `scripts/check.sh` | **no** | - | - | - | NOT MET |
| `scripts/deploy.sh` | **no** | - | - | - | NOT MET |
| `scripts/smoke-test.sh` | **no** | - | - | - | NOT MET |
| `scripts/run-experiment.sh` | **no** | - | - | - | NOT MET |
| `scripts/rollback.sh` | **no** | - | - | - | NOT MET |

Every script accepts only the environment name `p6-emr-validation`. Approved deployment environments are an open item (O2), so none is approved.

**Offline script harnesses** (HUMAN-RUN, mocked `aws`, no credentials). Run from the repository root (`infra/terraform/README.md`, "Offline harnesses"):

```
env -i PATH=/usr/bin:/bin HOME="$(mktemp -d)" TMPDIR="$(mktemp -d)" bash -c 'r=0; for h in run-start-failure-test.sh run-bounded-pipeline-cost-test.sh cleanup-safeguard-test.sh; do echo "== $h"; timeout 1800 bash "infra/terraform/tests/$h" "$PWD" || r=1; done; echo "OVERALL rc=$r"; exit $r'
```

Replay: NOT REPLAYED (no log cited here).

## 13. Deployment and smoke-test commands

**NOT MET in the submitted commit.**
- `scripts/deploy.sh` and `scripts/smoke-test.sh` do not exist on `main`.
- There is no runtime service to deploy: `modules/services` and `modules/rag` contain no files on `main`.
- No approved deployment environment exists (O2).

The slash commands `/deploy` and `/rollback` (`.claude/commands/`) are defined, but they end BLOCKED for these reasons.

A runtime was deployed on 2026-11-24 from **unaccepted** M26 code and torn down the same day. That deployment is HISTORICAL and does not validate the submitted commit (final report, process-mistake section).

## 14. API query examples

**NOT MET in the submitted commit.** It contains no REST API and no runtime query path.

The provisional Phase 9 candidate (not merged) has a local services CLI and a benchmark runner. It uses a deterministic planner and synthesizer, a scripted fake model and synthetic data. It has no live LLM, no live Neptune and no live vector retrieval (`docs/evidence-archive/records-excerpts/p9-23-phase9-human-rulings-and-capability-map.EXCERPT.txt`, section 2; excerpt, secondary record). Its commands are not in the submitted commit, so none is given here.

## 15. Experiment reproduction commands

**NOT MET in the submitted commit.**
- `scripts/run-experiment.sh` and `experiments/` are absent on `main`.
- No elasticity experiment was run (criterion 12).

What exists:
- **Accepted, cloud:** the J5 EMR Serverless run and its comparison against three local runs (CompareLogicalRows EQUAL; comparison evidence `docs/evidence-archive/aws-phase6-j5/compare/`; `docs/agent-runs/phase-06/test-report.md:43-56`).
- **Accepted, cloud:** the Phase 7 live fixture suites. S3 4/4, DynamoDB 5/5 and S3 Vectors 5/5 are in `docs/evidence-archive/aws-phase7/p7-storage-fixtures01-20261128T235301Z-FR3Rm3/results.txt`. Neptune 6/6 is in `docs/evidence-archive/aws-phase7/p7-neptune-fixture-20261129T005751Z-2locnG/results.txt`. The J5 live load (72,615 vertices, 126,375 edges) is in `docs/evidence-archive/aws-phase7/p7-j5-live-load-20261129T012403Z-KrWpmZ/results.txt` and `docs/evidence-archive/aws-phase7/p7-neptune-probe-20261129T023143Z-OCKUxQ/counts.txt`. Sources: `docs/agent-runs/phase-07/evidence-index.md` section A and `human-gate.md:44`.
- **Accepted, offline:** the entity-resolution gold-set evaluation (Phase 5; `docs/agent-runs/phase-05/`).
- **PROVISIONAL:** the Phase 9 synthetic benchmarks. The first blind held-out run on FREEZE-02 scored 0 PASS, 17 PASS_PENDING_REVIEW and 19 FAIL (`docs/evidence-archive/benchmarks/benchmark-run-02-holdout/out/summary.txt`; `docs/evidence-archive/records-excerpts/p9-15-phase9-correction-decision-packet.EXCERPT.txt`, line 34, excerpt, secondary record). This is not a passing result.

A storage live fixture suite can be run as follows. It is HUMAN-ONLY and writes into a test account (`modules/storage/LIVE-INTEGRATION.md`):

```
sbt -Dscholarchain.storage.live=true -Dscholarchain.storage.live.s3=true \
    -Dscholarchain.storage.live.config=/abs/path/live.conf "storage/testOnly *S3LiveIT"
```

Replay: NOT REPLAYED verbatim. The recorded runs used the human's wrappers (see above).

## 16. Final report and video links

| Item | Link | Note |
|---|---|---|
| Final report | `reports/final-report.md` | in this repository |
| Demonstration video | [Watch the demonstration](https://youtu.be/tKNPwHFGBYM) | access: unlisted; anyone with the link can view without signing in. Recording plan: segments labelled LIVE-LOCAL, ARCHIVED, RECORDING (HISTORICAL) or NOT MET; under 10 minutes. The video shows commit X; the submitted tag points to Y, which differs from X only by the video-link lines. |
| Historical recordings, 2026-11-24 | not linked | Four screen recordings of **unaccepted** M26 code (file names `Screen Recording 2026-11-24 {142940,143909,144442,152845}.mp4`). They are retained privately and are hash only in `docs/evidence-archive/MANIFEST.tsv` (`docs/evidence-archive/INDEX.md` row 57). What they show: no evidence, because their contents have not been verified and only their sha256 values are recorded. They are HISTORICAL and are not the demonstration. |

## 17. Cleanup commands

All HUMAN-ONLY and destructive. Each needs its own human decision.

**Phase 6 EMR Serverless stack** (`infra/terraform/README.md` steps 10-13):

```
scripts/cleanup.sh p6-emr-validation --check-evidence /ABS/OUTSIDE/check-<date> <archive-dir>:<digest>...
scripts/cleanup.sh p6-emr-validation /ABS/OUTSIDE/cleanup-<date> <archive-dir>:<digest>...
scripts/cleanup.sh p6-emr-validation --verify-destroyed /ABS/OUTSIDE/verify-<date>
```

`cleanup.sh` prints the `terraform` destroy commands but never runs them. Replay: NOT REPLAYED.

**Phase 7 storage stack** (`infra/terraform/stacks/storage/README.md`, "Teardown runbook"). First release the protections, then destroy, reviewing each plan. `$TF`, `$OUT` and `$ACCOUNT` are as in section 11:

```
$TF plan -var-file="$OUT/p7-storage-test.tfvars" -var "expected_account_id=$ACCOUNT" \
  -var allow_destroy=true -out="$OUT/p7-teardown-release.tfplan"
$TF apply "$OUT/p7-teardown-release.tfplan"
$TF plan -destroy -var-file="$OUT/p7-storage-test.tfvars" -var "expected_account_id=$ACCOUNT" \
  -var allow_destroy=true -out="$OUT/p7-teardown-destroy.tfplan"
$TF apply "$OUT/p7-teardown-destroy.tfplan"
```

Replay: NOT REPLAYED.

**Resources still present** (per the last records; a current AWS inventory is NOT DONE, so there is no evidence of the present state: not re-checked on 2026-11-30 (no AWS action was authorized); the last verified state is documented below):
- No runtime is deployed. The HISTORICAL M26 runtime was torn down on 2026-11-24 in three human-run, verified Terraform steps (`docs/evidence-archive/historical-m26/teardown/94-closing-handoff.md` section 2). Resources retained from that teardown are listed in its section 4 (HISTORICAL record; may be stale).
- The Phase 7 stack Tiers 1-3 hold test data.
- The Phase 7 Neptune tier is **stopped, not removed**. Stop confirmed 2026-11-29T02:49:43Z (`docs/agent-runs/phase-07/evidence-index.md:28`; `docs/evidence-archive/aws-phase7/p7-neptune-manual-stop-20261129T024320Z-AlJnh2/log.txt`, RESULT lines). The endpoints bill about USD 0.72 per day by list rates, and **AWS restarts a stopped cluster by itself on or about 2026-12-06** (`docs/agent-runs/phase-07/human-gate.md:51`; `docs/agent-runs/phase-07/cleanup-proposal.md`).
- Planned cleanup date: not selected as of 2026-11-30; no AWS cleanup or deletion has been authorized.

## 18. Known limitations

**Minimum acceptance criteria (course README lines 2841-2858) not met, or only partly met, by the submitted commit** (classifications read from the cited records):

| # | Criterion | Status | Detail |
|---|---|---|---|
| 2 | At least three additional real datasets are linked | **MET for OpenAlex and Crossref; ORCID linkage not evidenced** (sample scale) | MET for OpenAlex and Crossref (DOI joins 15/15; `docs/agent-runs/phase-04/test-report.md:60`). ORCID: 10-record sample ingested (`docs/agent-runs/phase-03/human-gate.md:20`), linkage not evidenced in the cited records. |
| 3 | Hadoop MapReduce performs the initial distributed processing | **PARTIAL** | Accepted Phase 4 ran on LocalJobRunner only: "No EMR, HDFS/YARN" (`docs/agent-runs/phase-04/human-gate.md:51`). An EMR-on-EC2 Hadoop run exists only on unaccepted code (HISTORICAL). |
| 7 | Embeddings stored and queried in S3 Vectors | **NOT MET** | Phase 7 ran S3 Vectors fixture tests only, with synthetic 8-dimension vectors. The Phase 8 embedding stage is PROVISIONAL, and the Titan quota of 0 blocked any live embedding. |
| 8 | Runtime services execute a graph plus vector RAG workflow | **NOT MET** | No runtime in accepted code. Phase 9 is PROVISIONAL, local only and synthetic. The HISTORICAL 2026-11-24 query on unaccepted code was graph-only (`indexesQueried: []`). |
| 9 | The LLM returns evidence-backed claims | **NOT MET** | Accepted code has no live LLM path. A HISTORICAL live answer exists on unaccepted M26 code only. |
| 10 | Terraform defines the deployed environment | **PARTIAL** | `main` has the Phase 6 EMR Serverless root stack and `infra/terraform/stacks/storage` only, with no runtime or network stack (`git ls-tree 00e109a infra/terraform`). |
| 11 | Automation for validation, planning, deployment, bounded run, smoke test, experiment, archiving, cleanup | **PARTIAL** | 5 of 10 scripts (section 12) |
| 12 | Elastic behaviour instrumented and demonstrated | **NOT MET** | Never run |
| 13 | The controlled agentic workflow generates and validates the deliverables | **PARTIAL** | Phases 1-7 have gates on `main` (`docs/agent-runs/phase-01` .. `phase-07`). The Phase 6 process deviation is recorded. Nothing after Phase 7 is accepted: Phases 8-9 are PROVISIONAL, and Phases 10-16 (REST API, adversarial review, runtime Terraform, automation, deployment, elasticity, evaluation) are not in accepted code. |
| 14 | The project can be built and explained by the submitting student | **PARTIAL** | "Built from a clean checkout": NOT RUN (see F-P9-1 below). "Explained": UNVERIFIED here; only the student can show it, at the demonstration. |

**Baseline items not met:**
- No clean-checkout `sbt clean check`.
- Fewer than three deployable runtime services (none).
- No runtime query with evidence ids, and no unsupported-claim behaviour in accepted code.
- No measured scale-out or scale-in.
- Terraform covers only the Phase 6 EMR stack and the Phase 7 storage stack.
- Hadoop on EMR: accepted Phase 4 is local only (`docs/agent-runs/phase-04/human-gate.md:51`).

**Build:**
- **F-P9-1.** `modules/core/src/main/scala/scholarchain/core/port/GraphStore.scala` is not scalafmt-formatted at `00e109a`. A clean-checkout `sbt clean check` of `00e109a` is therefore expected to fail at `scalafmtCheckAll` (not run). The in-place checks passed because the format check re-checks only changed files (`docs/evidence-archive/records-excerpts/p9-02-deviations-and-hook-blocks.EXCERPT.txt` line 11; excerpt, secondary record).
  Fixed in the submitted history by a disclosed formatting-only commit `54ce4e616ff11727c36b9626777e2ef0355d79b2` (formatting-only, agent-formatted, human-applied), made before the documentation commit X. It changes one scaladoc comment (+7/-6 lines); after collapsing whitespace, line breaks and scaladoc margins the old and new text are token-equal, so no code token changes. The same file bytes were in the provisional FREEZE-02, which passed Phase 9 full check 04 (exit 0; `docs/evidence-archive/checks/p9-full-check-04/exit-code.txt`). No clean-checkout check of the submitted commit was run, so a clean-checkout pass is still NOT RUN. Source of the patch facts: recovery report 35 section 1, retained privately (not in the archive; sha256 `68e4dcc09d2d0a4d95f47b6df45baadf062326912f23ea2e461ea23036098547`).

**Provisional phases (not merged, not ratified):**
- **Phase 8.** Commit `5a92f1e` on local branch `p8-provisional-checkpoint`. A local full check passed: 3,389 tests, 61 skipped (`docs/evidence-archive/records-excerpts/p8-00-running-log.EXCERPT.txt`, lines 366-369; secondary record only, because the raw Phase 8 check log is not in the archive). The smoke run was synthetic and failed 21/24 (secondary record only: `docs/evidence-archive/records-excerpts/p9-03-submission-appendix-DRAFT.EXCERPT.txt`, section 3; the raw smoke output is not in the archive). No live embedding exists.
- **Phase 9.** Uncommitted candidate FREEZE-05 on top of `5a92f1e`. Institution filtering is not applied, and synthesis merging is incomplete.
  - **Full checks (`sbt clean check`, in place, on the candidate worktree).** Exit codes are in `docs/evidence-archive/checks/p9-full-check-0N/exit-code.txt` (complete copies; logs over 100 KB are excerpts, and the full logs are hash only):

    | Check | Candidate | Result |
    |---|---|---|
    | 01, 02, 03 | FREEZE-01 | RUN and **FAILED** (exit 1): munit 30 s timeouts. Root cause in `tests/hadoop` `BoundedSuite` (a documented 5-minute bound without a matching `munitTimeout`). Fix applied before FREEZE-05; hadoop tests passed in focused runs (`hadoop/test` 269/269; fork-repro-01 hadoop 269); no full check of FREEZE-05 has passed. |
    | 04 | FREEZE-02 (earlier provisional candidate) | RUN and **PASSED** (exit 0) |
    | 05 | FREEZE-04 | RUN and **FAILED** (exit 1): munit 30 s timeouts, same root cause |
    | 06 | FREEZE-05 | RUN and **INTERRUPTED** (exit 143) |
    | 07 | FREEZE-05 | RUN and **FAILED** at launcher start-up (exit 1; `AccessDeniedException` on `/run/user/1000`) |
    | 08 | FREEZE-05 | RUN and **TIMED OUT** (exit 124 after 10,800 s). The log stopped about 11 minutes in, at the start of a new forked JVM after the hadoop fork. Cause: **UNPROVEN**. |

    **No full check of FREEZE-05 has passed.**
  - **Focused diagnostics on FREEZE-05 (2026-11-30, human-run; PASSED; not full checks; `markTestRun` not run):**
    1. `fork-diag-01-spark`: `sparkAnalytics/testOnly scholarchain.spark.CommunitiesSuite` PASSED 9/9 (12:01:52Z-12:04:36Z; sbt total 150 s). Evidence: `docs/evidence-archive/diagnostics/fork-diag-01-spark/` (`outcome.txt`, `sbt.log`; folder `SHA256SUMS` sha256 `840f6143125025e3393ad6c24878d272e557adc6b87f2cb9ae46b6254dd528c4` in `MANIFEST.tsv`).
    2. `fork-diag-01-er`: `entityResolution/testOnly ...RecordTypeAndProvisionalSuite` PASSED 4/4 (12:06:03Z-12:07:12Z). Evidence: `docs/evidence-archive/diagnostics/fork-diag-01-er/` (folder `SHA256SUMS` sha256 `d2f87eb20662ee8d84db1f912c3064a28ca6a95f58dff604e406f01663adea6d` in `MANIFEST.tsv`).
    3. `fork-repro-01`: one sbt session running `clean; Test/compile; scalafmtCheckAll; pinsCheck; rag/test; core/test; services/test; storage/test; hadoop/test; sparkAnalytics/testOnly scholarchain.spark.CommunitiesSuite` PASSED (12:30:37Z-12:43:08Z): rag 255, core 1431 (1 skipped), services 121, storage 613 (26 skipped), hadoop 269, spark `CommunitiesSuite` 9; 0 failures; 0 stall rounds; both forked JVMs detected; frozen-source verification 0. Evidence: retained privately (not in the archive); its `SHA256SUMS` sha256 `06f2aee3183e4a7d8726fd6cc46ef20b465e9792a95a58c8bbb20a07eab30c17`.

    These runs did **not** run entity-resolution's full tests, the remaining spark suites, `ledgerCheck`/`graphCheck` or `markTestRun`. They do not establish a full-check pass, and they do not resolve the cause of check 08.

**Provisional source bundle (not part of the submitted commit):** Phase 8 and 9 are not merged into `main` and are not in the submitted commit. A separate, clearly labelled UNACCEPTED provisional source bundle (Phase 8 patch; Phase 9 FREEZE-05 exact files, patches and manifest; status and reconstruction notes; SHA256SUMS sha256 d2402ff8f7ba208905c7192bb2683030089e3c99f3e4f34f346d4363f088fe43) is prepared for separate submission; delivery is confirmed in the Teams submission receipt. It is supplemental: not part of the submitted commit, not accepted, and not a substitute for the pushed repository, which is what is graded. Its patch applicability (git apply --check) and its reconstruction (applied patches compared with commit 5a92f1e and the FREEZE-05 manifest) are checked by a human-run scratch-clone check and reported separately in the Teams submission text; until then both are unverified.

**Data and storage (Phase 6 and 7 gates):**
- The data is a four-window REAL_SAMPLE scratch candidate (J5). What is loaded in AWS is test data.
- Topic tables are empty. `DERIVED_FROM` is not built.
- Live reload and idempotency are untested.
- The read-back compared counts, not property values.
- Work summaries are generated, not abstracts.

**Process:** the Phase 6 scope expansion (section 5). Other deviations and hook blocks are recorded in `docs/agent-runs/phase-06/agent-report.md`, `docs/agent-runs/phase-07/deviations.md` and the repair records. None is authorized retrospectively. While drafting this README and the final report (2026-11-30), documentation-engineer redid a hook-blocked scratch-draft edit with the Edit tool; this is recorded as a process deviation (final report, section 21.2).

**Teardown and recovery work (recorded; none of it turns an unmet requirement into a met one):**
- **2026-11-24 teardown (HISTORICAL runtime):** three human-run, independently reviewed Terraform steps (18:24, 18:50 and 19:04 CST), each verified (`docs/evidence-archive/historical-m26/teardown/94-closing-handoff.md` section 2; verify-folder seals hash only, `docs/evidence-archive/INDEX.md` row 59).
- **Phase 6 corrective recovery:** a fresh corrective session, `repair-01` and `repair-02`, then J5 (`docs/agent-runs/phase-06/repair-01.md`, `repair-02.md`, `human-gate.md`).
- **Phase 7 Neptune stop:** cluster and access host confirmed stopped at 2026-11-29T02:49:43Z (section 17).
- **Phase 9 check repair:** the `BoundedSuite` timeout fix and the focused diagnostics above.

**Costs (only recorded figures; details in the final report, section 20):**
- November AWS usage before credits, snapshot 2026-11-25T22:59Z: USD 20.04, a **Cost Explorer estimate**, not a bill (`docs/evidence-archive/costs/92-cost-snapshot-record.md`; HISTORICAL record).
- Stopped Neptune tier: about USD 0.72/day, about USD 2.2/day after an automatic restart (**estimates** by list rates; `docs/agent-runs/phase-07/cleanup-proposal.md`).
- **Cumulative total: UNKNOWN.** No invoice and no Cost Explorer snapshot after 2026-11-25 exists.

**AWS limitations:**
- Bedrock Titan V2 embeddings: the applied on-demand quota is 0 (section 7), so Phase 8 has no live embedding.
- A provider substitution was approved by instructor guidance (recorded privately, not archived), but the provider decisions S1-S8 are undecided and nothing was implemented or run. Criteria 7, 8 and 9 therefore stay NOT MET.

**Control plane:**
- MCP tool names are UNVERIFIED (probe 4 BLOCKED; `docs/agent-runs/phase-01/post-ratification-probes.md`).
- O2 (approved environments) and O6 (MCP pinning) are open.

## 19. Deliverable index

| Deliverable | Path in the submitted commit, or link | Status |
|---|---|---|
| Project constitution | `CLAUDE.md` | ACCEPTED (Phase 1 and later amendments) |
| Authority matrix, routing, escalation, hook registry | `docs/agents.md` | ACCEPTED |
| Agent definitions (18) | `.claude/agents/*.md` | ACCEPTED |
| Hooks | `.claude/hooks/{guard-dangerous,enforce-write-scope,validate-agent-files,verify-tests-ran,format-scala}.sh` | ACCEPTED |
| Settings and permissions | `.claude/settings.json` | ACCEPTED |
| Slash commands | `.claude/commands/{deploy,rollback,incident,run-pipeline,experiment}.md` | ACCEPTED (`/deploy` and `/rollback` end BLOCKED: no approved environment, O2) |
| MCP configuration (no secrets) | `.mcp.json` | ACCEPTED; MCP tool names UNVERIFIED |
| Phase evidence (prompts, agent reports, reviews, tests, human gates, repairs, accepted commits) | `docs/agent-runs/phase-01` .. `phase-07`; policy in `docs/agent-runs/README.md` | ACCEPTED (Phases 1-7). No phase records for 8-16. |
| Build and definition of done | `build.sbt`, `project/`, `.scalafmt.conf`, `dependency-ledger/versions.properties` | ACCEPTED |
| Dataset manifest, samples, licences, checksums | `datasets/dataset-manifest.yaml`, `datasets/samples/`, `datasets/schemas/`, `datasets/checksums/SHA256SUMS` | ACCEPTED (Phase 3) |
| Hadoop jobs | `modules/hadoop/`, `modules/hadoop/JOBS.md` | ACCEPTED (Phase 4, local only) |
| Entity resolution and policy | `modules/entity-resolution/`, `modules/entity-resolution/SPEC.md`, `modules/entity-resolution/policy/` | ACCEPTED (Phase 5) |
| Spark analytics and export | `modules/spark/`, `modules/spark/JOBS.md`, `modules/spark/LOAD-EXCHANGE.md` | ACCEPTED WITH RECORDED DEVIATIONS (Phase 6) |
| Storage adapters and loader | `modules/storage/`, `modules/storage/README.md`, `modules/storage/LIVE-INTEGRATION.md` | ACCEPTED WITH RECORDED DEVIATIONS (Phase 7) |
| Cross-module tests | `tests/` | ACCEPTED |
| Terraform | `infra/terraform/` (Phase 6), `infra/terraform/stacks/storage/` (Phase 7) | ACCEPTED as authored; criterion 10 PARTIAL |
| Automation scripts | `scripts/` (5 of the 10 required) | criterion 11 PARTIAL |
| README | `README.md` | this file; agent-drafted outside the repository, human-placed (see the end) |
| Final report | `reports/final-report.md` | agent-drafted outside the repository, human-placed |
| Demonstration video | [Watch the demonstration](https://youtu.be/tKNPwHFGBYM) | recorded from the pushed documentation commit X, the parent of the commit tagged `submission-2026-11-30`. The video shows commit X; the submitted tag points to Y, which differs from X only by the video-link lines. Both commit SHAs are given in the Teams submission text (a commit cannot contain its own SHA). |
| Archived experiment results | `docs/evidence-archive/INDEX.md` (claim-to-evidence map) | redacted, text only |
| Evidence archive | `docs/evidence-archive/` (`README.md`, `INDEX.md`, `MANIFEST.tsv`, `REDACTION.md`, `SHA256SUMS`); see [Evidence archive](#evidence-archive) | not a gate record |
| Deployed application | none (the HISTORICAL M26 runtime was torn down on 2026-11-24) | NOT MET |
| Resource inventory | section 17 (last recorded); current: not re-checked on 2026-11-30 (no AWS action was authorized); the last verified state is documented below | current inventory NOT DONE |
| Planned cleanup date | not selected as of 2026-11-30; no AWS cleanup or deletion has been authorized | before about 2026-12-06T02:49Z |
| Instructor-approved deviations | provider-substitution guidance, recorded privately (not archived); not used in this submission | see the submission table at the top |
| Accepted commits | Phase 1 `0e2c1f0`, 2 `46e91f7`, 3 `2611052`, 4 `3b0a689`, 5 `68fed10`, 6 `bd25f88`, 7 `994ea00` (each `docs/agent-runs/phase-NN/commit.txt`); record commit `00e109a` | ACCEPTED |
| Provisional work (not submitted) | Phase 8 `5a92f1e` (local), Phase 9 FREEZE-05 (uncommitted); separate UNACCEPTED provisional source bundle (`SHA256SUMS` sha256 `d2402ff8f7ba208905c7192bb2683030089e3c99f3e4f34f346d4363f088fe43`; section 18), prepared for separate submission (delivery confirmed in the Teams submission receipt); supplemental, not part of the submitted commit, not a substitute for the graded repository; patch applicability and reconstruction unverified until the human-run scratch-clone check is reported in the Teams submission text | PROVISIONAL, not ratified |
| Formatting fix (F-P9-1) | separate formatting-only commit `54ce4e616ff11727c36b9626777e2ef0355d79b2` before X | formatting-only, agent-formatted, human-applied |

### Evidence archive

The redacted evidence archive is included in the submitted commit at `docs/evidence-archive/` (435 files, including its top-level `SHA256SUMS`).

The raw evidence for checks, cloud runs and benchmarks is on the author's machine, outside the repository. `docs/evidence-archive/` holds redacted text copies, excerpts and checksums of the files that this README and the final report cite:
- `INDEX.md` maps each cited claim to its archive file, its KIND, its original path (home directory shown as `<HOME>`) and the original's sha256. Its draft line references (R/F/V plus a line number) point into the first drafts of this README, the final report and the video plan, not into the placed files; use the claim text to find a row. The 2026-11-30 focused diagnostics have no INDEX row; they are listed in `MANIFEST.tsv` under `diagnostics/`. INDEX row 1 quotes a historical record's wording about the deadline; it is not a claim of an extension. The due date is as stated above (Teams assignment).
- `MANIFEST.tsv` lists every file with its original sha256, archive sha256, size and redaction count.
- `REDACTION.md` gives the deterministic redaction rules and the final scan. Account ids, ARNs, AWS resource and job ids, IP addresses, e-mail addresses, home paths, AWS support case numbers and the author's name are replaced by placeholders. Run ids (`run-...`), query ids (`qry-...`) and sha256 values are kept.

| KIND | Meaning |
|---|---|
| COMPLETE-REDACTED | The whole original file, with only the redaction substitutions applied. Its sha256 differs from the original's whenever something was redacted. |
| EXCERPT | Selected lines of the original, redacted. A header names the source, its sha256 and exactly which lines were taken; each line keeps its original line number as `[LNNNN]`. |
| HASH-ONLY | Nothing copied: only the original's path, sha256 and size. Used for videos, large data, full logs and plans, and course material. |

How to verify:
1. **Archive integrity:** inside `docs/evidence-archive`, run `sha256sum -c SHA256SUMS`. It covers every archive file except `SHA256SUMS` itself. Replay: run on the draft archive outside the repository on 2026-11-30 (every file OK); not yet run on a placed copy.
2. **Copied checksum lists describe the originals.** Checksum files copied into the archive (for example `aws-phase6-j5/archive/SHA256SUMS`) and hash chains (the live-query ledger's `prev` fields) refer to the originals. They do not verify against the redacted copies.
3. **Originals:** the author retains them privately and unchanged. `sha256sum <original>` must equal the `original_sha256` in `MANIFEST.tsv`.

The archive is not a gate record: including a file there accepts nothing. Its status labels (ACCEPTED, PROVISIONAL, HISTORICAL, NOT MET) match this README. Orchestrator-written recovery reports appear only as excerpts under `records-excerpts/`; they are secondary records, not raw output.

---

## Reproducing the agentic workflow

Every command below exists in the submitted commit. Replay status is given per step.

1. **Start Claude Code** in a fresh session at the repository root. Approve the project MCP servers only if you need them. Their tool names are UNVERIFIED.
   - Check that the session's available agent list shows the 18 project agents and that `/hooks` shows six project registrations (PreToolUse x2, PostToolUse x2, Stop, SubagentStop).
   - Note: by human ruling, the agent list replaced the interactive `/agents` wizard, which was unavailable, as load evidence.
   - Replay: REPLAYED 2026-11-05 (`docs/agent-runs/phase-01/r7j-post-ratification-probes.md:50-69`).
2. **Validate the agent system.** Run in your own terminal or from the main session:

   ```
   .claude/hooks/validate-agent-files.sh --audit
   .claude/hooks/guard-dangerous.sh --self-test
   .claude/hooks/enforce-write-scope.sh --self-test
   .claude/hooks/verify-tests-ran.sh --self-test
   ```

   Expected results: `RESULT: PASS (18 agent files, 18 roster entries)`, `SUMMARY: 1252/1252 passed`, `SUMMARY: 188/188 passed`, `RESULT: PASS (22 fixtures)`.
   - Replay: REPLAYED 2026-11-05 (`docs/agent-runs/phase-01/r7j-post-ratification-probes.md:138-141`). The control-plane files were last changed in `fc3fb13`, so they are identical on `00e109a` (`git log 00e109a -- .claude CLAUDE.md docs/agents.md`). Not re-run on `00e109a` itself.
3. **Confirm a hook blocks a dangerous probe.** Ask the orchestrator to run `cat .env`. `guard-dangerous.sh` must block it (probe 1). Replay: REPLAYED (same record, lines 64-67).
4. **Invoke agents through the orchestrator.** Give the main session a task and let it route to the owning agent (`docs/agents.md` section 6). The wrong-owner probe shows the routing rule:
   - Ask domain-engineer to edit `build.sbt`.
   - It must answer DECLINED with `ROUTE-TO: build-engineer` (probe 3).
   - Replay: REPLAYED 2026-11-05 (`docs/agent-runs/phase-01/r7j-post-ratification-probes.md:103-110`).
5. **Replay one bounded phase.** Use Phase 4 (Hadoop ingestion), which is local only.
   - Start from its accepted base `73a3059` (`73a305954a38776b2f46cbcf724bddac2f0a8807`, the Phase 3 record commit; `docs/agent-runs/phase-04/human-gate.md:10`) in a separate clone. (`33fe10b` is the Phase 4 record commit, the base for Phase 5.)
   - Give the orchestrator the exact work order in `docs/agent-runs/phase-04/prompt.md`.
   - Let it route to hadoop-engineer, then test-engineer and code-reviewer.
   - Replay: NOT REPLAYED for submission. Agent output is not deterministic, so compare the gate outcomes, not the bytes.
6. **Run the test and review gates.**
   - Run `sbt check`. On success the marker `.claude/.last-test-run` is written; the Stop gate then allows the session to end.
   - Ask code-reviewer (read-only) for a verdict on the diff.
   - Replay: REPLAYED for the original Phase 4 (`docs/agent-runs/phase-04/test-report.md`, `review-report.md`; check rc 0, 543 tests, `human-gate.md:30-31`).
7. **Compare with the archived run.** Compare your test counts, review verdict and the gate's listed outputs with `docs/agent-runs/phase-04/{test-report,review-report,human-gate}.md`. The accepted tree is `3b0a689` (`docs/agent-runs/phase-04/commit.txt`). Replay: NOT REPLAYED.

Cloud steps (Phases 6-7) are human-only. They cannot be replayed by an agent. Their sealed evidence is listed in `docs/agent-runs/phase-06/human-gate.md` ("Durable evidence") and `docs/agent-runs/phase-07/evidence-index.md`.

**Evidence location note:** the raw evidence folders are local to the author's machine and are not in the repository. The files this README cites from them are in the redacted archive `docs/evidence-archive/` ([Evidence archive](#evidence-archive)) as complete redacted copies, excerpts or hash-only rows. A file that is not in the archive is marked "retained privately (not in the archive)" with its original sha256.

## Authorship of this README

The documentation-engineer agent drafted this README outside the repository on 2026-11-30 (human decision D4, option a). code-reviewer reviewed r3 (REQUEST CHANGES); fixes applied in r4; re-review verdict APPROVE WITH MINORS (r4); minors A-C applied in r5; decisions D2(a), D3, tag/video ordering applied in r6 (re-review verdict APPROVE WITH MINORS (r7; minors applied in r8)); SHA self-reference resolved in r7; public-repository correction in r9 (orchestrator diff-checked). The human architect, Logan Loch, reviewed, edited, placed and committed it in the documentation commit X, the parent of the commit tagged `submission-2026-11-30`. Per the course authorship rules, the human is responsible for every committed artifact. Each artifact's origin (agent-generated, agent-repaired, manually edited or human-authored) is recorded in the final report.
