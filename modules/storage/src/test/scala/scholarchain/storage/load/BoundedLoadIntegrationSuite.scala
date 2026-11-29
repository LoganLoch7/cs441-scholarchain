package scholarchain.storage.load

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.enums.{CommunityStatus, EdgeClass, RunStepStatus, VectorIndexKind}
import scholarchain.core.id.RunId
import scholarchain.core.json.Wire
import scholarchain.core.port.{GraphStore, VectorFilter, VectorKey}
import scholarchain.storage.contract.{DynamoBackend, NeptuneFixture}
import scholarchain.storage.load.Loader.Steps
import scholarchain.storage.neptune.{NeptuneBulkLoadManifest, NeptuneGraphModel as M}
import scholarchain.storage.s3.S3Area
import scholarchain.storage.testkit.*
import scholarchain.storage.testkit.TestKit.right

/** THE LOCAL BOUNDED INTEGRATION SUITE of the loader: the whole load through the LIVE adapters (S3,
  * DynamoDB, S3 Vectors) over the in-process emulators, then the prepared bulk-load CSV parsed back
  * and served by the Neptune adapter over its emulator.
  *
  * BOUNDS (explicit; the suite fails when one is passed): at most [[MaxRecords]] exchange rows, at
  * most [[MaxBytes]] stored exchange bytes, at most [[MaxHttpRequests]] emulator requests per load,
  * and a load time bound of [[MaxDurationMs]] on the injected ticker. No socket is opened, no AWS
  * endpoint is contacted, nothing sleeps, and the data is the synthetic fixture.
  */
class BoundedLoadIntegrationSuite extends munit.FunSuite:
  private val MaxRecords = 500L
  private val MaxBytes = 2L * 1024 * 1024
  private val MaxHttpRequests = 5000
  private val MaxDurationMs = 60000L
  private val bounds = LoadBounds.Default.copy(
    maxTotalRows = MaxRecords,
    maxRowsPerTable = MaxRecords,
    maxTotalBytes = MaxBytes,
    maxFileBytes = MaxBytes,
    maxDurationMs = MaxDurationMs
  )
  private val run1 = Samples.loadRun
  private val run2: RunId = right(RunId.parse("run-2a2b2c2d-3e3f-4a4b-8c8d-9e9f0a0b0c0d"))

  private def requests(e: LoadBench.Emulated): Int =
    e.s3.requests.size + e.dynamo.requests.size + e.vectors.requests.size

  private lazy val loaded: (LoadBench.Emulated, LoadReport) =
    val e = LoadBench.emulated()
    val x = LoadBench.verify(bounds = bounds)
    assert(x.totalRows <= MaxRecords && x.totalStoredBytes <= MaxBytes)
    val report = right(e.bench.loader().load(x)).report
    (e, report)

  test(
    "the load completes through the live adapters within its record, byte, request and time caps"
  ) {
    val (e, report) = loaded
    assertEquals(report.outcome, LoadReport.Completed)
    assert(report.steps.forall(_.status == RunStepStatus.SUCCEEDED), report.steps.toString)
    assert(report.targets.contains("in-process emulators"))
    assert(requests(e) <= MaxHttpRequests, s"${requests(e)} requests")
    assert(e.s3.requests.nonEmpty && e.dynamo.requests.nonEmpty && e.vectors.requests.nonEmpty)
    assert(e.s3.requests.forall(TestKit.signedFor(_, "s3")))
    assert(e.dynamo.requests.forall(TestKit.signedFor(_, "dynamodb")))
    assert(e.vectors.requests.forall(TestKit.signedFor(_, "s3vectors")))
    // an exchange beyond the caps is refused before any request
    val small = LoadBench.emulated()
    val refused = ExchangeReader.verify(
      LoadFixture.exchange.source(),
      LoadFixture.exchange.sourceManifestBytes,
      LoadFixture.exchange.manifestSha256,
      bounds.copy(maxTotalRows = 10),
      FakeTicker()
    )
    assert(refused.left.exists(_.kind == FailureKind.BOUNDS))
    assertEquals(requests(small), 0)
  }

  test(
    "DynamoDB holds the ledger, the artifact registry and the metric rows; runtime stores stay empty"
  ) {
    val (e, report) = loaded
    val stores = e.bench.stores
    report.steps.foreach { s =>
      assertEquals(
        right(stores.runLedger.get(run1, s.step, s.loadKey)).map(_.status),
        Some(RunStepStatus.SUCCEEDED)
      )
    }
    assert(right(stores.artifacts.byRun(run1)).exists(_.kind == "neptune-bulk-load-manifest"))
    val view =
      right(stores.metrics.get(Samples.exportRun, Samples.researcherIds(1), Samples.early)).get
    assertEquals(view.communityStatus, Some(CommunityStatus.CAP_REACHED))
    assertEquals(view.acceptedCommunity, None)
    assertEquals(view.rows.size, 5)
    assertEquals(e.dynamo.itemCount(DynamoBackend.Tables.researcherMetrics), 20)
    assertEquals(e.dynamo.itemCount(DynamoBackend.Tables.entityLinkCache), 0)
    assertEquals(e.dynamo.itemCount(DynamoBackend.Tables.querySessions), 0)
    assertEquals(e.dynamo.itemCount(DynamoBackend.Tables.evidence), 0)
  }

  /** The graph a cluster would hold after the prepared bulk load: every CSV file of the manifest
    * read back through the S3 adapter, parsed, and added to the Neptune emulator, vertices before
    * edges (the emulator, like the loader, refuses an edge whose endpoint vertex is missing).
    */
  private lazy val graph: (GraphStore, NeptuneEmulator, NeptuneBulkLoadManifest) =
    val (e, _) = loaded
    val neptune = NeptuneEmulator()
    val manifest = ingest(e.bench, run1, neptune)
    (NeptuneFixture.store(neptune), neptune, manifest)

  /** Adds the CSV rows of one load run to an emulator; rows with a `~id` the emulator already holds
    * are applied to that element (the loader's documented same-`~id` rule).
    */
  private def ingest(
      bench: LoadBench,
      run: RunId,
      neptune: NeptuneEmulator
  ): NeptuneBulkLoadManifest =
    val manifest = right(
      Wire.decode[NeptuneBulkLoadManifest](
        new String(bench.bytes(S3Area.GRAPH, run, Loader.BulkLoadManifestName), UTF_8).trim
      )
    )
    def text(f: scholarchain.storage.neptune.BulkLoadFile) =
      CsvReader.text(bench.bytes(S3Area.GRAPH, run, Loader.CsvDirectory + f.key), f.gzip)
    manifest.files.filter(_.kind == "vertex").foreach { f =>
      CsvReader
        .vertices(M.Vertices.find(_.label == f.label).get, text(f))
        .foreach(neptune.addVertex)
    }
    manifest.files.filter(_.kind == "edge").foreach { f =>
      CsvReader.edges(M.Edges.find(_.label == f.label).get, text(f)).foreach(neptune.addEdge)
    }
    manifest

  test("a second load under a NEW run id leaves exactly one GraphRun vertex and reads succeed") {
    // two independent load runs of the same exchange (separate stores, so nothing is skipped)
    val first = LoadBench.emulated()
    val second = LoadBench.emulated()
    right(first.bench.loader(run1).load(LoadBench.verify(bounds = bounds)))
    right(second.bench.loader(run2).load(LoadBench.verify(bounds = bounds)))
    val neptune = NeptuneEmulator()
    val one = ingest(first.bench, run1, neptune)
    val vertices = neptune.vertexCount
    val edges = neptune.edgeCount
    val two = ingest(second.bench, run2, neptune)
    assertEquals(one.graphRunId, two.graphRunId, "the graph run names the content")
    assertNotEquals(one.loadRunId, two.loadRunId)
    assertEquals((neptune.vertexCount, neptune.edgeCount), (vertices, edges), "nothing was added")
    assertEquals(neptune.labelCount(M.GraphRun.label), 1)
    val store = NeptuneFixture.store(neptune)
    assertEquals(right(store.graphRun()).graphRunId, one.graphRunId)
    assertEquals(right(store.researchers(Vector(Samples.researcherIds(0)))).items.size, 1)
    assert(
      right(
        store.coauthorEdge(Samples.researcherIds(0), Samples.researcherIds(1), Samples.early)
      ).nonEmpty
    )
  }

  test(
    "the prepared CSV loads into the graph emulator: every row conforms and every endpoint exists"
  ) {
    val (_, neptune, manifest) = graph
    assertEquals(
      neptune.vertexCount.toLong,
      manifest.files.filter(_.kind == "vertex").map(_.rows).sum
    )
    assertEquals(neptune.edgeCount.toLong, manifest.files.filter(_.kind == "edge").map(_.rows).sum)
    assertEquals(manifest.totals.find(_.label == "COAUTHORED_WITH").map(_.rows), Some(3L))
  }

  test("the served graph says what it is: load run, export run, windows, scratch candidate") {
    val info = right(graph._1.graphRun())
    assertEquals(
      info.graphRunId,
      M.graphContentRunId(Samples.exportRun, LoadFixture.exchange.manifestSha256)
    )
    assertNotEquals(info.graphRunId, run1, "the graph run is the content id, not the load run")
    assertEquals(info.sourceExportRunId, Samples.exportRun)
    assertEquals(info.windows, Vector(Samples.early, Samples.late))
    assertEquals(info.scratchCandidate, true)
  }

  test(
    "COAUTHORED_WITH edges are per window and trace to their supporting works through the read port"
  ) {
    val store = graph._1
    val a = Samples.researcherIds(0)
    val b = Samples.researcherIds(1)
    val early = right(store.coauthorEdge(a, b, Samples.early)).get
    val late = right(store.coauthorEdge(a, b, Samples.late)).get
    assertEquals(early, LoadFixture.edges(0))
    assertEquals(late, LoadFixture.edges(2))
    assertNotEquals(early.edgeId, late.edgeId, "one edge per window, never folded")
    assertEquals(early.supportRef, s"coauthor-edge-support:${early.edgeId.value}")
    val support = right(store.edgeSupport(Vector(early.edgeId, late.edgeId), 10))
    assertEquals(support.items.count(_.edgeId == early.edgeId).toLong, early.jointPublicationCount)
    assertEquals(support.items.count(_.edgeId == late.edgeId).toLong, late.jointPublicationCount)
    assertEquals(
      support.items.toSet,
      (LoadFixture.supportRows(early) ++ LoadFixture.supportRows(late)).toSet
    )
    // every supporting work is a served Work vertex
    val works = right(store.works(support.items.map(_.workId).distinct))
    assertEquals(works.items.map(_.workId).toSet, support.items.map(_.workId).toSet)
    assertEquals(
      right(store.coauthorEdges(a, Samples.early, 10)).items.map(_.edgeId),
      Vector(early.edgeId)
    )
    assertEquals(
      right(store.coauthorEdge(Samples.researcherIds(2), Samples.researcherIds(3), Samples.early)),
      None
    )
  }

  test(
    "derived and reified relationships are served: PUBLISHED_IN, AUTHORED, AFFILIATED_WITH evidence, paths"
  ) {
    val store = graph._1
    val venue = Samples.venueIds.head
    val published = right(store.worksPublishedIn(venue, 20))
    assertEquals(
      published.items.map(_.workId).toSet,
      Samples.works.filter(_.venueId.contains(venue)).map(_.workId).toSet
    )
    assertEquals(
      right(store.authoredBy(Samples.ref(Samples.researcherIds(0).value), 20)).items.size,
      4
    )
    val relations = right(
      store.relations(Samples.ref(Samples.researcherIds(0).value), EdgeClass.AFFILIATED_WITH, 5)
    )
    assertEquals(relations.items, Vector(Samples.affiliation))
    assertEquals(right(store.edgeEvidence(Vector(Samples.affiliation.edgeId), 10)).items.size, 3)
    val path = right(
      store.shortestPath(Samples.researcherIds(0), Samples.researcherIds(2), 3, Samples.early)
    ).get
    assertEquals(path.hops, 2)
    assertEquals(
      right(store.researchersByName(M.normalizedResearcherName("Ada Example"), 5)).items.size,
      2
    )
  }

  test("S3 Vectors holds the labelled synthetic vectors with filterable real-field metadata") {
    val (e, _) = loaded
    val store = e.vectorStore
    val key = VectorKey.fromChunk(LoadFixture.profile0.chunkId)
    val record = right(store.get(VectorIndexKind.RESEARCHER_PROFILE, Vector(key))).head
    assert(record.metadata.embeddingModel.contains("SYNTHETIC-TEST-ONLY"))
    assertEquals(record.metadata.institutionIds, Vector(Samples.institutionId))
    val hits = right(
      store.query(
        VectorIndexKind.RESEARCHER_PROFILE,
        record.values,
        5,
        Some(VectorFilter.Eq("researcherIds", Samples.researcherIds(0).value))
      )
    )
    assertEquals(hits.items.map(_.key), Vector(key))
    val sent = e.vectors.callsOf("PutVectors")
    assert(sent.nonEmpty)
    sent.foreach { body =>
      body("vectors").arr.foreach { v =>
        val text = ujson.write(v("metadata"))
        LoadFixture.data.summaries.foreach(s =>
          assert(!text.contains(s.text.take(24)), "no text on the wire")
        )
        assert(!v("metadata").obj.contains("topicIds"), "an empty list is omitted, not sent")
      }
    }
    assertEquals(e.vectors.stored(LoadBench.VectorBucket, "topic-institution-summary-v1").size, 0)
    assertEquals(e.vectors.overwrites, 0)
  }

  test(
    "idempotent reload through the live adapters: no PUT of an object, item or vector succeeds anew"
  ) {
    val e = LoadBench.emulated()
    right(e.bench.loader(run1).load(LoadBench.verify(bounds = bounds)))
    val objects = e.s3.objectCount(LoadBench.Bucket)
    val metrics = e.dynamo.itemCount(DynamoBackend.Tables.researcherMetrics)
    val registry = e.dynamo.itemCount(DynamoBackend.Tables.artifactRegistry)
    val vectors = VectorIndexKind.values
      .map(k => e.vectors.stored(LoadBench.VectorBucket, k.indexName).size)
      .sum
    val putVectors = e.vectors.callsOf("PutVectors").size
    val same = right(e.bench.loader(run1).load(LoadBench.verify(bounds = bounds))).report
    assert(same.steps.forall(_.disposition == StepDisposition.ALREADY_DONE_THIS_RUN))
    val other = right(e.bench.loader(run2).load(LoadBench.verify(bounds = bounds))).report
    assert(
      other.steps
        .filterNot(_.step == Steps.Verify)
        .forall(_.status == RunStepStatus.SKIPPED_UNCHANGED),
      other.steps.toString
    )
    assertEquals(e.s3.objectCount(LoadBench.Bucket), objects)
    assertEquals(e.dynamo.itemCount(DynamoBackend.Tables.researcherMetrics), metrics)
    assertEquals(e.dynamo.itemCount(DynamoBackend.Tables.artifactRegistry), registry)
    assertEquals(
      VectorIndexKind.values
        .map(k => e.vectors.stored(LoadBench.VectorBucket, k.indexName).size)
        .sum,
      vectors
    )
    assertEquals(e.vectors.callsOf("PutVectors").size, putVectors)
    assertEquals(e.vectors.overwrites, 0)
  }

  /** A live part over the EMULATORS: the real bulk-load client (SigV4, `POST /loader`, status
    * polling) against the loader emulator, and the real graph adapter against the graph emulator.
    * The "cluster" loads the prepared CSV (parsed back from the S3 emulator) when it is asked for
    * its pointer after a job was started.
    */
  private final class EmulatedCluster(e: LoadBench.Emulated, preparedBy: RunId):
    val loader = NeptuneLoaderEmulator()
    val neptune = NeptuneEmulator()
    val sleeper = RecordingSleeper(e.bench.ticker)
    private val client = scholarchain.storage.neptune.NeptuneBulkLoadClient(
      TestKit.http(loader, "neptune-db"),
      loader.endpoint,
      TestKit.quickRetry
    )
    private val store = NeptuneFixture.store(neptune)
    private var loaded = false
    val settings = scholarchain.storage.neptune.BulkLoadSettings(
      Some(s"s3://${LoadBench.Bucket}/graph/"),
      Some("arn:aws:iam::000000000000:role/sample-neptune-loader"),
      Some(TestKit.Region)
    )
    def complete(records: Long): Unit =
      loader.statusReply = ujson.Obj(
        "status" -> "200 OK",
        "payload" -> ujson.Obj(
          "overallStatus" -> ujson.Obj(
            "status" -> "LOAD_COMPLETED",
            "totalRecords" -> records.toDouble,
            "totalDuplicates" -> 0,
            "parsingErrors" -> 0,
            "insertErrors" -> 0
          )
        )
      )
    def live: LiveLoad = LiveLoad(
      client,
      () =>
        if loader.started.nonEmpty && !loaded then
          ingest(e.bench, preparedBy, neptune)
          loaded = true
        store.graphRun()
      ,
      s"${loader.endpoint.getHost}:${loader.endpoint.getPort}",
      sleeper,
      "writer-emulated",
      BulkLoadPolling(maxPolls = 5, intervalMs = 1000)
    )
    def load(run: RunId): LoadReport =
      right(
        e.bench
          .loader(
            run,
            withVectors = false,
            change = _.copy(dryRun = false, bulkLoad = settings, live = Some(live))
          )
          .load(LoadBench.verify(bounds = bounds))
      ).report

  test(
    "the LIVE path through the adapters over emulators: CSV in S3, one signed loader job, polling, journal"
  ) {
    val e = LoadBench.emulated()
    val cluster = EmulatedCluster(e, run1)
    cluster.complete(records = 64)
    val report = cluster.load(run1)
    assertEquals(report.outcome, LoadReport.Completed, report.failedSteps.toString)
    assertEquals(report.dryRun, false)
    assert(report.steps.forall(_.status == RunStepStatus.SUCCEEDED), report.steps.toString)
    // ONE loader job, signed for neptune-db, pointing at the CSV prefix in the graph area
    assertEquals(cluster.loader.started.size, 1)
    val request = cluster.loader.started.head
    assertEquals(
      request("source").str,
      s"s3://${LoadBench.Bucket}/graph/runs/${run1.value}/neptune/csv/"
    )
    assertEquals(request("iamRoleArn").str, cluster.settings.iamRoleArn.get)
    assert(cluster.loader.requests.forall(TestKit.signedFor(_, "neptune-db")))
    assertEquals(cluster.loader.requests.count(_.method == "POST"), 1)
    assert(cluster.loader.requests.count(_.method == "GET") <= 5, "bounded status polling")
    // every object the loader job would read exists in S3 under that prefix, and nothing else
    val manifest = right(
      Wire.decode[NeptuneBulkLoadManifest](
        new String(e.bench.bytes(S3Area.GRAPH, run1, Loader.BulkLoadManifestName), UTF_8).trim
      )
    )
    val underSource = e.bench.keys(S3Area.GRAPH).filter(_.contains("/neptune/csv/"))
    assertEquals(underSource.map(_.split('/').last).toSet, manifest.files.map(_.key).toSet)
    // the journal went through the S3 adapter (create-only objects), beside the CSV prefix
    val journal = e.bench.keys(S3Area.GRAPH).filter(_.contains("/neptune/submission/"))
    assertEquals(journal.size, report.bulkLoad.get.transitions.size)
    assertEquals(report.bulkLoad.map(b => (b.state, b.totalRecords)), Some(("LOADED", Some(64L))))
    // what the emulated cluster now holds: the whole graph, the new RESOLVES_TO elements included
    assertEquals(
      cluster.neptune.vertexCount.toLong,
      manifest.files.filter(_.kind == "vertex").map(_.rows).sum
    )
    assertEquals(cluster.neptune.labelCount(M.MentionResolutionVertex.label), 5)
    assertEquals(
      right(NeptuneFixture.store(cluster.neptune).graphRun()).graphRunId,
      manifest.graphRunId
    )
    // the ledger holds the submit step; no vector request was ever sent (nothing is embedded)
    assertEquals(
      right(e.bench.stores.runLedger.get(run1, Steps.NeptuneSubmit, "bulk-load")).map(_.status),
      Some(RunStepStatus.SUCCEEDED)
    )
    assertEquals(e.vectors.requests.size, 0)
    assertEquals(report.vectors.embeddingStatus, VectorInputManifest.NotEmbedded)
    assert(requests(e) + cluster.loader.requests.size <= MaxHttpRequests)
    // a second load run of the same exchange: no second job, no new CSV, the same journal
    val objects = e.s3.objectCount(LoadBench.Bucket)
    val again = cluster.load(run2)
    assertEquals(again.outcome, LoadReport.Completed, again.failedSteps.toString)
    assertEquals(cluster.loader.started.size, 1, "a succeeded load is never submitted twice")
    assertEquals(again.bulkLoad.map(_.state), Some("LOADED"))
    assertEquals(e.s3.objectCount(LoadBench.Bucket), objects + 3, "run manifest and report only")
    assertEquals(cluster.neptune.labelCount(M.GraphRun.label), 1)
  }

  test("the LIVE path: a loader that refuses the request leaves the cluster empty and says so") {
    val e = LoadBench.emulated()
    val cluster = EmulatedCluster(e, run1)
    cluster.loader.faults += TestKit.json(
      400,
      ujson.Obj("code" -> "BadRequestException", "detailedMessage" -> TestKit.SentinelToken)
    )
    val report = cluster.load(run1)
    assertEquals(report.outcome, LoadReport.CompletedWithFailedSteps)
    val step = report.steps.find(_.step == Steps.NeptuneSubmit).get
    assert(step.failures.exists(_.startsWith("BULK_LOAD_SUBMIT_REFUSED")), step.failures.toString)
    assert(!step.failures.exists(TestKit.leaks), "no reply text in a failure")
    assertEquals(report.bulkLoad.map(_.state), Some("SUBMIT_REFUSED"))
    assertEquals(cluster.neptune.vertexCount, 0)
    assert(!TestKit.leaks(LoadReport.text(report)))
  }

  // ---------------------------------------------------------------- missing objects answered 403

  /** The emulated bucket under the PREFIX-STRICT policy: a missing key answers 403, and a listing
    * is allowed only under `<area prefix>runs/` of the areas a loader may read.
    */
  private def prefixStrict(): LoadBench.Emulated =
    val e = LoadBench.emulated()
    e.s3.missingKeyAnswers403 = true
    e.s3.listablePrefixes = Some(
      Vector("curated/runs/", "graph/runs/", "semantic-context/runs/", "reports/runs/")
    )
    e

  test(
    "403 mode: the loader paths that depend on absence work (run manifest, read-back, closed run)"
  ) {
    val e = prefixStrict()
    // a FRESH run: the run-manifest probe finds no object (403, confirmed absent by the listing)
    val report = right(e.bench.loader(run1).load(LoadBench.verify(bounds = bounds))).report
    assertEquals(report.outcome, LoadReport.Completed, report.failedSteps.toString)
    val answers = e.objects.missingObjectAnswers
    assert(answers.absentBy403AndListing > 0, answers.toString)
    assertEquals((answers.absentBy404, answers.denied403), (0, 0))
    // every probe listing named an exact key under a listable prefix, with max-keys=1
    val probes = e.s3.requests
      .filter(r => r.method == "GET" && Option(r.uri.getRawQuery).exists(_.contains("list-type=2")))
      .map(r => TestKit.form(r.uri.getRawQuery))
    assert(probes.nonEmpty)
    assert(probes.forall(q => q("max-keys") == "1" && !q.contains("delimiter")), probes.toString)
    // the same run again (closed-run check and read-back), then a NEW run (cross-run skips, whose
    // report reads the earlier run's manifests back): nothing is written anew
    val objects = e.s3.objectCount(LoadBench.Bucket)
    val same = right(e.bench.loader(run1).load(LoadBench.verify(bounds = bounds))).report
    assert(same.steps.forall(_.disposition == StepDisposition.ALREADY_DONE_THIS_RUN))
    val other = right(e.bench.loader(run2).load(LoadBench.verify(bounds = bounds))).report
    assertEquals(other.outcome, LoadReport.Completed)
    assertEquals(other.graph.preparedByLoadRunId, run1)
    assertEquals(e.s3.objectCount(LoadBench.Bucket), objects)
    // the outcome is the same as in the 404 mode: the same keys with the same content
    val (clean, _) = loaded
    def keys(b: LoadBench) = S3Area.values.toVector.flatMap(b.keys).filter(_.contains(run1.value))
    e.s3.listablePrefixes = None
    assertEquals(keys(e.bench).toSet, keys(clean.bench).toSet)
  }

  test("403 mode: a run that ended with failed steps is still refused (its report is read back)") {
    val e = prefixStrict()
    val cluster = EmulatedCluster(e, run1)
    cluster.loader.faults += TestKit.json(400, ujson.Obj("code" -> "BadRequestException"))
    assertEquals(cluster.load(run1).outcome, LoadReport.CompletedWithFailedSteps)
    val again = e.bench
      .loader(
        run1,
        withVectors = false,
        change = _.copy(dryRun = false, bulkLoad = cluster.settings, live = Some(cluster.live))
      )
      .load(LoadBench.verify(bounds = bounds))
    assert(again.left.exists(_.code == "RUN_ENDED_WITH_FAILED_STEPS"), again.toString)
  }

  test("403 mode: the submission journal of a live load reads its absent next record as absent") {
    val e = prefixStrict()
    val cluster = EmulatedCluster(e, run1)
    cluster.complete(records = 64)
    val report = cluster.load(run1)
    assertEquals(report.outcome, LoadReport.Completed, report.failedSteps.toString)
    assertEquals(report.bulkLoad.map(_.state), Some("LOADED"))
    assertEquals(cluster.loader.started.size, 1)
    // a second run reads the whole journal (and one absent record after it) and submits nothing
    val again = cluster.load(run2)
    assertEquals(again.bulkLoad.map(_.state), Some("LOADED"))
    assertEquals(cluster.loader.started.size, 1)
    assertEquals(e.objects.missingObjectAnswers.denied403, 0)
  }

  test("403 mode with the listing DENIED: the load fails closed and writes no object") {
    val e = LoadBench.emulated()
    e.s3.missingKeyAnswers403 = true
    e.s3.denyListing = true
    val r = e.bench.loader(run1).load(LoadBench.verify(bounds = bounds))
    assert(r.left.exists(f => f.kind == FailureKind.STEP && f.code == "ACCESS_DENIED"), r.toString)
    assertEquals(e.s3.objectCount(LoadBench.Bucket), 0)
    assertEquals(e.objects.missingObjectAnswers.absentBy403AndListing, 0)
  }

  test("resume through the live adapters after a provider failure in the middle of the CSV step") {
    val e = LoadBench.emulated()
    e.bench.objects.failPut = Some(_.key.contains("neptune/csv/edge-AUTHORED"))
    assert(e.bench.loader().load(LoadBench.verify(bounds = bounds)).isLeft)
    e.bench.objects.failPut = None
    val report = right(e.bench.loader().load(LoadBench.verify(bounds = bounds))).report
    assertEquals(report.outcome, LoadReport.Completed)
    val csv = report.steps.find(_.step == Steps.NeptuneCsv).get
    assertEquals((csv.status, csv.attempt), (RunStepStatus.SUCCEEDED, 2))
    val (clean, _) = loaded
    def csvKeys(b: LoadBench) = b.keys(S3Area.GRAPH).toSet
    assertEquals(csvKeys(e.bench), csvKeys(clean.bench))
  }
