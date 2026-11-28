"""Shared helpers for the integration-kdd-2021-2023 acquisition tooling (HA10). Standard library only.

Owner: dataset-engineer. Imported by acquire_dblp_release.py, derive_dblp_selection.py,
enrich_openalex.py, enrich_crossref.py and validate_integration_evidence.py.

Safety contract (every importing tool):
  * DRY-RUN BY DEFAULT. Network access only with --execute, through UrllibTransport. Dry runs use
    FailingTransport, which raises if anything tries to send a request.
  * --execute of a NETWORK step is refused inside an agent session (CLAUDECODE /
    CLAUDE_CODE_ENTRYPOINT set): the human runs it in their own terminal.
  * Only the hosts in ALLOWED_HOSTS, https only, redirects never followed (a 3xx is an error).
  * Every response body is read with a byte cap; nothing is decompressed here.
  * No credentials, API keys, cookies or e-mail addresses are sent. The User-Agent is generic.
  * Files are created with exclusive create (open mode "xb"): nothing is ever overwritten.

This is an INTEGRATION sample, not the course's final scale.
"""
import datetime
import email.utils
import hashlib
import http.client
import json
import os
import re
import socket
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPTS_DIR = os.path.dirname(HERE)
DATASETS_DIR = os.path.dirname(SCRIPTS_DIR)
REPO_DIR = os.path.dirname(DATASETS_DIR)

TOOLING_VERSION = "integration-kdd-tooling-v1"
SAMPLE_NAME = "integration-kdd-2021-2023"
FALLBACK_SAMPLE_NAME = "integration-kdd-2022-2023"
SCALE_STATEMENT = ("INTEGRATION SAMPLE ONLY: not a scale rung (not size_10k / size_100k) and not the "
                   "course's final scale (>= 100,000 DBLP works, >= 1,000,000 edges).")

# Hadoop input limits kept by human decision HA10 (values of modules/hadoop/conf/kdd2023-sample.run.conf).
HADOOP_MAX_INPUT_BYTES = 16777216      # aggregate over every input file of a run (16 MiB)
HADOOP_MAX_ENVELOPE_BYTES = 1048576    # per SPARQL / *-envelope file (1 MiB); not applied to dblp-xml
HADOOP_MAX_RECORD_BYTES = 1048576      # per DBLP XML record (scanner maxRecordBytes)
HADOOP_MAX_PROLOG_BYTES = 65536        # per DBLP XML file prolog
HADOOP_MAX_DTD_BYTES = 1048576         # entity-table file
HADOOP_MAX_DTD_ENTITIES = 4096

USER_AGENT = "ScholarChain-course-project/0.1 (bounded metadata sample; dataset-engineer)"
ALLOWED_HOSTS = frozenset({"drops.dagstuhl.de", "api.openalex.org", "api.crossref.org"})

ORCID_SIDECAR_REL = "samples/orcid/orcid-minimised.json"
ORCID_SIDECAR_SHA256 = "efb123d125aa0fba2a021541a04bf942e60fb202ced6b73dd4513c397ddca5be"
ORCID_SIDECAR_BYTES = 11458


class StopRun(Exception):
    """A fail-closed stop. The message says why; the caller exits non-zero."""


# ---------------------------------------------------------------------------------------------
# time, hashing, files

def utc_now():
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def sha256_bytes(b):
    return hashlib.sha256(b).hexdigest()


def hash_file(path, algos=("sha256",), chunk=1 << 20):
    hs = {a: hashlib.new(a) for a in algos}
    n = 0
    with open(path, "rb") as f:
        while True:
            c = f.read(chunk)
            if not c:
                break
            n += len(c)
            for h in hs.values():
                h.update(c)
    out = {a: h.hexdigest() for a, h in hs.items()}
    out["bytes"] = n
    return out


def sha256_file(path):
    return hash_file(path)["sha256"]


def write_new(path, data):
    """Create PATH with DATA (bytes). Refuses an existing file (exclusive create); fsyncs."""
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "xb") as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())


def write_new_json(path, obj):
    write_new(path, (json.dumps(obj, indent=2, sort_keys=True, ensure_ascii=False) + "\n").encode("utf-8"))


def append_jsonl(path, obj):
    """Append one JSON line (append-only ledger). Earlier lines are never rewritten."""
    os.makedirs(os.path.dirname(path), exist_ok=True)
    line = json.dumps(obj, sort_keys=True, ensure_ascii=False) + "\n"
    with open(path, "ab") as f:
        f.write(line.encode("utf-8"))
        f.flush()
        os.fsync(f.fileno())


def read_jsonl(path):
    if not os.path.exists(path):
        return []
    out = []
    with open(path, encoding="utf-8") as f:
        for i, line in enumerate(f, 1):
            line = line.strip()
            if not line:
                continue
            try:
                out.append(json.loads(line))
            except ValueError as e:
                raise StopRun(f"{path}:{i}: unparseable ledger line ({e}); refusing to guess")
    return out


def tool_identity(*paths):
    """Tool version, Python/expat versions and the SHA-256 of each named tool file."""
    import pyexpat
    files = {}
    for p in paths:
        files[os.path.relpath(p, DATASETS_DIR)] = sha256_file(p)
    return {"tooling_version": TOOLING_VERSION, "python": sys.version.split()[0],
            "expat": pyexpat.EXPAT_VERSION, "files_sha256": files}


def require_outside_repo(path):
    """Refuse a destination that resolves inside the repository holding these scripts."""
    real = os.path.realpath(path)
    repo = os.path.realpath(REPO_DIR)
    if real == repo or real.startswith(repo + os.sep):
        raise StopRun(f"{path} resolves inside the repository ({repo}); evidence stays outside Git")
    return real


def require_human_session():
    if os.environ.get("CLAUDECODE") or os.environ.get("CLAUDE_CODE_ENTRYPOINT"):
        raise StopRun("this network step is HUMAN-RUN ONLY; refusing --execute inside an agent session")


EVIDENCE_DIR_RE = re.compile(r"^integration-kdd-2021-2023-(\d{8})(?:-([2-9]|[1-9][0-9]+))?$")


def evidence_dir_name(date, attempt=1):
    """integration-kdd-2021-2023-YYYYMMDD for the first attempt of a day, -YYYYMMDD-N (N >= 2) for
    later attempts on the same day, so a retry keeps the true date and never reuses a directory."""
    return f"{SAMPLE_NAME}-{date}" + ("" if attempt == 1 else f"-{attempt}")


def evidence_date(evidence_dir):
    m = EVIDENCE_DIR_RE.match(os.path.basename(os.path.normpath(evidence_dir)))
    if not m:
        raise StopRun(f"evidence directory name must be integration-kdd-2021-2023-YYYYMMDD[-N]: {evidence_dir}")
    return m.group(1)


# ---------------------------------------------------------------------------------------------
# DOI rule: the same as core Normalize.doi and hadoop DblpNormalizer.isDoiLink

DOI_RESOLVERS = ("https://doi.org/", "http://doi.org/", "https://dx.doi.org/", "http://dx.doi.org/")
_DOI_STRIP = DOI_RESOLVERS + ("doi:",)
# Java's \S is [^ \t\n\x0B\f\r]; Python's \S would also exclude Unicode spaces, so spell it out.
DOI_PATTERN = re.compile(r"10\.[0-9]{4,9}/[^ \t\n\x0b\f\r]+")


def java_trim(s):
    """String.trim(): strips code points <= U+0020 at both ends."""
    i, j = 0, len(s)
    while i < j and s[i] <= " ":
        i += 1
    while j > i and s[j - 1] <= " ":
        j -= 1
    return s[i:j]


def ascii_lower(s):
    return "".join(chr(ord(c) + 32) if "A" <= c <= "Z" else c for c in s)


def is_doi_link(ee):
    t = ascii_lower(java_trim(ee))
    return any(t.startswith(r) for r in DOI_RESOLVERS)


def normalize_doi(raw):
    """Normalized DOI or None (core rule: strip one resolver or doi: prefix case-insensitively,
    trim, lowercase ASCII letters only, then require 10.<4-9 digits>/<non-blank suffix>).
    No percent-decoding, exactly like core."""
    t = java_trim(raw)
    low = ascii_lower(t)
    for p in _DOI_STRIP:
        if low.startswith(p):
            t = t[len(p):]
            break
    lowered = ascii_lower(t)
    return lowered if DOI_PATTERN.fullmatch(lowered) else None


# ---------------------------------------------------------------------------------------------
# HTTP

class Response:
    def __init__(self, url, status, headers, body, truncated, started_utc, duration_ms, error=None):
        self.url = url
        self.status = status          # int, or None on a transport error
        self.headers = headers        # list of (name, value)
        self.body = body              # bytes (at most the cap), or None when streamed to a sink
        self.truncated = truncated    # True if the body exceeded the cap (reading stopped)
        self.started_utc = started_utc
        self.duration_ms = duration_ms
        self.error = error            # transport error text, if any

    def header(self, name):
        n = name.lower()
        for k, v in self.headers:
            if k.lower() == n:
                return v
        return None

    def headers_dict(self):
        d = {}
        for k, v in self.headers:
            d.setdefault(k.lower(), []).append(v)
        return d


def check_url(url):
    p = urllib.parse.urlsplit(url)
    if p.scheme != "https" or p.hostname not in ALLOWED_HOSTS or p.username or p.password or p.fragment:
        raise StopRun(f"URL refused (https and allow-listed hosts only, no userinfo/fragment): {url}")
    if p.port not in (None, 443):
        raise StopRun(f"URL refused (port): {url}")
    return p.hostname


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None  # urllib then raises HTTPError with the 3xx status: never followed


class UrllibTransport:
    """The only class that touches the network. https, allow-listed hosts, no redirects, byte cap."""

    def __init__(self, timeout=60, test_handlers=()):
        """test_handlers: offline tests only (a urllib HTTPSHandler subclass that serves canned
        responses instead of opening a socket); never reachable from the command line."""
        self.timeout = timeout
        self.opener = urllib.request.build_opener(_NoRedirect(), *test_handlers)

    def request(self, url, max_bytes, accept="application/json", sink=None, chunk=1 << 20):
        check_url(url)
        req = urllib.request.Request(url, method="GET", headers={"User-Agent": USER_AGENT, "Accept": accept})
        t0, started = time.monotonic(), utc_now()
        try:
            try:
                resp = self.opener.open(req, timeout=self.timeout)
            except urllib.error.HTTPError as e:
                resp = e
            status = resp.status if hasattr(resp, "status") else resp.code
            headers = list(resp.headers.items()) if resp.headers is not None else []
            clen = resp.headers.get("Content-Length") if resp.headers is not None else None
            if clen is not None and clen.isdigit() and int(clen) > max_bytes:
                resp.close()
                return Response(url, status, headers, b"" if sink is None else None, True, started,
                                int((time.monotonic() - t0) * 1000))
            got, parts, truncated = 0, [], False
            while True:
                c = resp.read(min(chunk, max_bytes + 1 - got))
                if not c:
                    break
                got += len(c)
                if got > max_bytes:
                    truncated = True
                    break
                if sink is None:
                    parts.append(c)
                else:
                    sink(c)
            resp.close()
            if not truncated and clen is not None and clen.isdigit() and got != int(clen):
                # a body shorter (or longer) than announced is a transport failure, retried by the
                # engine; it is never handed to the JSON checks as if it were a complete answer
                return Response(url, None, headers, None, False, started, int((time.monotonic() - t0) * 1000),
                                error=f"ShortBody: received {got} of Content-Length {clen} bytes (HTTP {status})")
            return Response(url, status, headers, None if sink is not None else b"".join(parts), truncated,
                            started, int((time.monotonic() - t0) * 1000))
        except (urllib.error.URLError, http.client.HTTPException, socket.timeout, ConnectionError, OSError) as e:
            # http.client.HTTPException covers IncompleteRead, BadStatusLine, RemoteDisconnected
            return Response(url, None, [], None, False, started, int((time.monotonic() - t0) * 1000),
                            error=f"{type(e).__name__}: {e}")


class FailingTransport:
    """Dry-run transport: any attempt to send a request is a bug and raises."""

    def request(self, url, *a, **k):
        raise AssertionError(f"network request attempted in dry-run: {url}")


class Pacer:
    """At least `interval` seconds between request STARTS (serial, concurrency 1)."""

    def __init__(self, interval, clock=time.monotonic, sleep=time.sleep):
        self.interval = interval
        self.clock = clock
        self.sleep = sleep
        self.last = None

    def wait(self):
        if self.last is not None:
            d = self.interval - (self.clock() - self.last)
            if d > 0:
                self.sleep(d)
        self.last = self.clock()


def parse_retry_after(value, now=None):
    """Seconds from a Retry-After header (delta-seconds or HTTP-date); None if unparseable."""
    if value is None:
        return None
    v = value.strip()
    if v.isdigit():
        return int(v)
    try:
        dt = email.utils.parsedate_to_datetime(v)
    except (TypeError, ValueError):
        return None
    if dt is None:
        return None
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=datetime.timezone.utc)
    now = now or datetime.datetime.now(datetime.timezone.utc)
    return max(0, int((dt - now).total_seconds() + 0.999))


# ---------------------------------------------------------------------------------------------
# request ledger shared by the enrichment tools

ATTEMPT_FILE_RE = re.compile(r"^(?P<unit>.+)-a(?P<attempt>[0-9]{2,})\.json(?:\.truncated)?(?:\.meta\.json)?$")


def ledger_tail_state(path):
    """(complete_bytes, torn_tail_bytes): the ledger split at its last newline. A non-empty torn
    tail means the last append was interrupted (the writer always ends a line with '\\n')."""
    if not os.path.exists(path):
        return 0, b""
    data = open(path, "rb").read()
    cut = data.rfind(b"\n") + 1
    return cut, data[cut:]


class Ledger:
    """Append-only requests.jsonl plus verbatim bodies and per-response .meta.json files.

    Layout below SOURCE_DIR: requests.jsonl, accepted/, notfound/ (Crossref 404), quarantine/,
    orphans/ (bodies found on disk without a ledger line; never used), ledger-torn-NNN.bin.
    Files are named <unit>-a<NN>.json (attempt NN); exclusive create, never overwritten.
    Quarantined and orphaned bodies are evidence of what was refused or interrupted; they never
    feed ingestion.

    Write order per request (crash-safe):
      1. `intent` line (unit, attempt, url) BEFORE the request is sent;
      2. body file, then .meta.json (exclusive create);
      3. `request` line (the only line that makes a body usable).
    Recovery (`recover()`, run by the enrichment tools before anything else; never by the gate):
      * torn tail: if the ledger's last line has no terminating newline (an interrupted append),
        those bytes are copied verbatim to ledger-torn-NNN.bin, the ledger is cut back to its last
        complete line, and a `torn_tail_recovered` event (offset, length, SHA-256) is appended. Only
        the final, unterminated segment is treated this way; any unparseable COMPLETE line stops.
      * orphans: every file under accepted/, notfound/ or quarantine/ that no `request` line names
        is moved (never adopted) to orphans/<dir>/<name> and an `orphan` event records it.
      * interrupted intents: an `intent` with no `request` line gets an `interrupted` event; it
        still counts against the request cap (the request may have been sent).
      * interrupted recovery: an orphans/** file or ledger-torn-*.bin without its event (the
        previous recovery died between the move/copy and the append) gets its event now, marked
        `late: true`. The gate FAILS while any such file lacks an event.
    Recovery sends no request, so it is not limited by the request cap (it only records facts).
    The next attempt number is 1 + the highest attempt seen for the unit in the ledger AND on disk
    (including orphans), so a rerun never collides with an existing file."""

    DIRS = ("accepted", "notfound", "quarantine")

    def __init__(self, source_dir):
        self.dir = source_dir
        self.path = os.path.join(source_dir, "requests.jsonl")
        cut, torn = ledger_tail_state(self.path)
        self.torn_tail = torn
        if torn:
            # read-only view: parse the complete lines only; writers must call recover() first
            self.entries = self._parse(open(self.path, "rb").read()[:cut])
        else:
            self.entries = read_jsonl(self.path)

    def _parse(self, data):
        out = []
        for i, line in enumerate(data.decode("utf-8").split("\n"), 1):
            if line.strip():
                try:
                    out.append(json.loads(line))
                except ValueError as e:
                    raise StopRun(f"{self.path}:{i}: unparseable ledger line ({e}); refusing to guess")
        return out

    def recover(self, log=None):
        """Make the directory consistent after an interruption (see the class docstring)."""
        notes = []
        if self.torn_tail:
            cut, torn = ledger_tail_state(self.path)
            n = 1
            while os.path.lexists(os.path.join(self.dir, f"ledger-torn-{n:03d}.bin")):
                n += 1
            name = f"ledger-torn-{n:03d}.bin"
            write_new(os.path.join(self.dir, name), torn)
            with open(self.path, "r+b") as f:
                f.truncate(cut)
                f.flush()
                os.fsync(f.fileno())
            self.torn_tail = b""
            self.add({"event": "torn_tail_recovered", "file": name, "ledger_offset": cut, "bytes": len(torn),
                      "sha256": sha256_bytes(torn), "created_utc": utc_now(),
                      "note": "interrupted append; bytes preserved in the named file; ledger cut back to its last complete line"})
            notes.append(f"torn ledger tail ({len(torn)} bytes) preserved as {name}")
        named = set()
        for e in self.requests():
            if e.get("file"):
                named.add(e["file"])
                named.add(e["file"] + ".meta.json")
        for d in self.DIRS:
            p = os.path.join(self.dir, d)
            if not os.path.isdir(p):
                continue
            for name in sorted(os.listdir(p)):
                rel = f"{d}/{name}"
                if rel in named:
                    continue
                src = os.path.join(p, name)
                dst_rel = f"orphans/{d}/{name}"
                dst = os.path.join(self.dir, dst_rel)
                if os.path.lexists(dst):
                    raise StopRun(f"cannot move orphan {rel}: {dst_rel} already exists")
                os.makedirs(os.path.dirname(dst), exist_ok=True)
                h = hash_file(src)
                os.rename(src, dst)
                m = ATTEMPT_FILE_RE.match(name)
                self.add({"event": "orphan", "from": rel, "file": dst_rel, "sha256": h["sha256"], "bytes": h["bytes"],
                          "unit": m.group("unit") if m else None,
                          "attempt": int(m.group("attempt")) if m else None, "created_utc": utc_now(),
                          "note": "found without a ledger request line (interrupted run); not adopted, never ingested"})
                notes.append(f"orphan {rel} moved to {dst_rel}")
        done = {(e.get("unit"), e.get("attempt")) for e in self.requests()}
        marked = {(e.get("unit"), e.get("attempt")) for e in self.entries if e.get("event") == "interrupted"}
        for e in [x for x in self.entries if x.get("event") == "intent"]:
            k = (e.get("unit"), e.get("attempt"))
            if k not in done and k not in marked:
                self.add({"event": "interrupted", "unit": k[0], "attempt": k[1], "url": e.get("url"),
                          "created_utc": utc_now(),
                          "note": "intent without a request line: the request may have been sent; counted against the cap"})
                marked.add(k)
                notes.append(f"interrupted attempt {k[0]} a{k[1]:02d}")
        # A previous recovery may itself have been interrupted between copying/moving a file and
        # appending its event: record the missing event now (marked late), never silently.
        for rel in self.unevented_recovery_files():
            h = hash_file(os.path.join(self.dir, rel))
            if rel.startswith("orphans/"):
                name = rel.split("/", 2)[2]
                m = ATTEMPT_FILE_RE.match(name)
                self.add({"event": "orphan", "from": rel.split("/", 1)[1], "file": rel, "sha256": h["sha256"],
                          "bytes": h["bytes"], "unit": m.group("unit") if m else None,
                          "attempt": int(m.group("attempt")) if m else None, "created_utc": utc_now(), "late": True,
                          "note": "event recorded late: an earlier recovery moved this file but was interrupted before "
                                  "recording it; not adopted, never ingested"})
            else:
                self.add({"event": "torn_tail_recovered", "file": rel, "ledger_offset": None, "bytes": h["bytes"],
                          "sha256": h["sha256"], "created_utc": utc_now(), "late": True,
                          "note": "event recorded late: an earlier recovery preserved these bytes but was interrupted "
                                  "before recording them (the ledger may or may not have been cut back at that time; "
                                  "a still-present torn tail was preserved again under a new name)"})
            notes.append(f"late recovery event for {rel}")
        for n_ in notes:
            if log:
                log(f"RECOVERED: {n_}")
        return notes

    def recovery_files(self):
        """Every orphans/** file and ledger-torn-*.bin on disk (relative paths, sorted)."""
        out = []
        if os.path.isdir(self.dir):
            out += sorted(n for n in os.listdir(self.dir) if re.fullmatch(r"ledger-torn-[0-9]{3,}\.bin", n))
        od = os.path.join(self.dir, "orphans")
        if os.path.isdir(od):
            for root, _, files in os.walk(od):
                out += sorted(os.path.relpath(os.path.join(root, f), self.dir).replace(os.sep, "/") for f in files)
        return out

    def unevented_recovery_files(self):
        ev = {e.get("file") for e in self.entries if e.get("event") in ("orphan", "torn_tail_recovered")}
        return [r for r in self.recovery_files() if r not in ev]

    def requests(self):
        return [e for e in self.entries if e.get("event") == "request"]

    def total_requests(self):
        """Requests sent or possibly sent: every (unit, attempt) with an intent or a request line."""
        keys = {(e.get("unit"), e.get("attempt")) for e in self.entries if e.get("event") in ("intent", "request")}
        return len(keys)

    def total_bytes(self):
        return sum(int(e.get("bytes") or 0) for e in self.entries if e.get("event") in ("request", "orphan"))

    def next_attempt(self, unit):
        hi = 0
        for e in self.entries:
            if e.get("unit") == unit and isinstance(e.get("attempt"), int):
                hi = max(hi, e["attempt"])
        for d in self.DIRS + tuple(f"orphans/{x}" for x in self.DIRS):
            p = os.path.join(self.dir, d)
            if os.path.isdir(p):
                for name in os.listdir(p):
                    m = ATTEMPT_FILE_RE.match(name)
                    if m and m.group("unit") == unit:
                        hi = max(hi, int(m.group("attempt")))
        return hi + 1

    def intent(self, unit, attempt, url):
        return self.add({"event": "intent", "unit": unit, "attempt": attempt, "url": url, "created_utc": utc_now()})

    def add(self, entry):
        if self.torn_tail:
            raise StopRun(f"{self.path} ends with an interrupted line; run recover() first (refusing to append after it)")
        entry = dict(entry)
        entry["seq"] = len(self.entries) + 1
        append_jsonl(self.path, entry)
        self.entries.append(entry)
        return entry

    def store(self, kind, unit, attempt, resp, extra):
        """Store RESP verbatim under KIND (accepted|notfound|quarantine) and append the ledger line."""
        assert kind in self.DIRS
        rel = None
        sha = None
        n = 0
        if resp.body is not None:
            rel = f"{kind}/{unit}-a{attempt:02d}.json" + (".truncated" if resp.truncated else "")
            write_new(os.path.join(self.dir, rel), resp.body)
            sha = sha256_bytes(resp.body)
            n = len(resp.body)
        meta = {"event": "request", "unit": unit, "attempt": attempt, "url": resp.url, "method": "GET",
                "request_headers": {"User-Agent": USER_AGENT, "Accept": "application/json"},
                "status": resp.status, "transport_error": resp.error, "headers": resp.headers_dict(),
                "started_utc": resp.started_utc, "duration_ms": resp.duration_ms, "bytes": n,
                "body_truncated_at_cap": resp.truncated, "sha256": sha, "file": rel, "outcome": kind}
        meta.update(extra)
        if rel is not None:
            write_new_json(os.path.join(self.dir, rel + ".meta.json"), meta)
        return self.add(meta)
