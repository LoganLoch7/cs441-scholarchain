package scholarchain.entityresolution.review

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.core.blocking.*
import scholarchain.core.id.{CodePointOrder, StableRef}
import scholarchain.core.json.ScholarJson
import scholarchain.core.model.ExactIdentifierGroup
import scholarchain.entityresolution.review.ReviewFixtures.*

class QueueBuilderSuite extends munit.FunSuite:
  private def tmp(): Path = Files.createTempDirectory("er-review-test")

  private def built(root: Path = tmp()): (ReviewInputs, QueueOutput) =
    val in = right(ReviewInputs.load(writeRuns(root)))
    (in, right(QueueBuilder.build(in)))

  private def pairs(out: QueueOutput): Vector[ReviewPair] =
    val bytes = out.files.find(_._1 == QueueDesign.QueueFile).get._2
    new String(bytes, UTF_8).split("\n").toVector.map(ScholarJson.read[ReviewPair](_))

  test("fixture runs load and pass every fail-closed check") {
    val (in, out) = built()
    assertEquals(in.signatures.size, signatures.size)
    assertEquals(out.manifest.verifiedBlocks, idGroups.size)
    assert(pairs(out).nonEmpty)
  }

  test("both entity kinds are generated from the real (fixture) source records only") {
    val (in, out) = built()
    val ps = pairs(out)
    assert(ps.exists(_.entityKind == CandidateEntityKind.RESEARCHER))
    assert(ps.exists(_.entityKind == CandidateEntityKind.WORK))
    val refs = in.signatures.map(_.value.ref.value).toSet
    ps.foreach(p => assert(refs(p.refA) && refs(p.refB), p.reviewPairId))
  }

  test("pair IDs are canonical CandidatePairId.of; a pair and its reverse are one pair") {
    val (_, out) = built()
    val ps = pairs(out)
    ps.foreach { p =>
      assert(CodePointOrder.compare(p.refA, p.refB) < 0)
      val id = CandidatePairId.of(
        p.entityKind,
        right(StableRef.parse(p.refA)),
        right(StableRef.parse(p.refB))
      )
      assertEquals(p.reviewPairId, id.value)
      val reversed =
        CandidatePair.canonical(right(StableRef.parse(p.refB)), right(StableRef.parse(p.refA))).get
      assertEquals(CandidatePairId.of(p.entityKind, reversed._1, reversed._2).value, p.reviewPairId)
    }
    assertEquals(ps.map(_.reviewPairId).distinct.size, ps.size)
    val unordered = ps.map(p => Set(p.refA, p.refB))
    assertEquals(unordered.distinct.size, ps.size)
  }

  test("split leakage: no ref and no underlying work appears in both splits") {
    val (_, out) = built()
    val ps = pairs(out)
    def splitsBy(key: SideContext => Option[String]) =
      ps.flatMap(p => Vector(p.sideA, p.sideB).flatMap(key).map(_ -> p.split))
        .groupMap(_._1)(_._2)
        .view
        .mapValues(_.distinct)
        .toMap
    assert(splitsBy(s => Some(s.ref)).values.forall(_.size == 1))
    assert(splitsBy(_.workRecordId).values.forall(_.size == 1))
    // every pair lies inside one split unit's split
    ps.foreach(p =>
      assertEquals(out.manifest.units.find(_.unitId == p.splitUnit).map(_.split), Some(p.split))
    )
  }

  test("split units join a DOI-linked work, its mentions and its ORCID person") {
    val (in, _) = built()
    val vm = right(VerifiedMembership.verify(in.blocks, in.members))
    val ids = vm.blocks.values.filter(_.status == BlockStatus.IDENTIFIER_GROUP).toVector
    val units = SplitUnits.assign(in, vm, ids)
    val u = units.unitOfRef
    assertEquals(u("dblp:conf/fix/Example23a"), u("openalex:W1000000001"))
    assertEquals(u("dblp:conf/fix/Example23a"), u(s"orcid-record:$orcidAda"))
    assertEquals(u("mention:dblp:conf/fix/Example23a#2"), u("source-author:openalex:W1000000001#2"))
    assertNotEquals(u("dblp:conf/fix/Example23a"), u("dblp:conf/fix/Fourth23"))
  }

  test("generatedBy records MatchCandidate, identifier-group and not-generated pairs") {
    val (in, _) = built()
    val vm = right(VerifiedMembership.verify(in.blocks, in.members))
    // every eligible same-split pair is classified; check three known pairs through the stratum logic
    val mc = candidate
    assertEquals(QueueBuilder.generatedBy(mc = true, ids = false), GeneratedBy.MATCH_CANDIDATE)
    assertEquals(QueueBuilder.generatedBy(mc = false, ids = true), GeneratedBy.IDENTIFIER_GROUP)
    assertEquals(
      QueueBuilder.generatedBy(mc = true, ids = true),
      GeneratedBy.MATCH_CANDIDATE_AND_IDENTIFIER_GROUP
    )
    assertEquals(QueueBuilder.generatedBy(mc = false, ids = false), GeneratedBy.NOT_GENERATED)
    val orcidBlock = vm.blocks.values.find(_.renderedKey == s"id-orcid:$orcidAda").get
    assertEquals(
      vm.members(orcidBlock.blockId).map(_.value),
      Vector(
        "mention:dblp:conf/fix/Example23a#1",
        s"orcid-record:$orcidAda",
        "source-author:openalex:W1000000001#1"
      )
    )
    assert(in.candidates.exists(_.value.pairId == mc.pairId))
  }

  test("queue records carry generator, source context, input runs and file digests") {
    val (in, out) = built()
    val ps = pairs(out)
    val byRefs = ps.map(p => (p.refA, p.refB) -> p).toMap
    val m = byRefs(("mention:dblp:conf/fix/Example23b#1", "source-author:crossref:10.1000/b2#1"))
    assertEquals(m.generatedBy, GeneratedBy.MATCH_CANDIDATE)
    assertEquals(m.blockKeys, candidate.blockKeys)
    assertEquals(m.stratum, Stratum.R_BLOCKED_CANDIDATE)
    val o = byRefs(("mention:dblp:conf/fix/Example23a#1", s"orcid-record:$orcidAda"))
    assertEquals(o.generatedBy, GeneratedBy.IDENTIFIER_GROUP)
    assertEquals(o.identifierGroupKeys, Vector(s"id-orcid:$orcidAda"))
    assertEquals(o.stratum, Stratum.R_EXACT_ID)
    assertEquals(o.sideB.source, "ORCID")
    assertEquals(o.sideB.claimedWorkDois, Vector("10.1000/a1"))
    val w = byRefs(("dblp:conf/fix/Example23a", "openalex:W1000000001"))
    assertEquals(w.generatedBy, GeneratedBy.IDENTIFIER_GROUP)
    assertEquals(w.stratum, Stratum.W_EXACT_ID)
    val shas = in.files.map(_.sha256).toSet
    ps.foreach { p =>
      assertEquals(p.inputRunIds, Vector(sourceRunId.value, blockingRunId.value).sorted)
      assertEquals(p.inputSetDigest, out.manifest.inputSetDigest)
      assert(p.evidence.nonEmpty && p.evidence.forall(o => shas(o.sha256)))
      assert(p.sideA.displayNames.nonEmpty || p.sideA.workTitle.nonEmpty)
    }
    val mentionSide =
      ps.flatMap(p => Vector(p.sideA, p.sideB)).find(_.refKind == RefKind.DBLP_MENTION).get
    assert(
      mentionSide.position.nonEmpty && mentionSide.teamSize.nonEmpty && mentionSide.workTitle.nonEmpty
    )
    assert(mentionSide.dblpPids.nonEmpty)
  }

  test("determinism: the same inputs give byte-identical outputs, also from another directory") {
    val (_, a) = built()
    val (_, b) = built()
    assertEquals(a.files.map(_._1), b.files.map(_._1))
    a.files.zip(b.files).foreach((x, y) => assert(java.util.Arrays.equals(x._2, y._2), x._1))
    val d1 = tmp().resolve("q")
    val d2 = tmp().resolve("q")
    right(BuildReviewQueue.write(d1, a))
    right(BuildReviewQueue.write(d2, b))
    a.files.foreach((n, _) =>
      assert(
        java.util.Arrays
          .equals(Files.readAllBytes(d1.resolve(n)), Files.readAllBytes(d2.resolve(n)))
      )
    )
  }

  test("the queue is immutable: a non-empty output directory is refused") {
    val (_, out) = built()
    val d = tmp().resolve("q")
    right(BuildReviewQueue.write(d, out))
    assert(BuildReviewQueue.write(d, out).isLeft)
    val perms = Files.getPosixFilePermissions(d.resolve(QueueDesign.QueueFile))
    assert(!perms.contains(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE))
  }

  test("blinding: the CSV has no feature, score, stratum or generator column and blank labels") {
    val (_, out) = built()
    val csv = new String(out.files.find(_._1 == QueueDesign.CalibrationCsv).get._2, UTF_8)
    val rows = right(ReviewCsv.parse(csv))
    val header = rows.head
    assertEquals(header, ReviewCsv.Header)
    val banned = Vector(
      "stratum",
      "generated",
      "feature",
      "score",
      "block",
      "split",
      "predict",
      "confidence",
      "unit"
    )
    header.foreach(h => assert(!banned.exists(h.toLowerCase.contains), h))
    val labelIdx = ReviewCsv.LabelColumns.map(header.indexOf)
    rows.tail.foreach(r => labelIdx.foreach(i => assertEquals(r(i), "")))
    val ps = pairs(out).filter(_.split == ReviewSplit.CALIBRATION)
    assertEquals(rows.tail.map(_.head), ps.map(_.reviewPairId))
    assert(!csv.contains("R_EXACT_ID") && !csv.contains("IDENTIFIER_GROUP"))
  }

  test("the manifest records counts per kind, stratum, split and generator, and output digests") {
    val (_, out) = built()
    val ps = pairs(out)
    assertEquals(out.manifest.cells.map(_.pairs).sum, ps.size)
    assertEquals(out.manifest.strata.map(_.selected).sum, ps.size)
    out.manifest.outputs.foreach { o =>
      val bytes = out.files.find(_._1 == o.name).get._2
      assertEquals(o.sha256, scholarchain.core.id.Hashing.sha256Hex(bytes))
    }
  }

  // ------------------------------------------------------------------ fail closed on inputs

  private def overridden(
      job: String,
      ds: String,
      f: DatasetFile
  ): Either[Vector[String], QueueOutput] =
    ReviewInputs.load(writeRuns(tmp(), Map((job, ds) -> f))).flatMap(QueueBuilder.build)

  test("an invalid record anywhere fails the whole load") {
    val good = df("candidate-signature", "candidate-signature", signatures)
    val bad = good.copy(
      content = good.content + "{\"schemaVersion\":\"candidate-signature-v1\"}\n",
      records = good.records + 1
    )
    val r = overridden("candidate-signature", "candidate-signature", bad)
    assert(r.isLeft)
  }

  test("a record count that differs from the export index fails the load") {
    val good = df("candidate-join", "match-candidate", Vector(candidate))
    val r = overridden("candidate-join", "match-candidate", good.copy(records = 2))
    assert(r.left.exists(_.exists(_.contains("export index says 2"))))
  }

  test("a missing signature (source record without its signature) fails closed") {
    val r = overridden(
      "candidate-signature",
      "candidate-signature",
      df("candidate-signature", "candidate-signature", signatures.drop(1))
    )
    assert(r.left.exists(_.exists(_.contains("signature missing"))))
  }

  test("a MatchCandidate whose features differ from features-v1 fails closed") {
    val tampered = candidate.copy(
      features = candidate.features.updated("name.jw", 0.5),
      inputDigest = candidate.inputDigest
    )
    val r = overridden(
      "candidate-join",
      "match-candidate",
      df("candidate-join", "match-candidate", Vector(tampered))
    )
    assert(r.left.exists(_.exists(_.contains("features != features-v1"))))
  }

  test("a run directory pair without the parent relation is rejected") {
    val root = tmp()
    val runs = writeRuns(root)
    assert(ReviewInputs.load(Vector(runs(1))).isLeft)
    assert(ReviewInputs.load(Vector(runs(0), runs(0))).isLeft)
  }

  test("an exact-identifier group that disagrees with its verified block fails closed") {
    val (in, _) = built()
    val vm = right(VerifiedMembership.verify(in.blocks, in.members))
    val orcid = in.groups.find(_.value.normalizedValue == orcidAda).get
    val cut = orcid.copy(value = orcid.value.copy(members = orcid.value.members.drop(1)))
    val errs =
      InputChecks.groups(in.copy(groups = in.groups.map(g => if g eq orcid then cut else g)), vm)
    assert(errs.exists(_.contains("members differ")), errs)
  }

  test("a truncated exact-identifier group is never membership: without a block it fails closed") {
    val (in, _) = built()
    val vm = right(VerifiedMembership.verify(in.blocks, in.members))
    val g = right(
      ExactIdentifierGroup.of(
        scholarchain.core.enums.IdentifierScheme.OPENALEX,
        "A1000000002",
        Vector(
          right(StableRef.parse("source-author:openalex:W1000000001#1")),
          right(StableRef.parse("source-author:openalex:W1000000003#1"))
        ),
        1,
        derivedProv
      )
    )
    assert(g.truncated)
    val loaded = in.groups.head.copy(value = g)
    val errs = InputChecks.groups(in.copy(groups = in.groups :+ loaded), vm)
    assert(errs.exists(_.contains("truncated without complete membership")), errs)
  }

  test("the strata are assigned in priority order from features and generators") {
    val a = sig("mention:dblp:conf/fix/Example23a#1")
    val b = sig("mention:dblp:conf/fix/Example23b#1")
    val p = UniversePair(
      CandidateEntityKind.RESEARCHER,
      CandidatePairId.of(CandidateEntityKind.RESEARCHER, a.ref, b.ref),
      a,
      b,
      GeneratedBy.NOT_GENERATED,
      None,
      Vector.empty
    )
    val f = Features.of(a, b, 50).get
    assertEquals(f.get("id.dblpPid.conflict"), Some(1.0))
    assertEquals(QueueBuilder.stratumOf(p, f), Stratum.R_ID_CONFLICT_OTHER)
    val ids = p.copy(identifierGroupKeys = Vector("id-orcid:x"))
    assertEquals(QueueBuilder.stratumOf(ids, Map("name.familyEqual" -> 1.0)), Stratum.R_EXACT_ID)
    val sameWork = Map("work.doiEqual" -> 1.0, "position.absDiff" -> 1.0)
    assertEquals(QueueBuilder.stratumOf(p, sameWork), Stratum.R_SAME_WORK_OTHER_POSITION)
    assertEquals(
      QueueBuilder.stratumOf(p, Map("name.jw" -> 0.81)),
      Stratum.R_SIMILAR_NAME_NOT_BLOCKED
    )
    assertEquals(QueueBuilder.stratumOf(p, Map("name.jw" -> 0.2)), Stratum.R_RANDOM)
    val mc = p.copy(candidate = Some(in0.candidates.head))
    assertEquals(QueueBuilder.stratumOf(mc, f), Stratum.R_ID_CONFLICT_BLOCKED)
    assertEquals(QueueBuilder.stratumOf(mc, Map.empty), Stratum.R_BLOCKED_CANDIDATE)
  }

  private lazy val in0: ReviewInputs = right(ReviewInputs.load(writeRuns(tmp())))

  test("split caps divide 2/5 held-out, 3/5 calibration") {
    assertEquals(QueueBuilder.splitCap(Some(25), ReviewSplit.HELD_OUT), Some(10))
    assertEquals(QueueBuilder.splitCap(Some(25), ReviewSplit.CALIBRATION), Some(15))
    assertEquals(QueueBuilder.splitCap(Some(45), ReviewSplit.HELD_OUT), Some(18))
    assertEquals(QueueBuilder.splitCap(None, ReviewSplit.HELD_OUT), None)
  }
