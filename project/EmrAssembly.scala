import java.io.{File, FileInputStream, FileOutputStream}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, StandardCopyOption}
import java.security.MessageDigest
import java.util.jar.{Attributes, JarEntry, JarFile, JarOutputStream, Manifest => JarManifest}

import scala.collection.JavaConverters._
import scala.util.control.NonFatal

import sbt._
import sbt.Keys._
import sbtassembly.{AssemblyPlugin, MergeStrategy}
import sbtassembly.AssemblyPlugin.{autoImport => A}

/** EMR deployment jar of sparkAnalytics (build-engineer; human authorization HA63, 2026-11-20).
  *
  * Target (human decision): EMR Serverless emr-spark-8.1.0 (Spark 4.1.1-amzn-0, Scala 2.13.17),
  * Java 17 selected at job level. Nothing here submits, uploads or runs anything on EMR.
  *
  *   - `sparkAnalytics/emrAssembly`: a second sbt-assembly 2.5.0 task. `Assembly.assemblyTask(key)`
  *     reads `key / assemblyOption`, `key / assemblyJarName`, `key / assemblyOutputPath`,
  *     `key / packageOptions`, `key / streams` and `key / test`, and the shared
  *     `assembly / fullClasspath` and `assembly / externalDependencyClasspath` (read from the 2.5.0
  *     bytecode). Every key-scoped input is set below under `emrAssembly`, so the existing
  *     `assembly` (and `packageJobs`) settings are not touched. Differences from `assembly`:
  *     org.scala-lang:scala-library is excluded (selected by module ID on the classpath; the
  *     cluster provides Scala 2.13.17); scala3-library_3 stays bundled; Spark/Hadoop stay Provided
  *     (not on the assembly classpath); merge strategy = the build.sbt module-info discards plus an
  *     explicit reference.conf concat; Main-Class scholarchain.spark.RunCollaborationAnalysis; jar
  *     <module target>/scholarchain-spark-emr-<version>.jar; no shading; no test run.
  *   - `sparkAnalytics/emrAssemblyCheck`: builds emrAssembly, inspects the jar with
  *     java.util.jar.JarFile and ALWAYS writes the deterministic report <module
  *     target>/emr-assembly-check.txt (also when an assertion, the inspection or the build fails),
  *     then fails on any FAIL. It is a mandatory checkpoint/release validation and is deliberately
  *     NOT part of `check` / markTestRun (human decision).
  *   - `sparkAnalytics/emrAssemblyCheckSelfTest`: the assertions on small synthetic jars (no
  *     compilation, no assembly). emrAssemblyCheck runs the same self-test and records it.
  *   - `sparkAnalytics/emrAssemblyNegativeControl`: applies the same assertions to the existing
  *     local `sparkAnalytics/assembly` jar (run that task first; this task does not build it) and
  *     passes only if they reject it because scala-library is bundled. Report: <module
  *     target>/emr-assembly-negative-control.txt.
  */
object EmrAssembly {

  val emrAssembly =
    taskKey[File]("EMR deployment jar of sparkAnalytics (scala-library excluded, Main-Class set)")
  val emrAssemblyCheck =
    taskKey[File]("Build emrAssembly, inspect it and write the deterministic check report")
  val emrAssemblyCheckSelfTest =
    taskKey[Unit]("Run the emrAssemblyCheck assertions on small synthetic jars")
  val emrAssemblyNegativeControl =
    taskKey[Unit]("Pass only if the emrAssemblyCheck assertions reject the local assembly jar")
  val emrAssemblyCheckInputs =
    taskKey[CheckInputs]("The EMR jar and the expectations emrAssemblyCheck applies to it")

  val MainClassName = "scholarchain.spark.RunCollaborationAnalysis"
  val ReportName = "emr-assembly-check.txt"
  val NegativeControlReportName = "emr-assembly-negative-control.txt"
  val SelfTestDirName = "emr-assembly-check-selftest"
  val ReportHeader = "scholarchain-emr-assembly-check v1"
  // Java 17 (human decision): class files must be at most major version 61.
  val MaxClassMajor = 61

  /** Classes of scala3-library_3 3.3.7 that scala-library 2.13.17 does not contain. Both jars were
    * listed from the build's coursier cache (2026-11-20): 562 and 2896 class entries, no common
    * class entry, so any scala3-library class proves the Scala 3 library is bundled. These three
    * are Scala 3 runtime types the compiler emits references to (lazy vals, CanEqual, derivation).
    */
  val Scala3LibraryClasses: Seq[String] =
    Seq("scala/runtime/LazyVals.class", "scala/CanEqual.class", "scala/deriving/Mirror.class")

  /** Entries of scala-library 2.13.17 that scala3-library_3 3.3.7 does not contain (same listing):
    * core 2.13 standard-library classes every Scala program needs, plus scala-library's root
    * library.properties. Any of them in the jar means scala-library was bundled. The check also
    * applies the complete derived set (every scala-library class not in scala3-library).
    */
  val ScalaLibrarySentinels: Seq[String] = Seq(
    "scala/Predef.class",
    "scala/Option.class",
    "scala/collection/immutable/List.class",
    "scala/runtime/BoxesRunTime.class",
    "library.properties"
  )

  /** uPickle 4.4.3: upickle_3, upickle-core_3 and ujson_3 (one class from each jar). */
  val UpickleClasses: Seq[String] =
    Seq("upickle/default.class", "upickle/core/Types.class", "ujson/Value.class")

  val ForbiddenPrefixes: Seq[String] = Seq(
    "org/apache/spark/",
    "org/apache/hadoop/",
    "com/fasterxml/jackson/",
    "org/apache/parquet/",
    "com/google/common/",
    "io/netty/",
    "org/slf4j/"
  )

  // ---------------------------------------------------------------- data

  /** What the jar must and must not contain. Entry names use '/' ("a/b/C.class"). */
  final case class Expectations(
      mainClass: String,
      required: Seq[(String, Seq[String])],
      requiredSets: Seq[(String, Set[String])],
      coreReferenceConf: String,
      forbiddenEntries: Seq[String],
      forbiddenSet: (String, Set[String]),
      forbiddenPrefixes: Seq[String],
      maxClassMajor: Int
  )

  final case class CheckInputs(jar: File, expectations: Expectations)

  /** One assertion. `id` is stable and used by the self-test; `detail` is report text. */
  final case class Check(id: String, pass: Boolean, detail: String)

  final case class Inspection(
      jarPath: String,
      sha256: String,
      size: Long,
      entries: Int,
      files: Int,
      mainClass: Option[String],
      majors: Seq[(Int, Int)],
      packages: Seq[(String, Int)],
      checks: Seq[Check]
  ) {
    def passed: Boolean = checks.forall(_.pass)
  }

  private def fail(msg: String): Nothing = throw new MessageOnlyException(msg)

  // ---------------------------------------------------------------- settings

  /** sparkAnalytics only. `core` is read (class directory, reference.conf); no dependsOn edge. */
  def settings(core: Project): Seq[Setting[_]] = {
    val coreRef = LocalProject(core.id)
    inTask(emrAssembly)(AssemblyPlugin.assemblyOptionSettings) ++ Seq(
      emrAssembly := sbtassembly.Assembly.assemblyTask(emrAssembly).value,
      emrAssembly / A.assemblyJarName := s"scholarchain-spark-emr-${version.value}.jar",
      emrAssembly / A.assemblyOutputPath :=
        target.value / (emrAssembly / A.assemblyJarName).value,
      // The tests belong to `check`; building the deployment jar never runs them.
      emrAssembly / test := {},
      emrAssembly / packageOptions := withMainClass((Compile / packageBin / packageOptions).value),
      emrAssembly / A.assemblyExcludedJars :=
        scalaLibraryEntries((A.assembly / fullClasspath).value),
      emrAssembly / A.assemblyMergeStrategy :=
        mergeStrategy((emrAssembly / A.assemblyMergeStrategy).value),
      emrAssemblyCheckInputs := CheckInputs(emrAssembly.value, expectationsTask(coreRef).value),
      emrAssemblyCheckSelfTest := {
        val errors = selfTest(target.value / SelfTestDirName)
        if (errors.nonEmpty)
          fail(("emrAssemblyCheckSelfTest failed:" +: errors.map("  - " + _)).mkString("\n"))
        streams.value.log.info(s"emrAssemblyCheckSelfTest: ${SelfTestCases.size} cases passed")
      },
      emrAssemblyCheck := {
        val log = streams.value.log
        val root = (LocalRootProject / baseDirectory).value
        val report = target.value / ReportName
        val selfTestDir = target.value / SelfTestDirName
        val inputs = emrAssemblyCheckInputs.result.value
        IO.delete(report)
        val selfCheck = selfTestCheck(selfTestDir)
        val (text, passed, cause) = inputs match {
          case Value(in) =>
            try {
              val i = inspect(in.jar, relPath(root, in.jar), in.expectations)
              val all = i.copy(checks = selfCheck +: i.checks)
              (render(all), all.passed, None)
            } catch {
              case NonFatal(e) =>
                val c = Check("inspect", pass = false, s"jar inspection failed: ${e.toString}")
                (renderUninspected(Seq(selfCheck, c)), false, None)
            }
          case Inc(incomplete) =>
            val c = Check("build", pass = false, "emrAssembly or its inputs failed (see sbt log)")
            (renderUninspected(Seq(selfCheck, c)), false, Some(incomplete))
        }
        writeAtomically(report, text)
        val shown = relPath(root, report)
        text.split('\n').foreach(l => log.info(s"emrAssemblyCheck: $l"))
        cause.foreach(c => throw c)
        if (!passed) fail(s"emrAssemblyCheck FAILED; report written to $shown")
        log.info(s"emrAssemblyCheck: PASS; report written to $shown")
        report
      },
      emrAssemblyNegativeControl := {
        val log = streams.value.log
        val root = (LocalRootProject / baseDirectory).value
        val jar = (A.assembly / A.assemblyOutputPath).value
        val exp = expectationsTask(coreRef).value
        val report = target.value / NegativeControlReportName
        IO.delete(report)
        if (!jar.isFile)
          fail(s"emrAssemblyNegativeControl: ${relPath(root, jar)} is missing; run assembly first")
        val i = inspect(jar, relPath(root, jar), exp)
        writeAtomically(report, render(i))
        val failed = i.checks.filterNot(_.pass).map(_.id).toSet
        val mustFail = Set("absent-entries", "absent-set")
        val shown = failed.toSeq.sorted.mkString(", ")
        if (i.passed || !mustFail.subsetOf(failed))
          fail(
            s"emrAssemblyNegativeControl FAILED: the local assembly jar must fail " +
              s"${mustFail.toSeq.sorted.mkString(" and ")}; failed checks: [$shown]"
          )
        log.info(s"emrAssemblyNegativeControl: PASS; local assembly jar rejected by [$shown]")
      }
    )
  }

  private def withMainClass(opts: Seq[PackageOption]): Seq[PackageOption] =
    opts.filterNot(_.isInstanceOf[Package.MainClass]) :+ Package.MainClass(MainClassName)

  private def isScalaLang(a: Attributed[File], name: String): Boolean =
    a.get(moduleID.key).exists(m => m.organization == "org.scala-lang" && m.name == name)

  private def single(cp: Seq[Attributed[File]], name: String): Attributed[File] = {
    val hits = cp.filter(isScalaLang(_, name))
    if (hits.size != 1)
      fail(s"emrAssembly: expected exactly one org.scala-lang:$name jar, found ${hits.size}")
    hits.head
  }

  /** The classpath entry of org.scala-lang:scala-library, chosen by module ID (fails if absent). */
  def scalaLibraryEntries(cp: Seq[Attributed[File]]): Seq[Attributed[File]] =
    Seq(single(cp, "scala-library"))

  /** As build.sbt's sparkAnalytics `assembly` strategy, plus an explicit reference.conf concat. */
  def mergeStrategy(fallback: String => MergeStrategy): String => MergeStrategy = { path =>
    if (path == "reference.conf") MergeStrategy.concat
    else if (isModuleInfo(path)) MergeStrategy.discard
    else fallback(path)
  }

  /** module-info.class at the root or below META-INF/versions/ (the build.sbt discard cases). */
  def isModuleInfo(path: String): Boolean = {
    val parts = path.split('/').toSeq
    val atRoot = parts == Seq("module-info.class")
    val versioned = parts.take(2) == Seq("META-INF", "versions") && parts.size > 2
    atRoot || (versioned && parts.last == "module-info.class")
  }

  private def expectationsTask(coreRef: ProjectReference): Def.Initialize[Task[Expectations]] =
    Def.task {
      val cp = (A.assembly / fullClasspath).value
      val coreClasses = classEntries((coreRef / Compile / classDirectory).value)
      val appClasses = classEntries((Compile / classDirectory).value)
      val coreConf = (coreRef / Compile / resourceDirectory).value / "reference.conf"
      if (!coreConf.isFile) fail(s"emrAssemblyCheck: core reference.conf is missing: $coreConf")
      val scalaLib = single(cp, "scala-library")
      val scala3Lib = single(cp, "scala3-library_3")
      val scalaLibVersion = scalaLib.get(moduleID.key).map(_.revision).getOrElse("?")
      val scalaLibOnly = jarClassEntries(scalaLib.data) -- jarClassEntries(scala3Lib.data)
      Expectations(
        mainClass = MainClassName,
        required = Seq(
          "application main class" -> Seq(MainClassName.replace('.', '/') + ".class"),
          "scala3-library" -> Scala3LibraryClasses,
          "uPickle" -> UpickleClasses,
          "geny" -> Seq("geny/Generator.class"),
          "Typesafe Config" -> Seq("com/typesafe/config/ConfigFactory.class")
        ),
        requiredSets = Seq(
          "sparkAnalytics classes" -> appClasses,
          "core classes" -> coreClasses
        ),
        coreReferenceConf = IO.read(coreConf, StandardCharsets.UTF_8),
        forbiddenEntries = ScalaLibrarySentinels,
        forbiddenSet =
          s"scala-library $scalaLibVersion classes not in scala3-library" -> scalaLibOnly,
        forbiddenPrefixes = ForbiddenPrefixes,
        maxClassMajor = MaxClassMajor
      )
    }

  // ---------------------------------------------------------------- inspection

  def classEntries(dir: File): Set[String] =
    if (!dir.isDirectory) Set.empty
    else {
      val base = dir.toPath
      val walk = Files.walk(base)
      try {
        val classes = walk.iterator.asScala.filter(_.getFileName.toString.endsWith(".class"))
        classes.map(p => base.relativize(p).toString.replace(File.separatorChar, '/')).toSet
      } finally walk.close()
    }

  def jarClassEntries(jar: File): Set[String] = {
    val jf = new JarFile(jar, false)
    try jf.entries.asScala.map(_.getName).filter(_.endsWith(".class")).toSet
    finally jf.close()
  }

  def relPath(root: File, f: File): String = {
    val r = root.toPath.toAbsolutePath.normalize
    val p = f.toPath.toAbsolutePath.normalize
    if (p.startsWith(r)) r.relativize(p).toString.replace(File.separatorChar, '/')
    else p.toString
  }

  def sha256(f: File): String = {
    val md = MessageDigest.getInstance("SHA-256")
    val in = new FileInputStream(f)
    try {
      val buf = new Array[Byte](65536)
      var n = in.read(buf)
      while (n >= 0) {
        md.update(buf, 0, n)
        n = in.read(buf)
      }
    } finally in.close()
    md.digest.map(b => f"${b & 0xff}%02x").mkString
  }

  /** Class-file major version, or -1 when the entry is shorter than 8 bytes or lacks 0xCAFEBABE. */
  private def classMajor(jf: JarFile, e: JarEntry): Int = {
    val in = jf.getInputStream(e)
    val h =
      try in.readNBytes(8)
      finally in.close()
    if (h.length < 8 || ByteBuffer.wrap(h).getInt(0) != 0xcafebabe) -1
    else ByteBuffer.wrap(h).getShort(6) & 0xffff
  }

  private val TwoLevelRoots =
    Set("com", "org", "io", "net", "ch", "javax", "jakarta", "scholarchain")

  /** Package group of a file entry: its first directory, or the first two directories under a
    * reverse-DNS root or scholarchain; "(root)" for files at the jar root.
    */
  def packageOf(name: String): String = {
    val dirs = name.split('/').toSeq.dropRight(1)
    if (dirs.isEmpty) "(root)"
    else if (dirs.size >= 2 && TwoLevelRoots(dirs.head)) dirs.take(2).mkString("/")
    else dirs.head
  }

  private def isAnyModuleInfo(name: String): Boolean =
    name == "module-info.class" || name.endsWith("/module-info.class")

  private def listed(names: Iterable[String]): String = {
    val sorted = names.toSeq.sorted
    val head = sorted.take(10).mkString(", ")
    if (sorted.size > 10) s"$head, ... (${sorted.size} in total)" else head
  }

  def inspect(jar: File, jarPath: String, exp: Expectations): Inspection = {
    val jf = new JarFile(jar, false)
    try {
      val all = jf.entries.asScala.toVector
      val allNames = all.map(_.getName)
      val files = all.filterNot(_.isDirectory)
      val names = files.map(_.getName).toSet
      val manifest = Option(jf.getManifest)
      val mainClass = manifest.flatMap(m => Option(m.getMainAttributes.getValue("Main-Class")))
      val classes = files.filter(_.getName.endsWith(".class"))
      val majors = classes.map(e => e.getName -> classMajor(jf, e))
      val refConf = Option(jf.getJarEntry("reference.conf")).filterNot(_.isDirectory)
      val refText = refConf.map { e =>
        val in = jf.getInputStream(e)
        try new String(in.readAllBytes(), StandardCharsets.UTF_8)
        finally in.close()
      }

      val checks = Vector.newBuilder[Check]
      checks += Check(
        "main-class",
        mainClass.contains(exp.mainClass),
        s"Main-Class expected ${exp.mainClass}, found ${mainClass.getOrElse("(none)")}"
      )
      exp.required.foreach { case (label, wanted) =>
        val missing = wanted.filterNot(names)
        val detail =
          if (missing.isEmpty) s"${wanted.size} of ${wanted.size} present: ${listed(wanted)}"
          else s"missing ${missing.size} of ${wanted.size}: ${listed(missing)}"
        checks += Check(s"present:$label", missing.isEmpty, detail)
      }
      exp.requiredSets.foreach { case (label, wanted) =>
        val missing = wanted.filterNot(names)
        val detail =
          if (wanted.isEmpty) "expected set is empty (nothing compiled?)"
          else if (missing.isEmpty) s"all ${wanted.size} class files present"
          else s"missing ${missing.size} of ${wanted.size}: ${listed(missing)}"
        checks += Check(s"present-all:$label", wanted.nonEmpty && missing.isEmpty, detail)
      }
      val coreConf = exp.coreReferenceConf.trim
      val confOk = coreConf.nonEmpty && refText.exists(_.contains(coreConf))
      val confDetail =
        if (refText.isEmpty) "reference.conf is absent from the jar"
        else if (confOk) "reference.conf contains core's reference.conf verbatim (all its keys)"
        else "reference.conf does not contain core's reference.conf verbatim"
      checks += Check("reference-conf", confOk, confDetail)
      val sentinels = exp.forbiddenEntries.filter(names)
      checks += Check(
        "absent-entries",
        sentinels.isEmpty,
        if (sentinels.isEmpty) s"none of ${listed(exp.forbiddenEntries)} present"
        else s"present: ${listed(sentinels)}"
      )
      val (setLabel, forbiddenSet) = exp.forbiddenSet
      val inSet = forbiddenSet.filter(names)
      val setOk = forbiddenSet.nonEmpty && inSet.isEmpty
      checks += Check(
        "absent-set",
        setOk,
        if (forbiddenSet.isEmpty) s"$setLabel: expected set is empty"
        else if (setOk) s"$setLabel: 0 of ${forbiddenSet.size} present"
        else s"$setLabel: ${inSet.size} of ${forbiddenSet.size} present: ${listed(inSet)}"
      )
      exp.forbiddenPrefixes.foreach { prefix =>
        val hits = allNames.filter(_.startsWith(prefix))
        val detail =
          if (hits.isEmpty) "no entry" else s"${hits.size} entries: ${listed(hits)}"
        checks += Check(s"absent-prefix:$prefix", hits.isEmpty, detail)
      }
      val moduleInfos = allNames.filter(isAnyModuleInfo)
      checks += Check(
        "module-info",
        moduleInfos.isEmpty,
        if (moduleInfos.isEmpty) "no module-info.class entry"
        else s"present: ${listed(moduleInfos)}"
      )
      val badMajors = majors.filter { case (_, m) => m < 45 || m > exp.maxClassMajor }
      val badShown = listed(badMajors.map { case (n, m) => s"$n ($m)" })
      checks += Check(
        "class-major",
        badMajors.isEmpty,
        if (badMajors.isEmpty) s"all ${majors.size} class files are major <= ${exp.maxClassMajor}"
        else s"${badMajors.size} invalid or above ${exp.maxClassMajor}: $badShown"
      )

      val majorCounts = majors.groupBy(_._2).map { case (m, xs) => m -> xs.size }.toSeq.sorted
      val packages = files.groupBy(e => packageOf(e.getName)).map { case (p, xs) => p -> xs.size }
      Inspection(
        jarPath = jarPath,
        sha256 = sha256(jar),
        size = jar.length,
        entries = all.size,
        files = files.size,
        mainClass = mainClass,
        majors = majorCounts,
        packages = packages.toSeq.sortBy(_._1),
        checks = checks.result()
      )
    } finally jf.close()
  }

  private def checkLine(c: Check): String =
    s"${if (c.pass) "PASS" else "FAIL"} ${c.id}: ${c.detail}"

  /** The report: no timestamp and no absolute path, so equal jars give byte-identical reports. */
  def render(i: Inspection): String = {
    val majors = i.majors.map { case (m, n) => s"$m=$n" }.mkString(", ")
    val head = Seq(
      ReportHeader,
      s"jar: ${i.jarPath}",
      s"jar-sha256: ${i.sha256}",
      s"jar-size-bytes: ${i.size}",
      s"entries: ${i.entries} (files ${i.files}, directories ${i.entries - i.files})",
      s"manifest-main-class: ${i.mainClass.getOrElse("(none)")}",
      s"class-file-majors: $majors",
      s"result: ${if (i.passed) "PASS" else "FAIL"}",
      "checks:"
    )
    val packages = i.packages.map { case (p, n) => s"$p $n" }
    val tail = "top-level-packages (file entries per package, sorted by name):" +: packages
    (head ++ i.checks.map(checkLine) ++ tail).mkString("", "\n", "\n")
  }

  def renderUninspected(checks: Seq[Check]): String = {
    val head = Seq(ReportHeader, "jar: (not inspected)", "result: FAIL", "checks:")
    (head ++ checks.map(checkLine)).mkString("", "\n", "\n")
  }

  def writeAtomically(f: File, text: String): Unit = {
    IO.createDirectory(f.getParentFile)
    val tmp = new File(f.getParentFile, f.getName + ".tmp")
    IO.write(tmp, text, StandardCharsets.UTF_8)
    Files.move(
      tmp.toPath,
      f.toPath,
      StandardCopyOption.REPLACE_EXISTING,
      StandardCopyOption.ATOMIC_MOVE
    )
  }

  // ---------------------------------------------------------------- self-test

  private type Entries = Seq[(String, Array[Byte])]

  private def classBytes(major: Int): Array[Byte] =
    ByteBuffer.allocate(8).putInt(0xcafebabe).putShort(0.toShort).putShort(major.toShort).array

  private def utf8(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)

  private val SelfTestExpectations = Expectations(
    mainClass = "a.Main",
    required = Seq("main" -> Seq("a/Main.class")),
    requiredSets = Seq("core" -> Set("c/C.class")),
    coreReferenceConf = "c {\n  k = 1\n}\n",
    forbiddenEntries = Seq("scala/Predef.class"),
    forbiddenSet = "s2" -> Set("s2/Only.class"),
    forbiddenPrefixes = Seq("org/apache/spark/"),
    maxClassMajor = 61
  )

  private val GoodEntries: Entries = Seq(
    "a/Main.class" -> classBytes(61),
    "c/C.class" -> classBytes(52),
    "reference.conf" -> utf8("c {\n  k = 1\n}\n\nother = 2\n")
  )

  /** (name, Main-Class, entries, ids of the checks that must fail; empty = all must pass). */
  private val SelfTestCases: Seq[(String, Option[String], Entries, Set[String])] = Seq(
    ("good jar", Some("a.Main"), GoodEntries, Set.empty[String]),
    ("no Main-Class", None, GoodEntries, Set("main-class")),
    ("wrong Main-Class", Some("a.Other"), GoodEntries, Set("main-class")),
    ("main class missing", Some("a.Main"), GoodEntries.tail, Set("present:main")),
    (
      "core class missing",
      Some("a.Main"),
      GoodEntries.filterNot(_._1 == "c/C.class"),
      Set("present-all:core")
    ),
    (
      "reference.conf missing",
      Some("a.Main"),
      GoodEntries.filterNot(_._1 == "reference.conf"),
      Set("reference-conf")
    ),
    (
      "reference.conf without core keys",
      Some("a.Main"),
      GoodEntries.init :+ ("reference.conf" -> utf8("other = 2\n")),
      Set("reference-conf")
    ),
    (
      "scala-library sentinel",
      Some("a.Main"),
      GoodEntries :+ ("scala/Predef.class" -> classBytes(52)),
      Set("absent-entries")
    ),
    (
      "scala-library-only class",
      Some("a.Main"),
      GoodEntries :+ ("s2/Only.class" -> classBytes(52)),
      Set("absent-set")
    ),
    (
      "forbidden prefix",
      Some("a.Main"),
      GoodEntries :+ ("org/apache/spark/X.class" -> classBytes(52)),
      Set("absent-prefix:org/apache/spark/")
    ),
    (
      "root module-info",
      Some("a.Main"),
      GoodEntries :+ ("module-info.class" -> classBytes(53)),
      Set("module-info")
    ),
    (
      "versioned module-info",
      Some("a.Main"),
      GoodEntries :+ ("META-INF/versions/9/module-info.class" -> classBytes(53)),
      Set("module-info")
    ),
    (
      "class major 65",
      Some("a.Main"),
      GoodEntries :+ ("d/Java21.class" -> classBytes(65)),
      Set("class-major")
    ),
    (
      "class without magic",
      Some("a.Main"),
      GoodEntries :+ ("d/Bad.class" -> utf8("not a class")),
      Set("class-major")
    )
  )

  private def writeJar(f: File, mainClass: Option[String], entries: Entries): Unit = {
    val mf = new JarManifest()
    mf.getMainAttributes.put(Attributes.Name.MANIFEST_VERSION, "1.0")
    mainClass.foreach(c => mf.getMainAttributes.put(Attributes.Name.MAIN_CLASS, c))
    val out = new JarOutputStream(new FileOutputStream(f), mf)
    try
      entries.foreach { case (name, bytes) =>
        val e = new JarEntry(name)
        e.setTime(0L)
        out.putNextEntry(e)
        out.write(bytes)
        out.closeEntry()
      }
    finally out.close()
  }

  /** Error descriptions (empty = passed). Writes only below `dir`, which it recreates. */
  def selfTest(dir: File): Seq[String] = {
    IO.delete(dir)
    IO.createDirectory(dir)
    val errors = Vector.newBuilder[String]
    SelfTestCases.zipWithIndex.foreach { case ((name, main, entries, mustFail), n) =>
      val jar = dir / s"case-$n.jar"
      writeJar(jar, main, entries)
      val i = inspect(jar, s"case-$n.jar", SelfTestExpectations)
      val failed = i.checks.filterNot(_.pass).map(_.id).toSet
      if (failed != mustFail)
        errors += s"$name: failing checks [${failed.toSeq.sorted.mkString(", ")}], expected " +
          s"[${mustFail.toSeq.sorted.mkString(", ")}]"
      if (render(i) != render(inspect(jar, s"case-$n.jar", SelfTestExpectations)))
        errors += s"$name: the report is not deterministic"
    }
    val groups = Seq(
      "A.class" -> "(root)",
      "scala/runtime/X.class" -> "scala",
      "com/typesafe/config/X.class" -> "com/typesafe",
      "scholarchain/core/id/X.class" -> "scholarchain/core",
      "META-INF/MANIFEST.MF" -> "META-INF"
    )
    groups.foreach { case (entry, group) =>
      if (packageOf(entry) != group) errors += s"packageOf($entry) = ${packageOf(entry)}"
    }
    val strategy = mergeStrategy(_ => MergeStrategy.first)
    val strategies = Seq(
      "reference.conf" -> MergeStrategy.concat,
      "module-info.class" -> MergeStrategy.discard,
      "META-INF/versions/11/module-info.class" -> MergeStrategy.discard,
      "META-INF/versions/module-info.class" -> MergeStrategy.discard,
      "a/module-info.class" -> MergeStrategy.first,
      "application.conf" -> MergeStrategy.first
    )
    strategies.foreach { case (path, expected) =>
      if (strategy(path) ne expected) errors += s"merge strategy for $path is ${strategy(path)}"
    }
    errors.result()
  }

  private def selfTestCheck(dir: File): Check = {
    val errors =
      try selfTest(dir)
      catch { case NonFatal(e) => Seq(s"self-test aborted: ${e.toString}") }
    if (errors.isEmpty) Check("self-test", pass = true, s"${SelfTestCases.size} synthetic cases")
    else Check("self-test", pass = false, errors.mkString("; "))
  }
}
