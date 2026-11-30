#!/usr/bin/env bash
# Standalone J5 comparison correction, 2026-11-28; original launched packet is unchanged.
# Source SHA256: 5a36f3eabbeef48c4e902b65af57250fa38c9003078e8f277a78a7b2ed15d8a5
# Exactly two executable-line changes: bind HERE to original packet, validate JOB before capturing RUN_ID timestamp.
# G7 JOB-5 CLOUD-vs-LOCAL COMPARISON (LOCAL ONLY; no AWS call; HUMAN-RUN after J5 has been archived with the pinned
# archive-evidence.sh 43be4e3b...). DRAFT J5, derived from J4b g7-job4b-compare.sh (3e016992...).
# *** This file CHANGES VALIDATION LOGIC against J4b; it is not only re-pinned. Summary (details: CHANGES-j5.md): ***
#   CHANGED LOGIC: (1) a third reference, the repair-02 four-window local run (fourwindow-local-01, same code and
#     code inventory as J5), with its own mode cmp-r2 and its own evidence pin / re-check; (2) mode manifest calls the
#     NEW g7-job5-manifest-check.py (three pairs, enumerated permitted differences per pair, full descriptor leaf
#     comparison); (3) the comparator runs from the REPAIR-02 clone (HEAD 59df25f0, tree identity 9baa51c9...,
#     code inventory 49b8eee6... verified file by file), no longer from the frozen repair-01 clone; (4) cmp-* modes
#     require BOTH comparator exit 0 AND "outcome": "EQUAL" in the report (J4b: exit 0 only).
#   RE-PINNED ONLY: package file name, precheck pattern, authorization prefix, jar, Spark run id, report dir, tag.
#   UNCHANGED: provenance gate, archive verification, job-state rules, diag mode and g7-job4b-diag.py (4df0d3de...,
#     byte-identical; its text still says "J4b").
# The J5 outputs are used ONLY from the verified archive (archive-evidence.sh downloads outputs/<RUN_ID>/ object by
# object, read-only towards AWS, and verifies size/ETag/SHA-256 and the job's own checksum files); nothing is
# downloaded here and nothing in the archive or the references is written.
# Modes (each runs once; its report file must not exist):
#   manifest  (SUCCESS only) g7-job5-manifest-check.py: J5 manifest, input list, path pairs, metrics and the four
#             consumer-handoff descriptors vs run-b3d0d46b (REF), CI1 run-240e64a7 and the repair-02 local run
#             run-1afd927c (R2). ONLY the differences enumerated per pair in that file's header are permitted.
#   cmp-ref   (SUCCESS only) CompareLogicalRows --a run-b3d0d46b copy --b <archive>/s3/outputs/<RUN_ID>: EQUAL required.
#   cmp-ci1   (SUCCESS only) CompareLogicalRows --a CI1 out --b <archive>/s3/outputs/<RUN_ID>: EQUAL required.
#   cmp-r2    (SUCCESS only) CompareLogicalRows --a fourwindow-local-01 out --b <archive>/s3/outputs/<RUN_ID>: EQUAL required.
#             Logical-row comparison is STRICT in all three: no permitted difference, no tolerance; exit 4
#             (UNSUPPORTED) and exit 3 (DIFFERENT or comparator crash) are failures.
#   diag      (ANY terminal job state per the archive's aws/get-job-run.json, incl. a stall stop whose run-record stayed
#             SUBMITTED) g7-job4b-diag.py: applied diagnostics, event-log completeness, communities SQL executions and
#             plan size per iteration, driver gaps, driver GC (N/A under the pinned option C).
# Provenance gate: this package verifies (sha256sum -c --strict job5-package.sha256), and the precheck dir that
# started J5 holds the authorization record naming exactly this package digest; the precheck must belong to this run
# (RUN_ID timestamp 0-900 s after the precheck timestamp).
# Comparator = the repair-02 candidate's test sources in the repair-02 clone (59df25f0 + the 77-path overlay, tree
#   identity 9baa51c9...), run through the bounded offline wrapper p6sbt.sh (3600 s cap), exactly as the reviewed
#   local four-window run did (p6-r2-fourwindow-local-run.sh). Default clone path /tmp/scholarchain-p6-repair02/repo;
#   a durable re-creation can be named with SCHOLARCHAIN_P6_REPAIR02_CLONE (absolute). PRECONDITION if /tmp was
#   cleared: re-create it per repair02-backups/final-01/README.txt (clone the M17R git bundle, check out 59df25f0,
#   copy files/ over it, chmod per file-modes.txt, sha256sum -c files.sha256); it is accepted ONLY if HEAD = 59df25f0,
#   p6-tree-identity.sh gives 9baa51c9... and every file of the backup's code-inventory.sha256 (49b8eee6...) verifies
#   in it (checked here, before and after the comparator).
# Usage: bash g7-job5-compare.sh <archive-dir>:<sha256 of its SHA256SUMS> <precheck dir p6-emr-job5-precheck-<UTC>> manifest|cmp-ref|cmp-ci1|cmp-r2|diag
set -euo pipefail
umask 022
export LC_ALL=C GIT_OPTIONAL_LOCKS=0
W=<HOME>/scholarchain-recovery/p6-2026-11-11-wiEM73lD/work
D=$W/accept/phase06-drafts-20261124-fresh
EVROOT=<HOME>/scholarchain-evidence
HERE=<HOME>/scholarchain-recovery/p6-2026-11-11-wiEM73lD/work/deploy/job5-draft-02/job5
P6SBT=$W/bin/p6sbt.sh;            P6SBT_SHA=6bdb43d612121d5d22d7178f74ce7a20eddca6ce96909836f4d4e3f24dd5dd2d
IDENT=$W/bin/p6-tree-identity.sh; IDENT_SHA=01a46843ecf59babe926b6dd0120aeb92b645fe2353c50b1fc2170142cb21ac6
MCHK=$HERE/g7-job5-manifest-check.py
DIAG=$HERE/g7-job4b-diag.py
COPY=$D/repair01-evidence/tmp-runs-copy-01
COPY_INV=$D/repair01-evidence/tmp-runs-copy-01.src.sha256; COPY_INV_SHA=f94fa1df5da25ad281ad6a731f1128b68706963f86363e7a52abfbeb6441a6d8
REF=$COPY/spark-mw-01/cand/out
CI1=$D/repair01-evidence/ci1-local-01; CI1_SUMS_SHA=b59560df7406b31828f58e83b0038e3cebd82f5d2b6d2347dc6d7c14a8b3cd85
R2=$D/repair02-evidence/fourwindow-local-01; R2_SUMS_SHA=6e7e109955da387867d7474948ff520274fe35b31c1c9a1c23bb74c2ffe3558a
BK=$D/repair02-backups/final-01; BKSUMS_SHA=6935667be9049bfe3e9b7829292e61e2ade72e5521bf2f940617f498aed37b6d
CL=${SCHOLARCHAIN_P6_REPAIR02_CLONE:-/tmp/scholarchain-p6-repair02/repo}
REV=59df25f0dbfda9a2bbf806f2542237c5f3c5fd93
TREE_ID_SHA=9baa51c95532d8f495f58a2c2678d0b3301c2c565d6ccf194a36104512bf0394
CODE_INV=49b8eee6be7f29c8138678d1c928e4066d5124da679db4c0621b34215e523d47
BUCKET=scholarchain-p6-emr-validation-<ACCOUNT_ID>-us-east-2
APP=<RESOURCE_ID:1>
JAR_SHA=3d071f275b09b5b2731feaf8478d9fede458d6e453c6fe95125cc508ef547383
SPARK_RUN_ID=run-6cb0853e-508d-4cc9-bb41-bd4c56c1356b
usage() { echo "usage: bash $0 <archive-dir>:<digest> <precheck dir> manifest|cmp-ref|cmp-ci1|cmp-r2|diag" >&2; exit 2; }
[ $# -eq 3 ] || usage
MODE=$3; PC=$2
case "$MODE" in manifest|cmp-ref|cmp-ci1|cmp-r2|diag) ;; *) usage ;; esac
case "$CL" in /*) ;; *) echo "REFUSED: SCHOLARCHAIN_P6_REPAIR02_CLONE must be absolute" >&2; exit 2 ;; esac
DIG=${1##*:}; [[ "$1" == *:* && "$DIG" =~ ^[0-9a-f]{64}$ ]] || usage
AR=$(realpath -e -- "${1%:*}") || { echo "archive not found" >&2; exit 2; }
pin() { [ -f "$1" ] && [ ! -L "$1" ] && [ "$(sha256sum < "$1" | cut -d' ' -f1)" = "$2" ] || { echo "REFUSED: $1 is not $2" >&2; exit 2; }; }
# ---- this package verifies, and the precheck's authorization record names exactly this package digest
[ -f "$HERE/job5-package.sha256" ] && (cd "$HERE" && sha256sum -c --strict --quiet job5-package.sha256) ||
  { echo "REFUSED: job5-package.sha256 does not verify in $HERE" >&2; exit 2; }
PKG_SHA=$(sha256sum < "$HERE/job5-package.sha256" | cut -d' ' -f1)
[[ "$PC" =~ ^/.*/p6-emr-job5-precheck-([0-9]{8}T[0-9]{6}Z)$ ]] && [ "$PC" = "$EVROOT/${PC##*/}" ] || { echo "REFUSED: precheck must be $EVROOT/p6-emr-job5-precheck-<UTC>" >&2; exit 2; }
PT=${BASH_REMATCH[1]}
(cd "$PC" && sha256sum -c --strict --quiet SHA256SUMS) && [ -s "$PC/authorization-record.txt" ] ||
  { echo "REFUSED: precheck $PC does not verify or has no authorization-record.txt" >&2; exit 2; }
[ "$(grep -c '^AUTHORIZE-J5 ' "$PC/authorization-record.txt" || true)" = 1 ] &&
  grep -q "^AUTHORIZE-J5 run5-exception=ACTIVE package-sha256=$PKG_SHA " "$PC/authorization-record.txt" ||
  { echo "REFUSED: the authorization record of $PC does not name this package ($PKG_SHA)" >&2; exit 2; }
pin "$P6SBT" "$P6SBT_SHA"; pin "$IDENT" "$IDENT_SHA"; pin "$COPY_INV" "$COPY_INV_SHA"; pin "$CI1/SHA256SUMS" "$CI1_SUMS_SHA"
pin "$R2/SHA256SUMS" "$R2_SUMS_SHA"; pin "$BK/SHA256SUMS" "$BKSUMS_SHA"; pin "$BK/code-inventory.sha256" "$CODE_INV"
[ -s "$AR/SHA256SUMS" ] && [ "$(sha256sum < "$AR/SHA256SUMS" | cut -d' ' -f1)" = "$DIG" ] && (cd "$AR" && sha256sum -c --strict --quiet SHA256SUMS) ||
  { echo "archive does not verify against its SHA256SUMS anchored to digest $DIG" >&2; exit 3; }
# The job state comes from the archive's aws/get-job-run.json, which archive-evidence.sh (43be4e3b, its
# lines 311-321) already required to be terminal and identity-matched (job run id, application, name = RUN_ID).
# The run-record may legitimately stay SUBMITTED (Ctrl-C / watchdog stop, or a die after the cancel grace: the
# runner's on_exit writes no record) or START_AMBIGUOUS with a job id.
#   manifest, cmp-*: run-record final_state SUCCESS AND get-job-run state SUCCESS (both sources);
#   diag:            run-record final_state in {SUBMITTED, SUCCESS, FAILED, CANCELLED, START_AMBIGUOUS with a job id}
#                    AND get-job-run state terminal; the state used is the get-job-run state.
RR=$(python3 -I -c 'import json,sys
rec, gjr, jar, srid, mode, app = sys.argv[1:7]
r=json.load(open(rec))
assert r["jar_sha256"]==jar and r["spark_run_id"]==srid
assert r.get("job_run_id"), "no job run id"
j=json.load(open(gjr))["jobRun"]
assert j["jobRunId"]==r["job_run_id"] and j["applicationId"]==app and j["name"]==r["run_id"]
assert j["state"] in ("SUCCESS","FAILED","CANCELLED")
if mode=="diag":
    assert r["final_state"] in ("SUBMITTED","SUCCESS","FAILED","CANCELLED","START_AMBIGUOUS")
else:
    assert r["final_state"]=="SUCCESS" and j["state"]=="SUCCESS"
print(r["run_id"]); print(r["job_run_id"]); print(j["state"]); print(r["final_state"])' \
  "$AR/run-evidence/run-record.json" "$AR/aws/get-job-run.json" "$JAR_SHA" "$SPARK_RUN_ID" "$MODE" "$APP") ||
  { echo "run-record / aws/get-job-run.json in $AR: not the pinned jar / Spark run id $SPARK_RUN_ID, no matching terminal job run, or state not allowed for $MODE (manifest/cmp-*: SUCCESS in both; diag: terminal job run, record SUBMITTED/SUCCESS/FAILED/CANCELLED/START_AMBIGUOUS)" >&2; exit 3; }
echo "job state (get-job-run) $(sed -n 3p <<< "$RR"); run-record final_state $(sed -n 4p <<< "$RR")"
RUN_ID=$(sed -n 1p <<< "$RR"); JOB=$(sed -n 2p <<< "$RR"); STATE=$(sed -n 3p <<< "$RR")
[[ "$JOB" =~ ^[0-9a-z]{8,64}$ ]] && [[ "$RUN_ID" =~ ^p6emr-([0-9]{8}T[0-9]{6}Z)-[0-9a-f]{8}$ ]] || { echo "bad RUN_ID/job run id in run-record" >&2; exit 3; }
RT=${BASH_REMATCH[1]}
ts() { date -u -d "$(sed -E 's/^([0-9]{4})([0-9]{2})([0-9]{2})T([0-9]{2})([0-9]{2})([0-9]{2})Z$/\1-\2-\3T\4:\5:\6Z/' <<< "$1")" +%s; }
GAP=$(( $(ts "$RT") - $(ts "$PT") ))
[ "$GAP" -ge 0 ] && [ "$GAP" -le 900 ] || { echo "REFUSED: precheck $PT did not start run $RUN_ID (gap ${GAP}s)" >&2; exit 3; }
OUT=$AR/s3/outputs/$RUN_ID
if [ "$MODE" != diag ]; then [ -s "$OUT/_manifest/run-manifest.json" ] || { echo "no $OUT/_manifest/run-manifest.json" >&2; exit 3; }; fi
ref_ok() { (cd "$COPY" && grep -F "  ./spark-mw-01/cand/" "$COPY_INV" | sha256sum -c --strict --quiet -); }
ci1_ok() { (cd "$CI1" && sha256sum -c --strict --quiet SHA256SUMS); }
r2_ok() { [ "$(sha256sum < "$R2/SHA256SUMS" | cut -d' ' -f1)" = "$R2_SUMS_SHA" ] && (cd "$R2" && sha256sum -c --strict --quiet SHA256SUMS); }
ar_ok() { (cd "$AR" && sha256sum -c --strict --quiet SHA256SUMS); }
# the repair-02 clone: HEAD, tree identity, and every file of the backup's code inventory (49b8eee6...) verifies in it
clone_ok() {
  [ -d "$CL" ] && [ "$(git -C "$CL" rev-parse HEAD)" = "$REV" ] &&
    [ "$(bash "$IDENT" "$CL" | sha256sum | cut -d' ' -f1)" = "$TREE_ID_SHA" ] &&
    [ "$(sha256sum < "$BK/code-inventory.sha256" | cut -d' ' -f1)" = "$CODE_INV" ] &&
    (cd "$CL" && sha256sum -c --strict --quiet "$BK/code-inventory.sha256")
}
ref_ok || { echo "REFUSED: reference copy differs from $COPY_INV" >&2; exit 3; }
ci1_ok || { echo "REFUSED: CI1 evidence does not verify" >&2; exit 3; }
r2_ok || { echo "REFUSED: repair-02 four-window evidence $R2 does not verify against SHA256SUMS $R2_SUMS_SHA" >&2; exit 3; }
[ -s "$R2/out/_manifest/run-manifest.json" ] || { echo "REFUSED: no $R2/out/_manifest/run-manifest.json" >&2; exit 3; }
R=$EVROOT/p6-emr-job5-compare-$RUN_ID
[ -d "$R" ] || mkdir -m 0755 "$R"
TAG=p6j5-$MODE-${RUN_ID##*-}
rc=0
case "$MODE" in
  manifest)
    REP=$R/manifest-checks.txt; [ ! -e "$REP" ] || { echo "REFUSED: $REP exists" >&2; exit 2; }
    python3 -I -B "$MCHK" "$REF" "$CI1/out" "$R2/out" "$OUT" "$BUCKET" "$RUN_ID" "$SPARK_RUN_ID" "$JOB" "$JAR_SHA" "$REP" || rc=$?
    cat "$REP" ;;
  diag)
    REP=$R/diag-checks.txt; [ ! -e "$REP" ] || { echo "REFUSED: $REP exists" >&2; exit 2; }
    python3 -I -B "$DIAG" "$AR" "$APP" "$JOB" "$STATE" "$REP" || rc=$?
    cat "$REP" ;;
  cmp-ref|cmp-ci1|cmp-r2)
    clone_ok || { echo "REFUSED: repair-02 clone $CL is not $REV with tree identity $TREE_ID_SHA and code inventory $CODE_INV (re-create per $BK/README.txt; see header)" >&2; exit 3; }
    case "$MODE" in cmp-ref) A=$REF ;; cmp-ci1) A=$CI1/out ;; cmp-r2) A=$R2/out ;; esac
    REP=$R/compare-${MODE#cmp-}.json; [ ! -e "$REP" ] || { echo "REFUSED: $REP exists" >&2; exit 2; }
    [ ! -e "$W/logs/$TAG.log" ] || { echo "REFUSED: $W/logs/$TAG.log exists" >&2; exit 2; }
    bash "$P6SBT" "$CL" "$TAG" 3600 "sparkAnalytics/Test/runMain scholarchain.spark.independent.CompareLogicalRows --a $A --b $OUT --report $REP" || rc=$?
    cp -p "$W/logs/$TAG.log" "$R/"
    # STRICT: exit 0 AND the report's own outcome EQUAL (both required)
    OUTCOME=$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1])).get("outcome"))' "$REP" 2>/dev/null || true)
    if [ "$rc" = 0 ] && [ "$OUTCOME" != EQUAL ]; then echo "comparator exit 0 but report outcome is '${OUTCOME:-unreadable}', not EQUAL"; rc=3; fi
    echo "$MODE rc=$rc outcome=${OUTCOME:-unreadable} (required: rc 0 AND outcome EQUAL; 3 = DIFFERENT or comparator crash, 4 = UNSUPPORTED, 2 = usage); report $REP"
    clone_ok || { echo "REPAIR-02 CLONE CHANGED"; rc=5; } ;;
esac
ref_ok || { echo "REFERENCE COPY CHANGED"; rc=5; }
ci1_ok || { echo "CI1 EVIDENCE CHANGED"; rc=5; }
r2_ok || { echo "REPAIR-02 FOUR-WINDOW EVIDENCE CHANGED"; rc=5; }
ar_ok || { echo "ARCHIVE CHANGED"; rc=5; }
echo "mode $MODE (job state $STATE) exit $rc; results in $R"
exit "$rc"
