#!/usr/bin/env bash
# infra/terraform/tests/cleanup-safeguard-test.sh - OFFLINE feature tests for the evidence rule of
# scripts/cleanup.sh (review M2, HA64; review r2 T1, m-a, m-g, m-h).
#
# Usage: bash infra/terraform/tests/cleanup-safeguard-test.sh <path-to-repository-root>
#
# Author: infra-engineer. NOT executed by its author: it runs scripts/cleanup.sh and
# scripts/archive-evidence.sh (both HUMAN-ONLY, O4) against a MOCK `aws`; the orchestrator runs it
# inside a network-less namespace.
#
# Isolation:
#   - everything happens in a new mktemp -d directory under ${TMPDIR:-/tmp};
#   - HOME is a fake home per case (the run ledger lives there);
#   - PATH = <tmp>/mockbin (the mock `aws`) : <tmp>/tools (symlinks to the needed tools) :
#     the original PATH entries that do NOT contain an `aws`; `command -v aws` and `type -a -P aws`
#     must name only the mock, else the harness aborts before any case;
#   - AWS_CONFIG_FILE=/nonexistent AWS_SHARED_CREDENTIALS_FILE=/nonexistent
#     AWS_EC2_METADATA_DISABLED=true; AWS_PROFILE and the AWS_* credential variables unset.
# Fixtures: synthetic only (tests/fixtures/ids.env, fictional ids; no real account).
# The mock records every call and records every mutating call as MUTATION without acting.
#
# Archives: most cases use archives HAND-BUILT by build_archive (mirrors the archive-evidence.sh
# format 2 layout, so single files can be tampered with). Case 1r builds one archive per state
# (SUCCESS, FAILED, CANCELLED, NOT_SUBMITTED) by RUNNING scripts/archive-evidence.sh against the
# mock, which bounds the drift between the hand-built layout and the real script (review m-a).
#
# Every refusal asserts: nonzero exit, 0 mutations, "REFUSED (nothing deleted)", a case-specific
# message and - unless the case refuses after the confirmation - no confirmation prompt.
# Every pass asserts: --check-evidence exit 0 with 0 mutations, then the full run exit 0 with
# delete-objects calls (only) covering exactly every key of the fake bucket.
#
# Cases:
#   1    complete evidence, hand-built (SUCCESS + FAILED + NOT_SUBMITTED)          -> pass
#   1r   complete evidence built by archive-evidence.sh (+ CANCELLED run 8)        -> pass
#   2    FAILED run without an archive                                             -> refuse
#   3    SHA256SUMS entry does not match a file (digest re-pinned)                 -> refuse
#   4    archive file truncated (corrupt)                                          -> refuse
#   4b   SHA256SUMS itself truncated (operator digest mismatch)                    -> refuse
#   5a/b/c archive for the wrong RUN_ID / job run id / bucket                      -> refuse
#   6    FAILED job run absent from the ledger, no archive                         -> refuse
#   6b   the same run archived (job-run form)                                      -> pass
#   7    duplicate archives for one run                                            -> refuse
#   8a/b/c list-job-runs error / list-objects-v2 error page 1 / later page         -> refuse
#   9    extra file not listed in SHA256SUMS                                       -> refuse
#   10a-e empty / non-JSON JSON evidence (start-job-run with id, not JSON; empty
#         get-job-run.json, run-record.json, export-manifest.json)                 -> refuse
#   11a  object added to the bucket after archiving (coverage)                     -> refuse
#   11b1 archived key's ETag changed in the bucket                                 -> refuse
#   11b2 archived key's size changed in the bucket                                 -> refuse
#   11c  bucket changes after the confirmation prompt (pre-delete re-list)         -> refuse
#   11j1 a job run appears after the prompt (job-run re-check)                     -> refuse
#   11j2 a job run changes state after the prompt                                  -> refuse
#   11j3 an ACTIVE job run appears after the prompt (second active check)          -> refuse
#   11d1 key outside the layout                                                    -> refuse
#   11d2 job run whose name is not a RUN_ID                                        -> refuse
#   11d3 RUNNING job run (active)                                                  -> refuse
#   11d4 job run in an unknown, non-terminal state                                 -> refuse
#   11d5 log key of another application                                            -> refuse
#   11e1 ledger-only attempt: no archive -> refuse; 11e1p with archive             -> pass
#   11e2 job-run-only run:    no archive -> refuse; 11e2p with archive             -> pass
#   11e3 bucket-prefix-only:  no archive -> refuse; 11e3p with archive             -> pass
#   11f  unledgered, never attempted, inputs uploaded, archived                    -> pass
#   11fn the same, archive claiming start_job_run=failed                           -> refuse
#   11g1 CANCELLED, outputs absent                                                 -> pass
#   11g2 CANCELLED, outputs partial                                                -> pass
#   11g3 CANCELLED, outputs partial but archive says outputs_status=complete       -> refuse
#   11h  ledger-record.tsv differs from the ledger line                            -> refuse
#   11i1 unlisted *.parquet under the run root (check_export)                      -> refuse
#   11i2 data file SHA-256 differs from the job's _checksums (check_export)        -> refuse
#   12   bucket mismatch: the mock rejects the derived bucket (m-g)                -> refuse
#   13   list-job-runs page without a jobRuns array (m-h)                          -> refuse
# Output: one PASS/FAIL line per case and a summary; exit 1 if any case fails.

set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "usage: bash infra/terraform/tests/cleanup-safeguard-test.sh <path-to-repository-root>" >&2
  exit 2
fi
ROOT="$(realpath -e -- "$1")"
CLEANUP="$ROOT/scripts/cleanup.sh"
ARCHIVER="$ROOT/scripts/archive-evidence.sh"
for s in "$CLEANUP" "$ARCHIVER"; do
  [[ -f "$s" ]] || {
    echo "not found: $s" >&2
    exit 2
  }
done
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
FIX="$HERE/fixtures"
for f in ids.env mock-aws.sh pty-run.py sts-get-caller-identity.json get-application.json \
  job-runs-base.json job-run-unledgered.json start-job-run-failure.stderr; do
  [[ -f "$FIX/$f" ]] || {
    echo "missing fixture: $FIX/$f" >&2
    exit 2
  }
done
# shellcheck source=fixtures/ids.env
. "$FIX/ids.env"

T="$(mktemp -d "${TMPDIR:-/tmp}/cleanup-safeguard-test.XXXXXXXX")"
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
for t in bash jq sha256sum md5sum realpath date sleep find sort comm cmp stat awk cut uniq wc grep \
  sed cat mkdir rm rmdir cp mv dirname basename head tail tr env mktemp chmod ln touch python3 xargs; do
  p="$(type -P "$t" || true)"
  [[ -n "$p" ]] || {
    echo "required tool not found: $t" >&2
    exit 2
  }
  ln -s -- "$p" "$T/tools/$t"
done
# Needed by archive-evidence.sh (case 1r) and the mock's checksums; case 1r fails without them.
for t in openssl base64; do
  p="$(type -P "$t" || true)"
  [[ -z "$p" ]] || ln -s -- "$p" "$T/tools/$t"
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
export MOCK_FIXTURES="$FIX"
export HOME="$T/home-unused"
mkdir -p -- "$HOME"
LOGS="logs/applications/$FX_APP/jobs"

# ---------------------------------------------------------------- synthetic bucket
# put <case-dir> <key> <content>
put() {
  mkdir -p -- "$(dirname -- "$1/bucket/$2")"
  printf '%s\n' "$3" >"$1/bucket/$2"
}

# index_bucket <case-dir>: all-keys.txt and s3-objects.json (Key, Size, ETag=quoted MD5) from bucket/.
index_bucket() {
  local cd="$1" k
  (cd "$cd/bucket" && find . -type f -printf '%P\n' | LC_ALL=C sort) >"$cd/all-keys.txt"
  : >"$cd/s3-objects.jsonl"
  while IFS= read -r k; do
    jq -n -c --arg k "$k" --argjson s "$(stat -c %s -- "$cd/bucket/$k")" \
      --arg e "\"$(md5sum -- "$cd/bucket/$k" | cut -d' ' -f1)\"" '{Key: $k, Size: $s, ETag: $e}' >>"$cd/s3-objects.jsonl"
  done <"$cd/all-keys.txt"
  jq -s . "$cd/s3-objects.jsonl" >"$cd/s3-objects.json"
}

# add_obj <case-dir> <key> <content>: a new object in the fake bucket (re-indexed).
add_obj() {
  put "$1" "$2" "$3"
  index_bucket "$1"
}

has_opt() {
  local want="$1" o
  shift
  for o in "$@"; do [[ "$o" != "$want" ]] || return 0; done
  return 1
}

build_bucket() {
  # $1 case dir, $2.. options (see new_case)
  local cd="$1" pq ck ckf
  shift
  put "$cd" "artifacts/$FX_JAR_SHA/scholarchain-spark-emr-test.jar" "synthetic jar"
  # Run 1 (SUCCESS): whole-prefix layout (run-level files + run_id= root + checkpoint remnants).
  put "$cd" "inputs/$FX_R1/dblp-p4-run/_manifest/run-manifest.json" '{"run":"input-1"}'
  put "$cd" "inputs/$FX_R1/dblp-p4-run/_SUCCESS" ""
  put "$cd" "inputs/$FX_R1/dblp-p4-run/records/part-00000.parquet" "PAR1 input records 1 PAR1"
  put "$cd" "inputs/$FX_R1/params/path-pairs.txt" "a b"
  put "$cd" "outputs/$FX_R1/_manifest/run-manifest.json" '{"runId":"'"$FX_S1"'"}'
  put "$cd" "outputs/$FX_R1/_manifest/input-files.sha256" "0000  input"
  put "$cd" "outputs/$FX_R1/run-summary.json" '{"status":"ok"}'
  put "$cd" "outputs/$FX_R1/_metrics/run-metrics.json" '{"rows":1}'
  pq="outputs/$FX_R1/run_id=$FX_S1/authors/part-00000.parquet"
  put "$cd" "$pq" "PAR1 authors table PAR1"
  ck="outputs/$FX_R1/run_id=$FX_S1/_checksums/authors.jsonl"
  put "$cd" "$ck" "$(jq -n -c --arg p "authors/part-00000.parquet" --argjson s "$(stat -c %s -- "$cd/bucket/$pq")" \
    --arg h "$(sha256sum -- "$cd/bucket/$pq" | cut -d' ' -f1)" '{path: $p, sizeBytes: $s, sha256: $h}')"
  ckf="$cd/bucket/$ck"
  put "$cd" "outputs/$FX_R1/export-manifest.json" "$(jq -n -c --arg p "_checksums/authors.jsonl" \
    --argjson s "$(stat -c %s -- "$ckf")" --arg h "$(sha256sum -- "$ckf" | cut -d' ' -f1)" \
    '{checksumFiles: [{path: $p, sizeBytes: $s, sha256: $h}], checksumEntryCount: 1}')"
  put "$cd" "checkpoints/$FX_R1/spark-analysis-$FX_S1/frontier/part-00000" "checkpoint remnant 1"
  put "$cd" "$LOGS/$FX_J1/SPARK_DRIVER/stdout.gz" "driver stdout 1"
  put "$cd" "$LOGS/$FX_J1/SPARK_DRIVER/stderr.gz" "driver stderr 1"
  # Run 2 (FAILED): partial outputs, checkpoint remnant, logs.
  put "$cd" "inputs/$FX_R2/dblp-p4-run/_manifest/run-manifest.json" '{"run":"input-2"}'
  put "$cd" "inputs/$FX_R2/dblp-p4-run/records/part-00000.parquet" "PAR1 input records 2 PAR1"
  put "$cd" "outputs/$FX_R2/_manifest/run-manifest.json" '{"runId":"'"$FX_S2"'"}'
  put "$cd" "checkpoints/$FX_R2/spark-analysis-$FX_S2/frontier/part-00000" "checkpoint remnant 2"
  put "$cd" "$LOGS/$FX_J2/SPARK_DRIVER/stderr.gz" "driver stderr 2"
  # Run 3 (NOT_SUBMITTED): inputs only.
  put "$cd" "inputs/$FX_R3/dblp-p4-run/_manifest/run-manifest.json" '{"run":"input-3"}'
  put "$cd" "inputs/$FX_R3/dblp-p4-run/_SUCCESS" ""
  if has_opt with-r4 "$@"; then
    put "$cd" "inputs/$FX_R4/dblp-p4-run/_manifest/run-manifest.json" '{"run":"input-4"}'
    put "$cd" "$LOGS/$FX_J4/SPARK_DRIVER/stderr.gz" "driver stderr 4"
  fi
  if has_opt bucket-r6 "$@"; then
    put "$cd" "checkpoints/$FX_R6/spark-analysis-$FX_S6/frontier/part-00000" "checkpoint remnant 6"
  fi
  if has_opt inputs-r6 "$@"; then
    put "$cd" "inputs/$FX_R6/dblp-p4-run/_manifest/run-manifest.json" '{"run":"input-6"}'
  fi
  if has_opt cancelled-r8 "$@" || has_opt cancelled-r8-partial "$@"; then
    put "$cd" "inputs/$FX_R8/dblp-p4-run/_manifest/run-manifest.json" '{"run":"input-8"}'
    put "$cd" "$LOGS/$FX_J8/SPARK_DRIVER/stderr.gz" "driver stderr 8"
  fi
  if has_opt cancelled-r8-partial "$@"; then
    put "$cd" "outputs/$FX_R8/_manifest/run-manifest.json" '{"runId":"'"$FX_S8"'"}'
  fi
  if has_opt extra-parquet "$@"; then
    put "$cd" "outputs/$FX_R1/run_id=$FX_S1/authors/part-00001.parquet" "PAR1 unlisted PAR1"
  fi
  if has_opt bad-parquet "$@"; then
    # Same length, different bytes: the job's _checksums entry is now stale.
    put "$cd" "$pq" "PAR1 AUTHORS table PAR1"
  fi
  if has_opt outside-key "$@"; then
    put "$cd" "misc/notes.txt" "not part of the layout"
  fi
  if has_opt foreign-log "$@"; then
    put "$cd" "logs/applications/$FX_APP2/jobs/$FX_J1/SPARK_DRIVER/stderr.gz" "other application"
  fi
  index_bucket "$cd"
}

ledger_line() {
  # $1 run id, $2 spark run id
  printf '%s\t%s\t%s\t%s\t%s' "$1" "$2" "$FX_JAR_SHA" "2026-11-01T00:00:00Z" "/fictional/evidence/$1"
}

job_json() {
  # $1 id, $2 name, $3 state
  jq -n -c --arg i "$1" --arg n "$2" --arg s "$3" --arg a "$FX_APP" '{id: $i, applicationId: $a, name: $n, state: $s}'
}

# new_case <name> [options]: case dir with bucket, ledger and job runs; prints the case dir.
# Options: with-r4 ledger-r5 bucket-r6 inputs-r6 job-r7 cancelled-r8 cancelled-r8-partial
#          extra-parquet bad-parquet outside-key foreign-log job-adhoc job-running job-unknown-state
new_case() {
  local name="$1" cd sd
  shift
  cd="$T/case-$name"
  mkdir -p -- "$cd/archives" "$cd/runs"
  build_bucket "$cd" "$@"
  : >"$cd/jobs-extra.jsonl"
  if has_opt with-r4 "$@"; then job_json "$FX_J4" "$FX_R4" FAILED >>"$cd/jobs-extra.jsonl"; fi
  if has_opt job-r7 "$@"; then job_json "$FX_J7" "$FX_R7" FAILED >>"$cd/jobs-extra.jsonl"; fi
  if has_opt cancelled-r8 "$@" || has_opt cancelled-r8-partial "$@"; then
    job_json "$FX_J8" "$FX_R8" CANCELLED >>"$cd/jobs-extra.jsonl"
  fi
  if has_opt job-adhoc "$@"; then job_json "$FX_J5" "adhoc-test" FAILED >>"$cd/jobs-extra.jsonl"; fi
  if has_opt job-running "$@"; then job_json 00fakejob0000006 "$FX_R4" RUNNING >>"$cd/jobs-extra.jsonl"; fi
  if has_opt job-unknown-state "$@"; then job_json 00fakejob0000006 "$FX_R4" UNKNOWN >>"$cd/jobs-extra.jsonl"; fi
  jq -s '.' "$cd/jobs-extra.jsonl" >"$cd/jobs-extra.json"
  jq -s 'add' "$FIX/job-runs-base.json" "$cd/jobs-extra.json" >"$cd/job-runs.json"
  sd="$cd/home/.local/state/scholarchain/p6-emr-validation"
  mkdir -p -- "$sd"
  {
    printf '# ScholarChain Phase 6 EMR Serverless run ledger (max 3 authorised runs)\n'
    printf '# run_id\tspark_run_id\tjar_sha256\tauthorised_utc\tevidence_dir\n'
    ledger_line "$FX_R1" "$FX_S1"
    printf '\n'
    ledger_line "$FX_R2" "$FX_S2"
    printf '\n'
    ledger_line "$FX_R3" "$FX_S3"
    printf '\n'
    if has_opt ledger-r5 "$@"; then
      ledger_line "$FX_R5" "$FX_S5"
      printf '\n'
    fi
    if has_opt cancelled-r8 "$@" || has_opt cancelled-r8-partial "$@"; then
      ledger_line "$FX_R8" "$FX_S8"
      printf '\n'
    fi
  } >"$sd/run-ledger.tsv"
  printf '%s\n' "$cd"
}

driver_args() {
  # $1 run, $2 spark run id: the substituted job arguments as a JSON array
  jq -n -c --arg sp "$2" --arg o "s3://$FX_BUCKET/outputs/$1" --arg c "s3://$FX_BUCKET/checkpoints/$1" \
    --arg h "$FX_JAR_SHA" '["--run-id", $sp, "--out", $o, "--checkpoint-dir", $c,
       "--deployment", "emr-serverless", "--application-artifact-sha256", $h]'
}

# write_run_evidence <dir> <run> <job|""> <state> <spark> <in-ledger yes|no>: a local evidence
# directory as run-bounded-pipeline.sh leaves it (run-record.json, job-driver.json, aws/).
write_run_evidence() {
  local d="$1" r="$2" j="$3" s="$4" sp="$5" inled="$6" st
  mkdir -p -- "$d/aws"
  if [[ -n "$j" ]]; then
    st="$s"
  elif [[ "$inled" == "yes" ]]; then
    st=START_FAILED
  else
    st=PREPARED
  fi
  jq -n --arg r "$r" --arg sp "$sp" --arg j "$j" --arg a "$FX_APP" --arg b "$FX_BUCKET" \
    --arg acct "$FX_ACCOUNT" --arg st "$st" \
    '{environment: "p6-emr-validation", region: "us-east-2", run_id: $r, spark_run_id: $sp,
      job_run_id: $j, application_id: $a, bucket: $b, account: $acct, final_state: $st}' >"$d/run-record.json"
  jq -n --argjson args "$(driver_args "$r" "$sp")" '{sparkSubmit: {entryPointArguments: $args}}' >"$d/job-driver.json"
  if [[ -z "$j" && "$inled" == "yes" ]]; then
    : >"$d/aws/start-job-run.json"
    cp -- "$FIX/start-job-run-failure.stderr" "$d/aws/start-job-run.json.stderr"
  fi
}

# ---------------------------------------------------------------- hand-built archives (format 2)
# build_archive <case-dir> <archive-name> <run> <job-run-id|""> <state> <spark-run-id>
#               <in-ledger yes|no> <run-evidence yes|no> [manifest overrides key=value...]
# Mirrors the layout scripts/archive-evidence.sh writes. Prints the archive directory.
build_archive() {
  local cd="$1" name="$2" r="$3" j="$4" s="$5" sp="$6" inled="$7" rev="$8"
  shift 8
  local a="$cd/archives/$name" lp="$LOGS/$j/" k nlogs nout nobj ostat ev cls sjr src kv
  mkdir -p -- "$a/aws" "$a/s3"
  jq -r --arg r "$r" --arg j "$j" --arg lp "$lp" '.[]
      | select(($j != "" and (.Key | startswith($lp)))
          or (.Key | startswith("outputs/" + $r + "/"))
          or ((.Key | startswith("inputs/" + $r + "/"))
              and ((.Key | ascii_downcase | contains("manifest")) or (.Key | startswith("inputs/" + $r + "/params/")))))
      | "\(.Key)\t\(.Size)\t\(.ETag)"' "$cd/s3-objects.json" | LC_ALL=C sort >"$a/inventory.tsv"
  : >"$a/folder-markers.tsv"
  while IFS=$'\t' read -r k _ _; do
    mkdir -p -- "$(dirname -- "$a/s3/$k")"
    cp -- "$cd/bucket/$k" "$a/s3/$k"
  done <"$a/inventory.tsv"
  cp -- "$FIX/sts-get-caller-identity.json" "$a/aws/sts-get-caller-identity.json"
  jq --arg p "outputs/$r/" '{Contents: [.[] | select(.Key | startswith($p))]}' "$cd/s3-objects.json" \
    >"$a/aws/list-objects-v2-outputs.json"
  jq --arg p "inputs/$r/" '{Contents: [.[] | select(.Key | startswith($p))]}' "$cd/s3-objects.json" \
    >"$a/aws/list-objects-v2-inputs-manifests-params.json"
  jq --arg p "checkpoints/$r/" '{Contents: [.[] | select(.Key | startswith($p))]}' "$cd/s3-objects.json" \
    >"$a/aws/list-objects-v2-checkpoints.json"
  if [[ -n "$j" ]]; then
    jq --arg p "$lp" '{Contents: [.[] | select(.Key | startswith($p))]}' "$cd/s3-objects.json" \
      >"$a/aws/list-objects-v2-logs.json"
    jq -n --arg j "$j" --arg a "$FX_APP" --arg r "$r" --arg s "$s" --argjson args "$(driver_args "$r" "$sp")" \
      '{jobRun: {jobRunId: $j, applicationId: $a, name: $r, state: $s,
                 jobDriver: {sparkSubmit: {entryPointArguments: $args}}}}' >"$a/aws/get-job-run.json"
  fi
  if [[ "$rev" == "yes" ]]; then
    write_run_evidence "$a/run-evidence" "$r" "$j" "$s" "$sp" "$inled"
  fi
  if [[ "$inled" == "yes" ]]; then
    ledger_line "$r" "$sp" >"$a/ledger-record.tsv"
    printf '\n' >>"$a/ledger-record.tsv"
  fi
  nobj="$(wc -l <"$a/inventory.tsv")"
  nlogs="$(grep -c '^logs/' "$a/inventory.tsv" || true)"
  nout="$(grep -c '^outputs/' "$a/inventory.tsv" || true)"
  case "$s" in
    SUCCESS)
      cls=succeeded
      ostat=complete
      ev="PASS (1 checksum side file(s), 1 data file(s))"
      ;;
    *)
      case "$s" in FAILED) cls=failed ;; CANCELLED) cls=cancelled ;; *) cls=not-submitted ;; esac
      if ((nout > 0)); then ostat=partial; else ostat=absent; fi
      ev="NOT_APPLICABLE (final state $s)"
      ;;
  esac
  if [[ -n "$j" ]]; then
    sjr=submitted
    if [[ "$rev" == "yes" ]]; then src=run-record; else src=argument; fi
  else
    src=none
    if [[ "$inled" == "yes" ]]; then sjr=failed; else sjr=not-attempted; fi
  fi
  {
    printf 'archive_format=2\nenvironment=p6-emr-validation\narchived_utc=2026-11-02T00:00:00Z\n'
    printf 'bucket=%s\naccount=%s\napplication_id=%s\n' "$FX_BUCKET" "$FX_ACCOUNT" "$FX_APP"
    printf 'run_id=%s\nspark_run_id=%s\njob_run_id=%s\njob_run_id_source=%s\n' "$r" "$sp" "$j" "$src"
    printf 'final_state=%s\nrecord_state=%s\nevidence_class=%s\n' "$s" "$s" "$cls"
    printf 'ledger_record=%s\n' "$([[ "$inled" == "yes" ]] && echo present || echo absent)"
    printf 'start_job_run=%s\nrun_evidence=%s\n' "$sjr" "$([[ "$rev" == "yes" ]] && echo present || echo absent)"
    printf 'object_count=%s\nlog_object_count=%s\noutput_object_count=%s\noutputs_status=%s\n' \
      "$nobj" "$nlogs" "$nout" "$ostat"
    printf 'md5_checked=%s\ns3_sha256_checked=0\nexport_verification=%s\n' "$nobj" "$ev"
  } >"$a/archive-manifest.txt"
  for kv in "$@"; do
    awk -v k="${kv%%=*}" -v v="${kv#*=}" 'BEGIN { FS = "=" } $1 == k { print k "=" v; next } { print }' \
      "$a/archive-manifest.txt" >"$a/.m" && mv -- "$a/.m" "$a/archive-manifest.txt"
  done
  write_sums "$a"
  printf '%s\n' "$a"
}

write_sums() {
  (cd "$1" && find . -type f ! -path ./SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 sha256sum -- >SHA256SUMS)
}
pin() { sha256sum <"$1/SHA256SUMS" | cut -d' ' -f1; }
arg() { printf '%s:%s' "$1" "$(pin "$1")"; }
# hand <same args as build_archive>: builds the archive and prints its cleanup argument.
hand() {
  local a
  a="$(build_archive "$@")"
  arg "$a"
}

# Standard archives for runs 1-3 of a case: fills the global ARGS (one argument per run).
declare -a ARGS=()
std_args() {
  local cd="$1"
  ARGS=()
  ARGS+=("$(hand "$cd" a1 "$FX_R1" "$FX_J1" SUCCESS "$FX_S1" yes yes)")
  ARGS+=("$(hand "$cd" a2 "$FX_R2" "$FX_J2" FAILED "$FX_S2" yes yes)")
  ARGS+=("$(hand "$cd" a3 "$FX_R3" "" NOT_SUBMITTED "$FX_S3" yes yes)")
}

# real_archive <case-dir> <name> <run> <job|""> <state> <spark> <in-ledger yes|no>: writes a run
# evidence directory and RUNS scripts/archive-evidence.sh on it against the mock. Prints the
# cleanup argument the script printed; returns 1 (printing nothing) if the script failed.
real_archive() {
  local cd="$1" name="$2" ev line rc
  ev="$cd/runs/$name"
  write_run_evidence "$ev" "$3" "$4" "$5" "$6" "$7"
  set +e
  HOME="$cd/home" MOCK_DIR="$cd" SCHOLARCHAIN_P6_BUCKET="$FX_BUCKET" \
    bash "$ARCHIVER" p6-emr-validation "$ev" "$cd/archives/$name" </dev/null >"$cd/archive-$name.log" 2>&1
  rc=$?
  set -e
  ((rc == 0)) || return 1
  line="$(grep 'pass to scripts/cleanup.sh as: ' "$cd/archive-$name.log" | tail -n 1)"
  [[ -n "$line" ]] || return 1
  printf '%s\n' "${line##*as: }"
}

# tamper <archive-dir> <relative-file> <content> (empty = 0-byte file): re-writes SHA256SUMS
# and prints the re-pinned cleanup argument.
tamper() {
  if [[ -n "$3" ]]; then printf '%s\n' "$3" >"$1/$2"; else : >"$1/$2"; fi
  write_sums "$1"
  arg "$1"
}

# ---------------------------------------------------------------- case runner
PASSES=0
FAILS=0
report() {
  if [[ "$1" == PASS ]]; then PASSES=$((PASSES + 1)); else FAILS=$((FAILS + 1)); fi
  printf '%s case %s: %s\n' "$1" "$2" "$3"
}

# run_cleanup <case-dir> <mode: full|check> <archive args...>: sets RC, output in <case-dir>/out-<mode>.log
run_cleanup() {
  local cd="$1" mode="$2" ev
  shift 2
  ev="$cd/evidence-$mode"
  set +e
  if [[ "$mode" == "check" ]]; then
    HOME="$cd/home" MOCK_DIR="$cd" bash "$CLEANUP" p6-emr-validation --check-evidence "$ev" "$@" \
      </dev/null >"$cd/out-$mode.log" 2>&1
  else
    HOME="$cd/home" MOCK_DIR="$cd" python3 -I "$FIX/pty-run.py" "$FX_BUCKET" bash "$CLEANUP" \
      p6-emr-validation "$ev" "$@" </dev/null >"$cd/out-$mode.log" 2>&1
  fi
  RC=$?
  set -e
}

mutation_count() { if [[ -f "$1/mutations.log" ]]; then wc -l <"$1/mutations.log"; else echo 0; fi; }

# expect_refuse <id> <case-dir> <message> <archive args...>  (refusal BEFORE the prompt)
# expect_refuse_late <id> <case-dir> <message> <archive args...>  (refusal AFTER the prompt)
refuse_common() {
  local prompt="$1" id="$2" cd="$3" want="$4" m shown=no
  shift 4
  run_cleanup "$cd" full "$@"
  m="$(mutation_count "$cd")"
  if grep -q 'Type the bucket name' "$cd/out-full.log"; then shown=yes; fi
  if [[ "$RC" != "0" && "$m" == "0" && "$shown" == "$prompt" ]] &&
    grep -q 'REFUSED (nothing deleted)' "$cd/out-full.log" && grep -qF -- "$want" "$cd/out-full.log"; then
    report PASS "$id" "refused (exit $RC, 0 mutations, prompt shown: $shown): $want"
  else
    report FAIL "$id" "exit $RC, $m mutation(s), prompt shown: $shown (expected $prompt); expected refusal '$want' (see $cd/out-full.log)"
  fi
}
expect_refuse() { refuse_common no "$@"; }
expect_refuse_late() { refuse_common yes "$@"; }

expect_pass() {
  local id="$1" cd="$2" m bad
  shift 2
  run_cleanup "$cd" check "$@"
  m="$(mutation_count "$cd")"
  if [[ "$RC" != "0" || "$m" != "0" ]]; then
    report FAIL "$id" "--check-evidence exit $RC, $m mutation(s) (see $cd/out-check.log)"
    return
  fi
  run_cleanup "$cd" full "$@"
  m="$(mutation_count "$cd")"
  bad="$(grep -vc ' s3api delete-objects ' "$cd/mutations.log" 2>/dev/null || true)"
  if [[ "$RC" == "0" && "$m" -gt 0 && "${bad:-0}" == "0" && -f "$cd/deleted-keys.txt" ]] &&
    cmp -s <(LC_ALL=C sort "$cd/deleted-keys.txt") "$cd/all-keys.txt" &&
    grep -q 'is empty (objects, multipart uploads, versions)' "$cd/out-full.log"; then
    report PASS "$id" "check-evidence OK with 0 mutations; full run exit 0, $m delete-objects call(s) covering all $(wc -l <"$cd/all-keys.txt") keys"
  else
    report FAIL "$id" "full run exit $RC, $m mutation(s), ${bad:-?} unexpected (see $cd/out-full.log, $cd/mutations.log)"
  fi
}

# ================================================================ cases
# 1 complete evidence (hand-built)
c="$(new_case 1)"
std_args "$c"
expect_pass 1 "$c" "${ARGS[@]}"

# 1r complete evidence built by archive-evidence.sh against the mock (m-a), incl. CANCELLED.
c="$(new_case 1r cancelled-r8)"
r1="$(real_archive "$c" a1 "$FX_R1" "$FX_J1" SUCCESS "$FX_S1" yes)" || r1=""
r2="$(real_archive "$c" a2 "$FX_R2" "$FX_J2" FAILED "$FX_S2" yes)" || r2=""
r3="$(real_archive "$c" a3 "$FX_R3" "" NOT_SUBMITTED "$FX_S3" yes)" || r3=""
r8="$(real_archive "$c" a8 "$FX_R8" "$FX_J8" CANCELLED "$FX_S8" yes)" || r8=""
if [[ -z "$r1" || -z "$r2" || -z "$r3" || -z "$r8" ]]; then
  report FAIL 1r "archive-evidence.sh failed for at least one run (see $c/archive-*.log)"
elif [[ "$(mutation_count "$c")" != "0" ]]; then
  report FAIL 1r "archive-evidence.sh made a mutating AWS call (see $c/mutations.log)"
else
  expect_pass 1r "$c" "$r1" "$r2" "$r3" "$r8"
fi

# 2 one run without an archive (drop run 2's archive)
c="$(new_case 2)"
std_args "$c"
expect_refuse 2 "$c" "run $FX_R2 (job run $FX_J2, FAILED) has no archive" "${ARGS[0]}" "${ARGS[2]}"

# 3 SHA256SUMS mismatches a file (entry altered, digest re-pinned so only the check fails)
c="$(new_case 3)"
std_args "$c"
a="$c/archives/a1"
awk -v f="./s3/outputs/$FX_R1/run-summary.json" \
  '{ if (substr($0, 67) == f) print "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff  " f; else print }' \
  "$a/SHA256SUMS" >"$a/.s" && mv -- "$a/.s" "$a/SHA256SUMS"
expect_refuse 3 "$c" "does not verify" "$(arg "$a")" "${ARGS[1]}" "${ARGS[2]}"

# 4 truncated archive file (SHA256SUMS and digest unchanged)
c="$(new_case 4)"
std_args "$c"
f="$c/archives/a1/s3/outputs/$FX_R1/run_id=$FX_S1/authors/part-00000.parquet"
head -c 4 -- "$f" >"$f.t" && mv -- "$f.t" "$f"
expect_refuse 4 "$c" "does not verify" "${ARGS[@]}"

# 4b SHA256SUMS itself truncated (operator digest no longer matches)
c="$(new_case 4b)"
std_args "$c"
s="$c/archives/a2/SHA256SUMS"
head -n 2 -- "$s" >"$s.t" && mv -- "$s.t" "$s"
expect_refuse 4b "$c" "does not match the operator-supplied digest" "${ARGS[@]}"

# 5a archive for the wrong RUN_ID (run 2's content claiming an irrelevant RUN_ID)
c="$(new_case 5a)"
std_args "$c"
w="$(hand "$c" wrong-run "$FX_R2" "$FX_J2" FAILED "$FX_S2" yes yes "run_id=$FX_R9")"
expect_refuse 5a "$c" "not a relevant run" "${ARGS[0]}" "$w" "${ARGS[2]}"

# 5b archive naming the wrong EMR job run id
c="$(new_case 5b)"
std_args "$c"
w="$(hand "$c" wrong-job "$FX_R2" "$FX_J2" FAILED "$FX_S2" yes yes "job_run_id=$FX_J9")"
expect_refuse 5b "$c" "names job run '$FX_J9'" "${ARGS[0]}" "$w" "${ARGS[2]}"

# 5c archive naming the wrong bucket
c="$(new_case 5c)"
std_args "$c"
w="$(hand "$c" wrong-bucket "$FX_R2" "$FX_J2" FAILED "$FX_S2" yes yes \
  "bucket=scholarchain-p6-emr-validation-999999999999-us-east-2")"
expect_refuse 5c "$c" "different bucket" "${ARGS[0]}" "$w" "${ARGS[2]}"

# 6 FAILED job run present in list-job-runs, absent from the ledger, not archived
c="$(new_case 6 with-r4)"
std_args "$c"
expect_refuse 6 "$c" "run $FX_R4 (job run $FX_J4, FAILED) has no archive" "${ARGS[@]}"

# 6b the same run, archived with the job-run form (no ledger line, no local evidence)
c="$(new_case 6b with-r4)"
std_args "$c"
expect_pass 6b "$c" "${ARGS[@]}" "$(hand "$c" a4 "$FX_R4" "$FX_J4" FAILED "$FX_S4" no no)"

# 7 duplicate archives for one run
c="$(new_case 7)"
std_args "$c"
cp -R -- "$c/archives/a1" "$c/archives/a1-copy"
expect_refuse 7 "$c" "duplicate archives for run $FX_R1" "${ARGS[@]}" "$(arg "$c/archives/a1-copy")"

# 8a list-job-runs (all states, paginated) fails
c="$(new_case 8a)"
std_args "$c"
printf '%s\n' "emr-serverless list-job-runs --application-id $FX_APP --max-items" >"$c/fail-ops"
expect_refuse 8a "$c" "job-runs failed (page 1): AWS listing error" "${ARGS[@]}"

# 8b list-objects-v2 fails on the first page
c="$(new_case 8b)"
std_args "$c"
printf '%s\n' "s3api list-objects-v2" >"$c/fail-ops"
expect_refuse 8b "$c" "objects failed (page 1): AWS listing error" "${ARGS[@]}"

# 8c list-objects-v2 fails on a later page
c="$(new_case 8c)"
std_args "$c"
printf '%s\n' "--starting-token 4 " >"$c/fail-ops"
expect_refuse 8c "$c" "objects failed (page 3): AWS listing error" "${ARGS[@]}"

# 9 extra file not listed in SHA256SUMS
c="$(new_case 9)"
std_args "$c"
printf 'unlisted\n' >"$c/archives/a3/notes.txt"
expect_refuse 9 "$c" "differ from SHA256SUMS" "${ARGS[@]}"

# 10x JSON evidence on EMPTY / non-JSON input (jq 1.6 `-e` exits 0 on empty input). Case 1
# covers the valid 0-byte failed start-job-run response. Digests are re-pinned.
c="$(new_case 10a)"
std_args "$c"
t="$(tamper "$c/archives/a3" run-evidence/aws/start-job-run.json '{"jobRunId":"00fakejob0000077"}')"
expect_refuse 10a "$c" "start-job-run response holds a jobRunId or is not JSON" "${ARGS[0]}" "${ARGS[1]}" "$t"

c="$(new_case 10b)"
std_args "$c"
t="$(tamper "$c/archives/a3" run-evidence/aws/start-job-run.json 'not json {')"
expect_refuse 10b "$c" "start-job-run response holds a jobRunId or is not JSON" "${ARGS[0]}" "${ARGS[1]}" "$t"

c="$(new_case 10c)"
std_args "$c"
t="$(tamper "$c/archives/a2" aws/get-job-run.json '')"
expect_refuse 10c "$c" "get-job-run.json does not show job run" "${ARGS[0]}" "$t" "${ARGS[2]}"

c="$(new_case 10d)"
std_args "$c"
t="$(tamper "$c/archives/a1" run-evidence/run-record.json '')"
expect_refuse 10d "$c" "run-record.json does not name run" "$t" "${ARGS[1]}" "${ARGS[2]}"

# 10e empty export-manifest.json; inventory and bucket listing kept consistent (size 0, an ETag
# the checker skips) so only the export-manifest check can refuse.
c="$(new_case 10e)"
std_args "$c"
a="$c/archives/a1"
k="outputs/$FX_R1/export-manifest.json"
: >"$a/s3/$k"
awk -F'\t' -v k="$k" 'BEGIN { OFS = "\t" } $1 == k { print $1, 0, "\"multipart-0\""; next } { print }' \
  "$a/inventory.tsv" >"$a/.i" && mv -- "$a/.i" "$a/inventory.tsv"
jq --arg k "$k" 'map(if .Key == $k then .Size = 0 | .ETag = "\"multipart-0\"" else . end)' \
  "$c/s3-objects.json" >"$c/.o" && mv -- "$c/.o" "$c/s3-objects.json"
write_sums "$a"
expect_refuse 10e "$c" "export-manifest.json is empty, not JSON, or has no checksumFiles" \
  "$(arg "$a")" "${ARGS[1]}" "${ARGS[2]}"

# 11a object added to the bucket after archiving (coverage)
c="$(new_case 11a)"
std_args "$c"
add_obj "$c" "outputs/$FX_R2/_manifest/late.json" '{"late":true}'
expect_refuse 11a "$c" "does not cover the current objects of $FX_R2" "${ARGS[@]}"

# 11b1 an archived key's ETag changed in the bucket (same size)
c="$(new_case 11b1)"
std_args "$c"
k="outputs/$FX_R2/_manifest/run-manifest.json"
jq --arg k "$k" 'map(if .Key == $k then .ETag = "\"00000000000000000000000000000000\"" else . end)' \
  "$c/s3-objects.json" >"$c/.o" && mv -- "$c/.o" "$c/s3-objects.json"
expect_refuse 11b1 "$c" "does not cover the current objects of $FX_R2" "${ARGS[@]}"

# 11b2 an archived key's size changed in the bucket (same ETag)
c="$(new_case 11b2)"
std_args "$c"
jq --arg k "$k" 'map(if .Key == $k then .Size = (.Size + 1) else . end)' \
  "$c/s3-objects.json" >"$c/.o" && mv -- "$c/.o" "$c/s3-objects.json"
expect_refuse 11b2 "$c" "does not cover the current objects of $FX_R2" "${ARGS[@]}"

# 11c the bucket changes AFTER the confirmation (second get-application = stop loop): the
# pre-delete re-list must refuse; the prompt is shown, nothing is deleted.
c="$(new_case 11c)"
std_args "$c"
printf 'emr-serverless get-application\t2\tadd-object\t%s\n' \
  "{\"Key\":\"outputs/$FX_R2/_manifest/late.json\",\"Size\":1,\"ETag\":\"\\\"0000\\\"\"}" >"$c/late-add"
expect_refuse_late 11c "$c" "the bucket changed since the evidence check" "${ARGS[@]}"

# 11j the job runs change AFTER the confirmation (review n2). Trigger: the 2nd active-state
# listing ("--states SUBMITTED"), i.e. the first call after the prompt; the change is applied
# before that call is answered.
c="$(new_case 11j1)"
std_args "$c"
printf -- '--states SUBMITTED\t2\tadd-job\t%s\n' "$(job_json "$FX_J4" "$FX_R4" FAILED)" >"$c/late-add"
expect_refuse_late 11j1 "$c" "the job runs changed since the evidence check" "${ARGS[@]}"

c="$(new_case 11j2)"
std_args "$c"
printf -- '--states SUBMITTED\t2\tset-job-state\t{"id":"%s","state":"CANCELLED"}\n' "$FX_J2" >"$c/late-add"
expect_refuse_late 11j2 "$c" "the job runs changed since the evidence check" "${ARGS[@]}"

c="$(new_case 11j3)"
std_args "$c"
printf -- '--states SUBMITTED\t2\tadd-job\t%s\n' "$(job_json 00fakejob0000006 "$FX_R4" RUNNING)" >"$c/late-add"
expect_refuse_late 11j3 "$c" "1 active job run(s)" "${ARGS[@]}"

# 11d unmapped keys and job runs
c="$(new_case 11d1 outside-key)"
std_args "$c"
expect_refuse 11d1 "$c" "unmapped key outside artifacts/ inputs/ outputs/ checkpoints/ logs/: misc/notes.txt" "${ARGS[@]}"

c="$(new_case 11d2 job-adhoc)"
std_args "$c"
expect_refuse 11d2 "$c" "job run $FX_J5 has name 'adhoc-test', which is not a RUN_ID (unmapped)" "${ARGS[@]}"

c="$(new_case 11d3 job-running)"
std_args "$c"
expect_refuse 11d3 "$c" "1 active job run(s)" "${ARGS[@]}"

c="$(new_case 11d4 job-unknown-state)"
std_args "$c"
expect_refuse 11d4 "$c" "($FX_R4) is UNKNOWN (not terminal)" "${ARGS[@]}"

c="$(new_case 11d5 foreign-log)"
std_args "$c"
expect_refuse 11d5 "$c" "unmapped log key (application '$FX_APP2')" "${ARGS[@]}"

# 11e one case per union source in isolation: refuse without an archive, pass with one.
c="$(new_case 11e1 ledger-r5)"
std_args "$c"
expect_refuse 11e1 "$c" "run $FX_R5 (job run none, NOT_SUBMITTED) has no archive" "${ARGS[@]}"
c="$(new_case 11e1p ledger-r5)"
std_args "$c"
expect_pass 11e1p "$c" "${ARGS[@]}" "$(hand "$c" a5 "$FX_R5" "" NOT_SUBMITTED "$FX_S5" yes yes)"

c="$(new_case 11e2 job-r7)"
std_args "$c"
expect_refuse 11e2 "$c" "run $FX_R7 (job run $FX_J7, FAILED) has no archive" "${ARGS[@]}"
c="$(new_case 11e2p job-r7)"
std_args "$c"
expect_pass 11e2p "$c" "${ARGS[@]}" "$(hand "$c" a7 "$FX_R7" "$FX_J7" FAILED "$FX_S7" no no)"

c="$(new_case 11e3 bucket-r6)"
std_args "$c"
expect_refuse 11e3 "$c" "run $FX_R6 (job run none, NOT_SUBMITTED) has no archive" "${ARGS[@]}"
c="$(new_case 11e3p bucket-r6)"
std_args "$c"
expect_pass 11e3p "$c" "${ARGS[@]}" "$(hand "$c" a6 "$FX_R6" "" NOT_SUBMITTED "$FX_S6" no yes)"

# 11f unledgered, never attempted (no start-job-run call), inputs uploaded
c="$(new_case 11f inputs-r6)"
std_args "$c"
expect_pass 11f "$c" "${ARGS[@]}" "$(hand "$c" a6 "$FX_R6" "" NOT_SUBMITTED "$FX_S6" no yes)"
c="$(new_case 11fn inputs-r6)"
std_args "$c"
expect_refuse 11fn "$c" "is not in the ledger but the archive shows a start-job-run call" "${ARGS[@]}" \
  "$(hand "$c" a6 "$FX_R6" "" NOT_SUBMITTED "$FX_S6" no yes "start_job_run=failed")"

# 11g CANCELLED
c="$(new_case 11g1 cancelled-r8)"
std_args "$c"
expect_pass 11g1 "$c" "${ARGS[@]}" "$(hand "$c" a8 "$FX_R8" "$FX_J8" CANCELLED "$FX_S8" yes yes)"
c="$(new_case 11g2 cancelled-r8-partial)"
std_args "$c"
expect_pass 11g2 "$c" "${ARGS[@]}" "$(hand "$c" a8 "$FX_R8" "$FX_J8" CANCELLED "$FX_S8" yes yes)"
c="$(new_case 11g3 cancelled-r8-partial)"
std_args "$c"
expect_refuse 11g3 "$c" "outputs_status must be partial" "${ARGS[@]}" \
  "$(hand "$c" a8 "$FX_R8" "$FX_J8" CANCELLED "$FX_S8" yes yes "outputs_status=complete")"

# 11h ledger-record.tsv differs from the current ledger line (digest re-pinned)
c="$(new_case 11h)"
std_args "$c"
t="$(tamper "$c/archives/a2" ledger-record.tsv \
  "$(printf '%s\t%s\t%s\t%s\t%s' "$FX_R2" "$FX_S2" "$FX_JAR_SHA" "2026-11-09T09:09:09Z" "/fictional/evidence/$FX_R2")")"
expect_refuse 11h "$c" "ledger-record.tsv differs from the current ledger line of $FX_R2" "${ARGS[0]}" "$t" "${ARGS[2]}"

# 11i check_export negatives (the archive matches the bucket; only the job evidence is wrong)
c="$(new_case 11i1 extra-parquet)"
std_args "$c"
expect_refuse 11i1 "$c" "*.parquet files under the run root differ from the job's checksum entries" "${ARGS[@]}"
c="$(new_case 11i2 bad-parquet)"
std_args "$c"
expect_refuse 11i2 "$c" "SHA-256 differs from job evidence: authors/part-00000.parquet" "${ARGS[@]}"

# 12 the mock's bucket differs from the bucket cleanup.sh derives (m-g)
c="$(new_case 12)"
std_args "$c"
printf 'scholarchain-p6-emr-validation-999999999999-us-east-2\n' >"$c/mock-bucket"
expect_refuse 12 "$c" "objects failed (page 1): AWS listing error" "${ARGS[@]}"

# 13 a paged list-job-runs response without a jobRuns array (m-h)
c="$(new_case 13)"
std_args "$c"
: >"$c/omit-jobruns-paged"
expect_refuse 13 "$c" "job-runs page 1 is empty, not a JSON object, or lacks its list (jobRuns)" "${ARGS[@]}"

# ---------------------------------------------------------------- summary
printf 'SUMMARY: %d passed, %d failed (work directory %s)\n' "$PASSES" "$FAILS" "$T"
if ((FAILS > 0)); then exit 1; fi
exit 0
