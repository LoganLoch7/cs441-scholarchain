package scholarchain.spark.independent

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import PinnedRecords.Dec

/** Regression tests of the input-reading and link-run repairs, on small fixtures in a test-owned
  * temporary directory; no Spark session and no real data:
  *   - reading: a missing required dataset directory fails explicitly (it used to read as empty);
  *     the DBLP route is detected from the ingest job directories (SPARQL, XML, both, neither); the
  *     streaming reader yields the same records as the earlier full reader, hands lines over one at
  *     a time, and the compact decision record keeps only the fields the oracle needs;
  *   - link run: decision-link roles with and without the projection's membership rows, and the
  *     `--er-link-run` configuration read from the run manifest.
  */
class PinnedInputsRegressionSuite extends munit.FunSuite:
  private val tmp = FunFixture[Path](
    setup = _ => Files.createTempDirectory("te-p6-pinned-inputs-"),
    teardown = d => IndependentSparkSuite.deleteTree(d)
  )

  private def write(p: Path, content: String): Path =
    Files.createDirectories(p.getParent)
    Files.writeString(p, content, UTF_8)

  /** The earlier full reader (verbatim logic), kept here as the reference. */
  private def oldJsonLines(dir: Path): Vector[ujson.Value] =
    if !Files.isDirectory(dir) then Vector.empty
    else
      val walk = Files.walk(dir)
      try
        walk
          .iterator()
          .asScala
          .filter(p => Files.isRegularFile(p))
          .filterNot { p =>
            val n = p.getFileName.toString
            n.startsWith("_") || n.startsWith(".")
          }
          .toVector
          .sortBy(_.toString)
          .flatMap(p => Files.readAllLines(p, UTF_8).asScala.toVector)
          .filter(_.trim.nonEmpty)
          .map(ujson.read(_))
      finally walk.close()

  // ---------------------------------------------------------------- missing inputs

  tmp.test("a missing required dataset directory fails explicitly and names the path") { d =>
    val missing = d.resolve("researcher/match-decision")
    // the earlier reader turned a wrong path into an empty input (a vacuous pass)
    assertEquals(oldJsonLines(missing), Vector.empty)
    val e = intercept[UpstreamOracle.MissingInput](UpstreamOracle.jsonLines(missing))
    assertEquals(e.path, missing)
    assert(e.getMessage.contains(missing.toString), e.getMessage)
    intercept[UpstreamOracle.MissingInput](UpstreamOracle.foreachLine(missing)(_ => ()))
    intercept[UpstreamOracle.MissingInput](UpstreamOracle.collectJson(missing)(Some(_)))
    intercept[UpstreamOracle.MissingInput](
      PinnedRecords.decisions(missing, Interner())(_ => true)
    )
    // a regular file where a dataset directory is required fails the same way
    val file = write(d.resolve("work-link"), "{}\n")
    val f = intercept[UpstreamOracle.MissingInput](UpstreamOracle.jsonLines(file))
    assertEquals(f.path, file)
    // an EXISTING empty directory is a real (empty) input, not a failure
    val empty = Files.createDirectories(d.resolve("cluster-violation"))
    assertEquals(UpstreamOracle.jsonLines(empty), Vector.empty)
  }

  // ---------------------------------------------------------------- route detection

  tmp.test("DBLP route detection: SPARQL, XML, both and neither") { d =>
    val sparql = d.resolve("sparql")
    write(sparql.resolve("jobs/dblp-sparql-extract/work/part-00000.jsonl"), "{}\n")
    Files.createDirectories(sparql.resolve("jobs/source-normalize/source-work"))
    assertEquals(IngestRoute.detect(sparql), Right(sparql.resolve("jobs/dblp-sparql-extract")))
    assertEquals(
      IngestRoute.dataset(sparql, "work"),
      sparql.resolve("jobs/dblp-sparql-extract/work")
    )

    val xml = d.resolve("xml")
    write(xml.resolve("jobs/dblp-xml-extract/work/part-00000.jsonl"), "{}\n")
    assertEquals(IngestRoute.detect(xml), Right(xml.resolve("jobs/dblp-xml-extract")))
    assertEquals(IngestRoute.dataset(xml, "work"), xml.resolve("jobs/dblp-xml-extract/work"))

    val both = d.resolve("both")
    Files.createDirectories(both.resolve("jobs/dblp-sparql-extract/work"))
    Files.createDirectories(both.resolve("jobs/dblp-xml-extract/work"))
    val b = IngestRoute.detect(both)
    assert(b.swap.exists(_.contains("more than one DBLP extraction route")), b.toString)
    val be = intercept[AssertionError](IngestRoute.dataset(both, "work"))
    assert(be.getMessage.contains("more than one"), be.getMessage)

    // a FILE at a route path counts as present (JOBS.md section 0): still two routes
    val fileRoute = d.resolve("file-route")
    Files.createDirectories(fileRoute.resolve("jobs/dblp-sparql-extract/work"))
    write(fileRoute.resolve("jobs/dblp-xml-extract"), "not a directory")
    assert(IngestRoute.detect(fileRoute).isLeft)

    val neither = d.resolve("neither")
    Files.createDirectories(neither.resolve("jobs/source-normalize/source-work"))
    val n = IngestRoute.detect(neither)
    assert(n.swap.exists(_.contains("no supported DBLP extraction route")), n.toString)
    intercept[AssertionError](IngestRoute.dataset(neither, "work"))

    // the chosen route lacks the dataset: explicit failure naming it (never the other route)
    val incomplete = d.resolve("incomplete")
    Files.createDirectories(incomplete.resolve("jobs/dblp-xml-extract/dblp-work-metadata"))
    val missing = incomplete.resolve("jobs/dblp-xml-extract/work")
    val me = intercept[UpstreamOracle.MissingInput](IngestRoute.dataset(incomplete, "work"))
    assertEquals(me.path, missing)
  }

  // ---------------------------------------------------------------- streaming reader

  tmp.test("the streaming reader yields the same records as the earlier full reader") { d =>
    val dir = d.resolve("match-decision")
    write(dir.resolve("part-00001.jsonl"), "{\"k\":3}\r\n\r\n   \n{\"k\":4,\"s\":\"x y\"}")
    write(dir.resolve("part-00000.jsonl"), "{\"k\":1}\n{\"k\":2,\"n\":[1,2]}\n\n")
    write(dir.resolve("sub/part-00002.jsonl"), "{\"k\":5}\n")
    write(dir.resolve("_SUCCESS"), "not json")
    write(dir.resolve(".part-00000.jsonl.crc"), "not json")
    val old = oldJsonLines(dir)
    assertEquals(old.map(_("k").num.toInt), Vector(1, 2, 3, 4, 5))
    assertEquals(UpstreamOracle.jsonLines(dir), old)
    assertEquals(UpstreamOracle.collectJson(dir)(Some(_)), old)
    val lines = Vector.newBuilder[String]
    UpstreamOracle.foreachLine(dir)(lines += _)
    assertEquals(lines.result().map(ujson.read(_)), old)
  }

  tmp.test("the streaming reader hands lines over one at a time") { d =>
    val dir = d.resolve("researcher-cluster-member")
    write(dir.resolve("part-00000.jsonl"), "{\"k\":1}\n{not json\n")
    // ujson may wrap its ParseException (upickle TraceVisitor.TraceException): look at the chain
    def causes(t: Throwable): Vector[Throwable] =
      Iterator.iterate(t)(_.getCause).takeWhile(_ != null).take(16).toVector
    def isParseFailure(t: Throwable): Boolean =
      causes(t).exists(_.isInstanceOf[ujson.ParseException])
    // the full reader parses everything before any record is used: it fails with a JSON parse
    // failure and hands nothing over
    val full = intercept[Throwable](oldJsonLines(dir))
    assert(isParseFailure(full), s"not a JSON parse failure: ${causes(full)}")
    // the streaming reader delivers the first line before the second is read or parsed
    final class Stop extends RuntimeException
    var seen = Vector.empty[Int]
    intercept[Stop](UpstreamOracle.foreachJson(dir) { v =>
      seen :+= v("k").num.toInt
      throw Stop()
    })
    assertEquals(seen, Vector(1))
    // read to the end, the first record is consumed BEFORE the malformed second line fails, and
    // that failure is a JSON parse failure
    var consumed = Vector.empty[Int]
    val streamed = intercept[Throwable](UpstreamOracle.foreachJson(dir) { v =>
      consumed :+= v("k").num.toInt
    })
    assert(isParseFailure(streamed), s"not a JSON parse failure: ${causes(streamed)}")
    assertEquals(consumed, Vector(1))
  }

  tmp.test("compact decisions: only the needed fields, de-duplicated, filtered first") { d =>
    def line(id: String, a: String, b: String, decision: String, conf: Double) =
      ujson
        .Obj(
          "schemaVersion" -> "match-decision-v1",
          "decisionId" -> id,
          "sourceId" -> a,
          "targetId" -> b,
          "decision" -> decision,
          "confidence" -> conf,
          "rulesFired" -> ujson.Arr("path:EXACT_ID", "x" * 500),
          "provenance" -> ujson.Obj("runId" -> "run-x", "supportRef" -> id)
        )
        .render()
    val m1 = "mention:dblp:conf/x/A23#1"
    val dir = d.resolve("match-decision")
    write(
      dir.resolve("part-00000.jsonl"),
      Vector(
        line("match:v1:1", m1, "source-author:openalex:W1#1", "ACCEPTED", 0.97),
        line("match:v1:2", m1, "mention:dblp:conf/x/B23#2", "CONFLICT", 0.4),
        line("match:v1:1", m1, "source-author:openalex:W1#1", "ACCEPTED", 0.97),
        line("match:v1:3", "source-author:crossref:10.1/x#2", m1, "ACCEPTED", 0.99)
      ).mkString("\n")
    )
    val all = PinnedRecords.decisions(dir, Interner())(_ => true)
    assertEquals(
      all,
      Vector(
        Dec("match:v1:1", m1, "source-author:openalex:W1#1", "ACCEPTED", 0.97),
        Dec("match:v1:2", m1, "mention:dblp:conf/x/B23#2", "CONFLICT", 0.4),
        Dec("match:v1:3", "source-author:crossref:10.1/x#2", m1, "ACCEPTED", 0.99)
      )
    )
    // only these five fields are retained per decision (no rulesFired, provenance, ...)
    assertEquals(all.head.productElementNames.toVector, Vector("id", "a", "b", "decision", "conf"))
    // equal endpoints share one string instance
    assert(all(0).a eq all(1).a)
    // the relevance filter is applied before anything is retained
    val sourceOnly =
      PinnedRecords.decisions(dir, Interner())(x => PinnedUpstream.isSourceRef(x.b))
    assertEquals(sourceOnly.map(_.id), Vector("match:v1:1"))
    // the same decisionId with different content fails (never silently last-wins)
    write(
      dir.resolve("part-00001.jsonl"),
      line("match:v1:2", m1, "mention:dblp:conf/x/B23#2", "ACCEPTED", 0.4)
    )
    val e = intercept[AssertionError](PinnedRecords.decisions(dir, Interner())(_ => true))
    assert(e.getMessage.contains("match:v1:2"), e.getMessage)
  }

  // ---------------------------------------------------------------- decision-link roles

  private val r1 = "sc-researcher:v1:" + "1" * 64
  private val r2 = "sc-researcher:v1:" + "2" * 64
  private val m1 = "mention:dblp:conf/x/A23#1"
  private val m2 = "mention:dblp:conf/x/B23#2"
  private val m3 = "mention:dblp:conf/x/C23#3"
  private val sa1 = "source-author:openalex:W1#1"
  private val sa2 = "source-author:crossref:10.1/x#2"
  private val or2 = "orcid-record:0000-0001-2345-6789"

  private val decisions = Vector(
    Oracle.Decision("d1", m1, sa1, "ACCEPTED"),
    Oracle.Decision("d2", or2, m1, "ACCEPTED"),
    Oracle.Decision("d3", m2, sa2, "ACCEPTED"),
    Oracle.Decision("d4", sa1, m1, "CONFLICT"),
    Oracle.Decision("d5", m1, m2, "ACCEPTED"),
    Oracle.Decision("d6", m1, r1, "ACCEPTED"),
    Oracle.Decision("d7", m2, sa2, "REJECTED"),
    Oracle.Decision("d8", m3, sa1, "ACCEPTED")
  )
  private val resolution = Map(m1 -> Some(r1), m2 -> Some(r2), m3 -> None)
  private val issued = Set(r1, r2)

  private def roles(ls: Vector[Oracle.Link]): Vector[(String, String, String)] =
    ls.map(l => (l.decisionId, l.mentionId, l.role)).sorted

  test("roles without a link run equal the earlier oracle (Oracle.decisionLinks)") {
    val without = LinkRunRoles.decisionLinks(decisions, resolution, Map.empty, issued)
    val earlier = Oracle.decisionLinks(decisions, resolution, issued)
    assertEquals(without.sortBy(_.toString), earlier.sortBy(_.toString))
    assertEquals(
      roles(without),
      Vector(
        ("d1", m1, "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE"),
        ("d2", m1, "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE"),
        ("d3", m2, "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE"),
        ("d4", m1, "CONFLICTING"),
        ("d6", m1, "JOINED")
      )
    )
  }

  test("roles with a link run: membership decides JOINED, never the prefix or the decision") {
    val membership = LinkRunRoles
      .membershipIndex(Vector(sa1 -> r1, or2 -> r2))
      .fold(m => fail(m), identity)
    assertEquals(
      roles(LinkRunRoles.decisionLinks(decisions, resolution, membership, issued)),
      Vector(
        // sa1 is a member of r1, the mention's researcher
        ("d1", m1, "JOINED"),
        // or2 is a member of ANOTHER researcher: no link (d2 absent)
        // sa2 has no membership row: still unresolved in core
        ("d3", m2, "ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE"),
        // a CONFLICT decision stays CONFLICTING whatever the membership says
        ("d4", m1, "CONFLICTING"),
        ("d6", m1, "JOINED")
        // d5 (other researcher), d7 (REJECTED) and d8 (unresolved mention endpoint): no link
      )
    )
    val twice = LinkRunRoles.membershipIndex(Vector(sa1 -> r1, sa1 -> r2))
    assert(twice.swap.exists(_.contains(sa1)), twice.toString)
  }

  // ---------------------------------------------------------------- link-run configuration

  tmp.test("the --er-link-run configuration is read from the run manifest") { d =>
    val projection = d.resolve("er-export")
    write(projection.resolve("_manifest/run-manifest.json"), "{\"runId\":\"run-p\"}")
    Files.createDirectories(projection.resolve("work-link"))
    Files.createDirectories(projection.resolve("source-ref-membership"))
    def input(dataset: String, uri: String) =
      ujson.Obj("uri" -> uri, "selection" -> s"dataset=$dataset;files=1")
    def manifest(params: Map[String, String], inputs: Vector[ujson.Obj]) =
      ujson.Obj(
        "parameters" -> ujson.Obj.from(params.map((k, v) => k -> ujson.Str(v))),
        "inputs" -> ujson.Arr((inputs :+ input("work", d.resolve("ingest/work").toString))*)
      )
    val linkInputs = Vector(
      input("work-link", projection.resolve("work-link").toString),
      input("source-ref-membership", projection.resolve("source-ref-membership").toString)
    )
    val plain = manifest(Map("spark.dataScope" -> "REAL_SAMPLE"), Vector())
    val linked = manifest(Map(ErLinkRun.RunIdKey -> "run-p"), linkInputs)

    // no link run: unchanged without the setting; a stray setting fails
    assertEquals(ErLinkRun.resolve(plain, None), Right(None))
    assert(ErLinkRun.resolve(plain, Some(projection)).isLeft)
    // a declared link run REQUIRES the setting
    val noSetting = ErLinkRun.resolve(linked, None)
    assert(
      noSetting.swap.exists(_.contains("SCHOLARCHAIN_P6_REAL_SAMPLE_ER_LINK_RUN")),
      noSetting.toString
    )
    assertEquals(ErLinkRun.resolve(linked, Some(projection)), Right(Some(projection)))
    // declared by the inputs alone (no runId parameter): inconsistent, fails
    assert(ErLinkRun.resolve(manifest(Map(), linkInputs), Some(projection)).isLeft)
    assert(ErLinkRun.resolve(manifest(Map(), linkInputs), None).isLeft)
    // the setting names another projection run
    val wrongId = manifest(Map(ErLinkRun.RunIdKey -> "run-other"), linkInputs)
    assert(ErLinkRun.resolve(wrongId, Some(projection)).isLeft)
    // the recorded inputs are not below the configured projection run
    val elsewhere = d.resolve("other-export")
    Files.createDirectories(elsewhere.resolve("work-link"))
    Files.createDirectories(elsewhere.resolve("source-ref-membership"))
    val moved = manifest(
      Map(ErLinkRun.RunIdKey -> "run-p"),
      Vector(
        input("work-link", elsewhere.resolve("work-link").toString),
        input("source-ref-membership", projection.resolve("source-ref-membership").toString)
      )
    )
    val m = ErLinkRun.resolve(moved, Some(projection))
    assert(m.swap.exists(_.contains("work-link")), m.toString)
    // a missing projection directory
    assert(ErLinkRun.resolve(linked, Some(d.resolve("absent"))).isLeft)
  }
