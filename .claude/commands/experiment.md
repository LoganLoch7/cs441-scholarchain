---
name: experiment
description: Define and run a reproducible ScholarChain experiment or load test via experiment-engineer, with a manifest, immutable raw results, and no production edits.
argument-hint: <experiment-name> [hypothesis]
disable-model-invocation: true
---

# /experiment - responsible agent: experiment-engineer

Status: PENDING human ratification. Owner of this file: factory-engineer.

Arguments: `$ARGUMENTS`.

Orchestrator procedure:
1. Route to **experiment-engineer** (one invocation).
2. Gates experiment-engineer must satisfy:
   - Manifest recorded before running (hypothesis, commit SHA, dataset version, config, seed, environment, command).
   - Reproducible run: the reproduction command is given.
   - Raw results are immutable and append-only, with a checksum recorded.
   - No production edits. If results expose a defect, route it to the owning agent rather than changing algorithms.
3. Load tests against shared or deployed environments, or any provisioned scale, are expensive scale changes and need explicit human approval first.
4. Interpretation for the final report is routed afterwards to documentation-engineer, which must cite the raw-result path and run id.

Current state: `scripts/run-experiment.sh` (authored by infra-engineer) may be executed by experiment-engineer only under a later approved experiment work order and cost gate (human ruling O4, PENDING ratification). No such gate mechanism exists yet, so `guard-dangerous.sh` blocks it; experiments run from experiment-engineer's own `experiments/**` / `load-tests/**` harnesses.
