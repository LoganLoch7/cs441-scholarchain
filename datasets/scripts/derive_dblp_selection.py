#!/usr/bin/env python3
"""Step 2 (HUMAN-RUN, offline): derive the integration-kdd-2021-2023 DBLP selection and DOI seeds
from the VERIFIED pinned release. Owner: dataset-engineer. Standard library only. DRY-RUN BY DEFAULT.

INTEGRATION sample only, not the course's final scale.

    python3 -I datasets/scripts/derive_dblp_selection.py --evidence-dir DIR            # dry run
    python3 -I datasets/scripts/derive_dblp_selection.py --evidence-dir DIR --execute

Input: DIR/release/ written by acquire_dblp_release.py (release-provenance.json required). Before
parsing, the .xml.gz and the DTD are re-hashed and must equal the recorded MD5 (publisher) and
SHA-256 (local); the compressed bytes are hashed AGAIN while they are parsed and must match too.
Decompression uses Python's gzip module (no external tool). Nothing touches the network.

Parsing: xml.parsers.expat, fed the decompressed stream in 1 MiB chunks. The release's DOCTYPE
must be `<!DOCTYPE dblp SYSTEM "<name>">` with no internal subset; the external DTD subset is
supplied ONLY from the verified local DTD (once, for exactly that system ID). Any other external
entity is refused, so nothing is ever resolved over the network.

SELECTION RULE (decided per top-level record of <dblp>; see datasets/handoff/integration-kdd-2021-2023.md):
  scope    the record's `key` attribute starts with "conf/kdd/" (dblp key prefix). Records outside
           the scope are counted per element name only. The key prefix is NOT claimed to equal
           dblp stream membership (https://dblp.org/streams/conf/kdd); no SPARQL route is used.
  Each in-scope record is selected iff ALL hold; otherwise it is EXCLUDED with the FIRST failing
  reason, in this order, and listed in selection-exclusions.tsv:
    year     exactly one <year> child; its text (trimmed) is 4 ASCII digits; 2021 <= year <= 2023
             (reasons year_missing, year_multiple, year_malformed, year_out_of_range).
             <year> is the dblp publication year, not necessarily the event year.
    element  the element is <inproceedings> (reason element_<name>, e.g. element_proceedings for
             the proceedings volumes, which are editorships, not papers).
    key      the key has exactly three '/'-separated segments, conf/kdd/<id> (reason key_shape).
    publtype the record has no `publtype` attribute (reason publtype_<value>, e.g. informal).
    doi      at least one <ee> whose trimmed text starts (ASCII case-insensitive) with
             https://doi.org/, http://doi.org/, https://dx.doi.org/ or http://dx.doi.org/ AND whose
             DOI normalizes under the core rule (strip the prefix, lowercase ASCII, require
             10.<4-9 digits>/<non-blank>; no percent-decoding). Reasons doi_none (no doi.org <ee>)
             and doi_malformed_only (doi.org <ee> present, none valid).
  "Research paper" therefore means: an <inproceedings> record without publtype under conf/kdd/.
  dblp XML has no field that separates research-track papers from keynote abstracts, tutorials
  or workshop papers filed as <inproceedings> under conf/kdd/ with a DOI; such records are KEPT
  and made visible (counts per <crossref> volume key and per page-count class in the report).
  Several DOIs: the record is kept once; every valid DOI is a seed (the first doi.org <ee> is the
  one hadoop treats as the work DOI, the others become DOI externalIds). Malformed extra DOIs
  are listed. A DOI carried by several selected records is reported (doi_shared) and requested once.
  No count truncation, no sampling, no hidden exclusion.

SPAN (fallback by rule, decided on ACTUAL bytes): the enrichment span is 2021-2023 unless the
actual bytes of the 2021-2023 XML files + DTD + ORCID sidecar already exceed the 16 MiB aggregate
Hadoop limit; then the COMPLETE 2022-2023 set (renamed integration-kdd-2022-2023); if that does
not fit either, the decision is STOP (exit 3; outputs are still written for the human to read).
The bytes-per-DOI enrichment estimate is reported as a planning aid only and never decides.
The final gate (validate_integration_evidence.py) re-decides on actual sizes of every file.

Outputs (written to a staging directory, then renamed; refused if DIR/dblp or DIR/seeds exists):
  dblp/dblp-kdd-<year>-p<NNN>.xml  selected records, byte-identical to the release, key order;
                                   prolog <?xml version="1.0" encoding="<declared>"?>,
                                   <!DOCTYPE dblp SYSTEM "<name>">, <dblp>; split only between
                                   records (layout target --max-xml-file-bytes, default 1 MiB).
  dblp/<DTD system id>             byte copy of the verified DTD (hadoop entity-table input)
  dblp/selection-report.json       rule, counts per year / element / reason, DOI statistics, span
  dblp/selection-exclusions.tsv    every excluded in-scope record and its reason
  dblp/selected-records.tsv        year, key, file, release offset, bytes, SHA-256, DOIs
  dblp/selection-provenance.json   input hashes, tool digests, parameters, limits
  seeds/seed-dois.tsv              year, key, position, doi for every valid DOI of every selected record
  seeds/request-dois.tsv           distinct DOIs to request: owner_year (LATEST year among the
                                   selected records carrying it, within the span), first key, doi

XML/DTD limits (separate from the Hadoop limits, all fail closed, never truncate):
  --max-decompressed-bytes  10,000,000,000  total decompressed bytes read from the release
  --max-any-record-bytes    16,777,216      buffered size of ANY top-level record (selected or not)
  --max-depth               32              element nesting depth
  DTD                       <= 1 MiB, <= 4,096 general entities; every general entity must be a
                            single character reference (<!ENTITY n "&#N;">); external (SYSTEM/PUBLIC)
                            entities of either kind refused; no internal DTD subset in the release;
                            the DTD is read in its own text-declaration encoding, else in the
                            document's declared encoding (as hadoop's EntityTable does: ISO-8859-1);
                            a DTD that is not well-formed in that encoding stops; an undeclared
                            entity in a record stops (expat would otherwise skip it silently).
  <year> is trimmed like Java String.trim (core Normalize.year); a blank <year> is year_missing.
Hadoop limits applied to the selection: every selected record <= maxRecordBytes (1 MiB); prolog
<= maxPrologBytes (64 KiB); and no selected record may contain an inner `<name` for a top-level
record name (hadoop's byte scanner would cut it there).
"""
import argparse
import gzip
import hashlib
import json
import os
import re
import shutil
import sys
from xml.parsers import expat

sys.dont_write_bytecode = True  # never leave __pycache__ in the repository
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "lib"))
import integration_common as ic  # noqa: E402

KEY_PREFIX = "conf/kdd/"
YEARS = (2021, 2022, 2023)
FALLBACK_YEARS = (2022, 2023)
ELEMENT = "inproceedings"
EXCLUSION_ORDER = ["year_missing", "year_multiple", "year_malformed", "year_out_of_range", "element_*",
                   "key_shape", "publtype_*", "doi_none", "doi_malformed_only"]
RECORD_NAMES = ("article", "inproceedings", "proceedings", "book", "incollection", "phdthesis",
                "mastersthesis", "www", "person", "data")
INNER_START = re.compile(rb"<(?:" + b"|".join(n.encode() for n in RECORD_NAMES) + rb")(?=[ \t\r\n>/])")
SYSTEM_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*$")
SUPPORTED_ENCODINGS = {"iso-8859-1": "ISO-8859-1", "utf-8": "UTF-8", "us-ascii": "US-ASCII"}
CHAR_REF = re.compile(r"^&#([0-9]{1,7});$|^&#x([0-9A-Fa-f]{1,6});$")
# planning aid only (15-work Phase 3 sample, bytes per DOI); never decides anything
EST_OPENALEX_PER_DOI = 6007
EST_CROSSREF_PER_DOI = 2435
EST_MARGIN = 1.10

DEFAULTS = {"max_decompressed_bytes": 10_000_000_000, "max_any_record_bytes": 16 * 1024 * 1024,
            "max_depth": 32, "max_xml_file_bytes": 1048576, "max_record_bytes": ic.HADOOP_MAX_RECORD_BYTES,
            "max_input_bytes": ic.HADOOP_MAX_INPUT_BYTES, "max_dtd_bytes": ic.HADOOP_MAX_DTD_BYTES,
            "max_dtd_entities": ic.HADOOP_MAX_DTD_ENTITIES, "max_prolog_bytes": ic.HADOOP_MAX_PROLOG_BYTES,
            "chunk_bytes": 1 << 20}


def is_xml_char(cp):
    return cp in (0x9, 0xA, 0xD) or 0x20 <= cp <= 0xD7FF or 0xE000 <= cp <= 0xFFFD or 0x10000 <= cp <= 0x10FFFF


def validate_dtd(data, max_bytes, max_entities):
    """Static DTD check (stricter than hadoop EntityTable, which ignores parameter entities):
    general entities must be single character references; external entities are refused."""
    if len(data) > max_bytes:
        raise ic.StopRun(f"DTD has {len(data)} bytes > {max_bytes}")
    t = data.decode("iso-8859-1")
    i, general, params = 0, set(), 0

    def ws(k):
        while k < len(t) and t[k] in " \t\r\n":
            k += 1
        return k
    while i < len(t):
        if t.startswith("<!--", i):
            c = t.find("-->", i + 4)
            if c < 0:
                raise ic.StopRun("DTD: unterminated comment")
            i = c + 3
        elif t.startswith("<!ENTITY", i):
            k = ws(i + 8)
            pe = k < len(t) and t[k] == "%"
            if pe:
                k = ws(k + 1)
            s = k
            while k < len(t) and t[k] not in " \t\r\n":
                k += 1
            name = t[s:k]
            k = ws(k)
            if k >= len(t) or t[k] not in "\"'":
                raise ic.StopRun(f"DTD: entity '{name}' is external or malformed (SYSTEM/PUBLIC refused)")
            q = t[k]
            c = t.find(q, k + 1)
            if c < 0:
                raise ic.StopRun(f"DTD: unterminated value of entity '{name}'")
            value = t[k + 1:c]
            e = ws(c + 1)
            if e >= len(t) or t[e] != ">":
                raise ic.StopRun(f"DTD: entity '{name}' has trailing content (NDATA refused)")
            if pe:
                params += 1
            else:
                m = CHAR_REF.match(value)
                cp = None if not m else (int(m.group(1)) if m.group(1) else int(m.group(2), 16))
                if cp is None or not is_xml_char(cp):
                    raise ic.StopRun(f"DTD: general entity '{name}' is not a single character reference")
                if name in general:
                    raise ic.StopRun(f"DTD: entity '{name}' declared twice")
                general.add(name)
                if len(general) > max_entities:
                    raise ic.StopRun(f"DTD: more than {max_entities} general entities")
            i = e + 1
        else:
            i += 1
    return {"general_entities": len(general), "parameter_entities": params}


class _Hashing:
    """File wrapper hashing every compressed byte the gzip module reads."""

    def __init__(self, f):
        self.f, self.md5, self.sha, self.n = f, hashlib.md5(), hashlib.sha256(), 0

    def read(self, n=-1):
        b = self.f.read(n)
        self.md5.update(b)
        self.sha.update(b)
        self.n += len(b)
        return b

    def drain(self):
        while self.read(1 << 20):
            pass


def end_of_tag(buf, i):
    """Index just after the '>' that closes the tag starting at buf[i] (quotes respected)."""
    q = 0
    k = i
    while k < len(buf):
        c = buf[k]
        if q:
            if c == q:
                q = 0
        elif c in (0x22, 0x27):
            q = c
        elif c == 0x3E:
            return k + 1
        k += 1
    return -1


class Selector:
    def __init__(self, dtd_bytes, p):
        self.p = p
        self.dtd = dtd_bytes
        self.parser = expat.ParserCreate()
        self.parser.buffer_text = True
        self.parser.SetParamEntityParsing(expat.XML_PARAM_ENTITY_PARSING_ALWAYS)
        self.parser.XmlDeclHandler = self.xmldecl
        self.parser.StartDoctypeDeclHandler = self.doctype
        self.parser.ExternalEntityRefHandler = self.external
        self.parser.EntityDeclHandler = self.entitydecl
        self.parser.StartElementHandler = self.start
        self.parser.EndElementHandler = self.end
        self.parser.CharacterDataHandler = self.chars
        # With an external DTD subset expat does not treat an undeclared entity as an error; it
        # reports it as skipped. Fail closed instead of silently dropping text.
        self.parser.SkippedEntityHandler = self.skipped
        self.encoding = None
        self.system_id = None
        self.dtd_served = 0
        self.dtd_encoding = None
        self.depth = 0
        self.root_seen = False
        self.root_closed = False
        self.buf = bytearray()
        self.base = 0          # absolute offset of buf[0]
        self.keep_from = 0     # absolute offset that must stay buffered
        self.cur = None
        self.field = None
        self.seen_by_element = {}
        self.in_scope = 0
        self.selected = []
        self.excluded = []
        self.keys = set()
        self.max_depth_seen = 0

    # --- prolog
    def xmldecl(self, version, encoding, standalone):
        self.encoding = encoding

    def doctype(self, name, system_id, public_id, has_internal_subset):
        if name != "dblp" or public_id is not None or has_internal_subset or system_id is None:
            raise ic.StopRun(f"unsupported DOCTYPE (name={name!r}, public={public_id!r}, "
                             f"internal_subset={bool(has_internal_subset)}); expected <!DOCTYPE dblp SYSTEM \"...\">")
        if not SYSTEM_ID_RE.match(system_id):
            raise ic.StopRun(f"DOCTYPE system ID {system_id!r} is not a plain file name")
        self.system_id = system_id

    def external(self, context, base, system_id, public_id):
        if system_id != self.system_id or self.dtd_served or public_id is not None:
            raise ic.StopRun(f"external entity refused (system {system_id!r}, public {public_id!r})")
        self.dtd_served += 1
        # Encoding of the DTD: its own text declaration if it has one; otherwise the document's
        # declared encoding (what hadoop's EntityTable assumes: it reads the DTD as ISO-8859-1).
        # Without this, expat would read a declaration-less DTD as UTF-8 and a Latin-1 byte in a
        # comment would be misread or refused. A DTD that is not valid in that encoding stops.
        m = re.match(rb"<\?xml[^>]*encoding\s*=\s*[\"']([A-Za-z][A-Za-z0-9._-]*)[\"']", self.dtd)
        if m:
            self.dtd_encoding = m.group(1).decode("ascii") + " (DTD text declaration)"
            sub = self.parser.ExternalEntityParserCreate(context)
        else:
            enc = self.encoding or "UTF-8"
            self.dtd_encoding = enc + " (document declaration)"
            sub = self.parser.ExternalEntityParserCreate(context, enc)
        try:
            sub.Parse(self.dtd, True)
        except expat.ExpatError as e:
            raise ic.StopRun(f"DTD is not well-formed when read as {self.dtd_encoding}: {e}")
        return 1

    def skipped(self, name, is_pe):
        raise ic.StopRun(f"undeclared entity '&{name};' near decompressed byte {self.parser.CurrentByteIndex}")

    def entitydecl(self, name, is_pe, value, base, system_id, public_id, notation):
        if system_id is not None or public_id is not None or notation is not None:
            raise ic.StopRun(f"external or unparsed entity '{name}' refused")
        if not is_pe and (value is None or len(value) != 1):
            raise ic.StopRun(f"general entity '{name}' does not expand to exactly one character")

    # --- elements
    def start(self, tag, attrs):
        self.depth += 1
        self.max_depth_seen = max(self.max_depth_seen, self.depth)
        if self.depth > self.p["max_depth"]:
            raise ic.StopRun(f"element depth {self.depth} exceeds --max-depth {self.p['max_depth']}")
        if self.depth == 1:
            if tag != "dblp":
                raise ic.StopRun(f"root element is <{tag}>, expected <dblp>")
            self.root_seen = True
            self.keep_from = self.parser.CurrentByteIndex  # records start after the root start tag
        elif self.depth == 2:
            off = self.parser.CurrentByteIndex
            self.cur = {"tag": tag, "key": attrs.get("key"), "publtype": attrs.get("publtype"), "start": off,
                        "year": [], "ee": [], "crossref": [], "pages": []}
            self.keep_from = off
        elif self.depth == 3 and self.cur is not None:
            self.field = [tag, []]
        # deeper elements (inline markup) keep collecting into the depth-3 field

    def chars(self, data):
        if self.field is not None:
            self.field[1].append(data)

    def end(self, tag):
        if self.depth == 3 and self.field is not None:
            name, parts = self.field
            if name in ("year", "ee", "crossref", "pages"):
                self.cur[name].append("".join(parts))
            self.field = None
        elif self.depth == 2:
            idx = self.parser.CurrentByteIndex
            rel = idx - self.base
            stop = end_of_tag(self.buf, rel)
            if rel < 0 or stop < 0:
                raise ic.StopRun(f"internal: cannot locate the end of record {self.cur.get('key')!r}")
            start_rel = self.cur["start"] - self.base
            raw = bytes(self.buf[start_rel:stop])
            if len(raw) > self.p["max_any_record_bytes"]:
                raise ic.StopRun(f"record {self.cur.get('key')!r} exceeds --max-any-record-bytes "
                                 f"{self.p['max_any_record_bytes']}")
            if not raw.startswith(b"<" + tag.encode("ascii")):
                raise ic.StopRun(f"internal: record bytes do not start with <{tag}")
            self.cur["end"] = self.base + stop
            self.classify(self.cur, raw)
            self.cur = None
            self.keep_from = self.base + stop
        elif self.depth == 1:
            self.root_closed = True
        self.depth -= 1

    def classify(self, r, raw):
        tag, key = r["tag"], r["key"] or ""
        self.seen_by_element[tag] = self.seen_by_element.get(tag, 0) + 1
        if not key.startswith(KEY_PREFIX):
            return
        self.in_scope += 1
        years = r["year"]
        # core Normalize.year: Java String.trim (code points <= U+0020), then [0-9]{4}; blank = missing
        ytext = ic.java_trim(years[0]) if years else ""
        reason, detail = None, ""
        if not years:
            reason = "year_missing"
        elif len(years) > 1:
            reason, detail = "year_multiple", "|".join(ic.java_trim(y) for y in years)
        elif ytext == "":
            reason, detail = "year_missing", "blank <year>"
        elif not (len(ytext) == 4 and all("0" <= c <= "9" for c in ytext)):
            reason, detail = "year_malformed", ytext
        elif not (self.p["years"][0] <= int(ytext) <= self.p["years"][-1]):
            reason = "year_out_of_range"
        elif tag != ELEMENT:
            reason = f"element_{tag}"
        elif len(key.split("/")) != 3 or not key.split("/")[2]:
            reason = "key_shape"
        elif r["publtype"] is not None:
            reason, detail = f"publtype_{r['publtype']}", r["publtype"]
        doi_links = [e for e in r["ee"] if ic.is_doi_link(e)]
        dois, bad = [], []
        for e in doi_links:
            d = ic.normalize_doi(e)
            if d is None:
                bad.append(e.strip())
            elif d not in dois:
                dois.append(d)
        if reason is None and not doi_links:
            reason = "doi_none"
        elif reason is None and not dois:
            reason, detail = "doi_malformed_only", "|".join(bad)
        if reason is not None:
            self.excluded.append({"key": key, "element": tag, "year": ytext if years else "", "reason": reason,
                                  "detail": detail})
            return
        if key in self.keys:
            raise ic.StopRun(f"selected key {key!r} occurs twice in the release; refusing to choose")
        self.keys.add(key)
        if len(raw) > self.p["max_record_bytes"]:
            raise ic.StopRun(f"selected record {key!r} has {len(raw)} bytes > maxRecordBytes "
                             f"{self.p['max_record_bytes']}; nothing written (never truncated)")
        m = INNER_START.search(raw, 1)
        if m:
            raise ic.StopRun(f"selected record {key!r} contains an inner top-level start tag at byte {m.start()}; "
                             "hadoop's scanner would cut it there; nothing written")
        pages = r["pages"][0].strip() if r["pages"] else ""
        self.selected.append({"year": int(ytext), "key": key, "bytes": raw, "offset": r["start"],
                              "sha256": ic.sha256_bytes(raw), "dois": dois, "bad_dois": bad,
                              "doi_link_count": len(doi_links),
                              # hadoop takes the work DOI from the FIRST doi.org <ee> (DblpNormalizer):
                              # if that one is malformed, hadoop annotates DOI_MALFORMED and the valid
                              # later DOI becomes only a DOI externalId
                              "first_doi_link_malformed": ic.normalize_doi(doi_links[0]) is None,
                              "crossref": r["crossref"][0].strip() if r["crossref"] else "",
                              "pages_class": page_class(pages)})

    # --- feeding
    def feed(self, chunk):
        self.buf.extend(chunk)
        try:
            self.parser.Parse(chunk, False)
        except expat.ExpatError as e:
            raise ic.StopRun(f"XML error near decompressed byte {self.parser.CurrentByteIndex}: {e}")
        if self.cur is not None and self.base + len(self.buf) - self.cur["start"] > self.p["max_any_record_bytes"]:
            raise ic.StopRun(f"record {self.cur.get('key')!r} exceeds --max-any-record-bytes "
                             f"{self.p['max_any_record_bytes']}")
        cut = self.keep_from - self.base
        if cut > 0:
            del self.buf[:cut]
            self.base += cut

    def finish(self):
        try:
            self.parser.Parse(b"", True)
        except expat.ExpatError as e:
            raise ic.StopRun(f"XML error at end of input: {e}")
        if not (self.root_seen and self.root_closed):
            raise ic.StopRun("document did not close its <dblp> root")


def page_class(pages):
    if not pages:
        return "no_pages"
    m = re.fullmatch(r"(\d+)\s*-\s*(\d+)", pages)
    if m:
        n = int(m.group(2)) - int(m.group(1)) + 1
        return "1_page" if n == 1 else ("2_4_pages" if n <= 4 else "5_plus_pages")
    return "1_page" if pages.isdigit() else "other_form"


def prolog_bytes(encoding, system_id):
    return (f'<?xml version="1.0" encoding="{encoding}"?>\n<!DOCTYPE dblp SYSTEM "{system_id}">\n<dblp>\n'
            ).encode("ascii")


FOOTER = b"</dblp>\n"


def layout_files(records_by_year, encoding, system_id, target):
    """Pack each year's records (key order) into files; split only between records."""
    prolog = prolog_bytes(encoding, system_id)
    files = []
    for y in sorted(records_by_year):
        recs = sorted(records_by_year[y], key=lambda r: r["key"])
        parts, cur, size = [], [], len(prolog) + len(FOOTER)
        for r in recs:
            add = len(r["bytes"]) + 1
            if cur and size + add > target:
                parts.append(cur)
                cur, size = [], len(prolog) + len(FOOTER)
            cur.append(r)
            size += add
        if cur:
            parts.append(cur)
        for i, part in enumerate(parts, 1):
            name = f"dblp-kdd-{y}-p{i:03d}.xml"
            data = prolog + b"".join(r["bytes"] + b"\n" for r in part) + FOOTER
            for r in part:
                r["file"] = name
            files.append({"name": name, "year": y, "data": data, "records": len(part)})
    return files, prolog


def reparse_check(files, dtd, system_id, expected_sha):
    """Every output file must parse with the same DTD and contain exactly its records."""
    for f in files:
        p = dict(DEFAULTS)
        p["years"] = (0, 9999)
        s = Selector(dtd, p)
        s.feed(f["data"])
        s.finish()
        got = sorted((r["key"], r["sha256"]) for r in s.selected)
        want = sorted(expected_sha[f["name"]])
        if got != want:
            raise ic.StopRun(f"re-parse of {f['name']} does not reproduce its records")


def decide_span(xml_bytes_by_year, fixed_bytes, limit):
    def total(years):
        return sum(xml_bytes_by_year.get(y, 0) for y in years) + fixed_bytes
    t_full = total(YEARS)
    if t_full <= limit:
        return "2021-2023", list(YEARS), t_full
    t_fb = total(FALLBACK_YEARS)
    if t_fb <= limit:
        return "2022-2023", list(FALLBACK_YEARS), t_fb
    return "stop", [], t_fb


def load_release(evidence_dir):
    rel = os.path.join(evidence_dir, "release")
    pp = os.path.join(rel, "release-provenance.json")
    if not os.path.isfile(pp):
        raise ic.StopRun(f"{pp} missing: run acquire_dblp_release.py --execute first (verified release required)")
    prov = json.load(open(pp, encoding="utf-8"))
    dl = {d["file"]: d for d in prov["downloads"]}
    xml = dl[prov["release"]["file"]]
    dtd = dl[prov["dtd"]["file"]]
    return rel, prov, xml, dtd


def verify_file(path, rec, publisher_md5):
    h = ic.hash_file(path, ("md5", "sha256"))
    if h["md5"] != publisher_md5 or h["md5"] != rec["md5"] or h["sha256"] != rec["sha256"] or h["bytes"] != rec["bytes"]:
        raise ic.StopRun(f"{path} does not match its recorded MD5/SHA-256/bytes (got {h})")
    return h


def derive(evidence_dir, params=None, out=sys.stdout, orcid_path=None):
    p = dict(DEFAULTS)
    p.update(params or {})
    p.setdefault("years", YEARS)
    evidence_dir = os.path.abspath(evidence_dir)
    ic.require_outside_repo(evidence_dir)
    for d in ("dblp", "seeds"):
        if os.path.lexists(os.path.join(evidence_dir, d)):
            raise ic.StopRun(f"{os.path.join(evidence_dir, d)} already exists (never overwritten)")
    rel, prov, xmlrec, dtdrec = load_release(evidence_dir)
    xml_path = os.path.join(rel, xmlrec["file"])
    dtd_path = os.path.join(rel, dtdrec["file"])
    verify_file(dtd_path, dtdrec, prov["dtd"]["publisher_md5"])
    verify_file(xml_path, xmlrec, prov["release"]["publisher_md5"])
    dtd = open(dtd_path, "rb").read()
    dtd_info = validate_dtd(dtd, p["max_dtd_bytes"], p["max_dtd_entities"])
    orcid_path = orcid_path or os.path.join(ic.DATASETS_DIR, ic.ORCID_SIDECAR_REL)
    orcid = open(orcid_path, "rb").read()
    if ic.sha256_bytes(orcid) != ic.ORCID_SIDECAR_SHA256:
        raise ic.StopRun(f"ORCID sidecar {orcid_path} does not match its recorded SHA-256 (retained unchanged)")

    sel = Selector(dtd, p)
    dsha = hashlib.sha256()
    total = 0
    with open(xml_path, "rb") as raw:
        hw = _Hashing(raw)
        gz = gzip.GzipFile(fileobj=hw, mode="rb")
        while True:
            chunk = gz.read(p["chunk_bytes"])
            if not chunk:
                break
            total += len(chunk)
            if total > p["max_decompressed_bytes"]:
                raise ic.StopRun(f"decompressed input exceeds --max-decompressed-bytes {p['max_decompressed_bytes']}")
            dsha.update(chunk)
            sel.feed(chunk)
        sel.finish()
        hw.drain()
    if hw.sha.hexdigest() != xmlrec["sha256"] or hw.md5.hexdigest() != xmlrec["md5"]:
        raise ic.StopRun("the compressed bytes parsed differ from the verified release (hash changed during parsing)")
    enc_key = (sel.encoding or "utf-8").lower()
    if enc_key not in SUPPORTED_ENCODINGS:
        raise ic.StopRun(f"release declares encoding {sel.encoding!r}; hadoop supports ISO-8859-1, UTF-8, US-ASCII")
    if sel.system_id is None or sel.dtd_served != 1:
        raise ic.StopRun("the release did not reference its DTD through the DOCTYPE exactly once")
    encoding = sel.encoding or "UTF-8"

    by_year = {}
    for r in sel.selected:
        by_year.setdefault(r["year"], []).append(r)
    files, prolog = layout_files(by_year, encoding, sel.system_id, p["max_xml_file_bytes"])
    if len(prolog) > p["max_prolog_bytes"]:
        raise ic.StopRun("output prolog exceeds maxPrologBytes")
    expected = {}
    for r in sel.selected:
        expected.setdefault(r["file"], []).append((r["key"], r["sha256"]))
    reparse_check(files, dtd, sel.system_id, expected)
    xml_bytes_by_year = {}
    for f in files:
        xml_bytes_by_year[f["year"]] = xml_bytes_by_year.get(f["year"], 0) + len(f["data"])
    fixed = len(dtd) + len(orcid)
    span, span_years, span_total = decide_span(xml_bytes_by_year, fixed, p["max_input_bytes"])

    # seeds
    seed_rows = []
    owners = {}
    for r in sorted(sel.selected, key=lambda r: (r["year"], r["key"])):
        for i, d in enumerate(r["dois"], 1):
            seed_rows.append((r["year"], r["key"], i, d))
            owners.setdefault(d, []).append((r["year"], r["key"]))
    shared = {d: v for d, v in owners.items() if len(v) > 1}
    request = []
    for d, carriers in owners.items():
        in_span = [c for c in carriers if c[0] in span_years]
        if not in_span:
            continue
        owner_year = max(c[0] for c in in_span)
        first_key = min(c[1] for c in in_span if c[0] == owner_year)
        request.append((owner_year, first_key, d))
    request.sort()
    est = {}
    for y in YEARS:
        n = sum(1 for q in request if q[0] == y)
        est[str(y)] = {"request_dois": n, "estimated_enrichment_bytes": int(n * (EST_OPENALEX_PER_DOI + EST_CROSSREF_PER_DOI) * EST_MARGIN)}
    est_total = span_total + sum(v["estimated_enrichment_bytes"] for v in est.values())

    # report
    reasons = {}
    for e in sel.excluded:
        k = (e["reason"], e["year"], e["element"])
        reasons[k] = reasons.get(k, 0) + 1
    count = lambda f: {k: v for k, v in sorted(f.items())}  # noqa: E731
    per_year = {str(y): sum(1 for r in sel.selected if r["year"] == y) for y in YEARS}
    report = {
        "schema": "integration-dblp-selection-report-v1", "sample": ic.SAMPLE_NAME,
        "scale_statement": ic.SCALE_STATEMENT,
        "rule": {"scope_key_prefix": KEY_PREFIX, "years": list(p["years"]), "element": ELEMENT,
                 "key_shape": "conf/kdd/<id> (3 segments)", "publtype": "absent",
                 "doi": "at least one <ee> with a doi.org resolver prefix whose DOI normalizes (core rule)",
                 "exclusion_order": EXCLUSION_ORDER,
                 "not_claimed": "equivalence with dblp stream https://dblp.org/streams/conf/kdd or any SPARQL result",
                 "research_paper_meaning": "<inproceedings> without publtype under conf/kdd/; keynotes, tutorials and "
                                           "workshop papers filed that way are not distinguishable in dblp XML and are kept"},
        "release": {"file": xmlrec["file"], "sha256": xmlrec["sha256"], "md5": xmlrec["md5"],
                    "decompressed_bytes": total, "decompressed_sha256": dsha.hexdigest(),
                    "declared_encoding": sel.encoding, "doctype_system_id": sel.system_id,
                    "max_depth_seen": sel.max_depth_seen, "dtd_read_as": sel.dtd_encoding},
        "counts": {
            "records_seen_total": sum(sel.seen_by_element.values()),
            "records_seen_by_element": count(sel.seen_by_element),
            "in_scope_records": sel.in_scope,
            "selected_total": len(sel.selected),
            "selected_by_year": per_year,
            "excluded_total": len(sel.excluded),
            "excluded_by_reason": count({k: sum(v for (r, _, _), v in reasons.items() if r == k)
                                         for k in {r for (r, _, _) in reasons}}),
            "excluded_by_reason_year_element": [{"reason": r, "year": y, "element": el, "count": n}
                                                for (r, y, el), n in sorted(reasons.items())],
            "check": "in_scope_records == selected_total + excluded_total",
        },
        "dois": {
            "seed_rows": len(seed_rows), "distinct_dois": len(owners),
            "records_with_several_dois": sum(1 for r in sel.selected if len(r["dois"]) > 1),
            "records_with_malformed_extra_doi_links": [{"key": r["key"], "links": r["bad_dois"]}
                                                       for r in sel.selected if r["bad_dois"]],
            "first_doi_link_malformed_later_valid": {
                "count": sum(1 for r in sel.selected if r["first_doi_link_malformed"]),
                "records": [{"key": r["key"], "first_link": r["bad_dois"][0], "valid_dois": r["dois"]}
                            for r in sel.selected if r["first_doi_link_malformed"]],
                "note": "hadoop DblpNormalizer takes the work DOI from the FIRST doi.org <ee>; for these records it "
                        "annotates DOI_MALFORMED and the valid DOI(s) become DOI externalIds only; all valid DOIs "
                        "are still seeds"},
            "shared_dois": [{"doi": d, "records": [k for _, k in v]} for d, v in sorted(shared.items())],
            "request_dois_in_span": len(request),
            "owner_rule": "each distinct DOI is requested once, grouped under the LATEST publication year among the "
                          "selected records in the span that carry it (so dropping 2021 never drops a needed DOI)",
        },
        "informational_not_exclusions": {
            "selected_by_crossref_volume": count({c or "(none)": sum(1 for r in sel.selected if r["crossref"] == c)
                                                  for c in {r["crossref"] for r in sel.selected}}),
            "selected_by_page_class": count({c: sum(1 for r in sel.selected if r["pages_class"] == c)
                                             for c in {r["pages_class"] for r in sel.selected}}),
        },
        "files": [{"name": f["name"], "year": f["year"], "records": f["records"], "bytes": len(f["data"]),
                   "sha256": ic.sha256_bytes(f["data"])} for f in files],
        "dtd": {"file": sel.system_id, "source": dtdrec["file"], "bytes": len(dtd), "sha256": ic.sha256_bytes(dtd),
                **dtd_info},
        "orcid_sidecar": {"path": ic.ORCID_SIDECAR_REL, "bytes": len(orcid), "sha256": ic.ORCID_SIDECAR_SHA256,
                          "note": "retained unchanged with its original provenance; no new ORCID retrieval"},
        "span_decision": {
            "rule": "2021-2023 unless ACTUAL xml(2021-2023)+dtd+orcid bytes exceed max_input_bytes; then the complete "
                    "2022-2023 set; else stop. Re-decided by the final gate on actual sizes of every file.",
            "xml_bytes_by_year": {str(k): v for k, v in sorted(xml_bytes_by_year.items())},
            "fixed_bytes_dtd_plus_orcid": fixed, "max_input_bytes": p["max_input_bytes"],
            "decision": span, "span_years": span_years,
            "sample_name": {"2021-2023": ic.SAMPLE_NAME, "2022-2023": ic.FALLBACK_SAMPLE_NAME}.get(span),
            "actual_bytes_counted": span_total,
            "planning_estimate_only": {"per_doi_bytes": EST_OPENALEX_PER_DOI + EST_CROSSREF_PER_DOI,
                                       "margin": EST_MARGIN, "by_owner_year": est,
                                       "estimated_total_with_enrichment": est_total,
                                       "estimate_fits": est_total <= p["max_input_bytes"],
                                       "note": "planning aid only; decides nothing"},
        },
    }
    if report["counts"]["in_scope_records"] != report["counts"]["selected_total"] + report["counts"]["excluded_total"]:
        raise ic.StopRun("internal count mismatch")
    provenance = {
        "schema": "integration-dblp-selection-provenance-v1", "sample": ic.SAMPLE_NAME, "created_utc": ic.utc_now(),
        "inputs": {"release": {"file": xmlrec["file"], "md5": xmlrec["md5"], "sha256": xmlrec["sha256"],
                               "bytes": xmlrec["bytes"]},
                   "dtd": {"file": dtdrec["file"], "md5": dtdrec["md5"], "sha256": dtdrec["sha256"], "bytes": dtdrec["bytes"]},
                   "orcid_sidecar": report["orcid_sidecar"]},
        "parameters": {k: (list(v) if isinstance(v, tuple) else v) for k, v in p.items()},
        "tool": ic.tool_identity(os.path.abspath(__file__), os.path.abspath(ic.__file__)),
    }
    stage = os.path.join(evidence_dir, f".derive-staging-{os.getpid()}")
    os.makedirs(stage)
    sd, ss = os.path.join(stage, "dblp"), os.path.join(stage, "seeds")
    for f in files:
        ic.write_new(os.path.join(sd, f["name"]), f["data"])
    ic.write_new(os.path.join(sd, sel.system_id), dtd)
    ic.write_new_json(os.path.join(sd, "selection-report.json"), report)
    ic.write_new_json(os.path.join(sd, "selection-provenance.json"), provenance)
    tsv = lambda rows: ("\n".join("\t".join(str(c) for c in row) for row in rows) + "\n").encode("utf-8")  # noqa: E731
    ic.write_new(os.path.join(sd, "selection-exclusions.tsv"),
                 tsv([("key", "element", "year", "reason", "detail")] +
                     [(e["key"], e["element"], e["year"], e["reason"], e["detail"]) for e in
                      sorted(sel.excluded, key=lambda e: e["key"])]))
    ic.write_new(os.path.join(sd, "selected-records.tsv"),
                 tsv([("year", "key", "file", "release_decompressed_offset", "bytes", "sha256", "dois")] +
                     [(r["year"], r["key"], r["file"], r["offset"], len(r["bytes"]), r["sha256"], "|".join(r["dois"]))
                      for r in sorted(sel.selected, key=lambda r: (r["year"], r["key"]))]))
    ic.write_new(os.path.join(ss, "seed-dois.tsv"), tsv([("year", "key", "position", "doi")] + seed_rows))
    ic.write_new(os.path.join(ss, "request-dois.tsv"), tsv([("owner_year", "first_key", "doi")] + request))
    os.rename(sd, os.path.join(evidence_dir, "dblp"))
    os.rename(ss, os.path.join(evidence_dir, "seeds"))
    os.rmdir(stage)
    c = report["counts"]
    print(f"records seen {c['records_seen_total']}; in scope ({KEY_PREFIX}) {c['in_scope_records']}; "
          f"selected {c['selected_total']} {per_year}; excluded {c['excluded_total']} {c['excluded_by_reason']}", file=out)
    print(f"distinct DOIs {len(owners)}; DOIs to request in span {len(request)}; files {len(files)}", file=out)
    print(f"SPAN DECISION: {span} (actual xml+dtd+orcid {span_total} of {p['max_input_bytes']} bytes); "
          f"planning estimate with enrichment {est_total} (aid only)", file=out)
    return report


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--evidence-dir", required=True)
    ap.add_argument("--execute", action="store_true", help="parse the release and write dblp/ and seeds/")
    ap.add_argument("--max-decompressed-bytes", type=int, default=DEFAULTS["max_decompressed_bytes"])
    ap.add_argument("--max-any-record-bytes", type=int, default=DEFAULTS["max_any_record_bytes"])
    ap.add_argument("--max-depth", type=int, default=DEFAULTS["max_depth"])
    ap.add_argument("--max-xml-file-bytes", type=int, default=DEFAULTS["max_xml_file_bytes"],
                    help="layout target per XML file (hadoop has no per-file dblp-xml limit; the total counts)")
    a = ap.parse_args(argv)
    params = {"max_decompressed_bytes": a.max_decompressed_bytes, "max_any_record_bytes": a.max_any_record_bytes,
              "max_depth": a.max_depth, "max_xml_file_bytes": a.max_xml_file_bytes}
    print(ic.SCALE_STATEMENT)
    if not a.execute:
        print(f"DRY-RUN: would verify {os.path.join(a.evidence_dir, 'release')} (MD5 + SHA-256), parse the release "
              f"with expat and the local DTD, and write {os.path.join(a.evidence_dir, 'dblp')}/ and "
              f"{os.path.join(a.evidence_dir, 'seeds')}/ (refused if either exists)")
        print(f"DRY-RUN: rule key prefix {KEY_PREFIX}, years {YEARS[0]}-{YEARS[-1]}, <{ELEMENT}>, no publtype, "
              f"valid doi.org <ee>; fallback {FALLBACK_YEARS[0]}-{FALLBACK_YEARS[-1]} on actual bytes only")
        print(f"DRY-RUN: limits {json.dumps(dict(DEFAULTS, **params), sort_keys=True)}")
        print("DRY-RUN: offline step; no network access performed.")
        return 0
    try:
        report = derive(a.evidence_dir, params)
    except ic.StopRun as e:
        print(f"STOP: {e}", file=sys.stderr)
        return 1
    return 3 if report["span_decision"]["decision"] == "stop" else 0


if __name__ == "__main__":
    sys.exit(main())
