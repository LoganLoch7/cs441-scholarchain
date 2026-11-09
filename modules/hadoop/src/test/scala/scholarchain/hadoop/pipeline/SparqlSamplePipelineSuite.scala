package scholarchain.hadoop.pipeline

import java.nio.file.Files

import scala.jdk.CollectionConverters.*

import scholarchain.core.blocking.{BlockStatus, CandidateBlock, CandidateSignature, MatchCandidate}
import scholarchain.core.blocking.RefKind
import scholarchain.core.enums.{IdentifierScheme, SourceType}
import scholarchain.core.id.{AuthorMentionId, CodePointOrder}
import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.{AuthorMention, AuthorshipRecord, CoauthorPairCandidate}
import scholarchain.core.model.{DblpWorkMetadata, ExactGroupStatus, ExactIdentifierGroup}
import scholarchain.core.model.{Institution, PublicationTeam, SourcePerson, SourceWork, WorkRecord}
import scholarchain.core.provenance.RunManifest
import scholarchain.core.validation.FindingCode
import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.format.HadoopReject

/** The bounded local sample run on the REAL committed samples: dblp SPARQL (15 KDD 2023 works),
  * OpenAlex and Crossref (the same 15 DOIs) and the minimised ORCID sample (10 records).
  *
  * Expected values are hand-specified from the samples (datasets/samples/SAMPLES.md and an
  * independent Python reading of the JSON, recorded in JOBS.md): 15 works, 84 author signatures (82
  * with an ORCID, all checksum-valid), team sizes 2,2,4,4,5,5,6,6,6,6,7,7,7,8,9 hence 221 pairs and
  * a largest expansion of 36; 15 OpenAlex + 15 Crossref works, 84 authors each, 39 OpenAlex
  * institutions, 10 ORCID persons with one non-DOI work value (`11589/246923`); 15 DOI groups with
  * 3 members each, 15 OpenAlex work groups, 81 OpenAlex author groups, 88 ORCID groups (84
  * cross-source, 4 single-source). They are VERIFIED by the run, never forced.
  */
class SparqlSamplePipelineSuite extends BoundedSuite:

  private lazy val result = PipelineFixtures.run(
    PipelineFixtures.sparqlSeed(),
    PipelineFixtures.sampleRunRoot,
    sources = Some(PipelineFixtures.sampleSources())
  )

  private def decodeAll[T](job: PipelineJob, ds: Dataset)(using RecordCodec[T]): Vector[T] =
    PipelineFixtures
      .lines(result, job, ds)
      .map(l => Wire.decode[T](l).fold(f => fail(s"$l: ${f.mkString}"), identity))

  private val Ex = PipelineJob.DblpSparqlExtract

  // MAP_TASKS counts launched map tasks (one per input split); REDUCE_TASKS counts launched reduce
  // tasks. LocalJobRunner 3.4.2 runs the R reduce tasks even with zero splits, so an empty-input
  // job is still a submitted MapReduce job with 0 map tasks. On this sample no block exceeds
  // maxBlockSize 200 (the largest is an rdp/rn block of a few members), so the level-2 and
  // level-3 passes read empty fallback datasets: 0 map tasks, 2 reduce tasks.
  test("every job is a real MapReduce job; empty-input blocking passes launch 0 maps"):
    println(s"ingest run: ${result.ingest.layout.runRoot}")
    println(s"derived run: ${result.derived.layout.runRoot}")
    val emptyInput = Set(PipelineJob.BlockingLevel2, PipelineJob.BlockingLevel3)
    (result.ingest.jobs ++ result.derived.jobs).foreach { j =>
      if emptyInput(j.job) then assertEquals(j.count(CounterName.MAP_TASKS), 0L, j.job.dirName)
      else assert(j.count(CounterName.MAP_TASKS) >= 1, j.job.dirName)
      assertEquals(j.count(CounterName.REDUCE_TASKS), 2L, j.job.dirName)
    }
    assertEquals(result.dataset(PipelineJob.BlockingLevel1, Dataset.Fallback).records, 0L)
    assertEquals(result.job(Ex).count(CounterName.MAP_TASKS), 2L, "one per file")
    assertEquals(
      result.ingest.jobs.map(_.job),
      Vector(
        Ex,
        PipelineJob.SourceNormalize,
        PipelineJob.PublicationTeam,
        PipelineJob.CoauthorPairExpansion
      )
    )
    assertEquals(
      result.derived.jobs.map(_.job),
      Vector(
        PipelineJob.ExactIdentifier,
        PipelineJob.CandidateSignature,
        PipelineJob.BlockingLevel1,
        PipelineJob.BlockingLevel2,
        PipelineJob.BlockingLevel3,
        PipelineJob.CandidateJoin,
        PipelineJob.MemberCoverage
      )
    )

  test("hand-expected DBLP counts: 15 works, 84 mentions, 15 metadata, 15 teams, 221 pairs"):
    assertEquals(result.dataset(Ex, Dataset.Work).records, 15L)
    assertEquals(result.dataset(Ex, Dataset.AuthorMention).records, 84L)
    assertEquals(result.dataset(Ex, Dataset.DblpMetadata).records, 15L)
    assertEquals(result.dataset(PipelineJob.PublicationTeam, Dataset.Team).records, 15L)
    assertEquals(result.dataset(PipelineJob.PublicationTeam, Dataset.Authorship).records, 84L)
    assertEquals(result.dataset(PipelineJob.CoauthorPairExpansion, Dataset.Pair).records, 221L)
    assertEquals(result.job(Ex).count(CounterName.INPUT), 99L, "15 work + 84 authorship bindings")
    assertEquals(
      result.job(PipelineJob.CoauthorPairExpansion).count(CounterName.EMITTED_PAIR),
      221L
    )
    assertEquals(result.stats.maxTeamSize, 9L)
    assertEquals(result.stats.largestPairExpansion, 36L)
    assertEquals(result.stats.largestOversizeTeam, 0L)

  test("no rejects anywhere, no skips"):
    (result.ingest.jobs ++ result.derived.jobs).foreach { j =>
      if Dataset.of(j.job).contains(Dataset.Reject) then
        assertEquals(result.dataset(j.job, Dataset.Reject).records, 0L, s"${j.job.dirName} rejects")
    }
    assertEquals(result.dataset(Ex, Dataset.Skipped).records, 0L)

  test("per-work pair counts are n(n-1)/2 of the hand-read team sizes"):
    val pairs = decodeAll[CoauthorPairCandidate](PipelineJob.CoauthorPairExpansion, Dataset.Pair)
    val perWork = pairs.groupBy(_.workId.value).values.map(_.size).toVector.sorted
    assertEquals(perWork, Vector(1, 1, 6, 6, 10, 10, 15, 15, 15, 15, 21, 21, 21, 28, 36))
    assert(pairs.forall(p => p.positionA < p.positionB))

  test("identifiers: 15 valid DOIs, 84 normalized DBLP person IDs, 82 valid ORCIDs"):
    val works = decodeAll[WorkRecord](Ex, Dataset.Work)
    assertEquals(works.count(_.doi.flatMap(_.value).isDefined), 15)
    val ids = decodeAll[AuthorMention](Ex, Dataset.AuthorMention).flatMap(_.sourceAuthorIds)
    assertEquals(
      ids.count(e => e.scheme == IdentifierScheme.DBLP_PID && e.normalized.isDefined),
      84
    )
    assertEquals(ids.count(e => e.scheme == IdentifierScheme.ORCID && e.normalized.isDefined), 82)
    val authorships = decodeAll[AuthorshipRecord](PipelineJob.PublicationTeam, Dataset.Authorship)
    assert(authorships.forall(_.researcherId.isEmpty), "no researcher identity before ER")
    assertEquals(result.job(Ex).annotateCount(FindingCode.DBLP_PID_MALFORMED.toString), 0L)

  test("DBLP metadata sidecar: one per work, INPROCEEDINGS with the KDD venue"):
    val meta = decodeAll[DblpWorkMetadata](Ex, Dataset.DblpMetadata)
    assertEquals(meta.map(_.recordType.element).distinct, Vector("inproceedings"))
    assertEquals(meta.flatMap(_.booktitle).distinct, Vector("KDD"))
    assertEquals(meta.map(_.ee.size).sum, 15)

  test("source normalization: 30 works, 10 persons, 39 institutions; D1 kept raw and annotated"):
    val sn = PipelineJob.SourceNormalize
    val works = decodeAll[SourceWork](sn, Dataset.SourceWork)
    assertEquals(works.count(_.source == SourceType.OPENALEX), 15)
    assertEquals(works.count(_.source == SourceType.CROSSREF), 15)
    assertEquals(works.map(_.authors.size).sum, 168)
    val persons = decodeAll[SourcePerson](sn, Dataset.SourcePerson)
    assertEquals(persons.size, 10)
    val d1 = persons.flatMap(_.workDois).filter(_.raw == "11589/246923")
    assertEquals(d1.map(_.value), Vector(None))
    assertEquals(
      persons.flatMap(_.findings).count(_.code == FindingCode.DOI_MALFORMED),
      1
    )
    assertEquals(decodeAll[Institution](sn, Dataset.Institution).size, 39)

  test("exact identifier groups: 199 groups, statuses hand-derived, D1 is the one missing key"):
    val xj = PipelineJob.ExactIdentifier
    val groups = decodeAll[ExactIdentifierGroup](xj, Dataset.ExactGroup)
    def of(s: IdentifierScheme, prefix: String = "") =
      groups.filter(g => g.scheme == s && g.normalizedValue.startsWith(prefix))
    assertEquals(of(IdentifierScheme.DOI).size, 15)
    assert(of(IdentifierScheme.DOI).forall(g => g.memberCount == 3L))
    assert(of(IdentifierScheme.DOI).forall(_.status == ExactGroupStatus.CROSS_SOURCE))
    assertEquals(of(IdentifierScheme.OPENALEX, "W").size, 15)
    assertEquals(of(IdentifierScheme.OPENALEX, "A").size, 81)
    assertEquals(of(IdentifierScheme.ORCID).size, 88)
    assertEquals(of(IdentifierScheme.ORCID).count(_.status == ExactGroupStatus.CROSS_SOURCE), 84)
    assertEquals(groups.size, 199)
    assert(groups.forall(!_.truncated))
    assertEquals(result.job(xj).count(CounterName.MISSING_KEY), 1L)
    assertEquals(result.job(xj).countName(BlockingCounters.groupStatus("CROSS_SOURCE")), 99L)
    assertEquals(result.job(xj).countName(BlockingCounters.groupStatus("UNIQUE")), 100L)
    groups.foreach(g => assertEquals(g.provenance.inputRunIds, Vector(result.ingest.layout.runId)))

  test("candidate signatures: one per ref (262 researchers, 45 works), built by core builders"):
    val sigs = decodeAll[CandidateSignature](PipelineJob.CandidateSignature, Dataset.Signature)
    assertEquals(sigs.count(_.researcher.isDefined), 262)
    assertEquals(sigs.count(_.work.isDefined), 45)
    assertEquals(sigs.map(_.ref.value).distinct.size, sigs.size)
    assertEquals(sigs.count(_.researcher.exists(_.refKind == RefKind.SOURCE_PERSON)), 10)

  test("blocks and candidates obey the core contracts; no decision, score or confidence"):
    val blocks =
      PipelineJob.BlockingLevels.flatMap(j => decodeAll[CandidateBlock](j, Dataset.Block))
    assert(blocks.nonEmpty)
    val members = BlockMemberChecks.verifyAll(result)
    assertEquals(members.problems, Vector.empty)
    assertEquals(members.blocksVerified, blocks.size)
    assert(blocks.forall(b => members.memberLines.get(b.blockId).contains(b.memberCount)))
    val max = TestSupport.settings.blocking.maxBlockSize.toLong
    assert(result.blockStats.peakBufferedMembers <= max + 1, "maxBlockSize + 1")
    val rdp = blocks.filter(_.kind == "rdp")
    assertEquals(rdp.size, 84, "one rdp block per (DOI, position): DBLP + OpenAlex + Crossref")
    assert(rdp.forall(_.memberCount == 3L))
    assert(rdp.forall(_.status == BlockStatus.EMITTED))
    assert(rdp.forall(_.eligiblePairCount == 2L), "the OpenAlex x Crossref pair is not eligible")
    val cands = decodeAll[MatchCandidate](PipelineJob.CandidateJoin, Dataset.Candidate)
    assert(cands.nonEmpty)
    assertEquals(cands.map(_.pairId.value).distinct.size, cands.size)
    cands.foreach { c =>
      assert(CodePointOrder.compare(c.refA.value, c.refB.value) < 0)
      assert(
        c.refKindA == RefKind.DBLP_MENTION || c.refKindB == RefKind.DBLP_MENTION ||
          c.refKindA == RefKind.DBLP_WORK || c.refKindB == RefKind.DBLP_WORK
      )
      val sameWork =
        (AuthorMentionId.parse(c.refA.value), AuthorMentionId.parse(c.refB.value)) match
          case (Right(x), Right(y)) => x.workId == y.workId
          case _                    => false
      assert(!sameWork, "two mentions of one DBLP work are never candidates")
      assertEquals(c.blockKeys, c.blockKeys.distinct.sorted(using CodePointOrder.ordering))
      assertEquals(c.datasetSnapshot, PipelineFixtures.SampleSnapshot)
      assertEquals(c.provenance.inputRunIds, Vector(result.ingest.layout.runId))
    }
    val json = PipelineFixtures.lines(result, PipelineJob.CandidateJoin, Dataset.Candidate)
    assert(!json.exists(l => l.contains("\"confidence\"") || l.contains("\"decision\"")))
    assert(result.blockStats.largestBlockSize >= 3L)
    println(
      s"largest block: ${result.blockStats.largestBlockKey} ${result.blockStats.largestBlockSize}"
    )

  test("every record carries source, snapshot, step and its run's ID"):
    val ingestRun = result.ingest.layout.runId
    decodeAll[WorkRecord](Ex, Dataset.Work).foreach { w =>
      assertEquals(w.provenance.snapshot, Some(PipelineFixtures.SampleSnapshot))
      assertEquals(w.provenance.step, "hadoop.dblp-sparql-extract")
      assertEquals(w.provenance.runId, ingestRun)
    }
    decodeAll[PublicationTeam](PipelineJob.PublicationTeam, Dataset.Team).foreach { t =>
      assertEquals(t.provenance.step, "hadoop.publication-team")
      assertEquals(t.provenance.runId, ingestRun)
    }
    decodeAll[SourceWork](PipelineJob.SourceNormalize, Dataset.SourceWork).foreach { w =>
      val expected =
        if w.source == SourceType.OPENALEX then PipelineFixtures.OpenAlexSnapshot
        else PipelineFixtures.CrossrefSnapshot
      assertEquals(w.provenance.snapshot, Some(expected))
    }

  test("both manifests decode; the derived run names the ingestion run as its parent"):
    val m1 = Wire
      .decode[RunManifest](Files.readString(result.ingest.layout.manifestFile).trim)
      .fold(f => fail(f.mkString), identity)
    val m2 = Wire
      .decode[RunManifest](Files.readString(result.derived.layout.manifestFile).trim)
      .fold(f => fail(f.mkString), identity)
    assertEquals(m1.inputs.size, 5)
    assertEquals(m2.parentRunIds, Vector(result.ingest.layout.runId))
    assertEquals(m1.parameters.get("blocking.maxBlockSize"), Some("200"))
    assertEquals(m1.parameters.get("blocking.version"), Some("blocking-v1"))
    assert(m2.outputSchemaVersions.contains("candidate-block-member-v1"))
    assert(m2.outputSchemaVersions.contains("hadoop-block-stats-v2"))
    assert(!m2.outputSchemaVersions.contains("hadoop-block-stats-v1"))
    val report = ujson.read(Files.readString(result.derived.layout.reportFile))
    assertEquals(
      report("maxima")("peakBufferedMembers").num.toLong,
      result.blockStats.peakBufferedMembers
    )
    Vector(result.ingest, result.derived).foreach { r =>
      assert(Files.isRegularFile(r.layout.reportFile))
      val index = ujson.read(Files.readString(r.layout.exportIndexFile))
      assertEquals(index("datasets").arr.size, r.datasets.size)
    }

  test("rejects decode as hadoop-reject-v1; outputs stay under the run directories"):
    assert(result.ingest.layout.runRoot.startsWith(PipelineFixtures.sampleRunRoot))
    PipelineFixtures.lines(result, Ex, Dataset.Reject).foreach { l =>
      assert(Wire.decode[HadoopReject](l).isRight)
    }

  // Extraction file names, read from the bytecode of the cached jars (javap):
  //   snappy-java 1.1.10.4 SnappyLoader: File(<org.xerial.snappy.tempdir | java.io.tmpdir>,
  //     String.format("snappy-%s-%s-%s", version, UUID, System.mapLibraryName("snappyjava")))
  //     -> snappy-1.1.10.4-<uuid>-libsnappyjava.so;
  //   lz4-java 1.8.0 net.jpountz.util.Native: temp file "liblz4-java-" + random + "." + extension
  //     in java.io.tmpdir (plus a ".lck" lock file).
  // Indirect evidence that neither library initialised; it complements, never replaces, the codec
  // checks of LocalJobConfSuite.
  test("no snappy-java or lz4-java native library was extracted into java.io.tmpdir"):
    val tmp = System.getProperty("java.io.tmpdir")
    val dirs = (tmp +: Option(System.getProperty("org.xerial.snappy.tempdir")).toVector).distinct
    val names = dirs.flatMap { d =>
      val s = Files.list(java.nio.file.Paths.get(d))
      try s.iterator().asScala.map(_.getFileName.toString).toVector
      finally s.close()
    }
    val snappyLib = """snappy-.+-.*snappyjava.*""".r
    val lz4Lib = """liblz4-java-.*""".r
    assertEquals(names.filter(n => snappyLib.matches(n) || lz4Lib.matches(n)), Vector.empty)
    assert(!snappyLib.matches("codec-ext-refusal-123"), "the refusal fixture dir cannot collide")
