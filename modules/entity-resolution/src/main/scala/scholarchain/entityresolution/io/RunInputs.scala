package scholarchain.entityresolution.io

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import scholarchain.core.id.{CodePointOrder, Hashing, RunId}
import scholarchain.core.json.{RecordCodec, ScholarJson, Wire}
import scholarchain.core.provenance.{Provenance, RunManifest}

/** One input file that was read, with the SHA-256 of its exact bytes. `path` is relative to the run
  * directory, so the record never depends on where the run directory lives.
  */
final case class InputFile(runId: String, path: String, sha256: String, records: Long)

object InputFile:
  given ScholarJson.ReadWriter[InputFile] = ScholarJson.macroRW

/** Where one record came from: run, relative file path, file SHA-256 and 1-based line number. */
final case class Origin(runId: String, path: String, sha256: String, line: Long)

object Origin:
  given ScholarJson.ReadWriter[Origin] = ScholarJson.macroRW

/** A decoded and validated record with its origin. */
final case class Loaded[T](value: T, origin: Origin)

/** One entry of a Hadoop run's `_export/datasets.json` (hadoop-export-index-v1). */
final case class ExportEntry(
    job: String,
    dataset: String,
    schemaVersion: String,
    path: String,
    records: Long
)

/** A run directory: `run=<runId>/` with `_manifest/run-manifest.json` (core RunManifest),
  * `_export/datasets.json` and `jobs/<job>/<dataset>/part-*` JSON Lines files.
  */
final case class RunDir(
    root: Path,
    runId: RunId,
    manifest: RunManifest,
    manifestSha256: String,
    datasets: Vector[ExportEntry]
):
  def exports(job: String, dataset: String): Option[ExportEntry] =
    datasets.find(e => e.job == job && e.dataset == dataset)

/** Reading of run directories. Every failure is a message; nothing is skipped silently. */
object RunInputs:
  val ExportIndexVersion = "hadoop-export-index-v1"

  def sha256(bytes: Array[Byte]): String = Hashing.sha256Hex(bytes)

  /** Strict UTF-8 decoding: malformed input is an error, never replaced. */
  def utf8(bytes: Array[Byte]): Either[String, String] =
    try
      Right(
        StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString
      )
    catch case e: CharacterCodingException => Left(s"not valid UTF-8: ${e.getMessage}")

  /** The lines of a JSON Lines file: `\n` separated, an optional final newline, no empty line and
    * no carriage return.
    */
  def lines(text: String): Either[String, Vector[String]] =
    val body = if text.endsWith("\n") then text.dropRight(1) else text
    if body.isEmpty then Right(Vector.empty)
    else
      val ls = body.split("\n", -1).toVector
      ls.zipWithIndex.collectFirst {
        case (l, i) if l.isEmpty            => s"line ${i + 1} is empty"
        case (l, i) if l.indexOf('\r') >= 0 => s"line ${i + 1} contains a carriage return"
      } match
        case Some(err) => Left(err)
        case None      => Right(ls)

  private def readBytes(p: Path): Either[String, Array[Byte]] =
    try Right(Files.readAllBytes(p))
    catch case NonFatal(e) => Left(s"$p: cannot read (${e.getClass.getSimpleName})")

  private def str(o: ujson.Obj, key: String, at: String): Either[String, String] =
    o.value.get(key) match
      case Some(ujson.Str(s)) => Right(s)
      case _                  => Left(s"$at: '$key' must be a string")

  private def parseExports(text: String): Either[String, (String, Vector[ExportEntry])] =
    try
      ujson.read(text) match
        case o: ujson.Obj =>
          for
            version <- str(o, "schemaVersion", "datasets.json")
            _ <- Either.cond(version == ExportIndexVersion, (), s"unsupported '$version'")
            runId <- str(o, "runId", "datasets.json")
            entries <- o.value.get("datasets") match
              case Some(ujson.Arr(items)) =>
                items.toVector.zipWithIndex.foldLeft[Either[String, Vector[ExportEntry]]](
                  Right(Vector.empty)
                ) { case (acc, (item, i)) =>
                  acc.flatMap { done =>
                    val at = s"datasets.json datasets[$i]"
                    item match
                      case e: ujson.Obj =>
                        for
                          job <- str(e, "job", at)
                          ds <- str(e, "dataset", at)
                          sv <- str(e, "schemaVersion", at)
                          path <- str(e, "path", at)
                          n <- e.value.get("records") match
                            case Some(ujson.Num(d)) if d >= 0 && d == math.floor(d) =>
                              Right(d.toLong)
                            case _ => Left(s"$at: 'records' must be a non-negative integer")
                        yield done :+ ExportEntry(job, ds, sv, path, n)
                      case _ => Left(s"$at: not an object")
                  }
                }
              case _ => Left("datasets.json: 'datasets' must be an array")
          yield (runId, entries)
        case _ => Left("datasets.json: not an object")
    catch case NonFatal(e) => Left(s"datasets.json: unparseable (${e.getMessage})")

  /** Opens a run directory: decodes and validates the run manifest through the core codec, reads
    * the export index, and checks that both name the same run and that the directory is
    * `run=<runId>`.
    */
  def open(root: Path): Either[Vector[String], RunDir] =
    val manifestPath = root.resolve("_manifest").resolve("run-manifest.json")
    val result = for
      bytes <- readBytes(manifestPath)
      text <- utf8(bytes)
      ls <- lines(text)
      line <- ls match
        case Vector(one) => Right(one)
        case _           => Left(s"$manifestPath: must hold exactly one JSON line")
      manifest <- Wire
        .decode[RunManifest](line)
        .left
        .map(fs => s"$manifestPath: ${fs.map(_.toString).mkString("; ")}")
      exportBytes <- readBytes(root.resolve("_export").resolve("datasets.json"))
      exportText <- utf8(exportBytes)
      parsed <- parseExports(exportText)
      (exportRun, entries) = parsed
      _ <- Either.cond(
        exportRun == manifest.runId.value,
        (),
        s"$root: export index runId $exportRun != manifest runId ${manifest.runId.value}"
      )
      _ <- Either.cond(
        root.getFileName != null && root.getFileName.toString == s"run=${manifest.runId.value}",
        (),
        s"$root: directory name must be run=${manifest.runId.value}"
      )
      keys = entries.map(e => (e.job, e.dataset))
      _ <- Either.cond(keys.distinct.size == keys.size, (), s"$root: duplicate export entries")
    yield RunDir(root, manifest.runId, manifest, RunManifest.hash(manifest), entries)
    result.left.map(Vector(_))

/** Reads datasets of run directories through core codecs and remembers every file it read. Every
  * record is decoded and validated by `Wire.decode` (REJECT findings fail the read), must belong to
  * the run (`provenance.runId`), and the number of records must equal the export index count.
  */
final class DatasetReader:
  private val read = Vector.newBuilder[InputFile]

  /** Every file read so far, in reading order. */
  def files: Vector[InputFile] = read.result()

  private def partFiles(dir: Path): Either[String, Vector[Path]] =
    if !Files.isDirectory(dir) then Left(s"$dir: dataset directory missing")
    else
      val stream = Files.list(dir)
      try
        val all = stream.iterator().asScala.toVector
        val names = all.map(_.getFileName.toString)
        val unexpected =
          names.filterNot(n => n.startsWith("part-") || n.startsWith(".")).sorted
        if unexpected.nonEmpty then Left(s"$dir: unexpected files ${unexpected.mkString(", ")}")
        else
          Right(
            all
              .filter(p => p.getFileName.toString.startsWith("part-"))
              .sortBy(_.getFileName.toString)(using CodePointOrder.ordering)
          )
      finally stream.close()

  /** `share` (HA18) is applied to every decoded and validated record before it is kept; it must
    * return an EQUAL record ([[InputSharing]]: only repeated metadata strings become shared
    * instances). The default keeps every record as decoded.
    */
  def dataset[T](
      run: RunDir,
      job: String,
      dataset: String,
      provenanceOf: T => Provenance,
      share: T => T = (t: T) => t
  )(using
      codec: RecordCodec[T]
  ): Either[Vector[String], Vector[Loaded[T]]] =
    val at = s"${run.runId.value} $job/$dataset"
    run.exports(job, dataset) match
      case None => Left(Vector(s"$at: not in the export index"))
      case Some(entry) if entry.schemaVersion != codec.schemaVersion.value =>
        Left(Vector(s"$at: export schema ${entry.schemaVersion} != ${codec.schemaVersion.value}"))
      case Some(entry) =>
        val jobDir = run.root.resolve("jobs").resolve(job)
        if !Files.isRegularFile(jobDir.resolve("_SUCCESS")) then
          Left(Vector(s"$at: job has no _SUCCESS marker"))
        else
          partFiles(run.root.resolve(entry.path)) match
            case Left(err)    => Left(Vector(err))
            case Right(parts) =>
              val errors = Vector.newBuilder[String]
              val out = Vector.newBuilder[Loaded[T]]
              var count = 0L
              parts.foreach { p =>
                val rel = run.root.relativize(p).toString
                readBytesOf(p) match
                  case Left(err)    => errors += s"$at $rel: $err"
                  case Right(bytes) =>
                    val digest = RunInputs.sha256(bytes)
                    RunInputs.utf8(bytes).flatMap(RunInputs.lines) match
                      case Left(err) => errors += s"$at $rel: $err"
                      case Right(ls) =>
                        read += InputFile(run.runId.value, rel, digest, ls.size.toLong)
                        ls.zipWithIndex.foreach { (line, i) =>
                          val origin = Origin(run.runId.value, rel, digest, i + 1L)
                          Wire.decode[T](line) match
                            case Left(fs) =>
                              errors += s"$at $rel:${i + 1}: ${fs.map(_.toString).mkString("; ")}"
                            case Right(v) =>
                              if provenanceOf(v).runId != run.runId then
                                errors += s"$at $rel:${i + 1}: provenance.runId is another run"
                              out += Loaded(share(v), origin)
                        }
                        count += ls.size
              }
              if count != entry.records then
                errors += s"$at: read $count records, export index says ${entry.records}"
              val errs = errors.result()
              if errs.nonEmpty then Left(errs) else Right(out.result())

  private def readBytesOf(p: Path): Either[String, Array[Byte]] =
    try Right(Files.readAllBytes(p))
    catch case NonFatal(e) => Left(s"cannot read (${e.getClass.getSimpleName})")
