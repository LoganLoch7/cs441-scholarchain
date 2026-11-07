# Phase 2 - Review report

- **Assembled by:** the main orchestrator session, at the human architect's request, without subagents
- **Assembly date:** 2026-11-07
- **Reviewer:** project code-reviewer (read-only: Read, Grep, Glob; no writes). One instance served the R7j pre-Phase-2 review; a fresh instance served the rev3 reviews below and was resumed for each bounded follow-up.
- `S` = `/tmp/claude-1000/-home-logan-projects-cs441-scholarchain/b5184c08-8161-41b5-9a95-3fc5c42d6d9d/scratchpad`

## 0. Pre-Phase-2 R7j content review (2026-11-05)
- **Verdict:** APPROVE for Phase 2 start; no blocking findings.
- **Nonblocking findings:**
  - N1: the Stop-gate filter and sbt-generated files.
  - N2: an unratified-markTestRun wording conflict, resolved later by the human's ratification.
  - N3: the build-code fence covers only `modules/`.
  - N4: a tests-project dependency edge, ruled out.
  - N5: stale PENDING labels; the human ruled R7j in force.

## 1. Initial nine-file review (frozen original candidate, `S/review-p2r3/REVIEW-PACKET.md`)
- **Verdict:** APPROVE; no blocking build defect.
- **Verified:**
  - one ledger parser for both build layers, with accept/reject parity against the hook's LEDGER_PY;
  - the exact key set;
  - changed-after-load detection;
  - markTestRun running the gates before a fixed no-follow marker path;
  - the graph and project IDs;
  - no dependencyOverrides.
- **Evidence and reporting gaps:**
  - E1: the suite count wording.
  - E2: the zero-test bootstrap was untested and needed labelling.
  - E3: the ledger comment and provenance.
  - E4: stale comments.
  - E5: untested negative paths.
- **Deferred deployment limitations:**
  - D1: both assemblies bundle scala-library and scala3-library; Spark/EMR policy deferred.
  - D2: Logback/SLF4J evidence is limited.
  - D3: Docker staging only.
- **Hygiene:**
  - N1: .gitignore hid nested build code.
  - N2: the scala212 override also matched module `project` packages.
  - N3: graphCheck compared edges by ID only.
  - N4: no ledger re-read before the marker write.
- **Orchestrator correction of the evaluation report** (from the logs):
  - real entry points per negative case: nine ledger fixtures through `check` only, the unsafe-marker cases through `markTestRun` only, the remainder through both;
  - the assembled jars were never executed;
  - MUnit claims limited to the 1.3.4 and 1.3.6 POMs examined;
  - Docker staging kept separate from the inferred earlier `docker version` query.

## 2. Bounded rev2 review (`S/review-p2r3/REV2-ADDENDUM.md`)
- **Verdict:** APPROVE. All five requested changes are correct and complete:
  1. the formatter dialect is scoped by a regex excluding `/modules/` and `/src/`, with the path limitation documented;
  2. graphCheck compares full ProjectRef references, including the build URI;
  3. the .gitignore rules are root-anchored;
  4. a fresh `Ledger.load` runs inside the marker write step, with "narrows, does not eliminate" stated;
  5. the comments are corrected, and the ledger line 1 changed by dependency-updater only.
- **Minor gaps** (accepted by the human at ratification):
  - E1: the "ONLY" wording in .scalafmt.conf:6-7;
  - E2: no positive scala212-dialect test for build files;
  - E3: the mid-check write timing comes from the orchestrator's record;
  - E4: a log reference, resolved by the orchestrator: r23 shows 7 summaries / 10 tests, rc 0.

## 3. Advisory review of the applied ledger (2026-11-07)
**Sources and method:**
- OSV (`POST https://api.osv.dev/v1/querybatch`; `GET /v1/vulns/{id}`, 92 ids, 0 failures), lookup 2026-11-07T08:19:55Z.
- GitHub Advisory Database REST, unauthenticated (`GET https://api.github.com/advisories?ecosystem=maven&affects=…`), for the direct coordinates only. The `scalafmt-core_2.12` lookup ran at 2026-11-07T18:46:04Z.
- Positive control: netty-handler 4.2.7.Final gave the same 5 ids in both sources.
- Tools: curl, jq and python3 on saved responses. No MCP, no credentials, no scanners.

**Direct entries:** no matching advisory in either source for the 12 ledger entries (as actually used: `scala3-library_3`, `scala-library`, `spark-sql_2.13`, `hadoop-client-api`, `hadoop-client-runtime`, `munit_3`, `slf4j-api`, `logback-classic`, **`scalafmt-core_2.12`** (corrected from `_2.13`), and the three plugins as `_2.12_1.0`), sbt 1.13.0, or sbt-launch 2.0.11. The launcher attribution is established from the installed runner script and the isolated-home jar, whose SHA-1 matches. "None found" is not proof of safety.

**Transitive coverage:** OSV only.
- 184 coordinates from the 14 exported module classpaths of the scratch proto build.
- 355 coordinates from the scratch download cache.

**Affected categories** (114 rows, 92 ids; `S/advisory/findings-v3.tsv`):
- **A, exported module classpaths, Test only:**
  - `sparkAnalytics/Test` (Spark Provided transitives): netty 4.2.7.Final family (including CRITICAL GHSA-c4c3-7fpv-j4q5), bcprov-jdk18on 1.80 (CRITICAL GHSA-574f-3g2m-x479, GHSA-9pwp-9qqc-pr26), jackson 2.20.0, lz4-java 1.8.0 (7 of 8 with no fixed version), snappy-java 1.1.10.8, zookeeper 3.9.4, guava 32.0.0-jre, aircompressor 2.0.2, log4j 2.24.3.
  - `hadoop/Test`: snappy-java 1.1.10.4.
  - No Runtime classpath contains an affected package.
- **B, the sbt 1.13.0 boot directory (scratch):** jline-builtins and jline-reader 3.27.1, log4j-api 2.25.4.
- **C, download cache only (use UNVERIFIED):** jackson 2.15.1, jline-reader 3.29.0, jsoup 1.17.2.
- **Observed local facts (h01):** SparkUI (Jetty) on 0.0.0.0:4040, sparkDriver on 44981, NettyBlockTransferService on 45905; authentication, UI ACLs and RPC SSL disabled. Reachability and exploitation were not assessed.
- **Applicability:** every class A finding is a version match whose prerequisites are UNVERIFIED.

**Coverage limitations:**
- shaded or relocated contents (hadoop-client-runtime; Spark's relocated Jetty);
- native code in jars;
- non-Maven boot jars, the JDK, the base image, OS packages, any cluster runtime;
- sources other than OSV/GHSA;
- the repository build's own resolution (not exported);
- classes B and C come from scratch caches only.

**Corrections E1-E6 (code-reviewer), incorporated in `ADVISORY-REVIEW-v3.md`:**
- E1: the lz4 count is 7 of 8.
- E2: classes and classpaths added to the table.
- E3: the Netty listeners and RPC SSL disabled.
- E4: classes B and C are from scratch caches.
- E5: the launcher attribution.
- E6: GHSA covered direct coordinates only, and the superseded `_2.13` rows are labelled.

**Hook block:** dependency-updater's `git -C … status` was blocked by its Bash fence. The cause is UNVERIFIED; the hook is unchanged by human ruling.

**code-reviewer verdict:**
- (i) The advisory review is complete within its declared coverage.
- (ii) No finding blocks accepting the local bootstrap.
- (iii) The decisions below are required.

**dependency-updater:** DONE for ledger initialization.

**Completing the review is not remediation and not risk acceptance.**

## 4. Unresolved decisions (all OPEN)
| Id | Required before | Decision |
|---|---|---|
| R1 | further Spark/Hadoop tests | Spark test exposure: SparkUI 0.0.0.0:4040 plus Netty RPC/block servers, with auth, ACLs and RPC SSL disabled. Remediate (restrict UI and RPC/block bind addresses; spark-engineer, or build-engineer via `Test / javaOptions`) or accept the risk explicitly. |
| R2 | further Spark/Hadoop tests | lz4-java 1.8.0: 7 advisories with no fix under this coordinate. |
| R3 | further Hadoop tests | snappy-java 1.1.10.4 on hadoop/Test (fixed in 1.1.10.9). |
| R4 | application use | Class A fixed versions exist (netty 4.2.17.Final, jackson 2.21.7, bcprov 1.85, zookeeper 3.9.5, guava 33.7.2, aircompressor 2.0.3, log4j 2.25.5) but are pinned transitively by Spark 4.1.1 / Hadoop 3.4.2. Overrides are ruled out, so the options are a newer platform release or a new ruling; otherwise, recorded risk acceptance. |
| R5 | application use | Class B sbt runtime: jline fixed in 3.30.15, log4j-api in 2.25.5. Whether a newer sbt ships them is UNVERIFIED. |
| R6 | application use | A jar-content scan for shaded and native contents: perform it, or defer it explicitly. |
| R7 | deployment | A new advisory review against the chosen platform's versions. |

The human's limited execution decision (2026-11-07) allowed the ratified sbt toolchain only for probe 10 and the restoration check. It does not decide R1-R7.
