package scholarchain.entityresolution.upstream

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.time.Instant
import java.time.temporal.ChronoUnit

import scala.util.Try

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.enums.{SourceType, UpstreamDataset}
import scholarchain.core.id.{CodePointOrder, Hashing, RunId}
import scholarchain.core.json.{RecordCodec, ScholarJson, Wire}
import scholarchain.core.model.{SourceRefMembership, StageCount, UpstreamSchemas, WorkLink}
import scholarchain.core.provenance.{DatasetInput, Provenance, RunManifest}
import scholarchain.entityresolution.resolve.{CodeIdentity, CountRow, ErVersions, RunOutputs}
import scholarchain.entityresolution.review.{BuildReviewQueue, OutputFile}

/** One ER run the projection read. */
final case class ErRunRef(
    entityKind: CandidateEntityKind,
    runId: String,
    policyVersion: String,
    codeRevision: String,
    manifestSha256: String,
    reportSha256: String
)

object ErRunRef:
  given ScholarJson.ReadWriter[ErRunRef] = ScholarJson.macroRW

/** The projection report (er-upstream-projection-report-v1, module-private): the verified inputs,
  * one core StageCount per (dataset, UpstreamRefOutcome) including zeros, module diagnostics, row
  * counts, output digests, code identity and notes.
  */
final case class ProjectionReport(
    schemaVersion: String,
    runId: String,
    createdAt: String,
    erRuns: Vector[ErRunRef],
    pinnedChecksumsSha256: String,
    inputFiles: Vector[ReadFile],
    stageCounts: Vector[StageCount],
    diagnostics: Vector[CountRow],
    outputs: Vector[OutputFile],
    code: CodeIdentity,
    candidateInventory: String,
    candidateInventoryKind: String,
    notes: Vector[String]
)

object ProjectionReport:
  given ScholarJson.ReadWriter[ProjectionReport] = ScholarJson.macroRW

/** Entry point of the ER upstream projection (HA8; SPEC.md section 28):
  *
  * {{{
  * ExportCoreLinks --researcher-run <abs dir> --work-run <abs dir> --pinned-sha256 <abs file>
  *   --out <abs new dir> --code-revision <40-hex> --tree-state clean|dirty|unknown
  *   --candidate-inventory <64-hex sha256 | label> [--run-id run-<uuid4>] [--created-at <instant>]
  * }}}
  *
  * Reads the two pinned ER runs (one RESEARCHER, one WORK, same input runs and code revision),
  * verifies them fail closed ([[ErRunReader]]; `--pinned-sha256` is a `sha256sum` file whose
  * relative paths are resolved against the common parent of the two run directories), projects them
  * ([[Projection]]) and writes, create-only into a directory that must not exist:
  * `work-link/part-00000.jsonl`, `source-ref-membership/part-00000.jsonl` (core codecs), the run
  * manifest (parents = the two ER runs; declared outputs =
  * `UpstreamSchemas.ErProjectionOutputSchemaVersions`) and `projection-report.json`. Nothing is
  * written when any check fails. No ER decision or cluster is recomputed.
  *
  * Code provenance: `--code-revision` and `--tree-state` are the caller's attestation (recorded as
  * such); the module, core, library and configuration digests are computed from the running code
  * ([[CodeIdentity]]); `--candidate-inventory` is the caller-supplied inventory digest of the
  * candidate tree, or a label when no digest exists (recorded with its kind, never as a digest).
  */
object ExportCoreLinks:
  final class ExportFailed(message: String) extends RuntimeException(message)

  val ReportSchema = "er-upstream-projection-report-v1"
  val ReportFile = "projection-report.json"
  val WorkLinkDataset = "work-link"
  val MembershipDataset = "source-ref-membership"
  def part(dataset: String): String = s"$dataset/part-00000.jsonl"

  private val ord = CodePointOrder.ordering
  private val Hex64 = "[0-9a-f]{64}"

  final case class Args(
      researcherRun: Path,
      workRun: Path,
      pinned: Path,
      out: Path,
      codeRevision: String,
      treeState: String,
      candidateInventory: String,
      runId: Option[RunId],
      createdAt: Option[String]
  )

  private val Known = Set(
    "--researcher-run",
    "--work-run",
    "--pinned-sha256",
    "--out",
    "--code-revision",
    "--tree-state",
    "--candidate-inventory",
    "--run-id",
    "--created-at"
  )

  val Usage: String =
    "usage: ExportCoreLinks --researcher-run DIR --work-run DIR --pinned-sha256 FILE --out DIR " +
      "--code-revision SHA --tree-state clean|dirty|unknown --candidate-inventory SHA256|LABEL " +
      "[--run-id ID] [--created-at INSTANT] (all paths absolute)"

  def inventoryKind(v: String): Option[String] =
    if v.matches(Hex64) then Some("sha256")
    else if Provenance.isLabel(v) then Some("label")
    else None

  def parseArgs(args: Vector[String]): Either[Vector[String], Args] =
    def loop(
        rest: List[String],
        opts: Map[String, String]
    ): Either[Vector[String], Map[String, String]] =
      rest match
        case Nil                        => Right(opts)
        case k :: v :: tail if Known(k) =>
          if opts.contains(k) then Left(Vector(s"$k given twice")) else loop(tail, opts + (k -> v))
        case k :: Nil if Known(k) => Left(Vector(s"$k needs a value"))
        case x :: _               => Left(Vector(s"unexpected argument '$x'"))
    loop(args.toList, Map.empty).left.map(_ :+ Usage).flatMap { o =>
      val required = Vector(
        "--researcher-run",
        "--work-run",
        "--pinned-sha256",
        "--out",
        "--code-revision",
        "--tree-state",
        "--candidate-inventory"
      )
      val paths = Vector("--researcher-run", "--work-run", "--pinned-sha256", "--out")
      val runId = o.get("--run-id").map(RunId.parse)
      val errs = required.filterNot(o.contains).map(k => s"$k is required") ++ paths.flatMap(k =>
        o.get(k).filterNot(v => Paths.get(v).isAbsolute).map(v => s"$k '$v' is not absolute")
      ) ++ Vector(
        o.get("--code-revision")
          .filterNot(_.matches("[0-9a-f]{40}"))
          .map(_ => "--code-revision must be a 40-hex git SHA"),
        o.get("--tree-state")
          .filterNot(CodeIdentity.TreeStates)
          .map(_ => "--tree-state must be clean, dirty or unknown"),
        o.get("--candidate-inventory")
          .filter(inventoryKind(_).isEmpty)
          .map(_ => "--candidate-inventory must be a 64-hex SHA-256 or a label"),
        runId.collect { case Left(e) => e },
        o.get("--created-at")
          .filter(t => Try(Instant.parse(t)).isFailure)
          .map(_ => "--created-at is not an ISO-8601 instant")
      ).flatten
      if errs.nonEmpty then Left(errs :+ Usage)
      else
        Right(
          Args(
            Paths.get(o("--researcher-run")).normalize,
            Paths.get(o("--work-run")).normalize,
            Paths.get(o("--pinned-sha256")).normalize,
            Paths.get(o("--out")).normalize,
            o("--code-revision"),
            o("--tree-state"),
            o("--candidate-inventory"),
            runId.flatMap(_.toOption),
            o.get("--created-at")
          )
        )
    }

  /** The two ER runs belong together: different runs, the same input runs, input set and code
    * revision.
    */
  def mixedRunFindings(r: ErRun, w: ErRun): Vector[String] =
    Vector(
      Option.when(r.runId == w.runId)(s"the researcher and work runs are the same run ${r.runId}"),
      Option.when(
        r.manifest.parentRunIds.map(_.value).sorted != w.manifest.parentRunIds.map(_.value).sorted
      )("mixed runs: the researcher and work runs read different input runs"),
      Option.when(
        r.manifest.parameters.get("er.inputSetDigest").isEmpty ||
          r.manifest.parameters.get("er.inputSetDigest") !=
          w.manifest.parameters.get("er.inputSetDigest")
      )("mixed runs: the researcher and work runs have different er.inputSetDigest"),
      Option.when(r.manifest.codeRevision != w.manifest.codeRevision)(
        "mixed runs: the researcher and work runs name different code revisions"
      )
    ).flatten

  private def lines[T](xs: Vector[T])(using RecordCodec[T]): Either[Vector[String], String] =
    val enc = xs.map(Wire.encode(_))
    val errs = enc.collect { case Left(fs) => fs.map(_.toString) }.flatten
    if errs.nonEmpty then Left(errs) else Right(enc.collect { case Right(l) => l + "\n" }.mkString)

  /** The full projection in memory: verification, rows, counts, manifest and report (no writes).
    */
  def project(
      a: Args,
      code: CodeIdentity
  ): Either[Vector[String], (Vector[(String, Array[Byte])], ProjectionReport, RunManifest)] =
    val root = Option(a.researcherRun.getParent)
    for
      _ <- Either.cond(!Files.exists(a.out), (), Vector(s"${a.out} exists; the output must be new"))
      _ <- Either.cond(
        root.nonEmpty && root == Option(a.workRun.getParent),
        (),
        Vector("the researcher and work run directories must share one parent directory")
      )
      _ <- Either.cond(
        code.codeRevision == a.codeRevision && code.treeState == a.treeState,
        (),
        Vector("the code identity does not name the given code revision and tree state")
      )
      pinned <- PinnedChecksums.load(a.pinned, root.get)
      r <- ErRunReader.read(a.researcherRun, CandidateEntityKind.RESEARCHER, pinned)
      w <- ErRunReader.read(a.workRun, CandidateEntityKind.WORK, pinned)
      _ <- mixedRunFindings(r, w) match
        case Vector() => Right(())
        case errs     => Left(errs)
      runId = a.runId.getOrElse(RunId.fresh())
      _ <- Either.cond(
        runId.value != r.runId && runId.value != w.runId,
        (),
        Vector("the projection run ID must differ from the ER runs")
      )
      createdAt = a.createdAt.getOrElse(Instant.now().truncatedTo(ChronoUnit.MILLIS).toString)
      wl <- Projection.works(w, runId)
      sm <- Projection.researchers(r, runId)
      out <- assemble(a, code, pinned, r, w, runId, createdAt, wl, sm)
    yield out

  /** Builds the output files, report and manifest from verified runs and projected rows. Package
    * visible for the reader-equivalence test (ErRunReaderStreamingSuite); no other caller.
    */
  private[upstream] def assemble(
      a: Args,
      code: CodeIdentity,
      pinned: PinnedChecksums,
      r: ErRun,
      w: ErRun,
      runId: RunId,
      createdAt: String,
      wl: Projected[WorkLink],
      sm: Projected[SourceRefMembership]
  ): Either[Vector[String], (Vector[(String, Array[Byte])], ProjectionReport, RunManifest)] =
    val parents = Vector(r.manifest.runId, w.manifest.runId).sortBy(_.value)(using ord)
    val countProv = Provenance(
      sourceType = SourceType.SCHOLARCHAIN,
      inputRunIds = parents,
      step = Projection.Step,
      stepVersion = Projection.StepVersion,
      runId = runId
    )
    val perDataset = Vector(
      UpstreamDataset.WORK_LINK -> wl.outcomes,
      UpstreamDataset.SOURCE_REF_MEMBERSHIP -> sm.outcomes
    )
    val stageCounts = perDataset.flatMap((ds, os) =>
      os.map((o, n) => StageCount(Projection.Step, o.counter(ds), None, n, countProv))
    )
    val countErrs = stageCounts.flatMap(c => StageCount.validate(c).map(f => s"${c.counter}: $f"))
    val dupCounters = stageCounts.map(_.counter).diff(stageCounts.map(_.counter).distinct)
    val inputs = (r.files ++ w.files).map(f =>
      DatasetInput(SourceType.SCHOLARCHAIN, f.runId, s"sha256:${f.sha256}", s"${f.runId}/${f.path}")
    )
    val kind = inventoryKind(a.candidateInventory).getOrElse("invalid")
    val manifest = RunManifest(
      runId = runId,
      parentRunIds = parents,
      step = Projection.Step,
      stepVersion = Projection.StepVersion,
      codeRevision = a.codeRevision,
      configVersion = 1,
      configHash = "sha256:" + Hashing.sha256Hex(Projection.Rules.mkString("\n").getBytes(UTF_8)),
      inputs = inputs,
      parameters = Map(
        "projection.researcherErRunId" -> r.runId,
        "projection.workErRunId" -> w.runId,
        "projection.researcherPolicyVersion" -> r.policyVersion,
        "projection.workPolicyVersion" -> w.policyVersion,
        "projection.researcherErManifestSha256" -> r.manifestSha256,
        "projection.workErManifestSha256" -> w.manifestSha256,
        "projection.researcherErReportSha256" -> r.reportSha256,
        "projection.workErReportSha256" -> w.reportSha256,
        "projection.erCodeRevision" -> w.manifest.codeRevision,
        "projection.pinnedChecksumsSha256" -> pinned.fileSha256,
        "projection.treeState" -> a.treeState,
        "projection.treeStateSource" -> ErVersions.TreeStateSource,
        "projection.candidateInventory" -> a.candidateInventory,
        "projection.candidateInventoryKind" -> kind,
        "projection.codeDigestMethod" -> CodeIdentity.MethodId,
        "projection.codeDigest" -> code.moduleCodeDigest,
        "projection.coreCodeDigest" -> code.coreCodeDigest,
        "projection.libraryDigest" -> code.libraryDigest,
        "projection.configResourceDigest" -> code.configResourceDigest,
        "projection.jvmArgumentsDigest" -> code.jvmArgumentsDigest,
        "projection.jdk" -> CodeIdentity.jdkDescription,
        s"projection.rows.$WorkLinkDataset" -> wl.rows.size.toString,
        s"projection.rows.$MembershipDataset" -> sm.rows.size.toString
      ) ++ stageCounts.map(c => s"count.${c.counter}" -> c.value.toString),
      outputSchemaVersions = UpstreamSchemas.ErProjectionOutputSchemaVersions.map(_.value),
      createdAt = createdAt
    )
    val enc = for
      _ <- Either.cond(countErrs.isEmpty && dupCounters.isEmpty, (), countErrs ++ dupCounters)
      links <- lines(wl.rows)
      members <- lines(sm.rows)
      man <- Wire.encode(manifest).left.map(_.map(f => s"run manifest: $f"))
    yield (links, members, man)
    enc.map { (links, members, man) =>
      val data = Vector(
        RunOutputs.ManifestFile -> ((man + "\n").getBytes(UTF_8), 1),
        part(WorkLinkDataset) -> (links.getBytes(UTF_8), wl.rows.size),
        part(MembershipDataset) -> (members.getBytes(UTF_8), sm.rows.size)
      )
      val outputs = data.map { case (n, (b, c)) => OutputFile(n, Hashing.sha256Hex(b), c) }
      val report = ProjectionReport(
        schemaVersion = ReportSchema,
        runId = runId.value,
        createdAt = createdAt,
        erRuns = Vector(r, w).map(x =>
          ErRunRef(
            x.kind,
            x.runId,
            x.policyVersion,
            x.manifest.codeRevision,
            x.manifestSha256,
            x.reportSha256
          )
        ),
        pinnedChecksumsSha256 = pinned.fileSha256,
        inputFiles = r.files ++ w.files,
        stageCounts = stageCounts,
        diagnostics = wl.diagnostics ++ sm.diagnostics,
        outputs = outputs,
        code = code,
        candidateInventory = a.candidateInventory,
        candidateInventoryKind = kind,
        notes = Vector(
          "projection of existing ER outputs only: no ER rerun, no decision, clustering, policy, " +
            "threshold, feature or blocking change; no held-out evaluation",
          "rows come only from actual cluster membership with the decision that applied them " +
            "(joinedBy); an ACCEPTED pair decision never creates or moves a row",
          "stageCounts: one UpstreamRefOutcome count per dataset and category, zeros included; " +
            "diagnostics are module-private detail and the decision-level view, measured on " +
            "these ER outputs (not a target and not the consumers' decision-link outcome)",
          s"code ${a.codeRevision} tree ${a.treeState} (${ErVersions.TreeStateSource}); " +
            s"candidate inventory ${a.candidateInventory} ($kind); module " +
            s"${code.moduleCodeDigest} core ${code.coreCodeDigest} " +
            s"(${CodeIdentity.MethodId.takeWhile(_ != ':')})",
          "this report is module-private and not a declared output schema; the manifest declares " +
            "exactly UpstreamSchemas.ErProjectionOutputSchemaVersions and repeats every count"
        )
      )
      val reportBytes = (ScholarJson.write(report, indent = 2) + "\n").getBytes(UTF_8)
      (data.map { case (n, (b, _)) => n -> b } :+ (ReportFile -> reportBytes), report, manifest)
    }

  def run(args: Vector[String]): Either[Vector[String], (ProjectionReport, Vector[Path])] =
    for
      a <- parseArgs(args)
      code <- CodeIdentity.current(a.codeRevision, a.treeState)
      res <- project(a, code)
      (files, report, _) = res
      _ <- Either.cond(!Files.exists(a.out), (), Vector(s"${a.out} exists; the output must be new"))
      paths <- BuildReviewQueue.writeFiles(a.out, files).left.map(Vector(_))
    yield (report, paths)

  def main(args: Array[String]): Unit =
    run(args.toVector) match
      case Left(errors) =>
        errors.foreach(e => Console.err.println(s"REJECTED: $e"))
        throw ExportFailed(s"projection not written: ${errors.size} finding(s)")
      case Right((report, paths)) =>
        println(s"projection run ${report.runId} created ${report.createdAt}")
        report.erRuns.foreach(e =>
          println(s"er run ${e.entityKind} ${e.runId} policy ${e.policyVersion}")
        )
        report.stageCounts.foreach(c => println(s"count ${c.counter}: ${c.value}"))
        report.diagnostics.foreach(c => println(s"diagnostic ${c.key.mkString(" ")}: ${c.count}"))
        report.outputs.foreach(o =>
          println(s"output ${o.name} records=${o.records} sha256=${o.sha256}")
        )
        paths.foreach(p => println(s"wrote $p"))
        println(s"code module ${report.code.moduleCodeDigest} core ${report.code.coreCodeDigest}")
