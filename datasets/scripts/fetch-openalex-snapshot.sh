#!/usr/bin/env bash
# ScholarChain datasets: bounded download of OpenAlex snapshot part files. HUMAN-RUN ONLY.
# Owner: dataset-engineer. Dry-run by default.
#
# Snapshot: s3://openalex (public, anonymous, --no-sign-request). Release 2026-10-14
# (RELEASE_NOTES.txt; data/jsonl/works/manifest.json "date": "2026-10-14",
# record_count 464765485, content_length 675298563638). Each quarterly release
# REPLACES the bucket contents in place, so an older release cannot be re-downloaded.
#
# Selection is by manifest entries only: --entity, an optional --partition-prefix
# (e.g. updated_date=2026-10), --max-files and a hard --max-bytes budget computed
# from the manifest content_length values BEFORE anything is downloaded.
# Part files are gzip JSON Lines; this script never decompresses them.
set -euo pipefail
# shellcheck source=lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

ENTITY="works"; PREFIX=""; MAX_FILES=1; MAX_BYTES=2000000000; DEST=""; MANIFEST=""
usage() {
  cat <<EOF
Usage: fetch-openalex-snapshot.sh [--dry-run | --execute] --manifest FILE [--entity E]
         [--partition-prefix P] [--max-files N] [--max-bytes N] --dest DIR
  --manifest FILE  a local copy of data/jsonl/<entity>/manifest.json, saved by the human from
                   https://openalex.s3.amazonaws.com/data/jsonl/<entity>/manifest.json (about 360 KB for works)
  Plans the first N manifest entries (manifest order) under the prefix; refuses if
  their summed content_length exceeds --max-bytes. --execute needs the AWS CLI and
  a HUMAN terminal (refused inside Claude Code).
EOF
}
ARGS=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --entity) ENTITY="${2:-}"; shift 2 ;;
    --partition-prefix) PREFIX="${2:-}"; shift 2 ;;
    --max-files) MAX_FILES="${2:-}"; shift 2 ;;
    --max-bytes) MAX_BYTES="${2:-}"; shift 2 ;;
    --dest) DEST="${2:-}"; shift 2 ;;
    --manifest) MANIFEST="${2:-}"; shift 2 ;;
    *) ARGS+=("$1"); shift ;;
  esac
done
sc_parse_common_flags "${ARGS[@]+"${ARGS[@]}"}"
[[ "$ENTITY" =~ ^[a-z-]+$ ]] || sc_die "bad --entity"
[[ "$MAX_FILES" =~ ^[0-9]+$ && "$MAX_BYTES" =~ ^[0-9]+$ ]] || sc_die "integers required"
if [[ -z "$MANIFEST" ]]; then
  echo "DRY-RUN: no --manifest given; nothing to plan. No network access performed."
  exit 0
fi
[[ -f "$MANIFEST" ]] || sc_die "manifest not found: $MANIFEST"

# --partition-prefix is matched textually inside the entity prefix; keep it a plain relative fragment.
[[ -z "$PREFIX" || "$PREFIX" =~ ^[A-Za-z0-9_=.-]+(/[A-Za-z0-9_=.-]+)*/?$ ]] || sc_die "bad --partition-prefix"
[[ "$PREFIX" != *..* ]] || sc_die "bad --partition-prefix (contains ..)"

# Plan lines: "#summary" then "<url><TAB><relative path><TAB><content_length>".
# Every manifest path is normalised and rejected if it is absolute, contains "."/".."/empty
# segments, a backslash or control characters, or leaves data/jsonl/<entity>/ (review F12).
mapfile -t PLAN < <(python3 -I - "$MANIFEST" "$ENTITY" "$PREFIX" "$MAX_FILES" "$MAX_BYTES" <<'PY'
import json, posixpath, re, sys
m = json.load(open(sys.argv[1], encoding="utf-8"))
entity, prefix, nmax, bmax = sys.argv[2], sys.argv[3], int(sys.argv[4]), int(sys.argv[5])
if m.get("entity") != entity:
    sys.exit(f"manifest entity {m.get('entity')!r} != {entity!r}")
root = "s3://openalex/"
base = f"data/jsonl/{entity}/"
sel = []
for f in m["files"]:
    url = f["url"]
    if not url.startswith(root):
        sys.exit(f"manifest url outside s3://openalex/: {url!r}")
    rel = url[len(root):]
    segs = rel.split("/")
    if (rel.startswith("/") or "\\" in rel or re.search(r"[\x00-\x1f\x7f]", rel)
            or any(s in ("", ".", "..") for s in segs) or posixpath.normpath(rel) != rel
            or not rel.startswith(base)):
        sys.exit(f"unsafe manifest path rejected: {rel!r}")
    if rel.startswith(base + prefix):
        sel.append((url, rel, int(f["meta"]["content_length"]), int(f["meta"]["record_count"])))
sel = sel[:nmax]
total = sum(s[2] for s in sel)
if total > bmax:
    sys.exit(f"planned {total} bytes exceeds --max-bytes {bmax}")
print(f"#manifest_date={m.get('date')} files={len(sel)} bytes={total} records={sum(s[3] for s in sel)}")
for url, rel, size, _ in sel:
    print(f"{url}\t{rel}\t{size}")
PY
)
[[ "${#PLAN[@]}" -ge 1 ]] || sc_die "no download plan (unsafe path, byte budget exceeded or manifest mismatch; see message above)"
printf '%s\n' "${PLAN[0]}"
for line in "${PLAN[@]:1}"; do
  IFS=$'\t' read -r _u rel _s <<<"$line"
  sc_safe_relpath "$rel" || sc_die "unsafe path rejected: $rel"
done
if [[ "$SC_EXECUTE" -ne 1 ]]; then
  for line in "${PLAN[@]:1}"; do
    IFS=$'\t' read -r u rel size <<<"$line"
    echo "DRY-RUN: would run: aws s3 cp --no-sign-request $u <dest>/$rel ($size bytes)"
  done
  echo "DRY-RUN: no network access performed."
  exit 0
fi
[[ -n "$DEST" ]] || sc_die "--dest DIR is required"
sc_require_human_session
command -v aws >/dev/null || sc_die "AWS CLI not found"
DEST="$(sc_require_outside_repo "$DEST")"
for line in "${PLAN[@]:1}"; do
  IFS=$'\t' read -r u rel size <<<"$line"
  sc_require_within "$DEST" "$rel"            # physical-path check before mkdir (R4)
  mkdir -p "$DEST/$(dirname "$rel")"
  sc_require_within "$DEST" "$rel"            # and again after mkdir
  if [[ ! -e "$DEST/$rel" ]]; then
    aws s3 cp --no-sign-request "$u" "$DEST/$rel.part" || { rm -f "$DEST/$rel.part"; sc_die "download failed: $u"; }
    got="$(sc_bytes "$DEST/$rel.part")"
    [[ "$got" == "$size" ]] || { rm -f "$DEST/$rel.part"; sc_die "size $got != manifest content_length $size for $rel"; }
    mv "$DEST/$rel.part" "$DEST/$rel"
  fi
  sc_update_sums "$DEST/SHA256SUMS" "$DEST" "$rel"   # idempotent: one line per path
done
echo "HUMAN-RUN validation: (cd $DEST && sha256sum -c SHA256SUMS && gzip -t <each part file>)"
