package scholarchain.entityresolution.resolve

import java.nio.file.Path

import scala.util.control.NonFatal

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

/** The bytes of every output file of one run, in output order (run manifest, datasets, run report).
  * This is the IN-MEMORY TEST SEAM ([[RunOutputs.assemble]], [[RunResolution.resolve]]): the
  * production run never builds it and streams the files instead ([[RunOutputs.writeTo]]).
  */
final case class RunOutput(files: Vector[(String, Array[Byte])], report: RunReport)

/** Everything one run writes, before it is written (HA21): the encoded run manifest (one small
  * line), the datasets in output order as record-by-record encoders (never serialized as a whole),
  * and the run report built from the [[OutputFile]]s that writing them produced.
  */
final case class OutputPlan(
    manifestLine: String,
    datasets: Vector[OutputDataset],
    report: Vector[OutputFile] => RunReport
)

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

  /** A dataset of core records, encoded one record at a time by the core codec. */
  private def lines[T](name: String, xs: () => Iterator[T])(using RecordCodec[T]): OutputDataset =
    OutputDataset(name, () => xs().map(x => Wire.encode(x).left.map(_.map(_.toString))))

  /** A module JSON Lines dataset, encoded one record at a time. */
  private def jsonl[T](name: String, xs: Vector[T])(using ScholarJson.ReadWriter[T]) =
    OutputDataset(name, () => xs.iterator.map(x => Right(ScholarJson.write(x))))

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

  /** Assembles every output of one run IN MEMORY (the test seam): [[plan]], then the shared
    * streaming writer into a [[MemorySink]]. The bytes are those [[writeTo]] writes to disk.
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
    plan(v, ctx, lp, codeRevision, decided, cr, code).flatMap(inMemory)

  /** Plans every output of one run (datasets through core codecs, the run manifest and the report)
    * after every pre-check; nothing is encoded beyond the run manifest.
    */
  def plan(
      v: VerifiedInputs,
      ctx: RunContext,
      lp: LoadedPolicy,
      codeRevision: String,
      decided: Vector[Decided],
      cr: ClusterResult,
      code: Option[CodeIdentity] = None
  ): Either[Vector[String], OutputPlan] =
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
    else planChecked(v, ctx, lp, codeRevision, decided, cr, identity.toOption.get, llmRecords)

  private def planChecked(
      v: VerifiedInputs,
      ctx: RunContext,
      lp: LoadedPolicy,
      codeRevision: String,
      decided: Vector[Decided],
      cr: ClusterResult,
      code: CodeIdentity,
      llmRecords: Vector[LlmCacheEntry]
  ): Either[Vector[String], OutputPlan] =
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
    def byOutcome(o: MatchOutcome) = () => ds.iterator.filter(_.decision == o)
    val all = lines("match-decision", () => ds.iterator)
    val acc = lines("accepted", byOutcome(MatchOutcome.ACCEPTED))
    val rej = lines("rejected", byOutcome(MatchOutcome.REJECTED))
    val unr = lines("unresolved", byOutcome(MatchOutcome.UNRESOLVED))
    val con = lines("conflict", byOutcome(MatchOutcome.CONFLICT))
    val can = lines[CanonicalResearcher]("canonical-researcher", () => cr.canonical.iterator)
    val lnk = lines[IdentityLink]("identity-link", () => cr.links.iterator)
    val moduleSets = Vector(
      jsonl("cluster-violation", cr.violations),
      jsonl("llm-adjudication", llmRecords),
      jsonl("operational-review-queue", items)
    ) ++ (if ctx.kind == CandidateEntityKind.RESEARCHER then
            Vector(
              jsonl("researcher-cluster-member", cr.members),
              jsonl("issued-researcher-id", cr.issued)
            )
          else Vector(jsonl("work-cluster", cr.workClusters)))
    val datasets: Vector[OutputDataset] =
      Vector(all, acc, rej, unr, con) ++ moduleSets.take(3) ++
        (if ctx.kind == CandidateEntityKind.RESEARCHER then Vector(can, lnk) ++ moduleSets.drop(3)
         else moduleSets.drop(3))
    // HA21 (review F1): a validation-only pre-pass before anything is written. Every record is
    // encoded and discarded (nothing retained), in the pre-HA21 order: the core-codec datasets
    // (canonical researchers and identity links for every kind, as before; the first failing
    // dataset's findings win), then the run manifest, then the module JSON Lines datasets (whose
    // encoder can only fail by an exception). Any finding refuses the run with nothing written.
    val coreFindings =
      Vector(all, acc, rej, unr, con, can, lnk).iterator
        .map(OutputWriter.validate(_))
        .find(_.nonEmpty)
    def moduleFindings =
      moduleSets.iterator.map(OutputWriter.validate(_)).find(_.nonEmpty)
    def report(outputs: Vector[OutputFile]): RunReport =
      val llmDecided = decided.filter(_.llm.nonEmpty)
      val sizes = cr.clusters.map(_.size)
      RunReport(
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
    for
      _ <- coreFindings.toLeft(())
      man <- Wire.encode(manifest).left.map(_.map(f => s"run manifest: $f"))
      _ <- moduleFindings.toLeft(())
    yield OutputPlan(man, datasets, report)

  /** The file names of a plan in output order: run manifest, datasets, run report. */
  def names(p: OutputPlan): Vector[String] =
    ManifestFile +: p.datasets.map(d => part(d.name)) :+ ReportFile

  /** The report file's bytes (one record: the indented report, then "\n"). */
  private def reportRecord(r: RunReport): Iterator[Either[Vector[String], String]] =
    Iterator.single(r).map(x => Right(ScholarJson.write(x, indent = 2)))

  /** The temporary name of the run report inside the output directory while it is written: the
    * report is published as [[ReportFile]] only once it is complete, closed and sealed.
    */
  val ReportTemp = ".run-report.json.incomplete"

  private def describe(e: Throwable): String =
    s"${e.getClass.getSimpleName}: ${String.valueOf(e.getMessage)}"

  /** Writes a planned run through `sink` with the shared streaming writer (HA21).
    *
    * Order: every dataset part in output order, then the run manifest, then the run report (built
    * from the SHA-256 and record counts of the bytes actually written; manifest first in its
    * `outputs`, as before). Each file is sealed (read-only on disk) only after it is completely
    * written and closed. The run report is the completion marker: it is written as [[ReportTemp]],
    * closed and sealed, and only then moved create-only to [[ReportFile]] (never replacing an
    * existing file), so a `run-report.json` exists only for a complete run. The run manifest is not
    * staged: without the report it does not mark a run complete.
    *
    * An interrupt before anything is written refuses the run without creating the output directory;
    * so does a refusal by [[OutputSink.prepare]]. On any later failure (IO, an interrupt checked
    * before every file and record, or an encoder failure of a plan not built by [[plan]]) writing
    * stops at once: no further file, in particular no run manifest or run report after a failed
    * dataset, is written; nothing is deleted (a failed report stays as [[ReportTemp]]); the
    * findings end with the sink's INCOMPLETE finding.
    */
  def write(
      p: OutputPlan,
      sink: OutputSink,
      interrupted: () => Boolean = OutputWriter.threadInterrupted
  ): Either[Vector[String], RunReport] =
    def incomplete(fs: Vector[String]) = fs :+ sink.incompleteFinding
    def one(name: String, records: Iterator[Either[Vector[String], String]]) =
      OutputWriter.writeFile(sink, name, records, interrupted).left.map(incomplete)
    def publish(): Either[Vector[String], Unit] =
      try Right(sink.publish(ReportTemp, ReportFile))
      catch
        case NonFatal(e) =>
          Left(incomplete(Vector(s"$ReportFile: cannot be published (${describe(e)})")))
    def prepared: Either[Vector[String], Unit] =
      if interrupted() then Left(Vector("the run was interrupted; no output was written"))
      else
        try sink.prepare(names(p) :+ ReportTemp).left.map(Vector(_))
        catch
          case NonFatal(e) =>
            Left(Vector(s"the output target cannot be prepared (${describe(e)})"))
    val none: Either[Vector[String], Vector[OutputFile]] = Right(Vector.empty)
    for
      _ <- prepared
      parts <- p.datasets.foldLeft(none) { (acc, d) =>
        acc.flatMap(done => one(part(d.name), d.records()).map(done :+ _))
      }
      man <- one(ManifestFile, Iterator.single(Right(p.manifestLine)))
      report = p.report(man +: parts)
      _ <- one(ReportTemp, reportRecord(report))
      _ <- publish()
    yield report

  /** The production writer: create-only, read-only files below `outDir` ([[FileSink]]). Returns the
    * report and the paths in output order; it never retains or recreates file contents.
    */
  def writeTo(outDir: Path, p: OutputPlan): Either[Vector[String], (RunReport, Vector[Path])] =
    val sink = FileSink(outDir)
    write(p, sink).map(r => (r, names(p).map(sink.path)))

  /** The in-memory test seam: the same writer into a [[MemorySink]]. */
  def inMemory(p: OutputPlan): Either[Vector[String], RunOutput] =
    val sink = MemorySink()
    write(p, sink).map(r => RunOutput(names(p).map(n => n -> sink.bytes(n)), r))

  /** Decisions are validated by the core codec before anything is written. */
  def validateAll(ds: Vector[MatchDecision]): Vector[String] =
    ds.flatMap(d => MatchDecision.validate(d).map(f => s"${d.decisionId.value}: $f"))
