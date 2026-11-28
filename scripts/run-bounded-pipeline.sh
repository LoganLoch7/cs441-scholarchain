#!/usr/bin/env bash
# scripts/run-bounded-pipeline.sh - ONE bounded EMR Serverless Spark job run (Phase 6, HA63).
#
# Author: infra-engineer. Execution authority (O4): HUMAN-ONLY. No agent may execute it.
#
# Bounds and safety:
#   - environment argument must be p6-emr-validation (O2 is NOT closed by this name);
#   - account must equal SCHOLARCHAIN_EXPECTED_ACCOUNT_ID (aws sts get-caller-identity); region
#     forced to us-east-2;
#   - application must be CREATED or STOPPED and have no active job run;
#   - 3-job limit, authoritative from two sources: the application's job runs (list-job-runs, all
#     states) AND the local run ledger at the fixed path
#     $HOME/.local/state/scholarchain/p6-emr-validation/run-ledger.tsv; a 4th run is refused.
#     A lock directory (run.lock next to the ledger) refuses concurrent invocations;
#   - the ledger line is written after preflight and argument validation, BEFORE start-job-run
#     (a submitted job always counts);
#   - start-job-run: execution timeout 60 min, retry maxAttempts=1, client token = name = run id;
#   - local 70-minute wall cap, then cancel-job-run;
#   - on every exit (success, failure, Ctrl-C) the trap cancels a still-active job run, stops the
#     application (waiting for STOPPED) and releases the lock.
# No credentials are read or printed; no `set -x`. All AWS JSON responses are saved.
#
# Run-id convention (code-reviewer B2):
#   - ${RUN_ID} = the infra run id p6emr-<UTC>-<8 hex>, generated here. It is ONLY the S3
#     namespace: inputs/${RUN_ID}/, outputs/${RUN_ID}, checkpoints/${RUN_ID}.
#   - The Spark `--run-id` stays a literal run-<uuid4> written in the args file (never a
#     placeholder). It is recorded in run-record.json as spark_run_id.
#   - The EMR job run is started with --name = --client-token = ${RUN_ID}; its jobRunId is
#     recorded in run-record.json (job_run_id). A failed start-job-run triggers a read-only
#     lookup of job runs named ${RUN_ID} (a second one after 30 s if none is found): none ->
#     final_state START_FAILED ("no job run named ... found at <UTC> and <UTC>"); exactly one,
#     confirmed by get-job-run (name, application, entryPoint = this jar) -> START_AMBIGUOUS,
#     job_run_id recorded, and the exit trap cancels exactly that job run; otherwise ->
#     START_AMBIGUOUS, nothing cancelled, human action. The ledger format is unchanged
#     (scripts/cleanup.sh reads it).
#   - The application must be X86_64 with releaseLabel exactly emr-spark-8.1.0.
#
# AWS CLI flags and response fields: every flag below was written from AWS CLI v2 documentation
# knowledge WITHOUT live verification in the authoring session (no network). The human checks
# them (`aws <service> <op> help`) before the first run.
#
# UNVERIFIED (CLI flags / fields):
#   aws emr-serverless get-application --application-id          -> .application.state/.name/.architecture/.releaseLabel
#   aws emr-serverless list-job-runs --application-id [--states]  -> .jobRuns[] (.name, .state); retention of old runs
#   aws emr-serverless start-job-run --application-id --execution-role-arn --name --client-token
#       --execution-timeout-minutes --retry-policy file:// --job-driver file://
#       --configuration-overrides file://                         -> .jobRunId
#   aws emr-serverless get-job-run --application-id --job-run-id  -> .jobRun.state, .jobRun.attempt,
#       .jobRun.name, .jobRun.applicationId, .jobRun.jobDriver.sparkSubmit.entryPoint
#   aws emr-serverless cancel-job-run --application-id --job-run-id
#   aws emr-serverless stop-application --application-id
#   aws s3api put-object --bucket --key --body --expected-bucket-owner --checksum-algorithm SHA256
#       --checksum-sha256                                         (base64 SHA-256)
#   aws s3api head-object --bucket --key --expected-bucket-owner --checksum-mode ENABLED -> .ContentLength, .ChecksumSHA256
#   aws s3api list-objects-v2 --bucket --prefix --expected-bucket-owner -> .Contents[].Key/.Size
#   jobDriver.sparkSubmit.{entryPoint,entryPointArguments,sparkSubmitParameters};
#   configurationOverrides.monitoringConfiguration.s3MonitoringConfiguration.logUri
# UNVERIFIED (Spark property names): spark.emr-serverless.driver.disk, spark.emr-serverless.executor.disk,
#   spark.emr-serverless.driverEnv.JAVA_HOME (documented in AWS "using-java-runtime.html" per HA63).

set -euo pipefail
umask 077

readonly PROG="run-bounded-pipeline.sh"
readonly REQUIRED_ENVIRONMENT="p6-emr-validation"
readonly REQUIRED_REGION="us-east-2"
readonly MAX_AUTHORIZED_RUNS=3
readonly REQUIRED_RELEASE_LABEL="emr-spark-8.1.0"
readonly START_LOOKUP_DELAY_SECONDS=30
readonly EXECUTION_TIMEOUT_MINUTES=60
readonly WALL_CAP_SECONDS=$((70 * 60))
readonly POLL_SECONDS=30
readonly CANCEL_GRACE_SECONDS=$((15 * 60))
readonly STOP_WAIT_SECONDS=$((15 * 60))
readonly MAX_POLL_FAILURES=5
readonly MAX_PUT_OBJECT_BYTES=$((5 * 1024 * 1024 * 1024))
readonly MAIN_CLASS="scholarchain.spark.RunCollaborationAnalysis"
readonly JAVA17_HOME="/usr/lib/jvm/java-17-amazon-corretto.x86_64/"
readonly SPARK_RUN_ID_RE='^run-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$'
# Raw (pre-substitution) values the args file must use (B2 convention).
readonly RAW_OUT='s3://${BUCKET}/outputs/${RUN_ID}'
readonly RAW_CHECKPOINT='s3://${BUCKET}/checkpoints/${RUN_ID}'
readonly RAW_PATH_PAIRS='s3://${BUCKET}/inputs/${RUN_ID}/params/path-pairs.txt'
readonly RAW_INPUTS_PREFIX='s3://${BUCKET}/inputs/${RUN_ID}/'

usage() {
  cat <<'EOF'
Usage: scripts/run-bounded-pipeline.sh <environment> <new-evidence-dir> <jar> <jar-sha256> <inputs-dir> <job-args-file>

HUMAN-ONLY (O4). Runs exactly one bounded EMR Serverless job.

  <environment>       must be exactly: p6-emr-validation
  <new-evidence-dir>  directory to create (must not exist; outside the repository)
  <jar>               packaged jar from scripts/package.sh (scholarchain-spark-emr-*.jar)
  <jar-sha256>        its lowercase hex SHA-256 (package-manifest.txt jar_sha256)
  <inputs-dir>        local directory uploaded verbatim to s3://<bucket>/inputs/${RUN_ID}/.
                      Layout: <phase-run-id>/... for each input run (e.g. its _manifest/,
                      _SUCCESS and datasets) plus, when the job takes --path-pairs,
                      params/path-pairs.txt. Regular files only; names A-Za-z0-9._=- and /.
  <job-args-file>     one job argument per line (no blank lines, no CR). Placeholders:
                      ${BUCKET} and ${RUN_ID} only. Convention:
                        - ${RUN_ID} is the infra run id (p6emr-<UTC>-<hex>), generated by this
                          script; it is ONLY the S3 namespace;
                        - --run-id <value> is a LITERAL run-<uuid4> (the Spark run id);
                        - input runs:   s3://${BUCKET}/inputs/${RUN_ID}/<phase-run-id>
                        - --path-pairs  s3://${BUCKET}/inputs/${RUN_ID}/params/path-pairs.txt
                        - --out         s3://${BUCKET}/outputs/${RUN_ID}
                        - --checkpoint-dir s3://${BUCKET}/checkpoints/${RUN_ID}
                        - NO --deployment / --application-artifact-sha256 lines (appended:
                          --deployment emr-serverless --application-artifact-sha256 <jar-sha256>)
                      Any other s3:// argument is refused.

Run limit: at most 3 job runs, counted on the application (list-job-runs, all states) and in
the ledger $HOME/.local/state/scholarchain/p6-emr-validation/run-ledger.tsv (lock: run.lock).

Required environment variables:
  SCHOLARCHAIN_EXPECTED_ACCOUNT_ID    12-digit expected AWS account id
  SCHOLARCHAIN_P6_BUCKET              terraform output bucket_name
  SCHOLARCHAIN_P6_APPLICATION_ID      terraform output application_id
  SCHOLARCHAIN_P6_RUNTIME_ROLE_ARN    terraform output runtime_role_arn

Exit codes: 0 job SUCCESS, attempt 1, application STOPPED; 1 error/refusal; 2 usage;
3 job ended not SUCCESS; 4 application could not be confirmed STOPPED; 5 attempt != 1.
EOF
}

die() {
  printf '%s: ERROR: %s\n' "$PROG" "$*" >&2
  exit 1
}
log() { printf '%s: %s\n' "$PROG" "$*"; }
require_cmd() { command -v "$1" >/dev/null 2>&1 || die "required command not found: $1"; }
utc_now() { date -u +%Y-%m-%dT%H:%M:%SZ; }

if [[ $# -ne 6 ]]; then
  usage >&2
  exit 2
fi
if [[ "$1" != "$REQUIRED_ENVIRONMENT" ]]; then
  usage >&2
  die "environment must be '$REQUIRED_ENVIRONMENT' (got '$1'); refusing"
fi

for c in aws jq sha256sum openssl base64 stat find realpath od tr date sleep cmp; do require_cmd "$c"; done

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
readonly REPO_ROOT
outside_repo() {
  local p
  p="$(realpath -m -- "$1")"
  [[ "$p" != "$REPO_ROOT" && "$p" != "$REPO_ROOT"/* ]]
}

# Fixed, documented ledger location (shared with scripts/cleanup.sh).
[[ -n "${HOME:-}" && "$HOME" == /* ]] || die "HOME must be set to an absolute path (ledger location)"
readonly STATE_DIR="$HOME/.local/state/scholarchain/$REQUIRED_ENVIRONMENT"
readonly LEDGER="$STATE_DIR/run-ledger.tsv"
readonly LOCK_DIR="$STATE_DIR/run.lock"
outside_repo "$STATE_DIR" || die "ledger directory $STATE_DIR is inside the repository"

# ---------------------------------------------------------------- state used by the EXIT trap
LOCK_HELD=0
APP_TOUCHED=0
JOB_RUN_ID=""
JOB_TERMINAL=0
FINAL_RC=""
EVIDENCE_DIR=""
APP_ID=""

# aws_json <outfile> <aws args...>: JSON response to outfile, stderr to outfile.stderr.
aws_json() {
  local out="$1"
  shift
  if aws "$@" --region "$REQUIRED_REGION" --output json >"$out" 2>"$out.stderr"; then
    return 0
  fi
  cat -- "$out.stderr" >&2
  return 1
}

# job_page_ok <file>: success only for a non-empty JSON object with a jobRuns ARRAY (the same
# page check as scripts/cleanup.sh JOB_PAGE_CHECK; never `jq -e`, never `.jobRuns // []`).
job_page_ok() {
  [[ -s "$1" ]] || return 1
  [[ "$(jq -r 'if type == "object" and has("jobRuns") and (.jobRuns | type) == "array" then "ok" else "bad" end' \
    "$1" 2>/dev/null)" == "ok" ]]
}

job_state() {
  # $1 = output file. Prints the job state or returns non-zero.
  aws_json "$1" emr-serverless get-job-run --application-id "$APP_ID" --job-run-id "$JOB_RUN_ID" || return 1
  jq -r '.jobRun.state' "$1"
}

stop_application_and_wait() {
  local deadline state n=0 f
  deadline=$(($(date +%s) + STOP_WAIT_SECONDS))
  while :; do
    n=$((n + 1))
    f="$(printf '%s/aws/stop-wait-get-application-%03d.json' "$EVIDENCE_DIR" "$n")"
    if aws_json "$f" emr-serverless get-application --application-id "$APP_ID"; then
      state="$(jq -r '.application.state' "$f")"
      case "$state" in
        STOPPED | CREATED)
          log "application state $state"
          return 0
          ;;
        STARTING | STARTED)
          aws_json "$EVIDENCE_DIR/aws/stop-application-$n.json" \
            emr-serverless stop-application --application-id "$APP_ID" || true
          ;;
        STOPPING) ;;
        *) log "application in unexpected state $state" ;;
      esac
    fi
    if (($(date +%s) >= deadline)); then return 1; fi
    sleep 15
  done
}

on_exit() {
  local rc=$?
  set +e
  trap - EXIT INT TERM
  if [[ "$APP_TOUCHED" == "1" ]]; then
    if [[ -n "$JOB_RUN_ID" && "$JOB_TERMINAL" != "1" ]]; then
      log "job run $JOB_RUN_ID not confirmed terminal: cancelling"
      aws_json "$EVIDENCE_DIR/aws/cancel-job-run-on-exit.json" \
        emr-serverless cancel-job-run --application-id "$APP_ID" --job-run-id "$JOB_RUN_ID"
      local deadline n=0 s
      deadline=$(($(date +%s) + CANCEL_GRACE_SECONDS))
      while (($(date +%s) < deadline)); do
        n=$((n + 1))
        s="$(job_state "$(printf '%s/poll/on-exit-get-job-run-%03d.json' "$EVIDENCE_DIR" "$n")")"
        case "$s" in SUCCESS | FAILED | CANCELLED)
          JOB_TERMINAL=1
          break
          ;;
        esac
        sleep "$POLL_SECONDS"
      done
    fi
    if ! stop_application_and_wait; then
      printf '%s: WARNING: application %s NOT confirmed STOPPED. Stop it manually:\n' "$PROG" "$APP_ID" >&2
      printf '  aws emr-serverless stop-application --region %s --application-id %s\n' "$REQUIRED_REGION" "$APP_ID" >&2
      rc=4
    fi
  fi
  if [[ "$LOCK_HELD" == "1" ]]; then
    rm -f -- "$LOCK_DIR/owner"
    rmdir -- "$LOCK_DIR" || printf '%s: WARNING: could not remove lock %s\n' "$PROG" "$LOCK_DIR" >&2
  fi
  if [[ -n "$FINAL_RC" && "$rc" == "0" ]]; then rc="$FINAL_RC"; fi
  log "exit $rc"
  exit "$rc"
}
trap on_exit EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# ---------------------------------------------------------------- local argument validation
EVIDENCE_DIR="$(realpath -m -- "$2")"
JAR="$(realpath -e -- "$3")" || die "jar not found: $3"
JAR_SHA256="$4"
INPUTS_DIR="$(realpath -e -- "$5")" || die "inputs directory not found: $5"
ARGS_FILE="$(realpath -e -- "$6")" || die "job-args file not found: $6"
readonly EVIDENCE_DIR JAR JAR_SHA256 INPUTS_DIR ARGS_FILE

outside_repo "$EVIDENCE_DIR" || die "evidence directory must be outside the repository"
[[ ! -e "$EVIDENCE_DIR" ]] || die "evidence directory already exists (must be new): $EVIDENCE_DIR"
[[ -d "$(dirname "$EVIDENCE_DIR")" ]] || die "parent of evidence directory does not exist"

[[ "$JAR_SHA256" =~ ^[0-9a-f]{64}$ ]] || die "jar-sha256 must be 64 lowercase hex characters"
[[ -f "$JAR" ]] || die "jar is not a regular file: $JAR"
JAR_NAME="$(basename -- "$JAR")"
readonly JAR_NAME
[[ "$JAR_NAME" =~ ^scholarchain-spark-emr-[A-Za-z0-9._-]+\.jar$ ]] || die "unexpected jar name: $JAR_NAME"
ACTUAL_SHA="$(sha256sum -- "$JAR" | cut -d' ' -f1)"
[[ "$ACTUAL_SHA" == "$JAR_SHA256" ]] || die "jar SHA-256 mismatch (file $ACTUAL_SHA, given $JAR_SHA256)"
JAR_SIZE="$(stat -c %s -- "$JAR")"
readonly JAR_SIZE
((JAR_SIZE <= MAX_PUT_OBJECT_BYTES)) || die "jar larger than 5 GiB"

[[ -d "$INPUTS_DIR" && ! -L "${5%/}" ]] || die "inputs-dir must be a real directory: $5"
if [[ -n "$(find "$INPUTS_DIR" -mindepth 1 \( -type l -o ! \( -type f -o -type d \) \) -print -quit)" ]]; then
  die "inputs-dir contains symlinks or special files; refusing"
fi
declare -a INPUT_RELS=()
mapfile -t INPUT_RELS < <(cd "$INPUTS_DIR" && find . -type f -printf '%P\n' | LC_ALL=C sort)
((${#INPUT_RELS[@]} > 0)) || die "inputs-dir contains no files"
for rel in "${INPUT_RELS[@]}"; do
  # `_` is allowed (e.g. <run>/_manifest/run-manifest.json, _SUCCESS); `.`/`..` segments are not.
  [[ "$rel" =~ ^[A-Za-z0-9._=-]+(/[A-Za-z0-9._=-]+)*$ ]] ||
    die "unsupported input file name (allowed: A-Za-z0-9._=- and /): $rel"
  case "/$rel/" in */./* | */../*) die "unsupported input path: $rel" ;; esac
  sz="$(stat -c %s -- "$INPUTS_DIR/$rel")"
  ((sz <= MAX_PUT_OBJECT_BYTES)) || die "input file larger than 5 GiB: $rel"
done

[[ -f "$ARGS_FILE" ]] || die "job-args file is not a regular file"
if LC_ALL=C grep -q $'\r' -- "$ARGS_FILE"; then die "job-args file contains CR characters"; fi
declare -a RAW_ARGS=()
mapfile -t RAW_ARGS <"$ARGS_FILE"
((${#RAW_ARGS[@]} > 0)) || die "job-args file is empty"

# Raw-argument convention checks (before substitution).
SPARK_RUN_ID=""
seen_out=0
seen_checkpoint=0
seen_path_pairs=0
for ((k = 0; k < ${#RAW_ARGS[@]}; k++)); do
  line="${RAW_ARGS[$k]}"
  next="${RAW_ARGS[$((k + 1))]:-}"
  [[ -n "$line" ]] || die "job-args file contains a blank line (line $((k + 1)))"
  case "$line" in
    --deployment | --deployment=* | --application-artifact-sha256 | --application-artifact-sha256=*)
      die "job-args file must not contain $line (appended by this script)"
      ;;
    --run-id=* | --out=* | --checkpoint-dir=* | --path-pairs=*)
      die "use the two-line form (option line, then value line): $line"
      ;;
    --run-id)
      [[ -z "$SPARK_RUN_ID" ]] || die "--run-id given twice"
      [[ "$next" =~ $SPARK_RUN_ID_RE ]] || die "--run-id must be followed by a literal run-<uuid4> (got '$next')"
      SPARK_RUN_ID="$next"
      ;;
    --out)
      [[ "$next" == "$RAW_OUT" ]] || die "--out must be followed by exactly $RAW_OUT"
      seen_out=$((seen_out + 1))
      ;;
    --checkpoint-dir)
      [[ "$next" == "$RAW_CHECKPOINT" ]] || die "--checkpoint-dir must be followed by exactly $RAW_CHECKPOINT"
      seen_checkpoint=$((seen_checkpoint + 1))
      ;;
    --path-pairs)
      [[ "$next" == "$RAW_PATH_PAIRS" ]] || die "--path-pairs must be followed by exactly $RAW_PATH_PAIRS"
      seen_path_pairs=$((seen_path_pairs + 1))
      ;;
  esac
  if [[ "$line" == *s3://* ]]; then
    case "$line" in
      "$RAW_OUT" | "$RAW_CHECKPOINT") ;;
      "$RAW_INPUTS_PREFIX"*)
        rest="${line#"$RAW_INPUTS_PREFIX"}"
        rest="${rest%/}"
        first="${rest%%/*}"
        [[ -n "$first" && "$first" != "." && "$first" != ".." && -e "$INPUTS_DIR/$first" ]] ||
          die "input argument names '$first', which is not in the inputs directory: $line"
        case "/$rest/" in */./* | */../*) die "unsupported input argument path: $line" ;; esac
        [[ -e "$INPUTS_DIR/$rest" ]] || die "input argument path not in the inputs directory: $line"
        ;;
      *) die "s3:// argument outside the convention (see usage): $line" ;;
    esac
  fi
done
[[ -n "$SPARK_RUN_ID" ]] || die "job-args file has no --run-id line"
[[ "$seen_out" == "1" ]] || die "job-args file needs exactly one --out $RAW_OUT"
[[ "$seen_checkpoint" == "1" ]] || die "job-args file needs exactly one --checkpoint-dir $RAW_CHECKPOINT"
((seen_path_pairs <= 1)) || die "--path-pairs given twice"
if ((seen_path_pairs == 1)); then
  [[ -f "$INPUTS_DIR/params/path-pairs.txt" ]] || die "--path-pairs given but inputs-dir has no params/path-pairs.txt"
elif [[ -e "$INPUTS_DIR/params/path-pairs.txt" ]]; then
  die "inputs-dir has params/path-pairs.txt but the args file has no --path-pairs line"
fi
readonly SPARK_RUN_ID

# ---------------------------------------------------------------- environment
ACCOUNT_ID="${SCHOLARCHAIN_EXPECTED_ACCOUNT_ID:-}"
[[ "$ACCOUNT_ID" =~ ^[0-9]{12}$ ]] || die "SCHOLARCHAIN_EXPECTED_ACCOUNT_ID must be a 12-digit account id"
readonly ACCOUNT_ID
# Names derived exactly as in infra/terraform/locals.tf.
readonly EXPECTED_BUCKET="scholarchain-$REQUIRED_ENVIRONMENT-$ACCOUNT_ID-$REQUIRED_REGION"
readonly EXPECTED_APP_NAME="scholarchain-$REQUIRED_ENVIRONMENT"
readonly EXPECTED_ROLE_ARN="arn:aws:iam::$ACCOUNT_ID:role/scholarchain-$REQUIRED_ENVIRONMENT-runtime"

BUCKET="${SCHOLARCHAIN_P6_BUCKET:-}"
APP_ID="${SCHOLARCHAIN_P6_APPLICATION_ID:-}"
ROLE_ARN="${SCHOLARCHAIN_P6_RUNTIME_ROLE_ARN:-}"
readonly BUCKET APP_ID ROLE_ARN
[[ "$BUCKET" == "$EXPECTED_BUCKET" ]] || die "SCHOLARCHAIN_P6_BUCKET must be $EXPECTED_BUCKET"
[[ "$ROLE_ARN" == "$EXPECTED_ROLE_ARN" ]] || die "SCHOLARCHAIN_P6_RUNTIME_ROLE_ARN must be $EXPECTED_ROLE_ARN"
[[ "$APP_ID" =~ ^[0-9a-z]{8,64}$ ]] || die "SCHOLARCHAIN_P6_APPLICATION_ID is missing or malformed"

for v in AWS_REGION AWS_DEFAULT_REGION; do
  if [[ -n "${!v:-}" && "${!v}" != "$REQUIRED_REGION" ]]; then die "$v is '${!v}', expected $REQUIRED_REGION"; fi
done
export AWS_REGION="$REQUIRED_REGION" AWS_DEFAULT_REGION="$REQUIRED_REGION" AWS_PAGER=""

# ---------------------------------------------------------------- lock + local ledger count
mkdir -p -- "$STATE_DIR"
if mkdir -- "$LOCK_DIR" 2>/dev/null; then
  LOCK_HELD=1
  printf 'pid=%s started_utc=%s\n' "$$" "$(utc_now)" >"$LOCK_DIR/owner"
else
  die "lock $LOCK_DIR exists: another invocation is running, or a previous one died. Check, then remove it by hand."
fi

if [[ -e "$LEDGER" ]]; then
  [[ -f "$LEDGER" ]] || die "ledger is not a regular file: $LEDGER"
  LEDGER_RUNS="$(grep -c -v '^#' -- "$LEDGER" || true)"
else
  LEDGER_RUNS=0
fi
((LEDGER_RUNS < MAX_AUTHORIZED_RUNS)) ||
  die "ledger $LEDGER already records $LEDGER_RUNS runs; a further run needs a new human authorisation"

RUN_ID="p6emr-$(date -u +%Y%m%dT%H%M%SZ)-$(od -An -N4 -tx1 /dev/urandom | tr -d ' \n')"
readonly RUN_ID
[[ "$RUN_ID" =~ ^p6emr-[0-9]{8}T[0-9]{6}Z-[0-9a-f]{8}$ ]] || die "could not build a run id"

# Substitute placeholders (literal replacement; nothing is evaluated).
declare -a JOB_ARGS=()
for line in "${RAW_ARGS[@]}"; do
  arg="${line//'${BUCKET}'/"$BUCKET"}"
  arg="${arg//'${RUN_ID}'/"$RUN_ID"}"
  [[ "$arg" != *'${'* ]] || die "job-args line contains an unknown placeholder: $line"
  JOB_ARGS+=("$arg")
done
JOB_ARGS+=(--deployment emr-serverless --application-artifact-sha256 "$JAR_SHA256")

mkdir -- "$EVIDENCE_DIR"
mkdir -- "$EVIDENCE_DIR/aws" "$EVIDENCE_DIR/poll"
cp -p -- "$ARGS_FILE" "$EVIDENCE_DIR/job-args.raw.txt"
log "run id $RUN_ID (Spark --run-id $SPARK_RUN_ID); evidence $EVIDENCE_DIR"

readonly JAR_KEY="artifacts/$JAR_SHA256/$JAR_NAME"
readonly INPUT_PREFIX="inputs/$RUN_ID/"
SUBMITTED_UTC=""
APP_RELEASE=""
RECORD_NOTE=""

write_record() {
  # $1 state, $2 attempt, $3 finished_utc. spark_run_id = the literal Spark --run-id (r1 m7).
  jq -n --arg note "$RECORD_NOTE" \
    --arg environment "$REQUIRED_ENVIRONMENT" --arg region "$REQUIRED_REGION" \
    --arg account "$ACCOUNT_ID" --arg run_id "$RUN_ID" --arg spark_run_id "$SPARK_RUN_ID" \
    --arg job_run_id "$JOB_RUN_ID" \
    --arg application_id "$APP_ID" --arg release_label "$APP_RELEASE" --arg bucket "$BUCKET" \
    --arg jar_key "$JAR_KEY" --arg jar_sha256 "$JAR_SHA256" --arg jar_size "$JAR_SIZE" \
    --arg input_prefix "$INPUT_PREFIX" --arg output_prefix "outputs/$RUN_ID/" \
    --arg output_run_root "outputs/$RUN_ID/run_id=$SPARK_RUN_ID/" \
    --arg checkpoint_prefix "checkpoints/$RUN_ID/" \
    --arg log_prefix "${JOB_RUN_ID:+logs/applications/$APP_ID/jobs/$JOB_RUN_ID/}" \
    --arg submitted_utc "$SUBMITTED_UTC" --arg final_state "$1" --arg attempt "$2" \
    --arg finished_utc "$3" \
    '{environment: $environment, region: $region, account: $account, run_id: $run_id,
      spark_run_id: $spark_run_id, job_run_id: $job_run_id, application_id: $application_id,
      release_label: $release_label, bucket: $bucket, jar_key: $jar_key, jar_sha256: $jar_sha256,
      jar_size_bytes: $jar_size, input_prefix: $input_prefix, output_prefix: $output_prefix,
      output_run_root: $output_run_root, checkpoint_prefix: $checkpoint_prefix,
      log_prefix: $log_prefix, submitted_utc: $submitted_utc, final_state: $final_state,
      attempt: $attempt, finished_utc: $finished_utc, note: $note}' >"$EVIDENCE_DIR/run-record.json"
}

# ---------------------------------------------------------------- AWS preflight
aws_json "$EVIDENCE_DIR/aws/sts-get-caller-identity.json" sts get-caller-identity ||
  die "aws sts get-caller-identity failed"
CALLER_ACCOUNT="$(jq -r '.Account' "$EVIDENCE_DIR/aws/sts-get-caller-identity.json")"
[[ "$CALLER_ACCOUNT" == "$ACCOUNT_ID" ]] || die "caller account $CALLER_ACCOUNT != SCHOLARCHAIN_EXPECTED_ACCOUNT_ID"

aws_json "$EVIDENCE_DIR/aws/get-application-before.json" \
  emr-serverless get-application --application-id "$APP_ID" || die "get-application failed"
APP_STATE="$(jq -r '.application.state' "$EVIDENCE_DIR/aws/get-application-before.json")"
APP_NAME="$(jq -r '.application.name' "$EVIDENCE_DIR/aws/get-application-before.json")"
APP_ARCH="$(jq -r '.application.architecture // "UNKNOWN"' "$EVIDENCE_DIR/aws/get-application-before.json")"
APP_RELEASE="$(jq -r '.application.releaseLabel' "$EVIDENCE_DIR/aws/get-application-before.json")"
[[ "$APP_NAME" == "$EXPECTED_APP_NAME" ]] || die "application name '$APP_NAME' != $EXPECTED_APP_NAME"
[[ "$APP_ARCH" == "X86_64" ]] || die "application architecture '$APP_ARCH' != X86_64"
[[ "$APP_RELEASE" == "$REQUIRED_RELEASE_LABEL" ]] ||
  die "application releaseLabel '$APP_RELEASE' != $REQUIRED_RELEASE_LABEL (a different label needs a new human decision)"
case "$APP_STATE" in
  CREATED | STOPPED) ;;
  *) die "application state is $APP_STATE; must be CREATED or STOPPED" ;;
esac

aws_json "$EVIDENCE_DIR/aws/list-job-runs-active-before.json" \
  emr-serverless list-job-runs --application-id "$APP_ID" \
  --states SUBMITTED PENDING SCHEDULED RUNNING QUEUED CANCELLING || die "list-job-runs (active) failed"
job_page_ok "$EVIDENCE_DIR/aws/list-job-runs-active-before.json" ||
  die "list-job-runs (active) response is empty, not JSON, or has no jobRuns array; refusing"
ACTIVE="$(jq '.jobRuns | length' "$EVIDENCE_DIR/aws/list-job-runs-active-before.json")"
[[ "$ACTIVE" == "0" ]] || die "application has $ACTIVE active job run(s); refusing"

# Authoritative remote count: every job run on the application, all states.
aws_json "$EVIDENCE_DIR/aws/list-job-runs-all-before.json" \
  emr-serverless list-job-runs --application-id "$APP_ID" || die "list-job-runs (all) failed"
# A malformed response (e.g. {} without jobRuns) is never counted as 0 runs (review n4).
job_page_ok "$EVIDENCE_DIR/aws/list-job-runs-all-before.json" ||
  die "list-job-runs (all) response is empty, not JSON, or has no jobRuns array; refusing"
REMOTE_RUNS="$(jq '.jobRuns | length' "$EVIDENCE_DIR/aws/list-job-runs-all-before.json")"
[[ "$REMOTE_RUNS" =~ ^[0-9]+$ ]] || die "list-job-runs (all) response is empty or not JSON"
((REMOTE_RUNS < MAX_AUTHORIZED_RUNS)) ||
  die "application already has $REMOTE_RUNS job run(s); limit is $MAX_AUTHORIZED_RUNS"
log "preflight OK (account, region $REQUIRED_REGION, application $APP_STATE, release $APP_RELEASE," \
  "no active runs, runs so far: application $REMOTE_RUNS, ledger $LEDGER_RUNS)"
write_record "PREPARED" "" ""

# ---------------------------------------------------------------- uploads
b64_sha256() { openssl dgst -sha256 -binary -- "$1" | base64 -w0; }

put_file() {
  # $1 local file, $2 key, $3 evidence name
  local sum
  sum="$(b64_sha256 "$1")"
  aws_json "$EVIDENCE_DIR/aws/put-object-$3.json" s3api put-object \
    --bucket "$BUCKET" --key "$2" --body "$1" --expected-bucket-owner "$ACCOUNT_ID" \
    --checksum-algorithm SHA256 --checksum-sha256 "$sum" || die "put-object failed: $2"
}

log "uploading jar to s3://$BUCKET/$JAR_KEY"
put_file "$JAR" "$JAR_KEY" "jar"
aws_json "$EVIDENCE_DIR/aws/head-object-jar.json" s3api head-object \
  --bucket "$BUCKET" --key "$JAR_KEY" --expected-bucket-owner "$ACCOUNT_ID" --checksum-mode ENABLED ||
  die "head-object for the jar failed"
[[ "$(jq -r '.ContentLength' "$EVIDENCE_DIR/aws/head-object-jar.json")" == "$JAR_SIZE" ]] ||
  die "uploaded jar size differs from local size"
[[ "$(jq -r '.ChecksumSHA256 // empty' "$EVIDENCE_DIR/aws/head-object-jar.json")" == "$(b64_sha256 "$JAR")" ]] ||
  die "uploaded jar SHA-256 checksum differs or is missing"

log "uploading ${#INPUT_RELS[@]} input file(s) to s3://$BUCKET/$INPUT_PREFIX"
: >"$EVIDENCE_DIR/inputs-local.tsv"
i=0
for rel in "${INPUT_RELS[@]}"; do
  i=$((i + 1))
  put_file "$INPUTS_DIR/$rel" "$INPUT_PREFIX$rel" "$(printf 'input-%05d' "$i")"
  printf '%s\t%s\n' "$INPUT_PREFIX$rel" "$(stat -c %s -- "$INPUTS_DIR/$rel")" >>"$EVIDENCE_DIR/inputs-local.tsv"
done

aws_json "$EVIDENCE_DIR/aws/list-objects-v2-inputs.json" s3api list-objects-v2 \
  --bucket "$BUCKET" --prefix "$INPUT_PREFIX" --expected-bucket-owner "$ACCOUNT_ID" ||
  die "list-objects-v2 for inputs failed"
jq -r '.Contents // [] | .[] | "\(.Key)\t\(.Size)"' "$EVIDENCE_DIR/aws/list-objects-v2-inputs.json" |
  LC_ALL=C sort >"$EVIDENCE_DIR/inputs-remote.tsv"
LC_ALL=C sort -o "$EVIDENCE_DIR/inputs-local.tsv" "$EVIDENCE_DIR/inputs-local.tsv"
cmp -s "$EVIDENCE_DIR/inputs-local.tsv" "$EVIDENCE_DIR/inputs-remote.tsv" ||
  die "remote inputs (count/keys/sizes) differ from local; see inputs-local.tsv / inputs-remote.tsv"
log "inputs verified: ${#INPUT_RELS[@]} object(s), sizes match"

# ---------------------------------------------------------------- job definition
SSP="--class $MAIN_CLASS"
for kv in \
  spark.dynamicAllocation.enabled=false \
  spark.executor.instances=2 \
  spark.driver.cores=4 \
  spark.executor.cores=4 \
  spark.driver.memory=12g \
  spark.executor.memory=12g \
  spark.emr-serverless.driver.disk=20G \
  spark.emr-serverless.executor.disk=20G \
  spark.sql.shuffle.partitions=8 \
  spark.default.parallelism=8 \
  spark.sql.session.timeZone=UTC \
  spark.io.compression.codec=zstd \
  spark.sql.catalogImplementation=in-memory \
  "spark.emr-serverless.driverEnv.JAVA_HOME=$JAVA17_HOME" \
  "spark.executorEnv.JAVA_HOME=$JAVA17_HOME"; do
  SSP+=" --conf $kv"
done
readonly SSP

ARGS_JSON="$(printf '%s\n' "${JOB_ARGS[@]}" | jq -R . | jq -s -c .)"
[[ "$(jq 'length' <<<"$ARGS_JSON")" == "${#JOB_ARGS[@]}" ]] || die "argument encoding mismatch"

jq -n --arg ep "s3://$BUCKET/$JAR_KEY" --arg ssp "$SSP" --argjson args "$ARGS_JSON" \
  '{sparkSubmit: {entryPoint: $ep, entryPointArguments: $args, sparkSubmitParameters: $ssp}}' \
  >"$EVIDENCE_DIR/job-driver.json"
jq -n --arg uri "s3://$BUCKET/logs/" \
  '{monitoringConfiguration: {s3MonitoringConfiguration: {logUri: $uri}}}' \
  >"$EVIDENCE_DIR/configuration-overrides.json"
printf '{"maxAttempts":1}\n' >"$EVIDENCE_DIR/retry-policy.json"

# handle_start_failure <reason>: after a failed start-job-run, a READ-ONLY lookup of the job runs
# named RUN_ID (name = client token = RUN_ID; list-job-runs, every page), recorded in
# run-record.json, then exit through the EXIT trap.
#   - none at the first lookup: wait START_LOOKUP_DELAY_SECONDS (30 s) and look up once more
#            (a job created by a timed-out call may appear late). Still none: final_state
#            START_FAILED with the note "no job run named <RUN_ID> found at <UTC> and <UTC>";
#            the human re-checks list-job-runs before archiving (review n3);
#   - one:   get-job-run must confirm name == RUN_ID, the application, and the job driver
#            entryPoint == s3://<bucket>/<this invocation's JAR_KEY>. Then final_state
#            START_AMBIGUOUS with job_run_id = that id, and the EXIT trap issues at most ONE
#            cancel-job-run, for exactly that id, as it does for any job this invocation started:
#            the job was created by this authorised invocation (client token = this RUN_ID);
#            left running it bills until the 60-minute execution timeout and (UNVERIFIED) may keep
#            the application from stopping. Nothing else is cancelled. If get-job-run does not
#            confirm all three: START_AMBIGUOUS with a note, NO cancel;
#   - more than one, a malformed id, or a failed lookup: final_state START_AMBIGUOUS or
#            START_FAILED with a note; NOTHING is cancelled automatically; the human checks
#            list-job-runs, cancels and archives by hand (incident process, see the README).
# lookup_named <tag>: every page of list-job-runs; ids of job runs named RUN_ID into the global
# LOOKUP_IDS. Returns 1 on any error or malformed page.
LOOKUP_IDS=()
lookup_named() {
  local tag="$1" page=0 token="" pf idf
  local -a pargs
  idf="$EVIDENCE_DIR/aws/start-failure-job-ids-$tag.txt"
  : >"$idf"
  LOOKUP_IDS=()
  while :; do
    page=$((page + 1))
    ((page <= 1000)) || return 1
    pf="$(printf '%s/aws/list-job-runs-after-start-failure-%s-%03d.json' "$EVIDENCE_DIR" "$tag" "$page")"
    pargs=(emr-serverless list-job-runs --application-id "$APP_ID" --max-items 100)
    [[ -z "$token" ]] || pargs+=(--starting-token "$token")
    aws_json "$pf" "${pargs[@]}" || return 1
    job_page_ok "$pf" || return 1
    jq -r --arg r "$RUN_ID" '.jobRuns[] | select(.name == $r) | .id' "$pf" >>"$idf" || return 1
    token="$(jq -r '.NextToken // empty' "$pf")"
    [[ -n "$token" ]] || break
  done
  mapfile -t LOOKUP_IDS <"$idf"
}

handle_start_failure() {
  local reason="$1" t1 t2 id
  t1="$(utc_now)"
  if ! lookup_named first; then
    RECORD_NOTE="job-run lookup after the start failure FAILED at $t1; check list-job-runs for a job run named $RUN_ID by hand"
    write_record "START_FAILED" "" "$(utc_now)"
    die "$reason; the job-run lookup also failed: check for a job run named $RUN_ID by hand (cancel and archive it if it exists)"
  fi
  t2=""
  if ((${#LOOKUP_IDS[@]} == 0)); then
    log "no job run named $RUN_ID found at $t1; looking again in $START_LOOKUP_DELAY_SECONDS s"
    sleep "$START_LOOKUP_DELAY_SECONDS"
    t2="$(utc_now)"
    if ! lookup_named second; then
      RECORD_NOTE="no job run named $RUN_ID found at $t1; the second lookup at $t2 FAILED; check list-job-runs by hand"
      write_record "START_FAILED" "" "$(utc_now)"
      die "$reason; the second job-run lookup failed: check for a job run named $RUN_ID by hand"
    fi
  fi
  if ((${#LOOKUP_IDS[@]} == 0)); then
    RECORD_NOTE="no job run named $RUN_ID found at $t1 and $t2 (second lookup after ${START_LOOKUP_DELAY_SECONDS} s); re-check list-job-runs before archiving"
    write_record "START_FAILED" "" "$(utc_now)"
    die "$reason (no job run named $RUN_ID found at $t1 and $t2). Re-check list-job-runs for that name, then archive this attempt with scripts/archive-evidence.sh"
  fi
  if ((${#LOOKUP_IDS[@]} == 1)) && [[ "${LOOKUP_IDS[0]}" =~ ^[0-9a-z]{8,64}$ ]]; then
    id="${LOOKUP_IDS[0]}"
    # Confirm, before any cancel, that this is the job this invocation submitted.
    if aws_json "$EVIDENCE_DIR/aws/get-job-run-start-ambiguous.json" emr-serverless get-job-run \
      --application-id "$APP_ID" --job-run-id "$id" &&
      [[ "$(jq -r --arg r "$RUN_ID" --arg a "$APP_ID" --arg ep "s3://$BUCKET/$JAR_KEY" \
        'if (.jobRun.name == $r) and (.jobRun.applicationId == $a)
            and (.jobRun.jobDriver.sparkSubmit.entryPoint == $ep) then "ok" else "bad" end' \
        "$EVIDENCE_DIR/aws/get-job-run-start-ambiguous.json" 2>/dev/null)" == "ok" ]]; then
      JOB_RUN_ID="$id"
      RECORD_NOTE="start-job-run reported a failure but job run $JOB_RUN_ID named $RUN_ID (entryPoint s3://$BUCKET/$JAR_KEY) exists; the exit trap cancels exactly this job run"
      write_record "START_AMBIGUOUS" "" "$(utc_now)"
      die "$reason, BUT job run $JOB_RUN_ID named $RUN_ID exists: cancelling exactly that job run; archive it with scripts/archive-evidence.sh after it ends"
    fi
    RECORD_NOTE="start-job-run reported a failure; job run $id is named $RUN_ID but get-job-run did not confirm name/application/entryPoint s3://$BUCKET/$JAR_KEY; NOT cancelled automatically"
    write_record "START_AMBIGUOUS" "" "$(utc_now)"
    die "$reason; job run $id named $RUN_ID could not be confirmed as this invocation's job: NOT cancelled automatically. Human: check, cancel and archive it (see the README)"
  fi
  RECORD_NOTE="start-job-run reported a failure; ${#LOOKUP_IDS[@]} job run(s) named $RUN_ID: ${LOOKUP_IDS[*]}; NOT cancelled automatically"
  write_record "START_AMBIGUOUS" "" "$(utc_now)"
  die "$reason; ${#LOOKUP_IDS[@]} job run(s) named $RUN_ID (${LOOKUP_IDS[*]}): NOT cancelled automatically. Human: cancel and archive each (see the README)"
}

# ---------------------------------------------------------------- ledger (before start) + start
if [[ ! -e "$LEDGER" ]]; then
  printf '# ScholarChain Phase 6 EMR Serverless run ledger (max %s authorised runs)\n' "$MAX_AUTHORIZED_RUNS" >"$LEDGER"
  printf '# run_id\tspark_run_id\tjar_sha256\tauthorised_utc\tevidence_dir\n' >>"$LEDGER"
fi
printf '%s\t%s\t%s\t%s\t%s\n' "$RUN_ID" "$SPARK_RUN_ID" "$JAR_SHA256" "$(utc_now)" "$EVIDENCE_DIR" >>"$LEDGER"

APP_TOUCHED=1
SUBMITTED_UTC="$(utc_now)"
SUBMIT_EPOCH="$(date +%s)"
log "start-job-run (execution timeout ${EXECUTION_TIMEOUT_MINUTES} min, maxAttempts=1)"
# A failed start is recorded (final_state START_FAILED; the response stays in
# aws/start-job-run.json[.stderr]) so that scripts/archive-evidence.sh can archive the attempt
# and scripts/cleanup.sh can match it to its ledger line. The EMR job run is mapped to RUN_ID by
# its name (= client token = RUN_ID); archive-evidence.sh looks it up if the CLI call failed
# after the job was created.
if ! aws_json "$EVIDENCE_DIR/aws/start-job-run.json" emr-serverless start-job-run \
  --application-id "$APP_ID" \
  --execution-role-arn "$ROLE_ARN" \
  --name "$RUN_ID" \
  --client-token "$RUN_ID" \
  --execution-timeout-minutes "$EXECUTION_TIMEOUT_MINUTES" \
  --retry-policy "file://$EVIDENCE_DIR/retry-policy.json" \
  --job-driver "file://$EVIDENCE_DIR/job-driver.json" \
  --configuration-overrides "file://$EVIDENCE_DIR/configuration-overrides.json"; then
  handle_start_failure "start-job-run failed"
fi
JOB_RUN_ID="$(jq -r '.jobRunId // empty' "$EVIDENCE_DIR/aws/start-job-run.json")"
if [[ ! "$JOB_RUN_ID" =~ ^[0-9a-z]{8,64}$ ]]; then
  JOB_RUN_ID=""
  handle_start_failure "start-job-run returned no usable jobRunId"
fi
log "job run id $JOB_RUN_ID"
write_record "SUBMITTED" "" ""

# ---------------------------------------------------------------- poll
STATE=""
CANCEL_REQUESTED=0
CANCEL_DEADLINE=0
POLL_FAILURES=0
n=0
while :; do
  n=$((n + 1))
  f="$(printf '%s/poll/get-job-run-%04d.json' "$EVIDENCE_DIR" "$n")"
  if s="$(job_state "$f")"; then
    POLL_FAILURES=0
    if [[ "$s" != "$STATE" ]]; then log "$(utc_now) state $s"; fi
    STATE="$s"
  else
    POLL_FAILURES=$((POLL_FAILURES + 1))
    ((POLL_FAILURES < MAX_POLL_FAILURES)) || die "get-job-run failed $POLL_FAILURES times in a row"
  fi
  case "$STATE" in
    SUCCESS | FAILED | CANCELLED)
      JOB_TERMINAL=1
      break
      ;;
  esac
  now="$(date +%s)"
  if ((CANCEL_REQUESTED == 0 && now - SUBMIT_EPOCH >= WALL_CAP_SECONDS)); then
    log "local wall cap of $((WALL_CAP_SECONDS / 60)) min reached: cancel-job-run"
    aws_json "$EVIDENCE_DIR/aws/cancel-job-run-wall-cap.json" \
      emr-serverless cancel-job-run --application-id "$APP_ID" --job-run-id "$JOB_RUN_ID" ||
      log "cancel-job-run call failed; still polling"
    CANCEL_REQUESTED=1
    CANCEL_DEADLINE=$((now + CANCEL_GRACE_SECONDS))
  fi
  if ((CANCEL_REQUESTED == 1 && now >= CANCEL_DEADLINE)); then
    die "job run did not reach a terminal state after cancellation"
  fi
  sleep "$POLL_SECONDS"
done

aws_json "$EVIDENCE_DIR/aws/get-job-run-final.json" \
  emr-serverless get-job-run --application-id "$APP_ID" --job-run-id "$JOB_RUN_ID" ||
  die "final get-job-run failed"
FINAL_STATE="$(jq -r '.jobRun.state' "$EVIDENCE_DIR/aws/get-job-run-final.json")"
ATTEMPT="$(jq -r '.jobRun.attempt // "MISSING"' "$EVIDENCE_DIR/aws/get-job-run-final.json")"
write_record "$FINAL_STATE" "$ATTEMPT" "$(utc_now)"
log "final state $FINAL_STATE, attempt $ATTEMPT (record: $EVIDENCE_DIR/run-record.json)"

if [[ "$ATTEMPT" != "1" ]]; then
  printf '%s: ERROR: attempt is %s, expected 1\n' "$PROG" "$ATTEMPT" >&2
  FINAL_RC=5
elif [[ "$FINAL_STATE" != "SUCCESS" ]]; then
  printf '%s: ERROR: job run ended %s\n' "$PROG" "$FINAL_STATE" >&2
  FINAL_RC=3
else
  FINAL_RC=0
fi
# The EXIT trap stops the application and waits for STOPPED, releases the lock, then exits with
# FINAL_RC (or 4).
exit 0
