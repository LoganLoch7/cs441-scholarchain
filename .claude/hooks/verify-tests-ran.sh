#!/usr/bin/env bash
# verify-tests-ran.sh - ScholarChain Stop / SubagentStop gate.
# Owner: factory-engineer. Lifetime: timeless. Status: PROPOSED - PENDING human ratification.
#
# Usage:
#   .claude/hooks/verify-tests-ran.sh              hook mode: Stop/SubagentStop JSON on stdin
#   .claude/hooks/verify-tests-ran.sh --self-test  deterministic fixtures in throwaway git
#                                                  repos under ${TMPDIR:-/tmp}; exit 0 pass, 1 fail
#
# Authoritative evidence: ONLY the generated marker .claude/.last-test-run.
#   The marker is produced solely by the future human-ratified sbt task markTestRun, run
#   at the successful end of `sbt check`, after every required test and gate has passed.
#   It is never touched when the check fails. No agent or session writes it directly
#   (enforce-write-scope.sh and guard-dangerous.sh block that). sbt output under
#   target/test-reports or target/streams is NOT evidence: it proves tests ran, not that
#   they passed, and this hook never reads it.
#
# Decision (hook mode):
#   * stop_hook_active == true                  -> allow (loop protection: the agent has
#                                                   already been asked once and must now
#                                                   report honestly instead)
#   * agent_type is code-reviewer or            -> allow (exempt; see below)
#     factory-engineer
#   * no build.sbt, not a git work tree, no jq  -> allow (no-op)
#   * no relevant uncommitted changes           -> allow
#   * marker missing (or not a regular file)    -> block once, require `sbt check`
#   * marker mtime <  newest relevant change    -> block once, require `sbt check`
#   * marker mtime >= newest relevant change    -> allow
#
# Exemptions are principled: an agent is exempt only if it can neither change a relevant
# path nor run sbt. code-reviewer has no Write/Edit/Bash; factory-engineer may write only
# the controlled files (none of which is a relevant path) and must not run builds. Every
# other agent_type, unknown types, and the main session (no agent_type) are gated.
#
# Relevant changes: `git status --porcelain=v1 -z --untracked-files=all` restricted to the
# build inputs of `sbt check`: *.scala, *.java, *.sbt, *.sc, project/** (git pathspec
# wildcards cross '/'), .scalafmt.conf, and dependency-ledger/versions.properties. This
# covers modified, staged/added, untracked, deleted and renamed entries. -z avoids the
# C-style quoting porcelain applies to paths with spaces or special characters.
#   Change time of an entry: the mtime of the path if it exists; otherwise (deleted, or the
#   origin of a rename) the mtime of its nearest existing ancestor directory, whose mtime
#   the removal updated. For renames both the new path and the origin are considered,
#   because a rename preserves the file's own mtime. The newest change time wins.
#
# Timestamp comparison: integer nanoseconds since the epoch (GNU `date -r FILE +%s%N`;
# python3 os.stat().st_mtime_ns as a fallback), compared with bash 64-bit integer
# arithmetic. There is no float rounding or truncation to whole seconds, so sub-second
# differences are decided exactly, and equal timestamps (for example on a coarse-grained
# filesystem) deterministically ALLOW (marker >= newest change). An unreadable change
# mtime is treated as newer than any marker (block); an unreadable marker mtime is
# treated as a missing marker (block). Residual limit: mtimes can be set backwards
# (touch -d, cp -p, archive extraction); this is an mtime gate, not a content hash.
set -euo pipefail

marker_rel=".claude/.last-test-run"

# Integer nanosecond mtime of $1 (follows symlinks), or empty if unreadable.
mtime_ns() {
  local v=""
  v="$(date -r "$1" +%s%N 2>/dev/null || true)"
  if [[ ! "$v" =~ ^[0-9]+$ ]] && command -v python3 >/dev/null 2>&1; then
    v="$(python3 -I -c 'import os,sys; print(os.stat(sys.argv[1]).st_mtime_ns)' "$1" 2>/dev/null || true)"
  fi
  [[ "$v" =~ ^[0-9]+$ ]] && printf '%s' "$v"
  return 0
}

# Change time (ns) of repository-relative path $2 in project $1: the path itself if it
# exists, else its nearest existing ancestor directory inside the project.
change_ns() {
  local proj="$1" rel="$2" t
  t="${proj}/${rel}"
  while [[ ! -e "$t" && "$t" != "$proj" && "$t" == "${proj}/"* ]]; do
    t="$(dirname "$t")"
  done
  [[ -e "$t" ]] || t="$proj"
  mtime_ns "$t"
}

gate() {
  command -v jq >/dev/null 2>&1 || exit 0
  local input active agent proj
  input="$(cat || true)"

  active="$(printf '%s' "$input" | jq -r '.stop_hook_active // false' 2>/dev/null || echo false)"
  [[ "$active" == "true" ]] && exit 0

  agent="$(printf '%s' "$input" | jq -r '.agent_type // empty' 2>/dev/null || true)"
  case "$agent" in
    code-reviewer|factory-engineer) exit 0 ;;
  esac

  proj="${CLAUDE_PROJECT_DIR:-}"
  [[ -z "$proj" ]] && proj="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
  proj="${proj%/}"

  [[ -f "${proj}/build.sbt" ]] || exit 0
  git -C "$proj" rev-parse --is-inside-work-tree >/dev/null 2>&1 || exit 0

  local -a recs=()
  mapfile -d '' -t recs < <(git -C "$proj" status --porcelain=v1 -z --untracked-files=all -- \
    '*.scala' '*.java' '*.sbt' '*.sc' 'project/*' '.scalafmt.conf' \
    'dependency-ledger/versions.properties' 2>/dev/null || true)
  (( ${#recs[@]} == 0 )) && exit 0

  local newest=-1 newest_file="" unknown="" i=0 rec xy path m
  local -a cand=()
  while (( i < ${#recs[@]} )); do
    rec="${recs[$i]}"; i=$((i+1))
    (( ${#rec} >= 4 )) || continue
    xy="${rec:0:2}"; path="${rec:3}"
    cand=("$path")
    if [[ "$xy" == *R* || "$xy" == *C* ]] && (( i < ${#recs[@]} )); then
      cand+=("${recs[$i]}"); i=$((i+1))
    fi
    for p in "${cand[@]}"; do
      m="$(change_ns "$proj" "$p")"
      if [[ -z "$m" ]]; then unknown="$p"; continue; fi
      if (( m > newest )); then newest="$m"; newest_file="$p"; fi
    done
  done
  [[ -n "$unknown" && -z "$newest_file" ]] && newest_file="$unknown"

  local marker="${proj}/${marker_rel}" mk="" why=""
  if [[ -f "$marker" && ! -L "$marker" ]]; then mk="$(mtime_ns "$marker")"; fi
  if [[ -z "$mk" ]]; then
    why="${marker_rel} is missing"
  elif [[ -n "$unknown" ]]; then
    why="the change time of ${unknown} cannot be read, so ${marker_rel} cannot be shown to be newer"
  elif (( mk >= newest )); then
    exit 0
  else
    why="${marker_rel} is older than the newest relevant change"
  fi

  local reason
  reason="Uncommitted source/build changes (newest: ${newest_file}) are not covered by passing-test evidence: ${why}. Run 'sbt check' (the repository definition of done). It must complete successfully so that markTestRun can update ${marker_rel}; that marker is the only accepted evidence, and target/test-reports or target/streams output does not count. Do not create or touch the marker yourself. If sbt check fails or cannot run, report the exact result and reason; never claim it passed."
  jq -n --arg r "$reason" '{decision: "block", reason: $r}'
  exit 0
}

self_test() {
  local self tmp n=0 bad=0
  self="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/$(basename "${BASH_SOURCE[0]}")"
  command -v jq >/dev/null 2>&1 || { echo "FAIL: self-test needs jq"; return 1; }
  command -v git >/dev/null 2>&1 || { echo "FAIL: self-test needs git"; return 1; }
  tmp="$(mktemp -d "${TMPDIR:-/tmp}/verify-tests-ran-selftest.XXXXXX")"
  # One-run scratch only; removed when the self-test process exits.
  # shellcheck disable=SC2064
  trap "rm -rf -- '${tmp}'" EXIT
  unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_OBJECT_DIRECTORY

  local T0=1700000000   # fixed epoch base for deterministic mtimes
  # new_repo NAME [with-build]: committed baseline whose files are all at T0-100.
  new_repo() {
    local r="${tmp}/$1"
    mkdir -p "${r}/modules/core/src/main/scala" "${r}/.claude"
    printf 'object A\n' > "${r}/modules/core/src/main/scala/A.scala"
    printf '# readme\n' > "${r}/README.md"
    [[ "${2:-}" == with-build ]] && printf 'lazy val root = project\n' > "${r}/build.sbt"
    git -C "$r" init -q
    git -C "$r" add -A
    git -C "$r" -c user.name=selftest -c user.email=selftest@invalid -c commit.gpgsign=false \
      commit -q -m baseline
    find "$r" -path "${r}/.git" -prune -o -exec touch -h -d "@$((T0-100))" {} +
    printf '%s' "$r"
  }
  at() { touch -d "@$1" "$2"; }           # set mtime (seconds[.fraction]) exactly
  marker() { : > "$1/.claude/.last-test-run"; at "$2" "$1/.claude/.last-test-run"; }
  run() { # run CASE EXPECT REPO JSON
    local c="$1" want="$2" repo="$3" json="$4" out rc got
    n=$((n+1))
    set +e
    out="$(printf '%s' "$json" | CLAUDE_PROJECT_DIR="$repo" bash "$self" 2>&1)"; rc=$?
    set -e
    if [[ $rc -ne 0 ]]; then got="ERROR(rc=$rc)"
    elif [[ -z "$out" ]]; then got=ALLOW
    elif [[ "$(printf '%s' "$out" | jq -r '.decision // empty' 2>/dev/null)" == block ]]; then got=BLOCK
    else got="UNEXPECTED"; fi
    if [[ "$got" == BLOCK ]] && ! printf '%s' "$out" | jq -r .reason | grep -q "must complete successfully so that markTestRun can update .claude/.last-test-run"; then
      got="BLOCK-WITHOUT-REQUIRED-REASON"
    fi
    if [[ "$got" == "$want" ]]; then echo "PASS: ${c} -> ${got} (exit ${rc})"
    else echo "FAIL: ${c} -> expected ${want}, got ${got} (exit ${rc}) ${out}"; bad=$((bad+1)); fi
  }
  local main='{"hook_event_name":"Stop","stop_hook_active":false}'
  local sub='{"hook_event_name":"SubagentStop","stop_hook_active":false,"agent_type":"domain-engineer","agent_id":"x"}'
  local r

  r="$(new_repo a)"; printf 'object A2\n' > "$r/modules/core/src/main/scala/A.scala"; at $T0 "$r/modules/core/src/main/scala/A.scala"
  run "a. no build.sbt, changed .scala, no marker" ALLOW "$r" "$main"

  r="$(new_repo b with-build)"; printf 'object A2\n' > "$r/modules/core/src/main/scala/A.scala"; at $T0 "$r/modules/core/src/main/scala/A.scala"
  run "b. build.sbt + changed .scala, marker missing" BLOCK "$r" "$main"

  r="$(new_repo c with-build)"; printf 'object A2\n' > "$r/modules/core/src/main/scala/A.scala"; at $T0 "$r/modules/core/src/main/scala/A.scala"; marker "$r" $((T0-10))
  run "c. changed .scala newer than marker" BLOCK "$r" "$sub"

  r="$(new_repo d with-build)"; printf 'object A2\n' > "$r/modules/core/src/main/scala/A.scala"; at $T0 "$r/modules/core/src/main/scala/A.scala"; marker "$r" $((T0+10))
  run "d. marker newer than all relevant changes" ALLOW "$r" "$sub"

  r="$(new_repo e with-build)"; printf 'object A2\n' > "$r/modules/core/src/main/scala/A.scala"; at $T0 "$r/modules/core/src/main/scala/A.scala"; marker "$r" $((T0-10))
  run "e. stop_hook_active=true, stale marker" ALLOW "$r" '{"hook_event_name":"Stop","stop_hook_active":true}'

  r="$(new_repo f with-build)"; printf 'object A2\n' > "$r/modules/core/src/main/scala/A.scala"; at $T0 "$r/modules/core/src/main/scala/A.scala"
  mkdir -p "$r/modules/core/target/test-reports" "$r/modules/core/target/streams/test/x" "$r/target/test-reports"
  printf '<testsuite failures="1"><testcase name="t"><failure/></testcase></testsuite>\n' > "$r/modules/core/target/test-reports/TEST-ASpec.xml"
  printf '<testsuite failures="0"/>\n' > "$r/target/test-reports/TEST-Ok.xml"
  printf 'x\n' > "$r/modules/core/target/streams/test/x/out"
  find "$r/modules/core/target" "$r/target" -exec touch -d "@$((T0+50))" {} +
  run "f1. fresh target/test-reports (incl. failed) + target/streams/test*, marker missing" BLOCK "$r" "$sub"
  marker "$r" $((T0-10))
  run "f2. same fresh target files, stale marker" BLOCK "$r" "$sub"

  r="$(new_repo g with-build)"; printf '# changed\n' > "$r/README.md"; printf 'n\n' > "$r/notes.md"; at $T0 "$r/README.md"; at $T0 "$r/notes.md"; marker "$r" $((T0-10))
  run "g. only irrelevant (.md) changes, stale marker" ALLOW "$r" "$sub"

  r="$(new_repo h with-build)"; printf 'object A2\n' > "$r/modules/core/src/main/scala/A.scala"; at $T0 "$r/modules/core/src/main/scala/A.scala"; marker "$r" $((T0-10))
  run "h. agent_type code-reviewer, stale marker (exempt)" ALLOW "$r" '{"hook_event_name":"SubagentStop","stop_hook_active":false,"agent_type":"code-reviewer","agent_id":"x"}'

  r="$(new_repo i with-build)"; printf 'object N\n' > "$r/modules/core/src/main/scala/New.scala"; at $T0 "$r/modules/core/src/main/scala/New.scala"; marker "$r" $((T0-10))
  run "i. untracked new .scala, stale marker" BLOCK "$r" "$sub"

  # Additional precision and detection fixtures.
  r="$(new_repo j with-build)"; printf 'object A2\n' > "$r/modules/core/src/main/scala/A.scala"; at "$T0.500000000" "$r/modules/core/src/main/scala/A.scala"; marker "$r" "$T0.500000000"
  run "j. marker mtime == newest change mtime (ns-equal)" ALLOW "$r" "$sub"

  r="$(new_repo k with-build)"; printf 'object A2\n' > "$r/modules/core/src/main/scala/A.scala"; at "$T0.700000000" "$r/modules/core/src/main/scala/A.scala"; marker "$r" "$T0.300000000"
  run "k. change 0.4 s newer than marker within the same second" BLOCK "$r" "$sub"

  r="$(new_repo l with-build)"; printf 'object A2\n' > "$r/modules/core/src/main/scala/A.scala"; at "$T0.300000000" "$r/modules/core/src/main/scala/A.scala"; marker "$r" "$T0.700000000"
  run "l. marker 0.4 s newer than change within the same second" ALLOW "$r" "$sub"

  # Unstaged deletion (" D"); scala/ survives as the nearest ancestor, and its mtime is the
  # deletion time (set explicitly for determinism).
  r="$(new_repo m with-build)"; rm -- "$r/modules/core/src/main/scala/A.scala"; at $T0 "$r/modules/core/src/main/scala"; marker "$r" $((T0-10))
  run "m1. deleted .scala after marker (nearest ancestor mtime)" BLOCK "$r" "$sub"
  marker "$r" $((T0+10))
  run "m2. deleted .scala before marker (nearest ancestor mtime)" ALLOW "$r" "$sub"

  # Staged rename ("R  new\0old\0"): mv keeps the file's own old mtime; the origin's
  # nearest ancestor (scala/, whose entries changed) carries the rename time.
  r="$(new_repo m3 with-build)"; git -C "$r" mv modules/core/src/main/scala/A.scala modules/core/src/main/scala/B.scala; at $T0 "$r/modules/core/src/main/scala"; marker "$r" $((T0-10))
  run "m3. staged rename of .scala after marker (file mtime preserved)" BLOCK "$r" "$sub"

  r="$(new_repo n with-build)"; mkdir -p "$r/modules/core/src/main/scala/a b"; printf 'object S\n' > "$r/modules/core/src/main/scala/a b/S p.scala"; at $T0 "$r/modules/core/src/main/scala/a b/S p.scala"; marker "$r" $((T0-10))
  run "n. untracked .scala with spaces in path, stale marker" BLOCK "$r" "$sub"

  r="$(new_repo o with-build)"; mkdir -p "$r/project"; printf 'sbt.version=1.10.0\n' > "$r/project/build.properties"; at $T0 "$r/project/build.properties"; marker "$r" $((T0-10))
  run "o. untracked project/build.properties, stale marker" BLOCK "$r" "$main"

  r="$(new_repo p with-build)"; mkdir -p "$r/dependency-ledger"; printf 'lib.a/b=1.0.0\n' > "$r/dependency-ledger/versions.properties"; at $T0 "$r/dependency-ledger/versions.properties"; marker "$r" $((T0-10))
  run "p. dependency ledger changed, stale marker" BLOCK "$r" "$sub"

  r="$(new_repo q with-build)"; printf 'object A2\n' > "$r/modules/core/src/main/scala/A.scala"; at $T0 "$r/modules/core/src/main/scala/A.scala"; mkdir -p "$r/.claude/.last-test-run"; touch -d "@$((T0+10))" "$r/.claude/.last-test-run"
  run "q. marker path is a directory (not a regular file)" BLOCK "$r" "$sub"

  r="$(new_repo r with-build)"; printf 'object A2\n' > "$r/modules/core/src/main/scala/A.scala"; at $T0 "$r/modules/core/src/main/scala/A.scala"; marker "$r" $((T0-10))
  run "r. factory-engineer agent_type, stale marker (exempt)" ALLOW "$r" '{"hook_event_name":"SubagentStop","stop_hook_active":false,"agent_type":"factory-engineer","agent_id":"x"}'

  r="$(new_repo s with-build)"
  run "s. build.sbt, no uncommitted changes, no marker" ALLOW "$r" "$main"

  if (( bad )); then echo "RESULT: FAIL (${bad} of ${n} fixtures failed)"; return 1; fi
  echo "RESULT: PASS (${n} fixtures)"
}

if [[ "${1:-}" == "--self-test" ]]; then
  self_test
  exit $?
fi
gate
