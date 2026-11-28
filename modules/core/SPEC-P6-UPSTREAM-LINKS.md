# SPEC-P6-UPSTREAM-LINKS: core contracts for upstream work links, source-reference membership and per-authorship affiliation

- Author: domain-engineer. Status: core contract specification, implemented under human authorization HA8 items (3) and (4). This document is not a Phase 6 ratification.
- Applies to: `modules/core/**`.
- Binding inputs: HA8 (3) and (4); the Phase 6 consolidated plan, section B5, and the upstream-links decisions U1-U5, recorded in the Phase 6 evidence records (`docs/agent-runs/phase-06`, human-owned, to be recorded at the human gate); the entity-resolution outputs of run `er-fresh-4a9bcc3-v1` (read only; section 0).
- All changes are ADDITIVE. No existing record, codec, golden, stable-ID formula or column descriptor changes. `AnalyticsSchemas.all` (27) and `AnalyticsSchemas.scaleV2` (4) are unchanged; `SparkRunParameters.OutputSchemaVersions` keeps its earlier entries in their earlier order and appends three.
- Not in scope: the ER projection tool (entity-resolution-engineer), Spark consumers (spark-engineer), independent tests under `tests/**` (test-engineer), build changes (build-engineer). Sections marked "Producer obligation" / "Consumer obligation" are requirements on those owners, not core code.
- Module graph unchanged: `core` depends on no module; Spark reads only these core contracts, never the ER-private `er-work-cluster-v2` / `er-researcher-cluster-member-v2` shapes.

Notation as in SPEC-P6-SCALE-V2: `digest(domain, f1, ..., fn)` is `Hashing.digest` (lowercase hex SHA-256 of UTF-8(`domain` NUL `f1` NUL ... NUL `fn`)).

---

## 0. What ER emits today (observed in `er-fresh-4a9bcc3-v1`, read only)

| Dataset | Rows | Relevant shape |
|---|---|---|
| `work/work-cluster` (`er-work-cluster-v2`) | 15 | `workId`, `members[]` = {`ref`, `refKind` DBLP_WORK / SOURCE_WORK, `joinedBy` (SOURCE_WORK only)}, `identityStatus` (15 ACCEPTED), `identityConfidence`, `policyVersion` `er-resolution-v1.p0r12.work`, `runId` |
| `work/match-decision` (`match-decision-v1`) | 30 | all ACCEPTED, `rulesFired` contains `path:EXACT_ID` and `exact-id.DOI.match`; endpoints {source work, DBLP work} |
| `researcher/researcher-cluster-member` (`er-researcher-cluster-member-v2`) | 258 | `researcherId`, `ref`, `refKind` (84 DBLP_MENTION, 164 SOURCE_AUTHOR, 10 SOURCE_PERSON), `sourceRecordId`, `joinedBy` (every row), `policyVersion`, `runId` |
| `researcher/canonical-researcher` | 84 | 79 ACCEPTED, 5 CONFLICT |
| `researcher/match-decision` | 183 | 174 ACCEPTED, 9 CONFLICT |
| `researcher/cluster-violation`, `work/cluster-violation` | 0 | - |

Observed (not claimed beyond this run): every ref is in at most one cluster; for every membership row, `joinedBy` is ACCEPTED, names the ref, and its other endpoint is a member of the same researcher; all 174 ACCEPTED researcher decisions have both endpoints in the same cluster; of the 9 CONFLICT decisions, 5 have one endpoint outside every cluster and 4 join two different researchers. "174 links should become JOINED" remains a hypothesis to be measured by the consumers.

## 1. work-link-v1 (`WorkLink`, `model/UpstreamLinks.scala`)

| Field | Rule |
|---|---|
| `linkId: WorkLinkId` | `work-link:v1:<digest("work-link", workId, linkedRef, policyVersion)>`; run-independent (no run ID, no decision ID, which contains its run ID). Else `MALFORMED_STABLE_ID`. |
| `workId: WorkId` | canonical DBLP work |
| `linkedRef: SourceRecordId` | `openalex:W...` or `crossref:<DOI>`; namespace equals `linkedSource`; never equal to `workId` (no self row) |
| `linkedSource: SourceType` | OPENALEX or CROSSREF |
| `matchDecisionId: MatchDecisionId` | REQUIRED: the applied ACCEPTED work decision (ER: the member's `joinedBy`) |
| `decision: MatchOutcome` | must be ACCEPTED |
| `decisionConfidence: Double` | [0, 1], the decision's confidence |
| `matchPath: String` | core-safe upper-case label `[A-Z][A-Z0-9_]{0,63}`, e.g. `EXACT_ID` (ER `path:<X>` token without the prefix); core does not interpret it, and no ER-private enum is used |
| `identifierScheme: Option[IdentifierScheme]` | the identifier that supported an identifier match (DOI on the pinned run), when there was one |
| `clusterIdentityStatus: MatchOutcome`, `clusterIdentityConfidence: Double` | copied from the work cluster; REJECTED is refused; CONFLICT/UNRESOLVED kept, never promoted |
| `policyVersion` | label; the ER work policy |
| `erRunId: RunId` | the ER work run; must be in `provenance.inputRunIds` |
| `provenance` | SCHOLARCHAIN; `supportRef == matchDecisionId`; `step` e.g. `entity-resolution.upstream-projection`; `runId` = the projection run |

Table invariants (`WorkLink.checkTable`): `linkId` unique; (workId, linkedRef) unique; each `linkedRef` linked to at most one work.
Decision check (`WorkLink.checkDecision(link, decision, clusterMembers)`): same ID; ACCEPTED; `linkedRef` is an endpoint; the other endpoint is in the work's cluster (the workId or another member ref); confidence, policy and run equal the decision's.

## 2. source-ref-membership-v1 (`SourceRefMembership`)

| Field | Rule |
|---|---|
| `membershipId` | `source-ref-membership:v1:<digest("source-ref-membership", researcherId, ref, policyVersion)>`; the researcher is in the formula, so a ref moved to another researcher gets a new ID (never reused) |
| `researcherId` | the canonical researcher |
| `ref: StableRef` | `source-author:<openalex|crossref record>#<position>` or `orcid-record:<iD>`; DBLP mentions (listed in `memberMentionIds`), work records and `orcid:` researcher IDs are refused |
| `refKind: SourceRefKind` | SOURCE_AUTHOR / SOURCE_PERSON, matching `ref` |
| `sourceRecordId` | the source work (SOURCE_AUTHOR) or `orcid:<iD>` (SOURCE_PERSON) |
| `position: Option[Int]` | the ref's author position (SOURCE_AUTHOR); absent for SOURCE_PERSON |
| `joinedBy: MatchDecisionId` | REQUIRED: the ACCEPTED decision that APPLIED this member to this cluster |
| `researcherIdentityStatus`, `researcherIdentityConfidence` | copied unchanged; CONFLICT researchers included with their status, never merged; REJECTED refused |
| `policyVersion`, `erRunId`, `provenance` | as work-link (`supportRef == joinedBy`; `erRunId` the ER researcher run) |

Invariants: each ref belongs to at most one researcher (one row per ref); `membershipId` unique; one researcher's rows agree on identity status and confidence (`checkTable`).
Membership is ACTUAL cluster membership. An ACCEPTED pair decision alone never establishes membership. `checkJoinedBy(m, decision, owner)` requires: same ID; ACCEPTED; `ref` is an endpoint; the other endpoint belongs to the same researcher by `owner` (DBLP mention -> canonical `memberMentionIds`; other source ref -> its membership); policy and run equal.

## 3. authorship-affiliation-v1 (`AuthorshipAffiliation`)

One affiliation printed for one source authorship of one canonical work. **It is per-publication evidence of what an OpenAlex or Crossref authorship lists. It is not an ORCID employment, not an AFFILIATED_WITH edge, and does not imply current employment (or employment in any period); it carries no dates.**

| Field | Rule |
|---|---|
| `affiliationId` | `authorship-affiliation:v1:<digest("authorship-affiliation", workId, sourceAuthorRef, targetKey, policyVersion)>`; `targetKey` = `institutionId` (`targetStatus` MATCHED_BY_IDENTIFIER) or `raw:<n>` (`targetStatus` UNMATCHED_RAW_STRING_ONLY) |
| `workId`, `workLinkId` | the canonical work and the work-link row joining the source work to it |
| `sourceWorkId`, `sourceAuthorRef`, `position` | `sourceAuthorRef == source-author:<sourceWorkId>#<position>` |
| `researcherId`, `researcherIdentityStatus`, `membershipId` (Options) | present together only when `sourceAuthorRef` has a membership row; otherwise all absent (never inferred from names or positions); REJECTED refused |
| `targetStatus: AffiliationTargetStatus` | MATCHED_BY_IDENTIFIER or UNMATCHED_RAW_STRING_ONLY |
| `institutionId`, `institutionScheme` (Options) | `targetStatus` MATCHED_BY_IDENTIFIER only: `institution:ror:<ROR>` (ROR) or `institution:openalex:<I ID>` (OPENALEX, new formula `UpstreamInstitutionIds.openAlexInstitution`) |
| `rawAffiliationIndex`, `rawAffiliation` (Options) | `targetStatus` UNMATCHED_RAW_STRING_ONLY only: 1-based index in the source's raw strings and the string as given (1..2048 printable characters: not blank, at most 2048 UTF-16 code units, no `Char.isControl` code unit; `rawAffiliationFindings`); reported, never name-matched |
| `evidenceBasis: AffiliationEvidenceBasis` | OPENALEX_AUTHORSHIP / CROSSREF_AUTHORSHIP, matching `sourceWorkId` |
| `policyVersion`, `provenance` | label; SCHOLARCHAIN |

Target rule (`AuthorshipAffiliation.targetsFor(author, rorOfOpenAlex)`; identifiers only):
1. OPENALEX institution identifier with valid short ID `I...`: `institution:ror:<r>` when the source's institution record for that ID carries a valid ROR `r` (`rorOfOpenAlex`), else `institution:openalex:<I>`.
2. ROR identifier with a valid normalized value: `institution:ror:<r>`.
3. Other or unnormalized identifiers are skipped and counted (`skippedIdentifiers`).
4. Targets distinct by ID, code-point order -> MATCHED_BY_IDENTIFIER (one row each).
5. No target (no institution identifier, or every identifier skipped under 3 and counted in `skippedIdentifiers`): every raw string is a candidate, and the `rawAffiliation` record rule decides alone (`AuthorshipAffiliation.rawAffiliationFindings(s)`, the exact function `validate` applies to `rawAffiliation`; `isValidRawAffiliation(s)` = no rejecting finding). The rule (unchanged): a string is rejected when it is blank (`String.isBlank`), longer than 2048 UTF-16 code units (`String.length`; a supplementary character counts 2), or contains any `Char.isControl` code unit (= `Character.isISOControl`: U+0000-U+001F and U+007F-U+009F, for example CR, LF, TAB, U+0096).
   - A valid string -> one UNMATCHED_RAW_STRING_ONLY target `RawOnly(i, s)`: `i` is its ORIGINAL 1-based index in the source's raw strings (gaps allowed, never renumbered, so its `affiliationId` is unchanged) and `s` is the string exactly as given (no trimming, truncation, control-character replacement or encoding guess).
   - A failing string -> no row; it is listed in `Targets.excludedRawAffiliations` as `ExcludedRawAffiliation(sourceIndex, reasons)` with its diagnostic `RawAffiliationExclusion` reasons (`rawAffiliationExclusions(s)`: BLANK, TOO_LONG, CONTROL_CHARACTER, several possible; UNCLASSIFIED as fail-closed fallback, so the list is never empty). Blank strings are excluded with reason BLANK (previously dropped silently). Reasons are diagnostic only; they never decide selection.
   - Outcome: at least one valid string -> UNMATCHED_RAW_STRING_ONLY (rows for the valid strings only); no valid string but at least one non-blank string -> ONLY_INVALID_RAW_STRINGS (no row; no affiliation is invented); no non-blank string (none at all, or only blank ones) -> NO_AFFILIATION_DATA (no row).
   - An excluded string never discards its work, its researcher, or the other valid strings of the authorship. Upstream records are never modified.
When identifier targets exist, raw strings are not candidates: none is emitted, excluded or counted (pairing them would need name matching). Residual: an OpenAlex ID whose institution record is missing and whose ROR is listed separately yields two targets for one institution; this is visible and never resolved by names.
Table invariant: `affiliationId` unique (`checkTable`). Builder: `AuthorshipAffiliation.build(link, position, membership, target, policyVersion, provenance)`.

## 4. Counterpart rule for mention-decision-link-v1 (no contract change to that record)

`CounterpartLookup.of(mentionOwner, membershipOwner, issued)` is the lookup passed to the existing `MentionDecisionLink.resolveCounterpart`:
- DBLP mention -> its unique canonical researcher (RESOLVED mentions only);
- `source-author:` / `orcid-record:` -> its source-ref-membership-v1 researcher (`CounterpartLookup.membershipIndex` fails closed on a duplicate ref);
- an issued ResearcherId -> itself; anything else -> NotResolvableInCore. The prefix never decides.

Roles are unchanged (`roleFor`): JOINED only when the counterpart's actual membership is the same researcher; a different researcher is not linked and is counted (`NOT_JOINED_DIFFERENT_RESEARCHER`); a well-formed ref without membership keeps ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE; CONFLICT decisions stay CONFLICTING. ACCEPTED pair decisions never override cluster membership. `CounterpartLookup.outcome` maps to `CounterpartOutcome`.

## 5. Outcome categories the producers must report (`enums/UpstreamEnums.scala`)

Each producer writes one StageCount per category, including zeros (counter names are valid StageCount counters and distinct):
- `UpstreamRefOutcome` per dataset (`workLink*`, `sourceRefMembership*`): LINKED, CLUSTER_CONSTRAINT_BLOCKED, AMBIGUOUS, CONFLICTING, UNMATCHED. `classify(clusterMemberships, constraintBlocked, acceptedTargetClusters, conflictDecisions)`, precedence in that order; Left (producer must fail) for a ref in two clusters, or an ACCEPTED decision neither applied nor explained by a recorded constraint. CONFLICTING: not a member, not constraint-blocked, no ACCEPTED target cluster, and at least one CONFLICT decision names the ref; ACCEPTED decisions may also name it (for example a ref in a source-only cluster) as long as none yields a target cluster. UNMATCHED: none of the above, so no CONFLICT decision names the ref; it covers two cases: no ACCEPTED or CONFLICT decision names the ref, or ACCEPTED decisions name it, no CONFLICT decision does, and its only cluster is source-only (no researcher output cluster, hence no membership and no ACCEPTED target cluster); the second case is distinguished by the producer's `source-only-cluster` diagnostic (which can also accompany a CONFLICTING ref). (U4: CLUSTER_CONSTRAINT_BLOCKED is the role for constraint-blocked ACCEPTED decisions; 0 expected on the pinned run.)
- `CounterpartOutcome` (`decisionLink*`): JOINED, ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE, CONFLICTING, NOT_JOINED_DIFFERENT_RESEARCHER, NOT_LINKED_OTHER_DECISION, INVALID_COUNTERPART.
- `AffiliationOutcome` (`authorshipAffiliation*`): MATCHED_BY_IDENTIFIER, UNMATCHED_RAW_STRING_ONLY, NO_AFFILIATION_DATA, SOURCE_WORK_NOT_LINKED, SOURCE_WORK_LINK_NOT_ACCEPTED, ONLY_INVALID_RAW_STRINGS (counter `authorshipAffiliationOnlyInvalidRawStrings`); plus `authorshipAffiliationResearcherUnresolvedRows`. UNMATCHED_RAW_STRING_ONLY means no usable institution identifier: none present, or all skipped (not normalisable or not an institution identifier; counted in `skippedIdentifiers`), with at least one raw string that passes the `rawAffiliation` rule (section 3, rule 5). ONLY_INVALID_RAW_STRINGS means no usable institution identifier, at least one non-blank raw string, and no raw string passing the rule; no row. NO_AFFILIATION_DATA means no usable institution identifier (none present, or all skipped and counted in `skippedIdentifiers`) and no non-blank raw string; no row.
  - Unit of the six category counters: AUTHORSHIPS, not rows. Each source authorship (source work, position) considered gets exactly one outcome. An authorship with several identifier targets therefore adds 1 to `authorshipAffiliationMatchedByIdentifier` while yielding several MATCHED_BY_IDENTIFIER rows. The six counters sum to the number of authorships considered. This is the unit the Spark implementation uses.
  - `RawAffiliationExclusion` (diagnostic; counts STRINGS, not authorships): `authorshipAffiliationRawStringsExcluded` = number of excluded candidate raw strings (`Targets.excludedRawAffiliations`, summed over the authorships considered; blank strings included); one counter per reason, zeros included: `authorshipAffiliationRawStringsExcludedBlank`, `authorshipAffiliationRawStringsExcludedTooLong`, `authorshipAffiliationRawStringsExcludedControlCharacter`, `authorshipAffiliationRawStringsExcludedUnclassified` (expected 0). A string with several reasons adds 1 to each, so the reason counters may sum to more than the total. Raw strings of authorships with identifier targets are not candidates and are never counted.
  - `authorshipAffiliationResearcherUnresolvedRows` counts ROWS: emitted authorship-affiliation-v1 rows without researcher fields.
  - Row totals per `targetStatus` (for example the number of MATCHED_BY_IDENTIFIER rows) are counts of the authorship-affiliation-v1 table. They are not these counters and may be larger.

## 6. Topics (U5)

No contract change. No pinned source carries topic evidence (the OpenAlex sample excluded topics; Crossref has no subjects), so the Topic table stays empty with its documented empty reason. These contracts do not create topics.

## 7. Schema lists

- `SchemaVersion.WorkLink` (`work-link-v1`), `SourceRefMembership` (`source-ref-membership-v1`), `AuthorshipAffiliation` (`authorship-affiliation-v1`).
- `AnalyticsSchemas.upstreamV1` = their column descriptors.
- `SparkRunParameters.OutputSchemaVersions` appends the three (authorship-affiliation is a Spark output; work-link/membership only when re-exported unchanged).
- `UpstreamSchemas.ErProjectionOutputSchemaVersions` = work-link-v1, source-ref-membership-v1 (the ER projection manifest).
- Goldens: `src/test/resources/wire/p6-upstream/*.json`, `schema/p6-upstream/*.txt`; fixtures `UpstreamFixtures.scala`; suites `p6/UpstreamWireContractSuite.scala`, `p6/UpstreamLinksSuite.scala`.

## 8. Producer and consumer obligations (summary; detail in the domain-engineer report)

Producer (entity-resolution-engineer, projection over the pinned runs, no rerun, no policy change): verify manifests and hashes and fail closed; emit work-link rows only from work-cluster SOURCE_WORK members with their `joinedBy`; emit membership rows only from cluster-member SOURCE_AUTHOR / SOURCE_PERSON rows (never from pair decisions); run `checkTable`, `checkDecision` / `checkJoinedBy` on every row; report every section-5 category with counts; declare `ErProjectionOutputSchemaVersions`.
Consumer (spark-engineer, reading core contracts only): use `CounterpartLookup.of` for decision links and report `CounterpartOutcome` counts; produce authorship-affiliation rows only through ACCEPTED work links with `targetsFor` / `build`; keep researcher status; never name-match; report `AffiliationOutcome` counts and the `RawAffiliationExclusion` string counts (from `Targets.excludedRawAffiliations`; never repair, trim or drop an upstream string, and never fail the run on an excluded string); keep AFFILIATED_WITH (ORCID employment) separate.

## Appendix A: independent reference for the vectors (Python 3 standard library; run from the session scratchpad, not part of the repository)

```python
import hashlib
def digest(domain, *fields):
    allf = (domain,) + fields
    for f in allf: assert '\x00' not in f
    return hashlib.sha256('\x00'.join(allf).encode('utf-8')).hexdigest()
ER = "run-0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
W, OA = "dblp:conf/example/Example2024", "openalex:W1234567"
SA, R = "source-author:openalex:W1234567#1", "orcid:0000-0002-1825-0097"
"match:v1:" + digest("match-decision", W, OA, "er-v1.work", ER)
# match:v1:5a58e7033a099b8bd74220b98c7233ecde36c8491ec84f8830da3255e9816c38
"match:v1:" + digest("match-decision", "mention:" + W + "#1", SA, "er-v1.researcher", ER)
# match:v1:bd0fe2844f04e02fd36e382cf7cdd8b0c01e778ec8635e7b64ae1ca6574615d4
"work-link:v1:" + digest("work-link", W, OA, "er-v1.work")
# work-link:v1:629edd6c6864585cc41b2bc86435e2390c473db39f8b1d141f2ae7a27a4d949b
"source-ref-membership:v1:" + digest("source-ref-membership", R, SA, "er-v1.researcher")
# source-ref-membership:v1:ad3bde98fb2f821a3df87d60438d563b67b632bfab1b69df3e670cb330742700
"authorship-affiliation:v1:" + digest("authorship-affiliation", W, SA, "institution:ror:05dxps055", "enrichment-v1")
# authorship-affiliation:v1:ba76d6c9b9bf8c1b5c28de46bc4b20f72d79d4a00f5aacc2dfe84ba8ae4a3ff4
"authorship-affiliation:v1:" + digest("authorship-affiliation", W, SA, "raw:2", "enrichment-v1")
# authorship-affiliation:v1:09263824dbe950f20ec8cc82988dea914ba75cc33b53adf67d72c29057f116db
```
