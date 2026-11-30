#!/usr/bin/env bash
# Human-run recovery check; no source edits, commits, pushes or cloud commands.
set -euo pipefail
umask 077
R=<HOME>/projects/cs441-scholarchain-p9
W=<HOME>/scholarchain-recovery/p9-2026-11-29
M="$W/evidence/freeze-05/SHA256SUMS"
E="$W/evidence/full-check-08"
P=<HOME>/scholarchain-evidence/p9-java-ipv4-probe-kEaTBNNH
die() { echo "STOP: $*" >&2; exit 1; }
cd "$R"
printf '%s  %s\n' \
  883d68e110159cace809dcb973d8789536c3716001d3f422efc6ea68e82cdfd6 "$M" \
  57641f8448d9669fa2662d82be2be5afc56731494cf54f3bf5540b60a67d0b21 "$W/backups/freeze-05-bundle.json" \
  802e58dff86daa3a28641c4fdd4d5721b07aac7a5844138fa38f70546068f957 "$P/LoopbackProbe.class" | sha256sum -c --strict -
[ "$(cat "$W/evidence/full-check-06/exit-code.txt")" = 143 ] || die 'check 06 status differs'
[ "$(git rev-parse HEAD)" = 5a92f1e7339b09857bfb014d239db8ba8ae34fea ] || die 'HEAD moved'
[ "$(git branch --show-current)" = p9-on-p8-provisional ] || die 'branch changed'
git diff --cached --quiet || die 'index is not empty'
verify() {
  sha256sum -c --strict --quiet "$M" || return 1
  diff <(cut -c67- "$M" | LC_ALL=C sort) <(git status --porcelain=v1 --untracked-files=all | cut -c4- | LC_ALL=C sort)
}
verify || die 'tree differs from FREEZE-05'
exec 9>"$W/locks/sbt.lock"
flock -n 9 || die 'another job holds the test lock'
if pgrep -f '[s]bt-launch|[s]bt.ForkMain|[x]sbt.boot.Boot' >/dev/null; then
  die 'an sbt JVM already exists; inspect it before starting another'
fi
[ ! -e "$E" ] && [ ! -L "$E" ] || die 'check 08 evidence already exists; do not overwrite or rerun'
mkdir "$E"
export XDG_RUNTIME_DIR="$(mktemp -d /tmp/p9-sbt-runtime-XXXXXXXX)"
chmod 700 "$XDG_RUNTIME_DIR"
printf '%s\n' "$XDG_RUNTIME_DIR" > "$E/runtime-directory.txt"
cp -- "$0" "$E/runner.sh"
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:+$JAVA_TOOL_OPTIONS }-Djava.net.preferIPv4Stack=true"
date -u +%FT%TZ > "$E/start-utc.txt"
printf '%s\n' 'sbt -batch clean check; JAVA_TOOL_OPTIONS adds -Djava.net.preferIPv4Stack=true; timeout 10800 seconds, TERM then KILL after 30 seconds; no automatic retry' > "$E/invocation.txt"
rc=0
timeout --signal=TERM --kill-after=3s 15s /usr/lib/jvm/java-17-openjdk-amd64/bin/java -cp "$P" LoopbackProbe > "$E/startup-probe.log" 2>&1 || rc=$?
printf '%s\n' "$rc" > "$E/startup-probe-exit-code.txt"
cat "$E/startup-probe.log"
[ "$rc" -eq 0 ] && grep -qx PROBE_PASS "$E/startup-probe.log" || die 'inherited IPv4 startup probe failed; no sbt launched'
echo 'Checking sbt startup with the private runtime directory (at most 3 minutes).'
rc=0
timeout --signal=TERM --kill-after=15s 180s sbt -batch 'show sbtVersion' > "$E/sbt-startup.log" 2>&1 || rc=$?
printf '%s\n' "$rc" > "$E/sbt-startup-exit-code.txt"
tail -n 15 "$E/sbt-startup.log"
[ "$rc" -eq 0 ] || die 'sbt startup failed; no full check launched'
verify || die 'source changed during startup; no full check launched'
echo FREEZE-05-UNCHANGED > "$E/freeze-verify-before.txt"
echo "CHECK 08 STARTING. Evidence: $E"
echo "Keep this terminal open. Log: $E/sbt-clean-check.log"
echo 'One run, at most 3 hours plus termination grace. Keep the candidate unchanged.'
rc=0
timeout --signal=TERM --kill-after=30s 10800s sbt -batch clean check > "$E/sbt-clean-check.log" 2>&1 || rc=$?
printf '%s\n' "$rc" > "$E/exit-code.txt"
date -u +%FT%TZ > "$E/end-utc.txt"
verified=0
verify > "$E/freeze-verify-after.txt" 2>&1 || verified=$?
printf '%s\n' "$verified" > "$E/freeze-verify-after-exit-code.txt"
(cd "$E"; sha256sum -- *.txt *.log runner.sh > SHA256SUMS; sha256sum -c --strict SHA256SUMS)
tail -n 35 "$E/sbt-clean-check.log"
printf '\nCheck 07 exit: %s; frozen-tree verification exit: %s\nEvidence: %s\n' "$rc" "$verified" "$E"
[ "$verified" -eq 0 ] || die 'source verification failed; do not claim a pass'
exit "$rc"
