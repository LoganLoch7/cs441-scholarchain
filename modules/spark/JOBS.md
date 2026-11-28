# sparkAnalytics: Phase 6 jobs (spark-engineer)

History labels: `c2` ... `c16` name the successive Phase 6 development revisions of this module
(c2 under human authorization HA5; c3 and c4; c5 under HA8: the AQE-off end-to-end guard and the
second AQE-off fix, the ListingBudget scope, and the `--er-link-run` consumers of section 1c; later
revisions as noted per section). Short identifiers such as `log s70`, `c09`, `e122` or `f02` name
local test or integration-sample runs of that development, for the Phase 6 evidence records
(`docs/agent-runs/phase-06`, human-owned, to be recorded at the human gate). EMR evidence:
J2: EMR Serverless at M17R 59df25f0, 1 window, REAL_SAMPLE; historical evidence only; does not
cover repair-01 code. (c17 added the opt-in `--deployment emr-serverless` mode, D8 amendment A1;
section "Deployment: local (default) and EMR Serverless".) Whether a further bounded EMR run is
needed for the repair-01 behaviour is a separate human decision; no cloud work is part of
repair-01. The module depends on `core` only. It reads Hadoop
and entity-resolution outputs as data, through core codecs; it never imports or copies hadoop or
entity-resolution code or private schemas. The c2 contracts are core `SPEC-P6-SCALE-V2`
(logical-content-v2, graph-integrity-violation-v2, export-manifest-v2, file-checksum-v1,
file-set-sha256-v1, graph-edge-v2, graph-edge-evidence-v1); every v1 contract stays frozen in core
to read i01-i08.

Data scope (D4): the real pinned sample is for integration only. Nontrivial behaviour is tested on
SYNTHETIC fixtures (`modules/spark/src/test/**`). No claim of temporal change, bridging or
community structure is made from the real sample. Communities are never assumed to equal
components.

## Repair-01 (Phase 6 corrective implementation; human-authorized scope, NOT phase acceptance)

Repair-01 closes work-order gaps of jobs 4, 9, 10 and 11 and review minors 5-8 on top of M17R
59df25f0. Core contracts (domain-engineer): component-window-summary-v1,
researcher-structure-change-v1, window-partition-comparison-v1, consumer-handoff-manifest-v1.
Minor 9 (`Reconciliation` joins mentions by mentionId only, without workId) is DEFERRED and
disclosed, not fixed here.

**Output change ledger (what must stay logically identical vs what changes deliberately).**

- Must stay logically identical (same rows, same logical-content-v2 digest on identical inputs and
  parameters): the 32 tables of a run without `--er-link-run` other than `stage_count` and
  `semantic_summary` (window_definition, graph_coverage, capped_work, mention_resolution,
  mention_decision_link, researcher_node, work_node, author_mention_node, authored_edge,
  researcher_collaboration_metrics, maximum_team_work, coauthored_with, coauthor_edge_support,
  pair_reconciliation, integrity_violation, component_membership, component_summary,
  community_membership, community, cross_community_edge, bridge_measure, k_core, path_evidence,
  path_statistics, temporal_delta, venue, institution, affiliated_with, affiliated_with_evidence,
  topic, has_topic, has_topic_evidence), plus authorship_affiliation with `--er-link-run`; the
  run-manifest PARAMETERS and the configHash (no parameter was added or changed; `Export.Layout`
  and the conventions are unchanged). integrity_violation stays identical on inputs with no
  dangling analytics reference (the new invariants find nothing there).
- Deliberately changed: `stage_count` (a superset: new counters under spark.components,
  spark.paths, spark.temporal-structure and spark.summaries, and spark.export `rows*` counters of
  the three new tables; every earlier counter keeps its value except spark.export
  `rowsSemanticSummary`, which counts the added summary rows);
  `semantic_summary` (the researcher-profile-v1 and work-summary-v1 rows unchanged, a subset, plus
  new community-profile-v1 and path-explanation-v1 rows); three new tables
  (`component_window_summary`, `researcher_structure_change`, `window_partition_comparison`); the
  export table list (37 tables, 38 with `--er-link-run`; the 34 earlier tables keep their order and
  come first); the run manifest's `outputSchemaVersions` (the three structure versions and
  consumer-handoff-manifest-v1 added); `run-summary.json` (spark-run-summary-v3); new files
  `_manifest/path-pairs.txt` and `consumer-handoff/{neptune,dynamodb,s3-vectors,s3-analytics}.json`.
  Inputs with a self pair or a malformed ResearcherId in `--path-pairs` now exit 3 (input defect)
  instead of silently skipping the pair.
- "35 tables unchanged" therefore does NOT describe the combined repair; it applied only to an
  isolated descriptor addition.

## Conventions shared by every job

- **DataFrames only.** Every row is a `Row` with an explicit `StructType` built from the core
  `ColumnSchema` (`SparkSchemas.struct`). There are no Scala encoders, no RDD closures over driver
  state, and no GraphX or GraphFrames. Executor-side code is a named `MapPartitionsFunction` class
  or a Java UDF interface. It captures only strings and numbers, and calls core code (codecs, ID
  formulas, `classify`, digests).
- **Validation.** Every output row is decoded with its core `RecordCodec` (`Wire.decode`, with all
  REJECT rules), re-encoded and reduced to `LogicalContentDigest.runIndependentLine`
  (`output/Validation.scala`; the canonical row encoding is the same for v1 and v2).
  - Rejected rows are counted per table. They become one `export.rows-rejected`
    (`METRIC_INVARIANT_VIOLATED`, scope = the table) violation per table, and the gate fails.
  - The logical-content digest is **logical-content-v2** (core `LogicalContentDigestV2`, SPEC
    section 1), computed distributedly with no single-task stage (`digest/DistributedDigest.scala`):
    1. executors map each accepted row to its line hash `h = digest("logical-content-v2-line", L)`;
    2. `groupBy(h).count()` gives exact multiplicities (map-side partial aggregation collapses a
       heavily duplicated row, so a bucket's work is bounded by its DISTINCT hashes);
    3. bucket = first three hex digits of `h` (B = 4096, from content, never sampled);
       `repartition(P, bucket)` with P = `spark.sql.shuffle.partitions` capped at 4096, then
       `sortWithinPartitions(bucket, h)`;
    4. each bucket is streamed through the core `BucketBuilder` (one small row per bucket);
    5. the driver collects at most 4096 bucket rows (about 0.4 MiB) and runs the core `combine`,
       which REJECTS a bucket reported twice (a bucket split across tasks), so a split bucket fails
       the run; the combined element count must equal the accepted rows.
  - The v1 single-partition digest is no longer computed by new runs (v1 stays in core, frozen,
    for i01-i08). v1 and v2 outputs are compared by logical rows, never by digests (core
    `LogicalContentDigests.compare` refuses v1 vs v2).
  - What it proves: equal v2 digests imply equal multisets of run-independent lines (barring a
    SHA-256 collision), independent of order, partitioning and file layout, duplicate-sensitive.
    It does NOT prove correctness, completeness, single-row membership or anything about Parquet
    bytes.
- **Driver memory.** The driver receives only counters, per-window summaries (one row per window),
  at most 4096 digest bucket rows per table, one summary row per (table, partition) of the file
  checksums, one row per input file, at most 4096 checksum side-file rows, and the paths of
  configured path pairs (at most pairs x windows rows, each with at most maxDepth+1 IDs). Graph
  tables are never collected or iterated on the driver. File evidence is never one driver list.
  The tests run every suite with `spark.driver.maxResultSize=1m`. `DeterminismAndGuardSuite` runs
  the graph jobs over a generated graph of more than 40 MB and shows that collecting that graph
  fails.
- **Bounded status store.** Spark keeps its application status store even with the UI disabled.
  The SQL listener holds up to 1000 executions by default, each with its physical-plan
  description.
  - A session that `RunCollaborationAnalysis` creates gets `StatusRetention.Defaults`:
    `spark.sql.ui.retainedExecutions=50`, `spark.ui.retainedJobs=100`,
    `spark.ui.retainedStages=100`, `spark.ui.retainedTasks=5000`, `spark.ui.retainedDeadExecutors=10`.
  - Each key is applied unless configured as a system property. These are static settings, and
    they affect diagnostics only.
  - Evidence (GC logs, log s41): with the default cap the store held 1000 executions and about
    400 MB of plan text, and post-full-GC live heap stayed at 840-940 MB of 1536 MB. One full test
    JVM ran out of memory nondeterministically (f02).
  - The module test session uses the same bounds, and this module's suites clear their cached
    frames when they end.
  - **Bounded plan strings.** `RunCollaborationAnalysis` also sets the runtime SQL key
    `spark.sql.maxPlanStringLength=262144` (`StatusRetention.boundPlanStrings`, unless configured
    as a system property); the module test session sets the same value per suite. The formatted
    plan description that Spark builds at every execution start and adaptive re-plan prints the
    cached plan of every InMemoryRelation in full at each occurrence, so plans over persisted
    frames built from persisted frames grow combinatorially. Evidence (c2, log s70, heap dump):
    one live description of 107 MB (28,855 InMemoryRelation occurrences, the `Validation.check`
    count over an output table) and a 238 MB list of string pieces for the next one; the
    repo-wide `check` died with an OutOfMemoryError (c06). Unbounded, a 10-level nested-cache
    probe alone exhausted the 1536 MiB test JVM (s70c). Longer descriptions end with
    "... N more characters"; results and execution are unchanged. Plan size itself (driver CPU
    for planning and the status store's plan graph) is not reduced by this bound.
- **No implicit broadcast.** A broadcast join collects its build side on the driver.
  `RunCollaborationAnalysis` therefore sets `spark.sql.autoBroadcastJoinThreshold=-1` (which is
  also the AQE runtime threshold only while `spark.sql.adaptive.autoBroadcastJoinThreshold` is
  unset: Spark falls back to the non-adaptive key then, and `configureSession` never sets or
  clears the adaptive key, so an explicitly configured adaptive threshold still governs AQE
  runtime broadcasts) on the session it runs on unless the key is a JVM system property
  (`-Dspark.sql.autoBroadcastJoinThreshold=...`). A value set only on the session, for example
  by an embedding caller's `spark.conf.set`, is overridden with `-1`. The test session does the
  same.
  - Only explicit `broadcast()` hints on tiny frames remain: configured windows, windowKey ->
    completeness, and per-window status.
  - Found by the driver guard: an automatic broadcast of a 40 000-ID frame exceeded
    `maxResultSize=1m`.
- **Adaptive execution (AQE) and broadcast: the settings actually used (review round 6, finding
  1; HA8).**
  - Production (`RunCollaborationAnalysis`): the entry point does NOT set
    `spark.sql.adaptive.enabled`. AQE is therefore Spark's default (ON in Spark 4.1) unless the
    key is configured (spark-defaults, `--conf`, a system property or an embedding session).
    Implicit broadcast is disabled (`autoBroadcastJoinThreshold=-1`, unless the key is a system
    property); at AQE runtime only while `spark.sql.adaptive.autoBroadcastJoinThreshold` is
    unset, because Spark then falls back to the non-adaptive key and the entry point never sets
    or clears the adaptive key. No run recorded for the local integration-sample measurements set
    `spark.sql.adaptive.enabled`; those runs set only
    `spark.sql.adaptive.coalescePartitions.enabled=false` and `spark.sql.shuffle.partitions=16`,
    so they had AQE on with partition coalescing off, and broadcast disabled. (The run commands
    are not part of this module; they are for the Phase 6 evidence records, to be recorded at the
    human gate.)
  - Module tests: the shared session (`TestSpark`) leaves AQE at the default (ON) and sets
    `autoBroadcastJoinThreshold=-1` (session and per suite). `CutOrderingSuite` and
    `AqeOffEndToEndSuite` switch AQE OFF explicitly (restored afterwards); the independent
    `HA7Suite` (tests/**) also disables AQE.
  - Pre-existing defect and fix: with AQE OFF and sort-merge joins, a frame cut by `Common.cut`
    (reliable checkpoint, then persisted) whose plan came from `SparkSchemas.conform` failed on
    reuse with `NoSuchElementException: key not found: edgeId#N` in
    `InMemoryRelation.withOutput` (c4 local integration-sample attempt c09). `conform` aliased
    same-type pass-through columns; the optimizer drops such a root alias, so the checkpoint's
    `LogicalRDD` recorded an output ordering over an attribute outside its output. The defect
    predates HA7: `conform` and `Common.cut` were byte-identical in every earlier Phase 6
    revision, and it was hidden only because AQE is on
    by default (the AQE-on executed plan reports no ordering). Fix (c4): a column already of the
    target type is selected without an alias (`SparkSchemas.scala`, `conform`); values, column
    names and types are unchanged, only plan attribute IDs differ.
  - **The c4 fix was incomplete (found in c5 by the new end-to-end guard, log
    `s110-c5-new1`):** with AQE off, the real entry point still failed in `Collaboration.run`
    (`run failed: java.util.NoSuchElementException: key not found: workId#364471`, at
    `Common.cut` of `support`, reusing the cached `pairs`). `pairs` is a self-join whose select
    renames `col("x.workId").as("workId")`; the optimizer removes that redundant alias, so the
    same stale-layout state arises without `conform`. Fix (c5, general and narrow):
    `Common.cut` passes every checkpoint through `Common.withoutStaleLayout`, which inspects the
    checkpoint's `LogicalRDD` and, ONLY when its output partitioning or ordering references an
    attribute outside its output, re-wraps the same checkpointed rows with the same schema and no
    layout (`createDataFrame(rdd, schema)`). Otherwise the checkpoint is used unchanged; with AQE
    on (no layout reported) it is never triggered, so AQE-on plans and results are as before.
    Values, names, types and the lineage cut are unchanged. Tested: `CutOrderingSuite` (the
    `pairs` pattern, AQE off repaired and AQE on untouched, equal counts) and
    `AqeOffEndToEndSuite`.
  - Guards: `CutOrderingSuite` (a conformed sort-merge join and `Enrichment.edgesV2`, AQE off, 1
    and 7 partitions) and, since c5, `AqeOffEndToEndSuite`: the real entry point runs the whole
    pipeline and export (every cut frame reused, `Enrichment.edgesV2`, validation, writer, the
    read-back cross-check) with `spark.sql.adaptive.enabled=false` and
    `autoBroadcastJoinThreshold=-1` set explicitly, and the logical content of every table (rows,
    logical-content-v2 digest) must equal the same run with AQE on; also with `--er-link-run` (35
    tables).
- **Lineage cuts.** Every DataFrame reused by a later job goes through `Common.cut`: an eager
  reliable checkpoint into the checkpoint directory, then persisted MEMORY_AND_DISK.
  - Reason: each reuse copies the whole analyzed lineage into the consuming plan, and caching only
    substitutes data after analysis.
  - Observed: without the cuts, the module tests ran out of a 1.5 GB heap while planning the
    metrics table of a 7-work fixture. With the cuts, the same stage needs about 0.5 GB.
  - Iterative jobs persist each iteration and reliably checkpoint every `checkpointInterval`
    iterations.
- **Run-scoped release.** Every persist goes through `Common.keep` and is tracked by `RunScope`.
  `RunCollaborationAnalysis` runs inside `RunScope.run`, so everything a run persisted is
  unpersisted at its end, whether it succeeds or fails. Reliable checkpoints go to
  `<checkpoint-dir>/spark-analysis-<runId>`; that directory must not exist beforehand, and it is
  deleted at the end of the run. A previously set checkpoint directory is restored. Repeated runs
  in one session or JVM therefore do not accumulate cached blocks, cached plans or checkpoint
  files.
- **Window-count scaling.** Every job keys all windows in one plan, and the driver receives per-window
  rows only. `Temporal.deltas` is also one plan; its output is 6 x sum over window pairs of
  |researchers(earlier) U researchers(later)| rows, quadratic in the number of windows with
  distinct start years.
- **Checkpoint directory.** It is required: `--checkpoint-dir`, else the system property
  `scholarchain.spark.checkpointDir` that the build sets for forked runs.
- **Provenance.** Every row carries a core `Provenance`:
  - `SCHOLARCHAIN` rows: `inputRunIds` = the Phase 4 ingest and derive runs plus the ER researcher
    and work runs; step `spark.<job>`; stepVersion `spark-analytics-v1`; policyVersion
    `spark-graph-v1`; and a RUN-INDEPENDENT `supportRef` pointer.
  - Source-derived rows (work nodes, unresolved mention nodes, institutions) name their source
    record and snapshot instead.
  - No row embeds its run ID anywhere except `provenance.runId`. The core digest rejects any row
    that does.
- **Pointer formulas** (`supportRef`). Each pointer names the rows that support the record:

  | Pointer | Points to |
  |---|---|
  | `coauthor-edge-support:<edgeId>` | coauthor_edge_support rows of the edge (core formula) |
  | `maximum-team-work:<researcherId>\|<windowKey>` | maximum_team_work rows (core formula) |
  | `mention-decision-link:<mentionId>` | mention_decision_link rows of a mention |
  | `match-decision:<decisionId>` | the ER match decision |
  | `mention-resolution:researcher:<researcherId>` | mention_resolution rows of a researcher |
  | `mention-resolution:work:<workId>` | mention_resolution rows of a work |
  | `authored-mentions:<fromId>\|<workId>` | the mentions behind an AUTHORED edge |
  | `authored:<researcherId>\|<windowKey>` | AUTHORED edges of a researcher's works in a window |
  | `venue-works:<venueId>` | work_node rows with that venueId |
  | `orcid-employment:<researcherId>\|<institutionId>` | the ORCID person records of the edge (its rows in affiliated_with_evidence) |
  | `source-authorship:<sourceAuthorRef>\|<workLinkId>` | the source-work-v1 authorship and the work-link-v1 row behind an authorship_affiliation row (`--er-link-run`) |
  | `graph-edge-evidence:<edgeId>` (`evidenceRef`) | the graph-edge-evidence-v1 rows of a graph-edge-v2 edge |
  | `topic-works:<topicId>` | has_topic rows of a topic |
  | `topic-assignment:<workId>\|<topicId>` | the topic assignment of one work |
  | `component-members:<componentId>`, `component-summary:<componentId>` | component rows |
  | `community-members:<communityId>`, `community:<communityId>` | community rows |
  | `community-membership:<researcherId>\|<windowKey>` | a researcher's community row |
  | `coauthored-with:<edgeId>` | an edge |
  | `coauthored-with:<researcherId>\|<windowKey>` | a researcher's edges in a window |
  | `path-edges:<pathId>` | the edges listed in the path row |
  | `path-statistics-sources:<scopeId>` | the sampled or all sources of a statistics scope |
  | `collab-metrics:<researcherId>\|<windowKey>[\|<windowKey>]` | metric rows |
  | `work-node:<workId>` | a work node |
  | `capped-work:<windowKey>` | capped_work rows of a window |
  | `work-node-years:<windowKey>` | work_node rows of a window |
  | `pair-reconciliation:all-works` | the reconciliation row |

- **Shuffle partitions** follow `spark.sql.shuffle.partitions`. Logical contents do not depend on
  them: the test compares 1 and 7 partitions and two run IDs, digest by digest, and
  `ScaleV2Suite` compares the v2 digest with the core oracle for 1, 3 and 64 partitions.
- **Measurement (module-local).** `metrics.RunMetrics` registers a `RunMetricsListener` for the run
  and writes `<out>/_metrics/run-metrics.json` (schema `spark-run-metrics-v1`, NOT a core
  contract; no thresholds are implied or invented):
  - per stage attempt: tasks, stage duration, executorRunTime, JVM GC time, shuffle read and write
    bytes and records, memory and disk spill, peak execution memory (max), input and output bytes
    and records, task result size (max and sum), task duration (max and median);
  - driver collect sites (calls and rows), iterations per window (components, k-core,
    communities), file count and size distribution per table (and `_checksums`), facts
    (`graph.maxDegree`, `edges.maxEvidencePerEdge.<table>`, `digest.maxRowsPerBucket.<table>`),
    driver heap used/committed at the end and the maximum heap.
  - The listener bus is asynchronous: the recorder waits (bounded: 300 ms quiet, at most 10 s) for
    late events; events delivered later are not counted (`listenerFlush: bounded-quiet-wait`).
- **Integrity violations: graph-integrity-violation-v2** (core `IntegrityViolationV2`, SPEC
  section 3). Every producer emits its registered cause, with the window, scope and subject the
  registry requires:

  | Producer | Causes (code) | Scope / subject |
  |---|---|---|
  | Canonical | `canonical.conflicting-duplicate-work-line`, `canonical.dangling-member`, `canonical.mention-in-multiple-researchers`, `canonical.malformed-decision-reference` | malformed: scope `match_decision.sourceId` or `match_decision.targetId`, one row per (decision, field), subject = the decision |
  | Reconciliation | `reconciliation.only-in-candidates`, `reconciliation.only-in-canonical`, `reconciliation.unexplained-repeat`, `reconciliation.dangling-candidate` | subject = workId |
  | Invariants | `invariants.dangling-reference`; `invariants.edge-evidence-count`, `-representatives`, `-digest` (scope = edge table), `-scope` (scope = evidence table) | dangling: scope `<table>.<column>` of the REFERENCING column, subject = smallest dangling value (repair-01 minor 7: also component_membership.componentId, community_membership.communityId, cross_community_edge.communityA/B, bridge_measure.researcherId/communityId, k_core.researcherId, path_statistics.componentId, path_evidence.sourceResearcherId/targetResearcherId, researcher_structure_change.researcherId, and every element of the arrays path_evidence.researcherPath and path_evidence.edgePath) |
  | Components, k-core, paths | `components.unconverged`, `kcore.unconverged`, `paths.statistics-truncated` | window |
  | Communities | `communities.unconverged` | window |
  | Collaboration | `collaboration.expansion-cap` | window |
  | Temporal | `temporal.partition-work-count`, `temporal.publication-count-additivity` | window |
  | Export | `export.rows-rejected` | scope `<table>` |

  - Aggregation (`jobs.Integrity.aggregate`): after the union of all producers, rows with an
    identical complete key (code, cause, windowKey, scope, subjectId) are merged as core `merge`:
    counts summed exactly (overflow fails), smallest detail kept, provenance must be identical
    (else the run fails). Rows that differ in any key component are never merged.
  - A distributed uniqueness assertion (`Integrity.assertUniqueKeys`) on the written table: a key
    occurring twice is a run failure (exception), never a violation row.
  - `Integrity.checkReconciliation`: the per-cause totals of the four reconciliation causes (one
    row per cause to the driver) must satisfy core `reconciliationConsistency` with the
    pair-reconciliation-v1 record; otherwise the run fails.
  - The collision classes of v1 are resolved: a work with onlyIn triples and unexplained repeats
    has two rows; DANGLING_ENDPOINT rows of different columns, of Canonical and of Reconciliation
    no longer share a key (finding F-B); UNCONVERGED_OUTPUT of components, k-core and paths in one
    window are three keys.

## Jobs

| # | Object (file) | Inputs | Outputs (table, schema) |
|---|---|---|---|
| 0 | `io.Inputs` | Phase 4 ingest run: `work-v1` and `dblp-work-metadata-v1` from the run's ONE DBLP extraction route (`jobs/dblp-sparql-extract/` or `jobs/dblp-xml-extract/`, `io.DblpRoute`; see "DBLP extraction route" below), `coauthor-pair-candidate-v1`, `source-person-v1`, `institution-v1`. ER researcher run: `canonical-researcher-v1`, `match-decision-v1`. All four run manifests (`run-manifest-v1`). Only with `--er-link-run`: the ER projection's `work-link-v1`, `source-ref-membership-v1` and manifest, and the Phase 4 `source-work-v1` (`jobs/source-normalize/source-work`). | decoded frames (internal) |
| 1c | `jobs.Upstream` (+ `jobs.Canonical` decision links) | only with `--er-link-run`: work links, memberships, source works, institutions | authorship_affiliation (authorship-affiliation-v1); `decisionLink*` and `authorshipAffiliation*` stage counts |
| 1 | `jobs.Canonical` | decoded frames | researcher_node (researcher-node-v1), work_node (work-node-v1), author_mention_node (author-mention-node-v1), authored_edge (authored-edge-v1), mention_resolution (mention-resolution-v1), mention_decision_link (mention-decision-link-v1), venue (venue-v1) |
| 1b | `jobs.Enrichment` | institutions, persons, researchers, topic assignments (empty in real runs) | institution (institution-v1), affiliated_with (graph-edge-v2, AFFILIATED_WITH) + affiliated_with_evidence (graph-edge-evidence-v1), topic (topic-v1), has_topic (graph-edge-v2, HAS_TOPIC) + has_topic_evidence (graph-edge-evidence-v1) |
| 2-3 | `jobs.Collaboration` | canonical teams, work-researchers, researchers, windows | coauthored_with, coauthor_edge_support, capped_work, researcher_collaboration_metrics, maximum_team_work, graph_coverage, window_definition |
| 2b | `jobs.Reconciliation` | Hadoop pair candidates, resolution, teams, Spark pairs, Hadoop cap | pair_reconciliation, violations |
| 4 | `jobs.Components` (GraphJobs.scala) | window nodes, edges | component_membership, component_summary, component_window_summary (component-window-summary-v1; repair-01) |
| 5 | `jobs.Paths` | window nodes, adjacency, components | path_evidence, path_statistics |
| 6 | `jobs.Communities` | window nodes, edges | community_membership, community, cross_community_edge |
| 7 | `jobs.Bridges` (Communities.scala) | a community assignment (LPA, or INJECTED in tests), adjacency | bridge_measure |
| 8 | `jobs.KCore` (GraphJobs.scala) | window nodes, adjacency | k_core |
| 9 | `jobs.Temporal` | metrics, completeness, coverage | temporal_delta; additivity violations |
| 9s | `jobs.TemporalStructure` (repair-01) | component and community memberships, bridge_measure, k-core state, statuses | researcher_structure_change (researcher-structure-change-v1), window_partition_comparison (window-partition-comparison-v1) |
| 10 | `jobs.Summaries` | metrics, researchers, work nodes; community table and membership, edges, path_evidence (repair-01) | semantic_summary (semantic-summary-v1: researcher-profile-v1, work-summary-v1, community-profile-v1, path-explanation-v1) |
| 11 | `output.Export` (+ `output.Checksums`); `output.ConsumerHandoff` (repair-01) | every table; the read-back export manifest | Parquet, `_checksums` (file-checksum-v1), export-manifest-v2; `consumer-handoff/*.json` (consumer-handoff-manifest-v1, gate-passed runs only) |
| - | `RunCollaborationAnalysis` | arguments | run-manifest-v1, `_manifest/path-pairs.txt`, run-summary.json (spark-run-summary-v3), `_metrics/run-metrics.json`, exit code |
| - | `RunConsumerHandoff` (repair-01) | an existing export directory | `consumer-handoff/*.json` after re-verifying the checksum side files |

Plus integrity_violation (graph-integrity-violation-v2) and stage_count (stage-count-v1) from every
job. That makes 37 tables (34 before repair-01 plus the 3 structure tables); a run with
`--er-link-run` adds authorship_affiliation (38).

### 0. Inputs: DBLP extraction route (HA14)

The Hadoop SPARQL route and the Hadoop native-XML route write the same DBLP datasets with the same
schemas (work-v1, author-mention-v1, dblp-work-metadata-v1, reject, skipped), under different job
directories. Spark reads two of them: `work` (work-v1) and `dblp-work-metadata`
(dblp-work-metadata-v1).

- **One definition.** `io.DblpRoute` is the only place the route job names are defined:
  `Sparql` = `jobs/dblp-sparql-extract`, `Xml` = `jobs/dblp-xml-extract`. `DblpRoute.datasets`
  lists the kinds read from the route (`work`, `dblp-work-metadata`). `InputPaths.dataset` builds
  both paths from the resolved route only. Asking for them before the route is resolved fails with
  an `IllegalStateException`.
- **Decision (`DblpRoute.resolve`, called by `RunCollaborationAnalysis.resolveDblpRoute` on the
  ingest run's file system).** Exactly one of `<ingest>/jobs/dblp-sparql-extract` and
  `<ingest>/jobs/dblp-xml-extract` must exist (a file at either path counts as present). Every dataset
  of `DblpRoute.datasets` must then be a directory under the chosen route. Anything else is an
  input defect (exit 3):
  - both route paths present: `ingest run <dir> has more than one DBLP extraction route
    (jobs/dblp-sparql-extract, jobs/dblp-xml-extract); exactly one is required`. Neither route is
    preferred;
  - neither present: `ingest run <dir> has no supported DBLP extraction route
    (jobs/dblp-sparql-extract or jobs/dblp-xml-extract)`;
  - an incomplete chosen route: `ingest run <dir>: incomplete DBLP extraction route jobs/<job>:
    missing dataset directory <kind>[, <kind>]`. A missing dataset is never taken from the other
    route. A run with `jobs/dblp-xml-extract/work` and `jobs/dblp-sparql-extract/dblp-work-metadata`
    has both route paths, so it is rejected as "more than one".
- **When.** After the parent manifests, the lineage checks and the `--out` check, and before any
  input is listed, hashed or decoded. A rejected route therefore writes nothing (the output
  directory is not created).
- **Checks unchanged.** The chosen route's datasets go through the same listing (run-wide
  `ListingBudget`), executor read-back SHA-256, `file-set-sha256-v1` labelling, core decoding,
  manifest, parent-run and lineage checks as before. The route adds a check; it removes none.
- **What is recorded.** No new manifest field or parameter is added. The route appears naturally in
  the recorded input paths: the `DatasetInput.uri` of the `dataset=work` and
  `dataset=dblp-work-metadata` inputs (`<ingest>/jobs/<route job>/work`, `.../dblp-work-metadata`),
  and the absolute file paths in `_manifest/input-files.sha256`. The checksum values do not depend on
  the route, because they hash paths relative to each dataset directory. For SPARQL-route inputs
  every path, parameter, config hash, table and digest is exactly what it was before.
- **Tested (`DblpRouteSuite`).**
  - the pure decision: both routes accepted, plus both, neither, incomplete, mixed, a file at a
    route path, and a dataset path that is a file;
  - `InputPaths` for each route: the SPARQL paths are unchanged, and unresolved paths fail closed;
  - the actual reader (`Inputs.load`): identical decoded frames and decode stats from either route;
  - the entry point: both, neither, an incomplete XML route (metadata missing, or work missing) and
    a mixed route are each exit 3, with the reason on stderr and no output directory;
  - equivalence: identical records under either job name give identical run manifests apart from
    the route segment of the input URIs (same config hash, parameters and input checksums), the
    same input file hashes, the same rows and logical-content-v2 digest for all exported tables (34; 37 since repair-01), and the
    same run summary.

### 1. Canonical tables (D1, D2, D3)

- **Rules.**
  - Canonical work: one row per workId. Identical duplicate lines are removed and counted.
    Same-workId lines that differ are a `CONFLICTING_DUPLICATE_WORK_LINE` violation; the
    code-point-smallest line is kept and the gate fails.
  - Canonical researcher: identical duplicates are removed. Conflicting lines are an `InputDefect`
    (exit 3), because core has no violation code for them (ROUTE-TO 4).
  - Mention resolution follows core `MentionResolution.resolve`:
    - 0 owners: UNRESOLVED NOT_IN_ANY_CANONICAL_RESEARCHER;
    - 1 owner: RESOLVED, with the identity status and confidence copied unchanged (CONFLICT kept;
      no merge, no promotion);
    - 2 or more owners: UNRESOLVED AMBIGUOUS_MEMBERSHIP plus `MENTION_IN_MULTIPLE_RESEARCHERS`.
  - A researcher member that is absent from the canonical works is `DANGLING_ENDPOINT`.
  - Decision links (core `resolveCounterpart` and `roleFor`, human authorization HA1): each
    decision is viewed from every endpoint that is a RESOLVED mention. The other endpoint
    (`counterpartId`) is classified with this run's ACTUAL lookup, never by its prefix:
    - a DBLP mention listed by exactly one canonical researcher resolves to that researcher;
    - an issued ResearcherId (a canonical researcher of the ER run) resolves to itself;
    - any other well-formed reference is NotResolvableInCore;
    - a malformed reference is Invalid.

    Roles:
    - JOINED: ACCEPTED, and the counterpart resolves to the same researcher.
    - ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE: ACCEPTED, with a counterpart that is not
      resolvable from shared contracts, as decided by the lookup (for example an OpenAlex or
      Crossref source author, an `orcid-record:` source reference, a non-issued ResearcherId, an
      unresolved or ambiguous DBLP mention; an issued `orcid:` ResearcherId that the lookup
      resolves to the same researcher is JOINED instead). It records accepted evidence for traceability, NOT a
      verified join: it never counts in `matchDecisionCount`, never changes membership and never
      clears a conflict.
    - CONFLICTING: a CONFLICT decision naming the mention.

    Not linked, and counted:
    - ACCEPTED with a counterpart in another researcher (`decisionsNotLinkedAcceptedOtherResearcher`);
    - REJECTED or UNRESOLVED decisions (`decisionsNotLinkedRejectedOrUnresolved`);
    - Invalid counterparts (`decisionsNotLinkedInvalidCounterpart`).

    Every malformed reference (either endpoint, core form check) is a `MALFORMED_REFERENCE`
    integrity violation, so the gate fails (`decisionsWithMalformedReference` counts the
    decisions). graph-integrity-violation-v2: ONE ROW PER (decision, field), cause
    `canonical.malformed-decision-reference`:
    - subject = the matchDecisionId, never the malformed value;
    - scope = `match_decision.sourceId` or `match_decision.targetId`;
    - count = 1 (a decision with both fields malformed has two rows; the v1 count-2 row is gone,
      totals are unchanged).

    `DANGLING_ENDPOINT` stays reserved for well-formed references to missing records.
    `matchDecisionId` and `counterpartId` keep every
    link traceable to the pinned ER input. `matchDecisionCount` counts JOINED rows only (core
    `joinedCount`). ER's private `joinedBy` field is not read (limitation L3).
  - AUTHORED: one edge per (author node, work). The resolved edge is keyed by the researcher, with
    `primaryMentionId` = the smallest mention. An unresolved edge starts at the mention.
  - Venue: core `ReferenceEntityIds.dblpVenue` gives the ID. The name is the observed DBLP venue
    text (code-point minimum over the stream's works). A `conf/<x>` stream can include co-located
    events under one venue ID. A work's venueId is set only when the venue node exists.
- **Shuffles.** groupBy(workId) and groupBy(researcherId) for deduplication; mention/owner join;
  groupBy(mentionId); decision-endpoint join; groupBy(workId) for teams; groupBy(researcherId,
  workId).
- **Joins.** Sort-merge, with no broadcast assumption.
- **Cuts.** Canonical works, researchers, resolution, links, teams, work-researchers, venue.
- **Counters.** workLines, duplicateWorkLinesRemoved, conflictingWorkLines, canonicalWorks,
  researcherLines, duplicateResearcherLinesRemoved, canonicalResearchers, mentions,
  resolvedMentions, unresolvedMentions, ambiguousMentions, matchDecisionLinks,
  matchDecisionLinksJoined, matchDecisionLinksAcceptedCounterpartUnresolvedInCore,
  acceptedLinksCounterpartUnresolvedMention (core
  `MentionDecisionLink.AcceptedCounterpartUnresolvedMentionCounter`: the
  ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE links whose counterpart is a well-formed DBLP mention the
  lookup could not map; a count only, membership, roles, JOINED and `matchDecisionCount` are
  unchanged). The link total, the three per-role counts and this counter are ONE
  column-expression aggregate over the cached links (`Canonical.linkCounts`); the counter applies
  the field-level core predicate `isAcceptedCounterpartUnresolvedMention(linkRole,
  counterpartId)` to two columns (role mapped to the core enum by name), with no JSON round trip,
  matchDecisionLinksConflicting, decisionsNotLinkedAcceptedOtherResearcher,
  decisionsNotLinkedRejectedOrUnresolved, decisionsNotLinkedInvalidCounterpart,
  decisionsWithMalformedReference, venues, danglingResearcherMembers.

### 1b. Enrichment (D5)

- **Institution nodes.** Verified institution-v1 records with a normalized ROR are re-keyed to
  `institution:ror:<ror>` (core formula). The OpenAlex ID stays an external ID and the provenance
  source record. Records without ROR get no node.
  - Several records per ROR are ranked in a total order (OpenAlex ID, then the whole line) by a
    `row_number` window; the first is the representative. Of the others ONLY their OpenAlex
    external identifiers are extracted on the executors and collected per ROR (never whole JSON
    lines), then added to the representative's external IDs.
  - Counters: institutionRorsWithMultipleRecords, institutionRecordsMergedIntoRor.
  - A record that cannot be re-keyed is counted (`institutionRecordsUnusable`) and never silently
    dropped.
- **AFFILIATED_WITH.** An edge is built ONLY from an ORCID `source-person-v1` employment that has a
  normalized ROR, for a canonical researcher whose ORCID external IDs contain that ORCID, and only
  when the institution node exists.
  - Properties: `assertionBasis=ORCID_EMPLOYMENT_RECORD`, `temporalScope=NOT_PUBLICATION_TIME`,
    and a label stating "ORCID-asserted employment affiliation; not an affiliation at publication
    time".
  - Evidence: the `orcid-record:` references (see graph-edge-v2 below).
  - Coverage counters: institutionRecords, institutionRecordsWithRor and ...WithoutRor,
    institutionNodes, orcidPersonRecords, researchersWithOrcid, orcidRecordsMatchedToResearchers,
    orcidEmployments, orcidEmploymentsWithRor, orcidRorEmploymentsMatchedToResearcher,
    orcidRorEmploymentsWithoutInstitutionNode, affiliationEdges.
- **Topic and HAS_TOPIC.** The code path exists (topic ID by core `openAlexTopic`, support per
  topic, assignments to non-canonical works dropped and counted). It is exercised ONLY by SYNTHETIC
  fixtures. A real run passes an empty assignment frame. The tables are then empty with
  `emptyReason` "missing source ..." (topic: no pinned source carries topic evidence; see 1c (c)).
- **graph-edge-v2 edges** (`Enrichment.edgesV2`; SPEC section 5), for affiliated_with and
  has_topic:
  - `edgeId` = core `GraphEdgeIdV2.of(edgeType, fromId, toId, policyVersion, unwindowed)`: the
    explicit identity tuple, directed as given; evidence never enters the ID, so a growing evidence
    set keeps the ID.
  - `evidenceCount` = the FULL number of distinct evidence IDs (never truncated).
  - `representativeEvidenceIds` = exactly the min(K, n) code-point-smallest evidence IDs (a
    `row_number` window per edge), `representativeLimit` = K (`--edge-evidence-representative-limit`,
    default 8, 1..32, recorded as `spark.edgeEvidenceRepresentativeLimit`).
  - `evidenceSetDigest` = graph-edge-evidence-set-v1 (bucketed digest over the evidence element
    hashes): groupBy(edgeId, bucket) streamed per (edge, bucket), then a per-edge combine of at
    most 4096 bucket rows, so a hub edge is never one unbounded sorted list. A failed digest
    leaves the field null; core validation rejects the row and the gate fails.
  - `evidenceRef` = `graph-edge-evidence:<edgeId>`; EVERY evidence ID is a row of the side table
    (`affiliated_with_evidence`, `has_topic_evidence`, graph-edge-evidence-v1: edgeId, edgeType,
    windowKey, evidenceId, provenance), one row per distinct (edgeId, evidenceId).
  - Cross-table invariants (distributed, `Invariants.edgeEvidence`): evidence -> edge references
    (`invariants.dangling-reference`, scope `<evidence table>.edgeId`), count, scope/duplicates,
    representatives and digest (causes `invariants.edge-evidence-*`).

### 1c. Upstream links (`--er-link-run`; c5, HA8 items 3-4; core SPEC-P6-UPSTREAM-LINKS)

Spark reads ONLY core contracts (work-link-v1, source-ref-membership-v1, source-work-v1); the module
graph stays spark -> core. Without `--er-link-run` nothing below is listed, read, computed, written
or recorded: the run keeps its earlier inputs, tables (34; 37 since repair-01) and their logical content, manifest
parameters, declared schema versions, stage counts and export conventions (the decision-link
lookup gained a `lookupKind` column and the internal decision frame a `counterpartOutcome`
column; neither is exported) (tested:
`UpstreamLinksSuite` "outputs", `AqeOffEndToEndSuite` first test, the unchanged `EndToEndSuite`).

- **Input (`--er-link-run DIR`, absolute).** `DIR/work-link`, `DIR/source-ref-membership` and
  `DIR/_manifest/run-manifest.json` (the ER projection run directory), plus the
  Phase 4 `<ingest>/jobs/source-normalize/source-work`. Each dataset is listed, read back and
  SHA-256-hashed on the executors like every input (`input-files.sha256`, a
  `file-set-sha256-v1` `DatasetInput`, the run-wide `ListingBudget`), and every line is decoded
  with its core codec (a rejected line is exit 3). The projection manifest is a parent manifest
  (hashed, listed in `input-files.sha256`).
  - Lineage (exit 3 otherwise): the projection's `parentRunIds` are EXACTLY {ER researcher run, ER
    work run} of this invocation, and it declares `UpstreamSchemas.ErProjectionOutputSchemaVersions`.
  - Consistency (`Upstream.inputDefects`, exit 3 before anything is written): every work-link row
    names the ER work run, every membership row the ER researcher run; every work-link and
    membership row's `provenance.runId` is the runId of the projection manifest that contains it
    (review round 7, finding 1: a part file swapped in from another export run with the same ER
    parents, e.g. `er-export-c5-v2` rows inside `er-export-c5-v1`, is counted under
    `Upstream.ForeignWorkLinkRowsDefect` / `ForeignMembershipRowsDefect`); linkId unique; each source
    work in at most one link; each ref in at most one membership row (core
    `CounterpartLookup.membershipIndex` rule); every linked work is a Phase 4 work; every membership
    researcher is a canonical researcher with the same identity status and confidence; differing
    source-work-v1 lines for one source work.
  - Recorded: the projection run joins `parentRunIds` and therefore every row's
    `provenance.inputRunIds` (decision: rows of such a run are derived from it; consequently every
    table's logical-content-v2 digest differs from a run without it, also for tables whose values
    do not change; compare such runs by logical rows without `inputRunIds`), parameters
    `spark.erLinkRunId` and `spark.upstreamInputSchemaVersions`, and authorship-affiliation-v1 in
    `outputSchemaVersions`.
- **(a) Decision links.** The per-row lookup is core `CounterpartLookup.of(mentionOwner,
  membershipOwner, issued)` (`IdUdfs.decisionLinkOutcome`): mention owner = the RESOLVED mentions
  of this run; membership owner = the source-ref-membership-v1 rows (ACTUAL cluster membership; an
  ACCEPTED pair decision never establishes or overrides it); issued = the canonical researcher IDs.
  The lookup frame carries (ref, researcher, kind) rows; core `classify` decides which owner
  applies and the row must name exactly the counterpart. Without the projection the lookup has no
  membership rows and equals the earlier one row for row. Roles stay core `roleFor`. Reported (only
  with the projection): one StageCount per core `CounterpartOutcome` (`decisionLinkJoined`,
  `decisionLinkAcceptedCounterpartUnresolvedInCore`, `decisionLinkConflicting`,
  `decisionLinkNotJoinedDifferentResearcher`, `decisionLinkNotLinkedOtherDecision`,
  `decisionLinkInvalidCounterpart`; zeros included), one unit per distinct (decision,
  RESOLVED-mention endpoint), one aggregate (`Canonical.counterpartCounts`, core
  `CounterpartLookup.outcome`). `matchDecisionCount` counts JOINED only (unchanged rule).
  "174 links should join" is NOT a target: the number of JOINED links is whatever the run
  measures.
- **(b) authorship-affiliation-v1** (`Upstream.affiliations`, table `authorship_affiliation`):
  - every authorship (source work, position) of every source-work-v1 record gets exactly one
    `AffiliationOutcome`: SOURCE_WORK_NOT_LINKED (no work link), SOURCE_WORK_LINK_NOT_ACCEPTED
    (the link's cluster status is not ACCEPTED; never promoted), else core
    `AuthorshipAffiliation.targetsFor` (MATCHED_BY_IDENTIFIER, UNMATCHED_RAW_STRING_ONLY,
    NO_AFFILIATION_DATA, ONLY_INVALID_RAW_STRINGS);
  - rows are built by core `AuthorshipAffiliation.build` and validated, ONLY through links whose
    cluster status is ACCEPTED: one per identifier target (`institution:ror:<ROR>`, or
    `institution:openalex:<I>` when the source's institution-v1 record(s) for that OpenAlex ID
    carry no ROR; when they carry two or more different RORs no ROR is used and the ID is counted,
    `authorshipAffiliationOpenAlexIdsWithConflictingRor`), or, without identifier targets, one per
    raw string that passes the core `rawAffiliation` rule, with its original 1-based source index
    and the string exactly as given (no trimming, replacement or renumbering), NEVER name-matched
    (even when it equals an institution's name);
  - excluded raw strings (c13, HA35; core SPEC-P6-UPSTREAM-LINKS sections 3 and 5): a candidate
    raw string (authorship without identifier targets) that fails the `rawAffiliation` rule
    (blank, longer than 2048 UTF-16 code units, or containing a control character such as CR, LF,
    TAB or U+0096) yields no row and is reported by core `targetsFor` with its
    `RawAffiliationExclusion` reasons (BLANK, TOO_LONG, CONTROL_CHARACTER, UNCLASSIFIED as
    fail-closed fallback). The validation rule is unchanged. An excluded string does not discard
    its work, its researcher or the authorship's other valid strings; an authorship with at least
    one non-blank string but no valid one gets ONLY_INVALID_RAW_STRINGS (no row, nothing
    invented). Raw strings of an authorship with identifier targets are not candidates and are
    never counted. Before c13 such a string was selected and failed validation, which aborted the
    run ("rawAffiliation: must be 1..2048 printable characters"). Any other build or validation
    failure of a selected target is still an ERROR row that aborts the run (fail closed). The
    counts travel on the authorship's internal OUTCOME row (`AffiliationFn.schema` columns
    `excludedRawStrings` and `excludedRawStrings<Reason>`; internal, not an output schema);
  - `rorOfOpenAlex` comes from the Phase 4 institution-v1 records (`openalex:I...` -> normalized
    ROR); the OpenAlex authorship records from the Phase 4 source-work-v1 dataset;
  - researcher fields only from the authorship's membership row; otherwise absent and counted
    (`authorshipAffiliationResearcherUnresolvedRows`); never from names or positions;
  - institution nodes: DECISION - no institution node is created for any target. Institution
    nodes stay the ROR-keyed institution-v1 records of 1b; `institution:openalex:` targets never
    get a node (the authorship carries no name; a node is not invented), and MATCHED targets
    without a node are counted (`authorshipAffiliationTargetsWithoutInstitutionNode`). The
    institutionId is a reference consumers may resolve against `institution` when present;
  - AFFILIATED_WITH (ORCID employment, 1b) is unchanged and separate; an authorship affiliation is
    per-publication evidence, never employment, and carries no dates (manifest convention added
    only by such runs);
  - provenance: SCHOLARCHAIN, step `spark.enrichment`, pointer
    `source-authorship:<sourceAuthorRef>|<workLinkId>`;
  - counters (step `spark.enrichment`): one per `AffiliationOutcome` (zeros included),
    `authorshipAffiliationResearcherUnresolvedRows`, `authorshipAffiliationRows`,
    `authorshipAffiliationAuthorships`, `authorshipAffiliationSkippedIdentifiers`,
    `authorshipAffiliationTargetsWithoutInstitutionNode`,
    `authorshipAffiliationOpenAlexIdsWithConflictingRor`,
    `authorshipAffiliationRawStringsExcluded` (excluded STRINGS, blank ones included),
    `authorshipAffiliationAuthorshipsWithExcludedRawStrings` (AUTHORSHIPS with at least one
    excluded string), one per `RawAffiliationExclusion` (zeros included; strings having that
    reason, a string with several reasons counts for each, so they may sum to more than the
    total): `authorshipAffiliationRawStringsExcludedBlank`,
    `authorshipAffiliationRawStringsExcludedTooLong`,
    `authorshipAffiliationRawStringsExcludedControlCharacter`,
    `authorshipAffiliationRawStringsExcludedUnclassified` (expected 0), then `upstreamWorkLinks`,
    `upstreamWorkLinksClusterAccepted`, `upstreamSourceRefMemberships`, `upstreamSourceWorks`; the
    six outcome counters sum to `authorshipAffiliationAuthorships`;
  - invariants: affiliationId unique (run failure otherwise); `authorship_affiliation.workId` ->
    `work_node` and `.researcherId` -> `researcher_node` dangling-reference checks.
- **(c) Topics** stay empty: no pinned source carries topic evidence (the OpenAlex sample excluded
  topics; Crossref has no subjects; core SPEC-P6-UPSTREAM-LINKS section 6). The `topic` table's
  `emptyReason` (`Tables.TopicEmptyReason`) was corrected in c5 (human requirement relayed under
  HA8) for ALL runs, with and without `--er-link-run`:
  - old: "missing source: no topic field exists in the Phase 4 / Phase 5 inputs; work-level
    topics need the proposed (unimplemented) work-link-v1 export" (no longer true);
  - new: "missing source: no pinned source carries topic evidence (the OpenAlex sample selection
    excluded topics and concepts, and Crossref records carry no subject); work-link-v1 now links
    source works to canonical works but carries no topics, so the topic table stays empty".
  Only the export-manifest `emptyReason` text of `topic` changes; table contents, row counts,
  logical-content-v2 digests and file evidence are unchanged (the reason is not table content).
  This is the one exception to "a run without `--er-link-run` keeps its earlier manifest".
  Runs recorded before c5 (i01-i13) keep their recorded text and meaning. `has_topic` and
  `has_topic_evidence` keep "missing source: no topic assignment exists in the Phase 4 / Phase 5
  inputs" (still true).
- **Shuffles.** The lookup union and join (one more union input); explode of authorships, the
  OpenAlex-ID/ROR join and regroup, the link and membership joins; aggregates for the counters.
  Driver: counters only.

### 2-3. Windows, edges, coverage, metrics (D1, D6, D7)

- **Window population.** A canonical work belongs to a window when its VALID year lies in it
  (valid-year-inclusive-v1).
  - Unknown-year works are in no window. They are counted (`worksExcludedUnknownYear`,
    `excludedUnknownYear`) and kept in the unwindowed tables.
  - The widest window must be labelled "all known years".
- **Per work.** R(w) = distinct resolved researchers; U(w) = distinct unresolved mentions;
  teamObserved = |R| + |U|.
  - A work is CAPPED when |R(w)| > maxPairExpansionTeamSize. It counts toward P, T, A and M, yields
    no pairs, is listed in `capped_work` (with C(|R|, 2) excluded pairs), and its window becomes
    INCOMPLETE_EXPANSION_CAP. That window gets an `EXPANSION_CAP_INCOMPLETE` violation and the
    complete-graph gate fails.
  - Every graph row of the window carries the completeness value.
- **Edges.** Resolved pairs only, with A < B in code-point order. Weight = distinct uncapped works.
  - First and last year: min and max over those works.
  - Representatives: the K smallest workIds, chosen with a row_number window; the full support
    list is never collected into an array.
  - Full support list: coauthor_edge_support.
  - edgeId: core `CoauthorEdgeId`. supportRef: core `supportRefFor`.
- **Metrics.** Exactly the core oracle `CollaborationReference`: P, T, T_res, T_unres, A, A_res, M,
  M_res, maxCount plus bounded representatives, capped count and capped resolved occurrences, C and
  W. The full maximum-team list is in maximum_team_work. T = W is never assumed.
- **Shuffles.**
  - workResearcher self-join on workId, bounded by C(cap, 2) per work;
  - groupBy(windowKey, A, B) and a row_number window per edge;
  - groupBy(windowKey, researcherId) and a row_number window per researcher-window;
  - endpoint aggregation for C and W.
- **Broadcast.** Only the configured-window frame (crossed with works by a range condition) and the
  windowKey -> completeness frame, both a few rows.
- **Cuts.** workWindows, pairs, support, edges, metric rows, aggregates, maximum rows, nodes.
- **Driver.** One aggregate row per window (coverage).

### 2b. Reconciliation (D7)

- **Scope.** All canonical works, including unknown-year works.
- **Classes.** Candidates are grouped by (workId, mentionA, mentionB). The first occurrence of a
  group is the canonical line's candidate. First occurrences are classified by core
  `PairReconciliation.classify` (UNRESOLVED_ENDPOINT > SAME_RESEARCHER > CAPPED_WORK > ELIGIBLE).
  - DUPLICATE_WORK_LINE needs evidence. At most as many further identical occurrences per group as
    the work has removed work-v1 lines (identical or conflicting) are DUPLICATE_WORK_LINE.
  - These explained duplicates (`duplicateWorkLine`) never fail and never change the status.
  - Repeats beyond that have no explanation. They are classified by their endpoints like a first
    occurrence, so the five classes still sum to `candidatesTotal`. They are recorded as
    `unexplainedRepeatedCandidates` (also the counter `repeatedCandidatesWithoutDuplicateLine`) and
    raise an `UNEXPLAINED_PAIR_DIFFERENCE` violation per work (count = repeats).
- **Comparable population.** Works with mentions <= the Hadoop cap (read from the Phase 4 manifest,
  `ingestion.maxPairExpansionTeamSize`) and |R| <= the Spark cap. Distinct ELIGIBLE triples are
  compared with Spark's canonical triples in a full outer join. `distinctPairSetsEqual` records
  whether the two distinct sets are equal (both onlyIn* counts 0); it is a separate fact and never
  overrides the status.
- **Dangling candidates.** A candidate naming a mention that is not a canonical mention is
  dangling. `danglingCandidates` counts every such candidate occurrence (explained duplicates
  included). Each work with dangling candidates gets a `DANGLING_ENDPOINT` violation whose count is
  its dangling candidates, so the counts sum to `danglingCandidates`. The counter
  `danglingCandidateGroups` keeps the number of (workId, mentionA, mentionB) groups.
- **Status** (core `PairReconciliation.statusFor`). RECONCILED iff `onlyInCandidates`,
  `onlyInCanonical`, `unexplainedRepeatedCandidates` and `danglingCandidates` are all 0; otherwise
  UNEXPLAINED_DIFFERENCE, and the gate fails. There is no "reconciled with violations" state.
  - One-sided triples are `UNEXPLAINED_PAIR_DIFFERENCE`, split by side: causes
    `reconciliation.only-in-candidates` and `reconciliation.only-in-canonical` (per work and side,
    count = triples).
  - Unexplained repeats are `UNEXPLAINED_PAIR_DIFFERENCE` with cause
    `reconciliation.unexplained-repeat` (per work, count = repeats), and dangling candidates are
    `DANGLING_ENDPOINT` with cause `reconciliation.dangling-candidate` (per work, count =
    candidates).
  - Each cause total equals its pair-reconciliation-v1 count (checked, fail closed).
  - The gate reason lists all four counts (see the entry point).
- **Recorded.** All counts above, both caps and `worksNotExpandedByHadoop`.

### 4. Connected components

- **Update.** Synchronous min-label propagation over all windows at once.
- **Termination.** A window converges at the first iteration with no label change. At the cap it
  is UNCONVERGED (`iterations = cap`). Its labels are then published only with status UNCONVERGED,
  plus an `UNCONVERGED_OUTPUT` violation.
- **IDs.** Core `ComponentId.of(window, min-label-propagation-v1, minimum member)`.
- **Per iteration.** Shuffles: adjacency join and groupBy; driver: one change-count row per window.
- **Checkpoints.** Every `checkpointInterval` iterations. Since repair-01 (minor 8) the
  `Graph.materialize` checkpoint passes through `Common.withoutStaleLayout` before it is persisted,
  as `Common.cut` does (values unchanged; guard: `CutOrderingSuite`).
- **Window structure (repair-01, job 4; core component-window-summary-v1, table
  `component_window_summary`, windowed, key windowKey -> window_definition, consumer S3_ANALYTICS
  only).** One row per window with researchers: researcherCount n (always), and, ONLY when the
  window's components CONVERGED, componentCount k, largestComponentSize L, largestComponentCount
  t (ties), singletonResearcherCount s and largestComponentFraction L / n (an UNCONVERGED label is
  not a component, D7; null-equivalent = absent). With INCOMPLETE_EXPANSION_CAP the values
  describe the published (incomplete) graph. Also: stage counters (step spark.components, per
  CONVERGED window) `componentResearchers`, `componentCount`, `largestComponentSize`,
  `largestComponentCount`, `singletonResearchers`; run-summary v3 `windows[]` fields
  `researcherCount`, `componentCount`, `largestComponentSize`, `largestComponentCount`,
  `singletonResearcherCount`, `largestComponentFraction` (null when absent). Tests:
  `ComponentWindowSummarySuite` (G1 9/3/6/1/1/0.666..., 4-cycle, ties 5/3/2/2/1/0.4, unconverged
  with componentCap 1, F1 pipeline table rows and counters), `EndToEndSuite` (run summary).
- **Partitioning.** Window graph frames keyed by (windowKey, researcherId); `spark.sql.shuffle.partitions`.
- **Shuffles.** Per iteration as above; window structure: one groupBy(windowKey) aggregate of the
  component groups and one join of the groups with the per-window maximum (ties).
- **Joins.** Adjacency x labels on (windowKey, src); membership x groups on (windowKey, label);
  internal edges x membership on both ends.
- **Broadcast.** Only the per-window status frame (`StatusFrames.convergence`).
- **Cache / checkpoint.** Iteration states persisted (`Common.keep`) and reliably checkpointed
  every `checkpointInterval` iterations; the membership is cut (`Common.cut`).
- **Windows.** Every configured window at once; each terminates independently. Driver: one
  change-count row per window per iteration, one structure row per window
  (`components.windowSummary`).

### 5. Paths

- **Evidence.** Bounded BFS, keyed by core `PathId`, for configured pairs; pairs not in the window
  graph are skipped and counted. The parent is the code-point-smallest predecessor.
- **Configured pairs (repair-01 minor 5).** A path-pairs line whose source equals its target, or
  whose source or target is not a well-formed core ResearcherId, is an input defect (exit 3,
  nothing written; `Paths.pairDefects`). `Paths.evidence` still skips such pairs for direct callers
  and counts them (`pathPairsSelf`, `pathPairsMalformed`, step spark.paths; 0 in every entry-point
  run). The pairs themselves are written to `_manifest/path-pairs.txt` (minor 6; one
  "source target" line per pair, file order); `Hashing.digest("path-pairs", s1, t1, ...)` of its
  lines equals `spark.pathPairsDigest` (`RunCollaborationAnalysis.pathPairsDigestOf`). The file
  is not a parameter; the configHash is unchanged.
  - FOUND gives the exact distance, the researcher path and the windowed edge IDs (core formula).
  - DIFFERENT_COMPONENT requires CONVERGED components that differ.
  - Otherwise the status is NOT_WITHIN_BOUND.
- **Statistics scopes.** The whole window graph, plus every component of size 2 or more in a
  converged window.
  - Pair population: ordered (source, target) pairs at finite distance. Pairs in different
    components are excluded, never treated as infinite.
  - `scopeComponentCount`: 1 for a component scope, the window's component count for the window
    scope; absent when the window's components are UNCONVERGED.
  - EXACT_ALL_SOURCES applies only to a converged scope of at most `--exact-path-max-scope-size`
    researchers. Its average and effective diameter are exact over the reachable pairs.
  - `exactDiameter` is set ONLY for an EXACT component scope (componentId present, one component,
    reachablePairs > 0). A window scope never carries one: a disconnected window has no finite
    diameter.
  - Every other scope is SAMPLED_SOURCES: min(S, scope) sources ranked by sha256(seed, window,
    scope, researcher), with the seed recorded. `maxObservedDistance` is a lower bound.
  - Effective diameter: the nearest-rank q-quantile of the observed distances.
- **BFS cap.** `componentIterationCap` hops. A window whose frontier is not shown exhausted gets no
  statistics and an `UNCONVERGED_OUTPUT` violation.
- **BFS checkpoints (both loops, evidence and statistics; c14).** Every hop persists the frontier
  (the hop's newly reached rows) and the visited set. Every `checkpointInterval` hops both are
  cut by `Common.cut` (eager reliable checkpoint, `Common.withoutStaleLayout`, persist): first
  the frontier, then the visited set built from the cut frontier. The next hop's adjacency join
  reads the cut frontier and its anti-join reads the cut visited set, so the plan lineage of the
  frontier is truncated at checkpoint hops. Before c14 only the visited set was checkpointed
  (`Graph.materialize`); each hop's frontier plan contained every earlier hop, and in a local
  integration-sample attempt with that pre-c14 code the statistics BFS plans kept growing across checkpoint hops until the run
  timed out at hop 10. After the evidence BFS, a visited set whose last hop was not a
  checkpoint hop is cut once more before the path reconstruction, which reads it
  1 + sum(k + 1, k = 1..maxDepth) times. Observed correlation, not a demonstrated cause (focused
  run e122, depth 11, AQE off): with interval 4 the reconstruction collect failed (task results
  of 3.9 MiB against the test-only 1 MiB `spark.driver.maxResultSize`), while with interval 2 it
  passed; the visited set the reconstruction read had been persisted over 3 versus 1 hops since
  its last checkpoint. The mechanism behind the task-result size is unproven. Context: in that pre-c14
  local integration-sample run the reconstruction collect took 883 s wall on a 121,940-node plan.
  Values, tie-breaking (minimum parent), schemas, caps, depths and the checkpoint interval are
  unchanged. Guard: `PathFrontierLineageSuite`
  (frontier and visited plans are single checkpoint leaves at checkpoint hops and stay bounded;
  the reconstruction reads a cut visited set; results equal a Scala BFS oracle on a chain;
  intervals 2 and 4; AQE on and off).

### 6. Communities (label-propagation-v1 by default, label-propagation-v2 on request; exactly core `LabelPropagation`)

- **Algorithm selection.** `--community-algorithm` (optional). Absent or `label-propagation-v1`:
  label-propagation-v1 (`Communities.propagate`), the default, encoded as no algorithm (no
  `spark.community.algorithm` key; v1 rows, IDs, parameters and conventions are unchanged).
  `label-propagation-v2`: label-propagation-v2 (`Communities.propagateV2`, core SPEC-P6-LPA-V2).
  The effective version label is stamped into `community.algorithmVersion` and bound into every
  CommunityId (directly and through the parameters digest). StepVersion is not bumped; membership,
  bridge and cross-community rows reach the algorithm only through their community references
  (SPEC-P6-LPA-V2 section 7).
- **Update, label-propagation-v1.** Synchronous. Neighbour weights are summed as exact Longs, then
  the self weight is added once. Ties go to the code-point-smallest label.
- **Update, label-propagation-v2.** ID-priority filtered synchronous rounds with the same-target
  exemption; one iteration is one round. Each round, every node v with label o computes its T1
  desired label D(v) from the previous assignment under the exact arithmetic contract
  (SPEC-P6-LPA-V2 section 2): N(x) = exact Long sums of the weights to neighbours labelled x; the
  candidate labels are o and the neighbours' current labels; B = the code-point-smallest label of
  maximal N among the neighbour labels other than o (none: D(v) = o); d = N(B) - N(o) (N(o) = 0
  when no neighbour holds o); D(v) = B if d > selfWeight, the code-point-smaller of B and o if d ==
  selfWeight, o otherwise. The comparisons are `d.cast(Double)` against the exact selfWeight (exact
  because |d| <= W < 2^53); no N(o) + selfWeight is formed. v moves iff D(v) != o and no neighbour
  u < v (code-point order) wants to move to a different target; movers apply simultaneously. Per
  round: the desire frame (`Communities.desireV2`, one row_number window per node) is cut, then
  the block join (`Communities.movesV2`: adjacency x wanting x wanting with dst < src, min and max
  of the smaller wanting neighbours' targets) gives the next assignment; the superseded state and
  desire frames are unpersisted. Isolated nodes keep their own label for every selfWeight.
- **Pre-pass, label-propagation-v2 only (`Communities.v2PrePass`).** Before the first round the run
  fails (IllegalStateException, exit 1) on an edge weight < 1 or null, a non-integral weight
  column, a self-loop, a duplicate edge (a repeated (windowKey, src, dst) adjacency row: a repeated
  (windowKey, researcherA, researcherB) edge or the same pair in both orientations) or a window
  total edge weight W >= 2^53. One aggregate per window; nothing is merged or repaired.
- **Termination, per window.** Core `LabelPropagation.decide(i, mismatches, p)` on EXACT counts:
  `mismatches(k-1)` = nodes whose label after update i differs from their label after update i-k,
  k = 1..min(cycleLookback, i). mismatches(0) = 0: CONVERGED; else some later 0: CYCLE_DETECTED;
  else at the cap: CAP_REACHED (CONVERGED beats CYCLE_DETECTED beats CAP_REACHED). No digest is
  used for any decision.
  - `cycleLookback = 1` can never yield CYCLE_DETECTED (the only retained assignment is the
    current one; finding F-C); a cycle of period p >= 2 is detected iff p <= cycleLookback.
  - label-propagation-v2 (rule 2'): a later 0 is an invariant failure, never CYCLE_DETECTED. decide
    returns Left ("label-propagation-v2 invariant violated: CYCLE_DETECTED"), the job throws
    IllegalStateException, and the run fails before export with exit 1. A v2 window ends CONVERGED
    or CAP_REACHED. CONVERGED within the cap is guaranteed only if floor(W / ceil(s)) + 1 <=
    iterationCap (s > 0; sufficient, not necessary); otherwise CAP_REACHED stays possible.
- **Bounded history, no per-iteration digest.** Every node carries `hist`, at most `cycleLookback`
  labels. After an update the new labels are full-outer-joined with the previous state over the
  window's whole node set; a node missing on either side is a run failure, never a mismatch. One
  `groupBy(windowKey)` aggregate (map-side partial aggregation; no single-task-per-window stage)
  counts the mismatches; the driver receives one row per active window with at most L Longs.
- **What convergence means.** label-propagation-v1: CONVERGED means only that one update changed
  no label: a stable fixed point of the label-propagation-v1 heuristic. label-propagation-v2:
  CONVERGED means a round in which no node wanted to move, a stable fixed point of
  label-propagation-v2 and, in exact arithmetic, of the label-propagation-v1 update rule; equal to
  the fixed points of label-propagation-v1 floating-point scoring only under the SPEC-P6-LPA-V2
  exactness condition. Neither is proof of an optimal, exact or unique partition, and no community
  is claimed to equal a component or a clique.
- **Acceptance gate (HA2).** The Phase 6 acceptance gate requires convergence. Every window that
  ends CAP_REACHED or CYCLE_DETECTED (label-propagation-v2: CAP_REACHED only) yields exactly one
  `COMMUNITY_UNCONVERGED` integrity violation (windowKey = the window, no subject, count 1, detail
  = core `LabelPropagation.nonconvergenceDetail`, for example "label-propagation-v1 CAP_REACHED
  after 10 iterations (iterationCap 10, cycleLookback 2); labels are diagnostics, not accepted
  communities", or "label-propagation-v2 CAP_REACHED after ..." for v2), so the gate fails with
  exit 4.
- **IDs.** Core `CommunityId(window, version, parametersDigest, minimum member)`, version = the
  effective version label; label-propagation-v2 IDs differ from label-propagation-v1 IDs.
- **Status.** Recorded on every row. The labels of an unconverged window are still written with
  their status (CAP_REACHED or CYCLE_DETECTED; label-propagation-v2: CAP_REACHED) as diagnostics
  only; they are not accepted community results (core `LabelPropagation.isAcceptedResult`).
- **Tests.** The tests compare Spark with the core oracle on K2 (converges), K2 with self weight 0
  (a 2-cycle: CYCLE_DETECTED with lookback 2, CAP_REACHED with lookback 1), two K4 joined by an
  edge (2 communities in 1 component), a weighted graph, a generated 24-node graph and a generated
  18-node graph with lookbacks 1, 2 and 3; the exact mismatch counts and the missing-node report are
  tested directly. label-propagation-v2 (`CommunitiesV2Suite`): Spark `propagateV2` equals core
  `LabelPropagation.run` with algorithm Some(V2) on hand-derived goldens (K2 variants, path a-b-c,
  the ID-ordered 5-node path with cap 5 and cap 4, isolated K5 and K3, isolated nodes with self
  weight 0, stars, disconnected components, multi-maximal ties, the reachable Double trap path
  r2-r1-r4-r3 with weights 2^51 and self weight 0.1, non-integer self weights) and seeded random
  graphs; single rounds (`desireV2` + `movesV2`) equal core `stepV2` on arbitrary assignments,
  including the 2^51 / 0.1 Double trap; checkpoint intervals 1, 2 and 4, AQE on and off, permuted
  and repartitioned input; every pre-pass failure; the provenance and referential checks of
  SPEC-P6-LPA-V2 section 7. End to end (`CommunitiesV2EndToEndSuite`): no flag equals explicit v1;
  v2 records the manifest key and replaces conventions element 4 only; v2 AQE on equals off; an
  unknown flag value exits 2.

### 7. Bridge measures

- **Measures.** Exactly three, and no betweenness:
  - cross-community degree;
  - distinct neighbouring communities (own excluded);
  - the UNWEIGHTED participation coefficient 1 - sum_s (k_is/k_i)^2.
- **Degree 0.** No value and UNDEFINED_ZERO_DEGREE (never NaN).
- **Tests.** INJECTED community assignments are tested separately from the end-to-end LPA
  assignment.
- **Limitations (stated; repair-01).** The three measures are LOCAL: they look only at a
  researcher's own neighbours and the community labels around it, never at shortest paths, so they
  are not betweenness or brokerage measures and a high value does not show that a researcher lies
  on many paths between communities. They inherit every property of the community assignment: a
  CONVERGED label propagation is a stable fixed point of a heuristic, not an optimal or unique
  partition, so another valid partition (another algorithm version, self weight or tie rule) can
  give different values; rows of an unconverged window (CAP_REACHED or CYCLE_DETECTED) are
  diagnostics only, never accepted results. The participation coefficient is UNWEIGHTED (edge
  counts, not joint publication counts) and is undefined at degree 0. Graph incompleteness
  (INCOMPLETE_EXPANSION_CAP: capped works contribute no edges) lowers degrees and can hide
  cross-community edges. Values of different windows are compared only through
  researcher_structure_change, under its limitations (job 9). No bridging claim is made from the
  real sample (D4).
- **Partitioning / shuffles.** Adjacency x assignment on (windowKey, dst); groupBy (windowKey, src,
  community); groupBy (windowKey, src); join back to the assignment on (windowKey, researcherId).
- **Joins.** The three above, plus a broadcast join with the completeness frame.
- **Broadcast.** Only the per-window completeness frame.
- **Cache / checkpoint.** Since repair-01 the bridge table is cut (`Common.cut`) in the pipeline,
  because it is reused by the export and by both sides of the job-9 structure comparison.
- **Windows.** All windows at once, keyed by windowKey.

### 8. k-core

- **Update.** Synchronous h-index (Montresor): core_0 = degree, then core := min(core, H(neighbour
  cores)).
- **Exact histogram h-index, no degree-dependent array.** `groupBy(windowKey, node,
  neighbourCore).count()` gives the distinct neighbour core values c_1 > c_2 > ... with counts; a
  running sum in descending order gives g_j = #{neighbours with core >= c_j}; H = max_j min(c_j,
  g_j) (`KCore.hIndexFromHistogram`). No neighbour list is collected (tested against a brute-force
  h-index, including a 300-neighbour hub, and on the plan).
- **Termination.** CONVERGED gives the exact `coreness`. At the cap the window is UNCONVERGED, only
  `corenessUpperBound` is published, and an `UNCONVERGED_OUTPUT` violation is added.
- **Partitioning / shuffles (per iteration).** Adjacency join on (windowKey, dst), groupBy
  (windowKey, src, neighbourCore), a running-sum window per node over its histogram (spillable),
  groupBy (windowKey, src), one change-count join; initial degree: one groupBy (windowKey, src).
- **Joins.** Adjacency x state on (windowKey, dst); state x h-index on (windowKey, researcherId);
  final table x status frame on windowKey.
- **Broadcast.** Only the per-window status frame.
- **Cache / checkpoint (cuts).** Iteration states persisted and reliably checkpointed every
  `checkpointInterval` iterations (`Graph.materialize`, stale layout dropped since repair-01); the
  final state is cut once more by the pipeline before job 9 reuses it on both sides.
- **Windows.** All windows at once; each terminates independently; driver: one change-count row
  per window per iteration.

### 9. Temporal

- **Pairs.** Every (earlier, later) pair of configured windows with earlier.start < later.start.
- **Metrics.** P, T, A, M, C, W.
- **Values.** Absent = None, never 0.
- **Limitations.** Core `WindowKey.comparability`, plus INCOMPLETE_GRAPH for C and W when either
  window is incomplete. `delta` is set only when comparable. `dataScope` is copied from the run.
- **Additivity.** Asserted only when the other windows form a core `isPartition` of "all known
  years" (works and every researcher's P must add up); otherwise `WINDOW_POPULATION_MISMATCH`.
- **Partitioning / shuffles.** Two joins of the (earlier, later, metric) specification frame with
  the long-form metrics, one full outer join of the two sides, one join back to the
  specification; additivity: one groupBy and one full outer join.
- **Joins.** The earlier and later sides are re-aliased before the full outer join (HA81;
  `Temporal.deltaSides`, `Temporal.additivitySides`; `JoinAttributeSuite`).
- **Broadcast.** None explicit (the specification frame is small; implicit broadcast is off).
- **Cache / checkpoint.** The long-form metrics are cut (`Common.cut`).
- **Windows.** Every pair with earlier.startYear < later.startYear; output rows quadratic in the
  number of windows with distinct start years.

### 9s. Structure change (repair-01; `jobs.TemporalStructure`; `Temporal` is unchanged)

- **Tables.** `researcher_structure_change` (core researcher-structure-change-v1; one row per
  researcher present in BOTH windows of a pair; not windowed; keys researcherId -> researcher_node,
  earlierWindowKey / laterWindowKey -> window_definition; consumer S3_ANALYTICS only) and
  `window_partition_comparison` (core window-partition-comparison-v1; one row per pair; not
  windowed; consumer S3_ANALYTICS only). temporal_delta is unchanged.
- **Pairs.** The same pairs as job 9 (earlier.startYear < later.startYear).
- **Measures (definitions: core `AnalyticsStructure.scala`).** N = researchers in both windows;
  every count over N with self excluded. Per researcher: componentSize (over ALL members of the
  window), inLargestComponentEarlier/Later, componentPeers and communityPeers (PeerOverlap: earlier
  e, later l, retained n, retention n/e, Jaccard n/(e+l-n)), crossCommunityDegree,
  neighbouringCommunities, participationCoefficient (bridge-measure-v1 of each window), coreness;
  each a CountChange / ValueChange with delta = later - earlier. Per pair: population
  (earlier, later, inBoth, entered, left), LargestComponentFlows (stayed, entered, exited) and
  PairOverlap of the component and of the community partitions (pair counts a, b, r, retention,
  Jaccard and the adjusted Rand index, recomputed exactly by core). Community and component IDs
  are never compared across windows: only co-membership is (an ID-independent measure; a
  bijective relabelling of the blocks leaves the output unchanged, tested).
- **Limitations and comparability.** Core `WindowKey.comparability`, then INCOMPLETE_GRAPH when
  either window is not COMPLETE, then UNCONVERGED_INPUT when the components or the communities of
  either window did not converge (communities: status other than CONVERGED); comparable iff none.
  A non-comparable row carries no overlap, flow or delta. A side value is absent when undefined in
  that window: component size when the window's components did not converge, bridge values when
  its communities are not CONVERGED, the participation coefficient at degree 0, coreness when
  k-core did not converge. REAL_SAMPLE rows are descriptive only (D4).
- **Contingency counts, no pair enumeration.** Per pair and partition kind the N rows (researcher,
  earlier block, later block) are grouped by earlier block (n_E), later block (n_L) and both
  (n_EL); per researcher e = n_E - 1, l = n_L - 1, n = n_EL - 1; per pair a = sum C(n_E, 2), b =
  sum C(n_L, 2), r = sum C(n_EL, 2) (exact Long sums, one row per pair to the driver).
- **Partitioning / shuffles.** Per kind: one join of the specification frame with the membership
  per side, one inner join of the sides on (earlierWindowKey, laterWindowKey, researcherId), three
  groupBy aggregates (n_E, n_L, n_EL) and three joins back, one groupBy per pair; component sizes:
  one groupBy (windowKey, componentId); per side one left join with the bridge table and one with
  the k-core state; one groupBy per pair for the largest-component flows.
- **Joins.** Every column of the later side is re-aliased before the side join (HA81, as
  `Temporal.deltaSides`; `JoinAttributeSuite` "repair-01 temporal structure"); the second use of
  the specification frame and the per-side bridge and k-core frames are re-aliased too.
- **Broadcast.** Only the specification frame (pairs x 12 small columns).
- **Cache / checkpoint.** The joined N rows of each kind and their contingency counts are cut
  (`Common.cut`); the inputs reused on both sides are cut frames (memberships, the bridge table,
  the k-core state).
- **Windows / bound.** Output rows: sum over pairs of |N| plus one row per pair, quadratic in the
  number of windows with distinct start years, like temporal_delta. Driver: one row per pair and
  kind, one flow row per pair.
- **Counters (step spark.temporal-structure).** `structureChangeRows`, `partitionComparisonRows`.
- **Tests (`TemporalStructureSuite`, hand fixture F3).** 2020: A {r1,r2,r3}, B {r4,r5,r6}, C
  {r3,r4}, D {r7}; 2021: E {r1,r2,r3}, F {r4,r5,r6,r8} (maxPairExpansionTeamSize 4). Injected
  communities: component ARI 0.0, community ARI 1.0, flows (3, 0, 3), population 7/7/6/1/1,
  per-researcher values of r1, r3, r4, r6 by hand; the pipeline's label propagation checked
  against core `PartitionComparison.compare`; ID invariance; limitations (all known years vs 2021
  overlapping, F1 INCOMPLETE_GRAPH, componentCap 1 UNCONVERGED_INPUT).

### 10. Semantic summaries

- **Templates.** Deterministic: researcher-profile-v1 and work-summary-v1, generated by
  spark-summary-generator-v1. The text comes only from computed metric columns, identity fields
  and source titles.
- **Fields.** Sorted factIds, core `textHash` and `ChunkId`, and dataScope (SYNTHETIC_FIXTURE in
  tests). These are not embeddings, and no vector exists.
- **Repair-01 document types.** The researcher-profile-v1 and work-summary-v1 rows are generated
  by the unchanged `Summaries.run` and stay identical (F1 subset test, `SummariesRepairSuite`).
  - COMMUNITY_PROFILE (`community-profile-v1`; sourceVersion = the community algorithm version):
    one per community with status CONVERGED and size >= 2; facts from the community table (size,
    internal edges, internal weight, algorithm, iterations, completeness) and the top 5 members by
    internal degree (bounded `SmallestK`: degree descending, then code-point-smallest ID). The text
    says CONVERGED is "a stable fixed point of <algorithm>, not an optimal partition".
  - PATH_EXPLANATION (`path-explanation-v1`; sourceVersion = the path algorithm): one per
    path_evidence row. FOUND lists at most `MaxExplainedHops` = 8 hops (longer paths are truncated
    with a pointer to path_evidence); NOT_WITHIN_BOUND says a longer path may exist;
    DIFFERENT_COMPONENT says no path exists in the window's published graph; when the window is
    not COMPLETE each adds an incomplete-graph caveat.
  - Topic summaries are NOT produced (`topicSummaries` = 0; run summary "NOT_PRODUCED: topic table
    empty (D5)"; the topic table is empty on every real run).
  - Counters (step spark.summaries): `researcherProfileSummaries`, `workSummaries`,
    `communityProfileSummaries`, `pathExplanationSummaries`, `topicSummaries`.
- **Partitioning / shuffles.** Researcher rows: metrics x researchers and the window labels; work
  rows: narrow. Community profiles: edges x membership on both ends, one groupBy (communityId,
  researcherId), the SmallestK spread (by (communityId, rank)) and merge (by communityId), one join
  with the community table. Path explanations: narrow over path_evidence. Generation is a narrow
  `mapPartitions` everywhere.
- **Joins.** As above; the window labels are broadcast.
- **Broadcast.** Only the configured-window frame (labels).
- **Cache / checkpoint.** The union of every summary is persisted (`Common.keep`) because the
  per-document-type counters and the export both read it.
- **Windows.** Researcher, community and path summaries carry their window; work summaries none.

### 11. Export

- **Layout.**

  ```
  <out>/_manifest/run-manifest.json      RunManifest (written BEFORE any output)
  <out>/_manifest/input-files.sha256     read-back sha256 of every input data file and parent manifest
  <out>/run_id=<runId>/<table>/[windowPartition=<escaped windowKey>/]part-*.zstd.parquet
  <out>/run_id=<runId>/_checksums/<name>   file-checksum-v1 JSON Lines, one line per data file;
                                         <name> = the writer's own name (part-<NNNNN>-<uuid>-c000.txt),
                                         listed verbatim in checksumFiles (c4; i09-i11: part-*.jsonl)
  <out>/_manifest/path-pairs.txt         the configured path pairs (repair-01 minor 6)
  <out>/export-manifest.json             ExportManifestV2 (descriptive; written after the tables)
  <out>/consumer-handoff/{neptune,dynamodb,s3-vectors,s3-analytics}.json
                                         consumer-handoff-manifest-v1 (repair-01 job 11; only when
                                         the gate passed; read back and validated)
  <out>/run-summary.json                 gate summary (spark-run-summary-v3; module-local)
  <out>/_metrics/run-metrics.json        measurements (spark-run-metrics-v1; module-local)
  ```

- **Partitioning.** Decision (review F4): `windowKey` stays a column inside every Parquet file.
  - The partition directories use `windowPartition`, a path-only duplicate of `windowKey` added
    only for writing (Spark escapes `:` as `%3A`). The manifest lists it as an extra column and as
    the only partition key, with the unescaped value.
  - `windowPartition` is NOT inside the files. Consumers use the in-file `windowKey`, and Phase 7
    conversion drops `windowPartition`.
  - Written file names follow Spark's naming: `part-<NNNNN>-<uuid>-c<NNN>.zstd.parquet` for
    unwindowed tables, and `part-<NNNNN>-<uuid>.c<NNN>.zstd.parquet` inside `windowPartition=`
    directories (`c000` unless a task writes more than R rows). The end-to-end test checks both
    forms.
  - Directory values are unescaped by `Export.unescape`: a `%XX` is decoded when two hex digits
    follow inside the string (a trailing `%XX` included); a truncated or non-hex `%` is kept
    literally.
  - Row counts per file are one executor-side aggregation over `_metadata.file_name`, keyed by the
    windowKey inside each file. A file whose rows do not match its directory fails the export (the
    table row sum differs from the validated rows).
- **File sizing (`--rows-per-file R`, recorded as `spark.rowsPerFile`).** A rows-based layout
  (file bucket = content hash; `Export.write`):
  - per window w (or per unwindowed table) files_w = ceil(rows_w / R) (one small driver row per
    window);
  - rows are hash-partitioned by (windowPartition, pmod(xxhash64(row content), files_w)) into
    sum(files_w) partitions (content = every column except provenance, which is run-dependent, and
    map columns, which are not hashable), sorted within each partition by (window, bucket,
    content), and written with `maxRecordsPerFile = R`;
  - every file holds at most R rows; a window has at least ceil(rows_w / R) files (hash buckets
    are uneven, so a bucket above R rows is split into further files);
  - reproducibility (corrected after review round 4, finding 5; the earlier text claimed "the file
    contents depend only on the rows", which is not guaranteed): the LOGICAL content of each table
    (its accepted rows; logical-content-v2) does not depend on the layout, the input order, the
    executors or the run. File BYTES are NOT claimed reproducible across reruns: the layout hash
    and the within-file sort exclude provenance and map columns, so rows that tie on every content
    column may be written in a different order (and land in a different file once a bucket is split
    by `maxRecordsPerFile`), and Parquet bytes may differ for other writer reasons; file names carry
    Spark's job UUID. Per-file SHA-256s, file-set digests and the `_checksums` side files are
    per-run evidence of what THIS run wrote (read back), not a cross-run identity; reruns are
    compared by logical-content-v2 digests;
  - R >= the rows of every window gives one file per window (today's case);
  - DEFAULT when `--rows-per-file` is absent: the legacy layout (windowed tables repartitioned by
    windowKey, one file per window; unwindowed tables one file), recorded as
    `spark.rowsPerFileLayout=legacy-one-file-per-window`. No value of R is recommended here: R is
    to be calibrated from measurements (a ~128 MiB file-size target is UNVERIFIED guidance).
- **File evidence (`output.Checksums`; SPEC section 4; HA5).** The authoritative file evidence is
  the SHA-256 of exactly the bytes READ BACK from storage, computed on the executors:
  - the driver only lists files (path, size, modification time);
  - executors stream every file through SHA-256 (1 MiB buffer), count bytes (and newlines), then
    re-stat it; a read error, a byte count different from the listed size, or a changed size or
    modification time fails the run;
  - never an ETag, never `FileSystem.getFileChecksum` (which can return an S3 ETag), never a value
    from the write path; the Hadoop Configuration is shipped to executors as an `Externalizable`
    wrapper whose content is never printed or logged (this module adds no credential to it);
  - every data file becomes a file-checksum-v1 row (core codec, `computedBy = EXECUTOR_STREAM`),
    written distributedly as uncompressed UTF-8 JSON Lines directly under
    `run_id=<runId>/_checksums/` by Spark's text writer, at most 4096 side files, about 100 000
    entries each. Since c4 (HA7; core SPEC-P6-SCALE-V2 4.4.1) there is NO rename: the side files
    keep the writer's own names (`part-<NNNNN>-<uuid>-c000.txt`; the extension carries no
    meaning). The produced files are enumerated (entries whose first segment below `_checksums/`
    starts with `.` or `_` are skipped, as in core `isHiddenChecksumEntry`), each name is checked
    with core `ExportManifestV2.checksumFileNameError` (fail closed), and they are recorded
    verbatim, sorted by path, in `checksumFiles` (`ChecksumFileRef`: read-back size and SHA-256,
    line count as entry count). Historical manifests (i09-i11, `_checksums/part-*.jsonl` after the
    earlier rename) keep their recorded names and meaning; their conventions text is left as
    recorded. See "File enumeration and S3 renames (design decision)" below;
  - per partition and per table: file count, row sum and file-set-sha256-v1 (bucketed digest over
    the core entry hashes of (path relative to the run root, size, sha256)), computed
    distributedly; one row per group reaches the driver;
  - before the manifest is returned it is verified as a consumer would (`Export.crossCheck`, fail
    closed): (1) every file present under `_checksums/` (any depth) is compared with
    `checksumFiles` by core `ExportManifestV2.checkChecksumListing` (a listed file absent, or a
    present visible file not listed, e.g. a renamed copy, fails); (2) EXACTLY the listed paths
    (never a directory read, glob or extension filter) are re-stat'ed and read back on the
    executors and checked with core `ExportManifestV2.checkChecksumFile` (size, SHA-256, lines);
    (3) exactly the listed files are decoded with the core codec and the same summaries
    recomputed; each partition is checked with core `ExportManifestV2.checkPartition` and each
    table's file count, rows and digest compared; any difference fails the run;
  - cost: every output byte is read once more (on S3: one more GET per file). S3-native checksums
    (CRC64NVME FULL_OBJECT) are not recorded yet (`nativeCrossCheck` absent); they would only be a
    separately labelled cross-check.
- **Declared deviations from storage guidance** (manifest conventions):
  - `coauthored_with.representativeWorkIds` is a bounded array (at most K =
    representativeWorkLimit; the full list is coauthor_edge_support);
  - `affiliated_with` and `has_topic` are graph-edge-v2: `representativeEvidenceIds` is bounded by
    `representativeLimit` (labelled, <= 32), `evidenceCount` is the full count and the full
    evidence is the graph-edge-evidence-v1 side table (no unbounded array remains);
    `properties` is `MAP<STRING,STRING>` with fixed keys: affiliated_with {assertionBasis,
    temporalScope, label}, has_topic {assignmentSource}.
  - Phase 7 conversion MUST flatten or drop `representativeWorkIds`, `representativeEvidenceIds`
    and the `properties` map for Neptune and DynamoDB consumers.
- **Parquet.** Compression `zstd`, a codec choice that is NOT remediation of R1-R7.
- **Manifest content (export-manifest-v2).**
  - columns from core ColumnSchema (logical nullability), key columns, partitions;
  - per table and per partition: row count, file count, file-set-sha256-v1 digest; the per-file
    list is only the `_checksums` side dataset (`checksumFiles`, `checksumEntryCount`);
  - the logical-content digest with `logicalContentDigestVersion = logical-content-v2`;
  - `emptyReason` for every empty table;
  - every consumer NOT_CONVERTED / UNVERIFIED;
  - `scratchCandidate=true`;
  - conventions: undirected COAUTHORED_WITH, null plus status, unconverged communities as
    diagnostics (SPEC 6.3: CYCLE_DETECTED / CAP_REACHED rows of community, community_membership,
    cross_community_edge and bridge_measure are diagnostics, never accepted communities, with one
    `communities.unconverged` violation per such window and a failed gate), logical-content-v2,
    the file-checksum evidence, graph-integrity-violation-v2 keys, graph-edge-v2 evidence, and so
    on. The community element (index 4) depends on the run's algorithm (`Export.conventionsFor`):
    label-propagation-v1 runs keep `Export.Conventions` byte-identical (element 4 =
    `Export.CommunityV1Convention`, the pre-v2 text); label-propagation-v2 runs REPLACE element 4
    in place by `Export.CommunityV2Convention`, the SPEC-P6-LPA-V2 section 9 string verbatim (same
    length, every other element unchanged, nothing appended). The `--er-link-run` convention is
    appended after either.
- **Claims never made.** Nothing is described as "load-ready". No Neptune, DynamoDB or vector
  readiness is claimed, and nothing is said about AWS cost or throughput (D9, storage review).
- **Partitioning / shuffles.** Per table: legacy layout (repartition by windowPartition, or one
  partition for an unwindowed table: a single write task per window / table at scale unless
  `--rows-per-file` is set) or the rows-per-file hash layout; validation, logical digests,
  checksums and summaries are distributed aggregations.
- **Joins / broadcast.** `withRowCounts` joins the listed files with the per-file row counts; the
  rows-per-file layout broadcasts the per-window file-count frame.
- **Cache / checkpoint.** Each table is persisted while it is validated and written; no checkpoint.
- **Windows.** Windowed tables are partitioned by `windowPartition` (path-only duplicate of
  windowKey).

#### Consumer handoff descriptors (repair-01 job 11; the course's "load manifests")

The course asks for load manifests for Neptune, DynamoDB, S3 Vectors and ordinary S3. Phase 6
produces one descriptor per consumer, core `consumer-handoff-manifest-v1` (named after the
storage-engineer consultation so that it is not mistaken for a service bulk-load manifest, which is
a Phase 7 artifact). Each descriptor is DERIVED from the actual export and BOUND to it:

- `sourceExport`: the export run ID, scratchCandidate, dataScope, `export-manifest.json` and the
  SHA-256 of exactly its bytes read back from storage, the run root, `checksumFiles`,
  `checksumEntryCount` and the windows, verbatim; `conventionsRef`: every export convention by
  index and text hash.
- `tables`: exactly the export tables whose intendedConsumers contain the consumer, in export
  order (memberships overlap: S3_ANALYTICS lists all 37 tables; NEPTUNE the 6 vertex and 4 edge
  tables; DYNAMODB the 5 per-researcher keyed tables; S3_VECTORS semantic_summary). Per table,
  copied verbatim: schema version, format, partitions, file count, file-set digest, row count,
  logical digest, emptyReason, columns, key columns; plus `compression` (zstd), `tableRoot`, the
  path-only `windowPartition` with its in-file `windowKey`, every foreign key resolved (TABLE or
  AMBIGUOUS derived from the key metadata; EXTERNAL or POLYMORPHIC declared in
  `output.HandoffDeclarations`, for example authored_edge.fromId discriminated by `resolution`:
  RESOLVED -> researcher_node, UNRESOLVED -> author_mention_node), referenced and referencing
  tables, and the consumer designation:
  - NEPTUNE: VERTEX/EDGE, id column = the sole PRIMARY_ID (derived), raw source label, edge
    endpoints and direction (COAUTHORED_WITH UNDIRECTED); label and property mapping OPEN_PHASE7;
  - DYNAMODB: candidate identity columns (researcherId, windowKey), uniqueness NOT_ASSERTED; NO
    partition key, sort key or table name (OPEN_PHASE7);
  - S3_VECTORS: vector key chunkId, text, textHash, subject (polymorphic by documentType),
    candidate metadata columns; embedding OPEN_PHASE8.
- `remainingRequirements` (explicit, phase 7 or 8; service facts UNVERIFIED): NEPTUNE N1-N3,
  N7-N12 consumer-wide and N4 (declared-deviation columns), N5 (provenance STRUCT, externalIds
  ARRAY<STRUCT>, other nested columns), N6 (drop windowPartition) per table; DYNAMODB D1-D6 and D7
  (drop windowPartition) / D8 (declared deviations, none today) per table; S3_VECTORS V1 (Phase 8
  embeddings) - V6; S3_ANALYTICS S1-S4. N11 states that PUBLISHED_IN, RESOLVES_TO, DERIVED_FROM and
  SUPPORTED_BY are not exported as edge tables (no ID is invented).
- `status`: handoffStatus DESCRIBED, loadStatus NOT_LOADED, NOT_CONVERTED, UNVERIFIED (the only
  values; DESCRIBED means self-consistent and consistent with the bound export, nothing more).
- `provenance`: step `spark.consumer-handoff`, stepVersion `spark-consumer-handoff-v1`,
  inputRunIds = [the export run ID]. Core forbids a run being its own input, so the describing
  step's run ID is NOT the export run ID: by default it is derived deterministically from the
  export-manifest SHA-256 (`ConsumerHandoff.describingRunId`, UUIDv4 layout), so identical
  manifest bytes give byte-identical descriptors.
- **When written.** By the entry point after `Export.run` (whose `crossCheck` re-verified the side
  files) and only when the run's gate PASSED: the export manifest is read back, compared with the
  manifest just built, the four descriptors are built (core `assemble` = validate + crossCheck,
  fail closed), written, read back, decoded with the core codec and cross-checked again. A
  gate-failed run writes none (run summary `consumerHandoff.status` = "NOT_WRITTEN: gate failed").
- **Standalone (`RunConsumerHandoff --export-dir DIR --out DIR [--run-id ID]`).** Over an existing
  export directory (for example an archived export), without Spark: re-verifies the checksum side
  files (core `checkChecksumListing` and `checkChecksumFile` on the bytes read back), then writes
  the same descriptors under `--out` (exit 0; 3 on any verification finding, nothing written; 2
  usage). The data files are bound through the side files' file-set digests; they are not
  re-hashed by this step. Whether descriptors for the archived J2 export may be produced this way
  is a human decision; it has not been run on J2.
- **Phase 7 owns** every conversion and every load; nothing here converts, uploads or loads.
- **Tests.** `ConsumerHandoffSuite` (membership and overlap, endpoints, discriminator, requirement
  presence, SHA-256 binding, determinism given identical manifest bytes, the standalone entry point
  and a tampered side file, a gate-failed run writes none, path-pairs digest); core
  `ConsumerHandoffSuite` (domain-engineer) covers the contract rules.

#### File enumeration and S3 renames (design decision, HA6; review round 4, finding 4; HA7)

No S3 behaviour is implemented or claimed here and no AWS call was made. Statements about S3 or
S3A below are design inputs labelled UNVERIFIED unless marked "official AWS documentation" (read
2026-11-13; for the Phase 6 evidence records, `docs/agent-runs/phase-06`, human-owned, to be
recorded at the human gate). J2: EMR Serverless at M17R 59df25f0, 1 window, REAL_SAMPLE;
historical evidence only; does not cover repair-01 code. Its S3 behaviour was not re-examined for
this section.

- **Today (implemented, local; RUN-WIDE bound since c4, review round 5 finding 3).** Each
  `Checksums.list`/`listAll` call walks Hadoop's `FileSystem.listFiles(dir, recursive = true)`
  iterator on the driver and keeps (path, size, modification time) per retained file. Every
  retained entry of the WHOLE run is first reserved in ONE `ListingBudget` created per run by the
  entry point (`ListingBudget.forRun()`, `Checksums.MaxDriverListedFiles = 100000` entries): the
  input datasets and the stat'ed parent manifests, every output table, the produced `_checksums`
  side files, the present-file listing of `_checksums/` and the re-stat'ed listed side files all
  charge the same budget (`Export.run` receives the entry point's budget; with `--er-link-run` the
  projection datasets, its manifest and the source-work dataset are charged too). A reservation happens
  BEFORE the entry is retained, so crossing the bound fails the run immediately with an explicit
  error naming the listing site and the entries already retained, before more driver memory is
  allocated (never a silent truncation). Reservations are not returned: the count is the
  cumulative number of entries retained during the run, an upper bound on what the driver holds
  at any moment (including `Export.run`'s per-table listings, which are kept until hashing, and
  the `Checksums.toHashFrame` local relations built from them). Files skipped by `list` (hidden,
  metadata, not accepted) are not retained and not charged. The run total is recorded as the
  metric fact `listing.driverRetainedEntries`. **This is a fail-closed SAFETY limit, not a
  scalability claim:** the value comes from an estimate of roughly 0.5-1 KiB of driver memory per
  entry (about 50-100 MiB at the bound against the 1536 MiB fork heap); it is NOT calibrated or
  measured, and nothing here shows that a run near the bound fits or performs. **Scope (review
  round 6, finding 2):** the budget counts module-retained metadata ONLY. Spark's internal file
  index is outside it: `Inputs.load` (`spark.read.text` over each input dataset),
  `Export.withRowCounts` (`spark.read.parquet` over each written table) and
  `Checksums.readBackSummaries` (`spark.read.text` over the listed side files) let Spark list and
  cache file statuses on the driver (`InMemoryFileIndex`, `listStatus`) without charging the
  budget, and transient listing allocations (Hadoop iterator pages, `FileStatus` objects before
  they are reduced to an entry, the local relations built from the entries) are not counted
  either. The budget is therefore NOT a complete driver-memory bound (L10). `Export.run` has no
  default budget since c5 (finding 4): every caller passes the run's budget explicitly. Tested:
  `BoundedStreamsSuite` "listing bound" (three listings that each fit alone, whose combined total
  exceeds the budget, fail on the listing that crosses it). At x4 with `--rows-per-file 20000`
  the run lists 82 data files.
- **Designed successor (NOT implemented): distributed listing.** (1) The driver lists only the
  table directory and its `windowPartition=*` children with non-recursive `listStatus` (O(windows)
  entries, bounded by the window count of the run). (2) Those directory paths become a small
  Dataset; executors list the files of each directory with a non-recursive `listFiles` iterator,
  streaming, and emit (abs, rel, table, partValue, size, mtime) rows straight into the existing
  executor hash input (`FileHashFn`), so no per-file row is held on the driver and no listing
  enters a plan. (3) File counts per table and partition then come from the existing distributed
  summaries. Selection rule: the driver path stays for input datasets and the `_checksums` side
  files while they are under the bound; data tables switch to the distributed path when it exists.
  Paging: S3A listings are paged object-store LIST calls consumed through the same iterator
  (page size and request costs UNVERIFIED here); memory is governed by what the caller keeps,
  which the run-wide bound or the distributed path caps.
- **Side files without a rename (decision; option b IMPLEMENTED in c4).** Options considered:
  (a) c3 and earlier (i09-i11): Spark text writer + one `.txt` -> `.jsonl` rename per side file
  (<= 4096 renames); locally a metadata rename; on S3 a non-atomic copy + delete per object
  (UNVERIFIED cost), interrupted runs may leave both names. REMOVED in c4.
  (b) IMPLEMENTED (c4, HA7, after the core contract change SPEC-P6-SCALE-V2 4.4.1 by
  domain-engineer): the side files keep the names the Spark committer produces
  (`part-<NNNNN>-<uuid>-c000.txt`, content still JSON Lines, one file-checksum-v1 per line); the
  names are enumerated, checked with core `checksumFileNameError` and recorded verbatim in
  `checksumFiles`; consumers read exactly the listed paths and check them with
  `checkChecksumFile` and `checkChecksumListing`. On EMR the EMRFS S3-optimized committer writes
  multipart uploads without a rename (official AWS documentation); not tested by this module's
  tests (J2, at M17R, is historical evidence only and does not cover repair-01 code).
  (c) REJECTED: executors creating final-name files directly with `FileSystem.create` (no task
  commit protocol; retried or speculative tasks could leave duplicate or partial files).
- **Verified locally vs needing a future S3 test.** Locally verified (file://): the run-wide
  listing bound and its fail-closed error; the writer's names kept with no renamed copy
  (`ScaleV2Suite` "side files keep the writer's names", `EndToEndSuite` file evidence); the name
  check failing closed; read-back SHA-256 of the listed files; the listing, per-file and summary
  cross-checks. Needs a future bounded S3 test (requires O2 and explicit human authorization; none
  run): listings above one LIST page; committer output names and leftovers on S3; read-back GET
  cost per file; committer choice (EMRFS `s3://` vs S3A); the labelled CRC64NVME cross-check.

### Entry point: `scholarchain.spark.RunCollaborationAnalysis`

- **Arguments.** See the scaladoc. Every analysis parameter is required (no defaults), with one
  exception: `--community-algorithm` is optional and defaults to label-propagation-v1 (absent and
  `label-propagation-v1` are the same run, with the same parameters and no
  `spark.community.algorithm` key); `label-propagation-v2` selects v2; any other value is a usage
  error (exit 2). label-propagation-v2 stays opt-in and v1 the default; integration runs of
  record pass `--community-algorithm label-propagation-v2` explicitly.
- **Session.** Local deployment (the default: no `--deployment`, or `--deployment local`): the
  master comes from `--master`, else `spark.master` (configuration), else `local[2]`. Only
  `local`, `local[N]`, `local[*]` and `local[N,F]` are accepted (D8); any other master is refused
  with exit 2. The UI is off unless configured. With `--deployment emr-serverless` the master is
  the one EMR Serverless supplies (D8 amendment A1; section "Deployment: local (default) and EMR
  Serverless").
- **Session settings (`RunCollaborationAnalysis.configureSession`).** Before any input is read the
  entry point applies, to the session it runs on (created or reused): no implicit broadcast joins
  (`spark.sql.autoBroadcastJoinThreshold=-1`) and the bounded plan strings
  (`spark.sql.maxPlanStringLength=262144`, `StatusRetention.boundPlanStrings`), each unless the
  key is a system property. The decision reads a system-property lookup (`main` uses the JVM
  system properties); it does not depend on the `-D` the sbt build supplies to the test fork
  (review round 5, finding 4). Tested: `EndToEndSuite` "entry point ... WITHOUT the sbt-supplied
  system property" runs the real entry point with an empty lookup on an uncapped session and
  asserts the cap afterwards (it fails if the `configureSession` call is removed); with the key
  as a property the value is respected.
- **Code identity.** `--code-revision` and `--tree-state` are caller-attested (recorded as
  `spark.codeRevisionSource=attested-by-caller`).
  - The optional `--code-inventory-sha256` (a caller-attested digest of the candidate inventory)
    is recorded as `spark.codeInventorySha256` with `spark.codeInventorySource`.
  - Without it, the run records `not-supplied` and `none`.
- **Lineage checks.**
  - Each ER run must name a NON-EMPTY parent list inside the given Phase 4 runs, and the derive run
    must descend from the ingest run. Anything else is exit 3.
  - Only the ER WORK run's manifest is read, for lineage and its run ID. None of its datasets are
    consumed (work clusters are ER-private).
  - With `--er-link-run DIR` (absolute; otherwise exit 2): the projection manifest must name
    exactly the ER researcher and work runs as parents and declare work-link-v1 and
    source-ref-membership-v1, and its rows must agree with the run's inputs (section 1c);
    anything else is exit 3, before any output.
- **DBLP extraction route.** The ingest run must hold exactly one complete route,
  `jobs/dblp-sparql-extract` or `jobs/dblp-xml-extract` (section "0. Inputs: DBLP extraction
  route"). Both, neither or an incomplete route is exit 3, before any input is listed and before
  any output.
- **Optional sizing and evidence parameters.** `--rows-per-file R` (R >= 1; absent = the legacy
  layout, key not recorded) and `--edge-evidence-representative-limit K` (1..32, default 8, always
  recorded) map to the optional core `SparkRunParameters` keys `spark.rowsPerFile` and
  `spark.edgeEvidenceRepresentativeLimit` (SPEC section 8, Q1).
- **Optional community algorithm.** `--community-algorithm label-propagation-v2` maps to
  `LabelPropagationParameters.algorithm = Some(V2)` and so to the core key
  `spark.community.algorithm = label-propagation-v2` (written by core
  `SparkRunParameters.toParameters`, so the configHash differs from a v1 run); absent or
  `label-propagation-v1` maps to None and no key.
- **Before any output.** Inputs are hashed (executor read-back, below) and decoded; any rejected
  input line is exit 3.
- **Input-set label correction (finding F-A).** Each input dataset's `DatasetInput.checksum` is
  now `file-set-sha256-v1:<hex>` (core `DatasetInputChecksum.fileSet`) over (path relative to the
  dataset directory, size, SHA-256 of the file bytes read back by an executor). In i01-i08 the
  value labelled `sha256:` was the composite `digest("spark-input-set-v1", basename, fileHash,
  ...)`, not the SHA-256 of any file; those recorded values keep their historical meaning and are
  not reinterpreted or rewritten. `_manifest/input-files.sha256` lists the read-back SHA-256 of
  every input file and of the four parent manifests (one row per file reaches the driver).
- **Run manifest.** Validated with core `SparkRunParameters.validateManifest`, then written. It
  declares every table version plus export-manifest-v2 and file-checksum-v1, and records
  `spark.logicalContentDigestVersion`, `spark.inputChecksumAlgorithm`,
  `spark.fileChecksumSource=executor-readback-sha256` and `spark.rowsPerFileLayout`. The
  enrichment schema versions (venue-v1, institution-v1, topic-v1) are listed in the parameter
  `spark.enrichmentOutputSchemaVersions`, because core's `OutputSchemaVersions` does not accept
  them (ROUTE-TO 1). The core key `spark.community.algorithm` is present only for
  label-propagation-v2 runs (v1 parameter maps are unchanged).
- **Exit codes.**
  - 0: every gate passed;
  - 2: usage (including an unknown `--community-algorithm` or `--deployment` value and every
    emr-serverless argument rule), a non-local master in a local run, or a local effective master
    in an emr-serverless run;
  - 3: input defect;
  - 4: outputs written but the gate FAILED (any integrity violation, a reconciliation status other
    than RECONCILED, rejected rows). Capped windows (`EXPANSION_CAP_INCOMPLETE`), unconverged
    components, k-core or path statistics (`UNCONVERGED_OUTPUT`) and community windows that ended
    CAP_REACHED or CYCLE_DETECTED (`COMMUNITY_UNCONVERGED`) are integrity violations; a
    label-propagation-v2 window that ends CAP_REACHED is exit 4;
  - 1: unexpected error, including a label-propagation-v2 pre-pass failure and a
    label-propagation-v2 CYCLE_DETECTED (rule 2' invariant failure), both before export.
- **Gate reasons** (exact text, in this order):
  1. one reason per integrity violation code with at least one row, ascending by the code's wire
     name (plain string order): `integrity violation <CODE>: <rows> rows, <occurrences>
     occurrences`, where rows is the row count (after aggregation of identical keys) and
     occurrences the sum of `count`. The summary is one groupBy(code, cause) aggregate over the
     written table, summed per code; no violation row is collected;
  2. when the status is not RECONCILED: `pair reconciliation UNEXPLAINED_DIFFERENCE:
     onlyInCandidates=<n>, onlyInCanonical=<n>, unexplainedRepeatedCandidates=<n>,
     danglingCandidates=<n>`;
  3. last: `rows rejected by core validation`.
- **Reporting.** graphCompleteness is printed per window and recorded in run-summary.json. The
  summary also records `reconciliation` (distinctPairSetsEqual, the onlyIn* counts,
  unexplainedRepeatedCandidates, danglingCandidates, duplicateWorkLine),
  `integrityViolationsByCode` (code, rows, occurrences), in the order of the gate reasons, and
  `integrityViolationsByCause` (code, cause, rows, occurrences), ascending by (code, cause). Per
  table it records rows, rejected, files, fileSetDigest, logicalContentDigestVersion and
  logicalContentDigest (schema `spark-run-summary-v3` since repair-01, module-local; v3 adds the
  per-window component structure fields of job 4, `topicSummaries` and `consumerHandoff` (status,
  exportManifestSha256, files with consumer, path, SHA-256 and table count); every v2 field is
  kept).

### Deployment: local (default) and EMR Serverless (`--deployment`; D8 amendment A1, c17)

Status: implemented and unit-tested in c17. J2: EMR Serverless at M17R 59df25f0, 1 window,
REAL_SAMPLE; historical evidence only; does not cover repair-01 code. Uploads, AWS writes, job
submission and deployment each need their own human gate;
nothing in this module uploads, launches, sizes or submits anything.

- **D8 amendment A1 (human ruling HA63).** An explicit `--deployment emr-serverless` permits the
  managed, non-local master supplied by EMR Serverless, for the bounded EMR validation only.
  Everything else in D8 stands.
- **Local, the default (no `--deployment`, or `--deployment local`).** Unchanged: the same master
  decision and D8 refusals (a non-local master from `--master` or from the `spark.master`
  property is exit 2, with the same messages), `.master(...)` on the builder, the UI off unless
  configured, the same session settings, the same run-manifest parameter keys and values and the
  same configHash. `--deployment local` and no `--deployment` parse to the same arguments. Any
  other `--deployment` value is a usage error (exit 2).
- **emr-serverless argument rules.** Each violation is a usage error (exit 2) before any session
  exists:
  - `--master` is not accepted (any value, including a local one);
  - `--checkpoint-dir` is required (the `scholarchain.spark.checkpointDir` system-property fallback
    is local only), and so is `--code-inventory-sha256`;
  - every path argument (`--ingest-run`, `--derive-run`, `--er-researcher-run`, `--er-work-run`,
    `--er-link-run`, `--out`, `--checkpoint-dir`, `--path-pairs`) must be an absolute,
    scheme-qualified URI whose scheme is not `file`: `scheme://authority/path` with a non-empty
    path without empty, `.` or `..` segments, no `%` escape, no query and no fragment
    (`Deployment.remoteUri`). One trailing `/` is removed before the check and the value is used
    without it (`s3://b/x/` becomes `s3://b/x`);
  - `--application-artifact-sha256 HEX64` (optional; 64 lowercase hex, optionally
    `sha256:`-prefixed) is accepted only here; in a local run it is a usage error;
  - a `spark.master` property naming a local master is refused before the session is built.
- **emr-serverless session.** Built without `.master(...)`, with the same appName, Parquet `zstd`
  compression and `StatusRetention` status-store bounds as a local run, and the same
  `configureSession` settings (plan-string cap, no implicit broadcast); the UI is left as
  configured. After `getOrCreate` the effective `sparkContext.master` is checked: a local master
  (`local`, `local[...]`, `local-cluster[...]`) is refused with exit 2 before any input is read
  (`RunCollaborationAnalysis.emrEffectiveMaster`). A session that cannot be created is exit 1.
  The pure decision before any session is `RunCollaborationAnalysis.deploymentMaster`.
- **emr-serverless run manifest.** Three keys, absent from local runs: `spark.deployment =
  emr-serverless`, `spark.applicationId` (the Spark application ID) and
  `spark.applicationArtifactSha256` (`sha256:<hex>` as attested by the caller, else
  `not-supplied`). `spark.master` records the effective master. Like `spark.master` and
  `spark.sparkVersion`, none of the three keys is part of the configHash
  (`RunCollaborationAnalysis.ConfigHashExcludedKeys`): an EMR run and a local run with the same
  analysis parameters and code identity have the same configHash.
- **Exit code in the driver log.** In emr-serverless mode only, the run writes a stderr line
  `scholarchain-exit-code N` (N = 0, 1, 2, 3 or 4, as in "Exit codes"), also after a usage error,
  so that the exact exit code is recorded in the driver log independently of how the service
  reports the job state (the service's reporting of exit codes is UNVERIFIED). It is not
  necessarily the last stderr line: Spark shutdown logging may follow it. Local runs print no such
  line.
- **Tests (c17).** `DeploymentSuite` (no session): the argument rules; the master decisions; the
  local D8 regression through `run` with `spark.master = yarn`; the run-manifest parameters of a
  pre-c17 local run of record reproduced key for key, with its recorded configHash; the EMR keys.
  `DeploymentRunSuite`: an emr-serverless run on the local test session is refused with exit 2
  and the session is kept; a guard that a local run whose every path uses a non-file Hadoop scheme
  (a `RawLocalFileSystem` registered as `sctest:`) succeeds with the logical contents of a
  plain-path run. That guard most likely passes before c17 as well.

#### Recommended bounded job configuration (proposal; UNVERIFIED on EMR)

For the one bounded EMR Serverless validation run of job 1 (Spark properties, for example as
`--conf` entries of `sparkSubmitParameters`):

| Setting | Value |
|---|---|
| executors | 2, fixed: `spark.executor.instances=2`, `spark.dynamicAllocation.enabled=false` |
| cores | `spark.executor.cores=4`, `spark.driver.cores=4` |
| memory | `spark.driver.memory=12g`, `spark.executor.memory=12g` |
| partitions | `spark.sql.shuffle.partitions=8`, `spark.default.parallelism=8` |
| time zone | `spark.sql.session.timeZone=UTC` |
| codec | `spark.io.compression.codec=zstd` (Parquet `zstd` is set by the entry point) |
| catalog | `spark.sql.catalogImplementation=in-memory` (no Hive or Glue metastore is used) |
| Java | 17 (the module is compiled with `-release 17`). Target release `emr-spark-8.1.0`. `scripts/run-bounded-pipeline.sh` sets `spark.emr-serverless.driverEnv.JAVA_HOME` and `spark.executorEnv.JAVA_HOME` to `/usr/lib/jvm/java-17-amazon-corretto.x86_64/`; UNVERIFIED on a real run |
| job argument | `--checkpoint-interval 4` |

Never pass `--master`, and never set `spark.master` to a local value: both are refused.

#### Upload rule

Inputs are uploaded as plain byte copies of the files of each run directory: the same relative
keys and the same bytes, with no transformation, recompression or re-encoding. The run's input
file-set digests (`file-set-sha256-v1`, path relative to the dataset directory) and parent
manifests are then those of the local runs. No folder-marker objects are created (no zero-byte
keys ending in `/`, no `_$folder$` objects): every listed object must be a real input file. The
output and checkpoint prefixes must be new or empty.

#### Job 1 `entryPointArguments` on the Phase 4 inputs

Reconstructed from the run manifest of the pre-c17 local label-propagation-v2 run of record on the
Phase 4 real sample (c15; configHash
`sha256:fc60b739345e7817168515443ddb7cb542307892860a033359f9de736cc53847`). The arguments are
given in the job-args file form that `scripts/run-bounded-pipeline.sh` (infra-engineer; human-only
execution) reads: one argument per line, no blank lines, no CR, the two-line form (option line,
then value line) for `--run-id`, `--out`, `--checkpoint-dir` and `--path-pairs`.

Run-id convention:

- `${RUN_ID}` is the infra run id (`p6emr-<UTC>-<8hex>`), generated by the script. It is only the
  S3 namespace. The script replaces `${BUCKET}` and `${RUN_ID}` literally (nothing is evaluated);
  any other `${...}` is refused.
- The Spark `--run-id` is a literal `run-<uuid4>` written in the args file (the script requires it
  and refuses any other form). Below it is shown as `run-<uuid4>`; replace it with the chosen
  value before submission.
- `<code-revision>`: the 40-hex commit of the uploaded build; `<inventory-sha256>`: its inventory
  digest. Replace both literally.
- No `--deployment` and no `--application-artifact-sha256` line: the script refuses them in the
  file and appends `--deployment emr-serverless --application-artifact-sha256 <jar-sha256>`
  itself.
- Every `s3://` argument must be one of: an input under `s3://${BUCKET}/inputs/${RUN_ID}/` whose
  first segment exists in the uploaded inputs directory, exactly
  `s3://${BUCKET}/inputs/${RUN_ID}/params/path-pairs.txt` after `--path-pairs`, exactly
  `s3://${BUCKET}/outputs/${RUN_ID}` after `--out`, exactly `s3://${BUCKET}/checkpoints/${RUN_ID}`
  after `--checkpoint-dir`.

Each input prefix `s3://${BUCKET}/inputs/${RUN_ID}/<phase-run-id>` holds the byte copy of the run
directory with that run ID (its `_manifest/run-manifest.json` and its datasets):

| Argument | Input directory |
|---|---|
| `--ingest-run` | Phase 4 ingest run `run-fe8e4bec-fd97-44d4-9aa2-f3c7561bcb67` (snapshot `dblp-sparql-kdd2023`, route `jobs/dblp-sparql-extract`) |
| `--derive-run` | Phase 4 derive run `run-472320db-3766-494f-a767-804fb8478f0b` |
| `--er-researcher-run` | ER researcher run `run-2cfe9ca2-ea6a-4c49-92df-406560d75028` |
| `--er-work-run` | ER work run `run-37a1ac8b-d0f7-4fe8-982b-821965de1f97` |
| `--er-link-run` | ER projection run `run-858f8e47-afad-49eb-9f4c-f99d32c3a153` |
| `--path-pairs` | `params/path-pairs.txt`: the two-pair file of the run of record (`spark.pathPairs=2`, `spark.pathPairsDigest=a671c336f5e419c7d192b0d9cc1a73c5f67e9166ab26e5d235c1cf7d0ae87e35`) |

Job-args file (each line is one argument):

```text
--ingest-run
s3://${BUCKET}/inputs/${RUN_ID}/run-fe8e4bec-fd97-44d4-9aa2-f3c7561bcb67
--derive-run
s3://${BUCKET}/inputs/${RUN_ID}/run-472320db-3766-494f-a767-804fb8478f0b
--er-researcher-run
s3://${BUCKET}/inputs/${RUN_ID}/run-2cfe9ca2-ea6a-4c49-92df-406560d75028
--er-work-run
s3://${BUCKET}/inputs/${RUN_ID}/run-37a1ac8b-d0f7-4fe8-982b-821965de1f97
--er-link-run
s3://${BUCKET}/inputs/${RUN_ID}/run-858f8e47-afad-49eb-9f4c-f99d32c3a153
--path-pairs
s3://${BUCKET}/inputs/${RUN_ID}/params/path-pairs.txt
--out
s3://${BUCKET}/outputs/${RUN_ID}
--checkpoint-dir
s3://${BUCKET}/checkpoints/${RUN_ID}
--checkpoint-interval
4
--run-id
run-<uuid4>
--code-revision
<code-revision>
--tree-state
clean
--code-inventory-sha256
<inventory-sha256>
--windows
all known years=2023-2023
--max-pair-expansion-team-size
500
--representative-work-limit
3
--maximum-team-representative-limit
3
--component-iteration-cap
50
--kcore-iteration-cap
50
--community-self-weight
1
--community-iteration-cap
50
--community-cycle-lookback
4
--path-max-depth
6
--path-sample-size
10
--path-sample-seed
42
--effective-diameter-percentile
0.9
--exact-path-max-scope-size
100
--data-scope
REAL_SAMPLE
--scratch-candidate
true
--community-algorithm
label-propagation-v2
```

Output layout of such a run (from the code; `--out` is `s3://${BUCKET}/outputs/${RUN_ID}` and
`--run-id` is `run-<uuid4>`):

- the run-level files sit directly under the `--out` prefix `outputs/${RUN_ID}/`:
  `_manifest/run-manifest.json` and `_manifest/input-files.sha256` (written before any output),
  `export-manifest.json` (written last by the export step), `run-summary.json` and
  `_metrics/run-metrics.json`;
- the tables and the checksum side files sit under the run root
  `outputs/${RUN_ID}/run_id=run-<uuid4>/` (`<table>/[windowPartition=.../]part-*.zstd.parquet`
  and `_checksums/`);
- reliable checkpoints go to `checkpoints/${RUN_ID}/spark-analysis-run-<uuid4>/`, a directory the
  run owns (it must not exist beforehand) and deletes when the run ends, success or failure
  (best effort; the delete result is not checked).

Notes:

- `--windows` is one line (the args file is not shell-parsed; no quoting).
- Not passed: `--master` (refused); `--rows-per-file` (absent in the run of record: legacy
  layout); `--edge-evidence-representative-limit` (default 8, as recorded); `--created-at` (the
  run's own clock).
- `--checkpoint-interval 4` is the default, written explicitly.
- The analysis parameters equal those of the run of record. Its configHash can still differ from
  the recorded one, but only through the hashed code-identity keys (`spark.treeState`,
  `spark.codeInventorySha256`; the run of record attested `dirty` and its own inventory). The
  deployment keys never change it.
- The J2 EMR outputs (M17R) were compared logically with local references on the same inputs
  according to the Phase 6 evidence records (historical; 35 tables at M17R). That comparison does
  not cover repair-01 code and has not been repeated for it.

## Proposed changes for other owners (not implemented here)

1. ROUTE-TO domain-engineer: add ColumnSchema descriptors for venue-v1, institution-v1 and topic-v1
   (`EnrichmentSchemas` derives them locally with the core derivation). Add those versions to
   `SparkRunParameters.OutputSchemaVersions` so the run manifest can declare them.
2. DONE in c2: the mergeable logical-content-v2 digest (core SPEC-P6-SCALE-V2) replaces the
   single-task v1 digest in new runs.
3. ROUTE-TO domain-engineer: optionally, a core pointer formula registry for the supportRef
   pointers above (today they are documented here only), and an `IntegrityViolationCode` for
   conflicting duplicate canonical-researcher lines (today an input defect, exit 3).
4. DONE in c5 (HA8): core work-link-v1 / source-ref-membership-v1 (domain-engineer), the ER
   projection (entity-resolution-engineer) and the Spark consumers (section 1c). Work-level topics
   still have no source (1c (c)).

## Known limitations

- L1 (resolved in c2): no single-task digest remains. Logical contents use logical-content-v2
  (bucketed, distributed); LPA decisions use exact distributed mismatch counts with a bounded
  per-node history. A heavily duplicated row is one (hash, multiplicity) pair; the 12-bit bucket
  prefix of distinct rows can be targeted by crafted rows, which affects load balance only.
  Since c3 (review round 4, finding 2) the executor bucket stream (`BucketStreamFn`) yields each
  (group, bucket) row as soon as the bucket ends, holding one bucket builder and one look-ahead
  row, instead of buffering every output row of a partition; results are unchanged.
- L9 (c3 PARTIAL; WIRED in c4 under HA7; review round 4 finding 3, round 5 findings 1 and 6):
  graph-edge-v2 representatives (`Enrichment.edgesV2`) and their invariant
  (`Invariants.edgeEvidence`) use `jobs.SmallestK` instead of a `row_number` window per edge. In
  c3 the edit of `Enrichment.scala` was denied by the permission system (B17) and not retried
  through another channel; HA7 explicitly authorized the wiring with Write/Edit. SmallestK: (0)
  the (edge, evidence) pairs are hash-partitioned by (edgeId, evidenceId) into
  `spark.sql.shuffle.partitions` partitions, so a hub edge's evidence is spread over all of them
  even when the input holds every row of the edge in one partition (review r5 finding 6), and
  equal pairs land together; (1) partial top-K per (edge, spread partition) with Spark's spillable
  sort; (2) an exact merge of at most K x partitions rows per edge, core code-point order
  re-checked, duplicates removed. Edges whose evidence IDs are all null keep an empty array, as
  before. The side table, `evidenceCount` and `evidenceSetDigest` are computed exactly as before the SmallestK change.
  For the invariant (per-row K) the 32 = MaxRepresentativeLimit smallest IDs per edge are computed
  and sliced to each row's K; a row whose K is null or outside 1..32 cannot be verified with 32
  values and is always reported (`invariants.edge-evidence-representatives`; the core codec
  rejects it too), never treated as 32. Tested: `BoundedStreamsSuite` (brute force for 1, 2, 7,
  16 and 64 spread partitions, duplicates, empty input, a hub co-located in one input partition and
  spread over all 8 spread partitions) and `ScaleV2Suite` (a 3000-evidence hub edge in one input
  partition: representatives equal brute force for 1, 3 and 16 shuffle partitions and K = 1, 8,
  32, count and digest equal the core values, invariants clean; K = 33, 40 and 0 reported). Still
  unmeasured: the per-task cost at much larger per-edge evidence (the merge reads at most
  K x partitions rows per edge).
- L2 (resolved in c2): input and output file SHA-256 are computed on the executors from bytes read
  back from storage; the driver holds only the listing and one summary row per group (one row per
  input file for `input-files.sha256`).
- L7: the module-local measurement listener is best-effort with respect to late listener-bus
  events; measurements are observations of one JVM and machine and imply no thresholds.
- L8: with `--rows-per-file`, hash buckets are uneven: a window may have more than
  ceil(rows_w / R) files (never a file above R rows). Exactly ceil(rows_w / R) files would need a
  range-based layout; not implemented.
- L3: decision links follow the core `resolveCounterpart`/`roleFor` rules over public ER outputs,
  not ER's private `joinedBy`. The role is decided by this run's resolution lookup, never by an
  identifier prefix. An ACCEPTED decision whose counterpart is a well-formed reference the lookup
  cannot map to a researcher (for example an `orcid-record:` or other source reference, a
  non-issued ResearcherId, or an unresolved or ambiguous DBLP mention) is
  ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE, never JOINED. An ACCEPTED decision whose counterpart is
  an issued `orcid:` ResearcherId that the lookup resolves to the mention's own researcher IS
  JOINED. ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE links whose counterpart is a DBLP mention are
  also counted separately (`acceptedLinksCounterpartUnresolvedMention`). Since c5, with
  `--er-link-run`, a source-author / orcid-record counterpart resolves through its core
  source-ref-membership-v1 row (core `CounterpartLookup.of`; section 1c), so such an ACCEPTED
  decision is JOINED when the membership researcher is the mention's researcher and
  NOT_JOINED_DIFFERENT_RESEARCHER (no link) when it is another; ER's private cluster-member shapes
  are still never read.
- L6 (corrected in c5, review round 6 finding 1): struct columns are rebuilt by field name in
  `SparkSchemas.conform` (review F10), so a struct built in another field order cannot be
  mis-assigned; since c4 a column already of the target type is selected WITHOUT an alias. The
  earlier text did not mention that `conform`'s pass-through aliases, together with `Common.cut`,
  broke cached-frame reuse with adaptive execution OFF and sort-merge joins (`key not found` in
  `InMemoryRelation.withOutput`): a defect present in every Phase 6 revision before c4, latent
  because AQE is on by default, and fixed in c4 (see "Adaptive execution (AQE) and broadcast").
  Guarded by `CutOrderingSuite` and the end-to-end `AqeOffEndToEndSuite`. Residual: Spark logs
  harmless `LogicalRDD` output-mismatch warnings for nullability-only casts (root cause in Spark's
  `LogicalRDD.fromDataset`, avoided, not patched).
- L10 (c5, review round 6 finding 2): the run-wide `ListingBudget` covers ONLY the file metadata
  this module retains (`Checksums.list` / `listAll` entries and stat'ed single files). It does NOT
  bound Spark's own driver-side file index (`spark.read.text` in `Inputs.load`,
  `spark.read.parquet` in `Export.withRowCounts`, `spark.read.text` in
  `Checksums.readBackSummaries`, the `InMemoryFileIndex` / `listStatus` work Spark does for them)
  nor every transient allocation of a listing (iterator pages, `FileStatus` objects, the local
  relations built from the entries). It is a fail-closed safety limit on module-retained metadata,
  NOT a complete driver-memory bound.
- L4: the real sample (15 disjoint cliques, one year) cannot show temporal change, bridging or
  community structure (D4). Those behaviours are shown on SYNTHETIC fixtures only.
- L5: Parquet nullability is relaxed (Spark refuses non-null casts). Logical nullability is
  enforced by the core codec check and published in the manifest.
- L11 (label-propagation-v2): convergence within the iteration cap is not promised (guaranteed
  only if floor(W / ceil(s)) + 1 <= iterationCap; an ID-ordered unit path of n nodes needs n
  rounds). A v2 run may end CAP_REACHED, which fails the gate (exit 4) as before; nothing is
  retried or tuned. The number of rounds on real windows is unknown until measured. The optional
  RunScope.release, bounded RunMetrics stage records and per-window mismatch vectors were not
  implemented (deferred). The SPEC-P6-LPA-V2 section 6 S11 change is implemented in c15: the
  opt-in `tests/spark` RealSampleVerificationSuite S11 (test-engineer) reads
  `spark.community.algorithm`, checks label-propagation-v2 runs against test-engineer's
  independent v2 reference, and fails on an unknown value. That suite is compiled but not
  executed in c15 (opt-in; no real-sample run). Membership, bridge and cross-community rows alone,
  without the same run's community table or run manifest, cannot tell v1 from v2.
- L12 (repair-01): (a) review minor 9 (`Reconciliation` joins mentions by mentionId only, so a
  cross-work mention would be classified onlyInCandidates) is DEFERRED, not fixed. (b) The
  consumer-handoff describing run ID is derived from the export-manifest SHA-256 (core forbids the
  export run being its own input); it is not a separately launched run. (c) `RunConsumerHandoff`
  re-verifies the checksum side files but does not re-hash the data files. (d) The structure
  tables, community and path summaries and descriptors are tested on SYNTHETIC fixtures only; no
  real-sample or EMR run covers repair-01 code. (e) Bridge-measure limitations are stated in job 7.
  (f) researcher_structure_change rows grow with sum over pairs of |N|, quadratic in the number of
  windows with distinct start years.
