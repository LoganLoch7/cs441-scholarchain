package scholarchain.spark.independent

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, LinkOption, Path}

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration

import scholarchain.core.json.Wire
import scholarchain.core.provenance.RunManifest
import scholarchain.spark.RunCollaborationAnalysis
import scholarchain.spark.io.{DblpRoute, InputKind, InputPaths}
import scholarchain.spark.jobs.InputDefect

import Fixtures.{FResearcher, FWork, scId}

/** HA14, independent adversarial coverage of the ingest run's DBLP extraction route in the Spark
  * entry point (`RunCollaborationAnalysis.resolveDblpRoute` on a real local file system, and the
  * public `RunCollaborationAnalysis.run`). Angles not covered by spark-engineer's DblpRouteSuite
  * (which uses a pure lookup and the E2EInputs fixture):
  *   - on-disk shapes on a REAL file system: a regular file or a symlink named like the other job,
  *     a dataset that is a file, case variants, unknown `dblp-*-extract` jobs, a trailing slash on
  *     `--ingest-run`, the extra datasets the Hadoop XML job writes;
  *   - a rejected route writes nothing: `--out` not created, an existing EMPTY `--out` stays empty,
  *     no run-scoped checkpoint directory is left, the input runs are unchanged; and the route is
  *     decided BEFORE any input dataset is listed (a missing candidate dataset does not mask it);
  *   - the same records under either job name (this suite's own Fixtures, with junk in the XML
  *     job's unread datasets) give the same exit code, export-manifest logical digests, run summary
  *     and input checksums; the recorded DBLP input URIs name the chosen job only.
  * SYNTHETIC fixtures only; every file lives in this suite's temporary directory.
  */
class DblpRouteIndependentSuite extends IndependentSparkSuite:
  private val SparqlJob = "jobs/dblp-sparql-extract"
  private val XmlJob = "jobs/dblp-xml-extract"
  private val RunIdArg = Fixtures.runId(1414001L)

  private def r(n: Int): Option[String] = Some(scId(n))

  private val fx = Fixtures.Fixture(
    works = Vector(
      FWork("dblp:conf/te/RouteA", Some(2020), Vector(r(1), r(2), r(3))),
      FWork("dblp:conf/te/RouteB", Some(2021), Vector(r(2), r(3), None)),
      FWork("dblp:conf/te/RouteC", Some(2021), Vector(r(1), r(4)))
    ),
    researchers = (1 to 4).toVector.map(i => FResearcher(scId(i))),
    hadoopCap = 10,
    runSeed = 1414
  )

  private val params = Fixtures.Params(
    windows = Vector(
      Oracle.Window("all known years", 2020, 2021),
      Oracle.Window("y2021", 2021, 2021)
    ),
    cap = 10
  )

  // ---- file helpers (test-owned temporary trees only) ----

  private def regularFiles(dir: Path): Vector[Path] =
    val s = Files.walk(dir)
    try s.iterator().asScala.filter(Files.isRegularFile(_)).toVector.sorted
    finally s.close()

  private def copyTree(from: Path, to: Path): Unit =
    regularFiles(from).foreach { f =>
      val target = to.resolve(from.relativize(f).toString)
      Files.createDirectories(target.getParent)
      Files.copy(f, target)
    }

  private def deleteTree(dir: Path): Unit = IndependentSparkSuite.deleteTree(dir)

  /** (relative path, size, mtime) of every entry below `root` (links not followed). */
  private def listing(root: Path): Vector[(String, Long, Long)] =
    val walk = Files.walk(root)
    try
      walk.iterator().asScala.toVector.sorted.map { p =>
        val regular = Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
        (
          root.relativize(p).toString,
          if regular then Files.size(p) else -1L,
          Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toMillis
        )
      }
    finally walk.close()

  private var counter = 0

  /** A fresh fixture layout under the suite's temporary directory, then `mutate(ingestDir)`. */
  private def layout(mutate: Path => Unit = _ => ()): Fixtures.Layout =
    counter += 1
    val l = Fixtures.write(tmpRoot.resolve(s"route-$counter").resolve("inputs"), fx)
    mutate(l.ingest)
    l

  /** The identical DBLP files under the XML job name (the SPARQL job directory removed). */
  private def toXml(ingest: Path): Unit =
    copyTree(ingest.resolve(SparqlJob), ingest.resolve(XmlJob))
    deleteTree(ingest.resolve(SparqlJob))

  /** The datasets the Hadoop XML job also writes, with content no input codec accepts. */
  private def junkUnread(ingest: Path, job: String): Unit =
    Vector("author-mention", "reject", "skipped").foreach { d =>
      Fixtures.writeText(ingest.resolve(s"$job/$d/part-00000"), "this is not a JSON record\n")
    }

  private def resolve(ingest: String): Either[String, InputPaths] =
    val p = InputPaths(ingest, "/te/derive", "/te/er-researcher", "/te/er-work")
    try Right(RunCollaborationAnalysis.resolveDblpRoute(p, new Configuration()))
    catch case e: InputDefect => Left(e.getMessage)

  private def resolve(ingest: Path): Either[String, InputPaths] = resolve(ingest.toString)

  private def defect(ingest: Path, why: String): String =
    resolve(ingest).fold(identity, p => fail(s"$why: accepted ${p.dblpRoute}"))

  private def caseSensitive(dir: Path): Boolean =
    val probe = dir.resolve("te-Case-Probe")
    Files.createDirectories(probe)
    try !Files.exists(dir.resolve("te-case-probe"))
    finally Files.delete(probe)

  // ---- route decision on a real file system ----

  test("both supported routes resolve; every DBLP dataset path is under the chosen job") {
    val s = layout().ingest
    val x = layout(toXml).ingest
    val xe = layout { i => toXml(i); junkUnread(i, XmlJob) }.ingest
    val cases = Vector(
      (s, DblpRoute.Sparql, SparqlJob),
      (x, DblpRoute.Xml, XmlJob),
      (xe, DblpRoute.Xml, XmlJob)
    )
    cases.foreach { (ingest, route, job) =>
      val p = resolve(ingest).fold(e => fail(s"$ingest: $e"), identity)
      assertEquals(p.dblpRoute, Some(route))
      assertEquals(p.dataset(InputKind.Work), s"$ingest/$job/work")
      assertEquals(p.dataset(InputKind.Metadata), s"$ingest/$job/dblp-work-metadata")
      // every other dataset is untouched by the route
      assertEquals(
        p.dataset(InputKind.Candidate),
        s"$ingest/jobs/coauthor-pair-expansion/coauthor-pair-candidate"
      )
    }
  }

  test("a regular file or a symlink named like the other job is a second route (rejected)") {
    val file = layout { i => toXml(i); Files.writeString(i.resolve(SparqlJob), "", UTF_8) }.ingest
    assert(defect(file, "file").contains("more than one DBLP extraction route"))
    val fileX = layout(i => Files.writeString(i.resolve(XmlJob), "", UTF_8)).ingest
    assert(defect(fileX, "file X").contains("more than one DBLP extraction route"))
    val linked = layout(toXml).ingest
    val made =
      try
        Files.createSymbolicLink(linked.resolve(SparqlJob), linked.resolve(XmlJob))
        true
      catch case _: UnsupportedOperationException | _: java.io.IOException => false
    assume(made, "the file system does not support symbolic links")
    assert(defect(linked, "symlink").contains("more than one DBLP extraction route"))
  }

  test("a route dataset that is a FILE, or misspelt, makes the route incomplete (no fallback)") {
    val workFile = layout { i =>
      toXml(i)
      deleteTree(i.resolve(s"$XmlJob/work"))
      Files.writeString(i.resolve(s"$XmlJob/work"), "", UTF_8)
    }.ingest
    val e1 = defect(workFile, "work is a file")
    val want = s"incomplete DBLP extraction route $XmlJob: missing dataset directory work"
    assert(e1.endsWith(want), e1)
    val misspelt = layout { i =>
      toXml(i)
      val md = i.resolve(s"$XmlJob/dblp-work-metadata")
      Files.move(md, md.resolveSibling("dblp-work-metadata.bak"))
    }.ingest
    val e2 = defect(misspelt, "metadata renamed")
    assert(e2.endsWith("missing dataset directory dblp-work-metadata"), e2)
  }

  test("names that only resemble a route are not routes") {
    val upper = layout { i =>
      Files.move(i.resolve(SparqlJob), i.resolve("jobs/DBLP-XML-EXTRACT"))
    }.ingest
    assume(caseSensitive(upper.resolve("jobs")), "case-insensitive file system")
    assert(defect(upper, "upper case").contains("has no supported DBLP extraction route"))
    Vector("dblp-json-extract", "dblp-xml-extract.bak", "dblp-sparql-extract-old").foreach { n =>
      val other = layout(i => Files.move(i.resolve(SparqlJob), i.resolve(s"jobs/$n"))).ingest
      assert(defect(other, n).contains("has no supported DBLP extraction route"), n)
    }
    // next to a complete XML route an unknown job is never read (whatever the decision)
    val beside = layout { i =>
      copyTree(i.resolve(SparqlJob), i.resolve("jobs/dblp-json-extract"))
      toXml(i)
    }.ingest
    resolve(beside) match
      case Right(p) =>
        assertEquals(p.dblpRoute, Some(DblpRoute.Xml))
        assert(DblpRoute.datasets.forall(k => p.dataset(k).contains(XmlJob)))
      case Left(e) => assert(e.contains("DBLP extraction route"), e)
  }

  test("a trailing slash on --ingest-run still finds exactly the one route") {
    val x = layout(toXml).ingest
    val p = resolve(x.toString + "/").fold(e => fail(e), identity)
    assertEquals(p.dblpRoute, Some(DblpRoute.Xml))
    val both = layout(i => copyTree(i.resolve(SparqlJob), i.resolve(XmlJob))).ingest
    val e = resolve(both.toString + "/").fold(identity, r => fail(s"accepted ${r.dblpRoute}"))
    assert(e.contains("more than one DBLP extraction route"), e)
  }

  // ---- the entry point ----

  /** Runs the public entry point on `l`; returns (exit code, stderr, checkpoint directory). */
  private def run(l: Fixtures.Layout, out: Path): (Int, String, Path) =
    val dir = out.getParent
    val checkpoint = Files.createDirectories(dir.resolve(s"checkpoint-${out.getFileName}"))
    val args = Fixtures.args(l, out, checkpoint, RunIdArg, params, dir.resolve("pairs.txt"))
    val sc = spark.sparkContext
    val persisted = sc.getPersistentRDDs.keySet.toSet
    val previousCheckpoint = sc.getCheckpointDir
    val buffer = ByteArrayOutputStream()
    val previousErr = System.err
    val code =
      try
        System.setErr(PrintStream(buffer, true, UTF_8))
        RunCollaborationAnalysis.run(args)
      finally
        System.setErr(previousErr)
        sc.getPersistentRDDs.toVector
          .filterNot((id, _) => persisted.contains(id))
          .foreach((_, rdd) => rdd.unpersist(blocking = true))
        previousCheckpoint.foreach(c => sc.setCheckpointDir(c))
    (code, buffer.toString(UTF_8), checkpoint)

  private def assertRejectedBeforeWriting(l: Fixtures.Layout, expected: String): Unit =
    val inputs = Vector(l.ingest, l.derive, l.erResearcher, l.erWork)
    val before = inputs.map(listing)
    // a new --out
    val fresh = l.ingest.getParent.getParent.resolve("out-new")
    val (c1, err1, ck1) = run(l, fresh)
    assertEquals(c1, 3, err1)
    assert(err1.contains(s"input defect: "), err1)
    assert(err1.contains(expected), err1)
    assert(!Files.exists(fresh), s"--out $fresh was created")
    assert(!Files.exists(ck1.resolve(s"spark-analysis-$RunIdArg")), "run checkpoint left behind")
    // an existing, EMPTY --out stays empty
    val empty = Files.createDirectories(l.ingest.getParent.getParent.resolve("out-empty"))
    val (c2, err2, _) = run(l, empty)
    assertEquals(c2, 3, err2)
    assert(err2.contains(expected), err2)
    val left =
      val s = Files.list(empty)
      try s.iterator().asScala.toVector
      finally s.close()
    assertEquals(left, Vector.empty[Path], s"--out $empty is no longer empty")
    assertEquals(inputs.map(listing), before, "an input run directory changed")

  test("entry point: both, neither and incomplete routes are exit 3 and nothing is written") {
    assertRejectedBeforeWriting(
      layout(i => copyTree(i.resolve(SparqlJob), i.resolve(XmlJob))),
      "more than one DBLP extraction route"
    )
    assertRejectedBeforeWriting(
      layout(i => deleteTree(i.resolve(SparqlJob))),
      "has no supported DBLP extraction route"
    )
    assertRejectedBeforeWriting(
      layout { i => toXml(i); deleteTree(i.resolve(s"$XmlJob/work")) },
      s"incomplete DBLP extraction route $XmlJob: missing dataset directory work"
    )
    assertRejectedBeforeWriting(
      layout(i => Files.writeString(i.resolve(XmlJob), "", UTF_8)),
      "more than one DBLP extraction route"
    )
  }

  test("entry point: the route is decided before any input dataset is listed") {
    // no route AND no coauthor-pair-candidate dataset: listing first would fail on the missing
    // candidate directory; the route defect must be reported instead (exit 3)
    val l = layout { i =>
      deleteTree(i.resolve(SparqlJob))
      deleteTree(i.resolve("jobs/coauthor-pair-expansion"))
    }
    assertRejectedBeforeWriting(l, "has no supported DBLP extraction route")
  }

  test("entry point: the same records under either job give the same logical results") {
    val sl = layout()
    val xl = layout { i => toXml(i); junkUnread(i, XmlJob) }
    val (cs, es, _) = run(sl, sl.ingest.getParent.getParent.resolve("out"))
    val (cx, ex, _) = run(xl, xl.ingest.getParent.getParent.resolve("out"))
    val outS = sl.ingest.getParent.getParent.resolve("out")
    val outX = xl.ingest.getParent.getParent.resolve("out")
    assert(cs == 0 || cs == 4, s"SPARQL run: exit $cs: $es")
    assertEquals(cx, cs, ex)
    val (s, x) = (RunOutput(spark, outS, RunIdArg, cs), RunOutput(spark, outX, RunIdArg, cx))
    // every table: same row count and logical-content digest
    def logical(o: RunOutput) =
      o.exportManifest("tables")
        .arr
        .toVector
        .map(t => (t("tableName").str, t("rowCount").num.toLong, t("logicalContentDigest").str))
        .sortBy(_._1)
    assertEquals(logical(x), logical(s))
    assert(logical(s).exists(_._2 > 0), "precondition: some rows")
    // run summary (gate, reconciliation, windows)
    Vector("gatePassed", "gateReasons", "reconciliationStatus", "reconciliation", "windows")
      .foreach(k => assertEquals(ujson.write(x.summary(k)), ujson.write(s.summary(k)), k))
    // run manifest: DBLP URIs name the chosen job; checksums, parameters, config hash identical
    def manifest(out: Path) =
      val text = Files.readString(out.resolve("_manifest/run-manifest.json"), UTF_8).trim
      Wire.decode[RunManifest](text).fold(e => fail(e.toString), identity)
    val (ms, mx) = (manifest(outS), manifest(outX))
    def uri(m: RunManifest, kind: String) =
      m.inputs.find(_.selection.exists(_.startsWith(s"dataset=$kind;"))).map(_.uri)
    assertEquals(uri(mx, "work"), Some(s"${xl.ingest}/$XmlJob/work"))
    assertEquals(uri(mx, "dblp-work-metadata"), Some(s"${xl.ingest}/$XmlJob/dblp-work-metadata"))
    assertEquals(uri(ms, "work"), Some(s"${sl.ingest}/$SparqlJob/work"))
    assertEquals(mx.inputs.map(_.checksum), ms.inputs.map(_.checksum))
    assertEquals(mx.inputs.map(_.selection), ms.inputs.map(_.selection))
    assertEquals(mx.parameters, ms.parameters)
    assertEquals(mx.configHash, ms.configHash)
    // input file evidence: no SPARQL path, and none of the XML job's unread datasets
    val files = Files.readAllLines(outX.resolve("_manifest/input-files.sha256"), UTF_8).asScala
    assert(files.exists(_.contains(s"/$XmlJob/work/")), files.toString)
    assert(!files.exists(_.contains("dblp-sparql-extract")), files.toString)
    assert(!files.exists(l => Vector("author-mention", "/reject/", "/skipped/").exists(l.contains)))
  }
