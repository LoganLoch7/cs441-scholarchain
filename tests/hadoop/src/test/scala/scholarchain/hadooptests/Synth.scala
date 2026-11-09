package scholarchain.hadooptests

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.NoSuchElementException

import scala.collection.mutable.ArrayBuffer

// SYNTHETIC ScholarChain test fixtures. Nothing produced here is DBLP data: the documents only
// imitate the DBLP XML shape (datasets/schemas/dblp.md) so that boundary, encoding and safety
// behaviour can be tested with hand-specified expectations.

// A labelled byte range of a generated document.
final case class Span(label: String, offset: Long, length: Long):
  def end: Long = offset + length

// Appends text in one charset and records where each labelled piece starts and ends, so that
// expected offsets, lengths and hashes come from the generator, never from production code.
final class DocBuilder(charset: Charset):
  private val out = new ByteArrayOutputStream()
  private val spans = ArrayBuffer.empty[Span]

  def pos: Long = out.size.toLong

  def raw(b: Array[Byte]): Unit = out.write(b, 0, b.length)

  def text(s: String): Unit = raw(s.getBytes(charset))

  def markBytes(label: String, b: Array[Byte]): Span =
    val sp = Span(label, pos, b.length.toLong)
    raw(b)
    spans += sp
    sp

  def mark(label: String, s: String): Span = markBytes(label, s.getBytes(charset))

  // A record followed by the newline separator (not part of the record span).
  def record(label: String, s: String): Span =
    val sp = mark(label, s)
    text("\n")
    sp

  def span(label: String): Span =
    spans.find(_.label == label).getOrElse(throw NoSuchElementException(label))

  def result: Array[Byte] = out.toByteArray

object Synth:
  // XML declaration, DOCTYPE with a SYSTEM id (never fetched) and the <dblp> root start tag.
  // The returned text ends exactly after the root start tag's '>' (the prolog end offset).
  def prolog(encoding: String): String =
    Vector(
      s"""<?xml version="1.0" encoding="$encoding"?>""",
      "\n",
      """<!DOCTYPE dblp SYSTEM "dblp.dtd">""",
      "\n",
      "<dblp>"
    ).mkString

  val Epilog = "</dblp>\n"

  def authors(names: Seq[String]): String = names.map(n => s"<author>$n</author>").mkString

  def article(key: String, names: Seq[String], title: String, year: String): String =
    Vector(
      s"""<article key="$key" mdate="2020-01-01">""",
      authors(names),
      s"<title>$title</title>",
      s"<year>$year</year>",
      "</article>"
    ).mkString

  def articleNoYear(key: String, names: Seq[String], title: String): String =
    Vector(
      s"""<article key="$key" mdate="2020-01-01">""",
      authors(names),
      s"<title>$title</title>",
      "</article>"
    ).mkString

  // The synthetic pinned entity table: two character entities, one parameter entity (ignored)
  // and a comment. Its SHA-256 is computed from these bytes by the test that writes it.
  val EntityDtd: String =
    Vector(
      "<!-- SYNTHETIC entity table for scholarchain.hadooptests (not dblp.dtd) -->\n",
      "<!ENTITY % ignoredParam \"x\">\n",
      "<!ENTITY uuml \"&#252;\">\n",
      "<!ENTITY eacute \"&#233;\">\n"
    ).mkString
