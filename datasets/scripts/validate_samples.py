#!/usr/bin/env python3
"""Validate datasets/samples/**. Standard library only. Local only (no network).

Checks
  * limits: at most 100 records per source file, 1 MB per file, 5 MB in total
  * every file is accounted for: retrieved (listed in its PROVENANCE.tsv with matching
    bytes and SHA-256, HTTP 200, allowed https host, UTC time) or a declared derived/doc file
  * no compressed or archive files (magic bytes), no credentials in recorded URLs
  * linkage: seed-dois.txt equals the DOIs of the DBLP works file; every Crossref and
    OpenAlex record DOI is a seed DOI; every seed DOI is found in both enrichments
  * Crossref: no `abstract` field
  * ORCID minimisation: allow-listed keys only, no forbidden personal fields anywhere
  * synthetic data: any path containing "synthetic" must say SYNTHETIC in its first line
Exit status: 0 = PASS, 1 = FAIL.
"""
import hashlib
import json
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
DS = os.path.dirname(HERE)
S = os.path.join(DS, "samples")
MAX_FILE, MAX_TOTAL, MAX_RECORDS = 1_000_000, 5_000_000, 100
ALLOWED_HOSTS = {"sparql.dblp.org", "api.crossref.org", "api.openalex.org", "pub.orcid.org"}
DERIVED = {"SAMPLES.md", "dblp/seed-dois.txt", "orcid/orcid-candidates.json", "orcid/README.md",
           "orcid/orcid-minimised.json", "orcid/raw-retrieval-log.tsv"}
# Source-record id namespaces (core SourceRecordId; review finding F9).
SOURCE_RECORD_PREFIX = {"DBLP": "dblp:", "OPENALEX": "openalex:", "CROSSREF": "crossref:", "ORCID": "orcid:"}
FORBIDDEN_KEYS = {"email", "emails", "biography", "addresses", "address", "keywords", "researcher-urls",
                  "researcher_urls", "other-names", "other_names", "external-identifiers", "phone"}
ORCID_CAND_KEYS = {"orcid", "checksum_valid", "asserted_by"}
ORCID_MIN_KEYS = {"orcid", "name", "work_dois", "employments"}
MAGIC = [b"\x1f\x8b", b"PK\x03\x04", b"BZh", b"\xfd7zXZ", b"7z\xbc\xaf", b"\x28\xb5\x2f\xfd"]
SECRET = re.compile(r"(api_key|apikey|token|mailto|password|secret|authorization)=", re.I)
errors = []


def err(m):
    errors.append(m)


def doi_norm(v):
    v = (v or "").strip().lower()
    for p in ("https://doi.org/", "http://doi.org/", "https://dx.doi.org/"):
        if v.startswith(p):
            v = v[len(p):]
    return v


def keys_deep(node, out):
    if isinstance(node, dict):
        for k, v in node.items():
            out.add(k)
            keys_deep(v, out)
    elif isinstance(node, list):
        for v in node:
            keys_deep(v, out)


def main():
    global S
    if len(sys.argv) == 3 and sys.argv[1] == "--samples-dir":
        S = os.path.abspath(sys.argv[2])  # used by test_validators.py on fixture copies
    elif len(sys.argv) != 1:
        print("usage: validate_samples.py [--samples-dir DIR]")
        return 2
    files = []
    for root, _, names in os.walk(S):
        for n in names:
            files.append(os.path.relpath(os.path.join(root, n), S).replace(os.sep, "/"))
    files.sort()
    total = 0
    for f in files:
        p = os.path.join(S, f)
        b = os.path.getsize(p)
        total += b
        if b > MAX_FILE:
            err(f"{f}: {b} bytes exceeds 1 MB")
        head = open(p, "rb").read(8)
        if any(head.startswith(mg) for mg in MAGIC):
            err(f"{f}: compressed/archive content is not allowed in samples")
        if "synthetic" in f.lower():
            first = open(p, encoding="utf-8", errors="replace").readline()
            if "SYNTHETIC" not in first:
                err(f"{f}: synthetic file without SYNTHETIC header")
    if total > MAX_TOTAL:
        err(f"samples total {total} bytes exceeds 5 MB")

    retrieved = set()
    for prov in [f for f in files if f.endswith("PROVENANCE.tsv")]:
        d = os.path.dirname(prov)
        for line in open(os.path.join(S, prov), encoding="utf-8"):
            parts = line.rstrip("\n").split("\t")
            if not parts[0] or parts[0].startswith("#"):
                continue
            if len(parts) != 7:
                err(f"{prov}: malformed line")
                continue
            name, url, t, status, _ctype, nbytes, sha = parts
            rel = f"{d}/{name}"
            retrieved.add(rel)
            fp = os.path.join(S, rel)
            if not os.path.isfile(fp):
                err(f"{prov}: listed file missing {rel}")
                continue
            data = open(fp, "rb").read()
            if hashlib.sha256(data).hexdigest() != sha:
                err(f"{rel}: sha256 differs from PROVENANCE.tsv")
            if str(len(data)) != nbytes:
                err(f"{rel}: byte count differs from PROVENANCE.tsv")
            if status != "200":
                err(f"{rel}: HTTP status {status}")
            if not re.match(r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$", t):
                err(f"{rel}: bad retrieval time {t}")
            m = re.match(r"^https://([^/?#]+)", url)
            if not m or m.group(1) not in ALLOWED_HOSTS:
                err(f"{rel}: URL host not allowed: {url[:80]}")
            if SECRET.search(url):
                err(f"{rel}: credential-like parameter in URL")
    for f in files:
        if f not in retrieved and f not in DERIVED and not f.endswith("PROVENANCE.tsv"):
            err(f"{f}: not listed in a PROVENANCE.tsv and not a declared derived file")

    counts = {}
    seed = set()
    try:
        w = json.load(open(os.path.join(S, "dblp/dblp-kdd2023-works.sparql.json"), encoding="utf-8"))["results"]["bindings"]
        a = json.load(open(os.path.join(S, "dblp/dblp-kdd2023-authorships.sparql.json"), encoding="utf-8"))["results"]["bindings"]
        counts["dblp works"], counts["dblp authorship rows"] = len(w), len(a)
        wdois = {doi_norm(x["doi"]["value"]) for x in w}
        seed = {l.strip() for l in open(os.path.join(S, "dblp/seed-dois.txt"), encoding="utf-8") if l.strip() and not l.startswith("#")}
        if seed != wdois:
            err("dblp/seed-dois.txt does not equal the DOIs of the DBLP works file")
        wk = {x["publ"]["value"] for x in w}
        if not {x["publ"]["value"] for x in a} <= wk:
            err("DBLP authorships reference works outside the works file")
        for x in w:
            if not x["publ"]["value"].startswith("https://dblp.org/rec/"):
                err(f"unexpected dblp IRI {x['publ']['value']}")
    except (OSError, KeyError, ValueError) as e:
        err(f"DBLP sample unreadable: {e}")
    try:
        c = json.load(open(os.path.join(S, "crossref/crossref-works-by-dblp-doi.json"), encoding="utf-8"))["message"]["items"]
        counts["crossref works"] = len(c)
        cd = {doi_norm(i["DOI"]) for i in c}
        if not cd <= seed:
            err(f"Crossref DOIs outside the DBLP seed: {sorted(cd - seed)}")
        if seed - cd:
            err(f"seed DOIs missing from Crossref sample: {sorted(seed - cd)}")
        if any("abstract" in i for i in c):
            err("Crossref sample contains abstracts")
    except (OSError, KeyError, ValueError) as e:
        err(f"Crossref sample unreadable: {e}")
    try:
        o = json.load(open(os.path.join(S, "openalex/openalex-works-by-dblp-doi.json"), encoding="utf-8"))["results"]
        counts["openalex works"] = len(o)
        od = {doi_norm(i["doi"]) for i in o}
        if not od <= seed:
            err(f"OpenAlex DOIs outside the DBLP seed: {sorted(od - seed)}")
        if seed - od:
            err(f"seed DOIs missing from OpenAlex sample: {sorted(seed - od)}")
    except (OSError, KeyError, ValueError) as e:
        err(f"OpenAlex sample unreadable: {e}")

    cand = os.path.join(S, "orcid/orcid-candidates.json")
    if os.path.isfile(cand):
        cj = json.load(open(cand, encoding="utf-8"))
        counts["orcid candidate ids (derived)"] = len(cj["candidates"])
        for e in cj["candidates"]:
            if set(e) - ORCID_CAND_KEYS:
                err(f"orcid-candidates: non-allow-listed keys {sorted(set(e) - ORCID_CAND_KEYS)}")
            if not re.match(r"^\d{4}-\d{4}-\d{4}-\d{3}[\dX]$", e["orcid"]):
                err(f"orcid-candidates: bad iD {e['orcid']}")
            for ref in e["asserted_by"]:
                pre = SOURCE_RECORD_PREFIX.get(ref.get("source"))
                if pre is None or not str(ref.get("record_id", "")).startswith(pre):
                    err(f"orcid-candidates: record_id {ref.get('record_id')!r} does not use the "
                        f"{ref.get('source')} source-record namespace {pre!r}")
    mini = os.path.join(S, "orcid/orcid-minimised.json")
    if os.path.isfile(mini):
        mj = json.load(open(mini, encoding="utf-8"))
        counts["orcid records"] = len(mj["records"])
        for rec in mj["records"]:
            if set(rec) - ORCID_MIN_KEYS:
                err(f"orcid-minimised: non-allow-listed keys {sorted(set(rec) - ORCID_MIN_KEYS)}")
    else:
        counts["orcid records"] = 0

    for f in files:
        if f.endswith(".json"):
            ks = set()
            try:
                keys_deep(json.load(open(os.path.join(S, f), encoding="utf-8")), ks)
            except ValueError:
                err(f"{f}: invalid JSON")
                continue
            bad = ks & FORBIDDEN_KEYS
            if bad:
                err(f"{f}: forbidden personal-data keys present: {sorted(bad)}")
    for k, v in counts.items():
        if v > MAX_RECORDS:
            err(f"{k}: {v} records exceeds {MAX_RECORDS}")

    for k, v in sorted(counts.items()):
        print(f"count {k}: {v}")
    print(f"files: {len(files)} total_bytes: {total}")
    for e in errors:
        print(f"FAIL: {e}")
    print("RESULT: " + ("PASS" if not errors else "FAIL"))
    return 0 if not errors else 1


if __name__ == "__main__":
    sys.exit(main())
