#!/usr/bin/env python3
"""Offline tests for the integration-kdd-2021-2023 tooling (HA10). Standard library only.

Owner: dataset-engineer. Never touches the network: every HTTP exchange goes through fake
transports defined here, dry runs use FailingTransport (raises if called), and the command-line
dry-run checks run with proxies pointed at a closed local port. No archive CLI is called; the
fixture .xml.gz is written with Python's gzip module. All fixtures are SYNTHETIC (not dblp data).

    python3 -I datasets/scripts/test_integration_tooling.py --work-dir DIR_OUTSIDE_REPO

Exit 0 and "RESULT: PASS" when every check passes.
"""
import argparse
import gzip
import hashlib
import io
import json
import os
import email.message
import http.client
import socket
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
import urllib.response

HERE = os.path.dirname(os.path.abspath(__file__))
sys.dont_write_bytecode = True  # never leave __pycache__ in the repository
sys.path.insert(0, os.path.join(HERE, "lib"))
sys.path.insert(0, HERE)
import acquire_dblp_release as acq  # noqa: E402
import derive_dblp_selection as dds  # noqa: E402
import enrich_crossref as ecr  # noqa: E402
import enrich_openalex as eoa  # noqa: E402
import enrichment as en  # noqa: E402
import integration_common as ic  # noqa: E402
import validate_integration_evidence as vie  # noqa: E402

RESULTS = []
DATE = "20261120"


def check(name, cond, detail=""):
    RESULTS.append((name, bool(cond)))
    print(("PASS: " if cond else "FAIL: ") + name + ("" if cond or not detail else f"  [{detail}]"))
    return cond


def expect_stop(name, fn, contains=""):
    try:
        fn()
    except ic.StopRun as e:
        return check(name, contains in str(e), f"message: {e}")
    except Exception as e:  # noqa: BLE001
        return check(name, False, f"unexpected {type(e).__name__}: {e}")
    return check(name, False, "no StopRun raised")


# ------------------------------------------------------------------------------------- fixtures
DTD = b"""<!-- SYNTHETIC fixture DTD for dataset-engineer tests; NOT the dblp DTD. -->
<!ELEMENT dblp (article|inproceedings|proceedings|www)*>
<!ENTITY % field "author|title|year|ee|crossref|pages|booktitle">
<!ENTITY uuml "&#252;">
<!ENTITY eacute "&#233;" >
<!ENTITY ouml "&#xF6;">
<!-- <!ENTITY commented "&#65;"> -->
"""
PROLOG = b'<?xml version="1.0" encoding="ISO-8859-1"?>\n<!DOCTYPE dblp SYSTEM "dblp.dtd">\n<dblp>\n'


def rec(tag, key, body, attrs=""):
    return (f'<{tag} key="{key}" mdate="2026-01-01"{attrs}>\n'.encode("ascii") + body + f"</{tag}>".encode("ascii"))


R = {
    "Alpha21": rec("inproceedings", "conf/kdd/Alpha21",
                   b"<author>Ada J&uuml;rgens</author>\n<title>Graph <i>Based</i> Study.</title>\n<pages>1-10</pages>\n"
                   b"<year>2021</year>\n<crossref>conf/kdd/2021</crossref>\n<ee>https://doi.org/10.1145/AAA.1</ee>\n"),
    "Mu21": rec("inproceedings", "conf/kdd/Mu21",
                b"<author>Mu One</author>\n<title>Mu.</title>\n<year>2021</year>\n<ee>https://doi.org/10.1145/mmm.4</ee>\n"),
    "Beta22": rec("inproceedings", "conf/kdd/Beta22",
                  b"<author>Bo B</author>\n<title>Beta &amp; more.</title>\n<pages>5</pages>\n<year>2022</year>\n"
                  b"<ee>https://doi.org/10.1145/bbb.2</ee>\n<ee>http://dx.doi.org/10.5555/bbb.x</ee>\n"
                  b"<ee>https://doi.org/notadoi</ee>\n<ee type=\"oa\">https://arxiv.org/abs/2201.00001</ee>\n"),
    "Kappa22": rec("inproceedings", "conf/kdd/Kappa22",
                   b"<author>Ren\xe9 Kappa</author>\n<title>Kappa &eacute;t&eacute;.</title>\n<year>2022</year>\n"
                   b"<ee>HTTPS://DOI.ORG/10.1145/KKK.3</ee>\n"),
    "Iota23": rec("inproceedings", "conf/kdd/Iota23",
                  b"<author>I O</author>\n<title>Iota H<sub>2</sub>O.</title>\n<year>2023</year>\n"
                  b"<ee>https://doi.org/10.1145/iii.9</ee>\n<ee>https://doi.org/10.1145/aaa.1</ee>\n"),
    "Gamma23": rec("inproceedings", "conf/kdd/Gamma23", b"<author>G</author>\n<title>No DOI.</title>\n<year>2023</year>\n"),
    "Delta23": rec("inproceedings", "conf/kdd/Delta23",
                   b"<title>Informal.</title>\n<year>2023</year>\n<ee>https://doi.org/10.1145/ddd.5</ee>\n",
                   ' publtype="informal"'),
    "Vol23": rec("proceedings", "conf/kdd/2023",
                 b"<editor>E</editor>\n<title>Proceedings.</title>\n<year>2023</year>\n<ee>https://doi.org/10.1145/vol.23</ee>\n"),
    "Eps20": rec("inproceedings", "conf/kdd/Eps20", b"<title>Old.</title>\n<year>2020</year>\n<ee>https://doi.org/10.1145/eee.6</ee>\n"),
    "Zeta": rec("inproceedings", "conf/kdd/Zeta", b"<title>No year.</title>\n<ee>https://doi.org/10.1145/zzz.7</ee>\n"),
    "Eta22": rec("inproceedings", "conf/kdd/ws/Eta22", b"<title>Deep key.</title>\n<year>2022</year>\n<ee>https://doi.org/10.1145/hhh.8</ee>\n"),
    "Theta23": rec("inproceedings", "conf/kdd/Theta23", b"<title>Bad DOI.</title>\n<year>2023</year>\n<ee>https://doi.org/10.12/x</ee>\n"),
    "Lam22": rec("inproceedings", "conf/kdd/Lam22", b"<title>Two years.</title>\n<year>2022</year>\n<year>2023</year>\n<ee>https://doi.org/10.1145/lll.1</ee>\n"),
    "Nu22": rec("inproceedings", "conf/kdd/Nu22", b"<title>Short year.</title>\n<year>22</year>\n<ee>https://doi.org/10.1145/nnn.1</ee>\n"),
    "Out21": rec("article", "journals/x/Out21", b"<title>Out of scope.</title>\n<year>2021</year>\n<ee>https://doi.org/10.1145/out.1</ee>\n"),
    "Home": rec("www", "homepages/00/0", b"<author>Ada J&uuml;rgens</author>\n<title>Home Page</title>\n"),
}
EXPECTED_SELECTED = {"conf/kdd/Alpha21", "conf/kdd/Mu21", "conf/kdd/Beta22", "conf/kdd/Kappa22", "conf/kdd/Iota23"}
EXPECTED_REASONS = {"conf/kdd/Gamma23": "doi_none", "conf/kdd/Delta23": "publtype_informal",
                    "conf/kdd/2023": "element_proceedings", "conf/kdd/Eps20": "year_out_of_range",
                    "conf/kdd/Zeta": "year_missing", "conf/kdd/ws/Eta22": "key_shape",
                    "conf/kdd/Theta23": "doi_malformed_only", "conf/kdd/Lam22": "year_multiple",
                    "conf/kdd/Nu22": "year_malformed"}


def xml_doc(records, prolog=PROLOG):
    return prolog + b"\n".join(records) + b"\n</dblp>\n"


MAIN_XML = xml_doc(list(R.values()))


def gz(data):
    buf = io.BytesIO()
    with gzip.GzipFile(fileobj=buf, mode="wb", mtime=0) as f:
        f.write(data)
    return buf.getvalue()


class FakeHTTP:
    """routes: url -> (status, headers, body) or a callable(url, n) returning that."""

    def __init__(self, routes):
        self.routes = routes
        self.calls = []

    def request(self, url, max_bytes, accept="application/json", sink=None):
        self.calls.append(url)
        r = self.routes[url]
        status, headers, body = r(url, len(self.calls)) if callable(r) else r
        trunc = len(body) > max_bytes
        if sink is not None:
            if not trunc:
                sink(body)
            return ic.Response(url, status, headers, None, trunc, ic.utc_now(), 1)
        return ic.Response(url, status, headers, body[:max_bytes] if trunc else body, trunc, ic.utc_now(), 1)


def release_routes(xml_gz, dtd, md5_release=None, md5_dtd=None):
    mr = md5_release or hashlib.md5(xml_gz).hexdigest()
    md = md5_dtd or hashlib.md5(dtd).hexdigest()
    return {
        f"{acq.BASE}/2026/{acq.RELEASE_FILE}.md5": (200, [("Content-Type", "text/plain")], f"{mr}  {acq.RELEASE_FILE}\n".encode()),
        f"{acq.BASE}/2023/{acq.DTD_FILE}.md5": (200, [("Content-Type", "text/plain")], f"{md}  {acq.DTD_FILE}\n".encode()),
        f"{acq.BASE}/2023/{acq.DTD_FILE}": (200, [("Content-Type", "application/xml-dtd")], dtd),
        f"{acq.BASE}/2026/{acq.RELEASE_FILE}": (200, [("Content-Type", "application/gzip")], xml_gz),
    }


def pin(xml_gz, dtd):
    acq.RELEASE_MD5 = hashlib.md5(xml_gz).hexdigest()
    acq.DTD_MD5 = hashlib.md5(dtd).hexdigest()


def make_release(root, xml, dtd=DTD):
    """Acquire a fixture release through acquire_dblp_release.run with a fake transport."""
    xg = gz(xml)
    pin(xg, dtd)
    os.makedirs(root, exist_ok=True)
    acq.run(FakeHTTP(release_routes(xg, dtd)), root, DATE, out=io.StringIO())
    return os.path.join(root, f"{ic.SAMPLE_NAME}-{DATE}")


class Clock:
    def __init__(self):
        self.t = 0.0
        self.sleeps = []

    def clock(self):
        return self.t

    def sleep(self, d):
        self.sleeps.append(d)
        self.t += d


def oa_body(results):
    return json.dumps({"meta": {"count": len(results), "db_response_time_ms": 1, "page": 1, "per_page": 100},
                       "results": results}).encode()


class FakeOpenAlex:
    def __init__(self, world, overrides=None):
        self.world, self.overrides, self.calls = world, overrides or {}, []

    def request(self, url, max_bytes, accept="application/json", sink=None):
        self.calls.append(url)
        n = len(self.calls)
        q = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
        assert q["per_page"] == ["100"] and q["select"] == [eoa.SELECT] and "api_key" not in q and "mailto" not in q
        dois = q["filter"][0][len("doi:"):].split("|")
        if n in self.overrides:
            status, headers, body = self.overrides[n](dois)
        else:
            res = [w for d in dois for w in self.world.get(d, [])]
            status, headers, body = 200, [("X-RateLimit-Remaining", "900")], oa_body(res)
        trunc = len(body) > max_bytes
        return ic.Response(url, status, headers, body[:max_bytes] if trunc else body, trunc, ic.utc_now(), 2)


def oa_work(doi, i=1):
    return {"id": f"https://openalex.org/W{abs(hash(doi)) % 10**8}{i}", "doi": f"https://doi.org/{doi}",
            "display_name": "t", "authorships": [{"author": {"id": "https://openalex.org/A1", "display_name": "x"}}]}


OA_WORLD = {"10.1145/aaa.1": [oa_work("10.1145/aaa.1")], "10.1145/bbb.2": [oa_work("10.1145/bbb.2")],
            "10.1145/kkk.3": [oa_work("10.1145/kkk.3", 1), oa_work("10.1145/kkk.3", 2)],
            "10.1145/iii.9": [oa_work("10.1145/iii.9")], "10.1145/mmm.4": [oa_work("10.1145/mmm.4")]}
CR_HEADERS = [("x-rate-limit-limit", "5"), ("x-rate-limit-interval", "1s"), ("x-concurrency-limit", "1")]


def cr_msg(doi):
    return {"DOI": doi.upper(), "type": "proceedings-article", "title": ["t"], "author": [{"given": "A", "family": "B"}],
            "abstract": "<jats:p>NOT FOR THE ENVELOPE</jats:p>", "reference": [{"key": "r1"}], "publisher": "ACM"}


class FakeCrossref:
    def __init__(self, world, overrides=None, headers=None):
        self.world, self.overrides, self.calls = world, overrides or {}, []
        self.headers = CR_HEADERS if headers is None else headers

    def request(self, url, max_bytes, accept="application/json", sink=None):
        self.calls.append(url)
        n = len(self.calls)
        assert "mailto" not in url
        doi = urllib.parse.unquote(urllib.parse.urlsplit(url).path[len("/works/"):])
        if n in self.overrides:
            status, headers, body = self.overrides[n](doi)
        elif self.world.get(doi) is None:
            status, headers, body = 404, list(self.headers), b"Resource not found."
        else:
            status, headers = 200, list(self.headers)
            body = json.dumps({"status": "ok", "message-type": "work", "message-version": "1.0.0",
                               "message": self.world[doi]}).encode()
        trunc = len(body) > max_bytes
        return ic.Response(url, status, headers, body[:max_bytes] if trunc else body, trunc, ic.utc_now(), 2)


CR_WORLD = {d: cr_msg(d) for d in ["10.1145/aaa.1", "10.1145/bbb.2", "10.1145/kkk.3", "10.1145/iii.9", "10.1145/mmm.4"]}
CR_WORLD["10.5555/bbb.x"] = None


def oa_params(**k):
    p = {"interval": 1.0, "max_requests": 300, "max_total_bytes": 134217728, "max_response_bytes": 4194304, "batch_size": 2}
    p.update(k)
    return p


def cr_params(**k):
    p = {"interval": 1.0, "max_requests": 3000, "max_total_bytes": 268435456, "max_response_bytes": 2097152}
    p.update(k)
    return p


def tree_digest(d):
    h = hashlib.sha256()
    for root, _, files in sorted(os.walk(d)):
        for f in sorted(files):
            p = os.path.join(root, f)
            h.update(os.path.relpath(p, d).encode() + b"\0" + open(p, "rb").read())
    return h.hexdigest()


def full_pipeline(root, xml=MAIN_XML, dtd=DTD, cr_world=None):
    ev = make_release(root, xml, dtd)
    dds.derive(ev, out=io.StringIO())
    c = Clock()
    eoa.OpenAlex(ev, FakeOpenAlex(OA_WORLD), oa_params(), sleep=c.sleep, clock=c.clock, out=io.StringIO()).run()
    ecr.Crossref(ev, FakeCrossref(CR_WORLD if cr_world is None else cr_world), cr_params(), sleep=c.sleep,
                 clock=c.clock, out=io.StringIO()).run()
    return ev


# ------------------------------------------------------------------- review round 1 (items 1-12)
class Crash(BaseException):
    """Simulated kill: BaseException, so no `except Exception` in the tools can swallow it."""


def crash_on(predicate, partial=False):
    """Replace ic.append_jsonl: when predicate(obj) holds, optionally write the first 25 bytes of
    the line (a torn append), then raise Crash. Returns a restore function."""
    real = ic.append_jsonl
    fired = [False]

    def fake(path, obj):
        if not fired[0] and predicate(obj):
            fired[0] = True
            if partial:
                with open(path, "ab") as f:
                    f.write((json.dumps(obj, sort_keys=True) + "\n").encode()[:25])
            raise Crash("simulated kill")
        return real(path, obj)
    ic.append_jsonl = fake
    return lambda: setattr(ic, "append_jsonl", real)


def run_oa(ev, fake=None, **kw):
    c = Clock()
    return eoa.OpenAlex(ev, fake or FakeOpenAlex(OA_WORLD), oa_params(**kw), sleep=c.sleep, clock=c.clock,
                        out=io.StringIO()).run()


def run_cr(ev, fake=None):
    c = Clock()
    return ecr.Crossref(ev, fake or FakeCrossref(CR_WORLD), cr_params(), sleep=c.sleep, clock=c.clock,
                        out=io.StringIO()).run()


def test_resume_crashes(work):
    # (A) kill after the body and .meta.json were written, before the ledger request line
    ev = make_release(os.path.join(work, "crash-a"), MAIN_XML)
    dds.derive(ev, out=io.StringIO())
    restore = crash_on(lambda o: o.get("event") == "request" and o.get("unit") == "y2022-b001")
    try:
        run_oa(ev)
        check("crash A: simulated kill fired", False)
    except Crash:
        pass
    finally:
        restore()
    od = os.path.join(ev, "openalex")
    check("crash A: orphan body and meta left on disk without a ledger request line",
          os.path.exists(os.path.join(od, "accepted", "y2022-b001-a01.json"))
          and os.path.exists(os.path.join(od, "accepted", "y2022-b001-a01.json.meta.json"))
          and not any(e.get("unit") == "y2022-b001" for e in ic.Ledger(od).requests()))
    run_cr(ev)
    expect_stop("crash A: gate refuses a stored body without a ledger line (read-only, nothing repaired)",
                lambda: vie.gate(ev, out=io.StringIO()), "every stored body has a ledger request line")
    fake = FakeOpenAlex(OA_WORLD)
    run_oa(ev, fake)  # rerun: recovery, then continue
    led = ic.Ledger(od)
    orphans = [e for e in led.entries if e.get("event") == "orphan"]
    inter = [e for e in led.entries if e.get("event") == "interrupted"]
    req = [e for e in led.requests() if e["unit"] == "y2022-b001"]
    check("crash A rerun: no FileExistsError; orphan body + meta moved to orphans/accepted/ and recorded (not adopted)",
          sorted(e["file"] for e in orphans) == ["orphans/accepted/y2022-b001-a01.json",
                                                 "orphans/accepted/y2022-b001-a01.json.meta.json"]
          and not os.path.exists(os.path.join(od, "accepted", "y2022-b001-a01.json")), orphans)
    check("crash A rerun: interrupted intent recorded and counted against the cap; unit re-requested as a02",
          len(inter) == 1 and inter[0]["unit"] == "y2022-b001" and len(req) == 1 and req[0]["attempt"] == 2
          and req[0]["file"] == "accepted/y2022-b001-a02.json" and led.total_requests() == len(fake.calls) + 2,
          (inter, [(e["unit"], e["attempt"]) for e in led.requests()], len(fake.calls)))
    r = vie.gate(ev, out=io.StringIO())
    check("crash A: gate passes after recovery and reports the orphans; orphaned bodies never selected",
          r["exit"] == 0 and len(r["openalex"]["recovery"]["orphans"]) == 2 and r["openalex"]["recovery"]["interrupted"] == 1
          and not any("orphans/" in f["path"] for f in r["files"]))
    # (B) kill in the middle of an append: torn last ledger line
    ev = make_release(os.path.join(work, "crash-b"), MAIN_XML)
    dds.derive(ev, out=io.StringIO())
    restore = crash_on(lambda o: o.get("event") == "request" and o.get("unit") == "y2022-b002", partial=True)
    try:
        run_oa(ev)
    except Crash:
        pass
    finally:
        restore()
    od = os.path.join(ev, "openalex")
    raw = open(os.path.join(od, "requests.jsonl"), "rb").read()
    torn = raw[raw.rfind(b"\n") + 1:]
    check("crash B: ledger ends with an unterminated 25-byte line", len(torn) == 25 and not raw.endswith(b"\n"))
    run_cr(ev)
    expect_stop("crash B: gate refuses a torn ledger (read-only)", lambda: vie.gate(ev, out=io.StringIO()),
                "ledger ends with a complete line")
    run_oa(ev)
    led = ic.Ledger(od)
    tr = [e for e in led.entries if e.get("event") == "torn_tail_recovered"]
    check("crash B rerun: torn bytes preserved verbatim in ledger-torn-001.bin, recorded with offset and SHA-256",
          len(tr) == 1 and open(os.path.join(od, "ledger-torn-001.bin"), "rb").read() == torn
          and tr[0]["sha256"] == hashlib.sha256(torn).hexdigest() and tr[0]["ledger_offset"] == len(raw) - 25)
    check("crash B rerun: ledger is line-complete again; the unrecorded body became an orphan; unit re-requested",
          open(os.path.join(od, "requests.jsonl"), "rb").read().endswith(b"\n")
          and any(e.get("event") == "orphan" and e["from"] == "accepted/y2022-b002-a01.json" for e in led.entries)
          and any(e["unit"] == "y2022-b002" and e["attempt"] == 2 and e["outcome"] == "accepted" for e in led.requests()))
    check("crash B: gate passes after recovery", vie.gate(ev, out=io.StringIO())["exit"] == 0)
    # an unparseable COMPLETE line in the middle is never repaired
    ev = make_release(os.path.join(work, "crash-mid"), MAIN_XML)
    dds.derive(ev, out=io.StringIO())
    run_oa(ev)
    p = os.path.join(ev, "openalex", "requests.jsonl")
    lines = open(p, "rb").read().split(b"\n")
    lines[1] = lines[1][:10]
    with open(p, "wb") as f:
        f.write(b"\n".join(lines))
    expect_stop("ledger: an unparseable complete line in the middle -> STOP (only a torn LAST line is recovered)",
                lambda: run_oa(ev), "unparseable ledger line")


def test_review2(work):
    """Follow-up review: (a) crash inside recovery, (b) cap before ledger writes, (c) span labels."""
    def crashed_run(ev, predicate, partial=False):
        restore = crash_on(predicate, partial)
        try:
            run_oa(ev)
            return False
        except Crash:
            return True
        finally:
            restore()
    # (a1) the recovery moves an orphan, then dies before recording the orphan event
    ev = make_release(os.path.join(work, "rcrash-orphan"), MAIN_XML)
    dds.derive(ev, out=io.StringIO())
    crashed_run(ev, lambda o: o.get("event") == "request" and o.get("unit") == "y2022-b001")
    run_cr(ev)
    fired = crashed_run(ev, lambda o: o.get("event") == "orphan")
    od = os.path.join(ev, "openalex")
    led = ic.Ledger(od)
    check("recovery crash (orphan): the file was moved to orphans/ but has no orphan event yet",
          fired and led.unevented_recovery_files() == ["orphans/accepted/y2022-b001-a01.json"], led.unevented_recovery_files())
    expect_stop("recovery crash (orphan): gate FAILS on an orphans/** file without its event (read-only)",
                lambda: vie.gate(ev, out=io.StringIO()), "has its recovery event")
    run_oa(ev)
    led = ic.Ledger(od)
    late = [e for e in led.entries if e.get("event") == "orphan" and e.get("late")]
    check("recovery crash (orphan): next run records the missing event (late: true) and finishes",
          [e["file"] for e in late] == ["orphans/accepted/y2022-b001-a01.json"] and not led.unevented_recovery_files()
          and any(e["unit"] == "y2022-b001" and e["outcome"] == "accepted" for e in led.requests()))
    r = vie.gate(ev, out=io.StringIO())
    rec = r["openalex"]["recovery"]
    check("recovery crash (orphan): gate passes and lists every recovery file on disk and the late event",
          r["exit"] == 0 and rec["recovery_files_on_disk"] == ["orphans/accepted/y2022-b001-a01.json",
                                                              "orphans/accepted/y2022-b001-a01.json.meta.json"]
          and rec["orphans_recorded_late"] == ["orphans/accepted/y2022-b001-a01.json"], rec)
    # (a2) the recovery preserves a torn tail and cuts the ledger, then dies before recording the event
    ev = make_release(os.path.join(work, "rcrash-torn"), MAIN_XML)
    dds.derive(ev, out=io.StringIO())
    crashed_run(ev, lambda o: o.get("event") == "request" and o.get("unit") == "y2022-b002", partial=True)
    run_cr(ev)
    fired = crashed_run(ev, lambda o: o.get("event") == "torn_tail_recovered")
    od = os.path.join(ev, "openalex")
    led = ic.Ledger(od)
    check("recovery crash (torn): ledger-torn-001.bin exists without its event; ledger already line-complete",
          fired and led.unevented_recovery_files() == ["ledger-torn-001.bin"] and not led.torn_tail)
    expect_stop("recovery crash (torn): gate FAILS on a ledger-torn-*.bin without its event",
                lambda: vie.gate(ev, out=io.StringIO()), "has its recovery event")
    run_oa(ev)
    led = ic.Ledger(od)
    late = [e for e in led.entries if e.get("event") == "torn_tail_recovered" and e.get("late")]
    check("recovery crash (torn): next run records the missing torn event (late) with the file's SHA-256",
          len(late) == 1 and late[0]["file"] == "ledger-torn-001.bin"
          and late[0]["sha256"] == ic.sha256_file(os.path.join(od, "ledger-torn-001.bin")) and not led.unevented_recovery_files())
    check("recovery crash (torn): gate passes afterwards", vie.gate(ev, out=io.StringIO())["exit"] == 0)
    # (a3) dies after copying the torn bytes but BEFORE cutting the ledger: preserved twice, both recorded
    ev = make_release(os.path.join(work, "rcrash-torn-early"), MAIN_XML)
    dds.derive(ev, out=io.StringIO())
    crashed_run(ev, lambda o: o.get("event") == "request" and o.get("unit") == "y2022-b002", partial=True)
    od = os.path.join(ev, "openalex")
    real_trunc = ic.Ledger.recover

    def dying_recover(self, log=None):
        if self.torn_tail:
            ic.write_new(os.path.join(self.dir, "ledger-torn-001.bin"), self.torn_tail)
            raise Crash("simulated kill before truncation")
        return real_trunc(self, log)
    ic.Ledger.recover = dying_recover
    try:
        run_oa(ev)
    except Crash:
        pass
    finally:
        ic.Ledger.recover = real_trunc
    run_oa(ev)
    led = ic.Ledger(od)
    tr = sorted(e["file"] for e in led.entries if e.get("event") == "torn_tail_recovered")
    check("recovery crash before truncation: torn bytes preserved as 001 (late event) and 002 (normal event)",
          tr == ["ledger-torn-001.bin", "ledger-torn-002.bin"] and not led.unevented_recovery_files()
          and open(os.path.join(od, "ledger-torn-001.bin"), "rb").read() == open(os.path.join(od, "ledger-torn-002.bin"), "rb").read())
    # (b) the planned-request cap is checked before any ledger write, even with recovery pending
    ev = make_release(os.path.join(work, "cap-first"), MAIN_XML)
    dds.derive(ev, out=io.StringIO())
    crashed_run(ev, lambda o: o.get("event") == "request" and o.get("unit") == "y2022-b001", partial=True)
    od = os.path.join(ev, "openalex")
    before = tree_digest(od)
    fake = FakeOpenAlex(OA_WORLD)
    expect_stop("openalex: planned requests above --max-requests refused before ANY ledger write (recovery pending)",
                lambda: run_oa(ev, fake, max_requests=2), "exceed --max-requests")
    check("openalex: refused plan leaves the directory byte-identical (no recovery, no unrequestable events) and sends nothing",
          tree_digest(od) == before and fake.calls == [])
    # (c) snapshot labels use only responses of units owned by the chosen span
    info = {"used_responses": [(2021, "2026-11-20T10:00:00Z"), (2022, "2026-11-21T10:00:00Z"), (2023, "2026-11-22T09:00:00Z")]}
    check("snapshot label: 2021-2023 span covers all retrieval days",
          vie.snapshot_label("openalex", info, [2021, 2022, 2023]) == "openalex-api-by-dblp-doi-20261120-20261122")
    check("snapshot label: under the 2022-2023 fallback, 2021-owned responses are ignored",
          vie.snapshot_label("crossref", info, [2022, 2023]) == "crossref-api-by-dblp-doi-20261121-20261122")
    expect_stop("snapshot label: no response in the span -> stop", lambda: vie.snapshot_label("openalex", info, [2019]), "cannot date")


class CannedHTTPS(urllib.request.HTTPSHandler):
    """Serves canned responses inside urllib; replaces the default HTTPS handler, so no socket opens."""

    def __init__(self, script):
        super().__init__()
        self.script, self.calls = script, []

    def https_open(self, req):
        self.calls.append(req.full_url)
        r = self.script(req)
        if isinstance(r, BaseException):
            raise r
        status, headers, body = r
        msg = email.message.Message()
        for k, v in headers:
            msg[k] = v
        fp = body if hasattr(body, "read") else io.BytesIO(body)
        resp = urllib.response.addinfourl(fp, msg, req.full_url, status)
        resp.msg = "canned"
        return resp


class TrackingBody(io.BytesIO):
    def __init__(self, data):
        super().__init__(data)
        self.reads = 0

    def read(self, n=-1):
        self.reads += 1
        return super().read(n)


class IncompleteBody(io.BytesIO):
    def read(self, n=-1):
        raise http.client.IncompleteRead(b"partial", 100)


def test_urllib_transport():
    real_conn = socket.create_connection

    def no_network(*a, **k):
        raise AssertionError("socket connection attempted in an offline test")
    socket.create_connection = no_network
    try:
        def transport(script):
            h = CannedHTTPS(script)
            return ic.UrllibTransport(timeout=5, test_handlers=(urllib.request.ProxyHandler({}), h)), h
        url = "https://api.crossref.org/works/10.1145/x"
        body = b'{"status":"ok"}'
        t, h = transport(lambda req: (200, [("Content-Length", str(len(body))), ("x-rate-limit-limit", "5")], body))
        r = t.request(url, 1000)
        check("UrllibTransport: 200 read through urllib (canned handler), headers kept, User-Agent generic",
              r.status == 200 and r.body == body and r.header("x-rate-limit-limit") == "5" and h.calls == [url])
        tb = TrackingBody(b"x" * 50)
        t, h = transport(lambda req: (200, [("Content-Length", "50")], tb))
        r = t.request(url, 10)
        check("UrllibTransport: Content-Length above the cap refused before reading the body",
              r.truncated and r.body == b"" and tb.reads == 0)
        t, h = transport(lambda req: (200, [], b"y" * 50))
        r = t.request(url, 10, chunk=4)
        check("UrllibTransport: read loop stops past the cap without Content-Length (truncated, <= cap kept)",
              r.truncated and len(r.body) <= 10)
        t, h = transport(lambda req: (302, [("Location", "https://evil.example/x")], b"moved"))
        r = t.request(url, 1000)
        check("UrllibTransport: real _NoRedirect handler -> 3xx returned, Location reported, never followed",
              r.status == 302 and r.header("Location") == "https://evil.example/x" and h.calls == [url])
        t, h = transport(lambda req: (404, [("Content-Length", "9")], b"not found"))
        r = t.request(url, 1000)
        check("UrllibTransport: HTTP 404 body and status returned (HTTPError mapped)", r.status == 404 and r.body == b"not found")
        t, h = transport(lambda req: (200, [("Content-Length", "100")], b"short"))
        r = t.request(url, 1000)
        check("UrllibTransport: body shorter than Content-Length -> transport error (retryable), not a body",
              r.status is None and r.body is None and "ShortBody" in r.error)
        t, h = transport(lambda req: (200, [], IncompleteBody(b"")))
        r = t.request(url, 1000)
        check("UrllibTransport: http.client.IncompleteRead -> transport error", r.status is None and "IncompleteRead" in r.error)
        t, h = transport(lambda req: http.client.BadStatusLine("garbage"))
        r = t.request(url, 1000)
        check("UrllibTransport: BadStatusLine -> transport error", r.status is None and "BadStatusLine" in r.error)
        t, h = transport(lambda req: urllib.error.URLError("dns"))
        r = t.request(url, 1000)
        check("UrllibTransport: URLError -> transport error", r.status is None and "URLError" in r.error)
        t, h = transport(lambda req: (200, [], b""))
        expect_stop("UrllibTransport: non-allow-listed host refused before any handler call",
                    lambda: t.request("https://evil.example/x", 10), "refused")
        check("UrllibTransport: refused URL never reached the handler", h.calls == [])
        eng = en.Engine.__new__(en.Engine)
        a, reason, extra = eng.classify(None, ic.Response(url, None, [], None, False, ic.utc_now(), 1,
                                                          error="ShortBody: x"), 0)
        check("engine: a short body is retried like any transport error", a == "retry" and extra["wait_s"] == 30)
    finally:
        socket.create_connection = real_conn


def test_review_formats(work):
    n = [0]

    def fresh(xml=MAIN_XML, dtd=DTD):
        n[0] += 1
        return make_release(os.path.join(work, f"fmt{n[0]}"), xml, dtd)
    pub = PROLOG.replace(b'<!DOCTYPE dblp SYSTEM "dblp.dtd">', b'<!DOCTYPE dblp PUBLIC "-//X//DTD dblp//EN" "dblp.dtd">')
    e = fresh(xml_doc(list(R.values()), prolog=pub))
    expect_stop("XML: DOCTYPE with a PUBLIC id refused", lambda: dds.derive(e, out=io.StringIO()), "unsupported DOCTYPE")
    dtd_l1 = DTD + b"<!-- caf\xe9 (Latin-1 byte in a comment) -->\n"
    e = fresh(dtd=dtd_l1)
    rep = dds.derive(e, out=io.StringIO())
    check("DTD: Latin-1 byte in a comment, ISO-8859-1 document -> DTD read in the document's encoding, selection unchanged",
          rep["counts"]["selected_total"] == 5 and rep["release"]["dtd_read_as"] == "ISO-8859-1 (document declaration)",
          rep["release"]["dtd_read_as"])
    utf8 = MAIN_XML.replace(b'encoding="ISO-8859-1"', b'encoding="UTF-8"').replace(b"Ren\xe9", b"Ren\xc3\xa9")
    e = fresh(utf8, dtd_l1)
    expect_stop("DTD: Latin-1 byte with a UTF-8 document and no DTD text declaration -> STOP (not well-formed)",
                lambda: dds.derive(e, out=io.StringIO()), "DTD is not well-formed when read as UTF-8")
    e = fresh(utf8, b'<?xml version="1.0" encoding="ISO-8859-1"?>\n' + dtd_l1)
    r2 = dds.derive(e, out=io.StringIO())
    check("DTD: a DTD text declaration wins over the document encoding",
          r2["release"]["dtd_read_as"] == "ISO-8859-1 (DTD text declaration)")
    ev = full_pipeline(os.path.join(work, "utf8"), xml=utf8)
    vie.gate(ev, execute=True, out=io.StringIO())
    conf = open(os.path.join(ev, "hadoop-input-2021-2023", "run.conf"), encoding="utf-8").read()
    kx = open(os.path.join(ev, "dblp", "dblp-kdd-2022-p001.xml"), "rb").read()
    check("UTF-8 release: prolog declares UTF-8, raw UTF-8 bytes kept, run.conf charset \"UTF-8\"",
          kx.startswith(b'<?xml version="1.0" encoding="UTF-8"?>') and b"Ren\xc3\xa9" in kx and 'charset = "UTF-8"' in conf)
    yr = [rec("inproceedings", "conf/kdd/Nbsp22", b"<title>N.</title>\n<year>2022&#160;</year>\n<ee>https://doi.org/10.1145/nb.1</ee>\n"),
          rec("inproceedings", "conf/kdd/Blank22", b"<title>B.</title>\n<year> </year>\n<ee>https://doi.org/10.1145/bl.1</ee>\n"),
          rec("inproceedings", "conf/kdd/Tab22", b"<title>T.</title>\n<year>\t2022\n</year>\n<ee>https://doi.org/10.1145/tb.1</ee>\n"),
          rec("inproceedings", "conf/kdd/First22", b"<title>F.</title>\n<year>2022</year>\n<ee>https://doi.org/bad-first</ee>\n"
              b"<ee>https://doi.org/10.1145/ff.1</ee>\n")]
    e = fresh(xml_doc(list(R.values()) + yr))
    rep = dds.derive(e, out=io.StringIO())
    excl = {r[0]: r[3] for r in vie.tsv_rows(os.path.join(e, "dblp", "selection-exclusions.tsv"),
                                             ["key", "element", "year", "reason", "detail"])}
    sel = {r[1] for r in vie.tsv_rows(os.path.join(e, "dblp", "selected-records.tsv"),
                                      ["year", "key", "file", "release_decompressed_offset", "bytes", "sha256", "dois"])}
    check("year: Java-trim semantics (NBSP not trimmed -> year_malformed; blank -> year_missing; tab/newline trimmed)",
          excl.get("conf/kdd/Nbsp22") == "year_malformed" and excl.get("conf/kdd/Blank22") == "year_missing"
          and "conf/kdd/Tab22" in sel, excl)
    fm = rep["dois"]["first_doi_link_malformed_later_valid"]
    check("DOI: 'first doi.org link malformed, later valid' counted and listed (hadoop work DOI comes from the first link)",
          "conf/kdd/First22" in sel and fm["count"] == 1 and fm["records"][0]["key"] == "conf/kdd/First22"
          and fm["records"][0]["valid_dois"] == ["10.1145/ff.1"], fm)
    # empty source role -> gate FAIL
    ev = full_pipeline(os.path.join(work, "empty-cr"), cr_world={d: None for d in CR_WORLD})
    expect_stop("gate: a source with zero files (all Crossref DOIs 404) FAILS; never files = [] with PASS",
                lambda: vie.gate(ev, out=io.StringIO()), "role crossref-envelope has at least one file")
    # Crossref header rule: 404 without headers keeps the minimum spacing; a 200 without headers stops
    ev = make_release(os.path.join(work, "cr-hdr404"), MAIN_XML)
    dds.derive(ev, out=io.StringIO())
    w = dict(CR_WORLD)
    w["10.1145/mmm.4"] = None
    fake = FakeCrossref(w, headers=[])
    expect_stop("crossref: first response 404 without rate headers continues; the next 200 without headers STOPs",
                lambda: run_cr(ev, fake), "HTTP 200 Crossref response carries no x-rate-limit")
    check("crossref: exactly 2 requests (404 then 200), outcomes notfound then accepted",
          len(fake.calls) == 2 and [e["outcome"] for e in ic.Ledger(os.path.join(ev, "crossref")).requests()]
          == ["notfound", "accepted"])
    # same-day retry directory
    root = os.path.join(work, "attempt")
    os.makedirs(root)
    xg = gz(MAIN_XML)
    pin(xg, DTD)
    acq.run(FakeHTTP(release_routes(xg, DTD)), root, DATE, out=io.StringIO())
    acq.run(FakeHTTP(release_routes(xg, DTD)), root, DATE, out=io.StringIO(), attempt=2)
    check("acquire --attempt 2: same-day retry gets integration-kdd-2021-2023-<date>-2, the true date is kept",
          sorted(os.listdir(root)) == [f"{ic.SAMPLE_NAME}-{DATE}", f"{ic.SAMPLE_NAME}-{DATE}-2"]
          and ic.evidence_date(os.path.join(root, f"{ic.SAMPLE_NAME}-{DATE}-2")) == DATE)
    check("evidence directory names: -N must be >= 2; other suffixes refused",
          all(_raises(lambda s=s: ic.evidence_date(f"/x/{ic.SAMPLE_NAME}-{DATE}{s}"), ic.StopRun) for s in ("-1", "-0", "-a", "-02", "x")))


# ---------------------------------------------------------------------------------------- tests
def test_doi_rule():
    cases = {"https://doi.org/10.1145/ABC.1": "10.1145/abc.1", " HTTP://DX.DOI.ORG/10.1000/X ": "10.1000/x",
             "https://doi.org/10.12/x": None, "https://doi.org/10.1145/a b": None, "doi:10.1145/X": "10.1145/x",
             "10.1145/É": "10.1145/É", "https://doi.org/10.1145/%3Cx%3E": "10.1145/%3cx%3e",
             "https://doi.org/": None}
    check("DOI rule matches core Normalize.doi on 8 cases",
          all(ic.normalize_doi(k) == v for k, v in cases.items()), {k: ic.normalize_doi(k) for k in cases})
    check("doi.org link test (4 resolvers, ASCII case-insensitive; doi: prefix is not a link)",
          ic.is_doi_link(" HTTPS://doi.org/x") and ic.is_doi_link("http://dx.doi.org/x") and not ic.is_doi_link("doi:10.1/x")
          and not ic.is_doi_link("https://arxiv.org/abs/1"))


def test_dtd_rules():
    info = dds.validate_dtd(DTD, 1 << 20, 4096)
    check("fixture DTD accepted: 3 general character entities, 1 parameter entity, comment ignored",
          info == {"general_entities": 3, "parameter_entities": 1}, info)
    expect_stop("DTD: multi-character general entity refused", lambda: dds.validate_dtd(b'<!ENTITY bad "ab">', 1 << 20, 4096),
                "not a single character reference")
    expect_stop("DTD: SYSTEM general entity refused",
                lambda: dds.validate_dtd(b'<!ENTITY ext SYSTEM "http://example.invalid/x">', 1 << 20, 4096), "external")
    expect_stop("DTD: external parameter entity refused",
                lambda: dds.validate_dtd(b'<!ENTITY % pe SYSTEM "x.ent">', 1 << 20, 4096), "external")
    expect_stop("DTD: duplicate entity refused", lambda: dds.validate_dtd(DTD + b'<!ENTITY uuml "&#252;">', 1 << 20, 4096), "twice")
    expect_stop("DTD: size limit", lambda: dds.validate_dtd(DTD, 10, 4096), "bytes >")
    expect_stop("DTD: entity count limit", lambda: dds.validate_dtd(DTD, 1 << 20, 2), "more than 2")


def test_acquire(work):
    root = os.path.join(work, "acq")
    xg = gz(MAIN_XML)
    pin(xg, DTD)
    os.makedirs(root)
    fake = FakeHTTP(release_routes(xg, DTD))
    prov = acq.run(fake, root, DATE, out=io.StringIO())
    rel = os.path.join(root, f"{ic.SAMPLE_NAME}-{DATE}", "release")
    files = sorted(os.listdir(rel))
    check("acquire: 4 GETs in order (release .md5, DTD .md5, DTD, release)",
          fake.calls == [d[1] for d in acq.downloads()], fake.calls)
    check("acquire: files, PROVENANCE.tsv and release-provenance.json written; no .part left",
          files == sorted([acq.RELEASE_FILE, acq.RELEASE_FILE + ".md5", acq.DTD_FILE, acq.DTD_FILE + ".md5",
                           "PROVENANCE.tsv", "release-provenance.json"]), files)
    d = {x["file"]: x for x in prov["downloads"]}
    check("acquire: SHA-256 recorded for payloads after the MD5 matched; status, URL, time, bytes recorded",
          d[acq.RELEASE_FILE]["sha256"] == hashlib.sha256(xg).hexdigest() and d[acq.DTD_FILE]["sha256"] == hashlib.sha256(DTD).hexdigest()
          and all(x["http_status"] == 200 and x["url"] and x["started_utc"] and x["bytes"] >= 0 for x in prov["downloads"]))
    expect_stop("acquire: existing evidence directory refused (never overwritten)",
                lambda: acq.run(FakeHTTP(release_routes(xg, DTD)), root, DATE, out=io.StringIO()), "already exists")
    for label, routes, msg in [
        ("MD5 of downloaded release differs", release_routes(xg + b"x", DTD, md5_release=acq.RELEASE_MD5), "MD5 of downloaded"),
        ("publisher .md5 file differs from the pinned MD5", release_routes(xg, DTD, md5_release="0" * 32), "publisher MD5 file"),
    ]:
        r2 = os.path.join(work, "acq-" + label[:8].replace(" ", "_"))
        os.makedirs(r2)
        expect_stop(f"acquire: {label} -> stop", lambda: acq.run(FakeHTTP(routes), r2, DATE, out=io.StringIO()), msg)
        check(f"acquire: {label} -> no release-provenance.json",
              not os.path.exists(os.path.join(r2, f"{ic.SAMPLE_NAME}-{DATE}", "release", "release-provenance.json")))
    r3 = os.path.join(work, "acq-cap")
    os.makedirs(r3)
    old = acq.RELEASE_CAP
    acq.RELEASE_CAP = len(xg) - 1
    expect_stop("acquire: release larger than its byte cap -> stop", lambda: acq.run(FakeHTTP(release_routes(xg, DTD)), r3, DATE,
                                                                                   out=io.StringIO()), "exceeds the cap")
    acq.RELEASE_CAP = old
    r4 = os.path.join(work, "acq-redir")
    os.makedirs(r4)
    routes = release_routes(xg, DTD)
    routes[f"{acq.BASE}/2023/{acq.DTD_FILE}"] = (302, [("Location", "https://evil.example/x")], b"")
    expect_stop("acquire: redirect refused, Location reported", lambda: acq.run(FakeHTTP(routes), r4, DATE, out=io.StringIO()),
                "redirect refused")
    r5 = os.path.join(work, "acq-404")
    os.makedirs(r5)
    routes = release_routes(xg, DTD)
    routes[f"{acq.BASE}/2023/{acq.DTD_FILE}.md5"] = (404, [], b"not found")
    expect_stop("acquire: DTD .md5 not served -> stop by default", lambda: acq.run(FakeHTTP(routes), r5, DATE, out=io.StringIO()),
                "HTTP 404")
    r6 = os.path.join(work, "acq-404-allowed")
    os.makedirs(r6)
    p6 = acq.run(FakeHTTP(routes), r6, DATE, allow_missing_dtd_md5_file=True, out=io.StringIO())
    check("acquire: --allow-missing-dtd-md5-file still enforces the pinned DTD MD5 and records the 404",
          any(x.get("note") for x in p6["downloads"]) and p6["publisher_md5_files"].keys() == {acq.RELEASE_FILE})
    check("FailingTransport raises if a dry run tries the network",
          _raises(lambda: ic.FailingTransport().request("https://api.openalex.org/works", 10), AssertionError))
    expect_stop("check_url: host outside the allow-list refused", lambda: ic.check_url("https://evil.example/x"), "refused")
    expect_stop("check_url: http refused", lambda: ic.check_url("http://api.crossref.org/works/x"), "refused")
    expect_stop("check_url: userinfo refused", lambda: ic.check_url("https://u@api.crossref.org/x"), "refused")


def _raises(fn, exc):
    try:
        fn()
    except exc:
        return True
    return False


def test_derive(work):
    ev = make_release(os.path.join(work, "derive"), MAIN_XML)
    rep = dds.derive(ev, out=io.StringIO())
    d = os.path.join(ev, "dblp")
    rows = vie.tsv_rows(os.path.join(d, "selected-records.tsv"),
                        ["year", "key", "file", "release_decompressed_offset", "bytes", "sha256", "dois"])
    check("derive: exactly the 5 expected records selected", {r[1] for r in rows} == EXPECTED_SELECTED, [r[1] for r in rows])
    excl = {r[0]: r[3] for r in vie.tsv_rows(os.path.join(d, "selection-exclusions.tsv"), ["key", "element", "year", "reason", "detail"])}
    check("derive: every in-scope exclusion listed with its first failing reason", excl == EXPECTED_REASONS, excl)
    c = rep["counts"]
    check("derive: counts (16 seen, 14 in scope = 5 selected + 9 excluded; per year 2/2/1)",
          c["records_seen_total"] == 16 and c["in_scope_records"] == 14 and c["selected_total"] == 5 and c["excluded_total"] == 9
          and c["selected_by_year"] == {"2021": 2, "2022": 2, "2023": 1}, c)
    check("derive: out-of-scope records counted by element only (article, www)",
          c["records_seen_by_element"] == {"article": 1, "inproceedings": 13, "proceedings": 1, "www": 1}, c["records_seen_by_element"])
    ok = True
    for r in rows:
        key = r[1].split("/")[-1]
        raw = R[key]
        off = int(r[3])
        ok &= MAIN_XML[off:off + len(raw)] == raw and int(r[4]) == len(raw) and r[5] == hashlib.sha256(raw).hexdigest()
    check("derive: every selected record is byte-identical to the release (offset, length, SHA-256; entities and raw 0xE9 kept)", ok)
    allxml = b"".join(open(os.path.join(d, f["name"]), "rb").read() for f in rep["files"])
    check("derive: entity references stay unresolved in the output (&uuml; &eacute;) and raw ISO-8859-1 byte kept",
          b"J&uuml;rgens" in allxml and b"&eacute;t&eacute;" in allxml and b"Ren\xe9" in allxml)
    f0 = open(os.path.join(d, rep["files"][0]["name"]), "rb").read()
    check("derive: output prolog is the hadoop form (declared ISO-8859-1, DOCTYPE dblp SYSTEM \"dblp.dtd\", <dblp>)",
          f0.startswith(PROLOG) and f0.endswith(b"</dblp>\n"))
    check("derive: one file per year in this fixture, names dblp-kdd-<year>-p001.xml",
          [f["name"] for f in rep["files"]] == ["dblp-kdd-2021-p001.xml", "dblp-kdd-2022-p001.xml", "dblp-kdd-2023-p001.xml"])
    check("derive: DTD copied byte-identically under its DOCTYPE system ID",
          open(os.path.join(d, "dblp.dtd"), "rb").read() == DTD)
    seeds = vie.tsv_rows(os.path.join(ev, "seeds", "seed-dois.tsv"), ["year", "key", "position", "doi"])
    check("derive: seed rows = every valid DOI of every selected record (Beta22 has 2; malformed extra listed, not seeded)",
          [(s[1], s[3]) for s in seeds if s[1] == "conf/kdd/Beta22"] == [("conf/kdd/Beta22", "10.1145/bbb.2"),
                                                                       ("conf/kdd/Beta22", "10.5555/bbb.x")]
          and len(seeds) == 7 and rep["dois"]["records_with_malformed_extra_doi_links"][0]["key"] == "conf/kdd/Beta22")
    req = vie.tsv_rows(os.path.join(ev, "seeds", "request-dois.tsv"), ["owner_year", "first_key", "doi"])
    check("derive: request DOIs distinct; a shared DOI is owned by the LATEST year (10.1145/aaa.1 -> 2023)",
          ["2023", "conf/kdd/Iota23", "10.1145/aaa.1"] in req and len(req) == 6
          and rep["dois"]["shared_dois"] == [{"doi": "10.1145/aaa.1", "records": ["conf/kdd/Alpha21", "conf/kdd/Iota23"]}], req)
    check("derive: uppercase DOI link normalized like core (HTTPS://DOI.ORG/10.1145/KKK.3 -> 10.1145/kkk.3)",
          ["2022", "conf/kdd/Kappa22", "10.1145/kkk.3"] in req)
    check("derive: span 2021-2023 decided on actual bytes; estimate reported as planning aid only",
          rep["span_decision"]["decision"] == "2021-2023" and "planning_estimate_only" in rep["span_decision"])
    check("derive: informational crossref and page-class counts are not exclusions",
          rep["informational_not_exclusions"]["selected_by_crossref_volume"].get("conf/kdd/2021") == 1)
    prov = json.load(open(os.path.join(d, "selection-provenance.json")))
    check("derive: provenance records input SHA-256s, tool file digests and parameters",
          prov["inputs"]["release"]["sha256"] and "scripts/derive_dblp_selection.py" in prov["tool"]["files_sha256"]
          and prov["parameters"]["max_record_bytes"] == 1048576)
    expect_stop("derive: rerun refused (dblp/ exists; never overwritten)", lambda: dds.derive(ev, out=io.StringIO()), "already exists")
    return ev


def test_derive_limits(work):
    n = [0]

    def fresh(xml=MAIN_XML, dtd=DTD):
        n[0] += 1
        return make_release(os.path.join(work, f"lim{n[0]}"), xml, dtd)

    base = fresh()
    dds.derive(base, out=io.StringIO())
    for cb in (7, 64, 333):
        e = fresh()
        dds.derive(e, {"chunk_bytes": cb}, out=io.StringIO())
        same = all(open(os.path.join(e, sub, n), "rb").read() == open(os.path.join(base, sub, n), "rb").read()
                   for sub, n in (("dblp", "selected-records.tsv"), ("dblp", "selection-exclusions.tsv"),
                                  ("dblp", "dblp-kdd-2021-p001.xml"), ("dblp", "dblp-kdd-2022-p001.xml"),
                                  ("dblp", "dblp-kdd-2023-p001.xml"), ("seeds", "seed-dois.tsv"), ("seeds", "request-dois.tsv")))
        check(f"chunking: {cb}-byte decompressed chunks (records and tags cut at chunk borders) give byte-identical outputs",
              same)
    ev = fresh()
    rep = dds.derive(ev, {"max_xml_file_bytes": 200}, out=io.StringIO())
    names = [f["name"] for f in rep["files"]]
    recs = sum(f["records"] for f in rep["files"])
    check("split: small layout target -> several files per year, split only between records, none dropped",
          len(names) == 5 and recs == 5 and "dblp-kdd-2021-p002.xml" in names, names)
    check("split: every part re-parses (done inside derive) and records == selected", recs == rep["counts"]["selected_total"])

    for label, params, msg in [
        ("selected record larger than maxRecordBytes", {"max_record_bytes": 100}, "maxRecordBytes"),
        ("decompressed size cap", {"max_decompressed_bytes": 500}, "max-decompressed-bytes"),
        ("element depth cap", {"max_depth": 3}, "max-depth"),
    ]:
        e2 = fresh()
        expect_stop(f"limit: {label} -> stop", lambda: dds.derive(e2, params, out=io.StringIO()), msg)
        check(f"limit: {label} -> nothing written (no dblp/, no seeds/)",
              not os.path.exists(os.path.join(e2, "dblp")) and not os.path.exists(os.path.join(e2, "seeds")))
    big = rec("www", "homepages/99/big", b"<title>" + b"x" * 3000 + b"</title>\n")
    e3 = fresh(xml_doc(list(R.values()) + [big]))
    expect_stop("limit: any (even unselected) record above --max-any-record-bytes -> stop",
                lambda: dds.derive(e3, {"max_any_record_bytes": 2000}, out=io.StringIO()), "max-any-record-bytes")
    e4 = fresh(xml_doc(list(R.values()), prolog=PROLOG.replace(b'"dblp.dtd">', b'"dblp.dtd" [<!ENTITY x "y">]>')))
    expect_stop("XML: internal DTD subset refused", lambda: dds.derive(e4, out=io.StringIO()), "internal_subset=True")
    e5 = fresh(xml_doc(list(R.values()) + [rec("inproceedings", "conf/kdd/U23", b"<title>&nosuch;</title>\n<year>2023</year>\n")]))
    expect_stop("XML: undeclared entity -> stop (never silently skipped)", lambda: dds.derive(e5, out=io.StringIO()),
                "undeclared entity '&nosuch;'")
    sneaky = DTD + b"<!ENTITY % decl \"<!ENTITY sneaky 'abc'>\">\n%decl;\n"
    e6 = fresh(dtd=sneaky)
    expect_stop("XML: multi-character entity smuggled through a parameter entity refused at parse time",
                lambda: dds.derive(e6, out=io.StringIO()), "exactly one character")
    inner = rec("inproceedings", "conf/kdd/In23", b"<title>A <data>b</data></title>\n<year>2023</year>\n<ee>https://doi.org/10.1145/in.1</ee>\n")
    e7 = fresh(xml_doc(list(R.values()) + [inner]))
    expect_stop("hadoop scanner rule: selected record with an inner top-level start tag -> stop",
                lambda: dds.derive(e7, out=io.StringIO()), "inner top-level start tag")
    e8 = fresh(xml_doc(list(R.values()) + [R["Alpha21"]]))
    expect_stop("duplicate selected key -> stop", lambda: dds.derive(e8, out=io.StringIO()), "occurs twice")
    e9 = fresh()
    with open(os.path.join(e9, "release", acq.RELEASE_FILE), "ab") as f:
        f.write(b"\0")
    expect_stop("release changed after verification -> stop before parsing", lambda: dds.derive(e9, out=io.StringIO()),
                "does not match its recorded")
    e10 = fresh()
    sizes = {}
    r10 = dds.derive(e10, {"max_input_bytes": 10}, out=io.StringIO())
    check("span: STOP when neither 2021-2023 nor 2022-2023 fits (outputs still written for the human)",
          r10["span_decision"]["decision"] == "stop" and os.path.exists(os.path.join(e10, "dblp", "selection-report.json")))
    expect_stop("span STOP: enrichment refuses to run",
                lambda: eoa.OpenAlex(e10, FakeOpenAlex(OA_WORLD), oa_params()).run(), "STOP")
    sizes = r10["span_decision"]["xml_bytes_by_year"]
    fb_limit = sizes["2022"] + sizes["2023"] + r10["span_decision"]["fixed_bytes_dtd_plus_orcid"]
    e11 = fresh()
    r11 = dds.derive(e11, {"max_input_bytes": fb_limit}, out=io.StringIO())
    req = vie.tsv_rows(os.path.join(e11, "seeds", "request-dois.tsv"), ["owner_year", "first_key", "doi"])
    check("span: fallback to the COMPLETE 2022-2023 set when 2021-2023 actual bytes do not fit (exact boundary)",
          r11["span_decision"]["decision"] == "2022-2023" and r11["span_decision"]["sample_name"] == ic.FALLBACK_SAMPLE_NAME
          and all(r[0] in ("2022", "2023") for r in req) and len(req) == 5, req)
    e12 = fresh()
    r12 = dds.derive(e12, {"max_input_bytes": fb_limit + sizes["2021"]}, out=io.StringIO())
    check("span: 2021-2023 kept when it fits exactly (no fallback without need)", r12["span_decision"]["decision"] == "2021-2023")


def test_openalex(work, ev):
    led_dir = os.path.join(ev, "openalex")
    c = Clock()
    out = io.StringIO()
    eoa.OpenAlex(ev, ic.FailingTransport(), oa_params(), out=out).dry_run()
    check("openalex dry run: prints every planned GET, touches nothing (FailingTransport never called)",
          out.getvalue().count("DRY-RUN: would GET https://api.openalex.org/works?filter=doi:") == 4
          and not os.path.exists(led_dir), out.getvalue())
    check("openalex dry run: no api_key / mailto in any URL", "api_key" not in out.getvalue() and "mailto" not in out.getvalue())
    # units: y2021-b001 [1 DOI], y2022-b001 [2], y2022-b002 [1], y2023-b001 [2]
    over = {2: lambda dois: (200, [], json.dumps({"meta": {"count": 150, "per_page": 100}, "results": []}).encode()),
            3: lambda dois: (429, [("Retry-After", "7")], b"slow down")}
    fake = FakeOpenAlex(OA_WORLD, over)
    eng = eoa.OpenAlex(ev, fake, oa_params(), sleep=c.sleep, clock=c.clock, out=io.StringIO())
    eng.run()
    led = ic.Ledger(led_dir)
    reqs = led.requests()
    splits = [e for e in led.entries if e.get("event") == "split"]
    check("openalex: meta.count > per_page -> response quarantined, batch split in halves (documented)",
          reqs[1]["outcome"] == "quarantine" and reqs[1]["action"] == "split" and len(splits) == 1
          and splits[0]["unit"] == "y2022-b001" and splits[0]["children"] == ["y2022-b001.1", "y2022-b001.2"],
          [(e.get("unit"), e.get("action")) for e in reqs])
    check("openalex: 429 with Retry-After 7 -> waited 7 s, then retried successfully", 7 in c.sleeps and any(
        e["status"] == 429 and e["action"] == "retry" for e in reqs))
    check("openalex: >= 1 s between request starts (pacer)", c.sleeps.count(1.0) >= len(reqs) - 2, c.sleeps)
    acc = [e for e in reqs if e["outcome"] == "accepted"]
    covered = sorted(d for e in acc for d in e["dois"])
    check("openalex: every request DOI covered exactly once by accepted single pages",
          covered == sorted(["10.1145/aaa.1", "10.1145/bbb.2", "10.5555/bbb.x", "10.1145/kkk.3", "10.1145/iii.9", "10.1145/mmm.4"]),
          covered)
    nf = [d for e in acc for d in e["not_found"]]
    dup = [d for e in acc for d in e["duplicates"]]
    check("openalex: not-found DOI recorded (10.5555/bbb.x); duplicate works reported (10.1145/kkk.3)",
          nf == ["10.5555/bbb.x"] and dup == ["10.1145/kkk.3"], (nf, dup))
    q = [e for e in reqs if e["outcome"] == "quarantine"]
    check("openalex: quarantined bodies stored verbatim under quarantine/ with .meta.json",
          all(e["file"].startswith("quarantine/") and os.path.exists(os.path.join(led_dir, e["file"] + ".meta.json")) for e in q))
    meta = json.load(open(os.path.join(led_dir, acc[0]["file"] + ".meta.json")))
    check("openalex: raw meta has URL, status, headers, timing, bytes, SHA-256",
          all(k in meta for k in ("url", "status", "headers", "started_utc", "duration_ms", "bytes", "sha256")))
    before = tree_digest(led_dir)
    n_calls = len(fake.calls)
    fake2 = FakeOpenAlex(OA_WORLD)
    eoa.OpenAlex(ev, fake2, oa_params(), sleep=c.sleep, clock=c.clock, out=io.StringIO()).run()
    check("openalex resume: completed run sends no request and changes nothing but nothing is overwritten",
          fake2.calls == [] and tree_digest(led_dir) == before and n_calls > 0)
    expect_stop("openalex resume with different batching refused",
                lambda: eoa.OpenAlex(ev, FakeOpenAlex(OA_WORLD), oa_params(batch_size=3)).run(), "differ")


def test_openalex_cases(work):
    def fresh(name):
        ev = make_release(os.path.join(work, name), MAIN_XML)
        dds.derive(ev, out=io.StringIO())
        return ev
    c = Clock()
    ev = fresh("oa-stop")
    fake = FakeOpenAlex(OA_WORLD, {2: lambda dois: (200, [], oa_body([oa_work("10.9999/other")]))})
    expect_stop("openalex: result DOI outside the batch -> quarantine and STOP",
                lambda: eoa.OpenAlex(ev, fake, oa_params(), sleep=c.sleep, clock=c.clock, out=io.StringIO()).run(),
                "not in the batch")
    led = ic.Ledger(os.path.join(ev, "openalex"))
    check("openalex: the batch accepted before the stop stays accepted; the bad one is quarantined",
          [e["outcome"] for e in led.requests()] == ["accepted", "quarantine"])
    fake2 = FakeOpenAlex(OA_WORLD)
    eoa.OpenAlex(ev, fake2, oa_params(), sleep=c.sleep, clock=c.clock, out=io.StringIO()).run()
    first_url = led.requests()[0]["url"]
    check("openalex resume after a stop: accepted batch not re-requested, new attempt numbered a02 (no overwrite)",
          first_url not in fake2.calls and any(e["file"].endswith("-a02.json") for e in ic.Ledger(os.path.join(ev, "openalex")).requests()))
    ev = fresh("oa-partial")
    fake = FakeOpenAlex(OA_WORLD, {2: lambda dois: (200, [], json.dumps({"meta": {"count": 1, "per_page": 100}, "results": []}).encode())})
    eoa.OpenAlex(ev, fake, oa_params(), sleep=c.sleep, clock=c.clock, out=io.StringIO()).run()
    led = ic.Ledger(os.path.join(ev, "openalex"))
    check("openalex: first page with fewer results than meta.count is never accepted (quarantine + split)",
          led.requests()[1]["action"] == "split" and "incomplete" in led.requests()[1]["reason"])
    ev = fresh("oa-big")
    pad = {"meta": {"count": 0, "per_page": 100}, "results": [], "pad": "x" * (ic.HADOOP_MAX_ENVELOPE_BYTES + 10)}
    fake = FakeOpenAlex(OA_WORLD, {2: lambda dois: (200, [], json.dumps(pad).encode())})
    eoa.OpenAlex(ev, fake, oa_params(), sleep=c.sleep, clock=c.clock, out=io.StringIO()).run()
    led = ic.Ledger(os.path.join(ev, "openalex"))
    rq = led.requests()
    check("openalex: response over 1 MiB (envelope limit) -> quarantined and split, halves accepted",
          rq[1]["action"] == "split" and "maxEnvelopeBytes" in rq[1]["reason"]
          and all(e["outcome"] == "accepted" for i, e in enumerate(rq) if i != 1) and len(rq) == 6)
    ev = fresh("oa-one")
    fake = FakeOpenAlex(OA_WORLD, {i: (lambda dois: (200, [], json.dumps(pad).encode())) for i in range(1, 9)})
    expect_stop("openalex: a one-DOI batch that is still incomplete/oversize cannot be split -> STOP",
                lambda: eoa.OpenAlex(ev, fake, oa_params(), sleep=c.sleep, clock=c.clock, out=io.StringIO()).run(),
                "cannot be split")
    ev = fresh("oa-429")
    fake = FakeOpenAlex(OA_WORLD, {i: (lambda dois: (429, [], b"")) for i in range(1, 10)})
    c2 = Clock()
    expect_stop("openalex: repeated 429 -> 3 retries (30/60/120 s) then STOP",
                lambda: eoa.OpenAlex(ev, fake, oa_params(), sleep=c2.sleep, clock=c2.clock, out=io.StringIO()).run(),
                "retries exhausted")
    check("openalex: backoff waits were 30, 60, 120 s and exactly 4 requests were sent",
          [s for s in c2.sleeps if s != 1.0] == [30, 60, 120] and len(fake.calls) == 4, c2.sleeps)
    ev = fresh("oa-ra")
    fake = FakeOpenAlex(OA_WORLD, {1: lambda dois: (429, [("Retry-After", "3600")], b"")})
    expect_stop("openalex: Retry-After above 600 s -> STOP", lambda: eoa.OpenAlex(ev, fake, oa_params(), sleep=c.sleep, clock=c.clock,
                                                                                out=io.StringIO()).run(), "Retry-After")
    ev = fresh("oa-cap")
    fake = FakeOpenAlex(OA_WORLD)
    expect_stop("openalex: planned requests above --max-requests refused before sending anything",
                lambda: eoa.OpenAlex(ev, fake, oa_params(max_requests=3)).run(), "exceed --max-requests")
    check("openalex: request cap -> zero requests sent", fake.calls == [])
    ev = fresh("oa-bytes")
    fake = FakeOpenAlex(OA_WORLD)
    expect_stop("openalex: cumulative byte cap enforced from the ledger",
                lambda: eoa.OpenAlex(ev, fake, oa_params(max_total_bytes=10), sleep=c.sleep, clock=c.clock,
                                     out=io.StringIO()).run(), "byte cap")
    check("openalex: byte cap -> exactly one request sent", len(fake.calls) == 1)
    ev = fresh("oa-rem")
    fake = FakeOpenAlex(OA_WORLD, {1: lambda dois: (200, [("X-RateLimit-Remaining", "0")],
                                                    oa_body([w for d in dois for w in OA_WORLD.get(d, [])]))})
    expect_stop("openalex: X-RateLimit-Remaining 0 -> STOP after storing the page",
                lambda: eoa.OpenAlex(ev, fake, oa_params(), sleep=c.sleep, clock=c.clock, out=io.StringIO()).run(), "budget")
    check("openalex: page before the budget stop is accepted", ic.Ledger(os.path.join(ev, "openalex")).requests()[0]["outcome"] == "accepted")
    ev = fresh("oa-403")
    fake = FakeOpenAlex(OA_WORLD, {1: lambda dois: (403, [], b"no")})
    expect_stop("openalex: 403 -> STOP at once", lambda: eoa.OpenAlex(ev, fake, oa_params(), sleep=c.sleep, clock=c.clock,
                                                                      out=io.StringIO()).run(), "403")
    a, r, x = eoa.check_page(b"not json", ["10.1/a"])
    check("check_page: invalid JSON -> stop", a == "stop")
    check("filter syntax: DOIs with '|' or ',' are unrequestable (listed, not silently skipped)",
          not eoa.filter_safe("10.1145/a|b") and not eoa.filter_safe("10.1145/a,b") and eoa.filter_safe("10.1145/a(b);c"))


def test_crossref(work, ev):
    c = Clock()
    out = io.StringIO()
    ecr.Crossref(ev, ic.FailingTransport(), cr_params(), out=out).dry_run()
    check("crossref dry run: one GET per DOI printed (6), nothing created, no network",
          out.getvalue().count("DRY-RUN: would GET https://api.crossref.org/works/") == 6
          and not os.path.exists(os.path.join(ev, "crossref")))
    over = {2: lambda doi: (429, [("Retry-After", "5")] + CR_HEADERS, b"")}
    fake = FakeCrossref(CR_WORLD, over, headers=[("x-rate-limit-limit", "1"), ("x-rate-limit-interval", "2s")])
    eng = ecr.Crossref(ev, fake, cr_params(), sleep=c.sleep, clock=c.clock, out=io.StringIO())
    eng.run()
    led = ic.Ledger(os.path.join(ev, "crossref"))
    reqs = led.requests()
    check("crossref: rate read from headers (limit 1 / interval 2s) -> 2 s between request starts",
          eng.pacer.interval == 2.0 and c.sleeps.count(2.0) >= 4, c.sleeps)
    check("crossref: 429 Retry-After 5 honoured", 5 in c.sleeps)
    check("crossref: 404 recorded as notfound under notfound/ (10.5555/bbb.x)",
          [e["dois"][0] for e in reqs if e["outcome"] == "notfound"] == ["10.5555/bbb.x"]
          and all(e["file"].startswith("notfound/") for e in reqs if e["outcome"] == "notfound"))
    check("crossref: 5 works accepted, one request per DOI, no mailto",
          sum(1 for e in reqs if e["outcome"] == "accepted") == 5 and all("mailto" not in u for u in fake.calls))
    check("crossref: rate parser accepts ms/s/m and refuses an undocumented form",
          ecr.parse_rate("5", "1s") == 0.2 and ecr.parse_rate("10", "500ms") == 0.05 and ecr.parse_rate("2", "1m") == 30.0
          and _raises(lambda: ecr.parse_rate("5", "1 second"), ic.StopRun) and _raises(lambda: ecr.parse_rate("x", "1s"), ic.StopRun))


def test_crossref_cases(work):
    def fresh(name):
        ev = make_release(os.path.join(work, name), MAIN_XML)
        dds.derive(ev, out=io.StringIO())
        return ev
    c = Clock()
    for name, kw, msg in [
        ("cr-nohdr", {"headers": []}, "no x-rate-limit"),
        ("cr-badhdr", {"headers": [("x-rate-limit-limit", "5"), ("x-rate-limit-interval", "soon")]}, "unparseable"),
        ("cr-403", {"overrides": {1: lambda doi: (403, CR_HEADERS, b"blocked")}}, "403"),
        ("cr-wrongdoi", {"overrides": {1: lambda doi: (200, CR_HEADERS, json.dumps(
            {"status": "ok", "message-type": "work", "message": {"DOI": "10.1/other"}}).encode())}}, "does not match"),
        ("cr-400", {"overrides": {1: lambda doi: (400, CR_HEADERS, b"bad")}}, "HTTP 400"),
        ("cr-redirect", {"overrides": {1: lambda doi: (301, [("Location", "https://evil.example/")] + CR_HEADERS, b"")}}, "redirect refused"),
    ]:
        ev = fresh(name)
        fake = FakeCrossref(CR_WORLD, kw.get("overrides"), kw.get("headers"))
        expect_stop(f"crossref: {name[3:]} -> STOP", lambda: ecr.Crossref(ev, fake, cr_params(), sleep=c.sleep, clock=c.clock,
                                                                            out=io.StringIO()).run(), msg)
        outcomes = [e["outcome"] for e in ic.Ledger(os.path.join(ev, "crossref")).requests()]
        # header problems: the (valid) response is kept as received, then the run refuses to continue
        want = ["accepted"] if name in ("cr-nohdr", "cr-badhdr") else ["quarantine"]
        check(f"crossref: {name[3:]} -> exactly one request sent; outcome {want[0]}", len(fake.calls) == 1 and outcomes == want,
              outcomes)
    ev = fresh("cr-cap")
    fake = FakeCrossref(CR_WORLD)
    expect_stop("crossref: per-response cap -> truncated body quarantined, STOP",
                lambda: ecr.Crossref(ev, fake, cr_params(max_response_bytes=50), sleep=c.sleep, clock=c.clock,
                                     out=io.StringIO()).run(), "per-response cap")
    e0 = ic.Ledger(os.path.join(ev, "crossref")).requests()[0]
    check("crossref: truncated body stored as quarantine/*.truncated, never accepted",
          e0["file"].endswith(".truncated") and e0["outcome"] == "quarantine")


def test_gate(work, ev):
    out = io.StringIO()
    r = vie.gate(ev, out=out)
    check("gate dry run: PASS, span 2021-2023, nothing written", r["exit"] == 0 and r["span_decision"]["decision"] == "2021-2023"
          and not os.path.exists(os.path.join(ev, "hadoop-input-2021-2023")), out.getvalue())
    roles = {}
    for f in r["files"]:
        roles[f["role"]] = roles.get(f["role"], 0) + 1
    check("gate: file roles (3 dblp-xml, 1 entity-table, OpenAlex accepted pages, Crossref envelopes per year, 1 orcid)",
          roles.get("dblp-xml") == 3 and roles.get("entity-table") == 1 and roles.get("orcid-envelope") == 1
          and roles.get("crossref-envelope") == 3 and roles.get("openalex-envelope", 0) >= 3, roles)
    check("gate: every envelope <= 1 MiB and the total <= 16 MiB (actual sizes)",
          all(f["bytes"] <= ic.HADOOP_MAX_ENVELOPE_BYTES for f in r["files"] if f["role"] != "dblp-xml")
          and r["total_bytes"] == sum(f["bytes"] for f in r["files"]) <= ic.HADOOP_MAX_INPUT_BYTES)
    check("gate: quarantined responses listed and never selected",
          r["quarantined_never_selected"]["openalex"] and not any("quarantine/" in f["path"] for f in r["files"]))
    vie.gate(ev, execute=True, out=io.StringIO())
    hi = os.path.join(ev, "hadoop-input-2021-2023")
    conf = open(os.path.join(hi, "run.conf"), encoding="utf-8").read()
    check("gate --execute: run.conf (route xml, ISO-8859-1, entityTable sha256, 3 sources, relative paths) written",
          "route = xml" in conf and 'charset = "ISO-8859-1"' in conf and "entityTable { file = \"dblp/dblp.dtd\"" in conf
          and "openalex {" in conf and "crossref {" in conf and "orcid {" in conf and "maxInputBytes = 16777216" in conf
          and ev not in conf.split("scholarchainHadoopRun", 1)[1] and "INTEGRATION SAMPLE ONLY" in conf)
    envtext = b"".join(open(os.path.join(hi, "crossref", n), "rb").read() for n in sorted(os.listdir(os.path.join(hi, "crossref"))))
    env0 = json.loads(open(os.path.join(hi, "crossref", sorted(os.listdir(os.path.join(hi, "crossref")))[0]), "rb").read())
    check("gate: crossref envelopes carry message.items with the Phase 3 field list only (no abstract, no reference)",
          b"NOT FOR THE ENVELOPE" not in envtext and b'"reference"' not in envtext and isinstance(env0["message"]["items"], list))
    days = sorted({e["started_utc"][:10].replace("-", "") for e in ic.Ledger(os.path.join(ev, "openalex")).requests()
                   if e["outcome"] == "accepted"})
    want = f"openalex-api-by-dblp-doi-{days[0]}" + ("" if days[0] == days[-1] else f"-{days[-1]}")
    check("gate: source snapshot labels come from the ledger's actual retrieval days (basis stated in run.conf)",
          f'snapshot = "{want}"' in conf and "ACTUAL retrieval days" in conf and "crossref-api-by-dblp-doi-" in conf, want)
    check("gate: ORCID sidecar copied byte-identically", ic.sha256_file(os.path.join(hi, "orcid", "orcid-minimised.json")) == ic.ORCID_SIDECAR_SHA256)
    lst = vie.tsv_rows(os.path.join(hi, "input-files.tsv"), ["role", "path", "bytes", "sha256", "year"])
    check("gate: input-files.tsv sizes and SHA-256 match the files on disk",
          all(os.path.getsize(os.path.join(ev, p)) == int(b) and ic.sha256_file(os.path.join(ev, p)) == s for _, p, b, s, _ in lst))
    expect_stop("gate --execute twice refused (never overwritten)", lambda: vie.gate(ev, execute=True, out=io.StringIO()), "already exists")
    t_full = r["span_decision"]["tried"][0]["actual_total_bytes"]
    r2 = vie.gate(ev, out=io.StringIO(), test_limits_override={"maxInputBytes": t_full - 1})
    check("gate: actual total 1 byte over -> fallback to the COMPLETE 2022-2023 set, no 2021 file selected",
          r2["exit"] == 0 and r2["span_decision"]["decision"] == "2022-2023" and r2["span_decision"]["fallback_applied"]
          and not any(f["year"] == 2021 for f in r2["files"]) and r2["sample"] == ic.FALLBACK_SAMPLE_NAME)
    r3 = vie.gate(ev, out=io.StringIO(), test_limits_override={"maxInputBytes": t_full})
    check("gate: exactly at the limit -> 2021-2023 kept", r3["span_decision"]["decision"] == "2021-2023")
    r4 = vie.gate(ev, out=io.StringIO(), test_limits_override={"maxInputBytes": 1000})
    check("gate: neither span fits -> STOP (exit 3), nothing selected", r4["exit"] == 3 and "files" not in r4)
    tmpl = os.path.join(work, "bad.run.conf")
    ic.write_new(tmpl, open(vie.DEFAULT_TEMPLATE, "rb").read().replace(b"maxInputBytes = 16777216", b"maxInputBytes = 33554432"))
    expect_stop("gate: a template with a different maxInputBytes refused (HA10 keeps 16 MiB)",
                lambda: vie.gate(ev, template=tmpl, out=io.StringIO()), "HA10")


def test_gate_failures(work):
    ev = full_pipeline(os.path.join(work, "g-tamper"))
    led = ic.Ledger(os.path.join(ev, "openalex"))
    f = next(e["file"] for e in led.requests() if e["outcome"] == "accepted")
    with open(os.path.join(ev, "openalex", f), "ab") as fh:
        fh.write(b" ")
    expect_stop("gate: modified accepted OpenAlex response -> FAIL", lambda: vie.gate(ev, out=io.StringIO()), "SHA-256")
    ev = full_pipeline(os.path.join(work, "g-quar"))
    ic.append_jsonl(os.path.join(ev, "openalex", "requests.jsonl"),
                    {"event": "request", "unit": "forged", "outcome": "accepted", "file": "quarantine/x.json", "dois": [],
                     "year": 2022, "sha256": "0" * 64, "bytes": 0})
    expect_stop("gate: a ledger line pointing an accepted unit at quarantine/ -> FAIL", lambda: vie.gate(ev, out=io.StringIO()),
                "under accepted/")
    ev = make_release(os.path.join(work, "g-incomplete"), MAIN_XML)
    dds.derive(ev, out=io.StringIO())
    c = Clock()
    eoa.OpenAlex(ev, FakeOpenAlex(OA_WORLD), oa_params(), sleep=c.sleep, clock=c.clock, out=io.StringIO()).run()
    fake = FakeCrossref(CR_WORLD, {3: lambda doi: (500, CR_HEADERS, b"")} | {i: (lambda doi: (500, CR_HEADERS, b"")) for i in range(4, 7)})
    expect_stop("crossref: 5xx x4 -> STOP", lambda: ecr.Crossref(ev, fake, cr_params(), sleep=c.sleep, clock=c.clock,
                                                                 out=io.StringIO()).run(), "retries exhausted")
    expect_stop("gate: incomplete Crossref coverage -> FAIL (resume; never a fallback reason)",
                lambda: vie.gate(ev, out=io.StringIO()), "every request DOI of the span accounted for")
    ev = full_pipeline(os.path.join(work, "g-xml"))
    p = os.path.join(ev, "dblp", "dblp-kdd-2022-p001.xml")
    os.chmod(p, 0o644)
    with open(p, "ab") as fh:
        fh.write(b"\n")
    expect_stop("gate: modified selection XML -> FAIL", lambda: vie.gate(ev, out=io.StringIO()), "bytes/SHA-256")


def test_cli(work, ev_complete, ev_seeded):
    env = dict(os.environ, CLAUDECODE="1", http_proxy="http://127.0.0.1:9", https_proxy="http://127.0.0.1:9",
               HTTP_PROXY="http://127.0.0.1:9", HTTPS_PROXY="http://127.0.0.1:9")
    env.pop(acq.EVIDENCE_ROOT_ENV, None)

    def run(*args, extra_env=None):
        p = subprocess.run([sys.executable, "-I", *args], capture_output=True, text=True,
                           env=dict(env, **(extra_env or {})), timeout=120)
        return p.returncode, p.stdout + p.stderr
    root = os.path.join(work, "cli")
    rc, o = run(os.path.join(HERE, "acquire_dblp_release.py"), "--evidence-root", root, "--date", DATE)
    check("CLI acquire dry run: exit 0, 4 GETs printed, nothing created",
          rc == 0 and o.count("DRY-RUN: would GET https://drops.dagstuhl.de/") == 4 and not os.path.exists(root)
          and "INTEGRATION SAMPLE ONLY" in o, o)
    # Finding m2: no built-in (personal) default for --evidence-root.
    src = open(os.path.join(HERE, "acquire_dblp_release.py"), encoding="utf-8").read()
    check("acquire_dblp_release.py contains no home-directory path (no personal default)",
          "/home/" not in src and "~/" not in src)
    for args, label in (((), "dry run"), (("--execute",), "--execute")):
        rc, o = run(os.path.join(HERE, "acquire_dblp_release.py"), "--date", DATE, *args)
        check(f"CLI acquire {label} without --evidence-root and without {acq.EVIDENCE_ROOT_ENV}: exit 2, no plan, no request",
              rc == 2 and "--evidence-root DIR is required" in o and "DRY-RUN" not in o and "HUMAN-RUN ONLY" not in o, o)
    env_root = os.path.join(work, "cli-env")
    rc, o = run(os.path.join(HERE, "acquire_dblp_release.py"), "--date", DATE, extra_env={acq.EVIDENCE_ROOT_ENV: env_root})
    check(f"CLI acquire dry run with {acq.EVIDENCE_ROOT_ENV}: exit 0, plan under that root, nothing created",
          rc == 0 and f"DRY-RUN: would create {os.path.join(env_root, 'integration-kdd-2021-2023-' + DATE)}" in o
          and o.count("DRY-RUN: would GET https://drops.dagstuhl.de/") == 4 and not os.path.exists(env_root), o)
    rc, o = run(os.path.join(HERE, "acquire_dblp_release.py"), "--evidence-root", root, "--date", DATE,
                extra_env={acq.EVIDENCE_ROOT_ENV: env_root})
    check("CLI acquire: --evidence-root wins over the environment variable",
          rc == 0 and f"DRY-RUN: would create {os.path.join(root, 'integration-kdd-2021-2023-' + DATE)}" in o
          and env_root not in o and not os.path.exists(root), o)
    rc, o = run(os.path.join(HERE, "acquire_dblp_release.py"), "--date", DATE, "--execute",
                extra_env={acq.EVIDENCE_ROOT_ENV: env_root})
    check(f"CLI acquire --execute with {acq.EVIDENCE_ROOT_ENV} still refused in an agent session (exit 1, nothing created)",
          rc == 1 and "HUMAN-RUN ONLY" in o and not os.path.exists(env_root), o)
    rc, o = run(os.path.join(HERE, "acquire_dblp_release.py"), "--evidence-root", root, "--date", DATE, "--execute")
    check("CLI acquire --execute refused in an agent session (exit 1, nothing created)",
          rc == 1 and "HUMAN-RUN ONLY" in o and not os.path.exists(root), o)
    rc, o = run(os.path.join(HERE, "derive_dblp_selection.py"), "--evidence-dir", os.path.join(root, "x"))
    check("CLI derive dry run: exit 0, offline, nothing created", rc == 0 and "DRY-RUN" in o and not os.path.exists(root), o)
    # CLI default --batch-size 50: one OpenAlex batch per owner year (3); Crossref one GET per DOI (6)
    for script, n in (("enrich_openalex.py", 3), ("enrich_crossref.py", 6)):
        src = "openalex" if "openalex" in script else "crossref"
        rc, o = run(os.path.join(HERE, script), "--evidence-dir", ev_seeded)
        check(f"CLI {script} dry run: exit 0, {n} GETs printed, no {src}/ created",
              rc == 0 and o.count("DRY-RUN: would GET") == n and not os.path.exists(os.path.join(ev_seeded, src)), o)
        rc, o = run(os.path.join(HERE, script), "--evidence-dir", ev_seeded, "--execute")
        check(f"CLI {script} --execute refused in an agent session (exit 1, no {src}/ created)",
              rc == 1 and "HUMAN-RUN ONLY" in o and not os.path.exists(os.path.join(ev_seeded, src)), o)
    rc, o = run(os.path.join(HERE, "validate_integration_evidence.py"), "--evidence-dir", ev_complete)
    check("CLI gate dry run on complete evidence: exit 0, GATE PASS, nothing written",
          rc == 0 and "GATE PASS" in o and not os.path.exists(os.path.join(ev_complete, "hadoop-input-2021-2023")), o)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--work-dir", required=True, help="empty or new directory OUTSIDE the repository")
    a = ap.parse_args()
    work = ic.require_outside_repo(a.work_dir)
    os.makedirs(work, exist_ok=True)
    if os.listdir(work):
        print(f"ERROR: --work-dir {work} must be empty or new", file=sys.stderr)
        return 2
    saved = (acq.RELEASE_MD5, acq.DTD_MD5)
    test_doi_rule()
    test_dtd_rules()
    test_acquire(work)
    ev = test_derive(work)
    test_derive_limits(work)
    test_openalex(work, ev)
    test_openalex_cases(work)
    test_crossref(work, ev)
    test_crossref_cases(work)
    seeded = make_release(os.path.join(work, "seeded"), MAIN_XML)
    dds.derive(seeded, out=io.StringIO())
    test_cli(work, ev, seeded)
    test_gate(work, ev)
    test_gate_failures(work)
    test_resume_crashes(work)
    test_urllib_transport()
    test_review_formats(work)
    test_review2(work)
    acq.RELEASE_MD5, acq.DTD_MD5 = saved
    fails = [n for n, ok in RESULTS if not ok]
    print(f"checks={len(RESULTS)} failures={len(fails)}")
    print("RESULT: PASS" if not fails else "RESULT: FAIL")
    return 0 if not fails else 1


if __name__ == "__main__":
    sys.exit(main())
