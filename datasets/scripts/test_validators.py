#!/usr/bin/env python3
"""Positive and negative self-tests for validate_manifest.py and validate_samples.py.

Owner: dataset-engineer. Standard library only. Local only (no network).

Fixtures are generated into --work-dir, which MUST be outside the repository. They are
SYNTHETIC test fixtures derived from the real manifest and samples; never evidence of
acquisition and never committed. Nothing in them invents a snapshot date, checksum or
observed size for a real input: the "pass" base fixture only re-labels ORCID as deferred so
that the three really acquired subsets can be shown to pass strict mode on their own.

Usage: test_validators.py --work-dir DIR --evidence-root main=DIR --evidence-root orcid=DIR
       --evidence-root integration=DIR
(the same repeatable NAME=DIR / bare DIR forms as validate_manifest.py). The ORCID negative
cases copy the raw evidence into --work-dir and alter only the copies; the evidence itself is
only read. The integration (external_evidence) negative cases X7/X8/X15/X16 build a mirror of
the integration evidence root in --work-dir: the evidence directory is COPIED (real files, no
symbolic links, about 1.1 GB per mirror), only the copy is altered, and the evidence itself is
never written. Only the read-only backup directory is reached through one directory symlink in
the mirror (the validator refuses links inside the live evidence directory only). The mirrors
are removed after the run.
Exit status: 0 = every case behaved as expected, 1 = otherwise.
"""
import argparse
import copy
import json
import os
import shutil
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
DS = os.path.dirname(HERE)
REPO = os.path.dirname(DS)
VM = os.path.join(HERE, "validate_manifest.py")
VS = os.path.join(HERE, "validate_samples.py")
VR = os.path.join(HERE, "validate_review.py")


def sha_file(p):
    return __import__("hashlib").sha256(open(p, "rb").read()).hexdigest()


def inp(d, ds, iid):
    return next(i for i in d["datasets"][ds]["inputs"] if i["id"] == iid)


def pass_base(real):
    """Real manifest with ORCID re-labelled deferred (SYNTHETIC fixture)."""
    p = copy.deepcopy(real)
    p["_fixture"] = "SYNTHETIC validator self-test fixture; ORCID re-labelled deferred to isolate the acquired subsets"
    o = p["datasets"]["orcid"]
    p["datasets"]["orcid"] = {"name": o["name"], "status": "deferred", "reason": "fixture only",
                              "official_source": o["official_source"], "license": o["license"],
                              "owner_agent": "dataset-engineer"}
    p["human_rulings"]["selected"] = ["dblp", "openalex", "crossref"]
    p["human_rulings"]["deferred"] = p["human_rulings"]["deferred"] + ["orcid"]
    # The derived review queue also draws on the ORCID input; in this fixture only, its ORCID
    # source reference is dropped so that the entry links to acquired inputs alone.
    for e in p.get("derived_datasets", {}).values():
        if isinstance(e, dict) and "source_samples" in e:
            e["source_samples"] = [s for s in e["source_samples"] if s.get("dataset") != "orcid"]
            e["license"]["inherits_from"] = [x for x in e["license"]["inherits_from"] if not x.startswith("orcid/")]
    return p


def run(args):
    r = subprocess.run([sys.executable, "-I"] + args, capture_output=True, text=True)
    return r.returncode, r.stdout + r.stderr


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--work-dir", required=True)
    ap.add_argument("--evidence-root", action="append", required=True)
    a = ap.parse_args()
    work = os.path.abspath(a.work_dir)
    if (work + os.sep).startswith(REPO + os.sep):
        sys.exit("--work-dir must be outside the repository")
    if os.path.isdir(work):
        shutil.rmtree(work)
    os.makedirs(work)
    E = [x for v in a.evidence_root for x in ("--evidence-root", v)]
    roots = {}
    for v in a.evidence_root:
        if "=" in v and v.split("=", 1)[0].replace("-", "").isalnum():
            roots[v.split("=", 1)[0]] = v.split("=", 1)[1]
        else:
            roots["*"] = v
    E_main_only = [x for k, v in roots.items() if k != "orcid" for x in ("--evidence-root", (k + "=" + v) if k != "*" else v)]
    orcid_root = roots.get("orcid") or roots.get("*")
    # Copies of the ORCID raw evidence for negative cases (the original is only read).
    def orcid_copy(name, mutate=None):
        d = os.path.join(work, "orcid-roots", name)
        shutil.copytree(os.path.join(orcid_root, "orcid-raw"), os.path.join(d, "orcid-raw"))
        if mutate:
            mutate(os.path.join(d, "orcid-raw"))
        return E_main_only + ["--evidence-root", "orcid=" + d]

    def tamper(raw_dir):
        p = os.path.join(raw_dir, "0000-0001-7301-4399.employments.json")
        with open(p, "ab") as f:
            f.write(b" ")

    def drop_one(raw_dir):
        os.remove(os.path.join(raw_dir, "0000-0001-5262-9677.works.json"))
    real_path = os.path.join(DS, "dataset-manifest.yaml")
    real = json.load(open(real_path, encoding="utf-8"))
    base = pass_base(real)

    def write(name, doc):
        path = os.path.join(work, name)
        with open(path, "w", encoding="utf-8") as f:
            json.dump(doc, f, indent=1, ensure_ascii=False)
        return path

    def var(name, fn, src=None):
        d = copy.deepcopy(base if src is None else src)
        fn(d)
        return write(name, d)

    base_path = write("p-base.json", base)
    D = "dblp-sparql-kdd2023"

    def resolved_bucket(d):
        d["deployment"]["raw_bucket"].update(state="resolved", value="scholarchain-raw-fixture")

    def bucket_resolved_and_pass(d):
        resolved_bucket(d)

    cases = [
        # name, validator args, expected rc, required output substring
        ("P1 real manifest, structural, evidence checked", ["--mode", "structural", "--manifest", real_path] + E, 0, "RESULT: PASS"),
        ("P1b real manifest, strict, all four subsets acquired", ["--mode", "strict", "--manifest", real_path] + E, 0, "RESULT: PASS"),
        ("N1 real manifest, deployment: only the unresolved bucket", ["--mode", "deployment", "--manifest", real_path] + E, 1, "mode=deployment errors=1"),
        # Review O3: ORCID acquired input with raw evidence and a derived sample
        ("O1 tampered raw ORCID file (copy)", ["--mode", "strict", "--manifest", real_path] + orcid_copy("tampered", tamper), 1, "raw evidence orcid:orcid-raw/0000-0001-7301-4399.employments.json SHA-256 mismatch"),
        ("O2 committed sample does not match re-minimisation", ["--mode", "strict", "--manifest", var("o2.json", lambda d: inp(d, "orcid", "orcid-api-candidates")["derived_sample"].update(
            path="samples/orcid/orcid-candidates.json", sha256=__import__("hashlib").sha256(open(os.path.join(DS, "samples/orcid/orcid-candidates.json"), "rb").read()).hexdigest(),
            bytes=os.path.getsize(os.path.join(DS, "samples/orcid/orcid-candidates.json"))), src=real)] + E, 1, "re-minimising the raw evidence does not reproduce"),
        ("O3 record-count mismatch", ["--mode", "strict", "--manifest", var("o3.json", lambda d: inp(d, "orcid", "orcid-api-candidates")["observed"].update(record_count=9), src=real)] + E, 1, "observed.record_count 9 != 10 records"),
        ("O4 missing raw ORCID file (copy)", ["--mode", "strict", "--manifest", real_path] + orcid_copy("missing", drop_one), 1, "raw evidence file missing: orcid:orcid-raw/0000-0001-5262-9677.works.json"),
        ("O5 missing terms record", ["--mode", "strict", "--manifest", var("o5.json", lambda d: inp(d, "orcid", "orcid-api-candidates").pop("terms_record"), src=real)] + E, 1, "terms_record missing or incomplete"),
        ("O6 selection iDs not following the rule", ["--mode", "strict", "--manifest", var("o6.json", lambda d: inp(d, "orcid", "orcid-api-candidates")["retrieval"]["selection_parameters"]["ids"].__setitem__(0, "0000-0002-1825-0097"), src=real)] + E, 1, "selection ids do not follow the documented rule"),
        ("O7 manifest hash differs from the retrieval log", ["--mode", "strict", "--manifest", var("o7.json", lambda d: inp(d, "orcid", "orcid-api-candidates")["raw_evidence"]["files"][0].update(sha256="0" * 64), src=real)] + E, 1, "does not match its retrieval-log line"),
        ("O8 strict without the orcid evidence root", ["--mode", "strict", "--manifest", real_path] + E_main_only, 1, "no directory given for evidence root 'orcid'"),
        ("O9 more than 10 iDs", ["--mode", "strict", "--manifest", var("o9.json", lambda d: inp(d, "orcid", "orcid-api-candidates")["retrieval"]["selection_parameters"]["ids"].extend(["0000-0001-7777-7777"]), src=real)] + E, 1, "at most 10 distinct iDs allowed"),
        ("P2 pass base (ORCID deferred), strict", ["--mode", "strict", "--manifest", base_path] + E, 0, "RESULT: PASS"),
        # Class 1: acquired input missing a required element -> strict FAIL
        ("N2 acquired input without retrieval time", ["--mode", "strict", "--manifest", var("n2.json", lambda d: inp(d, "dblp", D)["retrieval"].pop("retrieved_utc"))] + E, 1, "retrieval.retrieved_utc missing"),
        ("N3 acquired input without file checksum", ["--mode", "strict", "--manifest", var("n3.json", lambda d: inp(d, "dblp", D)["files"][0].pop("sha256"))] + E, 1, "needs a relative path and a SHA-256"),
        ("N4 acquired input with a wrong checksum", ["--mode", "strict", "--manifest", var("n4.json", lambda d: inp(d, "openalex", "openalex-api-by-dblp-doi")["files"][0].update(sha256="0" * 64))] + E, 1, "SHA-256 mismatch"),
        ("N5 acquired input without observed size", ["--mode", "strict", "--manifest", var("n5.json", lambda d: inp(d, "crossref", "crossref-api-by-dblp-doi")["observed"].pop("bytes"))] + E, 1, "observed.bytes missing"),
        ("N6 acquired input without record count", ["--mode", "strict", "--manifest", var("n6.json", lambda d: inp(d, "crossref", "crossref-api-by-dblp-doi")["observed"].pop("record_count"))] + E, 1, "observed.record_count missing"),
        ("N7 acquired input without selection parameters", ["--mode", "strict", "--manifest", var("n7.json", lambda d: inp(d, "dblp", D)["retrieval"].pop("selection_parameters"))] + E, 1, "retrieval.selection_parameters missing"),
        ("N8 acquired input without licence evidence", ["--mode", "strict", "--manifest", var("n8.json", lambda d: inp(d, "openalex", "openalex-api-by-dblp-doi").update(license_evidence=[]))] + E, 1, "license_evidence missing"),
        ("N9 acquired input without samples", ["--mode", "strict", "--manifest", var("n9.json", lambda d: inp(d, "dblp", D).pop("samples"))] + E, 1, "samples missing"),
        ("N10 acquired input whose URL differs from PROVENANCE.tsv", ["--mode", "strict", "--manifest", var("n10.json", lambda d: inp(d, "crossref", "crossref-api-by-dblp-doi")["files"][0].update(request_url="https://api.crossref.org/works?rows=1"))] + E, 1, "does not match its PROVENANCE.tsv line"),
        # Class 2: not_acquired routes presented with observed or verified fields -> FAIL
        ("N11 not_acquired bulk route with observed size", ["--mode", "structural", "--manifest", var("n11.json", lambda d: inp(d, "dblp", "dblp-release-2026-11-01").update(observed={"bytes": 1}))], 1, "carries observed/verified fields ['bytes', 'observed']"),
        ("N12 not_acquired bulk route with a sha256", ["--mode", "structural", "--manifest", var("n12.json", lambda d: inp(d, "openalex", "openalex-snapshot-2026-10-14").update(sha256="0" * 64))], 1, "carries observed/verified fields ['sha256']"),
        ("N13 not_acquired bulk route marked verified", ["--mode", "strict", "--manifest", var("n13.json", lambda d: inp(d, "crossref", "crossref-public-data-file-2026-03").update(verification="VERIFIED"))] + E, 1, "carries observed/verified fields ['verification']"),
        ("N14 observed field hidden inside publisher_reported", ["--mode", "structural", "--manifest", var("n14.json", lambda d: inp(d, "dblp", "dblp-release-2026-11-01")["publisher_reported"].update(observed_bytes=1))], 1, "publisher_reported must hold publisher figures only"),
        ("N15 not_acquired route without a reason", ["--mode", "structural", "--manifest", var("n15.json", lambda d: inp(d, "dblp", "dblp-native-xml-sample").pop("reason"))], 1, "not_acquired input needs a reason"),
        # Review N4: publisher figures outside publisher_reported are refused
        ("N25 not_acquired route with md5 outside publisher_reported", ["--mode", "structural", "--manifest", var("n25.json", lambda d: inp(d, "dblp", "dblp-release-2026-11-01").update(md5="18ad5db59592406ec74289975c4b44cb"))], 1, "carries observed/verified fields ['md5']"),
        ("N26 not_acquired route with size outside publisher_reported", ["--mode", "structural", "--manifest", var("n26.json", lambda d: inp(d, "orcid", "orcid-public-data-file-2026").update(size="57 GB"), src=real)], 1, "carries observed/verified fields ['size']"),
        ("N27 not_acquired route with checksum/size_bytes", ["--mode", "structural", "--manifest", var("n27.json", lambda d: inp(d, "crossref", "crossref-public-data-file-2026-03").update(checksum="x", size_bytes=1))], 1, "carries observed/verified fields ['checksum', 'size_bytes']"),
        # Review N3: record count and input-level time/endpoint cross-checks
        ("N28 record_count differs from the retrieved file", ["--mode", "strict", "--manifest", var("n28.json", lambda d: inp(d, "dblp", D)["observed"].update(record_count=16))] + E, 1, "observed.record_count 16 != 15 records"),
        ("N29 input retrieved_utc is not the earliest file time", ["--mode", "strict", "--manifest", var("n29.json", lambda d: inp(d, "dblp", D)["retrieval"].update(retrieved_utc="2026-11-07T23:43:37Z"))] + E, 1, "!= earliest file time 2026-11-07T23:43:35Z"),
        ("N30 file request_url outside retrieval.endpoint", ["--mode", "strict", "--manifest", var("n30.json", lambda d: inp(d, "openalex", "openalex-api-by-dblp-doi")["retrieval"].update(endpoint="https://api.openalex.org/authors"))] + E, 1, "does not start with retrieval.endpoint"),
        # Prose is not scanned: XML notation and 'unknown' in documented limitations PASS
        ("P3 XML notation and 'unknown' in limitations pass strict", ["--mode", "strict", "--manifest", var("p3.json", lambda d: d["datasets"]["dblp"]["limitations"].extend(["Records look like <inproceedings key=\"conf/kdd/X23\"> with <ee> links.", "Coverage of some venues is unknown; TBD by measurement."]))] + E, 0, "RESULT: PASS"),
        # Class 3: deployment configuration
        ("P4 unresolved bucket passes strict", ["--mode", "strict", "--manifest", base_path] + E, 0, "RESULT: PASS"),
        ("N16 unresolved bucket fails deployment", ["--mode", "deployment", "--manifest", base_path] + E, 1, "deployment.raw_bucket is not resolved"),
        ("P5 resolved bucket passes deployment", ["--mode", "deployment", "--manifest", var("p5.json", bucket_resolved_and_pass)] + E, 0, "RESULT: PASS"),
        ("N17 missing configuration reference fails structural", ["--mode", "structural", "--manifest", var("n17.json", lambda d: d["deployment"]["raw_bucket"].pop("config_key"))], 1, "deployment.raw_bucket.config_key missing"),
        # Evidence (ruling E and F10)
        ("N18 strict without --evidence-root", ["--mode", "strict", "--manifest", base_path], 1, "strict mode requires --evidence-root"),
        ("N19 evidence sha256 tampered", ["--mode", "strict", "--manifest", var("n19.json", lambda d: d["terms_evidence"]["items"][0].update(sha256="f" * 64))] + E, 1, "sha256 mismatch"),
        ("N20 evidence quote tampered", ["--mode", "strict", "--manifest", var("n20.json", lambda d: d["terms_evidence"]["items"][0].update(quote="this sentence is not on the page"))] + E, 1, "quote not found verbatim"),
        ("N21 session path in the manifest", ["--mode", "structural", "--manifest", var("n21.json", lambda d: d["terms_evidence"]["items"][0].update(file="/tmp/x/terms/dblp-readme.body"))], 1, "session-specific path"),
        # Identifier roles (F9) and scheme tokens (R5)
        ("N22 CROSSREF source namespace doi:", ["--mode", "structural", "--manifest", var("n22.json", lambda d: d["identifier_namespaces"]["source_record_namespaces"].update(CROSSREF="doi:<DOI>"))], 1, "source-record namespace for CROSSREF must start with 'crossref:'"),
        ("N23 non-core scheme token", ["--mode", "structural", "--manifest", var("n23.json", lambda d: d["identifier_namespaces"]["enrichment_identifier_schemes"].update({"openalex-author": "x"}))], 1, "must equal the core IdentifierScheme tokens"),
        ("N24 dataset source_record_id doi:", ["--mode", "structural", "--manifest", var("n24.json", lambda d: d["datasets"]["crossref"].update(source_record_id="doi:<DOI>"))], 1, "crossref.source_record_id must use the crossref: namespace"),
    ]

    # Integration inputs (external_evidence, manifest 0.10.0). The evidence itself is only read.
    integ_root = roots.get("integration") or roots.get("*")
    E_no_integ = [x for k, v in roots.items() if k != "integration" for x in ("--evidence-root", (k + "=" + v) if k != "*" else v)]
    IX, IO, IC = ("dblp", "dblp-xml-integration-kdd-2021-2023"), ("openalex", "openalex-api-integration-kdd-2021-2023"), \
        ("crossref", "crossref-api-integration-kdd-2021-2023")
    EVD = inp(real, *IX)["external_evidence"]["dir"]
    BKD = inp(real, *IX)["external_evidence"]["backup_dir"]

    def integ_mirror(name, mutate):
        """Mirror of the integration evidence root in --work-dir: the evidence directory is a
        full COPY (real files; symlinks=True so that a link in the source would be copied as a
        link and refused, never followed); the read-only backup directory is one directory
        symlink. mutate(evidence_dir_copy) then alters the copy only."""
        d = os.path.join(work, "integ-roots", name)
        os.makedirs(d)
        shutil.copytree(os.path.join(integ_root, EVD), os.path.join(d, EVD), symlinks=True)
        os.symlink(os.path.join(integ_root, BKD), os.path.join(d, BKD))
        mutate(os.path.join(d, EVD))
        return E_no_integ + ["--evidence-root", "integration=" + d]

    def replace_seed_file(evd):
        p = os.path.join(evd, "seeds", "seed-dois.tsv")
        if os.path.islink(p):
            raise SystemExit("mirror copy unexpectedly holds a symlink")
        with open(p, "ab") as fh:
            fh.write(b"x")

    def link_seed_file(evd):
        """Replace the copied seed file by a symlink to an identical copy outside the evidence
        directory: the hashes would match if the link were followed, so only the refusal fails."""
        p = os.path.join(evd, "seeds", "seed-dois.tsv")
        outside = os.path.join(os.path.dirname(evd), "outside-seed-dois.tsv")
        shutil.move(p, outside)
        os.symlink(outside, p)

    def link_seed_dir(evd):
        """Replace the copied seeds/ directory by a symlink to an identical directory outside."""
        p = os.path.join(evd, "seeds")
        outside = os.path.join(os.path.dirname(evd), "outside-seeds")
        shutil.move(p, outside)
        os.symlink(outside, p)

    def add_stray(evd):
        open(os.path.join(evd, "dblp", "stray.xml"), "wb").write(b"<x/>")

    def unsupported_state(d):
        i = inp(d, *IX)
        i["acquisition_state"] = "not_acquired"
        i["reason"] = "fixture"

    cases += [
        ("X0 integration inputs acquired and verified (real manifest, strict)", ["--mode", "strict", "--manifest", real_path] + E, 0, "input dblp/dblp-xml-integration-kdd-2021-2023: acquired"),
        ("X1 strict without the integration evidence root", ["--mode", "strict", "--manifest", real_path] + E_no_integ, 1, "no directory given for evidence root 'integration'"),
        ("X2 backup SHA256SUMS digest differs", ["--mode", "strict", "--manifest", var("x2.json", lambda d: inp(d, *IO)["external_evidence"].update(sha256sums_sha256="0" * 64), src=real)] + E, 1, "backup SHA256SUMS digest differs"),
        ("X3 release download SHA-256 differs from the inventory", ["--mode", "strict", "--manifest", var("x3.json", lambda d: inp(d, *IX)["downloads"][3].update(sha256="0" * 64), src=real)] + E, 1, "release/dblp-2026-11-01.xml.gz: SHA-256 differs from the inventory"),
        ("X4 DBLP record_count differs from the selection report", ["--mode", "strict", "--manifest", var("x4.json", lambda d: inp(d, *IX)["observed"].update(record_count=1581), src=real)] + E, 1, "observed.record_count 1581 != 1580"),
        ("X5 Crossref 404 outcome not allowed", ["--mode", "strict", "--manifest", var("x5.json", lambda d: inp(d, *IC)["ledger"].update(allowed_outcomes=[["accepted", 200]]), src=real)] + E, 1, "outside allowed_outcomes"),
        ("X6 OpenAlex observed bytes differ from the ledger", ["--mode", "strict", "--manifest", var("x6.json", lambda d: inp(d, *IO)["observed"].update(bytes=1), src=real)] + E, 1, "observed.bytes 1 != sum of ledger body bytes"),
        ("X7 evidence file altered (mirror copy)", ["--mode", "strict", "--manifest", real_path] + integ_mirror("altered", replace_seed_file), 1, "evidence directory differs from the inventory: SHA-256 mismatch seeds/seed-dois.tsv"),
        ("X8 extra file in the evidence directory (mirror copy)", ["--mode", "strict", "--manifest", real_path] + integ_mirror("stray", add_stray), 1, "evidence directory holds files outside the inventory: ['dblp/stray.xml']"),
        ("X9 external_evidence on a not_acquired input", ["--mode", "structural", "--manifest", var("x9.json", unsupported_state, src=real)], 1, "external_evidence is only valid on an acquired input"),
        ("X10 external_evidence root undeclared", ["--mode", "structural", "--manifest", var("x10.json", lambda d: inp(d, *IC)["external_evidence"].update(root="elsewhere"), src=real)], 1, "external_evidence root is not declared"),
        ("X11 samples_note missing", ["--mode", "strict", "--manifest", var("x11.json", lambda d: inp(d, *IO).pop("samples_note"), src=real)] + E, 1, "samples_note missing"),
        ("X12 Crossref last_request_utc differs from the ledger", ["--mode", "strict", "--manifest", var("x12.json", lambda d: inp(d, *IC)["retrieval"].update(last_request_utc="2026-11-15T18:40:06Z"), src=real)] + E, 1, "first/last request time"),
        ("X13 Crossref not_found differs from the ledger", ["--mode", "strict", "--manifest", var("x13.json", lambda d: inp(d, *IC)["observed"].update(not_found=5), src=real)] + E, 1, "observed.not_found 5 != 6 ledger 'notfound' requests"),
        ("X14 DBLP download provenance line differs (time)", ["--mode", "strict", "--manifest", var("x14.json", lambda d: inp(d, *IX)["downloads"][2].update(retrieved_utc="2026-11-15T17:58:39Z"), src=real)] + E, 1, "download release/dblp-2023-06-28.dtd does not match its provenance line"),
        # Interim code review: symlinks in the live evidence directory are refused (not followed).
        ("X15 symlinked evidence file refused (identical content)", ["--mode", "strict", "--manifest", real_path] + integ_mirror("linkfile", link_seed_file), 1, "evidence directory contains symbolic links (refused; real files only): ['seeds/seed-dois.tsv']"),
        ("X16 symlinked evidence directory refused (identical content)", ["--mode", "strict", "--manifest", real_path] + integ_mirror("linkdir", link_seed_dir), 1, "evidence directory contains symbolic links (refused; real files only): ['seeds']"),
        # Interim code review item 3: further fields machine-checked against the evidence.
        ("X17 DBLP additional_counts differ from the selection report", ["--mode", "strict", "--manifest", var("x17.json", lambda d: inp(d, *IX)["observed"]["additional_counts"].update(excluded_total=7994), src=real)] + E, 1, "observed.additional_counts.excluded_total 7994 != 7995"),
        ("X18 DBLP additional_counts key without a source", ["--mode", "strict", "--manifest", var("x18.json", lambda d: inp(d, *IX)["observed"]["additional_counts"].update(invented_count=1), src=real)] + E, 1, "observed.additional_counts.invented_count has no machine-checkable source"),
        ("X19 OpenAlex doi_not_found_list differs from the ledger", ["--mode", "strict", "--manifest", var("x19.json", lambda d: inp(d, *IO)["observed"]["doi_not_found_list"].pop(), src=real)] + E, 1, "observed.doi_not_found_list differs from the ledger"),
        ("X20 Crossref doi_not_found_list differs from the ledger", ["--mode", "strict", "--manifest", var("x20.json", lambda d: inp(d, *IC)["observed"]["doi_not_found_list"].__setitem__(2, "10.1145/3580305.3599999"), src=real)] + E, 1, "observed.doi_not_found_list differs from the ledger"),
        ("X21 DBLP completed_utc differs from release-provenance.json", ["--mode", "strict", "--manifest", var("x21.json", lambda d: inp(d, *IX)["retrieval"].update(completed_utc="2026-11-15T18:00:36Z"), src=real)] + E, 1, "retrieval.completed_utc '2026-11-15T18:00:36Z' != '2026-11-15T18:00:35Z'"),
        ("X22 DBLP selection_created_utc differs from selection-provenance.json", ["--mode", "strict", "--manifest", var("x22.json", lambda d: inp(d, *IX)["retrieval"].update(selection_created_utc="2026-11-15T18:10:34Z"), src=real)] + E, 1, "retrieval.selection_created_utc '2026-11-15T18:10:34Z' != '2026-11-15T18:10:33Z'"),
        ("X23 DBLP derived file records differ", ["--mode", "strict", "--manifest", var("x23.json", lambda d: inp(d, *IX)["derived_files"][0].update(records=481), src=real)] + E, 1, "derived file dblp/dblp-kdd-2021-p001.xml: records 481 != selection report 482"),
    ]

    # validate_samples.py fixtures: copies of the real samples, each with one defect.
    sroot = os.path.join(work, "samples")

    def sample_copy(name, mutate=None):
        d = os.path.join(sroot, name)
        shutil.copytree(os.path.join(DS, "samples"), d)
        if mutate:
            mutate(d)
        return d

    def edit_json(d, rel, fn):
        p = os.path.join(d, rel)
        j = json.load(open(p, encoding="utf-8"))
        fn(j)
        json.dump(j, open(p, "w", encoding="utf-8"))

    def doi_record_id(j):
        for e in j["candidates"]:
            for r_ in e["asserted_by"]:
                if r_["source"] == "CROSSREF":
                    r_["record_id"] = "doi:" + r_["record_id"].split(":", 1)[1].lower()

    cases += [
        ("S1 sample copy unchanged", [VS, "--samples-dir", sample_copy("ok")], 0, "RESULT: PASS"),
        ("S2 Crossref abstract added", [VS, "--samples-dir", sample_copy("abstract", lambda d: edit_json(d, "crossref/crossref-works-by-dblp-doi.json", lambda j: j["message"]["items"][0].update(abstract="synthetic")))], 1, "Crossref sample contains abstracts"),
        ("S3 e-mail key added", [VS, "--samples-dir", sample_copy("email", lambda d: edit_json(d, "openalex/openalex-works-by-dblp-doi.json", lambda j: j["results"][0]["authorships"][0]["author"].update(email="synthetic@example.invalid")))], 1, "forbidden personal-data keys"),
        ("S4 doi: used as Crossref record_id", [VS, "--samples-dir", sample_copy("doi-ns", lambda d: edit_json(d, "orcid/orcid-candidates.json", doi_record_id))], 1, "does not use the CROSSREF source-record namespace"),
        ("S5 unlisted file", [VS, "--samples-dir", sample_copy("stray", lambda d: open(os.path.join(d, "dblp", "unlisted.json"), "w").write("{}"))], 1, "not listed in a PROVENANCE.tsv"),
        ("S6 gzip content", [VS, "--samples-dir", sample_copy("gzip", lambda d: open(os.path.join(d, "dblp", "x.json"), "wb").write(b"\x1f\x8b\x08\x00synthetic"))], 1, "compressed/archive content"),
        ("S7 file over 1 MB", [VS, "--samples-dir", sample_copy("big", lambda d: open(os.path.join(d, "openalex", "big.json"), "w").write("[" + "0," * 600000 + "0]"))], 1, "exceeds 1 MB"),
    ]

    # validate_review.py fixtures: copies of datasets/review, each with one defect. rehash="all"
    # re-hashes queue-manifest.json outputs AND the manifest entry (so the schema checks behind
    # the checksums are exercised); "entry" re-hashes only the manifest entry.
    rroot = os.path.join(work, "review-fixtures")
    Q = "er-review-v1"

    def review_copy(name, mutate=None, rehash=None, entry_fn=None, extra=None):
        root = os.path.join(rroot, name)
        shutil.copytree(os.path.join(DS, "review"), os.path.join(root, "review"))
        qdir = os.path.join(root, "review", Q)
        for f in os.listdir(qdir):
            os.chmod(os.path.join(qdir, f), 0o644)
        if mutate:
            mutate(qdir)
        if extra:
            extra(root)
        doc = copy.deepcopy(real)
        e = doc["derived_datasets"]["er_review_v1"]
        if rehash == "all":
            qmp = os.path.join(qdir, "queue-manifest.json")
            qm = json.load(open(qmp, encoding="utf-8"))
            for o in qm["outputs"]:
                if os.path.isfile(os.path.join(qdir, o["name"])):
                    o["sha256"] = sha_file(os.path.join(qdir, o["name"]))
            with open(qmp, "w", encoding="utf-8") as f:
                json.dump(qm, f, indent=1, ensure_ascii=False)
        if rehash in ("all", "entry"):
            for f in e["files"]:
                p = os.path.join(qdir, f["path"])
                if os.path.isfile(p):
                    f["sha256"], f["bytes"] = sha_file(p), os.path.getsize(p)
        if entry_fn:
            entry_fn(e)
        return [VR, "--manifest", write(f"r-{name}.json", doc), "--review-root", root]

    def edit_bytes(rel, fn):
        def m(qdir):
            p = os.path.join(qdir, rel)
            b = open(p, "rb").read()
            open(p, "wb").write(fn(b))
        return m

    def edit_jsonl(fn):
        def m(qdir):
            p = os.path.join(qdir, "review-queue.jsonl")
            rows = [json.loads(l) for l in open(p, encoding="utf-8")]
            fn(rows)
            with open(p, "w", encoding="utf-8", newline="\n") as f:
                for x in rows:
                    f.write(json.dumps(x, ensure_ascii=False, separators=(",", ":")) + "\n")
        return m

    def fill_first_label(b):
        lines = b.split(b"\r\n")
        lines[1] = lines[1][: -len(b'"","","","",""')] + b'"SAME","1","reviewer-x","2026-11-09",""'
        return b"\r\n".join(lines)

    def move_split(rows):
        next(x for x in rows if x["split"] == "HELD_OUT")["split"] = "CALIBRATION"

    def leak(rows):
        cal = next(x for x in rows if x["split"] == "CALIBRATION" and x["sideA"].get("doi"))
        held = next(x for x in rows if x["split"] == "HELD_OUT" and x["sideA"].get("doi"))
        held["sideA"]["doi"] = cal["sideA"]["doi"]

    def first_cal_name(rows):
        x = next(x for x in rows if x["split"] == "CALIBRATION" and x["sideA"]["displayNames"])
        x["sideA"]["displayNames"][0] = "X" + x["sideA"]["displayNames"][0]

    cases += [
        ("R1 review package copy unchanged", review_copy("ok"), 0, "RESULT: PASS"),
        ("R2 labels file placed in the package", review_copy("labels", extra=lambda root: open(os.path.join(root, "review", Q, "er-review-v1.calibration.labels.x.csv"), "w").write("x")), 1, "unexpected file review/er-review-v1/er-review-v1.calibration.labels.x.csv"),
        ("R3 JSONL tampered (one byte)", review_copy("tamper", edit_bytes("review-queue.jsonl", lambda b: b[:-1] + b" \n")), 1, "review-queue.jsonl SHA-256"),
        ("R4 label filled in the packaged calibration CSV", review_copy("filled", edit_bytes("review-calibration.csv", fill_first_label), rehash="all"), 1, "label columns must be blank"),
        ("R5 blinded column (stratum) in the CSV header", review_copy("stratum-col", edit_bytes("review-held-out.csv", lambda b: b.replace(b'"notes"\r\n', b'"stratum"\r\n', 1)), rehash="all"), 1, "header differs from the ReviewCsv header (extra ['stratum']"),
        ("R6 pair moved to the other split", review_copy("split", edit_jsonl(move_split), rehash="all"), 1, "stratum cell"),
        ("R7 extra field (score) in a JSONL pair", review_copy("score", edit_bytes("review-queue.jsonl", lambda b: b.replace(b'{"schemaVersion"', b'{"score":0.9,"schemaVersion"', 1)), rehash="all"), 1, "keys differ from er-review-pair-v1 (extra ['score']"),
        ("R8 CSV with LF instead of CRLF", review_copy("lf", edit_bytes("review-held-out.csv", lambda b: b.replace(b"\r\n", b"\n")), rehash="all"), 1, "CRLF"),
        ("R9 README missing", review_copy("noreadme", lambda q: os.remove(os.path.join(q, "README.md"))), 1, "missing file review/er-review-v1/README.md"),
        ("R10 CSV changed, only the entry re-hashed", review_copy("qm-out", edit_bytes("review-calibration.csv", fill_first_label), rehash="entry"), 1, "differs from queue-manifest.json outputs"),
        ("R11 CSV context differs from the JSONL", review_copy("context", edit_jsonl(first_cal_name), rehash="all"), 1, "differ from the review-queue.jsonl context"),
        ("R12 DOI shared across the splits", review_copy("leak", edit_jsonl(leak), rehash="all"), 1, "doi value(s) in both splits"),
        ("R13 undescribed directory under review/", review_copy("undescribed", extra=lambda root: os.makedirs(os.path.join(root, "review", "er-review-v2"))), 1, "review/er-review-v2: not described by any derived_datasets entry"),
        ("R14 entry SHA-256 wrong", review_copy("entry-sha", entry_fn=lambda e: e["files"][1].update(sha256="0" * 64)), 1, "differs from the manifest entry"),
        # Manifest structure of derived_datasets (validate_manifest.py --mode structural)
        ("N31 derived labels marked present", ["--mode", "structural", "--manifest", var("n31.json", lambda d: d["derived_datasets"]["er_review_v1"]["labels"].update(state="present"), src=real)], 1, "label files are human-authored and never part of the package"),
        ("N32 derived file path escapes dir", ["--mode", "structural", "--manifest", var("n32.json", lambda d: d["derived_datasets"]["er_review_v1"]["files"][0].update(path="../x"), src=real)], 1, "needs a plain file name inside dir"),
        ("N33 derived licence inherits a not_acquired route", ["--mode", "structural", "--manifest", var("n33.json", lambda d: d["derived_datasets"]["er_review_v1"]["license"]["inherits_from"].append("dblp/dblp-release-2026-11-01"), src=real)], 1, "'dblp/dblp-release-2026-11-01' is not an acquired input"),
        ("N34 derived_datasets missing", ["--mode", "structural", "--manifest", var("n34.json", lambda d: d.pop("derived_datasets"), src=real)], 1, "top-level key missing: derived_datasets"),
        ("N35 derived source sample SHA-256 wrong", ["--mode", "structural", "--manifest", var("n35.json", lambda d: d["derived_datasets"]["er_review_v1"]["source_samples"][0]["files"][0].update(sha256="0" * 64), src=real)], 1, "missing or SHA-256 mismatch"),
        ("N36 future label file not marked human-authored", ["--mode", "structural", "--manifest", var("n36.json", lambda d: d["derived_datasets"]["er_review_v1"]["labels"]["expected_future_files"][0].update(state="present"), src=real)], 1, "must be marked absent and human-authored"),
        ("N37 strict fails when the review package fails", ["--mode", "strict", "--manifest", var("n37.json", lambda d: d["derived_datasets"]["er_review_v1"]["files"][2].update(bytes=1), src=real)] + E, 1, "validate_review.py failed"),
    ]

    failures = 0
    for name, args, want_rc, want_text in cases:
        full = args if args and args[0] in (VS, VR) else [VM] + args
        rc, out = run(full)
        ok = rc == want_rc and want_text in out
        failures += 0 if ok else 1
        print(f"{'PASS' if ok else 'FAIL'}: {name}: exit {rc} (expected {want_rc}); "
              f"{'found' if want_text in out else 'MISSING'} {want_text!r}")
        if not ok:
            print("    output tail: " + " | ".join(out.strip().splitlines()[-4:]))
    shutil.rmtree(os.path.join(work, "integ-roots"), ignore_errors=True)
    print(f"self-tests: {len(cases)} cases, {failures} unexpected")
    print("RESULT: " + ("PASS" if failures == 0 else "FAIL"))
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
