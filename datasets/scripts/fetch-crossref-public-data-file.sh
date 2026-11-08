#!/usr/bin/env bash
# ScholarChain datasets: Crossref public data file. HUMAN-RUN ONLY, INSTRUCTIONS ONLY.
# Owner: dataset-engineer. This script never downloads anything, with or without flags.
#
# Observed 2026-11-07 (www.crossref.org/services/metadata-retrieval/public-data-file/):
#   "2026 Public data file" -> https://doi.org/10.13003/nggf-vt1j
#   -> Academic Torrents "March 2026 Public Data File from Crossref",
#      infohash b5ee0e102689b3e67023dd024694c0f5f124646f, 223.05GB, 35909 files (*.jsonl.gz)
#   Crossref blog (doi:10.64000/7s70g-drz77): "The complete, compressed files are 208 GB."
#   (the two size statements differ; probably GB versus GiB, UNRESOLVED)
#   The blog also says the file is available "directly from AWS"; that bucket and its
#   access terms are UNRESOLVED.
# A BitTorrent client is required; Academic Torrents shows an "I accept the terms"
# step, which is a human decision.
set -euo pipefail
# shellcheck source=lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
usage() { echo "Usage: fetch-crossref-public-data-file.sh [--dry-run]   (prints human instructions only)"; }
sc_parse_common_flags "$@"
if [[ "$SC_EXECUTE" -eq 1 ]]; then
  sc_log "REFUSED: the Crossref public data file is a 200+ GB torrent; download it by hand (instructions below)."
fi
cat <<'EOF'
HUMAN-RUN steps for the Crossref March 2026 public data file:
  1. Read the Academic Torrents terms at
     https://academictorrents.com/details/b5ee0e102689b3e67023dd024694c0f5f124646f
  2. Download with a BitTorrent client into a directory OUTSIDE the repository.
     The BitTorrent piece hashes verify integrity during the download.
  3. Record integrity locally:  find <dir> -name '*.jsonl.gz' -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS
  4. Validate:  sha256sum -c SHA256SUMS ; gzip -t on each part (human only)
  5. Bounded subset for ScholarChain: keep only records whose DOI is in the selected DBLP
     subset (DOI join; see dataset-manifest.yaml subset_profiles).
For small bounded samples use scripts/sample-crossref.sh (public REST API) instead.
No network access performed.
EOF
