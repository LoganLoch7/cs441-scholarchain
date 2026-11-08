#!/usr/bin/env bash
# ScholarChain datasets: one file of the ORCID Public Data File 2026. HUMAN-RUN ONLY.
# Owner: dataset-engineer. Dry-run by default.
#
# Observed 2026-11-07 via https://api.figshare.com/v2/articles/34697766:
#   "ORCID Public Data File 2026", DOI 10.23640/07243.34697766.v1, licence CC0,
#   snapshot of public data "as of October 13, 2026", published 2026-10-22T08:03:59Z.
# File table below (name, figshare file id, bytes, md5) is copied from that response.
# These are tar.gz archives of 20-57 GB each; never decompressed here.
set -euo pipefail
# shellcheck source=lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

FILES="ORCID_2026_10_summaries.tar.gz 70342863 57290954546 a55a16fe0b292bda03cc6016546c8984
ORCID_2026_10_activities_0.tar.gz 70335732 22873370376 b4408eaed823afbd42d6a800b01c821c
ORCID_2026_10_activities_1.tar.gz 70342284 20750970476 17fd95ff1cd557902e219e6e5e1c3f9c
ORCID_2026_10_activities_2.tar.gz 70342578 20472804989 21c7be85e944d8a0a9580e29c617cdaa
ORCID_2026_10_activities_3.tar.gz 70335711 21754893809 c350088e3653d51ff7f39467bf338bb1
ORCID_2026_10_activities_4.tar.gz 70335720 22288197758 483d5a5c63bc5ec8f8bf88d0d92e41bd
ORCID_2026_10_activities_5.tar.gz 70346007 21736843783 99ebd6b33c5d6ed39cbd62fae7550c89
ORCID_2026_10_activities_6.tar.gz 70335660 20123581975 87a4b05d567436110b01b916a8c119fa
ORCID_2026_10_activities_7.tar.gz 70342662 21116685124 378338721f5d913cb231a0fee0bb114e
ORCID_2026_10_activities_8.tar.gz 70335666 20418791870 3d14bdda9e5ebb8c94b0701c99c9bb7f
ORCID_2026_10_activities_9.tar.gz 70342671 21591658921 54f6739ed5de832fc32b79df6a39daf6
ORCID_2026_10_activities_X.tar.gz 70335672 20540018885 ba665d7d3471ac873d1d7b4ed93d3a1f"

NAME=""; DEST=""
usage() {
  cat <<'EOF'
Usage: fetch-orcid-public-data-file.sh [--dry-run | --execute] --file NAME --dest DIR
  NAME is one of the 12 ORCID_2026_10_*.tar.gz files (see script header); no default.
  --execute downloads exactly that file (HUMAN terminal only), checks the figshare MD5
  and writes NAME.sha256. Extraction is a human-run tar command and is not done here.
EOF
}
ARGS=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --file) NAME="${2:-}"; shift 2 ;;
    --dest) DEST="${2:-}"; shift 2 ;;
    *) ARGS+=("$1"); shift ;;
  esac
done
sc_parse_common_flags "${ARGS[@]+"${ARGS[@]}"}"
if [[ -z "$NAME" ]]; then
  printf '%s\n' "$FILES"
  echo "DRY-RUN: no --file given; nothing selected. No network access performed."
  exit 0
fi
LINE="$(printf '%s\n' "$FILES" | awk -v n="$NAME" '$1==n')"
[[ -n "$LINE" ]] || sc_die "unknown file $NAME"
read -r _ FID SIZE MD5 <<<"$LINE"
if [[ "$SC_EXECUTE" -eq 1 ]]; then
  [[ -n "$DEST" ]] || sc_die "--dest DIR is required"
  sc_require_human_session
  DEST="$(sc_require_outside_repo "$DEST")"
else
  DEST="${DEST:-<dest outside repo>}"
fi
sc_download_bulk "https://ndownloader.figshare.com/files/$FID" "$DEST/$NAME" "$SIZE"
if [[ "$SC_EXECUTE" -eq 1 ]]; then
  got="$(md5sum "$DEST/$NAME" | cut -c1-32)"
  [[ "$got" == "$MD5" ]] || sc_die "MD5 mismatch: $got != $MD5"
  sc_log "MD5 verified: $MD5"
else
  echo "DRY-RUN: expected $SIZE bytes, md5 $MD5. No network access performed."
fi
