---
name: rollback
description: Roll a ScholarChain environment back to a last-known-good release via incident-responder, using only an approved rollback script with human approval and post-rollback smoke tests.
argument-hint: <environment> <target-release-ref> [incident-id]
disable-model-invocation: true
---

# /rollback - responsible agent: incident-responder

Status: PENDING human ratification. Owner of this file: factory-engineer.

Arguments: `$ARGUMENTS` (environment, target release ref, optional incident id).

Orchestrator procedure:
1. Refuse unless the human has explicitly approved this rollback in this session. Quote the approval.
2. Route to **incident-responder** (one invocation). It must:
   - record the rollback under the incident (open one if no incident id is given)
   - confirm the target release ref exists in the release records
   - execute only the approved rollback script (settings `ask` confirmation applies)
   - run smoke tests after the rollback and report exact results
3. Any data repair, schema change, security change, or destructive action is out of scope for rollback. Escalate it to the human. These actions are never taken by an agent.
4. Relay the incident-responder report verbatim. Route root-cause fixes to owning agents.

Gates: human approval, approved rollback script, post-rollback smoke tests, incident record.

Current state: the rollback script is `scripts/rollback.sh <environment>`, with `scripts/smoke-test.sh <environment>` afterwards (both authored by infra-engineer; proposed Phase 1 ownership, PENDING human ratification). `guard-dangerous.sh` lets incident-responder execute them only as single unchained commands with an approved environment (human ruling O4). No environment names are approved yet (`docs/agents.md` section 5, O2 OPEN), so the guard blocks both and the orchestrator must treat rollback execution as BLOCKED.
