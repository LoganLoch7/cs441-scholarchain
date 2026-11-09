package scholarchain.core.blocking

import scala.math.BigDecimal.RoundingMode

/** Similarity primitives of features-v1 (entity-resolution-engineer specification, section 4).
  */
object Similarity:
  private def codePoints(s: String): Array[Int] = s.codePoints().toArray

  /** Jaro similarity over code points: window `w = max(0, floor(max(la, lb) / 2) - 1)`; greedy left
    * to right over `a`, each code point taking the first unmatched equal code point of `b` within
    * `[i - w, i + w]`; `t` = half the positions where the two matched sequences differ; 0 when
    * nothing matches.
    */
  def jaro(a: String, b: String): Double =
    val x = codePoints(a)
    val y = codePoints(b)
    val w = math.max(0, math.max(x.length, y.length) / 2 - 1)
    val used = Array.fill(y.length)(false)
    val matchedA = Vector.newBuilder[Int]
    for i <- x.indices do
      var j = math.max(0, i - w)
      val end = math.min(y.length - 1, i + w)
      var found = false
      while !found && j <= end do
        if !used(j) && y(j) == x(i) then
          used(j) = true
          matchedA += x(i)
          found = true
        j += 1
    val ma = matchedA.result()
    val mb = y.indices.filter(used(_)).map(y(_)).toVector
    val m = ma.size
    if m == 0 then 0.0
    else
      val t = ma.indices.count(k => ma(k) != mb(k)) / 2.0
      (m.toDouble / x.length + m.toDouble / y.length + (m - t) / m) / 3.0

  /** Jaro-Winkler: `jaro + l * 0.1 * (1 - jaro)`, `l` the common code-point prefix capped at 4; no
    * boost threshold.
    */
  def jaroWinkler(a: String, b: String): Double =
    val j = jaro(a, b)
    val x = codePoints(a)
    val y = codePoints(b)
    var l = 0
    while l < 4 && l < x.length && l < y.length && x(l) == y(l) do l += 1
    j + l * 0.1 * (1 - j)

  /** Jaccard similarity of two sets; `None` when both are empty. */
  def jaccard[A](a: Set[A], b: Set[A]): Option[Double] =
    val union = a.union(b)
    Option.when(union.nonEmpty)(a.intersect(b).size.toDouble / union.size)

  /** Length of a longest common subsequence. */
  def lcsLength[A](a: Seq[A], b: Seq[A]): Int =
    val xs = a.toVector
    val ys = b.toVector
    val prev = Array.fill(ys.size + 1)(0)
    val cur = Array.fill(ys.size + 1)(0)
    for i <- xs.indices do
      for j <- ys.indices do
        cur(j + 1) =
          if xs(i) == ys(j) then prev(j) + 1 else math.max(prev(j + 1), cur(j))
      Array.copy(cur, 0, prev, 0, cur.length)
    prev(ys.size)

  /** Rounds a finite value HALF_EVEN to 6 decimals. The rounding is applied to the decimal form
    * given by `Double.toString` (`BigDecimal(d)`), not to the exact binary value of `d`.
    */
  def round6(d: Double): Double =
    require(!d.isNaN && !d.isInfinite, s"feature value $d is not finite")
    BigDecimal(d).setScale(6, RoundingMode.HALF_EVEN).toDouble
