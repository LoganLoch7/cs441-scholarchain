#!/usr/bin/env python3
"""Validate datasets/dataset-manifest.yaml (JSON-compatible YAML). Standard library only.

The validator checks required fields and explicit acquisition states. It does not scan prose:
XML notation, identifier grammar and documented limitations are allowed (human ruling B,
2026-11-08; the earlier word-list scan is withdrawn).

Three classes of entries:
  1. selected, acquired inputs (acquisition_state "acquired"): need retrieval UTC time, an
     https endpoint, exact selection parameters, observed bytes and record count, a SHA-256
     for every retrieved file (matching the file and its PROVENANCE.tsv line), licence
     evidence and valid samples.
  2. routes that were not acquired (acquisition_state "not_acquired"): need a reason and a
     route; they must NOT carry observed/verified fields (observed, files, sha256,
     retrieved_utc, verification, verified, record_count, bytes) outside the
     publisher_reported block. Publisher figures go only into publisher_reported, which
     itself may not contain observed/verified fields.
  3. deployment configuration: a documented configuration reference for the raw bucket
     (config_key, env_var), the S3 prefix layout and a state; no concrete bucket is
     required except in --mode deployment.

Modes
Evidence roots (review O3): evidence files are referenced as (root, relative path). Roots are
declared in evidence_roots.roots. --evidence-root NAME=DIR binds one root; a bare
--evidence-root DIR binds every root not bound explicitly. Example while the evidence is split:
  --evidence-root main=<terms evidence dir> --evidence-root orcid=<human evidence dir> \
  --evidence-root integration=<human evidence dir>
Acquired inputs with raw_evidence (raw responses outside the repository, committed sample derived
from them) are checked by check_acquired_derived, including byte-for-byte re-derivation.
Acquired inputs with external_evidence (retrieved files kept in a dated evidence directory outside
the repository, no committed sample; manifest 0.10.0) are checked by check_acquired_external:
backup SHA256SUMS digest and full check, frozen inventory == evidence directory (exact file set
and hashes), downloads / ledger / derived files against the inventory, and the record count.

Modes
  structural  shape and completeness of the manifest; class 2 rules; identifier roles (F9) and
              enrichment scheme tokens (R5); evidence paths relative (never a session path)
  strict      structural + --evidence-root REQUIRED (every terms record re-hashes and
              quote-matches) + every selected dataset has at least one acquired input and every
              acquired input is complete (class 1) + validate_samples.py passes
              + validate_review.py passes (derived_datasets content: review/**)
Derived datasets (derived_datasets, class 4): structural mode checks completeness, safe paths,
links to acquired inputs (source samples re-hashed), licence inheritance and that labels are
human-authored and absent from the package; validate_review.py checks the package content.
  deployment  strict + resolved infrastructure values (raw bucket state "resolved" with a
              valid S3 bucket name)

Exit status: 0 = PASS, 1 = FAIL, 2 = usage or parse error.
"""
import argparse
import hashlib
import html
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
DS = os.path.dirname(HERE)
SOURCE_NS = {"DBLP": "dblp:", "OPENALEX": "openalex:", "CROSSREF": "crossref:", "ORCID": "orcid:"}
SCHEME_TOKENS = {"doi", "dblp-pid", "openalex", "orcid", "ror", "crossref-member", "arxiv", "issn", "isbn"}
REQUIRED = ["name", "status", "source_type", "source_record_id", "purpose", "official_source", "documentation",
            "license", "access", "format", "schema", "subset_rule", "update_strategy", "linkage_fields",
            "privacy", "limitations", "validation_commands", "s3_raw_prefix", "inputs", "owner_agent"]
DEFERRED_REQUIRED = ["name", "status", "reason", "official_source", "license", "owner_agent"]
TOP = ["manifest_format", "manifest_version", "status", "owner_agent", "validation", "acquisition_states",
       "course_source", "human_rulings", "instructor_clarifications", "scale_policy", "deployment",
       "identifier_namespaces", "source_types", "subset_profiles", "datasets", "derived_datasets", "open_items",
       "change_log", "evidence_roots", "terms_evidence", "manifest_review"]
# Derived datasets (datasets/review/**; validated in content by validate_review.py).
DERIVED_REQUIRED = ["name", "kind", "status", "version", "owner_agent", "dir", "readme", "packaged_date", "producer",
                    "dataset_snapshot", "input_set_digest", "source_samples", "source_runs", "run_output_custody",
                    "files", "counts", "schema", "labels", "license", "limitations", "validation_commands"]
DERIVED_LICENSE = ["inherits_from", "summary", "redistribution", "attribution", "personal_data"]
STATES = {"acquired", "not_acquired"}
NOT_ACQUIRED_FORBIDDEN = {"observed", "files", "sha256", "retrieved_utc", "verification", "verified",
                          "record_count", "bytes", "observed_bytes", "observed_size",
                          "checksum", "md5", "size", "size_bytes"}  # review N4


def count_records(path):
    """Top-level record count of a retrieved JSON response (SPARQL bindings, OpenAlex results,
    Crossref message.items), or None for an unknown shape."""
    try:
        j = json.load(open(path, encoding="utf-8"))
    except (OSError, ValueError):
        return None
    if isinstance(j.get("results"), dict) and isinstance(j["results"].get("bindings"), list):
        return len(j["results"]["bindings"])
    if isinstance(j.get("results"), list):
        return len(j["results"])
    if isinstance(j.get("message"), dict) and isinstance(j["message"].get("items"), list):
        return len(j["message"]["items"])
    return None
PROFILE_KEYS = {"purpose": str, "record_types": list, "key_prefixes": list, "year_min": (int, type(None)),
                "year_max": (int, type(None)), "require_doi": bool, "max_works": (int, type(None)), "seed": str}
EVIDENCE_KEYS = ["id", "file", "url", "final_url", "retrieved_utc", "http_status", "bytes", "sha256", "quote"]
HEX64 = re.compile(r"^[0-9a-f]{64}$")
UTC = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$")
BUCKET = re.compile(r"^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$")
# Session-specific locations (ruling E): agent temp/scratch paths. A human's own checkout or
# evidence directory named in a human-run command is allowed.
SESSION_PATH = re.compile(r"(^|[\s'\"(=])/tmp/|/scratchpad/")


class Report:
    def __init__(self):
        self.errors = []

    def err(self, m):
        self.errors.append(m)

    def check(self, cond, m):
        if not cond:
            self.err(m)
        return cond


def empty(v):
    return v is None or (isinstance(v, (str, list, dict)) and len(v) == 0)


def keys_outside(node, skip, out):
    """Collect dict keys anywhere in node, not descending into keys named in skip."""
    if isinstance(node, dict):
        for k, v in node.items():
            out.add(k)
            if k not in skip:
                keys_outside(v, skip, out)
    elif isinstance(node, list):
        for v in node:
            keys_outside(v, skip, out)


def strings(node, path="$"):
    if isinstance(node, dict):
        for k, v in node.items():
            yield from strings(v, f"{path}.{k}")
    elif isinstance(node, list):
        for i, v in enumerate(node):
            yield from strings(v, f"{path}[{i}]")
    elif isinstance(node, str):
        yield path, node


def safe_relpath(p):
    return (isinstance(p, str) and p and not p.startswith("/") and "\\" not in p
            and all(s not in ("", ".", "..") for s in p.split("/")))


def fold(text):
    text = html.unescape(text)
    for a, b in (("‘", "'"), ("’", "'"), ("“", '"'), ("”", '"'), ("–", "-"),
                 ("—", "-"), (" ", " ")):
        text = text.replace(a, b)
    return re.sub(r"\s+", " ", text)


def page_text(raw):
    t = raw.decode("utf-8", errors="replace")
    t = re.sub(r"<script.*?</script>|<style.*?</style>", " ", t, flags=re.S)
    return fold(re.sub(r"<[^>]+>", " ", t)), fold(t)


def quote_found(quote, texts):
    parts = [p.strip() for p in fold(quote).split("...") if p.strip()]
    for t in texts:
        tt = re.sub(r"\s+([.,;:!?)])", r"\1", t)
        if all((p in t) or (re.sub(r"\s+([.,;:!?)])", r"\1", p) in tt) for p in parts):
            return True
    return False


def selected_names(m):
    return [n for n, d in m["datasets"].items() if isinstance(d, dict) and d.get("status") == "selected"]


def structural(m, r):
    for k in TOP:
        r.check(k in m, f"top-level key missing: {k}")
    if r.errors:
        return
    r.check(m["owner_agent"] == "dataset-engineer", "owner_agent must be dataset-engineer")
    r.check(m["source_types"] == {"DBLP": "dblp", "OPENALEX": "openalex", "CROSSREF": "crossref", "ORCID": "orcid"},
            "source_types must map DBLP/OPENALEX/CROSSREF/ORCID")
    r.check(set(m["acquisition_states"]) == STATES, "acquisition_states must define exactly acquired and not_acquired")
    ic = m["instructor_clarifications"]
    r.check(any(c.get("date") == "2026-11-07" and c.get("in_course_readme") is False for c in ic),
            "instructor clarification of 2026-11-07 (not in README) must be recorded")
    r.check("none" in str(m["scale_policy"].get("edge_gate", "")), "scale_policy.edge_gate must not impose a gate")

    # Evidence must not depend on a session path (ruling E).
    for path, s in strings(m):
        if SESSION_PATH.search(s):
            r.err(f"session-specific path in manifest at {path}: {s[:100]}")

    # Identifier roles (F9) and scheme tokens (R5).
    ns = m["identifier_namespaces"]
    srn = ns.get("source_record_namespaces", {})
    r.check(isinstance(srn, dict) and set(srn) == set(SOURCE_NS),
            "identifier_namespaces.source_record_namespaces must cover exactly DBLP, OPENALEX, CROSSREF, ORCID")
    for st, pre in SOURCE_NS.items():
        r.check(str(srn.get(st, "")).startswith(pre), f"source-record namespace for {st} must start with {pre!r}")
    schemes = ns.get("enrichment_identifier_schemes", {})
    r.check(isinstance(schemes, dict) and set(schemes) == SCHEME_TOKENS,
            f"enrichment_identifier_schemes must equal the core IdentifierScheme tokens {sorted(SCHEME_TOKENS)}")
    for st, text in srn.items():
        for scheme in SCHEME_TOKENS - {"openalex", "orcid"}:
            r.check(not str(text).startswith(scheme + ":"), f"enrichment scheme {scheme!r} used as the {st} source-record namespace")

    # Deployment configuration (class 3): a reference and layout, no concrete bucket required here.
    dep = m["deployment"]
    rb = dep.get("raw_bucket", {}) if isinstance(dep, dict) else {}
    for k in ["config_key", "env_var", "reference", "state"]:
        r.check(isinstance(rb, dict) and not empty(rb.get(k)), f"deployment.raw_bucket.{k} missing")
    r.check(rb.get("state") in ("unresolved", "resolved"), "deployment.raw_bucket.state must be unresolved or resolved")
    r.check("{raw_bucket}" in str(dep.get("prefix_layout", "")), "deployment.prefix_layout must use {raw_bucket}")

    # Evidence records.
    ev = {}
    for i, it in enumerate(m["terms_evidence"].get("items", [])):
        for k in EVIDENCE_KEYS:
            r.check(k in it and not empty(it[k]), f"terms_evidence.items[{i}] missing {k}")
        r.check(safe_relpath(it.get("file")), f"evidence {it.get('id')}: file must be relative to the evidence root")
        r.check(HEX64.match(str(it.get("sha256", ""))) is not None, f"evidence {it.get('id')}: bad sha256")
        r.check(UTC.match(str(it.get("retrieved_utc", ""))) is not None, f"evidence {it.get('id')}: bad retrieved_utc")
        r.check(isinstance(it.get("http_status"), int), f"evidence {it.get('id')}: http_status must be int")
        r.check(it.get("id") not in ev, f"duplicate evidence id {it.get('id')}")
        ev[it.get("id")] = it
    declared_roots = (m["evidence_roots"].get("roots") or {}) if isinstance(m["evidence_roots"], dict) else {}
    r.check(bool(declared_roots), "evidence_roots.roots must declare the named evidence roots")
    for it in m["terms_evidence"].get("items", []):
        r.check(it.get("root", "main") in declared_roots, f"evidence {it.get('id')}: undeclared evidence root {it.get('root', 'main')!r}")
    for dname, dd in m["datasets"].items():
        for inp in (dd.get("inputs") or []) if isinstance(dd, dict) else []:
            if inp.get("raw_evidence") is not None:
                r.check(inp["raw_evidence"].get("root") in declared_roots,
                        f"{dname}.inputs ({inp.get('id')}): raw_evidence root {inp['raw_evidence'].get('root')!r} is not declared")
            if inp.get("external_evidence") is not None:
                r.check(inp.get("acquisition_state") == "acquired",
                        f"{dname}.inputs ({inp.get('id')}): external_evidence is only valid on an acquired input")
                r.check(isinstance(inp["external_evidence"], dict) and inp["external_evidence"].get("root") in declared_roots,
                        f"{dname}.inputs ({inp.get('id')}): external_evidence root is not declared in evidence_roots.roots")

    # Datasets.
    ds = m["datasets"]
    sel = selected_names(m)
    hr = m["human_rulings"]
    r.check(sorted(hr.get("selected", [])) == sorted(sel), "human_rulings.selected must equal the datasets with status selected")
    deferred = [n for n, d in ds.items() if isinstance(d, dict) and d.get("status") == "deferred"]
    r.check(sorted(hr.get("deferred", [])) == sorted(deferred), "human_rulings.deferred must equal the datasets with status deferred")
    r.check(set(sel) | set(deferred) == set(ds), "every dataset must be selected or deferred")
    fmap = m["course_source"].get("field_map", {})
    r.check(len(fmap) >= 17, "course_source.field_map incomplete")
    for name in sel:
        d = ds[name]
        for k in REQUIRED:
            r.check(k in d and not empty(d[k]), f"{name}.{k} missing or empty")
        for fields in fmap.values():
            for f in fields:
                r.check(f in d, f"{name}: course field '{f}' missing")
        st = d.get("source_type")
        r.check(st in SOURCE_NS, f"{name}.source_type must be one of {sorted(SOURCE_NS)}")
        r.check(str(d.get("source_record_id", "")).startswith(SOURCE_NS.get(st, "?")),
                f"{name}.source_record_id must use the {SOURCE_NS.get(st)} namespace")
        lic = d.get("license", {})
        for k in ["name", "url", "verification", "redistribution", "evidence"]:
            r.check(k in lic and not empty(lic[k]), f"{name}.license.{k} missing")
        for e in lic.get("evidence", []):
            r.check(e in ev, f"{name}.license.evidence references unknown id {e}")
        r.check(str(d.get("s3_raw_prefix", "")).startswith("s3://{raw_bucket}/" + name + "/"),
                f"{name}.s3_raw_prefix must follow deployment.prefix_layout")
        r.check(d.get("owner_agent") == "dataset-engineer", f"{name}.owner_agent must be dataset-engineer")
        ids = set()
        for j, inp in enumerate(d.get("inputs", []) or []):
            where = f"{name}.inputs[{j}] ({inp.get('id')})"
            for k in ["id", "role", "acquisition_state", "route"]:
                r.check(not empty(inp.get(k)), f"{where}: {k} missing")
            r.check(inp.get("id") not in ids, f"{where}: duplicate input id")
            ids.add(inp.get("id"))
            state = inp.get("acquisition_state")
            r.check(state in STATES, f"{where}: acquisition_state must be acquired or not_acquired")
            if state == "not_acquired":
                r.check(not empty(inp.get("reason")), f"{where}: not_acquired input needs a reason")
                found = set()
                keys_outside(inp, {"publisher_reported"}, found)
                bad = found & NOT_ACQUIRED_FORBIDDEN
                r.check(not bad, f"{where}: not_acquired input carries observed/verified fields {sorted(bad)}")
                pr = inp.get("publisher_reported")
                if pr is not None:
                    pk = set()
                    keys_outside(pr, set(), pk)
                    pbad = {k for k in pk if k.startswith("observed") or k in ("verified", "verification", "sha256")}
                    r.check(not pbad, f"{where}: publisher_reported must hold publisher figures only, found {sorted(pbad)}")
                    for e in pr.get("evidence", []) if isinstance(pr, dict) else []:
                        r.check(e in ev, f"{where}: publisher_reported.evidence references unknown id {e}")
    for name in deferred:
        d = ds[name]
        for k in DEFERRED_REQUIRED:
            r.check(k in d and not empty(d[k]), f"deferred {name}.{k} missing")

    derived_structural(m, r)

    sp = m["subset_profiles"]
    for k in ["description", "implementation", "bias_and_truncation", "profiles"]:
        r.check(k in sp and not empty(sp[k]), f"subset_profiles.{k} missing")
    for pn in m["scale_policy"].get("measurement_ladder", []):
        r.check(pn in sp.get("profiles", {}), f"measurement_ladder profile {pn} undefined")
    for pn, p in sp.get("profiles", {}).items():
        for k, t in PROFILE_KEYS.items():
            r.check(k in p and isinstance(p[k], t) and not (t is int and isinstance(p[k], bool)),
                    f"profile {pn}.{k} missing or wrong type")
        if isinstance(p.get("year_min"), int) and isinstance(p.get("year_max"), int):
            r.check(p["year_min"] <= p["year_max"], f"profile {pn}: year_min > year_max")
        if isinstance(p.get("max_works"), int):
            r.check(p["max_works"] > 0, f"profile {pn}: max_works must be positive")
        r.check(bool(p.get("record_types")), f"profile {pn}: record_types empty")


def derived_structural(m, r):
    """Shape of derived_datasets entries (review queues). Content (file hashes, schema, counts) is
    validate_review.py's job; here: completeness, safe paths, provenance links to acquired inputs,
    and that no label file is part of a package (labels are human-authored, state 'absent')."""
    dd = m["derived_datasets"]
    if not r.check(isinstance(dd, dict), "derived_datasets must be an object"):
        return
    r.check(not empty(dd.get("description")), "derived_datasets.description missing")
    acquired = {f"{n}/{i.get('id')}" for n, d in m["datasets"].items() if isinstance(d, dict)
                for i in (d.get("inputs") or []) if i.get("acquisition_state") == "acquired"}
    for name, e in dd.items():
        if name == "description":
            continue
        where = f"derived_datasets.{name}"
        if not r.check(isinstance(e, dict), f"{where} must be an object"):
            continue
        for k in DERIVED_REQUIRED:
            r.check(k in e and not empty(e[k]), f"{where}.{k} missing or empty")
        r.check(e.get("owner_agent") == "dataset-engineer", f"{where}.owner_agent must be dataset-engineer")
        d = e.get("dir")
        r.check(safe_relpath(d) and str(d).startswith("review/"), f"{where}.dir must be a safe relative path under review/")
        r.check(e.get("readme") == f"{d}/README.md", f"{where}.readme must be {d}/README.md")
        r.check(re.fullmatch(r"\d{4}-\d{2}-\d{2}", str(e.get("packaged_date", ""))) is not None, f"{where}.packaged_date must be YYYY-MM-DD")
        r.check(HEX64.match(str(e.get("input_set_digest", ""))) is not None, f"{where}.input_set_digest must be 64 hex")
        for j, f in enumerate(e.get("files") or []):
            r.check(isinstance(f, dict) and safe_relpath(f.get("path")) and "/" not in str(f.get("path"))
                    and HEX64.match(str(f.get("sha256", ""))) is not None and isinstance(f.get("bytes"), int)
                    and not empty(f.get("role")),
                    f"{where}.files[{j}]: needs a plain file name inside dir, a SHA-256, bytes and a role")
        for j, s in enumerate(e.get("source_samples") or []):
            ref = f"{s.get('dataset')}/{s.get('input')}" if isinstance(s, dict) else "?"
            r.check(ref in acquired, f"{where}.source_samples[{j}]: {ref} is not an acquired input of datasets")
            for f in (s.get("files") or []) if isinstance(s, dict) else []:
                fp = os.path.join(DS, str(f.get("path", "")))
                r.check(safe_relpath(f.get("path")) and os.path.isfile(fp)
                        and hashlib.sha256(open(fp, "rb").read()).hexdigest() == f.get("sha256"),
                        f"{where}.source_samples[{j}]: {f.get('path')} missing or SHA-256 mismatch")
        for j, x in enumerate(e.get("source_runs") or []):
            r.check(isinstance(x, dict) and re.fullmatch(r"run-[0-9a-f-]{36}", str(x.get("run_id", ""))) is not None
                    and str(x.get("run_manifest_hash", "")).startswith("sha256:") and not empty(x.get("step")),
                    f"{where}.source_runs[{j}]: needs run_id, step and run_manifest_hash")
        cust = e.get("run_output_custody") or {}
        r.check(HEX64.match(str(cust.get("durable_copy_sha256", ""))) is not None and not empty(cust.get("verification")),
                f"{where}.run_output_custody needs durable_copy_sha256 and verification")
        lic = e.get("license") or {}
        for k in DERIVED_LICENSE:
            r.check(k in lic and not empty(lic[k]), f"{where}.license.{k} missing")
        for ref in lic.get("inherits_from", []):
            r.check(ref in acquired, f"{where}.license.inherits_from {ref!r} is not an acquired input")
        refs = {f"{s.get('dataset')}/{s.get('input')}" for s in e.get("source_samples") or [] if isinstance(s, dict)}
        r.check(set(lic.get("inherits_from", [])) == refs, f"{where}.license.inherits_from must equal the source_samples inputs")
        lab = e.get("labels") or {}
        r.check(lab.get("state") == "absent" and lab.get("files") == [] and lab.get("authored_by") == "human",
                f"{where}.labels: label files are human-authored and never part of the package (state 'absent', files [], authored_by 'human')")
        for j, x in enumerate(lab.get("expected_future_files") or []):
            r.check(isinstance(x, dict) and str(x.get("state", "")).startswith("absent") and "human" in str(x.get("state", "")),
                    f"{where}.labels.expected_future_files[{j}] must be marked absent and human-authored")


def root_dir(roots, name):
    """Directory bound to evidence root NAME (explicit NAME=DIR wins over a bare default DIR)."""
    return roots.get(name) or roots.get("*")


def verify_evidence(m, roots, r):
    for it in m["terms_evidence"]["items"]:
        rn = it.get("root", "main")
        base = root_dir(roots, rn)
        if not r.check(bool(base), f"evidence {it['id']}: no directory given for evidence root {rn!r}"):
            continue
        path = os.path.join(base, it["file"])
        if not r.check(os.path.isfile(path), f"evidence file missing under evidence root {rn!r}: {it['file']}"):
            continue
        raw = open(path, "rb").read()
        r.check(hashlib.sha256(raw).hexdigest() == it["sha256"], f"evidence {it['id']}: sha256 mismatch")
        r.check(len(raw) == it["bytes"], f"evidence {it['id']}: byte count mismatch")
        r.check(quote_found(it["quote"], page_text(raw)), f"evidence {it['id']}: quote not found verbatim")


def provenance_lines(path):
    out = {}
    if not os.path.isfile(path):
        return out
    for line in open(path, encoding="utf-8"):
        parts = line.rstrip("\n").split("\t")
        if len(parts) == 7 and not parts[0].startswith("#"):
            out[parts[0]] = {"url": parts[1], "time": parts[2], "status": parts[3], "bytes": parts[5], "sha256": parts[6]}
    return out


def read_log(path):
    """(data lines by file name, meta lines) of a retrieval log in PROVENANCE.tsv format."""
    data, meta = {}, []
    for line in open(path, encoding="utf-8"):
        parts = line.rstrip("\n").split("\t")
        if parts[0].startswith("#"):
            meta.append(line.rstrip("\n"))
        elif len(parts) == 7:
            data[parts[0]] = {"url": parts[1], "time": parts[2], "status": parts[3], "bytes": parts[5], "sha256": parts[6]}
    return data, meta


def check_acquired_derived(name, inp, ev, r, roots):
    """Acquired input whose raw responses are EVIDENCE outside the repository and whose committed
    sample is DERIVED from them (review O3; currently the ORCID API input). Checks: raw files
    (hash, size) against the manifest and the retrieval log; request URLs, statuses and times;
    selection rule, candidates SHA-256 and iDs (recomputed); the terms record; record count;
    and that re-running the deriver on the raw evidence reproduces the committed sample
    byte-for-byte."""
    where = f"{name}.inputs ({inp.get('id')})"
    ret = inp.get("retrieval") or {}
    r.check(UTC.match(str(ret.get("retrieved_utc", ""))) is not None, f"{where}: retrieval.retrieved_utc missing or not UTC")
    endpoint = str(ret.get("endpoint", ""))
    r.check(endpoint.startswith("https://"), f"{where}: retrieval.endpoint missing or not https")
    sel = ret.get("selection_parameters") or {}
    ids = sel.get("ids") if isinstance(sel.get("ids"), list) else []
    r.check(bool(sel.get("rule")) and isinstance(sel.get("max"), int) and bool(ids),
            f"{where}: retrieval.selection_parameters need rule, max and ids")
    r.check(len(ids) <= 10 and len(ids) == len(set(ids)), f"{where}: at most 10 distinct iDs allowed (got {len(ids)})")
    cf = sel.get("candidates_file") or {}
    cfp = os.path.join(DS, str(cf.get("path", "")))
    cand_ok = safe_relpath(cf.get("path")) and os.path.isfile(cfp) and \
        hashlib.sha256(open(cfp, "rb").read()).hexdigest() == cf.get("sha256")
    r.check(cand_ok, f"{where}: selection candidates_file missing or SHA-256 mismatch")
    if cand_ok and isinstance(sel.get("max"), int):
        cands = json.load(open(cfp, encoding="utf-8"))["candidates"]
        expect = sorted({c["orcid"] for c in cands if c.get("checksum_valid") is True})[: sel["max"]]
        r.check(ids == expect, f"{where}: selection ids do not follow the documented rule (expected {expect})")
    obs = inp.get("observed") or {}
    for k in ("bytes", "record_count", "requests"):
        r.check(isinstance(obs.get(k), int) and obs[k] > 0, f"{where}: observed.{k} missing")

    logrel = inp.get("retrieval_log")
    logp = os.path.join(DS, str(logrel or ""))
    if not r.check(safe_relpath(logrel) and os.path.isfile(logp), f"{where}: retrieval_log missing"):
        return
    logdata, logmeta = read_log(logp)
    rawe = inp.get("raw_evidence") or {}
    rn = rawe.get("root")
    base = root_dir(roots, rn) if rn else None
    files = rawe.get("files") or []
    r.check(bool(files), f"{where}: raw_evidence.files missing")
    names = [os.path.basename(str(f.get("path", ""))) for f in files]
    r.check(sorted(names) == sorted(logdata), f"{where}: raw_evidence files differ from the retrieval log entries")
    r.check(obs.get("requests") == len(files) == len(logdata), f"{where}: observed.requests {obs.get('requests')} != {len(files)} raw files / {len(logdata)} log lines")
    have_base = r.check(bool(base), f"{where}: no directory given for evidence root {rn!r} (use --evidence-root {rn}=DIR)")
    total, dirs, all_present = 0, set(), True
    for f in files:
        p = str(f.get("path", ""))
        if not r.check(safe_relpath(p) and HEX64.match(str(f.get("sha256", ""))) is not None,
                       f"{where}: raw evidence entry needs a relative path and a SHA-256"):
            all_present = False
            continue
        dirs.add(os.path.dirname(p))
        line = logdata.get(os.path.basename(p))
        r.check(line is not None and line["sha256"] == f["sha256"] and str(f.get("bytes")) == line["bytes"]
                and line["url"] == f.get("request_url") and line["time"] == f.get("retrieved_utc") and line["status"] == "200"
                and f.get("http_status") == 200,
                f"{where}: raw evidence {p} does not match its retrieval-log line (url, time, status, bytes, sha256)")
        r.check(str(f.get("request_url", "")).startswith(endpoint or "\0"), f"{where}: request_url of {p} outside retrieval.endpoint")
        if not have_base:
            all_present = False
            continue
        fp = os.path.join(base, p)
        if not r.check(os.path.isfile(fp), f"{where}: raw evidence file missing: {rn}:{p}"):
            all_present = False
            continue
        data = open(fp, "rb").read()
        total += len(data)
        r.check(hashlib.sha256(data).hexdigest() == f["sha256"], f"{where}: raw evidence {rn}:{p} SHA-256 mismatch")
        r.check(len(data) == f.get("bytes"), f"{where}: raw evidence {rn}:{p} byte count mismatch")
    if all_present:
        r.check(total == obs.get("bytes"), f"{where}: observed.bytes {obs.get('bytes')} != sum of raw evidence bytes {total}")
    times = sorted(str(f.get("retrieved_utc", "")) for f in files)
    r.check(not times or ret.get("retrieved_utc") == times[0], f"{where}: retrieval.retrieved_utc != earliest raw file time {times[0] if times else None}")
    meta = "\n".join(logmeta)
    r.check(f"candidates_sha256={cf.get('sha256')}" in meta and ("ids=" + " ".join(ids)) in meta
            and str(sel.get("rule", "\0")) in meta,
            f"{where}: retrieval log #selection lines do not match the manifest selection (rule, candidates_sha256, ids)")
    tr = inp.get("terms_record") or {}
    r.check(bool(tr.get("text")) and "accepted by the human" in str(tr.get("text")) and tr.get("evidence") in ev
            and bool(tr.get("date")),
            f"{where}: terms_record missing or incomplete (text with the human acceptance, date, evidence id)")
    r.check(bool(tr.get("evidence")) and any(l.startswith("#terms") and str(tr.get("evidence")) in l for l in logmeta),
            f"{where}: retrieval log has no #terms line naming {tr.get('evidence')}")
    dsm = inp.get("derived_sample") or {}
    dp = os.path.join(DS, str(dsm.get("path", "")))
    if not r.check(safe_relpath(dsm.get("path")) and os.path.isfile(dp), f"{where}: derived_sample missing"):
        return
    ddata = open(dp, "rb").read()
    r.check(hashlib.sha256(ddata).hexdigest() == dsm.get("sha256") and len(ddata) == dsm.get("bytes"),
            f"{where}: derived_sample SHA-256 or bytes mismatch")
    try:
        nrec = len(json.loads(ddata.decode("utf-8"))["records"])
    except (ValueError, KeyError, TypeError):
        nrec = None
    r.check(nrec is not None and nrec == obs.get("record_count"),
            f"{where}: observed.record_count {obs.get('record_count')} != {nrec} records in {dsm.get('path')}")
    r.check(dsm.get("derived_by") == "scripts/minimise_orcid.py", f"{where}: unsupported derived_by {dsm.get('derived_by')!r}")
    if all_present and len(dirs) == 1 and ids and dsm.get("derived_by") == "scripts/minimise_orcid.py":
        tmp = tempfile.mkdtemp(prefix="scholarchain-reminimise-")
        try:
            out = os.path.join(tmp, "out.json")
            run = subprocess.run([sys.executable, "-I", os.path.join(HERE, "minimise_orcid.py"), "--raw-dir",
                                  os.path.join(base, dirs.pop()), "--out", out] + ids, capture_output=True, text=True)
            same = run.returncode == 0 and os.path.isfile(out) and open(out, "rb").read() == ddata
        finally:
            shutil.rmtree(tmp, ignore_errors=True)
        r.check(same, f"{where}: re-minimising the raw evidence does not reproduce {dsm.get('path')} byte-for-byte")
    else:
        r.err(f"{where}: re-minimisation not possible (raw evidence incomplete or not in one directory)")
    le = inp.get("license_evidence") or []
    r.check(bool(le), f"{where}: license_evidence missing")
    for e in le:
        r.check(e in ev, f"{where}: license_evidence references unknown id {e}")
    sm = inp.get("samples") or {}
    r.check(bool(sm.get("dir")) and bool(sm.get("files")), f"{where}: samples missing")
    for f in sm.get("files", []):
        r.check(os.path.isfile(os.path.join(DS, sm.get("dir", ""), f)), f"{where}: sample file missing {sm.get('dir')}/{f}")


_SUMS_CACHE = {}


def _sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def _read_sums(path):
    """{relative path (leading './' removed): sha256} of a sha256sum-format file, or None."""
    out = {}
    try:
        lines = open(path, encoding="utf-8").read().splitlines()
    except (OSError, UnicodeDecodeError):
        return None
    for line in lines:
        mm = re.fullmatch(r"([0-9a-f]{64})  (.+)", line)
        if not mm:
            return None
        p = mm.group(2)[2:] if mm.group(2).startswith("./") else mm.group(2)
        out[p] = mm.group(1)
    return out


def _verify_sums(base_dir, sums):
    """sha256sum -c over base_dir (cached per directory and list): list of failure messages."""
    key = (os.path.realpath(base_dir), tuple(sorted(sums.items())))
    if key not in _SUMS_CACHE:
        bad = []
        for p, h in sorted(sums.items()):
            fp = os.path.join(base_dir, p)
            if not os.path.isfile(fp):
                bad.append(f"missing {p}")
            elif _sha256_file(fp) != h:
                bad.append(f"SHA-256 mismatch {p}")
        _SUMS_CACHE[key] = bad
    return _SUMS_CACHE[key]


def _tree_links(d):
    """Symbolic links (to files or directories, broken or not) at or beneath d, relative to d.
    os.walk lists symlinked entries (without descending into symlinked directories) and hashing
    would follow a symlinked file, so the evidence could live anywhere. The live evidence
    directory must hold real files only (interim code review, symlink refusal)."""
    if os.path.islink(d):
        return ["."]
    out = []
    for dp, dns, fns in os.walk(d):
        for n in dns + fns:
            if os.path.islink(os.path.join(dp, n)):
                out.append(os.path.relpath(os.path.join(dp, n), d).replace(os.sep, "/"))
    return sorted(out)


def _tree_files(d):
    """Regular (non-symlink) files beneath d, relative to d. Callers refuse links first."""
    out = set()
    for dp, dns, fns in os.walk(d):
        for fn in fns:
            if not os.path.islink(os.path.join(dp, fn)):
                out.add(os.path.relpath(os.path.join(dp, fn), d).replace(os.sep, "/"))
    return out


def _json_at(path, keys):
    try:
        v = json.load(open(path, encoding="utf-8"))
        for k in keys:
            v = v[k]
        return v
    except (OSError, ValueError, KeyError, TypeError, IndexError):
        return None


# retrieval.<key> of an external_evidence input, each checked against a field of a fixed
# evidence file (when the key is present the file must be an inventory member).
_EXT_TIME_SOURCES = (
    ("completed_utc", "release/release-provenance.json", ["completed_utc"]),
    ("selection_created_utc", "dblp/selection-provenance.json", ["created_utc"]),
)

# observed.additional_counts keys, by the schema of the count_source report they are read from.
_ADDITIONAL_COUNT_SOURCES = {
    "integration-dblp-selection-report-v1": {
        "release_records_seen_total": lambda j: j["counts"]["records_seen_total"],
        "release_decompressed_bytes": lambda j: j["release"]["decompressed_bytes"],
        "release_decompressed_sha256": lambda j: j["release"]["decompressed_sha256"],
        "in_scope_records_conf_kdd": lambda j: j["counts"]["in_scope_records"],
        "excluded_total": lambda j: j["counts"]["excluded_total"],
        "excluded_by_reason": lambda j: j["counts"]["excluded_by_reason"],
        "selected_by_year": lambda j: j["counts"]["selected_by_year"],
        "distinct_seed_dois": lambda j: j["dois"]["distinct_dois"],
        "selected_xml_bytes": lambda j: sum(j["span_decision"]["xml_bytes_by_year"].values()),
        "dtd_general_entities": lambda j: j["dtd"]["general_entities"],
    },
}


def check_acquired_external(name, inp, ev, r, roots):
    """Acquired input whose retrieved files stay in a dated evidence directory OUTSIDE the
    repository (too large to commit; the integration-kdd-2021-2023 inputs, manifest 0.10.0).
    Custody chain: the backup's SHA256SUMS (digest recorded in the manifest) must verify in full
    (sha256sum -c); it lists the frozen per-file inventory, whose digest is also recorded; the
    live evidence directory must hold exactly the inventory's file set with the listed hashes,
    as real files (any symbolic link in it, to a file or a directory, is refused).
    Then every downloaded / derived file named by the entry must be an inventory entry with the
    same SHA-256 and its recorded size; a request ledger must account for every request (count,
    statuses, body bytes, first/last time, every body SHA-256 equal to the inventory); a declared
    count source must reproduce observed.record_count. When present, observed.additional_counts
    (from the count_source report), observed.doi_not_found_list / doi_not_found (from the
    ledger), retrieval.completed_utc / selection_created_utc (_EXT_TIME_SOURCES) and
    derived_files[].records (selection report files[] and a direct top-level record count) are
    machine-checked too. No committed sample is required, but the entry must say why
    (samples_note)."""
    where = f"{name}.inputs ({inp.get('id')})"
    ret = inp.get("retrieval") or {}
    endpoint = str(ret.get("endpoint", ""))
    r.check(UTC.match(str(ret.get("retrieved_utc", ""))) is not None, f"{where}: retrieval.retrieved_utc missing or not UTC")
    r.check(endpoint.startswith("https://"), f"{where}: retrieval.endpoint missing or not https")
    r.check(isinstance(ret.get("selection_parameters"), dict) and bool(ret["selection_parameters"]),
            f"{where}: retrieval.selection_parameters missing")
    r.check(not empty(ret.get("run_by")), f"{where}: retrieval.run_by missing (who ran the acquisition)")
    obs = inp.get("observed") or {}
    for k in ("bytes", "record_count"):
        r.check(isinstance(obs.get(k), int) and not isinstance(obs.get(k), bool) and obs[k] > 0,
                f"{where}: observed.{k} missing")
    le = inp.get("license_evidence") or []
    r.check(bool(le), f"{where}: license_evidence missing")
    for e in le:
        r.check(e in ev, f"{where}: license_evidence references unknown id {e}")
    r.check(not empty(inp.get("samples_note")), f"{where}: samples_note missing (why no committed sample)")
    ee = inp.get("external_evidence") or {}
    rn = ee.get("root")
    base = root_dir(roots, rn) if rn else None
    if not r.check(bool(base), f"{where}: no directory given for evidence root {rn!r} (use --evidence-root {rn}=DIR)"):
        return
    shape_ok = True
    for k in ("dir", "backup_dir"):
        shape_ok &= r.check(safe_relpath(ee.get(k)), f"{where}: external_evidence.{k} must be a safe path relative to the evidence root")
    inv = ee.get("inventory") or {}
    for k, v in (("sha256sums_sha256", ee.get("sha256sums_sha256")), ("inventory.sha256", inv.get("sha256"))):
        shape_ok &= r.check(HEX64.match(str(v or "")) is not None, f"{where}: external_evidence.{k} must be 64 hex")
    shape_ok &= r.check(safe_relpath(inv.get("path")), f"{where}: external_evidence.inventory.path must be relative to backup_dir")
    if not shape_ok:
        return
    bdir = os.path.join(base, ee["backup_dir"])
    sums_p = os.path.join(bdir, "SHA256SUMS")
    if not r.check(os.path.isfile(sums_p), f"{where}: backup SHA256SUMS missing: {rn}:{ee['backup_dir']}/SHA256SUMS"):
        return
    if not r.check(_sha256_file(sums_p) == ee["sha256sums_sha256"],
                   f"{where}: backup SHA256SUMS digest differs from external_evidence.sha256sums_sha256"):
        return
    sums = _read_sums(sums_p)
    if not r.check(bool(sums), f"{where}: backup SHA256SUMS unreadable or not in sha256sum format"):
        return
    for msg in _verify_sums(bdir, sums):
        r.err(f"{where}: backup SHA256SUMS check failed: {msg}")
    r.check(sums.get(inv["path"]) == inv["sha256"],
            f"{where}: inventory {inv['path']} is not listed in the backup SHA256SUMS with the recorded digest")
    inv_p = os.path.join(bdir, inv["path"])
    inventory = _read_sums(inv_p) if os.path.isfile(inv_p) else None
    if not r.check(bool(inventory) and _sha256_file(inv_p) == inv["sha256"],
                   f"{where}: inventory {inv['path']} missing, unreadable or SHA-256 mismatch"):
        return
    r.check(ee.get("file_count") == len(inventory),
            f"{where}: external_evidence.file_count {ee.get('file_count')} != {len(inventory)} inventory entries")
    edir = os.path.join(base, ee["dir"])
    if not r.check(os.path.isdir(edir), f"{where}: evidence directory missing: {rn}:{ee['dir']}"):
        return
    links = _tree_links(edir)
    if not r.check(not links, f"{where}: evidence directory contains symbolic links (refused; real files only): {links[:5]}"):
        return
    present = _tree_files(edir)
    extra, missing = sorted(present - set(inventory)), sorted(set(inventory) - present)
    r.check(not extra, f"{where}: evidence directory holds files outside the inventory: {extra[:5]}")
    r.check(not missing, f"{where}: evidence directory lacks inventory files: {missing[:5]}")
    for msg in _verify_sums(edir, {p: h for p, h in inventory.items() if p in present}):
        r.err(f"{where}: evidence directory differs from the inventory: {msg}")

    def in_inventory(entry, label):
        p = str(entry.get("path", ""))
        if not r.check(safe_relpath(p) and HEX64.match(str(entry.get("sha256", ""))) is not None,
                       f"{where}: {label} entry needs a relative path and a SHA-256"):
            return False
        r.check(inventory.get(p) == entry["sha256"], f"{where}: {label} {p}: SHA-256 differs from the inventory")
        fp = os.path.join(edir, p)
        r.check(os.path.isfile(fp) and os.path.getsize(fp) == entry.get("bytes"), f"{where}: {label} {p}: byte count mismatch")
        return True

    downloads = inp.get("downloads") or []
    ledger = inp.get("ledger")
    r.check(bool(downloads) != bool(ledger), f"{where}: exactly one of downloads (direct files) or ledger (request ledger) required")
    if downloads:
        prov = {}
        pp = inp.get("provenance_file")
        if r.check(safe_relpath(pp) and os.path.isfile(os.path.join(edir, str(pp))),
                   f"{where}: provenance_file missing in the evidence directory"):
            for line in open(os.path.join(edir, pp), encoding="utf-8").read().splitlines()[1:]:
                c = line.split("\t")
                if len(c) == 8:
                    prov[c[0]] = {"url": c[1], "time": c[2], "status": c[3], "bytes": c[5], "md5": c[6], "sha256": c[7]}
        total = 0
        for f in downloads:
            if not in_inventory(f, "download"):
                continue
            total += f.get("bytes") if isinstance(f.get("bytes"), int) else 0
            line = prov.get(os.path.basename(f["path"]))
            r.check(line is not None and line["url"] == f.get("request_url") and line["time"] == f.get("retrieved_utc")
                    and line["status"] == "200" and f.get("http_status") == 200 and line["bytes"] == str(f.get("bytes"))
                    and line["md5"] == f.get("md5") and line["sha256"] in ("", f["sha256"]),
                    f"{where}: download {f['path']} does not match its provenance line (url, time, status, bytes, md5, sha256)")
            r.check(str(f.get("request_url", "")).startswith(endpoint or "\0"),
                    f"{where}: request_url of {f['path']} outside retrieval.endpoint")
        r.check(total == obs.get("bytes"), f"{where}: observed.bytes {obs.get('bytes')} != sum of download bytes {total}")
        times = sorted(str(f.get("retrieved_utc", "")) for f in downloads)
        r.check(ret.get("retrieved_utc") == times[0], f"{where}: retrieval.retrieved_utc != earliest download time {times[0]}")
    if ledger and in_inventory(ledger, "ledger"):
        try:
            reqs = [x for x in (json.loads(l) for l in open(os.path.join(edir, ledger["path"]), encoding="utf-8"))
                    if x.get("event") == "request"]
        except (OSError, ValueError):
            reqs = None
        if r.check(bool(reqs), f"{where}: ledger {ledger['path']} unreadable or without request lines"):
            ldir = os.path.dirname(ledger["path"])
            r.check(len(reqs) == obs.get("requests"), f"{where}: observed.requests {obs.get('requests')} != {len(reqs)} ledger requests")
            r.check(sum(int(x.get("bytes") or 0) for x in reqs) == obs.get("bytes"),
                    f"{where}: observed.bytes {obs.get('bytes')} != sum of ledger body bytes")
            allowed = {tuple(o) for o in (ledger.get("allowed_outcomes") or [])}
            r.check(bool(allowed) and all((x.get("outcome"), x.get("status")) in allowed for x in reqs),
                    f"{where}: ledger has an outcome/status outside allowed_outcomes {sorted(allowed)}")
            st = sorted(str(x.get("started_utc", "")) for x in reqs)
            r.check(ret.get("retrieved_utc") == st[0] and ret.get("last_request_utc") == st[-1],
                    f"{where}: retrieval.retrieved_utc / last_request_utc != ledger first/last request time ({st[0]} / {st[-1]})")
            badbody = [x.get("file") for x in reqs if inventory.get(f"{ldir}/{x.get('file')}") != x.get("sha256")]
            r.check(not badbody, f"{where}: ledger body SHA-256 differs from the inventory: {badbody[:3]}")
            for out_name, key in (("accepted", "accepted"), ("not_found", "notfound")):
                if out_name in obs:
                    n = sum(1 for x in reqs if x.get("outcome") == key)
                    r.check(n == obs[out_name], f"{where}: observed.{out_name} {obs[out_name]} != {n} ledger '{key}' requests")
            # Not-found DOIs: union of the per-request not_found lists (batched OpenAlex) and the
            # DOIs of 'notfound' requests (per-DOI Crossref), from the ledger.
            if "doi_not_found_list" in obs:
                nf = sorted({d for x in reqs for d in (x.get("not_found") or [])}
                            | {d for x in reqs if x.get("outcome") == "notfound" for d in (x.get("dois") or [])})
                lst = obs["doi_not_found_list"]
                r.check(isinstance(lst, list) and lst == sorted(set(lst)) and lst == nf,
                        f"{where}: observed.doi_not_found_list differs from the ledger's not-found DOIs {nf} (sorted, unique)")
                if "doi_not_found" in obs:
                    r.check(obs["doi_not_found"] == len(nf),
                            f"{where}: observed.doi_not_found {obs['doi_not_found']} != {len(nf)} ledger not-found DOIs")
    if "doi_not_found_list" in obs and not ledger:
        r.err(f"{where}: observed.doi_not_found_list needs a request ledger to be checked against")
    # Additional retrieval times, each from a fixed evidence file (inventory member).
    for key, rel, jp in _EXT_TIME_SOURCES:
        if key in ret:
            v = _json_at(os.path.join(edir, rel), jp) if inventory.get(rel) is not None else None
            r.check(v is not None and v == ret[key],
                    f"{where}: retrieval.{key} {ret[key]!r} != {v!r} at {rel} {jp}")
    cs = inp.get("count_source") or {}
    report = None
    if r.check(safe_relpath(cs.get("path")) and isinstance(cs.get("json_path"), list),
               f"{where}: count_source (path, json_path) missing"):
        r.check(inventory.get(cs["path"]) is not None, f"{where}: count_source {cs['path']} is not an inventory file")
        v = _json_at(os.path.join(edir, cs["path"]), cs["json_path"])
        r.check(v == obs.get("record_count"),
                f"{where}: observed.record_count {obs.get('record_count')} != {v} at {cs['path']} {cs['json_path']}")
        if inventory.get(cs["path"]) is not None:
            report = _json_at(os.path.join(edir, cs["path"]), [])
    rschema = report.get("schema") if isinstance(report, dict) else None
    # additional_counts: every key must have a machine-checkable source in the count_source report.
    ac = obs.get("additional_counts")
    if ac is not None:
        table = _ADDITIONAL_COUNT_SOURCES.get(rschema)
        if r.check(isinstance(ac, dict) and table is not None,
                   f"{where}: observed.additional_counts cannot be machine-checked (count_source schema {rschema!r})"):
            for k, want in ac.items():
                if not r.check(k in table, f"{where}: observed.additional_counts.{k} has no machine-checkable source in {cs.get('path')}"):
                    continue
                try:
                    got = table[k](report)
                except (KeyError, TypeError, ValueError, AttributeError):
                    got = None
                r.check(got is not None and got == want,
                        f"{where}: observed.additional_counts.{k} {want!r} != {got!r} from {cs.get('path')}")
    rfiles = {}
    if rschema in _ADDITIONAL_COUNT_SOURCES and isinstance(report.get("files"), list):
        rfiles = {(str(x.get("name")), str(x.get("sha256"))): x.get("records") for x in report["files"] if isinstance(x, dict)}
    for f in inp.get("derived_files") or []:
        if not in_inventory(f, "derived file") or "records" not in f:
            continue
        p = f["path"]
        rep = rfiles.get((os.path.basename(p), f["sha256"]))
        direct = None
        if p.endswith(".xml") and os.path.isfile(os.path.join(edir, p)):
            with open(os.path.join(edir, p), "rb") as fh:
                direct = sum(1 for line in fh if line.startswith(b"<inproceedings "))
        r.check(rep is not None and direct is not None and f["records"] == rep == direct,
                f"{where}: derived file {p}: records {f['records']!r} != selection report {rep!r} / "
                f"top-level <inproceedings> count {direct!r}")


def check_acquired(name, inp, ev, r, roots=None):
    if inp.get("external_evidence") is not None:
        return check_acquired_external(name, inp, ev, r, roots or {})
    if inp.get("raw_evidence") is not None:
        return check_acquired_derived(name, inp, ev, r, roots or {})
    where = f"{name}.inputs ({inp.get('id')})"
    ret = inp.get("retrieval") or {}
    r.check(UTC.match(str(ret.get("retrieved_utc", ""))) is not None, f"{where}: retrieval.retrieved_utc missing or not UTC")
    r.check(str(ret.get("endpoint", "")).startswith("https://"), f"{where}: retrieval.endpoint missing or not https")
    r.check(isinstance(ret.get("selection_parameters"), dict) and ret["selection_parameters"],
            f"{where}: retrieval.selection_parameters missing")
    for qf in (ret.get("selection_parameters") or {}).get("query_files", []) + \
            ([ret["selection_parameters"]["seed_file"]] if isinstance(ret.get("selection_parameters"), dict)
             and ret["selection_parameters"].get("seed_file") else []):
        fp = os.path.join(DS, qf.get("path", ""))
        r.check(safe_relpath(qf.get("path")) and os.path.isfile(fp)
                and hashlib.sha256(open(fp, "rb").read()).hexdigest() == qf.get("sha256"),
                f"{where}: selection file {qf.get('path')} missing or SHA-256 mismatch")
    obs = inp.get("observed") or {}
    r.check(isinstance(obs.get("bytes"), int) and obs["bytes"] > 0, f"{where}: observed.bytes missing")
    r.check(isinstance(obs.get("record_count"), int) and obs["record_count"] > 0, f"{where}: observed.record_count missing")
    files = inp.get("files") or []
    r.check(bool(files), f"{where}: files (retrieved files with SHA-256) missing")
    prov = provenance_lines(os.path.join(DS, inp.get("provenance_file", ""))) if inp.get("provenance_file") else {}
    r.check(bool(inp.get("provenance_file")) and bool(prov), f"{where}: provenance_file missing or empty")
    total = 0
    for f in files:
        p = f.get("path")
        if not r.check(safe_relpath(p) and HEX64.match(str(f.get("sha256", ""))) is not None,
                       f"{where}: file entry needs a relative path and a SHA-256"):
            continue
        fp = os.path.join(DS, p)
        if not r.check(os.path.isfile(fp), f"{where}: retrieved file missing: {p}"):
            continue
        data = open(fp, "rb").read()
        total += len(data)
        r.check(hashlib.sha256(data).hexdigest() == f["sha256"], f"{where}: SHA-256 mismatch for {p}")
        r.check(len(data) == f.get("bytes"), f"{where}: byte count mismatch for {p}")
        line = prov.get(os.path.basename(p))
        r.check(line is not None and line["sha256"] == f["sha256"] and line["url"] == f.get("request_url")
                and line["time"] == f.get("retrieved_utc") and line["status"] == "200",
                f"{where}: {p} does not match its PROVENANCE.tsv line (url, time, status, sha256)")
    r.check(not files or total == obs.get("bytes"), f"{where}: observed.bytes {obs.get('bytes')} != sum of file bytes {total}")
    # Review N3: record count from the primary (first) file; input-level time and endpoint vs the files.
    if files and safe_relpath(files[0].get("path")) and os.path.isfile(os.path.join(DS, files[0]["path"])):
        n = count_records(os.path.join(DS, files[0]["path"]))
        r.check(n is not None and n == obs.get("record_count"),
                f"{where}: observed.record_count {obs.get('record_count')} != {n} records in {files[0]['path']}")
    times = sorted(str(f.get("retrieved_utc", "")) for f in files)
    r.check(not times or ret.get("retrieved_utc") == times[0],
            f"{where}: retrieval.retrieved_utc {ret.get('retrieved_utc')} != earliest file time {times[0] if times else None}")
    for f in files:
        r.check(str(f.get("request_url", "")).startswith(str(ret.get("endpoint", "")) or "\0"),
                f"{where}: request_url of {f.get('path')} does not start with retrieval.endpoint {ret.get('endpoint')}")
    le = inp.get("license_evidence") or []
    r.check(bool(le), f"{where}: license_evidence missing")
    for e in le:
        r.check(e in ev, f"{where}: license_evidence references unknown id {e}")
    sm = inp.get("samples") or {}
    r.check(bool(sm.get("dir")) and bool(sm.get("files")), f"{where}: samples missing")
    for f in sm.get("files", []):
        r.check(os.path.isfile(os.path.join(DS, sm.get("dir", ""), f)), f"{where}: sample file missing {sm.get('dir')}/{f}")


def strict(m, r, roots, manifest_path):
    if not roots:
        r.err("strict mode requires --evidence-root: every terms record must be re-hashed and quote-matched")
    else:
        for rn in m["evidence_roots"]["roots"]:
            r.check(bool(root_dir(roots, rn)), f"no directory given for evidence root {rn!r} (use --evidence-root {rn}=DIR or a bare DIR)")
        verify_evidence(m, roots, r)
    ev = {it["id"] for it in m["terms_evidence"]["items"]}
    for name in selected_names(m):
        inputs = m["datasets"][name].get("inputs", [])
        acquired = [i for i in inputs if i.get("acquisition_state") == "acquired"]
        if not acquired:
            reasons = "; ".join(str(i.get("reason", "")) for i in inputs)
            r.err(f"{name}: selected dataset has no acquired input ({reasons[:200]})")
        for inp in acquired:
            check_acquired(name, inp, ev, r, roots)
    vs = subprocess.run([sys.executable, "-I", os.path.join(HERE, "validate_samples.py")], capture_output=True, text=True)
    r.check(vs.returncode == 0, "validate_samples.py failed: " + " | ".join(vs.stdout.strip().splitlines()[-3:]))
    vr = subprocess.run([sys.executable, "-I", os.path.join(HERE, "validate_review.py"), "--manifest", manifest_path],
                        capture_output=True, text=True)
    r.check(vr.returncode == 0, "validate_review.py failed: " + " | ".join(vr.stdout.strip().splitlines()[-3:]))


def deployment(m, r):
    rb = m["deployment"]["raw_bucket"]
    r.check(rb.get("state") == "resolved" and isinstance(rb.get("value"), str) and BUCKET.match(rb["value"]) is not None,
            f"deployment.raw_bucket is not resolved (state={rb.get('state')!r}, value={rb.get('value')!r}); "
            f"set {rb.get('config_key')} / {rb.get('env_var')} from infrastructure outputs")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", choices=["structural", "strict", "deployment"], required=True)
    ap.add_argument("--manifest", default=os.path.join(DS, "dataset-manifest.yaml"))
    ap.add_argument("--evidence-root", action="append", default=[],
                    help="NAME=DIR binds evidence root NAME; a bare DIR binds every root not named explicitly. Repeatable.")
    a = ap.parse_args()
    roots = {}
    for v in a.evidence_root:
        mm = re.fullmatch(r"([a-z][a-z0-9-]*)=(.+)", v)
        if mm:
            roots[mm.group(1)] = mm.group(2)
        else:
            roots["*"] = v
    try:
        with open(a.manifest, encoding="utf-8") as f:
            m = json.load(f)
    except (OSError, ValueError) as e:
        print(f"FAIL: cannot parse manifest as JSON-compatible YAML: {e}")
        return 2
    r = Report()
    structural(m, r)
    if a.mode == "structural" and roots and not r.errors:
        verify_evidence(m, roots, r)
    if a.mode in ("strict", "deployment") and not r.errors:
        strict(m, r, roots, a.manifest)
        if a.mode == "deployment":
            deployment(m, r)
    for e in r.errors:
        print(f"FAIL: {e}")
    states = [(n, i.get("id"), i.get("acquisition_state")) for n in selected_names(m) for i in m["datasets"][n].get("inputs", [])] \
        if not any(e.startswith("top-level") for e in r.errors) else []
    for n, i, s in states:
        print(f"input {n}/{i}: {s}")
    print(f"mode={a.mode} errors={len(r.errors)} evidence_checked={'yes' if roots else 'no'} "
          f"evidence_roots={','.join(sorted(k if k != '*' else 'default' for k in roots)) or 'none'}")
    print("RESULT: " + ("PASS" if not r.errors else "FAIL"))
    return 0 if not r.errors else 1


if __name__ == "__main__":
    sys.exit(main())
