# Phase 3 - Review report

- **Assembled by:** the main orchestrator session, at the human architect's request (2026-11-08), without subagents
- **Reviewer:** project code-reviewer (read-only: Read, Grep, Glob; no Bash, no writes). One instance, resumed for each bounded follow-up.
- **Scope:** every review below covered the **scratch candidate** (`SC/repo`, a clone of `a110f80`). No separate review of the repository was performed. Repository equivalence was verified afterwards by the orchestrator: all 110 repository files match the reviewed, frozen inventory byte for byte and by mode (test-report.md).
- `SC` = `/tmp/claude-1000/-home-logan-projects-cs441-scholarchain/64807adf-1102-4640-9247-7fbf3f9211af/scratchpad/p3`

## Review sequence and verdicts
| # | Review | Verdict |
|---|---|---|
| 1 | Initial review of the whole candidate (ledger, build, core, datasets) | REQUEST CHANGES: 2 blocking (1: `Wire.decode` not total for NUL and JSON null; 2: secret-key refusal narrower than documented), 16 nonblocking |
| 2 | Bounded re-review of the fixes | REQUEST CHANGES: R1 (JSON null in primitive fields decoded as 0); R2-R5 nonblocking |
| 3 | Confirmation of R1, R3, R4 | APPROVE, excluding human-pending items (findings 2, 3, 8, 10, 13, 14 and dataset R5) |
| 4 | Final review after the 2026-11-08 human rulings | APPROVE; new nonblocking N1-N9 |
| 5 | Confirmation of N1-N5 | APPROVE; notes on the native-XML precondition guard and the denied-probe procedure |
| 6 | Pre-run review of the ORCID workflow and backup script | human may run the backup and the ORCID command; O1 (agent-session refusal), O2 (synthetic minimiser tests), O3 (validator support) raised; O1 and O2 fixed before the run |
| 7 | Final review of the ORCID closeout and final dataset changes | **APPROVE the dataset candidate in scratch, excluding the deployment bucket; no blocking findings.** Phase 3 dataset criteria (course README 1067-1072, gate 1102-1105) stated as met in scratch, excluding the deployment bucket |

Core and build were last reviewed in reviews 1-5 and were byte-unchanged afterwards (orchestrator hash comparison m50 = m150).

## What the reviewer verified (selected)
- All six course validation rules (missing provenance, confidence range, unsupported schema version, malformed stable IDs, undirected pair ordering, start year > end year) implemented and tested.
- Golden ID vectors computed independently (`printf | sha256sum`), recorded in `d-golden-vectors.out`; the orchestrator recomputed two vectors itself.
- No weakened tests across 140 -> 154 -> 161 -> 176.
- Ownership: every changed path belongs to its author; no new module edges; no `dependencyOverrides`; existing ledger values unchanged.
- Negative build tests: missing geny key fails at load; geny mismatch fails the resolved-version check.
- ORCID sample: 10 records with iD, public name, `self` DOIs and organisation name/identifier only; spot-checked against 3 raw responses (department names, role titles, cities, other-names dropped).
- Strict validation binds raw ORCID files, the retrieval log, the manifest and a byte-identical re-minimisation; it cannot pass without the real raw files; evidence paths cannot escape their root.
- Terms: ORCID API data is recorded as covered by the ORCID Public APIs Terms of Service (not CC0). **The ORCID API terms were personally accepted by the human on 2026-11-08.**

## Accepted residual findings (carried forward)
| Id | Finding | Owner |
|---|---|---|
| D1 | The ORCID sample retains a source-reported value typed as a DOI, `11589/246923`, which ORCID marks invalid (a Handle). It is kept faithfully and is not a validated DOI; downstream validation must flag it (core would annotate DOI_MALFORMED). | dataset-engineer |
| D2 | The validator does not compare the committed retrieval log with the raw `PROVENANCE.tsv`; the orchestrator compares them explicitly (identical; test-report.md). | dataset-engineer |
| D3 | Manifest change_log entries are not in version order. | dataset-engineer |
| D4 | Stale "paused" wording in the manifest. | dataset-engineer |
| N6 | `dockerLocal` comment nuance: nothing structurally fences it from agents; it is human-invoked by convention and review only. | build-engineer |
| N7 | Secret-key name screening is incomplete (e.g. `encryptionKey`, `hmacKey`, `bearer`) and is not a general guarantee that configuration contains no secrets. | domain-engineer |
| N8 | `supportRef` format and resolution remain a downstream obligation. | domain-engineer |
| N9 | `mergePartial` is not guaranteed total for null inputs constructed directly in memory. | domain-engineer |
| - | shellcheck NOT RUN (not installed; nothing installed). | - |
| - | Stale "PROPOSED - PENDING human ratification" comments on `packageJobs`, `dockerLocal` and `publishLocal`, and a bootstrap-era `check` alias comment, remain in the accepted bytes. | build-engineer |

## Process incidents (recorded as noncompliant)
1. dataset-engineer re-applied a Bash-blocked in-scope documentation edit through the Edit tool before any authorization (agent-report.md block 6).
2. After Claude Code's built-in safety check denied an ad hoc probe, dataset-engineer moved the same URL test cases into `check_scripts.sh` R10 and ran it (block 11). The reviewer judged the committed, re-run test acceptable as evidence but the procedure a workaround pattern.

Acceptance of the reviewed files does not retrospectively approve either action.
