package scholarchain.entityresolution.upstream

import java.io.{ByteArrayInputStream, IOException}
import java.nio.ByteBuffer
import java.nio.channels.{Channels, ReadableByteChannel}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.core.id.Hashing
import scholarchain.entityresolution.io.RunInputs

/** HA30: [[JsonLinesScan]] gives exactly what the whole-file functions give (`Hashing.sha256Hex`,
  * `RunInputs.utf8`, `RunInputs.lines`): the digest, the error text, the line count and every line,
  * for buffers down to 4 bytes so that lines, multi-byte and astral characters and malformed
  * sequences cross buffer boundaries at every offset.
  */
class JsonLinesScanSuite extends munit.FunSuite:
  private lazy val dir: Path = Files.createTempDirectory("er-jsonl-scan")
  private val Buffers = Vector(4, 5, 6, 7, 8, 11, 13, 64, JsonLinesScan.BufferBytes)

  private def scan(bytes: Array[Byte], buffer: Int): (ScannedFile, Vector[(Long, String)]) =
    val p = dir.resolve("f.jsonl")
    Files.write(p, bytes)
    val got = Vector.newBuilder[(Long, String)]
    val s = JsonLinesScan.scan(p, buffer)((n, l) => got += n -> l) match
      case Right(r) => r
      case Left(e)  => throw e
    (s, got.result())

  private def same(bytes: Array[Byte], buffers: Vector[Int] = Buffers): Unit =
    val reference = RunInputs.utf8(bytes).flatMap(RunInputs.lines)
    buffers.foreach { b =>
      val (s, got) = scan(bytes, b)
      val clue = s"buffer $b, ${bytes.length} bytes"
      assertEquals(s.sha256, Hashing.sha256Hex(bytes), clue)
      reference match
        case Left(e) =>
          assertEquals(s.error, Some(e), clue)
        case Right(ls) =>
          assertEquals(s.error, None, clue)
          assertEquals(s.lines, ls.size.toLong, clue)
          assertEquals(got, ls.zipWithIndex.map((l, i) => (i + 1L, l)), clue)
    }

  private def sameText(text: String, buffers: Vector[Int] = Buffers): Unit =
    same(text.getBytes(UTF_8), buffers)

  private def bytes(xs: Int*): Array[Byte] = xs.map(_.toByte).toArray

  test("line structure: empty file, lone newlines, final newline, empty lines, CR") {
    Vector(
      "",
      "\n",
      "\n\n",
      "\n\n\n",
      "a",
      "a\n",
      "a\n\n",
      "\na",
      "\n\na",
      "a\nb",
      "a\nb\n",
      "a\n\nb\n",
      "a\r\nb\n",
      "a\rb",
      "a\n\r\n",
      "\r",
      "\r\n",
      "abc\ndef\nghi\n",
      "{\"a\":1}\n{\"b\":2}"
    ).foreach(t => sameText(t))
  }

  test("multi-byte and astral characters across every buffer boundary") {
    val chunk = "é€😀ü"
    (0 to 16).foreach { off =>
      sameText("x" * off + chunk + "\n" + "y" * (off % 5) + chunk + chunk + "\n")
      sameText("x" * off + chunk) // no final newline
      sameText(("x" * off + "\n") * 3 + chunk + "\n")
    }
  }

  test("long lines and many lines over several default-size buffers") {
    val long = "abé😀" * 100000 // 800 kB of UTF-8 in one line
    sameText(long, Vector(4, 7, 4096, JsonLinesScan.BufferBytes))
    sameText(long + "\n" + long + "\n", Vector(13, JsonLinesScan.BufferBytes))
    val many = (1 to 20000).map(i => s"""{"i":$i,"s":"${"é" * (i % 97)}"}""").mkString("\n")
    sameText(many, Vector(5, 64, JsonLinesScan.BufferBytes))
    sameText(many + "\n", Vector(JsonLinesScan.BufferBytes))
  }

  test("invalid UTF-8 at every offset: the same first error as the whole-file decoder") {
    val bad = Vector(
      bytes(0xff),
      bytes(0x80),
      bytes(0xc3),
      bytes(0xc3, 0x28),
      bytes(0xc0, 0x80),
      bytes(0xe2, 0x82),
      bytes(0xe2, 0x28, 0xa1),
      bytes(0xe0, 0x80, 0x80),
      bytes(0xed, 0xa0, 0x80),
      bytes(0xf0, 0x9f, 0x98),
      bytes(0xf0, 0x80, 0x80, 0x80),
      bytes(0xf4, 0x90, 0x80, 0x80),
      bytes(0xf8, 0x88, 0x80, 0x80, 0x80)
    )
    val ascii = "a\nbc".getBytes(UTF_8)
    val astral = "😀".getBytes(UTF_8)
    bad.foreach { b =>
      (0 to 9).foreach { off =>
        val prefix = Array.fill(off)('x'.toByte)
        same(prefix ++ b, Vector(4, 5, 6, 7, 8, 11))
        same(prefix ++ b ++ ascii, Vector(4, 5, 6, 7, 8, 11))
        same(prefix ++ astral ++ b ++ astral ++ "\n".getBytes(UTF_8), Vector(4, 5, 7, 13))
      }
    }
  }

  test("a UTF-8 error wins over an earlier line error; the digest is always complete") {
    same(bytes(0x0a, 0x61, 0x0a, 0xff)) // "\na\n" (line 1 empty), then an invalid byte
    same("a\n\nb\n".getBytes(UTF_8) ++ bytes(0xe2, 0x82))
    same("a\rb\n".getBytes(UTF_8) ++ Array.fill(100)('z'.toByte) ++ bytes(0xc3))
  }

  test("an exception of the line callback is rethrown, not taken for a read failure") {
    val p = dir.resolve("cb.jsonl")
    Files.write(p, "a\nb\n".getBytes(UTF_8))
    val boom = IllegalStateException("boom")
    val e = intercept[IllegalStateException](
      JsonLinesScan.scan(p)((n, _) => if n == 2 then throw boom)
    )
    assert(e eq boom)
  }

  test("a file that cannot be read is a Left, not an exception") {
    JsonLinesScan.scan(dir.resolve("absent.jsonl"))((_, _) => ()) match
      case Left(_)  => ()
      case Right(s) => fail(s"an absent file was read: $s")
  }

  /** A channel over `text` whose close fails with `closeFailure`. */
  private def failingClose(text: String, closeFailure: IOException): () => ReadableByteChannel =
    () =>
      val inner = Channels.newChannel(ByteArrayInputStream(text.getBytes(UTF_8)))
      new ReadableByteChannel:
        def read(dst: ByteBuffer): Int = inner.read(dst)
        def isOpen(): Boolean = inner.isOpen()
        def close(): Unit =
          inner.close()
          throw closeFailure

  test("a callback exception survives a failing close; the close failure is suppressed") {
    val boom = IllegalStateException("boom")
    val closing = IOException("close failed")
    val onLine: (Long, String) => Unit = (n, _) => if n == 2 then throw boom
    val e = intercept[IllegalStateException](
      JsonLinesScan.scanChannel(failingClose("a\nb\n", closing), 64)(onLine)
    )
    assert(e eq boom)
    assertEquals(e.getSuppressed.toVector, Vector[Throwable](closing))
  }

  test("a close failure without a callback exception is a read failure (Left)") {
    val closing = IOException("close failed")
    JsonLinesScan.scanChannel(failingClose("a\n", closing), 64)((_, _) => ()) match
      case Left(e)  => assert(e eq closing)
      case Right(s) => fail(s"a failed close was accepted: $s")
  }

  test("the default buffer is 64 KiB") {
    // tests/entity-resolution ProjectionReadingAdversarialSuite hard-codes 1 << 16 as this size
    assertEquals(JsonLinesScan.BufferBytes, 65536)
  }
