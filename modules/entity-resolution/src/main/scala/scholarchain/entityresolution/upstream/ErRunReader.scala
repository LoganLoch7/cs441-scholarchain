package scholarchain.entityresolution.upstream

import java.nio.file.{Files, Path}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.control.NonFatal

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.enums.MatchOutcome
import scholarchain.core.id.{CodePointOrder, Hashing, MatchDecisionId, StableRef}
import scholarchain.core.json.{ScholarJson, Wire}
import scholarchain.core.model.{CanonicalResearcher, MatchDecision}
import scholarchain.core.provenance.{Provenance, RunManifest}
import scholarchain.core.schema.SchemaVersion
import scholarchain.entityresolution.io.RunInputs
import scholarchain.entityresolution.resolve.{ClusterViolation, ErVersions, ResearcherClusterMember}
import scholarchain.entityresolution.resolve.{RunOutputs, WorkCluster}

/** One file of an ER run that the projection read: path relative to the run directory, SHA-256 of
  * its exact bytes and its number of JSON lines (1 for the manifest and the report).
  */
final case class ReadFile(runId: String, path: String, sha256: String, records: Int)

object ReadFile:
  given ScholarJson.ReadWriter[ReadFile] = ScholarJson.macroRW

/** The externally pinned SHA-256 values of the ER run files (`sha256sum` format, `<64 hex>  <path>`
  * per line; paths relative to `root`). Every file the projection reads must be listed with the
  * same digest; this anchors the run report, which otherwise attests its own outputs.
  */
final case class PinnedChecksums(
    root: Path,
    file: Path,
    fileSha256: String,
    entries: Map[Path, String]
):
  def check(p: Path, sha256: String): Either[String, Unit] =
    entries.get(p.toAbsolutePath.normalize) match
      case None                   => Left(s"$p is not listed in the pinned checksums $file")
      case Some(s) if s != sha256 => Left(s"$p: SHA-256 $sha256 differs from the pinned value $s")
      case Some(_)                => Right(())

object PinnedChecksums:
  private val Line = "([0-9a-f]{64})  (.+)".r

  /** Reads a pinned checksum file; `root` is the directory its relative paths are resolved against.
    * Malformed lines, absolute or escaping paths and duplicate paths are refused.
    */
  def load(file: Path, root: Path): Either[Vector[String], PinnedChecksums] =
    val absRoot = root.toAbsolutePath.normalize
    Try(Files.readAllBytes(file)).toEither.left
      .map(e => Vector(s"$file: cannot read (${e.getClass.getSimpleName})"))
      .flatMap { bytes =>
        RunInputs
          .utf8(bytes)
          .flatMap(RunInputs.lines)
          .left
          .map(e => Vector(s"$file: $e"))
          .flatMap { ls =>
            val parsed = ls.zipWithIndex.map { (l, i) =>
              l match
                case Line(sha, rel) if !rel.startsWith("/") =>
                  val p = absRoot.resolve(rel).normalize
                  if p.startsWith(absRoot) then Right(p -> sha)
                  else Left(s"$file:${i + 1}: path escapes $absRoot")
                case _ => Left(s"$file:${i + 1}: not '<64 hex>  <relative path>'")
            }
            val errs = parsed.collect { case Left(e) => e }
            val ok = parsed.collect { case Right(x) => x }
            val dups = ok.groupBy(_._1).collect { case (p, xs) if xs.size > 1 => p.toString }
            if errs.nonEmpty then Left(errs)
            else if dups.nonEmpty then
              Left(dups.toVector.sorted.map(p => s"$file: $p is listed more than once"))
            else Right(PinnedChecksums(absRoot, file, Hashing.sha256Hex(bytes), ok.toMap))
          }
      }

/** The fields of a verified match decision that the projection uses for EVERY decision of a run:
  * the outcome analysis (components of the applied decisions, violation lookup, endpoint checks,
  * classification) needs only the ID, the two endpoints and the outcome. The full decision is kept
  * only where a row is built from it ([[ErRun.joined]]).
  */
final case class DecisionFacts(
    decisionId: MatchDecisionId,
    sourceId: StableRef,
    targetId: StableRef,
    decision: MatchOutcome
)

object DecisionFacts:
  def of(d: MatchDecision): DecisionFacts =
    DecisionFacts(d.decisionId, d.sourceId, d.targetId, d.decision)

/** The verified outputs of one ER run that the projection needs.
  *
  * `decisions` holds the [[DecisionFacts]] of every decision of the run, in file order; every
  * decision was decoded and validated in full by the reader. `joined` holds the full, validated
  * decision for every decision ID that a cluster row of the run names as `joinedBy` (work-cluster
  * members, researcher-cluster-member rows), keyed by decision ID; the projection builds its rows
  * from these (path and scheme rules, confidence, core `checkDecision` / `checkJoinedBy`).
  */
final case class ErRun(
    kind: CandidateEntityKind,
    dir: Path,
    manifest: RunManifest,
    manifestSha256: String,
    reportSha256: String,
    policyVersion: String,
    files: Vector[ReadFile],
    decisions: Vector[DecisionFacts],
    violations: Vector[ClusterViolation],
    workClusters: Vector[WorkCluster] = Vector.empty,
    canonical: Vector[CanonicalResearcher] = Vector.empty,
    members: Vector[ResearcherClusterMember] = Vector.empty,
    joined: Map[String, MatchDecision] = Map.empty
):
  def runId: String = manifest.runId.value

/** Reads one ER run directory (`RunResolution` output) fail closed, BEFORE any projection:
  *   - the run report and the manifest are pinned ([[PinnedChecksums]]); the manifest's SHA-256
  *     equals the report's output entry; the manifest decodes through the core codec;
  *   - the run is the expected kind (`er.entityKind`, report `entityKind`), step
  *     `entity-resolution.resolve`, with a policy version, and names the same run as the report;
  *   - every dataset read is exactly the files the report lists for it (no missing or extra file),
  *     each with the listed and the pinned SHA-256 and the listed number of lines;
  *   - every row belongs to the run and its policy (run ID, provenance run ID, policy version,
  *     schema version); decision IDs are unique.
  *
  * Dataset files are streamed ([[JsonLinesScan]], HA30): each file is read once through a bounded
  * buffer while its SHA-256 and line count are computed and each line is strictly decoded and
  * checked. What a file yields (records, decode and row findings) is kept only when the whole file
  * passed (digest vs report and pinned list, UTF-8, line structure, line count), exactly as when
  * the file was first read whole. Datasets are read cluster rows first (to know the `joinedBy`
  * decisions), but files and findings are reported in the fixed dataset order below.
  */
object ErRunReader:
  private val ord = CodePointOrder.ordering

  def datasetsOf(kind: CandidateEntityKind): Vector[String] = kind match
    case CandidateEntityKind.WORK =>
      Vector("match-decision", "cluster-violation", "work-cluster")
    case CandidateEntityKind.RESEARCHER =>
      Vector(
        "match-decision",
        "cluster-violation",
        "canonical-researcher",
        "researcher-cluster-member"
      )

  private def schemasOf(kind: CandidateEntityKind): Vector[String] =
    Vector(SchemaVersion.MatchDecision.value, ClusterViolation.Schema) ++ (kind match
      case CandidateEntityKind.WORK       => Vector(WorkCluster.Schema)
      case CandidateEntityKind.RESEARCHER =>
        Vector(SchemaVersion.CanonicalResearcher.value, ResearcherClusterMember.Schema))

  private final case class Listed(name: String, sha256: String, records: Long)

  /** The files read and the findings of one dataset, in reading order. Kept per dataset so that the
    * reading order of the datasets does not change the reported order: file findings, then decode
    * findings, then row findings.
    */
  private final class Part:
    val fileErrors: mutable.Builder[String, Vector[String]] = Vector.newBuilder[String]
    val decodeErrors: mutable.Builder[String, Vector[String]] = Vector.newBuilder[String]
    val rowErrors: mutable.Builder[String, Vector[String]] = Vector.newBuilder[String]
    val files: mutable.Builder[ReadFile, Vector[ReadFile]] = Vector.newBuilder[ReadFile]
    def errors: Vector[String] =
      fileErrors.result() ++ decodeErrors.result() ++ rowErrors.result()

  private def readBytes(p: Path): Either[String, Array[Byte]] =
    try
      if !Files.isRegularFile(p) then Left(s"$p: missing")
      else Right(Files.readAllBytes(p))
    catch case NonFatal(e) => Left(s"$p: cannot read (${e.getClass.getSimpleName})")

  /** Streams one dataset file; the same `missing` / `cannot read` findings as [[readBytes]]. An
    * exception of `onLine` is rethrown unchanged (it is not a read failure).
    */
  private def scanFile(p: Path)(onLine: (Long, String) => Unit): Either[String, ScannedFile] =
    def cannotRead(e: Throwable) = s"$p: cannot read (${e.getClass.getSimpleName})"
    Try(Files.isRegularFile(p)).toEither.left.map(cannotRead).flatMap { regular =>
      if !regular then Left(s"$p: missing")
      else JsonLinesScan.scan(p)(onLine).left.map(cannotRead)
    }

  private def str(o: ujson.Obj, k: String): Either[String, String] = o.value.get(k) match
    case Some(ujson.Str(s)) => Right(s)
    case _                  => Left(s"run report: '$k' must be a string")

  private def parseReport(text: String): Either[String, (String, String, Vector[Listed])] =
    try
      ujson.read(text) match
        case o: ujson.Obj =>
          for
            schema <- str(o, "schemaVersion")
            _ <- Either.cond(schema == ErVersions.RunReport, (), s"run report schema '$schema'")
            runId <- str(o, "runId")
            kind <- str(o, "entityKind")
            outs <- o.value.get("outputs") match
              case Some(ujson.Arr(items)) =>
                items.toVector.foldLeft[Either[String, Vector[Listed]]](Right(Vector.empty)) {
                  (acc, item) =>
                    acc.flatMap { done =>
                      item match
                        case e: ujson.Obj =>
                          for
                            n <- str(e, "name")
                            s <- str(e, "sha256")
                            r <- e.value.get("records") match
                              case Some(ujson.Num(d)) if d >= 0 && d == math.floor(d) =>
                                Right(d.toLong)
                              case _ => Left(s"run report output $n: bad 'records'")
                          yield done :+ Listed(n, s, r)
                        case _ => Left("run report: an output is not an object")
                    }
                }
              case _ => Left("run report: 'outputs' must be an array")
          yield (runId, kind, outs)
        case _ => Left("run report: not an object")
    catch case NonFatal(e) => Left(s"run report: unparseable (${e.getClass.getSimpleName})")

  private def jsonLines(p: Path, bytes: Array[Byte]): Either[String, Vector[String]] =
    RunInputs.utf8(bytes).flatMap(RunInputs.lines).left.map(e => s"$p: $e")

  /** Reads and verifies `dir` as an ER run of `kind`. */
  def read(
      dir: Path,
      kind: CandidateEntityKind,
      pinned: PinnedChecksums
  ): Either[Vector[String], ErRun] =
    val root = dir.toAbsolutePath.normalize
    val reportPath = root.resolve(RunOutputs.ReportFile)
    val manifestPath = root.resolve(RunOutputs.ManifestFile)
    val head = for
      reportBytes <- readBytes(reportPath)
      reportSha = Hashing.sha256Hex(reportBytes)
      _ <- pinned.check(reportPath, reportSha)
      reportText <- RunInputs.utf8(reportBytes).left.map(e => s"$reportPath: $e")
      report <- parseReport(reportText).left.map(e => s"$reportPath: $e")
      (reportRun, reportKind, listed) = report
      names = listed.map(_.name)
      _ <- Either.cond(names.distinct.size == names.size, (), s"$reportPath: duplicate outputs")
      manifestBytes <- readBytes(manifestPath)
      manifestSha = Hashing.sha256Hex(manifestBytes)
      _ <- pinned.check(manifestPath, manifestSha)
      _ <- listed.find(_.name == RunOutputs.ManifestFile) match
        case Some(l) if l.sha256 == manifestSha => Right(())
        case Some(_) => Left(s"$manifestPath: SHA-256 differs from the run report")
        case None    => Left(s"$reportPath: the manifest is not listed")
      manifestLines <- jsonLines(manifestPath, manifestBytes)
      manifestLine <- manifestLines match
        case Vector(one) => Right(one)
        case _           => Left(s"$manifestPath: must hold exactly one JSON line")
      manifest <- Wire
        .decode[RunManifest](manifestLine)
        .left
        .map(fs => s"$manifestPath: ${fs.map(_.toString).mkString("; ")}")
      _ <- Either.cond(
        manifest.runId.value == reportRun,
        (),
        s"$root: report runId $reportRun != manifest runId ${manifest.runId.value}"
      )
      _ <- Either.cond(
        manifest.step == ErVersions.RunStep,
        (),
        s"$root: step '${manifest.step}' is not ${ErVersions.RunStep}"
      )
      _ <- Either.cond(
        manifest.parameters.get("er.entityKind").contains(kind.toString) &&
          reportKind == kind.toString,
        (),
        s"$root: wrong kind: expected a $kind run, found manifest " +
          s"'${manifest.parameters.getOrElse("er.entityKind", "")}' report '$reportKind'"
      )
      policy <- manifest.parameters
        .get("er.policyVersion")
        .filter(Provenance.isLabel)
        .toRight(s"$root: manifest has no er.policyVersion label")
      missingSchemas = schemasOf(kind).filterNot(manifest.outputSchemaVersions.contains)
      _ <- Either.cond(
        missingSchemas.isEmpty,
        (),
        s"$root: manifest does not declare ${missingSchemas.mkString(", ")}"
      )
    yield (manifest, manifestSha, reportSha, policy, listed)
    head.left.map(Vector(_)).flatMap { (manifest, manifestSha, reportSha, policy, listed) =>
      val runId = manifest.runId.value

      /** Streams every listed file of dataset `name` into `part`. Each line is decoded (`decode`),
        * checked (`check`: row findings) and reduced to what is retained (`keep`); all of it is
        * committed only when the file passed every file check.
        */
      def stream[T, K](part: Part, name: String)(decode: String => Either[String, T])(
          check: T => Vector[String]
      )(keep: T => K): Vector[K] =
        val dsDir = root.resolve(name)
        val entries = listed.filter(_.name.startsWith(name + "/"))
        val onDisk =
          if !Files.isDirectory(dsDir) then
            part.fileErrors += s"$dsDir: dataset directory missing"
            Vector.empty
          else
            val s = Files.list(dsDir)
            try s.iterator().asScala.map(p => s"$name/${p.getFileName}").toVector
            finally s.close()
        if entries.isEmpty then part.fileErrors += s"$root: the run report lists no file of $name"
        val extra = onDisk.filterNot(n => entries.exists(_.name == n)).sorted(using ord)
        if extra.nonEmpty then part.fileErrors += s"$dsDir: unlisted files ${extra.mkString(", ")}"
        val kept = Vector.newBuilder[K]
        entries.sortBy(_.name)(using ord).foreach { e =>
          val p = root.resolve(e.name).normalize
          val fileKept = Vector.newBuilder[K]
          val fileDecodeErrors = Vector.newBuilder[String]
          val fileRowErrors = Vector.newBuilder[String]
          val res = scanFile(p) { (n, line) =>
            decode(line) match
              case Left(err) => fileDecodeErrors += s"$runId ${e.name}:$n: $err"
              case Right(v)  =>
                fileRowErrors ++= check(v)
                fileKept += keep(v)
          }.flatMap { s =>
            for
              _ <- Either.cond(s.sha256 == e.sha256, (), s"$p: SHA-256 differs from the run report")
              _ <- pinned.check(p, s.sha256)
              _ <- s.error.map(err => s"$p: $err").toLeft(())
              _ <- Either.cond(
                s.lines == e.records,
                (),
                s"$p: ${s.lines} lines, the run report says ${e.records}"
              )
            yield s
          }
          res match
            case Left(err) => part.fileErrors += err
            case Right(s)  =>
              part.files += ReadFile(runId, e.name, s.sha256, s.lines.toInt)
              part.decodeErrors ++= fileDecodeErrors.result()
              part.rowErrors ++= fileRowErrors.result()
              kept ++= fileKept.result()
        }
        kept.result()

      def codec[T](line: String)(using scholarchain.core.json.RecordCodec[T]) =
        Wire.decode[T](line).left.map(_.map(_.toString).mkString("; "))
      def module[T](line: String)(using ScholarJson.ReadWriter[T]) =
        Try(ScholarJson.read[T](line)).toEither.left.map(e => s"unreadable (${e.getMessage})")

      def belongs(at: String, rowRun: String, provRun: String, rowPolicy: String): Vector[String] =
        Vector(
          Option.when(rowRun != runId || provRun != runId)(s"$runId $at: row of another run"),
          Option.when(rowPolicy != policy)(s"$runId $at: policy $rowPolicy is not $policy")
        ).flatten

      // match decisions: every decision is decoded, validated and checked; its DecisionFacts are
      // kept, the full record only when a cluster row names it as joinedBy
      def decisions(part: Part, joinedBy: Set[String]) =
        val decided = stream(part, "match-decision")(codec[MatchDecision]) { d =>
          belongs(
            s"decision ${d.decisionId.value}",
            d.runId.value,
            d.provenance.runId.value,
            d.policyVersion
          )
        }(d => (DecisionFacts.of(d), Option.when(joinedBy(d.decisionId.value))(d)))
        val facts = decided.map(_._1)
        val seen = mutable.HashSet.empty[String]
        val dups = mutable.LinkedHashSet.empty[String]
        facts.foreach(f => if !seen.add(f.decisionId.value) then dups += f.decisionId.value)
        dups.toVector.sorted(using ord).foreach(k => part.rowErrors += s"$runId: duplicate $k")
        val joined = decided.iterator.flatMap(_._2).map(d => d.decisionId.value -> d).toMap
        (facts, joined)

      def violations(part: Part) =
        stream(part, "cluster-violation")(module[ClusterViolation]) { v =>
          val at = s"violation ${v.violationId}"
          belongs(at, v.runId, v.provenance.runId.value, v.policyVersion) ++
            Option.when(v.schemaVersion != ClusterViolation.Schema)(
              s"$runId violation ${v.violationId}: schema ${v.schemaVersion}"
            ) ++
            Option.when(v.entityKind != kind)(
              s"$runId violation ${v.violationId}: entity kind ${v.entityKind}"
            )
        }(v => v)

      val md = Part()
      val cv = Part()
      val run = kind match
        case CandidateEntityKind.WORK =>
          val wc = Part()
          val wcs = stream(wc, "work-cluster")(module[WorkCluster]) { w =>
            val at = s"work cluster ${w.workId}"
            belongs(at, w.runId, w.provenance.runId.value, w.policyVersion) ++
              Option.when(w.schemaVersion != WorkCluster.Schema)(
                s"$runId work cluster ${w.workId}: schema ${w.schemaVersion}"
              )
          }(w => w)
          val (facts, joined) = decisions(md, wcs.flatMap(_.members.flatMap(_.joinedBy)).toSet)
          val vs = violations(cv)
          val parts = Vector(md, cv, wc)
          val r = ErRun(
            kind,
            root,
            manifest,
            manifestSha,
            reportSha,
            policy,
            Vector.empty,
            facts,
            vs,
            workClusters = wcs,
            joined = joined
          )
          (r, parts)
        case CandidateEntityKind.RESEARCHER =>
          val cr = Part()
          val canonical = stream(cr, "canonical-researcher")(codec[CanonicalResearcher]) { c =>
            val at = s"canonical researcher ${c.researcherId.value}"
            belongs(at, runId, c.provenance.runId.value, c.policyVersion)
          }(c => c)
          val mb = Part()
          val memberRow: String => Either[String, ResearcherClusterMember] =
            module[ResearcherClusterMember]
          val members = stream(mb, "researcher-cluster-member")(memberRow) { m =>
            belongs(s"member ${m.ref}", m.runId, m.provenance.runId.value, m.policyVersion) ++
              Option.when(m.schemaVersion != ResearcherClusterMember.Schema)(
                s"$runId member ${m.ref}: schema ${m.schemaVersion}"
              )
          }(m => m)
          val (facts, joined) = decisions(md, members.flatMap(_.joinedBy).toSet)
          val vs = violations(cv)
          val parts = Vector(md, cv, cr, mb)
          val r = ErRun(
            kind,
            root,
            manifest,
            manifestSha,
            reportSha,
            policy,
            Vector.empty,
            facts,
            vs,
            canonical = canonical,
            members = members,
            joined = joined
          )
          (r, parts)
      val (result, parts) = run
      val errs = parts.flatMap(_.errors)
      if errs.nonEmpty then Left(errs)
      else
        val files = Vector(
          ReadFile(runId, RunOutputs.ReportFile, reportSha, 1),
          ReadFile(runId, RunOutputs.ManifestFile, manifestSha, 1)
        ) ++ parts.flatMap(_.files.result())
        Right(result.copy(files = files))
    }
