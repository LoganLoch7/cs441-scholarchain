package scholarchain.entityresolutiontests

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.Comparator

import scala.jdk.CollectionConverters.*

import scholarchain.core.blocking.{CandidateBlock, CandidateBlockMember, CandidateEntityKind}
import scholarchain.core.json.Wire
import scholarchain.core.provenance.RunManifest
import scholarchain.entityresolution.io.DblpRoute
import scholarchain.entityresolution.resolve.{Adjudicator, Resolver, RunOutput, RunOutputs}
import scholarchain.entityresolution.resolve.RunResolution
import scholarchain.entityresolution.review.{BuildReviewQueue, InputChecks, ReviewInputs}
import scholarchain.entityresolutiontests.ErKit.*

// HA14, independent adversarial coverage of the DBLP extraction route of a Hadoop source run
// (SPEC.md section 1): exactly one of `jobs/dblp-sparql-extract` and `jobs/dblp-xml-extract`.
// Angles not covered by the owner's DblpRouteSuite:
//   - an XML-route source run shaped like the real Hadoop XML job (the extra datasets
//     author-mention, reject, skipped; no SPARQL trace anywhere) through ReviewInputs.load, the
//     RunResolution entry point (both kinds, both argument orders) and BuildReviewQueue: the
//     observed defect was the generic "expected exactly two run directories" refusal;
//   - route selection alone: every RunResolution output file except the three route-dependent ones
//     is BYTE-identical, and those three differ only in the job segment of input paths;
//   - export index vs disk disagreements (index names one job, the data sit under the other; a
//     regular file or a dangling symlink named like the other job; an unread dataset of the other
//     job in the index);
//   - export-path spellings that only resemble `jobs/<job>/<dataset>` (trailing slash, `./`, `..`,
//     case, a cross-route pointer), also on the SPARQL route;
//   - job-name spellings that are not routes (case variant, trailing slash in the index job field,
//     unknown dblp-*-extract jobs);
//   - an unindexed dataset directory on disk never completes a route; an indexed one missing on disk
//     is still the existing finding (no fallback);
//   - a blocking run with a route trace is never silently accepted;
//   - consumers (Resolver, signature check) are route-blind apart from finding labels.
// Synthetic records only; every file lives in a temporary directory.
class DblpRouteAdversarialSuite extends munit.FunSuite:
  private val Sparql = DblpRoute.Sparql.job
  private val Xml = DblpRoute.Xml.job
  private val Generic = "expected exactly two run directories"
  private val erRun = "run-e2222222-2222-4222-8222-222222222222"
  private val runCreatedAt = "2026-11-15T10:00:00Z"

  private val ann = "Ann Routetest" -> Vector(orc -> orcidA)
  private val bea = "Bea Routetest" -> noIds
  private val title1 = "Route Test Paper One"
  private val title2 = "Route Test Paper Two"
  private val w1 = dblpWork("conf/et/Rt1", title1, Some("10.5555/rt1"), Vector(ann, bea))
  private val w2 = dblpWork("conf/et/Rt2", title2, None, Vector(bea))
  private val s1 =
    oaWork("W9800000001", title1, Some("10.5555/rt1"), Vector("Ann Routetest" -> noIds, bea))
  private val s2 = oaWork("W9800000002", title2, None, Vector(bea))
  private val p1 = person(orcidA, "Ann", "Routetest", Vector("10.5555/rt1"))

  private val data = Data(
    Vector(w1, w2),
    sourceWorks = Vector(s1, s2),
    persons = Vector(p1),
    candidatePairs = Vector(
      "dblp:conf/et/Rt2" -> "openalex:W9800000002",
      mention("conf/et/Rt2") -> oaAuthor("W9800000002")
    )
  )

  private lazy val in0: ReviewInputs = inputs(data)

  // ------------------------------------------------------------------ run layouts

  private def dblp(job: String): Vector[DatasetFile] = Vector(
    df(job, "work", in0.works.map(_.value)),
    df(job, "dblp-work-metadata", in0.metadata.map(_.value))
  )

  // datasets the Hadoop DBLP jobs also write and the module never reads (export entries with empty
  // directories; their schema labels are irrelevant to the module)
  private def unread(job: String): Vector[DatasetFile] = Vector(
    DatasetFile(job, "author-mention", "author-mention-v1", "", 0),
    DatasetFile(job, "reject", "reject-v1", "", 0),
    DatasetFile(job, "skipped", "skipped-v1", "", 0)
  )

  private lazy val normalize: Vector[DatasetFile] = Vector(
    df("source-normalize", "source-work", in0.sourceWorks.map(_.value)),
    df("source-normalize", "source-person", in0.persons.map(_.value))
  )

  /** A complete source run of `job`, shaped like the real Hadoop DBLP job. */
  private def route(job: String): Vector[DatasetFile] = dblp(job) ++ unread(job) ++ normalize

  private lazy val blockingFiles: Vector[DatasetFile] = Vector(
    df("candidate-signature", "candidate-signature", in0.signatures.map(_.value)),
    df("blocking-level-1", "candidate-block", in0.blocks.map(_.value)),
    df("blocking-level-1", "candidate-block-member", in0.members.map(_.value)),
    df("blocking-level-2", "candidate-block", Vector.empty[CandidateBlock]),
    df("blocking-level-2", "candidate-block-member", Vector.empty[CandidateBlockMember]),
    df("blocking-level-3", "candidate-block", Vector.empty[CandidateBlock]),
    df("blocking-level-3", "candidate-block-member", Vector.empty[CandidateBlockMember]),
    df("exact-identifier", "exact-identifier-group", in0.groups.map(_.value)),
    df("candidate-join", "match-candidate", in0.candidates.map(_.value))
  )

  /** Writes the source run (exactly `source`) and the blocking run; returns (source, blocking). */
  private def write(source: Vector[DatasetFile]): (Path, Path) =
    val root = Files.createTempDirectory("et-route-runs")
    val s = writeRun(root, sourceRunId, Vector.empty, Map.empty, source)
    val b = writeRun(
      root,
      blockingRunId,
      Vector(sourceRunId),
      blockingParams(data.maxBlockSize),
      blockingFiles
    )
    (s, b)

  private def load(dirs: (Path, Path)) = ReviewInputs.load(Vector(dirs._1, dirs._2))

  /** Rewrites the export index of `run` through `f` (JSON level); the index must change. */
  private def editIndex(run: Path)(f: Vector[ujson.Value] => Vector[ujson.Value]): Unit =
    val p = run.resolve("_export").resolve("datasets.json")
    val text = Files.readString(p, UTF_8)
    val j = ujson.read(text)
    j("datasets") = ujson.Arr.from(f(j("datasets").arr.toVector))
    val edited = ujson.write(j, indent = 2)
    val original = ujson.write(ujson.read(text), indent = 2)
    assertNotEquals(edited, original, "precondition: the export index was edited")
    Files.writeString(p, edited, UTF_8)

  private def setField(job: String, ds: String, field: String, value: String)(
      es: Vector[ujson.Value]
  ): Vector[ujson.Value] =
    es.map { e =>
      if e("job").str == job && e("dataset").str == ds then e(field) = ujson.Str(value)
      e
    }

  private def deleteTree(root: Path): Unit =
    val walk = Files.walk(root)
    try walk.sorted(Comparator.reverseOrder[Path]()).iterator().asScala.foreach(Files.delete)
    finally walk.close()

  /** The findings of a refusal; never the generic classification refusal. */
  private def rejected(e: Either[Vector[String], ?], why: String): Vector[String] = e match
    case Left(es) =>
      assert(!es.exists(_.contains(Generic)), s"$why: generic classification refusal: $es")
      es
    case Right(_) => fail(s"$why: accepted")

  private def has(es: Vector[String], text: String, why: String): Unit =
    assert(es.exists(_.contains(text)), s"$why: no finding containing '$text': $es")

  private def utf8(b: Array[Byte]): String = new String(b, UTF_8)

  private lazy val confW: Path = policyFile("er-resolution-v1.p0r12.work.conf")
  private lazy val confR: Path = policyFile("er-resolution-v1.p0r12.researcher.conf")

  private def runArgs(kind: String, out: Path, dirs: Vector[Path]): Vector[String] =
    Vector(
      "--kind",
      kind,
      "--config",
      (if kind == "WORK" then confW else confR).toString,
      "--out",
      out.toString,
      "--code-revision",
      codeRevision,
      "--run-id",
      erRun,
      "--created-at",
      runCreatedAt,
      "--tree-state",
      "clean"
    ) ++ dirs.map(_.toString)

  /** RunResolution in memory (no output written), with the default adjudicator. */
  private def resolveInMemory(kind: String, dirs: (Path, Path)): RunOutput =
    val out = Files.createTempDirectory("et-route-unused").resolve("never-written")
    val a = right(RunResolution.parseArgs(runArgs(kind, out, Vector(dirs._1, dirs._2))))
    val r = right(RunResolution.resolve(a, Adjudicator.Unavailable, Vector.empty))
    assert(!Files.exists(out), "resolve wrote its output directory")
    r

  // ------------------------------------------------------------------ the observed defect

  test("an XML-route source run like the real XML job is the source run (load, both orders)") {
    val dirs = write(route(Xml))
    assert(!Files.exists(dirs._1.resolve(s"jobs/$Sparql")), "precondition: no SPARQL trace")
    Vector(Vector(dirs._1, dirs._2), Vector(dirs._2, dirs._1)).foreach { order =>
      val in = ReviewInputs.load(order) match
        case Right(v) => v
        case Left(es) => fail(s"XML-route run refused (order ${order.map(_.getFileName)}): $es")
      assertEquals(in.dblpRoute, DblpRoute.Xml)
      assertEquals(in.sourceRun.runId, sourceRunId)
      assertEquals(in.blockingRun.runId, blockingRunId)
      // DBLP files only from the XML job; none of its unread datasets were read
      val dblpFiles = in.files.filter(_.path.startsWith("jobs/dblp-"))
      assertEquals(
        dblpFiles.map(_.path.split('/').take(3).mkString("/")).distinct.sorted,
        Vector(s"jobs/$Xml/dblp-work-metadata", s"jobs/$Xml/work")
      )
      assertEquals(in.works.map(_.value), in0.works.map(_.value))
      assertEquals(in.metadata.map(_.value), in0.metadata.map(_.value))
    }
  }

  test("RunResolution (both kinds, both orders) and BuildReviewQueue accept the XML-route run") {
    val dirs = write(route(Xml))
    for
      kind <- Vector("RESEARCHER", "WORK")
      order <- Vector(Vector(dirs._1, dirs._2), Vector(dirs._2, dirs._1))
    do
      val out = Files.createTempDirectory("et-route-out").resolve("out")
      RunResolution.run(runArgs(kind, out, order)) match
        case Left(es) => fail(s"$kind refused the XML-route run: $es")
        case Right(_) => ()
      assert(Files.isDirectory(out), s"$kind: no output directory")
      assert(Files.isRegularFile(out.resolve(RunOutputs.ReportFile)), s"$kind: no run report")
      val report = Files.readString(out.resolve(RunOutputs.ReportFile), UTF_8)
      assert(report.contains(s"jobs/$Xml/work/"), s"$kind: report does not name the XML job")
      assert(!report.contains(Sparql), s"$kind: report names the SPARQL job")
    val q = Files.createTempDirectory("et-route-queue").resolve("q")
    BuildReviewQueue.run(Vector(dirs._1.toString, dirs._2.toString, q.toString)) match
      case Left(e)  => fail(s"BuildReviewQueue refused the XML-route run: $e")
      case Right(_) => assert(Files.isDirectory(q))
  }

  // ------------------------------------------------------------------ route selection alone

  Vector("RESEARCHER", "WORK").foreach { kind =>
    test(s"$kind: route selection alone changes no output byte outside the input-path data") {
      val sp = resolveInMemory(kind, write(route(Sparql)))
      val xm = resolveInMemory(kind, write(route(Xml)))
      assertEquals(xm.files.map(_._1), sp.files.map(_._1))
      val spm = sp.files.toMap
      val queue = RunOutputs.part("operational-review-queue")
      val dependent = Set(RunOutputs.ManifestFile, RunOutputs.ReportFile, queue)
      // every decision, cluster, ID, link, registry, violation and LLM file: byte-identical
      xm.files.filterNot((n, _) => dependent(n)).foreach { (n, b) =>
        assert(java.util.Arrays.equals(b, spm(n)), s"$kind $n differs between the routes")
      }
      assert(sp.report.decisions.nonEmpty, s"precondition: $kind decided pairs")
      // the operational queue: only the job segment of evidence paths
      val xq = utf8(xm.files.toMap.apply(queue))
      assertEquals(xq.replace(Xml, Sparql), utf8(spm(queue)), s"$kind queue")
      assert(!xq.contains(Sparql), s"$kind XML queue names the SPARQL job")
      // the run manifest: only er.inputSetDigest (computed over the input file paths)
      def manifest(o: RunOutput) =
        val text = utf8(o.files.toMap.apply(RunOutputs.ManifestFile)).trim
        val m = right(Wire.decode[RunManifest](text))
        m.copy(parameters = m.parameters - "er.inputSetDigest")
      assertEquals(manifest(xm), manifest(sp), s"$kind manifest")
      // the report: input file paths name the chosen job; every count and digest is the same
      val (xr, sr) = (xm.report, sp.report)
      val renamed = xr.inputFiles.map(f => f.copy(path = f.path.replace(Xml, Sparql)))
      assertEquals(renamed, sr.inputFiles)
      assert(xr.inputFiles.exists(_.path.startsWith(s"jobs/$Xml/work/")), xr.inputFiles.toString)
      assert(!xr.inputFiles.exists(_.path.contains(Sparql)), xr.inputFiles.toString)
      assertEquals(xr.inputRunIds, sr.inputRunIds)
      assertEquals(xr.candidates, sr.candidates)
      assertEquals(xr.decisions, sr.decisions)
      assertEquals(xr.reasonCodes, sr.reasonCodes)
      assertEquals(xr.llm, sr.llm)
      assertEquals(xr.clusters, sr.clusters)
      assertEquals(xr.reviewQueue, sr.reviewQueue)
      assertEquals(xr.kindPolicyDigest, sr.kindPolicyDigest)
      def shape(r: RunOutput) = r.report.outputs.map(o => (o.name, o.records))
      assertEquals(shape(xm), shape(sp))
      xr.outputs.zip(sr.outputs).foreach { (x, s) =>
        if !Set(RunOutputs.ManifestFile, queue)(x.name) then
          assertEquals(x.sha256, s.sha256, s"$kind output digest ${x.name}")
      }
    }
  }

  // ------------------------------------------------------------------ index vs disk

  test("index and disk disagree: the data of one job indexed under the other job is rejected") {
    // the index names the SPARQL job, but every path and directory is the XML job's
    val dirs = write(route(Xml))
    editIndex(dirs._1)(_.map { e =>
      if e("job").str == Xml then e("job") = ujson.Str(Sparql)
      e
    })
    val es = rejected(load(dirs), "SPARQL in the index, XML on disk")
    has(es, "more than one DBLP extraction route", "index/disk disagreement")
    has(es, sourceRunId.value, "the finding names the source run")
  }

  test("a regular FILE named like the other job is a trace of it (rejected, no preference)") {
    Vector(Xml -> Sparql, Sparql -> Xml).foreach { (chosen, other) =>
      val dirs = write(route(chosen))
      Files.writeString(dirs._1.resolve(s"jobs/$other"), "", UTF_8)
      val es = rejected(load(dirs), s"$chosen run with a file jobs/$other")
      has(es, "more than one DBLP extraction route", s"file jobs/$other")
    }
  }

  test("a dangling symlink named like the other job is a trace of it (rejected)") {
    val dirs = write(route(Xml))
    val link = dirs._1.resolve(s"jobs/$Sparql")
    val created =
      try
        Files.createSymbolicLink(link, dirs._1.resolve("jobs/no-such-target"))
        true
      catch case _: UnsupportedOperationException | _: java.io.IOException => false
    assume(created, "the file system does not support symbolic links")
    val es = rejected(load(dirs), "dangling symlink")
    has(es, "more than one DBLP extraction route", "dangling symlink")
  }

  test("an unread dataset of the other job in the index is a trace of it (rejected)") {
    val dirs = write(route(Xml) ++ Vector(DatasetFile(Sparql, "skipped", "skipped-v1", "", 0)))
    val es = rejected(load(dirs), "XML run with a SPARQL skipped dataset")
    has(es, "more than one DBLP extraction route", "unread SPARQL dataset")
  }

  test("an unindexed dataset directory never completes a route; a missing indexed one is found") {
    // metadata is on disk under the XML job but not in the index: incomplete (the index governs)
    val a = write(route(Xml))
    val md = "dblp-work-metadata"
    editIndex(a._1)(_.filterNot(e => e("job").str == Xml && e("dataset").str == md))
    assert(Files.isDirectory(a._1.resolve(s"jobs/$Xml/$md")), "precondition")
    val ea = rejected(load(a), "unindexed metadata")
    has(ea, s"DBLP route $Xml is incomplete: $Xml/$md is not in the export index", "unindexed")
    // the indexed work directory is missing on disk: the existing finding, no other route consulted
    val b = write(route(Xml))
    deleteTree(b._1.resolve(s"jobs/$Xml/work"))
    val eb = rejected(load(b), "missing work directory")
    assert(
      eb.exists(e => e.contains(s"jobs/$Xml/work") && e.contains("dataset directory missing")),
      eb.toString
    )
    assert(!eb.exists(_.contains(Sparql)), eb.toString)
  }

  // ------------------------------------------------------------------ export-path spellings

  test("export paths that only resemble jobs/<job>/<dataset> are rejected (both routes)") {
    val variants = Vector(
      s"jobs/$Xml/work/",
      s"./jobs/$Xml/work",
      s"jobs/$Xml/../$Xml/work",
      s"jobs/${Xml.toUpperCase}/work",
      s"jobs/$Sparql/work", // a cross-route pointer (no SPARQL directory exists)
      s"/jobs/$Xml/work"
    )
    variants.foreach { p =>
      val dirs = write(route(Xml))
      editIndex(dirs._1)(setField(Xml, "work", "path", p))
      val es = rejected(load(dirs), s"path '$p'")
      has(es, s"$Xml/work has export path '$p', expected 'jobs/$Xml/work'", s"path '$p'")
    }
    val m = write(route(Xml))
    val mp = s"jobs/$Xml/dblp-work-metadata/"
    editIndex(m._1)(setField(Xml, "dblp-work-metadata", "path", mp))
    has(rejected(load(m), "metadata path"), s"$Xml/dblp-work-metadata has export path '$mp'", "m")
    // the exact-path check applies to the SPARQL route as well
    val s = write(route(Sparql))
    val sp = s"jobs/$Sparql/work/"
    editIndex(s._1)(setField(Sparql, "work", "path", sp))
    has(rejected(load(s), "SPARQL path"), s"$Sparql/work has export path '$sp'", "SPARQL")
  }

  // ------------------------------------------------------------------ job-name spellings

  test("a case variant of a job name is not a route") {
    val upper = Xml.toUpperCase
    val dirs = write(dblp(upper) ++ normalize)
    val es = rejected(load(dirs), "upper-case job only")
    // case-sensitive file system: no route at all; case-insensitive: the XML job directory is seen
    // on disk but nothing is indexed under its exact name (incomplete). Never accepted.
    assert(
      es.exists(_.contains("no supported DBLP extraction route")) ||
        es.exists(_.contains(s"DBLP route $Xml is incomplete")),
      es.toString
    )
  }

  test("a trailing slash in the index job field does not name the route (incomplete)") {
    val dirs = write(route(Xml))
    editIndex(dirs._1)(_.map { e =>
      if e("job").str == Xml then e("job") = ujson.Str(s"$Xml/")
      e
    })
    val es = rejected(load(dirs), "job 'dblp-xml-extract/'")
    has(es, s"DBLP route $Xml is incomplete: $Xml/work is not in the export index", "job slash")
  }

  test("an unknown dblp-*-extract job is never a route and is never read") {
    val unknown = "dblp-json-extract"
    // alone: no supported route
    val alone = write(dblp(unknown) ++ normalize)
    has(rejected(load(alone), "unknown job only"), "no supported DBLP extraction route", "alone")
    // next to a complete XML route: whatever the decision, nothing is read from the unknown job
    // and nothing is mixed (SPEC section 1 does not say whether such a job must be refused)
    val beside = write(route(Xml) ++ dblp(unknown))
    load(beside) match
      case Right(in) =>
        assertEquals(in.dblpRoute, DblpRoute.Xml)
        assert(!in.files.exists(_.path.contains(unknown)), in.files.toString)
      case Left(es) =>
        assert(!es.exists(_.contains(Generic)), es.toString)
        assert(es.exists(_.contains("DBLP")), es.toString)
  }

  // ------------------------------------------------------------------ the blocking run

  test("a blocking run that shows a DBLP route trace is never silently accepted") {
    Vector(Xml, Sparql).foreach { job =>
      val dirs = write(route(Xml))
      Files.createDirectories(dirs._2.resolve(s"jobs/$job"))
      load(dirs) match
        case Right(_) => fail(s"accepted a blocking run with jobs/$job")
        case Left(es) => assert(es.exists(_.contains(blockingRunId.value)), es.toString)
    }
  }

  // ------------------------------------------------------------------ consumers

  test("consumers are route-blind: same decisions; finding labels name the chosen job") {
    val sp = in0
    val xm = in0.copy(dblpRoute = DblpRoute.Xml)
    Vector(CandidateEntityKind.RESEARCHER, CandidateEntityKind.WORK).foreach { kind =>
      val c = ctx(kind)
      val ds = Resolver.decide(right(verifyInputs(sp)), c).map(d => (d.decision, d.path))
      val dx = Resolver.decide(right(verifyInputs(xm)), c).map(d => (d.decision, d.path))
      assert(ds.nonEmpty, s"precondition: $kind decisions")
      assertEquals(dx, ds, kind.toString)
    }
    // a duplicate work: the SPARQL label is unchanged, the XML label names the XML job
    def dup(in: ReviewInputs) = in.copy(works = in.works :+ in.works.head)
    val fs = InputChecks.signaturesMatchSources(dup(sp))
    val fx = InputChecks.signaturesMatchSources(dup(xm))
    assert(fs.exists(_.startsWith(s"$Sparql/work: duplicate key workId")), fs.toString)
    assert(fx.exists(_.startsWith(s"$Xml/work: duplicate key workId")), fx.toString)
    assert(!fx.exists(_.contains(Sparql)), fx.toString)
  }
