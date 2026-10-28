# Phase 1 - Human gate

- **Gate:** constitutional ratification of the Phase 1 agent control plane
- **Decided by:** Logan Loch, human architect
- **Date:** 2026-10-27

## Decision (verbatim)

> I, the human architect, RATIFY the exact ScholarChain Phase 1 candidate `phase1-consolidated-r3.diff`: 4,702 lines, 33 file diffs against `fb107aa`, SHA-256 `521ddc7b08bd6fb2f185df672edab049597d692f3dafaa9f02a8122ed352b874`.
>
> This ratifies the Phase 1 artifacts and the specifically human-requested proposals recorded in them. O2 remains OPEN: no deployment environment is approved, so deploy, rollback, and smoke-test execution remain blocked. O6 remains OPEN: MCP versions are not pinned, and all MCP names/capabilities remain CONFIGURED, UNVERIFIED until the fresh-session inspection. Ratification grants nothing beyond the reviewed candidate. The new authority becomes effective only after it is committed and a fresh Claude Code session starts.
>
> Do not use a subagent. Do not change any of the 33 reviewed Phase 1 files. The PENDING wording in that frozen candidate records its pre-ratification review state; this human gate supersedes it. Do not mechanically rewrite those files merely to change status labels.

## Open items

| Item | Status |
|---|---|
| O2: approved deployment environments | **OPEN, fail-closed.** `APPROVED_ENVIRONMENTS` is empty. deploy-engineer cannot run `deploy.sh`, `smoke-test.sh` or `rollback.sh`, and incident-responder cannot run `rollback.sh` or `smoke-test.sh`. `/deploy` and `/rollback` end BLOCKED. |
| O6: MCP version pinning | **OPEN.** Images and packages are unpinned (`@latest` / default tags). All MCP server names, env var names, read-only flags and tool names are CONFIGURED, UNVERIFIED until the fresh-session inspection (probe 4). |

Resolved before ratification:
- O1, O4 and O5 by human ruling
- O3 by human action (`docs/agent-runs/README.md`)
- F6 by human ruling (accepted equivalent wrong-owner probe)

## Accepted residual risks

These limits are recorded in the ratified candidate (`docs/agents.md` sections 3, 8 and 10, and the hook headers). They are accepted, not fixed:
1. **`agent_type` / `agent_id` hook input is UNVERIFIED.** The per-agent write globs, Bash fences, subagent one-writer rule, script-execution fences and `docs/agent-runs/**` subagent block all depend on it. If the fields were absent, only the agent-independent rules would apply. Probe 2 verifies this in a fresh session.
2. **MCP is CONFIGURED, UNVERIFIED (O6).**
   - Unverified tool names grant nothing, which is fail-closed but may break agent function.
   - `mcp__aws-api__call_aws` accepts arbitrary CLI commands. Its read-only property rests on the server flags and IAM profile (unverified), plus the tested guard fence.
3. **Guard analysis is static.**
   - Opaque programs are not analysed: interpreter script files, binaries, make/sbt tasks.
   - Inline-interpreter detection is regex-based.
   - Scripts launched indirectly are not detected.
   - Secret rules are mention-based.
   - Some fail-closed heuristics may cause false blocks.
4. **The Stop gate relies on file mtimes**, which can be set backwards (for example `touch -d`, `cp -p`). It does not run until Phase 2 delivers `build.sbt` and a ratified `markTestRun` task.
5. **The main orchestrator session is not path-fenced** except for controlled, human-only, marker and secret paths. It is expected to delegate instead of writing implementation files.
6. **Field-level ownership is review-enforced, not hook-enforced (F8).** This covers the dependency ledger key-versus-value distinction, the infra-engineer workflows qualifier, and contracts inside `modules/core/**`.
7. **Hook dependencies:** the hooks require `jq`, `python3` and bash >= 4. Without them they fail closed and block. Subagent Bash calls take roughly 0.3 s longer.
8. **The factory-engineer rule 1 amendment** (human-requested proposals may be written as inert working-tree diffs) is part of the ratified candidate.

## Activation

Effective only after the accepted commit exists and a fresh Claude Code session starts. No post-ratification probe was run in the ratifying session.

## Accepted commit

Accepted Phase 1 commit: 0e2c1f02305d866f6e1fadf10accf49f8f254aa6 (`chore(agent-factory): ratify ScholarChain phase 1`)
