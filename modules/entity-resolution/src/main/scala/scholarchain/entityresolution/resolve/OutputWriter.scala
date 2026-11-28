package scholarchain.entityresolution.resolve

import java.io.{BufferedOutputStream, ByteArrayOutputStream, OutputStream}
import java.nio.channels.ClosedByInterruptException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{FileAlreadyExistsException, Files, Path, Paths, StandardOpenOption}
import java.security.MessageDigest
import java.util.HexFormat

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import scholarchain.entityresolution.review.OutputFile

/** One output dataset of an ER run, encoded record by record while it is written (HA21). Every call
  * of `records` starts a new pass; each element is one record's encoded line (without the newline)
  * or the encoder's findings for that record. No dataset is ever held serialized as a whole.
  */
final case class OutputDataset(
    name: String,
    records: () => Iterator[Either[Vector[String], String]]
)

/** Where [[OutputWriter]] puts the files of one run: [[FileSink]] (production, create-only files)
  * or [[MemorySink]] (the in-memory test seam). Both receive exactly the bytes the writer hashes
  * and counts; the sink never encodes, hashes or counts anything itself.
  */
trait OutputSink:
  /** The finding that marks this sink's output as incomplete after a failure. */
  def incompleteFinding: String

  /** Checks the target before anything is written (create-only rules, names). */
  def prepare(names: Vector[String]): Either[String, Unit]

  /** Opens the NEW file `name` (relative); it never opens or overwrites an existing one. */
  def create(name: String): OutputStream

  /** Called once `name` is completely written and closed (the file sink makes it read-only). */
  def seal(name: String): Unit

  /** Gives the completely written, sealed file `from` its final name `to`, create-only: it fails,
    * and never replaces anything, when `to` exists.
    */
  def publish(from: String, to: String): Unit

/** Create-only files below `outDir` (HA21). `outDir` is created when absent and must otherwise be
  * an existing EMPTY directory; every file is opened CREATE_NEW (never overwritten) and made
  * read-only once it is completely written and closed. Nothing is ever deleted.
  */
final class FileSink(outDir: Path) extends OutputSink:
  private val root = outDir.toAbsolutePath.normalize

  def incompleteFinding: String =
    s"output directory $outDir is INCOMPLETE and must not be used: the run did not finish " +
      s"writing its outputs and has no ${RunOutputs.ReportFile} (a run is complete only when " +
      "both the run manifest and the run report exist); the partial files are left in place " +
      "for inspection and nothing was deleted"

  def prepare(names: Vector[String]): Either[String, Unit] =
    def isEmptyDir: Boolean =
      val stream = Files.list(outDir)
      try !stream.iterator().asScala.hasNext
      finally stream.close()
    OutputWriter.nameFinding(root, names, outDir.toString).toLeft(()).flatMap { _ =>
      if !Files.exists(outDir) then
        Files.createDirectories(outDir)
        Right(())
      else if !Files.isDirectory(outDir) then Left(s"$outDir exists and is not a directory")
      else if !isEmptyDir then
        Left(s"$outDir is not empty; outputs are immutable and never rewritten")
      else Right(())
    }

  def path(name: String): Path = outDir.resolve(name)

  def create(name: String): OutputStream =
    val p = path(name)
    Option(p.getParent).foreach(Files.createDirectories(_))
    Files.newOutputStream(p, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)

  def seal(name: String): Unit =
    path(name).toFile.setWritable(false, false)
    ()

  /** `Files.move` without REPLACE_EXISTING (and without ATOMIC_MOVE, which may replace): it throws
    * FileAlreadyExistsException when `to` exists. The existence check and the rename are not one
    * atomic step; a file created at `to` by another process in between is a residual.
    */
  def publish(from: String, to: String): Unit =
    Files.move(path(from), path(to))
    ()

/** The in-memory test seam: the bytes of every file, by name. Only [[RunResolution.resolve]] and
  * [[RunOutputs.assemble]] use it; the production run writes through [[FileSink]].
  */
final class MemorySink extends OutputSink:
  private val files = mutable.LinkedHashMap.empty[String, ByteArrayOutputStream]

  def incompleteFinding: String =
    "the in-memory run output is INCOMPLETE; no run output was returned"

  def prepare(names: Vector[String]): Either[String, Unit] =
    OutputWriter.nameFinding(Paths.get("out"), names, "the run output").toLeft(())

  def create(name: String): OutputStream =
    if files.contains(name) then throw FileAlreadyExistsException(name)
    val b = ByteArrayOutputStream()
    files(name) = b
    b

  def seal(name: String): Unit = ()

  def publish(from: String, to: String): Unit =
    if files.contains(to) then throw FileAlreadyExistsException(to)
    files(to) = files.remove(from).getOrElse(throw java.io.FileNotFoundException(from))

  def bytes(name: String): Array[Byte] = files(name).toByteArray

/** The one streaming writer of ER run outputs (HA21), shared by both sinks: each record is encoded,
  * UTF-8 encoded with a "\n" appended, written through a bounded buffer, and only then added to the
  * file's SHA-256 and record count. The SHA-256 and count of an [[OutputFile]] are therefore those
  * of exactly the bytes handed to the sink.
  *
  * Failure semantics: an encoder failure (a `Left` record or an encoder exception), an IO failure
  * or an interrupt (checked before every file, before every record and before closing) stops
  * writing the file. The file is closed but NOT sealed, and the findings are returned; the caller
  * writes nothing else. A partial file may be SHORTER than the records counted so far: bytes still
  * in the buffer are lost when the final flush fails. An IO failure while the thread is interrupted
  * (for example `ClosedByInterruptException` from an interruptible file channel) is reported as an
  * interrupt. The interrupt flag is never cleared.
  *
  * Production plans are validated before anything is written ([[validate]], run by
  * [[RunOutputs.plan]]), so an encoder failure here only happens for a plan built otherwise; then
  * the remaining records of that dataset are still encoded (not written) so that every encoder
  * finding of the dataset is reported.
  */
object OutputWriter:
  /** The bound of the per-file write buffer (bytes). */
  val BufferBytes: Int = 1 << 16

  def threadInterrupted: () => Boolean = () => Thread.currentThread().isInterrupted

  /** The finding for names that escape `root` or repeat, if any. */
  def nameFinding(root: Path, names: Vector[String], where: String): Option[String] =
    val escaping = names.filterNot(n => root.resolve(n).normalize.startsWith(root))
    if escaping.nonEmpty then Some(s"output names escape $where: ${escaping.mkString(", ")}")
    else if names.distinct.size != names.size then Some("duplicate output names")
    else None

  private def describe(e: Throwable): String =
    s"${e.getClass.getSimpleName}: ${String.valueOf(e.getMessage)}"

  private def encoderFailed(name: String, index: Int, e: Throwable): Vector[String] =
    Vector(s"$name: record ${index + 1}: encoder failed (${describe(e)})")

  private def nextRecord(
      name: String,
      index: Int,
      records: Iterator[Either[Vector[String], String]]
  ): Either[Vector[String], String] =
    try records.next()
    catch case NonFatal(e) => Left(encoderFailed(name, index, e))

  /** The encoder findings of `records` from record `from` on (encoded and discarded, never written
    * or retained). An encoder exception becomes a finding and ends the pass (the iterator may not
    * continue); an interrupt ends the pass with an interrupt finding.
    */
  private def findings(
      name: String,
      from: Int,
      records: Iterator[Either[Vector[String], String]],
      interrupted: () => Boolean
  ): Vector[String] =
    val b = Vector.newBuilder[String]
    var i = from
    var done = false
    while !done do
      if interrupted() then
        b += s"the run was interrupted while checking $name at record ${i + 1}; later encoder " +
          s"findings of $name are not reported"
        done = true
      else
        try
          if !records.hasNext then done = true
          else
            records.next().left.foreach(b ++= _)
            i += 1
        catch
          case NonFatal(e) =>
            b ++= encoderFailed(name, i, e)
            done = true
    b.result()

  /** Validation only: the encoder findings of every record of `d` (nothing is retained). */
  def validate(d: OutputDataset, interrupted: () => Boolean = threadInterrupted): Vector[String] =
    try findings(d.name, 0, d.records(), interrupted)
    catch case NonFatal(e) => encoderFailed(d.name, 0, e)

  private def closeQuietly(os: OutputStream): Unit =
    try os.close()
    catch case NonFatal(_) => ()

  /** Writes one file record by record; see the object comment for the failure semantics. */
  def writeFile(
      sink: OutputSink,
      name: String,
      records: Iterator[Either[Vector[String], String]],
      interrupted: () => Boolean
  ): Either[Vector[String], OutputFile] =
    def stopped(count: Int) =
      s"the run was interrupted while writing $name after $count record(s)"
    if interrupted() then Left(Vector(s"the run was interrupted before $name was written"))
    else
      val opened =
        try Right(BufferedOutputStream(sink.create(name), BufferBytes))
        catch case NonFatal(e) => Left(Vector(s"$name: cannot be created (${describe(e)})"))
      opened.flatMap { os =>
        val md = MessageDigest.getInstance("SHA-256")
        var count = 0
        var failure = Vector.empty[String]
        var closed = false
        try
          var more = records.hasNext
          while failure.isEmpty && more do
            if interrupted() then failure = Vector(stopped(count))
            else
              nextRecord(name, count, records) match
                case Left(fs) =>
                  failure = fs ++ findings(name, count + 1, records, interrupted)
                case Right(line) =>
                  val bytes = (line + "\n").getBytes(UTF_8)
                  os.write(bytes)
                  md.update(bytes)
                  count += 1
                  more = records.hasNext
          if failure.isEmpty && interrupted() then failure = Vector(stopped(count))
          if failure.isEmpty then
            closed = true
            os.close()
        catch
          case NonFatal(e) =>
            val reason =
              if e.isInstanceOf[ClosedByInterruptException] then
                Thread.currentThread().interrupt()
                s"${stopped(count)} (${describe(e)})"
              else if interrupted() || Thread.currentThread().isInterrupted then
                s"${stopped(count)} (${describe(e)})"
              else s"$name: write failed after $count record(s) (${describe(e)})"
            failure = failure :+ reason
        finally if !closed || failure.nonEmpty then closeQuietly(os)
        if failure.nonEmpty then Left(failure)
        else
          try
            sink.seal(name)
            Right(OutputFile(name, HexFormat.of().formatHex(md.digest()), count))
          catch
            case NonFatal(e) => Left(Vector(s"$name: cannot be made read-only (${describe(e)})"))
      }
