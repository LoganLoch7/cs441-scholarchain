import scholarchain.build.Ledger

// sbt plugin versions come only from the dependency ledger (dependency-updater's file).
// The whole ledger is validated here (syntax + exact key set), so an invalid ledger fails
// the meta-build load before any plugin is resolved. No version literal appears here.
libraryDependencies ++= {
  val ledger = Ledger.load(baseDirectory.value.getParentFile)
  val sbtBv = (update / sbtBinaryVersion).value
  val scalaBv = (update / scalaBinaryVersion).value
  Seq(
    "org.scalameta" % "sbt-scalafmt" % ledger(Ledger.SbtScalafmt),
    "com.eed3si9n" % "sbt-assembly" % ledger(Ledger.SbtAssembly),
    "com.github.sbt" % "sbt-native-packager" % ledger(Ledger.SbtNativePackager)
  ).map(m => Defaults.sbtPluginExtra(m, sbtBv, scalaBv))
}
