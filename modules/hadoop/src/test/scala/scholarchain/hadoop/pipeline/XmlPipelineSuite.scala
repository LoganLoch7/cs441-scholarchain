package scholarchain.hadoop.pipeline

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import scholarchain.core.id.RunId
import scholarchain.core.json.Wire
import scholarchain.core.model.{DblpRecordType, DblpWorkMetadata, WorkRecord}
import scholarchain.core.validation.FindingCode
import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.format.{HadoopOversize, HadoopReject, HadoopSkip}

/** LocalJobRunner runs of the pipeline on the SYNTHETIC XML fixtures. Expected values are
  * hand-counted from the fixture files.
  */
class XmlPipelineSuite extends BoundedSuite:

  private val out = TestSupport.tempDir("xml-pipeline-")
  private val X = PipelineJob.DblpXmlExtract

  private def normalized(r: PipelineResult, job: PipelineJob, ds: Dataset): Vector[String] =
    val n = LogicalOutput.Normalization(r.run(job).layout.runId.value, Map.empty)
    LogicalOutput.multiset(r.datasetDir(job, ds), n).fold(e => fail(e), identity)

  test("basic.xml: hand-counted works, mentions, metadata, skips, teams and pairs; no rejects"):
    val r =
      PipelineFixtures.run(PipelineFixtures.fixtureSeed("dblp/basic.xml", "synthetic-basic"), out)
    assertEquals(r.dataset(X, Dataset.Work).records, 5L)
    assertEquals(r.dataset(X, Dataset.AuthorMention).records, 7L)
    assertEquals(r.dataset(X, Dataset.DblpMetadata).records, 5L)
    assertEquals(r.dataset(X, Dataset.Skipped).records, 1L)
    assertEquals(r.dataset(X, Dataset.Reject).records, 0L)
    assertEquals(r.dataset(PipelineJob.PublicationTeam, Dataset.Team).records, 4L)
    assertEquals(r.dataset(PipelineJob.PublicationTeam, Dataset.Authorship).records, 7L)
    assertEquals(r.job(PipelineJob.PublicationTeam).count(CounterName.NO_AUTHORS), 1L)
    assertEquals(r.dataset(PipelineJob.CoauthorPairExpansion, Dataset.Pair).records, 4L)
    assertEquals(r.job(X).count(CounterName.INPUT), 6L)
    assertEquals(r.job(X).count(CounterName.SKIPPED_TYPE), 1L)
    assertEquals(r.job(X).annotateCount("YEAR_MISSING"), 1L)
    assertEquals(r.job(X).annotateCount("YEAR_MALFORMED"), 1L)
    val skip =
      PipelineFixtures
        .lines(r, X, Dataset.Skipped)
        .map(l => Wire.decode[HadoopSkip](l).toOption.get)
    assertEquals(
      skip.map(s => (s.recordType, s.nativeId)),
      Vector(("www", Some("homepages/00/0000")))
    )
    val works =
      PipelineFixtures.lines(r, X, Dataset.Work).map(l => Wire.decode[WorkRecord](l).toOption.get)
    val byKey = works.map(w => w.workId.value -> w).toMap
    assertEquals(
      byKey("dblp:phd/synth/Gamma22").findings.map(_.code),
      Vector(FindingCode.YEAR_MISSING)
    )
    assertEquals(
      byKey("dblp:journals/synth/Delta21").findings.map(_.code),
      Vector(FindingCode.YEAR_MALFORMED)
    )
    assertEquals(byKey("dblp:conf/synth/2023").findings.map(_.code), Vector(FindingCode.NO_AUTHORS))
    assertEquals(
      byKey("dblp:conf/synth/Beta23").normalizedTitle,
      "multi line title with h2o and " + TestSupport.cp(0xe9) + "t" + TestSupport.cp(0xe9)
    )
    val meta = PipelineFixtures
      .lines(r, X, Dataset.DblpMetadata)
      .map(l => Wire.decode[DblpWorkMetadata](l).toOption.get)
      .map(m => m.workId.value -> m)
      .toMap
    val alpha = meta("dblp:journals/synth/Alpha24")
    assertEquals(alpha.recordType, DblpRecordType.ARTICLE)
    assertEquals(alpha.journal, Some("Synthetic Journal"))
    assertEquals(alpha.ee.size, 2)
    assertEquals(meta("dblp:conf/synth/Beta23").booktitle, Some("SYNTH"))
    val report = ujson.read(Files.readString(r.layout.reportFile))
    assertEquals(report("charset").str, "ISO-8859-1")
    assertEquals(report("prolog")("declaredEncoding").str, "ISO-8859-1")

  test("basic.xml split into many 128-byte splits gives the same logical output as one split"):
    val one =
      PipelineFixtures.run(PipelineFixtures.fixtureSeed("dblp/basic.xml", "synthetic-basic"), out)
    val many = PipelineFixtures.run(
      PipelineFixtures.fixtureSeed("dblp/basic.xml", "synthetic-basic"),
      out,
      PipelineFixtures.withLimits(_.copy(splitMaxBytes = Some(128L)))
    )
    assertEquals(one.job(X).count(CounterName.MAP_TASKS), 1L)
    assert(many.job(X).count(CounterName.MAP_TASKS) > 1L, "the input really was split")
    Vector(
      X -> Dataset.Work,
      X -> Dataset.AuthorMention,
      X -> Dataset.DblpMetadata,
      X -> Dataset.Skipped,
      PipelineJob.PublicationTeam -> Dataset.Team,
      PipelineJob.PublicationTeam -> Dataset.Authorship,
      PipelineJob.CoauthorPairExpansion -> Dataset.Pair
    ).foreach { (j, d) =>
      assertEquals(normalized(many, j, d), normalized(one, j, d), s"${j.dirName}/${d.dirName}")
    }

  test("defects.xml: every defect is a visible, counted reject; duplicates and conflicts counted"):
    val r = PipelineFixtures.run(
      PipelineFixtures.fixtureSeed("dblp/defects.xml", "synthetic-defects"),
      out
    )
    val j = r.job(X)
    assertEquals(r.dataset(X, Dataset.Work).records, 2L, "Dup (one copy) and Ok")
    assertEquals(r.dataset(X, Dataset.Reject).records, 10L)
    assertEquals(j.count(CounterName.INPUT), 13L)
    assertEquals(j.count(CounterName.REJECTED), 10L)
    assertEquals(j.count(CounterName.DUPLICATE), 1L)
    assertEquals(j.count(CounterName.CONFLICT), 1L)
    assertEquals(j.count(CounterName.MISSING_KEY), 1L)
    assertEquals(j.count(CounterName.GAP_REJECTED), 1L)
    assertEquals(j.count(CounterName.TRUNCATED_RECORD), 1L)
    assertEquals(j.rejectCount("UNPARSEABLE_RECORD"), 4L)
    assertEquals(j.rejectCount("MISSING_SOURCE_ID"), 1L)
    assertEquals(j.rejectCount("MALFORMED_STABLE_ID"), 1L)
    assertEquals(j.rejectCount("MISSING_TITLE"), 1L)
    assertEquals(j.rejectCount("AUTHOR_SEQUENCE_CORRUPT"), 1L)
    assertEquals(j.rejectCount("DUPLICATE_SOURCE_RECORD"), 2L, "the two conflicting copies")
    val rejects = PipelineFixtures
      .lines(r, X, Dataset.Reject)
      .map(l => Wire.decode[HadoopReject](l).toOption.get)
    rejects.foreach { rj =>
      assertEquals(rj.inputPath, "dblp/defects.xml")
      assertEquals(rj.snapshot, "synthetic-defects")
      assertEquals(rj.runId, r.layout.runId)
      assertEquals(rj.charset, Some("ISO-8859-1"))
      assert(rj.byteOffset > 0)
      assertEquals(rj.rawSha256.length, 64)
    }
    assertEquals(rejects.map(_.rejectId).distinct.size, 10, "conflicting copies differ by offset")
    // nativeId is the source key AS GIVEN, also on the reducer-side conflict path
    val conflicts = rejects.filter(_.findings.exists(_.code == FindingCode.DUPLICATE_SOURCE_RECORD))
    assertEquals(conflicts.map(_.nativeId).distinct, Vector(Some("journals/synth/Conflict")))
    assertEquals(r.dataset(PipelineJob.CoauthorPairExpansion, Dataset.Pair).records, 1L)

  test("an oversize record is rejected as RECORD_TOO_LARGE with its full length"):
    val r = PipelineFixtures.run(
      PipelineFixtures.fixtureSeed("dblp/basic.xml", "synthetic-basic"),
      out,
      PipelineFixtures.withLimits(_.copy(maxRecordBytes = 300))
    )
    val j = r.job(X)
    assert(j.count(CounterName.RECORD_TOO_LARGE) >= 1L)
    assertEquals(j.rejectCount("RECORD_TOO_LARGE"), j.count(CounterName.RECORD_TOO_LARGE))

  test("an internal DTD subset refuses the whole input before any run directory is written"):
    val seed = PipelineFixtures.fixtureSeed("dblp/hostile-internal-subset.xml", "synthetic-hostile")
    val runId = RunId.fresh()
    val e = intercept[PipelineException](PipelineFixtures.run(seed, out, runId = runId))
    assert(e.getMessage.contains("internal DTD subset"), e.getMessage)
    assert(!Files.exists(OutputLayout(out, "synthetic-hostile", runId).runRoot))

  test("an input whose extension selects a native codec (.snappy) is refused"):
    val (root, file) =
      Generated.write("codec-ext-refusal-", "records.xml.snappy", Generated.teamsXml(Seq(2)))
    val seed = PipelineFixtures.xmlSeed(root, file, "synthetic-snappy", UTF_8, withDtd = false)
    val e = intercept[PipelineException](PipelineFixtures.run(seed, out))
    assert(e.getMessage.contains("SnappyCodec"), e.getMessage)

  test("giant teams: oversize teams are reported and counted, never partially expanded"):
    // team sizes 1, 2, 3, 5, 7 with ingestion.maxPairExpansionTeamSize = 5 and
    // largeTeamThreshold = 4: pairs 0 + 1 + 3 + 10 = 14; the team of 7 (21 pairs) is oversize
    val (root, file) =
      Generated.write("giant-", "teams.xml", Generated.teamsXml(Seq(1, 2, 3, 5, 7)))
    val base = TestSupport.settings
    val settings = base.copy(ingestion =
      base.ingestion.copy(largeTeamThreshold = 4, maxPairExpansionTeamSize = 5)
    )
    val seed = PipelineFixtures.xmlSeed(root, file, "synthetic-giant", UTF_8, withDtd = false)
    val r = PipelineFixtures.run(seed, out, settings)
    val pj = r.job(PipelineJob.CoauthorPairExpansion)
    assertEquals(r.dataset(PipelineJob.CoauthorPairExpansion, Dataset.Pair).records, 14L)
    assertEquals(pj.count(CounterName.EMITTED_PAIR), 14L)
    assertEquals(pj.count(CounterName.OVERSIZE_AUTHOR_TEAM), 1L)
    assertEquals(pj.count(CounterName.PAIRS_NOT_EMITTED), 21L)
    assertEquals(pj.count(CounterName.LARGE_TEAM), 2L)
    assertEquals(r.dataset(PipelineJob.PublicationTeam, Dataset.Team).records, 5L, "teams are kept")
    assertEquals(r.dataset(PipelineJob.PublicationTeam, Dataset.Authorship).records, 18L)
    val over = PipelineFixtures
      .lines(r, PipelineJob.CoauthorPairExpansion, Dataset.OversizeTeam)
      .map(l => Wire.decode[HadoopOversize](l).toOption.get)
    assertEquals(
      over.map(o => (o.subjectId, o.size, o.limit, o.wouldEmit, o.emitted)),
      Vector(("dblp:journals/gen/T4", 7L, 5L, 21L, 0L))
    )
    assertEquals(over.head.sampleMemberIds.size, 5)
    val pairsOfT4 = PipelineFixtures
      .lines(r, PipelineJob.CoauthorPairExpansion, Dataset.Pair)
      .count(_.contains("\"workId\":\"dblp:journals/gen/T4\""))
    assertEquals(pairsOfT4, 0, "no partial pair set for the oversize team")
    assertEquals(r.stats.maxTeamSize, 7L)
    assertEquals(r.stats.largestPairExpansion, 10L)
    assertEquals(r.stats.largestOversizeTeam, 7L)
    val works =
      PipelineFixtures.lines(r, X, Dataset.Work).map(l => Wire.decode[WorkRecord](l).toOption.get)
    assertEquals(works.count(_.findings.exists(_.code == FindingCode.LARGE_TEAM)), 2)
