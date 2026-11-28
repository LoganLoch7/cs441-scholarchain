#!/usr/bin/env bash
# ScholarChain datasets: static and behavioural checks for datasets/scripts.
# Owner: dataset-engineer. Local only; never contacts the network.
#
#  1. bash -n on every *.sh under datasets/scripts
#  2. shellcheck on every *.sh, only if already installed (otherwise reported NOT RUN)
#  3. Python syntax of every *.py via ast.parse (no __pycache__ is written)
#  4. Negative network test: every fetch-*.sh and sample-*.sh run WITHOUT flags, with stub
#     curl/aws/wget first on PATH (each stub records its invocation and exits 99) and
#     proxies pointed at a closed local port. PASS requires exit 0, no stub invocation,
#     and an unchanged datasets/samples tree.
#  5. Refusals: bulk fetch scripts refuse --execute inside an agent session (CLAUDECODE=1),
#     sample-orcid.sh --execute exits 3 (BLOCKED) without the human terms flag; neither
#     may invoke a network stub.
# Exit status: 0 = all PASS, 1 = any FAIL.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)" || exit 1
DS="$(cd "$HERE/.." && pwd)" || exit 1
FAILS=0
pass() { printf 'PASS: %s\n' "$*"; }
fail() { printf 'FAIL: %s\n' "$*"; FAILS=$((FAILS + 1)); }

mapfile -t SH < <(find "$HERE" -type f -name '*.sh' | sort)
mapfile -t PY < <(find "$HERE" -type f -name '*.py' | sort)

for f in "${SH[@]}"; do
  if bash -n "$f"; then pass "bash -n ${f#"$DS"/}"; else fail "bash -n ${f#"$DS"/}"; fi
done
if command -v shellcheck >/dev/null 2>&1; then
  if shellcheck -x "${SH[@]}"; then pass "shellcheck"; else fail "shellcheck"; fi
else
  echo "NOT RUN: shellcheck (not installed; nothing is installed by this script)"
fi
for f in "${PY[@]}"; do
  if python3 -I -c 'import ast,sys; ast.parse(open(sys.argv[1],encoding="utf-8").read(), sys.argv[1])' "$f"; then
    pass "python syntax ${f#"$DS"/}"
  else
    fail "python syntax ${f#"$DS"/}"
  fi
done

STUB="$(mktemp -d)" || exit 1
trap 'rm -rf "$STUB"' EXIT
for tool in curl aws wget; do
  printf '#!/bin/sh\necho "%s $*" >> "%s/invoked.log"\nexit 99\n' "$tool" "$STUB" > "$STUB/$tool"
  chmod +x "$STUB/$tool"
done
tree_hash() { (cd "$DS/samples" && find . -type f -print0 | sort -z | xargs -0 sha256sum | sha256sum | cut -c1-64); }
BEFORE="$(tree_hash)"

run_isolated() {
  env PATH="$STUB:$PATH" http_proxy=http://127.0.0.1:9 https_proxy=http://127.0.0.1:9 \
      HTTP_PROXY=http://127.0.0.1:9 HTTPS_PROXY=http://127.0.0.1:9 "$@"
}

for f in "$HERE"/fetch-*.sh "$HERE"/sample-*.sh; do
  rm -f "$STUB/invoked.log"
  out="$(run_isolated bash "$f" 2>&1)"; rc=$?
  name="${f#"$DS"/}"
  if [[ $rc -ne 0 ]]; then fail "no-flag run of $name exited $rc: $(printf '%s' "$out" | tail -n 2)"
  elif [[ -s "$STUB/invoked.log" ]]; then fail "no-flag run of $name invoked: $(cat "$STUB/invoked.log")"
  elif ! grep -q 'No network access performed\|no network access performed' <<<"$out"; then fail "no-flag run of $name did not report dry-run"
  else pass "no-flag run of $name: exit 0, no curl/aws/wget invocation"
  fi
done

rm -f "$STUB/invoked.log"
for f in fetch-dblp-release.sh "fetch-orcid-public-data-file.sh --file ORCID_2026_10_summaries.tar.gz"; do
  # shellcheck disable=SC2086
  out="$(run_isolated env CLAUDECODE=1 bash "$HERE"/$f --execute --dest "$STUB/dest" 2>&1)"; rc=$?
  if [[ $rc -ne 0 && ! -s "$STUB/invoked.log" ]] && grep -q 'HUMAN-RUN ONLY' <<<"$out"; then
    pass "agent-session refusal: $f --execute (exit $rc, no network stub invoked)"
  else
    fail "agent-session refusal: $f --execute (exit $rc): $(printf '%s' "$out" | tail -n 1)"
  fi
done
out="$(run_isolated env -u SCHOLARCHAIN_ORCID_API_TERMS_ACCEPTED bash "$HERE/sample-orcid.sh" --execute --raw-dir "$STUB/raw" 2>&1)"; rc=$?
if [[ $rc -eq 3 && ! -s "$STUB/invoked.log" ]]; then pass "sample-orcid.sh --execute BLOCKED (exit 3, no network stub invoked)"
else fail "sample-orcid.sh --execute expected exit 3, got $rc: $(printf '%s' "$out" | tail -n 1)"; fi

# ---- F12 / robustness cases (stubs only; never the network) ----------------------------
# Behavioural curl stub: STUB_MODE = fail | redirect | ok | ok-then-fail. It logs its
# arguments, writes a body to stdout and the -w metadata (status, redirect, type) to stderr.
CS="$STUB/curlstub"; mkdir -p "$CS"
cat > "$CS/curl" <<'STUBEOF'
#!/bin/bash
echo "curl $*" >> "$STUB_LOG"
n=$(( $(cat "$STUB_COUNT" 2>/dev/null || echo 0) + 1 )); echo "$n" > "$STUB_COUNT"
case "$STUB_MODE" in
  fail) echo "stub: connection refused" >&2; exit 7 ;;
  redirect) printf 'moved'; printf '301\thttps://evil.example/x\ttext/html' >&2; exit 0 ;;
  ok-then-fail) if [[ $n -gt 1 ]]; then echo "stub: failure on request $n" >&2; exit 7; fi
                printf '{"results":{"bindings":[]}}'; printf '200\t\tapplication/json' >&2; exit 0 ;;
  ok) printf '{"status":"ok","message":{"items":[{"DOI":"10.0/stub"}]},"results":[{"id":"stub"}]}'
      printf '200\t\tapplication/json' >&2; exit 0 ;;
  chain-ok) if [[ $n -eq 1 ]]; then printf 'moved'; printf '302\thttps://ndownloader.figshare.com/files/2\ttext/html' >&2
            else printf 'BULK'; printf '200\t\tapplication/octet-stream' >&2; fi; exit 0 ;;
  chain-evil) printf 'moved'; printf '302\thttps://evil.example/x\ttext/html' >&2; exit 0 ;;
  chain-http) printf 'moved'; printf '301\thttp://ndownloader.figshare.com/files/2\ttext/html' >&2; exit 0 ;;
  chain-loop) printf 'moved'; printf '302\thttps://ndownloader.figshare.com/files/loop\ttext/html' >&2; exit 0 ;;
  chain-hash) printf 'moved'; printf '302\thttps://evil.example#@drops.dagstuhl.de/x\ttext/html' >&2; exit 0 ;;
  big) printf '0123456789ABCDEFGHIJ'; printf '200\t\tapplication/octet-stream' >&2; exit 0 ;;
esac
exit 99
STUBEOF
chmod +x "$CS/curl"
stubrun() { # stubrun MODE cmd...  (fresh log and counter per call)
  local mode="$1"; shift
  rm -f "$STUB/stub.log" "$STUB/stub.count"
  env PATH="$CS:$PATH" STUB_MODE="$mode" STUB_LOG="$STUB/stub.log" STUB_COUNT="$STUB/stub.count" "$@"
}
LIB="$HERE/lib/common.sh"

# R1: sc_get refuses a redirect and never passes -L; it uses --max-redirs 0.
out="$(stubrun redirect bash -c 'source "$1"; SC_EXECUTE=1; sc_get https://api.crossref.org/works "$2/r1.json" 1000 "$2/r1.tsv"' _ "$LIB" "$STUB" 2>&1)"; rc=$?
if [[ $rc -ne 0 && ! -e "$STUB/r1.json" && ! -s "$STUB/r1.tsv" ]] && grep -q 'redirect refused' <<<"$out" \
   && grep -q -- '--max-redirs 0' "$STUB/stub.log" && ! grep -qE -- '(^| )-L( |$)' "$STUB/stub.log"; then
  pass "sc_get: redirect refused (exit $rc), --max-redirs 0, no -L"
else fail "sc_get redirect handling (exit $rc): $out"; fi

# R2: sc_get success path writes the file and one provenance line.
out="$(stubrun ok bash -c 'source "$1"; SC_EXECUTE=1; sc_get https://api.crossref.org/works "$2/r2.json" 100000 "$2/r2.tsv"' _ "$LIB" "$STUB" 2>&1)"; rc=$?
if [[ $rc -eq 0 && -s "$STUB/r2.json" && "$(wc -l < "$STUB/r2.tsv")" -eq 1 ]]; then pass "sc_get: 200 response stored with one provenance line"
else fail "sc_get success path (exit $rc): $out"; fi

# R3: redirect-target check (applied BEFORE a redirect target is requested).
r3_ok=1
for u in https://ndownloader.figshare.com/files/1 https://drops.dagstuhl.de/x; do
  bash -c 'source "$1"; sc_redirect_allowed "$2"' _ "$LIB" "$u" || { r3_ok=0; echo "  expected allowed: $u"; }
done
for u in https://evil.example/x http://api.crossref.org/works https://api.crossref.org.evil.example/ https://user@evil.example/ ftp://dblp.org/x; do
  if bash -c 'source "$1"; sc_redirect_allowed "$2"' _ "$LIB" "$u"; then r3_ok=0; echo "  expected refused: $u"; fi
done
if [[ $r3_ok -eq 1 ]]; then pass "sc_redirect_allowed: allow-listed https hosts only"; else fail "sc_redirect_allowed"; fi

# R9 (human ruling D): bulk redirects are followed manually; the Location host is checked
# before it is requested. Stub curl only; sc_fetch_manual_redirects is the core of
# sc_download_bulk without its human-session tripwire.
FM='source "$1"; sc_fetch_manual_redirects https://ndownloader.figshare.com/files/1 "$2" 1000'
rm -f "$STUB/r9.bin"
out="$(stubrun chain-ok bash -c "$FM" _ "$LIB" "$STUB/r9.bin" 2>&1)"; rc=$?
if [[ $rc -eq 0 && "$(cat "$STUB/r9.bin")" == "BULK" && "$(cat "$STUB/stub.count")" -eq 2 ]] \
   && [[ "$(grep -c -- '--max-redirs 0' "$STUB/stub.log")" -eq 2 ]] && ! grep -qE -- '(^| )-L( |$)' "$STUB/stub.log"; then
  pass "manual redirects: allowed Location followed (2 requests, each --max-redirs 0, no -L)"
else fail "manual redirects: allowed chain (exit $rc): $out"; fi
rm -f "$STUB/r9.bin"
out="$(stubrun chain-evil bash -c "$FM" _ "$LIB" "$STUB/r9.bin" 2>&1)"; rc=$?
if [[ $rc -ne 0 && "$(cat "$STUB/stub.count")" -eq 1 && ! -e "$STUB/r9.bin" && ! -e "$STUB/r9.bin.part" ]] \
   && ! grep -q 'evil.example' "$STUB/stub.log" && grep -q 'refused BEFORE request' <<<"$out"; then
  pass "manual redirects: disallowed Location host never requested (1 request, exit $rc)"
else fail "manual redirects: disallowed host (exit $rc): $out"; fi
out="$(stubrun chain-http bash -c "$FM" _ "$LIB" "$STUB/r9.bin" 2>&1)"; rc=$?
if [[ $rc -ne 0 && "$(cat "$STUB/stub.count")" -eq 1 ]] && ! grep -q 'http://' "$STUB/stub.log"; then
  pass "manual redirects: non-https Location never requested (exit $rc)"
else fail "manual redirects: http Location (exit $rc): $out"; fi
out="$(stubrun chain-loop bash -c "$FM" _ "$LIB" "$STUB/r9.bin" 2>&1)"; rc=$?
if [[ $rc -ne 0 && "$(cat "$STUB/stub.count")" -eq 6 && ! -e "$STUB/r9.bin" ]] && grep -q 'more than 5 redirects' <<<"$out"; then
  pass "manual redirects: hop cap (5 redirects, 6 requests, then refused)"
else fail "manual redirects: hop cap (exit $rc, requests $(cat "$STUB/stub.count")): $out"; fi
# R10 (review N1): strict URL parsing; userinfo/fragment/backslash/whitespace/control tricks refused.
r10_ok=1
for u in 'https://evil.example#@drops.dagstuhl.de/x' 'https://evil.example\@drops.dagstuhl.de/x' \
         'https://drops.dagstuhl.de@evil.example/' 'https://evil.example?x=@drops.dagstuhl.de/' \
         'https://drops.dagstuhl.de/a\b' 'https://drops.dagstuhl.de/a#frag' 'https://drops.dagstuhl.de /x' \
         $'https://drops.dagstuhl.de/a\tb' $'https://drops.dagstuhl.de/a\x01b' $'https://drops.dagstuhl.de/a\nb' \
         'https://DROPS.dagstuhl.de/x' 'https://drops..dagstuhl.de/x' 'https://drops.dagstuhl.de.evil.example/x' \
         'http://drops.dagstuhl.de/x' 'https:///drops.dagstuhl.de/x' ''; do
  if bash -c 'source "$1"; sc_redirect_allowed "$2"' _ "$LIB" "$u"; then r10_ok=0; echo "  accepted: $(printf %q "$u")"; fi
  if bash -c 'source "$1"; sc_check_host "$2"' _ "$LIB" "$u" 2>/dev/null; then r10_ok=0; echo "  sc_check_host accepted: $(printf %q "$u")"; fi
  h="$(bash -c 'source "$1"; sc_host_of "$2"' _ "$LIB" "$u")"
  if [[ "$h" == "drops.dagstuhl.de" ]]; then r10_ok=0; echo "  sc_host_of returned an allow-listed host for $(printf %q "$u")"; fi
done
for u in 'https://drops.dagstuhl.de/x' 'https://ndownloader.figshare.com:443/files/1' \
         'https://api.openalex.org/works?filter=doi:10.1/a|10.1/b&per-page=2'; do
  bash -c 'source "$1"; sc_redirect_allowed "$2"' _ "$LIB" "$u" || { r10_ok=0; echo "  refused valid: $u"; }
done
if [[ $r10_ok -eq 1 ]]; then pass "strict URL parsing: 16 bypass variants refused (#, \\, @, whitespace, control, case, .., foreign suffix, http, empty); valid URLs allowed"
else fail "strict URL parsing"; fi
rm -f "$STUB/r9.bin"
out="$(stubrun chain-hash bash -c "$FM" _ "$LIB" "$STUB/r9.bin" 2>&1)"; rc=$?
if [[ $rc -ne 0 && "$(cat "$STUB/stub.count")" -eq 1 && ! -e "$STUB/r9.bin" ]] && ! grep -q 'evil.example' "$STUB/stub.log"; then
  pass "manual redirects: Location https://evil.example#@drops.dagstuhl.de/x never requested (exit $rc)"
else fail "manual redirects: #@ Location (exit $rc): $out"; fi
out="$(stubrun big bash -c 'source "$1"; sc_fetch_manual_redirects https://ndownloader.figshare.com/files/1 "$2" 10' _ "$LIB" "$STUB/r9.bin" 2>&1)"; rc=$?
if [[ $rc -ne 0 && ! -e "$STUB/r9.bin" && ! -e "$STUB/r9.bin.part" ]] && grep -q 'exceeds cap 10' <<<"$out"; then
  pass "manual redirects: post-download byte check refuses a 20-byte body over a 10-byte cap"
else fail "manual redirects: byte cap (exit $rc): $out"; fi

if grep -qE -- 'curl[^#]*(^| )-L( |$)' "$LIB"; then fail "lib/common.sh still contains a curl -L"; else pass "lib/common.sh: no curl -L anywhere"; fi

# R4: safe relative paths.
r4_ok=1
for p in data/jsonl/works/updated_date=2026-10-14/part_0000.gz a/b.gz 'data/*'; do
  bash -c 'source "$1"; sc_safe_relpath "$2"' _ "$LIB" "$p" || { r4_ok=0; echo "  expected safe: $p"; }
done
for p in ../x a/../b /abs a//b a/./b . .. 'a\b' a/ '' $'a\nb'; do
  if bash -c 'source "$1"; sc_safe_relpath "$2"' _ "$LIB" "$p"; then r4_ok=0; echo "  expected unsafe: $p"; fi
done
if [[ $r4_ok -eq 1 ]]; then pass "sc_safe_relpath: rejects absolute, '.', '..', empty segments, backslash, newline"; else fail "sc_safe_relpath"; fi

# R5: SHA256SUMS updates are idempotent.
SD="$STUB/sums"; mkdir -p "$SD/d"; echo one > "$SD/d/f1"; echo two > "$SD/d/f2"
bash -c 'source "$1"; for i in 1 2 3; do sc_update_sums "$2/SHA256SUMS" "$2" d/f1; done' _ "$LIB" "$SD"
n1="$(grep -c ' d/f1$' "$SD/SHA256SUMS")"
echo changed > "$SD/d/f1"
bash -c 'source "$1"; sc_update_sums "$2/SHA256SUMS" "$2" d/f1; sc_update_sums "$2/SHA256SUMS" "$2" d/f2; sc_update_sums "$2/SHA256SUMS" "$2" d/f2' _ "$LIB" "$SD"
if [[ "$n1" -eq 1 && "$(wc -l < "$SD/SHA256SUMS")" -eq 2 ]] && (cd "$SD" && sha256sum -c --quiet SHA256SUMS); then
  pass "sc_update_sums: one line per path after re-runs, updated hash verifies"
else fail "sc_update_sums idempotency: $(cat "$SD/SHA256SUMS")"; fi
if bash -c 'source "$1"; sc_update_sums "$2/SHA256SUMS" "$2" ../escape' _ "$LIB" "$SD" 2>/dev/null; then fail "sc_update_sums accepted ../escape"
else pass "sc_update_sums: refuses ../escape"; fi

# R6: OpenAlex planner rejects manifest paths that could escape --dest (dry-run, no network).
for bad in 'data/jsonl/works/../../../../etc/x' '/etc/passwd' 'data/jsonl/works//x' 'data/jsonl/works/./x' 'data/jsonl/authors/x' 'data/jsonl/works/a\\b'; do
  printf '{"entity":"works","date":"2026-10-14","files":[{"url":"s3://openalex/data/jsonl/works/ok/part_0000.gz","meta":{"content_length":1,"record_count":1}},{"url":"s3://openalex/%s","meta":{"content_length":1,"record_count":1}}]}' "$bad" > "$STUB/bad-manifest.json"
  rm -f "$STUB/invoked.log"
  out="$(run_isolated bash "$HERE/fetch-openalex-snapshot.sh" --manifest "$STUB/bad-manifest.json" --max-files 5 2>&1)"; rc=$?
  if [[ $rc -ne 0 && ! -s "$STUB/invoked.log" ]] && grep -q 'unsafe manifest path rejected' <<<"$out"; then
    pass "openalex planner rejects manifest path '$bad' (exit $rc)"
  else fail "openalex planner accepted '$bad' (exit $rc): $(printf '%s' "$out" | tail -n 1)"; fi
done
out="$(run_isolated bash "$HERE/fetch-openalex-snapshot.sh" --manifest "$STUB/bad-manifest.json" --partition-prefix '../x' 2>&1)"; rc=$?
if [[ $rc -ne 0 ]] && grep -q 'bad --partition-prefix' <<<"$out"; then pass "openalex planner rejects --partition-prefix ../x"
else fail "openalex planner --partition-prefix ../x (exit $rc)"; fi

# R8 (re-review R4): physical-path escape check with symlinks inside a scratch DEST.
D8="$STUB/dest8"; O8="$STUB/outside8"; mkdir -p "$D8/real" "$O8"
ln -s "$O8" "$D8/data"            # escapes DEST
ln -s "$D8/real" "$D8/inner"      # stays inside DEST
r8_ok=1
if bash -c 'source "$1"; sc_require_within "$2" data/jsonl/works/part_0000.gz' _ "$LIB" "$D8" 2>/dev/null; then r8_ok=0; echo "  symlink escape accepted"; fi
[[ -e "$O8/jsonl" ]] && { r8_ok=0; echo "  directory created outside DEST"; }
bash -c 'source "$1"; sc_require_within "$2" inner/x/part.gz' _ "$LIB" "$D8" || { r8_ok=0; echo "  inside symlink refused"; }
bash -c 'source "$1"; sc_require_within "$2" new/dir/part.gz' _ "$LIB" "$D8" || { r8_ok=0; echo "  plain new path refused"; }
if bash -c 'source "$1"; sc_require_within "$2" ../x' _ "$LIB" "$D8" 2>/dev/null; then r8_ok=0; echo "  ../x accepted"; fi
if [[ $r8_ok -eq 1 ]]; then pass "sc_require_within: symlink out of DEST refused (pwd -P), nothing created outside; inside symlink and new paths allowed"
else fail "sc_require_within symlink handling"; fi
if grep -q 'sc_require_within "\$DEST" "\$rel"' "$HERE/fetch-openalex-snapshot.sh" && ! grep -qE 'pwd\)' "$HERE/fetch-openalex-snapshot.sh"; then
  pass "fetch-openalex-snapshot.sh uses sc_require_within (no logical pwd escape check)"
else fail "fetch-openalex-snapshot.sh escape check not using sc_require_within"; fi

# R7: staging. Work on a scratch COPY of datasets/ so the real samples are never touched.
CP="$STUB/copy/datasets"; mkdir -p "$CP"; cp -r "$DS/scripts" "$DS/samples" "$CP/"
copy_hash() { (cd "$CP/samples" && find . -type f -print0 | sort -z | xargs -0 sha256sum | sha256sum | cut -c1-64); }
H0="$(copy_hash)"
stubrun fail bash "$CP/scripts/sample-crossref.sh" --execute >/dev/null 2>&1; rc=$?
if [[ $rc -ne 0 && "$(copy_hash)" == "$H0" ]]; then pass "staging: failed Crossref request leaves samples and PROVENANCE.tsv untouched (exit $rc)"
else fail "staging: failed Crossref request changed the samples (exit $rc)"; fi
stubrun ok-then-fail bash "$CP/scripts/sample-dblp.sh" --execute >/dev/null 2>&1; rc=$?
if [[ $rc -ne 0 && "$(copy_hash)" == "$H0" && "$(cat "$STUB/stub.count")" -eq 2 ]]; then
  pass "staging: DBLP failure on the 2nd request leaves samples untouched (exit $rc)"
else fail "staging: DBLP partial failure changed the samples (exit $rc)"; fi
stubrun ok bash "$CP/scripts/sample-openalex.sh" --execute >/dev/null 2>&1; rc=$?
if [[ $rc -eq 0 ]] && grep -q '"id":"stub"' "$CP/samples/openalex/openalex-works-by-dblp-doi.json" \
   && [[ "$(grep -vc '^#' "$CP/samples/openalex/PROVENANCE.tsv")" -eq 1 ]] && ! ls "$CP/samples/openalex/"*.part >/dev/null 2>&1; then
  pass "staging: successful run commits the response and a fresh PROVENANCE.tsv (copy only)"
else fail "staging: success path (exit $rc)"; fi
# Review O1: sample-orcid.sh --execute is refused in an agent session even when the flag
# variable is present. The variable is set ONLY inside this stubbed harness (stub curl/aws/wget
# first on PATH, proxies pointed at a closed port), like the bulk-script refusal tests above.
rm -f "$STUB/invoked.log"
out="$(run_isolated env CLAUDECODE=1 SCHOLARCHAIN_ORCID_API_TERMS_ACCEPTED=accepted-by-human \
       bash "$HERE/sample-orcid.sh" --execute --raw-dir "$STUB/orcid-raw-o1" 2>&1)"; rc=$?
if [[ $rc -eq 2 && ! -s "$STUB/invoked.log" && ! -e "$STUB/orcid-raw-o1" ]] && grep -q 'HUMAN-RUN ONLY' <<<"$out"; then
  pass "sample-orcid.sh --execute refused in an agent session even with the flag variable present (exit 2, no network stub invoked, no raw dir created)"
else fail "sample-orcid.sh agent-session refusal (exit $rc): $(printf '%s' "$out" | tail -n 1)"; fi
if grep -q '^  sc_require_human_session$' "$HERE/sample-orcid.sh"; then pass "sample-orcid.sh calls sc_require_human_session under --execute (static check)"
else fail "sample-orcid.sh lacks sc_require_human_session"; fi

# Review O2: minimise_orcid.py against SYNTHETIC ORCID v3.0-shaped fixtures (written to the
# temporary $STUB directory, never committed).
out="$(python3 -I "$HERE/test_minimise_orcid.py" --work-dir "$STUB/orcid-synthetic" 2>&1)"; rc=$?
if [[ $rc -eq 0 ]] && grep -q '^RESULT: PASS' <<<"$out"; then pass "minimise_orcid.py synthetic v3.0 fixture test: $(grep -c '^PASS' <<<"$out") checks passed"
else fail "minimise_orcid.py synthetic fixture test (exit $rc): $(printf '%s' "$out" | grep -v '^PASS' | tail -n 3)"; fi

# HA10: integration-kdd-2021-2023 tooling (acquire / derive / enrich / gate) against SYNTHETIC
# fixtures and fake HTTP transports in the temporary $STUB directory; never the network.
out="$(python3 -I "$HERE/test_integration_tooling.py" --work-dir "$STUB/integration-tooling" 2>&1)"; rc=$?
if [[ $rc -eq 0 ]] && grep -q '^RESULT: PASS' <<<"$out"; then pass "integration tooling offline tests: $(grep -c '^PASS' <<<"$out") checks passed"
else fail "integration tooling offline tests (exit $rc): $(printf '%s' "$out" | grep -v '^PASS' | tail -n 3)"; fi

# ORCID selection and caps (human ruling 2026-11-08: at most 10 iDs). Dry-run only; the
# acceptance flag is never set by this script.
rm -f "$STUB/invoked.log"
out="$(run_isolated bash "$HERE/sample-orcid.sh" 2>&1)"; rc=$?
nget="$(grep -c '^DRY-RUN: would GET https://pub.orcid.org/v3.0/' <<<"$out")"
if [[ $rc -eq 0 && ! -s "$STUB/invoked.log" && "$nget" -eq 30 ]] && grep -q '^Selection: 10 iD(s), rule = checksum-valid candidates sorted by iD' <<<"$out" \
   && ! grep -qv -E '^DRY-RUN: would GET https://pub\.orcid\.org/v3\.0/[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9X]/(personal-details|works|employments) ' <<<"$(grep '^DRY-RUN: would GET' <<<"$out")"; then
  pass "sample-orcid.sh dry-run: 10 iDs selected by the documented rule, 30 bounded GETs to pub.orcid.org only, no network"
else fail "sample-orcid.sh dry-run selection (exit $rc, GETs $nget)"; fi
for m in 11 100 0 x; do
  out="$(run_isolated bash "$HERE/sample-orcid.sh" --max "$m" 2>&1)"; rc=$?
  if [[ $rc -ne 0 && ! -s "$STUB/invoked.log" ]] && grep -q -- '--max must be 1..10' <<<"$out"; then :; else fail "sample-orcid.sh accepted --max $m"; fi
done
pass "sample-orcid.sh refuses --max 11, 100, 0 and x"
out="$(python3 -I "$HERE/minimise_orcid.py" --raw-dir "$STUB" --out "$STUB/m.json" 0000-0000-0000-0001 0000-0000-0000-0002 0000-0000-0000-0003 0000-0000-0000-0004 0000-0000-0000-0005 0000-0000-0000-0006 0000-0000-0000-0007 0000-0000-0000-0008 0000-0000-0000-0009 0000-0000-0000-0010 0000-0000-0000-0011 2>&1)"; rc=$?
if [[ $rc -ne 0 && ! -e "$STUB/m.json" ]] && grep -q 'at most 10 iDs' <<<"$out"; then pass "minimise_orcid.py refuses 11 iDs"
else fail "minimise_orcid.py 11-iD cap (exit $rc)"; fi

AFTER="$(tree_hash)"
if [[ "$BEFORE" == "$AFTER" ]]; then pass "datasets/samples unchanged by all checks"; else fail "datasets/samples changed"; fi

echo "check_scripts: failures=$FAILS"
[[ $FAILS -eq 0 ]] && echo "RESULT: PASS" || echo "RESULT: FAIL"
exit $(( FAILS > 0 ))
