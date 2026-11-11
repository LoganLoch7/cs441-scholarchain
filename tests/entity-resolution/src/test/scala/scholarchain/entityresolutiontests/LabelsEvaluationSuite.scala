package scholarchain.entityresolutiontests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.core.blocking.{CandidateEntityKind, CandidatePairId}
import scholarchain.core.enums.{MatchOutcome, SourceType}
import scholarchain.core.id.MatchDecisionId
import scholarchain.core.json.ScholarJson
import scholarchain.core.model.MatchDecision
import scholarchain.core.provenance.Provenance
import scholarchain.entityresolution.eval.{ErRun, EvalDecision, EvalItem, Evaluation, FreezeFile}
import scholarchain.entityresolution.eval.Metric
import scholarchain.entityresolution.eval.{HeldOutLogEntry, MetricBlock, Metrics, Prediction}
import scholarchain.entityresolution.resolve.{CodeIdentity, ErVersions, ExtrasDigest, KindPolicy}
import scholarchain.entityresolution.resolve.{MatchPath, PolicyDescriptor}
import scholarchain.entityresolution.review.{BuildReviewQueue, FrozenPolicy, GeneratedBy, Labels}
import scholarchain.entityresolution.review.{LoadedQueue, QueueBuilder, QueueDesign, ReviewCsv}
import scholarchain.entityresolution.review.{ReviewInputs, ReviewLabel, ReviewSplit, Stratum}
import scholarchain.entityresolutiontests.ErKit.*

// Requirement 8: labels and evaluation. UNSURE is never a negative; zero-denominator metrics are
// undefined (never 0 or 1); held-out labels are unreadable without a freeze verified by
// Evaluation.verifyFreeze; reversed, duplicate and unknown pair IDs are rejected; a VERSION: note
// is explanatory only (ER-5 ruling, SPEC 13.6).
class LabelsEvaluationSuite extends munit.FunSuite:
  private val R = CandidateEntityKind.RESEARCHER
  private val W = CandidateEntityKind.WORK

  private def work(i: Int) =
    dblpWork(
      s"conf/et/Ev$i",
      s"Evaluation Paper Number $i",
      Some(s"10.5555/ev$i"),
      Vector(s"Ann Evalname$i" -> noIds, s"Bea Evalname$i" -> noIds)
    )

  private def source(i: Int) =
    oaWork(
      s"W870000000$i",
      s"Evaluation Paper Number $i",
      Some(s"10.5555/ev$i"),
      Vector(s"Ann Evalname$i" -> noIds)
    )

  private val evalData = Data((1 to 8).toVector.map(work), (1 to 3).toVector.map(source))

  private lazy val queueDir: Path =
    val (s, b) = writeRuns(Files.createTempDirectory("et-labels-runs"), evalData)
    val out = right(QueueBuilder.build(right(ReviewInputs.load(Vector(s, b)))))
    val dir = Files.createTempDirectory("et-labels-queue").resolve("q")
    right(BuildReviewQueue.write(dir, out))
    dir

  private lazy val queue: LoadedQueue = right(LoadedQueue.load(queueDir))

  private def ids(split: ReviewSplit): Vector[String] =
    queue.pairs.filter(_.split == split).map(_.reviewPairId)

  private def q(s: String) = "\"" + s.replace("\"", "\"\"") + "\""

  private def csv(rows: Vector[Vector[String]]): Path =
    val text = (ReviewCsv.Header +: rows).map(_.map(q).mkString(",")).mkString("\r\n") + "\r\n"
    val p = Files.createTempDirectory("et-labels-file").resolve("labels.csv")
    Files.write(p, (ReviewCsv.Bom + text).getBytes(UTF_8))
    p

  private def row(
      id: String,
      kind: CandidateEntityKind,
      label: String,
      unc: String = "1",
      notes: String = ""
  ): Vector[String] =
    def at(c: String) = ReviewCsv.Header.indexOf(c)
    val blank = Vector.fill(ReviewCsv.Header.size)("")
    blank
      .updated(0, id)
      .updated(1, kind.toString)
      .updated(at("label"), label)
      .updated(at("uncertainty"), unc)
      .updated(at("reviewer"), "et-reviewer")
      .updated(at("reviewed_at"), "2026-11-09")
      .updated(at("notes"), notes)

  private def calibration(rows: Vector[String]*) = Labels.readCalibration(queue, csv(rows.toVector))

  private lazy val calPair = queue.byId(ids(ReviewSplit.CALIBRATION).head)

  test("precondition: the synthetic queue has pairs in both splits") {
    assert(ids(ReviewSplit.CALIBRATION).nonEmpty, queue.manifest.strata)
    assert(ids(ReviewSplit.HELD_OUT).nonEmpty, queue.manifest.strata)
  }

  // ------------------------------------------------------------------ pair IDs

  test("a reversed pair ID (refB, refA) is rejected; a pair and its reverse are one pair") {
    val p = calPair
    val reversed = CandidatePairId.of(p.entityKind, ref(p.refB), ref(p.refA)).value
    assertNotEquals(reversed, p.reviewPairId, "precondition")
    assert(!queue.byId.contains(reversed), "the reversed pair is not a second queue pair")
    assert(calibration(row(reversed, p.entityKind, "SAME")).isLeft, "reversed pair ID accepted")
  }

  test("an upper-cased or padded-out unknown pair ID is rejected") {
    val p = calPair
    val upper = "cand:v1:" + p.reviewPairId.stripPrefix("cand:v1:").toUpperCase
    assert(calibration(row(upper, p.entityKind, "SAME")).isLeft, "upper-case hex accepted")
    val unknown = "cand:v1:" + "e" * 64
    assert(calibration(row(unknown, p.entityKind, "SAME")).isLeft, "unknown pair ID accepted")
  }

  test("duplicate rows are rejected, also when they disagree") {
    val p = calPair
    val r1 = row(p.reviewPairId, p.entityKind, "SAME")
    val r2 = row(p.reviewPairId, p.entityKind, "DIFFERENT")
    assert(calibration(r1, r2).isLeft, "conflicting duplicate rows accepted")
    assert(calibration(r1, r1).isLeft, "identical duplicate rows accepted")
  }

  test("a row naming a pair of the other entity kind is rejected") {
    val p = calPair
    val other = if p.entityKind == R then W else R
    assert(calibration(row(p.reviewPairId, other, "SAME")).isLeft)
  }

  // ------------------------------------------------------------------ UNSURE and VERSION:

  private def item(label: Option[ReviewLabel], prediction: Prediction): EvalItem =
    EvalItem(
      "cand:v1:" + "a" * 64,
      R,
      Stratum.R_RANDOM,
      ReviewSplit.CALIBRATION,
      GeneratedBy.MATCH_CANDIDATE,
      label,
      prediction,
      Some(MatchPath.PROBABILISTIC),
      Some(0.5),
      1.0
    )

  test("UNSURE is never a negative and never a positive") {
    val b = Metrics.block(
      "t",
      Vector(
        item(Some(ReviewLabel.SAME), Prediction.ACCEPTED),
        item(Some(ReviewLabel.UNSURE), Prediction.ACCEPTED),
        item(Some(ReviewLabel.UNSURE), Prediction.REJECTED),
        item(None, Prediction.REJECTED)
      )
    )
    assertEquals((b.same, b.different, b.unsure, b.unlabelled), (1, 0, 2, 1))
    assertEquals((b.truePositives, b.falsePositives, b.trueNegatives), (1, 0, 0))
    assertEquals(b.precision.value, Some(1.0))
    assertEquals(b.abstentionRate.denominator, 1.0)
  }

  // ER-5 human ruling (SPEC 13.6): a VERSION: note is explanatory only; the label stands
  test("a VERSION: note never changes or excludes the human's label") {
    val p = calPair
    val note = "VERSION: preprint vs journal"
    val parents = Vector(sourceRunId, blockingRunId)
    val runs = Vector(R, W).map(k => ErRun(manifest(erRunId, parents, Map.empty), k, Map.empty))
    Vector("SAME" -> ReviewLabel.SAME, "DIFFERENT" -> ReviewLabel.DIFFERENT).foreach { (s, l) =>
      val labels = right(calibration(row(p.reviewPairId, p.entityKind, s, notes = note)))
      val h = labels.labels.head
      assertEquals(h.label, l)
      assertEquals(Labels.effectiveLabel(h), l, "a VERSION: note converted the label")
      assert(Labels.versionRuleFindings(labels).isEmpty, "a VERSION: note produced a finding")
      val items = right(Evaluation.join(queue, labels, runs))
      assertEquals(items.find(_.pairId == p.reviewPairId).get.label, Some(l))
      val b = Metrics.block("t", items)
      val expected = if l == ReviewLabel.SAME then (1, 0, 0) else (0, 1, 0)
      assertEquals((b.same, b.different, b.unsure), expected)
    }
  }

  // ER-8 (SPEC 26.6): a resolver CONFLICT is joined as CONFLICT for every human label; it is never
  // a REJECTED / DIFFERENT prediction, a true negative or a true/false positive (synthetic labels)
  test(
    "ER-8: a CONFLICT decision joins as CONFLICT, never as a DIFFERENT prediction or a negative"
  ) {
    val p = calPair
    val (a, b) = (ref(p.refA), ref(p.refB))
    val pv = (if p.entityKind == R then researcherP0 else workP0).policyVersion
    val parents = Vector(sourceRunId, blockingRunId)
    val d = MatchDecision(
      MatchDecisionId.of(a, b, pv, erRunId),
      a,
      b,
      Map.empty,
      Vector("path:EXACT_ID", "scoreConfidence=0.99"),
      MatchOutcome.CONFLICT,
      0.99,
      Vector("SYNTHETIC_CONFLICT"),
      pv,
      None,
      createdAt,
      erRunId,
      Provenance(
        SourceType.SCHOLARCHAIN,
        inputRunIds = parents,
        supportRef = Some(p.reviewPairId),
        step = ErVersions.DecideStep,
        stepVersion = ErVersions.StepVersion,
        policyVersion = Some(pv),
        runId = erRunId
      )
    )
    val ev = right(ErRun.parse(d))
    val runs = Vector(R, W).map { k =>
      val byPair: Map[String, EvalDecision] =
        if k == p.entityKind then Map(p.reviewPairId -> ev) else Map.empty
      ErRun(manifest(erRunId, parents, Map.empty), k, byPair)
    }
    Vector("SAME", "DIFFERENT", "UNSURE").foreach { s =>
      val labels = right(calibration(row(p.reviewPairId, p.entityKind, s)))
      val items = right(Evaluation.join(queue, labels, runs))
      val it = items.find(_.pairId == p.reviewPairId).get
      assertEquals(
        it.prediction,
        Prediction.CONFLICT,
        s"$s: the CONFLICT was joined as another one"
      )
      val m = Metrics.block("t", items)
      val counts = (m.truePositives, m.falsePositives, m.trueNegatives, m.rejectedSame)
      assertEquals(counts, (0, 0, 0, 0), s"$s: a CONFLICT was counted as decided")
      val rejected = m.confusion.find(_.prediction == Prediction.REJECTED).get
      assertEquals((rejected.same, rejected.different, rejected.unsure), (0, 0, 0), s)
      if s == "UNSURE" then
        assertEquals((m.same, m.different, m.unsure), (0, 0, 1))
        assertUndefined("decisionCoverage", m.decisionCoverage)
        assertUndefined("conflictRate", m.conflictRate)
      else assertEquals(m.conflictRate.value, Some(1.0), s)
    }
  }

  test("a VERSION: row labelled UNSURE with uncertainty 3 has no finding") {
    val p = calPair
    val ok = row(p.reviewPairId, p.entityKind, "UNSURE", unc = "3", notes = "VERSION: preprint")
    assert(Labels.versionRuleFindings(right(calibration(ok))).isEmpty)
  }

  // ------------------------------------------------------------------ zero denominators

  private def metrics(b: MetricBlock): Vector[(String, Metric)] = Vector(
    "precision" -> b.precision,
    "decidedRecall" -> b.decidedRecall,
    "endToEndRecall" -> b.endToEndRecall,
    "f1" -> b.f1,
    "f1Decided" -> b.f1Decided,
    "decisionCoverage" -> b.decisionCoverage,
    "unresolvedRate" -> b.unresolvedRate,
    "conflictRate" -> b.conflictRate,
    "abstentionRate" -> b.abstentionRate,
    "candidateGenerationCoverage" -> b.candidateGenerationCoverage,
    "generatedPrecision" -> b.generatedPrecision,
    "generatedRecall" -> b.generatedRecall,
    "generatedF1" -> b.generatedF1
  )

  private def assertUndefined(name: String, m: Metric): Unit =
    assertEquals(m.value, None, s"$name with a zero denominator has a value: $m")
    assert(m.undefined.exists(_.nonEmpty), s"$name has no undefined reason: $m")

  test("with no SAME/DIFFERENT label every metric is undefined, never 0 or 1") {
    val scopes = Vector(
      Vector.empty[EvalItem],
      Vector(item(Some(ReviewLabel.UNSURE), Prediction.ACCEPTED), item(None, Prediction.REJECTED))
    )
    scopes.foreach { xs =>
      metrics(Metrics.block("t", xs)).foreach((n, m) => assertUndefined(n, m))
      val w = Metrics.weighted(xs)
      val weighted = Vector("w.p" -> w.precision, "w.r" -> w.endToEndRecall, "w.f1" -> w.f1)
      weighted.foreach((n, m) => assertUndefined(n, m))
      Metrics.paths(xs).foreach { p =>
        assertUndefined(s"${p.path}.precision", p.precision)
        assertUndefined(s"${p.path}.recall", p.recall)
      }
    }
  }

  test("only DIFFERENT pairs, all REJECTED: precision and recall are undefined, not 0") {
    val rejected = item(Some(ReviewLabel.DIFFERENT), Prediction.REJECTED)
    val b = Metrics.block("t", Vector.fill(3)(rejected))
    assertUndefined("precision", b.precision)
    assertUndefined("endToEndRecall", b.endToEndRecall)
    assertUndefined("f1", b.f1)
    assertEquals(b.decisionCoverage.value, Some(1.0))
  }

  test("P = 0 and R = 0 give an undefined F1, not 0") {
    val xs = Vector(
      item(Some(ReviewLabel.DIFFERENT), Prediction.ACCEPTED),
      item(Some(ReviewLabel.SAME), Prediction.REJECTED)
    )
    val b = Metrics.block("t", xs)
    assertEquals(b.precision.value, Some(0.0))
    assertEquals(b.endToEndRecall.value, Some(0.0))
    assertUndefined("f1", b.f1)
  }

  // ------------------------------------------------------------------ frozen policy

  private val model = "none-unavailable"
  private val p0 = Vector(researcherP0, workP0)
  private def digestOf(kinds: Vector[KindPolicy], m: String = model): String =
    PolicyDescriptor.of(kinds, m).digest

  private val frozenAt = "2026-11-09T00:00:00Z"

  private def record(digest: String, queueVersion: String = QueueDesign.QueueVersion) =
    FrozenPolicy.Record(combined, digest, queueVersion, "0" * 64, frozenAt)

  // the combined version of the threshold set in force (p0r12; p0 and p0r2 to p0r11 are retired,
  // SPEC 27.11)
  private val combined = "er-resolution-v1.p0r12"

  test("a Verified freeze can only be created by FrozenPolicy.verify") {
    val errors = compileErrors("""new FrozenPolicy.Verified("a", "b", "c", "d")""")
    assert(errors.nonEmpty, "FrozenPolicy.Verified was constructed outside verify")
  }

  test("the policy digest changes with every threshold, the version and the model") {
    val base = digestOf(p0)
    val r = researcherP0
    val variants = Vector(
      Vector(r.copy(accept = 0.951), workP0),
      Vector(r.copy(reject = 0.11), workP0),
      Vector(r.copy(llmMin = 0.49), workP0),
      Vector(r.copy(llmMax = 0.94), workP0),
      Vector(r, workP0.copy(accept = 0.96)),
      Vector(r.copy(policyVersion = "er-resolution-v1.p1.researcher", thresholdSet = "p1"), workP0)
    )
    variants.foreach(v => assertNotEquals(digestOf(v), base, v))
    assertNotEquals(digestOf(p0, "et-other-model"), base)
  }

  test("a freeze record for another policy digest, version or queue is refused") {
    val current = digestOf(p0)
    val v = combined
    val qv = QueueDesign.QueueVersion
    assert(FrozenPolicy.verify(record(current), v, current, qv).isRight, "control")
    val changed = digestOf(Vector(researcherP0.copy(accept = 0.96), workP0))
    assert(FrozenPolicy.verify(record(current), v, changed, qv).isLeft, "policy changed")
    val otherModel = digestOf(p0, "et-other-model")
    assert(FrozenPolicy.verify(record(current), v, otherModel, qv).isLeft, "model changed")
    assert(FrozenPolicy.verify(record(current), "er-resolution-v1.p1", current, qv).isLeft)
    assert(FrozenPolicy.verify(record(current, "er-review-v0"), v, current, qv).isLeft)
    assert(FrozenPolicy.verify(record(current.toUpperCase), v, current.toUpperCase, qv).isLeft)
  }

  // ER-5 m3 (SPEC 24.5): a FrozenPolicy.Verified alone never unseals held-out labels, even when it
  // matches; only Evaluation.verifyFreeze can mint the Evaluation.VerifiedFreeze token
  test("a FrozenPolicy.Verified never unseals held-out labels, whatever it matches") {
    val heldOutCsv = queueDir.resolve(QueueDesign.HeldOutCsv)
    val d = digestOf(p0)
    val good = right(FrozenPolicy.verify(record(d), combined, d, QueueDesign.QueueVersion))
    assert(Labels.readHeldOut(queue, heldOutCsv, good).isLeft, "a matching Verified unsealed them")
    val other = right(FrozenPolicy.verify(record(d, "er-review-v9"), combined, d, "er-review-v9"))
    assert(Labels.readHeldOut(queue, heldOutCsv, other).isLeft, "another queue's freeze read it")
  }

  test("an Evaluation.VerifiedFreeze cannot be constructed outside verifyFreeze") {
    // well-typed arguments, so the only possible error is the private constructor
    val errors = compileErrors("""new Evaluation.VerifiedFreeze(null, "a", "b", null, null)""")
    assert(errors.contains("cannot be accessed") || errors.contains("private"), errors)
  }

  test("held-out pairs are never readable through the calibration reader") {
    val h = queue.byId(ids(ReviewSplit.HELD_OUT).head)
    assert(calibration(row(h.reviewPairId, h.entityKind, "SAME")).isLeft)
  }

  test("a freeze file whose descriptor does not hash to its digest is rejected") {
    val descriptor = PolicyDescriptor.of(p0, model)
    def write(f: FreezeFile): Path =
      val p = Files.createTempDirectory("et-freeze").resolve("freeze.json")
      Files.write(p, ScholarJson.write(f, indent = 2).getBytes(UTF_8))
      p
    // ER-3 F3/F4 (SPEC 19.3): a freeze file also records the calibration report SHA-256, the
    // code identity and the extra-identifier digest; a file lacking any of them is refused.
    // ER-8: the control names the in-force set p0r7 and an identity of the current method.
    val code = CodeIdentity("f" * 40, "clean", "2" * 64, CodeIdentity.Method, "3" * 64, "4" * 64)
    val file = FreezeFile(
      FreezeFile.Schema,
      record(descriptor.digest),
      descriptor,
      Some("1" * 64),
      Some(code),
      Some(ExtrasDigest.Empty),
      Some("/nonexistent/" + HeldOutLogEntry.FileName),
      Some(ErVersions.TreeStateSource)
    )
    assert(Evaluation.readFreeze(write(file)).isRight, "control")
    val loosened = descriptor.copy(kinds = Vector(researcherP0.copy(accept = 0.5), workP0))
    assert(Evaluation.readFreeze(write(file.copy(descriptor = loosened))).isLeft)
    // ER-8 m7 (SPEC 26.5): v1, v2 and v3 freeze files are refused; the control above is v4
    assertEquals(FreezeFile.Schema, "er-policy-freeze-v4")
    Vector("er-policy-freeze-v1", "er-policy-freeze-v2", "er-policy-freeze-v3").foreach { s =>
      val schema = file.copy(schemaVersion = s)
      assert(Evaluation.readFreeze(write(schema)).isLeft, s"$s accepted")
    }
    val incomplete = Vector(
      "no report SHA" -> file.copy(calibrationReportSha256 = None),
      "bad report SHA" -> file.copy(calibrationReportSha256 = Some("x")),
      "no code identity" -> file.copy(code = None),
      "no extras digest" -> file.copy(extraIdentifiersDigest = None)
    )
    incomplete.foreach((why, f) => assert(Evaluation.readFreeze(write(f)).isLeft, why))
  }
