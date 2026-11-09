# Phase 4 - Human work orders and rulings (raw ingestion and Hadoop MapReduce)

- **Phase:** Phase 4 (raw ingestion and Hadoop MapReduce), course README lines 1107-1200 and 2192-2247
- **Decided by:** Logan Loch, human architect
- **Assembled by:** the main orchestrator session, at the human architect's explicit request (2026-11-09), without subagents
- **Content:** the human's instructions as given in the session. Text marked **EXACT** is quoted verbatim. Text marked **SUMMARY** is the orchestrator's condensed record of a longer message. Nothing here is invented.

## Starting point
- HEAD and `origin/main`: `73a305954a38776b2f46cbcf724bddac2f0a8807` (Phase 3 accepted at `2611052bf83eea2e9a34414b100fb26e433fd656`; clean tree).
- Authoritative course snapshot named by the human: `/home/logan/scholarchain-evidence/p3-final-2026-11-08/course/README.md`.

## 1. Read-only preflight (SUMMARY, 2026-11-08)
Restore the accepted state; read CLAUDE.md, docs/agents.md and the Phase 3 records; do not repeat the Phase 1 probe campaign. One fresh hadoop-engineer for a bounded read-only implementation plan and test-engineer for an independent read-only adversarial-test plan; neither may modify the repository or run sbt/Hadoop. Map every Phase 4 requirement to jobs (DBLP XML record boundaries; DBLP, OpenAlex, Crossref, ORCID normalisation; exact identifiers; bounded blocking; deterministic candidate features; teams, author-paper records and unordered pair candidates; partitioned Spark outputs); at least two real MapReduce jobs; inspect actual core types; plan synthetic labelled XML fixtures and safe DTD handling; propose a bounded LocalJobRunner execution; return a compact work order. No writes, staging, commits, pushes or deployment.

## 2. Implementation rulings (SUMMARY with EXACT excerpts, 2026-11-08)
1. Independent tests use the existing hadoop project: test-engineer sources under `tests/hadoop/src/test/{scala,resources}/**`, added by build-engineer as extra unmanaged Test directories; "No factory amendment is authorized." A deliberately failing scratch fixture must show that an independent-test failure blocks markTestRun.
2. Blocking/features: entity-resolution-engineer specifies versioned semantics, domain-engineer owns shared contracts and pure functions in core, hadoop-engineer implements MapReduce mechanics; no matching decisions, calibration or thresholds in hadoop; no hadoop -> entityResolution edge; blocking and candidate features are completed in Phase 4.
3. Minimal core additions D-a..D-g; D-f must preserve the accepted v1 wire contract and goldens (sidecar or new version); raw identifiers preserved; no global DOI rewriting; confirm the suspected surrogate-pair behaviour with a test before changing it.
4. Cache correction: the Phase 3 isolated cache exists; Maven Central downloads only for missing artifacts of the existing approved toolchain and closure; record downloads separately from cache hits.
5. **EXACT excerpt:** "I acknowledge the previously documented unresolved Hadoop/transitive and sbt-toolchain advisories and authorize this bounded local evaluation, including the generated adversarial fixtures." Conditions: LocalJobRunner and local filesystem only; no EMR, HDFS/YARN, Spark execution, Docker, AWS or MCP; inputs only approved samples and labelled generated fixtures, at most 16 MiB; at most 2 local map and 2 reduce tasks; forked test JVM 1 GiB; integration-suite timeout 5 minutes, overall 20 minutes; outputs confined to scratch/test temporary directories and build targets; first prove an unprivileged network namespace with a minimal probe, then run offline inside it; no automatic fallback to host networking. "this is not blanket acceptance of R1-R7."
6. Implementation corrections: compatible secondary-sort partitioning and grouping; preserve source encoding; verify record boundaries; no external entity retrieval; rejects keep location/hash/snapshot/run/reason; visible accounting for oversize blocks and teams; 15/84/15/221 are values to verify, not force; determinism normalises only explicit run fields and maps upstream run IDs.
7. Native XML: synthetic labelled fixtures and the real DBLP SPARQL pipeline; neither is evidence of an acquired native DBLP XML export; no full-corpus download.
8. Finish implementation and review; route core/build/policy to owners; do not change sources under a running build. No accepted-repository edits, human evidence records, staging, commits, pushes, controlled-file changes or deployment.

## 3. Corrections before acceptance (SUMMARY, 2026-11-08)
- Bound oversized-block memory (BlockingPassReducer retained every member) without truncation; add an independent overflow test.
- Make the integration-test deadline stop execution (propagate cancellation, stop active work, prevent later jobs, fail closed if termination cannot be established); deterministic timeout test.
- **EXACT excerpt:** "After an actual hook denial, stop the affected action and report it; do not reissue it through another tool or agent." Record the orchestrator's deletion of test-engineer's probe as an ownership deviation.

## 4. Block-member contract approval (SUMMARY with EXACT excerpt, 2026-11-08)
**EXACT:** "I approve the proposed Phase 4 block-member contract change for implementation in scratch. This approves the design change, not acceptance of the completed Phase 4 candidate." Decisions: CandidateBlock drops inline members, keeps exact memberCount and gains membersDigest; new candidate-block-member-v1; ordinals 1..N after deduplication in code-point order, numeric order within each blockId partition; digest byte-equivalent to `Hashing.digest("candidate-block-members", blockingVersion, blockId, ref_1, ..., ref_n)` computed incrementally; streaming verifier now; Phase 5 must consume verified membership; buffering bounded to maxBlockSize + 1; candidate-block-v1 revised in place (unaccepted); blocking-v1, features-v1, MatchCandidate and Phase 3 contracts unchanged.

## 5. Reviewer findings 2 and 3 (SUMMARY, 2026-11-08)
Bound exact-identifier aggregation (exact memberCount, smallest memberLimit refs, truncated flag, sources and status from all members; no unbounded set/map); confirm termination on every job exit path after submission. The emitted-pair buffering bound may remain a documented residual; keep the separate block-member dataset; no new verification MapReduce job.

## 6. Validation tightening and completion status (SUMMARY with EXACT excerpt, 2026-11-08)
**EXACT:** "I approve the disclosed validation tightening: reject scheme-incompatible members anywhere in an exact-identifier group, including beyond the retained prefix. Preserve valid-input behavior and record this decision." Correct `Ctx.abort`: a throwing or unavailable completion check is unknown, not true; confirm only after a successful completion observation and no LocalJobRunner threads; otherwise TerminationUnconfirmed, quarantine and retain the permit; keep the mayRun fallback.

## 7. Fatal-error cleanup escape and backup (SUMMARY, 2026-11-08)
If cleanup aborts after submission may have begun, the outer handler must not confirm from an empty thread scan; quarantine the gate and retain its permit; preserve both failures; deterministic test with an injected LinkageError; no memory exhaustion or stack overflow. Then prepare the frozen review package and a human-run durable backup command (exclude dependency caches; keep evidence under target/).

## 8. Acceptance and application (EXACT, 2026-11-09)
> I accept this exact 136-file Phase 4 candidate for application and bounded local repository validation. The final scratch check passed 543 tests: core 311 and Hadoop 232.
>
> I accept the documented residuals for this bounded scope: configured emitted-pair buffering; producer checks distinguished from complete membership verification; the requirement for Phase 5 to verify membership before use; LocalJobRunner thread-model evidence not independently verified; counter-only predicate duplication; configuration-based concurrency verification; the new required configuration keys; and fatal-error wrapping that preserves quarantine. Native XML evidence remains synthetic. Earlier process deviations remain recorded as deviations, not retroactively approved.
>
> O2, O6 and advisory restrictions R1-R7 remain open. This grants no deployment, full-corpus execution or blanket future toolchain authorization.

Application steps (SUMMARY): read-only prechecks; apply through the authorized owners with Write/Edit, exact bytes and modes; stop any file a tool cannot reproduce; verify all 136 files and modes; then one repository sbt check under the previously authorized isolation with a new log name; markTestRun must write its own marker; whitespace checks; stop before evidence records, staging, commits, pushes or Phase 5.

## 9. Evidence records (SUMMARY, 2026-11-09)
The main orchestrator writes these five records itself; do not delegate; record observed facts and actual decisions; do not describe reviewer approval as human acceptance; do not create commit.txt yet; prepare a supplemental closeout archive command without executing it.
