package scholarchain.entityresolution.resolve

import java.nio.file.Paths

import scholarchain.core.blocking.*
import scholarchain.core.config.BlockingConfig
import scholarchain.core.enums.{IdentifierScheme, MatchOutcome, SourceType}
import scholarchain.core.id.*
import scholarchain.core.model.*
import scholarchain.core.provenance.Provenance
import scholarchain.entityresolution.io.{Loaded, Origin, RunDir}
import scholarchain.entityresolution.review.{GeneratedBy, ReviewInputs}
import scholarchain.entityresolution.review.ReviewFixtures
import scholarchain.entityresolution.review.ReviewFixtures.*

/** Synthetic in-memory ER inputs (tests only). Every derived record is computed with the core
  * blocking functions from the given source records, so the fail-closed input checks pass; each
  * test then states the scenario it needs. All names and identifiers are invented, except the two
  * ORCID documentation examples of ReviewFixtures and the ORCID check-digit-valid values below.
  */
object ErFixtures:
  // more check-digit-valid invented ORCID iDs
  val orcidX = "0000-0002-9079-593X"
  val orcidY = "0000-0003-1415-9269"

  val blockingConfig: BlockingConfig = BlockingConfig(Blocking.Version, 200, 50)
  val runId: RunId = right(RunId.parse("run-33333333-3333-4333-8333-333333333333"))
  val createdAt = "2026-11-08T12:00:00Z"

  private val pid = IdentifierScheme.DBLP_PID
  private val orc = IdentifierScheme.ORCID

  def pidOf(n: Int): (IdentifierScheme, String) = pid -> s"https://dblp.org/pid/$n/$n"
  def orcidOf(o: String): (IdentifierScheme, String) = orc -> o

  final case class Data(
      works: Vector[WorkRecord],
      sourceWorks: Vector[SourceWork] = Vector.empty,
      persons: Vector[SourcePerson] = Vector.empty,
      /** Pairs of refs that blocking brought together as MatchCandidates. */
      candidatePairs: Vector[(String, String)] = Vector.empty,
      maxBlockSize: Int = 200,
      /** ER-8: DBLP sidecar record types by work ID (default: the fixture `meta`); an `article`
        * gets the non-CoRR journal `TKDE`.
        */
      recordTypes: Map[String, DblpRecordType] = Map.empty
  )

  /** The DBLP sidecar of a fixture work under `d` (ER-8: record-type overrides). */
  def metaOf(d: Data)(w: WorkRecord): DblpWorkMetadata =
    val m = ReviewFixtures.meta(w)
    d.recordTypes.get(w.workId.value) match
      case None                         => m
      case Some(DblpRecordType.ARTICLE) =>
        m.copy(recordType = DblpRecordType.ARTICLE, booktitle = None, journal = Some("TKDE"))
      case Some(t) => m.copy(recordType = t)

  val base: Data = Data(
    ReviewFixtures.works,
    ReviewFixtures.sourceWorks,
    ReviewFixtures.persons,
    Vector("mention:dblp:conf/fix/Example23b#1" -> "source-author:crossref:10.1000/b2#1")
  )

  private def origin(n: Int) = Origin("fixture", "fixture", "0" * 64, n.toLong)
  private def loaded[T](xs: Vector[T]): Vector[Loaded[T]] =
    xs.zipWithIndex.map((x, i) => Loaded(x, origin(i + 1)))

  private def keysOf(s: CandidateSignature): Vector[BlockKey] =
    s.researcher
      .map(r => Blocking.researcherKeys(r).keys)
      .orElse(s.work.map(w => Blocking.workKeys(w).keys))
      .getOrElse(Vector.empty)

  def signatures(d: Data): Vector[CandidateSignature] =
    val meta = d.works.map(metaOf(d))
    val r = d.works.flatMap(w =>
      w.authors.flatMap(m => ResearcherSignature.forDblpMention(w, m.position))
    ) ++ d.sourceWorks.flatMap(w =>
      w.authors.flatMap(a => ResearcherSignature.forSourceAuthor(w, a.position))
    ) ++ d.persons.flatMap(ResearcherSignature.forPerson)
    val ws = d.works.flatMap(w => WorkSignature.forDblpWork(w, meta.find(_.workId == w.workId))) ++
      d.sourceWorks.flatMap(WorkSignature.forSourceWork)
    r.map(s =>
      CandidateSignature(
        s.ref,
        CandidateEntityKind.RESEARCHER,
        researcher = Some(s),
        signatureDigest = CandidateSignature.digestOf(s),
        blockingVersion = Blocking.Version,
        runId = blockingRunId,
        provenance = derivedProv
      )
    ) ++ ws.map(s =>
      CandidateSignature(
        s.ref,
        CandidateEntityKind.WORK,
        work = Some(s),
        signatureDigest = CandidateSignature.digestOf(s),
        blockingVersion = Blocking.Version,
        runId = blockingRunId,
        provenance = derivedProv
      )
    )

  def candidate(sigs: Vector[CandidateSignature], x: String, y: String): MatchCandidate =
    val (a, b) = CandidatePair.canonical(right(StableRef.parse(x)), right(StableRef.parse(y))).get
    val sa = sigs.find(_.ref == a).get
    val sb = sigs.find(_.ref == b).get
    val kind = sa.entityKind
    val shared = keysOf(sa).intersect(keysOf(sb)).filter(_.level > 0).map(_.render).distinct
    val keys =
      (if shared.nonEmpty then shared
       else keysOf(sa).filter(_.level > 0).take(1).map(_.render))
        .sorted(using CodePointOrder.ordering)
    val features = (sa.researcher, sb.researcher, sa.work, sb.work) match
      case (Some(p), Some(q), _, _) => CandidateFeatures.researcher(p, q, 50)
      case (_, _, Some(p), Some(q)) => CandidateFeatures.work(p, q)
      case _                        => Map.empty[String, Double]
    val refKind = (s: CandidateSignature) =>
      s.researcher.map(_.refKind).orElse(s.work.map(_.refKind)).get
    val srcId = (s: CandidateSignature) =>
      s.researcher.map(_.sourceRecordId).orElse(s.work.map(_.sourceRecordId)).get
    val pairId = CandidatePairId.of(kind, a, b)
    MatchCandidate(
      pairId = pairId,
      entityKind = kind,
      refA = a,
      refB = b,
      refKindA = refKind(sa),
      refKindB = refKind(sb),
      sourceRecordIdA = srcId(sa),
      sourceRecordIdB = srcId(sb),
      blockKeys = keys,
      blockIds = keys.map(BlockId.of(Blocking.Version, _)),
      features = features,
      blockingVersion = Blocking.Version,
      featureVersion = CandidateFeatures.Version,
      normalizeVersion = "normalize-v1",
      signatureDigestA = sa.signatureDigest,
      signatureDigestB = sb.signatureDigest,
      inputDigest = MatchCandidate.inputDigest(
        pairId,
        sa.signatureDigest,
        sb.signatureDigest,
        CandidateFeatures.Version
      ),
      datasetSnapshot = snapshot,
      runId = blockingRunId,
      provenance = derivedProv
    )

  def inputs(d: Data): ReviewInputs =
    val sigs = signatures(d)
    val groups = sigs
      .flatMap(s => keysOf(s).filter(_.level == 0).map(k => k -> s.ref))
      .groupMap(_._1)(_._2)
      .toVector
      .sortBy(_._1.render)
      .map { (k, refs) =>
        val sorted = refs.distinct.sortBy(_.value)(using CodePointOrder.ordering)
        val id = BlockId.of(Blocking.Version, k.render)
        val block = CandidateBlock(
          blockId = id,
          blockingVersion = Blocking.Version,
          entityKind = Blocking.entityKindOf(k.kind).get,
          kind = k.kind,
          level = 0,
          renderedKey = k.render,
          status = BlockStatus.IDENTIFIER_GROUP,
          memberCount = sorted.size.toLong,
          membersDigest = CandidateBlockMembers.digest(Blocking.Version, id, sorted),
          eligiblePairCount = 0,
          emittedPairCount = 0,
          coveredPairCount = 0,
          maxBlockSize = d.maxBlockSize,
          runId = blockingRunId,
          provenance = derivedProv
        )
        val members = sorted.zipWithIndex.map((r, i) =>
          CandidateBlockMember(id, i + 1L, r, Blocking.Version, blockingRunId, derivedProv)
        )
        (block, members)
      }
    val exact = groups.flatMap { (b, ms) =>
      val scheme = b.kind match
        case "id-orcid"         => Some(IdentifierScheme.ORCID)
        case "id-doi"           => Some(IdentifierScheme.DOI)
        case "id-arxiv"         => Some(IdentifierScheme.ARXIV)
        case "id-openalex-work" => Some(IdentifierScheme.OPENALEX)
        case _                  => None
      scheme.map(s =>
        right(
          ExactIdentifierGroup.of(
            s,
            b.renderedKey.substring(b.kind.length + 1),
            ms.map(_.ref),
            1000,
            derivedProv
          )
        )
      )
    }
    val mcs = d.candidatePairs.map((x, y) => candidate(sigs, x, y))
    val sourceRun = RunDir(
      Paths.get("run=" + sourceRunId.value),
      sourceRunId,
      manifest(sourceRunId, Vector.empty, Map.empty),
      "sha256:" + "a" * 64,
      Vector.empty
    )
    val params = Map(
      "blocking.coauthorContextMaxTeamSize" -> "50",
      "blocking.version" -> Blocking.Version,
      "blocking.maxBlockSize" -> d.maxBlockSize.toString
    )
    val blockingRun = RunDir(
      Paths.get("run=" + blockingRunId.value),
      blockingRunId,
      manifest(blockingRunId, Vector(sourceRunId), params),
      "sha256:" + "b" * 64,
      Vector.empty
    )
    ReviewInputs(
      sourceRun,
      blockingRun,
      loaded(d.works),
      loaded(d.works.map(metaOf(d))),
      loaded(d.sourceWorks),
      loaded(d.persons),
      loaded(sigs),
      loaded(groups.map(_._1)),
      loaded(groups.flatMap(_._2)),
      loaded(exact),
      loaded(mcs),
      Vector.empty,
      50
    )

  def verified(d: Data, extras: Vector[ExtraIdentifier] = Vector.empty): VerifiedInputs =
    right(
      VerifiedInputs.verify(inputs(d), blockingConfig.copy(maxBlockSize = d.maxBlockSize), extras)
    )

  val researcherPolicy: KindPolicy =
    KindPolicy(
      CandidateEntityKind.RESEARCHER,
      "er-resolution-v1.p0.researcher",
      "p0",
      0.95,
      0.10,
      0.50,
      0.95
    )
  val workPolicy: KindPolicy =
    KindPolicy(CandidateEntityKind.WORK, "er-resolution-v1.p0.work", "p0", 0.97, 0.10, 0.60, 0.97)

  def ctx(
      kind: CandidateEntityKind,
      policy: Option[KindPolicy] = None,
      adjudicator: Adjudicator = Adjudicator.Unavailable,
      extras: Vector[ExtraIdentifier] = Vector.empty,
      llmMaxPairs: Int = PolicyConstants.LlmMaxPairsPerRun,
      cache: LlmCache = LlmCache()
  ): RunContext =
    val kp = policy.getOrElse(
      if kind == CandidateEntityKind.RESEARCHER then researcherPolicy else workPolicy
    )
    RunContext(kind, kp, runId, createdAt, adjudicator, cache, extras, llmMaxPairs)

  def decide(d: Data, c: RunContext): Vector[Decided] =
    Resolver.decide(verified(d, c.extras), c)

  def byRefs(ds: Vector[Decided], x: String, y: String): Decided =
    ds.find(d => Set(d.pair.a.ref.value, d.pair.b.ref.value) == Set(x, y))
      .getOrElse(throw IllegalStateException(s"no decision for $x x $y"))

  /** A DBLP work with mentions (name, ids) and an optional DOI. */
  def work(
      key: String,
      title: String,
      doi: Option[String],
      authors: Vector[(String, Vector[(IdentifierScheme, String)])],
      year: Int = 2023
  ): WorkRecord =
    val w = dblpWork(key, title, doi.getOrElse("10.1000/unused"), authors)
    w.copy(
      doi = doi.map(ReviewFixtures.doi),
      year = Some(scholarchain.core.validation.SourceYear(year.toString, Some(year)))
    )

  def oaWork(
      wid: String,
      title: String,
      doi: Option[String],
      authors: Vector[(String, Vector[(IdentifierScheme, String)])]
  ): SourceWork =
    val w = openAlexWork(wid, title, doi.getOrElse("10.1000/unused"), authors)
    w.copy(doi = doi.map(ReviewFixtures.doi))

  /** A synthetic decision for clustering tests (refs must be signatures of `v`). */
  def fake(
      v: VerifiedInputs,
      x: String,
      y: String,
      outcome: MatchOutcome,
      path: MatchPath,
      confidence: Double,
      policy: KindPolicy = researcherPolicy
  ): Decided =
    val (a, b) = CandidatePair.canonical(right(StableRef.parse(x)), right(StableRef.parse(y))).get
    val sa = v.sigs(a.value)
    val sb = v.sigs(b.value)
    val kind = sa.entityKind
    val pid = CandidatePairId.of(kind, a, b)
    val d = MatchDecision(
      MatchDecisionId.of(a, b, policy.policyVersion, runId),
      a,
      b,
      Map.empty,
      Vector(s"path:$path", s"scoreConfidence=$confidence"),
      outcome,
      confidence,
      Vector("SYNTHETIC"),
      policy.policyVersion,
      None,
      createdAt,
      runId,
      Provenance(
        SourceType.SCHOLARCHAIN,
        inputRunIds = v.parents,
        supportRef = Some(pid.value),
        step = ErVersions.DecideStep,
        stepVersion = ErVersions.StepVersion,
        policyVersion = Some(policy.policyVersion),
        runId = runId
      )
    )
    Decided(
      PairInput(kind, pid, sa, sb, GeneratedBy.MATCH_CANDIDATE, None, Vector.empty),
      d,
      path,
      Score(0.0, confidence, Vector.empty),
      IdComparison(Vector.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty),
      Map.empty,
      None
    )
