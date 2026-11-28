package scholarchain.entityresolution.io

import scholarchain.core.blocking.*
import scholarchain.core.model.*
import scholarchain.core.provenance.Provenance

// HA18: after decoding and validation, replaces repeated low-cardinality metadata strings of the
// loaded input records by shared instances. Every returned record is EQUAL to its argument (same
// values, same collection order); only object identity changes, so every decision, ordering,
// cluster, registry entry and serialized byte is unchanged.
//
// Shared through the invocation-scoped, bounded MetadataPool:
//   - every Provenance (top-level and nested in author mentions and external identifiers):
//     runId, the inputRunIds elements and the list itself, step, stepVersion, snapshot,
//     policyVersion (sourceType is an enum value and already shared);
//   - the record-level runId and version labels of derived records: blockingVersion (signatures,
//     blocks, block members, candidates), featureVersion, normalizeVersion and datasetSnapshot
//     (candidates).
// Shared through immutable policy constants (no pool entry): the features-v1 key names of a
// MatchCandidate's features map are replaced by the identical key instances of the core sets
// CandidateFeatures.ResearcherKeys / WorkKeys; an unknown key is kept as decoded.
// Deliberately NOT shared: sourceRecordId, supportRef, every StableRef, pair, block, work, mention
// or decision ID, names, titles, DOIs and other identifier values, affiliation and venue text,
// block keys and kinds, digests and validation findings.
// A pool with maxPooledEntries = 0 (MetadataPool.Disabled, the test seam) disables ALL input
// sharing, the constant feature keys included, so a load keeps the records as decoded.
final class InputSharing(val pool: MetadataPool):
  private val shareConstants: Boolean = pool.limits.maxPooledEntries > 0

  private def text(s: String): String = pool.share(s)

  private def optText(o: Option[String]): Option[String] = o match
    case Some(s) =>
      val t = pool.share(s)
      if t eq s then o else Some(t)
    case None => o

  // `f` over `v`; `v` itself when no element changed identity
  private def mapVec[A <: AnyRef](v: Vector[A])(f: A => A): Vector[A] =
    var changed = false
    val out = v.map { a =>
      val b = f(a)
      if !(b eq a) then changed = true
      b
    }
    if changed then out else v

  def provenance(p: Provenance): Provenance =
    val runId = pool.shareRunId(p.runId)
    val inputs = pool.shareRunIds(p.inputRunIds)
    val step = text(p.step)
    val stepVersion = text(p.stepVersion)
    val snapshot = optText(p.snapshot)
    val policy = optText(p.policyVersion)
    val sameIds = (runId.value eq p.runId.value) && (inputs eq p.inputRunIds)
    val sameSteps = (step eq p.step) && (stepVersion eq p.stepVersion)
    val sameLabels = (snapshot eq p.snapshot) && (policy eq p.policyVersion)
    if sameIds && sameSteps && sameLabels then p
    else
      p.copy(
        runId = runId,
        inputRunIds = inputs,
        step = step,
        stepVersion = stepVersion,
        snapshot = snapshot,
        policyVersion = policy
      )

  def externalId(e: ExternalIdentifier): ExternalIdentifier =
    val p = provenance(e.provenance)
    if p eq e.provenance then e else e.copy(provenance = p)

  def mention(m: AuthorMention): AuthorMention =
    val ids = mapVec(m.sourceAuthorIds)(externalId)
    val p = provenance(m.provenance)
    if (ids eq m.sourceAuthorIds) && (p eq m.provenance) then m
    else m.copy(sourceAuthorIds = ids, provenance = p)

  def work(w: WorkRecord): WorkRecord =
    val authors = mapVec(w.authors)(mention)
    val ids = mapVec(w.externalIds)(externalId)
    val p = provenance(w.provenance)
    if (authors eq w.authors) && (ids eq w.externalIds) && (p eq w.provenance) then w
    else w.copy(authors = authors, externalIds = ids, provenance = p)

  def metadata(m: DblpWorkMetadata): DblpWorkMetadata =
    val p = provenance(m.provenance)
    if p eq m.provenance then m else m.copy(provenance = p)

  def sourceAuthor(a: SourceAuthor): SourceAuthor =
    val ids = mapVec(a.sourceAuthorIds)(externalId)
    val affs = mapVec(a.affiliations)(externalId)
    if (ids eq a.sourceAuthorIds) && (affs eq a.affiliations) then a
    else a.copy(sourceAuthorIds = ids, affiliations = affs)

  def sourceWork(w: SourceWork): SourceWork =
    val ids = mapVec(w.externalIds)(externalId)
    val authors = mapVec(w.authors)(sourceAuthor)
    val p = provenance(w.provenance)
    if (ids eq w.externalIds) && (authors eq w.authors) && (p eq w.provenance) then w
    else w.copy(externalIds = ids, authors = authors, provenance = p)

  def employment(e: SourceEmployment): SourceEmployment =
    e.organizationId match
      case Some(id) =>
        val shared = externalId(id)
        if shared eq id then e else e.copy(organizationId = Some(shared))
      case None => e

  def person(sp: SourcePerson): SourcePerson =
    val emp = mapVec(sp.employments)(employment)
    val p = provenance(sp.provenance)
    if (emp eq sp.employments) && (p eq sp.provenance) then sp
    else sp.copy(employments = emp, provenance = p)

  def signature(s: CandidateSignature): CandidateSignature =
    val version = text(s.blockingVersion)
    val runId = pool.shareRunId(s.runId)
    val p = provenance(s.provenance)
    val same = (version eq s.blockingVersion) && (runId.value eq s.runId.value)
    if same && (p eq s.provenance) then s
    else s.copy(blockingVersion = version, runId = runId, provenance = p)

  def block(k: CandidateBlock): CandidateBlock =
    val version = text(k.blockingVersion)
    val runId = pool.shareRunId(k.runId)
    val p = provenance(k.provenance)
    val same = (version eq k.blockingVersion) && (runId.value eq k.runId.value)
    if same && (p eq k.provenance) then k
    else k.copy(blockingVersion = version, runId = runId, provenance = p)

  def member(m: CandidateBlockMember): CandidateBlockMember =
    val version = text(m.blockingVersion)
    val runId = pool.shareRunId(m.runId)
    val p = provenance(m.provenance)
    val same = (version eq m.blockingVersion) && (runId.value eq m.runId.value)
    if same && (p eq m.provenance) then m
    else m.copy(blockingVersion = version, runId = runId, provenance = p)

  def group(g: ExactIdentifierGroup): ExactIdentifierGroup =
    val p = provenance(g.provenance)
    if p eq g.provenance then g else g.copy(provenance = p)

  def candidate(c: MatchCandidate): MatchCandidate =
    val features = if shareConstants then InputSharing.featureKeys(c.features) else c.features
    val blocking = text(c.blockingVersion)
    val feature = text(c.featureVersion)
    val normalize = text(c.normalizeVersion)
    val snapshot = text(c.datasetSnapshot)
    val runId = pool.shareRunId(c.runId)
    val p = provenance(c.provenance)
    val sameVersions = (blocking eq c.blockingVersion) && (feature eq c.featureVersion)
    val sameLabels = (normalize eq c.normalizeVersion) && (snapshot eq c.datasetSnapshot)
    val sameRefs = (features eq c.features) && (runId.value eq c.runId.value)
    if sameVersions && sameLabels && sameRefs && (p eq c.provenance) then c
    else
      c.copy(
        features = features,
        blockingVersion = blocking,
        featureVersion = feature,
        normalizeVersion = normalize,
        datasetSnapshot = snapshot,
        runId = runId,
        provenance = p
      )

object InputSharing:
  // no sharing: every record is returned as it was decoded
  def disabled: InputSharing = InputSharing(MetadataPool(MetadataPool.Disabled))

  // the features-v1 key names (immutable core constants), each mapped to its own instance
  private val FeatureNames: Map[String, String] =
    (CandidateFeatures.ResearcherKeys ++ CandidateFeatures.WorkKeys).iterator.map(k => k -> k).toMap

  // `f` with every features-v1 key replaced by the identical constant key instance; `f` itself
  // when every key already is that instance. Map.map keeps the map kind and, for equal keys, the
  // iteration order, so the result is equal to `f` and iterates identically.
  def featureKeys(f: Map[String, Double]): Map[String, Double] =
    if f.forall((k, _) => FeatureNames.get(k).forall(_ eq k)) then f
    else f.map((k, v) => FeatureNames.getOrElse(k, k) -> v)
