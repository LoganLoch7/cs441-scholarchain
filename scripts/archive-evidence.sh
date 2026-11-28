#!/usr/bin/env bash
# scripts/archive-evidence.sh - copy ONE Phase 6 EMR Serverless run attempt's evidence to a NEW
# local archive (HA63; archive format 2 for the scripts/cleanup.sh evidence rule, HA64).
#
# Author: infra-engineer. Execution authority (O4): HUMAN-ONLY. No agent may execute it.
#
# Two forms:
#   archive-evidence.sh <env> <run-evidence-dir> <new-archive-dir>
#       an attempt made by scripts/run-bounded-pipeline.sh (its evidence directory holds
#       run-record.json). Works for SUCCESS, FAILED, CANCELLED and NOT-SUBMITTED attempts
#       (start-job-run failed, or the script stopped before start-job-run).
#   archive-evidence.sh <env> --job-run <job-run-id> <new-archive-dir>
#       a job run on the application that has no local evidence directory (for example one
#       that is absent from the run ledger). Its infra RUN_ID is the job run's name.
#
# Run identity (code-reviewer B2): RUN_ID = infra run id p6emr-<UTC>-<8 hex> = S3 namespace
# (inputs/<RUN_ID>/, outputs/<RUN_ID>/, checkpoints/<RUN_ID>/) = EMR job run name and client
# token. The EMR job run id comes from run-record.json, or (if the record has none) from the
# unique job run named RUN_ID in list-job-runs (all states). Spark --run-id = run-<uuid4>.
#
# Copies, object by object (plain get-object with --checksum-mode ENABLED; no tar, no rsync, no
# sync):
#   - logs/applications/<application-id>/jobs/<job-run-id>/   (when a job run exists)
#   - outputs/<RUN_ID>/                                         (the whole prefix: run-level
#     files, _manifest/, _metrics/, run_id=<spark-run-id>/ tables and _checksums/)
#   - inputs/<RUN_ID>/ objects whose key contains "manifest", and inputs/<RUN_ID>/params/
# The checkpoints/<RUN_ID>/ listing is saved (keys only; checkpoints are not evidence).
# Also saved: get-job-run (final job state), the list-job-runs pages, the run's ledger line
# (read under the run.lock convention of run-bounded-pipeline.sh) and the local evidence dir.
#
# Verification (fail closed):
#   - the job run must be terminal (SUCCESS, FAILED, CANCELLED); its name must be RUN_ID;
#   - local file count and sizes match the list-objects-v2 inventory; MD5 matches single-part
#     ETags; SHA-256 matches S3 full-object ChecksumSHA256 where returned;
#   - SUCCESS: log and output objects must exist and the job's own file evidence
#     (export-manifest.json checksumFiles and the _checksums JSON Lines under
#     outputs/<RUN_ID>/run_id=<spark-run-id>/) is recomputed locally;
#   - FAILED/CANCELLED: outputs are recorded as absent or partial (outputs_status);
#   - NOT-SUBMITTED: no job run named RUN_ID may exist; a ledger attempt must have the failed
#     start-job-run response (aws/start-job-run.json[.stderr]) in its evidence directory; an
#     attempt without a ledger line must have made no start-job-run call;
#   - SHA256SUMS written and `sha256sum -c`; the SHA-256 of SHA256SUMS is printed: the operator
#     records it and passes <archive-dir>:<that digest> to scripts/cleanup.sh. chmod -R a-w.
# Read-only towards AWS.
#
# UNVERIFIED (CLI flags / layout): aws s3api list-objects-v2 --bucket --prefix
#   --expected-bucket-owner (.Contents[].Key/.Size/.ETag); aws s3api get-object --bucket --key
#   --expected-bucket-owner --checksum-mode ENABLED <outfile> (.ChecksumSHA256);
#   aws emr-serverless list-job-runs --application-id --max-items --starting-token
#   (.jobRuns[].id/.name/.state, .NextToken); get-job-run (.jobRun.jobRunId/.applicationId/
#   .name/.state/.jobDriver.sparkSubmit.entryPointArguments);
#   the EMR Serverless S3 log layout <logUri>/applications/<application-id>/jobs/<job-run-id>/;
#   whether EMRFS/S3A writes "<dir>_$folder$" marker objects (an object of that name is archived
#   like any other key; scripts/cleanup.sh refuses keys outside the documented layout).

set -euo pipefail
# 077: the archive is read only by the operator (and scripts/cleanup.sh run by the same user);
# nothing needs group/world read access (review nit; 022 was not required).
umask 077

readonly PROG="archive-evidence.sh"
readonly REQUIRED_ENVIRONMENT="p6-emr-validation"
readonly REQUIRED_REGION="us-east-2"
readonly ARCHIVE_FORMAT=2
readonly RUN_ID_RE='^p6emr-[0-9]{8}T[0-9]{6}Z-[0-9a-f]{8}$'
readonly SPARK_RUN_ID_RE='^run-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$'
readonly AWS_ID_RE='^[0-9a-z]{8,64}$'

usage() {
  cat <<EOF
Usage:
  scripts/$PROG <environment> <run-evidence-dir> <new-archive-dir>
  scripts/$PROG <environment> --job-run <job-run-id> <new-archive-dir>

HUMAN-ONLY (O4).
  <environment>       must be exactly: $REQUIRED_ENVIRONMENT
  <run-evidence-dir>  evidence directory of one attempt (contains run-record.json)
  <job-run-id>        EMR job run id of a run without local evidence (name must be a RUN_ID)
  <new-archive-dir>   archive to create (must not exist; outside the repository)

Archive EVERY attempt (succeeded, failed, cancelled, timed out, never started) BEFORE the
bucket lifecycle expires outputs/ and logs/ (14 days; checkpoints/ 3 days).
scripts/cleanup.sh refuses to delete anything unless every relevant run has exactly one valid
archive.

Required environment variables:
  SCHOLARCHAIN_EXPECTED_ACCOUNT_ID   12-digit expected AWS account id
  SCHOLARCHAIN_P6_BUCKET             terraform output bucket_name
  SCHOLARCHAIN_P6_APPLICATION_ID     terraform output application_id
EOF
}

die() {
  printf '%s: ERROR: %s\n' "$PROG" "$*" >&2
  exit 1
}
log() { printf '%s: %s\n' "$PROG" "$*"; }
require_cmd() { command -v "$1" >/dev/null 2>&1 || die "required command not found: $1"; }

if [[ $# -ne 3 && $# -ne 4 ]]; then
  usage >&2
  exit 2
fi
if [[ "$1" != "$REQUIRED_ENVIRONMENT" ]]; then
  usage >&2
  die "environment must be '$REQUIRED_ENVIRONMENT' (got '$1'); refusing"
fi
for c in aws jq sha256sum md5sum openssl base64 stat find realpath sort chmod cp cmp xargs awk date; do require_cmd "$c"; done

MODE="evidence"
RUN_DIR=""
ARG_JOB_RUN_ID=""
if [[ "$2" == "--job-run" ]]; then
  [[ $# -eq 4 ]] || {
    usage >&2
    exit 2
  }
  MODE="job-run"
  ARG_JOB_RUN_ID="$3"
  [[ "$ARG_JOB_RUN_ID" =~ $AWS_ID_RE ]] || die "job run id malformed: $ARG_JOB_RUN_ID"
  ARCHIVE_ARG="$4"
else
  [[ $# -eq 3 && "$2" != -* ]] || {
    usage >&2
    exit 2
  }
  RUN_DIR="$(realpath -e -- "$2")" || die "run evidence directory not found: $2"
  [[ -f "$RUN_DIR/run-record.json" ]] || die "no run-record.json in $RUN_DIR"
  ARCHIVE_ARG="$3"
fi
readonly MODE RUN_DIR ARG_JOB_RUN_ID

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
readonly REPO_ROOT
outside_repo() {
  local p
  p="$(realpath -m -- "$1")"
  [[ "$p" != "$REPO_ROOT" && "$p" != "$REPO_ROOT"/* ]]
}

ARCHIVE="$(realpath -m -- "$ARCHIVE_ARG")"
readonly ARCHIVE
outside_repo "$ARCHIVE" || die "archive must be outside the repository"
[[ ! -e "$ARCHIVE" ]] || die "archive directory already exists (must be new): $ARCHIVE"
[[ -d "$(dirname "$ARCHIVE")" ]] || die "parent of archive directory does not exist"
if [[ -n "$RUN_DIR" ]]; then
  case "$ARCHIVE/" in "$RUN_DIR"/*) die "archive must not be inside the run evidence directory" ;; esac
fi

ACCOUNT_ID="${SCHOLARCHAIN_EXPECTED_ACCOUNT_ID:-}"
[[ "$ACCOUNT_ID" =~ ^[0-9]{12}$ ]] || die "SCHOLARCHAIN_EXPECTED_ACCOUNT_ID must be a 12-digit account id"
readonly ACCOUNT_ID
readonly EXPECTED_BUCKET="scholarchain-$REQUIRED_ENVIRONMENT-$ACCOUNT_ID-$REQUIRED_REGION"
BUCKET="${SCHOLARCHAIN_P6_BUCKET:-}"
[[ "$BUCKET" == "$EXPECTED_BUCKET" ]] || die "SCHOLARCHAIN_P6_BUCKET must be $EXPECTED_BUCKET"
readonly BUCKET
APP_ID="${SCHOLARCHAIN_P6_APPLICATION_ID:-}"
[[ "$APP_ID" =~ $AWS_ID_RE ]] || die "SCHOLARCHAIN_P6_APPLICATION_ID is missing or malformed"
readonly APP_ID

# Fixed ledger location and lock convention (shared with run-bounded-pipeline.sh / cleanup.sh).
[[ -n "${HOME:-}" && "$HOME" == /* ]] || die "HOME must be set to an absolute path (ledger location)"
readonly STATE_DIR="$HOME/.local/state/scholarchain/$REQUIRED_ENVIRONMENT"
readonly LEDGER="$STATE_DIR/run-ledger.tsv"
readonly LOCK_DIR="$STATE_DIR/run.lock"

# ---------------------------------------------------------------- identity from the run record
RUN_ID=""
SPARK_RUN_ID=""
JOB_RUN_ID=""
JOB_RUN_ID_SOURCE="none"
RECORD_STATE="none"
if [[ "$MODE" == "evidence" ]]; then
  rec() { jq -r --arg k "$1" '.[$k] // empty' "$RUN_DIR/run-record.json"; }
  RUN_ID="$(rec run_id)"
  SPARK_RUN_ID="$(rec spark_run_id)"
  JOB_RUN_ID="$(rec job_run_id)"
  RECORD_STATE="$(rec final_state)"
  [[ "$(rec bucket)" == "$BUCKET" ]] || die "run-record bucket differs from SCHOLARCHAIN_P6_BUCKET"
  [[ "$(rec account)" == "$ACCOUNT_ID" ]] || die "run-record account differs from SCHOLARCHAIN_EXPECTED_ACCOUNT_ID"
  [[ "$(rec application_id)" == "$APP_ID" ]] || die "run-record application_id differs from SCHOLARCHAIN_P6_APPLICATION_ID"
  [[ "$RUN_ID" =~ $RUN_ID_RE ]] || die "run-record run_id malformed"
  [[ "$SPARK_RUN_ID" =~ $SPARK_RUN_ID_RE ]] || die "run-record spark_run_id malformed"
  [[ -z "$JOB_RUN_ID" || "$JOB_RUN_ID" =~ $AWS_ID_RE ]] || die "run-record job_run_id malformed"
  [[ -n "$RECORD_STATE" ]] || RECORD_STATE="none"
  [[ -z "$JOB_RUN_ID" ]] || JOB_RUN_ID_SOURCE="run-record"
else
  JOB_RUN_ID="$ARG_JOB_RUN_ID"
  JOB_RUN_ID_SOURCE="argument"
fi

for v in AWS_REGION AWS_DEFAULT_REGION; do
  if [[ -n "${!v:-}" && "${!v}" != "$REQUIRED_REGION" ]]; then die "$v is '${!v}', expected $REQUIRED_REGION"; fi
done
export AWS_REGION="$REQUIRED_REGION" AWS_DEFAULT_REGION="$REQUIRED_REGION" AWS_PAGER=""

# ---------------------------------------------------------------- ledger line (under the lock)
LOCK_HELD=0
release_lock() {
  if [[ "$LOCK_HELD" == "1" ]]; then
    rm -f -- "$LOCK_DIR/owner"
    rmdir -- "$LOCK_DIR" || printf '%s: WARNING: could not remove lock %s\n' "$PROG" "$LOCK_DIR" >&2
    LOCK_HELD=0
  fi
}
trap release_lock EXIT

# Prints the ledger lines (non-comment) to stdout; validates the 5-column format.
LEDGER_LINES=""
if [[ -d "$STATE_DIR" ]]; then
  if mkdir -- "$LOCK_DIR" 2>/dev/null; then
    LOCK_HELD=1
    printf 'pid=%s started_utc=%s by=%s\n' "$$" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$PROG" >"$LOCK_DIR/owner"
  else
    die "lock $LOCK_DIR exists: a run or cleanup is in progress, or a previous one died. Check, then remove it by hand."
  fi
  if [[ -e "$LEDGER" ]]; then
    [[ -f "$LEDGER" ]] || die "ledger is not a regular file: $LEDGER"
    LEDGER_LINES="$(grep -v '^#' -- "$LEDGER" || true)"
  fi
  release_lock
fi

# ---------------------------------------------------------------- archive + preflight
mkdir -- "$ARCHIVE"
mkdir -- "$ARCHIVE/aws" "$ARCHIVE/s3"

aws_json() {
  local out="$1"
  shift
  if aws "$@" --region "$REQUIRED_REGION" --output json >"$out" 2>"$out.stderr"; then return 0; fi
  cat -- "$out.stderr" >&2
  return 1
}

# jq_true <file> <filter> [jq options...]: success ONLY when <file> is non-empty valid JSON and
# <filter> outputs exactly one value, `true`. Never use `jq -e` here: jq 1.6 -e exits 0 on empty
# input, so an empty file would pass an existence check or trip a refusal check wrongly.
jq_true() {
  local file="$1" filter="$2" out
  shift 2
  [[ -s "$file" ]] || return 1
  out="$(jq -c "$@" "$filter" "$file" 2>/dev/null)" || return 1
  [[ "$out" == "true" ]]
}

# start_response_without_job_id <file>: success only when the (failed) start-job-run response
# is empty / whitespace-only, or valid JSON with no jobRunId at all. A response that holds any
# jobRunId, is not JSON, or is missing fails (fail closed: a job run may exist).
start_response_without_job_id() {
  local f="$1" ids
  [[ -f "$f" ]] || return 1
  grep -q '[^[:space:]]' "$f" || return 0
  ids="$(jq -r 'if type == "object" then ((.jobRunId // "") | tostring) else "" end' "$f" 2>/dev/null)" || return 1
  [[ -z "${ids//[[:space:]]/}" ]]
}

aws_json "$ARCHIVE/aws/sts-get-caller-identity.json" sts get-caller-identity || die "sts get-caller-identity failed"
[[ "$(jq -r .Account "$ARCHIVE/aws/sts-get-caller-identity.json")" == "$ACCOUNT_ID" ]] ||
  die "caller account differs from SCHOLARCHAIN_EXPECTED_ACCOUNT_ID"

# ---------------------------------------------------------------- job runs (all states, paginated)
page=0
token=""
while :; do
  page=$((page + 1))
  ((page <= 1000)) || die "list-job-runs: too many pages"
  pf="$(printf '%s/aws/list-job-runs-all-%03d.json' "$ARCHIVE" "$page")"
  pargs=(emr-serverless list-job-runs --application-id "$APP_ID" --max-items 100)
  [[ -z "$token" ]] || pargs+=(--starting-token "$token")
  aws_json "$pf" "${pargs[@]}" || die "list-job-runs failed (page $page)"
  jq_true "$pf" 'type == "object" and has("jobRuns") and (.jobRuns | type == "array")' ||
    die "list-job-runs page $page is empty, not a JSON object, or has no jobRuns array"
  token="$(jq -r '.NextToken // empty' "$pf")"
  [[ -n "$token" ]] || break
done
jq -s '[.[] | .jobRuns // [] | .[]]' "$ARCHIVE"/aws/list-job-runs-all-*.json >"$ARCHIVE/aws/job-runs-all.json"

if [[ "$MODE" == "job-run" ]]; then
  # The name of the given job run is its RUN_ID.
  RUN_ID="$(jq -r --arg j "$JOB_RUN_ID" '[.[] | select(.id == $j)] | if length == 1 then .[0].name else empty end' \
    "$ARCHIVE/aws/job-runs-all.json")"
  [[ "$RUN_ID" =~ $RUN_ID_RE ]] || die "job run $JOB_RUN_ID not found exactly once, or its name is not a RUN_ID"
fi
readonly RUN_ID

mapfile -t NAMED < <(jq -r --arg r "$RUN_ID" '.[] | select(.name == $r) | .id' "$ARCHIVE/aws/job-runs-all.json")
if [[ -z "$JOB_RUN_ID" ]]; then
  case "${#NAMED[@]}" in
    0) ;;
    1)
      JOB_RUN_ID="${NAMED[0]}"
      JOB_RUN_ID_SOURCE="list-job-runs"
      [[ "$JOB_RUN_ID" =~ $AWS_ID_RE ]] || die "list-job-runs returned a malformed id for $RUN_ID"
      ;;
    *) die "${#NAMED[@]} job runs are named $RUN_ID; human investigation required" ;;
  esac
else
  [[ "${#NAMED[@]}" == "1" && "${NAMED[0]}" == "$JOB_RUN_ID" ]] ||
    die "list-job-runs does not show exactly one job run named $RUN_ID with id $JOB_RUN_ID"
fi
readonly JOB_RUN_ID JOB_RUN_ID_SOURCE

# ---------------------------------------------------------------- final job state
arg_after() {
  # $1 json file, $2 jq path to the argument array, $3 option: prints each following value.
  jq -r --arg o "$3" "($2 // []) as \$a | range(0; (\$a | length) - 1) as \$i | select(\$a[\$i] == \$o) | \$a[\$i + 1]" "$1"
}

if [[ -n "$JOB_RUN_ID" ]]; then
  aws_json "$ARCHIVE/aws/get-job-run.json" emr-serverless get-job-run \
    --application-id "$APP_ID" --job-run-id "$JOB_RUN_ID" || die "get-job-run failed"
  jq_true "$ARCHIVE/aws/get-job-run.json" \
    '.jobRun.jobRunId == $j and .jobRun.applicationId == $a and .jobRun.name == $r' \
    --arg j "$JOB_RUN_ID" --arg a "$APP_ID" --arg r "$RUN_ID" ||
    die "get-job-run response empty, not JSON, or identity (id/application/name) mismatch"
  FINAL_STATE="$(jq -r '.jobRun.state' "$ARCHIVE/aws/get-job-run.json")"
  case "$FINAL_STATE" in
    SUCCESS | FAILED | CANCELLED) ;;
    *) die "job run $JOB_RUN_ID is $FINAL_STATE (not terminal); archive after it ends" ;;
  esac
  mapfile -t RID < <(arg_after "$ARCHIVE/aws/get-job-run.json" '.jobRun.jobDriver.sparkSubmit.entryPointArguments' --run-id)
  if ((${#RID[@]} > 0)); then
    [[ "${#RID[@]}" == "1" && "${RID[0]}" =~ $SPARK_RUN_ID_RE ]] || die "job driver --run-id malformed or repeated"
    if [[ -z "$SPARK_RUN_ID" ]]; then
      SPARK_RUN_ID="${RID[0]}"
    else
      [[ "${RID[0]}" == "$SPARK_RUN_ID" ]] || die "job driver --run-id differs from run-record spark_run_id"
    fi
  fi
  case "$RECORD_STATE" in
    SUCCESS | FAILED | CANCELLED)
      [[ "$RECORD_STATE" == "$FINAL_STATE" ]] || die "run-record final_state $RECORD_STATE differs from job state $FINAL_STATE"
      ;;
  esac
  START_JOB_RUN="submitted"
else
  FINAL_STATE="NOT_SUBMITTED"
  case "$RECORD_STATE" in
    PREPARED | START_FAILED) ;;
    *) die "no job run exists for $RUN_ID but run-record final_state is $RECORD_STATE" ;;
  esac
fi
if [[ "$FINAL_STATE" == "SUCCESS" ]]; then
  [[ "$SPARK_RUN_ID" =~ $SPARK_RUN_ID_RE ]] || die "successful run without a Spark run id"
fi
readonly FINAL_STATE SPARK_RUN_ID

# ---------------------------------------------------------------- ledger record of this run
LEDGER_MATCH="$(awk -F'\t' -v r="$RUN_ID" '$1 == r' <<<"$LEDGER_LINES")"
LEDGER_N=0
[[ -z "$LEDGER_MATCH" ]] || LEDGER_N="$(printf '%s\n' "$LEDGER_MATCH" | wc -l)"
case "$LEDGER_N" in
  0) LEDGER_RECORD="absent" ;;
  1)
    LEDGER_RECORD="present"
    [[ "$(awk -F'\t' '{print NF}' <<<"$LEDGER_MATCH")" == "5" ]] || die "ledger line for $RUN_ID does not have 5 columns"
    [[ -z "$SPARK_RUN_ID" || "$(cut -f2 <<<"$LEDGER_MATCH")" == "$SPARK_RUN_ID" ]] ||
      die "ledger spark_run_id for $RUN_ID differs"
    ;;
  *) die "ledger has $LEDGER_N lines for $RUN_ID" ;;
esac

if [[ "$FINAL_STATE" == "NOT_SUBMITTED" ]]; then
  if [[ "$LEDGER_RECORD" == "present" ]]; then
    [[ -f "$RUN_DIR/aws/start-job-run.json" && -s "$RUN_DIR/aws/start-job-run.json.stderr" ]] ||
      die "ledger attempt $RUN_ID has no failed start-job-run response (aws/start-job-run.json[.stderr])"
    start_response_without_job_id "$RUN_DIR/aws/start-job-run.json" ||
      die "start-job-run response holds a jobRunId or is not JSON, but no job run is named $RUN_ID; human investigation required"
    START_JOB_RUN="failed"
  else
    [[ ! -e "$RUN_DIR/aws/start-job-run.json" ]] ||
      die "attempt $RUN_ID called start-job-run but has no ledger line; human investigation required"
    START_JOB_RUN="not-attempted"
  fi
fi
readonly START_JOB_RUN LEDGER_RECORD
log "archiving run $RUN_ID (Spark ${SPARK_RUN_ID:-none}, job run ${JOB_RUN_ID:-none} via $JOB_RUN_ID_SOURCE," \
  "state $FINAL_STATE, ledger $LEDGER_RECORD) to $ARCHIVE"

# ---------------------------------------------------------------- inventory
INVENTORY="$ARCHIVE/inventory.tsv"
MARKERS="$ARCHIVE/folder-markers.tsv"
: >"$INVENTORY.unsorted"
: >"$MARKERS"

list_prefix() {
  # $1 = label, $2 = prefix, $3 = jq key filter ("" = listing only, nothing archived)
  local out="$ARCHIVE/aws/list-objects-v2-$1.json"
  aws_json "$out" s3api list-objects-v2 --bucket "$BUCKET" --prefix "$2" \
    --expected-bucket-owner "$ACCOUNT_ID" || die "list-objects-v2 failed for $2"
  # The response must be a JSON object (UNVERIFIED: the CLI prints an object even for an empty
  # prefix). Keys with TAB or newline would break the TSV inventory: refuse them.
  jq_true "$out" 'type == "object" and ((.Contents // []) | type == "array")
      and ([.Contents // [] | .[] | select((.Key | type) != "string")] | length == 0)
      and ([.Contents // [] | .[] | .Key | select(test("[\t\n\r]"))] | length == 0)' ||
    die "list-objects-v2 for $2 is empty / not JSON, or a key contains a TAB/CR/LF character; refusing"
  [[ -n "$3" ]] || return 0
  jq -r "$3"' | "\(.Key)\t\(.Size)\t\(.ETag)"' "$out" >>"$INVENTORY.unsorted"
}

if [[ -n "$JOB_RUN_ID" ]]; then
  list_prefix logs "logs/applications/$APP_ID/jobs/$JOB_RUN_ID/" '.Contents // [] | .[]'
fi
list_prefix outputs "outputs/$RUN_ID/" '.Contents // [] | .[]'
list_prefix inputs-manifests-params "inputs/$RUN_ID/" \
  '.Contents // [] | .[] | select((.Key | ascii_downcase | contains("manifest")) or (.Key | startswith("inputs/'"$RUN_ID"'/params/")))'
list_prefix checkpoints "checkpoints/$RUN_ID/" ""

LC_ALL=C sort -u "$INVENTORY.unsorted" >"$INVENTORY.all"
rm -f -- "$INVENTORY.unsorted"

# Separate zero-size folder markers ("key/"), which cannot be local files.
: >"$INVENTORY"
while IFS=$'\t' read -r key size etag; do
  [[ -n "$key" ]] || continue
  [[ "$key" != /* && "$key" != *//* ]] || die "unsupported key: $key"
  case "/$key/" in */./* | */../*) die "unsupported key: $key" ;; esac
  if [[ "$key" == */ ]]; then
    [[ "$size" == "0" ]] || die "non-empty folder marker: $key"
    printf '%s\t%s\t%s\n' "$key" "$size" "$etag" >>"$MARKERS"
  else
    printf '%s\t%s\t%s\n' "$key" "$size" "$etag" >>"$INVENTORY"
  fi
done <"$INVENTORY.all"
rm -f -- "$INVENTORY.all"

COUNT="$(wc -l <"$INVENTORY")"
LOG_COUNT="$(grep -c '^logs/' "$INVENTORY" || true)"
OUT_COUNT="$(grep -c '^outputs/' "$INVENTORY" || true)"
if [[ "$FINAL_STATE" == "SUCCESS" ]]; then
  ((LOG_COUNT > 0)) || die "no log objects found for successful job run $JOB_RUN_ID"
  ((OUT_COUNT > 0)) || die "no output objects found for successful run $RUN_ID"
  OUTPUTS_STATUS="complete"
elif ((OUT_COUNT > 0)); then
  OUTPUTS_STATUS="partial"
else
  OUTPUTS_STATUS="absent"
fi
readonly OUTPUTS_STATUS
log "selected: $LOG_COUNT log object(s), $OUT_COUNT output object(s) (outputs $OUTPUTS_STATUS);" \
  "downloading $COUNT object(s) ($(wc -l <"$MARKERS") folder marker(s) recorded, not downloaded)"

: >"$ARCHIVE/aws/get-object-responses.jsonl"
while IFS=$'\t' read -r key _size _etag; do
  dest="$ARCHIVE/s3/$key"
  mkdir -p -- "$(dirname -- "$dest")"
  [[ ! -e "$dest" ]] || die "local path collision: $dest"
  resp="$ARCHIVE/aws/get-object.last.json"
  aws_json "$resp" s3api get-object --bucket "$BUCKET" --key "$key" \
    --expected-bucket-owner "$ACCOUNT_ID" --checksum-mode ENABLED "$dest" ||
    die "get-object failed: $key"
  jq -c --arg key "$key" '. + {Key: $key}' "$resp" >>"$ARCHIVE/aws/get-object-responses.jsonl"
done <"$INVENTORY"
rm -f -- "$ARCHIVE/aws/get-object.last.json" "$ARCHIVE/aws/get-object.last.json.stderr"

# ---------------------------------------------------------------- verify against the inventory
LOCAL_COUNT="$(find "$ARCHIVE/s3" -type f | wc -l)"
[[ "$LOCAL_COUNT" == "$COUNT" ]] || die "local file count $LOCAL_COUNT != inventory count $COUNT"
md5_checked=0
while IFS=$'\t' read -r key size etag; do
  f="$ARCHIVE/s3/$key"
  [[ -f "$f" ]] || die "missing local file for $key"
  [[ "$(stat -c %s -- "$f")" == "$size" ]] || die "size mismatch for $key"
  e="${etag//\"/}"
  if [[ "$e" =~ ^[0-9a-f]{32}$ ]]; then
    [[ "$(md5sum -- "$f" | cut -d' ' -f1)" == "$e" ]] || die "MD5/ETag mismatch for $key"
    md5_checked=$((md5_checked + 1))
  fi
done <"$INVENTORY"

# S3 full-object SHA-256 checksums returned by get-object (present for our own uploads; a
# composite "<b64>-<parts>" value is skipped).
sha_checked=0
while IFS=$'\t' read -r key sum; do
  [[ -n "$sum" && "$sum" != *-* ]] || continue
  [[ "$(openssl dgst -sha256 -binary -- "$ARCHIVE/s3/$key" | base64 -w0)" == "$sum" ]] ||
    die "S3 ChecksumSHA256 mismatch for $key"
  sha_checked=$((sha_checked + 1))
done < <(jq -r 'select(.ChecksumSHA256 != null) | "\(.Key)\t\(.ChecksumSHA256)"' "$ARCHIVE/aws/get-object-responses.jsonl")
log "verified $COUNT file(s): count and sizes match; $md5_checked MD5/ETag and $sha_checked S3 SHA-256 checksum(s) match"

# ---------------------------------------------------------------- verify the job's own file evidence
OUT_LOCAL="$ARCHIVE/s3/outputs/$RUN_ID"
RUN_ROOT="$OUT_LOCAL/run_id=$SPARK_RUN_ID"
EXPORT_MANIFEST="$OUT_LOCAL/export-manifest.json"
EXPORT_VERIFICATION="NOT_APPLICABLE (final state $FINAL_STATE)"

check_file() {
  # $1 path relative to RUN_ROOT, $2 size, $3 sha256 hex
  local rel="$1" f
  [[ -n "$rel" && "$rel" != /* ]] || die "evidence path is empty or absolute: $rel"
  case "/$rel/" in */./* | */../* | *//*) die "unsupported evidence path: $rel" ;; esac
  f="$RUN_ROOT/$rel"
  [[ -f "$f" ]] || die "file named by the job evidence is missing locally: $rel"
  [[ "$(stat -c %s -- "$f")" == "$2" ]] || die "size differs from job evidence: $rel"
  [[ "$(sha256sum -- "$f" | cut -d' ' -f1)" == "$3" ]] || die "SHA-256 differs from job evidence: $rel"
}

if [[ "$FINAL_STATE" == "SUCCESS" ]]; then
  [[ -f "$EXPORT_MANIFEST" ]] || die "successful run without outputs/$RUN_ID/export-manifest.json"
  [[ -d "$RUN_ROOT" ]] || die "successful run without outputs/$RUN_ID/run_id=$SPARK_RUN_ID/"
  jq_true "$EXPORT_MANIFEST" '.checksumFiles | type == "array" and length > 0' ||
    die "export-manifest.json is empty, not JSON, or has no checksumFiles"
  : >"$ARCHIVE/export-listed-data-files.txt"
  side_count=0
  entry_count=0
  while IFS=$'\t' read -r rel size sha; do
    check_file "$rel" "$size" "$sha"
    side_count=$((side_count + 1))
    while IFS=$'\t' read -r drel dsize dsha; do
      check_file "$drel" "$dsize" "$dsha"
      printf '%s\n' "$drel" >>"$ARCHIVE/export-listed-data-files.txt"
      entry_count=$((entry_count + 1))
    done < <(jq -r '"\(.path)\t\(.sizeBytes)\t\(.sha256)"' "$RUN_ROOT/$rel")
  done < <(jq -r '.checksumFiles[] | "\(.path)\t\(.sizeBytes)\t\(.sha256)"' "$EXPORT_MANIFEST")
  ((entry_count > 0)) || die "the job's checksum files list no data file"
  if jq_true "$EXPORT_MANIFEST" 'has("checksumEntryCount")'; then
    [[ "$(jq -r '.checksumEntryCount' "$EXPORT_MANIFEST")" == "$entry_count" ]] ||
      die "checksumEntryCount differs from the entries read ($entry_count)"
  fi
  LC_ALL=C sort -u -o "$ARCHIVE/export-listed-data-files.txt" "$ARCHIVE/export-listed-data-files.txt"
  (cd "$RUN_ROOT" && find . -type f -name '*.parquet' -printf '%P\n' | LC_ALL=C sort) \
    >"$ARCHIVE/export-local-parquet-files.txt"
  cmp -s "$ARCHIVE/export-listed-data-files.txt" "$ARCHIVE/export-local-parquet-files.txt" ||
    die "local *.parquet files under the run root differ from the job's checksum entries"
  EXPORT_VERIFICATION="PASS ($side_count checksum side file(s), $entry_count data file(s))"
fi
log "job file evidence: $EXPORT_VERIFICATION"

if [[ -n "$RUN_DIR" ]]; then
  cp -pR -- "$RUN_DIR" "$ARCHIVE/run-evidence"
  RUN_EVIDENCE="present"
else
  RUN_EVIDENCE="absent"
fi
if [[ "$LEDGER_RECORD" == "present" ]]; then
  printf '%s\n' "$LEDGER_MATCH" >"$ARCHIVE/ledger-record.tsv"
fi

case "$FINAL_STATE" in
  SUCCESS) EVIDENCE_CLASS="succeeded" ;;
  FAILED) EVIDENCE_CLASS="failed" ;;
  CANCELLED) EVIDENCE_CLASS="cancelled" ;;
  *) EVIDENCE_CLASS="not-submitted" ;;
esac

{
  printf 'archive_format=%s\n' "$ARCHIVE_FORMAT"
  printf 'environment=%s\n' "$REQUIRED_ENVIRONMENT"
  printf 'archived_utc=%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  printf 'bucket=%s\n' "$BUCKET"
  printf 'account=%s\n' "$ACCOUNT_ID"
  printf 'application_id=%s\n' "$APP_ID"
  printf 'run_id=%s\n' "$RUN_ID"
  printf 'spark_run_id=%s\n' "$SPARK_RUN_ID"
  printf 'job_run_id=%s\n' "$JOB_RUN_ID"
  printf 'job_run_id_source=%s\n' "$JOB_RUN_ID_SOURCE"
  printf 'final_state=%s\n' "$FINAL_STATE"
  printf 'record_state=%s\n' "$RECORD_STATE"
  printf 'evidence_class=%s\n' "$EVIDENCE_CLASS"
  printf 'ledger_record=%s\n' "$LEDGER_RECORD"
  printf 'start_job_run=%s\n' "$START_JOB_RUN"
  printf 'run_evidence=%s\n' "$RUN_EVIDENCE"
  printf 'object_count=%s\n' "$COUNT"
  printf 'log_object_count=%s\n' "$LOG_COUNT"
  printf 'output_object_count=%s\n' "$OUT_COUNT"
  printf 'outputs_status=%s\n' "$OUTPUTS_STATUS"
  printf 'md5_checked=%s\n' "$md5_checked"
  printf 's3_sha256_checked=%s\n' "$sha_checked"
  printf 'export_verification=%s\n' "$EXPORT_VERIFICATION"
} >"$ARCHIVE/archive-manifest.txt"

(cd "$ARCHIVE" && find . -type f ! -path ./SHA256SUMS -print0 | LC_ALL=C sort -z |
  xargs -0 sha256sum -- >SHA256SUMS)
(cd "$ARCHIVE" && sha256sum -c --quiet --strict SHA256SUMS) || die "sha256sum -c failed"
SUMS_DIGEST="$(sha256sum -- "$ARCHIVE/SHA256SUMS" | cut -d' ' -f1)"
chmod -R a-w -- "$ARCHIVE"
log "archive complete and read-only: $ARCHIVE (SHA256SUMS verified)"
log "SHA-256 of SHA256SUMS: $SUMS_DIGEST"
log "record it; pass to scripts/cleanup.sh as: $ARCHIVE:$SUMS_DIGEST"
