# Phase 1 amendment - factory amendment revision 7j

- **Ratification and verification date:** 2026-11-04
- **Evidence assembly date:** 2026-11-04 (same day, after verification)
- **Base HEAD:** `7e7df8c1d93e3cbf78d414848da68a711eacf5fe`
- **Decided by:** Logan Loch, human architect
- **Assembled by:** the main orchestrator session, at the human architect's request, without subagents
- **Content:** observable facts, hashes, commands and decisions only

## Ratification

The human architect ratified the frozen R7j candidate as one indivisible unit. The ratification covers:

- the exact frozen diff below;
- the seven domain-engineer ALLOW-to-BLOCK expectation changes caused by modelling failed directory changes, explicitly accepted;
- the previously approved changes: the finding-9 tree restrictions, the CDPATH narrowing, the `sh -c "echo $(date)"` narrowing, the review-5 `case`-token narrowing, and the scoped scratch control `env X=@S@/a bash -c 'touch "$X"'`.

The seven accepted domain-engineer changes:

1. `cd ./modules/core; (cd /tmp; touch x); touch src/main/scala/Y.scala`
2. `env HOME=@S@/h bash -c 'cd; touch x'`
3. `env HOME=@S@/h bash -c 'cd ~; touch x'`
4. `cd @S@; env PWD=@S@ bash -c 'touch "$PWD/x"'`
5. `cd @S@; export PWD=/tmp; bash -c 'touch "$PWD/x"'`
6. `cd @S@; env PWD=/tmp bash -c "touch $PWD/x"`
7. `cd ./modules/core; env PWD=/tmp bash -c 'touch "$PWD/src/main/scala/A.scala"'`

## Ratified package

All files are under `/tmp/claude-1000/-home-logan-projects-cs441-scholarchain/611df879-d851-40d8-999a-91a9e99e2ce7/scratchpad/r7/`.

| Artifact | Lines | SHA-256 |
|---|---|---|
| Frozen diff (`phase1-factory-amend-r7j.diff`) | 3528 | `d6bf154897f55b35d1ad738fa78752ebdb9ffc3c3db6ec49f4c983cb8d2ed5a8` |
| Comparison copy (`phase1-factory-amend-r7j.diff.cmp`, byte-identical) | 3528 | `d6bf154897f55b35d1ad738fa78752ebdb9ffc3c3db6ec49f4c983cb8d2ed5a8` |
| Report (`phase1-factory-amend-r7j-report.txt`) | 160 | `54eef5fa1ebefa5540cf7f694b6d3f4e7f250c76088c9be8fa11ea0c10bdc54f` |
| Human reproduction script (`r7j-human-repro.sh`) | 87 | `fbf96f39e2dcd3788254307340c63c598178d265e170180be36fe7cbea6dddf8` |
| Tested and applied guard (`work-r7j/.claude/hooks/guard-dangerous.sh`) | - | `48808b3e0ceaf17b7d94afea0e62ed029d5d7f4b42e4219e098ee09ea550bb9b` |

Frozen candidate tree: `/tmp/claude-1000/-home-logan-projects-cs441-scholarchain/611df879-d851-40d8-999a-91a9e99e2ce7/scratchpad/r7/work-r7j`

## Human-terminal reproduction and application (human architect)

- The human architect ran the verified reproduction script in their own terminal, outside Claude Code.
- It reproduced the candidate's contents, modes and executable set exactly.
- All checks exited 0: guard 1252/1252, write scope 188/188, Stop gate 22 fixtures, standalone validator PASS, audit PASS.
- Reproduction tree: `/tmp/r7j-repro.qrd2pQ/tree`
- Logs: `/tmp/r7j-repro.qrd2pQ/logs`
- The human architect then applied the frozen diff in their own terminal. As reported by the human architect: the hash check and `git apply` checks passed, git reported exactly the expected 13 modified files, +2707/-196, and `git diff --check` passed.

## Post-application verification (main orchestrator session)

Run in the main session without subagents, after the human applied the diff. No repository file was modified by the verification.

Log directory: `/tmp/claude-1000/-home-logan-projects-cs441-scholarchain/611df879-d851-40d8-999a-91a9e99e2ce7/scratchpad/verify-r7j/`

### Repository state

| Check | Result |
|---|---|
| HEAD | `7e7df8c1d93e3cbf78d414848da68a711eacf5fe` |
| Staged changes | none |
| Working tree | exactly 13 modified files, nothing untracked |
| `git diff --shortstat` | 13 files changed, 2707 insertions(+), 196 deletions(-) |
| `git diff --summary` | empty (no mode changes) |
| `git diff --check` | exit 0 |
| Tracked files vs frozen candidate | 42 of 42 byte-identical (`cmp`), permission modes identical; candidate has 42 files; 5 executable |
| Frozen diff SHA-256 | `d6bf154897f55b35d1ad738fa78752ebdb9ffc3c3db6ec49f4c983cb8d2ed5a8` |

`.claude/settings.local.json` exists, is not tracked and is ignored by the human's global git ignore file. It is human-owned and was not touched.

The 13 modified files:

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

### Hooks and configuration

| Check | Result |
|---|---|
| `bash -n` and executable bit, all five `.claude/hooks/*.sh` | 5/5 OK |
| `jq empty .claude/settings.json` | exit 0 |
| `jq empty .mcp.json` | exit 0 |

### Serial validation

The suites ran one after another, each with its full output captured.

| Suite | Exit | Result | Log |
|---|---|---|---|
| `.claude/hooks/guard-dangerous.sh --self-test` | 0 | `SUMMARY: 1252/1252 passed, 0 failed`; 0 FAIL lines | `10-guard-self-test.log` |
| `.claude/hooks/enforce-write-scope.sh --self-test` | 0 | `SUMMARY: 188/188 passed, 0 failed` | `11-write-scope-self-test.log` |
| `.claude/hooks/verify-tests-ran.sh --self-test` | 0 | `RESULT: PASS (22 fixtures)` | `12-stop-gate-self-test.log` |
| `.claude/hooks/validate-agent-files.sh` | 0 | `RESULT: PASS (18 agent files, 18 roster entries)` | `13-validate-standalone.log` |
| `.claude/hooks/validate-agent-files.sh --audit` | 0 | `RESULT: PASS (18 agent files, 18 roster entries)`; 0 FAIL/ERROR lines | `14-validate-audit.log` |

**Background job exit code.** The guard self-test exceeded the 600-second foreground limit and finished as a background job, which reported exit code 1. That code came from the job's last command, a trailing `grep -c '^FAIL'`, which exits 1 when it counts zero matching lines. The guard self-test's own exit code was recorded separately in the same job's output as `guard rc=0`, followed by the 1252/1252 summary and a FAIL-line count of 0. The job output is `/tmp/claude-1000/-home-logan-projects-cs441-scholarchain/611df879-d851-40d8-999a-91a9e99e2ce7/tasks/b1vh1woxj.output`. The next suite started only after this job finished.

### External regression decision probes (synthetic decisions)

These probes pipe synthetic PreToolUse JSON into the applied repository hooks (`CLAUDE_PROJECT_DIR` set to the repository) and record each hook's ALLOW/BLOCK decision. **They are decisions only. None of the commands described in their payloads was executed.** Each command is decided for the main session and for domain-engineer.

| Probe set | Script (in the session scratchpad) | Decisions | Log |
|---|---|---|---|
| External review 1 | `review-claims.sh` | 40/40 BLOCK | `20-review1.log` |
| External review 2 | `r7-review2-claims.sh` | 8/8 BLOCK | `22-review2.log` |
| External review 3 | `r7-review3-claims.sh` | 6/6 BLOCK | `23-review3.log` |
| External review 4 | `r7-review4-claims.sh` | 2/2 BLOCK | `24-review4.log` |
| External review 5 | `r7-review5-claims.sh` | 2/2 BLOCK | `25-review5.log` |
| External review 6 | `r7-review6-claims.sh` | 2/2 BLOCK | `26-review6.log` |
| External review 7 | `r7-review7-claims.sh` | 4/4 BLOCK | `27-review7.log` |
| External review 8 | `r7-review8-claims.sh` | 4/4 BLOCK (includes the direct `mktemp` control) | `28-review8.log` |
| External review 9 | `r7-review9-claims.sh` | 4/4 BLOCK | `29-review9.log` |
| cd-failure defect (R7i audit) | `r7i-cdfail-probe.sh` | 2/2 BLOCK | `30-cdfail.log` |
| Baseline decision probes | `decision-probes.sh` | 62/62 as expected | `31-decision-probes.log` |
| Orchestrator variants | `r7d-orch-variants.sh` | 38 as expected; 2 differ from the file's original ALLOW expectation | `32-orch-variants.log` |

The 2 orchestrator-variant differences are `echo "$(echo case in)"` for the main session and domain-engineer. They are BLOCK, as the human review-5 ruling requires (any standalone `case` token inside a substitution). The script file still carries its pre-ruling ALLOW expectation.

### After verification

HEAD, the empty staging area, the 13-file list, +2707/-196, the empty `git diff --summary` and `git diff --check` exit 0 were all unchanged. A second comparison found 0 mismatches against the frozen candidate. Final status log: `40-final-status.log`.

## Status

- R7j ratification is complete. The required fresh Claude Code session has not yet started.
- O2 (approved deployment environments) and O6 (MCP version pinning) remain OPEN and fail-closed.
- No deployment occurred.
- Phase 2 rev3 has not started.
- Accepted amendment commit: `fc3fb13a7db8f2436016b87bf989c564719550ee`.
