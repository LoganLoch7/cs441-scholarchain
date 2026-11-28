package scholarchain.hadoop.pipeline

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.core.id.RunId
import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.format.HadoopReject
import scholarchain.core.json.Wire
import scholarchain.core.validation.FindingCode

import MultiFileFixtures.*

/** Several input files per role (human authorization HA8 item 5): dblp SPARQL works and
  * authorships, OpenAlex, Crossref and ORCID envelopes, and dblp XML.
  *
  *   - a run over several files per role gives the same logical output as the single-file run of
  *     the same items (location fields of rejects/skips aside, which name the file);
  *   - the order in which the files are given does not change any output file (byte-equal after the
  *     run-ID normalisation);
  *   - identical repeats across files are counted (DUPLICATE), differing ones rejected (CONFLICT);
  *   - limits: each SPARQL / envelope file at most maxEnvelopeBytes (exactly-at-limit accepted, one
  *     byte over refused); the total over ALL files of the run at most maxInputBytes (16 MiB, human
  *     ruling), refused although every file is under 1 MiB; XML files have no per-file envelope
  *     limit but count toward the total; every refusal happens before anything is written (no run
  *     directory).
  */
class MultiFileInputSuite extends BoundedSuite:
  override def testBound = scala.concurrent.duration.Duration(8, "min")

  private val MiB = 1024 * 1024
  private val settings = TestSupport.settings
  private val Ex = PipelineJob.DblpSparqlExtract
  private val Src = PipelineJob.SourceNormalize

  private def run(l: Layout, out: Path): PipelineResult =
    PipelineFixtures.run(l.seed, out, sources = Some(l.sources))

  private lazy val singleLayout = single()
  private lazy val splitLayout = split(MiB)
  private lazy val singleRun = run(singleLayout, TestSupport.tempDir("mf-out-single"))
  private lazy val splitRun = run(splitLayout, TestSupport.tempDir("mf-out-split"))
  private lazy val reorderedRun = run(splitLayout.reversed, TestSupport.tempDir("mf-out-rev"))

  private def norm(r: PipelineResult, j: PipelineJob): LogicalOutput.Normalization =
    if j.ingestion then LogicalOutput.Normalization(r.ingest.layout.runId.value, Map.empty)
    else
      LogicalOutput.Normalization(
        r.derived.layout.runId.value,
        Map(r.ingest.layout.runId.value -> "<upstream-1>")
      )

  private def keysOf(r: PipelineResult): Vector[(PipelineJob, Dataset)] =
    (r.ingest.datasets ++ r.derived.datasets).map(d => d.job -> d.dataset)

  private def multiset(r: PipelineResult, j: PipelineJob, d: Dataset): Vector[String] =
    val xs = LogicalOutput.multiset(r.datasetDir(j, d), norm(r, j)).fold(e => fail(e), identity)
    if d == Dataset.Reject || d == Dataset.Skipped then sorted(xs.map(stripLocation)) else xs

  private def fileView(r: PipelineResult, j: PipelineJob, d: Dataset) =
    LogicalOutput.fileView(r.datasetDir(j, d), norm(r, j)).fold(e => fail(e), identity)

  /** Prefixed (module) counters of every job, without MAP_TASKS (one map task per file). */
  private def counters(r: PipelineResult): Vector[(String, String, Long)] =
    (r.ingest.jobs ++ r.derived.jobs).flatMap { j =>
      j.counters.toVector
        .filter(_._1.startsWith(Counters.Prefix))
        .flatMap((g, m) => m.toVector.map((n, v) => (g, n, v)))
        .filterNot(_._2 == CounterName.MAP_TASKS.toString)
    }.sorted

  test("several files per role give the same logical output as the single-file run"):
    val a = singleRun
    val b = splitRun
    assertEquals(keysOf(b), keysOf(a))
    keysOf(a).foreach((j, d) =>
      assertEquals(multiset(b, j, d), multiset(a, j, d), s"${j.dirName}/${d.dirName}")
    )
    assertEquals(counters(b), counters(a))
    assertEquals(b.job(Ex).count(CounterName.MAP_TASKS), 5L, "3 works + 2 authorship files")
    assertEquals(b.job(Src).count(CounterName.MAP_TASKS), 6L, "2 files per source")
    assert(b.dataset(Ex, Dataset.Work).records > 0)
    assert(b.dataset(Src, Dataset.SourcePerson).records > 0)

  test("the order of the files does not change any output file"):
    val a = splitRun
    val b = reorderedRun
    assertEquals(keysOf(b), keysOf(a))
    keysOf(a).foreach((j, d) =>
      assertEquals(fileView(b, j, d), fileView(a, j, d), s"${j.dirName}/${d.dirName}")
    )
    assertEquals(counters(b), counters(a))
    val req = (l: Layout) =>
      PipelineRequest(
        settings,
        l.seed,
        Some(l.sources),
        TestSupport.tempDir("mf-unused"),
        RunId.fresh(),
        RunId.fresh(),
        TestSupport.CodeRevision
      )
    val inputs = LocalPipeline.checkInputs(settings, req(splitLayout))
    assertEquals(LocalPipeline.checkInputs(settings, req(splitLayout.reversed)), inputs)
    // canonical order: role order, then relative path
    assertEquals(
      inputs.filter(_.role == "sparql-works").map(_.relPath),
      Vector("works/part-x.json", "works/part-y.json", "works/part-z.json")
    )

  test("a works file of exactly maxEnvelopeBytes is accepted and read"):
    val padded = splitLayout.works.find(_.toString.endsWith("part-y.json")).get
    assertEquals(Files.size(padded), settings.limits.maxEnvelopeBytes.toLong)
    val manifest = Files.readString(splitRun.ingest.layout.manifestFile, UTF_8)
    assert(manifest.contains("works/part-y.json"), manifest)

  test("identical repeats across files are counted, differing ones rejected"):
    val base = splitRun
    val l = splitLayout
    val root = TestSupport.tempDir("multi-dup")
    // copy every split file, then add one works file and one OpenAlex file with repeats
    def copy(ps: Vector[Path]): Vector[Path] = ps.map { p =>
      val t = root.resolve(l.root.relativize(p))
      Files.createDirectories(t.getParent)
      Files.copy(p, t)
    }
    val works = sample(WorksRel)
    val bs = items(works, BindingsPath)
    // the reject native ID is the dblp key (the IRI without https://dblp.org/rec/)
    val conflictKey = bs(1)("publ")("value").str.stripPrefix("https://dblp.org/rec/")
    val changed = ujson.read(ujson.write(bs(1)))
    changed("title")("value") = changed("title")("value").str + " (differing copy)"
    val extraWorks =
      write(
        root,
        "works-extra/a.json",
        ujson.write(withItems(works, BindingsPath, Vector(bs(0), changed)))
      )
    val oa = sample(OpenAlexRel)
    val extraOa = write(
      root,
      "openalex-extra/a.json",
      ujson.write(withItems(oa, OpenAlexPath, Vector(items(oa, OpenAlexPath)(0))))
    )
    val dup = Layout(
      root,
      copy(l.works) :+ extraWorks,
      copy(l.authorships),
      copy(l.openalex) :+ extraOa,
      copy(l.crossref),
      copy(l.orcid)
    )
    val r = run(dup, TestSupport.tempDir("mf-out-dup"))
    val ex = r.job(Ex)
    val bex = base.job(Ex)
    assertEquals(ex.count(CounterName.DUPLICATE), bex.count(CounterName.DUPLICATE) + 1)
    assertEquals(ex.count(CounterName.CONFLICT), bex.count(CounterName.CONFLICT) + 1)
    assertEquals(r.dataset(Ex, Dataset.Work).records, base.dataset(Ex, Dataset.Work).records - 1)
    val rejects = PipelineFixtures
      .lines(r, Ex, Dataset.Reject)
      .map(x => Wire.decode[HadoopReject](x).fold(f => fail(f.mkString), identity))
    val conflicting =
      rejects.filter(_.findings.exists(_.code == FindingCode.DUPLICATE_SOURCE_RECORD))
    assertEquals(conflicting.map(_.nativeId).distinct, Vector(Some(conflictKey)))
    assertEquals(
      conflicting.count(_.inputPath.startsWith("works")),
      2,
      "both differing work bindings are rejected, never silently dropped"
    )
    assertEquals(
      r.job(Src).count(CounterName.DUPLICATE),
      base.job(Src).count(CounterName.DUPLICATE) + 1
    )
    assertEquals(multiset(r, Src, Dataset.SourceWork), multiset(base, Src, Dataset.SourceWork))

  // ------------------------------------------------------------------ limits (nothing written)

  private def sparqlSeed(root: Path, works: Vector[Path], auths: Vector[Path]) =
    DblpSparqlSeed(root, works, auths, "dblp-limit-test", 2026)

  private def refused(seed: DblpSeed, expect: String): Unit =
    val out = TestSupport.tempDir("mf-out-refused").resolve("out")
    val e = intercept[PipelineException](PipelineFixtures.run(seed, out))
    assert(e.getMessage.contains(expect), e.getMessage)
    assert(!Files.exists(out), s"a refused run wrote $out")

  test("combined inputs over 16 MiB are refused although every file is under 1 MiB"):
    val root = TestSupport.tempDir("mf-limit-total")
    val each = 1000000 // < 1 MiB; 17 files = 17,000,000 bytes > 16,777,216
    val works = (0 until 16).toVector.map(i => filler(root, f"works/w$i%02d.json", each))
    val auths = Vector(filler(root, "auth/a.json", each))
    assert(works.forall(Files.size(_) < settings.limits.maxEnvelopeBytes))
    refused(sparqlSeed(root, works, auths), "maxInputBytes 16777216")

  test("inputs totalling exactly 16 MiB with files of exactly 1 MiB are accepted"):
    val root = TestSupport.tempDir("mf-limit-exact")
    val works = (0 until 15).toVector.map(i => filler(root, f"works/w$i%02d.json", MiB))
    val auths = Vector(filler(root, "auth/a.json", MiB))
    val req = PipelineRequest(
      settings,
      sparqlSeed(root, works, auths),
      None,
      root.resolve("out"),
      RunId.fresh(),
      RunId.fresh(),
      TestSupport.CodeRevision
    )
    val in = LocalPipeline.checkInputs(settings, req)
    assertEquals(in.size, 16)
    assertEquals(in.map(_.bytes).sum, 16L * MiB)
    // one more byte (a 1-byte extra file) is refused on the total
    val extra = filler(root, "works/extra.json", 1)
    refused(sparqlSeed(root, works :+ extra, auths), "maxInputBytes 16777216")

  test("one file over 1 MiB is refused (per file, per role)"):
    val root = TestSupport.tempDir("mf-limit-file")
    val ok = filler(root, "works/ok.json", 10)
    val big = filler(root, "auth/big.json", MiB + 1)
    refused(
      sparqlSeed(root, Vector(ok), Vector(filler(root, "auth/small.json", 10), big)),
      "maxEnvelopeBytes"
    )
    val src = SourceSeed(
      root,
      Some(
        SourceRole(
          Vector(filler(root, "oa/a.json", 10), filler(root, "oa/b.json", MiB + 1)),
          "oa-snap"
        )
      ),
      None,
      None
    )
    val out = root.resolve("out")
    val e = intercept[PipelineException](
      PipelineFixtures.run(
        sparqlSeed(root, Vector(ok), Vector(filler(root, "auth/c.json", 10))),
        out,
        sources = Some(src)
      )
    )
    assert(e.getMessage.contains("maxEnvelopeBytes"), e.getMessage)
    assert(!Files.exists(out))

  test("a file named twice, or an empty role, is refused"):
    val root = TestSupport.tempDir("mf-dup-name")
    val w = filler(root, "w.json", 10)
    val a = filler(root, "a.json", 10)
    refused(sparqlSeed(root, Vector(w, w), Vector(a)), "named more than once")
    refused(sparqlSeed(root, Vector(w), Vector(w)), "named more than once")
    refused(sparqlSeed(root, Vector(), Vector(a)), "has no file")

  // ------------------------------------------------------------------ dblp XML route

  test("dblp-xml: no per-file envelope limit, but every XML file counts toward 16 MiB"):
    val root = TestSupport.tempDir("mf-xml-limit")
    val big = filler(root, "x/a.xml", 2 * MiB) // over maxEnvelopeBytes: allowed for XML
    val req = PipelineRequest(
      settings,
      DblpXmlSeed(root, Vector(big), "dblp-xml-limit", 2026, UTF_8, None),
      None,
      root.resolve("out"),
      RunId.fresh(),
      RunId.fresh(),
      TestSupport.CodeRevision
    )
    assertEquals(LocalPipeline.checkInputs(settings, req).map(_.bytes), Vector(2L * MiB))
    val nine = (0 until 2).toVector.map(i => filler(root, s"y/$i.xml", 9 * MiB)) // 18 MiB total
    refused(DblpXmlSeed(root, nine, "dblp-xml-limit", 2026, UTF_8, None), "maxInputBytes")

  test("dblp-xml: several XML files give the same logical output as one file"):
    val recs = xmlRecords(9)
    val (r1, one) = Generated.write("mf-xml-one", "all.xml", xmlDocument(recs))
    val r2 = TestSupport.tempDir("mf-xml-many")
    val many =
      parts(recs, 3).zipWithIndex.map((xs, i) => write(r2, s"xml/p${2 - i}.xml", xmlDocument(xs)))
    val a = PipelineFixtures.run(
      DblpXmlSeed(r1, Vector(one), "dblp-xml-multi", 2026, UTF_8, None),
      TestSupport.tempDir("mf-out-xml1")
    )
    val b = PipelineFixtures.run(
      DblpXmlSeed(r2, many, "dblp-xml-multi", 2026, UTF_8, None),
      TestSupport.tempDir("mf-out-xml3")
    )
    assertEquals(keysOf(b), keysOf(a))
    keysOf(a).foreach((j, d) =>
      assertEquals(multiset(b, j, d), multiset(a, j, d), s"${j.dirName}/${d.dirName}")
    )
    assertEquals(counters(b), counters(a))
    assertEquals(b.dataset(PipelineJob.DblpXmlExtract, Dataset.Work).records, 9L)

  test("dblp-xml: files whose prologs disagree are refused before anything is written"):
    val root = TestSupport.tempDir("mf-xml-prolog")
    val a = write(root, "a.xml", xmlDocument(xmlRecords(1)))
    val b = write(
      root,
      "b.xml",
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE dblp SYSTEM \"other.dtd\">\n<dblp>\n</dblp>\n"
    )
    refused(DblpXmlSeed(root, Vector(a, b), "dblp-xml-prolog", 2026, UTF_8, None), "disagree")
