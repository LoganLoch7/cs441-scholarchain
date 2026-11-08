#!/usr/bin/env python3
"""Derive the ORCID iD candidate list from the committed DBLP, Crossref and OpenAlex samples.

Owner: dataset-engineer. Local only: no network access. Python standard library only.

Output (datasets/samples/orcid/orcid-candidates.json) is MINIMISED: for each iD only the
iD itself and which sample records asserted it (source, record id, asserted name string as
it already appears in that CC0 sample). Nothing is fetched from ORCID by this script.

Usage: derive_orcid_candidates.py [--datasets DIR] [--max N]
"""
import argparse
import json
import os
import re
import sys

ORCID_RE = re.compile(r"(\d{4}-\d{4}-\d{4}-\d{3}[\dX])$")
DBLP_REC = "https://dblp.org/rec/"
OPENALEX_PREFIX = "https://openalex.org/"
# record_id values use the core SourceRecordId namespaces: dblp:, crossref:, openalex: (and orcid:).


def norm_orcid(v):
    if not v:
        return None
    m = ORCID_RE.search(v.strip())
    return m.group(1) if m else None


def checksum_ok(oid):
    digits = oid.replace("-", "")
    total = 0
    for ch in digits[:-1]:
        total = (total + int(ch)) * 2
    result = (12 - total % 11) % 11
    check = "X" if result == 10 else str(result)
    return check == digits[-1]


def main():
    ap = argparse.ArgumentParser()
    here = os.path.dirname(os.path.abspath(__file__))
    ap.add_argument("--datasets", default=os.path.dirname(here))
    ap.add_argument("--max", type=int, default=100)
    a = ap.parse_args()
    s = os.path.join(a.datasets, "samples")
    found = {}

    def add(oid, source, record, name):
        oid = norm_orcid(oid)
        if not oid:
            return
        e = found.setdefault(oid, {"orcid": oid, "checksum_valid": checksum_ok(oid), "asserted_by": []})
        ref = {"source": source, "record_id": record, "asserted_name": name}
        if ref not in e["asserted_by"]:
            e["asserted_by"].append(ref)

    with open(os.path.join(s, "dblp", "dblp-kdd2023-authorships.sparql.json"), encoding="utf-8") as f:
        for r in json.load(f)["results"]["bindings"]:
            if "orcid" in r:
                iri = r["publ"]["value"]
                if not iri.startswith(DBLP_REC):
                    sys.exit(f"unexpected dblp IRI {iri}")
                add(r["orcid"]["value"], "DBLP", "dblp:" + iri[len(DBLP_REC):], r["signatureName"]["value"])
    with open(os.path.join(s, "crossref", "crossref-works-by-dblp-doi.json"), encoding="utf-8") as f:
        for it in json.load(f)["message"]["items"]:
            for au in it.get("author", []):
                if au.get("ORCID"):
                    nm = " ".join(x for x in (au.get("given"), au.get("family")) if x)
                    # Source record id: crossref:<DOI as given> (core SourceRecordId). doi:<lower-cased>
                    # is an enrichment identifier scheme, never a source-record namespace.
                    add(au["ORCID"], "CROSSREF", "crossref:" + it["DOI"], nm)
    with open(os.path.join(s, "openalex", "openalex-works-by-dblp-doi.json"), encoding="utf-8") as f:
        for it in json.load(f)["results"]:
            for au in it.get("authorships", []):
                a_ = au.get("author") or {}
                if a_.get("orcid"):
                    wid = it["id"]
                    if not wid.startswith(OPENALEX_PREFIX):
                        sys.exit(f"unexpected OpenAlex id {wid}")
                    add(a_["orcid"], "OPENALEX", "openalex:" + wid[len(OPENALEX_PREFIX):], a_.get("display_name"))

    items = sorted(found.values(), key=lambda e: e["orcid"])
    if len(items) > a.max:
        print(f"candidate count {len(items)} exceeds --max {a.max}; keeping first {a.max} by iD order", file=sys.stderr)
        items = items[: a.max]
    out = {
        "_note": "DERIVED by scripts/derive_orcid_candidates.py from the committed DBLP, Crossref and OpenAlex samples. "
                 "No ORCID service was contacted. Minimised: iD plus the asserting sample records only.",
        "candidates": items,
    }
    os.makedirs(os.path.join(s, "orcid"), exist_ok=True)
    with open(os.path.join(s, "orcid", "orcid-candidates.json"), "w", encoding="utf-8") as f:
        json.dump(out, f, indent=2, ensure_ascii=False, sort_keys=True)
        f.write("\n")
    print(f"orcid candidates: {len(items)}", file=sys.stderr)


if __name__ == "__main__":
    main()
