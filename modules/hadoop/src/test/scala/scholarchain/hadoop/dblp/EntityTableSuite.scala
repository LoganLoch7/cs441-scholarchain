package scholarchain.hadoop.dblp

import java.nio.charset.StandardCharsets.US_ASCII

import scholarchain.core.id.Hashing
import scholarchain.hadoop.TestSupport

class EntityTableSuite extends munit.FunSuite:

  private val dtd = TestSupport.bytes(TestSupport.fixture("synthetic-entities.dtd"))

  private def table(text: String, max: Int = 100) =
    val b = text.getBytes(US_ASCII)
    EntityTable.load(b, Hashing.sha256Hex(b), 1 << 20, max)

  test("the pinned synthetic DTD: 4 character entities; parameter and commented ones ignored"):
    val t = EntityTable
      .load(dtd, TestSupport.SyntheticDtdSha256, 1 << 20, 4096)
      .fold(e => fail(e), identity)
    assertEquals(t.codePoints, Map("uuml" -> 252, "eacute" -> 233, "szlig" -> 223, "auml" -> 228))
    assertEquals(t.parameterEntitiesIgnored, 1)
    assertEquals(t.sha256, TestSupport.SyntheticDtdSha256)
    assertEquals(t.replacement("uuml"), Some("&#252;"))
    assertEquals(t.replacement("commented"), None)

  test("a DTD whose SHA-256 differs from the pin is refused"):
    val e = EntityTable.load(dtd, "0" * 64, 1 << 20, 4096)
    assert(e.left.exists(_.contains("does not match")), e)

  test("size and count bounds"):
    assert(EntityTable.load(dtd, TestSupport.SyntheticDtdSha256, 10, 4096).isLeft)
    assert(EntityTable.load(dtd, TestSupport.SyntheticDtdSha256, 1 << 20, 3).isLeft)

  test("external, markup-valued, multi-character and NDATA entities are refused"):
    assert(table("<!ENTITY x SYSTEM \"file:///etc/hostname\">").isLeft)
    assert(table("<!ENTITY x PUBLIC \"-//x//EN\" \"http://127.0.0.1:9/x\">").isLeft)
    assert(table("<!ENTITY x \"<b>bold</b>\">").isLeft)
    assert(table("<!ENTITY x \"&#65;&#66;\">").isLeft)
    assert(table("<!ENTITY x \"&#65;\" NDATA gif>").isLeft)
    assert(table("<!ENTITY x \"&#xD800;\">").isLeft, "a surrogate is not an XML character")
    assert(table("<!ENTITY x \"&#65;\"><!ENTITY x \"&#66;\">").isLeft, "declared twice")

  test("hexadecimal references and a non-BMP code point are accepted"):
    val t = table("<!ENTITY a \"&#x41;\"><!ENTITY s \"&#x1D49C;\">").fold(e => fail(e), identity)
    assertEquals(t.codePoints, Map("a" -> 0x41, "s" -> 0x1d49c))
