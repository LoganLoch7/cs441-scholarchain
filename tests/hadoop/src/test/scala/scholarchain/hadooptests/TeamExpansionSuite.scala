package scholarchain.hadooptests

import java.nio.charset.StandardCharsets.UTF_8

import scala.util.Try

import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.{AuthorMention, CoauthorPairCandidate, PublicationTeam, WorkRecord}
import scholarchain.hadoop.format.{HadoopOversize, TaskStats}
import scholarchain.hadoop.pipeline.{CounterName, Counters, Dataset, PipelineJob, PipelineResult}
import scholarchain.hadooptests.HtSupport.{partFiles, partLines}

// Publication teams and unordered coauthor pairs on a SYNTHETIC team document:
// teams of 0 (editors only), 1, 2, 3, 3 with a repeated name, 9, 9 reversed, 120 and 600 authors.
// largeTeamThreshold = 100, maxPairExpansionTeamSize = 500. Expected counts are hand-computed:
//   mentions 1+2+3+3+9+9+120+600 = 747; teams 8; pairs 0+1+3+3+36+36+7140 = 7219;
//   the 600-author team is not expanded: 600*599/2 = 179700 pairs not emitted, visibly reported.
class TeamExpansionSuite extends BoundedSuite:

  private def names(tag: String, n: Int): Vector[String] =
    (1 to n).map(i => s"$tag Person $i").toVector

  private val teamNames: Vector[(String, Vector[String])] = Vector(
    "t/1" -> names("T1", 1),
    "t/2" -> names("T2", 2),
    "t/3" -> names("T3", 3),
    "t/4" -> Vector("Ann Lee", "Bo Chen", "Ann Lee"),
    "t/9" -> names("T9", 9),
    "t/9r" -> names("T9", 9).reverse,
    "t/120" -> names("T120", 120),
    "t/600" -> names("T600", 600)
  )

  private val doc: Array[Byte] =
    val b = DocBuilder(UTF_8)
    b.text(Synth.prolog("UTF-8"))
    b.text("\n")
    b.record(
      "t/0",
      Vector(
        """<proceedings key="t/0"><editor>Ed One</editor>""",
        "<title>P.</title><year>2020</year></proceedings>"
      ).mkString
    )
    teamNames.foreach((k, ns) => b.record(k, Synth.article(k, ns, s"Team $k.", "2020")))
    b.text(Synth.Epilog)
    b.result

  private lazy val run: Try[PipelineResult] = Try {
    val in = HtSupport.writeInput("t.xml", doc, None)
    val l = HtSupport.limits(65536, 2, HtSupport.halfSplit(doc.length))
    val s = HtSupport.settings(100, 500, l)
    val out = HtSupport.newTempDir("ht-out-t-")
    HtSupport.runXml(in, "dblp-synthetic-t", UTF_8, s, HtSupport.RunA, out)
  }

  private def result: PipelineResult = run.get

  private val J01 = PipelineJob.DblpXmlExtract
  private val J07 = PipelineJob.PublicationTeam
  private val J08 = PipelineJob.CoauthorPairExpansion

  private def decoded[T](ls: Vector[String])(using RecordCodec[T]): Vector[T] =
    ls.map(l => Wire.decode[T](l).fold(f => fail(s"undecodable line: ${f.mkString}"), identity))

  private lazy val pairs: Vector[CoauthorPairCandidate] =
    decoded[CoauthorPairCandidate](partLines(result.dataset(J08, Dataset.Pair).path))

  // Hand oracle: every (i, j) with 1 <= i < j <= n, by nested loops.
  private def allPositionPairs(n: Int): Set[(Int, Int)] =
    (for i <- 1 to n; j <- (i + 1) to n yield (i, j)).toSet

  bounded("counts: works, mentions, teams, authorships, pairs and the not-expanded pairs"):
    val o1 = result.job(J01)
    assertEquals(o1.count(CounterName.ACCEPTED), 9L)
    assertEquals(o1.count(CounterName.MENTIONS), 747L)
    assertEquals(o1.count(CounterName.REJECTED), 0L)
    val o7 = result.job(J07)
    assertEquals(o7.count(CounterName.TEAMS), 8L)
    assertEquals(o7.count(CounterName.NO_AUTHORS), 1L)
    assertEquals(o7.count(CounterName.AUTHORSHIPS), 747L)
    assertEquals(o7.count(CounterName.LARGE_TEAM), 2L)
    val o8 = result.job(J08)
    assertEquals(o8.count(CounterName.INPUT), 8L)
    assertEquals(o8.count(CounterName.EMITTED_PAIR), 7219L)
    assertEquals(o8.count(CounterName.OVERSIZE_AUTHOR_TEAM), 1L)
    assertEquals(o8.count(CounterName.PAIRS_NOT_EMITTED), 179700L)
    assertEquals(o8.count(CounterName.LARGE_TEAM), 2L)
    assertEquals(pairs.size, 7219)

  bounded("team-size histogram (J07 and J08) matches the hand-counted buckets"):
    val expected = Map(
      "1" -> 1L,
      "2" -> 1L,
      "3-5" -> 2L,
      "6-10" -> 2L,
      "51-500" -> 1L,
      ">500" -> 1L
    )
    Vector(J07, J08).foreach { j =>
      val group = Counters.teamSizeGroup(j)
      val counters = result.job(j).counters.getOrElse(group, Map.empty[String, Long])
      val observed = counters.filter(_._2 != 0L)
      assertEquals(observed, expected, j.dirName)
    }

  bounded("pairs: exactly n(n-1)/2 per team, all i < j, mention IDs of the team, no self-pair"):
    val byWork = pairs.groupBy(_.workId.value)
    val expectedCount = Map(
      "dblp:t/2" -> 1,
      "dblp:t/3" -> 3,
      "dblp:t/4" -> 3,
      "dblp:t/9" -> 36,
      "dblp:t/9r" -> 36,
      "dblp:t/120" -> 7140
    )
    assertEquals(byWork.view.mapValues(_.size).toMap, expectedCount)
    byWork.foreach { (w, ps) =>
      val n = teamNames.find(t => "dblp:" + t._1 == w).map(_._2.size).getOrElse(0)
      assertEquals(ps.map(p => (p.positionA, p.positionB)).toSet, allPositionPairs(n), w)
      ps.foreach { p =>
        assert(p.positionA < p.positionB, s"$w: $p")
        assertEquals(p.mentionA.value, s"mention:$w#${p.positionA}")
        assertEquals(p.mentionB.value, s"mention:$w#${p.positionB}")
        assertEquals(p.year, Some(2020))
        assertEquals(p.provenance.step, "hadoop.coauthor-pair-expansion")
        assertEquals(p.provenance.sourceRecordId.map(_.value), Some(w))
      }
    }
    assertEquals(pairs.map(p => (p.workId.value, p.positionA, p.positionB)).distinct.size, 7219)

  bounded("hand-checkable teams: 1 author -> 0 pairs; 2 -> (1,2); 3 -> (1,2),(1,3),(2,3)"):
    assert(!pairs.exists(_.workId.value == "dblp:t/1"))
    val teams = decoded[PublicationTeam](partLines(result.dataset(J07, Dataset.Team).path))
    assertEquals(teams.find(_.workId.value == "dblp:t/1").map(_.teamSize), Some(1))
    val t2 = pairs.filter(_.workId.value == "dblp:t/2").map(p => (p.positionA, p.positionB))
    assertEquals(t2, Vector((1, 2)))
    val t3 = pairs.filter(_.workId.value == "dblp:t/3").map(p => (p.positionA, p.positionB))
    assertEquals(t3.toSet, Set((1, 2), (1, 3), (2, 3)))

  bounded("a repeated name in one team: annotated, both mentions kept, their pair emitted"):
    val works = decoded[WorkRecord](partLines(result.dataset(J01, Dataset.Work).path))
    val t4 = works.find(_.workId.value == "dblp:t/4").getOrElse(fail("t/4 missing"))
    assertEquals(t4.findings.map(_.code.toString), Vector("DUPLICATE_AUTHOR_NAME"))
    assertEquals(t4.authors.map(_.position), Vector(1, 2, 3))
    val t4p = pairs.filter(_.workId.value == "dblp:t/4").map(p => (p.positionA, p.positionB))
    assertEquals(t4p.toSet, Set((1, 2), (1, 3), (2, 3)))
    def isLarge(w: WorkRecord): Boolean = w.findings.exists(_.code.toString == "LARGE_TEAM")
    assertEquals(works.filter(isLarge).map(_.workId.value).toSet, Set("dblp:t/120", "dblp:t/600"))

  bounded("unordered name pairs do not depend on author order (t/9 versus t/9 reversed)"):
    val mentions =
      decoded[AuthorMention](partLines(result.dataset(J01, Dataset.AuthorMention).path))
    val nameOf = mentions.map(m => m.mentionId.value -> m.name).toMap
    def pairNames(p: CoauthorPairCandidate): Set[String] =
      Set(nameOf(p.mentionA.value), nameOf(p.mentionB.value))
    def namePairs(w: String): Set[Set[String]] =
      pairs.filter(_.workId.value == w).map(pairNames).toSet
    val all9 = names("T9", 9)
    val expected = (for i <- all9.indices; j <- (i + 1) until 9 yield Set(all9(i), all9(j))).toSet
    assertEquals(namePairs("dblp:t/9"), expected)
    assertEquals(namePairs("dblp:t/9r"), expected)

  bounded("the 600-author team: no pair at all, one visible oversize record, stats aggregated"):
    assert(!pairs.exists(_.workId.value == "dblp:t/600"), "no partial pair set")
    val over = decoded[HadoopOversize](
      partLines(result.dataset(J08, Dataset.OversizeTeam).path)
    )
    assertEquals(over.size, 1)
    val o = over.head
    assertEquals(o.kind, "author-team")
    assertEquals(o.subjectId, "dblp:t/600")
    assertEquals((o.size, o.limit, o.wouldEmit, o.emitted), (600L, 500L, 179700L, 0L))
    assertEquals(o.sampleMemberIds, (1 to 5).map(i => s"mention:dblp:t/600#$i").toVector)
    assertEquals(o.runId, HtSupport.RunA)
    val stats = decoded[TaskStats](partLines(result.dataset(J08, Dataset.Stats).path))
    assertEquals(HtSupport.mergeStats(stats), TaskStats(8, 600, 7140, 600, 7219))
    assertEquals(result.stats, TaskStats(8, 600, 7140, 600, 7219))

  bounded("within each part file, a work's pairs appear in position order"):
    partFiles(result.dataset(J08, Dataset.Pair).path).foreach { f =>
      val ps = decoded[CoauthorPairCandidate](HtSupport.fileLines(f))
      ps.groupBy(_.workId.value).foreach { (w, xs) =>
        val order = xs.map(p => (p.positionA, p.positionB))
        assertEquals(order, order.sorted, s"$w in ${f.getFileName}")
      }
    }
