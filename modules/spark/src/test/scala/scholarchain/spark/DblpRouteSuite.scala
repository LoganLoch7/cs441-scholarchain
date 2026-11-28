package scholarchain.spark

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import scholarchain.core.json.{RecordCodec, Wire}
import scholarchain.core.model.ExportManifestV2
import scholarchain.core.provenance.RunManifest
import scholarchain.spark.io.{DblpRoute, InputKind, InputPaths, Inputs}

/** The DBLP extraction route of the ingest run (HA14): exactly one of `jobs/dblp-sparql-extract`
  * and `jobs/dblp-xml-extract` is accepted, every DBLP dataset is taken from it, and both, neither
  * or an incomplete chosen route is an input defect (exit 3, nothing written). Fixtures are the
  * SYNTHETIC E2EInputs runs; the XML-route fixture holds the IDENTICAL files, moved to the XML job
  * name, so both routes must give identical logical outputs apart from the route segment of the
  * recorded input paths.
  */
class DblpRouteSuite extends SparkSuite:
  private val RunIdArg = "run-66666666-6666-4666-8666-666666666666"
  private val SparqlJob = "jobs/dblp-sparql-extract"
  private val XmlJob = "jobs/dblp-xml-extract"

  // ---- fixture helpers ----

  private def files(dir: Path): Vector[Path] =
    val s = Files.walk(dir)
    try s.iterator().asScala.filter(Files.isRegularFile(_)).toVector.sorted
    finally s.close()

  private def deleteTree(dir: Path): Unit =
    val s = Files.walk(dir)
    val all =
      try s.iterator().asScala.toVector
      finally s.close()
    all.sortBy(_.getNameCount)(using Ordering.Int.reverse).foreach(Files.delete)

  /** Copies every file under `from` to the same relative path under `to`. */
  private def copyTree(from: Path, to: Path): Unit =
    files(from).foreach { f =>
      val target = to.resolve(from.relativize(f).toString)
      Files.createDirectories(target.getParent)
      Files.copy(f, target)
    }

  /** A fresh E2EInputs fixture (F1), then `mutate(ingestRunDir)`. */
  private def fixture(mutate: Path => Unit = _ => ()): Map[String, Path] =
    val in = E2EInputs.write(TestSpark.newDir("route-inputs-"))
    mutate(in("ingest"))
    in

  /** The identical records under the XML job name (the SPARQL job directory is removed). */
  private def toXml(ingest: Path): Unit =
    copyTree(ingest.resolve(SparqlJob), ingest.resolve(XmlJob))
    deleteTree(ingest.resolve(SparqlJob))

  private def args(inputs: Map[String, Path], out: Path): Vector[String] =
    val pairs = TestSpark.newDir("route-pairs-").resolve("pairs.txt")
    Files.writeString(pairs, s"# synthetic\n${F1.R(4)} ${F1.R(7)}\n", UTF_8)
    Vector(
      "--ingest-run" -> inputs("ingest").toString,
      "--derive-run" -> inputs("derive").toString,
      "--er-researcher-run" -> inputs("erResearcher").toString,
      "--er-work-run" -> inputs("erWork").toString,
      "--out" -> out.toString,
      "--code-revision" -> "4a9bcc3f151d4148df4db08f8fbdd3f22dd1df60",
      "--tree-state" -> "dirty",
      "--windows" -> "all known years=2020-2021;2020=2020-2020;2021=2021-2021",
      "--max-pair-expansion-team-size" -> "10",
      "--representative-work-limit" -> "1",
      "--maximum-team-representative-limit" -> "2",
      "--component-iteration-cap" -> "10",
      "--kcore-iteration-cap" -> "10",
      "--community-self-weight" -> "1.0",
      "--community-iteration-cap" -> "10",
      "--community-cycle-lookback" -> "2",
      "--path-max-depth" -> "3",
      "--path-sample-size" -> "2",
      "--path-sample-seed" -> "7",
      "--effective-diameter-percentile" -> "0.9",
      "--exact-path-max-scope-size" -> "8",
      "--data-scope" -> "SYNTHETIC_FIXTURE",
      "--scratch-candidate" -> "true",
      "--path-pairs" -> pairs.toString,
      "--checkpoint-dir" -> TestSpark.newDir("route-ckpt-").toString,
      "--master" -> "local[2]",
      "--run-id" -> RunIdArg,
      "--created-at" -> "2026-11-15T00:00:00Z",
      "--code-inventory-sha256" -> ("cd" * 32)
    ).flatMap((k, v) => Vector(k, v))

  /** Runs the real entry point; returns (exit code, captured stderr, out directory). */
  private def run(inputs: Map[String, Path]): (Int, String, Path) =
    val out = TestSpark.newDir("route-out-").resolve("run")
    val buffer = ByteArrayOutputStream()
    val previous = System.err
    val code =
      try
        System.setErr(PrintStream(buffer, true, UTF_8))
        RunCollaborationAnalysis.run(args(inputs, out))
      finally System.setErr(previous)
    (code, buffer.toString(UTF_8), out)

  private def read[T](p: Path)(using RecordCodec[T]): T =
    Wire.decode[T](Files.readString(p, UTF_8).trim).fold(e => fail(e.toString), identity)

  private def assertRejected(inputs: Map[String, Path], expected: String): Unit =
    val (code, err, out) = run(inputs)
    assertEquals(code, 3, err)
    assert(err.contains("input defect: "), err)
    assert(err.contains(expected), err)
    assert(!Files.exists(out), s"nothing written: $out")

  // ---- the route decision (pure) ----

  private val Ingest = "/runs/ingest"
  private def lookups(present: Set[String]): (String => Boolean, String => Boolean) =
    (p => present.exists(x => x == p || x.startsWith(p + "/")), p => present.contains(p))
  private def dirs(job: String, kinds: String*) = kinds.map(k => s"$Ingest/$job/$k").toSet

  test("DblpRoute.resolve: exactly one complete route is accepted, from either job name") {
    val (e1, d1) = lookups(dirs(SparqlJob, "work", "dblp-work-metadata"))
    assertEquals(DblpRoute.resolve(Ingest, e1, d1), Right(DblpRoute.Sparql))
    val (e2, d2) = lookups(dirs(XmlJob, "work", "dblp-work-metadata", "reject", "skipped"))
    assertEquals(DblpRoute.resolve(Ingest, e2, d2), Right(DblpRoute.Xml))
    val jobs = DblpRoute.values.toVector.map(_.job)
    assertEquals(jobs, Vector("dblp-sparql-extract", "dblp-xml-extract"))
    assertEquals(DblpRoute.datasets, Vector(InputKind.Work, InputKind.Metadata))
  }

  test("DblpRoute.resolve: both, neither, incomplete and mixed routes are rejected (no fallback)") {
    def resolve(present: Set[String]) =
      val (e, d) = lookups(present)
      DblpRoute.resolve(Ingest, e, d)
    def left(present: Set[String]): String =
      resolve(present).fold(identity, r => fail(s"accepted $r"))
    val complete = Seq("work", "dblp-work-metadata")
    val both = left(dirs(SparqlJob, complete*) ++ dirs(XmlJob, complete*))
    assert(both.contains("more than one DBLP extraction route"), both)
    assert(both.contains(SparqlJob) && both.contains(XmlJob), both)
    val neither = left(Set(s"$Ingest/jobs/source-normalize/source-person"))
    assert(neither.contains("no supported DBLP extraction route"), neither)
    assert(neither.contains(SparqlJob) && neither.contains(XmlJob), neither)
    val noMeta = left(dirs(XmlJob, "work"))
    assert(noMeta.contains(s"incomplete DBLP extraction route $XmlJob"), noMeta)
    assert(noMeta.endsWith("missing dataset directory dblp-work-metadata"), noMeta)
    val noWork = left(dirs(SparqlJob, "dblp-work-metadata"))
    val noWorkReason =
      s"incomplete DBLP extraction route $SparqlJob: missing dataset directory work"
    assert(noWork.endsWith(noWorkReason), noWork)
    // the missing dataset is never taken from the other route
    val mixed = left(dirs(XmlJob, "work") ++ dirs(SparqlJob, "dblp-work-metadata"))
    assert(mixed.contains("more than one DBLP extraction route"), mixed)
    // a FILE at a route job path counts as present; a dataset path that is a file is missing
    val (e3, d3) = lookups(dirs(SparqlJob, complete*))
    val withFile = DblpRoute.resolve(Ingest, p => e3(p) || p == s"$Ingest/$XmlJob", d3)
    assert(withFile.left.exists(_.contains("more than one")), withFile)
    val fileDataset = DblpRoute.resolve(Ingest, e3, p => d3(p) && p != s"$Ingest/$SparqlJob/work")
    assert(fileDataset.left.exists(_.endsWith("missing dataset directory work")), fileDataset)
  }

  test("InputPaths: every DBLP dataset comes from the resolved route; unresolved fails closed") {
    val base = InputPaths(Ingest, "/runs/derive", "/runs/er-r", "/runs/er-w")
    intercept[IllegalStateException](base.dataset(InputKind.Work))
    intercept[IllegalStateException](base.dataset(InputKind.Metadata))
    val sparql = base.withDblpRoute(DblpRoute.Sparql)
    val xml = base.withDblpRoute(DblpRoute.Xml)
    // SPARQL: exactly the paths read before HA14
    assertEquals(sparql.dataset(InputKind.Work), s"$Ingest/jobs/dblp-sparql-extract/work")
    assertEquals(
      sparql.dataset(InputKind.Metadata),
      s"$Ingest/jobs/dblp-sparql-extract/dblp-work-metadata"
    )
    assertEquals(xml.dataset(InputKind.Work), s"$Ingest/jobs/dblp-xml-extract/work")
    assertEquals(
      xml.dataset(InputKind.Metadata),
      s"$Ingest/jobs/dblp-xml-extract/dblp-work-metadata"
    )
    // every other dataset is route-independent
    (InputKind.all.filterNot(DblpRoute.datasets.contains) :+ InputKind.SourceWork).foreach { k =>
      assertEquals(xml.dataset(k), sparql.dataset(k), k)
    }
    assertEquals(xml.manifests, sparql.manifests)
    assertEquals(xml.kinds, sparql.kinds)
  }

  // ---- the actual reader ----

  test("the reader decodes identical frames from either route (actual Inputs.load)") {
    val conf = TestSpark.spark.sparkContext.hadoopConfiguration
    def load(in: Map[String, Path]) =
      val paths = RunCollaborationAnalysis.resolveDblpRoute(
        InputPaths(
          in("ingest").toString,
          in("derive").toString,
          in("erResearcher").toString,
          in("erWork").toString
        ),
        conf
      )
      val (frames, stats) = Inputs.load(TestSpark.spark, paths)
      val works =
        frames.workLines.select("workId", "line").collect().toVector.map(_.toString).sorted
      val venues = frames.venueTexts.collect().toVector.map(_.toString).sorted
      (paths.dblpRoute, works, venues, stats)
    val (r1, w1, v1, s1) = load(fixture())
    val (r2, w2, v2, s2) = load(fixture(toXml))
    assertEquals((r1, r2), (Some(DblpRoute.Sparql), Some(DblpRoute.Xml)))
    assert(w1.nonEmpty && v1.nonEmpty)
    assertEquals(w2, w1)
    assertEquals(v2, v1)
    assertEquals(s2, s1)
    assert(s1.forall(_.rejected == 0), s1)
  }

  // ---- the entry point ----

  test("entry point: both, neither, incomplete and mixed routes are exit 3, nothing written") {
    assertRejected(
      fixture(i => copyTree(i.resolve(SparqlJob), i.resolve(XmlJob))),
      "more than one DBLP extraction route (jobs/dblp-sparql-extract, jobs/dblp-xml-extract)"
    )
    assertRejected(
      fixture(i => deleteTree(i.resolve(SparqlJob))),
      "has no supported DBLP extraction route"
    )
    assertRejected(
      fixture { i =>
        toXml(i)
        deleteTree(i.resolve(s"$XmlJob/dblp-work-metadata"))
      },
      s"incomplete DBLP extraction route $XmlJob: missing dataset directory dblp-work-metadata"
    )
    assertRejected(
      fixture { i =>
        toXml(i)
        deleteTree(i.resolve(s"$XmlJob/work"))
      },
      s"incomplete DBLP extraction route $XmlJob: missing dataset directory work"
    )
    // an incomplete XML route never borrows the SPARQL route's dataset
    assertRejected(
      fixture { i =>
        copyTree(i.resolve(s"$SparqlJob/work"), i.resolve(s"$XmlJob/work"))
        deleteTree(i.resolve(s"$SparqlJob/work"))
      },
      "more than one DBLP extraction route"
    )
  }

  test("entry point: identical records under either job name give identical logical outputs") {
    val sparqlIn = fixture()
    val xmlIn = fixture(toXml)
    val (c1, e1, out1) = run(sparqlIn)
    val (c2, e2, out2) = run(xmlIn)
    assertEquals(c1, 0, e1)
    assertEquals(c2, 0, e2)
    val rm1 = read[RunManifest](out1.resolve("_manifest/run-manifest.json"))
    val rm2 = read[RunManifest](out2.resolve("_manifest/run-manifest.json"))
    // the recorded input paths name the chosen route; nothing else of the manifest differs
    def uri(rm: RunManifest, kind: String) =
      rm.inputs.find(_.selection.exists(_.startsWith(s"dataset=$kind;"))).get.uri
    val ingest1 = sparqlIn("ingest").toString
    val ingest2 = xmlIn("ingest").toString
    assertEquals(uri(rm1, "work"), s"$ingest1/$SparqlJob/work")
    assertEquals(uri(rm1, "dblp-work-metadata"), s"$ingest1/$SparqlJob/dblp-work-metadata")
    assertEquals(uri(rm2, "work"), s"$ingest2/$XmlJob/work")
    assertEquals(uri(rm2, "dblp-work-metadata"), s"$ingest2/$XmlJob/dblp-work-metadata")
    val route = "jobs/<dblp-route>"
    def normalizedUri(uri: String, root: Path) =
      uri.replace(root.toString, "<root>").replace(SparqlJob, route).replace(XmlJob, route)
    def normalized(rm: RunManifest, root: Path) =
      rm.copy(inputs = rm.inputs.map(i => i.copy(uri = normalizedUri(i.uri, root))))
    val root1 = sparqlIn("ingest").getParent
    val root2 = xmlIn("ingest").getParent
    assertEquals(normalized(rm2, root2), normalized(rm1, root1))
    assertEquals(rm2.configHash, rm1.configHash)
    assertEquals(rm2.inputs.map(_.checksum), rm1.inputs.map(_.checksum))
    // input-files.sha256: the same file hashes in the same order
    def hashes(out: Path) =
      Files.readAllLines(out.resolve("_manifest/input-files.sha256"), UTF_8).asScala.toVector
    val (h1, h2) = (hashes(out1), hashes(out2))
    assertEquals(h2.map(_.takeWhile(_ != ' ')), h1.map(_.takeWhile(_ != ' ')))
    assert(h2.exists(_.contains(s"/$XmlJob/work/part-r-00000")), h2)
    assert(!h2.exists(_.contains(SparqlJob)), h2)
    // every table: the same rows and logical-content-v2 digest
    val em1 = read[ExportManifestV2](out1.resolve("export-manifest.json"))
    val em2 = read[ExportManifestV2](out2.resolve("export-manifest.json"))
    def logical(em: ExportManifestV2) =
      em.tables.map(t => (t.tableName, t.rowCount, t.logicalContentDigest)).sortBy(_._1)
    assertEquals(em1.tables.size, 37) // repair-01: 34 + 3 structure tables
    assertEquals(logical(em2), logical(em1))
    assert(em1.tables.exists(_.rowCount > 0))
    // the run summary (gate, reconciliation, windows, per-table logical digests)
    def summary(out: Path) =
      val s = ujson.read(Files.readString(out.resolve("run-summary.json"), UTF_8))
      Vector("gatePassed", "gateReasons", "reconciliationStatus", "reconciliation", "windows")
        .map(k => ujson.write(s(k))) ++
        s("tables").arr.toVector.map(t =>
          Vector("table", "rows", "logicalContentDigest").map(k => ujson.write(t(k))).mkString(" ")
        )
    assertEquals(summary(out2), summary(out1))
  }
