#!/usr/bin/env bash
# scripts/cleanup.sh - empty the Phase 6 EMR Serverless work bucket before a human-run
# `terraform destroy`, and verify destruction afterwards (HA63; evidence rule M2/HA64).
#
# Author: infra-engineer. Execution authority (O4): HUMAN-ONLY (destructive). No agent may
# execute it. It requires an interactive terminal and a typed confirmation.
#
# Mode 1 (empty):   cleanup.sh <env> <new-evidence-dir> <archive-dir>:<sums-sha256>...
# Mode 1c (check):  cleanup.sh <env> --check-evidence <new-evidence-dir> <archive-dir>:<sums-sha256>...
#   (mode 1 steps 1-3 only; read-only; nothing is stopped or deleted)
#   1. preflight (account, region), takes the run lock ($HOME/.local/state/scholarchain/
#      p6-emr-validation/run.lock, the run-bounded-pipeline.sh convention) and holds it until exit;
#   2. application named scholarchain-p6-emr-validation; no active job run;
#   3. EVIDENCE RULE: every relevant run has exactly one valid archive (see below), else refuse;
#   4. typed confirmation; again no active job run and the job runs (all states) unchanged;
#      stops the application and waits for STOPPED; re-lists the bucket and refuses if it
#      changed since step 3;
#   5. deletes every object (delete-objects, batches of <= 1000; refuses if a key appears that
#      was not in the validated listing), aborts incomplete multipart uploads, then checks
#      list-objects-v2 and list-object-versions are empty;
#   6. PRINTS (never runs) the terraform destroy commands for the human.
# Mode 2 (verify):  cleanup.sh <env> --verify-destroyed <new-evidence-dir>
#   checks: no non-TERMINATED application named scholarchain-p6-*; head-bucket 404/NoSuchBucket;
#   iam get-role NoSuchEntity.
#
# Relevant runs = the UNION of
#   (a) the ledger $HOME/.local/state/scholarchain/p6-emr-validation/run-ledger.tsv (column 1 =
#       RUN_ID; read while holding the lock; a missing or malformed ledger refuses);
#   (b) list-job-runs on the application, ALL states, every page: a job run maps to its RUN_ID by
#       its name (run-bounded-pipeline.sh sets --name = --client-token = RUN_ID);
#   (c) the bucket (full listing, every page): inputs/<RUN_ID>/..., outputs/<RUN_ID>/...,
#       checkpoints/<RUN_ID>/... (whole prefixes) and logs/applications/<app>/jobs/<job-run-id>/...
#       (mapped through (b)). artifacts/... is not run data.
# Refused as UNMAPPED: a job run whose name is not a RUN_ID, two job runs with one name, a
# non-terminal job run, a log prefix of another application or of a job run not in (b), and any
# key outside the layout above.
# Archive rule, per relevant run R (expected job run J and state S from (b); NOT_SUBMITTED when
# no job run is named R): exactly one archive given on the command line has run_id=R, and
#   - the SHA-256 of its SHA256SUMS equals the operator-supplied digest; SHA256SUMS is well
#     formed, lists every regular file exactly once (no extra, no missing file, no symlink or
#     special file) and `sha256sum -c --strict` passes;
#   - archive-manifest.txt (archive_format=2) names this environment, bucket, account,
#     application id, run_id=R, job_run_id=J and final_state=S;
#   - inventory.tsv matches the s3/ files (set, sizes, MD5 of single-part ETags) and covers every
#     current object under outputs/R/ and (if J) logs/applications/<app>/jobs/J/ with the same
#     size and ETag;
#   - SUCCESS: logs and outputs present, outputs_status=complete, and the job's export manifest
#     and _checksums are re-verified as archive-evidence.sh does;
#     FAILED/CANCELLED: get-job-run with the final state, the logs and outputs listings, and
#     outputs_status absent|partial consistent with the archived outputs;
#     NOT_SUBMITTED: no job run, no logs; a ledger attempt carries its ledger line and the failed
#     start-job-run response; an attempt without a ledger line made no start-job-run call;
#   - a ledger run carries ledger-record.tsv identical to the current ledger line;
#   - run-evidence/run-record.json and run-evidence/job-driver.json (when present) name the
#     same run, bucket, application, --out, --checkpoint-dir and --run-id.
# Any archive that names a run that is not relevant also refuses. Any AWS listing error refuses.
#
# UNVERIFIED (CLI flags / fields): emr-serverless list-job-runs --states / --max-items /
#   --starting-token (.jobRuns[].id/.name/.state/.applicationId, .NextToken), get-application,
#   stop-application, list-applications (.applications[].name/.state); s3api list-objects-v2
#   --max-items --starting-token (.Contents[].Key/.Size/.ETag, .NextToken) / delete-objects
#   --delete file:// (.Errors) / list-multipart-uploads (.Uploads[].Key/.UploadId) /
#   abort-multipart-upload --upload-id / list-object-versions (.Versions, .DeleteMarkers) /
#   head-bucket, all with --expected-bucket-owner; iam get-role --role-name; the error texts
#   "Not Found"/"404"/"NoSuchBucket"/"NoSuchEntity".
# UNVERIFIED (S3 layout, review m-e/m-f):
#   - the EMR Serverless log layout logs/applications/<application-id>/jobs/<job-run-id>/...;
#     any other key under logs/ is REFUSED as unmapped (fail closed);
#   - whether EMRFS/Hadoop S3A writes "<dir>_$folder$" marker objects. A marker inside a run
#     prefix (e.g. outputs/<RUN_ID>/run_id=<id>_$folder$) belongs to that run and must be
#     archived; a marker that breaks the RUN_ID segment (outputs/<RUN_ID>_$folder$,
#     outputs_$folder$, logs_$folder$) is REFUSED as unmapped (fail closed; human investigation,
#     incident process).

set -euo pipefail
umask 077

readonly PROG="cleanup.sh"
readonly REQUIRED_ENVIRONMENT="p6-emr-validation"
readonly REQUIRED_REGION="us-east-2"
readonly STOP_WAIT_SECONDS=$((15 * 60))
readonly RUN_ID_RE='^p6emr-[0-9]{8}T[0-9]{6}Z-[0-9a-f]{8}$'
readonly SPARK_RUN_ID_RE='^run-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$'
readonly AWS_ID_RE='^[0-9a-z]{8,64}$'

usage() {
  cat <<EOF
Usage:
  scripts/$PROG <environment> <new-evidence-dir> <archive-dir>:<sha256-of-SHA256SUMS>...
  scripts/$PROG <environment> --check-evidence <new-evidence-dir> <archive-dir>:<sha256-of-SHA256SUMS>...
  scripts/$PROG <environment> --verify-destroyed <new-evidence-dir>

HUMAN-ONLY (O4), destructive. <environment> must be exactly: $REQUIRED_ENVIRONMENT
Evidence directories must be new and outside the repository.
Give one archive (scripts/archive-evidence.sh, format 2) per relevant run - succeeded, failed,
cancelled, timed out and never started - with the digest archive-evidence.sh printed.

Required environment variables:
  SCHOLARCHAIN_EXPECTED_ACCOUNT_ID   12-digit expected AWS account id
  SCHOLARCHAIN_P6_APPLICATION_ID     terraform output application_id (empty/check modes)
EOF
}

die() {
  printf '%s: ERROR: %s\n' "$PROG" "$*" >&2
  exit 1
}
refuse() { die "REFUSED (nothing deleted): $*"; }
log() { printf '%s: %s\n' "$PROG" "$*"; }
require_cmd() { command -v "$1" >/dev/null 2>&1 || die "required command not found: $1"; }

if [[ $# -lt 3 ]]; then
  usage >&2
  exit 2
fi
if [[ "$1" != "$REQUIRED_ENVIRONMENT" ]]; then
  usage >&2
  die "environment must be '$REQUIRED_ENVIRONMENT' (got '$1'); refusing"
fi
for c in aws jq sha256sum md5sum realpath date sleep find sort comm cmp stat awk cut uniq wc; do require_cmd "$c"; done

MODE="empty"
case "$2" in
  --verify-destroyed)
    [[ $# -eq 3 ]] || {
      usage >&2
      exit 2
    }
    MODE="verify"
    EVIDENCE_ARG="$3"
    shift 3
    ;;
  --check-evidence)
    [[ $# -ge 4 ]] || {
      usage >&2
      exit 2
    }
    MODE="check"
    EVIDENCE_ARG="$3"
    shift 3
    ;;
  -*)
    usage >&2
    exit 2
    ;;
  *)
    EVIDENCE_ARG="$2"
    shift 2
    ;;
esac
readonly MODE
declare -a ARCHIVE_ARGS=("$@")

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
readonly REPO_ROOT
EVIDENCE_DIR="$(realpath -m -- "$EVIDENCE_ARG")"
readonly EVIDENCE_DIR
if [[ "$EVIDENCE_DIR" == "$REPO_ROOT" || "$EVIDENCE_DIR" == "$REPO_ROOT"/* ]]; then
  die "evidence directory must be outside the repository"
fi
[[ ! -e "$EVIDENCE_DIR" ]] || die "evidence directory already exists (must be new): $EVIDENCE_DIR"
[[ -d "$(dirname "$EVIDENCE_DIR")" ]] || die "parent of evidence directory does not exist"

ACCOUNT_ID="${SCHOLARCHAIN_EXPECTED_ACCOUNT_ID:-}"
[[ "$ACCOUNT_ID" =~ ^[0-9]{12}$ ]] || die "SCHOLARCHAIN_EXPECTED_ACCOUNT_ID must be a 12-digit account id"
readonly ACCOUNT_ID
# Names derived exactly as in infra/terraform/locals.tf.
readonly BUCKET="scholarchain-$REQUIRED_ENVIRONMENT-$ACCOUNT_ID-$REQUIRED_REGION"
readonly APP_NAME="scholarchain-$REQUIRED_ENVIRONMENT"
readonly ROLE_NAME="scholarchain-$REQUIRED_ENVIRONMENT-runtime"

for v in AWS_REGION AWS_DEFAULT_REGION; do
  if [[ -n "${!v:-}" && "${!v}" != "$REQUIRED_REGION" ]]; then die "$v is '${!v}', expected $REQUIRED_REGION"; fi
done
export AWS_REGION="$REQUIRED_REGION" AWS_DEFAULT_REGION="$REQUIRED_REGION" AWS_PAGER=""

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

preflight() {
  aws_json "$EVIDENCE_DIR/sts-get-caller-identity.json" sts get-caller-identity || die "sts get-caller-identity failed"
  [[ "$(jq -r .Account "$EVIDENCE_DIR/sts-get-caller-identity.json")" == "$ACCOUNT_ID" ]] ||
    die "caller account differs from SCHOLARCHAIN_EXPECTED_ACCOUNT_ID"
  log "preflight OK (account matches, region $REQUIRED_REGION)"
}

# ================================================================ mode 2: verify destroyed
if [[ "$MODE" == "verify" ]]; then
  mkdir -- "$EVIDENCE_DIR"
  preflight
  failures=0

  aws_json "$EVIDENCE_DIR/list-applications.json" emr-serverless list-applications ||
    die "list-applications failed"
  remaining="$(jq -r '.applications // [] | .[]
      | select(.name | startswith("scholarchain-p6-")) | select(.state != "TERMINATED")
      | "\(.id) \(.name) \(.state)"' "$EVIDENCE_DIR/list-applications.json")"
  if [[ -n "$remaining" ]]; then
    printf '%s: FAIL application(s) still present:\n%s\n' "$PROG" "$remaining" >&2
    failures=$((failures + 1))
  else
    log "OK no scholarchain-p6-* application (other than TERMINATED)"
  fi

  if aws s3api head-bucket --bucket "$BUCKET" --region "$REQUIRED_REGION" \
    >"$EVIDENCE_DIR/head-bucket.out" 2>"$EVIDENCE_DIR/head-bucket.stderr"; then
    printf '%s: FAIL bucket %s still exists\n' "$PROG" "$BUCKET" >&2
    failures=$((failures + 1))
  elif grep -Eq 'Not Found|\(404\)|NoSuchBucket' "$EVIDENCE_DIR/head-bucket.stderr"; then
    log "OK bucket $BUCKET: 404/NoSuchBucket"
  else
    printf '%s: FAIL bucket check inconclusive (not a 404):\n' "$PROG" >&2
    cat -- "$EVIDENCE_DIR/head-bucket.stderr" >&2
    failures=$((failures + 1))
  fi

  if aws iam get-role --role-name "$ROLE_NAME" --output json \
    >"$EVIDENCE_DIR/get-role.json" 2>"$EVIDENCE_DIR/get-role.stderr"; then
    printf '%s: FAIL role %s still exists\n' "$PROG" "$ROLE_NAME" >&2
    failures=$((failures + 1))
  elif grep -q 'NoSuchEntity' "$EVIDENCE_DIR/get-role.stderr"; then
    log "OK role $ROLE_NAME: NoSuchEntity"
  else
    printf '%s: FAIL role check inconclusive:\n' "$PROG" >&2
    cat -- "$EVIDENCE_DIR/get-role.stderr" >&2
    failures=$((failures + 1))
  fi

  if ((failures > 0)); then die "$failures destruction check(s) failed; evidence in $EVIDENCE_DIR"; fi
  log "VERIFIED destroyed; evidence in $EVIDENCE_DIR"
  exit 0
fi

# ================================================================ modes 1 / 1c
((${#ARCHIVE_ARGS[@]} > 0)) || {
  usage >&2
  exit 2
}
APP_ID="${SCHOLARCHAIN_P6_APPLICATION_ID:-}"
[[ "$APP_ID" =~ $AWS_ID_RE ]] || die "SCHOLARCHAIN_P6_APPLICATION_ID is missing or malformed"
readonly APP_ID

[[ -n "${HOME:-}" && "$HOME" == /* ]] || die "HOME must be set to an absolute path (ledger location)"
readonly STATE_DIR="$HOME/.local/state/scholarchain/$REQUIRED_ENVIRONMENT"
readonly LEDGER="$STATE_DIR/run-ledger.tsv"
readonly LOCK_DIR="$STATE_DIR/run.lock"

# Parse <archive-dir>:<sha256> (split at the LAST colon).
declare -a ARCHIVE_DIRS=() ARCHIVE_PINS=()
for a in "${ARCHIVE_ARGS[@]}"; do
  [[ "$a" == *:* ]] || die "archive argument must be <archive-dir>:<sha256-of-SHA256SUMS>: $a"
  pin="${a##*:}"
  dir="${a%:*}"
  [[ "$pin" =~ ^[0-9a-f]{64}$ ]] || die "archive digest must be 64 lowercase hex characters: $a"
  [[ -n "$dir" ]] || die "empty archive directory in: $a"
  ARCHIVE_DIRS+=("$dir")
  ARCHIVE_PINS+=("$pin")
done

mkdir -- "$EVIDENCE_DIR"
mkdir -- "$EVIDENCE_DIR/validation"
preflight

# ---------------------------------------------------------------- lock (held until exit)
LOCK_HELD=0
on_exit() {
  local rc=$?
  if [[ "$LOCK_HELD" == "1" ]]; then
    rm -f -- "$LOCK_DIR/owner"
    rmdir -- "$LOCK_DIR" || printf '%s: WARNING: could not remove lock %s\n' "$PROG" "$LOCK_DIR" >&2
  fi
  exit "$rc"
}
trap on_exit EXIT
[[ -d "$STATE_DIR" ]] || refuse "ledger directory $STATE_DIR does not exist"
if mkdir -- "$LOCK_DIR" 2>/dev/null; then
  LOCK_HELD=1
  printf 'pid=%s started_utc=%s by=%s\n' "$$" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$PROG" >"$LOCK_DIR/owner"
else
  refuse "lock $LOCK_DIR exists: a run is in progress, or a previous one died. Check, then remove it by hand."
fi

# ---------------------------------------------------------------- application checks
aws_json "$EVIDENCE_DIR/get-application.json" emr-serverless get-application --application-id "$APP_ID" ||
  refuse "get-application failed"
[[ "$(jq -r .application.name "$EVIDENCE_DIR/get-application.json")" == "$APP_NAME" ]] ||
  refuse "application $APP_ID is not named $APP_NAME"
# Every list-job-runs response must carry a jobRuns array (review m-h); list-objects-v2 may omit
# Contents (empty bucket) but, if present, it must be an array.
readonly JOB_PAGE_CHECK='type == "object" and has("jobRuns") and (.jobRuns | type == "array")'
readonly OBJ_PAGE_CHECK='type == "object" and ((.Contents // []) | type == "array")'

check_no_active() {
  # $1 response file. Refuses unless the active-state listing is valid and empty.
  local active
  aws_json "$1" emr-serverless list-job-runs --application-id "$APP_ID" \
    --states SUBMITTED PENDING SCHEDULED RUNNING QUEUED CANCELLING || refuse "list-job-runs (active) failed"
  jq_true "$1" "$JOB_PAGE_CHECK" || refuse "list-job-runs (active) response is empty or has no jobRuns array"
  active="$(jq '.jobRuns | length' "$1")"
  [[ "$active" == "0" ]] || refuse "$active active job run(s)"
}
check_no_active "$EVIDENCE_DIR/list-job-runs-active.json"

# ================================================================ evidence rule: relevant runs
V="$EVIDENCE_DIR/validation"

# list_pages <label> <items-jq> <page-check-jq> <aws args...>: every page (CLI --max-items /
# --starting-token) into $V/<label>-NNN.json, the concatenated items into $V/<label>.json.
# Every page must satisfy <page-check-jq> (jq_true). Any error refuses.
list_pages() {
  local label="$1" items="$2" check="$3" page=0 token="" pf
  shift 3
  local -a pargs
  while :; do
    page=$((page + 1))
    ((page <= 10000)) || refuse "$label: too many pages"
    pf="$(printf '%s/%s-%03d.json' "$V" "$label" "$page")"
    pargs=("$@" --max-items 1000)
    [[ -z "$token" ]] || pargs+=(--starting-token "$token")
    aws_json "$pf" "${pargs[@]}" || refuse "$label failed (page $page): AWS listing error"
    jq_true "$pf" "$check" || refuse "$label page $page is empty, not a JSON object, or lacks its list (${items#.})"
    token="$(jq -r '.NextToken // empty' "$pf")"
    [[ -n "$token" ]] || break
  done
  jq -s "[.[] | $items // [] | .[]]" "$V/$label"-[0-9][0-9][0-9]*.json >"$V/$label.json" ||
    refuse "$label: cannot combine pages"
}

declare -A REL=() LEDGER_LINE=() JOB_FOR_RUN=() STATE_FOR_RUN=() RUN_FOR_JOB=()

# (a) ledger
[[ -f "$LEDGER" ]] || refuse "ledger $LEDGER not found (it is required to know every attempt)"
cp -p -- "$LEDGER" "$V/run-ledger.tsv"
while IFS= read -r line || [[ -n "$line" ]]; do
  [[ "$line" != \#* ]] || continue
  IFS=$'\t' read -r f1 f2 f3 f4 f5 extra <<<"$line"
  [[ -n "$f5" && -z "${extra:-}" && "$(awk -F'\t' '{print NF}' <<<"$line")" == "5" ]] ||
    refuse "malformed ledger line: $line"
  [[ "$f1" =~ $RUN_ID_RE ]] || refuse "ledger RUN_ID malformed (unmapped): $f1"
  [[ "$f2" =~ $SPARK_RUN_ID_RE ]] || refuse "ledger spark_run_id malformed: $f2"
  [[ -z "${LEDGER_LINE[$f1]+x}" ]] || refuse "ledger lists $f1 twice"
  : "$f3" "$f4"
  LEDGER_LINE[$f1]="$line"
  REL[$f1]=1
done <"$V/run-ledger.tsv"

# (b) job runs, all states
list_pages job-runs '.jobRuns' "$JOB_PAGE_CHECK" emr-serverless list-job-runs --application-id "$APP_ID"
while IFS=$'\t' read -r jid jname jstate japp; do
  [[ -n "$jid$jname$jstate" ]] || continue
  [[ "$jid" =~ $AWS_ID_RE ]] || refuse "job run id malformed (unmapped): $jid"
  [[ "$jname" =~ $RUN_ID_RE ]] || refuse "job run $jid has name '$jname', which is not a RUN_ID (unmapped)"
  [[ -z "$japp" || "$japp" == "$APP_ID" ]] || refuse "job run $jid belongs to application $japp"
  case "$jstate" in
    SUCCESS | FAILED | CANCELLED) ;;
    *) refuse "job run $jid ($jname) is $jstate (not terminal)" ;;
  esac
  [[ -z "${RUN_FOR_JOB[$jid]+x}" ]] || refuse "job run id $jid listed twice"
  [[ -z "${JOB_FOR_RUN[$jname]+x}" ]] || refuse "two job runs are named $jname (ambiguous mapping)"
  RUN_FOR_JOB[$jid]="$jname"
  JOB_FOR_RUN[$jname]="$jid"
  STATE_FOR_RUN[$jname]="$jstate"
  REL[$jname]=1
done < <(jq -r '.[] | [(.id // ""), (.name // ""), (.state // ""), (.applicationId // "")] | @tsv' "$V/job-runs.json")

# (c) bucket objects, whole bucket
list_pages objects '.Contents' "$OBJ_PAGE_CHECK" s3api list-objects-v2 --bucket "$BUCKET" --expected-bucket-owner "$ACCOUNT_ID"
jq_true "$V/objects.json" 'type == "array"
    and ([.[] | select((.Key | type) != "string")] | length == 0)
    and ([.[] | .Key | select(test("[\t\n\r]"))] | length == 0)' ||
  refuse "bucket listing is not a JSON array of string keys, or a key contains a TAB/CR/LF character"
jq -r '.[] | "\(.Key)\t\(.Size)\t\(.ETag)"' "$V/objects.json" | LC_ALL=C sort >"$V/snapshot.tsv"
[[ -z "$(cut -f1 "$V/snapshot.tsv" | uniq -d)" ]] || refuse "the bucket listing repeats a key"

while IFS=$'\t' read -r key _size _etag; do
  [[ -n "$key" ]] || continue
  case "$key" in
    artifacts/?*) ;;
    inputs/* | outputs/* | checkpoints/*)
      r="${key#*/}"
      r="${r%%/*}"
      [[ "$r" =~ $RUN_ID_RE ]] || refuse "unmapped key (prefix is not a RUN_ID): $key"
      REL[$r]=1
      ;;
    logs/applications/*)
      rest="${key#logs/applications/}"
      a="${rest%%/*}"
      rest="${rest#*/}"
      [[ "$a" == "$APP_ID" ]] || refuse "unmapped log key (application '$a'): $key"
      [[ "$rest" == jobs/*/?* ]] || refuse "unmapped log key (not under jobs/<id>/): $key"
      rest="${rest#jobs/}"
      j="${rest%%/*}"
      [[ -n "${RUN_FOR_JOB[$j]+x}" ]] || refuse "unmapped log key (job run '$j' not in list-job-runs): $key"
      ;;
    *) refuse "unmapped key outside artifacts/ inputs/ outputs/ checkpoints/ logs/: $key" ;;
  esac
done <"$V/snapshot.tsv"

mapfile -t RELEVANT < <(printf '%s\n' "${!REL[@]}" | LC_ALL=C sort)
{
  printf '# run_id\tjob_run_id\tstate\tin_ledger\n'
  for r in "${RELEVANT[@]}"; do
    [[ -n "$r" ]] || continue
    printf '%s\t%s\t%s\t%s\n' "$r" "${JOB_FOR_RUN[$r]:-}" "${STATE_FOR_RUN[$r]:-NOT_SUBMITTED}" \
      "$([[ -n "${LEDGER_LINE[$r]+x}" ]] && echo yes || echo no)"
  done
} >"$V/relevant-runs.tsv"
log "relevant runs: $(grep -vc '^#' "$V/relevant-runs.tsv" || true) (ledger, list-job-runs, bucket prefixes)"

# ================================================================ evidence rule: archives
declare -A M=()
load_manifest() {
  local f="$1/archive-manifest.txt" l k
  M=()
  [[ -f "$f" ]] || refuse "no archive-manifest.txt in $1"
  while IFS= read -r l || [[ -n "$l" ]]; do
    [[ "$l" =~ ^([a-z0-9_]+)=(.*)$ ]] || refuse "malformed manifest line in $1: $l"
    k="${BASH_REMATCH[1]}"
    [[ -z "${M[$k]+x}" ]] || refuse "manifest key $k repeated in $1"
    M[$k]="${BASH_REMATCH[2]}"
  done <"$f"
  for k in archive_format environment bucket account application_id run_id spark_run_id job_run_id \
    final_state evidence_class ledger_record start_job_run run_evidence object_count \
    log_object_count output_object_count outputs_status export_verification; do
    [[ -n "${M[$k]+x}" ]] || refuse "manifest key $k missing in $1"
  done
}

# Integrity: pinned SHA256SUMS, exact file set, sha256sum -c.
verify_integrity() {
  local ad="$1" pin="$2" tag="$3"
  [[ -z "$(find "$ad" -mindepth 1 ! -type f ! -type d -print -quit)" ]] ||
    refuse "archive $ad contains a symlink or special file"
  [[ -z "$(find "$ad" -name $'*\n*' -print -quit)" ]] || refuse "archive $ad has a file name with a newline"
  [[ -f "$ad/SHA256SUMS" ]] || refuse "no SHA256SUMS in archive $ad"
  [[ "$(sha256sum <"$ad/SHA256SUMS" | cut -d' ' -f1)" == "$pin" ]] ||
    refuse "SHA256SUMS of $ad does not match the operator-supplied digest"
  if grep -Evq '^[0-9a-f]{64}  \./.+$' "$ad/SHA256SUMS"; then refuse "SHA256SUMS of $ad is malformed"; fi
  sed -E 's/^[0-9a-f]{64}  //' "$ad/SHA256SUMS" | LC_ALL=C sort >"$V/$tag.listed"
  [[ -z "$(uniq -d "$V/$tag.listed")" ]] || refuse "SHA256SUMS of $ad lists a file twice"
  (cd "$ad" && find . -type f ! -path ./SHA256SUMS | LC_ALL=C sort) >"$V/$tag.present"
  cmp -s "$V/$tag.listed" "$V/$tag.present" ||
    refuse "files in $ad differ from SHA256SUMS (extra or missing files; see $V/$tag.listed/.present)"
  (cd "$ad" && sha256sum -c --strict --quiet SHA256SUMS) >"$V/$tag.sha256sum-c" 2>&1 ||
    refuse "SHA256SUMS does not verify in $ad (corrupt or modified file)"
}

declare -A ARCHIVE_FOR_RUN=()
for ((i = 0; i < ${#ARCHIVE_DIRS[@]}; i++)); do
  [[ ! -L "${ARCHIVE_DIRS[$i]%/}" ]] || refuse "archive path is a symlink: ${ARCHIVE_DIRS[$i]}"
  ad="$(realpath -e -- "${ARCHIVE_DIRS[$i]}")" || refuse "archive not found: ${ARCHIVE_DIRS[$i]}"
  [[ -d "$ad" ]] || refuse "archive is not a directory: $ad"
  verify_integrity "$ad" "${ARCHIVE_PINS[$i]}" "archive-$i"
  load_manifest "$ad"
  [[ "${M[archive_format]}" == "2" ]] || refuse "archive $ad is not archive_format=2 (re-archive with the current archive-evidence.sh)"
  [[ "${M[environment]}" == "$REQUIRED_ENVIRONMENT" ]] || refuse "archive $ad is for environment ${M[environment]}"
  [[ "${M[bucket]}" == "$BUCKET" ]] || refuse "archive $ad is for a different bucket (${M[bucket]})"
  [[ "${M[account]}" == "$ACCOUNT_ID" ]] || refuse "archive $ad is for a different account"
  [[ "${M[application_id]}" == "$APP_ID" ]] || refuse "archive $ad is for a different application (${M[application_id]})"
  r="${M[run_id]}"
  [[ "$r" =~ $RUN_ID_RE ]] || refuse "archive $ad run_id malformed: $r"
  [[ -z "${ARCHIVE_FOR_RUN[$r]+x}" ]] || refuse "duplicate archives for run $r: ${ARCHIVE_FOR_RUN[$r]} and $ad"
  [[ -n "${REL[$r]+x}" ]] || refuse "archive $ad is for run $r, which is not a relevant run (wrong RUN_ID?)"
  ARCHIVE_FOR_RUN[$r]="$ad"
  printf 'archive %s run_id=%s integrity=PASS\n' "$ad" "$r" >>"$V/archive-validation.txt"
done

arg_after() {
  # $1 json file, $2 jq path to the argument array, $3 option
  jq -r --arg o "$3" "($2 // []) as \$a | range(0; (\$a | length) - 1) as \$i | select(\$a[\$i] == \$o) | \$a[\$i + 1]" "$1"
}
check_driver_args() {
  # $1 file, $2 jq path, $3 run, $4 spark run id (may be empty), $5 archive (for messages)
  local v
  v="$(arg_after "$1" "$2" --out)"
  [[ "$v" == "s3://$BUCKET/outputs/$3" ]] || refuse "archive $5: job driver --out is '$v'"
  v="$(arg_after "$1" "$2" --checkpoint-dir)"
  [[ "$v" == "s3://$BUCKET/checkpoints/$3" ]] || refuse "archive $5: job driver --checkpoint-dir is '$v'"
  v="$(arg_after "$1" "$2" --run-id)"
  [[ -z "$4" || "$v" == "$4" ]] || refuse "archive $5: job driver --run-id is '$v', expected $4"
}

check_export() {
  # Re-verify the job's own file evidence inside the archive (as archive-evidence.sh does).
  local ad="$1" r="$2" s="$3" root man rel size sha drel dsize dsha entries=0
  root="$ad/s3/outputs/$r/run_id=$s"
  man="$ad/s3/outputs/$r/export-manifest.json"
  [[ -f "$man" && -d "$root" ]] || refuse "archive $ad: successful run without export-manifest.json or run_id=$s/"
  jq_true "$man" '.checksumFiles | type == "array" and length > 0' ||
    refuse "archive $ad: export-manifest.json is empty, not JSON, or has no checksumFiles"
  : >"$V/export-listed.tmp"
  check_one() {
    local f
    [[ -n "$1" && "$1" != /* ]] || refuse "archive $ad: evidence path empty or absolute: $1"
    case "/$1/" in */./* | */../* | *//*) refuse "archive $ad: unsupported evidence path: $1" ;; esac
    f="$root/$1"
    [[ -f "$f" ]] || refuse "archive $ad: file named by the job evidence is missing: $1"
    [[ "$(stat -c %s -- "$f")" == "$2" ]] || refuse "archive $ad: size differs from job evidence: $1"
    [[ "$(sha256sum -- "$f" | cut -d' ' -f1)" == "$3" ]] || refuse "archive $ad: SHA-256 differs from job evidence: $1"
  }
  while IFS=$'\t' read -r rel size sha; do
    check_one "$rel" "$size" "$sha"
    while IFS=$'\t' read -r drel dsize dsha; do
      check_one "$drel" "$dsize" "$dsha"
      printf '%s\n' "$drel" >>"$V/export-listed.tmp"
      entries=$((entries + 1))
    done < <(jq -r '"\(.path)\t\(.sizeBytes)\t\(.sha256)"' "$root/$rel")
  done < <(jq -r '.checksumFiles[] | "\(.path)\t\(.sizeBytes)\t\(.sha256)"' "$man")
  ((entries > 0)) || refuse "archive $ad: the job's checksum files list no data file"
  if jq_true "$man" 'has("checksumEntryCount")'; then
    [[ "$(jq -r '.checksumEntryCount' "$man")" == "$entries" ]] ||
      refuse "archive $ad: checksumEntryCount differs from the entries read ($entries)"
  fi
  LC_ALL=C sort -u -o "$V/export-listed.tmp" "$V/export-listed.tmp"
  (cd "$root" && find . -type f -name '*.parquet' -printf '%P\n' | LC_ALL=C sort) >"$V/export-local.tmp"
  cmp -s "$V/export-listed.tmp" "$V/export-local.tmp" ||
    refuse "archive $ad: *.parquet files under the run root differ from the job's checksum entries"
  rm -f -- "$V/export-listed.tmp" "$V/export-local.tmp"
}

check_run() {
  local r="$1" ad j s inv key size etag e n_logs n_out p
  ad="${ARCHIVE_FOR_RUN[$r]:-}"
  [[ -n "$ad" ]] || refuse "run $r (job run ${JOB_FOR_RUN[$r]:-none}, ${STATE_FOR_RUN[$r]:-NOT_SUBMITTED}) has no archive"
  j="${JOB_FOR_RUN[$r]:-}"
  s="${STATE_FOR_RUN[$r]:-NOT_SUBMITTED}"
  load_manifest "$ad"
  [[ "${M[job_run_id]}" == "$j" ]] || refuse "archive $ad names job run '${M[job_run_id]}', expected '$j' for $r"
  [[ "${M[final_state]}" == "$s" ]] || refuse "archive $ad final_state ${M[final_state]}, current state of $r is $s"

  # Inventory <-> files.
  inv="$ad/inventory.tsv"
  [[ -f "$inv" && -f "$ad/folder-markers.tsv" ]] || refuse "archive $ad: inventory.tsv / folder-markers.tsv missing"
  cut -f1 "$inv" | LC_ALL=C sort >"$V/$r.inv-keys"
  if [[ -d "$ad/s3" ]]; then
    (cd "$ad/s3" && find . -type f -printf '%P\n' | LC_ALL=C sort) >"$V/$r.s3-files"
  else
    : >"$V/$r.s3-files"
  fi
  cmp -s "$V/$r.inv-keys" "$V/$r.s3-files" || refuse "archive $ad: s3/ files differ from inventory.tsv"
  [[ -z "$(uniq -d "$V/$r.inv-keys")" ]] || refuse "archive $ad: inventory.tsv repeats a key"
  n_logs=0
  n_out=0
  while IFS=$'\t' read -r key size etag; do
    case "$key" in
      "outputs/$r/"*) n_out=$((n_out + 1)) ;;
      "inputs/$r/"*) ;;
      *)
        if [[ -n "$j" && "$key" == "logs/applications/$APP_ID/jobs/$j/"* ]]; then
          n_logs=$((n_logs + 1))
        else
          refuse "archive $ad: inventory key outside run $r: $key"
        fi
        ;;
    esac
    [[ "$(stat -c %s -- "$ad/s3/$key")" == "$size" ]] || refuse "archive $ad: size differs from inventory: $key"
    e="${etag//\"/}"
    if [[ "$e" =~ ^[0-9a-f]{32}$ ]]; then
      [[ "$(md5sum -- "$ad/s3/$key" | cut -d' ' -f1)" == "$e" ]] || refuse "archive $ad: MD5/ETag differs: $key"
    fi
  done <"$inv"
  [[ "${M[object_count]}" == "$(wc -l <"$inv")" ]] || refuse "archive $ad: object_count differs from inventory.tsv"
  [[ "${M[log_object_count]}" == "$n_logs" ]] || refuse "archive $ad: log_object_count differs from inventory"
  [[ "${M[output_object_count]}" == "$n_out" ]] || refuse "archive $ad: output_object_count differs from inventory"

  # Coverage of what is about to be deleted.
  : >"$V/$r.must-cover"
  : >"$V/$r.must-cover-markers"
  for p in "outputs/$r/" ${j:+"logs/applications/$APP_ID/jobs/$j/"}; do
    awk -F'\t' -v p="$p" 'index($1, p) == 1 && substr($1, length($1)) != "/"' "$V/snapshot.tsv" >>"$V/$r.must-cover"
    awk -F'\t' -v p="$p" 'index($1, p) == 1 && substr($1, length($1)) == "/"' "$V/snapshot.tsv" >>"$V/$r.must-cover-markers"
  done
  LC_ALL=C sort -o "$V/$r.must-cover" "$V/$r.must-cover"
  LC_ALL=C sort "$inv" >"$V/$r.inv-sorted"
  [[ -z "$(LC_ALL=C comm -23 "$V/$r.must-cover" "$V/$r.inv-sorted")" ]] ||
    refuse "archive $ad does not cover the current objects of $r (see $V/$r.must-cover)"
  LC_ALL=C sort -o "$V/$r.must-cover-markers" "$V/$r.must-cover-markers"
  LC_ALL=C sort "$ad/folder-markers.tsv" >"$V/$r.markers-sorted"
  [[ -z "$(LC_ALL=C comm -23 "$V/$r.must-cover-markers" "$V/$r.markers-sorted")" ]] ||
    refuse "archive $ad does not record the current folder markers of $r"

  # Ledger record.
  if [[ -n "${LEDGER_LINE[$r]+x}" ]]; then
    [[ "${M[ledger_record]}" == "present" && -f "$ad/ledger-record.tsv" ]] ||
      refuse "archive $ad lacks the ledger record of $r"
    [[ "$(cat -- "$ad/ledger-record.tsv")" == "${LEDGER_LINE[$r]}" && "$(wc -l <"$ad/ledger-record.tsv")" == "1" ]] ||
      refuse "archive $ad: ledger-record.tsv differs from the current ledger line of $r"
    [[ "${M[spark_run_id]}" == "$(cut -f2 <<<"${LEDGER_LINE[$r]}")" ]] ||
      refuse "archive $ad: spark_run_id differs from the ledger"
  else
    [[ "${M[ledger_record]}" == "absent" && ! -e "$ad/ledger-record.tsv" ]] ||
      refuse "archive $ad claims a ledger record, but $r is not in the ledger"
  fi

  # Local run evidence.
  case "${M[run_evidence]}" in
    present)
      [[ -f "$ad/run-evidence/run-record.json" ]] || refuse "archive $ad: run-evidence/run-record.json missing"
      jq_true "$ad/run-evidence/run-record.json" \
        '.run_id == $r and .bucket == $b and .application_id == $a and ((.job_run_id // "") == $j or (.job_run_id // "") == "")' \
        --arg r "$r" --arg b "$BUCKET" --arg a "$APP_ID" --arg j "$j" ||
        refuse "archive $ad: run-record.json does not name run $r / bucket / application / job run $j"
      if [[ -f "$ad/run-evidence/job-driver.json" ]]; then
        check_driver_args "$ad/run-evidence/job-driver.json" '.sparkSubmit.entryPointArguments' "$r" "${M[spark_run_id]}" "$ad"
      fi
      ;;
    absent) [[ ! -e "$ad/run-evidence" ]] || refuse "archive $ad: run_evidence=absent but run-evidence/ exists" ;;
    *) refuse "archive $ad: run_evidence=${M[run_evidence]}" ;;
  esac

  # State-specific evidence.
  if [[ -n "$j" ]]; then
    [[ "${M[start_job_run]}" == "submitted" ]] || refuse "archive $ad: start_job_run=${M[start_job_run]} for a submitted run"
    [[ -f "$ad/aws/get-job-run.json" ]] || refuse "archive $ad: aws/get-job-run.json (final job state) missing"
    jq_true "$ad/aws/get-job-run.json" \
      '.jobRun.jobRunId == $j and .jobRun.applicationId == $a and .jobRun.name == $r and .jobRun.state == $s' \
      --arg j "$j" --arg a "$APP_ID" --arg r "$r" --arg s "$s" ||
      refuse "archive $ad: get-job-run.json does not show job run $j / application / name $r / state $s"
    if jq_true "$ad/aws/get-job-run.json" '.jobRun.jobDriver.sparkSubmit.entryPointArguments | type == "array"'; then
      check_driver_args "$ad/aws/get-job-run.json" '.jobRun.jobDriver.sparkSubmit.entryPointArguments' "$r" "${M[spark_run_id]}" "$ad"
    fi
    [[ -f "$ad/aws/list-objects-v2-logs.json" && -f "$ad/aws/list-objects-v2-outputs.json" ]] ||
      refuse "archive $ad: logs/outputs listings missing"
  else
    [[ "${M[evidence_class]}" == "not-submitted" ]] || refuse "archive $ad: evidence_class ${M[evidence_class]} for a never-submitted run"
    ((n_logs == 0)) || refuse "archive $ad: logs for a never-submitted run"
    [[ -f "$ad/aws/list-objects-v2-outputs.json" ]] || refuse "archive $ad: outputs listing missing"
    if [[ -n "${LEDGER_LINE[$r]+x}" ]]; then
      [[ "${M[start_job_run]}" == "failed" ]] || refuse "archive $ad: ledger attempt $r without start_job_run=failed"
      [[ -f "$ad/run-evidence/aws/start-job-run.json" && -s "$ad/run-evidence/aws/start-job-run.json.stderr" ]] ||
        refuse "archive $ad: the failed start-job-run response of $r is missing"
      start_response_without_job_id "$ad/run-evidence/aws/start-job-run.json" ||
        refuse "archive $ad: start-job-run response holds a jobRunId or is not JSON, but no job run is named $r"
    else
      [[ "${M[start_job_run]}" == "not-attempted" && ! -e "$ad/run-evidence/aws/start-job-run.json" ]] ||
        refuse "archive $ad: $r is not in the ledger but the archive shows a start-job-run call"
    fi
  fi
  case "$s" in
    SUCCESS)
      [[ "${M[evidence_class]}" == "succeeded" && "${M[outputs_status]}" == "complete" ]] ||
        refuse "archive $ad: evidence_class/outputs_status inconsistent with SUCCESS"
      ((n_logs > 0 && n_out > 0)) || refuse "archive $ad: successful run without logs or outputs"
      [[ "${M[export_verification]}" == PASS* ]] || refuse "archive $ad: export_verification is not PASS"
      [[ "${M[spark_run_id]}" =~ $SPARK_RUN_ID_RE ]] || refuse "archive $ad: spark_run_id malformed"
      check_export "$ad" "$r" "${M[spark_run_id]}"
      ;;
    FAILED | CANCELLED | NOT_SUBMITTED)
      case "$s" in
        FAILED) [[ "${M[evidence_class]}" == "failed" ]] || refuse "archive $ad: evidence_class ${M[evidence_class]} for FAILED" ;;
        CANCELLED) [[ "${M[evidence_class]}" == "cancelled" ]] || refuse "archive $ad: evidence_class ${M[evidence_class]} for CANCELLED" ;;
      esac
      if ((n_out == 0)); then
        [[ "${M[outputs_status]}" == "absent" ]] || refuse "archive $ad: outputs_status must be absent"
      else
        [[ "${M[outputs_status]}" == "partial" ]] || refuse "archive $ad: outputs_status must be partial"
      fi
      ;;
  esac
  printf 'run %s job_run_id=%s state=%s archive=%s content=PASS\n' "$r" "${j:-none}" "$s" "$ad" >>"$V/archive-validation.txt"
}

for r in "${RELEVANT[@]}"; do
  [[ -n "$r" ]] || continue
  check_run "$r"
done
log "EVIDENCE RULE PASS: ${#ARCHIVE_FOR_RUN[@]} archive(s) cover every relevant run (see $V)"

if [[ "$MODE" == "check" ]]; then
  log "check-evidence mode: nothing stopped or deleted"
  exit 0
fi

# ================================================================ destructive part
[[ -t 0 ]] || die "an interactive terminal is required (typed confirmation)"
printf 'This PERMANENTLY deletes every object in s3://%s.\nType the bucket name to continue: ' "$BUCKET"
read -r answer
[[ "$answer" == "$BUCKET" ]] || die "confirmation did not match; nothing deleted"

# Second job check after the confirmation: still no active job run, and the job runs (all
# states) are exactly those validated above.
mkdir -- "$EVIDENCE_DIR/recheck"
V="$EVIDENCE_DIR/recheck"
check_no_active "$V/list-job-runs-active.json"
list_pages job-runs '.jobRuns' "$JOB_PAGE_CHECK" emr-serverless list-job-runs --application-id "$APP_ID"
jq -r '.[] | [(.id // ""), (.name // ""), (.state // "")] | @tsv' "$V/job-runs.json" | LC_ALL=C sort >"$V/job-runs.tsv"
jq -r '.[] | [(.id // ""), (.name // ""), (.state // "")] | @tsv' "$EVIDENCE_DIR/validation/job-runs.json" |
  LC_ALL=C sort >"$EVIDENCE_DIR/validation/job-runs.tsv"
cmp -s "$EVIDENCE_DIR/validation/job-runs.tsv" "$V/job-runs.tsv" ||
  refuse "the job runs changed since the evidence check; run cleanup again"

# Stop the application.
deadline=$(($(date +%s) + STOP_WAIT_SECONDS))
n=0
while :; do
  n=$((n + 1))
  f="$EVIDENCE_DIR/get-application-stop-$n.json"
  aws_json "$f" emr-serverless get-application --application-id "$APP_ID" || die "get-application failed"
  state="$(jq -r .application.state "$f")"
  case "$state" in
    STOPPED | CREATED) break ;;
    STARTING | STARTED)
      aws_json "$EVIDENCE_DIR/stop-application-$n.json" emr-serverless stop-application --application-id "$APP_ID" || true
      ;;
  esac
  (($(date +%s) < deadline)) || die "application did not reach STOPPED (state $state)"
  sleep 15
done
log "application $APP_ID is $state"

# The bucket must be unchanged since validation.
list_pages objects '.Contents' "$OBJ_PAGE_CHECK" s3api list-objects-v2 --bucket "$BUCKET" --expected-bucket-owner "$ACCOUNT_ID"
jq -r '.[] | "\(.Key)\t\(.Size)\t\(.ETag)"' "$V/objects.json" | LC_ALL=C sort >"$V/snapshot.tsv"
cmp -s "$EVIDENCE_DIR/validation/snapshot.tsv" "$V/snapshot.tsv" ||
  refuse "the bucket changed since the evidence check; run cleanup again"
cut -f1 "$EVIDENCE_DIR/validation/snapshot.tsv" >"$EVIDENCE_DIR/validated-keys.txt"

# Delete objects, abort multipart uploads, verify empty.
for round in 1 2 3 4 5; do
  aws_json "$EVIDENCE_DIR/list-objects-v2-round-$round.json" s3api list-objects-v2 \
    --bucket "$BUCKET" --expected-bucket-owner "$ACCOUNT_ID" || die "list-objects-v2 failed"
  total="$(jq '.Contents // [] | length' "$EVIDENCE_DIR/list-objects-v2-round-$round.json")"
  ((total > 0)) || break
  jq -r '.Contents // [] | .[] | .Key' "$EVIDENCE_DIR/list-objects-v2-round-$round.json" | LC_ALL=C sort \
    >"$EVIDENCE_DIR/round-$round-keys.txt"
  [[ -z "$(LC_ALL=C comm -23 "$EVIDENCE_DIR/round-$round-keys.txt" "$EVIDENCE_DIR/validated-keys.txt")" ]] ||
    die "round $round: a key not covered by the evidence check appeared; stopping (see round-$round-keys.txt)"
  log "round $round: deleting $total object(s)"
  jq -c '[.Contents // [] | .[] | {Key: .Key}] as $o
         | range(0; ($o | length); 1000) as $i
         | {Objects: $o[$i:$i + 1000], Quiet: true}' \
    "$EVIDENCE_DIR/list-objects-v2-round-$round.json" >"$EVIDENCE_DIR/delete-batches-round-$round.jsonl"
  b=0
  while IFS= read -r batch; do
    b=$((b + 1))
    bf="$EVIDENCE_DIR/delete-batch-$round-$b.json"
    printf '%s\n' "$batch" >"$bf"
    aws_json "$EVIDENCE_DIR/delete-objects-$round-$b.json" s3api delete-objects \
      --bucket "$BUCKET" --expected-bucket-owner "$ACCOUNT_ID" --delete "file://$bf" ||
      die "delete-objects failed"
    errs="$(jq '.Errors // [] | length' "$EVIDENCE_DIR/delete-objects-$round-$b.json")"
    [[ "$errs" == "0" ]] || die "delete-objects reported $errs error(s)"
  done <"$EVIDENCE_DIR/delete-batches-round-$round.jsonl"
done

aws_json "$EVIDENCE_DIR/list-multipart-uploads.json" s3api list-multipart-uploads \
  --bucket "$BUCKET" --expected-bucket-owner "$ACCOUNT_ID" || die "list-multipart-uploads failed"
m=0
while IFS=$'\t' read -r key upload_id; do
  [[ -n "$key" ]] || continue
  m=$((m + 1))
  aws_json "$EVIDENCE_DIR/abort-multipart-upload-$m.json" s3api abort-multipart-upload \
    --bucket "$BUCKET" --key "$key" --upload-id "$upload_id" --expected-bucket-owner "$ACCOUNT_ID" ||
    die "abort-multipart-upload failed for $key"
done < <(jq -r '.Uploads // [] | .[] | "\(.Key)\t\(.UploadId)"' "$EVIDENCE_DIR/list-multipart-uploads.json")
log "aborted $m incomplete multipart upload(s)"

aws_json "$EVIDENCE_DIR/list-objects-v2-final.json" s3api list-objects-v2 \
  --bucket "$BUCKET" --expected-bucket-owner "$ACCOUNT_ID" || die "final list-objects-v2 failed"
[[ "$(jq '.Contents // [] | length' "$EVIDENCE_DIR/list-objects-v2-final.json")" == "0" ]] ||
  die "bucket still has objects"
aws_json "$EVIDENCE_DIR/list-multipart-uploads-final.json" s3api list-multipart-uploads \
  --bucket "$BUCKET" --expected-bucket-owner "$ACCOUNT_ID" || die "final list-multipart-uploads failed"
[[ "$(jq '.Uploads // [] | length' "$EVIDENCE_DIR/list-multipart-uploads-final.json")" == "0" ]] ||
  die "bucket still has incomplete multipart uploads"
aws_json "$EVIDENCE_DIR/list-object-versions-final.json" s3api list-object-versions \
  --bucket "$BUCKET" --expected-bucket-owner "$ACCOUNT_ID" || die "list-object-versions failed"
[[ "$(jq '((.Versions // []) + (.DeleteMarkers // [])) | length' "$EVIDENCE_DIR/list-object-versions-final.json")" == "0" ]] ||
  die "list-object-versions is not empty (versioning should never be enabled); human investigation required"
log "bucket s3://$BUCKET is empty (objects, multipart uploads, versions)"

# Print, never run, the destroy step.
cat <<EOF

$PROG: NEXT STEP IS HUMAN-ONLY. This script does NOT run terraform destroy.
Review and run, in your own terminal (state path as configured at init, outside the repository):

  terraform -chdir=$REPO_ROOT/infra/terraform plan -destroy -input=false \\
    -var-file=$REPO_ROOT/infra/terraform/p6-emr-validation.tfvars \\
    -var "expected_account_id=\$SCHOLARCHAIN_EXPECTED_ACCOUNT_ID" \\
    -out=/ABSOLUTE/OUTSIDE/REPO/p6-emr-validation-destroy.tfplan
  terraform -chdir=$REPO_ROOT/infra/terraform apply /ABSOLUTE/OUTSIDE/REPO/p6-emr-validation-destroy.tfplan

Then verify:
  scripts/$PROG $REQUIRED_ENVIRONMENT --verify-destroyed /ABSOLUTE/OUTSIDE/REPO/<new-evidence-dir>
EOF
