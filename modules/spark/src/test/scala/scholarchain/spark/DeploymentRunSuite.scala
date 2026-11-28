package scholarchain.spark

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicInteger

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FSDataInputStream, FSDataOutputStream, FileStatus, FileSystem}
import org.apache.hadoop.fs.{Path as HPath, RawLocalFileSystem}
import org.apache.hadoop.fs.permission.FsPermission
import org.apache.hadoop.util.Progressable

import scholarchain.core.json.Wire
import scholarchain.core.provenance.RunManifest

/** The local disk under a non-file Hadoop scheme (`sctest:`), registered per test through
  * `fs.sctest.impl`; counts its initialisations. Every primitive is delegated to a local
  * RawLocalFileSystem with the path translated to `file:`; every status returned to the caller is a
  * plain FileStatus rebuilt under `sctest:`, so Hadoop's default listings (`listFiles`,
  * `listLocatedStatus`, block locations, `exists`) stay in this scheme. (A RawLocalFileSystem
  * subclass under another scheme cannot build file statuses of its own paths.)
  */
class SchemeTestFileSystem extends FileSystem:
  import SchemeTestFileSystem.Scheme

  private val local = RawLocalFileSystem()
  private var workingDir = HPath(Scheme, null, System.getProperty("user.dir"))

  override def getUri: URI = URI.create(s"$Scheme:///")
  override def getScheme: String = Scheme

  override def initialize(name: URI, conf: Configuration): Unit =
    SchemeTestFileSystem.initialised.incrementAndGet()
    super.initialize(name, conf)
    local.initialize(URI.create("file:///"), conf)

  /** `p` (this scheme or none; relative to the working directory) as a `file:` path. */
  private def toLocal(p: HPath): HPath =
    val scheme = Option(p.toUri.getScheme)
    require(scheme.forall(_ == Scheme), s"$p is not a $Scheme path")
    val absolute = if p.isUriPathAbsolute then p else HPath(workingDir, p)
    HPath("file", null, absolute.toUri.getPath)

  private def toScheme(p: HPath): HPath = HPath(Scheme, null, p.toUri.getPath)

  /** A status of this scheme (no permission lookup on the local file). */
  private def statusOf(s: FileStatus): FileStatus =
    val permission =
      if s.isDirectory then FsPermission.getDirDefault else FsPermission.getFileDefault
    FileStatus(
      s.getLen,
      s.isDirectory,
      1,
      s.getBlockSize,
      s.getModificationTime,
      s.getAccessTime,
      permission,
      "",
      "",
      toScheme(s.getPath)
    )

  override def open(f: HPath, bufferSize: Int): FSDataInputStream =
    local.open(toLocal(f), bufferSize)

  override def create(
      f: HPath,
      permission: FsPermission,
      overwrite: Boolean,
      bufferSize: Int,
      replication: Short,
      blockSize: Long,
      progress: Progressable
  ): FSDataOutputStream =
    local.create(toLocal(f), permission, overwrite, bufferSize, replication, blockSize, progress)

  override def append(f: HPath, bufferSize: Int, progress: Progressable): FSDataOutputStream =
    local.append(toLocal(f), bufferSize, progress)

  override def rename(src: HPath, dst: HPath): Boolean = local.rename(toLocal(src), toLocal(dst))

  override def delete(f: HPath, recursive: Boolean): Boolean = local.delete(toLocal(f), recursive)

  override def listStatus(f: HPath): Array[FileStatus] = local.listStatus(toLocal(f)).map(statusOf)

  override def setWorkingDirectory(dir: HPath): Unit =
    workingDir = toScheme(toLocal(dir))

  override def getWorkingDirectory: HPath = workingDir

  override def mkdirs(f: HPath, permission: FsPermission): Boolean =
    local.mkdirs(toLocal(f), permission)

  override def getFileStatus(f: HPath): FileStatus = statusOf(local.getFileStatus(toLocal(f)))

  override def close(): Unit =
    try local.close()
    finally super.close()

object SchemeTestFileSystem:
  val Scheme = "sctest"
  val ImplKey = s"fs.$Scheme.impl"
  val initialised = AtomicInteger()

/** D8 amendment A1 against a live session: an emr-serverless run on the (local) test session is
  * refused, and the entry point runs unchanged in local mode on paths of a non-file Hadoop scheme.
  */
class DeploymentRunSuite extends SparkSuite:
  import DeploymentArgs.*

  test("T2 emr-serverless on a session whose effective master is local: exit 2, session kept") {
    val spark = TestSpark.spark
    assert(Deployment.isLocalLike(spark.sparkContext.master), spark.sparkContext.master)
    val (code, err) = captureErr(RunCollaborationAnalysis.run(flat(emr), _ => None))
    assertEquals(code, 2)
    val master = spark.sparkContext.master
    assert(err.exists(_.contains(s"effective master '$master' is local")), err)
    assertEquals(err.last, "scholarchain-exit-code 2")
    assert(!spark.sparkContext.isStopped, "a reused session is never stopped")
  }

  private val RunId = "run-66666666-6666-4666-8666-666666666666"

  /** One local run of fixture F1 (cap 10: every gate passes) with every path given by `uri`. */
  private def runWith(uri: Path => String): (Int, Path) =
    val inputs = E2EInputs.write(TestSpark.newDir("deploy-inputs-"))
    val out = TestSpark.newDir("deploy-out-").resolve("run")
    val pairs = TestSpark.newDir("deploy-pairs-").resolve("pairs.txt")
    Files.writeString(pairs, s"${F1.R(4)} ${F1.R(7)}\n", UTF_8)
    val args = Vector(
      "--ingest-run" -> uri(inputs("ingest")),
      "--derive-run" -> uri(inputs("derive")),
      "--er-researcher-run" -> uri(inputs("erResearcher")),
      "--er-work-run" -> uri(inputs("erWork")),
      "--out" -> uri(out),
      "--path-pairs" -> uri(pairs),
      "--checkpoint-dir" -> uri(TestSpark.newDir("deploy-ckpt-")),
      "--code-revision" -> "4a9bcc3f151d4148df4db08f8fbdd3f22dd1df60",
      "--tree-state" -> "dirty",
      "--windows" -> "all known years=2020-2021;2020=2020-2020;2021=2021-2021",
      "--max-pair-expansion-team-size" -> "10",
      "--representative-work-limit" -> "1",
      "--maximum-team-representative-limit" -> "2",
      "--component-iteration-cap" -> "10",
      "--kcore-iteration-cap" -> "10",
      "--community-self-weight" -> "1.0",
      "--community-iteration-cap" -> "10",
      "--community-cycle-lookback" -> "2",
      "--path-max-depth" -> "3",
      "--path-sample-size" -> "2",
      "--path-sample-seed" -> "7",
      "--effective-diameter-percentile" -> "0.9",
      "--exact-path-max-scope-size" -> "8",
      "--data-scope" -> "SYNTHETIC_FIXTURE",
      "--scratch-candidate" -> "true",
      "--master" -> "local[2]",
      "--run-id" -> RunId,
      "--created-at" -> "2026-11-20T00:00:00Z",
      "--code-inventory-sha256" -> "cd" * 32
    )
    (RunCollaborationAnalysis.run(flat(args)), out)

  private def digests(out: Path): Map[String, String] =
    val summary = ujson.read(Files.readString(out.resolve("run-summary.json"), UTF_8))
    summary("tables").arr.map(t => t("table").str -> t("logicalContentDigest").str).toMap

  private def manifest(out: Path): RunManifest =
    val line = Files.readString(out.resolve("_manifest/run-manifest.json"), UTF_8).trim
    Wire.decode[RunManifest](line).fold(e => fail(e.toString), identity)

  test(
    "T4 guard: a local run on paths of a non-file Hadoop scheme succeeds with the logical " +
      "contents of a plain-path run"
  ) {
    // A guard of the code path EMR relies on (every path through the Hadoop FileSystem API, never
    // java.io/java.nio): it most likely passes before D8 amendment A1 too.
    val conf = TestSpark.spark.sparkContext.hadoopConfiguration
    val previous = Option(conf.get(SchemeTestFileSystem.ImplKey))
    val (plainCode, plainOut) = runWith(_.toString)
    assertEquals(plainCode, 0)
    conf.set(SchemeTestFileSystem.ImplKey, classOf[SchemeTestFileSystem].getName)
    try
      val before = SchemeTestFileSystem.initialised.get
      val (code, out) = runWith(p => s"${SchemeTestFileSystem.Scheme}://${p.toAbsolutePath}")
      assertEquals(code, 0)
      assert(SchemeTestFileSystem.initialised.get > before, "the test scheme was used")
      val plain = digests(plainOut)
      assertEquals(plain.size, 37) // repair-01: 34 + 3 structure tables
      assertEquals(digests(out), plain)
      val (m, pm) = (manifest(out), manifest(plainOut))
      assertEquals(m.configHash, pm.configHash)
      assertEquals(m.inputs.map(_.checksum), pm.inputs.map(_.checksum))
      assert(m.inputs.forall(_.uri.startsWith("sctest:/")), m.inputs.map(_.uri))
      val listed = Files.readAllLines(out.resolve("_manifest/input-files.sha256"), UTF_8)
      assert(!listed.isEmpty, "input files listed")
      listed.forEach(l => assert(l.contains("  sctest:/"), l))
    finally
      previous match
        case Some(v) => conf.set(SchemeTestFileSystem.ImplKey, v)
        case None    => conf.unset(SchemeTestFileSystem.ImplKey)
  }
