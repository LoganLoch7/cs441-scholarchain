package scholarchain.storage.neptune

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.util.zip.GZIPOutputStream

import scholarchain.core.id.{CodePointOrder, Hashing}

/** The Neptune bulk-loader CSV of [[NeptuneGraphModel]] rows: the Gremlin `csv` load format
  * (FACT-SHEET section 1, pages NG / NF).
  *
  * WHAT IS WRITTEN (each rule is on the fact sheet unless marked UNVERIFIED)
  *   - one file set per vertex label and per edge label; a file starts with its header line; every
  *     line, the last included, ends with `\n`; UTF-8 without a byte-order mark;
  *   - vertex header `~id,~label,<name>:<Type>(single),...`; edge header
  *     `~id,~from,~to,~label,<name>:<Type>,...`. An EDGE column is never an array type and never
  *     carries a cardinality (an array or a second value on an edge is a loader error); every
  *     vertex column is declared `(single)`;
  *   - types `String`, `Int`, `Long`, `Double`, `Bool`; `Bool` values `true` / `false`; `Int` and
  *     `Long` in decimal; `Double` in plain decimal notation without an exponent (UNVERIFIED: that
  *     the loader accepts the exponent form Java prints, hence the plain form);
  *   - RFC 4180 quoting: a field holding a comma, a double quote, a line break or leading /
  *     trailing white space is enclosed in double quotes and every `"` in it is doubled; nothing
  *     else is escaped (a backslash is written verbatim);
  *   - an ABSENT optional property is an EMPTY field (the loader then creates no property). An
  *     EMPTY STRING value cannot be told apart from absence in this format, so it is written as an
  *     empty field too and counted ([[Stats.emptyStrings]]); the loader would not create the
  *     property;
  *   - `~id`, `~label`, `~from`, `~to` are never empty ([[NeptuneGraphModel.check]]).
  *
  * UNVERIFIED against a live loader: that a `;` inside a NON-array String column is loaded verbatim
  * (the fact sheet documents `;` as a separator only for array columns); that a backslash directly
  * before a doubled quote (`\""`, which a JSON `record` value with an escaped quote produces) is
  * read as RFC 4180 prescribes; the size limit of one String property. [[Stats]] counts the rows
  * that depend on each of these, so a live load can be judged against real numbers.
  */
object GremlinCsv:
  val Dialect = "gremlin-csv-rfc4180-v1"
  val ContentType = "text/csv; charset=utf-8"
  val GzipContentType = "application/gzip"

  /** One field in RFC 4180 form. */
  def field(value: String): String =
    val needsQuotes = value.exists(c => c == ',' || c == '"' || c == '\n' || c == '\r') ||
      (value.nonEmpty && (value.head.isWhitespace || value.last.isWhitespace))
    if needsQuotes then "\"" + value.replace("\"", "\"\"") + "\"" else value

  def number(d: Double): String = java.math.BigDecimal.valueOf(d).toPlainString

  def value(v: PropValue): String = v match
    case PropValue.Str(s)   => s
    case PropValue.Whole(n) => n.toString
    case PropValue.Real(d)  => number(d)
    case PropValue.Flag(b)  => if b then "true" else "false"

  def line(fields: Vector[String]): String = fields.map(field).mkString(",") + "\n"

  def headerLine(header: Vector[String]): String = line(header)

  private def propFields(props: Map[String, PropValue], defs: Vector[PropDef]): Vector[String] =
    defs.map(d => props.get(d.name).fold("")(value))

  /** The line of a vertex row that passed `NeptuneGraphModel.check`. */
  def vertexLine(d: VertexDef, row: VertexRow): String =
    line(Vector(row.id, row.label) ++ propFields(row.props, d.props))

  /** The line of an edge row that passed `NeptuneGraphModel.check`. */
  def edgeLine(d: EdgeDef, row: EdgeRow): String =
    line(Vector(row.id, row.from, row.to, row.label) ++ propFields(row.props, d.props))

  /** Counters over the values of one file set (see the object comment). */
  final case class Stats(
      rows: Long = 0,
      emptyStrings: Long = 0,
      maxRecordBytes: Int = 0,
      valuesWithBackslash: Long = 0,
      valuesWithSemicolon: Long = 0,
      valuesWithLineBreak: Long = 0,
      valuesWithNonAscii: Long = 0
  ):
    def plus(props: Map[String, PropValue]): Stats =
      val strings = props.toVector.collect { case (k, PropValue.Str(s)) => k -> s }
      copy(
        rows = rows + 1,
        emptyStrings = emptyStrings + strings.count(_._2.isEmpty),
        maxRecordBytes = math.max(
          maxRecordBytes,
          strings
            .collectFirst { case (NeptuneGraphModel.Record, s) => s.getBytes(UTF_8).length }
            .getOrElse(0)
        ),
        valuesWithBackslash = valuesWithBackslash + strings.count(_._2.contains('\\')),
        valuesWithSemicolon = valuesWithSemicolon + strings.count(_._2.contains(';')),
        valuesWithLineBreak =
          valuesWithLineBreak + strings.count(x => x._2.contains('\n') || x._2.contains('\r')),
        valuesWithNonAscii = valuesWithNonAscii + strings.count(_._2.exists(_ > 127))
      )

    def merge(o: Stats): Stats = Stats(
      rows + o.rows,
      emptyStrings + o.emptyStrings,
      math.max(maxRecordBytes, o.maxRecordBytes),
      valuesWithBackslash + o.valuesWithBackslash,
      valuesWithSemicolon + o.valuesWithSemicolon,
      valuesWithLineBreak + o.valuesWithLineBreak,
      valuesWithNonAscii + o.valuesWithNonAscii
    )

  /** One finished file: its name, row count, the STORED bytes (gzip when asked) and their hash. */
  final case class CsvFile(
      name: String,
      rows: Long,
      bytes: Array[Byte],
      sha256Hex: String,
      uncompressedBytes: Long,
      gzip: Boolean
  )

  /** `vertex-<Label>-<n>.csv[.gz]` / `edge-<LABEL>-<n>.csv[.gz]`, n = 00001.. */
  def fileName(kind: String, label: String, index: Int, gzip: Boolean): String =
    f"$kind-$label-$index%05d.csv" + (if gzip then ".gz" else "")

  /** A row order that depends on the rows only: `~id` in code-point order. */
  def sorted(lines: Vector[(String, Array[Byte])]): Vector[(String, Array[Byte])] =
    lines.sortBy(_._1)(using CodePointOrder.ordering)

  /** Splits the lines of one label (already in their final order) into files of at most
    * `maxFileBytes` uncompressed bytes each (a single line larger than the bound gets a file of its
    * own), every file starting with the header. No line: no file.
    */
  def files(
      kind: String,
      label: String,
      header: Vector[String],
      lines: Vector[Array[Byte]],
      maxFileBytes: Long,
      gzip: Boolean
  ): Vector[CsvFile] =
    val head = headerLine(header).getBytes(UTF_8)
    val out = Vector.newBuilder[CsvFile]
    var buffer = ByteArrayOutputStream()
    var rows = 0L
    var index = 1
    def flush(): Unit =
      if rows > 0 then
        val raw = buffer.toByteArray
        val stored = if gzip then gzipBytes(raw) else raw
        out += CsvFile(
          fileName(kind, label, index, gzip),
          rows,
          stored,
          Hashing.sha256Hex(stored),
          raw.length.toLong,
          gzip
        )
        index += 1
        rows = 0
        buffer = ByteArrayOutputStream()
    lines.foreach { l =>
      if rows > 0 && buffer.size().toLong + l.length > maxFileBytes then flush()
      if rows == 0 then buffer.write(head)
      buffer.write(l)
      rows += 1
    }
    flush()
    out.result()

  /** One gzip member. The JDK writes a fixed header (no time stamp, no file name), so the bytes
    * depend on the content and the JDK's deflater only.
    */
  def gzipBytes(raw: Array[Byte]): Array[Byte] =
    val bytes = ByteArrayOutputStream()
    val gz = GZIPOutputStream(bytes)
    try gz.write(raw)
    finally gz.close()
    bytes.toByteArray
