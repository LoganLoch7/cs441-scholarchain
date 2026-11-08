#!/usr/bin/env bash
# ScholarChain datasets: ORCID enrichment sample via the ORCID public (anonymous) API.
# Owner: dataset-engineer. Dry-run by default.
#
# STATUS: HUMAN-RUN step. The human accepted the ORCID Public APIs Terms of Service
# (last updated 23 October 2024) for this non-commercial course project on 2026-11-08 and
# authorised a bounded sample of at most 10 iDs. Those terms "create a binding agreement
# between you and us" (non-commercial licence; limited licence to "Registry data marked
# public subject to these Terms"; New York AAA arbitration). Data obtained this way is NOT
# covered by the CC0 waiver of the annual Public Data File.
# --execute requires BOTH:
#   * SCHOLARCHAIN_ORCID_API_TERMS_ACCEPTED=accepted-by-human, set by the human (exit 3 without it)
#   * a human terminal: refused inside an agent session (sc_require_human_session, exit 2)
# An agent never sets the flag and never runs --execute.
#
# Selection (deterministic, documented rule): from datasets/samples/orcid/orcid-candidates.json
#   take the candidates whose ORCID checksum is valid (ISO 7064 MOD 11-2, field checksum_valid),
#   sort them by iD, and keep the first --max (default 10, HARD LIMIT 10 per the human's
#   2026-11-08 ruling). The selected iDs and the SHA-256 of the candidates file are written
#   as #selection lines into the raw PROVENANCE.tsv / committed raw-retrieval-log.tsv.
# Per iD three GETs (each capped at 1 MB) into --raw-dir, which MUST be outside the repo:
#   https://pub.orcid.org/v3.0/<iD>/personal-details
#   https://pub.orcid.org/v3.0/<iD>/works
#   https://pub.orcid.org/v3.0/<iD>/employments
# Raw responses are never committed. minimise_orcid.py keeps only the iD, the
# public name, work DOIs and employment organisation name + identifier, and writes
# datasets/samples/orcid/orcid-minimised.json.
set -euo pipefail
# shellcheck source=lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

usage() {
  cat <<'EOF'
Usage: sample-orcid.sh [--dry-run | --execute] --raw-dir DIR [--max N]
  Default is --dry-run: print the GETs, touch nothing.
  --execute additionally requires SCHOLARCHAIN_ORCID_API_TERMS_ACCEPTED=accepted-by-human
  (human decision; see the header of this script). Exit code 3 = BLOCKED.
EOF
}

RAW=""
MAX=10
ARGS=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --raw-dir) RAW="${2:-}"; shift 2 ;;
    --max) MAX="${2:-}"; shift 2 ;;
    *) ARGS+=("$1"); shift ;;
  esac
done
sc_parse_common_flags "${ARGS[@]+"${ARGS[@]}"}"
DS="$(sc_datasets_dir)"
CAND="$DS/samples/orcid/orcid-candidates.json"
[[ "$MAX" =~ ^[0-9]+$ ]] && (( MAX >= 1 && MAX <= 10 )) || sc_die "--max must be 1..10 (human ruling: at most 10 iDs)"
[[ -f "$CAND" ]] || sc_die "missing $CAND (run derive_orcid_candidates.py)"

if [[ "$SC_EXECUTE" -eq 1 && "${SCHOLARCHAIN_ORCID_API_TERMS_ACCEPTED:-}" != "accepted-by-human" ]]; then
  sc_log "BLOCKED: ORCID Public APIs Terms of Service not accepted by the human (see script header)."
  exit 3
fi
if [[ "$SC_EXECUTE" -eq 1 ]]; then
  # Review O1: the acceptance flag must come from a human terminal; refuse inside an agent
  # session even when the flag variable is present (before any directory or request).
  sc_require_human_session
fi
if [[ -z "$RAW" ]]; then
  if [[ "$SC_EXECUTE" -eq 1 ]]; then sc_die "--raw-dir DIR is required"; fi
  RAW="<raw-dir outside the repository>"
fi
if [[ "$SC_EXECUTE" -eq 1 ]]; then
  RAW="$(sc_require_outside_repo "$RAW")"   # physical path (pwd -P) must be outside the repository
  : > "$RAW/PROVENANCE.tsv"
fi

mapfile -t IDS < <(python3 -I -c '
import json,sys
c = [x["orcid"] for x in json.load(open(sys.argv[1], encoding="utf-8"))["candidates"] if x.get("checksum_valid") is True]
for oid in sorted(set(c))[: int(sys.argv[2])]:
    print(oid)' "$CAND" "$MAX")
(( ${#IDS[@]} >= 1 && ${#IDS[@]} <= 10 )) || sc_die "selection produced ${#IDS[@]} iDs (expected 1..10)"
echo "Selection: ${#IDS[@]} iD(s), rule = checksum-valid candidates sorted by iD, first $MAX: ${IDS[*]}"
if [[ "$SC_EXECUTE" -eq 1 ]]; then
  printf '#selection\trule=checksum-valid candidates sorted by iD, first %s\tcandidates_sha256=%s\n' "$MAX" "$(sc_sha256 "$CAND")" >> "$RAW/PROVENANCE.tsv"
  printf '#selection\tids=%s\n' "${IDS[*]}" >> "$RAW/PROVENANCE.tsv"
  printf '#terms\tORCID Public APIs Terms of Service (last updated 23 October 2024) accepted by the human for this non-commercial course project (ruling 2026-11-08); evidence id orcid-public-client-tos\n' >> "$RAW/PROVENANCE.tsv"
fi
for id in "${IDS[@]}"; do
  [[ "$id" =~ ^[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9X]$ ]] || sc_die "bad iD $id"
  for part in personal-details works employments; do
    sc_get "https://pub.orcid.org/v3.0/$id/$part" "$RAW/$id.$part.json" 1000000 "$RAW/PROVENANCE.tsv" \
      -H 'Accept: application/vnd.orcid+json'
    if [[ "$SC_EXECUTE" -eq 1 ]]; then sleep 1; fi
  done
done
if [[ "$SC_EXECUTE" -ne 1 ]]; then echo "DRY-RUN: no network access performed."; exit 0; fi
# Stage the minimised output; move it into the repository only on success.
sc_stage_begin
python3 -I "$DS/scripts/minimise_orcid.py" --raw-dir "$RAW" --out "$SC_STAGE/orcid-minimised.json" "${IDS[@]}" \
  || sc_die "minimisation failed; nothing committed"
(( $(sc_bytes "$SC_STAGE/orcid-minimised.json") <= 1000000 )) || sc_die "minimised output exceeds 1 MB; nothing committed"
# Retrieval log (URL, time, status, bytes, sha256 of each RAW response, which is not committed).
cp "$RAW/PROVENANCE.tsv" "$SC_STAGE/raw-retrieval-log.tsv"
mkdir -p "$DS/samples/orcid"
mv -f "$SC_STAGE/orcid-minimised.json" "$DS/samples/orcid/orcid-minimised.json"
mv -f "$SC_STAGE/raw-retrieval-log.tsv" "$DS/samples/orcid/raw-retrieval-log.tsv"
sc_log "ORCID minimised sample written; raw responses stay in $RAW (never commit them)"
