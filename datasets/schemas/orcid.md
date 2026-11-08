# ORCID raw schema notes

**Sources:**
- The ORCID "Working with the Public Data File" page.
- The figshare record for the ORCID Public Data File 2026: `10.23640/07243.34697766.v1`.
- The ORCID message schema 3.0. The XSDs live in the ORCID GitHub repository; they were not fetched.

All pages were retrieved 2026-11-07.

**STATUS:** a minimised ORCID-source sample of 10 records (`samples/orcid/orcid-minimised.json`) is committed.
- It was retrieved by the human on 2026-11-08 through the anonymous public API v3.0, under the ORCID Public APIs Terms of Service, which the human accepted for this non-commercial course project.
- The raw responses are evidence outside the repository.
- The Public Data File (20 to 57 GB per file) was not acquired.

## 1. Bulk Public Data File (`ORCID_2026_10`)

- `ORCID_2026_10_summaries.tar.gz` holds one XML record summary per iD, at `summaries/<last 3 characters of iD>/<iD>.xml`. That folder rule comes from the ORCID documentation.
- `ORCID_2026_10_activities_{0..9,X}.tar.gz` hold the full activity sections, split by checksum digit.
- Each record contains only public data, and only records created or claimed by an individual are included.

## 2. Fields ScholarChain may keep (human ruling 7, allow-list)

| kept field | API v3.0 JSON path | XML (summary) counterpart |
|---|---|---|
| `orcid` | `orcid-identifier.path` / request iD | `common:orcid-identifier/common:path` |
| `name.given_names` | `personal-details: name.given-names.value` | `person:name/personal-details:given-names` |
| `name.family_name` | `name.family-name.value` | `personal-details:family-name` |
| `name.credit_name` | `name.credit-name.value` | `personal-details:credit-name` |
| `work_dois[]` | `works: group[].external-ids.external-id[]` with `external-id-type == "doi"` and `external-id-relationship == "self"` (part-of, version-of, funded-by dropped) | `activities:works/…/common:external-id` |
| `employments[]` | `employments: affiliation-group[].summaries[].employment-summary.organization.{name, disambiguated-organization.{disambiguated-organization-identifier, disambiguation-source}}` | `employment:employment-summary/common:organization` |

Everything else is dropped by `scripts/minimise_orcid.py`:
- e-mails
- biography
- addresses and countries
- keywords
- researcher URLs
- other names
- external identifiers other than work DOIs
- dates, role titles and departments
- visibility metadata

**Status of the minimiser:**
- Tested against SYNTHETIC ORCID v3.0-shaped fixtures (`scripts/test_minimise_orcid.py`, run by `check_scripts.sh`).
- Since 2026-11-08 it has also been applied to the 30 real raw responses. Re-running it reproduces `orcid-minimised.json` byte for byte, and strict manifest validation checks this.
- In the real responses, every record's DOIs equal its `self` DOIs.

## 3. Derived candidate list (committed)

`samples/orcid/orcid-candidates.json` is derived from the DBLP, Crossref and OpenAlex samples. It does not come from ORCID. Each entry is `{orcid, checksum_valid, asserted_by[] {source, record_id, asserted_name}}`. `record_id` is a source-record id in the core namespaces: `dblp:<key>`, `crossref:<DOI as given>` or `openalex:<W id>`.

- There are 88 iDs, all with valid checksums.
- 78 iDs are asserted by all three sources, 4 by DBLP and Crossref only, 2 by Crossref and OpenAlex only, and 4 by OpenAlex only.
- That is 88 iDs for 84 author slots, so the sources disagree on some author iDs. Those cases are input for entity resolution, not errors to fix here.
