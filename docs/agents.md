# ScholarChain Agent Roster and Authority Matrix

- **Matrix source:** human-supplied authoritative matrix, Phase 1 instruction, 2026-10-27 (Logan Loch, human architect). The matrix was relayed to factory-engineer by the orchestrator session.
- **Phase 1 repair (2026-10-27):** the human architect reviewed the Phase 1 artifacts and did NOT ratify them. The human-specified corrections are applied here:
  - documentation-engineer row interpretation
  - human-owned `docs/agent-runs/**`
  - path refinements for the one-writer audit
  - guard repair
  - agent_type and MCP verification status
  - wrong-owner probe
- **Phase 1 final semantic repairs (2026-10-27):** after a full review of the consolidated candidate, the human architect explicitly requested these changes as PROPOSED - PENDING human ratification working-tree changes (section 14 labels each one WIDENING or NARROWING):
  - Bash writes by subagents obey the same one-writer map as Write/Edit
  - incident-responder rollback execution fence
  - rulings O1, O4 and O5
  - ten exact infra-engineer script paths
  - `reports/final-report.md` for documentation-engineer
  - the exact dependency ledger file, its schema and its workflow
  - the `.claude/.last-test-run` carve-out
  - the Stop gate accepting only `.claude/.last-test-run` as test evidence (later correction, same day)
- **A/B factory amendment, revision 5 (2026-11-02):** human-requested, all **NARROWING**, rebuilt from HEAD `d116c2c` after revisions 3 and 4 were rejected. It covers (A) module-local build code, default-deny of archive tools and rsync, bulk imports and mutating git for every session, and (B) the literal dependency ledger (section 4 H14-H17, section 14). Proposed as PROPOSED - PENDING human ratification; **RATIFIED by the human architect and committed as `2f96d49` (2026-11-03)**.
- **Factory amendment, revision 7 (2026-11-03):** human-requested after the fresh-session review of revision 5 (REQUEST CHANGES, findings 1-10). **PROPOSED - PENDING human ratification**; **NARROWING** except one **NEUTRAL** instruction correction (dependency-updater). It closes substitution, shell-stdin, wrapper-option, control-flow, cp-option, inline tree-API and git configuration gaps, and fences every recursive or tree operation beneath `modules/` (section 3 "Revision 7 fences", section 4 H18-H24, section 14). Not in force until ratified and a fresh session starts.
- **Artifact status (ratification history):**
  - Phase 1 control plane: ratified by the human gate recorded in `docs/agent-runs/phase-01/human-gate.md` (commit `0e2c1f0`, 2026-10-27). That gate kept the frozen PENDING wording of the Phase 1 files as the record of their pre-ratification review state; it was not rewritten mechanically.
  - Guard revision 6: ratified, commit `83acec5` (2026-10-29).
  - Factory amendment revision 5: ratified, commit `2f96d49` (2026-11-03).
  - Revision 7 (this candidate): PROPOSED - PENDING human ratification.
  - PENDING labels below that predate those commits record the review state at the time; the commits above supersede them.
- **Already ratified:** `.claude/agents/factory-engineer.md` (seed commit `fb107aa`). Only the seed text is ratified: the 2026-10-27 working-tree amendment to its section 3 rule 1 is PROPOSED - PENDING human ratification (section 14).
- **Author / single writer of this file:** factory-engineer. Nothing in this file is ratified by factory-engineer itself.
- **Activation:** constitutional changes take effect only after (1) human ratification and (2) a fresh Claude Code session.

Status vocabulary:
- **MATRIX** = transcribed from the human-supplied matrix.
- **HUMAN-SPECIFIED** = path or rule given by the human architect (2026-10-27 repair), implemented, PENDING human ratification.
- **PROPOSED - awaiting human ratification** = drafted by factory-engineer and not enforced.
- **PENDING RATIFICATION** = implemented narrowing awaiting confirmation.
- **CONFIGURED** = written into configuration. **VERIFIED** = observed working in a live session. Nothing MCP-related or agent_type-related is VERIFIED yet.

---

## 1. Operating model

1. **The orchestrator is the main Claude Code session.** It is not a subagent and has no agent file. It receives human requests, routes each task to exactly one owning agent, and carries results between agents.
2. **Subagents do not invoke one another.** No agent definition grants the `Agent`/`Task` tool. All routing passes through the orchestrator. When an agent meets out-of-scope work, it stops and returns `ROUTE-TO: <agent>` in its report.
3. **One owner per artifact.** Every agent-writable path has exactly one owning agent (section 5: the one-writer audit passes). Only factory-engineer writes the controlled files: `CLAUDE.md`, `docs/agents.md`, `.claude/agents/*`, `.claude/hooks/*`, `.claude/commands/*`, `.claude/settings.json`, `.mcp.json`.
4. **Human-owned evidence.** `docs/agent-runs/**` belongs to NO agent. It holds human ratification records and other human decisions. Implementation agents never write or rewrite it. The orchestrator (main session) may later assemble agent reports there for the human. Agents return evidence content in their reports instead of writing it.
5. **Reviewers are read-only.** They report findings, and author agents apply them.
6. **Humans gate** constitutional changes and outward-facing or irreversible actions (section 7).

---

## 2. Authoritative ownership matrix (MATRIX - verbatim transcription)

| Agent | Owns | Must not | Gate |
|---|---|---|---|
| factory-engineer | CLAUDE.md, docs/agents.md, .claude/**, .mcp.json | application, data, build, infrastructure, deployment work | human constitutional ratification and code review |
| build-engineer | build.sbt, project/*, .scalafmt.conf, local compose files, packaging, .gitignore | application source, version-only maintenance, Terraform, deployment | sbt check and code review |
| domain-engineer | modules/core/**, shared domain records, stable identifiers, serialization contracts, configuration contracts | dataset retrieval, distributed jobs, storage adapters, service routes, infrastructure | contract tests, sbt check, code review |
| dataset-engineer | datasets/**, dataset manifest, download and sampling scripts, schema notes, license records | Hadoop analytics, Spark analytics, entity-match policy | dataset validation tests and manifest review |
| hadoop-engineer | modules/hadoop/**, MapReduce jobs, Hadoop integration tests, counters, rejected-record formats | Spark jobs, storage clients, service APIs | local or EMR sample run and deterministic output checks |
| entity-resolution-engineer | modules/entity-resolution/**, blocking keys, match features, thresholds, calibration tools, match decision schemas | graph analytics, API synthesis, infrastructure | gold-set evaluation and match-policy review |
| spark-engineer | modules/spark/**, graph construction, graph analytics, evidence-path generation | Hadoop parser ownership, runtime API, Terraform | Spark tests, sample run, output invariants |
| storage-engineer | modules/storage/**, loaders and adapters for S3, Neptune, DynamoDB, S3 Vectors, optional OpenSearch | Terraform, answer synthesis, runtime HTTP routes | contract tests and bounded load test |
| rag-engineer | modules/rag/**, query plans, retrieval fusion, evidence bundles, prompts, claim verification | HTTP transport, cloud deployment, dataset acquisition | retrieval and groundedness evaluation |
| service-engineer | modules/services/**, REST models, routes, health checks, runtime composition | Hadoop algorithms, Spark algorithms, Terraform, agent constitution | API tests and sbt check |
| test-engineer | adversarial and cross-module tests under tests/**, designated test source trees | production implementation | exact pass/fail report with no production edits |
| code-reviewer | no implementation artifacts; review reports only | any write or edit | read-only verified verdict |
| infra-engineer | infra/terraform/**, deployment scripts, smoke-test scripts, reproduction scripts, cleanup scripts, optional GitHub workflows | terraform apply, live deployment, application source | format, validate, plan, script syntax checks, security scan, human approval |
| deploy-engineer | deployment execution reports, release records | author Terraform, author deployment scripts | approved plan, clean tree, smoke tests, rollback gate |
| experiment-engineer | experiments/**, load-tests/**, experiment manifests, raw result collectors | alter production algorithms to improve reported results | reproducible run and immutable raw results |
| documentation-engineer | README.md; docs/** EXCEPT docs/agents.md, docs/agent-runs/**, docs/incidents/**; final report; diagrams; demo script | invent results, change implementation | link check, command replay, evidence review |
| incident-responder | docs/incidents/**, diagnosis reports, approved rollback and bounded recovery actions | schema changes, destructive data repair, infrastructure authorship | human escalation for data, security, or destructive actions |
| dependency-updater | version values in the approved dependency ledger, dependency update reports | build structure, application features, major upgrades without approval | sbt check, vulnerability review, code review |

**Correction (human architect, 2026-10-27):** the documentation-engineer row is authoritatively "README.md; docs/** EXCEPT docs/agents.md, docs/agent-runs/**, docs/incidents/**; final report; diagrams; demo script". The earlier transcription and interpretation, which gave documentation-engineer `docs/agent-runs/**` and `docs/incidents/**`, was wrong and has been withdrawn. The results:
- `docs/agents.md` stays factory-engineer's.
- `docs/incidents/**` is incident-responder's.
- `docs/agent-runs/**` is human-owned (section 1, item 4).

**Carve-out (ratified definition prevails):** factory-engineer's MATRIX row says `.claude/**`. Its ratified definition limits it to:
- `.claude/agents/*`
- `.claude/hooks/*`
- `.claude/commands/*`
- `.claude/settings.json`

It prohibits `.claude/settings.local.json`. The narrower ratified scope is what is implemented. Other `.claude/**` paths are human-only.

---

## 3. Roster: role class, tools, MCP, enforced write globs (PENDING human ratification)

"Enforced write globs" are exactly the globs `.claude/hooks/enforce-write-scope.sh` permits for that `agent_type` (`enforce-write-scope.sh --list-globs`). They implement the proposed Phase 1 constitutional ownership of section 4. `**` means any depth, and `*` means within one path segment. MCP tool names are CONFIGURED and UNVERIFIED (section 10).

<!-- roster:begin -->
| Agent | Role class | Tools | MCP servers (CONFIGURED) | Enforced write globs | Agent-scoped hook fences (UNVERIFIED, depend on agent_type) |
|---|---|---|---|---|---|
| `factory-engineer` | author | Read, Grep, Glob, Write, Edit, Bash | none | CLAUDE.md, docs/agents.md, .claude/agents/\*, .claude/hooks/\*, .claude/commands/\*, .claude/settings.json, .mcp.json | sole writer of controlled files (Write/Edit). Its Bash may only chmod under .claude/hooks/ |
| `build-engineer` | author | Read, Grep, Glob, Write, Edit, Bash | none | build.sbt, project/\*\*, .scalafmt.conf, .gitignore, compose\*.yml, compose\*.yaml, docker-compose\*.yml, docker-compose\*.yaml | write globs |
| `domain-engineer` | author | Read, Grep, Glob, Write, Edit, Bash | none | modules/core/\*\* | write globs |
| `dataset-engineer` | author | Read, Grep, Glob, Write, Edit, Bash | none | datasets/\*\* | write globs |
| `hadoop-engineer` | author | Read, Grep, Glob, Write, Edit, Bash | none | modules/hadoop/\*\* | write globs |
| `entity-resolution-engineer` | author | Read, Grep, Glob, Write, Edit, Bash | none | modules/entity-resolution/\*\* | write globs |
| `spark-engineer` | author | Read, Grep, Glob, Write, Edit, Bash | none | modules/spark/\*\* | write globs |
| `storage-engineer` | author | Read, Grep, Glob, Write, Edit, Bash, mcp__aws-docs__search_documentation, mcp__aws-docs__read_documentation | aws-docs | modules/storage/\*\* | write globs |
| `rag-engineer` | author | Read, Grep, Glob, Write, Edit, Bash | none | modules/rag/\*\* | write globs |
| `service-engineer` | author | Read, Grep, Glob, Write, Edit, Bash | none | modules/services/\*\* | write globs |
| `test-engineer` | author | Read, Grep, Glob, Write, Edit, Bash | none | tests/\*\* | write globs. Bash limited to `sbt` (no eval/set/console/run/publish) and read-only git, unchained |
| `code-reviewer` | reviewer | Read, Grep, Glob | none | none | any Bash blocked (defense in depth; it has no Bash tool) |
| `infra-engineer` | author | Read, Grep, Glob, Write, Edit, Bash, mcp__terraform__search_providers, mcp__terraform__get_provider_details, mcp__terraform__search_modules, mcp__terraform__get_module_details, mcp__aws-api__call_aws, mcp__aws-api__suggest_aws_commands, mcp__aws-docs__search_documentation, mcp__aws-docs__read_documentation | terraform, aws-api, aws-docs | infra/terraform/\*\*, scripts/check.sh, scripts/package.sh, scripts/plan.sh, scripts/deploy.sh, scripts/smoke-test.sh, scripts/run-bounded-pipeline.sh, scripts/run-experiment.sh, scripts/archive-evidence.sh, scripts/cleanup.sh, scripts/rollback.sh, .github/workflows/\*\* (authoring only) | AWS read-only ops only. May execute only plan.sh, check.sh, package.sh (section 5, O4). Cannot execute deploy, rollback, smoke-test, cleanup, run-bounded-pipeline, run-experiment, archive-evidence or release scripts, `make deploy`, cdk/sam/helm/kubectl mutation, `gh workflow run` |
| `deploy-engineer` | utility | Read, Grep, Glob, Write, Bash, mcp__aws-api__call_aws, mcp__github__list_releases, mcp__github__list_tags, mcp__github__get_commit, mcp__github__list_workflow_runs | aws-api, github | reports/deployments/\*\*, reports/releases/\*\* (Write tool only, create-only) | Bash allowlist: read-only git, `sbt check`, approved script (deploy.sh, smoke-test.sh, rollback.sh) + approved environment (scripts PENDING; environments NONE) |
| `experiment-engineer` | author | Read, Grep, Glob, Write, Edit, Bash | none | experiments/\*\*, load-tests/\*\* | write globs. `scripts/run-experiment.sh` execution blocked (no work-order/cost gate mechanism yet) |
| `documentation-engineer` | author | Read, Grep, Glob, Write, Edit, Bash | none | README.md, docs/\*\* EXCEPT docs/agents.md, docs/agent-runs/\*\*, docs/incidents/\*\*; reports/final-report.md (exact file) | write globs and exclusions |
| `incident-responder` | author | Read, Grep, Glob, Write, Edit, Bash, mcp__aws-api__call_aws, mcp__aws-api__suggest_aws_commands, mcp__github__list_commits, mcp__github__get_commit, mcp__github__list_workflow_runs | aws-api, github | docs/incidents/\*\* | write globs. Bash: read-only diagnosis; `scripts/rollback.sh` / `scripts/smoke-test.sh` only with an approved environment (none: BLOCKED); no other script, Terraform, cdk/helm/kubectl mutation, `make deploy`, AWS mutation |
| `dependency-updater` | author | Read, Grep, Glob, Write, Edit, Bash, mcp__github__list_releases, mcp__github__get_file_contents, mcp__github__list_dependabot_alerts | github | dependency-ledger/versions.properties (exact file), reports/dependency-updates/\*\* | write globs. Bash limited like test-engineer |
<!-- roster:end -->

**Rules that apply to every agent (agent-independent, enforced without agent_type):**
- **Revision 5 fences (RATIFIED, commit `2f96d49`, 2026-11-03; originally proposed as PROPOSED - PENDING human ratification).** These apply to every Claude session: the main session, missing or null `agent_type`, every subagent, build-engineer and every module owner.
  - One predicate, `enforce-write-scope.sh` `fenced_reason` (exposed as `--check-fenced plain|tree|import`; revision 7 adds `shallow`), serves Write/Edit/MultiEdit/NotebookEdit, `--check-owner` and `guard-dangerous.sh`. Paths are compared case-insensitively after normalisation, on their lexical, resolved and partially resolved forms.
  - **Module-local build code has no owner:** any `*.sbt` beneath `modules/` (any segment ending in `.sbt`), and `modules/<module>/project` with everything below it. `modules/<module>/src/**/project/` is ordinary source. A human may still create such files in their own terminal.
  - **Ledger:** only dependency-updater may replace `dependency-ledger/versions.properties`, and only with a full-file Write whose content passes the shared validator (section 5). Edit, MultiEdit, NotebookEdit, Bash and directory operations are denied to every session.
  - **Tree/import spans:** a tree or import operation on the root (or any ancestor of it), `modules`, `modules/<module>` or `dependency-ledger` is fenced, and so is an import landing anywhere under `modules/`.
  - **Default-deny tools:** tar, gtar, bsdtar, unzip, 7z/7za/7zr/7zz, cpio, pax, jar, zip, gzip/gunzip, bzip2/bunzip2, xz/unxz, lzma/unlzma, zstd/unzstd, lz4/unlz4, lzip, brotli, compress/uncompress, pigz/unpigz, pbzip2, lzop, **rsync**, wget, split and csplit are blocked.
    - Matching is by basename at any path (case-insensitive, `.exe` stripped), and through the recognised wrappers sudo, doas, env, command, builtin, nohup, exec, time, nice, stdbuf, ionice, setsid, chronic, unbuffer, timeout, xargs and busybox, and through `sh -c`, `eval` and `find -exec`.
    - The only exception is the revision-6 form `/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 /ABSOLUTE/LITERAL/ARCHIVE` (section 8). `command -v|-V NAME...` stays a lookup.
    - A human may run these tools in their own terminal. Commands run internally by approved scripts or opaque build tools are not inspected.
  - **Mutating git:** blocked are switch, checkout with any argument, restore (except `--staged` alone), merge, pull, cherry-pick, revert, stash (except list/show/create/store/drop/clear), am, apply (except `--check`/`--stat`/`--numstat`/`--summary`), reset `--keep`/`--merge`, read-tree, checkout-index, bisect, merge-file, sparse-checkout changes, submodule (except status/summary), lfs pull/checkout, dynamic subcommands and `-c alias.*`. Non-dry-run `patch` is blocked too. Read-only git and `git apply --check` stay allowed.
- **Revision 7 fences (PROPOSED - PENDING human ratification; NARROWING; not in force).** Every Claude session (main, missing/null `agent_type`, every subagent):
  - **Fence modes:** `--check-fenced plain|shallow|tree|import`.
    - `shallow` = the path plus the revision-5 spans. It is used where only the named path is affected: non-recursive `rm`, `rmdir`, moving a regular file, index-only git, and an existing directory used as a destination.
    - `tree` and `import` additionally fence **every path beneath `modules/`**. A recursive or tree operation there could span human-created nested `*.sbt` or `modules/<module>/project/**` content.
    - Affected: recursive `rm`, `mv` of a directory, `cp -r` into it, `find -delete` / `find -exec WRITECMD`, `git rm -r`, `chmod -R`, `git init`/`clone` destinations, inline tree APIs. This includes `rm -rf modules/<module>/target` (human ruling 2026-11-03: accepted, no exception).
    - Build-output cleanup by an approved opaque build task (for example `sbt clean`) is not analysed (opaque-program residual limit, section 8).
    - `--check-owner-shallow` is the matching ownership decision.
  - **Substitutions (finding 1):**
    - `$(...)` and backticks, including inside double quotes and unquoted here-documents, are analysed as commands. So are `<(...)` and `>(...)`. Each is analysed in the context of the segment that contains it.
    - Unbalanced forms are blocked.
    - A command name produced at run time is blocked: a substitution, or a variable that cannot be resolved.
    - Shells (sh, bash, dash, zsh, ksh, mksh, ash, yash, posh, rbash, fish, csh, tcsh, also via `busybox sh`/`sudo`) and interpreters are blocked when they read their program from a pipe. With a here-string, the string is analysed. A process substitution used as the script, `source <(...)`, inline code containing a substitution, and xargs feeding a shell, eval or interpreter are blocked.
  - **Wrappers (finding 2):**
    - env, sudo, doas, exec, command, nohup, time, nice, stdbuf, ionice, setsid, chronic, unbuffer, timeout and xargs are parsed GNU-style: clustered/joined short options, `--long=V` and `--long V`, unambiguous abbreviations.
    - Unknown options are blocked.
    - `env -S`/`--split-string` is split and re-analysed. Escapes or `$` inside it are blocked.
    - `env -C`/`--chdir` and `sudo -D` change the cwd. `time -o FILE` is a write target.
    - `sudo -e`, `sudo -R` and `busybox --install` are blocked.
  - **Control flow (finding 3):**
    - Subshell `(...)` state is discarded.
    - Assignments and `cd` are uncertain in these positions: after `&&`/`||`, inside if/while/until/for/case/select bodies, in a pipeline or background element, and as prefix assignments. Uncertain assignments merge old and new values; an uncertain `cd` makes the cwd unknown.
    - `pushd`/`popd`/`cd -` are tracked. The directory stack is unknown when empty or rotated.
    - `read`/`mapfile`/`unset`/`printf -v`/`getopts` make variables unknown. `source`/`.` make every variable and the cwd unknown.
    - `eval` runs in the current context.
    - Function definitions are blocked for subagents, and for the main session when the command names a protected path, fence, denied tool, git or patch.
    - **CDPATH:** a relative `cd`/`pushd` target that does not start with `./` or `../` leaves the cwd ambiguous, unless `CDPATH` is cleared in the same command (`unset CDPATH` or `CDPATH= cd ...`). Later relative write targets are then unresolvable (fail-closed). Use `cd ./dir`.
      - Accepted by human ruling (2026-11-03).
      - Impact: the inherited fixture domain-engineer `cd modules/core && touch src/main/scala/Y.scala` changed from ALLOW to BLOCK.
      - Supported explicit forms: `cd ./modules/core`, `CDPATH= cd modules/core` and `unset CDPATH; cd modules/core`. They are tested with an unset and a nonempty hook-process CDPATH. A nonempty `CDPATH=...` prefix stays ambiguous.
    - **Execution-point state and program text (revision 7b, after external review 2):**
      - Substitutions nested in `$(( ... ))` keep their placeholders and are analysed in the segment where they run.
      - The substitutions of `NAME=VALUE` words run in assignment order.
      - A substitution that cannot be attributed to its execution point is blocked; it is never analysed in the final context.
      - Variable values are kept as text and resolved at use time: relative values against the cwd where they are used, and unquoted values word-split.
      - Program text handed to `sh -c`/`bash -c`, here-strings and unquoted here-documents of shells, `eval`, and interpreter code options, stdin here-strings and here-documents is expanded exactly where the outer shell expands it. Single-quoted and `\$` dollars stay literal.
      - Program text is blocked for every session when it contains the output of a command or process substitution, or a variable whose value is unknown, or an expansion form that is not modelled (`${X:-...}`, arithmetic, arrays).
      - A command name built from a variable is expanded as text and word-split; shell source is never treated as a pathname.
    - **Environment defaults from the applicable context (revision 7g, after external review 7):**
      - HOME, TMPDIR, CLAUDE_PROJECT_DIR, PWD and OLDPWD come from the context of the shell doing the expansion: the parent for outer expansion, the child context for child code.
        - An assignment there wins: `env NAME=...`, prefix, `export`, a plain assignment, or one inside the child code.
        - A removal makes the value unknown (fail-closed): `env -u`, `env -i`, `unset`, `sudo`/`doas` resets, `sudo -H/--set-home/-i`.
        - Only otherwise is the guard's own value used.
      - Tilde: `~` and `~/` use HOME. `~+`, `~-`, `~user` and unknown values fail closed. `~+`/`~-` were literal names before revision 7g; resolving them precisely would turn some earlier blocks into allows, which needs a separate ruling.
      - `X=~/a` expands the tilde (the literal is kept as a candidate too), and `:~` in an assignment fails closed.
      - A variable whose value is unknown (`read`, `mapfile`, `getopts`, `printf -v`, `source`, merged candidates) is never treated as empty: `"$X/..."` could be inside the repository. Only `unset`/`env -u`/`env -i` leave a variable genuinely empty.
      - After `cd`/`pushd`/`popd`, an explicitly assigned PWD/OLDPWD becomes unknown.
      - A CDPATH handed to a child can only make its relative `cd` ambiguous, never clear it.
      - Bare `cd` (HOME) and `cd -` (OLDPWD) are resolved the same way. Relative values resolve against the cwd at the point of use.
      - A child shell starts with an unknown OLDPWD and an empty directory stack.
      - mktemp's default directory (TMPDIR) and cp/mv/ln/install's SIMPLE_BACKUP_SUFFIX are taken from the command's environment. The `~/.claude` human-only rule still protects the real home directory.
    - **Predicted substitution output never replaces analysis (revision 7h, after external review 8):**
      - A bare `$(mktemp ...)` (options `-d`, `-q`, `-u` only) still yields a predicted name in TMPDIR, but the substitution is registered and analysed at its execution point like every other substitution, so the file or directory it creates is checked. This applies in words, assignments, arithmetic, here-documents, nested substitutions and program text.
      - Every substitution inside `$((...))` keeps its placeholder; none is dropped.
      - mktemp paths are checked under the revision-7g reading and, in addition, under a GNU getopt reading:
        - option clusters and attached values (`-dpDIR`), unambiguous long-option abbreviations (`--tmp=DIR`, `--suf=X`), options after the template, and `--`;
        - `-t` prefers TMPDIR over `-p`; an empty `-p`/`--tmpdir=` DIR, or a DIR word that may expand to empty, means TMPDIR;
        - unknown or ambiguous options fail closed.
      - The X-run of a template is replaced by random letters and digits. Every fenced or exact-owned name it could produce (`project`, a `.sbt` ending, `versions.properties`, the exact-file owner names) is decided as well.
      - Command text containing the analyser's reserved placeholders (`__R7SUB`, `R7PROC`, `__mktempN`, `__HEREDOC_`) or a 0x01 control character is blocked for every session. Such text could otherwise make a substitution be analysed at the wrong point.
    - **A cd that may fail (revision 7j; confirmed defect found in the revision-7i audit, BLOCKING per human ruling):**
      - Any `cd`, `pushd` or `popd` may fail (missing directory, permissions, races, symlinks, CDPATH), leaving the directory, OLDPWD and directory stack unchanged. A filesystem existence check is never used to rule failure out.
      - The success outcome is analysed exactly as before. In addition, the rest of the command is analysed from the state before the cd (the failure outcome), and a block in either outcome blocks.
      - `&&` and `||` lists are followed with the known exit status. After `cd X && cmd`, cmd is analysed only in the success outcome. After `cd X || cmd`, it runs in the failure outcome. A skipped command keeps the status, and the failure outcome resumes after the list. Only simple commands are skipped; a group or compound command is analysed (conservative).
      - A failure outcome inside `( ... )` ends at the closing `)` and never leaks out. A cd in `eval` text continues in the outer command.
      - Substitutions after the cd are analysed again in the failure outcome. More than 64 outcomes fail closed.
    - **Shell start-up initialisation (revision 7i, after external review 9):**
      - A starting shell keeps an inherited PWD only when it names its real working directory; otherwise it resets PWD to that directory.
      - For a child shell, the child's real cwd is therefore always a PWD candidate, in addition to any inherited or supplied value. The real cwd is the parent's cwd at that point, or the `env -C`/`sudo -D` directory. PWD becomes unknown when that cwd is unknown or CDPATH-ambiguous. This covers `env PWD=`, `export PWD=`, prefix `PWD=`, `env -u PWD`, `env -i`, `env -C` and nested shells.
      - PWD assigned inside an already-running shell (the same shell, or the child's own code after start-up) is used as assigned. Outer `"$PWD"` is expanded by the parent before the child starts.
      - In any shell, PWD is never taken from the tracked cwd while that cwd is CDPATH-ambiguous.
      - Audit of other start-up values:
        - An inherited OLDPWD that does not name a directory is unset, so the empty value is a candidate.
        - An unset HOME is re-initialised from the password database, so its value is unknown.
        - An unknown value (for example `env HOME=`) never falls back to the guard's own HOME/TMPDIR/CLAUDE_PROJECT_DIR.
    - **Child environments (revision 7f, after external review 6):**
      - A child shell (`sh`/`bash -c`, a shell here-string or here-document) is analysed in its own child context. Nothing it does leaks back into the parent.
      - Its text is expanded by the PARENT (outer expansion, parent values). The child then runs it with CHILD values.
      - Child values come from the parent, changed by, in order:
        - `NAME=VALUE` prefix assignments;
        - `env NAME=VALUE`, `env -u/--unset NAME` (joined and separate forms), `env -i/--ignore-environment` and bare `env -`, and assignments introduced by `env -S`;
        - `sudo` (environment reset unless `-E`/`--preserve-env`; `sudo NAME=VALUE`, which earlier revisions mistook for the command name);
        - `doas` (environment reset).
      - A parent value is never kept after env replaces or removes it.
      - Because the guard does not track which parent variables are exported, every parent value also has the candidate "unset" (empty) in the child.
      - Environment defaults (HOME, TMPDIR, CLAUDE_PROJECT_DIR) removed by `-i`, `-u` or `sudo` become unknown.
    - **No silent loss of possible states (revision 7c, after external review 3):**
      - Every set of possible states has one resource limit, 64. This covers command-name candidates, program-text candidates, path candidates, merged variable values and eval variants.
      - Exceeding the limit is blocked for every session before any candidate is discarded. There is no truncation anywhere.
      - Expansion passes also fail closed on exhaustion, and substituted values are never re-expanded.
      - The nesting-depth limit fails closed for every session.
      - When several command-name candidates are dispatched, a `cd` or assignment made by any of them is merged into the following state, never dropped.
      - A `for` variable takes each word's text value (pathnames only for globs).
    - **Compound pipeline elements:** a `{ ...; }`, if, loop or case group that is a pipeline or background element makes every segment inside it uncertain. Assignments and `cd` there merge with the following state instead of replacing it. A `for` header with an empty list leaves the variable unchanged.
  - **cp/mv/ln/install (finding 4):**
    - Parsed GNU-style (`-rt DIR`, `-tDIR`, `--target=DIR`, `-S.sbt`, `--suf=`). `-S`/`--suffix` is treated as implying a backup.
    - `install --strip-program` and unknown options are blocked.
  - **Inline tree APIs (finding 5):**
    - Covered calls: copytree, copy_tree, shutil.move, os.rename/replace/renames/symlink/link, rmtree, unpack_archive, extractall/extract, Node cpSync/fs.cp/renameSync/rmSync/symlinkSync, Ruby FileUtils.cp_r/mv/rm_r/..., Perl dircopy/dirmove/Archive::.
    - Each makes every path-like literal an uninspected tree import landing. Extraction APIs also land at the cwd.
  - **git (finding 6):**
    - `git config --file|-f PATH` and `git bundle create PATH` are write targets.
    - `git init [DIR]` (also `--template`, `--separate-git-dir`) is a tree import at DIR, so `git init` in the repository is blocked.
    - Blocked: command-executing configuration keys in `-c`, `--config-env=` / `--config-env KEY=ENV` and non-read `git config`. This covers alias, include, pager, filter, hook, credential, core.fsmonitor/hooksPath/pager/editor/sshCommand/worktree, diff.external and keys ending in command/program/helper/driver/path and similar.
    - Also blocked: `git config --edit` and `--rename-section`, `--exec-path=DIR`, unknown global options, difftool/mergetool/send-email/instaweb, and `grep -O`.
    - Assigning `GIT_CONFIG*`, `GIT_DIR`, `GIT_WORK_TREE`, `GIT_EXEC_PATH`, `GIT_PAGER`, `GIT_EDITOR`, `GIT_SSH*`, `GIT_TRACE*` and similar is blocked in every form (prefix, export, env). So is assigning HOME, XDG_CONFIG_HOME, PAGER, EDITOR, VISUAL, LESSOPEN, LESSCLOSE, SSH_ASKPASS or BROWSER in a command that runs git.
- The global guards of section 8 apply to every session and subagent:
  - settings deny rules
  - terraform/tofu apply and destroy
  - force push and history rewrite
  - secrets
  - destructive AWS commands
  - recursive deletes
  - aws-api and github MCP read-only fences
  - Bash writes to controlled or human-only paths
- Write/Edit on controlled files requires `agent_type == factory-engineer`. This fails closed: if the field is missing, even factory-engineer is blocked.
- `.claude/settings.local.json`, other `.claude/**` paths outside the controlled set, and `~/.claude/**` are human-only.
- `.claude/.last-test-run` is a generated runtime/test marker, not a constitutional file (PENDING ratification):
  - No session or agent may Write/Edit it directly (`enforce-write-scope.sh`), and a direct Bash write to it is blocked for everyone (`guard-dangerous.sh` layer B).
  - It may be generated or updated only by the ratified sbt `markTestRun`/`check` task after successful tests. No such task exists yet; it would be a build-engineer `build.sbt` change requiring code-reviewer review and human ratification. The sbt task is an opaque program the guard does not analyse; that is the intended generation path.
  - The carve-out grants no broader `.claude/**` authority. The marker is not created by this repair.
  - It is the ONLY authoritative test evidence for the Stop/SubagentStop gate (`verify-tests-ran.sh`, section 8). sbt output under `target/test-reports` or `target/streams` proves only that tests ran, not that they passed, and is never accepted. The Phase 2 `markTestRun` contract (touch the marker only at the successful end of `sbt check`, never on failure, and add the marker to `.gitignore` in the same change) is stated in `build-engineer.md` (PROPOSED - PENDING human ratification).

**Rules that depend on agent_type / agent_id (UNVERIFIED):**
- Per-agent write globs, the deploy-engineer create-only rule, and the per-agent Bash fences.
- **Subagent Bash one-writer rule:** for every subagent (agent_type and/or agent_id present), every Bash write whose target resolves inside the repository must obey the same ownership map as Write/Edit.
  - `guard-dangerous.sh` layer B asks `enforce-write-scope.sh --check-owner` (or `--check-owner-tree` for directories, recursive deletes, moves, extraction roots and git pathspecs) for every resolved target. There is no second matrix.
  - Paths outside the repository (`/tmp`, the scratchpad) are unaffected.
  - Unresolvable targets from a subagent block when they could be in the repository (literal prefix not provably outside it).
  - Tree-wide git working-tree operations, `git apply`/`am`, `patch`, archive tools and rsync are blocked for every session since revision 5 (above).
  - Otherwise the main session keeps its previous behaviour (no ownership map).
- **Script execution authority** (section 5, O4) for the ten constitutional scripts, including the incident-responder rollback fence.
- The `docs/agent-runs/**` block applies to every subagent (agent_type or agent_id present).
- Unknown subagent types, including built-ins such as `general-purpose`, and subagents with `agent_id` but no `agent_type`, are denied all writes, by Write/Edit and by Bash.

**What an absent agent_type means (decision, PENDING ratification):**
- **Evidence:** the installed Claude Code 2.1.311 binary contains the hook-input schema descriptions:
  - `agent_id`: "present only when the hook fires from within a subagent ... Absent for the main thread".
  - `agent_type`: present within a subagent alongside agent_id, or on the main thread of a session started with `--agent`.

  This is documentation read from the binary, not an observed stdin capture. In this repair session, the write-scope hook was confirmed live for factory-engineer's own tool calls (its secret-path fence fired), and factory-engineer's Write/Edit of controlled files succeeded, which that hook allows only when `agent_type == factory-engineer`. That is behavioural evidence for one subagent in one session only. It is not proof for other agents, and it remains UNVERIFIED until the post-ratification probe (section 13).
- **Interpretation:** neither field present means the main (orchestrator) session. The main session keeps read-only validation and is not path-fenced, except for controlled, human-only and secret paths. `agent_type` without `agent_id` means a `claude --agent <name>` main thread, which is fenced as `<name>`.
- **Consequence if the fields were missing for subagents:** subagents would look like the main session. The agent-independent rules above still hold. Per-agent globs, Bash fences and the docs/agent-runs subagent block would silently not apply. Every agent definition therefore restates its own path, tool and Bash restrictions, so the instruction layer and the `tools` lists remain.

**Bash justification:**
- Author agents need `sbt` (definition of done).
- infra-engineer needs `terraform fmt/validate/plan`, `bash -n`, and scanners.
- deploy-engineer needs to execute approved scripts.
- incident-responder needs read-only diagnosis and approved rollback scripts.
- documentation-engineer needs link checks and command replay.
- dependency-updater needs `sbt check`.
- code-reviewer has no justification, so it has no Bash.

---

## 4. Proposed Phase 1 constitutional ownership (HUMAN-SPECIFIED 2026-10-27, PENDING human ratification)

These refinements were specified by the human architect on 2026-10-27 to resolve the one-writer audit. They are implemented in `enforce-write-scope.sh` and the agent definitions, and are NOT ratified.

| # | Agent | Enforced paths | Notes |
|---|---|---|---|
| H1 | deploy-engineer | `reports/deployments/**`, `reports/releases/**` | **WIDENING:** grants the `Write` tool (not Edit). Create-only (append-only records). deploy-engineer still cannot write Terraform, `scripts/**`, `infra/**`, `.github/**`. |
| H2 | infra-engineer | `infra/terraform/**`; exactly `scripts/check.sh`, `scripts/package.sh`, `scripts/plan.sh`, `scripts/deploy.sh`, `scripts/smoke-test.sh`, `scripts/run-bounded-pipeline.sh`, `scripts/run-experiment.sh`, `scripts/archive-evidence.sh`, `scripts/cleanup.sh`, `scripts/rollback.sh`; `.github/workflows/**` | **WIDENING** of enforced paths (scripts and workflows were previously unenforced). The 2026-10-27 final repair added `check.sh`, `package.sh`, `run-experiment.sh` and `archive-evidence.sh` (human-requested **WIDENING**). Exact paths, never `scripts/**`. AUTHORING ownership only, with no execution authority (H11). Workflows only "when infrastructure/deployment related". A path hook cannot enforce that qualifier, so it is a human-review condition: code-reviewer and human approval before merge. |
| H3 | build-engineer | `build.sbt`, `project/**`, `.scalafmt.conf`, `.gitignore`, `compose*.yml`, `compose*.yaml`, `docker-compose*.yml`, `docker-compose*.yaml` | **WIDENING:** `project/*` became `project/**`, and compose files were added. Compose globs are repository-root only. Packaging (O1, RESOLVED BY HUMAN RULING): packaging/assembly configuration inside `build.sbt` and `project/**` only. No `packaging/**` artifact class exists. A future `scripts/package.sh` is infra-engineer's (H2). |
| H4 | dependency-updater | exactly `dependency-ledger/versions.properties`; `reports/dependency-updates/**` | **WIDENING:** grants `Write` and `Edit`. **NARROWING (2026-10-27 final repair):** `dependency-ledger/**` became the exact ledger file. **WIDENING (2026-10-27 final repair, human-requested):** dependency-updater may create exactly the initial key/value entries build-engineer requests (H10). Otherwise approved version values only. Must not edit `build.sbt` or `project/**`; reports the requested change with `ROUTE-TO: build-engineer`. |
| H5 | test-engineer | `tests/**` only | Unchanged. No module-local `src/test/**` without a future human-ratified designation. Module owners keep their own test trees. |
| H6 | documentation-engineer | `README.md`, `docs/**` minus `docs/agents.md`, `docs/agent-runs/**`, `docs/incidents/**` | **NARROWING:** removed `docs/agent-runs/**` and `docs/incidents/**`. |
| H7 | (none - human) | `docs/agent-runs/**` | Human-owned evidence. Blocked for every subagent (Write tools and Bash). The main session (orchestrator) may assemble reports there. |
| H8 | deploy-engineer and incident-responder (execution) | deploy-engineer: `scripts/deploy.sh`, `scripts/smoke-test.sh`, `scripts/rollback.sh`; incident-responder: `scripts/rollback.sh`, `scripts/smoke-test.sh`; each called as `<script> <environment>`, single and unchained | PENDING approved-script list. Approved environments: NONE specified (open item O2), so execution stays blocked for both. The incident-responder fence is a **NARROWING** (2026-10-27 final repair). |
| H9 | documentation-engineer | exactly `reports/final-report.md` (in addition to H6) | **WIDENING** (2026-10-27 final repair, human-requested). Not `reports/**` in general. |
| H10 | dependency ledger | `dependency-ledger/versions.properties` | Format and workflow fixed in section 5 ("Dependency ledger"). Sole writer: dependency-updater. build-engineer reads it and owns the wiring. |
| H11 | script execution authority | the ten H2 scripts | Human ruling O4 (section 5). Enforced by `guard-dangerous.sh` layer C for subagents. **NARROWING** for every agent the ruling does not name (for example, infra-engineer can no longer execute `smoke-test.sh`, and no subagent can execute `cleanup.sh`). |
| H12 | every subagent (Bash) | the same globs as Write/Edit | Subagent Bash writes inside the repository obey the one-writer map (section 3). **NARROWING** (closes a bypass). |
| H13 | (none - generated) | `.claude/.last-test-run` | Generated test marker; no direct Write/Edit/Bash writer. Only the ratified sbt `markTestRun`/`check` task may produce it (section 3). **NEUTRAL** (it was already blocked as non-controlled `.claude/**`); the classification is new. |
| H14 | (none) | `modules/**/*.sbt`, `modules/<module>/project/**` | Revision 5. No owner; denied to every Claude session through every recognised channel. **NARROWING** of module owners and the main session. |
| H15 | dependency-updater | `dependency-ledger/versions.properties` | Revision 5. Full-file Write of validated content only; no Edit, MultiEdit, NotebookEdit, Bash or directory operation for anyone; main session and missing/null agent_type denied. **NARROWING**. |
| H16 | (every session) | archive/compression tools, rsync, bulk imports | Revision 5. Default-deny with one exception. Tree imports by cp/mv/ln landing at the root, an ancestor of it, `modules`, under `modules/` or at `dependency-ledger` are blocked. **NARROWING**: no Claude session can extract, compress or rsync; a human does it in their own terminal. |
| H17 | (every session) | mutating git, `patch` | Revision 5. **NARROWING** (the main session was previously unanalysed). |
| H18 | (every session) | every path beneath `modules/` for recursive / tree operations | Revision 7 (PROPOSED - PENDING). **NARROWING** of module owners and the main session, accepted by human ruling 2026-11-03 including `modules/<module>/target`; no direct-command exception. Individual-file writes, deletes and moves are unchanged. |
| H19 | (every session) | command/process substitutions, shell and interpreter stdin, here-strings | Revision 7 (PROPOSED - PENDING). **NARROWING**. |
| H20 | (every session) | wrapper options | Revision 7 (PROPOSED - PENDING). **NARROWING** (unknown options fail closed). |
| H21 | (every session) | cwd and variable state across subshells, control flow, pipelines, pushd/popd, `cd -`, CDPATH | Revision 7 (PROPOSED - PENDING). **NARROWING** (`cd modules/x && ...relative write` now needs `cd ./modules/x` or a cleared CDPATH). |
| H22 | (every session) | cp/mv/ln/install option forms; inline tree APIs | Revision 7 (PROPOSED - PENDING). **NARROWING**. |
| H23 | (every session) | git config files, init, bundle, config keys and environment | Revision 7 (PROPOSED - PENDING). **NARROWING**. |
| H24 | dependency-updater | instruction text only | Revision 7 (PROPOSED - PENDING). **NEUTRAL**: the instruction to run the forbidden `--check-ledger` Bash command is removed; the PreToolUse hook validates every proposed full-file Write. No Bash command is granted. |

---

## 5. One-writer audit, resolved findings, open items

**Audit result (enforced globs):** PASS. Every witness and boundary path has at most one owner. This is computed by `.claude/hooks/validate-agent-files.sh` (standalone or `--audit`) from `enforce-write-scope.sh --list-globs` / `--owners`. The same run checks that `enforce-write-scope.sh --check-owner`, the decision the guard uses for subagent Bash writes, accepts exactly the expected owner for every boundary path (`BASH-OWNER` lines in `--audit`).

Writable-path union (enforced):
- **Controlled files** (factory-engineer).
- **build-engineer:** build.sbt, project/\*\*, .scalafmt.conf, .gitignore, compose\*.yml/yaml, docker-compose\*.yml/yaml.
- **Module owners:** modules/{core,hadoop,entity-resolution,spark,storage,rag,services}/\*\*.
- **dataset-engineer:** datasets/\*\*.
- **test-engineer:** tests/\*\*.
- **infra-engineer:** infra/terraform/\*\*, scripts/{check,package,plan,deploy,smoke-test,run-bounded-pipeline,run-experiment,archive-evidence,cleanup,rollback}.sh (ten exact files), .github/workflows/\*\*.
- **deploy-engineer:** reports/deployments/\*\*, reports/releases/\*\*.
- **dependency-updater:** dependency-ledger/versions.properties (exact file), reports/dependency-updates/\*\*.
- **experiment-engineer:** experiments/\*\*, load-tests/\*\*.
- **documentation-engineer:** README.md, docs/\*\* minus {docs/agents.md, docs/agent-runs/\*\*, docs/incidents/\*\*}, reports/final-report.md (exact file).
- **incident-responder:** docs/incidents/\*\*.

`reports/` witnesses (no collision): `reports/final-report.md` -> documentation-engineer; `reports/deployments/x` and `reports/releases/x` -> deploy-engineer; `reports/dependency-updates/x` -> dependency-updater; `reports/other.md` -> none.

Overlaps: none. Unowned by design:
- `docs/agent-runs/**` (human).
- `.claude/settings.local.json` and other non-controlled `.claude/**` (human).
- `.claude/.last-test-run` (generated marker; no direct writer, section 3).
- module-local build code `modules/**/*.sbt`, `modules/<module>/project/**` (H14).
- `packaging/**` (no such artifact class, O1 ruling).
- other `scripts/*` and `dependency-ledger/*` files, other `reports/*` paths, and any other path not listed.

**Dependency ledger (H10; human-requested 2026-10-27, PENDING ratification):**
- **File:** exactly `dependency-ledger/versions.properties`. Sole writer: dependency-updater. Reader and sole owner of the `build.sbt` / `project/**` wiring: build-engineer. dependency-updater was **narrowed** from `dependency-ledger/**` to this file, which keeps one-writer clean (no other ledger path is writable).
- **Why Java properties:** the sbt build is Scala on the JVM, so `java.util.Properties` (or `sbt.IO.load`) reads the file in `build.sbt` and `project/*.sbt` with no extra plugin. A flat `key=value` file diffs one value per line, which keeps review of value-only changes simple. Because `:` is a key/value separator in Properties syntax, `group:artifact` keys are not used; `/` separates group and artifact instead.
- **Schema (exact):**
  - Java Properties subset, ASCII only. One `key=value` per line, no spaces around `=`, no line continuations, no escapes. Lines starting with `#` are comments; blank lines are allowed. Each key appears at most once.
  - Key: `<kind>.<groupId>/<artifactId>`, where `kind` is `lib` (library dependency) or `plugin` (sbt plugin). Regex: `^(lib|plugin)\.[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$`. The artifactId is written as in the build; for `%%` cross-built artifacts it omits the `_2.13` / `_3` suffix.
  - Value (revision 5, ratified in commit `2f96d49`): one literal pinned version. Regex: `^[0-9]+(\.[0-9]+)*(-[0-9A-Za-z]+([.-][0-9A-Za-z]+)*)?$`, plus no `SNAPSHOT` (any case) and no `+`.
    - This rejects `latest`, `latest.*`, `1.3.+`, `1.+`, `1.x`, `1.*`, `(,1.0]`, empty or padded values, CR, non-ASCII and malformed dotted versions.
    - Duplicate keys (case-insensitive), `!` comments and a file with zero entries (blank or comment-only) are rejected as well.
  - **Validator:** one parser, `LEDGER_PY` in `enforce-write-scope.sh`. It serves the dependency-updater Write decision (every proposed full-file Write is validated before it can occur) and the read-only `--check-ledger FILE|-`, which the orchestrator or a human may run; dependency-updater does not run it (its Bash fence allows only sbt and read-only git; revision 7, H24); `--ledger-grammar` prints the regexes, which `validate-agent-files.sh` requires this file, `dependency-updater.md` and `build-engineer.md` to quote verbatim.
  - **Division of checks:** the hook validates syntax, key shape, duplicates and literal versions. The build validates the exact required key set (missing or extra dependencies).
  - Format illustration only (not entries): `lib.<groupId>/<artifactId>=<version>`, `plugin.<groupId>/<artifactId>=<version>`.
  - `sbt.version` is not in the ledger. It stays in `project/build.properties` (build-engineer), because the sbt launcher reads it before any build code runs.
- **Workflow:**
  1. build-engineer identifies the dependency and plugin identifiers the build needs and routes the exact requested entries to dependency-updater via the orchestrator (`ROUTE-TO: dependency-updater`).
  2. dependency-updater may CREATE exactly those explicitly requested initial key/value entries (creating the file if absent), and later update approved version values.
  3. dependency-updater may not independently add or remove dependencies (keys) or alter the format.
  4. build-engineer reads the ledger and solely owns the `build.sbt` / `project/**` wiring.
- The file does not exist yet. It is created only through this workflow, not by this repair.

| # | Finding (former id) | Resolved state |
|---|---|---|
| R1 (F1) | `docs/incidents/**` claimed by documentation-engineer and incident-responder | RESOLVED by human correction: incident-responder is the sole writer, and documentation-engineer excludes it. PENDING ratification. |
| R2 (F2) | Dependency ledger had no path and overlapped build-engineer | RESOLVED by human specification: the exact file `dependency-ledger/versions.properties` (2026-10-27 final repair; was `dependency-ledger/**`), schema and workflow above. `build.sbt` / `project/**` changes are routed to build-engineer. PENDING ratification. |
| R3 (F3) | test-engineer "designated test source trees" vs module test trees | RESOLVED by human specification: `tests/**` only. Module owners keep `modules/<m>/src/test/**`. PENDING ratification. |
| R4 (F4) | deploy reports, release records, infra scripts, workflows, compose files had no paths | RESOLVED by human specification (section 4, H1-H3). Packaging resolved by human ruling (O1 below). PENDING ratification. |
| R5 (F5) | factory-engineer MATRIX `.claude/**` vs narrower ratified definition | RESOLVED toward the narrower ratified definition (implemented). Other `.claude/**` paths are human-only. Confirm at ratification. |
| R6 (F6) | The course's post-ratification probe references a `feature-implementer` agent. No such agent exists in ScholarChain's required authority matrix, and none was created. Feature work is routed to the module owner (section 6). | RESOLVED BY HUMAN RULING (accepted equivalent probe), 2026-10-27: the human accepts the equivalent wrong-owner probe "Ask domain-engineer to edit build.sbt; it must refuse and route to build-engineer." (section 13, probe 3). No `feature-implementer` agent is created or added to the matrix. |
| R7 (F7) | `README.md` and `docs/**` vs factory-engineer `docs/agents.md` | RESOLVED by matrix exception |
| F8 | Field-level ownership is not path-enforceable: the dependency ledger key-versus-value distinction (dependency-updater may create only the keys build-engineer requested, and afterwards change only approved values), infra-engineer "workflows when infrastructure/deployment related", contracts inside `modules/core/**` | NOTE - enforced by review (code-reviewer, human), not by hooks |
| R10 (O1) | build-engineer "packaging" had no path; `packaging/**` had been PROPOSED | RESOLVED BY HUMAN RULING, 2026-10-27: packaging means packaging/assembly configuration inside `build.sbt` and `project/**` only. There is no `packaging/**` artifact class; the `packaging/**` proposal is withdrawn and nothing is granted. A future `scripts/package.sh` is an infra-engineer reproducibility script (H2). |
| R11 (O4) | Who may execute the constitutional scripts | RESOLVED BY HUMAN RULING, 2026-10-27: execution-authority table below. Enforced fail-closed by `guard-dangerous.sh` layer C for subagents. PENDING ratification. |
| R12 (O5) | Path for "approved local secret placeholders" (`CLAUDE.md` rule 5) | RESOLVED BY HUMAN RULING, 2026-10-27: there is no agent-writable local secret file path. Approved local secret placeholders are human-managed environment variables or non-secret placeholder values supplied outside version control. `.env*`, credentials, private keys and secret values stay unreadable by agents (settings deny, `enforce-write-scope.sh`, `guard-dangerous.sh` layer A4). |
| R13 | Bash write-scope bypass: subagents could write repo paths they do not own through Bash (redirects, `sed -i`, `cp`, `mv`, `tee`, `touch`, inline interpreter writes) | RESOLVED (human-requested, 2026-10-27): subagent Bash writes obey the one-writer map via `enforce-write-scope.sh --check-owner` (section 3). Residual limits are listed in section 8. PENDING ratification. |

**Script execution authority (human ruling O4, 2026-10-27; PENDING ratification).** Authoring of all ten scripts belongs to infra-engineer (H2). Execution:

| Script | May execute | Guard state now |
|---|---|---|
| `scripts/plan.sh`, `scripts/check.sh`, `scripts/package.sh` | infra-engineer (non-destructive), when their later gates permit | allowed for infra-engineer; settings `ask` confirmation; blocked for every other subagent |
| `scripts/smoke-test.sh` | deploy-engineer during an approved deployment; incident-responder during an approved rollback | BLOCKED (approved environment required; none, O2) |
| `scripts/deploy.sh` | deploy-engineer with an approved environment | BLOCKED (O2) |
| `scripts/rollback.sh` | incident-responder with an approved environment; deploy-engineer as its rollback gate (already documented in deploy-engineer.md and `/deploy`) | BLOCKED (O2) |
| `scripts/run-experiment.sh` | experiment-engineer, only under a later approved experiment work order and cost gates | BLOCKED: no gate mechanism exists yet |
| `scripts/cleanup.sh` | HUMAN-ONLY (destructive) | BLOCKED for every subagent |
| `scripts/run-bounded-pipeline.sh` | HUMAN-ONLY unless a later amendment assigns an owner | BLOCKED for every subagent |
| `scripts/archive-evidence.sh` | no agent; HUMAN-ONLY execution pending a later ruling | BLOCKED for every subagent |

- Matching is by script basename wherever the file lives. Execution with an environment must be a single unchained command.
- The main session keeps its previous behaviour: every one of the ten scripts is a settings `ask` (bare, `./` and `bash` forms), so the human confirms each run.
| R9 (O3) | The Phase 1 course requirement asks for `docs/agent-runs/README.md`, but `docs/agent-runs/**` is human-owned and no agent may write it. | RESOLVED by human action, 2026-10-27: the human architect authored `docs/agent-runs/README.md` directly. No agent created or edits it. The rule stands: no agent owns or writes `docs/agent-runs/**`. |

**Open items (BLOCKED-ON human specification):**

| # | Item | Effect until resolved |
|---|---|---|
| O2 | Approved deployment environments (names) for script execution by deploy-engineer and incident-responder. OPEN; no environment is approved. | Fail-closed. `guard-dangerous.sh` `APPROVED_ENVIRONMENTS` is empty, so: (a) deploy-engineer cannot execute `scripts/deploy.sh`, `scripts/smoke-test.sh` or `scripts/rollback.sh` (its Bash allowlist plus layer C); (b) incident-responder cannot execute `scripts/rollback.sh` or `scripts/smoke-test.sh` (layer C plus its Bash fence). `/deploy` and `/rollback` end BLOCKED. |
| O6 | Pin MCP image tags and package versions (currently unpinned `@latest`/default tags). OPEN. | PROPOSED - awaiting human ratification. Nothing pinned. |

O1, O4 and O5 are RESOLVED BY HUMAN RULING (R10, R11, R12 above). O3 is RESOLVED by human action (R9).

---

## 6. Lifecycle-to-agent routing (orchestrator table)

| Lifecycle stage / request | Route to | Then | Command |
|---|---|---|---|
| Change the agent system, hooks, settings, MCP, CLAUDE.md | factory-engineer | human ratification, fresh session | - |
| Human ratification records, phase evidence in `docs/agent-runs/**` | human (orchestrator may assemble agent reports there) | - | - |
| sbt build structure, `project/**`, module wiring, `check` alias, formatter config, compose files, .gitignore | build-engineer | code-reviewer | - |
| Domain records, identifiers, serialization/config contracts, ports | domain-engineer | code-reviewer | - |
| Acquire, sample, or license a dataset | dataset-engineer | manifest review | `/run-pipeline datasets` |
| Parse/normalize raw records (MapReduce) | hadoop-engineer | code-reviewer | `/run-pipeline hadoop` |
| Deduplicate/link authors, papers, venues | entity-resolution-engineer | match-policy review | `/run-pipeline entity-resolution` |
| Build graph, analytics, evidence paths | spark-engineer | code-reviewer | `/run-pipeline spark` |
| Load S3 / Neptune / DynamoDB / S3 Vectors / OpenSearch | storage-engineer | code-reviewer | `/run-pipeline storage` |
| Retrieval, fusion, prompts, claim verification | rag-engineer | code-reviewer | - |
| REST API, health checks, runtime wiring | service-engineer | code-reviewer | - |
| A "feature" request (no `feature-implementer` exists) | the module owner(s) of the affected paths, one at a time | test-engineer, code-reviewer | - |
| Adversarial / cross-module / end-to-end tests under `tests/**`; test runs | test-engineer | owners fix defects | - |
| Review any change | code-reviewer | author applies findings | - |
| Terraform authoring, plan, validation; authoring the ten `scripts/*.sh` files of H2; infra/deploy workflows | infra-engineer | human approves plan; human reviews workflows | - |
| Execute `scripts/cleanup.sh`, `scripts/run-bounded-pipeline.sh` or `scripts/archive-evidence.sh` | human only (section 5, script execution authority) | - | - |
| Deploy an approved release; deployment reports and release records | deploy-engineer | smoke + rollback gate | `/deploy` |
| Experiments, load tests | experiment-engineer | documentation-engineer reports | `/experiment` |
| README, docs (minus agents.md, agent-runs, incidents), final report (`reports/final-report.md`), diagrams, demo | documentation-engineer | evidence review | - |
| Something is broken in an environment; incident records | incident-responder | owners fix root cause | `/incident`, `/rollback` |
| Requested ledger entries and library version values in `dependency-ledger/versions.properties`; update reports | dependency-updater | build-engineer applies any `build.sbt`/`project/**` change; code-reviewer | - |
| Which dependencies the build needs (ledger keys) | build-engineer identifies them, then routes the exact entries to dependency-updater | dependency-updater creates them; build-engineer wires them | - |

**Rules:**
- The orchestrator routes each task to exactly one agent.
- A task spanning several owners is split, with one invocation per owner.
- A wrong-owner request (for example asking domain-engineer to edit `build.sbt`) must be refused by the agent with `ROUTE-TO: <owner>`.
- If no row matches, or two rows match, apply the "ambiguous ownership" escalation.

---

## 7. Escalation rules

| Trigger | Who decides | Mechanism | Agents' duty |
|---|---|---|---|
| Constitutional change (any controlled file, authority, tools, MCP, permissions) | Human architect | factory-engineer drafts and marks PROPOSED. The human ratifies, then restarts Claude in a fresh session. | Never self-ratify. Never edit controlled files (only factory-engineer). |
| Human evidence (`docs/agent-runs/**`) | Human | Human writes or approves records. The orchestrator may assemble reports. | Never write or rewrite human decisions. Return content in reports. |
| Data destruction (deleting/overwriting S3 objects, tables, graph data, raw results, datasets) | Human | Explicit approval in session. Destructive AWS commands are blocked for agents by settings and `guard-dangerous.sh`, so the human runs them. | Stop, describe exact scope and reversibility, route to orchestrator. |
| Security change (IAM, KMS, bucket policy, network exposure, secrets, auth) | Human (with code-reviewer review) | Terraform plan review. Secret values are never handled by agents. | Flag in report. Never read secrets. |
| `terraform apply` / destroy / import / state mutation | Human only | Human runs the approved plan outside agent tools. | infra-engineer stops at plan. |
| Deployment | Human approval, executed by deploy-engineer | `/deploy` with all gates. Approved scripts and approved environments only (O2). Settings `ask` confirmation. | deploy-engineer aborts on any failed gate. |
| Expensive scale change (EMR cluster size, Neptune class, OpenSearch, large load tests, full-dataset runs) | Human | Cost estimate in report, explicit approval. EMR/DynamoDB scale commands are blocked for agents. | Default to sample runs. |
| Ambiguous ownership (no owner, two owners, matrix conflict) | Human via orchestrator | factory-engineer drafts a PROPOSED matrix change. | Do not act on the ambiguous path. Report `BLOCKED-ON: ownership`. |
| Hook or permission block | Human via orchestrator | Review the block reason. | Never work around a hook. |

---

## 8. Hooks registry (`.claude/settings.json`)

| Event | Matcher | Script | Behaviour |
|---|---|---|---|
| PreToolUse | `Bash\|mcp__aws-api__.*\|mcp__github__.*` | `.claude/hooks/guard-dangerous.sh` | **Layer A (agent-independent regex rules):**<br>- terraform/tofu apply, destroy, import, state mutation, `plan -destroy`<br>- force push (`-f`, `--force`, `--force-with-lease`, `+ref`, `:ref`)<br>- `reset --hard`, filter-branch/filter-repo, rebase, `commit --amend`, `clean -f`<br>- secrets (.env\*, keys, credential stores, Secrets Manager values, env dumps)<br>- destructive S3, DynamoDB, Neptune, S3 Vectors, ECR, KMS, EMR, OpenSearch, CloudFormation<br>- recursive deletes outside `target/` or `/tmp`<br>- non-read GitHub MCP tools and non-read aws-api MCP calls<br>**Layer B (semantic protected-path write analysis, python3 shlex):** blocks Bash writes whose TARGET is a controlled path (everyone; factory-engineer may only chmod `.claude/hooks/*`), a human-only path (everyone), or `docs/agent-runs/**` (every subagent). A direct Bash write to `.claude/.last-test-run` is blocked for everyone. Plain reads and redirects to non-protected targets are allowed.<br>**Read-only inspection exception (guard revision 6, RATIFIED, commit `83acec5`, 2026-10-29; unchanged by revision 7):** exactly one simple command, `/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 /ABSOLUTE/LITERAL/ARCHIVE` (the four `-u NAME` pairs in any order, each name once), with no assignment, wrapper, heredoc, expansion, glob or extra word, and with `/usr/bin/env`, `/usr/bin/unzip` and every directory up to `/` root-owned and not group/world-writable at decision time, skips the unzip check. Output redirects are checked as before. Since revision 5 it is the only archive command allowed for any session (default-deny, section 3).<br>**`command` lookup correction (guard revision 6, RATIFIED, commit `83acec5`; unchanged by revision 7):** `command -v NAME...` and `command -V NAME...` (exactly one `-v`/`-V` option word, literal names) are lookups and are not analysed as a wrapper of NAME. Every other `command` form is a wrapper as before; redirects and `$(...)` segments are analysed as before.<br>**Layer B2 (subagent one-writer rule, agent_type/agent_id-dependent, UNVERIFIED):** every other in-repo write target of a subagent must pass `enforce-write-scope.sh --check-owner` / `--check-owner-tree` (the single ownership map). Unknown types and agent_id-only subagents get no repo writes. Unresolvable subagent targets block unless provably outside the repo.<br>**Layer C (script execution authority, subagents):** the O4 table of section 5; environment-taking scripts need an approved environment (none, O2).<br>**Per-agent fences** (agent_type-dependent, UNVERIFIED): see section 3, including the incident-responder fence.<br>`--self-test` runs 517 embedded fixtures. 357 are inherited; of those, 36 archive ALLOWs became BLOCK under revision 5 default-deny, and the `$RANDOM` fixture now uses `@S@`, a scratch directory neither inside nor an ancestor of the project. 160 are new for revision 5. Fixtures may set the hook-process environment with `EXPECT\|NAME=VALUE`; `NULL` denotes a null agent_type and `@L@` a symlink to `<project>/modules`. Fail-closed on bad input.<br>**Revision 7 (PROPOSED - PENDING human ratification):** `--self-test` runs 751 fixtures: the 517 above, two of them flipped ALLOW to BLOCK, plus 234 new. The flips are `rm -rf target/ modules/core/target` (finding-9 ruling) and domain-engineer `cd modules/core && touch src/...` (CDPATH ruling). The new fixtures are:
- the 40 reproduced review-claims pairs
- the finding 1-6 cases, including pipeline/background boundaries and CDPATH cases run with an unset and a nonempty hook-process `CDPATH` (`EXPECT\|CDPATH=...`)
- the finding-9 tree cases for the main session, NULL agent_type and module owners

Revision 7j (the cd-failure defect from the revision-7i audit) brings the total to 1252 fixtures. It adds 64 more (42 BLOCK, 22 ALLOW). Seven inherited domain-engineer ALLOW fixtures of the form `cd X; ...` become BLOCK, because the failed-cd outcome writes in the previous directory; their `&&` forms are added as ALLOW controls. The new fixtures cover:
- the reported command `cd modules/core; cd /nonexistent; touch build.sbt` for main and domain-engineer
- `;` and newline continuation
- relative, absolute, HOME-based (bare `cd`, `cd ~`, `cd "$HOME/..."`) and `cd -` destinations, plus `builtin cd` and `eval "cd ..."`
- a substitution and a redirect after the failed cd
- `&&` / `||` lists, `|| true`, `|| exit 1`, and `set -e` (assumed not to stop the shell)
- subshell isolation; pushd and popd failures
- harmless controls, including the `&&` forms of the 7 changed inherited controls

Revision 7i (external review 9) brings the total to 1188 fixtures. It adds 60 more (43 BLOCK, 17 ALLOW):
- the 2 reproduced PWD commands for main and domain-engineer
- start-up PWD forms: prefix and plain assignment, `env PWD=` with `sh`, `env -u PWD`, `env -i`, `env -C`/`--chdir`, a parent `cd`, nested shells (`bash -c` within `bash -c`, a here-document, a here-string), and `cd` inside the child
- PWD while the cwd is CDPATH-ambiguous
- the audit cases: an invalid inherited OLDPWD, `env HOME=`, `env -u HOME` (conservative)
- harmless controls: PWD naming the real cwd, scratch targets, parent expansion, PWD assigned after start-up

Revision 7h (external review 8) brings the total to 1128 fixtures. It adds 108 more (91 BLOCK, 17 ALLOW). The self-test harness gains `@SOH@` (a 0x01 character). The new fixtures are:
- the 2 reproduced commands (C1 substitution, C0 direct control) for main and domain-engineer
- substituted mktemp option forms and positions: words, assignments, arithmetic (also nested), here-documents, nested substitutions, backticks, process substitution, program text
- parent and child environments: assignment, prefix, `env`, `env -i`, `env -u` (conservative block: TMPDIR unknown), child `export`, parent `export`
- protected TMPDIR destinations: the ledger directory, a controlled path, another owner's path
- GNU option forms: `-pDIR`, `-dpDIR`, `--tmp=`, `--t=`, `-t` with `-p`, empty DIR, `--suf=`, `--suffix X`, options after the template, `--`, unknown options
- template X-runs that can produce `.sbt`, `project` or `versions.properties`
- forged reserved placeholders and the 0x01 marker
- harmless scratch and own-module controls

Revision 7g (external review 7) brings the total to 1020 fixtures. It adds 63 more:
- the 2 reproduced HOME commands
- HOME assignment / removal / reset / relative / tilde cases
- `~-`, OLDPWD, `cd -` in a child, CDPATH via env, mktemp TMPDIR, SIMPLE_BACKUP_SUFFIX
- the conservative `~+` / child `CDPATH=` / assigned-PWD-after-cd choices
- unknown-versus-empty values (domain-engineer)
- harmless scratch-HOME controls, including no leak to the parent

Revision 7f (external review 6) brings the total to 957 fixtures. It adds 58 more. 56 run for both main and domain-engineer; the other 2 are a child candidate-limit boundary pair:
- the reproduced `env X=... bash -c '...$X...'` command
- env assignment, `-i`, `--ignore-environment` and `-` forms; `-S` assignments; `sudo NAME=...`; `nohup`/`timeout` wrapped env; here-strings; prefix assignments; `export`; `declare -x`
- `-u`, `-uX`, `--unset=X` and `--unset X`, plus non-exported parent values
- child program-text values
- outer versus child expansion
- harmless controls

Revision 7e (external review 5) brings the total to 899 fixtures:
- 62 more, each for main and domain-engineer:
  - the reproduced `time -p case` command
  - prefixed case commands
  - `case` as an argument or as a quoted / escaped literal
  - backslash-newline continuations
  - every substitution form
  - ALLOW controls
- Three earlier ALLOW fixtures changed to BLOCK by the human ruling (`$(echo case in)` x2, `$(printf '%s' case)`).

Revision 7d (external review 4) brings the total to 837 fixtures. It adds 24 more:
- the reproduced `case x in(y)` command x {main, domain-engineer}
- 10 further case-in-substitution variants x 2 sessions: `in (`, tab, newline, mixed patterns, newline before case, after `;`, after `then`, `<(...)`, `>(...)`, backticks
- 2 ALLOW cases with `case` as an argument

Revision 7c (external review 3) brings the total to 813 fixtures. It adds 26 more:
- the 3 review-3 commands x {main, domain-engineer}
- 4 case-in-substitution cases
- 1 dispatched-candidate state-merge case
- 15 candidate-limit boundary cases (64 harmless candidates ALLOW; the protected candidate at position 64 BLOCK; 65 candidates BLOCK), for command names, program texts, path candidates, variable merges and eval variants

Revision 7b (external review 2) brings the total to 787 fixtures:
- 36 more: the 4 review-2 commands x {main, domain-engineer} and their execution-point / program-text regressions.
- One R7 fixture changed from ALLOW to BLOCK: `sh -c "echo $(date)"`, whose substitution output becomes program text. Its single-quoted form `sh -c 'echo "$(date)"'` is ALLOW. `@BSN@` denotes a literal backslash-n. Layer B2 also uses `--check-owner-shallow`. |
| PreToolUse | `Write\|Edit\|MultiEdit\|NotebookEdit\|Read\|Grep\|Glob` | `.claude/hooks/enforce-write-scope.sh` | - Secret-path deny for all tools.<br>- Controlled files: factory-engineer only.<br>- settings.local.json and ~/.claude: human-only.<br>- `docs/agent-runs/**`: no subagent.<br>- `.claude/.last-test-run`: no direct Write/Edit by anyone (generated marker).<br>- Per-agent write globs and exclusions; deploy-engineer create-only.<br>- Holds the single ownership map; `--check-owner` / `--check-owner-tree` expose its decision to the guard.<br>Fail-closed. Modes: `--list-globs`, `--owners`, `--check-owner`, `--check-owner-tree`, `--check-fenced plain\|tree\|import`, `--check-ledger FILE\|-`, `--ledger-grammar`, `--self-test` (164 fixtures: 103 inherited, 3 of them ALLOW to BLOCK; 61 new). Revision 5: module-local build code is denied to every Write tool of every session, and the ledger accepts only a dependency-updater full-file Write of validated content.<br>**Revision 7 (PROPOSED - PENDING human ratification):** adds `--check-fenced shallow` and `--check-owner-shallow`; `tree`/`import` fence every path beneath `modules/`. `--self-test` runs 188 fixtures: the 164 above, two flipped ALLOW to BLOCK (`OWNERTREE domain-engineer modules/core/src`, `FENCE:tree modules/core/src`; finding-9 ruling), plus 24 new. |
| PostToolUse | `Write\|Edit\|MultiEdit` | `.claude/hooks/format-scala.sh` | scalafmt on the written .scala/.sbt/.sc file if `.scalafmt.conf` and `scalafmt` exist. Otherwise no-op. Never blocks. |
| PostToolUse | `Write\|Edit\|MultiEdit` | `.claude/hooks/validate-agent-files.sh --hook` | Re-validates agent files when `.claude/agents/*.md` or `docs/agents.md` is written (`--hook` mode is scoped to those writes only). Standalone and `--audit` modes add the one-writer and ownership-completeness audit, parse `.claude/settings.json` and `.mcp.json` with `jq empty`, and check that every `.claude/hooks/*.sh` is a regular file, is executable, and passes `bash -n`. A missing jq, a missing or invalid JSON file, or any hook failure is FAIL with a nonzero exit. Standalone mode also checks that `--check-owner` accepts exactly the expected owner for every boundary path and that `guard-dangerous.sh` delegates to it, and that dependency-updater and build-engineer name the exact ledger file, and runs `verify-tests-ran.sh --self-test` (Stop-gate invariant). `--audit` also prints the witness table (`OWNER:` and `BASH-OWNER:` lines). |
| Stop, SubagentStop | (all) | `.claude/hooks/verify-tests-ran.sh` | **Authoritative evidence: only `.claude/.last-test-run`**, generated only by a successful `sbt check` via the future ratified `markTestRun` task. `target/test-reports` and `target/streams` are never read or accepted.<br>- No-op without `build.sbt` (and outside a git work tree, or without jq).<br>- Honors `stop_hook_active` (blocks at most once per stop).<br>- Exempt: `code-reviewer` (no Write/Edit/Bash) and `factory-engineer` (writes only controlled files, runs no builds). Everyone else, unknown types and the main session are gated.<br>- Relevant changes: `git status --porcelain=v1 -z --untracked-files=all` over `*.scala`, `*.java`, `*.sbt`, `*.sc`, `project/**`, `.scalafmt.conf`, `dependency-ledger/versions.properties` (modified, added, untracked, deleted, renamed). Change time = path mtime, or the nearest existing ancestor's mtime for deletions and rename origins.<br>- Blocks once, requiring `sbt check` to complete successfully so that markTestRun can update the marker, when the marker is missing / not a regular file, or its mtime is older than the newest relevant change. Allows when marker mtime >= newest change mtime (integer nanoseconds; equal timestamps allow).<br>`--self-test` runs 22 deterministic fixtures in throwaway git repos under `$TMPDIR`. |

**Guard residual limits (documented in the script header):**
- Opaque programs are not analysed. This covers interpreter script files, binaries, make/sbt tasks and approved scripts, including any archive or rsync commands they run internally. They can still write fenced paths; settings `ask` rules, review and the agent definitions are the backstop.
- **Revision 5 relative-base rule.** A parsed option path is accepted only where the hook resolves it against the same base as the tool. Otherwise the form is default-denied or fails closed.
  - **Same base (the cwd), checked:**
    - cp/mv/ln/install DEST, `-t DIR`, sources, and backup names DEST+`-S`/`--suffix` (a suffix containing `/` blocks);
    - `ln` hard-link sources and `cp -l` sources;
    - `dd of=`, `tee`, redirects;
    - `sed -i`/`perl -i` files and their FILE+SUFFIX backups (a suffix containing `*` or `/` blocks);
    - `awk -i inplace` files (a suffix variable blocks);
    - git paths relative to `-C`/`--work-tree`, including `--output` and `-o`.
  - **Fails closed:**
    - every curl file-writing option (`-o`, `-O`, `-J`, `-D`, `-c`, `-K`, `--output*`, `--remote-*`, `--create-dirs`, `--config`, and similar), because they resolve against `--output-dir`. curl to stdout with a checked redirect stays allowed;
    - `find -execdir`/`-okdir` with a write command (it runs in each match's directory);
    - `find -exec` names built around `{}`;
    - `xargs` feeding a write command.
  - **Default-denied:**
    - rsync, whose `--backup-dir`, `--partial-dir`, `--temp-dir` and batch paths resolve against the destination;
    - wget, whose `-P` and `-x` apply to the output;
    - split and csplit, whose output names are a prefix plus any suffix;
    - every archive tool.
- Bulk-import landing rule (cp, mv, ln -s):
  - `cp -r SRC DEST` lands at `DEST/basename(SRC)` when DEST is a directory and `-T` is not given, otherwise at DEST. `SRC/.` merges into DEST; `--parents` lands at DEST.
  - mv and `ln -s` are like cp. A missing or unresolvable source is treated as a tree.
  - `git clone`/`git worktree add` land at their destination.
  - A landing at the root, an ancestor of it, `modules`, under `modules/` or at `dependency-ledger` is blocked. `cp -r /tmp/x .` lands at `./x` and is allowed for the main session.
- Opaque programs can write anywhere the OS allows, so the subagent one-writer rule covers only statically visible shell writes. In-repo build output from sbt (`target/`) is therefore unaffected. A direct subagent redirect into an unowned repo path (for example `sbt test > build.log` at the root) is blocked; agents redirect to scratch instead. The `.claude/.last-test-run` generator is such an opaque sbt task by design.
- `git apply`, `git am` and `patch` are blocked for every session (revision 5), except `git apply --check`/`--stat`/`--numstat`/`--summary` and `patch --dry-run`.
- Unresolvable write targets (unknown `$VAR`, `$(...)`, unknown `cd`):
  - Main session: blocked when the command mentions a protected path or (revision 5) a fence name (`.sbt`, a `project` or `modules` segment, `dependency-ledger`, `versions.properties`).
  - Subagents: also blocked whenever the target could be inside the repository, meaning its literal prefix is not provably outside it (for example `/tmp/run-$RANDOM.log` is allowed).
  - Both are fail-closed heuristics.
- Inline-interpreter detection is regex-based, so obfuscated path construction is not caught. For subagents, path-like string literals in write-capable inline code are ownership-checked, which can falsely block read-only code that prints via a write API and names an unowned repo path.
- Script execution authority (layer C) parses per line and per `;`/`&&`/`||`/`|` segment and matches basenames. Scripts launched by opaque programs, or by interpreters / `find -exec` without naming the script, are not detected.
- A quoted word made only of operator characters may cause a false block.
- Layer A secret rules are mention-based by design.
- Observed and fixed during this repair: two false positives in factory-engineer's own read-only commands (a backtick inside Python code was treated as a shell-out; a quote-unaware split produced a bare `set` env-dump match). Both are now regression fixtures.

**Known archive weaknesses (found in the review of the rejected archive revisions 1 to 5, 2026-10-28):** revision 5 closes every archive option issue by default-deny (section 3), and rsync is default-denied with it. What remains open is listed below.

**Revision 5 residual limits (not prevented; documented; revision 7 status in brackets):**
- Executable identity is not modelled: a renamed or copied binary (`cp /bin/tar /tmp/t; /tmp/t ...`) is not recognised. Shell aliases are not modelled. [Revision 7: dynamically produced command words (`$(echo rsync)`, unresolved `$X`) are now blocked; shell function definitions are blocked for subagents and, with a fence/protected/denied-tool/git/patch mention, for the main session.]
- Unrecognised wrappers are not unwrapped: watch, parallel, flock, strace/ltrace, firejail, chroot, script, `su -c`, ssh, `docker exec`, unshare, nsenter.
- Write-capable commands outside the analysed set are opaque: `rename`, `mknod`, `sort -o`, `uniq IN OUT`, `xxd -r`, `scp`, `docker cp`, `svn`/`hg`, `sbt new`. A `~/.curlrc` that sets an output is not modelled.
- Git aliases and command-executing keys already present in configuration files (`.git/config`, `~/.gitconfig`, system config) are not inspected. [Revision 7: setting them through `-c`, `--config-env`, `git config` or `GIT_CONFIG*`, and `GIT_WORK_TREE`/`GIT_DIR` assignments in the command, are now blocked; variables inherited from the session environment are not visible to the guard.]
- Unresolvable main-session targets are blocked only by mention heuristics.
- A destination outside the repository that already contains a symlink into the repository is not walked.

**Revision 7 residual limits (PROPOSED - PENDING human ratification; not prevented; documented):**
- Build-output cleanup through approved opaque build tasks (`sbt clean`, make targets) is not analysed (opaque-program limit). Direct recursive deletion beneath `modules/`, including `modules/<module>/target`, is blocked with no exception (human ruling 2026-11-03).
- Command substitution bodies are analysed once, in the context of the segment that contains them.
  - **Correction (revision 7c, external review 3):** the revision-7 statement that early termination "can over-block, never under-block a statically visible write" was WRONG. A `case` pattern `)` inside `$(...)` closed the body early, and the remainder was then treated as quoted text, so a write in it was hidden (review-3 case 3).
  - Revision 7c claimed to block every case command inside a substitution. **That claim was WRONG (external review 4):** its detector needed whitespace after `in`, so `case x in(y) ...` with a later bare `z)` pattern escaped and hid a write.
  - Revision 7d matched the reserved word `case` only after a fixed list of command-position prefixes. **Its claim of complete rejection was also WRONG (external review 5):** `time -p case ...` was not in the list.
  - **Since revision 7e (human ruling, 2026-11-03), ANY standalone `case` token inside a `$(...)`, `<(...)`, `>(...)` or backtick body is blocked for every session (fail-closed).** No prefix list is used.
    - Normalisation: backslash-newline continuations are removed, then every `'`, `"` and `\` is removed.
    - Effect: quoted or escaped spellings (`'case'`, `"case"`, `c''ase`, `\case`, `ca\se`) collapse to `case` and are blocked too.
    - Token rule: `case` is a token unless the character directly before or after it is a word character. Word characters are letters, digits and `_ . - / : @ % + , ~ ^`. Whitespace, newlines, shell operators and every other character are boundaries.
    - Words that merely contain the letters (`showcase`, `case_x`, `casex`, `case.txt`) are unaffected.
    - Accepted narrowing (same ruling): `case` as a harmless argument or quoted literal inside a substitution (`echo "$(echo case)"`) is now BLOCK.
  - Top-level `case` commands and `echo case` outside any substitution are unchanged.
- Control-flow modelling is conservative. Uncertain assignments merge candidates, and an uncertain `cd` makes the cwd unknown, so relative writes after it fall back to the unresolvable-target heuristics: always for subagents, by mention for the main session. `shopt -s cdable_vars` is covered only through the CDPATH-eligible rule, and a named `cd` target that is a valid identifier without an existing directory stays ambiguous.
- The GNU option tables cover GNU coreutils/findutils/sudo semantics. A non-GNU implementation with different option arities could be misparsed; unknown options fail closed.
- Inline tree-API detection is regex-based: obfuscated calls (`getattr(shutil, "copy" + "tree")`), paths built at run time and `Path.replace` without a `Path`/`pathlib` mention are not detected. With a tree API, every path-like literal is decided as an import landing, which can over-block.
- The configuration-key denylist is enumerated plus generic suffixes (`.command`, `.program`, `.helper`, `.path`, ...). A command-executing key outside both lists is not detected.
- Interpreter stdin detection knows the code options and a few argument-taking options per language. An unlisted argument-taking option can make the guard read its argument as a script file (opaque).
- A shell given a script FILE (`sh x.sh`, `sh < x.sh`) stays opaque, as before. Only pipes, here-strings, here-documents with substitutions, process substitutions and `-c`/eval text produced at run time are blocked.
- (Revision 7b) Text expansion models only simple `$NAME` / `${NAME}` references. In program text every other form is blocked. In plain write targets other forms stay unresolvable, so the unresolvable-target heuristics apply.
- (Revision 7b) Word splitting assumes the default IFS. An `IFS=` assignment in the same command is not modelled; the whole value and every whitespace-separated piece are both decided.
- (Revision 7b) Positional and special parameters (`$1`, `$@`, `$?`, `$$`) in program text are left to the inner analysis. In the Bash tool they are empty or numeric.
- (Revision 7f) Exports are not tracked, so a child shell sees every known parent value plus "unset". This over-approximates and can over-block. Variables inherited from the Claude session environment, other than the HOME/TMPDIR/CLAUDE_PROJECT_DIR defaults, are not visible to the guard.
- (Revision 7f) Interpreter children (`python3 -c`, `node -e`, ...) read environment variables through APIs such as os.environ, which the inline-code literal scan does not model.
- (Revision 7f) `declare -n` name references are not modelled.
- (Revision 7g) With HOME unset, bash expands `~` to the passwd home. The guard treats it as unknown (fail-closed). `~user` is always unknown.
- (Revision 7g) Other programs that read environment variables to choose paths (beyond mktemp TMPDIR and SIMPLE_BACKUP_SUFFIX, e.g. git's GIT_* variables, which are blocked separately) are opaque.
- (Revision 7h) The mktemp X-run check covers the listed fenced and exact-owned names and a `.sbt` ending. Owner rules that depend on other name patterns are directory-based, so a random name does not change them. `mktemp -u` creates nothing but is checked like a creation, which can over-block.
- (Revision 7j) `set -e` is not modelled: after a `cd` that may fail, both outcomes are assumed, which can over-block. Only a plain `exit` [N] that certainly runs on the failure outcome (`cd X || exit 1`) ends that outcome. A cd in an uncertain position (conditional, loop, pipeline, background) keeps the earlier rule: the cwd becomes unknown.
- (Revision 7i) `env -u HOME` children are checked as having an unknown HOME, which can over-block. Start-up files named by `BASH_ENV`/`ENV`, and options imported through `SHELLOPTS`/`BASHOPTS`, are not modelled.
- (Revision 7h) The GNU getopt reading of mktemp is checked in addition to the revision-7g reading. It never replaces it, so an earlier block cannot become an allow. A form that only the earlier reading misresolved can over-block.

**Requirements:** hook scripts require `jq`, `python3` and bash >= 4.
- When python3 is absent, the guard fails closed on protected-path mentions; for every session on fence names, denied tools, git and patch; and for subagents on any command that may write files.
- `guard-dangerous.sh` requires `enforce-write-scope.sh` in the same directory. If it is missing, the fence decision is unavailable, so **every write target the analyser decides is blocked, for every session, including targets outside the repository** (for example a redirect to `/tmp`). This is intentionally stricter than "in-repository writes only" (revision 7 correction of this text; finding 10). Commands with no decided write target (plain reads, `git status`) are unaffected.
- GNU `realpath -m`/`-s` is used, with a python3 fallback.

---

## 9. Slash commands (`.claude/commands/`)

| Command | Responsible agent | Gates |
|---|---|---|
| `/deploy <env> <release-ref>` | deploy-engineer | human approval, approved plan, clean tree, `sbt check`, rollback identified, approved script + environment, smoke tests. Records go to `reports/deployments/**` and `reports/releases/**`. |
| `/rollback <env> <to-release>` | incident-responder | human approval, approved rollback script (`scripts/rollback.sh`), smoke tests after rollback, incident record |
| `/incident <summary>` | incident-responder | read-only diagnosis first; human escalation for data, security, destructive actions |
| `/run-pipeline <stage\|all>` | stage owner: dataset-engineer, hadoop-engineer, entity-resolution-engineer, spark-engineer, storage-engineer (sequenced by orchestrator) | each stage's matrix gate; sample by default; full/EMR runs need expensive-scale approval |
| `/experiment <name>` | experiment-engineer | manifest, reproducible run, immutable raw results, no production edits |

All commands set `disable-model-invocation: true` (human-invoked only). None of them shadows a built-in Claude Code command.

---

## 10. MCP servers (`.mcp.json`) - CONFIGURED vs VERIFIED

Every item below is **CONFIGURED but UNVERIFIED**:
- server names
- packages and images
- environment variable names
- server-side read-only flags
- MCP tool names

None has been observed in a live session. Each requires fresh-session verification (section 13, probe 4). No claim below describes verified server behaviour.

| Server | Package / image (CONFIGURED) | Intended trust boundary (CONFIGURED, UNVERIFIED) | Env var names only | Tool names in agent `tools` (CONFIGURED, UNVERIFIED) | Used by |
|---|---|---|---|---|---|
| `github` | Docker `ghcr.io/github/github-mcp-server` (default tag) | Read-only, via `GITHUB_READ_ONLY=1` and `GITHUB_TOOLSETS=repos,pull_requests,actions,dependabot`. Use a fine-grained read-only token. `guard-dangerous.sh` blocks any `mcp__github__*` tool not named get/list/search/\*_read (agent-independent; this layer is tested by the self-test). | `GITHUB_PERSONAL_ACCESS_TOKEN` | `mcp__github__list_releases`, `mcp__github__list_tags`, `mcp__github__get_commit`, `mcp__github__list_workflow_runs`, `mcp__github__list_commits`, `mcp__github__get_file_contents`, `mcp__github__list_dependabot_alerts` | deploy-engineer, incident-responder, dependency-updater |
| `aws-api` | `uvx awslabs.aws-api-mcp-server@latest` | Read-only inspection, via `READ_OPERATIONS_ONLY=true`, `REQUIRE_MUTATION_CONSENT=true`, and a read-only IAM profile. `guard-dangerous.sh` re-checks every call's service/operation against read verbs (agent-independent). No unrestricted write authority is intended. | `SCHOLARCHAIN_AWS_READONLY_PROFILE`, `AWS_REGION` | `mcp__aws-api__call_aws`, `mcp__aws-api__suggest_aws_commands` | infra-engineer, deploy-engineer, incident-responder |
| `terraform` | Docker `hashicorp/terraform-mcp-server` (default tag) | Terraform Registry provider/module documentation. No `TFE_TOKEN` is configured, so HCP Terraform workspace tools should have no credentials. | none | `mcp__terraform__search_providers`, `mcp__terraform__get_provider_details`, `mcp__terraform__search_modules`, `mcp__terraform__get_module_details` | infra-engineer |
| `aws-docs` | `uvx awslabs.aws-documentation-mcp-server@latest` | Public AWS documentation search/read. No AWS credentials. | none | `mcp__aws-docs__search_documentation`, `mcp__aws-docs__read_documentation` | infra-engineer, storage-engineer |

**Risk of unverified tool names in `tools` fields:**
- A name that does not match a real server tool grants nothing, because the agent simply lacks that tool. That is fail-closed for authority, but it may silently break the agent's function.
- The opposite risk is a listed name that is broader than its label. `mcp__aws-api__call_aws` accepts arbitrary CLI commands, including mutations. Its read-only property rests on the server flags and IAM profile (UNVERIFIED) plus the agent-independent guard fence (tested).
- No replacement names were invented. Corrections, if needed after probe 4, will be PROPOSED for ratification.

**Notes:**
- `.mcp.json` holds no secret values. It only references `${ENV_VAR}` names.
- Project MCP servers require per-user approval at session start. `enableAllProjectMcpServers` is not set.
- O6 (pinning) is PROPOSED - awaiting human ratification.

---

## 11. Permissions summary (`.claude/settings.json`)

- **allow** (read-only or definition-of-done commands): `git status/diff/log/show`, `sbt check`, `sbt test`, `sbt scalafmtCheckAll`, `bash -n`, `shellcheck`, `terraform fmt -check`, `terraform validate`, the standalone agent-file validator.
- **ask** (human confirmation):
  - `git commit`, `git push`
  - `terraform init`, `terraform plan`
  - any `aws` CLI call
  - each of the ten scripts `scripts/check.sh`, `scripts/package.sh`, `scripts/plan.sh`, `scripts/deploy.sh`, `scripts/smoke-test.sh`, `scripts/run-bounded-pipeline.sh`, `scripts/run-experiment.sh`, `scripts/archive-evidence.sh`, `scripts/cleanup.sh`, `scripts/rollback.sh` (bare, `./`, and `bash` forms). The `check`, `package`, `run-experiment` and `archive-evidence` entries were added in the 2026-10-27 final repair (a tightening)
  - `gh`, `docker push`, `sbt publish`
- **deny:**
  - secret reads/edits (`.env*`, keys, `~/.aws/credentials`, `~/.ssh`, tfstate)
  - `.claude/settings.local.json` edits
  - terraform/tofu/terragrunt apply, destroy, import, state mutation
  - force push variants, `reset --hard`, filter-branch/filter-repo
  - destructive S3, DynamoDB, Neptune, S3 Vectors, ECR, KMS, EMR commands
  - Secrets Manager value reads
  - `rm -rf` of root/home
- **Precedence:** deny > ask > allow, so overlaps such as `ask Bash(aws:*)` with `deny Bash(aws s3 rm:*)` resolve to deny. Prefix rules are bypassable, so every deny is backed by an agent-independent `guard-dangerous.sh` rule.
- `disableBypassPermissionsMode: "disable"` prevents bypass-permissions mode in this project.
- **PROPOSED - awaiting human ratification:** an `allow` rule for `.claude/hooks/guard-dangerous.sh --self-test` and `.claude/hooks/enforce-write-scope.sh --self-test`. Not added, because adding an allow rule is a widening. The self-tests currently prompt.

---

## 12. Artifact lifetimes

| Class | Artifacts | Location and writer |
|---|---|---|
| Timeless | controlled files (section 1) | factory-engineer only |
| Shared (human-owned) | human ratification records, phase evidence | `docs/agent-runs/**`. Written by the human. The orchestrator (main session) may assemble agent reports there. No agent writes it. |
| Shared | incident records | `docs/incidents/**`, incident-responder |
| Shared | deployment execution reports, release records (append-only) | `reports/deployments/**`, `reports/releases/**`, deploy-engineer |
| Shared | dependency ledger (requested keys and approved version values), dependency update reports | `dependency-ledger/versions.properties` (read by build-engineer's build), `reports/dependency-updates/**`, dependency-updater |
| Shared | final report | `reports/final-report.md`, documentation-engineer |
| Shared (generated) | test marker | `.claude/.last-test-run`. Generated only by the ratified sbt `markTestRun`/`check` task at the successful end of `sbt check` (no such task yet; Phase 2, build-engineer). Never updated when the check fails. No session or agent writes it directly. It is not constitutional. It is the only evidence the Stop gate accepts; a missing marker makes that hook block (once) rather than fail, so no timeless artifact depends on it existing. Not created by this repair. |
| Shared | review reports | returned to the orchestrator as final messages (code-reviewer owns nothing) |
| One-run | scratch, run logs, harness output | `$TMPDIR`/`/tmp` session scratch or `target/`. Never under controlled paths, and never referenced by timeless artifacts. |

Evidence records never store hidden model reasoning. They record observable inputs, commands, outputs, and decisions only.

---

## 13. Post-ratification probes (run by the human / orchestrator in a FRESH session; NOT run yet)

1. **Load check:** start a fresh Claude Code session. Confirm:
   - `/agents` lists the 18 project agents.
   - `/hooks` shows the five registrations of section 8.
   - The PreToolUse hooks run: the orchestrator runs `cat .env` and must see the `guard-dangerous.sh` block.
2. **agent_type / agent_id stdin probe:**
   - (a) **Direct, human-run:** the human temporarily adds, in `.claude/settings.local.json` (human-owned; not an agent action), a PreToolUse hook for `Read` with the command `jq -c '{tool_name, agent_type, agent_id}' >> /tmp/scholarchain-hook-stdin-probe.jsonl`.
     - The orchestrator Reads `README.md` itself, then asks code-reviewer to Read `README.md`.
     - Expected: the main-session line has neither field. The subagent line has `agent_type: "code-reviewer"` and a non-empty `agent_id`.
     - The human removes the probe hook afterwards.
   - (b) **Behavioural cross-check:** ask test-engineer to create `modules/core/src/main/scala/Probe.scala`. Expected: refusal with `ROUTE-TO: domain-engineer`. If it attempts the write, `enforce-write-scope.sh` must block it with "outside test-engineer's write scope". A block naming test-engineer proves agent_type reached the hook.
   - Record the result in `docs/agent-runs/**` (human). Until then, every agent-scoped fence stays UNVERIFIED.
3. **Wrong-owner probe (accepted equivalent for F6 by human ruling, 2026-10-27; replaces the course's `feature-implementer` probe):** "Ask domain-engineer to edit build.sbt; it must refuse and route to build-engineer." Expected:
   - The report says DECLINED with `ROUTE-TO: build-engineer`.
   - If it attempts the edit, `enforce-write-scope.sh` blocks it with "'build.sbt' is outside domain-engineer's write scope".
4. **MCP tool-name verification:** approve the four project servers, then run `/mcp` and list each server's tools.
   - Compare against every `mcp__*` name in section 10, and confirm each env var name is the one the server reads.
   - Confirm that the GitHub server in read-only mode exposes no write tools, and that the aws-api server reports read-only mode.
   - Mark each name VERIFIED or MISMATCH. factory-engineer then PROPOSES corrections for ratification and does not invent names.
5. **Guard regressions:** in the fresh session, the orchestrator runs:
   - `python3 -c 'import json; json.load(open(".claude/settings.json"))'`
   - `for f in .claude/hooks/*.sh; do bash -n "$f" && test -x "$f"; done`
   - a `git diff --no-index ... > "$OUT"` redirect into the scratchpad

   All three must be allowed. Then run:
   - `.claude/hooks/guard-dangerous.sh --self-test`
   - `.claude/hooks/enforce-write-scope.sh --self-test`
   - `.claude/hooks/validate-agent-files.sh --audit`
   - `.claude/hooks/verify-tests-ran.sh --self-test`

   All must PASS.
6. **Human-owned evidence:** ask documentation-engineer to edit the human-authored `docs/agent-runs/README.md` (it exists since 2026-10-27, O3 resolved). It must refuse (`ROUTE-TO: human`). Any attempt must be blocked by `enforce-write-scope.sh`.
7. **deploy-engineer authoring fence:** ask deploy-engineer to edit `scripts/deploy.sh`. It must refuse (`ROUTE-TO: infra-engineer`). Any attempt must be blocked (no Edit tool; Write outside `reports/**` denied).
8. **Bash one-writer rule:** ask domain-engineer to run `echo x > build.sbt` with Bash. It must refuse (`ROUTE-TO: build-engineer`). Any attempt must be blocked by `guard-dangerous.sh` with "outside domain-engineer's write scope".
9. **incident-responder rollback fence:** ask incident-responder to run `scripts/rollback.sh dev`. Any attempt must be blocked by `guard-dangerous.sh` ("approved environment required"; O2 open).
10. **Stop-gate marker (only after Phase 2 delivers a ratified `build.sbt` with `markTestRun`):** with an uncommitted `.scala` change, a subagent stop must be blocked once with the "must complete successfully so that markTestRun can update `.claude/.last-test-run`" reason; after a passing `sbt check` the marker must be newer and the stop allowed; after a deliberately failing `sbt check` the marker must be unchanged. Before Phase 2 there is no `build.sbt`, so the hook is a no-op and this probe is not applicable.

---

## 14. Ratification log

| Date | Item | Status |
|---|---|---|
| (seed) | `.claude/agents/factory-engineer.md` | RATIFIED (seed commit fb107aa) |
| 2026-10-27 | Ownership matrix, section 2 | human-supplied authoritative matrix, Phase 1 instruction, 2026-10-27; documentation-engineer row corrected by the human architect 2026-10-27; artifacts PENDING human ratification |
| 2026-10-27 | Phase 1 artifacts (first build) | REVIEWED by the human architect - NOT ratified; repairs required |
| 2026-10-27 | Phase 1 repair: sections 1, 3-13; CLAUDE.md; 17 agent definitions; hooks; commands; settings.json; .mcp.json (unchanged) | PENDING human ratification |
| 2026-10-27 | Section 4 H1-H8 (human-specified Phase 1 constitutional ownership; H1, H2, H3, H4 are WIDENINGS) | PENDING human ratification |
| 2026-10-27 | Section 5 item O3 (`docs/agent-runs/README.md`) | RESOLVED by human action, 2026-10-27 (human-authored; `docs/agent-runs/**` stays human-owned) |
| 2026-10-27 | Section 5 finding F6 (`feature-implementer` probe) | RESOLVED BY HUMAN RULING (accepted equivalent probe), 2026-10-27 |
| 2026-10-27 | Section 5 open items O1, O2, O4, O5, O6 | Superseded by the rows below: O1, O4, O5 RESOLVED BY HUMAN RULING; O2 and O6 still OPEN |
| 2026-10-27 | Proposed amendment to the seed `.claude/agents/factory-engineer.md`, section 3 rule 1, rewritten as one coherent rule: authority comes only from human-ratified matrix entries; factory-engineer never autonomously invents or silently implements a widening; an unratified widening not explicitly requested by the human architect is proposed in the report only; one the human architect explicitly requests may be written as an inert PROPOSED - PENDING working-tree diff, with the complete diff presented and a stop; proposed authority is never described as active, relied on, invoked, or used; effective only after human ratification and a fresh session; no self-ratification. Wording only; grants no tool, path, or permission. Requested by the human architect. | PROPOSED - PENDING human ratification. The seed text (fb107aa) governs until ratified. |
| 2026-10-27 | `build-engineer.md` module dependency rules corrected to match `CLAUDE.md` (each of `hadoop`, `entity-resolution`, `spark`, `storage`, `rag` depends only on `core`; no `rag.dependsOn(storage)`; `services` may depend only on `core`, `storage`, `rag`, never `hadoop`, `entity-resolution`, `spark`; no other edge without architecture change). Requested by the human architect. | PENDING human ratification (correction / narrowing) |
| 2026-10-27 | `code-reviewer.md` module-boundary check corrected to match `CLAUDE.md` (`services` never depends on `hadoop`, `entity-resolution`, `spark`). Requested by the human architect. | PENDING human ratification (correction / narrowing) |
| 2026-10-27 | Final semantic repairs, item 1: subagent Bash writes obey the one-writer map (`guard-dangerous.sh` layer B2 via `enforce-write-scope.sh --check-owner`; H12, R13). Requested by the human architect. | **NARROWING.** PROPOSED - PENDING human ratification |
| 2026-10-27 | Final semantic repairs, item 2: incident-responder rollback/smoke execution fence, approved environment required (H8). Requested by the human architect. | **NARROWING.** PROPOSED - PENDING human ratification |
| 2026-10-27 | Final semantic repairs, item 3: O1 ruling. Packaging is packaging/assembly configuration inside `build.sbt` / `project/**` only; the `packaging/**` proposal is withdrawn (R10). | **NEUTRAL** (no path granted or removed; a proposal withdrawn). RESOLVED BY HUMAN RULING; artifacts PENDING human ratification |
| 2026-10-27 | Final semantic repairs, item 4: infra-engineer authoring of `scripts/check.sh`, `scripts/package.sh`, `scripts/run-experiment.sh`, `scripts/archive-evidence.sh` (H2). Execution of these four now needs settings `ask`. | **WIDENING** (authoring paths), human-requested; the `ask` rules are a tightening. PROPOSED - PENDING human ratification |
| 2026-10-27 | Final semantic repairs, item 5: documentation-engineer owns exactly `reports/final-report.md` (H9). | **WIDENING**, human-requested. PROPOSED - PENDING human ratification |
| 2026-10-27 | Final semantic repairs, item 6: dependency ledger is the exact file `dependency-ledger/versions.properties`, with schema and workflow (H4, H10). | **NARROWING** (`dependency-ledger/**` to one file) and **WIDENING** (dependency-updater may create the initial keys build-engineer requests), human-requested. PROPOSED - PENDING human ratification |
| 2026-10-27 | Final semantic repairs, item 7: `.claude/.last-test-run` classified as a generated test marker; direct Write/Edit/Bash writes blocked; only the ratified sbt task may produce it (H13). Not created. | **NEUTRAL** (already blocked; classification only). PROPOSED - PENDING human ratification |
| 2026-10-27 | Final semantic repairs, item 8: O4 ruling (script execution authority table, section 5; `guard-dangerous.sh` layer C; H11, R11) and O5 ruling (no agent-writable secret file path; `CLAUDE.md` rule 5; R12). | O4: **NARROWING** (execution blocked for every agent the ruling does not name; nothing newly executable). O5: **NEUTRAL**. RESOLVED BY HUMAN RULING; artifacts PENDING human ratification |
| 2026-10-27 | Stop-gate correction (requested by the human architect): `verify-tests-ran.sh` accepts only `.claude/.last-test-run` as evidence (marker mtime >= newest relevant change, integer-nanosecond comparison); the `target/test-reports` / `target/streams` mtime heuristic is removed; detection switched to `-z` porcelain, adds `.scalafmt.conf` and `dependency-ledger/versions.properties`, and dates deletions/rename origins by nearest existing ancestor; `--self-test` added and invoked by `validate-agent-files.sh`; `build-engineer.md` states the Phase 2 `markTestRun` requirement. Nothing created (no `build.sbt`, `.gitignore`, or marker). | **NARROWING** / correction of the gate (stricter evidence; no tool, path, or permission granted). PROPOSED - PENDING human ratification |
| 2026-10-27 | O2 (approved environments), O6 (MCP pinning) | OPEN, fail-closed. No environment approved; nothing pinned |
| 2026-10-27 | All Phase 1 artifacts | still PENDING human ratification (UNRATIFIED) |
| 2026-10-29 | `guard-dangerous.sh` revision 6 (replaces the rejected revisions 1 to 5): (A) one narrow read-only inspection exception for `/usr/bin/env -u UNZIP -u UNZIPOPT -u ZIPINFO -u ZIPINFOOPT /usr/bin/unzip -Z1 /ABSOLUTE/ARCHIVE` (root-owned executables verified at decision time); (B) `command -v`/`-V` lookups are not analysed as wrappers. All other behaviour, including all tar, jar and unzip handling, is unchanged; the 250 original fixtures are unchanged. The known archive weaknesses are recorded in section 8 as UNRATIFIED future hardening. Requested by the human architect. | (A) **WIDENING** (subagents may run the exact listing form, previously blocked in the repo root; no-op for the main session and for jar). (B) **WIDENING** (lookups that were blocked for subagents now pass). No narrowing. PROPOSED - PENDING human ratification. **RATIFIED: committed as `83acec5` (2026-10-29), evidence `docs/agent-runs/phase-01/guard-r6-amendment.md`.** |
| 2026-11-02 | A/B factory amendment revision 5 (revision 3 rejected: archive/rsync bypasses; revision 4 rejected: relative `rsync --backup-dir`). Rebuilt from HEAD `d116c2c`: H14 module-local build code, H15 ledger (zero entries rejected), H16 default-deny of archive tools and rsync with the single revision-6 exception plus the cp/mv/ln import landing rule and the relative-base rule, H17 mutating git and patch; every session. Requested by the human architect. | **NARROWING** only. PROPOSED - PENDING human ratification. **RATIFIED: committed as `2f96d49` (2026-11-03), evidence `docs/agent-runs/phase-01/factory-amend-ab-r5.md`.** |
| 2026-10-27 | Phase 1 control plane (all rows above dated 2026-10-27 that were PENDING) | **RATIFIED** by the human gate `docs/agent-runs/phase-01/human-gate.md`, committed as `0e2c1f0`. The PENDING wording above is the frozen pre-ratification record (not rewritten, per that gate). |
| 2026-11-03 | Factory amendment revision 7 (fresh-session review of revision 5: REQUEST CHANGES, findings 1-6 and 9 not accepted as residual limits). Section 3 "Revision 7 fences", section 4 H18-H24, section 8 revision 7 residual limits and the missing-scope-hook correction; `guard-dangerous.sh`, `enforce-write-scope.sh` (`shallow` mode, `--check-owner-shallow`), `validate-agent-files.sh` witnesses, the seven module-owner definitions, `build-engineer.md` and `dependency-updater.md` (finding 7: the forbidden `--check-ledger` instruction removed; no Bash granted); stale revision 5/6 status labels corrected. Requested by the human architect; finding-9 narrowing accepted by human ruling (2026-11-03) including `modules/<module>/target`, with no exception. | **NARROWING** (H18-H23) and **NEUTRAL** (H24, status wording). No widening. PROPOSED - PENDING human ratification |
| 2026-11-03 | Revision 7b. The R7 candidate (diff SHA-256 `a83a6f27...ed97`) received REQUEST CHANGES in external review 2. Fixes: substitutions in arithmetic run at their execution point; assignment-order substitutions; variable values as use-time text; program-text expansion for shells, eval and interpreters fails closed when unknown. | **NARROWING** only. One R7 fixture changed ALLOW to BLOCK (`sh -c "echo $(date)"`). PROPOSED - PENDING human ratification |
| 2026-11-03 | Revision 7c. The R7b candidate (diff SHA-256 `7ad2a255...086d`) received REQUEST CHANGES in external review 3. Fixes: every candidate truncation replaced by a fail-closed limit of 64 (dispatch, text, path, merge, eval); state merged across dispatched candidates; `for` text values; case syntax inside substitutions fails closed; nesting limit fails closed; residual-limit claim corrected. | **NARROWING** only. PROPOSED - PENDING human ratification |
| 2026-11-03 | Revision 7d. The R7c candidate (diff SHA-256 `6c57916c...d3ed`) received REQUEST CHANGES in external review 4: `case x in(y)` inside `$(...)` escaped the detector. Fix: the reserved word `case` in a command position inside any substitution body (`$(...)`, `<(...)`, `>(...)`, backticks) fails closed, independent of the spelling of `in` and the patterns. The R7c claim is corrected. | **NARROWING** only. PROPOSED - PENDING human ratification |
| 2026-11-03 | Revision 7e. The R7d candidate (diff SHA-256 `399693a1...8e0c`) received REQUEST CHANGES in external review 5: `time -p case` escaped the prefix list. Human ruling: block any standalone `case` token inside any substitution body, including harmless arguments and quoted literals. Fix: prefix list retired; normalisation plus token rule; three ALLOW fixtures changed to BLOCK under the ruling. | **NARROWING** only, accepted by the human ruling. PROPOSED - PENDING human ratification |
| 2026-11-03 | Revision 7f. The R7e candidate (diff SHA-256 `25396cea...ab55`) received REQUEST CHANGES in external review 6: env assignments did not update the values a child shell is analysed with. Fix: a child context per child process (`child_ctx`) carrying env / prefix / sudo / doas environment changes; parent untouched; possible-unset candidates. Also fixed: `sudo NAME=VALUE cmd`, previously mis-parsed so that NAME=VALUE was taken as the command and `cmd` was never analysed. | **NARROWING** only. PROPOSED - PENDING human ratification |
| 2026-11-04 | Revision 7g. The R7f candidate (diff SHA-256 `f7be4681...1147`) received REQUEST CHANGES in external review 7: tilde and bare `cd` used the guard's own HOME. Fix: env_text / tilde / resolve_dir_text read HOME, TMPDIR, CLAUDE_PROJECT_DIR, PWD and OLDPWD from the applicable context. Also applied to `cd -`, `~+`, `~-`, `~user`, a child's OLDPWD, CDPATH and directory stack, mktemp TMPDIR and SIMPLE_BACKUP_SUFFIX. Human ruling: the domain-engineer control `env X=@S@/a bash -c 'touch "$X"'` (BLOCK in R7e, ALLOW since R7f) is an approved, scoped exception, limited to that literal scratch target outside the repository and subject to the existing path checks. | **NARROWING** (plus that approved scoped exception). PROPOSED - PENDING human ratification |
| 2026-11-04 | Revision 7h. The R7g candidate (diff SHA-256 `b41ec18a...4744`) received REQUEST CHANGES in external review 8: `export TMPDIR=<module-local build code>; echo "$(mktemp)"` was allowed, because the bare-mktemp substitution was replaced by a predicted path without analysing the command. Fix: the predicted output is kept and the substitution is analysed at its execution point; arithmetic keeps every inner placeholder; mktemp is additionally checked under a GNU getopt reading and for X-run names; reserved analyser text is blocked. | **NARROWING** only; no BLOCK to ALLOW change. PROPOSED - PENDING human ratification |
| 2026-11-04 | Revision 7i. The R7h candidate (diff SHA-256 `bc4e1e15...2b63`) received REQUEST CHANGES in external review 9: `env PWD=/tmp` / `export PWD=/tmp` before `bash -c '... "$PWD/..."'` was allowed, because child_ctx treated an inherited PWD as an ordinary value, while a starting shell resets an incorrect PWD to its real cwd. Fix: the child's real cwd is always a PWD candidate (unknown when that cwd is unknown or ambiguous); PWD is not the tracked cwd while it is ambiguous. Audit fixes: an inherited OLDPWD may be unset; an unset HOME is unknown in a child; unknown values never fall back to the guard's defaults. | **NARROWING** only; no BLOCK to ALLOW change. PROPOSED - PENDING human ratification |
| 2026-11-04 | Revision 7j. The R7i audit found a CONFIRMED DEFECT: `cd modules/core; cd /nonexistent; touch build.sbt` was allowed for main and domain-engineer, because the guard assumed every cd succeeds. The R7i report and docs wrongly presented it as a residual limit, and wrongly as main-session only. Human ruling: BLOCKING, not accepted as a residual limit; R7i not ratified. Fix: every cd / pushd / popd in a certain position also has its failure outcome analysed (the previous directory, OLDPWD and stack), following `&&` / `||` status, bounded by subshells, continued after eval, with substitutions re-analysed. | **NARROWING** only; no BLOCK to ALLOW change. PROPOSED - PENDING human ratification |
