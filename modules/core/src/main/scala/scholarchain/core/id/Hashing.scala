package scholarchain.core.id

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.text.Normalizer
import java.util.HexFormat

/** Hashing used by every hash-based stable ID.
  *
  * `digest(domain, f1, ..., fn)` = lowercase hex SHA-256 of the UTF-8 bytes of
  * `domain + "\u0000" + f1 + "\u0000" + ... + "\u0000" + fn`. A field containing NUL is refused
  * (the separator would become ambiguous). SHA-256 is required on every Java SE platform; the full
  * 64 hex characters are kept.
  */
object Hashing:
  def sha256Hex(bytes: Array[Byte]): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

  def digest(domain: String, fields: String*): String =
    val all = domain +: fields
    require(all.forall(_.indexOf('\u0000') < 0), "stable-ID input fields must not contain NUL")
    sha256Hex(all.mkString("\u0000").getBytes(UTF_8))

  /** Streaming form of [[digest]] (Phase 4): `new IncrementalDigest(domain)`, then `add(f1)`, ...,
    * `add(fn)`, then `hex()` equals `digest(domain, f1, ..., fn)` byte for byte, in constant memory
    * (no field list and no concatenated string is built). Each field is fed as NUL + its UTF-8
    * bytes. A field containing NUL is refused, as in [[digest]]; so is a field with an unpaired
    * surrogate, whose UTF-8 bytes could otherwise depend on the neighbouring field. `hex()` may be
    * called once; no field may be added after it.
    */
  final class IncrementalDigest(domain: String):
    private val md = MessageDigest.getInstance("SHA-256")
    private var finished = false
    accept(domain, separator = false)

    private def accept(field: String, separator: Boolean): Unit =
      require(!finished, "the digest is already finished")
      require(field.indexOf('\u0000') < 0, "stable-ID input fields must not contain NUL")
      require(Hashing.wellFormed(field), "stable-ID input fields must not hold unpaired surrogates")
      if separator then md.update(0.toByte)
      md.update(field.getBytes(UTF_8))

    def add(field: String): Unit = accept(field, separator = true)

    def hex(): String =
      require(!finished, "the digest is already finished")
      finished = true
      HexFormat.of().formatHex(md.digest())

  /** Whether `s` has no unpaired UTF-16 surrogate. */
  def wellFormed(s: String): Boolean =
    var i = 0
    var ok = true
    while ok && i < s.length do
      val c = s.charAt(i)
      if Character.isHighSurrogate(c) then
        ok = i + 1 < s.length && Character.isLowSurrogate(s.charAt(i + 1))
        i += 2
      else
        ok = !Character.isLowSurrogate(c)
        i += 1
    ok

  /** `sha256:<hex>` of the NFC-normalized UTF-8 text (field shape of README:2513). */
  def textHash(text: String): String =
    "sha256:" + sha256Hex(Normalizer.normalize(text, Normalizer.Form.NFC).getBytes(UTF_8))

  def isHex64(s: String): Boolean =
    s.length == 64 && s.forall(c => (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))

/** Unsigned code-point order, which equals UTF-8 byte order (Spark's string order). Java's
  * `String.compareTo` uses UTF-16 code units and differs for supplementary characters.
  */
object CodePointOrder:
  def compare(a: String, b: String): Int =
    val x = a.codePoints().toArray
    val y = b.codePoints().toArray
    val n = math.min(x.length, y.length)
    var i = 0
    while i < n && x(i) == y(i) do i += 1
    if i < n then Integer.compare(x(i), y(i)) else Integer.compare(x.length, y.length)

  val ordering: Ordering[String] = (a: String, b: String) => compare(a, b)
