#!/usr/bin/env bash
# enforce-write-scope.sh - ScholarChain PreToolUse path fence and the single
# authoritative one-writer ownership map.
# Owner: factory-engineer. Lifetime: timeless. Status: PENDING human ratification.
#
# Registered in .claude/settings.json for: Write, Edit, MultiEdit, NotebookEdit,
# Read, Grep, Glob. guard-dangerous.sh layer B calls --check-owner /
# --check-owner-tree for every resolved in-repository Bash write target of a
# subagent, so Bash writes and Write/Edit share this one map (no second matrix).
#
# Usage:
#   enforce-write-scope.sh                 hook mode (PreToolUse JSON on stdin)
#                                          exit 0 = no objection, exit 2 = block
#   enforce-write-scope.sh --list-globs    print "<agent><TAB><glob>" for every enforced
#                                          write glob, and "<agent><TAB>!<glob>" for
#                                          exclusions (used by the one-writer audit)
#   enforce-write-scope.sh --owners P...   print "<path><TAB><owners>" for each
#                                          repo-relative path P (glob ownership only)
#   enforce-write-scope.sh --check-owner AGENT P...
#                                          ownership decision for Bash write targets:
#                                          prints "<path><TAB>OWNED" or
#                                          "<path><TAB>DENIED: <reason>"; exit 0 only if
#                                          AGENT owns every repo-relative path P
#   enforce-write-scope.sh --check-owner-tree AGENT P...
#                                          as --check-owner, for a target that may be a
#                                          directory (recursive delete, move, extraction,
#                                          git restore/checkout pathspecs, existing
#                                          directories): AGENT must own P (or P/<child>)
#                                          AND no other agent's glob and none of AGENT's
#                                          exclusions may lie inside P. P = "." is never
#                                          owned.
#   enforce-write-scope.sh --check-owner-shallow AGENT P...
#                                          (revision 7) as --check-owner-tree, but with the
#                                          shallow fence: the operation affects only P itself
#   enforce-write-scope.sh --check-fenced plain|shallow|tree|import P...
#                                          agent-independent fence decision for every session
#                                          (fenced_reason): plain = P itself, shallow = P plus
#                                          the revision-5 spans, tree = its subtree (revision 7:
#                                          every path beneath modules/ is fenced), import = P
#                                          receives an uninspected tree;
#                                          P repo-relative or absolute (abs_rels forms);
#                                          "<P><TAB>OK|FENCED: <reason>", exit 1 if fenced
#   enforce-write-scope.sh --check-ledger FILE|-   read-only ledger validation (LEDGER_PY)
#   enforce-write-scope.sh --ledger-grammar        print the key and value regexes
#   enforce-write-scope.sh --self-test     run the embedded fixtures; exit 1 on any FAIL
#
# Agent-independent fences (revision 5, RATIFIED, commit 2f96d49, 2026-11-03;
# docs/agents.md section 3): module-local build code (modules/**/*.sbt,
# modules/<module>/project/**) has no owner; dependency-ledger/versions.properties is
# replaced only by a full-file Write of dependency-updater whose content passes
# LEDGER_PY; tree/import operations spanning either are fenced. Revision 7 (PROPOSED -
# PENDING human ratification, NARROWING): tree/import operations anywhere beneath modules/
# are fenced, and the shallow mode keeps the revision-5 spans for single-path operations.
#
# Rules (hook mode):
#   * All tools: block secret paths (.env*, keys, credential stores, tfstate).
#   * Write tools, everyone: block .claude/settings.local.json and ~/.claude/** (human-only).
#   * Write tools, everyone: block .claude/.last-test-run. It is a generated runtime/test
#     marker (not a constitutional file) that only the ratified sbt markTestRun/check
#     task may produce after successful tests. That task is an opaque program, not an
#     agent tool call. The carve-out grants no other .claude/** authority.
#   * Write tools: controlled files (CLAUDE.md, docs/agents.md, .mcp.json,
#     .claude/settings.json, .claude/agents/*, .claude/hooks/*, .claude/commands/*)
#     only for agent_type == factory-engineer. Other .claude/** paths: human-only.
#   * Write tools: docs/agent-runs/** is human-owned evidence. Blocked for every
#     subagent (agent_type or agent_id present). The main session (orchestrator) is
#     not blocked there.
#   * Write tools inside a subagent: the repo-relative target must match one of that
#     agent's write globs and none of its exclusions (globs below = docs/agents.md
#     section 3, "proposed Phase 1 constitutional ownership, PENDING human
#     ratification"). Outside the repository only scratch (TMPDIR, /tmp) is writable.
#   * deploy-engineer is create-only (Write tool, target must not already exist), so
#     release records and deployment reports are append-only.
#   * Unknown subagent types (including built-ins such as general-purpose), and
#     subagents with agent_id but no agent_type, are denied all writes (fail-closed).
#
# agent_type / agent_id (UNVERIFIED at runtime): Claude Code 2.1.311 documents
# agent_id as present only inside subagents, and agent_type as present inside
# subagents or on the main thread of a `claude --agent <name>` session. This is
# documentation in the installed binary, not an observed stdin capture.
#   * no agent_type and no agent_id -> main session: secret, human-only and
#     controlled-file rules apply; per-agent globs do not.
#   * If Claude Code omitted both fields inside subagents, subagents would be treated
#     as the main session: the agent-independent rules above still hold (secrets,
#     human-only, controlled files - fail-closed even for factory-engineer), but the
#     per-agent globs and the docs/agent-runs subagent block would not apply. The
#     agent definitions restate each scope so the instruction layer remains.
#   * A session started with `claude --agent <name>` runs the main thread as <name>
#     (agent_type without agent_id) and is fenced as that agent.
set -euo pipefail

SELF="${BASH_SOURCE[0]}"

block() {
  printf 'BLOCKED by .claude/hooks/enforce-write-scope.sh: %s\n' "$1" >&2
  printf 'Do not work around this. Return the task to the orchestrator for routing to the owning agent (docs/agents.md).\n' >&2
  exit 2
}

AGENTS=(factory-engineer build-engineer domain-engineer dataset-engineer hadoop-engineer
  entity-resolution-engineer spark-engineer storage-engineer rag-engineer service-engineer
  test-engineer code-reviewer infra-engineer deploy-engineer experiment-engineer
  documentation-engineer incident-responder dependency-updater)

# Proposed Phase 1 constitutional ownership (human-specified 2026-10-27, final semantic
# repairs 2026-10-27), PENDING human ratification. `**` = any depth, `*` = within one
# path segment. This is the ONLY ownership map; guard-dangerous.sh reuses it.
globs_for() {
  case "$1" in
    factory-engineer)           printf '%s\n' 'CLAUDE.md' 'docs/agents.md' '.claude/agents/*' '.claude/hooks/*' '.claude/commands/*' '.claude/settings.json' '.mcp.json' ;;
    build-engineer)             printf '%s\n' 'build.sbt' 'project/**' '.scalafmt.conf' '.gitignore' 'compose*.yml' 'compose*.yaml' 'docker-compose*.yml' 'docker-compose*.yaml' ;;
    domain-engineer)            printf '%s\n' 'modules/core/**' ;;
    dataset-engineer)           printf '%s\n' 'datasets/**' ;;
    hadoop-engineer)            printf '%s\n' 'modules/hadoop/**' ;;
    entity-resolution-engineer) printf '%s\n' 'modules/entity-resolution/**' ;;
    spark-engineer)             printf '%s\n' 'modules/spark/**' ;;
    storage-engineer)           printf '%s\n' 'modules/storage/**' ;;
    rag-engineer)               printf '%s\n' 'modules/rag/**' ;;
    service-engineer)           printf '%s\n' 'modules/services/**' ;;
    test-engineer)              printf '%s\n' 'tests/**' ;;
    infra-engineer)             printf '%s\n' 'infra/terraform/**' 'scripts/check.sh' 'scripts/package.sh' 'scripts/plan.sh' 'scripts/deploy.sh' 'scripts/smoke-test.sh' 'scripts/run-bounded-pipeline.sh' 'scripts/run-experiment.sh' 'scripts/archive-evidence.sh' 'scripts/cleanup.sh' 'scripts/rollback.sh' '.github/workflows/**' ;;
    deploy-engineer)            printf '%s\n' 'reports/deployments/**' 'reports/releases/**' ;;
    experiment-engineer)        printf '%s\n' 'experiments/**' 'load-tests/**' ;;
    documentation-engineer)     printf '%s\n' 'README.md' 'docs/**' 'reports/final-report.md' ;;
    incident-responder)         printf '%s\n' 'docs/incidents/**' ;;
    dependency-updater)         printf '%s\n' 'dependency-ledger/versions.properties' 'reports/dependency-updates/**' ;;
    code-reviewer)              : ;;
    *) return 1 ;;
  esac
}

excludes_for() {
  case "$1" in
    documentation-engineer) printf '%s\n' 'docs/agents.md' 'docs/agent-runs/**' 'docs/incidents/**' ;;
    *) : ;;
  esac
}

glob_re() { # ** -> any depth, * -> one path segment; result in REPLY (no subshell)
  local s="$1"
  s="${s//./\\.}"
  s="${s//\*\*/@@}"
  s="${s//\*/[^/]*}"
  s="${s//@@/.*}"
  REPLY="^${s}\$"
}

matches_any() { # $1 = rel path, stdin = globs
  local g
  while IFS= read -r g; do
    [[ -z "$g" ]] && continue
    glob_re "$g"
    if [[ "$1" =~ $REPLY ]]; then return 0; fi
  done
  return 1
}

owns() { # $1 = agent, $2 = rel path
  is_build_code "$2" && return 1   # module-local build code has no owner
  globs_for "$1" | matches_any "$2" || return 1
  excludes_for "$1" | matches_any "$2" && return 1
  return 0
}

canon() {
  realpath -m -- "$1" 2>/dev/null \
    || python3 -I -c 'import os,sys; print(os.path.realpath(sys.argv[1]))' "$1"
}

canon_lex() {
  realpath -m -s -- "$1" 2>/dev/null \
    || python3 -I -c 'import os,sys; print(os.path.normpath(os.path.abspath(sys.argv[1])))' "$1"
}

# ---------------------------------------------------------------------------
# Agent-independent fences (revision 5): one predicate for hook mode, owns(),
# --check-owner and guard-dangerous.sh (--check-fenced)
# ---------------------------------------------------------------------------
LEDGER='dependency-ledger/versions.properties'
LEDGER_KEY_RE='^(lib|plugin)\.[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$'
LEDGER_VAL_RE='^[0-9]+(\.[0-9]+)*(-[0-9A-Za-z]+([.-][0-9A-Za-z]+)*)?$'

norm_rel() { # collapse // and /./, strip ./ and trailing /; REPLY="" if not repo-relative
  local r="$1"
  while [[ "$r" == *//* ]]; do r="${r//\/\//\/}"; done
  while [[ "$r" == */./* ]]; do r="${r//\/.\//\/}"; done
  while [[ "$r" == ./* ]]; do r="${r#./}"; done
  [[ "$r" == */. ]] && r="${r%/.}"
  r="${r%/}"; [[ -z "$r" ]] && r="."
  [[ "$r" == /* || "$r" == .. || "$r" == ../* || "$r" == */../* || "$r" == */.. ]] && r=""
  REPLY="$r"
}

is_build_code() { # case-insensitive: any *.sbt segment beneath modules/, or modules/<m>/project[/**]
  local r; norm_rel "$1"; r="${REPLY,,}"
  [[ "$r" == modules/* ]] || return 1
  [[ "$r" =~ ^modules/[^/]+/project(/|$) || "${r}/" == *.sbt/* ]]
}

is_ledger() { local r; norm_rel "$1"; r="${REPLY,,}"; [[ "$r" == "$LEDGER" ]]; }

fenced_reason() { # $1 = plain|shallow|tree|import, $2 = rel; prints the reason, returns 0 when fenced
  # plain   = the path itself
  # shallow = the path itself plus the revision-5 spans (root or an ancestor, modules, modules/<module>,
  #           dependency-ledger): operations that affect only the named path (non-recursive rm, rmdir,
  #           moving a regular file, index-only git, an existing directory used as a write destination)
  # tree    = shallow plus, since revision 7, every path beneath modules/: a recursive or tree operation
  #           there may span human-created nested *.sbt or modules/<module>/project/** content
  # import  = tree; the path receives an uninspected tree
  local mode="$1" r
  norm_rel "$2"
  [[ -z "$REPLY" ]] && { echo "'$2' is not a normalised repository-relative path (fail-closed)"; return 0; }
  r="${REPLY,,}"
  if is_build_code "$r"; then
    echo "'$2' is module-local build code (modules/**/*.sbt, modules/<module>/project/**); it has no owner and no Claude session may create, modify or delete it. Module build settings live in the root build.sbt / project/** (build-engineer)"; return 0
  fi
  if [[ "$r" == "$LEDGER" ]]; then
    echo "'$2' is the dependency ledger; only dependency-updater may replace it, with a full-file Write whose contents pass the ledger validator (no Edit, MultiEdit, Bash or directory operation)"; return 0
  fi
  if [[ "$mode" != plain ]] && [[ "$r" == . || "$r" == modules || "$r" =~ ^modules/[^/]+$ || "$r" == dependency-ledger ]]; then
    echo "the ${mode} operation on '$2' spans module-local build code or the dependency ledger"; return 0
  fi
  if [[ "$mode" == import && "$r" == modules/* ]]; then
    echo "an uninspected tree landing at '$2' (under modules/) can introduce module-local build code (*.sbt)"; return 0
  fi
  if [[ "$mode" == tree && "$r" == modules/* ]]; then
    echo "the tree operation on '$2' (beneath modules/) may span human-created module-local build code (nested *.sbt or modules/<module>/project/**); recursive deletes, moves, copies and extractions beneath modules/ are blocked for every session (revision 7). Delete or move individual files"; return 0
  fi
  return 1
}

path_forms() { # $1 = absolute path: lexical, resolved and every partially resolved form
  python3 -I -c '
import os, sys
p = os.path.normpath(sys.argv[1]); forms = [p, os.path.realpath(p)]; parts = p.split("/")[1:]
for i in range(1, len(parts)):
    forms.append(os.path.normpath(os.path.join(os.path.realpath("/" + "/".join(parts[:i])), *parts[i:])))
print("\n".join(dict.fromkeys(forms)))' "$1" 2>/dev/null || { canon_lex "$1"; canon "$1"; }
}

abs_rels() { # $1 = absolute path: distinct repo-relative forms ("." = root or an ancestor)
  local q base p seen=$'\n'
  p="${CLAUDE_PROJECT_DIR:-}"; [[ -z "$p" ]] && p="$(cd "$(dirname "$SELF")/../.." && pwd)"
  local -a bases=("$(canon "$p")" "$(canon_lex "$p")")
  while IFS= read -r q; do
    [[ -z "$q" ]] && continue
    for base in "${bases[@]}"; do
      REPLY=""
      if [[ "$q" == "$base" || "$q" == / || "$base" == "$q"/* ]]; then REPLY="."
      elif [[ "$q" == "$base"/* ]]; then REPLY="${q#"$base"/}"; fi
      [[ -n "$REPLY" && "$seen" != *$'\n'"$REPLY"$'\n'* ]] && { seen+="$REPLY"$'\n'; printf '%s\n' "$REPLY"; }
    done
  done < <(path_forms "$1")
}

check_fenced() { # $1 = plain|tree|import, rest = repo-relative or absolute paths
  local mode="${1:-}" p r hit rc=0
  [[ "$mode" =~ ^(plain|shallow|tree|import)$ && $# -gt 1 ]] || { echo "usage: --check-fenced plain|shallow|tree|import PATH..." >&2; return 64; }
  shift
  for p in "$@"; do
    hit=""
    while IFS= read -r r; do
      [[ -z "$hit" ]] && hit="$(fenced_reason "$mode" "$r")" || true
    done < <(if [[ "$p" == /* ]]; then abs_rels "$p"; else printf '%s\n' "$p"; fi)
    if [[ -n "$hit" ]]; then printf '%s\tFENCED: %s\n' "$p" "$hit"; rc=1; else printf '%s\tOK\n' "$p"; fi
  done
  return "$rc"
}

# Shared ledger parser: PreToolUse Write decision and --check-ledger. stdin = complete
# proposed content (bytes); argv = key regex, value regex.
read -r -d '' LEDGER_PY <<'PYEOF' || true
import re, sys
KEY, VAL = re.compile(sys.argv[1]), re.compile(sys.argv[2])
data = sys.stdin.buffer.read()
errs = []
if b'\r' in data:
    errs.append('carriage return (CR) found; use LF line endings only')
if any(b > 0x7e or (b < 0x20 and b not in (0x0a, 0x0d)) for b in data):
    errs.append('non-ASCII or control byte found')
lines = data.decode('ascii', 'replace').split('\n')
if lines and lines[-1] == '':
    lines.pop()
seen, n = {}, 0
for no, line in enumerate(lines, 1):
    if line == '' or line.startswith('#'):
        continue
    n += 1
    if line != line.strip(' \t\r\f\v') or '=' not in line:
        errs.append('line %d: not a key=value line without surrounding whitespace' % no); continue
    key, val = line.split('=', 1)
    if not KEY.fullmatch(key):
        errs.append('line %d: key %r does not match %s' % (no, key, KEY.pattern))
    if val == '' or 'snapshot' in val.lower() or '+' in val or not VAL.fullmatch(val):
        errs.append('line %d: value %r is not a literal pinned version (%s; no SNAPSHOT, no "+", no latest.*, ranges, wildcards or malformed dotted versions)' % (no, val, VAL.pattern))
    if key.lower() in seen:
        errs.append('line %d: duplicate key %r (first on line %d)' % (no, key, seen[key.lower()]))
    seen.setdefault(key.lower(), no)
if n == 0:
    errs.append('no entries: a blank or comment-only ledger is incomplete')
for e in errs[:20]:
    print('LEDGER-INVALID: ' + e)
if errs:
    sys.exit(1)
print('LEDGER-VALID: %d entries (syntax, key shape, duplicates, literal versions; the build checks the required key set)' % n)
PYEOF

ledger_validate() { # stdin = proposed content
  command -v python3 >/dev/null 2>&1 || { echo "LEDGER-INVALID: python3 is required (fail-closed)"; return 1; }
  python3 -I -c "$LEDGER_PY" "$LEDGER_KEY_RE" "$LEDGER_VAL_RE"
}

check_ledger() { # $1 = FILE or -
  case "${1:-}" in
    "") echo "usage: --check-ledger FILE|-" >&2; return 64 ;;
    -) ledger_validate ;;
    *) [[ -f "$1" ]] || { echo "LEDGER-INVALID: '$1' is not a regular file"; return 1; }; ledger_validate < "$1" ;;
  esac
}

hook_main() {
  command -v jq >/dev/null 2>&1 || block "jq is required for path screening and was not found (fail-closed)."

  local input tool agent agent_id path
  input="$(cat)"
  tool="$(printf '%s' "$input" | jq -r '.tool_name // empty' 2>/dev/null)" || block "unparseable hook input (fail-closed)."
  agent="$(printf '%s' "$input" | jq -r '.agent_type // empty' 2>/dev/null || true)"
  agent_id="$(printf '%s' "$input" | jq -r '.agent_id // empty' 2>/dev/null || true)"
  path="$(printf '%s' "$input" | jq -r '.tool_input.file_path // .tool_input.notebook_path // .tool_input.path // empty' 2>/dev/null || true)"

  [[ -z "$path" ]] && exit 0

  local proj abs abs_lex rel base
  proj="${CLAUDE_PROJECT_DIR:-}"
  [[ -z "$proj" ]] && proj="$(cd "$(dirname "$SELF")/../.." && pwd)"
  proj="$(canon "$proj")"

  case "$path" in
    /*) abs="$path" ;;
    "~"*) abs="${HOME}${path#\~}" ;;
    *) abs="${proj}/${path}" ;;
  esac
  abs_lex="$(canon_lex "$abs")"
  abs="$(canon "$abs")"

  rel=""
  if [[ "$abs" == "$proj" ]]; then rel="."
  elif [[ "$abs" == "$proj"/* ]]; then rel="${abs#"$proj"/}"
  fi
  base="${abs##*/}"

  # --- secrets: every tool --------------------------------------------------
  case "$base" in
    .env|.env.*|.envrc|*.pem|*.key|*.p12|*.pfx|id_rsa*|id_ed25519*|id_ecdsa*|id_dsa*|.netrc|.pgpass|.git-credentials|credentials|*.tfstate|*.tfstate.backup)
      block "secret or state file '${path}' is off-limits to all agents. Secrets come only from AWS Secrets Manager or human-managed placeholders supplied outside version control." ;;
  esac
  case "$abs" in
    */.aws/credentials|*/.ssh/*) block "credential store '${path}' is off-limits to all agents." ;;
  esac

  case "$tool" in
    Write|Edit|MultiEdit|NotebookEdit) ;;
    *) exit 0 ;;
  esac

  # --- human-only -------------------------------------------------------------
  if [[ "$abs" == "$HOME/.claude" || "$abs" == "$HOME/.claude/"* ]]; then
    block "user-level ~/.claude files are never written by project agents."
  fi
  [[ "$rel" == ".claude/settings.local.json" ]] && block ".claude/settings.local.json is human-only."

  # --- generated test marker: no direct Write/Edit by anyone -----------------
  [[ "$rel" == ".claude/.last-test-run" ]] && block ".claude/.last-test-run is a generated test marker; only the ratified sbt markTestRun/check task may produce it after successful tests. No session or agent writes it directly."

  # --- agent-independent fences (revision 5): every session and agent, on every
  # lexical / resolved / partially resolved form of the target
  local r ledger_hit=0 reason
  while IFS= read -r r; do
    if is_ledger "$r"; then ledger_hit=1; continue; fi
    if reason="$(fenced_reason plain "$r")"; then block "$reason"; fi
  done < <(abs_rels "$abs_lex")
  if (( ledger_hit )); then # decided for everyone here, never via globs (a symlinked ledger could resolve elsewhere)
    [[ "$agent" == dependency-updater ]] || block "'${LEDGER}' may be replaced only by dependency-updater (full-file Write of validated contents); not by ${agent:-the main session or a subagent without agent_type}."
    [[ "$tool" == Write ]] || block "dependency-updater may replace '${LEDGER}' only with a complete full-file Write whose contents pass the ledger validator; ${tool} is denied."
    printf '%s' "$input" | jq -e '.tool_input.content | type == "string"' >/dev/null 2>&1 \
      || block "the Write to '${LEDGER}' carries no string content to validate (fail-closed)."
    reason="$(printf '%s' "$input" | jq -j '.tool_input.content' | ledger_validate 2>&1)" \
      || block "proposed '${LEDGER}' contents fail the ledger validator: $(printf '%s' "$reason" | tr '\n' ' ')"
  fi

  # --- controlled files: factory-engineer only --------------------------------
  local controlled=0
  case "$rel" in
    CLAUDE.md|docs/agents.md|.mcp.json|.claude/settings.json|.claude/agents/*|.claude/hooks/*|.claude/commands/*) controlled=1 ;;
    .claude|.claude/*) block "'${rel}' is under .claude/ but outside every write scope (human-only)." ;;
  esac
  if (( controlled )); then
    [[ "$agent" == factory-engineer ]] && exit 0
    block "'${rel}' is a controlled (constitutional) file; only factory-engineer may write it."
  fi

  # --- human-owned evidence ---------------------------------------------------
  if [[ "$rel" == docs/agent-runs || "$rel" == docs/agent-runs/* ]]; then
    [[ -n "$agent" || -n "$agent_id" ]] && block "docs/agent-runs/** is human-owned evidence (human ratification records); no agent may write it. Return report content to the orchestrator."
    exit 0
  fi

  # --- main session (no agent_type, no agent_id): no per-agent fence ----------
  [[ -z "$agent" && -z "$agent_id" ]] && exit 0
  [[ -z "$agent" ]] && block "subagent without agent_type (agent_id only) has no write authority (fail-closed)."

  globs_for "$agent" >/dev/null || block "unknown subagent type '${agent}' has no write authority in docs/agents.md."

  # --- subagents: outside the project only into scratch -----------------------
  if [[ -z "$rel" ]]; then
    local tmp
    tmp="$(canon "${TMPDIR:-/tmp}")"
    [[ "$abs" == "$tmp"/* || "$abs" == /tmp/* ]] && exit 0
    block "subagent '${agent}' may not write outside the repository except to scratch (${tmp})."
  fi

  if owns "$agent" "$rel"; then
    if [[ "$agent" == deploy-engineer ]]; then
      [[ "$tool" == Write ]] || block "deploy-engineer records are append-only: only the Write tool may create new files (no ${tool})."
      [[ -e "$abs" ]] && block "deploy-engineer records are append-only: '${rel}' already exists; write a new record instead."
    fi
    exit 0
  fi

  local allowed
  allowed="$(globs_for "$agent" | tr '\n' ' ')"
  block "'${rel}' is outside ${agent}'s write scope [${allowed:-none}]."
}

list_globs() {
  local a g
  for a in "${AGENTS[@]}"; do
    while IFS= read -r g; do [[ -n "$g" ]] && printf '%s\t%s\n' "$a" "$g"; done < <(globs_for "$a")
    while IFS= read -r g; do [[ -n "$g" ]] && printf '%s\t!%s\n' "$a" "$g"; done < <(excludes_for "$a")
  done
}

list_owners() {
  local p a o
  for p in "$@"; do
    o=""
    for a in "${AGENTS[@]}"; do owns "$a" "$p" && o+="${o:+,}${a}"; done
    printf '%s\t%s\n' "$p" "${o:--}"
  done
}

# Ownership decision for one repo-relative path. $1 = plain|tree|shallow, $2 = agent, $3 = rel.
# tree and shallow share the subtree ownership checks; they differ only in the final fence mode
# (revision 7: tree also fences every path beneath modules/).
# Prints the denial reason on stdout and returns 1 when not owned.
decide_owner() {
  local mode="$1" agent="$2" rel="$3" a g neg lp probe
  while [[ "$rel" == ./* ]]; do rel="${rel#./}"; done
  rel="${rel%/}"
  [[ -z "$rel" ]] && rel="."
  if ! globs_for "$agent" >/dev/null 2>&1; then
    echo "unknown subagent type '${agent}' has no write authority"; return 1
  fi
  if [[ "$rel" == /* || "$rel" == .. || "$rel" == ../* || "$rel" == */../* || "$rel" == */.. ]]; then
    echo "not a normalised repository-relative path"; return 1
  fi
  case "$rel" in
    .claude/.last-test-run) echo "generated test marker; only the ratified sbt markTestRun/check task produces it"; return 1 ;;
    .claude/settings.local.json) echo "human-only"; return 1 ;;
    docs/agent-runs|docs/agent-runs/*) echo "human-owned evidence"; return 1 ;;
  esac
  [[ "$mode" == plain ]] && fenced_reason plain "$rel" && return 1   # tree mode: decided last
  probe="${rel}/__tree_probe__"
  if [[ "$mode" == plain ]]; then
    owns "$agent" "$rel" && return 0
    echo "not in ${agent}'s write globs [$(globs_for "$agent" | tr '\n' ' ')]"; return 1
  fi
  # tree mode
  if [[ "$rel" == . ]]; then echo "the repository root spans every owner"; return 1; fi
  if ! owns "$agent" "$rel" && ! owns "$agent" "$probe"; then
    echo "not in ${agent}'s write globs [$(globs_for "$agent" | tr '\n' ' ')]"; return 1
  fi
  while IFS=$'\t' read -r a g; do
    [[ -z "$a" ]] && continue
    neg=0; [[ "$g" == '!'* ]] && { neg=1; g="${g#!}"; }
    if [[ "$a" == "$agent" ]]; then (( neg )) || continue
    else (( neg )) && continue
    fi
    lp="${g%%\**}"
    if [[ "$lp" == "$rel/"* ]]; then
      if (( neg )); then echo "the subtree contains '${g}', excluded from ${agent}'s scope"
      else echo "the subtree contains '${g}', owned by ${a}"; fi
      return 1
    fi
  done < <(list_globs)
  for a in "${AGENTS[@]}"; do
    [[ "$a" == "$agent" ]] && continue
    if owns "$a" "$rel" || owns "$a" "$probe"; then echo "'${rel}' is also matched by ${a}'s globs"; return 1; fi
  done
  fenced_reason "$mode" "$rel" && return 1
  return 0
}

check_owner() { # $1 = plain|tree, $2 = agent, rest = rel paths
  local mode="$1" agent="${2:-}" p reason rc=0
  shift 2 || { echo "usage: --check-owner[-tree] AGENT PATH..." >&2; return 64; }
  (( $# > 0 )) || { echo "usage: --check-owner[-tree] AGENT PATH..." >&2; return 64; }
  for p in "$@"; do
    if reason="$(decide_owner "$mode" "$agent" "$p")"; then
      printf '%s\tOWNED\n' "$p"
    else
      printf '%s\tDENIED: %s\n' "$p" "$reason"; rc=1
    fi
  done
  return "$rc"
}

self_test() {
  command -v jq >/dev/null 2>&1 || { echo "FAIL: jq missing"; exit 1; }
  # EXPECT@@TOOL@@AGENT@@PATH[@@CONTENT]. TOOL: hook tool, OWNER/OWNERTREE (--check-owner),
  # FENCE:mode (--check-fenced), LEDGER (--check-ledger -; PATH is the content). AGENT: ""
  # main, ? agent_id only, NULL agent_type null. \n \r in PATH/CONTENT; @L@ = scratch
  # symlink to <project>/modules.
  local proj pass=0 fail=0 total=0 line expect tool agent p json rc err aid atype got content hc tmpd
  proj="${CLAUDE_PROJECT_DIR:-}"
  [[ -z "$proj" ]] && proj="$(cd "$(dirname "$SELF")/../.." && pwd)"
  tmpd="$(mktemp -d "${TMPDIR:-/tmp}/scope-self-test.XXXXXX")"
  ln -s "$proj/modules" "$tmpd/modules-link"
  # shellcheck disable=SC2064
  trap "rm -f -- '$tmpd/modules-link'; rmdir -- '$tmpd'" EXIT
  while IFS= read -r line; do
    [[ -z "$line" || "$line" == \#* ]] && continue
    expect="${line%%@@*}"; line="${line#*@@}"
    tool="${line%%@@*}";   line="${line#*@@}"
    agent="${line%%@@*}";  p="${line#*@@}"
    hc=0; content=""
    [[ "$p" == *@@* ]] && { hc=1; content="${p#*@@}"; p="${p%%@@*}"; }
    content="${content//\\n/$'\n'}"; content="${content//\\r/$'\r'}"
    p="${p//@L@/$tmpd/modules-link}"
    total=$((total+1))
    if [[ "$tool" == OWNER || "$tool" == OWNERTREE || "$tool" == OWNERSHALLOW || "$tool" == FENCE:* || "$tool" == LEDGER ]]; then
      # decision fixtures (the functions guard-dangerous.sh uses for Bash) and the ledger parser
      set +e
      case "$tool" in
        OWNER) err="$(bash "$SELF" --check-owner "$agent" "$p" 2>&1)" ;;
        OWNERTREE) err="$(bash "$SELF" --check-owner-tree "$agent" "$p" 2>&1)" ;;
        OWNERSHALLOW) err="$(bash "$SELF" --check-owner-shallow "$agent" "$p" 2>&1)" ;;
        FENCE:*) err="$(bash "$SELF" --check-fenced "${tool#FENCE:}" "$p" 2>&1)" ;;
        LEDGER) p="${p//\\n/$'\n'}"; p="${p//\\r/$'\r'}"; err="$(printf '%s' "$p" | bash "$SELF" --check-ledger - 2>&1)" ;;
      esac
      rc=$?
      set -e
      got="OTHER($rc)"
      (( rc == 0 )) && got=ALLOW
      (( rc == 1 )) && got=BLOCK
    else
      aid=""; atype=""
      case "$agent" in "?") aid="selftest-agent-id" ;; NULL) atype="null" ;; "") : ;; *) aid="selftest-agent-id"; atype="$agent" ;; esac
      json="$(jq -cn --arg t "$tool" --arg p "$p" --arg at "$atype" --arg ai "$aid" --arg c "$content" --argjson hc "$hc" \
        '{hook_event_name:"PreToolUse", tool_name:$t, tool_input:({file_path:$p} + (if $hc == 1 then {content:$c} else {} end))}
         + (if $at == "null" then {agent_type:null} elif $at != "" then {agent_type:$at} else {} end)
         + (if $ai != "" then {agent_id:$ai} else {} end)')"
      set +e
      err="$(printf '%s' "$json" | CLAUDE_PROJECT_DIR="$proj" bash "$SELF" 2>&1 >/dev/null)"
      rc=$?
      set -e
      got="OTHER($rc)"
      (( rc == 0 )) && got=ALLOW
      (( rc == 2 )) && got=BLOCK
    fi
    p="${p//$'\n'/\\n}"; p="${p//$'\r'/\\r}"
    if [[ "$got" == "$expect" ]]; then
      pass=$((pass+1)); printf 'PASS  %-5s %-9s %-28s %s\n' "$expect" "$tool" "[${agent:-main}]" "$p"
    else
      fail=$((fail+1)); printf 'FAIL  expected %s got %s %-9s %-28s %s\n' "$expect" "$got" "$tool" "[${agent:-main}]" "$p"
      [[ -n "$err" ]] && printf '      reason: %s\n' "$(printf '%s' "$err" | head -n1)"
    fi
  done <<'FIXTURES'
# controlled files
ALLOW@@Edit@@factory-engineer@@docs/agents.md
ALLOW@@Write@@factory-engineer@@.claude/hooks/new-hook.sh
BLOCK@@Edit@@@@CLAUDE.md
BLOCK@@Edit@@build-engineer@@.claude/settings.json
BLOCK@@Write@@documentation-engineer@@docs/agents.md
BLOCK@@Write@@factory-engineer@@.claude/settings.local.json
BLOCK@@Write@@factory-engineer@@.claude/skills/x.md
BLOCK@@Write@@factory-engineer@@README.md
# generated test marker .claude/.last-test-run: no direct Write/Edit by anyone
BLOCK@@Write@@factory-engineer@@.claude/.last-test-run
BLOCK@@Write@@@@.claude/.last-test-run
BLOCK@@Edit@@build-engineer@@.claude/.last-test-run
BLOCK@@Write@@test-engineer@@.claude/.last-test-run
BLOCK@@OWNER@@build-engineer@@.claude/.last-test-run
# secrets (all tools)
BLOCK@@Read@@@@.env
BLOCK@@Read@@domain-engineer@@config/.env.local
BLOCK@@Read@@@@infra/terraform/terraform.tfstate
BLOCK@@Grep@@@@deploy/server.key
# human-owned evidence
ALLOW@@Read@@documentation-engineer@@docs/agent-runs/README.md
ALLOW@@Write@@@@docs/agent-runs/phase-1-assembled.md
BLOCK@@Write@@documentation-engineer@@docs/agent-runs/README.md
BLOCK@@Write@@incident-responder@@docs/agent-runs/phase-1.md
BLOCK@@Write@@factory-engineer@@docs/agent-runs/phase-1.md
BLOCK@@Write@@?@@docs/agent-runs/phase-1.md
# documentation-engineer vs incident-responder; reports/final-report.md
ALLOW@@Write@@documentation-engineer@@README.md
ALLOW@@Write@@documentation-engineer@@docs/architecture/diagram.md
ALLOW@@Write@@documentation-engineer@@reports/final-report.md
BLOCK@@Write@@documentation-engineer@@reports/other.md
BLOCK@@Write@@documentation-engineer@@reports/final-report.md.bak
BLOCK@@Write@@documentation-engineer@@reports/deployments/x.md
BLOCK@@Write@@documentation-engineer@@docs/incidents/2026-10-27.md
ALLOW@@Write@@incident-responder@@docs/incidents/2026-10-27.md
BLOCK@@Write@@incident-responder@@docs/runbook.md
BLOCK@@Write@@incident-responder@@reports/final-report.md
BLOCK@@Write@@deploy-engineer@@reports/final-report.md
# build-engineer / dependency-updater (exact ledger file)
ALLOW@@Edit@@build-engineer@@build.sbt
ALLOW@@Edit@@build-engineer@@project/Dependencies.scala
ALLOW@@Write@@build-engineer@@compose.yaml
ALLOW@@Write@@build-engineer@@docker-compose.local.yml
BLOCK@@Write@@build-engineer@@packaging/Dockerfile
BLOCK@@Write@@build-engineer@@modules/core/src/main/scala/X.scala
BLOCK@@Write@@build-engineer@@dependency-ledger/versions.properties
# revision 5: a ledger Write without content cannot be validated; Edit is denied
BLOCK@@Write@@dependency-updater@@dependency-ledger/versions.properties
BLOCK@@Edit@@dependency-updater@@dependency-ledger/versions.properties
BLOCK@@Write@@dependency-updater@@dependency-ledger/versions.conf
BLOCK@@Write@@dependency-updater@@dependency-ledger/other/versions.properties
ALLOW@@Write@@dependency-updater@@reports/dependency-updates/2026-10-27.md
BLOCK@@Edit@@dependency-updater@@build.sbt
BLOCK@@Edit@@dependency-updater@@project/Dependencies.scala
BLOCK@@Write@@dependency-updater@@reports/deployments/x.md
# deploy-engineer: reports only, create-only
ALLOW@@Write@@deploy-engineer@@reports/deployments/2026-10-27-dev-selftest-nonexistent.md
ALLOW@@Write@@deploy-engineer@@reports/releases/v0.1.0-selftest-nonexistent.md
BLOCK@@Edit@@deploy-engineer@@reports/releases/v0.1.0.md
BLOCK@@Write@@deploy-engineer@@scripts/deploy.sh
BLOCK@@Write@@deploy-engineer@@infra/terraform/main.tf
BLOCK@@Write@@deploy-engineer@@.github/workflows/deploy.yml
BLOCK@@Write@@deploy-engineer@@infra/scripts/x.sh
# infra-engineer: the 10 exact script paths, terraform, workflows
ALLOW@@Write@@infra-engineer@@infra/terraform/main.tf
ALLOW@@Write@@infra-engineer@@scripts/check.sh
ALLOW@@Write@@infra-engineer@@scripts/package.sh
ALLOW@@Write@@infra-engineer@@scripts/plan.sh
ALLOW@@Write@@infra-engineer@@scripts/deploy.sh
ALLOW@@Write@@infra-engineer@@scripts/smoke-test.sh
ALLOW@@Write@@infra-engineer@@scripts/run-bounded-pipeline.sh
ALLOW@@Write@@infra-engineer@@scripts/run-experiment.sh
ALLOW@@Write@@infra-engineer@@scripts/archive-evidence.sh
ALLOW@@Write@@infra-engineer@@scripts/cleanup.sh
ALLOW@@Write@@infra-engineer@@scripts/rollback.sh
ALLOW@@Write@@infra-engineer@@.github/workflows/terraform-plan.yml
BLOCK@@Write@@infra-engineer@@scripts/other.sh
BLOCK@@Write@@infra-engineer@@scripts/sub/plan.sh
BLOCK@@Write@@infra-engineer@@modules/services/src/main/scala/Api.scala
BLOCK@@Write@@infra-engineer@@reports/deployments/x.md
BLOCK@@Write@@experiment-engineer@@scripts/run-experiment.sh
BLOCK@@Write@@build-engineer@@scripts/package.sh
# test-engineer
ALLOW@@Write@@test-engineer@@tests/e2e/PipelineSpec.scala
BLOCK@@Write@@test-engineer@@modules/core/src/test/scala/IdSpec.scala
BLOCK@@Write@@test-engineer@@modules/core/src/main/scala/Id.scala
BLOCK@@Write@@test-engineer@@build.sbt
# module owners keep their own test trees
ALLOW@@Write@@domain-engineer@@modules/core/src/test/scala/IdSpec.scala
BLOCK@@Write@@domain-engineer@@build.sbt
# reviewers and unknown agents
BLOCK@@Write@@code-reviewer@@review.md
BLOCK@@Write@@general-purpose@@modules/core/x.scala
BLOCK@@Write@@?@@modules/core/x.scala
# scratch
ALLOW@@Write@@domain-engineer@@/tmp/scholarchain-scratch/x.txt
BLOCK@@Write@@domain-engineer@@/etc/hosts
# ownership decision used by guard-dangerous.sh for Bash write targets
ALLOW@@OWNER@@domain-engineer@@modules/core/x.scala
BLOCK@@OWNER@@domain-engineer@@build.sbt
BLOCK@@OWNER@@domain-engineer@@modules/spark/src/main/scala/X.scala
BLOCK@@OWNER@@general-purpose@@modules/core/x.scala
BLOCK@@OWNER@@code-reviewer@@review.md
ALLOW@@OWNER@@documentation-engineer@@reports/final-report.md
BLOCK@@OWNER@@documentation-engineer@@docs/incidents/x.md
BLOCK@@OWNER@@documentation-engineer@@docs/agent-runs/README.md
# revision 5: a module root spans module-local build code
BLOCK@@OWNERTREE@@domain-engineer@@modules/core
# revision 7 flip (ALLOW -> BLOCK, accepted finding-9 narrowing): a tree operation beneath modules/ is fenced
BLOCK@@OWNERTREE@@domain-engineer@@modules/core/src
BLOCK@@OWNERTREE@@domain-engineer@@modules
BLOCK@@OWNERTREE@@domain-engineer@@.
BLOCK@@OWNERTREE@@documentation-engineer@@docs
BLOCK@@OWNERTREE@@documentation-engineer@@docs/incidents
ALLOW@@OWNERTREE@@documentation-engineer@@docs/architecture
ALLOW@@OWNERTREE@@infra-engineer@@scripts/plan.sh
BLOCK@@OWNERTREE@@infra-engineer@@scripts
BLOCK@@OWNERTREE@@deploy-engineer@@reports
# --- revision 5 (A): module-local build code has no owner (every session) ---
BLOCK@@Write@@@@modules/core/build.sbt
BLOCK@@Write@@NULL@@modules/core/project/X.scala
BLOCK@@Write@@?@@modules/core/build.sbt
BLOCK@@Edit@@domain-engineer@@modules/core/build.sbt
BLOCK@@MultiEdit@@domain-engineer@@modules/core/project/plugins.sbt
BLOCK@@NotebookEdit@@spark-engineer@@modules/spark/x.sbt
BLOCK@@Write@@build-engineer@@modules/core/project/X.scala
BLOCK@@Write@@spark-engineer@@modules/spark/src/main/resources/nested/extra.sbt
BLOCK@@Write@@@@modules//core/./project/X.scala
BLOCK@@Write@@@@modules/core/src/../project/X.scala
BLOCK@@Write@@@@MODULES/Core/Project/X.scala
BLOCK@@Write@@@@@L@/core/project/X.scala
ALLOW@@Write@@domain-engineer@@modules/core/src/main/scala/project/X.scala
ALLOW@@Edit@@domain-engineer@@modules/core/src/test/scala/XSpec.scala
ALLOW@@Write@@domain-engineer@@modules/core/src/main/resources/application.conf
ALLOW@@Write@@domain-engineer@@@L@/core/src/main/scala/Y.scala
BLOCK@@OWNER@@domain-engineer@@modules/core/build.sbt
ALLOW@@OWNER@@domain-engineer@@modules/core/src/main/scala/project/X.scala
BLOCK@@FENCE:plain@@@@../outside
ALLOW@@FENCE:plain@@@@modules/core
BLOCK@@FENCE:tree@@@@.
BLOCK@@FENCE:tree@@@@dependency-ledger
# revision 7 flip (ALLOW -> BLOCK, accepted finding-9 narrowing)
BLOCK@@FENCE:tree@@@@modules/core/src
BLOCK@@FENCE:import@@@@modules/core/src/main/resources/vendor
ALLOW@@FENCE:import@@@@datasets/raw
BLOCK@@FENCE:plain@@@@@L@/core/build.sbt
# --- revision 5 (B): ledger: dependency-updater full-file Write of validated content only ---
ALLOW@@Write@@dependency-updater@@dependency-ledger/versions.properties@@# ledger\nlib.org.scala-lang/scala3-library=3.3.7\nlib.org.scala-lang/scala-library=2.13.17\nlib.a/b=1.3.3\nlib.a/c=2.0.17\nlib.a/d=1.6.6\nlib.a/e=4.1.1\nplugin.a/f=3.4.2\nlib.a/g=3.11.5\nlib.a/h=2.6.2\nplugin.a/i=2.5.0\nlib.a/j=1.13.0\n
BLOCK@@Write@@dependency-updater@@dependency-ledger/versions.properties@@
BLOCK@@Write@@dependency-updater@@dependency-ledger/versions.properties@@# comments only\n\n
BLOCK@@Write@@dependency-updater@@dependency-ledger/versions.properties@@lib.org.x/y=latest.release\n
BLOCK@@MultiEdit@@dependency-updater@@dependency-ledger/versions.properties
BLOCK@@NotebookEdit@@dependency-updater@@dependency-ledger/versions.properties
BLOCK@@Write@@@@dependency-ledger/versions.properties@@lib.org.x/y=1.0.0\n
BLOCK@@Write@@NULL@@dependency-ledger/versions.properties@@lib.org.x/y=1.0.0\n
BLOCK@@Write@@?@@dependency-ledger/versions.properties@@lib.org.x/y=1.0.0\n
BLOCK@@Write@@@@DEPENDENCY-LEDGER//./versions.properties@@lib.org.x/y=1.0.0\n
BLOCK@@Write@@test-engineer@@dependency-ledger/versions.properties@@lib.org.x/y=1.0.0\n
BLOCK@@OWNER@@dependency-updater@@dependency-ledger/versions.properties
# ledger parser (--check-ledger, shared with the Write decision)
ALLOW@@LEDGER@@@@lib.a/b=3.3.7\nlib.a/c=2.13.17\nlib.a/d=1.3.3\nlib.a/e=2.0.17\nlib.a/f=1.6.6\nlib.a/g=4.1.1\nlib.a/h=3.4.2\nlib.a/i=3.11.5\nlib.a/j=2.6.2\nlib.a/k=2.5.0\nlib.a/l=1.13.0\n
ALLOW@@LEDGER@@@@# header\nplugin.org.scoverage/sbt-scoverage=2.0.9-RC1.a-2
BLOCK@@LEDGER@@@@
BLOCK@@LEDGER@@@@# only a comment\n\n
BLOCK@@LEDGER@@@@lib.a/b=latest\n
BLOCK@@LEDGER@@@@lib.a/b=latest.release\n
BLOCK@@LEDGER@@@@lib.a/b=latest.integration\n
BLOCK@@LEDGER@@@@lib.a/b=1.3.+\n
BLOCK@@LEDGER@@@@lib.a/b=1.+\n
BLOCK@@LEDGER@@@@lib.a/b=1.x\n
BLOCK@@LEDGER@@@@lib.a/b=1.*\n
BLOCK@@LEDGER@@@@lib.a/b=(,1.0]\n
BLOCK@@LEDGER@@@@lib.a/b= 1.0.0\n
BLOCK@@LEDGER@@@@lib.a/b=1.0.0 \n
BLOCK@@LEDGER@@@@lib.a/b=1.0.0\r\n
BLOCK@@LEDGER@@@@lib.a/b=\n
BLOCK@@LEDGER@@@@lib.a/b=1..2\n
BLOCK@@LEDGER@@@@lib.a/b=1.2.\n
BLOCK@@LEDGER@@@@lib.a/b=1.0.0-SNAPSHOT\n
BLOCK@@LEDGER@@@@lib.a/b=1.0.0-snapshot\n
BLOCK@@LEDGER@@@@lib.a/b=1.0.0\nLIB.A/B=1.0.1\n
BLOCK@@LEDGER@@@@lib.a:b=1.0.0\n
BLOCK@@LEDGER@@@@! comment\n
# --- revision 7 (PROPOSED - PENDING human ratification): tree operations beneath modules/** (finding 9) ---
BLOCK@@FENCE:tree@@@@modules/core/src/main
BLOCK@@FENCE:tree@@@@modules/core/src/main/scala/deep/er
BLOCK@@FENCE:tree@@@@modules/core/target
BLOCK@@FENCE:tree@@@@MODULES/Core/Src
BLOCK@@FENCE:tree@@@@@L@/core/src
BLOCK@@FENCE:import@@@@modules/core/src/main/scala
ALLOW@@FENCE:tree@@@@datasets/raw
ALLOW@@FENCE:tree@@@@docs/architecture
BLOCK@@OWNERTREE@@domain-engineer@@modules/core/src/main
BLOCK@@OWNERTREE@@domain-engineer@@modules/core/target
BLOCK@@OWNERTREE@@spark-engineer@@modules/spark/src/main/resources
# shallow: the operation affects only the named path (non-recursive rm, rmdir, index-only git, an existing
# directory used as a write destination); same spans as the revision-5 tree rule
ALLOW@@FENCE:shallow@@@@modules/core/src
ALLOW@@FENCE:shallow@@@@modules/core/src/main/scala/A.scala
BLOCK@@FENCE:shallow@@@@modules/core
BLOCK@@FENCE:shallow@@@@modules
BLOCK@@FENCE:shallow@@@@.
BLOCK@@FENCE:shallow@@@@dependency-ledger
BLOCK@@FENCE:shallow@@@@modules/core/build.sbt
BLOCK@@FENCE:shallow@@@@modules/core/project
ALLOW@@OWNERSHALLOW@@domain-engineer@@modules/core/src
ALLOW@@OWNERSHALLOW@@domain-engineer@@modules/core/src/main/scala/A.scala
BLOCK@@OWNERSHALLOW@@domain-engineer@@modules/core
BLOCK@@OWNERSHALLOW@@domain-engineer@@modules/spark/src
BLOCK@@OWNERSHALLOW@@documentation-engineer@@docs
FIXTURES
  echo "----"
  echo "SUMMARY: ${pass}/${total} passed, ${fail} failed"
  (( fail == 0 )) || exit 1
  exit 0
}

case "${1:-}" in
  --list-globs) list_globs ;;
  --owners) shift; list_owners "$@" ;;
  --check-owner) shift; check_owner plain "$@" ;;
  --check-owner-tree) shift; check_owner tree "$@" ;;
  --check-owner-shallow) shift; check_owner shallow "$@" ;;
  --check-fenced) shift; check_fenced "$@" ;;
  --check-ledger) shift; check_ledger "${1:-}" ;;
  --ledger-grammar) printf 'key\t%s\nvalue\t%s\n' "$LEDGER_KEY_RE" "$LEDGER_VAL_RE" ;;
  --self-test) self_test ;;
  *) hook_main ;;
esac
