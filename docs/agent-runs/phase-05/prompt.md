# Phase 5 - Human work orders and rulings (entity resolution)

- **Phase:** Phase 5 (implement entity resolution), course README lines 1200-1248
- **Decided by:** Logan Loch, human architect
- **Assembled by:** the main orchestrator session, at the human architect's explicit request (2026-11-11)
- **Content:** this file contains **no verbatim quotations**. Everything below is a **RECONSTRUCTED SUMMARY**: it was assembled after a context compaction, from the session summary and the orchestrator's contemporaneous records under `/home/logan/scholarchain-recovery/p5-recovery-2026-11-10/records*/`, not copied from the human's original messages. The human's original messages remain the authority; nothing here adds to or replaces them.

## Starting point
- HEAD and `origin/main`: `33fe10bf1bd15d0e0443a6b7473fea8a3823f0f5` (Phase 4 accepted at `3b0a68901c9fd4707d921bd8b56e8686730f7cd4`; 543 tests; clean tree).
- Course snapshot: `/home/logan/scholarchain-evidence/p3-final-2026-11-08/course/README.md`.

## 1. Phase 5 start (RECONSTRUCTED SUMMARY, 2026-11-08/09)
- Work in a new scratch candidate and route the work through the owners: entity-resolution-engineer, domain-engineer, dataset-engineer, test-engineer, build-engineer and code-reviewer.
- Implement exact-ID rules for DOI, arXiv, ORCID, OpenAlex, Semantic Scholar and repository URL, with conflict detection.
- Reuse the existing normalisation and features. Missing evidence stays missing.
- Use versioned scoring with accept, reject and unresolved bands, and record the provenance of each decision.
- Produce accepted, rejected, unresolved and conflict outputs, plus a traceable review queue.
- Never merge conflicting authoritative identities.
- Verify block membership with the core streaming verifier.
- LLM adjudication: bounded, strict JSON, cache keys, offline doubles only.
- Evaluation needs at least 200 manually reviewed pairs, calibration/held-out separation without leakage, and metrics by kind and by path.
- **Constraints, in substance:**
  - no live LLM calls, credentials, paid services or network access;
  - no labels assigned on the human's behalf, and unknown never treated as a negative;
  - no application to the accepted repository, no human evidence records, staging, commits, pushes or Phase 6 work;
  - O2, O6 and R1-R7 remain open.

## 2. Rulings during implementation (RECONSTRUCTED SUMMARY, 2026-11-09)
- Rulings 1-2:
  - Deviation artifacts are retained, without retroactive approval.
  - Each CodeIdentity correction authorization (H5-A1, H7-A1, H8-A1, H9-A1) covers one correction only.
  - Every decision-affecting change gets a new policy id; a version's meaning is never overwritten.
  - A work's identity is the publication object.
  - A publisher-DOI difference stays CONFLICT.
  - Labels stay outside the repository; the human reviews the queue.
- The human supplied the labels: 185 calibration pairs and 118 held-out pairs. Review method: AI-assisted (Codex suggested labels and uncertainty), human-confirmed.
- The p0r7 freeze and a single held-out evaluation were authorized (2026-11-09).
- Acceptance review and clarification:
  - Gaps confirmed in affiliation, the LLM adapter and the library digest; a correction round was authorized (candidate 2).
  - Rulings that followed:
    - Affiliation has zero score influence, with no DBLP transfer and no independent-evidence credit.
    - The adapter's worker pool is bounded.
    - Bedrock stays unconfigured; the default is none-unavailable.
    - Code-identity limits are documented.

## 3. Recovery (RECONSTRUCTED SUMMARY, 2026-11-10)
A machine restart deleted the /tmp scratch. The human then authorized bounded recovery in `/home/logan/scholarchain-recovery/`:
- transcript-assisted, owner-routed reconstruction as a NEW unvalidated candidate (policy p0r12);
- restoration of the pinned toolchain cache from the original public repositories;
- independent tests, review, a final check, refreshed runs and backups.

See repair-01.md.

## 4. Closeout decisions (RECONSTRUCTED SUMMARY, 2026-11-11)
The orchestrator's contemporaneous record is `records-closeout/decisions-2026-11-11.md`.
- **Affiliation:** the comparison stays implemented with zero score influence. This is not an instructor approval or waiver.
- **LLM:** the Bedrock adapter stays unconfigured, with none-unavailable as the default. The LLM-path evaluated count is reported as zero and its metrics as undefined (neither zero nor perfect).
- **Annotations:** 303 AI-assisted annotations, explicitly reviewed and approved by Logan Loch. Limitations: batch approval, a single reviewer, and exposure to the sampling design.
- **Authorized steps, in order:**
  1. a new p0r12 freeze and one EXPOSED-SET re-evaluation;
  2. one narrow errata round, E1-E6;
  3. package preparation;
  4. ratification (human-gate.md);
  5. application by the human;
  6. repository validation and assembly of these records.
