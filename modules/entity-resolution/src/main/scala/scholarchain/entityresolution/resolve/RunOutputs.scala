package scholarchain.entityresolution.resolve

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.blocking.{Blocking, CandidateEntityKind, CandidateFeatures}
import scholarchain.core.enums.MatchOutcome
import scholarchain.core.id.{CodePointOrder, Hashing}
import scholarchain.core.json.{RecordCodec, ScholarJson, Wire}
import scholarchain.core.model.{CanonicalResearcher, IdentityLink, MatchDecision}
import scholarchain.core.provenance.{Provenance, RunManifest}
import scholarchain.core.schema.SchemaVersion
import scholarchain.entityresolution.io.{InputFile, Origin}
import scholarchain.entityresolution.review.{GeneratedBy, InputDigest, OutputFile, SideContext}

/** One item of the operational human-review queue: an UNRESOLVED or CONFLICT decision, or an
  * ACCEPTED decision a cluster constraint kept from merging. Traceable to its source records
  * (`evidence`) and stable across runs (`itemId` names the pair, not the run). Unlike the blinded
  * evaluation queue, it shows features, score and rules: it is for resolving open cases.
  */
final case class OperationalReviewItem(
    schemaVersion: String,
    itemId: String,
    itemKind: String,
    entityKind: CandidateEntityKind,
    pairId: String,
    decisionId: String,
    outcome: MatchOutcome,
    effectiveStatus: MatchOutcome,
    path: MatchPath,
    confidence: Double,
    reasonCodes: Vector[String],
    rulesFired: Vector[String],
    features: Map[String, Double],
    constraint: Option[ClusterConstraint] = None,
    conflictingRefs: Vector[String],
    refA: String,
    refB: String,
    sideA: SideContext,
    sideB: SideContext,
    generatedBy: GeneratedBy,
    evidence: Vector[Origin],
    policyVersion: String,
    runId: String,
    provenance: Provenance
)

object OperationalReviewItem:
  val Schema = "er-operational-review-item-v2"
  given ScholarJson.ReadWriter[Map[String, Double]] = ScholarJson.sortedMapReadWriter[Double]
  given ScholarJson.ReadWriter[OperationalReviewItem] = ScholarJson.macroRW

final case class CountRow(key: Vector[String], count: Int)

object CountRow:
  given ScholarJson.ReadWriter[CountRow] = ScholarJson.macroRW

final case class LlmStats(
    adjudicatorModelVersion: String,
    maxPairsPerRun: Int,
    bandPairs: Int,
    sent: Int,
    budgetExceeded: Int,
    answered: Int,
    unavailableOrTimeout: Int,
    cacheEntries: Int
)

object LlmStats:
  given ScholarJson.ReadWriter[LlmStats] = ScholarJson.macroRW

final case class ClusterStats(
    nodes: Int,
    clusters: Int,
    multiMemberClusters: Int,
    largestCluster: Int,
    appliedEdges: Int,
    violations: Vector[CountRow],
    canonicalResearchers: Vector[CountRow],
    researcherIdBasis: Vector[CountRow],
    identityLinks: Vector[CountRow],
    workClusters: Vector[CountRow],
    orcidSplits: Vector[String],
    /** Entries of the cumulative issued-ID registry this run wrote (prior + new). */
    registryEntries: Int = 0,
    /** Entries carried forward from the prior registry (basis reused). */
    registryCarried: Int = 0,
    /** Prior registry anchors absent from this run (carried forward unchanged). */
    registryAbsentAnchors: Vector[String] = Vector.empty,
    /** Computed IDs refused because they were already issued (anchor ID issued instead). */
    idCollisions: Vector[String] = Vector.empty
)

object ClusterStats:
  given ScholarJson.ReadWriter[ClusterStats] = ScholarJson.macroRW

/** The run report (er-run-report-v1). It has no wall-clock duration, so a run's outputs are a pure
  * function of its inputs, run ID and creation time.
  */
final case class RunReport(
    schemaVersion: String,
    runId: String,
    createdAt: String,
    entityKind: CandidateEntityKind,
    policy: KindPolicy,
    kindPolicyDigest: String,
    thresholdStatus: String,
    inputRunIds: Vector[String],
    inputSetDigest: String,
    inputFiles: Vector[InputFile],
    candidates: Vector[CountRow],
    decisions: Vector[CountRow],
    reasonCodes: Vector[CountRow],
    llm: LlmStats,
    clusters: ClusterStats,
    reviewQueue: Vector[CountRow],
    notes: Vector[String],
    outputs: Vector[OutputFile],
    code: Option[CodeIdentity] = None,
    extraIdentifiersDigest: Option[String] = None
)

object RunReport:
  given ScholarJson.ReadWriter[RunReport] = ScholarJson.macroRW

/** The bytes of every output file of one run. */
final case class RunOutput(files: Vector[(String, Array[Byte])], report: RunReport)

object RunOutputs:
  val ManifestFile = "_manifest/run-manifest.json"
  val ReportFile = "run-report.json"
  def part(dataset: String): String = s"$dataset/part-00000.jsonl"

  /** Where the calibration and development-exposure history is recorded (records closeout E1, E5;
    * SPEC.md section 27.12). The run report points to it and claims no blindness, independence or
    * absence of tuning.
    */
  val ExposureHistoryRef = "SPEC.md section 27.12"

  /** What a matching run reads (records closeout E1). Before E1 the report said "no labels exist",
    * which was false once calibration and held-out labels existed; this statement describes the
    * run's inputs instead.
    */
  val InputScope: String =
    "this matching run reads only its policy configuration file, the two input run directories " +
      "and, when given, the issued-ID registry, the extra-identifier file and the LLM adapter " +
      "configuration; it reads no label, evaluation review-queue, freeze or evaluation artifact"

  private val ord = CodePointOrder.ordering

  private def counts(keys: Vector[Vector[String]]): Vector[CountRow] =
    keys
      .groupBy(identity)
      .toVector
      .map((k, xs) => CountRow(k, xs.size))
      .sortBy(_.key.mkString("\u0001"))(using ord)

  private def lines[T](xs: Vector[T])(using RecordCodec[T]): Either[Vector[String], String] =
    val enc = xs.map(Wire.encode(_))
    val errs = enc.collect { case Left(fs) => fs.map(_.toString) }.flatten
    if errs.nonEmpty then Left(errs) else Right(enc.collect { case Right(l) => l + "\n" }.mkString)

  private def jsonl[T](xs: Vector[T])(using ScholarJson.ReadWriter[T]): String =
    xs.map(x => ScholarJson.write(x) + "\n").mkString

  def reviewItems(v: VerifiedInputs, decided: Vector[Decided], cr: ClusterResult) =
    val violatedBy = cr.violations.groupBy(_.pairId)
    decided
      .flatMap { d =>
        val (sa, sb, ev) = Resolver.sides(v, d.pair)
        def item(kind: String, effective: MatchOutcome, viol: Option[ClusterViolation]) =
          OperationalReviewItem(
            schemaVersion = OperationalReviewItem.Schema,
            itemId = "er-review-item:v1:" + Hashing.digest(
              "er-review-item",
              d.pair.pairId.value,
              kind,
              viol.map(_.constraint.toString).getOrElse("")
            ),
            itemKind = kind,
            entityKind = d.pair.kind,
            pairId = d.pair.pairId.value,
            decisionId = d.decision.decisionId.value,
            outcome = d.decision.decision,
            effectiveStatus = effective,
            path = d.path,
            confidence = d.decision.confidence,
            reasonCodes =
              (d.decision.reasonCodes ++ viol.map(_ => "CLUSTER_CONSTRAINT")).sorted(using ord),
            rulesFired = d.decision.rulesFired,
            features = d.features,
            constraint = viol.map(_.constraint),
            conflictingRefs = viol.map(_.conflictingRefs).getOrElse(Vector.empty),
            refA = d.pair.a.ref.value,
            refB = d.pair.b.ref.value,
            sideA = sa,
            sideB = sb,
            generatedBy = d.pair.generatedBy,
            evidence = ev,
            policyVersion = d.decision.policyVersion,
            runId = d.decision.runId.value,
            provenance = Provenance(
              sourceType = d.decision.provenance.sourceType,
              inputRunIds = d.decision.provenance.inputRunIds,
              supportRef = Some(d.decision.decisionId.value),
              step = ErVersions.ReviewStep,
              stepVersion = ErVersions.StepVersion,
              policyVersion = Some(d.decision.policyVersion),
              runId = d.decision.runId
            )
          )
        val own = d.decision.decision match
          case MatchOutcome.UNRESOLVED => Vector(item("DECISION", MatchOutcome.UNRESOLVED, None))
          case MatchOutcome.CONFLICT   => Vector(item("DECISION", MatchOutcome.CONFLICT, None))
          case _                       => Vector.empty
        own ++ violatedBy
          .getOrElse(d.pair.pairId.value, Vector.empty)
          .map(x => item("CLUSTER_VIOLATION", MatchOutcome.UNRESOLVED, Some(x)))
      }
      .sortBy(_.itemId)(using ord)

  /** Assembles every output of one run: datasets through core codecs (create-only on disk), the run
    * manifest and the report.
    */
  def assemble(
      v: VerifiedInputs,
      ctx: RunContext,
      lp: LoadedPolicy,
      codeRevision: String,
      decided: Vector[Decided],
      cr: ClusterResult,
      code: Option[CodeIdentity] = None
  ): Either[Vector[String], RunOutput] =
    val identity = code match
      case Some(c) => Right(c)
      case None    => CodeIdentity.current(codeRevision, "unknown")
    val llmRecords = ctx.cache.records
    val provenanceErrs = llmRecords
      .filter(_.provenance.isEmpty)
      .map(e => s"llm-adjudication ${e.cacheKey}: no provenance")
    val pre = cr.findings ++ provenanceErrs ++
      // ER-7 (human ruling D): a test double is never recorded as none-unavailable
      AdjudicatorIdentity.refusal(ctx.adjudicator).toVector ++
      identity.left.getOrElse(Vector.empty) ++
      identity.toOption
        .filter(_.codeRevision != codeRevision)
        .map(_ => "code identity names another code revision")
        .toVector ++
      // m-1 (ER-6): a supplied identity must be the running code (method and all three digests)
      identity.toOption.toVector
        .flatMap(CodeIdentity.runningFindings)
        .map(e => s"code identity refused: $e")
    if pre.nonEmpty then Left(pre)
    else assembleChecked(v, ctx, lp, codeRevision, decided, cr, identity.toOption.get, llmRecords)

  private def assembleChecked(
      v: VerifiedInputs,
      ctx: RunContext,
      lp: LoadedPolicy,
      codeRevision: String,
      decided: Vector[Decided],
      cr: ClusterResult,
      code: CodeIdentity,
      llmRecords: Vector[LlmCacheEntry]
  ): Either[Vector[String], RunOutput] =
    val ds = decided.map(_.decision)
    val extrasDigest = ExtrasDigest.of(ctx.extras)
    val kindDigest = PolicyDescriptor.ofLoaded(Vector(lp), ctx.adjudicator.modelVersion).digest
    val core = Vector(
      SchemaVersion.MatchDecision.value,
      SchemaVersion.RunManifest.value
    ) ++ (if ctx.kind == CandidateEntityKind.RESEARCHER then
            Vector(SchemaVersion.CanonicalResearcher.value, SchemaVersion.IdentityLink.value)
          else Vector.empty)
    val module = Vector(
      ClusterViolation.Schema,
      LlmCacheEntry.Schema,
      OperationalReviewItem.Schema,
      ErVersions.RunReport
    ) ++ (if ctx.kind == CandidateEntityKind.RESEARCHER then
            Vector(ResearcherClusterMember.Schema, IssuedResearcherId.Schema)
          else Vector(WorkCluster.Schema))
    val manifest = RunManifest(
      runId = ctx.runId,
      parentRunIds = v.parents,
      step = ErVersions.RunStep,
      stepVersion = ErVersions.StepVersion,
      codeRevision = codeRevision,
      configVersion = lp.config.configVersion,
      configHash = "sha256:" + lp.configSha256,
      inputs = Vector.empty,
      parameters = Map(
        "er.entityKind" -> ctx.kind.toString,
        "er.policyVersion" -> ctx.policy.policyVersion,
        "er.thresholdSet" -> ctx.policy.thresholdSet,
        "er.thresholdStatus" -> "PROVISIONAL",
        "er.acceptThreshold" -> ctx.policy.accept.toString,
        "er.rejectThreshold" -> ctx.policy.reject.toString,
        "er.llmBandMin" -> ctx.policy.llmMin.toString,
        "er.llmBandMax" -> ctx.policy.llmMax.toString,
        "er.kindPolicyDigest" -> kindDigest,
        "er.scoreVersion" -> ErVersions.Score,
        "er.featureVersion" -> CandidateFeatures.Version,
        "er.promptVersion" -> ErVersions.Prompt,
        "er.adjudicatorModelVersion" -> ctx.adjudicator.modelVersion,
        "er.llmMaxPairsPerRun" -> ctx.llmMaxPairs.toString,
        "er.extraIdentifiers" -> ctx.extras.size.toString,
        "er.extraIdentifiersDigest" -> extrasDigest,
        "er.codeDigest" -> code.moduleCodeDigest,
        "er.coreCodeDigest" -> code.coreCodeDigest,
        "er.libraryDigest" -> code.libraryDigest,
        "er.configResourceDigest" -> code.configResourceDigest,
        "er.adjudicatorImplementation" -> AdjudicatorIdentity.of(ctx.adjudicator).implementation,
        "er.adjudicatorImplementationCoverage" -> AdjudicatorIdentity.of(ctx.adjudicator).coverage,
        "er.codeDigestMethod" -> CodeIdentity.MethodId,
        // ER-9: informational (the JDK is not hashed by the code identity, er-code-digest-v6)
        "er.jdk" -> CodeIdentity.jdkDescription,
        // ER-9c (er-code-digest-v6): JVM input arguments digest, recorded, not compared
        "er.jvmArgumentsDigest" -> code.jvmArgumentsDigest,
        "er.treeState" -> code.treeState,
        "er.treeStateSource" -> ErVersions.TreeStateSource,
        "er.inputSetDigest" -> InputDigest.of(v.in.files),
        "blocking.version" -> Blocking.Version,
        "blocking.maxBlockSize" -> v.maxBlockSize.toString,
        "blocking.coauthorContextMaxTeamSize" -> v.in.coauthorContextMaxTeamSize.toString
      ) ++ ctx.extrasFileSha256.map("er.extraIdentifiersFileSha256" -> _) ++
        // ER-9: a production adapter's configuration identity (empty for every other adjudicator);
        // only `er.adjudicator*` keys, which never collide with the keys above
        ctx.adjudicator.identityParameters.filter((k, _) =>
          k.startsWith("er.adjudicator") && !Set(
            "er.adjudicatorModelVersion",
            "er.adjudicatorImplementation",
            "er.adjudicatorImplementationCoverage"
          )(k)
        ),
      outputSchemaVersions = (core ++ module).sorted(using ord),
      createdAt = ctx.createdAt
    )
    val items = reviewItems(v, decided, cr)
    def byOutcome(o: MatchOutcome) = ds.filter(_.decision == o)
    val core1 = for
      all <- lines(ds)
      acc <- lines(byOutcome(MatchOutcome.ACCEPTED))
      rej <- lines(byOutcome(MatchOutcome.REJECTED))
      unr <- lines(byOutcome(MatchOutcome.UNRESOLVED))
      con <- lines(byOutcome(MatchOutcome.CONFLICT))
      can <- lines[CanonicalResearcher](cr.canonical)
      lnk <- lines[IdentityLink](cr.links)
      man <- Wire.encode(manifest).left.map(_.map(f => s"run manifest: $f"))
    yield (all, acc, rej, unr, con, can, lnk, man)
    core1.map { (all, acc, rej, unr, con, can, lnk, man) =>
      val datasets: Vector[(String, String, Int)] = Vector(
        ("match-decision", all, ds.size),
        ("accepted", acc, byOutcome(MatchOutcome.ACCEPTED).size),
        ("rejected", rej, byOutcome(MatchOutcome.REJECTED).size),
        ("unresolved", unr, byOutcome(MatchOutcome.UNRESOLVED).size),
        ("conflict", con, byOutcome(MatchOutcome.CONFLICT).size),
        ("cluster-violation", jsonl(cr.violations), cr.violations.size),
        ("llm-adjudication", jsonl(llmRecords), llmRecords.size),
        ("operational-review-queue", jsonl(items), items.size)
      ) ++ (if ctx.kind == CandidateEntityKind.RESEARCHER then
              Vector(
                ("canonical-researcher", can, cr.canonical.size),
                ("identity-link", lnk, cr.links.size),
                ("researcher-cluster-member", jsonl(cr.members), cr.members.size),
                ("issued-researcher-id", jsonl(cr.issued), cr.issued.size)
              )
            else Vector(("work-cluster", jsonl(cr.workClusters), cr.workClusters.size)))
      val files = Vector(ManifestFile -> (man + "\n").getBytes(UTF_8)) ++
        datasets.map((n, text, _) => part(n) -> text.getBytes(UTF_8))
      val outputs = files.zip(1 +: datasets.map(_._3)).map { case ((n, b), count) =>
        OutputFile(n, Hashing.sha256Hex(b), count)
      }
      val llmDecided = decided.filter(_.llm.nonEmpty)
      val sizes = cr.clusters.map(_.size)
      val report = RunReport(
        schemaVersion = ErVersions.RunReport,
        runId = ctx.runId.value,
        createdAt = ctx.createdAt,
        entityKind = ctx.kind,
        policy = ctx.policy,
        kindPolicyDigest = kindDigest,
        thresholdStatus =
          s"PROVISIONAL (${ctx.policy.thresholdSet}): threshold values are the p0 values set " +
            s"from domain reasoning (SPEC.md section 7); $InputScope; calibration and " +
            s"development-exposure history: $ExposureHistoryRef",
        inputRunIds = v.parents.map(_.value),
        inputSetDigest = InputDigest.of(v.in.files),
        inputFiles = v.in.files,
        candidates = counts(decided.map(d => Vector(d.pair.generatedBy.toString))),
        decisions = counts(decided.map(d => Vector(d.decision.decision.toString, d.path.toString))),
        reasonCodes = counts(ds.flatMap(_.reasonCodes.map(Vector(_)))),
        llm = LlmStats(
          ctx.adjudicator.modelVersion,
          ctx.llmMaxPairs,
          decided.count(_.decision.rulesFired.exists(_.startsWith("band:LLM"))),
          llmDecided.size,
          decided.count(_.decision.reasonCodes.contains("LLM_BUDGET")),
          llmDecided.count(_.llm.exists(_.answered)),
          llmDecided.count(_.llm.exists(r => !r.answered)),
          ctx.cache.all.size
        ),
        clusters = ClusterStats(
          nodes = sizes.sum,
          clusters = sizes.size,
          multiMemberClusters = sizes.count(_ > 1),
          largestCluster = sizes.maxOption.getOrElse(0),
          appliedEdges = cr.applied.size,
          violations = counts(cr.violations.map(x => Vector(x.constraint.toString))),
          canonicalResearchers = counts(cr.canonical.map(c => Vector(c.identityStatus.toString))),
          researcherIdBasis = counts(cr.issued.map(i => Vector(i.basis))),
          identityLinks = counts(cr.links.map(l => Vector(l.linkType.toString))),
          workClusters = counts(cr.workClusters.map(w => Vector(w.identityStatus.toString))),
          orcidSplits = cr.orcidSplits,
          registryEntries = cr.issued.size,
          registryCarried = cr.issued.count(_.basis == "reused"),
          registryAbsentAnchors = cr.registryAbsent,
          idCollisions = cr.idCollisions
        ),
        reviewQueue = counts(items.map(i => Vector(i.itemKind, i.effectiveStatus.toString))),
        notes = Vector(
          s"thresholds and weights are PROVISIONAL (${ctx.policy.thresholdSet}); $InputScope; " +
            "calibration and held-out labels exist and later policy revisions were authored " +
            s"after calibration outcomes and held-out exposure ($ExposureHistoryRef)",
          s"er.treeState '${code.treeState}' is ${ErVersions.TreeStateSource} (the tool runs no git " +
            "command and cannot verify it)",
          s"LLM adjudicator: ${ctx.adjudicator.modelVersion}; band pairs without a valid " +
            "adjudication stay UNRESOLVED (never ACCEPTED)",
          s"module-local extra identifiers supplied: ${ctx.extras.size}" +
            ctx.extrasFileSha256.fold("")(s => s" from --extra-identifiers (sha256 $s)") +
            " (Semantic Scholar and repository-URL rules are inactive without them; gap G7)",
          "decisions are immutable; a cluster-constraint violation makes the pair's effective " +
            "status UNRESOLVED (CLUSTER_CONSTRAINT) without rewriting its decision",
          "pairs blocking did not generate get no decision (candidate-generation misses)",
          s"issued-researcher-id is the CUMULATIVE registry: ${cr.issued.count(_.basis == "reused")}" +
            s" prior entries carried forward (${cr.registryAbsent.size} with an absent anchor), " +
            s"${cr.issued.count(_.basis != "reused")} issued by this run",
          s"code ${code.codeRevision} tree ${code.treeState} (both recorded only; attested by the " +
            s"caller) ${CodeIdentity.MethodId}: module ${code.moduleCodeDigest} core " +
            s"${code.coreCodeDigest} libraries ${code.libraryDigest} config resources " +
            s"${code.configResourceDigest} (computed from the loaded classes and resources; no " +
            "class shadowing)",
          s"adjudicator implementation ${AdjudicatorIdentity.of(ctx.adjudicator).implementation} " +
            s"(coverage ${AdjudicatorIdentity.of(ctx.adjudicator).coverage})"
        ),
        outputs = outputs,
        code = Some(code),
        extraIdentifiersDigest = Some(extrasDigest)
      )
      val reportBytes = (ScholarJson.write(report, indent = 2) + "\n").getBytes(UTF_8)
      RunOutput(files :+ (ReportFile -> reportBytes), report)
    }

  /** Decisions are validated by the core codec before anything is written. */
  def validateAll(ds: Vector[MatchDecision]): Vector[String] =
    ds.flatMap(d => MatchDecision.validate(d).map(f => s"${d.decisionId.value}: $f"))
