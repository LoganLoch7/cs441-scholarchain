package scholarchain.hadoop.pipeline

import java.nio.charset.{Charset, StandardCharsets}
import java.nio.file.{Files, Path, Paths}

import scala.concurrent.duration.Duration
import scala.util.DynamicVariable

import scholarchain.core.id.{Hashing, RunId}
import scholarchain.hadoop.TestSupport

/** Seeds and helpers shared by the LocalJobRunner integration suites. */
object PipelineFixtures:
  val Timeout: Duration = Duration(5, "min")

  /** Snapshot labels of the committed samples (datasets manifest input ids). */
  val SampleSnapshot = "dblp-sparql-kdd2023"
  val OpenAlexSnapshot = "openalex-api-by-dblp-doi"
  val CrossrefSnapshot = "crossref-api-by-dblp-doi"
  val OrcidSnapshot = "orcid-api-minimised"
  val SampleSnapshotYear = 2026

  /** Pinned SHA-256 of the committed enrichment samples (datasets/checksums/SHA256SUMS). */
  val OpenAlexSha256 = "811c6cb1b5b9766520ca94abd9bee84c854f3e81e325530e97b75f30412e84d7"
  val CrossrefSha256 = "0ee26cf76938b8693041ca30bf521a7029817c671251a7994a665a68aecd334b"
  val OrcidSha256 = "efb123d125aa0fba2a021541a04bf942e60fb202ced6b73dd4513c397ddca5be"

  private def pinned(p: Path, sha: String): Path =
    require(Hashing.sha256Hex(Files.readAllBytes(p)) == sha, s"$p differs from its pinned SHA-256")
    p

  def datasetsRoot: Path = TestSupport.repoRoot.resolve("datasets")

  def sparqlSeed(): DblpSparqlSeed =
    val root = datasetsRoot
    DblpSparqlSeed(
      root,
      pinned(
        root.resolve("samples/dblp/dblp-kdd2023-works.sparql.json"),
        TestSupport.SampleWorksSha256
      ),
      pinned(
        root.resolve("samples/dblp/dblp-kdd2023-authorships.sparql.json"),
        TestSupport.SampleAuthorshipsSha256
      ),
      SampleSnapshot,
      SampleSnapshotYear
    )

  def sampleSources(): SourceSeed =
    val root = datasetsRoot
    SourceSeed(
      root,
      openalex = Some(
        pinned(root.resolve("samples/openalex/openalex-works-by-dblp-doi.json"), OpenAlexSha256) ->
          OpenAlexSnapshot
      ),
      crossref = Some(
        pinned(root.resolve("samples/crossref/crossref-works-by-dblp-doi.json"), CrossrefSha256) ->
          CrossrefSnapshot
      ),
      orcid = Some(
        pinned(root.resolve("samples/orcid/orcid-minimised.json"), OrcidSha256) -> OrcidSnapshot
      )
    )

  /** An XML seed for a fixture or generated file below `root`. */
  def xmlSeed(
      root: Path,
      file: Path,
      snapshot: String,
      charset: Charset = StandardCharsets.ISO_8859_1,
      withDtd: Boolean = true
  ): DblpXmlSeed =
    val dtd = Option.when(withDtd)(
      TestSupport.fixture("synthetic-entities.dtd") -> TestSupport.SyntheticDtdSha256
    )
    DblpXmlSeed(root, file, snapshot, 2025, charset, dtd)

  /** Fixture XML seeds read from the test resources directory (the input root). */
  def fixtureSeed(name: String, snapshot: String): DblpXmlSeed =
    val root = TestSupport.resource("fixtures")
    // `name` is relative to the fixtures root (for example "dblp/basic.xml")
    xmlSeed(root, TestSupport.resource("fixtures/" + name), snapshot)

  /** The run control of the current test (set by [[BoundedSuite]] on its worker thread). */
  val currentControl: DynamicVariable[RunControl] = new DynamicVariable(RunControl())

  def run(
      seed: DblpSeed,
      outputRoot: Path,
      settings: PipelineSettings = TestSupport.settings,
      runId: RunId = RunId.fresh(),
      sources: Option[SourceSeed] = None,
      derivedRunId: RunId = RunId.fresh(),
      control: RunControl = currentControl.value
  ): PipelineResult =
    LocalPipeline.run(
      PipelineRequest(
        settings,
        seed,
        sources,
        outputRoot,
        runId,
        derivedRunId,
        TestSupport.CodeRevision,
        control
      )
    )

  /** Where the real-sample evidence runs are kept (module target; never deleted by tests). */
  def sampleRunRoot: Path = Paths.get("target", "sample-runs").toAbsolutePath.normalize

  def lines(r: PipelineResult, job: PipelineJob, ds: Dataset): Vector[String] =
    LocalPipeline.partFiles(r.datasetDir(job, ds)).flatMap(LocalPipeline.lines)

  def withLimits(f: HadoopLimits => HadoopLimits): PipelineSettings =
    val s = TestSupport.settings
    s.copy(limits = f(s.limits))
