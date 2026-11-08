# Crossref raw schema notes

**Sources:** the Crossref REST API documentation and the public data file page (retrieved 2026-11-07), plus the observed sample. Hashes are in the manifest `terms_evidence`.

## 1. Bulk public data file (March 2026)

The file is JSON Lines in 35,909 `*.jsonl.gz` part files, per the Academic Torrents listing. Each line is one work, in the same shape as the REST API `message` of `/works/{doi}`. It includes fields the sample does not select, such as `reference`, `abstract`, `link` and `funder`.

`abstract` is subject to publisher or author copyright. Do not copy it into the repository.

## 2. Committed sample: `/works?filter=doi:…` list response

File `crossref-works-by-dblp-doi.json`: `{status, message-type: "work-list", message: {total-results, items[]}}`.
`select` = `DOI,type,title,author,issued,published,container-title,event,publisher,member,prefix,page,ISBN,ISSN,references-count,is-referenced-by-count,license,update-to,relation`. Fields absent from a record are omitted. `update-to`, `relation`, `ISBN` and `ISSN` did not occur in this sample.

| field | type / example | linkage use |
|---|---|---|
| `DOI` | `10.1145/3580305.3599532` | source-record id `crossref:<DOI as given>`; also the `doi` enrichment identifier (lower-cased) used as the join key |
| `title` | list of strings | title similarity |
| `author[]` | `{given, family, sequence: first/additional, affiliation[], role, ORCID: "https://orcid.org/…", authenticated-orcid: bool}` | author sequence, ORCID evidence |
| `issued` / `published` | `{date-parts: [[year, month, day]]}` (parts may be missing) | year |
| `container-title` | list, e.g. proceedings title | venue |
| `event` | `{name, acronym, location, sponsor[]}` (keys observed here) | venue |
| `type` | `proceedings-article` in this sample (OpenAlex says `conference-paper`) | type compatibility |
| `publisher`, `member`, `prefix` | strings | provenance |
| `page` | string | tie-breaker |
| `references-count`, `is-referenced-by-count` | int | context only |
| `license[]` | `{URL, start, delay-in-days, content-version}` | licence of the *work*, not of the metadata |

**Observed:** 15 works and 84 authors with `ORCID`. `authenticated-orcid` is `false` for all 84, so in this sample every iD was asserted by the depositor, not authenticated by the author.

`authenticated-orcid: true` means the author authenticated the iD; `false` means it was asserted by the depositor.

**Select name pitfall:** the select name is `references-count`. `reference-count` is rejected with HTTP 400.
