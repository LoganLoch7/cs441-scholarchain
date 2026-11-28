# Phase 6 - Prompt (work order)

Assembled by the main orchestrator session for the human architect's review. The course work order below is verbatim. The corrective authorizations are quoted verbatim from the orchestrator's contemporaneous records, which are named with each quotation.

Evidence directory (outside the repository): `D` = `/home/logan/scholarchain-recovery/p6-2026-11-11-wiEM73lD/work/accept/phase06-drafts-20261124-fresh`.

## 1. Exact course work order (verbatim)
Source: course README `/home/logan/scholarchain-evidence/p3-final-2026-11-08/course/README.md` (SHA256 6a0eddad...2695), lines 1249-1349. The README's 2026-11-25 deadline is superseded by the instructor's announcement of 2026-11-30 20:00 CST (COURSE-UPDATE-20261124.md). The work order and gate are unchanged.

## Phase 6: build the temporal coauthorship graph and run Spark analytics

Purpose:

Convert resolved publication and researcher records into a temporal weighted collaboration graph and compute the measures required by the three research questions.

Why:

MapReduce prepares records and pair candidates. The main research problem, however, requires iterative graph algorithms, repeated aggregations, community computation, path analysis, and temporal comparison. Those operations are better suited to Spark's distributed execution model.

Use this work order:

```text
Use the spark-engineer agent to implement the ScholarChain Spark collaboration-analysis pipeline.

Required jobs:

1. Canonical researcher and authorship builder
- Read accepted researcher and work entity links plus Hadoop author-paper outputs.
- Construct canonical Researcher, Work, AUTHORED, Topic, Institution, and Venue tables.
- Preserve unresolved author mentions without forcing a merge.
- Validate that every canonical authorship edge points to existing nodes.

2. Temporal weighted coauthorship graph builder
- Map Hadoop pair candidates onto canonical researcher IDs.
- Drop self-pairs created by identity resolution.
- Canonicalize pair order so each logical undirected pair has one identity.
- Aggregate duplicate pairs.
- Store jointPublicationCount, firstCollaborationYear, lastCollaborationYear, and supporting work IDs or a stable pointer to them.
- Support configurable year windows.

3. Researcher collaboration breadth and team-size statistics
For each researcher and time window compute:
- publicationCount P_r
- distinctCoauthorCount C_r
- totalCoauthorOccurrences T_r
- averageCoauthorsPerPaper A_r
- maximumCoauthorsOnOnePaper M_r
- weightedDegree W_r
- the work IDs responsible for M_r
Keep every component visible. Do not replace these measures with one opaque collaboration score.

4. Connected components
- Compute connected components of the researcher coauthorship graph.
- Store component ID and component size.
- Report the fraction of researchers in the largest component and the number of singleton researchers when applicable.

5. Researcher connectivity and path support
- Provide a scalable method for shortest paths between selected researcher pairs.
- Materialize or cache bounded path evidence for benchmark queries.
- Where feasible, estimate component-level average path length or effective diameter using sampling or another documented scalable method.
- Never compute all-pairs shortest paths by collecting the graph on the driver.

6. Collaboration communities
- Compute a documented community method appropriate to the selected Spark stack, such as label propagation or another justified algorithm.
- Store community membership, community size, and cross-community edges.

7. Bridge analysis
- Compute at least one documented bridge measure such as exact or approximate betweenness centrality, cross-community degree, or participation coefficient.
- Record algorithm parameters and approximation strategy when exact computation is impractical.
- Report the number of distinct communities directly connected by each selected researcher when derivable.

8. K-core or equivalent dense-subgraph measure
- Compute coreness or a justified alternative that captures whether a researcher is embedded in a dense collaboration structure.
- Test against small hand-checkable graphs.

9. Temporal collaboration analysis
- Recompute selected metrics over configured time windows or yearly snapshots.
- Measure changes in distinct coauthors, team sizes, component membership, community membership, and bridge behavior.
- Do not compare windows with incompatible inclusion rules without stating the limitation.

10. Semantic-context preparation
- Produce researcher-profile summaries, community summaries, collaboration-path summaries, and selected paper or topic summaries for later embedding.
- Summaries must be generated from computed data and source records, not invented metrics.

11. Export
- Write partitioned Parquet node, edge, metric, community, component, path-evidence, and semantic-summary tables.
- Produce load manifests for Neptune, DynamoDB, S3 Vectors, and ordinary S3.

Operational requirements:
- Explain partitioning and shuffle boundaries.
- Avoid collecting the full graph on the driver.
- Configure checkpointing where iterative algorithms require it.
- Emit counts and invariant failures.
- Make every run reproducible from a run manifest.

Run sbt check, a local or small-cluster Spark integration test, and a bounded EMR Spark run.
Report stage DAGs, partition counts, shuffle metrics, graph counts, component counts, community counts, metric distributions, path-test results, temporal windows, rejected integrity violations, and output paths.
```

Gate:

- Spark performs real distributed transformations and graph analytics.
- No complete graph is collected to the driver.
- Distinct coauthor counts and pair weights pass small known-graph tests.
- Connected components, community assignment behavior, path queries, and k-core or equivalent tests are demonstrated on hand-checkable fixtures.
- Every bridge measure is defined and its limitations are stated.
- Time windows are explicit in outputs.
- Partition and shuffle behavior are documented.
- Code review returns APPROVE.

## 2. Corrective-phase framing (disclosed)
- This Phase 6 is a documented corrective phase.
- The implementation was first produced in one prolonged provisional session (2026-11-11 onward), ending at the provisional checkpoint M17R `59df25f0dbfda9a2bbf806f2542237c5f3c5fd93`. That session is disclosed. It is not presented as a series of fresh per-phase sessions.
- A fresh session (2026-11-24) began prospective review of M17R. Its opening prompt and full instructions are preserved verbatim in `D/00-session-start-record.md` and `D/01-first-prompt-full-instructions.txt` (SHA256 f17cb25d753a7bd9f7179e5686cc282bf770d4d0d18f8ab16b37f2ede5227f36).
- The review found gaps. The human then authorized two repair loops: repair-01.md and repair-02.md.

## 3. Corrective work order: repair-01 (human authorization, verbatim; record `D/41-human-authorization-repair-01.md`, recorded 2026-11-24T19:45:42-06:00)
```
I approve repair-01 as corrective implementation scope only—not Phase 6 acceptance. Record this authorization separately from the final human acceptance gate.

1. Fix the required jobs 4, 9, 10 and 11, the provenance defects, documentation/report gaps and infrastructure cost-control tests. Do not waive course requirements merely to advance the phase number. Disclose the included Phase 4/5 corrections and Phase 6 infrastructure support; this does not accept later phases.

2. Use a new writable clone of M17R in a scratch location permitted by the existing hooks. Preserve the accepted repository, pinned review checkout, checkpoints and historical evidence. Prepare the checked setup command for me if required. Maintain artifact ownership inside scratch and route through the orchestrator. Do not import all of M26 or remove legacy v1 contracts merely for cleanup.

3. For job 11, consult storage-engineer before domain-engineer and spark-engineer implement the contracts. The manifests must provide meaningful, validated handoff information derived from actual exports: paths, formats, schemas/columns, identifiers, provenance, integrity bindings and explicit remaining conversion requirements. Four destination labels are insufficient. Actual storage loading belongs to Phase 7; do not claim unverified data is load-ready. Consumer mappings may overlap rather than form a disjoint partition.

4. Require bounded Phase 4/5 comparisons on identical verified inputs. Explain intentional changes and discrepancies; do not claim universal equivalence. Repair dataset acquisition records from actual evidence. "35 tables unchanged" applies only to the isolated descriptor addition—not the combined analytics repair. Compare unaffected outputs and test the deliberately changed outputs separately.

5. Author and review credential-free infrastructure tests using fake AWS, but keep execution of the human-only scripts human-run. Give me one bounded command when ready. Do not change hooks or permissions, or route around a denial through another tool or wrapper.

6. I authorize focused local regression tests during repairs, bounded local baseline comparisons, a multi-window integration run, and one bounded full sbt check on the integrated final candidate. Use the shared heavy-job lock and existing reviewed limits. No automatic full-suite reruns after failure. Obtain cumulative independent review before proposing acceptance.

7. No new cloud work, deployment, adoption, commit or push is authorized. Keep J2 as historical M17R evidence. Once the final changes are known, assess which evidence remains applicable and identify any separately authorized bounded EMR run needed for the changed behavior.

Proceed with authorized owner work without repeated routine permission questions. Stop and report an enforced denial or unresolved ownership issue. Keep final acceptance fields unfilled and return the corrected requirements map, observed validation results, remaining gaps and cumulative reviewer verdict.
```

## 4. Corrective work order: repair-02 (human authorization, verbatim apart from typographic apostrophes written as plain ones; record `D/110-repair02-communityid-candidate.md`, 2026-11-27)
```
Proceed with the narrow communityId alias repair and focused regression in a new isolated candidate, followed by independent code review. Preserve the frozen candidate, jar, archive and all previous evidence.

The regression must exercise shared community/checkpointed-membership lineage through BOTH communityProfiles joins and materialize the output. Check exact profile contents, counts, top-member ordering and eligibility exclusions. An internal attribute-ID assertion may supplement this, but does not establish output correctness or reproduce the EMR failure by itself.

I also approve preparing a bounded local test using the official matching EMR Serverless image. Verify its exact image digest, Spark version and relevant extensions. Give me one reviewed, hash-checked command for any human-only pull/run. Keep credentials out of the container, use local inputs, bound resources and runtime, and preserve logs.

Try the failing case with the original and corrected code. If the original does not reproduce locally, record that explicitly. Validate the corrected four-window outputs against the existing reference and CI1, allowing only the documented provenance differences.

Do the focused checks first, then the required full check once the candidate is stable. Keep heavy jobs sequential and do not automatically rerun failures. Back up the new candidate and record its new tree and jar hashes.

Please word J4b's progress precisely: it reached summary construction and passed the earlier stall point; it did not complete export or prove J3's underlying cause.

No additional paid EMR attempt is authorized. Phase 6 acceptance remains pending. Continue the local work and return the reviewed command and remaining acceptance gaps.
```

## 5. Later human instructions
The EMR run authorizations (J3, J4, J4b, J5), the candidate selection and the acceptance decision are separate human statements. They are recorded verbatim in `D/94`, `D/105`, `D/106`, `D/117`, `D/120` and `D/100`, and are summarized in human-gate.md.
