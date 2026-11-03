# Phase 1 amendment - factory amendment A/B, revision 5

- **Date:** 2026-11-03
- **Base HEAD:** `d116c2c22b8f55256b053bf95ee7de62cdc7de31`
- **Decided by:** Logan Loch, human architect
- **Assembled by:** the main orchestrator session, at the human architect's request
- **Content:** observable facts, hashes, commands and decisions only

## Ratification

The human architect ratified the frozen revision-5 candidate as one indivisible unit. The ratification covers the exact frozen diff only and accepts the documented revision-5 residual limits.

## Ratified package

| Artifact | Lines | SHA-256 |
|---|---|---|
| Frozen diff (`phase1-factory-amend-ab-r5.diff`) | 1601 | `3ea69e67a84a1e6cc9b92f0904d6237d9cc95fb0bfe43cf18732a3dec8f95d2e` |
| Frozen report (`phase1-factory-amend-ab-r5-report.txt`) | 2145 | `d7f08759efe171735653dbdd72d16566ad63f9d1e4683dc2362d736b062e65ca` |

The human architect applied the diff in a human terminal, outside Claude's tool hooks.

## Applied changes

- Exactly 13 modified files: +826 / -129. `git diff --summary` is empty, so there are no mode changes.
- No untracked files.
- All 41 tracked repository files are byte-identical to the frozen revision-5 candidate export.

| File |
|---|
| `.claude/agents/build-engineer.md` |
| `.claude/agents/dependency-updater.md` |
| `.claude/agents/domain-engineer.md` |
| `.claude/agents/entity-resolution-engineer.md` |
| `.claude/agents/hadoop-engineer.md` |
| `.claude/agents/rag-engineer.md` |
| `.claude/agents/service-engineer.md` |
| `.claude/agents/spark-engineer.md` |
| `.claude/agents/storage-engineer.md` |
| `.claude/hooks/enforce-write-scope.sh` |
| `.claude/hooks/guard-dangerous.sh` |
| `.claude/hooks/validate-agent-files.sh` |
| `docs/agents.md` |

## Validation (post-application, main session, read-only)

| Check | Result | Exit |
|---|---|---|
| `bash -n` and executable bit, all five hooks | 5/5 OK | - |
| `jq empty` on `.claude/settings.json` and `.mcp.json` | OK | 0 |
| `.claude/hooks/enforce-write-scope.sh --self-test` | 164/164 passed | 0 |
| `.claude/hooks/guard-dangerous.sh --self-test` | 517/517 passed | 0 |
| `.claude/hooks/verify-tests-ran.sh --self-test` | PASS (22 fixtures) | 0 |
| `.claude/hooks/validate-agent-files.sh` | PASS (18 agent files, 18 roster entries) | 0 |
| `.claude/hooks/validate-agent-files.sh --audit` | PASS | 0 |
| Decision probes against the repository guard (5 session types) | 98/98 as expected | 0 |

## Reproduced bypasses

All seven reproduced revision-3 and revision-4 bypasses are blocked. Each was a decision probe only; no command was executed.

1. `tar -cf /tmp/out.tar --checkpoint=1 --checkpoint-action=exec=touch\ modules/core/build.sbt /tmp/input`
2. `tar -tf /tmp/in.tar --index-file=modules/core/build.sbt`
3. `tar -cf /tmp/out.tar --remove-files modules/core/build.sbt`
4. `zip -m /tmp/out.zip modules/core/build.sbt`
5. `7z a -sdel /tmp/out.7z modules/core/build.sbt`
6. `rsync --remove-source-files modules/core/build.sbt /tmp/out/`
7. `rsync --backup --backup-dir=project /tmp/a modules/core/`

## Status

- The documented revision-5 residual limits were explicitly accepted by the human architect.
- O2 (approved deployment environments) and O6 (MCP version pinning) remain OPEN and fail-closed.
- No deployment occurred.
- Phase 2 rev3 has not started.
- Accepted amendment commit: `2f96d49d30bc8ac26a7c4e5bc3f88f84aa1a8f83`.
