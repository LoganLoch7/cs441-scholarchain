package scholarchain.spark

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path as HPath

import scholarchain.core.enums.*
import scholarchain.core.id.Hashing
import scholarchain.core.json.Wire
import scholarchain.core.model.{ConsumerHandoffManifest, ExportManifestV2}
import scholarchain.spark.output.{ConsumerHandoff, HandoffDeclarations}

/** repair-01 job 11: the consumer-handoff-manifest-v1 descriptors of a real (synthetic-input)
  * export: written by the entry point after the gate passed, bound to the export-manifest bytes,
  * memberships equal the intendedConsumers tags (overlapping), endpoints, discriminator and
  * requirement presence, determinism given identical manifest bytes, and the standalone entry point
  * over the export directory (side files re-verified first).
  */
class ConsumerHandoffSuite extends SparkSuite:
  private val RunIdArg = "run-66666666-6666-4666-8666-666666666666"
  private lazy val inputs = E2EInputs.write(TestSpark.newDir("handoff-inputs-"))

  private def args(out: Path, cap: Int): Vector[String] =
    val pairs = TestSpark.newDir("handoff-pairs-").resolve("pairs.txt")
    Files.writeString(pairs, s"# synthetic\n${F1.R(4)} ${F1.R(7)}\n", UTF_8)
    Vector(
      "--ingest-run" -> inputs("ingest").toString,
      "--derive-run" -> inputs("derive").toString,
      "--er-researcher-run" -> inputs("erResearcher").toString,
      "--er-work-run" -> inputs("erWork").toString,
      "--out" -> out.toString,
      "--code-revision" -> "4a9bcc3f151d4148df4db08f8fbdd3f22dd1df60",
      "--tree-state" -> "dirty",
      "--windows" -> "all known years=2020-2021;2020=2020-2020;2021=2021-2021",
      "--max-pair-expansion-team-size" -> cap.toString,
      "--representative-work-limit" -> "1",
      "--maximum-team-representative-limit" -> "2",
      "--component-iteration-cap" -> "10",
      "--kcore-iteration-cap" -> "10",
      "--community-self-weight" -> "1.0",
      "--community-iteration-cap" -> "10",
      "--community-cycle-lookback" -> "2",
      "--path-max-depth" -> "3",
      "--path-sample-size" -> "2",
      "--path-sample-seed" -> "7",
      "--effective-diameter-percentile" -> "0.9",
      "--exact-path-max-scope-size" -> "8",
      "--data-scope" -> "SYNTHETIC_FIXTURE",
      "--scratch-candidate" -> "true",
      "--path-pairs" -> pairs.toString,
      "--checkpoint-dir" -> TestSpark.newDir("handoff-ckpt-").toString,
      "--master" -> "local[2]",
      "--run-id" -> RunIdArg,
      "--created-at" -> "2026-11-24T00:00:00Z"
    ).flatMap((k, v) => Vector(k, v))

  /** One uncapped run (gate passes, exit 0). */
  private lazy val out: Path =
    val o = TestSpark.newDir("handoff-out-").resolve("run")
    assertEquals(RunCollaborationAnalysis.run(args(o, 10)), 0)
    o

  private lazy val manifestBytes: Array[Byte] =
    Files.readAllBytes(out.resolve("export-manifest.json"))
  private lazy val em: ExportManifestV2 =
    ConsumerHandoff.decodeExportManifest(manifestBytes).fold(e => fail(e), identity)

  private def descriptor(dir: Path, file: String): ConsumerHandoffManifest =
    Wire
      .decode[ConsumerHandoffManifest](Files.readString(dir.resolve(file), UTF_8).stripSuffix("\n"))
      .fold(e => fail(e.toString), identity)

  /** Every entry name directly under `dir`, hidden names included, sorted. */
  private def entries(dir: Path): Vector[String] =
    val s = Files.list(dir)
    try s.toArray.toVector.map(_.asInstanceOf[Path].getFileName.toString).sorted
    finally s.close()

  private lazy val descriptors: Map[ConsumerTarget, ConsumerHandoffManifest] =
    HandoffDeclarations.FileNames
      .map((c, f) => c -> descriptor(out.resolve("consumer-handoff"), f))
      .toMap

  test("the gate-passed run writes exactly four descriptors, bound to the export-manifest bytes") {
    val dir = out.resolve("consumer-handoff")
    // EVERY entry, hidden ones included: exactly the four descriptors, no Hadoop .crc sidecar
    assertEquals(
      entries(dir),
      Vector("dynamodb.json", "neptune.json", "s3-analytics.json", "s3-vectors.json")
    )
    assertEquals(entries(dir), ConsumerHandoff.expectedFiles)
    val sha = Hashing.sha256Hex(manifestBytes)
    descriptors.foreach { (c, m) =>
      assertEquals(m.consumer, c)
      assertEquals(m.sourceExport.exportManifestSha256, sha)
      assertEquals(m.sourceExport.exportManifestPath, "export-manifest.json")
      assertEquals(m.sourceExport.runId, em.runId)
      assertEquals(m.sourceExport.checksumFiles, em.checksumFiles)
      assertEquals(ConsumerHandoffManifest.crossCheck(m, em, sha), Vector.empty)
      assertEquals(ConsumerHandoffManifest.validate(m), Vector.empty)
      assertEquals(m.status.handoffStatus, HandoffStatus.DESCRIBED)
      assertEquals(m.status.loadStatus, LoadStatus.NOT_LOADED)
      assertEquals(m.status.consumerFormatStatus, ConsumerFormatStatus.NOT_CONVERTED)
      assertEquals(m.status.verificationStatus, ConsumerVerificationStatus.UNVERIFIED)
      assert(m.provenance.inputRunIds.contains(em.runId))
      assertNotEquals(m.provenance.runId, em.runId)
      assertEquals(m.provenance.step, Steps.ConsumerHandoff)
      // a different SHA-256 (other bytes) breaks the binding
      assert(ConsumerHandoffManifest.crossCheck(m, em, "0" * 64).nonEmpty)
    }
    // the run summary records them
    val summary = ujson.read(Files.readString(out.resolve("run-summary.json")))
    assertEquals(summary("schemaVersion").str, "spark-run-summary-v3")
    assertEquals(summary("consumerHandoff")("status").str, "WRITTEN")
    assertEquals(summary("consumerHandoff")("exportManifestSha256").str, sha)
    assertEquals(summary("consumerHandoff")("files").arr.size, 4)
    assertEquals(summary("topicSummaries").str, "NOT_PRODUCED: topic table empty (D5)")
  }

  test(
    "membership equals the intendedConsumers tags; memberships overlap; S3_ANALYTICS lists all"
  ) {
    def tagged(c: ConsumerTarget) =
      em.tables.filter(_.intendedConsumers.exists(_.consumer == c)).map(_.tableName)
    descriptors.foreach((c, m) => assertEquals(m.tables.map(_.tableName), tagged(c), c.toString))
    assertEquals(
      descriptors(ConsumerTarget.NEPTUNE).tables.map(_.tableName).toSet,
      Set(
        "researcher_node",
        "work_node",
        "author_mention_node",
        "authored_edge",
        "coauthored_with",
        "venue",
        "institution",
        "affiliated_with",
        "topic",
        "has_topic"
      )
    )
    assertEquals(
      descriptors(ConsumerTarget.DYNAMODB).tables.map(_.tableName).toSet,
      Set(
        "researcher_collaboration_metrics",
        "component_membership",
        "community_membership",
        "bridge_measure",
        "k_core"
      )
    )
    assertEquals(
      descriptors(ConsumerTarget.S3_VECTORS).tables.map(_.tableName),
      Vector("semantic_summary")
    )
    val analytics = descriptors(ConsumerTarget.S3_ANALYTICS).tables.map(_.tableName)
    assertEquals(analytics, em.tables.map(_.tableName))
    assertEquals(analytics.size, 37)
    Seq("component_window_summary", "researcher_structure_change", "window_partition_comparison")
      .foreach(t => assert(analytics.contains(t), t))
    // overlap: researcher_node is a NEPTUNE and an S3_ANALYTICS member
    assert(descriptors(ConsumerTarget.NEPTUNE).tables.exists(_.tableName == "researcher_node"))
    // every member's export facts are copied verbatim
    descriptors.values.flatMap(_.tables).foreach { t =>
      val e = em.tables.find(_.tableName == t.tableName).get
      assertEquals(
        (t.rowCount, t.fileCount, t.fileSetDigest, t.logicalContentDigest, t.columns),
        (e.rowCount, e.fileCount, e.fileSetDigest, e.logicalContentDigest, e.columns)
      )
      assertEquals(t.compression, "zstd")
      assertEquals(t.tableRoot, s"${t.tableName}/")
    }
  }

  test("NEPTUNE endpoints, directedness and the authored_edge discriminator") {
    val n = descriptors(ConsumerTarget.NEPTUNE)
    def table(name: String) = n.tables.find(_.tableName == name).get
    val coauthored = table("coauthored_with").neptune.get
    assertEquals(coauthored.element, NeptuneElement.EDGE)
    assertEquals(
      (coauthored.fromColumn, coauthored.toColumn, coauthored.direction),
      (Some("researcherA"), Some("researcherB"), Some(EdgeDirection.UNDIRECTED))
    )
    val coFks = table("coauthored_with").foreignKeys.map(f => f.column -> f.targetTable).toMap
    assertEquals(coFks("researcherA"), Some("researcher_node"))
    assertEquals(coFks("researcherB"), Some("researcher_node"))
    val authored = table("authored_edge")
    val from = authored.foreignKeys.find(_.column == "fromId").get
    assertEquals(from.resolution, ForeignKeyResolution.POLYMORPHIC)
    assertEquals(from.discriminatorColumn, Some("resolution"))
    assertEquals(
      from.cases.map(c => c.discriminatorValue -> c.targetTable).toSet,
      Set("RESOLVED" -> "researcher_node", "UNRESOLVED" -> "author_mention_node")
    )
    assertEquals(authored.neptune.get.direction, Some(EdgeDirection.DIRECTED))
    val vertices = n.tables.filter(_.neptune.exists(_.element == NeptuneElement.VERTEX))
    assertEquals(
      vertices.map(_.tableName).toSet,
      Set("researcher_node", "work_node", "author_mention_node", "venue", "institution", "topic")
    )
    vertices.foreach { v =>
      val pk = v.keyColumns.find(_.role == KeyRole.PRIMARY_ID).get
      assertEquals(v.neptune.get.idColumn, pk.column)
    }
    // every edge endpoint resolves to a VERTEX member (TABLE or polymorphic cases)
    val vertexNames = vertices.map(_.tableName).toSet
    n.tables.filter(_.neptune.exists(_.element == NeptuneElement.EDGE)).foreach { e =>
      val fks = e.foreignKeys.map(f => f.column -> f).toMap
      Seq(e.neptune.get.fromColumn.get, e.neptune.get.toColumn.get).foreach { c =>
        val f = fks(c)
        val targets = f.targetTable.toVector ++ f.cases.map(_.targetTable)
        assert(targets.nonEmpty && targets.forall(vertexNames), s"${e.tableName}.$c")
      }
    }
  }

  test("remaining requirements: consumer-wide IDs, flatten/drop columns, Phase 8 embeddings") {
    def ids(c: ConsumerTarget) = descriptors(c).remainingRequirements.map(_.id)
    assertEquals(
      ids(ConsumerTarget.NEPTUNE),
      Vector("N1", "N2", "N3", "N7", "N8", "N9", "N10", "N11", "N12")
    )
    assertEquals(ids(ConsumerTarget.DYNAMODB), Vector("D1", "D2", "D3", "D4", "D5", "D6"))
    assertEquals(ids(ConsumerTarget.S3_VECTORS), Vector("V1", "V2", "V3", "V4", "V5", "V6"))
    assertEquals(ids(ConsumerTarget.S3_ANALYTICS), Vector("S1", "S2", "S3", "S4"))
    val n11 = descriptors(ConsumerTarget.NEPTUNE).remainingRequirements.find(_.id == "N11").get
    assert(n11.text.contains("PUBLISHED_IN, RESOLVES_TO, DERIVED_FROM and SUPPORTED_BY"), n11.text)
    val v1 = descriptors(ConsumerTarget.S3_VECTORS).remainingRequirements.find(_.id == "V1").get
    assertEquals(v1.phase, 8)
    val n = descriptors(ConsumerTarget.NEPTUNE)
    def req(t: String, id: String) =
      n.tables.find(_.tableName == t).get.remainingRequirements.find(_.id == id)
    // N5: the provenance STRUCT (every table) and externalIds ARRAY<STRUCT>
    assert(req("researcher_node", "N5").exists(_.columns.contains("provenance")))
    assert(req("institution", "N5").exists(_.columns.contains("externalIds")))
    // N4 declared deviations, N6 the path-only windowPartition
    assertEquals(req("coauthored_with", "N4").map(_.columns), Some(Vector("representativeWorkIds")))
    assertEquals(req("coauthored_with", "N6").map(_.columns), Some(Vector("windowPartition")))
    assertEquals(
      req("affiliated_with", "N4").map(_.columns.toSet),
      Some(Set("representativeEvidenceIds", "properties"))
    )
    descriptors(ConsumerTarget.DYNAMODB).tables.foreach { t =>
      assertEquals(
        t.remainingRequirements.find(_.id == "D7").map(_.columns),
        Some(Vector("windowPartition"))
      )
      val d = t.dynamoDb.get
      assertEquals(d.candidateIdentityColumns, Vector("researcherId", "windowKey"))
      assertEquals(d.uniqueness, IdentityUniqueness.NOT_ASSERTED)
      assertEquals(d.keySchema, DesignationBasis.OPEN_PHASE7)
    }
    val v = descriptors(ConsumerTarget.S3_VECTORS).tables.head.s3Vectors.get
    assertEquals(
      (v.vectorKeyColumn, v.textColumn, v.textHashColumn, v.subjectColumn),
      ("chunkId", "text", "textHash", "subjectId")
    )
    assertEquals(v.embedding, DesignationBasis.OPEN_PHASE8)
    val subject = descriptors(ConsumerTarget.S3_VECTORS).tables.head.foreignKeys.head
    assertEquals(subject.discriminatorColumn, Some("documentType"))
    assertEquals(
      subject.cases.map(_.discriminatorValue).toSet,
      Set("RESEARCHER_PROFILE", "WORK_SUMMARY", "COMMUNITY_PROFILE", "PATH_EXPLANATION")
    )
    // no load-readiness wording anywhere
    val text = Files.readString(out.resolve("consumer-handoff/neptune.json"), UTF_8)
    Seq("READY", "LOADABLE", "IMPORTABLE", "VALIDATED-FOR").foreach(w =>
      assert(!text.contains(w), w)
    )
  }

  test("determinism: identical manifest bytes give byte-identical descriptors") {
    val sha = Hashing.sha256Hex(manifestBytes)
    val a = ConsumerHandoff.build(em, sha).fold(e => fail(e.mkString), identity)
    val b = ConsumerHandoff.build(em, sha).fold(e => fail(e.mkString), identity)
    def lines(ms: Vector[ConsumerHandoffManifest]) = ms.map(m => Wire.encode(m).toOption.get)
    assertEquals(lines(a), lines(b))
    // and equal to the bytes the run wrote
    val written = HandoffDeclarations.FileNames.map((_, f) =>
      Files.readString(out.resolve("consumer-handoff").resolve(f), UTF_8).stripSuffix("\n")
    )
    assertEquals(lines(a), written)
    assertEquals(a.head.provenance.runId, ConsumerHandoff.describingRunId(sha))
  }

  test("standalone RunConsumerHandoff over the export directory: same descriptors; checks first") {
    val o = TestSpark.newDir("handoff-standalone-").resolve("o")
    assertEquals(
      RunConsumerHandoff.run(Vector("--export-dir", out.toString, "--out", o.toString)),
      0
    )
    HandoffDeclarations.FileNames.foreach { (_, f) =>
      assertEquals(
        Files.readString(o.resolve("consumer-handoff").resolve(f), UTF_8),
        Files.readString(out.resolve("consumer-handoff").resolve(f), UTF_8),
        f
      )
    }
    // a supplied run ID is used as the describing run
    val o2 = TestSpark.newDir("handoff-standalone-").resolve("o")
    val id = "run-77777777-7777-4777-8777-777777777777"
    assertEquals(
      RunConsumerHandoff.run(
        Vector("--export-dir", out.toString, "--out", o2.toString, "--run-id", id)
      ),
      0
    )
    assertEquals(
      descriptor(o2.resolve("consumer-handoff"), "neptune.json").provenance.runId.value,
      id
    )
    // the standalone writer leaves exactly the four descriptors too (no .crc sidecars)
    assertEquals(entries(o.resolve("consumer-handoff")), ConsumerHandoff.expectedFiles)
    assertEquals(entries(o2.resolve("consumer-handoff")), ConsumerHandoff.expectedFiles)
    // usage error
    assertEquals(RunConsumerHandoff.run(Vector("--export-dir", out.toString)), 2)
  }

  test("write through the shared checksummed local FS: no .crc sidecar, FS not reconfigured") {
    val conf = Configuration()
    val local = org.apache.hadoop.fs.FileSystem.getLocal(conf)
    val root = TestSpark.newDir("handoff-direct-")
    val written = ConsumerHandoff.write(local, HPath(root.toString), manifestBytes)
    assertEquals(written.map(_.path.split('/').last).sorted, ConsumerHandoff.expectedFiles)
    val dir = root.resolve("consumer-handoff")
    assertEquals(entries(dir), ConsumerHandoff.expectedFiles)
    assertEquals(
      ConsumerHandoff.directoryEntries(local, HPath(dir.toString)),
      ConsumerHandoff.expectedFiles
    )
    // the bytes read back are the bytes on disk
    written.foreach { w =>
      assertEquals(Hashing.sha256Hex(Files.readAllBytes(root.resolve(w.path))), w.sha256)
    }
    // the shared local file system still writes its own checksums elsewhere (not reconfigured)
    val other = HPath(root.resolve("other.txt").toString)
    val os = local.create(other, false)
    try os.write(1)
    finally os.close()
    assert(Files.exists(root.resolve(".other.txt.crc")))
    // a second write into the same root fails closed (the directory exists)
    intercept[IllegalStateException](
      ConsumerHandoff.write(local, HPath(root.toString), manifestBytes)
    )
  }

  test("standalone: a tampered checksum side file is an input defect (exit 3), nothing written") {
    // a copy of the export with one side file changed (one byte appended)
    val copy = TestSpark.newDir("handoff-tampered-").resolve("export")
    Files.walk(out).toArray.toVector.map(_.asInstanceOf[Path]).foreach { p =>
      val target = copy.resolve(out.relativize(p).toString)
      if Files.isDirectory(p) then Files.createDirectories(target)
      else Files.copy(p, target)
    }
    val side = copy.resolve(s"run_id=$RunIdArg").resolve(em.checksumFiles.head.path)
    Files.writeString(side, "\n", UTF_8, java.nio.file.StandardOpenOption.APPEND)
    val o = TestSpark.newDir("handoff-tampered-out-").resolve("o")
    assertEquals(
      RunConsumerHandoff.run(Vector("--export-dir", copy.toString, "--out", o.toString)),
      3
    )
    assert(!Files.exists(o.resolve("consumer-handoff")))
    val fs = HPath(copy.toString).getFileSystem(Configuration())
    assert(RunConsumerHandoff.verifySideFiles(fs, HPath(copy.toString), em).nonEmpty)
    assertEquals(
      RunConsumerHandoff.verifySideFiles(fs, HPath(out.toString), em),
      Vector.empty
    )
  }

  test("gate-failed run (capped fixture, exit 4) writes no descriptor") {
    val o = TestSpark.newDir("handoff-capped-").resolve("run")
    assertEquals(RunCollaborationAnalysis.run(args(o, 4)), 4)
    assert(Files.exists(o.resolve("export-manifest.json")))
    assert(!Files.exists(o.resolve("consumer-handoff")))
    val summary = ujson.read(Files.readString(o.resolve("run-summary.json")))
    assertEquals(summary("consumerHandoff")("status").str, "NOT_WRITTEN: gate failed")
    assertEquals(summary("consumerHandoff")("files").arr.size, 0)
  }

  test("the production declarations describe the real J2 export manifest (35 tables, M17R)") {
    // read-only: the J2 export-manifest-v2 bytes kept as a core test resource (domain-engineer)
    val rel = "src/test/resources/handoff/j2-export-manifest-v2.json"
    val candidates = Vector(Path.of("../core", rel), Path.of("modules/core", rel))
    val file = candidates.find(Files.isRegularFile(_))
    assume(file.nonEmpty, s"J2 manifest resource not found from ${Path.of("").toAbsolutePath}")
    val bytes = Files.readAllBytes(file.get)
    val sha = Hashing.sha256Hex(bytes)
    assertEquals(sha, "2b6e88f086a6c48f01b57739182de7c57563b52f568b7ce704835b92a5c2323c")
    val j2 = ConsumerHandoff.decodeExportManifest(bytes).fold(e => fail(e), identity)
    assertEquals(j2.tables.size, 35)
    val ms = ConsumerHandoff.build(j2, sha).fold(e => fail(e.mkString("\n")), identity)
    val byConsumer = ms.map(m => m.consumer -> m).toMap
    assertEquals(byConsumer(ConsumerTarget.NEPTUNE).tables.size, 10)
    assertEquals(byConsumer(ConsumerTarget.DYNAMODB).tables.size, 5)
    assertEquals(byConsumer(ConsumerTarget.S3_VECTORS).tables.size, 1)
    assertEquals(byConsumer(ConsumerTarget.S3_ANALYTICS).tables.size, 35)
    ms.foreach { m =>
      assertEquals(ConsumerHandoffManifest.crossCheck(m, j2, sha), Vector.empty)
      assertEquals(m.sourceExport.exportManifestSha256, sha)
      assertEquals(m.provenance.inputRunIds, Vector(j2.runId))
    }
    val authored =
      byConsumer(ConsumerTarget.NEPTUNE).tables.find(_.tableName == "authored_edge").get
    assertEquals(
      authored.foreignKeys.find(_.column == "fromId").map(_.resolution),
      Some(ForeignKeyResolution.POLYMORPHIC)
    )
  }

  test("path-pairs.txt: its digest equals spark.pathPairsDigest; the configHash is unchanged") {
    val text = Files.readString(out.resolve("_manifest/path-pairs.txt"), UTF_8)
    assertEquals(text, s"${F1.R(4)} ${F1.R(7)}\n")
    val rm = ujson.read(Files.readString(out.resolve("_manifest/run-manifest.json")))
    assertEquals(
      rm("parameters")("spark.pathPairsDigest").str,
      RunCollaborationAnalysis.pathPairsDigestOf(text)
    )
    val params = rm("parameters").obj.view.mapValues(_.str).toMap
    assertEquals(rm("configHash").str, RunCollaborationAnalysis.configHashOf(params))
    assert(!params.keySet.exists(_.contains("pathPairsFile")), params.keySet)
  }
