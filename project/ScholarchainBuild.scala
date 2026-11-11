import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, LinkOption, Path, StandardOpenOption}
import java.time.Instant

import org.scalafmt.sbt.ScalafmtPlugin.autoImport._
import sbt._
import sbt.Keys._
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

  // One forked test group, so every hadoop suite runs in one JVM, serially, and the jobs' local
  // map/reduce concurrency is never multiplied across concurrently running groups.
  def requireSingleTestGroup(groups: Seq[Tests.Group]): Seq[Tests.Group] =
    if (groups.size <= 1) groups
    else fail(s"expected one forked test group, found: ${groups.map(_.name).mkString(", ")}")

  // ---------------------------------------------------------------- entity-resolution forks
  /** Child-JVM options for entityResolution's forked tests and runMain/run (human authorization
    * 2026-11-09): 1 GiB heap cap and exit on OutOfMemoryError, as for hadoop's test JVM. Not passed
    * (deliberately): java.io.tmpdir (the module's tests and mains keep the JVM default, as they had
    * in-process), and the sbt launcher's own properties (sbt.offline, user.home, sbt/ivy/coursier
    * homes): the child resolves nothing; it only runs an already-resolved classpath.
    */
  val ErForkJavaOptions: Seq[String] = Seq("-Xmx1g", "-XX:+ExitOnOutOfMemoryError")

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
