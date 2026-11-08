#!/usr/bin/env python3
"""Deterministic subset extraction from an UNCOMPRESSED dblp XML stream. HUMAN-RUN.

Owner: dataset-engineer. Python standard library only (xml.parsers.expat, hashlib).

This script never decompresses anything. The human decompresses in their own terminal:
    gzip -dc dblp-2026-11-01.xml.gz | python3 -I extract_dblp_sample.py \
        --dtd dblp.dtd --profile smoke --out /outside/repo/dblp-smoke.xml

Key-list mode (native XML twin of the acquired SPARQL subset; bounded):
    gzip -dc dblp-2026-11-01.xml.gz | python3 -I extract_dblp_sample.py --dtd dblp.dtd \
        --keys-from-sparql samples/dblp/dblp-kdd2023-works.sparql.json \
        --max-records 15 --max-output-bytes 1000000 --out /outside/repo/dblp-kdd2023-native.xml
  keeps exactly those dblp keys; refuses more than 100 keys; deletes the output and exits
  non-zero if --max-output-bytes is exceeded; stats list any key not found in the release.

Rules come from dataset-manifest.yaml -> subset_profiles (JSON-compatible YAML):
  1. record_types   top-level element names to keep (e.g. article, inproceedings)
  2. key_prefixes   dblp key prefixes (venue rule), empty list = all venues
  3. year_min/max   inclusive <year> range, null = unbounded
  4. require_doi    keep only records with an <ee> pointing at doi.org
  5. max_works      size rule: keep the max_works records with the smallest
                    SHA-256(seed + "\\n" + key) value (independent of input order),
                    null = keep all matches
Output: an XML document (<!DOCTYPE dblp SYSTEM "dblp.dtd">) with the kept records in
dblp-key order. Entity references are resolved to UTF-8 characters by the parser and
inline markup in titles is preserved. A JSON stats file records the profile, seed, the
SHA-256 of the decompressed input stream, and counts seen / matched / kept.

Memory: kept records are held as serialised strings (roughly 0.5 KB each).
"""
import argparse
import hashlib
import heapq
import json
import os
import sys
import xml.etree.ElementTree as ET
from xml.parsers import expat

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_MANIFEST = os.path.join(os.path.dirname(HERE), "dataset-manifest.yaml")


def load_profile(manifest_path, name):
    with open(manifest_path, encoding="utf-8") as f:
        m = json.load(f)
    profs = m["subset_profiles"]["profiles"]
    if name not in profs:
        sys.exit(f"unknown profile {name!r}; known: {', '.join(sorted(profs))}")
    return profs[name]


def rank(seed, key):
    return int.from_bytes(hashlib.sha256((seed + "\n" + key).encode("utf-8")).digest(), "big")


def has_doi(elem):
    for ee in elem.findall("ee"):
        t = (ee.text or "").strip().lower()
        if t.startswith("https://doi.org/") or t.startswith("http://dx.doi.org/") or t.startswith("http://doi.org/"):
            return True
    return False


def matches(elem, p):
    if elem.tag not in p["record_types"]:
        return False
    key = elem.get("key", "")
    if p["key_prefixes"] and not any(key.startswith(k) for k in p["key_prefixes"]):
        return False
    y = elem.findtext("year")
    if p["year_min"] is not None or p["year_max"] is not None:
        if y is None or not y.strip().isdigit():
            return False
        y = int(y)
        if p["year_min"] is not None and y < p["year_min"]:
            return False
        if p["year_max"] is not None and y > p["year_max"]:
            return False
    if p["require_doi"] and not has_doi(elem):
        return False
    return True


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--dtd", required=True, help="local copy of dblp.dtd (entity definitions)")
    ap.add_argument("--profile", default=None, help="subset profile from dataset-manifest.yaml")
    ap.add_argument("--keys-from-sparql", default=None,
                    help="instead of a profile: keep exactly the dblp keys of a SPARQL works response "
                         "(e.g. samples/dblp/dblp-kdd2023-works.sparql.json); at most 100 keys")
    ap.add_argument("--max-records", type=int, default=None, help="hard cap on kept records (keys mode: required, <= 100)")
    ap.add_argument("--max-output-bytes", type=int, default=None,
                    help="hard cap on the output XML size; the output is deleted if it is exceeded")
    ap.add_argument("--manifest", default=DEFAULT_MANIFEST)
    ap.add_argument("--out", required=True)
    ap.add_argument("--stats-out", default=None, help="default: <out>.stats.json")
    a = ap.parse_args()
    if bool(a.profile) == bool(a.keys_from_sparql):
        sys.exit("give exactly one of --profile or --keys-from-sparql")
    keys = None
    if a.keys_from_sparql:
        rows = json.load(open(a.keys_from_sparql, encoding="utf-8"))["results"]["bindings"]
        keys = {r["publ"]["value"].split("https://dblp.org/rec/", 1)[1] for r in rows
                if r["publ"]["value"].startswith("https://dblp.org/rec/")}
        if not keys or len(keys) > 100:
            sys.exit(f"keys mode needs 1..100 keys, got {len(keys)}")
        if a.max_records is None or not (1 <= a.max_records <= 100) or a.max_output_bytes is None:
            sys.exit("keys mode requires --max-records (1..100) and --max-output-bytes")
        p = {"mode": "keys", "keys_file": os.path.basename(a.keys_from_sparql), "key_count": len(keys),
             "seed": "keys-mode", "max_works": None}
    else:
        p = load_profile(a.manifest, a.profile)
    seed = p["seed"]
    cap = p["max_works"]
    if a.max_records is not None:
        cap = a.max_records if cap is None else min(cap, a.max_records)

    with open(a.dtd, "rb") as f:
        dtd_bytes = f.read()
    tb = ET.TreeBuilder()
    parser = expat.ParserCreate()
    parser.SetParamEntityParsing(expat.XML_PARAM_ENTITY_PARSING_ALWAYS)

    def ext(context, base, system_id, public_id):
        sub = parser.ExternalEntityParserCreate(context)
        sub.Parse(dtd_bytes, True)
        return 1

    parser.ExternalEntityRefHandler = ext
    depth = [0]
    root = [None]
    stats = {"seen": 0, "matched": 0}
    found = set()
    heap = []  # max-heap via negated rank: keeps the `cap` smallest ranks
    kept_all = []

    def start(tag, attrs):
        e = tb.start(tag, attrs)
        if depth[0] == 0:
            root[0] = e
        depth[0] += 1

    def end(tag):
        e = tb.end(tag)
        depth[0] -= 1
        if depth[0] == 1:
            stats["seen"] += 1
            if (e.get("key", "") in keys) if keys is not None else matches(e, p):
                stats["matched"] += 1
                if keys is not None:
                    found.add(e.get("key", ""))
                key = e.get("key", "")
                item = (key, ET.tostring(e, encoding="unicode"))
                if cap is None:
                    kept_all.append(item)
                else:
                    r = rank(seed, key)
                    if len(heap) < cap:
                        heapq.heappush(heap, (-r, item))
                    elif -heap[0][0] > r:
                        heapq.heapreplace(heap, (-r, item))
            root[0].remove(e)

    parser.StartElementHandler = start
    parser.EndElementHandler = end
    parser.CharacterDataHandler = tb.data
    sha = hashlib.sha256()
    total = 0
    src = sys.stdin.buffer
    parsing = True
    while True:
        chunk = src.read(1 << 20)
        if not chunk:
            break
        sha.update(chunk)
        total += len(chunk)
        if parsing:
            parser.Parse(chunk, False)
            # Early exit (keys mode): once every requested key is found, stop PARSING but keep
            # reading and hashing stdin to EOF, so an upstream `gzip -dc` never gets SIGPIPE
            # under `set -o pipefail` and the input SHA-256 still covers the whole stream.
            if keys is not None and found >= keys:
                parsing = False
                stats["early_exit_after_bytes"] = total
    if parsing:
        parser.Parse(b"", True)

    kept = sorted(kept_all if cap is None else [it for _, it in heap])
    doc = '<?xml version="1.0" encoding="UTF-8"?>\n<!DOCTYPE dblp SYSTEM "dblp.dtd">\n<dblp>\n' \
          + "".join(xml.strip() + "\n" for _, xml in kept) + "</dblp>\n"
    data = doc.encode("utf-8")
    if a.max_output_bytes is not None and len(data) > a.max_output_bytes:
        if os.path.exists(a.out):
            os.remove(a.out)
        sys.exit(f"output of {len(data)} bytes exceeds --max-output-bytes {a.max_output_bytes}; nothing written")
    with open(a.out, "wb") as f:
        f.write(data)
    st = {
        "profile": a.profile, "rules": p, "input_sha256_decompressed": sha.hexdigest(),
        "output_sha256": hashlib.sha256(data).hexdigest(), "output_bytes": len(data),
        "keys_missing": sorted(keys - {k for k, _ in kept}) if keys is not None else [],
        "parsing_stopped_early_after_bytes": stats.get("early_exit_after_bytes"),
        "input_bytes_decompressed": total, "records_seen": stats["seen"],
        "records_matched": stats["matched"], "records_kept": len(kept),
        "truncated_by_size_rule": cap is not None and stats["matched"] > cap,
        "output": os.path.basename(a.out),
    }
    with open(a.stats_out or a.out + ".stats.json", "w", encoding="utf-8") as f:
        json.dump(st, f, indent=2, sort_keys=True)
        f.write("\n")
    print(json.dumps(st, sort_keys=True), file=sys.stderr)


if __name__ == "__main__":
    main()
