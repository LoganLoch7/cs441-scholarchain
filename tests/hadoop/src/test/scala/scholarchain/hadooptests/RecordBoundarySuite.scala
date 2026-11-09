package scholarchain.hadooptests

import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}

import scholarchain.hadoop.io.{Chunk, DblpProlog, DblpRecordScanner, PrologInfo, ScannerLimits}
import scholarchain.hadooptests.HtSupport.{hex, sha256Hex, slice, str}

// Record boundaries of DblpRecordScanner at EVERY split offset (SYNTHETIC documents).
// Expected chunks (kind, offset, length, SHA-256) come from the generator's own spans.
class RecordBoundarySuite extends munit.FunSuite:

  private val Limits =
    ScannerLimits(maxRecordBytes = 65536, maxGapBytes = 4096, excerptBytes = 256)

  // (kind, offset, length, sha256) of one chunk
  private type Row = (String, Long, Long, String)

  private def scan(
      doc: Array[Byte],
      start: Int,
      end: Int,
      prologEnd: Long,
      l: ScannerLimits
  ): Vector[Chunk] =
    val in = new ByteArrayInputStream(doc, start, doc.length - start)
    val s = new DblpRecordScanner(in, start.toLong, end.toLong, prologEnd, l)
    Iterator.continually(s.next()).takeWhile(_.isDefined).flatten.toVector

  private def rows(cs: Vector[Chunk]): Vector[Row] =
    cs.map(c => (c.kind.toString, c.offset, c.length, c.sha256))

  private def row(doc: Array[Byte], kind: String, offset: Long, length: Long): Row =
    (kind, offset, length, sha256Hex(slice(doc, offset, length)))

  private def spanRow(doc: Array[Byte], kind: String, s: Span): Row =
    row(doc, kind, s.offset, s.length)

  private final case class Fixture(doc: Array[Byte], prologEnd: Long, expected: Vector[Row])

  // The main boundary document. Traps, in order:
  //   r1 multiline title with inline markup and a multibyte character;
  //   r2 a quoted '>' in an attribute, <booktitle> and <dataset> look-alikes, `</name >`;
  //   a complete comment (benign gap); r3 an unselected www record; r4 a <data> record;
  //   a start tag inside an unterminated-looking comment (visible Gap + Truncated chunks);
  //   r5 an end tag inside CDATA (Record cut at the first end tag, the rest a visible Gap).
  private def mainDoc(cs: Charset, title: String): Fixture =
    val b = DocBuilder(cs)
    b.text(Synth.prolog(cs.name))
    val prologEnd = b.pos
    b.text("\n")
    val r1 = b.record(
      "r1",
      s"""<article key="s/1"><author>A One</author><title>$title</title></article>"""
    )
    val r2 = b.mark(
      "r2",
      Vector(
        """<inproceedings key="s/2" note="a>b"><author>B Two</author><title>T2</title>""",
        "<booktitle>Proc</booktitle><dataset>z</dataset></inproceedings >"
      ).mkString
    )
    b.text("\n<!-- a benign comment -->\n")
    val r3 = b.record(
      "r3",
      """<www key="homepages/s3"><author>C Three</author><title>Home</title></www>"""
    )
    val r4 = b.mark("r4", """<data key="s/4"><title>D</title></data>""")
    b.text("\n<!-- ")
    val inner = b.mark("inner", "<article key=\"s/c\"> -->\n")
    val r5a = b.mark("r5a", """<article key="s/5"><title><![CDATA[x</article>""")
    val r5b = b.mark("r5b", "y]]></title></article>\n")
    val r6 = b.mark("r6", """<article key="s/6"><title>F</title></article>""")
    b.text("\n")
    b.text(Synth.Epilog)
    val doc = b.result
    val expected = Vector(
      spanRow(doc, "Record", r1),
      spanRow(doc, "Record", r2),
      spanRow(doc, "Record", r3),
      spanRow(doc, "Record", r4),
      row(doc, "Gap", r4.end, inner.offset - r4.end),
      spanRow(doc, "Truncated", inner),
      spanRow(doc, "Record", r5a),
      spanRow(doc, "Gap", r5b),
      spanRow(doc, "Record", r6)
    )
    Fixture(doc, prologEnd, expected)

  private val utf8Title: String = "Caf" + str(0xe9) + "\n  <i>x</i> " + str(0x1f600)
  private val latin1Title: String = "Caf" + str(0xe9) + "\n  <i>x</i> " + str(0xfc)

  private def assertEverySplit(f: Fixture, l: ScannerLimits): Unit =
    val n = f.doc.length
    assertEquals(rows(scan(f.doc, 0, n, f.prologEnd, l)), f.expected, "one split")
    (1 until n).foreach { k =>
      val obtained = rows(scan(f.doc, 0, k, f.prologEnd, l) ++ scan(f.doc, k, n, f.prologEnd, l))
      assertEquals(obtained, f.expected, s"two splits cut at byte $k")
    }

  test("generator bytes of non-ASCII fixtures are pinned (UTF-8 and ISO-8859-1)"):
    assertEquals(hex(str(0xe9).getBytes(UTF_8)), "c3a9")
    assertEquals(hex(str(0x1f600).getBytes(UTF_8)), "f09f9880")
    assertEquals(hex(str(0x1d518).getBytes(UTF_8)), "f09d9498")
    assertEquals(hex(str(0x301).getBytes(UTF_8)), "cc81")
    assertEquals(hex(str(0x200f).getBytes(UTF_8)), "e2808f")
    assertEquals(hex(str(0x5d3).getBytes(UTF_8)), "d793")
    assertEquals(hex(str(0xe9, 0xfc).getBytes(ISO_8859_1)), "e9fc")

  test("the prolog ends exactly after the <dblp> start tag; SYSTEM id recorded"):
    val f = mainDoc(UTF_8, utf8Title)
    assertEquals(
      DblpProlog.parse(f.doc, 4096, UTF_8),
      Right(PrologInfo(f.prologEnd, Some("UTF-8"), Some("dblp.dtd"), false))
    )

  test("UTF-8: every two-way split yields exactly the expected chunks, once each"):
    assertEverySplit(mainDoc(UTF_8, utf8Title), Limits)

  test("ISO-8859-1: every two-way split yields exactly the expected chunks, once each"):
    assertEverySplit(mainDoc(ISO_8859_1, latin1Title), Limits)

  test("three-way splits (sampled cut pairs) yield exactly the expected chunks"):
    val f = mainDoc(UTF_8, utf8Title)
    val n = f.doc.length
    for
      k1 <- 1 until n by 13
      k2 <- (k1 + 1) until n by 17
    do
      val obtained = rows(
        scan(f.doc, 0, k1, f.prologEnd, Limits) ++
          scan(f.doc, k1, k2, f.prologEnd, Limits) ++
          scan(f.doc, k2, n, f.prologEnd, Limits)
      )
      assertEquals(obtained, f.expected, s"three splits cut at bytes $k1 and $k2")

  test("malformed start tags (unbalanced quote; '<' in a quoted value) at every 2-way split"):
    val f = MalformedStartTags.fixture
    assertEverySplit(Fixture(f.doc, f.prologEnd, f.expected), Limits)

  test("malformed start tags: sampled 3-way splits yield every later record exactly once"):
    val m = MalformedStartTags.fixture
    val f = Fixture(m.doc, m.prologEnd, m.expected)
    val n = f.doc.length
    for
      k1 <- 1 until n by 11
      k2 <- (k1 + 1) until n by 7
    do
      val obtained = rows(
        scan(f.doc, 0, k1, f.prologEnd, Limits) ++
          scan(f.doc, k1, k2, f.prologEnd, Limits) ++
          scan(f.doc, k2, n, f.prologEnd, Limits)
      )
      assertEquals(obtained, f.expected, s"three splits cut at bytes $k1 and $k2")

  test("a final record without an end tag is Truncated at end of file, at every split"):
    val b = DocBuilder(UTF_8)
    b.text(Synth.prolog("UTF-8"))
    val prologEnd = b.pos
    b.text("\n")
    val r1 = b.record("r1", Synth.article("e/1", Seq("A One"), "Kept.", "2020"))
    val r2 = b.mark("r2", """<article key="e/2"><author>B Two</author><title>Cut""")
    val doc = b.result
    val expected = Vector(spanRow(doc, "Record", r1), spanRow(doc, "Truncated", r2))
    assertEverySplit(Fixture(doc, prologEnd, expected), Limits)

  test("a record over maxRecordBytes is one Oversize chunk with its full length and hash"):
    val small = ScannerLimits(maxRecordBytes = 64, maxGapBytes = 4096, excerptBytes = 16)
    val b = DocBuilder(UTF_8)
    b.text(Synth.prolog("UTF-8"))
    val prologEnd = b.pos
    b.text("\n")
    val big = b.record("big", s"""<article key="o/1"><title>${"x" * 300}</title></article>""")
    val ok = b.record("ok", """<data key="o/2"></data>""")
    b.text(Synth.Epilog)
    val doc = b.result
    val expected = Vector(spanRow(doc, "Oversize", big), spanRow(doc, "Record", ok))
    assertEverySplit(Fixture(doc, prologEnd, expected), small)
    val first = scan(doc, 0, doc.length, prologEnd, small).head
    assert(first.bytes.length <= 16, s"excerpt of ${first.bytes.length} bytes")
    assert(first.complete, "the oversize record had an end tag")

  test("a UTF-8 byte order mark without declaration: prolog accepted, splits consistent"):
    val b = DocBuilder(UTF_8)
    b.raw(Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte))
    b.text("<dblp>")
    val prologEnd = b.pos
    b.text("\n")
    val r1 = b.record("r1", Synth.article("b/1", Seq("A One"), "BOM.", "2020"))
    b.text(Synth.Epilog)
    val doc = b.result
    assertEquals(prologEnd, 9L)
    assertEquals(DblpProlog.parse(doc, 4096, UTF_8), Right(PrologInfo(9L, None, None, true)))
    assert(DblpProlog.parse(doc, 4096, ISO_8859_1).isLeft, "a BOM in an ISO-8859-1 input")
    assertEverySplit(Fixture(doc, prologEnd, Vector(spanRow(doc, "Record", r1))), Limits)
