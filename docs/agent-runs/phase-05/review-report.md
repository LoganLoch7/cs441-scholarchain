# Phase 5 - Review report (code-reviewer verdicts)

- **Assembled by:** the main orchestrator session (2026-11-11) from code-reviewer's read-only reports. Reviewer verdicts are not human acceptance.

## Verdict history (summary)
- Phase 5 rounds ER-1..ER-8c on the p0r7 candidate: repeated REQUEST CHANGES with majors resolved by owners (registry, uniqueness, freeze binding, code digest, version semantics, symlink completeness, production loader chain); final APPROVE before the p0r7 checkpoint `b127859`.
- Acceptance clarification at `b127859`: affiliation UNIMPLEMENTED; LLM pipeline implemented, no adapter; library digest incomplete; leakage CONFIRMED absent (code/data flow).
- Candidate 2: REQUEST CHANGES (adapter body bounds; affiliation leak on exact-ID path found by test-engineer and fixed), then APPROVE for p0r10 and the p0r11 correction round (with SPEC wording fixes).
- Recovery candidate p0r12 (`b68059c`): APPROVE for code and tests with four documentation findings, then APPROVE after fixes. Reconstruction integrity: one replay defect found (dropped word in Policy.scala scaladoc) and fixed.
- Closeout at `b68059c108d6e3f96c614717420c1763c1e22bfe`: REQUEST CHANGES with no blocking defect. Leakage PASS (code/data-flow separation only; no claim of historical blindness or independence; the policy was developed by people/agents who saw calibration outcomes and the held-out split was exposed); affiliation PASS on code; no concrete course blockers in code/tooling; errata E1-E6 (wording/provenance).
- Errata R2: APPROVE. E1 (false "no labels exist" run-report statements) RESOLVED; E2 (affiliation invariance scoped to the none-unavailable configuration; a configured LLM can receive raw affiliation text) RESOLVED; E3-E6 RESOLVED; keeping p0r12 correct (descriptor and digests unchanged); follow-up wording notes (a)(b) APPROVE.

## Remaining reviewer-noted residuals
Loader types matched by class name; check-then-read; JDK image, VM options files, CDS, late-attached agents and library-on-library shadowing not covered; stuck adapter worker latency and fatal Thread.start; LLM-path metrics always undefined in evaluation (adapter runs refused); p0r12 conf header comment accurate for values but has no in-file pointer to SPEC 27.12.
