# ScholarChain evidence archive (redacted, text only)

**Status of this archive: DRAFT built on 2026-11-30 by documentation-engineer outside the repository.** A human proposed it (report 35, section 5) and approved building it on 2026-11-30. It is meant for `docs/evidence-archive/` only if the human chooses to place it there. Human decisions D1 (repository visibility) and D2 (submitted contents) are **undecided**. Including a file here does not mean it will be submitted, and it does not mean the file is accepted.

## Purpose

The README draft, final-report draft and video-outline draft cite evidence that lives on the author's machine, outside the repository. A grader cannot open those paths. This archive holds redacted text copies, excerpts and checksums of that evidence. `INDEX.md` maps each cited claim to the archive file that supports it.

## Status vocabulary

Every INDEX row carries one of these labels:

| Label | Meaning |
|---|---|
| **ACCEPTED** | Evidence for a phase that passed a human gate and is on `main` at `00e109a` (Phases 1-7). Phases 6 and 7 were accepted WITH RECORDED DEVIATIONS. |
| **PROVISIONAL** | Evidence for work that is built but not ratified: Phase 8 (`5a92f1e`) and the Phase 9 candidates (FREEZE-01..05). Phase 9 benchmark results are also **SYNTHETIC**: an invented world and a scripted model. |
| **HISTORICAL** | Records of the unaccepted Phase 6 scope-expansion work (M18-M26), its 2026-11-24 deployment, live queries, recordings, teardown and cost snapshot. These records show that older, unaccepted code ran. They validate nothing in the current code. |
| **NOT MET** | A requirement the submission does not satisfy. Some rows record an absence, so no file can support them. |

INDEX rows can also carry these qualifiers:

| Qualifier | Meaning |
|---|---|
| **SECONDARY RECORD** | The row cites an orchestrator-written report rather than raw output. Those excerpts are under `records-excerpts/`. They are context, not primary evidence. |
| **REFERENCE** | The cited item is not evidence of a result (course material, instructor-guidance records). Only its sha256 is recorded. |
| **UNSUPPORTED AS WORDED** | The archived evidence does not support the claim as the draft words it. The row's note says what the evidence does show. |

## What is included

| Folder | Contents |
|---|---|
| `checks/` | Phase 7 full check 02 and Phase 9 full checks 01-08. Small metadata files are complete. Each log over 100 KB is an EXCERPT: the header records the exit code and the start and end times, followed by every line matching the summary regex and the last 60 lines. Each such log also has a HASH-ONLY row. |
| `diagnostics/` | `fork-diag-01-spark` and `fork-diag-01-er`, complete. Every file is under 100 KB. |
| `benchmarks/` | Phase 9 benchmark runs 01-04: run metadata, `out/summary.txt`, `out/summary.json`, `out/manifest.json` and `SHA256SUMS`, all complete. The per-case `out/results/*.json` files are HASH-ONLY: their sha256 values are in each copied `SHA256SUMS`. One exception is `benchmark-run-04-v2/out/results/unsup-001.json`, copied complete because the video outline cites it. PROVISIONAL, SYNTHETIC. |
| `aws-phase6-j5/` | The J5 EMR Serverless run: its archive manifest, run record, run summary, export manifest, inventory and `SHA256SUMS`; its post-check results; and the logical-row comparison and manifest-check outputs. The roughly 600 MB of data files are HASH-ONLY through the copied `SHA256SUMS`. |
| `aws-phase6-emr-other-jobs/` | The post-check `checks.txt` of EMR jobs J1, J2, J3 and J4b, which hold the list-price cost lines. |
| `aws-phase7/` | Phase 7 live fixture suites, the J5 live load, the read-back verification, the Neptune probe, the Neptune manual stop, the storage verifications and the apply 02 record. Small text files are complete. Live configuration files, identity captures, plan data and outputs are not copied; each folder's seal has a HASH-ONLY row. |
| `terraform/` | Terraform plan and apply **summary lines only** (`Plan:`, `Apply complete`, `Destroy complete`, `No changes`). A full plan is never copied. Storage plan 01 (776 MB folder) has only its seal recorded. |
| `aws-phase8/` | Phase 8 preflight 01 (run info and the Titan quota extracts) and probe 01. The caller-identity captures are not copied. |
| `historical-m26/` | HISTORICAL. The live-query ledger and ledger chain; the q04 response, explain and evidence bodies and status files; the q01 and q03 response bodies; and the 2026-11-24 closing hand-off with the teardown record. |
| `costs/` | The 2026-11-25 Cost Explorer snapshot record. These are ESTIMATES, not a bill. |
| `records-excerpts/` | Line-range or section excerpts of the orchestrator running logs and reports that the drafts cite. Secondary records. |

The recordings, the course README, the Phase 4 output archive, the drafts and several evidence seals appear only as HASH-ONLY rows in `MANIFEST.tsv`.

## What is not included, and why

- **Video files.** The four 2026-11-24 screen recordings are recorded by sha256 only. Their contents are not verified.
- **Large data and plan files.** This covers the J5 Parquet data and logs, the benchmark per-case outputs, full Terraform plans, the Terraform provider binary and the 833 KB J5 bucket listing.
- **Possible credential material and dedicated identity captures.** This covers Terraform state, `.tfvars`, saved plans, live-suite `.conf` files, `assumed-identity`/`sts`/caller-identity captures, HTTP request headers, curl metadata, `intent.json` and `pre/*` deployment descriptions. They are not copied at all, not even redacted. Logs that echo identity are copied, with the ARNs and the account id redacted. Examples: `presence-preflight.log`, `broker.log`, and the `createdBy` field of the J5 job JSON.
- **Third-party personal data and private course communication.** One record of Teams exchanges between the instructor and other students is recorded as HASH-ONLY only. Two lines quoting instructor guidance from those transcripts are withheld from the report-03 excerpt. See `REDACTION.md`, "Content withheld for third-party privacy".
- **The accepted on-main phase records** (`docs/agent-runs/phase-01` .. `phase-07`). These are already in the repository, so they are referenced by repository path in `INDEX.md` and not duplicated.
- **The fork-repro-01 diagnostic.** It was still running when this archive was built, so it was excluded.

## Redaction

Every copied or excerpted file passed through one deterministic script. `REDACTION.md` gives the rules, the script's sha256, the per-rule counts and the final scan result. Redaction changes bytes:
- A **COMPLETE-REDACTED** file is the whole original with only the redaction substitutions applied. Its `archive_sha256` therefore differs from `original_sha256` whenever `redaction_count > 0`.
- Hash chains and checksum files inside the archive (for example the live-query ledger's `prev` fields, or a copied `SHA256SUMS`) describe the **originals**. They will not verify against redacted copies.
- **Copied checksum lists have redacted path names as well.** Every `SHA256SUMS`, `inventory.tsv` or similar list copied from an original folder has its file names redacted too. For example, an EMR job-run id inside a Spark event-log name becomes `<RESOURCE_ID:n>`. Such a list describes the originals line by line: each hash belongs to the original file at the original (unredacted) path. It cannot be checked with `sha256sum -c` against this archive. Only this archive's own top-level `SHA256SUMS` verifies here.

## File kinds (`MANIFEST.tsv`)

| Kind | Meaning |
|---|---|
| COMPLETE-REDACTED | The whole original file, redacted. No header is added. |
| EXCERPT | Selected lines, redacted. A header states the source, its sha256 and line count, and exactly which lines were taken. Each line keeps its original line number as `[LNNNN]`. |
| HASH-ONLY | Nothing copied. The row records the original path, sha256 and size. `archive_path` is `-`. |
| AUTHORED | Index files written for this archive: `README.md`, `INDEX.md`, `REDACTION.md`. `original_path` is `-`. |

No file in this archive is a SUMMARY: nothing was paraphrased.

## How to verify

1. **Archive integrity:** from this directory, run `sha256sum -c SHA256SUMS`. It covers every file except `SHA256SUMS` itself.
2. **Per-file provenance:** `MANIFEST.tsv` gives, for each file:
   - its original path. The home directory is shown as `<HOME>`, and resource ids in a path are redacted the same way as content.
   - the original's sha256 and the archive copy's sha256;
   - its size and its redaction count;
   - a separate `note` column. When a HASH-ONLY seal row says "seal also copied as COMPLETE-REDACTED", the same original is also present as a redacted copy; the HASH-ONLY row records what that seal covers.
3. **Against the originals** (the human only): substitute the home directory for `<HOME>`, then run `sha256sum <original_path>`. The result must equal `original_sha256`. The originals are retained privately by the author, unchanged: this build only read them.

## Originals

The originals stay in the author's private evidence folders and are unchanged. This build opened them read-only. It never moved, modified or re-permissioned them. They are available on request, subject to the redaction concerns above.
