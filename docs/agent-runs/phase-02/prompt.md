# Phase 2 - Human work orders and rulings (bootstrap build)

- **Phase:** Phase 2 rev3, local build bootstrap
- **Decided by:** Logan Loch, human architect
- **Assembled by:** the main orchestrator session, at the human architect's request, without subagents
- **Assembly date:** 2026-11-07
- **Content:** the human's instructions as given in the session. Text marked **EXACT** is quoted verbatim from the human's messages. Text marked **SUMMARY** is the orchestrator's condensed record of a longer message. Nothing here is invented, and earlier prompt text that is not reproduced is listed as omitted.

## Starting point
- HEAD and `origin/main`: `bf13a9138e578e5b61b558f29c13437906a5e176` (R7j fresh-session probe evidence, committed and pushed by the human).
- Phase 1 control plane, R7j, ratified. O2 and O6 open.

## 1. Phase 2 rev3 build evaluation work order (EXACT)

> Begin Phase 2 rev3 build evaluation under the following work order. This authorizes scratch-only prototypes and evidence gathering, not repository implementation.
>
> Starting state
> Confirm the repository is clean at bf13a91 and matches origin/main. Read CLAUDE.md, docs/agents.md, build-engineer.md, dependency-updater.md, and the committed R7j records. R7j’s ratified ownership and ledger contracts are in force despite stale PENDING labels. Do not edit those labels or reopen factory amendments.
>
> Use one fresh project build-engineer for the evaluation. Resume that same agent for follow-ups. Route any ledger creation through dependency-updater using its required full-file Write workflow; do not give build-engineer ownership of the ledger.
>
> Rulings
> 1. Candidate markTestRun may execute only inside the isolated scratch prototype during this evaluation. Its scratch marker is experimental output, never accepted repository test evidence. Do not create the repository marker. The eventual implementation requires review and human ratification.
> 2. Preserve the existing seven-module graph and required project IDs, including sparkAnalytics. No cross-module tests project, new dependency edges, or module-local build code. Keep settings in root build.sbt and project/**.
> 3. Keep project MCP servers disabled. No deployment, infrastructure apply, image push, credential access, or changes to permissions. O2 and O6 remain unresolved.
> 4. Do not modify repository files or docs/agent-runs/**. Stop and report any hook block without retrying through an alternative mechanism.
>
> Reconstruct the evaluation
> The former rev3 prototype and raw logs were lost in the reboot. Treat historical summaries as leads, not current test evidence. Start in a new empty scratch directory, with isolated caches and prototype outputs. Record the exact environment isolation and commands; do not claim the result covers every user environment.
>
> Recheck these previously requested pins rather than silently substituting newer versions:
> - sbt 1.13.0, Scala 3.3.7, scala-library 2.13.17;
> - Spark 4.1.1 and Hadoop 3.4.2;
> - MUnit 1.3.3, SLF4J 2.0.17, Logback 1.6.6;
> - scalafmt 3.11.5, sbt-scalafmt 2.6.2, sbt-assembly 2.5.0, sbt-native-packager 1.13.0.
>
> Verify artifact existence and compatibility with primary metadata and actual prototype results. No dependencyOverrides. Explain exclusions and resolved versions, especially Logback/SLF4J and Scala libraries. Report an unavailable or incompatible pin instead of changing it without a ruling.
>
> Continue only the previously scoped read-only network access: Maven Central, necessary sbt launcher sources, Docker Hub authentication/manifest metadata, and public AWS EMR release documentation. Record endpoints and commands. No Docker pull or push.
>
> Required evidence
> - Exact ledger grammar and expected key-set validation, including missing, extra, duplicate and invalid values, and changes after build load.
> - Plain sbt check through the installed /usr/bin/sbt runner, with isolated caches and no custom replacement runner.
> - Formatting, compilation and tests must succeed before markTestRun writes its marker. Direct invocation must enforce the same gates. Failed checks must not refresh an existing marker.
> - Positive and negative cases for formatting, compilation, tests, graph validation, ledger validation, and unsafe marker paths.
> - A strong fmt negative control: a compiling but deliberately unformatted scratch module source must remain byte-identical and still fail formatting after sbt fmt. Record source manifests and marker state before and after.
> - Spark/Hadoop local execution and assembly contents, distinguishing bundled Scala libraries from provided platform dependencies. Use only permitted inspection commands; report blocked inspection.
> - A pinned linux/amd64 Java 17 runtime image manifest, distinguishing its platform manifest digest from an index digest. Keep base-image configuration outside the library/plugin ledger. Clearly separate metadata/staging checks from Docker execution.
> - Generated-file ignore rules that prevent build outputs from being mistaken for changed source by the Stop gate.
> - The proposed ownership-separated repository file list and implementation order.
>
> Keep raw logs and a progress record in scratch. Report exact commands, exit codes, resolved versions, limitations, file hashes, and remaining decisions. Do not repeat Phase 1 suites without a new relevant reason.
>
> Finish by presenting the evaluation and proposed implementation for review. Do not apply it, stage, commit, push, write human evidence, or begin another factory amendment.

## 2. Rulings during the scratch evaluation (SUMMARY, in order)

1. **Hook block 1** (a relative redirect after a `cd` that could fail): use literal absolute output paths and guard every directory change with an explicit failure exit. Use the installed `/usr/bin/sbt` directly, with no wrapper script. Disposable scratch git is allowed, with staging only. The changed-after-load test is coordinated through dependency-updater, with a bounded sbt session; dependency-updater also performs the restoration. Corrected fmt meaning: `fmt` formats build-definition files only, and the module-source fmt negative control is mandatory. The phase A proposals are evaluation choices only.
2. **Hook block 2** (an `env` dump), option (b): "exact environment" means the inputs explicitly supplied to each invocation. Inherited variables are not dumped or enumerated; this is not a hermetic claim. Project-ID mapping (EXACT): "core → modules/core; hadoop → modules/hadoop; entityResolution → modules/entity-resolution; sparkAnalytics → modules/spark; storage → modules/storage; rag → modules/rag; services → modules/services; root → aggregate-only root". Use `hadoop`, not `hadoopIngest`.
3. **Hook block 3** (loop-variable paths): build case trees one literal-path Bash call per case. Copy no caches, targets or markers. build-engineer creates no ledger, and any ledger creation goes through dependency-updater. Existing markers are established only by successful builds. Investigate the build.sbt fmt anomaly. Hadoop SLF4J needs execution and assembly evidence.
4. **Hook block 4** (unzip with a trailing exit capture): one exact permitted listing per jar. One corrected `services/Docker/stage` run, after confirming that `dockerVersion` and `dockerApiVersion` are None and analysing the plugin. Use the platform-manifest digest and `linux/amd64` in every FROM. No Docker CLI operation.
5. **Hook block 5** (unzip with `2>`), option (a): the exact listing form with a stdout-only redirect. The stderr-parser explanation is UNVERIFIED, and the hook is not to be investigated.
6. **Review step:** freeze a nine-file inventory and correct the evaluation report against the logs. One fresh code-reviewer reviews it read-only. Stop before applying.
7. **Bounded scratch revision rev2 (EXACT decisions excerpt):** "A bootstrap with zero application sources and zero tests is acceptable when explicitly labelled. Do not add placeholder tests merely to obtain a nonzero count." and "The 12 ledger entries originated as build-engineer’s request, routed through the orchestrator to dependency-updater. Record that provenance." Required changes: formatter dialect scoping; full-reference graphCheck; a narrowed .gitignore; a fresh ledger read before the marker write; corrected comments (the ledger comment by dependency-updater only). Targeted validation only.

## 3. Ratification and application order (EXACT)

> I ratify the Phase 2 rev3 rev2 nine-file candidate for the local build bootstrap, with the exact hashes below.
>
> I explicitly ratify the check alias and markTestRun implementation as the legitimate generator of .claude/.last-test-run. This includes the final fresh ledger read, gate ordering and marker-path checks.
>
> I accept the documented formatter scope/portability limitations and remaining evidence gaps for this bootstrap. A successful run with no application sources or tests must be reported as “PASS — bootstrap only, 0 module sources, 0 tests.” It is not application validation.
>
> The dependency pins, project IDs, module graph, build-only fmt and disabled Docker publishing are approved as implemented in this candidate. Deployment-specific assembly policy, cluster logging, Docker runtime compatibility and deployment target selection remain unresolved. O2 and O6 remain open.
>
> Frozen files and SHA-256:
>
> build.sbt
> 4d9e84bea757a7542316259c5c6d5267a020573628f2151bccc6aaa8104bc9c3
>
> .scalafmt.conf
> 906ef56829e92e5f5c2b1eb20b6b23ea3dcd2dca6373d62c9abea906df864c44
>
> .gitignore
> b39f01ad98a2a107ed408b810167484b75cf36b6495d5c68274f893a248a1dae
>
> project/build.properties
> 2aa36619b308c66c61f629a6fc3d69d03e46ee3a334933819dc6e59adc0e1479
>
> project/plugins.sbt
> ef46b53e7e63108f2dfe1ed64b35cdf21446ea90430a26879495d90817dae24d
>
> project/ledger-shared.sbt
> 2b1cdab268b7cb0bd07a27612dd4778688fd5dfb45cbe6c926eabb976133529f
>
> project/ScholarchainBuild.scala
> ccbce2d25ea9385c886e22be885cbef6142eb8567a44c98371985b6df9333356
>
> project/project/Ledger.scala
> 41d0969910a1ea09f5e83573926ec7d8bbc89e905a001d490775b2119f163cf0
>
> dependency-ledger/versions.properties
> 87de629e2e01c2ee4d0a678afa0c27fc6ecdf8c75312cb8741201fd323255823
>
> Apply through the owners:
> 1. Confirm the repository is clean, HEAD and origin/main are bf13a9138e578e5b61b558f29c13437906a5e176, the nine destination files do not exist, and the scratch candidates match these hashes.
> 2. dependency-updater writes the exact ledger using its full-file Write workflow.
> 3. build-engineer writes the eight exact build files using its authorized tools. No scratch application or test fixtures are copied.
> 4. Verify all nine repository files match the ratified bytes before running the build. If a hook or formatter changes them, stop and report the difference.
> 5. Run the first repository sbt check through the installed runner, retaining the previously authorized cache isolation and recording the exact invocation and exit code. Do not dump inherited environment variables.
> 6. Report the actual source and test counts, marker creation, and whether the generated outputs and marker are ignored.
> 7. Recheck all nine hashes, run the documented read-only ledger validation and git diff --check, and show repository status including untracked files. Check whitespace in the new files too; ordinary git diff --check alone does not cover untracked files.
>
> Stop after application and bootstrap verification. Do not write repository evidence, stage, commit, push, run probe 10, add module code, change permissions or start another factory amendment. Do not directly create or modify the marker. Stop and report any hook block or unexpected result.

## 4. Advisory-gate orders (SUMMARY)
- **First order:** complete dependency-updater's gate. Read-only public advisory lookups (GitHub Advisory Database, OSV) by the main session, covering the exact 12 entries and the sbt launcher. Record coordinates, versions, sources, method, date, IDs, ranges and failures. State transitive coverage exactly. Make no dependency changes. dependency-updater assesses; code-reviewer reviews.
- **Second order (after dependency-updater's `git -C` hook block):** leave the hook unchanged and record the cause as UNVERIFIED. Look up `org.scalameta:scalafmt-core_2.12@3.11.5` in GHSA. Correct the relevance conclusions using the h01 SparkUI facts. Distinguish module-classpath, active-tool and cache-only presence. Do not dismiss findings for Test or Provided scope. The reviewer states completeness, blocking status and the decisions required, separately.

## 5. Limited execution decision and probe 10 (EXACT)

> Limited execution decision
> I authorize use of the currently ratified sbt toolchain for probe 10 and the final restoration check, acknowledging the reported unresolved tooling advisories. This is limited to local build validation with no module application sources or tests, no untrusted input, and the existing isolated caches.
>
> I do not authorize further Spark/Hadoop application tests, deployment, scanner installation, dependency overrides or broader acceptance of the reported vulnerabilities. Those decisions remain open.
>
> Probe 10
> Use the same build-engineer, preserving its ownership. Use only an existing build-engineer-owned Scala build file, preferably project/ScholarchainBuild.scala. Do not create application sources or copy scratch stand-ins.
>
> 1. Record the nine ratified hashes, current marker contents and timestamp, repository status and the absence of module sources/tests.
> 2. Make a harmless comment-only change to the selected build file. Confirm its modification time is strictly newer than the marker; do not manipulate the marker.
> 3. Exercise an actual build-engineer SubagentStop before running check. Capture the live hook outcome. A synthetic hook invocation or an agent refusal is not equivalent evidence. Do not disable the hook or deliberately force repeated stops.
> 4. Run the ratified check. Confirm success, zero module sources/tests and a refreshed marker. Record the subsequent live stop outcome.
> 5. Make a temporary deliberate compilation error in the same owned build file and run check. Confirm failure and that the marker’s contents and timestamp remain unchanged.
> 6. Restore that file byte-for-byte to its ratified content using the owner’s authorized Write/Edit tool. Verify all nine hashes, then run a final successful bootstrap check so the marker corresponds to the restored files.
>
> These temporary changes are authorized only for this probe. Do not alter the marker-writing logic or other behavior intentionally. Preserve the original file content before starting and restore it even if a check fails unexpectedly. If a tool hook blocks an operation, stop and report; do not work around it.

The same message also ordered the advisory closeout (SUMMARY): incorporate E1-E6 into a new current summary and findings table, keep the launcher attribution UNVERIFIED unless existing evidence establishes it, and have dependency-updater issue its final status.

## 6. Evidence closeout order (SUMMARY)
The human authorized the main orchestrator, acting at the human's request, to write five human-owned evidence files under `docs/agent-runs/phase-02/` (`prompt.md`, `agent-report.md`, `review-report.md`, `test-report.md`, `human-gate.md`), plus a compact scratch extract of the live hook events. No commit.txt, no invented commit hash, no edits to older evidence or implementation/constitutional files, no staging, commit, push, probes or subagents.

## Omitted
- The full text of the intermediate ruling messages in section 2 and of the advisory orders in section 4 is not reproduced. They are summarized above, and only short phrases are quoted exactly.
