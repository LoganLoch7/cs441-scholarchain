#!/usr/bin/env python3
"""Positive and negative self-tests for validate_manifest.py and validate_samples.py.

Owner: dataset-engineer. Standard library only. Local only (no network).

Fixtures are generated into --work-dir, which MUST be outside the repository. They are
SYNTHETIC test fixtures derived from the real manifest and samples; never evidence of
acquisition and never committed. Nothing in them invents a snapshot date, checksum or
observed size for a real input: the "pass" base fixture only re-labels ORCID as deferred so
that the three really acquired subsets can be shown to pass strict mode on their own.

Usage: test_validators.py --work-dir DIR --evidence-root main=DIR --evidence-root orcid=DIR
(the same repeatable NAME=DIR / bare DIR forms as validate_manifest.py). The ORCID negative
cases copy the raw evidence into --work-dir and alter only the copies; the evidence itself is
only read.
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

    failures = 0
    for name, args, want_rc, want_text in cases:
        full = args if args and args[0] == VS else [VM] + args
        rc, out = run(full)
        ok = rc == want_rc and want_text in out
        failures += 0 if ok else 1
        print(f"{'PASS' if ok else 'FAIL'}: {name}: exit {rc} (expected {want_rc}); "
              f"{'found' if want_text in out else 'MISSING'} {want_text!r}")
        if not ok:
            print("    output tail: " + " | ".join(out.strip().splitlines()[-4:]))
    print(f"self-tests: {len(cases)} cases, {failures} unexpected")
    print("RESULT: " + ("PASS" if failures == 0 else "FAIL"))
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
