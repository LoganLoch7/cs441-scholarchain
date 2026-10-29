# Phase 1 amendment - guard revision 6

- **Date:** 2026-10-29
- **Base HEAD:** `3041dd9`
- **Decided by:** Logan Loch, human architect
- **Assembled by:** the main orchestrator session, at the human architect's request
- **Content:** observable facts, hashes, commands and decisions only

## Reason

During Phase 2 planning, an assembly-inspection command `unzip -Z1` was falsely blocked by `.claude/hooks/guard-dangerous.sh` as an extraction into the repository root. A later tool-discovery command `command -v` was then falsely blocked the same way.

## Revisions

- Revisions 1-5 were rejected by the human architect and never applied.
- Revision 6 was ratified as one unit.

## Ratified package

| Artifact | Lines | SHA-256 |
|---|---|---|
| Guard diff (`guard-dangerous.sh.diff`) | 235 | `06e584941b5d2e5b72ac1fd999a80d4ac76edaa90fbb4d7759babb16a9daef12` |
| Docs diff (`agents.md.diff`) | 36 | `c632bdd6e7132041358146adac8cbfaf5890df435d9d88c668cd92fb7d55fb0b` |

## Applied files

| File | SHA-256 |
|---|---|
| `.claude/hooks/guard-dangerous.sh` | `c3056e865b45c6540a4af2a26e7c5d3862d2a3ccad93e3f44646c548df5b018e` |
| `docs/agents.md` | `d7514e1c2bb884bc79d4fdeac861d3b5df57f9580130a73fbb89d7d4fd40c17d` |

The human architect personally copied the two ratified candidates into the repository. The controlled-file agent (factory-engineer) required a direct human write boundary and did not apply them on a relayed authorization.

## Scope

- One exact, root-controlled read-only inspection form: `/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 /ABSOLUTE/LITERAL/ARCHIVE`.
- The `command -v` / `command -V` lookup correction.
- No general archive hardening.

## Validation (post-application, main session)

- All five hooks are executable, and `bash -n` passes on each.
- `guard-dangerous.sh --self-test`: `SUMMARY: 357/357 passed, 0 failed`.
- `enforce-write-scope.sh --self-test`: `SUMMARY: 103/103 passed, 0 failed`.
- `verify-tests-ran.sh --self-test`: `RESULT: PASS (22 fixtures)`.
- `validate-agent-files.sh --audit`: `RESULT: PASS (18 agent files, 18 roster entries)`, with zero FAIL or ERROR lines.
- `git diff --check`: PASS (no output).
- Both applied files are byte-identical (`cmp`) to the ratified candidates.

## Open items and state

- The known archive weaknesses remain explicitly UNRATIFIED future work in `docs/agents.md` section 8.
- O2 (approved deployment environments) remains OPEN, fail-closed.
- O6 (MCP version pinning) remains OPEN, fail-closed.
- Nothing has been deployed.
- Phase 2 rev3 has not started.
- Accepted amendment commit: `83acec58e72f8c6bcc821f663d5bc4acf9c04917`.
