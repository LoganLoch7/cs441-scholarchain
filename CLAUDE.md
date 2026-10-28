# ScholarChain - Project Constitution

Status: PENDING human ratification (authored by factory-engineer, 2026-10-27, from the human-supplied authoritative matrix, Phase 1 instruction). Single writer: factory-engineer. Changes take effect only after human ratification and a fresh Claude Code session.

## What ScholarChain is
ScholarChain is a **Scala 3** scholarly-knowledge platform:
- **Hadoop** MapReduce ingests and normalizes bibliographic records.
- **Entity resolution** deduplicates authors, papers, and venues.
- **Spark** builds and analyses a citation and co-authorship graph.
- Results load into **AWS** stores (S3, Amazon Neptune, DynamoDB, S3 Vectors, optional OpenSearch).
- A **Graph-RAG** service answers questions with grounded, evidence-cited claims.

## Module dependency boundaries (acyclic)
Notation: `A <- B` means "B depends on A".
```
core  <-  hadoop, entity-resolution, spark, storage, rag
core, storage, rag  <-  services
```
- `core` depends on no ScholarChain module. It holds domain records, stable identifiers, serialization and configuration contracts, provenance types, and port interfaces.
- `hadoop`, `entity-resolution`, `spark`, `storage`, and `rag` each depend on `core` only, never on one another. Batch stages exchange data through `core`-defined serialized formats, not code dependencies. `rag` reaches storage only through `core` ports.
- `services` depends on `core`, `storage`, and `rag` (runtime composition), and never on `hadoop`, `entity-resolution`, or `spark`.
- Any new inter-module edge is an architecture change. It goes through build-engineer, code-reviewer, and a human.

## Definition of done
**`sbt check` is the repository definition of done.** A change is not done until `sbt check` passes and the exact result is reported. The `check` alias is owned by build-engineer. Until a build exists, report "sbt check: NOT RUN (no build yet)"; never claim a pass.

## Non-negotiable rules
1. **One owner per artifact.** Every agent-writable path has exactly one owning agent (see the imported matrix). Only the owner writes it. Only factory-engineer writes `CLAUDE.md`, `docs/agents.md`, `.claude/**` (ratified subpaths), and `.mcp.json`. `docs/agent-runs/**` is human-owned evidence (human ratification records): no agent writes it, and only the orchestrator may assemble agent reports there for the human. Agents never rewrite human decisions.
2. **Routing through the orchestrator.** The main session is the orchestrator. Subagents never invoke one another. Out-of-scope work is returned with `ROUTE-TO: <agent>`.
3. **Feature tests for every behavior change.** No behavior change merges without tests that would fail without it. Never weaken or delete a failing test to pass.
4. **Provenance for every data transformation and runtime claim.**
   - Derived records carry source, version, transformation step, and run id.
   - Graph elements trace to source records and match decisions.
   - Every runtime answer cites its evidence.
   - Every reported result cites its raw-result path and run id.
5. **Secrets.** Secrets come only from AWS Secrets Manager or approved local placeholders. Approved local placeholders are human-managed environment variables or non-secret placeholder values supplied outside version control; there is no agent-writable local secret file path (human ruling O5, 2026-10-27). Never put secret values in code, config, logs, prompts, or docs. Agents never read `.env*`, keys, credential files, or Terraform state.
6. **Infrastructure through Terraform only.** All AWS infrastructure is defined in Terraform under `infra/terraform/**` (infra-engineer). `terraform apply` is human-only.
7. **No direct cloud-console mutation.** Console or ad hoc CLI mutation is never an implementation path. It is permitted only as a human-approved incident action, recorded under the incident process and reconciled back into Terraform.
8. **Human approval** is required for constitutional changes, data destruction, security changes, terraform apply, deployment, expensive scale changes, and ambiguous ownership (see the escalation rules).
9. **Hooks are law.** If a hook or permission rule blocks an action, stop and report it. Never work around it.
10. **Evidence, not reasoning.** Phase evidence records observable commands, outputs, and decisions. Hidden model reasoning is not stored.

## Authority matrix
@docs/agents.md
