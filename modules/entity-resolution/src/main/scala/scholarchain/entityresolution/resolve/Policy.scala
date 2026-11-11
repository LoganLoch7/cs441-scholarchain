package scholarchain.entityresolution.resolve

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path

import scholarchain.core.blocking.{Blocking, CandidateEntityKind, CandidateFeatures}
import scholarchain.core.config.{ConfigLoader, EntityResolutionConfig, ScholarChainConfig}
import scholarchain.core.id.Hashing
import scholarchain.core.json.ScholarJson

/** Versions of er-resolution-v1 (SPEC.md). Changing any of them is a match-policy change. */
object ErVersions:
  val Policy = "er-resolution-v1"
  val Score = "er-score-v1"
  val Prompt = "er-adjudicate-prompt-v1"
  val AdjudicateInput = "er-adjudicate-input-v1"
  val AdjudicateOutput = "er-adjudicate-output-v1"
  val RunStep = "entity-resolution.resolve"
  val DecideStep = "entity-resolution.decide"
  val ClusterStep = "entity-resolution.cluster"
  val AdjudicateStep = "entity-resolution.adjudicate"
  val ReviewStep = "entity-resolution.review"
  val StepVersion = "er-resolution-v1"
  val RunReport = "er-run-report-v1"
  val PolicyDescriptor = "er-policy-descriptor-v2"

  /** How a recorded tree state was obtained: always the caller's attestation (`--tree-state`); the
    * tool runs no git command and cannot verify it (ER-4, Minor 8).
    */
  val TreeStateSource = "attested-by-caller"

  /** `er-resolution-v1.<thresholdSet>.<kind>` (gap G1: one config file per entity kind). */
  def kindSuffix(kind: CandidateEntityKind): String = kind.toString.toLowerCase

/** Path of a decision (SPEC.md section 2), in clustering rank order. */
enum MatchPath(val rank: Int):
  case EXACT_ID extends MatchPath(0)
  case DETERMINISTIC_BIBLIOGRAPHIC extends MatchPath(1)
  case PROBABILISTIC extends MatchPath(2)
  case LLM_ADJUDICATED extends MatchPath(3)

  /** EXACT_ID and DETERMINISTIC edges are strong; PROBABILISTIC and LLM edges are weak. */
  def strong: Boolean = rank <= 1

object MatchPath:
  given ScholarJson.ReadWriter[MatchPath] =
    ScholarJson.enumReadWriter("MatchPath", MatchPath.values)

/** Policy constants of er-resolution-v1. PROVISIONAL (p0r12): the values were set a priori from
  * domain reasoning, and none was tuned on a label. This is a statement about value provenance
  * only: later policy revisions were authored after calibration outcomes and held-out exposure
  * (records closeout E5, SPEC.md section 27.12); no claim of blindness or independence is made.
  * Thresholds (bands) are NOT here: they come from configuration (EntityResolutionConfig).
  */
object PolicyConstants:
  val ExactIdConfidence = 0.99
  val DeterministicConfidence = 0.98
  val LlmAcceptMinConfidence = 0.80
  val LlmMaxPairsPerRun = 200
  val GuardNameJwMin = 0.80
  val GuardTitleJaccardMin = 0.50
  val DetCoauthorJaccardMin = 0.5

  /** p0r3 (ER-5): `title.tokenJaccard` at or above which two works with version evidence are
    * versions of one paper (SPEC.md section 24.3).
    */
  val VersionTitleJaccardMin = 0.9

  /** p0r3 (ER-5): the `affiliation.tokenJaccard` minimum of the common-name independent-evidence
    * route (SPEC.md section 24.4). INERT (records closeout E4, SPEC.md section 27.12):
    * `affiliation.tokenJaccard` is a features-v1 key that is NEVER present in v1 (features-v1 never
    * computes it), so this route never fires; affiliation is NOT independent evidence
    * (`affiliation.independentEvidence=false`; the module-local `er-affiliation-v1` comparison is
    * never read by the cap). The constant and its rendered entry are kept unchanged because they
    * are part of the recorded p0r12 policy descriptor.
    */
  val AffiliationCompatibleMin = 0.5

  def rendered: Vector[String] = Vector(
    s"exactIdConfidence=$ExactIdConfidence",
    s"deterministicConfidence=$DeterministicConfidence",
    s"llmAcceptMinConfidence=$LlmAcceptMinConfidence",
    s"llmMaxPairsPerRun=$LlmMaxPairsPerRun",
    s"guard.name.jwMin=$GuardNameJwMin",
    s"guard.title.tokenJaccardMin=$GuardTitleJaccardMin",
    s"det.researcher.coauthorJaccardMin=$DetCoauthorJaccardMin",
    s"guard.work-version.titleJaccardMin=$VersionTitleJaccardMin",
    s"independent.affiliation.tokenJaccardMin=$AffiliationCompatibleMin",
    s"work-version.preprintDoiPrefixes=${WorkVersions.PreprintDoiPrefixes.mkString(",")}",
    "work-version.preprintVenueTokens=" +
      WorkVersions.PreprintVenueTokens.toVector.sorted.mkString(","),
    "work-version.publishedDblpRecordTypes=" +
      WorkVersions.PublishedDblpRecordTypes.toVector.map(_.element).sorted.mkString(","),
    s"name-order.version=${NameOrder.Version}",
    s"affiliation.version=${AffiliationFeature.Version}" +
      s"(${scholarchain.core.blocking.AffiliationCompatibility.Version})",
    s"affiliation.effectiveKey=${AffiliationFeature.Key}",
    "affiliation.independentEvidence=false"
  )

/** Where a probabilistic confidence falls (SPEC.md section 7). */
enum Band:
  case ACCEPT, REJECT, LLM, UNRESOLVED

/** The bands of one entity kind, from that kind's EntityResolutionConfig. */
final case class KindPolicy(
    kind: CandidateEntityKind,
    policyVersion: String,
    thresholdSet: String,
    accept: Double,
    reject: Double,
    llmMin: Double,
    llmMax: Double
):
  /** `c >= accept`: ACCEPT; `c <= reject`: REJECT; `llmMin <= c < llmMax`: LLM; else UNRESOLVED. */
  def band(c: Double): Band =
    if c >= accept then Band.ACCEPT
    else if c <= reject then Band.REJECT
    else if c >= llmMin && c < llmMax then Band.LLM
    else Band.UNRESOLVED

  def rendered: Vector[String] = Vector(
    s"kind=$kind",
    s"policyVersion=$policyVersion",
    s"thresholdSet=$thresholdSet",
    s"accept=$accept",
    s"reject=$reject",
    s"llmMin=$llmMin",
    s"llmMax=$llmMax"
  )

object KindPolicy:
  given ScholarJson.ReadWriter[KindPolicy] = ScholarJson.macroRW

  private val Label = """[0-9A-Za-z][0-9A-Za-z_-]{0,15}""".r

  /** Threshold-set labels that configuration files, ER runs used for evaluation, calibration
    * reports and freeze records may no longer use. `p0` named both p0 revision 1 (ER-2) and
    * revision 2 (ER-3) and was retired in ER-4; `p0r2` (revision 2) is superseded by `p0r3` and
    * retired for new runs in ER-5; `p0r3` (revision 3, whose recorded runs er-run-v4 used the
    * pre-ER-5b preprint-DOI behaviour) is superseded by `p0r4` (ER-5b fix) and retired for new
    * runs; `p0r4` (cited by er-run-v6) is superseded by `p0r5` (ER-6: identifier-type distinctness
    * regardless of title, cluster constraint C5) and retired for new runs; `p0r5` (cited by
    * er-run-v7) is superseded by `p0r6` (ER-7: record-level publication-type evidence, the named
    * provisional year-and-venue rule, name-order handling on supplied pairs) and retired for new
    * runs; `p0r6` (cited by er-run-v8) is superseded by `p0r7` (ER-8: provisional year-and-venue
    * decisions named as provisional in every rule string, duplicate input keys rejected, code
    * identity `er-code-digest-v4`) and retired for new runs; `p0r7` (cited by er-run-v9 to
    * er-run-v11 and the evaluated checkpoint) is superseded by `p0r8` (ER-9: the module-local
    * affiliation feature `er-affiliation-v1`, the selectable production LLM adapter, code identity
    * `er-code-digest-v5`) and retired for new runs; `p0r8` (cited by er-run-c2-v1, a superseded
    * experiment) is superseded by `p0r9` (ER-9b: affiliation confined to the PROBABILISTIC path)
    * and retired for new runs; `p0r9` (cited by er-run-c2-v2) is superseded by `p0r10` (ER-9c: the
    * bounded production adapter, code identity `er-code-digest-v6`) and retired for new runs;
    * `p0r10` (cited by er-run-c2-v3) is superseded by `p0r11` (ER-9d: affiliation influence
    * disabled, bounded adapter worker capacity) and retired for new runs; `p0r11` (never cited by a
    * recorded run; its candidate bytes were lost in the scratch loss R-1) is superseded by `p0r12`
    * (the Phase 5 recovery candidate reconstructed from the recorded edits, SPEC.md section 27.11)
    * and retired for new runs. Historical runs still cite them; a label is never reused.
    */
  val RetiredThresholdSets: Set[String] =
    Set("p0", "p0r2", "p0r3", "p0r4", "p0r5", "p0r6", "p0r7", "p0r8", "p0r9", "p0r10", "p0r11")

  /** The threshold set now in force (the policy files of this module). */
  val CurrentThresholdSet: String = "p0r12"

  /** Whether a threshold-set label is retired, in ANY casing (`P0`, `p0R2`, ...): a label that
    * differs only in case from a retired one is the same label.
    */
  def isRetired(set: String): Boolean = RetiredThresholdSets.exists(_.equalsIgnoreCase(set))

  /** Whether a policy version (`er-resolution-v1.<set>[.<kind>]`, any casing) names a retired
    * threshold set.
    */
  def isRetiredVersion(policyVersion: String): Boolean =
    val parts = policyVersion.split('.').toVector
    parts.size >= 2 && parts.head.equalsIgnoreCase(ErVersions.Policy) && isRetired(parts(1))

  def retiredMessage(set: String): String =
    s"threshold set '$set' is retired (p0: named two code revisions; p0r2: superseded by p0r3, " +
      s"ER-5; p0r3: superseded by p0r4, ER-5b; p0r4: superseded by p0r5, ER-6; p0r5: superseded " +
      s"by p0r6, ER-7; p0r6: superseded by p0r7, ER-8; p0r7: superseded by p0r8, ER-9; p0r8: " +
      s"superseded by p0r9, ER-9b; p0r9: superseded by p0r10, ER-9c; p0r10: superseded by " +
      s"p0r11, ER-9d; p0r11: superseded by $CurrentThresholdSet, recovery candidate); historical " +
      "runs cite it, new runs and evaluations may not (SPEC.md sections 22.4, 24.2, 24.10, " +
      "24.11, 25.1, 26.1, 27.1, 27.8, 27.9, 27.10 and 27.11)"

  /** The kind policy of a loaded EntityResolutionConfig. The policy version must be
    * `er-resolution-v1.<thresholdSet>.<kind>`, so one kind's thresholds can never be used for the
    * other kind. A retired threshold set (any casing) is refused.
    */
  def fromConfig(
      kind: CandidateEntityKind,
      er: EntityResolutionConfig
  ): Either[Vector[String], KindPolicy] =
    val prefix = s"${ErVersions.Policy}."
    val suffix = s".${ErVersions.kindSuffix(kind)}"
    val v = er.policyVersion
    if !v.startsWith(prefix) || !v.endsWith(suffix) ||
      v.length <= prefix.length + suffix.length
    then Left(Vector(s"entityResolution.policyVersion '$v' is not $prefix<thresholdSet>$suffix"))
    else
      val set = v.substring(prefix.length, v.length - suffix.length)
      if !Label.matches(set) then Left(Vector(s"threshold set '$set' is not a short label"))
      else if isRetired(set) then Left(Vector(retiredMessage(set)))
      else
        Right(
          KindPolicy(
            kind,
            v,
            set,
            er.acceptThreshold,
            er.rejectThreshold,
            er.llmBandMin,
            er.llmBandMax
          )
        )

/** The blocking parameters a kind's decisions depend on (from its configuration file, checked
  * against the blocking run): part of the policy descriptor (F4).
  */
final case class KindBlocking(
    kind: CandidateEntityKind,
    version: String,
    maxBlockSize: Int,
    coauthorContextMaxTeamSize: Int
):
  def rendered: String =
    s"$kind:blocking.version=$version,blocking.maxBlockSize=$maxBlockSize," +
      s"blocking.coauthorContextMaxTeamSize=$coauthorContextMaxTeamSize"

object KindBlocking:
  given ScholarJson.ReadWriter[KindBlocking] = ScholarJson.macroRW

/** A loaded per-kind configuration file (core ConfigLoader, so every core rule applies, including
  * the threshold ordering) and the SHA-256 of its bytes.
  */
final case class LoadedPolicy(
    policy: KindPolicy,
    config: ScholarChainConfig,
    configSha256: String
):
  def blocking: KindBlocking =
    KindBlocking(
      policy.kind,
      config.blocking.version,
      config.blocking.maxBlockSize,
      config.blocking.coauthorContextMaxTeamSize
    )

object LoadedPolicy:
  def load(kind: CandidateEntityKind, path: Path): Either[Vector[String], LoadedPolicy] =
    val bytes =
      try Right(java.nio.file.Files.readAllBytes(path))
      catch case e: java.io.IOException => Left(Vector(s"$path: cannot read ($e)"))
    for
      b <- bytes
      cfg <- ConfigLoader
        .loadFiles(Map.empty, Map.empty, None, Some(path))
        .left
        .map(_.map(e => s"${e.path}: ${e.code}: ${e.detail}"))
      kp <- KindPolicy.fromConfig(kind, cfg.entityResolution)
      _ <- Either.cond(
        !KindPolicy.isRetired(kp.thresholdSet),
        (),
        Vector(KindPolicy.retiredMessage(kp.thresholdSet))
      )
      _ <- Either.cond(
        cfg.blocking.version == Blocking.Version,
        (),
        Vector(s"blocking.version ${cfg.blocking.version} != ${Blocking.Version}")
      )
    yield LoadedPolicy(kp, cfg, Hashing.sha256Hex(b))

/** The complete description of a policy: everything that can change a decision. Its digest is the
  * policy digest a freeze record names.
  */
final case class PolicyDescriptor(
    schemaVersion: String,
    policy: String,
    scoreVersion: String,
    featureVersion: String,
    blockingVersion: String,
    kinds: Vector[KindPolicy],
    blocking: Vector[String],
    constants: Vector[String],
    weights: Vector[String],
    rules: Vector[String],
    promptVersion: String,
    promptSha256: String,
    adjudicatorModelVersion: String
):
  def canonicalJson: String = ScholarJson.write(this)
  def digest: String = Hashing.sha256Hex(canonicalJson.getBytes(UTF_8))

object PolicyDescriptor:
  given ScholarJson.ReadWriter[PolicyDescriptor] = ScholarJson.macroRW

  /** The rule ladder that is code (not data): listed so that a code change shows in the digest.
    *
    * The entry strings are part of the recorded p0r12 descriptor (freeze 56a72a1f, policy digest
    * 31454656...), so they are NOT reworded for documentation: rewording would change the
    * descriptor and require a new threshold-set label (SPEC.md sections 22.4 and 27.12). Reading
    * note for the last entry (records closeout E4): its route `affiliation.tokenJaccard>=min` is an
    * INERT features-v1 key, never present in v1, so it never supplies independent evidence;
    * affiliation is not independent evidence.
    */
  val RuleLadder: Vector[String] = Vector(
    "precedence: conflict > exact-id > deterministic > probabilistic > llm",
    "exact-id schemes: DOI ARXIV(base) OPENALEX_WORK SEMANTIC_SCHOLAR_PAPER " +
      "SEMANTIC_SCHOLAR_CORPUS HANDLE ORCID DBLP_PID",
    "conflict schemes: DOI ARXIV(base) OPENALEX_WORK SEMANTIC_SCHOLAR_PAPER " +
      "SEMANTIC_SCHOLAR_CORPUS ORCID DBLP_PID",
    "guards: group-conflict group-duplicate group-internal-conflict name title position",
    "det.work.title-year-authors: title.exactEqual=1 year.absDiff=0 authors.countAbsDiff=0 " +
      "authors.keyLcsRatio=1",
    "det.researcher.same-work-position: work.doiEqual=1 position.absDiff=0 name.familyEqual=1 " +
      "name.initialsCompatible=1 doi-group-not-duplicate coauthor.jaccard>=min-or-absent",
    "arxiv group guard: union of id-arxiv / arXiv-DOI groups of one base (p0 revision 2)",
    "score: coauthor.jaccard bonus bins need coauthor.shared>=2; same-work bonus withheld for a " +
      "DUPLICATE doi group (p0 revision 2)",
    "llm: band only; budget by digest(er-llm-budget,pairId); invalid/unavailable -> UNRESOLVED",
    "cluster: C1 disjoint-authoritative C2 same-record-slot C3 cannot-link C4 weak-chain(R) " +
      "MULTI_ANCHOR DBLP_DUPLICATE_CANDIDATE(W) C5 distinct-publication-object(W: never an " +
      "established preprint member with an established published member, by identifier or DBLP " +
      "record classification) (since p0r6)",
    "work-version (since p0r6, unchanged in p0r7): publication-type evidence: preprint by " +
      "identifier (arXiv id, DataCite " +
      "arXiv DOI, arxiv.org URL, preprint-server DOI) or by record (DBLP journals/corr/ key, DBLP " +
      "article in journal CoRR); published by publisher DOI or by record (non-CoRR DBLP " +
      "inproceedings/article/incollection/book); established preprint = preprint evidence and no " +
      "published evidence; established published = published evidence, no preprint record, and " +
      "a publisher DOI or no preprint-only identifier; anything else with both kinds of evidence " +
      "is mixed (never established; partial evidence on both sides); " +
      "established preprint vs established published -> REJECTED WORK_VERSION_DISTINCT on every " +
      "path incl. exact-id, WHATEVER the title similarity (reason records the title band); " +
      "partial evidence (venue labels or mixed records, not both established), only with " +
      "title.tokenJaccard>=min " +
      "-> never ACCEPTED (UNRESOLVED WORK_VERSION_POSSIBLE); an arXiv record and a " +
      "preprint-server-DOI record are both preprints (never automatically distinct, never " +
      "automatically one); version-evidenced pairs are never sent to the LLM " +
      "(llm:not-sent:work-version) and an LLM accept is overridden " +
      "(guard.work-version:llm-accept-overridden); two different publisher DOIs stay CONFLICT; " +
      "on a DISTINCT pair a preprint-server DOI against a publisher DOI is version evidence, not a " +
      "DOI conflict; DBLP record types alone (inproceedings vs article, no CoRR key or journal) " +
      "are both published and never establish distinct versions",
    "provisional year-and-venue rule (named in p0r6; every rule string provisional since p0r7; " +
      "NOT established version identity): title.tokenJaccard>=min, no exact-id match, " +
      "year.absDiff>=1 AND venue.tokenJaccard<0.1 -> never ACCEPTED (UNRESOLVED " +
      "WORK_YEAR_AND_VENUE_DISAGREE, guard.work-provisional:year-and-venue-disagree); never sent " +
      "to the LLM (llm:not-sent:work-provisional); an LLM accept is overridden " +
      "(guard.work-provisional:llm-accept-overridden); year alone or venue alone: ordinary rules",
    "inputs (p0r7): a duplicate key in any loaded input dataset (work and dblp-work-metadata " +
      "workId, source-work sourceRecordId, source-person sourceRecordId and ref, signature ref, " +
      "match-candidate pairId, exact-identifier-group scheme+value), identical or conflicting, " +
      "rejects the whole input before any map, decision or output",
    s"name order (${NameOrder.Version}, since p0r6, supplied researcher pairs only): a display name " +
      "with one comma is read 'Given Family'; when no names agree in order but two have the same " +
      "multiset of >=2 folded tokens, they are aligned; the features-v1 name features recomputed " +
      "on the reoriented names are the effective name features of the name guard, the " +
      "deterministic rule and er-score-v1; decision features stay features-v1",
    s"affiliation (${AffiliationFeature.Version}, since p0r8; PROBABILISTIC path only since p0r9: " +
      "exact-id match/conflict/guard and deterministic decisions record the score, confidence " +
      "and rules computed WITHOUT it, and no affiliation rule; researcher pairs): core " +
      "affiliation-compat-v1 over both sides' ResearcherSignature.affiliations; Missing on either " +
      "side contributes 0 and fires nothing; Compared: bestPairJaccard is the module-local " +
      "effective feature er-affiliation.bestPairJaccard (never a features-v1 key) scored by " +
      "er-score-v1 bins >=0.5, [0.2,0.5), <0.2, ALL contributing 0 since p0r11 (influence " +
      "disabled pending a validated matching policy; a computed comparison records " +
      "affiliation:er-affiliation-v1:compared, its values and affiliation:influence-disabled); " +
      "never independent evidence (the common-name cap still applies), never on the exact-id " +
      "or deterministic paths",
    "llm adapter (since p0r8): default none-unavailable; optional bedrock-converse adapter selected " +
      "explicitly with a complete adapter config; transport/timeout/http/throttling/envelope/" +
      "refusal failures -> UNRESOLVED with a specific code; output validated by the same " +
      "er-adjudicate-output-v1 validator; evaluation accepts only none-unavailable runs; since " +
      "p0r10 (config er-llm-adapter-config-v2): hard per-attempt deadline (connect+headers+body), " +
      "response body cap (LLM_RESPONSE_TOO_LARGE), endpoint host bound to the region, " +
      "configured connect timeout, model label derived from the model ID, no retry after an " +
      "interrupt (LLM_INTERRUPTED, flag restored, the run writes nothing); since p0r11: at most " +
      "maxConcurrentCalls outstanding worker threads, a slot is released only when its worker " +
      "actually finishes (abandoned workers keep theirs, no replacement is spawned), no slot " +
      "free within the attempt deadline -> LLM_CAPACITY_EXHAUSTED (UNRESOLVED, not cached, not " +
      "retried, no worker spawned); cancellation is a request, not a guarantee of termination",
    "adjudicator identity (since p0r6): runs record the implementation class and module-digest " +
      "coverage; only Adjudicator.Unavailable may record none-unavailable; evaluation accepts " +
      "only none-unavailable runs",
    // E4: `affiliation.tokenJaccard>=min` below is an INERT features-v1 key (never present in v1);
    // the string is unchanged because it is part of the recorded p0r12 descriptor.
    "common-name (since p0r3): a researcher PROBABILISTIC accept needs independent evidence " +
      "(person.claimsWorkDoi=1, or work.doiEqual=1 position.absDiff=0 doi-group-not-duplicate, or " +
      "affiliation.tokenJaccard>=min); otherwise the pair is capped into the LLM band " +
      "(NO_INDEPENDENT_EVIDENCE) and any LLM accept is a weak (C4) link"
  )

  /** The descriptor of the given kinds, their blocking parameters and the adjudicator. */
  def of(
      kinds: Vector[KindPolicy],
      blocking: Vector[KindBlocking],
      adjudicatorModelVersion: String
  ): PolicyDescriptor =
    PolicyDescriptor(
      schemaVersion = ErVersions.PolicyDescriptor,
      policy = ErVersions.Policy,
      scoreVersion = ErVersions.Score,
      featureVersion = CandidateFeatures.Version,
      blockingVersion = Blocking.Version,
      kinds = kinds.sortBy(_.kind.ordinal),
      blocking = blocking.sortBy(_.kind.ordinal).map(_.rendered),
      constants = PolicyConstants.rendered,
      weights = Scorer.rendered,
      rules = RuleLadder,
      promptVersion = ErVersions.Prompt,
      promptSha256 = Hashing.sha256Hex(Adjudication.PromptText.getBytes(UTF_8)),
      adjudicatorModelVersion = adjudicatorModelVersion
    )

  /** The descriptor of kinds WITHOUT blocking parameters (kept for API stability, ER-2 form). Its
    * digest never equals the digest of a configured policy ([[ofLoaded]]), which is what runs,
    * calibration reports and freeze records use, so a misuse fails closed.
    */
  def of(kinds: Vector[KindPolicy], adjudicatorModelVersion: String): PolicyDescriptor =
    of(kinds, Vector.empty, adjudicatorModelVersion)

  /** The descriptor of loaded kind configuration files. */
  def ofLoaded(loaded: Vector[LoadedPolicy], adjudicatorModelVersion: String): PolicyDescriptor =
    of(loaded.map(_.policy), loaded.map(_.blocking), adjudicatorModelVersion)
