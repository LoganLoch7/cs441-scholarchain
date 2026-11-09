package scholarchain.hadooptests

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.security.MessageDigest
import java.util.HexFormat

import scala.jdk.CollectionConverters.*

import scholarchain.core.config.{BlockingConfig, IngestionConfig}
import scholarchain.core.id.RunId
import scholarchain.hadoop.format.TaskStats
import scholarchain.hadoop.pipeline.{DblpSeed, DblpXmlSeed, HadoopLimits, LocalPipeline}
import scholarchain.hadoop.pipeline.{PipelineRequest, PipelineResult, PipelineSettings}
import scholarchain.hadoop.pipeline.{RunControl, SourceSeed}

// Independent support code of the scholarchain.hadooptests suites (test-engineer, tests/**).
// It does not use hadoop-engineer's test helpers. Every file it creates is below
// java.io.tmpdir (the forked test JVM points it at modules/hadoop/target/test-tmp); repository
// inputs (datasets/samples/**) are only ever read.
object HtSupport:
  // A syntactically valid 40-hex code revision for test manifests (not a real commit).
  val CodeRevision = "0123456789abcdef0123456789abcdef01234567"

  // Fixed version-4 run IDs, so that failures name a stable run directory.
  val RunA: RunId = runId("run-11111111-1111-4111-8111-111111111111")
  val RunB: RunId = runId("run-22222222-2222-4222-8222-222222222222")
  val RunC: RunId = runId("run-33333333-3333-4333-8333-333333333333")
  val RunD: RunId = runId("run-44444444-4444-4444-8444-444444444444")

  // The RunControl of the bounded test running on the current thread (set by BoundedSuite on
  // its worker thread); every pipeline request made through this object carries it, so each run
  // has the test's run-level deadline and cancellation token. Outside a bounded test: no deadline.
  private val controlOfThread = new ThreadLocal[RunControl]

  def currentControl: RunControl = Option(controlOfThread.get).getOrElse(RunControl())

  def withControl[T](c: RunControl)(body: => T): T =
    controlOfThread.set(c)
    try body
    finally controlOfThread.remove()

  def runId(s: String): RunId =
    RunId.parse(s).fold(e => throw IllegalArgumentException(e), identity)

  // The selected DBLP record types of every synthetic run (www, person, data are not selected).
  val RecordTypes: Vector[String] = Vector("article", "inproceedings", "proceedings")

  // The provenance stepVersion of the wave-2 candidate, `<code version>:normalize-v1` (hand
  // constant; wave 1 was 0.1.0, the wave-2 candidate is 0.2.0, not read from production code).
  val StepVersion = "0.2.0:normalize-v1"

  // More fixed run IDs for two-run executions (ingestion and derived run of one execution).
  val RunE: RunId = runId("run-55555555-5555-4555-8555-555555555555")
  val RunF: RunId = runId("run-66666666-6666-4666-8666-666666666666")
  val RunG: RunId = runId("run-77777777-7777-4777-8777-777777777777")
  val RunH: RunId = runId("run-88888888-8888-4888-8888-888888888888")

  def tmpRoot: Path = Paths.get(System.getProperty("java.io.tmpdir")).toAbsolutePath.normalize

  def newTempDir(prefix: String): Path =
    Files.createDirectories(tmpRoot)
    Files.createTempDirectory(tmpRoot, prefix)

  // A string from Unicode code points (non-ASCII text is never written literally in sources).
  def str(cps: Int*): String = new String(cps.toArray, 0, cps.length)

  def hex(bytes: Array[Byte]): String = HexFormat.of().formatHex(bytes)

  def sha256Hex(bytes: Array[Byte]): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

  def slice(bytes: Array[Byte], offset: Long, length: Long): Array[Byte] =
    java.util.Arrays.copyOfRange(bytes, offset.toInt, (offset + length).toInt)

  private def isRepoRoot(p: Path): Boolean =
    Files.isRegularFile(p.resolve("build.sbt")) && Files.isDirectory(p.resolve("datasets"))

  // The repository root, found by walking up from the test JVM's working directory.
  lazy val repoRoot: Path =
    val start = Paths.get(System.getProperty("user.dir")).toAbsolutePath.normalize
    Iterator
      .iterate(start)(_.getParent)
      .takeWhile(_ != null)
      .find(isRepoRoot)
      .getOrElse(throw IllegalStateException(s"no repository root above $start"))

  // Part files of a dataset directory, by file name (hidden .crc files excluded).
  def partFiles(dir: Path): Vector[Path] =
    if !Files.isDirectory(dir) then Vector.empty
    else
      val s = Files.list(dir)
      val all =
        try s.iterator().asScala.toVector
        finally s.close()
      all.filter(_.getFileName.toString.startsWith("part-")).sortBy(_.getFileName.toString)

  def fileLines(file: Path): Vector[String] =
    Files.readAllLines(file, UTF_8).asScala.toVector.filter(_.nonEmpty)

  def partLines(dir: Path): Vector[String] = partFiles(dir).flatMap(fileLines)

  // Every regular file below `root` (for canary and before/after checks).
  def allFiles(root: Path): Vector[Path] =
    val s = Files.walk(root)
    try s.iterator().asScala.filter(Files.isRegularFile(_)).toVector.sortBy(_.toString)
    finally s.close()

  // SHA-256 of every file below `root`, keyed by relative path.
  def treeDigest(root: Path): Map[String, String] =
    allFiles(root).map(p => root.relativize(p).toString -> sha256Hex(Files.readAllBytes(p))).toMap

  // My own aggregation of hadoop-task-stats-v1 lines (sum of counts, max of maxima).
  def mergeStats(stats: Vector[TaskStats]): TaskStats =
    stats.foldLeft(TaskStats(0, 0, 0, 0, 0)) { (a, b) =>
      TaskStats(
        a.teams + b.teams,
        math.max(a.maxTeamSize, b.maxTeamSize),
        math.max(a.largestPairExpansion, b.largestPairExpansion),
        math.max(a.largestOversizeTeam, b.largestOversizeTeam),
        a.pairsEmitted + b.pairsEmitted
      )
    }

  // Two local tasks at most, inputs at most 16 MiB (human rulings).
  def limits(
      maxRecordBytes: Int,
      reducers: Int,
      splitMaxBytes: Option[Long],
      maxIdentifierGroupMembers: Int = 1000
  ): HadoopLimits =
    HadoopLimits(
      reducers = reducers,
      maxLocalMaps = 2,
      maxLocalReduces = 2,
      maxInputBytes = 16L * 1024 * 1024,
      maxEnvelopeBytes = 1024 * 1024,
      maxRecordBytes = maxRecordBytes,
      maxGapBytes = 4096,
      maxPrologBytes = 4096,
      maxDtdBytes = 65536,
      maxDtdEntities = 512,
      maxDuplicateGroup = 8,
      maxSparqlGroupRows = 1000,
      maxIdentifierGroupMembers = maxIdentifierGroupMembers,
      excerptChars = 200,
      oversizeSampleMembers = 5,
      jobTimeoutSeconds = 240,
      splitMaxBytes = splitMaxBytes
    )

  // The spec's recommended evaluation values are maxBlockSize 200 and coauthorContextMaxTeamSize
  // equal to largeTeamThreshold; adversarial suites pass small values explicitly.
  def settings(
      largeTeam: Int,
      maxPairTeam: Int,
      l: HadoopLimits,
      maxBlockSize: Int = 200,
      coauthorContextMaxTeamSize: Int = 100
  ): PipelineSettings =
    PipelineSettings(
      IngestionConfig(
        largeTeamThreshold = largeTeam,
        minYear = 1900,
        maxPairExpansionTeamSize = maxPairTeam
      ),
      BlockingConfig(
        version = "blocking-v1",
        maxBlockSize = maxBlockSize,
        coauthorContextMaxTeamSize = coauthorContextMaxTeamSize
      ),
      l,
      RecordTypes
    )

  // A full two-run execution with explicit ingestion and derived run IDs.
  def runFull(
      s: PipelineSettings,
      seed: DblpSeed,
      sources: Option[SourceSeed],
      outRoot: Path,
      ingest: RunId,
      derived: RunId,
      control: RunControl = currentControl
  ): PipelineResult =
    LocalPipeline.run(
      PipelineRequest(s, seed, sources, outRoot, ingest, derived, CodeRevision, control)
    )

  // A split size that cuts a file of `size` bytes into exactly two splits.
  def halfSplit(size: Int): Option[Long] = Some(((size + 1) / 2).toLong)

  final case class XmlInput(root: Path, file: Path, table: Option[(Path, String)])

  // Writes a synthetic input (and optional entity table) into a fresh temp input root.
  def writeInput(name: String, doc: Array[Byte], dtd: Option[Array[Byte]]): XmlInput =
    val root = newTempDir("ht-in-")
    val file = root.resolve(name)
    Files.write(file, doc)
    val table = dtd.map { d =>
      val p = root.resolve("entities.dtd")
      Files.write(p, d)
      (p, sha256Hex(d))
    }
    XmlInput(root, file, table)

  def runXml(
      in: XmlInput,
      snapshot: String,
      charset: Charset,
      s: PipelineSettings,
      run: RunId,
      outRoot: Path
  ): PipelineResult =
    val seed = DblpXmlSeed(in.root, in.file, snapshot, 2026, charset, in.table)
    runFull(s, seed, None, outRoot, run, RunId.fresh())
