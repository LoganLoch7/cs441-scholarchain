package scholarchain.core.model

import java.io.{ByteArrayOutputStream, InputStream}
import java.nio.ByteBuffer
import java.nio.charset.{CharsetDecoder, CodingErrorAction}
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.{CRC32, Inflater}

import scala.util.control.NonFatal

import scholarchain.core.enums.LoadCompression

/** THE reader of a load-exchange data file (verification step 1). Every consumer reads a listed
  * file through [[LoadExchangeFiles.read]], so two implementations cannot split lines differently
  * and a hostile file cannot exhaust memory:
  *
  *   - the stored bytes are counted and hashed (SHA-256) while they are read, up to
  *     `maxStoredBytes`;
  *   - a `gzip` file is EXACTLY ONE gzip member (RFC 1952) and nothing else. This is ENFORCED, not
  *     assumed: the reader parses the member itself (header, raw deflate data, CRC-32 and length
  *     trailer) instead of using `java.util.zip.GZIPInputStream`, because that class silently
  *     accepts concatenated members and ignores trailing bytes. A second member, any byte after the
  *     trailer, a truncated stream, a wrong CRC-32 or a wrong length is a `Left`. Optional header
  *     fields (extra, name, comment, header CRC) are accepted and skipped;
  *   - the content is decompressed as a stream and never beyond `maxDecompressedBytes` (a
  *     decompression bomb ends as a `Left`; the manifest deliberately declares no uncompressed
  *     size, so the CALLER chooses the bound);
  *   - the decompressed content must follow the `wire-line-v1` file rules exactly: empty, or a
  *     sequence of lines each terminated by one `\n`; the last byte is `\n`; no `\r` anywhere; no
  *     empty line; no line longer than `maxLineBytes`; every line strict UTF-8 (malformed input is
  *     an error, never replaced); no byte-order mark.
  *
  * The reader does NOT judge a line's content: the caller's `onLine` does (normally
  * `LoadExchangeRows.checkLine(rowSchemaVersion, line, sourceExportRunId)` and `TableDigest.add`).
  * The result is compared with the manifest by `LoadExchangeManifest.checkFile`.
  */
object LoadExchangeFiles:
  /** Caller-chosen bounds of one file read; all must be positive. */
  final case class Limits(maxStoredBytes: Long, maxDecompressedBytes: Long, maxLineBytes: Int)

  /** Number of gzip Inflaters currently allocated by [[read]] and not yet released. It is 0
    * whenever no read is in progress, whatever way earlier reads ended; tests assert exactly that
    * (a leak would show as a value that never returns to 0).
    */
  private[core] val liveInflaters = java.util.concurrent.atomic.AtomicInteger(0)

  /** A refusal with a fixed, content-free reason. */
  private final class Refused(val reason: String) extends RuntimeException(reason)

  /** Counts and hashes every byte read from `in`; fails beyond `max`. */
  private final class Metered(in: InputStream, max: Long) extends InputStream:
    private val md = MessageDigest.getInstance("SHA-256")
    var count = 0L
    def sha256Hex: String = HexFormat.of().formatHex(md.digest())
    private def took(n: Int): Unit =
      count += n
      if count > max then throw Refused("the stored file is larger than the allowed bound")
    def read(): Int =
      val b = in.read()
      if b >= 0 then
        md.update(b.toByte)
        took(1)
      b
    override def read(buf: Array[Byte], off: Int, len: Int): Int =
      val n = in.read(buf, off, len)
      if n > 0 then
        md.update(buf, off, n)
        took(n)
      n

  /** The decompressed content of EXACTLY ONE gzip member read from `in`. At the end of the member
    * it verifies the CRC-32 and length trailer and requires `in` to be exhausted; every violation
    * is a [[Refused]].
    */
  private final class SingleMemberGzip(in: InputStream) extends InputStream:
    // Construction cannot fail (the header is parsed on the first read), so the caller always
    // holds the object and can always `close()` it: the Inflater's native memory is released on
    // EVERY path, not only when the trailer is reached.
    private val inflater = Inflater(true) // raw deflate: the gzip framing is parsed here
    liveInflaters.incrementAndGet()
    private val crc = CRC32()
    private val input = new Array[Byte](8192)
    private var inputLength = 0
    private var size = 0L
    private var started = false
    private var done = false
    private var closed = false

    /** Releases the Inflater. Idempotent; called by `read` in a `finally` on every path. */
    override def close(): Unit =
      if !closed then
        closed = true
        done = true
        inflater.end()
        liveInflaters.decrementAndGet()

    private def byte(): Int =
      val b = in.read()
      if b < 0 then throw Refused("the gzip stream is truncated")
      b

    private def header(): Unit =
      if byte() != 0x1f || byte() != 0x8b then throw Refused("the file is not a gzip stream")
      if byte() != 8 then throw Refused("the gzip compression method is not deflate")
      val flags = byte()
      if (flags & 0xe0) != 0 then throw Refused("reserved gzip header flags are set")
      for _ <- 1 to 6 do byte() // MTIME (4), XFL, OS
      if (flags & 0x04) != 0 then // FEXTRA
        val length = byte() | (byte() << 8)
        for _ <- 1 to length do byte()
      if (flags & 0x08) != 0 then while byte() != 0 do () // FNAME
      if (flags & 0x10) != 0 then while byte() != 0 do () // FCOMMENT
      if (flags & 0x02) != 0 then // FHCRC
        byte()
        byte()

    def read(): Int =
      val one = new Array[Byte](1)
      if read(one, 0, 1) < 0 then -1 else one(0) & 0xff

    override def read(out: Array[Byte], off: Int, len: Int): Int =
      if len == 0 then 0
      else
        if !started && !done then
          started = true
          header()
        var n = 0
        while n == 0 && !done do
          n = inflater.inflate(out, off, len)
          if n == 0 then
            if inflater.finished() then trailer()
            else if inflater.needsDictionary() then
              throw Refused("the gzip stream needs a preset dictionary")
            else if inflater.needsInput() then
              val r = in.read(input)
              if r < 0 then throw Refused("the gzip stream is truncated")
              inputLength = r
              inflater.setInput(input, 0, r)
        if n > 0 then
          crc.update(out, off, n)
          size += n
          n
        else -1

    /** After the deflate data: the 8-byte trailer, then NOTHING. */
    private def trailer(): Unit =
      done = true
      val left = inflater.getRemaining // input bytes the inflater did not consume
      if left > 8 then throw Refused("bytes follow the single gzip member")
      val t = new Array[Int](8)
      var i = 0
      while i < left do
        t(i) = input(inputLength - left + i) & 0xff
        i += 1
      while i < 8 do
        t(i) = byte()
        i += 1
      if in.read() >= 0 then throw Refused("bytes follow the single gzip member")
      def le(at: Int): Long =
        t(at).toLong | (t(at + 1).toLong << 8) | (t(at + 2).toLong << 16) | (t(at + 3).toLong << 24)
      if le(0) != crc.getValue then throw Refused("the gzip CRC-32 does not match the content")
      if le(4) != (size & 0xffffffffL) then
        throw Refused("the gzip length does not match the content")

  /** U+FEFF, built from its code point so that this source stays ASCII. */
  private val ByteOrderMark: Char = 0xfeff.toChar

  private def decoder(): CharsetDecoder =
    UTF_8
      .newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)

  /** Reads one data file from `in` (the STORED bytes) and hands every line, without its newline, to
    * `onLine` in file order; the first `Left` of `onLine` stops the read and is returned with its
    * 1-based line number. Right = what was observed (`sizeBytes` and `sha256Hex` of ALL stored
    * bytes, `lines` of the decompressed content); a `Right` means the WHOLE stored file was
    * consumed (for `gzip`: exactly one member, verified to its trailer, with nothing after it).
    *
    * Does not close `in`. It returns a `Left` for every refusal and every non-fatal failure of the
    * stream or of `onLine`, and also when `onLine` overflows the stack (`StackOverflowError`, which
    * a deeply nested line can cause in a recursive parser); other fatal JVM errors (for example
    * `OutOfMemoryError`) are not caught.
    */
  def read(in: InputStream, compression: LoadCompression, limits: Limits)(
      onLine: String => Either[String, Unit]
  ): Either[String, LoadExchangeManifest.ObservedFile] =
    if limits.maxStoredBytes <= 0 || limits.maxDecompressedBytes <= 0 || limits.maxLineBytes <= 0
    then Left("every read limit must be positive")
    else
      val stored = Metered(in, limits.maxStoredBytes)
      // created before the `try` and closed in its `finally`: the Inflater is released whether the
      // read succeeds, is refused, fails, hits a bound, is stopped by `onLine`, or overflows
      val gzip: Option[SingleMemberGzip] = compression match
        case LoadCompression.NONE => None
        case LoadCompression.GZIP => Some(SingleMemberGzip(stored))
      try
        val content: InputStream = gzip.getOrElse(stored)
        val line = ByteArrayOutputStream()
        val chunk = new Array[Byte](8192)
        var total = 0L
        var lines = 0L
        var lastByte = '\n'.toInt
        var failure: Option[String] = None
        var n = content.read(chunk)
        while failure.isEmpty && n >= 0 do
          total += n
          if total > limits.maxDecompressedBytes then
            failure = Some("the decompressed content is larger than the allowed bound")
          var i = 0
          while failure.isEmpty && i < n do
            val b = chunk(i)
            lastByte = b.toInt
            if b == '\r'.toByte then failure = Some(s"line ${lines + 1} contains a carriage return")
            else if b == '\n'.toByte then
              lines += 1
              if line.size() == 0 then failure = Some(s"line $lines is empty")
              else
                val text =
                  try Right(decoder().decode(ByteBuffer.wrap(line.toByteArray)).toString)
                  catch case NonFatal(_) => Left(s"line $lines is not valid UTF-8")
                failure = text
                  .flatMap(t =>
                    if t.charAt(0) == ByteOrderMark then
                      Left(s"line $lines starts with a byte-order mark")
                    else onLine(t).left.map(e => s"line $lines: $e")
                  )
                  .left
                  .toOption
                line.reset()
            else
              line.write(b.toInt)
              if line.size() > limits.maxLineBytes then
                failure = Some(s"line ${lines + 1} is longer than ${limits.maxLineBytes} bytes")
            i += 1
          if failure.isEmpty then n = content.read(chunk)
        failure match
          case Some(reason) => Left(reason)
          case None         =>
            if total > 0 && lastByte != '\n'.toInt then
              Left("the last line is not terminated by a newline")
            else Right(LoadExchangeManifest.ObservedFile(stored.count, stored.sha256Hex, lines))
      catch
        case e: Refused  => Left(e.reason)
        case NonFatal(e) => Left(s"the file could not be read (${e.getClass.getSimpleName})")
        case _: StackOverflowError => Left("a line is nested too deeply to be processed")
      finally gzip.foreach(_.close())
