import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, LinkOption, Path, StandardCopyOption, StandardOpenOption}
import java.security.MessageDigest
import java.time.Instant

import scala.collection.JavaConverters._

import org.scalafmt.sbt.ScalafmtPlugin.autoImport._
import sbt._
import sbt.Keys._
import sbt.nio.Keys.{allInputFiles, inputFileStamps}
import scholarchain.build.Ledger

/** ScholarChain build support (build-engineer). All module settings live in the root build.sbt and
  * here; no module-local build code exists or is allowed.
  */
object ScholarchainBuild {

  // ---------------------------------------------------------------- keys
  val scholarchainLedger =
    settingKey[Ledger.Loaded]("Dependency ledger as validated when the build was loaded")
  val ledgerCheck =
    taskKey[Unit]("Re-validate the ledger and fail if it changed since the build was loaded")
  val graphCheck =
    taskKey[Unit]("Fail unless projects, module directories and dependsOn edges match CLAUDE.md")
  val scalafmtVersionCheck =
    taskKey[Unit]("Fail unless .scalafmt.conf `version` equals the ledger scalafmt-core value")
  val pinsCheck =
    taskKey[Unit]("Fail if a ledger-pinned library resolves to a different version in this project")
  val markTestRun =
    taskKey[Unit](
      "Run every check gate, then write <root>/.claude/.last-test-run (only on success)"
    )

  // ---------------------------------------------------------------- graph (CLAUDE.md)
  final case class ModuleSpec(id: String, dir: String)

  /** Project IDs (human decision, Phase 2 rev3 evaluation): the seven module IDs below plus the
    * aggregate-only `root`. `sparkAnalytics` and `entityResolution` are sbt identifiers for the
    * `spark` and `entity-resolution` directories, not directory renames.
    */
  val Modules: Seq[ModuleSpec] = Seq(
    ModuleSpec("core", "core"),
    ModuleSpec("hadoop", "hadoop"),
    ModuleSpec("entityResolution", "entity-resolution"),
    ModuleSpec("sparkAnalytics", "spark"),
    ModuleSpec("storage", "storage"),
    ModuleSpec("rag", "rag"),
    ModuleSpec("services", "services")
  )
  val RootId = "root"

  /** The only allowed classpath edges (A -> B means A.dependsOn(B)). */
  val AllowedEdges: Map[String, Set[String]] = Map(
    "core" -> Set.empty,
    "hadoop" -> Set("core"),
    "entityResolution" -> Set("core"),
    "sparkAnalytics" -> Set("core"),
    "storage" -> Set("core"),
    "rag" -> Set("core"),
    "services" -> Set("core", "storage", "rag"),
    RootId -> Set.empty
  )

  // ---------------------------------------------------------------- dependencies (ledger only)
  object Deps {
    def scalaLibrary(l: Ledger.Loaded): ModuleID =
      "org.scala-lang" % "scala-library" % l(Ledger.ScalaLibrary)
    def munit(l: Ledger.Loaded): ModuleID =
      "org.scalameta" %% "munit" % l(Ledger.Munit) % Test
    def sparkSql(l: Ledger.Loaded): ModuleID =
      ("org.apache.spark" %% "spark-sql" % l(Ledger.SparkSql) % Provided)
        .cross(CrossVersion.for3Use2_13)
    def hadoopClient(l: Ledger.Loaded): Seq[ModuleID] = Seq(
      "org.apache.hadoop" % "hadoop-client-api" % l(Ledger.HadoopClientApi) % Provided,
      "org.apache.hadoop" % "hadoop-client-runtime" % l(Ledger.HadoopClientRuntime) % Provided,
      // hadoop-client-runtime 3.4.2 declares slf4j-api 1.7.36 (runtime); the ledger's 2.0.17 is
      // declared explicitly (higher version wins; no override, no exclusion needed).
      "org.slf4j" % "slf4j-api" % l(Ledger.Slf4jApi) % Provided
    )
    def slf4jApi(l: Ledger.Loaded): ModuleID =
      "org.slf4j" % "slf4j-api" % l(Ledger.Slf4jApi)
    // logback-classic 1.6.6 declares slf4j-api 2.0.19; without dependencyOverrides the ledger's
    // slf4j-api value can only win by excluding logback's transitive slf4j-api.
    def logbackClassic(l: Ledger.Loaded): ModuleID =
      ("ch.qos.logback" % "logback-classic" % l(Ledger.LogbackClassic) % Runtime)
        .exclude("org.slf4j", "slf4j-api")
    // Phase 3 (human ruling): core owns the wire types and the serialization and configuration
    // contracts, so both libraries are core Compile dependencies only; every other module gets
    // them transitively through its dependsOn(core).
    def upickle(l: Ledger.Loaded): ModuleID =
      "com.lihaoyi" %% "upickle" % l(Ledger.Upickle)
    def typesafeConfig(l: Ledger.Loaded): ModuleID =
      "com.typesafe" % "config" % l(Ledger.TypesafeConfig)
  }

  /** (ledger key, organization, artifact base name) for the resolved-version check. Several
    * artifacts may follow one key: ujson, upack, upickle-core and upickle-implicits are published
    * in the same uPickle release as upickle and must resolve at the Upickle ledger value.
    * com.lihaoyi:geny_3 is a separate release reached only transitively through uPickle; it is
    * pinned by its own ledger key (Geny, human ruling 2026-11-08) and checked here, without a
    * direct dependency or an override.
    */
  private val PinnedLibs: Seq[(String, String, String)] = Seq(
    (Ledger.Scala3Library, "org.scala-lang", "scala3-library"),
    (Ledger.ScalaLibrary, "org.scala-lang", "scala-library"),
    (Ledger.SparkSql, "org.apache.spark", "spark-sql"),
    (Ledger.HadoopClientApi, "org.apache.hadoop", "hadoop-client-api"),
    (Ledger.HadoopClientRuntime, "org.apache.hadoop", "hadoop-client-runtime"),
    (Ledger.Munit, "org.scalameta", "munit"),
    (Ledger.Slf4jApi, "org.slf4j", "slf4j-api"),
    (Ledger.LogbackClassic, "ch.qos.logback", "logback-classic"),
    (Ledger.Upickle, "com.lihaoyi", "upickle"),
    (Ledger.Upickle, "com.lihaoyi", "ujson"),
    (Ledger.Upickle, "com.lihaoyi", "upack"),
    (Ledger.Upickle, "com.lihaoyi", "upickle-core"),
    (Ledger.Upickle, "com.lihaoyi", "upickle-implicits"),
    (Ledger.TypesafeConfig, "com.typesafe", "config"),
    (Ledger.Geny, "com.lihaoyi", "geny")
  )
  private val CheckedConfigs = Set("compile", "runtime", "test", "provided", "optional")

  val SparkTestJavaOptions: Seq[String] = Seq(
    "java.lang",
    "java.lang.invoke",
    "java.lang.reflect",
    "java.io",
    "java.net",
    "java.nio",
    "java.util",
    "java.util.concurrent",
    "java.util.concurrent.atomic",
    "java.util.regex",
    "sun.nio.ch",
    "sun.nio.cs",
    "sun.security.action",
    "sun.util.calendar"
  ).map(p => s"--add-opens=java.base/$p=ALL-UNNAMED") ++ Seq(
    "-Djdk.reflect.useDirectMethodHandle=false",
    "-Dio.netty.tryReflectionSetAccessible=true"
  )

  def fail(msg: String): Nothing = throw new MessageOnlyException(msg)

  // ---------------------------------------------------------------- hadoop tests (Phase 4)
  // test-engineer's independent hadoop test tree (human ruling 2026-11-08):
  // <root>/tests/hadoop/src/test/{scala,resources}, added as extra unmanaged Test directories of
  // the existing `hadoop` project (no extra project, no new edge). hadoop's own tests stay in
  // modules/hadoop/src/test.
  def independentHadoopTestDir(kind: String): Def.Initialize[File] =
    independentTestDir("hadoop", kind)

  // test-engineer's independent test tree for one module: <root>/tests/<dir>/src/test/<kind>
  // (Phase 5 adds entity-resolution). The directory may be absent: sbt skips missing unmanaged
  // directories, and the build never creates anything under tests/**.
  def independentTestDir(dir: String, kind: String): Def.Initialize[File] =
    Def.setting((ThisBuild / baseDirectory).value / "tests" / dir / "src" / "test" / kind)

  // Forked hadoop test JVM limits: 1 GiB heap, exit on OutOfMemoryError, and java.io.tmpdir under
  // the module's target (ignored build output). The directory is created when the fork options
  // are computed, before the JVM starts; existing contents are never deleted.
  def hadoopTestJavaOptionsTask: Def.Initialize[Task[Seq[String]]] = Def.task {
    val tmp = target.value / "test-tmp"
    IO.createDirectory(tmp)
    Seq("-Xmx1g", "-XX:+ExitOnOutOfMemoryError", s"-Djava.io.tmpdir=${tmp.getAbsolutePath}")
  }

  /** Forked hadoop run/runMain JVM limits (human authorization HA8, item 5): the same caps as the
    * hadoop test JVM (1 GiB heap, exit on OutOfMemoryError) and java.io.tmpdir under
    * <module>/target/run-tmp (ignored build output), so Hadoop's default hadoop.tmp.dir
    * (${java.io.tmpdir}/hadoop-${user.name}) stays inside the module target. The directory is
    * created when the fork options are computed, before the JVM starts; existing contents are never
    * deleted.
    */
  def hadoopRunJavaOptionsTask: Def.Initialize[Task[Seq[String]]] = Def.task {
    val tmp = target.value / "run-tmp"
    IO.createDirectory(tmp)
    Seq("-Xmx1g", "-XX:+ExitOnOutOfMemoryError", s"-Djava.io.tmpdir=${tmp.getAbsolutePath}")
  }

  /** hadoop only (never ThisBuild/Global): Compile/run and Compile/runMain (entry point
    * scholarchain.hadoop.RunIngestion) fork a child JDK 17 JVM with hadoopRunJavaOptionsTask, the
    * build root as working directory, and stdin not connected. Both use Compile/fullClasspath, so
    * the Provided Hadoop client jars (and slf4j-api) are on the local run classpath only (the
    * default Runtime classpath excludes Provided); assembly still excludes them. A nonzero child
    * exit fails the command. Hadoop tests are unchanged.
    */
  def hadoopRunForkSettings: Seq[Setting[_]] = Seq(
    Compile / run / fork := true,
    Compile / run / javaOptions ++= hadoopRunJavaOptionsTask.value,
    forkInBuildRoot(Compile / run / forkOptions),
    Compile / run / connectInput := false,
    Compile / run := Defaults
      .runTask(Compile / fullClasspath, Compile / run / mainClass, Compile / run / runner)
      .evaluated,
    Compile / runMain := Defaults
      .runMainTask(Compile / fullClasspath, Compile / run / runner)
      .evaluated
  )

  // ---------------------------------------------------------------- hadoop build record (HA9)
  /** Build record `scholarchain-build-provenance-v1` (human authorization HA9, item 1; contract:
    * successor candidate c6 plan, "Build record scholarchain-build-provenance-v1").
    *
    * What it is: a statement by the build of what it compiled and packaged for the hadoop entry
    * point (scholarchain.hadoop.RunIngestion) and its dependency core. It lists every input file
    * (core and hadoop Compile unmanaged sources and resources, plus the build definition files
    * described by `buildPatterns`) with its git blob id and SHA-256, the managed (generated) inputs
    * (expected empty), and every regular file of the core and hadoop Compile class directories with
    * its SHA-256. It is written to `<hadoop Compile classDirectory>/META-INF/scholarchain/
    * build-provenance-hadoop.json` (so it travels with the classes, the run classpath and the
    * assembly jar). The JSON is deterministic: UTF-8, keys sorted, arrays sorted by path
    * (String.compareTo), no timestamp; the file is rewritten only when its bytes change.
    *
    * What it is not: it proves nothing on its own. Anyone with write access to the class directory
    * can forge it together with matching classes, and an extra stale file left in a class directory
    * is recorded as found (the record states what is there, not that it derives from the inputs).
    * It becomes evidence only when hadoop-engineer's run-time verification (modules/hadoop,
    * scholarchain.hadoop.RunIngestion / CodeProvenance) checks it against the bytes of the
    * executing class directories and against the git objects at `--repo` HEAD.
    *
    * When: hadoop's `Compile / products` is redefined to write the record after the previous
    * definition (hadoop compile + copyResources) and core's `Compile / products` (core compile +
    * copyResources) have finished, and before it returns. Everything that consumes hadoop's
    * compiled classes reaches them through that task: exportedProducts -> Compile/Runtime/Test
    * fullClasspath (run, runMain, test, check) and assembly / packageBin mappings.
    *
    * Which definition and bytes are recorded (review rounds 8 and 8b). The record task FAILS, so
    * products, run, runMain, test, check and assembly fail, in each of these cases (checked in this
    * order):
    *   1. Session settings: the session has settings added with `set`, `++` or any other session
    *      append. They change what is compiled without changing any recorded file, so a record is
    *      never written for such a session; `reload` (or `session clear-all`) first.
    *   2. sbt version: the running sbt differs from `sbt.version` in project/build.properties (a
    *      changed sbt.version needs an sbt restart; `reload` does not change it).
    *   3. Ledger: a fresh read of the ledger must have the sha256 of `scholarchainLedger` (as
    *      markTestRun checks).
    *   4. Build definition: sbt compiles with the definition it LOADED, not the files on disk. The
    *      build-definition files are hashed when the build is loaded
    *      (`scholarchainBuildDefinitionAtLoad`, one capture per loaded build, refreshed by every
    *      `reload`), and the record lists those load-time digests. At record time the files are
    *      hashed again; the set of paths and every digest must be equal. This guards edits on disk
    *      after the load. (The capture is kept when `set` re-evaluates settings, so that a `set`
    *      cannot refresh it from edited files; any `set` already fails check 1.)
    *   5. Sources and resources: hashed BEFORE compilation by `scholarchainInputDigests` in core
    *      and hadoop (see buildProvenanceInputSettings), hashed again at record time from the
    *      source and resource lists compilation used; the set and every digest must be equal. The
    *      record lists the pre-compilation digests.
    * Messages for 1-5 come from the *Mismatch functions;
    * `hadoop/scholarchainBuildProvenanceSelfTest` (hidden) checks each against its exact text with
    * synthetic stale values. The global onChangedBuildSource policy is not changed.
    *
    * Also fails (never skips) when an input or class file is outside the build root, is a symbolic
    * link or lies under one, a source/resource input is outside `inputRoots`, a build file named in
    * `exactFiles` is missing, a path occurs twice, a marker class is missing, or a hadoop resource
    * would be copied onto the record path.
    */
  val scholarchainBuildDefinitionAtLoad =
    settingKey[BuildProvenance.BuildDefinitionAtLoad](
      "Digests of the build-definition files, captured when sbt loaded the build (build record)"
    )
  val scholarchainInputDigests =
    taskKey[Seq[BuildProvenance.InputDigest]](
      "Digests of this project's Compile unmanaged sources and resources, taken before compiling"
    )
  val scholarchainBuildProvenanceSelfTest =
    taskKey[Unit]("Check the build-record failure messages against synthetic stale values")
      .withRank(KeyRanks.Invisible)

  /** core and hadoop: hash the Compile unmanaged sources and resources BEFORE anything reads them.
    *   - The file lists come from `unmanagedSources / allInputFiles` and `unmanagedResources /
    *     allInputFiles` (the same fileInputs and filters as unmanagedSources/unmanagedResources,
    *     but taken before stamping; `unmanagedSources` itself depends on its inputFileStamps, so
    *     using it here would make the ordering below cyclic).
    *   - `unmanagedSources / inputFileStamps` and `unmanagedResources / inputFileStamps` (zinc's
    *     change detection and the stamp cache), and therefore unmanagedSources, unmanagedResources,
    *     sources, resources, compileIncremental and copyResources, depend on
    *     `scholarchainInputDigests`, so it has finished before any of them reads an input file.
    *     `Compile / sources` and `Compile / resources` also depend on it directly.
    *   - At record time the files are hashed again from unmanagedSources/unmanagedResources (the
    *     lists compilation used); a different list or digest fails the record.
    *   - Consequence (fail closed): core's settings include this, so EVERY project that compiles
    *     core (all modules) fails when a core Compile input is a symbolic link, lies below one, is
    *     outside the build root or outside `inputRoots`, not only the hadoop record.
    * Within one command the task runs once, so the record task sees the same values.
    */
  def buildProvenanceInputSettings: Seq[Setting[_]] = Seq(
    Compile / scholarchainInputDigests := BuildProvenance.inputDigests(
      (ThisBuild / baseDirectory).value,
      (Compile / unmanagedSources / allInputFiles).value.map(_.toFile),
      (Compile / unmanagedResources / allInputFiles).value.map(_.toFile),
      thisProject.value.id
    ),
    Compile / unmanagedSources / inputFileStamps :=
      (Compile / unmanagedSources / inputFileStamps)
        .dependsOn(Compile / scholarchainInputDigests)
        .value,
    Compile / unmanagedResources / inputFileStamps :=
      (Compile / unmanagedResources / inputFileStamps)
        .dependsOn(Compile / scholarchainInputDigests)
        .value,
    Compile / sources := (Compile / sources).dependsOn(Compile / scholarchainInputDigests).value,
    Compile / resources :=
      (Compile / resources).dependsOn(Compile / scholarchainInputDigests).value
  )

  def hadoopBuildProvenanceSettings(core: Project): Seq[Setting[_]] = {
    val coreRef = LocalProject(core.id)
    buildProvenanceInputSettings ++ Seq(
      scholarchainBuildDefinitionAtLoad := BuildProvenance.BuildDefinitionAtLoad
        .capture((ThisBuild / baseDirectory).value, loadedBuild.value),
      scholarchainBuildProvenanceSelfTest :=
        BuildProvenance.selfTest((ThisBuild / baseDirectory).value, streams.value.log),
      Compile / products := {
        // Previous definition: hadoop compile + copyResources, returns the product directories.
        val ps = (Compile / products).value
        Def.unit((Compile / compile).value)
        val hadoopCopied = (Compile / copyResources).value
        Def.unit((coreRef / Compile / products).value)
        Def.unit((coreRef / Compile / compile).value)
        Def.unit((coreRef / Compile / copyResources).value)
        val session = Project.extract(state.value).session
        BuildProvenance.write(
          BuildProvenance.Inputs(
            root = (ThisBuild / baseDirectory).value,
            sessionAppendCount = session.append.values.map(_.size).sum,
            sessionRawAppendCount = session.rawAppend.size,
            runningSbtVersion = sbtVersion.value,
            preCompileInputs = (coreRef / Compile / scholarchainInputDigests).value ++
              (Compile / scholarchainInputDigests).value,
            buildAtLoad = scholarchainBuildDefinitionAtLoad.value,
            loadedLedgerSha256 = (ThisBuild / scholarchainLedger).value.sha256,
            coreSources = (coreRef / Compile / unmanagedSources).value,
            coreResources = (coreRef / Compile / unmanagedResources).value,
            hadoopSources = (Compile / unmanagedSources).value,
            hadoopResources = (Compile / unmanagedResources).value,
            managed = (coreRef / Compile / managedSources).value ++
              (coreRef / Compile / managedResources).value ++
              (Compile / managedSources).value ++ (Compile / managedResources).value,
            coreClassDir = (coreRef / Compile / classDirectory).value,
            hadoopClassDir = (Compile / classDirectory).value,
            hadoopResourceTargets = hadoopCopied.map(_._2)
          ),
          streams.value.log
        )
        ps
      }
    )
  }

  object BuildProvenance {
    val Schema = "scholarchain-build-provenance-v1"
    val ProjectName = "hadoop"
    val RecordRelPath = "META-INF/scholarchain/build-provenance-hadoop.json"
    val InputRoots: Seq[String] = Seq(
      "modules/core/src/main/scala",
      "modules/core/src/main/resources",
      "modules/hadoop/src/main/scala",
      "modules/hadoop/src/main/resources"
    ).sorted
    // Deviation from the plan text (which names scholarchain/core/id/RunId.class): RunId is a
    // Scala 3 top-level opaque type, so no RunId.class exists; the JVM class of the companion
    // object scholarchain.core.id.RunId (what `RunId.getClass` returns) is the marker.
    val CoreMarker = "scholarchain/core/id/RunId$package$RunId$.class"
    val HadoopMarker = "scholarchain/hadoop/RunIngestion.class"

    /** Build-definition inputs: these exact files, plus every regular file directly in `project` or
      * directly in `project/project` (the meta-build, for example the ledger parser
      * project/project/Ledger.scala; orchestrator decision, HA9 item 1), not in a further
      * subdirectory, whose name ends with `.sbt` or `.scala`.
      */
    val BuildExactFiles: Seq[String] =
      Seq("build.sbt", "project/build.properties", "dependency-ledger/versions.properties").sorted
    val BuildGlobs: Seq[(String, String)] = Seq(
      "project" -> ".sbt",
      "project" -> ".scala",
      "project/project" -> ".sbt",
      "project/project" -> ".scala"
    )
    val BuildRule: String =
      "a path is a build input iff it equals one of exactFiles, or it is <directory>/<name> for " +
        "one entry of globs where <name> contains no '/' and ends with nameSuffix " +
        "(case-sensitive, '/'-separated, relative to the build root)"

    final case class InputDigest(path: String, kind: String, gitBlobSha1: String, sha256: String)

    /** Build-definition digests captured when sbt loaded the build. `captureId` (System.nanoTime at
      * capture) only identifies the capture in log lines; it is not part of the record.
      */
    final case class BuildDefinitionAtLoad(
        captureId: Long,
        digests: Either[String, Seq[InputDigest]]
    )

    object BuildDefinitionAtLoad {
      private var last: Option[(java.lang.ref.WeakReference[AnyRef], BuildDefinitionAtLoad)] = None

      /** Hashes the build-definition files once per loaded build. sbt re-evaluates every setting on
        * `set` without re-reading build files, but keeps the same LoadedBuild object; `reload`
        * creates a new one. Keying the capture on that object's identity keeps the load-time
        * digests across `set` and refreshes them on every (re)load. Errors are kept (Left) and fail
        * the record task, never the build load.
        */
      def capture(root: File, loadedBuild: AnyRef): BuildDefinitionAtLoad = synchronized {
        last match {
          case Some((ref, v)) if ref.get eq loadedBuild => v
          case _                                        =>
            val digests =
              try Right(buildDefinitionDigests(root))
              catch {
                case e: MessageOnlyException => Left(e.getMessage)
                case e: java.io.IOException  => Left(e.toString)
              }
            val v = BuildDefinitionAtLoad(System.nanoTime, digests)
            last = Some((new java.lang.ref.WeakReference[AnyRef](loadedBuild), v))
            v
        }
      }
    }

    final case class Inputs(
        root: File,
        sessionAppendCount: Int,
        sessionRawAppendCount: Int,
        runningSbtVersion: String,
        preCompileInputs: Seq[InputDigest],
        buildAtLoad: BuildDefinitionAtLoad,
        loadedLedgerSha256: String,
        coreSources: Seq[File],
        coreResources: Seq[File],
        hadoopSources: Seq[File],
        hadoopResources: Seq[File],
        managed: Seq[File],
        coreClassDir: File,
        hadoopClassDir: File,
        hadoopResourceTargets: Seq[File]
    )

    private val NoFollow = LinkOption.NOFOLLOW_LINKS

    // Minimal deterministic JSON (objects render with sorted keys).
    sealed trait J
    final case class JStr(s: String) extends J
    final case class JBool(b: Boolean) extends J
    final case class JArr(items: Seq[J]) extends J
    final case class JObj(fields: Seq[(String, J)]) extends J

    private def quote(s: String): String = {
      val b = new StringBuilder("\"")
      s.foreach {
        case '"'          => b ++= "\\\""
        case '\\'         => b ++= "\\\\"
        case '\n'         => b ++= "\\n"
        case '\r'         => b ++= "\\r"
        case '\t'         => b ++= "\\t"
        case c if c < ' ' => b ++= f"\\u${c.toInt}%04x"
        case c            => b += c
      }
      b += '"'
      b.toString
    }

    def render(j: J, indent: String = ""): String = {
      val in = indent + "  "
      j match {
        case JStr(s)                      => quote(s)
        case JBool(v)                     => v.toString
        case JArr(items) if items.isEmpty => "[]"
        case JArr(items)                  =>
          items.map(in + render(_, in)).mkString("[\n", ",\n", "\n" + indent + "]")
        case JObj(fields) if fields.isEmpty => "{}"
        case JObj(fields)                   =>
          val keys = fields.map(_._1)
          if (keys.distinct.size != keys.size) fail(s"build record: duplicate JSON key in $keys")
          fields
            .sortBy(_._1)
            .map { case (k, v) => in + quote(k) + ": " + render(v, in) }
            .mkString("{\n", ",\n", "\n" + indent + "}")
      }
    }

    private def hex(bytes: Array[Byte]): String = bytes.map(b => f"${b & 0xff}%02x").mkString

    /** (git blob id, sha256) of a regular file, streamed once. The git blob id is the SHA-1 of
      * `"blob " + byteLength + NUL + bytes`, computed here (git is never called).
      */
    def digests(p: Path): (String, String) = {
      val size = Files.size(p)
      val sha1 = MessageDigest.getInstance("SHA-1")
      val sha256 = MessageDigest.getInstance("SHA-256")
      sha1.update(s"blob $size".getBytes(StandardCharsets.US_ASCII))
      sha1.update(0.toByte)
      val in = Files.newInputStream(p, NoFollow)
      var total = 0L
      try {
        val buf = new Array[Byte](65536)
        var n = in.read(buf)
        while (n >= 0) {
          sha1.update(buf, 0, n)
          sha256.update(buf, 0, n)
          total += n
          n = in.read(buf)
        }
      } finally in.close()
      if (total != size) fail(s"build record: $p changed while it was hashed")
      (hex(sha1.digest()), hex(sha256.digest()))
    }

    private def segments(rel: Path): String = rel.iterator.asScala.map(_.toString).mkString("/")

    /** Repository-relative '/'-separated path of a regular, non-symlink file below the root, with
      * no symbolic link on the way from the root (git does not follow symlinked directories).
      */
    private def inputPath(root: Path, realRoot: Path, f: File, what: String): String = {
      val p = f.toPath.toAbsolutePath.normalize
      if (!p.startsWith(root) || p == root)
        fail(s"build record: $what $p lies outside the build root $root")
      val rel = root.relativize(p)
      if (Files.isSymbolicLink(p)) fail(s"build record: $what $p is a symbolic link")
      if (!Files.isRegularFile(p, NoFollow)) fail(s"build record: $what $p is not a regular file")
      if (p.toRealPath() != realRoot.resolve(rel))
        fail(s"build record: $what $p lies below a symbolic link (resolves to ${p.toRealPath()})")
      segments(rel)
    }

    private def digest(root: Path, realRoot: Path, f: File, kind: String, what: String) = {
      val rel = inputPath(root, realRoot, f, what)
      val (blob, sha) = digests(root.resolve(rel))
      InputDigest(rel, kind, blob, sha)
    }

    /** Digests of one project's Compile unmanaged sources and resources (sorted by path). Each must
      * be a regular file inside the build root and below one of `inputRoots`.
      */
    def inputDigests(
        buildRoot: File,
        sources: Seq[File],
        resources: Seq[File],
        project: String
    ): Seq[InputDigest] = {
      val root = buildRoot.toPath.toAbsolutePath.normalize
      val realRoot = root.toRealPath()
      val ds = sources.map(digest(root, realRoot, _, "source", s"$project source")) ++
        resources.map(digest(root, realRoot, _, "resource", s"$project resource"))
      ds.foreach { d =>
        if (!InputRoots.exists(r => d.path.startsWith(r + "/")))
          fail(
            s"build record: ${d.kind} input ${d.path} is outside inputRoots " +
              InputRoots.mkString(", ")
          )
      }
      ds.sortBy(_.path)
    }

    /** Digests of the build-definition files selected by `BuildExactFiles` and `BuildGlobs`. */
    def buildDefinitionDigests(buildRoot: File): Seq[InputDigest] = {
      val root = buildRoot.toPath.toAbsolutePath.normalize
      val realRoot = root.toRealPath()
      val exact = BuildExactFiles.map { rel =>
        val f = root.resolve(rel).toFile
        if (!Files.exists(f.toPath, NoFollow)) fail(s"build record: build file $rel is missing")
        f
      }
      val globbed = BuildGlobs.flatMap { case (dir, suffix) =>
        val d = root.resolve(dir)
        if (!Files.isDirectory(d, NoFollow)) Nil
        else {
          val ls = Files.list(d)
          try
            ls.iterator.asScala.toVector
              .filter(p => p.getFileName.toString.endsWith(suffix))
              .filter(p => Files.isSymbolicLink(p) || !Files.isDirectory(p, NoFollow))
              .map(_.toFile)
          finally ls.close()
        }
      }
      (exact ++ globbed).map(digest(root, realRoot, _, "build", "build file")).sortBy(_.path)
    }

    /** None when both lists name the same paths with identical entries, else a description. */
    def difference(expected: Seq[InputDigest], actual: Seq[InputDigest]): Option[String] = {
      val e = expected.map(d => d.path -> d).toMap
      val a = actual.map(d => d.path -> d).toMap
      val parts = Seq(
        "changed" -> (e.keySet & a.keySet).filter(k => e(k) != a(k)),
        "added" -> (a.keySet -- e.keySet),
        "removed" -> (e.keySet -- a.keySet)
      ).collect { case (label, ps) if ps.nonEmpty => s"$label: ${ps.toSeq.sorted.mkString(", ")}" }
      if (parts.isEmpty && expected.size == e.size && actual.size == a.size) None
      else if (parts.isEmpty) Some("a path is listed twice")
      else Some(parts.mkString("; "))
    }

    // ------------------------------------------------ record-time checks (exact failure messages)
    val ReloadHint: String = "The classes are compiled with the build definition sbt loaded, not " +
      "the files on disk. Run `reload`, then retry."

    def sessionMismatch(appended: Int, raw: Int): Option[String] =
      if (appended == 0 && raw == 0) None
      else
        Some(
          s"build record: the session has settings added with set/++ that are not in the build " +
            s"files ($appended set, $raw ++/raw); run `reload` (or `session clear-all`), then retry."
        )

    def sbtVersionMismatch(running: String, declared: Option[String]): Option[String] =
      declared match {
        case Some(v) if v == running => None
        case Some(v)                 =>
          Some(
            s"build record: sbt $running is running but project/build.properties declares " +
              s"sbt.version=$v; restart sbt (a reload does not change the running sbt version), " +
              "then retry."
          )
        case None =>
          Some(
            "build record: project/build.properties declares no sbt.version; fix it and restart " +
              "sbt, then retry."
          )
      }

    def ledgerMismatch(loadedSha256: String, nowSha256: String): Option[String] =
      if (loadedSha256 == nowSha256) None
      else
        Some(
          s"build record: the dependency ledger changed since sbt loaded the build (loaded sha256 " +
            s"$loadedSha256, now $nowSha256). $ReloadHint"
        )

    def buildDefinitionMismatch(atLoad: Seq[InputDigest], now: Seq[InputDigest]): Option[String] =
      difference(atLoad, now).map { d =>
        s"build record: the build definition changed since sbt loaded it ($d). $ReloadHint"
      }

    def inputMismatch(preCompile: Seq[InputDigest], now: Seq[InputDigest]): Option[String] =
      difference(preCompile, now).map { d =>
        s"build record: source or resource inputs changed while core/hadoop were compiled ($d). " +
          "Re-run the command so that compilation and the record see the same bytes."
      }

    /** `sbt.version` from <root>/project/build.properties (None if absent or empty). */
    def declaredSbtVersion(buildRoot: File): Option[String] = {
      val f = buildRoot.toPath.resolve("project").resolve("build.properties")
      if (!Files.isRegularFile(f, NoFollow)) None
      else {
        val props = new java.util.Properties
        val in = Files.newInputStream(f, NoFollow)
        try props.load(in)
        finally in.close()
        Option(props.getProperty("sbt.version")).map(_.trim).filter(_.nonEmpty)
      }
    }

    /** Hidden self-test: each record-time check against its exact expected text, with synthetic
      * stale values (and the real build-definition digests on disk for check 4). Writes nothing.
      */
    def selfTest(buildRoot: File, log: Logger): Unit = {
      val z64 = "0" * 64
      val o64 = "1" * 64
      val reload = "The classes are compiled with the build definition sbt loaded, not the files " +
        "on disk. Run `reload`, then retry."
      val disk = buildDefinitionDigests(buildRoot)
      def staleBuildSbt =
        disk.map(d => if (d.path == "build.sbt") d.copy(sha256 = z64) else d)
      val withoutPlugins = disk.filterNot(_.path == "project/plugins.sbt")
      val a = InputDigest("modules/hadoop/src/main/scala/A.scala", "source", "a" * 40, "b" * 64)
      val b = InputDigest("modules/core/src/main/scala/B.scala", "source", "c" * 40, "d" * 64)
      val ledgerNow = loadLedger(buildRoot).sha256
      val inputsMsg = "build record: source or resource inputs changed while core/hadoop were " +
        "compiled ("
      val inputsEnd = "). Re-run the command so that compilation and the record see the same bytes."
      val cases: Seq[(String, Option[String], Option[String])] = Seq(
        ("session clean", sessionMismatch(0, 0), None),
        (
          "session set",
          sessionMismatch(1, 0),
          Some(
            "build record: the session has settings added with set/++ that are not in the build " +
              "files (1 set, 0 ++/raw); run `reload` (or `session clear-all`), then retry."
          )
        ),
        (
          "session ++",
          sessionMismatch(0, 3),
          Some(
            "build record: the session has settings added with set/++ that are not in the build " +
              "files (0 set, 3 ++/raw); run `reload` (or `session clear-all`), then retry."
          )
        ),
        ("sbt version equal", sbtVersionMismatch("1.13.0", Some("1.13.0")), None),
        (
          "sbt version differs",
          sbtVersionMismatch("1.13.0", Some("1.13.1")),
          Some(
            "build record: sbt 1.13.0 is running but project/build.properties declares " +
              "sbt.version=1.13.1; restart sbt (a reload does not change the running sbt " +
              "version), then retry."
          )
        ),
        (
          "sbt version missing",
          sbtVersionMismatch("1.13.0", None),
          Some(
            "build record: project/build.properties declares no sbt.version; fix it and restart " +
              "sbt, then retry."
          )
        ),
        ("ledger equal (disk)", ledgerMismatch(ledgerNow, loadLedger(buildRoot).sha256), None),
        (
          "ledger stale",
          ledgerMismatch(z64, o64),
          Some(
            s"build record: the dependency ledger changed since sbt loaded the build (loaded " +
              s"sha256 $z64, now $o64). $reload"
          )
        ),
        ("build definition equal (disk)", buildDefinitionMismatch(disk, disk), None),
        (
          "build file changed on disk",
          buildDefinitionMismatch(staleBuildSbt, disk),
          Some(
            "build record: the build definition changed since sbt loaded it (changed: build.sbt). " +
              reload
          )
        ),
        (
          "build file added on disk",
          buildDefinitionMismatch(withoutPlugins, disk),
          Some(
            "build record: the build definition changed since sbt loaded it (added: " +
              s"project/plugins.sbt). $reload"
          )
        ),
        (
          "build file removed on disk",
          buildDefinitionMismatch(disk, withoutPlugins),
          Some(
            "build record: the build definition changed since sbt loaded it (removed: " +
              s"project/plugins.sbt). $reload"
          )
        ),
        ("inputs equal", inputMismatch(Seq(a, b), Seq(b, a)), None),
        (
          "input changed",
          inputMismatch(Seq(a, b), Seq(a.copy(gitBlobSha1 = "e" * 40), b)),
          Some(inputsMsg + "changed: modules/hadoop/src/main/scala/A.scala" + inputsEnd)
        ),
        (
          "input added and removed",
          inputMismatch(Seq(a), Seq(b)),
          Some(
            inputsMsg + "added: modules/core/src/main/scala/B.scala; removed: " +
              "modules/hadoop/src/main/scala/A.scala" + inputsEnd
          )
        ),
        (
          "input kind changed",
          inputMismatch(Seq(a), Seq(a.copy(kind = "resource"))),
          Some(inputsMsg + "changed: modules/hadoop/src/main/scala/A.scala" + inputsEnd)
        )
      )
      val failures = cases.collect {
        case (name, got, want) if got != want => s"$name: expected $want, got $got"
      }
      cases.foreach { case (name, got, _) =>
        log.info(s"build record self-test: $name -> ${got.getOrElse("(no failure)")}")
      }
      if (failures.nonEmpty)
        fail(("build record self-test FAILED:" +: failures.map("  - " + _)).mkString("\n"))
      log.info(s"build record self-test: PASS (${cases.size} cases)")
    }

    private def classFiles(classDir: File, exclude: Option[String], what: String): Seq[J] = {
      val dir = classDir.toPath.toAbsolutePath.normalize
      if (!Files.isDirectory(dir)) fail(s"build record: $what class directory $dir is missing")
      val real = dir.toRealPath()
      val walk = Files.walk(real)
      val files =
        try {
          walk.iterator.asScala.toVector.flatMap { p =>
            val rel = segments(real.relativize(p))
            if (Files.isSymbolicLink(p))
              fail(s"build record: $what class directory contains a symbolic link: $rel")
            else if (Files.isDirectory(p, NoFollow) || exclude.contains(rel)) None
            else if (Files.isRegularFile(p, NoFollow)) Some(rel -> digests(p)._2)
            else fail(s"build record: $what class directory contains a non-regular file: $rel")
          }
        } finally walk.close()
      files.sortBy(_._1).map { case (rel, sha) =>
        JObj(Seq("path" -> JStr(rel), "sha256" -> JStr(sha)))
      }
    }

    private def classRoot(project: String, marker: String, classDir: File, files: Seq[J]): J = {
      val m = classDir.toPath.resolve(marker)
      if (!Files.isRegularFile(m, NoFollow))
        fail(s"build record: marker class $marker missing from $project classes ($classDir)")
      JObj(Seq("project" -> JStr(project), "marker" -> JStr(marker), "files" -> JArr(files)))
    }

    /** Computes the record and writes it if its bytes differ from the existing file. */
    def write(in: Inputs, log: Logger): File = {
      val root = in.root.toPath.toAbsolutePath.normalize
      val target = in.hadoopClassDir.toPath.toAbsolutePath.normalize.resolve(RecordRelPath)

      if (in.hadoopResourceTargets.exists(_.toPath.toAbsolutePath.normalize == target))
        fail(s"build record: a hadoop resource is copied onto the record path $RecordRelPath")

      // 1. No session settings (set, ++, other session appends).
      sessionMismatch(in.sessionAppendCount, in.sessionRawAppendCount).foreach(fail)
      // 2. The running sbt is the declared one.
      sbtVersionMismatch(in.runningSbtVersion, declaredSbtVersion(in.root)).foreach(fail)
      // 3. Ledger: a fresh read must equal the load-time ledger (as markTestRun checks).
      ledgerMismatch(in.loadedLedgerSha256, loadLedger(in.root).sha256).foreach(fail)

      // 4. Build definition: the load-time digests must equal the files on disk now.
      val buildAtLoad = in.buildAtLoad.digests match {
        case Right(ds) => ds
        case Left(err) =>
          fail(
            s"build record: the build-definition files could not be hashed at load ($err). " +
              "Fix the cause, run `reload`, then retry."
          )
      }
      val buildNow =
        try buildDefinitionDigests(in.root)
        catch {
          case e: MessageOnlyException =>
            fail(
              s"build record: the build definition changed since sbt loaded it " +
                s"(${e.getMessage}). $ReloadHint"
            )
        }
      buildDefinitionMismatch(buildAtLoad, buildNow).foreach(fail)

      // 5. Sources and resources: the pre-compilation digests must equal the files now, hashed
      // from the lists compilation used.
      val inputsNow =
        inputDigests(in.root, in.coreSources, in.coreResources, "core") ++
          inputDigests(in.root, in.hadoopSources, in.hadoopResources, "hadoop")
      inputMismatch(in.preCompileInputs, inputsNow).foreach(fail)

      val all = in.preCompileInputs ++ buildAtLoad
      val dups = all.groupBy(_.path).collect { case (p, xs) if xs.size > 1 => p }
      if (dups.nonEmpty)
        fail(s"build record: input listed twice: ${dups.toSeq.sorted.mkString(", ")}")

      val inputs = all.sortBy(_.path).map { d =>
        JObj(
          Seq(
            "path" -> JStr(d.path),
            "kind" -> JStr(d.kind),
            "gitBlobSha1" -> JStr(d.gitBlobSha1),
            "sha256" -> JStr(d.sha256)
          )
        )
      }

      val managed = in.managed
        .map { f =>
          val p = f.toPath.toAbsolutePath.normalize
          if (p.startsWith(root) && p != root) segments(root.relativize(p)) else p.toString
        }
        .distinct
        .sorted

      // Files that sbt does not treat as inputs but that lie under inputRoots (for example hidden
      // files, or non-.scala/.java files in a scala directory) would make the run-time check fail
      // if they are tracked in git; report them, do not fail the build.
      val inputSet = in.preCompileInputs.map(_.path).toSet
      InputRoots.foreach { r =>
        val d = root.resolve(r)
        if (Files.isDirectory(d, NoFollow)) {
          val walk = Files.walk(d)
          try
            walk.iterator.asScala
              .filter(p => !Files.isDirectory(p, NoFollow))
              .map(p => segments(root.relativize(p)))
              .filterNot(inputSet)
              .foreach(rel => log.warn(s"build record: $rel is under inputRoots but not an input"))
          finally walk.close()
        }
      }

      val coreFiles = classFiles(in.coreClassDir, None, "core")
      val hadoopFiles = classFiles(in.hadoopClassDir, Some(RecordRelPath), "hadoop")
      val record = JObj(
        Seq(
          "schema" -> JStr(Schema),
          "project" -> JStr(ProjectName),
          "inputs" -> JArr(inputs),
          "inputRoots" -> JArr(InputRoots.map(JStr)),
          "buildPatterns" -> JObj(
            Seq(
              "exactFiles" -> JArr(BuildExactFiles.map(JStr)),
              "globs" -> JArr(BuildGlobs.sorted.map { case (dir, suffix) =>
                JObj(
                  Seq(
                    "directory" -> JStr(dir),
                    "nameSuffix" -> JStr(suffix),
                    "recursive" -> JBool(false),
                    "glob" -> JStr(s"$dir/*$suffix")
                  )
                )
              }),
              "rule" -> JStr(BuildRule)
            )
          ),
          "managedInputs" -> JArr(managed.map(JStr)),
          "classRoots" -> JArr(
            Seq(
              classRoot("core", CoreMarker, in.coreClassDir, coreFiles),
              classRoot("hadoop", HadoopMarker, in.hadoopClassDir, hadoopFiles)
            )
          )
        )
      )
      val bytes = (render(record) + "\n").getBytes(StandardCharsets.UTF_8)

      if (
        Files.isSymbolicLink(target) || (Files.exists(target, NoFollow) &&
          !Files.isRegularFile(target, NoFollow))
      )
        fail(s"build record: $target exists and is not a regular file")
      val unchanged = Files.isRegularFile(target, NoFollow) &&
        java.util.Arrays.equals(Files.readAllBytes(target), bytes)
      val summary = s"${inputs.size} inputs, ${coreFiles.size} core and ${hadoopFiles.size} " +
        s"hadoop class-directory files, ${managed.size} managed inputs; build definition " +
        s"captured at load ${in.buildAtLoad.captureId}, unchanged on disk; inputs unchanged since " +
        "before compilation"
      if (unchanged) log.info(s"build record: unchanged $target ($summary)")
      else {
        val parent = target.getParent
        Files.createDirectories(parent)
        val tmp = Files.createTempFile(parent, ".build-provenance-", ".tmp")
        try {
          Files.write(tmp, bytes, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)
          // createTempFile makes the file owner-only (0600); give it the usual class-file mode.
          try
            Files.setPosixFilePermissions(
              tmp,
              java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--")
            )
          catch { case _: UnsupportedOperationException => () }
          Files.move(
            tmp,
            target,
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE
          )
        } finally Files.deleteIfExists(tmp)
        log.info(s"build record: wrote $target ($summary)")
      }
      target.toFile
    }
  }

  // One forked test group, so every hadoop suite runs in one JVM, serially, and the jobs' local
  // map/reduce concurrency is never multiplied across concurrently running groups.
  def requireSingleTestGroup(groups: Seq[Tests.Group]): Seq[Tests.Group] =
    if (groups.size <= 1) groups
    else fail(s"expected one forked test group, found: ${groups.map(_.name).mkString(", ")}")

  // ---------------------------------------------------------------- entity-resolution forks
  /** Child-JVM options for entityResolution's forked tests and runMain/run (human authorization
    * 2026-11-09): heap cap and exit on OutOfMemoryError. Not passed (deliberately): java.io.tmpdir
    * (the module's tests and mains keep the JVM default, as they had in-process), and the sbt
    * launcher's own properties (sbt.offline, user.home, sbt/ivy/coursier homes): the child resolves
    * nothing; it only runs an already-resolved classpath.
    *
    * Heap cap 2 GiB (human authorization HA15, item 1; was 1 GiB, as for hadoop's test JVM): the
    * opt-in real-input ER check ran out of memory at -Xmx1g while loading the real XML-route
    * integration inputs (216,322 match candidates, 84,110 block members). This is one bounded 2 GiB
    * attempt authorized by the human; no further increase without a new human decision. Applies to
    * entityResolution's forked tests and run/runMain only; hadoop (-Xmx1g), sparkAnalytics
    * (-Xmx1536m) and the sbt JVM are unchanged. Non-heap memory of this JVM is not capped by a
    * flag.
    */
  val ErForkJavaOptions: Seq[String] = Seq("-Xmx2g", "-XX:+ExitOnOutOfMemoryError")

  /** entityResolution only (never ThisBuild/Global):
    *   - Test: forked; one test group (requireSingleTestGroup), suites run serially in that one
    *     JVM, so the heap cap bounds the whole test run and suite order does not interleave;
    *   - Compile/run: forked; `runMain` uses `run / runner` (shown with `inspect`), so this covers
    *     run and runMain. A nonzero child exit (an uncaught exception exits 1) fails the command;
    *   - working directory: the build root (the directory in-process tests and runMain had),
    *     instead of the fork default (the module directory);
    *   - output: default outputStrategy (None), which the forked runner and the forked test runner
    *     send to the sbt log; stdin is not connected (connectInput false).
    */
  def erForkSettings: Seq[Setting[_]] = Seq(
    Test / fork := true,
    Test / javaOptions ++= ErForkJavaOptions,
    forkInBuildRoot(Test / forkOptions),
    Test / parallelExecution := false,
    Test / testForkedParallel := false,
    Test / testGrouping := requireSingleTestGroup((Test / testGrouping).value),
    Compile / run / fork := true,
    Compile / run / javaOptions ++= ErForkJavaOptions,
    forkInBuildRoot(Compile / run / forkOptions),
    Compile / run / connectInput := false
  )

  // ---------------------------------------------------------------- spark forks (Phase 6)
  /** Memory bounds of every forked sparkAnalytics JVM (tests and run/runMain), human ruling D8
    * (2026-11-11: heap <= 2 GiB per JVM, non-heap memory accounted for). Explicit caps:
    *   - heap 1536 MiB: room for local[2] Spark SQL on small fixtures and the pinned sample, while
    *     leaving the sbt JVM (2048 MiB heap) and OS headroom on a ~7.7 GiB machine;
    *   - metaspace 512 MiB (includes the compressed class space): Spark SQL, Scala 2.13 and Scala 3
    *     classes, plus Catalyst-generated classes;
    *   - code cache 192 MiB (the JDK 17 tiered default is 240 MiB);
    *   - direct (NIO / Netty) buffers 384 MiB;
    *   - thread stacks 1 MiB each (explicit; the Linux x64 default); GC worker threads capped at 2.
    * Not capped by a flag (estimate, UNVERIFIED): committed thread stacks, GC data structures and
    * other native allocations, ~250-400 MiB. Planned worst case per JVM: ~3.0 GiB.
    * ExitOnOutOfMemoryError ends the JVM on any OutOfMemoryError (heap, metaspace, direct).
    */
  val SparkForkMemoryOptions: Seq[String] = Seq(
    "-Xmx1536m",
    "-XX:MaxMetaspaceSize=512m",
    "-XX:ReservedCodeCacheSize=192m",
    "-XX:MaxDirectMemorySize=384m",
    "-Xss1m",
    "-XX:ParallelGCThreads=2",
    "-XX:ConcGCThreads=1",
    "-XX:+ExitOnOutOfMemoryError"
  )

  /** Spark local floor as JVM system properties. SparkConf (loadDefaults = true, the default for
    * SparkSession.builder) copies every `spark.*` system property; builder options still override
    * them. This is an EXPOSURE REDUCTION for local tests and local runs only (no UI, driver bound
    * to loopback, small parallelism, scratch under target). It is NOT remediation of R1, and the
    * zstd codec is NOT remediation of any advisory (R2 or other). R1-R7 remain open. spark.master
    * is deliberately not set: fixtures and mains choose local[2] themselves. spark.checkpoint.dir:
    * the key string is present in spark-core 4.1.1 (internal/config/package$); its start-up
    * behaviour is UNVERIFIED (no Spark run in this change). scholarchain.spark.checkpointDir
    * carries the same directory for code that sets the checkpoint directory explicitly.
    */
  def sparkLocalFloor(scratch: File): Seq[String] = {
    val local = scratch / "spark-local"
    val warehouse = scratch / "spark-warehouse"
    val checkpoint = scratch / "spark-checkpoint"
    Seq(local, warehouse, checkpoint).foreach(IO.createDirectory)
    Seq(
      s"-Djava.io.tmpdir=${scratch.getAbsolutePath}",
      "-Dspark.ui.enabled=false",
      "-Dspark.ui.showConsoleProgress=false",
      "-Dspark.driver.bindAddress=127.0.0.1",
      "-Dspark.driver.host=127.0.0.1",
      "-Dspark.default.parallelism=2",
      "-Dspark.sql.shuffle.partitions=2",
      "-Dspark.sql.session.timeZone=UTC",
      "-Dspark.io.compression.codec=zstd",
      s"-Dspark.local.dir=${local.getAbsolutePath}",
      s"-Dspark.sql.warehouse.dir=${warehouse.getAbsolutePath}",
      s"-Dspark.checkpoint.dir=${checkpoint.getAbsolutePath}",
      s"-Dscholarchain.spark.checkpointDir=${checkpoint.getAbsolutePath}",
      // Bounded status-store retention, identical to scholarchain.spark.StatusRetention.Defaults.
      // Spark retains up to 1000 SQL executions and their plan graphs even with the UI disabled;
      // this caused an intermittent test-JVM OutOfMemoryError (-Xmx1536m). These are static
      // SparkContext settings, so they are set here to apply to whichever harness creates the
      // session first in the shared fork. Diagnostics retention only; no heap change (D8).
      "-Dspark.sql.ui.retainedExecutions=50",
      "-Dspark.ui.retainedJobs=100",
      "-Dspark.ui.retainedStages=100",
      "-Dspark.ui.retainedTasks=5000",
      "-Dspark.ui.retainedDeadExecutors=10",
      // = StatusRetention.PlanStringLimit: bounds retained plan strings (107 MB plan string OOM).
      "-Dspark.sql.maxPlanStringLength=262144"
    )
  }

  /** Child-JVM options for one sparkAnalytics fork kind ("test" or "run"). The scratch directory
    * <module>/target/<kind>-tmp and its Spark subdirectories are created when the fork options are
    * computed, before the JVM starts; existing contents are never deleted (ignored build output).
    */
  private def sparkJavaOptionsTask(kind: String): Def.Initialize[Task[Seq[String]]] = Def.task {
    SparkTestJavaOptions ++ SparkForkMemoryOptions ++ sparkLocalFloor(target.value / s"$kind-tmp")
  }

  /** sparkAnalytics only (never ThisBuild/Global), mirroring erForkSettings:
    *   - Test: forked; one test group (requireSingleTestGroup); suites run serially in that one
    *     JVM; scratch <module>/target/test-tmp;
    *   - Compile/run and Compile/runMain: forked with the same memory and loopback bounds; scratch
    *     <module>/target/run-tmp; stdin not connected. Both use Compile/fullClasspath, so the
    *     Provided spark-sql is on the local run classpath (the default Runtime classpath excludes
    *     Provided); assembly still excludes it;
    *   - working directory: the build root (as for entityResolution), so a local integration main
    *     can take repository-relative paths.
    */
  def sparkForkSettings: Seq[Setting[_]] = Seq(
    Test / fork := true,
    Test / javaOptions ++= sparkJavaOptionsTask("test").value,
    forkInBuildRoot(Test / forkOptions),
    Test / parallelExecution := false,
    Test / testForkedParallel := false,
    Test / testGrouping := requireSingleTestGroup((Test / testGrouping).value),
    Compile / run / fork := true,
    Compile / run / javaOptions ++= sparkJavaOptionsTask("run").value,
    forkInBuildRoot(Compile / run / forkOptions),
    Compile / run / connectInput := false,
    Compile / run := Defaults
      .runTask(Compile / fullClasspath, Compile / run / mainClass, Compile / run / runner)
      .evaluated,
    Compile / runMain := Defaults
      .runMainTask(Compile / fullClasspath, Compile / run / runner)
      .evaluated
  )

  /** The same fork options, with the build root as the child's working directory. */
  private def forkInBuildRoot(key: TaskKey[ForkOptions]): Setting[Task[ForkOptions]] =
    key := key.value.withWorkingDirectory((ThisBuild / baseDirectory).value)

  // ---------------------------------------------------------------- settings
  def loadLedger(buildRoot: File): Ledger.Loaded =
    try Ledger.load(buildRoot)
    catch { case e: Ledger.LedgerException => fail(e.getMessage) }

  /** Per-module settings shared by all seven modules. */
  def scholarchainModuleSettings: Seq[Setting[_]] = Seq(
    libraryDependencies ++= {
      val l = (ThisBuild / scholarchainLedger).value
      Seq(Deps.scalaLibrary(l), Deps.munit(l))
    },
    scalacOptions ++= Seq(
      "-deprecation",
      "-feature",
      "-unchecked",
      "-Wunused:all",
      "-Xfatal-warnings",
      "-release",
      "17"
    ),
    javacOptions ++= Seq("--release", "17", "-Xlint:all", "-Werror"),
    publish / skip := true,
    pinsCheck := pinsCheckTask.value
  )

  // ---------------------------------------------------------------- checks
  def ledgerCheckTask: Def.Initialize[Task[Unit]] = Def.task {
    val loaded = (ThisBuild / scholarchainLedger).value
    val now = loadLedger((LocalRootProject / baseDirectory).value)
    if (now.sha256 != loaded.sha256)
      fail(
        s"dependency ledger changed since the build was loaded (loaded sha256 ${loaded.sha256}, " +
          s"now ${now.sha256}); run `reload` before `check`"
      )
    streams.value.log.info(
      s"ledgerCheck: ${now.entries.size} keys, exact key set, sha256 ${now.sha256} (unchanged since load)"
    )
  }

  def scalafmtVersionCheckTask: Def.Initialize[Task[Unit]] = Def.task {
    val l = (ThisBuild / scholarchainLedger).value
    val conf = (LocalRootProject / baseDirectory).value / ".scalafmt.conf"
    if (!conf.isFile) fail(s"$conf is missing")
    val VersionLine = """^version\s*=\s*"?([0-9A-Za-z.\-]+)"?\s*$""".r
    val found = IO.readLines(conf).collect { case VersionLine(v) => v }
    found match {
      case Seq(v) if v == l(Ledger.ScalafmtCore) =>
        streams.value.log.info(s"scalafmtVersionCheck: .scalafmt.conf version $v equals the ledger")
      case Seq(v) =>
        fail(
          s".scalafmt.conf version $v differs from ledger ${Ledger.ScalafmtCore}=${l(Ledger.ScalafmtCore)}"
        )
      case other =>
        fail(
          s".scalafmt.conf must contain exactly one top-level `version = ...` line, found ${other.size}"
        )
    }
  }

  def pinsCheckTask: Def.Initialize[Task[Unit]] = Def.task {
    val l = (ThisBuild / scholarchainLedger).value
    val report = update.value
    val id = thisProject.value.id
    val errs = for {
      cfg <- report.configurations if CheckedConfigs(cfg.configuration.name)
      mr <- cfg.modules if !mr.evicted
      (key, org, base) <- PinnedLibs
      m = mr.module
      if m.organization == org && (m.name == base || m.name == base + "_2.13" || m.name == base + "_3")
      if m.revision != l(key)
    } yield s"$id/${cfg.configuration.name}: ${m.organization}:${m.name}:${m.revision} != ledger $key=${l(key)}"
    if (errs.nonEmpty) fail(("pinsCheck failed:" +: errs.distinct.map("  - " + _)).mkString("\n"))
    streams.value.log.info(
      s"pinsCheck: $id resolves every ledger-pinned library at its ledger value"
    )
  }

  /** Edges are compared as full project references (build URI + project ID), so a project of
    * another build with the same ID never satisfies, or hides, a required local edge.
    */
  def graphCheckTask: Def.Initialize[Task[Unit]] = Def.task {
    val root = (LocalRootProject / baseDirectory).value.getCanonicalFile
    val build = thisProjectRef.value.build
    val allRefs = loadedBuild.value.allProjectRefs
    val projects = allRefs.filter(_._1.build == build)
    val deps = buildDependencies.value
    val errs = Vector.newBuilder[String]
    def local(id: String): ProjectRef = ProjectRef(build, id)
    def show(r: ProjectRef): String =
      if (r.build == build) r.project else s"${r.project} (build ${r.build})"

    allRefs.map(_._1.build).distinct.filter(_ != build).map(_.toString).sorted.foreach { b =>
      errs += s"unexpected build in the build graph: $b"
    }

    val ids = projects.map(_._1.project).toSet
    val expectedIds = Modules.map(_.id).toSet + RootId
    (expectedIds -- ids).toSeq.sorted.foreach(i => errs += s"missing project: $i")
    (ids -- expectedIds).toSeq.sorted.foreach(i => errs += s"unexpected project: $i")

    projects.foreach { case (ref, p) =>
      val expectedBase = Modules.find(_.id == ref.project) match {
        case Some(m) => root / "modules" / m.dir
        case None    => root
      }
      if (p.base.getCanonicalFile != expectedBase.getCanonicalFile)
        errs += s"${ref.project}: base ${p.base} != $expectedBase"
      val cp = deps.classpath.getOrElse(ref, Nil)
      cp.foreach { d =>
        if (d.configuration.isDefined)
          errs += s"${ref.project} -> ${show(d.project)}: configuration mapping ${d.configuration.get} not allowed"
      }
      val actual: Set[ProjectRef] = cp.map(_.project).toSet
      val allowed: Set[ProjectRef] =
        AllowedEdges.getOrElse(ref.project, Set.empty[String]).map(local)
      (actual -- allowed).toSeq
        .map(show)
        .sorted
        .foreach(t => errs += s"forbidden edge: ${ref.project} -> $t")
      (allowed -- actual).toSeq
        .map(show)
        .sorted
        .foreach(t => errs += s"missing edge: ${ref.project} -> $t")
      val agg: Set[ProjectRef] = deps.aggregate.getOrElse(ref, Nil).toSet
      val expectedAgg: Set[ProjectRef] =
        if (ref.project == RootId) Modules.map(m => local(m.id)).toSet else Set.empty
      if (agg != expectedAgg)
        errs += s"${ref.project}: aggregates ${agg.toSeq.map(show).sorted.mkString(",")} != " +
          expectedAgg.toSeq.map(show).sorted.mkString(",")
    }

    // Module-local build code has no owner: no *.sbt anywhere under modules/, no modules/<m>/project.
    val modulesDir = (root / "modules").toPath
    if (Files.isSymbolicLink(modulesDir)) errs += "modules/ must not be a symbolic link"
    else if (Files.isDirectory(modulesDir)) {
      val walk = Files.walk(modulesDir)
      try {
        walk.iterator().forEachRemaining { p =>
          val rel = modulesDir.relativize(p)
          val name =
            Option(p.getFileName).map(_.toString.toLowerCase(java.util.Locale.ROOT)).getOrElse("")
          if (name.endsWith(".sbt")) errs += s"module-local build code: modules/$rel"
          if (rel.getNameCount == 2 && name == "project")
            errs += s"module-local build code: modules/$rel"
        }
      } finally walk.close()
    }

    val all = errs.result()
    if (all.nonEmpty) fail(("graphCheck failed:" +: all.map("  - " + _)).mkString("\n"))
    streams.value.log.info(
      "graphCheck: " + AllowedEdges.toSeq
        .sortBy(_._1)
        .map { case (a, bs) =>
          s"$a -> {${bs.toSeq.sorted.mkString(",")}}"
        }
        .mkString("; ") + "; no module-local build code"
    )
  }

  /** All gates in order; the marker is written only if every gate succeeded. Safe to run on its
    * own. The final step re-reads the ledger itself (a fresh read inside the write step, not the
    * possibly cached `ledgerCheck` task result) and refuses to write if its bytes no longer match
    * the hash recorded when the build was loaded.
    */
  def markTestRunTask(modules: ScopeFilter): Def.Initialize[Task[Unit]] = Def.sequential(
    ledgerCheck,
    graphCheck,
    scalafmtVersionCheck,
    LocalRootProject / Compile / scalafmtSbtCheck,
    scalafmtCheckAll.all(modules),
    pinsCheck.all(modules),
    (Test / test).all(modules),
    Def.task {
      val loadedSha256 = (ThisBuild / scholarchainLedger).value.sha256
      MarkTestRun.write((LocalRootProject / baseDirectory).value, loadedSha256, streams.value.log)
    }
  )

  // ---------------------------------------------------------------- marker writer
  object MarkTestRun {
    val MarkerDir = ".claude"
    val MarkerName = ".last-test-run"
    private val NoFollow = LinkOption.NOFOLLOW_LINKS

    /** The only marker path markTestRun may write: <canonical build root>/.claude/.last-test-run.
      * Refuses (Left) when the root has no build.sbt, .claude is missing / a symlink / not a
      * directory / resolves elsewhere, or the marker is a symlink, not a regular file, or has more
      * than one hard link. markTestRun never creates .claude.
      */
    def resolveMarker(buildRoot: File): Either[String, Path] = {
      val root = buildRoot.toPath.toAbsolutePath.normalize.toRealPath()
      val dir = root.resolve(MarkerDir)
      val marker = dir.resolve(MarkerName)
      if (!Files.isRegularFile(root.resolve("build.sbt"), NoFollow))
        Left(s"$root has no regular build.sbt; not a ScholarChain build root")
      else if (Files.isSymbolicLink(dir)) Left(s"$dir is a symbolic link")
      else if (!Files.isDirectory(dir, NoFollow)) Left(s"$dir is missing or not a directory")
      else if (dir.toRealPath() != dir) Left(s"$dir resolves to ${dir.toRealPath()}")
      else if (Files.isSymbolicLink(marker)) Left(s"$marker is a symbolic link")
      else if (Files.exists(marker, NoFollow) && !Files.isRegularFile(marker, NoFollow))
        Left(s"$marker exists and is not a regular file")
      else if (Files.exists(marker, NoFollow) && nlink(marker) != 1)
        Left(s"$marker has ${nlink(marker)} hard links")
      else Right(marker)
    }

    private def nlink(p: Path): Int =
      try Files.getAttribute(p, "unix:nlink", NoFollow).asInstanceOf[Integer].intValue
      catch { case _: UnsupportedOperationException | _: IllegalArgumentException => -1 }

    /** Writes the marker only if (1) a fresh read of the ledger, performed here, still validates
      * and matches the load-time hash, and (2) the marker path is safe. The fresh read narrows, but
      * does not eliminate, the window for a concurrent ledger change: the file can still change
      * between this read and the write below.
      */
    def write(buildRoot: File, loadedLedgerSha256: String, log: Logger): Unit = {
      val now = loadLedger(buildRoot)
      if (now.sha256 != loadedLedgerSha256)
        fail(
          s"markTestRun refused to write the marker: dependency ledger changed during the run " +
            s"(loaded sha256 $loadedLedgerSha256, now ${now.sha256}); run `reload` and `check` again"
        )
      log.info(s"markTestRun: pre-write ledger re-validation passed (sha256 ${now.sha256})")
      writeMarker(buildRoot, log)
    }

    private def writeMarker(buildRoot: File, log: Logger): Unit = resolveMarker(buildRoot) match {
      case Left(reason)  => fail(s"markTestRun refused to write the marker: $reason")
      case Right(marker) =>
        val content = s"sbt check: PASS ${Instant.now()}\n".getBytes(StandardCharsets.US_ASCII)
        Files.write(
          marker,
          content,
          StandardOpenOption.CREATE,
          StandardOpenOption.TRUNCATE_EXISTING,
          StandardOpenOption.WRITE,
          NoFollow
        )
        log.info(s"markTestRun: wrote $marker")
    }
  }

  // ---------------------------------------------------------------- packaging (O1: build files only)
  /** Non-root runtime identity of the services image. These are the values the Phase 2 evaluation
    * observed in the staged Dockerfile (`useradd --system --uid 1001 --gid 0 demiourgos728`,
    * `USER 1001:0`), now set explicitly so a plugin default change cannot silently alter them. GID
    * 0 (root group, not root user) with group-readable files follows the OpenShift-style
    * arbitrary-UID convention the plugin uses; UID 1001 has no root privileges.
    */
  object ContainerUser {
    val Name = "demiourgos728"
    val Uid = "1001"
    val Group = "root"
    val Gid = "0"
  }

  /** JVM heap sizing for the services container, as a percentage of the container memory limit (JDK
    * 17 is container-aware by default, UseContainerSupport).
    *   - MaxRAMPercentage=75.0: heap may use at most 75% of the limit, leaving about 25% for
    *     non-heap memory: metaspace, code cache, thread stacks, GC data structures, direct (NIO)
    *     buffers and native libraries. The JDK default (25%) wastes most of a dedicated container;
    *     values near 100% invite the kernel OOM killer instead of a Java OutOfMemoryError.
    *   - InitialRAMPercentage=25.0: start with a moderate heap and grow on demand, so start-up does
    *     not commit three quarters of the limit at once.
    * Mechanism: `bashScriptExtraDefines` in the native-packager start script (addJava), not a
    * container environment variable. The options then belong to the services launcher only, are
    * visible in bin/scholarchain-services, do not leak into other JVMs in the image (as
    * JAVA_TOOL_OPTIONS would, with its "Picked up" stderr line), and can still be overridden per
    * deployment with `-J-XX:MaxRAMPercentage=..` container arguments, which the script adds after
    * these defines (the JVM keeps the last occurrence of a flag). JAVA_OPTS cannot override them:
    * the script places JAVA_OPTS before its own java_args. Limitation: with very small limits
    * (below ~512 MiB) 25% headroom may be too little for non-heap memory; not runtime-verified (no
    * image is built or run).
    */
  val ContainerJvmMemoryOptions: Seq[String] =
    Seq("-XX:InitialRAMPercentage=25.0", "-XX:MaxRAMPercentage=75.0")

  /** Runtime base image for services Docker staging, kept outside the dependency ledger.
    * eclipse-temurin:17.0.21_9-jre-noble; the generated Dockerfile pins the verified linux/amd64
    * platform-manifest digest. Limitations: the digest was verified from registry metadata only;
    * the image has not been pulled, built or run (not runtime-verified); no deployment target is
    * selected, and including the image here approves neither deployment nor image runtime.
    */
  object RuntimeImage {
    val Tag = "eclipse-temurin:17.0.21_9-jre-noble"
    val IndexDigest = "sha256:8ee89ca3f9eb6a931a2b2e8b2901a4af3554383f8077558e3631d49bb58cff1d"
    val LinuxAmd64ManifestDigest =
      "sha256:fb0da40063b0863508ee2b0fa4356fd911be73dd0f19b417d6b3dd2b1a5f59f8"
    val Reference: String = s"$Tag@$IndexDigest"
    val Platform = "linux/amd64"

    /** Exact linux/amd64 image: the verified platform-manifest digest (not the index digest). */
    val PlatformReference: String = s"$Tag@$LinuxAmd64ManifestDigest"

    /** FROM operand: platform flag and platform-manifest digest are in the Dockerfile itself. */
    val FromOperand: String = s"--platform=$Platform $PlatformReference"
  }
}
