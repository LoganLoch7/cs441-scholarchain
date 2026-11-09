package scholarchain.hadoop.io

import java.nio.charset.StandardCharsets.{ISO_8859_1, US_ASCII, UTF_8}

import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.TestSupport.{cp, scanSplits, view}

class DblpRecordScannerSuite extends munit.FunSuite:

  private def kinds(cs: Vector[Chunk]): Vector[(ChunkKind, String)] = cs.map(c => c.kind -> c.name)

  private def assertEverySplitAgrees(data: Array[Byte], charset: java.nio.charset.Charset): Unit =
    val whole = scanSplits(data, Nil, charset).map(view)
    (0 to data.length).foreach { s =>
      val split = scanSplits(data, Seq(s.toLong), charset).map(view)
      assertEquals(split, whole, s"two splits at byte $s")
    }

  test("basic.xml: the six top-level records, in order; <booktitle>, <i>, <sub> are not starts"):
    val data = TestSupport.bytes(TestSupport.fixture("basic.xml"))
    val cs = scanSplits(data, Nil)
    assertEquals(
      kinds(cs),
      Vector(
        ChunkKind.Record -> "article",
        ChunkKind.Record -> "inproceedings",
        ChunkKind.Record -> "proceedings",
        ChunkKind.Record -> "www",
        ChunkKind.Record -> "phdthesis",
        ChunkKind.Record -> "article"
      )
    )
    cs.foreach { c =>
      val text = new String(c.bytes, ISO_8859_1)
      assert(text.startsWith("<" + c.name), text)
      assert(text.endsWith("</" + c.name + ">"), text)
      assertEquals(c.length, c.bytes.length.toLong)
    }

  test("basic.xml: every two-way split yields exactly the single-split chunks"):
    assertEverySplitAgrees(TestSupport.bytes(TestSupport.fixture("basic.xml")), ISO_8859_1)

  test("basic.xml: three-way splits agree too (sampled cut pairs)"):
    val data = TestSupport.bytes(TestSupport.fixture("basic.xml"))
    val whole = scanSplits(data, Nil).map(view)
    for
      a <- 0 to data.length by 7
      b <- a to data.length by 13
    do assertEquals(scanSplits(data, Seq(a.toLong, b.toLong)).map(view), whole, s"cuts $a,$b")

  test("defects.xml: stray text is one Gap, the record without an end tag is Truncated"):
    val data = TestSupport.bytes(TestSupport.fixture("defects.xml"))
    val cs = scanSplits(data, Nil)
    assertEquals(
      kinds(cs),
      Vector.fill(9)(ChunkKind.Record -> "article") ++ Vector(
        ChunkKind.Gap -> "",
        ChunkKind.Record -> "article",
        ChunkKind.Record -> "article",
        ChunkKind.Truncated -> "article"
      )
    )
    val gap = new String(cs(9).bytes, ISO_8859_1)
    assert(gap.contains("stray text between records"), gap)
    assertEverySplitAgrees(data, ISO_8859_1)

  test("a record start inside a comment is a start for every split (consistent, then rejected)"):
    val doc =
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n<!-- <article key=\"ghost\"> -->\n" +
        "<article key=\"real\"><title>T</title></article>\n</dblp>\n"
    val data = doc.getBytes(US_ASCII)
    val cs = scanSplits(data, Nil, UTF_8)
    assertEquals(
      kinds(cs),
      Vector(ChunkKind.Gap -> "", ChunkKind.Truncated -> "article", ChunkKind.Record -> "article")
    )
    assertEverySplitAgrees(data, UTF_8)

  test("an end tag inside CDATA ends the record early; the rest becomes a Gap"):
    val doc =
      "<dblp>\n<article key=\"c\"><title><![CDATA[a </article> b]]></title></article>\n</dblp>\n"
    val data = doc.getBytes(US_ASCII)
    val cs = scanSplits(data, Nil, UTF_8)
    assertEquals(kinds(cs), Vector(ChunkKind.Record -> "article", ChunkKind.Gap -> ""))
    assertEquals(
      new String(cs.head.bytes, US_ASCII),
      "<article key=\"c\"><title><![CDATA[a </article>"
    )
    assertEverySplitAgrees(data, UTF_8)

  test("an oversize record keeps its full length and hash but only an excerpt"):
    val title = "x" * 200
    val doc = s"<dblp>\n<article key=\"big\"><title>$title</title></article>\n</dblp>\n"
    val data = doc.getBytes(US_ASCII)
    val limits = ScannerLimits(maxRecordBytes = 64, maxGapBytes = 4096, excerptBytes = 16)
    val cs = scanSplits(data, Nil, UTF_8, limits)
    assertEquals(kinds(cs), Vector(ChunkKind.Oversize -> "article"))
    val record = s"<article key=\"big\"><title>$title</title></article>"
    assertEquals(cs.head.length, record.length.toLong)
    assertEquals(cs.head.bytes.length, 16)
    assert(cs.head.complete)
    assertEquals(cs.head.sha256, scholarchain.core.id.Hashing.sha256Hex(record.getBytes(US_ASCII)))

  test("a record cut off by the end of the file is Truncated"):
    val data = "<dblp>\n<article key=\"t\"><title>T</title>".getBytes(US_ASCII)
    assertEquals(kinds(scanSplits(data, Nil, UTF_8)), Vector(ChunkKind.Truncated -> "article"))

  test("self-closing records and '>' inside quoted attributes"):
    val doc = "<dblp>\n<www key=\"x\"/>\n<article key=\"a>b\"><title>T</title></article>\n</dblp>"
    val data = doc.getBytes(US_ASCII)
    val cs = scanSplits(data, Nil, UTF_8)
    assertEquals(kinds(cs), Vector(ChunkKind.Record -> "www", ChunkKind.Record -> "article"))
    assertEquals(
      new String(cs(1).bytes, US_ASCII),
      "<article key=\"a>b\"><title>T</title></article>"
    )
    assertEverySplitAgrees(data, UTF_8)

  test("UTF-8 multibyte characters at every split position stay inside one record"):
    val title = "T" + cp(0xe9) + cp(0x4e2d) + cp(0x1d49c) + "e" + cp(0xfc) + cp(0x1f600)
    val records = (1 to 4).map(i => s"<article key=\"k$i\"><title>$title$i</title></article>")
    val head = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n"
    val doc = head + records.mkString("\n") + "\n</dblp>\n"
    val data = doc.getBytes(UTF_8)
    val cs = scanSplits(data, Nil, UTF_8)
    assertEquals(cs.size, 4)
    cs.zipWithIndex.foreach { (c, i) =>
      assertEquals(new String(c.bytes, UTF_8), records(i))
    }
    assertEverySplitAgrees(data, UTF_8)

  test("raw ISO-8859-1 bytes are segmented and kept byte-exact"):
    val head = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>\n<dblp>\n".getBytes(US_ASCII)
    val rec =
      "<article>J".getBytes(US_ASCII) ++ Array(0xfc.toByte) ++ "</article>".getBytes(US_ASCII)
    val data = head ++ rec ++ "\n</dblp>\n".getBytes(US_ASCII)
    val cs = scanSplits(data, Nil, ISO_8859_1)
    assertEquals(cs.size, 1)
    assertEquals(cs.head.bytes.toVector, rec.toVector)
    assertEquals(new String(cs.head.bytes, ISO_8859_1), "<article>J" + cp(0xfc) + "</article>")
    assertEverySplitAgrees(data, ISO_8859_1)

  // An unbalanced quote leaves the first start tag open; the next record start truncates it
  // (code-reviewer finding), so the following record survives in every split.
  test("an unbalanced quote in a start tag truncates at the next record start, every split"):
    val doc = "<dblp>\n<article key=\"a><title>T</title></article>\n" +
      "<article key=\"b\"><title>U</title></article>\n</dblp>\n"
    val data = doc.getBytes(US_ASCII)
    val cs = scanSplits(data, Nil, UTF_8)
    assertEquals(kinds(cs), Vector(ChunkKind.Truncated -> "article", ChunkKind.Record -> "article"))
    assertEquals(
      new String(cs(1).bytes, US_ASCII),
      "<article key=\"b\"><title>U</title></article>"
    )
    assertEverySplitAgrees(data, UTF_8)

  // '<' is never legal inside a start tag, quoted or not: `note="<article x"` contains a record
  // start, so the scan yields two truncated fragments and then the intact second record.
  test("a record start inside a quoted attribute value truncates, every split"):
    val doc = "<dblp>\n<article note=\"<article x\"><title>T</title></article>\n" +
      "<article key=\"b\"><title>U</title></article>\n</dblp>\n"
    val data = doc.getBytes(US_ASCII)
    val cs = scanSplits(data, Nil, UTF_8)
    assertEquals(
      kinds(cs),
      Vector(
        ChunkKind.Truncated -> "article",
        ChunkKind.Truncated -> "article",
        ChunkKind.Record -> "article"
      )
    )
    assertEquals(new String(cs.head.bytes, US_ASCII), "<article note=\"")
    assertEquals(
      new String(cs(2).bytes, US_ASCII),
      "<article key=\"b\"><title>U</title></article>"
    )
    assertEverySplitAgrees(data, UTF_8)

  test("benign gaps: whitespace, complete comments and </dblp> only"):
    assert(DblpRecordScanner.benignGap(" \n\t<!-- c -->\n</dblp >\n".getBytes(US_ASCII)))
    assert(!DblpRecordScanner.benignGap("x".getBytes(US_ASCII)))
    assert(!DblpRecordScanner.benignGap("<!-- open".getBytes(US_ASCII)))
    assert(!DblpRecordScanner.benignGap("<foo/>".getBytes(US_ASCII)))
