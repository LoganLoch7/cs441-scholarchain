package scholarchain.spark.independent

import scala.collection.mutable

import org.apache.spark.sql.Row

import scholarchain.core.enums.MatchOutcome

import Fixtures.{FResearcher, FWork, Fixture, Params, scId}
import Views.{close, closeOpt}

/** SYNTHETIC property fixtures: 30 seeded random small collaboration graphs (java.util.Random, seed
  * 6441, generated in one pass), graph g entirely in year 2000 + g with its own window "g<g>". Each
  * graph has 4-12 researchers and 3-10 works of 1-5 distinct resolved researchers; some works add a
  * second mention of a team member, an unresolved mention, an identical duplicate line or an
  * unknown year; some researchers are CONFLICT identities. Spark cap 4, so some teams are capped.
  *
  * The 30 graphs are analysed in 3 runs of 10 graphs (to bound the memory of one run): run b holds
  * graphs 10b+1..10b+10, their 10 windows, and "all known years" over their years, which holds the
  * disjoint union of those 10 graphs. Every graph and every window is compared with the independent
  * oracle (metrics, edges, components, k-core, LPA communities, bridges, exact path statistics,
  * reconciliation) and with the structural invariants.
  */
object RandomGraphs:
  val Seed = 6441L
  val Graphs = 30
  val PerRun = 10
  val Cap = 4

  final case class Batch(index: Int, fixture: Fixture, windows: Vector[Oracle.Window])

  private def shuffle[A](xs: Vector[A], rnd: java.util.Random): Vector[A] =
    val b = mutable.ArrayBuffer.from(xs)
    for i <- b.indices.reverse do
      val j = rnd.nextInt(i + 1)
      val t = b(i)
      b(i) = b(j)
      b(j) = t
    b.toVector

  /** All 30 graphs from one Random stream, split into batches of 10 consecutive graphs. */
  def generate(): Vector[Batch] =
    val rnd = java.util.Random(Seed)
    val works = mutable.Map[Int, Vector[FWork]]()
    val researchers = mutable.Map[Int, Vector[FResearcher]]()
    for g <- 1 to Graphs do
      val n = 4 + rnd.nextInt(9)
      val ids = (1 to n).toVector.map(i => scId(1000 * g + i))
      researchers(g) = ids.map { id =>
        val conflict = rnd.nextDouble() < 0.1
        val status = if conflict then MatchOutcome.CONFLICT else MatchOutcome.ACCEPTED
        FResearcher(id, status, if conflict then 0.4 else 0.95)
      }
      val count = 3 + rnd.nextInt(8)
      works(g) = (1 to count).toVector.map { k =>
        val team: Vector[Option[String]] = shuffle(ids, rnd).take(1 + rnd.nextInt(5)).map(Some(_))
        val extraSame: Vector[Option[String]] =
          if rnd.nextDouble() < 0.15 then Vector(team.head) else Vector.empty
        val extraUnresolved: Vector[Option[String]] =
          if rnd.nextDouble() < 0.25 then Vector(None) else Vector.empty
        val authors = shuffle(team ++ extraSame ++ extraUnresolved, rnd)
        val year = if rnd.nextDouble() < 0.05 then None else Some(2000 + g)
        val lines = if rnd.nextDouble() < 0.1 then 2 else 1
        FWork(f"dblp:conf/teprop/G$g%02dW$k%02d", year, authors, lines)
      }
    (0 until Graphs / PerRun).toVector.map { b =>
      val gs = (b * PerRun + 1 to (b + 1) * PerRun).toVector
      val fixture = Fixture(
        gs.flatMap(works),
        gs.flatMap(researchers),
        hadoopCap = 10,
        runSeed = 70 + b
      )
      val windows = gs.map(g => Oracle.Window(s"g$g", 2000 + g, 2000 + g)) :+
        Oracle.Window("all known years", 2000 + gs.head, 2000 + gs.last)
      Batch(b, fixture, windows)
    }

class RandomGraphPropertySuite extends IndependentSparkSuite:
  private val batches = RandomGraphs.generate()
  private val SelfWeight = 1.0
  private val CommunityCap = 20
  private val Lookback = 4
  private val ExactMax = 12
  private val Sample = 5

  private val tables = Vector(
    "researcher_collaboration_metrics",
    "coauthored_with",
    "component_membership",
    "component_summary",
    "k_core",
    "community_membership",
    "community",
    "bridge_measure",
    "path_statistics"
  )

  /** One run of 10 graphs: its output (lazily computed) and the oracle of each window. */
  private final class Checked(b: RandomGraphs.Batch):
    val fixture: Fixtures.Fixture = b.fixture
    private val params = Params(
      b.windows,
      cap = RandomGraphs.Cap,
      representativeLimit = 2,
      maximumTeamLimit = 2,
      componentCap = 50,
      kcoreCap = 50,
      selfWeight = SelfWeight,
      communityCap = CommunityCap,
      lookback = Lookback,
      maxDepth = 3,
      sampleSize = Sample,
      exactMax = ExactMax
    )
    lazy val run: RunOutput =
      runAnalysis(b.fixture, params, s"prop-${b.index}", Fixtures.runId(7001L + b.index))
    lazy val oracle: Vector[Oracle.WindowOutcome] =
      b.windows.map(w => Oracle.window(b.fixture.oracleWorks, w, RandomGraphs.Cap))
    lazy val byWindow: Map[String, Map[String, Vector[Row]]] =
      tables.map(t => t -> run.rows(t).groupBy(x => R.str(x, "windowKey"))).toMap
    def rows(table: String, w: Oracle.Window): Vector[Row] =
      byWindow(table).getOrElse(w.key, Vector.empty)

  test("S7 generator sanity: 30 graphs with capped, unresolved, duplicate and unknown-year cases") {
    val all = batches.flatMap(_.fixture.works)
    val teams = batches.flatMap(_.fixture.oracleWorks).map(Oracle.team)
    assertEquals(batches.size, 3)
    assertEquals(batches.map(_.windows.size), Vector(11, 11, 11))
    assertEquals(batches.flatMap(_.windows.filter(_.label.startsWith("g"))).size, 30)
    assert(teams.exists(_.r > RandomGraphs.Cap), "some capped team")
    assert(teams.exists(_.u > 0), "some unresolved mention")
    assert(teams.exists(_.duplicateResolved > 0), "some duplicate resolution")
    assert(all.exists(_.lines > 1), "some duplicate line")
    assert(all.exists(_.year.isEmpty), "some unknown-year work")
  }

  batches.foreach { batch =>
    val c = Checked(batch)
    val tag = s"[run ${batch.index + 1}/3, graphs ${batch.index * 10 + 1}-${batch.index * 10 + 10}]"
    import c.{fixture, oracle, rows, run}

    test(s"S7 $tag exit code and the exact violations follow the oracle (cap + LPA, HA2)") {
      // predicted rows: one EXPANSION_CAP_INCOMPLETE per incomplete window (subject none, count =
      // the oracle's number of capped works in that window) and one COMMUNITY_UNCONVERGED per
      // window with nodes whose independent label propagation ends CAP_REACHED or CYCLE_DETECTED
      // (subject none, count 1, explicit detail); nothing else
      val capRows = oracle.filterNot(_.complete).map { o =>
        val key: Option[String] = Some(o.window.key)
        ("EXPANSION_CAP_INCOMPLETE", key, Option.empty[String], o.capped.size.toLong)
      }
      val lpaRows = oracle.filter(_.nodes.nonEmpty).flatMap { o =>
        val lpa = Oracle.labelPropagation(o.graph, SelfWeight, CommunityCap, Lookback)
        val key: Option[String] = Some(o.window.key)
        val detail = Oracle.communityDetail(lpa.status, lpa.iterations, CommunityCap, Lookback)
        val row = ("COMMUNITY_UNCONVERGED", key, Option.empty[String], 1L, detail)
        Option.when(lpa.status != "CONVERGED")(row)
      }
      val got = run.violationsWithDetail
      assertEquals(
        got.map(v => (v._1, v._2, v._3, v._4)).sorted,
        (capRows ++ lpaRows.map(v => (v._1, v._2, v._3, v._4))).sorted,
        run.gateReasons.mkString("; ")
      )
      val gotLpa = got.filter(_._1 == "COMMUNITY_UNCONVERGED").sortBy(_._2)
      assertEquals(gotLpa, lpaRows.sortBy(_._2))
      val recon = Oracle.reconcile(
        fixture.candidates,
        fixture.resolution,
        fixture.oracleWorks,
        RandomGraphs.Cap,
        fixture.hadoopCap,
        fixture.removedLines
      )
      val expectedRows = capRows.map(v => v._1 -> v._4) ++ lpaRows.map(v => v._1 -> v._4)
      val expectedReasons = Oracle.gateReasons(expectedRows, recon)
      assertEquals(run.gateReasons, expectedReasons)
      val exit = if expectedReasons.isEmpty then 0 else 4
      assertEquals(run.exitCode, exit, expectedReasons.toString)
      assertEquals(run.gatePassed, expectedReasons.isEmpty)
      assertEquals(run.completeness, oracle.map(o => o.window.key -> o.completeness).toMap)
      // unconverged labels are kept as diagnostics with their status, never dropped
      oracle.filter(_.nodes.nonEmpty).foreach { o =>
        val lpa = Oracle.labelPropagation(o.graph, SelfWeight, CommunityCap, Lookback)
        assertEquals(run.communityStatus(o.window.key), lpa.status, o.window.label)
        val membership = rows("community_membership", o.window)
        assertEquals(membership.size, o.nodes.size, o.window.label)
        membership.foreach(x => assertEquals(R.str(x, "status"), lpa.status, o.window.label))
      }
    }

    test(s"S7 $tag metrics and edges equal the oracle in every window") {
      oracle.foreach { o =>
        val w = o.window
        val got = rows("researcher_collaboration_metrics", w).map { x =>
          R.str(x, "researcherId") -> Views.metric(x)
        }
        assertEquals(got.toMap, o.metrics.map((k, m) => k -> Views.metric(m, 2)), w.label)
        rows("researcher_collaboration_metrics", w).foreach { x =>
          val m = o.metrics(R.str(x, "researcherId"))
          assert(close(R.dbl(x, "averageCoauthorsObserved"), m.a))
          assert(close(R.dbl(x, "averageCoauthorsResolved"), m.aRes))
        }
        val edges = rows("coauthored_with", w).map { e =>
          (R.str(e, "researcherA"), R.str(e, "researcherB")) -> Views.edge(e)
        }
        assertEquals(edges.toMap, o.edges.map((k, e) => k -> Views.edge(e, 2)), w.label)
      }
    }

    test(s"S7 $tag invariants: A < B, unique pairs, sum W = 2 sum w, C = degree, T = Tr + Tu") {
      oracle.foreach { o =>
        val w = o.window
        val edges = rows("coauthored_with", w)
        val ends = edges.map(e => (R.str(e, "researcherA"), R.str(e, "researcherB")))
        ends.foreach((a, b) => assert(a < b, s"${w.label}: $a !< $b"))
        assertEquals(ends.distinct.size, ends.size, "one edge per pair")
        val degree = ends
          .flatMap((a, b) => Vector(a, b))
          .groupBy(identity)
          .map((k, v) => k -> v.size.toLong)
        val metrics = rows("researcher_collaboration_metrics", w).map { x =>
          R.str(x, "researcherId") -> Views.metric(x)
        }
        metrics.foreach { (id, m) =>
          assertEquals(m.t, m.tRes + m.tUnres)
          assertEquals(m.c, degree.getOrElse(id, 0L), s"${w.label} C of $id")
          assertEquals(m.w, m.tRes - m.cappedOcc)
        }
        val weights = edges.map(e => R.lng(e, "jointPublicationCount")).sum
        assertEquals(metrics.map(_._2.w).sum, 2L * weights, w.label)
        val sizes = rows("component_summary", w).map(x => R.lng(x, "size")).sum
        assertEquals(sizes, o.nodes.size.toLong, w.label)
      }
    }

    test(s"S7 $tag connected components (union-find) and min-label iteration counts") {
      oracle.foreach { o =>
        val w = o.window
        val g = o.graph
        val comp = Oracle.components(g)
        val summary = rows("component_summary", w)
        val minOf = summary.map(x => R.str(x, "componentId") -> R.str(x, "minimumMember")).toMap
        val got = rows("component_membership", w).map { x =>
          R.str(x, "researcherId") -> minOf(R.str(x, "componentId"))
        }
        assertEquals(got.toMap, comp, w.label)
        val sim = Oracle.minLabelIterations(g, 50)
        summary.foreach { x =>
          assertEquals(R.str(x, "status"), "CONVERGED")
          assertEquals(R.lng(x, "iterations"), sim.iterations.toLong, w.label)
        }
      }
    }

    test(s"S7 $tag k-core equals peeling; iterations follow the synchronous h-index update") {
      oracle.foreach { o =>
        val w = o.window
        val g = o.graph
        val got = rows("k_core", w).map { x =>
          R.str(x, "researcherId") -> R.lng(x, "coreness").toInt
        }
        assertEquals(got.toMap, Oracle.coreness(g), w.label)
        val sim = Oracle.kcoreIterations(g, 50)
        rows("k_core", w).foreach { x =>
          assertEquals(R.str(x, "status"), "CONVERGED")
          assertEquals(R.lng(x, "iterations"), sim.iterations.toLong, w.label)
          assertEquals(R.lng(x, "degree"), g.degree(R.str(x, "researcherId")).toLong)
        }
      }
    }

    test(s"S7 $tag LPA communities, status and iterations follow the written spec; bridges") {
      oracle.foreach { o =>
        val w = o.window
        val g = o.graph
        val lpa = Oracle.labelPropagation(g, SelfWeight, CommunityCap, Lookback)
        val membership = rows("community_membership", w)
        val got = membership.groupBy(x => R.str(x, "communityId")).values.map { xs =>
          xs.map(x => R.str(x, "researcherId")).sorted
        }
        assertEquals(got.toSet, lpa.communities, w.label)
        rows("community", w).foreach { x =>
          val status = (R.str(x, "status"), R.lng(x, "iterations"))
          assertEquals(status, (lpa.status, lpa.iterations.toLong), w.label)
        }
        val b = Oracle.bridges(g, lpa.labels)
        rows("bridge_measure", w).foreach { x =>
          val want = b(R.str(x, "researcherId"))
          assertEquals(R.lng(x, "degree"), want.degree.toLong)
          assertEquals(R.lng(x, "crossCommunityDegree"), want.cross.toLong)
          assertEquals(R.lng(x, "distinctNeighbouringCommunities"), want.distinctCommunities.toLong)
          assert(closeOpt(R.optDbl(x, "participationCoefficient"), want.participation), x.toString)
        }
      }
    }

    test(s"S7 $tag path statistics: exact scopes equal the oracle, sampled never exact") {
      oracle.foreach { o =>
        val w = o.window
        val g = o.graph
        val comp = Oracle.components(g)
        val minOf = rows("component_summary", w)
          .map(x => R.str(x, "componentId") -> R.str(x, "minimumMember"))
          .toMap
        rows("path_statistics", w).foreach { x =>
          val componentScope = R.optStr(x, "componentId").nonEmpty
          val members = R.optStr(x, "componentId") match
            case Some(id) => g.nodes.filter(v => comp(v) == minOf(id))
            case None     => g.nodes
          assertEquals(R.lng(x, "scopeSize"), members.size.toLong)
          // components in the scope: 1 for a component scope, all of the window's otherwise
          val components = members.map(comp).distinct.size.toLong
          assertEquals(R.optLng(x, "scopeComponentCount"), Some(components), x.toString)
          if componentScope then assertEquals(components, 1L)
          val exactDiameter = members.flatMap(s => Oracle.bfs(g, s).values).maxOption.getOrElse(0)
          R.str(x, "method") match
            case "EXACT_ALL_SOURCES" =>
              assert(members.size <= ExactMax)
              val s = Oracle.pathStats(g, members, 0.9)
              assertEquals(R.lng(x, "reachablePairs"), s.reachablePairs, w.label)
              assert(closeOpt(R.optDbl(x, "averageDistance"), s.average), x.toString)
              assert(closeOpt(R.optDbl(x, "effectiveDiameter"), s.effective), x.toString)
              assertEquals(R.optLng(x, "maxObservedDistance"), s.maxObserved.map(_.toLong))
              // a diameter exists only for one component (component scope, reachable pairs);
              // a window scope never has one, even when it happens to be connected
              val diameter =
                if componentScope && s.reachablePairs > 0 then s.maxObserved.map(_.toLong)
                else None
              assertEquals(R.optLng(x, "exactDiameter"), diameter, x.toString)
            case "SAMPLED_SOURCES" =>
              assert(members.size > ExactMax, x.toString)
              assertEquals(R.lng(x, "sampleSize"), math.min(Sample, members.size).toLong)
              assertEquals(R.optLng(x, "exactDiameter"), None)
              R.optLng(x, "maxObservedDistance").foreach(d => assert(d <= exactDiameter.toLong))
            case other => fail(s"unexpected method $other")
        }
      }
    }

    test(s"S7 $tag pair reconciliation equals the oracle classes") {
      val o = Oracle.reconcile(
        fixture.candidates,
        fixture.resolution,
        fixture.oracleWorks,
        RandomGraphs.Cap,
        fixture.hadoopCap,
        fixture.removedLines
      )
      val x = run.rows("pair_reconciliation").head
      val names = Vector(
        "candidatesTotal",
        "duplicateWorkLine",
        "unresolvedEndpoint",
        "sameResearcher",
        "cappedWork",
        "eligible",
        "matchedTriples",
        "onlyInCandidates",
        "onlyInCanonical",
        "unexplainedRepeatedCandidates",
        "danglingCandidates"
      )
      val want = Vector(
        o.total,
        o.duplicate,
        o.unresolved,
        o.same,
        o.capped,
        o.eligible,
        o.matched,
        o.onlyCandidates,
        o.onlyCanonical,
        o.repeated,
        o.dangling
      )
      assertEquals(names.map(R.lng(x, _)), want)
      assertEquals(R.bool(x, "distinctPairSetsEqual"), o.distinctPairSetsEqual)
      assertEquals(R.str(x, "status"), o.status)
      assertEquals(o.repeated, 0L, "every repeated candidate comes from a duplicate line")
      assertEquals(o.dangling, 0L, "every candidate names a canonical mention")
      assertEquals(run.counter("repeatedCandidatesWithoutDuplicateLine"), Vector(0L))
      assertEquals(run.summary("reconciliationStatus").str, o.status)
    }
  }
