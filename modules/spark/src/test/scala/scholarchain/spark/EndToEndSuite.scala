package scholarchain.spark

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.HexFormat

import scholarchain.core.enums.*
import scholarchain.core.id.*
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.*
import scholarchain.core.provenance.{DatasetInput, Provenance, RunManifest}
import scholarchain.core.validation.{Normalize, SourceYear}

/** SYNTHETIC input runs written as real core wire lines (Phase 4 hadoop layout and ER layout),
  * built from fixture F1, for the main entry point.
  */
object E2EInputs:
  val Ingest = "run-11111111-1111-4111-8111-111111111111"
  val Derive = "run-22222222-2222-4222-8222-222222222222"
  val ErResearcher = "run-33333333-3333-4333-8333-333333333333"
  val ErWork = "run-44444444-4444-4444-8444-444444444444"
  private def run(s: String) = RunId.parse(s).toOption.get
  private def src(s: String) = SourceRecordId.parse(s).toOption.get
  private def ref(s: String) = StableRef.parse(s).toOption.get
  private val Hex = "0123456789abcdef" * 4

  private def dblp(workId: String, step: String) = Provenance(
    sourceType = SourceType.DBLP,
    sourceRecordId = Some(src(workId)),
    snapshot = Some("synthetic-snapshot"),
    inputRunIds = Vector.empty,
    step = step,
    stepVersion = "synthetic",
    runId = run(Ingest)
  )
  private val erProv = Provenance(
    sourceType = SourceType.SCHOLARCHAIN,
    inputRunIds = Vector(run(Ingest), run(Derive)),
    supportRef = Some("synthetic-er"),
    step = "entity-resolution.cluster",
    stepVersion = "er-resolution-v1",
    runId = run(ErResearcher)
  )

  private def lines[T](xs: Seq[T])(using RecordCodec[T]): String =
    xs.map(x => Wire.encode(x).fold(e => throw IllegalStateException(e.toString), identity))
      .mkString("", "\n", "\n")

  private def write(dir: Path, name: String, text: String): Unit =
    Files.createDirectories(dir)
    Files.writeString(dir.resolve(name), text, UTF_8)

  private def dataset(dir: Path, text: String): Unit =
    write(dir, "part-r-00000", text)
    write(dir, "_SUCCESS", "")
    write(dir, ".part-r-00000.crc", "not data")

  def manifest(
      id: String,
      parents: Seq[String],
      step: String,
      params: Map[String, String]
  ): RunManifest =
    RunManifest(
      runId = run(id),
      parentRunIds = parents.map(run).toVector,
      step = step,
      stepVersion = "synthetic",
      codeRevision = Hex.take(40),
      configVersion = 1,
      configHash = "sha256:" + Hex,
      inputs =
        if parents.isEmpty then
          Vector(DatasetInput(SourceType.DBLP, "synthetic-snapshot", "sha256:" + Hex, "samples/x"))
        else Vector.empty,
      parameters = params,
      outputSchemaVersions = Vector("work-v1"),
      createdAt = "2026-11-11T00:00:00Z"
    )

  def person(orcid: String, rors: Seq[String]): SourcePerson =
    val prov = Provenance(
      sourceType = SourceType.ORCID,
      sourceRecordId = Some(src(s"orcid:$orcid")),
      snapshot = Some("orcid-synthetic"),
      inputRunIds = Vector.empty,
      step = "hadoop.source-normalize",
      stepVersion = "synthetic",
      runId = run(Ingest)
    )
    val (text, f0) = Normalize.orcid(orcid, "orcid")
    val emps = rors.zipWithIndex.map { (r, i) =>
      SourceEmployment.of(
        Some("Org"),
        Some(s"https://ror.org/$r"),
        Some("ROR"),
        s"employments[$i]",
        prov
      )
    }
    SourcePerson(
      src(s"orcid:$orcid"),
      text,
      Some("Given"),
      Some("Family"),
      None,
      Vector.empty,
      emps.map(_._1).toVector,
      f0 ++ emps.flatMap(_._2),
      prov
    )

  /** Writes the four runs of fixture `fx` (default F1) under `root`; returns their directories. */
  def write(root: Path, fx: Fixture = F1.fixture): Map[String, Path] =
    val ingest = root.resolve(s"run=$Ingest")
    val derive = root.resolve(s"run=$Derive")
    val erR = root.resolve("er/researcher")
    val erW = root.resolve("er/work")
    def work(w: FixtureWork): WorkRecord =
      val id = Ids.work(w.n)
      val title = s"Synthetic work ${w.n}"
      val prov = dblp(id, "hadoop.dblp-sparql-extract")
      WorkRecord(
        workId = WorkId.parse(id).toOption.get,
        source = SourceType.DBLP,
        sourceRecordId = src(id),
        title = title,
        normalizedTitle = Normalize.title(title),
        year = w.year.map(y => SourceYear(y.toString, Some(y))),
        authors = (1 to w.authors).toVector.map { p =>
          val name = s"Author ${w.n} $p"
          AuthorMention(
            AuthorMentionId.parse(Ids.mention(w.n, p)).toOption.get,
            WorkId.parse(id).toOption.get,
            p,
            name,
            Normalize.name(name),
            Vector.empty,
            prov
          )
        },
        externalIds = Vector.empty,
        findings = Vector.empty,
        provenance = prov
      )
    val works = fx.works.map(work)
    val dup = fx.duplicateLines.flatMap(n => works.find(_.workId.value == Ids.work(n)))
    dataset(ingest.resolve("jobs/dblp-sparql-extract/work"), lines(works ++ dup))
    dataset(
      ingest.resolve("jobs/dblp-sparql-extract/dblp-work-metadata"),
      lines(fx.works.map { w =>
        val id = Ids.work(w.n)
        DblpWorkMetadata(
          WorkId.parse(id).toOption.get,
          src(id),
          DblpRecordType.INPROCEEDINGS,
          Some("TEST"),
          None,
          Vector.empty,
          Vector.empty,
          None,
          dblp(id, "hadoop.dblp-sparql-extract")
        )
      })
    )
    val year = fx.works.map(w => Ids.work(w.n) -> w.year).toMap
    dataset(
      ingest.resolve("jobs/coauthor-pair-expansion/coauthor-pair-candidate"),
      lines(fx.candidates.map { (w, a, b) =>
        val ma = AuthorMentionId.parse(a).toOption.get
        val mb = AuthorMentionId.parse(b).toOption.get
        CoauthorPairCandidate(
          WorkId.parse(w).toOption.get,
          year(w),
          ma,
          ma.position,
          mb,
          mb.position,
          dblp(w, "hadoop.coauthor-pair-expansion")
        )
      })
    )
    dataset(
      ingest.resolve("jobs/source-normalize/source-person"),
      lines(fx.persons.map((o, emps) => person(o, emps.filter(_._1 == "ROR").map(_._2))))
    )
    dataset(
      ingest.resolve("jobs/source-normalize/institution"),
      fx.institutions.map((n, r) => Fixture.institutionLine(n, r)).mkString("", "\n", "\n")
    )
    dataset(
      erR.resolve("canonical-researcher"),
      lines(fx.researchers.map { r =>
        val orcid = r.id.stripPrefix("orcid:")
        CanonicalResearcher(
          ResearcherId.parse(r.id).toOption.get,
          s"Researcher ${r.id.takeRight(4)}",
          Vector(
            ExternalIdentifier(
              IdentifierScheme.ORCID,
              s"https://orcid.org/$orcid",
              Some(orcid),
              erProv
            )
          ),
          r.mentions.map(m => AuthorMentionId.parse(m).toOption.get),
          None,
          r.confidence,
          MatchOutcome.valueOf(r.status),
          "er-resolution-v1.synthetic",
          erProv
        )
      })
    )
    dataset(
      erR.resolve("match-decision"),
      lines(fx.decisions.map { (s, t, outcome) =>
        MatchDecision(
          MatchDecisionId.of(ref(s), ref(t), "er-resolution-v1.synthetic", run(ErResearcher)),
          ref(s),
          ref(t),
          Map.empty,
          Vector.empty,
          MatchOutcome.valueOf(outcome),
          0.99,
          Vector.empty,
          "er-resolution-v1.synthetic",
          None,
          "2026-11-11T00:00:00Z",
          run(ErResearcher),
          erProv
        )
      })
    )
    val m = Map(
      ingest -> manifest(
        Ingest,
        Seq(),
        "hadoop.ingest",
        Map("ingestion.maxPairExpansionTeamSize" -> "500")
      ),
      derive -> manifest(Derive, Seq(Ingest), "hadoop.derive", Map()),
      erR -> manifest(ErResearcher, Seq(Ingest, Derive), "entity-resolution.resolve", Map()),
      erW -> manifest(ErWork, Seq(Ingest, Derive), "entity-resolution.resolve", Map())
    )
    m.foreach((dir, man) => write(dir.resolve("_manifest"), "run-manifest.json", lines(Seq(man))))
    Map("ingest" -> ingest, "derive" -> derive, "erResearcher" -> erR, "erWork" -> erW)

/** The main entry point end to end on synthetic input runs: exit codes, the run manifest written
  * first (file-set-sha256-v1 input labels), Parquet export, export-manifest-v2 (scratch, UNVERIFIED
  * consumers, logical-content-v2 digests, emptyReasons, file-set digests) with the file-checksum-v1
  * side dataset checked independently against the files on disk, the run metrics and the gate.
  */
class EndToEndSuite extends SparkSuite:
  private lazy val inputs = E2EInputs.write(TestSpark.newDir("e2e-inputs-"))

  private def args(out: Path, cap: Int): Vector[String] =
    args(out, cap, TestSpark.newDir("e2e-ckpt-"))

  private def args(out: Path, cap: Int, checkpoint: Path): Vector[String] =
    argsFor(inputs, out, cap, checkpoint)

  private def argsFor(
      inputs: Map[String, Path],
      out: Path,
      cap: Int,
      checkpoint: Path
  ): Vector[String] =
    val pairs = TestSpark.newDir("pairs-").resolve("pairs.txt")
    Files.writeString(pairs, s"# synthetic\n${F1.R(4)} ${F1.R(7)}\n", UTF_8)
    Vector(
      "--ingest-run",
      inputs("ingest").toString,
      "--derive-run",
      inputs("derive").toString,
      "--er-researcher-run",
      inputs("erResearcher").toString,
      "--er-work-run",
      inputs("erWork").toString,
      "--out",
      out.toString,
      "--code-revision",
      "4a9bcc3f151d4148df4db08f8fbdd3f22dd1df60",
      "--tree-state",
      "dirty",
      "--windows",
      "all known years=2020-2021;2020=2020-2020;2021=2021-2021",
      "--max-pair-expansion-team-size",
      cap.toString,
      "--representative-work-limit",
      "1",
      "--maximum-team-representative-limit",
      "2",
      "--component-iteration-cap",
      "10",
      "--kcore-iteration-cap",
      "10",
      "--community-self-weight",
      "1.0",
      "--community-iteration-cap",
      "10",
      "--community-cycle-lookback",
      "2",
      "--path-max-depth",
      "3",
      "--path-sample-size",
      "2",
      "--path-sample-seed",
      "7",
      "--effective-diameter-percentile",
      "0.9",
      "--exact-path-max-scope-size",
      "8",
      "--data-scope",
      "SYNTHETIC_FIXTURE",
      "--scratch-candidate",
      "true",
      "--path-pairs",
      pairs.toString,
      "--checkpoint-dir",
      checkpoint.toString,
      "--master",
      "local[2]",
      "--run-id",
      RunIdArg,
      "--created-at",
      "2026-11-12T00:00:00Z",
      "--code-inventory-sha256",
      "cd" * 32
    )

  /** A fresh copy of the synthetic input runs, then a mutation (exit 3 cases). */
  private def mutatedInputs(mutate: Map[String, Path] => Unit): Map[String, Path] =
    val in = E2EInputs.write(TestSpark.newDir("e2e-inputs-"))
    mutate(in)
    in

  private def append(file: Path, line: String): Unit =
    Files.writeString(file, line + "\n", UTF_8, java.nio.file.StandardOpenOption.APPEND)

  private def sha(p: Path) = HexFormat
    .of()
    .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)))

  private def read[T](p: Path)(using RecordCodec[T]): T =
    Wire.decode[T](Files.readString(p, UTF_8).trim).fold(e => fail(e.toString), identity)

  private val RunIdArg = "run-55555555-5555-4555-8555-555555555555"

  /** Every file-checksum-v1 row of the side dataset: exactly the files LISTED in the manifest's
    * `checksumFiles` (core SPEC 4.4.1; never a directory read or an extension filter), decoded with
    * the core codec, in the test.
    */
  private def checksumRows(out: Path, em: ExportManifestV2): Vector[FileChecksum] =
    val runRoot = out.resolve(s"run_id=$RunIdArg")
    em.checksumFiles
      .flatMap(c => Files.readAllLines(runRoot.resolve(c.path), UTF_8).toArray.toVector)
      .map(l => Wire.decode[FileChecksum](l.toString).fold(e => fail(e.toString), identity))

  /** The export-manifest-v2 file evidence checked independently from the files on disk. */
  private def checkFileEvidence(out: Path, em: ExportManifestV2): Unit =
    val runRoot = out.resolve(s"run_id=$RunIdArg")
    // HA7: the side directory holds only the writer's own names (no renamed copy), exactly the
    // listed set; every listed name is admissible and the core listing check finds nothing
    val sideDir = runRoot.resolve("_checksums")
    val onDisk = Files
      .walk(sideDir)
      .toArray
      .toVector
      .map(_.asInstanceOf[Path])
      .filter(Files.isRegularFile(_))
      .map(p => "_checksums/" + sideDir.relativize(p).toString.replace('\\', '/'))
    val visible = onDisk.filterNot(ExportManifestV2.isHiddenChecksumEntry).sorted
    assert(em.checksumFiles.nonEmpty)
    assertEquals(visible, em.checksumFiles.map(_.path).sorted)
    em.checksumFiles.foreach { c =>
      assert(
        c.path.matches("""_checksums/part-\d{5}-[0-9a-f-]{36}-c\d{3}\.txt"""),
        s"the Spark text writer's own name, not renamed: ${c.path}"
      )
      assertEquals(ExportManifestV2.checksumFileNameError(c.path), None)
    }
    assert(!onDisk.exists(_.endsWith(".jsonl")), onDisk)
    assertEquals(ExportManifestV2.checkChecksumListing(em, onDisk), Vector.empty)
    val rows = checksumRows(out, em)
    assertEquals(rows.size.toLong, em.checksumEntryCount)
    assertEquals(rows.size.toLong, em.tables.map(_.fileCount).sum)
    rows.foreach { f =>
      // the recorded SHA-256 is of exactly the file bytes (bare 64 hex, never an ETag)
      assertEquals(sha(runRoot.resolve(f.path)), f.sha256, f.path)
      assertEquals(Files.size(runRoot.resolve(f.path)), f.sizeBytes, f.path)
      assertEquals(f.computedBy, ChecksumComputation.EXECUTOR_STREAM)
      // the documented layout: part-<NNNNN>-<uuid>-c<NNN>.zstd.parquet (unwindowed) or
      // part-<NNNNN>-<uuid>.c<NNN>.zstd.parquet (inside a windowPartition directory)
      val name = runRoot.resolve(f.path).getFileName.toString
      val sep = if f.path.contains("/windowPartition=") then """\.""" else "-"
      assert(name.matches(s"""part-\\d{5}-[0-9a-f-]{36}${sep}c\\d{3}\\.zstd\\.parquet"""), name)
    }
    em.tables.foreach { t =>
      val own = rows.filter(_.tableName == t.tableName)
      assertEquals(own.size.toLong, t.fileCount, t.tableName)
      assertEquals(own.map(_.rowCount).sum, t.rowCount, t.tableName)
      assertEquals(FileSetSha256.of(own.map(FileChecksum.entry)), Right(t.fileSetDigest))
      assertEquals(t.logicalContentDigestVersion, "logical-content-v2")
      t.partitions.foreach { p =>
        val ps = own.filter(_.partitionValues == p.values)
        assertEquals(FileSetSha256.of(ps.map(FileChecksum.entry)), Right(p.fileSetDigest))
        assertEquals((ps.size.toLong, ps.map(_.rowCount).sum), (p.fileCount, p.rowCount))
      }
    }
    // the side files: read-back SHA-256 and entry counts
    em.checksumFiles.foreach { c =>
      val p = runRoot.resolve(c.path)
      assertEquals(sha(p), c.sha256, c.path)
      assertEquals(Files.readAllLines(p, UTF_8).size.toLong, c.entryCount, c.path)
    }
    assertEquals(ExportManifestV2.validate(em), Vector.empty)

  test("usage errors exit 2 without starting work") {
    assertEquals(RunCollaborationAnalysis.run(Vector("--bogus", "x")), 2)
    assertEquals(RunCollaborationAnalysis.run(Vector()), 2)
    val out = TestSpark.newDir("e2e-out-").resolve("run")
    val yarn = args(out, 10).updated(args(out, 10).indexOf("local[2]"), "yarn")
    assertEquals(RunCollaborationAnalysis.run(yarn), 2) // D8: local masters only
    assert(!Files.exists(out))
  }

  test("repair-01 minor 5: a self pair or a malformed ResearcherId in --path-pairs is exit 3") {
    def runWith(lines: String) =
      val out = TestSpark.newDir("e2e-out-").resolve("run")
      val a = args(out, 10)
      val pairs = TestSpark.newDir("bad-pairs-").resolve("pairs.txt")
      Files.writeString(pairs, lines, UTF_8)
      (RunCollaborationAnalysis.run(a.updated(a.indexOf("--path-pairs") + 1, pairs.toString)), out)
    val (self, out1) = runWith(s"${F1.R(4)} ${F1.R(4)}\n")
    assertEquals(self, 3)
    assert(!Files.exists(out1), "nothing written")
    val (malformed, out2) = runWith(s"${F1.R(4)} orcid:not-an-orcid\n")
    assertEquals(malformed, 3)
    assert(!Files.exists(out2), "nothing written")
    assertEquals(
      scholarchain.spark.jobs.Paths
        .pairDefects(
          Vector((F1.R(1), F1.R(1)), (F1.R(1), "bad"), (F1.R(1), F1.R(2)))
        )
        .size,
      2
    )
  }

  test("input defects exit 3: rejected input line, empty ER parent list, conflicting researchers") {
    def run(in: Map[String, Path]) =
      val out = TestSpark.newDir("e2e-out-").resolve("run")
      (RunCollaborationAnalysis.run(argsFor(in, out, 10, TestSpark.newDir("e2e-ckpt-"))), out)
    val badLine = mutatedInputs(in =>
      append(in("ingest").resolve("jobs/dblp-sparql-extract/work/part-r-00000"), "{not a work")
    )
    val (c1, out1) = run(badLine)
    assertEquals(c1, 3)
    assert(!Files.exists(out1.resolve("_manifest")), "nothing written before inputs decode")
    val orphan = mutatedInputs { in =>
      val m = E2EInputs.manifest(E2EInputs.ErWork, Seq(), "entity-resolution.resolve", Map())
      Files.writeString(
        in("erWork").resolve("_manifest/run-manifest.json"),
        Wire.encode(m).fold(e => throw IllegalStateException(e.toString), identity) + "\n",
        UTF_8
      )
    }
    assertEquals(run(orphan)._1, 3) // an ER run with an EMPTY parent list
    val conflicting = mutatedInputs { in =>
      val file = in("erResearcher").resolve("canonical-researcher/part-r-00000")
      val first = Files.readAllLines(file, UTF_8).get(0)
      append(file, first.replace("\"displayName\":\"Researcher ", "\"displayName\":\"Other "))
    }
    assertEquals(run(conflicting)._1, 3)
  }

  test(
    "capped fixture: outputs written, manifests valid, gate FAILS (exit 4) on EXPANSION_CAP_INCOMPLETE"
  ) {
    val out = TestSpark.newDir("e2e-out-").resolve("run")
    assertEquals(RunCollaborationAnalysis.run(args(out, 4)), 4)
    val rm = read[RunManifest](out.resolve("_manifest/run-manifest.json"))
    assertEquals(SparkRunParameters.validateManifest(rm).filter(_.rejects), Vector.empty)
    assertEquals(
      rm.parentRunIds.map(_.value).toSet,
      Set(E2EInputs.Ingest, E2EInputs.Derive, E2EInputs.ErResearcher, E2EInputs.ErWork)
    )
    assertEquals(rm.inputs.size, 7)
    assertEquals(rm.parameters("spark.treeState"), "dirty")
    assertEquals(rm.parameters("spark.hadoopMaxPairExpansionTeamSize"), "500")
    // new versions declared; K always recorded, rows-per-file absent (legacy layout)
    Seq(
      "graph-integrity-violation-v2",
      "graph-edge-v2",
      "graph-edge-evidence-v1",
      "export-manifest-v2",
      "file-checksum-v1"
    ).foreach(v => assert(rm.outputSchemaVersions.contains(v), v))
    assert(!rm.outputSchemaVersions.contains("graph-integrity-violation-v1"))
    assertEquals(rm.parameters(SparkRunParameters.Keys.EdgeEvidenceRepresentativeLimit), "8")
    assert(!rm.parameters.contains(SparkRunParameters.Keys.RowsPerFile))
    // input sets are labelled with the algorithm computed: file-set-sha256-v1 over (path relative
    // to the dataset directory, size, SHA-256 of the bytes), recomputed here from the files
    val workDir = inputs("ingest").resolve("jobs/dblp-sparql-extract/work")
    val workFile = workDir.resolve("part-r-00000")
    val expected = FileSetSha256.of(
      Vector(FileSetSha256.Entry("part-r-00000", Files.size(workFile), sha(workFile)))
    )
    val workInput = rm.inputs.find(_.selection.exists(_.startsWith("dataset=work;"))).get
    assertEquals(Right(workInput.checksum), expected)
    assert(rm.inputs.forall(_.checksum.startsWith("file-set-sha256-v1:")), rm.inputs)
    val inputLines = Files.readAllLines(out.resolve("_manifest/input-files.sha256"), UTF_8)
    assert(inputLines.contains(s"${sha(workFile)}  file:${workFile.toAbsolutePath}"), inputLines)
    val em = read[ExportManifestV2](out.resolve("export-manifest.json"))
    assertEquals(em.scratchCandidate, true)
    assertEquals(em.tables.size, 37) // repair-01: 34 + 3 structure tables
    assertEquals(
      em.tables.take(34).map(_.tableName),
      scholarchain.spark.output.Tables.PreRepairTableNames
    )
    assert(
      em.tables.forall(
        _.intendedConsumers.forall(c =>
          c.verificationStatus == ConsumerVerificationStatus.UNVERIFIED && c.consumerFormatStatus == ConsumerFormatStatus.NOT_CONVERTED
        )
      )
    )
    val topic = em.tables.find(_.tableName == "topic").get
    assert(topic.emptyReason.exists(_.startsWith("missing source")), topic.emptyReason)
    // c5: the truthful reason (no pinned source carries topic evidence), never "unimplemented"
    assertEquals(topic.emptyReason, Some(scholarchain.spark.output.Tables.TopicEmptyReason))
    assert(topic.emptyReason.exists(_.contains("no pinned source carries topic evidence")))
    assert(!topic.emptyReason.exists(_.contains("unimplemented")), topic.emptyReason)
    val edges = em.tables.find(_.tableName == "coauthored_with").get
    assertEquals(edges.partitionKeys, Vector("windowPartition"))
    assertEquals(rm.parameters("spark.codeInventorySha256"), "sha256:" + "cd" * 32)
    // windowKey stays inside the files; windowPartition is the path-only duplicate
    val edgeFile = checksumRows(out, em).find(_.tableName == "coauthored_with").get
    val oneFile = out.resolve(s"run_id=$RunIdArg").resolve(edgeFile.path)
    val fileColumns = TestSpark.spark.read.parquet(oneFile.toString).columns.toSet
    assert(
      fileColumns.contains("windowKey") && !fileColumns.contains("windowPartition"),
      fileColumns
    )
    assertEquals(
      edges.partitions.map(_.values.head.value).toSet,
      em.windows.map(_.window.windowKey.value).toSet
    )
    assertEquals(edges.rowCount, 10L)
    // legacy layout (no --rows-per-file): one file per window
    assert(edges.partitions.forall(_.fileCount == 1L), edges.partitions)
    checkFileEvidence(out, em)
    val iv = em.tables.find(_.tableName == "integrity_violation").get
    assertEquals(iv.rowCount, 2L) // EXPANSION_CAP_INCOMPLETE for all known years and 2021
    val summary = ujson.read(Files.readString(out.resolve("run-summary.json")))
    assertEquals(summary("schemaVersion").str, "spark-run-summary-v3")
    // v3 (repair-01 job 4): per-window component structure; 2020 is one component of 3
    val y2020 = summary("windows").arr.find(_("windowKey").str.endsWith("2020-2020")).get
    assertEquals(
      Vector(
        "researcherCount",
        "componentCount",
        "largestComponentSize",
        "largestComponentCount",
        "singletonResearcherCount"
      ).map(k => y2020(k).num.toLong),
      Vector(3L, 1L, 3L, 1L, 0L)
    )
    assertEquals(y2020("largestComponentFraction").num, 1.0)
    // job 11: a gate-failed run writes no consumer handoff descriptor
    assert(!Files.exists(out.resolve("consumer-handoff")))
    assertEquals(summary("consumerHandoff")("status").str, "NOT_WRITTEN: gate failed")
    // minor 6: the path pairs are recorded; their digest is spark.pathPairsDigest
    val pairsText = Files.readString(out.resolve("_manifest/path-pairs.txt"), UTF_8)
    assertEquals(
      RunCollaborationAnalysis.pathPairsDigestOf(pairsText),
      rm.parameters("spark.pathPairsDigest")
    )
    assertEquals(
      summary("integrityViolationsByCause").arr.toVector
        .map(c => (c("code").str, c("cause").str, c("rows").num.toLong)),
      Vector(("EXPANSION_CAP_INCOMPLETE", "collaboration.expansion-cap", 2L))
    )
    assert(
      summary("tables").arr.forall(t =>
        t("logicalContentDigestVersion").str == "logical-content-v2"
      )
    )
    // module-local measurements of the run
    val metrics = ujson.read(Files.readString(out.resolve("_metrics/run-metrics.json")))
    assertEquals(metrics("schemaVersion").str, "spark-run-metrics-v1")
    assert(metrics("stages").arr.nonEmpty)
    assert(metrics("stages").arr.forall(s => s.obj.contains("shuffleWriteBytes")))
    assert(metrics("files").arr.exists(_("table").str == "coauthored_with"))
    assert(metrics("iterations").arr.exists(_("job").str == "communities"))
    assert(metrics("driverCollects").arr.nonEmpty)
    assertEquals(summary("gatePassed").bool, false)
    val completeness = summary("windows").arr.map(w => w("graphCompleteness").str).toSet
    assertEquals(completeness, Set("COMPLETE", "INCOMPLETE_EXPANSION_CAP"))
    assertEquals(summary("reconciliationStatus").str, "RECONCILED")
    // per-code gate reasons and summary (HA2): one code, 2 rows
    val byCode = summary("integrityViolationsByCode").arr.toVector
    assertEquals(
      byCode.map(c => (c("code").str, c("rows").num.toLong)),
      Vector(("EXPANSION_CAP_INCOMPLETE", 2L))
    )
    val occurrences = byCode.head("occurrences").num.toLong
    assertEquals(
      summary("gateReasons").arr.toVector.map(_.str),
      Vector(s"integrity violation EXPANSION_CAP_INCOMPLETE: 2 rows, $occurrences occurrences")
    )
    val rec = summary("reconciliation")
    assertEquals(rec("distinctPairSetsEqual").bool, true)
    assertEquals(
      Vector("unexplainedRepeatedCandidates", "danglingCandidates").map(k => rec(k).num.toLong),
      Vector(0L, 0L)
    )
  }

  test(
    "uncapped fixture: every gate passes (exit 0); affiliation exported; an existing output dir is refused"
  ) {
    val out = TestSpark.newDir("e2e-out-").resolve("run")
    val ckpt = TestSpark.newDir("e2e-ckpt-")
    val sc = TestSpark.spark.sparkContext
    val persistedBefore = sc.getPersistentRDDs.size
    assertEquals(RunCollaborationAnalysis.run(args(out, 10, ckpt)), 0)
    // run-scoped release: nothing the run persisted stays cached, its checkpoint dir is deleted
    assertEquals(sc.getPersistentRDDs.size, persistedBefore)
    assertEquals(Files.list(ckpt).count(), 0L)
    val em = read[ExportManifestV2](out.resolve("export-manifest.json"))
    def rows(t: String) = em.tables.find(_.tableName == t).get.rowCount
    assertEquals(rows("integrity_violation"), 0L)
    assertEquals(rows("affiliated_with"), 1L)
    assertEquals(rows("affiliated_with_evidence"), 1L)
    checkFileEvidence(out, em)
    assertEquals(rows("institution"), 1L)
    assertEquals(rows("capped_work"), 0L)
    assertEquals(rows("path_evidence"), 1L) // (R4, R7) only in "all known years"
    val summary = ujson.read(Files.readString(out.resolve("run-summary.json")))
    assertEquals(summary("gateReasons").arr.toVector, Vector.empty)
    assertEquals(summary("integrityViolationsByCode").arr.toVector, Vector.empty)
    assertEquals(summary("reconciliationStatus").str, "RECONCILED")
    assertEquals(RunCollaborationAnalysis.run(args(out, 10)), 3)
  }

  test(
    "entry point (review r5 finding 4): RunCollaborationAnalysis applies the plan-string cap " +
      "WITHOUT the sbt-supplied system property"
  ) {
    // The test JVM carries -Dspark.sql.maxPlanStringLength (build) and the suite sets the key, so
    // here the entry point runs with an EMPTY system-property lookup and the session starts
    // uncapped. A non-empty --out makes the run stop with exit 3 right after the session setup and
    // the parent manifests (no pipeline work). Removing the configureSession call from the entry
    // point's run body leaves the key uncapped and fails this test.
    val s = TestSpark.spark
    val planKey = StatusRetention.PlanStringKey
    val broadcastKey = RunCollaborationAnalysis.AutoBroadcastKey
    val before = Seq(planKey, broadcastKey).map(k => k -> s.conf.getOption(k))
    val out = TestSpark.newDir("e2e-plancap-")
    Files.writeString(out.resolve("occupied"), "x", UTF_8)
    val uncapped = "2147483632"
    try
      s.conf.set(planKey, uncapped)
      s.conf.set(broadcastKey, "10485760")
      val asked = scala.collection.mutable.Set[String]()
      val code = RunCollaborationAnalysis.run(args(out, 10), k => { asked += k; None })
      assertEquals(code, 3) // --out exists and is not empty
      assertEquals(s.conf.get(planKey), StatusRetention.PlanStringLimit)
      assertEquals(s.conf.get(broadcastKey), "-1")
      assert(asked.contains(planKey), asked.toString) // decided by the lookup, not by the JVM -D
      // control: a system property for the key is respected by the entry point
      s.conf.set(planKey, uncapped)
      val respected = RunCollaborationAnalysis.run(
        args(out, 10),
        k => Option.when(k == planKey)(uncapped)
      )
      assertEquals(respected, 3)
      assertEquals(s.conf.get(planKey), uncapped)
      // the program's own run (what main calls) consults the JVM system properties: with the
      // build's -D present it is respected (the session keeps its value)
      if sys.props.contains(planKey) then
        s.conf.set(planKey, uncapped)
        assertEquals(RunCollaborationAnalysis.run(args(out, 10)), 3)
        assertEquals(s.conf.get(planKey), uncapped, "the JVM -D decides, as for the lookup")
    finally
      before.foreach {
        case (k, Some(v)) => s.conf.set(k, v)
        case (k, None)    => s.conf.unset(k)
      }
  }
