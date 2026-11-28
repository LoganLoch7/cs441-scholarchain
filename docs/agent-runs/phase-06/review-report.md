# Phase 6 - Review report (code-reviewer)

Assembled by the main orchestrator session from the code-reviewer's reports as returned. The reviewer is read-only and wrote no files. **A reviewer verdict is not human acceptance.** The reviewer cannot run git or compute hashes; those facts were checked by the orchestrator, as cited in the records.

Evidence directory: `D` = `/home/logan/scholarchain-recovery/p6-2026-11-11-wiEM73lD/work/accept/phase06-drafts-20261124-fresh`.

## Verdicts
| Review | Scope | Verdict | Record |
|---|---|---|---|
| Initial reviews of M17R (seven ownership groups, then their composition against the gate) | 4a9bcc3 → 59df25f0 | Gaps found: jobs 4, 9, 10 and 11, provenance, documentation. They led to repair-01 | `D/10`-`D/13`, `D/40` |
| Cumulative review | 4a9bcc3 → repair-01 final (interim-09) | **APPROVE WITH MINORS**, 0 blocking. Ownership PASS; module boundaries PASS; provenance and secrets PASS | `D/78` |
| Repair-02, change 1 (`Summaries.communityProfiles` re-alias + `CommunityProfileLineageSuite`) | repair-01 final → repair-02 | **APPROVE WITH MINORS**, 0 blocking | `D/110` |
| Repair-02, change 2 (`Invariants.edgeEvidence` re-alias + `EdgeEvidenceLineageSuite`) | same | **APPROVE WITH MINORS**, 0 blocking | `D/110` |
| Acceptance records (decision packet, adoption procedure, handoff, gate skeleton) | records only | APPROVE WITH MINORS; findings applied | `D/116` |
| Post-decision consistency review (2026-11-28) | the decision records, these staged gate records, and the adoption commands | Records: APPROVE WITH MINORS. Gate records: APPROVE WITH MINORS. Adoption commands: REQUEST CHANGES (guards that could pass when their own command failed); corrected in revision 2 | `D/121` |

The course gate asks for "Code review returns APPROVE". The human accepted APPROVE WITH MINORS as passing that gate, with the dispositions below recorded explicitly (human-gate.md, D2).

## What the reviewer confirmed for repair-02
- **Output neutrality:** both changes only re-alias a join key (same name, type and values) and move the join inputs into `private[spark]` helpers. Values, schemas, rows and violation reports are unchanged.
- **Regression tests:**
  - built on the real production code paths (`Communities.run`, `Enrichment.edgesV2`);
  - materialize their output;
  - check exact contents, counts, top-member ordering and exclusions.
  - The reviewer re-derived the expected values by hand.
- **Fail-without-fix evidence:** it exists for the column-ID and plan-level tests on no-alias variants. Those runs used earlier revisions of the test files; the final passing run covers the final files.
- **Limit, stated by the reviewer:** Apache Spark does not reproduce the EMR failure, so local tests could not show EMR acceptance. The J5 run did (test-report.md).

## Open minors and their dispositions (accepted by the human as proposed, 2026-11-28; full table in `D/100` §4)
| Item | Plain meaning | Owner | Disposition |
|---|---|---|---|
| CR-1 | A core comment contradicts the shipped k-core comparability rule | domain-engineer | Keep the code's semantics; fix the comment in the next core change (D4 = A) |
| CR-2 | One Spark test exempts two structure tables without a compensating assertion | spark-engineer | Accept as disclosed; one-assertion follow-up |
| CR-3 | `infra/terraform/README.md:106` calls a settled ruling "open" | infra-engineer | Fix in the next infra change |
| CR-4 | An intermediate working tree was never captured | - | Lowered to a note; residual disclosed |
| CR-5 | The descriptor step's run id is not in the run summary | spark-engineer | Accept; record it when descriptors are next regenerated |
| CR-6 and PathLineage minors 2-4 | A now-trivial assertion and small test redundancies | test-engineer | Remove at the next test change |
| CR-7 | An opt-in suite skipped in `sbt check` was cited as evidence | orchestrator | Done (corrected) |
| core/spark minor 9 | The reconciliation join is by mentionId only | spark-engineer | Accept as disclosed |
| build/infra minor 9 | AWS scripts lack per-call timeouts | infra-engineer | Accept as disclosed |
| hadoop m3 | Symlinked inputs are counted twice by a local check | hadoop-engineer | Accept as disclosed |
| **hadoop m6** | **The git probe's `git status` can execute repository filter drivers** | hadoop-engineer | **Explicitly accepted by the human** |
| ER SPEC citations | Wrong section cross-references (documentation) | entity-resolution-engineer | Accept as disclosed |
| Repair-02: degree-0 member | No test for a profiled member with no internal edge (code path untouched) | spark-engineer | Add at the next Spark test change |
| Repair-02: plan-check scope | One plan-level test covers one of two joins; the column-ID test covers both | spark-engineer | Accept as disclosed |
| Repair-02: test seams | Three `private[spark]` helpers exist so tests can inspect join inputs | spark-engineer | Accept as disclosed |
| Other EMR-only join rejections | None found by audit and review; the EMR rule is not understood; the whole-pipeline sweep was not run | spark-engineer | Accept as disclosed |
| J5 comparison wrapper | The launched packet's wrapper lost a timestamp; the comparisons ran through a corrected standalone copy | infra-engineer | Accepted with its correction; fix in any future packet |

## Reviews of the EMR packets and commands (not source code; for the record)
- **J3, J4, J4b and J5 packets:** each was reviewed before release. Verdicts and findings are in `D/93`, `D/105`, `D/106` and `D/117`.
- **J5:**
  - preflight path: APPROVE;
  - rest of the packet: APPROVE WITH MINORS after draft 02;
  - offline fixture harness: APPROVE WITH MINORS.
- **Defects that review did not catch:**
  - J4's unsupported Spark override, which EMR rejected at StartJobRun;
  - the J5 comparison wrapper's timestamp capture, in shell that no test executed.
  - Both are disclosed in human-gate.md.
