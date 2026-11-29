package scholarchain.storage.live

import java.nio.file.{Files, Paths}

import scholarchain.core.aws.Clock
import scholarchain.core.config.ConfigSection
import scholarchain.core.enums.RunStepStatus
import scholarchain.core.id.RunId
import scholarchain.storage.StorageFactory
import scholarchain.storage.aws.{Retry, Sleeper, Ticker}
import scholarchain.storage.dynamo.DynamoClient
import scholarchain.storage.load.*
import scholarchain.storage.neptune.{BulkLoadSettings, OpenCypherClient}
import scholarchain.storage.s3.{S3Area, S3Endpoints}
import scholarchain.storage.testkit.TestKit.right

/** (b) THE END-TO-END LOAD OF A REAL EXCHANGE THROUGH THE LIVE PATH (tier `j5load`). NEVER RUN.
  * Skipped unless enabled. It is NOT one of the adapter-fixture suites (`S3LiveIT`, `DynamoLiveIT`,
  * `VectorsLiveIT`, `NeptuneLiveIT`): those write a handful of labelled synthetic fixtures per
  * store; THIS one loads a whole verified load-exchange artifact (for Phase 7: the J5 export, a
  * scratch candidate of data scope REAL_SAMPLE) into S3, DynamoDB and Neptune through `Loader` with
  * a live part, including the Neptune bulk-load submission. It is the only place that composes a
  * live load in a TEST; the command line does the same behind its own gates (`RunLoad --live`).
  *
  * GATE: everything of [[LiveKit.skipReason]] for tier `j5load` (`scholarchain.storage.live`,
  * `scholarchain.storage.live.j5load`, `scholarchain.storage.live.config`) AND all of these (prefix
  * `scholarchain.storage.live.j5load.`):
  *   - `exchangeDir`, `sourceManifest`, `manifestSha256`: the artifact (verified before any write);
  *   - `codeRevision` (40-hex git SHA) and `treeState` (`clean` | `dirty`): the code identity;
  *   - `confirmEndpoint`: must EQUAL the configured `scholarchain.neptune.endpoint`: the human
  *     names the cluster that will receive the graph;
  *   - optional `loadRunId` (to continue an earlier run's journal under a NEW run id, give none),
  *     `adoptLoadId`, `confirmNoLoaderJobStarted=true`, `resubmit=true` (the resume decisions of
  *     `BulkLoadResume`; at most one).
  * The configuration must have `storage.layout`, `dynamoTables`, `neptune.iamAuth = true`,
  * `neptune.loaderRoleArn` and `neptune.bulkLoadS3Prefix` (= the graph area).
  *
  * WHAT IT WRITES (for the J5 export; every figure here is from a local dry run, dirty tree at
  * 75fccfd, to be re-cited after adoption; none is an AWS observation):
  *   - S3, create-only, under `<area prefix>runs/<loadRunId>/`: the archived exchange (curated),
  *     the bulk-load CSV and its manifest (graph), about 18,000 text objects and the vector inputs
  *     (semantic-context), the run manifest and the report (reports); and the submission journal
  *     under `<graph prefix>runs/<graphRunId>/neptune/submission/` (the graph CONTENT id);
  *   - DynamoDB: the run ledger and artifact registry items of `<loadRunId>` and about 73,500
  *     researcher-metric items keyed by the SOURCE EXPORT run (`<exportRunId>|<researcherId>`);
  *   - Neptune: ONE loader job over the CSV prefix: the whole graph (about 72,600 vertices and
  *     126,400 edges for J5). The loader submits only when the cluster's `GraphRun` pointer read
  *     returns no row; that is all "empty" means (a cluster with data but no pointer, or a read
  *     template that silently matched nothing, would read as empty). PRECONDITION: `NeptuneLiveIT`
  *     has passed on a scratch cluster and the human names an empty cluster (`confirmEndpoint`);
  *   - S3 Vectors: NOTHING. No embedding exists; the vector stage is recorded as not embedded.
  *
  * BOUNDS: at most [[MaxRequests]] requests and [[DeadlineMs]] of transport time (every later
  * request is refused), a load time bound of the same length, at most [[MaxPolls]] status polls
  * [[PollIntervalMs]] apart, the exchange bounds of `LoadBounds.Default` with `maxRowsPerTable` =
  * [[MaxRowsPerTable]]. An exchange beyond the bounds is refused before any write. The loader is
  * sequential; how long a real load takes is UNKNOWN (never run).
  *
  * CLEANUP: NOTHING IS DELETED (the loader policy has no delete). The suite prints `LIVE-WROTE`
  * lines with the run-scoped S3 prefixes, the DynamoDB partition keys and the loader job; removing
  * them is a human action BY THOSE PREFIXES AND IDS. The graph cannot be removed by key: an emptied
  * cluster means resetting or destroying it (human, Terraform).
  */
class J5LiveLoadIT extends munit.FunSuite:
  private val MaxRequests = 400000
  private val DeadlineMs = 4L * 60 * 60 * 1000
  private val MaxPolls = 360
  private val PollIntervalMs = 10000L
  private val MaxRowsPerTable = 100000L

  override def munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(DeadlineMs + 10 * 60 * 1000, "ms")

  private val Prefix = "scholarchain.storage.live.j5load."
  private def property(name: String): Option[String] =
    Option(System.getProperty(Prefix + name)).map(_.trim).filter(_.nonEmpty)
  private val Needed =
    Vector(
      "exchangeDir",
      "sourceManifest",
      "manifestSha256",
      "codeRevision",
      "treeState",
      "confirmEndpoint"
    )

  private def gate(): Unit =
    val skip = LiveKit
      .skipReason("j5load")
      .orElse(
        Needed
          .filter(property(_).isEmpty)
          .headOption
          .map(n => s"SKIPPED: set -D$Prefix$n (see J5LiveLoadIT and LIVE-INTEGRATION.md)")
      )
    assume(skip.isEmpty, skip.getOrElse(""))

  test("LIVE j5load: one verified exchange through the live path, bulk load included") {
    gate()
    val cfg = LiveKit.config(
      Set(
        ConfigSection.S3_LAYOUT,
        ConfigSection.DYNAMO_TABLES,
        ConfigSection.NEPTUNE_RUNTIME,
        ConfigSection.NEPTUNE_BULK_LOAD
      )
    )
    // the remaining gates: all checked before the artifact is read and before any request
    assertEquals(
      property("confirmEndpoint"),
      Some(cfg.neptune.endpoint),
      "confirmEndpoint must name the configured Neptune endpoint"
    )
    assert(cfg.neptune.iamAuth.contains(true), "neptune.iamAuth must be true")
    val neptuneHost = LiveKit.neptuneHost(cfg.neptune.endpoint).fold(m => fail(m), identity)
    val settings = right(BulkLoadSettings.fromConfig(cfg))
    val layout = right(StorageFactory.layout(cfg))
    val endpoint = right(OpenCypherClient.endpointFor(cfg.neptune.endpoint, cfg.neptune.port))
    val resume = (
      property("adoptLoadId"),
      property("confirmNoLoaderJobStarted").contains("true"),
      property("resubmit").contains("true")
    ) match
      case (None, false, false)     => BulkLoadResume.Automatic
      case (Some(id), false, false) => BulkLoadResume.Adopt(id)
      case (None, true, false)      => BulkLoadResume.ConfirmNoJobStarted
      case (None, false, true)      => BulkLoadResume.Resubmit
      case _                        => fail("at most one resume option may be given")
    val loadRunId = property("loadRunId").fold(RunId.fresh())(s => right(RunId.parse(s)))

    // verification reads local files only; nothing is sent before it has passed
    val bounds =
      LoadBounds.Default.copy(maxRowsPerTable = MaxRowsPerTable, maxDurationMs = DeadlineMs)
    val sourcePath = Paths.get(property("sourceManifest").get).toAbsolutePath.normalize()
    val exchange = right(
      ExchangeReader.verify(
        LocalExchangeSource(Paths.get(property("exchangeDir").get)),
        Files.readAllBytes(sourcePath),
        property("manifestSha256").get,
        bounds,
        Ticker.system
      )
    )

    val region = cfg.application.region
    val buckets = S3Area.values.toVector.map(layout.location(_).bucket).distinct
    val hosts = buckets.map(b => S3Endpoints(region).bucketUri(b, "list-type=2").getHost).toSet ++
      Set(DynamoClient.endpointFor(region).getHost, neptuneHost)
    val (rt, transport) = LiveKit.runtime(hosts, MaxRequests, DeadlineMs, 32 * 1024 * 1024)
    val creds = LiveKit.credentials()
    val objects = right(StorageFactory.objectStore(cfg, creds, rt))
    val stores = right(StorageFactory.stateStores(cfg, creds, rt))
    val bulk = right(StorageFactory.bulkLoader(cfg, creds, rt))
    val graph = right(StorageFactory.graph(cfg, creds, rt, expansionBudget = 1))
    val cluster = s"${endpoint.getHost}:${endpoint.getPort}"
    val tables = cfg.dynamoTables.get

    // recorded BEFORE anything is attempted (an entry may name something that was not created)
    val written = LiveKit.Written("J5LiveLoadIT")
    S3Area.values.foreach { area =>
      val location = layout.location(area)
      written.add("s3-prefix", s"s3://${location.bucket}/${layout.runPrefix(area, loadRunId)}")
    }
    // the submission journal is keyed by the graph CONTENT id, not by the load run
    val graphContentId = scholarchain.storage.neptune.NeptuneGraphModel
      .graphContentRunId(exchange.sourceExportRunId, exchange.manifestSha256)
    written.add(
      "s3-prefix",
      s"s3://${layout.location(S3Area.GRAPH).bucket}/" +
        s"${layout.runPrefix(S3Area.GRAPH, graphContentId)}neptune/submission/"
    )
    written.add("dynamodb-partition", s"${tables.runLedger} pk=${loadRunId.value}")
    written.add("dynamodb-partition", s"${tables.artifactRegistry} pk=${loadRunId.value}")
    written.add(
      "dynamodb-partitions",
      s"${tables.researcherMetrics} pk begins with ${exchange.sourceExportRunId.value}|"
    )
    written.add(
      "neptune-graph",
      s"cluster $cluster: one bulk load of the exchange's graph (no delete)"
    )

    val targets = LoadTargets(
      objects,
      layout,
      stores.runLedger,
      stores.artifacts,
      stores.metrics,
      None, // no vector target: nothing is embedded, nothing synthetic reaches a real index
      s"LIVE (dryRun=false) region $region: S3 ${buckets.mkString(",")}; DynamoDB " +
        s"${tables.runLedger},${tables.artifactRegistry},${tables.researcherMetrics}; Neptune " +
        s"bulk loader $cluster (IAM auth); S3 Vectors NOT WRITTEN (not embedded)"
    )
    val options = LoadOptions(
      loadRunId = loadRunId,
      codeRevision = property("codeRevision").get,
      treeState = property("treeState").get,
      dryRun = false,
      sourceExportManifestUri = sourcePath.toUri.toString,
      bulkLoad = settings,
      live = Some(
        LiveLoad(
          bulk,
          () => graph.graphRun(),
          cluster,
          Sleeper.thread,
          java.util.UUID.randomUUID().toString,
          BulkLoadPolling(MaxPolls, PollIntervalMs),
          resume
        )
      )
    )
    val result =
      try Loader(targets, options, Clock.system, Ticker.system, Retry.none).load(exchange)
      finally
        written.print()
        println(s"LIVE-WROTE J5LiveLoadIT: ${transport.requests} requests sent (cap $MaxRequests)")
    val report = right(result).report
    LoadReport.text(report).linesIterator.foreach(l => println(s"LIVE-REPORT J5LiveLoadIT: $l"))
    report.bulkLoad.foreach { b =>
      println(
        s"LIVE-OBSERVED J5LiveLoadIT bulk load: state ${b.state} job ${b.loadId.getOrElse("-")}"
      )
    }
    assertEquals(report.dryRun, false)
    assertEquals(report.vectors.embeddingStatus, VectorInputManifest.NotEmbedded)
    assertEquals(report.outcome, LoadReport.Completed, report.failedSteps.toString)
    assert(report.steps.forall(_.done), report.steps.filterNot(_.done).toString)
    assertEquals(report.bulkLoad.map(_.state), Some("LOADED"))
    assert(
      report.steps.exists(s =>
        s.step == Loader.Steps.NeptuneSubmit && s.status == RunStepStatus.SUCCEEDED
      )
    )
    // the cluster serves the graph of this exchange
    assertEquals(right(graph.graphRun()).graphRunId, report.graph.graphRunId)
    assert(transport.requests <= MaxRequests, s"${transport.requests} requests")
  }
