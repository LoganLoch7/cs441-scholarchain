# ScholarChain Agent Run Evidence

This directory contains the auditable evidence for each ScholarChain agentic development phase.

Each phase should use a directory named:

`phase-NN/`

A phase record should contain, as applicable:

- `prompt.md` — exact human-authored phase work order
- `agent-report.md` — owning agent's final structured report
- `review-report.md` — code-reviewer report when required
- `test-report.md` — test-engineer report when required
- `human-gate.md` — human architect's ratification or rejection decision
- `repair-01.md`, `repair-02.md`, etc. — repair-loop evidence when required
- `commit.txt` — accepted Git commit hash

The human gate must record:

- what was reviewed
- what was accepted or rejected
- any manual intervention
- remaining risks
- the accepted commit hash

## Evidence policy

Only observable artifacts, prompts, reports, deterministic command output, review findings, human decisions, and commit identifiers are stored here.

Hidden model reasoning or private chain-of-thought is not stored or required.

Human ratification records are human-owned evidence. Agents may return reports for inclusion in a phase record, but no implementation agent may alter or rewrite a human gate decision.

One fresh orchestrator session should normally be used per project phase, and the accepted repository state plus these evidence files are the memory carried into later phases.
