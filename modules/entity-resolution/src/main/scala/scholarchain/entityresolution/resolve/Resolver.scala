package scholarchain.entityresolution.resolve

import java.math.RoundingMode

import scholarchain.core.blocking.*
import scholarchain.core.enums.{MatchOutcome, SourceType}
import scholarchain.core.id.{CodePointOrder, Hashing, MatchDecisionId, RunId, SourceRefs}
import scholarchain.core.id.StableRef
import scholarchain.core.json.Wire
import scholarchain.core.model.{ExactGroupStatus, ExactIdentifierGroup, MatchDecision}
import scholarchain.core.provenance.Provenance
import scholarchain.entityresolution.io.{DblpRoute, Loaded, Origin}
import scholarchain.entityresolution.review.{Contexts, Features, GeneratedBy, InputChecks}
import scholarchain.entityresolution.review.{QueueBuilder, ReviewInputs, SideContext}
import scholarchain.entityresolution.review.VerifiedMembership

/** One candidate pair of the run: a MatchCandidate and/or co-members of a verified IDENTIFIER_GROUP
  * block (SPEC.md section 2). `groupKeys`: every verified group both sides are in.
  */
final case class PairInput(
    kind: CandidateEntityKind,
    pairId: CandidatePairId,
    a: CandidateSignature,
    b: CandidateSignature,
    generatedBy: GeneratedBy,
    candidate: Option[Loaded[MatchCandidate]],
    groupKeys: Vector[String]
)

/** A verified identifier group: complete membership from verified block members, status derived
  * from ALL members, and the authoritative schemes on which two members conflict.
  */
final case class GroupInfo(
    key: String,
    members: Vector[StableRef],
    status: ExactGroupStatus,
    internalConflicts: Vector[ErScheme]
)

/** One decided pair with everything the outputs need. */
final case class Decided(
    pair: PairInput,
    decision: MatchDecision,
    path: MatchPath,
    score: Score,
    ids: IdComparison,
    features: Map[String, Double],
    llm: Option[AdjudicationResult]
)

/** Fixed inputs of one ER run (one entity kind). */
final case class RunContext(
    kind: CandidateEntityKind,
    policy: KindPolicy,
    runId: RunId,
    createdAt: String,
    adjudicator: Adjudicator,
    cache: LlmCache,
    extras: Vector[ExtraIdentifier],
    llmMaxPairs: Int = PolicyConstants.LlmMaxPairsPerRun,
    /** SHA-256 of the `--extra-identifiers` file the extras came from (recorded in the manifest).
      */
    extrasFileSha256: Option[String] = None
)

/** Verified inputs: every fail-closed check of SPEC.md section 1 passed. */
final case class VerifiedInputs(
    in: ReviewInputs,
    vm: VerifiedMembership,
    sigs: Map[String, CandidateSignature],
    groups: Map[String, GroupInfo],
    maxBlockSize: Int
):
  val parents: Vector[RunId] =
    Vector(in.sourceRun.runId, in.blockingRun.runId).sortBy(_.value)(using CodePointOrder.ordering)
  lazy val contexts: Contexts = Contexts(in)

  /** p0r6: the record-level publication-type evidence of every DBLP work signature (its verified
    * DBLP sidecar record classification; SPEC.md section 25.2). Source works have none.
    */
  lazy val records: Map[String, RecordEvidence] =
    // p0r7 (ER-8, m1): never `groupBy(...).head`; a duplicate workId is refused by verify, and
    // throws here if a hand-built VerifiedInputs skipped it
    InputChecks.uniqueMap(
      in.dblpRoute.label(DblpRoute.Metadata),
      "workId",
      in.metadata
        .map(_.value)
        .filter(m => sigs.get(m.workId.value).exists(_.work.exists(_.refKind == RefKind.DBLP_WORK)))
    )(_.workId.value)(RecordEvidence.of)

  def recordOf(s: CandidateSignature): RecordEvidence =
    records.getOrElse(s.ref.value, RecordEvidence.Empty)

object VerifiedInputs:
  /** Runs the checks of the review-queue builder (membership verifier, versions, signatures equal
    * their sources, candidates, exact-identifier groups), then checks group status against the
    * complete membership and the blocking bounds against the configuration.
    */
  def verify(
      in: ReviewInputs,
      blocking: scholarchain.core.config.BlockingConfig,
      extras: Vector[ExtraIdentifier]
  ): Either[Vector[String], VerifiedInputs] =
    // p0r7 (ER-8, m1): duplicate input keys are rejected before any keyed map is built
    InputChecks.uniqueKeys(in) match
      case Vector() => verifyUnique(in, blocking, extras)
      case dups     => Left(dups)

  private def verifyUnique(
      in: ReviewInputs,
      blocking: scholarchain.core.config.BlockingConfig,
      extras: Vector[ExtraIdentifier]
  ): Either[Vector[String], VerifiedInputs] =
    VerifiedMembership.verify(in.blocks, in.members).flatMap { vm =>
      val sigs = InputChecks.uniqueMap(
        "candidate-signature/candidate-signature",
        "ref",
        in.signatures
      )(_.value.ref.value)(_.value)
      val checks = InputChecks.versions(in) ++ InputChecks.signaturesMatchSources(in) ++
        InputChecks.candidates(in, sigs) ++ InputChecks.groups(in, vm)
      val params = in.blockingRun.manifest.parameters
      val maxBlock = params.get("blocking.maxBlockSize").flatMap(_.toIntOption)
      val bounds = Vector(
        Option.when(!maxBlock.contains(blocking.maxBlockSize))(
          s"blocking run maxBlockSize ${maxBlock.getOrElse("missing")} != configuration " +
            s"${blocking.maxBlockSize}"
        ),
        Option.when(in.coauthorContextMaxTeamSize != blocking.coauthorContextMaxTeamSize)(
          s"blocking run coauthorContextMaxTeamSize ${in.coauthorContextMaxTeamSize} != " +
            s"configuration ${blocking.coauthorContextMaxTeamSize}"
        )
      ).flatten
      val unknownExtras = extras.filterNot(e => sigs.contains(e.ref.value))
      val extraErrs = unknownExtras.map(e => s"extra identifier for unknown ref ${e.ref.value}")
      if checks.nonEmpty || bounds.nonEmpty || extraErrs.nonEmpty then
        Left(checks ++ bounds ++ extraErrs)
      else
        val groups = groupInfos(vm, sigs, extras)
        val statusErrs = in.groups.flatMap { lg =>
          val g = lg.value
          InputChecks.keyKindOf(g).flatMap(k => groups.get(s"$k:${g.normalizedValue}")).collect {
            case gi if gi.status != g.status =>
              s"group ${gi.key}: status ${g.status} != ${gi.status} derived from all members"
          }
        }
        if statusErrs.nonEmpty then Left(statusErrs)
        else Right(VerifiedInputs(in, vm, sigs, groups, maxBlock.getOrElse(0)))
    }

  private def groupInfos(
      vm: VerifiedMembership,
      sigs: Map[String, CandidateSignature],
      extras: Vector[ExtraIdentifier]
  ): Map[String, GroupInfo] =
    vm.blocks.values
      .filter(_.status == BlockStatus.IDENTIFIER_GROUP)
      .map { k =>
        val ms = vm.members(k.blockId)
        val status = ExactIdentifierGroup.deriveStatus(ms.flatMap(SourceRefs.classify))
        val sides = ms.flatMap(m => sigs.get(m.value)).map(SideIds.of(_, extras))
        val internal = ErScheme.values.toVector
          .filter(s => s.conflicts && s.kind == k.entityKind)
          .filter { s =>
            val sets = sides.map(_.get(s)).filter(_.nonEmpty)
            sets.indices
              .exists(i => ((i + 1) until sets.size).exists(j => !sets(i).exists(sets(j).contains)))
          }
        k.renderedKey -> GroupInfo(k.renderedKey, ms, status, internal)
      }
      .toMap

/** Decision rules of er-resolution-v1 (SPEC.md sections 2-8, 10.1, 11). */
object Resolver:
  private def flag(f: Map[String, Double], k: String, v: Double): Boolean = f.get(k).contains(v)

  // HA18: the policy-independent header labels of `rulesFired` are immutable constants built once
  // (exactly the strings `build` interpolated per decision before) and reused by every decision.
  private val PathLabels: Map[MatchPath, String] =
    MatchPath.values.iterator.map(p => p -> s"path:$p").toMap
  private val EntityLabels: Map[CandidateEntityKind, String] =
    CandidateEntityKind.values.iterator.map(k => k -> s"entity:$k").toMap
  private val FeaturesLabel: String = s"features:${CandidateFeatures.Version}"
  private val ScoreLabel: String = s"score:${ErVersions.Score}"
  private val GeneratedByLabels: Map[GeneratedBy, String] =
    GeneratedBy.values.iterator.map(g => g -> s"generatedBy:$g").toMap

  /** HA18: the labels that depend on the run's kind policy (thresholds version and LLM band), built
    * once per decide invocation and reused by every decision of that invocation.
    */
  private final class RunLabels(ctx: RunContext):
    val thresholds: String = s"thresholds:${ctx.policy.policyVersion}"
    val band: String = bandRule(ctx)

  def fmt6(d: Double): String =
    java.math.BigDecimal(d).setScale(6, RoundingMode.HALF_EVEN).toPlainString

  /** Every candidate pair of one kind: MatchCandidates plus eligible co-members of verified
    * identifier groups (star pairs around the smallest DBLP member when a group exceeds
    * maxBlockSize). Ordered by pairId.
    */
  def pairs(v: VerifiedInputs, kind: CandidateEntityKind): Vector[PairInput] =
    val mcs = v.in.candidates.filter(_.value.entityKind == kind)
    val groupBlocks = v.vm.blocks.values
      .filter(k => k.status == BlockStatus.IDENTIFIER_GROUP && k.entityKind == kind)
      .toVector
      .sortBy(_.renderedKey)(using CodePointOrder.ordering)
    val keysOf: Map[String, Vector[String]] = groupBlocks
      .flatMap(k => v.vm.members(k.blockId).map(r => r.value -> k.renderedKey))
      .groupMap(_._1)(_._2)
    def eligible(a: CandidateSignature, b: CandidateSignature): Boolean =
      (a.researcher, b.researcher, a.work, b.work) match
        case (Some(x), Some(y), _, _) => Blocking.eligibleResearcher(x, y)
        case (_, _, Some(x), Some(y)) => Blocking.eligibleWork(x, y)
        case _                        => false
    val fromGroups = groupBlocks.flatMap { k =>
      val ms = v.vm.members(k.blockId).flatMap(m => v.sigs.get(m.value))
      val isDblp = (s: CandidateSignature) =>
        s.researcher.exists(_.refKind == RefKind.DBLP_MENTION) ||
          s.work.exists(_.refKind == RefKind.DBLP_WORK)
      if ms.size.toLong > v.maxBlockSize.toLong then
        ms.filter(isDblp).headOption.toVector.flatMap(hub => ms.filter(_ != hub).map(m => (hub, m)))
      else
        for
          i <- ms.indices.toVector
          j <- (i + 1) until ms.size
        yield (ms(i), ms(j))
    }
    val byId = scala.collection.mutable.LinkedHashMap.empty[String, PairInput]
    def put(x: CandidateSignature, y: CandidateSignature, mc: Option[Loaded[MatchCandidate]]) =
      CandidatePair.canonical(x.ref, y.ref).foreach { (ra, rb) =>
        val a = v.sigs(ra.value)
        val b = v.sigs(rb.value)
        if eligible(a, b) then
          val pid = CandidatePairId.of(kind, ra, rb)
          val prev = byId.get(pid.value)
          val shared = keysOf
            .getOrElse(ra.value, Vector.empty)
            .intersect(keysOf.getOrElse(rb.value, Vector.empty))
            .sorted(using CodePointOrder.ordering)
          val cand = mc.orElse(prev.flatMap(_.candidate))
          byId.update(
            pid.value,
            PairInput(
              kind,
              pid,
              a,
              b,
              QueueBuilder.generatedBy(cand.nonEmpty, shared.nonEmpty),
              cand,
              shared
            )
          )
      }
    mcs.foreach(lc => put(v.sigs(lc.value.refA.value), v.sigs(lc.value.refB.value), Some(lc)))
    fromGroups.foreach((x, y) => put(x, y, None))
    byId.values.toVector.sortBy(_.pairId.value)(using CodePointOrder.ordering)

  /** A decision before the LLM step: final, or pending in the LLM band. */
  private enum Pre:
    case Final(
        path: MatchPath,
        outcome: MatchOutcome,
        confidence: Double,
        codes: Vector[String],
        rules: Vector[String]
    )

    /** In the LLM band; `codes` are added to the band outcome's code (for example the p0r3
      * common-name cap `NO_INDEPENDENT_EVIDENCE`).
      */
    case Band(rules: Vector[String], codes: Vector[String] = Vector.empty)

  private final case class Prepared(
      pair: PairInput,
      features: Map[String, Double],
      ids: IdComparison,
      score: Score,
      pre: Pre,
      version: VersionEvidence = VersionEvidence.Absent
  )

  /** Codes of an accepting path that an override to UNRESOLVED / REJECTED drops. */
  private val AcceptCodes =
    Set("SCORE_ACCEPT", "DET_TITLE_YEAR_AUTHORS", "DET_SAME_WORK_POSITION", "LLM_ACCEPT")

  /** Applies the work-version guard (p0r3; as revised in p0r6 and p0r7, SPEC.md sections 24.3, 25.2
    * and 26.3) to a prepared decision. A CONFLICT stays CONFLICT. DISTINCT: REJECTED on every path
    * (exact-ID included). POSSIBLE and the provisional YEAR_AND_VENUE rule: an accepting or
    * LLM-band outcome becomes UNRESOLVED (never sent to the LLM); other outcomes only record the
    * rule. Since p0r7 the provisional rule's not-sent rule is `llm:not-sent:work-provisional`.
    */
  private def versionGuard(pre: Pre, ve: VersionEvidence, score: Score, band: String): Pre =
    (ve.level, pre) match
      case (VersionLevel.NONE, _)                                       => pre
      case (_, f: Pre.Final) if f.outcome == MatchOutcome.CONFLICT      => pre
      case (VersionLevel.DISTINCT, Pre.Final(path, _, _, codes, rules)) =>
        Pre.Final(
          path,
          MatchOutcome.REJECTED,
          score.confidence,
          codes.filterNot(AcceptCodes) ++ ve.code,
          rules ++ ve.rules
        )
      case (VersionLevel.DISTINCT, Pre.Band(rules, codes)) =>
        Pre.Final(
          MatchPath.PROBABILISTIC,
          MatchOutcome.REJECTED,
          score.confidence,
          codes ++ ve.code,
          (rules :+ band :+ ve.notSentRule) ++ ve.rules
        )
      case (_, Pre.Final(path, MatchOutcome.ACCEPTED, _, codes, rules)) =>
        Pre.Final(
          path,
          MatchOutcome.UNRESOLVED,
          score.confidence,
          codes.filterNot(AcceptCodes) ++ ve.code,
          rules ++ ve.rules
        )
      case (_, Pre.Band(rules, codes)) =>
        Pre.Final(
          MatchPath.PROBABILISTIC,
          MatchOutcome.UNRESOLVED,
          score.confidence,
          codes ++ ve.code,
          (rules :+ band :+ ve.notSentRule) ++ ve.rules
        )
      case (_, f: Pre.Final) => f.copy(rules = f.rules ++ ve.rules)

  /** Whether side A's work DOI has a verified DUPLICATE identifier group (researchers). */
  def doiGroupDuplicate(v: VerifiedInputs, p: PairInput): Boolean =
    p.a.researcher
      .flatMap(_.workDoi)
      .flatMap(d => v.groups.get(s"id-doi:$d"))
      .exists(_.status == ExactGroupStatus.DUPLICATE)

  /** The source that asserted a side's identifiers (from its ref: DBLP mention, OpenAlex or
    * Crossref author position or work, ORCID person record).
    */
  def assertingSource(s: CandidateSignature): String =
    SourceRefs.classify(s.ref).map(_.source.toString).getOrElse("UNKNOWN")

  /** `id-source:<SCHEME>:<source A>+<source B>` (sources sorted) for every matched scheme, so that
    * exact-ID metrics can be reported by the asserting sources.
    */
  def idSourceRules(p: PairInput, ids: IdComparison): Vector[String] =
    val srcs = Vector(assertingSource(p.a), assertingSource(p.b))
      .sorted(using CodePointOrder.ordering)
      .mkString("+")
    ids.matches.map(s => s"id-source:$s:$srcs")

  private def prepare(
      v: VerifiedInputs,
      ctx: RunContext,
      p: PairInput,
      labels: RunLabels
  ): Prepared =
    val f = Features.of(p.a, p.b, v.in.coauthorContextMaxTeamSize).getOrElse(Map.empty)
    // p0r6 (SPEC.md section 25.6): effective name features for comma forms and swapped name
    // orders on SUPPLIED pairs; `f` (features-v1) is recorded unchanged
    val nameOrder =
      if p.kind == CandidateEntityKind.RESEARCHER then
        NameOrder.effective(p.a, p.b, v.in.coauthorContextMaxTeamSize, f)
      else NameOrder.Effective(f, Vector.empty)
    val fe = nameOrder.features
    // p0r8 / p0r9 (SPEC.md sections 27.2 and 27.8): the module-local affiliation feature is added
    // ONLY to the features of the PROBABILISTIC score (`fs`); guards, deterministic rules,
    // independent evidence and every non-probabilistic score keep `fe`, and the recorded
    // `features` stay features-v1. Missing affiliations add nothing.
    val affiliation =
      if p.kind == CandidateEntityKind.RESEARCHER then AffiliationFeature.effective(p.a, p.b, fe)
      else AffiliationFeature.Effective(fe, Vector.empty)
    val fs = affiliation.features
    val sa = SideIds.of(p.a, ctx.extras)
    val sb = SideIds.of(p.b, ctx.extras)
    val ids0 = IdComparison.of(p.kind, sa, sb)
    val version =
      if p.kind == CandidateEntityKind.WORK then
        WorkVersions.of(
          p.a,
          p.b,
          sa,
          sb,
          f,
          ids0.matches.nonEmpty,
          v.recordOf(p.a),
          v.recordOf(p.b)
        )
      else VersionEvidence.Absent
    // SPEC 24.3: on a DISTINCT-evidenced pair, a preprint-server DOI against a publisher DOI is
    // evidence of two publication versions, not an authoritative identity conflict. Two different
    // publisher DOIs (and every other scheme) stay a conflict.
    val versionDoi = version.level == VersionLevel.DISTINCT &&
      ids0.conflicts.contains(ErScheme.DOI) && WorkVersions.doiDisjointnessIsVersion(sa, sb)
    val ids =
      if versionDoi then ids0.copy(conflicts = ids0.conflicts.filterNot(_ == ErScheme.DOI))
      else ids0
    val dup = p.kind == CandidateEntityKind.RESEARCHER && doiGroupDuplicate(v, p)
    // p0r9 (ER-9b, SPEC.md section 27.8): the score WITHOUT the affiliation feature is the score of
    // every non-PROBABILISTIC decision (EXACT_ID match / conflict / guard-UNRESOLVED,
    // DETERMINISTIC): their confidence, `score=` / `scoreConfidence=` rules, contributions and
    // reason codes are exactly those without affiliation. Only the PROBABILISTIC path (and the LLM
    // band it selects) uses `scoreProb` and records the affiliation rules.
    val score = Scorer.score(p.kind, fe, dup)
    val scoreProb = Scorer.score(p.kind, fs, dup)
    val idRules = ids.matches.map(s => s"exact-id.$s.match") ++
      ids.conflicts.map(s => s"exact-id.$s.conflict") ++
      Option.when(versionDoi)("exact-id.DOI.preprint-vs-publisher:version-evidence").toVector ++
      idSourceRules(p, ids) ++ ids.support ++
      ids.ignored ++ sa.extraSources.map("extra-source:a:" + _) ++
      sb.extraSources.map("extra-source:b:" + _) ++ nameOrder.rules
    val matchCodes = ids.matches.map(s => s"${s.code}_MATCH")
    val independent =
      if p.kind == CandidateEntityKind.RESEARCHER then IndependentEvidence.of(fe, dup)
      else Vector.empty
    val (pre0, used) =
      if ids.conflicts.nonEmpty then
        (
          Pre.Final(
            MatchPath.EXACT_ID,
            MatchOutcome.CONFLICT,
            score.confidence,
            ids.conflicts.map(s => s"${s.code}_CONFLICT") ++ matchCodes,
            idRules
          ),
          score
        )
      else if ids.matches.nonEmpty then
        (exactId(v, ctx, p, fe, ids, score, idRules, matchCodes), score)
      else
        deterministic(v, p, fe, idRules) match
          case Some(d) => (d, score)
          case None    =>
            (
              probabilistic(ctx, p.kind, scoreProb, idRules ++ affiliation.rules, independent),
              scoreProb
            )
    val pre = versionGuard(pre0, version, used, labels.band)
    Prepared(p, f, ids, used, pre, version)

  private def bandRule(ctx: RunContext): String =
    s"band:LLM[${ctx.policy.llmMin},${ctx.policy.llmMax})"

  private def exactId(
      v: VerifiedInputs,
      ctx: RunContext,
      p: PairInput,
      f: Map[String, Double],
      ids: IdComparison,
      score: Score,
      idRules: Vector[String],
      matchCodes: Vector[String]
  ): Pre =
    val sharedGroups = ids.sharedValues.flatMap { (s, value) =>
      val kind = s match
        case ErScheme.ORCID         => Some("id-orcid")
        case ErScheme.DBLP_PID      => Some("id-dblp-pid")
        case ErScheme.DOI           => Some("id-doi")
        case ErScheme.OPENALEX_WORK => Some("id-openalex-work")
        case _                      => None
      kind.flatMap(k => v.groups.get(s"$k:$value")).toVector ++
        (if s == ErScheme.ARXIV then arxivBaseGroup(v, value, ctx.extras).toVector
         else Vector.empty)
    }
    val guards = Vector.newBuilder[(String, String)]
    sharedGroups.foreach { g =>
      if g.status == ExactGroupStatus.CONFLICT then
        guards += s"guard.group-conflict:${g.key}" -> "ID_GROUP_CONFLICT"
      if g.status == ExactGroupStatus.DUPLICATE then
        guards += s"guard.group-duplicate:${g.key}" -> "ID_GROUP_DUPLICATE"
      if g.internalConflicts.nonEmpty then
        guards += s"guard.group-internal-conflict:${g.key}:${g.internalConflicts.mkString("+")}" ->
          "ID_GROUP_INTERNAL_CONFLICT"
    }
    p.kind match
      case CandidateEntityKind.RESEARCHER =>
        if flag(f, "name.familyEqual", 0.0) &&
          f.get("name.jw").exists(_ < PolicyConstants.GuardNameJwMin)
        then guards += "guard.name" -> "ID_NAME_INCOMPATIBLE"
        if flag(f, "work.doiEqual", 1.0) && f.get("position.absDiff").exists(_ >= 1.0) then
          guards += "guard.position" -> "ID_POSITION_MISMATCH"
      case CandidateEntityKind.WORK =>
        if f.get("title.tokenJaccard").exists(_ < PolicyConstants.GuardTitleJaccardMin) then
          guards += "guard.title" -> "ID_TITLE_INCOMPATIBLE"
    val g = guards.result().distinct
    if g.isEmpty then
      Pre.Final(
        MatchPath.EXACT_ID,
        MatchOutcome.ACCEPTED,
        PolicyConstants.ExactIdConfidence,
        matchCodes,
        idRules
      )
    else
      Pre.Final(
        MatchPath.EXACT_ID,
        MatchOutcome.UNRESOLVED,
        score.confidence,
        matchCodes ++ g.map(_._2),
        idRules ++ g.map(_._1)
      )

  /** The arXiv base group of `base` (gap G8, F5): the union of every verified identifier group
    * whose value has that version-stripped base (`id-arxiv:<base>vN`, `id-arxiv:<base>` and the
    * DataCite arXiv DOI groups `id-doi:10.48550/arxiv.<id>`), with the status derived from ALL its
    * members and its internal authoritative conflicts. None when no such group exists.
    */
  def arxivBaseGroup(
      v: VerifiedInputs,
      base: String,
      extras: Vector[ExtraIdentifier] = Vector.empty
  ): Option[GroupInfo] =
    val parts = v.groups.values.toVector
      .filter { g =>
        val i = g.key.indexOf(':')
        val (k, value) = (g.key.substring(0, i), g.key.substring(i + 1))
        (k == "id-arxiv" && IdRules.arxivBase(value) == base) ||
        (k == "id-doi" && IdRules.arxivOfDoi(value).contains(base))
      }
      .sortBy(_.key)(using CodePointOrder.ordering)
    Option.when(parts.nonEmpty) {
      val members = parts.flatMap(_.members).distinct.sortBy(_.value)(using CodePointOrder.ordering)
      val status = ExactIdentifierGroup.deriveStatus(members.flatMap(SourceRefs.classify))
      val sides = members.flatMap(m => v.sigs.get(m.value)).map(SideIds.of(_, extras))
      val internal = ErScheme.values.toVector
        .filter(s => s.conflicts && s.kind == CandidateEntityKind.WORK && s != ErScheme.ARXIV)
        .filter { s =>
          val sets = sides.map(_.get(s)).filter(_.nonEmpty)
          sets.indices
            .exists(i => ((i + 1) until sets.size).exists(j => !sets(i).exists(sets(j).contains)))
        } ++ parts.flatMap(_.internalConflicts).filterNot(_ == ErScheme.ARXIV)
      GroupInfo(s"arxiv-base:$base", members, status, internal.distinct.sortBy(_.ordinal))
    }

  private def deterministic(
      v: VerifiedInputs,
      p: PairInput,
      f: Map[String, Double],
      idRules: Vector[String]
  ): Option[Pre] =
    p.kind match
      case CandidateEntityKind.WORK =>
        Option.when(
          flag(f, "title.exactEqual", 1.0) && flag(f, "year.absDiff", 0.0) &&
            flag(f, "authors.countAbsDiff", 0.0) && flag(f, "authors.keyLcsRatio", 1.0)
        )(
          Pre.Final(
            MatchPath.DETERMINISTIC_BIBLIOGRAPHIC,
            MatchOutcome.ACCEPTED,
            PolicyConstants.DeterministicConfidence,
            Vector("DET_TITLE_YEAR_AUTHORS"),
            idRules :+ "det.work.title-year-authors"
          )
        )
      case CandidateEntityKind.RESEARCHER =>
        val doiDuplicate = doiGroupDuplicate(v, p)
        val coauthorOk =
          f.get("coauthor.jaccard").forall(_ >= PolicyConstants.DetCoauthorJaccardMin)
        Option.when(
          flag(f, "work.doiEqual", 1.0) && flag(f, "position.absDiff", 0.0) &&
            flag(f, "name.familyEqual", 1.0) && flag(f, "name.initialsCompatible", 1.0) &&
            !doiDuplicate && coauthorOk
        )(
          Pre.Final(
            MatchPath.DETERMINISTIC_BIBLIOGRAPHIC,
            MatchOutcome.ACCEPTED,
            PolicyConstants.DeterministicConfidence,
            Vector("DET_SAME_WORK_POSITION"),
            idRules :+ "det.researcher.same-work-position"
          )
        )

  /** The PROBABILISTIC path. p0r3 common-name cap (SPEC.md section 24.4): a RESEARCHER pair in the
    * accept band without independent evidence ([[IndependentEvidence]]) is not ACCEPTED; it is
    * capped into the LLM band (`cap.researcher.no-independent-evidence`,
    * `NO_INDEPENDENT_EVIDENCE`), so it is UNRESOLVED unless a valid adjudication accepts it (a
    * weak, C4-bounded link).
    */
  private def probabilistic(
      ctx: RunContext,
      kind: CandidateEntityKind,
      score: Score,
      idRules: Vector[String],
      independent: Vector[String]
  ): Pre =
    val c = score.confidence
    ctx.policy.band(c) match
      case Band.ACCEPT if kind == CandidateEntityKind.RESEARCHER && independent.isEmpty =>
        Pre.Band(
          idRules :+ "cap.researcher.no-independent-evidence",
          Vector("NO_INDEPENDENT_EVIDENCE")
        )
      case Band.ACCEPT =>
        Pre.Final(
          MatchPath.PROBABILISTIC,
          MatchOutcome.ACCEPTED,
          c,
          Vector("SCORE_ACCEPT"),
          idRules ++ independent.map("independent-evidence:" + _)
        )
      case Band.REJECT =>
        Pre.Final(
          MatchPath.PROBABILISTIC,
          MatchOutcome.REJECTED,
          c,
          Vector("SCORE_REJECT"),
          idRules
        )
      case Band.UNRESOLVED =>
        Pre.Final(
          MatchPath.PROBABILISTIC,
          MatchOutcome.UNRESOLVED,
          c,
          Vector("BAND_UNRESOLVED"),
          idRules
        )
      case Band.LLM => Pre.Band(idRules)

  private def identifiersOf(sides: Vector[SideIds]): Vector[String] =
    sides
      .flatMap(s => s.all ++ s.values.values.flatten)
      .distinct
      .sorted(using CodePointOrder.ordering)

  def adjudicationInput(
      v: VerifiedInputs,
      ctx: RunContext,
      p: PairInput,
      f: Map[String, Double],
      ids: IdComparison
  ): AdjudicationInput =
    val (sideA, _) = v.contexts.side(p.a)
    val (sideB, _) = v.contexts.side(p.b)
    AdjudicationInput(
      schemaVersion = ErVersions.AdjudicateInput,
      pairId = p.pairId.value,
      entityKind = p.kind,
      policyVersion = ctx.policy.policyVersion,
      promptVersion = ErVersions.Prompt,
      sideA = sideA,
      sideB = sideB,
      identifiers = identifiersOf(Vector(SideIds.of(p.a, ctx.extras), SideIds.of(p.b, ctx.extras))),
      features = f,
      band = s"[${ctx.policy.llmMin},${ctx.policy.llmMax})",
      authoritativeConflicts = ids.conflicts.map(_.toString)
    )

  /** Provenance of a module record derived in this ER run. */
  def stepProvenance(
      v: VerifiedInputs,
      ctx: RunContext,
      step: String,
      supportRef: Option[String]
  ): Provenance =
    Provenance(
      sourceType = SourceType.SCHOLARCHAIN,
      inputRunIds = v.parents,
      supportRef = supportRef,
      step = step,
      stepVersion = ErVersions.StepVersion,
      policyVersion = Some(ctx.policy.policyVersion),
      runId = ctx.runId
    )

  /** Decides every pair of one kind. Deterministic for fixed inputs, run ID and creation time. */
  def decide(v: VerifiedInputs, ctx: RunContext): Vector[Decided] =
    val labels = RunLabels(ctx)
    val prepared = pairs(v, ctx.kind).map(prepare(v, ctx, _, labels))
    val bandOrder = prepared
      .filter(_.pre.isInstanceOf[Pre.Band])
      .map(_.pair.pairId.value)
      .sortBy(id => Hashing.digest("er-llm-budget", id))
    val sent = bandOrder.take(math.max(0, ctx.llmMaxPairs)).toSet
    prepared.map(pr => decideOne(v, ctx, labels, pr, sent(pr.pair.pairId.value)))

  private def decideOne(
      v: VerifiedInputs,
      ctx: RunContext,
      labels: RunLabels,
      pr: Prepared,
      sent: Boolean
  ): Decided =
    pr.pre match
      case Pre.Final(path, outcome, conf, codes, rules) =>
        build(v, ctx, labels, pr, path, outcome, conf, codes, rules, None)
      case Pre.Band(rules, extraCodes) =>
        val band = labels.band
        if !sent then
          build(
            v,
            ctx,
            labels,
            pr,
            MatchPath.PROBABILISTIC,
            MatchOutcome.UNRESOLVED,
            pr.score.confidence,
            extraCodes :+ "LLM_BUDGET",
            rules :+ band :+ "llm:budget-exceeded",
            None
          )
        else
          val input = adjudicationInput(v, ctx, pr.pair, pr.features, pr.ids)
          val r = Adjudication.run(
            ctx.adjudicator,
            ctx.cache,
            input,
            Some(stepProvenance(v, ctx, ErVersions.AdjudicateStep, Some(pr.pair.pairId.value)))
          )
          val path = if r.answered then MatchPath.LLM_ADJUDICATED else MatchPath.PROBABILISTIC
          val llmRules = Vector(s"llm:${r.code}", s"llm.model:${ctx.adjudicator.modelVersion}") ++
            r.llmConfidence.map(c => s"llm.confidence=${fmt6(c)}")
          // defense in depth (p0r3): version-evidenced pairs never reach the band (versionGuard),
          // and an LLM accept for such a pair would be overridden here
          val (outcome, codes, more) =
            if r.outcome == MatchOutcome.ACCEPTED && pr.version.present then
              val o =
                if pr.version.level == VersionLevel.DISTINCT then MatchOutcome.REJECTED
                else MatchOutcome.UNRESOLVED
              (
                o,
                (extraCodes :+ r.code).filterNot(AcceptCodes) ++ pr.version.code,
                pr.version.rules :+ pr.version.llmOverrideRule
              )
            else (r.outcome, extraCodes :+ r.code, Vector.empty)
          build(
            v,
            ctx,
            labels,
            pr,
            path,
            outcome,
            pr.score.confidence,
            codes,
            rules ++ (band +: llmRules) ++ more,
            Some(r)
          )

  /** Decides one pair with an explicit version evidence (tests of the defense-in-depth override:
    * the version guard normally keeps such pairs out of the LLM band).
    */
  private[resolve] def decideWithVersion(
      v: VerifiedInputs,
      ctx: RunContext,
      p: PairInput,
      ve: VersionEvidence
  ): Decided =
    val labels = RunLabels(ctx)
    decideOne(v, ctx, labels, prepare(v, ctx, p, labels).copy(version = ve), sent = true)

  private def build(
      v: VerifiedInputs,
      ctx: RunContext,
      labels: RunLabels,
      pr: Prepared,
      path: MatchPath,
      outcome: MatchOutcome,
      confidence: Double,
      codes: Vector[String],
      rules: Vector[String],
      llm: Option[AdjudicationResult]
  ): Decided =
    val p = pr.pair
    // HA18: the first five labels and `generatedBy:` are shared constants (same strings as
    // s"path:$path", s"entity:${p.kind}", s"features:${CandidateFeatures.Version}",
    // s"score:${ErVersions.Score}", s"thresholds:${ctx.policy.policyVersion}" and
    // s"generatedBy:${p.generatedBy}"); the pair-specific labels are built per decision as before
    val header = Vector(
      PathLabels(path),
      EntityLabels(p.kind),
      FeaturesLabel,
      ScoreLabel,
      labels.thresholds,
      s"score=${fmt6(pr.score.raw)}",
      s"scoreConfidence=${fmt6(pr.score.confidence)}",
      s"candidate:${p.pairId.value}",
      GeneratedByLabels(p.generatedBy)
    ) ++ p.groupKeys.map(k => s"group:$k")
    val scoreRules = pr.score.contributions.map(_.rule)
    val prov = Provenance(
      sourceType = SourceType.SCHOLARCHAIN,
      inputRunIds = v.parents,
      supportRef = Some(p.pairId.value),
      step = ErVersions.DecideStep,
      stepVersion = ErVersions.StepVersion,
      policyVersion = Some(ctx.policy.policyVersion),
      runId = ctx.runId
    )
    val d = MatchDecision(
      decisionId = MatchDecisionId.of(p.a.ref, p.b.ref, ctx.policy.policyVersion, ctx.runId),
      sourceId = p.a.ref,
      targetId = p.b.ref,
      features = pr.features,
      rulesFired = header ++ rules ++ scoreRules,
      decision = outcome,
      confidence = confidence,
      reasonCodes = codes.distinct.sorted(using CodePointOrder.ordering),
      policyVersion = ctx.policy.policyVersion,
      modelOrPromptVersion = Option.when(path == MatchPath.LLM_ADJUDICATED)(
        Adjudication.modelOrPromptVersion(ctx.adjudicator.modelVersion)
      ),
      decidedAt = ctx.createdAt,
      runId = ctx.runId,
      provenance = prov
    )
    Decided(p, d, path, pr.score, pr.ids, pr.features, llm)

  /** The decision's evidence origins and source context of both sides. */
  def sides(v: VerifiedInputs, p: PairInput): (SideContext, SideContext, Vector[Origin]) =
    val (a, oa) = v.contexts.side(p.a)
    val (b, ob) = v.contexts.side(p.b)
    (a, b, oa ++ ob ++ p.candidate.map(_.origin).toVector)

  /** Every decision must pass the core codec (validation included). */
  def encode(d: MatchDecision): Either[Vector[String], String] =
    Wire.encode(d).left.map(_.map(f => s"decision ${d.decisionId.value}: $f"))
