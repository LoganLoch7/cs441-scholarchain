#!/usr/bin/env bash
# infra/terraform/tests/run-bounded-pipeline-cost-test.sh - OFFLINE regression tests for the COST
# CONTROLS of scripts/run-bounded-pipeline.sh (Phase 6 repair-01, code-review finding 1):
#   - the 3-run limit from the local ledger (script lines 398-405) and from list-job-runs (all
#     states) (lines 484-493);
#   - the application preflight: name, architecture, releaseLabel, state (lines 463-474);
#   - the active-run refusal and the malformed-response refusals of list-job-runs (lines 476-491);
#   - the poll loop (lines 696-732): 70-minute local wall cap + cancel, the grace deadline after
#     a cancel, MAX_POLL_FAILURES consecutive get-job-run failures + EXIT-trap cancel;
#   - the EXIT trap's stop confirmation (lines 195-219, 243-247): application not confirmed
#     STOPPED within STOP_WAIT_SECONDS -> WARNING, exit 4;
#   - the success path: exactly one start-job-run, the ledger grows by exactly one line, the run
#     record is written (and the start uses the 60-minute execution timeout and maxAttempts=1).
# Line numbers refer to scripts/run-bounded-pipeline.sh with SHA-256 5357ff987d5fbe27... (last
# changed in commit e7e7887; not modified by repair-01).
#
# Usage: bash infra/terraform/tests/run-bounded-pipeline-cost-test.sh <path-to-repository-root>
#
# Author: infra-engineer. NOT executed by its author: it runs scripts/run-bounded-pipeline.sh
# (HUMAN-ONLY, O4) against a MOCK `aws`, so it is HUMAN-RUN (see infra/terraform/README.md,
# "Offline harnesses").
#
# Isolation: mktemp -d under ${TMPDIR:-/tmp}; fake HOME per case (the ledger lives there).
# PATH = mock aws : symlinks of an audited, complete tool list (TOOLS below) and NOTHING else, so
# the run is the same on every machine (an `aws` in /usr/bin or /bin cannot shadow the mock and
# cannot remove tools); asserted with `command -v aws`, `type -a -P aws` and per tool. A command
# missing from TOOLS makes run_case print an ABORT line naming it (no silent "not found").
# AWS_CONFIG_FILE / AWS_SHARED_CREDENTIALS_FILE = /nonexistent, AWS_EC2_METADATA_DISABLED=true,
# AWS credential / profile variables unset. Synthetic ids only (fixtures/ids.env: all-zero
# account). Every run is bounded by `timeout 300` (real time).
#
# Time: fixtures/fake-clock.sh is put FIRST on the script's PATH as `date` and `sleep` (the
# script reaches the clock only through these commands). `sleep N` advances a per-case fake
# epoch by N without waiting; `date` prints the fake time. scripts/run-bounded-pipeline.sh is
# NOT modified (no seam in the script; production behaviour byte-for-byte unchanged). The mock
# logs "<fake-epoch> <argv>" per call (clock-calls.log), so the harness measures WHEN (in fake
# seconds after start-job-run) a call happened. A fake-clock limit of 3 h makes a regression
# that never cancels end quickly (fake sleep exits 99) instead of looping.
#
# Mock controls used (all already present in fixtures/mock-aws.sh; this harness needs NO mock
# change): start-mode, late-add (set-job-state), fail-ops, fail-nth, cancel-no-effect,
# get-application.json, omit-jobruns-match, and a per-case job-runs.json written by the harness.
#
# Cases (mutation self-check: each case FAILS under each named SINGLE-TOKEN, syntax-preserving
# change of the script; the trace in parentheses is why):
#   a   ledger already holds 3 runs (remote 0)             -> refused before ANY aws call: no
#       calls.log, no mutation, ledger byte-identical, lock released.
#       Catches: line 404 `<` -> `<=` (3 < =3 passes, aws calls follow); line 67 3 -> 4; line
#       400 `-v` deleted (counts the 2 comment lines: 2 < 3 passes).
#   b   ledger 2 (below), application has 3 job runs (all terminal, so 0 active)
#                                                          -> refused, no mutation, no
#       start-job-run call, ledger byte-identical. Catches: line 492 `<` -> `<=`; line 490 file
#       name `all` -> `active` (counts the empty active list: 0).
#   g   one ACTIVE job run, for each active state SUBMITTED, PENDING, SCHEDULED, RUNNING,
#       QUEUED, CANCELLING (application total 2, below the limit; 6 runs, one case line)
#                                                          -> refused "application has 1 active
#       job run(s)", no start. Catches: line 482 `die` -> `true` (total 2 < 3: run starts); any
#       state word deleted from line 478 (the mock filters by --states: that run sees 0 active).
#   m1  list-job-runs (active, the call with --states) answers {} (no jobRuns key)
#                                                          -> refused "list-job-runs (active)
#       response is empty, not JSON, or has no jobRuns array". Catches: line 480 `die` -> `true`
#       (`{} | .jobRuns | length` is 0: run starts).
#   m2  list-job-runs (all states) answers {}              -> refused "list-job-runs (all)
#       response ...". Catches: line 489 `die` -> `true` (REMOTE_RUNS 0 passes line 491/492).
#   c1  architecture ARM64                                 -> refused. Catches: line 468 `die` ->
#       `true`.
#   c2  architecture field absent                          -> refused ('UNKNOWN'). Catches: line
#       465 default `"UNKNOWN"` -> `"X86_64"`.
#   c3  releaseLabel emr-spark-7.12.0                      -> refused. Catches: line 470 `die` ->
#       `true`; line 68 REQUIRED_RELEASE_LABEL 8.1.0 -> 7.12.0.
#   c4  application state STARTED                          -> refused. Catches: line 473 `die` ->
#       `true`; line 472 `STOPPED)` -> `STARTED)` (STOPPED fixtures then refused elsewhere, but
#       STARTED passes here).
#   c5  application name scholarchain-p6-other             -> refused. Catches: line 467 `die` ->
#       `true`.
#   (Under each refusal mutation the run reaches start-job-run; it then ends at the fake wall
#   cap, so the case fails on start-job-run-calls / mutations, not on a hang.)
#   d   job never ends by itself                           -> cancel-job-run (wall-cap evidence
#       file) issued exactly 4200 fake s after start-job-run; job CANCELLED; exit 3; exactly
#       one cancel. Catches: line 720 `>=` -> `>` (cancel at 4230 s); line 71 70 -> 71 min
#       (4260 s); line 722 `aws_json` -> `true` (no wall-cap cancel; die at 5100 s and the
#       on-exit cancel there: exit 1, no wall-cap evidence).
#   d2  as d, but the cancel has no effect                 -> die "did not reach a terminal state
#       after cancellation" at exactly 4200 + 900 fake s, EXIT-trap cancels again: 2 cancels,
#       exit 1. Catches: line 729 `die` -> `true` (polls until the fake-clock limit: exit 99,
#       second cancel at ~10830 s); line 728 `>=` -> `>` (second cancel at 5130 s); line 73
#       CANCEL_GRACE 15 -> 16 min (5160 s).
#   e   every get-job-run fails                            -> exactly 5 get-job-run calls before
#       the die "get-job-run failed 5 times in a row", then exactly one cancel-job-run from the
#       EXIT trap (on-exit evidence file; no wall-cap file) at +120 s, exit 1. Catches: line
#       711 `<` -> `<=` (6 calls, cancel at 150 s); line 75 MAX_POLL_FAILURES 5 -> 6; line 711
#       `die` -> `true` (never dies: wall-cap cancel at 4200 s, then grace die and a second,
#       on-exit cancel at 5100 s); line 228 `aws_json` -> `true` (0 cancels).
#   e2  get-job-run fails 4x, succeeds, fails 4x, then SUCCESS -> exit 0, no cancel (failures
#       must be CONSECUTIVE). Catches: line 706 `POLL_FAILURES=0` -> `:` (dies at call 6).
#   f   success; ledger 2 + application 2 (the boundary) -> exit 0; exactly one start-job-run
#       with --execution-timeout-minutes 60 and --name/--client-token = RUN_ID; retry policy
#       {"maxAttempts":1}; no cancel and no other mutation; ledger 2 -> 3, the new line's run id
#       = run-record run_id; run-record SUCCESS, attempt 1, job_run_id 00fakejob0000201.
#       Catches: line 666 `printf` -> `true` (ledger stays 2); line 70 EXECUTION_TIMEOUT 60 ->
#       90; line 570 maxAttempts 1 -> 2; line 739 `write_record` -> `true` (record stays
#       SUBMITTED); line 67 3 -> 2, or line 404 / 492 `LEDGER_RUNS` / `REMOTE_RUNS` -> `X+1`
#       (off by one the other way: run 3 refused).
#   f0  success with no ledger and no job runs             -> ledger created with the 2 header
#       comment lines + exactly 1 run line. Catches: line 663 leading `#` of the format string
#       deleted (the header counts as a run: 2 data lines, 1 comment).
#   h   success, but every get-application in the EXIT trap fails
#                                                          -> no stop-application call (state
#       never seen), 61 trap get-application calls at +0..+900 fake s (62 in total), WARNING
#       "NOT confirmed STOPPED", exit 4 although the record is SUCCESS attempt 1. Catches: line
#       246 `rc=4` -> `rc=0` (exit 0); line 243 `!` deleted (exit 0); line 216 `>=` -> `>` (63
#       calls, last at 915 s); line 74 STOP_WAIT 15 -> 16 min (66 calls, last at 960 s).
#
# NOT covered (each needs a mock change, BLOCKED-ON the open human ruling HB-2 on
# fixtures/mock-aws.sh; this harness does not change the mock):
#   - attempt != 1 -> FINAL_RC=5 (lines 742-744): the mock's succeed-mode job always has
#     attempt 1, and no control file can change or remove it;
#   - the trap's stop-application call (lines 208-211): the mock answers every get-application
#     with the same response, so the application cannot read STOPPED at preflight and STARTED in
#     the trap.
# Output: one PASS/FAIL line per case and a summary line "SUMMARY: 17 passed, 0 failed";
# exit 0 only if every case passed.

set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "usage: bash infra/terraform/tests/run-bounded-pipeline-cost-test.sh <path-to-repository-root>" >&2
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
for f in ids.env mock-aws.sh fake-clock.sh sts-get-caller-identity.json get-application.json \
  job-runs-base.json job-run-unledgered.json; do
  [[ -f "$FIX/$f" ]] || {
    echo "missing fixture: $FIX/$f" >&2
    exit 2
  }
done
# shellcheck source=fixtures/ids.env
. "$FIX/ids.env"

T="$(mktemp -d "${TMPDIR:-/tmp}/run-bounded-pipeline-cost-test.XXXXXXXX")"
case "$T/" in "$ROOT"/*)
  echo "temporary directory $T is inside the repository; set TMPDIR elsewhere" >&2
  exit 2
  ;;
esac
echo "work directory: $T"

# Fake epoch of every case start: 2026-11-01T00:00:00Z. Limit: 3 fake hours later.
readonly C0=1793491200
readonly CLOCK_LIMIT=$((C0 + 3 * 3600))
readonly JOB=00fakejob0000201

# ---------------------------------------------------------------- isolated PATH with the mock
# TOOLS: every external command run, after the PATH switch below, by scripts/run-bounded-
# pipeline.sh (base64 basename cat cmp cp cut dirname find grep jq mkdir od openssl realpath rm
# rmdir sha256sum sort stat tr; date/sleep are the fake clock), fixtures/mock-aws.sh (awk base64
# cat cp cut dirname head jq md5sum mkdir mv openssl rm stat wc), fixtures/fake-clock.sh
# (basename head mv; the real date by absolute path), the shebang `/usr/bin/env bash` (env finds
# bash on PATH), `timeout` and this harness (awk cmp cut grep head jq sed sha256sum tail tr wc).
# Shell builtins (printf, echo, command, mapfile, ...) need no entry.
readonly -a TOOLS=(bash env timeout jq sha256sum md5sum openssl base64 realpath find sort cmp stat
  awk cut wc grep sed cat mkdir rm rmdir cp mv dirname basename head tail tr od chmod touch)
mkdir -p -- "$T/mockbin" "$T/tools" "$T/clockbin"
cp -- "$FIX/mock-aws.sh" "$T/mockbin/aws"
chmod 0755 "$T/mockbin/aws"
REAL_DATE="$(type -P date || true)"
[[ -n "$REAL_DATE" ]] || {
  echo "required tool not found: date" >&2
  exit 2
}
cp -- "$FIX/fake-clock.sh" "$T/clockbin/date"
cp -- "$FIX/fake-clock.sh" "$T/clockbin/sleep"
chmod 0755 "$T/clockbin/date" "$T/clockbin/sleep"
for t in "${TOOLS[@]}"; do
  p="$(type -P "$t" || true)"
  [[ -n "$p" ]] || {
    echo "required tool not found on PATH: $t" >&2
    exit 2
  }
  ln -s -- "$p" "$T/tools/$t"
done
# No original PATH entry is kept: the result does not depend on where an `aws` is installed.
export PATH="$T/mockbin:$T/tools"
hash -r
[[ "$(command -v aws)" == "$T/mockbin/aws" ]] || {
  echo "ABORT: command -v aws is '$(command -v aws)', not the mock" >&2
  exit 2
}
[[ "$(type -a -P aws)" == "$T/mockbin/aws" ]] || {
  echo "ABORT: more than one aws on PATH: $(type -a -P aws | tr '\n' ' ')" >&2
  exit 2
}
for t in "${TOOLS[@]}"; do
  [[ "$(command -v "$t")" == "$T/tools/$t" ]] || {
    echo "ABORT: tool $t does not resolve to $T/tools/$t" >&2
    exit 2
  }
done
# The script's PATH additionally starts with the fake clock (only for the script runs).
SCRIPT_PATH="$T/clockbin:$PATH"
[[ "$(PATH="$SCRIPT_PATH" command -v date)" == "$T/clockbin/date" &&
  "$(PATH="$SCRIPT_PATH" command -v sleep)" == "$T/clockbin/sleep" ]] || {
  echo "ABORT: the fake clock is not first on the script PATH" >&2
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

LEDGER_REL=".local/state/scholarchain/p6-emr-validation/run-ledger.tsv"
LOCK_REL=".local/state/scholarchain/p6-emr-validation/run.lock"

# ---------------------------------------------------------------- per-case inputs
# new_case <name> <start-mode> <ledger-runs 0..3|none> <job-runs: empty|base|base+1>
# Case dir with a fake clock, a jar, an inputs dir and a B2-conformant job-args file. Prints it.
new_case() {
  local cd="$T/case-$1" led="$3" i
  mkdir -p -- "$cd/home" "$cd/bucket" "$cd/pkg" "$cd/inputs/dblp-p4-run/_manifest"
  case "$4" in
    empty) echo '[]' >"$cd/job-runs.json" ;;
    base) cp -- "$FIX/job-runs-base.json" "$cd/job-runs.json" ;;
    base+1) jq -s 'add' "$FIX/job-runs-base.json" "$FIX/job-run-unledgered.json" >"$cd/job-runs.json" ;;
    *)
      echo "new_case: bad job-runs kind $4" >&2
      return 1
      ;;
  esac
  echo '[]' >"$cd/s3-objects.json"
  printf '%s\n' "$2" >"$cd/start-mode"
  printf '%s\n' "$C0" >"$cd/clock"
  printf 'synthetic jar for %s\n' "$1" >"$cd/pkg/scholarchain-spark-emr-test.jar"
  printf '{"run":"input"}\n' >"$cd/inputs/dblp-p4-run/_manifest/run-manifest.json"
  {
    printf '%s\n' --run-id "$FX_S1"
    printf '%s\n' --input 's3://${BUCKET}/inputs/${RUN_ID}/dblp-p4-run'
    printf '%s\n' --out 's3://${BUCKET}/outputs/${RUN_ID}'
    printf '%s\n' --checkpoint-dir 's3://${BUCKET}/checkpoints/${RUN_ID}'
  } >"$cd/job-args.txt"
  if [[ "$led" != "none" ]]; then
    mkdir -p -- "$(dirname -- "$cd/home/$LEDGER_REL")"
    {
      printf '# ScholarChain Phase 6 EMR Serverless run ledger (max 3 authorised runs)\n'
      printf '# run_id\tspark_run_id\tjar_sha256\tauthorised_utc\tevidence_dir\n'
      local -a rids=("$FX_R1" "$FX_R2" "$FX_R3") sids=("$FX_S1" "$FX_S2" "$FX_S3")
      for ((i = 0; i < led; i++)); do
        printf '%s\t%s\t%s\t2026-11-01T1%s:00:00Z\t/nonexistent/evidence-%s\n' \
          "${rids[$i]}" "${sids[$i]}" "$FX_JAR_SHA" "$i" "$i"
      done
    } >"$cd/home/$LEDGER_REL"
    cp -p -- "$cd/home/$LEDGER_REL" "$cd/ledger-before.tsv"
  fi
  printf '%s\n' "$cd"
}

# set_app <case-dir> <jq filter>: per-case get-application response (mock control file).
set_app() {
  jq "$2" "$FIX/get-application.json" >"$1/get-application.json"
}

# job_state_at <case-dir> <n> <state>: the n-th get-job-run call sets the job state first.
job_state_at() {
  printf 'emr-serverless get-job-run\t%s\tset-job-state\t{"id":"%s","state":"%s"}\n' "$2" "$JOB" "$3" >>"$1/late-add"
}

# run_case <case-dir>: runs the script once; sets RC; output in <case-dir>/out.log. A command
# missing from TOOLS aborts the harness with a message naming it (fail early, not a vague FAIL).
run_case() {
  local cd="$1" jar sha
  jar="$cd/pkg/scholarchain-spark-emr-test.jar"
  sha="$(sha256sum -- "$jar" | cut -d' ' -f1)"
  set +e
  PATH="$SCRIPT_PATH" HOME="$cd/home" MOCK_DIR="$cd" MOCK_CLOCK="$cd/clock" MOCK_REAL_DATE="$REAL_DATE" \
    MOCK_CLOCK_LIMIT="$CLOCK_LIMIT" timeout 300 bash "$RBP" p6-emr-validation "$cd/evidence" "$jar" "$sha" \
    "$cd/inputs" "$cd/job-args.txt" </dev/null >"$cd/out.log" 2>&1
  RC=$?
  set -e
  if grep -qF -- "command not found" "$cd/out.log"; then
    echo "ABORT: case $CURRENT_CASE: a command used by the script, mock or fake clock is missing from the harness TOOLS list: $(grep -m 1 -F -- "command not found" "$cd/out.log")" >&2
    exit 2
  fi
}

PASSES=0
FAILS=0
report() {
  if [[ "$1" == PASS ]]; then PASSES=$((PASSES + 1)); else FAILS=$((FAILS + 1)); fi
  printf '%s case %s: %s\n' "$1" "$2" "$3"
}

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
count_calls() {
  # $1 case dir, $2 fixed substring
  if [[ -f "$1/calls.log" ]]; then grep -cF -- "$2" "$1/calls.log" || true; else echo 0; fi
}
ledger_runs() {
  # data (non-comment) lines of the case ledger, or "absent"
  if [[ -f "$1/home/$LEDGER_REL" ]]; then grep -vc '^#' -- "$1/home/$LEDGER_REL" || true; else echo absent; fi
}
# fake_at <case-dir> <fixed substring> <k>: fake epoch of the k-th call containing it, minus C0.
fake_at() {
  local e
  e="$({ grep -F -- "$2" "$1/clock-calls.log" 2>/dev/null || true; } | sed -n "${3}p" | cut -d' ' -f1)"
  if [[ "$e" =~ ^[0-9]+$ ]]; then echo $((e - C0)); else echo none; fi
}
other_mutations() {
  # mutations other than put-object / start-job-run / cancel-job-run
  { grep -v -e '^MUTATION s3api put-object ' -e '^MUTATION emr-serverless start-job-run ' \
    -e '^MUTATION emr-serverless cancel-job-run ' "$1/mutations.log" 2>/dev/null || true; } | wc -l
}
rec() { jq -r "$2 // \"\"" "$1/evidence/run-record.json" 2>/dev/null || true; }
lock_left() { [[ -e "$1/home/$LOCK_REL" ]]; }

# check_refusal <case-dir> <message> [no-aws-calls]: runs the case once and sets PROBLEMS to ""
# when the script refused before start-job-run as required (exit 1, 0 mutations, 0 start-job-run
# calls, the message, ledger unchanged / not created, lock released), else to the problem list.
check_refusal() {
  local cd="$1" want="$2" strict="${3:-}" m starts
  PROBLEMS=""
  run_case "$cd"
  m=0
  [[ ! -f "$cd/mutations.log" ]] || m="$(wc -l <"$cd/mutations.log")"
  starts="$(count_calls "$cd" "emr-serverless start-job-run")"
  [[ "$RC" == "1" ]] || PROBLEMS+=" exit=$RC"
  [[ "$m" == "0" ]] || PROBLEMS+=" mutations=$m"
  [[ "$starts" == "0" ]] || PROBLEMS+=" start-job-run-calls=$starts"
  grep -qF -- "$want" "$cd/out.log" || PROBLEMS+=" message-missing"
  if [[ "$strict" == "no-aws-calls" && -e "$cd/calls.log" ]]; then
    PROBLEMS+=" aws-calls=$(wc -l <"$cd/calls.log")"
  fi
  if [[ -f "$cd/ledger-before.tsv" ]]; then
    cmp -s -- "$cd/ledger-before.tsv" "$cd/home/$LEDGER_REL" || PROBLEMS+=" ledger-changed"
  else
    [[ ! -e "$cd/home/$LEDGER_REL" ]] || PROBLEMS+=" ledger-created"
  fi
  ! lock_left "$cd" || PROBLEMS+=" lock-left"
}

# expect_refusal <id> <case-dir> <message> [no-aws-calls]: one case line for one refusal run.
expect_refusal() {
  local id="$1" cd="$2" want="$3"
  check_refusal "$cd" "$want" "${4:-}"
  if [[ -z "$PROBLEMS" ]]; then
    report PASS "$id" "refused before any start-job-run (0 mutations): $want"
  else
    report FAIL "$id" "unexpected:$PROBLEMS (see $cd/out.log, $cd/calls.log)"
  fi
}

# ================================================================ cases
# a: local ledger at the limit.
begin a
c="$(new_case a succeed 3 empty)"
expect_refusal a "$c" "already records 3 runs; a further run needs a new human authorisation" no-aws-calls

# b: ledger below the limit, application at the limit (3 terminal runs, 0 active).
begin b
c="$(new_case b succeed 2 base+1)"
expect_refusal b "$c" "application already has 3 job run(s); limit is 3"

# g: one active job run (each active state in turn; the application total stays 2 < 3).
begin g
g_problems=""
for st in SUBMITTED PENDING SCHEDULED RUNNING QUEUED CANCELLING; do
  c="$(new_case "g-$st" succeed none base)"
  jq --arg s "$st" '.[0].state = $s' "$FIX/job-runs-base.json" >"$c/job-runs.json"
  check_refusal "$c" "application has 1 active job run(s); refusing"
  [[ -z "$PROBLEMS" ]] || g_problems+=" [$st:$PROBLEMS (see $c/out.log)]"
done
if [[ -z "$g_problems" ]]; then
  report PASS g "refused for one active job run in each of SUBMITTED PENDING SCHEDULED RUNNING QUEUED CANCELLING (0 mutations)"
else
  report FAIL g "unexpected:$g_problems"
fi

# m1: list-job-runs (active) answers {} (the active call is the only one with --states).
begin m1
c="$(new_case m1 succeed none empty)"
printf '%s\n' "--states" >"$c/omit-jobruns-match"
expect_refusal m1 "$c" "list-job-runs (active) response is empty, not JSON, or has no jobRuns array; refusing"

# m2: list-job-runs (all states) answers {}. Its argv has --region directly after the
# application id; the active call has --states there, so it is answered normally.
begin m2
c="$(new_case m2 succeed none empty)"
printf '%s\n' "--application-id $FX_APP --region" >"$c/omit-jobruns-match"
expect_refusal m2 "$c" "list-job-runs (all) response is empty, not JSON, or has no jobRuns array; refusing"

# c1-c5: application preflight, one control at a time (all other fields valid).
begin c1
c="$(new_case c1 succeed none empty)"
set_app "$c" '.application.architecture = "ARM64"'
expect_refusal c1 "$c" "application architecture 'ARM64' != X86_64"

begin c2
c="$(new_case c2 succeed none empty)"
set_app "$c" 'del(.application.architecture)'
expect_refusal c2 "$c" "application architecture 'UNKNOWN' != X86_64"

begin c3
c="$(new_case c3 succeed none empty)"
set_app "$c" '.application.releaseLabel = "emr-spark-7.12.0"'
expect_refusal c3 "$c" "application releaseLabel 'emr-spark-7.12.0' != emr-spark-8.1.0"

begin c4
c="$(new_case c4 succeed none empty)"
set_app "$c" '.application.state = "STARTED"'
expect_refusal c4 "$c" "application state is STARTED; must be CREATED or STOPPED"

begin c5
c="$(new_case c5 succeed none empty)"
set_app "$c" '.application.name = "scholarchain-p6-other"'
expect_refusal c5 "$c" "application name 'scholarchain-p6-other' != scholarchain-p6-emr-validation"

# d: 70-minute wall cap. The job goes RUNNING and never ends by itself; the mock reports
# CANCELLED after the cancel.
begin d
c="$(new_case d succeed none empty)"
job_state_at "$c" 2 RUNNING
run_case "$c"
problems=""
[[ "$RC" == "3" ]] || problems+=" exit=$RC"
[[ "$(count_mut "$c" "emr-serverless start-job-run")" == "1" ]] || problems+=" start-job-run!=1"
[[ "$(count_mut "$c" "emr-serverless cancel-job-run")" == "1" ]] || problems+=" cancel-job-run!=1"
grep -qE -- "^MUTATION emr-serverless cancel-job-run .*--job-run-id $JOB " "$c/mutations.log" 2>/dev/null ||
  problems+=" cancel-id"
[[ -f "$c/evidence/aws/cancel-job-run-wall-cap.json" ]] || problems+=" no-wall-cap-cancel-evidence"
[[ ! -e "$c/evidence/aws/cancel-job-run-on-exit.json" ]] || problems+=" on-exit-cancel"
t_start="$(fake_at "$c" "emr-serverless start-job-run" 1)"
t_cancel="$(fake_at "$c" "emr-serverless cancel-job-run" 1)"
[[ "$t_start" == "0" ]] || problems+=" start-at=$t_start"
[[ "$t_cancel" == "4200" ]] || problems+=" cancel-at=${t_cancel}s(want 4200)"
grep -qF -- "local wall cap of 70 min reached: cancel-job-run" "$c/out.log" || problems+=" wall-cap-message"
[[ "$(rec "$c" .final_state)" == "CANCELLED" ]] || problems+=" final_state=$(rec "$c" .final_state)"
[[ "$(other_mutations "$c")" == "0" ]] || problems+=" other-mutations"
! lock_left "$c" || problems+=" lock-left"
if [[ -z "$problems" ]]; then
  report PASS d "wall-cap cancel-job-run for $JOB at +${t_cancel} fake s, final CANCELLED, exit 3"
else
  report FAIL d "unexpected:$problems (see $c/out.log, $c/clock-calls.log)"
fi

# d2: the wall-cap cancel has no effect: die after the 15-minute grace, trap cancels again.
begin d2
c="$(new_case d2 succeed none empty)"
job_state_at "$c" 2 RUNNING
: >"$c/cancel-no-effect"
run_case "$c"
problems=""
[[ "$RC" == "1" ]] || problems+=" exit=$RC"
[[ "$(count_mut "$c" "emr-serverless start-job-run")" == "1" ]] || problems+=" start-job-run!=1"
[[ "$(count_mut "$c" "emr-serverless cancel-job-run")" == "2" ]] || problems+=" cancel-job-run!=2"
[[ "$(grep -cE -- "^MUTATION emr-serverless cancel-job-run .*--job-run-id $JOB " "$c/mutations.log" 2>/dev/null || true)" == "2" ]] ||
  problems+=" cancel-id"
[[ -f "$c/evidence/aws/cancel-job-run-wall-cap.json" ]] || problems+=" no-wall-cap-cancel-evidence"
[[ -f "$c/evidence/aws/cancel-job-run-on-exit.json" ]] || problems+=" no-on-exit-cancel-evidence"
t1="$(fake_at "$c" "emr-serverless cancel-job-run" 1)"
t2="$(fake_at "$c" "emr-serverless cancel-job-run" 2)"
[[ "$t1" == "4200" ]] || problems+=" first-cancel-at=${t1}s(want 4200)"
[[ "$t2" == "5100" ]] || problems+=" second-cancel-at=${t2}s(want 5100)"
grep -qF -- "job run did not reach a terminal state after cancellation" "$c/out.log" || problems+=" grace-message"
[[ "$(other_mutations "$c")" == "0" ]] || problems+=" other-mutations"
! lock_left "$c" || problems+=" lock-left"
if [[ -z "$problems" ]]; then
  report PASS d2 "cancels at +${t1} s (wall cap) and +${t2} s (grace expired, EXIT trap), exit 1"
else
  report FAIL d2 "unexpected:$problems (see $c/out.log, $c/clock-calls.log)"
fi

# e: MAX_POLL_FAILURES consecutive get-job-run failures -> die -> EXIT trap cancels.
begin e
c="$(new_case e succeed none empty)"
printf '%s\n' "emr-serverless get-job-run" >"$c/fail-ops"
run_case "$c"
problems=""
[[ "$RC" == "1" ]] || problems+=" exit=$RC"
[[ "$(count_mut "$c" "emr-serverless start-job-run")" == "1" ]] || problems+=" start-job-run!=1"
[[ "$(count_mut "$c" "emr-serverless cancel-job-run")" == "1" ]] || problems+=" cancel-job-run!=1"
grep -qE -- "^MUTATION emr-serverless cancel-job-run .*--job-run-id $JOB " "$c/mutations.log" 2>/dev/null ||
  problems+=" cancel-id"
polls_before="$(awk '/ emr-serverless cancel-job-run /{exit} index($0, "emr-serverless get-job-run") > 0 {n++} END {print n + 0}' \
  "$c/clock-calls.log" 2>/dev/null || echo "?")"
[[ "$polls_before" == "5" ]] || problems+=" get-job-run-before-cancel=$polls_before(want 5)"
[[ -f "$c/evidence/aws/cancel-job-run-on-exit.json" ]] || problems+=" no-on-exit-cancel-evidence"
[[ ! -e "$c/evidence/aws/cancel-job-run-wall-cap.json" ]] || problems+=" wall-cap-cancel"
t_cancel="$(fake_at "$c" "emr-serverless cancel-job-run" 1)"
[[ "$t_cancel" == "120" ]] || problems+=" cancel-at=${t_cancel}s(want 120)"
grep -qF -- "get-job-run failed 5 times in a row" "$c/out.log" || problems+=" message"
[[ "$(other_mutations "$c")" == "0" ]] || problems+=" other-mutations"
! lock_left "$c" || problems+=" lock-left"
if [[ -z "$problems" ]]; then
  report PASS e "5 failed get-job-run, then EXIT-trap cancel-job-run for $JOB at +${t_cancel} s, exit 1"
else
  report FAIL e "unexpected:$problems (see $c/out.log, $c/clock-calls.log)"
fi

# e2: failures that are not consecutive do not stop the run.
begin e2
c="$(new_case e2 succeed none empty)"
for k in 1 2 3 4 6 7 8 9; do printf 'emr-serverless get-job-run\t%s\n' "$k" >>"$c/fail-nth"; done
job_state_at "$c" 5 RUNNING
job_state_at "$c" 10 SUCCESS
run_case "$c"
problems=""
[[ "$RC" == "0" ]] || problems+=" exit=$RC"
[[ "$(count_mut "$c" "emr-serverless cancel-job-run")" == "0" ]] || problems+=" cancel-job-run"
[[ "$(rec "$c" .final_state)" == "SUCCESS" ]] || problems+=" final_state=$(rec "$c" .final_state)"
[[ "$(count_calls "$c" "emr-serverless get-job-run")" == "11" ]] ||
  problems+=" get-job-run-calls=$(count_calls "$c" "emr-serverless get-job-run")(want 11)"
! lock_left "$c" || problems+=" lock-left"
if [[ -z "$problems" ]]; then
  report PASS e2 "4+4 non-consecutive get-job-run failures tolerated; SUCCESS, no cancel, exit 0"
else
  report FAIL e2 "unexpected:$problems (see $c/out.log, $c/calls.log)"
fi

# f: success at the boundary (ledger 2, application 2): run 3 is allowed and counted once.
begin f
c="$(new_case f succeed 2 base)"
job_state_at "$c" 1 RUNNING
job_state_at "$c" 3 SUCCESS
run_case "$c"
problems=""
rid="$(rec "$c" .run_id)"
[[ "$RC" == "0" ]] || problems+=" exit=$RC"
[[ "$(count_mut "$c" "emr-serverless start-job-run")" == "1" ]] || problems+=" start-job-run!=1"
[[ "$(count_mut "$c" "emr-serverless cancel-job-run")" == "0" ]] || problems+=" cancel-job-run"
[[ "$(other_mutations "$c")" == "0" ]] || problems+=" other-mutations"
[[ "$rid" =~ ^p6emr-20261101T000000Z-[0-9a-f]{8}$ ]] || problems+=" run_id=$rid"
grep -qE -- "^MUTATION emr-serverless start-job-run .*--name $rid --client-token $rid --execution-timeout-minutes 60 " \
  "$c/mutations.log" 2>/dev/null || problems+=" start-args"
[[ "$(jq -c . "$c/evidence/retry-policy.json" 2>/dev/null || true)" == '{"maxAttempts":1}' ]] || problems+=" retry-policy"
[[ "$(ledger_runs "$c")" == "3" ]] || problems+=" ledger-runs=$(ledger_runs "$c")(want 3)"
head -n 4 -- "$c/home/$LEDGER_REL" | cmp -s -- - "$c/ledger-before.tsv" || problems+=" ledger-prefix-changed"
[[ "$(tail -n 1 -- "$c/home/$LEDGER_REL" | cut -f1)" == "$rid" ]] || problems+=" ledger-last-run-id"
[[ "$(tail -n 1 -- "$c/home/$LEDGER_REL" | cut -f2)" == "$FX_S1" ]] || problems+=" ledger-spark-run-id"
[[ "$(rec "$c" .final_state)" == "SUCCESS" ]] || problems+=" final_state=$(rec "$c" .final_state)"
[[ "$(rec "$c" .attempt)" == "1" ]] || problems+=" attempt=$(rec "$c" .attempt)"
[[ "$(rec "$c" .job_run_id)" == "$JOB" ]] || problems+=" job_run_id=$(rec "$c" .job_run_id)"
[[ -n "$(rec "$c" .submitted_utc)" && -n "$(rec "$c" .finished_utc)" ]] || problems+=" record-times"
! lock_left "$c" || problems+=" lock-left"
if [[ -z "$problems" ]]; then
  report PASS f "one start-job-run (60 min, maxAttempts 1), ledger 2 -> 3, run-record SUCCESS attempt 1"
else
  report FAIL f "unexpected:$problems (see $c/out.log, $c/mutations.log)"
fi

# f0: success with a fresh ledger.
begin f0
c="$(new_case f0 succeed none empty)"
job_state_at "$c" 1 SUCCESS
run_case "$c"
problems=""
[[ "$RC" == "0" ]] || problems+=" exit=$RC"
[[ "$(count_mut "$c" "emr-serverless start-job-run")" == "1" ]] || problems+=" start-job-run!=1"
[[ "$(ledger_runs "$c")" == "1" ]] || problems+=" ledger-runs=$(ledger_runs "$c")(want 1)"
[[ "$(grep -c '^#' -- "$c/home/$LEDGER_REL" 2>/dev/null || true)" == "2" ]] || problems+=" ledger-header"
[[ "$(tail -n 1 -- "$c/home/$LEDGER_REL" 2>/dev/null | cut -f1)" == "$(rec "$c" .run_id)" ]] || problems+=" ledger-run-id"
[[ "$(rec "$c" .final_state)" == "SUCCESS" ]] || problems+=" final_state=$(rec "$c" .final_state)"
! lock_left "$c" || problems+=" lock-left"
if [[ -z "$problems" ]]; then
  report PASS f0 "fresh ledger: 2 header comments + 1 run line; SUCCESS, exit 0"
else
  report FAIL f0 "unexpected:$problems (see $c/out.log)"
fi

# h: the job succeeds, but the application cannot be confirmed STOPPED in the EXIT trap: every
# get-application after the preflight one (call 1) fails. stop_application_and_wait polls every
# 15 fake s from +0 to its deadline +900 (61 calls), then the trap warns and exits 4.
begin h
c="$(new_case h succeed none empty)"
job_state_at "$c" 1 SUCCESS
for ((k = 2; k <= 90; k++)); do printf 'emr-serverless get-application\t%s\n' "$k" >>"$c/fail-nth"; done
run_case "$c"
problems=""
[[ "$RC" == "4" ]] || problems+=" exit=$RC(want 4)"
[[ "$(count_mut "$c" "emr-serverless start-job-run")" == "1" ]] || problems+=" start-job-run!=1"
[[ "$(count_mut "$c" "emr-serverless cancel-job-run")" == "0" ]] || problems+=" cancel-job-run"
[[ "$(other_mutations "$c")" == "0" ]] || problems+=" other-mutations"
n_app="$(count_calls "$c" "emr-serverless get-application")"
[[ "$n_app" == "62" ]] || problems+=" get-application-calls=$n_app(want 62)"
t_first="$(fake_at "$c" "emr-serverless get-application" 2)"
t_last="$(fake_at "$c" "emr-serverless get-application" 62)"
[[ "$t_first" == "0" ]] || problems+=" first-trap-get-application-at=${t_first}s(want 0)"
[[ "$t_last" == "900" ]] || problems+=" last-trap-get-application-at=${t_last}s(want 900)"
grep -qF -- "NOT confirmed STOPPED" "$c/out.log" || problems+=" warning-missing"
[[ "$(rec "$c" .final_state)" == "SUCCESS" ]] || problems+=" final_state=$(rec "$c" .final_state)"
[[ "$(rec "$c" .attempt)" == "1" ]] || problems+=" attempt=$(rec "$c" .attempt)"
[[ "$(ledger_runs "$c")" == "1" ]] || problems+=" ledger-runs=$(ledger_runs "$c")(want 1)"
! lock_left "$c" || problems+=" lock-left"
if [[ -z "$problems" ]]; then
  report PASS h "job SUCCESS but application not confirmed STOPPED after +${t_last} fake s: WARNING, exit 4"
else
  report FAIL h "unexpected:$problems (see $c/out.log, $c/clock-calls.log)"
fi

HARNESS_DONE=1
printf 'SUMMARY: %d passed, %d failed (work directory %s)\n' "$PASSES" "$FAILS" "$T"
if ((FAILS > 0)); then exit 1; fi
exit 0
