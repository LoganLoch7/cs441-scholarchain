#!/usr/bin/env bash
# ScholarChain datasets: DBLP seed sample via the official dblp SPARQL service.
# Owner: dataset-engineer. Dry-run by default; pass --execute to contact the network.
#
# Why SPARQL: on 2026-11-07 dblp.org/search/publ/api and dblp.org/rec/<key>.xml
# answered automated GETs with an Anubis bot challenge (HTTP 202), which this
# project does not solve or bypass. sparql.dblp.org answered normally and states
# "all dblp metadata released as open data under CC0 1.0 license".
# The dblp XML-format sample comes from the pinned monthly release instead
# (fetch-dblp-release.sh plus extract_dblp_sample.py, both HUMAN-RUN).
#
# Selection (deterministic for one state of the live service):
#   stream https://dblp.org/streams/conf/kdd, year 2023, works with a DOI,
#   ORDER BY publication IRI, LIMIT 15; authorships of exactly those works.
# Outputs (datasets/samples/dblp/):
#   dblp-kdd2023-works.sparql.json        verbatim SPARQL JSON results
#   dblp-kdd2023-authorships.sparql.json  verbatim SPARQL JSON results
#   PROVENANCE.tsv                        url, UTC time, status, bytes, sha256
#   seed-dois.txt                         derived: sorted, lower-cased DOIs
set -euo pipefail
# shellcheck source=lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

usage() {
  cat <<'EOF'
Usage: sample-dblp.sh [--dry-run | --execute]
  Default is --dry-run: print the two SPARQL GETs, touch nothing.
  --execute  run the two bounded SPARQL queries (each response capped at 1 MB)
             and rewrite datasets/samples/dblp/.
EOF
}

sc_parse_common_flags "$@"
DS="$(sc_datasets_dir)"
OUT="$DS/samples/dblp"
Q_WORKS="$DS/scripts/queries/dblp-works.rq"
Q_AUTH="$DS/scripts/queries/dblp-authorships.rq"
ENDPOINT="https://sparql.dblp.org/sparql"
CAP=1000000
[[ -f "$Q_WORKS" && -f "$Q_AUTH" ]] || sc_die "query files missing"

# Stage everything in a private temp dir; commit only on full success.
S="$OUT"
if [[ "$SC_EXECUTE" -eq 1 ]]; then sc_stage_begin; S="$SC_STAGE"; : > "$S/PROVENANCE.tsv"; fi
sc_get "$ENDPOINT" "$S/dblp-kdd2023-works.sparql.json" "$CAP" "$S/PROVENANCE.tsv" \
  -G -H 'Accept: application/sparql-results+json' --data-urlencode "query@$Q_WORKS"
if [[ "$SC_EXECUTE" -eq 1 ]]; then sleep 2; fi
sc_get "$ENDPOINT" "$S/dblp-kdd2023-authorships.sparql.json" "$CAP" "$S/PROVENANCE.tsv" \
  -G -H 'Accept: application/sparql-results+json' --data-urlencode "query@$Q_AUTH"

if [[ "$SC_EXECUTE" -ne 1 ]]; then
  echo "DRY-RUN: query files: $Q_WORKS (sha256 $(sc_sha256 "$Q_WORKS")), $Q_AUTH (sha256 $(sc_sha256 "$Q_AUTH"))"
  echo "DRY-RUN: no network access performed."
  exit 0
fi

# Record which query text produced each response (the URL carries it encoded).
printf '#query\t%s\t%s\n' "scripts/queries/dblp-works.rq" "$(sc_sha256 "$Q_WORKS")" >> "$S/PROVENANCE.tsv"
printf '#query\t%s\t%s\n' "scripts/queries/dblp-authorships.rq" "$(sc_sha256 "$Q_AUTH")" >> "$S/PROVENANCE.tsv"

python3 -I - "$S/dblp-kdd2023-works.sparql.json" "$S/seed-dois.txt" <<'PY'
import json, sys
rows = json.load(open(sys.argv[1], encoding="utf-8"))["results"]["bindings"]
dois = set()
for r in rows:
    v = r["doi"]["value"]
    for p in ("https://doi.org/", "http://doi.org/", "https://dx.doi.org/"):
        if v.lower().startswith(p):
            v = v[len(p):]
    dois.add(v.strip().lower())
if not dois:
    sys.exit("no DOIs in the works response; refusing to commit")
with open(sys.argv[2], "w", encoding="utf-8") as f:
    f.write("# DERIVED from dblp-kdd2023-works.sparql.json by sample-dblp.sh: DOI values, prefix stripped, lower-cased, sorted.\n")
    for d in sorted(dois):
        f.write(d + "\n")
print(f"seed DOIs: {len(dois)}", file=sys.stderr)
PY
sc_stage_commit "$OUT" dblp-kdd2023-works.sparql.json dblp-kdd2023-authorships.sparql.json seed-dois.txt
sc_log "DBLP seed sample written to $OUT"
