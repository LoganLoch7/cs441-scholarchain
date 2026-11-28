package scholarchain.hadoop.pipeline

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.core.id.CodePointOrder
import scholarchain.hadoop.TestSupport

/** Small deterministic multi-file inputs, GENERATED at test time (never committed) below a fresh
  * temporary directory: the committed real samples re-partitioned into several files per role, and
  * synthetic dblp XML documents. Every item keeps its exact JSON value, so a split run and a
  * single-file run see the same items.
  */
object MultiFileFixtures:
  val WorksRel = "samples/dblp/dblp-kdd2023-works.sparql.json"
  val AuthorshipsRel = "samples/dblp/dblp-kdd2023-authorships.sparql.json"
  val OpenAlexRel = "samples/openalex/openalex-works-by-dblp-doi.json"
  val CrossrefRel = "samples/crossref/crossref-works-by-dblp-doi.json"
  val OrcidRel = "samples/orcid/orcid-minimised.json"

  val BindingsPath: Vector[String] = Vector("results", "bindings")
  val OpenAlexPath: Vector[String] = Vector("results")
  val CrossrefPath: Vector[String] = Vector("message", "items")
  val OrcidPath: Vector[String] = Vector("records")

  def sample(rel: String): ujson.Value =
    ujson.read(Files.readString(PipelineFixtures.datasetsRoot.resolve(rel), UTF_8))

  def items(doc: ujson.Value, path: Vector[String]): Vector[ujson.Value] =
    path.foldLeft(doc)((d, k) => d(k)).arr.toVector

  /** A deep copy of `doc` whose array at `path` is `xs`. */
  def withItems(doc: ujson.Value, path: Vector[String], xs: Vector[ujson.Value]): ujson.Value =
    val copy = ujson.read(ujson.write(doc))
    path.init.foldLeft(copy)((d, k) => d(k))(path.last) = ujson.Arr.from(xs)
    copy

  /** Round-robin partition of `xs` into `n` non-empty parts. */
  def parts[A](xs: Vector[A], n: Int): Vector[Vector[A]] =
    require(xs.size >= n, s"${xs.size} items cannot fill $n parts")
    (0 until n).toVector.map(i => xs.zipWithIndex.collect { case (x, j) if j % n == i => x })

  def write(root: Path, rel: String, content: String): Path =
    val p = root.resolve(rel)
    Files.createDirectories(p.getParent)
    Files.write(p, content.getBytes(UTF_8))
    p

  /** Writes `doc` and pads it with trailing spaces (JSON whitespace) to exactly `size` bytes. */
  def writePadded(root: Path, rel: String, doc: ujson.Value, size: Int): Path =
    val s = ujson.write(doc)
    val n = s.getBytes(UTF_8).length
    require(n <= size, s"$rel is $n bytes, more than $size")
    val p = write(root, rel, s + " " * (size - n))
    require(Files.size(p) == size.toLong)
    p

  /** A file of exactly `size` bytes of filler (content irrelevant: refused before reading). */
  def filler(root: Path, rel: String, size: Int): Path =
    val p = root.resolve(rel)
    Files.createDirectories(p.getParent)
    Files.write(p, Array.fill[Byte](size)('x'.toByte))
    p

  /** One role of a layout: files written for it, in the order given to the seed. */
  final case class Layout(
      root: Path,
      works: Vector[Path],
      authorships: Vector[Path],
      openalex: Vector[Path],
      crossref: Vector[Path],
      orcid: Vector[Path]
  ):
    def seed: DblpSparqlSeed =
      DblpSparqlSeed(
        root,
        works,
        authorships,
        PipelineFixtures.SampleSnapshot,
        PipelineFixtures.SampleSnapshotYear
      )
    def sources: SourceSeed =
      SourceSeed(
        root,
        Some(SourceRole(openalex, PipelineFixtures.OpenAlexSnapshot)),
        Some(SourceRole(crossref, PipelineFixtures.CrossrefSnapshot)),
        Some(SourceRole(orcid, PipelineFixtures.OrcidSnapshot))
      )
    def reversed: Layout =
      Layout(
        root,
        works.reverse,
        authorships.reverse,
        openalex.reverse,
        crossref.reverse,
        orcid.reverse
      )

  /** Every sample item in ONE file per role (re-serialised, same items). */
  def single(): Layout =
    val root = TestSupport.tempDir("multi-single")
    def one(rel: String, path: Vector[String]): Vector[Path] =
      val d = sample(rel)
      Vector(
        write(root, "one/" + rel.split('/').last, ujson.write(withItems(d, path, items(d, path))))
      )
    Layout(
      root,
      one(WorksRel, BindingsPath),
      one(AuthorshipsRel, BindingsPath),
      one(OpenAlexRel, OpenAlexPath),
      one(CrossrefRel, CrossrefPath),
      one(OrcidRel, OrcidPath)
    )

  /** The same items split into several files per role: works 3 (the middle part padded to exactly
    * `paddedWorksBytes`), authorships 2, OpenAlex 2, Crossref 2, ORCID 2. The order given to the
    * seed is deliberately NOT the canonical (path) order.
    */
  def split(paddedWorksBytes: Int): Layout =
    val root = TestSupport.tempDir("multi-split")
    def many(
        rel: String,
        path: Vector[String],
        n: Int,
        prefix: String,
        pad: Option[(Int, Int)] = None
    ): Vector[Path] =
      val d = sample(rel)
      val written = parts(items(d, path), n).zipWithIndex.map { (xs, i) =>
        val name = s"$prefix/part-${('z' - i).toChar}.json" // z, y, x: reverse path order
        val doc = withItems(d, path, xs)
        pad match
          case Some((idx, size)) if idx == i => writePadded(root, name, doc, size)
          case _                             => write(root, name, ujson.write(doc))
      }
      // given order: neither canonical nor reversed canonical
      if written.size >= 3 then Vector(written(1), written(0)) ++ written.drop(2) else written
    Layout(
      root,
      many(WorksRel, BindingsPath, 3, "works", Some(1 -> paddedWorksBytes)),
      many(AuthorshipsRel, BindingsPath, 2, "authorships"),
      many(OpenAlexRel, OpenAlexPath, 2, "openalex"),
      many(CrossrefRel, CrossrefPath, 2, "crossref"),
      many(OrcidRel, OrcidPath, 2, "orcid")
    )

  /** Synthetic dblp XML records `journals/mf/R<i>` (teams of 2..4 authors). */
  def xmlRecords(n: Int): Vector[String] =
    (0 until n).toVector.map { i =>
      val authors = (1 to (2 + i % 3)).map(a => s"<author>Mf$a Author$i</author>").mkString
      s"""<article key="journals/mf/R$i"><title>Multi file study $i.</title><year>2021</year>""" +
        authors + "</article>"
    }

  def xmlDocument(records: Seq[String]): String =
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + Generated.Label + "\n<dblp>\n" +
      records.mkString("\n") + "\n</dblp>\n"

  /** Location fields of hadoop-local reject and skip records (they name the file and position). */
  val LocationKeys: Set[String] = Set("rejectId", "inputPath", "byteOffset", "locator")

  def stripLocation(line: String): String =
    val v = ujson.read(line)
    LocationKeys.foreach(k => v.obj.remove(k))
    ujson.write(v)

  def sorted(xs: Vector[String]): Vector[String] = xs.sorted(using CodePointOrder.ordering)
