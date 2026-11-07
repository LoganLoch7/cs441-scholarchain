// Compile the single ledger parser (project/project/Ledger.scala) into this build definition as
// well, so build.sbt and project/*.scala use the same parser and expected key set as
// project/plugins.sbt. No copy of the parser exists anywhere else.
Compile / unmanagedSources += baseDirectory.value / "project" / "Ledger.scala"
