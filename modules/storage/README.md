# modules/storage

Loaders and adapters for S3, Amazon Neptune, DynamoDB and S3 Vectors (owner: storage-engineer).
Depends on `core` only. **Nothing in this module has been run against an AWS service.** Every
statement below is about code that has run against in-memory stores, a local directory and the
module's own in-process emulators.

Related: `LIVE-INTEGRATION.md` (gated live suites: gates, what they write, bounds, cleanup).

## What a load does

`load.Loader` takes ONE verified load-exchange artifact (the Spark export, converted by the Spark
module; verified by `load.ExchangeReader`) and writes it step by step under the run ledger:

| Step (`storage.load.*`) | Writes | Store |
|---|---|---|
| `verify`, `run-manifest`, `archive` | ledger entry; the run manifest; the exchange, unchanged | DynamoDB, S3 reports, S3 curated |
| `neptune-csv` | graph validation, then the Gremlin CSV files and the bulk-load manifest | S3 graph |
| `metric-cache` (5 tables) | researcher metric rows | DynamoDB |
| `semantic-text` | one text object per chunk and their index | S3 semantic-context |
| `vector-input` | vector inputs (metadata, no text, no vector) and their manifest | S3 semantic-context |
| `vectors` (per index) | vectors: ONLY with an injected vector source, i.e. only in dry runs and tests | vector index |
| `neptune-submit` | the bulk-load submission journal: LIVE loads only | S3 graph, Neptune |
| `report` | the load report (JSON and text) | S3 reports |

Idempotency: every step has a content hash of its input, the loader version, the graph-model
fingerprint or metadata-mapping version, its options and `dryRun`. A step whose content already
succeeded is skipped (`SKIPPED_UNCHANGED`); objects are create-only; nothing is ever deleted or
overwritten.

`load.RunLoad` is the command line. It needs exactly one mode. `--dry-run`: every store is local
and nothing is sent anywhere. `--live`: the live adapters, and only behind every one of its gates
(below, and `LIVE-INTEGRATION.md`); it has never been run against AWS.

## The graph (`neptune.NeptuneGraphModel`)

Element IDs are the stable core IDs of the exported rows; `record` on an element is the exported
row, unchanged, with its provenance.

| Element | ID | Source |
|---|---|---|
| `Researcher`, `Work`, `AuthorMention`, `Venue`, `Institution`, `Topic` | the row's ID | the node tables |
| `CoauthorSupport` -`SUPPORTED_BY`-> `Work` | `coauthor-edge-support:<edgeId>\|<workId>`, `supported-by:<edgeId>\|<workId>` | `coauthor_edge_support` |
| `COAUTHORED_WITH` (one edge PER WINDOW, never folded) | the exported `edgeId` | `coauthored_with` |
| `AUTHORED`, `AFFILIATED_WITH`, `HAS_TOPIC` | the exported `edgeId` | the edge tables |
| `PUBLISHED_IN` | `published-in:<workId>` | derived from `work_node.venueId`, only where the venue row exists |
| `EdgeEvidence` | `graph-edge-evidence:<edgeId>\|<evidenceId>` | the evidence tables |
| **`MentionResolution` -`RESOLVES_TO`-> `Researcher`** | `mention-resolution:<mentionId>`, `resolves-to:<mentionId>` | `mention_resolution`, RESOLVED rows only |
| `GraphRun` (exactly one) | `graph-run:<graphRunId>` | the graph content id |

### RESOLVES_TO

Built ONLY from exported `mention_resolution` rows (the Phase 6 export is not changed). Each
RESOLVED row becomes one `MentionResolution` vertex and one `RESOLVES_TO` edge to its researcher.
Both carry `mentionId`, `workId`, `researcherId`, `identityStatus`, `identityConfidence`,
`matchDecisionCount`, `policyVersion` and `sourceExportRunId`; the vertex's `record` is the row
with its provenance. An UNRESOLVED row gets no element (its mention is an `AuthorMention` vertex).
Checks (all fail the graph stage): `resolves-to-endpoints`, `resolves-to-identity`,
`resolves-to-authored`, `resolves-to-decision-count`, `resolution-unresolved-mention-exists`,
`decision-link-mention-resolved` (`load.GraphValidator`). No read template reads these elements.

J5 export: 8,933 `MentionResolution` vertices, 8,933 `RESOLVES_TO` edges, 0 violations in every
check; 72,615 vertices and 126,375 edges in 15 CSV files.

> **Every J5 figure in this file is from a local dry run, dirty tree at 75fccfd, to be re-cited
> after adoption** (with the run id and raw-result path of a dry run from the committed tree). None
> is an AWS observation.

### DERIVED_FROM: NOT BUILT (explicit gap)

`mention_decision_link` is the only exported table that names match decisions. It holds LINK rows
(decision id, outcome, link role, counterpart reference; 95,388 rows in J5, 30,902 of them
JOINED), not `match-decision-v1` records: the decisions are an input of the Spark stage and are
not exported. No MatchDecision vertex is fabricated. The link rows are read to check
`matchDecisionCount`, archived unchanged, counted in the bulk-load manifest and the report
(`edgeLabelsNotBuilt`, `mentionResolution`), and not loaded. Reifying each link row as a vertex
with a `DERIVED_FROM` edge would be evidence-backed but is a separate human decision.

## Vector indexes and metadata

| Index (required name) | Fed by | Note |
|---|---|---|
| `researcher-profile-v1` | RESEARCHER_PROFILE texts | |
| `collaboration-community-v1` | COMMUNITY_PROFILE texts | |
| `collaboration-path-v1` | PATH_EXPLANATION texts | |
| `paper-abstract-v1` | **GENERATED WORK_SUMMARY texts. THESE ARE NOT ABSTRACTS.** | the export holds no abstract text. Every input carries `documentType = work-summary` in its filterable metadata (checked before the inputs are written); the manifest, the report and its limitations say so. Switch: `paperAbstractFromWorkSummary` |
| `topic-institution-summary-v1` | **NO SOURCE** | no topic or institution summary document exists in the export; `topicIds` is on 0 inputs (the topic tables are empty). Nothing is invented; the index stays empty |

**No embedding exists.** Real embedding generation is Phase 8. `SyntheticVectors`
(`SYNTHETIC-TEST-ONLY`) are functions of the text hash and mean nothing; they exist for dry runs
and tests. A live load takes no vector source at all: it writes the texts and the vector inputs
and records `NOT_EMBEDDED_PHASE_8`.

The text is never metadata: it is one S3 object per chunk (`textS3Uri`, `textHash`).

### Dataset identity, source version, data scope: three facts

| Fact | Value | Where it comes from | Where it is recorded |
|---|---|---|---|
| dataset identity | the Spark export run id | the summary row's `provenance.runId`, accepted only when it equals `sourceExportRunId` of the verified exchange manifest | vector metadata `sourceDataset` (filterable; `VectorFilters.source`), every vector-input line, the manifest |
| source version | the row's `sourceVersion` (an analysis version, e.g. `collab-metrics-v1`) | the summary row | vector metadata `sourceVersion` (filterable; `VectorFilters.sourceVersion`), every vector-input line, the manifest |
| data scope | the row's `dataScope` (`REAL_SAMPLE` is a scope, not a data set), which must be the scope of the verified exchange | the summary row | vector metadata `dataScope` (filterable; `VectorFilters.dataScope`), every vector-input line, the manifest |

The core record refuses a `sourceDataset` that is the name of a data scope. The exchange
establishes no data-set NAME and no source-system snapshot for summary rows. Snapshot labels exist
only in the provenance of `work_node` and `institution` rows (J5: `dblp-xml-2026-11-01`,
`openalex-api-by-dblp-doi-20261115`); the vector-input manifest reports them per table and
attributes them to no vector. All three fields count toward the CLASSIC 2 KB filterable budget: a
row that does not fit is rejected, never cut (J5: 0 rejected). The S3 Vectors adapter sends and
reads back all three as strings.

## The live load path

`Loader` can run with `dryRun = false` ONLY when its caller composed a `LiveLoad`
(`LoadOptions.live`). None of the composers has ever run against AWS:

- ONE entry point, `RunLoad --live`, behind independent gates. Each refuses before the exchange
  is read, before any request to S3, DynamoDB or Neptune, and before anything is written: the mode
  flag (exclusive with `--dry-run`); the environment variable
  `SCHOLARCHAIN_STORAGE_LIVE_LOAD=enabled`; `--config` with the layout, the DynamoDB tables,
  `neptune.iamAuth = true`, the loader role, the bulk-load prefix and a bare
  `*.neptune.amazonaws.com` endpoint; `--live-authorization`, a human-written file naming the
  exchange SHA-256, environment, region, graph bucket, Neptune endpoint, ledger table and a
  `notAfter` time; EXPLICIT runtime bounds `--max-duration-ms` and `--max-requests` (no default
  for a live run; the cap refuses, it never truncates); an explicit `--tree-state`, no
  `--synthetic-vectors`; and, last, credentials from the core chain (the one gate that may call a
  credential endpoint);
- test code: the gated `J5LiveLoadIT` (`LIVE-INTEGRATION.md`), which is the only test that would
  reach real services, and offline suites over fakes and emulators.

Gates in the loader itself, all before any write: a live part is present; the loader request is
complete (configured `neptune.bulkLoadS3Prefix` = the graph area, `neptune.loaderRoleArn`, the
region); no vector source; polling bounds in range. A dry run that carries a live part is refused.

After the other steps, `neptune-submit` works on the SUBMISSION JOURNAL of the GRAPH CONTENT on
the target cluster: create-only records

```
<graph prefix>runs/<graphRunId>/neptune/submission/cluster-<16 hex of the endpoint>/transition-<nnnn>.json
```

`graphRunId` is the graph content id (export run + exchange manifest hash; deterministic, of
`run-<uuid>` form, NOT a load run). The journal is therefore ONE per exchange and cluster, whatever
the load run and however the files were packaged: re-packaged files (other CSV options, another
loader version) find the earlier journal and obey it. Each record names the files it is about.
The bulk-load manifest stays `PREPARED_NOT_SUBMITTED` (it describes files); the journal and the
report's `bulkLoad` section carry the later states.

| Journal ends | What the next load does |
|---|---|
| (empty) | reads the `GraphRun` pointer; submits only when NO pointer is readable (see below). Records `SUBMIT_INTENT`, sends `POST /loader` ONCE, records `SUBMITTED`, `SUBMIT_REFUSED` or `SUBMIT_OUTCOME_UNKNOWN` |
| `SUBMITTED`, `IN_PROGRESS` | never submits; polls the recorded job (bounded) to `LOADED`, `LOAD_FAILED` or `LOAD_CANCELLED`; polls used up: `BULK_LOAD_STILL_RUNNING` |
| `LOADED` | never submits; checks that the cluster still serves the graph. `LOADED` from OTHER files of this graph content: `BULK_LOAD_LOADED_FROM_OTHER_FILES`, loading the new files too is a human decision |
| `LOAD_FAILED`, `LOAD_CANCELLED` | never submits by itself (rows loaded before the error stay in the cluster); `BulkLoadResume.Resubmit` is the human decision |
| `SUBMIT_INTENT`, `SUBMIT_OUTCOME_UNKNOWN` | never submits; a human looks at the cluster and chooses `Adopt(job id)` or `ConfirmNoJobStarted` |
| `SUBMIT_REFUSED`, `SUBMIT_ABANDONED` | submits again (no job exists) |

At most 3 submission attempts per graph content and cluster. A record another writer appended
first stops the run; a record of another graph content or cluster fails the step. Every outcome
other than `LOADED` with the pointer served is a soft failure: ledger entry FAILED, report written
(`COMPLETED_WITH_FAILED_STEPS`), and a NEW load run continues the SAME journal.

**What "empty cluster" means.** The loader submits only when the read of the `GraphRun` pointer
returns NO row. That is all it knows: a cluster that holds elements but no `GraphRun` vertex reads
as empty, and so would a read template that silently matches nothing on a real engine (the
templates have never been evaluated by one; an ERROR from the read does refuse the submission).
Preconditions the code cannot check: `NeptuneLiveIT` has passed on a scratch cluster first, and a
human names the cluster and knows it to be empty.

**Loader status words.** `LOAD_COMPLETED` is the only success. A `LOAD_*` word this client does
not know is recorded as `LOAD_FAILED` (fail-safe); the raw word is in the journal record
(`loaderStatus`, with a note) and in the report, so a human can decide what it means.

### Credentials that expire during a load, and how to resume

A J5 live load is sequential and long (about 92,000 requests, below). Every adapter asks the
credentials provider per request, so:

- **Static credentials in the process environment** (`AWS_ACCESS_KEY_ID`, ..., e.g. an exported
  role session) are NOT renewed inside a running JVM: the environment of a process does not
  change. When the session ends, the services answer "expired".
- **The container credentials endpoint** (used by the core chain only when no credentials are in
  the environment) IS renewed inside one JVM: the core provider refetches before expiry.
- An expired-credential answer (S3 `ExpiredToken`, DynamoDB `ExpiredTokenException`; Neptune's
  answer is UNVERIFIED, any 403 is treated alike) is an access error: not retried, never taken
  for "absent". The step in progress fails and the load ends as a FAILURE (exit 1). Because the
  same credentials sign the ledger and the report, the step's ledger entry normally stays
  `STARTED` and no report is written; nothing written says that the step or the load succeeded.

Resume procedure (tested against the emulators at every request position of a load):

1. Get fresh credentials. Keep the same exchange, configuration and authorization file.
2. Run the same command again, with the same `--load-run-id` or a new one, and a new `--out`.
   Steps that succeeded are skipped. The interrupted step is redone; what it already wrote is
   recognised as done, not as a conflict (objects are create-only with identical bytes; identical
   metric rows count as `skippedUnchanged`; identical artifact records are accepted).
3. The bulk load is never submitted twice. Expiry before the journal's `SUBMIT_INTENT`: nothing was
   submitted, the next run submits. Expiry between the intent and the recorded answer: the journal
   ends `SUBMIT_INTENT`, an unknown outcome; look at the cluster's loader jobs and run again with
   `--adopt-load-id <id>` (a job exists; a failure message of the first run names the id when it
   was received) or `--confirm-no-loader-job-started`. Expiry while polling: run again, the
   recorded job is polled.
4. `--resubmit-bulk-load` is the one option that loads content twice. On a journal that says
   `LOADED` from OTHER prepared files of the same graph content it submits again EVEN WHILE the
   `GraphRun` pointer is served, i.e. it loads the same graph content a second time. What the
   bulk loader does with ids that already exist is not documented (UNVERIFIED), so this is a human
   decision to take only on a scratch cluster.

Requests of a fresh J5 live load, computed with the per-step formula that
`CredentialExpirySuite` checks against the emulators (figures are counts from the local dry run,
not measurements against AWS; add one listing per absent-key probe if S3 answers 403):

| Step | S3 | DynamoDB | Neptune |
|---|---|---|---|
| verify, run-manifest | 2 | 10 | - |
| archive (24 objects) | 24 | 29 | - |
| neptune-csv (15 files + manifest) | 16 | 21 | - |
| metric-cache, 5 steps of 14,700 rows | - | 5 x 14,705 = 73,525 | - |
| semantic-text (18,153 texts + index) | 18,154 | 6 | - |
| vector-input (2 objects) | 2 | 7 | - |
| neptune-submit | about 7 | 4 | 3 + status polls |
| report | about 16 | 6 | - |
| **total** | **about 18,220** | **about 73,610** | **3 + polls** |

About 91,800 requests plus polls, one at a time: roughly 30 minutes at 20 ms per request, 75
minutes at 50 ms, 2.5 hours at 100 ms. The real latency is UNKNOWN. Choose `--max-requests` and
`--max-duration-ms` above these, and a credential session longer than the expected duration, or
plan to resume. Size `--max-requests` with headroom over the estimate (about 91,800 requests plus
polls for J5): a cap that runs out exactly at the `POST /loader` call is journalled as an UNKNOWN
submission outcome although nothing was sent (fail-safe), and the next run then needs the human
decision "no loader job started" (`--confirm-no-loader-job-started`).

## Known limits (see also the load report's LIMITATIONS)

- No AWS evidence of any kind; openCypher templates unevaluated by any engine; bulk-loader
  acceptance of the CSV and its status words unobserved. Documented (read 2026-11-28): in Gremlin
  CSV `;` separates values only in array-typed columns (this model has none) and other escape
  characters are stored verbatim. NOT documented on the pages read: what the loader does with an
  id that already exists, so a succeeded load is never submitted again.
- S3 missing key: absent on a 404, or on a 403 that one exact-key listing confirms; any other
  denial stays `AccessDenied`. Which answer the prefix-strict policy gives is unobserved; both are
  handled and tested against the emulator (`LIVE-INTEGRATION.md`).
- No delete code of any kind; stale vectors of earlier exports are not removed.
