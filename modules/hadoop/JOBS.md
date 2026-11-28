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

### Several input files per role (Phase 6, HA8 item 5)

- Every role accepts one or more files: `sparql-works`, `sparql-authorships`, `dblp-xml`,
  `openalex-envelope`, `crossref-envelope`, `orcid-envelope`. The entity table stays one file per
  run (it serves every XML file). Limits are unchanged:

  | Role | Per-file limit | Counts toward the 16 MiB run total |
  |---|---|---|
  | `sparql-works`, `sparql-authorships`, `*-envelope` | `maxEnvelopeBytes` (1 MiB) | yes |
  | `dblp-xml` | none per file (records `maxRecordBytes`, prolog `maxPrologBytes`) | yes |
  | `entity-table` | `maxDtdBytes` | yes |

- All checks run in `LocalPipeline.checkInputs` BEFORE anything is written (a refusal leaves no
  run directory). Sizes, per-file limits and the total (`maxInputBytes`, summed over every file of
  every role) are checked from file metadata before any content is read; then the SHA-256 values
  (a size change in between is refused). Also refused: an empty role, a file named twice (in any
  role), a Hadoop path containing `,` or `;` (MultipleInputs separators). XML files must agree on
  declared encoding, DOCTYPE system ID and byte order mark; every prolog is verified; the run
  report's single `prolog` slot shows the first file in canonical order.
- **Determinism.** File lists are sets: the driver orders each role by input-root-relative path
  (code-point order), so the manifest, the report and the job input order do not depend on the
  order given. Shuffle keys carry the file path before the position (`DblpSparqlExtract`: works
  `key NUL 0 NUL path NUL index`, authorships `key NUL 1 NUL ordinal NUL path NUL index`;
  `SourceNormalize`: `id NUL sha256(line) NUL path NUL index`; XML already had
  `workId NUL sha NUL path NUL offset`), so equal copies reach a reducer in an order fixed by file
  name and position. For a single file the order is unchanged.
- **Repeats.** Records are grouped across all files of a role exactly as within one file:
  identical repeats are one record plus DUPLICATE, differing ones are all rejected
  (`DUPLICATE_SOURCE_RECORD`) plus CONFLICT.
- **Tests** (`MultiFileInputSuite`): the real samples split into 3 works / 2 authorships / 2 files
  per source equal the single-file run (all datasets as sorted multisets; reject/skip location
  fields stripped; counters except MAP_TASKS); a reversed file list gives byte-equal output files;
  a works file of exactly 1 MiB is read; 17 files of 1,000,000 bytes are refused on the total; 16
  files of exactly 1 MiB (16 MiB) are accepted and one more byte refused; a 1 MiB + 1 file is
  refused; cross-file identical / differing repeats; several XML files equal one; XML has no
  per-file envelope limit but 2 x 9 MiB is refused on the total; disagreeing XML prologs refused.

### Entry point `scholarchain.hadoop.RunIngestion` and run configuration

- `RunIngestion --config FILE --input-root DIR --out DIR --repo DIR [--allow-dirty-tree true|false]
  [--code-inventory-sha256 HEX64] [--ingest-run-id ID] [--derived-run-id ID]`. Exit codes:

  | Exit | Meaning | Written |
  |---|---|---|
  | 0 | success | both run directories |
  | 1 | pipeline failure, INCLUDING an input refusal by `LocalPipeline.checkInputs` (missing file, per-file limit such as `maxEnvelopeBytes`, the `maxInputBytes` total, a repeated file, disagreeing XML prologs) | nothing for an input refusal (it happens before any run directory exists); a failure after submission is cleaned up as described under "Run deadline and cancellation" |
  | 2 | usage or configuration error (arguments, `--input-root`, the run configuration, including a refused `include`) | nothing |
  | 3 | code-identity refusal | nothing |

  Input refusals are exit 1, not 2: they are detected by the pipeline from the input files, after
  the configuration was accepted (`RunIngestionSuite`, "an input-limit refusal exits 1").
- **Run configuration** (`hadoop-run-config-v1`, `pipeline.RunConfig`): ONE HOCON file with the
  core block (`scholarchain`), the limits (`scholarchainHadoop`) and the inputs
  (`scholarchainHadoopRun`: route, snapshot, snapshot year, per-role file lists RELATIVE to
  `--input-root`). Locations are command-line arguments, so the file describes the same logical run
  on any machine; its SHA-256 is recorded as `run.configSha256`. Unknown keys, absolute paths, `..`
  segments, empty lists and repeated files are errors. Example: `conf/kdd2023-sample.run.conf`
  (the committed KDD 2023 sample, `--input-root <repository>/datasets`).
- **Placeholder values in the run configuration** (Phase 6 repair-01, review finding m5). The
  `scholarchain` block exists only because core `ConfigLoader` requires every key. hadoop reads
  only `scholarchain.ingestion` and `scholarchain.blocking`; the storage, Neptune, S3 Vectors,
  graph, retrieval, model and operations values are placeholders hadoop never uses. The same holds
  for `scholarchain.entityResolution` (`policyVersion`, `acceptThreshold`, `rejectThreshold`,
  `llmBandMin`, `llmBandMax`): they satisfy the core contract only, they are NOT match thresholds,
  and entity resolution never reads a hadoop run configuration (it loads its own per-kind
  configuration files). `conf/kdd2023-sample.run.conf` itself is kept byte-identical to its M17R
  version (SHA-256 `2e205f325ebbcb4a9ae2a359e82e01b2de37eefdc6fb2ff880387944c85917b0`), so this
  explanation lives here rather than in the file's header comment.
- **The hash covers the whole effective configuration** (`pipeline.RunConfigSource`, Phase 6
  repair-01, review finding M2). The file is read ONCE. `run.configSha256` is the SHA-256 of those
  bytes, and the core configuration (core `ConfigLoader.load`, given the decoded text) and the
  `scholarchainHadoop` / `scholarchainHadoopRun` blocks are all parsed from the same bytes; the
  file is never opened again. HOCON `include` directives are REFUSED in every form (`include "x"`,
  `file(...)`, `url(...)`, `classpath(...)`, inside `required(...)`, at top level or nested; a
  missing target too) with the error "include directives are not allowed in a run configuration"
  (exit 2, nothing written). The includer implements Typesafe Config's File, URL and Classpath
  interfaces, because a plain includer is bypassed for those forms. Bytes that are not valid UTF-8
  are refused ("not valid UTF-8"), so no lossy decoding sits between hash and parse. Substitutions
  resolve without system properties or environment (`ConfigResolveOptions.noSystem`). The result:
  no file next to the configuration can change the effective configuration under the same
  recorded hash. Tests (`RunIngestionSuite`): every include form refused, also through
  `RunIngestion.run` (exit 2, nothing written); an edited sibling (`sibling.conf`,
  `application.conf`, `reference.conf`) neither changes a configuration without an include nor
  makes one with an include load; `RunConfig.fromBytes` of bytes A gives A's settings and hash
  while the file on disk holds B, `load` equals `fromBytes` of what it read, and non-UTF-8 bytes
  are refused.
- **Code provenance** (`pipeline.CodeProvenance`, `pipeline.ArtifactVerifier`; human
  authorization HA9 item 1, review round 7). `--repo` is a claim, not proof. Two separate facts
  are established and recorded:
  - **Repository state** (`ProcessGitProbe`, read-only, inherited `GIT_*` removed, 30 s timeout
    and 16 MiB output bound per call): `rev-parse --show-toplevel` must equal `--repo`;
    `rev-parse --verify HEAD`; `git --no-optional-locks -c core.fsmonitor=false
    -c core.untrackedCache=false status --porcelain=v1 -z --untracked-files=all`; and
    `git --no-optional-locks -c core.fsmonitor=false ls-files -v -z`. Every index entry whose tag
    is not `H` counts as a hidden flag: lowercase = assume-unchanged, `S`/`s` = skip-worktree, and
    any other tag (conservative). Status does not show these entries. The flags are only read; no
    command runs update-index or writes the index of the probed repository. The tree is `clean`
    only with 0 status entries AND 0 hidden flags.
  - **Replacement objects:** every probe and verifier git call carries the global option
    `--no-replace-objects` (`GitCommand`), so `refs/replace` can never make rev-parse report commit
    X while status or ls-tree read a substituted object. The option is explicit because removing
    `GIT_*` also removes any inherited `GIT_NO_REPLACE_OBJECTS`. The test checks the arguments of
    every call through a logging fake git; `git replace` is never run.
  - **Artifact verification** (`BuildRecordVerifier`):
    1. The code sources of core's `RunId` object (`RunId.getClass`; RunId is an opaque type) and
       of `RunIngestion` must be directories. A jar or assembly is `unavailable`.
    2. The build record `META-INF/scholarchain/build-provenance-hadoop.json` is read from the
       executing hadoop class directory, never from a caller-supplied path. Its schema, inputRoots,
       buildPatterns (3 exact files plus 4 non-recursive globs) and markers must equal the contract.
    3. Every regular file under both class directories is hashed (the record is excluded). The set
       and every SHA-256 must equal the record's `classRoots`. A symbolic link or non-regular file
       fails. Every recorded `.class` must also resolve through the entry point's class loader to
       that directory, so an earlier class-path entry cannot shadow it.
    4. `managedInputs` must be empty.
    5. `git -C REPO ls-tree -r -z --full-tree <probed HEAD>` (read-only). Every record input must be
       a regular blob at HEAD with the same blob id. Every HEAD path under `inputRoots` or matching
       `buildPatterns` must be a record input.

    The result is `verified`, `failed` (checked and different) or `unavailable` (could not be
    checked), with all reasons.
  - **Decision.** `code.provenance=verified-clean` only when the artifact is verified AND the
    tree is clean. Anything else is REFUSED (exit 3, nothing written) unless
    `--allow-dirty-tree true` AND `--code-inventory-sha256` are given. The run is then recorded
    `code.provenance=unverified` with the truthful states and reasons and the inventory digest
    labelled caller-supplied. Its `code.revisionMeaning` states that codeRevision does NOT identify
    the executed code. `CodeProvenance.problems` enforces:
    - `clean` iff 0 status entries and 0 hidden flags;
    - `verified` iff no reasons, and then both digests present;
    - `verified-clean` iff verified and clean;
    - `unverified` needs an inventory digest.
- **Manifest parameters:**
  - `code.gitHead` (= `codeRevision`);
  - `code.treeState` = `code.repositoryState` (repository cleanliness ONLY);
  - `code.statusEntries`, `code.statusSha256`;
  - `code.hiddenFlagEntries`, `code.hiddenFlagsSha256`;
  - `code.artifactVerification`, `code.artifactReasons`;
  - `code.artifactClassesSha256`, computed at run time from the executing directories, and its
    method `code.artifactClassesMethod`;
  - `code.buildRecordSha256`;
  - `code.provenance`;
  - `code.inventorySha256`, `code.inventoryAttestation`;
  - `code.revisionMeaning`.

  The summary JSON line carries the same fields (`provenance`, `treeState`, `repositoryState`,
  `statusEntries`, `hiddenFlagEntries`, `artifactVerification`, `artifactReasons`,
  `artifactClassesSha256`, `buildRecordSha256`, `codeInventorySha256`, `codeInventoryAttestation`,
  `revisionMeaning`).
- **Limits** (not prevented; documented):
  - A deliberately forged record together with matching class files is accepted. The record is
    written by the build and is not signed.
  - Classes are hashed before the run starts. A class file modified after verification (during
    the run), or a class loaded lazily after such a change, is not detected.
  - Third-party dependency jars (Hadoop, uPickle, Typesafe Config, Scala library) are not hashed.
    They are pinned only by the dependency ledger and the build's resolution.
  - Jar or assembly code sources are `unavailable`, so such runs can only be `unverified`.
  - A stray extra file left in a class directory when the build wrote the record is recorded as
    found. The record states what was there, not that it derives from the inputs.
  - The meta-meta build (`project/project/project/**`), deeper `project/**` files, sbt launcher and
    plugin binaries, and the JDK are not covered.
  - Files under the input roots that sbt does not treat as inputs (for example a non-`.scala` file
    in a scala directory) fail verification when tracked. This is conservative.
  - Comparison is by content, so a HEAD whose objects equal the record verifies whatever its
    history, including a revert or another repository with identical files.
  - A git repository using SHA-256 object ids never matches the SHA-1 blob ids of the record, so it
    fails (conservative).
  - Ignored untracked files are not listed by status. Any that the build compiled are record inputs
    absent at HEAD, so verification fails.
  - User-global sbt configuration can change bytecode without changing a recorded input:
    `~/.sbt/1.0/*.sbt`, global plugins (`~/.sbt/1.0/plugins`), `.sbtopts` / `.jvmopts` and
    `-Dsbt.global.base`. None of these is a record input. Two things are not visible to the session
    check either: settings appended without the session (`appendWithoutSession`) by a user-global
    plugin or a custom command, and global-object mutation through `eval`. This build defines no
    such command.
  - JVM-level injection is not detected: `-javaagent`, `JAVA_TOOL_OPTIONS` (or similar) can change
    the loaded bytes after the class files were hashed.
  - Classes not in the record that are loaded reflectively from other class-path entries are not
    detected, for example through ServiceLoader or class names in Hadoop `*-site.xml`
    configuration. The shadow check covers only the recorded `.class` names.
  - `git status` may execute clean/process filter commands configured by the probed repository
    (`filter.<driver>.clean` / `.process` with `.gitattributes`). git has no single safe option
    that disables every filter driver, so this is documented rather than prevented. The file-system
    monitor hook is disabled (`-c core.fsmonitor=false`). Only probe repositories you trust.
  - **Build-record writer checks** (build-engineer, project/ScholarchainBuild.scala; the record
    format is unchanged). The record task FAILS, so products, run, runMain, test, check and
    assembly fail too, when:
    1. the session has settings added by `set`, `++` or any other session append (session append
       or rawAppend not empty). `reload` or `session clear-all` first;
    2. the running sbt version differs from `sbt.version` in project/build.properties, or none is
       declared. A changed sbt.version needs an sbt RESTART; `reload` does not change the running
       version;
    3. the dependency ledger on disk differs from the one validated at load (stale ledger);
    4. a build-definition file changed on disk since sbt loaded the build. The record lists the
       load-time digests, and the files are hashed again at write time;
    5. a source or resource input changed during compilation. The input digests are taken BEFORE
       zinc's input stamps and compilation, then re-hashed at write time from the lists compilation
       used.

    `hadoop/scholarchainBuildProvenanceSelfTest` (hidden) checks the failure messages against
    synthetic stale values. A consequence: running fmt or editing a build file inside a live sbt
    session makes runs fail until `reload` (intended).
  - **Load capture.** The load-time digests are kept per LoadedBuild object (observed on sbt
    1.13.0: one LoadedBuild per load, kept across `set`, new on `reload`).
    - If a future sbt kept one LoadedBuild across `reload`, the capture would not refresh. The
      write-time re-hash would then differ from the stale digests after any build-file edit, so the
      record fails closed.
    - If a future sbt created a new LoadedBuild on `set`, the capture would re-hash the files on
      disk at that point. That could adopt an edited definition sbt never compiled, but any `set`
      already fails check 1 before a record is written.
    - So the capture is not "fail closed in every case". On sbt 1.13.0 the second case is covered
      by the session check (check 1) together with the pinned sbt version (check 2). A change of
      sbt version requires this behaviour to be re-verified.
  - **Build-record residuals** (build-engineer; not prevented):
    - build-definition files are hashed when the build is loaded, slightly after sbt compiled
      them. An edit in that narrow compile-to-load-capture gap is not detected;
    - an edit-and-revert race (a file changed and restored between the pre-compilation hashing and
      the compiler's read, or between the load capture and the build compilation) is not detected;
    - the LoadedBuild identity behaviour has been observed on sbt 1.13.0 only;
    - the pre-compilation lists (`unmanagedSources / allInputFiles`,
      `unmanagedResources / allInputFiles`) must match the lists compilation used
      (`unmanagedSources` / `unmanagedResources`). A difference fails the record (fail closed);
      it does not let an unhashed file through.
- Tests:
  - `RunIngestionSuite`: argument parsing; the decision table; porcelain parsing; the process probe
    against a fake `git` script (clean, dirty, bad HEAD, failing status, wrong top, missing
    executable); the real git on a non-top directory; loading the committed example and
    configuration errors; exit codes 2/3 with nothing written; one end-to-end run on generated
    multi-file inputs with a fake dirty probe and a verifier stub, checking both manifests.
  - `ArtifactProvenanceSuite` (real git in temporary repositories created OUTSIDE the build root,
    below `$TMPDIR` or `/tmp`, so graphCheck's module-local build-code rule never sees their
    build.sbt / project files; each is deleted when its test finishes). No test reads the git
    metadata of the source tree under test, so the suite also runs on a source export without
    `.git`. It requires a runnable `git` executable, as the production probe does, and fails
    (never skips) without one:
    - the CRITICAL REGRESSION foreign-repository attribution test;
    - the supported verified-clean end-to-end run;
    - stale compiled code (changed, extra and missing class files);
    - a stale build inside the same repository (changed input commit, revert, unrecorded input-root
      and build-pattern files, deleted input);
    - hidden assume-unchanged/skip-worktree changes;
    - the `ls-files` parser, and the probe's and verifier's command options (fake git logging every
      call: `--no-replace-objects` on all five, status without fsmonitor or untracked cache);
    - the explicitly authorized dirty end-to-end run;
    - verifier failure modes (jar code source, missing / malformed / narrower record, managed
      inputs, unreadable objects, symbolic link, injected record location);
    - the invariants;
    - real-build self-consistency: the executing classes equal the record. The record's inputs,
      copied from the source tree into a directory outside the build root with no git metadata
      (a source export), are refused by `RunIngestion.prepare` with exit 3 ("code identity"),
      even with `--allow-dirty-tree true`, and nothing is written. Once that copy is committed
      as a fresh repository, the real probe and the real verifier (shadow check included) report
      a clean tree and a verified artifact, and `prepare` records `code.provenance=verified-clean`
      with that HEAD as codeRevision.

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
