---
name: incident
description: Open and drive a ScholarChain incident via incident-responder - read-only diagnosis, incident record under docs/incidents/**, and proposed recovery with human escalation for data, security, or destructive actions.
argument-hint: <environment> <short symptom description>
disable-model-invocation: true
---

# /incident - responsible agent: incident-responder

Status: PENDING human ratification. Owner of this file: factory-engineer.

Arguments: `$ARGUMENTS`.

Orchestrator procedure:
1. Route to **incident-responder** (one invocation) with the environment and symptom.
2. incident-responder must diagnose read-only first (logs, describe/list calls, git history, release records), and record a timestamped timeline under `docs/incidents/**`.
3. Recovery options it proposes are relayed to the human. Nothing is executed without explicit approval. Use `/rollback` for rollbacks.
4. Gates: human escalation is mandatory before any data, security, or destructive action. Those actions are taken by the human, not by agents.
5. Route follow-up fixes to the owning agents with `ROUTE-TO`.

Note: incident-responder is the sole writer of `docs/incidents/**` (documentation-engineer's `docs/**` scope excludes it). Neither agent writes `docs/agent-runs/**`, which is human-owned evidence.
