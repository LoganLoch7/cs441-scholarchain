#!/usr/bin/env bash
# ScholarChain datasets: Crossref enrichment sample, driven by the DBLP seed DOIs.
# Owner: dataset-engineer. Dry-run by default; pass --execute to contact the network.
#
# One GET to the public Crossref REST API (no sign-up, no token, no mailto):
#   /works?filter=doi:<d1>,doi:<d2>,...&rows=<n>&select=<fields>
# Repeated filters with the same name are ORed. `select` keeps a bounded field
# set and deliberately EXCLUDES `abstract`: Crossref states that abstracts may be
# subject to publisher or author copyright, unlike the rest of the metadata.
set -euo pipefail
# shellcheck source=lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

usage() {
  cat <<'EOF'
Usage: sample-crossref.sh [--dry-run | --execute]
  Reads datasets/samples/dblp/seed-dois.txt (at most 100 DOIs).
  Default is --dry-run: print the GET, touch nothing.
  --execute  one bounded GET (cap 1 MB), rewrite datasets/samples/crossref/.
EOF
}

sc_parse_common_flags "$@"
DS="$(sc_datasets_dir)"
SEED="$DS/samples/dblp/seed-dois.txt"
OUT="$DS/samples/crossref"
SELECT="DOI,type,title,author,issued,published,container-title,event,publisher,member,prefix,page,ISBN,ISSN,references-count,is-referenced-by-count,license,update-to,relation"
[[ -f "$SEED" ]] || sc_die "missing $SEED (run sample-dblp.sh --execute first)"

mapfile -t DOIS < <(grep -v '^#' "$SEED" | sed '/^$/d')
N="${#DOIS[@]}"
(( N >= 1 && N <= 100 )) || sc_die "seed DOI count $N outside 1..100"
FILTER=""
for d in "${DOIS[@]}"; do
  [[ "$d" =~ ^10\.[0-9]{4,9}/[^[:space:],]+$ ]] || sc_die "unexpected DOI form: $d"
  FILTER="${FILTER:+$FILTER,}doi:$d"
done
URL="https://api.crossref.org/works?filter=${FILTER}&rows=${N}&select=${SELECT}"

S="$OUT"
if [[ "$SC_EXECUTE" -eq 1 ]]; then sc_stage_begin; S="$SC_STAGE"; : > "$S/PROVENANCE.tsv"; fi
sc_get "$URL" "$S/crossref-works-by-dblp-doi.json" 1000000 "$S/PROVENANCE.tsv" \
  -H 'Accept: application/json'
if [[ "$SC_EXECUTE" -ne 1 ]]; then echo "DRY-RUN: no network access performed."; exit 0; fi
python3 -I -c 'import json,sys; d=json.load(open(sys.argv[1],encoding="utf-8")); assert d["status"]=="ok" and d["message"]["items"], "unexpected Crossref response"' \
  "$S/crossref-works-by-dblp-doi.json" || sc_die "Crossref response failed the shape check; nothing committed"
printf '#seed\t%s\t%s\n' "samples/dblp/seed-dois.txt" "$(sc_sha256 "$SEED")" >> "$S/PROVENANCE.tsv"
sc_stage_commit "$OUT" crossref-works-by-dblp-doi.json
sc_log "Crossref sample written to $OUT"
