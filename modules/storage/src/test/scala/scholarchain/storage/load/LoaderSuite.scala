package scholarchain.storage.load

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.enums.{CommunityStatus, DataScope, RunStepStatus, SummaryDocumentType}
import scholarchain.core.enums.VectorIndexKind
import scholarchain.core.id.{Hashing, RunId}
import scholarchain.core.json.Wire
import scholarchain.core.model.{ResearcherMetricRow, RunLedgerEntry, SemanticSummary}
import scholarchain.core.port.{ObjectKey, PortError, PutMode, VectorKey, VectorStore}
import scholarchain.core.provenance.RunManifest
import scholarchain.storage.aws.{Jitter, Retry, RetryPolicy}
import scholarchain.storage.contract.DynamoBackend
import scholarchain.storage.load.Loader.Steps
import scholarchain.storage.memory.{InMemoryItemStore, InMemoryVectors}
import scholarchain.storage.neptune.{BulkLoadSettings, NeptuneBulkLoadManifest}
import scholarchain.storage.s3.S3Area
import scholarchain.storage.testkit.*
import scholarchain.storage.testkit.TestKit.right
import scholarchain.storage.vectors.RejectedVectorRecord

/** The loader over in-memory fakes of every store (no emulator, no AWS). */
class LoaderSuite extends munit.FunSuite:
  private val run1 = Samples.loadRun
  private val run2: RunId = right(RunId.parse("run-2a2b2c2d-3e3f-4a4b-8c8d-9e9f0a0b0c0d"))
  private val Tables = DynamoBackend.Tables

  /** The graph content id of the fixture exchange (the `GraphRun` vertex of every load of it). */
  private lazy val contentId: RunId =
    scholarchain.storage.neptune.NeptuneGraphModel
      .graphContentRunId(Samples.exportRun, LoadFixture.exchange.manifestSha256)

  private final case class World(
      bench: LoadBench,
      items: InMemoryItemStore,
      vectors: InMemoryVectors
  ):
    def snapshot: Map[String, String] =
      S3Area.values.toVector.flatMap { area =>
        bench.keys(area).map { k =>
          val key = right(ObjectKey.of(LoadBench.Bucket, k))
          k -> right(bench.objects.head(key)).get.sha256Hex.get
        }
      }.toMap
    def vectorCount: Int = VectorIndexKind.values.map(vectors.count).sum
    def ledger(run: RunId, step: String, key: String): Option[RunLedgerEntry] =
      right(bench.stores.runLedger.get(run, step, key))
    def counts: (Int, Int, Int, Int) =
      (
        bench.objects.created,
        items.count(Tables.researcherMetrics),
        items.count(Tables.artifactRegistry),
        vectorCount
      )

  private def world(): World =
    val (bench, items, vectors) = LoadBench.fakes()
    World(bench, items, vectors)

  private def step(r: LoadReport, name: String, key: String): StepReport =
    r.steps.find(s => s.step == name && s.loadKey == key).getOrElse(fail(s"no step $name $key"))

  private lazy val reference: (World, LoadReport) =
    val w = world()
    (w, right(w.bench.loader().load(LoadBench.verify())).report)

  // ---------------------------------------------------------------- the full load

  test("a full load completes: every step SUCCEEDED and EXECUTED, in the documented order") {
    val (_, report) = reference
    assertEquals(report.outcome, LoadReport.Completed)
    assertEquals(
      report.steps.map(s => s.step.stripPrefix("storage.load.") -> s.loadKey),
      Vector(
        "verify" -> "exchange",
        "run-manifest" -> "run",
        "archive" -> "exchange",
        "neptune-csv" -> "bulk-load",
        "metric-cache" -> "researcher_collaboration_metrics",
        "metric-cache" -> "component_membership",
        "metric-cache" -> "community_membership",
        "metric-cache" -> "bridge_measure",
        "metric-cache" -> "k_core",
        "semantic-text" -> "semantic_summary",
        "vector-input" -> "semantic_summary",
        "vectors" -> "researcher-profile-v1",
        "vectors" -> "collaboration-community-v1",
        "vectors" -> "paper-abstract-v1",
        "vectors" -> "collaboration-path-v1",
        "report" -> "run"
      )
    )
    report.steps.foreach { s =>
      assertEquals(s.status, RunStepStatus.SUCCEEDED, s.toString)
      assertEquals(s.disposition, StepDisposition.EXECUTED)
      assertEquals(s.attempt, 1)
      assertEquals(s.producedBy, run1)
    }
    assert(!report.steps.exists(_.loadKey == "topic-institution-summary-v1"), "NO SOURCE")
  }

  test("every flag is carried: dry run, scratch candidate and data scope in every artifact") {
    val (w, report) = reference
    assertEquals(
      (report.dryRun, report.scratchCandidate, report.dataScope),
      (true, true, DataScope.SYNTHETIC_FIXTURE)
    )
    val text = new String(w.bench.bytes(S3Area.REPORTS, run1, Loader.ReportTextName), UTF_8)
    assertEquals(
      text.linesIterator.take(3).toVector,
      Vector(
        "*** DRY RUN: local fakes and files only; NOTHING was loaded into AWS ***",
        "*** SCRATCH CANDIDATE (scratchCandidate = true): not accepted data ***",
        "*** data scope: SYNTHETIC_FIXTURE ***"
      )
    )
    Vector(
      S3Area.REPORTS -> Loader.ReportName,
      S3Area.GRAPH -> Loader.BulkLoadManifestName,
      S3Area.SEMANTIC_CONTEXT -> Loader.VectorInputManifestName
    ).foreach { (area, name) =>
      val json = ujson.read(new String(w.bench.bytes(area, run1, name), UTF_8))
      assertEquals(
        json.obj.keys.take(4).toVector,
        Vector("schemaVersion", "dryRun", "scratchCandidate", "dataScope")
      )
      assertEquals(json("dryRun").bool, true)
      assertEquals(json("scratchCandidate").bool, true)
      assertEquals(json("dataScope").str, "SYNTHETIC_FIXTURE")
    }
    val stored = right(
      Wire.decode[LoadReport](
        new String(w.bench.bytes(S3Area.REPORTS, run1, Loader.ReportName), UTF_8).trim
      )
    )
    // the stored report was written before its own step ended; everything else is the same
    assertEquals(stored.steps, report.steps.dropRight(1))
    assertEquals(stored.graph, report.graph)
    assert(stored.targets.contains("in-memory fakes"))
    // the limitations are derived from THIS load: its targets, its flags, its vector stage, its rows
    val limits = stored.limitations
    assert(limits.head.startsWith("DRY RUN. The stores of this load were: TEST: in-memory fakes"))
    assert(limits.exists(_.contains("openCypher templates UNVERIFIED against Neptune")))
    assert(limits.exists(_.contains("SYNTHETIC-TEST-ONLY")))
    // RESOLVES_TO is built from the mention rows; DERIVED_FROM is the explicit, stated gap
    assert(
      limits.exists(_.contains("RESOLVES_TO is built ONLY from the 6 mention_resolution rows"))
    )
    assert(limits.exists(_.contains("DERIVED_FROM is NOT BUILT (explicit gap)")))
    assert(limits.exists(_.contains("no MatchDecision vertex is fabricated")))
    assertEquals(stored.graph.edgeLabelsNotBuilt, Vector("DERIVED_FROM"))
    assertEquals(
      stored.graph.mentionResolution,
      Some(
        scholarchain.storage.neptune
          .MentionResolutionCounts(5, 1, LoadFixture.decisionLinks.size.toLong, 5)
      )
    )
    assert(text.contains("edge labels NOT BUILT (explicit gap): DERIVED_FROM"))
    assert(text.contains("mention_resolution rows: RESOLVED 5"))
    // dataset identity, source version and data scope are three facts, stated apart
    assert(
      limits.exists(_.contains("sourceDataset is the DATASET IDENTITY: the source export run"))
    )
    assert(limits.exists(_.contains("REAL_SAMPLE is a scope, not a data set")))
    // a dry run says that nothing was submitted, and has no submission section
    assert(limits.exists(_.contains("PREPARED_NOT_SUBMITTED: no loader job was started")))
    assertEquals(stored.bulkLoad, None)
    assert(!text.contains("BULK LOAD (submission journal"))
    // generated summaries under the required index name are labelled as NOT abstracts
    assert(
      limits.exists(l => l.contains("paper-abstract-v1 is fed by") && l.contains("NOT abstracts"))
    )
    assert(text.contains("NOTE: paper-abstract-v1 holds GENERATED WORK_SUMMARY texts"))
    assert(text.contains("topic-institution-summary-v1 has NO SOURCE"))
    assert(limits.exists(_.contains("NEW run id")))
    assert(limits.exists(_.startsWith("SCRATCH CANDIDATE")))
    assert(text.contains("openCypher templates UNVERIFIED against Neptune"))
    assert(text.contains("LOADER RISK counters"))
    assert(text.contains("must be the FIRST check on a live load"))
    // the hostile title of no fixture row: the fixture's quote-and-comma text is in a summary, not
    // in the graph, so the graph's backslash counters are 0 and its non-ASCII counter is not
    val risk = text.linesIterator.filter(_.startsWith("  risk ")).toVector
    assertEquals(risk.size, stored.graph.totals.size)
    assert(risk.contains("  risk vertex GraphRun 0 0 0 0 0"), risk.toString)
  }

  test("limitations follow the load: no vector source, flag off, another target description") {
    val w = world()
    val report = right(
      w.bench
        .loader(withVectors = false, change = _.copy(paperAbstractFromWorkSummary = false))
        .load(LoadBench.verify())
    ).report
    val limits = report.limitations
    assert(limits.exists(_.startsWith("No embedding and no vector exists (NOT_EMBEDDED_PHASE_8)")))
    assert(!limits.exists(_.contains("The vectors of this load are SYNTHETIC")))
    assert(limits.exists(_.startsWith("paper-abstract-v1 is NOT fed (flag off)")))
    val other = LoadReport.limitationsOf(
      dryRun = false,
      "some other stores",
      scratchCandidate = false,
      VectorInputManifest.NotEmbedded,
      paperAbstractFromWorkSummary = true,
      Some(8933L),
      Some(0L)
    )
    assert(
      other.head.startsWith(
        "NOT a dry run (dryRun = false). The stores of this load were: some other stores"
      )
    )
    assert(!other.exists(_.contains("DRY RUN")))
    assert(!other.exists(_.contains("PREPARED_NOT_SUBMITTED: no loader job was started")))
    assert(other.exists(_.contains("submitting them is a LATER step")))
    assert(other.exists(_.contains("the 8933 mention_resolution rows")))
    assert(other.exists(_.startsWith("scratchCandidate = false")))
    val loaded = LoadReport.limitationsOf(
      dryRun = false,
      "some other stores",
      scratchCandidate = false,
      VectorInputManifest.NotEmbedded,
      paperAbstractFromWorkSummary = true,
      Some(8933L),
      Some(0L),
      Some(95388L),
      Some("LOAD_FAILED")
    )
    assert(
      loaded.exists(
        _.contains("the submission journal of the Neptune bulk load ends in state LOAD_FAILED")
      )
    )
    assert(loaded.exists(_.contains("its 95388 LINK rows")))
  }

  test("a load that is not a dry run and has no live part is refused before anything is written") {
    val w = world()
    val r = w.bench.loader(change = _.copy(dryRun = false)).load(LoadBench.verify())
    assert(
      r.left.exists(f => f.kind == FailureKind.REFUSED && f.code == "LIVE_LOAD_NOT_AVAILABLE"),
      r.toString
    )
    assertEquals(w.counts, (0, 0, 0, 0))
    assertEquals(w.items.count(Tables.runLedger), 0)
  }

  test(
    "the six areas: curated, graph, semantic-context and reports are written; raw and logs are not"
  ) {
    val (w, _) = reference
    val b = w.bench
    assertEquals(b.keys(S3Area.RAW), Vector.empty)
    assertEquals(b.keys(S3Area.LOGS), Vector.empty)
    val prefix = s"runs/${run1.value}/"
    val curated = b.keys(S3Area.CURATED).map(_.stripPrefix("curated/" + prefix))
    val built = LoadFixture.exchange
    assertEquals(
      curated.toSet,
      built.files.keySet.map(p => s"load-exchange/${Samples.converterRun.value}/$p") ++ Set(
        s"load-exchange/${Samples.converterRun.value}/load-exchange-manifest.json",
        s"source-export/${Samples.exportRun.value}/export-manifest.json"
      )
    )
    built.files.foreach { (path, bytes) =>
      val archived =
        b.bytes(S3Area.CURATED, run1, s"load-exchange/${Samples.converterRun.value}/$path")
      assertEquals(Hashing.sha256Hex(archived), Hashing.sha256Hex(bytes), path)
    }
    val graph = b.keys(S3Area.GRAPH).map(_.stripPrefix("graph/" + prefix))
    assert(graph.contains("neptune/neptune-bulk-load-manifest.json"))
    assert(
      graph
        .filter(_.startsWith("neptune/csv/"))
        .forall(_.matches("neptune/csv/(vertex|edge)-[A-Za-z_]+-[0-9]{5}\\.csv"))
    )
    val semantic = b.keys(S3Area.SEMANTIC_CONTEXT).map(_.stripPrefix("semantic-context/" + prefix))
    assertEquals(semantic.count(_.startsWith("texts/chunk-v1-")), LoadFixture.data.summaries.size)
    assert(
      Set(
        "texts-index.jsonl",
        "vector-input/vector-inputs.jsonl",
        "vector-input/vector-input-manifest.json"
      ).subsetOf(semantic.toSet)
    )
    val reports = b.keys(S3Area.REPORTS).map(_.stripPrefix("reports/" + prefix))
    assertEquals(reports.toSet, Set("run-manifest.json", "load-report.json", "load-report.txt"))
  }

  test("every object except a text is registered with hash, size, schema, kind and source run") {
    val (w, _) = reference
    val records = right(w.bench.stores.artifacts.byRun(run1))
    val objects = w.snapshot.filterNot(_._1.contains("/texts/chunk-v1-"))
    assertEquals(
      records.map(_.s3Uri).toSet,
      objects.keySet.map(k => s"s3://${LoadBench.Bucket}/$k")
    )
    records.foreach { r =>
      assertEquals(r.sha256Hex, objects(r.s3Uri.stripPrefix(s"s3://${LoadBench.Bucket}/")), r.s3Uri)
      assert(r.sourceRunId.exists(Set(Samples.converterRun, Samples.exportRun)), r.toString)
    }
    assertEquals(
      records.map(_.kind).toSet,
      Set(
        "run-manifest",
        "load-exchange-manifest",
        "export-manifest",
        "load-exchange-table-file",
        "neptune-bulk-load-csv",
        "neptune-bulk-load-manifest",
        "semantic-text-index",
        "vector-inputs",
        "vector-input-manifest",
        "load-report",
        "load-report-text"
      )
    )
  }

  test("the run manifest anchors the run: parents, input hashes, code revision, options") {
    val (w, _) = reference
    val m = right(
      Wire.decode[RunManifest](
        new String(w.bench.bytes(S3Area.REPORTS, run1, Loader.RunManifestName), UTF_8).trim
      )
    )
    assertEquals(m.runId, run1)
    assertEquals(m.parentRunIds, Vector(Samples.converterRun, Samples.exportRun))
    assertEquals(m.step, "storage.load")
    assertEquals(
      m.inputs.map(_.checksum),
      Vector(
        s"sha256:${LoadFixture.exchange.manifestSha256}",
        s"sha256:${Hashing.sha256Hex(LoadFixture.exchange.sourceManifestBytes)}"
      )
    )
    assertEquals(m.parameters("load.dryRun"), "true")
    assertEquals(m.parameters("load.scratchCandidate"), "true")
    assertEquals(m.parameters("load.dataScope"), "SYNTHETIC_FIXTURE")
    assert(m.parameters("load.embeddingModel").contains("SYNTHETIC-TEST-ONLY"))
    assertEquals(m.createdAt, TestKit.T0.toString)
  }

  test("ledger entries carry provenance to the converter run and the export run") {
    val (w, report) = reference
    report.steps.foreach { s =>
      val e = w.ledger(run1, s.step, s.loadKey).get
      assertEquals(e.status, RunStepStatus.SUCCEEDED)
      assertEquals(e.version, 2L)
      assertEquals(e.provenance.inputRunIds, Vector(Samples.converterRun, Samples.exportRun))
      assertEquals(
        e.provenance.supportRef,
        Some(s"load-exchange-manifest-sha256:${LoadFixture.exchange.manifestSha256}")
      )
      assertEquals(e.counts, s.counts)
    }
  }

  // ---------------------------------------------------------------- idempotency

  test("reload with the SAME run id: nothing is written, not even attempted") {
    val w = world()
    val first = right(w.bench.loader().load(LoadBench.verify())).report
    val before = (w.counts, w.bench.objects.puts, w.items.count(Tables.runLedger), w.snapshot)
    val second = right(w.bench.loader().load(LoadBench.verify())).report
    assertEquals(
      (w.counts, w.bench.objects.puts, w.items.count(Tables.runLedger), w.snapshot),
      before
    )
    assertEquals(second.outcome, LoadReport.Completed)
    second.steps.foreach(s =>
      assertEquals(s.disposition, StepDisposition.ALREADY_DONE_THIS_RUN, s.step)
    )
    // nothing executed, so this invocation never needed (or recorded) the run-manifest step
    assertEquals(
      second.steps.map(s => (s.step, s.loadKey, s.status)),
      first.steps.filterNot(_.step == Steps.RunManifest).map(s => (s.step, s.loadKey, s.status))
    )
    assertEquals(second.graph, first.graph)
  }

  test("reload with a NEW run id: zero new objects, metric rows, artifact records and vectors") {
    val w = world()
    val first = right(w.bench.loader(run1).load(LoadBench.verify())).report
    val before = (w.counts, w.snapshot)
    val ledgerBefore = w.items.count(Tables.runLedger)
    val second = right(w.bench.loader(run2).load(LoadBench.verify())).report
    assertEquals((w.counts, w.snapshot), before)
    assertEquals(second.outcome, LoadReport.Completed)
    val loading = second.steps.filterNot(_.step == Steps.Verify)
    assert(
      !loading.exists(_.step == Steps.RunManifest),
      "a run that writes nothing has no manifest"
    )
    loading.foreach { s =>
      assertEquals(s.status, RunStepStatus.SKIPPED_UNCHANGED, s.step)
      assertEquals(s.disposition, StepDisposition.SKIPPED_UNCHANGED_EARLIER_RUN)
      assertEquals(s.producedBy, run1)
      val e = w.ledger(run2, s.step, s.loadKey).get
      assertEquals(e.provenance.inputRunIds, Vector(Samples.converterRun, Samples.exportRun, run1))
    }
    // the only new items anywhere are the new run's own ledger entries
    assertEquals(w.items.count(Tables.runLedger), ledgerBefore + second.steps.size)
    assertEquals(second.graph, first.graph, "the report reads the earlier run's bulk-load manifest")
    assertEquals(second.graph.preparedByLoadRunId, run1)
    assertEquals(second.loadRunId, run2)
  }

  // ---------------------------------------------------------------- resume

  private def resumes(name: String, failedStep: String, key: String)(
      inject: World => Unit
  )(heal: World => Unit): Unit =
    test(s"resume after an injected failure in $name: the step is retried, nothing is duplicated") {
      val w = world()
      inject(w)
      val failed = w.bench.loader().load(LoadBench.verify())
      assert(failed.left.exists(_.kind == FailureKind.STEP), failed.toString)
      val entry = w.ledger(run1, failedStep, key).get
      assertEquals(entry.status, RunStepStatus.FAILED)
      assert(
        entry.failures.nonEmpty && entry.failures.forall(!_.contains("Ada")),
        entry.failures.toString
      )
      heal(w)
      val report = right(w.bench.loader().load(LoadBench.verify())).report
      assertEquals(report.outcome, LoadReport.Completed)
      val retried = step(report, failedStep, key)
      assertEquals(
        (retried.status, retried.attempt, retried.disposition),
        (RunStepStatus.SUCCEEDED, 2, StepDisposition.EXECUTED)
      )
      assertEquals(w.ledger(run1, failedStep, key).get.version, 4L)
      report.steps
        .takeWhile(_ ne retried)
        .foreach(s => assertEquals(s.disposition, StepDisposition.ALREADY_DONE_THIS_RUN, s.step))
      // exactly the objects, rows and vectors of an uninterrupted load (the report differs only in
      // the attempt number it records for the retried step)
      val (clean, _) = reference
      def data(m: Map[String, String]) = m.filterNot(_._1.contains("/load-report."))
      assertEquals(data(w.snapshot), data(clean.snapshot))
      assertEquals(w.snapshot.keySet, clean.snapshot.keySet)
      assertEquals(w.counts, clean.counts)
    }

  private def failKeys(part: String): World => Unit =
    w => w.bench.objects.failPut = Some(_.key.contains(part))
  private val healObjects: World => Unit = w => w.bench.objects.failPut = None

  resumes("the archive", Steps.Archive, "exchange")(
    failKeys("load-exchange/" + Samples.converterRun.value + "/work_node/part-00001")
  )(healObjects)
  resumes("the Neptune CSV", Steps.NeptuneCsv, "bulk-load")(
    failKeys("neptune/csv/edge-COAUTHORED_WITH")
  )(healObjects)
  resumes("the bulk-load manifest", Steps.NeptuneCsv, "bulk-load")(
    failKeys("neptune-bulk-load-manifest")
  )(healObjects)
  // one cache call per table in this small fixture: the first two tables load, the third fails
  resumes("the metric cache", Steps.MetricCache, "community_membership")(
    _.bench.metrics.failAt = Some(3)
  )(_ => ())
  resumes("the semantic texts", Steps.SemanticText, "semantic_summary")(
    failKeys("texts/chunk-v1-" + LoadFixture.pathSummary.chunkId.value.takeRight(64).take(8))
  )(healObjects)
  resumes("the vector inputs", Steps.VectorInput, "semantic_summary")(
    failKeys("vector-input/vector-input-manifest")
  )(healObjects)
  resumes("the vectors", Steps.Vectors, "collaboration-community-v1") { w =>
    w.bench.vectorWriter.error = PortError.AccessDenied("injected")
    w.bench.vectorWriter.failAt = Some(2)
  }(_ => ())
  resumes("the report", Steps.Report, "run")(failKeys("load-report.txt"))(healObjects)
  resumes("the run manifest", Steps.RunManifest, "run")(failKeys("run-manifest"))(healObjects)

  test("a STARTED entry left by an attempt that never reported is continued as the next attempt") {
    val w = world()
    val x = LoadBench.verify()
    val hash = Loader.stepHash(
      Steps.Archive,
      dryRun = true,
      x.manifestSha256,
      x.sourceExportManifestSha256
    )
    val stale = RunLedgerEntry(
      run1,
      Steps.Archive,
      1,
      "exchange",
      hash,
      RunStepStatus.STARTED,
      Map.empty,
      0,
      Vector.empty,
      1,
      Samples.loadProvenance.copy(step = Steps.Archive)
    )
    right(w.bench.stores.runLedger.begin(stale))
    val report = right(w.bench.loader().load(x)).report
    val archive = step(report, Steps.Archive, "exchange")
    assertEquals((archive.status, archive.attempt), (RunStepStatus.SUCCEEDED, 2))
    assertEquals(w.ledger(run1, Steps.Archive, "exchange").get.version, 3L)
  }

  // ---------------------------------------------------------------- conflicts

  test(
    "a different metric row under an existing key fails the step, is recorded, overwrites nothing"
  ) {
    val w = world()
    val seeded = ResearcherMetricRow.Metrics(
      Samples
        .metrics(Samples.researcherIds(0), Samples.early)
        .copy(
          publicationCount = 99,
          averageCoauthorsObserved = 5.0 / 99,
          averageCoauthorsResolved = 3.0 / 99
        )
    )
    right(w.bench.stores.metrics.put(Samples.exportRun, Vector(seeded)))
    val r = w.bench.loader().load(LoadBench.verify())
    assert(
      r.left.exists(f => f.kind == FailureKind.STEP && f.code == "CONDITION_FAILED"),
      r.toString
    )
    val entry = w.ledger(run1, Steps.MetricCache, "researcher_collaboration_metrics").get
    assertEquals(entry.status, RunStepStatus.FAILED)
    assert(entry.failures.head.startsWith("CONDITION_FAILED"), entry.failures.toString)
    val kept = right(
      w.bench.stores.metrics.get(Samples.exportRun, Samples.researcherIds(0), Samples.early)
    ).get
    assertEquals(kept.metrics.map(_.publicationCount), Some(99L))
    assertEquals(
      w.ledger(run1, Steps.MetricCache, "component_membership"),
      None,
      "the load stopped"
    )
  }

  test(
    "a different object under an existing run-scoped key fails the step and is not overwritten"
  ) {
    val w = world()
    val key = w.bench.key(
      S3Area.SEMANTIC_CONTEXT,
      run1,
      Loader.TextDirectory + VectorPrep.textName(LoadFixture.profile0.chunkId)
    )
    right(
      w.bench.objects.put(key, "another text".getBytes(UTF_8), Loader.TextType, PutMode.CreateOnly)
    )
    val r = w.bench.loader().load(LoadBench.verify())
    assert(r.left.exists(_.code == "CONDITION_FAILED"), r.toString)
    assertEquals(new String(right(w.bench.objects.get(key, 1000)).get, UTF_8), "another text")
    assertEquals(
      w.ledger(run1, Steps.SemanticText, "semantic_summary").get.status,
      RunStepStatus.FAILED
    )
    assertEquals(w.vectorCount, 0)
  }

  test("the same run id with another exchange is refused: one run never loads two inputs") {
    val w = world()
    right(w.bench.loader().load(LoadBench.verify()))
    val before = w.snapshot
    val other = LoadFixture.build(LoadFixture.data.j5Like.tables)
    val r = w.bench.loader().load(LoadBench.verify(other))
    assert(r.left.exists(_.code == "LEDGER_CONTENT_CONFLICT"), r.toString)
    assertEquals(w.snapshot, before)
  }

  test(
    "a failed graph check fails the Neptune step by name; no CSV is written, later steps do not run"
  ) {
    val w = world()
    val broken = LoadFixture.data.copy(support = LoadFixture.data.support.tail)
    val r = w.bench.loader().load(LoadBench.verify(LoadFixture.build(broken.tables)))
    assert(r.left.exists(_.code == "GRAPH_VALIDATION_FAILED"), r.toString)
    val entry = w.ledger(run1, Steps.NeptuneCsv, "bulk-load").get
    assertEquals(entry.status, RunStepStatus.FAILED)
    assert(entry.failures.head.contains("coauthor-support-count=1"), entry.failures.toString)
    assertEquals(w.bench.keys(S3Area.GRAPH), Vector.empty)
    assertEquals(w.items.count(Tables.researcherMetrics), 0)
    assertEquals(w.vectorCount, 0)
  }

  // ---------------------------------------------------------------- preconditions

  test("refused before any write: a reused run id, a bad code revision, a foreign vector source") {
    val w = world()
    val x = LoadBench.verify()
    def refused(r: Either[LoadFailure, LoadResult], code: String) =
      assert(r.left.exists(f => f.kind == FailureKind.REFUSED && f.code == code), r.toString)
    refused(w.bench.loader(Samples.converterRun).load(x), "BAD_RUN_ID")
    refused(w.bench.loader(Samples.exportRun).load(x), "BAD_RUN_ID")
    refused(w.bench.loader(change = _.copy(codeRevision = "HEAD")).load(x), "BAD_CODE_REVISION")
    val real = new VectorSource:
      val spec = SyntheticVectors.spec.copy(modelId = "some-real-model")
      def embed(input: EmbeddingInput) = SyntheticVectors.embed(input)
    val foreign = w.bench
      .targets(withVectors = true)
      .copy(vectors = Some(VectorTarget(real, w.bench.vectorWriter, w.bench.vectorStore)))
    refused(
      Loader(foreign, w.bench.options(run1), w.bench.clock, w.bench.ticker, Retry.none).load(x),
      "VECTOR_SOURCE_NOT_ALLOWED"
    )
    val wide = new VectorSource:
      val spec = SyntheticVectors.spec.copy(dimension = 16)
      def embed(input: EmbeddingInput) = SyntheticVectors.embed(input)
    val mismatched = w.bench
      .targets(withVectors = true)
      .copy(vectors = Some(VectorTarget(wide, w.bench.vectorWriter, w.bench.vectorStore)))
    refused(
      Loader(mismatched, w.bench.options(run1), w.bench.clock, w.bench.ticker, Retry.none).load(x),
      "VECTOR_SPEC_MISMATCH"
    )
    assertEquals(w.counts, (0, 0, 0, 0))
    assertEquals(w.items.count(Tables.runLedger), 0)
  }

  test("the time bound refuses between steps") {
    val w = world()
    val x = LoadBench.verify(bounds = LoadBounds.Default.copy(maxDurationMs = 1000))
    // a ticker that moves 600 ms at every reading: the bound is passed after a few steps
    val ticker: scholarchain.storage.aws.Ticker = () =>
      w.bench.ticker.advanceMs(600)
      w.bench.ticker.nanos()
    val slow =
      Loader(w.bench.targets(true), w.bench.options(run1), w.bench.clock, ticker, Retry.none)
    val r = slow.load(x)
    assert(r.left.exists(_.kind == FailureKind.BOUNDS), r.toString)
    assertEquals(w.vectorCount, 0)
  }

  // ---------------------------------------------------------------- Neptune stage

  test("the bulk-load manifest lists exactly the CSV objects, with their hashes, rows and totals") {
    val (w, report) = reference
    val m = right(
      Wire.decode[NeptuneBulkLoadManifest](
        new String(w.bench.bytes(S3Area.GRAPH, run1, Loader.BulkLoadManifestName), UTF_8).trim
      )
    )
    val prefix = s"graph/runs/${run1.value}/neptune/csv/"
    assertEquals(m.csvPrefixUri, s"s3://${LoadBench.Bucket}/$prefix")
    val objects = w.snapshot.filter(_._1.startsWith(prefix))
    assertEquals(m.files.map(f => (prefix + f.key) -> f.sha256Hex).toMap, objects)
    assertEquals(m.loadRunId, run1)
    assertEquals(m.graphRunId, contentId)
    assertNotEquals(m.graphRunId, run1, "the graph run names the content, not the load attempt")
    assertEquals(m.readSideStatus, "openCypher templates UNVERIFIED against Neptune")
    assertEquals(m.exchangeManifestSha256, LoadFixture.exchange.manifestSha256)
    assertEquals(m.windows, Vector(Samples.early, Samples.late))
    assertEquals(m.loadStatus, "PREPARED_NOT_SUBMITTED")
    assertEquals(m.reloadIdempotency, "UNVERIFIED")
    assertEquals(m.loaderRequestComplete, false)
    assert(
      m.loaderRequestJson.contains(
        "<UNSET:neptune.bulkLoadS3Prefix>runs/" + run1.value + "/neptune/csv/"
      )
    )
    val totals = m.totals.map(t => t.label -> t.rows).toMap
    assertEquals(totals("COAUTHORED_WITH"), 3L)
    assertEquals(totals("SUPPORTED_BY"), LoadFixture.data.support.size.toLong)
    assertEquals(totals("PUBLISHED_IN"), 8L)
    assertEquals(totals("GraphRun"), 1L)
    assert(m.checks.forall(c => c.severity == "WARN" || c.violations == 0))
    assertEquals(
      m.checks.map(_.name).toSet,
      right(
        GraphValidator.validate(
          MemoryRows(LoadFixture.data),
          GraphParams(contentId, Samples.exportRun, true, DataScope.SYNTHETIC_FIXTURE)
        )
      ).checks.map(_.name).toSet
    )
    assertEquals(report.graph.bulkLoadId, m.bulkLoadId)
    assertEquals(step(report, Steps.NeptuneCsv, "bulk-load").counts("edge.COAUTHORED_WITH"), 3L)
  }

  test(
    "CSV bytes are deterministic and independent of the load run: two run ids, identical files"
  ) {
    val a = world()
    val b = world()
    right(a.bench.loader(run1).load(LoadBench.verify()))
    right(b.bench.loader(run1).load(LoadBench.verify()))
    assertEquals(a.snapshot, b.snapshot, "same run id: byte-identical objects")
    // another load run, in a store that has never seen the first: every CSV file, the GraphRun
    // vertex file included, has the same bytes, and so the same bulk-load id
    val c = world()
    val other = right(c.bench.loader(run2).load(LoadBench.verify())).report
    def csv(w: World, run: RunId) =
      w.snapshot.collect {
        case (k, sha) if k.contains("/neptune/csv/") => k.replace(run.value, "RUN") -> sha
      }
    assertEquals(csv(c, run2), csv(a, run1))
    assert(csv(a, run1).keys.exists(_.endsWith("vertex-GraphRun-00001.csv")))
    assertEquals(
      c.bench.bytes(S3Area.GRAPH, run2, Loader.CsvDirectory + "vertex-GraphRun-00001.csv").toVector,
      a.bench.bytes(S3Area.GRAPH, run1, Loader.CsvDirectory + "vertex-GraphRun-00001.csv").toVector
    )
    assertEquals(other.graph.bulkLoadId, reference._2.graph.bulkLoadId)
    assertEquals(other.graph.graphRunId, contentId)
    assertEquals(other.graph.preparedByLoadRunId, run2)
  }

  test(
    "vector prep counts what it cuts: a path of 17 members; a profile without a membership row"
  ) {
    val members = (1 to 17).toVector.map { i =>
      scholarchain.core.id.ResearcherId
        .scholarChain(Samples.Policy, Samples.mentionId(Samples.workIds(0), 100 + i))
    }
    // a path row no codec would accept (its edge path does not match), handed over raw
    val longPath = LoadFixture.pathRow.copy(researcherPath = members)
    val noMembership = LoadFixture.summary(
      Samples.ref(Samples.researcherIds(3).value),
      SummaryDocumentType.RESEARCHER_PROFILE,
      Some(Samples.early),
      "Synthetic profile of a researcher that has no community membership row."
    )
    val data = LoadFixture.data.copy(summaries = LoadFixture.data.summaries :+ noMembership)
    val rows = RawRows(data, Map(ExchangeTables.Paths.name -> Vector("raw" -> (longPath: Any))))
    val plan = right(
      VectorPrep.plan(
        rows,
        run1,
        Samples.exportRun,
        "sample-model:8",
        paperAbstractFromWorkSummary = true,
        chunk => Right(s"s3://sample-load/semantic-context/texts/${VectorPrep.textName(chunk)}")
      )
    )
    assertEquals(plan.rejected, Vector.empty)
    assertEquals(plan.counters("pathResearcherIdsTruncated"), 1L)
    val path = plan.of(VectorIndexKind.COLLABORATION_PATH).head
    assertEquals(path.metadata.researcherIds, members.take(16))
    // three different reasons for an absent communityId, three counters
    assertEquals(plan.counters("communityIdAbsentNoMembershipRow"), 1L)
    assertEquals(plan.counters("communityIdAbsentNotConverged"), 1L)
    assertEquals(plan.counters("communityIdAbsentNoRow"), 0L)
    val profile = plan.inputs.find(_.key == VectorKey.fromChunk(noMembership.chunkId)).get
    assertEquals(profile.metadata.communityId, None)
    // the consistent fixture cuts nothing
    assertEquals(reference._2.vectors.counters("pathResearcherIdsTruncated"), 0L)
    assertEquals(reference._2.vectors.counters("communityIdAbsentNoMembershipRow"), 0L)
  }

  test("an unisolated group is reported as retryable in the ledger and the rejected records") {
    val w = world()
    // a writer that reports one vector of the first index as an unisolated group
    val inner = w.bench.vectorWriter
    val grouped = new scholarchain.core.port.VectorWriter:
      def put(index: VectorIndexKind, records: Vector[scholarchain.core.port.VectorRecord]) =
        if index != VectorIndexKind.RESEARCHER_PROFILE then inner.put(index, records)
        else
          Right(
            scholarchain.core.port.VectorPutResult(
              0,
              0,
              records.map(r =>
                scholarchain.core.port.VectorRejection(
                  r.key,
                  scholarchain.storage.vectors.VectorPlanning.reason(
                    scholarchain.storage.vectors.VectorPlanning.ServiceRejectedBatch,
                    "ValidationException (group not isolated; retryable: not a finding about this vector)"
                  )
                )
              )
            )
          )
    val targets = w.bench
      .targets(withVectors = true)
      .copy(vectors = Some(VectorTarget(SyntheticVectors, grouped, w.bench.vectorStore)))
    val report = right(
      Loader(targets, w.bench.options(run1), w.bench.clock, w.bench.ticker, Retry.none)
        .load(LoadBench.verify())
    ).report
    val profiles = step(report, Steps.Vectors, "researcher-profile-v1")
    assertEquals(profiles.status, RunStepStatus.FAILED)
    assert(profiles.failures.head.startsWith("VECTORS_REJECTED: SERVICE_REJECTED_BATCH=2"))
    assert(profiles.failures.head.contains("retryable"), profiles.failures.toString)
    assert(profiles.failures.head.contains("not a finding about any one vector"))
    val lines = rejectedLines(w, "vectors-researcher-profile-v1")
    assertEquals(lines.map(_.reasonCode).distinct, Vector("SERVICE_REJECTED_BATCH"))
    assert(lines.forall(_.reason.contains("retryable")))
  }

  // ---------------------------------------------------------------- step content hashes (A1)

  test("a changed graph model defeats the cross-run skip of the graph step, and only of it") {
    val w = world()
    right(w.bench.loader(run1).load(LoadBench.verify()))
    val changed = right(
      w.bench
        .loader(run2, change = _.copy(graphModelFingerprint = "f" * 64))
        .load(LoadBench.verify())
    ).report
    val graph = step(changed, Steps.NeptuneCsv, "bulk-load")
    assertEquals(
      (graph.status, graph.disposition),
      (RunStepStatus.SUCCEEDED, StepDisposition.EXECUTED)
    )
    assertEquals(graph.producedBy, run2)
    assertEquals(
      step(changed, Steps.Archive, "exchange").disposition,
      StepDisposition.SKIPPED_UNCHANGED_EARLIER_RUN
    )
    assertEquals(
      step(changed, Steps.SemanticText, "semantic_summary").disposition,
      StepDisposition.SKIPPED_UNCHANGED_EARLIER_RUN
    )
    // the new run wrote its own CSV and manifest and reported on them
    assert(w.bench.keys(S3Area.GRAPH).exists(_.contains(run2.value)))
    assertEquals(changed.graph.preparedByLoadRunId, run2)
    assertEquals(step(changed, Steps.Report, "run").disposition, StepDisposition.EXECUTED)
  }

  test("step hashes cover the step version, dryRun and every part; a dry-run entry never matches") {
    val base = Loader.stepHash(Steps.NeptuneCsv, dryRun = true, "a", "b")
    assertEquals(Loader.stepHash(Steps.NeptuneCsv, dryRun = true, "a", "b"), base)
    assertNotEquals(Loader.stepHash(Steps.NeptuneCsv, dryRun = false, "a", "b"), base)
    assertNotEquals(Loader.stepHash(Steps.NeptuneCsv, dryRun = true, "a", "c"), base)
    assertNotEquals(Loader.stepHash(Steps.Archive, dryRun = true, "a", "b"), base)
    assertEquals(
      base,
      LoadText.contentHash(Steps.NeptuneCsv, StepRunner.StepVersion, "dryRun=true", "a", "b")
    )
    // every step of a real load carries such a hash: none equals its non-dry counterpart
    val (w, report) = reference
    val x = LoadBench.verify()
    assertEquals(
      step(report, Steps.Archive, "exchange").contentHash,
      Loader.stepHash(Steps.Archive, true, x.manifestSha256, x.sourceExportManifestSha256)
    )
    // a SUCCEEDED dry-run entry in the ledger does not satisfy the same step of a non-dry run
    val runner = StepRunner(
      w.bench.stores.runLedger,
      run2,
      Vector(Samples.converterRun, Samples.exportRun),
      "load-exchange-manifest-sha256:" + x.manifestSha256
    )
    var executed = 0
    def body() =
      executed += 1
      Right(StepResult())
    val live = Loader.stepHash(Steps.Archive, false, x.manifestSha256, x.sourceExportManifestSha256)
    val notSkipped = right(runner.run(Steps.Archive, "exchange", live, crossRunSkip = true)(body))
    assertEquals((executed, notSkipped.disposition), (1, StepDisposition.EXECUTED))
    // while the dry hash is skipped, which shows the lookup itself works
    val dry = step(report, Steps.MetricCache, "k_core")
    val skipped =
      right(runner.run(Steps.MetricCache, "k_core", dry.contentHash, crossRunSkip = true)(body))
    assertEquals(
      (executed, skipped.disposition),
      (1, StepDisposition.SKIPPED_UNCHANGED_EARLIER_RUN)
    )
  }

  // ---------------------------------------------------------------- failed steps and run ids (A4)

  test(
    "a run that ended COMPLETED_WITH_FAILED_STEPS is closed: same run id refused, a new one works"
  ) {
    val w = world()
    // a vector of another text hash under profile0's key makes the profile index fail softly
    val key = VectorKey.fromChunk(LoadFixture.profile0.chunkId)
    val uri = w.bench.key(S3Area.SEMANTIC_CONTEXT, run1, "texts/other.txt").s3Uri
    val foreign = Samples
      .vector(0)
      .copy(
        key = key,
        values = right(
          SyntheticVectors.embed(
            EmbeddingInput(LoadFixture.profile0.chunkId, "sha256:" + "1" * 64, "")
          )
        )
      )
    val meta = foreign.metadata.copy(
      textHash = "sha256:" + "1" * 64,
      embeddingModel = SyntheticVectors.spec.modelLabel,
      textS3Uri = uri
    )
    right(w.vectors.put(VectorIndexKind.RESEARCHER_PROFILE, Vector(foreign.copy(metadata = meta))))
    val first = right(w.bench.loader(run1).load(LoadBench.verify())).report
    assertEquals(first.outcome, LoadReport.CompletedWithFailedSteps)
    val before = (w.counts, w.snapshot, w.items.count(Tables.runLedger))
    val again = w.bench.loader(run1).load(LoadBench.verify())
    assert(
      again.left.exists(f =>
        f.kind == FailureKind.REFUSED && f.code == "RUN_ENDED_WITH_FAILED_STEPS" &&
          f.detail.contains("NEW run id")
      ),
      again.toString
    )
    assertEquals((w.counts, w.snapshot, w.items.count(Tables.runLedger)), before)
    // a new run id: what succeeded is skipped, the failed index runs again (and fails again here,
    // because the conflicting vector is still stored; nothing is overwritten)
    val next = right(w.bench.loader(run2).load(LoadBench.verify())).report
    assertEquals(
      step(next, Steps.NeptuneCsv, "bulk-load").disposition,
      StepDisposition.SKIPPED_UNCHANGED_EARLIER_RUN
    )
    val profiles = step(next, Steps.Vectors, "researcher-profile-v1")
    assertEquals((profiles.disposition, profiles.attempt), (StepDisposition.EXECUTED, 1))
    assertEquals(profiles.status, RunStepStatus.FAILED)
    assertEquals(
      step(next, Steps.Vectors, "collaboration-path-v1").disposition,
      StepDisposition.SKIPPED_UNCHANGED_EARLIER_RUN
    )
    assertEquals(next.outcome, LoadReport.CompletedWithFailedSteps)
  }

  test("configured loader settings give a complete request that points at the CSV prefix") {
    val w = world()
    val settings = BulkLoadSettings(
      Some(s"s3://${LoadBench.Bucket}/graph/"),
      Some("arn:aws:iam::000000000000:role/sample-loader"),
      Some("us-east-2")
    )
    right(
      w.bench
        .loader(change = _.copy(bulkLoad = settings, csvGzip = true, maxCsvFileBytes = 2048))
        .load(LoadBench.verify())
    )
    val m = right(
      Wire.decode[NeptuneBulkLoadManifest](
        new String(w.bench.bytes(S3Area.GRAPH, run1, Loader.BulkLoadManifestName), UTF_8).trim
      )
    )
    assertEquals(m.loaderRequestComplete, true)
    assertEquals(ujson.read(m.loaderRequestJson)("source").str, m.csvPrefixUri)
    assert(m.files.forall(f => f.gzip && f.key.endsWith(".csv.gz")))
    assert(m.files.count(_.label == "Researcher") > 1, "the size bound splits a label into files")
    val wrong = world()
    val r = wrong.bench
      .loader(change =
        _.copy(bulkLoad = settings.copy(sourcePrefix = Some("s3://elsewhere/graph/")))
      )
      .load(LoadBench.verify())
    assert(r.left.exists(_.code == "BULK_LOAD_PREFIX_MISMATCH"), r.toString)
    assertEquals(wrong.bench.keys(S3Area.GRAPH), Vector.empty)
  }

  // ---------------------------------------------------------------- metric cache

  test(
    "the metric cache holds every row unchanged; a non-CONVERGED row stays labelled, never accepted"
  ) {
    val (w, report) = reference
    val cache = w.bench.stores.metrics
    val converged = right(cache.get(Samples.exportRun, Samples.researcherIds(0), Samples.early)).get
    assertEquals(
      converged.rows.toSet,
      Samples.metricRows(Samples.researcherIds(0), Samples.early).toSet
    )
    assert(converged.acceptedCommunity.nonEmpty)
    val diagnostic =
      right(cache.get(Samples.exportRun, Samples.researcherIds(1), Samples.early)).get
    assertEquals(diagnostic.communityStatus, Some(CommunityStatus.CAP_REACHED))
    assertEquals(diagnostic.acceptedCommunity, None)
    assertEquals(diagnostic.acceptedBridge, None)
    assert(diagnostic.community.nonEmpty && diagnostic.bridge.nonEmpty, "stored, not dropped")
    assertEquals(w.items.count(Tables.researcherMetrics), 20)
    val members = step(report, Steps.MetricCache, "community_membership").counts
    assertEquals((members("rows"), members("written"), members("skippedUnchanged")), (4L, 4L, 0L))
    assertEquals(members("communityStatus.CONVERGED"), 3L)
    assertEquals(members("communityStatus.CAP_REACHED"), 1L)
    assertEquals(
      step(report, Steps.MetricCache, "bridge_measure").counts("communityStatus.CAP_REACHED"),
      1L
    )
    // the runtime stores are not loaded
    assertEquals(w.items.count(Tables.entityLinkCache), 0)
    assertEquals(w.items.count(Tables.querySessions), 0)
    assertEquals(w.items.count(Tables.evidence), 0)
  }

  // ---------------------------------------------------------------- texts and vectors

  private def stored(v: VectorStore, index: VectorIndexKind, s: SemanticSummary) =
    right(v.get(index, Vector(VectorKey.fromChunk(s.chunkId)))).headOption

  test("texts: one object per chunk whose bytes hash to textHash; the index lists them") {
    val (w, report) = reference
    LoadFixture.data.summaries.foreach { s =>
      val bytes = w.bench.bytes(
        S3Area.SEMANTIC_CONTEXT,
        run1,
        Loader.TextDirectory + VectorPrep.textName(s.chunkId)
      )
      assertEquals(s"sha256:${Hashing.sha256Hex(bytes)}", s.textHash)
      assertEquals(new String(bytes, UTF_8), s.text)
    }
    val index = new String(
      w.bench.bytes(S3Area.SEMANTIC_CONTEXT, run1, Loader.TextIndexName),
      UTF_8
    ).linesIterator.toVector
    assertEquals(index.size, LoadFixture.data.summaries.size)
    assertEquals(
      index.map(l => right(Wire.decode[SemanticTextRef](l)).chunkId),
      LoadFixture.data.summaries.map(_.chunkId.value).sorted
    )
    assertEquals(step(report, Steps.SemanticText, "semantic_summary").counts("texts"), 6L)
  }

  test(
    "synthetic vectors are written per index, labelled SYNTHETIC-TEST-ONLY, with real-field metadata"
  ) {
    val (w, report) = reference
    import VectorIndexKind.*
    assertEquals(
      VectorIndexKind.values.toVector.map(k => k -> w.vectors.count(k)),
      Vector(
        RESEARCHER_PROFILE -> 2,
        COLLABORATION_COMMUNITY -> 1,
        PAPER_ABSTRACT -> 1,
        COLLABORATION_PATH -> 1,
        TOPIC_INSTITUTION_SUMMARY -> 0
      )
    )
    val p0 = stored(w.vectors, RESEARCHER_PROFILE, LoadFixture.profile0).get
    assertEquals(p0.values.size, SyntheticVectors.Dimension)
    assert(p0.metadata.embeddingModel.contains("SYNTHETIC-TEST-ONLY"))
    assertEquals(p0.metadata.runId, run1)
    assertEquals(p0.metadata.researcherIds, Vector(Samples.researcherIds(0)))
    assertEquals(p0.metadata.windowKey, Some(Samples.early))
    assertEquals((p0.metadata.windowStartYear, p0.metadata.windowEndYear), (Some(2015), Some(2020)))
    assertEquals(
      p0.metadata.communityId,
      Some(Samples.communityId(Samples.early, Samples.researcherIds(0)))
    )
    assertEquals(p0.metadata.institutionIds, Vector(Samples.institutionId))
    assertEquals(p0.metadata.topicIds, Vector.empty)
    // the DATASET IDENTITY (the source export run), not the data scope and not the source version
    assertEquals(p0.metadata.sourceDataset, Samples.exportRun.value)
    assertEquals(p0.metadata.documentType, "researcher-profile")
    // researcher 1's community row is CAP_REACHED: no communityId is claimed for it
    val p1 = stored(w.vectors, RESEARCHER_PROFILE, LoadFixture.profile1).get
    assertEquals(p1.metadata.communityId, None)
    assertEquals(p1.metadata.institutionIds, Vector.empty)
    val work = stored(w.vectors, PAPER_ABSTRACT, LoadFixture.workSummary).get
    assertEquals((work.metadata.windowKey, work.metadata.researcherIds), (None, Vector.empty))
    assertEquals(work.metadata.institutionIds, Vector(Samples.institutionId))
    val community = stored(w.vectors, COLLABORATION_COMMUNITY, LoadFixture.communitySummary).get
    assertEquals(community.metadata.communityId, Some(LoadFixture.communityRow.communityId))
    val path = stored(w.vectors, COLLABORATION_PATH, LoadFixture.pathSummary).get
    assertEquals(path.metadata.researcherIds, LoadFixture.pathRow.researcherPath)
    assertEquals(stored(w.vectors, RESEARCHER_PROFILE, LoadFixture.componentSummary), None)
    val profiles = step(report, Steps.Vectors, "researcher-profile-v1").counts
    assertEquals((profiles("submitted"), profiles("written"), profiles("rejected")), (2L, 2L, 0L))
    assertEquals(report.vectors.embeddingStatus, "SYNTHETIC_TEST_ONLY")
    assertEquals(
      report.vectors.notIndexed.map(n => n.documentType -> n.rows),
      Vector(SummaryDocumentType.COMPONENT_PROFILE -> 1L)
    )
    assertEquals(report.vectors.counters("communityIdAbsentNotConverged"), 1L)
  }

  test("the text is never in metadata: it is only at textS3Uri, whose bytes hash to textHash") {
    val (w, _) = reference
    LoadFixture.data.summaries
      .filter(_.documentType != SummaryDocumentType.COMPONENT_PROFILE)
      .foreach { s =>
        val index = VectorIndexKind.indexOf(s.documentType).get
        val record = stored(w.vectors, index, s).get
        val json = ujson.write(scholarchain.core.json.ScholarJson.writeJs(record.metadata))
        assert(!json.contains(s.text) && !json.contains(s.text.take(24)), "no text in metadata")
        val key = right(ObjectKey.parseS3Uri(record.metadata.textS3Uri))
        val text = right(w.bench.objects.get(key, 100000)).get
        assertEquals(s"sha256:${Hashing.sha256Hex(text)}", record.metadata.textHash)
        assertEquals(new String(text, UTF_8), s.text)
      }
    val inputs =
      new String(w.bench.bytes(S3Area.SEMANTIC_CONTEXT, run1, Loader.VectorInputsName), UTF_8)
    assertEquals(inputs.linesIterator.size, 5)
    LoadFixture.data.summaries.foreach(s =>
      assert(!inputs.contains(s.text.take(24)), "no text in the inputs file")
    )
    assert(!inputs.contains("\"values\""), "the inputs file holds no vector values")
    inputs.linesIterator.foreach(l => assert(Wire.decode[VectorInputRecord](l).isRight, l.take(80)))
  }

  test(
    "NOT_EMBEDDED_PHASE_8: without a vector source no vector and no vectors ledger entry exist"
  ) {
    val w = world()
    val report = right(w.bench.loader(withVectors = false).load(LoadBench.verify())).report
    assertEquals(report.outcome, LoadReport.Completed)
    assertEquals(w.vectorCount, 0)
    assertEquals(w.bench.vectorWriter.batches.toVector, Vector.empty)
    assert(!report.steps.exists(_.step == Steps.Vectors))
    VectorIndexKind.values.foreach(k =>
      assertEquals(w.ledger(run1, Steps.Vectors, k.indexName), None)
    )
    assertEquals(report.vectors.embeddingStatus, "NOT_EMBEDDED_PHASE_8")
    assertEquals(report.vectors.embeddingModel, "NOT_EMBEDDED_PHASE_8:0")
    val input = step(report, Steps.VectorInput, "semantic_summary")
    assertEquals((input.counts("inputs"), input.counts("vectorsWritten")), (5L, 0L))
    assertEquals(
      report.vectors.indexes
        .map(i => i.indexName -> i.source)
        .toMap
        .apply("topic-institution-summary-v1"),
      "NO_SOURCE"
    )
    assertEquals(report.vectors.indexes.map(_.rows).sum, 5L)
    // the texts are still written, so Phase 8 can embed them
    assertEquals(w.bench.keys(S3Area.SEMANTIC_CONTEXT).count(_.contains("/texts/chunk-v1-")), 6)
    // a later load WITH vectors is a different vector input (other model label): it is not skipped
    val later = right(w.bench.loader(run2, withVectors = true).load(LoadBench.verify())).report
    assertEquals(
      step(later, Steps.VectorInput, "semantic_summary").disposition,
      StepDisposition.EXECUTED
    )
    assertEquals(
      step(later, Steps.SemanticText, "semantic_summary").disposition,
      StepDisposition.SKIPPED_UNCHANGED_EARLIER_RUN
    )
    assertEquals(w.vectorCount, 5)
    val record = stored(w.vectors, VectorIndexKind.RESEARCHER_PROFILE, LoadFixture.profile0).get
    assert(
      record.metadata.textS3Uri.contains(run1.value),
      "the texts of the earlier run are referenced"
    )
    assertEquals(record.metadata.runId, run2)
  }

  test("paper-abstract-v1 is switchable: off, WORK_SUMMARY rows are counted as not indexed") {
    val w = world()
    val report = right(
      w.bench.loader(change = _.copy(paperAbstractFromWorkSummary = false)).load(LoadBench.verify())
    ).report
    assertEquals(w.vectors.count(VectorIndexKind.PAPER_ABSTRACT), 0)
    assert(!report.steps.exists(_.loadKey == "paper-abstract-v1"))
    assertEquals(
      report.vectors.notIndexed
        .map(n => n.documentType -> n.rows)
        .toMap
        .apply(SummaryDocumentType.WORK_SUMMARY),
      1L
    )
    assertEquals(
      report.vectors.indexes
        .find(_.index == VectorIndexKind.PAPER_ABSTRACT)
        .map(i => (i.source, i.rows)),
      Some(("DISABLED_BY_FLAG", 0L))
    )
    assertEquals(report.vectors.paperAbstractFromWorkSummary, false)
  }

  test(
    "paper-abstract-v1 holds generated work summaries ONLY with explicit WORK_SUMMARY metadata"
  ) {
    val (w, report) = reference
    val inputs =
      new String(
        w.bench.bytes(S3Area.SEMANTIC_CONTEXT, run1, Loader.VectorInputsName),
        UTF_8
      ).linesIterator
        .map(l => right(Wire.decode[VectorInputRecord](l)))
        .toVector
    val abstracts = inputs.filter(_.index == VectorIndexKind.PAPER_ABSTRACT)
    assertEquals(abstracts.size, 1)
    // every input of the index says what it is in its own (filterable) metadata
    abstracts.foreach(i => assertEquals(i.metadata.documentType, "work-summary"))
    val vector = stored(w.vectors, VectorIndexKind.PAPER_ABSTRACT, LoadFixture.workSummary).get
    assertEquals(vector.metadata.documentType, SummaryDocumentType.WORK_SUMMARY.token)
    // the manifest names the source of the index; report and limitations say NOT abstracts
    assertEquals(
      report.vectors.indexes.find(_.indexName == "paper-abstract-v1").map(_.source),
      Some("WORK_SUMMARY")
    )
    val manifest = right(
      Wire.decode[VectorInputManifest](
        new String(
          w.bench.bytes(S3Area.SEMANTIC_CONTEXT, run1, Loader.VectorInputManifestName),
          UTF_8
        ).trim
      )
    )
    assert(
      manifest.limitations.exists(l =>
        l.contains("paper-abstract-v1") && l.contains("NOT abstracts")
      )
    )
    assert(LoadReport.text(report).contains("they are NOT abstracts (the export has none)"))
    // no other document type can reach the index
    assert(
      inputs
        .filter(_.metadata.documentType != "work-summary")
        .forall(_.index != VectorIndexKind.PAPER_ABSTRACT)
    )
  }

  test("dataset identity, source version and data scope are three separate facts of every input") {
    val (w, report) = reference
    val inputs =
      new String(
        w.bench.bytes(S3Area.SEMANTIC_CONTEXT, run1, Loader.VectorInputsName),
        UTF_8
      ).linesIterator
        .map(l => right(Wire.decode[VectorInputRecord](l)))
        .toVector
    assertEquals(inputs.size, 5)
    inputs.foreach { i =>
      val facts = i.facts.get
      // the identity is the source export run: the row's provenance.runId, verified by the exchange
      assertEquals(facts.datasetIdentity, Samples.exportRun.value)
      assertEquals(facts.sourceVersion, "fixture-v1")
      assertEquals(facts.dataScope, DataScope.SYNTHETIC_FIXTURE)
      // each fact has its own metadata field; the identity is neither of the other two
      assertEquals(i.metadata.sourceDataset, facts.datasetIdentity)
      assertEquals(i.metadata.sourceVersion, facts.sourceVersion)
      assertEquals(i.metadata.dataScope, facts.dataScope)
      assert(i.metadata.sourceDataset != facts.dataScope.toString)
      assert(i.metadata.sourceDataset != facts.sourceVersion)
      // still inside the CLASSIC 2 KB filterable budget
      assert(
        scholarchain.core.port.VectorMetadata.filterableBytes(i.metadata) <=
          scholarchain.core.port.VectorMetadata.MaxFilterableBytes
      )
    }
    val facts = report.vectors.sourceFacts.get
    assertEquals(facts.datasetIdentity, Samples.exportRun.value)
    assertEquals(facts.sourceVersions, Map("fixture-v1" -> 5L))
    assertEquals(facts.dataScopes, Map("SYNTHETIC_FIXTURE" -> 5L))
    assert(facts.datasetIdentityBasis.contains("provenance.runId of every summary row"))
    // the fixture rows carry no source-system snapshot, so none is claimed
    assertEquals(facts.sourceSnapshots, Vector.empty)
    // the filter API filters by the same fact the metadata holds
    val query = SyntheticVectors
      .embed(EmbeddingInput(LoadFixture.profile0.chunkId, LoadFixture.profile0.textHash, ""))
      .toOption
      .get
    import scholarchain.storage.vectors.VectorFilters
    def found(filter: scholarchain.core.port.VectorFilter) =
      right(w.vectors.query(VectorIndexKind.RESEARCHER_PROFILE, query, 10, Some(filter))).items.size
    def hits(dataset: String) = found(VectorFilters.source(dataset))
    assertEquals(hits(Samples.exportRun.value), 2)
    assertEquals(hits("SYNTHETIC_FIXTURE"), 0)
    // the other two facts are filterable under their own keys
    assertEquals(found(VectorFilters.sourceVersion("fixture-v1")), 2)
    assertEquals(found(VectorFilters.sourceVersion("another-version")), 0)
    assertEquals(found(VectorFilters.dataScope(DataScope.SYNTHETIC_FIXTURE)), 2)
    assertEquals(found(VectorFilters.dataScope(DataScope.REAL_SAMPLE)), 0)
    // the core record refuses a data scope name as a dataset identity
    assert(
      scholarchain.core.port.VectorMetadata
        .validate(inputs.head.metadata.copy(sourceDataset = "REAL_SAMPLE"), "m")
        .nonEmpty
    )
    assert(
      LoadReport
        .text(report)
        .contains(s"dataset identity (metadata sourceDataset) ${Samples.exportRun.value}")
    )
  }

  test(
    "a summary row of another export run is rejected, and source snapshots are reported per table"
  ) {
    val foreign =
      LoadFixture.profile1.copy(provenance = Samples.spark.copy(runId = Samples.otherRun))
    val snapshotWork = Samples
      .works(0)
      .copy(provenance =
        Samples.spark.copy(
          sourceType = scholarchain.core.enums.SourceType.DBLP,
          sourceRecordId = Some(
            right(
              scholarchain.core.id.SourceRecordId
                .of(scholarchain.core.enums.SourceType.DBLP, "conf/fixture/W0")
            )
          ),
          snapshot = Some("dblp-xml-fixture-1")
        )
      )
    val data = LoadFixture.data.copy(
      summaries =
        LoadFixture.data.summaries.map(s => if s == LoadFixture.profile1 then foreign else s),
      works = snapshotWork +: LoadFixture.data.works.tail
    )
    val rows = RawRows(
      data,
      Map(
        ExchangeTables.Summaries.name -> data.summaries.map(s => "raw" -> (s: Any)),
        ExchangeTables.Works.name -> data.works.map(x => "raw" -> (x: Any))
      )
    )
    val plan = right(
      VectorPrep.plan(
        rows,
        run1,
        Samples.exportRun,
        "model:1",
        paperAbstractFromWorkSummary = true,
        chunk => Right(s"s3://sample-load/semantic-context/${VectorPrep.textName(chunk)}")
      )
    )
    assertEquals(plan.rejected.map(_.reasonCode), Vector(VectorPrep.RowNotOfSourceExport))
    assertEquals(plan.rejected.head.key, VectorKey.fromChunk(foreign.chunkId))
    assert(plan.inputs.forall(_.facts.datasetIdentity == Samples.exportRun.value))
    assertEquals(
      plan.sourceFacts.sourceSnapshots,
      Vector(SourceSnapshotCount("work_node", "DBLP", "dblp-xml-fixture-1", 1L))
    )
  }

  private def withSummaries(
      change: Vector[SemanticSummary] => Vector[SemanticSummary]
  ): VerifiedExchange =
    LoadBench.verify(
      LoadFixture.build(
        LoadFixture.data.copy(summaries = change(LoadFixture.data.summaries)).tables
      )
    )

  private def rejectedLines(w: World, part: String): Vector[RejectedVectorRecord] =
    w.bench.keys(S3Area.REPORTS).filter(_.contains(s"/rejected/$part")).flatMap { k =>
      right(
        RejectedVectorRecord.decodeLines(
          right(w.bench.objects.get(right(ObjectKey.of(LoadBench.Bucket, k)), 1 << 20)).get
        )
      )
    }

  test(
    "duplicate keys in the input: the first is written, the later one is rejected and recorded"
  ) {
    val w = world()
    val report = right(w.bench.loader().load(withSummaries(s => s :+ LoadFixture.profile0))).report
    assertEquals(report.outcome, LoadReport.CompletedWithFailedSteps)
    val profiles = step(report, Steps.Vectors, "researcher-profile-v1")
    assertEquals(profiles.status, RunStepStatus.FAILED)
    assertEquals(
      (profiles.counts("written"), profiles.counts("rejected"), profiles.counts("duplicateInputs")),
      (2L, 1L, 1L)
    )
    assertEquals(profiles.failures, Vector("VECTORS_REJECTED: DUPLICATE_KEY_IN_INPUT=1"))
    assertEquals(
      w.ledger(run1, Steps.Vectors, "researcher-profile-v1").get.failures,
      profiles.failures
    )
    val lines = rejectedLines(w, "vectors-researcher-profile-v1")
    assertEquals(
      lines.map(r => (r.reasonCode, r.key, r.index, r.loadRunId, r.sourceExportRunId, r.textHash)),
      Vector(
        (
          "DUPLICATE_KEY_IN_INPUT",
          VectorKey.fromChunk(LoadFixture.profile0.chunkId),
          VectorIndexKind.RESEARCHER_PROFILE,
          run1,
          Samples.exportRun,
          Some(LoadFixture.profile0.textHash)
        )
      )
    )
    assertEquals(w.vectors.count(VectorIndexKind.RESEARCHER_PROFILE), 2)
    // the other indexes and the report still ran
    assertEquals(
      step(report, Steps.Vectors, "collaboration-path-v1").status,
      RunStepStatus.SUCCEEDED
    )
    assertEquals(step(report, Steps.Report, "run").status, RunStepStatus.SUCCEEDED)
    assertEquals(report.failedSteps.map(_.loadKey), Vector("researcher-profile-v1"))
  }

  test(
    "rows whose metadata cannot be built are rejected and recorded, never written or dropped silently"
  ) {
    val w = world()
    val unknownWindow = LoadFixture.summary(
      Samples.ref(Samples.researcherIds(2).value),
      SummaryDocumentType.RESEARCHER_PROFILE,
      Some(Samples.window(1990, 1999)),
      "Profile in a window that has no definition row."
    )
    val notResearcher = LoadFixture.summary(
      Samples.ref(Samples.workIds(2).value),
      SummaryDocumentType.RESEARCHER_PROFILE,
      Some(Samples.early),
      "A profile whose subject is a work."
    )
    val noPath = LoadFixture.summary(
      Samples.ref("path:v1:" + "0" * 64),
      SummaryDocumentType.PATH_EXPLANATION,
      Some(Samples.early),
      "An explanation of a path that is not exported."
    )
    val report = right(
      w.bench.loader().load(withSummaries(_ ++ Vector(unknownWindow, notResearcher, noPath)))
    ).report
    assertEquals(report.outcome, LoadReport.CompletedWithFailedSteps)
    val input = step(report, Steps.VectorInput, "semantic_summary")
    assertEquals(input.status, RunStepStatus.FAILED)
    assertEquals((input.counts("inputs"), input.counts("rejectedInputs")), (5L, 3L))
    assertEquals(
      input.failures,
      Vector(
        "INPUTS_REJECTED: PATH_NOT_EXPORTED=1, SUBJECT_NOT_A_RESEARCHER=1, WINDOW_NOT_DEFINED=1"
      )
    )
    assertEquals(
      rejectedLines(w, "vector-inputs").map(_.reasonCode).sorted,
      Vector("PATH_NOT_EXPORTED", "SUBJECT_NOT_A_RESEARCHER", "WINDOW_NOT_DEFINED")
    )
    assertEquals(report.vectors.rejectedInputs, 3L)
    assertEquals(w.vectorCount, 5, "the valid rows are still written")
    Vector(unknownWindow, notResearcher).foreach(s =>
      assertEquals(stored(w.vectors, VectorIndexKind.RESEARCHER_PROFILE, s), None)
    )
    // their texts exist all the same
    assertEquals(w.bench.keys(S3Area.SEMANTIC_CONTEXT).count(_.contains("/texts/chunk-v1-")), 9)
  }

  test(
    "a vector the store refuses (same key, other text hash) is rejected, recorded, not overwritten"
  ) {
    val w = world()
    val x = LoadBench.verify()
    // an earlier writer stored another text under profile0's key
    val key = VectorKey.fromChunk(LoadFixture.profile0.chunkId)
    val uri = w.bench.key(S3Area.SEMANTIC_CONTEXT, run1, "texts/other.txt").s3Uri
    val foreign = Samples
      .vector(0)
      .copy(
        key = key,
        values = right(
          SyntheticVectors
            .embed(EmbeddingInput(LoadFixture.profile0.chunkId, "sha256:" + "1" * 64, ""))
        )
      )
    val meta = foreign.metadata.copy(
      textHash = "sha256:" + "1" * 64,
      embeddingModel = SyntheticVectors.spec.modelLabel,
      textS3Uri = uri
    )
    assertEquals(
      right(
        w.vectors.put(VectorIndexKind.RESEARCHER_PROFILE, Vector(foreign.copy(metadata = meta)))
      ).written,
      1
    )
    val report = right(w.bench.loader().load(x)).report
    val profiles = step(report, Steps.Vectors, "researcher-profile-v1")
    assertEquals(
      (profiles.status, profiles.counts("written"), profiles.counts("rejected")),
      (RunStepStatus.FAILED, 1L, 1L)
    )
    assertEquals(profiles.failures, Vector("VECTORS_REJECTED: KEY_CONFLICT=1"))
    assertEquals(
      stored(
        w.vectors,
        VectorIndexKind.RESEARCHER_PROFILE,
        LoadFixture.profile0
      ).get.metadata.textHash,
      "sha256:" + "1" * 64
    )
    assertEquals(
      rejectedLines(w, "vectors-researcher-profile-v1").map(_.reasonCode),
      Vector("KEY_CONFLICT")
    )
  }

  test("batching and retry: port-sized batches; a throttled batch is retried and counted") {
    val many = (1 to 1100).toVector.map { i =>
      LoadFixture.summary(
        Samples.ref(s"dblp:conf/batch/P$i"),
        SummaryDocumentType.WORK_SUMMARY,
        None,
        s"Synthetic generated summary number $i."
      )
    }
    val w = world()
    w.bench.vectorWriter.failNext = 2
    val ticker = FakeTicker()
    val sleeper = RecordingSleeper(ticker)
    val retry = Retry(RetryPolicy.Default, ticker, sleeper, Jitter.none)
    val report = right(w.bench.loader(retry = retry).load(withSummaries(_ ++ many))).report
    assertEquals(report.outcome, LoadReport.Completed)
    // the two failures hit the first index (researcher profiles); the abstracts go in three batches
    assertEquals(w.bench.vectorWriter.batches.toVector, Vector(2, 1, 500, 500, 101, 1))
    assertEquals(step(report, Steps.Vectors, "researcher-profile-v1").retries, 2)
    assertEquals(w.ledger(run1, Steps.Vectors, "researcher-profile-v1").get.retries, 2)
    assertEquals(sleeper.delays.size, 2, "no real sleep: the injected sleeper recorded the waits")
    val abstracts = step(report, Steps.Vectors, "paper-abstract-v1").counts
    assertEquals(
      (abstracts("submitted"), abstracts("written"), abstracts("batches")),
      (1101L, 1101L, 3L)
    )
    assertEquals(w.vectors.count(VectorIndexKind.PAPER_ABSTRACT), 1101)
  }

  test("a retry budget that runs out fails the vectors step; a resumed run re-puts idempotently") {
    val w = world()
    w.bench.vectorWriter.failNext = 1
    val failed = w.bench.loader().load(LoadBench.verify())
    assert(failed.left.exists(_.code == "THROTTLED"), failed.toString)
    val report = right(w.bench.loader().load(LoadBench.verify())).report
    assertEquals(report.outcome, LoadReport.Completed)
    assertEquals(w.vectorCount, 5)
    // every vector again under the same run: all skipped as unchanged by the port's decision
    val again = right(
      w.vectors.put(
        VectorIndexKind.RESEARCHER_PROFILE,
        Vector(stored(w.vectors, VectorIndexKind.RESEARCHER_PROFILE, LoadFixture.profile0).get)
      )
    )
    assertEquals((again.written, again.skippedUnchanged), (0, 1))
  }

  test("synthetic vectors are deterministic unit vectors of the text hash and say what they are") {
    val input = EmbeddingInput(
      LoadFixture.profile0.chunkId,
      LoadFixture.profile0.textHash,
      LoadFixture.profile0.text
    )
    val v = right(SyntheticVectors.embed(input))
    assertEquals(v, right(SyntheticVectors.embed(input.copy(text = "the text is not an input"))))
    assertNotEquals(
      v,
      right(SyntheticVectors.embed(input.copy(textHash = LoadFixture.profile1.textHash)))
    )
    assertEquals(v.size, 8)
    assertEqualsDouble(math.sqrt(v.map(x => x.toDouble * x).sum), 1.0, 1e-5)
    assert(SyntheticVectors.spec.modelId.contains("SYNTHETIC-TEST-ONLY"))
    assert(SyntheticVectors.spec.modelLabel.contains("SYNTHETIC-TEST-ONLY"))
  }
