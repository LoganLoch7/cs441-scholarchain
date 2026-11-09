package scholarchain.hadooptests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.util.Try

import scholarchain.core.id.{CodePointOrder, RunId}
import scholarchain.core.json.Wire
import scholarchain.core.provenance.RunManifest
import scholarchain.hadoop.pipeline.{Dataset, PipelineJob, PipelineResult, RunDirectoryExists}
import scholarchain.hadooptests.HtSupport.{RunA, RunB, RunC, partFiles, partLines}

// Determinism and idempotency on the SYNTHETIC mixed document (MixedDoc).
//   A and B: identical configuration, different run IDs -> identical part-file names and
//            identical normalised lines in file order (every dataset, task stats included);
//   A and C: 1 reducer and 1 split instead of 2 and 2 -> identical sorted multisets of normalised
//            lines (task stats excluded: one line per map task) and identical aggregated stats.
// Normalisation (RunScrub) replaces only provenance.runId, a top-level runId and inputRunIds via
// the correspondence map, which is empty here because a wave-1 run has no upstream run.
class DeterminismSuite extends BoundedSuite:

  private val doc = MixedDoc.build().doc
  private val Upstream: Map[String, String] = Map.empty

  private final case class Exec(run: RunId, out: Path, result: PipelineResult)

  private def execute(run: RunId, reducers: Int, split: Option[Long]): Exec =
    val in = HtSupport.writeInput(MixedDoc.FileName, doc, Some(Synth.EntityDtd.getBytes(UTF_8)))
    val s = HtSupport.settings(100, 500, HtSupport.limits(8192, reducers, split))
    val out = HtSupport.newTempDir("ht-out-det-")
    Exec(run, out, HtSupport.runXml(in, MixedDoc.Snapshot, UTF_8, s, run, out))

  private lazy val a: Try[Exec] = Try(execute(RunA, 2, HtSupport.halfSplit(doc.length)))
  private lazy val b: Try[Exec] = Try(execute(RunB, 2, HtSupport.halfSplit(doc.length)))
  private lazy val c: Try[Exec] = Try(execute(RunC, 1, None))

  private val jobs: Vector[PipelineJob] = Vector(
    PipelineJob.DblpXmlExtract,
    PipelineJob.PublicationTeam,
    PipelineJob.CoauthorPairExpansion
  )

  private val datasets: Vector[(PipelineJob, Dataset)] =
    jobs.flatMap(j => Dataset.of(j).map(d => (j, d)))

  private def dir(e: Exec, j: PipelineJob, d: Dataset): Path = e.result.dataset(j, d).path

  private def fileView(e: Exec, j: PipelineJob, d: Dataset): Vector[(String, Vector[String])] =
    partFiles(dir(e, j, d)).map { f =>
      f.getFileName.toString -> HtSupport.fileLines(f).map(RunScrub.line(_, e.run, Upstream))
    }

  private def multiset(e: Exec, j: PipelineJob, d: Dataset): Vector[String] =
    partLines(dir(e, j, d))
      .map(RunScrub.line(_, e.run, Upstream))
      .sorted(using CodePointOrder.ordering)

  bounded("the run directory is <outputRoot>/snapshot=<snapshot>/run=<runId>"):
    val e = a.get
    val expected = e.out.resolve("snapshot=dblp-synthetic-m").resolve("run=" + RunA.value)
    assertEquals(e.result.layout.runRoot, expected.toAbsolutePath.normalize)
    assert(Files.isRegularFile(expected.resolve("_manifest").resolve("run-manifest.json")))
    assert(Files.isRegularFile(expected.resolve("report").resolve("run-report.json")))

  bounded("identical configuration: identical part files and normalised lines in file order"):
    val (x, y) = (a.get, b.get)
    datasets.foreach { (j, d) =>
      val vx = fileView(x, j, d)
      assertEquals(fileView(y, j, d), vx, s"${j.dirName}/${d.dirName}")
    }
    val nonEmpty = datasets.count((j, d) => fileView(x, j, d).exists(_._2.nonEmpty))
    assert(nonEmpty >= 7, s"only $nonEmpty non-empty datasets compared")

  bounded("different reducers and splits: identical sorted multisets and aggregated stats"):
    val (x, z) = (a.get, c.get)
    datasets.filter(_._2 != Dataset.Stats).foreach { (j, d) =>
      assertEquals(multiset(z, j, d), multiset(x, j, d), s"${j.dirName}/${d.dirName}")
    }
    assertEquals(z.result.stats, x.result.stats)

  bounded("normalisation refuses a run ID that is not the execution's own"):
    val e = a.get
    val line = partLines(dir(e, PipelineJob.DblpXmlExtract, Dataset.Work)).head
    intercept[AssertionError](RunScrub.line(line, RunB, Upstream))

  bounded("re-running an existing run ID is refused and changes nothing"):
    val e = a.get
    val before = HtSupport.treeDigest(e.result.layout.runRoot)
    val in = HtSupport.writeInput(MixedDoc.FileName, doc, Some(Synth.EntityDtd.getBytes(UTF_8)))
    val s = HtSupport.settings(100, 500, HtSupport.limits(8192, 2, None))
    intercept[RunDirectoryExists](
      HtSupport.runXml(in, MixedDoc.Snapshot, UTF_8, s, RunA, e.out)
    )
    assertEquals(HtSupport.treeDigest(e.result.layout.runRoot), before)

  bounded("the manifest names the run, the code revision and the input checksum"):
    val e = a.get
    val m = Wire
      .decode[RunManifest](Files.readString(e.result.layout.manifestFile, UTF_8).trim)
      .fold(f => fail(f.mkString), identity)
    assertEquals(m.runId, RunA)
    assertEquals(m.codeRevision, HtSupport.CodeRevision)
    val input = m.inputs.find(_.uri == MixedDoc.FileName).getOrElse(fail("input not listed"))
    assertEquals(input.checksum, "sha256:" + HtSupport.sha256Hex(doc))
    assertEquals(input.snapshot, MixedDoc.Snapshot)
