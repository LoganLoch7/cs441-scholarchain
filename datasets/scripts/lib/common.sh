#!/usr/bin/env bash
# ScholarChain datasets: shared helpers for bounded retrieval scripts.
# Owner: dataset-engineer. Source this file; do not execute it.
#
# Safety contract (every script that sources this file):
#   * DRY-RUN BY DEFAULT. Without --execute nothing touches the network; the
#     script only prints the exact requests it would make. check_scripts.sh
#     proves this with stub curl/aws binaries that fail if they are invoked.
#   * Every response is size-capped (curl --max-filesize plus a post-check).
#   * Every response gets a SHA-256 and a provenance line (URL, UTC time,
#     HTTP status, bytes).
#   * No credentials, API keys or e-mail addresses are sent.
#   * Only hosts in SC_ALLOWED_HOSTS may be contacted.
#   * No decompression happens here, in any form.
#
# Redirect policy (documented choice, review finding F12):
#   * sc_get (agent-run bounded samples): redirects are NOT followed. curl runs
#     without -L and with --max-redirs 0; any 3xx answer fails closed and its
#     Location is reported. The sample endpoints (sparql.dblp.org/sparql,
#     api.crossref.org/works, api.openalex.org/works, pub.orcid.org/v3.0) were
#     used without redirects on 2026-11-07.
#   * sc_download_bulk (HUMAN-RUN bulk files): redirects are followed MANUALLY
#     (human ruling D, 2026-11-08). Every request uses --max-redirs 0 (curl never
#     follows a redirect itself). On a 3xx answer the Location (curl
#     %{redirect_url}) is read and must be https with a host in SC_ALLOWED_HOSTS or
#     SC_ALLOWED_REDIRECT_HOSTS BEFORE it is requested; at most SC_MAX_REDIRECTS
#     hops are followed; any other status fails. So no byte is ever requested from
#     a host outside the allow-list. File-download URLs (figshare ndownloader,
#     DROPS storage) may redirect to storage hosts; none has been observed, so
#     SC_ALLOWED_REDIRECT_HOSTS is empty and such a download stops at the first
#     unlisted Location, printing it for the human to review (open item
#     bulk-redirect-hosts).

if [[ -n "${SC_COMMON_LOADED:-}" ]]; then return 0; fi
SC_COMMON_LOADED=1

SC_USER_AGENT="ScholarChain-course-project/0.1 (bounded metadata sample; dataset-engineer)"
SC_ALLOWED_HOSTS="dblp.org sparql.dblp.org api.crossref.org api.openalex.org pub.orcid.org drops.dagstuhl.de openalex.s3.amazonaws.com api.figshare.com ndownloader.figshare.com"
SC_ALLOWED_REDIRECT_HOSTS=""
SC_EXECUTE=0
SC_STAGE=""

sc_log() { printf '[%s] %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*" >&2; }
sc_die() { sc_log "ERROR: $*"; exit 2; }

sc_datasets_dir() {
  # Absolute path of the datasets/ directory that contains this library.
  local here
  here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)" || exit 2
  (cd "$here/../.." && pwd) || exit 2
}

sc_sha256() { sha256sum "$1" | cut -c1-64; }
sc_bytes() { wc -c < "$1" | tr -d ' '; }

# sc_url_strict URL -> prints the host and returns 0 only for a strictly formed URL:
#   https://HOST[:PORT][/PATH-AND-QUERY]
# HOST is lower-case letters, digits, dots and hyphens. The whole URL may not contain
# '#', '\', '@', whitespace or control characters, so userinfo and fragment tricks such
# as https://evil.example#@drops.dagstuhl.de/x are REFUSED rather than parsed (review N1).
# Returns 1 (prints nothing) for anything else.
sc_url_strict() {
  local url="$1"
  [[ "$url" =~ [[:cntrl:][:space:]#@\\] ]] && return 1
  [[ "$url" =~ ^https://([a-z0-9]([a-z0-9.-]*[a-z0-9])?)(:[0-9]{1,5})?(/[^[:space:]]*)?$ ]] || return 1
  [[ "${BASH_REMATCH[1]}" != *..* ]] || return 1
  printf '%s\n' "${BASH_REMATCH[1]}"
}

# sc_host_of URL -> host of a strictly formed URL, or empty output for anything else.
sc_host_of() {
  sc_url_strict "$1" || true
}

# sc_host_allowed HOST [extra allowed hosts...] -> 0 if listed, 1 otherwise (empty never matches).
sc_host_allowed() {
  local host="$1"; shift
  [[ -n "$host" ]] || return 1
  case " $SC_ALLOWED_HOSTS $* " in
    *" $host "*) return 0 ;;
    *) return 1 ;;
  esac
}

sc_check_host() {
  local host
  host="$(sc_url_strict "$1")" || sc_die "URL refused (not a strict https URL, or contains # \\ @ whitespace or control characters): $1"
  sc_host_allowed "$host" || sc_die "host '$host' is not in the allow-list"
}

# sc_redirect_allowed URL -> 0 if URL is a strict https URL whose host is in SC_ALLOWED_HOSTS
# or SC_ALLOWED_REDIRECT_HOSTS, 1 otherwise. Checked BEFORE a redirect target is requested.
sc_redirect_allowed() {
  local url="$1" host
  host="$(sc_url_strict "$url")" || return 1
  # shellcheck disable=SC2086
  sc_host_allowed "$host" $SC_ALLOWED_REDIRECT_HOSTS
}

# sc_safe_relpath REL -> 0 if REL is a plain relative path that cannot escape
# its base directory: non-empty, not absolute, no empty/"."/".." segments,
# no backslash, no control characters. 1 otherwise.
sc_safe_relpath() {
  local rel="$1" seg
  [[ -n "$rel" && "$rel" != /* && "$rel" != *\\* && "$rel" != *$'\n'* ]] || return 1
  [[ "$rel" =~ [[:cntrl:]] ]] && return 1
  [[ "$rel" != */ ]] || return 1
  local -a parts
  IFS=/ read -r -a parts <<< "$rel"
  for seg in "${parts[@]}"; do
    [[ -n "$seg" && "$seg" != "." && "$seg" != ".." ]] || return 1
  done
  return 0
}

# sc_update_sums SUMS_FILE BASE_DIR REL
# Idempotently record "sha256  REL" in SUMS_FILE: any earlier line for REL is
# replaced, lines are kept sorted by path, the file is rewritten atomically.
sc_update_sums() {
  local sums="$1" base="$2" rel="$3" line tmp
  sc_safe_relpath "$rel" || sc_die "unsafe path for SHA256SUMS: $rel"
  line="$(cd "$base" && sha256sum -- "$rel")" || sc_die "cannot hash $base/$rel"
  tmp="$sums.tmp.$$"
  {
    if [[ -f "$sums" ]]; then awk -v r="$rel" 'substr($0, 67) != r' "$sums"; fi
    printf '%s\n' "$line"
  } | sort -k2 > "$tmp"
  mv "$tmp" "$sums"
}

# Refuse to execute bulk (human-only) downloads inside a Claude Code session.
# This is a best-effort tripwire, not a security boundary.
sc_require_human_session() {
  if [[ -n "${CLAUDECODE:-}" || -n "${CLAUDE_CODE_ENTRYPOINT:-}" ]]; then
    sc_die "this step is HUMAN-RUN ONLY (bulk download or terms-gated retrieval); refusing inside an agent session"
  fi
}

# Staging (review robustness item): sample scripts write every response and the
# new PROVENANCE.tsv into a private temporary directory first. Only after every
# request and post-processing step succeeded does sc_stage_commit move the files
# into the sample directory, PROVENANCE.tsv last. On any failure the committed
# samples and their PROVENANCE.tsv stay untouched.
sc_stage_begin() {
  SC_STAGE="$(mktemp -d)" || sc_die "mktemp failed"
  trap 'rm -rf "$SC_STAGE"' EXIT
}

# sc_stage_commit OUT_DIR FILE... (names inside $SC_STAGE; PROVENANCE.tsv implied)
sc_stage_commit() {
  local out="$1" f; shift
  [[ -n "$SC_STAGE" && -s "$SC_STAGE/PROVENANCE.tsv" ]] || sc_die "nothing staged"
  for f in "$@"; do [[ -f "$SC_STAGE/$f" ]] || sc_die "staged file missing: $f"; done
  mkdir -p "$out"
  for f in "$@"; do mv -f "$SC_STAGE/$f" "$out/$f"; done
  mv -f "$SC_STAGE/PROVENANCE.tsv" "$out/PROVENANCE.tsv"
  sc_log "committed $# file(s) and PROVENANCE.tsv to $out"
}

# sc_get URL OUT_FILE MAX_BYTES PROV_TSV [extra curl args...]
# A GET to stdout, redirected into OUT_FILE (never curl -o). No redirects are
# followed (see policy above). Appends one provenance line to PROV_TSV:
#   file<TAB>url<TAB>retrieved_utc<TAB>http_status<TAB>content_type<TAB>bytes<TAB>sha256
sc_get() {
  local url="$1" out="$2" max="$3" prov="$4"
  shift 4
  sc_check_host "$url"
  if [[ "$SC_EXECUTE" -ne 1 ]]; then
    printf 'DRY-RUN: would GET %s -> %s (cap %s bytes, no redirects)%s\n' "$url" "$out" "$max" "${*:+ extra: $*}"
    return 0
  fi
  local t meta status rest redir ctype bytes sum tmp
  tmp="${out}.part"
  t="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  meta="$(curl -sS -g --max-redirs 0 --proto '=https' --max-time 120 --max-filesize "$max" \
          -A "$SC_USER_AGENT" -w '%{stderr}%{http_code}\t%{redirect_url}\t%{content_type}' "$@" "$url" \
          2>&1 >"$tmp")" || { rm -f "$tmp"; sc_die "curl failed for $url: $meta"; }
  status="${meta%%$'\t'*}"
  rest="${meta#*$'\t'}"
  redir="${rest%%$'\t'*}"
  ctype="${rest#*$'\t'}"
  if [[ "$status" == 3* ]]; then rm -f "$tmp"; sc_die "redirect refused (HTTP $status to '$redir') for $url"; fi
  if [[ "$status" != "200" ]]; then rm -f "$tmp"; sc_die "HTTP $status for $url"; fi
  bytes="$(sc_bytes "$tmp")"
  if (( bytes > max )); then rm -f "$tmp"; sc_die "response of $bytes bytes exceeds cap $max"; fi
  mv "$tmp" "$out"
  sum="$(sc_sha256 "$out")"
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$(basename "$out")" "$url" "$t" "$status" "$ctype" "$bytes" "$sum" >> "$prov"
  sc_log "GET $url -> $(basename "$out") status=$status bytes=$bytes sha256=$sum"
}

# Parse the common flags. Sets SC_EXECUTE. Unknown flags are fatal.
sc_parse_common_flags() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --execute) SC_EXECUTE=1 ;;
      --dry-run) SC_EXECUTE=0 ;;
      -h|--help) usage; exit 0 ;;
      *) sc_die "unknown option: $1 (see --help)" ;;
    esac
    shift
  done
}

SC_MAX_REDIRECTS=5
SC_LAST_URL=""

# sc_fetch_manual_redirects URL OUT_FILE MAX_BYTES
# GET URL into OUT_FILE without letting curl follow redirects (--max-redirs 0). A 3xx
# Location is checked with sc_redirect_allowed BEFORE it is requested; at most
# SC_MAX_REDIRECTS hops; https only; the body of a 3xx answer is discarded. Sets
# SC_LAST_URL to the URL that finally answered 200. Dies on any refusal or error.
sc_fetch_manual_redirects() {
  local url="$1" out="$2" max="$3" hop=0 meta status rest loc
  sc_check_host "$url"
  [[ "$url" == https://* ]] || sc_die "https required: $url"
  while :; do
    meta="$(curl -sS -g --max-redirs 0 --proto '=https' --max-filesize "$max" -A "$SC_USER_AGENT" \
            -w '%{stderr}%{http_code}\t%{redirect_url}\t%{content_type}' "$url" 2>&1 >"$out.part")" \
      || { rm -f "$out.part"; sc_die "request failed: $url: $meta"; }
    status="${meta%%$'\t'*}"
    rest="${meta#*$'\t'}"
    loc="${rest%%$'\t'*}"
    case "$status" in
      200)
        local got
        got="$(sc_bytes "$out.part")"
        if (( got > max )); then rm -f "$out.part"; sc_die "response of $got bytes exceeds cap $max from $url"; fi
        mv "$out.part" "$out"
        SC_LAST_URL="$url"
        return 0 ;;
      301|302|303|307|308)
        rm -f "$out.part"
        hop=$((hop + 1))
        (( hop <= SC_MAX_REDIRECTS )) || sc_die "more than $SC_MAX_REDIRECTS redirects; last Location '$loc'"
        [[ -n "$loc" ]] || sc_die "HTTP $status without a Location from $url"
        sc_redirect_allowed "$loc" \
          || sc_die "redirect target refused BEFORE request: '$loc' (host '$(sc_host_of "$loc")'; review and add to SC_ALLOWED_REDIRECT_HOSTS)"
        sc_log "redirect $hop: $url -> $loc (allowed)"
        url="$loc" ;;
      *)
        rm -f "$out.part"
        sc_die "HTTP $status for $url" ;;
    esac
  done
}

# sc_download_bulk URL OUT_FILE MAX_BYTES   (HUMAN-RUN bulk downloads only)
# No time limit, size-capped, never decompresses, writes OUT_FILE.sha256.
# Redirects are followed manually with the allow-list checked before each hop.
sc_download_bulk() {
  local url="$1" out="$2" max="$3"
  sc_check_host "$url"
  if [[ "$SC_EXECUTE" -ne 1 ]]; then
    printf 'DRY-RUN: would download %s -> %s (cap %s bytes)\n' "$url" "$out" "$max"
    return 0
  fi
  sc_require_human_session
  if [[ -e "$out" ]]; then sc_log "exists, skipping download (idempotent): $out"; else
    sc_fetch_manual_redirects "$url" "$out" "$max"
    sc_log "downloaded from $(sc_host_of "$SC_LAST_URL")"
  fi
  (cd "$(dirname "$out")" && sha256sum "$(basename "$out")" > "$(basename "$out").sha256") || exit 2
  sc_log "sha256: $(cat "$out.sha256")"
}

# sc_require_outside_repo DIR: fail if DIR resolves inside the repository. Physical
# paths (pwd -P) are compared, so a symlink cannot hide the repository (re-review R4).
sc_require_outside_repo() {
  local d repo
  repo="$(cd "$(sc_datasets_dir)/.." && pwd -P)"
  mkdir -p "$1"
  d="$(cd "$1" && pwd -P)"
  case "$d/" in "$repo"/*) sc_die "destination $d is inside the repository; full corpora are never stored in Git" ;; esac
  printf '%s\n' "$d"
}

# sc_require_within BASE REL: fail unless BASE/REL stays inside BASE after resolving
# symlinks (pwd -P). The deepest EXISTING ancestor of BASE/REL is checked before any
# directory is created, so mkdir never follows a symlink out of BASE; callers check
# again after mkdir. REL must also pass sc_safe_relpath.
sc_require_within() {
  local base rel probe phys
  base="$(cd "$1" && pwd -P)" || sc_die "base directory missing: $1"
  rel="$2"
  sc_safe_relpath "$rel" || sc_die "unsafe path rejected: $rel"
  probe="$1/$rel"
  while [[ ! -d "$probe" ]]; do probe="$(dirname "$probe")"; done
  phys="$(cd "$probe" && pwd -P)" || sc_die "cannot resolve $probe"
  case "$phys/" in "$base"/*) return 0 ;; *) sc_die "path escapes the destination via a symlink: $rel -> $phys" ;; esac
}
