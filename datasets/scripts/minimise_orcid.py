#!/usr/bin/env python3
"""Minimise ORCID v3.0 public API responses to the fields ScholarChain may keep.

Owner: dataset-engineer. Standard library only. Local only (no network).
STATUS: tested against SYNTHETIC ORCID v3.0-shaped fixtures (scripts/test_minimise_orcid.py, run by
check_scripts.sh) and, since 2026-11-08, applied to 30 real raw responses retrieved by the human;
strict manifest validation re-runs it on that raw evidence and requires a byte-identical
samples/orcid/orcid-minimised.json. Retrieval is a human-run step (see sample-orcid.sh). At most 10 iDs.

KEPT (allow-list; human ruling 7):
  orcid                  the iD
  name.given_names, name.family_name, name.credit_name   public name only (null when private/absent)
  work_dois              DOI external identifiers with external-id-relationship "self" only
                         (part-of, version-of, funded-by DOIs name other works and are dropped)
  employments[]          organisation name, disambiguated identifier and its source
DROPPED (everything else), in particular: e-mails, biography, addresses, keywords,
researcher URLs, other names, external identifiers other than work DOIs, dates,
role titles, departments, and any visibility metadata.

Usage: minimise_orcid.py --raw-dir DIR --out FILE ID [ID ...]
"""
import argparse
import json
import os
import sys

ALLOWED_TOP = {"orcid", "name", "work_dois", "employments", "provenance"}


def val(node, *path):
    for p in path:
        if not isinstance(node, dict):
            return None
        node = node.get(p)
    return node


def load(raw, oid, part):
    with open(os.path.join(raw, f"{oid}.{part}.json"), encoding="utf-8") as f:
        return json.load(f)


def minimise(raw, oid):
    pd = load(raw, oid, "personal-details")
    works = load(raw, oid, "works")
    emps = load(raw, oid, "employments")
    name = {
        "given_names": val(pd, "name", "given-names", "value"),
        "family_name": val(pd, "name", "family-name", "value"),
        "credit_name": val(pd, "name", "credit-name", "value"),
    }
    dois = set()
    for g in works.get("group") or []:
        for e in val(g, "external-ids", "external-id") or []:
            # Only the work's OWN DOI: relationship "self". "part-of" (e.g. the proceedings volume),
            # "version-of" and "funded-by" identify other works and are dropped (review O2).
            if ((e.get("external-id-type") or "").lower() == "doi" and e.get("external-id-value")
                    and (e.get("external-id-relationship") or "").lower() == "self"):
                dois.add(e["external-id-value"].strip().lower())
    orgs = []
    for g in emps.get("affiliation-group") or []:
        for s in g.get("summaries") or []:
            org = val(s, "employment-summary", "organization") or {}
            dis = org.get("disambiguated-organization") or {}
            rec = {
                "organization_name": org.get("name"),
                "organization_id": dis.get("disambiguated-organization-identifier"),
                "organization_id_source": dis.get("disambiguation-source"),
            }
            if rec not in orgs:
                orgs.append(rec)
    out = {"orcid": oid, "name": name, "work_dois": sorted(dois), "employments": orgs}
    assert set(out) <= ALLOWED_TOP
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--raw-dir", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("ids", nargs="+")
    a = ap.parse_args()
    if len(set(a.ids)) > 10:
        sys.exit("at most 10 iDs (human ruling 2026-11-08)")
    recs = [minimise(a.raw_dir, i) for i in sorted(set(a.ids))]
    doc = {
        "_note": "MINIMISED ORCID public data (iD, public name, work DOIs, employment organisation). "
                 "Raw API responses are not committed. Removal procedure: datasets/samples/SAMPLES.md.",
        "records": recs,
    }
    with open(a.out, "w", encoding="utf-8") as f:
        json.dump(doc, f, indent=2, ensure_ascii=False, sort_keys=True)
        f.write("\n")


if __name__ == "__main__":
    main()
