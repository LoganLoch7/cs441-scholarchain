package scholarchain.spark.independent

/** c5 (HA8) run-level independent checks:
  *   - AQE-off: the HA6 hub fixture ([[HubFixture]], D = 2000, E = 3000) run with
  *     `spark.sql.adaptive.enabled = false` and `spark.sql.autoBroadcastJoinThreshold = -1` equals
  *     the same fixture run with adaptive execution on, by LOGICAL ROWS of all tables
  *     ([[CompareLogicalRows]]); both runs pass the gate. This exercises every cut/checkpoint site
  *     the pipeline reaches, not only the ones of the module-local AQE-off suite.
  *   - CompareLogicalRows `ignoreInputRunIds`: two runs of fixture FI that differ ONLY in their
  *     parent run IDs (and so in `provenance.inputRunIds`) are NOT equal by default and equal with
  *     the option; the line projection itself is checked on hand-built lines.
  * Session settings are restored after each run.
  */
class C5RunsSuite extends IndependentSparkSuite:
  private def withConf[A](settings: Vector[(String, String)])(body: => A): A =
    val previous = settings.map((k, _) => k -> spark.conf.getOption(k))
    try
      settings.foreach((k, v) => spark.conf.set(k, v))
      body
    finally previous.foreach((k, v) => v.fold(spark.conf.unset(k))(x => spark.conf.set(k, x)))

  private val AqeOn = Vector("spark.sql.adaptive.enabled" -> "true")
  private val AqeOff = Vector(
    "spark.sql.adaptive.enabled" -> "false",
    "spark.sql.autoBroadcastJoinThreshold" -> "-1"
  )

  private lazy val hub = HubFixture.generate(HubFixture.Default)
  private lazy val hubParams = HubFixture.params(communityCap = 10)
  private lazy val hubOn: RunOutput = withConf(AqeOn)(
    runAnalysis(hub.fixture, hubParams, "c5-hub-aqe-on", Fixtures.runId(7301L))
  )
  private lazy val hubOff: RunOutput = withConf(AqeOff)(
    runAnalysis(hub.fixture, hubParams, "c5-hub-aqe-off", Fixtures.runId(7302L))
  )

  test("C5 AQE off (adaptive false, broadcast -1): hub run equals the AQE-on run by logical rows") {
    val before = (
      spark.conf.getOption("spark.sql.adaptive.enabled"),
      spark.conf.getOption("spark.sql.autoBroadcastJoinThreshold")
    )
    val on = hubOn
    val off = hubOff
    assertEquals(on.exitCode, 0, on.gateReasons.mkString("; "))
    assertEquals(off.exitCode, 0, off.gateReasons.mkString("; "))
    val report = tmpRoot.resolve("c5-hub-aqe-compare.json")
    assertEquals(CompareLogicalRows.compareRuns(spark, on.out, off.out, report), 0)
    val doc = ujson.read(java.nio.file.Files.readString(report))
    assertEquals(doc("allEqual").bool, true)
    // repair-01: every one of the 37 exported tables (structure tables included) is compared
    assertEquals(doc("tables").arr.map(_("table").str).toSet, ExportEvidence.Codecs.keySet)
    doc("tables").arr.foreach { t =>
      assertEquals(t("mode").str, "lines", t.toString)
      assertEquals(t("comparison")("equal").bool, true, t.toString)
    }
    // the evidence of each run verifies on its own, too
    assertEquals(ExportEvidence.fileProblems(off), Vector.empty)
    // the oracle's hub degree holds in the AQE-off run
    val expected = HubFixture.expected(hub, hubParams)
    val hubRow = off
      .table("k_core")
      .where(org.apache.spark.sql.functions.col("researcherId") === HubFixture.hub)
      .collect()
      .toVector
    assertEquals(hubRow.map(R.lng(_, "degree")), Vector(expected.hubDegree.toLong))
    // withConf restored what this test set: adaptive is back to its captured value. The
    // broadcast threshold is also set by the code under test (the entry point sets -1 on the
    // session unless a system property configures it), so after the runs it is either the
    // captured value or the documented production value -1.
    assertEquals(spark.conf.getOption("spark.sql.adaptive.enabled"), before._1)
    val threshold = spark.conf.getOption("spark.sql.autoBroadcastJoinThreshold")
    assert(
      threshold == before._2 || threshold.contains("-1"),
      s"broadcast threshold $threshold is neither the captured ${before._2} nor -1"
    )
  }

  test("C5 CompareLogicalRows: inputRunIds removed from every provenance object, nothing else") {
    val line =
      """{"a":1,"provenance":{"step":"s","inputRunIds":["run-1"],"runId":"x"},""" +
        """"externalIds":[{"raw":"r","provenance":{"inputRunIds":["run-2"],"step":"t"}}],""" +
        """"inputRunIds":["kept"]}"""
    assertEquals(
      CompareLogicalRows.withoutInputRunIds(line),
      """{"a":1,"provenance":{"step":"s","runId":"x"},""" +
        """"externalIds":[{"raw":"r","provenance":{"step":"t"}}],"inputRunIds":["kept"]}"""
    )
  }

  private lazy val fiA: RunOutput =
    runAnalysis(FI.fixture, FI.params, "c5-fi-parents-a", Fixtures.runId(7401L))
  private lazy val fiB: RunOutput = runAnalysis(
    FI.fixture.copy(runSeed = FI.fixture.runSeed + 2),
    FI.params,
    "c5-fi-parents-b",
    Fixtures.runId(7402L)
  )

  test("C5 CompareLogicalRows ignoreInputRunIds: parent-run-only differences; default unchanged") {
    val (a, b) = (fiA, fiB)
    assertNotEquals(
      a.runManifest("parentRunIds").arr.map(_.str).toVector,
      b.runManifest("parentRunIds").arr.map(_.str).toVector
    )
    // default (unchanged behaviour): the parent run IDs make rows differ
    val strict = tmpRoot.resolve("c5-fi-strict.json")
    assertEquals(CompareLogicalRows.compareRuns(spark, a.out, b.out, strict), 3)
    val sd = ujson.read(java.nio.file.Files.readString(strict))
    assert(!sd.obj.contains("ignoreProvenanceInputRunIds"))
    assert(sd("tables").arr.exists(t => t("mode").str == "lines" && !t("comparison")("equal").bool))
    // with the option every table is equal
    val relaxed = tmpRoot.resolve("c5-fi-relaxed.json")
    val code =
      CompareLogicalRows.compareRuns(spark, a.out, b.out, relaxed, ignoreInputRunIds = true)
    val rd = ujson.read(java.nio.file.Files.readString(relaxed))
    assertEquals(code, 0, ujson.write(rd("tables"), indent = 2).take(4000))
    assertEquals(rd("ignoreProvenanceInputRunIds").bool, true)
    rd("tables").arr.foreach { t =>
      assertEquals(t("mode").str, "lines-without-inputRunIds", t.toString)
    }
  }
