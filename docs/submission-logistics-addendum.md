# Submission logistics addendum — November 30, 2026

**Logan Loch — lloch3@uic.edu — individual project.** This document records submission logistics and the human's cleanup target. It is not a phase gate, an implementation-completion claim, or authorization to change AWS resources.

## Final identifiers and access

- Repository: https://github.com/LoganLoch7/cs441-scholarchain (public; anonymous Git access verified on November 30).
- Demonstration: https://youtu.be/tKNPwHFGBYM (unlisted). Playback was observed; the human confirmed signed-out playback and audible narration through the video publication prompt.
- Final report: [reports/final-report.md](../reports/final-report.md).
- Archived results: [evidence index](evidence-archive/INDEX.md), [manifest](evidence-archive/MANIFEST.tsv), and [checksums](evidence-archive/SHA256SUMS). Archive checksums verified November 30.
- Video-shown revision X: `015a6dbc2cdb3a8d7d4c29bd9a1ee23f6f2aa3c2`.
- Video-link revision Y: `40f99fd74fcdcdb5aec784430d36bdec601caf4a`, preserved at tag `submission-2026-11-30`. Y differs from X only in four video-link lines.
- Final logistics revision Z: the commit referenced by the new annotated tag `submission-final-2026-11-30`. Resolve its exact SHA with `git rev-parse submission-final-2026-11-30^{commit}`. Its parent is Y. Z adds this document and a notice in the README and final report; it changes no implementation or accepted phase record. The publishing helper records Z's full SHA in its receipt and verifies both remote main and the new tag.

**This addendum supersedes older wording that calls Y the final submitted revision, says the cleanup date is undecided, or assumes Teams has a free-text submission field.** The earlier tag remains intact for the video's provenance. The new final tag and latest pushed main identify the submission including this addendum. No history is rewritten.

## Submission checklist

| Course logistics item | Evidence / status |
|---|---|
| Repository delivered through the designated Teams assignment | Human reports TURNED IN, with repository link; this was not independently inspected in Teams. |
| Final tag and commit before deadline | Publishing helper must verify remote main and `submission-final-2026-11-30` agree before November 30, 8 PM CST. Presence of this document alone is not proof of a successful push. |
| Agent definitions and factory configuration | 18 definitions in `.claude/agents/`; `CLAUDE.md`, `docs/agents.md`, settings, five hooks, five commands, and `.mcp.json` are present. Historical secret-pattern findings were reviewed as example/test values; this is not an exhaustive guarantee. |
| Agent workflow reproduction | README section “Reproducing the agentic workflow.” Unavailable deployments and unexecuted replays are disclosed. |
| Phase prompts, reports, reviews, gates and accepted IDs | `docs/agent-runs/phase-01` through `phase-07`; later phases are not accepted. |
| Demonstration and report links | Above, and in the README. A Teams channel post is not listed as a requirement in the supplied course submission checklist. |
| Deployed application, if still available | None currently demonstrated as available. The historical runtime was torn down; its records do not establish a current deployment. |
| Archived experimental results | Text evidence archive linked above; large/private artifacts are distinguished from files actually included. |
| Inventory and cleanup date | Last-observed inventory below; current live inventory remains unverified. Human-selected cleanup target: December 1, 2026, by 6 PM CST. |
| Instructor-approved deviations | Provider-substitution guidance is disclosed in the report but was not exercised. No blanket waiver or extension is claimed. |

The later instructor announcement and email set the deadline to **November 30, 2026, 8 PM CST**, and require the repository through the Teams assignment. The December 10 assignment closing time is not an extension. The later public-access direction supersedes the course README's original private-repository wording.

Teams offers attachments rather than the assumed submission-text field. The human reports attaching the repository, video and supplemental material. A submission-links receipt provides X and Y; the final publishing receipt supplies Z. Retain the Teams TURNED IN confirmation. Keep repository and video access available through grading.

## Retained resources and cleanup plan

**Owner: Logan Loch. Target: December 1, 2026, by 6 PM CST (December 2, 00:00 UTC).** The human selected this planning target on November 30. No deletion, restart, new paid run, or protection change is authorized by this document.

Last recorded observations, not a fresh AWS inventory:

- Historical M26 runtime teardown was recorded November 24. Its retained resources are listed in [the closing handoff](evidence-archive/historical-m26/teardown/94-closing-handoff.md).
- Phase 7 S3, DynamoDB and S3 Vectors test resources and data were retained. See [Phase 7 cleanup proposal](agent-runs/phase-07/cleanup-proposal.md).
- Phase 7 Neptune and its SSM access host were confirmed stopped November 29. Stopped is not deleted; endpoints, volumes and storage can continue to bill. See [stop evidence](evidence-archive/aws-phase7/p7-neptune-manual-stop-20261129T024320Z-AlJnh2/log.txt).
- The recorded Neptune automatic-restart risk is on or about December 6. The selected cleanup target precedes it. Actual present state has not been checked November 30.

Before cleanup: obtain a read-only inventory, preserve grading evidence and required state/backups, identify retained resources explicitly, and review the Terraform release/destroy plans. The human approves and executes any destructive steps separately. Afterward: record the resulting inventory, costs where available, and every retained resource. Preserve evidence needed for grading; do not delete it merely to meet the cleanup target. If the target cannot be met, document the reason and obtain a revised plan rather than claiming completion.

## Supplemental source and remaining gaps

The separately attached `ScholarChain-PROVISIONAL-UNACCEPTED-phase08-09-source.zip` has SHA-256 `0b4916336006fca525d03bdaee58c344625ac421504a7a6ef6a1680ea8fa4a8f`. It is supplemental provisional source, not accepted code, and does not replace the graded repository. The local preparation verified reconstruction in a scratch clone; that is not a full-check pass or phase ratification.

Remaining gaps include real embedding/RAG/LLM functionality in accepted code, the accepted runtime/API, elasticity evidence, missing automation, later phase gates, and a clean-checkout full-check result. A current cloud inventory is also outstanding. The final report gives the detailed requirement-by-requirement status. This document resolves the missing cleanup target and makes submission identifiers discoverable; it does not close those technical gaps or promise a grade.

## Authorship and validation

Codex drafted this addendum outside the repository at the human's request. The human reviews, places, commits and pushes it using a bounded helper. It is supplemental documentation, not an independent code-review approval or an accepted phase record. Validation is limited to document/link presence, exact allowed file changes, and Git publication checks. `sbt check` is NOT RUN for this documentation addendum; no full-check pass is claimed.
