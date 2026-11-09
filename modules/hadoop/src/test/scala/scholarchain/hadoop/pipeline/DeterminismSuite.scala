package scholarchain.hadoop.pipeline

import java.nio.file.Files

import scholarchain.core.id.RunId
import scholarchain.hadoop.TestSupport

/** Repeated executions with different run IDs produce equivalent logical output (README Phase 4
  * gate), for every dataset of the ingestion and the derived run.
  *
  * Method (documented in JOBS.md): only the run-specific fields listed in [[LogicalOutput]] are
  * normalised; the derived run's `inputRunIds` go through the correspondence map
  * `ingestRunId(execution) -> <upstream-1>`; then (a) identical configuration -> identical
  * part-file names and identical normalised lines in file order, for every dataset; (b) a different
  * reducer count -> identical sorted multisets for every dataset except the three per-task
  * statistics datasets (`task-stats`: one line per map task, and the number of map tasks follows
  * the upstream part files; `block-stats` and `exact-group-stats`: one line per reduce task); their
  * merged, order-independent values (team maxima, LARGEST_BLOCK, group peaks) are compared instead.
  */
class DeterminismSuite extends BoundedSuite:

  private val out = TestSupport.tempDir("determinism-")

  private def execute(settings: PipelineSettings = TestSupport.settings): PipelineResult =
    PipelineFixtures.run(
      PipelineFixtures.sparqlSeed(),
      out,
      settings,
      sources = Some(PipelineFixtures.sampleSources())
    )

  private def all(r: PipelineResult): Vector[(PipelineJob, Dataset)] =
    (r.ingest.jobs ++ r.derived.jobs).flatMap(o => Dataset.of(o.job).map(o.job -> _))

  private def norm(r: PipelineResult, job: PipelineJob): LogicalOutput.Normalization =
    if job.ingestion then LogicalOutput.Normalization(r.ingest.layout.runId.value, Map.empty)
    else
      LogicalOutput.Normalization(
        r.derived.layout.runId.value,
        Map(r.ingest.layout.runId.value -> "<upstream-1>")
      )

  private lazy val a = execute()
  private lazy val b = execute()

  test("two executions with identical configuration: identical files and lines"):
    assertNotEquals(a.ingest.layout.runId, b.ingest.layout.runId)
    assertNotEquals(a.derived.layout.runId, b.derived.layout.runId)
    all(a).foreach { (j, d) =>
      val va = LogicalOutput.fileView(a.datasetDir(j, d), norm(a, j)).fold(e => fail(e), identity)
      val vb = LogicalOutput.fileView(b.datasetDir(j, d), norm(b, j)).fold(e => fail(e), identity)
      assertEquals(va, vb, s"${j.dirName}/${d.dirName}")
    }
    val digests = all(a).map { (j, d) =>
      val lines =
        LogicalOutput.multiset(a.datasetDir(j, d), norm(a, j)).fold(e => fail(e), identity)
      s"${j.dirName}/${d.dirName} ${lines.size} ${LogicalOutput.digest(lines)}"
    }
    println(digests.mkString("logical digests (execution A):\n", "\n", ""))

  test("a different reducer count changes only the partitioning, not the logical multisets"):
    val one = execute(PipelineFixtures.withLimits(_.copy(reducers = 1)))
    val perTask = Set(Dataset.Stats, Dataset.BlockStatsData, Dataset.ExactGroupStatsData)
    all(a).filterNot((_, d) => perTask(d)).foreach { (j, d) =>
      val ma = LogicalOutput.multiset(a.datasetDir(j, d), norm(a, j)).fold(e => fail(e), identity)
      val m1 =
        LogicalOutput.multiset(one.datasetDir(j, d), norm(one, j)).fold(e => fail(e), identity)
      assertEquals(m1, ma, s"${j.dirName}/${d.dirName}")
    }
    // per-task datasets: compare their order-independent merged values instead
    assertEquals(one.stats, a.stats, "merged task statistics (team maxima)")
    assertEquals(one.blockStats, a.blockStats, "merged block statistics (LARGEST_BLOCK)")
    assertEquals(one.groupStats, a.groupStats, "merged identifier-group statistics")
    val pairs =
      LocalPipeline.partFiles(one.datasetDir(PipelineJob.CoauthorPairExpansion, Dataset.Pair))
    assert(pairs.size <= 1)

  test("normalisation touches only the listed run fields and maps upstream run IDs"):
    val cur = "run-3f1c2a4e-8b7d-4c6a-9e5f-0123456789ab"
    val up = "run-0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
    val n = LogicalOutput.Normalization(cur, Map(up -> "<upstream-1>"))
    val line =
      s"""{"x":"$cur","provenance":{"inputRunIds":["$up"],"runId":"$cur"},"runId":"$cur"}"""
    assertEquals(
      LogicalOutput.normalizeLine(line, n),
      Right(
        s"""{"x":"$cur","provenance":{"inputRunIds":["<upstream-1>"],"runId":"<run>"},"runId":"<run>"}"""
      )
    )
    val foreign = s"""{"provenance":{"inputRunIds":[],"runId":"$up"}}"""
    assert(LogicalOutput.normalizeLine(foreign, n).isLeft, "a foreign run ID is an error")
    val unmapped = s"""{"provenance":{"inputRunIds":["$cur"],"runId":"$cur"}}"""
    assert(
      LogicalOutput.normalizeLine(unmapped, n).isLeft,
      "an unmapped upstream run ID is an error"
    )

class IdempotencySuite extends BoundedSuite:

  test("an existing run directory is refused and left untouched"):
    val out = TestSupport.tempDir("idempotency-")
    val runId = RunId.fresh()
    val first = PipelineFixtures.run(PipelineFixtures.sparqlSeed(), out, runId = runId)
    val manifest = Files.readAllBytes(first.layout.manifestFile)
    val report = Files.readAllBytes(first.layout.reportFile)
    intercept[RunDirectoryExists](
      PipelineFixtures.run(PipelineFixtures.sparqlSeed(), out, runId = runId)
    )
    assertEquals(Files.readAllBytes(first.layout.manifestFile).toVector, manifest.toVector)
    assertEquals(Files.readAllBytes(first.layout.reportFile).toVector, report.toVector)

  test("an existing derived run directory is refused before anything is written"):
    val out = TestSupport.tempDir("idempotency-derived-")
    val derived = RunId.fresh()
    val first = PipelineFixtures.run(PipelineFixtures.sparqlSeed(), out, derivedRunId = derived)
    val fresh = RunId.fresh()
    intercept[RunDirectoryExists](
      PipelineFixtures.run(
        PipelineFixtures.sparqlSeed(),
        out,
        runId = fresh,
        derivedRunId = derived
      )
    )
    assert(!Files.exists(OutputLayout(out, first.layout.snapshot, fresh).runRoot))
