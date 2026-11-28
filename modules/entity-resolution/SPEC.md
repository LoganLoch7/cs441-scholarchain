# er-resolution-v1: ScholarChain entity-resolution specification

- **Status:** PROPOSED. Not ratified. It needs match-policy review (code-reviewer and the human architect).
- **Author / owner:** entity-resolution-engineer (`modules/entity-resolution/**`).
- **Date:** 2026-11-08 (Phase 5, work orders ER-1, ER-2 and ER-3). ER-2 implemented sections 2-12 and 14; section 17 records what the implementation refined. ER-3 (code-review fixes and the p0 revision 2 match-policy items) is section 19; the open work-version decision is section 20; the real run er-run-v2 is section 21. ER-4 (re-review fixes; the relabel of p0 revision 2 as `p0r2`) is section 22; the real run er-run-v3 is section 23. ER-5 (2026-11-09: human rulings H5; code identity `er-code-digest-v2`; threshold set `p0r3` with work-version semantics v1 and the common-name cap; minors m2-m6; the requirement table) is section 24. ER-7 (2026-11-09, second set of human rulings: threshold set `p0r6`, record-level publication-type evidence, code identity `er-code-digest-v3`, adjudicator identity, OpenAlex W and name order, the evaluation checkpoint) is section 25. ER-8 / ER-8b (2026-11-09, third and fourth sets of human rulings: threshold set `p0r7`, duplicate input keys rejected, code identity `er-code-digest-v4` on the forked runtime, provisional rule strings, schemas `er-evaluation-report-v4` / `er-policy-freeze-v4`, record-type and CONFLICT semantics) is section 26. ER-9 (2026-11-09, candidate 2 clone, human rulings: affiliation compatibility, `er-code-digest-v5`, the production model adapter; threshold set `p0r8`) is section 27. The Phase 5 recovery candidate (2026-11-10, work order R1, threshold set `p0r12`) is section 27.11.
- **Builds on:** blocking-v1 and features-v1 (Phase 4 specification, implemented in core `scholarchain.core.blocking`), normalize-v1.
- **Thresholds:** every threshold and weight below is **PROVISIONAL**. Each was set a priori from domain reasoning. None was tuned on any label, because no label exists. Calibration happens only on the calibration split, in ER-2.

Versions defined here:

| Item | Version label | Status |
|---|---|---|
| Resolution policy | `er-resolution-v1` | PROPOSED, IMPLEMENTED (ER-2) |
| Scoring model | `er-score-v1` | PROPOSED, IMPLEMENTED (ER-2) |
| Threshold set | `p0r12` (Phase 5 recovery candidate, section 27.11: a NEW, UNVALIDATED candidate reconstructed after the scratch loss R-1 from the recorded edits of the lost candidate 2, with the p0r11 rules of section 27.10; files `modules/entity-resolution/policy/er-resolution-v1.p0r12.{researcher,work}.conf`; thresholds unchanged; no p0r12 run recorded yet; code identity `er-code-digest-v6`). RETIRED since the recovery (refused in any casing; files byte-identical; no run cites it, and its candidate bytes were lost): `p0r11` (ER-9d, section 27.10: the p0r10 rules with the influence of affiliation on matching decisions disabled (every er-score-v1 affiliation bin contributes 0; a computed comparison is still recorded) and the production adapter's worker threads bounded (`LLM_CAPACITY_EXHAUSTED`); files `modules/entity-resolution/policy/er-resolution-v1.p0r11.{researcher,work}.conf`; thresholds unchanged; no p0r11 run was ever recorded; code identity `er-code-digest-v6`). RETIRED since ER-9d (refused in any casing; files byte-identical; er-run-c2-v3 cites it): `p0r10` (ER-9c, section 27.9: the p0r9 rules with the production adapter bounded; files `modules/entity-resolution/policy/er-resolution-v1.p0r10.{researcher,work}.conf`; thresholds unchanged; recorded run er-run-c2-v3; code identity `er-code-digest-v6`). RETIRED since ER-9c (refused in any casing; files byte-identical; er-run-c2-v2 cites it): `p0r9` (ER-9b, section 27.8: the p0r8 rules with the affiliation feature confined to the PROBABILISTIC path, fixing the p0r8 defect; files `modules/entity-resolution/policy/er-resolution-v1.p0r9.{researcher,work}.conf`; thresholds unchanged; recorded run er-run-c2-v2). RETIRED since ER-9b (refused in any casing; files byte-identical; er-run-c2-v1 cites it, a superseded experiment): `p0r8` (ER-9, section 27.1: p0 revision 8 = the p0r7 rules plus the module-local affiliation feature `er-affiliation-v1`, the selectable production LLM adapter (default adjudicator still `none-unavailable`) and the code identity `er-code-digest-v5`; files `modules/entity-resolution/policy/er-resolution-v1.p0r8.{researcher,work}.conf`; threshold values unchanged from p0; a p0r8 run is recorded, er-run-c2-v1). RETIRED since ER-9 (refused in any casing; its files stay byte-identical; the evaluated checkpoint `b127859` and er-run-v9 to er-run-v11 cite it): `p0r7` (ER-8, section 26.1: p0 revision 7 = the p0r6 rules with the provisional year-and-venue decisions named as provisional in every rule string, duplicate input keys rejected before any keyed map, and the code identity `er-code-digest-v4`; a priori, before any label was used; threshold values unchanged from p0), one config file per kind: `policyVersion` = `er-resolution-v1.p0r7.researcher` / `er-resolution-v1.p0r7.work` (gap G1; files `modules/entity-resolution/policy/er-resolution-v1.p0r7.{researcher,work}.conf`, SHA-256 `63e2476d...2b09` / `ee74a06e...f6a1`); the freeze record names `er-resolution-v1.p0r7`. A p0r7 run is recorded (er-run-v9), so the label `p0r7` is never reused for different behaviour. History, all RETIRED for new runs and refused in any casing by every loader (`KindPolicy.isRetired`; section 24.5, m6): `p0r6` (p0 revision 6, ER-7, section 25.1; files `3df703b6...f4ee` / `27fb48bc...1b85`; cited by er-run-v8), `p0r5` (p0 revision 5, ER-6, section 24.11; files `3133d569...92d3` / `0349097a...7e47`; cited by er-run-v7), `p0r4` (p0 revision 4, ER-5b, section 24.10; files `20211bc1...c61a` / `66d8012b...77a4`; cited by er-run-v6), `p0r3` (p0 revision 3, ER-5; the label of two recorded digests, see 25.1: er-run-v4 with the pre-ER-5b behaviour and the superseded experiment er-run-v5 with the fixed code; there is no single unambiguous historical p0r3 policy), `p0r2` (p0 revision 2, ER-3 weights and rules, relabelled in ER-4; cited by er-run-v3) and `p0` (named revision 1, ER-2, er-run-v1, and revision 2, ER-3, er-run-v2). Their files `er-resolution-v1.{p0,p0r2,p0r3,p0r4,p0r5,p0r6}.*.conf` are kept BYTE-IDENTICAL as the history those runs cite | PROVISIONAL |
| LLM prompt | `er-adjudicate-prompt-v1` (input `er-adjudicate-input-v1`, output `er-adjudicate-output-v1`); since ER-9 a selectable production adapter `bedrock-converse` (Amazon Bedrock Runtime Converse, SigV4, config `er-llm-adapter-config-v1`, section 27.4; never called by tests, which use a fixture transport; real runs keep `none-unavailable`) | IMPLEMENTED with offline test doubles only; real runs: adjudicator `none-unavailable`, implementation identity recorded (section 25.5) |
| Evaluation | code digest `er-code-digest-v5` since ER-9 (section 27.3: libraries = EVERY non-module, non-core runtime classpath root; `er-code-digest-v1` to `-v4` refused); `er-evaluation-report-v4` (ER-8, section 26.5; v1-v3 refused), freeze record `er-policy-freeze-v4` (ER-8, section 26.5; v1-v3 refused), policy descriptor `er-policy-descriptor-v2`, held-out log `er-held-out-evaluation-log-v1`, code digest `er-code-digest-v4` (ER-8, section 26.4: module and core from EVERY classpath root of the enumerated forked JDK loader chain that holds their files, runtime libraries and configuration resources, with no class shadowing; `er-code-digest-v1` to `-v3` records are refused) | IMPLEMENTED; never run on real labels (calibration labels exist outside the tree; no calibrate / freeze / held-out has been run) |
| Name order | `er-name-order-v1` (section 25.6; module-local, supplied researcher pairs only) | IMPLEMENTED (p0r6); no reorientation occurs in the real sample |
| Extra identifiers | `er-extra-identifier-v1` (`RunResolution --extra-identifiers`, section 24.6) | IMPLEMENTED; no real dataset carries any (real runs supply none) |
| Review queue | `er-review-v1` (`er-review-pair-v1`, `er-review-manifest-v1`, builder `er-review-builder-1`) | IMPLEMENTED (ER-1) |

Changing any version, list, weight, threshold, stratum, seed or cap is a match-policy change. It needs a new version label and review. A threshold change also needs a recorded calibration run.

---

## 1. Inputs and fail-closed verification

The inputs are the core-defined JSON Lines datasets of two Hadoop runs. The module never depends on the hadoop module.

- **Source run:**
  - `<route>/{work, dblp-work-metadata}`, where `<route>` is the run's single DBLP extraction route (below);
  - `source-normalize/{source-work, source-person}`.
- **DBLP extraction routes (HA14).** Two routes are supported. Both write the same core datasets with the same schemas (`work-v1`, `dblp-work-metadata-v1`, plus `author-mention` and reject/skipped datasets, which the module does not read); only the job differs:
  - `dblp-sparql-extract` (`jobs/dblp-sparql-extract/`, the Phase 4 SPARQL route);
  - `dblp-xml-extract` (`jobs/dblp-xml-extract/`, the Hadoop native-XML route).

  The route is defined once (`io.DblpRoute`) and used by every reader and finding label. Rules (all fail closed, each finding names the source run):
  - A run is treated as a source run when it shows any trace of a route (an export-index entry of either job, or a `jobs/<job>` entry in the run directory) or exports a `source-normalize` dataset.
  - **Neither route present:** rejected (`no supported DBLP extraction route`).
  - **Both routes present** (in the export index or on disk): rejected (`more than one DBLP extraction route`). No route is preferred.
  - **Incomplete chosen route:** `work` or `dblp-work-metadata` missing from the export index under the chosen job is rejected (`DBLP route <job> is incomplete`). There is no fallback to the other route, and routes are never mixed: every DBLP dataset is read from the chosen job.
  - The export-index path of a route dataset must be exactly `jobs/<job>/<dataset>`.
  - A missing `source-normalize/source-work` or `source-person` is a finding too.
  - Every check below (schema version, `_SUCCESS` of the chosen job, part files, strict records, counts, file digests, provenance run, duplicate keys) applies unchanged to the chosen route's datasets.
  - The route changes no record, feature, score, decision, cluster or ID. It is visible in the outputs only through the recorded input file paths (`jobs/<job>/...` in the run report's and review manifest's input files) and the input-set digest computed over them. No manifest parameter or schema field was added, because a new parameter would change the manifest bytes of SPARQL-route runs.
- **Blocking run** (its run manifest names the source run as a parent):
  - `candidate-signature/candidate-signature`;
  - `blocking-level-{1,2,3}/{candidate-block, candidate-block-member}`;
  - `exact-identifier/exact-identifier-group`;
  - `candidate-join/match-candidate`.

Every check below fails closed. Any finding rejects the whole input, and no output is written.

1. **Run directory.**
   - The directory is `run=<runId>`.
   - `_manifest/run-manifest.json` decodes and validates as core `RunManifest`.
   - `_export/datasets.json` (`hadoop-export-index-v1`) names the same run.
   - Every dataset read is listed there with the reader's schema version, and its job has a `_SUCCESS` marker.
   - A dataset directory holds only `part-*` and hidden (`.crc`) files.
2. **Records.** Every line is decoded by `Wire.decode` with its core `RecordCodec`. That covers schema version, duplicate keys, nulls, typed read and REJECT validation.
   - Files are strict UTF-8, with no empty line and no CR.
   - Each record's `provenance.runId` is its run.
   - The record count equals the export-index count.
   - The SHA-256 of every file read is recorded.
3. **Versions.**
   - Signatures, blocks and candidates are `blocking-v1`.
   - Candidates are `features-v1`.
   - Everything belongs to the blocking run.
   - The manifest parameters `blocking.version` and `blocking.coauthorContextMaxTeamSize` are present.
4. **Signatures equal their sources.** The core builders, applied to the validated source records, give exactly the signature dataset, with the same refs and the same digests:
   - `ResearcherSignature.forDblpMention`, `forSourceAuthor` and `forPerson`;
   - `WorkSignature.forDblpWork` (with its sidecar) and `forSourceWork`.
5. **Block membership.** `CandidateBlockMembers.Verifier` runs to completion (`accept` for every member line, then `finish`) over EVERY block of the run.
   - Member lines are fed in stream order (dataset file order) and never re-sorted.
   - A missing, extra, duplicate or misordered member is rejected, and so is an ordinal gap.
   - So is a wrong blockId, blockingVersion or run, inconsistent provenance, or a count or digest mismatch.
   - Also rejected: a member line of an unknown block, a block without member lines, and duplicate block records.
   - Membership is used only after every block has verified.
6. **Exact-identifier groups.** Each `ExactIdentifierGroup` whose scheme has a blocking-v1 identifier key (`id-orcid`, `id-doi`, `id-arxiv`, `id-openalex-work`) must agree with the verified IDENTIFIER_GROUP block of the same key:
   - the same `memberCount`;
   - the listed members are the code-point-smallest prefix of the verified members, and equal to them when not truncated.

   Every such block must have its group. A truncated group with no verified block (for example OpenAlex author IDs) fails closed. `ExactIdentifierGroup.members` is NEVER used as membership: membership always comes from verified block members.
7. **MatchCandidates.**
   - Both sides are signatures with the recorded digests.
   - The recorded `features` equal core `CandidateFeatures` recomputed from the two signatures.
   - The `pairId` values are unique.

Observed on the accepted Phase 4 sample (runs `run-fe8e4bec-...`, `run-472320db-...`): every check passes, and 399 blocks with 1008 member lines verified.

---

## 2. Match paths

Every candidate pair is decided by exactly one path. The path is recorded in the decision (section 10).

| Path | Applies to | Basis |
|---|---|---|
| `EXACT_ID` | pairs that share a normalized authoritative identifier of a compatible scheme (section 3), with verified group membership | identifier equality plus guards |
| `DETERMINISTIC_BIBLIOGRAPHIC` | pairs with no authoritative identifier match | exact normalized bibliographic fields (section 5) |
| `PROBABILISTIC` | every other candidate pair | `er-score-v1` (section 6) and the bands of section 7 |
| `LLM_ADJUDICATED` | only probabilistic pairs inside the bounded LLM band, with no conflict (section 11) | strict-JSON adjudication; any failure gives UNRESOLVED |

**Candidate pairs** are:
- every MatchCandidate (name, rdp and title blocks);
- every blocking-v1-eligible pair inside a verified IDENTIFIER_GROUP block.

Blocking suppresses exact-ID pairs from MatchCandidates (`PAIR_COVERED_BY_ID_GROUP`), so they come only from verified group membership. Their features are computed by core `CandidateFeatures` from the two signatures.

If a group is larger than `maxBlockSize`, only the star pairs are decided: each member with the code-point-smallest DBLP member. This gives n-1 decisions instead of n(n-1)/2.

**Precedence:**
1. **Conflict.** An authoritative-ID conflict (section 4) is checked first. A conflicting pair is CONFLICT, whatever its similarity.
2. **EXACT_ID.**
3. **DETERMINISTIC_BIBLIOGRAPHIC.**
4. **PROBABILISTIC.**
5. **LLM.** Only for probabilistic pairs in the LLM band.

Pairs that blocking did not generate get no decision. They count as candidate-generation misses (section 14).

---

## 3. Exact-identifier rules

Normalization is core normalize-v1 (`IdentifierRules`, `Normalize`). Raw values are kept.

"Authoritative" means that two different values on the two sides are evidence of two different entities.

| Scheme | Normalized form | Entity level | Compatible ref kinds (blocking-v1) | Authoritative | Match | Disjoint values |
|---|---|---|---|---|---|---|
| DOI | `Normalize.doi` (prefix stripped, lowercased) | WORK | DBLP_WORK, SOURCE_WORK | yes | EXACT_ID | CONFLICT |
| DOI `10.48550/arxiv.<id>` (DataCite arXiv DOI) | as DOI | WORK | as DOI | treated as the arXiv identifier `<id>` (module-local alias), not as a DOI | arXiv rule | arXiv rule; never a DOI conflict |
| arXiv | `Normalize.arxiv`; ER compares the version-stripped base (`v[0-9]+` suffix removed, module-local) | WORK | DBLP_WORK, SOURCE_WORK | yes, on the base | EXACT_ID | CONFLICT |
| ORCID | `Normalize.orcid` (check digit) | RESEARCHER | DBLP_MENTION, SOURCE_AUTHOR (OpenAlex `author.orcid` only, never `observed_orcids`; Crossref `ORCID`), SOURCE_PERSON | yes | EXACT_ID | CONFLICT |
| DBLP pid | `Normalize.dblpPid` | RESEARCHER | DBLP_MENTION only | yes (DBLP's own disambiguation) | EXACT_ID | CONFLICT |
| OpenAlex work `W...` | `OpenAlexId` | WORK | SOURCE_WORK (OpenAlex); DBLP works carry none in v1 | yes, within OpenAlex | EXACT_ID | CONFLICT (only OpenAlex x OpenAlex, which is not eligible in v1) |
| OpenAlex author `A...` | `OpenAlexId` | RESEARCHER | SOURCE_AUTHOR (OpenAlex) | NO: algorithmic author clusters | supporting evidence only; never EXACT_ID | never a conflict |
| OpenAlex institution `I...`, ROR, Ringgold | core rules | affiliation | - | no | affiliation evidence only | never a conflict |
| Semantic Scholar paper ID / corpus ID | (no core scheme) | WORK | SOURCE_WORK (future) | yes | EXACT_ID | CONFLICT |
| Semantic Scholar author ID | (no core scheme) | RESEARCHER | SOURCE_AUTHOR (future) | NO: algorithmic | supporting evidence only | never a conflict |
| Repository URL | module-local URL rule below | WORK | DBLP_WORK (sidecar `ee` / `urls`), SOURCE_WORK (future) | NO | EXACT_ID only for persistent forms (below) | never a conflict (one work has many URLs) |

**Repository URL rule** (module-local, inactive in v1 data):
1. Trim the URL.
2. Lowercase the scheme and host, and map `http` to `https`.
3. Drop the fragment, the query and one trailing `/`.
4. Classify the result:
   - `doi.org/<doi>` and `dx.doi.org/<doi>` are a DOI. Apply the DOI rule.
   - `arxiv.org/abs/<id>` and `arxiv.org/pdf/<id>[.pdf]` are an arXiv identifier. Apply the arXiv rule.
   - `hdl.handle.net/<prefix>/<suffix>` is a persistent handle. Two equal handles are EXACT_ID.
   - Any other URL is supporting evidence only (`url.equal`). It is never EXACT_ID.
- In the committed sample, DBLP `ee` holds only `doi.org` URLs, which duplicate the DOI, and no source work carries URLs. So no pair matches by URL in v1 data. Missing evidence stays missing.
- Semantic Scholar and repository-URL identifiers reach the normal resolver only through the module-local typed input `RunResolution --extra-identifiers` (section 24.6); no core contract carries them (gap G7, contract proposal in 24.6). Real runs supply none, so these rules are inactive there and the evidence is missing (never agreement or disagreement).

**Guards for EXACT_ID ACCEPTED** (otherwise the pair goes to the next path, or to the outcome named here):

| Guard | Condition | Outcome |
|---|---|---|
| G-conflict | any authoritative conflict (section 4) | CONFLICT |
| G-group | the shared identifier's group has `ExactGroupStatus` CONFLICT (one ID on two author positions of one record) or DUPLICATE (one ID on two records of one source). For arXiv (ER-3, F5) the group is the **arXiv base group**: the union of every verified `id-arxiv` group whose value has the shared version-stripped base and every `id-doi:10.48550/arxiv.<id>` group of that base, with the status derived from all its members (`arxiv-base:<base>` in the fired rule) | UNRESOLVED, `ID_GROUP_CONFLICT` / `ID_GROUP_DUPLICATE` |
| G-name | researcher: `name.familyEqual` = 0 and `name.jw` < 0.80, both present | UNRESOLVED, `ID_NAME_INCOMPATIBLE` |
| G-title | work: `title.tokenJaccard` < 0.50 (present) | UNRESOLVED, `ID_TITLE_INCOMPATIBLE` |
| G-position | researcher, same work (`work.doiEqual` = 1), `position.absDiff` >= 1, shared ORCID | UNRESOLVED, `ID_POSITION_MISMATCH` |

A missing feature never triggers a guard.

---

## 4. Conflict definition

- For a pair (a, b) and an authoritative scheme S compatible with the entity kind: **AUTHORITATIVE_ID_CONFLICT(S)** holds iff both sides have at least one normalized value of S and the two value sets are disjoint. This is the features-v1 set rule, with arXiv compared on version-stripped bases.
- One equal value in S while another scheme S' conflicts is still a conflict.
- Non-authoritative schemes (OpenAlex A, Semantic Scholar author, repository URL) never create conflicts.
- A conflict is decided CONFLICT. It is never merged, never sent to the LLM and never accepted, however similar the names or titles are. It goes to the human review queue.
- Observed in the sample: 9 of the 13 MatchCandidates have `id.orcid.conflict` = 1 (one also has `id.dblpPid.conflict` = 1). For example, a DBLP mention and the OpenAlex author at the same position of the same DOI carry different ORCIDs. Both come from source assertions, so only a human can tell which is right.

---

## 5. Deterministic bibliographic rule

This is the README evidence-hierarchy step 2: "exact normalized bibliographic fields: normalized title, year, compatible author sequence". It is checked when no authoritative identifier matches and there is no conflict.

- **WORK, rule `det.work.title-year-authors`.** All of the following hold, and every one of these features is present:
  - `title.exactEqual` = 1 (titleFold equal);
  - `year.absDiff` = 0;
  - `authors.countAbsDiff` = 0;
  - `authors.keyLcsRatio` = 1.0.

  Result: ACCEPTED.
- **RESEARCHER, rule `det.researcher.same-work-position`.** All of the following hold:
  - `work.doiEqual` = 1;
  - `position.absDiff` = 0;
  - `name.familyEqual` = 1;
  - `name.initialsCompatible` = 1;
  - the DOI group is not DUPLICATE;
  - `coauthor.jaccard`, when present, is >= 0.5.

  Result: ACCEPTED.
- Anything else goes to PROBABILISTIC.
- Illustration (unlabelled input, not tuning):
  - "João Gama 0001" against Crossref "Joao Gama" at the same position of the same DOI satisfies the researcher rule.
  - "Gabriel de Souza P. Moreira" against "Gabriel S P Moreira" has `name.initialsCompatible` = 0, so it goes to PROBABILISTIC.

---

## 6. Scoring model er-score-v1 (PROBABILISTIC path)

The score is an additive log-odds-style points model. `s = base + sum of the contributions of the PRESENT features`.

- A missing feature contributes exactly 0. Missing evidence is neither agreement nor disagreement.
- Confidence = `1 / (1 + exp(-s))`, rounded HALF_EVEN to 6 decimals.
- Every contribution is recorded as a rule ID (section 10).
- Intervals are half-open `[low, high)` unless stated otherwise.
- All weights are PROVISIONAL (p0).

**RESEARCHER** (base -2.0):

| Feature | Value: contribution |
|---|---|
| `name.jw` | >= 0.97: +2.0; [0.90, 0.97): +1.0; [0.80, 0.90): 0; < 0.80: -3.0 |
| `name.familyEqual` | 1: +1.0; 0: -3.0 |
| `name.initialsCompatible` | 1: +0.5; 0: -1.5 |
| `name.firstGivenFull` | 1: +1.0; 0: -2.0 |
| `coauthor.jaccard` with `coauthor.shared` >= 2 | >= 0.5: +3.0; [0.2, 0.5): +1.5; (0, 0.2): +0.5; 0: -0.5 |
| `coauthor.jaccard` with `coauthor.shared` < 2 or absent (p0 revision 2) | > 0: +0.25; 0: -0.5 (rule ID suffix `:shared<2.0`) |
| `work.doiEqual` with `position.absDiff` | doiEqual 1 and absDiff 0: +3.0, but 0 (rule `...:doi-group-duplicate`) when side A's DOI group is DUPLICATE (p0 revision 2); doiEqual 1 and absDiff 1: -3.0; doiEqual 1 and absDiff >= 2: -5.0; doiEqual 0: 0 (different works are neutral) |
| `person.claimsWorkDoi` | 1: +3.0; 0: -0.5 |
| `affiliation.tokenJaccard` | absent for every v1-eligible pair: 0 |
| `name.tokenJaccard` | recorded, not scored (redundant with `name.jw`) |
| `coauthor.shared` | not scored on its own; it selects the `coauthor.jaccard` table (p0 revision 2) |
| `id.*` | not scored: they act through the paths and guards |

**WORK** (base -2.0):

| Feature | Value: contribution |
|---|---|
| `title.exactEqual` | 1: +1.0 |
| `title.tokenJaccard` | >= 0.9: +3.0; [0.7, 0.9): +1.5; [0.4, 0.7): -1.0; < 0.4: -4.0 |
| `year.absDiff` | 0: +0.5; 1: 0; >= 2: -2.0 |
| `authors.keyJaccard` | >= 0.8: +2.0; [0.5, 0.8): +0.5; < 0.5: -2.0 |
| `authors.firstKeyEqual` | 1: +0.5; 0: -0.5 |
| `authors.countAbsDiff` | 0: +0.5; 1 or 2: 0; >= 3: -1.0 |
| `venue.tokenJaccard` | >= 0.5: +0.5; < 0.1: -0.5 (weak: DBLP "KDD" against a full venue name) |
| `title.jw`, `authors.keyLcsRatio` | recorded, not scored |
| `doi.*`, `arxiv.*` | not scored: paths and guards |

Features the course lists that blocking-v1 data cannot supply stay missing and contribute 0 (section 15, G9):
- affiliation compatibility for DBLP mentions;
- citation-neighbourhood evidence;
- OpenAlex author IDs.

Source reliability enters only through the identifier rules, the ResearcherId choice (section 10.3) and the guards. It is not a score term (section 24.7 states exactly what it contributes).

**p0r3 additions (section 24):** the common-name cap (24.4: a researcher accept-band pair without independent evidence is capped into the LLM band) and the work-version guard (24.3). Neither adds a score term; both act on the outcome.

---

## 7. Provisional thresholds and bands (p0 values, threshold set `p0r7`; not tuned)

Bands apply to the er-score-v1 confidence `c` of PROBABILISTIC pairs:
- `c >= accept`: ACCEPTED.
- `c <= reject`: REJECTED.
- `llmMin <= c < llmMax`: the LLM band (section 11).
- Anything else: UNRESOLVED (`BAND_UNRESOLVED`).

The ordering is `reject <= llmMin <= llmMax <= accept` (core ConfigLoader rule).

| Kind | reject | llmMin | llmMax | accept |
|---|---|---|---|---|
| RESEARCHER | 0.10 | 0.50 | 0.95 | 0.95 |
| WORK | 0.10 | 0.60 | 0.97 | 0.97 |

- LLM budget: at most 200 pairs per run per kind (PROVISIONAL). Excess band pairs, chosen in `digest(pairId)` order, become UNRESOLVED with `LLM_BUDGET`.
- Path confidences (PROVISIONAL): EXACT_ID ACCEPTED 0.99; DETERMINISTIC_BIBLIOGRAPHIC ACCEPTED 0.98.
- CONFLICT and guard-UNRESOLVED decisions record the er-score-v1 confidence for information only.
- Core configuration carries one threshold set (`EntityResolutionConfig`). Per-kind values need gap G1 (section 15). Thresholds are never compiled into code as defaults.

---

## 8. Outcomes

`MatchOutcome`:
- **ACCEPTED:** same entity.
- **REJECTED:** different entities.
- **UNRESOLVED:** the evidence is insufficient or a guard fired. Goes to human review.
- **CONFLICT:** authoritative identifiers disagree. Goes to human review and is never merged.

Reason codes (closed vocabulary, v1):
- Identifier codes: `ORCID_MATCH`, `DBLP_PID_MATCH`, `DOI_MATCH`, `ARXIV_MATCH`, `OPENALEX_WORK_MATCH`, `SEMANTIC_SCHOLAR_PAPER_MATCH`, `SEMANTIC_SCHOLAR_CORPUS_MATCH`, `HANDLE_MATCH`, and the conflicts `ORCID_CONFLICT`, `DBLP_PID_CONFLICT`, `DOI_CONFLICT`, `ARXIV_CONFLICT`, `OPENALEX_WORK_CONFLICT`, `SEMANTIC_SCHOLAR_PAPER_CONFLICT`, `SEMANTIC_SCHOLAR_CORPUS_CONFLICT` (the Semantic Scholar codes occur only with module-local extra identifiers, gap G7; listed in ER-3, they were emitted but missing from this list).
- Guard codes: `ID_GROUP_CONFLICT`, `ID_GROUP_DUPLICATE`, `ID_NAME_INCOMPATIBLE`, `ID_TITLE_INCOMPATIBLE`, `ID_POSITION_MISMATCH`.
- Path codes: `DET_SAME_WORK_POSITION`, `DET_TITLE_YEAR_AUTHORS`, `SCORE_ACCEPT`, `SCORE_REJECT`, `BAND_UNRESOLVED`.
- LLM codes: `LLM_ACCEPT`, `LLM_REJECT`, `LLM_ABSTAINED`, `LLM_INVALID_OUTPUT`, `LLM_INVENTED_IDENTIFIER`, `LLM_UNAVAILABLE`, `LLM_BUDGET`.
- Cluster codes: `CLUSTER_CONSTRAINT`, `MULTI_ANCHOR`, `DBLP_DUPLICATE_CANDIDATE`.
- p0r3 codes (ER-5, section 24): `WORK_VERSION_DISTINCT` (REJECTED: evidenced distinct publication versions), `WORK_VERSION_POSSIBLE` (UNRESOLVED: partial version evidence), `NO_INDEPENDENT_EVIDENCE` (a researcher accept-band score without independent evidence, capped into the LLM band).
- p0r6 code (ER-7, section 25.2): `WORK_YEAR_AND_VENUE_DISAGREE` (UNRESOLVED: the documented PROVISIONAL rule "year AND venue disagree"; it is NOT established version identity and replaces the p0r3-p0r5 use of `WORK_VERSION_POSSIBLE` for this case).

---

## 9. Clustering constraints

### 9.1 Researchers

Nodes are researcher refs. Clustering is deterministic greedy union.

**Edges:**
- Only ACCEPTED decisions are merge edges, processed in this order:
  1. path rank (EXACT_ID, then DETERMINISTIC, then PROBABILISTIC, then LLM);
  2. confidence, descending;
  3. `pairId` in code-point order.
- UNRESOLVED and CONFLICT edges never merge.

**Constraints.** Each cluster keeps its ORCID set, its DBLP pid set and its member list. An edge merges two clusters only if none of these holds:
- C1: both clusters have ORCIDs, and the two sets are disjoint. The same rule applies to DBLP pids. This is a cluster-level cannot-link: it covers the chain A~B~C where A and C carry different ORCIDs and were never compared directly.
- C2: the merge would put two DBLP mentions of one work in a cluster, or two author positions of one source work.
- C3: some member pair across the two clusters has a REJECTED or CONFLICT decision (explicit cannot-link).

**When a constraint blocks a merge:**
- The edge is not applied.
- A `cluster-violation` record names the edge, the constraint and the conflicting refs.
- The pair's effective status for downstream use is UNRESOLVED (`CLUSTER_CONSTRAINT`), and it is listed in the review queue.
- The immutable MatchDecision itself is not rewritten.

There is therefore no transitive closure through a conflict. Order dependence of the greedy pass is resolved by the fixed order above, and is reported.

### 9.2 Works

Works are DBLP-anchored:
- A cluster holds at most one DBLP work. v1 never merges two DBLP WorkIds. A DBLP x DBLP ACCEPTED pair is recorded as `DBLP_DUPLICATE_CANDIDATE` and is UNRESOLVED at cluster level.
- A source work attaches to at most one DBLP work. If it is ACCEPTED for two, both edges become UNRESOLVED (`MULTI_ANCHOR`).
- C1 also applies to works, with DOI, arXiv base and OpenAlex W sets.
- C5 (p0r5, section 24.11; record-based since p0r6, section 25.2): a work cluster never holds both an ESTABLISHED preprint member and an ESTABLISHED published member, by identifier OR by DBLP record classification (the same classes as the work-version guard), also not through a third record such as an identifier-less DBLP anchor; the blocked edge is a `cluster-violation` (`C5_DISTINCT_PUBLICATION_OBJECT`) and its pair is UNRESOLVED at cluster level.

---

## 10. Mapping to core contracts

### 10.1 MatchDecision (one per decided candidate pair)

| Field | Value |
|---|---|
| `sourceId`, `targetId` | `refA`, `refB` of the canonical pair (code-point order), as in MatchCandidate |
| `decisionId` | `MatchDecisionId.of(sourceId, targetId, policyVersion, runId)` |
| `features` | exactly the features-v1 map: the MatchCandidate's, or `CandidateFeatures` from the signatures for exact-ID group pairs |
| `rulesFired` | ordered as in section 17 (the implemented order): `path:<PATH>`, `entity:<KIND>`, `features:features-v1`, `score:er-score-v1`, `thresholds:<kind policyVersion>` (for example `thresholds:er-resolution-v1.p0r2.researcher`), `score=<s, 6 decimals>`, `scoreConfidence=<c>`, `candidate:<cand:v1:...>`, `generatedBy:<...>`, `group:<key>`..., then each fired rule (`exact-id.ORCID.match`, `id-source:ORCID:DBLP+OPENALEX`, `guard.name`, `det.researcher.same-work-position`, `w:name.jw:ge0.97:+2.0`, ...) |
| `decision` | MatchOutcome |
| `confidence` | path confidence or er-score-v1 confidence (section 7) |
| `reasonCodes` | section 8 vocabulary, sorted |
| `policyVersion` | the KIND policy version (gap G1): `er-resolution-v1.p0r7.researcher` or `er-resolution-v1.p0r7.work` (since ER-8; er-run-v8 decisions carry the retired label `p0r6`). The threshold-set label `p0r7` is its middle part; `er-resolution-v1.p0r7` names the combined two-kind policy only in freeze records and evaluation reports (F8). Decisions of er-run-v1 / er-run-v2 carry the retired label `p0` (section 22.4), those of er-run-v3 the retired label `p0r2` (section 24.2), those of er-run-v4 / er-run-v5 the retired label `p0r3` (24.10; two different recorded digests, 25.1), those of er-run-v6 the retired label `p0r4` (24.11), those of er-run-v7 the retired label `p0r5` (25.1) |
| `modelOrPromptVersion` | LLM path only: `er-adjudicate-prompt-v1:<model label>` |
| `decidedAt` | the ER run manifest's `createdAt` (one value per run, so outputs are deterministic for a run) |
| `runId` | the ER run (a fresh RunId and its own RunManifest; `parentRunIds` = source run and blocking run) |
| `provenance` | SCHOLARCHAIN, `inputRunIds` = the parents, `step` = `entity-resolution.decide`, `stepVersion`, `policyVersion` = Some(kind policy version, as above), `supportRef` = the candidate pair ID |

### 10.2 CanonicalResearcher

There is one CanonicalResearcher per researcher cluster with at least one DBLP mention.

- `memberMentionIds`: the cluster's DBLP mentions, sorted.
- Source refs (SOURCE_AUTHOR, SOURCE_PERSON): listed in the module dataset `researcher-cluster-member`, and pointed to by `memberSupportRef` = `er-cluster-members:<researcherId>@<runId>`.
- `displayName`: the raw DBLP name of the anchor mention (the code-point-smallest member).
- `externalIds`: the cluster's ORCID and DBLP pid identifiers, with their source provenance.
- `identityConfidence`: the minimum confidence over the applied edges, or 1.0 for a singleton.
- `identityStatus`:
  - ACCEPTED when no member has an open UNRESOLVED, CONFLICT or cluster-violation decision;
  - CONFLICT when a member is party to an open CONFLICT;
  - otherwise UNRESOLVED;
  - never REJECTED.

### 10.3 ResearcherId (deterministic)

- `orcid:<iD>` (`ResearcherId.fromValidatedOrcid`) iff the cluster's ORCID set has exactly one value AND a DBLP mention or an ORCID person record in the cluster asserts it. An ORCID asserted only by OpenAlex or Crossref is not enough (source reliability).
- Otherwise, `ResearcherId.scholarChain(policyVersion, anchor)` with `anchor = ResearcherId.anchorOf(memberMentionIds)`.
- An issued ID is never rewritten (ER-3, F1/F2/F9).
  - The module keeps an issued-ID registry dataset (`issued-researcher-id`, `er-issued-researcher-id-v2`). The registry a run writes is CUMULATIVE: every prior entry is carried forward unchanged (`researcherId`, `anchorMentionId`, its original `policyVersion` and `issuedRunId`; `basis` = `reused`, `originalBasis` = `orcid` or `anchor`), whether or not its anchor occurs in the run, plus the entries the run issued (`basis` `orcid` or `anchor`). Prior anchors absent from the run are reported (`registryAbsentAnchors`). A later run reuses the issued ID of the cluster that contains the issued anchor, so a later threshold set (p0r3, or later p1) never changes an ID issued under p0r2 (or the retired p0). A registry entry keeps its original (possibly retired) `policyVersion` as history; retired labels are refused only for configurations, ER runs used in evaluation, calibration reports and freezes, never for registry entries.
  - The prior registry is validated before use; every problem is a finding and the run is refused (never an exception, never a silent `toMap` collapse): schema version, `ResearcherId.parse`, anchor syntax, basis (and `originalBasis` for reused entries), ID form against the basis (`orcid:` / `sc-researcher:`), policy label, run ID, duplicate anchors, duplicate IDs.
  - Uniqueness: every prior ID is reserved. A computed `orcid:` ID that is already issued (to another anchor, present or absent) or already used in the run is refused; the cluster gets its anchor ID instead, both clusters involved are UNRESOLVED, and the collision is reported (`idCollisions`). An anchor ID that is already taken is a finding (run refused). Before anything is written the run asserts: one canonical researcher per ID, one registry entry per ID and per anchor, every canonical ID in the registry.
  - If two issued IDs are later found to be one researcher, the result is an `IdentityLink` SAME_AS that cites the decision; neither ID is rewritten.
  - If a cluster later splits, the part without the anchor gets a new ID, and the old ID keeps its anchor.

### 10.4 IdentityLink

- HAS_EXTERNAL_ID: from the ResearcherId to `orcid-record:<iD>`, when an ORCID person record joined the cluster through an ACCEPTED decision. `matchDecisionId` = that decision.
- SAME_AS: between two issued ResearcherIds, as in 10.3.
- `linkId` = `IdentityLinkId.of(...)`, `policyVersion` = the researcher kind policy version of the run (`er-resolution-v1.p0r7.researcher` since ER-8) (F8).

### 10.5 Works

Core has no canonical work entity (gap G6):
- The canonical work is the DBLP WorkId of the cluster.
- Source works attach through ACCEPTED MatchDecisions.
- The module dataset `work-cluster` lists them.

---

## 11. LLM adjudication interface (specified; implemented in ER-2 with offline doubles only)

**Eligibility.** All of the following hold:
- the path is PROBABILISTIC;
- `llmMin <= c < llmMax` for the kind;
- there is no authoritative conflict and no guard;
- the pair is within the per-run budget.

No other pair is ever sent.

**Input** (`er-adjudicate-input-v1`, canonical JSON, the only content of the prompt besides the fixed prompt text):
- `pairId`, `entityKind`, `policyVersion`, `promptVersion`;
- `sideA` and `sideB`: the source context of section 13.4, read-only copies;
- `identifiers`: every identifier value present on either side;
- `features`: the features-v1 map;
- `band`.

**Output** (`er-adjudicate-output-v1`, strict JSON, no additional properties):

```json
{"schemaVersion":"er-adjudicate-output-v1","pairId":"cand:v1:...","decision":"accept|reject|abstain",
 "confidence":0.0,"citedFields":["sideA.displayNames"],"reasonCodes":["NAME_VARIANT"],"identifiers":[]}
```

**Validation.** Any failure makes the output INVALID:
- it parses as JSON and has exactly these keys;
- `pairId` equals the input's;
- `decision` is in the vocabulary;
- `confidence` is in [0, 1];
- every `citedFields` path exists in the input AND is non-empty there;
- `reasonCodes` come from a closed list;
- every `identifiers` value is present in the input `identifiers`. Any other value is `LLM_INVENTED_IDENTIFIER`.

**Mapping:**
- valid `accept` with confidence >= 0.80: ACCEPTED (`LLM_ACCEPT`), path LLM_ADJUDICATED;
- valid `accept` below 0.80: UNRESOLVED;
- valid `reject`: REJECTED (`LLM_REJECT`);
- `abstain`: UNRESOLVED (`LLM_ABSTAINED`);
- invalid output, an invented identifier, conflicting evidence, timeout or unavailability: UNRESOLVED with its code.

None of these failures ever becomes ACCEPTED. The adjudicator receives copies, so it can never alter source records, and its output can only select an outcome.

**Model label cap.** A decision's `modelOrPromptVersion` is `er-adjudicate-prompt-v1:<model version>` and must be a core label of at most 64 characters, so the model version may have at most **40 characters** (`Adjudication.MaxModelVersionLength`) and must be a valid label. An adjudicator whose model version is longer, or not a label, is treated as UNAVAILABLE: nothing is sent and every band pair is UNRESOLVED (`LLM_UNAVAILABLE`), so every produced decision passes the core codec (section 19.6, D3).

**Cache.**
- Key: `digest("er-llm-cache", inputDigest, promptVersion, modelVersion, policyVersion)`, with `inputDigest = digest("er-llm-input", <canonical input JSON>)`.
- An entry stores the raw output text, the validation result and the mapped outcome.
- Only VALID outputs are cached (`LLM_ACCEPT`, `LLM_ACCEPT_LOW_CONFIDENCE`, `LLM_REJECT`, `LLM_ABSTAINED`). Failures are NOT cached: invalid output, invented identifiers and conflicting evidence are kept only as uncached failure records (`cached` = false) in the `llm-adjudication` dataset for audit; unavailability and timeouts leave no record. A later run asks again. Failure entries offered as an initial cache are ignored (ER-3, F6).
- Every cache hit is re-validated before use: its key, input digest, pair, prompt, model and policy versions must be this call's, and its raw output must validate again to the stored code, outcome, decision and confidence. Otherwise the entry is evicted and the adjudicator is called again. A hit therefore replays deterministically and can never turn a stored failure or a tampered entry into an outcome.

**Tests.** Only deterministic offline test doubles (fixed outputs keyed by pairId, covering invalid, invented-ID, abstain and unavailable cases). No live call is made in any test or build.

---

## 12. Output datasets (ER decision run, ER-2)

Each output is a JSON Lines dataset with a RunManifest:
- `match-decision`: all decisions, plus outcome partitions `accepted`, `rejected`, `unresolved` and `conflict`;
- `cluster-violation`;
- `researcher-cluster-member`;
- `canonical-researcher`;
- `identity-link`;
- `issued-researcher-id`;
- `work-cluster`;
- `llm-adjudication` (cache entries and uncached failure records, `er-llm-adjudication-v2`);
- `operational-review-queue`: every UNRESOLVED and CONFLICT decision, plus cluster violations, with source context and evidence origins, so that each is traceable to source records. This queue is separate from the evaluation queue below.

Every module dataset record carries a core `Provenance` (ER-3, F7): SCHOLARCHAIN, `inputRunIds` = the source and blocking runs, `runId` = the ER run, `policyVersion` = the kind policy version, and the step: `entity-resolution.cluster` (cluster violations, cluster members, issued IDs, work clusters), `entity-resolution.adjudicate` (llm-adjudication; `supportRef` = pair), `entity-resolution.review` (operational review items; `supportRef` = decision). Their schema versions are `-v2` (`er-cluster-violation-v2`, `er-researcher-cluster-member-v2`, `er-issued-researcher-id-v2`, `er-work-cluster-v2`, `er-operational-review-item-v2`, `er-llm-adjudication-v2`). On a prior registry line, provenance is optional (the identity's own provenance is `policyVersion` + `issuedRunId`); every line a run writes has it.

---

## 13. Evaluation review queue (er-review-v1, implemented in ER-1)

Entry point:

```
BuildReviewQueue <sourceRunDir> <blockingRunDir> <outDir>
```

The run directories may be given in either order. The builder is pure and deterministic: same inputs, byte-identical outputs.

### 13.1 Universe

The universe is every pair of signatures that blocking-v1 eligibility admits:
- RESEARCHER: `Blocking.eligibleResearcher`. At least one DBLP mention; two mentions of one DBLP work are excluded; source-only pairs are excluded.
- WORK: `Blocking.eligibleWork`. At least one DBLP work.

Pairs are generated only from real source records. `generatedBy` is one of:
- `MATCH_CANDIDATE`;
- `IDENTIFIER_GROUP` (co-members of a verified IDENTIFIER_GROUP block);
- `MATCH_CANDIDATE_AND_IDENTIFIER_GROUP`;
- `NOT_GENERATED`.

This is the input for measuring candidate-generation coverage.

### 13.2 Strata

Each pair gets the first stratum that matches, in the priority order below. The thresholds are SAMPLING definitions fixed before labels. They are not match thresholds.

| Kind | Stratum (priority order) | Definition | Total cap |
|---|---|---|---|
| R | `R_ID_CONFLICT_BLOCKED` | MatchCandidate with `id.orcid.conflict` or `id.dblpPid.conflict` = 1 | all |
| R | `R_BLOCKED_CANDIDATE` | other MatchCandidate (hard: blocking found it, no ID decides it) | all |
| R | `R_ID_CONFLICT_OTHER` | not a MatchCandidate; ID conflict, and a shared verified group, `name.familyEqual` = 1 or `name.jw` >= 0.85 | 30 |
| R | `R_EXACT_ID` | co-members of a verified id-orcid / id-dblp-pid group (easy positive) | 80 |
| R | `R_SAME_WORK_OTHER_POSITION` | `work.doiEqual` = 1 and `position.absDiff` > 0 (same-work, different-position negative) | 45 |
| R | `R_SAME_FAMILY_NOT_BLOCKED` | not generated, `name.familyEqual` = 1 | 25 |
| R | `R_SIMILAR_NAME_NOT_BLOCKED` | not generated, `name.jw` >= 0.80 or `name.tokenJaccard` >= 0.5 (similar or reordered names) | 25 |
| R | `R_RANDOM` | every other eligible pair (random negative) | 40 |
| W | `W_ID_CONFLICT_BLOCKED` | MatchCandidate with `doi.conflict` or `arxiv.conflict` = 1 | all |
| W | `W_BLOCKED_CANDIDATE` | other MatchCandidate | all |
| W | `W_ID_CONFLICT_OTHER` | not a MatchCandidate; DOI or arXiv conflict, and a shared group or `title.tokenJaccard` >= 0.5 | 15 |
| W | `W_EXACT_ID` | co-members of a verified id-doi / id-arxiv / id-openalex-work group | 40 |
| W | `W_SIMILAR_TITLE_NOT_BLOCKED` | not generated, `title.tokenJaccard` >= 0.1 or `title.jw` >= 0.75 | 35 |
| W | `W_RANDOM` | every other eligible pair | 55 |

- Within a stratum and split, pairs are sampled uniformly without replacement, in the order `digest("er-review-sample", "er-review-v1/sample/seed-1", stratum, pairId)`.
- The held-out cap is round(2/5 x cap); calibration gets the rest.
- The manifest records the available count, the cap and the selected count for every (kind, stratum, split). The inclusion probability `selected / available` is therefore known for weighted estimates.
- Caps were raised once, after a trial build showed only 213 pairs: R_ID_CONFLICT_OTHER 20 to 30, R_EXACT_ID 50 to 80, R_SAME_WORK_OTHER_POSITION 30 to 45, R_RANDOM 25 to 40, W_RANDOM 35 to 55. That trial build saw availability counts only. No label existed then or exists now. The trial output (`p5/review/er1-trial1`) is superseded and must not be labelled.

### 13.3 Split design (fixed before any label)

**Split units.** These are connected components (union-find) over refs and underlying works, linked by every identity-evidence edge in the inputs:
- a mention or source-author position to its work record;
- all members of every verified IDENTIFIER_GROUP block (DOI, arXiv, OpenAlex W, ORCID, DBLP pid);
- the listed members of every exact-identifier group;
- an ORCID person to every work whose DOI it claims.

**Assignment.**
- Units are ordered by `digest("er-review-split", "er-review-v1/split/seed-1", unitRoot)`.
- Walking that order, each unit goes to HELD_OUT while the held-out ref weight stays <= 2/5 of the total, and otherwise to CALIBRATION.
- The seed was fixed a priori. It is never searched or tuned.

**Pair rule.**
- Pairs are sampled only inside one split. A pair whose two sides fall in different splits is excluded and counted (`universe.crossSplitExcluded`).
- So no ref, and no underlying work, appears in both splits. Components of queue pairs never cross splits.
- A pair and its reverse are one pair: canonical code-point order, and `reviewPairId` = core `CandidatePairId.of(kind, a, b)`.

**Why not "components of queue pairs" first.** The work order describes split units as components linked by queue pairs. In this sample (15 DBLP works), random and similar-name cross-work pairs would join every work into one component, and no split would be possible. Assigning units from identity evidence first, then sampling within each split, meets the same invariant. Both the builder and the tests check it.

**Achieved on the accepted Phase 4 sample:**
- 15 units (6 held-out, 9 calibration); 117 of 307 refs (38%) are held-out.
- 303 pairs: 185 calibration and 118 held-out (61/39).
- An independent audit found no ref, work, ORCID, DOI, DBLP pid or display name shared across the splits.

### 13.4 Records and files

`outDir` must not exist or must be empty. Files are created new and made read-only.

- **`review-queue.jsonl` (`er-review-pair-v1`):** one line per pair, ordered by `reviewPairId`. Fields:
  - identity: `reviewPairId`, `entityKind`, `split`, `splitUnit`, `stratum`;
  - generator: `generatedBy`, `blockKeys` (MatchCandidate), `identifierGroupKeys`;
  - refs: `refA`, `refB`, `refKindA`, `refKindB`, `sourceRecordIdA`, `sourceRecordIdB`, `signatureDigestA`, `signatureDigestB`;
  - source context: `sideA`, `sideB` (below);
  - provenance: `datasetSnapshot`, `inputRunIds`, `inputSetDigest` (over all input file SHA-256s), `evidence` (run, file, SHA-256 and line of every record used: signature, source work or person record, DBLP sidecar, MatchCandidate).
- **Source context (`SideContext`), taken from the validated source records:**
  - source, record ID, ref and ref kind;
  - display names, position, team size, coauthors (researchers) or authors (works);
  - work title, year (raw), venue;
  - DOI, arXiv, ORCID, OpenAlex IDs, DBLP pid, DBLP key;
  - affiliations (OpenAlex/Crossref raw affiliations, ORCID employments);
  - claimed work DOIs (ORCID person) and DBLP `ee` / `url`.

  Identifiers are normalized when valid, otherwise `<raw> [invalid]`.
- **`review-calibration.csv`, `review-held-out.csv`:**
  - Format: RFC 4180, every cell quoted, CRLF line ends, UTF-8 with a BOM.
  - Columns: `review_pair_id`, `entity_kind`, the context columns `a_*` / `b_*`, and the blank label columns `label`, `uncertainty`, `reviewer`, `reviewed_at`, `notes`.
  - Context cells that start with `= + - @`, tab or CR get a leading `'`, so that spreadsheets never evaluate them as formulas. The JSONL keeps the exact text.
- **`queue-manifest.json` (`er-review-manifest-v1`):**
  - versions and seeds;
  - input runs (with run-manifest hashes);
  - every input file with its SHA-256 and record count;
  - the verified block and member counts;
  - units;
  - universe counts;
  - per-stratum available / cap / selected;
  - per-cell (kind x stratum x split x generatedBy) counts;
  - notes;
  - the SHA-256 of each output.

  It contains no timestamp.

### 13.5 Blinding decision

The CSV files a reviewer sees contain only source context and blank label columns. They contain none of the following:
- feature, score, prediction or decision;
- stratum;
- generator (`generatedBy`, block keys, identifier-group keys);
- split unit.

Rows are ordered by `reviewPairId` (a hash), never by stratum. Stratum and generator stay in the JSONL for evaluation only.

Source identifiers (ORCID, DOI, DBLP pid) ARE shown, because they are source context that a human uses to judge identity. As a consequence, labels and the EXACT_ID path are correlated by design, and exact-ID precision should be read with that in mind (section 16).

### 13.6 Labels

**Vocabulary:**
- `label`: `SAME`, `DIFFERENT` or `UNSURE` (exact, upper case). UNSURE is its own value and never a negative.
- `uncertainty`: 1 (sure), 2 or 3 (unsure).
- `reviewer`: the reviewer's identity. Required.
- `reviewed_at`: a date (YYYY-MM-DD) or an ISO-8601 date-time.
- `notes`: free text.

The human labels both CSV files. No agent labels on the human's behalf. Labels are human-owned and live outside the repository (for example `/home/logan/scholarchain-evidence/er-review-v1-labels/`); every tool takes the labels path as an argument and never hard-codes or creates it. The packaged copy of the queue is `datasets/review/er-review-v1/` (dataset-engineer); the frozen original is `p5/review/er-review-v1`.

**Labels are the human's judgement, never the resolver's rules (human labelling ruling, 2026-11-09, second set).** A label records what the reviewer concludes from the evidence shown in the queue (titles, authors, years, venues, identifiers, record context). It is NOT derived from, and must not be checked against, any rule of this specification. Sections 9.2, 20, 24.3, 24.11 and 25.2 describe what the RESOLVER does (for example "REJECTED whatever the title similarity" for a preprint against a publisher-DOI record, or the treatment of DBLP CoRR records); those sentences are resolver behaviour, NOT labelling guidance. In particular:
- a reviewer who judges two records to be the same publication object labels them `SAME`, even when the resolver would reject them as distinct (that disagreement is exactly what the evaluation measures);
- a reviewer who judges two records with near-identical titles to be different objects labels them `DIFFERENT`;
- identifiers, record classifications and venue labels shown in the queue are evidence for the reviewer to weigh, not instructions; when the evidence does not settle it, the label is `UNSURE`;
- no rule of this specification (title thresholds, year/venue rules, publication-type classes) defines a label. Labelling guidance for the reviewer comes only from the human (dataset-engineer packages the human's guidance in the dataset README).

**Version pairs (work-version semantics v1, human ruling H5, ER-5; replaces the ER-4 `VERSION:` rule).** The human's label always stands. The vocabulary means:
- `SAME` = in the reviewer's judgement, the same publication object (for example duplicate catalog records or formatting differences of one publication, or different arXiv revisions of one arXiv base);
- `DIFFERENT` = in the reviewer's judgement, distinct publication objects (for example a preprint and its published article, or a conference paper and its extended journal article) or different works;
- `UNSURE` = the reviewer finds the evidence insufficient.

A note starting `VERSION:` is an EXPLANATORY note only. It never converts or excludes a label: metrics use the label column as written (`Labels.effectiveLabel` is the identity since ER-5), and the validator reports no `VERSION:` finding (`Labels.versionRuleFindings` is always empty). The ER-4 rule that counted every `VERSION:` row as UNSURE is REMOVED.

**Validator** (read-only, writes nothing, exits nonzero on any finding):

```
ValidateLabels <queueDir> <labelsCsv> --split calibration
ValidateLabels <queueDir> <labelsCsv> --split held-out --freeze <freeze.json>
  --researcher-config <conf> --work-config <conf> --adjudicator-model <model version>
  --calibration-labels <csv> --calibration-report <json>
```

For calibration it prints counts per kind (pairs, labelled, unlabelled, SAME, DIFFERENT, UNSURE, each as labelled), the labels-file SHA-256 and every finding (row-specific, so the human can fix the file). It never prints a per-pair label. Held-out files are refused unless `Evaluation.verifyFreeze` passes: every freeze precondition is repeated against the actual freeze file, calibration labels and calibration report, with the current policy and the running code identity (ER-4, section 22.1; code identity `er-code-digest-v2` since ER-5).

**Decision (ER-4, extended in ER-5, m5): what is safe to report for held-out labels.** Only completeness: pairs, labelled and unlabelled per kind, and the labels-file SHA-256. The SAME / DIFFERENT / UNSURE distribution of held-out labels is NOT printed: a base rate of the held-out split is information that could steer policy development before the single held-out evaluation. Held-out validation findings are reported ONLY as aggregate counts per finding type (`HELD_OUT labels file: <n> finding(s) of type <TYPE>`, types in `Labels.FindingTypes`): no row number, pair ID or cell value of a held-out file is revealed before the authorized evaluation. This holds for `ValidateLabels --split held-out` and for the held-out evaluator (`Labels.readHeldOut`). The human locates the problem in their own file.

**Reader** (`Labels.readCalibration`). Fail closed: any finding rejects the file.
- Rejected:
  - an unknown pair ID;
  - a pair of the other split;
  - a duplicate row;
  - a label outside the vocabulary;
  - a labelled row without reviewer, uncertainty 1-3 or date;
  - uncertainty or date without a label;
  - a missing required column;
  - a modified queue (output SHA-256s are checked against the manifest).
- A blank label means unlabelled. The pair is listed in `unlabelled` and is not a negative.
- Every label records the queue version, the labels-file SHA-256 and the row number.

**Held-out labels** are read only by `Labels.readHeldOut`, which (since ER-5, m3) requires an `Evaluation.VerifiedFreeze`.
- Only `Evaluation.verifyFreeze` can create one: its constructor is private to `object Evaluation`, and it has no public `apply` or `copy`. `verifyFreeze` repeats every freeze precondition against the actual files (section 22.1) and the running code (24.1).
- A `FrozenPolicy.Verified` (from `FrozenPolicy.verify`, which checks a record against digests the CALLER supplies) no longer unseals anything: the `readHeldOut` overload that takes one always refuses ("does not unseal"). It is kept so that older callers fail closed rather than fail to compile.
- `FrozenPolicy.verify` checks a frozen-policy record: policy version, policy digest, queue version, calibration-labels SHA-256, frozen-at.
- ER-1 shipped a stub that always refused. ER-2 implements `FrozenPolicy.verify(record, currentPolicyVersion, currentPolicyDigest, queueVersion)`: it refuses unless the record's policy version and digest equal those recomputed from the configuration in force (and the ER runs' adjudicator model version), the queue version matches, both SHA-256 fields are 64 hex and `frozenAt` is an instant. The freeze file (now `er-policy-freeze-v3`, written create-only by `EvaluationMain freeze`) holds the record and the full policy descriptor; a descriptor that does not hash to the record's digest is rejected. Held-out labels never feed back into the policy. ER-3 hardened the freeze and the held-out evaluator (section 19.3; freeze `er-policy-freeze-v2` then), and ER-4 made both repeat every freeze precondition against the actual files and bound the held-out log to the freeze (section 22; `er-policy-freeze-v3`, reports `er-evaluation-report-v3`).

**Gold-set version:** `er-review-v1` plus the labels-file SHA-256(s) plus the reviewer(s).

---

## 14. Evaluation metrics (ER-2)

These are computed per entity kind, per match path, per stratum, and per split (calibration for development, held-out for the reported result).

**Labelled set.** Pairs with label SAME or DIFFERENT. UNSURE and unlabelled pairs are excluded from P/R/F1 and reported as counts and rates. They are never counted as negatives.

**Prediction per pair** (frozen policy):
- ACCEPTED is a positive prediction.
- REJECTED is a negative prediction.
- UNRESOLVED and CONFLICT are abstentions.
- NOT_GENERATED means no decision: a candidate-generation miss.

**Confusion matrix.** Rows are {ACCEPTED, REJECTED, UNRESOLVED, CONFLICT, NOT_GENERATED}; columns are {SAME, DIFFERENT}. UNSURE is a separate column.

**Definitions** (TP = ACCEPTED and SAME, FP = ACCEPTED and DIFFERENT):

| Metric | Definition |
|---|---|
| Precision | TP / (TP + FP) |
| Decided recall | TP / (TP + REJECTED and SAME) |
| End-to-end recall | TP / (all SAME, including abstained and NOT_GENERATED) |
| F1 | 2PR / (P + R), with end-to-end recall; decided-recall F1 also reported |
| Abstention rate | (UNRESOLVED + CONFLICT) / labelled; the conflict rate separately |
| Candidate-generation coverage | SAME pairs generated by blocking (MATCH_CANDIDATE or IDENTIFIER_GROUP) / all SAME pairs; the generation precision analogue separately |
| Classification metrics | on generated pairs only, conditional on generation |
| Per path | the path that made the decision; denominators are that path's decided pairs (precision) and the SAME pairs routed to it (recall) |

**Zero denominators.** A metric with a zero denominator is reported as `undefined (<reason>)`, never as 0 or 1. F1 is undefined if P or R is undefined, or if P + R = 0.

**Weighting.** Strata are sampled at different rates. Report:
- sample (unweighted) metrics;
- inverse-inclusion-probability weighted estimates, with weight = available / selected per (kind, stratum, split).

**Uncertainty.** Wilson 95% intervals for proportions.

**Threshold sensitivity.** Sweeps of accept, reject and the LLM band run on calibration labels only. Held-out is evaluated once, at the frozen thresholds.

**Error analysis.** At least ten FP and ten FN when available, each traced to its source records through `evidence`.

**Reviewer agreement.** With two or more reviewers: Cohen's kappa, with disagreements adjudicated by a human and recorded.

---

## 15. Core contract gaps / decisions

No core change is made in ER-1. Each gap below lists the work-within approach (preferred) and the exact minimal core change, if one is needed.

| # | Gap | Work within existing contracts? | Minimal core change (if wanted) | Additive / breaking | Recommendation |
|---|---|---|---|---|---|
| G1 | `EntityResolutionConfig` has ONE accept/reject pair and ONE LLM band for both entity kinds. It has no threshold version and no LLM budget. | Partly. Run researcher and work resolution as two invocations, each with its own config file whose `entityResolution` block holds that kind's thresholds and whose `policyVersion` names it (`er-resolution-v1.p0.researcher` / `.work`). The LLM budget becomes a policy constant. | Add `work: Option[KindBands] = None` (accept, reject, llmMin, llmMax) and `llmMaxPairsPerRun: Option[Int] = None` to `EntityResolutionConfig`, loaded from optional `entityResolution.work.*` keys with the same ordering check. The existing fields stay the researcher bands. | Additive (old configs stay valid; work resolution refuses to run without the block) | Use the interim two-invocation approach in ER-2. ROUTE-TO domain-engineer for the additive change before both kinds run in one job. |
| G2 | `MatchDecision` has no fields for entity kind, match path, raw score, threshold version, feature version, candidate pair ID or input digest. | Yes. `rulesFired` holds `path:`, `entity:`, `score=`, `features:`, `thresholds:` and `candidate:` entries (section 10.1); `provenance.supportRef` holds the candidate pair ID. | Optional fields `matchPath`, `entityKind`, `score`, `thresholdVersion`, `featureVersion`, `candidatePairId`, `inputDigest` (all `Option`, default None). | Additive | Work within for ER-2. Propose the additive fields later for query convenience. |
| G3 | `MatchDecisionId` includes `runId`, so a pair gets a new decision ID every run. | Yes (by design). Cross-run comparison uses `candidatePairId`. | none | - | No change. |
| G4 | `CanonicalResearcher` members are DBLP `AuthorMentionId`s only. | Yes. Source refs go in the module dataset `researcher-cluster-member`, pointed to by `memberSupportRef`. | (optional) `memberSourceRefs: Vector[StableRef]` | Additive | Work within. |
| G5 | The `sc-researcher` formula includes `policyVersion`. The anchor must be a DBLP mention, so a source-only cluster without ORCID cannot get a ResearcherId. | Yes. A module issued-ID registry keeps issued IDs across policy versions (10.3). v1 emits only clusters with a DBLP mention (the graph is DBLP-seeded). | none for v1 | - | Work within. Revisit if non-DBLP researchers enter the graph. |
| G6 | There is no canonical work entity or work-link record. | Yes. The canonical work is the DBLP WorkId, source works link through MatchDecisions, and the module dataset `work-cluster` lists them. | (if spark/storage need it) a `WorkLink(fromWorkId: WorkId, toRef: StableRef, matchDecisionId, policyVersion, runId, provenance)` record | Additive | Work within. Decide with spark-engineer and storage-engineer (via the orchestrator) whether a core record is needed. |
| G7 | There is no Semantic Scholar or repository-URL `IdentifierScheme`, no Semantic Scholar `SourceType`, and the signatures carry neither. No committed sample has them. | Rules specified (section 3), inactive; missing evidence stays missing. Repository URLs can be parsed module-locally from the DBLP sidecar `ee` / `urls` (DBLP side only). | `IdentifierScheme.SEMANTIC_SCHOLAR` (with the paper / author distinction like OpenAlex W/A) and `REPOSITORY_URL`, normalization rules in `IdentifierRules`, `SourceType.SEMANTIC_SCHOLAR`, and new WorkSignature / ResearcherSignature fields | Enum values additive. New signature fields change signature JSON and digests, so they need blocking-v2 / features-v2 (breaking for digest equality). | Defer until a dataset carries them (dataset-engineer). ROUTE-TO domain-engineer then. **Status (ER-5):** the module-local typed input `RunResolution --extra-identifiers` (`er-extra-identifier-v1`, section 24.6) is the documented, validated, provenance-carrying input path into the normal resolver, with end-to-end decision tests; the smallest additive core proposal is in 24.6. |
| G8 | features-v1 `arxiv.match` / `arxiv.conflict` compare normalized arXiv IDs that keep the `vN` suffix, so versions of one paper "conflict". | Yes. The ER conflict rule uses version-stripped bases module-locally; the features-v1 values are recorded unchanged. | In features-v2, compare version-stripped bases. | Breaking for features-v1 (new feature version) | A match-policy change for features-v2 (core code, domain-engineer implements). |
| G9 | There is no affiliation evidence for v1-eligible pairs (DBLP mentions carry none, so `affiliation.tokenJaccard` is always absent), no citation data, and no OpenAlex author-ID feature. | Yes. These stay missing and contribute 0. | (later) features-v2 with OpenAlex A equality as supporting evidence | Breaking (feature version) | Report as a limitation. |
| G10 | `hadoop-export-index-v1` (`_export/datasets.json`) is a Hadoop artifact format, not a core contract, but the builder must read it to check record counts. | Yes. A module-local reader of the JSON shape; no code dependency on hadoop. | A core `ExportIndex` contract | Additive | ROUTE-TO domain-engineer and hadoop-engineer (low priority). **Status (ER-4, review F11): OPEN, unchanged.** Reading `_export/datasets.json` (`hadoop-export-index-v1`) and the `_SUCCESS` markers remains a module-local reading of Hadoop artifact formats; no core contract exists for either. |
| G11 | blocking-v1 does not block name-order swaps or cross-script names. | Yes. Measured as candidate-generation misses (`R_SIMILAR_NAME_NOT_BLOCKED`, `NOT_GENERATED`). | blocking-v2 | Breaking (blocking version) | Evaluate on the coverage metric first. |
| G12 | `decidedAt` is a required instant, which would make outputs time-dependent. | Yes. Use the ER run manifest's `createdAt`. | none | - | No change. |

---

## 16. Risks and open questions

- **Small, homogeneous sample.** There are 15 DBLP works, all KDD 2023, and every work positive is DOI-linked (30 W_EXACT_ID pairs). Several strata have nothing available in the real data:
  - `W_SIMILAR_TITLE_NOT_BLOCKED`, `W_ID_CONFLICT_*`, `W_BLOCKED_CANDIDATE` and `R_SAME_FAMILY_NOT_BLOCKED` have 0 pairs;
  - `R_SIMILAR_NAME_NOT_BLOCKED` has 10.

  Work-path metrics for DETERMINISTIC and PROBABILISTIC cannot be estimated from this queue. A larger snapshot is needed (dataset-engineer).
- **Unblocked same-family pairs.** Every unblocked same-family researcher pair also has an ORCID conflict, so it lands in `R_ID_CONFLICT_OTHER`. Most of those are clear negatives with different given names.
- **Exact-ID labels.** Researcher positives come mostly from exact-ID groups. The reviewer sees the ORCIDs, so exact-ID precision is close to tautological. The informative pairs are the conflicts and the blocked candidates.
- **Undetected same-person leakage.** Split units use identity evidence only. A researcher on two works with no shared identifier could appear in both splits undetected. The audit found no shared display name in er-review-v1.
- **Caps.** The caps were adjusted once on availability counts, before any label (13.2). The adjustment is disclosed here.
- **Provisional policy.** Weights and thresholds are provisional, from domain reasoning. They must be calibrated on calibration labels and frozen before the held-out labels are read.
- **Greedy clustering.** Cluster results depend on the fixed edge order (9.1). Merges blocked by constraints go to review.

---

## 17. ER-2 implementation refinements (where the code refines sections 1-14)

Code: `scholarchain.entityresolution.resolve` (`Policy`, `Identifiers`, `Scorer`, `Adjudication`, `Resolver`, `Clustering`, `RunOutputs`, `RunResolution`) and `scholarchain.entityresolution.eval` (`Metrics`, `Evaluation`, `EvaluationMain`), plus `review.ValidateLabels`.

**Inputs (section 1).** In addition to every ER-1 check, the run fails closed when: the blocking run's `blocking.maxBlockSize` / `coauthorContextMaxTeamSize` differ from the kind config's `blocking` block; an exact-identifier group's status differs from the status derived from its complete verified membership (`ExactIdentifierGroup.deriveStatus`); a module-local extra identifier names an unknown ref.

**Paths (section 2).** A CONFLICT is recorded with path `EXACT_ID` (the identifier rules decide it). Exact-ID guard outcomes (UNRESOLVED) are also `EXACT_ID`. An LLM-band pair is `LLM_ADJUDICATED` only when the adjudicator returned output (valid or not); unavailability, timeout and budget keep path `PROBABILISTIC` with their reason code.

**Identifier rules (section 3).**
- Module-local typed input `ExtraIdentifier(ref, scheme, raw, source)` with schemes `SEMANTIC_SCHOLAR_PAPER` (40-hex), `SEMANTIC_SCHOLAR_CORPUS` (digits), `SEMANTIC_SCHOLAR_AUTHOR` (digits, supporting only) and `REPOSITORY_URL` (classified by the URL rule into DOI, arXiv base, HANDLE or plain URL). Invalid values are dropped and recorded (`invalid:<scheme>`); a scheme incompatible with the ref kind is dropped and recorded (`incompatible:<scheme>`). Real runs supply none, so these rules are inactive there (gap G7); they are tested on synthetic inputs.
- Corpus IDs and paper SHAs are separate schemes (disjoint values in different namespaces are not a conflict).
- New guard `ID_GROUP_INTERNAL_CONFLICT`: a verified identifier group two of whose members have disjoint values of another authoritative scheme (for example one ORCID group holding mentions with DBLP pids `1/1` and `2/2`). An exact-ID match through such a group is UNRESOLVED; the conflicting member pair itself is CONFLICT.
- DBLP-pid groups (`id-dblp-pid`) have no exact-identifier group record; their status is derived from the verified members.

**Score (section 6).** `title.exactEqual` = 0 and `venue.tokenJaccard` in [0.1, 0.5) fire a rule with 0 points (recorded, neutral). `work.doiEqual` = 1 without `position.absDiff` contributes nothing.

**Reason codes (section 8), added:** `ID_GROUP_INTERNAL_CONFLICT`, `LLM_ACCEPT_LOW_CONFIDENCE`, `LLM_TIMEOUT`, `LLM_CONFLICTING_EVIDENCE`, `CLUSTER_CONSTRAINT` (review items only).

**Clustering (section 9).**
- C4 (researchers, new): weak edges (PROBABILISTIC, LLM) are applied after all strong edges (EXACT_ID, DETERMINISTIC). A weak edge merges two clusters only if every pair of strong components in the merged cluster is directly linked by an ACCEPTED decision. This bounds closure through a chain of weak links. Works are a star around the DBLP anchor, so every attachment is already a direct comparison and C4 is not applied.
- ORCID split: when two clusters would both get `orcid:<iD>`, neither gets it; both use `sc-researcher` IDs and are UNRESOLVED.
- `identityStatus` also becomes UNRESOLVED for an ORCID split.

**Mapping (section 10).**
- `rulesFired` header, in order: `path:`, `entity:`, `features:features-v1`, `score:er-score-v1`, `thresholds:<policyVersion>`, `score=<raw>`, `scoreConfidence=<c>`, `candidate:<pairId>`, `generatedBy:<...>`, `group:<key>`...; then identifier, guard, deterministic, band and LLM rules; then every score contribution `w:<feature>:<bin>:<points>`.
- `decidedAt` is the run's `createdAt`. The run ID and creation time can be fixed by argument, so outputs are byte-identical for fixed inputs (tested).
- Issued-ID registry: `--issued-registry` reads earlier `issued-researcher-id` records. A cluster containing an issued anchor reuses that ID (the smallest if several, with SAME_AS links from the others citing the first decision on the path between their anchors). New IDs record basis `orcid` or `anchor`.
- HAS_EXTERNAL_ID links cite the first applied decision incident to the ORCID person ref.
- External IDs of a canonical researcher: every valid ORCID and DBLP pid of its members, taken from the source records with their provenance.

**LLM (section 11).** Output key `schemaVersion` (not `schema`). Validation also rejects duplicate keys and wrong JSON types; `citedFields` paths are dotted object paths, `features.<key>` for a feature. Closed LLM reason codes: `NAME_VARIANT`, `NAME_MISMATCH`, `SAME_COAUTHORS`, `DIFFERENT_COAUTHORS`, `SAME_WORK_SAME_POSITION`, `DIFFERENT_POSITION`, `TITLE_VARIANT`, `TITLE_MISMATCH`, `YEAR_MISMATCH`, `VENUE_MATCH`, `AFFILIATION_MATCH`, `INSUFFICIENT_EVIDENCE`. `identifiers` in the input are `<SCHEME>:<value>` and bare values of both sides. Failures are not cached. A pair with an authoritative conflict is refused before sending. The per-run budget (200) orders band pairs by `digest("er-llm-budget", pairId)`.

**Outputs (section 12).** One output directory per kind invocation, create-only, files read-only: `_manifest/run-manifest.json` (core RunManifest; parameters include the kind policy, `er.kindPolicyDigest`, `er.thresholdStatus=PROVISIONAL`, `er.adjudicatorModelVersion`), `<dataset>/part-00000.jsonl` for every dataset of section 12 (`work-cluster` for works; the researcher datasets for researchers), and `run-report.json` (`er-run-report-v1`: counts per generator, outcome x path, reason code, LLM, clusters, violations, review items, output SHA-256s; no wall-clock duration).

```
RunResolution --kind RESEARCHER|WORK --config <kind conf> --out <new dir> --code-revision <sha>
  [--run-id <id>] [--created-at <instant>] [--issued-registry <file>]
  [--tree-state clean|dirty|unknown] [--extra-identifiers <file>] <runDir> <runDir>
```
(`--tree-state` since ER-3, `--extra-identifiers` since ER-5, section 24.6.)

**Evaluation (section 14).**
- Predictions add `NOT_DECIDED` (generated by blocking but no decision, for example non-star pairs of an oversized group) next to `NOT_GENERATED`.
- Rates (`decisionCoverage`, `unresolvedRate`, `conflictRate`, `abstentionRate`) have SAME+DIFFERENT pairs as denominator. `generated*` metrics are classification on generated pairs; `candidateGenerationCoverage` = generated SAME / SAME.
- Weighted estimates use weight = available / selected of the pair's (kind, stratum, split); no Wilson interval for weighted values.
- Sweeps (calibration only): accept thresholds 0.01-0.99 above the current reject, and reject thresholds below the current accept, re-banding PROBABILISTIC and LLM-path pairs by their er-score-v1 confidence with the LLM band treated as UNRESOLVED; other paths keep their decision. A sweep never changes the policy.
- Errors: at most 10 FP (ACCEPTED and DIFFERENT) and 10 FN (SAME and REJECTED first, then SAME and abstained or not generated), in pairId order, real pairs only, with source context, evidence, rules and the reviewer's note.
- Commands: superseded by ER-3 (section 19.3). The held-out command also refuses ER runs not produced by the current kind policy (`er.kindPolicyDigest`) or produced from other input runs than the queue.

## 18. Real run er-run-v1 (accepted Phase 4 sample, PROVISIONAL p0, no labels)

Inputs: runs `run-fe8e4bec-...` (source) and `run-472320db-...` (blocking). Adjudicator `none-unavailable`. No extra identifiers.

| Kind | Candidates | ACCEPTED | REJECTED | UNRESOLVED | CONFLICT |
|---|---|---|---|---|---|
| RESEARCHER | 183 (170 IDENTIFIER_GROUP, 13 MATCH_CANDIDATE) | 174 (170 EXACT_ID ORCID, 3 DETERMINISTIC, 1 PROBABILISTIC) | 0 | 0 | 9 (EXACT_ID; 9 ORCID, 1 also DBLP pid) |
| WORK | 30 (IDENTIFIER_GROUP) | 30 (EXACT_ID DOI) | 0 | 0 | 0 |

- No pair reached the LLM band, so no pair was sent or left UNRESOLVED for want of an adjudicator in this sample. With the adjudicator unavailable, any band pair would stay UNRESOLVED.
- Researchers: 84 canonical researchers (one per DBLP mention cluster; 79 ACCEPTED, 5 CONFLICT), 82 `orcid:` IDs and 2 `sc-researcher` IDs, 10 HAS_EXTERNAL_ID links, no cluster violation, no ORCID split. Works: 15 work clusters (DBLP + OpenAlex + Crossref), all ACCEPTED.
- Operational review queue: the 9 CONFLICT decisions (for example a DBLP mention and the OpenAlex author at the same position of one DOI with different ORCIDs).

## 19. ER-3 revisions (code review REQUEST CHANGES; p0 revision 2)

Status: PROPOSED, needs match-policy review. Every item below was decided before any label existed; none was tuned on a label (no label exists).

### 19.1 Match-policy changes (p0 revision 2, a priori; disclosed old -> new)

**Superseded label (ER-4, section 22.4):** revision 2 is now labelled `p0r2`; the label `p0` is retired. The text below records the ER-3 state, when the label stayed `p0` (orchestrator decision then) and the threshold values were unchanged. The weights and rules changed, so the policy descriptor digest changed: no run, calibration report or freeze of p0 revision 1 matches revision 2.

| Item | Old (p0 revision 1, ER-2) | New (p0 revision 2, ER-3) | Reason |
|---|---|---|---|
| Researcher `coauthor.jaccard` bins | >= 0.5: +3.0; [0.2, 0.5): +1.5; (0, 0.2): +0.5; 0: -0.5, whatever `coauthor.shared` | the same bins only when `coauthor.shared` >= 2; with `coauthor.shared` < 2 or absent: > 0: +0.25, 0: -0.5 | A Jaccard of 1.0 over one shared coauthor (two-author papers) is weak evidence. With maximal name agreement (+4.5) plus one shared coauthor the score is s = 2.75, c = 0.939913 < 0.95 (the p0 researcher accept threshold), so no researcher ACCEPT without identifiers can rest on one shared coauthor. +0.25 (not 0) keeps "some coauthor overlap" above "no evidence". |
| Researcher same-work bonus (`work.doiEqual` = 1, `position.absDiff` = 0) | +3.0 always | 0 (rule `w:work.doiEqual=1&position.absDiff:eq0.0:+0.0:doi-group-duplicate`) when side A's verified DOI group is DUPLICATE; the -3.0 / -5.0 position penalties still apply | The deterministic rule already refuses a DUPLICATE DOI group (two DBLP works carry one DOI, so "same DOI, same position" need not be one author slot); the probabilistic path now respects the same status. The penalties are kept (conservative). |
| G-group guard for arXiv | no group guard for ARXIV matches | the arXiv base group (section 3) | F5: one arXiv base on two DBLP records (any versions) is a DUPLICATE group like a DOI. |
| Old-style DataCite arXiv DOI | `10.48550/arxiv.math.gt/0309136` failed arXiv validation (subject class lower-cased by DOI rules) and was compared as a DOI | the subject class is restored (`math.GT/0309136`) before validation | Bug found by test-engineer; a DataCite arXiv DOI is the arXiv identifier (section 3). |
| Exact-ID provenance rule | none | `id-source:<SCHEME>:<source A>+<source B>` per matched scheme (no outcome effect) | Exact-ID metrics by asserting source (19.4). |

### 19.2 Identity registry and uniqueness (F1, F2, F9)

Implemented as written in section 10.3. Tested: three runs p0 -> p0 (one work absent) -> p1 threshold label, where every issued ID survives unchanged and the absent anchor is carried forward and reported; the `orcid:` collision with the anchor present and absent; uniqueness findings; every malformed-registry form.

### 19.3 Freeze and held-out evaluation (F3, F4, F12)

**Code identity** (ER-3 form, SUPERSEDED by `er-code-digest-v2` in ER-5, section 24.1; v1 records are refused) (`CodeIdentity`, method `er-code-digest-v1`): `codeRevision` (`--code-revision`, also the run manifest's `codeRevision`), `treeState` (`--tree-state clean|dirty|unknown`, default `unknown`; an ATTESTATION by the caller, since the tool runs no git command) and `moduleCodeDigest`, which the tool computes itself from the code that is running: SHA-256 over the sorted `<path> <sha256>` lines of every file under `scholarchain/entityresolution/` in the module's code source (the compiled classes directory or the jar). Compiled output was chosen over source files because it is what actually runs and cannot be passed in wrongly; it covers every main-code change that changes the compiled output, and not test code, core or configuration (configuration is in the policy descriptor). A recompilation that changes the output changes the digest (conservative).

Run manifests record `er.codeDigest`, `er.codeDigestMethod`, `er.treeState`, `er.extraIdentifiersDigest` (digest over the sorted module-local extra identifiers; `ExtrasDigest`) and, as before, `blocking.maxBlockSize`. The policy descriptor (`er-policy-descriptor-v2`) adds every kind's blocking parameters (`blocking.version`, `blocking.maxBlockSize`, `blocking.coauthorContextMaxTeamSize`); `PolicyDescriptor.of(kinds, blocking, model)` and `ofLoaded(loaded, model)`.

**Calibration** (`EvaluationMain calibrate <queueDir> <calibrationLabels.csv> <outReport.json> <erRunDir> <erRunDir>`): one ER run per kind; each run's manifest must reproduce its `er.kindPolicyDigest` with the current code; the runs must share one code identity, which must be the running code, and one extra-identifier digest. The report (`er-evaluation-report-v3` since ER-4, which adds `treeStateSource`; `er-evaluation-report-v2` in ER-3) records the combined policy digest, the adjudicator, the code identity and the extra-identifier digest.

**Freeze** (`EvaluationMain freeze --queue DIR --researcher-config FILE --work-config FILE --adjudicator-model M --calibration-labels FILE --calibration-report FILE --frozen-at INSTANT --out FILE`), create-only. Refused unless:
- the calibration labels file passes `Labels.readCalibration` against THIS queue and has at least one label (so `/dev/null`, a header-only file and a held-out file are refused);
- the calibration report is a CALIBRATION report of the current report schema (`er-evaluation-report-v3` since ER-4) for this queue version, produced from exactly this labels file (SHA-256), with the policy digest recomputed now from the two configuration files and the adjudicator model version, and the same adjudicator;
- the report's code identity is the running code.
The freeze file (`er-policy-freeze-v3` since ER-4; `er-policy-freeze-v2` in ER-3) records the calibration report SHA-256, the code identity and the extra-identifier digest, and since ER-4 also the bound held-out log (`heldOutLog`) and `treeStateSource` (section 22).

**Held-out** (ER-3 form, superseded in part by section 22: `--log-dir` is removed, the log is bound to the freeze, every freeze precondition is repeated, and the report is written before the log entry). (`EvaluationMain held-out --queue DIR --held-out-labels FILE --freeze FILE --researcher-config FILE --work-config FILE --calibration-labels FILE --calibration-report FILE --log-dir DIR --out FILE [--acknowledge-repeat REASON] <erRunDir> <erRunDir>`). Held-out labels stay sealed unless:
- the freeze record verifies against the current policy digest (configuration, blocking parameters, ER runs' adjudicator) and this queue version;
- the calibration labels file still has the frozen SHA-256 and still passes `Labels.readCalibration`, and the calibration report still has the frozen SHA-256 (re-checked at held-out time);
- every ER run (exactly one per kind) was produced by the current kind policy from the queue's input runs, with the frozen code revision, `er.treeState` = `clean` (and the freeze's tree state is `clean`), the frozen module code digest (which must also be the running code), the configuration's `blocking.maxBlockSize` and the frozen extra-identifier digest;
- the append-only evaluation log `DIR/held-out-evaluations.jsonl` (`er-held-out-evaluation-log-v1`; sequence numbers checked, so an edited log is refused) has no earlier held-out evaluation of this queue version, unless `--acknowledge-repeat <non-blank reason>` is given; a repeat is then the FIRST note of the report and `repeatAcknowledgement`, and printed as a WARNING.
The report is written create-only FIRST, and only then is the evaluation appended to the log (queue, policy, digests, freeze-file SHA-256, labels SHA-256s, run IDs, report path and SHA-256, time, acknowledgement), so a log entry never names a missing report (ER-4, section 22.5; the ER-3 order, log before report, is superseded). The report records the freeze-file SHA-256 and the calibration-report SHA-256. Since ER-4 the log is the one bound to the freeze file and `--log-dir` no longer exists (22.3).

**Human-enforced rule.** One freeze per queue version, and one held-out evaluation per freeze, is a HUMAN rule. The tooling enforces what it can (create-only freeze files and reports, the evaluation log with an explicit, reported acknowledgement for repeats); it cannot stop a human from deleting a log or freezing twice into different files.

Tests (module): freeze refuses held-out, `/dev/null`, header-only and other calibration labels; refuses a non-report, a report of another digest, and a changed configuration; held-out re-checks the calibration labels and report SHA-256s; the log refuses a second evaluation without acknowledgement, a blank reason and an edited log; held-out refuses dirty / unknown trees, another code revision and a missing kind; `readHeldOut` refuses a `Verified` of another queue version (F12).

### 19.4 Exact-ID metrics by asserting source

`KindReport.byIdSource`: one metric block per `<SCHEME>:<source A>+<source B>` over EXACT_ID-path pairs (from the `id-source:` rules), for example `ORCID:DBLP+OPENALEX` or `DOI:CROSSREF+DBLP`, so the precision of identifiers asserted by DBLP, OpenAlex, Crossref or ORCID can be read separately.

### 19.5 LLM cache and provenance (F6, F7)

As written in sections 11 (failures not cached; every hit re-validated) and 12 (provenance on every module dataset record). `Adjudication.run` takes the record provenance (`entity-resolution.adjudicate`).

---

## 20. Work versions: DECIDED by human ruling H5 (2026-11-09); introduced under p0r3 (section 24.3), corrected in p0r4 (24.10), p0r5 (24.11) and p0r6 (25.2), in force unchanged under p0r7 (26.3 renames only the provisional rule's LLM rule strings)

**Year and venue (human ruling, 2026-11-09, second set; replaces the ER-6 interpretation):** year or venue disagreement alone is neither proof of sameness nor of distinct versions: the ordinary rules decide (so duplicate catalog records with differing years or venue spellings can be ACCEPTED through a shared publisher DOI or the other rules). Year AND venue disagreement together, with a highly similar title and no exact-identifier match, may justify UNRESOLVED under a documented PROVISIONAL rule. Since p0r6 that rule is named for what it is: reason code `WORK_YEAR_AND_VENUE_DISAGREE`, rule `guard.work-provisional:year-and-venue-disagree` (section 25.2). It is NOT established version identity and no longer uses `WORK_VERSION_POSSIBLE`.

**This section and sections 24.3, 24.11 and 25.2 describe resolver behaviour. They are not labelling guidance (section 13.6).**

The human architect decided work-version semantics v1: **distinct publication objects are distinct works** (preprint vs published article; conference paper vs extended journal article). Different arXiv revisions of one arXiv base remain ONE preprint work; formatting differences and duplicate catalog records of one publication never create distinct works; year or venue disagreement alone never establishes a version relationship; uncertain evidence stays UNRESOLVED; no `VERSION_OF` link is created (core has none). This is Option B below without its optional link record. The implementation, the evidence definitions and the outcomes are in section 24.3; the label semantics (the `VERSION:` rule is removed) in section 13.6. The text below records the pre-ruling state (ER-3 / ER-4, p0 / p0r2) as history.

**p0 / p0r2 behaviour before the ruling (history; superseded by p0r3):**
- arXiv versions (`vN`) of one arXiv ID are one arXiv base (gap G8) and match as EXACT_ID, unless the arXiv base group is DUPLICATE or CONFLICT (G-group, 19.1), for example two DBLP records of one base.
- Two different DOIs are a DOI CONFLICT (a DataCite arXiv DOI `10.48550/arxiv.*` is the arXiv identifier, not a DOI); a published version and another published version with a different DOI therefore never merge, while an arXiv preprint and its published version can (no DOI on the preprint side).
- Two DBLP works never merge (DBLP_DUPLICATE_CANDIDATE, section 9.2).
- A source work and a DBLP work without any shared or conflicting identifier are scored by er-score-v1; a published version and its preprint with the same title, authors and year can be ACCEPTED by the deterministic rule or the score.
- Labels (ER-4 rule, REMOVED in ER-5): a version pair was labelled UNSURE with uncertainty 3 and a `VERSION:` note and excluded from P/R.

**Option A: one work** (not chosen). Versions are one canonical work; DBLP stays the anchor.
- Change: allow a versions link across a DOI conflict only for an explicit version relation (DataCite `IsVersionOf` / `HasVersion`, arXiv DOI of a published DOI, DBLP `informal publication` vs proceedings), never on similarity alone.
- Needs a version-relation source (not in v1 data) and a canonical work record able to hold several DOIs (gap G6).
- Labels: version pairs become SAME.

**Option B: distinct works** (CHOSEN by ruling H5, without a link record; the guard as implemented is section 24.3, which refines the proposal below).
- Guard to add (proposed name `G-version`, reason code `WORK_VERSION_DISTINCT`): a WORK pair is never ACCEPTED, on any path including EXACT_ID via an arXiv base, when there is evidence of different versions, namely any of (i) DOIs on both sides that differ (already CONFLICT), (ii) one side a preprint (arXiv / `10.48550/arxiv.*` DOI, DBLP `journals/corr`) and the other side a non-preprint venue, (iii) `year.absDiff` >= 1 together with `venue.tokenJaccard` < 0.1. Outcome: UNRESOLVED with `WORK_VERSION_DISTINCT`, so it goes to review, and an optional `VERSION_OF` link record (module dataset; core has none, gap G6).
- arXiv versions of one ID (`v1`, `v2`) would still be one work (same preprint).
- Labels: version pairs become DIFFERENT, with a `VERSION:` note kept for analysis.

Either option was a match-policy change (new threshold-set/policy label, recorded calibration run, review). The chosen option is implemented under the new label p0r3 (24.2); the `VERSION:` exclusion rule no longer exists.

### 19.6 Test-engineer findings (D1-D3) and adjudicator documentation

- D1 (CONFIRMED, fixed): `IdRules.arxivOfDoi` received the DOI lower-cased by `Normalize.doi`, so `10.48550/arXiv.math.GT/0309136` became `math.gt/0309136`, failed the old-style arXiv pattern and was compared as a DOI (DOI_CONFLICT against the published DOI). The subject class is now restored before validation (19.1).
- D2 (CONFIRMED, SPEC fixed): the Semantic Scholar match/conflict reason codes were emitted but missing from section 8; section 8 now lists them. The code is unchanged.
- D3 (CONFIRMED, fixed): `modelOrPromptVersion` = `er-adjudicate-prompt-v1:<model>` must be a core label (at most 64 characters), so a model version may have at most 40 characters (`Adjudication.MaxModelVersionLength`). A longer (or non-label) model version makes the adjudicator UNAVAILABLE (`LLM_UNAVAILABLE`, nothing sent), so every produced decision passes the core codec.
- Section 11's output example now uses the implemented key `schemaVersion`.
- Adjudicator of every real run: `none-unavailable` (`Adjudicator.Unavailable`), recorded in each run manifest as `er.adjudicatorModelVersion` and in each run report (`llm.adjudicatorModelVersion`). This is the value for `ValidateLabels --adjudicator-model` and `EvaluationMain freeze --adjudicator-model`.

## 21. Real run er-run-v2 (ER-3, p0 revision 2, PROVISIONAL, no labels)

Same inputs as er-run-v1 (source `run-fe8e4bec-...`, blocking `run-472320db-...`), adjudicator `none-unavailable`, no extra identifiers, `--code-revision 33fe10bf...` with `--tree-state dirty` (the module is uncommitted in the scratch clone, so these runs can never be used for held-out evaluation). Runs `run-60c562b8-...` (RESEARCHER, kind digest `8340cf00...`) and `run-22afbc76-...` (WORK, kind digest `6385fce1...`).

- Outcomes per kind x path are identical to er-run-v1 (section 18): RESEARCHER 183 decisions (170 EXACT_ID ORCID ACCEPTED, 3 DETERMINISTIC, 1 PROBABILISTIC ACCEPTED with `coauthor.shared` = 7, 9 CONFLICT); WORK 30 EXACT_ID DOI ACCEPTED. The only per-pair change is the informational score confidence of one CONFLICT (0.999797 -> 0.996827: one shared coauthor, p0 revision 2).
- Exact-ID by asserting source: ORCID CROSSREF+DBLP 82, DBLP+OPENALEX 78, DBLP+ORCID 10; DOI CROSSREF+DBLP 15, DBLP+OPENALEX 15.
- Registry: 84 entries (82 `orcid`, 2 `anchor`), none carried (no prior registry given), no collision, no absent anchor. No LLM band pair. Operational review queue: the 9 CONFLICT decisions.
- The frozen evaluation queue er-review-v1 is reproduced byte-identically by the ER-3 builder (`p5/review/er3-queue-repro`, all four files `cmp`-identical).

## 22. ER-4 revisions (code-review re-review REQUEST CHANGES)

Status: PROPOSED, needs match-policy review. Nothing was tuned; no label exists.

### 22.1 A hand-written freeze file cannot unseal held-out labels (Major 1)

`Evaluation.verifyFreeze(queue, configs, model, freeze, calibrationLabels, calibrationReport)` repeats EVERY `freeze()` precondition against the ACTUAL files. The held-out evaluator and `ValidateLabels --split held-out` both use it. Held-out labels stay sealed unless all of these hold:
- The freeze file parses as `er-policy-freeze-v3` and its descriptor hashes to its digest.
- Its descriptor EQUALS the descriptor recomputed now from the two configuration files (blocking parameters included) and the adjudicator model version.
- Its record verifies against the current combined policy version and digest and this queue version (`FrozenPolicy.verify`).
- The calibration labels file has the frozen SHA-256, passes `Labels.readCalibration` against this queue, and has at least one label.
- The calibration report has the frozen SHA-256 and passes every freeze check. It must be an `er-evaluation-report-v3` CALIBRATION report of this queue version, produced from exactly these labels, with the current policy digest and this adjudicator. It must record a code identity and an extra-identifier digest, and they must equal the freeze's.
- The freeze's code identity is the running code: the digest method and the digest (`er-code-digest-v1` in ER-4; since ER-5 `er-code-digest-v2`: module, core and library digests, section 24.1).

A forged file that states exactly what `freeze()` would have stated is equivalent to a real freeze, which is intended: the checks concern content, not authorship. `ValidateLabels --split held-out` now also needs `--calibration-labels` and `--calibration-report`, checks the code identity, and prints completeness counts only (section 13.6, decision).

Tests (module, `EndToEndSuite`): the hand-written freeze cases are
- header-only labels with a junk report;
- header-only labels with a real calibration report;
- other calibration labels than the report's;
- the held-out file named as calibration labels;
- a forged code digest;
- a held-out report named as the calibration report.

Two controls must pass: a consistent forged freeze, and a consistent freeze on other real calibration labels. The `ValidateLabels` held-out run must print no label distribution, must refuse forged code or labels, and must require the new options.

### 22.2 Code digest over core (Major 2): RESOLVED in ER-5 (section 24.1); the text below is the ER-4 state

The planned change was to extend the code digest to the compiled `scholarchain/core/` classes, located from the code source of `scholarchain.core.validation.Normalize`, as method `er-code-digest-v2`. It is **not implemented**.

The rewrite of `resolve/CodeIdentity.scala` was blocked by the `guard-dangerous.sh` hook. The orchestrator ruled that the action stays stopped and that this file is not written by any tool until the human rules. Everything that needs a `CodeIdentity` change is deferred with it (for example a `treeStateSource` field on `CodeIdentity`; section 22.6 labels the tree state elsewhere).

ER-4 state (`er-code-digest-v1`, superseded by 24.1): the digest covered only the module's compiled `scholarchain/entityresolution/` files. It does NOT see core's decision logic (`CandidateFeatures`, `NameFold`, `Similarity`, `IdentifierRules`, `Normalize`, codecs). A change to core's compiled code between calibration and held-out evaluation is therefore detected only through `codeRevision`, which is a caller-supplied git commit, together with the attested tree state.

### 22.3 The held-out log is bound to the freeze (Major 3)

- At freeze time the freeze records `heldOutLog`: the absolute real path of `held-out-evaluations.jsonl` in the real directory of the freeze file.
- The held-out evaluator has no `--log-dir` (removed from the CLI and from `evaluateHeldOut`). It uses only that log, and refuses in two cases:
  - a freeze that names no log;
  - a freeze file that is no longer in the directory of its recorded log (copied or moved).
- A fresh directory therefore never resets the repeat check. Several freezes written into one directory share one log, so the repeat check also spans them.
- Residual limits (HUMAN-ENFORCED):
  - deleting or truncating the log;
  - writing a second freeze for the same queue version into another directory;
  - editing the log's last entries consistently.

  The tool cannot prevent any of these: one freeze per queue version and one held-out evaluation per freeze remain human rules (19.3).

### 22.4 Threshold-set relabel `p0` -> `p0r2` (Major 5; orchestrator decision, the human may overrule)

| Item | Old | New |
|---|---|---|
| Threshold-set label | `p0` (named revision 1 in ER-2 and revision 2 in ER-3) | `p0r2` (= p0 revision 2); `p0` is RETIRED: `LoadedPolicy.load` refuses a configuration file whose threshold set is `p0` (`KindPolicy.RetiredThresholdSets`) |
| Kind policy versions | `er-resolution-v1.p0.researcher` / `.work` | `er-resolution-v1.p0r2.researcher` / `.work` |
| Combined policy version | `er-resolution-v1.p0` | `er-resolution-v1.p0r2` |
| Files | `policy/er-resolution-v1.p0.{researcher,work}.conf` | `policy/er-resolution-v1.p0r2.{researcher,work}.conf` |
| Threshold values, weights, rules | p0 values, revision 2 rules | unchanged (PROVISIONAL) |

- The old `p0` files are kept BYTE-IDENTICAL as history, because the er-run-v1 and er-run-v2 manifests cite their SHA-256s (`configHash`): researcher `efcd5562...7690`, work `d4bba1d0...9224`. They are marked SUPERSEDED here, not in the files, since a header would change those SHA-256s.
- The code refuses the old files, so they can never produce a run again.
- Removing the files would need a Bash delete, which the orchestrator's ruling for this work order excludes; it is left to the human.
- The kind policy digest changes, because the policy version is in the descriptor. Decisions do not change.

### 22.5 Held-out report before log entry (Minor 7)

- The held-out report is written create-only BEFORE its log entry is appended, so a log entry always names an existing report with its SHA-256.
- If the append fails, the evaluation fails with `HELD-OUT REPORT <path> WAS WRITTEN BUT NOT LOGGED in <log>`. The evaluation still counts, and the human records it in the log by hand.
- Tests use an injectable appender (`evaluateHeldOut(..., append = ...)`, default `Evaluation.appendLog`). One test has the append fail and checks the report on disk, the error and the still-empty log. Another records that the report exists, with the logged SHA-256, at the time of the append.

### 22.6 Attested tree state is labelled (Minor 8)

The tree state is always the caller's attestation (`--tree-state`); the tool runs no git command and cannot verify it. It is labelled `attested-by-caller` (`ErVersions.TreeStateSource`) in four places:
- run manifests (`er.treeStateSource`);
- the run report notes;
- calibration and held-out reports (`treeStateSource`);
- the freeze record (`treeStateSource`).

### 22.7 Other items

- **Minor 9:** `RunResolution --kind WORK --issued-registry ...` is refused. The registry applies to RESEARCHER runs only.
- **F11:** reading `_export/datasets.json` / `_SUCCESS` remains OPEN with no core contract (gap G10, section 15), unchanged.
- **Section 11:** the 40-character model-label cap is now stated there.

## 23. Real run er-run-v3 (ER-4, threshold set p0r2, PROVISIONAL, no labels)

- **Inputs:** the same as er-run-v2: source `run-fe8e4bec-...`, blocking `run-472320db-...`.
- **Settings:** adjudicator `none-unavailable`; no extra identifiers; `--code-revision 33fe10bf...` with `--tree-state dirty` (attested; the module is uncommitted in the scratch clone, so these runs can never be used for held-out evaluation); no `--issued-registry`.
- **Runs:**
  - `run-d3686452-...` (RESEARCHER, `er-resolution-v1.p0r2.researcher`, kind digest `628ee0a0...4d70`);
  - `run-08b9d9a6-...` (WORK, `er-resolution-v1.p0r2.work`, kind digest `46501d67...2179`).
- **Code digest:** `er-code-digest-v1` `06d40270...0bb0`.
- **Compared pair by pair with er-run-v2:** the same 183 RESEARCHER and 30 WORK candidate pairs. For every pair the outcome, path, confidence, reason codes, features and rules are identical (rules compared excluding the `thresholds:` label, which changes from `p0` to `p0r2`).
  - RESEARCHER: 170 EXACT_ID ORCID ACCEPTED, 3 DETERMINISTIC ACCEPTED, 1 PROBABILISTIC ACCEPTED, 9 CONFLICT.
  - WORK: 30 EXACT_ID DOI ACCEPTED.
  - No LLM band pair. Operational review queue: the 9 CONFLICT decisions.
  - Clusters: 84 canonical researchers (79 ACCEPTED, 5 CONFLICT) and 15 work clusters, as before.
- **Identifier change:** the 2 anchor-based `sc-researcher:` IDs differ from er-run-v2, because `ResearcherId.scholarChain` includes the policy label and no prior registry was passed. The 82 `orcid:` IDs are unchanged.
  - Neither scratch run issued an ID of record.
  - A run that continues an issued registry must pass `--issued-registry` (10.3), which keeps every issued ID.

## 24. ER-5 revisions (human rulings H5, 2026-11-09; code review Major 2 and minors m2-m6)

Status: PROPOSED, needs match-policy review. Every policy item below was decided a priori; no label exists and nothing was tuned. The human rulings are NOT acceptance of this candidate or its provisional policy.

### 24.1 Code identity `er-code-digest-v2` (Major 2)

The freeze, every calibration report and every ER run record a `CodeIdentity` that the TOOL computes from the classes actually loaded (`CodeIdentity.current`, `CodeIdentity.runningFindings`):

| Component | Located from | Hashed | Manifest key |
|---|---|---|---|
| module | the code source (classes directory or jar) of the loaded class `CodeIdentity` | every file under `scholarchain/entityresolution/` | `er.codeDigest` |
| core | the code source of each loaded anchor class `CodeIdentity.CoreAnchors`: one or more per core package (`validation.Normalize`, `validation.IdentifierRules`, `blocking.CandidateFeatures`, `Similarity`, `NameFold`, `Blocking`, `CandidateBlockMembers`, `ResearcherSignature`, `WorkSignature`, `id.Hashing`, `id.SourceRefs`, `model.MatchDecision`, `model.ExactIdentifierGroup`, `json.ScholarJson`, `json.Wire`, `config.ConfigLoader`, `enums.MatchOutcome`, `provenance.Provenance`, `schema.SchemaVersion`, `time.TimeWindow`) | every file under `scholarchain/core/` of each such code source; each anchor's own class file must be one of the hashed files (fail closed otherwise) | `er.coreCodeDigest` |
| libraries | the jars of the loaded anchor classes of uPickle, ujson, Typesafe Config, the Scala library and the Scala 3 library | every file of each jar | `er.libraryDigest` |

- Digest per code source: SHA-256 over the sorted `<path> <sha256>` lines (tags `er-code-digest-v2/module`, `/core`, `/library`); several code sources are combined in sorted order (`/core-roots`, `/library-roots`). The method label `er-code-digest-v2` is recorded as `er.codeDigestMethod` and in `CodeIdentity.method`.
- **Core coverage:** EVERY core package is covered, because the whole `scholarchain/core/` tree of the code source is hashed; no core package is excluded. That includes normalisation and identifier rules (validation), features, similarity, name folding, blocking, signatures and membership (blocking), identifiers (id), records (model), codecs (json), configuration loading and the threshold ordering rule (config), enums, provenance, schema versions and time windows.
- **What the binding does not depend on:** the caller's `--code-revision` and the attested `--tree-state` are RECORDED (and held-out evaluation still requires an attested `clean` tree as an additional condition), but `runningFindings` compares only the method and the three computed digests. A forged revision or tree state cannot make other code pass, and the binding holds without them.
- **All decision-affecting policy and configuration inputs** are bound by the freeze through the policy descriptor (`er-policy-descriptor-v2`, its digest is the freeze's `policyDigest`): the canonical decision-relevant content of both configuration files (each kind's `policyVersion`, threshold set, accept / reject / LLM band, and `blocking.version`, `blocking.maxBlockSize`, `blocking.coauthorContextMaxTeamSize`), the policy constants, every weight, the rule ladder (including the p0r3 rules), the prompt version and the prompt text SHA-256, and the adjudicator model version. The extra-identifier digest is bound separately (`extraIdentifiersDigest`), as are the calibration labels and calibration report SHA-256s. The configuration files' other keys are non-secret placeholders that entity resolution never reads; the SHA-256 of the whole file is still recorded in each run manifest (`configHash`).
- **Refusals:** a record with method `er-code-digest-v1` or without core or library digests is never the running code; `calibrate`, `freeze`, `verifyFreeze`, `ValidateLabels --split held-out` and `held-out` refuse it, and `held-out` also refuses every ER run whose `er.codeDigestMethod`, `er.codeDigest`, `er.coreCodeDigest` or `er.libraryDigest` differs from the freeze.
- **CLOSED in ER-7 (specific human authorization H7-A1, `er-code-digest-v3`, section 25.4).** The two residual limits below were documented in ER-6 and are now closed: class shadowing is detected for every hashed module and core class, and the bytes of every configuration resource are bound. The text is kept as the ER-6 record.
- **Residual limits (ER-6, m-5, documented rather than closed then: closing them needed a change to `CodeIdentity.scala`, whose specific authorization H5-A1 was used up):**
  - **Class shadowing of non-anchor classes:** only the anchor classes are checked to come from the hashed code source. A non-anchor `scholarchain/core/**` or `scholarchain/entityresolution/**` class could be shadowed by a same-named class from another classpath entry that precedes the hashed one; the digest would still describe the hashed tree, not the shadowing class. The proposed closure: for every hashed `.class` file, check that the class loader's `getResource` resolves it inside the hashed code source.
  - **Core `reference.conf`:** core's `reference.conf` lies outside `scholarchain/core/` and is not hashed. It can only supply configuration defaults; every decision-relevant value that configuration loading produces (thresholds, policy versions, blocking parameters) is bound through the policy descriptor of the loaded values, so a changed default that alters a decision changes the policy digest.
- **Residual limits (stated honestly):** the JDK itself is not hashed; a recompilation that changes the compiled output (for example reformatting, which changes line-number tables) changes the digests, which is conservative; the digests prove which compiled code ran, not which source revision produced it (that remains the recorded, attested `codeRevision`).
- **Tests:** `CodeDigestSuite` ("the running core digest is computed from the code source of the loaded core classes"; "altering one core class file (normalisation or features) changes the core digest": a copy of the running core classes in a temporary classpath directory digests equally, and altering one byte of `Normalize$.class`, `CandidateFeatures$.class`, `NameFold$.class` or `IdentifierRules$.class`, or removing or adding a file, changes it; "an identity is the running code only if method and all three digests match"); `EndToEndSuite` ("ER-5 Major 2: runs and freezes bind the running module, core and library code"; "ER-5 Major 2: a freeze recording other core code is refused by verifyFreeze and held-out"; "ER-5 Major 2: held-out refuses ER runs that recorded other core code or libraries").

### 24.2 Policy versions: `p0r2` -> `p0r3`; run history

| Item | Old | New |
|---|---|---|
| Threshold set | `p0r2` (ER-4) | `p0r3` (ER-5); `p0r2` SUPERSEDED and RETIRED for new runs |
| Kind policy versions | `er-resolution-v1.p0r2.{researcher,work}` | `er-resolution-v1.p0r3.{researcher,work}` |
| Files | `policy/er-resolution-v1.p0r2.{researcher,work}.conf` (kept byte-identical: `5032c705...0bd9`, `46596fab...97c3a`) | `policy/er-resolution-v1.p0r3.{researcher,work}.conf` (`308da568...a998`, `c89adf9a...0c57`) |
| Thresholds | p0 values | unchanged (PROVISIONAL) |
| Rules | p0 revision 2 | plus the work-version guard (24.3) and the common-name cap (24.4) |
| Retired labels | `p0` | `p0`, `p0r2`, in ANY casing (`P0`, `p0R2`, ...), refused by every loader (24.5, m6) |

- `p0r2` stays the recorded version of the provisional revision the er-run-v3 decisions cite; the meaning of no earlier label is changed.
- **er-run-v1, er-run-v2 and er-run-v3 are superseded fresh-registry experiments.** None was given a prior registry, so none demonstrates identifier continuity, and none issued an identifier of record.
- **Continuity is demonstrated by er-run-v4** (24.8), the first run given a prior registry: the er-run-v3 researcher output `issued-researcher-id` (schema `er-issued-researcher-id-v2`, validated by `IssuedResearcherId.validate` before use: accepted). Every one of its 84 entries is carried (`basis` = `reused`, original `policyVersion` `er-resolution-v1.p0r2.researcher` and `issuedRunId` `run-d3686452-...`), and every issued ID is identical.
- Tests of carry-forward and stability across policy changes (real data cannot remove an anchor without another input, so no real-data run of that is fabricated): `ClusteringSuite` "ER-5: a p0r2 registry continues under p0r3 (real decisions); absent anchors carried" and "F1: the registry is cumulative; p0 -> p0 -> p1 never rewrites an issued ID"; `EndToEndSuite` "ER-5: a run under p0r3 with the prior registry keeps every issued ID (end to end)".

### 24.3 Work-version semantics v1 (human ruling H5; introduced under p0r3; as revised in 24.10 and 24.11 it is in force under p0r5)

**Resolver behaviour, not labelling guidance (section 13.6).** **p0r6 (ER-7, section 25.2) extends the evidence below with DBLP record classifications, names the year-and-venue rule separately and treats contradictory records as mixed.** **p0r5 revision (ER-6, M-1, section 24.11) overrides the title condition below for DISTINCT:** identifier-type distinctness (one side preprint-only by identifier, the other with a publisher DOI) is DISTINCT and REJECTED `WORK_VERSION_DISTINCT` WHATEVER the title similarity (the reason records the band: `title-similar` >= 0.9, `title-dissimilar`, `title-absent`). The title condition now applies only to the POSSIBLE (identifier-less partial) rules. The text and table below are the p0r3 form.

Distinct publication objects are distinct works: a preprint and its published article; a conference paper and its extended journal article. Different arXiv revisions of one arXiv base remain ONE preprint work. Formatting differences and duplicate catalog records of one publication never create distinct works. Year or venue disagreement alone never establishes a version relationship. No `VERSION_OF` link is created (core has none; none is invented).

Evidence (`WorkVersions.of`, WORK pairs only; every condition requires `title.tokenJaccard` >= 0.9, present, so two dissimilar records are simply different works decided by the ordinary rules):

| Level | Evidence | Outcome |
|---|---|---|
| DISTINCT (complete) | one side is a preprint by identifier (an arXiv identifier, including a DataCite `10.48550/arxiv.*` DOI, or a preprint-server DOI with prefix `10.1101/`, `10.2139/`, `10.21203/`, `10.20944/`, `10.36227/`, `10.31219/`, `10.31234/`, `10.31235/`, `10.31222/`, and NO publisher DOI), and the other side carries a publisher DOI | **REJECTED**, `WORK_VERSION_DISTINCT`, rule `guard.work-version:distinct:preprint-vs-publisher-doi`, on EVERY path including EXACT_ID (an arXiv identifier shared by both records does not make them one publication object); the shared identifier stays recorded (`ARXIV_MATCH`) |
| POSSIBLE (partial) | one side a preprint by identifier or by record (no DOI or arXiv identifier, but a DBLP `journals/corr/` key or a preprint venue token: corr, arxiv, biorxiv, medrxiv, ssrn, techrxiv, preprint(s)), the other published by identifier or by venue (no identifier, a non-preprint venue), not both by identifier; OR, without any exact-identifier match, `year.absDiff` >= 1 together with `venue.tokenJaccard` < 0.1 (both present) | never ACCEPTED: an accepting or LLM-band outcome becomes **UNRESOLVED**, `WORK_VERSION_POSSIBLE` (accept codes dropped, rule `guard.work-version:possible:<reason>`); a REJECTED / UNRESOLVED outcome keeps its outcome and records the rule |
| authoritative conflict | two different publisher DOIs (for example conference vs journal) | **CONFLICT** (decided first, unchanged): only a human can tell which DOI belongs to which object |
| NONE | anything else, including missing evidence | the ordinary rules |

- **Preprint DOI vs publisher DOI (ER-5b fix, 24.10):** on a DISTINCT pair, a side whose only DOIs are preprint-server DOIs against a side with a publisher DOI is evidence of distinctness, NOT an authoritative DOI conflict: the DOI disjointness is removed from the conflicts (rule `exact-id.DOI.preprint-vs-publisher:version-evidence`) and the pair is REJECTED `WORK_VERSION_DISTINCT`. Without version evidence (for example dissimilar titles), or with a publisher DOI on both sides, the disjoint DOIs stay `DOI_CONFLICT` / CONFLICT; every other scheme's conflict is unaffected.
- **LLM:** version-evidenced pairs are never sent (the guard runs before the band); as defense in depth an LLM accept for such a pair is overridden (`guard.work-version:llm-accept-overridden`).
- **Duplicate catalog records:** a shared publisher DOI is an EXACT_ID match whatever the years or venue texts say (the year/venue rule applies only without an exact-identifier match).
- **Labels:** section 13.6 (the `VERSION:` rule is removed; SAME / DIFFERENT / UNSURE stand as labelled).
- **Real data:** the accepted sample has no arXiv identifier and no preprint (dataset README section 4); every work pair shares a publisher DOI, so no pair has version evidence (er-run-v4 work decisions are identical to er-run-v3, 24.8).
- **Tests:** `WorkVersionSuite` (7 tests: DISTINCT on the exact-ID path; conference vs journal stays CONFLICT; POSSIBLE by DBLP CoRR key; POSSIBLE by year and venue, and the equal-year control; arXiv revisions and duplicate catalog records are one work; the LLM override and never-sent check; missing evidence never establishes anything); `MetricsSuite` "p0r3: threshold sweeps never re-band a rule-capped pair to ACCEPTED or a fixed rejection".

### 24.4 Common-name risk (under p0r3, a priori)

An identical normalised full name plus shared coauthors (two or more) ALONE is not sufficient for automatic acceptance.

- **Independent disambiguating evidence** (`IndependentEvidence.of`; a missing feature is never evidence):
  - a matching authoritative identifier (ORCID, DBLP pid): this is the EXACT_ID path and never reaches the scorer;
  - `person.claimsWorkDoi` = 1 (an ORCID record claims the mention's work DOI);
  - `work.doiEqual` = 1 and `position.absDiff` = 0, the DOI group not DUPLICATE (the same author slot of one work);
  - `affiliation.tokenJaccard` >= 0.5 (compatible affiliations, when present; never present for a v1-eligible pair, 24.7).
- **Scoring:** a RESEARCHER pair whose er-score-v1 confidence is in the accept band but has none of these is capped below accept: it goes to the LLM band (`cap.researcher.no-independent-evidence`, `NO_INDEPENDENT_EVIDENCE`). With the real adjudicator `none-unavailable` it is UNRESOLVED (`LLM_UNAVAILABLE`, `NO_INDEPENDENT_EVIDENCE`); a valid LLM accept makes it an LLM_ADJUDICATED decision. A PROBABILISTIC accept records its evidence (`independent-evidence:<kind>`). The confidence recorded is the score's (for information); threshold sweeps never re-band a capped pair to ACCEPTED.
- **Deterministic rules:** `det.researcher.same-work-position` already requires the same author slot of one DOI (independent evidence); no deterministic rule accepts on names and coauthors. Unchanged.
- **Clustering:** PROBABILISTIC and LLM_ADJUDICATED decisions are weak links (C4, section 17): a weak edge never closes a chain between strong components that are not directly linked. Capped pairs are therefore never strong links. Unchanged.
- **Real data:** the one PROBABILISTIC ACCEPTED researcher pair of the sample has `work.doiEqual` = 1, `position.absDiff` = 0 and `coauthor.shared` = 7 (the same author slot), so it keeps ACCEPTED and now records `independent-evidence:same-work-same-position` (24.8).
- **Tests:** `ResolverSuite` "probabilistic: score bands give ACCEPTED, REJECTED and UNRESOLVED" (the identical-name, two-shared-coauthor pair is capped) and "p0r3: a probabilistic researcher ACCEPT needs independent evidence (same author slot)"; `AdjudicationSuite` "p0r3 common-name cap: an accept-band pair without independent evidence is LLM-eligible".

### 24.5 Minors m2-m6 (m1 is dataset-engineer's)

- **m2 (stale text):** section 19.3 said the held-out log entry was appended before the report was written; corrected (report first, section 22.5). Also corrected: the version table, section 20 (now decided), sections 22.1 / 22.2 (code digest v1 -> v2), 13.6 (labels, held-out reader), 10.1 / 10.4 (policy labels), gap G7 (input path), section 3 (Semantic Scholar input path).
- **m3 (no bypass of the verified freeze):** `Labels.readHeldOut(queue, path, Evaluation.VerifiedFreeze)` is the only way to read held-out labels. `Evaluation.VerifiedFreeze` is a class whose constructor is private to `object Evaluation` (no public `apply` or `copy`); only `Evaluation.verifyFreeze` creates one. The overload `readHeldOut(queue, path, FrozenPolicy.Verified)` remains only so that older callers fail closed: it always refuses. Tests: `EndToEndSuite` "ER-5 m3: only verifyFreeze can unseal held-out labels; a FrozenPolicy.Verified cannot" (including `compileErrors` for both constructor forms).
- **m4 (what software cannot establish):** software cannot establish whether a human actually supplied honest labels. A person or agent that fabricates calibration labels, produces clean-attested runs and writes a freeze into a fresh directory is stopped only by HUMAN custody of the labels (they are human-owned and live outside the repository; no agent labels on the human's behalf) and by the human one-freeze-per-queue-version rule (19.3, 22.3). The tooling checks content, consistency and code identity, never authorship.
- **m5 (no held-out row findings):** held-out validation reports only aggregate counts of findings by type (section 13.6). Tests: `EndToEndSuite` "ER-5 m5: held-out label findings are aggregate counts by type, never row-specific".
- **m6 (retired labels):** `KindPolicy.isRetired` / `isRetiredVersion` compare case-insensitively. Refused by `KindPolicy.fromConfig` and `LoadedPolicy.load` (configurations), `Evaluation.combinedVersion`, the run-manifest reader used by `calibrate` and `held-out` (ER runs of a retired set), `readFreeze` (a freeze naming a retired set) and the calibration-report checks. Registry entries keep their historical labels (10.3). Tests: `RulesSuite` "ER-5 m6: retired threshold sets p0 and p0r2 are refused in every casing, by every loader".

### 24.6 Semantic Scholar and repository URLs: module-local typed input, and the core contract proposal

**Chosen: a module-local typed input file** (`RunResolution --extra-identifiers FILE`), because no core contract or committed dataset carries these identifiers and a core change must not be made here.
- Format `er-extra-identifier-v1`, one JSON object per line: `schemaVersion`, `ref` (a signature ref of the run), `scheme` (`SEMANTIC_SCHOLAR_PAPER`, `SEMANTIC_SCHOLAR_CORPUS`, `SEMANTIC_SCHOLAR_AUTHOR`, `REPOSITORY_URL`), `raw`, `source` (label, for example `SEMANTIC_SCHOLAR`), `sourceRecordId`, `retrievedAt` (ISO-8601 instant).
- Validated fail closed (`ExtraIdentifiersFile`): strict UTF-8 JSON Lines; every field; the value syntax of its scheme; no duplicate assertion; after input verification, every ref is a signature of the run and the scheme is compatible with its ref kind.
- Provenance: the file's SHA-256 is recorded in the run manifest (`er.extraIdentifiersFileSha256`), the digest of its content in `er.extraIdentifiersDigest` (bound by the freeze), the count in `er.extraIdentifiers`; every decision that uses one records `extra-source:<side>:<SCHEME>:<value>@<source>/<sourceRecordId>`.
- End-to-end decision tests through `RunResolution.run`: `EndToEndSuite` "ER-5: Semantic Scholar and repository URLs reach the normal resolver via a typed file" (different paper IDs on a DOI-matched pair are CONFLICT with `SEMANTIC_SCHOLAR_PAPER_CONFLICT`; equal handles give `HANDLE_MATCH`; equal paper IDs in another casing and equal corpus IDs give `SEMANTIC_SCHOLAR_PAPER_MATCH` and `SEMANTIC_SCHOLAR_CORPUS_MATCH`) and "ER-5: the extra-identifier file is validated, fail closed".

**Smallest additive core contract proposal (owner: domain-engineer; ROUTE-TO domain-engineer; not implemented):**
1. `IdentifierScheme`: add `SEMANTIC_SCHOLAR` (with an `S2Kind` like `OpenAlexKind`: `PAPER`, `CORPUS`, `AUTHOR`) and `REPOSITORY_URL`; normalisation rules in `IdentifierRules` (paper: 40 lowercase hex; corpus / author: decimal without leading zero; URL: the section 3 URL rule). Additive (new enum values).
2. `SourceType.SEMANTIC_SCHOLAR`. Additive.
3. Signatures: `WorkSignature.semanticScholarIds: Vector[String] = Vector.empty` (normalized `paper:<sha>` / `corpus:<n>`), `WorkSignature.repositoryUrls: Vector[String] = Vector.empty`, `ResearcherSignature.semanticScholarAuthorIds: Vector[String] = Vector.empty`. Additive for decoding (defaulted fields), BUT it changes the canonical signature JSON and digests for records that carry values, so it needs a new blocking / features version (`blocking-v2` / `features-v2`); for records without values the encoding is unchanged because default-valued fields are omitted.
Until then the module-local file is the input path.

### 24.7 Requirement-to-implementation table (course Phase 5 list)

**Updated in ER-7 (human ruling E):** the OpenAlex, Semantic Scholar, repository-URL, name-order and citation-neighbourhood rows below reflect p0r6 and the human's acceptance / deferrals. Work-version evidence on every path is in section 25.2, the adjudicator identity in 25.5.

Missing versus contradictory, everywhere: features-v1 writes a feature key only when BOTH sides carry the evidence; an absent key contributes exactly 0 and fires no rule or guard. A present key with a disagreeing value is contradictory evidence and takes its negative bin or guard. Identifiers: a scheme decides (match or conflict) only when both sides carry a value of it; one side without a value is missing. Tests of this: `MissingEvidenceSuite` (test-engineer, 7 tests), `RulesSuite` "missing evidence is neither agreement nor disagreement".

| Requirement | Input path into the normal resolver | Decision-path test (file: test) | Missing vs contradictory | In current real data | Missing |
|---|---|---|---|---|---|
| Exact ID: DOI | core `WorkSignature.dois` (WorkRecord / SourceWork `doi`), verified `id-doi` groups; `ResearcherSignature.workDoi` for same-work features | ResolverSuite: "work exact-ID by DOI; the title guard fires on incompatible titles"; "normalisation reaches decisions: ..."; WorkVersionSuite: "conference vs journal with distinct publisher DOIs stays an authoritative CONFLICT" | one side without DOI: missing; disjoint DOIs: DOI_CONFLICT | 30 DOI_MATCH (15 groups) | - |
| Exact ID: arXiv | core `WorkSignature.arxivIds`, DataCite `10.48550/arxiv.*` DOIs (module-local alias), version-stripped base | ResolverSuite: "F5: a DBLP work and an OpenAlex version of one arXiv base are still an exact-ID match"; WorkVersionSuite: "one preprint: arXiv revisions of one base are ONE work; ..." | missing / ARXIV_CONFLICT on bases | none (no arXiv identifier in the sample) | - |
| Exact ID: ORCID | core `ResearcherSignature.orcids` (DBLP mention source IDs, OpenAlex `author.orcid`, Crossref ORCID, ORCID person) | ResolverSuite: "exact-ID pairs come from verified identifier groups, ..."; "an authoritative ORCID conflict is CONFLICT whatever the names say" | an invalid check digit is missing; disjoint: ORCID_CONFLICT | 170 ORCID_MATCH, 9 ORCID_CONFLICT | - |
| Exact ID: DBLP pid | core `ResearcherSignature.dblpPids` | ResolverSuite: "a conflict inside a verified group: different DBLP pids on members of one ORCID group" | missing / DBLP_PID_CONFLICT | 1 DBLP_PID_CONFLICT | - |
| Exact ID: OpenAlex | work `W` (ER-7, ruling E): the EXISTING core path `WorkRecord.externalIds` (scheme OPENALEX, a `W` ID) -> `WorkSignature.forDblpWork` -> `WorkSignature.openalexIds` on a DBLP work, and `SourceWork.externalIds` on an OpenAlex work; blocking-v1 builds an `id-openalex-work` IDENTIFIER_GROUP, so the pair reaches the normal resolver (EXACT_ID); a supplied MatchCandidate with different W IDs is decided too. Author `A`: not in any signature | RequiredFeaturesSuite: "ER-7 E: an OpenAlex W ID on a DBLP work (WorkRecord.externalIds) reaches EXACT_ID" (OPENALEX_WORK_MATCH through the group; OPENALEX_WORK_CONFLICT on a supplied pair), "ER-7 E: without a W ID on the DBLP side, blocking never pairs them by OpenAlex ID"; WorkVersionSuite "ER-7 gap 1: record-level preprint evidence ..." (EXACT_ID via a shared W) | W: missing / OPENALEX_WORK_CONFLICT; A: supporting only, never a conflict | the 96 OpenAlex exact-identifier groups of the sample are all UNIQUE (one record each): the DBLP SPARQL extract carries no OpenAlex ID on any DBLP work, so no group has two members and no pair is generated by OpenAlex ID (the normal path is reachable, but the data never supplies the DBLP side's W); never decisive in the sample | the DBLP-side W IDs themselves (an upstream join, hadoop-engineer / dataset-engineer; no contract change is needed because `WorkRecord.externalIds` already carries them); OpenAlex author IDs as supporting evidence (needs a signature field; gap G9) |
| Exact ID: Semantic Scholar | module-local `--extra-identifiers` (24.6; accepted by the human, ER-7 ruling E) | EndToEndSuite: "ER-5: Semantic Scholar and repository URLs reach the normal resolver via a typed file" | paper / corpus: missing or CONFLICT; author: support only | ABSENT from the real sample: no dataset carries any, real runs supply no `--extra-identifiers` file (er-run-v8: `er.extraIdentifiers` = 0) | core contract (24.6 proposal; optional, deferred by the human) |
| Exact ID: repository URL | module-local `--extra-identifiers` `REPOSITORY_URL` (doi.org / arxiv.org forms go to the DOI / arXiv rules; `hdl.handle.net` handles are exact; other URLs support only) | same EndToEndSuite test (`HANDLE_MATCH`) | handles: exact, never a conflict; plain URLs: support only | ABSENT from the real sample: not supplied; DBLP `ee` holds only doi.org URLs that duplicate the DOI | automatic derivation from the DBLP sidecar `ee` / `urls` is NOT implemented (only shown as queue context); core contract (24.6; optional, deferred by the human) |
| Normalisation: Unicode | core `NameFold.fold` (NFD, Latin marks removed, ss/ae/oe/o-stroke/l-stroke/d-stroke/eth/thorn/dotless-i table, NFC) in features-v1 | ResolverSuite: "normalisation reaches decisions: Unicode, title markup, punctuation, DOI prefix and case" | - | used by every name/title feature | marks of non-Latin scripts are kept; cross-script names are not matched (gap G11) |
| Normalisation: punctuation, whitespace | core `Normalize.key` inside `NameFold.fold` | same test | - | used | - |
| Normalisation: title markup | core `NameFold.titleFold` (markup tags removed) | same test | - | used | - |
| Normalisation: initials | features-v1 `name.initialsCompatible`, `name.firstGivenFull` | ResolverSuite: "the deterministic researcher rule: ..."; "p0r3: a probabilistic researcher ACCEPT needs independent evidence (same author slot)" | single-token names give no initials feature (missing) | used | - |
| Normalisation: name order | (ER-7, ruling E) MATCHING on supplied pairs: module-local `er-name-order-v1` (p0r6, section 25.6): a `Family, Given` display name (one comma) is read `Given Family`, and two names with the same multiset of folded tokens in another order are aligned; the features-v1 name features recomputed on the reoriented names drive the name guard, the deterministic rule and er-score-v1 (decision `features` stay features-v1; `name-order:` and `er-name:` rules record it). CANDIDATE GENERATION: core `NameFold.displayOf` reorders comma forms of parts-based source names; blocking-v1 is unchanged and does not block swapped orders (gap G11) | RequiredFeaturesSuite: "ER-7 E: a swapped name order on a supplied exact-ID pair passes the name guard", "ER-7 E: swapped and comma-form names on a supplied same-slot pair (deterministic rule)", "ER-7 E: name-order handling is not candidate generation (blocking-v1 is unchanged)", "ER-7 E: NameOrder units ..." | names that do not reorient are unchanged; a degenerate name gives no name feature (missing) | no decided real pair is reoriented (er-run-v8 decisions identical to er-run-v7); the 10 unblocked similar-name pairs of the queue stay candidate-generation misses | candidate generation for swapped orders (blocking-v2); candidate-generation coverage is NOT improved by p0r6 |
| Normalisation: DOI prefixes | core `Normalize.doi` (resolver prefixes, `doi:`, case) | ResolverSuite: "normalisation reaches decisions: ..."; ExactIdRulesSuite: "DOI resolver prefixes, doi: and letter case normalise to one value" | invalid DOI: missing | used | - |
| Feature: researcher-name similarity | features-v1 `name.jw`, `name.familyEqual`, `name.firstGivenFull` (scored), `name.tokenJaccard` (recorded) | RulesSuite: "researcher bins: every boundary"; ResolverSuite: "probabilistic: score bands ..." | absent for degenerate names; `familyEqual` 0 / `jw` < 0.8 are contradictory | used | - |
| Feature: author order | researcher: `position.absDiff` with `work.doiEqual` (same work: 0 +3, 1 -3, >=2 -5; different works neutral); guard G-position; work: `authors.keyLcsRatio` (deterministic rule), `authors.firstKeyEqual` | MissingEvidenceSuite: "same-work position is scored only with both features; different works are neutral"; ResolverSuite: "the deterministic work rule: exact title, year, author list" | without a shared work DOI, positions are not compared | used | - |
| Feature: coauthor overlap | features-v1 `coauthor.shared`, `coauthor.jaccard` (teams up to `coauthorContextMaxTeamSize` = 50) | RulesSuite: "p0 revision 2: the coauthor bonus bins need coauthor.shared >= 2"; ResolverSuite: "probabilistic: ..." | no coauthors or a larger team: absent; Jaccard 0 with coauthors on both sides: -0.5 | used | - |
| Feature: affiliation compatibility | features-v1 key `affiliation.tokenJaccard` exists but is never computed in v1, and DBLP mentions carry no affiliation; p0r3 uses it as independent evidence (24.4) when present; not scored | helper level only: ResolverSuite "p0r3: a probabilistic researcher ACCEPT needs independent evidence (same author slot)" (`IndependentEvidence.of`) | always absent (missing), never contradictory | unavailable for every v1-eligible pair | a module-local feature is NOT appropriate under p0r3: every eligible researcher pair has a DBLP-mention side without affiliations, so it would always be absent. Minimal input needed: affiliations per DBLP mention (DBLP does not carry them; a source-author affiliation joined through an accepted same-slot decision would need a second ER pass, a design change) |
| Feature: ORCID / external IDs | the exact-ID rules above; OpenAlex A and Semantic Scholar author: supporting only | as above | as above | as above | OpenAlex A as a feature (G9) |
| Feature: title similarity | features-v1 `title.exactEqual`, `title.tokenJaccard` (scored), `title.jw` (recorded); guard G-title | RulesSuite: "work bins: every boundary"; ResolverSuite: "work exact-ID by DOI; the title guard fires on incompatible titles" | degenerate titles: absent | used | - |
| Feature: year distance | features-v1 `year.absDiff` | RulesSuite: "work bins: every boundary"; MissingEvidenceSuite: "a missing year never satisfies the deterministic work rule"; WorkVersionSuite: "POSSIBLE: year AND venue disagreement ..." | invalid / missing year: absent | used (all 2023) | - |
| Feature: venue compatibility | features-v1 `venue.tokenJaccard` (works; weak: DBLP "KDD" vs a full venue name); a researcher-level venue feature is not appropriate (venues do not identify people) | RulesSuite: "work bins: every boundary"; WorkVersionSuite: "POSSIBLE: year AND venue disagreement ..." (venue alone never establishes a version) | absent without venue text on both sides | used | - |
| Feature: citation neighbourhood | no core contract carries citations (ER-7 ruling E: conditional on availability; acquisition and contracts DEFERRED by the human) | none | always missing | UNAVAILABLE | MISSING (deferred). Minimal input: an additive core field `WorkSignature.referencedDois: Vector[String] = Vector.empty` (normalized DOIs the work cites; or a `WorkCitation(citingRef, citedDoi, provenance)` dataset), a features-v2 key (for example `citations.sharedJaccard`), and a dataset that carries references (dataset-engineer) |
| Source reliability | identifier rules and outcomes, not score terms: (1) an `orcid:` ResearcherId only when a DBLP mention or an ORCID person record in the cluster asserts the iD, never OpenAlex or Crossref alone (10.3); (2) OpenAlex `observed_orcids` are never used, only `author.orcid`; (3) OpenAlex author and Semantic Scholar author IDs are algorithmic clusters: supporting only, never EXACT_ID or a conflict; (4) DBLP pids are authoritative (DBLP's disambiguation); (5) every EXACT_ID decision records its asserting sources (`id-source:<SCHEME>:<A>+<B>`) and metrics are reported per asserting source (19.4); (6) extra identifiers record their source and record (24.6) | ClusteringSuite: "canonical researchers: ORCID-based ID only when one ORCID is asserted by DBLP or ORCID"; ResolverSuite: "exact-ID decisions record the sources asserting the matched identifier" | - | used | no per-source weight in the score (deliberate in v1; per-source precision must first be measured on labels) |

### 24.8 Queue reproduction and real runs er-run-v4 (threshold set p0r3, PROVISIONAL, no labels)

- **Queue:** `BuildReviewQueue` rebuilt the queue into `p5/review/er5-queue-repro/`; all four files are `cmp`-identical to the frozen `p5/review/er-review-v1/` (pair IDs, strata and split unchanged; no new queue version).
- **Runs** (same inputs as er-run-v3: source `run-fe8e4bec-...`, blocking `run-472320db-...`; adjudicator `none-unavailable`; no extra identifiers; `--code-revision 33fe10bf...` with `--tree-state dirty`, attested, so these runs can never be used for held-out evaluation):
  - `run-8f3e7ad2-8762-4ea8-8346-2bcd1754f195` (RESEARCHER, `er-resolution-v1.p0r3.researcher`, kind digest `d280d627...fd33`), given `--issued-registry` = er-run-v3 `issued-researcher-id`;
  - `run-b67b293a-647b-4227-9f28-d0ed922e3511` (WORK, `er-resolution-v1.p0r3.work`, kind digest `bd7bc43d...14ad`).
  - Code identity `er-code-digest-v2`: module `4906cdcf...48bd`, core `f1526bf1...fbc5`, libraries `faa432b4...5e7c`.
- **Compared pair by pair with er-run-v3:** the same 183 RESEARCHER and 30 WORK candidate pairs. Outcome, path, confidence, reason codes and features are identical for every pair. Rules are identical (excluding the `thresholds:` label, `p0r2` -> `p0r3`) for every pair but one: the PROBABILISTIC ACCEPTED researcher pair `cand:v1:49a13486...1558` additionally records `independent-evidence:same-work-same-position` (24.4). No work pair has version evidence (24.3).
  - RESEARCHER: 170 EXACT_ID ORCID ACCEPTED, 3 DETERMINISTIC ACCEPTED, 1 PROBABILISTIC ACCEPTED, 9 CONFLICT; WORK: 30 EXACT_ID DOI ACCEPTED. No LLM band pair; operational review queue: the 9 CONFLICT decisions; clusters: 84 canonical researchers (79 ACCEPTED, 5 CONFLICT), 15 work clusters.
- **Registry continuity:** the er-run-v4 registry has 84 entries, all `reused` from er-run-v3 (`issuedRunId` `run-d3686452-...`, `policyVersion` `er-resolution-v1.p0r2.researcher`), no absent anchor, no collision; the anchor -> ID map is identical to er-run-v3's, and the 84 canonical researcher IDs (82 `orcid:`, 2 `sc-researcher:`) are identical. The 2 anchor-based IDs, which a fresh p0r3 run would have computed differently (the policy label is part of the formula), are the er-run-v3 IDs.

### 24.9 Behaviour changes that test-engineer's tests assert the old way

Listed precisely for test-engineer (their files are not edited here) in each report (ER-5, ER-5b, ER-5c, ER-6). ER-5: tests that load the `p0r2` configuration files or `fromConfig` with `p0`, tests of the removed `VERSION:` rule, tests that unseal held-out labels with a `FrozenPolicy.Verified`, a freeze with `p0` kinds, and the boundary test whose accept-band researcher pair has no independent evidence. ER-6: tests that use `p0r4` labels or configurations, and the test that expects dissimilar titles to carry no version evidence for a preprint against a publisher DOI.

### 24.10 ER-5b: preprint-server DOI against publisher DOI (confirmed defect, fixed)

- **Defect** (test-engineer, `WorkVersionAdversarialSuite`): the DISTINCT row of 24.3 names a preprint-server DOI with no publisher DOI as a preprint identifier, but `IdComparison` treated it as an ordinary DOI, so the pair became `DOI_CONFLICT` and the conflict precedence kept it CONFLICT; that SPEC branch was unreachable. My own ER-5 test had asserted the defective CONFLICT outcome; it is corrected.
- **Fix:** the code now follows 24.3 as recorded; the SPEC rule is not narrowed. `WorkVersions.doiDisjointnessIsVersion` and `Resolver.prepare` (bullet in 24.3). The rule ladder text names it, so the kind policy digests change.
- **Policy identifier: `p0r3` -> `p0r4`** (orchestrator decision under the human ruling of 2026-11-09, "any further decision-affecting change gets a new policy identifier; do not overwrite an earlier version's meaning"): er-run-v4 recorded p0r3 with the pre-fix behaviour, and the fix changes the kind policy digests, so p0r3 keeps the meaning er-run-v4 recorded and the fix is `p0r4`.

  | Item | Old | New |
  |---|---|---|
  | Threshold set | `p0r3` (ER-5) | `p0r4` (ER-5b); `p0r3` SUPERSEDED and RETIRED for new runs (refused in any casing, like `p0` / `p0r2`) |
  | Kind policy versions | `er-resolution-v1.p0r3.{researcher,work}` | `er-resolution-v1.p0r4.{researcher,work}` |
  | Files | `policy/er-resolution-v1.p0r3.{researcher,work}.conf`, kept BYTE-IDENTICAL as history (`308da568...a998`, `c89adf9a...0c57`; er-run-v4 and er-run-v5 cite them) | `policy/er-resolution-v1.p0r4.{researcher,work}.conf` (`20211bc1...c61a`, `66d8012b...77a4`) |
  | Rules | p0r3 rules (24.3, 24.4) with the preprint-DOI defect | p0r3 rules plus the fix above |
  | Thresholds | p0 values | unchanged (PROVISIONAL) |

  The `p0`, `p0r2` and `p0r3` files are all byte-identical to what their runs cite. Sections 24.3 and 24.4 describe rules introduced under p0r3 and carried unchanged into p0r4 (24.3 including this fix).
- **History of this decision:** the first ER-5b report argued for keeping `p0r3`, because the fix brings the code in line with the p0r3 rule already recorded in 24.3 before any label or freeze, and the real-sample decisions are unaffected. That argument was not adopted. `p0r4` is APPLIED, by the orchestrator under the human's new-identifier ruling, because er-run-v4 recorded p0r3 with the pre-fix behaviour and the fix changes the kind policy digests. The human may overrule this decision.
- **er-run-v5 is a SUPERSEDED EXPERIMENT:** it ran the FIXED code under the label `p0r3`. Its manifests say so: `er.policyVersion` = `er-resolution-v1.p0r3.researcher` / `er-resolution-v1.p0r3.work`, `er.thresholdSet` = `p0r3`, `configHash` = the SHA-256 of the p0r3 files, `er.kindPolicyDigest` `16a3a85f...` / `1d1604f7...` (the digests of the p0r3 thresholds with the fixed rule ladder), `er.codeDigest` `1c3f04d1...` (the fixed module code). So its label `p0r3` does NOT describe its behaviour; it must never be cited as p0r3 behaviour or used for evaluation (it is also attested dirty, and `p0r3` is now refused by every evaluation loader).
- **er-run-v5 details (superseded):** (`p5/review/er-run-v5/`, same inputs, `--issued-registry` = er-run-v4 `issued-researcher-id`, attested dirty): RESEARCHER `run-dab0c787-02b0-43b2-9a1b-4e5f4c0b8982` (kind digest `16a3a85f...0295`), WORK `run-424a5b98-6996-4255-a78d-dec2f9cc1187` (kind digest `1d1604f7...6cf0`). Against er-run-v4 all 183 + 30 decisions are identical in outcome, path, confidence, reason codes, features AND rules (the sample has no preprint-server DOI); the registry (84 entries, all `reused`, issued by `run-d3686452-...`) and the 84 canonical researcher IDs are identical. The queue rebuild `p5/review/er5b-queue-repro/` is `cmp`-identical to er-review-v1.
- **er-run-v6 (threshold set p0r4, now retired; superseded by er-run-v7 under p0r5, 24.11; PROVISIONAL, attested dirty, no labels):** `p5/review/er-run-v6/`, same inputs, `--issued-registry` = er-run-v5 `issued-researcher-id`. RESEARCHER `run-ae80b224-2773-4c93-9954-317c04bca80a` (`er-resolution-v1.p0r4.researcher`, `configHash` `sha256:20211bc1...`, kind digest `6c81d42c...69c0`), WORK `run-6b152e2a-acfd-49d4-8877-28cbfda8ed7f` (`er-resolution-v1.p0r4.work`, `configHash` `sha256:66d8012b...`, kind digest `7721ecd9...bab0`); code identity module `81fb6d8e...`, core `f1526bf1...`, libraries `faa432b4...`. Against er-run-v4 and er-run-v5, all 183 + 30 decisions are identical in outcome, path, confidence, reason codes, features and rules (excluding the `thresholds:` label). The registry (84 entries, all `reused`, issued by `run-d3686452-...` under `er-resolution-v1.p0r2.researcher`) has an anchor -> ID map identical to er-run-v3, v4 and v5, and the 84 canonical researcher IDs are identical. The queue rebuild `p5/review/er5c-queue-repro/` is `cmp`-identical to er-review-v1.
- **Tests:** `WorkVersionSuite` "DISTINCT: an arXiv preprint and its published article are never ACCEPTED (exact-ID too)" (the bioRxiv case) and "ER-5b: a preprint-server DOI is a conflict without version evidence; two publishers too".

### 24.11 ER-6: identifier-type distinctness on every path; minors (threshold set `p0r5`, code review re-review)

Status: PROPOSED, needs match-policy review. Decided a priori; no label exists. Superseded as the policy in force by p0r6 (section 25). The outcomes described here ("REJECTED whatever the title similarity") are resolver behaviour, never labelling guidance (section 13.6).

**M-1 (major; human ruling 4).** In p0r4 every version level needed `title.tokenJaccard` >= 0.9, while the exact-ID title guard fires only below 0.5. An arXiv-only preprint and a record with a publisher DOI and the same arXiv ID were therefore ACCEPTED (EXACT_ID `ARXIV_MATCH`) at a title Jaccard in [0.5, 0.9) or with no title feature, and an arXiv-only vs publisher-DOI pair without a shared ID could be ACCEPTED probabilistically. Fix (`WorkVersions.of`): identifier-type distinctness (one side preprint-only by identifier: arXiv ID, DataCite arXiv DOI or a listed preprint-server DOI, and no publisher DOI; the other side with a publisher DOI) is DISTINCT WHATEVER the title similarity.
- **Outcome, every title band:** REJECTED `WORK_VERSION_DISTINCT`, on every path (EXACT_ID, deterministic, probabilistic, LLM band; an LLM accept is overridden), because a preprint and a publisher-DOI record are distinct publication objects whether or not they are versions of one paper. The rule records the band: `guard.work-version:distinct:preprint-vs-publisher-doi:title-similar` (>= 0.9), `:title-dissimilar` (< 0.9), `:title-absent`. No `VERSION_OF` link is created.
- Two different publisher DOIs stay an authoritative CONFLICT. A preprint-server DOI against a publisher DOI is distinctness (24.10), now in every title band (the ER-5b "dissimilar titles stay CONFLICT" case becomes REJECTED).
- The title condition is kept only for the identifier-less POSSIBLE rules (24.3).
- **Interpretation of "year or venue alone" recorded in section 20** (ER-6, pending confirmation then; replaced by the human ruling of ER-7, sections 20 and 25.2).

**m-6: cluster constraint C5** (`ClusterConstraint.C5_DISTINCT_PUBLICATION_OBJECT`, section 9.2): each work cluster keeps the identifier classes of its members (`WorkVersions.identifierClass`: `preprint` / `published`); a merge that would join a preprint-only member and a publisher-DOI member is refused and recorded as a cluster violation, also when the two meet only through a third record (for example an identifier-less DBLP anchor). C5 is checked before C1.

**Minors:**
- **m-1:** `RunOutputs.assemble(..., code = Some(c))` refuses `c` unless `CodeIdentity.runningFindings(c)` is empty ("code identity refused: ...").
- **m-2:** `held-out` (runsMatch) and `calibrate` (runs descriptor) refuse ER runs whose `er.llmMaxPairsPerRun` is not `PolicyConstants.LlmMaxPairsPerRun` (200). Residual (documented): a programmatic `Adjudicator` is bound only by its model version string (`er.adjudicatorModelVersion`, in the descriptor); two adjudicators that report the same model version are indistinguishable to the tooling. Real runs use `none-unavailable`.
- **m-3:** `Labels.validate` (package-private) refuses HELD_OUT.
- **m-4 (closed):** `Labels.readHeldOut(queue, path, VerifiedFreeze)` now returns `HeldOutCompleteness` (queue version, labels SHA-256, per-kind pairs / labelled / unlabelled), never a label. The full held-out `LabelSet` comes only from `Labels.readHeldOutLabels`, which is `private[entityresolution]` (invisible outside the module, including the independent tests), and whose only caller is `Evaluation.evaluateHeldOut` (code-identity checks of the ER runs, report, append-only log entry). `ValidateLabels --split held-out` prints the same completeness lines as before.
- **m-5:** residuals documented in 24.1 (class shadowing of non-anchor classes; core `reference.conf`).
- **m-7:** stale text corrected: the evaluation findings now name the retired sets from `KindPolicy.RetiredThresholdSets` instead of "(p0 / p0r2)"; the rule ladder names `work-version (p0r5)`, `common-name (since p0r3)` and lists C5; `WorkVersions` scaladoc; section 20 heading; section 24.9 now precedes 24.10.

**Policy identifier `p0r4` -> `p0r5`:**

| Item | Old | New |
|---|---|---|
| Threshold set | `p0r4` (ER-5b) | `p0r5` (ER-6); `p0r4` SUPERSEDED and RETIRED for new runs (refused in any casing, like `p0`, `p0r2`, `p0r3`) |
| Kind policy versions | `er-resolution-v1.p0r4.{researcher,work}` | `er-resolution-v1.p0r5.{researcher,work}` |
| Files | `policy/er-resolution-v1.p0r4.{researcher,work}.conf`, BYTE-IDENTICAL as history (`20211bc155b20272e0b8550592b44fe68804ee104a0d463b26c2b63eea16c61a`, `66d8012b893df6ba06bb121b349042ce3d5d201990939ba94426a5f9679177a4`; er-run-v6 cites them) | `policy/er-resolution-v1.p0r5.{researcher,work}.conf` (`3133d5697f3c…`, `0349097a5e22…`; full SHA-256 in the ER-6 report) |
| Rules | p0r4 | identifier-type distinctness in every title band; C5 |
| Thresholds | p0 values | unchanged (PROVISIONAL) |

**er-run-v7 (threshold set p0r5; PROVISIONAL, attested dirty, no labels):** `p5/review/er-run-v7/`, same inputs, `--issued-registry` = er-run-v6 `issued-researcher-id`. RESEARCHER `run-6039b7dd-86a8-4e8a-8483-18d6fe5eb8d8` (kind digest `55b5e4b2...c5c9`), WORK `run-2419e2bc-5f7f-4ccd-9f80-c5b32cdcdc9c` (kind digest `80174dcc...cbbb`); code identity module `baae6358...`, core `f1526bf1...`, libraries `faa432b4...`. Against er-run-v6 all 183 + 30 decisions are identical in outcome, path, confidence, reason codes, features and rules (excluding the `thresholds:` label): the sample has no arXiv identifier and no preprint-server DOI, so neither M-1 nor C5 can fire on it, and no cluster violation occurs. Registry: 84 entries, all `reused` (issued by `run-d3686452-...` under `er-resolution-v1.p0r2.researcher`), anchor -> ID map identical to er-run-v3 and er-run-v6; 84 canonical researcher IDs identical. Queue rebuild `p5/review/er6-queue-repro/` is `cmp`-identical to er-review-v1.

**Tests:** `WorkVersionSuite` "ER-6 M-1: an arXiv-only preprint vs a publisher-DOI record sharing the arXiv ID, any title", "ER-6 M-1: an arXiv-only preprint vs a publisher-DOI record, no shared ID, is never ACCEPTED", "ER-6 m-6: C5 keeps a preprint-only and a publisher-DOI work out of one cluster", "ER-6: a preprint-server DOI vs a publisher DOI is DISTINCT at any title; two publishers", and the every-band assertions in "missing evidence never establishes a version relationship"; `EndToEndSuite` "ER-6 m-1 ...", "ER-6 m-2 ...", "ER-6 m-4 ..."; `LabelsSuite` "ER-6 m-3 ..."; `SealedAccessSuite` (package `scholarchain.entityresolutionoutside`); `RulesSuite` retired-set tests (p0r4).

## 25. ER-7 revisions (human rulings, 2026-11-09, second set; threshold set `p0r6`)

Status: PROPOSED, needs match-policy review. The rulings are design direction for implementation and calibration, NOT final policy acceptance; p0r5 is not ratified, and neither is p0r6. Every item below was decided a priori; no label exists and nothing was tuned. Everything in this section that describes what the resolver decides is resolver behaviour, NOT labelling guidance (section 13.6).

### 25.1 Policy identifier `p0r5` -> `p0r6`

Every decision-affecting correction of ER-7 is batched into `p0r6` BEFORE its first recorded run (er-run-v8, 25.9). Once a p0r6 run is recorded, `p0r6` is never reused for different behaviour: any later decision-affecting change needs `p0r7` or later.

| Item | Old | New |
|---|---|---|
| Threshold set | `p0r5` (ER-6) | `p0r6` (ER-7); `p0r5` SUPERSEDED and RETIRED for new runs (refused in any casing, like `p0`, `p0r2`, `p0r3`, `p0r4`) |
| Kind policy versions | `er-resolution-v1.p0r5.{researcher,work}` | `er-resolution-v1.p0r6.{researcher,work}` |
| Files | `policy/er-resolution-v1.p0r5.{researcher,work}.conf`, BYTE-IDENTICAL as history (`3133d5697f3c3bb6b0ddc1600672a0bb9f73de19d38b09e68327bbdde7e992d3`, `0349097a5e228612eecc169aa76fbef82c5080f181b312e21d07800a18a57e47`; er-run-v7 cites them) | `policy/er-resolution-v1.p0r6.{researcher,work}.conf` (`3df703b6330ff5d92212ac78e48e509420b966226e282906865564e5beebf4ee`, `27fb48bc0df73f198851d0b532a37193f636e13c96ea1a57d5a766298ce81b85`) |
| Rules | p0r5 | record-level publication-type evidence in the work-version guard and C5; contradictory records are "mixed"; the year-and-venue rule renamed `WORK_YEAR_AND_VENUE_DISAGREE` (provisional, not version identity); `er-name-order-v1` on supplied researcher pairs; adjudicator implementation identity (25.2-25.6) |
| Thresholds | p0 values | unchanged (PROVISIONAL) |
| Kind policy digests (er-run-v8) | p0r5: `55b5e4b2...c5c9` (R), `80174dcc...cbbb` (W) | p0r6: `991ee64ebd7e85f1daa4e419eaf8d8fe8d15b8a3ae4b9bb0041f2f7e84901138` (R), `7db75a60dc6a1c97d8c8a6e8f276aeccb3dd2de37b3d7271447fd66b20bbd884` (W) |

The files `er-resolution-v1.{p0,p0r2,p0r3,p0r4,p0r5}.*.conf` are unchanged (SHA-256 checked by `RulesSuite`).

**p0r3 has no single historical meaning.** Two recorded digests carry the label `p0r3`: er-run-v4 (the pre-ER-5b preprint-DOI behaviour) and er-run-v5 (the fixed code, a superseded experiment, section 24.10). Both are retained as superseded experiments; their manifests are not rewritten. This specification does not claim that one unambiguous historical p0r3 policy exists: a p0r3 decision is identified only together with its run's `er.kindPolicyDigest` and `er.codeDigest`.

The issued-ID registry continues: er-run-v8 was given the er-run-v7 registry (25.9).

### 25.2 Work identity: the publication object (human ruling B)

The human's ruling: different arXiv revisions of one base are the same preprint; duplicate catalog records of one publication are the same work; an evidenced preprint and its published article, or a conference paper and its extended journal article, are distinct. Identifiers and venue labels are evidence, not infallible truth. Different publisher DOIs remain an automatic CONFLICT. Year or venue disagreement alone proves neither sameness nor distinct versions.

**Publication-type evidence (the exact list, `WorkVersions.publicationType`):**

| Evidence | Kind | Tag (recorded in `publication-type:` rules) |
|---|---|---|
| an arXiv identifier: signature arXiv IDs, a DataCite `10.48550/arxiv.*` DOI, an arxiv.org repository URL (extra identifiers) | preprint, by identifier | `arxiv-id` |
| a preprint-server DOI (`WorkVersions.PreprintDoiPrefixes`: `10.1101/`, `10.2139/`, `10.21203/`, `10.20944/`, `10.36227/`, `10.31219/`, `10.31234/`, `10.31235/`, `10.31222/`) | preprint, by identifier | `preprint-doi` |
| a DBLP record whose key is `journals/corr/...` | preprint, by RECORD | `dblp-corr-key` |
| a DBLP record whose verified DBLP sidecar (`dblp-work-metadata`) classifies it as an `article` in the journal `CoRR` (any casing) | preprint, by RECORD | `dblp-corr-journal` |
| a publisher DOI (any other DOI) | published, by identifier | `publisher-doi` |
| a non-CoRR DBLP record whose sidecar record type is `inproceedings`, `article`, `incollection` or `book` (`WorkVersions.PublishedDblpRecordTypes`) | published, by RECORD | `dblp-record-type:<type>` |
| a venue text containing a preprint token (`corr`, `arxiv`, `biorxiv`, `medrxiv`, `ssrn`, `techrxiv`, `preprint`, `preprints`) or any other venue text, on a record with no DOI, no arXiv ID and no DBLP record class | venue LABEL only (weak; never establishes a class) | `venue-label:preprint` / `venue-label:published` |

Source works (OpenAlex, Crossref) carry no record type in the core contract (`SourceWork` v1 has no publication-type field), so for them only identifiers (and weak venue labels) are evidence. DBLP `proceedings`, `phdthesis`, `mastersthesis` and `data` records establish nothing.

**Classes (per record):**
- ESTABLISHED preprint: preprint evidence (identifier or record) and NO published evidence;
- ESTABLISHED published: published evidence, no preprint RECORD, and either a publisher DOI or no preprint-only identifier (a record with a publisher DOI that also lists an arXiv ID is the published record);
- MIXED: both kinds of evidence that contradict each other (for example a DBLP `inproceedings` record whose only identifier is an arXiv ID or a preprint-server DOI, or a CoRR record with a publisher DOI). No class is established; the record counts as partial evidence on both sides.
- none: no evidence.

**Levels and outcomes (every decision path: EXACT_ID, DETERMINISTIC_BIBLIOGRAPHIC, PROBABILISTIC, LLM band):**

| Level | Condition | Outcome |
|---|---|---|
| DISTINCT | one side ESTABLISHED preprint and the other ESTABLISHED published, WHATEVER the title similarity (Gap 1: no title condition, record evidence included) | REJECTED `WORK_VERSION_DISTINCT`, rule `guard.work-version:distinct:<pre>-vs-<pub>:<title band>` with `<pre>` = `preprint` (identifier evidence) or `preprint-record`, `<pub>` = `publisher-doi` or `published-record`, band `title-similar` / `title-dissimilar` / `title-absent`; on a DISTINCT pair a preprint-server DOI against a publisher DOI is version evidence, not a DOI conflict (24.10) |
| authoritative conflict | two different publisher DOIs (or any other authoritative disjointness) | CONFLICT (decided first, unchanged) |
| POSSIBLE | only with `title.tokenJaccard` >= 0.9: one side preprint (established, mixed or venue label), the other published (established, mixed or venue label), not both established | never ACCEPTED: UNRESOLVED `WORK_VERSION_POSSIBLE` (accept codes dropped); a REJECTED / UNRESOLVED outcome keeps its outcome and records the rule |
| YEAR_AND_VENUE (provisional rule, named in p0r6) | only with `title.tokenJaccard` >= 0.9 and no exact-identifier match: `year.absDiff` >= 1 AND `venue.tokenJaccard` < 0.1 | never ACCEPTED: an accepting or LLM-band outcome becomes UNRESOLVED `WORK_YEAR_AND_VENUE_DISAGREE` (accept codes dropped), rule `guard.work-provisional:year-and-venue-disagree`; a REJECTED / UNRESOLVED outcome keeps its outcome and only records the rule. NOT established version identity |
| NONE | anything else, including missing evidence, year alone, venue alone | the ordinary rules |

Version-evidenced pairs are never sent to the LLM (`llm:not-sent:work-version`; for the provisional YEAR_AND_VENUE case `llm:not-sent:work-provisional` since p0r7); an LLM accept for one is overridden (`guard.work-version:llm-accept-overridden`; for the provisional YEAR_AND_VENUE case `guard.work-provisional:llm-accept-overridden` since p0r7, section 26.3). Every version-evidenced decision also records `publication-type:a:<class>[tags]` and `publication-type:b:<class>[tags]`. No `VERSION_OF` link is created.

**Gap 2 (arXiv vs preprint-server DOI).** An arXiv record and a preprint-server-DOI record are BOTH preprints: no rule or class treats them as automatically distinct (they are never DISTINCT or POSSIBLE by their types, and an arXiv ID never conflicts with a DOI) or as automatically one (no rule maps one to the other; only a shared identifier or the ordinary bibliographic and score rules can accept them, and only an established distinction or an authoritative conflict can separate them). The p0r5 class name "preprint-only" was identifier-only; the p0r6 class "preprint" is the same for both and C5 never separates two preprints.

**Clustering (C5).** C5 uses the same ESTABLISHED classes, record-based too (`Clustering.cluster(..., records)`; `Clustering.works` passes `VerifiedInputs.records`, the verified DBLP sidecar of every DBLP work signature). A CoRR anchor without identifiers no longer lets a publisher-DOI record join a preprint through it, and an identifier-less DBLP `inproceedings` anchor never takes an arXiv-only record.

**Real data.** All 15 DBLP works of the sample are `inproceedings` records with a publisher DOI; every source work carries the same publisher DOI or no identifier; there is no arXiv ID, preprint DOI or CoRR record. So no pair has publication-type evidence, and er-run-v8 work decisions are identical to er-run-v7 (25.9).

**Tests** (`WorkVersionSuite`): "ER-7 gap 1: a DBLP CoRR record without identifiers vs a publisher DOI is DISTINCT"; "ER-7 gap 1: record-level preprint evidence is DISTINCT on every path, at any title" (deterministic, probabilistic at title Jaccard < 0.9 under an accept-all band, EXACT_ID through a shared OpenAlex W, the LLM band with an accept-all double that is never called, and the CoRR sidecar classification under a non-CoRR key); "ER-7 gap 1: a DBLP inproceedings record vs an arXiv-only preprint is DISTINCT" (and the MIXED control); "ER-7 gap 2: an arXiv record and a preprint-server-DOI record are never automatically apart"; "ER-7 gap 1: C5 uses the record classes (also through a third record)"; "ER-7: year AND venue disagreement is the named provisional rule, not version identity"; "POSSIBLE: a preprint venue label (no identifier, no record class) is never ACCEPTED"; the earlier ER-5 / ER-6 tests (updated where p0r6 changes the fixture's meaning: a DBLP `inproceedings` fixture record with only a preprint identifier is now MIXED, so those fixtures moved the preprint side to a source work or a CoRR key; `ResolverSuite` "F5: a DBLP work and an OpenAlex version of one arXiv base ..." uses a CoRR key).

### 25.3 What the evidence classes do NOT claim

- A DBLP record type or a CoRR key is evidence about the RECORD, not proof about the paper: DBLP misclassification would mislead the resolver exactly as a wrong identifier would. That is why only non-contradictory evidence establishes a class, and contradictory records are MIXED (UNRESOLVED when titles are highly similar, ordinary rules otherwise).
- A conference paper and its extended journal article are kept apart only when they carry different publisher DOIs (CONFLICT) or, for DBLP x DBLP pairs, never merged (`DBLP_DUPLICATE_CANDIDATE`). Two published records of different DBLP record types (`inproceedings` vs `article`) are not DISTINCT by type alone in p0r6: both are "published", and conference vs journal by record type is not a ruling of this revision (open question for the human).
- Two different preprint-server DOIs (for example a bioRxiv DOI and a Research Square DOI for one preprint) are an authoritative DOI CONFLICT, as in p0r5 (open question: the Gap 2 reasoning could apply to them too; not changed without a ruling).

### 25.4 Code identity `er-code-digest-v3` (specific human authorization H7-A1)

Made under H7-A1 (Write/Edit of `resolve/CodeIdentity.scala` and its tests, specific to this correction). It closes the two ER-6 residuals of section 24.1, without becoming a general JVM security framework:

- **Class shadowing.** For every hashed `.class` file of the module code source and of each core code source, the class loader of that code (`classOf[CodeIdentity]`'s loader for the module, each core anchor's loader for core) must resolve the resource name to EXACTLY ONE classpath location, inside the hashed code source (`CodeIdentity.shadowingFindings`). The same class name available from a second classpath entry (before or after the hashed one), or resolving only outside the hashed tree, makes the running identity uncomputable (`Left("class shadowing or a class outside the hashed code ...")`), so `CodeIdentity.current` fails and `runningFindings` refuses every recorded identity: no run, calibration, freeze or held-out evaluation can proceed in that JVM.
- **Configuration resources.** `configResourceDigest` = SHA-256 (tag `er-code-digest-v3/config-resources`) over the ordered `<name> <index> <sha256 of bytes>` lines of every `reference.conf`, `application.conf`, `application.json` and `application.properties` resource visible to the class loader core's `ConfigLoader` uses, in that loader's order (the order Typesafe Config merges `reference.conf` files). Core's `reference.conf` (outside `scholarchain/core/`) and any other copy on the classpath are bound by their bytes. Recorded as `er.configResourceDigest` in run manifests and in the code identity of calibration reports and freezes; checked by `runningFindings` and by held-out evaluation for every ER run.
- **Effective configuration.** The decision-affecting values the policy actually uses are bound by the policy descriptor (`er-policy-descriptor-v2`): each kind's `policyVersion`, threshold set, accept / reject / LLM band and `blocking.version`, `blocking.maxBlockSize`, `blocking.coauthorContextMaxTeamSize`, as LOADED (after core's merge of file and `reference.conf`). A byte-only change (a comment) leaves the policy digest unchanged; a changed effective value changes it.
- **Method.** `CodeIdentity.MethodId` = `er-code-digest-v3`; `er-code-digest-v1` and `er-code-digest-v2` records are never the running code (no configuration digest), so ER runs, calibration reports and freezes made before ER-7 are refused for evaluation. The module, core and library digests themselves are computed as in v2 (same tags), so they stay comparable.
- **Not covered (stated honestly):** the JDK; library classes are hashed per jar but not checked for shadowing; a class name that is NOT a hashed name (a new class in another classpath entry) is not a finding, because the hashed code never refers to it by name (reflection by such a name is not modelled); a custom class loader that defines classes from other bytes than its `getResources` reports is out of scope.
- **Tests** (`CodeDigestSuite`): "ER-7 H7-A1: a class available from a second classpath location fails closed" (duplicate before / after the hashed tree, a class resolving outside it, a missing class, a non-hashed extra class as control, jar code sources); "ER-7 H7-A1: a shadowed core class or another reference.conf invalidates the identity" (the module's own code loaded through a fresh class loader over the test classpath: with an identical `ParsedName.class` in an earlier entry, or an identical `Scorer$.class` in a later entry, `CodeIdentity.current` is `Left(... class shadowing ...)`; with another `reference.conf` first, the configuration digest differs); "ER-7 H7-A1: the running module and core classes are not shadowed"; "ER-7 H7-A1: configuration resources (reference.conf, application.*) are bound by bytes" (content, an added copy before or after, merge order, `application.conf`); "ER-7 H7-A1: the policy digest binds the EFFECTIVE configuration values, not file bytes"; "an identity is the running code only if method and all four digests match" (v1 and v2 records refused). `EndToEndSuite`: "ER-5 Major 2 / ER-7: runs and freezes bind the running module, core, library and config"; "ER-7 H7-A1: held-out refuses ER runs that recorded other configuration resources" (also calibration, and a freeze recording other configuration resources does not pass `verifyFreeze`).

### 25.5 Adjudicator identity (human ruling D)

- For the current human evaluation ONLY the unavailable adjudicator is allowed, recorded `none-unavailable`.
- Every run records an implementation identity PRODUCED BY THE CODE (`AdjudicatorIdentity.of`): `er.adjudicatorImplementation` = the runtime class name of the adjudicator (`scholarchain.entityresolution.resolve.Adjudicator$Unavailable$` in real runs) and `er.adjudicatorImplementationCoverage` = `er-module-code-digest` when that class was loaded from the module's own code source (so its class file is one of the files `er.codeDigest` hashes and the shadowing check covers), otherwise `not-covered`.
- `calibrate`, `freeze` (through the calibration report) and `held-out` refuse ER runs unless they recorded the model version `none-unavailable`, the implementation `Adjudicator$Unavailable$` and module coverage (`AdjudicatorIdentity.evaluationFindings`); the calibration report records `adjudicatorImplementation`; `freeze` and `verifyFreeze` refuse any adjudicator model other than `none-unavailable` and a report without the implementation. The code identity checks then bind that class file to the running code.
- Test doubles stay test-only and distinguishable: an adjudicator other than `Adjudicator.Unavailable` that reports `none-unavailable` (any casing) is refused by `RunResolution.resolve` and `RunOutputs.assemble` (`AdjudicatorIdentity.refusal`); doubles live in test classes, so their coverage is `not-covered`.
- **Deferred, and REQUIRED before any real LLM-adjudicated metric is reported:** stronger binding of a future live adapter (the client implementation and its code digest, model identifier as served, endpoint, prompt text attestation and response provenance). Until then a programmatic adjudicator is bound only by its class name, coverage and model version string (section 24.11, m-2), and no LLM-adjudicated metric may be reported.
- **Tests** (`EndToEndSuite`): "ER-7 ruling D: evaluation verifies the adjudicator implementation the runs recorded" (another implementation, `not-covered`, a missing implementation, and a freeze with another model are refused); "ER-7 ruling D: a test double is never recorded as none-unavailable".

### 25.6 Name order on supplied candidate pairs: `er-name-order-v1` (human ruling E)

- **Scope:** MATCHING of supplied researcher candidate pairs (MatchCandidates and verified identifier-group pairs). It does not change blocking-v1 or features-v1, generates no candidate, and does NOT improve candidate-generation coverage: name-order swaps that blocking-v1 does not block stay candidate-generation misses (gap G11; the 10 unblocked similar-name pairs of er-review-v1 are unchanged).
- **Rule (module-local feature under p0r6, disclosed):** a display name with exactly one comma and two non-empty parts, not a generational suffix after the comma, is read `Given Family` (`Zhang, Wei` -> `Wei Zhang`); then, when no pair of display names has the same folded tokens in the same order but some pair has the same multiset of at least two folded tokens in another order (`Zhang Wei` vs `Wei Zhang`), the two names are aligned. When either applies, the features-v1 NAME features (`name.jw`, `name.tokenJaccard`, `name.familyEqual`, `name.initialsCompatible`, `name.firstGivenFull`) are recomputed with core `CandidateFeatures.researcher` on the reoriented names and used as the EFFECTIVE name features by the exact-ID name guard, the deterministic researcher rule and er-score-v1. The decision's `features` stay the features-v1 values; `rulesFired` records `name-order:er-name-order-v1:comma-form` / `:swapped-order` and every changed effective value (`er-name:<key>=<value>`).
- **Why module-local:** features-v1 parses the last token as the family name and cannot express either form; a features-v2 change would be a core change (domain-engineer) and is not needed for supplied pairs.
- **Risk:** swapped-order equality is name evidence only; the common-name cap (24.4) still requires independent evidence for a PROBABILISTIC accept, and the deterministic rule still needs the same author slot of one DOI.
- **Real data:** no decided real pair is reoriented (er-run-v8 rules identical to er-run-v7).
- **Tests** (`RequiredFeaturesSuite`): "ER-7 E: a swapped name order on a supplied exact-ID pair passes the name guard" (and the different-name control keeps `ID_NAME_INCOMPATIBLE`); "ER-7 E: swapped and comma-form names on a supplied same-slot pair (deterministic rule)" (`Zhang Wei`, `Zhang, Wei`, `Zhang, W.`); "ER-7 E: name-order handling is not candidate generation (blocking-v1 is unchanged)"; "ER-7 E: NameOrder units: comma forms, suffixes, unchanged names".

### 25.7 Required features (human ruling E)

- **Semantic Scholar / repository URL:** the validated `--extra-identifiers` path with its end-to-end decision tests is accepted by the human. Both are ABSENT from the real sample (no dataset carries them; real runs supply no file; `er.extraIdentifiers` = 0 in er-run-v8). The optional core schema expansion (24.6) is deferred.
- **Citation neighbourhood:** conditional on availability; UNAVAILABLE (no contract or dataset carries citations); acquisition and contracts deferred.
- **OpenAlex work IDs:** reachable through the EXISTING core input path `WorkRecord.externalIds` (scheme OPENALEX, a `W` ID) of a DBLP work, which `WorkSignature.forDblpWork` turns into `openalexIds`; blocking-v1 then builds an `id-openalex-work` identifier group, and the pair is decided on the EXACT_ID path (`OPENALEX_WORK_MATCH`), or `OPENALEX_WORK_CONFLICT` on a supplied pair with different W IDs. **Why the normal blocking path does not reach it on real data:** the DBLP SPARQL extract writes no OpenAlex ID into any DBLP `WorkRecord.externalIds`, and blocking-v1 eligibility needs a DBLP side, so every `id-openalex-work` group holds the one OpenAlex record (96 groups, all UNIQUE) and yields no pair. No contract change is proposed: the existing field can carry the IDs; supplying them is an upstream data question (hadoop-engineer / dataset-engineer). Tests: 24.7 table.
- **Name order:** 25.6.

### 25.8 Evaluation checkpoint (human ruling F; prepared only, no commit by entity-resolution-engineer)

**Current for p0r7 (ER-8):** configuration names `er-resolution-v1.p0r7.{researcher,work}.conf`, combined policy `er-resolution-v1.p0r7`, code digest `er-code-digest-v4`, report schema `er-evaluation-report-v4`, freeze schema `er-policy-freeze-v4`, adjudicator `none-unavailable` (`Adjudicator$Unavailable$`, coverage `er-module-code-digest`). Every tool runs through `entityResolution/runMain`, which is FORKED (BE-8, section 26.4) — the only runtime with a code identity; an in-process run is refused. ER runs, calibration, freeze and held-out must all be produced by `runMain` from the SAME compiled checkpoint.

After review, the HUMAN creates a LOCAL provisional evaluation checkpoint commit in the scratch clone (not `main`, not pushed). The tools then run against a clean tree at that checkpoint; labels and every generated artifact live OUTSIDE the tree and every path is an argument (no tool writes into the tree; sbt writes only the git-ignored `modules/*/target/`). The exact sequence:

1. **Checkpoint (human).** In the scratch clone, commit the candidate on a local branch (for example `er-eval-checkpoint-1`); record `REV=$(git rev-parse HEAD)`. Confirm `git status --porcelain` prints nothing. Do not edit, format or clean the tree from here to step 8, so every step runs the same compiled code (the code identity is computed from the compiled classes; a recompilation that changes them makes earlier steps' records unusable).
2. **Paths (all outside the tree).** `Q` = the frozen queue `p5/review/er-review-v1` (or the byte-identical packaged `datasets/review/er-review-v1`; read only); `LBL` = the human's labels directory (for example `/home/logan/scholarchain-evidence/er-review-v1-labels/`, holding `calibration.csv` and `held-out.csv`); `E` = a NEW evaluation directory (for example `/home/logan/scholarchain-evidence/er-eval-v1/`); `SRC`, `BLK` = the accepted Phase 4 source and blocking run directories; `CR`, `CW` = `modules/entity-resolution/policy/er-resolution-v1.p0r7.{researcher,work}.conf` at the checkpoint.
3. **ER runs from the clean tree** (er-run-v8 and er-run-v9 are attested dirty and can never be used for evaluation; their registries can be carried):
   `RunResolution --kind RESEARCHER --config $CR --out $E/runs/researcher --code-revision $REV --tree-state clean --issued-registry p5/review/er-run-v9/researcher/issued-researcher-id/part-00000.jsonl $BLK $SRC` (the er-run-v8 registry `p5/review/er-run-v8/researcher/issued-researcher-id/part-00000.jsonl` is equivalent: identical anchor -> ID map, section 26.7)
   `RunResolution --kind WORK --config $CW --out $E/runs/work --code-revision $REV --tree-state clean $BLK $SRC`
   (through sbt: `entityResolution/runMain scholarchain.entityresolution.resolve.RunResolution ...`).
4. **Validate calibration labels:** `ValidateLabels $Q $LBL/calibration.csv --split calibration` (prints counts and findings; writes nothing).
5. **Calibrate:** `EvaluationMain calibrate $Q $LBL/calibration.csv $E/calibration-report.json $E/runs/researcher $E/runs/work`. The human reviews it. ANY threshold or rule change is a new policy label (p0r7 ...), a new checkpoint and new runs: back to step 1.
6. **Freeze (once per queue version, human rule):** `EvaluationMain freeze --queue $Q --researcher-config $CR --work-config $CW --adjudicator-model none-unavailable --calibration-labels $LBL/calibration.csv --calibration-report $E/calibration-report.json --frozen-at <ISO instant> --out $E/freeze/freeze.json` (the held-out log is bound to `$E/freeze/`).
7. **Validate held-out labels (completeness only):** `ValidateLabels $Q $LBL/held-out.csv --split held-out --freeze $E/freeze/freeze.json --researcher-config $CR --work-config $CW --adjudicator-model none-unavailable --calibration-labels $LBL/calibration.csv --calibration-report $E/calibration-report.json`.
8. **Held-out evaluation (once):** `EvaluationMain held-out --queue $Q --held-out-labels $LBL/held-out.csv --freeze $E/freeze/freeze.json --researcher-config $CR --work-config $CW --calibration-labels $LBL/calibration.csv --calibration-report $E/calibration-report.json --out $E/held-out-report.json $E/runs/researcher $E/runs/work`.
9. **After:** `git status --porcelain` still prints nothing; the reports cite the checkpoint `REV`, the labels SHA-256s, the freeze-file SHA-256 and the run IDs. Moving the checkpoint to `main` is a separate human decision.

### 25.9 Queue reproduction and real runs er-run-v8 (threshold set p0r6, PROVISIONAL, attested dirty, no labels)

- **Queue:** `BuildReviewQueue` rebuilt the queue into `p5/review/er7-queue-repro/`; all four files are `cmp`-identical to the frozen `p5/review/er-review-v1/`.
- **Runs** (`p5/review/er-run-v8/`, same inputs, adjudicator `none-unavailable`, no extra identifiers, `--code-revision 33fe10bf...` with `--tree-state dirty`): RESEARCHER `run-cfc309c9-c068-43b1-bbb0-5c0c5b526ecb` (`--issued-registry` = er-run-v7 `issued-researcher-id`), WORK `run-e5fb3f08-30f8-421f-9e23-69a1698f7f47`. Code identity `er-code-digest-v3`: module `3c68aa83...88eb`, core `f1526bf1...fbc5` (unchanged), libraries `faa432b4...5e7c` (unchanged), configuration resources `4517bf03...ef6c`; adjudicator implementation `Adjudicator$Unavailable$`, coverage `er-module-code-digest`.
- **Compared pair by pair with er-run-v7:** the same 183 RESEARCHER and 30 WORK pairs; outcome, path, confidence, reason codes, features AND rules are identical for every pair (excluding the `thresholds:` label `p0r5` -> `p0r6`). Explanation: the sample has no arXiv ID, preprint DOI or CoRR record and every DBLP work is an `inproceedings` record with a publisher DOI (no publication-type evidence, 25.2); no year-and-venue case (every work pair shares a DOI); no comma-form or swapped name on a decided pair (25.6); the adjudicator is unavailable as before and no pair is in the LLM band. Only the manifests differ (policy labels and digests, `configHash`, code identity method and digests, the new `er.configResourceDigest`, `er.adjudicatorImplementation`, `er.adjudicatorImplementationCoverage`).
- RESEARCHER: 170 EXACT_ID ORCID ACCEPTED, 3 DETERMINISTIC ACCEPTED, 1 PROBABILISTIC ACCEPTED, 9 CONFLICT; WORK: 30 EXACT_ID DOI ACCEPTED; operational review queue: the 9 CONFLICT decisions; 84 canonical researchers (79 ACCEPTED, 5 CONFLICT), 15 work clusters, no cluster violation.
- **Registry continuity:** 84 entries, all `reused` (issued by `run-d3686452-...` under `er-resolution-v1.p0r2.researcher`); the anchor -> ID map is identical to er-run-v7 (and so to v3-v6); the 84 canonical researcher IDs (82 `orcid:`, 2 `sc-researcher:`) are identical.

### 25.10 Behaviour changes that test-engineer's tests assert the old way

Listed precisely in the ER-7 report (their files are not edited here): every test that loads the `p0r5` configuration files or labels (now retired), and three `WorkVersionAdversarialSuite` tests whose meaning p0r6 changes (an `inproceedings` fixture record with only an arXiv ID is MIXED; the year-and-venue code is `WORK_YEAR_AND_VENUE_DISAGREE`).

---

## 26. ER-8 / ER-8b revisions (human rulings, 2026-11-09, third and fourth sets; threshold set `p0r7`)

Status: PROPOSED, needs match-policy review. p0r6 is not ratified, and neither is p0r7. Every item was decided a priori: calibration labels for er-review-v1 now exist outside the tree, but entity-resolution-engineer never opened them, and no calibrate, freeze or held-out evaluation has been run. Everything below that describes what the resolver decides is resolver behaviour, NOT labelling guidance (section 13.6).

### 26.1 Policy identifier `p0r6` -> `p0r7`

All ER-8 corrections are batched into `p0r7` BEFORE its first recorded run (er-run-v9, 26.7). A p0r7 run is now recorded, so `p0r7` is never reused for different behaviour.

| Item | Old | New |
|---|---|---|
| Threshold set | `p0r6` (ER-7) | `p0r7` (ER-8); `p0r6` SUPERSEDED and RETIRED for new runs (refused in any casing, like `p0`, `p0r2` .. `p0r5`) |
| Kind policy versions | `er-resolution-v1.p0r6.{researcher,work}` | `er-resolution-v1.p0r7.{researcher,work}` |
| Files | `policy/er-resolution-v1.p0r6.{researcher,work}.conf`, BYTE-IDENTICAL as history (`3df703b6330ff5d92212ac78e48e509420b966226e282906865564e5beebf4ee`, `27fb48bc0df73f198851d0b532a37193f636e13c96ea1a57d5a766298ce81b85`; er-run-v8 cites them) | `policy/er-resolution-v1.p0r7.{researcher,work}.conf` (`63e2476d6c3a0cdc74373dc3a5fa9f8e2a90be6c9142f54e767ef235cd412b09`, `ee74a06e4667315ae517a13ca6fd67fd9a42ef5af073b20834cf9c95fd63f6a1`) |
| Rules | p0r6 | p0r6 rules unchanged in substance; the provisional year-and-venue LLM rule strings are renamed (26.3); duplicate input keys are rejected (26.2); the rule ladder states both, and that DBLP record types alone never establish distinct versions |
| Code identity | `er-code-digest-v3` | `er-code-digest-v4` (26.4) |
| Schemas | `er-evaluation-report-v3`, `er-policy-freeze-v3` | `er-evaluation-report-v4`, `er-policy-freeze-v4` (26.5) |
| Thresholds | p0 values | unchanged (PROVISIONAL) |
| Kind policy digests | p0r6 (er-run-v8): `991ee64e...1138` (R), `7db75a60...b884` (W) | p0r7 (er-run-v9): `237d48de5863eb6565e1afe88dfac57b300842b8c09500124172529419cf525b` (R), `1e885070721738f786c28f2d93806c08bdd4b431a862b58796b9f29fa24f11b4` (W) |

The files `er-resolution-v1.{p0,p0r2,p0r3,p0r4,p0r5,p0r6}.*.conf` are unchanged (SHA-256 checked by `RulesSuite`). No existing run directory, manifest or report under `p5/review/**` was modified.

### 26.2 Duplicate input keys (m1; fail-open before ER-8)

- **Defect:** `InputChecks.signaturesMatchSources` (`in.metadata.map(m => m.value.workId -> m.value).toMap`), `VerifiedInputs.records` (`groupBy(workId).head`) and `Contexts` built maps keyed by DBLP work ID from `dblp-work-metadata`. A duplicate row, identical or conflicting, silently kept one row.
- **Fix:** `InputChecks.uniqueKeys` counts keys WITHOUT building a keyed map and rejects every key that occurs more than once, identical or conflicting. Each finding names the dataset, the key and the count: `<dataset>: duplicate key <keyName> '<key>' (<n> records; ...)`.
- **Where it runs:** at `ReviewInputs.load`, before any consumer exists, and again first in `VerifiedInputs.verify`, `QueueBuilder.build` and `InputChecks.signaturesMatchSources`. A rejected input therefore produces no decision, evidence, review queue or output, and no output directory is created.
- **Keys checked:**
  - `dblp-sparql-extract/work` and `/dblp-work-metadata`: `workId` (since HA14 the finding names the chosen route's job, `dblp-sparql-extract` or `dblp-xml-extract`; section 1);
  - `source-normalize/source-work`: `sourceRecordId`;
  - `source-normalize/source-person`: `sourceRecordId` and `ref`;
  - `candidate-signature`: `ref`;
  - `match-candidate`: `pairId` (previously only reported after the map was built in `QueueBuilder`);
  - `exact-identifier-group`: scheme + normalized value (previously a duplicate group passed).
- **Maps over input records** (`Contexts`, `VerifiedInputs.records` and `sigs`, `QueueBuilder` signatures and candidates, `Clustering.externalIds`) now use `InputChecks.uniqueMap`. It throws on a duplicate key, which can happen only for a hand-built input that skipped the checks; it never silently keeps one row.
- **Audit of every other keyed `toMap` / `groupBy` over loaded inputs:**

  | Site | Status |
  |---|---|
  | `LoadedQueue.byId` | `load` rejects duplicate `reviewPairId` |
  | Evaluation `weight` (queue manifest strata by kind / stratum / split) | was fail-open; `LoadedQueue.load` now rejects duplicate strata keys |
  | `ErRun.byPair` | `load` rejects duplicate `supportRef` |
  | Evaluation `labelOf` | labels reject `DUPLICATE_ROW` |
  | Evaluation `byKind` | two runs of one kind are refused |
  | Labels CSV `col` | `COLUMN_DUPLICATED` rejected |
  | Prior registry `priorByAnchor` | duplicate anchors / IDs are findings |
  | Extra identifiers | duplicate assertions rejected |
  | `VerifiedMembership` | duplicate block records rejected; member lines checked by the core verifier |
  | LLM output | duplicate JSON keys rejected (`DupScan`) |
  | Option parsers | `given twice` rejected |

  The remaining `groupBy` / `toMap` calls are over derived values, not loaded input records, and are left on purpose:
  - union-find roots, cluster states and adjacency;
  - `Clustering.externalIds` `groupBy((scheme, normalized)).head`, which deduplicates one identifier asserted by several member records, in a deterministic member order;
  - run-output counts.
- **Residual (not a `toMap` / `groupBy`, reported only):** duplicate keys inside ONE JSON object of the files read with `ScholarJson.read` (queue manifest, run report, freeze, calibration report) are not detected; upickle keeps the last one. The core `Wire` codec (every input record and run manifest) does detect them.
- **Real data:** the accepted Phase 4 sample and the frozen queue reproduction are NOT rejected (26.7).
- **Tests:** `DuplicateInputKeysSuite`:
  - "ER-8 m1 control: the valid fixture inputs are not rejected";
  - "... identical AND conflicting duplicates of every checked key are rejected" (16 cases, each through `uniqueKeys`, `VerifiedInputs.verify`, `QueueBuilder.build` and `signaturesMatchSources`);
  - "... maps over input records never silently keep one of duplicate rows";
  - "... duplicate dblp-work-metadata rows on disk: no run output, no review queue" (`RunResolution.run` and `BuildReviewQueue.run`: Left and no output directory, identical and conflicting; control runs);
  - "... duplicate strata rows in a queue manifest are refused by the queue loader".

### 26.3 Version semantics under p0r7 (m3; record type; resolver behaviour)

**m3:**
- A provisional year-and-venue decision records no "work-version" in any rule string or reason. Its LLM-band rule is `llm:not-sent:work-provisional` (was `llm:not-sent:work-version`). Its defense-in-depth LLM override is `guard.work-provisional:llm-accept-overridden` (was `guard.work-version:llm-accept-overridden`). Its guard and code are unchanged: `guard.work-provisional:year-and-venue-disagree`, `WORK_YEAR_AND_VENUE_DISAGREE`.
- The established publication-type paths (DISTINCT, POSSIBLE) keep `llm:not-sent:work-version`, `guard.work-version:*` and `WORK_VERSION_*`. `VersionEvidence.family`, `notSentRule` and `llmOverrideRule` produce the names.
- Evaluation's rule-forbids-accept recognition (`ErRun.parse`: `guard.work-version:` or `guard.work-provisional:`) covers both, which is tested.

**DBLP `inproceedings` versus `article` ALONE is insufficient to establish distinct publication versions.** What p0r6 did, and p0r7 still does, for a pair whose only distinguishing evidence is the record type (two non-CoRR DBLP records, no identifiers):

| Path | Behaviour | Treated as DISTINCT? |
|---|---|---|
| classes | both `published` by record (`dblp-record-type:inproceedings` / `:article`); `WorkVersions.of` = NONE | no |
| EXACT_ID (shared DOI) | an exact-ID match; one DOI on two DBLP records is a DUPLICATE group, so `ID_GROUP_DUPLICATE` UNRESOLVED; never REJECTED | no |
| DETERMINISTIC | the ordinary rule (`DET_TITLE_YEAR_AUTHORS` ACCEPTED when title, year and authors are equal) | no |
| PROBABILISTIC | the ordinary bands (ACCEPTED under an accept-all band in the test) | no |
| LLM band | sent to the adjudicator like any band pair (no version evidence keeps it out) | no |
| clustering | no C5 (both published); two DBLP works are never merged (`DBLP_DUPLICATE_CANDIDATE`, UNRESOLVED at cluster level) | no |

No path treats record type alone as DISTINCT, so no code change was needed.
- The only record-only DISTINCT case is a CoRR record (a `journals/corr/` key, or an `article` in the journal `CoRR`) against a published record. Its evidence is the CoRR classification, which the ER-7 ruling named as reliable preprint evidence, not article-versus-inproceedings.
- A conference paper and its extended journal article are kept apart only by different publisher DOIs (CONFLICT), or, as two DBLP records, by never merging.

Tests: `RecordTypeAndProvisionalSuite`: "ER-8: the two records are classified published / published (record type only)", "ER-8: inproceedings vs article alone is never DISTINCT on any path", "ER-8: in clustering, record type alone is no C5 case; two DBLP works never merge", "ER-8 m3: provisional year-and-venue decisions record no work-version rule string"; `WorkVersionSuite` (the DISTINCT band path keeps `llm:not-sent:work-version`).

**Different preprint-server DOIs** (for example bioRxiv and Research Square for one preprint) may remain an authoritative DOI CONFLICT. **A resolver CONFLICT is not automatically a human DIFFERENT label** (26.6).

### 26.4 Code identity `er-code-digest-v4` on the forked runtime (specific human authorization H8-A1)

Made under H8-A1 (Write/Edit of `resolve/CodeIdentity.scala` and its module tests, specific to this correction).

**Problem (v3):** only the classpath root of the `CodeIdentity` anchor (and those of the core anchors) were hashed. ER or core classes in ANOTHER root (a second classes directory or jar) were neither hashed nor detected unless they shadowed a hashed name.

**Runtime decision (human ruling, ER-8b option 1; build-engineer BE-8):** `entityResolution` tests and `runMain` / `run` run in forked JDK 17 child JVMs. Tests run from class directories. `runMain` runs from sbt's background classpath copy, so `java.class.path` holds jars. The verified loader chain is `AppClassLoader > PlatformClassLoader > bootstrap`. Forking is an execution choice, not proof by itself; the checks below verify the layout actually running.

**v4 design (hash all roots; refuse what cannot be enumerated):**
1. **Enumerate the loader chain** of the module's class loader (`CodeIdentity.loaderChain`). Accepted types:
   - the JDK application loader, whose roots are `java.class.path` (missing, empty or empty-entry values are refused);
   - the JDK platform loader (JDK modules only; no classpath roots);
   - an EXACT `java.net.URLClassLoader` (roots = `getURLs`) — ANALYSIS ONLY since ER-8c (below);
   - the bootstrap loader (roots = `jdk.boot.class.path.append`, normally none).

   Every other loader type is refused, including every sbt in-process loader (`sbt.*`, `xsbt.*`) and any `URLClassLoader` subclass. **In-process execution therefore has no running identity:** runs, calibration, freeze and held-out are refused there.

   **Production chain (ER-8c F2, applying the ER-8b ruling; reported to the human as a decision applied from that ruling):** the running identity (`CodeIdentity.current`, `runningFindings`, and everything that records or verifies an identity) is computed ONLY when the enumerated chain is exactly `CodeIdentity.SupportedChain` = JDK application loader > JDK platform loader > bootstrap, the verified forked runtime. A chain with an exact `java.net.URLClassLoader` layer is enumerable but refused for production ("not the supported runtime chain"); it is reachable only through the analysis helper `CodeIdentity.analysisIdentity` (tests and audit; never recorded, never accepted).
2. **Roots must be `file:` URLs.** Nested or `jar:` roots are refused. A jar's manifest `Class-Path` entries are enumerated too (they must be `file:`). Unreadable jars are refused. A jar with multi-release `META-INF/versions/*/scholarchain/` entries is refused. A named boot-layer module that defines `scholarchain` packages is refused, and so is module code in a named module.
3. **Agreement** (`agreementFindings`), the `java.class.path` agreement for the application loader: every location the loader serves for `scholarchain/`, `scholarchain/core/`, `scholarchain/entityresolution/` and `META-INF/MANIFEST.MF` must lie inside an enumerated root (`jrt:` is accepted only for the manifest probe). Otherwise the identity is refused.
4. **Hash every root** of the chain that holds a file under `scholarchain/entityresolution/` (resp. `scholarchain/core/`):
   - **Module:** one root gives that root's v2/v3 per-root digest; several roots give their per-root digests combined under `er-code-digest-v4/module-roots`. The module's own root must be among them.
   - **Core:** always combined under `er-code-digest-v2/core-roots` (so a one-root layout keeps the v3 core digest). Every core anchor must be loaded from one of them and by a loader of the module's chain.
   - Every hashed class file must resolve to exactly one location inside its root (shadowing check, as in v3).
   - Libraries and configuration resources: unchanged from v3.
5. **Method** `er-code-digest-v4`; v1, v2 and v3 records are never the running code.
6. **Symbolic links (ER-8c F1).** A class loader serves classes through symbolic links, while the digest walk does not follow them, so before ER-8c a symlinked package directory or class file was served but neither hashed nor refused. `CodeIdentity.directoryLinkFinding` now refuses, for every directory root and both prefixes (and for the whole root in `filesAt(root, "")`): the root itself being a symbolic link; a symbolic link on the path from the root to the prefix (`scholarchain/`, `scholarchain/entityresolution/`, `scholarchain/core/`); any symbolic link or any entry that is neither a regular file nor a directory at or under the prefix. It runs in `holds` (root selection) and `filesAt` (hashing). The core-anchor check now requires the anchor class to be in the HASHED file list of its root (no path lookup that would follow a link).

**Digest method decision (ER-8c):** `er-code-digest-v4` is KEPT. The digest formula over the hashed files, the tags, the recorded fields and the `Method` text are unchanged; ER-8c only refuses more layouts (links, non-supported chains) before a digest is produced. A v4 identity produced in an accepted layout is therefore computed exactly as before. (The er-run-v9 identity is still not verifiable by the ER-8c code, because the module code changed: its module digest differs.)

**Layouts refused (fail closed):** any chain other than the supported forked chain for the production identity (ER-8c F2), including an exact `java.net.URLClassLoader` layer; a symbolic link at, on the path to, or under a hashed prefix of a directory root, a symlinked directory root, or a non-file non-directory entry there (ER-8c F1); an unknown or custom loader (any non-JDK loader, a `URLClassLoader` subclass, sbt in-process loaders); a non-file or nested-jar root; a missing `java.class.path` with the application loader in the chain; a served `scholarchain` or manifest resource outside the enumerated roots; a multi-release `scholarchain` entry; a named module with `scholarchain` packages; a core anchor outside the enumerated core roots or loaded outside the module's chain; any shadowed class.

**Additional module or core code:** UNIQUE classes in another root (directory or jar) are now HASHED. The digest differs from the recorded one, so verification fails. Changing that code changes the digest. A duplicate of a hashed class is still refused as shadowing.

**Class directories versus jars:** a root's digest depends only on its relative entry names and bytes, so the same code gives the same module, core, library and configuration digests from directories and from jars (tested).
- On real runs: er-run-v8 ran in-process from class directories (v3) and er-run-v9 ran forked from jar copies (v4). The core (`f1526bf1...fbc5`), library (`faa432b4...5e7c`) and configuration-resource (`4517bf03...ef6c`) digests are identical.
- The module digest changed only because the module code changed.
- The TEST runtime additionally hashes the module's test-classes root, because module tests live under `scholarchain/entityresolution/`. Its module digest therefore differs from a `runMain` digest of the same main code. This is consistent because ER runs and evaluation (`RunResolution`, `EvaluationMain`, `ValidateLabels`) are all `runMain`, so both are verified in the same runtime layout.

**Limits (stated honestly):**
- The JDK is not hashed. Library jars are hashed but not checked for shadowing.
- Reflection by a class name that is not on the enumerated roots is not modelled.
- An accepted loader type that defines classes from other bytes than its resources report is out of scope; only JDK types are accepted.
- A jar root without directory or manifest entries that the application loader reads but `java.class.path` does not list is not detectable by the resource probes. Its unique classes would not be hashed (shadowing duplicates still are).
- Forking is an execution choice, not proof; the enumeration and agreement checks are what bind.

**Tests** (`CodeDigestSuite`):
- "ER-8 H8-A1 (1): every module and core root of the forked runtime is enumerated" (chain types, `java.class.path`, agreement, the module, test-classes and core roots cross-checked against resource probes, digests recomputed from the roots);
- "ER-8 H8-A1 (2, 3): UNIQUE module or core code in an additional root is hashed" (directory and jar; changed code; core too; a duplicate module class in a jar stays refused);
- "ER-8 H8-A1 (7): the same code digests equally from class directories and from jars";
- "ER-8 H8-A1 (6): an unsupported class loader or a non-file root fails closed" (a `URLClassLoader` subclass, a `jar:` root, an agreement break);
- the ER-7 shadowing and configuration-resource tests (unchanged, all passing; since ER-8c the fresh-loader cases use the analysis helper `analysisIdentity`);
- "an identity is the running code only if method and all four digests match" (v3 records refused);
- `CodeDigestLinkSuite` (ER-8c): "ER-8c F1 control: a link-free copy of the module root verifies with the same digest"; "ER-8c F1: a symlinked package directory in the main module root is refused"; "ER-8c F1: a symlinked prefix in an extra root (module or core) is refused" (`scholarchain/entityresolution`, `scholarchain/core`, `scholarchain`); "ER-8c F1: a symlinked single class file (main root or extra root) is refused" (and a symlinked root); "ER-8c F2: the production identity accepts only the forked JDK chain" (an exact URLClassLoader chain: analysis Right, `current` Left "not the supported runtime chain").

**Runs after ER-8c:** er-run-v10 (26.10).

### 26.5 Schemas (m7)

- **Report:** `er-evaluation-report-v4`. ER-7 added `adjudicatorImplementation` and the configuration-resource digest of the embedded code identity without a bump; v4 names that content and the v4 code identity.
- **Freeze:** `er-policy-freeze-v4`. Its embedded code identity changed in ER-7 and ER-8.
- Both readers require the exact schema, so v1-v3 reports and freezes are refused fail closed. `EvaluationReport.RetiredSchemas` and `FreezeFile.RetiredSchemas` list them.
- Historical reports and freezes are not rewritten (none exists for real data).
- The held-out log schema `er-held-out-evaluation-log-v1` is unchanged (its content did not change).
- Test: `EndToEndSuite` "ER-8 m7: report and freeze schemas are v4; v1-v3 forms are refused fail closed".

### 26.6 CONFLICT is not a DIFFERENT label

A resolver CONFLICT means "authoritative identifiers disagree; only a human can decide". It is not a claim that the entities differ, and a human may label the pair SAME, DIFFERENT or UNSURE.

How evaluation scores a CONFLICT prediction (`Metrics.block`; unchanged; it does not equate CONFLICT with DIFFERENT):
- It is never a true positive, false positive, rejected-SAME or true negative.
- It counts as an abstention (not decided) in `decisionCoverage`, `abstentionRate` and `conflictRate` over SAME / DIFFERENT pairs.
- A CONFLICT on a SAME pair lowers end-to-end recall only; decided recall and precision ignore it.
- UNSURE pairs are outside every denominator. The confusion matrix shows the CONFLICT row per label.

Test: `MetricsSuite` "ER-8: a resolver CONFLICT is an abstention, never a DIFFERENT label or a negative".

### 26.7 Real runs er-run-v9 and queue reproduction (threshold set p0r7, PROVISIONAL, attested dirty, no labels)

- **Queue:** `BuildReviewQueue` (forked `runMain`) rebuilt the queue into `p5/review/er8-queue-repro/`. All four files (`review-queue.jsonl`, `review-calibration.csv`, `review-held-out.csv`, `queue-manifest.json`) are `cmp`-identical to `p5/review/er-review-v1/`.
- **Runs** (`p5/review/er-run-v9/`, forked `runMain` from jar copies; same inputs; adjudicator `none-unavailable`; no extra identifiers; `--code-revision 33fe10bf...` with `--tree-state dirty`):
  - RESEARCHER `run-6ffb5566-3ae4-4a43-8f44-2cf497d77e4a`, with `--issued-registry` = er-run-v8 `issued-researcher-id`;
  - WORK `run-6ab16ec2-491f-4031-9bca-8527d67e3e5e`.
- **Code identity** `er-code-digest-v4`: module `0a3e689b93375629e30b5fc61b32e35baf2b0a557ef80363e7dda0acf4f8fd6f`; core `f1526bf1...fbc5`, libraries `faa432b4...5e7c` and configuration resources `4517bf03...ef6c`, all three unchanged from v8.
- **Compared pair by pair with er-run-v8:** the same 183 RESEARCHER and 30 WORK pairs. Outcome, path, confidence, reason codes, features, refs and rules are identical for every pair, excluding the `thresholds:` label `p0r6` -> `p0r7`.
- **What differs:**
  - per decision: `policyVersion`, `decidedAt` (the run's `createdAt`) and `decisionId` (whose formula includes the policy version and run);
  - per manifest: run ID, `createdAt`, `configHash`, `er.policyVersion`, `er.thresholdSet`, `er.kindPolicyDigest`, `er.codeDigest`, `er.codeDigestMethod`;
  - in derived records: the run ID, policy label and decision-ID references in provenance, `memberSupportRef` and `joinedBy`.
- **Why the decisions are identical:**
  - no real pair reaches the provisional path that m3 renames, because every work pair shares a DOI;
  - no input key is duplicated;
  - no pair has publication-type evidence;
  - no pair is in the LLM band.
- **Derived outputs:** identity links are the same set (from, to, type), and work clusters are identical after mapping decision IDs to pair IDs.
- RESEARCHER: 170 EXACT_ID ACCEPTED, 3 DETERMINISTIC ACCEPTED, 1 PROBABILISTIC ACCEPTED, 9 CONFLICT. WORK: 30 EXACT_ID ACCEPTED. 84 canonical researchers (79 ACCEPTED, 5 CONFLICT; 82 `orcid:`), 15 work clusters, no cluster violation.
- **Registry continuity:** 84 entries, all `reused`, issued by `run-d3686452-...` under `er-resolution-v1.p0r2.researcher`. The anchor -> ID map is identical to er-run-v8, and the 84 canonical researcher IDs are identical. Registry lines differ only in their provenance (run ID and policy label of the writing run).

### 26.8 Stale text corrected (m5)

Scaladoc:
- `Clustering.ClusterConstraint.C5` (was "p0r5 ... preprint-only by identifier"; now record-based since p0r6);
- `Evaluation.kindOf` (was "`p0`, `p0r2`"; now `KindPolicy.RetiredThresholdSets`);
- `Evaluation.runsCode` (was "three `er-code-digest-v2` digests");
- `Evaluation.verifyFreeze` (was `er-policy-freeze-v3`);
- `Scorer` (weights "p0");
- `WorkVersions` header ("in force as revised in p0r6");
- `PolicyConstants` ("PROVISIONAL (p0r6)");
- `KindPolicy.RetiredThresholdSets` and `retiredMessage` (now name p0r6 and section 26.1);
- the rule ladder ("(p0r6)" labels now read "since p0r6");
- `CodeIdentity` (method text, the module and core digest definitions).

SPEC: the version table, sections 7, 10.1, 10.4, the section 20 heading and the 25.8 checkpoint.

### 26.9 Behaviour changes that test-engineer's tests assert the old way

Listed precisely in the ER-8 report; their files are not edited here. ER-8c changes no decision and no test-engineer-visible API (it adds `CodeIdentity.directoryLinkFinding`, `SupportedChain`, `analysisIdentity`); a test-engineer test that computes `CodeIdentity.current` inside a fresh exact URLClassLoader would now get Left ("not the supported runtime chain"). Every failure in the module gate comes from the retirement of `p0r6`: `ErKit` kind policies and test configurations name `p0r6`. No test-engineer test failed on m1, m2, m3 or m7, but the p0r6 failures may mask later assertions in the same tests.

### 26.10 ER-8c (code review REQUEST CHANGES on ER-8/8b) and real runs er-run-v10

- **F1 (major, symbolic links), F2 (production chain only):** section 26.4 (item 6, the production-chain paragraph, the digest-method decision, layouts refused, tests).
- **F3:** section 25.2 corrected (the provisional YEAR_AND_VENUE row records that a REJECTED / UNRESOLVED outcome keeps its outcome and only records the rule; the provisional override and not-sent rule names since p0r7).
- **Threshold set:** p0r7 KEPT. ER-8c changes code identity verification, not decisions (proved below). Code identity method `er-code-digest-v4` KEPT (26.4).
- **Runs** (`p5/review/er-run-v10/`, forked `runMain` from jar copies, p0r7, same inputs, adjudicator `none-unavailable`, no extra identifiers, `--code-revision 33fe10bf...`, `--tree-state dirty`):
  - RESEARCHER `run-0f82bd99-b59a-4b49-8126-bb28b8d29681`, `--issued-registry` = er-run-v9 `issued-researcher-id`;
  - WORK `run-7711113d-945a-4cbe-a104-1754bbe429da`.
  - er-run-v9 is not modified.
- **Compared with er-run-v9:** the same 183 + 30 pairs. Every decision field other than `decisionId`, `decidedAt`, `runId` and `provenance` (its run ID) is identical: outcome, path, confidence, reason codes, features, refs, `rulesFired` and `policyVersion`.
- **Manifests** differ only in `runId`, `createdAt` and `er.codeDigest` (`0a3e689b...fd6f` -> `ef78a6c03098e781ae133454e88aa680fe88ff4b4b25a9596198892b2d6e770e`, the changed module code). Kind policy digests (`237d48de...525b`, `1e885070...11b4`), core, library and configuration digests and `configHash` are unchanged.
- **Registry:** 84 entries, all `reused` (issued by `run-d3686452-...`); the anchor -> ID map and the 84 canonical researcher IDs are identical to er-run-v9.
- **Queue:** the rebuild `p5/review/er8c-queue-repro/` is `cmp`-identical to `p5/review/er-review-v1/` (all four files).

---

## 27. ER-9 (candidate 2; human rulings 2026-11-09: affiliation, code identity v5, production model adapter; threshold set `p0r8`)

Status: PROPOSED, needs match-policy review. Built in the candidate-2 clone `p5/repo-c2` (from the frozen evaluation checkpoint `b127859`). The evaluated clone, p0r7, every recorded run, the freeze and the held-out record are untouched. Every item was decided a priori: no label was opened and nothing was tuned. Thresholds are unchanged and PROVISIONAL.

### 27.1 Policy identifier `p0r7` -> `p0r8`

| Item | Old | New | Decision-affecting? |
|---|---|---|---|
| Threshold set | `p0r7` (ER-8; the evaluated checkpoint) | `p0r8` (ER-9); `p0r7` RETIRED for new runs, refused in any casing (its files byte-identical: `63e2476d...2b09`, `ee74a06e...f6a1`) | label only |
| Files | `policy/er-resolution-v1.p0r7.{researcher,work}.conf` | `policy/er-resolution-v1.p0r8.{researcher,work}.conf` (`0eda896502502f1c11437adcf04c82f7ac39f20b165f5e13372801033222ce97`, `1163551595b9f6a213d6c6ec5ecc1a39ef96f51caead7a67eb7f1c7d388f6006`) | no (same values) |
| Affiliation | features-v1 key `affiliation.tokenJaccard` never computed; no affiliation evidence | module-local `er-affiliation-v1` (27.2): er-score-v1 bins | YES, for researcher pairs whose BOTH sides carry usable affiliations; no real pair (27.2) |
| LLM adapter | test doubles only; real runs `none-unavailable` | selectable `bedrock-converse` adapter (27.4); default unchanged | only when selected (never by default); every failure stays UNRESOLVED |
| Code identity | `er-code-digest-v4` (5 anchor library jars) | `er-code-digest-v5` (every runtime dependency root, 27.3) | no (identity only) |
| Thresholds | p0 values | unchanged (PROVISIONAL) | - |
| Kind policy digests | p0r7: `237d48de...525b` (R), `1e885070...11b4` (W) | p0r8: `cbac56cbf2f3dad8b40fc0a3135d987e4c7ec14d21d2068cfdfb1bddcefc9a07` (R), `01abcff59c3c4831bedc80db97e006e5be2d6cde1fab6fae6b1645866842cea3` (W) (weights and rule ladder) | - |

### 27.2 Affiliation compatibility `er-affiliation-v1` (module-local)

> **Since p0r11 (ER-9d, section 27.10):** affiliation comparison is implemented; its influence on matching decisions is disabled pending a validated matching policy. Every bin below contributes 0. The weights described in this section are the p0r8 to p0r10 design. Affiliation comparison is NOT validated affiliation matching, and it does NOT by itself satisfy the course's affiliation-compatibility requirement; that remains an open human / course decision.

**Input:** both sides' `ResearcherSignature.affiliations`, compared with the additive pure core function `AffiliationCompatibility.compare` (`affiliation-compat-v1`, domain-engineer DE-9). features-v1 and blocking-v1 are unchanged.

**Where it is recorded:**
- **Not** an additional key in the decision's `features`. The recorded map must stay exactly the features-v1 map (verified against MatchCandidates and recomputed by `CandidateFeatures`), and features-v1's own `affiliation.tokenJaccard` keeps its meaning (never computed in v1).
- The best-pair Jaccard is added ONLY to the effective map er-score-v1 reads, under the module-local key `er-affiliation.bestPairJaccard`.
- The decision records the rule strings `affiliation:er-affiliation-v1:compared`, `er-affiliation:bestPairJaccard=<v>` and `er-affiliation:setJaccard=<v>`, plus the score rule `w:er-affiliation.bestPairJaccard:<bin>:<points>`.
- This is the same approach as `er-name-order-v1` (25.6).

**Missing:** either side has no usable affiliation (empty, blank, punctuation-only or stop-token-only). It contributes exactly 0, adds no key and records no rule.

**Participation:**
- er-score-v1 bins (PROVISIONAL, a priori): >= 0.5 gives +0.5; [0.2, 0.5) gives 0; < 0.2 gives -0.5 (weak negative evidence; affiliations change over time).
- Agreement can never ACCEPT on its own (base -2.0 + 0.5 gives c = 0.18).
- It is NOT independent evidence for the common-name cap (24.4). Reasons: affiliation-compat-v1 has documented false agreements ("Virginia Tech" vs "University of Virginia" = {virginia, tech} vs {virginia} = 0.5 best-pair, still the +0.5 bin; corrected in ER-9c, see 27.9), and common names cluster at large institutions. A name-only accept-band pair with matching affiliations therefore stays capped into the LLM band.
- `IndependentEvidence` keeps its inert features-v1 entry, which is never present.
- The exact-ID, guard and deterministic paths never read it; the authoritative-identifier rules stay above it.

**Real data:** blocking-v1 requires a DBLP-mention side, and DBLP mentions carry no affiliation (DE-9 / DS-9 inventory: `Signatures.scala:118`). So no eligible real pair has affiliations on both sides, and real decisions are unchanged (27.5). Mention-scoped affiliations exist only on Crossref / OpenAlex author positions. Transferring them onto DBLP mentions is a HUMAN match-policy decision; it is NOT implemented. Candidate generation is unchanged.

**Tests** (`AffiliationFeatureSuite`):
- matching, differing and normalised (core folding and stop words) values;
- empty or missing on either side or both (nothing fires);
- scoring bins: never by itself an accept, not independent evidence, works never scored;
- integration through `Resolver`. No normal-input path can carry affiliations on both sides, so the test uses a SUPPLIED MatchCandidate whose two signatures are given affiliations directly, as was done for name order. It shows that the recorded features stay features-v1, the rules are recorded, and the exact-ID and deterministic outcomes are unchanged.
  - **Historical (p0r8 to p0r10 design):** the integration test then asserted that the score changed by exactly +0.5 / -0.5 on the PROBABILISTIC path.
  - **Current (since p0r11, in force under p0r12; records closeout E3, section 27.12):** the test asserts a ZERO affiliation contribution: the score, confidence and band are unchanged on the PROBABILISTIC path, and a computed comparison records the `+0.0` bin contribution and `affiliation:influence-disabled`.

### 27.3 Code identity `er-code-digest-v5` (specific human authorization H9-A1)

**Gap in v4:** the library digest hashed only the jars of 5 anchor classes (scala3-library, scala-library, upickle, ujson, Typesafe Config). Other runtime dependencies on the classpath (upickle-core, upickle-implicits, upack, geny) were neither hashed nor checked.

**v5 definition:**
- **Library roots:** every distinct existing classpath root of the enumerated supported chain that is NOT a module or core tree root. This is every runtime dependency jar or directory actually on the classpath, including manifest `Class-Path` entries.
- **Per-root key** (location independent):
  - a jar: `jar:<sha256 of the jar file's bytes>`. Any changed byte changes it; the same bytes at another path (sbt's background classpath copy for `runMain`, the coursier cache path in tests) give the same key.
  - a directory: `dir:<digest er-code-digest-v5/dir over the sorted '<relative path> <sha256>' lines of every file>`.
  - A directory without files serves nothing and has no key. A missing entry is skipped. Symbolic links (as the root or inside a library directory) are refused.
- **Combination:** `er-code-digest-v5/library-roots` over the SORTED keys.
- **Sanity check:** each `LibraryAnchors` class must be loaded from a hashed library root.
- **Unchanged:** module, core and configuration-resource digests and every refusal: supported chain only (8c F2), link refusal (8c F1), agreement probes, multi-release entries, named modules, shadowing of module and core classes.
- Method `er-code-digest-v5`; v1-v4 records are refused.

**Resolved runtime classpath** (from sbt and from the child JVM, log `logs/er9-test3-run.log`):
- `show entityResolution/Runtime/fullClasspath` (test and runtime layout from class directories): the module classes, the core classes, scala3-library_3 3.3.7, scala-library 2.13.17, upickle_3 4.4.3, config 1.4.9, ujson_3 4.4.3, upack_3 4.4.3, upickle-implicits_3 4.4.3, upickle-core_3 4.4.3, geny_3 1.1.1.
- `show entityResolution/Runtime/fullClasspathAsJars`: the same, with the module and core as jars.
- **Child `java.class.path`** of the forked `runMain`, as printed by `RunResolution` from `CodeIdentity.runningLayout()`: the module jar and the core jar (sbt background copies under `target/bg-jobs/...`), plus 9 library roots with these keys:

  | Library | Key |
  |---|---|
  | scala3-library_3-3.3.7 | `jar:a16e046f...92d0` |
  | scala-library-2.13.17 | `jar:b7822c42...c76c` |
  | upickle_3-4.4.3 | `jar:f68012b4...2351` |
  | config-1.4.9 | `jar:47d13e31...fc37` |
  | ujson_3-4.4.3 | `jar:2fd8083a...a8b2` |
  | upack_3-4.4.3 | `jar:40bc531f...4268` |
  | upickle-implicits_3-4.4.3 | `jar:3bde97b7...73ad` |
  | upickle-core_3-4.4.3 | `jar:9b9be4b6...1ce2` |
  | geny_3-1.1.1 | `jar:39658649...f98b` |

  The keys equal the sha256 of the coursier cache jars, confirmed by `sha256sum` for scala3-library, geny and upickle-core.

**Test JVM:** the test-only jars (munit, sbt test agent and interface) and the test-classes roots are on the test JVM's `java.class.path`; they are hashed too. The test runtime therefore has its own library digest, as it already had its own module digest (test classes). Binding is unaffected: ER runs and evaluation all run as `runMain` with the runtime layout.

**JDK:** the platform and bootstrap classes of the JDK runtime image are NOT hashed. They are outside every classpath root, and hashing the runtime image is out of scope. The JDK vendor and version are RECORDED for information as run-manifest parameter `er.jdk` (for example `Ubuntu 17.0.20.1+1-1-22.04-Ubuntu`); they are not compared.

**Tests:**
- `CodeDigestV5Suite`:
  - "the running layout hashes every non-module, non-core root of java.class.path" (upickle-core and geny included);
  - "a previously omitted dependency jar is hashed; changed bytes change the digest" (relocation does not; a library directory too);
  - "root keys are location independent; refusals stay intact" (symlinked library root or entry refused; supported chain).
- `CodeDigestSuite`: v4 records refused.
- `EndToEndSuite`: v5 method, `er.jdk`, v1-v4 refused by held-out.

### 27.4 Production model adapter `bedrock-converse`

**Provider:** the course names "Amazon Bedrock or an instructor-approved model endpoint". No model ID, region, API or approval exists in the repository, so the provider decision is open (27.7). No HTTP or LLM dependency was added: everything is JDK (`java.net.http`, `javax.crypto`). No test makes a live call, uses a credential or touches the network.

**Structure (`LlmAdapter.scala`):**
- **Provider-neutral parts:**
  - the existing `Adjudicator` interface;
  - the fixed prompt (`Adjudication.PromptText`, `er-adjudicate-prompt-v1`);
  - `AdjudicationInput` JSON as the user message;
  - the EXISTING strict output validator in `Adjudication.run` (every validation code unchanged);
  - the cache, whose meaning is unchanged: key = input digest, prompt version, model version label, policy version; only valid outputs are cached; failures are never cached.
- **`LlmTransport`:** `JdkHttpTransport` in production (redirects never followed); an offline `FixtureTransport` in tests.
- **`CredentialsProvider`:**
  - production `EnvironmentCredentialsProvider` reads the standard AWS credential environment variables at call time (human-managed; CLAUDE.md rule 5);
  - credentials are never logged, recorded or cached (`toString` redacted; checked: no credential in any run file);
  - tests use obviously fake fixture credentials.
- **`SigV4`:** AWS Signature Version 4 with JDK HMAC-SHA256. Canonical URI per non-S3 rules (segments encoded twice), canonical query, signed headers `accept;content-type;host;x-amz-date[;x-amz-security-token]`, service `bedrock`.
- **`BedrockConverseAdjudicator`:**
  - **Request:** `POST https://<endpoint host>/model/<url-encoded modelId>/converse`, body `{system:[{text:prompt}], messages:[{role:user, content:[{text:<input JSON>}]}], inferenceConfig:{maxTokens, temperature:0}}`.
  - **Response:** `stopReason` must be `end_turn`, and `output.message` (role `assistant`) must hold exactly ONE text block. That text goes to the existing validator.

**Configuration `er-llm-adapter-config-v1`** (JSON; every key REQUIRED, NO defaults; unknown keys, duplicate keys and partial files are refused):

| Key | Rule |
|---|---|
| `schemaVersion` | `er-llm-adapter-config-v1` |
| `provider` | `aws-bedrock-runtime` |
| `dialect` | `converse` |
| `region` | an AWS region name |
| `modelId` | a Bedrock model ID or inference profile |
| `endpoint` | an `https://` base URI (no path, query or user info) |
| `modelVersionLabel` | a core label of at most 40 characters, never `none-unavailable`; recorded in decisions and the cache key |
| `timeoutMs` | 1000..120000 |
| `maxRetries` | 0..3 |
| `retryBackoffMs` | 0..10000 |
| `maxOutputTokens` | 64..4096 |

The concurrent-call bound is the kind configuration's existing `operations.maxConcurrentLlmCalls` (1 in the p0r8 files), enforced with a semaphore.

**Bounded invocation:**
- each attempt uses the configured timeout;
- at most `maxRetries` further attempts, with linear backoff, ONLY after a timeout, a transport failure or an HTTP 5xx;
- never after any 4xx (including 429) or a malformed reply;
- the per-run budget (`LlmMaxPairsPerRun` = 200) and the band are unchanged.

**Fail closed.** Each failure below leaves the pair UNRESOLVED on the PROBABILISTIC path; it is never ACCEPTED and never cached:

| Condition | Reason code |
|---|---|
| transport failure after retries | `LLM_TRANSPORT_ERROR` |
| timeout after retries | `LLM_TIMEOUT` |
| HTTP 429 | `LLM_THROTTLED` |
| other 4xx | `LLM_HTTP_CLIENT_ERROR` |
| 5xx after retries | `LLM_HTTP_SERVER_ERROR` |
| other status | `LLM_HTTP_UNEXPECTED_STATUS` |
| malformed envelope (not JSON, duplicate keys, no `stopReason`, `max_tokens` or another non-final stop reason, not one text block) | `LLM_MALFORMED_ENVELOPE` |
| `guardrail_intervened` / `content_filtered` | `LLM_REFUSED` |
| no credentials (nothing is sent) | `LLM_UNAVAILABLE` |

- The validator's codes are unchanged: `LLM_INVALID_OUTPUT`, `LLM_INVENTED_IDENTIFIER`, `LLM_CONFLICTING_EVIDENCE`, `LLM_ACCEPT_LOW_CONFIDENCE`, `LLM_ABSTAINED` (UNRESOLVED), `LLM_REJECT`, `LLM_ACCEPT`.
- The new codes are `Adjudication.AdapterFailureCodes`. An adapter that returns any other code is recorded as `LLM_UNAVAILABLE`.

**`RunResolution`:**
- `--adjudicator none-unavailable|bedrock-converse` (default `none-unavailable`) and `--adapter-config FILE`.
- `bedrock-converse` without a config, or a config without `bedrock-converse`, is refused.
- `RunResolution.adjudicatorFor(args, transport, credentials)` builds the adjudicator; production passes `JdkHttpTransport` and `EnvironmentCredentialsProvider`.

**Identity recorded** (run-manifest parameters, only for the adapter):
- `er.adjudicatorProvider`, `er.adjudicatorDialect`, `er.adjudicatorModelId`, `er.adjudicatorRegion`, `er.adjudicatorEndpointHost`;
- `er.adjudicatorPromptSha256`;
- `er.adjudicatorTimeoutMs`, `er.adjudicatorMaxRetries`, `er.adjudicatorRetryBackoffMs`, `er.adjudicatorMaxOutputTokens`, `er.adjudicatorMaxConcurrentCalls`;
- `er.adjudicatorConfigSha256`;
- in addition to `er.adjudicatorModelVersion` and to `er.adjudicatorImplementation` = `scholarchain.entityresolution.resolve.BedrockConverseAdjudicator`, with coverage `er-module-code-digest` (its class file is hashed by the module digest).

**Evaluation: adapter runs are still REFUSED** (`AdjudicatorIdentity.evaluationFindings` accepts only `none-unavailable`). The binding is judged insufficient for reporting real LLM-adjudicated metrics. Still missing:
1. attestation that the model that answered is the configured `modelId` (Bedrock does not sign responses; the response's model identity is not verified);
2. retention and attestation of the raw request and response per call (the llm-adjudication dataset keeps the validated output text and the cache key, but not the HTTP envelope or a request ID);
3. a binding of the endpoint's TLS identity and region beyond the configured host;
4. human approval of the provider, model, region and API (27.7).

All four MUST be completed before any real LLM-adjudicated metric is reported (25.5 still applies).

**Tests** (`LlmAdapterSuite`, fixture transport, fake credentials):
- the published AWS SigV4 example (IAM ListUsers, 2015-08-30): signing key `c4afb1cc...a4b9`, canonical request, its hash `f536975d...1a59` and signature `5d672d79...b5d7` reproduced exactly;
- Converse request rendering and self-consistent signing (URI, double-encoded canonical URI, body, headers, session token, no secret in any header);
- accept, reject and abstain through the existing validator and the LLM_ADJUDICATED decision path;
- fail-closed cases: malformed JSON, duplicate keys, `max_tokens`, guardrail and content filter refusal, no text block, schema violations, invented identifier, HTTP 400 / 403 / 429 / 302 / 500 / 503, timeout, transport failure;
- the retry bound (5xx / timeout / transport retried, 4xx never; 5xx then success; `maxRetries` 0; backoff schedule);
- cache hit and miss identity and failures never cached;
- no credentials and the budget (nothing sent);
- unconfigured or partial configuration refused (every key, invalid values, extra and duplicate keys, the `RunResolution` options);
- a full `RunResolution.resolve` with the adapter records the identity, contains no credential, and is refused by evaluation.

### 27.5 Real runs er-run-c2-v1 and queue reproduction (threshold set p0r8, PROVISIONAL, attested dirty, no labels)

- **Queue:** `BuildReviewQueue` (forked `runMain`) into `p5/review/er9-queue-repro/`; all four files are `cmp`-identical to `p5/review/er-review-v1/`.
- **Runs:** `p5/review/er-run-c2-v1/`, forked `runMain` from jar copies, p0r8, adjudicator `none-unavailable` (default), same inputs, `--code-revision b1278595...` with `--tree-state dirty` (the candidate is uncommitted).
  - RESEARCHER `run-82a5502a-f8f6-4dd4-9830-4747bf0e85ff`, with `--issued-registry` = er-run-v11 `issued-researcher-id`;
  - WORK `run-c0baf810-2ae5-49c9-8af6-6b49276aa00f`.
- **Compared with er-run-v11:** the same 183 + 30 pairs.
  - Every decision field other than `decisionId`, `decidedAt`, `runId` and `provenance` (run ID) is identical: outcome, path, confidence, reason codes, features, refs and `rulesFired`, apart from the `thresholds:` label `p0r7` -> `p0r8`, and the policy version label.
  - No real pair has affiliations on both sides, so no affiliation rule fires; the adjudicator is unavailable, as before.
- **Manifest differences:**
  - run ID, `createdAt`, `configHash` (p0r8 files);
  - `er.policyVersion`, `er.thresholdSet`, `er.kindPolicyDigest` (weights and rule ladder);
  - `er.codeDigestMethod` v4 -> v5;
  - `er.codeDigest` (module code changed: `e67d39435cb7d725e6c2fa2058ea1a0b28764b384c84c5c42fba5d6030f48dd9`);
  - `er.coreCodeDigest` `f1526bf1...fbc5` -> `a4a8c80722809b201326375abd3f04e48762f21dc0c0dea8132fc3a31f33be8d` (DE-9 added the core class `AffiliationCompatibility`);
  - `er.libraryDigest` `faa432b4...5e7c` -> `ea999ceaabf1e02d6ba0568dc88434d628989823e3b1df6f7acf289c9a91eb86` (v5 definition: 9 roots instead of 5 anchor jars);
  - the new informational `er.jdk`;
  - `er.treeState` `clean` (er-run-v11 ran from the clean checkpoint) -> `dirty`.
  - Unchanged: `er.configResourceDigest`.
- **Registry:** 84 entries, all `reused` (issued by `run-d3686452-...`); the anchor -> ID map and the 84 canonical researcher IDs are identical to er-run-v11.

### 27.6 Behaviour that test-engineer's tests may assert the old way

- **p0r7 retired:** tests that load the `p0r7` configuration files, name `p0r7` as the in-force set, or expect `er-code-digest-v4` / `faa432b4...` as the running method or library digest.
- **Library digest formula:** tests that recompute the library digest from the anchor jars (the v2 / v4 formula) see the v5 formula instead.
- **Score weights:** `Scorer.rendered` and the rule ladder gained the affiliation entries.
- **Adapter interface:** `AdjudicatorReply` has the new case `Failed(code, detail)`, and `Adjudicator` gained `identityParameters` (with a default).

### 27.7 Open human decisions

- **Provider:**
  - which model ID, which region, the Bedrock Converse API (implemented) or InvokeModel, an on-demand model or an inference profile;
  - whether the instructor approves Amazon Bedrock for this course, or names another endpoint;
  - the credential arrangement (environment variables of a least-privilege `bedrock:InvokeModel` principal).
- **Affiliation transfer:** whether Crossref / OpenAlex position-level affiliations may be transferred onto DBLP mentions (not implemented).
- **Affiliation policy:** whether `er-affiliation-v1` should also count as independent evidence (not under p0r8), and its weights (PROVISIONAL; calibration only after human approval).

### 27.8 ER-9b: the p0r8 affiliation defect and threshold set `p0r9`

**Defect (found by test-engineer; confirmed by the orchestrator, `logs/te9-run2.log`).** Section 27.2 states that the exact-ID, guard and deterministic paths never read the affiliation feature. In p0r8, however, `Resolver.prepare` computed ONE score on the effective map that included `er-affiliation.bestPairJaccard`, and used it in two places:
- for the recorded confidence of EXACT_ID CONFLICT decisions;
- for the guard-UNRESOLVED EXACT_ID branch.

It also appended the affiliation rule strings to every path. Reproduction: test-engineer's pair `mention:dblp:conf/et/Af4#1 x orcid-record:0000-0002-9079-593X` (EXACT_ID CONFLICT) had confidence 0.924142, which became 0.880797 with mismatching affiliations and 0.952574 with matching ones. EXACT_ID match decisions (fixed 0.99) and deterministic decisions (fixed 0.98) kept their outcome and confidence, but recorded the affiliation rules and score contributions.

**Fix (human ruling: section 27.2 stands, stricter reading).**
- `Resolver.prepare` computes the score WITHOUT the affiliation feature, and every non-PROBABILISTIC decision uses it: EXACT_ID match, EXACT_ID CONFLICT, EXACT_ID guard-UNRESOLVED and DETERMINISTIC. For these decisions the confidence, the `score=` / `scoreConfidence=` rules, the score contributions, the reason codes and the rules are exactly those without affiliation, and no affiliation rule string is recorded.
- Only the PROBABILISTIC path uses the score WITH the affiliation feature, and only it records the affiliation rules.
- The LLM band is selected from that same PROBABILISTIC score, so affiliation can move a probabilistic pair into or out of the band (as stated, band selection derives from that score). The common-name cap still uses the independent evidence without affiliation.
- WORK pairs are unaffected (researcher pairs only).

**Policy identifier `p0r8` -> `p0r9`.** A p0r8 run is recorded (er-run-c2-v1), so this decision-affecting fix gets a new label.

| Item | Old | New |
|---|---|---|
| Threshold set | `p0r8` (ER-9); now RETIRED for new runs, refused in any casing; files byte-identical (`0eda8965...ce97`, `11635515...6006`); er-run-c2-v1 is a superseded experiment and is not modified | `p0r9` (ER-9b) |
| Files | `policy/er-resolution-v1.p0r8.{researcher,work}.conf` | `policy/er-resolution-v1.p0r9.{researcher,work}.conf` (`6bc5075f9ac6844643e1da3ac4785f5810e30746b9012b86057e452bb797ea67`, `9e68e887ac9c45c57b859bfa01ad6ec00017918bda3ad1c74301c905a5ced610`) |
| Rules | affiliation influenced every researcher score | affiliation on the PROBABILISTIC path (and its LLM band) only |
| Thresholds | p0 values | unchanged (PROVISIONAL) |
| Kind policy digests | `cbac56cb...9a07` (R), `01abcff5...cea3` (W) | `c81fc1ad7c0082fcbaafce5d00a5fc20d1022c9e002697ed8199718546e8f1f4` (R), `c39d98673b7ba9a18d8d8704f7478698c2e2dee31b79b0fe233e4667facf0a95` (W) (rule ladder text) |

**Tests** (`AffiliationFeatureSuite`):
- "ER-9b p0r9: non-PROBABILISTIC decisions are exactly those without affiliation". One fixture has an EXACT_ID ACCEPTED, an EXACT_ID CONFLICT, an EXACT_ID guard-UNRESOLVED, a DETERMINISTIC and a PROBABILISTIC decision. With matching, mismatching and one-sided affiliations on every researcher signature, every non-probabilistic decision keeps exactly its confidence, `rulesFired`, reason codes, outcome, path and score, and carries no affiliation rule. The probabilistic decision moves by exactly +0.5 and records the rules.
- The integration test now shows that the supplied DETERMINISTIC pair is unchanged, and uses a supplied PROBABILISTIC pair for the affiliation effect.

**Runs** (`p5/review/er-run-c2-v2/`, forked `runMain`, p0r9, default `none-unavailable`, `--issued-registry` = er-run-c2-v1 `issued-researcher-id`, `--code-revision b1278595...`, `--tree-state dirty`):
- RESEARCHER `run-b0e663f9-480d-422e-ac36-5a05bd8b2692`; WORK `run-cbe9bdd4-4912-47f5-b760-bda01afcad4a`.
- **Compared with er-run-c2-v1:** the same 183 + 30 pairs. Outcome, path, confidence, reason codes, features, refs and rules are identical apart from the `thresholds:` / policy label `p0r8` -> `p0r9`. The only per-decision differences are `decisionId`, `decidedAt`, `runId` and `provenance` (run ID). No real pair has affiliations on both sides, so the defect could not show on real data.
- Manifests differ from er-run-c2-v1 only in run ID, `createdAt`, `configHash`, `er.policyVersion`, `er.thresholdSet`, `er.kindPolicyDigest` and `er.codeDigest` (`bd6a5bfe07c3bb7ee50613678529d15a0b6fca67f890c91fc663244d41bef597`, the module code changed). The core digest (`a4a8c807...`), library digest (`ea999cea...`), configuration digest, method v5 and `er.jdk` are unchanged.
- **Compared with er-run-v11:** decisions are identical in the same sense. The manifest differences are those of 27.5: method v4 -> v5, module, core and library digests, `er.jdk`, the label and tree state `clean` -> `dirty`.
- **Registry:** 84 entries, all `reused`; the anchor -> ID map and the 84 canonical researcher IDs are identical to er-run-c2-v1 and er-run-v11.
- **Queue:** `p5/review/er9b-queue-repro/` is `cmp`-identical to `p5/review/er-review-v1/` (all four files).

### 27.9 ER-9c: code review REQUEST CHANGES on candidate 2; threshold set `p0r10`; `er-code-digest-v6`

Status: PROPOSED, needs match-policy review. Finding numbers are the reviewer's.

**1 (major): response size and time bounds.**
- The adapter config schema is now `er-llm-adapter-config-v2`; v1 is refused. Two keys were added, both REQUIRED with no default:
  - `maxResponseBytes` (1024..1048576), the largest accepted response body;
  - `connectTimeoutMs` (finding 5 below).
- **Size:** the production JDK transport reads the body as a stream and never more than `maxResponseBytes` + 1 bytes (`JdkHttpTransport.readBounded`). Above the limit it reports `TooLarge`. The adapter also checks the size of every body from any transport. Either case gives `LLM_RESPONSE_TOO_LARGE` (UNRESOLVED), with no retry and no cache entry.
- **Time:** `timeoutMs` is now a HARD per-attempt deadline covering connect, headers and body. Every attempt runs on a daemon adapter worker thread, `Future.get(timeoutMs)` waits for it, and at the deadline the worker is cancelled (interrupted) and the attempt counts as a timeout (retried within `maxRetries`, then `LLM_TIMEOUT`).
- **Stated limit:** if a JDK body read ignores the interruption, the abandoned daemon worker may keep reading until the JDK's own request timeout ends it. The adapter still returns at the deadline, and the run is never blocked by it.
- **Tests** (no socket opened):
  - an oversize fixture body, and a transport reporting `TooLarge`;
  - the bounded reader on an in-memory stream and on an endless stream (stops after at most limit + one chunk);
  - a slow fixture transport (5 s per attempt) cut at a 100 ms deadline: 2 attempts, done in under 2 s.

**3: endpoint bound to the region.**
- The host must be exactly `bedrock-runtime.<region>.amazonaws.com` or `bedrock-runtime-fips.<region>.amazonaws.com` for the configured region. Host case is ignored.
- `https` only; no user info, path, query or fragment.
- An explicit port other than 443 is refused; 443 is dropped.
- Tests: another region, a lookalike host, port 8443, a fragment, the FIPS host, port 443.

**4: interrupts.**
- An interrupt is never retried. The adapter restores the interrupt flag and returns `LLM_INTERRUPTED` (UNRESOLVED, not cached). This applies to an interrupt during the call, before the call (the caller already interrupted: nothing is sent), while waiting for a call slot, and during the retry backoff.
- `RunResolution.run` refuses to write anything when the thread is interrupted, at its start and before writing ("the run was interrupted; no output was written"). No partial output directory is left.
- Tests: each case, the flag is restored, and an interrupted `RunResolution.run` writes no output.

**5: connect timeout, label, redaction.**
- `connectTimeoutMs` (100..60000, at most `timeoutMs`) is configured, used by the production transport (`RunResolution.jdkTransport`) and recorded (`er.adjudicatorConnectTimeoutMs`). Also recorded: `er.adjudicatorMaxResponseBytes` and `er.adjudicatorConfigSchema`.
- `modelVersionLabel` must equal `AdapterConfig.derivedLabel(modelId)`:
  - the model ID itself when it is a core label of at most 40 characters;
  - otherwise its first 27 characters (characters outside `[0-9A-Za-z._:-]` become `-`), `-`, and 12 hex digits of SHA-256(modelId).
  
  Two different models therefore never share a model label, and so never share a cache identity.
- `HttpCall.toString` is redacted: `authorization` and `x-amz-security-token` values are never printed (`x-amz-date` is), and the body appears only as a length.

**6: affiliation example corrected; OPEN match-policy question for the human.**
- Correction: "Virginia Tech" vs "University of Virginia" is {virginia, tech} vs {virginia} = 0.5 (still the +0.5 bin), not 1.0 (27.2 and `AffiliationFeature` corrected).
- The reviewer's examples of affiliation-compat-v1 false agreement and false disagreement, recorded as an OPEN question:
  - false agreements in the +0.5 bin: Stanford vs Cornell computer science departments (0.5); Tsinghua vs Peking with ", Beijing, China" (0.5); two different institutions in Chile (0.5);
  - a false disagreement in the -0.5 bin: "MIT" vs "Massachusetts Institute of Technology" (acronyms are not expanded);
  - ETH spellings and non-Latin scripts.
- The stop tokens, the bins and the weights are NOT changed (finding 2 is a human decision). Until the human decides, the feature stays PROVISIONAL and never by itself accepts. In real data it never fires (27.2).

**7: deterministic test mismatch.** The "mismatching" variant of the ER-9b test now gives every signature its own distinct significant token, so every compared pair has best-pair Jaccard exactly 0.0. A precondition in the test checks this.

**8: `CodeIdentity` residuals; method `er-code-digest-v6` (H9-A1).**
- **(a)** The files of a module or core root OUTSIDE the module and core prefixes are now hashed. Examples: a class placed there, the jar manifest, core's `reference.conf`, and in the test JVM the test-engineer classes of the test-classes root.
  - They form a `rest:<digest>` key in the library digest (location independent).
  - Each such `.class` file must resolve, through the module loader, to exactly one classpath location inside its root (shadowing check).
  - In the forked `runMain`, the module jar and the core jar each have a rest key (their manifests; core also has `reference.conf`).
- **(b)** JVM input arguments (`RuntimeMXBean.getInputArguments`) are checked. The production identity is refused with `-javaagent`, `-agentlib`, `-agentpath`, `--patch-module`, any `-Xbootclasspath`, `--module-path` / `-p`, `--upgrade-module-path` or `-Djava.system.class.loader`.
  - The digest of the input arguments is RECORDED: new field `CodeIdentity.jvmArgumentsDigest`, run-manifest parameter `er.jvmArgumentsDigest`.
  - It is NEVER compared (`CodeIdentity.comparable` drops it), because heap size or a temporary directory may legitimately differ. The refused options are what bind.
- **Method decision: v6** (v5 retired for new runs and evaluation). The library digest formula changed (rest keys) and a recorded field was added, so by the prior rule the method ID is bumped. `er-code-digest-v1` to `-v5` records are never the running code.
- **Not covered (stated):**
  - the JDK runtime image;
  - a dynamically attached agent after start-up;
  - library classes that shadow other library classes;
  - reflection by names outside the hashed roots.

**Policy identifier `p0r9` -> `p0r10`.** Findings 1, 3, 4 and 5 change adapter-path decisions in failure cases: a hang or an abort now ends as UNRESOLVED with a specific code. A p0r9 run is recorded, so the label changes.

| Item | Old | New |
|---|---|---|
| Threshold set | `p0r9` (ER-9b); now RETIRED for new runs, refused in any casing; files byte-identical (`6bc5075f...ea67`, `9e68e887...d610`); er-run-c2-v2 is not modified | `p0r10` (ER-9c) |
| Files | `policy/er-resolution-v1.p0r9.{researcher,work}.conf` | `policy/er-resolution-v1.p0r10.{researcher,work}.conf` (`2d760039d2af1139479632475ad95b65ee679984b1ba44948bfb8fe670ee7d3d`, `232b83c39e1e03398c873eeac1f09b3a1243f5b34f54c64e00d082737cb0bcf8`) |
| Adapter | config v1; no response or time bound; no host binding; retried after an interrupt | config v2 and the bounds above; new codes `LLM_RESPONSE_TOO_LARGE`, `LLM_INTERRUPTED` |
| Code identity | `er-code-digest-v5` | `er-code-digest-v6` |
| Thresholds | p0 values | unchanged (PROVISIONAL) |
| Kind policy digests | `c81fc1ad...f1f4` (R), `c39d9867...0a95` (W) | `c164e636b1cc4390a9a34474634ae24c08b2cb257b86a99404859716fbcc41b2` (R), `6dd0fec21c5545eae03ea226cb7235e5d5386172d2bbf22ca3b4b8b53c9f239b` (W) |

**Runs** (`p5/review/er-run-c2-v3/`, forked `runMain`, p0r10, default `none-unavailable`, `--issued-registry` = er-run-c2-v2 `issued-researcher-id`, `--code-revision b1278595...`, `--tree-state dirty`):
- RESEARCHER `run-291691b2-a4cb-4724-869f-203218f23c14`; WORK `run-60d36f4c-c4da-4458-b03b-0473705d317d`.
- **Compared with er-run-c2-v2:** the same 183 + 30 pairs. Outcome, path, confidence, reason codes, features, refs and rules are identical apart from the `thresholds:` / policy label `p0r9` -> `p0r10`. The only per-decision differences are `decisionId`, `decidedAt`, `runId` and `provenance` (run ID).
  - **Why:** the default adjudicator is unavailable, and no real pair has affiliations on both sides.
  - **Manifest differences:** run ID, `createdAt`, `configHash`, policy version, threshold set, kind policy digests, `er.codeDigestMethod` v5 -> v6, `er.codeDigest` (`8f12255383de240f29c5976bab84a32d6394437938d612c00f2dd0539faf5c0b`), `er.libraryDigest` `ea999cea...` -> `37f722a40bb07fd0c4e8a9531d32dbc37b3c2c95fd00d5a929ec21f858fe5c33` (the rest keys of the module and core jars), and the new `er.jvmArgumentsDigest` (`478fbb93...47e2`).
  - Unchanged: the core digest (`a4a8c807...`), the configuration digest and `er.jdk`.
- **Compared with er-run-v11:** decisions are identical in the same sense (label `p0r7` -> `p0r10`). The manifests additionally differ by method v4 -> v6, the core digest (`f1526bf1...` -> `a4a8c807...`, DE-9's core class), `er.jdk` and tree state `clean` -> `dirty`.
- **Registry:** 84 entries, all `reused`; the anchor -> ID map and the 84 canonical researcher IDs are identical to er-run-c2-v2 and er-run-v11.
- **Queue:** `p5/review/er9c-queue-repro/` is `cmp`-identical to `p5/review/er-review-v1/` (all four files).

### 27.10 ER-9d: affiliation influence disabled, bounded adapter workers; threshold set `p0r11`

Status: PROPOSED, needs match-policy review. Human rulings for one bounded correction round (work order ER-9d). Decided a priori; no label was read or used.

**1. Affiliation: affiliation comparison is implemented; its influence on matching decisions is disabled pending a validated matching policy.**
- **Why:** the reviewer's examples (27.9, finding 6) show that `affiliation-compat-v1` is not a validated signal:
  - false agreements at best-pair Jaccard 0.5: Stanford vs Cornell computer science departments; Tsinghua vs Peking with ", Beijing, China"; two different institutions in Chile; "Virginia Tech" vs "University of Virginia";
  - false disagreements: "MIT" vs "Massachusetts Institute of Technology" (acronyms are not expanded), ETH spellings, non-Latin scripts.

  The feature is NOT validated, and it is not independent evidence.
- **What changed:** every er-score-v1 affiliation bin (`>= 0.5`, `[0.2, 0.5)`, `< 0.2`) now contributes exactly 0 (`Scorer.Affiliation`). The bins remain, so a recorded contribution (`w:er-affiliation.bestPairJaccard:<bin>:+0.0`) still shows which bin the computed value fell in.
- **Scope of "no influence" (records closeout E2, section 27.12):**
  - The explicit affiliation SCORE contribution is zero.
  - The invariance of decisions, confidences and band selection with and without affiliations (tests below) is tested ONLY with the default adjudicator `none-unavailable` (`Adjudicator.Unavailable`).
  - A configured LLM adjudicator (`bedrock-converse`) receives the raw affiliation text of both sides in its input (`AdjudicationInput.sideA` / `sideB`, `SideContext.affiliations`, built by `QueueBuilder` from source-author raw affiliations and ORCID employments), and it may use that text: `AFFILIATION_MATCH` is an allowed LLM reason code. An LLM-band decision of such a run can therefore reflect affiliations.
  - No evaluated decision is affected: evaluation refuses every run whose adjudicator is not `none-unavailable`.
  - Whether the LLM input should carry affiliations is an OPEN human policy question. Nothing was changed in this round.
- **What did not change:**
  - the `affiliation-compat-v1` / `er-affiliation-v1` computation and its tests;
  - features-v1 and blocking-v1;
  - the stop-word list (no growth) and acronym handling (none was added);
  - tuning (none was done);
  - transfer of Crossref / OpenAlex affiliations onto DBLP mentions (not implemented; human decision).
- **Provenance, MISSING vs COMPUTED (probabilistic path only):**
  - MISSING (either side has no usable affiliation) still records nothing.
  - COMPUTED records:
    - `affiliation:er-affiliation-v1:compared`;
    - `er-affiliation:bestPairJaccard=<v>`;
    - `er-affiliation:setJaccard=<v>`;
    - the bin contribution at `+0.0`;
    - the new explicit marker `affiliation:influence-disabled`.
  - The EXACT_ID (match, conflict, guard) and DETERMINISTIC paths carry no affiliation rule at all (as since p0r9).
- **Tests (`AffiliationFeatureSuite`):**
  - every bin gives 0, and the raw score and confidence equal those of an empty feature map;
  - under two policies (the module default, and one whose LLM band covers every confidence), both with the default adjudicator `none-unavailable`, and four affiliation variants (matching, guaranteed mismatching, partial "Virginia Tech" / "Virginia", one side only):
    - every pair on every path has an identical decision, confidence, band, raw score, path, reason codes and features with and without affiliations;
    - its rules are identical apart from the affiliation provenance;
    - non-probabilistic paths carry no affiliation rule;
    - a computed comparison carries the marker, and a missing one carries nothing.
- Real data is unaffected either way: no real pair has affiliations on both sides (27.2).
- **Course requirement:** affiliation comparison is NOT validated affiliation matching, and it does NOT by itself satisfy the course's affiliation-compatibility requirement. Whether and how that requirement is met remains an open human / course decision (27.7).

**2. Adapter resource bounds.**
- **Worker slots.** `BedrockConverseAdjudicator` has `maxConcurrentCalls` worker slots (`operations.maxConcurrentLlmCalls`). Each attempt:
  - takes a slot BEFORE its daemon worker thread is started;
  - holds the slot until the thread ACTUALLY FINISHES. The worker releases it in its own `finally`, never the caller and never at the deadline.
  
  At most `maxConcurrentCalls` adapter worker threads therefore exist at any time. There is no executor queue, and no replacement thread is ever started for an abandoned worker.
- **Deadline:**
  - The calling thread waits for a free slot at most until the attempt's hard deadline (`timeoutMs`). While it waits, no worker exists and nothing is queued.
  - The transport is then cut at the remainder of the same deadline, so waiting plus sending never exceeds `timeoutMs`.
  - The transport is still told the configured `timeoutMs` as its own connect/read bound.
- **Exhaustion:** if no slot frees within the deadline, the attempt fails closed with the new adapter failure code `LLM_CAPACITY_EXHAUSTED` (in `Adjudication.AdapterFailureCodes`). The pair stays UNRESOLVED; the result is not cached, and it is never retried, so no worker is spawned for it.
- **Recovery:** capacity recovers by itself when an occupied worker finishes.
- **Cancellation:**
  - At the deadline the attempt is cancelled (`FutureTask.cancel(true)` interrupts the worker), and the attempt counts as a timeout.
  - Cancellation is a request, NOT a guarantee of termination. A transport that ignores the interrupt keeps running and keeps its slot. Such a worker can make later attempts end with `LLM_CAPACITY_EXHAUSTED` until it finishes.
  - Nothing in this module claims that a cancelled worker terminates.
- **Why the waiting is bounded rather than absent:** with a transport that honours cancellation, a cancelled worker releases its slot a moment after the deadline. An immediate check would let a retry with zero backoff find the slot still taken and report a spurious exhaustion.
- **Tests (`LlmAdapterSuite`, offline fixture transports only):**
  - a transport that ignores cancellation (it swallows every interrupt until a latch opens):
    - the first call times out and the worker keeps its slot;
    - six repeated calls each fail closed with `LLM_CAPACITY_EXHAUSTED` without a new transport call;
    - `liveWorkers` stays 1, and the live adapter thread count stays within the bound;
    - nothing is cached;
    - after the latch opens, the slot returns and a call succeeds (`LLM_ACCEPT`);
  - a retry after an ignored cancellation never spawns a second worker;
  - bound 3 with eight sequential calls, and bound 2 with sixteen concurrent callers: the transport is entered by at most the bound of workers, and every slot recovers after release;
  - a cooperative (interruptible) transport: every retry runs (9 attempts for 3 calls with `maxRetries` 2), with no spurious exhaustion.
- **Latency bound with a permanently stuck worker (stated; fail-closed, not cached):** if a worker ignores cancellation forever, its slot never returns.
  - Any LLM-band pair that reaches the adapter afterwards can take up to about 2 × `timeoutMs` before it ends UNRESOLVED with `LLM_CAPACITY_EXHAUSTED`: one attempt that times out (when a slot was still free), the retry backoff, then a retry that waits its full deadline for a slot.
  - A pair that finds every slot already held waits about 1 × `timeoutMs` (its first attempt waits its full deadline; there is no retry).
  - Pairs are adjudicated one after another, so the run's total delay is about one such wait per band pair. It is bounded by the per-run budget (`llmMaxPairsPerRun` = 200) and the configuration maximums (`timeoutMs` <= 120000, `retryBackoffMs` <= 10000): at most about 200 × (2 × 120 s + 10 s), roughly 14 hours.
  - Bounded, but it can be hours. No such pair is ever accepted or cached.
- **Residual: a fatal error when starting a worker.** `Thread.start` failures are caught only when they are non-fatal; the slot and the live count are then released, and the attempt fails as a transport failure (`LLM_TRANSPORT_ERROR`, retried within `maxRetries`). A FATAL error (for example `OutOfMemoryError: unable to create native thread`, a `VirtualMachineError`) is not caught. The slot and the live count are then NOT released, and the error propagates and aborts the run. This is fail-closed: nothing is written, nothing is accepted, and no per-pair code is recorded. It is a residual, not a per-pair outcome.
- **Removed defaults:** `AdapterConfig.connectTimeoutMs` and `AdapterConfig.maxResponseBytes` have no default value any more. They were unused, because the configuration file requires both keys. Programmatic construction must name both (`fileSha256` keeps its empty default and stands before them).
- A stale comment in `RunResolution` naming `er-code-digest-v5` now names `CodeIdentity.MethodId` (currently `er-code-digest-v6`).

**3. Provider.** Unchanged:
- `bedrock-converse` stays the only selectable adapter, and the default stays `none-unavailable`;
- no model ID, region or credentials are configured anywhere;
- evaluation still refuses every run whose adjudicator is not `none-unavailable`.

**4. Code identity `er-code-digest-v6`: remaining limitations (stated; no code change).** The method stays `er-code-digest-v6`. The following are NOT covered, or covered only indirectly:
- **The JDK runtime image** (`java.home`, `lib/modules`) is not hashed. `er.jdk` is recorded for information only.
- **VM options files and `@argfiles`:** options given through `JDK_JAVA_OPTIONS`, `JAVA_TOOL_OPTIONS`, `-XX:VMOptionsFile` or `@argfiles` are checked only to the extent that the JVM reports them in `RuntimeMXBean.getInputArguments`. Anything the JVM applies but does not report there is not seen.
- **Class data sharing:** `-XX:SharedArchiveFile`, AppCDS and dynamic archives are not refused, and the archive contents are not hashed. Classes loaded from a shared archive are assumed to match the hashed classpath files.
- **Agents attached after start-up** (the Attach API, `jcmd JVMTI.agent_load`) are not detected. Only start-up `-javaagent` / `-agentlib` / `-agentpath` are refused.
- **Library-on-library shadowing:** a library class shadowed by another library root is not detected. The shadowing check covers module and core classes, and rest-key classes of module and core roots.
- **Reflection and custom class loaders** are refused only by the loader-chain check (AppClassLoader > Platform > bootstrap). Classes loaded by name through reflection from roots outside the chain, or by a loader created at run time, are not hashed.
- **Build-dependent manifest attributes:** a module or core jar's `META-INF/MANIFEST.MF` is part of its `rest:` key. Attributes that depend on the build (tool versions, timestamps if any) can therefore change the library digest without any code change.
- **Check-then-read:** files are hashed when the identity is computed. A file replaced on disk after hashing and before (or while) its class is loaded is not detected.

**Policy identifier `p0r10` -> `p0r11`.** Item 1 changes probabilistic scores whenever both sides carry affiliations (no real pair today), and item 2 changes adapter-path outcomes under worker exhaustion. A p0r10 run is recorded (er-run-c2-v3), so the label changes.

| Item | Old | New |
|---|---|---|
| Threshold set | `p0r10` (ER-9c); now RETIRED for new runs, refused in any casing; files byte-identical (`2d760039d2af1139479632475ad95b65ee679984b1ba44948bfb8fe670ee7d3d`, `232b83c39e1e03398c873eeac1f09b3a1243f5b34f54c64e00d082737cb0bcf8`); er-run-c2-v3 is not modified | `p0r11` (ER-9d) |
| Files | `policy/er-resolution-v1.p0r10.{researcher,work}.conf` | `policy/er-resolution-v1.p0r11.{researcher,work}.conf` (`7e07f2ba3966ad5bab4d11b9ed3e1740db2fa4b0b10837fd922829b978775524`, `e2a2d0e7c733f88da5038a90444c3c04f84262dfc907dfdb0e7a0ae44fd533fb`) |
| Affiliation bins | `>= 0.5` +0.5, `[0.2, 0.5)` 0, `< 0.2` -0.5 | all 0 (influence disabled); the marker `affiliation:influence-disabled` |
| Adapter | concurrent-call permits; workers of an unbounded cached pool (an abandoned worker no longer held a permit) | worker slots held until the thread finishes; new code `LLM_CAPACITY_EXHAUSTED`; `AdapterConfig` defaults for `connectTimeoutMs` / `maxResponseBytes` removed |
| Code identity | `er-code-digest-v6` | `er-code-digest-v6` (unchanged; limitations listed above) |
| Thresholds | p0 values | unchanged (PROVISIONAL) |
| Kind policy digests | `c164e636...41b2` (R), `6dd0fec2...239b` (W) | change (label, weights and rule ladder text); not computed in ER-9d, because no run was made. The first p0r11 run records them. |

**Runs:** none in ER-9d (by work order). The orchestrator runs the final tree.

**Behaviour that test-engineer's tests may assert the old way:**
- the in-force set `p0r10` (now retired: loading the p0r10 files fails, and `isRetired("p0r10")` is true);
- affiliation contributions of +0.5 / -0.5 (now +0.0), and affiliation rule vectors without `affiliation:influence-disabled`;
- the new failure code `LLM_CAPACITY_EXHAUSTED` with a transport that ignores cancellation;
- positional `AdapterConfig(...)` construction that omits `connectTimeoutMs` / `maxResponseBytes` (no longer compiles).

### 27.11 Recovery candidate (p0r12)

Status: PROPOSED, needs match-policy review. This is a NEW, UNVALIDATED recovery candidate. It is NOT the lost p0r11 candidate bytes. Bounded Phase 5 recovery authorized by the human architect (2026-11-10), work order R1. No label was read or used.

**1. Scratch loss R-1 (2026-11-10).**
- After the machine was restarted, the boot-time temporary-file cleanup deleted the entire session scratch.
- Lost:
  - the candidate-2 clone (threshold set `p0r11`, sections 27.1 to 27.10), which was never backed up;
  - the runs er-run-c2-v1 to er-run-c2-v3 and their outputs;
  - the logs made after the last backup.
- The accepted repository and the evidence store were not affected.
- Record: the recovery root's `records/recovery-log.md`, event R-1.

**2. Reconstruction method (transcript replay).**
- Base: a fresh clone of the evaluated checkpoint `b127859` (threshold set `p0r7`).
- Every Write and Edit recorded in the preserved owner transcripts on candidate-2 paths was replayed in order, owner by owner. This module's files were written by entity-resolution-engineer only.
- Each file falls into one of three classes:
  - **Recovered:** produced by exact replay of the recorded operations.
  - **Reconstructed:** at least one recorded edit was applied by whitespace-insensitive or comment-aware matching, because its recorded `old_string` no longer matched exactly. This module has 11 such edits, in `CodeIdentity.scala`, `Policy.scala`, `LlmAdapter.scala`, `AffiliationFeature.scala`, `EndToEndSuite.scala`, `CodeDigestSuite.scala`, `LlmAdapterSuite.scala` and `AffiliationFeatureSuite.scala`. They include two documentation edits (the `CodeIdentity.scala` library-digest scaladoc and the `Policy.scala` retired-set scaladoc) whose exact replay failed. In addition, the body of one `.foreach` block in `EndToEndSuite.scala` was re-indented by hand after the replay; this is an indentation-only change.
  - **Unavailable:** the original formatter (scalafmt) runs were not recorded. The formatting was re-derived by formatting a throwaway copy, and the resulting changes were applied to 10 files of this module by Edit. Also unavailable: the lost runs, their outputs and the lost logs.
- **Comparison with surviving pre-loss hashes.** 26 files of this module have a surviving pre-loss SHA-256, and the comparison was made before the `p0r12` relabel:
  - 24 match byte for byte after formatting;
  - `EndToEndSuite.scala` matches after the hand re-indentation: with `p0r12` mapped back to `p0r11` in memory it hashes to the pre-loss `2282bf24...` (recorded by the orchestrator in the recovery root's `records/reconstruction/endtoend-mapped-check.txt`, MATCH);
  - `Policy.scala` does NOT match. The most likely cause is the word `the` in the retired-set scaladoc ("... superseded by `p0r10` (ER-9c: the bounded production adapter, ..."): the transcript's view of the pre-loss file contains it, and the replay's whitespace-insensitive line widening dropped it. It was restored after code review (item 5). `Policy.scala` is still reconstructed content: nothing proves byte equality with the lost file.
- Matching hashes show that those files equal the lost bytes. They do not validate the candidate.

**3. Policy identifier `p0r11` -> `p0r12`.**
- Why a new label: the rebuilt code is a new recovery candidate whose bytes are not known to equal the lost p0r11 candidate (`Policy.scala` is reconstructed content). A label is never reused for possibly different behaviour, so the recovered behaviour is named `p0r12`.
- What has been checked (recovery logs in the recovery root's `logs/`):
  - this module's tests: `r08-er-module.log`, 245 passed, 0 failed;
  - test-engineer's independent tests: `r10-te-independent.log`, 287 passed, 0 failed;
  - the combined entity-resolution run: `r11-er-gate.log`, 532 passed, 0 failed;
  - formatting: `r12-fmt.log`, scalafmt checks succeeded;
  - code-reviewer: APPROVE, with documentation findings (addressed in item 5).
- **Historical state (at the time of work order R1, before the checkpoint):** no final `sbt check`, no ER run, and no validation had been done; the candidate was UNVALIDATED. This bullet records that earlier state; it is superseded by the recovery validation history below (records closeout E6).
- **Recovery validation history (current; recovery logs in the recovery root's `logs/`, records in `records-closeout/`).** Each item is a record of `p0r12` at the stated code; the historical p0r12 metrics stay attributed to p0r12:
  - `r20-final-check.log`: final `sbt check` of the p0r12 tree, 1,092 tests passed, 0 failed (328 + 532 + 232).
  - `r22-refreshed-runs.log`: ER runs of the uncommitted p0r12 working tree in the recovery clone `work/c12` (before the checkpoint `b68059c` existed), attested `--code-revision b127859565366125f0ace6deb7b96442c3005e1e --tree-state dirty` (the base revision, not `b68059c`): RESEARCHER `run-ab96f621-...`, WORK `run-23c36b22-...`, kind policy digests `aeaee29c...38ab` (R) and `28332c3f...4f11` (W), and a queue reproduction.
  - `r23-clean-runs.log`: ER runs at the checkpoint, attested `--code-revision b68059c108d6e3f96c614717420c1763c1e22bfe --tree-state clean`: RESEARCHER `run-77f8ad13-bc76-48e2-831a-9a8b9a727c78`, WORK `run-8ea9bf75-bbaa-4f79-a111-e8467bb509b5`, the same kind policy digests, and a queue reproduction.
  - `r24-calibrate-r12.log`: the p0r12 calibration run, on calibration labels only. Its result is identical to the p0r7 calibration.
  - `r25-freeze-r12.log`: freeze `56a72a1f13e3f7fdba2752023b62bc2f40c97e283a78ea01f89f21c939dbf027` of `er-resolution-v1.p0r12`, policy digest `314546561865f01b5f803d8e44ebb2f0cfc9ce86ab0df50a89ad895b6b60c9f4`, code `b68059c...` (clean).
  - `r26-heldout-r12-exposed.log`: a single EXPOSED-SET RE-EVALUATION on the original 118 held-out labels (runs `run-77f8ad13` / `run-8ea9bf75`). Its results are identical to the p0r7 held-out evaluation (overall and per path). It is NOT an independent holdout: those pairs were exposed by the p0r7 evaluation and by AI-assisted labelling with sampling-design exposure (section 27.12).
  - The current candidate after the records-closeout errata (section 27.12) is a later code state than `b68059c`; the records above are records of `p0r12` at `b68059c` (and, for r20 and r22, of the p0r12 working tree before it).
- `p0r11` never had a recorded run.
- The intended rules of `p0r12` are exactly the p0r11 rules of section 27.10:
  - affiliation influence disabled (every bin 0, the `affiliation:influence-disabled` marker, MISSING records nothing);
  - not independent evidence, and no transfer onto DBLP mentions;
  - adapter worker slots held until the worker's own `finally`, with `LLM_CAPACITY_EXHAUSTED`, a slot wait bounded by the attempt deadline, and no queue and no replacement thread;
  - no `AdapterConfig` defaults;
  - default adjudicator `none-unavailable`, and evaluation refuses adapter runs;
  - the residuals of section 27.10, including the stuck-worker latency bound and a fatal `Thread.start` error.

| Item | Old | New |
|---|---|---|
| Threshold set | `p0r11` (ER-9d); now RETIRED for new runs and refused in any casing; files byte-identical (`7e07f2ba3966ad5bab4d11b9ed3e1740db2fa4b0b10837fd922829b978775524`, `e2a2d0e7c733f88da5038a90444c3c04f84262dfc907dfdb0e7a0ae44fd533fb`); no run cites it | `p0r12` (recovery candidate) |
| Files | `policy/er-resolution-v1.p0r11.{researcher,work}.conf` | `policy/er-resolution-v1.p0r12.{researcher,work}.conf` (`b9e9db4b0111cab4665c7104eda3e6ce255a9925b3f3f95c1c11ddbf5b1bf4b5`, `7da7f09b05951b81ddd9c19ddc03a188438d6f64c7837fcc4faa6cc41625997d`); the configuration values equal p0r11's except `policyVersion`; the header comments are new |
| History files | `p0r7` to `p0r10` byte-identical | unchanged, byte-identical (`p0r11` added to the history) |
| Rules, weights, adapter | section 27.10 | unchanged (intended) |
| Code identity | `er-code-digest-v6` | `er-code-digest-v6` (unchanged; no formula change) |
| Thresholds | p0 values | unchanged (PROVISIONAL) |
| Kind policy digests | not computed for p0r11 (no run) | change (label); not computed, because no run was made |

**4. Tests of this module.** They now use the `p0r12` files and label, and they add:
- `p0r11` (four casings) to the retired lists, including the loader refusal of the `p0r11` files;
- the exact `p0r11` file hashes to the byte-identical history;
- the `p0r11` retired message naming `p0r12`;
- a check that a `p0r11` file relabelled to `p0r12` loads to exactly the `p0r12` policy.

**5. Post-recovery documentation corrections (code review findings; documentation only, no code or behaviour change).**
- `Policy.scala`, retired-set scaladoc: the dropped word `the` is restored ("(ER-9c: the bounded production adapter, ...").
- `RunResolution.scala`, usage scaladoc: `--adapter-config <er-llm-adapter-config-v1>` -> `<er-llm-adapter-config-v2>` (the schema in force since p0r10, `AdapterConfig.Schema`).
- `CodeIdentity.scala`:
  - the object scaladoc now names method `er-code-digest-v6` since ER-9c and cites section 27.9 (it named `er-code-digest-v5`);
  - the `libraryDigest` bullet now reads "since er-code-digest-v5, ER-9 H9-A1; `rest:` keys since v6, ER-9c";
  - the `jdkDescription` scaladoc names `er-code-digest-v6`.
- `EndToEndSuite.scala`, a test comment: "without a v4 identity" -> "without a v6 identity".
- These corrections were made after the pre-loss hash comparison of item 2, so these files no longer equal their pre-loss bytes.

**Runs:** none in work order R1 (by work order); the orchestrator ran the builds and the later runs listed in item 3 (recovery validation history).

**Behaviour that test-engineer's tests may assert the old way:** `p0r11` as the set in force (it is now retired: loading the p0r11 files fails, and `isRetired("p0r11")` is true). Routed to test-engineer (work order R1, phase 3).

### 27.12 Records closeout errata E1-E6 (work order R2, 2026-11-11)

Status: PROPOSED, needs match-policy review. One narrow correction round authorized by the human architect (2026-11-11) for the code-review findings E1-E6 on checkpoint `b68059c108d6e3f96c614717420c1763c1e22bfe` (verdict REQUEST CHANGES, no blocking defect). These are wording and provenance corrections only.

**Decisions, scores, thresholds, weights, features, blocking, matching rules, the adapter and the prompt are UNCHANGED.** No label, queue, freeze or evaluation artifact was opened for this round.

**Calibration and development-exposure history (the disclosure referenced by run reports, `PolicyConstants`, `Scorer` and `RunOutputs`).**
- **Labels exist.** 303 AI-assisted annotations were reviewed and approved by the human architect: 185 calibration and 118 held-out. Stated limitations: batch approval, a single reviewer, and sampling-design exposure. They were not independently generated and are not fully blinded (human project decision, 2026-11-11).
- **Value provenance.**
  - **Thresholds:** the p0r12 threshold values equal the p0 values. Those were set from domain reasoning before any label existed (the p0 configuration files, `policy/er-resolution-v1.p0.{researcher,work}.conf`; section 7).
  - **Weights other than the affiliation bins:** the p0 values plus the p0 revision 2 coauthor and DUPLICATE-group rules (section 19.1). All were set before any label existed.
  - **Affiliation bins (`er-affiliation-v1`):** chosen without opening labels in p0r8 (+0.5 / 0 / -0.5) and set to 0 in p0r11. Both choices were made AFTER calibration outcomes and held-out exposure. Today every bin contributes 0.
  - **Secondary fact:** the calibration sweep reads calibration labels and writes nothing back. This shows only that there is no automated write-back; on its own it does not show that no value was tuned.
- **Development exposure.** The policy was developed by people and agents who saw calibration outcomes. `p0r7` was frozen and evaluated once on the 118 held-out pairs (freeze `92795da8...`), which exposed them. The revisions `p0r8` to `p0r12` were authored AFTER those calibration outcomes and that held-out exposure.
- **The p0r12 held-out run (section 27.11, r26) is an EXPOSED-SET RE-EVALUATION, not an independent holdout.**
- **Code separation is not historical blindness.** `RunResolution` reads only `--config`, the two input run directories, and the optional `--issued-registry`, `--extra-identifiers` and `--adapter-config`. `resolve/**` and `io/**` import no label, split, stratum, queue, freeze or report type. This is a property of the CODE. It does not establish historical blindness, independence, or the absence of development exposure, and nothing in this module claims them.

**Errata.**

| # | Finding | Resolution (this round) |
|---|---|---|
| E1 (major) | Every run report said "not tuned on any label; no labels exist" (`thresholdStatus`) and "no labels exist and nothing was tuned" (notes): FALSE once labels existed. Affects the `run-report.json` of every p0r12 run (r22, r23). | `RunOutputs`: both statements removed. `thresholdStatus` now reads `PROVISIONAL (<set>): threshold values are the p0 values set from domain reasoning (SPEC.md section 7); <InputScope>; calibration and development-exposure history: SPEC.md section 27.12`. The note names `InputScope`, states that calibration and held-out labels exist and that later revisions followed calibration outcomes and held-out exposure, and points here. `RunOutputs.InputScope` lists exactly what a matching run reads (above). No claim of blindness, independence or absence of tuning. The `EvaluationMain` scaladoc "no labels exist yet" was corrected in the same way. The recorded p0r12 run reports are NOT rewritten; they are historical records and carry the old wording. |
| E2 (major) | `AffiliationFeature` and 27.10 item 1 claimed decision / confidence / band invariance "on every path". | Restated (scaladoc and 27.10): the explicit affiliation score contribution is zero. The invariance is tested only with `none-unavailable`. A configured LLM adjudicator receives the raw affiliation text (`SideContext.affiliations`) and may use it (`AFFILIATION_MATCH`). No evaluated decision is affected. Whether LLM input should carry affiliations is an OPEN human policy question. No behaviour change. |
| E3 (minor) | 27.2 Tests described a +0.5 / -0.5 score change. | Marked as the p0r8 to p0r10 historical design; the current assertion (zero contribution) is stated. |
| E4 (minor) | The common-name independent-evidence route `affiliation.tokenJaccard>=min` (`PolicyConstants.AffiliationCompatibleMin`, rule ladder) read like an active route. | Described as an INERT features-v1 key, never present in v1, in the `PolicyConstants` and `RuleLadder` scaladoc and in a code comment beside the ladder entry. Affiliation is not independent evidence. The ladder STRING is not reworded (versioning decision below). |
| E5 (minor) | "a priori / never tuned on a label" (`Scorer`, `PolicyConstants`, the p0r12 configuration header). | `Scorer` and `PolicyConstants` keep the accurate value provenance and add a pointer to this section, with no claim of blindness. The p0r12 configuration files are NOT edited (see the versioning decision); their header is corrected by this section. |
| E6 (minor, stale) | 27.11 said no final `sbt check`, no ER run and no gold-set evaluation. | 27.11 now separates the historical R1 state from the recovery validation history: r20, r22, r23, r24, r25 and r26. |

**Versioning decision: `p0r12` is KEPT; no successor label.**
- **Rule (22.4, 24.x):** a threshold-set label is never reused for different behaviour, and a label's meaning is never overwritten. The policy descriptor (`PolicyDescriptor.of`) determines the kind policy digests recorded by the p0r12 runs and the policy digest recorded by freeze `56a72a1f...` (`314546561865f01b5f803d8e44ebb2f0cfc9ce86ab0df50a89ad895b6b60c9f4`).
- **Descriptor inputs:**
  - the schema, policy, score, feature and blocking versions;
  - the kind policies (configuration values);
  - the rendered blocking parameters;
  - `PolicyConstants.rendered`, `Scorer.rendered` and `RuleLadder`;
  - the prompt version and the SHA-256 of `Adjudication.PromptText`;
  - the adjudicator model version.
- **None of them changed in this round.**
  - E4 was resolved in scaladoc and code comments only. The `RuleLadder` strings and `PolicyConstants.rendered` are byte-for-byte unchanged.
  - E1 changes only the run-report text, which is not a descriptor input.
  - The p0r12 configuration files are byte-identical (`b9e9db4b0111cab4665c7104eda3e6ce255a9925b3f3f95c1c11ddbf5b1bf4b5`, `7da7f09b05951b81ddd9c19ddc03a188438d6f64c7837fcc4faa6cc41625997d`), because the recorded p0r12 runs cite them as `configHash`. Editing their header comments would overwrite recorded bytes of a label in use, so the E5 header correction lives in this section instead. A header change would need a successor label; that is not done, because no behaviour changes.
- **Evidence (a module test that fails if any of this changes):** `EndToEndSuite` "R2 errata: the p0r12 descriptor, its digests and its files are unchanged". It asserts:
  - the two configuration file hashes above;
  - the kind policy digests `aeaee29cae6c531ae96262698593f489ca7fff55b32be4a22cd258a2bd1638ab` (RESEARCHER) and `28332c3f54fdec1f15875ec8ef0ea25cfc5e0ed15512a45136cb20ffd8304f11` (WORK), as recorded by runs r22 and r23;
  - the combined policy digest `31454656...c9f4` of freeze `56a72a1f`;
  - the `er.kindPolicyDigest` of a fresh run.
- **Therefore:** `p0r12` stays the set in force, no `p0r13` is created, and the historical p0r12 runs, freeze and evaluation remain records of p0r12. If the orchestrator's test run shows any digest mismatch, this decision is void and the corrected artifact must take `p0r13`.
- **Code identity:** the method stays `er-code-digest-v6` (no formula change). The module code digest CHANGES, because `RunOutputs` string constants and class bytes changed. A run from this tree therefore records a different `er.codeDigest` from the r22 / r23 runs. The freeze `56a72a1f` binds the code of `b68059c`, so this tree is not the frozen code; evaluation against that freeze would refuse it (`sameRunningCode`). The r26 record stays a record of `b68059c`.

**Tests:**
- `EndToEndSuite` "E1: the run report states what the run reads, not that no labels exist":
  - for both kinds, the report contains none of the old statements and no blindness or independent-holdout wording;
  - `thresholdStatus` and the note contain `RunOutputs.InputScope` and the reference to this section;
  - the note states that calibration and held-out labels exist;
  - `InputScope` names each input.
- `EndToEndSuite` "R2 errata: the p0r12 descriptor, its digests and its files are unchanged" (above).

**Behaviour that test-engineer's tests may assert the old way:** the `run-report.json` `thresholdStatus` and the first note. A test that expects "no labels exist", "not tuned on any label" or "nothing was tuned" in a run report now fails.

## 28. Upstream projection into core contracts (Phase 6, human authorization HA8)

Scope: a PROJECTION of existing ER outputs into the core contracts work-link-v1 and source-ref-membership-v1 (`modules/core/SPEC-P6-UPSTREAM-LINKS.md`). It reruns no entity resolution, decides no pair, re-clusters nothing, and changes no policy, threshold, feature or blocking rule. Phase 5 stays closed; no held-out evaluation is involved. The module code digest changes because new code was added; the ER decision code is unchanged.

**Entry point** (forked `entityResolution/runMain`, like every ER tool):
`scholarchain.entityresolution.upstream.ExportCoreLinks --researcher-run DIR --work-run DIR --pinned-sha256 FILE --out DIR --code-revision SHA --tree-state clean|dirty|unknown --candidate-inventory SHA256|LABEL [--run-id ID] [--created-at INSTANT]`. Every path must be absolute, and `--out` must not exist.

**Verification before any row is built** (`ErRunReader`; fail closed, nothing written):
- `--pinned-sha256` is a `sha256sum` file. Its relative paths are resolved against the common parent of the two run directories. Every file read (run report, manifest, datasets) must be listed with the same SHA-256, so the self-attested run report is anchored externally.
- The manifest's SHA-256 must equal the report entry, and the manifest must decode through the core codec.
- Step `entity-resolution.resolve`; the expected kind in both `er.entityKind` and the report `entityKind`; a policy version is present.
- Each dataset is exactly the files the report lists (none missing, none extra), each with the listed digest and line count.
- Every row has the run's run ID, provenance run ID, policy version and schema version. Decision IDs are unique.
- The two runs are different runs with the same parent runs, the same `er.inputSetDigest` and the same code revision ("mixed runs" are refused).

**Reading (Phase 6 repair, human authorization HA30):** the first projection attempt on the integration sample ended with `OutOfMemoryError: Java heap space` in the 2 GiB forked JVM. The cause is a hypothesis; there is no heap dump.
- Evidence for that attempt (human authorization HA29; one attempt, no retry): script 2026-11-17T22:09:01Z to 22:09:46Z, forked `ExportCoreLinks` at code revision `062e0022aadb4fa0757c07217ea57d1fc61ca650` (tree clean), exit 1 with "Terminating due to java.lang.OutOfMemoryError: Java heap space"; no output directory was created.
  - Raw log: `/home/logan/scholarchain-recovery/p6-2026-11-11-wiEM73lD/work/logs/ikdd01-m11-projection1.log` (SHA-256 `ff8a58d6bf85bb3157462a67c214b2b5a81a7792175cff3f324a7868e96814e6`; wrapper run marker `ikdd01-m11-projection1.1794953357836923220.80316`). Execution record: `work/p6-plan/55-ikdd-m11-projection-attempt.md` in the same recovery directory.
  - Inputs: ER RESEARCHER run `run-3e56273a-65ba-4ad7-a030-793513bd89e0` (`work/runs/ikdd-01/m11-diag1/er/researcher`, run report SHA-256 `bd7938a9...48c9`) and ER WORK run `run-2518d3c6-2464-4049-bc17-42a593513922` (`work/runs/ikdd-01/m11-work1/er/work`, run report SHA-256 `8e53630c...825e`), both pinned in `work/diag/ikdd01-m11-projection-1/pinned-er-runs.sha256` (25 entries). The old reader read each dataset file whole (`Files.readAllBytes`), hashed it, decoded the whole text, kept every line in a Vector and then kept every decoded record.
- Only the datasets listed above are read: RESEARCHER `match-decision`, `cluster-violation`, `canonical-researcher` and `researcher-cluster-member`; WORK `match-decision`, `cluster-violation` and `work-cluster`. The run report and the manifest are still read whole; they are a few KiB each. Other datasets of the run (review queue, accepted, rejected and so on) are neither read nor hashed, as before.
- Each dataset file is streamed once through a 64 KiB buffer (`JsonLinesScan`):
  - SHA-256 and the line count are computed incrementally;
  - strict UTF-8 decoding with the same error text as `RunInputs.utf8`;
  - the same line rules as `RunInputs.lines`: `\n` separated, an optional final newline, an empty file or a file of exactly `\n` has no lines, and the first empty line or carriage return is reported;
  - each line is decoded and checked strictly as it is read: core codec or module reader, run ID, provenance run ID, policy and schema checks. No whole-file byte array, text or line collection is built.
- What a file yields (records, decode findings and row findings) is kept only when the whole file passed every check: digest equal to the report, the pinned list, UTF-8, line structure and line count. The checks keep their order of precedence. A failing file therefore contributes exactly its first file finding, as before.
- Lines are decoded and checked during the scan, BEFORE the file's digest verdict is known. For a file that later fails a file check, the records, decode findings and row findings built from its lines are made and then discarded. On that failure path this costs memory: up to one finding string per bad line, plus the records kept so far from the file. Findings are not capped, because a cap could change the findings compared with the whole-file reader.
- An exception thrown by decoding or checking the content of a not yet verified file would propagate; it is not reported as a finding. None is known: `Wire.decode` and the module readers catch NonFatal and return findings. Such an exception is never mistaken for a read failure. If closing the file then fails too, that failure is added to it as suppressed.
- Tests (`ErRunReaderStreamingSuite`) place lines that fail decoding and row checks before each late file-level failure. The failures covered are a report-digest mismatch, a pinned-digest mismatch, invalid UTF-8, an empty line, a carriage return and a line-count mismatch, plus a failing file that repeats the decision IDs of a passing file. Only the file findings may appear.
- Cluster rows are read before the decisions, so that the reader knows which decisions a row names as `joinedBy`. Files (`inputFiles`, manifest inputs) and findings are still reported in the fixed order: per dataset `match-decision`, `cluster-violation`, then `work-cluster` or `canonical-researcher` and `researcher-cluster-member`. Within a dataset, file findings come first, then decode findings, then row findings; duplicate decision IDs come last.
- Every decision is still decoded and validated in full. Each decision is kept only as `DecisionFacts` (ID, both endpoints, outcome); the outcome analysis needs nothing else. The full record is kept only for decisions that a cluster row names as `joinedBy` (`ErRun.joined`). Rows are built from these: path and scheme rules, confidence, and the core `checkDecision` / `checkJoinedBy`.
- Output bytes, classification, status/confidence copying and every finding text are intended to be unchanged. Two residual differences remain:
  - (a) for a file that cannot be opened or read, the exception class named in `cannot read (...)` can differ, because a channel is used instead of `readAllBytes`;
  - (b) a UTF-8 error relies on the JDK decoder giving the same first error when the input arrives in chunks; this is tested for every listed malformed sequence at every offset across small buffers.
- Still held in memory (estimated, not measured, for the integration sample). The counts below are record counts of ER RESEARCHER run `run-3e56273a-65ba-4ad7-a030-793513bd89e0`, taken from its run report `outputs` (`/home/logan/scholarchain-recovery/p6-2026-11-11-wiEM73lD/work/runs/ikdd-01/m11-diag1/er/researcher/run-report.json`, SHA-256 `bd7938a93f765d37e4d7bbc5b7df3210be593523230dae509082f332a54948c9`): `match-decision` 234,380 records, `canonical-researcher` 6,875, `researcher-cluster-member` 26,572 (dataset SHA-256 `7b52f34ca1ffa217f2a06144afa3ae2eefaa8a831e77c9966afe0925cb011f7e`, equal to the pinned list). The decision and canonical counts are also recorded in `work/p6-plan/51-ikdd-er-m11-diagnostic.md`. The memory sizes are estimates only:
  - the `DecisionFacts` of all 234,380 RESEARCHER decisions, about 70 to 100 MB;
  - full records only for `joinedBy` decisions, at most 26,572 (the number of member rows), up to about 100 MB;
  - all member rows (26,572) and canonical researchers (6,875), all violations and WORK clusters, and the WORK decisions;
  - the per-file tentative copies of the current file;
  - one 64 KiB byte buffer and one 64 KiB char buffer, and the current line (as long as the longest line; a single unbounded line is still held whole);
  - then the projection's own maps (decisions per reference, components, rows).
- The projection is NOT shown to be memory-bounded. The figures above are estimates.
- Large run (run by the orchestrator, real tool, 2 GiB heap): a synthetic RESEARCHER fixture with a 1.17 GB `match-decision` dataset.
  - The new code finished with rc 0: maximum heap after GC 443 MiB, maximum before GC 1,103 MiB.
  - The old code ran out of memory on the same input.
  - The fixture adds only REJECTED decisions that no cluster row names. It therefore does not measure the retention of full `joinedBy` records at integration scale (up to 26,572 records).

**Rows** (`Projection`):
- work-link-v1: one row per SOURCE_WORK member of each `er-work-cluster-v2` cluster.
  - `matchDecisionId` is the member's `joinedBy`.
  - `matchPath` is the single `path:<X>` rule.
  - `identifierScheme` applies to EXACT_ID decisions only. It comes from the single `exact-id.<S>.match` rule, mapped to the core scheme (DOI, ARXIV, OPENALEX_WORK and OPENALEX_AUTHOR -> OPENALEX, ORCID, DBLP_PID). A missing, multiple or unmapped scheme fails closed.
  - The cluster status and confidence are copied, never promoted.
- source-ref-membership-v1: one row per SOURCE_AUTHOR / SOURCE_PERSON row of `er-researcher-cluster-member-v2`.
  - DBLP_MENTION rows are dropped; they are the canonical `memberMentionIds`, which must equal them.
  - Researcher status and confidence are copied from `canonical-researcher-v1`, CONFLICT included.
  - Rows never come from pair decisions.
- Every row passes the core `validate`, `WorkLink.checkDecision` / `SourceRefMembership.checkJoinedBy` (owner lookup: `CounterpartLookup.of`) and `checkTable`. Any finding stops the projection.
- Provenance: SCHOLARCHAIN, `inputRunIds` = the ER run, `supportRef` = the decision, step `entity-resolution.upstream-projection`, step version `er-upstream-projection-v1`, run = the projection run.

**Outcomes:**
- Every non-DBLP reference that the ER outputs name is classified once with `UpstreamRefOutcome.classify`. That means cluster members plus decision endpoints.
  - `constraintBlocked` means an ACCEPTED decision naming the reference has a `cluster-violation` record.
  - Accepted target clusters are the output clusters of the other endpoints.
- Fail closed:
  - a violation naming an unknown or non-ACCEPTED decision;
  - a reference in two clusters;
  - an output cluster that differs from the component of the applied decisions (ACCEPTED minus constraint-blocked);
  - an anchored component (DBLP work or mention) missing from the output;
  - a `classify` Left.
- Source-only clusters: components of applied decisions with no DBLP anchor, which ER does not emit. Their references have no membership and zero accepted target clusters. Such a reference is UNMATCHED case (b) of core `UpstreamRefOutcome` (ACCEPTED decisions name it, but its only cluster is source-only), or CONFLICTING when a CONFLICT decision also names it (`classify` precedence). Every such reference gets a `source-only-cluster` diagnostic, which distinguishes case (b) from case (a) (no ACCEPTED or CONFLICT decision names the reference). See the open question below.
- The report gives one core StageCount per (dataset, category), zeros included. Module diagnostics add the constraint per blocked reference, `also-blocked` for LINKED references, the decision outcomes of UNMATCHED references, a decision-level view and row breakdowns.

**Outputs:**
- `work-link/part-00000.jsonl`, `source-ref-membership/part-00000.jsonl` (core codecs).
- `_manifest/run-manifest.json`:
  - parents: the two ER runs;
  - `outputSchemaVersions` exactly `UpstreamSchemas.ErProjectionOutputSchemaVersions`;
  - inputs: every file read, with its `sha256:`;
  - `configHash`: the SHA-256 of `Projection.Rules`;
  - parameters: the counts and the code identity, with tree state and inventory attested by the caller.
- `projection-report.json` (`er-upstream-projection-report-v1`, module-private, not a declared schema).
- All are create-only and read-only.

**Limits / open questions:**
- Only references that the ER outputs name are counted. A source record that appears in no decision and no cluster is invisible to this projection, because counting it needs the Hadoop source datasets.
- A reference in a source-only cluster is UNMATCHED case (b) although an ACCEPTED decision names it. `UpstreamRefOutcome` has no separate category for case (b); core defines it inside UNMATCHED and distinguishes it only by the producer's `source-only-cluster` diagnostic, which the projection emits for each such reference. On the integration projection run `run-1f4367c2-5dd7-4649-a341-3045bbf50ef7` (human authorization HA32, 2026-11-18; inputs the ER runs `run-3e56273a-65ba-4ad7-a030-793513bd89e0` and `run-2518d3c6-2464-4049-bc17-42a593513922`; module code digest `699312f1...fa77`) it is 0: the report's `diagnostics` contain no `source-only-cluster` and no `SOURCE_ONLY_CLUSTERS` key (diagnostics list only keys that occur). Raw result: `/home/logan/scholarchain-recovery/p6-2026-11-11-wiEM73lD/work/runs/ikdd-01/m12-projection1/projection-report.json` (SHA-256 `3973a5d075f76f92fc5b853d88b7b098c029e6ecd72b7b364138e3d22389cd60`); execution record `work/p6-plan/57-ikdd-m12-projection.md`.

**Tests:** `upstream/ErRunReaderStreamingSuite` (HA30: on real ER runs, the streaming reader against `LegacyErRunReader`, a test-only verbatim copy of the whole-file reader. It checks the same verified runs, exactly the same findings in the same order for truncated, malformed, invalid-UTF-8, empty-line/CR, report-digest, pinned-digest, unlisted-pin, line-count, unlisted-file, missing-file, missing-directory, incomplete-run and multi-dataset inputs, and byte-identical outputs; nothing is written on any refusal). `upstream/JsonLinesScanSuite` (HA30: the scanner against `Hashing.sha256Hex` / `RunInputs.utf8` / `RunInputs.lines` for buffers down to 4 bytes: line structure, multi-byte and astral characters at every offset, long lines, malformed sequences at every offset, error precedence, callback and read failures). `upstream/ExportCoreLinksSuite` (real ER runs on the fixtures; end to end and fail-closed), `upstream/ProjectionSuite` (hand-built outputs: categories, constraint blocking, source-only clusters, consistency failures, a 200000-link chain in both link orders) and `upstream/ComponentsSuite` (the stack-safe component computation: long chains on a 1 MiB thread stack; on random inputs, the same component keys, members and lookups as the earlier recursive implementation, and the same map order except among keys with equal `String.hashCode`, which are now in code-point order).

## 29. Streaming output writing (Phase 6 repair, human authorization HA21)

Scope: only how an ER run serializes and writes its outputs changed (`resolve/OutputWriter.scala`, `RunOutputs.plan` / `write` / `writeTo`, `RunResolution.run`). No policy, threshold, feature, blocking rule, decision or cluster changed.
- Inputs, decisions, review items and clustering structures stay in memory as before. The resolver is NOT memory-bounded, and nothing here claims final-scale capability.
- What changed is that no dataset is held serialized as a whole. The bounded-heap tests below measure the writer only.
- "The pre-HA21 writer" below means the output writer as it was before HA21.

**Validation before anything is written** (fail closed; a refusal writes nothing and does not create `--out`):
- `RunOutputs.validateAll`: every decision passes the core `MatchDecision.validate` (in `RunResolution.prepare`, before clustering).
- `RunOutputs.plan` runs its pre-checks (cluster findings, LLM provenance, adjudicator and code identity), then a validation-only pre-pass (`OutputWriter.validate`). Every record is encoded and discarded (nothing retained), in the order of the pre-HA21 writer:
  1. the core-codec datasets match-decision, accepted, rejected, unresolved, conflict, canonical-researcher, identity-link (the last two for every kind, as in the pre-HA21 writer);
  2. the run manifest (core codec);
  3. the module JSON Lines datasets (their encoder can fail only by an exception).
- The findings of the first failing dataset are returned: every finding of its records; an encoder exception ends that dataset's pass.
- Interrupt: `RunResolution.run` checks the thread's interrupt flag before parsing and again after `prepare`, and `RunOutputs.write` checks it once more before preparing the target. Each refuses with "the run was interrupted; no output was written".
- `OutputSink.prepare` then checks the target (create-only rules below). Its refusal also writes nothing.

**Incremental serialization** (`OutputWriter.writeFile`, one writer for both sinks):
- `OutputDataset.records` yields one encoded line per record; every call starts a new pass.
- Each line is UTF-8 encoded with "\n" appended and written through a `BufferedOutputStream` of `BufferBytes` = 65536 bytes. Only then are the same bytes added to the file's SHA-256 and record count.
- The `OutputFile` of a file (name, SHA-256 hex, records) therefore describes exactly the bytes handed to the sink: the SHA-256 of the file bytes and the number of "\n"-terminated lines.
- The output is byte-identical to that of the pre-HA21 writer:
  - the same file names (`<dataset>/part-00000.jsonl`, `_manifest/run-manifest.json`, `run-report.json`) and dataset order;
  - the same encoders (core `Wire.encode` for core records, `ScholarJson.write` for module records, the report indented by 2 as one record);
  - UTF-8 and one "\n" per record;
  - empty datasets as zero-byte files (SHA-256 of empty input, 0 records);
  - report `outputs` in the order of the pre-HA21 writer: the run manifest first, then the datasets in output order (the report does not list itself).
- The production run (`RunResolution.run` -> `RunOutputs.writeTo`) returns only the run report and the paths in output order. It never retains or re-reads file contents.
- `MemorySink` (`RunOutputs.inMemory` / `assemble`, `RunResolution.resolve`) is the in-memory test seam. It runs the same writer but holds whole files, so it is not bounded.

**Create-only rules and write order** (`FileSink`, `RunOutputs.write`):
- First every output name, the temporary report name included, is checked: none may escape `--out`, none may repeat.
- `--out` must be absent (it is then created) or an existing EMPTY directory (a hidden file counts). A non-directory or a non-empty directory is refused.
- Every file is opened `CREATE_NEW` (never truncating or overwriting); parent directories are created as needed.
- Order:
  1. every dataset part, in output order;
  2. `_manifest/run-manifest.json`;
  3. the run report, written as `.run-report.json.incomplete`, closed and sealed (read-only, see the residual below);
  4. that file moved create-only to `run-report.json` (`Files.move` without `REPLACE_EXISTING` or `ATOMIC_MOVE`: it fails, and replaces nothing, when `run-report.json` already exists, except in the race described under the residuals below).
- A file is sealed (`setWritable(false, false)`) only after it was completely written and closed successfully.
- Residual (seal): `FileSink.seal` ignores the boolean result of `setWritable(false, false)`, as `BuildReviewQueue.writeFiles` of the pre-HA21 writer did. If the filesystem refuses or does not support the change (for example WSL drvfs `/mnt/c` without metadata, or a non-POSIX filesystem), the file silently stays writable, no finding is produced and the run still succeeds. Only an exception from the seal is a failure. "Read-only" below means "sealed", subject to this residual.

**Completion:** a run is complete only when `run-report.json` exists. The manifest is not staged; alone it does not mark completion. `ErRunReader` reads `run-report.json` and requires `_manifest/run-manifest.json` with it (listed in the report with the same SHA-256), so a directory without `run-report.json` is refused.

**Failure and interruption while writing:**
- Detected:
  - an interrupt, checked before every file, before every record and before closing;
  - an IO failure at create, write, flush or close, and at the publish move;
  - for a plan not built by `plan`: an encoder failure (a `Left` record or an exception). The remaining records of that dataset are still encoded, not written, so that every finding is reported.
- An IO exception while the thread is interrupted is reported as an interrupt. After a `ClosedByInterruptException` the flag is set again.
- Writing stops at the first failure. No later file is written; in particular there is no run manifest or run report after a failed dataset. The failed file is closed but not made read-only.
- Nothing is ever deleted. The interrupt flag is never cleared.
- The findings end with the INCOMPLETE finding: "output directory <out> is INCOMPLETE and must not be used: the run did not finish writing its outputs and has no run-report.json (a run is complete only when both the run manifest and the run report exist); the partial files are left in place for inspection and nothing was deleted". Refusals before writing carry no INCOMPLETE finding.
- What can remain in an INCOMPLETE `--out` (this run never leaves a `run-report.json`):
  - an empty `--out`, when an interrupt is set after the target was prepared and before the first file (finding "the run was interrupted before <first part> was written", then the INCOMPLETE finding);
  - empty parent directories (`<dataset>/`, `_manifest/`), when `CREATE_NEW` fails after the parent directory was created;
  - the dataset parts written before the failure, complete and sealed (read-only, subject to the seal residual);
  - the failing file (a dataset part, the manifest or `.run-report.json.incomplete`), writable. It may be partial, and may be SHORTER than the records counted, because bytes still in the buffer are lost when the final flush fails. It may also be complete but writable (an interrupt after its last record, or a failed seal). It is absent when its create failed or the interrupt check before it fired;
  - once the datasets are done, the manifest: complete and sealed, or the failing file;
  - after a failed publish: every part, the manifest and `.run-report.json.incomplete`, all complete and sealed.
- No interrupt check follows the sealed temporary report: an interrupt set after it is sealed does not stop the publish. The run then completes (with `run-report.json`) and the interrupt flag stays set.
- Residual (publish race): the create-only move is not atomic. On Unix the JDK's `Files.move` without `REPLACE_EXISTING` checks that `run-report.json` does not exist and then calls rename(2), which overwrites an existing target. A `run-report.json` created by another process between the check and the rename is therefore not detected, AND it is replaced by this run's report. A `run-report.json` that exists before the move starts is never replaced (tested).

**Reviewed minor findings NOT applied** (documented residuals of this repair):
- (a) The pre-pass also validates the four outcome tables (accepted, rejected, unresolved, conflict), which are filters of match-decision. This is redundant and costs CPU only.
- (b) An interrupt already set when `plan` runs its pre-pass is reported as "the run was interrupted while checking match-decision at record 1; later encoder findings of match-decision are not reported", not as "the run was interrupted; no output was written". Nothing is written either way.
- (c) An exception thrown by `records.hasNext` of a hand-built (not plan-built) plan while writing is labelled "<name>: write failed after N record(s) (...)", not as an encoder failure.

**Tests:**
- `resolve/OutputWriterSuite` (module):
  - file writer equals the in-memory seam (bytes, names, order; RESEARCHER and WORK);
  - report outputs equal an independent hash and count; files are read-only;
  - every dataset equals the pre-HA21 writer's formula `xs.map(encode + "\n").mkString`;
  - a non-empty directory and a regular file are refused;
  - decision and canonical-researcher encoder failures are refused by `plan` with nothing written, in the finding order of the pre-HA21 writer; the identity-link case runs only when the fixture has identity links;
  - a hand-built plan's encoder `Left`; an interrupt before writing and between records (flag kept);
  - IO failures at create and write; a report close failure; publish never replaces a `run-report.json` that exists before the move;
  - a ~400 MB generated dataset with heap growth below 64 MiB.
- `StreamingOutputAdversarialSuite` (`tests/entity-resolution`, test-engineer):
  - an independent fixture with non-ASCII text and all four outcomes for both kinds; disk equals memory byte for byte; the outcome tables are re-derived from disk;
  - re-hash and re-count from disk, strict UTF-8, zero-byte empty datasets, U+2028 / U+0085 inside records;
  - failures in later datasets, close and flush failures of the last dataset, interrupts after the last dataset (flag function and real thread flag), a report temp close failure, a publish failure and a `run-report.json` created just before the publish call (not inside the move's check-then-rename window). Each checks the exact remaining file set, which files are read-only, and that sibling paths are unchanged;
  - refusal of a non-empty directory, a regular file and a directory holding only a hidden file;
  - >= 300 MB streamed with bounded heap, with a `MemorySink` negative control.
