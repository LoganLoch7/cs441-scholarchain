package scholarchain.hadoop.dblp

import java.nio.charset.StandardCharsets.ISO_8859_1

import scholarchain.core.id.Hashing

/** The named character entities of a pinned, local DTD file (for DBLP: dblp.dtd).
  *
  * The DTD is never handed to an XML parser. This reader accepts exactly one form of general
  * entity, `<!ENTITY name "&#N;">` or `<!ENTITY name "&#xH;">`, mapping a name to one XML
  * character. Every other general entity (SYSTEM, PUBLIC, NDATA, or a value that is not a single
  * character reference) is refused, so no entity can reference external content or expand to
  * markup. Parameter entities (`<!ENTITY % ...>`) only matter to a DTD processor, which is never
  * run; they are ignored and counted. Comments are skipped. The file must match its pinned SHA-256
  * and stay within `maxBytes` and `maxEntities`.
  */
final case class EntityTable(
    codePoints: Map[String, Int],
    parameterEntitiesIgnored: Int,
    sha256: String
):
  /** The numeric character reference that replaces `&name;`, if declared. */
  def replacement(name: String): Option[String] = codePoints.get(name).map(cp => s"&#$cp;")

object EntityTable:
  val Predefined: Set[String] = Set("lt", "gt", "amp", "quot", "apos")

  private val NamePattern = """[A-Za-z_][A-Za-z0-9._-]*""".r
  private val DecRef = """&#([0-9]{1,7});""".r
  private val HexRef = """&#x([0-9A-Fa-f]{1,6});""".r

  /** An empty table (only the five predefined XML entities are then usable). */
  val Empty: EntityTable = EntityTable(Map.empty, 0, "")

  def isXmlChar(cp: Int): Boolean =
    cp == 0x9 || cp == 0xa || cp == 0xd || (cp >= 0x20 && cp <= 0xd7ff) ||
      (cp >= 0xe000 && cp <= 0xfffd) || (cp >= 0x10000 && cp <= 0x10ffff)

  def load(
      bytes: Array[Byte],
      expectedSha256: String,
      maxBytes: Int,
      maxEntities: Int
  ): Either[String, EntityTable] =
    if bytes.length > maxBytes then Left(s"DTD has ${bytes.length} bytes > maxDtdBytes $maxBytes")
    else
      val sha = Hashing.sha256Hex(bytes)
      if sha != expectedSha256.toLowerCase(java.util.Locale.ROOT) then
        Left(s"DTD SHA-256 $sha does not match the pinned $expectedSha256")
      else parse(new String(bytes, ISO_8859_1), maxEntities).map(t => t.copy(sha256 = sha))

  /** Parses DTD text (no checksum check; see [[load]]). */
  def parse(text: String, maxEntities: Int): Either[String, EntityTable] =
    val entries = scala.collection.mutable.LinkedHashMap.empty[String, Int]
    var params = 0
    var i = 0
    var error: Option[String] = None
    while error.isEmpty && i < text.length do
      if text.startsWith("<!--", i) then
        val close = text.indexOf("-->", i + 4)
        if close < 0 then error = Some("unterminated comment in DTD") else i = close + 3
      else if text.startsWith("<!ENTITY", i) then
        declaration(text, i + 8) match
          case Left(e)             => error = Some(e)
          case Right((decl, next)) =>
            decl match
              case Parameter         => params += 1
              case General(name, cp) =>
                if entries.contains(name) then error = Some(s"entity '$name' declared twice")
                else if !Predefined.contains(name) then entries(name) = cp
            if entries.size > maxEntities then
              error = Some(s"more than maxDtdEntities $maxEntities entities")
            i = next
      else i += 1
    error.toLeft(EntityTable(entries.toMap, params, ""))

  private sealed trait Decl
  private case object Parameter extends Decl
  private final case class General(name: String, codePoint: Int) extends Decl

  private def skipWs(t: String, from: Int): Int =
    var i = from
    while i < t.length && Character.isWhitespace(t.charAt(i)) do i += 1
    i

  /** Parses one declaration body after `<!ENTITY`; returns it and the index after its `>`. */
  private def declaration(t: String, from: Int): Either[String, (Decl, Int)] =
    var i = skipWs(t, from)
    if i < t.length && t.charAt(i) == '%' then
      // parameter entity: skip to the closing '>' outside quotes; never interpreted
      var quote = NoQuote
      var close = -1
      while close < 0 && i < t.length do
        val c = t.charAt(i)
        if quote != NoQuote then { if c == quote then quote = NoQuote }
        else if c == '"' || c == '\'' then quote = c
        else if c == '>' then close = i
        i += 1
      if close < 0 then Left("unterminated parameter entity") else Right((Parameter, close + 1))
    else
      val nameStart = i
      while i < t.length && !Character.isWhitespace(t.charAt(i)) do i += 1
      val name = t.substring(nameStart, i)
      if !NamePattern.matches(name) then Left(s"invalid entity name '${name.take(40)}'")
      else
        i = skipWs(t, i)
        if i >= t.length || (t.charAt(i) != '"' && t.charAt(i) != '\'') then
          Left(s"entity '$name' is not an internal character reference (SYSTEM/PUBLIC refused)")
        else
          val q = t.charAt(i)
          val close = t.indexOf(q, i + 1)
          if close < 0 then Left(s"unterminated value of entity '$name'")
          else
            val value = t.substring(i + 1, close)
            val cp = value match
              case DecRef(d) => d.toIntOption
              case HexRef(h) => Some(Integer.parseInt(h, 16))
              case _         => None
            val end = skipWs(t, close + 1)
            cp match
              case Some(c) if isXmlChar(c) && end < t.length && t.charAt(end) == '>' =>
                Right((General(name, c), end + 1))
              case Some(_) if end < t.length && t.charAt(end) == '>' =>
                Left(s"entity '$name' is not a valid XML character")
              case Some(_) => Left(s"entity '$name' has trailing content (NDATA refused)")
              case None    =>
                Left(s"entity '$name' value is not a single character reference")

  private val NoQuote = '\u0000'
