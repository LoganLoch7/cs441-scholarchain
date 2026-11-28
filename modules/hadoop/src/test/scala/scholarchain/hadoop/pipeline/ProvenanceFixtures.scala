package scholarchain.hadoop.pipeline

import java.nio.charset.StandardCharsets.{US_ASCII, UTF_8}
import java.nio.file.{Files, LinkOption, Path}
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

import scala.jdk.CollectionConverters.*

import scholarchain.core.id.Hashing
import scholarchain.hadoop.TestSupport

/** Temporary git repositories, fake class roots and build records for the code-provenance tests.
  * The repositories (which contain build.sbt and project/ files) and the class roots are created
  * OUTSIDE the build root, below `$TMPDIR` (the wrapper's scratch directory) or else `/tmp`, never
  * below the module target, so the build's "no module-local build code" rule (graphCheck) never
  * sees them; they are deleted after each test ([[deleteCreated]]). No other repository is touched.
  * Digests are computed here independently of the production verifier.
  */
object ProvenanceFixtures:
  /** The scratch base outside the build root: `$TMPDIR` if usable, else `/tmp`. */
  lazy val outsideBase: Path =
    val buildRoot = TestSupport.repoRoot.toRealPath()
    (Option(System.getenv("TMPDIR")).filter(_.nonEmpty).toVector :+ "/tmp")
      .map(Path.of(_))
      .filter(p => p.isAbsolute && Files.isDirectory(p))
      .map(_.toRealPath())
      .find(p => !p.startsWith(buildRoot))
      .getOrElse(
        throw IllegalStateException(s"no temporary directory outside the build root $buildRoot")
      )

  private val created = new java.util.concurrent.ConcurrentLinkedQueue[Path]()

  /** A fresh directory below [[outsideBase]], registered for deletion by [[deleteCreated]]. */
  def outsideTempDir(prefix: String): Path =
    val d = Files.createTempDirectory(outsideBase, s"scholarchain-$prefix").toRealPath()
    require(!d.startsWith(TestSupport.repoRoot.toRealPath()), s"$d lies inside the build root")
    created.add(d)
    d

  /** Deletes every registered directory (links are deleted, never followed); only paths below
    * [[outsideBase]] are touched.
    */
  def deleteCreated(): Unit =
    var d = created.poll()
    while d != null do
      if d.startsWith(outsideBase) && Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS) then
        val walk = Files.walk(d)
        try
          walk.iterator.asScala.toVector.reverse.foreach(p => Files.deleteIfExists(p))
        finally walk.close()
      d = created.poll()

  val RecordRel = "META-INF/scholarchain/build-provenance-hadoop.json"
  val CoreMarker = "scholarchain/core/id/RunId$package$RunId$.class"
  val HadoopMarker = "scholarchain/hadoop/RunIngestion.class"
  val BPath = "modules/hadoop/src/main/scala/scholarchain/hadoop/B.scala"
  val APath = "modules/core/src/main/scala/scholarchain/core/A.scala"

  /** The build's view of its inputs (what the record lists), plus one non-input file. */
  val Inputs: Map[String, String] = Map(
    "build.sbt" -> "// build\n",
    "project/build.properties" -> "sbt.version=1.0.0\n",
    "project/plugins.sbt" -> "// plugins\n",
    "dependency-ledger/versions.properties" -> "lib.a/b=1.0\n",
    APath -> "object A\n",
    "modules/core/src/main/resources/reference.conf" -> "a = 1\n",
    BPath -> "object B\n"
  )
  val NonInputs: Map[String, String] = Map("README.md" -> "not a build input\n")

  // ------------------------------------------------------------------ git

  /** Runs the real git in `dir` (inherited GIT_* removed, fixed identity, no hooks or signing). */
  def git(dir: Path, args: String*): String =
    val base = Vector(
      "git",
      "-c",
      "user.name=ScholarChain Test",
      "-c",
      "user.email=test@example.invalid",
      "-c",
      "commit.gpgsign=false",
      "-c",
      "core.hooksPath=/dev/null",
      "-c",
      "init.defaultBranch=main",
      "-C",
      dir.toString
    )
    val pb = new ProcessBuilder((base ++ args)*)
    pb.environment().keySet.removeIf(_.startsWith("GIT_"))
    pb.redirectErrorStream(true)
    val p = pb.start()
    p.getOutputStream.close()
    val out = new String(p.getInputStream.readAllBytes(), UTF_8)
    if !p.waitFor(60, TimeUnit.SECONDS) then
      p.destroyForcibly()
      throw IllegalStateException(s"git ${args.mkString(" ")} timed out")
    if p.exitValue != 0 then
      throw IllegalStateException(s"git ${args.mkString(" ")} exited ${p.exitValue}: $out")
    out

  def write(root: Path, files: Map[String, String]): Unit =
    files.foreach { (rel, text) =>
      val f = root.resolve(rel)
      Files.createDirectories(f.getParent)
      Files.writeString(f, text, UTF_8)
    }

  /** A fresh repository with `files` committed; returns its real path. */
  def repo(files: Map[String, String]): Path =
    val dir = outsideTempDir("prov-repo")
    git(dir, "init", "-q")
    write(dir, files)
    commit(dir, "initial")
    dir

  def commit(dir: Path, message: String): String =
    git(dir, "add", "-A")
    git(dir, "commit", "-q", "-m", message)
    head(dir)

  def head(dir: Path): String = git(dir, "rev-parse", "HEAD").trim

  // ------------------------------------------------------------------ digests (independent)

  def sha256(b: Array[Byte]): String = Hashing.sha256Hex(b)

  /** git blob id: SHA-1 of "blob <length>\0<bytes>". */
  def blobId(b: Array[Byte]): String =
    val md = MessageDigest.getInstance("SHA-1")
    md.update(s"blob ${b.length}".getBytes(US_ASCII))
    md.update(0.toByte)
    md.update(b)
    md.digest().map(x => f"${x & 0xff}%02x").mkString

  /** Regular files under `root` (relative path -> sha256), the record excluded. */
  def files(root: Path): Map[String, String] =
    val walk = Files.walk(root)
    try
      walk.iterator.asScala
        .filter(p => Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
        .map(p => root.relativize(p).iterator.asScala.mkString("/") -> p)
        .filter(_._1 != RecordRel)
        .map((rel, p) => rel -> sha256(Files.readAllBytes(p)))
        .toMap
    finally walk.close()

  /** ArtifactVerification.ClassesMethod, computed independently. */
  def classesDigest(core: Path, hadoop: Path): String =
    val lines = files(core).toVector.map((p, h) => s"core/$p $h\n") ++
      files(hadoop).toVector.map((p, h) => s"hadoop/$p $h\n")
    sha256(lines.sorted.mkString.getBytes(UTF_8))

  // ------------------------------------------------------------------ class roots and records

  final case class Roots(core: Path, hadoop: Path):
    def executing: ExecutingRoots = ExecutingRoots(core, hadoop)
    def record: Path = hadoop.resolve(RecordRel)

  /** Fake core and hadoop class directories with their markers and a few more files. */
  def classRoots(): Roots =
    val base = outsideTempDir("prov-classes")
    val core = base.resolve("core-classes")
    val hadoop = base.resolve("hadoop-classes")
    write(
      core,
      Map(
        CoreMarker -> "core marker bytes",
        "scholarchain/core/A.class" -> "A bytes",
        "reference.conf" -> "a = 1\n"
      )
    )
    write(
      hadoop,
      Map(HadoopMarker -> "entry point bytes", "scholarchain/hadoop/B.class" -> "B bytes")
    )
    Roots(core, hadoop)

  private def kindOf(path: String): String =
    if path.contains("/src/main/resources/") then "resource"
    else if path.contains("/src/main/scala/") then "source"
    else "build"

  /** A `scholarchain-build-provenance-v1` record of `inputs` and the CURRENT class-root files,
    * written into the hadoop root; returns its bytes.
    */
  def writeRecord(
      roots: Roots,
      inputs: Map[String, String] = Inputs,
      managed: Vector[String] = Vector.empty,
      inputRoots: Vector[String] = BuildRecord.InputRoots
  ): Array[Byte] =
    def classRoot(project: String, marker: String, root: Path) = ujson.Obj(
      "project" -> project,
      "marker" -> marker,
      "files" -> ujson.Arr.from(files(root).toVector.sorted.map { (p, h) =>
        ujson.Obj("path" -> p, "sha256" -> h)
      })
    )
    val j = ujson.Obj(
      "schema" -> "scholarchain-build-provenance-v1",
      "project" -> "hadoop",
      "inputs" -> ujson.Arr.from(inputs.toVector.sorted.map { (p, text) =>
        val b = text.getBytes(UTF_8)
        ujson
          .Obj("path" -> p, "kind" -> kindOf(p), "gitBlobSha1" -> blobId(b), "sha256" -> sha256(b))
      }),
      "inputRoots" -> ujson.Arr.from(inputRoots.map(ujson.Str(_))),
      "buildPatterns" -> ujson.Obj(
        "exactFiles" -> ujson.Arr.from(BuildRecord.ExactFiles.map(ujson.Str(_))),
        "globs" -> ujson.Arr.from(BuildRecord.Globs.map { (d, s) =>
          ujson.Obj(
            "directory" -> d,
            "nameSuffix" -> s,
            "recursive" -> false,
            "glob" -> s"$d/*$s"
          )
        }),
        "rule" -> "test record"
      ),
      "managedInputs" -> ujson.Arr.from(managed.map(ujson.Str(_))),
      "classRoots" -> ujson.Arr(
        classRoot("core", CoreMarker, roots.core),
        classRoot("hadoop", HadoopMarker, roots.hadoop)
      )
    )
    val bytes = (ujson.write(j, indent = 2) + "\n").getBytes(UTF_8)
    Files.createDirectories(roots.record.getParent)
    Files.write(roots.record, bytes)
    bytes

  /** A verifier of `roots` with the real git. */
  def verifier(roots: Roots): BuildRecordVerifier = BuildRecordVerifier(Right(roots.executing))

  // ------------------------------------------------------------------ run configuration

  val exampleConfig: Path =
    TestSupport.repoRoot.resolve("modules/hadoop/conf/kdd2023-sample.run.conf")

  def runBlock(body: String): String =
    val example = Files.readString(exampleConfig, UTF_8)
    example.substring(0, example.indexOf("scholarchainHadoopRun")) + body

  /** A run configuration over generated multi-file inputs: (config file, input root). */
  def multiFileConfig(): (Path, Path) =
    val layout = MultiFileFixtures.split(64 * 1024)
    def rels(ps: Vector[Path]) =
      ps.map(p => "\"" + layout.root.relativize(p).toString + "\"").mkString("[", ", ", "]")
    val body =
      s"""scholarchainHadoopRun {
         |  runConfigVersion = 1
         |  dblp {
         |    route = sparql
         |    snapshot = "${PipelineFixtures.SampleSnapshot}"
         |    snapshotYear = ${PipelineFixtures.SampleSnapshotYear}
         |    works = ${rels(layout.works)}
         |    authorships = ${rels(layout.authorships)}
         |  }
         |  sources {
         |    openalex { snapshot = "${PipelineFixtures.OpenAlexSnapshot}", files = ${rels(
          layout.openalex
        )} }
         |    crossref { snapshot = "${PipelineFixtures.CrossrefSnapshot}", files = ${rels(
          layout.crossref
        )} }
         |    orcid { snapshot = "${PipelineFixtures.OrcidSnapshot}", files = ${rels(
          layout.orcid
        )} }
         |  }
         |}
         |""".stripMargin
    val conf = TestSupport.tempDir("prov-conf").resolve("run.conf")
    Files.writeString(conf, runBlock(body), UTF_8)
    (conf, layout.root)

  def args(config: Path, inputRoot: Path, out: Path, repo: Path): Vector[String] = Vector(
    "--config",
    config.toString,
    "--input-root",
    inputRoot.toString,
    "--out",
    out.toString,
    "--repo",
    repo.toString
  )
