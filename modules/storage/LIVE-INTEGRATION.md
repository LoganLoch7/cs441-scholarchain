# Storage live integration: suites, gates, bounds, cleanup

**Status: NOTHING in this file has ever been run against AWS.** No cloud execution is authorized.
The suites compile, and in a plain `sbt` run every one of their tests is a visible skip. Whether
they pass against real services is UNVERIFIED. Running any of them is a human decision: they write
into a test account and delete nothing.

Location: `modules/storage/src/test/scala/scholarchain/storage/live/`

There are TWO KINDS of live suite. They are separate on purpose and are enabled separately.

| Kind | Suites | What it is |
|---|---|---|
| (a) adapter-fixture validation | `S3LiveIT`, `DynamoLiveIT`, `VectorsLiveIT`, `NeptuneLiveIT` | one store each; a handful of labelled SYNTHETIC fixtures; request, object and time caps; no export is loaded |
| (b) end-to-end load | `J5LiveLoadIT` | ONE whole verified load-exchange artifact (Phase 7: the J5 export, a scratch candidate of scope REAL_SAMPLE) through the loader's live path into S3, DynamoDB and Neptune, bulk load included |

`NeptuneSmoke` (fixture + expected answers of all 18 read templates) and
`NeptuneSmokeOfflineSuite` (the same check against the in-process emulator, plus checks that the
gates are closed) are ordinary offline code. **openCypher templates are UNVERIFIED against
Neptune** until `NeptuneLiveIT` has passed on a real cluster.

## Gate properties (JVM system properties)

Common to every live test, kind (a) and (b):

1. `scholarchain.storage.live=true`
2. the tier property `=true` (below)
3. `scholarchain.storage.live.config=<path>` naming a readable ScholarChain configuration file

Otherwise the test is a munit skip (`assume`) with the reason; no socket is opened, no environment
variable and no credential is read. The storage tests are not forked, so system properties given
to sbt reach them.

| Suite | Tier property |
|---|---|
| `S3LiveIT` | `scholarchain.storage.live.s3` |
| `DynamoLiveIT` | `scholarchain.storage.live.dynamodb` |
| `VectorsLiveIT` | `scholarchain.storage.live.vectors` |
| `NeptuneLiveIT` | `scholarchain.storage.live.neptune` |
| `J5LiveLoadIT` | `scholarchain.storage.live.j5load` |

`J5LiveLoadIT` ADDITIONALLY needs all of these (prefix `scholarchain.storage.live.j5load.`):

| Property | Meaning |
|---|---|
| `exchangeDir`, `sourceManifest`, `manifestSha256` | the artifact; verified locally before any request |
| `codeRevision`, `treeState` | 40-hex git SHA and `clean` or `dirty` (recorded in the run manifest) |
| `confirmEndpoint` | must EQUAL the configured `scholarchain.neptune.endpoint`: the human names the cluster |
| `loadRunId` (optional) | a run id; default a fresh one |
| `adoptLoadId`, `confirmNoLoaderJobStarted=true`, `resubmit=true` (optional, at most one) | the human resume decisions about the bulk-load submission journal |

Its configuration must hold `storage.layout`, `dynamoTables`, `neptune.iamAuth = true`,
`neptune.loaderRoleArn` and `neptune.bulkLoadS3Prefix` (= the graph area of the layout).

Example of kind (a) (do not run without authorization):

```
sbt -Dscholarchain.storage.live=true -Dscholarchain.storage.live.s3=true \
    -Dscholarchain.storage.live.config=/abs/path/live.conf "storage/testOnly *S3LiveIT"
```

Credentials come from the core credentials chain only: the standard AWS environment variables,
then the container credentials endpoint. No test reads a credentials file or a profile. The
credentials fetch uses its own transport, OUTSIDE the suite's request cap, deadline and host
allow-list (at most 5 s per fetch). The optional read-only-principal check of `NeptuneLiveIT`
reads a second set of environment variables with the prefix `SCHOLARCHAIN_LIVE_READONLY_`; when
they are absent that one test is a visible skip.

## Configuration keys

The file is a complete ScholarChain configuration (`scholarchain { ... }`, `configVersion = 1`).
The storage values come from ONE Terraform output of the stack `infra/terraform/stacks/storage`:
`storage_live_config`, an object keyed like the configuration. Nothing in it is a secret.

| Config key | In `storage_live_config` | Also as its own output | Needed by |
|---|---|---|---|
| `application.region` | `application.region` | `region` | all |
| `storage.layout.{raw,curated,graph,semanticContext,reports,logs}.{bucket,prefix}` | `storage.layout.<area>.{bucket,prefix}` | `data_bucket_name`, `data_bucket_prefixes` | S3, Vectors, Neptune, loads |
| `dynamoTables.{runLedger,artifactRegistry,evidence,entityLinkCache,querySessions,researcherMetrics}` | `dynamoTables.<key>` | `dynamodb_table_names` | DynamoDB, loads |
| `s3Vectors.vectorBucket` | `s3Vectors.vectorBucket` | `vector_bucket_name` | Vectors |
| `s3Vectors.indexes.*` (the five fixed names) | `s3Vectors.indexNames` (the names that exist) | `vector_index_names` | Vectors |
| `s3Vectors.dimension`, `s3Vectors.distanceMetric` | `s3Vectors.indexSettings.<index>.{dimension,distanceMetric}` | `vector_index_settings` | Vectors |
| `neptune.endpoint`, `neptune.port` | `neptune.endpoint`, `neptune.port` | `neptune_endpoint`, `neptune_port` | Neptune, loads |
| `neptune.iamAuth` | `neptune.iamAuth` (`true`) | - | Neptune, loads |
| `neptune.loaderRoleArn` | `neptune.loaderRoleArn` | `neptune_loader_role_arn` | Neptune, loads |
| `neptune.bulkLoadS3Prefix` | `neptune.bulkLoadS3Prefix` | `neptune_bulk_load_s3_prefix` | Neptune, loads |

`neptune.queryTimeoutMs` and the keys outside storage (models, thresholds, graph windows, ...) are
not Terraform outputs: the human writing the file chooses them. `storage_live_config.neptune.
clientAccess` (`neptune_client_access`) is information for the human, not a configuration key.
Related outputs: `dynamodb_gsi_names` (the GSI `bySucceededContent`), `dynamodb_ttl_attributes`,
`loader_policy_arn`, `runtime_read_policy_arn`, `test_loader_role_arn`,
`test_runtime_read_role_arn`, `neptune_ssm_port_forward`.

## Reaching Neptune (client access path)

The Terraform stack offers two client access paths (`neptune_client_access`); both work with this
module unchanged, because in both the client talks to the cluster under its REAL endpoint name:

- **`ssm_port_forward`**: a Session Manager port-forwarding session (parameters in the output
  `neptune_ssm_port_forward`) plus a hosts-file entry on the client that maps the cluster's real
  DNS name to the forwarded local address. The client still connects to
  `https://<neptune.endpoint>:<neptune.port>`, so TLS (the certificate is for the cluster name) and
  the SigV4 `host` are those of the cluster and IAM database authentication verifies. The session
  manager's idle timeout (default 20 minutes) can end the tunnel: a status poll or pointer read
  that then fails is reported, the loader job itself is not affected, and a later load resumes
  from the submission journal.
- **`public_endpoint`**: the real endpoint, reachable directly, IAM authentication on.

No separate SigV4 host header is needed for either, and none is supported: the signer takes the
host from the request URI. `EndpointOverrides.neptune` (`StorageRuntime.endpoints`) is for
emulators only; a request sent to an override is signed for the override's host.
`LiveKit.neptuneHost` refuses a configured host that is not a bare `*.neptune.amazonaws.com` name
before any request (both Neptune suites).

## (a) Adapter-fixture validation: what each suite writes, bounds, cleanup

Every suite: a hard request cap enforced by the transport, the transport restricted to the hosts
of its own store, fresh run-scoped keys, and a transport deadline of 5 minutes counted from the
suite's first request (each request's 30 s timeout is clipped to the time left; after the deadline
every request is refused at once). munit's per-test timeout is not relied on. Worst case per suite,
assuming the JDK HTTP client honours its request timeout (UNVERIFIED): 5 min plus one retry budget
of backoff (at most 20 s, four attempts) per remaining test.

| Suite | Writes at most | Requests | Cleanup by |
|---|---|---|---|
| `S3LiveIT` | 12 objects, 1 MiB in total, text fixtures | 80 | the prefix `<reports prefix>runs/<fresh run id>/live-it/` (printed) |
| `DynamoLiveIT` | 60 items (it writes 5 small fixture items; size not measured or enforced) | 200 | table + `pk` + `sk` of each item (printed); the `entityLinkCache` and `querySessions` items carry a 10-minute TTL |
| `VectorsLiveIT` | 50 vectors (it writes 10), ALL `SYNTHETIC-TEST-ONLY`, into `researcher-profile-v1` | 120 (25 queries) | the vector keys (printed) |
| `NeptuneLiveIT` | 2 CSV objects (512 KiB together; at most 200 vertices / 400 edges), ONE loader job (a second only if the "read-only" principal is mis-scoped: reported as UNEXPECTED, the test fails) | 400 (60 status polls x 3 s) | the 2 object keys (printed). The fixture graph CANNOT be removed by this module: reset or destroy the cluster |

Nothing is deleted (the test policy grants no delete). Each suite prints one
`LIVE-WROTE <suite>: ...` line per thing it wrote OR TRIED TO WRITE; an entry is recorded before
its write is attempted, so it may name something that was not created.

`VectorsLiveIT` is the only code that would put `SYNTHETIC-TEST-ONLY` vectors into a real index.
It is an adapter fixture for a TEST account and index that holds nothing else. The loader's live
path never writes a vector.

**`NeptuneLiveIT` checks the cluster before every write.** It reads the served graph pointer
before the upload and again immediately before each loader call, and proceeds only when the
cluster is empty (no `GraphRun` vertex) or serves this suite's own fixture graph; anything else is
refused before any upload and any loader call. The check reads the `GraphRun` pointer only: a
cluster holding other data without a `GraphRun` vertex looks empty, so naming the right cluster is
still a human responsibility. The fixture now includes `MentionResolution` vertices and
`RESOLVES_TO` edges; no read template reads them.

## (b) `J5LiveLoadIT`: the end-to-end load through the live path

It composes the live adapters (`StorageFactory`) and a `LiveLoad` and runs `Loader` with
`dryRun = false`: the same composition `RunLoad --live` makes (next section), here as a test with
request and time caps.

What it writes for the J5 export. **Every J5 figure in this file is from a local dry run, dirty
tree at 75fccfd, to be re-cited after adoption** (with the run id and raw-result path of a dry run
from the committed tree); none is an AWS observation.

| Store | What | Keyed by |
|---|---|---|
| S3 `curated/` | the archived exchange: manifest, 22 table files, the export manifest | `<curated prefix>runs/<loadRunId>/` |
| S3 `graph/` | 15 CSV files (72,615 vertices, 126,375 edges), the bulk-load manifest | `<graph prefix>runs/<loadRunId>/neptune/` |
| S3 `graph/` | the submission journal (a few small records) | `<graph prefix>runs/<graphRunId>/neptune/submission/cluster-<hex>/` (the graph CONTENT id, not the load run) |
| S3 `semantic-context/` | 18,153 text objects, the text index, the vector inputs and their manifest | `<semantic-context prefix>runs/<loadRunId>/` |
| S3 `reports/` | the run manifest, the load report (JSON and text) | `<reports prefix>runs/<loadRunId>/` |
| DynamoDB `runLedger`, `artifactRegistry` | the ledger entries and artifact records of the run | `pk = <loadRunId>` |
| DynamoDB `researcherMetrics` | 73,500 metric items | `pk = <sourceExportRunId>|<researcherId>` (the EXPORT run, not the load run) |
| Neptune | ONE loader job over the CSV prefix: the whole graph | element IDs; pointer `graph-run:<graphRunId>` |
| S3 Vectors | NOTHING (no embedding exists; the stage is recorded `NOT_EMBEDDED_PHASE_8`) | - |

Bounds: at most 400,000 requests and 4 hours of transport time (later requests are refused), the
same load time bound, at most 360 status polls 10 s apart, `maxRowsPerTable` 100,000 (the bounds
refuse, they never truncate). The loader is sequential, one conditional write per metric item; how
long a real load takes and what it costs is UNKNOWN (never run): estimate it before authorizing.

What the loader checks before the bulk load, and what it cannot check. It submits only when the
read of the cluster's `GraphRun` pointer returns NO row. A cluster that serves another graph, or
this graph without a journal, or whose pointer read ends in an ERROR, is refused and nothing is
submitted. "No row" is all that "empty" means here: a cluster that holds elements but no
`GraphRun` vertex reads as empty, and so would the read template `graph.run.v1` if it silently
matched nothing on a real engine (it has never been evaluated by one). PRECONDITIONS, not checked
by code: `NeptuneLiveIT` has passed on a scratch cluster first (so the pointer read is known to
work), and the human names the cluster (`confirmEndpoint` / the authorization file) and knows it
to be empty.

Cleanup after a run (human; nothing is deleted by code): the four run-scoped S3 prefixes above and
the journal prefix `<graph prefix>runs/<graphRunId>/neptune/submission/`;
the DynamoDB partitions `<loadRunId>` in `runLedger` and `artifactRegistry`; the
`researcherMetrics` partitions whose key begins with `<sourceExportRunId>|`; the Neptune graph
(reset or destroy the cluster; there is no delete by key). The suite prints these as `LIVE-WROTE`
lines BEFORE it writes, and its report as `LIVE-REPORT` lines.

Resuming (see `Loader`, LIVE LOAD, and the next sections): a later run skips every step whose
content succeeded and CONTINUES the same submission journal, which is keyed by the graph content
id and the cluster, so even re-packaged files (other CSV options) find it. A succeeded load is
never submitted again; a load found in progress is polled; a failed load, or one whose submission
outcome is unknown, needs one of the explicit resume properties. A loader status word the client
does not know is recorded as `LOAD_FAILED` (fail-safe) with the raw word in the journal and the
report, for a human to judge.

## Credential lifetime, request counts and the resume procedure

The J5 load is sequential: about 91,800 requests plus status polls (S3 about 18,220, DynamoDB about
73,610, of which 73,500 are one conditional write per metric item; Neptune 3 plus polls; per-step
table in `README.md`; computed from local dry-run counts with the formula `CredentialExpirySuite`
checks, not measured against AWS). At 20 / 50 / 100 ms per request that is roughly 30 minutes / 75
minutes / 2.5 hours; the real latency is UNKNOWN.

Credentials: static credentials in the process environment (for example an exported role
session) are NOT renewed inside a running JVM; the container credentials endpoint (used by the
core chain only when the environment holds none) IS. A session shorter than the load therefore
expires in the middle of it unless the credentials come from a renewing endpoint. The test-role
session length is an infra variable; choose it above the expected duration, or plan to resume.

What happens on expiry (tested against the emulators at every request position of a load; the
expired-token answers modelled are S3 `ExpiredToken` and DynamoDB `ExpiredTokenException`, both
documented codes; the answers of Neptune and S3 Vectors are UNVERIFIED and any 403 is treated the
same): the answer is an access error, never retried and never taken for an absent object; the
step fails; the load ends as a FAILURE (`RunLoad` exit 1, the suite fails). The ledger and the
report are signed with the same credentials, so the step's ledger entry normally stays `STARTED`
and NO report is written. Nothing written says that the step or the load succeeded.

Resume procedure:

1. Get fresh credentials; keep the exchange, the configuration and the authorization file.
2. Run again, with the same run id or a new one (and a new `--out`). Succeeded steps are skipped;
   the interrupted step is redone and what it already wrote counts as done, never as a conflict
   (create-only objects with identical bytes; identical metric rows are `skippedUnchanged`).
3. The bulk load is never submitted twice: expiry before the journal's `SUBMIT_INTENT` submitted
   nothing; expiry between the intent and the recorded answer leaves an UNKNOWN outcome that needs
   `--adopt-load-id <id>` / `adoptLoadId` or `--confirm-no-loader-job-started` /
   `confirmNoLoaderJobStarted` after a human looked at the cluster's loader jobs; expiry while
   polling leaves the job recorded and the next run polls it.
4. `--resubmit-bulk-load` / `resubmit=true` is the one option that loads content twice. On a
   journal that says `LOADED` from OTHER prepared files of the same graph content it submits again
   EVEN WHILE the `GraphRun` pointer is served, i.e. it loads the same graph content a second
   time. What the bulk loader does with ids that already exist is not documented (UNVERIFIED), so
   this is a human decision to take only on a scratch cluster.
5. Size `--max-requests` with headroom over the estimate (about 91,800 requests plus polls for
   J5). A cap that runs out exactly at the `POST /loader` call is journalled as an UNKNOWN
   submission outcome although nothing was sent (fail-safe); the next run then needs the human
   decision "no loader job started" (`--confirm-no-loader-job-started`).

## `RunLoad --live`: the command-line live load (NEVER RUN against AWS)

`scholarchain.storage.load.RunLoad` is a dry run unless EVERY one of these independent gates
holds. A missing gate refuses (exit 3) with its own code, before the exchange is read, before any
request to S3, DynamoDB or Neptune, and before anything is written. (The last gate asks the
credentials provider; with no credentials in the process environment the core chain calls the
container credentials endpoint. That is the only network use of a gate.)

| # | Gate | Refusal code |
|---|---|---|
| 1 | `--live` on the command line, and not `--dry-run` (neither: `DRY_RUN_REQUIRED`; both: usage error) | - |
| 2 | environment variable `SCHOLARCHAIN_STORAGE_LIVE_LOAD=enabled` | `LIVE_LOAD_NOT_ENABLED` |
| 3 | `--config <file>` with `storage.layout`, `dynamoTables`, `neptune.iamAuth = true`, `neptune.loaderRoleArn`, `neptune.bulkLoadS3Prefix` = the graph area, and `neptune.endpoint` a bare `*.neptune.amazonaws.com` host (only the file is read; no environment mapping) | `LIVE_CONFIG_MISSING`, `LIVE_CONFIG_INVALID`, `LIVE_NEPTUNE_IAM_AUTH_REQUIRED`, `LIVE_BULK_LOAD_SETTINGS`, `LIVE_NEPTUNE_HOST` |
| 4 | `--live-authorization <file>`: a human-written JSON, kept outside version control | `LIVE_AUTHORIZATION_MISSING`, `_INVALID`, `_MISMATCH`, `_EXPIRED` |
| 5 | EXPLICIT runtime bounds, no default for a live run: `--max-duration-ms` and `--max-requests` | `LIVE_MAX_DURATION_REQUIRED`, `LIVE_MAX_REQUESTS_REQUIRED` |
| 6 | explicit `--tree-state clean\|dirty`; no `--synthetic-vectors`; valid polling / resume options; credentials from the core chain (process environment, then the container endpoint) | `LIVE_TREE_STATE_REQUIRED`, `SYNTHETIC_VECTORS_DRY_RUN_ONLY`, `BAD_POLLING`, `BAD_RESUME_OPTION`, `LIVE_CREDENTIALS_UNAVAILABLE` |

The authorization file names exactly one load; every field must equal what the load would use:

```
{ "schemaVersion": "live-load-authorization-v1", "liveLoad": true,
  "authorizedBy": "<who>", "environment": "<application.environment>",
  "region": "<application.region>", "exchangeManifestSha256": "<64 hex>",
  "graphBucket": "<storage.layout.graph.bucket>", "neptuneEndpoint": "<neptune.endpoint>",
  "runLedgerTable": "<dynamoTables.runLedger>", "notAfter": "<ISO-8601 instant>" }
```

It holds no secret value. The load refuses at or after `notAfter`.

After the gates: the exchange is verified locally (a failed verification still sends nothing), the
transport is restricted to the S3 host(s) of the layout buckets, the regional DynamoDB endpoint
and the Neptune endpoint, and the load runs as described for `J5LiveLoadIT` above: same stores,
same keys, same cleanup by prefix and run id, no vector written. Its runtime bounds are the
exchange bounds, the REQUIRED `--max-duration-ms` (checked between files, batches, polls and
steps) and `--max-requests` (the transport sends at most that many requests to the three stores
and REFUSES every later one: the load fails at that step and can be resumed; it is never cut short
silently; requests of the credentials provider are not counted), and the polling options
(`--bulk-load-max-polls`, `--bulk-load-poll-interval-ms`). `<out>` (new or empty) receives local
copies only: `live-state/load-report.{json,txt}` and `live-state/written-prefixes.txt`. The resume
decisions are `--adopt-load-id <id>`, `--confirm-no-loader-job-started`, `--resubmit-bulk-load`.

Proven only by `RunLoadLiveSuite`: every gate refusing with nothing sent, and one whole load
through the command line over the in-process emulators.

## Missing objects: 404 or 403 (which one the service gives is UNVERIFIED)

Documented service rule (read 2026-11-28): "If you have the s3:ListBucket permission on the bucket,
Amazon S3 returns an HTTP status code 404 Not Found error"; without it, 403. Which answer a grant
CONDITIONED on `s3:prefix` gives for a GET or HEAD (which carries no prefix) is not stated there
and has not been observed. The `s3:ListBucket` policy stays prefix-strict (least privilege), and
the S3 adapter reports a missing object as absent under BOTH answers:

- 404 (other than `NoSuchBucket`): absent;
- a GET answered 403 `AccessDenied`, or a HEAD answered 403: ONE ListObjectsV2 with `prefix` = the
  exact key, `max-keys=1`, no delimiter. That listing also returns keys that merely start with the
  probed key, so the returned key is compared for EQUALITY (keys come back in ascending UTF-8
  order and the exact key is the smallest of them). Absent ONLY when the listing succeeds and the
  exact key is not there;
- listing denied, failed or unparseable, or the exact key present: the original `AccessDenied`,
  unchanged. An arbitrary denial is never taken for absence.

The loader paths that depend on absence (`runManifest`, `readBack`,
`refuseIfEndedWithFailedSteps`, the submission journal) are tested in both modes against the
emulator. The policy must allow the exact-key listing in every area a loader reads (`<area
prefix>runs/*`). `S3LiveIT` prints `LIVE-OBSERVED ... missing-object behaviour` with how often the
service answered 404 and how often 403-then-listing, and passes in either mode; it fails only when
a 403 could not be confirmed.

## What a run is evidence of

A run of one tier of kind (a) is evidence about that store's adapter only. In particular **an
S3-only run is not cross-store evidence**: it says nothing about DynamoDB, S3 Vectors or Neptune,
nor about a load across them. Only `J5LiveLoadIT` exercises a load across S3, DynamoDB and Neptune,
and even a passing run of it says nothing about S3 Vectors (nothing is embedded or written) or
about the read templates beyond the `GraphRun` pointer.
