---
name: deploy
description: Deploy an approved ScholarChain release to a named environment via deploy-engineer, enforcing plan, clean-tree, sbt check, smoke-test and rollback gates.
argument-hint: <environment> <release-ref> <approved-plan-id>
disable-model-invocation: true
---

# /deploy - responsible agent: deploy-engineer

Status: PENDING human ratification. Owner of this file: factory-engineer.

Arguments: `$ARGUMENTS` (environment, release ref, approved plan id).

Orchestrator procedure:
1. Refuse unless all three arguments are present and the human has explicitly approved this deployment in this session. Quote the approval.
2. Confirm that infra-engineer produced the referenced `terraform plan` and that the human approved it. A human (not an agent) has applied any required infrastructure change.
3. Route to **deploy-engineer** (one invocation) with the arguments and the approval quote. Do not run deployment steps yourself.
4. deploy-engineer must pass, in order, and stop at the first failure:
   - human approval
   - clean tree (`git status --porcelain` empty; HEAD equals the release ref)
   - `sbt check` PASS
   - plan unchanged
   - rollback procedure identified
   - approved deployment script only
   - smoke tests PASS
5. On any smoke failure, do not retry. Route to incident-responder via `/rollback`.
6. Relay the deploy-engineer report verbatim to the human. deploy-engineer persists its append-only records under `reports/deployments/**` and `reports/releases/**` (never under `docs/agent-runs/**`).

Current state:
- The PENDING approved-script list is `scripts/deploy.sh`, `scripts/smoke-test.sh`, `scripts/rollback.sh` (authored by infra-engineer).
- No approved environment names have been specified by the human (`docs/agents.md` section 5, open items), so `guard-dangerous.sh` still refuses every deploy-engineer script execution. This command ends BLOCKED by design until a human specifies environments and ratifies the list.
