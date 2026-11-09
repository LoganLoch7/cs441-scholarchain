package scholarchain.hadooptests

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.Files

import scholarchain.hadoop.dblp.{DblpXml, EntityTable}
import scholarchain.hadoop.io.DblpProlog
import scholarchain.hadooptests.HtSupport.{sha256Hex, str}

// Entity, charset, prolog and hostile-XML behaviour of the pure parsing seams (SYNTHETIC input).
// No external entity may ever be retrieved: the canary file's marker must never appear, the
// loopback URLs use the closed port 9, and every hostile parse must finish within 10 seconds.
class DblpXmlSafetySuite extends munit.FunSuite:

  private val table: EntityTable =
    EntityTable.parse(Synth.EntityDtd, 16).fold(e => fail(e), identity)

  private def rec(s: String) =
    DblpXml.parseRecord(s.getBytes(UTF_8), UTF_8, table, DblpXml.factory())

  private val Mueller: String = "M" + str(0xfc) + "ller"

  test("entity table: only single-character general entities; parameter entities ignored"):
    assertEquals(table.replacement("uuml"), Some("&#252;"))
    assertEquals(table.replacement("eacute"), Some("&#233;"))
    assertEquals(table.codePoints.size, 2)
    assertEquals(table.parameterEntitiesIgnored, 1)
    val refused = Vector(
      "<!ENTITY x SYSTEM \"file:///etc/passwd\">",
      "<!ENTITY x PUBLIC \"-//X//EN\" \"http://127.0.0.1:9/x\">",
      "<!ENTITY x \"<b>bold</b>\">",
      "<!ENTITY x \"&#65;\" NDATA gif>",
      "<!ENTITY x \"&#65;&#66;\">",
      "<!ENTITY x \"&#0;\">",
      "<!ENTITY x \"&#65;\">\n<!ENTITY x \"&#66;\">",
      "<!ENTITY a \"&#65;\">\n<!ENTITY b \"&#66;\">\n<!ENTITY c \"&#67;\">"
    )
    refused.foreach(d => assert(EntityTable.parse(d, 2).isLeft, s"accepted: $d"))

  test("entity table load: pinned SHA-256 and byte limit are enforced"):
    val bytes = Synth.EntityDtd.getBytes(UTF_8)
    assert(EntityTable.load(bytes, sha256Hex(bytes), 65536, 16).isRight)
    assert(EntityTable.load(bytes, "0" * 64, 65536, 16).isLeft, "wrong pinned hash")
    assert(EntityTable.load(bytes, sha256Hex(bytes), 16, 16).isLeft, "over maxDtdBytes")

  test("named entities from the table and numeric references resolve"):
    val r = rec(
      Vector(
        """<article key="e/1"><author>M&uuml;ller</author>""",
        "<title>T &#x1D518; &amp; x</title></article>"
      ).mkString
    )
    assertEquals(r.map(_.authors.map(_.name)), Right(Vector(Mueller)))
    assertEquals(r.map(_.title), Right(Some("T " + str(0x1d518) + " & x")))
    assertEquals(r.map(_.key), Right(Some("e/1")))

  test("undeclared entity, invalid character reference, DOCTYPE or ENTITY reject the record"):
    val bad = Vector(
      """<article key="e/2"><title>A &nosuch; B</title></article>""",
      """<article key="e/3"><title>A &#0; B</title></article>""",
      """<article key="e/4"><!DOCTYPE x><title>A</title></article>""",
      """<article key="e/5"><title>A<!ENTITY e "x"></title></article>"""
    )
    bad.foreach(d => assert(rec(d).isLeft, s"accepted: $d"))
    assert(rec(bad.head).swap.exists(_.contains("undeclared")), "names the undeclared entity")

  test("inline markup is flattened in order; newlines and CDATA text are kept"):
    val r = rec(
      Vector(
        """<article key="e/6"><title>On <i>k</i>-Means""",
        "\n  Clustering <sub><i>2</i></sub> <![CDATA[a < b]]>.</title></article>"
      ).mkString
    )
    assertEquals(r.map(_.title), Right(Some("On k-Means\n  Clustering 2 a < b.")))

  test("charset decoding is strict and explicit (ISO-8859-1 and UTF-8)"):
    val latin1 = Vector(
      """<article key="l/1"><author>""",
      Mueller,
      "</author><title>T</title></article>"
    ).mkString.getBytes(ISO_8859_1)
    val ok = DblpXml.parseRecord(latin1, ISO_8859_1, table, DblpXml.factory())
    assertEquals(ok.map(_.authors.map(_.name)), Right(Vector(Mueller)))
    val wrong = DblpXml.parseRecord(latin1, UTF_8, table, DblpXml.factory())
    assert(wrong.isLeft, "byte 0xFC is not valid UTF-8")
    val utf8 = rec(
      Vector(
        """<article key="u/1"><author>""",
        Mueller,
        "</author><title>T</title></article>"
      ).mkString
    )
    assertEquals(utf8.map(_.authors.map(_.name)), Right(Vector(Mueller)))

  test("prolog: the declaration must agree with the configured charset"):
    def head(s: String): Array[Byte] = s.getBytes(ISO_8859_1)
    val utf8 = head(Synth.prolog("UTF-8"))
    val latin1 = head(Synth.prolog("ISO-8859-1"))
    assert(DblpProlog.parse(utf8, 4096, UTF_8).isRight)
    assert(DblpProlog.parse(latin1, 4096, ISO_8859_1).isRight)
    assert(DblpProlog.parse(utf8, 4096, ISO_8859_1).isLeft, "declared UTF-8, configured Latin-1")
    assert(DblpProlog.parse(latin1, 4096, UTF_8).isLeft, "declared Latin-1, configured UTF-8")
    assert(DblpProlog.parse(head("<dblp>"), 4096, ISO_8859_1).isLeft, "Latin-1 needs a declaration")
    assert(DblpProlog.parse(head("<dblp>"), 4096, UTF_8).isRight, "UTF-8 may omit it")

  test("prolog: internal subsets and second DOCTYPEs are refused; SYSTEM ids only recorded"):
    val subset = "<?xml version=\"1.0\"?>\n<!DOCTYPE dblp [<!ENTITY x \"y\">]>\n<dblp>"
    assert(DblpProlog.parse(subset.getBytes(UTF_8), 4096, UTF_8).isLeft)
    val twice = "<!DOCTYPE dblp SYSTEM \"a.dtd\">\n<!DOCTYPE dblp SYSTEM \"b.dtd\">\n<dblp>"
    assert(DblpProlog.parse(twice.getBytes(UTF_8), 4096, UTF_8).isLeft)
    val remote = "<!DOCTYPE dblp SYSTEM \"http://127.0.0.1:9/dblp.dtd\">\n<dblp>"
    val info = DblpProlog.parse(remote.getBytes(UTF_8), 4096, UTF_8)
    assertEquals(info.map(_.doctypeSystemId), Right(Some("http://127.0.0.1:9/dblp.dtd")))

  test("hostile documents: no external retrieval, bounded expansion, no escaping exception"):
    val marker = "CANARY-P4-" + "XXE-7f3c"
    val dir = HtSupport.newTempDir("ht-canary-")
    val canary = dir.resolve("canary.txt")
    Files.writeString(canary, marker, UTF_8)
    def level(i: Int): String = s"""<!ENTITY l$i "${s"&l${i - 1};" * 10}">"""
    val laughs = Vector(
      """<!DOCTYPE article [<!ENTITY l0 "lol">""",
      (1 to 9).map(level).mkString,
      """]><article key="h/4"><title>&l9;</title></article>"""
    ).mkString
    val docs = Vector(
      Vector(
        s"""<!DOCTYPE article [<!ENTITY x SYSTEM "${canary.toUri}">]>""",
        """<article key="h/1"><title>&x;</title></article>"""
      ).mkString,
      Vector(
        """<!DOCTYPE article [<!ENTITY x SYSTEM "http://127.0.0.1:9/x">]>""",
        """<article key="h/2"><title>&x;</title></article>"""
      ).mkString,
      Vector(
        """<!DOCTYPE article SYSTEM "http://127.0.0.1:9/a.dtd">""",
        """<article key="h/3"><title>t</title></article>"""
      ).mkString,
      laughs
    )
    docs.foreach { d =>
      val t0 = System.nanoTime()
      val viaRecord = rec(d)
      val viaParser = DblpXml.parse(d, DblpXml.factory())
      val seconds = (System.nanoTime() - t0) / 1e9
      assert(viaRecord.isLeft, s"the record path must refuse a DOCTYPE: $d")
      assert(!viaParser.toString.contains(marker), "canary content was retrieved")
      assert(!viaParser.toString.contains("lollollol"), "entities were expanded")
      assert(seconds < 10.0, s"parse took $seconds s")
    }
