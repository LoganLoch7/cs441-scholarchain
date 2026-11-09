package scholarchain.hadoop.io

import java.nio.charset.StandardCharsets.{ISO_8859_1, US_ASCII, UTF_16, UTF_8}

import scholarchain.hadoop.TestSupport

class DblpPrologSuite extends munit.FunSuite:

  private def parse(s: String, cs: java.nio.charset.Charset = ISO_8859_1) =
    DblpProlog.parse(s.getBytes(US_ASCII), 65536, cs)

  test("basic.xml: declaration, comment and external DOCTYPE; records start after <dblp>"):
    val data = TestSupport.bytes(TestSupport.fixture("basic.xml"))
    val info = DblpProlog.parse(data, 65536, ISO_8859_1).fold(e => fail(e), identity)
    assertEquals(info.declaredEncoding, Some("ISO-8859-1"))
    assertEquals(info.doctypeSystemId, Some("dblp.dtd"))
    assert(!info.byteOrderMark)
    val before = new String(data, 0, info.endOffset.toInt, ISO_8859_1)
    assert(before.endsWith("<dblp>"), before)

  test("the declared encoding must equal the configured charset"):
    assert(parse("<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><dblp>").isRight)
    assert(parse("<?xml version=\"1.0\" encoding=\"latin1\"?><dblp>").isRight, "a charset alias")
    val e = parse("<?xml version=\"1.0\" encoding=\"UTF-8\"?><dblp>")
    assert(e.left.exists(_.contains("differs from the configured")), e)

  test("ISO-8859-1 input without a declaration is refused; UTF-8 may omit it"):
    assert(parse("<dblp>").left.exists(_.contains("must declare")))
    assertEquals(parse("<dblp>", UTF_8).map(_.endOffset), Right(6L))

  test("an internal DTD subset is refused before any record"):
    val data = TestSupport.bytes(TestSupport.fixture("hostile-internal-subset.xml"))
    val e = DblpProlog.parse(data, 65536, ISO_8859_1)
    assert(e.left.exists(_.contains("internal DTD subset")), e)

  test("a UTF-8 byte order mark is accepted only for UTF-8"):
    val bom = Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte) ++ "<dblp>".getBytes(US_ASCII)
    assertEquals(DblpProlog.parse(bom, 65536, UTF_8).map(_.endOffset), Right(9L))
    assert(DblpProlog.parse(bom, 65536, ISO_8859_1).isLeft)

  test("non-ASCII-compatible charsets and over-long prologs are refused"):
    assert(parse("<dblp>", UTF_16).left.exists(_.contains("not supported")))
    val long =
      "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>" + "<!-- " + ("x" * 100) + " -->" + "<dblp>"
    assert(DblpProlog.parse(long.getBytes(US_ASCII), 64, ISO_8859_1).isLeft)

  test("unexpected prolog content is refused"):
    assert(parse("<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><other>").isLeft)
