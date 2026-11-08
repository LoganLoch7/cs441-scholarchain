# Phase 3 - Test report

- **Assembled by:** the main orchestrator session, at the human architect's request (2026-11-08), without subagents
- `SC` = `/tmp/claude-1000/-home-logan-projects-cs441-scholarchain/64807adf-1102-4640-9247-7fbf3f9211af/scratchpad/p3`. Scratch logs up to the final backup are durable in the final archive; the repository-validation output is reproduced in Part B because it postdates the archive.
- **Runner:** installed `/usr/bin/sbt` (sbt 1.13.0), JDK 17, isolated caches copied from the Phase 2 caches. The inherited environment was not audited; no hermetic claim is made.

## Part A - Scratch candidate (summary; logs in the archive under `p3/logs/`)
| Run | Command | Result |
|---|---|---|
| m40 (orchestrator) | `check` | rc 0; `Passed: Total 176, Failed 0, Errors 0, Passed 176` |
| b17 | `ledgerCheck` on fixture n1 (geny key removed) | rc 1; `missing key: lib.com.lihaoyi/geny` at build load (expected) |
| b18 | `core/pinsCheck` on fixture n2 (geny=1.1.0) | rc 1; `com.lihaoyi:geny_3:1.1.1 != ledger lib.com.lihaoyi/geny=1.1.0` (expected) |
| b05, b08 | `packageJobs`; `services/Docker/stage` | rc 0; jars built, not run; staging only, no docker CLI |
| s52-s61 / m140 | dataset structural, strict, deployment, 52 validator self-tests, 14 minimiser checks, samples, checksums, `bash -n`, `check_scripts.sh`, no-network | all PASS except deployment (bucket only) |

## Part B - Repository validation (2026-11-08)

### B1. Application comparison (main session)
- `sha256sum -c --strict --quiet .../p3-final-2026-11-08/p3/logs/m150-inventory.sha256` from the repository root: **ALL 110 MATCH**.
- Modes: every file's mode equals the durable candidate; `datasets/scripts`: 14 files 755, 2 files 644.
- `git status --porcelain=v1 --untracked-files=all`: 4 `M` (build.sbt, ledger, two project files), 106 `??`; no path outside the inventory; HEAD `a110f8079353c3041837c54b5d12b14b5daf4e52`; nothing staged.

### B2. sbt check
- **Command** (`r01-repo-check.cmd`):
  ```
  cd /home/logan/projects/cs441-scholarchain || exit 1; COURSIER_CACHE=<SC>/cache/coursier/cache /usr/bin/sbt -batch -Dsbt.log.noformat=true -Dsbt.server.autostart=false -Duser.home=<SC>/cache/home -Dsbt.global.base=<SC>/cache/sbt-global -Dsbt.boot.directory=<SC>/cache/sbt-boot -Dsbt.ivy.home=<SC>/cache/ivy -Dsbt.coursier.home=<SC>/cache/coursier -Dcoursier.cache=<SC>/cache/coursier/cache check
  ```
  (`<SC>` as defined above.)
- **Exit code: 0.**
- **Relevant output:**
  ```
  [info] ledgerCheck: 15 keys, exact key set, sha256 8d819995251cbc9101fcff7f6f31a3275491fad316665f27f87c7925adeb4ebf (unchanged since load)
  [info] graphCheck: core -> {}; entityResolution -> {core}; hadoop -> {core}; rag -> {core}; root -> {}; services -> {core,rag,storage}; sparkAnalytics -> {core}; storage -> {core}; no module-local build code
  [info] scalafmtVersionCheck: .scalafmt.conf version 3.11.5 equals the ledger
  [info] pinsCheck: core resolves every ledger-pinned library at its ledger value
  [info] pinsCheck: rag resolves every ledger-pinned library at its ledger value
  [info] pinsCheck: storage resolves every ledger-pinned library at its ledger value
  [info] pinsCheck: entityResolution resolves every ledger-pinned library at its ledger value
  [info] pinsCheck: hadoop resolves every ledger-pinned library at its ledger value
  [info] pinsCheck: services resolves every ledger-pinned library at its ledger value
  [info] pinsCheck: sparkAnalytics resolves every ledger-pinned library at its ledger value
  [info] Passed: Total 176, Failed 0, Errors 0, Passed 176
  [info] markTestRun: pre-write ledger re-validation passed (sha256 8d819995251cbc9101fcff7f6f31a3275491fad316665f27f87c7925adeb4ebf)
  [info] markTestRun: wrote /home/logan/projects/cs441-scholarchain/.claude/.last-test-run
  [success] Total time: 70 s (0:01:10.0), completed Nov 8, 2026, 1:16:59 PM
  ```
- **Marker** (written by markTestRun only): before `sbt check: PASS 2026-11-07T19:15:26.771742581Z`; after **`sbt check: PASS 2026-11-08T19:16:59.610744147Z`**.

### B3. Dataset validation
Commands, from the repository root, with the durable evidence roots:
```
python3 -I datasets/scripts/validate_manifest.py --mode structural --evidence-root main=/home/logan/scholarchain-evidence/p3-final-2026-11-08/p3/data --evidence-root orcid=/home/logan/scholarchain-evidence
python3 -I datasets/scripts/validate_manifest.py --mode strict --evidence-root main=/home/logan/scholarchain-evidence/p3-final-2026-11-08/p3/data --evidence-root orcid=/home/logan/scholarchain-evidence
python3 -I datasets/scripts/validate_samples.py
(cd datasets && sha256sum -c --strict --quiet checksums/SHA256SUMS)
cmp datasets/samples/orcid/raw-retrieval-log.tsv /home/logan/scholarchain-evidence/orcid-raw/PROVENANCE.tsv
(cd /home/logan/scholarchain-evidence && sha256sum -c --strict --quiet p3-final-2026-11-08/p3-final-ORCID-RAW.sha256)
```
| Check | Exit | Output |
|---|---|---|
| structural | 0 | `mode=structural errors=0 evidence_checked=yes evidence_roots=main,orcid` / `RESULT: PASS` |
| strict | 0 | `mode=strict errors=0 evidence_checked=yes evidence_roots=main,orcid` / `RESULT: PASS` |
| samples | 0 | `count orcid records: 10` / `files: 13 total_bytes: 246086` / `RESULT: PASS` |
| SHA256SUMS | 0 | 38/38 OK |
| retrieval logs | 0 | identical; both SHA-256 `2480ee1fdd75f5caf4ab551e5fd14db31460efdfb770af88917119e2ed24532c` |
| raw ORCID inventory | 0 | 31 files verify in place |

Both validation runs reported `input orcid/orcid-api-candidates: acquired` and `input orcid/orcid-public-data-file-2026: not_acquired`. The validators wrote no repository files.

### B4. Deployment validation (separate; not a Phase 3 dataset gate)
```
python3 -I datasets/scripts/validate_manifest.py --mode deployment --evidence-root main=/home/logan/scholarchain-evidence/p3-final-2026-11-08/p3/data --evidence-root orcid=/home/logan/scholarchain-evidence
```
**Exit 1, FAIL**, one error only:
```
FAIL: deployment.raw_bucket is not resolved (state='unresolved', value=None); set storage.rawBucket / RAW_BUCKET from infrastructure outputs
mode=deployment errors=1 evidence_checked=yes evidence_roots=main,orcid
RESULT: FAIL
```
The raw bucket is supplied later by infra-engineer.

### B5. Whitespace
- `git diff --check` (tracked changes): rc 0, no output.
- `git diff --no-index --check /dev/null <file>` for each of the 106 new files: 0 files with issues.
- No carriage returns in any changed or new file.
- Four retrieved responses intentionally keep their original missing final newline, matching the frozen hashes: `datasets/samples/crossref/crossref-works-by-dblp-doi.json`, `datasets/samples/dblp/dblp-kdd2023-authorships.sparql.json`, `datasets/samples/dblp/dblp-kdd2023-works.sparql.json`, `datasets/samples/openalex/openalex-works-by-dblp-doi.json`.

## Not run
No Docker execution, Spark/Hadoop jobs, AWS/MCP use or deployment. shellcheck NOT RUN. The disputed denied probe was not rerun. Unchanged scratch tests were not repeated beyond the repository `sbt check`.
