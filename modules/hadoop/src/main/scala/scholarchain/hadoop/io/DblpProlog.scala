package scholarchain.hadoop.io

import java.io.InputStream
import java.nio.charset.{Charset, StandardCharsets}

import scala.util.Try

/** The prolog of a DBLP XML file: everything up to and including the `<dblp ...>` root start tag.
  *
  * @param endOffset
  *   byte offset just after the root start tag (records are scanned from here)
  * @param declaredEncoding
  *   the `encoding` of the XML declaration, as written, if present
  * @param doctypeSystemId
  *   the SYSTEM identifier of the DOCTYPE, if present. It is recorded, never resolved.
  */
final case class PrologInfo(
    endOffset: Long,
    declaredEncoding: Option[String],
    doctypeSystemId: Option[String],
    byteOrderMark: Boolean
)

/** Strict prolog reader. The configured charset is explicit per input; the declaration must agree
  * with it. An internal DTD subset is refused (it could redefine entities), and no DTD is ever
  * loaded. Only ASCII-compatible charsets are accepted (see [[DblpRecordScanner]]).
  */
object DblpProlog:
  val SupportedCharsets: Set[Charset] =
    Set(StandardCharsets.ISO_8859_1, StandardCharsets.UTF_8, StandardCharsets.US_ASCII)

  private val EncodingAttr = """encoding\s*=\s*["']([A-Za-z][A-Za-z0-9._-]*)["']""".r.unanchored
  private val SystemId = """^<!DOCTYPE\s+dblp\s+SYSTEM\s+["']([^"']*)["']\s*>$""".r

  def read(in: InputStream, maxPrologBytes: Int, charset: Charset): Either[String, PrologInfo] =
    val head = in.readNBytes(maxPrologBytes + 1)
    parse(head, maxPrologBytes, charset)

  def parse(head: Array[Byte], maxPrologBytes: Int, charset: Charset): Either[String, PrologInfo] =
    if !SupportedCharsets.contains(charset) then
      Left(s"charset ${charset.name} is not supported (ASCII-compatible charsets only)")
    else
      // ISO-8859-1 maps bytes 1:1 to chars, so string indices are byte offsets
      val s =
        new String(head, 0, math.min(head.length, maxPrologBytes), StandardCharsets.ISO_8859_1)
      val bom = head.length >= 3 && (head(0) & 0xff) == 0xef && (head(1) & 0xff) == 0xbb &&
        (head(2) & 0xff) == 0xbf
      if bom && charset != StandardCharsets.UTF_8 then
        Left(s"UTF-8 byte order mark in an input configured as ${charset.name}")
      else
        val i0 = if bom then 3 else 0
        declaration(s, i0, charset).flatMap((declared, i1) => rest(s, i1, declared, bom))

  private def declaration(
      s: String,
      i: Int,
      charset: Charset
  ): Either[String, (Option[String], Int)] =
    if s.startsWith("<?xml", i) then
      val close = s.indexOf("?>", i)
      if close < 0 then Left("unterminated XML declaration (or prolog longer than the limit)")
      else
        val decl = s.substring(i, close)
        decl match
          case EncodingAttr(enc) =>
            val same = Try(Charset.forName(enc)).toOption.contains(charset)
            if same then Right((Some(enc), close + 2))
            else Left(s"declared encoding '$enc' differs from the configured ${charset.name}")
          case _ =>
            if charset == StandardCharsets.UTF_8 then Right((None, close + 2))
            else Left(s"no encoding in the XML declaration; ${charset.name} input must declare it")
    else if charset == StandardCharsets.UTF_8 then Right((None, i))
    else Left(s"no XML declaration; ${charset.name} input must declare its encoding")

  private def rest(
      s: String,
      start: Int,
      declared: Option[String],
      bom: Boolean
  ): Either[String, PrologInfo] =
    var i = start
    var doctype: Option[String] = None
    var result: Option[Either[String, PrologInfo]] = None
    while result.isEmpty do
      while i < s.length && DblpRecordScanner.isWhitespace(s.charAt(i).toInt) do i += 1
      if i >= s.length then result = Some(Left("prolog longer than the limit or no <dblp> root"))
      else if s.startsWith("<!--", i) then
        val close = s.indexOf("-->", i + 4)
        if close < 0 then result = Some(Left("unterminated comment in the prolog"))
        else i = close + 3
      else if s.startsWith("<?", i) then
        val close = s.indexOf("?>", i + 2)
        if close < 0 then result = Some(Left("unterminated processing instruction in the prolog"))
        else i = close + 2
      else if s.startsWith("<!DOCTYPE", i) then
        val close = s.indexOf('>', i)
        val bracket = s.indexOf('[', i)
        if close < 0 then result = Some(Left("unterminated DOCTYPE"))
        else if bracket >= 0 && bracket < close then
          result = Some(
            Left("internal DTD subset is not supported (entities come only from the pinned table)")
          )
        else if doctype.isDefined then result = Some(Left("second DOCTYPE"))
        else
          s.substring(i, close + 1) match
            case SystemId(id) =>
              doctype = Some(id)
              i = close + 1
            case other => result = Some(Left(s"unsupported DOCTYPE '${other.take(80)}'"))
      else if s.startsWith("<dblp", i) && i + 5 < s.length &&
        (DblpRecordScanner.isWhitespace(s.charAt(i + 5).toInt) || s.charAt(i + 5) == '>' ||
          s.charAt(i + 5) == '/')
      then
        val close = tagEnd(s, i)
        if close < 0 then result = Some(Left("unterminated <dblp> start tag"))
        else result = Some(Right(PrologInfo(close + 1L, declared, doctype, bom)))
      else result = Some(Left(s"unexpected prolog content at byte $i"))
    result.getOrElse(Left("unreachable"))

  private val NoQuote = '\u0000'

  /** Index of the `>` closing the tag that starts at `i`, ignoring `>` in quoted values. */
  private def tagEnd(s: String, i: Int): Int =
    var k = i
    var quote = NoQuote
    var found = -1
    while found < 0 && k < s.length do
      val c = s.charAt(k)
      if quote != NoQuote then { if c == quote then quote = NoQuote }
      else if c == '"' || c == '\'' then quote = c
      else if c == '>' then found = k
      k += 1
    found
