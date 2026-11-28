# Acquisition handoff: integration-kdd-2021-2023 (ACQUIRED 2026-11-15; this document is the preparation record)

> **Acquisition outcome (added in manifest 0.10.0, Phase 6 corrective repair-01, finding M4).** The human ran steps 1-4 below on 2026-11-15 (release downloads 17:58:39Z-18:00:35Z, selection 18:10:33Z, OpenAlex 18:12:13Z-18:12:45Z, Crossref 18:13:45Z-18:40:05Z, gate 18:41:19Z: GATE PASS, span 2021-2023, 43 Hadoop input files, 14,038,761 of 16,777,216 bytes). Evidence directory `/home/logan/scholarchain-evidence/integration-kdd-2021-2023-20261115` (3,254 files), read-only backup `...-20261115-backup` (SHA256SUMS sha256 `e49b1517ac170ca164831ab92c6effaa25cb4d390a17fed26156e36b2085e3d2`). Counts: 1,580 selected works (482 / 534 / 564); OpenAlex 1,575 found, 5 not found; Crossref 1,574 accepted, 6 not found. The authoritative record of states, times, sizes and SHA-256 values is the manifest (`datasets.dblp.inputs[dblp-xml-integration-kdd-2021-2023]`, `datasets.openalex.inputs[openalex-api-integration-kdd-2021-2023]`, `datasets.crossref.inputs[crossref-api-integration-kdd-2021-2023]`, state `acquired`). The text below is the unchanged pre-acquisition handoff; its "nothing has been downloaded" and "UNKNOWN" statements describe the state on 2026-11-15 before the run. Since 0.10.0, `acquire_dblp_release.py` needs `--evidence-root DIR` or `SCHOLARCHAIN_EVIDENCE_ROOT` (no built-in default; finding m2).

> **Integration sample only.** This is a real-data INTEGRATION sample for the Hadoop -> ER -> Spark chain. It is NOT a scale rung (not `size_10k`, not `size_100k`) and NOT the course's final scale. The course asks for at least 100,000 DBLP works in the integrated functional run and at least 1,000,000 edges in the scale experiment, smaller only with instructor approval. This sample does not meet those numbers and must never be reported as meeting them.

- **Status:** tooling PREPARED under human authorization HA10 items 3-4 (revised after code review round 1). Nothing has been downloaded, requested, probed, parsed or counted. No credential, key, account or e-mail address is used anywhere. Every count below that is not a rule is UNKNOWN until the human runs the steps.
- **Owner:** dataset-engineer (`datasets/**`). Machine-readable profile: `datasets/handoff/integration-kdd-2021-2023.draft.json`. Manifest entries: `datasets.dblp.inputs[dblp-xml-integration-kdd-2021-2023]`, `datasets.openalex.inputs[openalex-api-integration-kdd-2021-2023]`, `datasets.crossref.inputs[crossref-api-integration-kdd-2021-2023]` (state `acquired` since manifest 0.10.0; they were `not_acquired` in manifest 0.9.0, when this document was prepared).
- **Human decisions applied (HA10):** DBLP route = the pinned XML release dated 2026-11-01 only (the SPARQL route and its count probe from the earlier draft are withdrawn and not implemented). OpenAlex keyless single-page DOI batches. Crossref public pool. ORCID: the existing 10-record sidecar is retained unchanged, no new retrieval. Raw responses outside Git in a dated, non-overwriting evidence directory. 16 MiB aggregate and 1 MiB envelope Hadoop limits kept.
- **Who runs what:** the human runs every step below in their own terminal. The network steps refuse `--execute` inside an agent session. Every tool is a dry run unless `--execute` is given, and the dry run prints exactly what would be requested or written.

## 0. Tools and tests

| Step | Script (all under `datasets/scripts/`) | Network | Writes |
|---|---|---|---|
| 1 Download | `acquire_dblp_release.py` | 4 GETs to drops.dagstuhl.de | `EV/release/` (creates `EV`) |
| 2 Selection | `derive_dblp_selection.py` | none | `EV/dblp/`, `EV/seeds/` |
| 3a Enrichment | `enrich_openalex.py` | api.openalex.org | `EV/openalex/` (append-only) |
| 3b Enrichment | `enrich_crossref.py` | api.crossref.org | `EV/crossref/` (append-only) |
| 4 Validation gate | `validate_integration_evidence.py` | none | `EV/hadoop-input-<span>/` |
| shared | `lib/integration_common.py`, `lib/enrichment.py` | - | - |
| tests | `test_integration_tooling.py` (also run by `check_scripts.sh`) | none (fake transports; real urllib transport with an in-process canned handler) | a work directory you name |

Standard library only (Python 3.10 observed; `xml.parsers.expat`, `gzip`, `hashlib`, `urllib`). No archive CLI is used: decompression is Python's `gzip` module. Hadoop is never run by these tools.

Offline self-test (safe to run anywhere; no network):
```
python3 -I "$REPO/datasets/scripts/test_integration_tooling.py" --work-dir "$(mktemp -d)"
```
Expected last lines: `checks=188 failures=0` and `RESULT: PASS`.

## 1. Evidence directory and variables

```
REPO=/home/logan/projects/cs441-scholarchain          # checkout that contains this datasets/ (edit if elsewhere)
ROOT=/home/logan/scholarchain-evidence
DATE=$(date -u +%Y%m%d)                                # the true UTC date of the download
ATTEMPT=1                                              # 2, 3, ... only for a NEW download on the same day
EV="$ROOT/integration-kdd-2021-2023-$DATE"             # attempt 1
# EV="$ROOT/integration-kdd-2021-2023-$DATE-$ATTEMPT"  # attempt >= 2 (the step-1 dry run prints the exact EV)
```

Set `DATE`, `ATTEMPT` and `EV` once, in the shell where you run step 1, and reuse that `EV` for steps 2-4. Steps 2-4 may run on later days: they never re-derive `EV` from today's date.

**When step 1 must be repeated** (a failure in step 1 or 2 that needs a fresh download), re-set the variables:
- on a new day: set `DATE` to that day and `ATTEMPT=1`;
- on the same day: keep `DATE` and use the next `ATTEMPT` (2, 3, ...).

Then set `EV` to the path the step-1 dry run prints. The old directory stays untouched as evidence. Never reuse or delete an `EV` to retry in place.

Layout, all outside Git (decision D8). Nothing in it is ever overwritten: step 1 refuses an existing `EV`, steps 2 and 4 refuse existing output directories, step 3 only appends.
```
EV/release/      dblp-2026-11-01.xml.gz (+ .md5), dblp-2023-06-28.dtd (+ .md5), PROVENANCE.tsv, release-provenance.json
EV/dblp/         dblp-kdd-<year>-p<NNN>.xml, dblp.dtd (byte copy), selection-report.json, selection-exclusions.tsv,
                 selected-records.tsv, selection-provenance.json
EV/seeds/        seed-dois.tsv (year, key, position, doi), request-dois.tsv (owner_year, first_key, doi)
EV/openalex/     requests.jsonl, accepted/, quarantine/      (every body verbatim + .meta.json)
EV/crossref/     requests.jsonl, accepted/, notfound/, quarantine/
                 both may also hold orphans/ and ledger-torn-NNN.bin after an interrupted run was recovered
EV/hadoop-input-<span>/  run.conf, input-files.tsv, crossref/ envelopes, orcid/orcid-minimised.json,
                 crossref-envelope-items.tsv, gate-report.json
```
Include `EV` in the human evidence backup (open item `evidence-backup`). Agents never upload it; staging to cloud storage happens only through storage-engineer loaders in human-approved runs.

## 2. Step 1 - download and verify the pinned release (HUMAN, network)

```
python3 -I "$REPO/datasets/scripts/acquire_dblp_release.py" --evidence-root "$ROOT" --date "$DATE" --attempt "$ATTEMPT"             # dry run; prints EV
python3 -I "$REPO/datasets/scripts/acquire_dblp_release.py" --evidence-root "$ROOT" --date "$DATE" --attempt "$ATTEMPT" --execute
```

| # | URL (https, host drops.dagstuhl.de only, redirects never followed) | Destination | Byte cap |
|---|---|---|---:|
| 1 | `.../dblp/xml/2026/dblp-2026-11-01.xml.gz.md5` | `EV/release/dblp-2026-11-01.xml.gz.md5` | 4,096 |
| 2 | `.../dblp/xml/2023/dblp-2023-06-28.dtd.md5` | `EV/release/dblp-2023-06-28.dtd.md5` | 4,096 |
| 3 | `.../dblp/xml/2023/dblp-2023-06-28.dtd` (listed 12 kB) | `EV/release/dblp-2023-06-28.dtd` | 65,536 |
| 4 | `.../dblp/xml/2026/dblp-2026-11-01.xml.gz` (listed 1.03 GB) | `EV/release/dblp-2026-11-01.xml.gz` | 1,150,000,000 |

`...` = `https://drops.dagstuhl.de/storage/artifacts`. The release cap is slightly above the listed size: 1.03 GiB = 1,105,954,079 bytes plus about 4 %. An announced Content-Length above a cap is refused before reading; a body that grows past the cap is cut off and the step stops; a body shorter than its Content-Length is a transport error.

Integrity: the publisher publishes MD5 only. The first 32 hex characters of each `.md5` file AND the MD5 of the downloaded bytes must equal the pinned values (release `18ad5db59592406ec74289975c4b44cb`, DTD `96e4283e71886dec2173718957293648`). Only then is the SHA-256 recorded (it proves "unchanged since download", nothing more). `release-provenance.json` (URLs, start times, durations, HTTP status, all response headers, bytes, MD5, SHA-256, tool digests) and `PROVENANCE.tsv` are written last, only after every check passed. Licence CC0 1.0.

**Expected success output:** four lines `OK <file>: HTTP 200, <n> bytes, md5 <...>[, sha256 <...>]`, then `DONE: verified release and DTD in EV/release`; exit 0. The release line must show `md5 18ad5db59592406ec74289975c4b44cb`.

| Failure (exit 1, `STOP: ...`) | What to do |
|---|---|
| `evidence directory already exists` | Retry with the next `--attempt N` (same day) or the new `--date` (later day) and re-set `EV` (section 1). Never delete evidence to retry in place. |
| `redirect refused (HTTP 3xx, Location ...)` | Review the Location. Do not follow it by hand inside this layout; report it (open item `bulk-redirect-hosts`). |
| `HTTP 404` for the DTD `.md5` | The `.md5` beside the DTD is unobserved (open item `integration-dtd-evidence`). Rerun with the next `--attempt N` and `--allow-missing-dtd-md5-file`, and re-set `EV`; the pinned DTD MD5 is still enforced. |
| `publisher MD5 file says ...` / `MD5 of downloaded ... is ...` | Integrity failure. Keep the files for inspection, do not continue, report to the orchestrator. |
| `exceeds the cap` | The served file is larger than announced; stop and report (do not raise the cap without a human decision). |
| `transport error` (also `IncompleteRead`, `BadStatusLine`, `ShortBody: received x of Content-Length y`) | Network problem; retry later with the next `--attempt N` or the new `--date`, and re-set `EV`. |
| `HUMAN-RUN ONLY` | You ran it inside an agent session; run it in your own terminal. |

## 3. Step 2 - XML selection and DOI seeds (HUMAN, offline)

```
python3 -I "$REPO/datasets/scripts/derive_dblp_selection.py" --evidence-dir "$EV"              # dry run
python3 -I "$REPO/datasets/scripts/derive_dblp_selection.py" --evidence-dir "$EV" --execute
```

Before parsing, the `.xml.gz` and the DTD are re-hashed (MD5 and SHA-256 must equal `release-provenance.json`). The compressed bytes are hashed again while they are parsed and must match. The whole release is decompressed once with Python's `gzip` and parsed in 1 MiB chunks with expat. Runtime for the full release (several GB decompressed) is not measured; expect tens of minutes.

### 3.1 Selection rule (exact)

Decided per top-level record (child of `<dblp>`):

- **Scope:** the record's `key` attribute starts with `conf/kdd/`. This is the dblp key prefix. It is NOT claimed to equal membership in the dblp stream `https://dblp.org/streams/conf/kdd`, and no SPARQL result is used or compared. KDD works filed under other keys are outside the scope by construction; records filed under `conf/kdd/` that belong to another event are inside it. Records outside the scope are counted per element name only.
- **Selected** iff ALL of the following hold. Otherwise the record is EXCLUDED with the FIRST failing reason, in this order, and listed in `selection-exclusions.tsv` (key, element, year, reason, detail):

| Order | Test | Exclusion reason |
|---|---|---|
| 1 | exactly one `<year>` child, not blank after trimming | `year_missing` (none, or blank), `year_multiple` |
| 2 | its text, trimmed like Java `String.trim` (code points <= U+0020; as core `Normalize.year`), is 4 ASCII digits | `year_malformed` (e.g. a trailing no-break space) |
| 3 | 2021 <= year <= 2023 (dblp publication year, not necessarily the event year) | `year_out_of_range` |
| 4 | element is `<inproceedings>` | `element_<name>` (for example `element_proceedings`: the volumes, which are editorships) |
| 5 | key is `conf/kdd/<id>` (exactly three `/`-separated segments) | `key_shape` |
| 6 | no `publtype` attribute | `publtype_<value>` (for example `publtype_informal`) |
| 7 | at least one `<ee>` whose trimmed text starts (ASCII case-insensitive) with `https://doi.org/`, `http://doi.org/`, `https://dx.doi.org/` or `http://dx.doi.org/` | `doi_none` |
| 8 | at least one such `<ee>` whose DOI normalizes (below) | `doi_malformed_only` |

- **"Research paper"** therefore means: an `<inproceedings>` record without `publtype` under `conf/kdd/`. dblp XML has no field that separates research-track papers from keynote abstracts, tutorials or workshop papers filed as `<inproceedings>` under `conf/kdd/` with a DOI. Such records are KEPT (no hidden heuristic) and made visible in `selection-report.json` under `informational_not_exclusions`: counts per `<crossref>` volume key and per page-count class (`no_pages`, `1_page`, `2_4_pages`, `5_plus_pages`, `other_form`). If the human wants to restrict to specific volumes after seeing those counts, that is a new, explicit rule and a rerun (deterministic), never a silent filter.
- **DOI normalization** (identical to core `Normalize.doi` and hadoop `DblpNormalizer`): trim (code points <= U+0020), strip one resolver prefix case-insensitively, lowercase ASCII letters only, require `10.<4-9 digits>/<non-blank suffix>`; no percent-decoding.
- **Several DOIs:** the record is kept once. Every valid DOI is a seed (`seed-dois.tsv` position = order among the record's valid DOIs). Malformed extra DOI links are listed in the report; they are not seeds.
- **First doi.org link malformed, a later one valid:** the record is selected, and it is counted and listed separately under `dois.first_doi_link_malformed_later_valid`. Hadoop takes the work DOI from the FIRST doi.org `<ee>` (`DblpNormalizer`), so for these records hadoop annotates `DOI_MALFORMED` and the valid DOI becomes only a DOI externalId. All valid DOIs are still seeds.
- **No DOI:** excluded (`doi_none`) and listed.
- **Shared DOIs** (one DOI on several selected records) are listed; the DOI is requested once.
- **Request ownership:** each distinct DOI is requested once, under the LATEST publication year (within the span) among the selected records carrying it. Dropping 2021 by the fallback therefore never drops a DOI that a 2022 or 2023 record needs.
- **No truncation, no sampling, no 2020 expansion, no hidden exclusions.** The count identity `in_scope_records == selected_total + excluded_total` is checked. A selected key occurring twice in the release stops the run.

### 3.2 Hadoop input files

Each selected record is copied BYTE-FOR-BYTE from the decompressed release. Entity references such as `&uuml;` stay unresolved, so hadoop's entity table resolves them exactly as in the release. The record SHA-256 equals the hash of the release slice, listed in `selected-records.tsv` with its release offset. Files: `dblp-kdd-<year>-p<NNN>.xml`, records in key (code-point) order, prolog `<?xml version="1.0" encoding="<declared, ISO-8859-1 expected>"?>`, `<!DOCTYPE dblp SYSTEM "dblp.dtd">`, `<dblp>`, footer `</dblp>`. Files are split only between records (layout target 1 MiB per file; hadoop has no per-file limit for `dblp-xml`, the total counts). The DTD is copied byte-identically to `dblp/<DOCTYPE system id>` and becomes the hadoop `entity-table`. Every output file is re-parsed with the DTD before anything is written and must reproduce exactly its records.

DTD reading: the DTD is parsed in the encoding of its own text declaration if it has one, otherwise in the document's declared encoding (hadoop's EntityTable reads it as ISO-8859-1). A DTD that is not well-formed in that encoding stops the step (`DTD is not well-formed when read as ...`). `selection-report.json` records the encoding used (`release.dtd_read_as`). Only `SYSTEM` DOCTYPEs are accepted; a `PUBLIC` identifier is refused.

### 3.3 Span decision (fallback by rule, on actual bytes)

The span is 2021-2023 unless the ACTUAL bytes of the 2021-2023 XML files + the DTD + the ORCID sidecar (11,458 bytes) already exceed 16,777,216. Then the COMPLETE 2022-2023 set is used (sample renamed `integration-kdd-2022-2023`). If that does not fit either, the decision is STOP (exit 3; the report is still written). The enrichment bytes are unknown at this point: a bytes-per-DOI estimate (8,442 B x 1.10, from the 15-work Phase 3 sample) is printed as a planning aid only and decides nothing. Step 4 re-decides on the actual sizes of every file.

**Expected success output:** `records seen <N>; in scope (conf/kdd/) <n>; selected <s> {'2021': a, '2022': b, '2023': c}; excluded <e> {...}`, `distinct DOIs ...; DOIs to request in span ...; files ...`, `SPAN DECISION: 2021-2023 (actual xml+dtd+orcid <bytes> of 16777216 bytes); planning estimate with enrichment <bytes> (aid only)`; exit 0. Read `EV/dblp/selection-report.json` and `selection-exclusions.tsv` before step 3.

| Failure | What to do |
|---|---|
| exit 3, `SPAN DECISION: stop` | No span fits; do not enrich. Human decision needed (cap change H2, or another selection). |
| `already exists` | Step 2 already ran for this `EV`; read its outputs. A rerun needs a new evidence directory (step 1 again, section 1). |
| `does not match its recorded MD5/SHA-256` / `hash changed during parsing` | The release changed after step 1. Stop; re-acquire into a new `EV`. |
| `selected record ... > maxRecordBytes` / `inner top-level start tag` | A selected record cannot be ingested whole by hadoop. Stop and report (never truncated, never dropped silently). |
| `undeclared entity`, `XML error`, `external entity refused`, `DTD: ...`, `DTD is not well-formed when read as ...`, `unsupported DOCTYPE` | The release or DTD differs from the expected form. Stop and report. |
| `exceeds --max-decompressed-bytes` / `--max-any-record-bytes` / `--max-depth` | A safety limit tripped. Report the numbers; raising a limit is a human decision. |

## 4. Step 3 - enrichment (HUMAN, network; resumable)

Both tools read `EV/seeds/request-dois.tsv` and the span from `EV/dblp/selection-report.json`, and refuse to run when the span decision is STOP. The two tools are independent; run OpenAlex first, then Crossref.

```
python3 -I "$REPO/datasets/scripts/enrich_openalex.py" --evidence-dir "$EV"              # dry run: every GET printed
python3 -I "$REPO/datasets/scripts/enrich_openalex.py" --evidence-dir "$EV" --execute
python3 -I "$REPO/datasets/scripts/enrich_crossref.py" --evidence-dir "$EV"              # dry run: every GET printed
python3 -I "$REPO/datasets/scripts/enrich_crossref.py" --evidence-dir "$EV" --execute
```

### 4.1 OpenAlex (keyless, single-page DOI batches)

- Request: `GET https://api.openalex.org/works?filter=doi:<d1>|...|<dn>&per_page=100&select=id,doi,display_name,publication_year,type,ids,authorships,primary_location`. No `api_key`, no `mailto`, no cookies; generic User-Agent `ScholarChain-course-project/0.1 (bounded metadata sample; dataset-engineer)`. The `select` list is the Phase 3 list (hadoop J02 unchanged).
- Batches: at most 50 DOIs (documented maximum: 100 `|` values per filter), cut per owner year in (owner_year, first_key, doi) order. Order is layout only.
- Keyless clients cannot follow `next_cursor` (401), so a batch must be answered completely by its first page. **Accepted only if** HTTP 200, a JSON object with integer `meta.count` and a `results` list, `meta.per_page` (if present) = 100, `meta.count <= 100`, `len(results) == meta.count`, every result DOI (normalized) in the batch, and the body <= 1,048,576 bytes (it is used verbatim as a hadoop `openalex-envelope` file).
- **Never a partial first page:** `meta.count > 100`, `len(results) != meta.count`, or a body over 1 MiB / over the per-response cap -> the response is quarantined and the batch is split in halves (first half = first ceil(n/2) DOIs; recorded as a `split` event). A one-DOI batch that still fails cannot be split: STOP. A result DOI outside the batch, a result without `doi`, invalid JSON or an unexpected shape: quarantine and STOP.
- Batch DOIs without a result are recorded as not found in OpenAlex (not re-queried).
- Two works for one DOI (different OpenAlex W ids) are kept and reported. Hadoop J02 (`SourceNormalizeJob`) groups by sourceRecordId, i.e. the W id, so both pass through as separate source works and are left to entity resolution's DOI identifier grouping. `DUPLICATE_SOURCE_RECORD` applies only to differing copies of the same W id.
- DOIs containing `|` or `,` cannot be written in the filter syntax; they are recorded as `unrequestable` and listed (none expected).
- Limits respected: documented keyless rate 10 req/s and budget $0.10/day (about 1,000 list+filter calls). This tool sends at most 1 request per second (`--interval`, minimum 1.0), concurrency 1, and STOPs when `X-RateLimit-Remaining` reads <= 0 (resume the next day). The 1 req/s rule for searches with many OR operators is worded for search and unconfirmed for filters; 1 req/s satisfies it anyway.

### 4.2 Crossref (public pool, one request per DOI)

- Request: `GET https://api.crossref.org/works/<doi>` (percent-encoded except `/ ; : ( ) . _ - ~`). No `mailto` (no personal e-mail), no token. The multi-DOI filter's OR semantics are not documented, so there are no batches and no batch-completeness ambiguity.
- **Accepted:** HTTP 200, `status` "ok", `message-type` "work", `message.DOI` normalizes to the requested DOI. **Not found:** HTTP 404 (DOI not registered with Crossref, e.g. a DataCite DOI): recorded under `notfound/`, not retried, not ingested. Any other 200 body (wrong DOI, shape, JSON, over the cap), 400 or another 4xx, 3xx: quarantine and STOP. **403** ("blocked"): STOP at once and tell the orchestrator.
- Rate: read at run time from `x-rate-limit-limit` and `x-rate-limit-interval` (unit undocumented; the interval must match `<integer><ms|s|m>`, e.g. `1s`). Spacing between request starts = max(1 s, interval / limit).
  - EVERY HTTP 200 response must carry both headers; a 200 without them is stored as received and then the run STOPs.
  - A 404, 429 or 5xx without the headers keeps the current spacing, which starts at the conservative minimum (1 s).
  - A present but unparseable value STOPs (the response that carried it is kept as received).
- The single-work route has no `select`: raw bodies (which may contain abstracts and reference lists) stay verbatim outside Git. Step 4 builds the hadoop envelopes with the Phase 3 field list only (DOI, type, title, author, issued, published, container-title, event, publisher, member, prefix, page, ISBN, ISSN, references-count, is-referenced-by-count, license, update-to, relation); abstracts are never put into hadoop inputs.

### 4.3 Common rules (both tools)

| Item | OpenAlex | Crossref |
|---|---|---|
| Requests planned | ceil(D_y / 50) per owner year (D_y = request DOIs of that year), plus one extra per split | one per request DOI (D) |
| Cap: total requests (cumulative over all runs, from `requests.jsonl`; an interrupted attempt counts) | 300 | 3,000 |
| Cap: total bytes (cumulative, recorded and orphaned bodies) | 134,217,728 | 268,435,456 |
| Cap: per response | 4,194,304 | 2,097,152 |
| Minimum spacing | 1.0 s | max(1.0 s, header rate) |
| 429 | wait Retry-After (seconds or HTTP date; > 600 s: STOP); without it 30/60/120 s; at most 3 retries | same |
| 5xx, transport error (incl. `IncompleteRead`, `BadStatusLine`, body shorter than Content-Length) | 30/60/120 s, at most 3 retries, then STOP | same |
| 3xx | STOP (never followed) | same |

A plan whose request count already exceeds `--max-requests` is refused before anything is sent. Raise a cap explicitly only after reading the dry run, for example if D is above about 2,900 for Crossref. Every response body is stored verbatim with a `.meta.json` (URL, method, request headers, status, every response header, start time UTC, duration, bytes, SHA-256) and one line in the append-only `requests.jsonl`. Quarantined bodies are evidence of what was refused; they never feed ingestion.

**Write order per request (crash-safe):** (1) an `intent` line (unit, attempt, URL) is appended BEFORE the request is sent; (2) the body and its `.meta.json` are created (exclusive create); (3) the `request` line is appended. Only a `request` line makes a body usable.

**Resume (also after a kill, a crash or a power loss):** rerun the same `--execute` command. Before anything else the tool recovers the directory, visibly:
- **Torn last ledger line** (the last append was interrupted, so the ledger does not end with a newline): those bytes are copied verbatim to `ledger-torn-NNN.bin`, the ledger is cut back to its last complete line, and a `torn_tail_recovered` event (offset, length, SHA-256) is appended. Only the final, unterminated segment is handled this way. An unparseable COMPLETE line anywhere STOPs (`unparseable ledger line`); report it, never edit the ledger.
- **Orphans** (a body or `.meta.json` under `accepted/`, `notfound/` or `quarantine/` that no `request` line names): moved, never adopted, to `orphans/<dir>/<name>`, with an `orphan` event. Orphaned bodies are never ingested.
- **Interrupted attempts** (an `intent` without a `request` line): an `interrupted` event is appended. The attempt still counts against the request cap, because the request may have been sent.
- **Interrupted recovery** (the process died during a previous recovery, between copying or moving a file and recording it): every `orphans/**` file or `ledger-torn-*.bin` without its event gets the event now, marked `late: true`. If the death came after the torn bytes were copied but before the ledger was cut back, the still-present torn tail is preserved again under the next number (`ledger-torn-002.bin`); both copies are recorded.

Recovery sends no request, so the request cap does not limit it. The planned-request cap (`--max-requests`) is still checked BEFORE any ledger write, so a refused plan leaves the directory untouched.

Then accepted units are skipped, recorded splits are followed, and the unit is re-requested. New attempt numbers are 1 + the highest attempt in the ledger AND on disk (including orphans), so nothing is ever overwritten. Lines `RECOVERED: ...` report each recovery. Changing the seeds or the batch size after the first run is refused. The gate (step 4) never repairs anything: it FAILS on a torn ledger, an unrecorded body, or a recovery file without its event, and tells you to rerun the enrichment tool once.

**Expected success output:** possibly `RECOVERED: ...` lines first, then one line per unit (`ACCEPTED y2022-b001: HTTP 200, <n> bytes`; Crossref also `NOTFOUND ...`), possibly `SPLIT ...` or `RETRY ...` lines, then `COMPLETE openalex: ...` / `COMPLETE crossref: ...`; exit 0. Time: at least about D seconds for Crossref (1,500 DOIs: 25 minutes or more); about a minute for OpenAlex.

| Failure (exit 1, `STOP: ...`) | What to do |
|---|---|
| a traceback, a kill, a closed terminal, a power loss | Rerun the same command; recovery runs first (see above). |
| `retries exhausted`, transport errors (`IncompleteRead`, `BadStatusLine`, `ShortBody`) | Wait (an hour or a day), rerun the same command (resume). |
| `X-RateLimit-Remaining is 0` | Daily keyless budget used; rerun tomorrow. |
| `HTTP 403 (blocked)` | Stop all Crossref/OpenAlex requests; report to the orchestrator. |
| `is not in the batch`, `does not match the requested`, `unexpected shape`, `invalid JSON`, `cannot be split` | **Anomaly for one unit; the whole run stops by design (fail-closed).** The body is in `quarantine/`. Rerunning sends the same request once more (it may have been transient). If it stops again, escalate: send the orchestrator the unit id, DOI(s), the quarantined file path and its `.meta.json`. The human decides (for example: wait and retry later, or approve a separate, explicit and recorded exclusion change to this tooling, which does not exist yet). Never edit the ledger, delete files or change the seeds to get past it. Until then the gate FAILS on the missing DOI coverage. |
| `unparseable x-rate-limit-*` / `HTTP 200 Crossref response carries no x-rate-limit-* headers` | Crossref changed its headers; report (the parser is deliberately strict). |
| `unparseable ledger line` (a complete line) | Do not edit the ledger; report it. |
| `cannot move orphan ... already exists` | Report; an earlier recovery left a file with the same name (should not happen). |
| `cumulative request cap` / `byte cap` / `exceed --max-requests` | Read the dry run; raising a cap is your explicit decision. |
| `resume refused` | Seeds or batching changed; use the original parameters or a new evidence directory. |
| `HUMAN-RUN ONLY` | Run it in your own terminal. |

## 5. Step 4 - validation gate and hadoop run configuration (HUMAN, offline)

```
python3 -I "$REPO/datasets/scripts/validate_integration_evidence.py" --evidence-dir "$EV"              # all checks, writes nothing
python3 -I "$REPO/datasets/scripts/validate_integration_evidence.py" --evidence-dir "$EV" --execute    # writes EV/hadoop-input-<span>/
```

Checks (any failure: `GATE FAIL: ...`, exit 1, nothing written):
- limits are read from `modules/hadoop/conf/kdd2023-sample.run.conf` (`--template-run-conf`); `maxInputBytes` must be 16,777,216 and `maxEnvelopeBytes` 1,048,576 (HA10), the other limits are applied as configured;
- release files re-hashed (publisher MD5, recorded SHA-256, bytes);
- every `dblp/` file re-hashed; every XML file re-parsed with the DTD and holding exactly its records (key, SHA-256) from `selected-records.tsv`; records <= maxRecordBytes; prolog <= maxPrologBytes; DTD copy byte-identical, <= maxDtdBytes, entity rule; count identities;
- ledgers (read-only): each ends with a complete line; every stored body has a `request` line; every `orphans/**` file and `ledger-torn-*.bin` has its recovery event. All recovery files on disk and all recovery events (orphans, late events, interrupted attempts, torn tails) are listed in `gate-report.json`;
- OpenAlex: every accepted body re-hashed and re-checked with the retrieval rules; every request DOI of the span covered exactly once (found / not found / listed unrequestable);
- Crossref: every accepted body re-hashed and re-checked; every request DOI covered exactly once (accepted or 404);
- no selected file lies under `quarantine/` or `orphans/` or lacks an accepted ledger line;
- each role (`dblp-xml`, `openalex-envelope`, `crossref-envelope`) has at least one file in the chosen span. Hadoop refuses an empty file list, and omitting a source would silently drop it, so an empty role is a FAIL (for example if every Crossref DOI returned 404);
- ORCID sidecar `datasets/samples/orcid/orcid-minimised.json` unchanged (11,458 bytes, SHA-256 `efb123d1...a5be`).

Incomplete enrichment is a FAIL (resume step 3), never a reason to fall back.

**Size gate on ACTUAL bytes:** XML files of the span years + DTD + accepted OpenAlex responses of the span years + Crossref envelopes (built here, packed <= 1 MiB, never splitting an item) + the ORCID copy. Every envelope <= 1,048,576; DTD <= maxDtdBytes; total <= 16,777,216. If 2021-2023 does not fit, the COMPLETE 2022-2023 set is tried (`fallback_applied: true`, sample `integration-kdd-2022-2023`); if that does not fit either: `GATE STOP` (exit 3). No file is shortened and no work is dropped.

With `--execute` it writes `EV/hadoop-input-<span>/`:
- `run.conf` (hadoop-run-config-v1): `route = xml`, the declared charset, `entityTable { file, sha256 }` and the OpenAlex/Crossref/ORCID file lists, every path relative to `--input-root EV`. The `scholarchain` and `scholarchainHadoop` blocks are copied unchanged from the template. The source snapshot labels are `openalex-api-by-dblp-doi-<first day>[-<last day>]` and `crossref-api-by-dblp-doi-<first day>[-<last day>]`, from the ACTUAL UTC start days of the first and last accepted / not-found response for units owned by the chosen span (responses for 2021 units do not count under the 2022-2023 fallback; the evidence directory date is not used); the basis is stated in `run.conf` and `gate-report.json`. ORCID keeps its original label `orcid-api-minimised`.
- `input-files.tsv` (role, path, bytes, SHA-256, year);
- `crossref/crossref-works-<year>-e<NNN>.json`;
- `orcid/orcid-minimised.json` (byte-identical copy of the retained sidecar);
- `crossref-envelope-items.tsv` (envelope, DOI, raw file, raw SHA-256);
- `gate-report.json`.

It then re-stats and re-hashes every listed file and re-checks the on-disk total.

**Expected success output:** `GATE PASS: span 2021-2023 (integration-kdd-2021-2023), <k> files, <bytes> of 16777216 bytes; works {...}; openalex {...}; crossref {...}` and `WROTE EV/hadoop-input-2021-2023 (run.conf sha256 ...)`; exit 0.

| Failure | What to do |
|---|---|
| `ledger ends with a complete line` / `every stored body has a ledger request line` / `has its recovery event` | An enrichment run (or its recovery) was interrupted. Rerun that enrichment tool once (it recovers and records), then the gate. |
| `every request DOI of the span accounted for` | Enrichment incomplete; resume step 3 (see the anomaly escalation in section 4). |
| `role ... has at least one file` | A source has no usable data in the span; report (human decision; no source is silently dropped). |
| any `SHA-256`, `bytes` or `re-check` failure | Evidence changed after it was recorded; stop and report. |
| exit 3, `GATE STOP` | No complete span fits 16 MiB; human decision. |

The later hadoop command (NOT run by any of these tools; it belongs to a separate, approved hadoop run):
```
RunIngestion --config "$EV/hadoop-input-<span>/run.conf" --input-root "$EV" --out OUT --repo REPO
```
This would be the first real native-XML run (J01). The 15-work Phase 3 sample is SPARQL JSON and is no evidence of XML parsing at scale.

## 6. Limits (stated separately)

| Kind | Limit | Value | Where enforced |
|---|---|---|---|
| Hadoop | aggregate input over every file of a run | 16,777,216 B (16 MiB) | step 2 (planning on actual XML+DTD+ORCID), step 4 (all actual files) |
| Hadoop | per envelope file (`openalex-envelope`, `crossref-envelope`, `orcid-envelope`) | 1,048,576 B (1 MiB) | step 3 (OpenAlex accept rule), step 4 |
| Hadoop | per DBLP XML record (scanner maxRecordBytes) | 1,048,576 B | steps 2 and 4 |
| Hadoop | per XML file prolog (maxPrologBytes) | 65,536 B | steps 2 and 4 |
| Hadoop | entity table (maxDtdBytes / maxDtdEntities) | 1,048,576 B / 4,096 | steps 2 and 4 |
| Hadoop | `dblp-xml` per-file limit | none (counts toward 16 MiB); layout target 1 MiB per file | step 2 |
| Hadoop | every role non-empty | at least one file per role | step 4 |
| XML | decompressed bytes read from the release | 10,000,000,000 | step 2 |
| XML | buffered size of ANY top-level record, selected or not | 16,777,216 B | step 2 |
| XML | element nesting depth | 32 | step 2 |
| XML/DTD | entity expansion | every general entity must be one character reference (`<!ENTITY n "&#N;">`), checked statically and again at parse time; external general/parameter entities refused; internal DTD subset refused; `PUBLIC` DOCTYPE refused; undeclared entity stops the run; the DTD is supplied only from the verified local file, once, for the DOCTYPE system ID, and read in its text-declaration encoding or else the document's | step 2 |
| Download | release / DTD / each `.md5` | 1,150,000,000 / 65,536 / 4,096 B | step 1 |
| OpenAlex | requests / total bytes / per response / spacing | 300 / 134,217,728 / 4,194,304 B / >= 1 s | step 3 |
| Crossref | requests / total bytes / per response / spacing | 3,000 / 268,435,456 / 2,097,152 B / >= max(1 s, header rate) | step 3 |

Bytes-per-work figures (Phase 3: OpenAlex about 6,007 B/DOI, Crossref projected about 2,435 B/DOI) are planning aids only. They suggest that about 1,500-1,900 selected works could exceed 16 MiB once enriched, so the 2022-2023 fallback is plausible. Only the gate's actual sizes decide.

## 7. ORCID (retained, no retrieval)

`datasets/samples/orcid/orcid-minimised.json` (11,458 bytes, SHA-256 `efb123d125aa0fba2a021541a04bf942e60fb202ced6b73dd4513c397ddca5be`) is used unchanged. Original provenance: `dataset-manifest.yaml` `datasets.orcid.inputs[orcid-api-candidates]`, `samples/orcid/raw-retrieval-log.tsv`, `samples/orcid/README.md` and `samples/SAMPLES.md` (human run 2026-11-08, anonymous ORCID public API v3.0, terms accepted by the human; raw responses in `/home/logan/scholarchain-evidence/orcid-raw`). Step 4 places a byte-identical copy in `hadoop-input-<span>/orcid/`, because hadoop reads inputs below one input root. Scope caveat: the 10 iDs come from the 15 KDD-2023 Phase 3 works; this is no ORCID coverage claim for the new sample. Retaining the file does not resolve the anonymous-vs-credentials question (old D9 discrepancy).

## 8. Into Git later (after acquisition and manifest review; nothing now)

After review, these may be committed: `seeds/seed-dois.tsv`, `seeds/request-dois.tsv`, `dblp/selection-report.json`, `dblp/selection-exclusions.tsv`, `dblp/selected-records.tsv`, the provenance files, and `hadoop-input-<span>/run.conf` + `input-files.tsv`. Raw responses and the release stay outside Git (decision D11 default). dataset-engineer then writes a new manifest version that moves the entries to `acquisition_state: acquired`, with per-file paths, bytes, SHA-256, counts and the evidence root.

## 9. Licences

| Source | Licence | Status |
|---|---|---|
| DBLP release and DTD | CC0 1.0 | VERIFIED (manifest `datasets.dblp.license`; release page) |
| OpenAlex API records | CC0 1.0 | VERIFIED (manifest `datasets.openalex.license`) |
| Crossref API metadata | facts treated as CC0; abstracts excepted | VERIFIED (manifest). Raw single-work bodies may contain abstracts: kept outside Git, never put into hadoop inputs, never redistributed. |
| ORCID sidecar | ORCID Public APIs Terms of Service; personal data | retained unchanged (terms accepted 2026-11-08) |

## 10. Decisions (status)

| # | Decision | Status |
|---|---|---|
| D1 | SPARQL count probe | WITHDRAWN by HA10 (XML route only; counts come from the verified XML snapshot) |
| D2 | Years | HA10: 2021-2023; fallback to the complete 2022-2023 set only if the limits require it; no 2020 |
| D3 | Record classes | HA10: research papers with DOIs; implemented as section 3.1 (open: a volume restriction after seeing the report, if wanted) |
| D4 | DBLP route | HA10: pinned XML release 2026-11-01 |
| D5 | OpenAlex | HA10: keyless single-page batches |
| D6 | Crossref | HA10: public pool, no mailto |
| D7 | Who runs network steps | the human, in their own terminal |
| D8 | Evidence path | HA10: `/home/logan/scholarchain-evidence/integration-kdd-2021-2023-<YYYYMMDD>[-N]/`, non-overwriting |
| D9 | ORCID | HA10: sidecar retained unchanged; credential discrepancy still open |
| D10 | Limits | HA10: 16 MiB aggregate and 1 MiB envelope kept |
| D11 | Raw responses in Git | default outside Git (open) |
| D12 | Tooling | done (this preparation) |
| D13 | Classification | integration sample only |
| D14 | Anomalous DOI that keeps stopping enrichment | open: human escalation per section 4; no exclusion mechanism exists (default fail-closed) |

## 11. Not settled without the real snapshot

- Every count: works per year, exclusions per reason, DOI coverage, multi-DOI, shared-DOI and first-link-malformed records, and how many selected records are keynotes, tutorials or workshop papers (visible only through the crossref-volume and page-count tables).
- Whether 2021-2023 fits 16 MiB or the 2022-2023 fallback applies (actual XML bytes per KDD record and actual OpenAlex/Crossref response sizes).
- The release's declared encoding and DOCTYPE system ID (expected ISO-8859-1 and `dblp.dtd`); whether the DTD has a text declaration or non-ASCII bytes; whether every general entity of `dblp-2023-06-28.dtd` is a single character reference (the tools and hadoop both refuse otherwise); whether a `.md5` is served beside the DTD.
- Decompressed size of the release and the runtime of step 2.
- OpenAlex not-found and duplicate rates; Crossref 404 rate; the real `x-rate-limit-*` values; whether Crossref answers alias DOIs with redirects (refused and reported if so).

## 12. Risks

- The key prefix is not the dblp stream; differences are not measured (no SPARQL route).
- Venue-based selection underestimates cross-venue collaboration; surnames above ER `maxBlockSize` 200 will abstain.
- Live APIs change; the stored raw bodies with timestamps are the only record of what was received.
- One persistently anomalous DOI blocks completion until a human decision (fail-closed by design).
- This is the first real native-XML parse in hadoop, so parser gaps may surface in J01. The dataset tools check hadoop's scanner rule for selected records, but not J01 itself.
