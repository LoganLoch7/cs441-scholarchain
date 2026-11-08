# OpenAlex raw schema notes

**Sources:** help.openalex.org "Snapshot" and "Sync" pages, and `s3://openalex/data/jsonl/works/manifest.json` (release 2026-10-14). All were retrieved 2026-11-07; hashes are in the manifest `terms_evidence`.

## 1. Bulk snapshot

- **Layout:** `s3://openalex/data/jsonl/<entity>/updated_date=YYYY-MM-DD/part_NNNN.gz`. Each file is gzip JSON Lines, one entity per line, with at most 400,000 records per part file. Parquet copies sit under `data/parquet/`.
- **Manifests:** per entity at `data/jsonl/<entity>/manifest.json`, with `date`, `format`, `entity`, `record_count`, `content_length` and a `files[]` list of `{url, meta.content_length, meta.record_count}`.
  - The manifest is written after the data, so its presence means the format is complete.
- **Deletions:** `works/deleted_ids.csv.gz` is the works deletion log. `merged_ids.csv.gz` maps merged-away ids; it reaches the public bucket "with the next quarterly release".
- **Record shape:** "the same shape the API returns", so the API field dictionaries apply.
- **Differences from the API:**
  - The snapshot includes the expansion corpus (`is_xpac`).
  - `content_urls` exists only in the API.
  - The API updates continuously.

## 2. Committed sample: `/works` list response

File `openalex-works-by-dblp-doi.json` has top-level `meta` (`count`, …) and `results[]`. Each result is limited by `select=id,doi,display_name,publication_year,type,ids,authorships,primary_location`:

| field | type / example | linkage use |
|---|---|---|
| `id` | `https://openalex.org/W…` | `openalex:W…` |
| `doi` | `https://doi.org/10.1145/…` | DOI join to `dblp:` works |
| `display_name` | title string | title similarity |
| `publication_year` | int | year distance |
| `type` | `conference-paper` in this sample | type compatibility |
| `ids` | object; only `openalex` and `doi` observed here | extra identifiers |
| `primary_location.source` | `{id, display_name, type, issn, issn_l, host_organization, host_organization_name, is_core, is_oa, is_in_doaj, …}` | venue compatibility |
| `authorships[]` | see below | author linkage |

The `authorships[]` keys observed in the sample are `author_position`, `author {id, display_name, orcid, observed_orcids}`, `institutions[] {id, display_name, ror, country_code, type, lineage}`, `countries`, `is_corresponding`, `raw_author_name`, `raw_affiliation_strings`, `affiliations`, and `raw_orcid`, which was added in the 2026-04-29 release.

Counts: 15 works, 84 authorships, and 84 authorships carrying `author.orcid`.

**Caution:** `author.id` is an algorithmic profile, and OpenAlex says profiles "sometimes get things wrong". Treat it as a candidate, never as identity proof.
