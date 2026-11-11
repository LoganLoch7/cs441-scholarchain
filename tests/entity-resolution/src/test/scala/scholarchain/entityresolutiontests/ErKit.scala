package scholarchain.entityresolutiontests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.collection.mutable.ArrayBuffer

import scholarchain.core.blocking.{BlockId, BlockKey, BlockStatus, Blocking, CandidateBlock}
import scholarchain.core.blocking.{CandidateBlockMember, CandidateBlockMembers}
import scholarchain.core.blocking.{CandidateEntityKind, CandidateFeatures, CandidatePair}
import scholarchain.core.blocking.{CandidatePairId, CandidateSignature, MatchCandidate, RefKind}
import scholarchain.core.blocking.{ResearcherSignature, WorkSignature}
import scholarchain.core.config.BlockingConfig
import scholarchain.core.enums.{IdentifierScheme, MatchOutcome, SourceType}
import scholarchain.core.id.{AuthorMentionId, CodePointOrder, MatchDecisionId, OpenAlexKind}
import scholarchain.core.id.{RunId, SourceRecordId, StableRef, WorkId}
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.{AuthorMention, DblpRecordType, DblpWorkMetadata}
import scholarchain.core.model.{ExactIdentifierGroup, ExternalIdentifier, MatchDecision}
import scholarchain.core.model.{SourceAuthor, SourcePerson, SourceWork, WorkRecord}
import scholarchain.core.provenance.{DatasetInput, Provenance, RunManifest}
import scholarchain.core.validation.{IdentifierRules, Normalize, SourceYear}
import scholarchain.entityresolution.io.{Loaded, Origin, RunDir}
import scholarchain.entityresolution.resolve.{AdjudicationInput, Adjudicator, AdjudicatorReply}
import scholarchain.entityresolution.resolve.{Decided, ErVersions, ExtraIdentifier, IdComparison}
import scholarchain.entityresolution.resolve.{KindPolicy, LlmCache, MatchPath, PairInput}
import scholarchain.entityresolution.resolve.{PolicyConstants, Resolver, RunContext, Score}
import scholarchain.entityresolution.resolve.VerifiedInputs
import scholarchain.entityresolution.review.{GeneratedBy, ReviewInputs}

// Independent synthetic fixtures for test-engineer's adversarial entity-resolution suites (tests
// only). Every record, name and identifier is invented, except ORCID check-digit-valid values
// (two of them are ORCID documentation examples). Derived records (signatures, identifier-group
// blocks, members, exact-identifier groups, MatchCandidates) are computed with the core blocking
// functions from the source records, so the fail-closed input checks pass unless a test breaks
// one property on purpose. This kit does not reuse the module's own test fixtures.
object ErKit:
  def right[A](e: Either[?, A]): A = e match
    case Right(a)  => a
    case Left(err) => throw IllegalStateException(err.toString)

  val sourceRunId: RunId = right(RunId.parse("run-44444444-4444-4444-8444-444444444444"))
  val blockingRunId: RunId = right(RunId.parse("run-55555555-5555-4555-8555-555555555555"))
  val erRunId: RunId = right(RunId.parse("run-66666666-6666-4666-8666-666666666666"))
  val otherRunId: RunId = right(RunId.parse("run-77777777-7777-4777-8777-777777777777"))
  val snapshot = "et-snapshot-1"
  val createdAt = "2026-11-08T13:00:00Z"

  // ORCID iDs with valid ISO 7064 MOD 11-2 check digits; orcidBadCheck has a wrong check digit.
  val orcidA = "0000-0002-1825-0097"
  val orcidB = "0000-0001-5109-3700"
  val orcidC = "0000-0002-9079-593X"
  val orcidD = "0000-0003-1415-9269"
  val orcidE = "0000-0001-2345-6789"
  val orcidBadCheck = "0000-0002-1825-0098"

  val orc: IdentifierScheme = IdentifierScheme.ORCID
  val pid: IdentifierScheme = IdentifierScheme.DBLP_PID

  type Ids = Vector[(IdentifierScheme, String)]
  type Author = (String, Ids)
  val noIds: Ids = Vector.empty

  def ref(s: String): StableRef = right(StableRef.parse(s))

  def mention(key: String, position: Int = 1): String = s"mention:dblp:$key#$position"
  def oaAuthor(wid: String, position: Int = 1): String = s"source-author:openalex:$wid#$position"

  def sourceProv(t: SourceType, id: SourceRecordId): Provenance =
    Provenance(
      t,
      sourceRecordId = Some(id),
      snapshot = Some(snapshot),
      inputRunIds = Vector.empty,
      step = "hadoop.et-extract",
      stepVersion = "0.1.0",
      runId = sourceRunId
    )

  val derivedProv: Provenance = Provenance(
    SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(sourceRunId),
    step = "hadoop.candidate-blocking",
    stepVersion = "0.1.0",
    runId = blockingRunId
  )

  def ext(
      scheme: IdentifierScheme,
      raw: String,
      p: Provenance,
      kind: Option[OpenAlexKind] = None
  ): ExternalIdentifier =
    ExternalIdentifier(
      scheme,
      raw,
      IdentifierRules.normalize(scheme, raw, "x", kind).flatMap(_._1.value),
      p
    )

  private def yearOf(year: Option[Int]): Option[SourceYear] =
    year.map(y => SourceYear(y.toString, Some(y)))

  def dblpWork(
      key: String,
      title: String,
      doiRaw: Option[String],
      authors: Vector[Author],
      year: Option[Int] = Some(2023)
  ): WorkRecord =
    val id = right(WorkId.dblp(key))
    val sid = right(SourceRecordId.of(SourceType.DBLP, key))
    val p = sourceProv(SourceType.DBLP, sid)
    WorkRecord(
      workId = id,
      source = SourceType.DBLP,
      sourceRecordId = sid,
      title = title,
      normalizedTitle = Normalize.title(title),
      year = yearOf(year),
      doi = doiRaw.map(d => Normalize.doi(d)._1),
      authors = authors.zipWithIndex.map { case ((name, ids), i) =>
        AuthorMention(
          right(AuthorMentionId.of(id, i + 1)),
          id,
          i + 1,
          name,
          Normalize.name(name),
          ids.map((s, raw) => ext(s, raw, p)),
          p
        )
      },
      externalIds = Vector.empty,
      findings = Vector.empty,
      provenance = p
    )

  def meta(w: WorkRecord): DblpWorkMetadata =
    DblpWorkMetadata(
      w.workId,
      w.sourceRecordId,
      DblpRecordType.INPROCEEDINGS,
      booktitle = Some("ETCONF"),
      ee = w.doi.flatMap(_.value).map(d => s"https://doi.org/$d").toVector,
      urls = Vector.empty,
      provenance = sourceProv(SourceType.DBLP, w.sourceRecordId)
    )

  def oaWork(
      wid: String,
      title: String,
      doiRaw: Option[String],
      authors: Vector[Author],
      year: Option[Int] = Some(2023),
      extraIds: Vector[(IdentifierScheme, String)] = Vector.empty
  ): SourceWork =
    val sid = right(SourceRecordId.of(SourceType.OPENALEX, wid))
    val p = sourceProv(SourceType.OPENALEX, sid)
    val url = s"https://openalex.org/$wid"
    val own = ext(IdentifierScheme.OPENALEX, url, p, Some(OpenAlexKind.WORK))
    SourceWork(
      sourceRecordId = sid,
      source = SourceType.OPENALEX,
      title = title,
      normalizedTitle = Normalize.title(title),
      year = yearOf(year),
      doi = doiRaw.map(d => Normalize.doi(d)._1),
      externalIds = own +: extraIds.map((s, raw) => ext(s, raw, p)),
      venueText = Some("Example Venue Proceedings"),
      authors = authors.zipWithIndex.map { case ((name, ids), i) =>
        SourceAuthor(
          i + 1,
          name,
          Normalize.name(name),
          ids.map((s, raw) => ext(s, raw, p, Some(OpenAlexKind.AUTHOR))),
          Vector.empty,
          Vector.empty
        )
      },
      findings = Vector.empty,
      provenance = p
    )

  def crossrefWork(doiRaw: String, title: String, authors: Vector[(String, String)]): SourceWork =
    val sid = right(SourceRecordId.of(SourceType.CROSSREF, doiRaw))
    val p = sourceProv(SourceType.CROSSREF, sid)
    SourceWork(
      sourceRecordId = sid,
      source = SourceType.CROSSREF,
      title = title,
      normalizedTitle = Normalize.title(title),
      year = yearOf(Some(2023)),
      doi = Some(Normalize.doi(doiRaw)._1),
      externalIds = Vector.empty,
      venueText = Some("Proceedings of the Example Venue"),
      authors = authors.zipWithIndex.map { case ((g, f), i) =>
        SourceAuthor(
          i + 1,
          s"$g $f",
          Normalize.name(s"$g $f"),
          Vector.empty,
          Vector.empty,
          Vector.empty,
          givenName = Some(g),
          familyName = Some(f)
        )
      },
      findings = Vector.empty,
      provenance = p
    )

  def person(orcid: String, g: String, f: String, dois: Vector[String]): SourcePerson =
    val sid = right(SourceRecordId.of(SourceType.ORCID, orcid))
    SourcePerson(
      sourceRecordId = sid,
      orcid = Normalize.orcid(orcid)._1,
      givenNames = Some(g),
      familyName = Some(f),
      workDois = dois.map(d => Normalize.doi(d)._1),
      employments = Vector.empty,
      findings = Vector.empty,
      provenance = sourceProv(SourceType.ORCID, sid)
    )

  final case class Data(
      works: Vector[WorkRecord],
      sourceWorks: Vector[SourceWork] = Vector.empty,
      persons: Vector[SourcePerson] = Vector.empty,
      // pairs of refs that blocking brought together as MatchCandidates
      candidatePairs: Vector[(String, String)] = Vector.empty,
      maxBlockSize: Int = 200,
      // DBLP sidecars that replace the default `meta` of the work with the same workId
      metadata: Vector[DblpWorkMetadata] = Vector.empty
  )

  // The verified DBLP sidecar of every work of `d`: an explicit one, else the default `meta`.
  def metadataOf(d: Data): Vector[DblpWorkMetadata] =
    d.works.map(w => d.metadata.find(_.workId == w.workId).getOrElse(meta(w)))

  private def origin(n: Int) = Origin("et-fixture", "et-fixture", "0" * 64, n.toLong)

  def loaded[T](xs: Vector[T]): Vector[Loaded[T]] =
    xs.zipWithIndex.map((x, i) => Loaded(x, origin(i + 1)))

  private def keysOf(s: CandidateSignature): Vector[BlockKey] =
    s.researcher
      .map(r => Blocking.researcherKeys(r).keys)
      .orElse(s.work.map(w => Blocking.workKeys(w).keys))
      .getOrElse(Vector.empty)

  def researcherSig(s: ResearcherSignature): CandidateSignature =
    CandidateSignature(
      s.ref,
      CandidateEntityKind.RESEARCHER,
      researcher = Some(s),
      signatureDigest = CandidateSignature.digestOf(s),
      blockingVersion = Blocking.Version,
      runId = blockingRunId,
      provenance = derivedProv
    )

  def workSig(s: WorkSignature): CandidateSignature =
    CandidateSignature(
      s.ref,
      CandidateEntityKind.WORK,
      work = Some(s),
      signatureDigest = CandidateSignature.digestOf(s),
      blockingVersion = Blocking.Version,
      runId = blockingRunId,
      provenance = derivedProv
    )

  def signatures(d: Data): Vector[CandidateSignature] =
    val md = metadataOf(d)
    val r = d.works.flatMap(w =>
      w.authors.flatMap(m => ResearcherSignature.forDblpMention(w, m.position))
    ) ++ d.sourceWorks.flatMap(w =>
      w.authors.flatMap(a => ResearcherSignature.forSourceAuthor(w, a.position))
    ) ++ d.persons.flatMap(ResearcherSignature.forPerson)
    val ws = d.works.flatMap(w => WorkSignature.forDblpWork(w, md.find(_.workId == w.workId))) ++
      d.sourceWorks.flatMap(WorkSignature.forSourceWork)
    r.map(researcherSig) ++ ws.map(workSig)

  // A synthetic work-side signature for pure identifier tests (not validated, not blocked).
  def wsig(
      r: String,
      dois: Vector[String] = Vector.empty,
      arxiv: Vector[String] = Vector.empty,
      openalex: Vector[String] = Vector.empty
  ): CandidateSignature =
    val kind = if r.startsWith("dblp:") then RefKind.DBLP_WORK else RefKind.SOURCE_WORK
    workSig(
      WorkSignature(
        ref = ref(r),
        refKind = kind,
        sourceRecordId = right(SourceRecordId.parse(r)),
        title = "A Synthetic Title For Identifier Tests",
        dois = dois,
        arxivIds = arxiv,
        openalexIds = openalex,
        authorDisplayNames = Vector("Ann Example")
      )
    )

  // A synthetic researcher-side signature for pure identifier tests (not validated, not blocked).
  def rsig(
      r: String,
      orcids: Vector[String] = Vector.empty,
      pids: Vector[String] = Vector.empty
  ): CandidateSignature =
    val body = r.dropWhile(_ != ':').drop(1)
    val (kind, src) =
      if r.startsWith("mention:") then (RefKind.DBLP_MENTION, body.takeWhile(_ != '#'))
      else if r.startsWith("source-author:") then (RefKind.SOURCE_AUTHOR, body.takeWhile(_ != '#'))
      else (RefKind.SOURCE_PERSON, "orcid:" + body)
    researcherSig(
      ResearcherSignature(
        ref = ref(r),
        refKind = kind,
        sourceRecordId = right(SourceRecordId.parse(src)),
        displayNames = Vector("Ann Example"),
        orcids = orcids,
        dblpPids = pids,
        coauthorDisplayNames = Vector.empty,
        affiliations = Vector.empty,
        claimedWorkDois = Vector.empty
      )
    )

  def candidate(sigs: Vector[CandidateSignature], x: String, y: String): MatchCandidate =
    val (a, b) = CandidatePair.canonical(ref(x), ref(y)).get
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

  // Identifier-group blocks (complete membership, canonical order) of the signatures.
  def idGroups(
      sigs: Vector[CandidateSignature],
      maxBlockSize: Int
  ): Vector[(CandidateBlock, Vector[CandidateBlockMember])] =
    sigs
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
          maxBlockSize = maxBlockSize,
          runId = blockingRunId,
          provenance = derivedProv
        )
        val members = sorted.zipWithIndex.map((r, i) =>
          CandidateBlockMember(id, i + 1L, r, Blocking.Version, blockingRunId, derivedProv)
        )
        (block, members)
      }

  def schemeOfKind(kind: String): Option[IdentifierScheme] = kind match
    case "id-orcid"         => Some(IdentifierScheme.ORCID)
    case "id-doi"           => Some(IdentifierScheme.DOI)
    case "id-arxiv"         => Some(IdentifierScheme.ARXIV)
    case "id-openalex-work" => Some(IdentifierScheme.OPENALEX)
    case _                  => None

  def exactGroups(
      groups: Vector[(CandidateBlock, Vector[CandidateBlockMember])],
      limit: Int
  ): Vector[ExactIdentifierGroup] =
    groups.flatMap { (b, ms) =>
      schemeOfKind(b.kind).map(s =>
        right(
          ExactIdentifierGroup.of(
            s,
            b.renderedKey.substring(b.kind.length + 1),
            ms.map(_.ref),
            limit,
            derivedProv
          )
        )
      )
    }

  def manifest(runId: RunId, parents: Vector[RunId], params: Map[String, String]): RunManifest =
    RunManifest(
      runId = runId,
      parentRunIds = parents,
      step = "hadoop.et-fixture",
      stepVersion = "0.1.0",
      codeRevision = "fedcba9876543210fedcba9876543210fedcba98",
      configVersion = 1,
      configHash = "sha256:" + "0" * 64,
      inputs =
        if parents.isEmpty then
          Vector(DatasetInput(SourceType.DBLP, snapshot, "sha256:" + "1" * 64, "file:///et"))
        else Vector.empty,
      parameters = params,
      outputSchemaVersions = Vector("work-v1"),
      createdAt = "2026-11-08T00:00:00Z"
    )

  def blockingParams(maxBlockSize: Int): Map[String, String] = Map(
    "blocking.coauthorContextMaxTeamSize" -> "50",
    "blocking.version" -> Blocking.Version,
    "blocking.maxBlockSize" -> maxBlockSize.toString
  )

  def inputs(d: Data, exactLimit: Int = 1000): ReviewInputs =
    val sigs = signatures(d)
    val groups = idGroups(sigs, d.maxBlockSize)
    val exact = exactGroups(groups, exactLimit)
    val mcs = d.candidatePairs.map((x, y) => candidate(sigs, x, y))
    val sourceRun = RunDir(
      Paths.get("run=" + sourceRunId.value),
      sourceRunId,
      manifest(sourceRunId, Vector.empty, Map.empty),
      "sha256:" + "a" * 64,
      Vector.empty
    )
    val blockingRun = RunDir(
      Paths.get("run=" + blockingRunId.value),
      blockingRunId,
      manifest(blockingRunId, Vector(sourceRunId), blockingParams(d.maxBlockSize)),
      "sha256:" + "b" * 64,
      Vector.empty
    )
    ReviewInputs(
      sourceRun,
      blockingRun,
      loaded(d.works),
      loaded(metadataOf(d)),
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

  def blockingConfig(maxBlockSize: Int): BlockingConfig =
    BlockingConfig(Blocking.Version, maxBlockSize, 50)

  def verifyInputs(
      in: ReviewInputs,
      extras: Vector[ExtraIdentifier] = Vector.empty,
      maxBlockSize: Int = 200
  ): Either[Vector[String], VerifiedInputs] =
    VerifiedInputs.verify(in, blockingConfig(maxBlockSize), extras)

  def verified(d: Data, extras: Vector[ExtraIdentifier] = Vector.empty): VerifiedInputs =
    right(verifyInputs(inputs(d), extras, d.maxBlockSize))

  // The provisional p0 band VALUES of SPEC.md section 7, under the threshold-set label in force
  // (p0r12, SPEC 27.11; the labels p0 and p0r2 to p0r11 are retired, the values unchanged).
  val researcherP0: KindPolicy =
    KindPolicy(
      CandidateEntityKind.RESEARCHER,
      "er-resolution-v1.p0r12.researcher",
      "p0r12",
      0.95,
      0.10,
      0.50,
      0.95
    )
  val workP0: KindPolicy =
    KindPolicy(
      CandidateEntityKind.WORK,
      "er-resolution-v1.p0r12.work",
      "p0r12",
      0.97,
      0.10,
      0.60,
      0.97
    )

  // Every probabilistic pair with 0 < c < 1 lands in the LLM band.
  def widePolicy(kind: CandidateEntityKind): KindPolicy =
    val suffix = ErVersions.kindSuffix(kind)
    KindPolicy(kind, s"er-resolution-v1.wide.$suffix", "wide", 1.0, 0.0, 0.0, 1.0)

  def ctx(
      kind: CandidateEntityKind,
      policy: Option[KindPolicy] = None,
      adjudicator: Adjudicator = Adjudicator.Unavailable,
      extras: Vector[ExtraIdentifier] = Vector.empty,
      llmMaxPairs: Int = PolicyConstants.LlmMaxPairsPerRun,
      cache: LlmCache = LlmCache(),
      runId: RunId = erRunId
  ): RunContext =
    val kp = policy.getOrElse(
      if kind == CandidateEntityKind.RESEARCHER then researcherP0 else workP0
    )
    RunContext(kind, kp, runId, createdAt, adjudicator, cache, extras, llmMaxPairs)

  def decide(d: Data, c: RunContext): Vector[Decided] =
    Resolver.decide(verified(d, c.extras), c)

  def byRefs(ds: Vector[Decided], x: String, y: String): Decided =
    ds.find(d => Set(d.pair.a.ref.value, d.pair.b.ref.value) == Set(x, y))
      .getOrElse(throw IllegalStateException(s"no decision for $x x $y"))

  def findRefs(ds: Vector[Decided], x: String, y: String): Option[Decided] =
    ds.find(d => Set(d.pair.a.ref.value, d.pair.b.ref.value) == Set(x, y))

  // A synthetic decision for clustering tests (refs must be signatures of `v`).
  def fake(
      v: VerifiedInputs,
      x: String,
      y: String,
      outcome: MatchOutcome,
      path: MatchPath,
      confidence: Double,
      policy: KindPolicy = researcherP0
  ): Decided =
    val (a, b) = CandidatePair.canonical(ref(x), ref(y)).get
    val sa = v.sigs(a.value)
    val sb = v.sigs(b.value)
    val kind = sa.entityKind
    val pairId = CandidatePairId.of(kind, a, b)
    val d = MatchDecision(
      MatchDecisionId.of(a, b, policy.policyVersion, erRunId),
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
      erRunId,
      Provenance(
        SourceType.SCHOLARCHAIN,
        inputRunIds = v.parents,
        supportRef = Some(pairId.value),
        step = ErVersions.DecideStep,
        stepVersion = ErVersions.StepVersion,
        policyVersion = Some(policy.policyVersion),
        runId = erRunId
      )
    )
    Decided(
      PairInput(kind, pairId, sa, sb, GeneratedBy.MATCH_CANDIDATE, None, Vector.empty),
      d,
      path,
      Score(0.0, confidence, Vector.empty),
      IdComparison(Vector.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty),
      Map.empty,
      None
    )

  // An offline, deterministic test double that records every call (prompt and input).
  final class ScriptedAdjudicator(
      val modelVersion: String,
      reply: AdjudicationInput => AdjudicatorReply
  ) extends Adjudicator:
    val prompts: ArrayBuffer[String] = ArrayBuffer.empty
    val seen: ArrayBuffer[AdjudicationInput] = ArrayBuffer.empty
    def adjudicate(prompt: String, input: AdjudicationInput): AdjudicatorReply =
      prompts += prompt
      seen += input
      reply(input)

  // ------------------------------------------------------------------ run directories on disk

  // The module's committed kind configuration files (read only; the tests run from the build
  // root or from the module directory).
  def policyFile(name: String): Path =
    Vector(Paths.get("modules/entity-resolution/policy", name), Paths.get("policy", name))
      .find(Files.isRegularFile(_))
      .getOrElse(throw IllegalStateException(s"policy file $name not found"))

  val codeRevision = "fedcba9876543210fedcba9876543210fedcba98"

  private def lines[T](records: Vector[T])(using RecordCodec[T]): String =
    records.map(r => right(Wire.encode(r)) + "\n").mkString

  private def write(p: Path, s: String): Unit =
    Files.createDirectories(p.getParent)
    Files.write(p, s.getBytes(UTF_8))

  final case class DatasetFile(
      job: String,
      dataset: String,
      schema: String,
      content: String,
      records: Int
  )

  def df[T](job: String, dataset: String, records: Vector[T])(using
      c: RecordCodec[T]
  ): DatasetFile =
    DatasetFile(job, dataset, c.schemaVersion.value, lines(records), records.size)

  def writeRun(
      root: Path,
      runId: RunId,
      parents: Vector[RunId],
      params: Map[String, String],
      files: Vector[DatasetFile]
  ): Path =
    val dir = root.resolve(s"run=${runId.value}")
    write(
      dir.resolve("_manifest/run-manifest.json"),
      right(Wire.encode(manifest(runId, parents, params))) + "\n"
    )
    val entries = files.map(f =>
      ujson.Obj(
        "job" -> f.job,
        "dataset" -> f.dataset,
        "schemaVersion" -> f.schema,
        "path" -> s"jobs/${f.job}/${f.dataset}",
        "records" -> f.records
      )
    )
    write(
      dir.resolve("_export/datasets.json"),
      ujson.write(
        ujson.Obj(
          "schemaVersion" -> "hadoop-export-index-v1",
          "runId" -> runId.value,
          "datasets" -> ujson.Arr.from(entries)
        ),
        indent = 2
      )
    )
    files.foreach { f =>
      write(dir.resolve(s"jobs/${f.job}/_SUCCESS"), "")
      val ds = dir.resolve(s"jobs/${f.job}/${f.dataset}")
      Files.createDirectories(ds)
      if f.content.nonEmpty then write(ds.resolve("part-r-00000"), f.content)
    }
    dir

  // Writes the source run and the blocking run of `d` below `root`; returns (source, blocking).
  def writeRuns(root: Path, d: Data): (Path, Path) =
    val in = inputs(d)
    val s = writeRun(
      root,
      sourceRunId,
      Vector.empty,
      Map.empty,
      Vector(
        df("dblp-sparql-extract", "work", in.works.map(_.value)),
        df("dblp-sparql-extract", "dblp-work-metadata", in.metadata.map(_.value)),
        df("source-normalize", "source-work", in.sourceWorks.map(_.value)),
        df("source-normalize", "source-person", in.persons.map(_.value))
      )
    )
    val b = writeRun(
      root,
      blockingRunId,
      Vector(sourceRunId),
      blockingParams(d.maxBlockSize),
      Vector(
        df("candidate-signature", "candidate-signature", in.signatures.map(_.value)),
        df("blocking-level-1", "candidate-block", in.blocks.map(_.value)),
        df("blocking-level-1", "candidate-block-member", in.members.map(_.value)),
        df("blocking-level-2", "candidate-block", Vector.empty[CandidateBlock]),
        df("blocking-level-2", "candidate-block-member", Vector.empty[CandidateBlockMember]),
        df("blocking-level-3", "candidate-block", Vector.empty[CandidateBlock]),
        df("blocking-level-3", "candidate-block-member", Vector.empty[CandidateBlockMember]),
        df("exact-identifier", "exact-identifier-group", in.groups.map(_.value)),
        df("candidate-join", "match-candidate", in.candidates.map(_.value))
      )
    )
    (s, b)
