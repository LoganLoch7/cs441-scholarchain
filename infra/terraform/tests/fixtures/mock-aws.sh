#!/usr/bin/env bash
# MOCK `aws` for the offline harnesses under infra/terraform/tests/ (cleanup-safeguard-test.sh,
# run-start-failure-test.sh, run-bounded-pipeline-cost-test.sh). Never contacts AWS. The harness copies this file to
# <tmp>/mockbin/aws, first on PATH.
#
# Environment (set by the harness):
#   MOCK_DIR       per-case directory: bucket/ (object contents), s3-objects.json, job-runs.json,
#                  optional control files (below)
#   MOCK_FIXTURES  the static fixtures directory (ids.env, canned responses)
# Behaviour:
#   - every invocation is appended to $MOCK_DIR/calls.log;
#   - every non-read operation (anything not get-*/list-*/head-*/describe-*) appends
#     "MUTATION <argv>" to $MOCK_DIR/mutations.log and does NOTHING to any real system. Only the
#     mock's own files are updated (bookkeeping), so the caller's follow-up reads are consistent:
#       delete-objects   keys -> deleted-keys.txt; the fake bucket reads as empty afterwards
#       put-object       --body copied into bucket/<key>, s3-objects.json updated (SHA-256 checked)
#       cancel-job-run   id -> cancelled.txt; get-job-run / list-job-runs then report CANCELLED
#       start-job-run    fails (exit 254) after the start-mode side effects below, unless the
#                        start-mode is "succeed" (then it answers like AWS)
#     other mutations print "{}";
#   - --region must be us-east-2; every s3api call except head-bucket must name the fixture
#     bucket (--bucket) and owner (--expected-bucket-owner), else it fails like AWS;
#   - list-job-runs / list-objects-v2 paginate with --max-items / --starting-token (page sizes 1
#     and 2) when --max-items is given;
#   - get-object copies bucket/<key> to the outfile argument; get-object/head-object return
#     ContentLength, ETag and (if openssl is available) a full-object ChecksumSHA256.
# Control files in $MOCK_DIR:
#   fail-ops            lines; a line that is a substring of "<service> <op> <args...>" makes that
#                       call fail (stderr AWS-style error, exit 254)
#   mock-bucket         a bucket name that replaces the fixture bucket (bucket mismatch test)
#   omit-jobruns-paged  paged (--max-items) list-job-runs responses are "{}" (no jobRuns key)
#   omit-jobruns-match  lines; a list-job-runs call whose argv contains a line answers "{}"
#   late-add            lines "<substring><TAB><n><TAB><kind><TAB><json>": on the n-th call whose
#                       argv contains <substring>, before answering it, apply <kind>:
#                         add-object     append <json> to s3-objects.json
#                         add-job        append <json> to job-runs.json
#                         set-job-state  <json> = {"id":..,"state":..}: set that job's state
#                       (each line applies once)
#   start-mode          what a (failing) start-job-run leaves behind, named by its --name:
#                         fail-none            no job run
#                         fail-one             one RUNNING job run 00fakejob0000101 (this job driver)
#                         fail-one-wrong-entry one job run whose entryPoint is another jar
#                         fail-two             two job runs with that name
#                         fail-malformed       one job run with a malformed id
#                         fail-lookup-error    no job run; later paged list-job-runs calls fail
#                         fail-late-one        one job run that appears only on the SECOND
#                                              paged list-job-runs lookup
#                         succeed              the call SUCCEEDS: one SUBMITTED job run
#                                              00fakejob0000201 (attempt 1, this job driver)
#                                              is created and {"jobRunId": ...} is answered
#   The control files below were added for run-bounded-pipeline-cost-test.sh. When they are
#   absent the mock behaves exactly as before.
#   get-application.json a per-case get-application response that replaces the static fixture
#                       (architecture / releaseLabel / state refusals)
#   fail-nth            lines "<substring><TAB><n>": the n-th call whose argv contains <substring>
#                       fails like a fail-ops line (consecutive-failure tests)
#   cancel-no-effect    cancel-job-run is recorded as a MUTATION but the job run keeps its state
# Environment MOCK_CLOCK (optional): path of the fake-clock file of fake-clock.sh. When set, every
#   call is also appended as "<fake-epoch> <argv>" to $MOCK_DIR/clock-calls.log.
# get-job-run includes "attempt" only when the job-run record has one (succeed mode only).
# The mock never reads stdin.

set -uo pipefail
: "${MOCK_DIR:?MOCK_DIR not set}" "${MOCK_FIXTURES:?MOCK_FIXTURES not set}"
# shellcheck source=ids.env
. "$MOCK_FIXTURES/ids.env"
EXPECT_BUCKET="$FX_BUCKET"
if [[ -f "$MOCK_DIR/mock-bucket" ]]; then EXPECT_BUCKET="$(head -n 1 -- "$MOCK_DIR/mock-bucket")"; fi

printf '%s\n' "$*" >>"$MOCK_DIR/calls.log"
if [[ -n "${MOCK_CLOCK:-}" && -f "$MOCK_CLOCK" ]]; then
  printf '%s %s\n' "$(head -n 1 -- "$MOCK_CLOCK")" "$*" >>"$MOCK_DIR/clock-calls.log"
fi
svc="${1:-}"
op="${2:-}"
shift 2 2>/dev/null || {
  echo "mock aws: missing service/operation" >&2
  exit 252
}
full="$svc $op $*"

aws_error() {
  printf '\nAn error occurred (%s) when calling the %s %s operation: synthetic mock failure\n' "$1" "$svc" "$op" >&2
  exit 254
}

# json_update <file> <jq filter> [jq args...]: rewrite a mock state file in place.
json_update() {
  local f="$1" filter="$2"
  shift 2
  jq "$@" "$filter" "$f" >"$f.tmp.$$" && mv -- "$f.tmp.$$" "$f"
}

if [[ -f "$MOCK_DIR/fail-ops" ]]; then
  while IFS= read -r pat; do
    [[ -n "$pat" ]] || continue
    if [[ "$full" == *"$pat"* ]]; then aws_error AccessDeniedException; fi
  done <"$MOCK_DIR/fail-ops"
fi
if [[ -f "$MOCK_DIR/fail-nth" ]]; then
  while IFS=$'\t' read -r n_pat n_n; do
    [[ -n "$n_pat" && "$full" == *"$n_pat"* ]] || continue
    n_count="$(awk -v p="$n_pat" 'index($0, p) > 0' "$MOCK_DIR/calls.log" | wc -l)"
    if [[ "$n_count" == "$n_n" ]]; then aws_error InternalServerException; fi
  done <"$MOCK_DIR/fail-nth"
fi

# Late change hook (changes the bucket or the job runs between validation and deletion).
if [[ -f "$MOCK_DIR/late-add" ]]; then
  l_line=0
  while IFS=$'\t' read -r l_pat l_n l_kind l_json; do
    l_line=$((l_line + 1))
    [[ -n "$l_pat" && ! -e "$MOCK_DIR/late-add.done.$l_line" ]] || continue
    [[ "$full" == *"$l_pat"* ]] || continue
    l_count="$(awk -v p="$l_pat" 'index($0, p) > 0' "$MOCK_DIR/calls.log" | wc -l)"
    [[ "$l_count" == "$l_n" ]] || continue
    case "$l_kind" in
      add-object) json_update "$MOCK_DIR/s3-objects.json" '. + [$o]' --argjson o "$l_json" ;;
      add-job) json_update "$MOCK_DIR/job-runs.json" '. + [$o]' --argjson o "$l_json" ;;
      set-job-state)
        json_update "$MOCK_DIR/job-runs.json" 'map(if .id == $o.id then .state = $o.state else . end)' --argjson o "$l_json"
        ;;
      *)
        echo "mock aws: unknown late-add kind $l_kind" >&2
        exit 252
        ;;
    esac
    : >"$MOCK_DIR/late-add.done.$l_line"
  done <"$MOCK_DIR/late-add"
fi

# Options: --states takes several words; every other option takes at most one word. Other
# words are positional (the get-object outfile).
declare -A OPT=()
declare -a POS=()
while (($# > 0)); do
  case "$1" in
    --*)
      k="${1#--}"
      shift
      v=""
      if [[ "$k" == "states" ]]; then
        while (($# > 0)) && [[ "$1" != --* ]]; do
          v+="${v:+ }$1"
          shift
        done
      elif (($# > 0)) && [[ "$1" != --* ]]; then
        v="$1"
        shift
      fi
      OPT[$k]="$v"
      ;;
    *)
      POS+=("$1")
      shift
      ;;
  esac
done

if [[ "${OPT[region]:-}" != "us-east-2" ]]; then
  echo "mock aws: --region us-east-2 expected" >&2
  exit 253
fi

if [[ "$svc" == "s3api" && "$op" != "head-bucket" ]]; then
  [[ "${OPT[bucket]:-}" == "$EXPECT_BUCKET" ]] || aws_error NoSuchBucket
  [[ "${OPT[expected-bucket-owner]:-}" == "$FX_ACCOUNT" ]] || aws_error AccessDenied
fi

b64sha() {
  if command -v openssl >/dev/null 2>&1 && command -v base64 >/dev/null 2>&1; then
    openssl dgst -sha256 -binary -- "$1" | base64 -w0
  fi
}

add_job() {
  # $1 id, $2 name, $3 job driver JSON
  json_update "$MOCK_DIR/job-runs.json" '. + [{id: $i, applicationId: $a, name: $n, state: "RUNNING", jobDriver: $d}]' \
    --arg i "$1" --arg n "$2" --arg a "$FX_APP" --argjson d "$3"
}

case "$op" in
  get-* | list-* | head-* | describe-*) ;;
  *)
    printf 'MUTATION %s\n' "$full" >>"$MOCK_DIR/mutations.log"
    case "$svc $op" in
      "s3api delete-objects")
        f="${OPT[delete]:-}"
        f="${f#file://}"
        if [[ -f "$f" ]]; then
          jq -r '.Objects[].Key' "$f" >>"$MOCK_DIR/deleted-keys.txt"
        fi
        : >"$MOCK_DIR/bucket-emptied"
        echo '{}'
        ;;
      "s3api put-object")
        key="${OPT[key]:-}"
        body="${OPT[body]:-}"
        [[ -n "$key" && -f "$body" ]] || aws_error InvalidRequest
        sum="$(b64sha "$body")"
        if [[ -n "$sum" && -n "${OPT[checksum-sha256]:-}" && "$sum" != "${OPT[checksum-sha256]}" ]]; then
          aws_error BadDigest
        fi
        mkdir -p -- "$(dirname -- "$MOCK_DIR/bucket/$key")"
        cp -- "$body" "$MOCK_DIR/bucket/$key"
        [[ -f "$MOCK_DIR/s3-objects.json" ]] || echo '[]' >"$MOCK_DIR/s3-objects.json"
        etag="\"$(md5sum -- "$body" | cut -d' ' -f1)\""
        json_update "$MOCK_DIR/s3-objects.json" '[.[] | select(.Key != $k)] + [{Key: $k, Size: $s, ETag: $e}]' \
          --arg k "$key" --argjson s "$(stat -c %s -- "$body")" --arg e "$etag"
        jq -n --arg e "$etag" '{ETag: $e}'
        ;;
      "emr-serverless cancel-job-run")
        [[ -f "$MOCK_DIR/cancel-no-effect" ]] || printf '%s\n' "${OPT[job-run-id]:-}" >>"$MOCK_DIR/cancelled.txt"
        jq -n --arg j "${OPT[job-run-id]:-}" '{jobRunId: $j}'
        ;;
      "emr-serverless start-job-run")
        name="${OPT[name]:-}"
        drv="${OPT[job-driver]:-}"
        drv="${drv#file://}"
        driver="$(jq -c . "$drv" 2>/dev/null || true)"
        [[ -n "$driver" ]] || driver=null
        mode="fail-none"
        [[ ! -f "$MOCK_DIR/start-mode" ]] || mode="$(head -n 1 -- "$MOCK_DIR/start-mode")"
        case "$mode" in
          fail-none) ;;
          fail-one) add_job 00fakejob0000101 "$name" "$driver" ;;
          fail-one-wrong-entry)
            add_job 00fakejob0000101 "$name" '{"sparkSubmit":{"entryPoint":"s3://some-other-bucket/artifacts/other.jar"}}'
            ;;
          fail-two)
            add_job 00fakejob0000101 "$name" "$driver"
            add_job 00fakejob0000102 "$name" "$driver"
            ;;
          fail-malformed) add_job 'BAD_ID!' "$name" "$driver" ;;
          fail-lookup-error)
            printf '%s\n' "emr-serverless list-job-runs --application-id $FX_APP --max-items" >>"$MOCK_DIR/fail-ops"
            ;;
          fail-late-one)
            jq -n -c --arg i 00fakejob0000101 --arg n "$name" --arg a "$FX_APP" --argjson d "$driver" \
              '{id: $i, applicationId: $a, name: $n, state: "RUNNING", jobDriver: $d}' >"$MOCK_DIR/pending-job.json"
            ;;
          succeed)
            [[ "${OPT[application-id]:-}" == "$FX_APP" ]] || aws_error ResourceNotFoundException
            json_update "$MOCK_DIR/job-runs.json" \
              '. + [{id: $i, applicationId: $a, name: $n, state: "SUBMITTED", attempt: 1, jobDriver: $d}]' \
              --arg i 00fakejob0000201 --arg n "$name" --arg a "$FX_APP" --argjson d "$driver"
            jq -n --arg i 00fakejob0000201 --arg a "$FX_APP" '{applicationId: $a, jobRunId: $i}'
            exit 0
            ;;
          *)
            echo "mock aws: unknown start-mode $mode" >&2
            exit 252
            ;;
        esac
        aws_error ValidationException
        ;;
      *) echo '{}' ;;
    esac
    exit 0
    ;;
esac

# page <array-json-file> <field> <page-size>: CLI-style pagination with --max-items/--starting-token.
page() {
  local start="${OPT[starting-token]:-0}"
  [[ "$start" =~ ^[0-9]+$ ]] || {
    echo "mock aws: bad --starting-token" >&2
    exit 252
  }
  if [[ -n "${OPT[max-items]+x}" ]]; then
    jq --argjson s "$start" --argjson n "$3" --arg f "$2" \
      '{($f): .[$s:($s + $n)]} + (if ($s + $n) < length then {NextToken: (($s + $n) | tostring)} else {} end)' "$1"
  else
    jq --arg f "$2" '{($f): .}' "$1"
  fi
}

cancelled_json() {
  if [[ -f "$MOCK_DIR/cancelled.txt" ]]; then jq -R . "$MOCK_DIR/cancelled.txt" | jq -s -c .; else echo '[]'; fi
}

tmp="$MOCK_DIR/.mock-tmp.$$"
case "$svc $op" in
  "sts get-caller-identity")
    cat -- "$MOCK_FIXTURES/sts-get-caller-identity.json"
    ;;
  "emr-serverless get-application")
    appf="$MOCK_FIXTURES/get-application.json"
    [[ ! -f "$MOCK_DIR/get-application.json" ]] || appf="$MOCK_DIR/get-application.json"
    jq --arg a "${OPT[application-id]:-}" 'if .application.applicationId == $a then . else error("unknown application") end' \
      "$appf" || aws_error ResourceNotFoundException
    ;;
  "emr-serverless list-job-runs")
    [[ "${OPT[application-id]:-}" == "$FX_APP" ]] || aws_error ResourceNotFoundException
    if [[ -f "$MOCK_DIR/omit-jobruns-paged" && -n "${OPT[max-items]+x}" ]]; then
      echo '{}'
      exit 0
    fi
    if [[ -f "$MOCK_DIR/omit-jobruns-match" ]]; then
      while IFS= read -r pat; do
        if [[ -n "$pat" && "$full" == *"$pat"* ]]; then
          echo '{}'
          exit 0
        fi
      done <"$MOCK_DIR/omit-jobruns-match"
    fi
    # fail-late-one: the pending job appears on the second paged lookup.
    if [[ -n "${OPT[max-items]+x}" && -f "$MOCK_DIR/pending-job.json" ]]; then
      if [[ -e "$MOCK_DIR/pending-armed" ]]; then
        json_update "$MOCK_DIR/job-runs.json" '. + [$o]' --argjson o "$(cat -- "$MOCK_DIR/pending-job.json")"
        rm -f -- "$MOCK_DIR/pending-job.json"
      else
        : >"$MOCK_DIR/pending-armed"
      fi
    fi
    jq --arg st "${OPT[states]:-}" --argjson c "$(cancelled_json)" \
      'map(if (.id as $i | $c | index($i)) then .state = "CANCELLED" else . end)
       | if $st == "" then . else ($st | split(" ")) as $s | map(select(.state as $x | $s | index($x))) end
       | map({id, applicationId, name, state})' \
      "$MOCK_DIR/job-runs.json" >"$tmp"
    page "$tmp" jobRuns 1
    rm -f -- "$tmp"
    ;;
  "emr-serverless get-job-run")
    jq --arg j "${OPT[job-run-id]:-}" --argjson c "$(cancelled_json)" \
      '[.[] | select(.id == $j)]
       | if length == 1 then {jobRun: (.[0]
           | (if ($c | index($j)) then .state = "CANCELLED" else . end)
           | {jobRunId: .id, applicationId, name, state} + (if .jobDriver then {jobDriver} else {} end)
             + (if has("attempt") then {attempt} else {} end))}
         else error("no such job run") end' \
      "$MOCK_DIR/job-runs.json" || aws_error ResourceNotFoundException
    ;;
  "s3api list-objects-v2")
    if [[ -e "$MOCK_DIR/bucket-emptied" ]]; then
      echo '[]' >"$tmp"
    else
      jq --arg p "${OPT[prefix]:-}" '[.[] | select(.Key | startswith($p))]' "$MOCK_DIR/s3-objects.json" >"$tmp"
    fi
    page "$tmp" Contents 2
    rm -f -- "$tmp"
    ;;
  "s3api get-object" | "s3api head-object")
    key="${OPT[key]:-}"
    meta="$(jq -c --arg k "$key" '[.[] | select(.Key == $k)] | if length == 1 then .[0] else empty end' \
      "$MOCK_DIR/s3-objects.json" 2>/dev/null)"
    [[ -n "$meta" && -f "$MOCK_DIR/bucket/$key" ]] || aws_error NoSuchKey
    if [[ "$op" == "get-object" ]]; then
      if ((${#POS[@]} != 1)); then
        echo "mock aws: get-object needs exactly one outfile argument" >&2
        exit 252
      fi
      cp -- "$MOCK_DIR/bucket/$key" "${POS[0]}"
    fi
    sum="$(b64sha "$MOCK_DIR/bucket/$key")"
    jq -n --argjson m "$meta" --arg sum "$sum" \
      '{ContentLength: $m.Size, ETag: $m.ETag}
       + (if $sum != "" then {ChecksumSHA256: $sum, ChecksumType: "FULL_OBJECT"} else {} end)'
    ;;
  "s3api list-multipart-uploads" | "s3api list-object-versions")
    echo '{}'
    ;;
  *)
    echo "mock aws: unsupported read operation: $svc $op" >&2
    exit 252
    ;;
esac
