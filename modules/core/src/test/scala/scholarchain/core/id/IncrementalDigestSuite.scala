package scholarchain.core.id

/** Hashing.IncrementalDigest is byte-equivalent to Hashing.digest (Phase 4 block membership). */
class IncrementalDigestSuite extends munit.FunSuite:
  private def cp(points: Int*): String = new String(points.toArray, 0, points.length)

  private def incremental(domain: String, fields: String*): String =
    val d = Hashing.IncrementalDigest(domain)
    fields.foreach(d.add)
    d.hex()

  test("incremental == Hashing.digest for several inputs"):
    val inputs = Vector(
      Vector.empty[String],
      Vector(""),
      Vector("", ""),
      Vector("a", "b"),
      Vector("blocking-v1", "block:v1:" + "0" * 64, "mention:dblp:conf/x/A#1"),
      Vector("rt:" + cp(0x738b, 0x4f1f), cp(0x1f600)),
      Vector("Jo" + cp(0xe3) + "o", cp(0x304b, 0x3099))
    )
    for fields <- inputs do
      assertEquals(
        incremental("candidate-block-members", fields*),
        Hashing.digest("candidate-block-members", fields*),
        fields.toString
      )

  test("independent vectors (Python hashlib over NUL-joined UTF-8)"):
    assertEquals(
      incremental("candidate-block-members"),
      "3db90022f3a8a06427a5555525fc9400f183754d2f233f1fb66f3c2d87da5ce5"
    )
    assertEquals(
      incremental("candidate-block-members", "a", "b"),
      "cab71659ef20f079e6175284959312e8f9904954de0cf0c49b7f4587f8f99fc1"
    )
    assertEquals(
      incremental("x", ""),
      "14f825b2bbc32dd8d196367fa8776873069c12a8954d8da7513aa7704ddd09eb"
    )
    assertEquals(
      incremental("candidate-block-members", "rt:" + cp(0x738b, 0x4f1f), cp(0x1f600)),
      "c4c9c18b0203a1d6715ac481eeb571415e34e469621ec6b0403ab0f4e8bcef08"
    )

  test("NUL, unpaired surrogates and use after hex() are refused"):
    val d = Hashing.IncrementalDigest("d")
    intercept[IllegalArgumentException](d.add("a" + cp(0) + "b"))
    intercept[IllegalArgumentException](d.add(cp(0x1f600).take(1)))
    intercept[IllegalArgumentException](Hashing.IncrementalDigest("a" + cp(0)))
    d.add("ok")
    d.hex()
    intercept[IllegalArgumentException](d.add("late"))
    intercept[IllegalArgumentException](d.hex())
    assert(Hashing.wellFormed(cp(0x1f600)))
    assert(!Hashing.wellFormed(cp(0x1f600).drop(1)))
