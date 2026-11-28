package scholarchain.entityresolution.upstream

import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.control.NonFatal

import scholarchain.core.blocking.CandidateEntityKind
import scholarchain.core.id.{CodePointOrder, Hashing}
import scholarchain.core.json.{ScholarJson, Wire}
import scholarchain.core.model.{CanonicalResearcher, MatchDecision}
import scholarchain.core.provenance.{Provenance, RunManifest}
import scholarchain.core.schema.SchemaVersion
import scholarchain.entityresolution.io.RunInputs
import scholarchain.entityresolution.resolve.{ClusterViolation, ErVersions, ResearcherClusterMember}
import scholarchain.entityresolution.resolve.{RunOutputs, WorkCluster}

/** What the pre-HA30 reader returned: every decision as a full record. */
final case class LegacyRun(
    kind: CandidateEntityKind,
    dir: Path,
    manifest: RunManifest,
    manifestSha256: String,
    reportSha256: String,
    policyVersion: String,
    files: Vector[ReadFile],
    decisions: Vector[MatchDecision],
    violations: Vector[ClusterViolation],
    workClusters: Vector[WorkCluster] = Vector.empty,
    canonical: Vector[CanonicalResearcher] = Vector.empty,
    members: Vector[ResearcherClusterMember] = Vector.empty
):
  /** The run as the projection saw it before HA30: every decision available by its ID. */
  def asErRun: ErRun =
    ErRun(
      kind,
      dir,
      manifest,
      manifestSha256,
      reportSha256,
      policyVersion,
      files,
      decisions.map(DecisionFacts.of),
      violations,
      workClusters,
      canonical,
      members,
      decisions.map(d => d.decisionId.value -> d).toMap
    )

/** TEST REFERENCE ONLY: the ER-input reading of `ErRunReader.read` as it was before HA30
  * (checkpoint 062e0022), copied unchanged except for the result type: each dataset file is read
  * whole (`Files.readAllBytes`), hashed, split into a Vector of lines and then decoded. It shows
  * that the streaming reader returns the same run, the same findings in the same order and the same
  * projection output bytes.
  */
object LegacyErRunReader:
  private val ord = CodePointOrder.ordering

  private def schemasOf(kind: CandidateEntityKind): Vector[String] =
    Vector(SchemaVersion.MatchDecision.value, ClusterViolation.Schema) ++ (kind match
      case CandidateEntityKind.WORK       => Vector(WorkCluster.Schema)
      case CandidateEntityKind.RESEARCHER =>
        Vector(SchemaVersion.CanonicalResearcher.value, ResearcherClusterMember.Schema))

  private final case class Listed(name: String, sha256: String, records: Long)

  private def readBytes(p: Path): Either[String, Array[Byte]] =
    try
      if !Files.isRegularFile(p) then Left(s"$p: missing")
      else Right(Files.readAllBytes(p))
    catch case NonFatal(e) => Left(s"$p: cannot read (${e.getClass.getSimpleName})")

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

  def read(
      dir: Path,
      kind: CandidateEntityKind,
      pinned: PinnedChecksums
  ): Either[Vector[String], LegacyRun] =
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
      val files = Vector.newBuilder[ReadFile]
      files += ReadFile(runId, RunOutputs.ReportFile, reportSha, 1)
      files += ReadFile(runId, RunOutputs.ManifestFile, manifestSha, 1)
      val errors = Vector.newBuilder[String]

      def dataset(name: String): Vector[(String, Int, String)] =
        val dsDir = root.resolve(name)
        val entries = listed.filter(_.name.startsWith(name + "/"))
        val onDisk =
          if !Files.isDirectory(dsDir) then
            errors += s"$dsDir: dataset directory missing"
            Vector.empty
          else
            val s = Files.list(dsDir)
            try s.iterator().asScala.map(p => s"$name/${p.getFileName}").toVector
            finally s.close()
        if entries.isEmpty then errors += s"$root: the run report lists no file of $name"
        val extra = onDisk.filterNot(n => entries.exists(_.name == n)).sorted(using ord)
        if extra.nonEmpty then errors += s"$dsDir: unlisted files ${extra.mkString(", ")}"
        entries.sortBy(_.name)(using ord).flatMap { e =>
          val p = root.resolve(e.name).normalize
          val res = for
            bytes <- readBytes(p)
            sha = Hashing.sha256Hex(bytes)
            _ <- Either.cond(sha == e.sha256, (), s"$p: SHA-256 differs from the run report")
            _ <- pinned.check(p, sha)
            ls <- jsonLines(p, bytes)
            _ <- Either.cond(
              ls.size.toLong == e.records,
              (),
              s"$p: ${ls.size} lines, the run report says ${e.records}"
            )
          yield (sha, ls)
          res match
            case Left(err) =>
              errors += err
              Vector.empty
            case Right((sha, ls)) =>
              files += ReadFile(runId, e.name, sha, ls.size)
              ls.zipWithIndex.map((l, i) => (s"${e.name}:${i + 1}", i, l))
        }

      def decodeAll[T](name: String)(f: String => Either[String, T]): Vector[T] =
        dataset(name).flatMap { (at, _, line) =>
          f(line) match
            case Left(err) =>
              errors += s"$runId $at: $err"
              None
            case Right(v) => Some(v)
        }

      def codec[T](line: String)(using scholarchain.core.json.RecordCodec[T]) =
        Wire.decode[T](line).left.map(_.map(_.toString).mkString("; "))
      def module[T](line: String)(using ScholarJson.ReadWriter[T]) =
        Try(ScholarJson.read[T](line)).toEither.left.map(e => s"unreadable (${e.getMessage})")

      def belongs(at: String, rowRun: String, provRun: String, rowPolicy: String): Unit =
        if rowRun != runId || provRun != runId then errors += s"$runId $at: row of another run"
        if rowPolicy != policy then errors += s"$runId $at: policy $rowPolicy is not $policy"

      val decisions = decodeAll("match-decision")(codec[MatchDecision])
      decisions.foreach(d =>
        belongs(
          s"decision ${d.decisionId.value}",
          d.runId.value,
          d.provenance.runId.value,
          d.policyVersion
        )
      )
      val dupDecisions = decisions.groupBy(_.decisionId.value).collect {
        case (k, xs) if xs.size > 1 => k
      }
      dupDecisions.toVector.sorted(using ord).foreach(k => errors += s"$runId: duplicate $k")
      val violations = decodeAll("cluster-violation")(module[ClusterViolation])
      violations.foreach { v =>
        belongs(s"violation ${v.violationId}", v.runId, v.provenance.runId.value, v.policyVersion)
        if v.schemaVersion != ClusterViolation.Schema then
          errors += s"$runId violation ${v.violationId}: schema ${v.schemaVersion}"
        if v.entityKind != kind then
          errors += s"$runId violation ${v.violationId}: entity kind ${v.entityKind}"
      }
      val run = kind match
        case CandidateEntityKind.WORK =>
          val wcs = decodeAll("work-cluster")(module[WorkCluster])
          wcs.foreach { w =>
            belongs(s"work cluster ${w.workId}", w.runId, w.provenance.runId.value, w.policyVersion)
            if w.schemaVersion != WorkCluster.Schema then
              errors += s"$runId work cluster ${w.workId}: schema ${w.schemaVersion}"
          }
          LegacyRun(
            kind,
            root,
            manifest,
            manifestSha,
            reportSha,
            policy,
            Vector.empty,
            decisions,
            violations,
            workClusters = wcs
          )
        case CandidateEntityKind.RESEARCHER =>
          val canonical = decodeAll("canonical-researcher")(codec[CanonicalResearcher])
          canonical.foreach { c =>
            val at = s"canonical researcher ${c.researcherId.value}"
            belongs(at, runId, c.provenance.runId.value, c.policyVersion)
          }
          val members = decodeAll("researcher-cluster-member")(module[ResearcherClusterMember])
          members.foreach { m =>
            belongs(s"member ${m.ref}", m.runId, m.provenance.runId.value, m.policyVersion)
            if m.schemaVersion != ResearcherClusterMember.Schema then
              errors += s"$runId member ${m.ref}: schema ${m.schemaVersion}"
          }
          LegacyRun(
            kind,
            root,
            manifest,
            manifestSha,
            reportSha,
            policy,
            Vector.empty,
            decisions,
            violations,
            canonical = canonical,
            members = members
          )
      val errs = errors.result()
      if errs.nonEmpty then Left(errs) else Right(run.copy(files = files.result()))
    }
