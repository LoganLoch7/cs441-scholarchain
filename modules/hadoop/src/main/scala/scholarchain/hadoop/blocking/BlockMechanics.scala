package scholarchain.hadoop.blocking

import scholarchain.core.blocking.{BlockKey, BlockStatus, Blocking, CandidateEntityKind}
import scholarchain.core.blocking.{CandidateFeatures, CandidatePair, CandidatePairId}
import scholarchain.core.blocking.{CandidateSignature, KeyResult, RefKind}
import scholarchain.core.id.CodePointOrder

/** Hadoop-side blocking mechanics (entity-resolution specification section 6): block status from
  * the member count, pair enumeration inside a block, and the calls into core. EVERY decision about
  * keys, fallback keys, eligibility, identifier-group coverage and feature values is a call to core
  * `Blocking` / `CandidateFeatures`; nothing here decides a match, a threshold or a confidence.
  */
object BlockMechanics:
  /** The keys of one signature (core `Blocking.researcherKeys` / `workKeys`). */
  def keysOf(sig: CandidateSignature): KeyResult =
    (sig.researcher, sig.work) match
      case (Some(r), _) => Blocking.researcherKeys(r)
      case (_, Some(w)) => Blocking.workKeys(w)
      case _            => KeyResult(Vector.empty, None)

  /** The keys one level below an oversize key (core fallback rules); empty = none. */
  def fallbackOf(
      sig: CandidateSignature,
      oversize: BlockKey,
      coauthorContextMaxTeamSize: Int
  ): Vector[BlockKey] =
    (sig.researcher, sig.work) match
      case (Some(r), _) => Blocking.researcherFallback(r, oversize, coauthorContextMaxTeamSize)
      case (_, Some(w)) => Blocking.workFallback(w, oversize)
      case _            => Vector.empty

  /** Whether an empty researcher fallback is due to the coauthor-context bound (counter
    * DEGENERATE_COAUTHOR_CONTEXT): the next level would be a context key, and the signature is a
    * person (no context) or its team is unknown or larger than the bound.
    */
  def contextDegenerate(
      sig: CandidateSignature,
      oversize: BlockKey,
      coauthorContextMaxTeamSize: Int
  ): Boolean =
    sig.researcher.exists { r =>
      Set("rn", "rng", "rt").contains(oversize.kind) &&
      fallbackOf(sig, oversize, coauthorContextMaxTeamSize).isEmpty &&
      (r.refKind == RefKind.SOURCE_PERSON || !r.teamSize.exists(_ <= coauthorContextMaxTeamSize))
    }

  /** The status of a block of `memberCount` distinct members; None for a singleton (no record). */
  def status(key: BlockKey, memberCount: Long, maxBlockSize: Int): Option[BlockStatus] =
    if key.level == 0 then Some(BlockStatus.IDENTIFIER_GROUP)
    else if memberCount <= 1 then None
    else if memberCount <= maxBlockSize.toLong then Some(BlockStatus.EMITTED)
    else if Blocking.FallbackKinds(key.kind) then Some(BlockStatus.OVERSIZE_FALLBACK)
    else Some(BlockStatus.OVERSIZE_UNRESOLVED)

  enum PairOutcome:
    case Emitted, Covered, Ineligible, SameWork

  /** One pair of a block, classified with core rules only. */
  def classify(a: CandidateSignature, b: CandidateSignature): PairOutcome =
    (a.researcher, b.researcher, a.work, b.work) match
      case (Some(x), Some(y), _, _) =>
        if !Blocking.eligibleResearcher(x, y) then
          val sameWork = x.refKind == RefKind.DBLP_MENTION && y.refKind == RefKind.DBLP_MENTION &&
            x.workRef.nonEmpty && x.workRef == y.workRef
          if sameWork then PairOutcome.SameWork else PairOutcome.Ineligible
        else if Blocking.coveredByIdentifierGroup(x, y) then PairOutcome.Covered
        else PairOutcome.Emitted
      case (_, _, Some(x), Some(y)) =>
        if !Blocking.eligibleWork(x, y) then PairOutcome.Ineligible
        else if Blocking.coveredByIdentifierGroup(x, y) then PairOutcome.Covered
        else PairOutcome.Emitted
      case _ => PairOutcome.Ineligible

  final case class Enumerated(
      emitted: Vector[(CandidateSignature, CandidateSignature)],
      eligible: Long,
      covered: Long,
      ineligible: Long,
      sameWork: Long
  )

  /** All member pairs (i < j) of an EMITTED block, in canonical (code-point) order. */
  def enumerate(members: Vector[CandidateSignature]): Enumerated =
    val sorted = members.distinctBy(_.ref.value).sortBy(_.ref.value)(using CodePointOrder.ordering)
    val emitted = Vector.newBuilder[(CandidateSignature, CandidateSignature)]
    var eligible = 0L
    var covered = 0L
    var ineligible = 0L
    var sameWork = 0L
    for
      i <- sorted.indices
      j <- (i + 1) until sorted.size
    do
      classify(sorted(i), sorted(j)) match
        case PairOutcome.Emitted =>
          eligible += 1
          emitted += (sorted(i) -> sorted(j))
        case PairOutcome.Covered =>
          eligible += 1
          covered += 1
        case PairOutcome.Ineligible => ineligible += 1
        case PairOutcome.SameWork   => sameWork += 1
    Enumerated(emitted.result(), eligible, covered, ineligible, sameWork)

  /** The candidate pair ID of two signatures (core formula, canonical order). */
  def pairId(a: CandidateSignature, b: CandidateSignature): Option[CandidatePairId] =
    CandidatePair.canonical(a.ref, b.ref).map((x, y) => CandidatePair.pairId(a.entityKind, x, y))

  /** features-v1 values of a pair (core `CandidateFeatures`). */
  def features(
      a: CandidateSignature,
      b: CandidateSignature,
      coauthorContextMaxTeamSize: Int
  ): Map[String, Double] =
    (a.researcher, b.researcher, a.work, b.work) match
      case (Some(x), Some(y), _, _) =>
        CandidateFeatures.researcher(x, y, coauthorContextMaxTeamSize)
      case (_, _, Some(x), Some(y)) => CandidateFeatures.work(x, y)
      case _                        => Map.empty

  /** The entity kind of a key kind (core `Blocking.entityKindOf`). */
  def entityKindOf(kind: String): CandidateEntityKind =
    Blocking
      .entityKindOf(kind)
      .getOrElse(throw IllegalArgumentException(s"'$kind' is not a ${Blocking.Version} key kind"))
