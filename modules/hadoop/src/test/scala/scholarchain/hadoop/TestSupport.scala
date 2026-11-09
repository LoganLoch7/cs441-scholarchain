package scholarchain.hadoop

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scholarchain.core.id.RunId
import scholarchain.hadoop.io.{Chunk, DblpProlog, DblpRecordScanner, ScannerLimits}
import scholarchain.hadoop.pipeline.PipelineSettings

/** Shared helpers for hadoop-engineer's module-local tests. Non-ASCII test text is always built
  * from code points here, so the committed sources stay ASCII.
  */
object TestSupport:
  /** A string of the given Unicode code points. */
  def cp(codePoints: Int*): String =
    val sb = new java.lang.StringBuilder
    codePoints.foreach(sb.appendCodePoint)
    sb.toString

  val CodeRevision = "0123456789abcdef0123456789abcdef01234567"

  /** SHA-256 of fixtures/dblp/synthetic-entities.dtd (sha256sum, recorded when it was written). */
  val SyntheticDtdSha256 = "69678f135fca1661c5d11b9a19a0384907eff72eda7d8b69898378b7f79b58c5"

  /** SHA-256 values of the committed dblp SPARQL samples (datasets/samples/SAMPLES.md). */
  val SampleWorksSha256 = "32f976c9494c79a0098f173ab5980a3d978c4dc70a0838e37b9e7c60bfb1011c"
  val SampleAuthorshipsSha256 = "d9a825e6973c8894979f2290847a94c0c89e07605945ac4ac76e6cca7272d47d"

  def resource(name: String): Path =
    val url = getClass.getResource("/scholarchain/hadoop/" + name)
    require(url != null, s"missing test resource scholarchain/hadoop/$name")
    Paths.get(url.toURI)

  def fixture(name: String): Path = resource("fixtures/dblp/" + name)

  def bytes(p: Path): Array[Byte] = Files.readAllBytes(p)

  /** The repository root: the nearest ancestor of the working directory with datasets/samples. */
  lazy val repoRoot: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath.normalize)(_.getParent)
      .takeWhile(_ != null)
      .find(p => Files.isDirectory(p.resolve("datasets").resolve("samples").resolve("dblp")))
      .getOrElse(throw IllegalStateException("repository root with datasets/samples not found"))

  lazy val settings: PipelineSettings =
    PipelineSettings
      .load(resource("config/evaluation-local.conf"))
      .fold(e => throw IllegalStateException(e.mkString("; ")), identity)

  def tempDir(prefix: String): Path =
    val base = Paths.get(System.getProperty("java.io.tmpdir"))
    Files.createDirectories(base)
    Files.createTempDirectory(base, prefix)

  def freshRunId(): RunId = RunId.fresh()

  val Limits: ScannerLimits =
    ScannerLimits(maxRecordBytes = 1 << 20, maxGapBytes = 4096, excerptBytes = 256)

  def prologEnd(data: Array[Byte], charset: java.nio.charset.Charset): Long =
    DblpProlog
      .parse(data, 65536, charset)
      .fold(e => throw IllegalStateException(e), identity)
      .endOffset

  /** Scans `data` as if split at `cuts` (absolute offsets, ascending), concatenating the chunks
    * each split owns.
    */
  def scanSplits(
      data: Array[Byte],
      cuts: Seq[Long],
      charset: java.nio.charset.Charset = StandardCharsets.ISO_8859_1,
      limits: ScannerLimits = Limits
  ): Vector[Chunk] =
    val pe = prologEnd(data, charset)
    val bounds = (0L +: cuts.toVector) :+ data.length.toLong
    bounds
      .zip(bounds.tail)
      .flatMap { (start, end) =>
        val in = new ByteArrayInputStream(data, start.toInt, data.length - start.toInt)
        val s = DblpRecordScanner(in, start, end, pe, limits)
        Iterator.continually(s.next()).takeWhile(_.isDefined).flatten.toVector
      }

  /** A comparable view of a chunk (arrays compare by reference). */
  def view(c: Chunk): (String, String, Long, Long, String, Boolean) =
    (c.kind.toString, c.name, c.offset, c.length, c.sha256, c.complete)
