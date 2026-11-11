package scholarchain.entityresolutiontests

import java.nio.file.{Files, Path}

import scholarchain.core.blocking.{CandidateBlock, CandidateBlockMember, CandidateSignature}
import scholarchain.core.blocking.{MatchCandidate, WorkSignature}
import scholarchain.core.enums.IdentifierScheme
import scholarchain.core.model.{DblpWorkMetadata, ExactIdentifierGroup, SourcePerson, SourceWork}
import scholarchain.core.model.WorkRecord
import scholarchain.entityresolution.resolve.RunResolution
import scholarchain.entityresolution.review.{BuildReviewQueue, InputChecks, ReviewInputs}
import scholarchain.entityresolutiontests.ErKit.*

// ER-8 m1 (SPEC 26.2), independent adversarial coverage: a duplicated key in any checked input
// dataset, identical or conflicting, is rejected through BOTH public entry points (RunResolution and
// BuildReviewQueue) before any output directory exists; near-duplicates that are distinct records
// (same title / different workId, same name / different ref, same identifier value / different
// scheme) are not rejected. Synthetic records only; temp directories only.
class DuplicateKeyAdversarialSuite extends munit.FunSuite:
  private val runId = "run-e1111111-1111-4111-8111-111111111111"
  private val createdAt = "2026-11-09T11:00:00Z"

  private val ann = "Ann Dupkey" -> Vector(orc -> orcidA)
  private val bea = "Bea Dupkey" -> noIds
  private val title1 = "Duplicate Key Paper One"
  private val title2 = "Duplicate Key Paper Two"

  private val w1 = dblpWork("conf/et/Dk1", title1, Some("10.5555/dk1"), Vector(ann))
  private val w2 = dblpWork("conf/et/Dk2", title2, None, Vector(bea))
  // near-duplicate: same title as w1, different workId (and no DOI, so no shared DOI group)
  private val w3 = dblpWork("conf/et/Dk3", title1, None, Vector(bea))
  private val s1 = oaWork("W9700000001", title1, Some("10.5555/dk1"), Vector("Ann Dupkey" -> noIds))
  // near-duplicate: same author name as w2 / s3, different ref
  private val s2 = oaWork("W9700000002", title2, None, Vector(bea))
  private val s3 = oaWork("W9700000003", "Duplicate Key Paper Three", None, Vector(bea))
  private val p1 = person(orcidA, "Ann", "Dupkey", Vector("10.5555/dk1"))

  private val data = Data(
    Vector(w1, w2, w3),
    sourceWorks = Vector(s1, s2, s3),
    persons = Vector(p1),
    candidatePairs = Vector("dblp:conf/et/Dk2" -> "openalex:W9700000002")
  )

  // The datasets of the two runs, as plain records (valid unless a test edits them).
  private final case class Sets(
      works: Vector[WorkRecord],
      metadata: Vector[DblpWorkMetadata],
      sourceWorks: Vector[SourceWork],
      persons: Vector[SourcePerson],
      signatures: Vector[CandidateSignature],
      blocks: Vector[CandidateBlock],
      members: Vector[CandidateBlockMember],
      groups: Vector[ExactIdentifierGroup],
      candidates: Vector[MatchCandidate]
  )

  private lazy val valid: Sets =
    val in = inputs(data)
    Sets(
      in.works.map(_.value),
      in.metadata.map(_.value),
      in.sourceWorks.map(_.value),
      in.persons.map(_.value),
      in.signatures.map(_.value),
      in.blocks.map(_.value),
      in.members.map(_.value),
      in.groups.map(_.value),
      in.candidates.map(_.value)
    )

  private def write(s: Sets): (Path, Path) =
    val root = Files.createTempDirectory("et-dupkey-runs")
    val src = writeRun(
      root,
      sourceRunId,
      Vector.empty,
      Map.empty,
      Vector(
        df("dblp-sparql-extract", "work", s.works),
        df("dblp-sparql-extract", "dblp-work-metadata", s.metadata),
        df("source-normalize", "source-work", s.sourceWorks),
        df("source-normalize", "source-person", s.persons)
      )
    )
    val blk = writeRun(
      root,
      blockingRunId,
      Vector(sourceRunId),
      blockingParams(data.maxBlockSize),
      Vector(
        df("candidate-signature", "candidate-signature", s.signatures),
        df("blocking-level-1", "candidate-block", s.blocks),
        df("blocking-level-1", "candidate-block-member", s.members),
        df("blocking-level-2", "candidate-block", Vector.empty[CandidateBlock]),
        df("blocking-level-2", "candidate-block-member", Vector.empty[CandidateBlockMember]),
        df("blocking-level-3", "candidate-block", Vector.empty[CandidateBlock]),
        df("blocking-level-3", "candidate-block-member", Vector.empty[CandidateBlockMember]),
        df("exact-identifier", "exact-identifier-group", s.groups),
        df("candidate-join", "match-candidate", s.candidates)
      )
    )
    (src, blk)

  // the record right after the original, so the duplicate is adjacent (the hardest case for a
  // "keep first" collapse) and the export-index record count still agrees
  private def dupAt[T](xs: Vector[T], pick: T => Boolean, dup: T => T): Vector[T] =
    val i = xs.indexWhere(pick)
    assert(i >= 0, "precondition: the record to duplicate exists")
    xs.patch(i + 1, Vector(dup(xs(i))), 0)

  // SPEC 27.11: the threshold set in force is p0r12. With a retired configuration every
  // run would be refused for that reason alone, which would mask the duplicate-key refusals below.
  private lazy val confW: Path = policyFile("er-resolution-v1.p0r12.work.conf")
  private lazy val confR: Path = policyFile("er-resolution-v1.p0r12.researcher.conf")

  private def runResolution(kind: String, conf: Path, dirs: (Path, Path)) =
    val out = Files.createTempDirectory("et-dupkey-out").resolve("out")
    val args = Vector(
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
      createdAt,
      dirs._1.toString,
      dirs._2.toString
    )
    (RunResolution.run(args), out)

  private def buildQueue(dirs: (Path, Path)) =
    val out = Files.createTempDirectory("et-dupkey-queue").resolve("q")
    (BuildReviewQueue.run(Vector(dirs._1.toString, dirs._2.toString, out.toString)), out)

  private def assertRejected(why: String, dataset: String, s: Sets): Unit =
    val dirs = write(s)
    val loaded = ReviewInputs.load(Vector(dirs._1, dirs._2))
    assert(loaded.isLeft, s"$why: ReviewInputs.load accepted it")
    val findings = loaded.left.toOption.toVector.flatten
    assert(
      findings.exists(f => f.startsWith(s"$dataset: duplicate key")),
      s"$why: no duplicate-key finding for $dataset: $findings"
    )
    Vector("WORK" -> confW, "RESEARCHER" -> confR).foreach { (kind, conf) =>
      val (r, out) = runResolution(kind, conf, dirs)
      assert(r.isLeft, s"$why: RunResolution $kind accepted it")
      assert(!Files.exists(out), s"$why: a refused $kind run created its output directory")
    }
    val (q, qOut) = buildQueue(dirs)
    assert(q.isLeft, s"$why: BuildReviewQueue accepted it")
    assert(!Files.exists(qOut), s"$why: a refused queue build created its output directory")

  // ------------------------------------------------------------------ controls

  test("control: the valid inputs (with near-duplicates) run and build a queue") {
    val dirs = write(valid)
    Vector("WORK" -> confW, "RESEARCHER" -> confR).foreach { (kind, conf) =>
      val (r, out) = runResolution(kind, conf, dirs)
      assert(r.isRight, s"$kind: $r")
      assert(Files.isDirectory(out), s"$kind: no output")
    }
    val (q, qOut) = buildQueue(dirs)
    assert(q.isRight, q.toString)
    assert(Files.isDirectory(qOut))
  }

  test("near-duplicates are distinct keys: same title, same author name, same value") {
    assertEquals(w1.normalizedTitle, w3.normalizedTitle, "precondition: same title")
    assertNotEquals(w1.workId, w3.workId, "precondition: different workId")
    val in = inputs(data)
    assertEquals(InputChecks.uniqueKeys(in), Vector.empty)
    // same normalized identifier value under a different scheme is a different key
    val g = in.groups.find(_.value.scheme == IdentifierScheme.DOI).get
    val otherScheme = g.copy(value = g.value.copy(scheme = IdentifierScheme.ARXIV))
    val withScheme = in.copy(groups = in.groups :+ otherScheme)
    assertEquals(InputChecks.uniqueKeys(withScheme), Vector.empty, "scheme is not part of the key")
    // and the same value under the SAME scheme is a duplicate (control for the line above)
    val sameScheme = in.copy(groups = in.groups :+ g)
    assert(InputChecks.uniqueKeys(sameScheme).nonEmpty, "control: duplicate group not found")
  }

  // ------------------------------------------------------------------ one test per key

  test("work workId: identical and conflicting duplicates are rejected") {
    val d = "dblp-sparql-extract/work"
    val pick = (w: WorkRecord) => w.workId == w1.workId
    assertRejected("identical work", d, valid.copy(works = dupAt(valid.works, pick, identity)))
    val other = dblpWork("conf/et/Dk1", title1 + " Revised", Some("10.5555/dk1"), Vector(ann))
    assertEquals(other.workId, w1.workId, "precondition: same key")
    val conflicting = valid.copy(works = dupAt(valid.works, pick, _ => other))
    assertRejected("conflicting work", d, conflicting)
  }

  test("dblp-work-metadata workId: identical and conflicting duplicates are rejected") {
    val d = "dblp-sparql-extract/dblp-work-metadata"
    val pick = (m: DblpWorkMetadata) => m.workId == w1.workId
    val ident = valid.copy(metadata = dupAt(valid.metadata, pick, identity))
    assertRejected("identical metadata", d, ident)
    val conflicting = dupAt(valid.metadata, pick, _.copy(booktitle = Some("OTHERCONF")))
    assertRejected("conflicting metadata", d, valid.copy(metadata = conflicting))
  }

  test("source-work sourceRecordId: identical and conflicting duplicates are rejected") {
    val d = "source-normalize/source-work"
    val pick = (w: SourceWork) => w.sourceRecordId == s1.sourceRecordId
    val ident = valid.copy(sourceWorks = dupAt(valid.sourceWorks, pick, identity))
    assertRejected("identical source work", d, ident)
    val other = oaWork("W9700000001", title1 + " Revised", Some("10.5555/dk1"), Vector(bea))
    assertEquals(other.sourceRecordId, s1.sourceRecordId, "precondition: same key")
    val conflicting = valid.copy(sourceWorks = dupAt(valid.sourceWorks, pick, _ => other))
    assertRejected("conflicting source work", d, conflicting)
  }

  test("source-person sourceRecordId and ref: identical and conflicting duplicates are rejected") {
    val d = "source-normalize/source-person"
    val pick = (p: SourcePerson) => p.sourceRecordId == p1.sourceRecordId
    val ident = valid.copy(persons = dupAt(valid.persons, pick, identity))
    assertRejected("identical person", d, ident)
    val other = person(orcidA, "Anna", "Dupkeyova", Vector("10.5555/dk1"))
    assertEquals(other.sourceRecordId, p1.sourceRecordId, "precondition: same key")
    val conflicting = valid.copy(persons = dupAt(valid.persons, pick, _ => other))
    assertRejected("conflicting person", d, conflicting)
    // the ref key is checked too: an identical duplicate repeats both keys
    val in = inputs(data.copy(persons = Vector(p1, p1)))
    val findings = InputChecks.uniqueKeys(in)
    if p1.ref.nonEmpty then
      assert(findings.exists(_.contains("duplicate key ref")), s"no ref finding: $findings")
    assert(findings.exists(_.contains("duplicate key sourceRecordId")), findings)
  }

  test("candidate-signature ref: identical and conflicting duplicates are rejected") {
    val d = "candidate-signature/candidate-signature"
    val r = "dblp:conf/et/Dk2"
    val pick = (s: CandidateSignature) => s.ref.value == r
    val ident = valid.copy(signatures = dupAt(valid.signatures, pick, identity))
    assertRejected("identical signature", d, ident)
    val changed = dblpWork("conf/et/Dk2", title2 + " Revised", None, Vector(bea))
    val sig = workSig(WorkSignature.forDblpWork(changed, Some(meta(changed))).get)
    assertEquals(sig.ref.value, r, "precondition: same ref")
    assertNotEquals(sig.signatureDigest, valid.signatures.find(pick).get.signatureDigest)
    val conflicting = valid.copy(signatures = dupAt(valid.signatures, pick, _ => sig))
    assertRejected("conflicting signature", d, conflicting)
  }

  test("match-candidate pairId: identical and conflicting duplicates are rejected") {
    val d = "candidate-join/match-candidate"
    assert(valid.candidates.nonEmpty, "precondition: a MatchCandidate exists")
    val pick = (_: MatchCandidate) => true
    val ident = valid.copy(candidates = dupAt(valid.candidates, pick, identity))
    assertRejected("identical candidate", d, ident)
    val conflicting =
      dupAt(valid.candidates, pick, c => c.copy(datasetSnapshot = "et-snapshot-other"))
    assertRejected("conflicting candidate", d, valid.copy(candidates = conflicting))
  }

  test("exact-identifier-group scheme+value: identical and conflicting duplicates are rejected") {
    val d = "exact-identifier/exact-identifier-group"
    val pick = (g: ExactIdentifierGroup) => g.scheme == IdentifierScheme.DOI
    assert(valid.groups.exists(pick), "precondition: a DOI group exists")
    val ident = valid.copy(groups = dupAt(valid.groups, pick, identity))
    assertRejected("identical group", d, ident)
    val conflicting = dupAt(
      valid.groups,
      pick,
      g => g.copy(provenance = g.provenance.copy(stepVersion = "0.1.1"))
    )
    assertRejected("conflicting group", d, valid.copy(groups = conflicting))
  }
