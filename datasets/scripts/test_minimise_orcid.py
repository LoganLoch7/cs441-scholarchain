#!/usr/bin/env python3
"""Self-test of minimise_orcid.py against SYNTHETIC ORCID v3.0-shaped fixtures (review O2).

Owner: dataset-engineer. Standard library only. Local only (no network).

The fixtures below are SYNTHETIC: invented names, organisations and DOIs (10.5555/... is a
test prefix) shaped like ORCID API v3.0 JSON (personal-details, works, employments). They
are written only into --work-dir, which MUST be outside the repository, and are never
committed as samples or used as evidence. Passing this test shows the minimiser handles these
shapes; it is NOT evidence about real ORCID responses.

Usage: test_minimise_orcid.py --work-dir DIR
Exit status: 0 = all checks passed, 1 = otherwise.
"""
import argparse
import json
import os
import shutil
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(HERE))
LABEL = "SYNTHETIC test fixture (ORCID v3.0 shape); not real ORCID data; never committed"

ID_FULL = "0000-0002-1825-0097"     # ORCID's documented example iD, used here as a synthetic label
ID_SPARSE = "0000-0001-5109-3700"   # second documented example iD, synthetic content

FIXTURES = {
    ID_FULL: {
        "personal-details": {
            "_synthetic": LABEL,
            "last-modified-date": {"value": 1700000000000},
            "name": {
                "created-date": {"value": 1600000000000},
                "given-names": {"value": "Ada"},
                "family-name": {"value": "Synthetic"},
                "credit-name": {"value": "A. Synthetic"},
                "source": None,
                "visibility": "public",
                "path": ID_FULL,
            },
            "other-names": {"other-name": [{"content": "SYNTH-OTHER-NAME"}]},
            "biography": {"content": "SYNTH-BIOGRAPHY-TEXT", "visibility": "public"},
            "emails": {"email": [{"email": "synthetic@example.invalid"}]},
            "addresses": {"address": [{"country": {"value": "SYNTH-COUNTRY"}}]},
            "researcher-urls": {"researcher-url": [{"url": {"value": "https://synthetic.example.invalid/"}}]},
            "keywords": {"keyword": [{"content": "SYNTH-KEYWORD"}]},
            "path": "/" + ID_FULL + "/personal-details",
        },
        "works": {
            "_synthetic": LABEL,
            "last-modified-date": {"value": 1700000000000},
            "group": [
                {"external-ids": {"external-id": [
                    {"external-id-type": "doi", "external-id-value": "10.5555/SELF.ONE", "external-id-relationship": "self"},
                    {"external-id-type": "doi", "external-id-value": "10.5555/proceedings-volume", "external-id-relationship": "part-of"},
                    {"external-id-type": "isbn", "external-id-value": "978-0-00-000000-0", "external-id-relationship": "part-of"}]},
                 "work-summary": [{"title": {"title": {"value": "SYNTH-TITLE"}}, "publication-date": {"year": {"value": "2023"}}}]},
                {"external-ids": {"external-id": [
                    {"external-id-type": "doi", "external-id-value": "10.5555/preprint-version", "external-id-relationship": "version-of"},
                    {"external-id-type": "doi", "external-id-value": "10.5555/funder-award", "external-id-relationship": "funded-by"},
                    {"external-id-type": "DOI", "external-id-value": " 10.5555/Self.Two ", "external-id-relationship": "SELF"}]}},
                {"external-ids": {"external-id": [
                    {"external-id-type": "doi", "external-id-value": "10.5555/no-relationship"}]}},
                {"external-ids": None},
            ],
        },
        "employments": {
            "_synthetic": LABEL,
            "affiliation-group": [
                {"summaries": [{"employment-summary": {
                    "department-name": "SYNTH-DEPARTMENT",
                    "role-title": "SYNTH-ROLE-TITLE",
                    "start-date": {"year": {"value": "2019"}},
                    "end-date": None,
                    "organization": {
                        "name": "Synthetic University",
                        "address": {"city": "SYNTH-CITY", "region": None, "country": "ZZ"},
                        "disambiguated-organization": {
                            "disambiguated-organization-identifier": "https://ror.org/00synth00",
                            "disambiguation-source": "ROR"}}}}]},
                {"summaries": [{"employment-summary": {
                    "organization": {"name": "Synthetic Institute Without Identifier", "address": {"city": "SYNTH-CITY-2"}}}}]},
            ],
        },
    },
    ID_SPARSE: {
        "personal-details": {"_synthetic": LABEL, "name": None, "biography": None, "path": "/" + ID_SPARSE + "/personal-details"},
        "works": {"_synthetic": LABEL, "group": []},
        "employments": {"_synthetic": LABEL, "affiliation-group": []},
    },
}

EXPECTED = {
    ID_FULL: {
        "orcid": ID_FULL,
        "name": {"given_names": "Ada", "family_name": "Synthetic", "credit_name": "A. Synthetic"},
        "work_dois": ["10.5555/self.one", "10.5555/self.two"],
        "employments": [
            {"organization_name": "Synthetic University", "organization_id": "https://ror.org/00synth00",
             "organization_id_source": "ROR"},
            {"organization_name": "Synthetic Institute Without Identifier", "organization_id": None,
             "organization_id_source": None},
        ],
    },
    ID_SPARSE: {
        "orcid": ID_SPARSE,
        "name": {"given_names": None, "family_name": None, "credit_name": None},
        "work_dois": [],
        "employments": [],
    },
}

MUST_NOT_APPEAR = ["synthetic@example.invalid", "SYNTH-BIOGRAPHY-TEXT", "SYNTH-COUNTRY", "synthetic.example.invalid",
                   "SYNTH-KEYWORD", "SYNTH-OTHER-NAME", "SYNTH-DEPARTMENT", "SYNTH-ROLE-TITLE", "SYNTH-CITY", "2019",
                   "SYNTH-TITLE", "proceedings-volume", "preprint-version", "funder-award", "no-relationship",
                   "978-0-00-000000-0", "1700000000000", "visibility", "_synthetic"]
FORBIDDEN_KEYS = {"emails", "email", "biography", "addresses", "address", "researcher-urls", "keywords", "other-names",
                  "department-name", "role-title", "start-date", "end-date", "visibility", "path"}


def keys_deep(node, out):
    if isinstance(node, dict):
        for k, v in node.items():
            out.add(k)
            keys_deep(v, out)
    elif isinstance(node, list):
        for v in node:
            keys_deep(v, out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--work-dir", required=True)
    a = ap.parse_args()
    work = os.path.abspath(a.work_dir)
    if (work + os.sep).startswith(REPO + os.sep):
        sys.exit("--work-dir must be outside the repository")
    if os.path.isdir(work):
        shutil.rmtree(work)
    raw = os.path.join(work, "raw")
    os.makedirs(raw)
    for oid, parts in FIXTURES.items():
        for part, doc in parts.items():
            with open(os.path.join(raw, f"{oid}.{part}.json"), "w", encoding="utf-8") as f:
                json.dump(doc, f)
    out_path = os.path.join(work, "orcid-minimised.SYNTHETIC.json")
    r = subprocess.run([sys.executable, "-I", os.path.join(HERE, "minimise_orcid.py"), "--raw-dir", raw,
                        "--out", out_path, ID_SPARSE, ID_FULL], capture_output=True, text=True)
    results = []

    def check(cond, name):
        results.append((bool(cond), name))

    check(r.returncode == 0, f"minimise_orcid.py exits 0 ({r.stderr.strip()[:120]})")
    doc = json.load(open(out_path, encoding="utf-8")) if r.returncode == 0 else {"records": []}
    recs = {x["orcid"]: x for x in doc.get("records", [])}
    check(sorted(recs) == sorted(EXPECTED), "one record per requested iD, sorted output")
    check([x["orcid"] for x in doc.get("records", [])] == sorted(EXPECTED), "records sorted by iD")
    for oid, exp in EXPECTED.items():
        got = recs.get(oid, {})
        check(set(got) == {"orcid", "name", "work_dois", "employments"}, f"{oid}: only the allow-listed top-level keys")
        check(got.get("name") == exp["name"], f"{oid}: name incl. credit-name (null when private/absent)")
        check(got.get("work_dois") == exp["work_dois"], f"{oid}: only 'self' DOIs kept, lower-cased and trimmed")
        check(got.get("employments") == exp["employments"], f"{oid}: employment organisation name + disambiguated id/source")
    ks = set()
    keys_deep(doc, ks)
    check(not (ks & FORBIDDEN_KEYS), f"no forbidden keys in output ({sorted(ks & FORBIDDEN_KEYS)})")
    text = json.dumps(doc, ensure_ascii=False)
    leaked = [s for s in MUST_NOT_APPEAR if s in text]
    check(not leaked, f"dropped fields do not leak into the output ({leaked})")
    over = subprocess.run([sys.executable, "-I", os.path.join(HERE, "minimise_orcid.py"), "--raw-dir", raw,
                           "--out", os.path.join(work, "over.json")] + [f"0000-0000-0000-{i:04d}" for i in range(11)],
                          capture_output=True, text=True)
    check(over.returncode != 0 and not os.path.exists(os.path.join(work, "over.json")), "more than 10 iDs refused")
    for ok, name in results:
        print(("PASS: " if ok else "FAIL: ") + name)
    failed = sum(1 for ok, _ in results if not ok)
    print(f"synthetic minimiser checks: {len(results)}, failed {failed}")
    print("RESULT: " + ("PASS" if failed == 0 else "FAIL"))
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
