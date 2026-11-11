package scholarchain.entityresolution.review

import java.nio.charset.StandardCharsets.UTF_8

/** Spreadsheet-friendly CSV of one split (RFC 4180: every cell quoted, `""` escapes a quote, CRLF
  * line ends, UTF-8 with a byte-order mark so that spreadsheet programs detect the encoding).
  *
  * Context cells starting with `=`, `+`, `-`, `@`, tab or CR get a leading `'` so that a
  * spreadsheet never evaluates source text as a formula; the JSONL keeps the exact source text. The
  * label columns are blank. No feature, score, prediction, stratum or generator column exists.
  */
object ReviewCsv:
  val Bom = "﻿"

  val LabelColumns: Vector[String] =
    Vector("label", "uncertainty", "reviewer", "reviewed_at", "notes")

  private val SideColumns: Vector[(String, SideContext => String)] = Vector(
    "source" -> (_.source),
    "record_id" -> (_.sourceRecordId),
    "ref" -> (_.ref),
    "names" -> (s => list(s.displayNames)),
    "position" -> (_.position.fold("")(_.toString)),
    "team_size" -> (_.teamSize.fold("")(_.toString)),
    "coauthors" -> (s => list(s.coauthors)),
    "authors" -> (s => list(s.authors)),
    "title" -> (_.workTitle.getOrElse("")),
    "year" -> (_.workYear.getOrElse("")),
    "venue" -> (_.venue.getOrElse("")),
    "doi" -> (_.doi.getOrElse("")),
    "arxiv" -> (s => list(s.arxivIds)),
    "orcid" -> (s => list(s.orcids)),
    "openalex" -> (s => list(s.openalexIds)),
    "dblp_pid" -> (s => list(s.dblpPids)),
    "dblp_key" -> (_.dblpKey.getOrElse("")),
    "affiliations" -> (s => list(s.affiliations)),
    "claimed_work_dois" -> (s => list(s.claimedWorkDois)),
    "urls" -> (s => list(s.urls))
  )

  val Header: Vector[String] =
    Vector("review_pair_id", "entity_kind") ++
      SideColumns.map("a_" + _._1) ++ SideColumns.map("b_" + _._1) ++ LabelColumns

  private def list(xs: Vector[String]): String = xs.mkString("; ")

  def neutralize(s: String): String =
    if s.nonEmpty && "=+-@\t\r".indexOf(s.charAt(0)) >= 0 then "'" + s else s

  private def quote(s: String): String = "\"" + s.replace("\"", "\"\"") + "\""

  private def row(cells: Vector[String]): String = cells.map(quote).mkString(",") + "\r\n"

  def render(pairs: Vector[ReviewPair]): Array[Byte] =
    val b = new StringBuilder(Bom)
    b ++= row(Header)
    pairs.foreach { p =>
      val cells = Vector(p.reviewPairId, p.entityKind.toString) ++
        SideColumns.map((_, f) => neutralize(f(p.sideA))) ++
        SideColumns.map((_, f) => neutralize(f(p.sideB))) ++
        LabelColumns.map(_ => "")
      b ++= row(cells)
    }
    b.result().getBytes(UTF_8)

  /** Parses RFC 4180 CSV (quoted or bare cells, `""` escapes, LF or CRLF, an optional BOM, an
    * optional final line end). Fails on an unterminated quote or a quote inside a bare cell.
    */
  def parse(text: String): Either[String, Vector[Vector[String]]] =
    val s = if text.startsWith(Bom) then text.substring(1) else text
    val rows = Vector.newBuilder[Vector[String]]
    var cells = Vector.newBuilder[String]
    val cell = new StringBuilder
    var i = 0
    var quoted = false
    var cellStarted = false
    var wasQuoted = false
    var error: Option[String] = None
    var line = 1
    def endCell(): Unit =
      cells += cell.result()
      cell.clear()
      cellStarted = false
      wasQuoted = false
    def endRow(): Unit =
      endCell()
      rows += cells.result()
      cells = Vector.newBuilder[String]
      line += 1
    while i < s.length && error.isEmpty do
      val c = s.charAt(i)
      if quoted then
        if c == '"' then
          if i + 1 < s.length && s.charAt(i + 1) == '"' then
            cell += '"'
            i += 1
          else quoted = false
        else cell += c
      else
        c match
          case '"' =>
            if cellStarted then error = Some(s"line $line: quote inside an unquoted cell")
            else
              quoted = true
              cellStarted = true
              wasQuoted = true
          case ','  => endCell()
          case '\r' =>
            if i + 1 < s.length && s.charAt(i + 1) == '\n' then
              i += 1
              endRow()
            else error = Some(s"line $line: bare carriage return")
          case '\n'  => endRow()
          case other =>
            if wasQuoted then error = Some(s"line $line: text after a closing quote")
            else
              cell += other
              cellStarted = true
      i += 1
    if error.isEmpty && quoted then error = Some(s"line $line: unterminated quote")
    error match
      case Some(e) => Left(e)
      case None    =>
        // a final row without a line end
        if cellStarted || cell.nonEmpty || i > 0 && !(s.endsWith("\n")) then endRow()
        Right(rows.result())
