# Phase 4 - Test report

- **Assembled by:** the main orchestrator session, at the human architect's request (2026-11-09), without subagents
- `P4` = `/tmp/claude-1000/-home-logan-projects-cs441-scholarchain/d7d968d5-72d4-41ef-bf36-b5fbb017191d/scratchpad/p4`. Scratch logs up to the candidate freeze are durable in `p4-evidence.tar.gz` (human-gate.md); the repository-validation logs (Part B) postdate that archive.
- **Runner:** `/usr/bin/sbt` (sbt 1.13.0), OpenJDK 17.0.20.1, through `P4/bin/p4sbt.sh` (SHA-256 `2d3851f50644fadad7fa8a7f9c37c562004aec3da50668bcee8cebcf6e8d3d83`).

## Isolation and limits (every run)
- `timeout --kill-after=30 1200 unshare --user --map-root-user --net`, loopback only (each log records `# netns links: lo ... <LOOPBACK,UP,LOWER_UP>`).
- Probe without Hadoop (`P4/logs/netns-probe.log`): inside the namespace TCP to 1.1.1.1:443 was unreachable and DNS failed; loopback listen worked; a host control connection to repo1.maven.org succeeded.
- Offline resolution: `COURSIER_MODE=offline`, `-Dsbt.offline=true`; isolated caches under `P4/cache` (copy of the Phase 3 cache). New cache files after all runs: 0 (`P4/logs/cache-inventory-before.txt` vs after).
- sbt JVM `-Xmx2048m`; forked hadoop test JVM `-Xmx1g`, `-XX:+ExitOnOutOfMemoryError`, `java.io.tmpdir = modules/hadoop/target/test-tmp`; suites serial in one test group; local map/reduce concurrency `mapreduce.local.{map,reduce}.tasks.maximum = 2`; integration tests bounded (5-minute BoundedSuite, run deadline, per-job timeout); inputs: committed samples plus labelled generated fixtures (cap 16 MiB per run).

## Part A - Scratch candidate (selected runs; logs under `P4/logs/`)
| Run | Command | Result |
|---|---|---|
| o01 | `check` (unchanged clone) | rc 0; 176 passed (baseline) |
| o16 | `check` with a deliberate failing probe | rc 1; only the probe failed; marker unchanged (o16-marker.txt) |
| o17 | probe removed by the orchestrator | logged (ownership deviation, agent-report.md) |
| o12, o14, o21, o34 | intermediate hadoop/test runs | failures diagnosed and fixed (review-report.md) |
| o43 | final `check` on the frozen 136-file candidate | **rc 0; core 311/311, hadoop 232/232 (543)**; marker 2026-11-09T00:41:48.774672688Z; inventory pre == post (`ab74391e...fcf1`) |

## Part B - Repository validation (2026-11-09)
### B1. Application comparison (orchestrator)
- `sha256sum -c --strict --quiet /home/logan/scholarchain-evidence/p4-candidate-2026-11-08/final5-inventory-post.sha256` from the repository root: **ALL 136 MATCH**.
- `cmp` against the scratch candidate: 136/136 identical; mode 644 for all 136.
- Change list (`git diff --name-only` + untracked) equals `final5-paths.txt`: 15 modified, 121 new; nothing staged; no tracked mode change; HEAD `73a305954a38776b2f46cbcf724bddac2f0a8807`.

### B2. sbt check
- **Command (executed by the orchestrator):**
  ```
  P4R=/home/logan/projects/cs441-scholarchain /tmp/claude-1000/-home-logan-projects-cs441-scholarchain/d7d968d5-72d4-41ef-bf36-b5fbb017191d/scratchpad/p4/bin/p4sbt.sh r01-repo-p4-check check
  ```
  The wrapper runs, inside the namespace above: `COURSIER_MODE=offline COURSIER_CACHE=<P4>/cache/coursier/cache /usr/bin/sbt -batch -J-Xmx2048m -Dsbt.offline=true -Dsbt.log.noformat=true -Dsbt.server.autostart=false -Duser.home=<P4>/cache/home -Dsbt.global.base=<P4>/cache/sbt-global -Dsbt.boot.directory=<P4>/cache/sbt-boot -Dsbt.ivy.home=<P4>/cache/ivy -Dsbt.coursier.home=<P4>/cache/coursier -Dcoursier.cache=<P4>/cache/coursier/cache check`.
- **Started:** 2026-11-09T01:58:07Z. **Exit code: 0.** Total time 210 s.
- **Logs:** `P4/logs/r01-repo-p4-check.log` (SHA-256 `1658203fa0e7df5c52aa4d1c957c3ded34f738a17b019fc689b29ac858c2efc5`), cleaned copy `P4/logs/r01-clean.log` (`b9a73129f9a7414d301549faccf5b1b635ef25fba1f96b1b19bf767dedd5bf74`).
- **Relevant output:**
  ```
  # git HEAD 73a305954a38776b2f46cbcf724bddac2f0a8807
  # netns links: lo               UNKNOWN        00:00:00:00:00:00 <LOOPBACK,UP,LOWER_UP> ;
  [info] ledgerCheck: 15 keys, exact key set, sha256 8d819995251cbc9101fcff7f6f31a3275491fad316665f27f87c7925adeb4ebf (unchanged since load)
  [info] graphCheck: core -> {}; entityResolution -> {core}; hadoop -> {core}; rag -> {core}; root -> {}; services -> {core,rag,storage}; sparkAnalytics -> {core}; storage -> {core}; no module-local build code
  [info] scalafmtVersionCheck: .scalafmt.conf version 3.11.5 equals the ledger
  [info] pinsCheck: hadoop resolves every ledger-pinned library at its ledger value
  [info] Passed: Total 311, Failed 0, Errors 0, Passed 311
  [info] Passed: Total 232, Failed 0, Errors 0, Passed 232
  [info] markTestRun: pre-write ledger re-validation passed (sha256 8d819995251cbc9101fcff7f6f31a3275491fad316665f27f87c7925adeb4ebf)
  [info] markTestRun: wrote /home/logan/projects/cs441-scholarchain/.claude/.last-test-run
  [success] Total time: 210 s (0:03:30.0), completed Nov 8, 2026, 8:01:54 PM
  # rc=0
  ```
- **Marker provenance** (`P4/logs/r01-repo-marker.txt`, SHA-256 `45e5e1160d5a30627ed3a2f8383251141ef13d6e1ba4545577952a2f6261dfc6`): written only by the repository's markTestRun (log line above); never created, copied or touched manually. Before `sbt check: PASS 2026-11-08T19:16:59.610744147Z` (Phase 3); after **`sbt check: PASS 2026-11-09T02:01:54.168432234Z`**. The marker is gitignored.
- **Downloads:** 0 new cache files.

### B3. Post-run integrity and whitespace
- All 136 files still match the inventory after the run; `git status` identical before and after (136 entries; `target/` and the marker are ignored).
- `git diff --check` (tracked changes): rc 0, no output.
- `git diff --no-index --check /dev/null <file>` for each of the 121 new files: 0 files with issues. No carriage returns in any candidate file.

## MapReduce evidence: real samples vs synthetic fixtures
- **Real committed samples** (DBLP SPARQL JSON, OpenAlex and Crossref API subsets, minimised ORCID; read in place, SHA-256-pinned): J01s -> J07 -> J08: 15 works, 84 mentions and authorships, 15 teams, 221 pair candidates, largest team 9 (36 pairs), 0 rejects; J02: 30 source works, 10 persons, 39 institutions, one DOI_MALFORMED annotation (ORCID residual D1 `11589/246923`, kept raw); J03: 199 identifier groups (99 CROSS_SOURCE, 100 UNIQUE), 1 missing key (D1); DOI joins 15/15 with Crossref and with OpenAlex. These values were hand-specified in tests and verified, not forced (SparqlSamplePipelineSuite, SparqlSampleE2ESuite, SourceSamplesSuite). The DBLP sample is SPARQL JSON, not native XML.
- **Synthetic, labelled fixtures and generated inputs** (no native DBLP XML was processed): record boundaries at every split offset; malformed start tags; ISO-8859-1/UTF-8; entities, XXE canary, closed loopback port, billion laughs; teams of 0-1000 (a 600-author team emits 0 pairs and PAIRS_NOT_EMITTED 179700); common-name blocking ladders (3000-member blocks, maxBlockSize 5, peak buffer <= 6, 18002 member lines); exact-identifier overflow (late CROSS_SOURCE/CONFLICT/DUPLICATE flips; IDENTIFIER_GROUP_MEMBERS 6017; peak retained 3); deadline, cancellation, cleanup and fatal-escape tests.
- **Determinism:** identical-configuration runs give identical files and lines; R=1 vs R=2 give identical normalised multisets (per-task stats compared by merged value); only explicit run fields are normalised and upstream run IDs are mapped.
- **Output locations:** scratch runs under `P4/repo/modules/hadoop/target/{test-tmp,sample-runs}` (in `p4-evidence.tar.gz`); the repository validation run under `/home/logan/projects/cs441-scholarchain/modules/hadoop/target/{test-tmp,sample-runs,test-reports}` and `modules/core/target/test-reports` (ignored by git; preserved only by the supplemental closeout archive).

## Not run
No EMR, HDFS/YARN, Spark execution, Docker, AWS, MCP, deployment or full-corpus run. No native DBLP XML acquisition. No scanners. No repeat test run after the repository validation.
