# Phase 2 - Human gate (local build bootstrap)

- **Decided by:** Logan Loch, human architect
- **Ratification date:** 2026-11-07
- **Recorded by:** the main orchestrator session, at the human architect's request. This record restates decisions the human already made; it adds none.

## Ratification
The human architect ratified the Phase 2 rev3 rev2 nine-file candidate for the **local build bootstrap only**, with these exact files and SHA-256 values:

| Path | Owner | SHA-256 |
|---|---|---|
| build.sbt | build-engineer | 4d9e84bea757a7542316259c5c6d5267a020573628f2151bccc6aaa8104bc9c3 |
| .scalafmt.conf | build-engineer | 906ef56829e92e5f5c2b1eb20b6b23ea3dcd2dca6373d62c9abea906df864c44 |
| .gitignore | build-engineer | b39f01ad98a2a107ed408b810167484b75cf36b6495d5c68274f893a248a1dae |
| project/build.properties | build-engineer | 2aa36619b308c66c61f629a6fc3d69d03e46ee3a334933819dc6e59adc0e1479 |
| project/plugins.sbt | build-engineer | ef46b53e7e63108f2dfe1ed64b35cdf21446ea90430a26879495d90817dae24d |
| project/ledger-shared.sbt | build-engineer | 2b1cdab268b7cb0bd07a27612dd4778688fd5dfb45cbe6c926eabb976133529f |
| project/ScholarchainBuild.scala | build-engineer | ccbce2d25ea9385c886e22be885cbef6142eb8567a44c98371985b6df9333356 |
| project/project/Ledger.scala | build-engineer | 41d0969910a1ea09f5e83573926ec7d8bbc89e905a001d490775b2119f163cf0 |
| dependency-ledger/versions.properties | dependency-updater | 87de629e2e01c2ee4d0a678afa0c27fc6ecdf8c75312cb8741201fd323255823 |

**Marker generator.** The human explicitly ratified the `check` alias and the `markTestRun` implementation as the legitimate generator of `.claude/.last-test-run`. This covers the gate ordering, the final fresh ledger read before the write, and the marker-path checks.

**Also approved, as implemented in this candidate:**
- the dependency pins;
- the project IDs (core, hadoop, entityResolution, sparkAnalytics, storage, rag, services; aggregate-only root);
- the seven-module graph;
- build-files-only `fmt`;
- disabled Docker publishing.

**Reporting rule:** a successful run with no application sources or tests is reported as "PASS — bootstrap only, 0 module sources, 0 tests". It is not application validation.

## State at this gate
- No application sources or tests exist in the repository (`find modules -name '*.scala' -o -name '*.java'` finds nothing). The only repository runs are bootstrap checks.
- No deployment, image build or image-runtime validation occurred. The runtime image digest (`eclipse-temurin:17.0.21_9-jre-noble`, linux/amd64 manifest `sha256:fb0da400…59f8`) is verified from registry metadata only.
- **Accepted limitations** (human ratification):
  - the formatter-scope regex depends on the repository path (a repository under a `modules` or `src` directory would format build files as Scala 3);
  - the remaining evidence gaps from the reviews, including no positive scala212-dialect test and the marker check-to-write window, which is narrowed but not eliminated.
- **Unresolved, not approved:** deployment-specific assembly policy, cluster logging, Docker runtime compatibility, and deployment target selection.
- **O2** (approved deployment environments) and **O6** (MCP version pinning) remain OPEN and fail-closed.
- **Advisory decisions R1-R7 remain OPEN** (see review-report.md). The advisory review is complete within its declared coverage. No vulnerability is remediated. The broader advisory decisions R1–R7 remain open; the limited local toolchain execution authorization is recorded below.
- **Probe 10 authorization was narrow.** The human authorized the ratified sbt toolchain only for probe 10 and the final restoration check: local build validation, no module application sources or tests, no untrusted input, the existing isolated caches. It acknowledged the unresolved tooling advisories. It does **not** grant blanket approval for future use of the affected toolchain, or for Spark/Hadoop execution, tests, deployment, scanner installation or dependency overrides.

## Commit
- Accepted bootstrap commit: `46e91f789cbd7cf257090cc48057cbccb8444138`.

## Durable evidence
- Directory: `/home/logan/scholarchain-evidence/p2-bootstrap-closeout-qhr9xCOi`
- Archive: `phase2-bootstrap-evidence.tar.gz`
- SHA-256 (from `SHA256SUMS`, verified against the archive with `sha256sum -c`): `371135097082c832c9efa410414aa0cc5ddb8f937ef9f26e2afacbf77a609209`
- The archive captures the pre-commit closeout evidence. It does not contain this later commit-pointer update.
