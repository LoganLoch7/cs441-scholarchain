#!/usr/bin/env python3
"""Validate the packaged review datasets under datasets/review/** (derived_datasets in the manifest).

Owner: dataset-engineer. Standard library only. Local only (no network). Read-only: it never
writes, and it never reads or creates label files (labels are human-authored; none are part of
a packaged review dataset).

For every manifest entry in derived_datasets whose version is er-review-v1 (queue built by
entity-resolution-engineer's BuildReviewQueue, modules/entity-resolution/SPEC.md section 13):
  * files: the directory holds exactly the files the entry lists (no extra file, in particular no
    label file; no missing file); every SHA-256 and byte count matches the entry
  * queue-manifest.json: schema er-review-manifest-v1; its outputs (name, SHA-256, records) equal
    the files; versions, seeds, input runs and input-set digest equal the entry
  * review-queue.jsonl: UTF-8, LF line ends; every line an er-review-pair-v1 object with exactly
    the expected fields; pair ids unique and sorted; kind / split / stratum / generator values in
    the SPEC vocabulary; provenance (runs, input-set digest, evidence files) consistent with the
    queue manifest; no forbidden personal-data keys
  * counts per (kind, stratum, split) and per (kind, stratum, split, generatedBy) equal the queue
    manifest; no ref, record, work, DOI, ORCID, DBLP pid, OpenAlex id or claimed DOI in both splits
  * review CSVs: UTF-8 with BOM, every cell quoted, CRLF row ends, the exact 47-column header (no
    stratum, generator, split-unit, score or decision column), one row per pair of that split in
    pair-id order, label columns blank, context cells equal to the JSONL side context (with the
    spreadsheet formula neutralisation of ReviewCsv)
Exit status: 0 = PASS, 1 = FAIL, 2 = usage or parse error of the manifest.
"""
import argparse
import collections
import hashlib
import json
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
DS = os.path.dirname(HERE)

QUEUE_VERSION = "er-review-v1"
MANIFEST_SCHEMA = "er-review-manifest-v1"
PAIR_SCHEMA = "er-review-pair-v1"
QUEUE_FILE, MANIFEST_FILE = "review-queue.jsonl", "queue-manifest.json"
CSV_FILES = {"CALIBRATION": "review-calibration.csv", "HELD_OUT": "review-held-out.csv"}
README = "README.md"
EXPECTED_FILES = {QUEUE_FILE, MANIFEST_FILE, README} | set(CSV_FILES.values())

PAIR_ID = re.compile(r"^cand:v1:[0-9a-f]{64}$")
HEX64 = re.compile(r"^[0-9a-f]{64}$")
KINDS = {"RESEARCHER", "WORK"}
SPLITS = set(CSV_FILES)
GENERATED_BY = {"MATCH_CANDIDATE", "IDENTIFIER_GROUP", "MATCH_CANDIDATE_AND_IDENTIFIER_GROUP", "NOT_GENERATED"}
STRATA = {
    "RESEARCHER": ["R_ID_CONFLICT_BLOCKED", "R_BLOCKED_CANDIDATE", "R_ID_CONFLICT_OTHER", "R_EXACT_ID",
                   "R_SAME_WORK_OTHER_POSITION", "R_SAME_FAMILY_NOT_BLOCKED", "R_SIMILAR_NAME_NOT_BLOCKED", "R_RANDOM"],
    "WORK": ["W_ID_CONFLICT_BLOCKED", "W_BLOCKED_CANDIDATE", "W_ID_CONFLICT_OTHER", "W_EXACT_ID",
             "W_SIMILAR_TITLE_NOT_BLOCKED", "W_RANDOM"],
}
TOP_KEYS = {"schemaVersion", "queueVersion", "reviewPairId", "entityKind", "split", "splitUnit", "stratum",
            "generatedBy", "blockKeys", "identifierGroupKeys", "refA", "refB", "refKindA", "refKindB",
            "sourceRecordIdA", "sourceRecordIdB", "signatureDigestA", "signatureDigestB", "sideA", "sideB",
            "datasetSnapshot", "inputRunIds", "inputSetDigest", "evidence"}
SIDE_LISTS = ["displayNames", "coauthors", "authors", "arxivIds", "orcids", "openalexIds", "dblpPids",
              "affiliations", "claimedWorkDois", "urls"]
SIDE_REQUIRED = {"ref", "refKind", "source", "sourceRecordId"} | set(SIDE_LISTS)
SIDE_OPTIONAL = {"position", "teamSize", "workRecordId", "workTitle", "workYear", "venue", "doi", "dblpKey"}
REF_KINDS = {"DBLP_MENTION", "DBLP_WORK", "SOURCE_AUTHOR", "SOURCE_WORK", "SOURCE_PERSON"}
SOURCES = {"DBLP", "OPENALEX", "CROSSREF", "ORCID"}
LABEL_COLUMNS = ["label", "uncertainty", "reviewer", "reviewed_at", "notes"]


def _lst(xs):
    return "; ".join(xs)


def _opt(v):
    return "" if v is None else str(v)


# ReviewCsv.SideColumns, in order (modules/entity-resolution/.../review/ReviewCsv.scala).
SIDE_COLUMNS = [
    ("source", lambda s: s["source"]),
    ("record_id", lambda s: s["sourceRecordId"]),
    ("ref", lambda s: s["ref"]),
    ("names", lambda s: _lst(s["displayNames"])),
    ("position", lambda s: _opt(s.get("position"))),
    ("team_size", lambda s: _opt(s.get("teamSize"))),
    ("coauthors", lambda s: _lst(s["coauthors"])),
    ("authors", lambda s: _lst(s["authors"])),
    ("title", lambda s: _opt(s.get("workTitle"))),
    ("year", lambda s: _opt(s.get("workYear"))),
    ("venue", lambda s: _opt(s.get("venue"))),
    ("doi", lambda s: _opt(s.get("doi"))),
    ("arxiv", lambda s: _lst(s["arxivIds"])),
    ("orcid", lambda s: _lst(s["orcids"])),
    ("openalex", lambda s: _lst(s["openalexIds"])),
    ("dblp_pid", lambda s: _lst(s["dblpPids"])),
    ("dblp_key", lambda s: _opt(s.get("dblpKey"))),
    ("affiliations", lambda s: _lst(s["affiliations"])),
    ("claimed_work_dois", lambda s: _lst(s["claimedWorkDois"])),
    ("urls", lambda s: _lst(s["urls"])),
]
HEADER = (["review_pair_id", "entity_kind"] + ["a_" + c for c, _ in SIDE_COLUMNS]
          + ["b_" + c for c, _ in SIDE_COLUMNS] + LABEL_COLUMNS)
# Identifiers that must never appear in both splits (SPEC 13.3 split invariant).
SPLIT_KEYS = ["ref", "sourceRecordId", "workRecordId", "doi", "orcids", "dblpPids", "openalexIds", "claimedWorkDois"]
FORBIDDEN_KEYS = {"email", "emails", "biography", "addresses", "address", "keywords", "researcher-urls",
                  "researcher_urls", "other-names", "other_names", "external-identifiers", "phone"}


def neutralize(s):
    return "'" + s if s and s[0] in "=+-@\t\r" else s


def sha(b):
    return hashlib.sha256(b).hexdigest()


def keys_deep(node, out):
    if isinstance(node, dict):
        for k, v in node.items():
            out.add(k)
            keys_deep(v, out)
    elif isinstance(node, list):
        for v in node:
            keys_deep(v, out)


def parse_quoted_csv(text):
    """Strict reader for the ReviewCsv output form: every cell quoted, '""' escapes a quote,
    cells separated by ',', rows terminated by CRLF (including the last row). Returns
    (rows, error)."""
    rows, i, n = [], 0, len(text)
    while i < n:
        row = []
        while True:
            if i >= n or text[i] != '"':
                return rows, f"row {len(rows) + 1}: cell {len(row) + 1} is not quoted"
            i += 1
            cell = []
            while True:
                j = text.find('"', i)
                if j < 0:
                    return rows, f"row {len(rows) + 1}: unterminated quote"
                cell.append(text[i:j])
                if j + 1 < n and text[j + 1] == '"':
                    cell.append('"')
                    i = j + 2
                    continue
                i = j + 1
                break
            row.append("".join(cell))
            if text.startswith(",", i):
                i += 1
                continue
            if text.startswith("\r\n", i):
                i += 2
                break
            return rows, f"row {len(rows) + 1}: expected ',' or CRLF after cell {len(row)}"
        rows.append(row)
    return rows, None


class Report:
    def __init__(self):
        self.errors, self.info = [], []

    def check(self, cond, msg):
        if not cond:
            self.errors.append(msg)
        return cond


def side_values(side, key):
    v = side.get(key)
    return [] if v is None else (v if isinstance(v, list) else [v])


def check_er_review_v1(name, entry, root, r):
    where = f"derived_datasets.{name}"
    d = os.path.join(root, entry.get("dir", ""))
    if not r.check(os.path.isdir(d), f"{where}: directory {entry.get('dir')} missing"):
        return
    listed = {f.get("path"): f for f in entry.get("files", [])}
    present = set()
    for base, dirs, names in os.walk(d):
        for x in dirs + names:
            rel = os.path.relpath(os.path.join(base, x), d).replace(os.sep, "/")
            if os.path.isdir(os.path.join(base, x)) and not os.path.islink(os.path.join(base, x)):
                r.check(False, f"{where}: unexpected directory {entry['dir']}/{rel} (no sub-directories; label files are never packaged)")
            else:
                present.add(rel)
    for rel in sorted(present - set(listed)):
        r.check(False, f"{where}: unexpected file {entry['dir']}/{rel} (only the listed files may exist; label files are human-authored and never packaged)")
    for rel in sorted(set(listed) - present):
        r.check(False, f"{where}: missing file {entry['dir']}/{rel}")
    r.check(set(listed) == EXPECTED_FILES, f"{where}: files must be exactly {sorted(EXPECTED_FILES)}")
    data = {}
    for rel, f in listed.items():
        p = os.path.join(d, rel)
        if rel not in present or not os.path.isfile(p) or os.path.islink(p):
            r.check(rel in present, f"{where}: {rel} is not a regular file")
            continue
        b = open(p, "rb").read()
        data[rel] = b
        r.check(sha(b) == f.get("sha256"), f"{where}: {rel} SHA-256 {sha(b)} differs from the manifest entry {f.get('sha256')}")
        r.check(len(b) == f.get("bytes"), f"{where}: {rel} is {len(b)} bytes, manifest entry says {f.get('bytes')}")
    if not {QUEUE_FILE, MANIFEST_FILE} <= set(data):
        return

    # --- queue manifest -------------------------------------------------------------------
    try:
        qm = json.loads(data[MANIFEST_FILE].decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as e:
        r.check(False, f"{where}: {MANIFEST_FILE} unreadable: {e}")
        return
    r.check(qm.get("schemaVersion") == MANIFEST_SCHEMA, f"{where}: {MANIFEST_FILE} schemaVersion must be {MANIFEST_SCHEMA}")
    r.check(qm.get("queueVersion") == QUEUE_VERSION == entry.get("version"), f"{where}: queueVersion / entry version must be {QUEUE_VERSION}")
    outs = {o.get("name"): o for o in qm.get("outputs", [])}
    r.check(set(outs) == {QUEUE_FILE} | set(CSV_FILES.values()), f"{where}: {MANIFEST_FILE} outputs must name the JSONL and the two CSV files")
    for oname, o in outs.items():
        if oname in data:
            r.check(sha(data[oname]) == o.get("sha256"), f"{where}: {oname} SHA-256 differs from {MANIFEST_FILE} outputs (queue modified?)")
        if oname in listed:
            r.check(listed[oname].get("records") == o.get("records"), f"{where}: {oname} records in the entry differ from {MANIFEST_FILE}")
    prod = entry.get("producer", {})
    for ek, qk in [("builder_version", "builderVersion"), ("blocking_version", "blockingVersion"),
                   ("feature_version", "featureVersion"), ("split_seed", "splitSeed"), ("sample_seed", "sampleSeed"),
                   ("held_out_share", "heldOutShare"), ("pair_schema", None), ("queue_manifest_schema", "schemaVersion")]:
        want = qm.get(qk) if qk else PAIR_SCHEMA
        r.check(prod.get(ek) == want, f"{where}: producer.{ek} {prod.get(ek)!r} != {want!r} ({MANIFEST_FILE})")
    r.check(entry.get("input_set_digest") == qm.get("inputSetDigest"), f"{where}: input_set_digest differs from {MANIFEST_FILE}")
    r.check(entry.get("dataset_snapshot") == qm.get("datasetSnapshot"), f"{where}: dataset_snapshot differs from {MANIFEST_FILE}")
    qruns = {x.get("runId"): x for x in qm.get("inputRuns", [])}
    eruns = {x.get("run_id"): x for x in entry.get("source_runs", [])}
    r.check(set(qruns) == set(eruns) and bool(qruns), f"{where}: source_runs {sorted(eruns)} != {MANIFEST_FILE} inputRuns {sorted(qruns)}")
    for rid, x in eruns.items():
        q = qruns.get(rid, {})
        r.check(x.get("run_manifest_hash") == q.get("manifestSha256") and x.get("step") == q.get("step")
                and x.get("step_version") == q.get("stepVersion") and x.get("parent_run_ids") == q.get("parentRunIds"),
                f"{where}: source run {rid} (step, step_version, parent_run_ids, run_manifest_hash) differs from {MANIFEST_FILE}")
    infiles = {(f.get("runId"), f.get("path")): f for f in qm.get("inputFiles", [])}

    # --- JSONL --------------------------------------------------------------------------------
    raw = data[QUEUE_FILE]
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as e:
        r.check(False, f"{where}: {QUEUE_FILE} is not UTF-8: {e}")
        return
    r.check("\r" not in text and text.endswith("\n"), f"{where}: {QUEUE_FILE} must use LF line ends and end with a newline")
    pairs = []
    for ln, line in enumerate(text.split("\n")[:-1], 1):
        try:
            p = json.loads(line)
        except ValueError as e:
            r.check(False, f"{where}: {QUEUE_FILE}:{ln}: invalid JSON ({e})")
            continue
        if not r.check(isinstance(p, dict) and set(p) == TOP_KEYS,
                       f"{where}: {QUEUE_FILE}:{ln}: keys differ from {PAIR_SCHEMA} "
                       f"(extra {sorted(set(p) - TOP_KEYS) if isinstance(p, dict) else '?'}, missing {sorted(TOP_KEYS - set(p)) if isinstance(p, dict) else '?'})"):
            continue
        at = f"{where}: {QUEUE_FILE}:{ln}"
        r.check(p["schemaVersion"] == PAIR_SCHEMA and p["queueVersion"] == QUEUE_VERSION, f"{at}: wrong schema or queue version")
        r.check(isinstance(p["reviewPairId"], str) and PAIR_ID.match(p["reviewPairId"]) is not None, f"{at}: bad reviewPairId")
        r.check(p["entityKind"] in KINDS, f"{at}: entityKind {p['entityKind']!r}")
        r.check(p["split"] in SPLITS, f"{at}: split {p['split']!r}")
        r.check(p["stratum"] in STRATA.get(p["entityKind"], []), f"{at}: stratum {p['stratum']!r} is not a {p['entityKind']} stratum")
        r.check(p["generatedBy"] in GENERATED_BY, f"{at}: generatedBy {p['generatedBy']!r}")
        r.check(p["datasetSnapshot"] == qm.get("datasetSnapshot"), f"{at}: datasetSnapshot differs from {MANIFEST_FILE}")
        r.check(p["inputSetDigest"] == qm.get("inputSetDigest"), f"{at}: inputSetDigest differs from {MANIFEST_FILE}")
        r.check(sorted(p["inputRunIds"]) == sorted(qruns), f"{at}: inputRunIds differ from {MANIFEST_FILE} inputRuns")
        r.check(HEX64.match(str(p["signatureDigestA"])) is not None and HEX64.match(str(p["signatureDigestB"])) is not None,
                f"{at}: signature digests must be 64 hex")
        for e in p["evidence"] if isinstance(p["evidence"], list) else [None]:
            f = infiles.get((e.get("runId"), e.get("path"))) if isinstance(e, dict) else None
            r.check(f is not None and f.get("sha256") == e.get("sha256") and isinstance(e.get("line"), int)
                    and 1 <= e["line"] <= f.get("records", 0),
                    f"{at}: evidence {e} does not name a {MANIFEST_FILE} input file (run, path, SHA-256, line)")
        for s_name, s in (("A", p["sideA"]), ("B", p["sideB"])):
            if not r.check(isinstance(s, dict) and SIDE_REQUIRED <= set(s) <= SIDE_REQUIRED | SIDE_OPTIONAL,
                           f"{at}: side{s_name} fields differ from SideContext"):
                continue
            r.check(s["ref"] == p["ref" + s_name] and s["refKind"] == p["refKind" + s_name]
                    and s["sourceRecordId"] == p["sourceRecordId" + s_name], f"{at}: side{s_name} ref / refKind / sourceRecordId differ from the pair")
            r.check(s["refKind"] in REF_KINDS and s["source"] in SOURCES, f"{at}: side{s_name} refKind or source outside the vocabulary")
            r.check(all(isinstance(s[k], list) for k in SIDE_LISTS), f"{at}: side{s_name} list fields must be lists")
        ks = set()
        keys_deep(p, ks)
        r.check(not (ks & FORBIDDEN_KEYS), f"{at}: forbidden personal-data keys {sorted(ks & FORBIDDEN_KEYS)}")
        pairs.append(p)
    ids = [p["reviewPairId"] for p in pairs]
    r.check(len(ids) == len(set(ids)), f"{where}: duplicate reviewPairId in {QUEUE_FILE}")
    r.check(ids == sorted(ids), f"{where}: {QUEUE_FILE} must be ordered by reviewPairId")
    r.check(len(pairs) == outs.get(QUEUE_FILE, {}).get("records"), f"{where}: {QUEUE_FILE} has {len(pairs)} pairs, {MANIFEST_FILE} says {outs.get(QUEUE_FILE, {}).get('records')}")

    # --- counts ---------------------------------------------------------------------------------
    got = collections.Counter((p["entityKind"], p["stratum"], p["split"]) for p in pairs)
    want = {(s.get("entityKind"), s.get("stratum"), s.get("split")): s.get("selected") for s in qm.get("strata", [])}
    for k in sorted(set(got) | set(want), key=str):
        r.check(got.get(k, 0) == want.get(k, 0) and k in want, f"{where}: stratum cell {k}: {got.get(k, 0)} pairs, {MANIFEST_FILE} selected {want.get(k)}")
    for s in qm.get("strata", []):
        r.check(s.get("selected", 0) <= s.get("available", 0) and ("cap" not in s or s["selected"] <= s["cap"]),
                f"{where}: stratum {s.get('stratum')} {s.get('split')}: selected exceeds available or cap")
    gotc = collections.Counter((p["entityKind"], p["stratum"], p["split"], p["generatedBy"]) for p in pairs)
    wantc = {(c.get("entityKind"), c.get("stratum"), c.get("split"), c.get("generatedBy")): c.get("pairs") for c in qm.get("cells", [])}
    r.check(dict(gotc) == wantc, f"{where}: per-generator cells differ from {MANIFEST_FILE} cells")
    counts = entry.get("counts", {})
    by_ks = collections.Counter(f"{p['entityKind']}/{p['split']}" for p in pairs)
    r.check(counts.get("pairs") == len(pairs) and counts.get("by_kind_and_split") == dict(sorted(by_ks.items())),
            f"{where}: counts (pairs, by_kind_and_split) differ from {QUEUE_FILE}: {len(pairs)}, {dict(sorted(by_ks.items()))}")

    # --- split invariant ------------------------------------------------------------------------
    for key in SPLIT_KEYS:
        per = {s: set() for s in SPLITS}
        for p in pairs:
            for side in (p["sideA"], p["sideB"]):
                per[p["split"]].update(side_values(side, key))
        shared = per["CALIBRATION"] & per["HELD_OUT"]
        r.check(not shared, f"{where}: {key} value(s) in both splits: {sorted(shared)[:3]}")

    # --- CSVs -----------------------------------------------------------------------------------
    for split, cname in CSV_FILES.items():
        b = data.get(cname)
        if b is None:
            continue
        at = f"{where}: {cname}"
        if not r.check(b.startswith(b"\xef\xbb\xbf"), f"{at}: must start with a UTF-8 byte-order mark"):
            continue
        try:
            t = b[3:].decode("utf-8")
        except UnicodeDecodeError as e:
            r.check(False, f"{at}: not UTF-8: {e}")
            continue
        rows, perr = parse_quoted_csv(t)
        if not r.check(perr is None, f"{at}: {perr} (every cell quoted, CRLF row ends)"):
            continue
        if not r.check(bool(rows) and rows[0] == HEADER,
                       f"{at}: header differs from the ReviewCsv header (extra {sorted(set(rows[0] if rows else []) - set(HEADER))}, "
                       f"missing {sorted(set(HEADER) - set(rows[0] if rows else []))})"):
            continue
        mine = [p for p in pairs if p["split"] == split]
        r.check(len(rows) - 1 == len(mine) == outs.get(cname, {}).get("records"),
                f"{at}: {len(rows) - 1} rows, {len(mine)} {split} pairs in {QUEUE_FILE}, {MANIFEST_FILE} says {outs.get(cname, {}).get('records')}")
        li = [HEADER.index(c) for c in LABEL_COLUMNS]
        filled = [n for n, row in enumerate(rows[1:], 2) if any(row[i] != "" for i in li if i < len(row))]
        r.check(not filled, f"{at}: label columns must be blank in the packaged queue (filled in rows {filled[:5]})")
        mism = []
        for n, (row, p) in enumerate(zip(rows[1:], mine), 2):
            expect = ([p["reviewPairId"], p["entityKind"]]
                      + [neutralize(f(p["sideA"])) for _, f in SIDE_COLUMNS]
                      + [neutralize(f(p["sideB"])) for _, f in SIDE_COLUMNS])
            if row[:len(expect)] != expect or len(row) != len(HEADER):
                mism.append(n)
        r.check(not mism, f"{at}: rows {mism[:5]} differ from the {QUEUE_FILE} context of the {split} pairs in pair-id order")
    r.info.append(f"{name}: {len(pairs)} pairs " + ", ".join(f"{k}={v}" for k, v in sorted(by_ks.items())))


CHECKERS = {QUEUE_VERSION: check_er_review_v1}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--manifest", default=os.path.join(DS, "dataset-manifest.yaml"))
    ap.add_argument("--review-root", default=DS, help="directory the entries' dir paths are relative to (default datasets/)")
    a = ap.parse_args()
    try:
        m = json.load(open(a.manifest, encoding="utf-8"))
    except (OSError, ValueError) as e:
        print(f"FAIL: cannot parse manifest: {e}")
        return 2
    r = Report()
    entries = m.get("derived_datasets") or {}
    entries = {k: v for k, v in entries.items() if k not in ("description",)}
    r.check(bool(entries), "derived_datasets has no entry")
    root = os.path.abspath(a.review_root)
    known = set()
    for name, e in entries.items():
        ver = e.get("version") if isinstance(e, dict) else None
        if r.check(ver in CHECKERS, f"derived_datasets.{name}: no validator for version {ver!r}"):
            known.add(os.path.normpath(e.get("dir", "")))
            CHECKERS[ver](name, e, root, r)
    rv = os.path.join(root, "review")
    if os.path.isdir(rv):
        for x in sorted(os.listdir(rv)):
            r.check(os.path.normpath("review/" + x) in known, f"review/{x}: not described by any derived_datasets entry")
    for i in r.info:
        print(f"count {i}")
    for e in r.errors:
        print(f"FAIL: {e}")
    print("RESULT: " + ("PASS" if not r.errors else "FAIL"))
    return 0 if not r.errors else 1


if __name__ == "__main__":
    sys.exit(main())
