package scholarchain.entityresolution.resolve

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import scholarchain.core.id.Hashing
import scholarchain.core.json.Wire
import scholarchain.core.provenance.RunManifest
import scholarchain.entityresolution.io.{DblpRoute, RunInputs}
import scholarchain.entityresolution.review.*
import scholarchain.entityresolution.review.ReviewFixtures.*

// HA14: a source run carries exactly ONE supported DBLP extraction route, `dblp-sparql-extract`
// (Phase 4 SPARQL route) or `dblp-xml-extract` (Hadoop native-XML route). Both routes are read by
// the real readers and the RunResolution entry point; neither, both and incomplete routes are
// rejected with findings; identical records under either job name give identical loaded records
// and identical resolution results, apart from the route-dependent path data.
class DblpRouteSuite extends munit.FunSuite:
  private val Sparql = DblpRoute.Sparql.job
  private val Xml = DblpRoute.Xml.job
  private val sha = "0123456789abcdef0123456789abcdef01234567"
  private val at = "2026-11-08T12:00:00Z"
  private val Generic = "expected exactly two run directories"
  private val Norm = "source-normalize"

  private def dblp(job: String): Vector[DatasetFile] =
    Vector(df(job, "work", works), df(job, "dblp-work-metadata", metadata))

  private val normalize: Vector[DatasetFile] =
    Vector(df(Norm, "source-work", sourceWorks), df(Norm, "source-person", persons))

  private def tmp(prefix: String): Path = Files.createTempDirectory(prefix)

  // a source run with exactly `files`, and the fixture blocking run (whose parent is the source
  // run); returns (source, blocking)
  private def runsWith(files: Vector[DatasetFile]): (Path, Path) =
    val b = writeRuns(tmp("er-route"))(1)
    val s = writeRun(tmp("er-route-src"), sourceRunId, Vector.empty, Map.empty, files)
    (s, b)

  private def load(files: Vector[DatasetFile]): Either[Vector[String], ReviewInputs] =
    val (s, b) = runsWith(files)
    ReviewInputs.load(Vector(s, b))

  private def lefts(e: Either[Vector[String], ?]): Vector[String] = e match
    case Left(es) => es
    case Right(_) => fail("expected a rejection")

  private def swap(fs: Vector[DatasetFile], f: DatasetFile): Vector[DatasetFile] =
    fs.map(x => if x.dataset == f.dataset then f else x)

  // ------------------------------------------------------------------ acceptance, equivalence

  test("both routes are accepted by ReviewInputs.load and record their route") {
    val sp = right(load(dblp(Sparql) ++ normalize))
    val xm = right(load(dblp(Xml) ++ normalize))
    assertEquals(sp.dblpRoute, DblpRoute.Sparql)
    assertEquals(xm.dblpRoute, DblpRoute.Xml)
    // the XML route reads its DBLP files from its own job only
    val xp = xm.files.map(_.path)
    assert(xp.exists(_.startsWith(s"jobs/$Xml/work/")), xp.toString)
    assert(xp.exists(_.startsWith(s"jobs/$Xml/dblp-work-metadata/")), xp.toString)
    assert(!xp.exists(_.contains(Sparql)), xp.toString)
    assert(!sp.files.exists(_.path.contains(Xml)), sp.files.toString)
  }

  test("identical records under either job name load to identical records") {
    val sp = right(load(dblp(Sparql) ++ normalize))
    val xm = right(load(dblp(Xml) ++ normalize))
    assertEquals(xm.works.map(_.value), sp.works.map(_.value))
    assertEquals(xm.metadata.map(_.value), sp.metadata.map(_.value))
    assertEquals(xm.sourceWorks, sp.sourceWorks)
    assertEquals(xm.persons, sp.persons)
    assertEquals(xm.signatures, sp.signatures)
    assertEquals(xm.blocks, sp.blocks)
    assertEquals(xm.members, sp.members)
    assertEquals(xm.groups, sp.groups)
    assertEquals(xm.candidates, sp.candidates)
    assertEquals(xm.coauthorContextMaxTeamSize, sp.coauthorContextMaxTeamSize)
    // origins differ only in the route-dependent path (same bytes, digests and lines)
    def origins(in: ReviewInputs) = in.works.map(_.origin) ++ in.metadata.map(_.origin)
    val xo = origins(xm).map(o => o.copy(path = o.path.replace(Xml, Sparql)))
    assertEquals(xo, origins(sp))
    val xf = xm.files.map(f => f.copy(path = f.path.replace(Xml, Sparql)))
    assertEquals(xf, sp.files)
  }

  test("the review-queue builder gives the same queue on either route (path data aside)") {
    val sp = right(load(dblp(Sparql) ++ normalize).flatMap(QueueBuilder.build))
    val xm = right(load(dblp(Xml) ++ normalize).flatMap(QueueBuilder.build))
    assertEquals(sp.manifest.verifiedBlocks, xm.manifest.verifiedBlocks)
    val digests = Map(xm.manifest.inputSetDigest -> sp.manifest.inputSetDigest)
    def bytes(o: QueueOutput) = o.files.map((n, b) => n -> b.toVector)
    assertSameFiles(bytes(sp), bytes(xm), digests)
  }

  // ------------------------------------------------------------------ rejection

  test("both routes present (export index) is rejected; no route is preferred") {
    val es = lefts(load(dblp(Sparql) ++ dblp(Xml) ++ normalize))
    assert(es.exists(_.contains("more than one DBLP extraction route")), es.toString)
    assert(es.exists(e => e.contains(Sparql) && e.contains(Xml)), es.toString)
    assert(!es.exists(_.contains(Generic)), es.toString)
  }

  test("a second route present only on disk (jobs/<job>) is rejected too") {
    val (s, b) = runsWith(dblp(Xml) ++ normalize)
    Files.createDirectories(s.resolve(s"jobs/$Sparql"))
    val es = lefts(ReviewInputs.load(Vector(s, b)))
    assert(es.exists(_.contains("more than one DBLP extraction route")), es.toString)
  }

  test("neither route present is rejected") {
    val es = lefts(load(normalize))
    assert(es.exists(_.contains("no supported DBLP extraction route")), es.toString)
    assert(es.exists(e => e.contains(Sparql) && e.contains(Xml)), es.toString)
  }

  test("an incomplete chosen route is rejected; there is no fallback to the other route") {
    val cases = Vector(Sparql, Xml).flatMap(j => Vector(j -> "work", j -> "dblp-work-metadata"))
    cases.foreach { (job, missing) =>
      val es = lefts(load(dblp(job).filterNot(_.dataset == missing) ++ normalize))
      val want = s"DBLP route $job is incomplete: $job/$missing is not in the export index"
      assert(es.exists(_.contains(want)), s"$job without $missing: $es")
    }
    // mixing: XML work with SPARQL metadata is two routes, never a combined read
    val mixed = Vector(df(Xml, "work", works), df(Sparql, "dblp-work-metadata", metadata))
    val es = lefts(load(mixed ++ normalize))
    assert(es.exists(_.contains("more than one DBLP extraction route")), es.toString)
  }

  test("a route dataset whose export path points elsewhere is rejected") {
    val (s, b) = runsWith(dblp(Xml) ++ normalize)
    val idx = s.resolve("_export/datasets.json")
    val text = new String(Files.readAllBytes(idx), UTF_8)
    val moved = text.replace(s"\"jobs/$Xml/work\"", "\"jobs/elsewhere/work\"")
    assertNotEquals(moved, text)
    Files.write(idx, moved.getBytes(UTF_8))
    val es = lefts(ReviewInputs.load(Vector(s, b)))
    assert(es.exists(_.contains(s"$Xml/work has export path 'jobs/elsewhere/work'")), es.toString)
  }

  test("a source run of either route without its source-normalize datasets is rejected") {
    Vector(Sparql, Xml).foreach { job =>
      val es = lefts(load(dblp(job) ++ normalize.filterNot(_.dataset == "source-person")))
      val want = "source-normalize/source-person is not in the export index"
      assert(es.exists(_.contains(want)), es.toString)
    }
  }

  test("the existing checks apply to the chosen route: schema, count, _SUCCESS, duplicates") {
    // wrong schema version in the export index of the XML route
    val work = df(Xml, "work", works)
    val badSchema = swap(dblp(Xml), work.copy(schema = "work-v0"))
    val e1 = lefts(load(badSchema ++ normalize))
    assert(e1.exists(_.contains(s"$Xml/work: export schema work-v0")), e1.toString)
    // record count differs from the export index
    val badCount = swap(dblp(Xml), work.copy(records = work.records + 1))
    val e2 = lefts(load(badCount ++ normalize))
    assert(e2.exists(_.contains(s"$Xml/work: read ")), e2.toString)
    // no _SUCCESS marker for the XML job
    val (s, b) = runsWith(dblp(Xml) ++ normalize)
    Files.delete(s.resolve(s"jobs/$Xml/_SUCCESS"))
    val e3 = lefts(ReviewInputs.load(Vector(s, b)))
    assert(e3.exists(_.contains(s"$Xml/work: job has no _SUCCESS marker")), e3.toString)
    // a duplicate metadata row is named with the chosen route's job
    val dup = swap(dblp(Xml), df(Xml, "dblp-work-metadata", metadata :+ metadata.head))
    val e4 = lefts(load(dup ++ normalize))
    assert(e4.exists(_.startsWith(s"$Xml/dblp-work-metadata: duplicate key workId")), e4.toString)
  }

  // ------------------------------------------------------------------ RunResolution entry point

  private def policyFile(name: String): Path =
    Vector(Paths.get("modules/entity-resolution/policy", name), Paths.get("policy", name))
      .find(Files.isRegularFile(_))
      .getOrElse(fail(s"policy file $name not found"))

  private def args(kind: String, conf: String, out: Path, run: String, dirs: (Path, Path)) =
    Vector(
      "--kind",
      kind,
      "--config",
      policyFile(conf).toString,
      "--out",
      out.toString,
      "--code-revision",
      sha,
      "--run-id",
      run,
      "--created-at",
      at,
      "--tree-state",
      "clean",
      dirs._1.toString,
      dirs._2.toString
    )

  private def files(dir: Path): Vector[(String, Vector[Byte])] =
    val s = Files.walk(dir)
    try
      s.iterator()
        .asScala
        .filter(Files.isRegularFile(_))
        .toVector
        .map(p => dir.relativize(p).toString -> Files.readAllBytes(p).toVector)
        .sortBy(_._1)
    finally s.close()

  private def inputDigest(out: Path): String =
    val text = new String(Files.readAllBytes(out.resolve("_manifest/run-manifest.json")), UTF_8)
    right(Wire.decode[RunManifest](text.split("\n").head)).parameters("er.inputSetDigest")

  private def utf8(b: Vector[Byte]): String = new String(b.toArray, UTF_8)
  private def hex(b: Vector[Byte]): String = Hashing.sha256Hex(b.toArray).stripPrefix("sha256:")

  // Equal file sets whose bytes are equal after replacing the route-dependent path data: the job
  // name, the given input digests and (to a fixpoint) the SHA-256 of files that are themselves
  // equal after the replacement.
  private def assertSameFiles(
      sp: Vector[(String, Vector[Byte])],
      xm: Vector[(String, Vector[Byte])],
      digests: Map[String, String]
  ): Unit =
    assertEquals(xm.map(_._1), sp.map(_._1))
    val spMap = sp.toMap
    var repl = digests + (Xml -> Sparql)
    def norm(b: Vector[Byte]) = repl.foldLeft(utf8(b))((t, kv) => t.replace(kv._1, kv._2))
    def same(n: String, b: Vector[Byte]) = norm(b) == utf8(spMap(n))
    var changed = true
    while changed do
      changed = false
      xm.foreach { (n, b) =>
        val h = hex(b)
        if !repl.contains(h) && same(n, b) && hex(spMap(n)) != h then
          repl = repl + (h -> hex(spMap(n)))
          changed = true
      }
    assertEquals(xm.filterNot((n, b) => same(n, b)).map(_._1), Vector.empty[String])

  private val researcherRun = "run-66666666-6666-4666-8666-666666666666"
  private val workRun = "run-77777777-7777-4777-8777-777777777777"

  Vector(
    ("RESEARCHER", "er-resolution-v1.p0r12.researcher.conf", researcherRun),
    ("WORK", "er-resolution-v1.p0r12.work.conf", workRun)
  ).foreach { (kind, conf, run) =>
    test(s"RunResolution ($kind) accepts both routes with identical results (path data aside)") {
      val outS = tmp("er-route-out").resolve("sparql")
      val outX = tmp("er-route-out").resolve("xml")
      right(RunResolution.run(args(kind, conf, outS, run, runsWith(dblp(Sparql) ++ normalize))))
      right(RunResolution.run(args(kind, conf, outX, run, runsWith(dblp(Xml) ++ normalize))))
      val sp = files(outS)
      val xm = files(outX)
      assert(sp.exists(_._1.startsWith("match-decision/")), sp.map(_._1).toString)
      // the XML run names only its own route
      xm.foreach((n, b) => assert(!utf8(b).contains(Sparql), n))
      // decisions, clusters, IDs and registry lines are identical; manifest and report differ
      // only in the route-dependent path data
      assertSameFiles(sp, xm, Map(inputDigest(outX) -> inputDigest(outS)))
    }
  }

  test("RunResolution rejects both-present and neither-present source runs; no output") {
    val conf = "er-resolution-v1.p0r12.researcher.conf"
    val run = "run-88888888-8888-4888-8888-888888888888"
    Vector(dblp(Sparql) ++ dblp(Xml) ++ normalize, normalize).foreach { fs =>
      val out = tmp("er-route-out").resolve("rejected")
      val es = lefts(RunResolution.run(args("RESEARCHER", conf, out, run, runsWith(fs))))
      assert(es.exists(_.contains("DBLP extraction route")), es.toString)
      assert(!es.exists(_.contains(Generic)), es.toString)
      assert(!Files.exists(out), s"$out was created")
    }
  }

  test("DblpRoute classifies opened source runs of either route") {
    Vector(Sparql, Xml).foreach { job =>
      val (s, _) = runsWith(dblp(job) ++ normalize)
      val r = right(RunInputs.open(s))
      assertEquals(DblpRoute.present(r).map(_.job), Vector(job))
      assertEquals(DblpRoute.of(r).map(_.job), Right(job))
      val want = Vector(job -> "work", job -> "dblp-work-metadata") ++
        Vector(Norm -> "source-work", Norm -> "source-person")
      assertEquals(ReviewInputs.sourceJobs(DblpRoute.of(r).toOption.get), want)
    }
  }
