# dblp raw schema notes

Sources:
- `https://dblp.org/xml/dblp.dtd`, retrieved 2026-11-07T20:34:59Z, SHA-256 `2d864498f9eef9298662df11e3874171ff24cd4a21ab5974f1369c90acdb1ef6`. The header says "Date of this DTD file: May 10, 2023".
- `https://dblp.org/xml/CHANGES.txt`, which lists "DTD changes of June 28, 2023".
- The release page names the schema `https://doi.org/10.4230/dblp.xml.dtd.2023-06-28`.

The DTD itself is not committed. `fetch-dblp-release.sh` downloads it next to the dump.

## 1. Bulk XML (pinned release `dblp-2026-11-01.xml.gz`)

- **Document:** one root `<dblp mdate=…>` element. Its children are top-level records: `article`, `inproceedings`, `proceedings`, `book`, `incollection`, `phdthesis`, `mastersthesis`, `www`, `person`, `data`.
- **Record attributes:** `key` (REQUIRED, the dblp key, e.g. `conf/kdd/00010PK23`), `mdate` (last modification date), `publtype` (NMTOKENS), `cdate`. `article` also has `reviewid` and `rating`.
- **Record fields:** repeatable, in any order, all optional per the DTD: `author`, `editor`, `title`, `booktitle`, `pages`, `year`, `address`, `journal`, `volume`, `number`, `month`, `url`, `ee`, `cdrom`, `cite`, `publisher`, `note`, `crossref`, `isbn`, `series`, `school`, `chapter`, `publnr`, `stream`, `rel`.
- **`author` / `editor`:** PCDATA in the order printed on the paper. Attributes are `orcid`, `aux`, `bibtex`, `label` and `type`.
  - Homonyms carry a numeric suffix in the name string (e.g. `Wei Wang 0001`).
  - The same researcher can appear under name variants; `www` records with `key` `homepages/...` group a person's names.
- **`title`:** mixed content. It can contain `<i>`, `<sub>`, `<sup>` and `<tt>`, so the parser must keep inner text. Titles usually end with a period.
- **`ee`:** electronic edition URLs. DOIs appear as `https://doi.org/<doi>`. Attributes are `type` (e.g. `oa`), `aux` and `label`.
- **`year`:** publication year as text.
- **`crossref`:** for `inproceedings`, the key of the parent `proceedings` record.
- **`stream`** and **`rel`:** added in 2023 (see CHANGES.txt).
  - `stream` refers to a journal or conference series.
  - `rel` links related records and carries a `sort` attribute.
- **Characters:** dblp.xml has historically declared ISO-8859-1; confirm this on the 2026-11-01 file when the human downloads it. It uses named character entities defined in the DTD (68 `<!ENTITY` declarations, e.g. `&uuml;`). A parser must load the DTD (`extract_dblp_sample.py` does this with expat) or the parse fails on undefined entities.
- **Record boundaries:** records sit on separate lines but can be long. A MapReduce input format must synchronise on top-level start tags and must not split a record (README:2243).

## 2. Committed sample: SPARQL results JSON

**This sample is SPARQL JSON from the dblp RDF schema, not native dblp XML.** It is NOT evidence that native DBLP XML parsing has been tested. A native XML twin of the same 15 records can be produced only by the human-run route recorded in the manifest (`datasets.dblp.inputs[dblp-native-xml-sample]`).

**Endpoint:** `https://sparql.dblp.org/sparql`. Queries: `scripts/queries/dblp-works.rq` and `dblp-authorships.rq`. RDF schema prefix: `dblp: <https://dblp.org/rdf/schema#>`.

`dblp-kdd2023-works.sparql.json`, one binding per work:

| variable | RDF property | example | XML counterpart |
|---|---|---|---|
| `publ` | (subject IRI) | `https://dblp.org/rec/conf/kdd/00010PK23` | `key` = IRI path after `/rec/` |
| `title` | `dblp:title` | `κHGCN: Tree-likeness Modeling …` | `<title>` (markup flattened) |
| `doi` | `dblp:doi` | `https://doi.org/10.1145/3580305.3599532` | `<ee>` doi.org link |
| `year` | `dblp:yearOfPublication` (xsd:gYear) | `2023` | `<year>` |
| `type` | `dblp:bibtexType` | `bibtex#Inproceedings` | element name |
| `stream` | `dblp:publishedInStream` | `https://dblp.org/streams/conf/kdd` | `<stream>` / key prefix |
| `publishedIn` | `dblp:publishedIn` | `KDD` | `<booktitle>` / `<journal>` |
| `numberOfCreators` | `dblp:numberOfCreators` (xsd:int) | `4` | count of `<author>` |

`dblp-kdd2023-authorships.sparql.json`, one binding per author signature:

| variable | RDF property | XML counterpart |
|---|---|---|
| `publ` | subject of `dblp:hasSignature` | record `key` |
| `ordinal` | `dblp:signatureOrdinal` (1-based) | position of `<author>` |
| `signatureName` | `dblp:signatureDblpName` | `<author>` text (with homonym suffix) |
| `creator` | `dblp:signatureCreator` → `https://dblp.org/pid/<pid>` | resolved person (`dblp-pid:`) |
| `orcid` | `dblp:signatureOrcid` → `https://orcid.org/<iD>` (optional) | `<author orcid=…>` |

**Observed counts:** 15 works and 84 signature rows. 82 of the rows carry an ORCID. Every work's row count equals its `numberOfCreators`.

**Difference from XML:** the person `pid` is explicit in RDF, but in XML it must be resolved through `www` homepage records. Titles lose inline markup.
