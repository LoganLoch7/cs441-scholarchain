package scholarchain.entityresolution.resolve

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import scholarchain.core.id.Hashing
import scholarchain.core.json.Wire
import scholarchain.core.model.{CanonicalResearcher, MatchDecision}
import scholarchain.core.provenance.RunManifest
import scholarchain.entityresolution.eval.{Evaluation, FreezeFile, HeldOutLogEntry, Prediction}
import scholarchain.entityresolution.review.*
import scholarchain.entityresolution.review.ReviewFixtures.right

/** The entry point on synthetic run directories, and the evaluation tooling end-to-end on SYNTHETIC
  * labels (tests only; no labels file is ever written for er-review-v1).
  */
class EndToEndSuite extends munit.FunSuite:
  private val sha = "0123456789abcdef0123456789abcdef01234567"
  private val runR = "run-44444444-4444-4444-8444-444444444444"
  private val runW = "run-55555555-5555-4555-8555-555555555555"
  private val at = "2026-11-08T12:00:00Z"

  private def policyFile(name: String): Path =
    Vector(Paths.get("modules/entity-resolution/policy", name), Paths.get("policy", name))
      .find(Files.isRegularFile(_))
      .getOrElse(fail(s"policy file $name not found"))
  private lazy val confR = policyFile("er-resolution-v1.p0r12.researcher.conf")
  private lazy val confW = policyFile("er-resolution-v1.p0r12.work.conf")

  private lazy val runDirs: Vector[Path] =
    ReviewFixtures.writeRuns(Files.createTempDirectory("er-e2e-runs"))

  private def args(kind: String, conf: Path, out: Path, run: String): Vector[String] =
    Vector(
      "--kind",
      kind,
      "--config",
      conf.toString,
      "--out",
      out.toString,
      "--code-revision",
      sha,
      "--run-id",
      run,
      "--created-at",
      at,
      "--tree-state",
      "clean"
    ) ++ runDirs.map(_.toString)

  private def tmp(name: String): Path = Files.createTempDirectory("er-e2e").resolve(name)

  private lazy val outR: Path =
    val o = tmp("researcher")
    right(RunResolution.run(args("RESEARCHER", confR, o, runR)))
    o
  private lazy val outW: Path =
    val o = tmp("work")
    right(RunResolution.run(args("WORK", confW, o, runW)))
    o

  private def files(dir: Path): Vector[(String, Vector[Byte])] =
    val s = Files.walk(dir)
    try
      s.iterator()
        .asScala
        .filter(Files.isRegularFile(_))
        .toVector
        .map(p => dir.relativize(p).toString -> Files.readAllBytes(p).toVector)
        .sortBy(_._1)
    finally s.close()

  private def lines(p: Path): Vector[String] =
    new String(Files.readAllBytes(p), UTF_8).split("\n").toVector.filter(_.nonEmpty)

  test("a run writes every dataset create-only, read-only, through core codecs") {
    val names = files(outR).map(_._1).toSet
    Vector(
      "_manifest/run-manifest.json",
      "run-report.json",
      "match-decision/part-00000.jsonl",
      "accepted/part-00000.jsonl",
      "rejected/part-00000.jsonl",
      "unresolved/part-00000.jsonl",
      "conflict/part-00000.jsonl",
      "cluster-violation/part-00000.jsonl",
      "canonical-researcher/part-00000.jsonl",
      "identity-link/part-00000.jsonl",
      "researcher-cluster-member/part-00000.jsonl",
      "issued-researcher-id/part-00000.jsonl",
      "llm-adjudication/part-00000.jsonl",
      "operational-review-queue/part-00000.jsonl"
    )
      .foreach(n => assert(names(n), n))
    assert(files(outW).map(_._1).contains("work-cluster/part-00000.jsonl"))
    // permission bits (the build sandbox may run as a mapped root, which ignores them)
    val perms = Files.getPosixFilePermissions(outR.resolve("run-report.json")).asScala
    assert(!perms.exists(_.toString.endsWith("_WRITE")), perms.toString)
    val m = right(Wire.decode[RunManifest](lines(outR.resolve("_manifest/run-manifest.json")).head))
    assertEquals(m.runId.value, runR)
    assertEquals(m.parentRunIds.size, 2)
    assertEquals(m.parameters("er.thresholdStatus"), "PROVISIONAL")
    assertEquals(m.parameters("er.adjudicatorModelVersion"), "none-unavailable")
    val ds = lines(outR.resolve("match-decision/part-00000.jsonl")).map(l =>
      right(Wire.decode[MatchDecision](l))
    )
    assert(ds.nonEmpty)
    val parts = Vector("accepted", "rejected", "unresolved", "conflict")
      .map(n => lines(outR.resolve(s"$n/part-00000.jsonl")).size)
      .sum
    assertEquals(parts, ds.size)
    lines(outR.resolve("canonical-researcher/part-00000.jsonl")).foreach(l =>
      assert(Wire.decode[CanonicalResearcher](l).isRight)
    )
  }

  test("E1: the run report states what the run reads, not that no labels exist") {
    Vector(outR, outW).foreach { o =>
      val text = new String(Files.readAllBytes(o.resolve(RunOutputs.ReportFile)), UTF_8)
      val rep = scholarchain.core.json.ScholarJson.read[RunReport](text)
      // the false statements of b68059c are gone from the whole report
      Vector("no labels exist", "no labels exist and nothing was tuned", "not tuned on any label")
        .foreach(s => assert(!text.contains(s), s"$o: '$s' in run report"))
      assert(!text.toLowerCase.contains("blind"), s"$o: no blindness claim")
      assert(!text.toLowerCase.contains("independent holdout"), s"$o: no independence claim")
      // the accurate input-scope statement and the history reference are present
      assert(rep.thresholdStatus.startsWith("PROVISIONAL (p0r12): "), rep.thresholdStatus)
      assert(rep.thresholdStatus.contains(RunOutputs.InputScope), rep.thresholdStatus)
      assert(rep.thresholdStatus.contains(RunOutputs.ExposureHistoryRef), rep.thresholdStatus)
      val note = rep.notes.find(_.startsWith("thresholds and weights are PROVISIONAL (p0r12)"))
      assert(note.exists(_.contains(RunOutputs.InputScope)), rep.notes.toString)
      assert(note.exists(_.contains(RunOutputs.ExposureHistoryRef)), rep.notes.toString)
      assert(note.exists(_.contains("calibration and held-out labels exist")), rep.notes.toString)
    }
    Vector(
      "policy configuration file",
      "two input run directories",
      "issued-ID registry",
      "extra-identifier file",
      "LLM adapter configuration",
      "reads no label, evaluation review-queue, freeze or evaluation artifact"
    ).foreach(s => assert(RunOutputs.InputScope.contains(s), s))
    assertEquals(RunOutputs.ExposureHistoryRef, "SPEC.md section 27.12")
  }

  test("R2 errata: the p0r12 descriptor, its digests and its files are unchanged") {
    // records closeout R2 (SPEC.md section 27.12): wording-only errata keep threshold set p0r12.
    // The recorded p0r12 files, kind policy digests (runs r22/r23) and policy digest (freeze
    // 56a72a1f, r25) must still be reproduced by the current code.
    assertEquals(
      Hashing.sha256Hex(Files.readAllBytes(confR)),
      "b9e9db4b0111cab4665c7104eda3e6ce255a9925b3f3f95c1c11ddbf5b1bf4b5"
    )
    assertEquals(
      Hashing.sha256Hex(Files.readAllBytes(confW)),
      "7da7f09b05951b81ddd9c19ddc03a188438d6f64c7837fcc4faa6cc41625997d"
    )
    val lps = right(Evaluation.loadKinds(confR, confW))
    val kindDigests =
      lps.map(lp => PolicyDescriptor.ofLoaded(Vector(lp), "none-unavailable").digest)
    assertEquals(
      kindDigests.toSet,
      Set(
        "aeaee29cae6c531ae96262698593f489ca7fff55b32be4a22cd258a2bd1638ab",
        "28332c3f54fdec1f15875ec8ef0ea25cfc5e0ed15512a45136cb20ffd8304f11"
      )
    )
    assertEquals(
      PolicyDescriptor.ofLoaded(lps, "none-unavailable").digest,
      "314546561865f01b5f803d8e44ebb2f0cfc9ce86ab0df50a89ad895b6b60c9f4"
    )
    Vector(outR, outW).foreach { o =>
      val m = right(Wire.decode[RunManifest](lines(o.resolve(RunOutputs.ManifestFile)).head))
      assert(
        Set(
          "aeaee29cae6c531ae96262698593f489ca7fff55b32be4a22cd258a2bd1638ab",
          "28332c3f54fdec1f15875ec8ef0ea25cfc5e0ed15512a45136cb20ffd8304f11"
        ).contains(m.parameters("er.kindPolicyDigest")),
        m.parameters.toString
      )
    }
  }

  test("same inputs, run ID and time give byte-identical outputs") {
    val o = tmp("again")
    right(RunResolution.run(args("RESEARCHER", confR, o, runR)))
    assertEquals(files(o), files(outR))
  }

  test("outputs are immutable: a second run into a non-empty directory is refused") {
    assert(RunResolution.run(args("RESEARCHER", confR, outR, runR)).isLeft)
  }

  test("fail closed: wrong-kind config, mismatched blocking bounds, bad arguments") {
    assert(RunResolution.run(args("WORK", confR, tmp("x"), runW)).isLeft)
    val bad = Files.createTempFile("er-bad", ".conf")
    Files.write(
      bad,
      new String(Files.readAllBytes(confR), UTF_8)
        .replace("maxBlockSize = 200", "maxBlockSize = 100")
        .getBytes(UTF_8)
    )
    val r = RunResolution.run(args("RESEARCHER", bad, tmp("y"), runR))
    assert(r.left.exists(_.exists(_.contains("maxBlockSize"))), r.toString)
    assert(RunResolution.parseArgs(Vector("--kind", "RESEARCHER")).isLeft)
    assert(
      RunResolution.parseArgs(args("RESEARCHER", confR, tmp("z"), runR).updated(7, "abc")).isLeft
    )
  }

  test("the operational review queue holds every UNRESOLVED and CONFLICT decision") {
    val ds = lines(outR.resolve("match-decision/part-00000.jsonl")).map(l =>
      right(Wire.decode[MatchDecision](l))
    )
    val open =
      ds.filter(d => d.decision.toString == "UNRESOLVED" || d.decision.toString == "CONFLICT")
    val items = lines(outR.resolve("operational-review-queue/part-00000.jsonl"))
    assert(items.size >= open.size)
    open.foreach(d => assert(items.exists(_.contains(d.decisionId.value))))
  }

  // ------------------------------------------------------------------ evaluation tooling

  private lazy val queueDir: Path =
    val in = right(ReviewInputs.load(runDirs))
    val out = right(QueueBuilder.build(in))
    val d = tmp("queue")
    right(BuildReviewQueue.write(d, out))
    d
  private lazy val queue = right(LoadedQueue.load(queueDir))

  /** SYNTHETIC labels (tests only): a fixed rotation over SAME, DIFFERENT, UNSURE and a VERSION:
    * note, so every metric path is exercised.
    */
  private def labelsFile(split: ReviewSplit, versionWithSame: Boolean = false): Path =
    def q(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
    val rows = queue.pairs.filter(_.split == split).zipWithIndex.map { (p, i) =>
      val (label, unc, note) = i % 4 match
        case 0 => ("SAME", "1", "")
        case 1 => ("DIFFERENT", "1", "")
        case 2 => ("UNSURE", "3", "")
        case _ => (if versionWithSame then "SAME" else "UNSURE", "3", "VERSION: synthetic")
      val blank = Vector.fill(ReviewCsv.Header.size)("")
      blank
        .updated(0, p.reviewPairId)
        .updated(1, p.entityKind.toString)
        .updated(ReviewCsv.Header.indexOf("label"), label)
        .updated(ReviewCsv.Header.indexOf("uncertainty"), unc)
        .updated(ReviewCsv.Header.indexOf("reviewer"), "synthetic-test")
        .updated(ReviewCsv.Header.indexOf("reviewed_at"), "2026-11-09")
        .updated(ReviewCsv.Header.indexOf("notes"), note)
    }
    val text = ReviewCsv.Bom + (ReviewCsv.Header +: rows)
      .map(_.map(q).mkString(","))
      .mkString("\r\n") + "\r\n"
    val f = Files.createTempFile("er-synthetic-labels", ".csv")
    Files.write(f, text.getBytes(UTF_8))
    f

  test(
    "calibration: metrics, UNSURE and VERSION: handling, sweeps; only calibration labels are read"
  ) {
    val (rep, p) = right(
      Evaluation.calibrate(
        queueDir,
        labelsFile(ReviewSplit.CALIBRATION),
        Vector(outR, outW),
        tmp("cal.json")
      )
    )
    assert(Files.isRegularFile(p))
    assertEquals(rep.split, ReviewSplit.CALIBRATION)
    val all = rep.kinds.map(_.overall)
    val n = queue.pairs.count(_.split == ReviewSplit.CALIBRATION)
    assertEquals(all.map(_.pairs).sum, n)
    assertEquals(all.map(b => b.same + b.different + b.unsure + b.unlabelled).sum, n)
    assert(all.map(_.unsure).sum >= n / 2 - 1, "the rotation labels half of the rows UNSURE")
    // ER-5: VERSION: notes never change a label: the SAME-labelled VERSION: rows count as SAME
    val (repV, _) = right(
      Evaluation.calibrate(
        queueDir,
        labelsFile(ReviewSplit.CALIBRATION, versionWithSame = true),
        Vector(outR, outW),
        tmp("cal-version.json")
      )
    )
    val sameV = repV.kinds.map(_.overall.same).sum
    assertEquals(sameV, all.map(_.same).sum + n / 4, "VERSION: rows labelled SAME are SAME")
    all.foreach(b =>
      assertEquals(b.precision.denominator.toInt, b.truePositives + b.falsePositives)
    )
    assert(rep.sweeps.nonEmpty)
    assert(rep.falsePositives.size <= 10 && rep.falseNegatives.size <= 10)
    // zero denominators are undefined, never 0 or 1
    rep.kinds.flatMap(_.byPath).filter(_.decidedLabelled == 0).foreach { pb =>
      assertEquals(pb.precision.value, None)
      assert(pb.precision.undefined.nonEmpty)
    }
    // calibration tooling refuses a held-out file
    assert(
      Evaluation
        .calibrate(queueDir, labelsFile(ReviewSplit.HELD_OUT), Vector(outR, outW), tmp("c2.json"))
        .isLeft
    )
  }

  test("candidate-generation coverage is reported apart from classification") {
    val (rep, _) = right(
      Evaluation.calibrate(
        queueDir,
        labelsFile(ReviewSplit.CALIBRATION),
        Vector(outR, outW),
        tmp("cal3.json")
      )
    )
    rep.kinds.foreach { k =>
      val notGen = k.overall.confusion.find(_.prediction == Prediction.NOT_GENERATED).get
      val c = k.overall.candidateGenerationCoverage
      assertEquals(c.denominator.toInt, k.overall.same)
      if k.overall.same > 0 then assertEquals(c.numerator.toInt, k.overall.same - notGen.same)
    }
  }

  private lazy val calLabels: Path = labelsFile(ReviewSplit.CALIBRATION)
  private lazy val calReport: Path =
    val p = tmp("cal-freeze.json")
    right(Evaluation.calibrate(queueDir, calLabels, Vector(outR, outW), p))
    p

  private def freeze(
      model: String,
      out: Path,
      labels: Path = calLabels,
      report: Path = calReport,
      r: Path = confR
  ) =
    Evaluation.freeze(queueDir, r, confW, model, labels, report, "2026-11-09T00:00:00Z", out)

  /** `log` is ignored (ER-4, Major 3: the log is bound to the freeze file); kept so the call sites
    * show which tests used a fresh log directory, which no longer resets the repeat check.
    */
  private def heldOut(
      f: Path,
      out: Path,
      log: Path,
      held: Path = labelsFile(ReviewSplit.HELD_OUT),
      r: Path = confR,
      runs: Vector[Path] = Vector(outR, outW),
      cal: Path = calLabels,
      report: Path = calReport,
      ack: Option[String] = None
  ) =
    val _ = log
    Evaluation.evaluateHeldOut(queueDir, held, f, r, confW, cal, report, runs, out, ack)

  private def logDirOf(f: Path): Path = f.toAbsolutePath.getParent.toRealPath()

  test("ER-8 m7: report and freeze schemas are v4; v1-v3 forms are refused fail closed") {
    assertEquals(
      scholarchain.entityresolution.eval.EvaluationReport.Schema,
      "er-evaluation-report-v4"
    )
    assertEquals(FreezeFile.Schema, "er-policy-freeze-v4")
    val rep = new String(Files.readAllBytes(calReport), UTF_8)
    assert(rep.contains("\"er-evaluation-report-v4\""))
    // a calibration report of an older schema (same content otherwise) is refused by freeze
    Vector("er-evaluation-report-v3", "er-evaluation-report-v2").foreach { old =>
      val p = tmp(s"$old.json")
      Files.createDirectories(p.getParent)
      Files.write(p, rep.replace("\"er-evaluation-report-v4\"", s"\"$old\"").getBytes(UTF_8))
      val r = freeze("none-unavailable", tmp("old-rep-freeze.json"), report = p)
      assert(r.left.exists(_.exists(_.contains(old))), r.toString)
    }
    // a freeze file of an older schema is refused by the freeze reader
    val f = tmp("v4-freeze.json")
    right(freeze("none-unavailable", f))
    assert(Evaluation.readFreeze(f).isRight)
    val ff = new String(Files.readAllBytes(f), UTF_8)
    assert(ff.contains("\"er-policy-freeze-v4\""))
    val old = tmp("v3-freeze.json")
    Files.createDirectories(old.getParent)
    Files.write(
      old,
      ff.replace("\"er-policy-freeze-v4\"", "\"er-policy-freeze-v3\"").getBytes(UTF_8)
    )
    assert(Evaluation.readFreeze(old).isLeft)
  }

  test(
    "the freeze guard: held-out labels are read only under a freeze matching the current policy"
  ) {
    val f = tmp("freeze.json")
    val ff = right(freeze("none-unavailable", f))
    assertEquals(ff.record.policyVersion, "er-resolution-v1.p0r12")
    assertEquals(FreezeFile.Schema, "er-policy-freeze-v4")
    assertEquals(ff.treeStateSource, Some("attested-by-caller"))
    assertEquals(ff.heldOutLog, Some(logDirOf(f).resolve(HeldOutLogEntry.FileName).toString))
    assert(ff.code.exists(_.treeState == "clean"))
    assertEquals(ff.calibrationReportSha256, Some(Hashing.sha256Hex(Files.readAllBytes(calReport))))
    assert(freeze("none-unavailable", f).isLeft, "a freeze record is create-only")
    val log = tmp("log")
    val ok = heldOut(f, tmp("h.json"), log)
    assert(ok.isRight, ok.toString)
    val (rep, _) = right(ok)
    assertEquals(rep.freezeFileSha256, Some(Hashing.sha256Hex(Files.readAllBytes(f))))
    assertEquals(rep.repeatAcknowledgement, None)
    assertEquals(rep.treeStateSource, Some("attested-by-caller"))
    // a freeze for another model version does not match the current policy (its calibration
    // report was produced with none-unavailable, so the freeze itself is refused)
    assert(freeze("test-double-other-v1", tmp("freeze2.json")).isLeft)
    // a policy changed after the freeze cannot read held-out labels
    val changed = Files.createTempFile("er-changed", ".conf")
    Files.write(
      changed,
      new String(Files.readAllBytes(confR), UTF_8)
        .replace("acceptThreshold = 0.95", "acceptThreshold = 0.96")
        .getBytes(UTF_8)
    )
    assert(heldOut(f, tmp("h3.json"), tmp("log3"), r = changed).isLeft)
    // a missing or tampered freeze file refuses
    assert(heldOut(tmp("none.json"), tmp("h4.json"), tmp("log4")).isLeft)
    val tampered = tmp("t.json")
    Files.createDirectories(tampered.getParent)
    Files.write(
      tampered,
      new String(Files.readAllBytes(f), UTF_8)
        .replace("\"policy\": \"er-resolution-v1\"", "\"policy\": \"er-resolution-v9\"")
        .getBytes(UTF_8)
    )
    assert(heldOut(tampered, tmp("h5.json"), tmp("log5")).isLeft)
  }

  test("F3: freeze refuses labels that are not calibration labels of this queue") {
    val held = labelsFile(ReviewSplit.HELD_OUT)
    val r1 = freeze("none-unavailable", tmp("fz1.json"), labels = held)
    assert(r1.left.exists(_.exists(_.contains("belongs to"))), r1.toString)
    val r2 = freeze("none-unavailable", tmp("fz2.json"), labels = Paths.get("/dev/null"))
    assert(r2.isLeft, r2.toString)
    val headerOnly = Files.createTempFile("er-header-only", ".csv")
    Files.write(
      headerOnly,
      (ReviewCsv.Bom + ReviewCsv.Header.mkString(",") + "\r\n").getBytes(UTF_8)
    )
    val r3 = freeze("none-unavailable", tmp("fz3.json"), labels = headerOnly)
    assert(r3.left.exists(_.exists(_.contains("no label"))), r3.toString)
    // labels of the calibration split but another file than the report was produced from
    val other = labelsFile(ReviewSplit.CALIBRATION, versionWithSame = true)
    val r4 = freeze("none-unavailable", tmp("fz4.json"), labels = other)
    assert(r4.left.exists(_.exists(_.contains("SHA-256"))), r4.toString)
  }

  test("F3: freeze needs a calibration report of the same policy digest and labels") {
    // not a report
    val junk = Files.createTempFile("er-junk", ".json")
    Files.write(junk, "{}".getBytes(UTF_8))
    assert(freeze("none-unavailable", tmp("fz5.json"), report = junk).isLeft)
    // a report of another policy digest (edited) is refused
    val edited = Files.createTempFile("er-edited-report", ".json")
    val text = new String(Files.readAllBytes(calReport), UTF_8)
    val (rep, _) = right(
      Evaluation.calibrate(queueDir, calLabels, Vector(outR, outW), tmp("cal-again.json"))
    )
    Files.write(
      edited,
      text.replace(rep.policyDigest.get, "0" * 64).getBytes(UTF_8)
    )
    val r = freeze("none-unavailable", tmp("fz6.json"), report = edited)
    assert(r.left.exists(_.exists(_.contains("policy digest"))), r.toString)
    // the current configuration must reproduce the report's digest
    val changed = Files.createTempFile("er-changed2", ".conf")
    Files.write(
      changed,
      new String(Files.readAllBytes(confR), UTF_8)
        .replace("rejectThreshold = 0.10", "rejectThreshold = 0.11")
        .getBytes(UTF_8)
    )
    assert(freeze("none-unavailable", tmp("fz7.json"), r = changed).isLeft)
  }

  test("F3: held-out re-checks the calibration labels and report SHA-256 at evaluation time") {
    val f = tmp("freeze-sha.json")
    right(freeze("none-unavailable", f))
    val copy = Files.createTempFile("er-cal-copy", ".csv")
    Files.write(copy, Files.readAllBytes(calLabels))
    assert(heldOut(f, tmp("hs0.json"), tmp("logs0"), cal = copy).isRight, "same bytes pass")
    Files.write(copy, (new String(Files.readAllBytes(calLabels), UTF_8) + "\r\n").getBytes(UTF_8))
    val r = heldOut(f, tmp("hs1.json"), tmp("logs1"), cal = copy)
    assert(r.left.exists(_.exists(_.contains("calibration labels file changed"))), r.toString)
    val r2 = heldOut(f, tmp("hs2.json"), tmp("logs2"), report = junkCopy(calReport))
    assert(r2.left.exists(_.exists(_.contains("calibration report changed"))), r2.toString)
  }

  private def junkCopy(p: Path): Path =
    val c = Files.createTempFile("er-report-copy", ".json")
    Files.write(c, (new String(Files.readAllBytes(p), UTF_8) + " ").getBytes(UTF_8))
    c

  test("F3: every held-out evaluation is logged; a second one needs --acknowledge-repeat") {
    val f = tmp("freeze-log.json")
    right(freeze("none-unavailable", f))
    val log = logDirOf(f)
    right(heldOut(f, tmp("l1.json"), log))
    val entries = right(Evaluation.readLog(log))
    assertEquals(entries.size, 1)
    assertEquals(entries.head.sequence, 1)
    assertEquals(entries.head.freezeFileSha256, Hashing.sha256Hex(Files.readAllBytes(f)))
    // ER-4 Major 3: a fresh log directory does not reset the repeat check (the log is the
    // freeze's own)
    val again = heldOut(f, tmp("l2.json"), tmp("a-fresh-log-dir"))
    assert(again.left.exists(_.exists(_.contains("--acknowledge-repeat"))), again.toString)
    assert(!Files.exists(tmp("l2.json")))
    assert(heldOut(f, tmp("l3.json"), log, ack = Some("  ")).isLeft, "blank reason")
    val (rep, _) = right(heldOut(f, tmp("l4.json"), log, ack = Some("reviewer fixed row 7")))
    assert(rep.repeatAcknowledgement.exists(_.contains("REPEATED HELD-OUT EVALUATION")))
    assert(rep.notes.head.contains("reviewer fixed row 7"), "reported prominently (first note)")
    val after = right(Evaluation.readLog(log))
    assertEquals(after.map(_.sequence), Vector(1, 2))
    assertEquals(after(1).repeatAcknowledgement, Some("reviewer fixed row 7"))
    // a modified log refuses
    val lf = log.resolve(HeldOutLogEntry.FileName)
    lf.toFile.setWritable(true)
    Files.write(
      lf,
      new String(Files.readAllBytes(lf), UTF_8)
        .replace("\"sequence\":2", "\"sequence\":5")
        .getBytes(UTF_8)
    )
    assert(heldOut(f, tmp("l5.json"), log, ack = Some("x")).isLeft)
  }

  test("F4: held-out refuses runs of a dirty or unknown tree, other code or other inputs") {
    val f = tmp("freeze-code.json")
    right(freeze("none-unavailable", f))
    def runWith(extra: Vector[String], kind: String, conf: Path, run: String): Path =
      val o = tmp(s"r-$run")
      val a = args(kind, conf, o, run)
      right(RunResolution.run(a.patch(a.indexOf("--tree-state"), extra, 2)))
      o
    val dirtyR = runWith(Vector("--tree-state", "dirty"), "RESEARCHER", confR, runR)
    val r1 = heldOut(f, tmp("c1.json"), tmp("lc1"), runs = Vector(dirtyR, outW))
    assert(r1.left.exists(_.exists(_.contains("clean tree"))), r1.toString)
    val unknownR = runWith(Vector.empty, "RESEARCHER", confR, runR)
    assert(heldOut(f, tmp("c2.json"), tmp("lc2"), runs = Vector(unknownR, outW)).isLeft)
    // another code revision
    val otherRev = tmp("rev")
    val a = args("RESEARCHER", confR, otherRev, runR)
    right(RunResolution.run(a.updated(a.indexOf(sha), "f" * 40)))
    val r3 = heldOut(f, tmp("c3.json"), tmp("lc3"), runs = Vector(otherRev, outW))
    assert(r3.left.exists(_.exists(_.contains("code revision"))), r3.toString)
    // one run per kind is required
    assert(heldOut(f, tmp("c4.json"), tmp("lc4"), runs = Vector(outR)).isLeft)
    // the manifest records the code digest, the tree state and the extra-identifier digest
    val m = right(Wire.decode[RunManifest](lines(outR.resolve("_manifest/run-manifest.json")).head))
    assertEquals(m.parameters.get("er.treeState"), Some("clean"))
    assertEquals(m.parameters.get("er.codeDigest"), CodeIdentity.moduleCodeDigest().toOption)
    assertEquals(m.parameters.get("er.extraIdentifiersDigest"), Some(ExtrasDigest.Empty))
    assertEquals(m.parameters.get("blocking.maxBlockSize"), Some("200"))
  }

  // ------------------------------------------------------------------ ER-4 freeze hardening

  private def shaOf(p: Path): String = Hashing.sha256Hex(Files.readAllBytes(p))

  private lazy val runningCode: CodeIdentity = right(CodeIdentity.current(sha, "clean"))

  /** A HAND-WRITTEN freeze file (never produced by freeze()), bound to the log of its directory. */
  private def forge(
      labels: Path,
      report: Path,
      code: CodeIdentity = runningCode,
      bindLog: Boolean = true
  ): Path =
    val lps = right(Evaluation.loadKinds(confR, confW))
    val d = PolicyDescriptor.ofLoaded(lps, "none-unavailable")
    val f = tmp("forged.json")
    Files.createDirectories(f.getParent)
    val file = FreezeFile(
      FreezeFile.Schema,
      FrozenPolicy.Record(
        "er-resolution-v1.p0r12",
        d.digest,
        queue.manifest.queueVersion,
        shaOf(labels),
        "2026-11-09T00:00:00Z"
      ),
      d,
      Some(shaOf(report)),
      Some(code),
      Some(ExtrasDigest.Empty),
      Option.when(bindLog)(logDirOf(f).resolve(HeldOutLogEntry.FileName).toString),
      Some("attested-by-caller")
    )
    Files.write(f, scholarchain.core.json.ScholarJson.write(file, indent = 2).getBytes(UTF_8))
    f

  private def headerOnly: Path =
    val p = Files.createTempFile("er-header-only", ".csv")
    Files.write(p, (ReviewCsv.Bom + ReviewCsv.Header.mkString(",") + "\r\n").getBytes(UTF_8))
    p

  private def calibrationReportOf(labels: Path): Path =
    val p = tmp("cal-of.json")
    right(Evaluation.calibrate(queueDir, labels, Vector(outR, outW), p))
    p

  test("ER-4 Major 1: a hand-written freeze is refused unless every freeze precondition holds") {
    def sealedFor(f: Path, cal: Path, report: Path) =
      heldOut(f, tmp("forged-h.json"), tmp("x"), cal = cal, report = report)
    // control: a forged file that states exactly what freeze() would state is equivalent
    val ok = sealedFor(forge(calLabels, calReport), calLabels, calReport)
    assert(ok.isRight, ok.toString)
    // an empty (header-only) calibration file and a report that is not a report
    val junk = Files.createTempFile("er-junk-report", ".json")
    Files.write(junk, "{}".getBytes(UTF_8))
    val h0 = headerOnly
    val r1 = sealedFor(forge(h0, junk), h0, junk)
    assert(r1.isLeft, r1.toString)
    // the header-only file with a real calibration report of other labels
    val r2 = sealedFor(forge(h0, calReport), h0, calReport)
    assert(r2.left.exists(_.exists(_.contains("no label"))), r2.toString)
    assert(r2.left.exists(_.exists(_.contains("SHA-256 differs"))), r2.toString)
    // other calibration labels than the report was produced from
    val other = labelsFile(ReviewSplit.CALIBRATION, versionWithSame = true)
    val r3 = sealedFor(forge(other, calReport), other, calReport)
    assert(r3.left.exists(_.exists(_.contains("not produced from this"))), r3.toString)
    // the held-out file named as calibration labels (with a report of real calibration labels)
    val held = labelsFile(ReviewSplit.HELD_OUT)
    val r4 = sealedFor(forge(held, calReport), held, calReport)
    assert(r4.left.exists(_.exists(_.contains("belongs to"))), r4.toString)
    // a forged code identity
    val fake = runningCode.copy(moduleCodeDigest = "2" * 64)
    val r5 = sealedFor(forge(calLabels, calReport, code = fake), calLabels, calReport)
    assert(r5.isLeft, r5.toString)
    // a held-out report named as the calibration report
    val heldRep = right(ok)._2
    val r6 = sealedFor(forge(calLabels, heldRep), calLabels, heldRep)
    assert(r6.left.exists(_.exists(_.contains("not a calibration report"))), r6.toString)
    // a calibration report of another labels file, recorded consistently with those labels
    val otherRep = calibrationReportOf(other)
    val r7 = sealedFor(forge(other, otherRep), other, otherRep)
    assert(r7.isRight, s"a consistent freeze on other real calibration labels is valid: $r7")
  }

  test(
    "ER-4 Major 1: ValidateLabels held-out repeats the freeze checks and prints no distribution"
  ) {
    val held = labelsFile(ReviewSplit.HELD_OUT)
    def run(f: Path, cal: Path, report: Path, model: String = "none-unavailable") =
      ValidateLabels.run(
        Vector(
          queueDir.toString,
          held.toString,
          "--split",
          "held-out",
          "--freeze",
          f.toString,
          "--researcher-config",
          confR.toString,
          "--work-config",
          confW.toString,
          "--adjudicator-model",
          model,
          "--calibration-labels",
          cal.toString,
          "--calibration-report",
          report.toString
        )
      )
    val ok = run(forge(calLabels, calReport), calLabels, calReport)
    assert(ok.ok, ok.findings.toString)
    assert(ok.lines.exists(_.contains("labelled=")))
    assert(
      ok.lines.forall(l =>
        !l.contains("SAME=") && !l.contains("DIFFERENT=") && !l.contains("UNSURE=")
      ),
      ok.lines.toString
    )
    val h0 = headerOnly
    val bad = run(forge(h0, calReport), h0, calReport)
    assert(!bad.ok && bad.lines.isEmpty, bad.toString)
    val fake = runningCode.copy(moduleCodeDigest = "2" * 64)
    val code = run(forge(calLabels, calReport, code = fake), calLabels, calReport)
    assert(!code.ok && code.lines.isEmpty, code.toString)
    // the calibration report and labels are required
    val missing = ValidateLabels.run(
      Vector(queueDir.toString, held.toString, "--split", "held-out", "--freeze", "x")
    )
    assert(missing.findings.exists(_.contains("--calibration-report is required")))
  }

  test(
    "ER-4 Major 3: the held-out log is bound to the freeze; a copied or unbound freeze refuses"
  ) {
    val f = tmp("bound.json")
    right(freeze("none-unavailable", f))
    val copy = tmp("copied.json")
    Files.createDirectories(copy.getParent)
    Files.write(copy, Files.readAllBytes(f))
    val r1 = heldOut(copy, tmp("b1.json"), tmp("lb1"))
    assert(r1.left.exists(_.exists(_.contains("never copied or moved"))), r1.toString)
    val unbound = forge(calLabels, calReport, bindLog = false)
    val r2 = heldOut(unbound, tmp("b2.json"), tmp("lb2"))
    assert(r2.left.exists(_.exists(_.contains("names no held-out log"))), r2.toString)
    // the evaluation lands in the bound log, and the report is on disk with the logged SHA-256
    val (_, p) = right(heldOut(f, tmp("b3.json"), tmp("lb3")))
    val e = right(Evaluation.readLog(logDirOf(f)))
    assertEquals(e.map(_.reportSha256), Vector(shaOf(p)))
    assert(!Files.exists(tmp("lb3").resolve(HeldOutLogEntry.FileName)))
  }

  test("ER-4 Minor 7: the report is written before the log entry; a failed append names it") {
    val f = tmp("order.json")
    right(freeze("none-unavailable", f))
    val dir = logDirOf(f)
    def run(out: Path, append: (Path, HeldOutLogEntry) => Either[Vector[String], Unit]) =
      Evaluation.evaluateHeldOut(
        queueDir,
        labelsFile(ReviewSplit.HELD_OUT),
        f,
        confR,
        confW,
        calLabels,
        calReport,
        Vector(outR, outW),
        out,
        append = append
      )
    // a failing appender: the report is already on disk, and the failure names it
    val out1 = tmp("o1.json")
    val r = run(out1, (_, _) => Left(Vector("disk full (synthetic)")))
    assert(r.left.exists(_.exists(_.contains("WRITTEN BUT NOT LOGGED"))), r.toString)
    assert(Files.isRegularFile(out1), "the report exists although the log entry failed")
    assertEquals(right(Evaluation.readLog(dir)), Vector.empty)
    // the appender is called only after the report exists, with the report's SHA-256
    val out2 = tmp("o2.json")
    var seen = false
    val ok = run(
      out2,
      (d, e) =>
        seen = true
        assert(Files.isRegularFile(out2), "the log entry was appended before the report existed")
        assertEquals(e.reportSha256, shaOf(out2))
        assertEquals(d, dir)
        Evaluation.appendLog(d, e)
    )
    assert(ok.isRight && seen, ok.toString)
    assertEquals(right(Evaluation.readLog(dir)).size, 1)
  }

  test("ER-4 Minor 8 / 9: attested tree state is labelled; --issued-registry is RESEARCHER-only") {
    val m = right(Wire.decode[RunManifest](lines(outR.resolve("_manifest/run-manifest.json")).head))
    assertEquals(m.parameters.get("er.treeStateSource"), Some("attested-by-caller"))
    val (cal, _) = right(
      Evaluation.calibrate(queueDir, calLabels, Vector(outR, outW), tmp("cal-ts.json"))
    )
    assertEquals(cal.treeStateSource, Some("attested-by-caller"))
    val reg = Files.createTempFile("er-reg", ".jsonl")
    val w = RunResolution.parseArgs(
      args("WORK", confW, tmp("w"), runW) ++ Vector("--issued-registry", reg.toString)
    )
    assert(w.left.exists(_.exists(_.contains("RESEARCHER runs only"))), w.toString)
    val r = RunResolution.parseArgs(
      args("RESEARCHER", confR, tmp("r"), runR) ++ Vector("--issued-registry", reg.toString)
    )
    assert(r.isRight, r.toString)
  }

  test("ER-5 m3: only verifyFreeze can unseal held-out labels; a FrozenPolicy.Verified cannot") {
    // FrozenPolicy.verify accepts digests chosen by the caller, so its token never unseals
    val d = PolicyDescriptor.ofLoaded(right(Evaluation.loadKinds(confR, confW)), "x").digest
    val rec = FrozenPolicy.Record("er-resolution-v1.p0r12", d, queue.manifest.queueVersion, d, at)
    val v = right(FrozenPolicy.verify(rec, rec.policyVersion, d, queue.manifest.queueVersion))
    val r = Labels.readHeldOut(queue, labelsFile(ReviewSplit.HELD_OUT), v)
    assert(r.left.exists(_.exists(_.contains("does not unseal"))), r.toString)
    // the VerifiedFreeze token has no public constructor, apply or copy
    assert(
      compileErrors("new Evaluation.VerifiedFreeze(null, \"\", \"\", null, null)").nonEmpty,
      "VerifiedFreeze was constructed outside Evaluation"
    )
    assert(compileErrors("Evaluation.VerifiedFreeze(null, \"\", \"\", null, null)").nonEmpty)
    // a real verified freeze unseals, for its own queue version only
    val f = tmp("m3-freeze.json")
    right(freeze("none-unavailable", f))
    val lps = right(Evaluation.loadKinds(confR, confW))
    val vf = right(Evaluation.verifyFreeze(queue, lps, "none-unavailable", f, calLabels, calReport))
    assert(Labels.readHeldOut(queue, labelsFile(ReviewSplit.HELD_OUT), vf).isRight)
    val otherQueue = queue.copy(manifest = queue.manifest.copy(queueVersion = "er-review-v9"))
    val o = Labels.readHeldOut(otherQueue, labelsFile(ReviewSplit.HELD_OUT), vf)
    assert(o.left.exists(_.exists(_.contains("another queue version"))), o.toString)
  }

  test("ER-5 m5: held-out label findings are aggregate counts by type, never row-specific") {
    val f = tmp("m5-freeze.json")
    right(freeze("none-unavailable", f))
    val lps = right(Evaluation.loadKinds(confR, confW))
    val vf = right(Evaluation.verifyFreeze(queue, lps, "none-unavailable", f, calLabels, calReport))
    val good = new String(Files.readAllBytes(labelsFile(ReviewSplit.HELD_OUT)), UTF_8)
    val bad = Files.createTempFile("er-bad-held", ".csv")
    // row 1 (SAME): a label outside the vocabulary; row 2: a pair of the other split
    val secondId = queue.pairs.filter(_.split == ReviewSplit.HELD_OUT)(1).reviewPairId
    val calId = queue.pairs.filter(_.split == ReviewSplit.CALIBRATION).head.reviewPairId
    Files.write(
      bad,
      good.replaceFirst("\"SAME\"", "\"YES\"").replace(secondId, calId).getBytes(UTF_8)
    )
    val r = Labels.readHeldOut(queue, bad, vf)
    val fs = r.left.getOrElse(fail(s"expected findings, got $r"))
    assert(fs.nonEmpty)
    assert(fs.forall(_.matches("HELD_OUT labels file: [0-9]+ finding\\(s\\) of type [A-Z_]+")), fs)
    assert(fs.exists(_.endsWith("type LABEL_NOT_IN_VOCABULARY")), fs)
    assert(fs.exists(_.endsWith("type OTHER_SPLIT")), fs)
    assert(fs.forall(x => !x.contains("row") && !x.contains("cand:") && !x.contains("YES")), fs)
    // ValidateLabels held-out reports the same aggregate findings only
    val s = ValidateLabels.run(
      Vector(
        queueDir.toString,
        bad.toString,
        "--split",
        "held-out",
        "--freeze",
        f.toString,
        "--researcher-config",
        confR.toString,
        "--work-config",
        confW.toString,
        "--adjudicator-model",
        "none-unavailable",
        "--calibration-labels",
        calLabels.toString,
        "--calibration-report",
        calReport.toString
      )
    )
    assert(!s.ok && s.findings == fs, s.toString)
    // the calibration reader keeps row-specific findings (the human must fix calibration files)
    val cb = Files.createTempFile("er-bad-cal", ".csv")
    Files.write(
      cb,
      new String(Files.readAllBytes(calLabels), UTF_8)
        .replaceFirst("\"SAME\"", "\"YES\"")
        .getBytes(UTF_8)
    )
    assert(Labels.readCalibration(queue, cb).left.exists(_.exists(_.startsWith("row "))))
  }

  // ------------------------------------------------------------------ ER-5 Major 2: code digest v2

  /** A copy of an ER run directory whose manifest parameter `key` is `value`; the run report's
    * manifest SHA-256 is updated consistently (a forged but self-consistent run).
    */
  private def withParam(dir: Path, key: String, value: String): Path =
    val o = tmp("mod-run")
    files(dir).foreach { (n, b) =>
      val p = o.resolve(n)
      Files.createDirectories(p.getParent)
      Files.write(p, b.toArray)
    }
    val mp = o.resolve(RunOutputs.ManifestFile)
    val m = right(Wire.decode[RunManifest](lines(mp).head))
    val text = right(Wire.encode(m.copy(parameters = m.parameters.updated(key, value)))) + "\n"
    Files.write(mp, text.getBytes(UTF_8))
    val rp = o.resolve(RunOutputs.ReportFile)
    val rep = scholarchain.core.json.ScholarJson
      .read[RunReport](new String(Files.readAllBytes(rp), UTF_8))
    val fixed = rep.copy(outputs =
      rep.outputs.map(x =>
        if x.name == RunOutputs.ManifestFile then
          x.copy(sha256 = Hashing.sha256Hex(text.getBytes(UTF_8)))
        else x
      )
    )
    Files.write(
      rp,
      (scholarchain.core.json.ScholarJson.write(fixed, indent = 2) + "\n").getBytes(UTF_8)
    )
    o

  test("ER-5 Major 2 / ER-7: runs and freezes bind the running module, core, library and config") {
    assert(runningCode.method.startsWith("er-code-digest-v6:"), runningCode.method)
    Vector(
      runningCode.moduleCodeDigest,
      runningCode.coreCodeDigest,
      runningCode.libraryDigest,
      runningCode.configResourceDigest
    ).foreach(d => assert(Hashing.isHex64(d), d))
    val m = right(Wire.decode[RunManifest](lines(outR.resolve(RunOutputs.ManifestFile)).head))
    assertEquals(m.parameters.get("er.codeDigestMethod"), Some("er-code-digest-v6"))
    // ER-9c: the JVM input arguments digest is recorded (informational)
    assertEquals(
      m.parameters.get("er.jvmArgumentsDigest"),
      CodeIdentity.jvmArgumentsDigest().toOption
    )
    assert(m.parameters.get("er.jvmArgumentsDigest").exists(_.length == 64))
    // ER-9: the JDK is recorded for information (not hashed)
    assertEquals(m.parameters.get("er.jdk"), Some(CodeIdentity.jdkDescription))
    assertEquals(m.parameters.get("er.coreCodeDigest"), Some(runningCode.coreCodeDigest))
    assertEquals(m.parameters.get("er.libraryDigest"), Some(runningCode.libraryDigest))
    assertEquals(
      m.parameters.get("er.configResourceDigest"),
      Some(runningCode.configResourceDigest)
    )
    val ff = right(freeze("none-unavailable", tmp("v2-freeze.json")))
    assertEquals(ff.code.map(_.coreCodeDigest), Some(runningCode.coreCodeDigest))
    assertEquals(ff.code.map(_.libraryDigest), Some(runningCode.libraryDigest))
    assertEquals(ff.code.map(_.configResourceDigest), Some(runningCode.configResourceDigest))
  }

  test("ER-7 H7-A1: held-out refuses ER runs that recorded other configuration resources") {
    val f = tmp("cfg-freeze.json")
    right(freeze("none-unavailable", f))
    val other = withParam(outR, "er.configResourceDigest", "7" * 64)
    val h = heldOut(f, tmp("cfg-h.json"), tmp("x"), runs = Vector(other, outW))
    assert(h.left.exists(_.exists(_.contains("configuration resources"))), h.toString)
    // a calibration report and freeze recording other configuration resources are refused too
    val c = Evaluation.calibrate(queueDir, calLabels, Vector(other, outW), tmp("cfg-cal.json"))
    assert(c.isLeft, c.toString)
    val forged = forge(calLabels, calReport, runningCode.copy(configResourceDigest = "8" * 64))
    val lps = right(Evaluation.loadKinds(confR, confW))
    val v = Evaluation.verifyFreeze(queue, lps, "none-unavailable", forged, calLabels, calReport)
    assert(v.isLeft, "a freeze recording other configuration resources unsealed held-out")
  }

  test("ER-7 ruling D: evaluation verifies the adjudicator implementation the runs recorded") {
    val m = right(Wire.decode[RunManifest](lines(outR.resolve(RunOutputs.ManifestFile)).head))
    assertEquals(
      m.parameters.get("er.adjudicatorImplementation"),
      Some(AdjudicatorIdentity.UnavailableImplementation)
    )
    assertEquals(
      m.parameters.get("er.adjudicatorImplementationCoverage"),
      Some(AdjudicatorIdentity.ModuleCoverage)
    )
    val f = tmp("adj-freeze.json")
    right(freeze("none-unavailable", f))
    Vector(
      "er.adjudicatorImplementation" -> "scholarchain.entityresolution.resolve.SomeDouble",
      "er.adjudicatorImplementationCoverage" -> AdjudicatorIdentity.NotCovered
    ).foreach { (k, value) =>
      val other = withParam(outR, k, value)
      val h = heldOut(f, tmp("adj-h.json"), tmp("x"), runs = Vector(other, outW))
      assert(h.left.exists(_.exists(_.contains("adjudicator implementation"))), s"$k: $h")
      val c = Evaluation.calibrate(queueDir, calLabels, Vector(other, outW), tmp("adj-cal.json"))
      assert(c.left.exists(_.exists(_.contains("adjudicator implementation"))), s"$k: $c")
    }
    // a caller string alone is not enough: an implementation-less (pre-ER-7) run is refused
    val noImpl = withParam(outR, "er.adjudicatorImplementation", "")
    assert(heldOut(f, tmp("adj-h2.json"), tmp("x"), runs = Vector(noImpl, outW)).isLeft)
    // the freeze accepts only the unavailable adjudicator
    assert(freeze("et-double-v1", tmp("adj-f2.json")).isLeft)
  }

  test("ER-7 ruling D: a test double is never recorded as none-unavailable") {
    val impostor = new Adjudicator:
      val modelVersion = "none-unavailable"
      def adjudicate(prompt: String, input: AdjudicationInput): AdjudicatorReply =
        AdjudicatorReply.Unavailable("impostor")
    assert(AdjudicatorIdentity.refusal(impostor).nonEmpty)
    assert(AdjudicatorIdentity.refusal(Adjudicator.Unavailable).isEmpty)
    assertEquals(AdjudicatorIdentity.of(impostor).coverage, AdjudicatorIdentity.NotCovered)
    assertEquals(
      AdjudicatorIdentity.of(Adjudicator.Unavailable),
      AdjudicatorIdentity(
        AdjudicatorIdentity.UnavailableImplementation,
        AdjudicatorIdentity.ModuleCoverage
      )
    )
    val a = right(RunResolution.parseArgs(args("RESEARCHER", confR, tmp("imp"), runR)))
    val r = RunResolution.resolve(a, impostor, Vector.empty)
    assert(r.left.exists(_.exists(_.contains("never recorded as none-unavailable"))), r.toString)
    val upper = new Adjudicator:
      val modelVersion = "NONE-UNAVAILABLE"
      def adjudicate(prompt: String, input: AdjudicationInput): AdjudicatorReply =
        AdjudicatorReply.Timeout
    assert(RunResolution.resolve(a, upper, Vector.empty).isLeft, "casing variant accepted")
    // RunOutputs.assemble refuses it as well (programmatic callers)
    val lp = right(LoadedPolicy.load(scholarchain.core.blocking.CandidateEntityKind.WORK, confW))
    val v = ErFixtures.verified(ErFixtures.base)
    val c = ErFixtures.ctx(
      scholarchain.core.blocking.CandidateEntityKind.WORK,
      Some(lp.policy),
      adjudicator = impostor
    )
    val ds = Resolver.decide(v, c)
    val cr = Clustering.works(v, c, ds)
    assert(RunOutputs.assemble(v, c, lp, sha, ds, cr, Some(runningCode)).isLeft)
  }

  test("ER-5 Major 2: a freeze recording other core code is refused by verifyFreeze and held-out") {
    val lps = right(Evaluation.loadKinds(confR, confW))
    // a calibration report and freeze that CONSISTENTLY claim another core digest (or none)
    Vector(
      runningCode.copy(coreCodeDigest = "3" * 64),
      runningCode.copy(coreCodeDigest = ""),
      runningCode.copy(libraryDigest = "4" * 64),
      runningCode.copy(method = "er-code-digest-v1: module only")
    ).foreach { fake =>
      val rep = scholarchain.core.json.ScholarJson
        .read[scholarchain.entityresolution.eval.EvaluationReport](
          new String(Files.readAllBytes(calReport), UTF_8)
        )
        .copy(code = Some(fake))
      val rp = tmp("fake-cal.json")
      Files.createDirectories(rp.getParent)
      Files.write(rp, scholarchain.core.json.ScholarJson.write(rep, indent = 2).getBytes(UTF_8))
      val f = forge(calLabels, rp, code = fake)
      val v = Evaluation.verifyFreeze(queue, lps, "none-unavailable", f, calLabels, rp)
      assert(v.left.exists(_.exists(e => e.contains("running") || e.contains("method"))), v)
      assert(heldOut(f, tmp("v2-h.json"), tmp("x"), report = rp).isLeft)
      // the real freeze step refuses that report as well
      assert(freeze("none-unavailable", tmp("v2-f.json"), report = rp).isLeft)
    }
    // the caller-supplied revision is NOT part of the binding: changing only the recorded tree
    // attestation of the running identity changes nothing the digests check
    assertEquals(CodeIdentity.runningFindings(runningCode.copy(codeRevision = "f" * 40)), Vector())
  }

  test("ER-5 Major 2: held-out refuses ER runs that recorded other core code or libraries") {
    val f = tmp("v2-runs-freeze.json")
    right(freeze("none-unavailable", f))
    val ok = heldOut(f, tmp("v2-ok.json"), tmp("x"))
    assert(ok.isRight, ok.toString)
    val f2 = tmp("v2-runs-freeze2.json")
    right(freeze("none-unavailable", f2))
    val core = withParam(outR, "er.coreCodeDigest", "3" * 64)
    val r1 = heldOut(f2, tmp("v2-c.json"), tmp("x"), runs = Vector(core, outW))
    assert(r1.left.exists(_.exists(_.contains("other core code"))), r1.toString)
    val lib = withParam(outW, "er.libraryDigest", "4" * 64)
    val r2 = heldOut(f2, tmp("v2-l.json"), tmp("x"), runs = Vector(outR, lib))
    assert(r2.left.exists(_.exists(_.contains("other runtime libraries"))), r2.toString)
    // ER-7 .. ER-9c: earlier digest methods (v1 to v5) are never the frozen
    // er-code-digest-v6 identity
    Vector(
      "er-code-digest-v1",
      "er-code-digest-v2",
      "er-code-digest-v3",
      "er-code-digest-v4",
      "er-code-digest-v5"
    )
      .foreach { old =>
        val v1 = withParam(outR, "er.codeDigestMethod", old)
        val r3 = heldOut(f2, tmp("v2-m.json"), tmp("x"), runs = Vector(v1, outW))
        assert(r3.left.exists(_.exists(_.contains("er-code-digest-v6"))), r3.toString)
        // calibration refuses runs without a v6 identity too
        assert(
          Evaluation.calibrate(queueDir, calLabels, Vector(v1, outW), tmp("v2-cal.json")).isLeft
        )
      }
  }

  // ------------------------------------------------------------------ ER-6 minors

  test("ER-6 m-1: RunOutputs.assemble refuses a supplied code identity that is not running") {
    val lp = right(LoadedPolicy.load(scholarchain.core.blocking.CandidateEntityKind.WORK, confW))
    val v = ErFixtures.verified(ErFixtures.base)
    val c = ErFixtures.ctx(scholarchain.core.blocking.CandidateEntityKind.WORK, Some(lp.policy))
    val ds = Resolver.decide(v, c)
    val cr = Clustering.works(v, c, ds)
    assert(RunOutputs.assemble(v, c, lp, sha, ds, cr, Some(runningCode)).isRight)
    Vector(
      runningCode.copy(coreCodeDigest = "3" * 64),
      runningCode.copy(libraryDigest = "4" * 64),
      runningCode.copy(moduleCodeDigest = "5" * 64),
      runningCode.copy(method = "er-code-digest-v1: x")
    ).foreach { fake =>
      val r = RunOutputs.assemble(v, c, lp, sha, ds, cr, Some(fake))
      assert(r.left.exists(_.exists(_.contains("code identity refused"))), r.left.toString)
    }
  }

  test("ER-6 m-2: calibration and held-out refuse runs with another LLM budget") {
    val f = tmp("m2-freeze.json")
    right(freeze("none-unavailable", f))
    val other = withParam(outR, "er.llmMaxPairsPerRun", "1")
    val h = heldOut(f, tmp("m2-h.json"), tmp("x"), runs = Vector(other, outW))
    assert(h.left.exists(_.exists(_.contains("er.llmMaxPairsPerRun"))), h.toString)
    val c = Evaluation.calibrate(queueDir, calLabels, Vector(other, outW), tmp("m2-cal.json"))
    assert(c.left.exists(_.exists(_.contains("er.llmMaxPairsPerRun"))), c.toString)
    val m = right(Wire.decode[RunManifest](lines(outR.resolve(RunOutputs.ManifestFile)).head))
    assertEquals(
      m.parameters.get("er.llmMaxPairsPerRun"),
      Some(PolicyConstants.LlmMaxPairsPerRun.toString)
    )
  }

  test("ER-6 m-4: after a verified freeze, outside callers learn completeness only") {
    val f = tmp("m4-freeze.json")
    right(freeze("none-unavailable", f))
    val lps = right(Evaluation.loadKinds(confR, confW))
    val vf = right(Evaluation.verifyFreeze(queue, lps, "none-unavailable", f, calLabels, calReport))
    val c = right(Labels.readHeldOut(queue, labelsFile(ReviewSplit.HELD_OUT), vf))
    val held = queue.pairs.filter(_.split == ReviewSplit.HELD_OUT)
    assertEquals(c.kinds.map(_.pairs).sum, held.size)
    assertEquals(c.kinds.map(_.labelled).sum, held.size)
    assertEquals(c.kinds.map(_.unlabelled).sum, 0)
    // the type carries no label (fields: queueVersion, labelsFileSha256, kinds of counts)
    assertEquals(
      c.productElementNames.toVector,
      Vector("queueVersion", "labelsFileSha256", "kinds")
    )
    // the full label set is read only inside the logged evaluation, which writes a log entry
    val (_, _) = right(heldOut(f, tmp("m4-h.json"), tmp("x")))
    assertEquals(right(Evaluation.readLog(logDirOf(f))).size, 1)
  }

  // ------------------------------------------------------------------ ER-5: extra identifiers

  private def extrasFile(ls: String*): Path =
    val p = Files.createTempFile("er-extras", ".jsonl")
    Files.write(p, ls.map(_ + "\n").mkString.getBytes(UTF_8))
    p

  private def extra(
      ref: String,
      scheme: String,
      raw: String,
      source: String = "SEMANTIC_SCHOLAR",
      id: String = "s2-record-1",
      at: String = "2026-11-09T00:00:00Z",
      schema: String = "er-extra-identifier-v1"
  ): String =
    s"""{"schemaVersion":"$schema","ref":"$ref","scheme":"$scheme","raw":"$raw",""" +
      s""""source":"$source","sourceRecordId":"$id","retrievedAt":"$at"}"""

  private def decisionOf(out: Path, x: String, y: String): MatchDecision =
    lines(out.resolve(RunOutputs.part("match-decision")))
      .map(l => right(Wire.decode[MatchDecision](l)))
      .find(d => Set(d.sourceId.value, d.targetId.value) == Set(x, y))
      .getOrElse(fail(s"no decision for $x x $y"))

  test("ER-5: Semantic Scholar and repository URLs reach the normal resolver via a typed file") {
    val a = "dblp:conf/fix/Example23a"
    val b = "openalex:W1000000001"
    val base = decisionOf(outW, a, b)
    assertEquals(base.reasonCodes.filter(_.startsWith("SEMANTIC")), Vector.empty)
    // different Semantic Scholar paper IDs on a DOI-matched pair: an authoritative CONFLICT
    val conflictFile = extrasFile(
      extra(a, "SEMANTIC_SCHOLAR_PAPER", "a" * 40),
      extra(b, "SEMANTIC_SCHOLAR_PAPER", "b" * 40, id = "s2-record-2"),
      extra(a, "REPOSITORY_URL", "https://hdl.handle.net/1234/5678", "DBLP", "ee-1"),
      extra(b, "REPOSITORY_URL", "http://HDL.handle.net/1234/5678/", "OPENALEX", "loc-1")
    )
    val o1 = tmp("extras-conflict")
    right(
      RunResolution.run(
        args("WORK", confW, o1, runW) ++ Vector("--extra-identifiers", conflictFile.toString)
      )
    )
    val d1 = decisionOf(o1, a, b)
    assertEquals(d1.decision.toString, "CONFLICT")
    assert(d1.reasonCodes.contains("SEMANTIC_SCHOLAR_PAPER_CONFLICT"), d1.reasonCodes)
    assert(d1.reasonCodes.contains("HANDLE_MATCH"), d1.reasonCodes)
    assert(
      d1.rulesFired.exists(_.startsWith("extra-source:a:SEMANTIC_SCHOLAR_PAPER:" + "a" * 40)),
      d1.rulesFired
    )
    assert(d1.rulesFired.exists(_.contains("@SEMANTIC_SCHOLAR/s2-record-2")), d1.rulesFired)
    val m = right(Wire.decode[RunManifest](lines(o1.resolve(RunOutputs.ManifestFile)).head))
    assertEquals(
      m.parameters.get("er.extraIdentifiersFileSha256"),
      Some(Hashing.sha256Hex(Files.readAllBytes(conflictFile)))
    )
    assertEquals(m.parameters.get("er.extraIdentifiers"), Some("4"))
    assertNotEquals(m.parameters.get("er.extraIdentifiersDigest"), Some(ExtrasDigest.Empty))
    // the same paper ID (any casing) on both sides is an exact match, not a conflict
    val sameFile = extrasFile(
      extra(a, "SEMANTIC_SCHOLAR_PAPER", "c" * 40),
      extra(b, "SEMANTIC_SCHOLAR_PAPER", "C" * 40, id = "s2-record-2"),
      extra(a, "SEMANTIC_SCHOLAR_CORPUS", "12345"),
      extra(b, "SEMANTIC_SCHOLAR_CORPUS", "12345", id = "s2-record-2")
    )
    val o2 = tmp("extras-same")
    right(
      RunResolution.run(
        args("WORK", confW, o2, runW) ++ Vector("--extra-identifiers", sameFile.toString)
      )
    )
    val d2 = decisionOf(o2, a, b)
    assertNotEquals(d2.decision.toString, "CONFLICT")
    assert(d2.reasonCodes.contains("SEMANTIC_SCHOLAR_PAPER_MATCH"), d2.reasonCodes)
    assert(d2.reasonCodes.contains("SEMANTIC_SCHOLAR_CORPUS_MATCH"), d2.reasonCodes)
  }

  test("ER-5: the extra-identifier file is validated, fail closed") {
    val a = "dblp:conf/fix/Example23a"
    def refused(ls: String*): Vector[String] =
      val r = RunResolution.run(
        args("WORK", confW, tmp("extras-bad"), runW) ++
          Vector("--extra-identifiers", extrasFile(ls*).toString)
      )
      r.left.getOrElse(fail(s"expected a refusal, got $r"))
    assert(refused(extra(a, "SEMANTIC_SCHOLAR_PAPER", "xyz")).exists(_.contains("not a valid")))
    assert(refused(extra(a, "SEMANTIC_SCHOLAR_CORPUS", "0123")).exists(_.contains("not a valid")))
    assert(refused(extra(a, "REPOSITORY_URL", "ftp://x/y")).exists(_.contains("not a valid")))
    val unknown = refused(extra("dblp:conf/fix/Nope", "SEMANTIC_SCHOLAR_PAPER", "a" * 40))
    assert(unknown.exists(_.contains("unknown ref")), unknown)
    val incompatible = refused(extra(a, "SEMANTIC_SCHOLAR_AUTHOR", "42"))
    assert(incompatible.exists(_.contains("incompatible")), incompatible)
    val dup = refused(
      extra(a, "SEMANTIC_SCHOLAR_PAPER", "a" * 40),
      extra(a, "SEMANTIC_SCHOLAR_PAPER", "a" * 40, id = "s2-other")
    )
    assert(dup.exists(_.contains("duplicate")), dup)
    assert(refused(extra(a, "SEMANTIC_SCHOLAR_PAPER", "a" * 40, id = " ")).nonEmpty)
    assert(refused(extra(a, "SEMANTIC_SCHOLAR_PAPER", "a" * 40, source = "s2")).nonEmpty)
    assert(refused(extra(a, "SEMANTIC_SCHOLAR_PAPER", "a" * 40, at = "yesterday")).nonEmpty)
    assert(refused(extra(a, "SEMANTIC_SCHOLAR_PAPER", "a" * 40, schema = "v0")).nonEmpty)
    assert(refused(extra(a, "SEMANTIC_SCHOLAR_DOI", "a" * 40)).nonEmpty, "unknown scheme")
    val two = Vector(
      extra(a, "SEMANTIC_SCHOLAR_PAPER", "a" * 40),
      "",
      extra(a, "SEMANTIC_SCHOLAR_CORPUS", "7")
    )
    assert(refused(two*).nonEmpty, "an empty line between records")
  }

  // ------------------------------------------------------------------ ER-5: registry continuity

  test("ER-5: a run under p0r12 with the prior registry keeps every issued ID (end to end)") {
    // the prior run uses another (non-retired) label, standing in for an earlier policy
    val older = Files.createTempFile("er-older", ".conf")
    Files.write(
      older,
      new String(Files.readAllBytes(confR), UTF_8).replace(".p0r12.", ".t7.").getBytes(UTF_8)
    )
    val o1 = tmp("cont-1")
    right(RunResolution.run(args("RESEARCHER", older, o1, runR)))
    val reg = o1.resolve(RunOutputs.part("issued-researcher-id"))
    val o2 = tmp("cont-2")
    val run2 = "run-66666666-6666-4666-8666-666666666666"
    right(
      RunResolution.run(
        args("RESEARCHER", confR, o2, run2) ++ Vector("--issued-registry", reg.toString)
      )
    )
    def ids(p: Path) = lines(p)
      .map(l =>
        val e = scholarchain.core.json.ScholarJson.read[IssuedResearcherId](l)
        e.anchorMentionId -> e.researcherId
      )
      .toMap
    val before = ids(reg)
    assert(before.nonEmpty)
    assertEquals(ids(o2.resolve(RunOutputs.part("issued-researcher-id"))), before)
    lines(o2.resolve(RunOutputs.part("canonical-researcher"))).foreach { l =>
      val c = right(Wire.decode[CanonicalResearcher](l))
      assert(before.values.toSet.contains(c.researcherId.value), c.researcherId.value)
    }
  }

  // ------------------------------------------------------------------ ValidateLabels

  test("ValidateLabels: calibration prints counts per kind and no label; findings fail") {
    val s = ValidateLabels.run(
      Vector(
        queueDir.toString,
        labelsFile(ReviewSplit.CALIBRATION).toString,
        "--split",
        "calibration"
      )
    )
    assert(s.ok, s.findings.toString)
    assertEquals(s.lines.count(_.contains("labelled=")), 2)
    assert(s.lines.forall(l => !queue.pairs.exists(p => l.contains(p.reviewPairId))))
    val bad = Files.createTempFile("er-bad-labels", ".csv")
    Files.write(
      bad,
      new String(Files.readAllBytes(labelsFile(ReviewSplit.CALIBRATION)), UTF_8)
        .replaceFirst("\"SAME\"", "\"YES\"")
        .getBytes(UTF_8)
    )
    assert(
      !ValidateLabels.run(Vector(queueDir.toString, bad.toString, "--split", "calibration")).ok
    )
    // ER-5: a VERSION: note is explanatory; a VERSION: row labelled SAME is valid as labelled
    val v = ValidateLabels.run(
      Vector(
        queueDir.toString,
        labelsFile(ReviewSplit.CALIBRATION, versionWithSame = true).toString,
        "--split",
        "calibration"
      )
    )
    assert(v.ok, v.toString)
    def sameOf(s: ValidateLabels.Summary) =
      s.lines.flatMap("SAME=([0-9]+)".r.findFirstMatchIn(_).map(_.group(1).toInt)).sum
    assert(sameOf(v) > sameOf(s), "VERSION: rows count with the human's label (SAME)")
    assert(!ValidateLabels.run(Vector(queueDir.toString)).ok)
    assert(!ValidateLabels.run(Vector(queueDir.toString, "x", "--split", "other")).ok)
  }

  test("ValidateLabels: held-out is sealed without a verified freeze, and then shows counts only") {
    val held = labelsFile(ReviewSplit.HELD_OUT, versionWithSame = true)
    val sealedRun =
      ValidateLabels.run(Vector(queueDir.toString, held.toString, "--split", "held-out"))
    assert(!sealedRun.ok)
    assert(sealedRun.findings.forall(_.contains("sealed")))
    val f = tmp("vfreeze.json")
    right(freeze("none-unavailable", f))
    val base = Vector(
      queueDir.toString,
      held.toString,
      "--split",
      "held-out",
      "--freeze",
      f.toString,
      "--researcher-config",
      confR.toString,
      "--work-config",
      confW.toString,
      "--calibration-labels",
      calLabels.toString,
      "--calibration-report",
      calReport.toString
    )
    val s = ValidateLabels.run(base ++ Vector("--adjudicator-model", "none-unavailable"))
    assertEquals(s.lines.count(_.contains("labelled=")), 2)
    assert(s.lines.forall(!_.contains("SAME=")), "held-out label distribution stays sealed")
    assert(s.ok, s.findings.toString) // ER-5: a VERSION: row labelled SAME is valid
    val wrong = ValidateLabels.run(base ++ Vector("--adjudicator-model", "test-double-x-v1"))
    assert(!wrong.ok && wrong.lines.isEmpty)
  }
