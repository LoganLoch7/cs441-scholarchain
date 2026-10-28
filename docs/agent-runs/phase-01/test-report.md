# Phase 1 - Validation report

- **Run by:** orchestrator (main Claude Code session)
- **When:** 2026-10-27, closeout step 3, after the candidate was reconfirmed and before any evidence files were created
- **Repository state:** HEAD `fb107aa`, working tree byte-identical to `phase1-consolidated-r3.diff`

Only observable commands and their exact reported results are recorded.

## Candidate reconfirmation

| Command | Result |
|---|---|
| `wc -l phase1-consolidated-r3.diff` | `4702` |
| `sha256sum phase1-consolidated-r3.diff` | `521ddc7b08bd6fb2f185df672edab049597d692f3dafaa9f02a8122ed352b874` |
| `grep -c '^diff --git' phase1-consolidated-r3.diff` | `33` |
| `git rev-parse HEAD` | `fb107aaa3456af019cdeac0e95bfa1d0d6089ec5` |
| `git diff --cached --quiet` | exit 0 (index empty) |
| Diff regenerated from the working tree vs candidate body (`cmp`) | identical |
| Changed and untracked set vs the 33 reviewed paths | identical |

## Validation commands

| Command | Exit | Reported result |
|---|---|---|
| `bash -n .claude/hooks/enforce-write-scope.sh` / `test -x` | 0 / 0 | - |
| `bash -n .claude/hooks/format-scala.sh` / `test -x` | 0 / 0 | - |
| `bash -n .claude/hooks/guard-dangerous.sh` / `test -x` | 0 / 0 | - |
| `bash -n .claude/hooks/validate-agent-files.sh` / `test -x` | 0 / 0 | - |
| `bash -n .claude/hooks/verify-tests-ran.sh` / `test -x` | 0 / 0 | - |
| `jq empty .claude/settings.json .mcp.json` | 0 | - |
| `.claude/hooks/guard-dangerous.sh --self-test` | 0 | `SUMMARY: 250/250 passed, 0 failed` |
| `.claude/hooks/enforce-write-scope.sh --self-test` | 0 | `SUMMARY: 103/103 passed, 0 failed` |
| `.claude/hooks/validate-agent-files.sh` | 0 | 0 FAIL lines; `PASS: one-writer: 115 witness/boundary paths checked, 0 overlaps`; `PASS: stop-gate: verify-tests-ran.sh --self-test RESULT: PASS (22 fixtures)`; `RESULT: PASS (18 agent files, 18 roster entries)` |
| `.claude/hooks/validate-agent-files.sh --audit` | 0 | 0 FAIL lines; 115 `OWNER:` lines; 66 `BASH-OWNER:` lines; `RESULT: PASS (18 agent files, 18 roster entries)` |
| `.claude/hooks/verify-tests-ran.sh --self-test` | 0 | `RESULT: PASS (22 fixtures)` |
| `git diff --check` | 0 | no output |

## Not run

- `sbt check`: NOT RUN (no build yet).
- `shellcheck`: SKIPPED (not installed).
- Post-ratification probes (`docs/agents.md` section 13): NOT RUN, by instruction. They run in a fresh session.
