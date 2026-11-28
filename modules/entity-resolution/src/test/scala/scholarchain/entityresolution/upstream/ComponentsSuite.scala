package scholarchain.entityresolution.upstream

import scala.collection.mutable
import scala.util.Random

import scholarchain.core.id.CodePointOrder
import scholarchain.entityresolution.upstream.BoundedStack.{OneMiB, onThread}

/** The stack-safe union-find of the upstream projection (review round 7, finding 1): long chains in
  * both link orders, and identity with the earlier recursive implementation (kept here verbatim as
  * the reference) and with an independent naive partition on random inputs.
  */
class ComponentsSuite extends munit.FunSuite:

  /** The earlier recursive implementation of `Projection.analyse`, verbatim (reference only). */
  private final class OldComponents(links: Seq[(String, String)]):
    val parent = mutable.Map.empty[String, String]
    def find(x: String): String =
      val q = parent.getOrElseUpdate(x, x)
      if q == x then x
      else
        val r = find(q)
        parent.update(x, r)
        r
    links.foreach { (s, t) =>
      val a = find(s)
      val b = find(t)
      if a != b then
        if CodePointOrder.compare(a, b) < 0 then parent.update(b, a) else parent.update(a, b)
    }
    val comps: Map[String, Set[String]] =
      parent.keys.toVector.groupBy(find).view.mapValues(_.toSet).toMap
    def compOf(r: String): Set[String] = if parent.contains(r) then comps(find(r)) else Set(r)

  /** An independent reference: repeated merging of endpoint sets. */
  private def naivePartition(links: Seq[(String, String)]): Set[Set[String]] =
    var parts = Vector.empty[Set[String]]
    links.foreach { (a, b) =>
      val (touching, rest) = parts.partition(p => p(a) || p(b))
      parts = rest :+ touching.foldLeft(Set(a, b))(_ ++ _)
    }
    parts.toSet

  private val N = 200000
  private def name(i: Int): String = s"openalex:W${1000000000L + i}" // code-point order = i
  private val forward: Vector[(String, String)] =
    Vector.tabulate(N - 1)(i => (name(i), name(i + 1)))
  // the reverse order made the old recursive find build one parent chain of depth N - 1
  private val reverse: Vector[(String, String)] = forward.reverse
  private val swapped: Vector[(String, String)] = reverse.map(_.swap)
  private val orders = Vector("forward" -> forward, "reverse" -> reverse, "swapped" -> swapped)

  private def assertOneChain(c: Components): Unit =
    assertEquals(c.components.size, 1)
    assertEquals(c.components.keySet, Set(name(0)))
    assertEquals(c.components(name(0)).size, N)
    assertEquals(c.key(name(N - 1)), name(0))
    assertEquals(c.componentOf(name(N / 2)).size, N)
    assert((0 until N).forall(i => c.contains(name(i))))

  for (label, links) <- orders do
    test(s"a chain of $N linked references ($label order) completes on a 1 MiB thread stack") {
      val r = onThread(OneMiB)(Components.of(links))
      assert(r.isRight, s"Components.of failed: $r")
      r.foreach(assertOneChain)
    }

  test("the same chains on the default test thread stack") {
    orders.foreach(o => assertOneChain(Components.of(o._2)))
  }

  test("evidence: the earlier recursive find overflows the stack on the reverse chain") {
    val r = onThread(OneMiB)(new OldComponents(reverse).comps.size)
    assert(r.swap.toOption.exists(_.isInstanceOf[StackOverflowError]), s"got $r")
  }

  // reference names: String.hashCode collisions ("Aa" and "BB" hash alike), supplementary code
  // points whose UTF-16 order differs from code-point order, prefixes, and source-work refs
  private val others: Vector[String] = Vector(
    "AaAaAa",
    "AaAaBB",
    "AaBBAa",
    "AaBBBB",
    "BBAaAa",
    "BBAaBB",
    "BBBBAa",
    "BBBBBB",
    "AaBB",
    "BBAa",
    "Aa",
    "BB",
    "𝐀x",
    "￿x",
    "𝐀",
    "￿",
    "a",
    "ab",
    "abc",
    "crossref:10.1000/c1",
    "crossref:10.1000/c2",
    "openalex:W1",
    "openalex:W10"
  )
  private val pool: Vector[String] = others ++ Vector.tabulate(12)(name)

  private def randomLinks(rnd: Random): Vector[(String, String)] =
    val names = rnd.shuffle(pool).take(2 + rnd.nextInt(pool.size - 1))
    Vector.fill(rnd.nextInt(60)) {
      val a = names(rnd.nextInt(names.size))
      // self links and repeated links included
      val b = if rnd.nextInt(10) == 0 then a else names(rnd.nextInt(names.size))
      (a, b)
    }

  test("random inputs: identical to the earlier implementation (keys, members, order, lookups)") {
    val rnd = new Random(20261115L)
    var distinctRounds = 0
    var collidingRounds = 0
    (1 to 3000).foreach { round =>
      val links = randomLinks(rnd)
      val old = new OldComponents(links)
      val now = Components.of(links)
      val at = s"round $round, links $links"
      // keys and members
      assertEquals(now.components, old.comps, at)
      val nowKeys = now.components.keys.toVector
      val oldKeys = old.comps.keys.toVector
      if oldKeys.map(_.hashCode).distinct.size == oldKeys.size then
        // no two keys share a String.hashCode: the iteration order is identical
        distinctRounds += 1
        assertEquals(now.components.toVector, old.comps.toVector, at)
      else
        // keys sharing a hashCode are adjacent; the hash classes keep the earlier order, and
        // within a class the keys are in code-point order (earlier: mutable HashMap history)
        collidingRounds += 1
        assertEquals(nowKeys.map(_.hashCode).distinct, oldKeys.map(_.hashCode).distinct, at)
        nowKeys.groupBy(_.hashCode).values.foreach { ks =>
          assertEquals(ks, ks.sorted(using CodePointOrder.ordering), at)
        }
      (pool :+ "unlinked").foreach { r =>
        assertEquals(now.contains(r), old.parent.contains(r), at)
        assertEquals(now.componentOf(r), old.compOf(r), s"$at, ref $r")
        if now.contains(r) then assertEquals(now.key(r), old.find(r), s"$at, ref $r")
      }
      // the partition, independently
      assertEquals(now.components.values.toSet, naivePartition(links), at)
      // the key is the code-point-minimum member
      now.components.foreach((k, ms) => assertEquals(k, ms.min(using CodePointOrder.ordering), at))
    }
    // both branches were exercised
    assert(distinctRounds > 10 && collidingRounds > 10, s"$distinctRounds, $collidingRounds")
  }

  test("random inputs: the result, map order included, does not depend on the link order") {
    val rnd = new Random(7L)
    (1 to 1000).foreach { _ =>
      val links = randomLinks(rnd)
      val a = Components.of(links)
      val b = Components.of(rnd.shuffle(links).map(l => if rnd.nextBoolean() then l.swap else l))
      assertEquals(a.components.toVector, b.components.toVector, links.toString)
    }
  }

  test("no links: no components; every reference is its own singleton") {
    val c = Components.of(Vector.empty)
    assertEquals(c.components, Map.empty[String, Set[String]])
    assert(!c.contains("a"))
    assertEquals(c.componentOf("a"), Set("a"))
  }
