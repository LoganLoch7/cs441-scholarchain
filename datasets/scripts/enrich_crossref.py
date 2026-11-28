#!/usr/bin/env python3
"""Step 3b (HUMAN-RUN): Crossref works for the selection's DOI seeds, public pool, ONE request
per DOI. Owner: dataset-engineer. Standard library only. DRY-RUN BY DEFAULT.

INTEGRATION sample only, not the course's final scale.

    python3 -I datasets/scripts/enrich_crossref.py --evidence-dir DIR              # dry run: prints every GET
    python3 -I datasets/scripts/enrich_crossref.py --evidence-dir DIR --execute    # human terminal; resumable

Request (no mailto, no token, no cookies; generic User-Agent), one per DOI, serial (concurrency 1):
  GET https://api.crossref.org/works/<doi, percent-encoded except / ; : ( ) . _ - ~>
The multi-DOI filter's OR semantics are not documented, so no batch is used and there is no
batch-completeness ambiguity. The single-work route has no `select`; the raw body (which may
contain an abstract and reference lists) stays verbatim OUTSIDE Git, and the final gate builds the
hadoop crossref envelopes with the Phase 3 field list only (abstracts excluded).
  accepted   HTTP 200, JSON object, status "ok", message-type "work", message.DOI normalizes to
             the requested DOI, body within the per-response cap.
  notfound   HTTP 404 (DOI not registered with Crossref): recorded, not retried, not ingested.
  quarantine and STOP: any other 200 body (wrong DOI, wrong shape, invalid JSON, over the cap),
             400 or another 4xx, 3xx (redirects are never followed), 403 (blocked: tell the human).
  429 / 5xx / transport errors: retried as in lib/enrichment.py (Retry-After honoured), then STOP.
Rate: read at run time from x-rate-limit-limit and x-rate-limit-interval (unit not documented:
the interval must match <integer><unit> with unit ms, s or m, e.g. "1s"). Spacing between request
starts = max(--interval (>= 1.0 s), interval / limit). EVERY HTTP 200 response must carry both
headers (otherwise STOP after storing it). A 404, 429 or 5xx without them keeps the current spacing
(initially the conservative minimum of --interval). A present but unparseable value STOPs.
Caps (cumulative over every run, from the ledger): --max-requests 3,000 (planned requests above it
are refused before anything is sent), --max-total-bytes 268,435,456, --max-response-bytes 2,097,152.
Output under DIR/crossref/: requests.jsonl, accepted/, notfound/, quarantine/.
"""
import argparse
import json
import os
import re
import sys
import urllib.parse

sys.dont_write_bytecode = True  # never leave __pycache__ in the repository
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "lib"))
import enrichment as en  # noqa: E402
import integration_common as ic  # noqa: E402

INTERVAL_RE = re.compile(r"^\s*([0-9]+)\s*(ms|s|m)\s*$")
UNIT_SECONDS = {"ms": 0.001, "s": 1.0, "m": 60.0}


def crossref_url(doi):
    return "https://api.crossref.org/works/" + urllib.parse.quote(doi, safe="/;:()._-~")


def parse_rate(limit, interval):
    """Seconds per request from the two headers, or raise StopRun if either is unparseable."""
    if limit is None or not limit.strip().isdigit() or int(limit) < 1:
        raise ic.StopRun(f"unparseable x-rate-limit-limit {limit!r}; refusing to continue")
    m = INTERVAL_RE.match(interval or "")
    if not m:
        raise ic.StopRun(f"unparseable x-rate-limit-interval {interval!r} (expected <integer><ms|s|m>); refusing to continue")
    return int(m.group(1)) * UNIT_SECONDS[m.group(2)] / int(limit)


def check_work(body, doi, truncated=False):
    """(action, reason, extra) for a 200 body. Also used by the final gate."""
    if truncated:
        return "stop", "body exceeds the per-response cap", {}
    try:
        j = json.loads(body.decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as e:
        return "stop", f"invalid JSON ({e})", {}
    if not isinstance(j, dict) or j.get("status") != "ok" or j.get("message-type") != "work" \
            or not isinstance(j.get("message"), dict):
        return "stop", "unexpected shape (status ok, message-type work, message object required)", {}
    got = j["message"].get("DOI")
    if not isinstance(got, str) or ic.normalize_doi(got) != doi:
        return "stop", f"message.DOI {got!r} does not match the requested {doi}", {}
    return "accepted", "work for the requested DOI", {}


class Crossref(en.Engine):
    source = "crossref"

    def __init__(self, *a, **k):
        super().__init__(*a, **k)
        self.rate = None

    def plan_params(self):
        return {"route": "works/{doi}"}

    def units(self):
        out = []
        for y in self.span_years:
            ds = [d for (oy, _, d) in self.rows if oy == y]
            out.extend(en.Unit(f"y{y}-d{i:04d}", y, [d]) for i, d in enumerate(ds, 1))
        return out

    def url(self, unit):
        return crossref_url(unit.dois[0])

    def classify_ok(self, unit, resp):
        if resp.status == 200:
            return check_work(resp.body, unit.dois[0], truncated=resp.truncated)
        if resp.status == 404:
            return "notfound", "HTTP 404 (not registered with Crossref)", {}
        return "stop", f"HTTP {resp.status}", {}

    def after_response(self, resp):
        lim, itv = resp.header("x-rate-limit-limit"), resp.header("x-rate-limit-interval")
        if lim is None and itv is None:
            if resp.status == 200:
                raise ic.StopRun("an HTTP 200 Crossref response carries no x-rate-limit-* headers; refusing to continue")
            return  # 404/429/5xx without headers: keep the current (initially the minimum) spacing
        self.rate = parse_rate(lim, itv)
        self.pacer.interval = max(self.p["interval"], self.rate)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--evidence-dir", required=True)
    ap.add_argument("--execute", action="store_true")
    ap.add_argument("--interval", type=float, default=1.0)
    ap.add_argument("--max-requests", type=int, default=3000)
    ap.add_argument("--max-total-bytes", type=int, default=268435456)
    ap.add_argument("--max-response-bytes", type=int, default=2097152)
    a = ap.parse_args(argv)
    print(ic.SCALE_STATEMENT)
    try:
        if a.interval < 1.0:
            raise ic.StopRun("--interval must be >= 1.0 s")
        p = en.common_params(a)
        if not a.execute:
            Crossref(a.evidence_dir, ic.FailingTransport(), p).dry_run()
            return 0
        ic.require_human_session()
        ic.require_outside_repo(a.evidence_dir)
        Crossref(a.evidence_dir, ic.UrllibTransport(timeout=120), p).run()
    except ic.StopRun as e:
        print(f"STOP: {e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
