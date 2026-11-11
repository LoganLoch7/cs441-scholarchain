package scholarchain.entityresolution.review

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.entityresolution.review.ReviewFixtures.*

class LabelsSuite extends munit.FunSuite:
  private lazy val queueDir: Path =
    val in = right(ReviewInputs.load(writeRuns(Files.createTempDirectory("er-labels"))))
    val out = right(QueueBuilder.build(in))
    val d = Files.createTempDirectory("er-labels-q").resolve("q")
    right(BuildReviewQueue.write(d, out))
    d

  private lazy val queue: LoadedQueue = right(LoadedQueue.load(queueDir))

  private def ids(split: ReviewSplit): Vector[String] =
    queue.pairs.filter(_.split == split).map(_.reviewPairId)

  private def csv(
      rows: Vector[Vector[String]],
      header: Vector[String] = ReviewCsv.Header
  ): Array[Byte] =
    def q(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
    (ReviewCsv.Bom + (header +: rows).map(_.map(q).mkString(",")).mkString("\r\n") + "\r\n")
      .getBytes(UTF_8)

  private def row(
      id: String,
      label: String,
      unc: String = "1",
      reviewer: String = "reviewer-a",
      at: String = "2026-11-09",
      notes: String = ""
  ): Vector[String] =
    val kind = queue.byId(id).entityKind.toString
    val blank = Vector.fill(ReviewCsv.Header.size)("")
    blank
      .updated(0, id)
      .updated(1, kind)
      .updated(ReviewCsv.Header.indexOf("label"), label)
      .updated(ReviewCsv.Header.indexOf("uncertainty"), unc)
      .updated(ReviewCsv.Header.indexOf("reviewer"), reviewer)
      .updated(ReviewCsv.Header.indexOf("reviewed_at"), at)
      .updated(ReviewCsv.Header.indexOf("notes"), notes)

  private def cal(bytes: Array[Byte]) = Labels.validate(queue, ReviewSplit.CALIBRATION, bytes)

  test("the queue loads and both splits are non-empty") {
    assert(ids(ReviewSplit.CALIBRATION).nonEmpty)
    assert(ids(ReviewSplit.HELD_OUT).nonEmpty)
  }

  test(
    "a valid labels file is read; UNSURE stays distinct from DIFFERENT; unlabelled pairs are listed"
  ) {
    val c = ids(ReviewSplit.CALIBRATION)
    assume(c.size >= 3)
    val bytes = csv(
      Vector(
        row(c(0), "SAME"),
        row(c(1), "UNSURE", unc = "3", notes = "names differ, \"maybe\", same team"),
        row(c(2), "DIFFERENT", unc = "2", at = "2026-11-09T10:00:00Z")
      )
    )
    val ls = right(cal(bytes))
    assertEquals(
      ls.labels.map(_.label),
      Vector(ReviewLabel.SAME, ReviewLabel.UNSURE, ReviewLabel.DIFFERENT)
    )
    assertEquals(ls.labels(1).notes, "names differ, \"maybe\", same team")
    assertEquals(ls.unlabelled.size, c.size - 3)
    assert(ls.labels.forall(_.labelsFileSha256 == scholarchain.core.id.Hashing.sha256Hex(bytes)))
    assertEquals(ls.labels.map(_.row), Vector(2, 3, 4))
  }

  test("the generated blank CSV itself is a valid, fully unlabelled labels file") {
    val bytes = Files.readAllBytes(queueDir.resolve(QueueDesign.CalibrationCsv))
    val ls = right(cal(bytes))
    assert(ls.labels.isEmpty)
    assertEquals(ls.unlabelled, ids(ReviewSplit.CALIBRATION))
  }

  test("unknown pair IDs are rejected") {
    val bad = row(ids(ReviewSplit.CALIBRATION).head, "SAME").updated(0, "cand:v1:" + "f" * 64)
    assert(cal(csv(Vector(bad))).isLeft)
  }

  test("duplicate rows are rejected") {
    val id = ids(ReviewSplit.CALIBRATION).head
    assert(cal(csv(Vector(row(id, "SAME"), row(id, "SAME")))).isLeft)
  }

  test("labels outside the vocabulary are rejected (case-sensitive; no YES/NO, no lowercase)") {
    val id = ids(ReviewSplit.CALIBRATION).head
    Vector("same", "YES", "MATCH", "0", "NOT_SAME").foreach(l =>
      assert(cal(csv(Vector(row(id, l)))).isLeft, l)
    )
  }

  test("a labelled row without reviewer, with bad uncertainty or without a date is rejected") {
    val id = ids(ReviewSplit.CALIBRATION).head
    assert(cal(csv(Vector(row(id, "SAME", reviewer = "")))).isLeft)
    assert(cal(csv(Vector(row(id, "SAME", unc = "4")))).isLeft)
    assert(cal(csv(Vector(row(id, "SAME", unc = "")))).isLeft)
    assert(cal(csv(Vector(row(id, "SAME", at = "yesterday")))).isLeft)
    assert(cal(csv(Vector(row(id, "", unc = "2")))).isLeft)
  }

  test("held-out pairs cannot be read through the calibration reader") {
    val h = ids(ReviewSplit.HELD_OUT).head
    val r = cal(csv(Vector(row(h, "SAME"))))
    assert(r.left.exists(_.exists(_.contains("HELD_OUT"))), r)
  }

  test("ER-6 m-3: the package-private validator never reads HELD_OUT, even a valid file") {
    val h = ids(ReviewSplit.HELD_OUT).head
    val ok = csv(Vector(row(h, "SAME")))
    val r = Labels.validate(queue, ReviewSplit.HELD_OUT, ok)
    assert(r.left.exists(_.exists(_.contains("never reads HELD_OUT"))), r)
    // calibration still validates through it
    val c = ids(ReviewSplit.CALIBRATION).head
    assert(cal(csv(Vector(row(c, "SAME")))).isRight)
  }

  test("held-out labels are sealed: the frozen-policy guard refuses any record not matching") {
    val rec = FrozenPolicy.Record(
      "er-resolution-v1.p0",
      "0" * 64,
      QueueDesign.QueueVersion,
      "0" * 64,
      "2026-11-09T00:00:00Z"
    )
    val v = "er-resolution-v1.p0"
    val q = QueueDesign.QueueVersion
    assert(FrozenPolicy.verify(rec, v, "0" * 64, q).isRight)
    assert(FrozenPolicy.verify(rec, v, "1" * 64, q).isLeft, "policy digest changed")
    assert(FrozenPolicy.verify(rec, "er-resolution-v1.p1", "0" * 64, q).isLeft, "other version")
    assert(FrozenPolicy.verify(rec, v, "0" * 64, "er-review-v2").isLeft, "other queue")
    assert(FrozenPolicy.verify(rec.copy(frozenAt = "2026-11-09"), v, "0" * 64, q).isLeft)
    assert(FrozenPolicy.verify(rec.copy(calibrationLabelsSha256 = "x"), v, "0" * 64, q).isLeft)
  }

  test("a missing required column or a modified queue is rejected") {
    val header = ReviewCsv.Header.filterNot(_ == "reviewer")
    assert(cal(csv(Vector.empty, header)).isLeft)
    val copy = Files.createTempDirectory("er-labels-mod")
    Vector(
      QueueDesign.QueueFile,
      QueueDesign.ManifestFile,
      QueueDesign.CalibrationCsv,
      QueueDesign.HeldOutCsv
    )
      .foreach(n => Files.copy(queueDir.resolve(n), copy.resolve(n)))
    val q = copy.resolve(QueueDesign.QueueFile)
    q.toFile.setWritable(true)
    Files.write(q, Files.readAllBytes(q).dropRight(1) ++ " \n".getBytes(UTF_8))
    assert(LoadedQueue.load(copy).isLeft)
  }

  test("CSV parsing handles quotes, commas, embedded newlines, CRLF and a BOM") {
    val text = ReviewCsv.Bom + "a,\"b,c\",\"d\"\"e\"\r\n\"multi\nline\",,x\n"
    assertEquals(
      right(ReviewCsv.parse(text)),
      Vector(Vector("a", "b,c", "d\"e"), Vector("multi\nline", "", "x"))
    )
    assert(ReviewCsv.parse("\"open").isLeft)
    assert(ReviewCsv.parse("a\"b").isLeft)
  }

  test("formula-like source text is neutralised in the CSV") {
    assertEquals(ReviewCsv.neutralize("=HYPERLINK(1)"), "'=HYPERLINK(1)")
    assertEquals(ReviewCsv.neutralize("-x"), "'-x")
    assertEquals(ReviewCsv.neutralize("Ada"), "Ada")
  }
