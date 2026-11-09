package scholarchain.hadooptests

import java.nio.file.{Files, Path}

import scala.util.Try

import scholarchain.core.blocking.{CandidateBlock, MatchCandidate}
import scholarchain.core.id.RunId
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.{ExactIdentifierGroup, SourcePerson, SourceWork}
import scholarchain.hadoop.pipeline.{Dataset, DblpSparqlSeed, PipelineJob, PipelineResult}
import scholarchain.hadoop.pipeline.SourceSeed
import scholarchain.hadooptests.HtSupport.{partFiles, partLines}

// The REAL committed samples (dblp SPARQL, OpenAlex, Crossref, ORCID), read in place from
// datasets/samples (read-only, never copied), through both runs of one execution. Expected values
// are hand constants from the sample files, SAMPLES.md and datasets/schemas/*.md:
//   - the 15 dblp DOIs below (hand-copied from dblp-kdd2023-works.sparql.json) are the DOIs the
//     Crossref and OpenAlex samples were selected by, so each forms one cross-source DOI group of
//     exactly {dblp work, crossref record, openalex record};
//   - schemas/orcid.md: 88 ORCID iDs; 78 asserted by all three sources, 4 by DBLP + Crossref, 2 by
//     Crossref + OpenAlex, 4 by OpenAlex only. The 10 ORCID person records (orcid-minimised.json)
//     are all DBLP-asserted iDs, so CROSS_SOURCE = 78 + 4 + 2 = 84 and UNIQUE = 4;
//   - ORCID residual D1: Pomo's work value "11589/246923" is kept raw, has no normalized value, is
//     annotated DOI_MALFORMED and is the only identifier without a key (MISSING_KEY = 1);
//   - Tsourakakis' six LaTeX-escaped DOIs ("\_") are documented as they currently behave: kept as
//     given and accepted by Normalize.doi unchanged (no unescaping, no rewrite).
class SourceSamplesSuite extends BoundedSuite:

  private val samples: Path = HtSupport.repoRoot.resolve("datasets").resolve("samples")
  private val dblp = samples.resolve("dblp")
  private val openalexFile = samples.resolve("openalex").resolve("openalex-works-by-dblp-doi.json")
  private val crossrefFile = samples.resolve("crossref").resolve("crossref-works-by-dblp-doi.json")
  private val orcidFile = samples.resolve("orcid").resolve("orcid-minimised.json")

  // SHA-256 of each committed file, hand-copied from datasets/samples/SAMPLES.md.
  private val Pinned: Vector[(Path, String)] = Vector(
    openalexFile -> "811c6cb1b5b9766520ca94abd9bee84c854f3e81e325530e97b75f30412e84d7",
    crossrefFile -> "0ee26cf76938b8693041ca30bf521a7029817c671251a7994a665a68aecd334b",
    orcidFile -> "efb123d125aa0fba2a021541a04bf942e60fb202ced6b73dd4513c397ddca5be"
  )

  // dblp key -> DOI suffix after "10.1145/3580305." (hand-copied from the works sample).
  private val DoiByKey: Map[String, String] = Map(
    "conf/kdd/00010PK23" -> "3599532",
    "conf/kdd/00010WKZ0C23" -> "3599346",
    "conf/kdd/0001AHCZ23" -> "3599205",
    "conf/kdd/0001CST23" -> "3599306",
    "conf/kdd/0001CTGMEHP23" -> "3599222",
    "conf/kdd/0001DHJFA23" -> "3599283",
    "conf/kdd/0001GTXLZJ23" -> "3599927",
    "conf/kdd/0001JDZCH0U023" -> "3599432",
    "conf/kdd/0001JTJZZ23" -> "3599419",
    "conf/kdd/0001KCYGH023" -> "3599531",
    "conf/kdd/0001L23" -> "3599457",
    "conf/kdd/0001LFCZZ23" -> "3599372",
    "conf/kdd/0001M23" -> "3599474",
    "conf/kdd/0001ML0C23" -> "3599386",
    "conf/kdd/0001NPRNV23" -> "3599578"
  )

  private def doi(suffix: String): String = "10.1145/3580305." + suffix

  private def execute(ingest: RunId, derived: RunId): PipelineResult =
    val s = HtSupport.settings(100, 500, HtSupport.limits(65536, 2, None))
    val seed = DblpSparqlSeed(
      dblp,
      dblp.resolve("dblp-kdd2023-works.sparql.json"),
      dblp.resolve("dblp-kdd2023-authorships.sparql.json"),
      "dblp-sparql-kdd2023-20261107",
      2026
    )
    val sources = SourceSeed(
      samples,
      openalex = Some((openalexFile, "openalex-api-20261107")),
      crossref = Some((crossrefFile, "crossref-api-20261107")),
      orcid = Some((orcidFile, "orcid-api-20261108"))
    )
    val out = HtSupport.newTempDir("ht-out-src-")
    HtSupport.runFull(s, seed, Some(sources), out, ingest, derived)

  private lazy val first: Try[PipelineResult] = Try(execute(HtSupport.RunE, HtSupport.RunF))
  private lazy val second: Try[PipelineResult] = Try(execute(HtSupport.RunG, HtSupport.RunH))

  private def decoded[T](
      r: PipelineResult,
      j: PipelineJob,
      d: Dataset
  )(using RecordCodec[T]): Vector[T] =
    partLines(r.datasetDir(j, d))
      .map(l => Wire.decode[T](l).fold(f => fail(s"undecodable line: ${f.mkString}"), identity))

  private def works(r: PipelineResult): Vector[SourceWork] =
    decoded[SourceWork](r, PipelineJob.SourceNormalize, Dataset.SourceWork)

  private def persons(r: PipelineResult): Vector[SourcePerson] =
    decoded[SourcePerson](r, PipelineJob.SourceNormalize, Dataset.SourcePerson)

  private def groups(r: PipelineResult): Vector[ExactIdentifierGroup] =
    decoded[ExactIdentifierGroup](r, PipelineJob.ExactIdentifier, Dataset.ExactGroup)

  bounded("the committed source samples match their documented SHA-256 (SAMPLES.md)"):
    Pinned.foreach((p, sha) => assertEquals(HtSupport.sha256Hex(Files.readAllBytes(p)), sha))

  bounded("source normalizers: 15 Crossref and 15 OpenAlex works, 84 authors each, 10 persons"):
    val r = first.get
    val ws = works(r)
    val bySource = ws.groupBy(_.source.toString)
    assertEquals(bySource.view.mapValues(_.size).toMap, Map("CROSSREF" -> 15, "OPENALEX" -> 15))
    assertEquals(bySource("CROSSREF").map(_.authors.size).sum, 84)
    assertEquals(bySource("OPENALEX").map(_.authors.size).sum, 84)
    val expectedDois = DoiByKey.values.map(doi).toSet
    Vector("CROSSREF", "OPENALEX").foreach { s =>
      assertEquals(bySource(s).flatMap(_.doi.flatMap(_.value)).toSet, expectedDois, s)
    }
    assertEquals(persons(r).size, 10)
    val rejects = partLines(r.datasetDir(PipelineJob.SourceNormalize, Dataset.Reject))
    assertEquals(rejects, Vector.empty)

  bounded("ORCID residual D1: kept raw, no normalized value, DOI_MALFORMED, never rewritten"):
    val pomo = persons(first.get)
      .find(_.orcid.value.contains("0000-0001-5206-3909"))
      .getOrElse(fail("Pomo's record is missing"))
    val i = pomo.workDois.indexWhere(_.raw == "11589/246923")
    assert(i >= 0, "the source-reported value was dropped")
    assertEquals(pomo.workDois(i).value, None)
    val malformed = pomo.findings.filter(_.code.toString == "DOI_MALFORMED").map(_.field)
    assertEquals(malformed, Vector(s"workDois[$i]"))
    assertEquals(pomo.workDois.size, 51, "every self DOI of the sample record is kept")
    assertEquals(pomo.sourceRecordId.value, "orcid:0000-0001-5206-3909")

  bounded("LaTeX-escaped DOIs: current behaviour (kept as given, accepted, no rewrite)"):
    val t = persons(first.get)
      .find(_.orcid.value.contains("0000-0001-5591-3585"))
      .getOrElse(fail("Tsourakakis' record is missing"))
    val escaped = t.workDois.filter(_.raw.contains("\\_"))
    assertEquals(escaped.size, 6)
    escaped.foreach(d => assertEquals(d.value, Some(d.raw), d.raw))
    assert(!t.findings.exists(_.code.toString == "DOI_MALFORMED"))
    val relationalAi = t.employments.find(_.organizationName.contains("RelationalAI"))
    val ids = relationalAi.map(e => (e.organizationIdRaw, e.organizationId))
    assertEquals(ids, Some((None, None)))

  bounded("exact identifiers: 15 DOI groups, each {dblp, crossref, openalex}, CROSS_SOURCE"):
    val r = first.get
    val dois = groups(r).filter(_.scheme.toString == "DOI")
    assertEquals(dois.map(_.normalizedValue).toSet, DoiByKey.values.map(doi).toSet)
    dois.foreach { g =>
      val key = DoiByKey.collectFirst { case (k, v) if doi(v) == g.normalizedValue => k }.get
      val ms = g.members.map(_.value)
      assertEquals(g.status.toString, "CROSS_SOURCE", g.normalizedValue)
      assertEquals(g.sources.map(_.toString), Vector("CROSSREF", "DBLP", "OPENALEX"))
      assertEquals((g.memberCount, g.truncated), (3L, false))
      assert(ms.contains("dblp:" + key), s"${g.normalizedValue}: $ms")
      assertEquals(ms.count(_.startsWith("crossref:")), 1)
      assertEquals(ms.count(_.startsWith("openalex:W")), 1)
    }

  bounded("exact identifiers: 88 ORCID groups (84 CROSS_SOURCE, 4 UNIQUE); 1 missing key (D1)"):
    val r = first.get
    val orcids = groups(r).filter(_.scheme.toString == "ORCID")
    assertEquals(orcids.size, 88)
    val statuses = orcids.groupBy(_.status.toString).view.mapValues(_.size).toMap
    assertEquals(statuses, Map("CROSS_SOURCE" -> 84, "UNIQUE" -> 4))
    assertEquals(r.job(PipelineJob.ExactIdentifier).countName("MISSING_KEY"), 1L)
    val openalex = groups(r).filter(g => g.scheme.toString == "OPENALEX")
    val workGroups = openalex.filter(_.normalizedValue.startsWith("W"))
    assertEquals(workGroups.size, 15)
    assert(workGroups.forall(_.status.toString == "UNIQUE"))
    groups(r).foreach { g =>
      assertEquals(g.provenance.sourceType.toString, "SCHOLARCHAIN")
      assertEquals(g.provenance.inputRunIds, Vector(HtSupport.RunE))
    }

  bounded("rdp blocks: one per DBLP mention position, {mention, crossref, openalex}, 2 eligible"):
    val r = first.get
    val bs = PipelineJob.BlockingLevels
      .flatMap(j => decoded[CandidateBlock](r, j, Dataset.Block))
      .filter(_.kind == "rdp")
    assertEquals(bs.size, 84)
    val members = BlockMembersIo.byBlock(r)
    bs.foreach { k =>
      assertEquals((k.status.toString, k.memberCount, k.eligiblePairCount), ("EMITTED", 3L, 2L))
      val refs = members.getOrElse(k.blockId.value, Vector.empty).map(_.ref.value)
      assertEquals(refs.count(_.startsWith("mention:dblp:")), 1, k.renderedKey)
    }

  bounded("candidates: no decision fields, derived provenance names the ingestion run"):
    val r = first.get
    val cands = decoded[MatchCandidate](r, PipelineJob.CandidateJoin, Dataset.Candidate)
    assert(cands.nonEmpty)
    val forbidden = Set("decision", "confidence", "score", "threshold")
    partLines(r.datasetDir(PipelineJob.CandidateJoin, Dataset.Candidate)).foreach { l =>
      assert(ujson.read(l).obj.keySet.toSet.intersect(forbidden).isEmpty, l)
    }
    cands.foreach { c =>
      assert(c.refKindA.toString == "DBLP_MENTION" || c.refKindB.toString == "DBLP_MENTION")
      assertEquals(c.provenance.inputRunIds, Vector(HtSupport.RunE))
    }
    assertEquals(r.derived.parentRunIds, Vector(HtSupport.RunE))

  // Normalised (file name, lines) of one dataset. Correspondence map: the execution's ingestion
  // run ID -> "<upstream-1>" (the derived run's only input run).
  private def view(
      r: PipelineResult,
      j: PipelineJob,
      d: Dataset,
      ingest: RunId,
      derived: RunId
  ): Vector[(String, Vector[String])] =
    val run = if j.ingestion then ingest else derived
    val upstream = Map(ingest.value -> "<upstream-1>")
    partFiles(r.datasetDir(j, d)).map { f =>
      f.getFileName.toString -> HtSupport.fileLines(f).map(RunScrub.line(_, run, upstream))
    }

  bounded("two executions: identical normalised output in both runs, inputRunIds mapped"):
    val (x, y) = (first.get, second.get)
    val jobs = PipelineJob.values.toVector.filter(_ != PipelineJob.DblpXmlExtract)
    jobs.flatMap(j => Dataset.of(j).map(d => (j, d))).foreach { (j, d) =>
      val vx = view(x, j, d, HtSupport.RunE, HtSupport.RunF)
      val vy = view(y, j, d, HtSupport.RunG, HtSupport.RunH)
      assertEquals(vy, vx, s"${j.dirName}/${d.dirName}")
    }
