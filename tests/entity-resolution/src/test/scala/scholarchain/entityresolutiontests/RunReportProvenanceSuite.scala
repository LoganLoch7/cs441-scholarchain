package scholarchain.entityresolutiontests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.core.json.ScholarJson
import scholarchain.entityresolution.resolve.{RunOutputs, RunReport, RunResolution}
import scholarchain.entityresolutiontests.ErKit.*

// Records closeout E1 (errata round R2): the run report written by a real RunResolution run, for
// both kinds, never claims blindness, independence, absence of tuning or absence of labels in its
// threshold status or notes; it states what the run reads (RunOutputs.InputScope) and points to
// the calibration / exposure history (RunOutputs.ExposureHistoryRef). Synthetic records only;
// temp directories only.
class RunReportProvenanceSuite extends munit.FunSuite:
  private val names = Vector("Ola Report" -> noIds, "Per Report" -> noIds)
  private val title = "Run Report Provenance Paper"

  private val data = Data(
    Vector(dblpWork("conf/et/Rp1", title, None, names)),
    sourceWorks = Vector(oaWork("W9400000001", title, None, names)),
    candidatePairs = Vector("dblp:conf/et/Rp1" -> "openalex:W9400000001")
  )

  private lazy val runDirs: (Path, Path) =
    writeRuns(Files.createTempDirectory("et-report-runs"), data)

  // SPEC 27.11: the threshold set in force is p0r12
  private def conf(kind: String): Path =
    policyFile(s"er-resolution-v1.p0r12.${kind.toLowerCase}.conf")

  private def report(kind: String, runId: String): (RunReport, String) =
    val out = Files.createTempDirectory("et-report-out").resolve(kind.toLowerCase)
    val args = Vector(
      "--kind",
      kind,
      "--config",
      conf(kind).toString,
      "--out",
      out.toString,
      "--code-revision",
      codeRevision,
      "--run-id",
      runId,
      "--created-at",
      "2026-11-11T09:00:00Z",
      runDirs._1.toString,
      runDirs._2.toString
    )
    val r = RunResolution.run(args)
    assert(r.isRight, s"$kind: $r")
    val text = new String(Files.readAllBytes(out.resolve(RunOutputs.ReportFile)), UTF_8)
    (ScholarJson.read[RunReport](text), text)

  private val runs = Vector(
    "RESEARCHER" -> "run-e3333333-3333-4333-8333-333333333333",
    "WORK" -> "run-e4444444-4444-4444-8444-444444444444"
  )

  // claims the report must never make (case-insensitive)
  private val forbidden = Vector("no labels exist", "never tuned", "blind", "independent holdout")

  // any wording that says labels are absent (case-insensitive)
  private val absence = Vector(
    "no labels? (exists?|were|are|is)".r,
    "labels? (do|does|did) not exist".r,
    "without (any )?labels".r,
    "there (are|were) no labels".r
  )

  test("the written run report makes no blindness, tuning or label-absence claim (both kinds)") {
    assert(RunOutputs.InputScope.nonEmpty && RunOutputs.ExposureHistoryRef.nonEmpty)
    runs.foreach { (kind, runId) =>
      val (rep, raw) = report(kind, runId)
      assertEquals(rep.entityKind.toString, kind)
      val fields = ("thresholdStatus" -> rep.thresholdStatus) +:
        rep.notes.zipWithIndex.map((n, i) => s"notes[$i]" -> n)
      fields.foreach { (name, value) =>
        val low = value.toLowerCase
        forbidden.foreach(f => assert(!low.contains(f), s"$kind $name contains '$f': $value"))
        absence.foreach(p =>
          assert(p.findFirstIn(low).isEmpty, s"$kind $name claims labels are absent: $value")
        )
      }
      // (2) what the run reads, and where the calibration / exposure history is recorded
      assert(rep.thresholdStatus.contains(RunOutputs.InputScope), s"$kind: ${rep.thresholdStatus}")
      assert(
        rep.thresholdStatus.contains(RunOutputs.ExposureHistoryRef),
        s"$kind: ${rep.thresholdStatus}"
      )
      assert(rep.notes.exists(_.contains(RunOutputs.InputScope)), s"$kind: ${rep.notes}")
      assert(rep.notes.exists(_.contains(RunOutputs.ExposureHistoryRef)), s"$kind: ${rep.notes}")
      // the parsed fields are the ones on disk
      assert(raw.contains(RunOutputs.ExposureHistoryRef), s"$kind: not in the written report")
    }
  }
