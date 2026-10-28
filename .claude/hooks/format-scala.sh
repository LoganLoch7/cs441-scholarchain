#!/usr/bin/env bash
# format-scala.sh - ScholarChain PostToolUse formatter for Scala/sbt writes.
# Owner: factory-engineer. Lifetime: timeless. Status: PENDING human ratification.
#
# Registered for: Write, Edit, MultiEdit.
# Formats only the file just written, and only when ALL of these hold:
#   * the file ends in .scala, .sbt or .sc and exists
#   * the repository has a .scalafmt.conf (owned by build-engineer)
#   * a `scalafmt` binary is on PATH
# Otherwise it is a silent no-op. It never blocks (always exits 0): formatting
# drift is caught authoritatively by `sbt check`.
set -euo pipefail

command -v jq >/dev/null 2>&1 || exit 0
input="$(cat || true)"
path="$(printf '%s' "$input" | jq -r '.tool_input.file_path // empty' 2>/dev/null || true)"
[[ -z "$path" ]] && exit 0

case "$path" in
  *.scala|*.sbt|*.sc) ;;
  *) exit 0 ;;
esac

proj="${CLAUDE_PROJECT_DIR:-}"
[[ -z "$proj" ]] && proj="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
[[ "$path" == /* ]] || path="${proj}/${path}"

[[ -f "$path" ]] || exit 0
[[ -f "${proj}/.scalafmt.conf" ]] || exit 0
command -v scalafmt >/dev/null 2>&1 || exit 0

if ! scalafmt --non-interactive --quiet --config "${proj}/.scalafmt.conf" "$path" >/dev/null 2>&1; then
  printf 'format-scala.sh: scalafmt could not format %s (non-blocking; sbt check is authoritative).\n' "$path" >&2
fi
exit 0
