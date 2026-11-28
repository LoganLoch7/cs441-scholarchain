package scholarchain.spark.independent

/** Hand-derived goldens of label-propagation-v2 (modules/core/SPEC-P6-LPA-V2.md sections 1, 1.1 and
  * 2), checked against test-engineer's independent [[LpaV2Reference]]. Every expected value below
  * was derived by hand from the specification text (derivations in the comments) before the
  * reference was run. Pure Scala: no Spark session, no core or Spark label-propagation code is
  * called. v1 contrasts use test-engineer's own v1 oracles ([[Oracle]], [[ScaleOracle.lpaExact]]).
  *
  * Notation: A_i = assignment after round i (A_0 = own IDs); D(v) = T1 desired label; "x < y" is
  * code-point order of the IDs; mismatch vectors are [m_1, ..., m_min(L,i)] with L = 4.
  */
class LpaV2GoldenSuite extends munit.FunSuite:
  import LpaV2Reference.*

  private val P51: Long = 1L << 51

  private def id(n: Int): String = Fixtures.scId(n)

  private def graph(nodes: Seq[String], edges: (String, String, Long)*): Graph =
    build(nodes, edges).fold(m => fail(s"graph rejected: $m"), identity)

  private def v2(g: Graph, s: Double, cap: Int = 50, lookback: Int = 4): Result =
    run(g, s, cap, lookback).fold(m => fail(s"v2 run failed: $m"), identity)

  private def same(g: Graph, label: String): Assignment = g.nodes.map(_ -> label).toMap

  private def v1Oracle(g: Graph, s: Double, cap: Int = 50, lookback: Int = 4): Oracle.Lpa =
    Oracle.labelPropagation(g.toOGraph, s, cap, lookback)

  private def v1Exact(g: Graph, s: Double, cap: Int = 50, lookback: Int = 4): ScaleOracle.Lpa =
    ScaleOracle.lpaExact(g.toOGraph, s, cap, lookback)

  // Double scoring CONTROL (deliberately wrong for v2): own score N(o).toDouble + s, other labels
  // N(x).toDouble, maximum, ties to the code-point-smallest label - i.e. the v1 Double scorer
  // plugged into the v2 schedule. Used only to show the exact reference disagrees with it.
  private def doubleTargets(g: Graph, a: Assignment, s: Double): Assignment =
    g.nodes.map { v =>
      val o = a(v)
      val sums = neighbourSums(g, a, v)
      val scored = (sums.keySet + o).toVector.map { x =>
        x -> (sums.getOrElse(x, 0L).toDouble + (if x == o then s else 0.0))
      }
      val top = scored.map(_._2).max
      v -> scored.filter(_._2 == top).map(_._1).min(using ScaleOracle.CodePointOrdering)
    }.toMap

  // ------------------------------------------------------------------ K2

  test("K2 w=2 s=1: v2 CONVERGED@2 with one community; v1 CYCLE_DETECTED@2") {
    // a < b, edge a-b w=2, s=1. Round 1 (A_0 = own IDs): a: B=b, d=2-0=2 > floor(1) -> D(a)=b;
    // b: B=a, d=2 -> D(b)=a. Want={a,b}. a has no smaller neighbour -> moves; b's smaller
    // neighbour a wants a DIFFERENT target (b != a) -> blocked. A_1 = {a:b, b:b}, m=[1].
    // Round 2: a's only neighbour b holds a's own label b -> no B -> D(a)=b; same for b. No want:
    // CONVERGED@2, m=[0, 1] (A_2 vs A_0 differs at a). One community, label b.
    // v1 (synchronous): A_1 = swap, A_2 = A_0 -> m_2 = 0 -> CYCLE_DETECTED@2.
    val (a, b) = (id(1), id(2))
    val g = graph(Seq(a, b), (a, b, 2L))
    assertEquals(want(g, g.identity, 1.0), Map(a -> b, b -> a))
    assertEquals(movers(g, g.identity, 1.0), Set(a))
    val r = v2(g, 1.0)
    assertEquals((r.status, r.iterations), ("CONVERGED", 2))
    assertEquals(r.assignments(1), Map(a -> b, b -> b))
    assertEquals(r.labels, same(g, b))
    assertEquals(r.communities, Set(Set(a, b)))
    assertEquals(r.mismatches, Vector(Vector(1L), Vector(0L, 1L)))
    // v1 contrast (both independent v1 oracles, and the exact synchronous step)
    assertEquals(v1ExactStep(g, g.identity, 1.0), Map(a -> b, b -> a))
    val o1 = v1Oracle(g, 1.0)
    assertEquals((o1.status, o1.iterations), ("CYCLE_DETECTED", 2))
    val e1 = v1Exact(g, 1.0)
    assertEquals((e1.status, e1.iterations), ("CYCLE_DETECTED", 2))
  }

  test("K2 w=1 s=0: v2 CONVERGED@2 one community (label b); v1 CYCLE_DETECTED@2") {
    // a: d = 1 - 0 = 1 > floor(0) = 0 -> D(a)=b; b: D(b)=a. As for w=2 s=1: a moves, b blocked;
    // A_1 = {a:b, b:b}; round 2 no want -> CONVERGED@2. v1: swap and back -> CYCLE_DETECTED@2.
    val (a, b) = (id(1), id(2))
    val g = graph(Seq(a, b), (a, b, 1L))
    assertEquals(want(g, g.identity, 0.0), Map(a -> b, b -> a))
    val r = v2(g, 0.0)
    assertEquals((r.status, r.iterations), ("CONVERGED", 2))
    assertEquals(r.labels, same(g, b))
    assertEquals(r.mismatches, Vector(Vector(1L), Vector(0L, 1L)))
    val o1 = v1Oracle(g, 0.0)
    assertEquals((o1.status, o1.iterations), ("CYCLE_DETECTED", 2))
  }

  test("K2 w=1 s=1: tie (d == s, s integer) resolves to the smaller label; CONVERGED@2 label a") {
    // a: B=b, d=1 == s=1 -> tie -> smaller of b and a = a = own -> no want.
    // b: B=a, d=1 == s -> smaller of a and b = a -> wants a; no smaller wanting neighbour -> moves.
    // A_1 = {a:a, b:a}; round 2: every neighbour holds the own label -> CONVERGED@2, label a.
    // v1 (Double, exact here): the same trajectory -> CONVERGED@2.
    val (a, b) = (id(1), id(2))
    val g = graph(Seq(a, b), (a, b, 1L))
    assertEquals(want(g, g.identity, 1.0), Map(b -> a))
    val r = v2(g, 1.0)
    assertEquals((r.status, r.iterations), ("CONVERGED", 2))
    assertEquals(r.labels, same(g, a))
    assertEquals(r.mismatches, Vector(Vector(1L), Vector(0L, 1L)))
    val o1 = v1Oracle(g, 1.0)
    assertEquals((o1.status, o1.iterations, o1.labels), ("CONVERGED", 2, same(g, a)))
  }

  // ------------------------------------------------------------------ path a-b-c

  test("path a-b-c w=2,2 s=1: v2 CONVERGED@3, all b (pins the filtered synchronous schedule)") {
    // a < b < c, edges a-b 2, b-c 2, s=1.
    // Round 1: a: B=b, d=2 > 1 -> b. b: N(a)=N(c)=2, B=a (smaller), d=2 -> a. c: B=b, d=2 -> b.
    //   Want={a:b, b:a, c:b}. a moves; b blocked by a (target b != a); c blocked by b (b < c,
    //   target a != b). A_1 = {a:b, b:b, c:c}, m=[1].
    // Round 2: a: neighbour b holds own label b -> stays. b: own b, N(b)=2 (from a), B=c with
    //   N(c)=2, d=0 <= 1 -> stays. c: B=b, d=2 > 1 -> b; smaller neighbour b does not want ->
    //   moves. A_2 = all b, m=[1, 2].
    // Round 3: no want -> CONVERGED@3, m=[0, 1, 2].
    // (A colouring / sequential sweep would converge at 2; v1 synchronous cycles - below.)
    // v1: A_1 = {a:b, b:a, c:b}; A_2 = {a:a, b:b, c:a}; A_3 = A_1 -> m_2 = 0 -> CYCLE_DETECTED@3.
    val (a, b, c) = (id(1), id(2), id(3))
    val g = graph(Seq(a, b, c), (a, b, 2L), (b, c, 2L))
    assertEquals(want(g, g.identity, 1.0), Map(a -> b, b -> a, c -> b))
    assertEquals(movers(g, g.identity, 1.0), Set(a))
    val r = v2(g, 1.0)
    assertEquals((r.status, r.iterations), ("CONVERGED", 3))
    assertEquals(
      r.assignments,
      Vector(g.identity, Map(a -> b, b -> b, c -> c), same(g, b), same(g, b))
    )
    assertEquals(r.mismatches, Vector(Vector(1L), Vector(1L, 2L), Vector(0L, 1L, 2L)))
    val o1 = v1Oracle(g, 1.0)
    assertEquals((o1.status, o1.iterations), ("CYCLE_DETECTED", 3))
    val e1 = v1Exact(g, 1.0)
    assertEquals((e1.status, e1.iterations), ("CYCLE_DETECTED", 3))
  }

  // ------------------------------------------------------------------ ID-ordered P5

  test("ID-ordered unit path P5 s=1: CONVERGED@5 at cap 5; CAP_REACHED@4 at cap 4") {
    // n1 < ... < n5, path n1-n2-n3-n4-n5, w=1, s=1, W=4 (bound floor(4/1)+1 = 5, tight).
    // Round 1: n1: B=n2, d=1 == s -> tie -> min(n2, n1) = n1 -> stays. n_k (k>=2): B = n_{k-1}
    //   (smaller of its two neighbour labels, both N=1), tie -> n_{k-1} < n_k -> wants n_{k-1}.
    //   n2 moves; n3 blocked by n2 (target n1 != n2), n4 by n3, n5 by n4. A_1: n2 -> n1.
    // Round 2: n2: own n1, N(n1)=1 (n1), B=n3 N=1, d=0 -> stays. n3: neighbours n2 (label n1),
    //   n4 (label n4) -> B=n1, tie -> n1 -> wants; n4 wants n3, n5 wants n4. n3 moves (n2 does not
    //   want), n4/n5 blocked. A_2: n3 -> n1. Likewise A_3: n4 -> n1, A_4: n5 -> n1.
    // Round 5: no want -> CONVERGED@5 (all n1). Mismatches (L=4): [1], [1,2], [1,2,3], [1,2,3,4],
    //   [0,1,2,3]. With cap 4, round 4 has no zero -> CAP_REACHED@4, labels all n1.
    val n = (1 to 5).map(id).toVector
    val g = graph(n, (0 until 4).map(i => (n(i), n(i + 1), 1L))*)
    assertEquals(roundBound(g, 1.0), 5L)
    val r = v2(g, 1.0, cap = 5)
    assertEquals((r.status, r.iterations), ("CONVERGED", 5))
    assertEquals(r.labels, same(g, n(0)))
    (1 to 4).foreach(i => assertEquals(r.moved(i), Set(n(i)), s"round $i"))
    assertEquals(
      r.mismatches,
      Vector(
        Vector(1L),
        Vector(1L, 2L),
        Vector(1L, 2L, 3L),
        Vector(1L, 2L, 3L, 4L),
        Vector(0L, 1L, 2L, 3L)
      )
    )
    val capped = v2(g, 1.0, cap = 4)
    assertEquals((capped.status, capped.iterations), ("CAP_REACHED", 4))
    assertEquals(capped.labels, same(g, n(0)))
    assertEquals(capped.mismatches, r.mismatches.take(4))
  }

  // ------------------------------------------------------------------ cliques

  test("isolated K5 w=1 s=1: CONVERGED@2, all smallest ID (same-target exemption); v1 equal") {
    // k1 < ... < k5. Round 1: k1: B=k2, d=1 == s -> min(k2, k1) = k1 -> stays. k_j (j>=2): every
    //   neighbour label has N=1, B=k1, tie -> k1 < k_j -> wants k1. All wanting nodes share the
    //   target k1, so nobody is blocked: all four move. A_1 = all k1, m=[4]. Round 2: CONVERGED,
    //   m=[0,4]. (The plain filter without the exemption would let only k2 move in round 1.)
    // v1: the same synchronous step -> CONVERGED@2, all k1.
    val k = (1 to 5).map(id).toVector
    val g = graph(k, (for i <- 0 until 5; j <- (i + 1) until 5 yield (k(i), k(j), 1L))*)
    val w = want(g, g.identity, 1.0)
    assertEquals(w, k.tail.map(_ -> k(0)).toMap)
    assertEquals(movers(g, g.identity, 1.0), k.tail.toSet)
    val plainFilter = w.keySet.filter(v =>
      !g.neighbours(v).exists((u, _) => ScaleOracle.cpCompare(u, v) < 0 && w.contains(u))
    )
    assertEquals(plainFilter, Set(k(1)))
    val r = v2(g, 1.0)
    assertEquals((r.status, r.iterations, r.labels), ("CONVERGED", 2, same(g, k(0))))
    assertEquals(r.mismatches, Vector(Vector(4L), Vector(0L, 4L)))
    val o1 = v1Oracle(g, 1.0)
    assertEquals((o1.status, o1.iterations, o1.labels), ("CONVERGED", 2, same(g, k(0))))
  }

  test("isolated K3 w=1 s=1: CONVERGED@2; a T1 tie step becomes strict in sequential order") {
    // k1 stays (tie to own), k2 and k3 want k1 (tie), same target -> both move. A_1 = all k1.
    // Sequential order (k3, k2): k3 gain N(k1) - N(k3) = 1 - 0 = 1 = s (a tie step);
    // then k2: N(k1) = 1 (k1) + 1 (k3, now k1) = 2, N(k2) = 0 -> gain 2 > s (strict).
    val k = (1 to 3).map(id).toVector
    val g = graph(k, (k(0), k(1), 1L), (k(0), k(2), 1L), (k(1), k(2), 1L))
    val w = want(g, g.identity, 1.0)
    assertEquals(w, Map(k(1) -> k(0), k(2) -> k(0)))
    assertEquals(movers(g, g.identity, 1.0), Set(k(1), k(2)))
    val (end, steps) = applySequential(g, g.identity, 1.0, w, Vector(k(2), k(1)))
    assertEquals(end, same(g, k(0)))
    assertEquals(steps.map(_.gain), Vector(1L, 2L))
    assertEquals(steps.map(_.desiredAtStep), Vector(k(0), k(0)))
    assertEquals(steps.map(s => s.phiAfter - s.phiBefore), Vector(1L, 2L))
    val r = v2(g, 1.0)
    assertEquals((r.status, r.iterations, r.labels), ("CONVERGED", 2, same(g, k(0))))
    assertEquals(r.mismatches, Vector(Vector(2L), Vector(0L, 2L)))
  }

  // ------------------------------------------------------------------ isolated nodes

  test("isolated nodes with s=0 keep their own labels: CONVERGED@1 (F1 candidate labels)") {
    // F1: the candidates are o plus the neighbours' labels; an isolated node has none besides o,
    // so D(v) = o even with s = 0 (own score 0 = every other label's N, but other labels are not
    // candidates). Round 1 has no want -> CONVERGED@1, m=[0]. v1 likewise CONVERGED@1.
    val one = graph(Seq(id(7)))
    val r1 = v2(one, 0.0)
    assertEquals((r1.status, r1.iterations, r1.labels), ("CONVERGED", 1, Map(id(7) -> id(7))))
    assertEquals(r1.mismatches, Vector(Vector(0L)))
    assertEquals(desired(one, one.identity, id(7), 0.0), id(7))
    assertEquals(desiredExactScores(one, one.identity, id(7), 0.0), id(7))
    val three = graph(Seq(id(3), id(1), id(2)))
    val r3 = v2(three, 0.0)
    assertEquals((r3.status, r3.iterations, r3.labels), ("CONVERGED", 1, three.identity))
    val o1 = v1Oracle(three, 0.0)
    assertEquals((o1.status, o1.iterations, o1.labels), ("CONVERGED", 1, three.identity))
  }

  // ------------------------------------------------------------------ Double traps

  test("reachable Double trap x<b<a<o (2^51, s=0.1): exact CONVERGED@2, two communities") {
    // Edges a-o 2^51, b-o 2^51, b-x 2^51+1; s=0.1; W = 3*2^51 + 1 < 2^53.
    // Round 1: x: B=b, d=2^51+1 > 0 -> b. b: N(o)=2^51, N(x)=2^51+1 -> B=x -> x. a: B=o -> o.
    //   o: N(a)=N(b)=2^51, B=b (b < a) -> b. Want={x:b, b:x, a:o, o:b}. x moves (smallest);
    //   b blocked by x (target b != x); a moves (its only neighbour o is larger); o blocked by a
    //   (target o != b). A_1 = {x:b, b:b, a:o, o:o}.
    // Round 2: x, a: the only neighbour holds the own label -> stay. b: own b with N=2^51+1,
    //   B=o with 2^51, d=-1 -> stays. o: own o with N(o)=2^51 (a), B=b with 2^51, d=0, 0 > floor(0.1)
    //   = 0 false, s not an integer -> no tie -> stays. CONVERGED@2: {x,b} label b, {a,o} label o.
    // Double control: at A_1, o scores own 2^51 + 0.1 == 2^51 in binary64 (ulp at 2^51 is 0.5),
    //   ties with b, and b < o -> o moves to b (A_2); round 3 a moves to b (own score 0.1 < 2^51);
    //   round 4 no want -> CONVERGED@4, one community labelled b. The two MUST disagree.
    val (x, b, a, o) = (id(1), id(2), id(3), id(4))
    val g = graph(Seq(x, b, a, o), (a, o, P51), (b, o, P51), (b, x, P51 + 1L))
    assertEquals(g.totalWeight, 3L * P51 + 1L)
    assert(g.totalWeight < Two53)
    assertEquals(P51.toDouble + 0.1, P51.toDouble) // the rounding the trap relies on
    assertEquals(want(g, g.identity, 0.1), Map(x -> b, b -> x, a -> o, o -> b))
    assertEquals(movers(g, g.identity, 0.1), Set(x, a))
    val r = v2(g, 0.1)
    val a1 = Map(x -> b, b -> b, a -> o, o -> o)
    assertEquals((r.status, r.iterations), ("CONVERGED", 2))
    assertEquals(r.assignments(1), a1)
    assertEquals(r.labels, a1)
    assertEquals(r.communities, Set(Set(x, b), Set(a, o)))
    // at A_1, o: exact formulations keep o; the Double control moves it to b
    assertEquals(challenger(g, a1, o), Some(b -> 0L))
    assertEquals(desired(g, a1, o, 0.1), o)
    assertEquals(desiredByDifference(g, a1, o, 0.1), o)
    assertEquals(desiredExactScores(g, a1, o, 0.1), o)
    assertEquals(doubleTargets(g, a1, 0.1)(o), b)
    val control = runWith(g, 50, 4)(as => roundFromTargets(g, as, doubleTargets(g, as, 0.1)))
      .fold(m => fail(m), identity)
    assertEquals((control.status, control.iterations), ("CONVERGED", 4))
    assertEquals(control.assignments(2), a1.updated(o, b))
    assertEquals(control.labels, same(g, b))
    assertNotEquals(control.labels, r.labels)
    assertNotEquals(control.iterations, r.iterations)
  }

  test("single-round Double trap a<b<c<d (2^51, s=0.1): exact round keeps d, Double moves d") {
    // Edges a-b, a-d, c-d, each 2^51; s=0.1; assignment a->a, b->a, c->c, d->c.
    // d: own c with N(c)=2^51 (c), B=a with N(a)=2^51 (a), d=0 -> exact: stays. a: own a with
    // N(a)=2^51 (b), B=c (d) with 2^51, d=0 -> stays; b, c: the neighbour holds the own label.
    // The exact round is a fixed point. Double: d's own 2^51 + 0.1 == 2^51 ties a, a < c -> d -> a;
    // a's own score also rounds to 2^51 but the tie goes to its own label a.
    val (a, b, c, d) = (id(1), id(2), id(3), id(4))
    val g = graph(Seq(a, b, c, d), (a, b, P51), (a, d, P51), (c, d, P51))
    val s0 = Map(a -> a, b -> a, c -> c, d -> c)
    assertEquals(round(g, s0, 0.1), s0)
    assertEquals(want(g, s0, 0.1), Map.empty[String, String])
    assertEquals(v1ExactStep(g, s0, 0.1), s0)
    assertEquals(roundFromTargets(g, s0, doubleTargets(g, s0, 0.1)), s0.updated(d, a))
  }

  // ------------------------------------------------------------------ ties

  test("multi-maximal ties: star centre picks the smallest of several maximal labels") {
    // a < b < c < z, edges z-a, z-b, z-c (w=1), s=1.
    // Round 1: leaves: B=z, d=1 == s -> min(z, leaf) = leaf -> stay. z: N(a)=N(b)=N(c)=1, all
    //   maximal, B=a; d=1 == s -> min(a, z) = a -> wants a, moves. A_1 = {z:a}, m=[1].
    // Round 2: a: z holds own label a -> stays. b: B=a (via z), d=1 == s -> a < b -> wants a;
    //   c likewise; their only neighbour z is larger -> both move. z: own a with N(a)=1, B=b with
    //   1, d=0 -> stays. A_2 = all a, m=[2,3]. Round 3: CONVERGED@3, m=[0,2,3].
    val (a, b, c, z) = (id(1), id(2), id(3), id(9))
    val g = graph(Seq(a, b, c, z), (z, a, 1L), (z, b, 1L), (z, c, 1L))
    assertEquals(want(g, g.identity, 1.0), Map(z -> a))
    val r = v2(g, 1.0)
    assertEquals((r.status, r.iterations, r.labels), ("CONVERGED", 3, same(g, a)))
    assertEquals(r.moved(2), Set(b, c))
    assertEquals(r.mismatches, Vector(Vector(1L), Vector(2L, 3L), Vector(0L, 2L, 3L)))
  }

  test("multi-maximal ties including the own label: T1 takes the smallest maximal candidate") {
    // v = id(9) with edges to u1 (w=2), u2 (w=2), u3 (w=1), u4 (w=1).
    // Labels: u1 -> L1, u2 -> L2, u3 -> o (v's own label), u4 -> id(1) (smallest, not maximal).
    // s=1: own score N(o)+s = 1+1 = 2 = N(L1) = N(L2); N(id(1)) = 1 is not maximal.
    val (u1, u2, u3, u4, v) = (id(5), id(6), id(7), id(8), id(9))
    val g = graph(Seq(v), (v, u1, 2L), (v, u2, 2L), (v, u3, 1L), (v, u4, 1L))
    def at(o: String, l1: String, l2: String): Assignment =
      Map(v -> o, u1 -> l1, u2 -> l2, u3 -> o, u4 -> id(1))
    def all3(as: Assignment, s: Double): Vector[String] =
      Vector(
        desired(g, as, v, s),
        desiredByDifference(g, as, v, s),
        desiredExactScores(g, as, v, s)
      )
    // case B: o = id(8) is the largest of the three maximal labels -> the smallest, id(5) (=L2)
    val caseB = at(id(8), id(6), id(5))
    assertEquals(challenger(g, caseB, v), Some(id(5) -> 1L))
    assertEquals(all3(caseB, 1.0), Vector.fill(3)(id(5)))
    // case A: o = id(2) is the smallest maximal candidate -> stays (T1 includes the own label)
    val caseA = at(id(2), id(6), id(5))
    assertEquals(all3(caseA, 1.0), Vector.fill(3)(id(2)))
    // case C: o between the two: L1 = id(7), L2 = id(3), o = id(5) -> id(3)
    val caseC = at(id(5), id(7), id(3))
    assertEquals(all3(caseC, 1.0), Vector.fill(3)(id(3)))
    // fractional s breaks the tie: s=1.5 -> own 2.5 > 2 stays; s=0.5 -> own 1.5 < 2 -> id(5)
    assertEquals(all3(caseB, 1.5), Vector.fill(3)(id(8)))
    assertEquals(all3(caseB, 0.5), Vector.fill(3)(id(5)))
  }

  // ------------------------------------------------------------------ components

  test("disconnected components: the window result is the per-component union") {
    // Path {1,3,5} w=2,2 (as above: CONVERGED@3, all id(3)); K2 {2,4} w=2 (CONVERGED@2, all
    // id(4)); isolated id(0) (CONVERGED@1). IDs interleave across components. Rounds act per
    // component, so the window converges at max(3,2,1) = 3 with the union of the labels.
    val path = graph(Seq(id(1), id(3), id(5)), (id(1), id(3), 2L), (id(3), id(5), 2L))
    val k2 = graph(Seq(id(2), id(4)), (id(2), id(4), 2L))
    val iso = graph(Seq(id(0)))
    val union = graph(
      Seq(id(0), id(1), id(2), id(3), id(4), id(5)),
      (id(1), id(3), 2L),
      (id(3), id(5), 2L),
      (id(2), id(4), 2L)
    )
    val (rp, rk, ri, ru) = (v2(path, 1.0), v2(k2, 1.0), v2(iso, 1.0), v2(union, 1.0))
    assertEquals(rp.labels, same(path, id(3)))
    assertEquals(rk.labels, same(k2, id(4)))
    assertEquals(ri.labels, iso.identity)
    assertEquals((ru.status, ru.iterations), ("CONVERGED", 3))
    assertEquals(ru.labels, rp.labels ++ rk.labels ++ ri.labels)
    assertEquals(ru.communities, rp.communities ++ rk.communities ++ ri.communities)
    // K5 on odd IDs and K3 on even IDs: both CONVERGED@2 -> union CONVERGED@2
    val k5 = Vector(1, 3, 5, 7, 9).map(id)
    val k3 = Vector(2, 4, 6).map(id)
    def clique(ns: Vector[String]) =
      for i <- ns.indices; j <- (i + 1) until ns.size yield (ns(i), ns(j), 1L)
    val both = v2(graph(k5 ++ k3, (clique(k5) ++ clique(k3))*), 1.0)
    assertEquals((both.status, both.iterations), ("CONVERGED", 2))
    assertEquals(both.labels, k5.map(_ -> id(1)).toMap ++ k3.map(_ -> id(2)).toMap)
  }

  // ------------------------------------------------------------------ selfWeight

  test("non-integer s: K2 w=2 across s = 1, 1.5, 2, 2.5; path and K2 w=1 with s = 1.5 / 0.5") {
    // K2 a<b, w=2 (d=2 for both nodes in round 1):
    //   s=1:   2 > 1 -> a moves to b, b blocked -> CONVERGED@2 all b;
    //   s=1.5: 2 > floor(1.5)=1 -> the same -> CONVERGED@2 all b (never rounded to 1 or 2);
    //   s=2:   d == s (integer) -> ties: a stays (a < b), b wants a -> CONVERGED@2 all a;
    //   s=2.5: 2 > 2 false, s non-integer -> no move -> CONVERGED@1 (s > W = 2).
    val (a, b) = (id(1), id(2))
    val k2w2 = graph(Seq(a, b), (a, b, 2L))
    def res(r: Result) = (r.status, r.iterations, r.labels)
    assertEquals(res(v2(k2w2, 1.0)), ("CONVERGED", 2, same(k2w2, b)))
    assertEquals(res(v2(k2w2, 1.5)), ("CONVERGED", 2, same(k2w2, b)))
    assertEquals(res(v2(k2w2, 2.0)), ("CONVERGED", 2, same(k2w2, a)))
    assertEquals(res(v2(k2w2, 2.5)), ("CONVERGED", 1, k2w2.identity))
    // K2 w=1: s=0.5 -> 1 > 0 -> as s=0: CONVERGED@2 all b; s=1.5 -> 1 > 1 false -> CONVERGED@1
    val k2w1 = graph(Seq(a, b), (a, b, 1L))
    assertEquals(res(v2(k2w1, 0.5)), ("CONVERGED", 2, same(k2w1, b)))
    assertEquals(res(v2(k2w1, 1.5)), ("CONVERGED", 1, k2w1.identity))
    // path a-b-c w=2,2, s=1.5: round 1 as for s=1 (every d=2 > 1); round 2 b has d=0, c has
    // d=2 > 1 -> CONVERGED@3, all b.
    val c = id(3)
    val path = graph(Seq(a, b, c), (a, b, 2L), (b, c, 2L))
    assertEquals(res(v2(path, 1.5)), ("CONVERGED", 3, same(path, b)))
    // s = 0.1 is the binary64 value 0.1000000000000000055511151231257827..., used unaltered by
    // the exact formulation (not the decimal 0.1); with d = 0 it never moves and never ties
    assertNotEquals(new java.math.BigDecimal(0.1), new java.math.BigDecimal("0.1"))
    assertEquals(desiredExactScores(k2w1, k2w1.identity.updated(b, a), b, 0.1), a)
  }

  test("s > W: CONVERGED@1 with own labels (K5 W=10 s=10.5; P5 W=4 s=4.5; s=1e300)") {
    // Every d <= W < s, and a tie needs d == s, so nobody wants in round 1.
    val k = (1 to 5).map(id).toVector
    val k5 = graph(k, (for i <- 0 until 5; j <- (i + 1) until 5 yield (k(i), k(j), 1L))*)
    assertEquals(k5.totalWeight, 10L)
    val p5 = graph(k, (0 until 4).map(i => (k(i), k(i + 1), 1L))*)
    for (g, s) <- Seq(k5 -> 10.5, p5 -> 4.5, k5 -> 1e300, p5 -> 1e300) do
      val r = v2(g, s)
      assertEquals((r.status, r.iterations, r.labels), ("CONVERGED", 1, g.identity), s"s=$s")
    assertEquals(roundBound(k5, 10.5), 1L)
    // boundary s == W moves (the tie at d == s is a T1 move): K2 w=1 s=1 above converged at 2
  }

  // ------------------------------------------------------------------ preconditions and decide

  test("preconditions: weights, self-loops, duplicates, W < 2^53, selfWeight, cap, lookback") {
    val (a, b, c) = (id(1), id(2), id(3))
    def rejected(e: Either[String, ?], word: String): Unit = e match
      case Left(m)  => assert(m.contains(word), s"'$m' should mention '$word'")
      case Right(v) => fail(s"accepted, expected a rejection mentioning '$word': $v")
    rejected(build(Seq(a, b), Seq((a, b, 0L))), "< 1")
    rejected(build(Seq(a, b), Seq((a, b, -3L))), "< 1")
    rejected(build(Seq(a), Seq((a, a, 1L))), "self-loop")
    rejected(build(Seq(a, b), Seq((a, b, 1L), (a, b, 2L))), "duplicate")
    rejected(build(Seq(a, b), Seq((a, b, 1L), (b, a, 1L))), "duplicate")
    rejected(build(Seq(a, b, c), Seq((a, b, 1L << 52), (b, c, 1L << 52))), "2^53")
    rejected(build(Seq(a, b), Seq((a, b, Two53))), "2^53")
    rejected(build(Seq(a, b, c), Seq((a, b, Long.MaxValue), (b, c, Long.MaxValue))), "2^53")
    rejected(build(Seq(""), Seq.empty), "empty")
    rejected(buildIntegral(Seq(a, b), Seq((a, b, 2.5))), "non-integral")
    rejected(buildIntegral(Seq(a, b), Seq((a, b, 0.0))), "< 1")
    rejected(buildIntegral(Seq(a, b), Seq((a, b, Double.NaN))), "non-finite")
    rejected(buildIntegral(Seq(a, b), Seq((a, b, Double.PositiveInfinity))), "non-finite")
    rejected(buildIntegral(Seq(a, b), Seq((a, b, Two53.toDouble))), "2^53")
    // W = 2^53 - 1 is accepted; integral Double weights are accepted
    val edge = build(Seq(a, b, c), Seq((a, b, 1L << 52), (b, c, (1L << 52) - 1L)))
    assertEquals(edge.map(_.totalWeight), Right(Two53 - 1L))
    assertEquals(buildIntegral(Seq(a, b), Seq((a, b, 3.0))).map(_.totalWeight), Right(3L))
    val g = graph(Seq(a, b), (a, b, 1L))
    rejected(run(g, Double.NaN, 50, 4), "not finite")
    rejected(run(g, Double.PositiveInfinity, 50, 4), "not finite")
    rejected(run(g, -0.5, 50, 4), "< 0")
    rejected(run(g, 1.0, 0, 4), "iterationCap")
    rejected(run(g, 1.0, 50, 0), "cycleLookback")
    intercept[IllegalArgumentException](desired(g, g.identity, a, -1.0))
  }

  test("decide: v1 precedence kept, rule 2' turns a zero mismatch at k >= 2 into a failure") {
    assertEquals(decide(Vector(0L), 1, 50), Right(Some("CONVERGED")))
    assertEquals(decide(Vector(0L, 0L), 2, 50), Right(Some("CONVERGED"))) // CONVERGED first
    assertEquals(decide(Vector(2L, 0L), 2, 50), Left(CycleInvariant))
    assertEquals(decide(Vector(2L, 1L, 3L, 0L), 4, 4), Left(CycleInvariant)) // before CAP
    assertEquals(decide(Vector(1L, 2L), 2, 2), Right(Some("CAP_REACHED")))
    assertEquals(decide(Vector(1L), 1, 50), Right(None))
    assertEquals(CycleInvariant, "label-propagation-v2 invariant violated: CYCLE_DETECTED")
    // the defensive path end to end: the v1 synchronous schedule under the v2 decide on K2 w=2
    // s=1 repeats A_0 at round 2 -> Left, never a CYCLE_DETECTED status
    val (a, b) = (id(1), id(2))
    val g = graph(Seq(a, b), (a, b, 2L))
    assertEquals(runWith(g, 50, 4)(as => v1ExactStep(g, as, 1.0)), Left(CycleInvariant))
  }
