package scholarchain.core.id

import scholarchain.core.id.BucketedMultisetDigest.{BucketBuilder, BucketResult, Profile}
import scholarchain.core.model.LogicalContentDigestV2

/** The shared bucketed multiset digest (SPEC-P6-SCALE-V2 section 0), exercised through crafted
  * element hashes (test seam: no real collision is ever needed).
  */
class BucketedMultisetDigestSuite extends munit.FunSuite:
  private val p: Profile = LogicalContentDigestV2.Profile

  /** A 64-hex hash in bucket `b` (first three hex digits) with a distinguishing tail. */
  private def h(b: Int, tail: Char): String = f"$b%03x" + tail.toString * 61

  private def bucket(b: Int, pairs: (String, Long)*): BucketResult =
    val builder = BucketBuilder(p, b)
    pairs.foreach((x, m) => assertEquals(builder.add(x, m), Right(())))
    builder.result().fold(e => fail(e), identity)

  test("bucket = first three hex digits (top 12 bits, unsigned)"):
    assertEquals(BucketedMultisetDigest.bucketOf("0" * 64), Right(0))
    assertEquals(BucketedMultisetDigest.bucketOf("fff" + "0" * 61), Right(4095))
    assertEquals(BucketedMultisetDigest.bucketOf("37f671c3" + "0" * 56), Right(895))
    assert(BucketedMultisetDigest.bucketOf("ABC" + "0" * 61).isLeft)
    assert(BucketedMultisetDigest.bucketOf("0" * 63).isLeft)

  test("the bucket digest follows the specified framing exactly"):
    val x = h(895, 'a')
    val expected =
      Hashing.digest("logical-content-v2-bucket", "4096", "895", x, "2", "1", "2")
    assertEquals(bucket(895, x -> 2L).digest, expected)
    assertEquals(bucket(895, x -> 2L).distinct, 1L)
    assertEquals(bucket(895, x -> 2L).elements, 2L)

  test("the empty multiset has the specified value"):
    assertEquals(
      BucketedMultisetDigest.combine(p, Vector.empty).map(_.hex),
      Right(Hashing.digest("logical-content-v2", "4096", "0", "0"))
    )

  test("combine is independent of arrival order and equals the in-memory reference"):
    val r1 = bucket(1, h(1, 'a') -> 1L, h(1, 'b') -> 3L)
    val r2 = bucket(7, h(7, 'c') -> 2L)
    val r3 = bucket(4095, h(4095, 'd') -> 1L)
    val a = BucketedMultisetDigest.combine(p, Vector(r1, r2, r3))
    val b = BucketedMultisetDigest.combine(p, Vector(r3, r1, r2))
    assertEquals(a, b)
    val ref = BucketedMultisetDigest.ofHashes(
      p,
      Vector(h(7, 'c'), h(1, 'b'), h(4095, 'd'), h(1, 'b'), h(1, 'a'), h(7, 'c'), h(1, 'b'))
    )
    assertEquals(a, ref)
    assertEquals(a.map(r => (r.distinct, r.elements)), Right((4L, 7L)))

  test("pre-aggregated multiplicities equal repeated elements"):
    val x = h(3, 'e')
    assertEquals(
      BucketedMultisetDigest.ofCounts(p, Vector(x -> 3L)),
      BucketedMultisetDigest.ofHashes(p, Vector(x, x, x))
    )

  test("different (hash, multiplicity) splits inside one bucket give different digests"):
    val x = h(9, 'a')
    val y = h(9, 'b')
    val two = BucketedMultisetDigest.ofCounts(p, Vector(x -> 2L))
    val split = BucketedMultisetDigest.ofCounts(p, Vector(x -> 1L, y -> 1L))
    assertNotEquals(two, split)
    assertNotEquals(
      BucketedMultisetDigest.ofCounts(p, Vector(x -> 1L)),
      BucketedMultisetDigest.ofCounts(p, Vector(x -> 2L))
    )

  test("the builder fails closed"):
    val x = h(5, 'a')
    val y = h(5, 'b')
    def fresh = BucketBuilder(p, 5)
    assert(fresh.add(h(6, 'a'), 1).isLeft, "wrong bucket")
    assert(fresh.add(x, 0).isLeft, "multiplicity 0")
    assert(fresh.add(x, -1).isLeft, "negative multiplicity")
    assert(fresh.add("x" * 64, 1).isLeft, "malformed")
    val unsorted = fresh
    assertEquals(unsorted.add(y, 1), Right(()))
    assert(unsorted.add(x, 1).isLeft, "descending")
    assert(unsorted.result().isLeft, "a failed builder has no result")
    val repeated = fresh
    assertEquals(repeated.add(x, 1), Right(()))
    assert(repeated.add(x, 1).isLeft, "a repeated hash means incomplete aggregation")
    assert(fresh.result().isLeft, "an empty bucket has no digest")
    val overflow = fresh
    assertEquals(overflow.add(x, Long.MaxValue), Right(()))
    assert(overflow.add(y, Long.MaxValue).isLeft, "overflow")

  test("combine rejects split buckets, bad indexes and inconsistent totals"):
    val r = bucket(2, h(2, 'a') -> 1L)
    assert(BucketedMultisetDigest.combine(p, Vector(r, r)).isLeft, "bucket reported twice")
    assert(BucketedMultisetDigest.combine(p, Vector(r.copy(bucket = 4096))).isLeft)
    assert(BucketedMultisetDigest.combine(p, Vector(r.copy(bucket = -1))).isLeft)
    assert(BucketedMultisetDigest.combine(p, Vector(r.copy(elements = 0))).isLeft)
    assert(BucketedMultisetDigest.combine(p, Vector(r.copy(distinct = 0))).isLeft)
    assert(BucketedMultisetDigest.combine(p, Vector(r.copy(digest = "z"))).isLeft)
    val big = r.copy(distinct = Long.MaxValue, elements = Long.MaxValue)
    assert(
      BucketedMultisetDigest.combine(p, Vector(big, big.copy(bucket = 3))).isLeft,
      "total overflow"
    )

  test("only B = 4096 profiles exist"):
    intercept[IllegalArgumentException](Profile("a", "b", "c", 1024))
