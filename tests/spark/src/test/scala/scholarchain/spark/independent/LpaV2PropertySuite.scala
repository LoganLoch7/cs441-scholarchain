package scholarchain.spark.independent

import scala.util.Random

/** Seeded (fixed-seed, deterministic) property tests of label-propagation-v2 against
  * test-engineer's independent [[LpaV2Reference]] (modules/core/SPEC-P6-LPA-V2.md sections 1-3).
  * Pure Scala: no Spark session; no core or Spark label-propagation code is called.
  *
  * Cases: 400 small random windows (1-11 nodes; ID-ordered paths, cliques, stars, random density;
  * integer weights 1..5; s in {0, 0.1, 0.5, 1, 1.5, 2, 3}) with researcher IDs drawn in random
  * order (so code-point order is unrelated to generation order), plus 150 "heavy" windows whose
  * weights lie near 2^51 (W < 2^53) with fractional s, where Double scoring would round. "States"
  * are every assignment of every run plus three random assignments per case (labels drawn from the
  * node IDs); the per-round claims of P1-P2 hold from ANY assignment, not only reachable ones.
  */
class LpaV2PropertySuite extends munit.FunSuite:
  import LpaV2Reference.*

  private final case class Case(
      seed: Long,
      nodes: Vector[String],
      edges: Vector[(String, String, Long)],
      s: Double
  ):
    lazy val g: Graph =
      build(nodes, edges).fold(m => throw IllegalStateException(s"seed $seed: $m"), x => x)
    def clue: String = s"seed $seed (s=$s, n=${g.nodes.size}, W=${g.totalWeight})"

  private val SelfWeights = Vector(0.0, 0.1, 0.5, 1.0, 1.0, 1.5, 2.0, 3.0)
  private val AllIds = (0 until 500).toVector

  private def cpLess(a: String, b: String): Boolean = ScaleOracle.cpCompare(a, b) < 0
  private def cpSorted(xs: Iterable[String]): Vector[String] =
    xs.toVector.sorted(using ScaleOracle.CodePointOrdering)

  private def randomCase(seed: Long, pool: Vector[Int] = AllIds): Case =
    val r = new Random(seed)
    val n = 1 + r.nextInt(11)
    val ids = r.shuffle(pool).take(n).map(Fixtures.scId)
    val maxW = Vector(1, 1, 2, 3, 5)(r.nextInt(5))
    val pairs: Vector[(String, String)] = r.nextInt(5) match
      case 0 => // adversarial: path in ascending ID order
        val sorted = cpSorted(ids)
        sorted.zip(sorted.drop(1))
      case 1 => for i <- ids.indices.toVector; j <- (i + 1 until n).toVector yield (ids(i), ids(j))
      case 2 =>
        val centre = ids(r.nextInt(n))
        ids.filter(_ != centre).map(centre -> _)
      case _ =>
        val p = Vector(0.2, 0.4, 0.7)(r.nextInt(3))
        for
          i <- ids.indices.toVector
          j <- (i + 1 until n).toVector
          if r.nextDouble() < p
        yield (ids(i), ids(j))
    val edges = pairs.map((a, b) => (a, b, 1L + r.nextInt(maxW).toLong))
    Case(seed, ids, edges, SelfWeights(r.nextInt(SelfWeights.size)))

  private val HeavyWeights =
    Vector(1L << 51, (1L << 51) + 1L, (1L << 51) - 1L, 1L << 50, 1L, 3L)
  private val HeavySelf = Vector(0.1, 0.25, 0.5, 0.75, 1e-9, 1.0)

  private def heavyCase(seed: Long): Case =
    val r = new Random(seed)
    val n = 2 + r.nextInt(5)
    val ids = r.shuffle(AllIds.take(100)).take(n).map(Fixtures.scId)
    val all = for i <- ids.indices.toVector; j <- (i + 1 until n).toVector yield (ids(i), ids(j))
    val chosen = r.shuffle(all).take(1 + r.nextInt(3)) // at most 3 edges: W < 3 * 2^51 + 3 < 2^53
    val edges = chosen.map((a, b) => (a, b, HeavyWeights(r.nextInt(HeavyWeights.size))))
    Case(seed, ids, edges, HeavySelf(r.nextInt(HeavySelf.size)))

  private val Cases: Vector[Case] = (1L to 400L).toVector.map(randomCase(_))
  private val HeavyCases: Vector[Case] = (1001L to 1150L).toVector.map(heavyCase)

  /** The claimed sufficient bound (s > 0: floor(W/ceil(s)) + 1; s = 0: the number of distinct Psi =
    * (Phi, -R) values, (W + 1) * (n(n-1) + 1), since Psi strictly rises each moving round).
    */
  private def bound(c: Case): Long =
    val n = c.g.nodes.size.toLong
    if c.s > 0.0 then roundBound(c.g, c.s) else (c.g.totalWeight + 1L) * (n * (n - 1L) + 1L)

  private def capFor(c: Case): Int = math.min(bound(c), 100000L).toInt

  private def runOk(c: Case, lookback: Int, cap: Int): Result =
    run(c.g, c.s, cap, lookback).fold(m => fail(s"${c.clue}: $m"), x => x)

  private lazy val Runs: Vector[(Case, Result)] =
    (Cases ++ HeavyCases).map(c => c -> runOk(c, 4, capFor(c)))

  private lazy val States: Vector[(Case, Assignment)] =
    Runs.flatMap { (c, r) =>
      val rnd = new Random(c.seed * 31L + 7L)
      val ns = c.g.nodes
      val randoms = Vector.fill(3)(ns.map(v => v -> ns(rnd.nextInt(ns.size))).toMap)
      r.assignments.map(c -> _) ++ randoms.map(c -> _)
    }

  private def ceilS(c: Case): Long = Math.ceil(c.s).toLong

  // ------------------------------------------------------------------ reference self-consistency

  test("the three arithmetic formulations agree on every node of every state") {
    var checked = 0
    States.foreach { (c, a) =>
      c.g.nodes.foreach { v =>
        val d = desired(c.g, a, v, c.s)
        assertEquals(desiredByDifference(c.g, a, v, c.s), d, s"${c.clue} node $v")
        assertEquals(desiredExactScores(c.g, a, v, c.s), d, s"${c.clue} node $v")
        checked += 1
      }
    }
    assert(checked > 3000, s"only $checked node checks")
  }

  test("every recorded round is one filtered round; the changed nodes are exactly the movers") {
    Runs.foreach { (c, r) =>
      (1 to r.iterations).foreach { i =>
        val a = r.assignments(i - 1)
        assertEquals(r.assignments(i), round(c.g, a, c.s), s"${c.clue} round $i")
        assertEquals(r.moved(i), movers(c.g, a, c.s), s"${c.clue} round $i")
      }
    }
  }

  // ------------------------------------------------------------------ 5c obligations

  test("adjacent movers share their targets; a non-empty Want always has a mover") {
    States.foreach { (c, a) =>
      val w = want(c.g, a, c.s)
      val m = moversOf(c.g, w)
      assert(m.subsetOf(w.keySet), c.clue)
      c.g.edges.foreach { (x, y, _) =>
        if m(x) && m(y) then assertEquals(w(x), w(y), s"${c.clue} edge $x-$y")
      }
      if w.nonEmpty then
        val smallest = cpSorted(w.keySet).head
        assert(m.contains(smallest), s"${c.clue}: the smallest wanting node must move")
    }
  }

  test("sequential application in seeded orders: valid T1 single-node steps, same final result") {
    var steps = 0
    var strictAfterTie = 0
    States.foreach { (c, a) =>
      val w = want(c.g, a, c.s)
      val m = moversOf(c.g, w)
      val moves = w.filter((v, _) => m(v))
      val expected = round(c.g, a, c.s)
      val sorted = cpSorted(m)
      val rnd = new Random(c.seed * 7919L + a.hashCode.toLong)
      val orders = Vector(sorted, sorted.reverse) ++ Vector.fill(3)(rnd.shuffle(sorted))
      orders.foreach { order =>
        val (end, ss) = applySequential(c.g, a, c.s, moves, order)
        assertEquals(end, expected, s"${c.clue} order $order")
        ss.foreach { st =>
          val ctx = s"${c.clue} order $order step $st"
          val start = neighbourSums(c.g, a, st.node)
          val d0 = start.getOrElse(st.to, 0L) - start.getOrElse(st.from, 0L)
          assertNotEquals(st.to, st.from, ctx)
          assertEquals(st.desiredAtStep, st.to, ctx) // a valid single-node T1 move
          assertEquals(st.phiAfter - st.phiBefore, st.gain, ctx)
          assert(st.gain >= d0, ctx)
          if c.s > 0.0 then assert(st.gain >= ceilS(c), ctx)
          else assert(st.gain > 0L || (st.gain == 0L && cpLess(st.to, st.from)), ctx)
          if c.s > 0.0 && d0.toDouble == c.s && st.gain > d0 then strictAfterTie += 1
          steps += 1
        }
      }
    }
    assert(steps > 1000, s"only $steps steps")
    assert(strictAfterTie > 0, "no T1 tie step became strict during sequential application")
  }

  test("Phi rises by >= ceil(s) * |M| per round for s > 0; Psi rises strictly for s = 0") {
    var zeroRounds = 0
    States.foreach { (c, a) =>
      val next = round(c.g, a, c.s)
      val moved = c.g.nodes.count(v => next(v) != a(v)).toLong
      val dPhi = phi(c.g, next) - phi(c.g, a)
      if c.s > 0.0 then assert(dPhi >= ceilS(c) * moved, s"${c.clue}: dPhi=$dPhi |M|=$moved")
      else
        assert(dPhi >= 0L, s"${c.clue}: Phi fell")
        if moved > 0 then
          assert(psiLess(psi(c.g, a), psi(c.g, next)), s"${c.clue}: Psi did not rise")
          zeroRounds += 1
    }
    assert(zeroRounds > 0, "no moving round with s = 0")
  }

  test("CONVERGED results are fixed points of the exact label-propagation-v1 rule") {
    Runs.foreach { (c, r) =>
      assertEquals(r.status, "CONVERGED", c.clue)
      assertEquals(v1ExactStep(c.g, r.labels, c.s), r.labels, c.clue)
      assertEquals(want(c.g, r.labels, c.s), Map.empty[String, String], c.clue)
      assertEquals(r.mismatches.last.head, 0L, c.clue)
    }
  }

  test("never CYCLE_DETECTED: no assignment repeats, for lookback 1, 2, 4 and full history") {
    Runs.foreach { (c, r) =>
      val before = r.assignments.dropRight(1) // the converged round repeats its predecessor
      assertEquals(before.distinct.size, before.size, c.clue)
      assertEquals(r.assignments.last, r.assignments(r.iterations - 1), c.clue)
    }
    (Cases.take(200) ++ HeavyCases.take(50)).foreach { c =>
      Vector(1, 2, capFor(c)).foreach { l =>
        val r = runOk(c, l, capFor(c)) // a Left (rule 2') fails the test
        assertEquals(r.status, "CONVERGED", s"${c.clue} lookback $l")
      }
    }
  }

  test("round bounds: floor(W/ceil(s)) + 1 for s > 0, 1 for s > W, Psi count for s = 0") {
    var sAboveW = 0
    Runs.foreach { (c, r) =>
      assert(r.iterations.toLong <= bound(c), s"${c.clue}: ${r.iterations} > ${bound(c)}")
      if c.s > c.g.totalWeight.toDouble then
        assertEquals(r.iterations, 1, c.clue)
        sAboveW += 1
    }
    assert(sAboveW > 0, "no case with s > W")
    // tightness: the ID-ordered unit path with s = 1 needs exactly n = W + 1 rounds
    (2 to 12).foreach { n =>
      val ids = (1 to n).map(k => Fixtures.scId(k * 3)).toVector
      val g = build(ids, ids.zip(ids.tail).map((a, b) => (a, b, 1L))).fold(fail(_), x => x)
      val r = run(g, 1.0, n, 4).fold(fail(_), x => x)
      assertEquals((r.status, r.iterations), ("CONVERGED", n), s"n=$n")
      assertEquals(roundBound(g, 1.0), n.toLong)
      val short = run(g, 1.0, n - 1, 4).fold(fail(_), x => x)
      assertEquals(short.status, if n == 1 then "CONVERGED" else "CAP_REACHED", s"n=$n")
    }
  }

  test("a round with no adjacent different-target wanting pair equals one exact v1 step") {
    var lemmaRounds = 0
    var conflictRounds = 0
    States.foreach { (c, a) =>
      val w = want(c.g, a, c.s)
      val conflict = c.g.edges.exists((x, y, _) => w.contains(x) && w.contains(y) && w(x) != w(y))
      assertEquals(!conflict, moversOf(c.g, w) == w.keySet, c.clue)
      if !conflict then
        assertEquals(round(c.g, a, c.s), v1ExactStep(c.g, a, c.s), c.clue)
        if w.nonEmpty then lemmaRounds += 1
      else conflictRounds += 1
    }
    assert(lemmaRounds > 0, "no non-trivial conflict-free round")
    assert(conflictRounds > 0, "no round with a conflict")
  }

  test("invariance under node and edge permutation (and edge orientation)") {
    (Cases.take(250) ++ HeavyCases.take(50)).foreach { c =>
      val base = runOk(c, 4, capFor(c))
      (1 to 3).foreach { k =>
        val rnd = new Random(c.seed * 104729L + k)
        val nodes = rnd.shuffle(c.nodes)
        val edges = rnd.shuffle(c.edges).map { (a, b, w) =>
          if rnd.nextBoolean() then (b, a, w) else (a, b, w)
        }
        val p = runEdges(nodes, edges, c.s, capFor(c), 4).fold(m => fail(s"${c.clue}: $m"), x => x)
        assertEquals(p, base, s"${c.clue} permutation $k")
      }
    }
  }

  test("disconnected windows: the result is the per-component union (interleaved IDs)") {
    val evens = AllIds.filter(_ % 2 == 0)
    val odds = AllIds.filter(_ % 2 == 1)
    (1L to 150L).foreach { seed =>
      val c1 = randomCase(5000L + seed, evens)
      val c2 = randomCase(9000L + seed, odds).copy(s = c1.s)
      val u = Case(seed, c1.nodes ++ c2.nodes, c1.edges ++ c2.edges, c1.s)
      val cap = 100000
      val (r1, r2, ru) = (runOk(c1, 4, cap), runOk(c2, 4, cap), runOk(u, 4, cap))
      assertEquals(ru.status, "CONVERGED", u.clue)
      assertEquals(ru.iterations, math.max(r1.iterations, r2.iterations), u.clue)
      assertEquals(ru.labels, r1.labels ++ r2.labels, u.clue)
    }
  }

  test("a smaller cap stops at CAP_REACHED with the same prefix of the trajectory") {
    var checked = 0
    Runs.filter(_._2.iterations >= 2).foreach { (c, r) =>
      val cap = r.iterations - 1
      val capped = runOk(c, 4, cap)
      assertEquals((capped.status, capped.iterations), ("CAP_REACHED", cap), c.clue)
      assertEquals(capped.labels, r.assignments(cap), c.clue)
      assertEquals(capped.mismatches, r.mismatches.take(cap), c.clue)
      checked += 1
    }
    assert(checked > 50, s"only $checked capped runs")
  }
