package scholarchain.storage.live

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.config.ConfigSection
import scholarchain.core.id.RunId
import scholarchain.core.port.{PortError, PutMode, WriteOutcome}
import scholarchain.storage.StorageFactory
import scholarchain.storage.aws.Sleeper
import scholarchain.storage.neptune.{
  BulkLoadSettings,
  BulkLoadState,
  CypherTemplates,
  GremlinCsv,
  LoaderRequest
}
import scholarchain.storage.s3.{S3Area, S3Endpoints}
import scholarchain.storage.testkit.TestKit.right

/** LIVE Neptune integration (tier `neptune`) AND THE FIRST-DEPLOYMENT SMOKE CHECK of the read side.
  * NEVER RUN so far; skipped unless enabled (see [[LiveKit]]). It must run from inside the
  * cluster's VPC (the endpoint is not public).
  *
  * WHAT IT DOES: uploads TWO small CSV files ([[NeptuneSmoke]]: one for all vertices, one for all
  * edges; at most 200 vertices and 400 edges, generated from the synthetic test fixture) to a
  * run-scoped prefix of the `graph/` area, starts ONE bulk load through `NeptuneBulkLoadClient`,
  * polls its status until a deadline, then runs ALL 18 read templates through the graph adapter and
  * compares every answer with the fixture rows. openCypher templates UNVERIFIED against Neptune
  * until this has passed. The files hold a backslash and `;` in String values, whose handling by
  * the loader is unverified: the smoke check reads those values back.
  *
  * PRECONDITION, CHECKED BEFORE EVERY WRITE (`onTestCluster`): the configured host is a Neptune
  * service host, and the cluster's served graph pointer says the cluster is EMPTY or serves only
  * this suite's own fixture graph. A cluster that serves another graph, or whose pointer cannot be
  * read, is REFUSED: the test fails before any upload and before any loader call. The check reads
  * the `GraphRun` pointer only; a cluster holding other data WITHOUT a `GraphRun` vertex looks
  * empty to it, so pointing the suite at the right cluster stays a human responsibility. The
  * fixture's element IDs are fixed, so a second run re-loads the same IDs; what the loader does
  * then is undocumented, and this suite PRINTS the load status it saw.
  *
  * BOUNDS: 2 objects of at most 512 KiB together, ONE loader job (a second one only if the
  * "read-only" principal is mis-scoped; that is reported as UNEXPECTED and fails the test), at most
  * 60 status polls, at most 400 requests, the transport deadline of [[LiveKit.SuiteDeadlineMs]].
  * NOTHING IS DELETED: the suite prints the keys and the load id; the fixture graph stays in the
  * cluster.
  */
class NeptuneLiveIT extends munit.FunSuite:
  override def munitTimeout: scala.concurrent.duration.Duration = LiveKit.SuiteTimeout

  private val MaxVertices = 200
  private val MaxEdges = 400
  private val MaxCsvBytes = 512 * 1024
  private val MaxPolls = 60
  private val MaxRequests = 400

  private def gate(): Unit =
    val skip = LiveKit.skipReason("neptune")
    assume(skip.isEmpty, skip.getOrElse(""))

  private lazy val cfg = LiveKit.config(
    Set(ConfigSection.NEPTUNE_RUNTIME, ConfigSection.NEPTUNE_BULK_LOAD, ConfigSection.S3_LAYOUT)
  )
  private lazy val layout = right(StorageFactory.layout(cfg))
  private lazy val run: RunId = RunId.fresh()
  private lazy val written = LiveKit.Written("NeptuneLiveIT")

  /** The two hosts of this suite. The configured Neptune endpoint must be a Neptune service host
    * name (`*.neptune.amazonaws.com`); anything else fails here, BEFORE the transport exists.
    */
  private lazy val hosts: Set[String] =
    val neptune = LiveKit.neptuneHost(cfg.neptune.endpoint).fold(m => fail(m), identity)
    val location = layout.location(S3Area.GRAPH)
    Set(
      S3Endpoints(cfg.application.region).bucketUri(location.bucket, "list-type=2").getHost,
      neptune
    )
  private lazy val (runtime, transport) = LiveKit.runtime(hosts, MaxRequests)
  private lazy val creds = LiveKit.credentials()
  private lazy val objects = right(StorageFactory.objectStore(cfg, creds, runtime))
  private lazy val loader = right(StorageFactory.bulkLoader(cfg, creds, runtime))
  private lazy val graph = right(StorageFactory.graph(cfg, creds, runtime, expansionBudget = 2000))

  private val Directory = "live-it/neptune/csv/"
  private lazy val loadPath = s"runs/${run.value}/$Directory"
  private var loadId: Option[String] = None

  /** THE PRECONDITION OF EVERY WRITE of this suite. The cluster's served graph pointer is read
    * first, and `write` runs only when the cluster is empty or serves this suite's own fixture
    * graph ([[LiveKit.clusterAcceptsFixture]]). On anything else the test FAILS here, before any
    * upload and before any loader call: a load into a cluster that serves another graph cannot be
    * undone by this suite (its principal has no delete).
    */
  private def onTestCluster[A](write: => A): A =
    LiveKit
      .guarded(() => graph.graphRun(), NeptuneSmoke.validation.info)(write)
      .fold(m => fail(m), identity)

  override def afterAll(): Unit =
    if LiveKit.skipReason("neptune").isEmpty then
      written.print()
      // the transport does not exist when the configuration or the host check failed
      val sent = scala.util.Try(transport.requests).toOption
      println(s"LIVE-WROTE NeptuneLiveIT: ${sent.getOrElse(0)} requests (cap $MaxRequests)")

  test("LIVE neptune: the fixture files are inside the bounds") {
    gate()
    assert(NeptuneSmoke.vertices.size <= MaxVertices, s"${NeptuneSmoke.vertices.size} vertices")
    assert(NeptuneSmoke.edges.size <= MaxEdges, s"${NeptuneSmoke.edges.size} edges")
    val bytes = NeptuneSmoke.vertexFile.getBytes(UTF_8).length +
      NeptuneSmoke.edgeFile.getBytes(UTF_8).length
    assert(bytes <= MaxCsvBytes, s"$bytes bytes")
  }

  test("LIVE neptune: two CSV files are uploaded create-only under a run-scoped prefix") {
    gate()
    onTestCluster {
      Vector("vertices.csv" -> NeptuneSmoke.vertexFile, "edges.csv" -> NeptuneSmoke.edgeFile)
        .foreach { (name, text) =>
          val key = right(layout.runKey(S3Area.GRAPH, run, Directory + name))
          written.add("s3-object", key.s3Uri) // recorded BEFORE the write is attempted
          assertEquals(
            objects.put(key, text.getBytes(UTF_8), GremlinCsv.ContentType, PutMode.CreateOnly),
            Right(WriteOutcome.Created)
          )
        }
    }
  }

  test("LIVE neptune: ONE bulk load is started and reaches LOAD_COMPLETED before the deadline") {
    gate()
    val settings = right(BulkLoadSettings.fromConfig(cfg))
    val request = LoaderRequest.json(settings, loadPath)
    // the cluster is read AGAIN immediately before the loader call
    val id = onTestCluster {
      // recorded BEFORE the loader call: a started job may exist even when its reply is lost
      written.add("neptune-load-attempt", s"source=${request("source").str}")
      written.add(
        "neptune-graph",
        "the synthetic fixture graph (fixed element IDs) may be in the cluster"
      )
      right(loader.start(request))
    }
    loadId = Some(id)
    written.add("neptune-load", s"loadId=$id source=${request("source").str}")
    // at most 60 polls, 3 s apart
    val last = Iterator
      .continually {
        val s = right(loader.status(id))
        if !s.state.terminal then Sleeper.thread.sleepMs(3000)
        s
      }
      .take(MaxPolls)
      .find(_.state.terminal)
    println(
      "LIVE-OBSERVED NeptuneLiveIT load status: " +
        last.map(s => (s.status, s.totalRecords, s.totalDuplicates, s.errors)).toString
    )
    assertEquals(last.map(_.state), Some(BulkLoadState.COMPLETED), last.toString)
    assertEquals(last.flatMap(_.insertErrors).getOrElse(0L), 0L)
    assertEquals(last.flatMap(_.parsingErrors).getOrElse(0L), 0L)
  }

  test("LIVE neptune SMOKE: all 18 read templates answer with the fixture's rows") {
    gate()
    assume(loadId.nonEmpty, "SKIPPED: the bulk load of this run did not start")
    NeptuneSmoke.check(graph)
  }

  test("LIVE neptune: a read-only principal cannot start a loader job or write an object") {
    gate()
    val readOnly = LiveKit.readOnlyCredentials()
    assume(
      readOnly.nonEmpty,
      "SKIPPED: set SCHOLARCHAIN_LIVE_READONLY_AWS_ACCESS_KEY_ID / _SECRET_ACCESS_KEY / _SESSION_TOKEN"
    )
    val denied = right(StorageFactory.bulkLoader(cfg, readOnly.get, runtime))
    val request = LoaderRequest.json(right(BulkLoadSettings.fromConfig(cfg)), loadPath)
    // a mis-scoped "read-only" principal WOULD start a second loader job here: the cluster is
    // checked first, and the attempt is recorded before it is made
    onTestCluster {
      written.add(
        "neptune-load-attempt",
        s"read-only principal, expected to be DENIED; source=${request("source").str}"
      )
      denied.start(request)
    } match
      case Left(_: PortError.AccessDenied) => ()
      case Right(id)                       =>
        written.add("neptune-load", s"UNEXPECTED loadId=$id started by the read-only principal")
        fail("the read-only principal STARTED a loader job")
      case other => fail(s"expected AccessDenied, got $other")
    val key = right(layout.runKey(S3Area.GRAPH, run, "live-it/read-only-must-not-write.txt"))
    val readOnlyObjects = right(StorageFactory.objectStore(cfg, readOnly.get, runtime))
    written.add("s3-object-attempt", s"read-only principal, expected to be DENIED; ${key.s3Uri}")
    readOnlyObjects.put(key, "x".getBytes(UTF_8), "text/plain", PutMode.CreateOnly) match
      case Left(_: PortError.AccessDenied) => ()
      case Right(_)                        =>
        written.add("s3-object", s"UNEXPECTED ${key.s3Uri} written by the read-only principal")
        fail("the read-only principal WROTE an object")
      case other => fail(s"expected AccessDenied, got $other")
    // the read side has no write method at all: it can only run the fixed read templates
    assert(CypherTemplates.All.forall(t => CypherTemplates.checkReadOnly(t).isEmpty))
    assert(right(StorageFactory.graph(cfg, readOnly.get, runtime, 100)).graphRun().isRight)
  }

  test("LIVE neptune: the suite stayed inside its bounds") {
    gate()
    assert(transport.requests <= MaxRequests, s"${transport.requests} requests")
  }
