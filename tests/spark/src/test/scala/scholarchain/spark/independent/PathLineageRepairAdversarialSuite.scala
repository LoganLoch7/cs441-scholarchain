package scholarchain.spark.independent

import java.io.{ByteArrayOutputStream, OutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import scala.collection.mutable

import org.apache.spark.sql.DataFrame

import scholarchain.spark.jobs.Paths

import Fixtures.{FResearcher, FWork, Fixture, Params, scId}

// c14 (HA42), test-engineer: independent adversarial tests of the path-search lineage repair
// (jobs/Paths.scala: in both BFS loops the frontier and the visited set are cut on the
// checkpoint schedule; the visited set is cut once more before the evidence reconstruction).
//
// SYNTHETIC fixture PL, run END TO END through the public entry point (runAnalysis) with
// `--checkpoint-interval` 2 and 4, adaptive query execution on and off (four runs):
//   - window 2020 (75 researchers, 7 components): chain A r1 - ... - r30 (smallest ID at one
//     end), two disjoint chains (r101..r108, r201..r205), a 12-cycle with a 4-node tail,
//     a two-branch "diamond" with min-parent ties at hops 4 (a checkpoint hop of both
//     intervals), 5, 6, 7 and 8, and two isolated researchers (single-author works);
//   - window 2021: chain E of 40 researchers whose smallest ID is in the centre, so components
//     converge in 21 iterations but the statistics BFS (eccentricity 39) is NOT exhausted
//     within the cap of 32 hops: the window is truncated (no statistics, one violation).
// Evidence depth 9 (> both intervals; not a multiple of either, so the reconstruction cut is
// exercised); the statistics BFS runs all 32 hops (2020 is exhausted at hop 30).
//
// Expectations come from PathLineageReference, a plain-Scala reference written here (FIFO BFS
// distances; the parent of a node is DEFINED afterwards as the smallest neighbour exactly one hop
// closer, not computed by a frontier loop; nearest rank by sorted position). It shares no code
// with Spark or production helpers, and is cross-checked against the independent Oracle and
// against hand-derived values (PL0).
//
// Lineage (PL1) is observed through the package-private test hook Paths.HopProbe: the analysed
// plan node counts of the frontier and visited frames every hop hands to the next one. No exact
// plan-node count is asserted. A frame above `Ceiling` nodes aborts the run at once, so an
// unrepaired (ever-growing) frontier fails fast instead of hanging.
//
// Files are written only under the suite's temporary directory (IndependentSparkSuite).
//
// repair-01 (test-engineer): the entry point now refuses a path-pairs file containing a self
// pair (InputDefect, exit 3, nothing written; spark repair-01 minor 5). The self pair (5, 5) was
// therefore moved out of the valid `pairs` of PL1-PL3 into its own rejection test, PL4, which
// runs the same fixture with the self pair inserted at pair position 4 (its former position)
// and alone. PL4 tees System.err in memory only, to read the defect line.
object PathLineageFixture:
  def r(n: Int): String = scId(n)
  def wk(n: Int): String = f"dblp:conf/tepl/W$n%03d"

  val Y2020: Oracle.Window = Oracle.Window("y2020", 2020, 2020)
  val Y2021: Oracle.Window = Oracle.Window("y2021", 2021, 2021)
  val W1: String = Y2020.key
  val W2: String = Y2021.key

  val MaxDepth = 9
  // component iteration cap = statistics BFS hop cap
  val Cap = 32
  val Q = 0.75
  val ExactMax = 40
  val SampleSize = 100
  val Seed = 7L

  // window 2020
  val chainA: Vector[Int] = (1 to 30).toVector
  val chainB: Vector[Int] = (101 to 108).toVector
  val chainC: Vector[Int] = (201 to 205).toVector
  // ring order of the 12-cycle (antipodal pairs have two shortest paths)
  val ring: Vector[Int] = Vector(301, 310, 303, 312, 305, 308, 307, 306, 309, 304, 311, 302)
  // the tail hangs at ring(6) = 307
  val tail: Vector[Int] = Vector(307, 313, 314, 315, 316)
  // branch a starts with the smaller hop-1 node (402) but loses the min-parent tie at 450
  val diamond: Vector[Vector[Int]] = Vector(
    Vector(401, 402, 430, 431, 440, 450, 451, 452, 453),
    Vector(401, 403, 404, 405, 439, 450),
    Vector(431, 460, 405)
  )
  val isolated: Vector[Int] = Vector(501, 502)

  // window 2021: chain E, positions 0..39, the smallest ID (700) at position 20
  def e(pos: Int): Int = if pos >= 20 then 700 + 2 * (pos - 20) else 701 + 2 * (20 - pos)
  val chainE: Vector[Int] = (0 until 40).toVector.map(e)

  private def links(ns: Vector[Int]): Vector[(Int, Int)] = ns.zip(ns.drop(1))

  val chains2020: Vector[Vector[Int]] =
    Vector(chainA, chainB, chainC, ring :+ ring.head, tail) ++ diamond
  val edges2020: Vector[(Int, Int)] = chains2020.flatMap(links)
  val edges2021: Vector[(Int, Int)] = links(chainE)
  val nodes2020: Vector[Int] = (chains2020.flatten ++ isolated).distinct.sorted
  val nodes2021: Vector[Int] = chainE.sorted

  // one work per edge (two resolved authors) and one single-author work per isolated researcher
  private val teams: Vector[(Int, Vector[Int])] = Vector(
    edges2020.map((a, b) => (2020, Vector(a, b))),
    edges2021.map((a, b) => (2021, Vector(a, b))),
    isolated.map(n => (2020, Vector(n)))
  ).flatten

  val works: Vector[FWork] = teams.zipWithIndex.map { case ((year, ns), i) =>
    FWork(wk(i + 1), Some(year), ns.map(n => Some(r(n))))
  }

  val fixture: Fixture = Fixture(
    works,
    (nodes2020 ++ nodes2021).map(n => FResearcher(r(n))),
    hadoopCap = 10,
    runSeed = 1414
  )

  val pairs: Vector[(Int, Int)] = Vector(
    (1, 10), // FOUND exactly at the depth bound
    (1, 11), // one hop beyond the bound: NOT_WITHIN_BOUND
    (30, 22), // reverse direction
    (101, 108),
    (101, 203), // two disjoint chains: DIFFERENT_COMPONENT
    (301, 307), // antipodal on the 12-cycle: min-parent tie at hop 6
    (313, 301), // from the tail across the cycle: tie at hop 7
    (301, 316), // distance 10, same component: NOT_WITHIN_BOUND
    (312, 316),
    (401, 450), // tie at hop 5: 450 <- 439 (not the branch of the smaller hop-1 node)
    (401, 453),
    (401, 460), // tie at hop 4, a checkpoint hop of both intervals
    (453, 401), // reverse: ties at hops 6 and 8
    (501, 1), // isolated researchers
    (501, 502),
    (1, 501),
    (1, e(0)), // researchers of different windows: no row in either window
    (e(0), e(39)), // 2021: NOT_WITHIN_BOUND
    (e(17), e(25)),
    (e(25), e(17))
  )

  // repair-01: a self pair is an input defect of the whole path-pairs file (PL4); 1-based
  // position of the self pair in `pairsWithSelf` (where it stood in `pairs` before repair-01)
  val selfPair: (Int, Int) = (5, 5)
  val selfPairPosition = 4
  val pairsWithSelf: Vector[(Int, Int)] = pairs.patch(selfPairPosition - 1, Vector(selfPair), 0)

  val params: Params = Params(
    windows = Vector(Y2020, Y2021),
    cap = 4,
    componentCap = Cap,
    communityCap = 6,
    maxDepth = MaxDepth,
    sampleSize = SampleSize,
    seed = Seed,
    percentile = Q,
    exactMax = ExactMax,
    pathPairs = pairs.map((s, t) => (r(s), r(t)))
  )

// Plain-Scala reference (no Spark, no production code): undirected window graph, FIFO BFS.
object PathLineageReference:
  final case class G(nodes: Vector[String], adj: Map[String, Vector[String]]):
    def neighbours(v: String): Vector[String] = adj.getOrElse(v, Vector.empty)

  def graph(nodes: Seq[String], edges: Seq[(String, String)]): G =
    val both = edges.flatMap((a, b) => Vector(a -> b, b -> a))
    val adj = both.groupMap(_._1)(_._2).map((k, vs) => k -> vs.toVector.distinct.sorted)
    G(nodes.toVector.sorted, adj)

  // hop distance from s to every node reachable from s
  def distances(g: G, s: String): Map[String, Int] =
    val dist = mutable.HashMap(s -> 0)
    val queue = mutable.Queue(s)
    while queue.nonEmpty do
      val u = queue.dequeue()
      g.neighbours(u).filterNot(dist.contains).foreach { v =>
        dist(v) = dist(u) + 1
        queue.enqueue(v)
      }
    dist.toMap

  // node -> smallest node of its connected component
  def components(g: G): Map[String, String] = g.nodes.map(v => v -> distances(g, v).keys.min).toMap

  def eccentricity(g: G): Int = g.nodes.map(v => distances(g, v).values.max).max

  final case class Evidence(status: String, distance: Option[Int], path: Vector[String])

  // bounded evidence: FOUND iff the distance is <= maxDepth; the path is read back from t through
  // parent(v) = the code-point-smallest neighbour of v exactly one hop closer to s
  def evidence(g: G, comp: Map[String, String], s: String, t: String, maxDepth: Int): Evidence =
    val dist = distances(g, s)
    def parent(v: String): String =
      g.neighbours(v).filter(u => dist.get(u).contains(dist(v) - 1)).min
    val d = dist.get(t).filter(_ <= maxDepth)
    lazy val path = Iterator.iterate(t)(parent).take(d.get + 1).toVector.reverse
    if d.nonEmpty then Evidence("FOUND", d, path)
    else if comp(s) != comp(t) then Evidence("DIFFERENT_COMPONENT", None, Vector.empty)
    else Evidence("NOT_WITHIN_BOUND", None, Vector.empty)

  final case class Stats(pairs: Long, average: Double, effective: Double, max: Int)

  // ordered (source, node) pairs at finite distance >= 1 over the whole window graph; effective
  // diameter = the distance at sorted position i for the first i with (i + 1) >= q * pairs
  def stats(g: G, sources: Seq[String], q: Double): Option[Stats] =
    val ds = sources.toVector.flatMap(s => distances(g, s).values.filter(_ >= 1)).sorted
    val n = ds.size
    val rank = ds.indices.find(i => (i + 1).toDouble >= n.toDouble * q)
    rank.map(i => Stats(n.toLong, ds.map(_.toLong).sum.toDouble / n, ds(i).toDouble, ds.last))

class PathLineageRepairAdversarialSuite extends IndependentSparkSuite:
  import PathLineageFixture.*
  import PathLineageReference.{Evidence, G}

  private val AdaptiveKey = "spark.sql.adaptive.enabled"
  // analysed-plan node bounds: a cut frame is the checkpoint leaf (at most CutMax nodes); a frame
  // above Ceiling aborts the run (generous; only an unbounded lineage reaches it)
  private val CutMax = 3
  private val Ceiling = 20000

  // generous growth allowance between two hops of the same checkpoint phase
  private def grow(n: Int): Int = n + n / 4 + 16

  private val configs: Vector[(Int, Boolean)] = Vector((2, true), (2, false), (4, true), (4, false))

  // ---------------------------------------------------------------- reference expectations

  private def refGraph(nodes: Vector[Int], edges: Vector[(Int, Int)]): G =
    PathLineageReference.graph(nodes.map(r), edges.map((a, b) => (r(a), r(b))))

  private lazy val graphs: Map[String, G] =
    Map(W1 -> refGraph(nodes2020, edges2020), W2 -> refGraph(nodes2021, edges2021))

  private lazy val comps: Map[String, Map[String, String]] =
    graphs.map((w, g) => w -> PathLineageReference.components(g))

  private lazy val oracleGraphs: Map[String, Oracle.OGraph] = Map(
    W1 -> Oracle.window(fixture.oracleWorks, Y2020, params.cap).graph,
    W2 -> Oracle.window(fixture.oracleWorks, Y2021, params.cap).graph
  )

  // (window, source, target) -> reference evidence, for every configured pair with s != t whose
  // researchers are both in the window graph
  private lazy val expectedEvidence: Map[(String, String, String), Evidence] =
    val rows = for
      w <- Vector(W1, W2)
      (s, t) <- pairs.map((a, b) => (r(a), r(b)))
      g = graphs(w)
      if s != t && g.nodes.contains(s) && g.nodes.contains(t)
    yield (w, s, t) -> PathLineageReference.evidence(g, comps(w), s, t, MaxDepth)
    rows.toMap

  private def found(ns: Int*): Evidence = Evidence("FOUND", Some(ns.size - 1), ns.toVector.map(r))

  test("PL0 reference BFS: fixture design, agreement with Oracle, hand-derived values") {
    // the reference graphs are the Oracle's window populations and coauthor edges
    Vector(W1, W2).foreach { w =>
      val og = oracleGraphs(w)
      val g = graphs(w)
      assertEquals(og.nodes, g.nodes, w)
      g.nodes.foreach(v => assertEquals(og.neighbours(v), g.neighbours(v), s"$w $v"))
      assertEquals(Oracle.components(og), comps(w), w)
    }
    assertEquals((graphs(W1).nodes.size, comps(W1).values.toSet.size), (75, 7))
    // components converge within the cap in both windows (Oracle min-label simulation)
    val it1 = Oracle.minLabelIterations(oracleGraphs(W1), Cap)
    val it2 = Oracle.minLabelIterations(oracleGraphs(W2), Cap)
    assertEquals((it1.converged, it1.iterations), (true, 30))
    assertEquals((it2.converged, it2.iterations), (true, 21))
    // 2020 is exhausted at hop 30 <= Cap; 2021 still has a frontier after hop Cap
    assertEquals(PathLineageReference.eccentricity(graphs(W1)), 29)
    assertEquals(PathLineageReference.eccentricity(graphs(W2)), 39)
    assert(29 < Cap && 39 >= Cap)

    // evidence: the reference equals the Oracle's bounded min-parent BFS
    expectedEvidence.foreach { (k, ev) =>
      val (w, s, t) = k
      val og = oracleGraphs(w)
      val o = Oracle.pathEvidence(og, Oracle.components(og), true, s, t, MaxDepth)
      assertEquals(Evidence(o.status, o.distance, o.path), ev, k.toString)
    }
    def ev(w: String, s: Int, t: Int): Evidence = expectedEvidence((w, r(s), r(t)))
    assertEquals(ev(W1, 1, 10), found((1 to 10)*))
    assertEquals(ev(W1, 1, 11).status, "NOT_WITHIN_BOUND")
    assertEquals(ev(W1, 30, 22), found((30 to 22 by -1)*))
    assertEquals(ev(W1, 101, 203).status, "DIFFERENT_COMPONENT")
    assertEquals(ev(W1, 301, 307), found(301, 302, 311, 304, 309, 306, 307))
    assertEquals(ev(W1, 313, 301), found(313, 307, 306, 309, 304, 311, 302, 301))
    assertEquals(ev(W1, 301, 316).status, "NOT_WITHIN_BOUND")
    assertEquals(ev(W1, 312, 316), found(312, 305, 308, 307, 313, 314, 315, 316))
    assertEquals(ev(W1, 401, 450), found(401, 403, 404, 405, 439, 450))
    assertEquals(ev(W1, 401, 453), found(401, 403, 404, 405, 439, 450, 451, 452, 453))
    assertEquals(ev(W1, 401, 460), found(401, 403, 404, 405, 460))
    assertEquals(ev(W1, 453, 401), found(453, 452, 451, 450, 440, 431, 430, 402, 401))
    assertEquals(ev(W1, 501, 502).status, "DIFFERENT_COMPONENT")
    assertEquals(ev(W1, 1, 501).status, "DIFFERENT_COMPONENT")
    assertEquals(ev(W2, e(0), e(39)).status, "NOT_WITHIN_BOUND")
    assertEquals(ev(W2, e(17), e(25)), found((17 to 25).map(e)*))
    assertEquals(ev(W2, e(25), e(17)), found((25 to 17 by -1).map(e)*))
    assert(!expectedEvidence.contains((W1, r(5), r(5))))
    assert(!expectedEvidence.keySet.exists((_, s, t) => s == r(1) && t == r(e(0))))
    assertEquals(expectedEvidence.size, 19)
    assertEquals(expectedEvidence.values.count(_.status == "FOUND"), 12)

    // statistics: the reference equals the Oracle for the window scope and every component
    val g1 = graphs(W1)
    val members = comps(W1).groupMap(_._2)(_._1).values.map(_.toVector.sorted).toVector
    (g1.nodes +: members.filter(_.size >= 2)).foreach { scope =>
      val mine = PathLineageReference.stats(g1, scope, Q).get
      val o = Oracle.pathStats(oracleGraphs(W1), scope, Q)
      assertEquals(o.reachablePairs, mine.pairs, scope.head)
      assertEqualsDouble(o.average.get, mine.average, 1e-9, scope.head)
      assertEquals(o.effective, Some(mine.effective), scope.head)
      assertEquals(o.maxObserved, Some(mine.max), scope.head)
    }
    // chain A (n = 30): n(n-1) pairs, average (n+1)/3, nearest-rank 0.75 quantile 15, max 29
    val chain = PathLineageReference.stats(g1, chainA.map(r), Q).get
    assertEquals((chain.pairs, chain.effective, chain.max), (870L, 15.0, 29))
    assertEqualsDouble(chain.average, 31.0 / 3, 1e-9)
    // window 2020: 30*29 + 8*7 + 5*4 + 16*15 + 14*13 ordered pairs
    assertEquals(PathLineageReference.stats(g1, g1.nodes, Q).map(_.pairs), Some(1368L))
  }

  // ---------------------------------------------------------------- the runs

  private final case class Hop(frontier: Int, visited: Int)

  private final case class Observed(
      run: RunOutput,
      hops: Map[String, Map[Int, Hop]],
      adaptiveSeen: Set[String],
      aborted: Option[String]
  )

  private val cache = mutable.Map[(Int, Boolean), Observed]()

  private def observed(interval: Int, adaptive: Boolean): Observed =
    cache.getOrElseUpdate((interval, adaptive), runOnce(interval, adaptive))

  private def analysedPlanNodes(df: DataFrame): Int =
    df.queryExecution.analyzed.collect { case _ => 1 }.size

  private def runOnce(interval: Int, adaptive: Boolean): Observed =
    val hops = mutable.Map[String, mutable.Map[Int, Hop]]()
    val adaptiveSeen = mutable.Set[String]()
    var aborted = Option.empty[String]
    val observer: Paths.HopProbe.Observer = (loop, hop, frontier, visited) =>
      adaptiveSeen += spark.conf.get(AdaptiveKey)
      val x = Hop(analysedPlanNodes(frontier), analysedPlanNodes(visited))
      hops.getOrElseUpdate(loop, mutable.Map[Int, Hop]()).update(hop, x)
      if x.frontier > Ceiling || x.visited > Ceiling then
        aborted = Some(s"$loop hop $hop: $x exceeds $Ceiling analysed-plan nodes")
        throw IllegalStateException(s"test-engineer abort: ${aborted.getOrElse("")}")
    val name = s"lineage-i$interval-aqe-$adaptive"
    val runId = Fixtures.runId(14200L + 10L * interval + (if adaptive then 1L else 0L))
    val extra = Vector("--checkpoint-interval", interval.toString)
    val previous = spark.conf.getOption(AdaptiveKey)
    val run =
      try
        spark.conf.set(AdaptiveKey, adaptive.toString)
        Paths.HopProbe.observing(observer) {
          runAnalysis(fixture, params, name, runId, (_, _) => extra)
        }
      finally previous.fold(spark.conf.unset(AdaptiveKey))(v => spark.conf.set(AdaptiveKey, v))
    val frozen = hops.map((loop, m) => loop -> m.toMap).toMap
    Observed(run, frozen, adaptiveSeen.toSet, aborted)

  // ---------------------------------------------------------------- lineage (HopProbe)

  private def checkLineage(interval: Int, adaptive: Boolean): Unit =
    val o = observed(interval, adaptive)
    assertEquals(o.aborted, None)
    assertEquals(o.adaptiveSeen, Set(adaptive.toString))
    val recorded = o.run.runManifest("parameters")("spark.checkpointInterval").str
    assertEquals(recorded, interval.toString)
    assertEquals(o.hops.keySet, Set("evidence", "evidence-reconstruction", "statistics"))
    // evidence: MaxDepth hops (r1's frontier never empties earlier); statistics: all Cap hops
    // (2021 is never exhausted), i.e. several checkpoint periods in both loops
    assertEquals(o.hops("evidence").keySet, (1 to MaxDepth).toSet)
    assertEquals(o.hops("statistics").keySet, (1 to Cap).toSet)
    assertEquals(o.hops("evidence-reconstruction").keySet, Set(MaxDepth))
    // MaxDepth (9) is not a checkpoint hop: the reconstruction still reads a cut visited set
    val reconstruction = o.hops("evidence-reconstruction")(MaxDepth)
    assert(reconstruction.visited <= CutMax, s"reconstruction visited plan: $reconstruction")
    Vector("evidence", "statistics").foreach { loop =>
      val hops = o.hops(loop)
      hops.toVector.sortBy(_._1).foreach { (h, x) =>
        if h % interval == 0 then
          assert(x.frontier <= CutMax, s"$loop hop $h: frontier not cut at a checkpoint hop: $x")
          assert(x.visited <= CutMax, s"$loop hop $h: visited not cut at a checkpoint hop: $x")
        else
          // the schedule is unchanged: frames between checkpoint hops are not checkpoints
          assert(x.frontier > 1 && x.visited > 1, s"$loop hop $h: cut off the schedule: $x")
        // no growth across checkpoint boundaries (same phase, one interval later)
        hops.get(h + interval).filter(_ => h > interval).foreach { y =>
          assert(y.frontier <= grow(x.frontier), s"$loop: frontier $x (hop $h) -> $y")
          assert(y.visited <= grow(x.visited), s"$loop: visited $x (hop $h) -> $y")
        }
      }
      // every later hop stays within the first full checkpoint period's largest frame
      val period = (interval + 1 to 2 * interval).flatMap(hops.get)
      assertEquals(period.size, interval, s"$loop: first full checkpoint period")
      val bound = grow(period.map(x => math.max(x.frontier, x.visited)).max)
      hops.filter(_._1 > 2 * interval).foreach { (h, x) =>
        assert(x.frontier <= bound && x.visited <= bound, s"$loop hop $h: $x exceeds $bound")
      }
    }

  // ---------------------------------------------------------------- results

  private def checkResults(o: Observed): Unit =
    val run = o.run
    assertEquals(o.aborted, None)
    // the truncated 2021 statistics fail the gate (exit 4); outputs are written
    assertEquals(run.exitCode, 4)
    val unconverged = "integrity violation UNCONVERGED_OUTPUT: 1 rows, 1 occurrences"
    assert(run.gateReasons.contains(unconverged), run.gateReasons.mkString("; "))
    val windows = run.summary("windows").arr.toVector.map(x => x("windowKey").str -> x).toMap
    Vector(W1, W2).foreach { w =>
      assertEquals(windows(w)("componentStatus").str, "CONVERGED", w)
      assertEquals(windows(w)("graphCompleteness").str, "COMPLETE", w)
    }
    val truncated = run.violationsWithDetail.filter(_._1 == "UNCONVERGED_OUTPUT")
    assertEquals(truncated.map(v => (v._2, v._3, v._4)), Vector((Some(W2), None, 1L)))
    assert(truncated.head._5.contains("path-statistics"), truncated.head._5)

    // ---- path_evidence
    val evidence = run.rows("path_evidence")
    val got = evidence.map { x =>
      val w = R.str(x, "windowKey")
      val key = (w, R.str(x, "sourceResearcherId"), R.str(x, "targetResearcherId"))
      val distance = R.optLng(x, "distance").map(_.toInt)
      key -> Evidence(R.str(x, "status"), distance, R.strs(x, "researcherPath"))
    }
    assertEquals(got.size, expectedEvidence.size)
    val byKey = got.toMap
    assertEquals(byKey.keySet, expectedEvidence.keySet)
    expectedEvidence.foreach((k, ev) => assertEquals(byKey(k), ev, k.toString))
    assertEquals(evidence.map(R.str(_, "pathId")).distinct.size, evidence.size)
    val edgeEnds = run
      .rows("coauthored_with")
      .map { x =>
        val ends = Set(R.str(x, "researcherA"), R.str(x, "researcherB"))
        (R.str(x, "windowKey"), R.str(x, "edgeId")) -> ends
      }
      .toMap
    evidence.foreach { x =>
      val w = R.str(x, "windowKey")
      val id = R.str(x, "pathId")
      assertEquals(R.lng(x, "maxDepth"), MaxDepth.toLong, id)
      assertEquals(R.str(x, "componentStatus"), "CONVERGED", id)
      // edgePath: the window's coauthor edges between consecutive researchers of the path
      val path = R.strs(x, "researcherPath")
      val hops = path.zip(path.drop(1)).map((a, b) => Set(a, b))
      val edges = R.strs(x, "edgePath").map(eid => edgeEnds.getOrElse((w, eid), Set("?")))
      assertEquals(edges, hops, s"edgePath of $id")
    }
    val queries = 2L * pairs.count((s, t) => s != t)
    val skipped = queries - expectedEvidence.size
    val foundCount = expectedEvidence.values.count(_.status == "FOUND").toLong
    assertEquals(run.counter("pathQueries"), Vector(queries))
    assertEquals(run.counter("pathQueriesSkippedNotInWindowGraph"), Vector(skipped))
    assertEquals(run.counter("pathsFound"), Vector(foundCount))

    // ---- path_statistics (2021 truncated: no row; 2020: window scope + 5 component scopes)
    val stats = run.rows("path_statistics")
    assert(stats.forall(x => R.str(x, "windowKey") == W1), "the truncated 2021 window has rows")
    val g = graphs(W1)
    val components = comps(W1).groupMap(_._2)(_._1).values.map(_.toSet).toVector
    val members = run
      .rows("component_membership")
      .filter(x => R.str(x, "windowKey") == W1)
      .groupMap(R.str(_, "componentId"))(R.str(_, "researcherId"))
      .map((c, rs) => c -> rs.toSet)
    assertEquals(members.values.toSet, components.toSet, "component membership")
    assertEquals(stats.size, 1 + components.count(_.size >= 2))
    stats.foreach { x =>
      val componentId = R.optStr(x, "componentId")
      val scope = componentId.fold(g.nodes.toSet)(members)
      val label = componentId.getOrElse("window scope")
      val ref = PathLineageReference.stats(g, scope.toVector.sorted, Q).get
      // every component (<= 30) is exact; the window scope (75 > ExactMax) is sampled, with
      // SampleSize >= 75 so that every researcher is a source
      val exact = componentId.nonEmpty
      val method = if exact then "EXACT_ALL_SOURCES" else "SAMPLED_SOURCES"
      val scopeComponents = if exact then 1L else components.size.toLong
      val seed = if exact then Option.empty[Long] else Some(Seed)
      assert(scope.size >= 2, label)
      assertEquals(R.lng(x, "scopeSize"), scope.size.toLong, label)
      assertEquals(R.str(x, "componentStatus"), "CONVERGED", label)
      assertEquals(R.str(x, "method"), method, label)
      assertEquals(R.optLng(x, "scopeComponentCount"), Some(scopeComponents), label)
      assertEquals(R.lng(x, "sampleSize"), scope.size.toLong, label)
      assertEquals(R.optLng(x, "sampleSeed"), seed, label)
      assertEqualsDouble(R.dbl(x, "effectiveDiameterPercentile"), Q, 1e-12, label)
      assertEquals(R.lng(x, "reachablePairs"), ref.pairs, label)
      assertEqualsDouble(R.dbl(x, "averageDistance"), ref.average, 1e-9, label)
      assertEqualsDouble(R.dbl(x, "effectiveDiameter"), ref.effective, 1e-12, label)
      assertEquals(R.lng(x, "maxObservedDistance"), ref.max.toLong, label)
      assertEquals(R.optLng(x, "exactDiameter"), Option.when(exact)(ref.max.toLong), label)
    }

  // ---------------------------------------------------------------- tests per configuration

  configs.foreach { (interval, adaptive) =>
    val label = s"interval $interval, AQE ${if adaptive then "on" else "off"}"
    test(s"PL1 $label: frontier and visited plans cut at checkpoint hops, no growth") {
      checkLineage(interval, adaptive)
    }
    test(s"PL2 $label: path_evidence, path_statistics, truncation equal the reference") {
      checkResults(observed(interval, adaptive))
    }
  }

  test("PL3 all four runs publish identical path_evidence and path_statistics rows") {
    def logical(o: Observed, table: String): Vector[String] =
      o.run.table(table).drop("provenance").toJSON.collect().toVector.sorted
    Vector("path_evidence", "path_statistics").foreach { t =>
      val all = configs.map((i, a) => logical(observed(i, a), t))
      assert(all.head.nonEmpty, t)
      all.tail.foreach(x => assertEquals(x, all.head, t))
    }
  }

  // ---------------------------------------------------------------- rejected input (repair-01)

  // runs `body` with System.err teed into memory (the original stream still receives every byte);
  // returns the result and the captured stderr lines. Nothing is written to any file.
  private def withStderr[A](body: => A): (A, Vector[String]) =
    val original = System.err
    val buffer = ByteArrayOutputStream()
    val tee = new OutputStream:
      override def write(b: Int): Unit =
        original.write(b)
        buffer.synchronized(buffer.write(b))
      override def write(b: Array[Byte], off: Int, len: Int): Unit =
        original.write(b, off, len)
        buffer.synchronized(buffer.write(b, off, len))
      override def flush(): Unit = original.flush()
    val result =
      try
        System.setErr(PrintStream(tee, true, UTF_8))
        body
      finally
        System.err.flush()
        System.setErr(original)
    val text = buffer.synchronized(buffer.toString(UTF_8))
    (result, text.linesIterator.toVector)

  // one run of the PL fixture with `withPairs` as the path pairs; also counts HopProbe events
  // (none may occur: the run is refused before any path search)
  private def refusedRun(name: String, seed: Long, withPairs: Vector[(Int, Int)]) =
    var probeEvents = 0
    val observer: Paths.HopProbe.Observer = (_, _, _, _) => probeEvents += 1
    val p = params.copy(pathPairs = withPairs.map((s, t) => (r(s), r(t))))
    val (run, stderr) = withStderr {
      Paths.HopProbe.observing(observer) {
        runAnalysis(fixture, p, name, Fixtures.runId(seed))
      }
    }
    (run, stderr, probeEvents)

  test("PL4 a self pair in the path pairs is refused: exit 3, defect named, nothing written") {
    val (s, t) = selfPair
    assertEquals(s, t)
    assertEquals(pairsWithSelf.size, pairs.size + 1)
    assertEquals(pairsWithSelf(selfPairPosition - 1), selfPair)
    assertEquals(pairsWithSelf.filterNot(_ == selfPair), pairs)
    assert(!pairs.exists((a, b) => a == b), "the valid fixture holds no self pair")
    val cases = Vector(
      ("self-pair-among-valid", 14300L, pairsWithSelf, selfPairPosition),
      ("self-pair-alone", 14301L, Vector(selfPair), 1)
    )
    cases.foreach { (name, seed, withPairs, position) =>
      val (run, stderr, probeEvents) = refusedRun(name, seed, withPairs)
      assertEquals(run.exitCode, 3, name)
      val defect = s"input defect: path pair $position ('${r(s)} ${r(t)}'): source equals target"
      // exactly one defect (the self pair), named with its 1-based position in the file
      val shown = stderr.mkString("\n")
      assert(stderr.contains(defect), s"$name: no line '$defect' in stderr:\n$shown")
      assertEquals(stderr.count(_.startsWith("input defect:")), 1, name)
      // nothing written: no output directory at all (no manifest, no run_id table, no summary)
      assert(!Files.exists(run.out), s"$name: ${run.out} was written")
      assert(!Files.exists(run.out.resolve(s"run_id=${run.runId}")), name)
      // refused before any path search
      assertEquals(probeEvents, 0, name)
    }
  }
