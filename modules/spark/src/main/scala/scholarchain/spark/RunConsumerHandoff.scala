package scholarchain.spark

import scala.util.control.NonFatal

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FileSystem, Path}

import scholarchain.core.id.{Hashing, RunId}
import scholarchain.core.model.ExportManifestV2
import scholarchain.spark.output.{ConsumerHandoff, HandoffDeclarations}

/** Job 11 (repair-01), standalone: the four consumer-handoff-manifest-v1 descriptors of an EXISTING
  * export directory, without Spark and without rerunning the analysis. Nothing is launched, loaded
  * or converted.
  *
  * {{{
  * RunConsumerHandoff --export-dir DIR --out DIR [--run-id run-<uuid4>]
  * }}}
  *
  *   1. reads `<export-dir>/export-manifest.json` (its exact bytes; SHA-256 of those bytes) and
  *      decodes it with the core codec (export-manifest-v2; validation findings: exit 3);
  *   2. re-verifies the checksum side files: the files present under
  *      `<export-dir>/run_id=<runId>/_checksums/` must be exactly the listed `checksumFiles` (core
  *      `ExportManifestV2.checkChecksumListing`), and every listed file is read back (bytes,
  *      SHA-256, newline count) and checked with core `ExportManifestV2.checkChecksumFile`; any
  *      finding is exit 3 and nothing is written. (The data files themselves are bound by the
  *      file-set digests the side files commit to; they are not re-hashed here.)
  *   3. writes `<out>/consumer-handoff/{neptune,dynamodb,s3-vectors,s3-analytics}.json` with
  *      [[ConsumerHandoff.write]] (read back, decoded, cross-checked). `--out` must be new or
  *      empty. Provenance: step `spark.consumer-handoff`, inputRunIds = [the export run ID], run ID
  *      `--run-id` or else the deterministic [[ConsumerHandoff.describingRunId]].
  *
  * Exit codes: 0 written; 2 usage error; 3 input defect (manifest or side-file verification); 1
  * unexpected error.
  */
object RunConsumerHandoff:
  final case class Args(exportDir: String, out: String, runId: Option[RunId])

  def parseArgs(args: Vector[String]): Either[Vector[String], Args] =
    val known = Set("--export-dir", "--out", "--run-id")
    def loop(
        rest: List[String],
        acc: Map[String, String]
    ): Either[Vector[String], Map[String, String]] =
      rest match
        case Nil                        => Right(acc)
        case k :: v :: tail if known(k) =>
          if acc.contains(k) then Left(Vector(s"$k given twice")) else loop(tail, acc + (k -> v))
        case k :: _ => Left(Vector(s"unexpected argument '$k'"))
    loop(args.toList, Map.empty).flatMap { o =>
      val missing =
        Vector("--export-dir", "--out").filterNot(o.contains).map(k => s"$k is required")
      val runId = o.get("--run-id").map(RunId.parse)
      val errs = missing ++ runId.collect { case Left(e) => e }
      if errs.nonEmpty then Left(errs)
      else Right(Args(o("--export-dir"), o("--out"), runId.flatMap(_.toOption)))
    }

  private def readAll(fs: FileSystem, p: Path): Array[Byte] =
    val in = fs.open(p)
    try in.readAllBytes()
    finally in.close()

  /** The side-file verification of step 2 (pure apart from reading): findings, empty when clean. A
    * read error of a listed file (for example a Hadoop `.crc` mismatch of a changed local copy) is
    * a finding (fail closed), never an unexpected error.
    */
  def verifySideFiles(fs: FileSystem, exportDir: Path, m: ExportManifestV2): Vector[String] =
    val runRoot = Path(exportDir, s"run_id=${m.runId.value}")
    val sideDir = Path(runRoot, ExportManifestV2.ChecksumDirectory.stripSuffix("/"))
    val root = fs.makeQualified(runRoot).toUri.getPath.stripSuffix("/") + "/"
    val present =
      if !fs.exists(sideDir) then Vector.empty
      else
        val it = fs.listFiles(sideDir, true)
        val b = Vector.newBuilder[String]
        while it.hasNext do b += fs.makeQualified(it.next().getPath).toUri.getPath.stripPrefix(root)
        b.result()
    val listing = ExportManifestV2
      .checkChecksumListing(m, present)
      .map(f => s"${f.field}: ${f.detail}")
    val files = m.checksumFiles.flatMap { ref =>
      val p = Path(runRoot, ref.path)
      if !fs.exists(p) then Vector(s"checksumFiles[${ref.path}]: not present")
      else
        try
          val bytes = readAll(fs, p)
          val observed = ExportManifestV2.ObservedChecksumFile(
            bytes.length.toLong,
            Hashing.sha256Hex(bytes),
            bytes.count(_ == '\n'.toByte).toLong
          )
          ExportManifestV2.checkChecksumFile(ref, observed).map(f => s"${f.field}: ${f.detail}")
        catch
          case e: java.io.IOException =>
            Vector(s"checksumFiles[${ref.path}]: read error ${e.getClass.getSimpleName}")
    }
    listing ++ files

  def run(args: Vector[String]): Int =
    parseArgs(args) match
      case Left(errs) =>
        errs.foreach(e => System.err.println(s"error: $e"))
        System.err.println("usage: RunConsumerHandoff --export-dir DIR --out DIR [--run-id ID]")
        2
      case Right(a) =>
        try
          val conf = Configuration()
          val exportDir = Path(a.exportDir)
          // a private file system instance (never the JVM-wide cached one): its own checksum
          // files are not consulted; the SHA-256 of the bytes read back is the authority
          val fs = FileSystem.newInstance(exportDir.toUri, conf)
          try
            fs.setVerifyChecksum(false)
            execute(a, conf, fs, exportDir)
          finally fs.close()
        catch
          case NonFatal(e) =>
            System.err.println(s"run failed: ${e.getClass.getName}: ${e.getMessage}")
            1

  private def execute(a: Args, conf: Configuration, fs: FileSystem, exportDir: Path): Int =
    val manifestPath = Path(exportDir, HandoffDeclarations.ExportManifestPath)
    if !fs.exists(manifestPath) then
      System.err.println(s"input defect: $manifestPath does not exist")
      3
    else
      val bytes = readAll(fs, manifestPath)
      ConsumerHandoff.decodeExportManifest(bytes) match
        case Left(e) =>
          System.err.println(s"input defect: export manifest invalid: $e")
          3
        case Right(m) =>
          val findings = verifySideFiles(fs, exportDir, m)
          if findings.nonEmpty then
            System.err.println(s"input defect: checksum side files: ${findings.mkString("; ")}")
            3
          else
            val out = Path(a.out)
            val outFs = out.getFileSystem(conf)
            if outFs.exists(out) && outFs.listStatus(out).nonEmpty then
              System.err.println(s"input defect: --out ${a.out} exists and is not empty")
              3
            else
              outFs.mkdirs(out)
              val written = ConsumerHandoff.write(outFs, out, bytes, a.runId)
              written.foreach(w =>
                println(s"${w.consumer} ${w.path} tables=${w.tables} sha256=${w.sha256}")
              )
              println(s"exportManifestSha256 ${Hashing.sha256Hex(bytes)}")
              0

  def main(args: Array[String]): Unit =
    val code = run(args.toVector)
    if code != 0 then sys.exit(code)
