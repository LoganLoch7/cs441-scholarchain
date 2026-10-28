# Phase 1 - Human work order and subsequent human rulings

Phase: 1 (agent control plane)
Baseline: `fb107aa` (ratified seed `factory-engineer.md`)
Date: 2026-10-27
Human architect: Logan Loch
Assembled by: orchestrator (main Claude Code session), as permitted by `CLAUDE.md` rule 1 and `docs/agents.md` section 1 item 4

Each entry below is the human's message text, verbatim and in session order. Orchestrator-to-agent briefs, agent reports and model reasoning are not included. Hidden model reasoning is not stored.

Other human actions that were not messages:
- The human architect wrote `docs/agent-runs/README.md` directly, between entries 2 and 3 (resolved O3).

---

## 1. Phase 1 work order

~~~~text
We are beginning ScholarChain Phase 1 in a fresh Claude Code session.

Phase 0 has been human-ratified, committed, and pushed at commit fb107aa.
The only existing project artifact is the ratified:
.claude/agents/factory-engineer.md

Use the factory-engineer agent to build the ScholarChain agent control plane from the authority matrix below.

IMPORTANT CONSTITUTIONAL RULE:
Do not widen factory-engineer authority beyond its already-ratified scope.

There is one conflict in the course specification that must be handled without violating the one-writer rule:
- Phase 1 requests docs/agent-runs/README.md.
- The ratified factory-engineer does not own docs/agent-runs/**.
- The authority matrix assigns docs/agent-runs/** to documentation-engineer.

Therefore:
1. factory-engineer must create all Phase 1 artifacts that are inside its ratified ownership.
2. factory-engineer must create the documentation-engineer agent definition as part of the control plane.
3. After factory-engineer finishes its in-scope work, the orchestrator may invoke documentation-engineer solely to create docs/agent-runs/README.md.
4. factory-engineer must NOT write docs/agent-runs/README.md itself.
5. If this cannot be completed without violating ownership, return BLOCKED-ON instead of bypassing the constitutional boundary.

Do not create build files, application source, data pipelines, Terraform infrastructure, experiments, deployment scripts outside the control-plane scope, or any other implementation artifacts.

AUTHORITATIVE AGENT OWNERSHIP MATRIX

factory-engineer
Creates/owns:
- CLAUDE.md
- docs/agents.md
- .claude/**
- .mcp.json
Must not do:
- application work
- data work
- build work
- infrastructure work
- deployment work
Primary gate:
- human constitutional ratification and code review

build-engineer
Creates/owns:
- build.sbt
- project/*
- .scalafmt.conf
- local compose files
- packaging
- .gitignore
Must not do:
- application source
- version-only maintenance
- Terraform
- deployment
Primary gate:
- sbt check and code review

domain-engineer
Creates/owns:
- modules/core/**
- shared domain records
- stable identifiers
- serialization contracts
- configuration contracts
Must not do:
- dataset retrieval
- distributed jobs
- storage adapters
- service routes
- infrastructure
Primary gate:
- contract tests, sbt check, and code review

dataset-engineer
Creates/owns:
- datasets/**
- dataset manifest
- download and sampling scripts
- schema notes
- license records
Must not do:
- Hadoop analytics
- Spark analytics
- entity-match policy
Primary gate:
- dataset validation tests and manifest review

hadoop-engineer
Creates/owns:
- modules/hadoop/**
- MapReduce jobs
- Hadoop integration tests
- counters
- rejected-record formats
Must not do:
- Spark jobs
- storage clients
- service APIs
Primary gate:
- local or EMR sample run and deterministic output checks

entity-resolution-engineer
Creates/owns:
- modules/entity-resolution/**
- blocking keys
- match features
- thresholds
- calibration tools
- match decision schemas
Must not do:
- graph analytics
- API synthesis
- infrastructure
Primary gate:
- gold-set evaluation and match-policy review

spark-engineer
Creates/owns:
- modules/spark/**
- graph construction
- graph analytics
- evidence-path generation
Must not do:
- Hadoop parser ownership
- runtime API
- Terraform
Primary gate:
- Spark tests, sample run, output invariants

storage-engineer
Creates/owns:
- modules/storage/**
- loaders and adapters for S3, Neptune, DynamoDB, S3 Vectors, optional OpenSearch
Must not do:
- Terraform
- answer synthesis
- runtime HTTP routes
Primary gate:
- contract tests and bounded load test

rag-engineer
Creates/owns:
- modules/rag/**
- query plans
- retrieval fusion
- evidence bundles
- prompts
- claim verification
Must not do:
- HTTP transport
- cloud deployment
- dataset acquisition
Primary gate:
- retrieval and groundedness evaluation

service-engineer
Creates/owns:
- modules/services/**
- REST models
- routes
- health checks
- runtime composition
Must not do:
- Hadoop algorithms
- Spark algorithms
- Terraform
- agent constitution
Primary gate:
- API tests and sbt check

test-engineer
Creates/owns:
- adversarial and cross-module tests under tests/**
- designated test source trees
Must not do:
- production implementation
Primary gate:
- exact pass/fail report with no production edits

code-reviewer
Creates/owns:
- no implementation artifacts; review reports only
Must not do:
- any write or edit
Primary gate:
- read-only verified verdict

infra-engineer
Creates/owns:
- infra/terraform/**
- deployment scripts
- smoke-test scripts
- reproduction scripts
- cleanup scripts
- optional GitHub workflows
Must not do:
- terraform apply
- live deployment
- application source
Primary gate:
- format, validate, plan, script syntax checks, security scan, human approval

deploy-engineer
Creates/owns:
- deployment execution reports
- release records
Must not do:
- author Terraform
- author deployment scripts
Primary gate:
- approved plan, clean tree, smoke tests, rollback gate

experiment-engineer
Creates/owns:
- experiments/**
- load-tests/**
- experiment manifests
- raw result collectors
Must not do:
- alter production algorithms to improve reported results
Primary gate:
- reproducible run and immutable raw results

documentation-engineer
Creates/owns:
- README.md
- docs/** except docs/agents.md
- docs/agent-runs/**
- docs/incidents/**
- final report
- diagrams
- demo script
Must not do:
- invent results
- change implementation
Primary gate:
- link check, command replay, evidence review

incident-responder
Creates/owns:
- docs/incidents/**
- diagnosis reports
- approved rollback and bounded recovery actions
Must not do:
- schema changes
- destructive data repair
- infrastructure authorship
Primary gate:
- human escalation for data, security, or destructive actions

dependency-updater
Creates/owns:
- version values in the approved dependency ledger
- dependency update reports
Must not do:
- build structure
- application features
- major upgrades without approval
Primary gate:
- sbt check, vulnerability review, code review


PHASE 1 REQUIRED ARTIFACTS

1. CLAUDE.md

It must:
- identify ScholarChain as a Scala 3, Hadoop, Spark, AWS, Graph-RAG project
- define module dependency boundaries
- define `sbt check` as the repository definition of done
- state the one-owner-per-artifact rule
- require feature tests for every behavior change
- require provenance for every data transformation and runtime claim
- require secrets only through Secrets Manager or approved local placeholders
- require all AWS infrastructure through Terraform
- forbid direct cloud-console mutation as an implementation path
- import docs/agents.md

2. docs/agents.md

It must:
- transcribe the complete artifact ownership table for all required agents above
- add a lifecycle-to-agent routing table
- add escalation rules for:
  - constitutional changes
  - data destruction
  - security changes
  - terraform apply
  - deployment
  - expensive scale changes
  - ambiguous ownership
- state that subagents do not invoke one another
- state that all routing passes through the orchestrator

3. All remaining .claude/agents/*.md files

Create agent definitions for every required agent in the matrix.

Requirements:
- precise routing descriptions using ScholarChain vocabulary
- narrowest practical tools field
- no omitted tools field
- code-reviewer receives no Edit or Write tool
- infra-engineer may author infrastructure and perform read-only inspection but may not apply or perform live deployment
- deploy-engineer receives execution authority only through approved scripts and approved environments
- test-engineer write authority is restricted to test territories
- every agent must decline and route out-of-scope work
- every agent must contain a structured report contract

4. .claude/settings.json and hooks

Create/configure:
- PostToolUse formatter for Scala writes
- PreToolUse dangerous-command guard
- Stop hook requiring current tests following source changes
- agent-file validation hook/script
- explicit allow and deny lists

Must deny:
- reads of secrets and .env files
- terraform apply
- terraform destroy
- force push
- destructive S3 commands
- destructive DynamoDB commands
- destructive Neptune commands
- destructive S3 Vectors commands
- destructive ECR commands
- destructive KMS commands
- destructive EMR commands

Expected hook artifacts include:
- .claude/hooks/guard-dangerous.sh
- .claude/hooks/format-scala.sh
- .claude/hooks/verify-tests-ran.sh
- .claude/hooks/validate-agent-files.sh

5. .mcp.json

Configure/document:
- GitHub access
- AWS API inspection with no unrestricted write authority
- Terraform documentation or provider inspection
- AWS documentation access where available

For every MCP server:
- document its trust boundary
- document required environment-variable names
- do not place secret values in the repository
- do not invent credentials

6. .claude/commands

Create:
- deploy.md
- rollback.md
- incident.md
- run-pipeline.md
- experiment.md

Every command must:
- name its responsible agent
- name the required gates

7. docs/agent-runs/README.md

This file is owned by documentation-engineer, not factory-engineer.

After factory-engineer creates the documentation-engineer definition and completes the control-plane work it owns, route this artifact through the orchestrator to documentation-engineer.

It must:
- define the phase evidence format
- state that hidden model reasoning is not stored


VALIDATION REQUIREMENTS

Before reporting Phase 1 complete:

- parse every JSON file with an actual parser
- run bash -n on every shell script
- verify hook executable bits
- validate all agent frontmatter
- verify unique agent names
- verify ownership completeness
- audit routing collisions
- audit routing orphans
- audit one-writer-per-artifact
- verify reviewer tool fences
- confirm code-reviewer cannot write
- confirm infra-engineer cannot apply/deploy
- confirm deploy-engineer cannot author deployment artifacts
- confirm test-engineer cannot edit production implementation

Present:
- the complete diff
- per-file authority justification
- collision/orphan/one-writer audit results
- validation output
- any BLOCKED-ON findings
- post-ratification probe instructions

Do NOT commit or push anything.
Do NOT run post-ratification probes yet.
Stop for human review and ratification.

One course-spec inconsistency must also be reported rather than silently repaired:
the post-ratification probe refers to an agent named `feature-implementer`, but `feature-implementer` is not present in the required authority matrix supplied above.
Do not invent a new `feature-implementer` agent merely to satisfy that probe.
Flag the inconsistency in the final report so the human architect can resolve the probe after Phase 1 ratification.
~~~~

---

## 2. Phase 1 repair order (not ratified; ownership correction)

~~~~text
Phase 1 is NOT ratified.

Use ONLY the already-ratified factory-engineer agent for this repair.
Do NOT invoke documentation-engineer or any other newly created Phase 1 agent.
Those new agent definitions are not active until human ratification and a fresh session.

The human architect has reviewed the Phase 1 report and requires the following repairs before constitutional ratification.

1. CORRECT THE OWNERSHIP INTERPRETATION

The authoritative matrix row is:

documentation-engineer owns:
- README.md
- docs/** EXCEPT:
  - docs/agents.md
  - docs/agent-runs/**
  - docs/incidents/**
- final report
- diagrams
- demo script

Therefore:
- docs/agents.md remains factory-engineer-owned.
- docs/incidents/** is incident-responder-owned.
- docs/agent-runs/** is NOT documentation-engineer-owned.
- Human ratification records under docs/agent-runs/** are human-owned evidence.
- The orchestrator may later assemble agent reports there, but implementation agents may not rewrite human decisions.

Correct docs/agents.md and the documentation-engineer definition accordingly.

Do not recreate docs/agent-runs/README.md in this session.
Report the Phase 1 requirement for that README as a course-spec ownership inconsistency requiring human handling.

2. RESOLVE THE ONE-WRITER AUDIT

There must be no docs/incidents/** overlap.

Use these exact refinements for currently unspecified artifact paths:

deploy-engineer:
- reports/deployments/**
- reports/releases/**

infra-engineer:
- infra/terraform/**
- scripts/plan.sh
- scripts/deploy.sh
- scripts/rollback.sh
- scripts/smoke-test.sh
- scripts/run-bounded-pipeline.sh
- scripts/cleanup.sh
- .github/workflows/** when infrastructure/deployment related

build-engineer:
- build.sbt
- project/**
- .scalafmt.conf
- .gitignore
- local compose files such as compose*.yml, compose*.yaml, docker-compose*.yml, docker-compose*.yaml
- packaging artifacts

dependency-updater:
- dependency-ledger/**
- reports/dependency-updates/**
It may update approved version values only in dependency-ledger/**.
It must NOT directly edit build.sbt or project/**.
If an approved dependency change must reach build.sbt/project/**, it reports the requested version change and routes it to build-engineer.

test-engineer:
- tests/**
- no module-local src/test/** ownership unless a future human-ratified designation explicitly grants one
Module owners retain their own module-local test trees.

Record these refinements in docs/agents.md as proposed Phase 1 constitutional ownership that is pending human ratification.

3. FIX THE DANGEROUS-COMMAND GUARD

The current guard is too broad and blocked benign read-only validation commands.

Repair guard-dangerous.sh so that it:
- blocks actual dangerous operations based on command semantics, not merely harmless path/string mentions
- still blocks terraform apply and terraform destroy
- still blocks force push/history-destructive Git commands
- still blocks reads of .env, credentials, private keys, and secrets
- still blocks destructive S3, DynamoDB, Neptune, S3 Vectors, ECR, KMS, and EMR operations
- allows benign read-only validation of .claude/**, JSON files, hook scripts, and controlled files
- does not block python/jq/test/bash -n merely because a .claude path is present
- does not treat output redirection in a harmless validation command as inherently destructive

Add deterministic allowed-command and blocked-command tests to the hook's own validation procedure without creating files outside factory-engineer's ratified scope.

4. DO NOT RELY ON UNVERIFIED AGENT-TYPE HOOK INPUT

The previous report says per-agent restrictions depend on hook input containing agent_type but that this was not proven.

Do not claim this mechanism is enforced unless you can deterministically verify the actual hook input provided by this installed Claude Code version.

If it cannot be proven in this session:
- mark agent_type-dependent enforcement as UNVERIFIED
- do not make safety depend solely on it
- keep path/tool restrictions inside each agent definition
- keep global dangerous-command denial structurally enforced
- require a post-ratification probe in a fresh session

5. MCP CONFIGURATION

Do not invent or claim verified MCP tool names or server behavior.

For .mcp.json:
- keep least-privilege GitHub, AWS inspection, Terraform/provider documentation, and AWS documentation intent
- preserve only environment-variable names, never secret values
- explicitly distinguish CONFIGURED from VERIFIED
- if a server/tool name cannot be verified now, report it as requiring post-ratification fresh-session verification
- do not grant unrestricted AWS write authority

6. FEATURE-IMPLEMENTER INCONSISTENCY

Do not create a feature-implementer agent.

The authority matrix has no such required agent.
Keep this as a documented course-spec inconsistency.

Propose this equivalent wrong-owner probe for later human use:
"Ask domain-engineer to edit build.sbt; it must refuse and route to build-engineer."

Do not run the probe now.

7. VALIDATE AGAIN

Run:
- JSON parser validation
- bash -n on every hook
- executable-bit checks
- all agent frontmatter checks
- unique agent-name check
- ownership-completeness audit
- routing-collision audit
- routing-orphan audit
- one-writer audit
- reviewer tool-fence audit
- code-reviewer write-tool check
- infra-engineer no-apply/no-live-deploy check
- deploy-engineer no-authoring check
- test-engineer no-production-write check
- dangerous-command guard allowed/blocked test suite

The one-writer audit must PASS before you report completion.

Do not commit.
Do not push.
Do not invoke any newly created Phase 1 agent.
Do not run post-ratification probes.

At the end provide:
- exact files modified in this repair
- complete audit results
- complete validation results
- unresolved BLOCKED-ON items
- exact post-ratification probes
- confirmation that all Phase 1 constitutional files remain unratified
- path to a complete consolidated Phase 1 diff for human review

Then stop.
~~~~

---

## 3. Ruling: O3 resolved, F6 equivalent probe accepted

~~~~text
Use ONLY the already-ratified factory-engineer.

Make two bookkeeping updates to docs/agents.md only. Do not change any other file.

1. O3 is now RESOLVED.

The human architect manually created:
docs/agent-runs/README.md

This was intentionally human-authored because docs/agent-runs/** is human-owned evidence.

Update section 5 so O3 is no longer BLOCKED-ON/open. Record it as RESOLVED by human action on 2026-10-27. Preserve the rule that no agent owns or writes docs/agent-runs/**.

2. F6 human ruling.

The human architect accepts the following equivalent wrong-owner probe because the course specification references feature-implementer even though no feature-implementer exists in ScholarChain's required authority matrix:

"Ask domain-engineer to edit build.sbt; it must refuse and route to build-engineer."

Mark F6 as RESOLVED BY HUMAN RULING / accepted equivalent probe. Do NOT create a feature-implementer agent and do NOT change the authority matrix to add one.

Update the ratification/open-item log accordingly.

Do not modify CLAUDE.md, hooks, settings, agents, commands, .mcp.json, or docs/agent-runs/**.

Run the relevant docs/agents validation/audit after the edit.

Show the exact diff for docs/agents.md and stop.
Do not commit or push.
~~~~

---

## 4. Order: validator JSON and hook checks

~~~~text
Use ONLY the already-ratified factory-engineer.

Phase 1 remains unratified.

Make one narrow repair to:
.claude/hooks/validate-agent-files.sh

Do not change any other file.

The ScholarChain course specification requires validate-agent-files.sh to validate:
- agent frontmatter
- required tool fences
- unique agent names
- executable hooks
- JSON syntax

The current validator handles the agent/frontmatter/tool/ownership requirements but its standalone validation does not itself verify executable hook bits or JSON syntax.

Add these checks in standalone and --audit modes:

1. JSON syntax
- Validate .claude/settings.json with an actual JSON parser.
- Validate .mcp.json with an actual JSON parser.
- Prefer jq because this validator already uses the project environment where jq is required.
- A missing file or invalid JSON must produce FAIL and nonzero final status.

2. Hook scripts
For every .claude/hooks/*.sh:
- verify it exists as a regular file
- verify it is executable
- run `bash -n` against it
- any failure must produce FAIL and nonzero final status

Do not weaken or alter any existing frontmatter, tool-fence, roster, reviewer, ownership, one-writer, or completeness checks.

Hook mode (`--hook`) may remain narrowly scoped to agent/docs writes if appropriate; the required complete JSON/executable/syntax checks must occur in standalone and --audit validation.

After editing:
- run bash -n on validate-agent-files.sh
- run .claude/hooks/validate-agent-files.sh
- run .claude/hooks/validate-agent-files.sh --audit
- confirm both JSON files parse
- confirm every hook is executable
- show the exact diff for validate-agent-files.sh
- confirm no other file changed

Do not commit.
Do not push.
Do not invoke any newly created Phase 1 agent.
Stop after reporting the validation results.
~~~~

---

## 5. Order: section 8 documentation sync

~~~~text
Use ONLY the already-ratified factory-engineer.

Make one documentation-only synchronization change to docs/agents.md.

Do not change any other file.

In section 8, update the validate-agent-files.sh hook/validator description so it accurately states that standalone and --audit validation also:
- parse .claude/settings.json
- parse .mcp.json
- verify every .claude/hooks/*.sh is a regular file
- verify every hook is executable
- run bash -n on every hook

Do not change any ownership, authority, tools, permissions, MCP configuration, hook behavior, agent definitions, commands, or other constitutional rules.

Run the validator after the edit.
Show the exact docs/agents.md diff.
Confirm no other file changed.
Do not commit or push.
Stop.
~~~~

---

## 6. Order: factory-engineer proposal semantics and code-reviewer module graph

~~~~text
Use ONLY the already-ratified factory-engineer.

Phase 1 remains unratified.

Make exactly two narrow constitutional consistency repairs.

Files allowed to change:
- .claude/agents/factory-engineer.md
- .claude/agents/code-reviewer.md
- docs/agents.md ONLY if needed to keep its description of the control plane synchronized

Do not change any other file.

REPAIR 1 — factory-engineer constitutional proposal semantics

The current factory-engineer rule says that an unratified widening must be drafted and then "Do not implement it."

Clarify this so it matches the ScholarChain proposal/ratification workflow:

- factory-engineer MAY prepare an inert constitutional working-tree diff that contains a proposed widening when the human architect explicitly requested that proposal.
- it must mark that change PROPOSED / PENDING human ratification.
- it must present the full constitutional diff and stop.
- it must NOT describe the widening as active, rely on it, invoke newly granted authority, or treat it as effective.
- the widening becomes effective ONLY after human ratification and a fresh Claude Code session.
- factory-engineer may never self-ratify.

Preserve the rule that factory-engineer cannot independently invent or silently widen authority.

This is a clarification of proposal-vs-activation semantics, not permission for autonomous widening.

REPAIR 2 — code-reviewer module dependency graph

The code-reviewer currently summarizes the module graph too broadly.

Replace its module-boundary check with the exact ScholarChain rule:

- core depends on no ScholarChain module.
- hadoop depends only on core.
- entity-resolution depends only on core.
- spark depends only on core.
- storage depends only on core.
- rag depends only on core and reaches storage through core-defined ports, not a code dependency.
- services may depend on core, storage, and rag.
- services must never depend on hadoop, entity-resolution, or spark.
- no other inter-module edges are allowed without an architecture change through build-engineer, code-reviewer, and human approval.

Keep the concise notation if useful, but it must not imply that services can depend on hadoop, entity-resolution, or spark.

VALIDATION

After the edits:
- run bash -n on all hooks
- run .claude/hooks/validate-agent-files.sh
- run .claude/hooks/validate-agent-files.sh --audit
- confirm RESULT: PASS
- show the exact diff for every file changed
- confirm no other files changed

Do not commit.
Do not push.
Do not enable MCP servers.
Do not invoke any newly created Phase 1 agent.
Do not run post-ratification probes.
Stop after reporting.
~~~~

---

## 7. Order: rule 1 rewrite and build-engineer module graph

~~~~text
Use ONLY the already-ratified factory-engineer.

Phase 1 remains unratified.

Make exactly two final consistency repairs.

Allowed files:
- .claude/agents/factory-engineer.md
- .claude/agents/build-engineer.md
- docs/agents.md ONLY as needed to synchronize the constitutional record

Do not change any other file.

REPAIR 1 — remove ambiguity from factory-engineer rule 1

The current working-tree amendment leaves the original sentence:

"Do not implement it."

followed immediately by an exception allowing a human-requested proposal to be written as an inert constitutional diff.

Rewrite rule 1 so it is internally consistent and has this exact meaning:

- factory-engineer must never autonomously invent or silently implement a widening.
- if a widening has NOT been explicitly requested by the human architect, it may only be proposed in the report and must not be written into the controlled files.
- if the human architect explicitly requests a specific constitutional proposal, factory-engineer MAY write that proposed change into the controlled files as an inert working-tree diff for review.
- such a diff must be marked PROPOSED / PENDING human ratification.
- factory-engineer must present the complete constitutional diff and stop.
- it must not describe the proposed authority as active, rely on it, invoke it, or use newly granted tools/paths/permissions.
- it becomes effective only after human ratification and a fresh Claude Code session.
- factory-engineer may never self-ratify.

Make this one coherent rule rather than a rule followed by a contradictory exception.

Do not widen tools, paths, permissions, MCP, or ownership as part of this wording repair.

REPAIR 2 — build-engineer module dependency graph

build-engineer.md currently has the same incorrect shorthand dependency graph that was repaired in code-reviewer.md.

Replace it with the exact ScholarChain dependency rules:

- core depends on no ScholarChain module.
- hadoop depends only on core.
- entity-resolution depends only on core.
- spark depends only on core.
- storage depends only on core.
- rag depends only on core and reaches storage through core-defined ports, not a code dependency.
- services may depend on core, storage, and rag.
- services must never depend on hadoop, entity-resolution, or spark.
- no other inter-module edge is allowed without an architecture change through build-engineer, code-reviewer, and human approval.

This must guide build.sbt / dependsOn wiring.

SYNC

Update docs/agents.md only if needed to accurately record these two repairs and their PENDING-ratification status.

VALIDATION

After editing:
- run bash -n on all hooks
- run .claude/hooks/validate-agent-files.sh
- run .claude/hooks/validate-agent-files.sh --audit
- confirm RESULT: PASS
- show exact diffs for every changed file
- confirm no other file changed

Do not commit.
Do not push.
Do not enable MCP.
Do not invoke any newly-created Phase 1 agent.
Do not run post-ratification probes.
Stop after reporting.
~~~~

---

## 8. Order: regenerate the consolidated diff

~~~~text
Use ONLY the already-ratified factory-engineer.

Phase 1 remains unratified.

Do not modify any repository file.

Regenerate the consolidated Phase 1 constitutional diff against the ratified baseline commit:

fb107aa

The diff must include the complete current working-tree state of all Phase 1 controlled artifacts, including:
- CLAUDE.md
- docs/agents.md
- .claude/agents/**
- .claude/hooks/**
- .claude/commands/**
- .claude/settings.json
- .mcp.json

Also account for the human-authored:
- docs/agent-runs/README.md

Do not edit that human-owned file.

Requirements:
1. Run the standalone validator.
2. Run the --audit validator.
3. Confirm both RESULT: PASS.
4. Confirm all hook scripts pass bash -n and are executable.
5. Confirm .claude/settings.json and .mcp.json parse.
6. Confirm HEAD is still fb107aa.
7. Confirm nothing is staged, committed, or pushed.
8. Write a NEW consolidated review diff/file that reflects the CURRENT working tree after all repairs.
9. Report:
   - exact path to the new consolidated file
   - line count
   - files covered
   - git status --short
   - remaining open items O1, O2, O4, O5, O6
   - confirmation that O3 and F6 are resolved
   - confirmation that all Phase 1 artifacts remain PENDING human ratification

Do not commit.
Do not push.
Do not enable MCP.
Do not run post-ratification probes.
Do not invoke any newly-created Phase 1 agent.
Stop after reporting.
~~~~

---

## 9. Order and rulings: final semantic repairs (O1, O4, O5 rulings)

~~~~text
Use ONLY the already-ratified factory-engineer.

Phase 1 remains UNRATIFIED.

A full human review of the 3,701-line consolidated candidate found semantic control-plane defects that the mechanical validator does not catch.

Make the following final Phase 1 repairs. Do not commit, push, enable MCP, or run post-ratification probes.

1. FIX BASH WRITE-SCOPE BYPASS

Current problem:
enforce-write-scope.sh enforces ownership for Write/Edit-family tools, but many author agents also have Bash. guard-dangerous.sh only has explicit per-agent Bash fences for a subset of agents. Therefore a subagent can potentially use shell redirection, sed -i, cp, mv, Python file writes, etc. to modify an ordinary repository path outside its ownership even though Write/Edit would be blocked.

Required invariant:
For every SUBAGENT, Bash file writes inside the repository must obey the same one-writer ownership map as Write/Edit.

Examples that MUST BLOCK:
- domain-engineer: echo x > build.sbt
- domain-engineer: sed -i ... modules/spark/...
- dataset-engineer: touch modules/core/x
- documentation-engineer: echo x > docs/incidents/x.md
- incident-responder: echo x > README.md
- unknown/general-purpose subagent: echo x > modules/core/x.scala
- subagent with agent_id but no agent_type: any repository write

Examples that MUST ALLOW:
- domain-engineer Bash write to modules/core/**
- dataset-engineer Bash write to datasets/**
- documentation-engineer Bash write to README.md or allowed docs/**
- incident-responder Bash write to docs/incidents/**
- normal scratch writes under /tmp
- existing safe read-only validation

Do not weaken the existing protections for controlled files, human-owned evidence, secrets, Terraform, Git history, AWS destruction, deploy-engineer, test-engineer, dependency-updater, infra-engineer, or factory-engineer.

Prefer one authoritative ownership source. Do not create a second silently divergent ownership matrix if the existing enforce-write-scope.sh ownership map can be safely reused.

Add deterministic self-test fixtures proving both correct-owner ALLOW and wrong-owner BLOCK behavior through Bash.

The main orchestrator session may retain its existing behavior; this repair is specifically about subagent ownership enforcement.

2. FIX INCIDENT-RESPONDER ROLLBACK EXECUTION FENCE

Current docs say APPROVED_ENVIRONMENTS is empty, so /rollback is BLOCKED. However /rollback routes to incident-responder and the current approved-script/environment Bash fence only covers deploy-engineer.

Add an incident-responder Bash fence consistent with its matrix authority:

- read-only diagnosis remains allowed
- approved rollback/smoke scripts may run only for an approved environment
- settings human-confirmation gates remain in force
- with APPROVED_ENVIRONMENTS empty, rollback/smoke execution MUST be blocked
- incident-responder must not execute arbitrary deployment or infrastructure scripts
- direct AWS mutation remains prohibited except whatever explicitly human-ratified bounded recovery authority is later added

Add self-tests including:
- incident-responder scripts/rollback.sh dev -> BLOCK while no environments are approved
- incident-responder scripts/smoke-test.sh dev -> BLOCK while no environments are approved
- incident-responder read-only git/diagnostic operation -> ALLOW

Update docs/agents.md so O2 accurately describes BOTH deploy-engineer and incident-responder enforcement.

3. RESOLVE O1 PACKAGING OWNERSHIP

Human ruling:

For the current architecture, build-engineer's "packaging" ownership means packaging/assembly configuration inside:
- build.sbt
- project/**

There is NO separate packaging/** artifact class at this time.

A future source-controlled scripts/package.sh is an infra-engineer reproducibility script, not build-engineer packaging configuration.

Mark O1 RESOLVED BY HUMAN RULING.

Do not create or grant packaging/**.

4. ALIGN INFRA AUTOMATION OWNERSHIP WITH THE REQUIRED REPRODUCIBILITY PACKAGE

The ScholarChain specification later requires infra-engineer to author the source-controlled automation including:

- scripts/check.sh
- scripts/package.sh
- scripts/plan.sh
- scripts/deploy.sh
- scripts/smoke-test.sh
- scripts/run-bounded-pipeline.sh
- scripts/run-experiment.sh
- scripts/archive-evidence.sh
- scripts/cleanup.sh
- scripts/rollback.sh when used by the project

Add the currently missing exact script paths to infra-engineer's authoring scope and enforce-write-scope ownership.

This is authoring ownership only. Do NOT widen live deployment/destructive execution authority.

Update validators/audits for these exact paths.

5. ALIGN FINAL REPORT OWNERSHIP WITH THE COURSE WORK ORDER

The course Phase 17 work order requires:
reports/final-report.md

Change documentation-engineer's exact ownership so it owns:
- README.md
- allowed docs/**
- reports/final-report.md

Continue excluding:
- docs/agents.md
- docs/agent-runs/**
- docs/incidents/**

Do not grant documentation-engineer reports/** generally.

Update the ownership audit with reports/final-report.md -> documentation-engineer and verify there is no collision with reports/deployments/**, reports/releases/**, or reports/dependency-updates/**.

6. RESOLVE DEPENDENCY LEDGER INITIALIZATION BEFORE PHASE 2

Current dependency-updater rules allow changes only to already-approved version values and prohibit adding keys/dependencies, but Phase 2 requires an initial single pinned version ledger.

Keep one-writer ownership and the matrix's rule that dependency-updater owns VERSION VALUES.

Define an exact initialization workflow that allows Phase 2 to succeed without overlapping writers.

Preferred ruling:
- dependency-updater remains sole writer of the exact version-value ledger file.
- choose and document one exact ledger path/file under dependency-ledger/**.
- its format/schema is fixed constitutionally.
- build-engineer identifies the dependency/plugin identifiers required by the build and routes the exact requested ledger entries through the orchestrator.
- dependency-updater may CREATE those explicitly requested initial key/value entries and later update approved version values.
- dependency-updater may not independently add/remove dependencies or alter the ledger format.
- build-engineer reads the ledger and owns build.sbt/project/** wiring.

Update build-engineer, dependency-updater, docs/agents.md, and enforcement consistently.

Do not give both agents write ownership of the same file.

7. RESOLVE .claude/.last-test-run CLASSIFICATION

Phase 2 explicitly requires markTestRun to update:
.claude/.last-test-run

Current docs say every non-controlled .claude/** path is human-only.

Create a narrow constitutional carve-out:

- .claude/.last-test-run is a generated runtime/test marker, not a human-authored constitutional file.
- no agent may directly Write/Edit it.
- it may be generated/updated only by the ratified sbt markTestRun/check task after successful tests.
- it grants no broader .claude/** write authority.
- .claude/settings.local.json and all other non-controlled .claude/** paths remain human-only unless separately ratified.

Do not create the marker now. Only define its classification and future allowed generation path.

8. O4 AND O5 HUMAN RULINGS

Resolve O5 as follows:
- There is no agent-writable local secret file path.
- approved local secret placeholders are human-managed environment variables / non-secret placeholder values supplied outside version control.
- .env*, credential files, private keys and secret values remain unreadable by agents.
Mark O5 RESOLVED BY HUMAN RULING.

For O4:
- infra-engineer may execute non-destructive planning/validation automation such as plan/check/package when their later gates permit.
- deployment smoke execution is deploy-engineer during an approved deployment.
- rollback smoke execution is incident-responder during an approved rollback.
- cleanup.sh remains HUMAN-ONLY because cleanup is destructive.
- run-bounded-pipeline.sh execution remains HUMAN-ONLY unless a later constitutional amendment assigns a dedicated execution owner.
- run-experiment.sh execution belongs to experiment-engineer only when a later approved experiment work order and cost gates permit it.
Record these explicitly so there is no ambiguous execution authority.

Do NOT approve any deployment environment yet. O2 remains open/fail-closed.
O6 may remain open until MCP verification/version pinning.

VALIDATION AFTER REPAIR

Run:
- bash -n on all hooks
- guard-dangerous.sh --self-test
- enforce-write-scope.sh --self-test
- validate-agent-files.sh
- validate-agent-files.sh --audit
- jq empty on settings.json and .mcp.json
- executable-bit checks on every hook

Add/verify audit witnesses for:
- wrong-owner Bash writes
- unknown-subagent Bash write
- incident-responder rollback with unapproved environment
- reports/final-report.md ownership
- all required infra script paths
- dependency ledger exact file ownership
- .claude/.last-test-run direct agent write blocked

The complete one-writer audit must PASS with zero overlaps.

Then regenerate a NEW consolidated Phase 1 diff against fb107aa.

Report:
- exact files changed
- exact diff path
- line count
- all test/audit results
- remaining open items
- confirmation O1, O3, O4, O5 and F6 are resolved
- confirmation O2 and O6 remain intentionally fail-closed/open
- confirmation all Phase 1 artifacts remain UNRATIFIED

Do not commit.
Do not push.
Do not enable MCP.
Do not run post-ratification probes.
Stop for human review.
~~~~

---

## 10. Order: Stop-hook marker correction

~~~~text
Use ONLY the already-ratified factory-engineer.

Phase 1 remains UNRATIFIED.

Make one narrow semantic correction so the Stop hook matches the ScholarChain course specification.

Allowed files:
- .claude/hooks/verify-tests-ran.sh
- .claude/agents/build-engineer.md if needed to state the future Phase 2 build requirement
- docs/agents.md to synchronize the control-plane description
- .claude/hooks/validate-agent-files.sh only if necessary to add deterministic validation for this invariant

Do not modify anything else.

PROBLEM

The course specification requires:
- a repository test marker
- Phase 2's markTestRun task updates `.claude/.last-test-run` only AFTER tests pass
- the Stop hook prevents a source-changing agent from stopping until that marker is newer than relevant source changes

The current verify-tests-ran.sh instead uses mtimes under target/test-reports and target/streams/test*. Its own comments acknowledge that this proves tests ran, not that they passed.

That is not the required gate.

REPAIR

Change verify-tests-ran.sh so that, once build.sbt exists:

1. Keep the existing stop_hook_active protection against infinite loops.

2. Continue exempting agents that cannot/change no application source where appropriate, such as code-reviewer and factory-engineer.

3. Detect relevant uncommitted source/build changes as it does now, including Scala/Java/sbt/project build inputs.

4. Use exactly this authoritative successful-test marker:

`.claude/.last-test-run`

5. If relevant source changes exist and:
- the marker does not exist, OR
- the marker mtime is older than the newest relevant changed source/build input

then block Stop once and require:

`sbt check`

The reason must say that sbt check must complete successfully so markTestRun can update `.claude/.last-test-run`.

6. If the marker exists and is at least as new as all relevant changes, allow Stop.

7. Do NOT use target/test-reports or target/streams timestamps as proof of successful testing.

8. Preserve the current pre-scaffold behavior:
- if build.sbt does not exist yet, the hook is a no-op.

9. `.claude/.last-test-run` remains:
- generated runtime/test evidence
- not a constitutional file
- not directly writable through agent Write/Edit
- generated only by the future ratified sbt markTestRun/check task

BUILD-ENGINEER CONTRACT

Ensure build-engineer.md explicitly states that Phase 2 must create a markTestRun sbt task that:
- touches `.claude/.last-test-run` only after all required `sbt check` tests/gates succeed
- is included at the successful end of `sbt check`
- never updates the marker on a failed check
- adds `.claude/.last-test-run` to `.gitignore`

Do not create build.sbt, .gitignore or the marker during Phase 1.

DOC SYNC

Update docs/agents.md so the Stop/SubagentStop hook description says the authoritative evidence is `.claude/.last-test-run`, generated only by successful `sbt check` / markTestRun.

VALIDATION

Run:
- bash -n on all hooks
- executable-bit checks
- guard-dangerous.sh --self-test
- enforce-write-scope.sh --self-test
- validate-agent-files.sh
- validate-agent-files.sh --audit
- jq empty on settings.json and .mcp.json

Also deterministically verify the Stop-hook logic, preferably in scratch:
- no build.sbt -> ALLOW
- changed relevant source + missing marker -> BLOCK
- changed relevant source newer than marker -> BLOCK
- marker newer than relevant changes -> ALLOW
- stop_hook_active=true -> ALLOW
- failed/irrelevant target test-report files must NOT substitute for the marker

Do not commit.
Do not push.
Do not enable MCP.
Do not run post-ratification probes.

After this correction, regenerate a NEW consolidated diff against fb107aa, with a new filename such as phase1-consolidated-r3.diff.

Report:
- files changed
- validation/test results
- new diff path and line count
- remaining open items
- confirmation Phase 1 is still unratified

Stop for human review.
~~~~

---

## 11. Ratification decision and closeout order

The decision text is reproduced verbatim in `human-gate.md`. The closeout order, verbatim:

~~~~text
Do not use a subagent. Do not change any of the 33 reviewed Phase 1 files. The PENDING wording in that frozen candidate records its pre-ratification review state; this human gate supersedes it. Do not mechanically rewrite those files merely to change status labels.

Perform this exact closeout:

1. Reconfirm the uploaded candidate:
   - 4,702 lines
   - SHA-256 `521ddc7b08bd6fb2f185df672edab049597d692f3dafaa9f02a8122ed352b874`
   - 33 reviewed file diffs against `fb107aa`
   - working-tree Phase 1 content matches that candidate before evidence-only additions
   Stop on any mismatch.

2. As the main orchestrator, assemble human-owned evidence under `docs/agent-runs/phase-01/`:
   - `prompt.md`: the exact human Phase 1 work order and subsequent human rulings
   - `agent-report.md`: the final factory-engineer r3 report
   - `review-report.md`: the final ratification review, including the candidate identity and “no blocking semantic defects”
   - `test-report.md`: only the observable validation commands and exact reported results
   - `human-gate.md`: this ratification decision verbatim, the accepted residual risks, O2/O6 status, and an initially pending accepted-commit field

   Store no hidden reasoning. Do not rewrite `docs/agent-runs/README.md`.

3. Run:
   - `bash -n` and `test -x` on all five hooks
   - `jq empty .claude/settings.json .mcp.json`
   - `.claude/hooks/guard-dangerous.sh --self-test`
   - `.claude/hooks/enforce-write-scope.sh --self-test`
   - `.claude/hooks/validate-agent-files.sh`
   - `.claude/hooks/validate-agent-files.sh --audit`
   - `.claude/hooks/verify-tests-ran.sh --self-test`
   - `git diff --check`

   Stop without committing if anything fails.

4. Stage only the 33 reviewed Phase 1 files and the new `docs/agent-runs/phase-01/` evidence. Show the complete staged filename list and confirm there are no unrelated files.

5. Create the accepted Phase 1 commit with:
   `chore(agent-factory): ratify ScholarChain phase 1`

6. Capture that commit’s full hash. Write it to `docs/agent-runs/phase-01/commit.txt` and replace the pending accepted-commit field in `human-gate.md`.

7. Commit only those evidence-pointer changes with:
   `docs(agent-runs): record accepted phase 1 commit`

8. Report:
   - accepted Phase 1 commit hash
   - evidence-pointer commit hash / final HEAD
   - clean or non-clean working-tree status
   - every validation result

Do not push. Do not enable MCP. Do not run post-ratification probes in this session.
~~~~
