# Redaction record

## Script

| File (author's tools directory, not part of the archive) | sha256 |
|---|---|
| `redact.py` (the rules) | `3b5ab19affa96062238ff68d4b84a820c2f94495020c1d542bee40c19fb8dd3e` |
| `build.py` (selection, excerpts, manifest) | `0d59d6ed5830d00dc19d7f92042b9ce3e5b4e550fd7832e7f9d53c755b81694a` |
| `scan.py` (independent final scan) | `e249aa85458d5a008073c175be77b9e0eb8600732e7c084f62ffbedcad37d130` |

The scripts were run as `python3 -I <script> <archive-dir>`. The tools directory also holds the private resource-id mapping and is not published.

## Order of application

1. **Kept tokens are protected first.** Every run of 32 or more hex characters (sha256 and md5 values) and every UUID (run ids `run-<uuid>`, query ids `qry-<uuid>`, request ids) is set aside, so that no rule can alter it.
2. **Rules R1-R10 run in the order below** on the rest of the text.
3. **The kept tokens are restored.**

Kept by design: run ids (`run-...`, `p6emr-...`), query ids (`qry-...`), request ids, sha256 values, timestamps, counts and test names.

## Rules and replacement counts (whole archive)

| Rule | Matches | Replacement | Count |
|---|---|---|---|
| R1a-presigned-url | an http(s) URL carrying an `X-Amz-*` query parameter | `<REDACTED>` | 0 |
| R1b-x-amz-param | a bare `X-Amz-Signature/Credential/Security-Token/SignedHeaders/Date/Algorithm/Expires/Content-Sha256=` parameter | `<REDACTED>` | 0 |
| R1c-auth-header | the value of an `Authorization`, `Cookie`, `Set-Cookie`, `X-Amz-Security-Token` or `X-Api-Key` header line | `<REDACTED>` | 0 |
| R1d-token-field | the value of a JSON token, secret-key or password field | `<REDACTED>` | 0 |
| R1e-token-assign | the value of an `aws_session_token=` or `aws_secret_access_key=` style assignment | `<REDACTED>` | 0 |
| R1f-bearer | a `Bearer` token | `Bearer <REDACTED>` | 0 |
| R2-arn | any ARN | `arn:aws:<service>:<region>:<ACCOUNT_ID>:<REDACTED>`; the service and region are kept, and the account and resource are removed | 34 |
| R3-email | an e-mail address | `<EMAIL>` | 0 |
| R4a-winhome | the author's Windows user directory under `/mnt/c/Users/` | `<WINHOME>` | 3 |
| R4b-home | the author's Linux home directory under `/home/` | `<HOME>` | 196 |
| R5-resource-id | AWS resource ids: EC2/VPC style (`i-`, `eni-`, `vpc-`, `subnet-`, `sg-`, `vpce-`, `rtb-`, `igw-`, `nat-`, `acl-`, `vol-`, `snap-`, `ami-`, `lt-`, `eipalloc-`, `tgw-`, `mi-`, `pl-` + 8-17 hex); EMR cluster `j-` ids (10 or more uppercase alphanumerics; the 16-char cap of the first build missed a 19-char id, corrected 2026-11-30); EMR Serverless application and job-run ids (`00` + 14 chars); Neptune/RDS `cluster-`/`db-` resource ids and endpoint suffixes; AKIA/ASIA key ids | `<RESOURCE_ID:n>`. Boundaries are alphanumeric lookarounds, not `\b`: `_`, `/`, `.`, `-` and punctuation all count as boundaries. The first two builds used `\b`, which missed ids glued to `_` (e.g. `eventlog_v2_<id>`); this was corrected 2026-11-30. After the regex pass, every id already in the private map is also replaced wherever it occurs as a raw substring. Numbering is consistent across the whole archive. The private mapping stays in the tools directory and is never copied here. | 420 |
| R6a-ipv4 | a non-loopback IPv4 address, with an optional /prefix. Kept: the IPv4 loopback addresses 127.0.0.1 and 127.0.1.1 and the any-address 0.0.0.0. Version-string exception: x.y.z.w directly followed by `+N`, `-suffix` or `/path`, or preceded by `@`, `Java ` or `version `, is a JDK or kernel version and is kept | `<IP>` | 119 |
| R6b-ipv6 | a non-loopback IPv6 address (the IPv6 loopback address is kept) | `<IP>` | 11 |
| R7-12-digit | **any** standalone 12-digit number (not adjacent to another digit) | `<ACCOUNT_ID>` | 84 |
| R8-name | the author's personal name and OS user name (case-insensitive) | `<USER>` | 41 |
| R9-support-case | AWS Support case numbers. Inside any clause that starts with the word `case` or `cases` (up to the next newline, `.`, `;` or `|`), **every** standalone run of 10 or more digits is replaced, so `cases N and N` loses both numbers. Every case number seen is then also replaced as a literal substring anywhere in the file. Account-linked; treated as personal. **HUMAN DECISION pending** | `<SUPPORT_CASE>` | 4 |
| R10-project-domain | the author's personal project domain (registrar-held API host) and any subdomain of it. **HUMAN DECISION pending**: the human may choose to keep the domain | `<PROJECT_DOMAIN>` | 5 |
| **total** | | | **917** |

The same rules were applied to **path strings**: the `original_path` values in `MANIFEST.tsv` and the EXCERPT headers, and the archive file names. In archive file names, a placeholder is written in a filesystem-safe form, for example `RESOURCE_ID-2` for `<RESOURCE_ID:2>`. Path replacements are counted separately and are not in the table above: R4a-winhome 4, R4b-home 521, R5-resource-id 6.

## Earlier misses (disclosed; the earlier ZERO HITS claims were wrong)

The first three builds of this archive each reported a ZERO HITS scan. **Those claims were wrong.** The scans had the same blind spots as the rules. Independent review found three misses, all corrected on 2026-11-30:

1. **EMR cluster id longer than 16 characters.** R5 and the scan capped `j-` ids at 16 characters, and the id had 19. It appeared in one records excerpt. Fix: no upper bound.
2. **Ids glued to `_`.** R5 and the scan used `\b`, and `_` is a regex word character. An EMR Serverless job-run id stayed in clear 140 times, in copied `SHA256SUMS` and `inventory.tsv` path names (`eventlog_v2_<id>`). Fix: alphanumeric lookarounds; a literal pass for known ids; a raw-substring scan of known ids over contents and file names.
3. **AWS Support case numbers in a plural clause.** R9 only matched `case N`. The phrase `cases N and N` in `records-excerpts/p9-03-submission-appendix-DRAFT.EXCERPT.txt` (original line 165) kept two 15-digit case numbers. Fix: clause-wide R9; a literal pass; a scan for any standalone 13+ digit run (with listed exceptions); a raw-substring scan for known case numbers.

## Content withheld for third-party privacy

- `records-excerpts/p6w-73-requirements-reconciliation.EXCERPT.txt` was **removed**. The record contains private Teams exchanges between the instructor and other students, with their names. It is now a HASH-ONLY row only; no text is copied.
- `records-excerpts/p9-03-submission-appendix-DRAFT.EXCERPT.txt`: original lines 167-168 are **withheld**. They quote instructor guidance taken from private Teams transcripts. The excerpt header and the gap marker say so.
- A whole-archive search found no other student names, instructor names, Teams transcript quotes or private-message content. The search covered the words Teams, instructor, professor, student, classmate, transcript and chat, plus capitalised name pairs. Researcher names in benchmark, query and Spark outputs come from the public DBLP bibliography or the invented synthetic world SW-1, and are kept. **HUMAN DECISION pending** on whether any of them should also be withheld.

## Conservative defaults awaiting a human decision

Each of these is applied now, and the human may reverse it:
- **R5:** EMR ids are redacted. **HUMAN DECISION pending**: the drafts print the J5 job-run id and an EMR cluster id in clear.
- **R7:** every standalone 12-digit number is redacted. **HUMAN DECISION pending**
- **R8:** the author's name is redacted. **HUMAN DECISION pending**: the README names the author anyway.
- **R9:** support case numbers are redacted. **HUMAN DECISION pending**
- **R10:** the project domain is redacted. **HUMAN DECISION pending**
- **Third-party content:** the content above is withheld. **HUMAN DECISION pending**

## Known over-redactions (conservative by design)

- **R7** replaces every standalone 12-digit number, not only account ids. In this archive every R7 match before redaction was the same value, the account id embedded in bucket names, ARNs, identity fields and hostnames. The rule would also hit an unrelated 12-digit number.
- **R6a** also redacts a few version-like 4-part numbers that do not fit the version-string exception. Example: the Neptune engine-version list in `aws-phase7/p7-storage-verify01-completion-*/presence-preflight.log` (four-part engine versions 1.1.x.x to 1.5.x.x) now reads `<IP>`.
- **R6b** also redacted three random MAC-like byte strings in Spark warnings (`aws-phase6-j5/compare/*.log`).
- **R5** replaces EMR Serverless job-run and application ids. The drafts quote the J5 job-run id in clear. Here it is `<RESOURCE_ID:2>` (application: `<RESOURCE_ID:1>`).
- **R8** replaces the author's name and OS user name. This includes the host name in `host-context.txt` and an IAM user name, which R2 had already removed with its ARN.

A redacted JSON file can become syntactically different (for example, a bare 12-digit number becomes `<ACCOUNT_ID>`). Hash chains and checksum lists inside the archive refer to the originals.

**Copied checksum lists (`SHA256SUMS`, `inventory.tsv`, ...) have redacted path names.** They describe the originals line by line: each hash belongs to the original file at its original, unredacted path. They cannot be verified with `sha256sum -c` against this archive. Only the archive's top-level `SHA256SUMS` verifies here.

## Not copied at all (excluded before redaction)

Terraform state, `.tfvars`, saved plans and plan JSON; live-suite `.conf` files; `assumed-identity`, `sts.*` and caller-identity captures; HTTP `*.headers` and `*.curl-*` files; q04 `intent.json`, `summary.txt` and `pre/*`; the J5 `aws/` API captures and data files; the 833 KB bucket listing. The build refuses any `.env*`, `*.tfstate*`, `*credentials*`, `*.pem`, `*.key` or `id_rsa*` source name and any `fork-repro-01` path.

## Final scan

`scan.py` re-checks archive files with its own patterns, independent of `redact.py`. The result below covers every file present when this record was written: all content files, `README.md`, `INDEX.md` and this file. `MANIFEST.tsv` and `SHA256SUMS` are written afterwards and scanned again with the same script, and the build fails on any hit. The patterns are:
- 12-digit numbers outside protected hex/UUID tokens;
- ARNs with any account or resource;
- every R5 resource-id family, plus AROA/AIDA ids;
- non-loopback IPv4 and IPv6;
- e-mail addresses and home paths;
- presigned / `X-Amz-*` parameters, Authorization/Cookie values, token/secret JSON values and Bearer tokens;
- the author's name and user name;
- EMR cluster `j-` ids of any length, generic `prefix-UPPERALNUM` ids, bare uppercase-alphanumeric tokens of 17+ chars (timestamps excepted), ECS task ids after `task/`, and AWS Support case numbers;
- `amazonaws.com` host names with a numeric label;
- any standalone run of 13 or more digits. Explicit exceptions, all checked by preceding text: the `"epoch_ms":` and `"post_start_ms":` JSON fields of the live-query ledger (epoch milliseconds), `price list version ` (an AWS price-list timestamp) and `captured at load ` (an sbt epoch-millisecond value);
- raw-substring checks over contents **and file names** for every known resource id (private map), every known support case number and the project domain;
- every pattern applied to file names;
- private-key blocks.

```
files scanned: 435 | known ids checked as raw substrings: 16
12-digit number                                              0
ARN with real account or resource                            0
EC2/VPC-style resource id                                    0
EMR cluster id j-                                            0
generic prefixed uppercase-alnum id (timestamps excepted)    0
bare uppercase-alnum token >= 17 chars (not a timestamp)     0
ECS task id after task/                                      0
AWS support case number                                      0
EMR Serverless 00.. id                                       0
Neptune/RDS resource id                                      0
access key / principal id                                    0
IPv4 (non-loopback)                                          0
IPv4 any (incl. version-string exception, informational)     328
IPv6 (non-loopback)                                          0
email address                                                0
Linux home path                                              0
Windows home path                                            0
presigned URL / X-Amz-* param                                0
Authorization/Cookie header value                            0
token/secret JSON value                                      0
Bearer token                                                 0
personal name / OS user                                      0
amazonaws.com host with digits-only label                    0
private key block                                            0
standalone 13+ digit run (listed exceptions only)            0
known value (resource id, support case, domain) as raw substring (contents) 0
known value (resource id, support case, domain) as raw substring (file names) 0
any pattern above matched in a file name                     0
RESULT: ZERO HITS
```
