package scholarchain.hadooptests

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.hadooptests.HtSupport.{sha256Hex, slice}

// SYNTHETIC document with malformed record start tags (code-reviewer BLOCKING finding), each
// followed by well-formed records (even quote counts). Specified scanner rule (code-reviewer, as
// relayed by the orchestrator): a '<' that begins a RECORD START tag is never part of a start
// tag, so a record whose start tag is still open there ends right before that record start and
// is Truncated. A '<' that does not begin a record start (for example `<i`) does not end the
// record; such a record is a Record chunk and the XML parser rejects it later. Every later record
// is emitted exactly once at every split. Hand-specified chunks:
//   x/1  `<article key="x/1><title>T</title></article>` (unbalanced quote): Truncated, from its
//        start to the start of g/1;
//   x/2  `<inproceedings key="x/2" note="` + `<article x"><title>T</title></inproceedings>`: the
//        quoted value contains the record start `<article ` (a start by the byte rule), so x/2 is
//        Truncated right before it, and that inner `<article x"...` start tag is itself malformed
//        (its quote never closes before a '<'): Truncated up to the start of g/3;
//   x/3  `<incollection key="x/3" note="<i>x"><title>T</title></incollection>` ('<i' inside a
//        quoted value is not a record start): the quote closes, the tag closes and the record
//        ends at `</incollection>`, so it is ONE Record chunk (its own span, newline excluded);
//        the pipeline rejects it as UNPARSEABLE_RECORD (not a truncated record);
//   g/1..g/6 well-formed: one Record each.
object MalformedStartTags:
  type Row = (String, Long, Long, String)

  // `malformed`: the chunks of x/1, x/2 (outer and inner) and x/3, which J01 must reject.
  final case class Built(
      doc: Array[Byte],
      prologEnd: Long,
      expected: Vector[Row],
      malformed: Vector[Row]
  )

  val GoodKeys: Vector[String] = Vector("g/1", "g/2", "g/3", "g/4", "g/5", "g/6")

  private def good(n: Int): String =
    Synth.article(s"g/$n", Seq(s"Good Author $n"), s"Fine Record $n.", "2020")

  lazy val fixture: Built =
    val b = DocBuilder(UTF_8)
    b.text(Synth.prolog("UTF-8"))
    val prologEnd = b.pos
    b.text("\n")
    val x1 = b.record("x1", """<article key="x/1><title>T</title></article>""")
    val g1 = b.record("g1", good(1))
    val g2 = b.record("g2", good(2))
    val x2a = b.mark("x2a", """<inproceedings key="x/2" note="""")
    val x2b = b.record("x2b", """<article x"><title>T</title></inproceedings>""")
    val g3 = b.record("g3", good(3))
    val g4 = b.record("g4", good(4))
    val x3 = b.record(
      "x3",
      """<incollection key="x/3" note="<i>x"><title>T</title></incollection>"""
    )
    val g5 = b.record("g5", good(5))
    val g6 = b.record("g6", good(6))
    b.text(Synth.Epilog)
    val doc = b.result
    def row(kind: String, offset: Long, length: Long): Row =
      (kind, offset, length, sha256Hex(slice(doc, offset, length)))
    def rec(s: Span): Row = row("Record", s.offset, s.length)
    val t1 = row("Truncated", x1.offset, g1.offset - x1.offset)
    val t2a = row("Truncated", x2a.offset, x2a.length)
    val t2b = row("Truncated", x2b.offset, g3.offset - x2b.offset)
    val r3 = rec(x3)
    val expected = Vector(t1, rec(g1), rec(g2), t2a, t2b, rec(g3), rec(g4), r3, rec(g5), rec(g6))
    Built(doc, prologEnd, expected, Vector(t1, t2a, t2b, r3))
