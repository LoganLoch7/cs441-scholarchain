package scholarchain.spark

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.core.enums.{AffiliationOutcome, CounterpartOutcome, RawAffiliationExclusion}
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.{ExportManifestV2, SparkRunParameters}
import scholarchain.core.provenance.RunManifest
import scholarchain.spark.jobs.Upstream
import scholarchain.spark.output.Export

/** Review round 6, finding 1 (HA8): the AQE-off cache defect fixed in c4 (`SparkSchemas.conform`,
  * CutOrderingSuite) had no END-TO-END guard. Here the real entry point runs the whole pipeline and
  * export (every `Common.cut` frame reused, `Enrichment.edgesV2`, Validation, the Parquet writer,
  * the read-back cross-check) with `spark.sql.adaptive.enabled=false` and
  * `spark.sql.autoBroadcastJoinThreshold=-1` set explicitly, and compares the logical content of
  * every table (rows, logical-content-v2 digest) with the same run under adaptive execution on.
  * Before the c4 fix this configuration failed with "key not found" in
  * `InMemoryRelation.withOutput` (records 37/38). The same comparison covers `--er-link-run`, plus
  * its manifest, counters and input defects.
  */
class AqeOffEndToEndSuite extends SparkSuite:
  private def spark = TestSpark.spark
  private val AdaptiveKey = "spark.sql.adaptive.enabled"
  private val BroadcastKey = RunCollaborationAnalysis.AutoBroadcastKey
  private val RunIdArg = "run-77777777-7777-4777-8777-777777777777"

  private def withSettings[A](settings: (String, String)*)(body: => A): A =
    val previous = settings.map((k, _) => k -> spark.conf.getOption(k))
    try
      settings.foreach((k, v) => spark.conf.set(k, v))
      body
    finally previous.foreach((k, v) => v.fold(spark.conf.unset(k))(x => spark.conf.set(k, x)))

  private def args(inputs: Map[String, Path], out: Path, extra: Vector[String]): Vector[String] =
    val pairs = TestSpark.newDir("aqe-pairs-").resolve("pairs.txt")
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
      "--max-pair-expansion-team-size" -> "10",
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
      "--checkpoint-dir" -> TestSpark.newDir("aqe-ckpt-").toString,
      "--master" -> "local[2]",
      "--run-id" -> RunIdArg,
      "--created-at" -> "2026-11-15T00:00:00Z"
    ).flatMap((k, v) => Vector(k, v)) ++ extra

  /** One entry-point run under `adaptive`; returns (exit code, output directory). */
  private def run(
      inputs: Map[String, Path],
      adaptive: Boolean,
      extra: Vector[String] = Vector()
  ): (Int, Path) =
    val out = TestSpark.newDir("aqe-out-").resolve("run")
    withSettings(AdaptiveKey -> adaptive.toString, BroadcastKey -> "-1") {
      val code = RunCollaborationAnalysis.run(args(inputs, out, extra))
      // the entry point leaves both settings as configured: the run really ran that way
      assertEquals(spark.conf.get(AdaptiveKey), adaptive.toString)
      assertEquals(spark.conf.get(BroadcastKey), "-1")
      (code, out)
    }

  private def read[T](p: Path)(using RecordCodec[T]): T =
    Wire.decode[T](Files.readString(p, UTF_8).trim).fold(e => fail(e.toString), identity)

  private def manifest(out: Path) = read[ExportManifestV2](out.resolve("export-manifest.json"))

  /** Logical content per table: (rows, digest version, logical-content-v2 digest). */
  private def logical(out: Path): Map[String, (Long, String, String)] =
    manifest(out).tables
      .map(t => t.tableName -> (t.rowCount, t.logicalContentDigestVersion, t.logicalContentDigest))
      .toMap

  private def stageCounts(out: Path): Map[String, Long] =
    spark.read
      .parquet(out.resolve(s"run_id=$RunIdArg/stage_count").toString)
      .where(org.apache.spark.sql.functions.col("windowKey").isNull)
      .select("counter", "value")
      .collect()
      .map(r => r.getString(0) -> r.getLong(1))
      .toMap

  test(
    "AQE OFF + broadcast disabled: the full pipeline and export succeed, and every table's logical " +
      "content equals the AQE-on run; without --er-link-run nothing upstream is read or written"
  ) {
    val root = TestSpark.newDir("aqe-inputs-")
    val inputs = E2EInputs.write(root)
    // projection and source works present on disk, but the run is NOT given --er-link-run
    U1.writeE2E(root, inputs)
    val (onCode, on) = run(inputs, adaptive = true)
    val (offCode, off) = run(inputs, adaptive = false)
    assertEquals((onCode, offCode), (0, 0))
    val (a, b) = (logical(on), logical(off))
    assertEquals(a.size, 37) // repair-01: the 34 earlier tables + 3 structure tables
    assertEquals(b, a)
    // the previously failing path is part of the run: graph-edge-v2 edges and their evidence
    assertEquals(b("affiliated_with")._1, 1L)
    assertEquals(b("affiliated_with_evidence")._1, 1L)
    // no --er-link-run: no upstream input listed, parameter, table, counter or convention
    val rm = read[RunManifest](off.resolve("_manifest/run-manifest.json"))
    assertEquals(rm.inputs.size, 7)
    assertEquals(rm.parentRunIds.size, 4)
    assert(!rm.parameters.keySet.exists(_.contains("erLink")), rm.parameters.keySet)
    assert(!rm.outputSchemaVersions.contains("authorship-affiliation-v1"))
    val files = Files.readAllLines(off.resolve("_manifest/input-files.sha256"), UTF_8).toString
    assert(!files.contains("source-work") && !files.contains("er-link"), files)
    assert(!stageCounts(off).keySet.exists(_.startsWith("decisionLink")))
    assert(!manifest(off).conventions.contains(Export.AuthorshipAffiliationConvention))
  }

  test(
    "--er-link-run end to end, AQE off and on: equal logical content; authorship_affiliation, " +
      "CounterpartOutcome and AffiliationOutcome counters, inputs hashed and recorded"
  ) {
    val root = TestSpark.newDir("aqe-link-inputs-")
    val inputs = E2EInputs.write(root, U1.fixture)
    val link = U1.writeE2E(root, inputs)
    val extra = Vector("--er-link-run", link.toString)
    val (onCode, on) = run(inputs, adaptive = true, extra)
    val (offCode, off) = run(inputs, adaptive = false, extra)
    assertEquals((onCode, offCode), (0, 0))
    val (a, b) = (logical(on), logical(off))
    assertEquals(a.size, 38) // repair-01: 37 + authorship_affiliation
    assertEquals(b, a)
    assertEquals(b("authorship_affiliation")._1, 5L)
    // run manifest: the projection run is a parent and its datasets are inputs
    val rm = read[RunManifest](off.resolve("_manifest/run-manifest.json"))
    assertEquals(SparkRunParameters.validateManifest(rm).filter(_.rejects), Vector.empty)
    assert(rm.parentRunIds.map(_.value).contains(U1.ErLinkRun), rm.parentRunIds)
    assertEquals(rm.inputs.size, 10)
    assertEquals(rm.parameters("spark.erLinkRunId"), U1.ErLinkRun)
    assert(rm.outputSchemaVersions.contains("authorship-affiliation-v1"))
    Seq("work-link", "source-ref-membership", "source-work").foreach(k =>
      assert(rm.inputs.exists(_.selection.exists(_.startsWith(s"dataset=$k;"))), k)
    )
    assert(rm.inputs.forall(_.checksum.startsWith("file-set-sha256-v1:")))
    val files = Files.readAllLines(off.resolve("_manifest/input-files.sha256"), UTF_8).toString
    assert(files.contains("er-link/work-link/part-00000.jsonl"), files)
    assert(files.contains("er-link/_manifest/run-manifest.json"), files)
    assert(files.contains("source-normalize/source-work/part-00000.jsonl"), files)
    // counters (U1 doc)
    val sc = stageCounts(off)
    Vector(
      CounterpartOutcome.JOINED -> 5L,
      CounterpartOutcome.ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE -> 2L,
      CounterpartOutcome.CONFLICTING -> 2L,
      CounterpartOutcome.NOT_JOINED_DIFFERENT_RESEARCHER -> 3L,
      CounterpartOutcome.NOT_LINKED_OTHER_DECISION -> 1L,
      CounterpartOutcome.INVALID_COUNTERPART -> 0L
    ).foreach((o, n) => assertEquals(sc(o.counter), n, o.counter))
    assertEquals(sc("matchDecisionLinksJoined"), 5L)
    Vector(
      AffiliationOutcome.MATCHED_BY_IDENTIFIER -> 4L,
      AffiliationOutcome.UNMATCHED_RAW_STRING_ONLY -> 1L,
      AffiliationOutcome.NO_AFFILIATION_DATA -> 1L,
      AffiliationOutcome.SOURCE_WORK_NOT_LINKED -> 2L,
      AffiliationOutcome.SOURCE_WORK_LINK_NOT_ACCEPTED -> 1L
    ).foreach((o, n) => assertEquals(sc(o.counter), n, o.counter))
    assertEquals(sc(AffiliationOutcome.ResearcherUnresolvedRowsCounter), 3L)
    // c13: U1 has no invalid raw string; the new outcome and exclusion counters are reported as 0
    (Vector(
      AffiliationOutcome.ONLY_INVALID_RAW_STRINGS.counter,
      RawAffiliationExclusion.ExcludedStringsCounter,
      Upstream.AuthorshipsWithExcludedRawStringsCounter
    ) ++ RawAffiliationExclusion.values.toVector.map(_.counter))
      .foreach(n => assertEquals(sc.get(n), Some(0L), n))
    assert(manifest(off).conventions.contains(Export.AuthorshipAffiliationConvention))
    val summary = ujson.read(Files.readString(off.resolve("run-summary.json")))
    assertEquals(summary("gatePassed").bool, true)
  }

  test(
    "c13 (HA35): --er-link-run with raw affiliation strings that fail the rawAffiliation rule " +
      "(blank, CR/LF, U+0096, 2049 chars): the entry point no longer aborts; exclusions counted"
  ) {
    val root = TestSpark.newDir("aqe-link-invalid-raw-")
    val inputs = E2EInputs.write(root, U1.fixture)
    val link = U1.writeE2E(root, inputs, works = U2.sourceWorks)
    val (code, off) = run(inputs, adaptive = false, Vector("--er-link-run", link.toString))
    // before c13: authorship-affiliation-v1 could not be built from verified inputs (nonzero)
    assertEquals(code, 0)
    assertEquals(logical(off)("authorship_affiliation")._1, 6L)
    val sc = stageCounts(off)
    Vector(
      AffiliationOutcome.MATCHED_BY_IDENTIFIER.counter -> 2L,
      AffiliationOutcome.UNMATCHED_RAW_STRING_ONLY.counter -> 2L,
      AffiliationOutcome.NO_AFFILIATION_DATA.counter -> 1L,
      AffiliationOutcome.SOURCE_WORK_NOT_LINKED.counter -> 2L,
      AffiliationOutcome.SOURCE_WORK_LINK_NOT_ACCEPTED.counter -> 1L,
      AffiliationOutcome.ONLY_INVALID_RAW_STRINGS.counter -> 1L,
      RawAffiliationExclusion.ExcludedStringsCounter -> 10L,
      Upstream.AuthorshipsWithExcludedRawStringsCounter -> 3L,
      RawAffiliationExclusion.BLANK.counter -> 5L,
      RawAffiliationExclusion.TOO_LONG.counter -> 2L,
      RawAffiliationExclusion.CONTROL_CHARACTER.counter -> 4L,
      RawAffiliationExclusion.UNCLASSIFIED.counter -> 0L
    ).foreach((n, v) => assertEquals(sc.get(n), Some(v), n))
    val summary = ujson.read(Files.readString(off.resolve("run-summary.json")))
    assertEquals(summary("gatePassed").bool, true)
  }

  test("--er-link-run input defects: relative path exit 2; lineage or run mismatch exit 3") {
    val root = TestSpark.newDir("aqe-defect-inputs-")
    val inputs = E2EInputs.write(root, U1.fixture)
    val out0 = TestSpark.newDir("aqe-out-").resolve("run")
    assertEquals(
      RunCollaborationAnalysis.run(args(inputs, out0, Vector("--er-link-run", "relative/dir"))),
      2
    )
    // a projection whose manifest does not name both ER runs
    val wrongParents = U1.writeE2E(
      TestSpark.newDir("aqe-defect-a-"),
      inputs,
      parents = Seq(E2EInputs.ErResearcher)
    )
    val (c1, out1) = run(inputs, adaptive = true, Vector("--er-link-run", wrongParents.toString))
    assertEquals(c1, 3)
    assert(!Files.exists(out1.resolve("_manifest")), "nothing written")
    // membership rows naming another ER run than the given researcher run
    val wrongRun = U1.writeE2E(
      TestSpark.newDir("aqe-defect-b-"),
      inputs,
      members = Vector(U1.membership(F1.R(1), U1.author(U1.W1, 1), erRun = E2EInputs.ErWork))
    )
    val (c2, out2) = run(inputs, adaptive = true, Vector("--er-link-run", wrongRun.toString))
    assertEquals(c2, 3)
    assert(!Files.exists(out2.resolve("_manifest")), "nothing written")
    // review round 7, finding 1: the export's part files mix in rows produced by ANOTHER export
    // run with the same ER parents (manifest, parents, schemas and erRunIds all valid); the
    // unmixed export of the same fixture passes (exit 0, the previous test)
    val mixed = U1.writeE2E(
      TestSpark.newDir("aqe-defect-c-"),
      inputs,
      links = U1.workLinks.map(U1.producedBy(_, U1.OtherErLinkRun)),
      members = U1.memberships.take(1).map(U1.producedBy(_, U1.OtherErLinkRun)) ++
        U1.memberships.drop(1)
    )
    val err = java.io.ByteArrayOutputStream()
    val previousErr = System.err
    val (c3, out3) =
      try
        System.setErr(java.io.PrintStream(err, true, UTF_8))
        run(inputs, adaptive = true, Vector("--er-link-run", mixed.toString))
      finally System.setErr(previousErr)
    assertEquals(c3, 3)
    assert(!Files.exists(out3.resolve("_manifest")), "nothing written")
    assert(!Files.exists(out3.resolve("export-manifest.json")), "nothing claimed")
    val message = err.toString(UTF_8)
    assert(message.contains(s"${Upstream.ForeignWorkLinkRowsDefect}: 2"), message)
    assert(message.contains(s"${Upstream.ForeignMembershipRowsDefect}: 1"), message)
  }
