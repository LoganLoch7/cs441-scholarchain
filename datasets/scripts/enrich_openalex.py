#!/usr/bin/env python3
"""Step 3a (HUMAN-RUN): OpenAlex works for the selection's DOI seeds, keyless, single-page DOI
batches. Owner: dataset-engineer. Standard library only. DRY-RUN BY DEFAULT.

INTEGRATION sample only, not the course's final scale.

    python3 -I datasets/scripts/enrich_openalex.py --evidence-dir DIR              # dry run: prints every GET
    python3 -I datasets/scripts/enrich_openalex.py --evidence-dir DIR --execute    # human terminal; resumable

Reads DIR/seeds/request-dois.tsv (span years from DIR/dblp/selection-report.json). Batches are cut
per owner year, in (owner_year, first_key, doi) order, at most --batch-size DOIs (default 50; the
documented maximum is 100 `|` values per filter). The order decides layout only, never membership.
Request (no api_key, no mailto, no cookies; generic User-Agent):
  GET https://api.openalex.org/works?filter=doi:<d1>|...|<dn>&per_page=100
      &select=id,doi,display_name,publication_year,type,ids,authorships,primary_location
(the select list is the Phase 3 list, so hadoop J02 needs no change). Keyless clients cannot
follow next_cursor (401), so a batch must be answered COMPLETELY by its first page:
  accepted only if  HTTP 200, valid JSON object with meta.count (int) and results (list),
                    meta.per_page (if present) == 100, meta.count <= 100, len(results) == meta.count,
                    every result has a doi whose normalized form is in the batch,
                    and the body is <= 1,048,576 bytes (hadoop maxEnvelopeBytes; the body is used
                    verbatim as an openalex-envelope input file).
  meta.count > 100, len(results) != meta.count, or a body over 1 MiB (or over the per-response
  cap): the response is QUARANTINED and the batch is split into two halves (documented,
  completeness-preserving; a one-DOI batch cannot be split: STOP). A result DOI outside the
  batch, a result without doi, invalid JSON or an unexpected shape: quarantine and STOP.
  Batch DOIs without a result are recorded as not found in OpenAlex (not re-queried). Two works
  for one DOI (different OpenAlex W ids) are kept and reported. Hadoop J02 (SourceNormalizeJob)
  groups by sourceRecordId, i.e. the OpenAlex W id, so both pass through as separate source works
  and are left to entity resolution's DOI identifier grouping; DUPLICATE_SOURCE_RECORD applies only
  to differing copies of the SAME W id.
DOIs containing '|' or ',' cannot be expressed in the filter syntax; they are recorded as
unrequestable and listed (none is silently skipped).
Limits: keyless 10 req/s and $0.10/day (about 1,000 list+filter calls) per the docs; this tool
uses >= 1 s between request starts (--interval, minimum 1.0), concurrency 1, and stops when an
X-RateLimit-Remaining header reads <= 0. Caps (cumulative over every run, from the ledger):
--max-requests 300, --max-total-bytes 134,217,728, --max-response-bytes 4,194,304.
Output under DIR/openalex/: requests.jsonl, accepted/, quarantine/ (see lib/enrichment.py).
"""
import argparse
import json
import os
import sys
import urllib.parse

sys.dont_write_bytecode = True  # never leave __pycache__ in the repository
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "lib"))
import enrichment as en  # noqa: E402
import integration_common as ic  # noqa: E402

SELECT = "id,doi,display_name,publication_year,type,ids,authorships,primary_location"
PER_PAGE = 100


def filter_safe(doi):
    return "|" not in doi and "," not in doi


def openalex_url(dois):
    vals = "|".join(urllib.parse.quote(d, safe="/;:()._-~") for d in dois)
    return f"https://api.openalex.org/works?filter=doi:{vals}&per_page={PER_PAGE}&select={SELECT}"


def check_page(body, dois, per_page=PER_PAGE, max_envelope=ic.HADOOP_MAX_ENVELOPE_BYTES, truncated=False):
    """(action, reason, extra) for a 200 body of the batch DOIS. Also used by the final gate."""
    if truncated:
        return "split", "body exceeds the per-response cap", {}
    if len(body) > max_envelope:
        return "split", f"body of {len(body)} bytes exceeds maxEnvelopeBytes {max_envelope}", {}
    try:
        j = json.loads(body.decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as e:
        return "stop", f"invalid JSON ({e})", {}
    if not isinstance(j, dict) or not isinstance(j.get("meta"), dict) or not isinstance(j.get("results"), list):
        return "stop", "unexpected shape (meta object and results list required)", {}
    meta = j["meta"]
    count = meta.get("count")
    if not isinstance(count, int) or isinstance(count, bool):
        return "stop", "meta.count missing or not an integer", {}
    if "per_page" in meta and meta["per_page"] != per_page:
        return "stop", f"meta.per_page {meta['per_page']!r} != requested {per_page}", {}
    if count > per_page:
        return "split", f"incomplete: meta.count {count} > per_page {per_page} (no keyless paging)", {}
    if len(j["results"]) != count:
        return "split", f"incomplete: {len(j['results'])} results but meta.count {count}", {}
    batch = set(dois)
    found = {}
    for r in j["results"]:
        raw = r.get("doi") if isinstance(r, dict) else None
        if not isinstance(raw, str):
            return "stop", "a result has no doi", {}
        d = ic.normalize_doi(raw)
        if d not in batch:
            return "stop", f"result DOI {raw!r} is not in the batch", {}
        found.setdefault(d, []).append(r.get("id"))
    not_found = [d for d in dois if d not in found]
    dups = {d: ids for d, ids in found.items() if len(ids) > 1}
    return "accepted", "complete single page", {"found": found, "not_found": not_found, "duplicates": dups,
                                                "meta_count": count}


class OpenAlex(en.Engine):
    source = "openalex"

    def plan_params(self):
        return {"batch_size": self.p["batch_size"], "per_page": PER_PAGE, "select": SELECT}

    def unrequestable(self):
        return [r for r in self.rows if not filter_safe(r[2])]

    def units(self):
        out = []
        for y in self.span_years:
            ds = [d for (oy, _, d) in self.rows if oy == y and filter_safe(d)]
            for i in range(0, len(ds), self.p["batch_size"]):
                out.append(en.Unit(f"y{y}-b{i // self.p['batch_size'] + 1:03d}", y, ds[i:i + self.p["batch_size"]]))
        return out

    def url(self, unit):
        return openalex_url(unit.dois)

    def classify_ok(self, unit, resp):
        if resp.status == 200:
            return check_page(resp.body, unit.dois, truncated=resp.truncated)
        return "stop", f"HTTP {resp.status}", {}

    def after_response(self, resp):
        rem = resp.header("X-RateLimit-Remaining")
        if rem is not None:
            try:
                if float(rem) <= 0:
                    raise ic.StopRun(f"X-RateLimit-Remaining is {rem}: budget exhausted; resume later")
            except ValueError:
                raise ic.StopRun(f"unparseable X-RateLimit-Remaining {rem!r}; refusing to continue")

    def run(self):
        # The planned-request cap is checked before ANY ledger write (as in Engine.run), so a refused
        # plan leaves the directory untouched. Recovery and unrequestable events send no request,
        # so the cumulative cap (checked before every request in Engine.run) does not apply to them:
        # they only record facts about what is already on disk or in the plan.
        n_units = len(self.units())
        if n_units > self.p["max_requests"]:
            raise ic.StopRun(f"{n_units} planned requests exceed --max-requests {self.p['max_requests']}")
        ledger = ic.Ledger(self.dir)
        ledger.recover(log=self.log)
        for (y, k, d) in self.unrequestable():
            if not any(e.get("event") == "unrequestable" and e.get("doi") == d for e in ledger.entries):
                ledger.add({"event": "unrequestable", "doi": d, "year": y, "first_key": k,
                            "reason": "DOI contains '|' or ',' (filter syntax)"})
        return super().run()


def build_parser():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--evidence-dir", required=True)
    ap.add_argument("--execute", action="store_true")
    ap.add_argument("--batch-size", type=int, default=50)
    ap.add_argument("--interval", type=float, default=1.0)
    ap.add_argument("--max-requests", type=int, default=300)
    ap.add_argument("--max-total-bytes", type=int, default=134217728)
    ap.add_argument("--max-response-bytes", type=int, default=4194304)
    return ap


def params_from(a):
    if not (1 <= a.batch_size <= 100):
        raise ic.StopRun("--batch-size must be 1..100 (documented maximum of '|' values per filter)")
    if a.interval < 1.0:
        raise ic.StopRun("--interval must be >= 1.0 s (conservative pacing)")
    if a.max_response_bytes < ic.HADOOP_MAX_ENVELOPE_BYTES:
        raise ic.StopRun("--max-response-bytes must be >= maxEnvelopeBytes")
    p = en.common_params(a)
    p["batch_size"] = a.batch_size
    return p


def main(argv=None):
    a = build_parser().parse_args(argv)
    print(ic.SCALE_STATEMENT)
    try:
        p = params_from(a)
        if not a.execute:
            eng = OpenAlex(a.evidence_dir, ic.FailingTransport(), p)
            for (y, k, d) in eng.unrequestable():
                print(f"DRY-RUN: unrequestable DOI (filter syntax) {d} ({y} {k})")
            eng.dry_run()
            return 0
        ic.require_human_session()
        ic.require_outside_repo(a.evidence_dir)
        OpenAlex(a.evidence_dir, ic.UrllibTransport(timeout=120), p).run()
    except ic.StopRun as e:
        print(f"STOP: {e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
