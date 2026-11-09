package scholarchain.hadoop.io

import java.io.InputStream

/** A forward-only byte cursor over a stream with bounded look-ahead. `pos` is the absolute offset
  * of the next unread byte (the stream is assumed to start at `startPos`).
  */
final class ByteCursor(in: InputStream, startPos: Long, bufferSize: Int = 65536):
  require(bufferSize >= 256, "buffer too small for tag look-ahead")
  private val buf = new Array[Byte](bufferSize)
  private var len = 0
  private var idx = 0
  private var base = startPos
  private var eof = false

  def pos: Long = base + idx

  /** Ensures at least `need` unread bytes are buffered; false when the stream ends first. */
  private def fill(need: Int): Boolean =
    require(need <= bufferSize, s"look-ahead $need exceeds the buffer")
    if len - idx >= need then true
    else
      if idx > 0 then
        System.arraycopy(buf, idx, buf, 0, len - idx)
        base += idx
        len -= idx
        idx = 0
      while len < need && !eof do
        val n = in.read(buf, len, buf.length - len)
        if n < 0 then eof = true else len += n
      len - idx >= need

  /** The unsigned byte `k` positions ahead, or -1 past the end of the stream. */
  def peek(k: Int): Int =
    if fill(k + 1) then buf(idx + k) & 0xff else -1

  /** Consumes and returns the next unsigned byte, or -1 at the end of the stream. */
  def next(): Int =
    if fill(1) then
      val b = buf(idx) & 0xff
      idx += 1
      b
    else -1

  /** Whether the bytes ahead equal `ascii`. */
  def startsWith(ascii: Array[Byte], from: Int = 0): Boolean =
    var i = 0
    var ok = true
    while ok && i < ascii.length do
      ok = peek(from + i) == (ascii(i) & 0xff)
      i += 1
    ok

  /** Skips `n` bytes (fewer at the end of the stream). */
  def skip(n: Long): Unit =
    var left = n
    while left > 0 && next() >= 0 do left -= 1
