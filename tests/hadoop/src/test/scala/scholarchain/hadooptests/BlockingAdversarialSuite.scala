package scholarchain.hadooptests

import java.nio.charset.StandardCharsets.UTF_8

import scala.util.Try

import scholarchain.core.blocking.{BlockingExclusion, CandidateBlock, MatchCandidate}
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.ExactIdentifierGroup
import scholarchain.hadoop.pipeline.{DblpXmlSeed, Dataset, PipelineJob, PipelineResult}
import scholarchain.hadooptests.HtSupport.{partLines, str}

// blocking-v1 adversarial cases through the whole two-run pipeline on a SYNTHETIC DBLP-shaped
// document (not DBLP data). maxBlockSize = 3, coauthorContextMaxTeamSize = 4,
// maxIdentifierGroupMembers = 2. Every expected block, candidate, exclusion and group below was
// derived by hand from the ER specification (er-blocking-features-v1.md), never by core or
// hadoop code. Hand derivation of the name ladder (DBLP mentions, one per work):
//   rn:wang|w   = b/1 "Wei Wang 0001", b/2 "Wei Wang 0002", b/3 "Wei Wang", b/4 "Wei Wang",
//                 b/5 "Wen Wang", b/6 "W. Wang", b/11 "Wei Wang" (team of 6): 7 > 3, fallback
//   rng:wang|wei = b/1, b/2, b/3, b/4, b/11: 5 > 3, fallback; rng:wang|wen = b/5: singleton
//   b/6 "W. Wang" (given of 1 code point, no K2) goes straight to rnc:wang|w/lee|a
//   rnc keys from rng:wang|wei: b/1 and b/3 -> rnc:wang|w/lee|a; b/2 -> /chen|b; b/4 -> /dorn|c;
//                 b/11: team 6 > 4, no coauthor-context key (DEGENERATE_COAUTHOR_CONTEXT)
//   rnc:wang|w/lee|a = {b/1#1, b/3#1, b/6#1}: EMITTED with exactly 3 pairs
//   rt:madonna = b/7..b/10: 4 > 3, fallback -> rtc:madonna/quill|z (4 > 3, no lower level):
//                 OVERSIZE_UNRESOLVED, written in full, no pairs
class BlockingAdversarialSuite extends BoundedSuite:

  private val Orcid = "0000-0002-1825-0097"
  private val Doi = "10.9999/dup.1"

  // Unicode name and title vectors (spec section 6), built from code points.
  private val ZoeAngstrom = "Zo" + str(0xeb) + " " + str(0xc5) + "ngstr" + str(0xf6) + "m"
  private val SorenK = "S" + str(0xf8) + "ren Kierkegaard"
  private val LukaszK = str(0x141) + "ukasz Kaiser"
  private val WangWei = str(0x738b, 0x4f1f)
  private val Gaku = str(0x304c, 0x304f)
  private val Kaku = str(0x304b, 0x304f)

  private def art(n: String, names: Seq[String], title: String): String =
    Synth.article(s"b/$n", names, title, "2020")

  private def topic(n: String): String = s"Topic Item$n Study."

  private def withOrcid(key: String, authors: Seq[(String, Boolean)], title: String): String =
    val as = authors.map { (name, o) =>
      if o then s"""<author orcid="$Orcid">$name</author>""" else s"<author>$name</author>"
    }
    Vector(
      s"""<article key="$key">""",
      as.mkString,
      s"<title>$title</title><year>2020</year></article>"
    ).mkString

  private def withDoi(key: String, name: String, title: String): String =
    Vector(
      s"""<article key="$key"><author>$name</author><title>$title</title>""",
      s"<year>2020</year><ee>https://doi.org/$Doi</ee></article>"
    ).mkString

  private val doc: Array[Byte] =
    val b = DocBuilder(UTF_8)
    b.text(Synth.prolog("UTF-8"))
    b.text("\n")
    val records = Vector(
      art("1", Seq("Wei Wang 0001", "Ann Lee"), topic("1")),
      art("2", Seq("Wei Wang 0002", "Bo Chen"), topic("2")),
      art("3", Seq("Wei Wang", "Amy Lee"), topic("3")),
      art("4", Seq("Wei Wang", "Cy Dorn"), topic("4")),
      art("5", Seq("Wen Wang", "Ava Lee"), topic("5")),
      art("6", Seq("W. Wang", "Ada Lee"), topic("6")),
      art("7", Seq("Madonna", "Zed Quill"), topic("7")),
      art("8", Seq("Madonna", "Zoe Quill"), topic("8")),
      art("9", Seq("Madonna", "Zia Quill"), topic("9")),
      art("10", Seq("Madonna", "Zak Quill"), topic("10")),
      art(
        "11",
        Seq("Wei Wang", "Kim Ash", "Lu Bay", "Mo Cove", "Ned Dale", "Oz Elm"),
        topic("11")
      ),
      art("12", Seq("Quentin Rowe"), "Preface"),
      art("13", Seq("Rita Sims"), "Learning"),
      art("14", Seq("Anonymous"), topic("14")),
      art("15", Seq("?"), topic("15")),
      art("16", Seq("Wei W."), topic("16")),
      art("17", Seq(ZoeAngstrom), topic("17")),
      art("18", Seq("Zoe Angstrom"), topic("18")),
      art("19", Seq(SorenK), topic("19")),
      art("20", Seq("Soren Kierkegaard"), topic("20")),
      art("21", Seq(LukaszK), topic("21")),
      art("22", Seq("Lukasz Kaiser"), topic("22")),
      art("23", Seq(WangWei), topic("23")),
      art("24", Seq(WangWei), topic("24")),
      art("25", Seq(Gaku), topic("25")),
      art("26", Seq(Gaku), topic("26")),
      art("27", Seq(Kaku), topic("27")),
      withOrcid("c/1", Seq(("Una Vale", true)), topic("c1")),
      withOrcid("c/2", Seq(("Vic Ward", true)), topic("c2")),
      withOrcid("c/3", Seq(("Wes York", true), ("Xan Zell", true)), topic("c3")),
      withDoi("d/1", "Yul Abbot", topic("d1")),
      withDoi("d/2", "Zim Baker", topic("d2"))
    )
    records.zipWithIndex.foreach((r, i) => b.record(s"r$i", r))
    b.text(Synth.Epilog)
    b.result

  private lazy val run: Try[PipelineResult] = Try {
    val in = HtSupport.writeInput("blocking.xml", doc, None)
    val l = HtSupport.limits(65536, 2, None, maxIdentifierGroupMembers = 2)
    val s = HtSupport.settings(100, 500, l, maxBlockSize = 3, coauthorContextMaxTeamSize = 4)
    val seed = DblpXmlSeed(in.root, in.file, "dblp-synthetic-blocking", 2026, UTF_8, None)
    val out = HtSupport.newTempDir("ht-out-blk-")
    HtSupport.runFull(s, seed, None, out, HtSupport.RunE, HtSupport.RunF)
  }

  private def result: PipelineResult = run.get

  private def decoded[T](j: PipelineJob, d: Dataset)(using RecordCodec[T]): Vector[T] =
    partLines(result.datasetDir(j, d))
      .map(l => Wire.decode[T](l).fold(f => fail(s"undecodable line: ${f.mkString}"), identity))

  private def blockLines: Vector[String] =
    PipelineJob.BlockingLevels.flatMap(j => partLines(result.datasetDir(j, Dataset.Block)))

  private lazy val blocks: Vector[CandidateBlock] =
    blockLines.map(l => Wire.decode[CandidateBlock](l).fold(f => fail(f.mkString), identity))

  // Membership now lives in the candidate-block-member dataset (one line per member).
  private lazy val memberLines = BlockMembersIo.byBlock(result)

  private def refsOf(k: CandidateBlock): Vector[String] =
    memberLines.getOrElse(k.blockId.value, Vector.empty).map(_.ref.value)

  private def candidateLines: Vector[String] =
    partLines(result.datasetDir(PipelineJob.CandidateJoin, Dataset.Candidate))

  private def m(work: String, pos: Int): String = s"mention:dblp:$work#$pos"

  private def blockingCount(name: String): Long =
    PipelineJob.BlockingLevels.map(j => result.job(j).countName(name)).sum

  bounded("every non-singleton block, with its status, level and complete member count"):
    val observed = blocks
      .map(k => (k.renderedKey, k.status.toString, k.level, k.memberCount))
      .toSet
    val expected = Set(
      ("rn:wang|w", "OVERSIZE_FALLBACK", 1, 7L),
      ("rn:lee|a", "OVERSIZE_FALLBACK", 1, 4L),
      ("rn:quill|z", "OVERSIZE_FALLBACK", 1, 4L),
      ("rt:madonna", "OVERSIZE_FALLBACK", 1, 4L),
      ("rn:angstrom|z", "EMITTED", 1, 2L),
      ("rn:kierkegaard|s", "EMITTED", 1, 2L),
      ("rn:kaiser|l", "EMITTED", 1, 2L),
      ("rt:" + WangWei, "EMITTED", 1, 2L),
      ("rt:" + Gaku, "EMITTED", 1, 2L),
      ("rdp:1|" + Doi, "EMITTED", 1, 2L),
      ("rng:wang|wei", "OVERSIZE_FALLBACK", 2, 5L),
      ("rtc:madonna/quill|z", "OVERSIZE_UNRESOLVED", 2, 4L),
      ("rnc:wang|w/lee|a", "EMITTED", 3, 3L),
      ("id-orcid:" + Orcid, "IDENTIFIER_GROUP", 0, 4L),
      ("id-doi:" + Doi, "IDENTIFIER_GROUP", 0, 2L)
    )
    assertEquals(observed, expected)

  bounded("common-name ladder: rn -> rng -> rnc, complete members, oversize-parent lineage"):
    val byKey = blocks.map(k => k.renderedKey -> k).toMap
    val rn = byKey("rn:wang|w")
    val rng = byKey("rng:wang|wei")
    val rnc = byKey("rnc:wang|w/lee|a")
    // code-point order: "b/1#" < "b/11" < "b/2" ('#' is 0x23, '1' is 0x31)
    val rnExpected = Vector("b/1", "b/11", "b/2", "b/3", "b/4", "b/5", "b/6").map(m(_, 1))
    assertEquals(refsOf(rn), rnExpected)
    assertEquals(
      refsOf(rng),
      Vector(m("b/1", 1), m("b/11", 1), m("b/2", 1), m("b/3", 1), m("b/4", 1))
    )
    assertEquals(refsOf(rnc), Vector(m("b/1", 1), m("b/3", 1), m("b/6", 1)))
    assertEquals(rng.parentBlockId, Some(rn.blockId))
    val smallestParent = Vector(rn.blockId.value, rng.blockId.value).min
    assertEquals(rnc.parentBlockId.map(_.value), Some(smallestParent))
    val counts = (rnc.eligiblePairCount, rnc.emittedPairCount, rnc.coveredPairCount)
    assertEquals(counts, (3L, 3L, 0L))
    Vector(rn, rng).foreach(k => assertEquals((k.emittedPairCount, k.coveredPairCount), (0L, 0L)))
    assert(!blocks.exists(_.renderedKey.startsWith("rng:wang|wen")), "singleton: no record")
    val rncMembers = blocks.filter(_.kind == "rnc").flatMap(refsOf)
    assert(!rncMembers.contains(m("b/11", 1)), "team 6 > 4: no coauthor-context key")
    assertEquals(blockingCount("DEGENERATE_COAUTHOR_CONTEXT"), 1L)

  bounded("OVERSIZE_UNRESOLVED: written in full, counted, and never a partial candidate set"):
    val u = blocks.filter(_.status.toString == "OVERSIZE_UNRESOLVED")
    assertEquals(u.map(_.renderedKey), Vector("rtc:madonna/quill|z"))
    // code-point order puts "b/10#1" before "b/7#1"
    assertEquals(refsOf(u.head), Vector("b/10", "b/7", "b/8", "b/9").map(m(_, 1)))
    assertEquals((u.head.emittedPairCount, u.head.coveredPairCount), (0L, 0L))
    assertEquals(blockingCount("BLOCK_OVERSIZE_UNRESOLVED"), 1L)
    val cands = decoded[MatchCandidate](PipelineJob.CandidateJoin, Dataset.Candidate)
    val madonna = (7 to 10).map(i => m(s"b/$i", 1)).toSet
    assert(!cands.exists(c => madonna(c.refA.value) || madonna(c.refB.value)))
    val nonEmitted = blocks.filter(_.status.toString != "EMITTED").map(_.renderedKey).toSet
    assert(!cands.exists(_.blockKeys.exists(nonEmitted)), "a non-emitted block produced pairs")

  bounded("candidates: exactly the hand-derived pairs, canonical order, single block keys"):
    val cands = decoded[MatchCandidate](PipelineJob.CandidateJoin, Dataset.Candidate)
    val observed = cands.map(c => (c.refA.value, c.refB.value, c.blockKeys)).toSet
    val expected = Set(
      (m("b/1", 1), m("b/3", 1), Vector("rnc:wang|w/lee|a")),
      (m("b/1", 1), m("b/6", 1), Vector("rnc:wang|w/lee|a")),
      (m("b/3", 1), m("b/6", 1), Vector("rnc:wang|w/lee|a")),
      (m("b/17", 1), m("b/18", 1), Vector("rn:angstrom|z")),
      (m("b/19", 1), m("b/20", 1), Vector("rn:kierkegaard|s")),
      (m("b/21", 1), m("b/22", 1), Vector("rn:kaiser|l")),
      (m("b/23", 1), m("b/24", 1), Vector("rt:" + WangWei)),
      (m("b/25", 1), m("b/26", 1), Vector("rt:" + Gaku)),
      (m("d/1", 1), m("d/2", 1), Vector("rdp:1|" + Doi))
    )
    assertEquals(observed, expected)
    assert(!cands.exists(c => c.refA.value == m("b/27", 1) || c.refB.value == m("b/27", 1)))
    assertEquals(cands.map(_.pairId.value).distinct.size, cands.size)
    cands.foreach { c =>
      assertEquals(c.entityKind.toString, "RESEARCHER")
      assertEquals(c.blockingVersion, "blocking-v1")
      assertEquals(c.featureVersion, "features-v1")
      assertEquals(c.provenance.inputRunIds, Vector(HtSupport.RunE))
      assertEquals(c.runId, HtSupport.RunF)
    }

  bounded("MatchCandidate output carries no decision, confidence, score or threshold field"):
    val forbidden = Set("decision", "confidence", "score", "threshold", "matchDecision")
    candidateLines.foreach { l =>
      val keys = ujson.read(l).obj.keySet.toSet
      assert(keys.intersect(forbidden).isEmpty, s"forbidden fields in $l")
      ujson.read(l)("features").obj.values.foreach(v => assert(!v.num.isNaN, l))
    }

  bounded("degenerate names and generic titles become BlockingExclusion records"):
    val ex = decoded[BlockingExclusion](PipelineJob.CandidateSignature, Dataset.Exclusion)
    val observed = ex.map(e => (e.ref.value, e.reasonCode.toString)).toSet
    val expected = Set(
      ("dblp:b/12", "TITLE_GENERIC"),
      ("dblp:b/13", "TITLE_TOO_FEW_TOKENS"),
      (m("b/14", 1), "NAME_STOPLISTED"),
      (m("b/15", 1), "NAME_EMPTY"),
      (m("b/16", 1), "FAMILY_TOO_SHORT")
    )
    assertEquals(observed, expected)
    ex.foreach(e => assertEquals(e.blockingVersion, "blocking-v1"))

  bounded("exact-identifier groups: CONFLICT and DUPLICATE kept under member truncation"):
    val groups = decoded[ExactIdentifierGroup](PipelineJob.ExactIdentifier, Dataset.ExactGroup)
    val byScheme = groups.map(g => g.scheme.toString -> g).toMap
    assertEquals(byScheme.keySet, Set("ORCID", "DOI"))
    val o = byScheme("ORCID")
    assertEquals(o.normalizedValue, Orcid)
    assertEquals(o.status.toString, "CONFLICT")
    assertEquals((o.memberCount, o.truncated), (4L, true))
    // the listed (code-point-smallest) members do not show the conflict; the status still does
    assertEquals(o.members.map(_.value), Vector(m("c/1", 1), m("c/2", 1)))
    assertEquals(o.sources.map(_.toString), Vector("DBLP"))
    val d = byScheme("DOI")
    assertEquals(d.status.toString, "DUPLICATE")
    assertEquals(d.members.map(_.value), Vector("dblp:d/1", "dblp:d/2"))
    assertEquals((d.memberCount, d.truncated), (2L, false))
    val idBlock = blocks.find(_.renderedKey == "id-orcid:" + Orcid).getOrElse(fail("no id block"))
    assertEquals(
      refsOf(idBlock),
      Vector(m("c/1", 1), m("c/2", 1), m("c/3", 1), m("c/3", 2)),
      "the identifier block keeps every member"
    )
    assert(idBlock.identifierGroupLarge, "4 members > maxBlockSize 3")
    assertEquals(groups.forall(_.provenance.inputRunIds == Vector(HtSupport.RunE)), true)
