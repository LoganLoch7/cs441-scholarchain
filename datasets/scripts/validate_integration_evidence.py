#!/usr/bin/env python3
"""Step 4 (HUMAN-RUN, offline): validate the integration evidence directory and produce the
hadoop run configuration and file lists. Owner: dataset-engineer. Standard library only.
DRY-RUN BY DEFAULT (all checks run; nothing is written without --execute). Hadoop is NOT run.

INTEGRATION sample only, not the course's final scale.

    python3 -I datasets/scripts/validate_integration_evidence.py --evidence-dir DIR [--execute]

Checks (any failure: exit 1, nothing written):
  limits     read from the hadoop example run configuration (--template-run-conf, default
             modules/hadoop/conf/kdd2023-sample.run.conf): maxInputBytes must be 16,777,216 and
             maxEnvelopeBytes 1,048,576 (HA10); maxRecordBytes, maxPrologBytes, maxDtdBytes and
             maxDtdEntities are applied as configured.
  release    xml.gz and DTD re-hashed: publisher MD5 and recorded SHA-256 and bytes.
  selection  every dblp/ file re-hashed against the selection report; every XML file re-parsed
             with expat + the DTD and must hold exactly its records (key, SHA-256) from
             selected-records.tsv; records <= maxRecordBytes; prolog <= maxPrologBytes; DTD copy
             byte-identical to the verified DTD, <= maxDtdBytes, entity rule; count identities.
  openalex   every accepted response re-hashed and re-checked with the same single-page rules as
             at retrieval; every request DOI of the span covered exactly once (found / not found /
             unrequestable-listed); otherwise FAIL (resume enrichment; never fall back for it).
  crossref   every accepted body re-hashed and re-checked; every request DOI covered exactly once
             (accepted or 404 not found).
  quarantine no selected file lies under quarantine/ or orphans/ or lacks an accepted ledger line.
  ledgers    read-only: a ledger whose last line is unterminated (interrupted append) or a stored
             body without a ledger request line FAILS; the enrichment tool's next run recovers both
             visibly (ledger-torn-NNN.bin, orphans/). Recovery events are reported.
  roles      dblp-xml, openalex and crossref must each have at least one file in the chosen span
             (hadoop refuses an empty list; an absent source would silently drop it): else FAIL.
  labels     source snapshot labels come from the actual retrieval days of the responses for units
             owned by the chosen span (years dropped by the fallback do not count).
  recovery   every orphans/** file and ledger-torn-*.bin must have its recovery event (else FAIL:
             an earlier recovery was interrupted; rerun the enrichment tool once); all such files
             are listed in gate-report.json.
  sizes      ACTUAL bytes: XML files of the span years + DTD + accepted OpenAlex responses of the
             span years + crossref envelopes (built here, Phase 3 field list, packed <= 1 MiB,
             never splitting an item) + the retained ORCID sidecar copy. Every envelope file <=
             maxEnvelopeBytes; DTD <= maxDtdBytes; total <= maxInputBytes. If 2021-2023 does not
             fit, the COMPLETE 2022-2023 set is tried (fallback by rule, renamed
             integration-kdd-2022-2023); if that does not fit either: STOP (exit 3). No file is
             shortened and no work is dropped.
With --execute: writes DIR/hadoop-input-<span>/ (refused if it exists): crossref/ envelopes,
orcid/orcid-minimised.json (byte-identical copy, SHA-256 checked), crossref-envelope-items.tsv,
input-files.tsv, run.conf (hadoop-run-config-v1, every path relative to --input-root DIR),
gate-report.json; then re-stats every listed file and re-checks the totals.
Later hadoop command (NOT run here):
  RunIngestion --config DIR/hadoop-input-<span>/run.conf --input-root DIR --out OUT --repo REPO
"""
import argparse
import json
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.dont_write_bytecode = True  # never leave __pycache__ in the repository
sys.path.insert(0, os.path.join(HERE, "lib"))
sys.path.insert(0, HERE)
import derive_dblp_selection as dds  # noqa: E402
import enrich_crossref as ecr  # noqa: E402
import enrich_openalex as eoa  # noqa: E402
import integration_common as ic  # noqa: E402

DEFAULT_TEMPLATE = os.path.join(ic.REPO_DIR, "modules", "hadoop", "conf", "kdd2023-sample.run.conf")
CROSSREF_FIELDS = ["DOI", "type", "title", "author", "issued", "published", "container-title", "event", "publisher",
                   "member", "prefix", "page", "ISBN", "ISSN", "references-count", "is-referenced-by-count",
                   "license", "update-to", "relation"]
LIMIT_KEYS = ["maxInputBytes", "maxEnvelopeBytes", "maxRecordBytes", "maxPrologBytes", "maxDtdBytes", "maxDtdEntities"]


class Gate:
    def __init__(self):
        self.checks = []
        self.errors = []

    def ok(self, cond, name, detail=""):
        self.checks.append({"check": name, "result": "PASS" if cond else "FAIL", "detail": detail})
        if not cond:
            self.errors.append(f"{name}: {detail}")
        return cond

    def require(self, cond, name, detail=""):
        if not self.ok(cond, name, detail):
            raise ic.StopRun(f"{name}: {detail}")


def read_template(path):
    text = open(path, encoding="utf-8").read()
    m = re.search(r"^scholarchainHadoop\s*\{(.*?)^\}", text, re.S | re.M)
    if not m:
        raise ic.StopRun(f"{path}: no scholarchainHadoop block")
    limits = {}
    for k in LIMIT_KEYS:
        mm = re.search(rf"^\s*{k}\s*=\s*([0-9]+)\s*$", m.group(1), re.M)
        if not mm:
            raise ic.StopRun(f"{path}: scholarchainHadoop.{k} missing")
        limits[k] = int(mm.group(1))
    if limits["maxInputBytes"] != ic.HADOOP_MAX_INPUT_BYTES or limits["maxEnvelopeBytes"] != ic.HADOOP_MAX_ENVELOPE_BYTES:
        raise ic.StopRun(f"{path}: maxInputBytes/maxEnvelopeBytes differ from the HA10 values 16777216/1048576")
    start = re.search(r"^scholarchain\s*\{", text, re.M)
    run = re.search(r"^scholarchainHadoopRun\s*\{", text, re.M)
    if not start or not run or run.start() < start.start():
        raise ic.StopRun(f"{path}: cannot locate the scholarchain / scholarchainHadoopRun blocks")
    return limits, text[start.start():run.start()].rstrip() + "\n", ic.sha256_bytes(text.encode("utf-8"))


def tsv_rows(path, header):
    with open(path, encoding="utf-8") as f:
        h = f.readline().rstrip("\n").split("\t")
        if h != header:
            raise ic.StopRun(f"{path}: unexpected header {h}")
        return [line.rstrip("\n").split("\t") for line in f if line.strip()]


def check_release(g, ev):
    rel, prov, xmlrec, dtdrec = dds.load_release(ev)
    for rec, pub in ((xmlrec, prov["release"]["publisher_md5"]), (dtdrec, prov["dtd"]["publisher_md5"])):
        h = ic.hash_file(os.path.join(rel, rec["file"]), ("md5", "sha256"))
        g.require(h["md5"] == pub == rec["md5"] and h["sha256"] == rec["sha256"] and h["bytes"] == rec["bytes"],
                  f"release file {rec['file']} MD5/SHA-256/bytes", f"{h}")
    return rel, prov, xmlrec, dtdrec


def check_selection(g, ev, limits, dtdrec, rel):
    d = os.path.join(ev, "dblp")
    rep = json.load(open(os.path.join(d, "selection-report.json"), encoding="utf-8"))
    selprov = json.load(open(os.path.join(d, "selection-provenance.json"), encoding="utf-8"))
    g.require(selprov["inputs"]["dtd"]["sha256"] == dtdrec["sha256"], "selection used the verified DTD")
    dtd_name = rep["dtd"]["file"]
    dtd = open(os.path.join(d, dtd_name), "rb").read()
    g.require(dtd == open(os.path.join(rel, dtdrec["file"]), "rb").read(), "dblp DTD copy byte-identical to the verified DTD")
    g.require(len(dtd) <= limits["maxDtdBytes"], "DTD <= maxDtdBytes", f"{len(dtd)}")
    dds.validate_dtd(dtd, limits["maxDtdBytes"], limits["maxDtdEntities"])
    g.ok(True, "DTD entity rule (single character references; no external entities)")
    rows = tsv_rows(os.path.join(d, "selected-records.tsv"),
                    ["year", "key", "file", "release_decompressed_offset", "bytes", "sha256", "dois"])
    by_file = {}
    for r in rows:
        by_file.setdefault(r[2], []).append((r[1], r[5]))
        g.require(int(r[4]) <= limits["maxRecordBytes"], "record <= maxRecordBytes", f"{r[1]} {r[4]}")
    files = []
    for f in rep["files"]:
        p = os.path.join(d, f["name"])
        data = open(p, "rb").read()
        g.require(len(data) == os.path.getsize(p) == f["bytes"] and ic.sha256_bytes(data) == f["sha256"],
                  f"dblp file {f['name']} bytes/SHA-256")
        prolog_end = data.find(b"<dblp>") + len(b"<dblp>")
        g.require(0 < prolog_end <= limits["maxPrologBytes"], f"{f['name']} prolog <= maxPrologBytes")
        s = dds.Selector(dtd, dict(dds.DEFAULTS, years=(0, 9999)))
        s.feed(data)
        s.finish()
        got = sorted((r["key"], r["sha256"]) for r in s.selected)
        g.require(got == sorted(by_file.get(f["name"], [])) and len(got) == f["records"],
                  f"{f['name']} re-parsed records equal selected-records.tsv", f"{len(got)} records")
        files.append({"path": f"dblp/{f['name']}", "year": f["year"], "bytes": len(data), "sha256": f["sha256"],
                      "records": len(got)})
    c = rep["counts"]
    g.require(c["in_scope_records"] == c["selected_total"] + c["excluded_total"], "in_scope == selected + excluded")
    g.require(len(rows) == c["selected_total"], "selected-records.tsv rows == selected_total")
    excl = tsv_rows(os.path.join(d, "selection-exclusions.tsv"), ["key", "element", "year", "reason", "detail"])
    g.require(len(excl) == c["excluded_total"], "selection-exclusions.tsv rows == excluded_total")
    return rep, files, {"path": f"dblp/{dtd_name}", "bytes": len(dtd), "sha256": ic.sha256_bytes(dtd)}


def requested(ev, span_years):
    rows = tsv_rows(os.path.join(ev, "seeds", "request-dois.tsv"), ["owner_year", "first_key", "doi"])
    return [(int(y), k, doi) for y, k, doi in rows if int(y) in span_years]


def open_ledger(g, ev, source):
    """Read-only ledger checks shared by both sources (the gate never repairs anything)."""
    d = os.path.join(ev, source)
    led = ic.Ledger(d)
    g.require(not led.torn_tail, f"{source} ledger ends with a complete line",
              f"interrupted last line ({len(led.torn_tail)} bytes); rerun the enrichment tool once (it preserves the "
              "bytes in ledger-torn-NNN.bin and records the recovery) or report")
    g.require(any(e.get("event") == "plan" for e in led.entries), f"{source} ledger has a plan")
    on_disk = led.recovery_files()
    unevented = led.unevented_recovery_files()
    g.require(not unevented, f"{source}: every orphans/** and ledger-torn-*.bin file has its recovery event",
              f"{len(unevented)} without an event, e.g. {unevented[:3]} (an earlier recovery was interrupted); rerun "
              "the enrichment tool once (it records the missing events) or report")
    named = set()
    for e in led.requests():
        if e.get("file"):
            named |= {e["file"], e["file"] + ".meta.json"}
    unrecorded = []
    for sub in ic.Ledger.DIRS:
        p = os.path.join(d, sub)
        if os.path.isdir(p):
            unrecorded += [f"{sub}/{n}" for n in sorted(os.listdir(p)) if f"{sub}/{n}" not in named]
    g.require(not unrecorded, f"{source}: every stored body has a ledger request line",
              f"{len(unrecorded)} unrecorded, e.g. {unrecorded[:3]}; rerun the enrichment tool once (it moves them to "
              "orphans/ and records them) or report")
    used = [e for e in led.requests() if e["outcome"] in ("accepted", "notfound")]
    info = {"orphans": [e["file"] for e in led.entries if e.get("event") == "orphan"],
            "orphans_recorded_late": [e["file"] for e in led.entries if e.get("event") == "orphan" and e.get("late")],
            "interrupted": sum(1 for e in led.entries if e.get("event") == "interrupted"),
            "torn_tails_recovered": [e["file"] for e in led.entries if e.get("event") == "torn_tail_recovered"],
            "recovery_files_on_disk": on_disk,
            "used_responses": [(e.get("year"), e.get("started_utc")) for e in used]}
    return led, info


def snapshot_label(source, info, span_years):
    """Snapshot label from the ACTUAL retrieval dates: UTC start day of the first and last accepted /
    not-found response for units OWNED BY THE CHOSEN SPAN (owner year in span_years):
    <source>-api-by-dblp-doi-<first day>[-<last day>]. Responses for years dropped by the fallback
    do not count."""
    days = sorted({t[:10].replace("-", "") for y, t in info["used_responses"] if y in span_years and t})
    if not days:
        raise ic.StopRun(f"{source}: no accepted response in the span, cannot date the snapshot")
    return f"{source}-api-by-dblp-doi-{days[0]}" + ("" if days[0] == days[-1] else f"-{days[-1]}")


def check_openalex(g, ev, req, limits):
    led, info = open_ledger(g, ev, "openalex")
    cover, files, stats = {}, [], {"found": 0, "not_found": 0, "duplicates": 0, "unrequestable": 0}
    for e in led.requests():
        if e["outcome"] != "accepted":
            continue
        g.require(e["file"].startswith("accepted/") and not e["file"].endswith(".truncated"),
                  "openalex accepted file under accepted/", e["file"])
        p = os.path.join(ev, "openalex", e["file"])
        body = open(p, "rb").read()
        g.require(ic.sha256_bytes(body) == e["sha256"] and len(body) == e["bytes"], f"openalex {e['file']} SHA-256/bytes")
        action, reason, extra = eoa.check_page(body, e["dois"], max_envelope=limits["maxEnvelopeBytes"])
        g.require(action == "accepted", f"openalex {e['file']} re-check", reason)
        for doi in e["dois"]:
            g.require(doi not in cover, "openalex DOI covered once", doi)
            cover[doi] = "found" if doi in extra["found"] else "not_found"
        stats["found"] += len(extra["found"])
        stats["not_found"] += len(extra["not_found"])
        stats["duplicates"] += len(extra["duplicates"])
        files.append({"path": f"openalex/{e['file']}", "year": e["year"], "bytes": len(body), "sha256": e["sha256"]})
    for e in led.entries:
        if e.get("event") == "unrequestable":
            g.require(e["doi"] not in cover, "unrequestable DOI not also covered", e["doi"])
            cover[e["doi"]] = "unrequestable"
            stats["unrequestable"] += 1
    missing = [d for (_, _, d) in req if d not in cover]
    g.require(not missing, "openalex: every request DOI of the span accounted for",
              f"{len(missing)} missing, e.g. {missing[:5]} (resume enrich_openalex.py)")
    stats["recovery"] = info
    return files, stats, sorted(e["file"] for e in led.requests() if e["outcome"] != "accepted" and e.get("file"))


def check_crossref(g, ev, req):
    led, info = open_ledger(g, ev, "crossref")
    cover, items = {}, {}
    for e in led.requests():
        if e["outcome"] not in ("accepted", "notfound"):
            continue
        doi = e["dois"][0]
        g.require(doi not in cover, "crossref DOI covered once", doi)
        cover[doi] = e["outcome"]
        if e["outcome"] == "notfound":
            g.require(e["status"] == 404, "crossref notfound is HTTP 404", doi)
            continue
        g.require(e["file"].startswith("accepted/"), "crossref accepted file under accepted/", e["file"])
        p = os.path.join(ev, "crossref", e["file"])
        body = open(p, "rb").read()
        g.require(ic.sha256_bytes(body) == e["sha256"] and len(body) == e["bytes"], f"crossref {e['file']} SHA-256/bytes")
        action, reason, _ = ecr.check_work(body, doi)
        g.require(action == "accepted", f"crossref {e['file']} re-check", reason)
        msg = json.loads(body.decode("utf-8"))["message"]
        items[doi] = ({k: msg[k] for k in CROSSREF_FIELDS if k in msg}, e["file"], e["sha256"])
    missing = [d for (_, _, d) in req if d not in cover]
    g.require(not missing, "crossref: every request DOI of the span accounted for",
              f"{len(missing)} missing, e.g. {missing[:5]} (resume enrich_crossref.py)")
    quarantined = sorted(e["file"] for e in led.requests() if e["outcome"] == "quarantine" and e.get("file"))
    return items, {"accepted": sum(1 for v in cover.values() if v == "accepted"),
                   "not_found": sum(1 for v in cover.values() if v == "notfound"), "recovery": info}, quarantined


ENV_PREFIX = b'{"status":"ok","message-type":"work-list","message":{"items":['
ENV_SUFFIX = b"]}}"


def pack_envelopes(year, dois, items, max_env):
    """Crossref envelopes for one owner year: items in request order, packed greedily <= max_env."""
    out, cur, size = [], [], len(ENV_PREFIX) + len(ENV_SUFFIX)
    for doi in dois:
        if doi not in items:
            continue
        b = json.dumps(items[doi][0], ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        if len(ENV_PREFIX) + len(b) + len(ENV_SUFFIX) > max_env:
            raise ic.StopRun(f"crossref item {doi} alone exceeds maxEnvelopeBytes; never split, never truncated")
        add = len(b) + (1 if cur else 0)
        if cur and size + add > max_env:
            out.append(cur)
            cur, size, add = [], len(ENV_PREFIX) + len(ENV_SUFFIX), len(b)
        cur.append((doi, b))
        size += add
    if cur:
        out.append(cur)
    envs = []
    for i, part in enumerate(out, 1):
        data = ENV_PREFIX + b",".join(b for _, b in part) + ENV_SUFFIX
        json.loads(data.decode("utf-8"))
        assert len(data) <= max_env
        envs.append({"name": f"crossref-works-{year}-e{i:03d}.json", "year": year, "data": data,
                     "dois": [d for d, _ in part]})
    return envs


def span_total(span_years, xml, dtd, oa, envs, orcid_bytes):
    sel = [f for f in xml if f["year"] in span_years] + [f for f in oa if f["year"] in span_years]
    return sum(f["bytes"] for f in sel) + dtd["bytes"] + sum(len(e["data"]) for e in envs if e["year"] in span_years) \
        + orcid_bytes


def hocon_list(xs):
    return "[" + ", ".join(json.dumps(x) for x in xs) + "]"


def run_conf(template_blocks, template_path, template_sha, span, outdir, xml, dtd, oa, envs, encoding, labels):
    head = (f"# hadoop-run-config-v1 generated by datasets/scripts/validate_integration_evidence.py "
            f"({ic.TOOLING_VERSION}).\n"
            f"# Sample: {span['sample_name']} (span {span['decision']}). {ic.SCALE_STATEMENT}\n"
            f"# Every input path is RELATIVE to --input-root = the evidence directory. The scholarchain and\n"
            f"# scholarchainHadoop blocks are copied unchanged from {os.path.relpath(template_path, ic.REPO_DIR)}\n"
            f"# (SHA-256 {template_sha}).\n"
            f"# Source snapshot labels are based on the ACTUAL retrieval days (UTC start time of the first and\n"
            f"# last accepted / not-found response for units owned by this span), not on the evidence directory date.\n")
    run = ("scholarchainHadoopRun {\n  runConfigVersion = 1\n  dblp {\n    route = xml\n"
           f"    snapshot = \"dblp-xml-2026-11-01\"\n    snapshotYear = 2026\n    charset = {json.dumps(encoding)}\n"
           f"    files = {hocon_list([f['path'] for f in xml])}\n"
           f"    entityTable {{ file = {json.dumps(dtd['path'])}, sha256 = {json.dumps(dtd['sha256'])} }}\n  }}\n"
           "  sources {\n"
           f"    openalex {{ snapshot = {json.dumps(labels['openalex'])}, files = {hocon_list([f['path'] for f in oa])} }}\n"
           f"    crossref {{ snapshot = {json.dumps(labels['crossref'])}, files = "
           f"{hocon_list([f'{outdir}/crossref/' + e['name'] for e in envs])} }}\n"
           f"    orcid {{ snapshot = \"orcid-api-minimised\", files = [\"{outdir}/orcid/orcid-minimised.json\"] }}\n"
           "  }\n}\n")
    return (head + "\n" + template_blocks + "\n" + run).encode("utf-8")


def gate(evidence_dir, template=DEFAULT_TEMPLATE, execute=False, orcid_path=None, out=sys.stdout,
         test_limits_override=None):
    """test_limits_override: offline tests only (not reachable from the command line)."""
    g = Gate()
    ev = os.path.abspath(evidence_dir)
    ic.evidence_date(ev)  # name check: integration-kdd-2021-2023-YYYYMMDD[-N]
    limits, blocks, tsha = read_template(template)
    if test_limits_override:
        limits.update(test_limits_override)
    g.ok(True, "template limits", json.dumps(limits, sort_keys=True))
    rel, prov, xmlrec, dtdrec = check_release(g, ev)
    rep, xml_all, dtd = check_selection(g, ev, limits, dtdrec, rel)
    sel_span = rep["span_decision"]
    g.require(sel_span["decision"] != "stop", "selection span decision is not STOP")
    req = requested(ev, set(sel_span["span_years"]))
    oa_all, oa_stats, oa_q = check_openalex(g, ev, req, limits)
    items, cr_stats, cr_q = check_crossref(g, ev, req)
    orcid_path = orcid_path or os.path.join(ic.DATASETS_DIR, ic.ORCID_SIDECAR_REL)
    orcid = open(orcid_path, "rb").read()
    g.require(ic.sha256_bytes(orcid) == ic.ORCID_SIDECAR_SHA256 and len(orcid) == ic.ORCID_SIDECAR_BYTES,
              "ORCID sidecar unchanged (SHA-256, bytes)")
    envs = []
    for y in sel_span["span_years"]:
        envs.extend(pack_envelopes(y, [d for (oy, _, d) in req if oy == y], items, limits["maxEnvelopeBytes"]))
    for f in oa_all:
        g.require(f["bytes"] <= limits["maxEnvelopeBytes"], "openalex file <= maxEnvelopeBytes", f["path"])
    g.require(len(orcid) <= limits["maxEnvelopeBytes"], "orcid file <= maxEnvelopeBytes")
    candidates = [sel_span["span_years"]] + ([[2022, 2023]] if sel_span["span_years"] == [2021, 2022, 2023] else [])
    tried, chosen = [], None
    for years in candidates:
        t = span_total(years, xml_all, dtd, oa_all, envs, len(orcid))
        tried.append({"span_years": years, "actual_total_bytes": t, "fits": t <= limits["maxInputBytes"]})
        if t <= limits["maxInputBytes"]:
            chosen = years
            break
    decision = {"tried": tried, "max_input_bytes": limits["maxInputBytes"]}
    if chosen is None:
        decision["decision"] = "stop"
        g.ok(False, "aggregate input size", "no complete span fits 16 MiB; STOP (human decides)")
        return {"exit": 3, "checks": g.checks, "span_decision": decision}
    decision["decision"] = f"{chosen[0]}-{chosen[-1]}"
    decision["sample_name"] = ic.SAMPLE_NAME if chosen[0] == 2021 else ic.FALLBACK_SAMPLE_NAME
    decision["fallback_applied"] = chosen != sel_span["span_years"]
    xml = [f for f in xml_all if f["year"] in chosen]
    oa = sorted([f for f in oa_all if f["year"] in chosen], key=lambda f: f["path"])
    envs = [e for e in envs if e["year"] in chosen]
    outdir = f"hadoop-input-{decision['decision']}"
    for f in xml + oa:
        g.require("quarantine/" not in f["path"] and "orphans/" not in f["path"], "no quarantined/orphaned file selected",
                  f["path"])
    # hadoop RunConfig refuses an empty file list, and a source block with no data would silently
    # drop that source: an empty role is a gate FAIL, never `files = []` with PASS
    for role, n in (("dblp-xml", len(xml)), ("openalex-envelope", len(oa)), ("crossref-envelope", len(envs))):
        g.require(n > 0, f"role {role} has at least one file", f"{n} files in span {decision['decision']}")
    files = ([("dblp-xml", f["path"], f["bytes"], f["sha256"], f["year"]) for f in xml] +
             [("entity-table", dtd["path"], dtd["bytes"], dtd["sha256"], "")] +
             [("openalex-envelope", f["path"], f["bytes"], f["sha256"], f["year"]) for f in oa] +
             [("crossref-envelope", f"{outdir}/crossref/{e['name']}", len(e["data"]), ic.sha256_bytes(e["data"]), e["year"])
              for e in envs] +
             [("orcid-envelope", f"{outdir}/orcid/orcid-minimised.json", len(orcid), ic.ORCID_SIDECAR_SHA256, "")])
    total = sum(f[2] for f in files)
    g.require(total <= limits["maxInputBytes"], "aggregate input <= maxInputBytes", f"{total}")
    works = {str(y): sum(f["records"] for f in xml if f["year"] == y) for y in chosen}
    report = {"schema": "integration-gate-report-v1", "sample": decision["sample_name"],
              "scale_statement": ic.SCALE_STATEMENT, "created_utc": ic.utc_now(), "evidence_dir": ev,
              "limits": limits, "span_decision": decision, "works_by_year": works,
              "openalex": oa_stats, "crossref": cr_stats,
              "snapshot_labels": {"openalex": snapshot_label("openalex", oa_stats["recovery"], chosen),
                                  "crossref": snapshot_label("crossref", cr_stats["recovery"], chosen),
                                  "basis": "UTC start day of the first and last accepted/not-found response for units "
                                           "owned by the chosen span (dropped fallback years excluded)"},
              "quarantined_never_selected": {"openalex": oa_q, "crossref": cr_q},
              "files": [{"role": r, "path": p, "bytes": b, "sha256": s, "year": y} for r, p, b, s, y in files],
              "total_bytes": total, "checks": g.checks,
              "hadoop_command_not_run": f"RunIngestion --config {ev}/{outdir}/run.conf --input-root {ev} --out OUT --repo REPO"}
    print(f"GATE PASS: span {decision['decision']} ({decision['sample_name']}), {len(files)} files, {total} of "
          f"{limits['maxInputBytes']} bytes; works {works}; openalex {oa_stats}; crossref {cr_stats}", file=out)
    if not execute:
        print(f"DRY-RUN: would write {os.path.join(ev, outdir)}/ (run.conf, input-files.tsv, crossref/, orcid/, "
              "gate-report.json); nothing written.", file=out)
        report["exit"] = 0
        return report
    dest = os.path.join(ev, outdir)
    if os.path.lexists(dest):
        raise ic.StopRun(f"{dest} already exists (never overwritten)")
    stage = os.path.join(ev, f".gate-staging-{os.getpid()}")
    os.makedirs(stage)
    for e in envs:
        ic.write_new(os.path.join(stage, "crossref", e["name"]), e["data"])
    ic.write_new(os.path.join(stage, "orcid", "orcid-minimised.json"), orcid)
    lines = ["envelope\tdoi\traw_file\traw_sha256"]
    for e in envs:
        for d in e["dois"]:
            lines.append(f"{e['name']}\t{d}\tcrossref/{items[d][1]}\t{items[d][2]}")
    ic.write_new(os.path.join(stage, "crossref-envelope-items.tsv"), ("\n".join(lines) + "\n").encode("utf-8"))
    ic.write_new(os.path.join(stage, "input-files.tsv"),
                 ("role\tpath\tbytes\tsha256\tyear\n" + "".join(f"{r}\t{p}\t{b}\t{s}\t{y}\n" for r, p, b, s, y in files)
                  ).encode("utf-8"))
    conf = run_conf(blocks, template, tsha, decision, outdir, xml, dtd, oa, envs,
                    rep["release"]["declared_encoding"] or "UTF-8", report["snapshot_labels"])
    ic.write_new(os.path.join(stage, "run.conf"), conf)
    report["run_conf_sha256"] = ic.sha256_bytes(conf)
    ic.write_new_json(os.path.join(stage, "gate-report.json"), report)
    os.rename(stage, dest)
    actual = 0
    for r, p, b, s, y in files:
        fp = os.path.join(ev, p)
        g.require(os.path.getsize(fp) == b and ic.sha256_file(fp) == s, "written/listed file re-stat", p)
        actual += os.path.getsize(fp)
    g.require(actual == total and actual <= limits["maxInputBytes"], "on-disk total re-check", f"{actual}")
    print(f"WROTE {dest} (run.conf sha256 {report['run_conf_sha256']})", file=out)
    report["exit"] = 0
    return report


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--evidence-dir", required=True)
    ap.add_argument("--template-run-conf", default=DEFAULT_TEMPLATE)
    ap.add_argument("--execute", action="store_true", help="write hadoop-input-<span>/ after every check passed")
    a = ap.parse_args(argv)
    print(ic.SCALE_STATEMENT)
    try:
        if a.execute:
            ic.require_outside_repo(a.evidence_dir)
        r = gate(a.evidence_dir, a.template_run_conf, a.execute)
    except ic.StopRun as e:
        print(f"GATE FAIL: {e}", file=sys.stderr)
        return 1
    if r["exit"] == 3:
        print("GATE STOP: " + json.dumps(r["span_decision"]), file=sys.stderr)
    return r["exit"]


if __name__ == "__main__":
    sys.exit(main())
