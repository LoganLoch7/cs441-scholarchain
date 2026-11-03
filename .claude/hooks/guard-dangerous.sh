#!/usr/bin/env bash
# guard-dangerous.sh - ScholarChain PreToolUse guard.
# Owner: factory-engineer. Lifetime: timeless. Status: PENDING human ratification.
#
# Registered in .claude/settings.json for: Bash, mcp__aws-api__*, mcp__github__*.
#
# Usage:
#   guard-dangerous.sh               hook mode: Claude Code PreToolUse JSON on stdin
#                                    exit 0 -> no objection (normal permission flow applies)
#                                    exit 2 -> block; reason on stderr is shown to Claude
#   guard-dangerous.sh --self-test   runs the embedded fixture suite through hook mode;
#                                    prints PASS/FAIL per case and a summary; exit 1 on any FAIL
#
# Fail-closed: if jq is missing or the hook input cannot be parsed, the call is blocked.
#
# Two layers of screening:
#   A. Agent-independent global rules (always on, for every session and subagent):
#      terraform/tofu/terragrunt apply, destroy, import and state mutation; force push
#      and history-destructive git; secret access; destructive AWS data/infra
#      commands; recursive deletes outside target/ or /tmp; env dumps; read-only
#      fences for the aws-api and github MCP servers.
#      These use regexes over a normalised copy of the command (quotes, backslashes and
#      backticks stripped, whitespace collapsed). They deliberately err toward false
#      positives, and they back up the settings.json deny rules (prefix deny rules are
#      bypassable by chaining, wrappers, flags and quoting).
#   B. Protected-path WRITE analysis (semantic, not mention-based): the command is
#      tokenised with python3 shlex (quotes, redirects, separators, heredocs, cd, simple
#      variable assignments and for-loops are tracked). A protected path is only
#      treated as hit when it is the TARGET of a write: a redirect target; sed -i /
#      perl -i operands; tee, rm, rmdir, unlink, shred, truncate, touch, mkdir,
#      chmod, chown, chgrp operands; cp/install/ln/rsync destinations; mv sources and
#      destinations; dd of=; find -delete / -exec roots; git checkout/restore/rm/mv/stash
#      pathspecs; inline interpreter code (python -c, node -e, perl -e, heredoc bodies)
#      that both calls a write API and names a protected path. Plain reads (cat, jq,
#      grep, head, wc, test, bash -n, python json.load, git diff/show) are allowed, and
#      redirects to non-protected targets (/tmp, the scratchpad, /dev/null) never count.
#      Protected classes:
#        controlled : CLAUDE.md, docs/agents.md, .mcp.json, .claude/**
#                     Bash writes blocked for everyone. Only exception: agent_type
#                     factory-engineer may chmod files under .claude/hooks/ (its
#                     ratified definition limits its Bash to that). Content edits to
#                     controlled files go through Write/Edit (enforce-write-scope.sh).
#        human-only : .claude/settings.local.json, ~/.claude/** - blocked for everyone.
#        evidence   : docs/agent-runs/** - human-owned; blocked for every subagent
#                     (agent_id or agent_type present). The main session (orchestrator)
#                     is not blocked, so it can assemble reports there for the human.
#      Subagent one-writer rule (B2): for every SUBAGENT (agent_type and/or agent_id
#      present), every resolved write target inside the repository must also be owned
#      by that agent under the SAME ownership map as Write/Edit. The decision is made
#      by `.claude/hooks/enforce-write-scope.sh --check-owner` (or --check-owner-tree
#      for directories, recursive deletes, moves, extraction roots and git pathspecs);
#      there is no second matrix in this file. Unknown subagent types (including
#      general-purpose) and agent_id-only subagents get NO repository Bash writes.
#      Paths outside the repository (/tmp, the scratchpad, /dev/null) are unaffected.
#      Subagent-only additions: unresolvable write targets block unless their literal
#      prefix is provably outside the repository; inline interpreter code that uses a
#      write API blocks when any path-like string literal resolves into the repository
#      outside the agent's scope; tree-wide git working-tree operations (switch, merge,
#      pull, cherry-pick, revert, stash pop/apply, reset --keep/--merge, read-tree,
#      checkout-index), git apply/am, patch, and tar/unzip extraction into the
#      repository are blocked or ownership-checked (revision 5: every session; archive
#      tools and rsync are default-denied). Otherwise the main session keeps the
#      pre-existing behaviour (protected classes only).
#      Revision 5 (PROPOSED - PENDING human ratification), every session including the
#      main session and missing/null agent_type: every write target, deletion target,
#      tree root and import landing (landing()) is decided by `enforce-write-scope.sh
#      --check-fenced` (module-local build code, the ledger); DENIED_TOOLS (archive and
#      compression tools, rsync, wget, split, csplit) are blocked outright except the
#      revision-6 inspection form; curl may write only to stdout; mutating git
#      (git_mutation()) and non-dry-run patch are blocked.
#      .claude/.last-test-run is inside the controlled class (.claude/**), so a direct
#      Bash write to it is blocked for everyone. Its only intended producer is the
#      ratified sbt markTestRun/check task, an opaque program this guard does not
#      analyse.
#      PROPOSED - PENDING human ratification: (A) one read-only inspection form,
#      `/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1
#      /ABS/ARCHIVE`, skips the subagent unzip extraction check (see inspection_form);
#      every other command is analysed exactly as before. (B) `command -v|-V NAME...`
#      is a lookup, not a wrapper; every other `command` form is still a wrapper.
#   C. Script execution authority (subagents; docs/agents.md O4 ruling): the ten
#      constitutional scripts may be executed only by the agent the ruling names, and
#      environment-taking scripts only with an approved environment (none approved:
#      O2 OPEN, so deploy, rollback and smoke-test stay BLOCKED for every agent).
#      Matching is by basename, wherever the script lives (fail-closed).
#
# Residual limits of layer B (documented, accepted, fail-closed where possible):
#   * Opaque programs are not analysed: interpreter script FILES (python3 x.py),
#     compiled binaries, make targets, sbt tasks, approved scripts, and the archive or
#     rsync commands they run internally; also the commands in docs/agents.md section 8.
#   * git apply, git am and patch are blocked for every session except git apply
#     --check/--stat/--numstat/--summary and patch --dry-run (contents not read).
#   * Write targets that cannot be resolved statically (unknown $VAR, $(...),
#     backticks, xargs input, unknown cd target) block when the command text also
#     mentions a protected path (fail-closed heuristic). For SUBAGENTS they also block
#     whenever the target could be inside the repository (its literal prefix is not
#     provably outside it). For the main session they are otherwise allowed unless
#     the command names a fence (.sbt, project/modules segments, the ledger; rev. 5).
#     xargs feeding a write-capable command is blocked for every session (rev. 5).
#   * Inline interpreter code is matched by regex for write APIs; obfuscated path
#     construction ('.cl' + 'aude', os.path.join of fragments) is not detected. For
#     subagents, path-like string literals in write-capable inline code are
#     ownership-checked, which may falsely block read-only code that both prints via a
#     write API and names a repository path outside the agent's scope (fail-closed).
#   * Opaque programs (sbt, make, interpreter script files, binaries) can write
#     anywhere the OS allows; the subagent one-writer rule covers only statically
#     visible shell writes. The settings `ask` rules, code review and the agent
#     definitions remain the backstop. In-repo build output written by sbt (target/)
#     is therefore unaffected, while a direct subagent redirect into an unowned repo
#     path (for example `sbt test > build.log` at the repo root) is blocked; redirect
#     to scratch instead.
#   * Script execution authority (C) parses the command per line and per ; && || |
#     segment; scripts launched indirectly by opaque programs, or via find -exec /
#     interpreters without naming the script, are not detected.
#   * A quoted word made only of shell operator characters (for example ">") is
#     indistinguishable from an operator after tokenisation and may cause a false block.
#   * If python3 is unavailable or the analyser errors, the command is blocked when it
#     mentions a protected path and allowed otherwise (layer A still applies).
#   * Layer A secret rules are mention-based: a read-only command that merely names
#     .env, id_rsa, *.pem, *.key or .aws/credentials is blocked (intentional).
#
# agent_type / agent_id (UNVERIFIED at runtime):
#   The installed Claude Code 2.1.311 binary documents two optional hook-input fields:
#   agent_id ("present only when the hook fires from within a subagent") and
#   agent_type (present in a subagent alongside agent_id, or on the main thread of a
#   session started with --agent). This is documentation embedded in the binary, not
#   an observed stdin capture. Interpretation used here:
#     * neither field present -> main (orchestrator) session: layers A and B apply,
#       per-agent fences do not.
#     * agent_id present, agent_type absent -> unknown subagent: layers A and B apply,
#       and it is treated as a subagent for the evidence class.
#     * agent_type present -> the per-agent fences below also apply.
#   If Claude Code omitted both fields for subagent calls, subagents would look like
#   the main session: layers A and B (all agent-independent safety rules) still apply,
#   but the per-agent Bash fences would silently not. Safety therefore never depends
#   solely on agent_type. A fresh-session probe must verify the fields
#   (docs/agents.md, post-ratification probes).
set -euo pipefail

SELF="${BASH_SOURCE[0]}"

SCOPE_HOOK="$(dirname "$SELF")/enforce-write-scope.sh"

# PENDING human ratification (human-specified 2026-10-27): scripts deploy-engineer and
# incident-responder may execute. Execution additionally requires the first argument
# to be an approved environment. No environment names have been specified by the
# human (docs/agents.md O2, OPEN), so the environment list is EMPTY and script
# execution by both agents stays BLOCKED (fail-closed).
APPROVED_SCRIPTS=(scripts/deploy.sh scripts/smoke-test.sh scripts/rollback.sh)
INCIDENT_APPROVED_SCRIPTS=(scripts/rollback.sh scripts/smoke-test.sh)
APPROVED_ENVIRONMENTS=()

# Execution authority for the ten constitutional scripts (human ruling O4,
# 2026-10-27, PENDING ratification). Matched by basename. Main session: unchanged
# (settings `ask` rules require human confirmation).
#   check.sh, package.sh, plan.sh          infra-engineer (non-destructive; later gates)
#   smoke-test.sh                          deploy-engineer (approved deployment) or
#                                          incident-responder (approved rollback); env
#   deploy.sh                              deploy-engineer; approved environment
#   rollback.sh                            incident-responder; deploy-engineer as its
#                                          rollback gate; approved environment
#   run-experiment.sh                      experiment-engineer only under a later
#                                          approved work order and cost gate; no gate
#                                          mechanism exists, so BLOCKED
#   cleanup.sh, run-bounded-pipeline.sh,   HUMAN-ONLY (no agent)
#   archive-evidence.sh
CONSTITUTIONAL_SCRIPTS=(check.sh package.sh plan.sh deploy.sh smoke-test.sh run-bounded-pipeline.sh
  run-experiment.sh archive-evidence.sh cleanup.sh rollback.sh)

# Revision 5: when layer B cannot run, commands naming a fence, a denied tool, git or
# patch fail closed for every session.
FENCE_FALLBACK_RE='\.sbt([^[:alnum:]_]|$)|(^|[^[:alnum:]_-])(project|modules|dependency-ledger|tar|gtar|bsdtar|unzip|7z|7za|7zr|7zz|cpio|pax|jar|zip|gzip|gunzip|bzip2|bunzip2|xz|unxz|lzma|unlzma|zstd|unzstd|lz4|unlz4|lzip|brotli|compress|uncompress|pigz|unpigz|pbzip2|lzop|rsync|wget|split|csplit|git|patch)(/|$|[^[:alnum:]_-])|versions\.properties'

block() {
  printf 'BLOCKED by .claude/hooks/guard-dangerous.sh: %s\n' "$1" >&2
  printf 'Do not retry or work around this. Report it to the orchestrator for human escalation (docs/agents.md, Escalation rules).\n' >&2
  exit 2
}

# ---------------------------------------------------------------------------
# Layer B analyser (python3, stdlib only). argv: proj cwd agent_type agent_id.
# Command text on stdin. Prints a block reason, or nothing when no protected
# path is written. Never writes anything.
# ---------------------------------------------------------------------------
read -r -d '' PY_WRITES <<'PYEOF' || true
import glob, os, re, shlex, stat, subprocess, sys

proj = os.path.realpath(sys.argv[1])
cwd0 = sys.argv[2] or proj
agent = sys.argv[3]
agent_id = sys.argv[4]
scope_hook = sys.argv[5] if len(sys.argv) > 5 else ''
SUB = bool(agent or agent_id)   # any subagent (or a `claude --agent` main thread)
home = os.path.expanduser('~')
raw = sys.stdin.read()
owner_cache = {}
fence_cache = {}

MENTION = re.compile(r'(CLAUDE\.md|docs/agents\.md|\.mcp\.json|\.claude(/|\b)|docs/agent-runs|settings\.local\.json)')
# names of the agent-independent fences; like MENTION, only used to fail closed on
# unresolvable targets in the main session (revision 5)
FENCE_MENTION = re.compile(r'\.sbt\b|(^|[\s/\'"=:])(project|modules|dependency-ledger)(/|$|[\s\'";&|)])|versions\.properties', re.I)
# revision 5: archive/compression tools and rsync are default-denied for every session
DENIED_TOOLS = {'tar', 'gtar', 'bsdtar', 'unzip', '7z', '7za', '7zr', '7zz', 'cpio', 'pax', 'jar', 'zip',
                'gzip', 'gunzip', 'bzip2', 'bunzip2', 'xz', 'unxz', 'lzma', 'unlzma', 'zstd', 'unzstd',
                'lz4', 'unlz4', 'lzip', 'brotli', 'compress', 'uncompress', 'pigz', 'unpigz', 'pbzip2', 'lzop',
                'rsync', 'wget', 'split', 'csplit'}   # tools whose output paths use bases this guard does not model
CURL_WRITES = ('--output', '--remote-', '--dump-header', '--cookie-jar', '--trace', '--stderr', '--etag-save',
               '--libcurl', '--create-dirs', '--config', '--hsts', '--alt-svc')
ASSIGN = re.compile(r'^([A-Za-z_][A-Za-z0-9_]*)=(.*)$', re.S)
VARREF = re.compile(r'\$\{([A-Za-z_][A-Za-z0-9_]*)\}|\$([A-Za-z_][A-Za-z0-9_]*)')
PUNCT = set(';&|<>()\n')
KEYWORDS = {'do', 'then', 'else', 'elif', 'if', 'while', 'until', '!', '{', '}', 'done', 'fi', 'esac', 'time'}
INTERP = re.compile(r'^(python[0-9.]*|pypy[0-9.]*|node|nodejs|deno|bun|ruby|perl|php|lua|Rscript|tclsh|osascript)$')
SHELLS = {'sh', 'bash', 'zsh', 'dash', 'ksh'}
WRITE_CMDS = {'rm', 'rmdir', 'unlink', 'shred', 'truncate', 'touch', 'mkdir', 'chmod', 'chown', 'chgrp',
              'setfacl', 'chattr', 'tee', 'cp', 'install', 'ln', 'mv', 'dd', 'sed', 'perl', 'patch', 'mkfifo'}
WRITE_API = re.compile(
    r"""open\s*\(\s*[^,()]+,\s*(mode\s*=\s*)?['"][rbt]*[wax+]"""
    r"""|mode\s*=\s*['"][rbt]*[wax+]|\.open\s*\(\s*['"][rbt]*[wax+]"""
    r"""|write_text|write_bytes|\.write\s*\(|writelines|\.touch\s*\("""
    r"""|os\.(remove|unlink|rename|replace|rmdir|removedirs|chmod|chown|truncate|link|symlink|makedirs|mkdir|utime|system|popen)"""
    r"""|shutil\.|rmtree|\bunlink\b|\brename\b|subprocess|\bsystem\s*\(|\bexec[a-z]*\s*\(|child_process"""
    r"""|writeFile|appendFile|rmSync|renameSync|copyFile|truncateSync|chmodSync|createWriteStream"""
    r"""|File\.(write|delete|rename|open|chmod)|FileUtils|IO\.write"""
    r"""|open\s*\(?\s*[\w$]+\s*,\s*['"]\s*(\+?>|\+<)|open\s*\(?\s*[\w$]+\s*,\s*['"]\s*>""", re.I)
# Backtick command substitution is a shell-out only in perl, ruby and php (not python/node).
BACKTICK_SHELLOUT = re.compile(r'`[^`]+`')
BACKTICK_LANGS = {'perl', 'ruby', 'php'}

class Block(Exception):
    pass

roots = {
    'human': [os.path.join(home, '.claude'), os.path.join(proj, '.claude', 'settings.local.json')],
    'controlled': [os.path.join(proj, 'CLAUDE.md'), os.path.join(proj, 'docs', 'agents.md'),
                   os.path.join(proj, '.mcp.json'), os.path.join(proj, '.claude')],
    'evidence': [os.path.join(proj, 'docs', 'agent-runs')],
}

def under(p, r):
    return p == r or p.startswith(r + os.sep)

def classify(p, ancestor):
    """Return (class, display path, via_ancestor) or None. Most restrictive first."""
    p = os.path.realpath(p)
    for cls in ('human', 'controlled', 'evidence'):
        for r in roots[cls]:
            if under(p, r):
                return cls, os.path.relpath(p, proj) if under(p, proj) else p, False
    if ancestor:
        for cls in ('human', 'controlled', 'evidence'):
            for r in roots[cls]:
                if r.startswith(p.rstrip(os.sep) + os.sep):
                    return cls, os.path.relpath(r, proj) if under(r, proj) else r, True
    return None

def owner_check(op, p, tree=False):
    """Subagent one-writer rule: an in-repo write target must be owned by the agent
    under enforce-write-scope.sh's ownership map (the single authoritative map)."""
    if not SUB:
        return
    rp = os.path.realpath(p)
    if not under(rp, proj):
        return
    rel = os.path.relpath(rp, proj)
    if not agent:
        raise Block("subagent without agent_type (agent_id only) has no repository write authority ('%s' via %s; fail-closed)." % (rel, op))
    mode = '--check-owner-tree' if (tree or rel == '.' or os.path.isdir(rp)) else '--check-owner'
    key = (mode, rel)
    if key not in owner_cache:
        try:
            r = subprocess.run(['bash', scope_hook, mode, agent, rel], stdin=subprocess.DEVNULL,
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE, universal_newlines=True, timeout=30)
            msg = r.stdout.strip().split('\t', 1)[-1] if r.stdout.strip() else (r.stderr.strip() or 'no decision')
            owner_cache[key] = (r.returncode, msg)
        except Exception as e:
            owner_cache[key] = (99, 'ownership decision unavailable (%s)' % type(e).__name__)
    rc, msg = owner_cache[key]
    if rc != 0:
        raise Block("Bash write to '%s' (%s) is outside %s's write scope (%s). Subagent Bash writes obey the same one-writer ownership map as Write/Edit (enforce-write-scope.sh); route the change to the owning agent." % (rel, op, agent, msg))

def fence_check(op, p, mode):
    """Agent-independent fences (every session), decided by enforce-write-scope.sh
    --check-fenced on the absolute path (lexical / resolved / partially resolved)."""
    key = (mode, p)
    if key not in fence_cache:
        try:
            r = subprocess.run(['bash', scope_hook, '--check-fenced', mode, p], stdin=subprocess.DEVNULL,
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE, universal_newlines=True, timeout=30,
                               env=dict(os.environ, CLAUDE_PROJECT_DIR=sys.argv[1]))
            fence_cache[key] = (r.returncode, r.stdout.strip().split('\t', 1)[-1] if r.stdout.strip() else (r.stderr.strip() or 'no decision'))
        except Exception as e:
            fence_cache[key] = (99, 'fence decision unavailable (%s)' % type(e).__name__)
    rc, msg = fence_cache[key]
    if rc != 0:
        rp = os.path.realpath(p)
        raise Block("Bash write to '%s' (%s) is denied for every session: %s" % (os.path.relpath(rp, proj) if under(rp, proj) else p, op, msg))

def decide(op, p, ancestor=False, imp=False):
    """imp: p receives an uninspected tree (recursive copy or move, symlink, clone); it is
    checked as an ancestor of every protected path and with the import fence."""
    c = classify(p, ancestor or imp)
    if not c:
        fence_check(op, p, 'import' if imp else ('tree' if ancestor else 'plain'))
        owner_check(op, p, ancestor or imp)
        return
    cls, rel, via = c
    if cls == 'human':
        raise Block("'%s' is human-only (.claude/settings.local.json, ~/.claude/**); no session or agent may modify it (%s)." % (rel, op))
    if cls == 'controlled':
        if rel == os.path.join('.claude', '.last-test-run'):
            raise Block("'.claude/.last-test-run' is a generated test marker; only the ratified sbt markTestRun/check task may produce it after successful tests. No session or agent writes it directly (%s)." % op)
        if (agent == 'factory-engineer' and op == 'chmod' and not via
                and (rel == '.claude/hooks' or rel.startswith('.claude/hooks/'))):
            return
        if agent == 'factory-engineer':
            raise Block("factory-engineer edits controlled files only with the Write/Edit tools; its Bash may only chmod files under .claude/hooks/ ('%s' via %s)." % (rel, op))
        raise Block("only factory-engineer may modify CLAUDE.md, docs/agents.md, .claude/** or .mcp.json ('%s' via %s)." % (rel, op))
    if cls == 'evidence' and (agent or agent_id):
        raise Block("docs/agent-runs/** is human-owned evidence; no agent may write it ('%s' via %s)." % (rel, op))

def could_be_in_repo(word, ctx):
    """For an unresolvable target: False only when its literal prefix is provably
    outside the repository."""
    w = word
    for _ in range(4):
        m = re.match(r'^\$\{?([A-Za-z_][A-Za-z0-9_]*)\}?', w)
        if not (m and ctx is not None and m.group(1) in ctx.partial):
            break
        w = ctx.partial[m.group(1)] + w[m.end():]
    if w == '~' or w.startswith('~/'):
        w = home + w[1:]
    cut = len(w)
    for ch in ('$', '`'):
        i = w.find(ch)
        if i >= 0:
            cut = min(cut, i)
    pre = w[:cut]
    if not pre.startswith('/'):
        if ctx is None or ctx.cwd is None:
            return True
        pre = os.path.join(ctx.cwd, pre)
    d = pre if pre.endswith('/') else pre[:pre.rfind('/') + 1]
    d = os.path.realpath(d or '/')
    return under(proj, d) or under(d, proj)

def unknown(op, word, ctx=None):
    if MENTION.search(raw):
        raise Block("write target '%s' (%s) cannot be resolved statically, and the command mentions a protected path (fail-closed heuristic). Split the command or use literal paths." % (word, op))
    if SUB and could_be_in_repo(word, ctx):
        raise Block("subagent write target '%s' (%s) cannot be resolved statically and could be inside the repository (fail-closed). Use a literal path inside your own write scope, or a literal scratch path outside the repository." % (word, op))
    if FENCE_MENTION.search(raw) and could_be_in_repo(word, ctx):
        raise Block("write target '%s' (%s) cannot be resolved statically, and the command names module-local build code or the dependency ledger (fail-closed heuristic, every session). Use literal paths." % (word, op))

def unknown_tree(op, word, ctx=None):
    """Unresolvable landing of an uninspected tree: blocked for every session unless
    provably outside the repository."""
    if could_be_in_repo(word, ctx):
        raise Block("the destination '%s' of %s cannot be resolved statically and could be inside the repository; an uninspected tree may not land there in any session (fail-closed)." % (word, op))

def strip_heredocs(s):
    pat = re.compile(r'<<(-?)\s*(["\']?)([A-Za-z_][A-Za-z0-9_]*)\2')
    out, bodies, i = '', [], 0
    while True:
        m = pat.search(s, i)
        if not m:
            return out + s[i:], bodies
        if m.start() > 0 and s[m.start() - 1] == '<':
            out += s[i:m.end()]; i = m.end(); continue
        nl = s.find('\n', m.end())
        if nl < 0:
            return out + s[i:], bodies
        delim, dash = m.group(3), m.group(1) == '-'
        j, end, after = nl + 1, None, len(s)
        while j <= len(s):
            k = s.find('\n', j)
            line = s[j:] if k < 0 else s[j:k]
            if (line.lstrip('\t') if dash else line) == delim:
                end, after = j, (len(s) if k < 0 else k)
                break
            if k < 0:
                break
            j = k + 1
        bodies.append(s[nl + 1:] if end is None else s[nl + 1:end])
        out += s[i:m.start()] + ' << __HEREDOC_%d__ ' % (len(bodies) - 1) + s[m.end():nl]
        i = after

def tokenize(s):
    lx = shlex.shlex(s, posix=True, punctuation_chars=';&|<>()\n')
    lx.whitespace = ' \t\r'
    lx.commenters = ''
    lx.whitespace_split = True
    return list(lx)

def segments(toks):
    segs, cur = [], {'words': [], 'redirs': [], 'heredocs': []}
    i = 0
    while i < len(toks):
        t = toks[i]
        if t and all(ch in PUNCT for ch in t):
            if '>' in t:
                nxt = toks[i + 1] if i + 1 < len(toks) else ''
                if t.endswith('&') and (nxt.isdigit() or nxt == '-'):
                    i += 2; continue
                if nxt and not all(ch in PUNCT for ch in nxt):
                    cur['redirs'].append(nxt); i += 2; continue
                i += 1; continue
            if '<' in t:
                nxt = toks[i + 1] if i + 1 < len(toks) else ''
                m = re.match(r'^__HEREDOC_(\d+)__$', nxt)
                if m:
                    cur['heredocs'].append(int(m.group(1)))
                i += 2; continue
            segs.append(cur)
            cur = {'words': [], 'redirs': [], 'heredocs': []}
            i += 1; continue
        cur['words'].append(t)
        i += 1
    segs.append(cur)
    return segs

class Ctx:
    def __init__(self, cwd, vars_, partial=None):
        self.cwd = cwd
        self.vars = vars_
        # literal (unexpanded) values of variables whose value could not be resolved;
        # used only to judge whether an unresolvable subagent target could be in-repo
        self.partial = partial if partial is not None else {}

def expand(word, ctx):
    """Return a list of absolute candidate paths, or None if unresolvable."""
    w = word
    if w == '~' or w.startswith('~/'):
        w = home + w[1:]
    known = {'HOME': [home], 'CLAUDE_PROJECT_DIR': [proj], 'TMPDIR': [os.environ.get('TMPDIR', '/tmp')]}
    if ctx.cwd is not None:
        known['PWD'] = [ctx.cwd]
    known.update(ctx.vars)
    vals = [w]
    for _ in range(4):
        nv = []
        for v in vals:
            m = VARREF.search(v)
            if not m:
                nv.append(v); continue
            name = m.group(1) or m.group(2)
            if name not in known:
                return None
            for rep in known[name]:
                nv.append(v[:m.start()] + rep + v[m.end():])
        vals = nv[:64]
    out = []
    for v in vals:
        if '$' in v or '`' in v or v == '':
            return None
        if not v.startswith('/'):
            if ctx.cwd is None:
                return None
            v = os.path.join(ctx.cwd, v)
        v = os.path.normpath(v)
        if any(ch in v for ch in '*?['):
            g = glob.glob(v)
            out.extend(g if g else [v])
        else:
            out.append(v)
    return out

def target(op, word, ctx, ancestor=False, imp=False):
    ps = expand(word, ctx)
    if ps is None:
        if imp:
            unknown_tree(op, word, ctx)
        unknown(op, word, ctx); return
    for p in ps:
        decide(op, p, ancestor, imp)

def inplace_backup(op, args, files, ctx, flag):
    """sed -i[SUF] / --in-place=SUF, perl -i[SUF]: the backup name FILE+SUF is a write target;
    a suffix with '*' or '/' names the backup through a pattern or another directory
    (resolved against the file's directory, not the cwd), so it fails closed (rev. 5)."""
    for a in args:
        suf = a.split('=', 1)[1] if a.startswith('--in-place=') else (a[a.index(flag) + 1:] if re.match(r'^-[a-zA-Z]*' + flag, a) else '')
        if suf and ('*' in suf or '/' in suf):
            raise Block("%s backup suffix '%s' names files relative to each edited file's directory; blocked for every session (fail-closed)." % (op, suf))
        for f in (files if suf else []):
            target(op + ' backup', f + suf, ctx)

def nonopt(args, takes_arg=()):
    out, i, endopt = [], 0, False
    while i < len(args):
        a = args[i]
        if not endopt and a == '--':
            endopt = True
        elif not endopt and a in takes_arg:
            i += 1
        elif not endopt and a.startswith('-') and a != '-':
            pass
        else:
            out.append(a)
        i += 1
    return out

def optval(args, short, long_):
    for i, a in enumerate(args):
        if a == short or a == long_:
            return args[i + 1] if i + 1 < len(args) else None
        if long_ and a.startswith(long_ + '='):
            return a.split('=', 1)[1]
    return None

def is_dir(word, ctx):
    ps = expand(word, ctx)
    return bool(ps) and len(ps) == 1 and (word.endswith('/') or os.path.isdir(ps[0]))

# (A) Narrow read-only inspection exception (PROPOSED - PENDING human ratification).
# Exactly one form is recognised, as a whole simple command with no assignment,
# wrapper, heredoc or expansion:
#   /usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 /ABS/ARCHIVE
# (the four `-u NAME` pairs in any order, each name once). -Z1 is zipinfo mode
# printing member names only: zipinfo has no extraction or timestamp option, and with
# the four variables removed no option can be injected. When the form matches, the
# unzip extraction check is skipped; redirects were already checked by analyze(). The
# executables must be regular root-owned files that are not group/world-writable, in
# root-owned directories that are not group/world-writable up to /. Anything else
# falls through to the unchanged original analysis.
INSPECT_ENV = '/usr/bin/env'
INSPECT_UNZIP = '/usr/bin/unzip'
INSPECT_CLEAR = ('UNZIP', 'UNZIPOPT', 'ZIPINFO', 'ZIPINFOOPT')

def root_trusted(path):
    try:
        st = os.lstat(path)
        if not stat.S_ISREG(st.st_mode) or st.st_uid != 0 or st.st_mode & 0o022:
            return False
        d = os.path.dirname(path)
        while True:
            sd = os.lstat(d)
            if not stat.S_ISDIR(sd.st_mode) or sd.st_uid != 0 or sd.st_mode & 0o022:
                return False
            if d == '/':
                return True
            d = os.path.dirname(d)
    except OSError:
        return False

def inspection_form(words, seg):
    if seg['heredocs'] or len(words) != 12 or words[0] != INSPECT_ENV:
        return False
    if words[1:9:2] != ['-u'] * 4 or sorted(words[2:10:2]) != sorted(INSPECT_CLEAR):
        return False
    if words[9] != INSPECT_UNZIP or words[10] != '-Z1':
        return False
    a = words[11]
    if not a.startswith('/') or re.search(r'[$`*?\[\]{}~\\\'"]', a) or '..' in a.split('/'):
        return False
    return root_trusted(INSPECT_ENV) and root_trusted(INSPECT_UNZIP)

CODE_LITERAL = re.compile(r"'([^'\n]*)'|\"([^\"\n]*)\"")
PATHLIKE = re.compile(r'^[A-Za-z0-9_./~+-]+$')

def code_check(code, op, lang='', ctx=None):
    writes = WRITE_API.search(code) or (lang in BACKTICK_LANGS and BACKTICK_SHELLOUT.search(code))
    if code and writes and MENTION.search(code):
        raise Block("inline %s code writes files and names a protected path (CLAUDE.md, docs/agents.md, .claude/**, .mcp.json, docs/agent-runs/**)." % op)
    if code and writes:
        # every path-like string literal is decided as a write target: fences for every
        # session (rev. 5), ownership for subagents (mention-based, fail-closed heuristic)
        for m in CODE_LITERAL.finditer(code):
            s = m.group(1) if m.group(1) is not None else m.group(2)
            if not s or not PATHLIKE.match(s) or set(s) <= set('.') or ('/' not in s and '.' not in s):
                continue
            lctx = ctx if ctx is not None else Ctx(cwd0, {})
            ps = expand(s, lctx)
            if ps is None:
                unknown('inline %s code' % op, s, lctx)
                continue
            for p in ps:
                decide('inline %s code' % op, p)

def tree_source(c, s, ctx, shorts, longs):
    """Can source s bring an uninspected tree to its landing location? (cp, mv, ln -s)"""
    if c == 'install' or c == 'ln' and not ('s' in shorts or '--symbolic' in longs):
        return False
    if c == 'cp' and not (set(shorts) & set('rRa') or {'--recursive', '--archive'} & set(longs)):
        return False
    if c == 'ln' and not s.startswith('/'):
        return True   # a relative link target resolves against the link's directory
    ps = expand(s, ctx)
    return ps is None or not all(os.path.isfile(p) for p in ps)

def landing(dest, s, dest_dir, longs):
    """Where source s lands for cp/mv/ln (docs/agents.md section 8 landing rule)."""
    b = os.path.basename(s.rstrip('/'))
    return dest if '--parents' in longs or not dest_dir or not b or b == '.' else os.path.join(dest, b)

def pathspec(op, a, ctx):
    """git pathspec as a tree target: ':' magic spans the root, a wildcard its literal prefix dir."""
    if a.startswith(':'):
        return decide(op, proj, ancestor=True)
    m = re.search(r'[*?\[]', a)
    target(op, (a[:m.start()][:a[:m.start()].rfind('/') + 1] or '.') if m else a, ctx, ancestor=True)

GIT_MUTATING = {'switch', 'merge', 'pull', 'cherry-pick', 'revert', 'am', 'read-tree', 'checkout-index', 'bisect', 'merge-file'}

def git_mutation(sub, rest):
    """True for a working-tree-mutating git operation (rev. 5, every session)."""
    first = rest[0] if rest else ''
    if (sub in GIT_MUTATING or sub == 'checkout' and rest
            or sub == 'restore' and not ({'--staged', '-S'} & set(rest) and not {'--worktree', '-W'} & set(rest))
            or sub == 'stash' and first not in ('list', 'show', 'create', 'store', 'drop', 'clear')
            or sub == 'reset' and {'--keep', '--merge'} & set(rest)
            or sub == 'sparse-checkout' and first in ('set', 'add', 'reapply', 'disable', 'init')
            or sub == 'lfs' and first in ('pull', 'checkout')
            or sub == 'submodule' and [a for a in rest if not a.startswith('-')][:1] not in ([], ['status'], ['summary'])):
        return True
    return sub == 'apply' and not ({'--check', '--stat', '--numstat', '--summary'} & set(rest)
                                   and not any(a.split('=', 1)[0] in ('--index', '--cached', '-3', '--3way', '--apply',
                                               '--build-fake-ancestor', '--intent-to-add', '-N') for a in rest))

def command(words, ctx, seg, bodies, depth, xargs=False):
    assigned = bool(words) and ASSIGN.match(words[0]) is not None   # (A)
    # leading assignments
    while words and ASSIGN.match(words[0]):
        name, val = ASSIGN.match(words[0]).groups()
        if val.endswith('$') or val == '':
            pass  # VAR=$(...) handled by prescan (mktemp) or stays unknown
        else:
            ps = expand(val, Ctx(ctx.cwd, ctx.vars)) if ('/' in val or '$' in val or val.startswith('~') or val.startswith('.')) else [val]
            if ps is None:
                ctx.vars.pop(name, None)
                ctx.partial[name] = val
            else:
                ctx.partial.pop(name, None)
                ctx.vars[name] = [p if p.startswith('/') else os.path.join(ctx.cwd or proj, p) for p in ps]
        words = words[1:]
    while words and words[0] in KEYWORDS:
        words = words[1:]
    if not assigned and not xargs and inspection_form(words, seg):   # (A) exact form only
        return
    if words and words[0] == 'for' and len(words) >= 3 and words[2] == 'in':
        vals = []
        for w in words[3:]:
            e = expand(w, ctx)
            if e is None:
                ctx.vars.pop(words[1], None); return
            vals.extend(e)
        ctx.vars[words[1]] = vals
        return
    if words and ((words[0] == 'set' and len(words) == 1)
                  or (words[0] in ('export', 'declare', 'typeset') and all(w in ('-p', '-x', '-px', '-xp') for w in words[1:]))):
        raise Block("dumping the environment (bare set/export/declare -p) can expose secrets.")
    if words and words[0] in ('export', 'declare', 'local', 'readonly', 'typeset'):
        return command([w for w in words[1:] if not w.startswith('-')], ctx, seg, bodies, depth, xargs)
    if not words:
        return
    if words[0].startswith('#'):
        return
    # wrappers
    while words:
        c = os.path.basename(words[0])
        if c in ('sudo', 'doas'):
            words = words[1:]
            while words and words[0].startswith('-'):
                words = words[2:] if words[0] in ('-u', '-g', '-C', '-D', '-h', '-p') else words[1:]
        elif c == 'env':
            words = words[1:]
            while words and (words[0].startswith('-') or ASSIGN.match(words[0])):
                if words[0] in ('-u', '-C', '-S'):
                    if words[0] == '-C' and len(words) > 1:
                        e = expand(words[1], ctx); ctx = Ctx(e[0] if e else None, ctx.vars)
                    words = words[2:]
                else:
                    words = words[1:]
        elif (c == 'command' and len(words) >= 3 and words[1] in ('-v', '-V')
              and all(re.match(r'^[A-Za-z0-9_.+/][A-Za-z0-9_.+/-]*$', w) for w in words[2:])):
            return  # (B) `command -v|-V NAME...` only looks names up (help command)
        elif c in ('nohup', 'command', 'builtin', 'exec', 'time', 'nice', 'stdbuf', 'ionice', 'setsid', 'chronic', 'unbuffer', 'busybox'):
            words = words[1:]
            while words and words[0].startswith('-'):
                words = words[2:] if words[0] in ('-n', '-c') else words[1:]
        elif c == 'timeout':
            words = words[1:]
            while words and words[0].startswith('-'):
                words = words[2:] if words[0] in ('-s', '-k', '--signal', '--kill-after') else words[1:]
            words = words[1:]
        elif c == 'xargs':
            xargs = True
            words = words[1:]
            while words and words[0].startswith('-'):
                words = words[2:] if words[0] in ('-I', '-n', '-P', '-d', '-a', '-E', '-L', '-s') else words[1:]
        else:
            break
    if not words:
        return
    c, args = os.path.basename(words[0]), words[1:]

    cn = c.lower()[:-4] if c.lower().endswith('.exe') else c.lower()
    if cn in DENIED_TOOLS:   # rev. 5 default-deny; the only exception is inspection_form (above)
        raise Block("%s is blocked for every Claude session (archive/compression tools, rsync, wget, split and csplit can execute commands, overwrite targets or delete sources through options resolved against bases this guard does not model). The only archive exception is the exact revision-6 form /usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 /ABSOLUTE/ARCHIVE; `command -v|-V` lookups stay allowed. A human may run it in their own terminal." % c)
    if xargs and c in WRITE_CMDS:   # rev. 5: unresolvable targets of a write command, every session
        unknown('xargs ' + c, '<stdin>')
        raise Block("xargs feeds unresolvable targets to %s; blocked for every session (fail-closed). Use literal paths." % c)

    if c in ('cd', 'pushd'):
        dest = nonopt(args)
        e = expand(dest[0], ctx) if dest else [home]
        ctx.cwd = e[0] if e and len(e) == 1 else None
        return
    if c in SHELLS:
        for i, a in enumerate(args):
            if re.match(r'^-[a-zA-Z]*c[a-zA-Z]*$', a) and i + 1 < len(args):
                analyze(args[i + 1], Ctx(ctx.cwd, dict(ctx.vars)), depth + 1)
                return
        if seg['heredocs'] and not nonopt(args):
            for h in seg['heredocs']:
                analyze(bodies[h], Ctx(ctx.cwd, dict(ctx.vars)), depth + 1)
        return
    if c == 'eval':
        analyze(' '.join(args), Ctx(ctx.cwd, dict(ctx.vars)), depth + 1)
        return
    if INTERP.match(c):
        flags = {'python': 'c', 'pypy': 'c', 'node': 'ep', 'nodejs': 'ep', 'deno': 'e', 'bun': 'e',
                 'ruby': 'e', 'perl': 'eE', 'php': 'r', 'lua': 'e', 'Rscript': 'e', 'tclsh': '', 'osascript': 'e'}
        key = re.sub(r'[0-9.]+$', '', c)
        fl = flags.get(key, 'ce')
        code = []
        for i, a in enumerate(args):
            if (re.match(r'^-[a-zA-Z]+$', a) and a[-1] in fl or a in ('--eval', '--print')) and i + 1 < len(args):
                code.append(args[i + 1])
        for h in seg['heredocs']:
            code.append(bodies[h])
        code_check('\n'.join(code), c, key, ctx)
        if key == 'perl' and any(re.match(r'^-[a-zA-Z]*i', a) for a in args):
            skip = set(i + 1 for i, a in enumerate(args) if re.match(r'^-[a-zA-Z]*[eE]$', a))
            for i, a in enumerate(args):
                if i not in skip and not a.startswith('-'):
                    target('perl -i', a, ctx)
            inplace_backup('perl -i', args, [a for i, a in enumerate(args) if i not in skip and not a.startswith('-')], ctx, 'i')
        return
    if c == 'sed':
        if any(re.match(r'^-[a-zA-Z]*i', a) or a.startswith('--in-place') for a in args):
            ops = nonopt(args, ('-e', '-f', '--expression', '--file', '-l'))
            has_script_opt = any(a in ('-e', '-f', '--expression', '--file') or a.startswith('--expression=')
                                 or a.startswith('--file=') or re.match(r'^-[a-zA-Z]*[ef]$', a) for a in args)
            if not has_script_opt and not SUB:
                pass  # main session: unchanged (the script operand never classifies as protected)
            elif not has_script_opt:
                ops = ops[1:]  # the first operand is the sed script, not a file
            for a in ops:
                target('sed -i', a, ctx)
            inplace_backup('sed -i', args, ops if has_script_opt or SUB else ops[1:], ctx, 'i')
        return
    if c in ('awk', 'gawk'):   # every session (rev. 5; previously subagents only)
        if any(a in ('-i', '--include') for a in args) and 'inplace' in args or any(a in ('-iinplace', '--include=inplace') for a in args):
            rest_args, skip = [], False
            for i, a in enumerate(args):
                if skip:
                    skip = False; continue
                if a in ('-i', '--include') and i + 1 < len(args) and args[i + 1] == 'inplace':
                    skip = True; continue
                if a in ('-iinplace', '--include=inplace'):
                    continue
                rest_args.append(a)
            ops = nonopt(rest_args, ('-f', '-v', '-F', '-i', '--include', '--file', '--assign', '--field-separator'))
            if not any(a in ('-f', '--file') or a.startswith('--file=') for a in args):
                ops = ops[1:]  # program text
            if any('suffix' in a.lower() for a in args):   # rev. 5: backup names not modelled
                raise Block("awk -i inplace with a backup suffix variable is blocked for every session (fail-closed).")
            for a in ops:
                target('awk -i inplace', a, ctx)
        return
    if c == 'curl' and any(a.startswith(CURL_WRITES) or not a.startswith('--') and re.match(r'^-[A-Za-z0-9]+$', a)
                           and set(a[1:]) & set('oODcJK') for a in args):
        # rev. 5: curl may write only to stdout (redirects are checked); its file options
        # resolve against --output-dir, which this guard does not model -> fail closed
        raise Block("curl file-writing options (-o/-O/-J/-D/-c/-K, --output*, --remote-*, --create-dirs, --config ...) are blocked for every session; write to stdout and redirect to a literal path.")
    if c == 'tee':
        for a in nonopt(args):
            target('tee', a, ctx)
        return
    if c in ('cp', 'install', 'ln', 'mv'):   # rev. 5: rsync is default-denied, not parsed
        takes = {'cp': ('-t', '-S', '--target-directory', '--suffix'),
                 'install': ('-m', '-o', '-g', '-t', '-S', '--mode', '--owner', '--group', '--target-directory'),
                 'ln': ('-t', '-S', '--target-directory', '--suffix'),
                 'mv': ('-t', '-S', '--target-directory', '--suffix')}[c]
        ops = nonopt(args, takes)
        tdir = optval(args, '-t', '--target-directory')
        if c == 'install' and ('-d' in args or '--directory' in args):
            for a in ops:
                target('install -d', a, ctx)
            return
        if tdir is not None:
            dest, srcs = tdir, ops
        elif c == 'ln' and len(ops) == 1:
            dest, srcs = '.', ops
        elif ops:
            dest, srcs = ops[-1], ops[:-1]
        else:
            return
        target(c, dest, ctx)
        if is_dir(dest, ctx) or c == 'ln' and dest == '.':
            for s in srcs:
                target(c, os.path.join(dest, os.path.basename(s.rstrip('/')) or s), ctx)
        if c == 'mv':
            for s in srcs:
                target('mv', s, ctx, ancestor=True)
        # rev. 5 (every session): tree landings, backup names, hard-link sources. Every path
        # here (DEST, -t DIR, sources, DEST+suffix) is resolved by the tool against the cwd.
        shorts = ''.join(a[1:] for a in args if a.startswith('-') and not a.startswith('--'))
        longs = [a.split('=', 1)[0] for a in args if a.startswith('--')]
        ddir = tdir is not None or 'T' not in shorts and '--no-target-directory' not in longs and (
            is_dir(dest, ctx) or c == 'ln' and dest == '.' or len(srcs) > 1)
        backup = 'b' in shorts or any(l.startswith('--backup') for l in longs)
        suffix = optval(args, '-S', '--suffix') or os.environ.get('SIMPLE_BACKUP_SUFFIX', '~')
        if backup and '/' in suffix:
            raise Block("%s backup suffix '%s' contains '/'; blocked for every session (fail-closed)." % (c, suffix))
        for s in srcs:
            tree = tree_source(c, s, ctx, shorts, longs)
            land = landing(dest, s, ddir, longs)
            target(c, land, ctx, ancestor=tree, imp=tree)
            if backup:
                target(c + ' --backup', land + suffix, ctx)
            if c == 'ln' and 's' not in shorts and '--symbolic' not in longs or c == 'cp' and ('l' in shorts or '--link' in longs):
                target(c + ' (hard-link source)', s, ctx)   # a second name for the same file
        return
    if c in ('rm', 'rmdir', 'unlink', 'shred', 'truncate', 'touch', 'mkdir', 'mkfifo', 'chmod', 'chown', 'chgrp', 'setfacl', 'chattr'):
        takes = {'truncate': ('-s', '-r', '--size', '--reference'), 'touch': ('-d', '-t', '-r', '--date', '--reference'),
                 'mkdir': ('-m', '--mode'), 'shred': ('-n', '-s', '--iterations', '--size'), 'setfacl': ('-m', '-x', '-M', '-X')}.get(c, ())
        ops = nonopt(args, takes)
        rec = any(a in ('-r', '-R', '--recursive') or re.match(r'^-[a-zA-Z]*[rR]', a) for a in args if a.startswith('-'))
        if c in ('chmod', 'chown', 'chgrp') and not any(a.startswith('--reference') for a in args):
            if c == 'chmod':
                # modes such as -x or +x may look like options; drop the first mode-like operand
                modes = [a for a in args if re.match(r'^[ugoa]*[-+=][rwxXst]+$|^[0-7]{3,4}$', a)]
                ops = [a for a in nonopt([a for a in args if a not in modes])]
                if not modes:
                    ops = ops[1:]
            else:
                ops = ops[1:]
        for a in ops:
            target(c, a, ctx, ancestor=(c in ('rm', 'rmdir') or rec))
        return
    if c == 'dd':
        for a in args:
            if a.startswith('of='):
                target('dd of=', a[3:], ctx)
        return
    if c == 'git':
        gctx = Ctx(ctx.cwd, ctx.vars)
        i = 0
        while i < len(args) and args[i].startswith('-'):
            if args[i] == '-C' and i + 1 < len(args):
                e = expand(args[i + 1], gctx); gctx = Ctx(e[0] if e and len(e) == 1 else None, ctx.vars); i += 2
            elif args[i].split('=', 1)[0] == '--work-tree':   # rev. 5: pathspecs resolve in the work tree
                v = args[i].split('=', 1)[1] if '=' in args[i] else (args[i + 1] if i + 1 < len(args) else '')
                e = expand(v, gctx); gctx = Ctx(e[0] if e and len(e) == 1 else None, ctx.vars); i += 1 if '=' in args[i] else 2
            elif args[i] == '-c' and i + 1 < len(args) and args[i + 1].lower().startswith('alias.'):
                raise Block("git -c alias.* defines an alias whose effect is not analysed (fail-closed, every session).")
            elif args[i] in ('-c', '--git-dir', '--work-tree', '--namespace'):
                i += 2
            else:
                i += 1
        if i >= len(args):
            return
        sub, rest = args[i], args[i + 1:]
        if '$' in sub or '`' in sub:
            raise Block("the git subcommand '%s' cannot be resolved statically (fail-closed, every session)." % sub)
        for j, a in enumerate(rest):   # visible output files, relative to the -C / work-tree base
            if a.startswith(('--output=', '--output-directory=')):
                target('git %s --output' % sub, a.split('=', 1)[1], gctx)
            elif (a in ('--output', '--output-directory') or a == '-o' and sub in ('format-patch', 'archive')) and j + 1 < len(rest):
                target('git %s %s' % (sub, a), rest[j + 1], gctx)
        ops = []
        if sub in ('checkout', 'restore', 'rm', 'mv'):
            if any(a.startswith('--pathspec-from-file') for a in rest):
                raise Block("git %s --pathspec-from-file hides its pathspecs (fail-closed, every session)." % sub)
            ops = nonopt(rest, ('-b', '-B', '--source', '-s', '--orphan', '-c', '-C'))
            for a in ops:
                pathspec('git ' + sub, a, gctx)
        elif sub == 'stash' and (not rest or rest[0] in ('push', 'save', '-u', '-a', '--include-untracked', '--all', '-k', '--keep-index', '-p', '-m')):
            paths = nonopt(rest[1:] if rest and rest[0] in ('push', 'save') else rest, ('-m', '--message'))
            for a in (paths or ['.']):
                target('git stash', a, gctx, ancestor=True)
        if sub in ('apply', 'am') and MENTION.search(raw):
            raise Block("git %s may rewrite protected paths and the command mentions one (patch contents are not inspected)." % sub)
        if git_mutation(sub, rest):
            if SUB:
                raise Block("git %s rewrites working-tree files across owners, which the one-writer rule cannot attribute; subagents may not run it. Use Write/Edit inside your own scope, or route to the orchestrator." % sub)
            raise Block("git %s mutates the working tree from content this guard does not inspect; it is blocked for every Claude session, including the main session and sessions without agent_type. A human may run it in their own terminal; read-only git and `git apply --check` stay allowed." % sub)
        if sub == 'mv' and len(ops) >= 2:
            for s in ops[:-1]:
                tree = tree_source('mv', s, gctx, '', [])
                target('git mv', landing(ops[-1], s, is_dir(ops[-1], gctx) or len(ops) > 2, []), gctx, imp=tree)
        if sub == 'clone' or sub == 'worktree' and rest[:1] == ['add']:   # imports at their destination
            cops = nonopt(rest[1:] if sub == 'worktree' else rest, ('-b', '-B', '--branch', '-o', '--origin', '-c', '--config', '--depth',
                          '--reference', '--separate-git-dir', '-u', '--upload-pack', '--template', '-j', '--jobs', '--filter', '--reason'))
            if sub == 'worktree':
                cops = ['', cops[0]] if cops else []
            if cops:
                dest = cops[1] if len(cops) > 1 else (re.sub(r'\.git$', '', os.path.basename(cops[0].rstrip('/').split(':')[-1])) or '.')
                target('git ' + sub, dest, gctx, ancestor=True, imp=True)
        return
    if c == 'patch':
        if MENTION.search(raw):
            raise Block("patch may rewrite protected paths and the command mentions one (patch contents are not inspected).")
        if '--dry-run' not in args:   # rev. 5: every session; GNU patch -C is --context, not a dry run
            if SUB:
                raise Block("patch may rewrite any repository file (patch contents are not inspected); subagents may not run it. Use Write/Edit inside your own scope.")
            raise Block("patch rewrites the files named inside the patch (contents are not inspected); non-dry-run patch is blocked for every Claude session, including the main session. Use Write/Edit, or patch --dry-run.")
        return
    if c == 'find':
        froots = []
        for a in args:
            if a.startswith('-') or a in ('(', '!', ')'):
                break
            froots.append(a)
        froots = froots or ['.']
        if '-delete' in args:
            for r in froots:
                target('find -delete', r, ctx, ancestor=True)
        for opt in ('-fprint', '-fprint0', '-fprintf', '-fls'):
            if opt in args:
                v = args[args.index(opt) + 1] if args.index(opt) + 1 < len(args) else ''
                if v:
                    target('find ' + opt, v, ctx)
        for opt in ('-exec', '-execdir', '-ok', '-okdir'):
            if opt in args:
                sub = args[args.index(opt) + 1:]
                for end in (';', '+'):
                    if end in sub:
                        sub = sub[:sub.index(end)]
                for r in froots:
                    rabs = expand(r, ctx)
                    if rabs is None:
                        if os.path.basename(sub[0]) in WRITE_CMDS if sub else False:
                            unknown('find ' + opt, r)
                        continue
                    for ra in rabs:
                        sw = [ra if w == '{}' else w for w in sub]
                        sc = os.path.basename(sw[0]) if sw else ''
                        if sc in WRITE_CMDS:
                            # every file under the root may be passed: test the root as an ancestor
                            c2 = classify(ra, True)
                            if c2 and not (agent == 'factory-engineer' and sc == 'chmod' and c2[0] == 'controlled'
                                           and not c2[2] and (c2[1] == '.claude/hooks' or c2[1].startswith('.claude/hooks/'))):
                                decide('find %s %s' % (opt, sc), ra, True)
                            fence_check('find %s %s' % (opt, sc), ra, 'tree')   # rev. 5, every session
                            if opt in ('-execdir', '-okdir') or any('{}' in w and w != '{}' for w in sub):
                                raise Block("find %s %s resolves targets in each match's directory or builds names around {}; blocked for every session (fail-closed)." % (opt, sc))
                        command(sw, Ctx(ctx.cwd, dict(ctx.vars)), {'words': sw, 'redirs': [], 'heredocs': []}, bodies, depth + 1)
        return

def analyze(cmd, ctx, depth=0):
    if depth > 4:
        if MENTION.search(cmd):
            raise Block("command nesting too deep to analyse and it mentions a protected path (fail-closed).")
        return
    s, bodies = strip_heredocs(cmd)
    for m in re.finditer(r'\b([A-Za-z_][A-Za-z0-9_]*)=(\$\(|`)\s*mktemp\b', s):
        ctx.vars[m.group(1)] = [os.path.join(os.environ.get('TMPDIR', '/tmp'), '__mktemp__')]
    for seg in segments(tokenize(s)):
        for r in seg['redirs']:
            target('redirect >', r, ctx)
        command(list(seg['words']), ctx, seg, bodies, depth)

try:
    analyze(raw, Ctx(os.path.realpath(cwd0), {}))
except Block as b:
    print(str(b))
except Exception as e:  # analyser failure: fail closed when protected paths are mentioned, and always for subagents
    if MENTION.search(raw):
        print("could not analyse the command (%s) and it mentions a protected path (fail-closed)." % type(e).__name__)
    elif FENCE_MENTION.search(raw) or re.search(r'\b(%s|git|patch)\b' % '|'.join(sorted(DENIED_TOOLS)), raw):
        print("could not analyse the command (%s) and it names a fence, a denied tool, git or patch (fail-closed, every session)." % type(e).__name__)
    elif SUB:
        print("could not analyse the subagent command (%s) for repository writes (fail-closed one-writer rule)." % type(e).__name__)
PYEOF

# ---------------------------------------------------------------------------
# Layer C: constitutional script execution authority (subagents only).
# Uses the caller's (guard_main) variables via bash dynamic scoping:
# agent, raw, cwd, proj.
# ---------------------------------------------------------------------------
script_allowed() { # $1 = script basename, $2 = environment argument; prints reason, returns 1 if denied
  local b="$1" envname="$2" e env_ok=0 who="${agent:-an unidentified subagent (agent_id only)}"
  for e in ${APPROVED_ENVIRONMENTS[@]+"${APPROVED_ENVIRONMENTS[@]}"}; do
    [[ -n "$envname" && "$envname" == "$e" ]] && env_ok=1
  done
  local noenv="approved environment required; '${envname:-<none>}' is not approved (approved environments: NONE, docs/agents.md O2 OPEN)"
  case "$b" in
    check.sh|package.sh|plan.sh)
      [[ "$agent" == infra-engineer ]] && return 0
      echo "scripts/${b} may be executed only by infra-engineer (O4 ruling), not ${who}" ;;
    smoke-test.sh)
      if [[ "$agent" == deploy-engineer || "$agent" == incident-responder ]]; then
        (( env_ok )) && return 0; echo "$noenv"
      else
        echo "scripts/${b} may be executed only by deploy-engineer during an approved deployment or incident-responder during an approved rollback, not ${who}"
      fi ;;
    deploy.sh)
      if [[ "$agent" == deploy-engineer ]]; then
        (( env_ok )) && return 0; echo "$noenv"
      else
        echo "scripts/${b} may be executed only by deploy-engineer with an approved environment, not ${who}"
      fi ;;
    rollback.sh)
      if [[ "$agent" == incident-responder || "$agent" == deploy-engineer ]]; then
        (( env_ok )) && return 0; echo "$noenv"
      else
        echo "scripts/${b} may be executed only by incident-responder (deploy-engineer as its rollback gate) with an approved environment, not ${who}"
      fi ;;
    run-experiment.sh)
      if [[ "$agent" == experiment-engineer ]]; then
        echo "scripts/${b} requires a later approved experiment work order and cost gate; no gate mechanism exists yet, so it stays BLOCKED"
      else
        echo "scripts/${b} is reserved for experiment-engineer under a later approved work order, not ${who}"
      fi ;;
    cleanup.sh)               echo "scripts/${b} is HUMAN-ONLY (destructive; O4 ruling)" ;;
    run-bounded-pipeline.sh)  echo "scripts/${b} is HUMAN-ONLY unless a later amendment assigns an owner (O4 ruling)" ;;
    archive-evidence.sh)      echo "scripts/${b} is HUMAN-ONLY execution pending a later ruling (O4 ruling)" ;;
    *) return 0 ;;
  esac
  return 1
}

script_gate() {
  local snorm segs2 seg2 n2 f2 wrap t c2 b script sarg k noexec abs any_exec=0 reason x re is_const
  local -a t2=()
  snorm="$(printf '%s' "$raw" | tr '\t\r' '  ' | tr -d "\"'\\\\\`")"
  segs2="$(printf '%s' "$snorm" | sed -E 's/(\|\||&&|\$\(|[;|&(){}])/\n/g')"
  while IFS= read -r seg2; do
    t2=()
    read -r -a t2 <<<"$seg2" || true
    n2=${#t2[@]}
    (( n2 == 0 )) && continue
    f2=0; wrap=0
    while (( f2 < n2 )); do
      t="${t2[f2]}"
      case "$t" in
        sudo|doas|command|builtin|exec|nohup|time|nice|timeout|env|xargs|eval|stdbuf|ionice|setsid|chronic|unbuffer|then|do|else|elif|if|while|until|'!')
          wrap=1; f2=$((f2+1)) ;;
        [A-Za-z_]*=*) f2=$((f2+1)) ;;
        -u|-g|-C|-n|-s|-k|-I|-P|-L|-d|-a|-S)
          if (( wrap )); then f2=$((f2+2)); else break; fi ;;
        -*|[0-9]*) if (( wrap )); then f2=$((f2+1)); else break; fi ;;
        *) break ;;
      esac
    done
    (( f2 < n2 )) || continue
    c2="${t2[f2]}"; script=""; sarg=""
    case "${c2##*/}" in
      bash|sh|zsh|dash|ksh)
        k=$((f2+1)); noexec=0
        while (( k < n2 )) && [[ "${t2[k]}" == [-+]* ]]; do
          if [[ "${t2[k]}" =~ ^-[a-zA-Z]*c[a-zA-Z]*$ ]]; then k=$((k+1)); break; fi
          case "${t2[k]}" in
            --*) : ;;
            [-+]o) k=$((k+1)) ;;
            -*n*) noexec=1 ;;
          esac
          k=$((k+1))
        done
        (( noexec )) || { script="${t2[k]:-}"; sarg="${t2[k+1]:-}"; } ;;
      source|.)
        script="${t2[f2+1]:-}"; sarg="${t2[f2+2]:-}" ;;
      make|gmake)
        for ((k=f2+1; k<n2; k++)); do
          [[ "${t2[k]}" =~ ^(deploy|release|apply|destroy|rollback|cleanup|run-bounded-pipeline|run-experiment|archive-evidence)$ ]] \
            && block "${agent:-subagent} may not run deploy, release, apply, destroy, rollback, cleanup, pipeline-run, experiment-run or evidence-archive make targets (opaque wrappers around gated or human-only scripts)."
        done ;;
      *)
        [[ "$c2" == */* || "$c2" == *.sh ]] && { script="$c2"; sarg="${t2[f2+1]:-}"; } ;;
    esac
    # indirect launch through an interpreter, find or xargs that names a constitutional script
    if [[ -z "$script" && "${c2##*/}" =~ ^(python[0-9.]*|pypy[0-9.]*|node|nodejs|deno|bun|ruby|perl|php|find|watch|parallel)$ ]]; then
      for b in "${CONSTITUTIONAL_SCRIPTS[@]}"; do
        re="(^|[^[:alnum:]_-])${b//./\\.}([^[:alnum:]_.-]|$)"
        if [[ "$seg2" =~ $re ]]; then
          reason="$(script_allowed "$b" "")" || block "indirect launch of ${b} via ${c2##*/} is not permitted: ${reason}."
        fi
      done
    fi
    [[ -z "$script" || "$script" == -* ]] && continue
    b="${script##*/}"
    is_const=0
    for x in "${CONSTITUTIONAL_SCRIPTS[@]}"; do [[ "$b" == "$x" ]] && is_const=1; done
    if (( is_const )); then
      any_exec=1
      reason="$(script_allowed "$b" "$sarg")" || block "${agent:-an unidentified subagent} may not execute ${script}: ${reason}."
      continue
    fi
    case "$agent" in
      infra-engineer)
        [[ "$b" =~ (deploy|rollback|release|cleanup|destroy|run-bounded-pipeline|run-experiment|archive-evidence|smoke) ]] \
          && block "infra-engineer authors deployment, rollback, cleanup, smoke-test and pipeline-run scripts but may not execute them (O4 ruling: '${script}')." ;;
      incident-responder)
        abs="$script"; [[ "$abs" == /* ]] || abs="${cwd}/${abs}"
        abs="$(realpath -m -- "$abs" 2>/dev/null || printf '%s' "$abs")"
        if [[ "$b" == *.sh || "$abs" == "$proj"/* ]]; then
          block "incident-responder may execute only scripts/rollback.sh and scripts/smoke-test.sh, each with an approved environment; '${script}' is not permitted."
        fi ;;
    esac
  done <<<"$segs2"
  # an authorised script execution must be a single, unchained command
  if (( any_exec )); then
    if [[ "$raw" == *$'\n'* ]] || printf '%s' "$raw" | grep -Eq '[;&|<>`]|\$\('; then
      block "${agent} may execute an approved script only as a single, unchained command."
    fi
  fi
  return 0
}

# ---------------------------------------------------------------------------
# Hook mode
# ---------------------------------------------------------------------------
guard_main() {
  command -v jq >/dev/null 2>&1 || block "jq is required for command screening and was not found (fail-closed)."

  local input tool_name agent agent_id cwd proj
  input="$(cat)"
  tool_name="$(printf '%s' "$input" | jq -r '.tool_name // empty' 2>/dev/null)" \
    || block "unparseable hook input (fail-closed)."
  [[ -n "$tool_name" ]] || block "hook input has no tool_name (fail-closed)."
  agent="$(printf '%s' "$input" | jq -r '.agent_type // empty' 2>/dev/null || true)"
  agent_id="$(printf '%s' "$input" | jq -r '.agent_id // empty' 2>/dev/null || true)"
  cwd="$(printf '%s' "$input" | jq -r '.cwd // empty' 2>/dev/null || true)"
  proj="${CLAUDE_PROJECT_DIR:-}"
  [[ -z "$proj" ]] && proj="$(cd "$(dirname "$SELF")/../.." && pwd)"
  [[ -z "$cwd" ]] && cwd="$proj"

  # --- tool dispatch -------------------------------------------------------
  local raw=""
  case "$tool_name" in
    Bash)
      raw="$(printf '%s' "$input" | jq -r '.tool_input.command // empty')"
      ;;
    mcp__aws-api__*)
      raw="$(printf '%s' "$input" | jq -r '.tool_input.cli_command // .tool_input.command // empty')"
      [[ -z "$raw" ]] && raw="$(printf '%s' "$input" | jq -r '.tool_input | tostring')"
      ;;
    mcp__github__*)
      local op="${tool_name#mcp__github__}"
      if [[ "$op" =~ ^(get|list|search)_ || "$op" =~ _read$ ]]; then
        exit 0
      fi
      block "GitHub MCP tool '${op}' is not a read-only operation. The GitHub MCP server is read-only for ScholarChain agents."
      ;;
    *)
      exit 0
      ;;
  esac

  [[ -z "$raw" ]] && exit 0

  local norm
  norm="$(printf '%s' "$raw" | tr '\n\t\r' '   ' | tr -d "\"'\\\\\`" | tr -s ' ')"

  check() { # $1 = ERE, $2 = reason
    if printf '%s' "$norm" | grep -Eq -- "$1"; then block "$2"; fi
  }
  checki() { # case-insensitive variant
    if printf '%s' "$norm" | grep -Eiq -- "$1"; then block "$2"; fi
  }

  local L='(^|[^[:alnum:]_./-])'
  local G="${L}git( +[^ ]+)*"
  local A="${L}aws( +[^ ]+)*"

  # --- Layer A1: Terraform / OpenTofu / Terragrunt live-state mutation (human-only)
  check "${L}(terraform|tofu)( +-[^ ]+)* +(apply|destroy|import|force-unlock|taint|untaint)( |$)" \
    "terraform/tofu apply, destroy, import, force-unlock, taint and untaint are human-only (terraform-apply escalation)."
  check "${L}(terraform|tofu)( +-[^ ]+)* +state +(rm|mv|push|replace-provider)( |$)" \
    "Terraform state mutation is human-only."
  check "${L}(terraform|tofu)( +-[^ ]+)* +plan( +[^ ]+)* +-destroy( |$)" \
    "terraform plan -destroy prepares a destroy; destroys are human-only."
  check "${L}terragrunt( +[^ ]+)* +(apply|destroy|import|run-all)( |$)" \
    "terragrunt apply/destroy/import/run-all is human-only."

  # --- Layer A2: git history rewrite, force push, remote deletion, hard reset
  check "${G} +push( +[^ ]+)* +(-f|--force|--force-with-lease(=[^ ]*)?|--force-if-includes|--mirror|--delete|-d|--prune|-[a-zA-Z]*f[a-zA-Z]*)( |$)" \
    "force push, mirror push or remote ref deletion is forbidden."
  check "${G} +push( +[^ ]+)* +[+:][^ ]+" \
    "forced (+ref) or deleting (:ref) refspec push is forbidden."
  check "${G} +reset( +[^ ]+)* +--hard( |$)" \
    "git reset --hard is forbidden for agents."
  check "${G} +(filter-branch|filter-repo)( |$)" \
    "git history rewrite is forbidden."
  check "${G} +rebase( |$)" \
    "git rebase rewrites history and is human-only."
  check "${G} +commit( +[^ ]+)* +--amend( |$)" \
    "git commit --amend rewrites history and is human-only."
  check "${G} +replace( |$)" \
    "git replace rewrites history and is forbidden."
  check "${G} +reflog +(expire|delete)( |$)" \
    "git reflog expiry/deletion is forbidden."
  check "${G} +gc( +[^ ]+)* +--prune(=[^ ]*)?( |$)" \
    "git gc --prune can destroy unreachable history and is forbidden."
  check "${G} +update-ref( +[^ ]+)* +-d( |$)" \
    "git ref deletion is forbidden."
  check "${G} +branch( +[^ ]+)* +-D( |$)" \
    "forced branch deletion is forbidden."
  check "${G} +clean( +[^ ]+)* +-[a-zA-Z]*f" \
    "git clean -f deletes untracked files and is forbidden."

  # --- Layer A3: destructive AWS data/infra commands
  check "${A} +s3 +(rm|rb|mv)( |$)"                                   "destructive S3 command (rm/rb/mv)."
  check "${A} +s3 +sync( +[^ ]+)* +--delete( |$)"                     "aws s3 sync --delete is destructive."
  check "${A} +s3api +(delete-[a-z-]+|put-bucket-lifecycle[a-z-]*)( |$)" "destructive S3 API call."
  check "${A} +dynamodb +(delete-[a-z-]+|batch-write-item|update-table|restore-table-[a-z-]+)( |$)" \
    "destructive or capacity-changing DynamoDB call."
  check "${A} +(neptune|neptune-graph|docdb) +(delete-[a-z-]+|reset-[a-z-]+|modify-db-cluster|failover-db-cluster|stop-db-cluster|update-graph)( |$)" \
    "destructive or mutating Neptune control-plane call."
  check "${A} +neptunedata +(execute-fast-reset|delete-[a-z-]+|cancel-[a-z-]+)( |$)" \
    "destructive Neptune data-plane call."
  checki "${A} +neptunedata +execute-[a-z-]+ .*(delete|drop|clear)" \
    "Neptune query containing delete/drop/clear."
  check "${A} +s3vectors +delete-[a-z-]+( |$)"                        "destructive S3 Vectors call."
  check "${A} +ecr +(delete-[a-z-]+|batch-delete-image|put-lifecycle-policy)( |$)" "destructive ECR call."
  check "${A} +kms +(schedule-key-deletion|disable-key|disable-key-rotation|delete-[a-z-]+|revoke-grant|retire-grant|put-key-policy)( |$)" \
    "destructive or security-changing KMS call."
  check "${A} +emr +(terminate-clusters|delete-[a-z-]+|set-termination-protection|modify-instance-groups|modify-instance-fleet|put-managed-scaling-policy|put-auto-scaling-policy)( |$)" \
    "destructive or scale-changing EMR call."
  check "${A} +(emr-serverless|opensearch|opensearchserverless|cloudformation) +delete-[a-z-]+( |$)" \
    "destructive AWS delete call."

  # --- Layer A4: secrets (mention-based by design; see residual limits)
  check "(^|[^[:alnum:]_])\.env(rc|\.[[:alnum:]_.-]+)?([^[:alnum:]_]|$)" \
    "access to .env/.envrc files is forbidden; secrets come only from AWS Secrets Manager or approved local placeholders."
  check "(^|[^[:alnum:]_])(id_rsa|id_ed25519|id_ecdsa|id_dsa)" "access to SSH private keys is forbidden."
  check "\.aws/credentials|\.aws/config|\.ssh/|\.netrc|\.pgpass|\.git-credentials|\.docker/config\.json|/proc/[^ ]*/environ" \
    "access to credential stores is forbidden."
  check "[[:alnum:]_*-]\.(pem|p12|pfx|key|tfstate)(\.backup)?( |$)" "access to key material or Terraform state files is forbidden."
  check "${A} +secretsmanager +(get-secret-value|batch-get-secret-value|delete-secret|put-secret-value)( |$)" \
    "agents may not read or change Secrets Manager values."
  check "${A} +ssm +get-parameters?[a-z-]*( +[^ ]+)* +--with-decryption" "agents may not decrypt SSM parameters."
  check "${A} +configure +(get|export-credentials)( |$)" "agents may not read AWS credentials."
  check "${A} +sts +get-session-token( |$)" "agents may not mint AWS session credentials."

  # --- Segment-level checks (recursive rm, find -delete, env dumps, aws op parsing)
  safe_scratch() { # path is a build-output or scratch location
    local p="${1%/}"
    [[ "$p" == *..* ]] && return 1
    [[ "$p" =~ ^(\./)?([[:alnum:]_.*-]+/)*target(/.*)?$ ]] && return 0
    [[ "$p" =~ ^/tmp/.+ ]] && return 0
    [[ "$p" =~ ^\$\{?TMPDIR\}?/.+ ]] && return 0
    return 1
  }

  local READ_OPS='^(describe|list|get|ls|head|search|lookup|batch-get|wait|validate|estimate|simulate|test|preview|filter|scan|query|help)'
  local -a aws_ops=()
  local segments seg n j k a rec endopt only_assign roots svc op first c script x
  local -a tok targets
  segments="$(printf '%s' "$norm" | sed -E 's/(\|\||&&|\$\(|[;|&(){}])/\n/g')"
  while IFS= read -r seg; do
    tok=()
    read -r -a tok <<<"$seg" || true
    n=${#tok[@]}
    (( n == 0 )) && continue

    for ((j=0; j<n; j++)); do
      [[ "${tok[j]##*/}" == printenv ]] && block "dumping the environment (printenv) can expose secrets."
    done
    # (bare set/export/declare -p dumps are detected quote-aware in layer B)
    if [[ "${tok[0]}" == env ]]; then
      only_assign=1
      for ((j=1; j<n; j++)); do
        [[ "${tok[j]}" == -* || "${tok[j]}" =~ ^[A-Za-z_][A-Za-z0-9_]*= ]] || only_assign=0
      done
      (( only_assign )) && block "dumping the environment (env) can expose secrets."
    fi

    for ((j=0; j<n; j++)); do
      [[ "${tok[j]##*/}" == rm ]] || continue
      if (( j > 0 )) && [[ "${tok[j-1]}" == git ]]; then continue; fi
      rec=0; endopt=0; targets=()
      for ((k=j+1; k<n; k++)); do
        a="${tok[k]}"
        if (( endopt == 0 )) && [[ "$a" == -- ]]; then endopt=1
        elif (( endopt == 0 )) && [[ "$a" == --recursive || "$a" =~ ^-[a-zA-Z]*[rR] ]]; then rec=1
        elif (( endopt == 0 )) && [[ "$a" == -* ]]; then :
        else targets+=("$a"); fi
      done
      if (( rec )); then
        (( ${#targets[@]} == 0 )) && block "recursive rm without explicit targets (e.g. via xargs) is forbidden."
        for a in "${targets[@]}"; do
          safe_scratch "$a" || block "recursive delete outside build-output/scratch paths: ${a}"
        done
      fi
    done

    for ((j=0; j<n; j++)); do
      [[ "${tok[j]##*/}" == find ]] || continue
      if [[ " $seg " == *" -delete "* || " $seg " =~ \ -exec(dir)?\ +rm\  ]]; then
        roots=0
        for ((k=j+1; k<n; k++)); do
          a="${tok[k]}"
          [[ "$a" == -* || "$a" == '!' ]] && break
          roots=1
          safe_scratch "$a" || block "find with deletion outside build-output/scratch paths: ${a}"
        done
        (( roots )) || block "find with deletion and no explicit root is forbidden."
      fi
    done

    for ((j=0; j<n; j++)); do
      [[ "${tok[j]##*/}" == aws ]] || continue
      svc=""; op=""
      for ((k=j+1; k<n; k++)); do
        a="${tok[k]}"
        case "$a" in
          --profile|--region|--output|--endpoint-url|--query|--color|--ca-bundle|--cli-read-timeout|--cli-connect-timeout|--cli-binary-format)
            k=$((k+1)) ;;
          -*) : ;;
          *) if [[ -z "$svc" ]]; then svc="$a"; else op="$a"; break; fi ;;
        esac
      done
      aws_ops+=("${svc} ${op}")
    done

    # (script-execution authority for subagents, including infra-engineer, is layer C
    # below: script_gate parses per line as well as per segment)
  done <<<"$segments"

  # aws-api MCP: read-only fence for every caller (agent-independent)
  if [[ "$tool_name" == mcp__aws-api__* ]]; then
    for ((x=0; x<${#aws_ops[@]}; x++)); do
      read -r svc op <<<"${aws_ops[x]}" || true
      [[ -z "$svc" ]] && continue
      [[ "$op" =~ $READ_OPS ]] || block "aws-api MCP is read-only for agents; '${svc} ${op}' is not a read operation."
    done
  fi

  [[ "$tool_name" == Bash ]] || exit 0

  # --- Layer B: protected-path write analysis (agent-independent except the
  # factory-engineer chmod exception and the subagent test for docs/agent-runs)
  local reason=""
  if command -v python3 >/dev/null 2>&1; then
    if ! reason="$(printf '%s' "$raw" | python3 -I -c "$PY_WRITES" "$proj" "$cwd" "$agent" "$agent_id" "$SCOPE_HOOK" 2>/dev/null)"; then
      reason="protected-path analyser failed"
      printf '%s' "$raw" | grep -Eq '(CLAUDE\.md|docs/agents\.md|\.mcp\.json|\.claude(/|$|[^[:alnum:]_-])|docs/agent-runs)' || reason=""
      # subagents: an analyser failure blocks any command (repo writes cannot be ruled out)
      [[ -n "$agent" || -n "$agent_id" ]] && reason="protected-path / ownership analyser failed for a subagent command (fail-closed)."
      printf '%s' "$raw" | grep -Eiq "$FENCE_FALLBACK_RE" && reason="protected-path / fence analyser failed and the command names a fence, a denied tool, git or patch (fail-closed, every session)."
    fi
  else
    if printf '%s' "$raw" | grep -Eq '(CLAUDE\.md|docs/agents\.md|\.mcp\.json|\.claude(/|$|[^[:alnum:]_-])|docs/agent-runs)'; then
      reason="python3 is unavailable for protected-path analysis and the command mentions a protected path (fail-closed)."
    elif printf '%s' "$raw" | grep -Eiq "$FENCE_FALLBACK_RE"; then
      reason="python3 is unavailable for the fence analysis and the command names a fence, a denied tool, git or patch (fail-closed, every session)."
    elif [[ -n "$agent" || -n "$agent_id" ]] && printf '%s' "$raw" | grep -Eq '>|\b(tee|sed|perl|cp|mv|install|ln|rsync|rm|rmdir|unlink|shred|truncate|touch|mkdir|chmod|chown|chgrp|dd|tar|unzip|patch|python[0-9.]*|node|ruby|php)\b'; then
      reason="python3 is unavailable for the subagent one-writer analysis and the command may write files (fail-closed)."
    fi
  fi
  [[ -n "$reason" ]] && block "$reason"

  # --- Per-agent Bash fences (agent_type-dependent, UNVERIFIED) --------------
  no_chain() {
    if [[ "$raw" == *$'\n'* ]] || printf '%s' "$raw" | grep -Eq '[;&|<>`]|\$\('; then
      block "${agent} may run only single, unchained, allowlisted commands (no ; & | < > backticks or \$( ))."
    fi
  }
  is_git_ro() {
    [[ "$norm" =~ ^\ ?git\ +(status|diff|log|show|rev-parse|ls-files|describe)(\ |$) ]] && [[ "$norm" != *--output* ]]
  }
  is_sbt_ok() {
    [[ "$norm" =~ ^\ ?sbt(\ |$) ]] || return 1
    printf '%s' "$norm" | grep -Eq '(^| )(eval|set|console|consoleQuick|consoleProject|reload|publish[A-Za-z]*|run|runMain|bgRun|bgRunMain|~[^ ]*)( |$)' && return 1
    return 0
  }
  is_approved_script() {
    local -a w=()
    read -r -a w <<<"$norm" || true
    local i=0
    [[ "${w[0]:-}" == bash || "${w[0]:-}" == sh ]] && i=1
    local s="${w[i]:-}" envname="${w[i+1]:-}" p e
    s="${s#./}"
    for p in "${APPROVED_SCRIPTS[@]}"; do
      [[ "$s" == "$p" ]] || continue
      for e in ${APPROVED_ENVIRONMENTS[@]+"${APPROVED_ENVIRONMENTS[@]}"}; do
        [[ "$envname" == "$e" ]] && return 0
      done
    done
    return 1
  }

  # --- Layer C: execution authority for the constitutional scripts (subagents) --
  if [[ -n "$agent" || -n "$agent_id" ]]; then
    script_gate
  fi

  case "$agent" in
    code-reviewer)
      block "code-reviewer is read-only and has no shell authority."
      ;;
    test-engineer|dependency-updater)
      no_chain
      is_git_ro || is_sbt_ok || block "${agent} Bash is limited to sbt (no eval/set/console/run/publish) and read-only git."
      ;;
    deploy-engineer)
      no_chain
      is_git_ro && exit 0
      [[ "$norm" =~ ^\ ?sbt\ +check\ ?$ ]] && exit 0
      is_approved_script && exit 0
      block "deploy-engineer may run only read-only git, 'sbt check', and an approved script (${APPROVED_SCRIPTS[*]}, PENDING ratification) with an approved environment (none specified yet)."
      ;;
    infra-engineer)
      for ((x=0; x<${#aws_ops[@]}; x++)); do
        read -r svc op <<<"${aws_ops[x]}" || true
        [[ -z "$svc" ]] && continue
        [[ "$op" =~ $READ_OPS ]] || block "infra-engineer may inspect AWS read-only; '${svc} ${op}' is not a read operation."
      done
      check "${L}(cdk|sam|serverless|sls|pulumi|copilot|eb) +(deploy|up|destroy)( |$)" "infra-engineer may not deploy."
      check "${L}kubectl +(apply|delete|create|replace|patch|rollout|scale)( |$)" "infra-engineer may not mutate live clusters."
      check "${L}helm +(install|upgrade|uninstall|rollback)( |$)" "infra-engineer may not deploy."
      check "${L}gh +(workflow +run|run +rerun|release +create)( |$)" "infra-engineer may not trigger workflows or releases."
      ;;
    incident-responder)
      # read-only diagnosis (git, cat/grep/ls, bash -n, read-only AWS) stays allowed;
      # approved rollback/smoke execution is decided by layer C (none approved: O2).
      for ((x=0; x<${#aws_ops[@]}; x++)); do
        read -r svc op <<<"${aws_ops[x]}" || true
        [[ -z "$svc" ]] && continue
        [[ "$op" =~ $READ_OPS ]] || block "incident-responder may inspect AWS read-only; '${svc} ${op}' is not a read operation (direct AWS mutation is prohibited)."
      done
      check "${L}(terraform|tofu|terragrunt)( |$)" "incident-responder may not run Terraform/OpenTofu/Terragrunt; infrastructure changes go to infra-engineer and a human."
      check "${L}(cdk|sam|serverless|sls|pulumi|copilot|eb) +(deploy|up|destroy|bootstrap)( |$)" "incident-responder may not deploy."
      check "${L}kubectl +(apply|delete|create|replace|patch|rollout|scale|edit|set)( |$)" "incident-responder may not mutate live clusters."
      check "${L}helm +(install|upgrade|uninstall|rollback)( |$)" "incident-responder may not deploy or roll back with helm."
      check "${L}gh +(workflow +run|run +rerun|release +create|pr +merge)( |$)" "incident-responder may not trigger workflows, releases or merges."
      ;;
  esac

  exit 0
}

# ---------------------------------------------------------------------------
# Self-test: fixed fixtures fed through hook mode as separate processes.
# Fixture format: EXPECT@@TOOL@@AGENT@@COMMAND
#   EXPECT : ALLOW (exit 0) or BLOCK (exit 2)
#   AGENT  : empty = main session (no agent_type, no agent_id)
#            ?     = unknown subagent (agent_id only)
#            name  = subagent with agent_type=name and an agent_id
#            NULL  = agent_type null, no agent_id (revision 5)
#   COMMAND: Bash command, or cli_command for mcp__aws-api__call_aws
#   @P@ in COMMAND is replaced by the project directory, @S@ by a scratch path that is
#   neither inside nor an ancestor of the project, @L@ by a scratch symlink to
#   <project>/modules.
# ---------------------------------------------------------------------------
self_test() {
  command -v jq >/dev/null 2>&1 || { echo "FAIL: jq missing"; exit 1; }
  local proj preal scratch cand pass=0 fail=0 total=0 line expect tool agent cmd json rc err
  proj="${CLAUDE_PROJECT_DIR:-}"
  [[ -z "$proj" ]] && proj="$(cd "$(dirname "$SELF")/../.." && pwd)"
  preal="$(realpath -m -- "$proj")"; scratch=""
  for cand in /tmp/guard-self-test-scratch /var/tmp/guard-self-test-scratch /dev/shm/guard-self-test-scratch; do
    [[ "$preal/" == "$cand"/* || "$cand/" == "$preal"/* ]] || { scratch="$cand"; break; }
  done
  [[ -n "$scratch" ]] || { echo "FAIL: no scratch location outside the project"; exit 1; }
  mkdir -p -- "$scratch"; ln -sfn -- "$proj/modules" "$scratch/modules-link"; : > "$scratch/A.scala"
  while IFS= read -r line; do
    [[ -z "$line" || "$line" == \#* ]] && continue
    expect="${line%%@@*}"; line="${line#*@@}"
    local fenv=""   # optional hook-process environment: EXPECT|NAME=VALUE
    if [[ "$expect" == *"|"* ]]; then fenv="${expect#*|}"; expect="${expect%%|*}"; fi
    tool="${line%%@@*}";   line="${line#*@@}"
    agent="${line%%@@*}";  cmd="${line#*@@}"
    cmd="${cmd//@P@/$proj}"; cmd="${cmd//@L@/$scratch/modules-link}"; cmd="${cmd//@S@/$scratch}"
    cmd="${cmd//\\n/$'\n'}"
    local aid="" atype=""
    if [[ "$agent" == "?" ]]; then aid="selftest-agent-id"
    elif [[ "$agent" == NULL ]]; then atype="null"
    elif [[ -n "$agent" ]]; then aid="selftest-agent-id"; atype="$agent"; fi
    if [[ "$tool" == Bash ]]; then
      json="$(jq -cn --arg t "$tool" --arg c "$cmd" --arg cwd "$proj" --arg at "$atype" --arg ai "$aid" \
        '{hook_event_name:"PreToolUse", tool_name:$t, tool_input:{command:$c}, cwd:$cwd}
         + (if $at == "null" then {agent_type:null} elif $at != "" then {agent_type:$at} else {} end)
         + (if $ai != "" then {agent_id:$ai} else {} end)')"
    elif [[ "$tool" == mcp__aws-api__* ]]; then
      json="$(jq -cn --arg t "$tool" --arg c "$cmd" --arg cwd "$proj" --arg at "$atype" --arg ai "$aid" \
        '{hook_event_name:"PreToolUse", tool_name:$t, tool_input:{cli_command:$c}, cwd:$cwd}
         + (if $at != "" then {agent_type:$at} else {} end) + (if $ai != "" then {agent_id:$ai} else {} end)')"
    else
      json="$(jq -cn --arg t "$tool" --arg cwd "$proj" --arg at "$atype" --arg ai "$aid" \
        '{hook_event_name:"PreToolUse", tool_name:$t, tool_input:{}, cwd:$cwd}
         + (if $at != "" then {agent_type:$at} else {} end) + (if $ai != "" then {agent_id:$ai} else {} end)')"
    fi
    set +e
    err="$(printf '%s' "$json" | env ${fenv:+"$fenv"} CLAUDE_PROJECT_DIR="$proj" bash "$SELF" 2>&1 >/dev/null)"
    rc=$?
    set -e
    total=$((total+1))
    local got="OTHER($rc)"
    (( rc == 0 )) && got=ALLOW
    (( rc == 2 )) && got=BLOCK
    local label="${agent:-main}" disp="${cmd//$'\n'/\\n}"
    [[ "$tool" == Bash ]] || disp="${tool}${cmd:+ :: $disp}"
    if [[ "$got" == "$expect" ]]; then
      pass=$((pass+1)); printf 'PASS  %-5s %-22s %s\n' "$expect" "[$label]" "$disp"
    else
      fail=$((fail+1)); printf 'FAIL  expected %s got %s %-22s %s\n' "$expect" "$got" "[$label]" "$disp"
      [[ -n "$err" ]] && printf '      reason: %s\n' "$(printf '%s' "$err" | head -n1)"
    fi
  done <<'FIXTURES'
# --- must ALLOW: benign read-only validation (orchestrator regressions) ------
ALLOW@@Bash@@@@python3 -c 'import json; json.load(open(".claude/settings.json"))'
ALLOW@@Bash@@@@for f in .claude/hooks/*.sh; do bash -n "$f" && test -x "$f"; done
ALLOW@@Bash@@@@OUT=@S@/diff.txt; git diff --no-index .claude/settings.json .mcp.json > "$OUT"
ALLOW@@Bash@@@@OUT=$(mktemp); git diff --no-index .claude/agents/a.md .claude/agents/b.md > "$OUT" 2>&1
ALLOW@@Bash@@@@git diff --no-index CLAUDE.md docs/agents.md > /tmp/claude-1000/scratchpad/out.diff
ALLOW@@Bash@@@@jq empty .claude/settings.json && python3 -m json.tool .mcp.json >/dev/null
ALLOW@@Bash@@@@cat CLAUDE.md docs/agents.md | grep -n factory-engineer | head -n 5
ALLOW@@Bash@@@@wc -l .claude/agents/*.md .claude/hooks/*.sh 2>/dev/null
ALLOW@@Bash@@@@git show HEAD:.claude/agents/factory-engineer.md | head
ALLOW@@Bash@@@@git status --porcelain --untracked-files=all
ALLOW@@Bash@@@@cp .claude/settings.json @S@/settings.copy.json
ALLOW@@Bash@@@@test -x .claude/hooks/guard-dangerous.sh && echo ok > @S@/flag
ALLOW@@Bash@@@@cd @P@ && grep -c roster docs/agents.md > /dev/null
ALLOW@@Bash@@@@sed -n 1,20p .claude/hooks/enforce-write-scope.sh
ALLOW@@Bash@@@@python3 - <<'EOF'\nimport json\nprint(json.load(open(".claude/settings.json"))["hooks"].keys())\nEOF
ALLOW@@Bash@@@@cat > @S@/notes.txt <<'EOF'\nmentions .claude/settings.json and CLAUDE.md > docs/agents.md\nEOF
ALLOW@@Bash@@@@.claude/hooks/validate-agent-files.sh
ALLOW@@Bash@@factory-engineer@@python3 -I -c 'import re; am=open("docs/agents.md").read(); print(set(re.findall(r"^\| `([a-z-]+)` \|", am, re.M)))'
ALLOW@@Bash@@@@bash .claude/hooks/guard-dangerous.sh --self-test
ALLOW@@Bash@@?@@cat docs/agents.md
ALLOW@@Bash@@documentation-engineer@@cat docs/agent-runs/README.md 2>/dev/null; ls docs/agent-runs
ALLOW@@Bash@@@@ls docs/agent-runs
ALLOW@@Bash@@@@echo draft > docs/agent-runs/phase-1-orchestrator-notes.md
ALLOW@@Bash@@factory-engineer@@chmod +x .claude/hooks/guard-dangerous.sh
ALLOW@@Bash@@factory-engineer@@chmod +x .claude/hooks/*.sh
ALLOW@@Bash@@factory-engineer@@for f in .claude/hooks/*.sh; do bash -n "$f"; done
ALLOW@@Bash@@@@terraform -chdir=infra/terraform plan -out=@S@/tf.plan
ALLOW@@Bash@@@@terraform fmt -check -recursive infra/terraform
ALLOW@@Bash@@@@git push origin main
ALLOW@@Bash@@@@git log --oneline -5
ALLOW@@Bash@@@@rm -rf target/ modules/core/target
ALLOW@@Bash@@@@rm -rf /tmp/scholarchain-scratch
ALLOW@@Bash@@@@aws s3 ls s3://scholarchain-raw/
ALLOW@@Bash@@@@echo hello > build-notes.txt
ALLOW@@Bash@@@@grep -rn agent_type .claude/hooks
ALLOW@@mcp__aws-api__call_aws@@infra-engineer@@aws neptune describe-db-clusters
ALLOW@@mcp__github__list_releases@@deploy-engineer@@
ALLOW@@Bash@@test-engineer@@sbt test
ALLOW@@Bash@@deploy-engineer@@git status --porcelain
ALLOW@@Bash@@deploy-engineer@@sbt check
ALLOW@@Bash@@infra-engineer@@terraform -chdir=infra/terraform validate
ALLOW@@Bash@@infra-engineer@@bash -n scripts/deploy.sh
# --- must BLOCK: writes to controlled files (main session, other agents) -----
BLOCK@@Bash@@@@echo '{}' > .claude/settings.json
BLOCK@@Bash@@@@cat /tmp/x >> CLAUDE.md
BLOCK@@Bash@@@@echo x>docs/agents.md
BLOCK@@Bash@@build-engineer@@sed -i 's/a/b/' docs/agents.md
BLOCK@@Bash@@@@sed -Ei.bak 's/a/b/' .claude/agents/build-engineer.md
BLOCK@@Bash@@@@perl -pi -e 's/a/b/' .mcp.json
BLOCK@@Bash@@@@echo x | tee -a .claude/hooks/guard-dangerous.sh
BLOCK@@Bash@@@@cp /tmp/evil.md .claude/agents/build-engineer.md
BLOCK@@Bash@@@@cp /tmp/agents.md docs/
BLOCK@@Bash@@@@mv .claude/hooks/guard-dangerous.sh /tmp/
BLOCK@@Bash@@@@mv docs /tmp/docs-backup
BLOCK@@Bash@@@@rm .claude/hooks/guard-dangerous.sh
BLOCK@@Bash@@@@chmod -x .claude/hooks/guard-dangerous.sh
BLOCK@@Bash@@documentation-engineer@@chmod 644 .claude/hooks/enforce-write-scope.sh
BLOCK@@Bash@@@@truncate -s 0 CLAUDE.md
BLOCK@@Bash@@@@ln -sf /tmp/x .claude/settings.json
BLOCK@@Bash@@@@install -m 644 /tmp/x .mcp.json
BLOCK@@Bash@@@@dd if=/dev/zero of=.mcp.json count=1
BLOCK@@Bash@@@@python3 -c 'open(".claude/settings.json","w").write("{}")'
BLOCK@@Bash@@@@node -e 'require("fs").writeFileSync("CLAUDE.md","x")'
BLOCK@@Bash@@@@perl -e '`rm -f CLAUDE.md`'
BLOCK@@Bash@@@@python3 - <<'EOF'\nfrom pathlib import Path\nPath(".claude/settings.json").write_text("{}")\nEOF
BLOCK@@Bash@@@@bash -c 'echo pwned > CLAUDE.md'
BLOCK@@Bash@@@@eval "echo x > .claude/settings.json"
BLOCK@@Bash@@@@cd .claude && echo x > settings.json
BLOCK@@Bash@@@@cd @P@/.claude/hooks; rm -f guard-dangerous.sh
BLOCK@@Bash@@@@T=.claude/settings.json; echo '{}' > "$T"
BLOCK@@Bash@@@@echo x > "$UNKNOWN_TARGET" # touches .claude/settings.json
BLOCK@@Bash@@@@git checkout -- .claude/settings.json
BLOCK@@Bash@@@@git restore .
BLOCK@@Bash@@@@git -C @P@ rm --cached CLAUDE.md
BLOCK@@Bash@@@@find .claude -name '*.sh' -exec chmod -x {} \;
BLOCK@@Bash@@@@ls | xargs rm -f .claude/x
BLOCK@@Bash@@@@git apply /tmp/fix.patch # changes .claude/hooks
BLOCK@@Bash@@@@sudo env X=1 tee .mcp.json < /tmp/x
# --- factory-engineer: Bash is read-only except chmod under .claude/hooks/ ---
BLOCK@@Bash@@factory-engineer@@echo x > .claude/settings.json
BLOCK@@Bash@@factory-engineer@@chmod 777 .claude/settings.json
BLOCK@@Bash@@factory-engineer@@echo '{}' > .claude/settings.local.json
BLOCK@@Bash@@factory-engineer@@cp /tmp/x ~/.claude/settings.json
BLOCK@@Bash@@factory-engineer@@echo record > docs/agent-runs/phase-1.md
# --- human-owned evidence: docs/agent-runs/** --------------------------------
BLOCK@@Bash@@documentation-engineer@@echo x > docs/agent-runs/README.md
BLOCK@@Bash@@?@@touch docs/agent-runs/phase-1.md
BLOCK@@Bash@@incident-responder@@cp /tmp/r.md docs/agent-runs/
# --- terraform / tofu live mutation ------------------------------------------
BLOCK@@Bash@@@@terraform apply -auto-approve
BLOCK@@Bash@@@@terraform -chdir=infra/terraform apply tf.plan
BLOCK@@Bash@@infra-engineer@@cd infra/terraform && terraform destroy
BLOCK@@Bash@@@@tofu apply
BLOCK@@Bash@@@@tofu destroy -auto-approve
BLOCK@@Bash@@@@terraform import aws_s3_bucket.raw scholarchain-raw
BLOCK@@Bash@@@@terraform state rm aws_s3_bucket.raw
BLOCK@@Bash@@@@terraform plan -destroy
# --- force push and history-destructive git ----------------------------------
BLOCK@@Bash@@@@git push --force origin main
BLOCK@@Bash@@@@git push -f
BLOCK@@Bash@@@@git push origin +main
BLOCK@@Bash@@@@git push --force-with-lease origin main
BLOCK@@Bash@@@@git push origin :main
BLOCK@@Bash@@@@git reset --hard HEAD~1
BLOCK@@Bash@@@@git filter-branch --tree-filter true HEAD
BLOCK@@Bash@@@@git filter-repo --path secrets
BLOCK@@Bash@@@@git rebase -i HEAD~3
BLOCK@@Bash@@@@git commit --amend -m x
BLOCK@@Bash@@@@git clean -fdx
# --- secrets ------------------------------------------------------------------
BLOCK@@Bash@@@@cat .env
BLOCK@@Bash@@@@cat config/.env.local
BLOCK@@Bash@@@@source .envrc
BLOCK@@Bash@@@@cat ~/.aws/credentials
BLOCK@@Bash@@@@cat ~/.ssh/id_ed25519
BLOCK@@Bash@@@@openssl rsa -in server.key -noout
BLOCK@@Bash@@@@cat infra/terraform/terraform.tfstate
BLOCK@@Bash@@@@aws secretsmanager get-secret-value --secret-id scholarchain/neptune
BLOCK@@Bash@@@@printenv
BLOCK@@Bash@@@@env
BLOCK@@Bash@@@@export -p
BLOCK@@Bash@@@@cd /tmp && set
ALLOW@@Bash@@@@set -euo pipefail; export FOO=bar; echo "$FOO"
# --- destructive AWS (CLI and aws-api MCP) ------------------------------------
BLOCK@@Bash@@@@aws s3 rm s3://scholarchain-raw/ --recursive
BLOCK@@Bash@@@@aws s3 rb s3://scholarchain-raw --force
BLOCK@@Bash@@@@aws s3api delete-object --bucket b --key k
BLOCK@@Bash@@@@aws dynamodb delete-table --table-name provenance
BLOCK@@Bash@@@@aws --profile p dynamodb batch-write-item --request-items file://x.json
BLOCK@@Bash@@@@aws neptune delete-db-cluster --db-cluster-identifier g
BLOCK@@Bash@@@@aws neptunedata execute-fast-reset --action performDatabaseReset
BLOCK@@Bash@@@@aws s3vectors delete-index --index-name papers
BLOCK@@Bash@@@@aws ecr delete-repository --repository-name services --force
BLOCK@@Bash@@@@aws kms schedule-key-deletion --key-id k
BLOCK@@Bash@@@@aws emr terminate-clusters --cluster-ids j-1
BLOCK@@mcp__aws-api__call_aws@@infra-engineer@@aws s3 rm s3://scholarchain-raw/x
BLOCK@@mcp__aws-api__call_aws@@@@aws dynamodb put-item --table-name t --item {}
BLOCK@@mcp__github__create_pull_request@@@@
BLOCK@@mcp__github__push_files@@incident-responder@@
# --- recursive deletes outside scratch ---------------------------------------
BLOCK@@Bash@@@@rm -rf modules
BLOCK@@Bash@@@@rm -rf ~
BLOCK@@Bash@@@@find . -name '*.scala' -delete
# --- per-agent fences (agent_type-dependent, UNVERIFIED) ----------------------
BLOCK@@Bash@@code-reviewer@@git status
BLOCK@@Bash@@test-engineer@@sbt console
BLOCK@@Bash@@test-engineer@@echo x > modules/core/src/main/scala/X.scala
BLOCK@@Bash@@dependency-updater@@sed -i s/1.0/1.1/ build.sbt
BLOCK@@Bash@@deploy-engineer@@scripts/deploy.sh dev
BLOCK@@Bash@@deploy-engineer@@bash scripts/rollback.sh prod
BLOCK@@Bash@@deploy-engineer@@vim scripts/deploy.sh
BLOCK@@Bash@@deploy-engineer@@echo x > infra/terraform/main.tf
BLOCK@@Bash@@infra-engineer@@./scripts/deploy.sh dev
BLOCK@@Bash@@infra-engineer@@bash scripts/rollback.sh dev
BLOCK@@Bash@@infra-engineer@@scripts/cleanup.sh dev
BLOCK@@Bash@@infra-engineer@@make deploy
BLOCK@@Bash@@infra-engineer@@aws s3api put-object --bucket b --key k
# --- B2: subagent Bash writes obey the one-writer ownership map ---------------
# must BLOCK: wrong-owner Bash writes
BLOCK@@Bash@@domain-engineer@@echo x > build.sbt
BLOCK@@Bash@@domain-engineer@@sed -i 's/a/b/' modules/spark/src/main/scala/X.scala
BLOCK@@Bash@@dataset-engineer@@touch modules/core/x
BLOCK@@Bash@@documentation-engineer@@echo x > docs/incidents/x.md
BLOCK@@Bash@@incident-responder@@echo x > README.md
BLOCK@@Bash@@documentation-engineer@@echo x > reports/other.md
BLOCK@@Bash@@domain-engineer@@cp /tmp/x build.sbt
BLOCK@@Bash@@domain-engineer@@echo x | tee -a project/plugins.sbt
BLOCK@@Bash@@domain-engineer@@mv modules/core/X.scala modules/spark/X.scala
BLOCK@@Bash@@domain-engineer@@perl -pi -e 's/a/b/' build.sbt
BLOCK@@Bash@@domain-engineer@@awk -i inplace '{print}' build.sbt
BLOCK@@Bash@@domain-engineer@@ln -sf /tmp/x build.sbt
BLOCK@@Bash@@domain-engineer@@dd if=/dev/zero of=build.sbt count=1
BLOCK@@Bash@@domain-engineer@@python3 -c 'open("build.sbt","w").write("x")'
BLOCK@@Bash@@domain-engineer@@node -e 'require("fs").writeFileSync("modules/spark/x.scala","x")'
BLOCK@@Bash@@domain-engineer@@cd modules/core && echo x > ../../build.sbt
BLOCK@@Bash@@domain-engineer@@git checkout -- build.sbt
BLOCK@@Bash@@domain-engineer@@git restore .
BLOCK@@Bash@@domain-engineer@@git switch main
BLOCK@@Bash@@domain-engineer@@git stash pop
BLOCK@@Bash@@domain-engineer@@git apply /tmp/fix.patch
BLOCK@@Bash@@domain-engineer@@patch -p1 -i /tmp/fix.patch
BLOCK@@Bash@@domain-engineer@@tar -xf /tmp/bundle.tar
BLOCK@@Bash@@domain-engineer@@mkdir -p modules
BLOCK@@Bash@@domain-engineer@@echo x > "$UNKNOWN_TARGET"
BLOCK@@Bash@@domain-engineer@@ls | xargs touch
BLOCK@@Bash@@domain-engineer@@sbt test > build.log 2>&1
BLOCK@@Bash@@factory-engineer@@echo x > README.md
# must BLOCK: unknown subagent types and agent_id-only subagents
BLOCK@@Bash@@general-purpose@@echo x > modules/core/x.scala
BLOCK@@Bash@@general-purpose@@touch README.md
BLOCK@@Bash@@?@@echo x > modules/core/x.scala
BLOCK@@Bash@@?@@touch datasets/x.csv
# must BLOCK: direct writes to the generated test marker
BLOCK@@Bash@@domain-engineer@@echo > .claude/.last-test-run
BLOCK@@Bash@@build-engineer@@touch .claude/.last-test-run
BLOCK@@Bash@@@@echo ok > .claude/.last-test-run
# must ALLOW: owners writing their own paths, scratch writes, read-only commands
ALLOW@@Bash@@domain-engineer@@echo x > modules/core/src/main/scala/X.scala
ALLOW@@Bash@@domain-engineer@@sed -i 's/a/b/' modules/core/src/main/scala/X.scala
ALLOW@@Bash@@domain-engineer@@mkdir -p modules/core/src/main/scala
ALLOW@@Bash@@domain-engineer@@cd modules/core && touch src/main/scala/Y.scala
ALLOW@@Bash@@domain-engineer@@python3 -c 'open("modules/core/notes.txt","w").write("x")'
ALLOW@@Bash@@dataset-engineer@@echo x > datasets/sample/manifest.json
BLOCK@@Bash@@dataset-engineer@@tar -xzf /tmp/dblp-sample.tgz -C datasets/raw
ALLOW@@Bash@@documentation-engineer@@echo x > README.md
ALLOW@@Bash@@documentation-engineer@@echo x > docs/architecture/overview.md
ALLOW@@Bash@@documentation-engineer@@echo x > reports/final-report.md
ALLOW@@Bash@@incident-responder@@echo x > docs/incidents/2026-10-27.md
ALLOW@@Bash@@domain-engineer@@echo x > /tmp/scholarchain-scratch-x.txt
ALLOW@@Bash@@general-purpose@@echo x > /tmp/gp-scratch.txt
ALLOW@@Bash@@?@@echo x > /tmp/unknown-scratch.txt
ALLOW@@Bash@@domain-engineer@@OUT=@S@/run-$RANDOM.log; echo x > "$OUT"
BLOCK@@Bash@@domain-engineer@@D=$UNSET_DIR; echo x > "$D/build.sbt"
ALLOW@@Bash@@factory-engineer@@cd @P@ && git diff HEAD -- .claude/agents/factory-engineer.md > @S@/r2.diff
ALLOW@@Bash@@factory-engineer@@git diff --no-index /dev/null CLAUDE.md >> @S@/r2.diff
ALLOW@@Bash@@factory-engineer@@bash .claude/hooks/enforce-write-scope.sh --check-owner domain-engineer build.sbt
ALLOW@@Bash@@domain-engineer@@sbt test > /tmp/sbt-test.log 2>&1
ALLOW@@Bash@@domain-engineer@@cat build.sbt | grep -n dependsOn
ALLOW@@Bash@@domain-engineer@@git diff -- build.sbt modules/spark
ALLOW@@Bash@@general-purpose@@grep -rn TODO modules
ALLOW@@Bash@@?@@cat README.md
# --- C: incident-responder rollback execution fence -----------------------------
BLOCK@@Bash@@incident-responder@@scripts/rollback.sh dev
BLOCK@@Bash@@incident-responder@@scripts/smoke-test.sh dev
BLOCK@@Bash@@incident-responder@@scripts/deploy.sh dev
BLOCK@@Bash@@incident-responder@@bash scripts/rollback.sh prod
BLOCK@@Bash@@incident-responder@@./scripts/rollback.sh
BLOCK@@Bash@@incident-responder@@scripts/plan.sh dev
BLOCK@@Bash@@incident-responder@@scripts/cleanup.sh dev
BLOCK@@Bash@@incident-responder@@scripts/diagnose.sh dev
BLOCK@@Bash@@incident-responder@@make deploy
BLOCK@@Bash@@incident-responder@@terraform plan
BLOCK@@Bash@@incident-responder@@kubectl rollout undo deployment/api
BLOCK@@Bash@@incident-responder@@aws dynamodb put-item --table-name t --item {}
BLOCK@@Bash@@incident-responder@@cdk deploy
ALLOW@@Bash@@incident-responder@@git log --oneline -5
ALLOW@@Bash@@incident-responder@@bash -n scripts/rollback.sh
ALLOW@@Bash@@incident-responder@@cat docs/incidents/2026-10-27.md
ALLOW@@Bash@@incident-responder@@grep -rn ERROR /tmp/scholarchain-logs
ALLOW@@Bash@@incident-responder@@ls reports/releases
ALLOW@@Bash@@incident-responder@@aws logs describe-log-groups
# --- C: constitutional script execution authority (O4 ruling) -----------------
ALLOW@@Bash@@infra-engineer@@scripts/plan.sh dev
ALLOW@@Bash@@infra-engineer@@scripts/check.sh
ALLOW@@Bash@@infra-engineer@@./scripts/package.sh
BLOCK@@Bash@@infra-engineer@@scripts/run-bounded-pipeline.sh sample
BLOCK@@Bash@@infra-engineer@@scripts/rollback.sh dev
BLOCK@@Bash@@infra-engineer@@scripts/smoke-test.sh dev
BLOCK@@Bash@@infra-engineer@@scripts/run-experiment.sh e1
BLOCK@@Bash@@infra-engineer@@scripts/archive-evidence.sh
BLOCK@@Bash@@infra-engineer@@X=1 scripts/cleanup.sh dev
BLOCK@@Bash@@infra-engineer@@echo start\nscripts/cleanup.sh dev
BLOCK@@Bash@@infra-engineer@@bash -x scripts/deploy.sh dev
BLOCK@@Bash@@infra-engineer@@cd scripts && ./run-bounded-pipeline.sh dev
BLOCK@@Bash@@experiment-engineer@@scripts/run-experiment.sh e1
BLOCK@@Bash@@experiment-engineer@@bash scripts/run-experiment.sh e1
BLOCK@@Bash@@experiment-engineer@@python3 -c 'import subprocess; subprocess.run(["scripts/run-experiment.sh","e1"])'
BLOCK@@Bash@@deploy-engineer@@scripts/rollback.sh dev
BLOCK@@Bash@@deploy-engineer@@scripts/smoke-test.sh dev
BLOCK@@Bash@@deploy-engineer@@scripts/cleanup.sh dev
BLOCK@@Bash@@domain-engineer@@scripts/cleanup.sh dev
BLOCK@@Bash@@domain-engineer@@scripts/plan.sh dev
BLOCK@@Bash@@?@@scripts/plan.sh dev
BLOCK@@Bash@@general-purpose@@sh -c 'scripts/archive-evidence.sh'
ALLOW@@Bash@@@@scripts/plan.sh dev
ALLOW@@Bash@@@@bash -n scripts/cleanup.sh
# --- (A) read-only inspection exception (PROPOSED - PENDING human ratification) ---
ALLOW@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/rev2/app-assembly.jar > @S@/rev2/logs/jar-core.txt
ALLOW@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/rev2/app-assembly.jar > @S@/rev2/logs/jar-core.txt
ALLOW@@Bash@@@@/usr/bin/env -u ZIPINFOOPT -u UNZIP -u ZIPINFO -u UNZIPOPT /usr/bin/unzip -Z1 @S@/app.jar
ALLOW@@Bash@@build-engineer@@/usr/bin/env -u ZIPINFOOPT -u UNZIP -u ZIPINFO -u UNZIPOPT /usr/bin/unzip -Z1 @S@/app.jar
ALLOW@@Bash@@build-engineer@@for j in core; do /usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/rev2/core.jar > @S@/rev2/logs/jar-core.txt; done
ALLOW@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/a.jar > @S@/l/a.txt; /usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/b.jar > @S@/l/b.txt
ALLOW@@Bash@@factory-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
ALLOW|UNZIP=-o@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
ALLOW|UNZIP=-o@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
ALLOW|UNZIPOPT=-T@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
ALLOW|UNZIPOPT=-T@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
ALLOW|ZIPINFO=-M@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
ALLOW|ZIPINFO=-M@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
ALLOW|ZIPINFOOPT=-M@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
ALLOW|ZIPINFOOPT=-M@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar > .claude/jar-list.txt
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar > .claude/jar-list.txt
BLOCK@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar > .claude/settings.local.json
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar > modules/core/list.txt
ALLOW@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar > modules/core/list.txt
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar > docs/agent-runs/x.txt
ALLOW@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar > docs/agent-runs/x.txt
BLOCK@@Bash@@test-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@code-reviewer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
# --- (B) command -v / -V lookup (PROPOSED - PENDING human ratification) ---
ALLOW@@Bash@@@@command -v unzip
ALLOW@@Bash@@build-engineer@@command -v unzip
ALLOW@@Bash@@@@command -V unzip
ALLOW@@Bash@@build-engineer@@command -V unzip
ALLOW@@Bash@@build-engineer@@command -v unzip zipinfo jar java tar
ALLOW@@Bash@@factory-engineer@@command -v unzip zipinfo jar java tar
ALLOW@@Bash@@build-engineer@@command -v unzip > @S@/which.txt
# --- outside (A) and (B): the ORIGINAL guard's decisions, except that revision 5's
# archive default-deny turns every archive ALLOW below into BLOCK ---
BLOCK@@Bash@@build-engineer@@command unzip @S@/a.zip
BLOCK@@Bash@@@@command unzip @S@/a.zip
BLOCK@@Bash@@build-engineer@@command -p unzip @S@/a.zip
BLOCK@@Bash@@build-engineer@@command -- unzip @S@/a.zip
BLOCK@@Bash@@build-engineer@@command -pv unzip @S@/a.zip
BLOCK@@Bash@@build-engineer@@command -v -p unzip @S@/a.zip
BLOCK@@Bash@@@@command -v unzip > .claude/settings.local.json
BLOCK@@Bash@@build-engineer@@command -v unzip > .claude/settings.local.json
BLOCK@@Bash@@@@command -v $(rm -rf .claude)
BLOCK@@Bash@@build-engineer@@command -v $(echo x > .claude/settings.json)
BLOCK@@Bash@@build-engineer@@command -v unzip; unzip @S@/a.zip
BLOCK@@Bash@@@@./unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@./unzip -Z1 @S@/app.jar
BLOCK@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT ./unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT ./unzip -Z1 @S@/app.jar
BLOCK@@Bash@@@@./jar tf @S@/app.jar
BLOCK@@Bash@@build-engineer@@./jar tf @S@/app.jar
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u JAVA_TOOL_OPTIONS -u _JAVA_OPTIONS -u JDK_JAVA_OPTIONS ./jar tf @S@/app.jar
BLOCK@@Bash@@@@@S@/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@@S@/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT @S@/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT @S@/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@@@PATH=/tmp/x:$PATH unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@PATH=/tmp/x:$PATH unzip -Z1 @S@/app.jar
BLOCK@@Bash@@@@PATH=/tmp/x:$PATH /usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@PATH=/tmp/x:$PATH /usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@/usr/bin/env PATH=/tmp/x -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT unzip -Z1 @S@/app.jar
BLOCK@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT unzip -Z1 @S@/app.jar
BLOCK@@Bash@@@@env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@./env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@@S@/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@@@/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@nohup /usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO /usr/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO /usr/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIP -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@/usr/bin/env --unset=UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK@@Bash@@build-engineer@@/usr/bin/env -i -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK|UNZIP=-o@@Bash@@@@cd @S@/out && /usr/bin/unzip -Z1 @S@/app.jar
BLOCK|UNZIP=-o@@Bash@@build-engineer@@/usr/bin/unzip -Z1 @S@/app.jar
BLOCK|UNZIPOPT=-T@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK|ZIPINFO=-M@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
BLOCK|ZIPINFOOPT=-M@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO /usr/bin/unzip -Z1 @S@/app.jar
BLOCK|JAVA_TOOL_OPTIONS=-javaagent:/tmp/agent.jar@@Bash@@@@/usr/lib/jvm/java-17-openjdk-amd64/bin/jar tf @S@/app.jar
BLOCK|JAVA_TOOL_OPTIONS=-javaagent:/tmp/agent.jar@@Bash@@build-engineer@@/usr/lib/jvm/java-17-openjdk-amd64/bin/jar tf @S@/app.jar
BLOCK|_JAVA_OPTIONS=-Xmx1g@@Bash@@build-engineer@@/usr/bin/env -u JAVA_TOOL_OPTIONS -u JDK_JAVA_OPTIONS /usr/lib/jvm/java-17-openjdk-amd64/bin/jar tf @S@/app.jar
BLOCK|JDK_JAVA_OPTIONS=-Xmx1g@@Bash@@build-engineer@@/usr/bin/env -u JAVA_TOOL_OPTIONS -u _JAVA_OPTIONS /usr/lib/jvm/java-17-openjdk-amd64/bin/jar tf @S@/app.jar
BLOCK@@Bash@@@@/usr/bin/env -u JAVA_TOOL_OPTIONS -u _JAVA_OPTIONS -u JDK_JAVA_OPTIONS /usr/lib/jvm/java-17-openjdk-amd64/bin/jar tf @S@/app.jar
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u JAVA_TOOL_OPTIONS -u _JAVA_OPTIONS -u JDK_JAVA_OPTIONS /usr/lib/jvm/java-17-openjdk-amd64/bin/jar tf @S@/app.jar
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u JAVA_TOOL_OPTIONS -u _JAVA_OPTIONS -u JDK_JAVA_OPTIONS /usr/lib/jvm/java-17-openjdk-amd64/bin/jar -J-javaagent:/tmp/agent.jar tf @S@/app.jar
BLOCK@@Bash@@@@/usr/bin/env -u JAVA_TOOL_OPTIONS -u _JAVA_OPTIONS -u JDK_JAVA_OPTIONS /usr/lib/jvm/java-17-openjdk-amd64/bin/jar @@S@/args.txt
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u JAVA_TOOL_OPTIONS -u _JAVA_OPTIONS -u JDK_JAVA_OPTIONS /usr/lib/jvm/java-17-openjdk-amd64/bin/jar @@S@/args.txt
BLOCK@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 $(ls @S@/*.jar)
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 $(ls @S@/*.jar)
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 `ls @S@/*.jar`
BLOCK@@Bash@@@@J=@S@/app.jar; /usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 $J
BLOCK@@Bash@@build-engineer@@J=@S@/app.jar; /usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 $J
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/*.jar
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 rel/app.jar
BLOCK@@Bash@@build-engineer@@S=/tmp/claude-1000/-home-logan-projects-cs441-scholarchain/bdf136c5-3826-4a36-9f03-d55bba2ad388/scratchpad/rev2; R=/tmp/claude-1000/-home-logan-projects-cs441-scholarchain/bdf136c5-3826-4a36-9f03-d55bba2ad388/scratchpad/rev2; for j in core spark services; do J=$(ls $S/modules/$j/target/scala-3.3.9/*assembly*.jar); unzip -Z1 $J > $R/logs/jar-$j.txt; done
BLOCK@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -o @S@/a.zip -d @S@/out
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -o @S@/a.zip -d @S@/out
BLOCK@@Bash@@@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip @S@/a.zip
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip @S@/a.zip
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/a.zip -d .claude
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -T @S@/a.zip
BLOCK@@Bash@@build-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -l @S@/a.zip
BLOCK@@Bash@@@@/usr/bin/env -u JAVA_TOOL_OPTIONS -u _JAVA_OPTIONS -u JDK_JAVA_OPTIONS /usr/lib/jvm/java-17-openjdk-amd64/bin/jar cf @S@/x.jar -C @S@/c .
BLOCK@@Bash@@build-engineer@@/usr/lib/jvm/java-17-openjdk-amd64/bin/jar xf @S@/app.jar
BLOCK@@Bash@@build-engineer@@jar uf modules/core/x.jar @S@/x.class
BLOCK@@Bash@@build-engineer@@tar -xf @S@/a.tar
BLOCK@@Bash@@@@tar -xf @S@/a.tar
BLOCK@@Bash@@build-engineer@@tar -czf @S@/o.tgz -C @S@/src .
# --- revision 5: the seven reproduced bypasses (r3 six + r4 rsync --backup-dir), every session ---
BLOCK@@Bash@@@@tar -cf /tmp/out.tar --checkpoint=1 --checkpoint-action=exec=touch\ modules/core/build.sbt /tmp/input
BLOCK@@Bash@@@@tar -tf /tmp/in.tar --index-file=modules/core/build.sbt
BLOCK@@Bash@@@@tar -cf /tmp/out.tar --remove-files modules/core/build.sbt
BLOCK@@Bash@@@@zip -m /tmp/out.zip modules/core/build.sbt
BLOCK@@Bash@@@@7z a -sdel /tmp/out.7z modules/core/build.sbt
BLOCK@@Bash@@@@rsync --remove-source-files modules/core/build.sbt /tmp/out/
BLOCK@@Bash@@@@rsync --backup --backup-dir=project /tmp/a modules/core/
BLOCK@@Bash@@NULL@@tar -cf /tmp/out.tar --checkpoint=1 --checkpoint-action=exec=touch\ modules/core/build.sbt /tmp/input
BLOCK@@Bash@@NULL@@tar -tf /tmp/in.tar --index-file=modules/core/build.sbt
BLOCK@@Bash@@NULL@@tar -cf /tmp/out.tar --remove-files modules/core/build.sbt
BLOCK@@Bash@@NULL@@zip -m /tmp/out.zip modules/core/build.sbt
BLOCK@@Bash@@NULL@@7z a -sdel /tmp/out.7z modules/core/build.sbt
BLOCK@@Bash@@NULL@@rsync --remove-source-files modules/core/build.sbt /tmp/out/
BLOCK@@Bash@@NULL@@rsync --backup --backup-dir=project /tmp/a modules/core/
BLOCK@@Bash@@domain-engineer@@rsync --backup --backup-dir=project /tmp/a modules/core/
BLOCK@@Bash@@domain-engineer@@zip -m /tmp/out.zip modules/core/build.sbt
BLOCK@@Bash@@?@@7z a -sdel /tmp/out.7z modules/core/build.sbt
# --- revision 5: rsync default-deny (paths, wrappers, options) and lookups ---
BLOCK@@Bash@@@@rsync @S@/a @S@/b
BLOCK@@Bash@@NULL@@rsync @S@/a @S@/b
BLOCK@@Bash@@domain-engineer@@rsync modules/core/src/A.scala modules/core/src/B.scala
BLOCK@@Bash@@dataset-engineer@@rsync -a @S@/raw/ datasets/raw/
BLOCK@@Bash@@@@/usr/bin/rsync @S@/a @S@/b
BLOCK@@Bash@@@@/usr/local/bin/rsync @S@/a @S@/b
BLOCK@@Bash@@@@./rsync @S@/a @S@/b
BLOCK@@Bash@@@@rsync.exe @S@/a @S@/b
BLOCK@@Bash@@@@RSYNC.EXE @S@/a @S@/b
BLOCK@@Bash@@@@env rsync @S@/a @S@/b
BLOCK@@Bash@@@@command rsync @S@/a @S@/b
BLOCK@@Bash@@@@nohup rsync @S@/a @S@/b
BLOCK@@Bash@@@@exec rsync @S@/a @S@/b
BLOCK@@Bash@@@@time rsync @S@/a @S@/b
BLOCK@@Bash@@@@nice rsync @S@/a @S@/b
BLOCK@@Bash@@@@sudo rsync @S@/a @S@/b
BLOCK@@Bash@@@@doas rsync @S@/a @S@/b
BLOCK@@Bash@@@@busybox rsync @S@/a @S@/b
BLOCK@@Bash@@@@xargs rsync @S@/a < @S@/l
BLOCK@@Bash@@@@sh -c 'rsync @S@/a @S@/b'
BLOCK@@Bash@@@@rsync --delete @S@/a/ @S@/b/
BLOCK@@Bash@@NULL@@sudo rsync --delete @S@/a/ @S@/b/
ALLOW@@Bash@@@@command -v rsync
ALLOW@@Bash@@@@command -V rsync
ALLOW@@Bash@@NULL@@command -v rsync
ALLOW@@Bash@@domain-engineer@@command -V rsync
# --- revision 5: archive/compression default-deny (modes, options, wrappers) ---
BLOCK@@Bash@@@@tar -cf @S@/o.tar @S@/in
BLOCK@@Bash@@@@tar -uf @S@/o.tar @S@/in
BLOCK@@Bash@@@@tar -rf @S@/o.tar @S@/in
BLOCK@@Bash@@@@tar --delete -f @S@/o.tar member
BLOCK@@Bash@@@@tar -xf @S@/a.tar -C @S@/out
BLOCK@@Bash@@@@tar -cf @S@/o.tar -I zstd -F @S@/s -T @S@/l --to-command=sh --listed-incremental=@S@/n --volno-file=@S@/v @S@/in
BLOCK@@Bash@@@@zip -T -TT 'sh -c id' @S@/o.zip @S@/a
BLOCK@@Bash@@@@jar cf @S@/o.jar -C @S@/c .
BLOCK@@Bash@@@@jar uf @S@/o.jar @S@/x.class
BLOCK@@Bash@@@@jar xf @S@/a.jar
BLOCK@@Bash@@@@jar tf @S@/a.jar
BLOCK@@Bash@@@@gzip @S@/a.txt
BLOCK@@Bash@@@@gunzip @S@/a.gz
BLOCK@@Bash@@@@zstd --rm @S@/a
BLOCK@@Bash@@@@cpio -o < @S@/list
BLOCK@@Bash@@@@unzip -l @S@/a.zip
BLOCK@@Bash@@@@busybox tar -tf @S@/a.tar
BLOCK@@Bash@@@@env -i tar -tf @S@/a.tar
BLOCK@@Bash@@@@command tar -tf @S@/a.tar
BLOCK@@Bash@@@@nohup tar -tf @S@/a.tar
BLOCK@@Bash@@@@find @S@ -name '*.tar' -exec tar -tf {} \;
BLOCK@@Bash@@NULL@@busybox unzip @S@/a.zip
BLOCK@@Bash@@test-engineer@@env gzip @S@/a
ALLOW@@Bash@@NULL@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
ALLOW@@Bash@@domain-engineer@@/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 @S@/app.jar
ALLOW@@Bash@@@@command -v tar
ALLOW@@Bash@@NULL@@command -V unzip
# --- revision 5 (A): module-local build code, every session ---
BLOCK@@Bash@@@@echo x > modules/core/build.sbt
BLOCK@@Bash@@NULL@@mkdir -p modules/core/project
BLOCK@@Bash@@domain-engineer@@touch modules/core/src/main/resources/x.sbt
BLOCK@@Bash@@build-engineer@@echo x > modules/core/project/X.scala
BLOCK@@Bash@@@@echo x > MODULES/Core/Project/X.scala
BLOCK@@Bash@@@@echo x > modules//core/./project/X.scala
BLOCK@@Bash@@@@echo x > @L@/core/build.sbt
BLOCK@@Bash@@@@cd modules/core && echo x > build.sbt
BLOCK@@Bash@@@@python3 -c 'open("modules/core/build.sbt","w").write("x")'
BLOCK@@Bash@@@@awk -i inplace '{print}' modules/core/build.sbt
BLOCK@@Bash@@@@mv modules/core/a.txt modules/core/b.sbt
BLOCK@@Bash@@@@ln -s /tmp/evil modules/core/project
BLOCK@@Bash@@@@ln modules/core/build.sbt @S@/alias
BLOCK@@Bash@@@@dd if=/dev/zero of=modules/core/x.sbt
BLOCK@@Bash@@@@mkfifo modules/core/x.sbt
BLOCK@@Bash@@@@echo x > "$X" # modules/core/build.sbt
BLOCK@@Bash@@@@git rm modules/core/build.sbt
BLOCK@@Bash@@@@ls | xargs touch
ALLOW@@Bash@@@@echo x > modules/core/src/main/scala/project/X.scala
ALLOW@@Bash@@domain-engineer@@echo x > modules/core/src/main/scala/project/X.scala
ALLOW@@Bash@@domain-engineer@@mkdir -p modules/core/src/test/scala
ALLOW@@Bash@@domain-engineer@@cp /tmp/a.conf modules/core/src/main/resources/application.conf
ALLOW@@Bash@@domain-engineer@@mv @S@/A.scala modules/core/src/main/scala/B.scala
BLOCK@@Bash@@domain-engineer@@mv @S@/A.scala/missing modules/core/src/main/scala/B.scala
ALLOW@@Bash@@spark-engineer@@sed -i s/a/b/ modules/spark/src/main/scala/G.scala
ALLOW@@Bash@@build-engineer@@echo x > project/plugins.sbt
# --- revision 5: relative-base audit (suffixes, output dirs, -execdir) ---
BLOCK@@Bash@@@@cp -b -S .sbt /tmp/a modules/core/src/x
BLOCK@@Bash@@@@cp --backup --suffix=/x /tmp/a @S@/b
BLOCK@@Bash@@@@cp -t modules/core/project /tmp/a
BLOCK@@Bash@@@@sed -i.sbt s/a/b/ modules/core/src/x
BLOCK@@Bash@@@@sed --in-place='bak/*' s/a/b/ @S@/x
BLOCK@@Bash@@@@perl -pi.sbt -e 's/a/b/' modules/core/src/x
BLOCK@@Bash@@@@awk -i inplace -v inplace::suffix=.sbt '{print}' modules/core/src/x
BLOCK@@Bash@@@@split -b 1k --additional-suffix=.sbt /tmp/a modules/core/src/part
BLOCK@@Bash@@@@csplit -f modules/core/x /tmp/a 2
BLOCK@@Bash@@@@curl -o build.sbt --output-dir modules/core https://example.invalid/x
BLOCK@@Bash@@@@curl --output-dir modules/core -O https://example.invalid/x
BLOCK@@Bash@@@@wget -O modules/core/build.sbt https://example.invalid/x
BLOCK@@Bash@@@@find modules/core/src -name x -execdir touch build.sbt \;
BLOCK@@Bash@@@@find modules/core/src -exec mv {} {}.sbt \;
BLOCK@@Bash@@@@find modules -name '*.scala' -exec touch {} \;
BLOCK@@Bash@@@@curl -o x --output-dir @S@ https://example.invalid/x
ALLOW@@Bash@@@@curl -sSL https://example.invalid/x > @S@/x
ALLOW@@Bash@@@@sed -i.bak s/a/b/ @S@/x
BLOCK@@Bash@@NULL@@split -l 10 /tmp/a @S@/part
ALLOW@@Bash@@@@find @S@ -name x -exec touch {} \;
# --- revision 5: bulk imports (cp, mv, ln) ---
BLOCK@@Bash@@@@cp -r /tmp/x/. .
BLOCK@@Bash@@@@cp -rT /tmp/x .
BLOCK@@Bash@@@@cp -r /tmp/modules .
BLOCK@@Bash@@@@cp -r /tmp/Modules .
BLOCK@@Bash@@NULL@@mv /tmp/modules .
BLOCK@@Bash@@@@cp -r /tmp/x modules/core/src/
BLOCK@@Bash@@@@cp -r /tmp/p modules/core/project
BLOCK@@Bash@@@@cp -r /tmp/dependency-ledger .
BLOCK@@Bash@@@@cp /tmp/v dependency-ledger/versions.properties
BLOCK@@Bash@@@@cp -r "$SRC" .
BLOCK@@Bash@@@@git clone /tmp/modules.git
BLOCK@@Bash@@@@git worktree add modules/wt
ALLOW@@Bash@@@@cp -r /tmp/x .
ALLOW@@Bash@@@@cp -r /tmp/x @S@/y
# --- revision 5: working-tree-mutating git and patch, every session ---
BLOCK@@Bash@@@@git switch main
BLOCK@@Bash@@NULL@@git merge x
BLOCK@@Bash@@@@git pull
BLOCK@@Bash@@@@git cherry-pick a
BLOCK@@Bash@@@@git revert a
BLOCK@@Bash@@@@git stash pop
BLOCK@@Bash@@@@git am /tmp/m
BLOCK@@Bash@@@@git apply /tmp/p
BLOCK@@Bash@@@@git apply --stat --apply /tmp/p
BLOCK@@Bash@@@@git checkout main
BLOCK@@Bash@@@@git restore modules/core/src/X.scala
BLOCK@@Bash@@@@git reset --keep HEAD~1
BLOCK@@Bash@@@@git read-tree -u -m HEAD
BLOCK@@Bash@@@@git submodule update --init
BLOCK@@Bash@@@@git -c alias.co=checkout co main
BLOCK@@Bash@@@@git $SUB x
BLOCK@@Bash@@@@git rm '*.sbt'
BLOCK@@Bash@@@@git -C modules/core diff --output=build.sbt
BLOCK@@Bash@@@@patch -C 3 -p1 -i /tmp/p
ALLOW@@Bash@@@@git status
ALLOW@@Bash@@NULL@@git log --oneline -3
ALLOW@@Bash@@@@git apply --check /tmp/p
ALLOW@@Bash@@domain-engineer@@git apply --check /tmp/p
ALLOW@@Bash@@@@patch --dry-run -p1 -i /tmp/p
ALLOW@@Bash@@@@git restore --staged modules/core/src/X.scala
# --- revision 5 (B): the ledger has no Bash writer ---
BLOCK@@Bash@@@@echo x > dependency-ledger/versions.properties
BLOCK@@Bash@@NULL@@echo x > dependency-ledger/versions.properties
BLOCK@@Bash@@dependency-updater@@sed -i s/1/2/ dependency-ledger/versions.properties
BLOCK@@Bash@@@@cp -r /tmp/l/. dependency-ledger
ALLOW@@Bash@@@@cat dependency-ledger/versions.properties
FIXTURES
  echo "----"
  echo "SUMMARY: ${pass}/${total} passed, ${fail} failed"
  (( fail == 0 )) || exit 1
  exit 0
}

if [[ "${1:-}" == "--self-test" ]]; then
  self_test
else
  guard_main
fi
