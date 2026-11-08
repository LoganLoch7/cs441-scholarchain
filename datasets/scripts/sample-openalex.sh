#!/usr/bin/env bash
# ScholarChain datasets: OpenAlex enrichment sample, driven by the DBLP seed DOIs.
# Owner: dataset-engineer. Dry-run by default; pass --execute to contact the network.
#
# One keyless GET to the OpenAlex API (help.openalex.org: "you can make basic
# queries with no key at all"; 10 requests/s without a key):
#   /works?filter=doi:<d1>|<d2>|...&per-page=<n>&select=<fields>
# No api_key and no mailto are sent.
set -euo pipefail
# shellcheck source=lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

usage() {
  cat <<'EOF'
Usage: sample-openalex.sh [--dry-run | --execute]
  Reads datasets/samples/dblp/seed-dois.txt (at most 100 DOIs).
  Default is --dry-run: print the GET, touch nothing.
  --execute  one bounded GET (cap 1 MB), rewrite datasets/samples/openalex/.
EOF
}

sc_parse_common_flags "$@"
DS="$(sc_datasets_dir)"
SEED="$DS/samples/dblp/seed-dois.txt"
OUT="$DS/samples/openalex"
SELECT="id,doi,display_name,publication_year,type,ids,authorships,primary_location"
[[ -f "$SEED" ]] || sc_die "missing $SEED (run sample-dblp.sh --execute first)"

mapfile -t DOIS < <(grep -v '^#' "$SEED" | sed '/^$/d')
N="${#DOIS[@]}"
(( N >= 1 && N <= 100 )) || sc_die "seed DOI count $N outside 1..100"
FILTER=""
for d in "${DOIS[@]}"; do
  [[ "$d" =~ ^10\.[0-9]{4,9}/[^[:space:]|,]+$ ]] || sc_die "unexpected DOI form: $d"
  FILTER="${FILTER:+$FILTER|}$d"
done
URL="https://api.openalex.org/works?filter=doi:${FILTER}&per-page=${N}&select=${SELECT}"

S="$OUT"
if [[ "$SC_EXECUTE" -eq 1 ]]; then sc_stage_begin; S="$SC_STAGE"; : > "$S/PROVENANCE.tsv"; fi
sc_get "$URL" "$S/openalex-works-by-dblp-doi.json" 1000000 "$S/PROVENANCE.tsv" \
  -H 'Accept: application/json'
if [[ "$SC_EXECUTE" -ne 1 ]]; then echo "DRY-RUN: no network access performed."; exit 0; fi
python3 -I -c 'import json,sys; d=json.load(open(sys.argv[1],encoding="utf-8")); assert d["results"], "unexpected OpenAlex response"' \
  "$S/openalex-works-by-dblp-doi.json" || sc_die "OpenAlex response failed the shape check; nothing committed"
printf '#seed\t%s\t%s\n' "samples/dblp/seed-dois.txt" "$(sc_sha256 "$SEED")" >> "$S/PROVENANCE.tsv"
sc_stage_commit "$OUT" openalex-works-by-dblp-doi.json
sc_log "OpenAlex sample written to $OUT"
