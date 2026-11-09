package scholarchain.hadooptests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.util.Try

import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.{AuthorMention, AuthorshipRecord, CoauthorPairCandidate}
import scholarchain.core.model.{PublicationTeam, WorkRecord}
import scholarchain.core.provenance.RunManifest
import scholarchain.core.validation.{SourceText, SourceYear}
import scholarchain.hadoop.format.{HadoopReject, HadoopSkip, TaskStats}
import scholarchain.hadoop.pipeline.{CounterName, Dataset, LocalJobConf, PipelineJob}
import scholarchain.hadoop.pipeline.PipelineResult
import scholarchain.hadooptests.HtSupport.{partLines, sha256Hex, slice}

// J01 -> J07 -> J08 on the SYNTHETIC mixed-defect document (MixedDoc), two splits, two
// reducers, LocalJobRunner. All expected values are hand-specified below.
class XmlPipelineSuite extends BoundedSuite:

  private val built = MixedDoc.build()
  private val doc = built.doc

  private lazy val run: Try[PipelineResult] = Try {
    val in = HtSupport.writeInput(MixedDoc.FileName, doc, Some(Synth.EntityDtd.getBytes(UTF_8)))
    val l = HtSupport.limits(8192, 2, HtSupport.halfSplit(doc.length))
    val s = HtSupport.settings(100, 500, l)
    val out = HtSupport.newTempDir("ht-out-m-")
    HtSupport.runXml(in, MixedDoc.Snapshot, UTF_8, s, HtSupport.RunA, out)
  }

  private def result: PipelineResult = run.get

  private def lines(job: PipelineJob, ds: Dataset): Vector[String] =
    partLines(result.dataset(job, ds).path)

  private def decoded[T](ls: Vector[String])(using RecordCodec[T]): Vector[T] =
    ls.map(l => Wire.decode[T](l).fold(f => fail(s"undecodable line: ${f.mkString}"), identity))

  private val J01 = PipelineJob.DblpXmlExtract
  private val J07 = PipelineJob.PublicationTeam
  private val J08 = PipelineJob.CoauthorPairExpansion

  private def works: Map[String, WorkRecord] =
    decoded[WorkRecord](lines(J01, Dataset.Work)).map(w => w.workId.value -> w).toMap

  private def work(key: String): WorkRecord =
    works.getOrElse("dblp:" + key, fail(s"no accepted work $key"))

  private def codes(w: WorkRecord): Vector[String] = w.findings.map(_.code.toString)

  bounded("J01 counters: every input chunk is accepted, a duplicate, skipped or rejected"):
    val o = result.job(J01)
    assertEquals(o.count(CounterName.INPUT), 26L)
    assertEquals(o.count(CounterName.ACCEPTED), 13L)
    assertEquals(o.count(CounterName.DUPLICATE), 1L)
    assertEquals(o.count(CounterName.SKIPPED_TYPE), 1L)
    assertEquals(o.count(CounterName.REJECTED), 11L)
    assertEquals(o.count(CounterName.CONFLICT), 1L)
    assertEquals(o.count(CounterName.MISSING_KEY), 1L)
    assertEquals(o.count(CounterName.TRUNCATED_RECORD), 1L)
    assertEquals(o.count(CounterName.GAP_REJECTED), 1L)
    assertEquals(o.count(CounterName.RECORD_TOO_LARGE), 1L)
    assertEquals(o.count(CounterName.MENTIONS), 13L)
    assertEquals(o.count(CounterName.MAP_TASKS), 2L)
    assertEquals(o.count(CounterName.REDUCE_TASKS), 2L)
    assertEquals(o.rejectCount("MISSING_SOURCE_ID"), 1L)
    assertEquals(o.rejectCount("MISSING_TITLE"), 1L)
    assertEquals(o.rejectCount("AUTHOR_SEQUENCE_CORRUPT"), 1L)
    assertEquals(o.rejectCount("MALFORMED_STABLE_ID"), 1L)
    // m17, the gap, m20, m22 and m23 (RECORD_TOO_LARGE once core adds the code, D-e)
    assertEquals(o.rejectCount("UNPARSEABLE_RECORD") + o.rejectCount("RECORD_TOO_LARGE"), 5L)
    // both copies of m/13 (DUPLICATE_SOURCE_RECORD once core adds the code, D-e)
    assertEquals(
      o.rejectCount("INVARIANT_VIOLATED") + o.rejectCount("DUPLICATE_SOURCE_RECORD"),
      2L
    )

  bounded("J01 accepted exactly the 13 expected works and 13 author mentions"):
    val expected = Vector(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 21).map(i => s"dblp:m/$i").toSet
    assertEquals(works.keySet, expected)
    assertEquals(lines(J01, Dataset.Work).size, 13)
    assertEquals(decoded[AuthorMention](lines(J01, Dataset.AuthorMention)).size, 13)

  bounded("raw values, normalized values and ANNOTATE findings are kept side by side"):
    val m1 = work("m/1")
    assertEquals(m1.title, "On k-Means\n  Clustering 2.")
    assertEquals(m1.normalizedTitle, "on k means clustering 2")
    assertEquals(m1.year, Some(SourceYear("2021", Some(2021))))
    assertEquals(
      m1.doi,
      Some(SourceText("https://doi.org/10.1145/ABC.123", Some("10.1145/abc.123")))
    )
    assertEquals(
      m1.externalIds.map(e => (e.scheme.toString, e.raw, e.normalized)),
      Vector(("DOI", "https://doi.org/10.1145/XYZ.9", Some("10.1145/xyz.9")))
    )
    assertEquals(codes(m1), Vector.empty)
    assertEquals(m1.authors.map(_.name), Vector(MixedDoc.Mueller, "Bo Chen"))
    val mueller = "m" + HtSupport.str(0xfc) + "ller"
    assertEquals(m1.authors.map(_.normalizedName), Vector(mueller, "bo chen"))
    assertEquals(
      m1.authors.head.sourceAuthorIds.map(e => (e.scheme.toString, e.raw, e.normalized)),
      Vector(("ORCID", "0000-0002-1825-0097", Some("0000-0002-1825-0097")))
    )
    assertEquals(work("m/2").year, None)
    assertEquals(codes(work("m/2")), Vector("YEAR_MISSING"))
    assertEquals(work("m/3").year, Some(SourceYear("20x3", None)))
    assertEquals(codes(work("m/3")), Vector("YEAR_MALFORMED"))
    assertEquals(work("m/4").year, Some(SourceYear("1800", None)))
    assertEquals(codes(work("m/4")), Vector("YEAR_IMPLAUSIBLE"))

  bounded("malformed DOI (ORCID-sample residual D1 shape) and ORCID are preserved and flagged"):
    val m5 = work("m/5")
    assertEquals(m5.doi, Some(SourceText("https://doi.org/11589/246923", None)))
    assertEquals(codes(m5), Vector("DOI_MALFORMED"))
    val m6 = work("m/6")
    assertEquals(codes(m6), Vector("ORCID_MALFORMED"))
    assertEquals(
      m6.authors.head.sourceAuthorIds.map(e => (e.scheme.toString, e.raw, e.normalized)),
      Vector(("ORCID", "0000-0002-1825-0098", None))
    )

  bounded("editor-only work: kept with NO_AUTHORS, no team, no authorship, no pair"):
    val m7 = work("m/7")
    assertEquals(m7.authors, Vector.empty)
    assertEquals(codes(m7), Vector("NO_AUTHORS"))
    val teams = decoded[PublicationTeam](lines(J07, Dataset.Team))
    assert(!teams.exists(_.workId.value == "dblp:m/7"))
    assertEquals(result.job(J07).count(CounterName.NO_AUTHORS), 1L)

  bounded("Unicode: NFC and NFD names share a key, raw bytes are preserved; non-BMP and RTL"):
    val m8 = work("m/8").authors.head
    val m9 = work("m/9").authors.head
    assertEquals(m8.name, MixedDoc.NfcName)
    assertEquals(m9.name, MixedDoc.NfdName)
    assertNotEquals(m8.name, m9.name)
    assertEquals(m8.normalizedName, MixedDoc.NormJoseGarcia)
    assertEquals(m9.normalizedName, MixedDoc.NormJoseGarcia)
    assertEquals(work("m/10").title, MixedDoc.FrakturTitle)
    assertEquals(work("m/10").normalizedTitle, MixedDoc.NormFrakturTitle)
    val m11 = work("m/11").authors.head
    assertEquals(m11.name, MixedDoc.HebrewRlm)
    assertEquals(m11.normalizedName, MixedDoc.Hebrew)

  bounded("provenance of every accepted record names source, snapshot, step, version and run"):
    works.values.foreach { w =>
      val p = w.provenance
      assertEquals(p.sourceType.toString, "DBLP")
      assertEquals(p.sourceRecordId.map(_.value), Some(w.workId.value))
      assertEquals(p.snapshot, Some(MixedDoc.Snapshot))
      assertEquals(p.step, "hadoop.dblp-xml-extract")
      assertEquals(p.stepVersion, HtSupport.StepVersion)
      assertEquals(p.runId, HtSupport.RunA)
      assertEquals(p.inputRunIds, Vector.empty)
    }

  bounded("rejects carry location, raw hash, length, snapshot, run and reason"):
    val rejects = decoded[HadoopReject](lines(J01, Dataset.Reject))
    assertEquals(rejects.size, 11)
    val sp = built.spans
    def expect(label: String, offset: Long, length: Long, ok: Set[String]) =
      val r = rejects.find(_.byteOffset == offset).getOrElse(fail(s"no reject for $label"))
      assertEquals(r.rawLength, length, label)
      assertEquals(r.rawSha256, sha256Hex(slice(doc, offset, length)), label)
      assert(r.findings.map(_.code.toString).toSet.subsetOf(ok), s"$label: ${r.findings}")
      assert(r.findings.nonEmpty, label)
      assertEquals(r.inputPath, MixedDoc.FileName, label)
      assertEquals(r.snapshot, MixedDoc.Snapshot, label)
      assertEquals(r.charset, Some("UTF-8"), label)
      assertEquals(r.runId, HtSupport.RunA, label)
      assertEquals(r.step, "hadoop.dblp-xml-extract", label)
      assert(r.rawExcerpt.codePointCount(0, r.rawExcerpt.length) <= 200, label)
    def at(label: String, ok: Set[String]) =
      expect(label, sp.span(label).offset, sp.span(label).length, ok)
    val conflict = Set("INVARIANT_VIOLATED", "DUPLICATE_SOURCE_RECORD")
    at("m13a", conflict)
    at("m13b", conflict)
    at("m14", Set("MISSING_SOURCE_ID"))
    at("m15", Set("MISSING_TITLE"))
    at("m16", Set("AUTHOR_SEQUENCE_CORRUPT"))
    at("m17", Set("UNPARSEABLE_RECORD"))
    at("m18", Set("MALFORMED_STABLE_ID"))
    at("m22", Set("UNPARSEABLE_RECORD"))
    at("m23", Set("UNPARSEABLE_RECORD", "RECORD_TOO_LARGE"))
    val gapStart = sp.span("m19").end
    expect("gap", gapStart, sp.span("m20").offset - gapStart, Set("UNPARSEABLE_RECORD"))
    val m20 = sp.span("m20").offset
    expect("m20", m20, sp.span("m21").offset - m20, Set("UNPARSEABLE_RECORD"))

  // Contract (format/HadoopFormats.scala, HadoopReject): "`nativeId` is the source identifier AS
  // GIVEN, when one could be read". For DBLP the identifier as given is the record's `key`
  // attribute (for example `m/13`), not the namespaced SourceRecordId `dblp:m/13`. All mismatches
  // are collected so that one run shows every deviating reject.
  bounded("reject nativeId is the DBLP key as given (or absent when none could be read)"):
    val rejects = decoded[HadoopReject](lines(J01, Dataset.Reject))
    val sp = built.spans
    val expected = Vector(
      "m13a" -> Some("m/13"),
      "m13b" -> Some("m/13"),
      "m14" -> None,
      "m15" -> Some("m/15"),
      "m16" -> Some("m/16"),
      "m17" -> None,
      "m18" -> Some(MixedDoc.NfdKey),
      "m20" -> None,
      "m22" -> None,
      "m23" -> None
    )
    val mismatches = expected.flatMap { (label, id) =>
      val got = rejects.find(_.byteOffset == sp.span(label).offset).map(_.nativeId)
      Option.when(got != Some(id))(s"$label: expected $id, obtained ${got.getOrElse("no reject")}")
    }
    assertEquals(mismatches, Vector.empty[String])

  bounded("an unselected www record is listed as skipped, never silently dropped"):
    val skips = decoded[HadoopSkip](lines(J01, Dataset.Skipped))
    val m19 = built.spans.span("m19")
    val sha = sha256Hex(slice(doc, m19.offset, m19.length))
    assertEquals(
      skips.map(s => (s.recordType, s.nativeId, s.byteOffset, s.rawSha256)),
      Vector(("www", Some("homepages/m19"), m19.offset, sha))
    )

  bounded("J07 and J08: teams, authorships and the single pair of the mixed document"):
    val o7 = result.job(J07)
    assertEquals(o7.count(CounterName.INPUT), 13L)
    assertEquals(o7.count(CounterName.ACCEPTED), 13L)
    assertEquals(o7.count(CounterName.TEAMS), 12L)
    assertEquals(o7.count(CounterName.AUTHORSHIPS), 13L)
    assertEquals(o7.count(CounterName.CONFLICT), 0L)
    assertEquals(o7.count(CounterName.SCHEMA_FAILURE), 0L)
    assertEquals(decoded[PublicationTeam](lines(J07, Dataset.Team)).size, 12)
    val auths = decoded[AuthorshipRecord](lines(J07, Dataset.Authorship))
    assertEquals(auths.size, 13)
    assert(auths.forall(_.researcherId.isEmpty), "no researcher identity before ER")
    assertEquals(lines(J07, Dataset.Reject), Vector.empty)
    val o8 = result.job(J08)
    assertEquals(o8.count(CounterName.INPUT), 12L)
    assertEquals(o8.count(CounterName.EMITTED_PAIR), 1L)
    assertEquals(o8.count(CounterName.OVERSIZE_AUTHOR_TEAM), 0L)
    val pairs = decoded[CoauthorPairCandidate](lines(J08, Dataset.Pair))
    assertEquals(
      pairs.map(p => (p.mentionA.value, p.positionA, p.mentionB.value, p.positionB)),
      Vector(("mention:dblp:m/1#1", 1, "mention:dblp:m/1#2", 2))
    )
    assertEquals(lines(J08, Dataset.OversizeTeam), Vector.empty)
    val stats = decoded[TaskStats](lines(J08, Dataset.Stats))
    assertEquals(HtSupport.mergeStats(stats), TaskStats(12, 2, 1, 0, 1))
  // The human limit is LOCAL CONCURRENCY: at most 2 map and 2 reduce tasks running at once.
  // LocalJobRunner sizes its map / reduce thread pools from mapreduce.local.map.tasks.maximum and
  // mapreduce.local.reduce.tasks.maximum (hadoop-engineer's javap evidence, relayed by the
  // orchestrator). Checked twice: the limits this run recorded in its own manifest, and the
  // Hadoop configuration LocalJobConf builds from those limits. MAP_TASKS / REDUCE_TASKS count
  // LAUNCHED tasks and are checked separately below.
  bounded("local concurrency: at most 2 map and 2 reduce tasks configured for the run"):
    val manifest = Wire
      .decode[RunManifest](Files.readString(result.layout.manifestFile, UTF_8).trim)
      .fold(f => fail(f.mkString), identity)
    assertEquals(manifest.parameters.get("limits.maxLocalMaps"), Some("2"))
    assertEquals(manifest.parameters.get("limits.maxLocalReduces"), Some("2"))
    val l = HtSupport.limits(8192, 2, HtSupport.halfSplit(doc.length))
    val conf = LocalJobConf.create(HtSupport.tmpRoot.resolve("ht-unused-scratch"), l)
    assertEquals(conf.get("mapreduce.local.map.tasks.maximum"), "2")
    assertEquals(conf.get("mapreduce.local.reduce.tasks.maximum"), "2")
    assertEquals(conf.get("mapreduce.framework.name"), "local")

  // Hand model of FileInputFormat.getSplits for an uncompressed local file of `length` bytes with
  // split size `size` (= splitMaxBytes, below the local block size): while remaining / size >
  // 1.1 (SPLIT_SLOP) cut one split of `size` bytes; a non-zero remainder is one more split; an
  // empty file is one split.
  private def splits(length: Long, size: Long): Long =
    if length == 0 then 1L
    else
      var remaining = length
      var n = 0L
      while remaining.toDouble / size.toDouble > 1.1 do
        n += 1
        remaining -= size
      if remaining != 0 then n + 1 else n

  private def splitsOf(dir: Path, size: Long): Long =
    HtSupport.partFiles(dir).map(f => splits(Files.size(f), size)).sum

  bounded("launched tasks: map tasks = input splits by hand split arithmetic; 2 reduce tasks"):
    val size = HtSupport.halfSplit(doc.length).get
    assertEquals(splits(doc.length.toLong, size), 2L, "hand check of the model itself")
    assertEquals(result.job(J01).count(CounterName.MAP_TASKS), 2L)
    val j07 = splitsOf(result.dataset(J01, Dataset.Work).path, size)
    val j08 = splitsOf(result.dataset(J07, Dataset.Team).path, size)
    assertEquals(result.job(J07).count(CounterName.MAP_TASKS), j07)
    assertEquals(result.job(J08).count(CounterName.MAP_TASKS), j08)
    Vector(J01, J07, J08).foreach(j =>
      assertEquals(result.job(j).count(CounterName.REDUCE_TASKS), 2L, j.dirName)
    )
