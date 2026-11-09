package scholarchain.core.blocking

import scholarchain.core.enums.SourceType
import scholarchain.core.id.{AuthorMentionId, CodePointOrder, Hashing, RunId, SourceRecordId}
import scholarchain.core.id.{SourceRefs, StableRef}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.model.PairRules
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.validation.{FindingCode, ValidationFinding}

private[blocking] object RecordChecks:
  def derived(p: Provenance, runId: RunId): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if p.sourceType != SourceType.SCHOLARCHAIN then
      b += BlockingChecks.invariant("provenance.sourceType", "a derived record: SCHOLARCHAIN")
    if p.runId != runId then b += BlockingChecks.invariant("runId", "must equal provenance.runId")
    b ++= Provenance.validate(p, "provenance")
    b.result()

  def sortedDistinct(field: String, values: Vector[String]): Vector[ValidationFinding] =
    if values != values.distinct.sorted(using CodePointOrder.ordering) then
      Vector(BlockingChecks.invariant(field, "must be distinct and in code-point order"))
    else Vector.empty

  def hex64(field: String, s: String): Vector[ValidationFinding] =
    if Hashing.isHex64(s) then Vector.empty
    else Vector(BlockingChecks.invariant(field, "not 64 lowercase hex characters"))

/** One candidate pair of blocking-v1 / features-v1 (specification section 7): which two refs a
  * block brought together and their feature values. It carries NO score, confidence, threshold or
  * decision; entity resolution decides later (MatchDecision).
  *
  *   - `refA < refB` (code-point order), `pairId` = [[CandidatePairId.of]];
  *   - `blockKeys`: sorted distinct rendered keys of every block that produced the pair (never an
  *     `id-*` key); `blockIds`: [[BlockId.of]] of each key, in the same order;
  *   - `features`: features-v1 values (finite, 6 decimals, code-point key order);
  *   - `signatureDigestA/B`: [[CandidateSignature.digestOf]] of each side; `inputDigest` =
  *     `digest("candidate-input", pairId, signatureDigestA, signatureDigestB, featureVersion)`.
  */
final case class MatchCandidate(
    pairId: CandidatePairId,
    entityKind: CandidateEntityKind,
    refA: StableRef,
    refB: StableRef,
    refKindA: RefKind,
    refKindB: RefKind,
    sourceRecordIdA: SourceRecordId,
    sourceRecordIdB: SourceRecordId,
    blockKeys: Vector[String],
    blockIds: Vector[BlockId],
    features: Map[String, Double],
    blockingVersion: String,
    featureVersion: String,
    normalizeVersion: String,
    signatureDigestA: String,
    signatureDigestB: String,
    inputDigest: String,
    datasetSnapshot: String,
    runId: RunId,
    provenance: Provenance
)

object MatchCandidate:
  given ScholarJson.ReadWriter[Map[String, Double]] = ScholarJson.sortedMapReadWriter[Double]
  given rw: ScholarJson.ReadWriter[MatchCandidate] = ScholarJson.macroRW

  def inputDigest(
      pairId: CandidatePairId,
      signatureDigestA: String,
      signatureDigestB: String,
      featureVersion: String
  ): String =
    Hashing.digest(
      "candidate-input",
      pairId.value,
      signatureDigestA,
      signatureDigestB,
      featureVersion
    )

  private def sameDblpWork(a: StableRef, b: StableRef): Boolean =
    (AuthorMentionId.parse(a.value), AuthorMentionId.parse(b.value)) match
      case (Right(x), Right(y)) => x.workId == y.workId
      case _                    => false

  def validate(c: MatchCandidate): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    def bad(field: String, detail: String) = b += BlockingChecks.invariant(field, detail)
    val order = PairRules.checkWireOrder(c.refA.value, c.refB.value, "refA")
    b ++= order
    if order.isEmpty && CandidatePairId.of(c.entityKind, c.refA, c.refB) != c.pairId then
      b += ValidationFinding.of(FindingCode.MALFORMED_STABLE_ID, "pairId", "pairId != formula")
    if c.refKindA.entityKind != c.entityKind || c.refKindB.entityKind != c.entityKind then
      bad("refKindA/refKindB", "ref kinds must belong to entityKind")
    val dblp = Set(RefKind.DBLP_MENTION, RefKind.DBLP_WORK)
    if !dblp(c.refKindA) && !dblp(c.refKindB) then bad("refKindA/refKindB", "no DBLP side")
    if sameDblpWork(c.refA, c.refB) then bad("refB", "two mentions of the same DBLP work")
    val labels = Vector(
      "blockingVersion" -> c.blockingVersion,
      "featureVersion" -> c.featureVersion,
      "normalizeVersion" -> c.normalizeVersion,
      "datasetSnapshot" -> c.datasetSnapshot
    ).flatMap((f, v) => BlockingChecks.label(f, v))
    b ++= labels
    if c.blockKeys.isEmpty then bad("blockKeys", "a candidate comes from at least one block")
    b ++= RecordChecks.sortedDistinct("blockKeys", c.blockKeys)
    c.blockKeys.zipWithIndex.foreach { (k, i) =>
      val kind = k.takeWhile(_ != ':')
      if c.blockingVersion == Blocking.Version then
        if Blocking.entityKindOf(kind) != Some(c.entityKind) then
          bad(s"blockKeys[$i]", s"'$kind' is not a ${c.entityKind} key kind")
        else if Blocking.Levels.get(kind).contains(0) then
          bad(s"blockKeys[$i]", "identifier keys produce groups, not pairs")
    }
    val keyNul = BlockingChecks.noNul("blockKeys", c.blockKeys)
    b ++= keyNul
    if labels.isEmpty && keyNul.isEmpty &&
      c.blockIds != c.blockKeys.map(BlockId.of(c.blockingVersion, _))
    then bad("blockIds", "blockIds must be BlockId.of(blockingVersion, key) of each block key")
    c.features.toVector.sortBy(_._1).foreach { (k, v) =>
      if v.isNaN || v.isInfinite then bad(s"features.$k", s"$v is not finite")
      else if Similarity.round6(v) != v then bad(s"features.$k", "not rounded to 6 decimals")
      if c.featureVersion == CandidateFeatures.Version &&
        !CandidateFeatures.keysFor(c.entityKind).contains(k)
      then bad(s"features.$k", s"not a ${CandidateFeatures.Version} ${c.entityKind} feature")
    }
    val digests = RecordChecks.hex64("signatureDigestA", c.signatureDigestA) ++
      RecordChecks.hex64("signatureDigestB", c.signatureDigestB)
    b ++= digests
    // formula inputs are validated first, so the digest cannot fail
    if labels.isEmpty && digests.isEmpty then
      val expected = inputDigest(c.pairId, c.signatureDigestA, c.signatureDigestB, c.featureVersion)
      if c.inputDigest != expected then bad("inputDigest", "inputDigest != formula")
    b ++= RecordChecks.derived(c.provenance, c.runId)
    b.result()

  given codec: RecordCodec[MatchCandidate] =
    RecordCodec(SchemaVersion.MatchCandidate, rw, validate)

/** The full blocking input of one ref (specification section 7): exactly one of `researcher` /
  * `work` (matching `entityKind`), and `signatureDigest` = [[CandidateSignature.digestOf]] of it,
  * the digest over its canonical JSON (the shared ScholarJson encoding: declaration order, no
  * whitespace, absent `None` fields).
  */
final case class CandidateSignature(
    ref: StableRef,
    entityKind: CandidateEntityKind,
    researcher: Option[ResearcherSignature] = None,
    work: Option[WorkSignature] = None,
    signatureDigest: String,
    blockingVersion: String,
    runId: RunId,
    provenance: Provenance
)

object CandidateSignature:
  given rw: ScholarJson.ReadWriter[CandidateSignature] = ScholarJson.macroRW

  def digestOf(s: ResearcherSignature): String =
    Hashing.digest("candidate-signature", ScholarJson.write(s))

  def digestOf(s: WorkSignature): String =
    Hashing.digest("candidate-signature", ScholarJson.write(s))

  def validate(c: CandidateSignature): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    def bad(field: String, detail: String) = b += BlockingChecks.invariant(field, detail)
    (c.entityKind, c.researcher, c.work) match
      case (CandidateEntityKind.RESEARCHER, Some(r), None) =>
        if r.ref != c.ref then bad("researcher.ref", "must equal ref")
        b ++= ResearcherSignature.validate(r, "researcher")
        if digestOf(r) != c.signatureDigest then bad("signatureDigest", "!= digest of researcher")
      case (CandidateEntityKind.WORK, None, Some(w)) =>
        if w.ref != c.ref then bad("work.ref", "must equal ref")
        b ++= WorkSignature.validate(w, "work")
        if digestOf(w) != c.signatureDigest then bad("signatureDigest", "!= digest of work")
      case _ => bad("entityKind", "exactly one signature, matching entityKind")
    b ++= BlockingChecks.label("blockingVersion", c.blockingVersion)
    b ++= RecordChecks.derived(c.provenance, c.runId)
    b.result()

  given codec: RecordCodec[CandidateSignature] =
    RecordCodec(SchemaVersion.CandidateSignature, rw, validate)

/** One block of blocking-v1 (specification sections 3 and 7). Its members are NOT in this record:
  * they are the [[CandidateBlockMember]] lines of the candidate-block-member dataset with the same
  * `blockId` (complete for every status), so no producer or reader needs a whole block in memory.
  *
  *   - `memberCount`: the exact number of distinct members (at least 1; blocking-v1 producers write
  *     blocks of at least 2, since singleton blocks emit nothing);
  *   - `membersDigest`: [[CandidateBlockMembers.digest]] of the members in canonical order;
  *   - `parentBlockId`: the oversize block a K2/K3 block was derived from;
  *   - pair counts: `emittedPairCount + coveredPairCount <= eligiblePairCount <= n(n-1)/2`, n =
  *     `memberCount`; only EMITTED blocks emit or suppress pairs.
  */
final case class CandidateBlock(
    blockId: BlockId,
    blockingVersion: String,
    entityKind: CandidateEntityKind,
    kind: String,
    level: Int,
    renderedKey: String,
    status: BlockStatus,
    parentBlockId: Option[BlockId] = None,
    memberCount: Long,
    membersDigest: String,
    eligiblePairCount: Long,
    emittedPairCount: Long,
    coveredPairCount: Long,
    maxBlockSize: Int,
    runId: RunId,
    provenance: Provenance
):
  /** The IDENTIFIER_GROUP_LARGE flag: an identifier group above `maxBlockSize` (members kept). */
  def identifierGroupLarge: Boolean =
    status == BlockStatus.IDENTIFIER_GROUP && memberCount > maxBlockSize.toLong

object CandidateBlock:
  given rw: ScholarJson.ReadWriter[CandidateBlock] = ScholarJson.macroRW

  def validate(k: CandidateBlock): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    def bad(field: String, detail: String) = b += BlockingChecks.invariant(field, detail)
    val label = BlockingChecks.label("blockingVersion", k.blockingVersion)
    b ++= label
    val nul = BlockingChecks.noNul("renderedKey", Vector(k.renderedKey))
    b ++= nul
    if label.isEmpty && nul.isEmpty && BlockId.of(k.blockingVersion, k.renderedKey) != k.blockId
    then b += ValidationFinding.of(FindingCode.MALFORMED_STABLE_ID, "blockId", "blockId != formula")
    if !k.renderedKey.startsWith(s"${k.kind}:") || k.renderedKey.length <= k.kind.length + 1 then
      bad("renderedKey", "must be <kind>:<payload>")
    if k.blockingVersion == Blocking.Version then
      if Blocking.entityKindOf(k.kind) != Some(k.entityKind) then
        bad("kind", s"'${k.kind}' is not a ${k.entityKind} key kind")
      if !Blocking.Levels.get(k.kind).contains(k.level) then bad("level", "wrong level for kind")
    if k.level < 0 || k.level > 3 then bad("level", "must be 0..3")
    if k.memberCount < 1 then bad("memberCount", "a block has at least one member")
    b ++= RecordChecks.hex64("membersDigest", k.membersDigest)
    if k.maxBlockSize < 1 then bad("maxBlockSize", "must be >= 1")
    val oversize = k.memberCount > k.maxBlockSize.toLong
    k.status match
      case BlockStatus.IDENTIFIER_GROUP =>
        if k.level != 0 then bad("status", "only identifier keys (level 0) form groups")
      case BlockStatus.EMITTED =>
        if k.level == 0 || oversize then bad("status", "EMITTED needs a non-identifier key")
      case BlockStatus.OVERSIZE_FALLBACK =>
        if k.level == 0 || !oversize || !Blocking.FallbackKinds(k.kind) then
          bad("status", "OVERSIZE_FALLBACK needs an oversize key with a lower level")
      case BlockStatus.OVERSIZE_UNRESOLVED =>
        if k.level == 0 || !oversize || Blocking.FallbackKinds(k.kind) then
          bad("status", "OVERSIZE_UNRESOLVED needs an oversize key without a lower level")
    if k.level >= 2 && k.parentBlockId.isEmpty then bad("parentBlockId", "K2/K3 needs a parent")
    if k.level <= 1 && k.parentBlockId.nonEmpty then bad("parentBlockId", "only K2/K3 blocks")
    val counts = Vector(k.eligiblePairCount, k.emittedPairCount, k.coveredPairCount)
    if counts.exists(_ < 0) then bad("eligiblePairCount", "pair counts must be >= 0")
    if k.emittedPairCount + k.coveredPairCount > k.eligiblePairCount then
      bad("emittedPairCount", "emitted + covered must not exceed eligible")
    // exact arithmetic: n(n-1)/2 can exceed Long for a large memberCount
    val memberPairs = BigInt(k.memberCount) * BigInt(k.memberCount - 1) / 2
    if BigInt(k.eligiblePairCount) > memberPairs then
      bad("eligiblePairCount", "more eligible pairs than member pairs")
    if k.status != BlockStatus.EMITTED && (k.emittedPairCount != 0 || k.coveredPairCount != 0)
    then bad("emittedPairCount", "only EMITTED blocks emit or suppress pairs")
    b ++= RecordChecks.derived(k.provenance, k.runId)
    b.result()

  given codec: RecordCodec[CandidateBlock] =
    RecordCodec(SchemaVersion.CandidateBlock, rw, validate)

/** A degenerate entity excluded from name or title blocking (never silently dropped). */
final case class BlockingExclusion(
    ref: StableRef,
    reasonCode: DegenerateReason,
    blockingVersion: String,
    runId: RunId,
    provenance: Provenance
)

object BlockingExclusion:
  given rw: ScholarJson.ReadWriter[BlockingExclusion] = ScholarJson.macroRW

  def validate(e: BlockingExclusion): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if SourceRefs.classify(e.ref).isEmpty then
      b += BlockingChecks.invariant("ref", "not a source-level reference")
    b ++= BlockingChecks.label("blockingVersion", e.blockingVersion)
    b ++= RecordChecks.derived(e.provenance, e.runId)
    b.result()

  given codec: RecordCodec[BlockingExclusion] =
    RecordCodec(SchemaVersion.BlockingExclusion, rw, validate)
