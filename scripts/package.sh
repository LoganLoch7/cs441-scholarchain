#!/usr/bin/env bash
# scripts/package.sh - build and record the EMR Serverless Spark jar (Phase 6, HA63).
#
# Author: infra-engineer. Execution authority (O4): infra-engineer (non-destructive, settings
# `ask` confirmation) or a human. Makes NO AWS calls and needs no credentials.
#
# What it does:
#   1. refuses unless the git working tree is clean (`git status --porcelain` empty);
#   2. runs `sbt -batch sparkAnalytics/emrAssemblyCheck` (build-engineer's task, which builds
#      scholarchain-spark-emr-<version>.jar and writes a check report);
#   3. refuses if the tree became dirty or HEAD moved during the build;
#   4. copies the jar and the report into a NEW evidence directory outside the repository and
#      records the jar SHA-256 and size, git HEAD and the clean-tree result.
#
# Build outputs (build-engineer, project/EmrAssembly.scala):
#   - report: the FIXED path modules/spark/target/emr-assembly-check.txt (always rewritten by
#     emrAssemblyCheck; must be newer than this run's start stamp, say `result: PASS`, and its
#     `jar-sha256:` line must equal the SHA-256 of the copied jar);
#   - jar: modules/spark/target/scholarchain-spark-emr-<version>.jar. Exactly one such file must
#     exist directly in modules/spark/target (stale jars of another version: `sbt clean` first).

set -euo pipefail
umask 022

readonly PROG="package.sh"
readonly REQUIRED_ENVIRONMENT="p6-emr-validation"
readonly SBT_TASK="sparkAnalytics/emrAssemblyCheck"
readonly JAR_GLOB="scholarchain-spark-emr-*.jar"
readonly REPORT_REL="modules/spark/target/emr-assembly-check.txt"

usage() {
  cat <<EOF
Usage: scripts/$PROG <environment> <new-evidence-dir>

  <environment>       must be exactly: $REQUIRED_ENVIRONMENT
  <new-evidence-dir>  directory to create (must not exist; parent must exist; must be outside
                      the repository). Receives the jar, the emrAssemblyCheck report, the sbt log,
                      package-manifest.txt and jar.sha256.

No AWS calls are made. Refuses on a dirty git working tree.
EOF
}

die() {
  printf '%s: ERROR: %s\n' "$PROG" "$*" >&2
  exit 1
}

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || die "required command not found: $1"
}

if [[ $# -ne 2 ]]; then
  usage >&2
  exit 2
fi
if [[ "$1" != "$REQUIRED_ENVIRONMENT" ]]; then
  usage >&2
  die "environment must be '$REQUIRED_ENVIRONMENT' (got '$1'); refusing"
fi

for c in git sbt sha256sum stat find realpath date sed grep; do require_cmd "$c"; done

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
readonly REPO_ROOT
[[ -d "$REPO_ROOT/.git" || -f "$REPO_ROOT/.git" ]] || die "not a git checkout: $REPO_ROOT"

EVIDENCE_DIR="$(realpath -m -- "$2")"
readonly EVIDENCE_DIR
if [[ "$EVIDENCE_DIR" == "$REPO_ROOT" || "$EVIDENCE_DIR" == "$REPO_ROOT"/* ]]; then
  die "evidence directory must be outside the repository: $EVIDENCE_DIR"
fi
[[ ! -e "$EVIDENCE_DIR" ]] || die "evidence directory already exists (must be new): $EVIDENCE_DIR"
[[ -d "$(dirname "$EVIDENCE_DIR")" ]] || die "parent of evidence directory does not exist"

tree_status() { git -C "$REPO_ROOT" status --porcelain=v1 --untracked-files=all; }

STATUS_BEFORE="$(tree_status)"
[[ -z "$STATUS_BEFORE" ]] || die "git working tree is dirty; commit or remove changes first"
HEAD_BEFORE="$(git -C "$REPO_ROOT" rev-parse --verify HEAD)"

mkdir -- "$EVIDENCE_DIR"
STAMP="$EVIDENCE_DIR/build-start.stamp"
date -u +%Y-%m-%dT%H:%M:%SZ >"$STAMP"
# Ensure files written by the build are strictly newer than the stamp.
sleep 1

printf '%s: running sbt -batch %s (log: %s)\n' "$PROG" "$SBT_TASK" "$EVIDENCE_DIR/sbt-emrAssemblyCheck.log"
(cd "$REPO_ROOT" && sbt -batch "$SBT_TASK") 2>&1 | tee "$EVIDENCE_DIR/sbt-emrAssemblyCheck.log"

STATUS_AFTER="$(tree_status)"
[[ -z "$STATUS_AFTER" ]] || die "git working tree became dirty during the build; refusing"
HEAD_AFTER="$(git -C "$REPO_ROOT" rev-parse --verify HEAD)"
[[ "$HEAD_AFTER" == "$HEAD_BEFORE" ]] || die "HEAD changed during the build; refusing"

TARGET_DIR="$REPO_ROOT/modules/spark/target"
[[ -d "$TARGET_DIR" ]] || die "missing build output directory: $TARGET_DIR"

# The jar: exactly one, directly in the target directory. sbt-assembly may legitimately keep an
# up-to-date jar from its cache, so the jar is not required to be newer than the stamp; the
# report's jar-sha256 check below binds it to this build's inspection.
declare -a JAR_MATCHES=()
mapfile -t JAR_MATCHES < <(find "$TARGET_DIR" -maxdepth 1 -type f -name "$JAR_GLOB" -print)
if [[ ${#JAR_MATCHES[@]} -ne 1 ]]; then
  printf '%s: jar candidates:\n' "$PROG" >&2
  printf '  %s\n' "${JAR_MATCHES[@]}" >&2
  die "expected exactly one $JAR_GLOB in $TARGET_DIR, found ${#JAR_MATCHES[@]}"
fi
JAR_SRC="${JAR_MATCHES[0]}"

# The report: fixed path, written by this build.
REPORT_SRC="$REPO_ROOT/$REPORT_REL"
[[ -f "$REPORT_SRC" ]] || die "missing emrAssemblyCheck report: $REPORT_REL"
[[ "$REPORT_SRC" -nt "$STAMP" ]] || die "report $REPORT_REL was not rewritten by this build"

JAR_NAME="$(basename -- "$JAR_SRC")"
REPORT_NAME="$(basename -- "$REPORT_SRC")"
[[ "$JAR_NAME" =~ ^scholarchain-spark-emr-[A-Za-z0-9._-]+\.jar$ ]] || die "unexpected jar name: $JAR_NAME"

cp -p -- "$JAR_SRC" "$EVIDENCE_DIR/$JAR_NAME"
cp -p -- "$REPORT_SRC" "$EVIDENCE_DIR/$REPORT_NAME"

SRC_SHA="$(sha256sum -- "$JAR_SRC" | cut -d' ' -f1)"
JAR_SHA="$(sha256sum -- "$EVIDENCE_DIR/$JAR_NAME" | cut -d' ' -f1)"
[[ "$SRC_SHA" == "$JAR_SHA" ]] || die "copied jar SHA-256 differs from the built jar"
JAR_SIZE="$(stat -c %s -- "$EVIDENCE_DIR/$JAR_NAME")"
REPORT_SHA="$(sha256sum -- "$EVIDENCE_DIR/$REPORT_NAME" | cut -d' ' -f1)"

# Bind the report to the copied jar.
grep -qx 'result: PASS' -- "$EVIDENCE_DIR/$REPORT_NAME" || die "emrAssemblyCheck report does not say 'result: PASS'"
mapfile -t REPORT_SHAS < <(sed -n 's/^jar-sha256: \([0-9a-f]\{64\}\)$/\1/p' -- "$EVIDENCE_DIR/$REPORT_NAME")
[[ ${#REPORT_SHAS[@]} -eq 1 ]] || die "report must contain exactly one 'jar-sha256: <64 hex>' line"
[[ "${REPORT_SHAS[0]}" == "$JAR_SHA" ]] ||
  die "report jar-sha256 ${REPORT_SHAS[0]} differs from the copied jar's SHA-256 $JAR_SHA"

(cd "$EVIDENCE_DIR" && sha256sum -- "$JAR_NAME" >jar.sha256)

{
  printf 'environment=%s\n' "$REQUIRED_ENVIRONMENT"
  printf 'created_utc=%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  printf 'git_head=%s\n' "$HEAD_AFTER"
  printf 'git_status_porcelain_empty_before=true\n'
  printf 'git_status_porcelain_empty_after=true\n'
  printf 'sbt_command=sbt -batch %s\n' "$SBT_TASK"
  printf 'jar_name=%s\n' "$JAR_NAME"
  printf 'jar_source_path=%s\n' "${JAR_SRC#"$REPO_ROOT"/}"
  printf 'jar_sha256=%s\n' "$JAR_SHA"
  printf 'jar_size_bytes=%s\n' "$JAR_SIZE"
  printf 'report_name=%s\n' "$REPORT_NAME"
  printf 'report_source_path=%s\n' "${REPORT_SRC#"$REPO_ROOT"/}"
  printf 'report_sha256=%s\n' "$REPORT_SHA"
} >"$EVIDENCE_DIR/package-manifest.txt"

printf '%s: OK\n' "$PROG"
printf '  jar:        %s\n' "$EVIDENCE_DIR/$JAR_NAME"
printf '  jar sha256: %s\n' "$JAR_SHA"
printf '  jar size:   %s bytes\n' "$JAR_SIZE"
printf '  git HEAD:   %s (clean tree)\n' "$HEAD_AFTER"
printf '  manifest:   %s\n' "$EVIDENCE_DIR/package-manifest.txt"
