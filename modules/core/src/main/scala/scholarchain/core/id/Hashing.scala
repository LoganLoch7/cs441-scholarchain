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
