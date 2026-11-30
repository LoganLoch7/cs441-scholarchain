#!/usr/bin/env bash
# fork-diag-01, revision 2 (2026-11-30; supersedes the scratchpad revision 1, sha256 c766b4d6...2dee,
# after the Codex review). HUMAN-RUN ONLY. Not executed by any agent.
#
# Purpose: a bounded diagnostic of the forked sbt test-JVM stall observed in full-check-08
# (log ends at a fourth "Picked up JAVA_TOOL_OPTIONS" line right after the hadoop fork finished).
# It runs ONE testOnly of ONE suite. It is NOT `sbt check`, never runs markTestRun and never
# touches .claude/.last-test-run. No source edits, commits, pushes, AWS or MCP.
#
# Usage: bash 26-fork-diag-01.sh [spark|er]          (default: spark)
#   spark: sparkAnalytics/testOnly scholarchain.spark.CommunitiesSuite
#   er:    entityResolution/testOnly scholarchain.entityresolution.resolve.RecordTypeAndProvisionalSuite
#
# Process model (what may be signalled):
#   * sbt runs under a LEADER: `setsid bash -c 'sbt ...; echo $? > rc; exec sleep 86400'`.
#     The leader starts a new session, so SID = PGID = leader pid. This is validated against
#     the caller's own session and process group BEFORE anything is signalled; if validation
#     fails, only the leader and its own descendants (by parent chain and start time) are stopped.
#   * The leader stays alive (as `sleep`) after sbt exits, so the session number cannot be
#     reused while the diagnostic runs. Only members of that session are signalled, members
#     first, the leader last. If the leader has unexpectedly gone, only pids this script recorded
#     (pid + kernel start time) are signalled. Nothing else on the host is ever signalled.
#   * Forked test JVMs inherit the session, so they are members.
#
# Deadline model:
#   * A separate WATCHDOG process enforces CAP seconds from launch independently of the main
#     loop: TERM to the session members, GRACE seconds, KILL, then the leader. It ignores
#     INT and HUP, so it still enforces the cap if the terminal is closed or the main loop
#     is stuck in a dump.
#   * Every diagnostic subprocess runs under `timeout -s TERM -k 3 <secs>`; no dump round
#     starts within DUMP_BUDGET seconds of the deadline.
#
# Outcomes (exit code): PASSED 0, FAILED 1 (suite or sbt failed), ERROR 2 (precondition or
# launch problem), FREEZE_CHANGED 3, SURVIVORS 4 (a diagnostic process outlived cleanup),
# NO_TESTS 5 (sbt exited 0 without running the suite), CAPPED 124, INTERRUPTED 130.
# Survivors (4) and freeze failure (3) take precedence over the run outcome.
#
# Residual limits: a SIGKILL of this script skips its own cleanup (the watchdog still enforces
# the cap; session id is in session.txt for manual `pkill -s <SID>`). Opaque work done by sbt
# itself (writes under modules/*/target) is not analysed.
set -uo pipefail
umask 077

R=<HOME>/projects/cs441-scholarchain-p9
W=<HOME>/scholarchain-recovery/p9-2026-11-29
M="$W/evidence/freeze-05/SHA256SUMS"
JDK=/usr/lib/jvm/java-17-openjdk-amd64
CAP=600          # hard deadline for the sbt session, seconds after launch (watchdog)
GRACE=20         # TERM -> KILL grace for session members
DUMP_AT=(45 120 300)   # dump rounds, seconds after a forked JVM is first seen
FINAL_AT=510     # last dump round before the deadline (only if still running)
DUMP_BUDGET=45   # no dump starts with less than this left before CAP
POLL=5

LEG="${1:-spark}"
case "$LEG" in
  spark) SUITE=scholarchain.spark.CommunitiesSuite; TASK="sparkAnalytics/testOnly $SUITE" ;;
  er)    SUITE=scholarchain.entityresolution.resolve.RecordTypeAndProvisionalSuite; TASK="entityResolution/testOnly $SUITE" ;;
  *)     echo "usage: $0 [spark|er]" >&2; exit 2 ;;
esac
E="$W/evidence/fork-diag-01-$LEG"

# ------------------------------------------------------------------ state
OUTCOME=ERROR; FINALIZED=0; EVIDENCE=0; LAUNCHED=0; SESSION_OK=0
SID=""; LEADER_START=""; WATCHDOG=""; T0=$(date +%s); SBT_RC=""
MY_SID=""; MY_PGID=""

b() { local s=$1; shift; timeout -s TERM -k 3 "$s" "$@"; }   # bounded subprocess
elapsed() { echo $(( $(date +%s) - T0 )); }
note() { [ "$EVIDENCE" = 1 ] && printf '%s %ss %s\n' "$(date -u +%FT%TZ)" "$(elapsed)" "$*" >> "$E/session.txt"; echo "$*"; }
die() { OUTCOME=ERROR; echo "STOP: $*" >&2; [ "$EVIDENCE" = 1 ] && note "STOP: $*"; exit 2; }

proc_start() {   # kernel start time (field 22) of $1, empty if gone
  local s; s=$(b 5 cat /proc/"$1"/stat 2>/dev/null) || return 1
  s=${s##*) }; set -- $s; echo "${20}"
}
proc_state() { local s; s=$(b 5 cat /proc/"$1"/stat 2>/dev/null) || return 1; s=${s##*) }; echo "${s%% *}"; }
proc_sid() { b 5 ps -o sid= -p "$1" 2>/dev/null | tr -d ' '; }
proc_pgid() { b 5 ps -o pgid= -p "$1" 2>/dev/null | tr -d ' '; }
leader_alive() {
  [ -n "$SID" ] && [ -n "$LEADER_START" ] || return 1
  [ "$(proc_start "$SID")" = "$LEADER_START" ] && [ "$(proc_state "$SID")" != Z ]
}
session_members() { leader_alive || return 0; b 5 ps -s "$SID" -o pid= 2>/dev/null | tr -d ' ' | grep -v "^${SID}\$"; }
is_member() { [ "$SESSION_OK" = 1 ] && leader_alive && [ "$(proc_sid "$1")" = "$SID" ]; }
role_of() {
  local a; a=$(b 5 cat /proc/"$1"/cmdline 2>/dev/null | tr '\0' ' ')
  case "$a" in
    *sbt.ForkMain*) echo fork ;;
    *xsbt.boot.Boot*|*sbt-launch*.jar*) echo launcher ;;
    *) echo other ;;
  esac
}
descendants() {   # $1 root pid -> root and every descendant by parent chain
  b 5 ps -e -o pid=,ppid= 2>/dev/null | awk -v root="$1" '
    {par[$1]=$2} END {in_[root]=1; c=1
      while (c) { c=0; for (p in par) if (!(p in in_) && (par[p] in in_)) { in_[p]=1; c=1 } }
      for (p in in_) print p }'
}

recorded_alive() {   # recorded pids that still exist with the same start time and are not zombies
  local p start out=""
  [ -s "$E/seen-pids.tsv" ] || return 0
  while read -r p start _; do
    [ -n "$p" ] || continue
    [ "$(proc_start "$p")" = "$start" ] && [ "$(proc_state "$p")" != Z ] && out="$out $p"
  done < "$E/seen-pids.tsv"
  echo $out
}

# Stop the diagnostic's own processes. Safe to call repeatedly and from the watchdog.
stop_session() {   # $1 caller label
  local who=$1 m p start live sig
  if [ "$SESSION_OK" = 1 ] && leader_alive; then
    m=$(session_members)
    if [ -n "$m" ]; then
      b 5 ps -s "$SID" -o pid,ppid,pgid,sid,etimes,stat,args > "$E/session-before-term-$who.txt" 2>&1
      note "$who: TERM to session $SID members: $(echo $m)"
      for p in $m; do kill -s TERM "$p" 2>/dev/null; done
      for _ in $(seq "$GRACE"); do [ -z "$(session_members)" ] && break; sleep 1; done
      m=$(session_members)
      if [ -n "$m" ]; then
        note "$who: KILL to remaining session $SID members: $(echo $m)"
        for p in $m; do kill -s KILL "$p" 2>/dev/null; done
        for _ in 1 2 3 4 5; do [ -z "$(session_members)" ] && break; sleep 1; done
      fi
    fi
    note "$who: stopping session leader $SID"
    kill -s TERM "$SID" 2>/dev/null; sleep 1
    leader_alive && kill -s KILL "$SID" 2>/dev/null
    return 0
  fi
  if [ "$SESSION_OK" = 1 ]; then
    # Leader gone unexpectedly: signal only pids recorded with their exact start time.
    [ -s "$E/seen-pids.tsv" ] || return 0
    for sig in TERM KILL; do
      live=$(recorded_alive)
      [ -z "$live" ] && return 0
      note "$who: leader $SID gone; $sig to recorded pids only: $live"
      for p in $live; do kill -s "$sig" "$p" 2>/dev/null; done
      if [ "$sig" = TERM ]; then
        for _ in $(seq "$GRACE"); do [ -z "$(recorded_alive)" ] && break; sleep 1; done
      fi
    done
    return 0
  fi
  if [ "$LAUNCHED" = 1 ] && [ -n "$SID" ]; then
    # Session NOT validated: stop only the launched child and its own descendants.
    if [ -z "$LEADER_START" ] || [ "$(proc_start "$SID")" != "$LEADER_START" ]; then
      note "$who: session not validated and launched pid $SID is gone or reused; nothing signalled"
      return 0
    fi
    note "$who: session not validated; stopping launched pid $SID and its descendants only"
    for sig in TERM KILL; do
      for p in $(descendants "$SID"); do
        start=$(proc_start "$p") || continue
        [ -n "$LEADER_START" ] && [ "$start" -ge "$LEADER_START" ] && kill -s "$sig" "$p" 2>/dev/null
      done
      [ "$sig" = TERM ] && sleep "$GRACE"
    done
  fi
}

watchdog() {
  trap - EXIT
  trap '' INT HUP
  trap 'kill "$wd_sleep" 2>/dev/null; exit 0' TERM
  sleep "$CAP" & wd_sleep=$!
  wait "$wd_sleep"
  : > "$E/capped.flag"
  note "watchdog: deadline ${CAP}s reached"
  stop_session watchdog
  : > "$E/watchdog-done.flag"
}

snapshot() {   # $1 role $2 pid $3 tag
  local role=$1 pid=$2 tag=$3 d rc now
  now=$(elapsed)
  if [ -e "$E/capped.flag" ] || [ $(( CAP - now )) -lt "$DUMP_BUDGET" ]; then
    echo "$now $role $pid $tag skipped (deadline)" >> "$E/dumps/skipped.txt"; return 0
  fi
  is_member "$pid" || { echo "$now $role $pid $tag skipped (not a session member)" >> "$E/dumps/skipped.txt"; return 0; }
  d="$E/dumps/$(printf '%04d' "$now")-$tag-$role-$pid"
  mkdir -p "$d"
  {
    echo "utc $(date -u +%FT%TZ) elapsed ${now}s role $role pid $pid tag $tag"
    echo "exe $(b 5 readlink -f /proc/"$pid"/exe 2>&1)"
    b 5 cat /proc/"$pid"/status 2>&1 | grep -E '^(State|Threads|VmRSS|VmHWM)'
    echo "wchan $(b 5 cat /proc/"$pid"/wchan 2>&1)"
  } > "$d/proc.txt"
  # Native per-thread view (works even if the JVM cannot answer an attach request).
  b 15 bash -c 'for t in /proc/"$1"/task/*; do
      s=$(cat "$t/stat" 2>/dev/null); s=${s##*) }
      printf "%s\t%s\t%s\t%s\n" "${t##*/}" "$(cat "$t/comm" 2>/dev/null)" "${s%% *}" "$(cat "$t/wchan" 2>/dev/null)"
    done' _ "$pid" > "$d/tasks.tsv" 2>&1
  b 10 ss -tanpe 2>/dev/null | grep -F "pid=$pid," > "$d/sockets.txt"
  b 10 ss -xanp 2>/dev/null | grep -F "pid=$pid," > "$d/unix-sockets.txt"
  if [ ! -e "$E/dumps/cmdline-$pid.txt" ]; then
    b 5 cat /proc/"$pid"/cmdline 2>/dev/null | tr '\0' '\n' > "$E/dumps/cmdline-$pid.txt"
    b 30 env -u JAVA_TOOL_OPTIONS -u JDK_JAVA_OPTIONS -u _JAVA_OPTIONS "$JDK/bin/jcmd" "$pid" VM.flags > "$E/dumps/vm-flags-$pid.txt" 2>&1
  fi
  b 30 env -u JAVA_TOOL_OPTIONS -u JDK_JAVA_OPTIONS -u _JAVA_OPTIONS "$JDK/bin/jcmd" "$pid" Thread.print -l > "$d/threads.txt" 2>&1
  rc=$?
  echo "jcmd Thread.print rc=$rc" >> "$d/proc.txt"
  if [ "$rc" -ne 0 ] && is_member "$pid"; then
    # Fallback: HotSpot prints the dump on the JVM's own stdout, which is sbt.log here.
    kill -s QUIT "$pid" 2>/dev/null && echo "SIGQUIT sent at $(elapsed)s (dump goes to sbt.log)" >> "$d/proc.txt"
  fi
}

verify_freeze() {
  b 300 bash -c 'cd "$1" || exit 2
    sha256sum -c --strict --quiet "$2" || exit 1
    diff <(cut -c67- "$2" | LC_ALL=C sort) <(git status --porcelain=v1 --untracked-files=all | cut -c4- | LC_ALL=C sort)' _ "$R" "$M"
}

finalize() {
  local code
  [ "$FINALIZED" = 1 ] && return
  FINALIZED=1
  trap '' INT TERM HUP
  # 1. Watchdog: if it fired, let it finish its bounded stop; then end it.
  if [ -n "$WATCHDOG" ]; then
    if [ -e "$E/capped.flag" ]; then
      for _ in $(seq $(( GRACE + 40 ))); do [ -e "$E/watchdog-done.flag" ] && break; kill -0 "$WATCHDOG" 2>/dev/null || break; sleep 1; done
    fi
    kill -s TERM "$WATCHDOG" 2>/dev/null; sleep 1; kill -s KILL "$WATCHDOG" 2>/dev/null
  fi
  # 2. Stop this diagnostic's own processes (idempotent).
  [ "$LAUNCHED" = 1 ] && stop_session finalize
  # Reap the leader (our own background child) so a zombie is not mistaken for a survivor.
  if [ "$LAUNCHED" = 1 ] && [ -n "$SID" ]; then
    for _ in 1 2 3 4 5; do
      st=$(proc_state "$SID") || break
      [ "$st" = Z ] && { wait "$SID" 2>/dev/null; break; }
      sleep 1
    done
  fi
  [ -e "$E/capped.flag" ] && [ "$OUTCOME" != INTERRUPTED ] && OUTCOME=CAPPED
  [ "$EVIDENCE" = 1 ] || { echo "outcome $OUTCOME (no evidence directory)"; exit 2; }
  # 3. Survivor check (non-zombie): our session, our recorded pids; any sbt JVM on the host is
  #    reported but never signalled.
  local ours="" p
  if [ "$LAUNCHED" = 1 ]; then
    if [ -n "$SID" ]; then
      for p in $(b 5 ps -s "$SID" -o pid= 2>/dev/null); do
        [ "$(proc_state "$p")" != Z ] && ours="$ours $p"
      done
    fi
    ours="$ours $(recorded_alive)"
  fi
  ours=$(echo $ours | tr ' ' '\n' | sort -u | tr '\n' ' ')
  printf '%s\n' "${ours:-none}" > "$E/survivors-own.txt"
  b 5 pgrep -af 'sbt.ForkMain|xsbt.boot.Boot|sbt-launch' > "$E/sbt-jvms-on-host-after.txt" 2>&1
  [ -s "$E/sbt-exit-code.txt" ] && SBT_RC=$(cat "$E/sbt-exit-code.txt")
  printf '%s\n' "${SBT_RC:-none}" > "$E/sbt-exit-code-final.txt"
  date -u +%FT%TZ > "$E/end-utc.txt"
  { b 5 stat -c '%n %s %Y' "$R/.claude/.last-test-run" 2>&1 || true; } > "$E/marker-after.txt"
  local fv=0
  verify_freeze > "$E/freeze-verify-after.txt" 2>&1 || fv=$?
  printf '%s\n' "$fv" > "$E/freeze-verify-after-exit-code.txt"
  case "$OUTCOME" in
    PASSED) code=0 ;; FAILED) code=1 ;; NO_TESTS) code=5 ;; CAPPED) code=124 ;;
    INTERRUPTED) code=130 ;; *) code=2 ;;
  esac
  [ "$fv" -ne 0 ] && { OUTCOME="$OUTCOME+FREEZE_CHANGED"; code=3; }
  [ -n "${ours// /}" ] && { OUTCOME="$OUTCOME+SURVIVORS"; code=4; }
  printf '%s\n' "$OUTCOME" > "$E/outcome.txt"
  printf '%s\n' "$code" > "$E/exit-code.txt"
  (cd "$E" && find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum > SHA256SUMS)
  chmod -R a-w "$E"
  echo "OUTCOME $OUTCOME; script exit $code; sbt exit ${SBT_RC:-none}; freeze-verify exit $fv"
  echo "own processes after cleanup: ${ours:-none}"
  echo "sbt JVMs on host after cleanup (not signalled unless listed above):"; cat "$E/sbt-jvms-on-host-after.txt"
  echo "evidence: $E"
  tail -n 15 "$E/sbt.log" 2>/dev/null
  exit "$code"
}
on_signal() { OUTCOME=INTERRUPTED; note "interrupted by signal"; exit 130; }
trap finalize EXIT
trap on_signal INT TERM HUP

# ------------------------------------------------------------------ preconditions (as runner 08)
cd "$R" || die "cannot cd $R"
printf '%s  %s\n' \
  883d68e110159cace809dcb973d8789536c3716001d3f422efc6ea68e82cdfd6 "$M" \
  57641f8448d9669fa2662d82be2be5afc56731494cf54f3bf5540b60a67d0b21 "$W/backups/freeze-05-bundle.json" \
  | b 60 sha256sum -c --strict - || die 'freeze manifest or bundle hash differs'
[ "$(b 30 git rev-parse HEAD)" = 5a92f1e7339b09857bfb014d239db8ba8ae34fea ] || die 'HEAD moved'
[ "$(b 30 git branch --show-current)" = p9-on-p8-provisional ] || die 'branch changed'
b 60 git diff --cached --quiet || die 'index is not empty'
verify_freeze || die 'tree differs from FREEZE-05'
# The lock fd is inherited by sbt, its forks and the watchdog on purpose: a survivor keeps
# holding it, so no later run can start beside it.
exec 9>"$W/locks/sbt.lock"
flock -n 9 || die 'another job holds the test lock'
if b 5 pgrep -f '[s]bt-launch|[s]bt.ForkMain|[x]sbt.boot.Boot' >/dev/null; then
  die 'an sbt JVM already exists; inspect it before starting another'
fi
[ ! -e "$E" ] && [ ! -L "$E" ] || die "$E already exists; do not overwrite"
[ -x "$JDK/bin/jcmd" ] || die "no $JDK/bin/jcmd"
command -v setsid >/dev/null && command -v timeout >/dev/null && command -v flock >/dev/null || die 'setsid, timeout or flock missing'
mkdir "$E" "$E/dumps" || die "cannot create $E"
EVIDENCE=1
cp -- "$0" "$E/runner.sh"
{ b 5 stat -c '%n %s %Y' "$R/.claude/.last-test-run" 2>&1 || true; } > "$E/marker-before.txt"
MY_SID=$(proc_sid $$); MY_PGID=$(proc_pgid $$)
note "caller pid $$ sid $MY_SID pgid $MY_PGID; leg $LEG; task $TASK"

# ------------------------------------------------------------------ host context (bounded)
# PROPOSED HUMAN-RUN resolver timings. An agent attempt at similar lookups was BLOCKED by
# .claude/hooks/guard-dangerous.sh on 2026-11-30 ("unbalanced $( ... ) command substitution").
# That block stands; this human-run script is not a way for any agent session to retry it.
{
  echo "date-utc $(date -u +%FT%TZ)"; uname -a; nproc; b 5 free -m; uptime
  echo "--- java"; b 30 env -u JAVA_TOOL_OPTIONS "$JDK/bin/java" -version 2>&1
  echo "--- sbt script"; command -v sbt; b 5 readlink -f "$(command -v sbt)"
  echo "--- hostname"; hostname
  echo "--- nsswitch"; grep -E '^hosts' /etc/nsswitch.conf
  echo "--- resolver lookups (each bounded at 15 s)"
  for q in 'ahostsv4 <USER>' 'ahosts <USER>' 'hosts <USER>' 'ahostsv4 localhost' 'hosts 127.0.1.1' 'hosts <IP>'; do
    t0=$(date +%s%N)
    # shellcheck disable=SC2086
    out=$(b 15 getent $q 2>&1 | head -4 | tr '\n' ';'); rc=$?
    t1=$(date +%s%N)
    echo "getent $q rc=$rc ms=$(( (t1 - t0) / 1000000 )) :: $out"
  done
  echo "--- lo IPv4"; b 5 ip -4 addr show lo 2>&1
} > "$E/host-context.txt" 2>&1

# ------------------------------------------------------------------ environment (as check 08)
XDG_RUNTIME_DIR="$(mktemp -d /tmp/p9-sbt-runtime-XXXXXXXX)" || die 'mktemp failed'
export XDG_RUNTIME_DIR
chmod 700 "$XDG_RUNTIME_DIR"
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:+$JAVA_TOOL_OPTIONS }-Djava.net.preferIPv4Stack=true"
printf 'sbt -batch "%s"; leg %s; JAVA_TOOL_OPTIONS=%s; XDG_RUNTIME_DIR=%s; watchdog cap %ss, TERM, %ss grace, KILL; dumps at fork+%s s and %ss; every diagnostic subprocess bounded by timeout -k 3\n' \
  "$TASK" "$LEG" "$JAVA_TOOL_OPTIONS" "$XDG_RUNTIME_DIR" "$CAP" "$GRACE" "${DUMP_AT[*]}" "$FINAL_AT" > "$E/invocation.txt"

# ------------------------------------------------------------------ launch in a new session
date -u +%FT%TZ > "$E/start-utc.txt"
T0=$(date +%s)
setsid bash -c 'sbt -batch "$1" > "$2" 2>&1 < /dev/null; echo $? > "$3"; exec sleep 86400' \
  _ "$TASK" "$E/sbt.log" "$E/sbt-exit-code.txt" &
SID=$!
LAUNCHED=1
LEADER_START=$(proc_start "$SID")
for _ in $(seq 50); do
  [ "$(proc_sid "$SID")" = "$SID" ] && [ "$(proc_pgid "$SID")" = "$SID" ] && break
  sleep 0.1
done
s_sid=$(proc_sid "$SID"); s_pgid=$(proc_pgid "$SID")
note "launched leader $SID start $LEADER_START sid ${s_sid:-?} pgid ${s_pgid:-?}"
if [ -n "$LEADER_START" ] && [ "$s_sid" = "$SID" ] && [ "$s_pgid" = "$SID" ] \
   && [ -n "$MY_SID" ] && [ "$SID" != "$MY_SID" ] && [ -n "$MY_PGID" ] && [ "$SID" != "$MY_PGID" ]; then
  SESSION_OK=1
  note "session $SID validated as separate from caller session $MY_SID and group $MY_PGID"
else
  die "launched process $SID is not a separate session/group (sid ${s_sid:-?}, pgid ${s_pgid:-?}, caller sid $MY_SID pgid $MY_PGID)"
fi
printf '%s\t%s\t%s\n' "$SID" "$LEADER_START" leader > "$E/seen-pids.tsv"
watchdog & WATCHDOG=$!
note "watchdog $WATCHDOG enforces ${CAP}s"
echo "fork-diag-01 ($LEG) running; evidence $E; at most about $((CAP + GRACE + 90)) s"

# ------------------------------------------------------------------ monitor
declare -A FIRST=() DONE=()
LAUNCHER=""
printf 'elapsed_s\tlog_bytes\tmembers\n' > "$E/progress.tsv"
while [ ! -e "$E/sbt-exit-code.txt" ] && [ ! -e "$E/capped.flag" ] && leader_alive; do
  now=$(elapsed)
  members=$(session_members)
  for p in $members; do
    [ -n "${FIRST[$p]:-}" ] && continue
    r=$(role_of "$p"); [ "$r" = other ] && continue
    FIRST[$p]=$now
    printf '%s\t%s\t%s\t%s\n' "$p" "$(proc_start "$p")" "$r" "$now" >> "$E/seen-pids.tsv"
    note "$r $p first seen"
    [ "$r" = launcher ] && [ -z "$LAUNCHER" ] && LAUNCHER=$p
  done
  forks=()
  for p in "${!FIRST[@]}"; do [ "$p" != "$LAUNCHER" ] && forks+=("$p"); done
  for f in "${forks[@]}"; do
    for at in "${DUMP_AT[@]}"; do
      if [ -z "${DONE[$f@$at]:-}" ] && [ "$now" -ge $(( FIRST[$f] + at )) ]; then
        DONE[$f@$at]=1
        snapshot fork "$f" "f+$at"
        [ -n "$LAUNCHER" ] && snapshot launcher "$LAUNCHER" "f+$at"
      fi
    done
  done
  if [ "${#forks[@]}" -eq 0 ] && [ -n "$LAUNCHER" ]; then
    for at in 120 300; do
      if [ -z "${DONE[L@$at]:-}" ] && [ "$now" -ge "$at" ]; then DONE[L@$at]=1; snapshot launcher "$LAUNCHER" "nofork+$at"; fi
    done
  fi
  if [ -z "${DONE[final]:-}" ] && [ "$now" -ge "$FINAL_AT" ]; then
    DONE[final]=1
    for p in $(session_members); do
      r=$(role_of "$p"); [ "$r" = other ] || snapshot "$r" "$p" final
    done
  fi
  printf '%s\t%s\t%s\n' "$now" "$(b 5 stat -c %s "$E/sbt.log" 2>/dev/null)" "$(echo $members)" >> "$E/progress.tsv"
  sleep "$POLL"
done

# ------------------------------------------------------------------ classify
if [ -e "$E/capped.flag" ]; then
  OUTCOME=CAPPED
elif [ -s "$E/sbt-exit-code.txt" ]; then
  SBT_RC=$(cat "$E/sbt-exit-code.txt")
  if [ "$SBT_RC" = 0 ]; then
    clean=$(sed 's/\x1b\[[0-9;]*m//g' "$E/sbt.log")
    if grep -Eq "^Test run ${SUITE//./\\.} finished: 0 failed, [0-9]+ ignored, [1-9][0-9]* total" <<<"$clean" \
       && grep -Eq 'Passed: Total [1-9][0-9]*, Failed 0, Errors 0' <<<"$clean"; then
      OUTCOME=PASSED
    else
      OUTCOME=NO_TESTS
    fi
  else
    OUTCOME=FAILED
  fi
else
  OUTCOME=ERROR
  note "session leader ended without an sbt exit code"
fi
note "classified $OUTCOME (sbt exit ${SBT_RC:-none})"
exit 0   # finalize (EXIT trap) stops own processes, records evidence and sets the real exit code
