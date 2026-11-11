package scholarchain.entityresolution.resolve

import java.nio.file.{Files, Path, Paths}

import scholarchain.core.model.DblpRecordType
import scholarchain.entityresolution.io.Loaded
import scholarchain.entityresolution.review.*
import scholarchain.entityresolution.review.ReviewFixtures.right

/** ER-8 m1 (p0r7, SPEC.md section 26.2): a duplicate key in any keyed input dataset - identical or
  * conflicting - rejects the whole input BEFORE any keyed map is built, so no decision, evidence,
  * review queue or output is produced. Valid inputs are not rejected.
  */
class DuplicateInputKeysSuite extends munit.FunSuite:
  private lazy val in: ReviewInputs = ErFixtures.inputs(ErFixtures.base)

  private def dupOf[T](xs: Vector[Loaded[T]], extra: T): Vector[Loaded[T]] =
    xs :+ Loaded(extra, xs.head.origin.copy(line = 99L))

  /** (case name, inputs with the duplicate, expected dataset, expected key name, expected key). */
  private lazy val variants: Vector[(String, ReviewInputs, String, String, String)] =
    val w0 = in.works.head.value
    val w1 = in.works(1).value
    val m0 = in.metadata.head.value
    val m1 = in.metadata(1).value
    val s0 = in.sourceWorks.head.value
    val s1 = in.sourceWorks(1).value
    val p0 = in.persons.head.value
    val other = ReviewFixtures.person(ReviewFixtures.orcidOther, "Zed", "Other", Vector.empty)
    val g0 = in.signatures.head.value
    val g1 = in.signatures(1).value
    val c0 = in.candidates.head.value
    val x0 = in.groups.head.value
    val x1 = in.groups(1).value
    val workDs = "dblp-sparql-extract/work"
    val metaDs = "dblp-sparql-extract/dblp-work-metadata"
    Vector(
      ("work identical", in.copy(works = dupOf(in.works, w0)), workDs, "workId", w0.workId.value),
      (
        "work conflicting",
        in.copy(works = dupOf(in.works, w1.copy(workId = w0.workId))),
        workDs,
        "workId",
        w0.workId.value
      ),
      (
        "metadata identical",
        in.copy(metadata = dupOf(in.metadata, m0)),
        metaDs,
        "workId",
        m0.workId.value
      ),
      (
        "metadata conflicting (another record type)",
        in.copy(metadata =
          dupOf(in.metadata, m0.copy(recordType = DblpRecordType.ARTICLE, journal = Some("CoRR")))
        ),
        metaDs,
        "workId",
        m0.workId.value
      ),
      (
        "metadata conflicting (another row under the key)",
        in.copy(metadata = dupOf(in.metadata, m1.copy(workId = m0.workId))),
        metaDs,
        "workId",
        m0.workId.value
      ),
      (
        "source-work identical",
        in.copy(sourceWorks = dupOf(in.sourceWorks, s0)),
        "source-normalize/source-work",
        "sourceRecordId",
        s0.sourceRecordId.value
      ),
      (
        "source-work conflicting",
        in.copy(sourceWorks = dupOf(in.sourceWorks, s1.copy(sourceRecordId = s0.sourceRecordId))),
        "source-normalize/source-work",
        "sourceRecordId",
        s0.sourceRecordId.value
      ),
      (
        "source-person identical",
        in.copy(persons = dupOf(in.persons, p0)),
        "source-normalize/source-person",
        "sourceRecordId",
        p0.sourceRecordId.value
      ),
      (
        "source-person conflicting (same ORCID, other name)",
        in.copy(persons = dupOf(in.persons, p0.copy(givenNames = Some("Augusta")))),
        "source-normalize/source-person",
        "ref",
        p0.ref.get.value
      ),
      (
        "source-person conflicting (other record under the record ID)",
        in.copy(persons = dupOf(in.persons, other.copy(sourceRecordId = p0.sourceRecordId))),
        "source-normalize/source-person",
        "sourceRecordId",
        p0.sourceRecordId.value
      ),
      (
        "signature identical",
        in.copy(signatures = dupOf(in.signatures, g0)),
        "candidate-signature/candidate-signature",
        "ref",
        g0.ref.value
      ),
      (
        "signature conflicting",
        in.copy(signatures = dupOf(in.signatures, g1.copy(ref = g0.ref))),
        "candidate-signature/candidate-signature",
        "ref",
        g0.ref.value
      ),
      (
        "match-candidate identical",
        in.copy(candidates = dupOf(in.candidates, c0)),
        "candidate-join/match-candidate",
        "pairId",
        c0.pairId.value
      ),
      (
        "match-candidate conflicting",
        in.copy(candidates = dupOf(in.candidates, c0.copy(features = Map.empty))),
        "candidate-join/match-candidate",
        "pairId",
        c0.pairId.value
      ),
      (
        "exact-identifier-group identical",
        in.copy(groups = dupOf(in.groups, x0)),
        "exact-identifier/exact-identifier-group",
        "scheme+normalizedValue",
        s"${x0.scheme}:${x0.normalizedValue}"
      ),
      (
        "exact-identifier-group conflicting",
        in.copy(groups =
          dupOf(in.groups, x1.copy(scheme = x0.scheme, normalizedValue = x0.normalizedValue))
        ),
        "exact-identifier/exact-identifier-group",
        "scheme+normalizedValue",
        s"${x0.scheme}:${x0.normalizedValue}"
      )
    )

  test("ER-8 m1 control: the valid fixture inputs are not rejected") {
    assertEquals(InputChecks.uniqueKeys(in), Vector.empty)
    assert(VerifiedInputs.verify(in, ErFixtures.blockingConfig, Vector.empty).isRight)
    assert(QueueBuilder.build(in).isRight)
  }

  test("ER-8 m1: identical AND conflicting duplicates of every checked key are rejected") {
    assert(variants.size == 16)
    variants.foreach { (name, dup, ds, keyName, key) =>
      val expected = s"$ds: duplicate key $keyName '$key' (2 records"
      val found = InputChecks.uniqueKeys(dup)
      assert(found.exists(_.startsWith(expected)), s"$name: $found")
      // every consumer refuses it first, before building any keyed map or deciding anything
      val v = VerifiedInputs.verify(dup, ErFixtures.blockingConfig, Vector.empty)
      assert(v.left.exists(_.exists(_.startsWith(expected))), s"$name: $v")
      val q = QueueBuilder.build(dup)
      assert(q.left.exists(_.exists(_.startsWith(expected))), s"$name: $q")
      val sm = InputChecks.signaturesMatchSources(dup)
      assert(sm.exists(_.startsWith(expected)), s"$name: $sm")
    }
  }

  test("ER-8 m1: maps over input records never silently keep one of duplicate rows") {
    val m0 = in.metadata.head.value
    val dupMeta = in.copy(metadata = dupOf(in.metadata, m0.copy(booktitle = Some("OTHERCONF"))))
    // a hand-built VerifiedInputs that skipped verify: record evidence throws, never collapses
    val v = ErFixtures.verified(ErFixtures.base)
    intercept[IllegalStateException](v.copy(in = dupMeta).records)
    intercept[IllegalStateException](Contexts(dupMeta))
    val ok = InputChecks.uniqueMap("d", "k", Vector("a", "b"))(identity)(_.length)
    assertEquals(ok, Map("a" -> 1, "b" -> 1))
    val e = intercept[IllegalStateException](
      InputChecks.uniqueMap("d", "k", Vector("a", "b", "a"))(identity)(identity)
    )
    assert(e.getMessage.contains("d: duplicate key k 'a' (2 records"), e.getMessage)
  }

  // ------------------------------------------------------------------ on disk, end to end

  private def policyFile(name: String): Path =
    Vector(Paths.get("modules/entity-resolution/policy", name), Paths.get("policy", name))
      .find(Files.isRegularFile(_))
      .getOrElse(fail(s"policy file $name not found"))

  private def runArgs(dirs: Vector[Path], out: Path): Vector[String] =
    Vector(
      "--kind",
      "WORK",
      "--config",
      policyFile("er-resolution-v1.p0r12.work.conf").toString,
      "--out",
      out.toString,
      "--code-revision",
      "0123456789abcdef0123456789abcdef01234567",
      "--run-id",
      "run-66666666-6666-4666-8666-666666666666",
      "--created-at",
      "2026-11-08T12:00:00Z",
      "--tree-state",
      "dirty"
    ) ++ dirs.map(_.toString)

  private def withMetadata(rows: Vector[scholarchain.core.model.DblpWorkMetadata]): Vector[Path] =
    ReviewFixtures.writeRuns(
      Files.createTempDirectory("er8-dup"),
      sourceOverride = Map(
        ("dblp-sparql-extract", "dblp-work-metadata") ->
          ReviewFixtures.df("dblp-sparql-extract", "dblp-work-metadata", rows)
      )
    )

  test("ER-8 m1: duplicate dblp-work-metadata rows on disk: no run output, no review queue") {
    val m = ReviewFixtures.metadata
    val cases = Vector(
      "identical" -> (m :+ m.head),
      "conflicting" -> (m :+ m.head.copy(booktitle = Some("OTHERCONF")))
    )
    cases.foreach { (name, rows) =>
      val dirs = withMetadata(rows)
      val expected =
        s"dblp-sparql-extract/dblp-work-metadata: duplicate key workId '${m.head.workId.value}' " +
          "(2 records"
      val load = ReviewInputs.load(dirs)
      assert(load.left.exists(_.exists(_.startsWith(expected))), s"$name: $load")
      val out = Files.createTempDirectory("er8-dup-out").resolve("run")
      val r = RunResolution.run(runArgs(dirs, out))
      assert(r.left.exists(_.exists(_.startsWith(expected))), s"$name: $r")
      assert(!Files.exists(out), s"$name: run output written")
      val q = Files.createTempDirectory("er8-dup-q").resolve("queue")
      val b = BuildReviewQueue.run(dirs.map(_.toString) :+ q.toString)
      assert(b.left.exists(_.exists(_.startsWith(expected))), s"$name: $b")
      assert(!Files.exists(q), s"$name: queue written")
    }
    // control: the same fixture without the duplicate runs and builds its queue
    val dirs = withMetadata(m)
    val out = Files.createTempDirectory("er8-ok").resolve("run")
    assert(RunResolution.run(runArgs(dirs, out)).isRight)
    val q = Files.createTempDirectory("er8-ok-q").resolve("queue")
    assert(BuildReviewQueue.run(dirs.map(_.toString) :+ q.toString).isRight)
  }

  test("ER-8 m1: duplicate strata rows in a queue manifest are refused by the queue loader") {
    val dirs = withMetadata(ReviewFixtures.metadata)
    val q = Files.createTempDirectory("er8-strata").resolve("queue")
    val (out, _) = right(BuildReviewQueue.run(dirs.map(_.toString) :+ q.toString))
    assert(LoadedQueue.load(q).isRight)
    val m = out.manifest
    assert(m.strata.nonEmpty)
    val bad = m.copy(strata = m.strata :+ m.strata.head)
    val q2 = Files.createTempDirectory("er8-strata2")
    out.files.foreach { (n, bytes) =>
      val p = q2.resolve(n)
      Option(p.getParent).foreach(Files.createDirectories(_))
      if n == QueueDesign.ManifestFile then
        Files.write(p, scholarchain.core.json.ScholarJson.write(bad).getBytes("UTF-8"))
      else Files.write(p, bytes)
    }
    val r = LoadedQueue.load(q2)
    assert(r.left.exists(_.exists(_.contains("duplicate key strata"))), r.toString)
  }
