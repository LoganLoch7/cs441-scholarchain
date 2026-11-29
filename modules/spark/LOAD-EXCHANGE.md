# sparkAnalytics: load-exchange converter (Phase 7 dependency, spark-engineer)

Status: authored 2026-11-28 on the human architect's decision of that day ("Author a narrow,
additive local converter through spark-engineer as a documented Phase 7 dependency ..."). It is an
ADDITION to the accepted Phase 6 module: no Phase 6 job, export table, schema, descriptor, digest
rule, parameter or test expectation is changed, and `JOBS.md` is untouched. New files only:

- `src/main/scala/scholarchain/spark/exchange/LoadExchange.scala` (the job)
- `src/main/scala/scholarchain/spark/exchange/RunLoadExchange.scala` (the entry point)
- `src/test/scala/scholarchain/spark/LoadExchangeSuite.scala` (feature tests)
- this file

## Why it exists

The Phase 6 export is Parquet. The storage module depends on `core` only and has no Parquet
reader, and no module may depend on `spark`. The two stages therefore exchange a `core`-defined
serialized artifact: the JSON Lines **load exchange** (`load-exchange-manifest-v1`, row encoding
`wire-line-v1`; `scholarchain.core.model.LoadExchangeManifest`, `LoadExchangeRows`). This converter
is the only producer. It reads one export written by the accepted Phase 6 Spark code (the export
itself may be a scratch candidate; the artifact carries `scratchCandidate` and `dataScope`
unchanged, and the recorded J5 source below IS a scratch candidate) and re-encodes selected tables;
it does not
recompute any analysis, launch a cluster, use the network or write into the export directory.

## Command

```
sbt "sparkAnalytics/runMain scholarchain.spark.exchange.RunLoadExchange
  --export-dir DIR                 directory that contains export-manifest.json
  --out DIR                        new (or existing but empty) directory outside --export-dir
  --tables a,b,c | --selection storage-v1      exactly one of the two
  --expect-manifest-sha256 HEX64   SHA-256 of the export-manifest.json this run converts (REQUIRED)
  --code-revision SHA40            caller-attested code identity (run manifest)
  [--tree-state clean|dirty|unknown] [--run-id run-<uuid4>] [--compression none|gzip]
  [--lines-per-file N] [--master local[N]] [--created-at INSTANT]"
```

Local only: `--master` (default: system property `spark.master`, else `local[*]`) must be a local
master, and both directories must be local paths (a URI scheme is a usage error). The forked JVM of
`runMain` has the module's fixed bounds (`-Xmx1536m`, loopback driver, UI off; build-engineer's
`sparkForkSettings`).

Exit codes: `0` converted and verified; `2` usage error; `3` refusal (source export or request not
acceptable); `4` output verification failed (data files may exist, the load-exchange manifest was
NOT written); `1` unexpected error.

### Selection `storage-v1`

The 26 export tables the Phase 7 storage loaders read (`LoadExchange.StorageV1`):

researcher_node, work_node, author_mention_node, authored_edge, coauthored_with, venue,
institution, affiliated_with, topic, has_topic, coauthor_edge_support, affiliated_with_evidence,
has_topic_evidence, mention_resolution, mention_decision_link, authorship_affiliation,
researcher_collaboration_metrics, component_membership, community_membership, bridge_measure,
k_core, community, component_summary, window_definition, semantic_summary, path_evidence.

Every name must be a table of the source manifest, otherwise the run is refused
(`authorship_affiliation` exists only in an export of a run with `--er-link-run`). Tables are
written in source-manifest order. An empty table is listed with `rowCount 0`, no file and the
source's digest of the empty table.

## Output (relative to `--out`)

```
_manifest/run-manifest.json     run-manifest-v1 of the converter run (core RunManifest.validate)
<table>/part-<NNNNN>.jsonl      rows, one canonical Wire line each (.jsonl.gz with gzip)
verification-summary.txt        table / rows / files / bytes / digest / MATCH, human-readable
load-exchange-manifest.json     LoadExchangeManifest, one canonical Wire line; written LAST
```

A directory without `load-exchange-manifest.json` is not an artifact. A consumer reads only the
files the manifest lists.

## What is verified (fail closed)

Before any row is read: the manifest bytes hash to `--expect-manifest-sha256`, are at most 16 MiB,
strict UTF-8 and nested at most 64 levels (the rules of core's
`LoadExchangeManifest.verifyAgainstSource`), and decode as export-manifest-v2; `--out` is neither
inside the export nor contains it, compared lexically and by the real paths of the nearest existing
ancestors (symbolic links resolved); the checksum side files are exactly the listed ones with the listed size,
SHA-256 and line count (accepted `RunConsumerHandoff.verifySideFiles`); for every selected table
the `.parquet` files present are exactly its file-checksum-v1 entries, each file is read back
(size, SHA-256), and the table's and each partition's file count, row sum and file-set-sha256-v1
digest equal the manifest.

While encoding: the Parquet schema has exactly the core columns and types (nothing is cast); the
path value `windowPartition` equals the in-file `windowKey` of every row; every row decodes with
its core codec (`LoadExchangeRows.canonicalLine` over the accepted `RowJson.toJson` bridge), names
the source export run in `provenance.runId` and holds no LONG beyond +-2^53; the number of rows
equals the manifest's `rowCount`.

After writing, from the bytes read back from disk with the functions a consumer must use: every
file through core's single reader `LoadExchangeFiles.read` (strict UTF-8, no byte-order mark, no
CR, no empty line, final newline; a gzip file is exactly ONE member with a valid trailer and
nothing after it), bounded by `LoadExchange.ReadBackLimits` (16 GiB stored, 16 GiB decompressed,
64 MiB per line; chosen by this converter, far above its valid outputs); per file the size, SHA-256
and line count; per line the 3-argument `LoadExchangeRows.checkLine` (canonical AND
`provenance.runId` = source export run); per table the row count and the `logical-content-v2`
digest recomputed with `LoadExchangeRows.TableDigest` equal the SOURCE manifest's `rowCount` and
`logicalContentDigest`. Then core's consumer step 0, `LoadExchangeManifest.verifyAgainstSource`, on
the EXACT manifest bytes about to be written and the EXACT source manifest bytes that were hashed;
and the directory must hold exactly the recorded files. Any finding: exit 4, nothing published.

`verification-summary.txt` is written only after every table's read-back succeeded, so a `MATCH`
line is true by construction: a table that does not match ends the run before the summary exists.

Failure classes: every Spark, analysis or I/O exception while a table is read and encoded is
reported as a refusal (exit 3), whatever its cause (a defect of the source or a local resource
problem such as a full disk). A refusal during encoding, or a failed read-back, can leave
`_manifest/run-manifest.json` and the data files of earlier tables in `--out`; it never leaves a
load-exchange manifest.

**Content proof.** The export computed a table's `logicalContentDigest` as the bucketed multiset
digest of `lineHash(runIndependentLine(Wire.encode(Wire.decode[T](row))))`. `TableDigest` applies
the same functions to the emitted lines, and an emitted line is exactly that `Wire.encode` output.
Equal digests therefore mean the artifact holds the same multiset of run-independent canonical
rows as the export recorded (barring a SHA-256 collision). `provenance.runId` is outside the
digest and is checked on every line.

## Preserved

Stable IDs, `windowKey`, enums and strings verbatim; a null column is an absent key (never
`null`); INT and LONG are integer literals, DOUBLE is the core codec's form; arrays keep their
order, map keys are in code-point order, structs are nested objects; each row keeps its own
provenance (step, input runs and `runId` of the export run). The path-only `windowPartition` is not
in a line (it is listed in `pathOnlyColumns`).

## Determinism

Same export bytes, selection, compression and `--lines-per-file`: the same file names and the same
uncompressed JSON Lines bytes (lines sorted ascending by their UTF-8 bytes, fixed split). Only the
run manifest, the summary and the load-exchange manifest differ between runs (run ID, creation
time). gzip output is identical between runs on the same JDK and zlib build only; that is not
claimed across JDK or zlib versions, which is why `none` is the default.

## Recorded conversion (2026-11-28, local, one run)

- Source: J5 export run `run-6cb0853e-508d-4cc9-bb41-bd4c56c1356b` (REAL_SAMPLE, scratch
  candidate), `export-manifest.json` SHA-256
  `059f0c5523d73a4ab2648f6861cdf852874497fce0f0ccd2c070bf42776c9350`, read from the read-only
  archive `/home/logan/scholarchain-evidence/p6-emr-job5-archive-20261128T074131Z/s3/outputs/p6emr-20261128T071305Z-01a91ef4`.
- Converter run `run-dd213dd4-d4af-4076-9f7a-d6095fd338c0`, `--selection storage-v1`,
  compression `none`, 100000 lines per file, `--master local[4]`, code revision
  `75fccfd767d666ee04f35c86dded4b2afa9edf29` with tree state `dirty` (the converter was
  uncommitted).
- Result (raw output and log outside the repository):
  `/home/logan/scholarchain-recovery/p7-2026-11-28/evidence/j5-load-exchange/run-dd213dd4-d4af-4076-9f7a-d6095fd338c0/`
  and `.../j5-load-exchange/run-dd213dd4-d4af-4076-9f7a-d6095fd338c0.log`: exit 0; 26 tables,
  341725 rows, 22 data files, 347442618 bytes; every table `MATCH` (rows and
  `logical-content-v2` digest equal to the source manifest); `load-exchange-manifest.json`
  SHA-256 `1678557fa881df9a7abf6a9a8ef402954e2ecc6802b5efc61e6c783c3511f699`; converter wall time
  105 s.
- The source is a SCRATCH CANDIDATE (`scratchCandidate = true`, `dataScope = REAL_SAMPLE`), and so
  is the artifact (both carried unchanged from the source).
- The artifact was written by the converter as it was before the review fixes (read-back through
  the converter's own line splitter). Those fixes change verification only, not what is written for
  a valid input; the conversion was not repeated.
- Use so far (as reported by the orchestrator on 2026-11-28; not observed by spark-engineer):
  storage's loader has read the artifact in a local DRY RUN only. Nothing was uploaded, and nothing
  was loaded into AWS.

## Limits

- Local driver-side writer for exports of this size; not a distributed writer, no scalability
  claim. The driver keeps one hash per distinct line of the table being verified.
- The Row -> JSON step is the accepted `RowJson.toJson` bridge (the one the export's own digest
  used); the digest proof covers what that bridge yields.
- A failed run leaves its run manifest and possibly data files in `--out`, never a load-exchange
  manifest; use a new directory for the next run.
- Nothing is uploaded, loaded or served by this converter.
