package scholarchain.spark

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8

/** Arguments, values and stderr of one entry-point call (no Spark session is needed). */
object DeploymentArgs:
  type Pairs = Vector[(String, String)]

  def flat(pairs: Pairs): Vector[String] = pairs.flatMap((k, v) => Vector(k, v))

  /** `pairs` with `k` set to `v` (replaced in place, else appended). */
  def set(pairs: Pairs, k: String, v: String): Pairs =
    if pairs.exists(_._1 == k) then pairs.map(p => if p._1 == k then (k, v) else p)
    else pairs :+ (k -> v)

  def without(pairs: Pairs, k: String): Pairs = pairs.filterNot(_._1 == k)

  /** Every analysis parameter, with local relative paths (as ReviewFixesSuite). */
  val local: Pairs = Vector(
    "--ingest-run" -> "i",
    "--derive-run" -> "d",
    "--er-researcher-run" -> "r",
    "--er-work-run" -> "w",
    "--out" -> "o",
    "--code-revision" -> "4a9bcc3f151d4148df4db08f8fbdd3f22dd1df60",
    "--tree-state" -> "clean",
    "--windows" -> "all known years=2020-2021",
    "--max-pair-expansion-team-size" -> "4",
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
    "--scratch-candidate" -> "true"
  )

  val Inventory: String = "ab" * 32

  private val emrPaths: Pairs = Vector(
    "--ingest-run" -> "s3://bucket/inputs/run-a/ingest",
    "--derive-run" -> "s3://bucket/inputs/run-a/derive",
    "--er-researcher-run" -> "s3://bucket/inputs/run-a/er/researcher",
    "--er-work-run" -> "s3://bucket/inputs/run-a/er/work",
    "--out" -> "s3://bucket/outputs/run-b"
  )
  private val emrOnly: Pairs = Vector(
    "--checkpoint-dir" -> "s3://bucket/checkpoints",
    "--code-inventory-sha256" -> Inventory,
    "--deployment" -> "emr-serverless"
  )

  /** A valid emr-serverless argument set: every path an s3:// URI. */
  val emr: Pairs = emrPaths.foldLeft(local)((acc, kv) => set(acc, kv._1, kv._2)) ++ emrOnly

  def parse(pairs: Pairs): Either[Vector[String], RunCollaborationAnalysis.Args] =
    RunCollaborationAnalysis.parseArgs(flat(pairs))

  /** `f`'s result and the non-empty lines it wrote to System.err. */
  def captureErr(f: => Int): (Int, Vector[String]) =
    val buffer = ByteArrayOutputStream()
    val previous = System.err
    System.setErr(PrintStream(buffer, true, UTF_8))
    val code =
      try f
      finally System.setErr(previous)
    (code, String(buffer.toByteArray, UTF_8).linesIterator.filter(_.trim.nonEmpty).toVector)

/** D8 amendment A1 (`--deployment`): argument rules, the pure master decisions and the run-manifest
  * parameters, without a Spark session. The session-level checks are in DeploymentRunSuite.
  */
class DeploymentSuite extends munit.FunSuite:
  import DeploymentArgs.*
  import RunCollaborationAnalysis.{deploymentMaster, emrEffectiveMaster}

  private val EmrSuffix = "(--deployment emr-serverless)"

  private def errors(pairs: Pairs): Vector[String] =
    parse(pairs).left.getOrElse(fail(s"expected a usage error for $pairs"))

  test("T1 --deployment: absent and `local` are the same local run; any other value exit 2") {
    val absent = parse(local)
    assertEquals(absent.map(_.deployment), Right(Deployment.Local))
    assertEquals(parse(local :+ ("--deployment" -> "local")), absent)
    Seq("emr", "EMR-SERVERLESS", "emr-serverless ", "yarn", "").foreach { v =>
      val e = errors(local :+ ("--deployment" -> v))
      assert(e.contains("--deployment must be local or emr-serverless"), (v, e))
    }
    val (code, err) = captureErr(RunCollaborationAnalysis.run(flat(emr :+ ("--bogus" -> "x"))))
    assertEquals(code, 2)
    assertEquals(err.last, "scholarchain-exit-code 2") // a usage error of an EMR run reports it
    // also for a misaligned list and for the (unsupported) `=` form, both usage errors
    val misaligned = "stray" +: flat(emr)
    val equalsForm = flat(without(emr, "--deployment")) :+ "--deployment=emr-serverless"
    Seq(misaligned, equalsForm).foreach { args =>
      val (c, e) = captureErr(RunCollaborationAnalysis.run(args))
      assertEquals((c, e.last), (2, "scholarchain-exit-code 2"), args)
    }
    // a local usage error prints no exit-code line
    val (localCode, localErr) = captureErr(RunCollaborationAnalysis.run("stray" +: flat(local)))
    assertEquals(localCode, 2)
    assert(!localErr.exists(_.startsWith("scholarchain-exit-code")), localErr)
    assertEquals(
      RunCollaborationAnalysis.run(flat(set(local, "--deployment", "emr-serverles"))),
      2
    )
  }

  test("T1 local deployment unchanged: D8 refusal text, relative paths, no URI rules") {
    val d8 = "--master must be local, local[N] or local[*] (D8: local runs only)"
    Seq(local, local :+ ("--deployment" -> "local")).foreach { base =>
      Seq("yarn", "spark://h:7077", "k8s://x", "local-cluster[2,1,1024]").foreach { m =>
        assertEquals(errors(base :+ ("--master" -> m)), Vector(d8), m)
      }
      Seq("local", "local[2]", "local[*]").foreach { m =>
        assertEquals(parse(base :+ ("--master" -> m)).map(_.master), Right(Some(m)))
      }
    }
    // local paths are taken as given (relative, trailing '/', file:), no checkpoint or inventory
    val supplied = set(set(local, "--ingest-run", "rel/dir/"), "--out", "file:///tmp/o")
    val a = parse(supplied :+ ("--path-pairs" -> "pairs.txt")).toOption.get
    assertEquals(a.paths.ingestRun, "rel/dir/")
    assertEquals((a.out, a.pathPairsFile), ("file:///tmp/o", Some("pairs.txt")))
    assertEquals((a.checkpointDir, a.codeInventorySha256), (None, None))
    assertEquals((a.deployment, a.applicationArtifactSha256), (Deployment.Local, None))
  }

  test("T1 emr-serverless: a valid s3:// argument set; one trailing '/' removed") {
    val supplied = set(set(emr, "--ingest-run", "s3://bucket/in/ingest/"), "--out", "s3://b/o/")
    val optional = Vector("--er-link-run" -> "s3://bucket/er-link/", "--path-pairs" -> "s3://b/p/x")
    val a = parse(supplied ++ optional).toOption.get
    assertEquals(a.deployment, Deployment.EmrServerless)
    assertEquals(a.master, None)
    assertEquals(a.paths.ingestRun, "s3://bucket/in/ingest")
    assertEquals(a.paths.erLinkRun, Some("s3://bucket/er-link"))
    assertEquals((a.out, a.pathPairsFile), ("s3://b/o", Some("s3://b/p/x")))
    assertEquals(a.checkpointDir, Some("s3://bucket/checkpoints"))
    assertEquals(a.codeInventorySha256, Some(Inventory))
    // other non-file schemes are accepted too
    Seq("s3a://bucket/x/run=run-1", "hdfs://nn:8020/x", "gs://b/x").foreach { u =>
      assertEquals(parse(set(emr, "--out", u)).map(_.out), Right(u))
    }
  }

  test("T1 emr-serverless: --master is a usage error (any value, also local)") {
    val msg = "--master is not accepted with --deployment emr-serverless " +
      "(EMR Serverless supplies the master)"
    Seq("yarn", "local[2]", "local").foreach { m =>
      val e = errors(emr :+ ("--master" -> m))
      assertEquals(e, Vector(msg), m)
    }
  }

  test("T1 emr-serverless: --checkpoint-dir and --code-inventory-sha256 are required") {
    Seq("--checkpoint-dir", "--code-inventory-sha256").foreach { k =>
      val required = s"$k is required with --deployment emr-serverless"
      assertEquals(errors(without(emr, k)), Vector(required))
    }
  }

  test("T1 emr-serverless: every path argument must be a non-file, scheme-qualified URI") {
    val bad = Seq(
      "relative/dir",
      "/absolute/dir",
      "file:///absolute/dir",
      "file:/absolute/dir",
      "FILE:///absolute/dir",
      "s3:bucket/key",
      "s3:///key",
      "s3://bucket",
      "s3://bucket/",
      "s3://bucket/a//b",
      "s3://bucket/a//",
      "s3://bucket/a/../b",
      "s3://bucket/a/./b",
      "s3://bucket/a?x=1",
      "s3://bucket/a#f",
      "s3://bucket/a b",
      "s3://bucket/a%20b",
      ""
    )
    assertEquals(Deployment.PathOptions.size, 8)
    Deployment.PathOptions.foreach { k =>
      bad.foreach { v =>
        val e = errors(set(emr, k, v))
        val named = e.filter(x => x.startsWith(s"$k ") && x.endsWith(EmrSuffix))
        assertEquals(named.size, 1, (k, v, e))
      }
    }
  }

  test("T1 --application-artifact-sha256: emr-serverless only, 64 lowercase hex") {
    val hex = "ef" * 32
    def artifact(v: String) =
      parse(emr :+ ("--application-artifact-sha256" -> v)).map(_.applicationArtifactSha256)
    assertEquals(artifact(hex), Right(Some(hex)))
    assertEquals(artifact(s"sha256:$hex"), Right(Some(hex)))
    Seq("xyz", "EF" * 32, "ef" * 31, "ef" * 33, "").foreach(v => assert(artifact(v).isLeft, v))
    assertEquals(
      errors(local :+ ("--application-artifact-sha256" -> hex)),
      Vector("--application-artifact-sha256 is accepted only with --deployment emr-serverless")
    )
  }

  test("T2 deploymentMaster: local keeps D8; emr-serverless sets no master") {
    val d8 = (m: String) => Left(s"master '$m' is not local (D8: local runs only)")
    def inLocal(cli: Option[String], prop: Option[String]) =
      deploymentMaster(Deployment.Local, cli, prop)
    def inEmr(cli: Option[String], prop: Option[String]) =
      deploymentMaster(Deployment.EmrServerless, cli, prop)
    assertEquals(inLocal(None, None), Right(Some("local[2]")))
    assertEquals(inLocal(None, Some("local[4]")), Right(Some("local[4]")))
    assertEquals(inLocal(None, Some("yarn")), d8("yarn"))
    assertEquals(inLocal(Some("yarn"), None), d8("yarn"))
    assertEquals(inLocal(Some("local[*]"), Some("yarn")), Right(Some("local[*]")))
    // as before: the property is consulted only without --master
    var asked = 0
    def lookup: Option[String] =
      asked += 1
      None
    val decided = deploymentMaster(Deployment.Local, Some("local[2]"), lookup)
    assertEquals((decided, asked), (Right(Some("local[2]")), 0))
    assertEquals(inEmr(None, None), Right(None))
    assertEquals(inEmr(None, Some("yarn")), Right(None))
    val refused = Seq(
      Some("local[2]") -> None,
      Some("yarn") -> None,
      None -> Some("local[4]"),
      None -> Some("local-cluster[2,1,1]")
    )
    refused.foreach((cli, prop) => assert(inEmr(cli, prop).isLeft, (cli, prop)))
  }

  test("T2 emrEffectiveMaster: a local effective master is refused") {
    Seq("local", "local[2]", "local[*]", "local-cluster[2,1,1024]", " LOCAL[2]").foreach { m =>
      assert(emrEffectiveMaster(m).isLeft, m)
    }
    Seq("yarn", "k8s://https://h:443", "spark://h:7077").foreach { m =>
      assertEquals(emrEffectiveMaster(m), Right(m))
    }
  }

  test("T2 run: a non-local spark.master property without --deployment is still exit 2 (D8)") {
    val yarn = Map("spark.master" -> "yarn")
    val (code, err) = captureErr(RunCollaborationAnalysis.run(flat(local), yarn.get))
    assertEquals(code, 2)
    assert(err.contains("error: master 'yarn' is not local (D8: local runs only)"), err)
    assert(!err.exists(_.startsWith("scholarchain-exit-code")), err) // local: no exit-code line
    val (c2, e2) = captureErr(
      RunCollaborationAnalysis.run(flat(local :+ ("--deployment" -> "local")), yarn.get)
    )
    assertEquals((c2, e2), (code, err))
  }

  test("T2 run: emr-serverless with a local spark.master property is refused before a session") {
    val (code, err) = captureErr(
      RunCollaborationAnalysis.run(flat(emr), Map("spark.master" -> "local[2]").get)
    )
    assertEquals(code, 2)
    assert(err.exists(_.contains("refuses a local master")), err)
    assertEquals(err.last, "scholarchain-exit-code 2")
  }

  // T3: the parameters of a pre-change local run of record (the c15 label-propagation-v2 run on the
  // Phase 4 sample, written by the code before D8 amendment A1), recorded verbatim.
  private val RecordedConfigHash =
    "sha256:fc60b739345e7817168515443ddb7cb542307892860a033359f9de736cc53847"
  private val RecordedPairs = Vector(
    "orcid:0000-0001-8106-6447" -> "orcid:0000-0002-4088-1266",
    "orcid:0000-0001-8106-6447" -> "orcid:0000-0001-9138-1272"
  )
  private val RecordedLayout =
    "run_id=<runId>/<table>/[windowPartition=<escaped windowKey>/]part-*.zstd.parquet " +
      "(part-<NNNNN>-<uuid>-c<NNN>.zstd.parquet unwindowed, " +
      "part-<NNNNN>-<uuid>.c<NNN>.zstd.parquet windowed); windowKey is stored inside every " +
      "file; windowPartition is a path-only duplicate of windowKey used for the directories and " +
      "is NOT inside the files (Spark escapes ':' as %3A); with spark.rowsPerFile R every file " +
      "holds at most R rows (files per window = ceil(rows/R) hash buckets, maxRecordsPerFile R); " +
      "without it one file per window (windowed) or per table (unwindowed); " +
      "run_id=<runId>/_checksums/<name> holds one file-checksum-v1 JSON Lines record per data " +
      "file; <name> is the writer's own file name (Spark text writer: " +
      "part-<NNNNN>-<uuid>-c000.txt; no rename), recorded verbatim in checksumFiles"
  private val RecordedWindows =
    "[{\"windowKey\":\"window:valid-year-inclusive-v1:2023-2023\",\"startYear\":2023," +
      "\"endYear\":2023,\"inclusionRule\":\"VALID_YEAR_INCLUSIVE_V1\"," +
      "\"label\":\"all known years\"}]"
  private val RecordedParameters: Map[String, String] = Map(
    "spark.checkpointInterval" -> "4",
    "spark.codeInventorySha256" ->
      "sha256:41e10fb513f4902d1b4b4eff0403f6ce8df94aa64dc12519e8533a92ee9a179d",
    "spark.codeInventorySource" -> "attested-by-caller",
    "spark.codeRevisionSource" -> "attested-by-caller",
    "spark.community.algorithm" -> "label-propagation-v2",
    "spark.community.cycleLookback" -> "4",
    "spark.community.iterationCap" -> "50",
    "spark.community.selfWeight" -> "1.0",
    "spark.componentIterationCap" -> "50",
    "spark.dataScope" -> "REAL_SAMPLE",
    "spark.edgeEvidenceRepresentativeLimit" -> "8",
    "spark.effectiveDiameterPercentile" -> "0.9",
    "spark.enrichmentOutputSchemaVersions" -> "venue-v1,institution-v1,topic-v1",
    "spark.erLinkRunId" -> "run-858f8e47-afad-49eb-9f4c-f99d32c3a153",
    "spark.exactPathMaxScopeSize" -> "100",
    "spark.fileChecksumSource" -> "executor-readback-sha256",
    "spark.hadoopMaxPairExpansionTeamSize" -> "500",
    "spark.inputChecksumAlgorithm" -> "file-set-sha256-v1",
    "spark.kcoreIterationCap" -> "50",
    "spark.logicalContentDigestVersion" -> "logical-content-v2",
    "spark.master" -> "local[2]",
    "spark.maxPairExpansionTeamSize" -> "500",
    "spark.maximumTeamRepresentativeLimit" -> "3",
    "spark.outputLayout" -> RecordedLayout,
    "spark.parquetCompression" -> "zstd",
    "spark.pathMaxDepth" -> "6",
    "spark.pathPairs" -> "2",
    "spark.pathPairsDigest" -> "a671c336f5e419c7d192b0d9cc1a73c5f67e9166ab26e5d235c1cf7d0ae87e35",
    "spark.pathSampleSeed" -> "42",
    "spark.pathSampleSize" -> "10",
    "spark.policyVersion" -> "spark-graph-v1",
    "spark.representativeWorkLimit" -> "3",
    "spark.rowsPerFileLayout" -> "legacy-one-file-per-window",
    "spark.scratchCandidate" -> "true",
    "spark.sparkVersion" -> "4.1.1",
    "spark.treeState" -> "dirty",
    "spark.upstreamInputSchemaVersions" -> "work-link-v1,source-ref-membership-v1",
    "spark.windows" -> RecordedWindows
  )

  /** The analysis arguments of that run (paths are irrelevant to the parameters). */
  private val recordedRun: Pairs = Vector(
    "--code-revision" -> "abd102448793ad1beea59faf16a10082b0b18ffa",
    "--tree-state" -> "dirty",
    "--code-inventory-sha256" -> "41e10fb513f4902d1b4b4eff0403f6ce8df94aa64dc12519e8533a92ee9a179d",
    "--windows" -> "all known years=2023-2023",
    "--max-pair-expansion-team-size" -> "500",
    "--representative-work-limit" -> "3",
    "--maximum-team-representative-limit" -> "3",
    "--component-iteration-cap" -> "50",
    "--kcore-iteration-cap" -> "50",
    "--community-self-weight" -> "1",
    "--community-iteration-cap" -> "50",
    "--community-cycle-lookback" -> "4",
    "--path-max-depth" -> "6",
    "--path-sample-size" -> "10",
    "--path-sample-seed" -> "42",
    "--effective-diameter-percentile" -> "0.9",
    "--exact-path-max-scope-size" -> "100",
    "--data-scope" -> "REAL_SAMPLE",
    "--scratch-candidate" -> "true",
    "--community-algorithm" -> "label-propagation-v2"
  )

  private def parametersOf(
      pairs: Pairs,
      master: String,
      applicationId: Option[String]
  ): Map[String, String] =
    val a = parse(pairs).fold(e => fail(e.mkString("; ")), identity)
    RunCollaborationAnalysis.runParameters(
      a,
      Some("run-858f8e47-afad-49eb-9f4c-f99d32c3a153"),
      500,
      RecordedPairs,
      master,
      "4.1.1",
      applicationId
    )

  test("T3 configHash formula unchanged: the recorded parameters give the recorded configHash") {
    assertEquals(RunCollaborationAnalysis.configHashOf(RecordedParameters), RecordedConfigHash)
    // spark.master and spark.sparkVersion stay outside the hash, as before
    val moved = RecordedParameters ++ Map("spark.master" -> "local[*]", "spark.sparkVersion" -> "x")
    assertEquals(RunCollaborationAnalysis.configHashOf(moved), RecordedConfigHash)
  }

  test("T3 local parameters unchanged: exactly the recorded keys and values, no EMR key") {
    val localRun = recordedRun.foldLeft(local)((acc, kv) => set(acc, kv._1, kv._2))
    Seq(localRun, localRun :+ ("--deployment" -> "local")).foreach { pairs =>
      val p = parametersOf(pairs, "local[2]", None)
      assertEquals(p, RecordedParameters)
      assertEquals(p.keySet.intersect(Deployment.Keys), Set.empty[String])
      assertEquals(RunCollaborationAnalysis.configHashOf(p), RecordedConfigHash)
    }
    // the applicationId argument is ignored by a local run
    assertEquals(parametersOf(localRun, "local[2]", Some("app-1")), RecordedParameters)
  }

  test("T3 emr-serverless parameters: the local ones plus the EMR keys; same configHash") {
    val emrRun = recordedRun.foldLeft(emr)((acc, kv) => set(acc, kv._1, kv._2))
    val hex = "ef" * 32
    val withArtifact = parametersOf(
      emrRun :+ ("--application-artifact-sha256" -> hex),
      "yarn",
      Some("00fexampleapp")
    )
    val expected = RecordedParameters ++ Map(
      "spark.master" -> "yarn",
      "spark.deployment" -> "emr-serverless",
      "spark.applicationId" -> "00fexampleapp",
      "spark.applicationArtifactSha256" -> s"sha256:$hex"
    )
    assertEquals(withArtifact, expected)
    assertEquals(RunCollaborationAnalysis.configHashOf(withArtifact), RecordedConfigHash)
    val noArtifact = parametersOf(emrRun, "yarn", Some("00fexampleapp"))
    assertEquals(noArtifact("spark.applicationArtifactSha256"), "not-supplied")
    assertEquals(RunCollaborationAnalysis.configHashOf(noArtifact), RecordedConfigHash)
  }
