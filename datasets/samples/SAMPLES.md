# ScholarChain repository samples

Owner: dataset-engineer. These are real, small, public, uncompressed records. Nothing here is synthetic.

**Limits (human ruling 6):**
- at most 100 records per source
- at most 1 MB per file
- at most 5 MB in total
- no credentials, API keys or e-mail addresses were sent

`scripts/validate_samples.py` enforces the limits. Per-file SHA-256 records are in each `PROVENANCE.tsv` and in `datasets/checksums/SHA256SUMS`.

**Important:** every sample comes from a LIVE service at the stated time, not from the pinned bulk snapshots. Re-running a script gives the same selection rule but may return different bytes. The checksums pin this retrieval only.

**Re-runs are staged:** `sample-*.sh --execute` writes every response and the new `PROVENANCE.tsv` to a private temporary directory. It moves them into `samples/<source>/` only after every request and check succeeded, with `PROVENANCE.tsv` last. A failed run leaves the committed files untouched. Sample requests never follow HTTP redirects.

The committed responses were retrieved before staging was added. They were not re-fetched for it.

## Linkage chain

```
dblp SPARQL (15 KDD 2023 works) --DOI--> Crossref REST (15) --+
                                 --DOI--> OpenAlex API (15) --+--ORCID iDs--> orcid-candidates.json (88 iDs, derived)
                                                                              --> ORCID API (10 iDs, human-run 2026-11-08) --> orcid-minimised.json
```

## Per-source detail

### dblp: `samples/dblp/`

**Why SPARQL:**
- `dblp.org/search/publ/api` and `dblp.org/rec/<key>.xml` answered with an Anubis bot challenge (HTTP 202) on 2026-11-07. It was not solved or bypassed.
- `https://sparql.dblp.org/sparql` states "all dblp metadata released as open data under CC0 1.0 license".

**Selection:** `scripts/queries/dblp-works.rq` takes works in stream `https://dblp.org/streams/conf/kdd` with `STR(year) = "2023"` that have a `dblp:doi`, `ORDER BY ?publ`, `LIMIT 15`. `dblp-authorships.rq` returns all author signatures of exactly those works, `ORDER BY ?publ ?ordinal`, `LIMIT 100`. 84 rows came back, so the result was not truncated.

**Retrieval:** both queries are HTTP GETs with `query=<file contents>`, `Accept: application/sparql-results+json`.

| file | retrieved (UTC) | status | bytes | sha256 | records |
|---|---|---|---|---|---|
| dblp-kdd2023-works.sparql.json | 2026-11-07T23:43:35Z | 200 | 9853 | `32f976c9494c79a0098f173ab5980a3d978c4dc70a0838e37b9e7c60bfb1011c` | 15 works |
| dblp-kdd2023-authorships.sparql.json | 2026-11-07T23:43:37Z | 200 | 30566 | `d9a825e6973c8894979f2290847a94c0c89e07605945ac4ac76e6cca7272d47d` | 84 signature rows |
| seed-dois.txt (DERIVED) | 2026-11-07 | - | 475 | `750f2707d1d495793206c09180475e0edc97346bfafbc71a7d15f1b8bf9f5305` | 15 DOIs |

The query files have SHA-256 `dbda0ea3…cdb37` (works) and `4f6ba76f…da905` (authorships); the full values are in `PROVENANCE.tsv`.

**Bias:** ordering by dblp key picks keys that start with digits, which come from first authors with homonym numbers such as `0001`. The sample is not representative of KDD 2023.

**Format:** this is SPARQL JSON, not native dblp XML. It is NOT evidence that native DBLP XML parsing has been tested.

**Not acquired:** a native dblp XML sample. It needs the human-run release download plus `extract_dblp_sample.py --keys-from-sparql ... --max-records 15 --max-output-bytes 1000000`. The exact commands are in the manifest under `datasets.dblp.inputs[dblp-native-xml-sample]`.

### Crossref: `samples/crossref/`

**Selection:** the 15 DOIs of `dblp/seed-dois.txt`, in one GET:
`https://api.crossref.org/works?filter=doi:<d1>,…,doi:<d15>&rows=15&select=DOI,type,title,author,issued,published,container-title,event,publisher,member,prefix,page,ISBN,ISSN,references-count,is-referenced-by-count,license,update-to,relation`

`abstract` is deliberately not selected, because abstracts may be under publisher or author copyright.

| file | retrieved (UTC) | status | bytes | sha256 | records |
|---|---|---|---|---|---|
| crossref-works-by-dblp-doi.json | 2026-11-07T23:44:16Z | 200 | 36530 | `0ee26cf76938b8693041ca30bf521a7029817c671251a7994a665a68aecd334b` | 15 works |

### OpenAlex: `samples/openalex/`

**Selection:** the same 15 DOIs, in one keyless GET:
`https://api.openalex.org/works?filter=doi:<d1>|…|<d15>&per-page=15&select=id,doi,display_name,publication_year,type,ids,authorships,primary_location`

| file | retrieved (UTC) | status | bytes | sha256 | records |
|---|---|---|---|---|---|
| openalex-works-by-dblp-doi.json | 2026-11-07T23:43:57Z | 200 | 90107 | `811c6cb1b5b9766520ca94abd9bee84c854f3e81e325530e97b75f30412e84d7` | 15 works |

### ORCID: `samples/orcid/`

`orcid-candidates.json` is DERIVED locally by `scripts/derive_orcid_candidates.py` from the three samples above. No ORCID service was contacted.
- Size: 46790 bytes. SHA-256 `e4c083ed54a7aa9365b8b0b3a884ff820b24602504f575a5c82eefdf874cb1de`. It was regenerated on 2026-11-07 for review finding F9, from the same committed samples; no new retrieval was made.
- It lists 88 iDs, each with the sample records that assert it.
- Each `record_id` is a core source-record id: `dblp:<key>`, `crossref:<DOI as given>` or `openalex:<W id>`. `doi` is only an enrichment identifier, never a source-record namespace.

The iDs above come from DBLP, Crossref and OpenAlex. They do not count as an ORCID-source sample.

**ORCID-source sample (acquired 2026-11-08):**
- **Terms:** ORCID Public APIs Terms of Service, accepted by the human for this non-commercial course project, 2026-11-08 (evidence `orcid-public-client-tos`).
- **Run:** the human ran `sample-orcid.sh --execute --max 10` in their own terminal. The anonymous public API v3.0 was used, with no credentials or tokens.
- **Selection:** the first 10 checksum-valid candidates of `orcid-candidates.json`, sorted by iD (candidates SHA-256 `e4c083ed…`).
- **Requests:** 30 GETs (`/personal-details`, `/works`, `/employments` per iD), all HTTP 200, 2026-11-08T17:59:04Z to 17:59:44Z, 1,066,945 raw bytes.
- **Raw responses:** outside the repository (the human's evidence directory, `orcid-raw/`). They are never committed.

| file | bytes | sha256 | content |
|---|---|---|---|
| orcid-minimised.json | 11458 | `efb123d125aa0fba2a021541a04bf942e60fb202ced6b73dd4513c397ddca5be` | 10 records: iD, public name (given, family, credit), work DOIs with relationship `self`, employment organisation name + disambiguated id/source |
| raw-retrieval-log.tsv | 7483 | (see `checksums/SHA256SUMS`) | URL, UTC time, status, content type, bytes and SHA-256 of each of the 30 raw responses, plus `#selection` and `#terms` lines |

**Verification:** dataset-engineer checked all 30 raw hashes and sizes against the log, and re-ran `minimise_orcid.py` on the raw responses; the result is byte-identical to `orcid-minimised.json`. Strict manifest validation repeats both checks.

**Not kept:** e-mails, biography, addresses, keywords, researcher URLs, other names, dates, role titles, departments and non-`self` DOIs. The 57 GB Public Data File was not used.

## Attribution

All records are bibliographic metadata.

- **dblp:** CC0 1.0. Source: dblp computer science bibliography, Schloss Dagstuhl - Leibniz Center for Informatics, https://dblp.org (dblp asks for a link).
- **Crossref:** metadata deposited by Crossref members (here ACM). Crossref states it is reusable without restriction, abstracts excepted. https://www.crossref.org
- **OpenAlex:** CC0. https://openalex.org
- **ORCID:** `orcid-minimised.json` contains public data from the ORCID Registry (https://orcid.org), retrieved through the ORCID public API on 2026-11-08 under the ORCID Public APIs Terms of Service, which the human accepted for this non-commercial course project. Data source: ORCID. The data is not CC0; use is limited to public Registry data under those terms. The individuals' rights of privacy and publicity still apply.

## Personal data, correction and removal procedure

The samples contain researcher names, ORCID iDs, affiliations and institution identifiers. That is personal data from the public scholarly record. They contain no e-mails, addresses, biographies, keywords or URLs about people, and `validate_samples.py` rejects such keys.

To correct or remove data about a person:
1. **Report:** anyone can ask the repository owner (human architect) to correct or remove records about a person. The request names the person or ORCID iD and the affected file. Do not put the requester's contact details in Git.
2. **Route:** the orchestrator routes the request to dataset-engineer. Removing data from a committed sample is data destruction, so the human must approve it.
3. **Remove:** dataset-engineer removes the person's data from every sample file. The options are re-running the sample scripts with that DOI or iD excluded, or, for a verbatim response, replacing the file with a newly retrieved response that excludes it. dataset-engineer then:
   - regenerates `seed-dois.txt` and `orcid-candidates.json`
   - for ORCID: removes the person's record from `orcid-minimised.json` by re-running `minimise_orcid.py` without that iD; deletes the person's raw responses from the evidence directory (`orcid-raw/`, a human action); updates the manifest selection, `raw_evidence` list, derived-sample hash and record count; and notes the exclusion in the retrieval provenance
   - updates each `PROVENANCE.tsv` and `checksums/SHA256SUMS`
   - records the change, without the removed data, in the manifest version note
4. **Validate:** `validate_samples.py`, `sha256sum -c` and `validate_manifest.py --mode structural` must pass.
5. **History:** Git history still holds earlier versions. Rewriting history is a human-only action and is forbidden after submission (course rules). The human decides whether it is needed.
6. **Upstream:** source errors are reported to the upstream service (dblp, Crossref member, OpenAlex at privacy@openalex.org, ORCID). ScholarChain does not "fix" upstream facts locally.
