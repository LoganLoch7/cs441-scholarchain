# Phase 2 - Test report

- **Assembled by:** the main orchestrator session, at the human architect's request, without subagents
- **Assembly date:** 2026-11-07
- `S` = `/tmp/claude-1000/-home-logan-projects-cs441-scholarchain/b5184c08-8161-41b5-9a95-3fc5c42d6d9d/scratchpad`; raw logs are in `S/p2r3/logs/`. The scratch is session-local; a durable backup is pending.
- **Runner** (all sbt runs): the installed `/usr/bin/sbt` (-> `/usr/share/sbt/bin/sbt`, launcher sbt-launch 2.0.11, which boots sbt 1.13.0), run directly with the prefix `COURSIER_CACHE=S/p2r3/cache/coursier/v1` and the flags `-batch -Dsbt.log.noformat=true -Dsbt.server.autostart=false -Duser.home=S/p2r3/cache/home -Dsbt.global.base=S/p2r3/cache/sbt-global -Dsbt.boot.directory=S/p2r3/cache/sbt-boot -Dsbt.ivy.home=S/p2r3/cache/ivy -Dsbt.coursier.home=S/p2r3/cache/coursier -Dcoursier.cache=S/p2r3/cache/coursier/v1`. Each run's `.cmd` file records its cwd, prefix and argv, and its `.rc` file the exit code. JDK: Ubuntu OpenJDK 17.0.20.1. The inherited environment was not audited, so no hermetic claim is made. The home caches (`~/.sbt`, `~/.cache/sbt`, `~/.ivy2`, `~/.cache/coursier`) were unchanged (d00 vs k61).

## Part A - Scratch evaluation (stand-in module sources and tests; NOT repository evidence)
The scratch prototype `S/p2r3/proto/` carried scratch-only stand-in sources and tests for all seven modules: 7 module test summaries, 10 tests. Markers written there are experimental output only.

### A1. Positive runs
| Run | Command | rc | Log | Result |
|---|---|---|---|---|
| canonical proto check ×4 | `check` | 0 | f19-check1/2, k45, k46 | pass; marker created, then refreshed |
| rev2 baseline | `check` (S/p2r3/rev2) | 0 | r23 | 7 summaries / 10 tests; pre-write re-validation logged |
| Spark / Hadoop local tests | `hadoop/test sparkAnalytics/test …` | 0 | h01 | sbt-classpath tests in forked JDK 17 JVMs (Spark `local[1]`; Hadoop LocalJobRunner with a no-provider SLF4J warning). The assembled jars were NOT executed. |
| assemblies | `hadoop/assembly sparkAnalytics/assembly` | 0 | h01; listings h02/h03 (stdout-only `unzip -Z1`), h05 hashes, h06 analysis | static listing: scala-library 2.13.17 and scala3-library bundled; no Spark/Hadoop/SLF4J/Log4j/Logback classes |
| Docker staging (corrected) | `services/Docker/stage` | 0 | h07-h10 | both FROM lines `--platform=linux/amd64 eclipse-temurin:17.0.21_9-jre-noble@sha256:fb0da40063b0863508ee2b0fa4356fd911be73dd0f19b417d6b3dd2b1a5f59f8`. Staging only; no image built, pulled or run. In the earlier staging run (h01), a plugin "docker version" warning was observed and a CLI query is INFERRED (no trace). |

### A2. Negative cases (corrected entry points)
| Case | Entry point(s) | rc | Failure stage | Marker evidence | Log |
|---|---|---|---|---|---|
| 9 ledger fixtures (missing, extra, duplicate, case-duplicate, `+`, SNAPSHOT, colon key, empty, Hadoop mismatch) | `check` only | 1 each | build load, `Ledger$LedgerException` | none existed; none created | g01-g09 |
| scalafmt version mismatch | `check`; `markTestRun` | 1; 1 | scalafmtVersionCheck | none before or after | g10, g11 |
| misformatted root build.sbt | `check`; `markTestRun` | 1; 1 | build-file format check | unchanged; manifests unchanged | k13-k15 |
| module fmt strong control | `core/compile scalafmtCheckAll`; `fmt`; `check`; `markTestRun` | 1; 0; 1; 1 | module format check | fixture byte-identical; markers identical | k16-k20 |
| compile error / warning / failing test | `check`; `markTestRun` | 1; 1 each | E007 / E198 / Failed 1 | identical before, between and after | k21-k23 |
| forbidden edge; module-local build.sbt; module-local project/; wrong ID; missing ID | `check`; `markTestRun` | 1; 1 each | graphCheck | identical before and after both runs (no record between them) | k24-k27, k34 |
| 7 unsafe marker paths | `markTestRun` only | 1 each | marker write refused after all gates | decoys and targets unchanged | k28-k33, k35 |
| ignore rules (scratch git, staging only) | git; Stop-gate pathspec | 0 | - | outputs ignored; unignored source control reported `??` | k36-k43 |
| changed-after-load (bounded sbt shell) | `ledgerCheck`, `check`, `markTestRun` | errors in session | ledgerCheck "changed since the build was loaded" | unchanged (k52 = k53) | k50-k53 |

### A3. rev2 targeted validations
| Case | rc | Result | Log |
|---|---|---|---|
| misformatted project/ledger-shared.sbt; misformatted project/project/Ledger.scala | 1/1 per entry point | rejected; `fmt` rewrote only the build file; marker unchanged | r26-r27, r34-r37 |
| Scala 3 file in package `project` | 0 | passes; the frozen original config fails with `[dialect scala212]` (r30) | r28-r30 |
| foreign-build dependency and aggregate | 1; 1 | graphCheck names the foreign build; marker unchanged | r31, r38 |
| ignore rules with nested build-source controls | 0 | outputs ignored; 5 controls reported | r32, r39-r45 |
| bootstrap tree (the nine files only) | 0 | PASS with 0 module sources and 0 tests | r33 |
| ledger change during an in-progress check | 1 | initial ledgerCheck passed; all tests passed, including a 900 s scratch suite; markTestRun refused: "dependency ledger changed during the run"; marker unchanged | r46-r49 |
| Docker publish (static inspect) | 0 | `fail(...)` definitions; not executed | r24, r25 |

## Part B - Repository runs (0 module sources, 0 tests)

### B1. Bootstrap after application
- Command: as in the runner line above, cwd `/home/logan/projects/cs441-scholarchain`, `check` (`x02-repo-check.cmd`, started 2026-11-07T06:54:05Z).
- rc **0**. Result: **PASS — bootstrap only, 0 module sources, 0 tests.**
- Marker: missing beforehand; afterwards mtime_ns 1794034475035477916, `sbt check: PASS 2026-11-07T06:54:35.038636226Z` (`x04`).
- Nine-file hashes 9/9 OK before (`x01`) and after (`x08`).

### B2. Probe 10 - Stop-gate marker (2026-11-07)
| Step | Observation | Class | Evidence |
|---|---|---|---|
| 1 | 9/9 hashes OK; marker mtime_ns 1794034475035477916 (`… 06:54:35.038636226Z`); the nine files untracked; 0 module sources or tests | command result | p10-01..03 |
| 2 | comment line added to project/ScholarchainBuild.scala: SHA-256 `f337ba750c27447b1b03caab4ab9f8c46f0e98f4c3e8c102b0c85d5163d4b649`, mtime_ns 1794078666844407925, strictly newer than the marker | command result | p10-04 |
| 3 | build-engineer's real SubagentStop was **blocked**: "Uncommitted source/build changes (newest: project/ScholarchainBuild.scala) are not covered by passing-test evidence: .claude/.last-test-run is older than the newest relevant change. …" (`verify-tests-ran.sh`), 2026-11-07T19:11:33.143Z | **LIVE** | subagent transcript line 2509; extract `S/live-hook-events/` |
| 3a | the main-session Stop was **blocked** with the same reason, 2026-11-07T19:12:17.973Z. The orchestrator did not start a parallel check, to avoid colliding with the probe. | **LIVE** | main transcript line 1983; extract |
| 4 | `check`: rc 0; 0 module sources and 0 tests; pre-write re-validation passed; marker refreshed to mtime_ns 1794078778943960845 (`… 19:12:58.946924781Z`) | command result | p10-05..07 |
| 5 | temporary `object Probe10Broken { val x: Int = probe10UndefinedIdentifier }`; `check` rc **1**: `not found: value probe10UndefinedIdentifier` (build-definition compile); marker identical before and after (mtime_ns 1794078778943960845) | command result | p10-08..10 |
| 6 | restored with the Write tool from `S/p2r3/rev2/project/ScholarchainBuild.scala`; `cmp` 0; 9/9 hashes OK; final `check` rc 0; marker mtime_ns 1794078926767907000 (`… 19:15:26.771742581Z`), newer than the restored file (1794078867845345874); git status: the nine untracked files only | command result | p10-11..15 |
| final stop | no further SubagentStop `hook_blocking_error` after line 2509; the agent transcript ends at 19:15:46.433Z (line 2544) and the harness reported the agent task completed | **LIVE** observation of normal completion | transcript; extract |

**Interpretation limit:** `verify-tests-ran.sh` prints nothing when it allows a stop, and it also has `stop_hook_active` loop protection (it blocks at most once per stop). The saved transcripts contain only the rendered block messages, not the hook's stdin. They therefore do not establish which allow branch applied to the final stop (marker fresh, or loop protection). That the fresh-marker condition held is supported only by the marker and file mtimes recorded in step 6.

An earlier SubagentStop block (2026-11-07T06:54:09.337Z, "newest: project/project/Ledger.scala … .claude/.last-test-run is missing") occurred while the B1 bootstrap check was still running (LIVE, transcript line 2447).

## Not run
No Spark/Hadoop jobs or tests in the repository; no Docker build or run; no EMR; no scanners. The Phase 1 hook suites were not re-run in Phase 2 (their last run is recorded in phase-01/r7j-post-ratification-probes.md).
