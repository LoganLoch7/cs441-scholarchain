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
// Assembly (hadoop, sparkAnalytics): local packaging policy only. Provided Spark/Hadoop classes
// are excluded and the Scala libraries (scala3-library, scala-library) are bundled. Whether a
// Spark/EMR runtime should receive the bundled scala-library is deferred, as are GraphX and any
// deployment-specific assembly policy; no deployment target is selected.
//
// core carries the project-wide JSON library (uPickle) and the configuration library (Typesafe
// Config) in Compile scope (human ruling, Phase 3); the other modules receive them only through
// dependsOn(core), so the job assemblies bundle them.
lazy val core = module("core", "core")
  .settings(
    libraryDependencies ++= {
      val l = (ThisBuild / scholarchainLedger).value
      Seq(Deps.upickle(l), Deps.typesafeConfig(l))
    }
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
    // point run in a child JDK 17 JVM with a 1 GiB heap cap; see erForkSettings in
    // project/ScholarchainBuild.scala for the child settings and the working directory.
    erForkSettings
  )

lazy val sparkAnalytics = module("sparkAnalytics", "spark")
  .dependsOn(core)
  .settings(
    libraryDependencies += Deps.sparkSql((ThisBuild / scholarchainLedger).value),
    Test / fork := true,
    Test / javaOptions ++= SparkTestJavaOptions,
    assembly / assemblyMergeStrategy := {
      case PathList("module-info.class") => MergeStrategy.discard
      case PathList("META-INF", "versions", xs @ _*)
          if xs.lastOption.contains("module-info.class") =>
        MergeStrategy.discard
      case other => (assembly / assemblyMergeStrategy).value(other)
    }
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
