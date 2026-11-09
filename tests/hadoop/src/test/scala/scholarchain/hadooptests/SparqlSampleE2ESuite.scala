package scholarchain.hadooptests

import java.nio.file.{Files, Path}

import scala.util.Try

import scholarchain.core.id.RunId
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.{AuthorMention, CoauthorPairCandidate, PublicationTeam, WorkRecord}
import scholarchain.hadoop.format.TaskStats
import scholarchain.hadoop.pipeline.{CounterName, Counters, Dataset, DblpSparqlSeed}
import scholarchain.hadoop.pipeline.{PipelineJob, PipelineResult}
import scholarchain.hadooptests.HtSupport.{partLines, str}

// End-to-end bounded fixture on the REAL committed dblp SPARQL samples (15 KDD 2023 works,
// 84 signatures), read in place from datasets/samples/dblp (read-only; never copied).
// This is SPARQL JSON, not native DBLP XML. Expected values are hand constants from the files
// (numberOfCreators per work) and SAMPLES.md; they are verified, never computed by production.
class SparqlSampleE2ESuite extends BoundedSuite:

  private val Snapshot = "dblp-sparql-kdd2023-20261107"
  private val WorksSha = "32f976c9494c79a0098f173ab5980a3d978c4dc70a0838e37b9e7c60bfb1011c"
  private val AuthorshipsSha = "d9a825e6973c8894979f2290847a94c0c89e07605945ac4ac76e6cca7272d47d"

  // numberOfCreators of each work in dblp-kdd2023-works.sparql.json (hand-copied).
  private val TeamSizes: Map[String, Int] = Map(
    "conf/kdd/00010PK23" -> 4,
    "conf/kdd/00010WKZ0C23" -> 7,
    "conf/kdd/0001AHCZ23" -> 5,
    "conf/kdd/0001CST23" -> 4,
    "conf/kdd/0001CTGMEHP23" -> 8,
    "conf/kdd/0001DHJFA23" -> 6,
    "conf/kdd/0001GTXLZJ23" -> 7,
    "conf/kdd/0001JDZCH0U023" -> 9,
    "conf/kdd/0001JTJZZ23" -> 6,
    "conf/kdd/0001KCYGH023" -> 7,
    "conf/kdd/0001L23" -> 2,
    "conf/kdd/0001LFCZZ23" -> 6,
    "conf/kdd/0001M23" -> 2,
    "conf/kdd/0001ML0C23" -> 5,
    "conf/kdd/0001NPRNV23" -> 6
  )

  // n(n-1)/2 of each team size above, written out by hand.
  private val PairsBySize: Map[Int, Int] =
    Map(2 -> 1, 4 -> 6, 5 -> 10, 6 -> 15, 7 -> 21, 8 -> 28, 9 -> 36)

  private val root: Path = HtSupport.repoRoot.resolve("datasets").resolve("samples").resolve("dblp")
  private val worksFile = root.resolve("dblp-kdd2023-works.sparql.json")
  private val authorshipsFile = root.resolve("dblp-kdd2023-authorships.sparql.json")

  private def execute(run: RunId): PipelineResult =
    val l = HtSupport.limits(65536, 2, None)
    val s = HtSupport.settings(100, 500, l)
    val seed = DblpSparqlSeed(root, worksFile, authorshipsFile, Snapshot, 2026)
    val out = HtSupport.newTempDir("ht-out-sparql-")
    HtSupport.runFull(s, seed, None, out, run, RunId.fresh())

  private lazy val runA: Try[PipelineResult] = Try(execute(HtSupport.RunC))
  private lazy val runB: Try[PipelineResult] = Try(execute(HtSupport.RunD))

  private val J01 = PipelineJob.DblpSparqlExtract
  private val J07 = PipelineJob.PublicationTeam
  private val J08 = PipelineJob.CoauthorPairExpansion

  private def decoded[T](
      r: PipelineResult,
      j: PipelineJob,
      d: Dataset
  )(using RecordCodec[T]): Vector[T] =
    partLines(r.dataset(j, d).path)
      .map(l => Wire.decode[T](l).fold(f => fail(s"undecodable line: ${f.mkString}"), identity))

  bounded("the committed samples match their documented SHA-256 (SAMPLES.md)"):
    assertEquals(HtSupport.sha256Hex(Files.readAllBytes(worksFile)), WorksSha)
    assertEquals(HtSupport.sha256Hex(Files.readAllBytes(authorshipsFile)), AuthorshipsSha)

  bounded("15 works, 84 mentions, 15 teams, 84 authorships, 221 pairs; nothing rejected"):
    val r = runA.get
    assertEquals(r.job(J01).count(CounterName.ACCEPTED), 15L)
    assertEquals(r.job(J01).count(CounterName.MENTIONS), 84L)
    assertEquals(r.job(J01).count(CounterName.REJECTED), 0L)
    assertEquals(r.job(J01).count(CounterName.CONFLICT), 0L)
    assertEquals(r.job(J01).count(CounterName.ORPHAN_AUTHORSHIP), 0L)
    assertEquals(decoded[WorkRecord](r, J01, Dataset.Work).size, 15)
    assertEquals(decoded[AuthorMention](r, J01, Dataset.AuthorMention).size, 84)
    assertEquals(r.job(J07).count(CounterName.TEAMS), 15L)
    assertEquals(r.job(J07).count(CounterName.AUTHORSHIPS), 84L)
    assertEquals(r.job(J08).count(CounterName.EMITTED_PAIR), 221L)
    assertEquals(decoded[CoauthorPairCandidate](r, J08, Dataset.Pair).size, 221)
    assertEquals(partLines(r.dataset(J01, Dataset.Reject).path), Vector.empty)
    assertEquals(partLines(r.dataset(J08, Dataset.OversizeTeam).path), Vector.empty)

  bounded("per-work team sizes and pair counts equal the hand-copied numberOfCreators"):
    val r = runA.get
    val teams = decoded[PublicationTeam](r, J07, Dataset.Team)
    val sizes = teams.map(t => t.workId.value -> t.teamSize).toMap
    assertEquals(sizes, TeamSizes.map((k, n) => ("dblp:" + k) -> n))
    val pairs = decoded[CoauthorPairCandidate](r, J08, Dataset.Pair).groupBy(_.workId.value)
    val expected = TeamSizes.map((k, n) => ("dblp:" + k) -> PairsBySize(n))
    assertEquals(pairs.view.mapValues(_.size).toMap, expected)

  bounded("largest team 9 (conf/kdd/0001JDZCH0U023), largest expansion 36, histogram"):
    val r = runA.get
    assertEquals(r.stats, TaskStats(15, 9, 36, 0, 221))
    val counters = r.job(J07).counters
    val group = counters.getOrElse(Counters.teamSizeGroup(J07), Map.empty[String, Long])
    assertEquals(group.filter(_._2 != 0L), Map("2" -> 2L, "3-5" -> 4L, "6-10" -> 9L))
    val big = decoded[PublicationTeam](r, J07, Dataset.Team).filter(_.teamSize == 9)
    assertEquals(big.map(_.workId.value), Vector("dblp:conf/kdd/0001JDZCH0U023"))

  bounded("source identifiers: 82 ORCID iDs, 84 dblp person IDs; missing ORCIDs stay missing"):
    val r = runA.get
    val ms = decoded[AuthorMention](r, J01, Dataset.AuthorMention)
    def ids(scheme: String) = ms.flatMap(_.sourceAuthorIds).filter(_.scheme.toString == scheme)
    assertEquals(ids("ORCID").size, 82)
    assertEquals(ids("DBLP_PID").size, 84)
    assert(ids("ORCID").forall(_.normalized.isDefined), "every sample ORCID is checksum-valid")
    val byId = ms.map(m => m.mentionId.value -> m).toMap
    val gama = byId("mention:dblp:conf/kdd/0001NPRNV23#1")
    assertEquals(gama.name, "Jo" + str(0xe3) + "o Gama 0001")
    assertEquals(gama.normalizedName, "jo" + str(0xe3) + "o gama 0001")
    assert(!gama.sourceAuthorIds.exists(_.scheme.toString == "ORCID"))
    val moreira = byId("mention:dblp:conf/kdd/0001CTGMEHP23#5")
    assertEquals(moreira.name, "Gabriel de Souza P. Moreira")
    assert(!moreira.sourceAuthorIds.exists(_.scheme.toString == "ORCID"))
    val yang = byId("mention:dblp:conf/kdd/00010PK23#1")
    assertEquals(
      yang.sourceAuthorIds.map(e => (e.scheme.toString, e.raw, e.normalized)).toSet,
      Set(
        ("ORCID", "https://orcid.org/0000-0003-2510-5282", Some("0000-0003-2510-5282")),
        ("DBLP_PID", "https://dblp.org/pid/249/8541-1", Some("249/8541-1"))
      )
    )

  bounded("a work keeps raw and normalized title, DOI and year with full provenance"):
    val r = runA.get
    val w = decoded[WorkRecord](r, J01, Dataset.Work)
      .find(_.workId.value == "dblp:conf/kdd/00010PK23")
      .getOrElse(fail("work missing"))
    val rest = "HGCN: Tree-likeness Modeling via Continuous and Discrete Curvature Learning."
    assertEquals(w.title, str(0x3ba) + rest)
    assertEquals(
      w.normalizedTitle,
      str(0x3ba) + "hgcn tree likeness modeling via continuous and discrete curvature learning"
    )
    assertEquals(w.doi.flatMap(_.value), Some("10.1145/3580305.3599532"))
    assertEquals(w.year.flatMap(_.value), Some(2023))
    assertEquals(w.provenance.snapshot, Some(Snapshot))
    assertEquals(w.provenance.step, "hadoop.dblp-sparql-extract")
    assertEquals(w.provenance.runId, HtSupport.RunC)

  bounded("two executions with different run IDs: identical normalised output, file by file"):
    val (x, y) = (runA.get, runB.get)
    val pairs = Vector(J01, J07, J08).flatMap(j => Dataset.of(j).map(d => (j, d)))
    pairs.foreach { (j, d) =>
      def view(r: PipelineResult, run: RunId) =
        HtSupport.partFiles(r.dataset(j, d).path).map { f =>
          f.getFileName.toString -> HtSupport.fileLines(f).map(RunScrub.line(_, run, Map.empty))
        }
      assertEquals(view(y, HtSupport.RunD), view(x, HtSupport.RunC), s"${j.dirName}/${d.dirName}")
    }
