# ScholarChain Hadoop jobs (hadoop-engineer)

Status: Phase 4 wave 2 candidate. Nothing here counts as verified until the orchestrator returns
the `sbt` logs.

## Runs and job graph

One execution consists of two runs. Each run has its own directory, manifest, report and
export index.

**Ingestion run** (`hadoop.ingest`). It reads source data and writes source-derived records.
Their provenance names the source record and its snapshot.

```
DBLP XML  -> J01  DblpXmlExtractJob    -> work, author-mention, dblp-work-metadata
SPARQL    -> J01s DblpSparqlExtractJob  -> (same datasets)
OpenAlex / Crossref / ORCID -> J02 SourceNormalizeJob -> source-work, source-person, institution
work      -> J07  PublicationTeamJob   -> publication-team, authorship
teams     -> J08  CoauthorPairExpansionJob -> coauthor-pair-candidate, oversize-team
```

**Derived run** (`hadoop.derive`). Its manifest has `parentRunIds = [ingestion run]`. Every
record has `provenance.sourceType = SCHOLARCHAIN` and `inputRunIds = [ingestion run]`; core
requires this, and a run is never its own input.

```
work, source-work, source-person           -> J03 ExactIdentifierJob    -> exact-identifier-group
work + dblp-work-metadata, sources          -> J04 CandidateSignatureJob -> candidate-signature,
                                                                            blocking-exclusion
candidate-signature                         -> J05 level 1 (blocking-level-1)
level-1 fallback members (level 2)          -> J05 level 2
level-1 and level-2 fallback (level 3)      -> J05 level 3   -> candidate-block, pair-occurrence,
                                                                fallback-member, block-stats
pair-occurrence (3 passes)                  -> J06  CandidateJoinJob  -> match-candidate
candidate-signature + match-candidate       -> J06b MemberCoverageJob -> member-without-candidates
```

Every job is a real MapReduce job, with a shuffle and a stable partitioner.

- **Task counters.** `MAP_TASKS` and `REDUCE_TASKS` count the TOTAL number of launched map and
  reduce tasks: each task increments them once, in `setup`. `MAP_TASKS` equals the number of
  input splits (one or more per input file), so it can exceed 2.
- **Concurrency limit.** `mapreduce.local.map.tasks.maximum` / `mapreduce.local.reduce.tasks.maximum`
  = 2, set in `LocalJobConf.entries`, cap concurrent threads, not the task count. In
  hadoop-client-api 3.4.2, `LocalJobRunner$Job.createMapExecutor` builds a fixed thread pool of
  `max(1, min(maximum, numMapTasks))`; `createReduceExecutor` reads the reduce maximum the same way.
- **Empty input.** Reduce tasks run whenever `numReduceTasks > 0`, even with zero splits. A job
  with empty input therefore still runs as a MapReduce job with 0 map tasks and R reduce tasks,
  for example the level-2/3 blocking passes on the sample.

## Common rules

- **Records.** Every dataset line is one JSON record encoded with core `Wire.encode` and its
  core codec, or one hadoop-owned format. Hadoop defines no domain type of its own.
  - Hadoop-owned formats: `hadoop-reject-v1`, `hadoop-skip-v1`, `hadoop-oversize-v1`,
    `hadoop-task-stats-v1`, `hadoop-block-stats-v2`, `hadoop-exact-group-stats-v1`,
    `hadoop-member-without-candidates-v1`.
  - Hadoop-internal intermediates: `hadoop-fallback-member-v1`, `hadoop-pair-occurrence-v1`.
    They carry each blocking member as run-free structured JSON (`entityKind`,
    `researcher`/`work` signature, `signatureDigest`) and never embed `runId` or `provenance`. The
    consuming task rebuilds the CandidateSignature in its own run and checks the digest, so the
    intermediates are byte-identical across executions.
- **Policy lives in core.** Every key, fallback key, eligibility rule, identifier-group coverage
  rule, feature value and pair-expansion limit is a call to core. Hadoop never makes a match
  decision, sets a threshold or emits a confidence. The calls used:
  - `Blocking`, `CandidateFeatures`, `CandidatePair`;
  - the `ResearcherSignature` / `WorkSignature` builders;
  - `ExactIdentifierGroup.of`;
  - `PairRules.pairExpansionAllowed`.
- **Configuration.** Limits come from configuration, never from code.
  - Core: `ingestion.{largeTeamThreshold, minYear, maxPairExpansionTeamSize}` and
    `blocking.{version, maxBlockSize, coauthorContextMaxTeamSize}`. The job fails if
    `blocking.version != Blocking.Version`.
  - Hadoop operational limits: `scholarchainHadoop.*`.
  - The blocking version and `maxBlockSize` are recorded in the manifest parameters.
- **Before entity resolution.** Pair candidates and match candidates refer to source-level refs
  only: `mention:`, `source-author:`, `orcid-record:` and record IDs. No `ResearcherId` is ever
  created.
- **Shuffle keys.** Keys have the form `group NUL part ...`.
  - `StableHashPartitioner` hashes the group key only: SHA-256, first 4 bytes, `& 0x7fffffff`,
    `mod R`.
  - `GroupPrefixComparator` groups on exactly that key.
  - Sort order is Text byte order, which is UTF-8 order and equals core `CodePointOrder`.
  - No combiner is used; values are distinct records.
- **Compression** (verified in the 3.4.2 bytecode):
  - Map output uses DefaultCodec; job outputs are uncompressed.
  - NativeCodeLoader always attempts `loadLibrary("hadoop")`; `isNativeCodeLoaded` is false here.
  - `io.native.lib.available` is ignored by ZlibFactory.
  - The ServiceLoader codecs (Snappy, Lz4) are always registered by file extension, so the driver
    refuses compressed and native-codec inputs.
- **Layout.** A run directory is `<outputRoot>/snapshot=<dblp snapshot>/run=<runId>/`, containing
  `_manifest/`, `jobs/<job>/<dataset>/part-{m,r}-*`, `report/`, `_export/datasets.json` and
  `_scratch/`. The export index lists every dataset of the run; hadoop-only intermediates are
  marked `internal`.
- **Idempotency.**
  - An existing ingestion or derived run directory is refused before anything is written.
  - Nothing is ever overwritten or deleted.
  - An empty dataset is an empty directory.
- **Nothing dropped silently.** Every input item ends up as one of:
  - an accepted record;
  - a counted duplicate;
  - a `hadoop-skip-v1` record;
  - a `hadoop-reject-v1` record, with the path relative to the input root or run, the byte
    offset, a locator, the raw SHA-256 and length, an excerpt, the snapshot, the run ID and core
    finding codes.

  Oversize teams and blocks are never partially expanded.
  - An oversize team gets one `hadoop-oversize-v1` record: size, limit, `wouldEmit`,
    `emitted = 0` and a SAMPLE of member IDs. The full team stays in `publication-team`.
  - An oversize block is written as a core CandidateBlock with its exact memberCount and
    membersDigest; its complete membership is in `candidate-block-member` ("Block members").
- **Counters.** Group `scholarchain.<job>` holds the fixed names (`CounterName`) and the
  blocking-v1 parameterised names:
  - `BLOCK_KEYS_EMITTED.<kind>`, `BLOCK_OVERSIZE.<level>`, `BLOCK_STATUS.<status>`;
  - `DEGENERATE_NAME.<reason>`, `DEGENERATE_TITLE.<reason>`;
  - `GROUP_STATUS.<status>`.

  Further groups:
  - `.reject`: one counter per core FindingCode of rejects;
  - `.annotate`: one counter per ANNOTATE code of accepted records, for example
    DBLP_PID_MALFORMED and DOI_MALFORMED;
  - `.team-size`: the team-size histogram.

  `LARGEST_BLOCK` is a report value (`maxima.largestBlockKey` / `largestBlockSize`), not a
  counter; so is `maxima.peakBufferedMembers` (derived run report).

## Job contracts

| job | input | map out (key -> value) | group | reduce | counters / rejects |
|---|---|---|---|---|---|
| J01 | DblpRecordInputFormat (offset, chunk) | `workId NUL sha NUL path NUL offset(19)` -> envelope(work, meta) | work ID | one distinct record per work ID: work + mentions + metadata. Identical copies: DUPLICATE. Differing copies: all rejected DUPLICATE_SOURCE_RECORD and CONFLICT | INPUT, SKIPPED_TYPE, RECORD_TOO_LARGE, TRUNCATED_RECORD, GAP_REJECTED, MISSING_KEY; UNPARSEABLE_RECORD, MISSING_SOURCE_ID, MALFORMED_STABLE_ID, MISSING_TITLE, AUTHOR_SEQUENCE_CORRUPT, RECORD_TOO_LARGE |
| J01s | 2 x JsonEnvelopeInputFormat | works `key NUL 0 NUL i(8)`; authorships `key NUL 1 NUL ordinal(8) NUL i(8)` | dblp key | join. Ordinals must be exactly 1..n, n = numberOfCreators | ORPHAN_AUTHORSHIP, CONFLICT, SCHEMA_FAILURE |
| J02 | JsonEnvelopeInputFormat per source: OpenAlex `results`, Crossref `message.items`, ORCID `records` | `sourceRecordId NUL sha(line)` -> envelope(line, kind) | source record ID | one record per ID; differing copies rejected DUPLICATE_SOURCE_RECORD | SOURCE_WORKS, SOURCE_PERSONS, INSTITUTIONS, annotate counters |
| J07 | work lines | `workId NUL sha` | work ID | PublicationTeam + AuthorshipRecord | TEAMS, AUTHORSHIPS, NO_AUTHORS, LARGE_TEAM |
| J08 | team lines | `workId NUL i(6) NUL j(6)` -> pair | work ID | identity | EMITTED_PAIR, OVERSIZE_AUTHOR_TEAM, PAIRS_NOT_EMITTED |
| J03 | work, source-work, source-person lines | `scheme TAB value NUL member` -> member | scheme+value | members arrive in canonical order (key `group NUL ref`, Text raw-byte sort = code-point order) and stream into core `ExactIdentifierGroup.Aggregator(scheme, value, maxIdentifierGroupMembers, provenance)`; no member collection is built; any finding fails the task; the group is written with `Wire.encode`. Retained state: at most `maxIdentifierGroupMembers` refs plus the open author-record prefixes; each reducer writes `hadoop-exact-group-stats-v1` (`groups`, `peakRetainedMembers`, `peakOpenRecords`, `largestGroupMemberCount`), max-merged into the derived report `maxima.{identifierGroups, largestIdentifierGroup, peakRetainedGroupMembers, peakOpenRecords}`. The complete membership of a truncated group is recoverable from the J05 IDENTIFIER_GROUP block only for schemes with a blocking-v1 `id-*` key (DOI, arXiv, OpenAlex work, ORCID), NOT for OpenAlex author (`A`) groups | IDENTIFIER_OCCURRENCES, MISSING_KEY (identifier without a normalized value, for example D1), IDENTIFIER_GROUPS, GROUP_STATUS.*, IDENTIFIER_GROUP_LARGE (truncated), IDENTIFIER_GROUP_MEMBERS (sum of memberCount), SCHEMA_FAILURE (unparseable member ref: the task fails) |
| J04 | work, dblp-work-metadata, source-work, source-person | `recordId NUL tag NUL sha` -> line | record ID | core signature builders; work joined with its metadata sidecar; degenerate -> BlockingExclusion | SIGNATURES, DEGENERATE_NAME.*, DEGENERATE_TITLE.* |
| J05 L1-L3 | L1: signatures; L2/L3: fallback members of this level | `renderedKey NUL ref` -> fallback-member | rendered key | see below | BLOCKS, BLOCK_MEMBERS_WRITTEN (= sum of memberCount), BLOCK_KEYS_EMITTED.*, BLOCK_SINGLETON, BLOCK_OVERSIZE.*, BLOCK_OVERSIZE_UNRESOLVED, IDENTIFIER_GROUP_LARGE, DEGENERATE_COAUTHOR_CONTEXT, PAIR_INELIGIBLE, PAIR_SAME_WORK, PAIR_COVERED_BY_ID_GROUP, PAIR_OCCURRENCES |
| J06 | pair occurrences | `pairId NUL blockKey` -> occurrence | pair ID | one MatchCandidate: sorted distinct blockKeys, core BlockIds, features once, core inputDigest | PAIR_EMITTED, PAIR_DUPLICATE_MERGED |
| J06b | signatures, candidates | `ref` -> `S kind refKind` / `C` | ref | ref with a signature but no candidate | MEMBER_WITHOUT_CANDIDATES |

### J05 block reduce

1. **Block size.** It is the number of distinct member refs, which arrive sorted. The block is
   streamed in one pass (`blocking.BlockStreamer`); retained state is at most `maxBlockSize + 1`
   signatures (or one pending ref) plus constant bookkeeping. See "Block members".
2. **Identifier keys** (`id-*`, level 0) give an IDENTIFIER_GROUP block. Its members are complete,
   it never yields pairs and never falls back. Above `maxBlockSize` it is counted
   IDENTIFIER_GROUP_LARGE.
3. **A singleton block** is counted BLOCK_SINGLETON and no record is written.
4. **A block of 2 to maxBlockSize members is EMITTED.** Every pair i < j is classified with core
   `eligibleResearcher` / `eligibleWork` and `coveredByIdentifierGroup`. An emitted pair is
   written as a pair occurrence. The block records its eligible, emitted and covered pair counts.
5. **A larger block falls back or stays unresolved.**
   - `kind` in `Blocking.FallbackKinds`: OVERSIZE_FALLBACK. Each member is re-keyed with core
     `researcherFallback` / `workFallback`, and the new keys are written as fallback members whose
     parent is this block.
   - Otherwise: OVERSIZE_UNRESOLVED. There are no candidates; the members are written in full to
     `candidate-block-member`.
6. **Pass order.** Pass L processes only keys of level L. `rn -> rnc` keys go directly to pass 3
   together with `rng -> rnc`, so a level-3 key forms one block. When several parents feed one
   block, `parentBlockId` is the code-point-smallest parent.
7. **Memory bound.** Since the block-member contract (human-approved 2026-11-08), no block is
   held in memory: the CandidateBlock carries no member list, and the members stream to
   `candidate-block-member`. `maxima.peakBufferedMembers` in the derived run report (merged
   maximum of `hadoop-block-stats-v2`) is at most `maxBlockSize + 1`.
8. **Loud failures.** The J06 join checks that the pair ID recomputed from the two members equals
   the shuffle key, and that both members have a ref kind and source record ID; anything else
   fails the task. J03 fails on a member ref it cannot parse. J04 rejects undecodable record lines
   (SCHEMA_FAILURE) and rejects differing metadata sidecars (DUPLICATE_SOURCE_RECORD).

### Block members (`candidate-block-member-v1`)

- **Path:** `<derived run>/jobs/blocking-level-<L>/candidate-block-member/part-r-NNNNN`, one dataset
  per pass, beside `candidate-block/` (named output `blockmember`; listed in the export index and
  in the derived manifest's `outputSchemaVersions`).
- **Record:** core `CandidateBlockMember{blockId, ordinal, ref, blockingVersion, runId,
  provenance}`; `ordinal` is 1..N after deduplication, in code-point order of `ref`. Every block
  record (every status, including OVERSIZE_* and IDENTIFIER_GROUP) has exactly `memberCount`
  member lines; singletons have neither.
- **Layout:** partitioned by blockId: a block's member lines are in the part file with the SAME
  name as the part file holding its block line (one reducer writes both). Within a part file a
  block's lines are contiguous and in NUMERIC ordinal order (they are written in that order; no
  sort key contains a decimal ordinal, so "10 before 2" cannot arise). The block line of a block
  is written after its members.
- **Digest:** `membersDigest` = core `CandidateBlockMembers.digest` (incremental
  `Hashing.IncrementalDigest("candidate-block-members")` over blockingVersion, blockId and the
  refs in ordinal order).
- **In-job check:** each member line is passed to the core `Verifier.accept` (on a provisional
  block with the final blockId, version, run and provenance) before it is written; any finding
  fails the task. The count and digest (`finish`) are checked over the written files by the
  module tests (`BlockMemberChecks`), because the block's count and digest are only known at the
  end of the stream.
- **How to read it:** stream one member part file; group consecutive lines by blockId; for each
  group look up the block record (same part-file name in `candidate-block/`), call
  `Verifier(block).accept` for every line, then `finish()`.
- **Phase 5** must consume only Verifier-accepted membership (every line accepted, `finish()`
  without findings, `verified == true`) and fail closed on any block that is not verified.

### Records and limits

- **Raw hashes.**
  - XML: the record bytes.
  - JSON items and bindings: their compact ujson re-serialisation.
  - Curated lines: the line bytes.
- **Exact-identifier group members.**
  - Work level: DOI, ARXIV and OpenAlex `W` IDs of DBLP, OpenAlex and Crossref records.
  - Author level: ORCID and OpenAlex `A` IDs of DBLP mentions and source author positions, plus
    the ORCID person record of the same iD.
  - Person work DOIs are not members. A person work DOI without a normalized value (D1) counts as
    MISSING_KEY.

## Determinism

- **What is normalised** (`pipeline.LogicalOutput`), and nothing else:
  - `provenance.runId` at any depth and the top-level `runId`. Each must equal the execution's
    own run ID.
  - `provenance.inputRunIds`, through the correspondence map
    `ingestRunId(execution) -> <upstream-1>`.
- **Checks:**
  - Identical configuration gives identical files and lines for every dataset of both runs.
  - A different reducer count gives identical sorted multisets. The per-task statistics are
    excluded from this check.
- **Stable IDs.** No stable ID contains a run: reject IDs, pair IDs and block IDs are formulas
  over content.

## Local runtime

- LocalJobRunner on the local file system, with at most 2 map and 2 reduce tasks.
- Every Hadoop work directory sits under the run's `_scratch`. `NullGroupsMapping` is used.
- Inputs are capped at 16 MiB.
- One pipeline runs at a time per JVM: a concurrent `LocalPipeline.run` is refused, never queued.

### Run deadline and cancellation (`pipeline.RunControl`)

- `PipelineRequest.control: RunControl` (default: no deadline, a fresh token, 60 s termination
  wait, 100 ms poll, no hook). `deadline: Option[Deadline]` and `token: CancellationToken` stop the
  whole request; `limits.jobTimeoutSeconds` still bounds each job.
- **Never started after a stop.** The stop conditions are checked before anything is written,
  before each run directory is created, and before and after each job is configured. A stopped
  request starts no further job and writes no run report.
- **Active job.** Polled every `pollMillis`. On the deadline, a cancellation, an interrupt of the
  calling thread or the per-job timeout: `Job.killJob()`, then a bounded wait (`terminationWait`)
  until the job reports `isComplete` AND no LocalJobRunner thread is alive (`Termination`: the
  `LocalJobRunner$Job` thread, `LocalJobRunner Map Task Executor #N` threads, and any thread with
  a `LocalJobRunner` frame, which covers the unnamed reduce pool). A kill only interrupts task
  threads, so a task that ignores the interrupt outlives its job's completion; this is why the
  threads are checked too.
- **Outcomes** (each carries `StopEvidence`: plan, launched, completed, stopped, notStarted,
  killRequested/killError, jobReportedComplete, liveRunnerThreads, terminationConfirmed, and
  `System.nanoTime` of detection and confirmation):
  - `DeadlineExceeded` / `PipelineCancelled`: termination confirmed;
  - `JobFailed` with `stop = Some(evidence)`: the per-job timeout, termination confirmed;
  - `TerminationUnconfirmed` (any cause): not confirmed within the wait. The JVM is quarantined:
    every later `LocalPipeline.run` throws `PipelineQuarantined` at once, writing nothing.
    `LocalPipeline.quarantined` reports the reason; `LocalPipeline.quarantine(reason)` trips it.
- **Every exit after submission** goes through the same cleanup (`Ctx.abort`), not only the
  deadline, cancellation and timeout: an unsuccessful job (`StopCause.JobUnsuccessful` ->
  `JobFailed` with `stop`), and any exception from submit, monitoring (`isComplete`), status or
  counter retrieval, output inspection or a later step of the run (`StopCause.Error` ->
  `PipelineAborted`, the original exception as its cause). The cleanup:
  - kills the job if it may still be running (completion false or unknown);
  - re-polls within `terminationWait`. **Decision rule:** for a job whose submission may have
    begun, termination is confirmed only when an `isComplete` call has RETURNED true (completion
    is terminal, so one such observation stays valid) AND, at a poll at or after it, no
    LocalJobRunner thread is alive. A throwing or interrupted `isComplete` is UNKNOWN, never
    complete, and is polled again; a throwing `submit` or `kill` and an empty thread scan are
    never evidence. Completion still unknown at the deadline: `TerminationUnconfirmed`, quarantine,
    permit retained. A kill that throws can still end confirmed if a later poll returns true with
    no thread alive. Without an active job (a stop between jobs, a later step) the thread scan
    alone decides, but only when no submission is in doubt (below);
  - **Submission in doubt.** A job is "in doubt" from just before `submit` is attempted until an
    `isComplete` call returned true or its cleanup confirmed termination. While a job is in doubt,
    an error that escapes the cleanup itself (a fatal error such as LinkageError, which `guard`
    deliberately does not catch, or a defect) is never settled as "no active job" and never
    confirmed from a thread scan: the gate is quarantined and keeps its permit, and
    - a fatal error is rethrown unchanged, with the original failure and a
      `TerminationUnconfirmed` (its `evidence`: `terminationConfirmed = false`, `stopped` = the
      job, `cleanupErrors` = the fatal error) attached as suppressed exceptions; no recovery is
      claimed;
    - a non-fatal one becomes `TerminationUnconfirmed` (cause = the original, the escaping error
      suppressed);
  - keeps the original failure (`StopEvidence.originalFailure`, the cause), records its own
    exceptions (`cleanupErrors`, at most 10 plus a count) and adds them as suppressed;
  - clears a pending interrupt for the wait and restores it afterwards; an interrupt during the
    wait ends it, confirmed only if the evidence already holds;
  - on unconfirmed termination trips the quarantine and throws `TerminationUnconfirmed`.
  A run that launched jobs and returns normally also waits (bounded) for every LocalJobRunner
  thread to end, otherwise it quarantines.
- **Run gate.** `RunGate` = quarantine + non-reentrant permit (one per JVM; tests use their own).
  A run takes the permit and gives it back only if the quarantine is untripped, i.e. after
  confirmed termination of everything it started; after unconfirmed termination the permit is
  never released and every later run is refused.
- `RunControl.withJobWrapper` is a package-private TEST seam (inert unless set) wrapping each
  job's `JobHandle` (submit, isComplete, isSuccessful, counters, failureInfo, kill) for fault
  injection (`PipelineCleanupSuite`).
- `RunControl.beforeSubmit` is a test hook used to substitute a mapper that blocks until it is
  killed (`PipelineDeadlineSuite`). It is package-private (`withBeforeSubmit`, and the
  constructor, `copy` and synthesized `apply`); the public `RunControl(...)` always installs
  `NoHook`.
- **BoundedSuite** (module tests): each test body runs on a worker thread. Pipeline runs started
  through `PipelineFixtures.run` get a deadline of `testBound - cleanupWait - 15 s` (3 min 45 s)
  after the test start, and a 30 s termination wait. At `testBound - cleanupWait` (4 min) the
  token is cancelled and the worker is awaited for `cleanupWait` (60 s); the test returns only
  after the worker has ended. A worker that does not end fails the rest of the suite and
  quarantines the JVM.
- **UNVERIFIED:** listeners or DNS lookups by Hadoop. Tests run in the orchestrator's isolated
  offline namespace; no isolation claim is made here.

## Hand-specified sample expectations (Python, independent of this code)

- **DBLP SPARQL.** 15 works, 84 mentions, team sizes 2,2,4,4,5,5,6,6,6,6,7,7,7,8,9, 221 pairs,
  largest expansion 36.
- **OpenAlex and Crossref.** 15 works each, 84 authors each, and per DOI the same author count as
  DBLP. That gives 84 `rdp` blocks of 3 members, each with 2 eligible pairs.
- **OpenAlex institutions.** 39 with an ID and a name.
- **ORCID.** 10 persons; one non-DOI work value (D1).
- **Exact-identifier groups.**
  - 15 DOI groups, each CROSS_SOURCE with 3 members.
  - 15 OpenAlex `W` groups and 81 OpenAlex `A` groups, all UNIQUE.
  - 88 ORCID groups: 84 CROSS_SOURCE and 4 UNIQUE.
  - 199 groups in total: 99 CROSS_SOURCE and 100 UNIQUE.
  - 1 missing key (D1).
- **Signatures.** 262 researcher signatures (84 + 84 + 84 mentions and authors, plus 10 persons)
  and 45 work signatures.
