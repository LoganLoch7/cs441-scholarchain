# SPEC-P6-SCALE-V2: core contracts for Phase 6 scalability

- Author: domain-engineer. Status: core contract specification; the core code implements sections 0-6. Open questions Q1-Q4 are resolved in section 8. Amended for human authorization HA7 (2026-11-14): checksum side-file names, section 4.4.1 and D8. This document is not a Phase 6 ratification.
- Applies to: `modules/core/**`.
- Binding inputs: human authorization HA5; the Phase 6 consolidated plan (items A1-A5); the checksum decisions and verified AWS facts; the round-3 decisions (pair-reconciliation-v1 kept, COMMUNITY_UNCONVERGED kept). These are recorded in the Phase 6 evidence records (`docs/agent-runs/phase-06`, human-owned, to be recorded at the human gate).
- Not in scope: Spark implementation (spark-engineer), build changes (build-engineer), independent tests under `tests/**` (test-engineer). Sections marked "Spark obligation" state what the producing stage must do. They are requirements on spark-engineer, not core code.
- Frozen and untouched: `logical-content-v1` (`LogicalContentDigest`), `graph-integrity-violation-v1` (`IntegrityViolation`), `export-manifest-v1` (`ExportManifest` and its parts), `graph-edge-v1` (`GraphEdge`, `GraphEdgeId`), `pair-reconciliation-v1`, `label-propagation-v1` semantics, and every golden under `src/test/resources/wire/v1` and `schema/v1`. i01-i08 stay readable with the existing codecs.

Notation:
- `digest(domain, f1, ..., fn)` is the existing `Hashing.digest`: lowercase hex SHA-256 of UTF-8(`domain` NUL `f1` NUL ... NUL `fn`). A field must not contain NUL or an unpaired surrogate (refused).
- The streaming form `Hashing.IncrementalDigest` is byte-identical.
- "dec(n)" is the base-10 ASCII rendering of a non-negative integer with no sign and no leading zeros (`0` for zero).
- "hex64" is 64 lowercase hex characters.

---

## 0. Shared construction: bucketed multiset digest (BMD)

Sections 1, 4 and 5 reuse one construction, parameterised by a *profile*. It is specified once here and implemented once in core (`scholarchain.core.id.BucketedMultisetDigest`).

A profile is:
- `elementDomain`: the domain string of the element hash.
- `bucketDomain`: the domain string of a bucket digest.
- `tableDomain`: the domain string of the final digest.
- `B`: the bucket count. B = 4096 in every profile defined here.

B is part of the profile's version. Changing B, or any domain string, is a new version.

**Input.** A finite multiset of elements. Each element `x` is reduced to its element hash `h(x)`, which is hex64 (how depends on the profile, see sections 1, 4 and 5).

**Step 1: aggregate identical hashes.** Build the map `h -> m(h)` (multiplicity, a Long >= 1). Duplicate elements are therefore never processed one by one beyond this aggregation.

**Step 2: assign buckets.**
- `bucket(h) = Integer.parseInt(h.substring(0, 3), 16)`, in 0..4095.
- In bit terms this is the top 12 bits of the first two digest bytes `d0`, `d1`, read unsigned: `((d0 & 0xFF) << 4) | ((d1 & 0xFF) >>> 4)`.
- The bucket depends only on content. It never depends on sampling, partitioning or order.

**Step 3: bucket digest.** For every non-empty bucket `b`, take its distinct hashes `h_1 < ... < h_k` (ascending code-point order of the hex strings, which equals unsigned byte order of the digests). Then:
- `M_b = m(h_1) + ... + m(h_k)`
- `d_b = digest(bucketDomain, dec(B), dec(b), h_1, dec(m(h_1)), ..., h_k, dec(m(h_k)), dec(k), dec(M_b))`
- An empty bucket has no digest. It is absent from step 4; it is not represented by a constant.

**Step 4: combine (final digest).** Let the non-empty buckets be `b_1 < ... < b_j`. Let `D` be the sum of the `k` values (distinct hashes) and `N` the sum of the `M_b` values (elements). Then:
- `digest(tableDomain, dec(B), dec(b_1), d_{b_1}, ..., dec(b_j), d_{b_j}, dec(D), dec(N))`
- An empty multiset gives `digest(tableDomain, dec(B), "0", "0")`.

**Multiplicity encoding.**
- `dec(m)` with 1 <= m <= Long.MaxValue. 0, negative values, leading zeros and signs are impossible by construction and are rejected by the builder.
- Any Long overflow while summing `M_b`, `D` or `N` is a failure (`Left`), never a wrap-around.

**Injectivity (why framing is unambiguous).**
- Every field is NUL-free, so splitting the hashed byte string on NUL recovers the field list.
- In a bucket digest, the field count `2k + 4` determines `k`. The hashes are fixed-length hex64, and the multiplicities are decimal.
- In the final digest, the field count `2j + 3` determines `j`.
- So two different (bucket -> (hash, multiplicity)) structures always produce different hash inputs. Two different multisets therefore collide only if SHA-256 collides, either in an element hash, a bucket digest or the final digest.

**Builder contract (core API, pure Scala, no Spark).**
- `BucketBuilder(profile, b)`:
  - `add(h: String, m: Long): Either[String, Unit]` requires `bucket(h) == b`, `h` hex64, `m >= 1`, and `h` STRICTLY greater than the previous `h`. A repeated `h` means the aggregation of step 1 was incomplete, which is a failure.
  - `result(): BucketResult(bucket, digest: hex64, distinct: Long, elements: Long)`. A builder that never received an `add` has no result (`Left`).
- `combine(profile, results: Iterable[BucketResult]): Either[String, Digest(value, distinct, elements)]` rejects:
  - a bucket index outside 0..B-1;
  - two results for one bucket (a bucket split across tasks);
  - `distinct < 1`, `elements < distinct`;
  - a malformed digest;
  - overflow.
  
  It sorts results by bucket itself, so the order of arrival is irrelevant.
- `of(profile, hashes: Iterable[String])`: the in-memory reference oracle (steps 1-4). It is used by tests and by small control computations only.
- **Test seam:** builders accept element hashes directly. Tests can therefore construct same-bucket and adversarial inputs from chosen hex64 values without relying on any real collision.

**Spark obligation (distributed evaluation, bounded memory and bounded task size).**
1. Map each row to `h` on executors.
2. `groupBy(h).count()` gives exact multiplicities. Partial (map-side) aggregation collapses a heavily duplicated row before the shuffle.
3. Add `bucket(h)`, `repartition(P, bucket)` for any P with 1 <= P <= B, then `sortWithinPartitions(bucket, h)`.
4. Stream each bucket through `BucketBuilder` (one small row per non-empty bucket).
5. Collect the <= B rows (each about 100 bytes, so at most about 0.4 MiB) to the driver and run `combine`.

Consequences:
- A bucket's work is bounded by its number of DISTINCT hashes. Identical rows (any number) become one (h, m) pair.
- Distinct hashes are uniformly distributed by SHA-256, so the expected work per bucket is D/B. No input pattern short of finding SHA-256 near-collisions on the 12-bit prefix concentrates distinct rows in one bucket.
- The result is independent of P, of partitioning and of executor count. This is a testable invariant.

---

## 1. logical-content-v2 (HA5: approved subject to this specification)

Core object: `LogicalContentDigestV2` (new). `LogicalContentDigest` (v1) stays byte-for-byte unchanged.

### 1.1 Canonical row encoding (identical to v1; v2 changes only the aggregation)

The element of a table row is its **run-independent line** `L`, exactly as in v1. It is produced by `LogicalContentDigest.runIndependentLine(Wire.encode(record))`, after the record has been decoded and validated by its core codec (Spark: `CodecLines`).

Precisely, `L` is the compact JSON produced by the ledger-pinned uPickle/ujson. `UpickleBehaviourSuite` pins its behaviour.

**Included:**
- `schemaVersion` first, then every field in case-class declaration order, recursively. Nested objects keep their declaration order.
- `Map` fields with keys in code-point order (`sortedMapReadWriter`).
- Every provenance field except `runId`: `sourceType`, `sourceRecordId`, `snapshot`, `inputRunIds`, `supportRef`, `step`, `stepVersion`, `policyVersion`.

**Excluded:**
- `provenance.runId`, and nothing else.
- The row is REJECTED (a `Left`, which the producer must treat as a failure and never skip) when any of these holds:
  - it is not an object;
  - it has no object `provenance`;
  - it has no string `provenance.runId`;
  - that run ID, or its UUID part, occurs anywhere else in the line. This is v1's rule, unchanged.

**Absent vs null vs empty.**
- The writer never emits JSON `null` (`Wire` rejects nulls; `optionsAsNulls`).
- `None` is an ABSENT key (`serializeDefaults = false`; only `Option` fields have defaults).
- `Some("")` is `""`, an empty `Vector` is `[]`, and an empty map is `{}`.
- These are four distinct byte forms. Required fields are always present.

**Type and field boundaries.**
- JSON structural characters and string quoting delimit every value.
- Within one schema version each key has one declared type, so numbers are not confused across types (for example a Long `1` and a Double `1.0` never share a key).
- Doubles are rendered by ujson; NaN and infinities are forbidden by the contracts (null-plus-status rule).
- Equal decoded records give equal lines, because the encoder is deterministic. Different records give different lines, because `Wire.decode(Wire.encode(r)) == r`, which the golden round-trip tests cover. The only exception is records that differ only in `provenance.runId`, which is intended.

**Unicode and NUL.**
- `L` is hashed as the UTF-8 bytes of its code points. No normalisation is applied: free text keeps its form, and stable IDs are NFC by their own grammar.
- JSON escaping guarantees that `L` contains no raw U+0000..U+001F, so it contains no NUL.
- `lineHash` additionally REJECTS (Left) a line that contains a raw character below U+0020 (this cannot come from `Wire`) or an unpaired surrogate (its UTF-8 bytes would be ambiguous).

### 1.2 Hash levels and domain separation

| Level | Value | Domain string |
|---|---|---|
| element (line) | `h = digest("logical-content-v2-line", L)` | `logical-content-v2-line` |
| bucket | BMD step 3 | `logical-content-v2-bucket` |
| table | `"sha256:" + BMD step 4` | `logical-content-v2` |

- B = 4096; the bucket function is section 0 step 2.
- None of the three domain strings equals `logical-content-v1`, any existing ID domain (`graph-edge`, `evidence-set`, `lpa-assignment`, ...) or another profile's domain. A v1 digest and a v2 digest are therefore never equal except by SHA-256 collision, and they are never compared (1.4).

### 1.3 Ordering, duplicates, empty bucket and empty table

- Ordering inside a bucket: ascending hex of `h`, as in section 0 step 3. Row order, partition order and arrival order are irrelevant.
- Duplicates: identical lines keep their multiplicity `m`. `[a, a]`, `[a]` and `[a, a, a]` all differ (vectors in 1.6).
- Empty bucket: absent from the combine.
- Empty table (zero rows): `sha256:` + `digest("logical-content-v2", "4096", "0", "0")`.
- Rejected rows: none enter the digest. The producer reports them (`export.rows-rejected`, section 3) and the gate fails. A digest over a table with rejected rows is therefore never accepted evidence.

### 1.4 Versioning and coexistence

- v1 is FROZEN. It is computed only for i01-i08-shaped evidence (`export-manifest-v1`).
- New runs write `export-manifest-v2` (section 4), whose tables carry `logicalContentDigestVersion = "logical-content-v2"` explicitly.
- Core helper `LogicalContentDigests.compare(versionA, digestA, versionB, digestB): Either[String, Boolean]`:
  - returns `Left` when the versions differ or a version is unknown;
  - otherwise returns the equality of the digests.
  - Comparisons are only ever within one version.
- v1 outputs versus v2 outputs are compared by **logical rows**, never by expecting digests to match. A comparison tool (test-engineer or spark-engineer) decodes both tables with their codecs, reduces them to run-independent lines and compares the line multisets.
  - For tables whose schema version is unchanged, the multisets must be equal.
  - For changed schemas (integrity violations, export manifest, edges), the comparison is by the documented field mapping.

### 1.5 What the digest proves and does not prove

**Proves.** Equal v2 digests imply equal multisets of run-independent lines, unless SHA-256 has a collision. That means equal multisets of decoded records modulo `provenance.runId`, for the same schema version. The digest is:
- independent of order, partitioning, executor count and file layout;
- sensitive to duplicates.

**Does NOT prove:**
- correctness of any row;
- completeness, that is, that all rows that should exist were digested (the producer chooses the input);
- membership of a single row (no inclusion proofs are offered or claimed, even though bucket digests exist);
- anything about Parquet or file bytes (that is section 4);
- equality across schema versions or digest versions.

**Known weaknesses:**
- The security reduces to SHA-256 collision resistance.
- The canonical line depends on the pinned uPickle/ujson behaviour. A library upgrade that changes rendering (for example Double formatting) changes digests, which the goldens guard.
- The run-ID embedding check is substring-based and can falsely reject (fail-closed).
- The total `N` is committed, but per-bucket row counts are not published as evidence.
- The 12-bit bucket prefix can be targeted by a party crafting rows. That affects only load balance, never the value.

### 1.6 Golden vectors (pinned)

These were computed by an independent Python reference (Appendix A). The Scala implementation must reproduce them exactly.

Lines: `a = {"k":"a"}`, `b = {"k":"b"}`, `x = {"k":"c5986"}` (`x` was chosen to share `a`'s bucket).

| Input | `h` / bucket | v2 table digest | v1 (for contrast; never compared) |
|---|---|---|---|
| a (line hash) | `37f671c3caedaf20c6237ef71194897a67a4662bbd0de623257f36f967c27add`, bucket 895 | - | - |
| b (line hash) | `11cc16059f4c2c194ce45bf6d65c3085b075a75332f8b1ff1db7f76e82d6a95d`, bucket 284 | - | - |
| x (line hash) | `37fbc9ac6d1e08dd72dfaae7000c5de344288a69999ac680feb1ffad9125274e`, bucket 895 | - | - |
| empty | - | `sha256:11b1d06659025123565d7d04012ca1ae6fe25a663c153c637baafda14b836b98` | `sha256:65542b91e26608d8849fddeff2b39090a8769e39eccfe6b7d01bd9c624448844` |
| [a] | - | `sha256:4726e103b257b515b404b2e225f44e13659ec1e948316035f677db48230198c7` | `sha256:a8eb92d6d840c1123a068ca5481459e995d3d133d35c1fe1452409c275d9231d` |
| [a, b] = [b, a] | - | `sha256:acbda5c20e1da531f897205ff328c47e955a655e36ddebbc74167bf43b0a022a` | `sha256:6b1da6b43783b8bba465b09d59fc69ceba89852f2b4966b7428ac162abac31e3` |
| [a, a] | bucket 895 digest `9db0d1940a4673d9ea3daea5ad8c75cd79b7cd58d970c5d65f9a4672a43e5cb9` | `sha256:c34200c3e469d3e228c1737753f2519f5b381e0d2061e31cd47ccdf78b840495` | `sha256:08a7df68a4e645a08919a3eb28b5937ee70f541797ed0ab26b5e3c74d7936b39` |
| [a, a, a] | - | `sha256:2c4cc78be3c613a7fedc1dbb147beeed3a4be73707ba035a104c55c6512ce9a1` | `sha256:0ba805d9cefef654b7346e196d77ecde0278d8687986ee9e989b3ccbe5a560f4` |
| [a, a, b] | - | `sha256:31fd9eaa16b58feeaeee051840d402667942af4908f8065eca7a9bea391d020b` | `sha256:08c498c2ed17639a5c5c3cfc06ffb803104af46f82074f9b1b194c96ec349ba9` |
| [a, x] (same bucket) | - | `sha256:e2a4c76e614de70b55294cb46ff5462b107c60a8bdb1cc53dc9202b1d84809df` | `sha256:c50506093ab2f45239d4d8d41ef43ece98021be76ec29500b493aadcba1c6a40` |

The v1 column is computed with the existing v1 rule and pins that the v1 object is unchanged.

### 1.7 Tests (core, `modules/core/src/test/scala/scholarchain/core/p6/LogicalContentV2Suite.scala`, plus `id/BucketedMultisetDigestSuite.scala`)

- **Golden vectors:** every row of 1.6, plus the v1 column through the unchanged `LogicalContentDigest.of`.
- **Order and layout independence:**
  - every permutation of a 6-line multiset gives one digest;
  - splitting the (h, m) pairs into arbitrary bucket-builder groups and arrival orders gives the same `combine` result;
  - pre-aggregated versus non-aggregated multiplicities give the same result (m=3 versus three adds is rejected; m=3 versus `of` with three equal lines is equal).
- **Sensitivity:** changing one character, adding or removing one duplicate, or moving a line between buckets each changes the digest.
- **Version separation:** a v2 digest is not equal to the v1 digest of the same input; `compare` returns Left for (v1, v2) and for an unknown version.
- **Fail-closed builder:**
  - unsorted, repeated or wrong-bucket hash;
  - `m = 0` or negative;
  - malformed hex;
  - duplicate bucket result in `combine`;
  - bucket index 4096;
  - `elements < distinct`;
  - Long overflow (`m = Long.MaxValue` twice).
- **Line hash:** rejects a raw control character and an unpaired surrogate; accepts supplementary characters and checks that their digest equals the UTF-8 form.
- **Injectivity seam:** crafted hex64 inputs in one bucket with varying (h, m) splits ([h1:2] versus [h1:1, h2:1]) give different digests.
- **Skew bound (pure):** 10^6 copies of one line via `of` are aggregated into a single (h, m) pair. Builder memory is O(1) per distinct hash (asserted by the API shape: `add` takes a multiplicity).

---

## 2. Label propagation: exact convergence and cycle decision (HA5: exact distributed comparisons, bounded history)

`label-propagation-v1` semantics, `AlgorithmVersion`, `LabelPropagationParameters.digest` and every CommunityId are UNCHANGED. Only the comparison mechanism is specified: it becomes exact, and no digest is used for any decision.

### 2.1 Definitions

- Let `A_0` be the initial assignment (every node labelled with its own ID) and `A_i` the assignment after synchronous update `i` (1-based).
- The node set of a window is fixed across iterations: every researcher node of the window, isolated nodes included.
- For `1 <= k <= min(L, i)`, where `L = cycleLookback`, define `mismatch_k(i)` as the number of nodes `v` of the window with `A_i(v) != A_{i-k}(v)`. This is an exact Long count.
- `mismatch_1(i) == 0` iff `A_i == A_{i-1}` as maps over the fixed node set. The same holds for every k.

### 2.2 Retained history

- Per node, the history is the vector `hist = (A_{i-1}(v), ..., A_{i-min(L,i)}(v))`, at most `L` labels. Before update 1, `hist = (A_0(v))`.
- After a non-terminal update `i`, `hist' = (A_i(v), hist...)` truncated to its first `L` entries. Memory per node is bounded by `L <= iterationCap`.
- The driver receives one row per active window holding `min(L, i)` Longs. It never receives assignments or digests.

### 2.3 Decision rule: core `LabelPropagation.decide`

```
enum LpaDecision:
  case Continue
  case Stop(status: CommunityStatus)

def decide(iteration: Int, mismatches: Vector[Long], p: LabelPropagationParameters)
    : Either[String, LpaDecision]
```

**Preconditions (otherwise `Left`):**
- `p` is valid;
- `1 <= iteration <= p.iterationCap`;
- `mismatches.size == min(p.cycleLookback, iteration)`, where `mismatches(k-1) = mismatch_k(iteration)`;
- every value is `>= 0`.

**Rule, in this precedence:**
1. `mismatches(0) == 0` gives `Stop(CONVERGED)` (`iterations = iteration`).
2. Otherwise, if some `k` in `2..mismatches.size` has `mismatches(k-1) == 0`, the result is `Stop(CYCLE_DETECTED)`.
3. Otherwise, `iteration == p.iterationCap` gives `Stop(CAP_REACHED)`.
4. Otherwise the result is `Continue`.

CONVERGED beats CYCLE_DETECTED, which beats CAP_REACHED. At the cap, convergence or a cycle is still reported as such.

**Equivalence with the oracle.**
- The existing oracle compares `A_i` with `A_{i-1}` first, then with `history.takeRight(L)`.
- That history holds exactly `A_{i-1}, ..., A_{i-min(L,i)}`, and therefore includes the CURRENT assignment `A_{i-1}`.
- Its cycle test thus effectively covers k = 2..min(L, i) (k = 1 is already CONVERGED), which is rule 2.
- `run` is refactored to compute exact map mismatches and call `decide`. Its results must not change (existing `AnalyticsGraphSuite` oracle tests stay unchanged and must pass).

**Documented lookback behaviour (finding F-C):**
- **`cycleLookback = 1` can never yield CYCLE_DETECTED.** The only retained assignment is the current one, so rule 2 has an empty range. A window then ends CONVERGED or CAP_REACHED.
- In general, a cycle of period `p >= 2` is detected at the first `i` with `A_i == A_{i-p}`, iff `p <= L` (and `i >= p`). A longer period runs to CAP_REACHED.
- The documentation of `LabelPropagation` and `LabelPropagationParameters` states this. The validator still accepts `L = 1`, because the parameter range is part of the label-propagation-v1 parameter contract (`LabelPropagationParameters.validate`; section 8, Q2); rejecting it would be a separate ruling.

**`assignmentDigest`:**
- It is kept (public API; existing callers and tests), with documentation that it is NOT used for any decision and is diagnostic only.
- The phrase "(compared by `assignmentDigest` in Spark)" in the `LabelPropagation` scaladoc is replaced by "compared exactly, node by node (`decide`); no digest is used for any decision".

**Spark obligation:**
- Per node, carry `hist` (an array of at most L labels, bounded).
- Per window, aggregate `mismatch_k` with exact counts over a join that covers the full node set; a node missing on either side is a failure, never a mismatch.
- Call `decide` on the driver with one row per window.
- Windows terminate independently.

### 2.4 Tests (`p6/LabelPropagationDecideSuite.scala`)

- **Precedence table:** all-zero mismatches give CONVERGED; `[>0, 0]` gives CYCLE; `[>0, >0]` at the cap gives CAP; `[0, ...]` at the cap gives CONVERGED; a cycle at the cap gives CYCLE.
- **L = 1:**
  - `decide` never returns CYCLE_DETECTED for any input;
  - an oracle run on a period-2 oscillating graph with L=1 ends CAP_REACHED, and with L=2 ends CYCLE_DETECTED at iteration 2.
  - The oscillation fixture is a two-node graph with selfWeight 0: the labels swap every update.
- **Boundary:**
  - a vector of the wrong length (`min(L,i)` off by one in both directions) gives Left;
  - a negative count gives Left;
  - `iteration` 0 or `> cap` gives Left;
  - at `iteration < L`, only `iteration` entries are accepted.
- **Equivalence:** for a set of seeded random graphs and parameter triples, the refactored `run` equals a frozen copy of the current history-based loop, embedded in the test as the reference.
- **Period:** a period-3 fixture is detected with L=3 and not with L=2 (CAP_REACHED).

---

## 3. graph-integrity-violation-v2 (HA5: structured cause field + documented uniqueness key)

### 3.1 Record

`IntegrityViolationV2`, schema version `graph-integrity-violation-v2`:

| Field | Type | Rule |
|---|---|---|
| `code` | `IntegrityViolationCode` | unchanged enum (v1 codes, including `MALFORMED_REFERENCE` and `COMMUNITY_UNCONVERGED`) |
| `cause` | `IntegrityCause` (wire: its token string) | required; must be a registered cause whose `code` equals `code` |
| `windowKey` | `Option[WindowKey]` | presence fixed by the cause (registry) |
| `scope` | `Option[String]` | presence fixed by the cause; grammar `[a-z][a-z0-9_]{0,63}(\.[a-z][A-Za-z0-9]{0,63})?` (`<table>` or `<table>.<column>`) |
| `subjectId` | `Option[StableRef]` | presence fixed by the cause |
| `count` | `Long` | `>= 1`; occurrences, meaning as registered |
| `detail` | `String` | non-blank, `<= 256` characters; NOT part of the key |
| `provenance` | `Provenance` | as v1 |

- **Cause grammar:** `<producer>.<check>`, lowercase kebab segments, regex `[a-z][a-z0-9]*(-[a-z0-9]+)*(\.[a-z][a-z0-9]*(-[a-z0-9]+)*)+`, at most 64 characters.
- The wire codec rejects an unknown token with `UNKNOWN_ENUM_VALUE` (fail closed). Adding a cause is an additive core change; readers built before it reject rows with the new cause.

### 3.2 Uniqueness key and aggregation

**Key:** `(code, cause, windowKey, scope, subjectId)`, with absent values as a distinct "none" component.
- It is UNIQUE per run after aggregation.
- Core `IntegrityViolationV2.key(v)` returns the key. The cause determines the code (registry), but `code` stays in the key so that the key is self-describing.

**Aggregation of rows with an identical complete key** (core `merge(a, b): Either[String, IntegrityViolationV2]` and the oracle `aggregate(rows): Either[String, Vector[...]]`):
- `count` is the exact sum (overflow gives Left).
- `detail` is the code-point-smallest detail of the merged rows. This rule is deterministic, associative and commutative.
- `provenance` must be identical across merged rows (else Left: fail closed).

Rows that differ in any key component are NEVER merged. This is the HA5 requirement that distinct causes stay distinguishable. Producer-side aggregation across different causes is rejected.

**Spark obligation:** after the union of all producers, run `groupBy(key)` with the merge rule, then a distributed uniqueness assertion. A key still occurring twice is a run failure (exception), not a violation row.

### 3.3 Cause registry (every current producer)

W = windowKey, S = subjectId, Sc = scope; R = required, - = absent.

| Cause token | Code | W | Sc | S (meaning) | count | Producer (Spark) |
|---|---|---|---|---|---|---|
| `reconciliation.only-in-candidates` | UNEXPLAINED_PAIR_DIFFERENCE | - | - | R workId | triples of the work only in ELIGIBLE candidates | Reconciliation |
| `reconciliation.only-in-canonical` | UNEXPLAINED_PAIR_DIFFERENCE | - | - | R workId | canonical triples of the work absent from candidates | Reconciliation |
| `reconciliation.unexplained-repeat` | UNEXPLAINED_PAIR_DIFFERENCE | - | - | R workId | unexplained repeated candidates of the work | Reconciliation |
| `reconciliation.dangling-candidate` | DANGLING_ENDPOINT | - | - | R workId | candidates naming a mention absent from canonical works | Reconciliation |
| `canonical.dangling-member` | DANGLING_ENDPOINT | - | - | R researcherId | member mentions absent from canonical works | Canonical |
| `canonical.conflicting-duplicate-work-line` | CONFLICTING_DUPLICATE_WORK_LINE | - | - | R workId | distinct lines - 1 | Canonical |
| `canonical.mention-in-multiple-researchers` | MENTION_IN_MULTIPLE_RESEARCHERS | - | - | R mentionId | 1 | Canonical |
| `canonical.malformed-decision-reference` | MALFORMED_REFERENCE | - | R `match_decision.sourceId` or `match_decision.targetId` | R matchDecisionId (the carrier, never the malformed value) | 1 | Canonical |
| `invariants.dangling-reference` | DANGLING_ENDPOINT | - | R `<table>.<column>` of the referencing column | R the code-point-smallest dangling value (a sample) | dangling rows of that column | Invariants |
| `invariants.edge-evidence-count` | METRIC_INVARIANT_VIOLATED | - | R `<edge table>` | R code-point-smallest offending edgeId | edges whose `evidenceCount` != distinct evidence rows | Invariants (section 5) |
| `invariants.edge-evidence-representatives` | METRIC_INVARIANT_VIOLATED | - | R `<edge table>` | R smallest offending edgeId | edges whose representatives != the min(K, n) smallest evidence IDs | Invariants (section 5) |
| `invariants.edge-evidence-digest` | METRIC_INVARIANT_VIOLATED | - | R `<edge table>` | R smallest offending edgeId | edges whose `evidenceSetDigest` != recomputed | Invariants (section 5) |
| `invariants.edge-evidence-scope` | METRIC_INVARIANT_VIOLATED | - | R `<evidence table>` | R smallest offending edgeId | evidence rows whose edgeType/windowKey differ from their edge, or duplicate (edgeId, evidenceId) | Invariants (section 5) |
| `components.unconverged` | UNCONVERGED_OUTPUT | R | - | - | 1 | GraphJobs (components) |
| `kcore.unconverged` | UNCONVERGED_OUTPUT | R | - | - | 1 | GraphJobs (k-core) |
| `paths.statistics-truncated` | UNCONVERGED_OUTPUT | R | - | - | 1 | Paths |
| `communities.unconverged` | COMMUNITY_UNCONVERGED | R | - | - | 1 (detail exactly `LabelPropagation.nonconvergenceDetail`) | Communities |
| `collaboration.expansion-cap` | EXPANSION_CAP_INCOMPLETE | R | - | - | works capped | Collaboration |
| `temporal.partition-work-count` | WINDOW_POPULATION_MISMATCH | R | - | - | 1 | Temporal |
| `temporal.publication-count-additivity` | WINDOW_POPULATION_MISMATCH | R | - | - | researchers with mismatching sums | Temporal |
| `export.rows-rejected` | METRIC_INVARIANT_VIOLATED | - | R `<table>` | - | rows rejected by core validation (detail: samples) | Export |

**Collisions this resolves** (all present in the v1 shape):
- Reconciliation: one work can carry two UNEXPLAINED_PAIR_DIFFERENCE rows (onlyIn and repeat), a finding of the round-3 decisions (Phase 6 evidence records).
- Invariants: DANGLING_ENDPOINT rows of different tables/columns share `(code, None, smallest-ID)` with each other and with Canonical/Reconciliation rows (finding F-B).
- UNCONVERGED_OUTPUT from components, k-core and paths in one window (`(code, w, None)` three times).
- WINDOW_POPULATION_MISMATCH twice per window.
- METRIC_INVARIANT_VIOLATED once per rejected table (`(code, None, None)` repeated).
- MALFORMED_REFERENCE is now one row per (decision, field). The v1 "both fields, count 2" row becomes two rows of count 1. Totals are unchanged.

### 3.4 Totals consistency with pair-reconciliation-v1 (unchanged record)

Core `IntegrityViolationV2.reconciliationConsistency(r: PairReconciliation, causeTotals: Map[IntegrityCause, Long]): Vector[ValidationFinding]`. A missing cause counts as 0. It requires:
- `only-in-candidates` total == `r.onlyInCandidates`;
- `only-in-canonical` total == `r.onlyInCanonical`;
- `unexplained-repeat` total == `r.unexplainedRepeatedCandidates`;
- `dangling-candidate` total == `r.danglingCandidates`.

It therefore also holds that `r.status == RECONCILED` iff all four totals are 0, given the record's own validator. Spark computes the per-cause totals distributedly (one row per cause) and fails closed on any finding.

### 3.5 Compatibility

- v1 (`graph-integrity-violation-v1`, `IntegrityViolation`) is unchanged and kept to decode i01-i08.
- New runs write v2 only. Moving to v2 is BREAKING for consumers of the integrity table: the new `cause` and `scope` fields, the changed MALFORMED_REFERENCE row split, and the reconciliation onlyIn split. The only consumers are spark-engineer (producers, export summary) and test-engineer (integration assertions).
- The Export per-code gate summary should list `(code, cause)` (spark-engineer).

### 3.6 Tests (`p6/IntegrityViolationV2Suite.scala`, golden `graph-integrity-violation-v2`)

- **Wire:** golden round-trip; unknown cause gives `UNKNOWN_ENUM_VALUE`; code/cause mismatch is rejected; for every registered cause, W/Sc/S presence violations are rejected; scope grammar; `count = 0` is rejected; a 257-character detail is rejected.
- **Key and merge:**
  - identical keys merge with a summed count and the smallest detail;
  - merge is commutative and associative (all orderings of 3 rows);
  - different provenance gives Left;
  - overflow gives Left;
  - rows differing only in cause are NOT merged by `aggregate`;
  - rows differing only in scope, or only in window, are NOT merged.
- **Both-cause fixture:** one work with an onlyIn triple and an unexplained repeat yields two v2 rows with distinct keys, and the totals match a hand-built PairReconciliation.
- **Missing-reference producers:**
  - two `invariants.dangling-reference` rows for different `<table>.<column>` with the SAME smallest dangling ID, plus a `reconciliation.dangling-candidate` row for that ID, all coexist with distinct keys;
  - two `canonical.malformed-decision-reference` rows (sourceId and targetId) of one decision coexist.
- **Totals:** `reconciliationConsistency` accepts matching totals and reports each of the four mismatches separately.
- **Registry completeness:** every `IntegrityViolationCode` value has at least one cause; tokens are unique and match the grammar.

---

## 4. export-manifest-v2, file-checksum-v1, file-set-sha256-v1 (HA5: executor read-back SHA-256 authoritative; never ETag)

### 4.1 file-checksum-v1 (one row per data file; distributed side dataset)

`FileChecksum`, schema version `file-checksum-v1`:

| Field | Type | Rule |
|---|---|---|
| `path` | String | relative to the run root `run_id=<runId>/`; `/`-separated; no leading `/`, no empty, `.` or `..` segment, no NUL or control characters, well-formed UTF-16, at most 1024 characters |
| `tableName` | String | export table name grammar |
| `partitionValues` | Vector[ExportPartitionValue] | the partition of the file, in `partitionKeys` order (empty for unwindowed tables) |
| `rowCount` | Long | `>= 0`; rows in the file (Spark: executor-side count) |
| `sizeBytes` | Long | `>= 0`; exactly the number of bytes hashed |
| `sha256` | String | hex64 (bare, lowercase) of EXACTLY the file's bytes as read back from storage |
| `algorithm` | enum `FileChecksumAlgorithm` | `SHA256_FILE_BYTES` (only value) |
| `computedBy` | enum `ChecksumComputation` | `EXECUTOR_STREAM` or `DRIVER_BOUNDED` (allowed only when `sizeBytes <= 16 MiB` = 16777216) |
| `nativeCrossCheck` | Option[NativeChecksum] | separately labelled storage-native value (4.3); never a substitute |
| `provenance` | Provenance | SCHOLARCHAIN, step `spark.export.checksums` (Spark constant), runId = the exporting run |

**ETag rule:**
- `sha256` must be exactly hex64. Every ETag form (quoted, 32 hex, `-<parts>` suffix, base64) is therefore rejected by grammar.
- No field accepts an ETag. Core documentation states that an ETag is never file evidence (verified AWS documentation; Phase 6 evidence records).

`STORAGE_NATIVE_FULL_OBJECT_SHA256` is deliberately NOT a `ChecksumComputation` value. It may be added only after it is verified on a real deployment (see open decisions).

**Spark obligation:**
- The driver lists paths and sizes only.
- Executors stream each file through SHA-256 (1 MiB buffer), count the bytes, and re-stat after reading. A size or modification-time change, or a read error, is a failure.
- File checksum rows are written as uncompressed UTF-8 JSON Lines (core codec) as files directly under `run_id=<runId>/_checksums/`, with whatever names the writer produces (HA7, section 4.4.1: no rename, no required extension). They are never collected as one driver list.

### 4.2 file-set-sha256-v1 (composite over a set of files)

- BMD profile: `elementDomain = "file-set-sha256-v1-entry"`, `bucketDomain = "file-set-sha256-v1-bucket"`, `tableDomain = "file-set-sha256-v1"`, B = 4096.
- Element hash: `digest("file-set-sha256-v1-entry", path, dec(sizeBytes), sha256)`. The path is relative, as in 4.1 (or, for inputs, relative to `DatasetInput.uri`).
- Paths must be distinct within a set (multiplicity is always 1; a duplicate path is a failure before digesting).
- Value form: `file-set-sha256-v1:<hex64>`. The algorithm is in the label, which is the DatasetInput label rule.

It commits to the exact set of (path, size, file SHA-256). It is independent of listing order and of how entries are split across checksum part files. It does not prove that the set is complete or that the files are correct; it proves only what was hashed.

**Vectors** (Appendix A):

| Input | Value |
|---|---|
| e1 | `("t/part-00000.zstd.parquet", 0, e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855)` |
| e2 | `("t/part-00001.zstd.parquet", 3, ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad)` |
| empty | `file-set-sha256-v1:49f271f67745d02b2ba766e0f5dfaa1275765177e4d80c4d49f26f4bfa630fcc` |
| [e1] | `file-set-sha256-v1:d16f04f73e1d08f990bb7b59e154a61b2a14f46f32231eba8baaaf8b3897906c` |
| [e1, e2] | `file-set-sha256-v1:45950bf6117985f5459e700c08e24623b370ea6dcd5675abe4488812599f0984` |

### 4.3 NativeChecksum (optional cross-check, separately labelled)

| Field | Type | Rule |
|---|---|---|
| `algorithm` | enum `NativeChecksumAlgorithm` | `CRC64NVME`, `CRC32`, `CRC32C`, `SHA1`, `SHA256` (MD5 and ETag are deliberately excluded) |
| `checksumType` | enum | `FULL_OBJECT` or `COMPOSITE` |
| `valueBase64` | String | standard base64 with padding; decoded length 8 / 4 / 4 / 20 / 32 by algorithm |
| `partCount` | Option[Int] | present (`>= 1`) iff `COMPOSITE` |
| `source` | enum `NativeChecksumSource` | `S3_HEAD_OBJECT` or `S3_GET_OBJECT_ATTRIBUTES` |
| `versionId` | Option[String] | object version when recorded |

**Rules:**
- `CRC64NVME`, `CRC32` and `CRC32C` with `COMPOSITE` are accepted as recorded.
- A `SHA256` + `FULL_OBJECT` cross-check MUST decode to the same 32 bytes as `sha256`. A mismatch is a REJECT, fail closed.
- `COMPOSITE` values are never compared to `sha256`: they are not a file-byte SHA-256 (verified docs: multipart SHA-256 is composite-only, and the EMRFS committer always uses multipart).

### 4.4 export-manifest-v2

`ExportManifestV2`, schema version `export-manifest-v2`. It is `ExportManifest` v1 with these changes:

| Part | Change |
|---|---|
| `ExportTableV2` | adds `logicalContentDigestVersion: String`; must be `logical-content-v2` (the registered set in 1.4) |
| | `logicalContentDigest` keeps the `sha256:<hex64>` form |
| | adds `fileCount: Long` (`>= 0`) and `fileSetDigest: String` (`file-set-sha256-v1:<hex64>` over all files of the table) |
| | `partitions: Vector[ExportPartitionV2]` |
| `ExportPartitionV2` | `values`, `rowCount`, `fileCount`, `fileSetDigest` (over the partition's files) |
| | NO per-file list: files live only in the checksum side dataset |
| `ExportManifestV2` | adds `checksumFiles: Vector[ChecksumFileRef]` and `checksumEntryCount: Long` |
| `ChecksumFileRef` | `path` (the actual produced path `_checksums/<name>`, recorded verbatim; section 4.4.1), `sizeBytes`, `sha256` (hex64, read-back), `computedBy`, `entryCount` (`>= 0`, the file's non-empty lines) |
| | at most 4096 refs (bounded manifest) |

Unchanged: `runId`, `scratchCandidate`, `dataScope`, `layout`, `windows`, `conventions`, `provenance`, and every v1 table rule (columns, keys, consumers, emptyReason, ...).

**Validator additions:**
- `fileCount` of a table equals the sum over its partitions.
- `checksumEntryCount` equals the sum of table `fileCount`s and the sum of `ChecksumFileRef.entryCount`s.
- Checksum file paths are distinct (exact, case-sensitive comparison) and each is `_checksums/<name>` with a safe `<name>` (section 4.4.1, `ExportManifestV2.checksumFileNameError`).
- A checksum file is never itself an entry (no self-reference).
- The manifest file itself is outside both: it is hashed by the evidence tooling, never by itself.

#### 4.4.1 Checksum side-file names (HA7, 2026-11-14)

**Rule.** `checksumFiles` publishes the ACTUAL names of the checksum side files the writer produced, verbatim. No extension is required, assumed or interpreted. i09-i11 recorded `_checksums/part-<n>-<uuid>-c000.jsonl` (after a rename); runs after HA7 record the writer's own names, for Spark's text writer `_checksums/part-<n>-<uuid>-c000.txt`, with no rename.

**Name grammar** (`ExportManifestV2.checksumFileNameError`, used by the validator and so by the codec):
- the path passes `FileSetSha256.pathError` (relative, no leading `/`, no empty, `.` or `..` segment, no control character, well-formed UTF-16, at most 1024 characters);
- it starts with `_checksums/` (exact case) and the rest is ONE segment `<name>`, matching `[A-Za-z0-9][A-Za-z0-9._-]{0,254}`. So no subdirectory, no backslash, space, colon or non-ASCII character, and no Hadoop/Spark hidden or metadata name (`_SUCCESS`, `.part-....crc`: these start with `_` or `.`).

**Content is unchanged by the name:** every listed file is uncompressed UTF-8 JSON Lines, one file-checksum-v1 record per non-empty line; `entryCount` is that line count; `sizeBytes` and `sha256` are exactly the bytes read back. A `.txt`, `.jsonl` or extension-less name means the same. A compressed side file is not admissible under export-manifest-v2.

**Consumer obligation** (Spark read-back, test-engineer verifiers, Phase 7 loaders):
- Read exactly the listed paths, never a glob, a directory read or an extension filter.
- Check each one with `ExportManifestV2.checkChecksumFile(ref, ObservedChecksumFile(sizeBytes, sha256, entryCount))` on the bytes read back at that path.
- Check the listing with `ExportManifestV2.checkChecksumListing(manifest, presentPaths)`: every listed file must be present, and every other file under `_checksums/` (any depth) except hidden or metadata entries (first segment below `_checksums/` starts with `.` or `_`) is reported as unlisted. The listed set is the whole side dataset.
- The existing `checksumEntryCount` and per-partition `checkPartition` rules are unchanged.

**Version decision: export-manifest-v2 is KEPT (no export-manifest-v3).** Reasons:
1. The meaning of every field is unchanged. `ChecksumFileRef.path` always was "the run-root-relative path of a checksum side file", recorded verbatim and verified by size, SHA-256 and entry count. The v2 codec and validator never constrained the extension: before HA7 they accepted any path under `_checksums/`. Only this SPEC's writer text (4.1) and scaladoc said `part-*.jsonl`. HA7 removes an assumption about the writer, not a field meaning.
2. Historical manifests keep their exact meaning and validity. The recorded names in i09, i10 and i11 (`_checksums/part-00000-<uuid>-c000.jsonl`, one each) satisfy the new grammar, and the golden `wire/p6-scale/export-manifest-v2.json` (`_checksums/part-00000.jsonl`) is unchanged and still decodes and validates. No field is reinterpreted, rewritten or re-derived.
3. Checksum algorithms (file SHA-256, file-set-sha256-v1), logical-content-v2, graph identities and evidence semantics are untouched. The file sets cover data files only, never the side files, so no digest value changes because a side file is named differently.
4. A new version would duplicate the whole manifest family with no semantic difference and would force consumers to dispatch on two versions with identical meaning.

**The narrowing within v2, recorded honestly.** The name grammar is stricter than the pre-HA7 validator: a single safe segment instead of any valid path under `_checksums/`. It was checked against the recorded i09, i10 and i11 manifests (all three pass). A hook blocked a bulk read-only re-check of every recorded v2 manifest of the Phase 6 measurement and evidence runs (domain-engineer report, HA7; Phase 6 evidence records), so the measurement-run manifests are NOT confirmed by core; they were produced by the same writer with the same `part-*.jsonl` rename and are expected to pass. A historical manifest that failed the new grammar would be reported, never silently reinterpreted.

**Spark obligation (distributed cross-check, fail closed):**
- Read back the checksum side dataset and group by (table, partition).
- Each group's count, row sum and file-set digest (BMD `combine`) must equal the manifest's `fileCount`, `rowCount` and `fileSetDigest`.
- Core provides the pure per-partition check `ExportManifestV2.checkPartition(partition, observed(fileCount, rowSum, fileSetDigest))`.
- The read-back reads exactly the listed checksum files (section 4.4.1), not the directory.

export-manifest-v1 (`ExportManifest`, `ExportFile`, `ExportPartition`, `ExportTable`) is unchanged and kept for i08.

### 4.5 DatasetInput checksum label rule

- **New runs** label the algorithm actually computed. Spark's input set must be `file-set-sha256-v1:<hex64>` over (path relative to the input directory, size, file SHA-256). Core helper `DatasetInputChecksum.fileSet(entries): Either[String, String]` produces the value.
- **Historical:** i01-i08 values labelled `sha256:` on Phase 6 Spark SCHOLARCHAIN inputs keep their recorded meaning (`digest("spark-input-set-v1", basename, fileHash, ...)`, finding F-A). They are NOT reinterpreted and NOT rewritten.
- The `DatasetInput` scaladoc states both facts. `RunManifest.validate` is unchanged: its checksum grammar already admits the new label, and data alone cannot tell old from new.

### 4.6 Compatibility

- **Additive new records:** `file-checksum-v1`, and the enums `FileChecksumAlgorithm`, `ChecksumComputation`, `NativeChecksum*`.
- **export-manifest-v2 is a new major version**, BREAKING for manifest consumers: the Spark export, test-engineer integration checks, and the Phase 7 storage loaders (storage-engineer, later).
- **HA7 (2026-11-14), within v2:** checksum side-file names are published verbatim (4.4.1). Compatible for the wire form and for i09-i11 (same version, same meaning, recorded names pass). Consumer-visible: a reader that globbed `_checksums/part-*.jsonl` or filtered by extension must read the listed paths instead (spark, test-engineer, later storage).
- `SparkRunParameters.OutputSchemaVersions` additively gains every new version: `graph-integrity-violation-v2`, `export-manifest-v2`, `file-checksum-v1`, `graph-edge-v2`, `graph-edge-evidence-v1`. `AnalyticsSchemas.all` (27 frozen v1 descriptors) is unchanged; a new `AnalyticsSchemas.scaleV2` lists the new descriptors.

### 4.7 Tests (`p6/ExportManifestV2Suite.scala`, `p6/FileChecksumSuite.scala`, goldens `export-manifest-v2`, `file-checksum-v1`)

- **Vectors:** every row of 4.2.
- **Order and split independence:** permuted entries; entries split across two checksum part files.
- **Duplicate path** gives Left.
- **Grammar:**
  - sha256 rejects an ETag-shaped 32-hex value, a quoted value, `<hex>-3`, uppercase and 63/65 characters;
  - path rules (`/a`, `a/../b`, `a//b`, NUL, lone surrogate);
  - `DRIVER_BOUNDED` with `sizeBytes = 16777217` is rejected.
- **Tamper sensitivity:** changing one bit of one sha, size or path changes the file-set digest.
- **Native cross-check:**
  - base64 length per algorithm;
  - partCount iff COMPOSITE;
  - SHA256 FULL_OBJECT equal to `sha256` is accepted and unequal is REJECT;
  - an MD5 or ETag algorithm name gives `UNKNOWN_ENUM_VALUE`.
- **Manifest validator:** each count-sum rule; checksum-file prefix and self-reference; the logical digest version must be `logical-content-v2`; v1 manifest goldens still decode with the v1 codec, and a v2 line is rejected by the v1 codec and vice versa (`UNSUPPORTED_SCHEMA_VERSION`).
- **`checkPartition`:** accepts a match and reports each of the three mismatches.
- **Checksum side-file names (HA7, 4.4.1):** the unchanged golden (`_checksums/part-00000.jsonl`) and the recorded i11 name still decode and validate; produced `part-*.txt` names decode, validate and re-encode verbatim; unsafe names (absolute, traversal, empty or `.` segment, subdirectory, wrong case of the directory, `_SUCCESS`, `.crc`, backslash, space, colon, control and non-ASCII characters, 256-character name) are rejected by the validator and the codec; duplicates are rejected for `.txt` and `.jsonl`; `checkChecksumFile` reports each of size, sha256 and entry-count mismatches; `checkChecksumListing` ignores hidden metadata and reports missing and unlisted files (including a renamed-only directory).
- **`DatasetInputChecksum.fileSet`:** label form; the result passes the `RunManifest` checksum grammar.

---

## 5. graph-edge-v2 + graph-edge-evidence-v1 (HA5: approved)

### 5.1 Identity tuple and ID

**Identity tuple:** `(edgeType, e1, e2, policyVersion, scope)`.

**Directionality per edge type:**
- `EdgeClass.undirected` is true only for COAUTHORED_WITH. There, `(e1, e2) = (fromId, toId)` and the wire requires `fromId < toId` in code-point order (reversed or equal is REJECT, as `PairRules.checkWireOrder`).
- Every other type (AUTHORED, RESOLVES_TO, PUBLISHED_IN, AFFILIATED_WITH, HAS_TOPIC, DERIVED_FROM, SUPPORTED_BY) is directed, with `(e1, e2) = (fromId, toId)` as given. For example, AFFILIATED_WITH is researcher -> institution and HAS_TOPIC is work -> topic.
- A self-loop (`fromId == toId`) is REJECT for every type. No producer emits one.

**Scope:**
- `windowKey: Option[WindowKey]` (`None` = unwindowed). It enters the ID as `windowKey.value` or `"-"`. `"-"` can never be a WindowKey.
- The policy scope is `policyVersion` (label grammar).

**ID:** `edge:v2:<digest("graph-edge-v2", edgeType, e1, e2, policyVersion, windowKey or "-")>`.
- Type `GraphEdgeIdV2`, prefix `edge:v2:`.
- Evidence never enters the ID, so a growing evidence set keeps the ID.
- The domain `graph-edge-v2` differs from v1's `graph-edge` and the prefixes differ, so v1 and v2 IDs never coincide.

**Vectors** (Appendix A):
- AFFILIATED_WITH `orcid:0000-0002-1825-0097` -> `institution:ror:05dxps055`, policy `enrichment-v1`, unwindowed: `edge:v2:3a36a73cd3021ea86eb3030add093f8c024d5de49e16faf8c71174829a6c449a`.
- COAUTHORED_WITH `orcid:0000-0002-1825-0097` / `orcid:0000-0003-1415-9269`, policy `p-v1`, window `window:valid-year-inclusive-v1:2015-2026`: `edge:v2:2e03837d02baf80c39e9d35bbb8c2b5def5b015121399cb4d25f2856ae283cbe`.

### 5.2 Record graph-edge-v2 (`GraphEdgeV2`)

| Field | Rule |
|---|---|
| `edgeId: GraphEdgeIdV2` | equals the 5.1 formula (else `MALFORMED_STABLE_ID`) |
| `fromId`, `edgeType`, `toId` | as 5.1 |
| `windowKey: Option[WindowKey]` | scope |
| `properties: Map[String, String]` | sorted map; COAUTHORED_WITH keeps v1's required-property and year checks; the key `supportingWorkIds` is REJECTED in v2 (unbounded) |
| `policyVersion` | label |
| `evidenceCount: Long` | `>= 1`; the number of DISTINCT evidence IDs in the side table (the full count, never truncated) |
| `representativeLimit: Int` | K, `1 <= K <= 32` (core constants `DefaultRepresentativeLimit = 8`, `MaxRepresentativeLimit = 32`; the value is chosen by configuration) |
| `representativeEvidenceIds: Vector[StableRef]` | exactly the `min(K, evidenceCount)` code-point-smallest evidence IDs, distinct, ascending |
| `evidenceSetDigest: String` | `sha256:<hex64>`, defined in 5.3 |
| `evidenceRef: String` | exactly `graph-edge-evidence:<edgeId>` |
| `provenance` | as v1 (GraphProvenance rule: `evidenceRef` plus `evidenceCount >= 1` replace the non-empty `evidenceIds`) |

**No silent truncation:** the representatives are labelled as bounded by `representativeLimit`, `evidenceCount` is the full count, and every evidence ID is in the side table.

### 5.3 evidenceSetDigest

- BMD profile: `elementDomain = "graph-edge-evidence-set-v1-element"`, `bucketDomain = "graph-edge-evidence-set-v1-bucket"`, `tableDomain = "graph-edge-evidence-set-v1"`, B = 4096.
- Element hash: `digest("graph-edge-evidence-set-v1-element", evidenceId)`.
- It is a SET: multiplicity must be 1, and a duplicate (edgeId, evidenceId) is an invariant failure (`invariants.edge-evidence-scope`).
- Value: `sha256:` + the final digest.

**Spark obligation:**
1. `groupBy(edgeId, bucket)`, then a sorted stream per (edge, bucket).
2. Then `groupBy(edgeId)` combine over at most 4096 small rows per edge.

A hub edge's evidence is therefore spread over buckets and never processed as one unbounded sorted list. The representatives may be computed by any exact method, for example a per-partition bounded top-K followed by a merge.

**Vectors:**
- `[orcid-person:p1]`: `sha256:bce5fba838d20514166e73d6703d869e1b9a3bab263e66de14712a10b9b564a3`
- `[orcid-person:p1, orcid-person:p2]`: `sha256:9d5fe6feb41d2c91652ec8a4b4db7c75192f95407762a90f9e75a22cdef4e106`

### 5.4 Side table graph-edge-evidence-v1 (`GraphEdgeEvidence`)

Fields: `edgeId: GraphEdgeIdV2`, `edgeType: EdgeClass`, `windowKey: Option[WindowKey]`, `evidenceId: StableRef`, `provenance`. There is one row per distinct (edgeId, evidenceId).

**Cross-table invariants** (enforced distributedly by Spark Invariants; reported with the causes of 3.3):
1. Every evidence row's edgeId exists in its edge table (`invariants.dangling-reference`, scope `<evidence table>.edgeId`).
2. Every edge has at least 1 evidence row, and the count of distinct evidence rows equals `evidenceCount` (`invariants.edge-evidence-count`).
3. (edgeId, evidenceId) is unique, and the evidence row's edgeType and windowKey equal the edge's (`invariants.edge-evidence-scope`).
4. The representatives equal the `min(K, n)` smallest evidence IDs (`invariants.edge-evidence-representatives`).
5. `evidenceSetDigest` equals the recomputed value (`invariants.edge-evidence-digest`).
6. `evidenceRef == "graph-edge-evidence:" + edgeId` (record validator).

**Core pure helpers:**
- `GraphEdgeV2.representativesFor(ids, K)`
- `GraphEdgeV2.checkAgainstEvidence(edge, evidenceIds): Vector[ValidationFinding]`, the oracle of invariants 2-5 for one edge.

### 5.5 Compatibility

- graph-edge-v1 (`GraphEdge`, `GraphEdgeId`, golden) is untouched.
- New runs write `affiliated_with` and `has_topic` as graph-edge-v2 plus evidence side tables. That is BREAKING for consumers of the earlier graph-edge-v1 form of those two tables (spark-engineer, test-engineer, the Phase 7 load mapping).
- The export convention line about unbounded `evidenceIds` is replaced (spark-engineer).
- Table naming (one evidence table per edge table, or one shared `graph_edge_evidence`) is a Spark/storage choice. The contract supports both, because `edgeType` is a column.

### 5.6 Tests (`p6/GraphEdgeV2Suite.scala`, goldens `graph-edge-v2`, `graph-edge-evidence-v1`)

- **ID vectors** (5.1). The evidence set does not change the ID (same tuple with 1 versus 1000 evidence IDs). Window `None` versus `Some` and different policyVersions give different IDs.
- **Directionality:** a directed reversed edge gives a different ID; undirected reversed wire order and self-loops are REJECT for every type.
- **Representatives:**
  - K=8 with 3, 8 and 100 IDs;
  - K bounds (0 and 33 rejected);
  - unsorted, duplicate, wrong-size or non-smallest representatives are rejected by `checkAgainstEvidence`.
- **Digest vectors** (5.3); order independence; a duplicate evidence ID gives Left.
- **Growth keeps IDs and changes the digest:** adding one evidence ID keeps `edgeId`, increments `evidenceCount` and changes `evidenceSetDigest`.
- **Hub pair:** 10^5 evidence IDs on one edge (pure oracle). The count, representatives and digest are consistent, and the bucket results number at most 4096.
- **Record rules:** `evidenceRef` form; `supportingWorkIds` rejected; COAUTHORED_WITH property checks retained.

---

## 6. Small items

### 6.1 Field-level predicate for the decision-link counter

- New core overload `MentionDecisionLink.isAcceptedCounterpartUnresolvedMention(linkRole: DecisionLinkRole, counterpartId: String): Boolean` = `linkRole == ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE && AuthorMentionId.parse(counterpartId).isRight`.
- The record overload delegates to it. Spark folds the counter into one aggregate over the cached links with this predicate on two columns, with no JSON round trip; the column-to-enum mapping is Spark's.
- **Test:** for every DecisionLinkRole × {well-formed mention, malformed mention, `sc-researcher:` ID, `orcid:` ID, other namespace}, both overloads agree and equal the documented truth table.

### 6.2 Counter documentation fix (AnalyticsNodes.scala:135-137)

Replace "because that mention is UNRESOLVED (NOT_IN_ANY_CANONICAL_RESEARCHER or AMBIGUOUS_MEMBERSHIP)" with this wording:

> "The rule inspects only the link role and the identifier FORM of the counterpart; it does not inspect the counterpart mention's resolution status. Such a link arises when the producing stage's lookup could not map the mention (in the Phase 6 Spark stage, a mention that is not RESOLVED); that is a property of the producer's lookup, not something the predicate checks."

This is documentation only; there is no behaviour change.

### 6.3 Export convention for unconverged communities (Spark owns the line; core states the rule)

- Every community-derived row whose `CommunityStatus` is CYCLE_DETECTED or CAP_REACHED is a DIAGNOSTIC of an unconverged label propagation, never an accepted community. This applies to `community`, `community_membership`, and to `cross_community_edge` / `bridge_measure` values computed from such labels.
- Only CONVERGED rows are accepted results (`LabelPropagation.isAcceptedResult`).
- Each such window has exactly one `communities.unconverged` (COMMUNITY_UNCONVERGED) violation, and the run's gate failed.
- CONVERGED means a stable fixed point of label-propagation-v1, not an optimal or unique partition.

---

## 7. Compatibility summary

| Contract | Change | Effect |
|---|---|---|
| logical-content-v1 | none (frozen) | i01-i08 unchanged |
| logical-content-v2 | new | used by export-manifest-v2 only; never compared with v1 |
| label-propagation-v1 | decision mechanism exact (`decide`); semantics unchanged; documentation of L=1 | compatible (identical results barring a SHA-256 collision in the old digest path) |
| graph-integrity-violation-v1 | none | decodes i08 |
| graph-integrity-violation-v2 | new major | BREAKING for integrity-table consumers (spark, test-engineer) |
| pair-reconciliation-v1 | none | totals checked against v2 causes |
| export-manifest-v1 | none | decodes i08 |
| export-manifest-v2, file-checksum-v1, file-set-sha256-v1 | new | BREAKING for manifest consumers (spark, test-engineer, Phase 7 storage) |
| export-manifest-v2 checksum side-file names (HA7) | names published verbatim, no extension; single safe segment under `_checksums/`; consumers read listed paths only | same version; i09-i11 and the golden unchanged and valid; readers that glob `*.jsonl` must change |
| DatasetInput | documentation + helper; validator unchanged | historical labels kept |
| graph-edge-v1 | none | - |
| graph-edge-v2, graph-edge-evidence-v1 | new | BREAKING for affiliated_with / has_topic consumers; Phase 7 load mapping |
| MentionDecisionLink | additive overload; documentation fix | compatible |
| SparkRunParameters.OutputSchemaVersions | additive | compatible |

Goldens for the new versions go under new directories `src/test/resources/wire/p6-scale/` and `schema/p6-scale/`, with a matching fixture loader. The frozen `wire/v1` and `schema/v1` sets and their count assertions are not modified.

**Files to change in step 2** (all under `modules/core/src/`):
- `main/.../id/BucketedMultisetDigest.scala` (new)
- `id/GraphIds.scala` (GraphEdgeIdV2)
- `model/AnalyticsOutputs.scala` (LogicalContentDigestV2, LogicalContentDigests, ExportManifestV2 family, FileChecksum, NativeChecksum; possibly split into a new `model/ExportV2.scala`)
- `model/AnalyticsGraph.scala` (decide, documentation)
- `model/AnalyticsIntegrity.scala` (IntegrityViolationV2, IntegrityCause, consistency helper)
- `enums/AnalyticsEnums.scala` (new enums)
- `model/Graph.scala` (GraphEdgeV2, GraphEdgeEvidence)
- `model/AnalyticsNodes.scala` (6.1, 6.2)
- `provenance/RunManifest.scala` (DatasetInput documentation, DatasetInputChecksum)
- `schema/SchemaVersion.scala` (v2 helper and new constants)
- `model/AnalyticsRun.scala` (OutputSchemaVersions, AnalyticsSchemas.scaleV2)
- the test suites named above, and `CodecRegistrySuite` registry entries for the new records (additive)

Implementation note (step 2): the `CodecRegistrySuite` sweeps (null rule at every position, sorted map keys) are applied to the new records in `p6/ScaleWireContractSuite` instead, because `CodecRegistrySuite` loads goldens only from the frozen `wire/v1` directory. The fixtures are in `src/test/scala/scholarchain/core/ScaleFixtures.scala`.

---

## 8. Decisions taken here and items needing a decision

Taken by domain-engineer (reviewable):
- D1. **B = 4096** for every BMD profile. spark-engineer proposed 1024. B is a format constant, not a partition count: Spark may use any P <= B. 4096 keeps the driver combine at 4096 rows or fewer (about 0.4 MiB).
- D2. Reconciliation "only-in-one-side" is split into `only-in-candidates` and `only-in-canonical`. Each total is then checked exactly against its own pair-reconciliation count.
- D3. MALFORMED_REFERENCE becomes one row per (decision, field) with `scope`, instead of v1's count-2 row.
- D4. graph-edge-v2 rejects self-loops for every edge type.
- D5. `STORAGE_NATIVE_FULL_OBJECT_SHA256` and MD5 are excluded from the enums. They can be added only after verification or a ruling.
- D6. `evidenceSetDigest` uses the BMD construction (bounded per hub edge) rather than a per-edge sequential digest. This is more work per edge, but has no unbounded single-edge task.
- D7. The v2 manifest admits only `logical-content-v2`. The v1 cross-check for the transition run is done by logical rows and reported as evidence, not stored in the manifest.
- D8 (HA7, 2026-11-14). Checksum side-file names are published verbatim and export-manifest-v2 is kept rather than adding export-manifest-v3 (reasons in 4.4.1). The name grammar is a single safe segment; hidden or metadata names are excluded; listing and per-file checks are core helpers.

Resolved by the orchestrator within HA5 (2026-11-13; recorded in the Phase 6 evidence records):
- Q1. RESOLVED: optional `SparkRunParameters` keys `spark.rowsPerFile` (Long >= 1) and `spark.edgeEvidenceRepresentativeLimit` (Int 1..32). They map to the fields `rowsPerFile: Option[Long] = None` and `edgeEvidenceRepresentativeLimit: Option[Int] = None`, appended last. An absent key means legacy behaviour; it is written only when the value is present. i08 manifests (without these keys) stay readable and valid. A present but malformed or out-of-range value is a finding.
- Q2. RESOLVED: `cycleLookback = 1` stays valid. Its behaviour (it can never yield CYCLE_DETECTED) is documented in `LabelPropagation` and `LabelPropagationParameters` (section 2.3).
- Q3. RESOLVED: B = 4096 (D1). The pinned vectors stand.
- Q4. RESOLVED: the finer causes D2 (`only-in-candidates` / `only-in-canonical`) and D3 (MALFORMED_REFERENCE per field with `scope`) are accepted.

---

## Appendix A: independent reference used for the vectors (Python 3, standard library only)

This is run from the session scratchpad. It is not part of the repository.

```python
import hashlib
from collections import Counter
B = 4096
def digest(domain, *fields):
    allf = (domain,) + fields
    for f in allf: assert '\x00' not in f
    return hashlib.sha256('\x00'.join(allf).encode('utf-8')).hexdigest()
def bucketed(profile, elem_hashes):
    c = Counter(elem_hashes); buckets = {}
    for h, m in c.items(): buckets.setdefault(int(h[:3], 16), []).append((h, m))
    fields = [str(B)]; D = N = 0
    for b in sorted(buckets):
        hs = sorted(buckets[b]); bf = [str(B), str(b)]; Mb = 0
        for h, m in hs: bf += [h, str(m)]; Mb += m
        bf += [str(len(hs)), str(Mb)]
        fields += [str(b), digest(profile + "-bucket", *bf)]; D += len(hs); N += Mb
    fields += [str(D), str(N)]
    return "sha256:" + digest(profile, *fields)
lc2 = lambda lines: bucketed("logical-content-v2", [digest("logical-content-v2-line", l) for l in lines])
lc1 = lambda lines: "sha256:" + digest("logical-content-v1",
        *sorted(lines, key=lambda x: [ord(c) for c in x]), str(len(lines)))
fileset = lambda es: bucketed("file-set-sha256-v1",
        [digest("file-set-sha256-v1-entry", p, str(s), h) for p, s, h in es]).replace("sha256:", "file-set-sha256-v1:")
edge_v2 = lambda t, e1, e2, pol, w: "edge:v2:" + digest("graph-edge-v2", t, e1, e2, pol, w or "-")
evidence = lambda ids: bucketed("graph-edge-evidence-set-v1",
        [digest("graph-edge-evidence-set-v1-element", i) for i in ids])
```

Profile naming: the bucket domain is `<tableDomain>-bucket`. The element domains are `logical-content-v2-line`, `file-set-sha256-v1-entry` and `graph-edge-evidence-set-v1-element`.
