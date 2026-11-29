package scholarchain.storage.load

import java.nio.file.{Files, Paths}

import scholarchain.core.enums.{DataScope, RunStepStatus}
import scholarchain.storage.testkit.{LoadBench, Samples}
import scholarchain.storage.testkit.TestKit.right

/** OPT-IN: verifies and dry-run-loads a REAL load-exchange artifact into in-memory fakes. It runs
  * only when these system properties name the artifact; in a plain run it is SKIPPED, visibly:
  *
  *   - `scholarchain.realExchange.dir`: the exchange directory;
  *   - `scholarchain.realExchange.sourceManifest`: the source `export-manifest.json`;
  *   - `scholarchain.realExchange.manifestSha256`: the expected SHA-256 of the exchange manifest;
  *   - `scholarchain.realExchange.maxRowsPerTable` (optional): the row cap, default 100000.
  *
  * The cap REFUSES, it does not truncate (a cut table would fail its digest and its endpoints), so
  * it must admit the artifact's largest table. Nothing is written outside the JVM, the inputs are
  * only read, and no AWS call is made. The artifact stays what its manifest says it is (for the J5
  * export: a scratch candidate of data scope REAL_SAMPLE).
  */
class RealArtifactDryRunSuite extends munit.FunSuite:
  override def munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(30, "min")

  private def property(name: String): Option[String] =
    Option(System.getProperty(s"scholarchain.realExchange.$name")).filter(_.nonEmpty)

  test("OPT-IN real artifact: verify, refuse a smaller cap, dry-run-load into fakes") {
    val configured =
      for
        dir <- property("dir")
        source <- property("sourceManifest")
        sha <- property("manifestSha256")
      yield (dir, source, sha)
    assume(
      configured.nonEmpty,
      "SKIPPED: set scholarchain.realExchange.dir, .sourceManifest and .manifestSha256 to run it"
    )
    val (dir, source, sha) = configured.get
    val cap = property("maxRowsPerTable").flatMap(_.toLongOption).getOrElse(100000L)
    val bounds = LoadBounds.Default.copy(maxRowsPerTable = cap)
    val sourceBytes = Files.readAllBytes(Paths.get(source))
    def verify(b: LoadBounds) =
      ExchangeReader.verify(
        LocalExchangeSource(Paths.get(dir)),
        sourceBytes,
        sha,
        b,
        scholarchain.storage.aws.Ticker.system
      )
    val tooSmall = verify(bounds.copy(maxRowsPerTable = 1000))
    assert(
      tooSmall.left.exists(_.kind == FailureKind.BOUNDS),
      "a smaller cap refuses, never truncates"
    )
    val exchange = right(verify(bounds))
    assert(exchange.stats.forall(_.rows <= cap))
    // objects go to a temporary directory (a real artifact does not fit an in-memory object store)
    val mirror = Files.createTempDirectory("scholarchain-real-dry-run")
    val vectors = scholarchain.storage.memory.InMemoryVectors(
      scholarchain.core.enums.VectorIndexKind.values.map(_ -> SyntheticVectors.spec).toMap,
      50,
      Samples.loadRun,
      scholarchain.storage.aws.Ticker.system
    )
    val bench = LoadBench.over(
      right(DirectoryObjectStore.create(mirror.resolve("s3"))),
      scholarchain.storage.memory.InMemoryItemStore(),
      vectors,
      vectors,
      "TEST (opt-in): temporary directory and in-memory fakes"
    )
    val loader = Loader(
      bench.targets(withVectors = true),
      bench.options(Samples.loadRun),
      bench.clock,
      scholarchain.storage.aws.Ticker.system,
      scholarchain.storage.aws.Retry.none
    )
    val (report, csvFiles) =
      try
        val r = right(loader.load(exchange)).report
        // the (key, SHA-256) of every prepared CSV file, read before the mirror is removed
        val manifest = right(
          scholarchain.core.json.Wire.decode[scholarchain.storage.neptune.NeptuneBulkLoadManifest](
            new String(
              bench.bytes(
                scholarchain.storage.s3.S3Area.GRAPH,
                Samples.loadRun,
                Loader.BulkLoadManifestName
              ),
              java.nio.charset.StandardCharsets.UTF_8
            ).trim
          )
        )
        (r, manifest.files.map(f => (f.key, f.rows, f.sha256Hex)))
      finally
        val all = Files.walk(mirror)
        try all.sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.delete(p))
        finally all.close()
    csvFiles.foreach((key, rows, sha) => println(s"REAL-ARTIFACT csv $key $rows $sha"))
    assertEquals(report.outcome, LoadReport.Completed, report.failedSteps.toString)
    assert(report.steps.forall(_.status == RunStepStatus.SUCCEEDED))
    assertEquals(report.scratchCandidate, exchange.scratchCandidate)
    assertEquals(report.dataScope, exchange.dataScope)
    assert(report.dryRun)
    assert(report.graph.checks.forall(c => c.severity == "WARN" || c.violations == 0))
    assert(scholarchain.core.enums.VectorIndexKind.values.map(vectors.count).sum > 0)
    if exchange.dataScope == DataScope.REAL_SAMPLE then
      assert(exchange.scratchCandidate, "the J5 export is a scratch candidate")
    // what the dry run computed, for comparison with earlier evidence (ids and content hashes)
    def say(line: String): Unit = println(s"REAL-ARTIFACT $line")
    say(s"bulkLoadId ${report.graph.bulkLoadId}")
    say(s"graphRunId ${report.graph.graphRunId.value}")
    say(s"graphModelFingerprint ${scholarchain.storage.neptune.NeptuneGraphModel.fingerprint}")
    report.steps.foreach(s => say(s"step ${s.step} ${s.loadKey} ${s.contentHash} ${s.status}"))
    report.graph.totals.foreach(t => say(s"graph ${t.kind} ${t.label} ${t.rows} ${t.files}"))
    report.graph.checks.foreach(c =>
      say(s"check ${c.name} ${c.severity} ${c.examined} ${c.violations}")
    )
    say(s"mentionResolution ${report.graph.mentionResolution}")
    say(s"edgeLabelsNotBuilt ${report.graph.edgeLabelsNotBuilt.mkString(",")}")
    report.vectors.indexes.foreach(i => say(s"index ${i.indexName} ${i.source} ${i.rows}"))
    say(s"rejectedInputs ${report.vectors.rejectedInputs}")
    say(s"sourceFacts ${report.vectors.sourceFacts}")
    // RESOLVES_TO on the real artifact: one vertex and one edge per RESOLVED mention row
    val counts = report.graph.mentionResolution.get
    def rowsOf(kind: String, label: String) =
      report.graph.totals.find(t => t.kind == kind && t.label == label).map(_.rows)
    assertEquals(rowsOf("vertex", "MentionResolution"), Some(counts.resolved))
    assertEquals(rowsOf("edge", "RESOLVES_TO"), Some(counts.resolved))
    assertEquals(report.graph.edgeLabelsNotBuilt, Vector("DERIVED_FROM"))
    assertEquals(report.vectors.rejectedInputs, 0L)
    assertEquals(
      report.vectors.sourceFacts.map(_.datasetIdentity),
      Some(exchange.sourceExportRunId.value)
    )
  }

  test(
    "OPT-IN real artifact through the LIVE path: in-memory stores and a scripted loader, NO AWS"
  ) {
    val configured =
      for
        dir <- property("dir")
        source <- property("sourceManifest")
        sha <- property("manifestSha256")
        _ <- property("livePathLocal").filter(_ == "true")
      yield (dir, source, sha)
    assume(
      configured.nonEmpty,
      "SKIPPED: additionally set scholarchain.realExchange.livePathLocal=true to run it"
    )
    val (dir, source, sha) = configured.get
    val cap = property("maxRowsPerTable").flatMap(_.toLongOption).getOrElse(100000L)
    val exchange = right(
      ExchangeReader.verify(
        LocalExchangeSource(Paths.get(dir)),
        Files.readAllBytes(Paths.get(source)),
        sha,
        LoadBounds.Default.copy(maxRowsPerTable = cap),
        scholarchain.storage.aws.Ticker.system
      )
    )
    val mirror = Files.createTempDirectory("scholarchain-real-live-path-local")
    val vectors = scholarchain.storage.memory.InMemoryVectors(
      scholarchain.core.enums.VectorIndexKind.values.map(_ -> SyntheticVectors.spec).toMap,
      50,
      Samples.loadRun,
      scholarchain.storage.aws.Ticker.system
    )
    val bench = LoadBench.over(
      right(DirectoryObjectStore.create(mirror.resolve("s3"))),
      scholarchain.storage.memory.InMemoryItemStore(),
      vectors,
      vectors,
      "TEST (opt-in): LIVE PATH over a temporary directory, in-memory stores and a scripted " +
        "bulk loader; NOT AWS"
    )
    val scripted = ScriptedBulkLoader()
    scripted.statuses += ScriptedBulkLoader.status(scripted.LoadId, "LOAD_IN_PROGRESS")
    scripted.statuses += ScriptedBulkLoader.status(scripted.LoadId, "LOAD_COMPLETED")
    var served: Either[scholarchain.core.port.PortError, scholarchain.core.port.GraphRunInfo] =
      Left(scholarchain.core.port.PortError.NotFound("no served graph run"))
    val contentId = scholarchain.storage.neptune.NeptuneGraphModel
      .graphContentRunId(exchange.sourceExportRunId, exchange.manifestSha256)
    scripted.onStatus = s =>
      if s.state == scholarchain.storage.neptune.BulkLoadState.COMPLETED then
        served = Right(
          scholarchain.core.port.GraphRunInfo(
            contentId,
            exchange.sourceExportRunId,
            Vector.empty,
            "scripted",
            exchange.dataScope,
            exchange.scratchCandidate
          )
        )
    val live = LiveLoad(
      scripted,
      () => served,
      "scripted-cluster:8182",
      _ => (),
      "writer-real-artifact-local",
      BulkLoadPolling(maxPolls = 5, intervalMs = 0)
    )
    val loader = Loader(
      bench.targets(withVectors = false),
      bench
        .options(Samples.loadRun)
        .copy(
          dryRun = false,
          bulkLoad = scholarchain.storage.neptune.BulkLoadSettings(
            Some(s"s3://${LoadBench.Bucket}/graph/"),
            Some("arn:aws:iam::000000000000:role/scripted-loader"),
            Some("us-east-2")
          ),
          live = Some(live)
        ),
      bench.clock,
      scholarchain.storage.aws.Ticker.system,
      scholarchain.storage.aws.Retry.none
    )
    val report =
      try right(loader.load(exchange)).report
      finally
        val all = Files.walk(mirror)
        try all.sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.delete(p))
        finally all.close()
    assertEquals(report.outcome, LoadReport.Completed, report.failedSteps.toString)
    assertEquals(report.dryRun, false)
    assertEquals(scripted.started.size, 1)
    assertEquals(report.bulkLoad.map(_.state), Some("LOADED"))
    assertEquals(report.vectors.embeddingStatus, VectorInputManifest.NotEmbedded)
    assertEquals(scholarchain.core.enums.VectorIndexKind.values.map(vectors.count).sum, 0)
    println(s"REAL-ARTIFACT-LIVE-PATH-LOCAL outcome ${report.outcome} dryRun ${report.dryRun}")
    println(s"REAL-ARTIFACT-LIVE-PATH-LOCAL targets ${report.targets}")
    report.bulkLoad.get.transitions.foreach(t =>
      println(s"REAL-ARTIFACT-LIVE-PATH-LOCAL transition ${t.seq} ${t.state} ${t.loaderStatus}")
    )
    report.steps.foreach(s =>
      println(s"REAL-ARTIFACT-LIVE-PATH-LOCAL step ${s.step} ${s.loadKey} ${s.status}")
    )
  }
