# ScholarChain raw schema notes

Owner: dataset-engineer. These notes describe the RAW fields as delivered by each source. Parsing is
hadoop-engineer's job and match policy is entity-resolution-engineer's; nothing here decides either.

| Source | SourceType | Bulk format (pinned snapshot) | Committed sample format | Note |
|---|---|---|---|---|
| dblp | `DBLP` | XML per `dblp.dtd` (2023-06-28), gzip, release `dblp.xml.2026-11-01` | SPARQL results JSON (dblp RDF schema) | [dblp.md](dblp.md) |
| OpenAlex | `OPENALEX` | JSON Lines, gzip parts, release 2026-10-14 | API list JSON (`select`ed fields) | [openalex.md](openalex.md) |
| Crossref | `CROSSREF` | JSON Lines, gzip parts, March 2026 file | REST API list JSON (`select`ed, no abstract) | [crossref.md](crossref.md) |
| ORCID | `ORCID` | XML (schema 3.0), tar.gz, `ORCID_2026_10` | none yet (BLOCKED); derived iD list only | [orcid.md](orcid.md) |

## Identifiers: two separate roles

These are aligned with the core `SourceRecordId` contract, as confirmed by the orchestrator (review finding F9).

**Source-record ids** name the record a source delivered. They use ONLY the SourceType namespaces:

| SourceType | source-record id | example |
|---|---|---|
| `DBLP` | `dblp:<record key as given>` (also the ScholarChain work identity) | `dblp:conf/kdd/00010PK23` |
| `OPENALEX` | `openalex:<OpenAlex id as given>` | `openalex:W4385568166` |
| `CROSSREF` | `crossref:<DOI as given in the Crossref record>` | `crossref:10.1145/3580305.3599222` |
| `ORCID` | `orcid:<iD>` | `orcid:0000-0002-1825-0097` |

**Enrichment identifier schemes** are external identifiers carried inside records. They are never source-record namespaces and never replace the DBLP work identity. The keys equal the core `IdentifierScheme` tokens:
- `doi`: compared lower-cased, without the resolver prefix
- `dblp-pid`: dblp person pages, `https://dblp.org/pid/<pid>`
- `openalex`: any OpenAlex id asserted inside a record; the id prefix gives the entity kind (W work, A author, I institution, S source)
- `orcid`: an iD asserted by another source
- `ror`, `crossref-member`, `arxiv`, `issn`, `isbn` (domain-engineer is adding `issn` and `isbn` to core)

Each enrichment identifier is kept with its provenance: the source, the snapshot or retrieval time, the source-record id it came from, and the retrieval step.

## Sample versus bulk

The committed samples come from live APIs, so their field shapes match the API responses. The bulk snapshots
are close but not identical. Differences are listed in each note. Hadoop parsers must target the bulk formats.
