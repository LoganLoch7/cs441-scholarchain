package scholarchain.storage.load

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.Duration

import scala.collection.mutable

import scholarchain.core.aws.{AwsCredentialsProvider, HttpOutcome, HttpRequest, HttpTransport}
import scholarchain.core.enums.DataScope
import scholarchain.core.id.RunId
import scholarchain.core.model.LoadExchangeManifest
import scholarchain.storage.aws.Jitter
import scholarchain.storage.contract.DynamoBackend
import scholarchain.storage.neptune.NeptuneGraphModel as M
import scholarchain.storage.testkit.*
import scholarchain.storage.testkit.TestKit.right

/** `RunLoad --live`: THE GATES, and one whole live load through the command line over the
  * in-process emulators. NO AWS and no socket: the injected transport routes every request to an
  * emulator and fails any other host; the credentials are the invented test sentinels.
  */
class RunLoadLiveSuite extends munit.FunSuite:
  private val Revision = "0123456789abcdef0123456789abcdef01234567"
  // a bucket name with a dot: the S3 adapter then uses path-style URIs, as the emulator expects
  private val Bucket = "sample.live-load"
  private val NeptuneHost = "sample-cluster.cluster-xyz.us-east-2.neptune.amazonaws.com"
  private val S3Host = s"s3.${TestKit.Region}.amazonaws.com"
  private val DynamoHost = s"dynamodb.${TestKit.Region}.amazonaws.com"
  private val Sha = LoadFixture.exchange.manifestSha256
  private val run2: RunId = right(RunId.parse("run-2a2b2c2d-3e3f-4a4b-8c8d-9e9f0a0b0c0d"))

  private val temp = FunFixture[Path](
    setup = _ => Files.createTempDirectory("scholarchain-run-load-live"),
    teardown = dir =>
      val all = Files.walk(dir)
      try all.sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.delete(p))
      finally all.close()
  )

  /** The emulated deployment behind the injected transport. */
  private final class Deployment:
    val s3 = S3Emulator()
    s3.createBucket(Bucket)
    val dynamo: DynamoEmulator = DynamoBackend.emulator()
    val loader = NeptuneLoaderEmulator()
    val graph = NeptuneEmulator()
    val allowed: mutable.Buffer[Set[String]] = mutable.ArrayBuffer.empty
    val strangers: mutable.Buffer[String] = mutable.ArrayBuffer.empty
    var credentialCalls = 0
    loader.statusReply = ujson.Obj(
      "status" -> "200 OK",
      "payload" -> ujson.Obj(
        "overallStatus" -> ujson.Obj("status" -> "LOAD_COMPLETED", "totalRecords" -> 64)
      )
    )

    def requests: Int =
      s3.requests.size + dynamo.requests.size + loader.requests.size + graph.requests.size

    /** The "cluster": when a loader job is started it serves the graph pointer of the exchange. */
    private def serve(): Unit =
      val info = right(
        GraphValidator.validate(
          MemoryRows(LoadFixture.data),
          GraphParams(
            M.graphContentRunId(Samples.exportRun, Sha),
            Samples.exportRun,
            scratchCandidate = true,
            DataScope.SYNTHETIC_FIXTURE
          )
        )
      ).info
      graph.addVertex(M.graphRun(info))

    private val router: HttpTransport = new HttpTransport:
      def send(req: HttpRequest, timeout: Duration): HttpOutcome =
        req.uri.getHost match
          case S3Host      => s3.send(req, timeout)
          case DynamoHost  => dynamo.send(req, timeout)
          case NeptuneHost =>
            if req.uri.getPath.startsWith("/loader") then
              val reply = loader.send(req, timeout)
              if req.method == "POST" && loader.started.nonEmpty && graph.vertexCount == 0 then
                serve()
              reply
            else graph.send(req, timeout)
          case other =>
            strangers += String.valueOf(other)
            HttpOutcome.Failed("a host no emulator serves")

    def environment(
        enabled: Option[String] = Some("enabled"),
        credentials: AwsCredentialsProvider = TestKit.creds
    ): LiveEnvironment =
      LiveEnvironment(
        name => if name == RunLoad.LiveEnableVariable then enabled else None,
        hosts => { allowed += hosts; router },
        () =>
          () => {
            credentialCalls += 1
            credentials.credentials()
          },
        _ => (),
        Jitter.none,
        () => "writer-cli"
      )

  /** A complete ScholarChain configuration file (every value invented for tests). */
  private def configText(
      iamAuth: String = "iamAuth = true",
      bulkPrefix: String = s"s3://$Bucket/graph/",
      tables: Boolean = true,
      layout: Boolean = true,
      neptuneEndpoint: String = NeptuneHost
  ): String =
    def at(prefix: String) = s"""{ bucket = "$Bucket", prefix = "$prefix" }"""
    val t = DynamoBackend.Tables
    s"""scholarchain {
       |  configVersion = 1
       |  application { environment = "test", region = "${TestKit.Region}" }
       |  storage {
       |    rawBucket = "$Bucket", curatedBucket = "$Bucket", graphBucket = "$Bucket"
       |    ragBucket = "$Bucket"
       |    ${
        if layout then
          s"""layout { raw = ${at("raw/")}, curated = ${at("curated/")}, graph = ${at("graph/")}
             |      semanticContext = ${at("semantic-context/")}, reports = ${at("reports/")}
             |      logs = ${at("logs/")} }""".stripMargin
        else ""
      }
       |  }
       |  neptune {
       |    endpoint = "$neptuneEndpoint", port = 8182, queryTimeoutMs = 3000, $iamAuth
       |    loaderRoleArn = "arn:aws:iam::000000000000:role/sample-neptune-loader"
       |    bulkLoadS3Prefix = "$bulkPrefix"
       |  }
       |  s3Vectors {
       |    vectorBucket = "sample-vectors"
       |    indexes {
       |      researchers = "researcher-profile-v1", communities = "collaboration-community-v1"
       |      abstracts = "paper-abstract-v1", paths = "collaboration-path-v1"
       |      topicInstitutions = "topic-institution-summary-v1"
       |    }
       |  }
       |  entityResolution {
       |    policyVersion = "er-v1", acceptThreshold = 0.9, rejectThreshold = 0.1
       |    llmBandMin = 0.4, llmBandMax = 0.6
       |  }
       |  retrieval {
       |    graphLimit = 20, vectorLimit = 10, contextTokenBudget = 1000
       |    fusionPolicyVersion = "fusion-v1"
       |  }
       |  models {
       |    embeddingModel = "sample-embed", synthesisModel = "sample-synthesis"
       |    verificationModel = "sample-verification"
       |  }
       |  operations { synchronousDeadlineMs = 1000, maxWorkflowRetries = 1, maxConcurrentLlmCalls = 1 }
       |  graph {
       |    windows = [ { startYear = 2015, endYear = 2020 } ]
       |    bridgeAlgorithm = "participation"
       |    bridgeParameters { samples = "8" }
       |    representativeWorkLimit = 5
       |  }
       |  ingestion { largeTeamThreshold = 50, minYear = 1900, maxPairExpansionTeamSize = 50 }
       |  blocking { version = "blocking-v1", maxBlockSize = 100, coauthorContextMaxTeamSize = 50 }
       |  secretRefs { }
       |  ${
        if tables then
          s"""dynamoTables {
             |    runLedger = "${t.runLedger}", artifactRegistry = "${t.artifactRegistry}"
             |    evidence = "${t.evidence}", entityLinkCache = "${t.entityLinkCache}"
             |    querySessions = "${t.querySessions}", researcherMetrics = "${t.researcherMetrics}"
             |  }""".stripMargin
        else ""
      }
       |}
       |""".stripMargin

  private def authorization(change: ujson.Obj => Unit = _ => ()): String =
    val o = ujson.Obj(
      "schemaVersion" -> "live-load-authorization-v1",
      "liveLoad" -> true,
      "authorizedBy" -> "a test, not a person",
      "environment" -> "test",
      "region" -> TestKit.Region,
      "exchangeManifestSha256" -> Sha,
      "graphBucket" -> Bucket,
      "neptuneEndpoint" -> NeptuneHost,
      "runLedgerTable" -> DynamoBackend.Tables.runLedger,
      "notAfter" -> "2026-11-29T00:00:00Z"
    )
    change(o)
    ujson.write(o)

  private def write(dir: Path, name: String, text: String): String =
    val p = dir.resolve(name)
    Files.write(p, text.getBytes(UTF_8))
    p.toString

  /** The fixture exchange and its source manifest below `dir`. */
  private def artifact(dir: Path): (String, String) =
    val exchange = dir.resolve("exchange")
    LoadFixture.exchange.files.foreach { (path, bytes) =>
      val p = path.split('/').foldLeft(exchange)(_.resolve(_))
      Files.createDirectories(p.getParent)
      Files.write(p, bytes)
    }
    Files.write(exchange.resolve(LoadExchangeManifest.FileName), LoadFixture.exchange.manifestBytes)
    val source = dir.resolve("export-manifest.json")
    Files.write(source, LoadFixture.exchange.sourceManifestBytes)
    (exchange.toString, source.toString)

  private def cli(
      args: Vector[String],
      environment: LiveEnvironment,
      run: RunId = Samples.loadRun
  ): (Int, String) =
    val bytes = ByteArrayOutputStream()
    val out = PrintStream(bytes, true, UTF_8)
    val code =
      RunLoad.run(args, out, SteppingClock(TestKit.T0), FakeTicker(), () => run, environment)
    (code, bytes.toString(UTF_8))

  /** Complete live arguments. `exchange` defaults to paths that DO NOT EXIST: a gate that refuses
    * has, by construction, not read the exchange.
    */
  private def arguments(
      dir: Path,
      config: String,
      auth: String,
      exchange: (String, String) = ("/nonexistent/exchange", "/nonexistent/export-manifest.json"),
      out: String = "out",
      drop: Set[String] = Set.empty,
      extra: Vector[String] = Vector.empty,
      maxRequests: String = "100000"
  ): Vector[String] =
    val pairs = Vector(
      "--exchange-dir" -> exchange._1,
      "--source-export-manifest" -> exchange._2,
      "--expect-exchange-manifest-sha256" -> Sha,
      "--out" -> dir.resolve(out).toString,
      "--code-revision" -> Revision,
      "--config" -> write(dir, "live.conf", config),
      "--live-authorization" -> write(dir, "authorization.json", auth),
      "--tree-state" -> "clean",
      "--max-duration-ms" -> "600000",
      "--max-requests" -> maxRequests
    )
    Vector("--live") ++ pairs.filterNot(p => drop(p._1)).flatMap(p => Vector(p._1, p._2)) ++ extra

  /** The gate refuses with `code` (exit 3), and NOTHING happened: no request to any emulator, no
    * transport built, no output directory, and (the exchange paths do not exist) no exchange read.
    */
  private def refused(dir: Path, code: String)(
      args: Vector[String],
      environment: Deployment => LiveEnvironment = _.environment(),
      credentialCalls: Int = 0
  ): Unit =
    val d = Deployment()
    val (exit, output) = cli(args, environment(d))
    assertEquals(exit, RunLoad.Refused, s"$code: $output")
    assert(output.contains(s"REFUSED REFUSED/$code:"), s"$code: $output")
    assert(output.contains("nothing was read, sent or written"), output)
    assertEquals(d.requests, 0, code)
    assertEquals(d.allowed.size, 0, code)
    assertEquals(d.credentialCalls, credentialCalls, code)
    assert(!Files.exists(dir.resolve("out")), code)
    assert(!output.contains("SOURCE_MANIFEST_UNREADABLE"), "the exchange was not looked at")
    assert(!TestKit.leaks(output))

  temp.test("live gates: the mode flag, the enablement variable and the vector flag") { dir =>
    val args = arguments(dir, configText(), authorization())
    // gate 1: exactly one mode
    val both = cli(args :+ "--dry-run", Deployment().environment())
    assertEquals(both._1, RunLoad.Usage, both._2)
    assert(both._2.contains("--dry-run and --live exclude each other"))
    // a live-only argument does not turn a dry run into anything else
    val stray = cli(args.filterNot(_ == "--live") :+ "--dry-run", Deployment().environment())
    assertEquals(stray._1, RunLoad.Usage, stray._2)
    assert(stray._2.contains("belong to --live"))
    // gate 2: the enablement variable; the default environment of RunLoad.run has none
    refused(dir, "LIVE_LOAD_NOT_ENABLED")(args, _.environment(enabled = None))
    refused(dir, "LIVE_LOAD_NOT_ENABLED")(args, _.environment(enabled = Some("true")))
    val bare = cli(args, LiveEnvironment.none)
    assertEquals(bare._1, RunLoad.Refused)
    assert(bare._2.contains("LIVE_LOAD_NOT_ENABLED"), bare._2)
    // synthetic vectors never go with a live load
    refused(dir, "SYNTHETIC_VECTORS_DRY_RUN_ONLY")(args :+ "--synthetic-vectors")
  }

  temp.test("live gates: the target configuration") { dir =>
    val auth = authorization()
    refused(dir, "LIVE_CONFIG_MISSING")(arguments(dir, configText(), auth, drop = Set("--config")))
    refused(dir, "LIVE_CONFIG_MISSING")(
      arguments(dir, configText(), auth, drop = Set("--config")) ++
        Vector("--config", dir.resolve("no-such.conf").toString)
    )
    refused(dir, "LIVE_CONFIG_INVALID")(arguments(dir, configText(tables = false), auth))
    refused(dir, "LIVE_CONFIG_INVALID")(arguments(dir, configText(layout = false), auth))
    refused(dir, "LIVE_CONFIG_INVALID")(arguments(dir, configText(iamAuth = ""), auth))
    refused(dir, "LIVE_CONFIG_INVALID")(arguments(dir, "not a configuration {", auth))
    refused(dir, "LIVE_NEPTUNE_IAM_AUTH_REQUIRED")(
      arguments(dir, configText(iamAuth = "iamAuth = false"), auth)
    )
    // the loader request must point at the graph area the CSV is written to
    refused(dir, "LIVE_BULK_LOAD_SETTINGS")(
      arguments(dir, configText(bulkPrefix = s"s3://$Bucket/elsewhere/"), auth)
    )
  }

  temp.test("live gates: the human-written authorization names exactly this load") { dir =>
    val config = configText()
    refused(dir, "LIVE_AUTHORIZATION_MISSING")(
      arguments(dir, config, authorization(), drop = Set("--live-authorization"))
    )
    refused(dir, "LIVE_AUTHORIZATION_INVALID")(arguments(dir, config, "[1, 2]"))
    refused(dir, "LIVE_AUTHORIZATION_INVALID")(arguments(dir, config, "{ not json"))
    refused(dir, "LIVE_AUTHORIZATION_INVALID")(
      arguments(dir, config, authorization(_("liveLoad") = false))
    )
    refused(dir, "LIVE_AUTHORIZATION_INVALID")(
      arguments(dir, config, authorization(_("schemaVersion") = "something-else"))
    )
    refused(dir, "LIVE_AUTHORIZATION_INVALID")(
      arguments(dir, config, authorization(_.value.remove("authorizedBy")))
    )
    refused(dir, "LIVE_AUTHORIZATION_INVALID")(
      arguments(dir, config, authorization(_("notAfter") = "tomorrow"))
    )
    Vector(
      "environment" -> "prod",
      "region" -> "eu-west-1",
      "exchangeManifestSha256" -> "0" * 64,
      "graphBucket" -> "another-bucket",
      "neptuneEndpoint" -> "another-cluster.neptune.amazonaws.com",
      "runLedgerTable" -> "another-table"
    ).foreach { (field, value) =>
      val d = Deployment()
      val (exit, output) =
        cli(arguments(dir, config, authorization(_(field) = value)), d.environment())
      assertEquals(exit, RunLoad.Refused, output)
      assert(output.contains(s"LIVE_AUTHORIZATION_MISMATCH: $field is not"), output)
      assertEquals(d.requests, 0, field)
    }
    // at or after notAfter the authorization has expired (the injected clock is 12:00:00Z)
    refused(dir, "LIVE_AUTHORIZATION_EXPIRED")(
      arguments(dir, config, authorization(_("notAfter") = "2026-11-28T12:00:00Z"))
    )
    // the check itself is pure and bounded
    val cfg = right(
      scholarchain.core.config.ConfigLoader
        .load(scholarchain.core.config.ConfigLoader.Sources(baseFile = Some("c" -> config)))
    )
    assert(LiveAuthorization.check(authorization().getBytes(UTF_8), cfg, Sha, TestKit.T0).isRight)
    val huge = ("{" + " " * LiveAuthorization.MaxBytes + "}").getBytes(UTF_8)
    assert(LiveAuthorization.check(huge, cfg, Sha, TestKit.T0).isLeft)
  }

  temp.test("live gates: the Neptune endpoint must be a bare *.neptune.amazonaws.com host") { dir =>
    Vector(
      "neptune.emulator.test",
      "localhost",
      "127.0.0.1",
      "neptune.amazonaws.com.attacker.test",
      "xneptune.amazonaws.com"
    ).foreach { host =>
      // the authorization names the same (wrong) endpoint: the host rule refuses it by itself
      refused(dir, "LIVE_NEPTUNE_HOST")(
        arguments(
          dir,
          configText(neptuneEndpoint = host),
          authorization(_("neptuneEndpoint") = host)
        )
      )
    }
    // the rule itself: ASCII letters, digits, dots and hyphens, ending with the service suffix
    assertEquals(
      RunLoad.neptuneServiceHost("DB.cluster-abc.us-east-2.Neptune.amazonaws.com"),
      Right("db.cluster-abc.us-east-2.neptune.amazonaws.com")
    )
    Vector(
      "",
      ".neptune.amazonaws.com",
      "https://db.cluster-abc.us-east-2.neptune.amazonaws.com",
      "db.neptune.amazonaws.com:8182",
      "db.neptune.amazonaws.com/x",
      "dé.neptune.amazonaws.com",
      "user@db.neptune.amazonaws.com"
    ).foreach(h => assert(RunLoad.neptuneServiceHost(h).isLeft, h))
  }

  temp.test("live gates: the runtime bounds must be stated; nothing is defaulted for a live run") {
    dir =>
      val config = configText()
      val auth = authorization()
      refused(dir, "LIVE_MAX_DURATION_REQUIRED")(
        arguments(dir, config, auth, drop = Set("--max-duration-ms"))
      )
      refused(dir, "LIVE_MAX_REQUESTS_REQUIRED")(
        arguments(dir, config, auth, drop = Set("--max-requests"))
      )
      refused(dir, "LIVE_MAX_REQUESTS_REQUIRED")(arguments(dir, config, auth, maxRequests = "0"))
      refused(dir, "LIVE_MAX_REQUESTS_REQUIRED")(arguments(dir, config, auth, maxRequests = "many"))
      // a request cap is a live argument: a dry run that names one is a usage error
      val stray = cli(
        Vector(
          "--exchange-dir",
          "x",
          "--source-export-manifest",
          "y",
          "--expect-exchange-manifest-sha256",
          Sha,
          "--out",
          dir.resolve("out").toString,
          "--code-revision",
          Revision,
          "--dry-run",
          "--max-requests",
          "5"
        ),
        Deployment().environment()
      )
      assertEquals(stray._1, RunLoad.Usage, stray._2)
  }

  temp.test("the request cap REFUSES: the load fails where the cap is reached, and resumes later") {
    dir =>
      val d = Deployment()
      val exchange = artifact(dir)
      val (exit, output) = cli(
        arguments(dir, configText(), authorization(), exchange, maxRequests = "40"),
        d.environment()
      )
      assertEquals(exit, RunLoad.LoadFailed, output)
      assert(output.contains("at most 40 requests"), output)
      assert(output.contains("LIVE LOAD FAILED"), output)
      assert(output.contains("(cap 40)"), output)
      // exactly 40 requests reached the emulators; every later one was refused, not sent
      assertEquals(d.requests, 40)
      assertEquals(d.loader.started.size, 0)
      assert(!output.contains("LIVE LOAD COMPLETED"))
      // nothing was cut short silently: a later run with a sufficient cap completes the SAME load
      val (again, text) = cli(
        arguments(dir, configText(), authorization(), exchange, out = "out2"),
        d.environment()
      )
      assertEquals(again, RunLoad.Ok, text)
      assertEquals(d.loader.started.size, 1)
      // the cap class by itself
      var sent = 0
      val cap = RunLoad.RequestCap((_, _) => { sent += 1; HttpOutcome.Failed("x") }, 2)
      val request = HttpRequest.get(java.net.URI("https://example.test/"))
      (1 to 5).foreach(_ => cap.send(request, Duration.ofSeconds(1)))
      assertEquals((sent, cap.requests), (2, 5L))
  }

  temp.test("live gates: tree state, polling and resume options, credentials") { dir =>
    val config = configText()
    val auth = authorization()
    refused(dir, "LIVE_TREE_STATE_REQUIRED")(
      arguments(dir, config, auth, drop = Set("--tree-state"))
    )
    refused(dir, "BAD_POLLING")(
      arguments(dir, config, auth, extra = Vector("--bulk-load-max-polls", "100000"))
    )
    refused(dir, "BAD_POLLING")(
      arguments(dir, config, auth, extra = Vector("--bulk-load-poll-interval-ms", "999999999"))
    )
    refused(dir, "BAD_RESUME_OPTION")(
      arguments(
        dir,
        config,
        auth,
        extra = Vector("--resubmit-bulk-load", "--confirm-no-loader-job-started")
      )
    )
    // the LAST gate: only now is the credentials provider asked, once, and it has nothing
    refused(dir, "LIVE_CREDENTIALS_UNAVAILABLE")(
      arguments(dir, config, auth),
      _.environment(credentials = () => Left("no credentials anywhere")),
      credentialCalls = 1
    )
  }

  temp.test("every gate passed, then the exchange: a failed verification still writes nothing") {
    dir =>
      val d = Deployment()
      val (exit, output) = cli(arguments(dir, configText(), authorization()), d.environment())
      // the gates are passed; the (nonexistent) exchange is looked at only now
      assertEquals(exit, RunLoad.Refused, output)
      assert(output.contains("every gate is passed"), output)
      assert(output.contains("SOURCE_MANIFEST_UNREADABLE"), output)
      assertEquals(d.requests, 0)
      assert(!Files.exists(dir.resolve("out")))
  }

  temp.test("a live load through the command line over emulators: gates, stores, ONE loader job") {
    dir =>
      val d = Deployment()
      val exchange = artifact(dir)
      val args = arguments(
        dir,
        configText(),
        authorization(),
        exchange,
        extra = Vector("--bulk-load-max-polls", "5", "--bulk-load-poll-interval-ms", "1000")
      )
      val (exit, output) = cli(args, d.environment())
      assertEquals(exit, RunLoad.Ok, output)
      val lines = output.linesIterator.toVector
      assertEquals(
        lines.head,
        "*** LIVE LOAD (dryRun = false): every gate is passed; the stores WILL be written ***"
      )
      assertEquals(lines.last, "LIVE LOAD COMPLETED")
      assert(output.contains("authorized by a test, not a person"))
      assert(output.contains("BULK LOAD (submission journal; state LOADED; attempts 1)"), output)
      assert(output.contains("VECTORS (NOT_EMBEDDED_PHASE_8;"), output)
      assert(output.contains("S3 Vectors NOT WRITTEN (not embedded)"))
      assert(!output.contains("DRY RUN"))
      assert(!TestKit.leaks(output))
      // the transport was restricted to exactly the three hosts of this load, and none other was
      // ever asked for
      assertEquals(d.allowed.toVector, Vector(Set(S3Host, DynamoHost, NeptuneHost)))
      assertEquals(d.strangers.toVector, Vector.empty)
      // every store was written through its live adapter, signed for its own service
      assert(d.s3.objectCount(Bucket) > 0)
      assert(d.dynamo.itemCount(DynamoBackend.Tables.researcherMetrics) > 0)
      assert(d.s3.requests.forall(TestKit.signedFor(_, "s3")))
      assert(d.dynamo.requests.forall(TestKit.signedFor(_, "dynamodb")))
      assert(d.loader.requests.forall(TestKit.signedFor(_, "neptune-db")))
      assert(d.graph.requests.forall(TestKit.signedFor(_, "neptune-db")))
      // ONE loader job for the CSV prefix of this run, with the configured role
      assertEquals(d.loader.started.size, 1)
      val request = d.loader.started.head
      assertEquals(
        request("source").str,
        s"s3://$Bucket/graph/runs/${Samples.loadRun.value}/neptune/csv/"
      )
      assertEquals(
        request("iamRoleArn").str,
        "arn:aws:iam::000000000000:role/sample-neptune-loader"
      )
      // the local copies, and nothing else, are in the output directory
      val local = dir.resolve("out").resolve("live-state")
      val report = new String(Files.readAllBytes(local.resolve("load-report.json")), UTF_8)
      assert(report.contains("\"dryRun\":false"))
      assert(Files.isRegularFile(local.resolve("load-report.txt")))
      val prefixes = new String(Files.readAllBytes(local.resolve("written-prefixes.txt")), UTF_8)
      assert(prefixes.contains(s"s3://$Bucket/graph/runs/${Samples.loadRun.value}/"))
      assert(prefixes.contains("journal s3://"))
      assert(!Files.exists(dir.resolve("out").resolve("s3")))
      // a second invocation (a new run id, a new output directory) submits NOTHING again
      val (again, text) = cli(
        arguments(dir, configText(), authorization(), exchange, out = "out2"),
        d.environment(),
        run2
      )
      assertEquals(again, RunLoad.Ok, text)
      assertEquals(d.loader.started.size, 1, "a succeeded load is never submitted twice")
      assert(text.contains("state LOADED"))
  }

  temp.test("a live load whose loader refuses ends with exit 1 and says what state it left") {
    dir =>
      val d = Deployment()
      d.loader.faults += TestKit.json(400, ujson.Obj("code" -> "BadRequestException"))
      val (exit, output) =
        cli(arguments(dir, configText(), authorization(), artifact(dir)), d.environment())
      assertEquals(exit, RunLoad.LoadFailed, output)
      assert(output.contains("BULK_LOAD_SUBMIT_REFUSED"), output)
      assert(output.contains("state SUBMIT_REFUSED"), output)
      assertEquals(output.linesIterator.toVector.last, "LIVE LOAD COMPLETED WITH FAILED STEPS")
  }
