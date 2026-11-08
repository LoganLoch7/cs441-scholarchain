# Phase 3 - Human work orders and rulings (contracts, configuration, datasets)

- **Phase:** Phase 3 (core contracts, configuration, dataset manifest) plus the accepted Phase 2 build follow-ups
- **Decided by:** Logan Loch, human architect
- **Assembled by:** the main orchestrator session, at the human architect's explicit request (2026-11-08), without subagents
- **Content:** the human's instructions as given in the session. Text marked **EXACT** is quoted verbatim. Text marked **SUMMARY** is the orchestrator's condensed record of a longer message. Nothing here is invented; omitted text is listed at the end.

## Starting point
- HEAD and `origin/main`: `a110f8079353c3041837c54b5d12b14b5daf4e52` (Phase 2 bootstrap accepted; clean tree).
- Authoritative course source named by the human: `https://github.com/0x1DOCD00D/ScholarChain/blob/main/README.md`, read at commit `a139f4a5bbd1a4b434bc017454526fd2482836a4` (committed 2026-09-14T22:45:00Z), retrieved 2026-11-07T20:16Z, local copy SHA-256 `6a0eddaddbb91435198ec868699ca99aec22ae8ee5ff515b6f7b34f18e362695`.

## 1. Milestone start: read-only core design (SUMMARY, 2026-11-07)
Restore context from committed evidence; use one fresh project domain-engineer for a read-only design pass (no repository writes, no sbt); propose a small first core slice; separate requirements from design choices; identify the execution decision needed before core tests. No scans, builds or network services. Stop after the plan.

## 2. Revise against the course assignment (SUMMARY, 2026-11-07)
Read the course README Phase 2/3 sections and dataset requirements. Corrections:
1. No handwritten JSON parser; one common JSON library, uPickle preferred; no unverified version.
2. Run IDs are timestamp-independent unique identifiers tied to immutable run manifests.
3. DBLP is the required seed; at least three enrichment datasets.
4. Map every Phase 3 record, identifier, enum, configuration requirement and validation rule to a deliverable.
5. Do not freeze arbitrary year bounds, size limits, DOI rules or rejection policies as requirements.
6. Keep the ownership split (core: contract types and validation taxonomy; hadoop: rejected-record layouts).
Resume the same domain-engineer; separate read-only dataset-engineer work order; produce a Phase 2 requirements-to-artifacts comparison.

## 3. Coordinated scratch implementation (SUMMARY, 2026-11-07)
- **Execution authorization (EXACT excerpt):** "I authorize the existing ratified toolchain for this bounded implementation and validation, acknowledging the documented unresolved sbt-toolchain findings." Maven Central resolution only for uPickle, Typesafe Config and their dependency closure; public OSV/GHSA lookups by the main session; no Spark/Hadoop jobs or application tests, Docker, AWS, MCP, scanners or deployment; "This is not blanket acceptance of R1–R7."
- **Core rulings:** core owns shared wire types, validation findings, serialization and configuration contracts; entity-resolution owns matching policy; hadoop owns reject layouts; only pure pair helpers in core; `dblp:<native-key>` work identity; never silently rewrite issued researcher IDs (explicit versioned resolution records); UUIDv4 run IDs with immutable manifests; shared config schema under modules/core; raw values preserved alongside normalization and findings; contract tests stay with their owner; tests/** project deferred.
- **Dataset rulings:** DBLP + OpenAlex + Crossref + ORCID (Semantic Scholar, OpenCitations deferred); verify licenses before stating them; no invented snapshot dates; bounded samples (100 records/source, 1 MB/file, 5 MB total); ORCID minimised; synthetic fixtures labelled; compressed downloads and decompression are human-run; strict validation is the final gate. The human relayed an instructor clarification permitting documented bounded enrichment subsets and smaller scale with measurements across dataset sizes (no unconditional million-edge gate).
- **Phase 2 follow-ups:** uPickle/Config wiring; `packageJobs`; `dockerLocal` as real local image building (proposal, not executed); explicit non-root UID; percentage-based JVM memory; remote publish disabled.

## 4. Bounded revision rulings (SUMMARY, 2026-11-08)
- Edit tool explicitly authorized for domain-engineer's blocked secret-key fix and dataset-engineer's blocked manifest-notation fix; build-engineer's negative tests with literal absolute paths; the earlier unauthorized tool switch recorded accurately and not made compliant retroactively.
- Core: `mergePartial` stays as a pure two-record operation rejecting overflow and invalid inputs; threshold ordering stays as a documented structural constraint; RunManifest is the provenance anchor; derived graph elements need stable support references; document and test the unknown-field/version policy.
- Build: add geny 1.1.1 to the ledger (no direct dependency, no overrides); disable automatic intermediate-image pruning; describe agent restrictions accurately.
- Datasets: bounded API subsets accepted; validator distinguishes acquired inputs, not-acquired bulk routes and deployment configuration; no prose scanning; ORCID API paused; native DBLP XML as a human command only; redirect hosts checked before each request; evidence referenced by stable relative paths.
- Prepare a human-run backup under `/home/logan/scholarchain-evidence`, excluding caches.

## 5. ORCID terms and backup refresh (EXACT excerpt, 2026-11-08)
> I have personally reviewed and accept the ORCID Public APIs Terms of Service for this non-commercial ScholarChain course project. I authorize the bounded ORCID sample acquisition described below.

SUMMARY of the rest: at most 10 iDs; public scholarly identifiers, names, work DOIs and affiliations only; no contact data, credentials or full corpus; the human-set acceptance flag must not be impersonated by an agent; main orchestrator authorized to use Write/Edit on the scratch backup script (not to retry the blocked `sed`); verification before destination creation.

## 6. Post-ORCID closeout (SUMMARY, 2026-11-08)
The human reported that the pre-ORCID backup and the ORCID acquisition succeeded (30 requests, all HTTP 200; 10 minimised records). Instructions: verify all 30 raw hashes and the minimisation; complete validator support, manifest entry, provenance, terms record and checksums; code-reviewer reviews the final dataset changes; prepare a final frozen backup under a new destination with a separate inventory for raw ORCID responses. A later message (plan upgrade) asked to resume the interrupted review and fill the backup pins with Write/Edit.

## 7. Acceptance and application (EXACT excerpt, 2026-11-08)
> I accept the frozen Phase 3 candidate and associated Phase 2 build follow-ups described below, with the documented residual limits. Apply this exact candidate through its artifact owners, then validate it in the repository.

SUMMARY of the rest: base `a110f80`; inventory `m150-inventory.sha256` (SHA-256 `9dde34d6fecff4f7fd5de6d501210990e254b54dc5f787448a9ef8184768f146`, 110 files); archive SHA-256 `bec1dddf2963caf91f7ae3b55c60ea04fdbc461793f9f12d22384d5db29ff3ef`; owners apply their own files with individual Write/Edit; preserve modes; no tree copies, `git apply` or hook workarounds; no sbt overlap with writes; authorized repository `sbt check` and dataset validation with the durable evidence roots; residual findings D1-D4, N6-N9, shellcheck NOT RUN and both process incidents preserved; "Accepting the dockerLocal definition does not authorize executing Docker now."

## 8. Human copies (SUMMARY, 2026-11-08)
- The human personally copied `StableIdSuite.scala`, `NormalizeSuite.scala`, `crossref-works-by-dblp-doi.json` and `openalex-works-by-dblp-doi.json` from the durable candidate (cmp-verified) and authorized dataset-engineer to apply the remaining 21 dataset files and 14 individual `chmod 755`.
- The human then personally copied `datasets/scripts/validate_manifest.py` (cmp-verified, mode 755) and ordered re-verification and the authorized validations.

## 9. Evidence closeout order (SUMMARY, 2026-11-08)
The human authorized the main orchestrator (not a subagent) to write the five files under `docs/agent-runs/phase-03/` with specified content, without changing implementation files, creating `commit.txt`, staging, committing or pushing.

## Omitted
The full text of every message above, the intermediate status replies, and the interruption/resume messages (two API usage limits and one plan upgrade) are not reproduced.
