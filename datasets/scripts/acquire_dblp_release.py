#!/usr/bin/env python3
"""Step 1 (HUMAN-RUN): download the pinned dblp XML release 2026-11-01 and its DTD into a NEW
dated evidence directory. Owner: dataset-engineer. Standard library only. DRY-RUN BY DEFAULT.

integration-kdd-2021-2023 is an INTEGRATION sample only, not the course's final scale.

    python3 -I datasets/scripts/acquire_dblp_release.py --evidence-root DIR    # dry run: prints requests
    python3 -I datasets/scripts/acquire_dblp_release.py --execute \
        --evidence-root DIR [--date YYYYMMDD] [--attempt N]

--evidence-root is required: give it explicitly or set the environment variable
SCHOLARCHAIN_EVIDENCE_ROOT (the flag wins). There is no built-in default path; without either the
script exits 2 before printing a plan or touching the network (dry run and --execute alike).

Creates <evidence-root>/integration-kdd-2021-2023-<date>[-N]/release/ and REFUSES if that
directory already exists (never overwrites). --attempt N (N >= 2) is for a retry on the same day:
the directory becomes integration-kdd-2021-2023-<date>-N, so the true date is kept.
Four GETs, serial, https, allow-listed host drops.dagstuhl.de only, no redirects followed, each
with a byte cap (an announced Content-Length above the cap is refused before reading):

  file                          URL (DROPS storage)                                   cap (bytes)
  dblp-2026-11-01.xml.gz.md5    .../xml/2026/dblp-2026-11-01.xml.gz.md5               4,096
  dblp-2023-06-28.dtd.md5       .../xml/2023/dblp-2023-06-28.dtd.md5                  4,096
  dblp-2023-06-28.dtd           .../xml/2023/dblp-2023-06-28.dtd   (listed 12 kB)     65,536
  dblp-2026-11-01.xml.gz        .../xml/2026/dblp-2026-11-01.xml.gz (listed 1.03 GB)  1,150,000,000

The release cap is slightly above the listed size: 1.03 GiB = 1,105,954,079 bytes plus about 4 %.
Integrity: the publisher publishes MD5 only. Both the .md5 file contents (first 32 hex characters)
and the MD5 of the downloaded bytes must equal the pinned values (documentation, 2026-11-15):
release 18ad5db59592406ec74289975c4b44cb, DTD 96e4283e71886dec2173718957293648. Only after the
MD5 matches is the local SHA-256 recorded; it proves "unchanged since download", nothing more.
Nothing is decompressed here. release-provenance.json is written LAST, only after every check
passed; later steps refuse a release directory without it. On a failure the partial files stay
for inspection (named *.part or listed as unverified) and are never used.
"""
import argparse
import datetime
import hashlib
import os
import sys

sys.dont_write_bytecode = True  # never leave __pycache__ in the repository
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "lib"))
import integration_common as ic  # noqa: E402

BASE = "https://drops.dagstuhl.de/storage/artifacts/dblp/xml"
EVIDENCE_ROOT_ENV = "SCHOLARCHAIN_EVIDENCE_ROOT"  # human-set; no personal path is built in (finding m2)
RELEASE_FILE = "dblp-2026-11-01.xml.gz"
DTD_FILE = "dblp-2023-06-28.dtd"
RELEASE_MD5 = "18ad5db59592406ec74289975c4b44cb"
DTD_MD5 = "96e4283e71886dec2173718957293648"
RELEASE_CAP = 1150000000
DTD_CAP = 65536
MD5_FILE_CAP = 4096

def downloads():
    """(name, url, cap, accept, pinned md5 of the payload or None for .md5 files), in request order."""
    return [
        (RELEASE_FILE + ".md5", f"{BASE}/2026/{RELEASE_FILE}.md5", MD5_FILE_CAP, "text/plain", None),
        (DTD_FILE + ".md5", f"{BASE}/2023/{DTD_FILE}.md5", MD5_FILE_CAP, "text/plain", None),
        (DTD_FILE, f"{BASE}/2023/{DTD_FILE}", DTD_CAP, "*/*", DTD_MD5),
        (RELEASE_FILE, f"{BASE}/2026/{RELEASE_FILE}", RELEASE_CAP, "*/*", RELEASE_MD5),
    ]


def plan(evidence_root, date, attempt=1):
    ev = os.path.join(evidence_root, ic.evidence_dir_name(date, attempt))
    return ev, os.path.join(ev, "release")


def md5_file_value(data):
    """First 32 characters of a publisher .md5 file, if they are hex; the file name inside is ignored."""
    s = data.decode("ascii", "replace").strip()
    v = s[:32].lower()
    return v if len(v) == 32 and all(c in "0123456789abcdef" for c in v) else None


def download(transport, url, cap, accept, dest_part):
    md5, sha = hashlib.md5(), hashlib.sha256()
    n = [0]
    f = open(dest_part, "xb")
    try:
        def sink(c):
            f.write(c)
            md5.update(c)
            sha.update(c)
            n[0] += len(c)
        resp = transport.request(url, cap, accept=accept, sink=sink)
        f.flush()
        os.fsync(f.fileno())
    finally:
        f.close()
    return resp, md5.hexdigest(), sha.hexdigest(), n[0]


def run(transport, evidence_root, date, allow_missing_dtd_md5_file=False, out=sys.stdout, attempt=1):
    ev, rel_dir = plan(evidence_root, date, attempt)
    if os.path.lexists(ev):
        raise ic.StopRun(f"evidence directory already exists (never overwritten): {ev}")
    ic.require_outside_repo(evidence_root)
    os.makedirs(rel_dir)
    records = []
    pub_md5 = {}
    for name, url, cap, accept, pinned in downloads():
        part = os.path.join(rel_dir, name + ".part")
        resp, md5, sha, n = download(transport, url, cap, accept, part)
        rec = {"file": name, "url": url, "started_utc": resp.started_utc, "duration_ms": resp.duration_ms,
               "http_status": resp.status, "content_type": resp.header("Content-Type"),
               "content_length_header": resp.header("Content-Length"), "headers": resp.headers_dict(),
               "bytes": n, "cap_bytes": cap, "md5": md5, "sha256": None}
        if resp.status is None:
            raise ic.StopRun(f"transport error for {url}: {resp.error}")
        if name == DTD_FILE + ".md5" and resp.status == 404 and allow_missing_dtd_md5_file:
            rec["note"] = "not served (404); the pinned DTD MD5 from the documentation is still enforced"
            records.append(rec)
            print(f"NOTE: {url} returned 404; continuing with the pinned DTD MD5 only", file=out)
            continue
        if 300 <= resp.status < 400:
            raise ic.StopRun(f"redirect refused (HTTP {resp.status}, Location {resp.header('Location')!r}) for {url}")
        if resp.status != 200:
            raise ic.StopRun(f"HTTP {resp.status} for {url}")
        if resp.truncated:
            raise ic.StopRun(f"{url}: response exceeds the cap of {cap} bytes; partial file left as {part}")
        if name.endswith(".md5"):
            with open(part, "rb") as f:
                v = md5_file_value(f.read())
            want = RELEASE_MD5 if name.startswith(RELEASE_FILE) else DTD_MD5
            if v != want:
                raise ic.StopRun(f"publisher MD5 file {name} says {v}, pinned value is {want}")
            pub_md5[name[:-4]] = v
        else:
            if md5 != pinned:
                raise ic.StopRun(f"MD5 of downloaded {name} is {md5}, pinned publisher MD5 is {pinned}")
            rec["sha256"] = sha  # recorded only after the MD5 matched
        os.rename(part, os.path.join(rel_dir, name))
        records.append(rec)
        print(f"OK {name}: HTTP {resp.status}, {n} bytes, md5 {md5}" + (f", sha256 {sha}" if rec["sha256"] else ""),
              file=out)
    prov = {"schema": "integration-release-provenance-v1", "sample": ic.SAMPLE_NAME,
            "scale_statement": ic.SCALE_STATEMENT, "completed_utc": ic.utc_now(),
            "release": {"doi": "10.4230/dblp.xml.2026-11-01", "file": RELEASE_FILE,
                        "publisher_md5": RELEASE_MD5, "licence": "CC0 1.0"},
            "dtd": {"doi": "10.4230/dblp.xml.dtd.2023-06-28", "file": DTD_FILE, "publisher_md5": DTD_MD5},
            "publisher_md5_files": pub_md5, "downloads": records,
            "tool": ic.tool_identity(os.path.abspath(__file__), os.path.abspath(ic.__file__))}
    lines = ["file\turl\tretrieved_utc\thttp_status\tcontent_type\tbytes\tmd5\tsha256"]
    for r in records:
        lines.append("\t".join(str(x) for x in (r["file"], r["url"], r["started_utc"], r["http_status"],
                                                 r["content_type"], r["bytes"], r["md5"], r["sha256"] or "")))
    ic.write_new(os.path.join(rel_dir, "PROVENANCE.tsv"), ("\n".join(lines) + "\n").encode("utf-8"))
    ic.write_new_json(os.path.join(rel_dir, "release-provenance.json"), prov)
    print(f"DONE: verified release and DTD in {rel_dir}", file=out)
    return prov


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--execute", action="store_true", help="perform the downloads (human terminal only)")
    ap.add_argument("--evidence-root", default=os.environ.get(EVIDENCE_ROOT_ENV) or None,
                    help=f"directory that receives integration-kdd-2021-2023-<date>[-N]/ (default: ${EVIDENCE_ROOT_ENV}; "
                         "required, no built-in path)")
    ap.add_argument("--date", default=datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%d"),
                    help="YYYYMMDD for the evidence directory name (default: today, UTC)")
    ap.add_argument("--allow-missing-dtd-md5-file", action="store_true",
                    help="continue if the DTD .md5 file is not served (404); the pinned DTD MD5 is still enforced")
    ap.add_argument("--attempt", type=int, default=1,
                    help="N >= 2 for a retry on the same day: directory integration-kdd-2021-2023-<date>-N")
    a = ap.parse_args(argv)
    if not a.evidence_root:
        print(f"ERROR: --evidence-root DIR is required (or set {EVIDENCE_ROOT_ENV}); there is no default path",
              file=sys.stderr)
        return 2
    if not (len(a.date) == 8 and a.date.isdigit()):
        print("ERROR: --date must be YYYYMMDD", file=sys.stderr)
        return 2
    if a.attempt < 1:
        print("ERROR: --attempt must be >= 1", file=sys.stderr)
        return 2
    ev, rel_dir = plan(a.evidence_root, a.date, a.attempt)
    print(ic.SCALE_STATEMENT)
    if not a.execute:
        print(f"DRY-RUN: would create {rel_dir} (refused if {ev} exists)")
        print(f"DRY-RUN: use EV={ev} for steps 2-4")
        for name, url, cap, accept, pinned in downloads():
            print(f"DRY-RUN: would GET {url} -> {os.path.join(rel_dir, name)} (cap {cap} bytes, no redirects"
                  + (f", pinned MD5 {pinned})" if pinned else ")"))
        print(f"DRY-RUN: total requests 4; total byte cap {sum(d[2] for d in downloads())}")
        print("DRY-RUN: no network access performed.")
        return 0
    try:
        ic.require_human_session()
        run(ic.UrllibTransport(timeout=60), a.evidence_root, a.date, a.allow_missing_dtd_md5_file, attempt=a.attempt)
    except ic.StopRun as e:
        print(f"STOP: {e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
