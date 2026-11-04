#!/usr/bin/env bash
# validate-agent-files.sh - ScholarChain agent-definition and ownership validator.
# Owner: factory-engineer. Lifetime: timeless. Status: PENDING human ratification.
#
# Usage:
#   .claude/hooks/validate-agent-files.sh          standalone audit (exit 0 pass, 1 fail)
#   .claude/hooks/validate-agent-files.sh --audit  standalone audit plus the full
#                                                   ownership witness table
#   .claude/hooks/validate-agent-files.sh --hook   PostToolUse mode: reads hook JSON on
#                                                   stdin; runs only when the written file
#                                                   is .claude/agents/*.md or docs/agents.md;
#                                                   exit 2 with findings on stderr on failure
#                                                   (ownership audit skipped in hook mode)
#
# Checks:
#   * every .claude/agents/*.md has --- delimited frontmatter with non-empty
#     name, description and tools; name matches filename; names and descriptions unique
#   * tools never include Agent, Task or a wildcard (subagents do not invoke one another)
#   * every agent file has a roster entry in docs/agents.md and vice versa
#     (roster = rows between <!-- roster:begin --> and <!-- roster:end -->)
#   * reviewer-class agents have no Write/Edit/MultiEdit/NotebookEdit/Bash and no
#     MCP tool outside get/list/search/read verbs; code-reviewer tools are a subset of
#     Read, Grep, Glob
#   * deploy-engineer has no Edit/MultiEdit/NotebookEdit; if it has Write, its body
#     must state the reports/deployments/** and reports/releases/** restriction
#   * dependency-updater: if it has Write/Edit, its body must state the exact ledger
#     file dependency-ledger/versions.properties and the build.sbt / project/**
#     prohibition; build-engineer's body must name the same ledger file
#   * (revision 5) dependency-updater states the full-file Write rule; docs/agents.md,
#     dependency-updater.md and build-engineer.md quote the regexes printed by
#     `enforce-write-scope.sh --ledger-grammar`; build-engineer, the seven module owners
#     and docs/agents.md state the module-local build-code fence; (standalone)
#     --check-fenced / --check-ledger witnesses and delegation of the guard to them
#     (revision 7, PROPOSED - PENDING human ratification: tree witnesses beneath modules/ are
#     FENCED; shallow witnesses keep the revision-5 spans)
#   * every agent that lists mcp__* tools states that they are CONFIGURED and UNVERIFIED
#   * every body has a "## Report contract" section and routes out-of-scope work
#     to the orchestrator
#   * (standalone) one-writer audit over the enforced globs of enforce-write-scope.sh:
#     every witness path has at most one owner, expected owners hold, every roster
#     agent except code-reviewer has at least one glob, code-reviewer has none
#   * (standalone) Bash ownership consistency: for every boundary path, the set of
#     agents that `enforce-write-scope.sh --check-owner` (the decision guard-dangerous.sh
#     layer B uses for subagent Bash writes) accepts equals the expected owner, and
#     guard-dangerous.sh delegates to --check-owner instead of holding its own matrix
#   * (standalone) JSON syntax: .claude/settings.json and .mcp.json exist and pass
#     `jq empty`; a missing jq is a FAIL
#   * (standalone) hook scripts: every .claude/hooks/*.sh is a regular file,
#     executable, and passes `bash -n`; no matching files is a FAIL
#   * (standalone) Stop gate: `verify-tests-ran.sh --self-test` passes (the marker
#     .claude/.last-test-run is the only accepted test evidence)
# Requires bash >= 4 (associative arrays).
set -euo pipefail

if (( BASH_VERSINFO[0] < 4 )); then
  echo "SKIPPED: validate-agent-files.sh requires bash >= 4" >&2
  exit 0
fi

mode="standalone"
[[ "${1:-}" == "--hook" ]] && mode="hook"
[[ "${1:-}" == "--audit" ]] && mode="audit"

proj="${CLAUDE_PROJECT_DIR:-}"
[[ -z "$proj" ]] && proj="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
agents_dir="${proj}/.claude/agents"
matrix="${proj}/docs/agents.md"
scope_hook="${proj}/.claude/hooks/enforce-write-scope.sh"

if [[ "$mode" == "hook" ]]; then
  command -v jq >/dev/null 2>&1 || exit 0
  input="$(cat || true)"
  written="$(printf '%s' "$input" | jq -r '.tool_input.file_path // empty' 2>/dev/null || true)"
  case "$written" in
    */.claude/agents/*.md|.claude/agents/*.md|*/docs/agents.md|docs/agents.md) ;;
    *) exit 0 ;;
  esac
fi

out=""
fail=0
pass() { out+="PASS: $*"$'\n'; }
err()  { out+="FAIL: $*"$'\n'; fail=1; }
trim() { local s="$1"; s="${s#"${s%%[![:space:]]*}"}"; s="${s%"${s##*[![:space:]]}"}"; printf '%s' "$s"; }

declare -A role=()
declare -A seen_name=()
declare -A seen_desc=()

if [[ -f "$matrix" ]]; then
  while IFS='|' read -r _ c1 c2 _; do
    n="$(trim "$c1")"; n="${n//\`/}"
    r="$(trim "$c2")"
    [[ -n "$n" ]] && role["$n"]="$r"
  done < <(sed -n '/<!-- roster:begin -->/,/<!-- roster:end -->/p' "$matrix" | grep -E '^\| `[a-z][a-z0-9-]*` \|' || true)
  if (( ${#role[@]} == 0 )); then err "docs/agents.md has no roster rows between roster markers"; else pass "docs/agents.md roster lists ${#role[@]} agents"; fi
else
  err "docs/agents.md (authority matrix) is missing"
fi

# revision 5: the ledger regexes enforced by the hook (single source) must appear in the docs
ledger_res=()
[[ -f "$scope_hook" ]] && while IFS=$'\t' read -r _ g; do [[ -n "$g" ]] && ledger_res+=("$g"); done < <(bash "$scope_hook" --ledger-grammar 2>/dev/null || true)
(( ${#ledger_res[@]} == 2 )) || err "ledger grammar: enforce-write-scope.sh --ledger-grammar did not print two regexes"
if [[ -f "$matrix" ]]; then
  for g in ${ledger_res[@]+"${ledger_res[@]}"}; do grep -qF -- "$g" "$matrix" || err "docs/agents.md does not quote the enforced ledger regex '${g}'"; done
  grep -qF 'module-local build code' "$matrix" || err "docs/agents.md does not describe module-local build code"
fi

shopt -s nullglob
files=("${agents_dir}"/*.md)
(( ${#files[@]} > 0 )) || err "no agent files in .claude/agents/"

for f in "${files[@]}"; do
  stem="$(basename "$f" .md)"
  if [[ "$(head -n1 "$f")" != "---" ]]; then err "${stem}: first line is not ---"; continue; fi
  if (( $(grep -c '^---$' "$f") < 2 )); then err "${stem}: frontmatter not closed with ---"; continue; fi
  fm="$(awk 'NR==1 && $0=="---" {inside=1; next} inside && $0=="---" {exit} inside {print}' "$f")"
  body="$(awk 'c>=2 {print} $0=="---" {c++}' "$f")"

  name="$(trim "$(printf '%s\n' "$fm" | sed -n 's/^name:[[:space:]]*//p' | head -n1)")"
  desc="$(trim "$(printf '%s\n' "$fm" | sed -n 's/^description:[[:space:]]*//p' | head -n1)")"
  tools_line="$(trim "$(printf '%s\n' "$fm" | sed -n 's/^tools:[[:space:]]*//p' | head -n1)")"

  ok=1
  [[ -n "$name" ]] || { err "${stem}: missing name"; ok=0; }
  [[ -n "$desc" ]] || { err "${stem}: missing description"; ok=0; }
  [[ -n "$tools_line" ]] || { err "${stem}: missing or empty tools (omitted tools inherit everything)"; ok=0; }
  [[ "$name" == "$stem" ]] || { err "${stem}: name '${name}' does not match filename"; ok=0; }
  [[ "$name" =~ ^[a-z][a-z0-9-]*$ ]] || { err "${stem}: name '${name}' is not lowercase-hyphenated"; ok=0; }

  if [[ -n "${seen_name[$name]:-}" ]]; then err "${stem}: duplicate name '${name}' (also ${seen_name[$name]})"; ok=0; fi
  seen_name["$name"]="$stem"
  if [[ -n "$desc" && -n "${seen_desc[$desc]:-}" ]]; then err "${stem}: description identical to ${seen_desc[$desc]}"; ok=0; fi
  [[ -n "$desc" ]] && seen_desc["$desc"]="$stem"

  declare -A has=()
  has_mcp=0
  IFS=',' read -r -a tl <<<"$tools_line"
  for t in "${tl[@]}"; do
    t="$(trim "$t")"; [[ -z "$t" ]] && continue
    has["$t"]=1
    [[ "$t" == mcp__* ]] && has_mcp=1
    case "$t" in
      Agent|Task) err "${stem}: tools include ${t}; subagents must not invoke one another"; ok=0 ;;
      *'*'*) err "${stem}: wildcard tool '${t}' is not allowed"; ok=0 ;;
    esac
  done

  r="${role[$name]:-}"
  if [[ -z "$r" ]]; then err "${stem}: no roster entry in docs/agents.md (orphan agent file)"; ok=0; fi

  if [[ "$r" == "reviewer" ]]; then
    for w in Write Edit MultiEdit NotebookEdit Bash; do
      [[ -n "${has[$w]:-}" ]] && { err "${stem}: reviewer has ${w}"; ok=0; }
    done
    for t in "${!has[@]}"; do
      if [[ "$t" == mcp__* ]] && ! [[ "${t##*__}" =~ ^(get|list|search)_ || "${t##*__}" =~ _read$ ]]; then
        err "${stem}: reviewer has non-read MCP tool ${t}"; ok=0
      fi
    done
  fi
  if [[ "$name" == "code-reviewer" ]]; then
    for t in "${!has[@]}"; do
      [[ "$t" =~ ^(Read|Grep|Glob)$ ]] || { err "${stem}: code-reviewer tool '${t}' is outside Read, Grep, Glob"; ok=0; }
    done
  fi
  if [[ "$name" == "deploy-engineer" ]]; then
    for w in Edit MultiEdit NotebookEdit; do
      [[ -n "${has[$w]:-}" ]] && { err "${stem}: deploy-engineer must not have ${w}"; ok=0; }
    done
    if [[ -n "${has[Write]:-}" ]]; then
      for g in 'reports/deployments/**' 'reports/releases/**'; do
        printf '%s\n' "$body" | grep -qF "$g" || { err "${stem}: has Write but its body does not state the ${g} restriction"; ok=0; }
      done
    fi
  fi
  if [[ "$name" == "dependency-updater" && ( -n "${has[Write]:-}" || -n "${has[Edit]:-}" ) ]]; then
    printf '%s\n' "$body" | grep -qF 'dependency-ledger/versions.properties' || { err "${stem}: has Write/Edit but its body does not state the dependency-ledger/versions.properties restriction"; ok=0; }
    printf '%s\n' "$body" | grep -q 'build.sbt' || { err "${stem}: body does not state the build.sbt / project/** prohibition"; ok=0; }
  fi
  if [[ "$name" == "build-engineer" ]]; then
    printf '%s\n' "$body" | grep -qF 'dependency-ledger/versions.properties' || { err "${stem}: body does not name the dependency ledger file dependency-ledger/versions.properties"; ok=0; }
  fi
  if [[ "$name" == dependency-updater ]]; then
    printf '%s\n' "$body" | grep -qF 'full-file Write' || { err "${stem}: body does not state the full-file Write rule"; ok=0; }
  fi
  if [[ "$name" == dependency-updater || "$name" == build-engineer ]]; then
    for g in ${ledger_res[@]+"${ledger_res[@]}"}; do
      printf '%s\n' "$body" | grep -qF -- "$g" || { err "${stem}: body does not quote the enforced ledger regex '${g}'"; ok=0; }
    done
  fi
  if [[ "$name" =~ ^(build|domain|hadoop|entity-resolution|spark|storage|rag|service)-engineer$ ]]; then
    printf '%s\n' "$body" | grep -qF 'module-local build code' || { err "${stem}: body does not state that module-local build code has no owner"; ok=0; }
  fi
  if (( has_mcp )); then
    printf '%s\n' "$body" | grep -q 'CONFIGURED' && printf '%s\n' "$body" | grep -q 'UNVERIFIED' \
      || { err "${stem}: lists mcp__ tools but does not mark them CONFIGURED / UNVERIFIED"; ok=0; }
  fi
  unset has

  printf '%s\n' "$body" | grep -Eq '^## ([0-9]+\. )?Report contract' || { err "${stem}: body lacks a '## Report contract' section"; ok=0; }
  printf '%s\n' "$body" | grep -qi 'orchestrator' || { err "${stem}: body never routes to the orchestrator"; ok=0; }

  (( ok )) && pass "${stem}: frontmatter, tools fence, roster entry, report contract"
done

for n in "${!role[@]}"; do
  [[ -f "${agents_dir}/${n}.md" ]] || err "roster entry '${n}' has no .claude/agents/${n}.md (orphan matrix entry)"
done

if [[ "$mode" == "hook" ]]; then
  if (( fail )); then printf '%s' "$out" | grep '^FAIL' >&2; exit 2; fi
  exit 0
fi

# ---------------------------------------------------------------------------
# One-writer and ownership-completeness audit (standalone / --audit only)
# ---------------------------------------------------------------------------
table=""
if [[ ! -f "$scope_hook" ]]; then
  err "one-writer: ${scope_hook} is missing"
else
  globs="$(bash "$scope_hook" --list-globs)"
  declare -A nglobs=()
  witnesses=()
  while IFS=$'\t' read -r a g; do
    [[ -z "$a" ]] && continue
    [[ "$g" == '!'* ]] || nglobs["$a"]=$(( ${nglobs[$a]:-0} + 1 ))
    g="${g#!}"
    w="${g//\*\*/w1/w2.x}"; w="${w//\*/w}"
    witnesses+=("$w")
  done <<<"$globs"

  # Boundary paths and their expected single owner ("-" = no agent).
  expected=(
    "CLAUDE.md=factory-engineer" "docs/agents.md=factory-engineer" ".mcp.json=factory-engineer"
    ".claude/settings.json=factory-engineer" ".claude/hooks/guard-dangerous.sh=factory-engineer"
    ".claude/settings.local.json=-" ".claude/skills/x.md=-"
    "docs/agent-runs/README.md=-" "docs/agent-runs/phase-1/ratification.md=-"
    "docs/incidents/2026-10-27-outage.md=incident-responder"
    "docs/architecture.md=documentation-engineer" "docs/final-report.md=documentation-engineer"
    "docs/diagrams/pipeline.svg=documentation-engineer" "docs/demo-script.md=documentation-engineer"
    "README.md=documentation-engineer"
    "build.sbt=build-engineer" "project/plugins.sbt=build-engineer" "project/Dependencies.scala=build-engineer"
    ".scalafmt.conf=build-engineer" ".gitignore=build-engineer"
    "compose.yaml=build-engineer" "compose.override.yml=build-engineer" "docker-compose.yml=build-engineer"
    "packaging/Dockerfile=-" "packaging/assembly.conf=-"
    "dependency-ledger/versions.properties=dependency-updater" "dependency-ledger/versions.conf=-"
    "dependency-ledger/other/versions.properties=-"
    "reports/dependency-updates/2026-10-27.md=dependency-updater" "reports/dependency-updates/x=dependency-updater"
    "reports/deployments/2026-10-27-dev.md=deploy-engineer" "reports/releases/v0.1.0.md=deploy-engineer"
    "reports/deployments/x=deploy-engineer" "reports/releases/x=deploy-engineer"
    "reports/final-report.md=documentation-engineer" "reports/final-report.md.bak=-"
    "reports/other.md=-"
    ".claude/.last-test-run=-"
    "infra/terraform/main.tf=infra-engineer"
    "scripts/check.sh=infra-engineer" "scripts/package.sh=infra-engineer" "scripts/plan.sh=infra-engineer"
    "scripts/deploy.sh=infra-engineer" "scripts/smoke-test.sh=infra-engineer"
    "scripts/run-bounded-pipeline.sh=infra-engineer" "scripts/run-experiment.sh=infra-engineer"
    "scripts/archive-evidence.sh=infra-engineer" "scripts/cleanup.sh=infra-engineer" "scripts/rollback.sh=infra-engineer"
    "scripts/other.sh=-" "scripts/sub/plan.sh=-" ".github/workflows/terraform-plan.yml=infra-engineer" ".github/CODEOWNERS=-"
    "infra/scripts/deploy/x.sh=-"
    "modules/core/src/main/scala/Id.scala=domain-engineer" "modules/core/src/test/scala/IdSpec.scala=domain-engineer"
    "modules/hadoop/src/main/scala/Job.scala=hadoop-engineer" "modules/entity-resolution/src/test/scala/M.scala=entity-resolution-engineer"
    "modules/spark/src/main/scala/G.scala=spark-engineer" "modules/storage/src/main/scala/S.scala=storage-engineer"
    "modules/rag/src/main/scala/R.scala=rag-engineer" "modules/services/src/main/scala/A.scala=service-engineer"
    "tests/e2e/PipelineSpec.scala=test-engineer" "datasets/manifest.json=dataset-engineer"
    "experiments/e1/manifest.json=experiment-engineer" "load-tests/k6/api.js=experiment-engineer"
    "modules/core/build.sbt=-" "modules/core/project/plugins.sbt=-" "modules/spark/src/main/resources/x.sbt=-"
    "modules/core/src/main/scala/project/X.scala=domain-engineer"
  )
  declare -A bash_expected=( ["dependency-ledger/versions.properties"]="-" )   # rev. 5: no Bash writer
  paths=()
  for e in "${expected[@]}"; do paths+=("${e%%=*}"); done
  paths+=("${witnesses[@]}")

  overlaps=0; mism=0; count=0
  while IFS=$'\t' read -r p o; do
    [[ -z "$p" ]] && continue
    count=$((count+1))
    table+="OWNER: ${p} -> ${o}"$'\n'
    if [[ "$o" == *,* ]]; then err "one-writer: '${p}' has multiple owners: ${o}"; overlaps=$((overlaps+1)); fi
  done < <(bash "$scope_hook" --owners "${paths[@]}")
  for e in "${expected[@]}"; do
    p="${e%%=*}"; want="${e#*=}"
    got="$(printf '%s' "$table" | grep -F "OWNER: ${p} -> " | head -n1 | sed 's/.* -> //')"
    [[ "$got" == "$want" ]] || { err "ownership: '${p}' expected ${want}, got ${got:-<none>}"; mism=$((mism+1)); }
  done
  (( overlaps == 0 )) && pass "one-writer: ${count} witness/boundary paths checked, 0 overlaps"
  (( mism == 0 )) && pass "ownership: ${#expected[@]} boundary paths have the expected single owner (or none)"

  for n in "${!role[@]}"; do
    if [[ "$n" == code-reviewer ]]; then
      (( ${nglobs[$n]:-0} == 0 )) || err "completeness: code-reviewer must own nothing"
    else
      (( ${nglobs[$n]:-0} > 0 )) || err "completeness: ${n} has no enforced write glob"
    fi
  done
  missing=0
  while IFS= read -r a; do
    [[ -z "$a" ]] && continue
    [[ -n "${role[$a]:-}" ]] || { err "completeness: enforce-write-scope.sh agent '${a}' is not in the roster"; missing=1; }
  done < <(printf '%s\n' "$globs" | cut -f1 | sort -u)
  (( missing == 0 )) && pass "completeness: every roster agent except code-reviewer has write globs; code-reviewer has none"

  # Bash ownership consistency: the --check-owner decision (used by guard-dangerous.sh
  # layer B for subagent Bash writes) must accept exactly the expected owner.
  declare -A bash_owned=()
  for a in $(printf '%s\n' "$globs" | cut -f1 | sort -u) code-reviewer general-purpose; do
    while IFS=$'\t' read -r p verdict; do
      [[ -z "$p" ]] && continue
      [[ "$verdict" == OWNED && ",${bash_owned[$p]:-}," != *",${a},"* ]] && bash_owned["$p"]+="${bash_owned[$p]:+,}${a}"
    done < <(bash "$scope_hook" --check-owner "$a" "${paths[@]}" 2>/dev/null || true)
  done
  bmism=0
  for e in "${expected[@]}"; do
    p="${e%%=*}"; want="${e#*=}"
    want="${bash_expected[$p]:-$want}"
    got="${bash_owned[$p]:--}"
    table+="BASH-OWNER: ${p} -> ${got}"$'\n'
    [[ "$got" == "$want" ]] || { err "bash-ownership: '${p}' expected Bash writer ${want}, --check-owner accepts ${got}"; bmism=$((bmism+1)); }
  done
  (( bmism == 0 )) && pass "bash-ownership: ${#expected[@]} boundary paths: --check-owner accepts exactly the expected single owner (or none); controlled, human-only and evidence classes are decided before ownership by guard layer B (controlled files: no Bash content writes by anyone)"
  guard="${proj}/.claude/hooks/guard-dangerous.sh"
  if [[ -f "$guard" ]] && grep -q -- '--check-owner' "$guard" && grep -q 'enforce-write-scope.sh' "$guard"; then
    pass "bash-ownership: guard-dangerous.sh delegates subagent Bash write ownership to enforce-write-scope.sh --check-owner (single map)"
  else
    err "bash-ownership: guard-dangerous.sh does not delegate to enforce-write-scope.sh --check-owner"
  fi
  # revision 5: fence and ledger witnesses
  fmism=0
  for e in "plain:modules/core/build.sbt=FENCED" "plain:MODULES/Core/Project/X.scala=FENCED" "plain:dependency-ledger/versions.properties=FENCED" \
           "plain:modules/core/src/main/scala/project/X.scala=OK" "tree:.=FENCED" "tree:modules/core=FENCED" \
           "tree:modules/core/src=FENCED" "tree:modules/core/target=FENCED" "tree:datasets/raw=OK" \
           "shallow:modules/core/src=OK" "shallow:modules/core=FENCED" "shallow:.=FENCED" \
           "import:modules/core/src/x=FENCED" "import:datasets/raw=OK"; do   # revision 7: tree beneath modules/ is fenced
    m="${e%%:*}"; p="${e#*:}"; want="${p#*=}"; p="${p%=*}"
    got="$(bash "$scope_hook" --check-fenced "$m" "$p" 2>/dev/null | cut -f2 | cut -d: -f1 || true)"
    table+="FENCE: ${m} ${p} -> ${got:-<none>}"$'\n'
    [[ "$got" == "$want" ]] || { err "fence: --check-fenced ${m} '${p}' expected ${want}, got ${got:-<none>}"; fmism=1; }
  done
  printf 'lib.a/b=3.3.7\nplugin.a/c=1.13.0\n' | bash "$scope_hook" --check-ledger - >/dev/null 2>&1 || { err "ledger: valid witness rejected"; fmism=1; }
  for bad in 'lib.a/b=latest' 'lib.a/b=1.3.+' 'lib.a/b=1.0-SNAPSHOT' '# comment only'; do
    printf '%s\n' "$bad" | bash "$scope_hook" --check-ledger - >/dev/null 2>&1 && { err "ledger: invalid witness '${bad}' accepted"; fmism=1; }
  done
  grep -q -- '--check-fenced' "$guard" 2>/dev/null || { err "fence: guard-dangerous.sh does not delegate to --check-fenced"; fmism=1; }
  (( fmism == 0 )) && pass "fence/ledger: --check-fenced and --check-ledger witnesses hold; guard delegates to --check-fenced"
fi

# ---------------------------------------------------------------------------
# JSON syntax (standalone / --audit only): settings.json and .mcp.json must
# exist and parse with jq. A missing jq is a FAIL, not a skip.
# ---------------------------------------------------------------------------
json_files=("${proj}/.claude/settings.json" "${proj}/.mcp.json")
if ! command -v jq >/dev/null 2>&1; then
  err "json: jq is not installed; cannot validate ${json_files[*]##"${proj}/"}"
else
  for jf in "${json_files[@]}"; do
    rel="${jf#"${proj}/"}"
    if [[ ! -f "$jf" ]]; then
      err "json: ${rel} is missing"
    elif jq_err="$(jq empty "$jf" 2>&1)"; then
      pass "json: ${rel} parses (jq empty)"
    else
      err "json: ${rel} is invalid JSON: $(printf '%s' "$jq_err" | head -n1)"
    fi
  done
fi

# ---------------------------------------------------------------------------
# Hook scripts (standalone / --audit only): every .claude/hooks/*.sh is a
# regular file, executable, and passes bash -n. No matches is a FAIL.
# ---------------------------------------------------------------------------
hook_files=("${proj}/.claude/hooks"/*.sh)
if (( ${#hook_files[@]} == 0 )); then
  err "hooks: no .claude/hooks/*.sh files found"
else
  for hf in "${hook_files[@]}"; do
    rel="${hf#"${proj}/"}"
    hok=1
    if [[ ! -f "$hf" ]]; then err "hooks: ${rel} is not a regular file"; hok=0; fi
    if [[ ! -x "$hf" ]]; then err "hooks: ${rel} is not executable"; hok=0; fi
    if [[ -f "$hf" ]]; then
      if ! syn_err="$(bash -n "$hf" 2>&1)"; then
        err "hooks: ${rel} fails bash -n: $(printf '%s' "$syn_err" | head -n1)"; hok=0
      fi
    fi
    (( hok )) && pass "hooks: ${rel} is a regular file, executable, bash -n clean"
  done
fi

# ---------------------------------------------------------------------------
# Stop-gate invariant (standalone / --audit only): verify-tests-ran.sh accepts only
# .claude/.last-test-run (marker mtime >= newest relevant change) as evidence, never
# target/test-reports or target/streams. Its --self-test runs deterministic fixtures in
# throwaway git repos under ${TMPDIR:-/tmp}; any failure, or a missing script, is FAIL.
# ---------------------------------------------------------------------------
stop_gate="${proj}/.claude/hooks/verify-tests-ran.sh"
if [[ ! -f "$stop_gate" ]]; then
  err "stop-gate: .claude/hooks/verify-tests-ran.sh is missing"
elif st_out="$(bash "$stop_gate" --self-test 2>&1)"; then
  pass "stop-gate: verify-tests-ran.sh --self-test $(printf '%s\n' "$st_out" | grep '^RESULT:' | tail -n1)"
else
  err "stop-gate: verify-tests-ran.sh --self-test failed: $(printf '%s\n' "$st_out" | grep -E '^(FAIL|RESULT)' | tr '\n' ' ')"
fi

printf '%s' "$out"
[[ "$mode" == "audit" ]] && printf '%s' "$table"
if (( fail )); then echo "RESULT: FAIL"; exit 1; fi
echo "RESULT: PASS (${#files[@]} agent files, ${#role[@]} roster entries)"
