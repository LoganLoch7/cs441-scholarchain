# er-review-v1: entity-resolution human-review queue (unlabelled)

- **Owner of this package:** dataset-engineer (`datasets/**`). **Producer of the queue:** entity-resolution-engineer, `scholarchain.entityresolution.review.BuildReviewQueue` (`modules/entity-resolution/SPEC.md` section 13, status PROPOSED, not ratified).
- **Packaged:** 2026-11-08. The four queue files are byte-identical copies of the frozen queue. They were not regenerated, edited or re-sorted.
- **Labels:** none. This package holds no labels and no label file. Labels are written by a human only (section 7). No agent writes them.
- **Manifest entry:** `datasets/dataset-manifest.yaml`, `derived_datasets.er_review_v1`. Checksums are also in `datasets/checksums/SHA256SUMS`.
- **Validation:** `python3 -I datasets/scripts/validate_review.py` (section 8).

## 1. What this dataset is

It is a stratified sample of 303 candidate pairs for human labelling:
- 218 researcher pairs ("do these two author references denote the same real person?");
- 85 work pairs ("do these two records describe the same scholarly work?").

The pairs come from the Phase 4 sample run over the committed KDD 2023 samples. They are split into a CALIBRATION set (185 pairs, for developing and calibrating the match policy) and a HELD_OUT set (118 pairs, for the one final evaluation of a frozen policy). With human labels they become the ScholarChain entity-resolution gold set. The gold-set version is `er-review-v1` plus the SHA-256 of each labels file plus the reviewer(s) (SPEC 13.6).

| File | Role | Records | Bytes | SHA-256 |
|---|---|---|---|---|
| `review-queue.jsonl` | all 303 pairs (`er-review-pair-v1`), full source context, stratum, generator and evidence; for evaluation, NOT for the reviewer | 303 | 1057954 | `a7072d620aa86590db78d9352d76440b3cb3436f9ed319bb1d74550dc3310b7f` |
| `review-calibration.csv` | reviewer sheet, CALIBRATION split, blank label columns | 185 | 174334 | `40f1f9ff66f70f5d93772ac7b92b642588199b686e1849648d2dd8d9f1a8593e` |
| `review-held-out.csv` | reviewer sheet, HELD_OUT split, blank label columns (sealed, section 7.5) | 118 | 107833 | `99bbe8bf1a1014e39f4781719ab9169d390f1a4ce5a46933d2f9f0ecb144ac3c` |
| `queue-manifest.json` | `er-review-manifest-v1`: versions, seeds, input runs, input files, units, universe, strata, cells, output hashes | - | 18779 | `04c6be366d2793afe92669099f24a163b8c3984bfb594043d0b9826833d756b6` |
| `README.md` | this file | - | (see `checksums/SHA256SUMS`) | |

**CSV format:** RFC 4180, every cell quoted, CRLF line ends, UTF-8 with a byte-order mark. Columns: `review_pair_id`, `entity_kind`, 20 context columns per side (`a_*` and `b_*`: source, record_id, ref, names, position, team_size, coauthors, authors, title, year, venue, doi, arxiv, orcid, openalex, dblp_pid, dblp_key, affiliations, claimed_work_dois, urls), then the blank label columns `label`, `uncertainty`, `reviewer`, `reviewed_at`, `notes`. Lists are joined with `; `. A context cell that starts with `= + - @`, tab or CR has a leading `'` so that spreadsheets never evaluate it; the JSONL keeps the exact text.

**Blinding (SPEC 13.5):** the CSVs show no feature, score, prediction, decision, stratum, generator or split unit. Rows are ordered by `review_pair_id`, which is a hash. Stratum and generator stay in the JSONL for evaluation only. **Reviewers label from the CSV. They should not open `review-queue.jsonl` or section 3 of this README while labelling, because both reveal how each pair was sampled.**

## 2. Provenance chain

1. **Committed samples** (`datasets/samples/**`, at accepted commit `33fe10b`; manifest inputs `dblp-sparql-kdd2023`, `openalex-api-by-dblp-doi`, `crossref-api-by-dblp-doi`, `orcid-api-candidates`):

   | Sample | SHA-256 |
   |---|---|
   | `samples/dblp/dblp-kdd2023-works.sparql.json` | `32f976c9494c79a0098f173ab5980a3d978c4dc70a0838e37b9e7c60bfb1011c` |
   | `samples/dblp/dblp-kdd2023-authorships.sparql.json` | `d9a825e6973c8894979f2290847a94c0c89e07605945ac4ac76e6cca7272d47d` |
   | `samples/openalex/openalex-works-by-dblp-doi.json` | `811c6cb1b5b9766520ca94abd9bee84c854f3e81e325530e97b75f30412e84d7` |
   | `samples/crossref/crossref-works-by-dblp-doi.json` | `0ee26cf76938b8693041ca30bf521a7029817c671251a7994a665a68aecd334b` |
   | `samples/orcid/orcid-minimised.json` | `efb123d125aa0fba2a021541a04bf942e60fb202ced6b73dd4513c397ddca5be` |

   These five values are exactly the input checksums recorded in the ingest run manifest below.

2. **Phase 4 sample runs** (hadoop-engineer, validation run of accepted Phase 4 commit `3b0a689`; snapshot `dblp-sparql-kdd2023`):

   | Run | Step | Step version | Parent | RunManifest hash (core `RunManifest.hash`, as in `queue-manifest.json`) | `run-manifest.json` file SHA-256 |
   |---|---|---|---|---|---|
   | `run-fe8e4bec-fd97-44d4-9aa2-f3c7561bcb67` | `hadoop.ingest` | `0.2.0:normalize-v1` | none | `sha256:879abc1c2e237c23aa1b795027d42ed63c7365f567b7233d060ed844ac621921` | `824063fbfa250220b2161fa833de827c75eb64f99794db2b9fd0a5d3bb3c15e0` |
   | `run-472320db-3766-494f-a767-804fb8478f0b` | `hadoop.derive` | `0.2.0:normalize-v1` | `run-fe8e4bec-...` | `sha256:dc8d5b40c9b553dc36b8aa5ae201c82b101d855554d2adc815157dd35018d74d` | `5ccd1a25be44080da7518f1bffd412965bcbe7c4de68ca93fe9d95dce986ff70` |

   - The run outputs are build output (`modules/hadoop/target/sample-runs/...`) and are not committed. Durable copy: `/home/logan/scholarchain-evidence/p4-closeout-2026-11-09/p4-repo-mapreduce-outputs.tar.gz`, SHA-256 `f4b80f3fd3f7bb66e9c768be2a0f01c9ae7a336d811f6b9f93a69d3da6fccdf6` (human custody, outside the repository; it matches the `SHA256SUMS` of that directory).
   - The queue read 18 run files. `queue-manifest.json` `inputFiles` lists each with its SHA-256 and record count. On 2026-11-08 dataset-engineer re-hashed all 18 against the accepted repository's run directories (read-only): **18/18 match** in both SHA-256 and record count. Their combined digest is the `inputSetDigest`: `dc0fed7ce0cd637b9f9f7c4038e037350e91aefad8340bdfe4238730db2e806a`.
   - Both run manifests record `codeRevision` `0123456789abcdef0123456789abcdef01234567`, which is a placeholder, not a real commit (section 5).

3. **Queue builder:**
   - Versions: queue `er-review-v1`, builder `er-review-builder-1`, pair schema `er-review-pair-v1`, manifest schema `er-review-manifest-v1`, `blocking-v1`, `features-v1`.
   - Seeds (fixed before any label; never searched or tuned): split `er-review-v1/split/seed-1`, sample `er-review-v1/sample/seed-1`. Held-out share: 2/5.
   - The builder is deterministic: the same inputs give byte-identical outputs.
   - At packaging time the builder source was NOT yet committed (untracked `modules/entity-resolution/` in the Phase 5 scratch clone). Observed SHA-256s: `SPEC.md` `e9a0ab9c4af6e330f29263b358982b2d1e513c360bdf146d52b7d8ea09715dc5`, `BuildReviewQueue.scala` `750cb6de32e9d819ae14bd86e0a266ca5bc73d33483a522b95818fd3c6dac8f6`, `QueueBuilder.scala` `2996212c8cafb229430ea9b1f37b8c64babec63fcab18c9bfed0d802b68d5021`, `ReviewCsv.scala` `7397aa03cadda734380ca965f2ff2bc8b57e9da385b34a473a501438e3f2689c`, `ReviewInputs.scala` `9ec4b29b9fd645ee626806c612dfcbfbbdaec3d39cb5d2f885c0c9058d6852d9`, `ReviewModel.scala` `13bd0d45108bbd930752ad5675a01ceeccff46d1e7e76c05def43daa6b3c3c17`, `Labels.scala` `84f47513895c20fd9fda3a781c05b48db179da73a26ee2ccb8e09d9571907cfc`.

   - **Module in flux:** entity-resolution-engineer has kept revising the module (ER-2 to ER-7), and it is still UNCOMMITTED (untracked in the Phase 5 scratch clone). The values below are as of 2026-11-09 after ER-7 (resolver threshold set `p0r6`, SPEC 25; provisional, not ratified) and may change again:
     - `SPEC.md` `db32541cb8a6d0d49714717b055df3ae4f6bae78d3677a61bbc8ace0d01b8771`
     - `BuildReviewQueue.scala` `5b55b72a367bb9abde28229b1b43a69a7d71f8543e2a8becc1c08b4de57b06ec`
     - `Labels.scala` `07d5ba24ff0eff4d0528f1c57ae8a06f90571a8b63839e6af2d79adcaae6103b`
     - `ValidateLabels.scala` `1da7460d11078c5aa9b9e56542d4f5b6423a777d2e746e682e836078595a081e`
     - `eval/Evaluation.scala` `b5e0334ca06d9a34323150087c7f315f2905e69a33eee0bc439c777f106a122e`
     - `resolve/CodeIdentity.scala` `808d4738a87b7be53987bc1f561368e47662db6db65d261c9d65331ff43b1a32`
     - `policy/er-resolution-v1.p0r6.researcher.conf` `3df703b6330ff5d92212ac78e48e509420b966226e282906865564e5beebf4ee` (current resolver policy; provisional, not ratified)
     - `policy/er-resolution-v1.p0r6.work.conf` `27fb48bc0df73f198851d0b532a37193f636e13c96ea1a57d5a766298ce81b85` (current resolver policy; provisional, not ratified)
     - retired, kept byte-identical as history: `p0r5` researcher `3133d569…92d3`, work `0349097a…7e47`; `p0r4` researcher `20211bc1…c61a`, work `66d8012b…77a4`; `p0r3` researcher `308da568…a998`, work `c89adf9a…0c57`; `p0r2` `5032c705…0bd9`, `46596fab…97c3a`; `p0` `efcd5562…7690`, `d4bba1d0…9224`
     - `Labels.scala` and `ValidateLabels.scala` are unchanged since ER-6. The other review sources (`QueueBuilder`, `ReviewCsv`, `ReviewInputs`, `ReviewModel`) are unchanged from the packaging values.
     - The list before this one gives the values observed at packaging.
     - The queue files themselves are unchanged and are pinned by their own SHA-256s. The ER-6 and ER-7 builder rebuilds (`p5/review/er6-queue-repro/`, `p5/review/er7-queue-repro/`) were re-hashed by dataset-engineer on 2026-11-09 and are identical as well.
     - **Reproduction:** entity-resolution-engineer rebuilt the queue with the ER-5 builder into `p5/review/er5-queue-repro/` (SPEC 24.8). On 2026-11-09 dataset-engineer re-hashed those four files (read-only), and their SHA-256s equal the frozen files exactly (`04c6be36…`, `40f1f9ff…`, `99bbe8bf…`, `a7072d62…`).

4. **These files:** the SHA-256s in section 1. They equal the `outputs` of `queue-manifest.json`, and `queue-manifest.json` itself has SHA-256 `04c6be36...56b6`.

Every pair in `review-queue.jsonl` carries `inputRunIds`, `inputSetDigest` and `evidence`. `evidence` gives the run, file, SHA-256 and line of every record used, so each pair can be traced to its Hadoop output lines and from there to the committed sample records (`sourceRecordIdA/B`).

## 3. Strata and split design (evaluation information; reviewers skip this section while labelling)

**Universe.** Every pair that blocking-v1 eligibility admits: at least one DBLP side, no two mentions of one DBLP work, no source-only pairs. Each pair gets the first matching stratum in priority order (SPEC 13.2). The thresholds are sampling definitions, not match thresholds.

**Split.** Split units are connected components over every identity-evidence edge in the inputs. There are 15 units (9 calibration, 6 held-out). They are assigned in digest order of the fixed split seed, keeping held-out at no more than 2/5 of the refs (117 of 307 refs). Pairs are sampled only inside one split; cross-split pairs are excluded and counted (researcher 8700, work 270, all NOT_GENERATED). `validate_review.py` re-checks that no ref, source record, work, DOI, ORCID, DBLP pid, OpenAlex id or claimed DOI appears in both splits (all 0), and dataset-engineer also observed no display name shared across the splits.

**Sampling.** Uniform without replacement within (stratum, split), in seed-digest order. The held-out cap is round(2/5 x cap). The inclusion probability selected / available is known for every cell, so weighted estimates are possible. The caps were raised once, after a trial build that saw availability counts only and no labels (SPEC 13.2). The trial output `p5/review/er1-trial1` is superseded and must not be labelled.

Achieved counts (available / cap / selected; "all" = uncapped):

| Kind | Stratum | Calibration | Held-out | Total selected |
|---|---|---|---|---|
| R | `R_ID_CONFLICT_BLOCKED` | 8 / all / 8 | 1 / all / 1 | 9 |
| R | `R_BLOCKED_CANDIDATE` | 4 / all / 4 | 0 / all / 0 | 4 |
| R | `R_ID_CONFLICT_OTHER` | 35 / 18 / 18 | 23 / 12 / 12 | 30 |
| R | `R_EXACT_ID` | 104 / 48 / 48 | 66 / 32 / 32 | 80 |
| R | `R_SAME_WORK_OTHER_POSITION` | 564 / 27 / 27 | 308 / 18 / 18 | 45 |
| R | `R_SAME_FAMILY_NOT_BLOCKED` | **0** / 15 / 0 | **0** / 10 / 0 | **0 (empty)** |
| R | `R_SIMILAR_NAME_NOT_BLOCKED` | 5 / 15 / 5 | 5 / 10 / 5 | 10 |
| R | `R_RANDOM` | 6236 / 24 / 24 | 2158 / 16 / 16 | 40 |
| W | `W_ID_CONFLICT_BLOCKED` | **0** / all / 0 | **0** / all / 0 | **0 (empty)** |
| W | `W_BLOCKED_CANDIDATE` | **0** / all / 0 | **0** / all / 0 | **0 (empty)** |
| W | `W_ID_CONFLICT_OTHER` | **0** / 9 / 0 | **0** / 6 / 0 | **0 (empty)** |
| W | `W_EXACT_ID` | 18 / 24 / 18 | 12 / 16 / 12 | 30 |
| W | `W_SIMILAR_TITLE_NOT_BLOCKED` | **0** / 21 / 0 | **0** / 14 / 0 | **0 (empty)** |
| W | `W_RANDOM` | 180 / 33 / 33 | 75 / 22 / 22 | 55 |

Totals: researcher 134 calibration + 84 held-out = 218; work 51 + 34 = 85; all pairs 185 + 118 = 303.

**Empty strata, stated plainly:**
- Five strata have no pair at all in either split: `R_SAME_FAMILY_NOT_BLOCKED`, `W_ID_CONFLICT_BLOCKED`, `W_BLOCKED_CANDIDATE`, `W_ID_CONFLICT_OTHER` and `W_SIMILAR_TITLE_NOT_BLOCKED`.
- `R_BLOCKED_CANDIDATE` is empty in held-out (4 pairs, calibration only).
- `R_ID_CONFLICT_BLOCKED` has 1 held-out pair.

Generators: researcher MATCH_CANDIDATE 13 (8+1 conflict-blocked, 4 blocked), IDENTIFIER_GROUP 80, NOT_GENERATED 125. Work IDENTIFIER_GROUP 30, NOT_GENERATED 55, no work MatchCandidate at all.

## 4. Known limitations

- **Tiny, homogeneous source:** 15 DBLP works, all KDD 2023, chosen by dblp key order (a biased selection, see `samples/SAMPLES.md`), plus their Crossref, OpenAlex and 10 ORCID records. Nothing here represents KDD, DBLP or scholarly data in general.
- **Work pairs are near-trivial:** every work positive is DOI-linked (all 30 `W_EXACT_ID` pairs share a DOI), and every other work pair is two different DBLP works (`W_RANDOM`). No arXiv identifier occurs, no preprint or version pair exists, and no work pair has a DOI conflict or a similar title. Work-path metrics for the DETERMINISTIC and PROBABILISTIC paths cannot be estimated from this queue (SPEC 16).
- **Exact-ID pairs are near-tautological:** the reviewer sees the ORCIDs, DOIs and DBLP pids (they are source context a human needs). Where an identifier is shared, the label and the EXACT_ID path are correlated by design, so exact-ID precision is close to tautological. The informative pairs are the ID conflicts and the blocked candidates. 9 of the 13 researcher MatchCandidates carry an ORCID conflict between sources (SPEC 4).
- **Undetected same-person leakage across splits:** split units use identity evidence only. A person on two works with no shared identifier could be in both splits undetected; none was observed (no shared display name).
- **Small cells:** several strata have fewer than 10 pairs per split, so per-stratum metrics have wide intervals.
- **Provisional upstream policy (resolver behaviour, not labelling guidance):**
  - blocking-v1, features-v1 and the SPEC are PROPOSED.
  - The resolver currently runs threshold set `p0r6` (SPEC 25), which is PROVISIONAL and not ratified. Its decision rules are described in the SPEC; they are resolver behaviour only, and labels never follow them (section 7.2).
  - `p0`, `p0r2`, `p0r3`, `p0r4` and `p0r5` are retired: every loader refuses them in any casing, and their files are kept byte-identical as history.
- **Placeholder code revision** in the Phase 4 run manifests (section 2).
- **Builder source uncommitted** at packaging time (section 2). Hashes are recorded, but there is no commit yet.
- **Size:** `review-queue.jsonl` is 1.06 MB (1,057,954 bytes). That is above the 1 MB per-file limit for `datasets/samples/**`, which does not apply to this derived package. The size was **accepted by human ruling (2026-11-09)**: the file is committed whole, with no truncation or splitting.

## 5. Licence and redistribution (inherited from the source samples)

The pair context is copied from the committed samples, so each field keeps the terms of the source it came from (`a_source` / `b_source`; in the JSONL `sideA.source` / `sideB.source`):

| Source | Pairs with a side from it | Terms (manifest `datasets.<source>.license`) |
|---|---|---|
| DBLP | 303 | CC0 1.0 (secondary ODC-BY 1.0). dblp asks for a link: dblp computer science bibliography, Schloss Dagstuhl, https://dblp.org |
| OpenAlex | 140 | CC0 1.0 |
| Crossref | 122 | Facts treated as CC0 / no copyright, abstracts excepted. The samples contain no abstracts, so this package has none. Credit Crossref and its members (here ACM) |
| ORCID | 8 (`SOURCE_PERSON` sides) | **Not CC0.** Public ORCID Registry data retrieved through the public API under the ORCID Public APIs Terms of Service, which the human accepted for this non-commercial course project (2026-11-08). Data source: ORCID, https://orcid.org. The individuals' rights of privacy and publicity still apply |

- **Redistribution:** permitted for the DBLP, OpenAlex and Crossref parts.
- **ORCID parts (human ruling, 2026-11-09):** local reuse of the already approved minimised ORCID sample (`samples/orcid/orcid-minimised.json`) is authorised for this review exercise. The ruling allows no new ORCID acquisition, no personal-data fields beyond those of the minimised sample, and no broader public redistribution. Raw ORCID evidence stays outside Git (`/home/logan/scholarchain-evidence/orcid-raw/`). Section 5.1 lists exactly what the queue contains.
- **Personal data:** researcher names, ORCID iDs, DBLP pids, affiliations and employment organisations from the public scholarly record. No e-mails, addresses, biographies or URLs about people (`validate_review.py` rejects those keys).
- **Correction or removal:** follow the procedure in `samples/SAMPLES.md`. A person removed from the samples must also be removed from this package. That requires a NEW queue version built by entity-resolution-engineer; this version is never edited in place. Any labels that refer to the removed pairs become stale.

### 5.1 ORCID-derived context: inventory (computed 2026-11-09 by dataset-engineer from `review-queue.jsonl` with `python3 -I`)

There are 606 sides (303 pairs x 2). ORCID context appears in two different forms.

**(a) ORCID iDs asserted by other sources.** These are iDs carried inside DBLP, OpenAlex or Crossref records, not ORCID Registry data. They follow the terms of the asserting source (CC0 / Crossref facts):

| Source of the side (ref kind) | Sides with an ORCID iD | Calibration / held-out sides | Pairs | Distinct iDs |
|---|---|---|---|---|
| DBLP (`DBLP_MENTION`, DBLP-asserted `orcid`) | 230 | 138 / 92 | 212 | 79 |
| OpenAlex (`SOURCE_AUTHOR`, `author.orcid`) | 105 | 64 / 41 | 105 | 66 |
| Crossref (`SOURCE_AUTHOR`, Crossref `ORCID`) | 87 | 56 / 31 | 87 | 59 |

- Across all sources there are 88 distinct iDs (the same 88 iDs as `samples/orcid/orcid-candidates.json`).
- 218 pairs have at least one side with an ORCID iD. These are all 218 RESEARCHER pairs (134 calibration, 84 held-out). No WORK side carries an ORCID iD.

**(b) ORCID person records (ORCID Registry data, `source` = `ORCID`, ref kind `SOURCE_PERSON`).**
- There are 8 sides in 8 pairs (4 calibration, 4 held-out; all RESEARCHER, `R_EXACT_ID` 6 and `R_RANDOM` 2). They come from 6 distinct records out of the 10 records of `orcid-minimised.json`.
- Every field of these sides comes from that minimised sample. dataset-engineer compared each side with its record, and nothing else from ORCID is present:

| CSV column (`a_*`/`b_*`) | Taken from the minimised ORCID record | Sides populated (cal / held-out) | Records |
|---|---|---|---|
| `orcid`, `record_id` (`orcid:<iD>`), `ref` | the iD | 8 (4 / 4) | 6 |
| `names` | `given_names` + `family_name`. `credit_name` is null in all 6 records, so no credit name appears | 8 (4 / 4) | 6 |
| `affiliations` | employment `organization_name` only. The ROR organisation ids in the sample are NOT shown | 5 (2 / 3) | 3 (`0000-0001-7024-9790` x3 sides, `0000-0001-7115-5390`, `0000-0001-5206-3909`) |
| `claimed_work_dois` | `work_dois` (relationship `self`), normalised. One value is shown as `11589/246923 [invalid]` | 2 (2 / 0), with 16 and 51 DOIs | 2 (`0000-0001-7115-5390`, `0000-0001-5206-3909`) |
| all other columns (position, coauthors, title, venue, DOI, OpenAlex, DBLP pid, URLs, ...) | none; empty for ORCID person sides | 0 | - |

- **What applies:** the existing ORCID terms record in the manifest, `datasets.orcid.inputs[orcid-api-candidates].terms_record` ("ORCID Public APIs Terms of Service, accepted by the human for this non-commercial course project, 2026-11-08"; evidence `orcid-public-client-tos`). Its minimisation (`datasets.orcid.privacy`) also applies, together with the 2026-11-09 ruling above (local reuse for this review only, no new acquisition, no extra fields, no broader public redistribution).
- The queue adds no ORCID field beyond the minimised sample. It drops the employment organisation identifiers.

## 6. Labelling files: where they go

**Never edit the files in this directory.**
- The label reader loads the queue only if every file still matches the SHA-256 in `queue-manifest.json`, so an edited CSV here makes the queue unusable.
- `validate_review.py` fails if this directory gains, loses or changes any file.

Work on a COPY of the CSV, saved outside `datasets/review/`.

**Location (human ruling, 2026-11-09):** label files stay OUTSIDE the repository, in the human-owned directory `/home/logan/scholarchain-evidence/er-review-v1-labels/`. No agent owns, creates or edits them.
- **Later:** after the policy freeze and the held-out evaluation, the human may record the reviewed labels under `docs/agent-runs/phase-05/`, but only by explicit instruction.
- **Before then:** held-out labels must not be committed or exposed during policy development.
- Suggested names:
  - `er-review-v1.calibration.labels.<reviewer>.csv`
  - `er-review-v1.held-out.labels.<reviewer>.csv`
- The reader accepts any path; it does not depend on a fixed name.
- After finishing a file, record its SHA-256 (`sha256sum <file>`). That value is part of the gold-set version.

## 7. Labelling instructions for the human reviewer

### 7.1 Columns and exact vocabulary (as `Labels.validate` accepts them)

| Column | Required when the row is labelled | Allowed values | When the row is unlabelled |
|---|---|---|---|
| `label` | yes | exactly `SAME`, `DIFFERENT` or `UNSURE` (upper case; `same`, `YES`, `MATCH`, `0`, `NOT_SAME` are rejected) | blank |
| `uncertainty` | yes | `1` (sure), `2` (somewhat unsure), `3` (unsure) | must be blank |
| `reviewer` | yes | your reviewer identity: a stable, non-empty name or pseudonym, the same in every file (for example `logan-loch`). Do not use an e-mail address | may be blank |
| `reviewed_at` | yes | a date `YYYY-MM-DD` (for example `2026-11-09`) or an ISO-8601 date-time (for example `2026-11-09T14:30:00Z` or `2026-11-09T09:30:00-05:00`) | must be blank |
| `notes` | no | free text. Do not add personal data beyond what the row shows | - |

**Rules the reader enforces.** Any violation rejects the WHOLE file:
- The header row must contain `review_pair_id`, `label`, `uncertainty`, `reviewer`, `reviewed_at` and `notes`, each exactly once. Keep the header unchanged.
- Do not edit `review_pair_id`. Keep `entity_kind` unchanged; if the column is present it must match the queue.
- Every row must have as many cells as the header (47). Do not add or delete columns.
- Each `review_pair_id` must belong to the queue AND to the split of the file. Calibration ids go only in the calibration labels file.
- No duplicate rows.
- A blank `label` means "unlabelled". The pair is reported as unlabelled, never as a negative. You may leave rows unlabelled or delete them; keeping all rows is recommended.
- The file must be UTF-8 (a BOM is fine), comma-separated, LF or CRLF line ends, with quotes as in RFC 4180.

**Spreadsheet cautions:**
- Spreadsheets may silently reformat `reviewed_at` (for example to `11/9/2026`). That is rejected. Format the `reviewed_at` and `uncertainty` columns as text before typing, or type the date in a plain-text editor.
- Save as "CSV UTF-8" (comma-separated). Do not save as `.xlsx` or with semicolons.
- Context cells that begin with `'` are neutralised source text. They are not read by the label reader, so it does not matter if the spreadsheet changes them. Only `review_pair_id`, `entity_kind` and the five label columns are read.

### 7.2 What the labels mean

Judge each pair only from the context in its row: names, position and team size, coauthors or authors, title, year, venue, identifiers, affiliations, ORCID-claimed work DOIs and URLs. You may look up the public record (the DOI, dblp or ORCID pages) when the row is not enough; say so in `notes`. Do not look at the JSONL or at any score or decision.

**Binding human ruling (2026-11-09, second):**
- **The unit is the publication object.** Identifiers and venue labels are evidence, not infallible truth.
- **The resolver's policy is PROVISIONAL** (threshold set `p0r6` current, provisional, not ratified). Your labels must reflect YOUR judgement of the evidence, never the resolver's rules, classifications or outcomes.
- Fill only the five label columns `label`, `uncertainty`, `reviewer`, `reviewed_at` and `notes` (section 7.1). Keep the file a UTF-8 CSV, leave the header unchanged, and leave every other column untouched.

**RESEARCHER pairs** (`entity_kind` = `RESEARCHER`; each side is an author position on a DBLP or source record, or an ORCID person record):
- **SAME:** both sides denote the same real person (binding human ruling, 2026-11-09). This holds even across different papers and different name spellings (initials, transliteration, a homonym suffix such as `0001`).
- **DIFFERENT:** they are two different people.
- **UNSURE:** the evidence is insufficient to decide.
- **Identifiers shown in the row are source assertions, not ground truth.** Sources can disagree: different ORCIDs for one author position, a misattributed ORCID. Check whether names, coauthors, the work and affiliations agree with the identifier. When the context contradicts an identifier, label by your judgement of the person and note it (for example `ORCID conflict; same position and coauthors`). When an identifier decides it for you, note that too (for example `decided by shared ORCID`).
- Two different positions in one author list are evidence, not proof. Check whether one source dropped or reordered an author.

**WORK pairs** (`entity_kind` = `WORK`; each side is a DBLP work or a source work record). These definitions follow the binding human ruling of 2026-11-09 (second):
- **SAME:** the same publication object.
  - Different arXiv revisions of one base identify the same preprint (`2301.00001v1` vs `v2`; a DataCite DOI `10.48550/arXiv.<id>` names that arXiv id).
  - Duplicate catalogue records of the same publication are SAME.
- **DIFFERENT:** any of the following:
  - different works;
  - an EVIDENCED preprint versus its published article;
  - a conference paper versus its extended journal article.
- **UNSURE:** the evidence is insufficient.
- **Different publisher DOIs:** label what the source evidence shows, and write a note explaining a suspected metadata error or version relationship. The resolver treats such pairs as CONFLICT automatically; your label is independent of that.
- **An arXiv record versus a preprint-server-DOI record is not automatically different:** both may describe the same preprint.
- **Year or venue disagreement alone** is neither proof of sameness nor proof of distinct versions.
- er-review-v1 contains no arXiv identifier, no preprint and no version pair (section 4).

**`VERSION:` notes are explanatory only.** You may start a note with `VERSION:` to explain a version judgement (for example `VERSION: arXiv preprint vs KDD paper`). Such a note never changes, overrides or excludes your label:
- the metrics use the `label` column exactly as you wrote it;
- the validator raises no `VERSION:` finding.

The earlier rule that turned a `VERSION:` row into UNSURE / 3 is withdrawn.

**UNSURE is never DIFFERENT.**
- UNSURE pairs are excluded from precision, recall and F1, and are reported separately as counts and rates (SPEC 14). Use UNSURE whenever you cannot decide. Do not default to DIFFERENT.
- `uncertainty` grades your confidence in the label you gave: `1` sure, `2` somewhat unsure, `3` unsure. With `UNSURE` normally use `3`. A `SAME` or `DIFFERENT` with uncertainty 2 or 3 is still counted as SAME or DIFFERENT.

### 7.3 Order of work: calibration first

1. Copy `review-calibration.csv` to the labels location (section 6) under the calibration name, and label the COPY. Label the calibration split completely (or as far as you intend) first.
2. Record its SHA-256 (`sha256sum <file>`). Policy development may read only this file, through `Labels.readCalibration`.
3. Once a policy has been frozen on a calibration labels file, do not change that file. The frozen-policy record contains its SHA-256. Corrections go into a new file with a new SHA-256, which is a new gold-set version.

### 7.4 Held-out: sealed

- The SPEC says the human labels BOTH files (SPEC 13.6). Held-out labels are reached only through an `Evaluation.VerifiedFreeze` (current source, ER-6, SPEC 24.11 m-4):
  - `Labels.readHeldOut(queue, path, VerifiedFreeze)` returns only `HeldOutCompleteness`: queue version, labels SHA-256 and per-kind pairs / labelled / unlabelled. It never returns a label.
  - The full held-out labels are read only by `Labels.readHeldOutLabels`, which is private to the module. Its only caller is `Evaluation.evaluateHeldOut`, the single logged held-out evaluation, which writes a report and an append-only log entry.
  - Only `Evaluation.verifyFreeze` can create a `VerifiedFreeze` (current source, ER-5; SPEC 13.6, 22.1, 24.1).
  - A `FrozenPolicy.Verified` no longer unseals anything: the `readHeldOut` overload that takes one always refuses.
  - Both the held-out evaluator and `ValidateLabels --split held-out` use `verifyFreeze`. It repeats EVERY freeze precondition against the actual files and requires all of the following:
    - The freeze file is `er-policy-freeze-v3` (written create-only by `EvaluationMain freeze`). Its policy descriptor equals the one recomputed now from the two current policy configs and the adjudicator model version.
    - Its record verifies against the current combined policy version and digest and this queue version (`FrozenPolicy.verify`).
    - The calibration labels file has the frozen SHA-256, passes the calibration reader and has at least one label.
    - The calibration report has the frozen SHA-256 and is an `er-evaluation-report-v3` CALIBRATION report of this queue, built from exactly those labels.
    - The code identity equals the running code. The method is `er-code-digest-v3` (ER-7; v1 and v2 records are refused): the TOOL computes digests from the classes actually loaded, over the module, the whole `scholarchain/core/` tree (every core package), the library jars and the configuration resources (`reference.conf` and similar). Every hashed module and core class must resolve to exactly one classpath location; class shadowing fails closed. The caller's code revision and tree state are recorded but do not make the binding.
    - The held-out evaluation also requires the ER runs to record an attested `clean` tree.
  - The freeze also binds the held-out log `held-out-evaluations.jsonl` in the freeze file's own directory. There is no `--log-dir`. A freeze file that is copied or moved away from its log is refused. One freeze per queue version and one held-out evaluation per freeze remain human rules (SPEC 22.3).
  - So held-out labels stay sealed in code until a policy is frozen on real calibration labels. ER-1 shipped a stub that always refused; ER-2 and ER-3 used earlier freeze schemas.
- Recommended: do not open `review-held-out.csv` until the calibration labels are complete. Then label a COPY of it at the labels location under the held-out name.
- Keep the held-out labels file sealed in `/home/logan/scholarchain-evidence/er-review-v1-labels/`:
  - outside the repository and not committed;
  - not shown or given to any agent session during policy development;
  - not used to adjust the policy or thresholds.

  Record its SHA-256 when it is done.
- It is read once, after the policy is frozen, for the reported held-out result. Held-out labels never feed back into the policy.
- Whether the held-out labels are made before or after the freeze is the human's choice. Both keep them sealed.

### 7.5 Checking a labels file

**Validator:** entity-resolution-engineer's read-only CLI `scholarchain.entityresolution.review.ValidateLabels` (SPEC 13.6). This description is taken from the uncommitted source as of 2026-11-09 after ER-7; both files are unchanged since ER-6 (`ValidateLabels.scala` SHA-256 `1da7460d11078c5aa9b9e56542d4f5b6423a777d2e746e682e836078595a081e`, `Labels.scala` `07d5ba24…103b`). The held-out output is unchanged by ER-6: completeness counts and aggregate finding counts only. The module is uncommitted, so check SPEC 13.6 for the current arguments before relying on them.

What it does:
- It writes nothing and exits nonzero on any finding. On success it ends with `labels file valid`.
- It never prints a per-pair label.
- **Calibration output:**
  - per entity kind: pairs, labelled, unlabelled, SAME, DIFFERENT and UNSURE, each counted as labelled;
  - the labels-file SHA-256 and queue version;
  - every finding as a row-specific `FINDING: ...` line, so you can fix the file.
- **Held-out output:**
  - per entity kind, ONLY pairs, labelled and unlabelled, followed by "(label distribution sealed)". The SAME / DIFFERENT / UNSURE distribution is never printed;
  - the labels-file SHA-256 and queue version;
  - findings ONLY as aggregate counts by type, for example `HELD_OUT labels file: 2 finding(s) of type DATE_INVALID`. There is no row number, pair ID or cell value. You locate the problem in your own file.
  - The finding types are: `FILE_UNREADABLE`, `NO_HEADER`, `COLUMN_MISSING`, `COLUMN_DUPLICATED`, `CELL_COUNT`, `UNKNOWN_PAIR`, `OTHER_SPLIT`, `DUPLICATE_ROW`, `ENTITY_KIND_MISMATCH`, `UNCERTAINTY_OR_DATE_WITHOUT_LABEL`, `LABEL_NOT_IN_VOCABULARY`, `UNCERTAINTY_INVALID`, `REVIEWER_MISSING`, `DATE_INVALID`.

`<queueDir>` is this directory (`datasets/review/er-review-v1`) or the frozen original. `<labelsCsv>` is your labels file outside the repository (section 6). The labels path is always an argument; the tool never creates it.

Calibration:

```
entityResolution/runMain scholarchain.entityresolution.review.ValidateLabels datasets/review/er-review-v1 <labelsCsv> --split calibration
```

Held-out. It is refused unless all six options are given and `Evaluation.verifyFreeze` passes (section 7.4). Even then it prints completeness counts only, and findings never reveal a label value:

```
entityResolution/runMain scholarchain.entityresolution.review.ValidateLabels datasets/review/er-review-v1 <heldOutLabelsCsv> --split held-out --freeze <dir>/<freeze.json> --researcher-config modules/entity-resolution/policy/er-resolution-v1.p0r6.researcher.conf --work-config modules/entity-resolution/policy/er-resolution-v1.p0r6.work.conf --adjudicator-model none-unavailable --calibration-labels <calibrationLabelsCsv> --calibration-report <calibrationReport.json>
```

About the held-out arguments:
- `--freeze` is the freeze file in its ORIGINAL directory, next to its `held-out-evaluations.jsonl`. Do not copy or move it.
- `--calibration-labels` and `--calibration-report` must be the exact files the freeze was made from (same SHA-256).
- Use the `p0r6` configs (SHA-256 `3df703b6…f4ee` researcher, `27fb48bc…1b85` work). The `p0`, `p0r2`, `p0r3`, `p0r4` and `p0r5` files are retired: they are kept byte-identical as history, and every loader refuses them in any casing.
- `--adjudicator-model none-unavailable` is required. Under SPEC 25.5 (ER-7), `freeze`, `verifyFreeze` and held-out evaluation refuse any other adjudicator model, and they refuse runs that did not record the `Adjudicator$Unavailable$` implementation.

How the commands are run:
- They are sbt commands. Agent sessions run them only through the orchestrator's isolated sbt wrapper.
- The human may run them in their own terminal: `sbt "entityResolution/runMain scholarchain.entityresolution.review.ValidateLabels ..."` from the repository root.
- `--split calibration` takes no other option.
- Options are `--name value` pairs. Each may appear once, and unknown options are findings.

Before validating a held-out file:
- Do not validate held-out labels before a policy has been frozen.
- Do not hand the held-out file to an agent session for validation; run it yourself, or let the orchestrator do it only after the freeze.
- `--adjudicator-model` must be the model version the ER runs used (currently `none-unavailable`). The freeze descriptor includes it.

**`VERSION:` notes (current source):** explanatory only (section 7.2).
- `Labels.effectiveLabel` returns your label unchanged.
- `Labels.versionRuleFindings` is always empty.

Any finding rejects the whole file. Checking the rules of 7.1 before you run the validator saves round trips:
- header unchanged and 47 cells per row;
- only `SAME` / `DIFFERENT` / `UNSURE`;
- `uncertainty` 1-3, `reviewer` and `reviewed_at` set on every labelled row;
- `uncertainty` and `reviewed_at` blank on every unlabelled row;
- no duplicated or foreign `review_pair_id`.

## 8. Validation (dataset-engineer)

```
python3 -I datasets/scripts/validate_review.py
python3 -I datasets/scripts/validate_manifest.py --mode structural
(cd datasets && sha256sum -c checksums/SHA256SUMS)
```

`validate_review.py` checks:
- the exact file set (any extra file, including a labels file placed here, fails);
- every SHA-256 against the manifest entry and against `queue-manifest.json`;
- the JSONL schema, vocabulary, ordering and provenance;
- the per-stratum and per-cell counts;
- the split invariant;
- the CSV encoding, quoting, header, row order, blank label columns, and the context cells against the JSONL.

`validate_manifest.py --mode strict` runs it too.
