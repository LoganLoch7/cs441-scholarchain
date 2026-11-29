# Phase 7 original work order and initial authorization

This record preserves the original human messages and the full prompt incorporated by reference. Section labels are editorial; the source contents below are unchanged apart from LF line endings. Pasted-content transport tags are retained where present in the original messages. Later decisions and deviations are recorded separately.

## Opening human message — 2026-11-28T08:43:18Z

Source session: 48815d9f-8b8c-404c-a2c0-329a6949568f; message: 2a6b51b9-1718-4371-b155-8a59f7e37015.



<pasted_content id="a106">
This is our fresh ScholarChain Phase 7 session.

Read and follow the complete “The prompt” section in:
/home/logan/scholarchain-recovery/p6-2026-11-11-wiEM73lD/work/accept/phase06-drafts-20261124-fresh/122-phase7-session-prompt.md

Phase 6 is accepted with recorded deviations:
- Accepted commit: bd25f882061f0074e36be32d510aedd79d61bb6b
- Current main and record commit: 75fccfd767d666ee04f35c86dded4b2afa9edf29

Read the project instructions, ownership rules, Phase 6 gate records, Phase 7 handoff and quoted course work order. Perform the initial read-only verification and requirements assessment described in that prompt.

One clarification: statements about missing storage implementations, infrastructure or embeddings concern the accepted code and selected Phase 6 export. Earlier provisional operational work also exists.

For the assessment, inspect the provisional storage implementation and tests at:
/home/logan/scholarchain-recovery/p6-2026-11-11-wiEM73lD/work/cand/m26-ckpt/modules/storage

That checkpoint is 42152742253809fcee1b5a93094155ff4851e614. Treat it as unaccepted reference. Identify what can be reused, adapted or rejected against the accepted Phase 6 contracts and selected J5 export. Do not merge the provisional history wholesale.

Return a concise requirements map and implementation plan with named owners, necessary core/build dependencies, tests and concrete decisions needed from me. Prefer reviewed reuse over rebuilding. Keep this first assessment read-only; no cloud operations, repository changes, commits or push.

Keep Phase 7 focused on storage and its required dependencies. Preserve Phase 6’s recorded acceptance and historical evidence.
</pasted_content id="a106">


## Incorporated prompt — exact “The prompt” block

Source: /home/logan/scholarchain-recovery/p6-2026-11-11-wiEM73lD/work/accept/phase06-drafts-20261124-fresh/122-phase7-session-prompt.md
Source file SHA-256: b6906601273ed22bee05b466e9939f18154d509b853c4a616adf44ea9962613c.

This is a fresh session for ScholarChain Phase 7 (storage adapters and loading). You are the orchestrator (main session). Follow CLAUDE.md and docs/agents.md exactly. Hooks are law: if a hook or permission rule blocks an action, stop and report it; never work around it or re-issue a blocked command in another form.

PHASE 7 IS STORAGE ONLY. Do not do Spark, core-contract, Hadoop, entity-resolution, embedding (Phase 8), RAG or service work in this phase. If a change outside modules/storage/** appears necessary (for example a core port), stop and report it with the owning agent; do not make it.

1. ACCEPTED STATE (verify read-only before anything else, and stop if any item differs)
- Repository /home/logan/projects/cs441-scholarchain, branch main, clean.
- HEAD = origin/main = 75fccfd767d666ee04f35c86dded4b2afa9edf29 (docs(agent-runs): record accepted phase 6 commit).
- Accepted Phase 6 commit = HEAD^ = bd25f882061f0074e36be32d510aedd79d61bb6b; docs/agent-runs/phase-06/commit.txt contains that hash.
- Read docs/agent-runs/phase-06/ (human-gate.md, agent-report.md, test-report.md, review-report.md, repair-01.md, repair-02.md) and docs/agent-runs/README.md. Phase 6 was accepted WITH RECORDED DEVIATIONS on 2026-11-28; do not reopen it.
- Out-of-repository Phase 6 records (read-only; never modify): /home/logan/scholarchain-recovery/p6-2026-11-11-wiEM73lD/work/accept/phase06-drafts-20261124-fresh/ , especially 102-phase7-handoff.md (what Phase 6 hands over, the per-store requirements N1-N12, D1-D6, V1-V6, S1-S4, the known limitations) and 100-final-decision-packet.md.

2. PHASE 7 INPUT (chosen by the human on 2026-11-28; read-only; never modify, move or re-seal)
- The validated J5 archived export: Spark run run-6cb0853e-508d-4cc9-bb41-bd4c56c1356b.
- Local durable copy: /home/logan/scholarchain-evidence/p6-emr-job5-archive-20261128T074131Z/s3/outputs/p6emr-20261128T071305Z-01a91ef4/
  - export-manifest.json, sha256 059f0c5523d73a4ab2648f6861cdf852874497fce0f0ccd2c070bf42776c9350 (verify it)
  - run_id=run-6cb0853e-508d-4cc9-bb41-bd4c56c1356b/ (38 tables, 81 data files, 1 checksum file)
  - consumer-handoff/{neptune,dynamodb,s3-vectors,s3-analytics}.json : the four existing descriptors, accepted by the human now that the adopted source identity is proven. Do not regenerate them.
  - _manifest/, _metrics/, run-summary.json
- The archive's SHA256SUMS digest is deba1faf62f6ce116a215c287d3fc746898b648bf5cc31375855f3986ea387e8. Verify the archive before relying on it.
- Preserve its provenance: it is a SCRATCH CANDIDATE (spark.scratchCandidate = true), data scope REAL_SAMPLE, four windows (2021-2023, 2021, 2022, 2023). Its recorded S3 URIs point to a bucket prefix that expires by lifecycle; the local archive is the durable copy. The descriptors' statuses are DESCRIBED / NOT_LOADED / NOT_CONVERTED / UNVERIFIED: nothing is loaded or load-ready. Topic tables are empty. Never describe this export as production data or as loaded.

3. COURSE WORK ORDER FOR PHASE 7 (verbatim; course README lines 1350-1433, sha256 6a0eddaddbb91435198ec868699ca99aec22ae8ee5ff515b6f7b34f18e362695 at /home/logan/scholarchain-evidence/p3-final-2026-11-08/course/README.md)

## Phase 7: implement storage adapters and loading

Purpose:

Load each collaboration data product into the AWS store designed for its access pattern.

Why:

A graph database, an operational key-value database, an object store, and a vector index are not interchangeable products with different logos. Each store should have a narrow, defensible role.

Use this work order:

```text
Use the storage-engineer agent to implement ports, adapters, loaders, and contract tests for the ScholarChain storage layer.

Required adapters:

1. Ordinary S3
- Raw, curated, graph, semantic-context, reports, and logs prefixes.
- Versioned object keys and run manifests.
- Content hashes and source references.

2. Neptune
- Bulk loader manifests for Researcher, Work, Venue, Institution, Topic, and selected context nodes.
- Load AUTHORED, COAUTHORED_WITH, PUBLISHED_IN, AFFILIATED_WITH, HAS_TOPIC, RESOLVES_TO, DERIVED_FROM, and SUPPORTED_BY relationships as required by the implemented graph model.
- Store coauthor-edge properties including jointPublicationCount, firstCollaborationYear, lastCollaborationYear, selected time window, and evidence pointer.
- Store researcher collaboration metrics needed for bounded runtime lookup when appropriate.
- Use idempotent identifiers and parameterized openCypher queries.
- Give runtime services read-only graph credentials.

3. DynamoDB
- RunLedger table.
- EntityLinkCache table.
- QuerySession table.
- EvidenceBundle table.
- ArtifactRegistry table.
- Optional ResearcherMetricCache table when justified by access patterns.
- Explicit partition and sort keys.
- Conditional writes for idempotency.
- TTL only where data is genuinely disposable.

4. S3 Vectors
- Create and query vector-bucket and index abstractions.
- Store embeddings with stable vector keys and compact filterable metadata.
- Store long text or generated profiles in ordinary S3 and keep only references in vector metadata.
- Support metadata filters for researcher, year window, source, topic, institution, community, and document type when permitted by service limits.
- Batch writes, retry transient failures, and record rejected vectors.

5. Optional OpenSearch
- Only when the team implements hybrid lexical and vector retrieval or a measured hot tier.
- Define synchronization from durable S3 and S3 Vectors data.
- Do not make OpenSearch an undocumented second source of truth.

Required vector indexes:
- researcher-profile-v1
- collaboration-community-v1
- paper-abstract-v1
- collaboration-path-v1
- topic-institution-summary-v1

Required tests:
- Serialization and deserialization.
- Idempotent reload.
- Missing and malformed metadata.
- Duplicate vector keys.
- Neptune coauthor-edge endpoint and evidence validation.
- DynamoDB conditional-write behavior.
- Local fakes or test containers where possible.
- Bounded AWS integration tests behind an explicit profile.

Run sbt check and the bounded storage integration suite.
Report schemas, keys, indexes, metadata fields, batch sizes, retry policy, idempotency strategy, service limits captured from current documentation, and cleanup procedures.
```

Gate:

- Long text is not stuffed into vector metadata.
- Neptune graph identifiers match Spark output identifiers.
- COAUTHORED_WITH edges can be traced to supporting work evidence.
- DynamoDB keys support stated access patterns.
- Loaders are idempotent.
- AWS integration tests are bounded and separately enabled.
- The reviewer approves schema and failure-handling behavior.

4. STANDING CONSTRAINTS FOR THIS SESSION
- NO cloud operation is authorized: no AWS call that creates, changes or deletes anything, no terraform apply, no deployment, no load into any AWS store, no spending. Read-only AWS inspection and any bounded AWS integration test each need my explicit, separate approval, with a concrete command and a cost estimate first. Present costs as estimates, never as caps.
- No Terraform exists for Neptune, DynamoDB or S3 Vectors (infra/terraform covers EMR Serverless, S3 and IAM only). Authoring it is infra-engineer work under a separate decision of mine; do not start it unless I ask.
- modules/storage currently has no source files. storage-engineer owns modules/storage/** only and depends on core only. Any new or changed core port or contract is domain-engineer work: stop and report it with the exact need; do not change modules/core in this phase without my decision.
- Embeddings do not exist yet (Phase 8). Phase 7 may build the S3 Vectors abstractions, keys, metadata rules and tests with fakes; it must not invent embeddings or claim vectors are populated.
- sbt check is the definition of done. Heavy jobs run one at a time; no automatic rerun after a failure. The final submission's clean-checkout "sbt clean check" is still required later and is not replaced by anything here.
- Service facts (limits, bulk-loader formats, import behaviour, metadata limits) must come from current AWS documentation and be cited; mark anything unverified as UNVERIFIED. Several items in 102-phase7-handoff.md are marked UNVERIFIED on purpose.
- docs/agent-runs/** is human-owned. Do not write there; prepare gate records outside the repository for my review, as Phase 6 did.
- No commit, push, adoption or phase acceptance without my explicit instruction. Keep every acceptance field blank.
- Record process deviations as deviations. Do not describe them as authorized.
- Course deadline: 2026-11-30 20:00 CST.

5. FIRST TASK (read-only; then stop)
a. Verify section 1 and section 2 read-only and report the results with the exact values you observed.
b. Read 102-phase7-handoff.md and the four descriptors. Have storage-engineer inspect, read-only, the export's schemas and the existing core contracts and ports that storage would implement.
c. Return a requirements map: each line of the course work order and each gate item, against (i) what the Phase 6 export and descriptors provide, (ii) what must be built in modules/storage, (iii) what needs a core port or contract that does not exist (route to domain-engineer; my decision), (iv) what needs infrastructure or cloud access (my decision), and (v) what cannot be met in Phase 7 as scoped (for example relationships not exported as edge tables, embeddings, empty topic tables), stated plainly.
d. Propose a bounded implementation plan in owner-sized steps with the tests for each, the local-fake strategy, and the smallest set of separately approved AWS integration tests, with estimates.
e. Then STOP and wait for my decisions. Make no file change in the repository before I approve the plan.

## Human implementation authorization — 2026-11-28T08:56:23Z

Source session: 48815d9f-8b8c-404c-a2c0-329a6949568f; message: 7622ea4a-83b5-4e07-9d84-3234a4483b7e.



<pasted_content id="a106">
I approve the bounded local Phase 7 implementation with the decisions below. This authorizes the named owners’ necessary source changes, local tests and documentation. Phase 6 remains accepted with its recorded deviations; preserve its records, frozen candidates and J5 archive unchanged.

1. Parquet bridge: choose Option A. Author a narrow, additive local converter through spark-engineer as a documented Phase 7 dependency. Read the selected J5 export; do not recompute the Spark analysis or run EMR. Produce a fresh versioned JSONL artifact and manifest with source hashes, run IDs, schema information and verification of rows/content. Preserve IDs, windows, nulls, types and provenance. Inspect compatibility carefully: the provisional converter uses helpers absent from accepted Export.scala and a six-table contract. Adapt its useful validation machinery; do not copy old Spark/core files wholesale.

2. Core and build: authorize domain-engineer’s minimum additive ports, records, configuration and shared AWS support needed by Phase 7, including the HTTP/signing/credential functionality identified in the assessment. This explicitly authorizes local implementation of that security-sensitive addition, subject to independent review before acceptance. Use fake credentials and transports in local tests. Review endpoint restrictions, token-file behavior and secret-safe diagnostics. Build-engineer owns dependency and test-profile changes. Keep storage dependent only on core.

3. Storage reuse: selectively adapt the provisional implementation and retain useful tests. “Reusable” is not “approved unchanged.” Include independent review of serialization, AWS request formats, retries, failure handling and idempotency.

4. Neptune: implement tested bulk-loader CSV and manifests, with parameterized openCypher reads. Preserve the existing per-window coauthor edge IDs, canonical researcher pairs, window keys and support references; do not fold windows. Derive PUBLISHED_IN and support relationships only from verified source records, with deterministic IDs and validated endpoints. Investigate the source coverage for RESOLVES_TO and DERIVED_FROM; report any remaining gap against the course’s “as required by the implemented graph model” wording. Do not fabricate missing vertices or silently waive requirements.

5. DynamoDB: include all five required operational stores—RunLedger, EntityLinkCache, QuerySession, EvidenceBundle and ArtifactRegistry. Define minimal persistence contracts now; service endpoints remain later work. Include the descriptor’s metrics and memberships using a justified ResearcherMetricCache design. Specify keys, conditional writes, size handling and TTL only for genuinely disposable data.

6. Vectors: implement the five required index abstractions, metadata rules, text references, batching, retries and rejected-vector records. Use clearly labelled synthetic vectors for tests; real embedding generation remains Phase 8. Correct the assessment: J5 contains community/membership and institution data. Determine which metadata mappings are supported by real source fields. Empty topic data and missing institution-summary documents remain explicit limitations. Keep long text in ordinary S3.

7. OpenSearch: out of scope because it is optional.

8. Infrastructure: authorize infra-engineer to prepare offline Terraform changes and separately enabled bounded integration tests, using the provisional infrastructure and retained-resource records as references. Prepare a concrete resource, test, cost and cleanup proposal before requesting cloud execution. No AWS calls, real credential access, Terraform apply, cloud loading, deployment or spending are authorized here. Do not mark cross-store integration evidence satisfied by an S3-only test.

9. Documentation: proceed with read-only official AWS documentation research now. Verify current formats, limits and index modes; cite sources and distinguish estimates from measured costs.

Proceed with owner-routed work now. Keep durable backups of changes and evidence, particularly before heavy tests. Run focused tests during development, then review the integrated candidate and run the Phase 7 sbt check and local bounded integration suite, with heavy jobs sequential. Report failures and the proposed correction before another full-check run.

Prepare Phase 7 gate drafts outside the repository. No commit, push or ratification is authorized yet. Ask again only for a concrete unresolved decision or action outside this scope; continue independent authorized work while waiting.
</pasted_content id="a106">

