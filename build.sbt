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
lazy val core = module("core", "core")

lazy val hadoop = module("hadoop", "hadoop")
  .dependsOn(core)
  .settings(
    libraryDependencies ++= Deps.hadoopClient((ThisBuild / scholarchainLedger).value),
    // Forked so LocalJobRunner runs in its own JDK 17 JVM, with the module as working directory.
    Test / fork := true,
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
    // Docker publishing is disabled by decision: no image build or push from sbt. Docker/stage
    // only writes the Dockerfile and staging files. See RuntimeImage for the image limitations.
    Docker / publish := fail("Docker/publish is disabled in this build"),
    Docker / publishLocal := fail("Docker/publishLocal is disabled in this build")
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
