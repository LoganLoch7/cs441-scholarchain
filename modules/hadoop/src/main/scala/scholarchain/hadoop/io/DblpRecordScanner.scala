package scholarchain.hadoop.io

import java.io.{ByteArrayOutputStream, InputStream}
import java.nio.charset.StandardCharsets.US_ASCII
import java.security.MessageDigest
import java.util.HexFormat

/** What the scanner found at one position of a DBLP XML file. */
enum ChunkKind:
  /** A complete top-level record within the size limit. */
  case Record

  /** A record with no end tag: it ends at the next record start tag or at the end of the file. */
  case Truncated

  /** A record longer than `maxRecordBytes`; `bytes` holds only an excerpt. */
  case Oversize

  /** Content between records that is not whitespace, a comment or the `</dblp>` end tag. */
  case Gap

/** One scanned chunk. `offset` is the absolute byte offset of its first byte, `length` its full
  * byte length and `sha256` the lowercase hex SHA-256 of all its bytes. `bytes` is the complete
  * chunk for Record and Truncated, and a bounded excerpt for Oversize and Gap. `complete` tells
  * whether an Oversize record had an end tag.
  */
final case class Chunk(
    kind: ChunkKind,
    name: String,
    offset: Long,
    length: Long,
    sha256: String,
    bytes: Array[Byte],
    complete: Boolean
)

final case class ScannerLimits(maxRecordBytes: Int, maxGapBytes: Int, excerptBytes: Int):
  require(maxRecordBytes > 0 && maxGapBytes > 0 && excerptBytes > 0, "limits must be positive")

/** Byte-level DBLP record segmentation for one input split (design: modules/hadoop/JOBS.md).
  *
  * Segmentation is a pure function of byte positions, so every split computes the same records:
  *   - a RECORD START is `<` + a top-level record name ([[DblpRecordScanner.RecordNames]]) followed
  *     by whitespace, `>` or `/` (so `<booktitle` is never a start of `<book`);
  *   - a record extends from its start to the first `</name>` (whitespace allowed before `>`), or,
  *     when a record start or the end of the file comes first, it is Truncated there;
  *   - a split OWNS the records whose start offset lies in `[start, end)`; it reads past `end` to
  *     finish its last record and to validate the gap after it;
  *   - bytes before the first start of a split (other than the split holding the end of the prolog)
  *     belong to the previous split and are skipped unvalidated.
  *
  * Comments, CDATA and processing instructions get NO special treatment during segmentation: a
  * `<article ` inside a comment is a record start for every split alike. That keeps all splits
  * consistent; the resulting fragments fail XML parsing or gap validation and become visible
  * rejects. Only ASCII-compatible charsets (ISO-8859-1, UTF-8, US-ASCII) are supported, because
  * byte 0x3C never occurs inside a multibyte UTF-8 sequence; a multibyte character spanning a split
  * boundary is therefore always inside one chunk.
  */
final class DblpRecordScanner(
    in: InputStream,
    start: Long,
    end: Long,
    prologEnd: Long,
    limits: ScannerLimits
):
  import DblpRecordScanner.*

  require(start >= 0 && end >= start && prologEnd >= 0, "invalid split bounds")

  private val cur = ByteCursor(in, start)
  private var synced = false
  private var done = false
  private val pending = scala.collection.mutable.Queue.empty[Chunk]

  if end <= prologEnd then done = true
  else if start <= prologEnd then
    cur.skip(prologEnd - start)
    synced = true

  /** The next chunk owned by this split, or None when the split is exhausted. */
  def next(): Option[Chunk] =
    while pending.isEmpty && !done do advance()
    if pending.nonEmpty then Some(pending.dequeue()) else None

  /** Current absolute read position (for progress reporting). */
  def position: Long = cur.pos

  private def advance(): Unit =
    val gap = if synced then Some(GapBuffer(cur.pos, limits)) else None
    val found = scanToStart(gap)
    gap.flatMap(_.result()).foreach(c => pending.enqueue(c))
    found match
      case None       => done = true
      case Some(name) =>
        if cur.pos >= end then done = true
        else
          synced = true
          pending.enqueue(readRecord(name))

  /** Advances to the next record start tag (cursor left on its `<`); None at end of file. */
  private def scanToStart(gap: Option[GapBuffer]): Option[String] =
    var result: Option[String] = None
    var stop = false
    while !stop do
      val b = cur.peek(0)
      if b < 0 then stop = true
      else
        val name = if b == '<' then startTagAt(0) else None
        if name.isDefined then
          result = name
          stop = true
        else
          cur.next()
          gap.foreach(_.add(b))
    result

  /** The record name of a start tag beginning `k` bytes ahead, if any. */
  private def startTagAt(k: Int): Option[String] =
    if cur.peek(k) != '<' then None
    else
      RecordNameBytes.collectFirst {
        case (name, bytes)
            if cur.startsWith(bytes, k + 1) && isDelimiter(cur.peek(k + 1 + bytes.length)) =>
          name
      }

  /** Length of `</name` + optional whitespace + `>` starting at the cursor, or 0. */
  private def endTagLength(nameBytes: Array[Byte]): Int =
    if cur.peek(0) != '<' || cur.peek(1) != '/' || !cur.startsWith(nameBytes, 2) then 0
    else
      var k = 2 + nameBytes.length
      var ws = 0
      while isWhitespace(cur.peek(k)) && ws < MaxEndTagWhitespace do
        k += 1
        ws += 1
      if cur.peek(k) == '>' then k + 1 else 0

  private def readRecord(name: String): Chunk =
    val rec = RecordBuffer(cur.pos, limits)
    val nameBytes = name.getBytes(US_ASCII)
    // the start tag, up to its closing '>' outside quoted attribute values. '<' is never legal
    // inside a start tag (quoted or not), so a record start found here truncates the record
    // exactly as in the body: segmentation stays a pure function of byte positions, even for an
    // unbalanced quote or a '<' inside an attribute value.
    rec.add(cur.next()) // this record's own '<'
    var quote = 0
    var previous = -1
    var tagClosed = false
    var eof = false
    while !tagClosed && !eof do
      val b = cur.peek(0)
      if b < 0 then eof = true
      else if b == '<' && startTagAt(0).isDefined then eof = true // truncated at the next start
      else
        rec.add(cur.next())
        if quote != 0 then { if b == quote then quote = 0 }
        else if b == '"' || b == '\'' then quote = b
        else if b == '>' then tagClosed = true
        if !tagClosed then previous = b
    var complete = tagClosed && previous == '/'
    while !complete && !eof do
      val b = cur.peek(0)
      if b < 0 then eof = true
      else if b == '<' then
        val n = endTagLength(nameBytes)
        if n > 0 then
          var i = 0
          while i < n do
            rec.add(cur.next())
            i += 1
          complete = true
        else if startTagAt(0).isDefined then eof = true // truncated at the next record start
        else rec.add(cur.next())
      else rec.add(cur.next())
    rec.result(name, complete)

object DblpRecordScanner:
  /** Top-level DBLP record element names (dblp.dtd, datasets/schemas/dblp.md). */
  val RecordNames: Vector[String] = Vector(
    "article",
    "inproceedings",
    "proceedings",
    "book",
    "incollection",
    "phdthesis",
    "mastersthesis",
    "www",
    "person",
    "data"
  )

  private val RecordNameBytes: Vector[(String, Array[Byte])] =
    RecordNames.map(n => n -> n.getBytes(US_ASCII))

  private val MaxEndTagWhitespace = 64

  def isWhitespace(b: Int): Boolean = b == 0x20 || b == 0x09 || b == 0x0a || b == 0x0d

  private def isDelimiter(b: Int): Boolean = isWhitespace(b) || b == '>' || b == '/'

  def hex(d: MessageDigest): String = HexFormat.of().formatHex(d.digest())

  /** Whether gap bytes are only whitespace, complete comments and `</dblp>` end tags. */
  def benignGap(bytes: Array[Byte]): Boolean =
    val s = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1)
    var i = 0
    var ok = true
    while ok && i < s.length do
      val c = s.charAt(i)
      if isWhitespace(c.toInt) then i += 1
      else if s.startsWith("<!--", i) then
        val close = s.indexOf("-->", i + 4)
        if close < 0 then ok = false else i = close + 3
      else if s.startsWith("</dblp", i) then
        var k = i + 6
        while k < s.length && isWhitespace(s.charAt(k).toInt) do k += 1
        if k < s.length && s.charAt(k) == '>' then i = k + 1 else ok = false
      else ok = false
    ok

  private final class RecordBuffer(offset: Long, limits: ScannerLimits):
    private val out = new ByteArrayOutputStream()
    private val digest = MessageDigest.getInstance("SHA-256")
    private var length = 0L

    def add(b: Int): Unit =
      length += 1
      digest.update(b.toByte)
      if length <= limits.maxRecordBytes then out.write(b)

    def result(name: String, complete: Boolean): Chunk =
      val sha = hex(digest)
      if length > limits.maxRecordBytes then
        val all = out.toByteArray
        val excerpt = java.util.Arrays.copyOf(all, math.min(all.length, limits.excerptBytes))
        Chunk(ChunkKind.Oversize, name, offset, length, sha, excerpt, complete)
      else
        val kind = if complete then ChunkKind.Record else ChunkKind.Truncated
        Chunk(kind, name, offset, length, sha, out.toByteArray, complete)

  private final class GapBuffer(offset: Long, limits: ScannerLimits):
    private val out = new ByteArrayOutputStream()
    private val digest = MessageDigest.getInstance("SHA-256")
    private var length = 0L

    def add(b: Int): Unit =
      length += 1
      digest.update(b.toByte)
      if length <= limits.maxGapBytes then out.write(b)

    def result(): Option[Chunk] =
      if length == 0 then None
      else
        val bytes = out.toByteArray
        if length <= limits.maxGapBytes && benignGap(bytes) then None
        else
          val excerpt = java.util.Arrays.copyOf(bytes, math.min(bytes.length, limits.excerptBytes))
          Some(Chunk(ChunkKind.Gap, "", offset, length, hex(digest), excerpt, complete = true))
