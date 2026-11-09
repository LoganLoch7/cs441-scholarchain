package scholarchain.hadoop.dblp

import java.nio.charset.StandardCharsets.{ISO_8859_1, US_ASCII, UTF_8}

import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.TestSupport.{cp, scanSplits}

class DblpXmlSuite extends munit.FunSuite:

  private val table = EntityTable
    .load(
      TestSupport.bytes(TestSupport.fixture("synthetic-entities.dtd")),
      TestSupport.SyntheticDtdSha256,
      1 << 20,
      4096
    )
    .fold(e => throw IllegalStateException(e), identity)

  private val factory = DblpXml.factory()

  private lazy val basic: Vector[DblpRawRecord] =
    scanSplits(TestSupport.bytes(TestSupport.fixture("basic.xml")), Nil).map { c =>
      DblpXml.parseRecord(c.bytes, ISO_8859_1, table, factory).fold(e => fail(e), identity)
    }

  test("the factory is the JDK's built-in StAX implementation"):
    val name = factory.getClass.getName
    assert(name.startsWith("com.sun.xml.internal.stream."), name)

  test("record attributes, ordered authors, ORCID attribute, ee links and entity text"):
    val a = basic(0)
    assertEquals(a.recordType, "article")
    assertEquals(a.key, Some("journals/synth/Alpha24"))
    assertEquals(a.mdate, Some("2024-01-01"))
    assertEquals(
      a.authors,
      Vector(
        DblpAuthorRaw("Ada J" + cp(0xfc) + "rgens", Some("0000-0002-1825-0097")),
        DblpAuthorRaw("Bo Example 0001")
      )
    )
    assertEquals(a.title, Some("Graph Based Collaboration: A Study."))
    assertEquals(a.year, Some("2024"))
    assertEquals(a.venueText, Some("Synthetic Journal"))
    assertEquals(
      a.ee,
      Vector("https://doi.org/10.1234/EXAMPLE.1", "https://arxiv.org/abs/2401.01234")
    )

  test("multiline titles keep their newline; inline markup is flattened in order"):
    val b = basic(1)
    assertEquals(b.title, Some("Multi\nline title with H2O and " + cp(0xe9) + "t" + cp(0xe9) + "."))
    assertEquals(b.authors.map(_.name), Vector("Cy Sample", "Di Sample", "Ed Sample"))
    assertEquals(b.venueText, Some("SYNTH"))

  test("editors are not authors; missing and malformed years are kept raw"):
    assertEquals(basic(2).authors, Vector.empty)
    assertEquals(basic(2).editors.map(_.name), Vector("Ed Itor"))
    assertEquals(basic(4).year, None)
    assertEquals(basic(5).year, Some("21"))

  test("decimal and non-BMP hexadecimal character references"):
    val d = basic(5)
    assertEquals(d.authors.map(_.name), Vector("Gil " + cp(0x1d49c) + "rrow"))
    assertEquals(d.title, Some("Supplementary " + cp(0xfc) + " characters."))
    assertEquals(d.publtype, Some("informal"))

  test("an undeclared entity is refused"):
    val rec = "<article key=\"k\"><title>&nosuch;</title></article>".getBytes(US_ASCII)
    val e = DblpXml.parseRecord(rec, ISO_8859_1, table, factory)
    assert(e.left.exists(_.contains("undeclared entity")), e)

  test("DOCTYPE or ENTITY declarations inside a record are refused before parsing"):
    val rec =
      "<article key=\"k\"><title>Has <!DOCTYPE x> inside.</title></article>".getBytes(US_ASCII)
    assert(DblpXml.parseRecord(rec, ISO_8859_1, table, factory).left.exists(_.contains("DOCTYPE")))
    val rec2 =
      "<article key=\"k\"><!ENTITY x \"&#65;\"><title>T</title></article>".getBytes(US_ASCII)
    assert(DblpXml.parseRecord(rec2, ISO_8859_1, table, factory).isLeft)

  test("even when handed directly to the parser, an external entity is never resolved"):
    val docs = Vector(
      "<!DOCTYPE r [<!ENTITY x SYSTEM \"http://127.0.0.1:9/never\">]><r><title>&x;</title></r>",
      "<!DOCTYPE r [<!ENTITY x SYSTEM \"file:///etc/hostname\">]><r><title>&x;</title></r>",
      "<!DOCTYPE r SYSTEM \"http://127.0.0.1:9/never.dtd\"><r><title>T&uuml;</title></r>"
    )
    docs.foreach(d => assert(DblpXml.parse(d, factory).isLeft, d))

  test("entities inside comments and CDATA are not substituted"):
    val s = "<a><!-- &nosuch; --><![CDATA[&nosuch;]]>&uuml;</a>"
    assertEquals(
      DblpXml.substituteEntities(s, table),
      Right("<a><!-- &nosuch; --><![CDATA[&nosuch;]]>&#252;</a>")
    )

  test("strict decoding: malformed UTF-8 bytes are refused"):
    val bad = Array(0x3c.toByte, 0x61.toByte, 0x3e.toByte, 0xc3.toByte, 0x28.toByte)
    assert(DblpXml.decode(bad, UTF_8).isLeft)

  test("text directly inside a record element is refused"):
    assert(DblpXml.parse("<article key=\"k\">loose<title>T</title></article>", factory).isLeft)
