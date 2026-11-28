package scholarchain.hadoop.pipeline

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.nio.file.attribute.PosixFilePermissions

import scholarchain.core.id.Hashing
import scholarchain.core.json.Wire
import scholarchain.core.provenance.RunManifest
import scholarchain.hadoop.{RunIngestion, TestSupport}

/** The production entry point [[RunIngestion]]: argument parsing, run-configuration loading, the
  * code-identity decision (a dirty tree is refused, or run labelled dirty, never clean) and the
  * read-only git probe. One end-to-end run uses small generated fixtures (no new data).
  */
class RunIngestionSuite extends BoundedSuite:
  private val Head = "0123456789abcdef0123456789abcdef01234567"
  private val Inventory = "ab" * 32
  private val StatusSha = "cd" * 32

  private final class FakeProbe(s: Either[String, GitState]) extends GitProbe:
    @volatile var calls = 0
    def probe(repo: Path): Either[String, GitState] =
      calls += 1
      s

  /** Artifact verification stub (the real verifier is exercised in ArtifactProvenanceSuite). */
  private final class FakeVerifier(a: ArtifactVerification) extends ArtifactVerifier:
    @volatile var calls = 0
    def verify(repo: Path, head: String): ArtifactVerification =
      calls += 1
      a

  private val verified =
    ArtifactVerification(ArtifactStatus.Verified, Vector.empty, Some("ee" * 32), Some("ff" * 32))

  private val clean = GitState(Head, 0, Hashing.sha256Hex(Array.emptyByteArray))
  private val dirty = GitState(Head, 3, StatusSha)

  private val exampleConfig: Path =
    TestSupport.repoRoot.resolve("modules/hadoop/conf/kdd2023-sample.run.conf")

  private def baseArgs(config: Path, inputRoot: Path, out: Path): Vector[String] = Vector(
    "--config",
    config.toString,
    "--input-root",
    inputRoot.toString,
    "--out",
    out.toString,
    "--repo",
    TestSupport.repoRoot.toString
  )

  // ------------------------------------------------------------------ arguments

  test("parseArgs: required options, unknown and repeated options, value checks"):
    val missing = RunIngestion.parseArgs(Vector()).left.toOption.get
    assertEquals(
      missing.toSet,
      Set(
        "--config is required",
        "--input-root is required",
        "--out is required",
        "--repo is required"
      )
    )
    assert(
      RunIngestion.parseArgs(Vector("--bogus", "x")).left.toOption.get.head.contains("unknown")
    )
    assert(RunIngestion.parseArgs(Vector("--out", "a", "--out", "b")).isLeft)
    assert(RunIngestion.parseArgs(Vector("--out")).left.toOption.get.head.contains("needs a value"))
    val base = baseArgs(Path.of("/c"), Path.of("/i"), Path.of("/o"))
    val ok = RunIngestion.parseArgs(base).toOption.get
    assertEquals(ok.allowDirty, false)
    assertEquals(ok.inventorySha256, None)
    def err(extra: String*) = RunIngestion.parseArgs(base ++ extra).left.toOption.get.mkString
    assert(err("--allow-dirty-tree", "yes").contains("true or false"))
    assert(err("--code-inventory-sha256", "XYZ").contains("64 lowercase hex"))
    assert(err("--ingest-run-id", "run-nope").contains("--ingest-run-id"))
    val inv = RunIngestion
      .parseArgs(
        base ++ Vector(
          "--allow-dirty-tree",
          "true",
          "--code-inventory-sha256",
          "sha256:" + Inventory
        )
      )
      .toOption
      .get
    assertEquals(inv.allowDirty, true)
    assertEquals(inv.inventorySha256, Some(Inventory))
    val same = "run-123e4567-e89b-42d3-a456-426614174000"
    assert(err("--ingest-run-id", same, "--derived-run-id", same).contains("must differ"))

  // ------------------------------------------------------------------ code identity

  test("CodeProvenance.decide: clean runs; dirty is refused unless allowed with an inventory"):
    val c = CodeProvenance.decide(clean, verified, allowDirty = false, None).toOption.get
    assertEquals(c.treeState, TreeState.Clean)
    assertEquals(c.provenance, ProvenanceLevel.VerifiedClean)
    val cp = c.parameters.toMap
    assertEquals(cp("code.treeState"), "clean")
    assertEquals(cp("code.provenance"), "verified-clean")
    val refused = CodeProvenance.decide(dirty, verified, allowDirty = false, Some(Inventory))
    assert(refused.left.toOption.get.contains("refusing to run"), refused.toString)
    assert(CodeProvenance.decide(dirty, verified, allowDirty = true, None).isLeft)
    val d = CodeProvenance.decide(dirty, verified, allowDirty = true, Some(Inventory)).toOption.get
    assertEquals(d.provenance, ProvenanceLevel.Unverified)
    val p = d.parameters.toMap
    assertEquals(p("code.provenance"), "unverified")
    assertEquals(p("code.treeState"), "dirty")
    assertEquals(p("code.gitHead"), Head)
    assertEquals(p("code.statusEntries"), "3")
    assertEquals(p("code.inventorySha256"), Inventory)
    assertEquals(p("code.inventoryAttestation"), "caller-supplied")
    assert(p("code.revisionMeaning").contains("MODIFIED"))
    // a provenance that claims clean with status entries is invalid (never mislabelled)
    assert(d.copy(treeState = TreeState.Clean).problems.exists(_.contains("contradicts")))
    assert(d.copy(inventorySha256 = None).problems.nonEmpty)

  test("PorcelainZ counts entries, including rename origins"):
    def z(s: String) = s.replace('|', '\u0000').getBytes(UTF_8)
    assertEquals(PorcelainZ.entries(Array.emptyByteArray), Right(0))
    assertEquals(PorcelainZ.entries(z(" M a.scala|?? b/c.txt|")), Right(2))
    assertEquals(PorcelainZ.entries(z("R  new.scala|old.scala| D gone|")), Right(2))
    assert(PorcelainZ.entries(z("garbage|")).isLeft)
    assert(PorcelainZ.entries(z("R  new.scala|")).isLeft)

  /** A fake `git` executable answering the four probe commands (written to a temp dir; `ls-files`
    * reports no flagged index entry).
    */
  private def fakeGit(repo: Path, head: String, status: String, statusExit: Int = 0): Path =
    val dir = TestSupport.tempDir("fake-git")
    val script = dir.resolve("git")
    val body =
      s"""#!/bin/sh
         |for a in "$$@"; do
         |  case "$$a" in
         |    --show-toplevel) printf '%s\\n' '${repo.toRealPath()}'; exit 0;;
         |    --verify) printf '%s\\n' '$head'; exit 0;;
         |    status) printf '$status'; exit $statusExit;;
         |    ls-files) exit 0;;
         |  esac
         |done
         |echo "unexpected: $$*" >&2; exit 64
         |""".stripMargin
    Files.writeString(script, body, UTF_8)
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
    script

  test("ProcessGitProbe: reads HEAD and status through git; failures are refusals"):
    val repo = TestSupport.tempDir("probe-repo")
    val cleanGit = ProcessGitProbe(fakeGit(repo, Head, "").toString)
    assertEquals(
      cleanGit.probe(repo),
      Right(GitState(Head, 0, Hashing.sha256Hex(Array.emptyByteArray)))
    )
    val dirtyGit = ProcessGitProbe(fakeGit(repo, Head, " M a\\000?? b\\000").toString)
    val ds = dirtyGit.probe(repo).toOption.get
    assertEquals(ds.statusEntries, 2)
    assertEquals(ds.treeState, TreeState.Dirty)
    assert(ProcessGitProbe(fakeGit(repo, "not-a-sha", "").toString).probe(repo).isLeft)
    assert(ProcessGitProbe(fakeGit(repo, Head, "", statusExit = 128).toString).probe(repo).isLeft)
    val other = TestSupport.tempDir("probe-other")
    assert(cleanGit.probe(other).left.toOption.get.contains("not the top"))
    assert(ProcessGitProbe(repo.resolve("no-such-git").toString).probe(repo).isLeft)

  test("ProcessGitProbe with the real git refuses a directory that is not a work-tree top"):
    // java.io.tmpdir of the test JVM lies below the module target: git either finds the enclosing
    // repository (whose top is not this directory) or fails; both are refusals
    assert(ProcessGitProbe().probe(TestSupport.tempDir("probe-real")).isLeft)

  // ------------------------------------------------------------------ run configuration

  test("the committed example run configuration loads and resolves the committed samples"):
    val rc = RunConfig.load(exampleConfig).fold(e => fail(e.mkString("; ")), identity)
    assertEquals(rc.sha256, Hashing.sha256Hex(Files.readAllBytes(exampleConfig)))
    assertEquals(rc.settings.limits.maxInputBytes, 16L * 1024 * 1024)
    assertEquals(rc.settings.limits.maxEnvelopeBytes, 1024 * 1024)
    val (seed, src) = rc.seeds(PipelineFixtures.datasetsRoot).fold(e => fail(e.mkString), identity)
    val s = seed.asInstanceOf[DblpSparqlSeed]
    assertEquals(s.snapshot, PipelineFixtures.SampleSnapshot)
    assertEquals(s.worksFiles, PipelineFixtures.sparqlSeed().worksFiles)
    assertEquals(s.authorshipsFiles, PipelineFixtures.sparqlSeed().authorshipsFiles)
    assertEquals(src, Some(PipelineFixtures.sampleSources()))
    assertEquals(rc.settings.canonicalLines, TestSupport.settings.canonicalLines)

  private def runBlock(body: String): String =
    val example = Files.readString(exampleConfig, UTF_8)
    example.substring(0, example.indexOf("scholarchainHadoopRun")) + body

  private def loadRun(body: String): Either[Vector[String], RunConfig] =
    val f = TestSupport.tempDir("run-conf").resolve("run.conf")
    Files.writeString(f, runBlock(body), UTF_8)
    RunConfig.load(f)

  test("run configuration errors: paths, empty lists, unknown keys, repeats, routes"):
    def errs(body: String): String = loadRun(body).left.toOption.map(_.mkString("; ")).getOrElse("")
    def sparql(works: String, extra: String = "") =
      s"""scholarchainHadoopRun { runConfigVersion = 1
         |  dblp { route = sparql, snapshot = "s", snapshotYear = 2026, works = $works, authorships = ["a.json"] $extra }
         |}""".stripMargin
    assert(loadRun(sparql("""["w1.json", "d/w2.json"]""")).isRight)
    assert(errs(sparql("""["/abs/w.json"]""")).contains("relative path"))
    assert(errs(sparql("""["../w.json"]""")).contains("'..'"))
    assert(errs(sparql("[]")).contains("at least one file"))
    assert(errs(sparql("""["w.json", "w.json"]""")).contains("more than once"))
    assert(errs(sparql("""["a.json"]""")).contains("more than one role"))
    assert(errs(sparql("""["w.json"]""", ", workz = []")).contains("dblp.workz is not a known key"))
    assert(
      errs("scholarchainHadoopRun { runConfigVersion = 2, dblp { route = sparql } }").contains(
        "must be 1"
      )
    )
    assert(
      errs("scholarchainHadoopRun { runConfigVersion = 1, dblp { route = rdf } }").contains(
        "sparql or xml"
      )
    )
    assert(errs("").contains("scholarchainHadoopRun block is missing"))
    val xml =
      """scholarchainHadoopRun { runConfigVersion = 1
        |  dblp { route = xml, snapshot = "x", snapshotYear = 2026, charset = "UTF-8", files = ["a.xml", "b.xml"] }
        |  sources { orcid { snapshot = "o", files = ["o1.json", "o2.json"] } }
        |}""".stripMargin
    val rc = loadRun(xml).fold(e => fail(e.mkString), identity)
    val root = Path.of("/in")
    val (seed, src) = rc.seeds(root).toOption.get
    assertEquals(
      seed.asInstanceOf[DblpXmlSeed].files,
      Vector(root.resolve("a.xml"), root.resolve("b.xml"))
    )
    assertEquals(src.get.orcidRole.get.files.size, 2)
    assertEquals(src.get.openalexRole, None)
    assert(errs(xml.replace("orcid {", "orcidd {")).contains("not a known key"))

  // ------------------------------------------------- run configuration: one read, no includes

  private def exampleText: String = Files.readString(exampleConfig, UTF_8)

  private def includeRefused(r: Either[Vector[String], ?]): Boolean =
    r.left.toOption.exists(_.exists(_.contains(RunConfigSource.IncludeRefused)))

  test("every HOCON include form is refused with a clear error (exit 2, nothing written)"):
    val dir = TestSupport.tempDir("run-conf-include")
    val sibling = dir.resolve("sibling.conf")
    Files.writeString(sibling, "scholarchainHadoop { reducers = 1 }\n", UTF_8)
    val forms = Vector(
      "include \"sibling.conf\"",
      s"include file(\"$sibling\")",
      s"include required(file(\"$sibling\"))",
      s"include url(\"${sibling.toUri}\")",
      // core's reference.conf IS on the classpath: following it would succeed silently
      "include classpath(\"reference.conf\")",
      "include required(\"sibling.conf\")",
      // a missing target is refused too (not silently ignored)
      "include \"no-such-file.conf\""
    )
    forms.zipWithIndex.foreach { (line, i) =>
      val f = dir.resolve(s"top-$i.conf")
      Files.writeString(f, exampleText + "\n" + line + "\n", UTF_8)
      val r = RunConfig.load(f)
      assert(includeRefused(r), s"$line: $r")
      assert(r.left.toOption.get.mkString.contains("found: include"), s"$line: $r")
    }
    // nested inside a block
    val nested = dir.resolve("nested.conf")
    Files.writeString(
      nested,
      exampleText
        .replace("scholarchainHadoop {\n", "scholarchainHadoop {\n  include \"sibling.conf\"\n"),
      UTF_8
    )
    assert(includeRefused(RunConfig.load(nested)))
    assert(includeRefused(PipelineSettings.load(nested)))
    // the entry point refuses with exit 2 before anything is written
    val out = TestSupport.tempDir("ri-include").resolve("out")
    val e = new ByteArrayOutputStream()
    val code = RunIngestion.run(
      baseArgs(nested, PipelineFixtures.datasetsRoot, out),
      FakeProbe(Right(clean)),
      FakeVerifier(verified),
      new PrintStream(new ByteArrayOutputStream()),
      new PrintStream(e)
    )
    assertEquals(code, 2)
    assert(e.toString(UTF_8).contains("include directives are not allowed"), e.toString(UTF_8))
    assert(!Files.exists(out))

  test("an edited sibling file cannot change the effective configuration under the same hash"):
    val dir = TestSupport.tempDir("run-conf-sibling")
    val sibling = dir.resolve("sibling.conf")
    val withInclude = dir.resolve("with-include.conf")
    Files.writeString(withInclude, exampleText + "\ninclude \"sibling.conf\"\n", UTF_8)
    val plain = dir.resolve("plain.conf")
    Files.writeString(plain, exampleText, UTF_8)
    val loads = Vector("reducers = 1", "reducers = 2", "maxInputBytes = 1").map { v =>
      Files.writeString(sibling, s"scholarchainHadoop { $v }\n", UTF_8)
      // files a HOCON loader might pick up next to the configuration
      Files.writeString(dir.resolve("application.conf"), s"scholarchainHadoop { $v }\n", UTF_8)
      Files.writeString(dir.resolve("reference.conf"), s"scholarchainHadoop { $v }\n", UTF_8)
      (RunConfig.load(withInclude), RunConfig.load(plain))
    }
    // with an include: refused whatever the sibling says (no (hash, effective config) pair varies)
    loads.foreach((inc, _) => assert(includeRefused(inc), inc.toString))
    // without one: identical result (settings, inputs, hash) whatever the neighbours say
    val plains = loads.map(_._2.fold(e => fail(e.mkString("; ")), identity))
    assertEquals(plains.distinct.size, 1)
    assertEquals(plains.head.sha256, Hashing.sha256Hex(Files.readAllBytes(plain)))
    assertEquals(plains.head.settings.limits.reducers, 2)

  test("the recorded hash and the effective configuration come from the same bytes"):
    val dir = TestSupport.tempDir("run-conf-bytes")
    val a = exampleText.getBytes(UTF_8)
    val bText = exampleText.replace("  reducers = 2\n", "  reducers = 1\n")
    assertNotEquals(bText, exampleText)
    val b = bText.getBytes(UTF_8)
    val f = dir.resolve("run.conf")
    Files.write(f, b)
    // parsing bytes A never consults the file on disk (which holds B)
    val fromA = RunConfig.fromBytes(f.toString, a).fold(e => fail(e.mkString("; ")), identity)
    assertEquals(fromA.sha256, Hashing.sha256Hex(a))
    assertEquals(fromA.settings.limits.reducers, 2)
    // load = one read + fromBytes of exactly what was read
    val loaded = RunConfig.load(f).fold(e => fail(e.mkString("; ")), identity)
    assertEquals(loaded, RunConfig.fromBytes(f.toString, Files.readAllBytes(f)).toOption.get)
    assertEquals(loaded.sha256, Hashing.sha256Hex(b))
    assertEquals(loaded.settings.limits.reducers, 1)
    val src = RunConfigSource.read(f).fold(e => fail(e.mkString), identity)
    assertEquals(src.sha256, Hashing.sha256Hex(b))
    assertEquals(src.text.getBytes(UTF_8).toVector, b.toVector)
    // bytes that are not UTF-8 are refused (no lossy decoding between hash and parse)
    val bad = dir.resolve("bad.conf")
    Files.write(
      bad,
      b ++ "\n# ".getBytes(UTF_8) ++ Array(0xff.toByte, 0xfe.toByte) ++ Array('\n'.toByte)
    )
    val r = RunConfig.load(bad)
    assert(r.left.toOption.exists(_.exists(_.contains("not valid UTF-8"))), r.toString)

  test("an input-limit refusal exits 1 (pipeline failure) and writes no run directory"):
    val in = TestSupport.tempDir("ri-limit-in")
    Files.write(in.resolve("w.json"), Array.fill[Byte](1024 * 1024 + 1)(' '.toByte))
    Files.writeString(in.resolve("a.json"), "{}", UTF_8)
    val conf = in.resolve("limit.conf")
    Files.writeString(
      conf,
      runBlock(
        """scholarchainHadoopRun { runConfigVersion = 1
          |  dblp { route = sparql, snapshot = "s", snapshotYear = 2026, works = ["w.json"], authorships = ["a.json"] }
          |}""".stripMargin
      ),
      UTF_8
    )
    val out = TestSupport.tempDir("ri-limit").resolve("out")
    val e = new ByteArrayOutputStream()
    val code = RunIngestion.run(
      baseArgs(conf, in, out),
      FakeProbe(Right(clean)),
      FakeVerifier(verified),
      new PrintStream(new ByteArrayOutputStream()),
      new PrintStream(e)
    )
    assertEquals(code, 1, e.toString(UTF_8))
    assert(e.toString(UTF_8).contains("run failed"), e.toString(UTF_8))
    assert(e.toString(UTF_8).contains("maxEnvelopeBytes"), e.toString(UTF_8))
    assert(!Files.exists(out.resolve("s")), "no run directory")

  // ------------------------------------------------------------------ entry point

  test("a dirty tree is refused before anything is written (exit 3)"):
    val out = TestSupport.tempDir("ri-dirty").resolve("out")
    val e = new ByteArrayOutputStream()
    val code = RunIngestion.run(
      baseArgs(exampleConfig, PipelineFixtures.datasetsRoot, out),
      FakeProbe(Right(dirty)),
      FakeVerifier(verified),
      new PrintStream(new ByteArrayOutputStream()),
      new PrintStream(e)
    )
    assertEquals(code, 3)
    assert(e.toString(UTF_8).contains("refusing to run"), e.toString(UTF_8))
    assert(!Files.exists(out))
    val probeFailure = RunIngestion.prepare(
      baseArgs(exampleConfig, PipelineFixtures.datasetsRoot, out),
      FakeProbe(Left("not a git repository")),
      FakeVerifier(verified)
    )
    assertEquals(probeFailure.left.toOption.map(_.exitCode), Some(3))

  test("usage and configuration errors exit 2 without probing or writing"):
    val out = TestSupport.tempDir("ri-usage").resolve("out")
    val probe = FakeProbe(Right(clean))
    val verifier = FakeVerifier(verified)
    val r1 = RunIngestion.prepare(Vector("--config"), probe, verifier)
    assertEquals(r1.left.toOption.map(_.exitCode), Some(2))
    val badConf = TestSupport.tempDir("ri-badconf").resolve("bad.conf")
    Files.writeString(badConf, runBlock(""), UTF_8)
    val r2 =
      RunIngestion.prepare(baseArgs(badConf, PipelineFixtures.datasetsRoot, out), probe, verifier)
    assertEquals(r2.left.toOption.map(_.exitCode), Some(2))
    assertEquals(probe.calls, 0)
    assertEquals(verifier.calls, 0)
    assert(!Files.exists(out))

  test("prepare: a clean tree gives a request carrying the real HEAD and the config digest"):
    val out = TestSupport.tempDir("ri-clean").resolve("out")
    val req = RunIngestion
      .prepare(
        baseArgs(exampleConfig, PipelineFixtures.datasetsRoot, out),
        FakeProbe(Right(clean)),
        FakeVerifier(verified)
      )
      .fold(r => fail(r.messages.mkString), identity)
    assertEquals(req.codeRevision, Head)
    assertEquals(req.attestation.map(_.code.treeState), Some(TreeState.Clean))
    assertEquals(req.attestation.map(_.code.provenance), Some(ProvenanceLevel.VerifiedClean))
    assertEquals(
      req.attestation.map(_.runConfigSha256),
      Some(Hashing.sha256Hex(Files.readAllBytes(exampleConfig)))
    )
    assertNotEquals(req.ingestRunId, req.derivedRunId)
    assert(!Files.exists(out))

  test("end to end on generated multi-file inputs: a dirty tree runs only labelled dirty"):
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
    val conf = TestSupport.tempDir("ri-e2e-conf").resolve("run.conf")
    Files.writeString(conf, runBlock(body), UTF_8)
    val out = TestSupport.tempDir("ri-e2e").resolve("out")
    val stdout = new ByteArrayOutputStream()
    val stderr = new ByteArrayOutputStream()
    val args = baseArgs(conf, layout.root, out) ++
      Vector("--allow-dirty-tree", "true", "--code-inventory-sha256", Inventory)
    val code = RunIngestion.run(
      args,
      FakeProbe(Right(dirty)),
      FakeVerifier(verified),
      new PrintStream(stdout),
      new PrintStream(stderr),
      PipelineFixtures.currentControl.value
    )
    assertEquals(code, 0, stderr.toString(UTF_8))
    val summary = ujson.read(stdout.toString(UTF_8).trim)
    assertEquals(summary("treeState").str, "dirty")
    assertEquals(summary("codeRevision").str, Head)
    val dirs = Vector(summary("ingestRunDir").str, summary("derivedRunDir").str).map(Path.of(_))
    dirs.foreach { d =>
      val m = Wire
        .decode[RunManifest](Files.readString(d.resolve("_manifest/run-manifest.json"), UTF_8).trim)
        .fold(f => fail(f.mkString), identity)
      assertEquals(m.codeRevision, Head)
      assertEquals(m.parameters("code.treeState"), "dirty")
      assertEquals(m.parameters("code.provenance"), "unverified")
      assertEquals(m.parameters("code.inventorySha256"), Inventory)
      assertEquals(m.parameters("code.statusSha256"), StatusSha)
      assertEquals(m.parameters("run.configSha256"), Hashing.sha256Hex(Files.readAllBytes(conf)))
      assert(!m.parameters.values.exists(_ == "clean"), m.parameters.toString)
    }
