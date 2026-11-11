package scholarchain.entityresolutiontests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.core.id.Hashing
import scholarchain.core.json.ScholarJson
import scholarchain.entityresolution.eval.{Evaluation, EvaluationReport, FreezeFile}
import scholarchain.entityresolution.eval.HeldOutLogEntry
import scholarchain.entityresolution.resolve.{Adjudicator, AdjudicatorReply, CodeIdentity}
import scholarchain.entityresolution.resolve.{ErVersions, ExtrasDigest}
import scholarchain.entityresolution.resolve.{PolicyDescriptor, RunResolution}
import scholarchain.entityresolution.review.{BuildReviewQueue, FrozenPolicy, LoadedQueue}
import scholarchain.entityresolution.review.{QueueBuilder, ReviewCsv, ReviewInputs, ReviewSplit}
import scholarchain.entityresolution.review.{HeldOutCompleteness, Labels, ValidateLabels}
import scholarchain.entityresolutiontests.ErKit.*

// Requirement 8 after ER-4: the hardened calibrate -> freeze -> held-out workflow, driven end to
// end on independent SYNTHETIC data and SYNTHETIC labels (tests only; temp directories only).
// A forged or inconsistent freeze must be refused by BOTH Evaluation.evaluateHeldOut and
// ValidateLabels --split held-out; the held-out log is bound to the freeze; the report is written
// before its log entry; ValidateLabels never reveals the held-out label distribution.
class HeldOutWorkflowSuite extends munit.FunSuite:
  private val model = "none-unavailable"
  private val frozenAt = "2026-11-09T00:00:00Z"
  private val runR = "run-b1111111-1111-4111-8111-111111111111"
  private val runW = "run-b2222222-2222-4222-8222-222222222222"

  private def tmp(name: String): Path = Files.createTempDirectory("et-heldout").resolve(name)
  private def sha(p: Path): String = Hashing.sha256Hex(Files.readAllBytes(p))

  private def work(i: Int) =
    val names = Vector(s"Ann Workflow$i" -> noIds, s"Bea Workflow$i" -> noIds)
    dblpWork(s"conf/et/Wf$i", s"Workflow Paper Number $i", Some(s"10.5555/wf$i"), names)

  private def source(i: Int) =
    val names = Vector(s"Ann Workflow$i" -> noIds)
    oaWork(s"W890000000$i", s"Workflow Paper Number $i", Some(s"10.5555/wf$i"), names)

  private val data = Data((1 to 8).toVector.map(work), (1 to 3).toVector.map(source))

  // SPEC 27.11: the threshold set in force is p0r12; p0 and p0r2 to p0r11 are retired
  private lazy val confR: Path = policyFile("er-resolution-v1.p0r12.researcher.conf")
  private lazy val confW: Path = policyFile("er-resolution-v1.p0r12.work.conf")
  private val combined = "er-resolution-v1.p0r12"

  private lazy val runDirs: (Path, Path) =
    writeRuns(Files.createTempDirectory("et-heldout-runs"), data)

  private def erRun(kind: String, conf: Path, runId: String): Path =
    val out = tmp(kind.toLowerCase)
    right(RunResolution.run(runArgs(kind, conf, runId, out)))
    out

  private def runArgs(kind: String, conf: Path, runId: String, out: Path): Vector[String] =
    Vector(
      "--kind",
      kind,
      "--config",
      conf.toString,
      "--out",
      out.toString,
      "--code-revision",
      codeRevision,
      "--run-id",
      runId,
      "--created-at",
      "2026-11-09T09:00:00Z",
      "--tree-state",
      "clean",
      runDirs._1.toString,
      runDirs._2.toString
    )

  private lazy val outR: Path = erRun("RESEARCHER", confR, runR)
  private lazy val outW: Path = erRun("WORK", confW, runW)
  private lazy val erRuns: Vector[Path] = Vector(outR, outW)

  private lazy val queueDir: Path =
    val out = right(QueueBuilder.build(right(ReviewInputs.load(Vector(runDirs._1, runDirs._2)))))
    val dir = tmp("queue")
    right(BuildReviewQueue.write(dir, out))
    dir
  private lazy val queue: LoadedQueue = right(LoadedQueue.load(queueDir))

  private def q(s: String) = "\"" + s.replace("\"", "\"\"") + "\""

  private def writeCsv(rows: Vector[Vector[String]]): Path =
    val text = (ReviewCsv.Header +: rows).map(_.map(q).mkString(",")).mkString("\r\n") + "\r\n"
    val p = Files.createTempFile("et-heldout-labels", ".csv")
    Files.write(p, (ReviewCsv.Bom + text).getBytes(UTF_8))
    p

  // SYNTHETIC labels (tests only): `label(i)` for the i-th pair of the split
  private def labels(split: ReviewSplit, label: Int => String): Path =
    def at(c: String) = ReviewCsv.Header.indexOf(c)
    val rows = queue.pairs.filter(_.split == split).zipWithIndex.map { (p, i) =>
      val blank = Vector.fill(ReviewCsv.Header.size)("")
      blank
        .updated(0, p.reviewPairId)
        .updated(1, p.entityKind.toString)
        .updated(at("label"), label(i))
        .updated(at("uncertainty"), "1")
        .updated(at("reviewer"), "et-synthetic")
        .updated(at("reviewed_at"), "2026-11-09")
    }
    writeCsv(rows)

  private def alternating(i: Int) = if i % 2 == 0 then "SAME" else "DIFFERENT"

  private lazy val calLabels: Path = labels(ReviewSplit.CALIBRATION, alternating)
  private lazy val otherCalLabels: Path = labels(ReviewSplit.CALIBRATION, _ => "SAME")
  private lazy val heldLabels: Path = labels(ReviewSplit.HELD_OUT, alternating)
  private lazy val headerOnly: Path = writeCsv(Vector.empty)

  private lazy val calReport: Path =
    val p = tmp("calibration.json")
    right(Evaluation.calibrate(queueDir, calLabels, erRuns, p))
    p

  private lazy val junkReport: Path =
    val p = Files.createTempFile("et-junk-report", ".json")
    Files.write(p, "{}".getBytes(UTF_8))
    p

  // a real freeze, alone in a fresh directory
  private def realFreeze(): Path =
    val f = tmp("freeze.json")
    right(Evaluation.freeze(queueDir, confR, confW, model, calLabels, calReport, frozenAt, f))
    f

  private def heldOut(
      f: Path,
      cal: Path = calLabels,
      report: Path = calReport,
      out: Path = tmp("held-out.json"),
      ack: Option[String] = None,
      append: (Path, HeldOutLogEntry) => Either[Vector[String], Unit] = Evaluation.appendLog
  ) =
    Evaluation.evaluateHeldOut(
      queueDir,
      heldLabels,
      f,
      confR,
      confW,
      cal,
      report,
      erRuns,
      out,
      ack,
      append = append
    )

  private def validate(
      f: Path,
      cal: Path = calLabels,
      report: Path = calReport,
      held: Path = heldLabels
  ): ValidateLabels.Summary =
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

  private def logDir(f: Path): Path = f.toRealPath().getParent

  private lazy val running: CodeIdentity = right(CodeIdentity.current(codeRevision, "clean"))

  // A HAND-WRITTEN freeze file, stating exactly what freeze() would state about `cal` and
  // `report`, alone in a fresh directory and bound to that directory's log (unless `log` says
  // otherwise).
  private def forge(
      cal: Path,
      report: Path,
      code: CodeIdentity = running,
      log: Path => Option[String] = d => Some(d.resolve(HeldOutLogEntry.FileName).toString),
      schema: String = FreezeFile.Schema
  ): Path =
    val lps = right(Evaluation.loadKinds(confR, confW))
    val d = PolicyDescriptor.ofLoaded(lps, model)
    val f = tmp("forged.json")
    Files.createDirectories(f.getParent)
    val record = FrozenPolicy.Record(
      combined,
      d.digest,
      queue.manifest.queueVersion,
      sha(cal),
      frozenAt
    )
    val file = FreezeFile(
      schema,
      record,
      d,
      Some(sha(report)),
      Some(code),
      Some(ExtrasDigest.Empty),
      log(f.getParent.toRealPath()),
      Some(ErVersions.TreeStateSource)
    )
    Files.write(f, ScholarJson.write(file, indent = 2).getBytes(UTF_8))
    f

  // ------------------------------------------------------------------ controls

  test("control: a real freeze unseals held-out once; the entry lands in the freeze's own log") {
    val f = realFreeze()
    val ff = right(Evaluation.readFreeze(f))
    assertEquals(ff.heldOutLog, Some(logDir(f).resolve(HeldOutLogEntry.FileName).toString))
    val out = tmp("h.json")
    val (rep, p) = right(heldOut(f, out = out))
    assertEquals(rep.split, ReviewSplit.HELD_OUT)
    val log = right(Evaluation.readLog(logDir(f)))
    assertEquals(log.map(_.reportSha256), Vector(sha(p)))
    assertEquals(log.map(_.freezeFileSha256), Vector(sha(f)))
    assert(validate(f).ok, validate(f).findings)
  }

  test("control: a consistent hand-written freeze is accepted by both readers") {
    val f = forge(calLabels, calReport)
    assert(validate(f).ok, validate(f).findings)
    val r = heldOut(f)
    assert(r.isRight, r.toString)
  }

  // ------------------------------------------------------------------ forged freezes

  private lazy val heldOutReport: Path = right(heldOut(realFreeze()))._2

  private def refusedByBoth(why: String, f: Path, cal: Path, report: Path): Unit =
    val out = tmp("refused.json")
    val r = heldOut(f, cal = cal, report = report, out = out)
    assert(r.isLeft, s"$why: evaluateHeldOut accepted it")
    assert(!Files.exists(out), s"$why: a held-out report was written")
    assert(right(Evaluation.readLog(logDir(f))).isEmpty, s"$why: a log entry was written")
    val v = validate(f, cal = cal, report = report)
    assert(!v.ok, s"$why: ValidateLabels accepted it")
    assert(v.lines.isEmpty, s"$why: ValidateLabels printed held-out counts: ${v.lines}")

  test("forged: header-only calibration labels with a junk report") {
    refusedByBoth("header-only + junk", forge(headerOnly, junkReport), headerOnly, junkReport)
  }

  test("forged: header-only calibration labels with a real calibration report") {
    refusedByBoth("header-only + real", forge(headerOnly, calReport), headerOnly, calReport)
  }

  test("forged: other calibration labels than the report was produced from") {
    val other = otherCalLabels
    refusedByBoth("wrong labels", forge(other, calReport), other, calReport)
  }

  test("forged: the held-out labels file named as the calibration labels") {
    refusedByBoth("held-out as calibration", forge(heldLabels, calReport), heldLabels, calReport)
  }

  test("forged: a code identity that is not the running code") {
    val fake = running.copy(moduleCodeDigest = "3" * 64)
    refusedByBoth("forged code", forge(calLabels, calReport, code = fake), calLabels, calReport)
  }

  // a hand-edited copy of the real calibration report carrying `code` instead of the real one
  private def editedReport(code: CodeIdentity): Path =
    val text = new String(Files.readAllBytes(calReport), UTF_8)
    val rep = ScholarJson.read[EvaluationReport](text)
    // ER-9c (SPEC 27.9): the report's identity is rebuilt from the run manifests
    // (Evaluation.runsCode) without the informational JVM-arguments digest, which is never
    // compared; the precondition is therefore on the compared identity
    assert(
      rep.code.map(_.comparable).contains(running.comparable),
      "precondition: the report records the running code"
    )
    val p = Files.createTempFile("et-edited-report", ".json")
    Files.write(p, ScholarJson.write(rep.copy(code = Some(code)), indent = 2).getBytes(UTF_8))
    p

  test("forged: a report and freeze consistently claiming another code digest or method") {
    val digest = running.copy(moduleCodeDigest = "4" * 64)
    val r1 = editedReport(digest)
    refusedByBoth("consistent forged digest", forge(calLabels, r1, code = digest), calLabels, r1)
    val method = running.copy(method = "er-code-digest-v0: forged")
    val r2 = editedReport(method)
    refusedByBoth("consistent forged method", forge(calLabels, r2, code = method), calLabels, r2)
  }

  // ER-8 m7 (SPEC 26.5): the normal flow writes v4 reports and freezes; a v1, v2 or v3 report or
  // freeze (otherwise consistent) is refused by freeze, held-out evaluation and ValidateLabels
  private def reportWithSchema(schema: String): Path =
    val text = new String(Files.readAllBytes(calReport), UTF_8)
    val rep = ScholarJson.read[EvaluationReport](text)
    val p = Files.createTempFile("et-schema-report", ".json")
    Files.write(p, ScholarJson.write(rep.copy(schemaVersion = schema), indent = 2).getBytes(UTF_8))
    p

  test("ER-8 m7: the normal flow is v4; v1-v3 reports and freezes are refused fail closed") {
    val rep = ScholarJson.read[EvaluationReport](new String(Files.readAllBytes(calReport), UTF_8))
    assertEquals(rep.schemaVersion, "er-evaluation-report-v4")
    assertEquals(right(Evaluation.readFreeze(realFreeze())).schemaVersion, "er-policy-freeze-v4")
    assertEquals(
      FreezeFile.RetiredSchemas,
      Vector("er-policy-freeze-v1", "er-policy-freeze-v2", "er-policy-freeze-v3")
    )
    assertEquals(
      EvaluationReport.RetiredSchemas,
      Vector("er-evaluation-report-v1", "er-evaluation-report-v2", "er-evaluation-report-v3")
    )
    (1 to 3).foreach { v =>
      val fs = s"er-policy-freeze-v$v"
      val f = forge(calLabels, calReport, schema = fs)
      assert(Evaluation.readFreeze(f).isLeft, s"readFreeze accepted $fs")
      refusedByBoth(fs, f, calLabels, calReport)
      val rs = s"er-evaluation-report-v$v"
      val r = reportWithSchema(rs)
      val out = tmp("freeze-old-report.json")
      val frozen =
        Evaluation.freeze(queueDir, confR, confW, model, calLabels, r, frozenAt, out)
      assert(frozen.isLeft, s"freeze accepted a $rs calibration report")
      assert(!Files.exists(out), s"a refused freeze wrote $out")
      refusedByBoth(rs, forge(calLabels, r), calLabels, r)
    }
  }

  // ER-5 ruling (SPEC 24.1): the code identity binds the running core tree and libraries too
  test("forged: a report and freeze consistently claiming other core code or other libraries") {
    val core = running.copy(coreCodeDigest = "5" * 64)
    val r1 = editedReport(core)
    refusedByBoth("consistent forged core", forge(calLabels, r1, code = core), calLabels, r1)
    val libs = running.copy(libraryDigest = "6" * 64)
    val r2 = editedReport(libs)
    refusedByBoth("consistent forged libraries", forge(calLabels, r2, code = libs), calLabels, r2)
    val v1 = running.copy(coreCodeDigest = "", libraryDigest = "")
    val r3 = editedReport(v1)
    refusedByBoth("no core or library digest", forge(calLabels, r3, code = v1), calLabels, r3)
  }

  test("a forged caller revision or tree state alone does not make other code pass") {
    val rev = running.copy(codeRevision = "0" * 40)
    assert(CodeIdentity.runningFindings(rev).isEmpty, "the binding depends on the caller revision")
    val other = running.copy(coreCodeDigest = "7" * 64, codeRevision = codeRevision)
    assert(CodeIdentity.runningFindings(other).nonEmpty, "other core code passed")
  }

  // ER-7 ruling D (SPEC 25.5): only the real unavailable adjudicator may produce evaluated runs
  test("a test double reporting none-unavailable never produces a run") {
    val a = right(RunResolution.parseArgs(runArgs("RESEARCHER", confR, runR, tmp("impostor"))))
    Vector("none-unavailable", "NONE-UNAVAILABLE").foreach { m =>
      val impostor = ScriptedAdjudicator(m, _ => AdjudicatorReply.Unavailable("test double"))
      assert(RunResolution.resolve(a, impostor, Vector.empty).isLeft, s"impostor $m accepted")
    }
    assert(RunResolution.resolve(a, Adjudicator.Unavailable, Vector.empty).isRight, "control")
  }

  test("runs of another adjudicator implementation are refused by calibrate and held-out") {
    val out = tmp("double-run")
    val a = right(RunResolution.parseArgs(runArgs("RESEARCHER", confR, runR, out)))
    val double = ScriptedAdjudicator("et-double-unavailable", _ => AdjudicatorReply.Timeout)
    val o = right(RunResolution.resolve(a, double, Vector.empty))
    right(BuildReviewQueue.writeFiles(out, o.files))
    val runs = Vector(out, outW)
    assert(Evaluation.calibrate(queueDir, calLabels, runs, tmp("cal-double.json")).isLeft)
    val f = realFreeze()
    val r = Evaluation.evaluateHeldOut(
      queueDir,
      heldLabels,
      f,
      confR,
      confW,
      calLabels,
      calReport,
      runs,
      tmp("held-double.json")
    )
    assert(r.isLeft, "held-out accepted a run of a test-double adjudicator")
    assert(heldOut(f).isRight, "control: the same freeze with the real runs")
  }

  // ER-9 (SPEC 27.4): runs of the production adapter (offline fixture transport, fake injected
  // credentials) are still refused by calibrate and held-out evaluation
  test("runs of the bedrock-converse adapter are refused by calibrate and held-out") {
    val out = tmp("adapter-run")
    val cfg = AdapterKit.configFile()
    val sel = right(
      RunResolution.parseArgs(
        runArgs("RESEARCHER", confR, runR, out) ++
          Vector("--adjudicator", "bedrock-converse", "--adapter-config", cfg.toString)
      )
    )
    val t = AdapterKit.always(AdapterKit.status(500))
    val adj = right(RunResolution.adjudicatorFor(sel, t, AdapterKit.provider))
    val o = right(RunResolution.resolve(sel, adj, Vector.empty))
    right(BuildReviewQueue.writeFiles(out, o.files))
    val runs = Vector(out, outW)
    assert(Evaluation.calibrate(queueDir, calLabels, runs, tmp("cal-adapter.json")).isLeft)
    val f = realFreeze()
    val r = Evaluation.evaluateHeldOut(
      queueDir,
      heldLabels,
      f,
      confR,
      confW,
      calLabels,
      calReport,
      runs,
      tmp("held-adapter.json")
    )
    assert(r.isLeft, "held-out accepted a run of the production adapter")
    assert(heldOut(f).isRight, "control: the same freeze with the real runs")
  }

  // ER-6 m-4 (SPEC 24.11): outside the logged evaluation a verified freeze yields completeness
  // counts only, never a label; the full held-out labels are not reachable from outside the module
  test("a verified freeze yields held-out completeness counts only, never labels") {
    val f = realFreeze()
    val lps = right(Evaluation.loadKinds(confR, confW))
    val vf = right(Evaluation.verifyFreeze(queue, lps, model, f, calLabels, calReport))
    val heldPairs = queue.pairs.count(_.split == ReviewSplit.HELD_OUT)
    def completeness(p: Path): HeldOutCompleteness = right(Labels.readHeldOut(queue, p, vf))
    val a = completeness(labels(ReviewSplit.HELD_OUT, _ => "SAME"))
    val b = completeness(labels(ReviewSplit.HELD_OUT, _ => "DIFFERENT"))
    assertEquals(a.kinds.map(_.labelled).sum, heldPairs)
    assertEquals(a.kinds, b.kinds, "completeness depends on the label values")
    assertEquals(
      a.productElementNames.toVector,
      Vector("queueVersion", "labelsFileSha256", "kinds")
    )
    val kindFields = a.kinds.head.productElementNames.toVector
    assertEquals(kindFields, Vector("entityKind", "pairs", "labelled", "unlabelled"))
    val hidden = compileErrors("Labels.readHeldOutLabels")
    assert(hidden.nonEmpty, "the full held-out labels reader is visible outside the module")
  }

  test("held-out validation findings are aggregate counts: no row number, pair ID or value") {
    val f = realFreeze()
    val pairs = queue.pairs.filter(_.split == ReviewSplit.HELD_OUT)
    val p = pairs.head
    def at(c: String) = ReviewCsv.Header.indexOf(c)
    def cells(id: String, label: String) =
      val blank = Vector.fill(ReviewCsv.Header.size)("")
      blank
        .updated(0, id)
        .updated(1, p.entityKind.toString)
        .updated(at("label"), label)
        .updated(at("uncertainty"), "1")
        .updated(at("reviewer"), "et-synthetic")
        .updated(at("reviewed_at"), "2026-11-09")
    val unknown = "cand:v1:" + "d" * 64
    val bad = writeCsv(
      Vector(
        cells(p.reviewPairId, "MAYBE-SAME"),
        cells(p.reviewPairId, "SAME"),
        cells(unknown, "DIFFERENT")
      )
    )
    val v = validate(f, held = bad)
    assert(!v.ok && v.lines.isEmpty, v.toString)
    val out = tmp("bad.json")
    val evaluated = Evaluation.evaluateHeldOut(
      queueDir,
      bad,
      f,
      confR,
      confW,
      calLabels,
      calReport,
      erRuns,
      out
    )
    assert(evaluated.isLeft && !Files.exists(out), "invalid held-out labels were evaluated")
    val r = evaluated.left.toOption.toVector.flatten
    val leaks = Vector(p.reviewPairId, unknown, "MAYBE-SAME", "row ") ++ pairs.map(_.reviewPairId)
    (v.findings ++ r).foreach { line =>
      leaks.foreach(x => assert(!line.contains(x), s"a held-out finding revealed '$x': $line"))
    }
    assert(v.findings.exists(_.contains("of type")), v.findings)
  }

  test("forged: a held-out report named as the calibration report") {
    val text = new String(Files.readAllBytes(heldOutReport), UTF_8)
    val rep = ScholarJson.read[EvaluationReport](text)
    assertEquals(rep.split, ReviewSplit.HELD_OUT, "precondition: a report of the other split")
    val f = forge(calLabels, heldOutReport)
    refusedByBoth("held-out report", f, calLabels, heldOutReport)
  }

  test("forged: a freeze that names no held-out log, or another directory's log") {
    val unbound = forge(calLabels, calReport, log = _ => None)
    assert(heldOut(unbound).isLeft, "a freeze without a bound log unsealed held-out labels")
    val elsewhere = Files.createTempDirectory("et-heldout-elsewhere")
    val foreignLog = elsewhere.toRealPath().resolve(HeldOutLogEntry.FileName).toString
    val foreign = forge(calLabels, calReport, log = _ => Some(foreignLog))
    assert(heldOut(foreign).isLeft, "a freeze bound to another directory's log was accepted")
    assert(!Files.exists(elsewhere.resolve(HeldOutLogEntry.FileName)), "the foreign log was used")
  }

  // ------------------------------------------------------------------ the bound log

  test("a fresh or other location never resets the repeat check; a copied freeze is refused") {
    val f = realFreeze()
    assert(heldOut(f).isRight, "control: first evaluation")
    val again = heldOut(f)
    assert(again.isLeft, "a second evaluation without --acknowledge-repeat was accepted")
    val copy = Files.createTempDirectory("et-heldout-copy").resolve("freeze.json")
    Files.write(copy, Files.readAllBytes(f))
    assert(heldOut(copy).isLeft, "a copied freeze in a fresh directory unsealed held-out labels")
    assert(!Files.exists(copy.getParent.resolve(HeldOutLogEntry.FileName)), "a fresh log started")
    assertEquals(right(Evaluation.readLog(logDir(f))).size, 1, "a refused evaluation was logged")
    val ack = heldOut(f, ack = Some("synthetic repeat for the test"))
    assert(ack.isRight, ack.toString)
    assertEquals(right(Evaluation.readLog(logDir(f))).map(_.sequence), Vector(1, 2))
  }

  test("the report is written before its log entry; a failed append names the written report") {
    val f = realFreeze()
    val out1 = tmp("unlogged.json")
    val failed = heldOut(f, out = out1, append = (_, _) => Left(Vector("synthetic failure")))
    assert(failed.left.exists(_.exists(_.contains("WRITTEN BUT NOT LOGGED"))), failed.toString)
    assert(failed.left.exists(_.exists(_.contains(out1.getFileName.toString))), failed.toString)
    assert(Files.isRegularFile(out1), "the report was not written before the append")
    assertEquals(right(Evaluation.readLog(logDir(f))), Vector.empty)
    val f2 = realFreeze()
    val out2 = tmp("logged.json")
    var checked = false
    def appendAfterReport(d: Path, e: HeldOutLogEntry): Either[Vector[String], Unit] =
      checked = Files.isRegularFile(out2) && e.reportSha256 == sha(out2)
      Evaluation.appendLog(d, e)
    assert(heldOut(f2, out = out2, append = appendAfterReport).isRight)
    assert(checked, "the log entry was appended before its report existed with that SHA-256")
  }

  // ------------------------------------------------------------------ ValidateLabels held-out

  test("ValidateLabels held-out prints the same lines for opposite label distributions") {
    val f = realFreeze()
    val allSame = labels(ReviewSplit.HELD_OUT, _ => "SAME")
    val allDifferent = labels(ReviewSplit.HELD_OUT, _ => "DIFFERENT")
    val a = validate(f, held = allSame)
    val b = validate(f, held = allDifferent)
    assert(a.ok && b.ok, s"${a.findings} ${b.findings}")
    def masked(s: ValidateLabels.Summary) = s.lines.map(_.replaceAll("[0-9a-f]{64}", "<sha>"))
    assertEquals(masked(a), masked(b), "the held-out label distribution leaked")
    val count = "(SAME|DIFFERENT|UNSURE)\\s*[=:]\\s*[0-9]".r
    (a.lines ++ a.findings).foreach(l => assert(count.findFirstIn(l).isEmpty, l))
  }

  test("ValidateLabels held-out without the calibration labels or report stays sealed") {
    val f = realFreeze()
    val full = Vector(
      queueDir.toString,
      heldLabels.toString,
      "--split",
      "held-out",
      "--freeze",
      f.toString,
      "--researcher-config",
      confR.toString,
      "--work-config",
      confW.toString,
      "--adjudicator-model",
      model
    )
    val noReport = ValidateLabels.run(full ++ Vector("--calibration-labels", calLabels.toString))
    assert(!noReport.ok && noReport.lines.isEmpty, noReport.toString)
    val noLabels = ValidateLabels.run(full ++ Vector("--calibration-report", calReport.toString))
    assert(!noLabels.ok && noLabels.lines.isEmpty, noLabels.toString)
  }
