package scholarchain.hadoop.dblp

import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, Charset, CodingErrorAction}
import javax.xml.XMLConstants
import javax.xml.stream.{XMLInputFactory, XMLResolver, XMLStreamConstants, XMLStreamException}

import scala.util.control.NonFatal

/** Safe parsing of ONE DBLP record (the bytes of a [[scholarchain.hadoop.io.Chunk]]).
  *
  * Order of operations, each failure is a `Left(detail)`:
  *   1. strict decoding with the input's explicit charset (malformed or unmappable bytes fail);
  *   2. refusal of `<!DOCTYPE` and `<!ENTITY` anywhere in the record;
  *   3. textual replacement of every named entity reference outside comments and CDATA by the
  *      numeric reference of the pinned [[EntityTable]]; the five predefined entities and numeric
  *      references are left to the parser; any other name fails (undeclared entity);
  *   4. StAX parsing with the JDK's built-in implementation and DTD support switched off.
  */
object DblpXml:
  /** The JDK's own StAX implementation (`newDefaultFactory`, never a provider found on the
    * classpath), with DTDs, external entities and external DTD access disabled and a resolver that
    * refuses every request.
    */
  def factory(): XMLInputFactory =
    val f = XMLInputFactory.newDefaultFactory()
    f.setProperty(XMLInputFactory.SUPPORT_DTD, java.lang.Boolean.FALSE)
    f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, java.lang.Boolean.FALSE)
    f.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, java.lang.Boolean.FALSE)
    f.setProperty(XMLInputFactory.IS_VALIDATING, java.lang.Boolean.FALSE)
    f.setProperty(XMLInputFactory.IS_COALESCING, java.lang.Boolean.TRUE)
    f.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "")
    f.setXMLResolver(RefusingResolver)
    f

  object RefusingResolver extends XMLResolver:
    override def resolveEntity(
        publicID: String,
        systemID: String,
        baseURI: String,
        namespace: String
    ): AnyRef =
      throw new XMLStreamException(
        s"external resolution refused (public=$publicID system=$systemID base=$baseURI ns=$namespace)"
      )

  /** Known DBLP record fields (dblp.dtd, datasets/schemas/dblp.md). */
  val KnownFields: Set[String] = Set(
    "author",
    "editor",
    "title",
    "booktitle",
    "pages",
    "year",
    "address",
    "journal",
    "volume",
    "number",
    "month",
    "url",
    "ee",
    "cdrom",
    "cite",
    "publisher",
    "note",
    "crossref",
    "isbn",
    "series",
    "school",
    "chapter",
    "publnr",
    "stream",
    "rel"
  )

  def decode(bytes: Array[Byte], charset: Charset): Either[String, String] =
    val decoder = charset
      .newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
    try Right(decoder.decode(ByteBuffer.wrap(bytes)).toString)
    catch
      case e: CharacterCodingException =>
        Left(s"bytes are not valid ${charset.name}: ${e.getClass.getSimpleName}")

  /** Replaces named entity references outside comments and CDATA sections (step 3). */
  def substituteEntities(text: String, table: EntityTable): Either[String, String] =
    val out = new java.lang.StringBuilder(text.length + 16)
    var i = 0
    var error: Option[String] = None
    while error.isEmpty && i < text.length do
      if text.startsWith("<!--", i) then
        val close = text.indexOf("-->", i + 4)
        if close < 0 then error = Some("unterminated comment")
        else
          out.append(text, i, close + 3)
          i = close + 3
      else if text.startsWith("<![CDATA[", i) then
        val close = text.indexOf("]]>", i + 9)
        if close < 0 then error = Some("unterminated CDATA section")
        else
          out.append(text, i, close + 3)
          i = close + 3
      else if text.charAt(i) == '&' then
        val semi = text.indexOf(';', i + 1)
        if semi < 0 || semi - i > 64 then error = Some("malformed entity reference")
        else
          val name = text.substring(i + 1, semi)
          if name.startsWith("#") || EntityTable.Predefined.contains(name) then
            out.append(text, i, semi + 1)
          else
            table.replacement(name) match
              case Some(r) => out.append(r)
              case None    => error = Some(s"undeclared entity '&${name.take(40)};'")
          i = semi + 1
      else
        out.append(text.charAt(i))
        i += 1
    error.toLeft(out.toString)

  def parseRecord(
      bytes: Array[Byte],
      charset: Charset,
      table: EntityTable,
      factory: XMLInputFactory
  ): Either[String, DblpRawRecord] =
    for
      text <- decode(bytes, charset)
      _ <-
        if text.contains("<!DOCTYPE") || text.contains("<!ENTITY") then
          Left("DOCTYPE or ENTITY declaration inside a record")
        else Right(())
      substituted <- substituteEntities(text, table)
      raw <- parse(substituted, factory)
    yield raw

  /** Parses one record document (entities already substituted). */
  def parse(text: String, factory: XMLInputFactory): Either[String, DblpRawRecord] =
    try
      val r = factory.createXMLStreamReader(new StringReader(text))
      try Right(walk(r))
      finally r.close()
    catch
      case e: XMLStreamException   => Left(s"XML: ${String.valueOf(e.getMessage).take(200)}")
      case e: RecordShapeException => Left(e.getMessage)
      case NonFatal(e)             => Left(s"XML: ${e.getClass.getSimpleName}")

  private final class RecordShapeException(msg: String) extends RuntimeException(msg)

  private def attributes(r: javax.xml.stream.XMLStreamReader): Map[String, String] =
    (0 until r.getAttributeCount)
      .map(i => r.getAttributeLocalName(i) -> r.getAttributeValue(i))
      .toMap

  private def walk(r: javax.xml.stream.XMLStreamReader): DblpRawRecord =
    // advance to the root element
    while r.hasNext && r.getEventType != XMLStreamConstants.START_ELEMENT do r.next()
    if r.getEventType != XMLStreamConstants.START_ELEMENT then
      throw RecordShapeException("no record element")
    val recordType = r.getLocalName
    val attrs = attributes(r)
    var rec = DblpRawRecord(
      recordType = recordType,
      key = attrs.get("key"),
      mdate = attrs.get("mdate"),
      publtype = attrs.get("publtype")
    )
    var rootClosed = false
    while !rootClosed && r.hasNext do
      r.next() match
        case XMLStreamConstants.START_ELEMENT =>
          val field = r.getLocalName
          val fieldAttrs = attributes(r)
          val text = collectText(r)
          rec = addField(rec, field, fieldAttrs, text)
        case XMLStreamConstants.END_ELEMENT => rootClosed = true
        case XMLStreamConstants.CHARACTERS | XMLStreamConstants.SPACE | XMLStreamConstants.CDATA =>
          if !r.getText.isBlank then throw RecordShapeException("text directly inside a record")
        case _ => ()
    if !rootClosed then throw RecordShapeException("record element is not closed")
    while r.hasNext do
      r.next() match
        case XMLStreamConstants.START_ELEMENT => throw RecordShapeException("second root element")
        case _                                => ()
    rec

  /** All character data inside the current element, inline markup flattened, in order. */
  private def collectText(r: javax.xml.stream.XMLStreamReader): String =
    val sb = new java.lang.StringBuilder
    var depth = 1
    while depth > 0 do
      r.next() match
        case XMLStreamConstants.START_ELEMENT => depth += 1
        case XMLStreamConstants.END_ELEMENT   => depth -= 1
        case XMLStreamConstants.CHARACTERS | XMLStreamConstants.SPACE | XMLStreamConstants.CDATA =>
          sb.append(r.getText)
        case _ => ()
    sb.toString

  private def addField(
      rec: DblpRawRecord,
      field: String,
      attrs: Map[String, String],
      text: String
  ): DblpRawRecord =
    field match
      case "author" => rec.copy(authors = rec.authors :+ DblpAuthorRaw(text, attrs.get("orcid")))
      case "editor" => rec.copy(editors = rec.editors :+ DblpAuthorRaw(text, attrs.get("orcid")))
      case "title"  =>
        rec.copy(title = rec.title.orElse(Some(text)), titleCount = rec.titleCount + 1)
      case "year"                       => rec.copy(year = rec.year.orElse(Some(text)))
      case "booktitle"                  => rec.copy(booktitle = rec.booktitle.orElse(Some(text)))
      case "journal"                    => rec.copy(journal = rec.journal.orElse(Some(text)))
      case "ee"                         => rec.copy(ee = rec.ee :+ text)
      case "url"                        => rec.copy(urls = rec.urls :+ text)
      case "crossref"                   => rec.copy(crossref = rec.crossref.orElse(Some(text)))
      case "stream"                     => rec.copy(streams = rec.streams :+ text)
      case f if KnownFields.contains(f) => rec
      case _                            => rec.copy(unknownFields = rec.unknownFields + 1)
