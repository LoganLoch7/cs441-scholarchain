"""Shared request engine for enrich_openalex.py and enrich_crossref.py (HA10). Standard library only.

Owner: dataset-engineer. One serial request at a time (concurrency 1), paced by a Pacer.

Per unit (OpenAlex: a DOI batch; Crossref: one DOI) the engine:
  1. checks the CUMULATIVE caps over the whole ledger (all runs): total requests, total bytes;
  2. waits for the pacer, sends one GET with the per-response byte cap;
  3. classifies the response (source-specific for 200/404; common rules otherwise):
       transport error (incl. http.client.HTTPException such as IncompleteRead, and a body shorter
       than its Content-Length), 5xx
                             -> retry after 30 s, 60 s, 120 s (at most 3 retries per unit and run), then STOP
       429                   -> retry after Retry-After (seconds or HTTP date; at most 600 s, else STOP);
                                without Retry-After 30/60/120 s; at most 3 retries, then STOP
       3xx                   -> STOP (redirects are never followed)
       403                   -> STOP at once (Crossref: "blocked")
       any other status      -> STOP
  4. stores every body verbatim (accepted/, notfound/ or quarantine/, never overwritten) with a
     .meta.json (URL, status, all response headers, start time, duration, bytes, SHA-256) and one
     line in the append-only requests.jsonl;
  5. on "split" (incomplete or oversize page) appends a split event with the two halves (first
     half = first ceil(n/2) DOIs in plan order) and queues them; a one-DOI unit cannot be split: STOP.
Resume: rerunning the same command first runs Ledger.recover() (torn last ledger line preserved in
ledger-torn-NNN.bin and cut back; bodies without a ledger line moved to orphans/ and recorded;
intents without a request line recorded as interrupted and counted against the cap), then re-reads
requests.jsonl, skips accepted units, follows recorded splits and continues. Attempt numbers come
from the ledger AND the files on disk, so no file is ever overwritten. A different seed file or
different batching parameters are refused.
Quarantined and orphaned bodies are kept as evidence and are never selected for ingestion.
Anomalies (unexpected DOI, wrong shape, unsplittable unit) STOP the whole run by design: the
default is fail-closed. There is no skip option; the human escalation route is in the run book.
"""
import collections
import os
import time

import integration_common as ic

BACKOFF = (30, 60, 120)
MAX_RETRIES = 3
MAX_RETRY_AFTER = 600


class Unit:
    def __init__(self, uid, year, dois):
        self.id = uid
        self.year = year
        self.dois = list(dois)


def read_request_dois(evidence_dir):
    """(span_years, rows[(owner_year, first_key, doi)], sha256 of request-dois.tsv)."""
    rp = os.path.join(evidence_dir, "dblp", "selection-report.json")
    sp = os.path.join(evidence_dir, "seeds", "request-dois.tsv")
    if not (os.path.isfile(rp) and os.path.isfile(sp)):
        raise ic.StopRun("dblp/selection-report.json or seeds/request-dois.tsv missing: run derive_dblp_selection.py --execute first")
    import json
    rep = json.load(open(rp, encoding="utf-8"))
    dec = rep["span_decision"]
    if dec["decision"] == "stop":
        raise ic.StopRun("the selection's span decision is STOP; nothing may be enriched (see selection-report.json)")
    rows = []
    with open(sp, encoding="utf-8") as f:
        header = f.readline().rstrip("\n").split("\t")
        if header != ["owner_year", "first_key", "doi"]:
            raise ic.StopRun(f"unexpected header in {sp}: {header}")
        for line in f:
            y, k, d = line.rstrip("\n").split("\t")
            if ic.normalize_doi(d) != d:
                raise ic.StopRun(f"{sp}: {d!r} is not a normalized DOI")
            rows.append((int(y), k, d))
    years = set(dec["span_years"])
    if any(r[0] not in years for r in rows):
        raise ic.StopRun(f"{sp} contains owner years outside the span {sorted(years)}")
    return sorted(years), rows, ic.sha256_file(sp)


class Engine:
    source = None

    def __init__(self, evidence_dir, transport, params, sleep=time.sleep, clock=time.monotonic, out=None):
        import sys
        self.ev = os.path.abspath(evidence_dir)
        self.dir = os.path.join(self.ev, self.source)
        self.transport = transport
        self.p = params
        self.sleep = sleep
        self.pacer = ic.Pacer(params["interval"], clock=clock, sleep=sleep)
        self.out = out or sys.stdout
        self.span_years, self.rows, self.seed_sha = read_request_dois(self.ev)

    # --- subclass hooks
    def units(self):
        raise NotImplementedError

    def url(self, unit):
        raise NotImplementedError

    def classify_ok(self, unit, resp):
        """-> (action, reason, extra) for statuses the source handles itself (200, 404)."""
        raise NotImplementedError

    def after_response(self, resp):
        pass

    def plan_params(self):
        return {}

    # --- common
    def log(self, m):
        print(m, file=self.out)

    def dry_run(self):
        units = self.units()
        for u in units:
            self.log(f"DRY-RUN: would GET {self.url(u)}  (unit {u.id}, {len(u.dois)} DOI(s), cap {self.p['max_response_bytes']} bytes)")
        self.log(f"DRY-RUN: {len(units)} request(s) planned before any retry or split; caps: total requests "
                 f"{self.p['max_requests']}, total bytes {self.p['max_total_bytes']}, per response "
                 f"{self.p['max_response_bytes']}; pacing >= {self.p['interval']} s between request starts")
        if len(units) > self.p["max_requests"]:
            self.log("DRY-RUN: the plan already exceeds --max-requests; --execute would refuse")
        self.log("DRY-RUN: no network access performed.")
        return units

    def classify(self, unit, resp, retries):
        s = resp.status
        if s is None:
            return self._retry(retries, None, "transport_error")
        if s == 429:
            ra = ic.parse_retry_after(resp.header("Retry-After"))
            if ra is not None and ra > MAX_RETRY_AFTER:
                return "stop", f"429 with Retry-After {ra}s > {MAX_RETRY_AFTER}s", {}
            return self._retry(retries, ra, "http_429")
        if 500 <= s <= 599:
            return self._retry(retries, None, f"http_{s}")
        if 300 <= s <= 399:
            return "stop", f"redirect refused (HTTP {s}, Location {resp.header('Location')!r})", {}
        if s == 403:
            return "stop", "HTTP 403 (blocked); stop and tell the human", {}
        return self.classify_ok(unit, resp)

    def _retry(self, retries, wait, reason):
        if retries >= MAX_RETRIES:
            return "stop", f"{reason}: {MAX_RETRIES} retries exhausted", {}
        return "retry", reason, {"wait_s": wait if wait is not None else BACKOFF[retries]}

    def check_plan(self, ledger, units):
        plan = {"event": "plan", "source": self.source, "request_dois_sha256": self.seed_sha,
                "span_years": self.span_years, "units": len(units), "params": self.plan_params(),
                "created_utc": ic.utc_now(), "scale_statement": ic.SCALE_STATEMENT}
        prior = [e for e in ledger.entries if e.get("event") == "plan"]
        if prior:
            p0 = prior[0]
            if (p0["request_dois_sha256"], p0["params"], p0["span_years"]) != (plan["request_dois_sha256"],
                                                                                plan["params"], plan["span_years"]):
                raise ic.StopRun("resume refused: seeds or batching parameters differ from the first run's plan")
        else:
            ledger.add(plan)

    def run(self):
        units = self.units()
        if len(units) > self.p["max_requests"]:
            raise ic.StopRun(f"{len(units)} planned requests exceed --max-requests {self.p['max_requests']}")
        ledger = ic.Ledger(self.dir)
        ledger.recover(log=self.log)
        self.check_plan(ledger, units)
        accepted = {e["unit"] for e in ledger.requests() if e["outcome"] in ("accepted", "notfound")}
        splits = {e["unit"]: e["children"] for e in ledger.entries if e.get("event") == "split"}
        by_id = {u.id: u for u in units}
        queue = collections.deque(units)
        done = 0
        while queue:
            u = queue.popleft()
            if u.id in accepted:
                continue
            if u.id in splits:
                kids = self.halves(u)
                if [k.id for k in kids] != splits[u.id]:
                    raise ic.StopRun(f"recorded split of {u.id} does not match the deterministic halves")
                for k in reversed(kids):
                    by_id[k.id] = k
                    queue.appendleft(k)
                continue
            retries = 0
            while True:
                if ledger.total_requests() >= self.p["max_requests"]:
                    raise ic.StopRun(f"cumulative request cap {self.p['max_requests']} reached (ledger); nothing more sent")
                if ledger.total_bytes() >= self.p["max_total_bytes"]:
                    raise ic.StopRun(f"cumulative byte cap {self.p['max_total_bytes']} reached (ledger); nothing more sent")
                self.pacer.wait()
                attempt = ledger.next_attempt(u.id)
                url = self.url(u)
                ledger.intent(u.id, attempt, url)  # recorded BEFORE the request is sent
                resp = self.transport.request(url, self.p["max_response_bytes"])
                action, reason, extra = self.classify(u, resp, retries)
                kind = {"accepted": "accepted", "notfound": "notfound"}.get(action, "quarantine")
                base = {"source": self.source, "year": u.year, "dois": u.dois, "action": action, "reason": reason}
                base.update(extra)
                ledger.store(kind, u.id, attempt, resp, base)
                if resp.status is not None:
                    self.after_response(resp)
                if action in ("accepted", "notfound"):
                    done += 1
                    self.log(f"{action.upper()} {u.id}: HTTP {resp.status}, {len(resp.body or b'')} bytes")
                    break
                if action == "retry":
                    retries += 1
                    self.log(f"RETRY {u.id}: {reason}; waiting {extra['wait_s']} s")
                    self.sleep(extra["wait_s"])
                    continue
                if action == "split":
                    if len(u.dois) < 2:
                        raise ic.StopRun(f"{u.id}: {reason}, and a one-DOI unit cannot be split; stopping")
                    kids = self.halves(u)
                    ledger.add({"event": "split", "unit": u.id, "children": [k.id for k in kids], "reason": reason,
                                "created_utc": ic.utc_now()})
                    for k in reversed(kids):
                        by_id[k.id] = k
                        queue.appendleft(k)
                    self.log(f"SPLIT {u.id} -> {[k.id for k in kids]}: {reason} (incomplete response quarantined)")
                    break
                raise ic.StopRun(f"{u.id}: {reason} (response quarantined; resume after review)")
        self.log(f"COMPLETE {self.source}: {done} unit(s) newly accepted in this run; ledger {ledger.path}")
        return ledger

    def halves(self, u):
        n = (len(u.dois) + 1) // 2
        return [Unit(u.id + ".1", u.year, u.dois[:n]), Unit(u.id + ".2", u.year, u.dois[n:])]


def common_params(a):
    return {"interval": a.interval, "max_requests": a.max_requests, "max_total_bytes": a.max_total_bytes,
            "max_response_bytes": a.max_response_bytes}
