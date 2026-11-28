package scholarchain.entityresolution.upstream

import scala.collection.mutable

import scholarchain.core.id.CodePointOrder

/** Connected components of a set of links between references (the applied ACCEPTED decisions of the
  * upstream projection). Stack-safe: an iterative union-find with path compression and union by
  * size, so a long chain of links never recurses.
  *
  * Observable results are a function of the links only, never of which element became a union-find
  * root or of the link order:
  *   - `key(r)`: the code-point-minimum member of r's component (the component key);
  *   - `components`: component key -> members;
  *   - `componentOf(r)`: r's component, or `Set(r)` for a reference no link names.
  *
  * `components` has the same keys and members as the earlier recursive implementation (whose root
  * was always the code-point-minimum member) and is built the same way (`groupBy`, then `toMap`),
  * so its iteration order, which the immutable HashMap fixes by key hash, is the same too, except
  * among keys with equal `String.hashCode`. The earlier order of those depended on the growth
  * history of a mutable HashMap; here the references are grouped in code-point order, so colliding
  * keys appear in code-point order.
  */
private[upstream] final class Components private (
    index: mutable.HashMap[String, Int],
    parent: Array[Int],
    minOf: Array[String]
):
  def contains(r: String): Boolean = index.contains(r)

  /** The component key of a linked reference (its code-point-minimum member). */
  def key(r: String): String = minOf(Components.root(parent, index(r)))

  val components: Map[String, Set[String]] =
    val refs = index.keys.toVector.sorted(using CodePointOrder.ordering)
    refs.groupBy(key).view.mapValues(_.toSet).toMap

  def componentOf(r: String): Set[String] = if contains(r) then components(key(r)) else Set(r)

private[upstream] object Components:
  /** Iterative find with path compression. */
  private def root(parent: Array[Int], i0: Int): Int =
    var r = i0
    while parent(r) != r do r = parent(r)
    var i = i0
    while parent(i) != r do
      val next = parent(i)
      parent(i) = r
      i = next
    r

  /** The components of `links` (endpoint pairs). */
  def of(links: Iterable[(String, String)]): Components =
    val index = mutable.HashMap.empty[String, Int]
    val elems = mutable.ArrayBuffer.empty[String]
    def id(r: String): Int =
      if !index.contains(r) then
        index.update(r, elems.size)
        elems += r
      index(r)
    val pairs = links.iterator.map((a, b) => (id(a), id(b))).toVector
    val n = elems.size
    val parent = Array.tabulate(n)(identity)
    val size = Array.fill(n)(1)
    val minOf = elems.toArray
    pairs.foreach { (x, y) =>
      val a = root(parent, x)
      val b = root(parent, y)
      if a != b then
        val (big, small) = if size(a) >= size(b) then (a, b) else (b, a)
        parent(small) = big
        size(big) += size(small)
        if CodePointOrder.compare(minOf(small), minOf(big)) < 0 then minOf(big) = minOf(small)
    }
    new Components(index, parent, minOf)
