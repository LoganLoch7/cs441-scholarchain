# SPEC-P6-LPA-V2: label-propagation-v2 (core contract)

- Author: domain-engineer. Status: core contract specification, implemented under human authorization HA51 after the code-reviewer APPROVE of Part 10 of the proposal (2026-11-19). It is NOT a Phase 6 ratification.
- Binding inputs: the label-propagation-v2 proposal, recorded in the Phase 6 evidence records (`docs/agent-runs/phase-06`, human-owned, to be recorded at the human gate): Part 7 (7.1 algorithm, 7.2 core closure) as amended by Part 8 (M1), Part 9 (final texts (1)-(3), 9.1 supersession note, 9.2 classified core list, 9.4) and Part 10 (APPROVE; F1 recorded text correction applied below; F2 applied as a scaladoc qualification).
- Additive. `SPEC-P6-SCALE-V2.md` is NOT edited. Its section 6.3 remains, unchanged and in full, the rule for label-propagation-v1; section 8 of this document is the supersession note for label-propagation-v2.
- label-propagation-v1 semantics, its digest bytes, its CommunityIds, its run-manifest parameters, its nonconvergence detail text and its Export conventions text are unchanged. v1 stays the default; v2 is selected only explicitly.
- Not in scope here: the Spark implementation, `--community-algorithm`, the Export conventions mechanism and JOBS.md (spark-engineer); independent tests under `tests/**` and the S11 hazard (test-engineer); build changes (build-engineer).

Notation: `<cp` is code-point order (`CodePointOrder`, equal to UTF-8 byte order and to Spark's binary string order). `s` is the `selfWeight` parameter. `W` is the total edge weight of a window. `A_0` is the initial assignment (every node labelled with its own ID), `A_i` the assignment after iteration `i`.

---

## 1. The rule

label-propagation-v2 = ID-priority filtered synchronous rounds with the same-target exemption.

- One iteration is one round. Every node of the window (isolated nodes included) takes part in every round. `A_0` labels every node with its own ID.
- In round `i`, every node `v` computes its T1 desired label `D(v)` from `A_{i-1}` under the arithmetic contract (section 2). `v` WANTS to move iff `D(v) != A_{i-1}(v)`.
- `v` MOVES iff it wants to and no neighbour `u` with `u <cp v` wants to move to a DIFFERENT target (`D(u) != D(v)`). All movers take their `D(v)` simultaneously; every other node keeps its label. This yields `A_i`.
- Termination is the shared `LabelPropagation.decide` on exact mismatch counts (SPEC-P6-SCALE-V2 section 2) with rule 2' (section 1.1). CONVERGED precedence, CAP_REACHED and Continue are unchanged.
- No colouring is used.

Core API: `LabelPropagation.stepV2` is one round; `LabelPropagation.run` with `algorithm = Some(V2)` iterates it (section 5).

### 1.1 Rule 2' of `decide`

For `p.effectiveAlgorithm == V2`, rule 2 ("some k in 2..size with `mismatches(k-1) == 0`: Stop(CYCLE_DETECTED)") is replaced by: some k in 2..size with `mismatches(k-1) == 0` returns `Left("label-propagation-v2 invariant violated: CYCLE_DETECTED")`. By P3 a v2 assignment never repeats, so this is an invariant failure (an implementation defect) that fails the run before export. It is never a CYCLE_DETECTED row. Rule 1 (CONVERGED) still takes precedence; rules 3 and 4 are unchanged.

---

## 2. Arithmetic contract (normative; text (1) of Part 9 with the F1 correction of Part 10)

Domain: every edge weight of a window is an integer >= 1, there are no self-loops or duplicate edges, and the window's total edge weight W is < 2^53. Mathematical rule: for a node v with current label o, N(x) is the exact integer sum of the weights of v's edges to neighbours currently labelled x (0 if there are none); s is the exact value of the binary64 selfWeight parameter (finite, >= 0, possibly fractional), i.e. the value recorded as spark.community.selfWeight by java.lang.Double.toString, which identifies it exactly; a decimal argument such as 0.1 is converted to binary64 once, when the parameter is parsed, and s is never rounded, truncated or otherwise altered afterwards. The score of the own label o is N(o) + s and the score of every other label x is N(x). The desired label D(v) (tie rule T1) is the code-point-smallest label among the candidate labels with maximal score, where the candidate labels are o and the labels currently held by v's neighbours. Hence a label x != o strictly beats o iff N(x) > N(o) + s, and ties with o iff N(x) = N(o) + s, which is possible only when s is an integer.

Implementation (equivalent and exact): every N(x) is a Long; two labels other than o are compared by their Long values; let B be the code-point-smallest label of maximal N among the labels held by v's neighbours other than o (if there is none, D(v) = o) and d = N(B) - N(o), a Long with |d| <= W < 2^53, so d.toDouble is exact; D(v) = B if d.toDouble > s, the code-point-smaller of B and o if d.toDouble == s, and o otherwise. Both are exact IEEE 754 comparisons of two exactly represented values; equivalently, B strictly beats o iff d > floor(s), and ties iff s is an integer and d = s (floor(s) states the equivalence; it is not a rounding of s). No score N(o) + s is ever formed in floating point.

Legacy label-propagation-v1 (unchanged): the label-propagation-v1 implementations form the own-label score N(o) + s in Double arithmetic (core LabelPropagation.step starts the own score at selfWeight and adds each neighbour weight as a Double; Spark job 6 adds selfWeight to the Long neighbour sum cast to Double) and compare scores as Doubles; these sums can round, and label-propagation-v2 does not change label-propagation-v1 behaviour. On the domain above, the fixed points of label-propagation-v2 equal the fixed points of the label-propagation-v1 update rule evaluated in exact arithmetic with the same s. They equal those of label-propagation-v1 floating-point scoring whenever every label-propagation-v1 Double score sum is exact, which holds if selfWeight = m*2^-k with integers m, k >= 0 and (W + selfWeight)*2^k <= 2^53, W the window's total edge weight; otherwise they can differ.

Consequence of F1: an isolated node (no neighbour) has no label other than o among its candidates, so it keeps o for every s, including s = 0, as both v1 implementations do. A window of isolated nodes is CONVERGED at iteration 1 under v1 and v2.

Examples of the exactness condition: integer s: W + s <= 2^53; s = 0.5: W + 0.5 <= 2^52; s = 0.1: never (0.1 is not a dyadic rational with a small enough k). Double trap (core golden): nodes a <cp b <cp c <cp d, edges a-b, a-d, c-d of weight 2^51, s = 0.1, assignment a->a, b->a, c->c, d->c. Exactly, d keeps c (d = N(a) - N(c) = 0 < 0.1); the v1 Double step moves d to a (2^51 + 0.1 rounds to 2^51 and the tie goes to a). W = 3*2^51 < 2^53.

---

## 3. Properties P1-P5 (for the rule of section 1 on the domain of section 2)

- **P1 (adjacent movers share their target).** If adjacent nodes u <cp v both move in a round, then D(u) = D(v) (otherwise v is blocked by u). Hence the simultaneous result equals the result of applying the movers one at a time in ANY order, and in any order each single step is a valid single-node T1 move: the mover's target is its T1 desired label in the current partially updated assignment (the target's score only rises through already applied adjacent movers, no other label's score rises, and the own label differs from the target). A T1 tie step becomes strict once an adjacent mover has been applied. Lemma: a round without adjacent wanting pairs with different targets equals one v1 update evaluated exactly.
- **P2 (progress).** If some node wants to move, the code-point-smallest wanting node has no smaller wanting neighbour and moves. The movers are a superset of those of the plain filter (block on any smaller wanting neighbour).
- **P3 (potential; no cycles).** Let Phi = the sum of w over edges whose endpoints carry equal labels (0 <= Phi <= W), and R = the sum over nodes of the code-point rank of their label among the window's node IDs. By P1, a round's change of Phi is the sum of the per-step gains d' of its sequential steps, and d' >= d with d the step's T1 margin. For s > 0, every step gains d' >= ceil(s), so Phi rises by at least ceil(s)*|M| in a round with movers M. For s = 0, every step either raises Phi or (a tie, d' = 0) moves to a code-point-smaller label, so Psi = (Phi, -R) rises strictly in lexicographic order. Hence no assignment repeats: CYCLE_DETECTED is impossible except as an implementation defect (rule 2').
- **P4 (convergence test).** By P2, a round in which no node moved is a round in which no node wanted to move; it is a fixed point, and `mismatch_1 = 0`. CONVERGED at iteration i means exactly: round i was a zero-want round.
- **P5 (fixed points).** The assignments in which no node wants to move are exactly the fixed points of the label-propagation-v1 update rule evaluated in exact arithmetic with the same s (T1 is v1's tie rule: maximal score, own label included, ties to the code-point-smallest label). Equality with label-propagation-v1 floating-point scoring holds under the exactness condition of section 2 only.

Round bound: for s > 0, a window reaches CONVERGED after at most floor(W / ceil(s)) + 1 rounds (Phi starts at 0 and is at most W); s > W gives CONVERGED at iteration 1. For s = 0 only finiteness is claimed. Worst case: an ID-ordered unit path of n nodes (s = 1) needs n rounds (core golden: 5 nodes, CONVERGED at 5, CAP_REACHED at cap 4). Cliques do not serialize (isolated K5: CONVERGED at 2).

---

## 4. Assumptions A1-A6

- **A1.** Every edge weight is an integer >= 1. Enforced by the core oracle for v2 (`run` requires it); Spark asserts it in its v2 pre-pass.
- **A2.** The window's total edge weight W < 2^53. Enforced by the core oracle for v2 and by Spark.
- **A3.** No self-loops and no duplicate edges (in either orientation). Enforced by the core oracle for v2 and by Spark.
- **A4.** s is finite and >= 0; a non-integer s is permitted and compared exactly (strict iff d > floor(s); tie iff s is an integer and d = s).
- **A5.** One iteration is one round (`Community.iterations` counts rounds).
- **A6.** Convergence within the cap is GUARANTEED IF floor(W / ceil(s)) + 1 <= iterationCap (s > 0; sufficient, not necessary). For s = 0 only finiteness is claimed. The windows of the earlier Phase 6 label-propagation-v1 runs (Phase 6 evidence records) have W in the tens of thousands, so nothing is promised for them; CAP_REACHED stays possible and fails the gate.

v1 gets no new precondition: `run` with algorithm None keeps the pre-v2 behaviour exactly, including non-integer weights and duplicate edges.

---

## 5. Versioning and core API

| Aspect | label-propagation-v1 (default) | label-propagation-v2 |
|---|---|---|
| Selection | `LabelPropagationParameters.algorithm = None` | `algorithm = Some(LabelPropagationAlgorithm.V2)` |
| `Some(V1)` | rejected by `LabelPropagationParameters.validate` (field `<field>.algorithm`); v1 has one encoding | - |
| Effective version (`p.effectiveAlgorithm`, `p.algorithmVersion`) | `V1`, `label-propagation-v1` | `V2`, `label-propagation-v2` |
| `LabelPropagation.AlgorithmVersion` | alias of the v1 label (unchanged value) | - |
| `p.digest` | bytes identical to the pre-v2 digest; golden for (1.0, 20, 4): `sha256:0dbdf3d1e13167fd14514722ebcda64a7459a17cacad177e7deceacc2d99754a` | hashes the v2 label; golden for (1.0, 20, 4): `sha256:131af926101920b868e7dbb5cee265b2203ce789c9b9c5bb83c92ac0f20eb92f` |
| CommunityId (formula prefix `community:v1:` unchanged) | unchanged; fixture golden `community:v1:96f3449922b8367ec0ff639519c461795c43a0763330af33b69082bb436704e2` (wire/v1/community-v1.json) | differs; same fixture: `community:v1:461266a1e1bb47a1fbae12241a23fc1386c519972f755e9551cd32a0a39f775f` (how it was first obtained is not recorded; recomputed 2026-11-19 (HA52) independently of the implementation with Python hashlib as `community:v1:` + sha256 of "community" NUL windowKey NUL `label-propagation-v2` NUL the v2 digest NUL minimumMember, using the fixture's windowKey and minimumMember; the same script reproduced the frozen v1 digest and CommunityId) |
| Run manifest `spark.community.algorithm` (`SparkRunParameters.Keys.CommunityAlgorithm`) | absent (v1 parameter map unchanged) | `label-propagation-v2` (so configHash differs) |
| `SparkRunParameters.fromParameters` | absent -> None; `label-propagation-v1` -> normalized to None | `label-propagation-v2` -> `Some(V2)`; any other value -> malformed finding `parameters.spark.community.algorithm` |
| JSON of `LabelPropagationParameters` | no `algorithm` key (byte-identical) | `"algorithm":"label-propagation-v2"` (wire value = version label) |
| `nonconvergenceDetail` | `label-propagation-v1 <STATUS> after ...` (byte-identical) | `label-propagation-v2 CAP_REACHED after ...` |
| `decide` | rules 1-4 | rules 1, 2', 3, 4 |
| `run` (oracle) | pre-v2 loop over `step` (Double scores) | preconditions A1-A3, then `stepV2` rounds |
| Statuses | CONVERGED, CYCLE_DETECTED, CAP_REACHED | CONVERGED, CAP_REACHED |
| `Community.validate` | unchanged | additionally rejects status CYCLE_DETECTED (field `status`) |
| Export conventions element 5 (Spark) | byte-identical | replaced by the string of section 9 |

`Community.validate` does NOT reject unknown `algorithmVersion` labels: the label is bound into the CommunityId formula, and rejection would be forward-incompatible.

Compatibility: the new `Option` field is source-compatible with every positional constructor `LabelPropagationParameters(selfWeight, iterationCap, cycleLookback)`. It is binary-incompatible (`copy`, `apply`, `unapply` arities), which affects nothing because no artifact is published. `fromParameters` is stricter for a present unknown value; no existing manifest has the key.

Public signatures:
```scala
enum LabelPropagationAlgorithm(val version: String):
  case V1 extends LabelPropagationAlgorithm("label-propagation-v1")
  case V2 extends LabelPropagationAlgorithm("label-propagation-v2")
object LabelPropagationAlgorithm:
  def fromVersion(s: String): Option[LabelPropagationAlgorithm]

final case class LabelPropagationParameters(
    selfWeight: Double, iterationCap: Int, cycleLookback: Int,
    algorithm: Option[LabelPropagationAlgorithm] = None):
  def effectiveAlgorithm: LabelPropagationAlgorithm
  def algorithmVersion: String
  def digest: String

object LabelPropagation:
  val AlgorithmVersion: String               // "label-propagation-v1"
  val V2CycleInvariantMessage: String        // "label-propagation-v2 invariant violated: CYCLE_DETECTED"
  def stepV2(labels: Map[String, String], adjacency: Map[String, Vector[(String, Long)]],
      selfWeight: Double): Map[String, String]

SparkRunParameters.Keys.CommunityAlgorithm   // "spark.community.algorithm"
```

---

## 6. Reader compatibility

- One writer: `SparkRunParameters.toParameters` (called by Spark's RunCollaborationAnalysis). Parsers: `fromParameters` / `validateManifest`, Spark's same-build self-check and same-build test readers.
- A pre-v2 reader validates a v2 manifest as v1: it ignores the `spark.community.algorithm` key. The rows still carry `algorithmVersion = label-propagation-v2` and v2 CommunityIds, which a pre-v2 `Community.validate` accepts. No shipped main-code consumer is affected.
- One raw reader of completed runs, `tests/spark` RealSampleVerificationSuite S11 (opt-in), recomputes communities with a v1 oracle. On a v2 run it can give a false FAIL or a meaningless pass. S11 must read `spark.community.algorithm` and fail, or use a v2 reference, for v2 runs. ROUTE-TO: test-engineer. The requirement is implemented by test-engineer in the opt-in `tests/spark/.../independent/RealSampleVerificationSuite.scala`: S11 reads `spark.community.algorithm` and checks v2 runs against test-engineer's v2 reference. Its outcomes are reported in the Phase 6 evidence records, not in this specification.

---

## 7. Provenance

The algorithm is a step parameter, recorded like selfWeight, iterationCap and cycleLookback: on the community row, in the run manifest and inside every CommunityId. Row provenance (step, stepVersion, policyVersion, inputRunIds, runId) is unchanged; StepVersion is not bumped.

| Table | How a v2 row traces to its algorithm |
|---|---|
| community | `algorithmVersion` and `parametersDigest` columns, both bound into `communityId` |
| community_membership | `communityId` FK (Tables.scala:235) -> community |
| cross_community_edge | `communityA` / `communityB` -> community rows of the same run and window (NOT declared FKs; Tables.scala:251 declares only `edgeId`; they are membership communities by construction) |
| bridge_measure | `communityId` FK (Tables.scala:259) -> community |
| integrity_violation | the COMMUNITY_UNCONVERGED detail starts with the effective version label |
| stage counters, run summary | `provenance.runId` -> run manifest `spark.community.algorithm` |

Caveat: membership, bridge and cross-community rows alone, without the same run's community table or run manifest, cannot tell v1 from v2. No additional field is added (it would be a schema change on three tables and would break v1 identity). Required test (Spark / test-engineer): every dependent community reference exists in community for the same run and window, and every `community.algorithmVersion` equals the run's effective algorithm.

Comparison precondition (N8): identical inputs (equal parentRunIds / inputRunIds, equal manifest inputs and checksums, identical parameters except the algorithm and code-identity keys) are a precondition of every v1 comparison, every logicalContentDigest equality claim and every "unchanged table" acceptance. Only `provenance.runId` is normalized. Differing inputs are NOT COMPARABLE, never PASS.

---

## 8. Supersession note (text (3) of Part 9, section 9.1, verbatim)

"Supersession of SPEC-P6-SCALE-V2 section 6.3 for label-propagation-v2. This note is part of SPEC-P6-LPA-V2. SPEC-P6-SCALE-V2 is not edited; its section 6.3 remains, unchanged and in full, the rule for every run whose run manifest has no spark.community.algorithm key and for every community row with algorithmVersion label-propagation-v1. For a run whose run manifest has spark.community.algorithm = label-propagation-v2 (its community rows carry algorithmVersion label-propagation-v2), section 6.3 is replaced by:
- Every community-derived row whose CommunityStatus is CAP_REACHED is a DIAGNOSTIC of an unconverged label propagation, never an accepted community. This applies to community, community_membership, and to cross_community_edge / bridge_measure values computed from such labels. label-propagation-v2 has no CYCLE_DETECTED outcome: a repeated assignment is an invariant failure (LabelPropagation.decide returns Left) that fails the run before export, and Community.validate rejects a label-propagation-v2 row with status CYCLE_DETECTED.
- Only CONVERGED rows are accepted results (LabelPropagation.isAcceptedResult).
- Each such window has exactly one communities.unconverged (COMMUNITY_UNCONVERGED) violation, and the run's gate failed.
- CONVERGED means a round in which no node wanted to move: a stable fixed point of label-propagation-v2 and, in exact arithmetic, of the label-propagation-v1 update rule; not an optimal or unique partition. Scores are compared exactly as defined by the arithmetic contract of this specification (selfWeight at its exact binary64 value, never rounded or truncated). These fixed points equal those of label-propagation-v1 floating-point scoring whenever every label-propagation-v1 Double score sum is exact, which holds if selfWeight = m*2^-k with integers m, k >= 0 and (W + selfWeight)*2^k <= 2^53, W the window's total edge weight; otherwise they can differ.
- Spark owns the export line: in label-propagation-v2 runs the SPEC-P6-LPA-V2 conventions string replaces the community element of Export.Conventions (the one ending "CONVERGED means a stable fixed point of label-propagation-v1, not an optimal or unique partition"); label-propagation-v1 runs keep Export.Conventions byte-identical."

(The earlier Part 5a statement "6.3 holds literally for v2 by P5" is withdrawn: it is false for the v1 Double implementation with non-integer s.)

---

## 9. v2 conventions element (text (2) of Part 9, verbatim; recorded for Spark, which owns the export line)

It REPLACES Export.Conventions element 5 (index 4, the one ending "CONVERGED means a stable fixed point of label-propagation-v1, not an optimal or unique partition") in v2 runs only, at the same position, with nothing appended. v1 runs keep Export.Conventions byte-identical. The AuthorshipAffiliationConvention append for --er-link-run is unaffected.

```
community, community_membership, cross_community_edge and bridge_measure rows of a window whose community status is CAP_REACHED are DIAGNOSTICS of an unconverged label propagation, never accepted communities; only CONVERGED rows are accepted results; each such window has exactly one communities.unconverged (COMMUNITY_UNCONVERGED) violation and the run's gate failed; a label-propagation-v2 window never has status CYCLE_DETECTED (that would be an invariant failure that fails the run before export); communities use label-propagation-v2 (core SPEC-P6-LPA-V2; run manifest spark.community.algorithm; community.algorithmVersion): ID-priority filtered synchronous rounds with the same-target exemption, one iteration per round; CONVERGED means a round in which no node wanted to move, a stable fixed point of label-propagation-v2 and, in exact arithmetic, of the label-propagation-v1 update rule; not an optimal or unique partition; scores are compared exactly (integer neighbour weights; selfWeight at the exact binary64 value recorded as spark.community.selfWeight, never rounded or truncated); these fixed points equal those of label-propagation-v1 floating-point scoring whenever every label-propagation-v1 Double score sum is exact, which holds if selfWeight = m*2^-k with integers m, k >= 0 and (W + selfWeight)*2^k <= 2^53, W the window's total edge weight (SPEC-P6-LPA-V2 exactness condition); otherwise they can differ; label-propagation-v2 community IDs differ from label-propagation-v1 community IDs
```

---

## 10. Core tests

- `p6/LabelPropagationV2Suite.scala` (new): hand-derived goldens (K2 w=2 s=1; K2 w=1 s=0; K2 w=1 s=1; path a-b-c w=2,2 s=1; ID-ordered 5-node unit path, cap 5 and cap 4; isolated K5 and K3; isolated nodes with s=0 under v1 and v2; the 2^51 / s = 0.1 Double trap on `stepV2`; the r2-r1-r4-r3 path; non-integer s; the s = 0.5 exactness boundary), the v2 preconditions, and seeded properties against a test-local exact reference (BigDecimal scores).
- `p6/LabelPropagationDecideSuite.scala` (extended): rule 2'.
- `p6/ScaleWireContractSuite.scala` (extended): the versioning matrix of section 5, the pinned v1 digest and CommunityId goldens, detail texts, `validate` of Some(V1), the `Community.validate` backstop.
- Every existing suite is unchanged.
