package scholarchain.core.p6

import scholarchain.core.Fixtures
import scholarchain.core.P6Fixtures.edgeSupport
import scholarchain.core.id.{BucketedMultisetDigest, RunId}
import scholarchain.core.json.Wire
import scholarchain.core.model.{CoauthorEdgeSupport, LogicalContentDigest}
import scholarchain.core.model.{LogicalContentDigestV2, LogicalContentDigests}

/** logical-content-v2 (SPEC-P6-SCALE-V2 section 1). The golden vectors were computed by an
  * independent Python reference (spec Appendix A).
  */
class LogicalContentV2Suite extends munit.FunSuite:
  private val a = """{"k":"a"}"""
  private val b = """{"k":"b"}"""
  private val x = """{"k":"c5986"}"""

  private def v2(lines: String*): String =
    LogicalContentDigestV2.of(lines.toVector).fold(e => fail(e), identity)

  test("golden line hashes and buckets"):
    val ha = "37f671c3caedaf20c6237ef71194897a67a4662bbd0de623257f36f967c27add"
    val hb = "11cc16059f4c2c194ce45bf6d65c3085b075a75332f8b1ff1db7f76e82d6a95d"
    val hx = "37fbc9ac6d1e08dd72dfaae7000c5de344288a69999ac680feb1ffad9125274e"
    assertEquals(LogicalContentDigestV2.lineHash(a), Right(ha))
    assertEquals(LogicalContentDigestV2.lineHash(b), Right(hb))
    assertEquals(LogicalContentDigestV2.lineHash(x), Right(hx))
    assertEquals(LogicalContentDigestV2.bucketOf(ha), Right(895))
    assertEquals(LogicalContentDigestV2.bucketOf(hb), Right(284))
    assertEquals(LogicalContentDigestV2.bucketOf(hx), Right(895))

  test("golden table digests (spec 1.6)"):
    val expected = Vector(
      Vector() -> "11b1d06659025123565d7d04012ca1ae6fe25a663c153c637baafda14b836b98",
      Vector(a) -> "4726e103b257b515b404b2e225f44e13659ec1e948316035f677db48230198c7",
      Vector(a, b) -> "acbda5c20e1da531f897205ff328c47e955a655e36ddebbc74167bf43b0a022a",
      Vector(b, a) -> "acbda5c20e1da531f897205ff328c47e955a655e36ddebbc74167bf43b0a022a",
      Vector(a, a) -> "c34200c3e469d3e228c1737753f2519f5b381e0d2061e31cd47ccdf78b840495",
      Vector(a, a, a) -> "2c4cc78be3c613a7fedc1dbb147beeed3a4be73707ba035a104c55c6512ce9a1",
      Vector(a, a, b) -> "31fd9eaa16b58feeaeee051840d402667942af4908f8065eca7a9bea391d020b",
      Vector(a, x) -> "e2a4c76e614de70b55294cb46ff5462b107c60a8bdb1cc53dc9202b1d84809df"
    )
    expected.foreach((ls, d) => assertEquals(v2(ls*), "sha256:" + d, ls.toString))

  test("the [a, a] bucket digest matches the vector"):
    val builder = LogicalContentDigestV2.bucketBuilder(895)
    assertEquals(builder.add(LogicalContentDigestV2.lineHash(a).toOption.get, 2), Right(()))
    assertEquals(
      builder.result().map(_.digest),
      Right("9db0d1940a4673d9ea3daea5ad8c75cd79b7cd58d970c5d65f9a4672a43e5cb9")
    )

  test("v1 is unchanged (frozen values for the same inputs)"):
    val expected = Vector(
      Vector() -> "65542b91e26608d8849fddeff2b39090a8769e39eccfe6b7d01bd9c624448844",
      Vector(a) -> "a8eb92d6d840c1123a068ca5481459e995d3d133d35c1fe1452409c275d9231d",
      Vector(a, b) -> "6b1da6b43783b8bba465b09d59fc69ceba89852f2b4966b7428ac162abac31e3",
      Vector(a, a) -> "08a7df68a4e645a08919a3eb28b5937ee70f541797ed0ab26b5e3c74d7936b39",
      Vector(a, a, a) -> "0ba805d9cefef654b7346e196d77ecde0278d8687986ee9e989b3ccbe5a560f4",
      Vector(a, a, b) -> "08c498c2ed17639a5c5c3cfc06ffb803104af46f82074f9b1b194c96ec349ba9",
      Vector(a, x) -> "c50506093ab2f45239d4d8d41ef43ece98021be76ec29500b493aadcba1c6a40"
    )
    expected.foreach((ls, d) => assertEquals(LogicalContentDigest.of(ls), "sha256:" + d))
    assertNotEquals(LogicalContentDigest.of(Vector(a)), v2(a))

  test("every permutation of a multiset gives one digest; layout does not matter"):
    val lines = Vector(a, b, x, a, """{"k":"d"}""", """{"k":"é𝄞"}""")
    val digests = lines.permutations.take(120).map(ls => v2(ls*)).toSet
    assertEquals(digests.size, 1)
    // distributed shape: aggregate, then one builder per bucket, arbitrary arrival order
    val hashes = lines.map(l => LogicalContentDigestV2.lineHash(l).toOption.get)
    val counts = hashes.groupBy(identity).view.mapValues(_.size.toLong).toVector
    val results = counts
      .groupBy((hh, _) => LogicalContentDigestV2.bucketOf(hh).toOption.get)
      .toVector
      .reverse
      .map { (bk, ps) =>
        val builder = LogicalContentDigestV2.bucketBuilder(bk)
        ps.sortBy(_._1).foreach((hh, m) => builder.add(hh, m))
        builder.result().toOption.get
      }
    assertEquals(
      LogicalContentDigestV2.combine(results).map("sha256:" + _.hex),
      Right(v2(lines*))
    )

  test("sensitive to one character, one duplicate and the bucket layout"):
    val base = v2(a, b)
    assertNotEquals(v2(a, """{"k":"c"}"""), base)
    assertNotEquals(v2(a, b, b), base)
    assertNotEquals(v2(a, x), v2(a, b))
    assertNotEquals(v2(a), v2(a, a))

  test("rows from two runs agree; content changes do not"):
    val other = Fixtures.right(RunId.parse("run-11111111-2222-4333-8444-555555555555"))
    def lines(es: Vector[CoauthorEdgeSupport]) =
      es.map(e => LogicalContentDigest.runIndependentLine(Wire.encode(e).toOption.get).toOption.get)
    val rows = Vector(edgeSupport, edgeSupport.copy(workId = Fixtures.workId, year = 2024))
    val rerun = rows.map(r => r.copy(provenance = r.provenance.copy(runId = other))).reverse
    assertEquals(v2(lines(rows)*), v2(lines(rerun)*))
    assertNotEquals(v2(lines(rows)*), v2(lines(rows.updated(0, rows(0).copy(year = 2022)))*))

  test("line hash rejects raw control characters and unpaired surrogates"):
    assert(LogicalContentDigestV2.lineHash("{\"k\":\"a\u0001\"}").isLeft)
    assert(LogicalContentDigestV2.lineHash("{\"k\":\"a\nb\"}").isLeft)
    assert(LogicalContentDigestV2.lineHash("{\"k\":\"\ud800\"}").isLeft)
    assert(LogicalContentDigestV2.of(Vector(a, "{\"k\":\"\udc00\"}")).isLeft)
    assert(LogicalContentDigestV2.lineHash("{\"k\":\"𝄞\"}").isRight)

  test("version-aware comparison refuses mixed or unknown versions"):
    val d = v2(a)
    assertEquals(
      LogicalContentDigests.compare("logical-content-v2", d, "logical-content-v2", d),
      Right(true)
    )
    assertEquals(
      LogicalContentDigests.compare("logical-content-v2", d, "logical-content-v2", v2(b)),
      Right(false)
    )
    assert(
      LogicalContentDigests
        .compare("logical-content-v1", LogicalContentDigest.of(Vector(a)), "logical-content-v2", d)
        .isLeft
    )
    assert(LogicalContentDigests.compare("logical-content-v3", d, "logical-content-v3", d).isLeft)

  test("one million identical rows aggregate to a single (hash, multiplicity) pair"):
    val h = LogicalContentDigestV2.lineHash(a).toOption.get
    val viaCounts =
      BucketedMultisetDigest.ofCounts(LogicalContentDigestV2.Profile, Vector(h -> 1000000L))
    val viaRows = BucketedMultisetDigest.ofHashes(
      LogicalContentDigestV2.Profile,
      Iterator.fill(1000000)(h).toVector
    )
    assertEquals(viaCounts, viaRows)
    assertEquals(viaCounts.map(r => (r.distinct, r.elements)), Right((1L, 1000000L)))
