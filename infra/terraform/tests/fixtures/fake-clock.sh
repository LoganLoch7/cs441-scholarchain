#!/usr/bin/env bash
# FAKE CLOCK for run-bounded-pipeline-cost-test.sh. The harness copies this file twice, to
# <tmp>/clockbin/date and <tmp>/clockbin/sleep, first on PATH. It dispatches on its own name.
#
# Testability seam WITHOUT any change to scripts/run-bounded-pipeline.sh: the script reaches the
# clock only through the `date` and `sleep` commands on PATH (`date +%s`, `date -u +<format>`,
# `sleep <integer seconds>`). With this shim first on PATH:
#   date   runs the REAL date at the fake time: "$MOCK_REAL_DATE" -d @<fake-epoch> "$@"
#   sleep  sleeps for NO real time; it adds its integer argument to the fake epoch
# Without the shim (production) the real date/sleep run, so production behaviour is untouched.
#
# Environment (set by the harness):
#   MOCK_CLOCK        file holding the fake epoch (one integer line)
#   MOCK_REAL_DATE    absolute path of the real GNU date
#   MOCK_CLOCK_LIMIT  optional fake epoch limit: a sleep that moves the clock past it still
#                     advances the clock (so deadline loops in the script's EXIT trap terminate)
#                     but exits 99. This turns a regression into a fast failure instead of an
#                     endless loop; the harness then sees the wrong exit/cancel evidence.

set -euo pipefail
: "${MOCK_CLOCK:?MOCK_CLOCK not set}"
now="$(head -n 1 -- "$MOCK_CLOCK")"
[[ "$now" =~ ^[0-9]+$ ]] || {
  echo "fake clock: bad epoch in $MOCK_CLOCK" >&2
  exit 98
}

case "$(basename -- "$0")" in
  date)
    : "${MOCK_REAL_DATE:?MOCK_REAL_DATE not set}"
    exec "$MOCK_REAL_DATE" -d "@$now" "$@"
    ;;
  sleep)
    (($# == 1)) && [[ "$1" =~ ^[0-9]+$ ]] || {
      echo "fake sleep: only one integer-seconds argument is supported (got: $*)" >&2
      exit 98
    }
    next=$((now + $1))
    printf '%s\n' "$next" >"$MOCK_CLOCK.tmp.$$"
    mv -- "$MOCK_CLOCK.tmp.$$" "$MOCK_CLOCK"
    if [[ -n "${MOCK_CLOCK_LIMIT:-}" ]] && ((next > MOCK_CLOCK_LIMIT)); then
      echo "fake sleep: fake clock passed MOCK_CLOCK_LIMIT ($MOCK_CLOCK_LIMIT)" >&2
      exit 99
    fi
    ;;
  *)
    echo "fake clock: must be invoked as date or sleep" >&2
    exit 98
    ;;
esac
