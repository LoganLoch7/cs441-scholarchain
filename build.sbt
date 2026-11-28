import ScholarchainBuild._
import scholarchain.build.Ledger

// ScholarChain root build (build-engineer). All module settings live here and in project/**.
// Every library and plugin version is read from dependency-ledger/versions.properties
// (dependency-updater's file); sbt.version lives in project/build.properties.

ThisBuild / scholarchainLedger := loadLedger((ThisBuild / baseDirectory).value)
ThisBuild / organization := "scholarchain"
ThisBuild / version := "0.1.0"
ThisBuild / scalaVersion := (ThisBuild / scholarchainLedger).value(Ledger.Scala3Library)
ThisBuild / publishTo := None

def module(id: String, dir: String): Project =
  Project(id, file("modules") / dir)
    .settings(scholarchainModuleSettings: _*)
    .settings(name := s"scholarchain-$dir")

// Module graph (CLAUDE.md): core <- hadoop, entity-resolution, spark, storage, rag;
// core, storage, rag <- services. graphCheck enforces exactly these edges.
//
// Assembly (hadoop, sparkAnalytics): `assembly` and `packageJobs` remain the LOCAL packaging
// policy, unchanged: Provided Spark/Hadoop classes are excluded and the Scala libraries
// (scala3-library, scala-library) are bundled.
// sparkAnalytics also has a separate EMR deployment jar (human authorization HA63; target EMR
// Serverless emr-spark-8.1.0: Spark 4.1.1-amzn-0, Scala 2.13.17, Java 17 selected at job level):
// `sparkAnalytics/emrAssembly` excludes scala-library (the cluster provides it), keeps
// scala3-library and sets Main-Class scholarchain.spark.RunCollaborationAnalysis.
// `sparkAnalytics/emrAssemblyCheck` inspects that jar and writes
// modules/spark/target/emr-assembly-check.txt; it is a mandatory checkpoint/release validation
// run separately from `check` (not part of markTestRun). The jar has NOT been run on EMR; GraphX
// remains deferred; hadoop has no deployment assembly. See project/EmrAssembly.scala.
//
// core carries the project-wide JSON library (uPickle) and the configuration library (Typesafe
// Config) in Compile scope (human ruling, Phase 3); the other modules receive them only through
// dependsOn(core), so the job assemblies bundle them.
lazy val core = module("core", "core")
  .settings(
    libraryDependencies ++= {
      val l = (ThisBuild / scholarchainLedger).value
      Seq(Deps.upickle(l), Deps.typesafeConfig(l))
    },
    // hadoop build record (HA9): core's Compile sources and resources are hashed before core is
    // compiled, so the record can prove they did not change during compilation. core's
    // Compile/sources, Compile/resources and their input stamps depend on that digest task, so
    // EVERY project that compiles core (all modules) fails closed when a core Compile input is a
    // symbolic link, lies below one, is outside the build root or outside the record's inputRoots.
    // See buildProvenanceInputSettings in project/ScholarchainBuild.scala.
    buildProvenanceInputSettings
  )

lazy val hadoop = module("hadoop", "hadoop")
  .dependsOn(core)
  .settings(
    libraryDependencies ++= Deps.hadoopClient((ThisBuild / scholarchainLedger).value),
    // Forked so LocalJobRunner runs in its own JDK 17 JVM, with the module as working directory.
    Test / fork := true,
    // test-engineer's independent tests (tests/hadoop/src/test/**) are extra Test directories of
    // this project, so hadoop/Test/test, `check` and scalafmtCheckAll all cover them.
    Test / unmanagedSourceDirectories += independentHadoopTestDir("scala").value,
    Test / unmanagedResourceDirectories += independentHadoopTestDir("resources").value,
    Test / javaOptions ++= hadoopTestJavaOptionsTask.value,
    // Suites run one at a time in one forked JVM (the jobs cap local tasks at 2 map, 2 reduce).
    Test / parallelExecution := false,
    Test / testForkedParallel := false,
    Test / testGrouping := requireSingleTestGroup((Test / testGrouping).value),
    // Forked run/runMain (human authorization HA8, item 5; entry point RunIngestion): 1 GiB heap
    // cap, build root as working directory, tmpdir under the module target, Provided Hadoop jars
    // on the run classpath only. See hadoopRunForkSettings in project/ScholarchainBuild.scala.
    hadoopRunForkSettings,
    // Build record scholarchain-build-provenance-v1 (human authorization HA9, item 1): hadoop's
    // Compile/products also writes META-INF/scholarchain/build-provenance-hadoop.json into the
    // hadoop class directory, after core's and hadoop's compile and copyResources. It proves
    // nothing alone; RunIngestion verifies it at run time. See hadoopBuildProvenanceSettings in
    // project/ScholarchainBuild.scala. Reads core's tasks only; adds no dependsOn edge.
    hadoopBuildProvenanceSettings(core),
    assembly / assemblyMergeStrategy := {
      case PathList("module-info.class") => MergeStrategy.discard
      case PathList("META-INF", "versions", xs @ _*)
          if xs.lastOption.contains("module-info.class") =>
        MergeStrategy.discard
      case other => (assembly / assemblyMergeStrategy).value(other)
    }
  )

lazy val entityResolution = module("entityResolution", "entity-resolution")
  .dependsOn(core)
  .settings(
    // test-engineer's independent tests (tests/entity-resolution/src/test/**) are extra Test
    // directories of this project, so entityResolution/Test/test, `check` and scalafmtCheckAll
    // all cover them.
    Test / unmanagedSourceDirectories +=
      independentTestDir("entity-resolution", "scala").value,
    Test / unmanagedResourceDirectories +=
      independentTestDir("entity-resolution", "resources").value,
    // Forked JVMs (human authorization 2026-11-09, Phase 5): tests and every runMain/run entry
    // point run in a child JDK 17 JVM with a 2 GiB heap cap (human authorization HA15, item 1; was
    // 1 GiB); see ErForkJavaOptions and erForkSettings in project/ScholarchainBuild.scala for the
    // reason, the child settings and the working directory.
    erForkSettings
  )

lazy val sparkAnalytics = module("sparkAnalytics", "spark")
  .dependsOn(core)
  .settings(
    libraryDependencies += Deps.sparkSql((ThisBuild / scholarchainLedger).value),
    // test-engineer's independent tests (tests/spark/src/test/**) are extra Test directories of
    // this project (missing directories are skipped), so sparkAnalytics/Test/test, `check` and
    // scalafmtCheckAll all cover them.
    Test / unmanagedSourceDirectories += independentTestDir("spark", "scala").value,
    Test / unmanagedResourceDirectories += independentTestDir("spark", "resources").value,
    // Forked JVMs (human ruling D8, Phase 6): tests and run/runMain run in a child JDK 17 JVM with
    // bounded heap and non-heap memory and the Spark local floor (UI off, loopback driver, scratch
    // under target). Exposure reduction for local runs only; R1-R7 remain open. See
    // sparkForkSettings in project/ScholarchainBuild.scala.
    sparkForkSettings,
    assembly / assemblyMergeStrategy := {
      case PathList("module-info.class") => MergeStrategy.discard
      case PathList("META-INF", "versions", xs @ _*)
          if xs.lastOption.contains("module-info.class") =>
        MergeStrategy.discard
      case other => (assembly / assemblyMergeStrategy).value(other)
    },
    // EMR deployment jar and its content check (emrAssembly, emrAssemblyCheck,
    // emrAssemblyCheckSelfTest, emrAssemblyNegativeControl). Separate keys: `assembly` above and
    // `packageJobs` are unchanged. Reads core's class directory and reference.conf only; adds no
    // dependsOn edge. See project/EmrAssembly.scala.
    EmrAssembly.settings(core)
  )

lazy val storage = module("storage", "storage")
  .dependsOn(core)

lazy val rag = module("rag", "rag")
  .dependsOn(core)

lazy val services = module("services", "services")
  .dependsOn(core, storage, rag)
  .enablePlugins(JavaAppPackaging, DockerPlugin)
  .settings(
    libraryDependencies ++= {
      val l = (ThisBuild / scholarchainLedger).value
      Seq(Deps.slf4jApi(l), Deps.logbackClassic(l))
    },
    Compile / mainClass := Some("scholarchain.services.Main"),
    dockerBaseImage := RuntimeImage.FromOperand,
    dockerBuildOptions ++= Seq("--platform", RuntimeImage.Platform),
    dockerUpdateLatest := false,
    // Static values replace the plugin's tasks that run `docker version`: staging never
    // executes the docker CLI.
    dockerVersion := None,
    dockerApiVersion := None,
    // Non-root runtime user, explicit (see ContainerUser): Dockerfile `USER 1001:0`.
    Docker / daemonUser := ContainerUser.Name,
    Docker / daemonUserUid := Some(ContainerUser.Uid),
    Docker / daemonGroup := ContainerUser.Group,
    Docker / daemonGroupGid := Some(ContainerUser.Gid),
    // Percentage-based heap sizing with non-heap headroom, in the start script (see
    // ContainerJvmMemoryOptions for the values and the reasoning).
    bashScriptExtraDefines ++= ContainerJvmMemoryOptions.map(o => s"""addJava "$o""""),
    // PROPOSED - PENDING human ratification: Docker/publishLocal is no longer overridden, so it
    // is the native-packager LOCAL IMAGE BUILD: Docker/stage, then `docker build` in the staging
    // directory (into the local daemon; no push). It runs the docker CLI and has NOT been
    // executed in this candidate. Docker/stage alone still only writes the Dockerfile and staging
    // files. See RuntimeImage for the image limitations.
    // No automatic pruning (human ruling 2026-11-08): the plugin's post-build
    // `docker image prune -f --filter label=snp-multi-stage-id=<id>` (read from the 1.13.0
    // bytecode; it is gated on this setting) is switched off, so a local image build never
    // silently prunes images. The labelled intermediate stage image is left in the local daemon;
    // removing it is a separate, explicit human action.
    Docker / dockerAutoremoveMultiStageIntermediateImages := false,
    // Agent restriction, stated accurately: nothing structurally fences `dockerLocal` or
    // Docker/publishLocal for agents (no hook or permission rule, and no factory amendment is
    // open). "Human-invoked only" is a convention enforced by review.
    // Remote publishing stays disabled: no image push from sbt.
    Docker / publish := fail("Docker/publish (remote image push) is disabled in this build")
  )

// At most one forked test group runs at a time across the whole build (human ruling D8), so the
// hadoop, entityResolution and sparkAnalytics test JVMs never overlap: at most the sbt JVM plus one
// forked test JVM. Heap worst case (HA15, item 1): the sbt JVM (2048 MiB, set by the launcher
// options) plus the largest forked test heap, now entityResolution's 2 GiB, i.e. 4 GiB of heap,
// plus each JVM's non-heap memory (sparkAnalytics' planned per-JVM worst case, heap included,
// stays ~3.0 GiB; see SparkForkMemoryOptions). sbt 1.13's default Global/concurrentRestrictions
// already contains this limit (observed with `show Global/concurrentRestrictions`); it is
// restated here so the bound does not depend on an sbt default. In-process tests of the other
// modules are not affected by it.
Global / concurrentRestrictions += Tags.limit(Tags.ForkedTestGroup, 1)

lazy val modules: Seq[ProjectReference] =
  Seq(core, hadoop, entityResolution, sparkAnalytics, storage, rag, services)

lazy val root = (project in file("."))
  .aggregate(modules: _*)
  .settings(
    name := "scholarchain",
    publish / skip := true,
    ledgerCheck := ledgerCheckTask.value,
    graphCheck := graphCheckTask.value,
    scalafmtVersionCheck := scalafmtVersionCheckTask.value,
    markTestRun := markTestRunTask(ScopeFilter(inProjects(modules: _*))).value,
    // fmt rewrites build-definition files only: root *.sbt, project/*.sbt, project/*.scala and
    // project/project/*.scala (sbt-scalafmt's scalafmtSbt on the root project). It never touches
    // module sources; aggregation is off so it cannot reach the modules.
    Compile / scalafmtSbt / aggregate := false,
    Compile / scalafmtSbtCheck / aggregate := false
  )

// `sbt fmt`: build-engineer files only. Module sources are formatted by their owners;
// `check` only verifies their formatting (scalafmtCheckAll) and never rewrites them.
addCommandAlias("fmt", "root/Compile/scalafmtSbt")

// Definition of done. Cheap metadata gates first; markTestRun is last, re-runs those gates,
// then formatting, resolved pins, compilation (warnings are errors) and all tests, then
// re-reads the ledger and compares it with the load-time hash, and only then writes
// <root>/.claude/.last-test-run. With zero module sources and tests (bootstrap) the marker
// still says PASS, with no compiled code or tests behind it.
addCommandAlias("check", ";ledgerCheck ;graphCheck ;scalafmtVersionCheck ;markTestRun")

// `sbt packageJobs` (PROPOSED - PENDING human ratification): the two batch-job assemblies (jars
// only; nothing is run or deployed).
addCommandAlias("packageJobs", ";hadoop/assembly ;sparkAnalytics/assembly")

// `sbt dockerLocal` (PROPOSED - PENDING human ratification): build the services image into the
// LOCAL docker daemon through native-packager (runs the docker CLI; no push; no automatic image
// pruning). Human-invoked only by convention and review; nothing structurally fences it.
addCommandAlias("dockerLocal", "services/Docker/publishLocal")
