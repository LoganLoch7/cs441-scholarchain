# samples/orcid

- `orcid-candidates.json`: DERIVED from the dblp, Crossref and OpenAlex samples. It is not ORCID-source data.
- `orcid-minimised.json`: ORCID-source sample of 10 records, retrieved by the human on 2026-11-08 through the ORCID public API, minimised by `scripts/minimise_orcid.py`. Raw responses are kept outside the repository.
- `raw-retrieval-log.tsv`: one line per raw response (URL, UTC time, status, bytes, SHA-256), plus `#selection` and `#terms` lines.

See `../SAMPLES.md` for terms, attribution and the removal procedure.
