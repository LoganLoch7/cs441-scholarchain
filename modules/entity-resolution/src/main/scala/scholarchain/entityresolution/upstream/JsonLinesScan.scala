package scholarchain.entityresolution.upstream

import java.nio.{ByteBuffer, CharBuffer}
import java.nio.channels.ReadableByteChannel
import java.nio.charset.{CharacterCodingException, CoderResult, CodingErrorAction}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.HexFormat

import scala.util.Using
import scala.util.control.NonFatal

/** The result of streaming one JSON Lines file ([[JsonLinesScan.scan]]).
  *
  * @param sha256
  *   SHA-256 of the exact bytes of the whole file (always complete, also after an error)
  * @param lines
  *   number of lines (meaningful only when there is no error)
  * @param utf8Error
  *   the first strict UTF-8 error, worded exactly as `RunInputs.utf8`
  * @param lineError
  *   the first line-structure error, worded exactly as `RunInputs.lines`
  */
private[upstream] final case class ScannedFile(
    sha256: String,
    lines: Long,
    utf8Error: Option[String],
    lineError: Option[String]
):
  /** The error `RunInputs.utf8(bytes).flatMap(RunInputs.lines)` reports for the same bytes. */
  def error: Option[String] = utf8Error.orElse(lineError)

/** Streaming form of `RunInputs.utf8` + `RunInputs.lines` + `Hashing.sha256Hex` for the upstream
  * projection's ER-input reading (HA30; SPEC.md section 28). A file is read once through a bounded
  * byte buffer; no whole-file byte array, decoded text or line collection is built. Only the
  * current line is held (a `StringBuilder`, as long as the longest line).
  *
  * Same semantics as the whole-file functions:
  *   - strict UTF-8 (malformed input is an error, never replaced); a UTF-8 error anywhere wins over
  *     a line error;
  *   - lines are `\n` separated with an optional final newline; a file that is empty or exactly
  *     `\n` has no lines; the first empty line or line with a carriage return is the line error.
  *
  * `onLine(n, line)` receives each 1-based line in order while no UTF-8 or line error has been
  * seen. An error may be found after lines were delivered (e.g. invalid UTF-8 near the end); the
  * caller must therefore treat what it built from a file as tentative until the result is known.
  */
private[upstream] object JsonLinesScan:
  val BufferBytes: Int = 1 << 16

  /** The text of the decoder's own exception for this result (as the whole-file decoder throws). */
  private def message(cr: CoderResult): String =
    try
      cr.throwException()
      s"not valid UTF-8: $cr"
    catch case e: CharacterCodingException => s"not valid UTF-8: ${e.getMessage}"

  /** Streams `p`. A failure to open, read or close the file is a Left (the exception). An exception
    * thrown by `onLine` is rethrown unchanged, never reported as a read failure; if closing the
    * file then fails too, that exception is added to it as suppressed.
    */
  def scan(p: Path, bufferBytes: Int = BufferBytes)(
      onLine: (Long, String) => Unit
  ): Either[Throwable, ScannedFile] =
    scanChannel(() => Files.newByteChannel(p), bufferBytes)(onLine)

  /** [[scan]] over the channel `open` returns (opened inside the scan; tests supply failing ones).
    */
  private[upstream] def scanChannel(open: () => ReadableByteChannel, bufferBytes: Int)(
      onLine: (Long, String) => Unit
  ): Either[Throwable, ScannedFile] =
    require(bufferBytes >= 4, "the buffer must hold the longest UTF-8 sequence")
    var inCallback = false
    val md = MessageDigest.getInstance("SHA-256")
    val decoder = UTF_8
      .newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
    val in = ByteBuffer.allocate(bufferBytes)
    val out = CharBuffer.allocate(bufferBytes)
    val line = new java.lang.StringBuilder
    var utf8Error: Option[String] = None
    var lineError: Option[String] = None
    var lines = 0L
    var chars = 0L
    var lineLength = 0L
    var carriageReturn = false
    var lastNewline = false
    // a newline as the very first character is line 1 (empty) only if more text follows:
    // a file that is exactly "\n" has no lines
    var firstNewlinePending = false

    def complete(): Unit =
      lines += 1
      if lineError.isEmpty then
        if lineLength == 0 then lineError = Some(s"line $lines is empty")
        else if carriageReturn then lineError = Some(s"line $lines contains a carriage return")
        else
          val text = line.toString
          inCallback = true
          onLine(lines, text)
          inCallback = false
      line.setLength(0)
      lineLength = 0
      carriageReturn = false

    def consume(cb: CharBuffer): Unit =
      while cb.hasRemaining do
        val c = cb.get()
        if firstNewlinePending then
          firstNewlinePending = false
          complete()
        if c == '\n' then
          if chars == 0 then firstNewlinePending = true else complete()
          lastNewline = true
        else
          if c == '\r' then carriageReturn = true
          if lineError.isEmpty then line.append(c)
          lineLength += 1
          lastNewline = false
        chars += 1

    def decode(endOfInput: Boolean): Unit =
      var more = true
      while more do
        val cr = decoder.decode(in, out, endOfInput)
        out.flip()
        consume(out)
        out.clear()
        if cr.isError then
          utf8Error = Some(message(cr))
          more = false
        else if cr.isUnderflow then more = false
      if endOfInput && utf8Error.isEmpty then
        var flushing = true
        while flushing do
          val cr = decoder.flush(out)
          out.flip()
          consume(out)
          out.clear()
          if cr.isError then
            utf8Error = Some(message(cr))
            flushing = false
          else if cr.isUnderflow then flushing = false

    try
      // Using.resource: when the body throws (e.g. onLine) and close throws too, the close
      // exception is added as suppressed and the body's exception is thrown unchanged
      Using.resource(open()) { channel =>
        var eof = false
        while !eof do
          val n = channel.read(in)
          if n < 0 then eof = true
          else if n > 0 then md.update(in.array, in.arrayOffset + in.position - n, n)
          if utf8Error.isEmpty then
            in.flip()
            decode(eof)
            // the decoder leaves at most an incomplete sequence (< 4 bytes) unconsumed
            in.compact()
          else in.clear()
      }
      // a file that is exactly "\n" (first newline still pending) has no lines; a final newline
      // ends the last line, otherwise the text after the last newline is the last line
      if utf8Error.isEmpty && !firstNewlinePending && chars > 0 && !lastNewline then complete()
      Right(ScannedFile(HexFormat.of().formatHex(md.digest()), lines, utf8Error, lineError))
    catch
      case NonFatal(e) =>
        if inCallback then throw e
        Left(e)
