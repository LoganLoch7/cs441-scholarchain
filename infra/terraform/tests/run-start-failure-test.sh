#!/usr/bin/env bash
# infra/terraform/tests/run-start-failure-test.sh - OFFLINE feature tests for the start-failure
# handling of scripts/run-bounded-pipeline.sh (review r3 n1, n3, n4 and the pre-cancel nit).
#
# Usage: bash infra/terraform/tests/run-start-failure-test.sh <path-to-repository-root>
#
# Author: infra-engineer. NOT executed by its author: it runs scripts/run-bounded-pipeline.sh
# (HUMAN-ONLY, O4) against a MOCK `aws`; the orchestrator runs it inside a network-less namespace.
#
# Design: the script runs end to end against the mock. The mock's start-job-run ALWAYS fails, so
# every run stops right after the start-failure handling (lookup, record, EXIT trap: at most one
# cancel of a confirmed job run, stop-application check, lock release). Nothing reaches the poll
# loop. Uploads (put-object) are mock bookkeeping only (MUTATION lines, nothing real).
# The "none" and "late" cases include the script's fixed 30-second second lookup.
#
# Isolation (same pattern as cleanup-safeguard-test.sh): mktemp -d under ${TMPDIR:-/tmp}; fake
# HOME per case; PATH = mock aws : tool symlinks : original entries without an `aws`, asserted
# with `command -v aws` and `type -a -P aws`; AWS_CONFIG_FILE / AWS_SHARED_CREDENTIALS_FILE =
# /nonexistent, AWS_EC2_METADATA_DISABLED=true, AWS credential/profile variables unset. Every
# run is bounded by `timeout 300`.
#
# Cases (each asserts exit 1, the run-record final_state / job_run_id / note, exactly one
# start-job-run, the number of cancel-job-run calls and their id, and that no other mutation
# than put-object / start-job-run / cancel-job-run happened):
#   s1 fail-none            -> START_FAILED, no cancel, note "no job run named <RUN_ID> found at
#                              <UTC> and <UTC>", two lookups
#   s2 fail-one             -> START_AMBIGUOUS, job_run_id 00fakejob0000101, exactly one
#                              cancel-job-run for exactly that id
#   s3 fail-two             -> START_AMBIGUOUS, no cancel
#   s4 fail-malformed       -> START_AMBIGUOUS, no cancel
#   s5 fail-lookup-error    -> START_FAILED (lookup failed), no cancel
#   s6 fail-one-wrong-entry -> START_AMBIGUOUS (get-job-run does not confirm the entryPoint),
#                              no cancel
#   s7 fail-late-one        -> found by the delayed second lookup: START_AMBIGUOUS, exactly one
#                              cancel for exactly 00fakejob0000101
#   s8 list-job-runs (all) answers {} (n4)    -> refused before any upload/start, no ledger line
#   s9 list-job-runs (active) answers {} (n4) -> refused before any upload/start, no ledger line
# Output: one PASS/FAIL line per case and a summary; exit 1 if any case fails.

set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "usage: bash infra/terraform/tests/run-start-failure-test.sh <path-to-repository-root>" >&2
  exit 2
fi
ROOT="$(realpath -e -- "$1")"
RBP="$ROOT/scripts/run-bounded-pipeline.sh"
[[ -f "$RBP" ]] || {
  echo "not found: $RBP" >&2
  exit 2
}
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
FIX="$HERE/fixtures"
for f in ids.env mock-aws.sh sts-get-caller-identity.json get-application.json; do
  [[ -f "$FIX/$f" ]] || {
    echo "missing fixture: $FIX/$f" >&2
    exit 2
  }
done
# shellcheck source=fixtures/ids.env
. "$FIX/ids.env"

T="$(mktemp -d "${TMPDIR:-/tmp}/run-start-failure-test.XXXXXXXX")"
case "$T/" in "$ROOT"/*)
  echo "temporary directory $T is inside the repository; set TMPDIR elsewhere" >&2
  exit 2
  ;;
esac
echo "work directory: $T"

# ---------------------------------------------------------------- isolated PATH with the mock
mkdir -p -- "$T/mockbin" "$T/tools"
cp -- "$FIX/mock-aws.sh" "$T/mockbin/aws"
chmod 0755 "$T/mockbin/aws"
for t in bash jq sha256sum md5sum openssl base64 realpath date sleep find sort cmp stat awk cut wc grep \
  sed cat mkdir rm rmdir cp mv dirname basename head tail tr od env chmod touch timeout; do
  p="$(type -P "$t" || true)"
  [[ -n "$p" ]] || {
    echo "required tool not found: $t" >&2
    exit 2
  }
  ln -s -- "$p" "$T/tools/$t"
done
NEWPATH="$T/mockbin:$T/tools"
IFS=: read -r -a PARTS <<<"${PATH:-}"
for d in "${PARTS[@]}"; do
  [[ -n "$d" && -d "$d" ]] || continue
  [[ ! -e "$d/aws" ]] || continue
  NEWPATH+=":$d"
done
export PATH="$NEWPATH"
hash -r
[[ "$(command -v aws)" == "$T/mockbin/aws" ]] || {
  echo "ABORT: command -v aws is '$(command -v aws)', not the mock" >&2
  exit 2
}
[[ "$(type -a -P aws)" == "$T/mockbin/aws" ]] || {
  echo "ABORT: more than one aws on PATH: $(type -a -P aws | tr '\n' ' ')" >&2
  exit 2
}

export AWS_CONFIG_FILE=/nonexistent AWS_SHARED_CREDENTIALS_FILE=/nonexistent AWS_EC2_METADATA_DISABLED=true
unset AWS_PROFILE AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN AWS_DEFAULT_PROFILE \
  AWS_REGION AWS_DEFAULT_REGION AWS_ROLE_ARN AWS_WEB_IDENTITY_TOKEN_FILE AWS_CONTAINER_CREDENTIALS_FULL_URI \
  AWS_CONTAINER_CREDENTIALS_RELATIVE_URI
export SCHOLARCHAIN_EXPECTED_ACCOUNT_ID="$FX_ACCOUNT" SCHOLARCHAIN_P6_APPLICATION_ID="$FX_APP"
export SCHOLARCHAIN_P6_BUCKET="$FX_BUCKET"
export SCHOLARCHAIN_P6_RUNTIME_ROLE_ARN="arn:aws:iam::$FX_ACCOUNT:role/scholarchain-p6-emr-validation-runtime"
export MOCK_FIXTURES="$FIX"
export HOME="$T/home-unused"
mkdir -p -- "$HOME"

# ---------------------------------------------------------------- per-case inputs
# new_case <name> <start-mode>: case dir with an empty application, an empty bucket, a jar,
# an inputs dir and a B2-conformant job-args file. Prints the case dir.
new_case() {
  local cd="$T/case-$1"
  mkdir -p -- "$cd/home" "$cd/bucket" "$cd/pkg" "$cd/inputs/dblp-p4-run/_manifest"
  echo '[]' >"$cd/job-runs.json"
  echo '[]' >"$cd/s3-objects.json"
  printf '%s\n' "$2" >"$cd/start-mode"
  printf 'synthetic jar for %s\n' "$1" >"$cd/pkg/scholarchain-spark-emr-test.jar"
  printf '{"run":"input"}\n' >"$cd/inputs/dblp-p4-run/_manifest/run-manifest.json"
  {
    printf '%s\n' --run-id "$FX_S1"
    printf '%s\n' --input 's3://${BUCKET}/inputs/${RUN_ID}/dblp-p4-run'
    printf '%s\n' --out 's3://${BUCKET}/outputs/${RUN_ID}'
    printf '%s\n' --checkpoint-dir 's3://${BUCKET}/checkpoints/${RUN_ID}'
  } >"$cd/job-args.txt"
  printf '%s\n' "$cd"
}

# run_case <case-dir>: runs the script once; sets RC; output in <case-dir>/out.log
run_case() {
  local cd="$1" jar sha
  jar="$cd/pkg/scholarchain-spark-emr-test.jar"
  sha="$(sha256sum -- "$jar" | cut -d' ' -f1)"
  set +e
  HOME="$cd/home" MOCK_DIR="$cd" timeout 300 bash "$RBP" p6-emr-validation "$cd/evidence" "$jar" "$sha" \
    "$cd/inputs" "$cd/job-args.txt" </dev/null >"$cd/out.log" 2>&1
  RC=$?
  set -e
}

PASSES=0
FAILS=0
report() {
  if [[ "$1" == PASS ]]; then PASSES=$((PASSES + 1)); else FAILS=$((FAILS + 1)); fi
  printf '%s case %s: %s\n' "$1" "$2" "$3"
}

# Any unexpected harness exit (set -e, an unset variable, a signal) prints a FAIL line naming
# the case in progress and a summary, and exits nonzero.
CURRENT_CASE="setup"
HARNESS_DONE=0
LAST_ERR_LINE="?"
set -E
trap 'LAST_ERR_LINE=$LINENO' ERR
on_harness_exit() {
  local rc=$?
  trap - EXIT
  if [[ "$HARNESS_DONE" != "1" ]]; then
    report FAIL "$CURRENT_CASE" "harness exited unexpectedly (rc $rc, last failing line $LAST_ERR_LINE)"
    printf 'SUMMARY: %d passed, %d failed (INCOMPLETE; work directory %s)\n' "$PASSES" "$FAILS" "$T"
    ((rc != 0)) || rc=1
  fi
  exit "$rc"
}
trap on_harness_exit EXIT
begin() { CURRENT_CASE="$1"; }

count_mut() {
  # $1 case dir, $2 "<svc> <op>"
  if [[ -f "$1/mutations.log" ]]; then grep -cF -- "MUTATION $2 " "$1/mutations.log" || true; else echo 0; fi
}

# expect_start <id> <case-dir> <final_state> <job_run_id|""> <cancels 0|1> <note fragment>
expect_start() {
  local id="$1" cd="$2" want_state="$3" want_job="$4" want_cancel="$5" want_note="$6"
  local rec="$cd/evidence/run-record.json" st job note starts cancels others ledger problems=""
  run_case "$cd"
  st="$(jq -r '.final_state // ""' "$rec" 2>/dev/null || true)"
  job="$(jq -r '.job_run_id // ""' "$rec" 2>/dev/null || true)"
  note="$(jq -r '.note // ""' "$rec" 2>/dev/null || true)"
  starts="$(count_mut "$cd" "emr-serverless start-job-run")"
  cancels="$(count_mut "$cd" "emr-serverless cancel-job-run")"
  # `grep -v` exits 1 when it selects nothing (the passing case); under pipefail that would fail
  # the assignment and set -e would end the harness. `|| true` inside the group keeps the count.
  others="$({ grep -v -e '^MUTATION s3api put-object ' -e '^MUTATION emr-serverless start-job-run ' \
    -e '^MUTATION emr-serverless cancel-job-run ' "$cd/mutations.log" 2>/dev/null || true; } | wc -l)"
  ledger="$(grep -vc '^#' "$cd/home/.local/state/scholarchain/p6-emr-validation/run-ledger.tsv" 2>/dev/null || true)"
  [[ "$RC" == "1" ]] || problems+=" exit=$RC"
  [[ "$st" == "$want_state" ]] || problems+=" final_state=$st"
  [[ "$job" == "$want_job" ]] || problems+=" job_run_id=$job"
  [[ "$note" == *"$want_note"* ]] || problems+=" note='$note'"
  [[ "$starts" == "1" ]] || problems+=" start-job-run=$starts"
  [[ "$cancels" == "$want_cancel" ]] || problems+=" cancel-job-run=$cancels"
  if [[ "$want_cancel" == "1" ]] &&
    ! grep -qE -- "^MUTATION emr-serverless cancel-job-run .*--job-run-id $want_job " "$cd/mutations.log"; then
    problems+=" cancel-id-mismatch"
  fi
  [[ "$others" == "0" ]] || problems+=" other-mutations=$others"
  [[ "$ledger" == "1" ]] || problems+=" ledger-lines=$ledger"
  [[ ! -e "$cd/home/.local/state/scholarchain/p6-emr-validation/run.lock" ]] || problems+=" lock-left"
  if [[ -z "$problems" ]]; then
    report PASS "$id" "$want_state, job_run_id '${want_job:-none}', $cancels cancel(s)"
  else
    report FAIL "$id" "unexpected:$problems (see $cd/out.log, $cd/mutations.log)"
  fi
}

# expect_preflight_refusal <id> <case-dir> <message>: refused before upload/start (n4).
expect_preflight_refusal() {
  local id="$1" cd="$2" want="$3" m
  run_case "$cd"
  m=0
  [[ ! -f "$cd/mutations.log" ]] || m="$(wc -l <"$cd/mutations.log")"
  if [[ "$RC" == "1" && "$m" == "0" ]] && grep -qF -- "$want" "$cd/out.log" &&
    [[ ! -e "$cd/home/.local/state/scholarchain/p6-emr-validation/run-ledger.tsv" ]]; then
    report PASS "$id" "refused before any upload or start: $want"
  else
    report FAIL "$id" "exit $RC, $m mutation(s); expected '$want' and no ledger (see $cd/out.log)"
  fi
}

# ================================================================ cases
begin s1
c="$(new_case s1 fail-none)"
expect_start s1 "$c" START_FAILED "" 0 "found at"
begin s1b
lookups="$(grep -c 'emr-serverless list-job-runs .*--max-items' "$c/calls.log" || true)"
if [[ "$lookups" == "2" ]] && jq -r '.note' "$c/evidence/run-record.json" | grep -Eq 'no job run named p6emr-[^ ]+ found at [0-9TZ:-]+ and [0-9TZ:-]+'; then
  report PASS s1b "two lookups (first + delayed second) and the timed note"
else
  report FAIL s1b "lookups=$lookups or note wording (see $c/evidence/run-record.json)"
fi

begin s2
c="$(new_case s2 fail-one)"
expect_start s2 "$c" START_AMBIGUOUS 00fakejob0000101 1 "the exit trap cancels exactly this job run"

begin s3
c="$(new_case s3 fail-two)"
expect_start s3 "$c" START_AMBIGUOUS "" 0 "2 job run(s) named"

begin s4
c="$(new_case s4 fail-malformed)"
expect_start s4 "$c" START_AMBIGUOUS "" 0 "NOT cancelled automatically"

begin s5
c="$(new_case s5 fail-lookup-error)"
expect_start s5 "$c" START_FAILED "" 0 "lookup after the start failure FAILED"

begin s6
c="$(new_case s6 fail-one-wrong-entry)"
expect_start s6 "$c" START_AMBIGUOUS "" 0 "did not confirm name/application/entryPoint"

begin s7
c="$(new_case s7 fail-late-one)"
expect_start s7 "$c" START_AMBIGUOUS 00fakejob0000101 1 "the exit trap cancels exactly this job run"

begin s8
c="$(new_case s8 fail-none)"
printf '%s\n' "--application-id $FX_APP --region" >"$c/omit-jobruns-match"
expect_preflight_refusal s8 "$c" "list-job-runs (all) response is empty, not JSON, or has no jobRuns array"

begin s9
c="$(new_case s9 fail-none)"
printf '%s\n' "--states SUBMITTED" >"$c/omit-jobruns-match"
expect_preflight_refusal s9 "$c" "list-job-runs (active) response is empty, not JSON, or has no jobRuns array"

HARNESS_DONE=1
printf 'SUMMARY: %d passed, %d failed (work directory %s)\n' "$PASSES" "$FAILS" "$T"
if ((FAILS > 0)); then exit 1; fi
exit 0
