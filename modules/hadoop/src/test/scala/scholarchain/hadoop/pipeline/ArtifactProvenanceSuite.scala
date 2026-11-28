package scholarchain.hadoop.pipeline

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.nio.file.attribute.PosixFilePermissions

import scala.util.control.NonFatal

import scholarchain.core.id.{Hashing, RunId}
import scholarchain.core.json.Wire
import scholarchain.core.provenance.RunManifest
import scholarchain.hadoop.{RunIngestion, TestSupport}

/** Verified code provenance of [[RunIngestion]] (human authorization HA9, item 1; review round 7):
  * the executing class bytes are checked against the build record and the record's inputs against
  * the git objects at `--repo` HEAD; repository cleanliness (including assume-unchanged and
  * skip-worktree entries) is recorded separately. Real git runs only in temporary repositories
  * created OUTSIDE the build root (below `$TMPDIR`, else `/tmp`; see
  * [[ProvenanceFixtures.outsideBase]]) and deleted after each test. No test reads the git metadata
  * of the source tree under test, so the suite also runs on a source export without `.git`; it does
  * require a `git` executable (as the production probe does) and fails, never skips, without one.
  */
class ArtifactProvenanceSuite extends BoundedSuite:
  import ProvenanceFixtures.*

  /** Every temporary repository and class root of a test is deleted when the test finishes, whether
    * it passed or failed.
    */
  override def afterEach(context: AfterEach): Unit =
    try ProvenanceFixtures.deleteCreated()
    finally super.afterEach(context)

  private val Inventory = "ab" * 32
  private def dirtyRoute =
    Vector("--allow-dirty-tree", "true", "--code-inventory-sha256", Inventory)

  private final case class Outcome(code: Int, stdout: String, stderr: String)

  private def runIngestion(args: Vector[String], verifier: ArtifactVerifier): Outcome =
    val o = new ByteArrayOutputStream()
    val e = new ByteArrayOutputStream()
    val code = RunIngestion.run(
      args,
      ProcessGitProbe(),
      verifier,
      new PrintStream(o),
      new PrintStream(e),
      PipelineFixtures.currentControl.value
    )
    Outcome(code, o.toString(UTF_8), e.toString(UTF_8))

  private def manifests(summary: ujson.Value): Vector[RunManifest] =
    Vector(summary("ingestRunDir").str, summary("derivedRunDir").str).map { d =>
      Wire
        .decode[RunManifest](
          Files.readString(Path.of(d).resolve("_manifest/run-manifest.json"), UTF_8).trim
        )
        .fold(f => fail(f.mkString), identity)
    }

  /** prepare() on the committed example inputs (nothing is written by prepare). */
  private def prepare(repo: Path, verifier: ArtifactVerifier, extra: Vector[String] = Vector()) =
    val out = TestSupport.tempDir("prov-prepare").resolve("out")
    val r = RunIngestion.prepare(
      args(exampleConfig, PipelineFixtures.datasetsRoot, out, repo) ++ extra,
      ProcessGitProbe(),
      verifier
    )
    assert(!Files.exists(out))
    r

  // ------------------------------------------------------------------ the critical regression

  test(
    "CRITICAL REGRESSION (round 7): foreign-repository attribution - classes built from inputs " +
      "that differ from a clean --repo HEAD are never verified-clean"
  ):
    // The executing classes and their record come from a build whose hadoop source differs from
    // what --repo has committed; --repo itself is perfectly clean. Before HA9 this run was
    // recorded code.treeState=clean with codeRevision = that repository's HEAD.
    val foreign = Inputs.updated(BPath, "object B { val foreignBuild = 1 }\n")
    val repo = ProvenanceFixtures.repo(Inputs ++ NonInputs)
    val roots = classRoots()
    writeRecord(roots, inputs = foreign)
    val state = ProcessGitProbe().probe(repo).fold(e => fail(e), identity)
    assertEquals(state.treeState, TreeState.Clean)
    assertEquals((state.statusEntries, state.hiddenFlagEntries), (0, 0))

    val a = verifier(roots).verify(repo, state.head)
    assertEquals(a.status, ArtifactStatus.Failed, a.toString)
    assert(
      a.reasons.contains(s"build inputs differ from HEAD: blob ids differ: $BPath"),
      a.reasons.toString
    )
    assert(CodeProvenance.decide(state, a, allowDirty = false, None).isLeft)

    // refused without the dirty route: exit 3, nothing written
    val (conf, inputRoot) = multiFileConfig()
    val out = TestSupport.tempDir("prov-foreign").resolve("out")
    val refused = runIngestion(args(conf, inputRoot, out, repo), verifier(roots))
    assertEquals(refused.code, 3, refused.stderr)
    assert(refused.stderr.contains("refusing to run"), refused.stderr)
    assert(refused.stderr.contains("build inputs differ from HEAD"), refused.stderr)
    assert(!Files.exists(out))

    // with the explicit route: runs, recorded unverified with the reason; the tree state stays
    // truthfully clean, because it describes the repository only
    val ran = runIngestion(args(conf, inputRoot, out, repo) ++ dirtyRoute, verifier(roots))
    assertEquals(ran.code, 0, ran.stderr)
    val s = ujson.read(ran.stdout.trim)
    assertEquals(s("provenance").str, "unverified")
    assertEquals(s("treeState").str, "clean")
    assertEquals(s("artifactVerification").str, "failed")
    assertEquals(s("codeRevision").str, state.head)
    assertEquals(s("codeInventoryAttestation").str, "caller-supplied")
    assert(s("artifactReasons").arr.exists(_.str.contains("build inputs differ from HEAD")))
    manifests(s).foreach { m =>
      val p = m.parameters
      assertEquals(p("code.provenance"), "unverified")
      assertEquals(p("code.repositoryState"), "clean")
      assertEquals(p("code.treeState"), "clean")
      assertEquals(p("code.artifactVerification"), "failed")
      assert(p("code.artifactReasons").contains(s"blob ids differ: $BPath"), p.toString)
      assertEquals(p("code.inventorySha256"), Inventory)
      assertEquals(p("code.inventoryAttestation"), "caller-supplied")
      assert(p("code.revisionMeaning").contains("does NOT identify the executed code"))
      assert(!p.values.exists(_ == "verified-clean"), p.toString)
    }

  // ------------------------------------------------------------------ supported valid case

  test(
    "supported valid case: HEAD blobs equal the record, clean tree, equal class roots -> verified-clean"
  ):
    val repo = ProvenanceFixtures.repo(Inputs ++ NonInputs)
    // fixtures holding build files live outside the build root (graphCheck's module rule)
    assert(!repo.startsWith(TestSupport.repoRoot.toRealPath()), repo.toString)
    // the fixture's blob ids are git's own
    assertEquals(git(repo, "hash-object", BPath).trim, blobId(Inputs(BPath).getBytes(UTF_8)))
    val roots = classRoots()
    assert(!roots.core.startsWith(TestSupport.repoRoot.toRealPath()), roots.toString)
    val recordBytes = writeRecord(roots)
    val a = verifier(roots).verify(repo, head(repo))
    assertEquals(a.status, ArtifactStatus.Verified, a.reasons.toString)
    assertEquals(a.classesSha256, Some(classesDigest(roots.core, roots.hadoop)))
    assertEquals(a.buildRecordSha256, Some(sha256(recordBytes)))

    val (conf, inputRoot) = multiFileConfig()
    val out = TestSupport.tempDir("prov-valid").resolve("out")
    val ran = runIngestion(args(conf, inputRoot, out, repo), verifier(roots))
    assertEquals(ran.code, 0, ran.stderr)
    val s = ujson.read(ran.stdout.trim)
    assertEquals(s("provenance").str, "verified-clean")
    assertEquals(s("treeState").str, "clean")
    assertEquals(s("artifactVerification").str, "verified")
    assertEquals(s("artifactReasons").arr.size, 0)
    assertEquals(s("codeRevision").str, head(repo))
    assertEquals(s("codeInventoryAttestation").str, "none")
    manifests(s).foreach { m =>
      val p = m.parameters
      assertEquals(m.codeRevision, head(repo))
      assertEquals(p("code.provenance"), "verified-clean")
      assertEquals(p("code.repositoryState"), "clean")
      assertEquals(p("code.statusEntries"), "0")
      assertEquals(p("code.hiddenFlagEntries"), "0")
      assertEquals(p("code.artifactVerification"), "verified")
      assertEquals(p("code.artifactReasons"), "none")
      assertEquals(p("code.artifactClassesSha256"), classesDigest(roots.core, roots.hadoop))
      assertEquals(p("code.buildRecordSha256"), sha256(recordBytes))
      assertEquals(p("code.inventoryAttestation"), "none")
    }

  // ------------------------------------------------------------------ stale compiled code

  test("stale compiled code: HEAD equals the record inputs but executing class bytes differ"):
    val repo = ProvenanceFixtures.repo(Inputs ++ NonInputs)
    val roots = classRoots()
    writeRecord(roots)
    val recordedDigest = classesDigest(roots.core, roots.hadoop)
    // changed bytes, an extra stray class and a missing class after the record was written
    Files.writeString(roots.hadoop.resolve("scholarchain/hadoop/B.class"), "B bytes, recompiled")
    Files.writeString(roots.hadoop.resolve("scholarchain/hadoop/Stray.class"), "stray")
    Files.delete(roots.core.resolve("scholarchain/core/A.class"))
    val a = verifier(roots).verify(repo, head(repo))
    assertEquals(a.status, ArtifactStatus.Failed)
    val why = a.reasons.mkString("\n")
    assert(why.contains("(hadoop root): bytes differ: scholarchain/hadoop/B.class"), why)
    assert(
      why.contains("(hadoop root): executing but not recorded: scholarchain/hadoop/Stray.class"),
      why
    )
    assert(why.contains("(core root): recorded but not executing: scholarchain/core/A.class"), why)
    assert(!why.contains("build inputs differ from HEAD"), why)
    // the recorded digest is computed from the executing bytes, not taken from the record
    assertEquals(a.classesSha256, Some(classesDigest(roots.core, roots.hadoop)))
    assertNotEquals(a.classesSha256, Some(recordedDigest))
    val refused = prepare(repo, verifier(roots))
    assertEquals(refused.left.toOption.map(_.exitCode), Some(3))
    assert(refused.left.toOption.get.messages.mkString.contains("executing classes differ"))
    val ran =
      prepare(repo, verifier(roots), dirtyRoute).fold(r => fail(r.messages.mkString), identity)
    assertEquals(ran.attestation.map(_.code.provenance), Some(ProvenanceLevel.Unverified))
    assertEquals(ran.attestation.map(_.code.treeState), Some(TreeState.Clean))

  test("stale build inside the same repository: later commits are compared by git objects"):
    val repo = ProvenanceFixtures.repo(Inputs ++ NonInputs)
    val roots = classRoots()
    writeRecord(roots)
    def check() = verifier(roots).verify(repo, head(repo))
    assertEquals(check().status, ArtifactStatus.Verified)
    // a commit that changes an input: the record no longer matches HEAD
    write(repo, Map(BPath -> "object B { val later = 2 }\n"))
    commit(repo, "change B")
    val changed = check()
    assertEquals(changed.status, ArtifactStatus.Failed)
    assertEquals(changed.reasons, Vector(s"build inputs differ from HEAD: blob ids differ: $BPath"))
    // reverting restores the recorded blobs: the comparison is by content, so it verifies again
    git(repo, "revert", "--no-edit", "HEAD")
    assertEquals(check().status, ArtifactStatus.Verified)
    // a non-input change keeps it verified
    write(repo, Map("README.md" -> "edited\n"))
    commit(repo, "docs")
    assertEquals(check().status, ArtifactStatus.Verified)
    // a tracked file under an input root that the build did not record
    val c = "modules/hadoop/src/main/scala/scholarchain/hadoop/C.scala"
    write(repo, Map(c -> "object C\n"))
    commit(repo, "add C")
    assertEquals(
      check().reasons,
      Vector(s"build inputs differ from HEAD: tracked at HEAD but not build inputs: $c")
    )
    git(repo, "rm", "-q", c)
    commit(repo, "remove C")
    // a build-pattern file the build did not record; a deeper project/** file is not covered
    write(repo, Map("project/extra.sbt" -> "// extra\n", "project/deep/x.sbt" -> "// deep\n"))
    commit(repo, "build files")
    assertEquals(
      check().reasons,
      Vector(
        "build inputs differ from HEAD: tracked at HEAD but not build inputs: project/extra.sbt"
      )
    )
    git(repo, "rm", "-q", "project/extra.sbt")
    commit(repo, "remove extra")
    assertEquals(check().status, ArtifactStatus.Verified)
    // a recorded input deleted at HEAD
    git(repo, "rm", "-q", APath)
    commit(repo, "remove A")
    assertEquals(
      check().reasons,
      Vector(s"build inputs differ from HEAD: inputs absent at HEAD: $APath")
    )

  // ------------------------------------------------------------------ hidden tracked changes

  test("hidden tracked changes: assume-unchanged and skip-worktree edits make the tree not clean"):
    val repo = ProvenanceFixtures.repo(Inputs ++ NonInputs)
    val roots = classRoots()
    writeRecord(roots)
    write(repo, Map(BPath -> "object B { val hidden = 1 }\n", APath -> "object A { val h = 2 }\n"))
    git(repo, "update-index", "--assume-unchanged", BPath)
    git(repo, "update-index", "--skip-worktree", APath)
    // precondition: git status hides both edits
    assertEquals(git(repo, "status", "--porcelain=v1", "--untracked-files=all"), "")
    val flagsBefore = git(repo, "ls-files", "-v")
    val state = ProcessGitProbe().probe(repo).fold(e => fail(e), identity)
    assertEquals(state.statusEntries, 0)
    assertEquals(state.hiddenFlagEntries, 2)
    assertEquals(state.treeState, TreeState.Dirty)
    assertEquals(git(repo, "ls-files", "-v"), flagsBefore) // the probe changed no flag
    // the artifact matches the HEAD objects, but the work tree is not what HEAD says
    val a = verifier(roots).verify(repo, state.head)
    assertEquals(a.status, ArtifactStatus.Verified)
    val refused = prepare(repo, verifier(roots))
    assertEquals(refused.left.toOption.map(_.exitCode), Some(3))
    assert(
      refused.left.toOption.get.messages.mkString.contains("2 assume-unchanged/skip-worktree"),
      refused.toString
    )
    val req =
      prepare(repo, verifier(roots), dirtyRoute).fold(r => fail(r.messages.mkString), identity)
    val p = req.attestation.get.parameters.toMap
    assertEquals(p("code.provenance"), "unverified")
    assertEquals(p("code.treeState"), "dirty")
    assertEquals(p("code.repositoryState"), "dirty")
    assertEquals(p("code.statusEntries"), "0")
    assertEquals(p("code.hiddenFlagEntries"), "2")
    assertEquals(p("code.artifactVerification"), "verified")
    assert(p("code.revisionMeaning").contains("MODIFIED"))
    // a clean label with hidden flags is rejected by the invariants
    val c = req.attestation.get.code
    assert(c.copy(treeState = TreeState.Clean).problems.exists(_.contains("contradicts")))

  test("LsFilesV: every tag but H is a flagged entry; malformed output is refused"):
    def z(s: String) = s.replace('|', '\u0000').getBytes(UTF_8)
    assertEquals(LsFilesV.flagged(Array.emptyByteArray), Right(Vector()))
    assertEquals(
      LsFilesV.flagged(z("H a|h b|S c|s d|M e|")),
      Right(Vector("h b", "S c", "s d", "M e"))
    )
    assert(LsFilesV.flagged(z("Hx|")).isLeft)
    assertEquals(LsFilesV.digest(Vector()), CodeProvenance.EmptySha256)

  test(
    "probe and verifier pass --no-replace-objects to every git call; status runs without " +
      "fsmonitor/untracked cache; flags are only read"
  ):
    val repo = TestSupport.tempDir("prov-fake-repo")
    val dir = TestSupport.tempDir("prov-fake-git")
    val log = dir.resolve("calls.log")
    val script = dir.resolve("git")
    Files.writeString(
      script,
      s"""#!/bin/sh
         |printf '%s\\n' "$$*" >> '$log'
         |for a in "$$@"; do
         |  case "$$a" in
         |    --show-toplevel) printf '%s\\n' '${repo.toRealPath()}'; exit 0;;
         |    --verify) printf '%s\\n' '${"1" * 40}'; exit 0;;
         |    status) exit 0;;
         |    ls-files) printf 'H a\\000h b\\000'; exit 0;;
         |    ls-tree) exit 0;;
         |  esac
         |done
         |exit 64
         |""".stripMargin,
      UTF_8
    )
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
    val s = ProcessGitProbe(script.toString).probe(repo).fold(e => fail(e), identity)
    assertEquals((s.statusEntries, s.hiddenFlagEntries), (0, 1))
    assertEquals(s.treeState, TreeState.Dirty)
    assertEquals(s.hiddenFlagsSha256, Hashing.sha256Hex("h b\u0000".getBytes(UTF_8)))
    // the verifier's ls-tree goes through the same git executable
    val roots = classRoots()
    writeRecord(roots)
    val viaFake = BuildRecordVerifier(Right(roots.executing), git = GitCommand(script.toString))
      .verify(repo, "1" * 40)
    assertEquals(viaFake.status, ArtifactStatus.Failed) // empty fake tree: inputs absent
    val calls = Files.readAllLines(log).toArray.toVector.map(_.toString)
    assertEquals(calls.size, 5, calls.toString) // toplevel, HEAD, status, ls-files, ls-tree
    assert(calls.exists(_.contains(" ls-tree -r -z --full-tree ")), calls.toString)
    // replacement objects (refs/replace) are never honoured, by any call
    assert(calls.forall(_.startsWith("--no-replace-objects ")), calls.toString)
    val status = calls.find(_.contains(" status ")).get
    assert(
      status.startsWith(
        "--no-replace-objects --no-optional-locks -c core.fsmonitor=false " +
          "-c core.untrackedCache=false"
      ),
      status
    )
    assert(
      calls.exists(_.contains("--no-optional-locks -c core.fsmonitor=false -C")),
      calls.toString
    )
    assert(calls.exists(_.endsWith("ls-files -v -z")), calls.toString)
    assert(!calls.exists(_.contains("update-index")), calls.toString)

  // ------------------------------------------------------------------ explicitly authorized dirty

  test("explicitly authorized dirty case: runs unverified with truthful fields"):
    val repo = ProvenanceFixtures.repo(Inputs ++ NonInputs)
    val roots = classRoots()
    writeRecord(roots)
    write(repo, Map("README.md" -> "edited, not committed\n", "notes.txt" -> "untracked\n"))
    assertEquals(prepare(repo, verifier(roots)).left.toOption.map(_.exitCode), Some(3))
    val noInventory = prepare(repo, verifier(roots), Vector("--allow-dirty-tree", "true"))
    assertEquals(noInventory.left.toOption.map(_.exitCode), Some(3))
    assert(noInventory.left.toOption.get.messages.mkString.contains("--code-inventory-sha256"))

    val (conf, inputRoot) = multiFileConfig()
    val out = TestSupport.tempDir("prov-dirty").resolve("out")
    val ran = runIngestion(args(conf, inputRoot, out, repo) ++ dirtyRoute, verifier(roots))
    assertEquals(ran.code, 0, ran.stderr)
    val s = ujson.read(ran.stdout.trim)
    assertEquals(s("provenance").str, "unverified")
    assertEquals(s("treeState").str, "dirty")
    assertEquals(s("statusEntries").str, "2")
    assertEquals(s("artifactVerification").str, "verified")
    assertEquals(s("codeInventorySha256").str, Inventory)
    assertEquals(s("codeInventoryAttestation").str, "caller-supplied")
    manifests(s).foreach { m =>
      val p = m.parameters
      assertEquals(m.codeRevision, head(repo))
      assertEquals(p("code.provenance"), "unverified")
      assertEquals(p("code.treeState"), "dirty")
      assertEquals(p("code.statusEntries"), "2")
      assertEquals(p("code.hiddenFlagEntries"), "0")
      assertEquals(p("code.artifactVerification"), "verified")
      assertEquals(p("code.artifactClassesSha256"), classesDigest(roots.core, roots.hadoop))
      assertEquals(p("code.inventoryAttestation"), "caller-supplied")
      assert(p("code.revisionMeaning").contains("MODIFIED"))
      assert(p("code.revisionMeaning").contains("does NOT identify the executed code"))
      assert(!p.values.exists(v => v == "clean" || v == "verified-clean"), p.toString)
    }

  // ------------------------------------------------------------------ verifier failure modes

  test("verifier: jar code sources, missing or malformed records, managed inputs, symlinks, git"):
    // a jar code source (munit itself) is unavailable, never verified
    val jar = ExecutingRoots.codeSource(classOf[munit.FunSuite])
    assert(jar.left.toOption.exists(_.contains("not a directory")), jar.toString)
    val fromJar =
      BuildRecordVerifier(jar.map(p => ExecutingRoots(p, p))).verify(Path.of("/"), "0" * 40)
    assertEquals(fromJar.status, ArtifactStatus.Unavailable)
    assertEquals(fromJar.classesSha256, None)

    val repo = ProvenanceFixtures.repo(Inputs ++ NonInputs)
    val h = head(repo)
    val roots = classRoots()
    val noRecord = verifier(roots).verify(repo, h)
    assertEquals(noRecord.status, ArtifactStatus.Unavailable)
    assert(noRecord.reasons.head.startsWith("no build record"), noRecord.toString)
    assertEquals(noRecord.classesSha256, Some(classesDigest(roots.core, roots.hadoop)))

    writeRecord(roots, managed = Vector("modules/hadoop/target/src_managed/G.scala"))
    val managed = verifier(roots).verify(repo, h)
    assertEquals(managed.status, ArtifactStatus.Failed)
    assert(managed.reasons.exists(_.startsWith("managed (generated) inputs present")))

    // a narrower record (one input root fewer) could hide HEAD files: rejected
    writeRecord(roots, inputRoots = BuildRecord.InputRoots.tail)
    val narrow = verifier(roots).verify(repo, h)
    assertEquals(narrow.status, ArtifactStatus.Failed)
    assert(narrow.reasons.exists(_.contains("inputRoots")), narrow.toString)

    Files.writeString(roots.record, "{ not json")
    val malformed = verifier(roots).verify(repo, h)
    assertEquals(malformed.status, ArtifactStatus.Failed)
    assert(malformed.reasons.exists(_.startsWith("build record rejected")))

    // a record supplied at another location is used only when injected; the default is the root
    val elsewhere = outsideTempDir("prov-record").resolve("record.json")
    writeRecord(roots)
    Files.copy(roots.record, elsewhere)
    Files.writeString(roots.record, "{ not json")
    val injected = BuildRecordVerifier(Right(roots.executing), Some(elsewhere)).verify(repo, h)
    assertEquals(injected.status, ArtifactStatus.Verified, injected.toString)
    writeRecord(roots)

    // git objects that cannot be read (an unknown commit) make the result unavailable
    val unreadable = verifier(roots).verify(repo, "2" * 40)
    assertEquals(unreadable.status, ArtifactStatus.Unavailable)
    assert(unreadable.reasons.head.contains("could not be read"), unreadable.toString)

    // a symbolic link inside a class root fails
    Files.createSymbolicLink(roots.hadoop.resolve("link.class"), roots.hadoop.resolve(HadoopMarker))
    val linked = verifier(roots).verify(repo, h)
    assertEquals(linked.status, ArtifactStatus.Failed)
    assert(linked.reasons.exists(_.contains("symbolic link")), linked.toString)

  test("invariants: verified needs no reasons, verified-clean needs verified AND clean"):
    val verified =
      ArtifactVerification(ArtifactStatus.Verified, Vector(), Some("ee" * 32), Some("ff" * 32))
    val failed = verified.copy(status = ArtifactStatus.Failed, reasons = Vector("x"))
    assert(verified.copy(reasons = Vector("x")).problems.nonEmpty)
    assert(failed.copy(reasons = Vector()).problems.nonEmpty)
    assert(verified.copy(classesSha256 = None).problems.nonEmpty)
    val clean = GitState("1" * 40, 0, CodeProvenance.EmptySha256)
    val ok = CodeProvenance.decide(clean, verified, allowDirty = false, None).toOption.get
    assertEquals(ok.problems, Vector())
    assert(ok.copy(artifact = failed).problems.exists(_.contains("contradicts")))
    assert(ok.copy(hiddenFlagEntries = 1).problems.exists(_.contains("contradicts")))
    assert(ok.copy(provenance = ProvenanceLevel.Unverified).problems.nonEmpty)
    val failedRun =
      CodeProvenance.decide(clean, failed, allowDirty = true, Some(Inventory)).toOption.get
    assertEquals(failedRun.provenance, ProvenanceLevel.Unverified)
    assertEquals(failedRun.treeState, TreeState.Clean)
    assert(failedRun.copy(provenance = ProvenanceLevel.VerifiedClean).problems.nonEmpty)
    assert(failedRun.copy(inventorySha256 = None).problems.nonEmpty)
    assert(CodeProvenance.decide(clean, failed, allowDirty = false, Some(Inventory)).isLeft)
    val unavailable = failed.copy(status = ArtifactStatus.Unavailable)
    assert(CodeProvenance.decide(clean, unavailable, allowDirty = false, None).isLeft)

  // ------------------------------------------------------------------ real build

  /** Fails with a clear message when no `git` executable can be run. The production probe and
    * verifier need git, so the real-git checks of this suite are required, never skipped.
    */
  private def requireGit(): Unit =
    val version =
      try git(outsideBase, "--version")
      catch
        case NonFatal(e) =>
          fail(
            "this test requires a runnable `git` executable on PATH (real git is part of the " +
              s"code-provenance contract and is never skipped): $e"
          )
    assert(version.startsWith("git version"), version)

  test(
    "real-build self-consistency: executing classes equal the build record; a source export of " +
      "its inputs is refused, and verifies clean once committed as a fresh repository"
  ):
    requireGit()
    val roots =
      ExecutingRoots.of(RunId.getClass, RunIngestion.getClass).fold(e => fail(e), identity)
    val recordBytes = Files.readAllBytes(roots.hadoop.resolve(BuildRecord.RecordRelPath))
    val rec = BuildRecord.parse(recordBytes).fold(e => fail(e), identity)
    assert(rec.managedInputs.isEmpty)
    // artifact bytes: the record's class roots equal the executing directories (independent hash)
    assertEquals(rec.classRoot("core").get.files, files(roots.core))
    assertEquals(rec.classRoot("hadoop").get.files, files(roots.hadoop))
    assertEquals(
      BuildRecordVerifier.shadowed(rec, roots, roots.shadowCheck.get),
      Vector.empty[String]
    )
    // A source export: the record's inputs, read from the source tree under test (its git
    // metadata is never read, so a tree without .git works), copied into a fresh directory outside
    // the build root that has no git metadata of its own.
    val snapshot = outsideTempDir("prov-export")
    rec.inputs.foreach { i =>
      val from = TestSupport.repoRoot.resolve(i.path)
      assert(Files.isRegularFile(from), s"recorded build input ${i.path} is missing at $from")
      val to = snapshot.resolve(i.path)
      Files.createDirectories(to.getParent)
      Files.copy(from, to)
    }
    // The production entry point refuses a directory that is not a git work-tree top, even on the
    // explicit dirty route: exit 3 before anything is written, no code.provenance recorded.
    val verifier = RunIngestion.executingVerifier()
    val noGit = prepare(snapshot, verifier, dirtyRoute)
    assertEquals(noGit.left.toOption.map(_.exitCode), Some(3), noGit.toString)
    assert(noGit.left.toOption.get.messages.mkString.contains("code identity"), noGit.toString)
    // The same export committed as a fresh repository; git computes the blob ids, and no host
    // line-ending, attribute or exclude configuration changes the committed bytes or file set.
    git(snapshot, "init", "-q")
    git(
      snapshot,
      "-c",
      "core.autocrlf=false",
      "-c",
      "core.attributesFile=/dev/null",
      "-c",
      "core.excludesFile=/dev/null",
      "add",
      "-A",
      "-f",
      "--",
      "."
    )
    git(snapshot, "commit", "-q", "-m", "source export")
    // the real probe and the real verifier (shadow check included): the record's inputs equal the
    // source files by git blob id, so the real build is verified-clean against that HEAD
    val state = ProcessGitProbe().probe(snapshot).fold(e => fail(e), identity)
    assertEquals(state.head, head(snapshot))
    assertEquals(state.treeState, TreeState.Clean, state.toString)
    val a = verifier.verify(snapshot, state.head)
    assertEquals(a.status, ArtifactStatus.Verified, a.reasons.mkString(" | "))
    assertEquals(a.classesSha256, Some(classesDigest(roots.core, roots.hadoop)))
    assertEquals(a.buildRecordSha256, Some(sha256(recordBytes)))
    assertEquals(
      CodeProvenance.decide(state, a, allowDirty = false, None).map(_.provenance),
      Right(ProvenanceLevel.VerifiedClean)
    )
    // end to end through prepare(): the attestation the run would record
    val ok = prepare(snapshot, verifier).fold(r => fail(r.messages.mkString), identity)
    assertEquals(ok.codeRevision, state.head)
    assertEquals(ok.attestation.map(_.code.provenance), Some(ProvenanceLevel.VerifiedClean))
