---
name: run-pipeline
description: Run the ScholarChain batch pipeline (datasets -> hadoop -> entity-resolution -> spark -> storage), one stage owner at a time, on a sample by default, enforcing each stage's matrix gate.
argument-hint: <datasets|hadoop|entity-resolution|spark|storage|all> [--sample|--full]
disable-model-invocation: true
---

# /run-pipeline - responsible agents: per stage (sequenced by the orchestrator)

Status: PENDING human ratification. Owner of this file: factory-engineer.

Arguments: `$ARGUMENTS`. Default scope is `--sample`.

| Stage | Responsible agent | Gate |
|---|---|---|
| datasets | dataset-engineer | dataset validation tests, manifest review |
| hadoop | hadoop-engineer | local (or approved EMR) sample run, deterministic output checks |
| entity-resolution | entity-resolution-engineer | gold-set evaluation, match-policy review |
| spark | spark-engineer | Spark tests, sample run, output invariants |
| storage | storage-engineer | contract tests, bounded load test |

Orchestrator procedure:
1. Invoke stages in the order above, one agent per stage. Subagents do not invoke one another, so you pass each stage's output location and provenance to the next stage.
2. Stop at the first failed gate and report it. Do not let a later stage "fix" an earlier stage's output.
3. `--full`, any EMR cluster run, or any load into shared AWS stores is an expensive scale change. It requires explicit human approval with a cost estimate first.
4. Every stage report must include its provenance (input version, run id, output location) and the exact `sbt check` result.
