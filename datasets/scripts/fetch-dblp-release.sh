#!/usr/bin/env bash
# ScholarChain datasets: download one pinned dblp monthly XML release. HUMAN-RUN ONLY.
# Owner: dataset-engineer. Dry-run by default.
#
# Release listing (observed 2026-11-07): https://dblp.org/xml/release/ redirects to
#   https://drops.dagstuhl.de/entities/collection/10.4230/dblp.xml
# Pinned release: DOI 10.4230/dblp.xml.2026-11-01, file dblp-2026-11-01.xml.gz,
#   "Filesize: 1.03 GB", publisher MD5 18ad5db59592406ec74289975c4b44cb, CC0 1.0.
# The download is a ~1 GB gzip file. This script never decompresses it. With --execute it
# checks the downloaded file's MD5 against the publisher MD5 (the only publisher checksum)
# and writes a local .sha256 record (proves only "unchanged since download").
set -euo pipefail
# shellcheck source=lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

RELEASE="2026-11-01"
EXPECTED_MD5="18ad5db59592406ec74289975c4b44cb"
MAX_BYTES=1200000000
DEST=""

usage() {
  cat <<EOF
Usage: fetch-dblp-release.sh [--dry-run | --execute] --dest DIR [--max-bytes N]
  Pinned release: $RELEASE (publisher MD5 $EXPECTED_MD5).
  --dest DIR     download directory OUTSIDE the repository (required for --execute)
  --max-bytes N  hard size cap (default $MAX_BYTES)
  --execute      perform the download (HUMAN terminal only; refused inside Claude Code)
EOF
}

ARGS=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --dest) DEST="${2:-}"; shift 2 ;;
    --max-bytes) MAX_BYTES="${2:-}"; shift 2 ;;
    *) ARGS+=("$1"); shift ;;
  esac
done
sc_parse_common_flags "${ARGS[@]+"${ARGS[@]}"}"
[[ "$MAX_BYTES" =~ ^[0-9]+$ ]] || sc_die "--max-bytes must be an integer"
YEAR="${RELEASE%%-*}"
BASE="https://drops.dagstuhl.de/storage/artifacts/dblp/xml/$YEAR"
FILE="dblp-$RELEASE.xml.gz"

if [[ "$SC_EXECUTE" -eq 1 ]]; then
  [[ -n "$DEST" ]] || sc_die "--dest DIR is required"
  sc_require_human_session
  DEST="$(sc_require_outside_repo "$DEST")"
else
  DEST="${DEST:-<dest outside repo>}"
fi

sc_download_bulk "$BASE/$FILE.md5" "$DEST/$FILE.md5" 4096
sc_download_bulk "https://dblp.org/xml/dblp.dtd" "$DEST/dblp.dtd" 100000
sc_download_bulk "$BASE/$FILE" "$DEST/$FILE" "$MAX_BYTES"

if [[ "$SC_EXECUTE" -eq 1 ]]; then
  # The publisher provides only MD5. Compare the first 32 characters of its .md5 file (the file
  # name written inside it is not relied on), the pinned value, and the MD5 of the downloaded bytes.
  pub="$(cut -c1-32 "$DEST/$FILE.md5")"
  [[ "$pub" == "$EXPECTED_MD5" ]] || sc_die "publisher MD5 file says $pub, manifest pins $EXPECTED_MD5"
  got="$(md5sum "$DEST/$FILE" | cut -c1-32)"
  [[ "$got" == "$EXPECTED_MD5" ]] || sc_die "downloaded file MD5 $got != publisher MD5 $EXPECTED_MD5"
  sc_log "publisher MD5 verified for the downloaded file: $got"
fi
cat <<EOF
Integrity notes:
  * Publisher checksum: MD5 only ($FILE.md5). This is the check against the publisher.
  * $FILE.sha256 is written by this script from the downloaded bytes. It proves only that
    the file is unchanged since download; it is not a publisher checksum.
The exact human command block for the native XML sample is in dataset-manifest.yaml
(datasets.dblp.inputs[dblp-native-xml-sample].human_command_block).
EOF
if [[ "$SC_EXECUTE" -ne 1 ]]; then echo "DRY-RUN: no network access performed."; fi
