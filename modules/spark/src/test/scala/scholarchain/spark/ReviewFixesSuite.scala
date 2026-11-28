package scholarchain.spark

import org.apache.spark.sql.Row
import org.apache.spark.sql.types.*

import scholarchain.core.enums.IntegrityCause
import scholarchain.core.model.PairReconciliation
import scholarchain.spark.output.{Export, Tables, ViolationCauseCount, ViolationCodeCount}
import scholarchain.spark.schema.SparkSchemas

/** A reconciliation record for gate tests: status and distinctPairSetsEqual from core, from the
  * four failing counts.
  */
object ReconFixture:
  def apply(
      onlyInCandidates: Long = 0,
      onlyInCanonical: Long = 0,
      repeats: Long = 0,
      dangling: Long = 0
  ): PairReconciliation =
    PairReconciliation(
      windowKey = None,
      candidatesTotal = 20,
      duplicateWorkLine = 0,
      unresolvedEndpoint = dangling,
      sameResearcher = 0,
      cappedWork = 0,
      eligible = 20 - dangling,
      eligibleDistinctTriples = 10,
      canonicalTriples = 10 - onlyInCandidates + onlyInCanonical,
      matchedTriples = 10 - onlyInCandidates,
      onlyInCandidates = onlyInCandidates,
      onlyInCanonical = onlyInCanonical,
      distinctPairSetsEqual =
        PairReconciliation.distinctPairSetsEqual(onlyInCandidates, onlyInCanonical),
      unexplainedRepeatedCandidates = repeats,
      danglingCandidates = dangling,
      worksNotExpandedByHadoop = 0,
      hadoopMaxPairExpansionTeamSize = 500,
      sparkMaxPairExpansionTeamSize = 4,
      status = PairReconciliation.statusFor(onlyInCandidates, onlyInCanonical, repeats, dangling),
      provenance = Prov.record(Params.ctx(), Steps.Reconciliation, None)
    )

/** Code review fixes that need no pipeline run: struct conformance by field name (F10), the
  * local-only master rule and the inventory digest argument (F8, F12), the gate (F11; per-code
  * reasons since HA2) and the effective status-store retention settings (round 2, minor 4).
  */
class ReviewFixesSuite extends SparkSuite:
  private def spark = TestSpark.spark

  test("conform rebuilds nested structs by field NAME (a reordered struct is not mis-assigned)") {
    val source = StructType(
      Seq(
        StructField(
          "provenance",
          StructType(Seq(StructField("runId", StringType), StructField("step", StringType)))
        ),
        StructField(
          "items",
          ArrayType(
            StructType(Seq(StructField("b", LongType), StructField("a", StringType)))
          )
        )
      )
    )
    val target = StructType(
      Seq(
        StructField(
          "provenance",
          StructType(Seq(StructField("step", StringType), StructField("runId", StringType)))
        ),
        StructField(
          "items",
          ArrayType(
            StructType(Seq(StructField("a", StringType), StructField("b", LongType)))
          )
        )
      )
    )
    val df = SparkSchemas.rowsToFrame(
      spark,
      Seq(Row(Row("run-x", "spark.step"), Seq(Row(7L, "seven"))), Row(null, Seq.empty)),
      source
    )
    val out = SparkSchemas.conform(df, target).collect().toVector
    val p = out.head.getStruct(0)
    assertEquals((p.getAs[String]("step"), p.getAs[String]("runId")), ("spark.step", "run-x"))
    val item = out.head.getSeq[Row](1).head
    assertEquals((item.getAs[String]("a"), item.getAs[Long]("b")), ("seven", 7L))
    assert(out(1).isNullAt(0), "a null struct stays null")
    val missing =
      StructType(Seq(StructField("provenance", StructType(Seq(StructField("x", StringType))))))
    intercept[IllegalArgumentException](SparkSchemas.conform(df, missing))
  }

  test("D8: only local masters are accepted") {
    Seq("local", "local[2]", "local[*]", "local[2,3]").foreach(m =>
      assert(RunCollaborationAnalysis.isLocalMaster(m), m)
    )
    Seq("yarn", "spark://h:7077", "k8s://x", "local-cluster[2,1,1024]", "local[]").foreach(m =>
      assert(!RunCollaborationAnalysis.isLocalMaster(m), m)
    )
  }

  private val baseArgs = Vector(
    "--ingest-run",
    "i",
    "--derive-run",
    "d",
    "--er-researcher-run",
    "r",
    "--er-work-run",
    "w",
    "--out",
    "o",
    "--code-revision",
    "4a9bcc3f151d4148df4db08f8fbdd3f22dd1df60",
    "--tree-state",
    "clean",
    "--windows",
    "all known years=2020-2021",
    "--max-pair-expansion-team-size",
    "4",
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
    "true"
  )

  test("arguments: a non-local --master and a malformed inventory digest are usage errors") {
    assert(RunCollaborationAnalysis.parseArgs(baseArgs).isRight)
    val yarn = RunCollaborationAnalysis.parseArgs(baseArgs ++ Vector("--master", "yarn"))
    assert(yarn.left.exists(_.exists(_.contains("D8"))), yarn)
    val inv = "ab" * 32
    val ok = RunCollaborationAnalysis.parseArgs(
      baseArgs ++ Vector("--code-inventory-sha256", s"sha256:$inv")
    )
    assertEquals(ok.map(_.codeInventorySha256), Right(Some(inv)))
    val bad =
      RunCollaborationAnalysis.parseArgs(baseArgs ++ Vector("--code-inventory-sha256", "xyz"))
    assert(bad.isLeft)
    assertEquals(RunCollaborationAnalysis.run(baseArgs ++ Vector("--master", "yarn")), 2)
  }

  test("arguments: --rows-per-file and --edge-evidence-representative-limit (default 8, 1..32)") {
    import scholarchain.core.model.SparkRunParameters
    def parse(extra: String*) = RunCollaborationAnalysis.parseArgs(baseArgs ++ extra)
    val defaults = parse().toOption.get.params
    assertEquals((defaults.rowsPerFile, defaults.edgeEvidenceRepresentativeLimit), (None, Some(8)))
    // the manifest keys: K always recorded, R only when given (absent = legacy layout)
    val keys = SparkRunParameters.toParameters(defaults)
    assertEquals(keys.get(SparkRunParameters.Keys.EdgeEvidenceRepresentativeLimit), Some("8"))
    assertEquals(keys.get(SparkRunParameters.Keys.RowsPerFile), None)
    val set = parse(
      "--rows-per-file",
      "1000",
      "--edge-evidence-representative-limit",
      "32"
    ).toOption.get.params
    assertEquals((set.rowsPerFile, set.edgeEvidenceRepresentativeLimit), (Some(1000L), Some(32)))
    assertEquals(
      SparkRunParameters.fromParameters(SparkRunParameters.toParameters(set)),
      Right(set)
    )
    Seq(
      Vector("--rows-per-file", "0"),
      Vector("--rows-per-file", "x"),
      Vector("--edge-evidence-representative-limit", "0"),
      Vector("--edge-evidence-representative-limit", "33")
    ).foreach(bad => assert(parse(bad*).isLeft, bad))
  }

  test("gate: any violation, rejected row or unexplained reconciliation gives exit 4") {
    import RunCollaborationAnalysis.{exitCode, gate}
    val one = Vector(ViolationCodeCount("DANGLING_ENDPOINT", 1, 1))
    assertEquals(exitCode(gate(Vector.empty, ReconFixture(), 0)), 0)
    assertEquals(gate(Vector.empty, ReconFixture(), 0).reasons, Vector.empty)
    assertEquals(exitCode(gate(one, ReconFixture(), 0)), 4)
    assertEquals(exitCode(gate(Vector.empty, ReconFixture(onlyInCanonical = 1), 0)), 4)
    assertEquals(exitCode(gate(Vector.empty, ReconFixture(), 2)), 4)
    assertEquals(
      gate(one, ReconFixture(), 2).reasons,
      Vector(
        "integrity violation DANGLING_ENDPOINT: 1 rows, 1 occurrences",
        "rows rejected by core validation"
      )
    )
  }

  test("gate reasons: one per code (ascending wire name, exact format), reconciliation, rejects") {
    import RunCollaborationAnalysis.{exitCode, gate}
    // deliberately unsorted input; a code with 0 rows is not listed
    val byCode = Vector(
      ViolationCodeCount("UNEXPLAINED_PAIR_DIFFERENCE", 2, 5),
      ViolationCodeCount("MENTION_IN_MULTIPLE_RESEARCHERS", 1, 1),
      ViolationCodeCount("COMMUNITY_UNCONVERGED", 3, 3),
      ViolationCodeCount("MALFORMED_REFERENCE", 1, 2),
      ViolationCodeCount("DANGLING_ENDPOINT", 0, 0)
    )
    val g = gate(byCode, ReconFixture(onlyInCandidates = 1, repeats = 4, dangling = 2), 7)
    assertEquals(
      g.reasons,
      Vector(
        "integrity violation COMMUNITY_UNCONVERGED: 3 rows, 3 occurrences",
        "integrity violation MALFORMED_REFERENCE: 1 rows, 2 occurrences",
        "integrity violation MENTION_IN_MULTIPLE_RESEARCHERS: 1 rows, 1 occurrences",
        "integrity violation UNEXPLAINED_PAIR_DIFFERENCE: 2 rows, 5 occurrences",
        "pair reconciliation UNEXPLAINED_DIFFERENCE: onlyInCandidates=1, onlyInCanonical=0, " +
          "unexplainedRepeatedCandidates=4, danglingCandidates=2",
        "rows rejected by core validation"
      )
    )
    assertEquals(exitCode(g), 4)
    // the reconciliation reason appears for each failing count on its own
    Seq(
      (
        ReconFixture(onlyInCanonical = 3),
        "onlyInCandidates=0, onlyInCanonical=3, unexplainedRepeatedCandidates=0, " +
          "danglingCandidates=0"
      ),
      (
        ReconFixture(repeats = 2),
        "onlyInCandidates=0, onlyInCanonical=0, unexplainedRepeatedCandidates=2, " +
          "danglingCandidates=0"
      ),
      (
        ReconFixture(dangling = 5),
        "onlyInCandidates=0, onlyInCanonical=0, unexplainedRepeatedCandidates=0, " +
          "danglingCandidates=5"
      )
    ).foreach { (r, counts) =>
      assertEquals(
        gate(Vector.empty, r, 0).reasons,
        Vector(s"pair reconciliation UNEXPLAINED_DIFFERENCE: $counts")
      )
    }
  }

  test(
    "per-code and per-(code, cause) summaries aggregate the frame (rows, sum of count, ordered)"
  ) {
    val ctx = Params.ctx()
    val w = Params.Y2020.windowKey.value
    def v(cause: IntegrityCause, subject: String, n: Long) =
      val window = Option.when(cause == IntegrityCause.COMMUNITIES_UNCONVERGED)(w)
      val s = Option.when(window.isEmpty)(subject)
      val scope = Option.when(cause == IntegrityCause.INVARIANTS_DANGLING_REFERENCE)("t.c")
      scholarchain.spark.jobs.Common.violation(ctx, cause, window, scope, s, n, "fixture")
    val frame = SparkSchemas.recordsToFrame(
      spark,
      Vector(
        v(IntegrityCause.RECONCILIATION_ONLY_IN_CANONICAL, Ids.work(1), 3),
        v(IntegrityCause.RECONCILIATION_DANGLING_CANDIDATE, Ids.work(1), 2),
        v(IntegrityCause.RECONCILIATION_UNEXPLAINED_REPEAT, Ids.work(1), 1),
        v(IntegrityCause.INVARIANTS_DANGLING_REFERENCE, Ids.work(2), 5),
        v(IntegrityCause.COMMUNITIES_UNCONVERGED, "-", 1)
      ),
      Tables.IntegrityViolationT.schema
    )
    assertEquals(
      Export.violationSummary(frame),
      Vector(
        ViolationCodeCount("COMMUNITY_UNCONVERGED", 1, 1),
        ViolationCodeCount("DANGLING_ENDPOINT", 2, 7),
        ViolationCodeCount("UNEXPLAINED_PAIR_DIFFERENCE", 2, 4)
      )
    )
    assertEquals(
      Export.causeSummary(frame),
      Vector(
        ViolationCauseCount("COMMUNITY_UNCONVERGED", "communities.unconverged", 1, 1),
        ViolationCauseCount("DANGLING_ENDPOINT", "invariants.dangling-reference", 1, 5),
        ViolationCauseCount("DANGLING_ENDPOINT", "reconciliation.dangling-candidate", 1, 2),
        ViolationCauseCount(
          "UNEXPLAINED_PAIR_DIFFERENCE",
          "reconciliation.only-in-canonical",
          1,
          3
        ),
        ViolationCauseCount(
          "UNEXPLAINED_PAIR_DIFFERENCE",
          "reconciliation.unexplained-repeat",
          1,
          1
        )
      )
    )
    assertEquals(Export.violationSummary(frame.limit(0)), Vector.empty)
  }

  test("partition directory unescape: %XX at the end, truncated and non-hex sequences") {
    import Export.unescape
    assertEquals(
      unescape("window%3Avalid-year-inclusive-v1%3A2020-2021"),
      "window:valid-year-inclusive-v1:2020-2021"
    )
    assertEquals(unescape("%3A"), ":") // a %XX that ends the string
    assertEquals(unescape("a%3A"), "a:")
    assertEquals(unescape("a%3a"), "a:") // lowercase hex
    assertEquals(unescape("a%3"), "a%3") // truncated: kept literally
    assertEquals(unescape("a%"), "a%")
    assertEquals(unescape("%zz1"), "%zz1") // not hex: kept literally
    assertEquals(unescape("%253A"), "%3A") // decoded once only
    assertEquals(unescape(""), "")
  }

  test("status-store retention is bounded (below Spark's defaults of 1000 executions/jobs)") {
    val d = StatusRetention.Defaults.toMap
    assert(d("spark.sql.ui.retainedExecutions").toInt <= 100)
    assert(d("spark.ui.retainedJobs").toInt <= 100 && d("spark.ui.retainedStages").toInt <= 100)
  }

  test(
    "effective retention: the build's -D values equal StatusRetention.Defaults and the live conf"
  ) {
    // The sbt-forked test JVM gets the retention keys as -D system properties from the build
    // (project/ScholarchainBuild.scala, sparkLocalFloor). Each must be PRESENT and EXACTLY equal
    // to the code's defaults, and the live session must carry the same values, so a change on
    // either side (build or code) fails here. A missing property fails; nothing is skipped.
    val keys = Vector(
      "spark.sql.ui.retainedExecutions",
      "spark.ui.retainedJobs",
      "spark.ui.retainedStages",
      "spark.ui.retainedTasks",
      "spark.ui.retainedDeadExecutors"
    )
    assertEquals(StatusRetention.Defaults.map(_._1).toVector, keys)
    val conf = spark.sparkContext.getConf
    StatusRetention.Defaults.foreach { (k, v) =>
      sys.props.get(k) match
        case None =>
          fail(s"$k is not supplied as a system property by the build (sparkLocalFloor -D$k=$v)")
        case Some(p) =>
          assertEquals(p, v, s"$k: build -D value differs from StatusRetention.Defaults")
      assertEquals(conf.getOption(k), Some(v), s"$k: live session configuration")
    }
  }

  test("plan strings: planStringUpdate sets the limit only without a system property") {
    import StatusRetention.{PlanStringLimit, planStringUpdate}
    assert(PlanStringLimit.toInt <= 1024 * 1024)
    // no system property: the limit is set unless the session already carries it
    assertEquals(planStringUpdate(None, None), Some(PlanStringLimit))
    assertEquals(planStringUpdate(None, Some("2147483632")), Some(PlanStringLimit))
    assertEquals(planStringUpdate(None, Some(PlanStringLimit)), None)
    // a system property is respected, whatever the session's value
    assertEquals(planStringUpdate(Some("1000"), None), None)
    assertEquals(planStringUpdate(Some("1000"), Some("1000")), None)
    assertEquals(planStringUpdate(Some(PlanStringLimit), None), None)
  }

  test("plan strings: boundPlanStrings applies both branches to a live session") {
    // the property lookup is passed explicitly, so no JVM-wide system property is touched
    val s = spark
    val key = StatusRetention.PlanStringKey
    val before = s.conf.getOption(key)
    try
      s.conf.unset(key)
      StatusRetention.boundPlanStrings(s, property = None)
      assertEquals(s.conf.getOption(key), Some(StatusRetention.PlanStringLimit))
      s.conf.unset(key)
      val unsetValue = s.conf.getOption(key) // Spark's registered default once unset
      assertNotEquals(unsetValue, Some(StatusRetention.PlanStringLimit))
      StatusRetention.boundPlanStrings(s, property = Some("1000"))
      assertEquals(s.conf.getOption(key), unsetValue, "a system property must be respected")
    finally before.fold(s.conf.unset(key))(v => s.conf.set(key, v))
  }

  test(
    "effective plan-string bound: the build's -D value equals PlanStringLimit and the live conf"
  ) {
    // The sbt-forked test JVM gets the key as a -D system property from the build
    // (project/ScholarchainBuild.scala, sparkLocalFloor). It must be PRESENT and EXACTLY equal to
    // StatusRetention.PlanStringLimit, and the live session must carry the same value. A missing
    // property fails; nothing is skipped.
    val key = StatusRetention.PlanStringKey
    val v = StatusRetention.PlanStringLimit
    sys.props.get(key) match
      case None =>
        fail(s"$key is not supplied as a system property by the build (sparkLocalFloor -D$key=$v)")
      case Some(p) =>
        assertEquals(p, v, s"$key: build -D value differs from StatusRetention.PlanStringLimit")
    assertEquals(spark.conf.getOption(key), Some(v), s"$key: live session configuration")
  }

  test("plan strings: SQL execution descriptions over nested persisted frames are bounded") {
    import org.apache.spark.scheduler.{SparkListener, SparkListenerEvent}
    import org.apache.spark.sql.execution.ExplainMode
    import org.apache.spark.sql.execution.ui.{
      SparkListenerSQLAdaptiveExecutionUpdate,
      SparkListenerSQLExecutionEnd,
      SparkListenerSQLExecutionStart
    }
    val s = spark
    val sc = s.sparkContext
    val key = StatusRetention.PlanStringKey
    val limit = StatusRetention.PlanStringLimit.toInt
    // the session carries the bound through SparkSuite (TestSpark); the production protection
    // (StatusRetention.boundPlanStrings, called by RunCollaborationAnalysis) is applied here too,
    // so this test exercises it directly. Regression control (review round 4, finding 6): with the
    // protection disabled (-Dspark.sql.maxPlanStringLength=2147483632 as a system property, which
    // boundPlanStrings respects) the description-length assertions below FAIL
    StatusRetention.boundPlanStrings(s)
    val marker = s"plan-string-probe-${System.nanoTime()}"
    val probeId = java.util.concurrent.atomic.AtomicLong(-1L)
    val ended = java.util.concurrent.CountDownLatch(1)
    val lengths = java.util.concurrent.ConcurrentLinkedQueue[(String, Int, Boolean)]()
    val listener = new SparkListener:
      override def onOtherEvent(e: SparkListenerEvent): Unit = e match
        case x: SparkListenerSQLExecutionStart if x.description == marker =>
          probeId.set(x.executionId)
          lengths.add(
            (
              "start",
              x.physicalPlanDescription.length,
              x.physicalPlanDescription.contains(" more characters")
            )
          )
        case x: SparkListenerSQLAdaptiveExecutionUpdate if x.executionId == probeId.get =>
          lengths.add(
            (
              "update",
              x.physicalPlanDescription.length,
              x.physicalPlanDescription.contains(" more characters")
            )
          )
        case x: SparkListenerSQLExecutionEnd if x.executionId == probeId.get => ended.countDown()
        case _                                                               => ()
    // each level joins the previous persisted frame with itself and is persisted, so the
    // formatted plan prints 2^levels copies of the innermost cached plan (as in Validation.check
    // over output tables built from persisted intermediates)
    val frames = scala.collection.mutable.ArrayBuffer[org.apache.spark.sql.DataFrame]()
    try
      var df = s.range(0, 4).toDF("id").persist()
      frames += df
      // 8 levels: large enough to exceed the limit, small enough that the unbounded control
      // (-Dspark.sql.maxPlanStringLength=2147483632) fails on the assertions below, not with an
      // OutOfMemoryError (10 levels unbounded exhausted the 1536 MiB test JVM, log s70c)
      for _ <- 1 to 8 do
        df = df.join(df, Seq("id")).persist()
        frames += df
      val previous = s.conf.get(key)
      val full =
        try
          s.conf.unset(key) // Spark's default: no truncation
          df.queryExecution.explainString(ExplainMode.fromString("formatted")).length
        finally s.conf.set(key, previous)
      println(s"plan-string probe: unbounded formatted plan $full chars, limit $limit")
      assert(full > 2 * limit, s"the probe plan ($full chars) must exceed the limit $limit")
      sc.addSparkListener(listener)
      sc.setJobDescription(marker)
      try assertEquals(df.count(), 4L)
      finally sc.setJobDescription(null)
      assert(ended.await(120, java.util.concurrent.TimeUnit.SECONDS), "no execution end event")
      val seen = scala.jdk.CollectionConverters.IterableHasAsScala(lengths).asScala.toVector
      assert(seen.exists(_._1 == "start"), seen.toString)
      seen.foreach { (kind, n, truncated) =>
        assert(n <= limit + 100, s"$kind description of $n chars exceeds the limit $limit")
        assert(truncated, s"$kind description of $n chars was not truncated")
      }
    finally
      sc.removeSparkListener(listener)
      frames.reverseIterator.foreach(_.unpersist(blocking = true))
  }
