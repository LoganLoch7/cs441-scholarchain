package scholarchain.spark.independent

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import Fixtures.{FResearcher, FWork, Fixture, Params, scId}

/** Plan A6: a SYNTHETIC planted-community graph, parameterised by (communities N, bridges M, seed).
  *
  *   - Community c (0 <= c < N) has 6 researchers `scId(6c+1) .. scId(6c+6)` and TWO works listing
  *     all six (so every internal pair has weight 2).
  *   - Bridge b (0 <= b < M) is one 2-author work joining community (2b mod N) with community (2b+1
  *     mod N); the member of each side is drawn by `java.util.Random(seed)`. Bridges have weight 1
  *     (or more if two bridges pick the same pair).
  *   - Every work is in 2020; one window "all known years" = 2020-2020; Spark cap 6 (no work is
  *     capped); Hadoop cap 10 (every work is expanded).
  *
  * The written inputs use exactly the Phase 4 + ER layout of [[Fixtures.write]] (core codecs:
  * work-v1, coauthor-pair-candidate-v1, canonical-researcher-v1, match-decision-v1,
  * run-manifest-v1), i.e. the input formats the APPROVED milestone code accepts; the c2 work did
  * not change them.
  *
  * The expected properties are computed by test-engineer's independent oracles ([[Oracle]],
  * [[ScaleOracle]]) from the generated works, never assumed from the planting.
  */
object ScaleFixture:
  final case class Spec(communities: Int, bridges: Int, seed: Long):
    require(communities >= 2, "at least two communities")
    require(bridges >= 0, "bridges >= 0")

  val CommunitySize = 6
  val WorksPerCommunity = 2
  val Year = 2020
  val A6: Spec = Spec(2000, 1000, 20261113L)
  val All: Oracle.Window = Oracle.Window("all known years", Year, Year)

  def researcher(community: Int, member: Int): String =
    scId(community * CommunitySize + member + 1)

  final case class Generated(spec: Spec, fixture: Fixture, bridgeEnds: Vector[(String, String)])

  def generate(spec: Spec): Generated =
    val rnd = java.util.Random(spec.seed)
    val n = spec.communities
    val internal = for
      c <- (0 until n).toVector
      k <- 1 to WorksPerCommunity
    yield FWork(
      f"dblp:conf/tea6/C$c%06dW$k",
      Some(Year),
      (0 until CommunitySize).toVector.map(j => Some(researcher(c, j)))
    )
    val ends = (0 until spec.bridges).toVector.map { b =>
      val left = researcher((2 * b) % n, rnd.nextInt(CommunitySize))
      val right = researcher((2 * b + 1) % n, rnd.nextInt(CommunitySize))
      (left, right)
    }
    val bridgeWorks = ends.zipWithIndex.map { case ((a, b), i) =>
      FWork(f"dblp:conf/tea6/B$i%06d", Some(Year), Vector(Some(a), Some(b)))
    }
    val researchers = (1 to n * CommunitySize).toVector.map(i => FResearcher(scId(i)))
    val fixture = Fixture(internal ++ bridgeWorks, researchers, hadoopCap = 10, runSeed = 66)
    Generated(spec, fixture, ends)

  /** Analysis parameters of an A6 run (no c2-only option, so the milestone accepts them too). */
  def params(communityCap: Int = 10): Params = Params(
    Vector(All),
    cap = CommunitySize,
    componentCap = 100,
    kcoreCap = 100,
    selfWeight = 1.0,
    communityCap = communityCap,
    lookback = 2,
    maxDepth = 2,
    sampleSize = 2,
    exactMax = 1
  )

  /** Everything the oracle predicts for one generated fixture and parameter set. */
  final case class Expected(
      graph: Oracle.OGraph,
      lpa: ScaleOracle.Lpa,
      planted: Map[String, String],
      components: Map[String, String],
      componentIterations: Oracle.Iteration[String],
      coreness: Map[String, Int],
      kcoreIterations: Oracle.Iteration[Int],
      recon: Oracle.Recon,
      violations: Vector[ScaleOracle.Violation],
      gateReasons: Vector[String]
  ):
    def edges: Int = graph.edgeCount
    def totalWeight: Long = graph.adj.values.map(_.values.sum).sum / 2

    def weightHistogram: Map[Long, Long] =
      val ws = for
        (a, ns) <- graph.adj.toVector
        (b, w) <- ns.toVector
        if a < b
      yield w
      ws.groupMapReduce(identity)(_ => 1L)(_ + _)

    def sizes(labels: Map[String, String]): Map[Int, Int] =
      labels.groupBy(_._2).values.map(_.size).groupMapReduce(identity)(_ => 1)(_ + _)

    def plantedRecovered: Boolean = lpa.labels == planted

  def expected(g: Generated, p: Params): Expected =
    val weights = mutable.HashMap[(String, String), Long]()
    g.fixture.works.foreach { w =>
      val ids = w.authors.flatten.distinct.sorted
      require(ids.size <= p.cap, "an A6 work is never capped")
      for
        i <- ids.indices
        j <- (i + 1) until ids.size
      do weights((ids(i), ids(j))) = weights.getOrElse((ids(i), ids(j)), 0L) + 1L
    }
    val nodes = g.fixture.researchers.map(_.id)
    val graph = Oracle.OGraph.of(nodes, weights.toVector.map { case ((a, b), w) => (a, b, w) })
    val lpa = ScaleOracle.lpaExact(graph, p.selfWeight, p.communityCap, p.lookback)
    val planted = (0 until g.spec.communities).toVector.flatMap { c =>
      (0 until CommunitySize).map(j => researcher(c, j) -> researcher(c, 0))
    }.toMap
    val componentIterations = Oracle.minLabelIterations(graph, p.componentCap)
    val kcoreIterations = Oracle.kcoreIterations(graph, p.kcoreCap)
    val recon = Oracle.reconcile(
      g.fixture.candidates,
      g.fixture.resolution,
      g.fixture.oracleWorks,
      p.cap,
      g.fixture.hadoopCap,
      g.fixture.removedLines
    )
    val window = Some(All.key)
    def windowed(cause: String, code: String, detail: String) =
      ScaleOracle.Violation(code, cause, window, None, None, 1L, detail)
    val violations = Vector(
      Option.when(lpa.status != "CONVERGED")(
        windowed(
          "communities.unconverged",
          "COMMUNITY_UNCONVERGED",
          Oracle.communityDetail(lpa.status, lpa.iterations, p.communityCap, p.lookback)
        )
      ),
      Option.when(!componentIterations.converged)(
        windowed("components.unconverged", "UNCONVERGED_OUTPUT", "")
      ),
      Option.when(!kcoreIterations.converged)(
        windowed("kcore.unconverged", "UNCONVERGED_OUTPUT", "")
      )
    ).flatten
    Expected(
      graph,
      lpa,
      planted,
      Oracle.components(graph),
      componentIterations,
      ScaleOracle.coreness(graph),
      kcoreIterations,
      recon,
      violations,
      Oracle.gateReasons(violations.map(v => v.code -> v.count), recon)
    )

  private def num(x: Long): ujson.Value = ujson.Num(x.toDouble)

  private def histogram[K](m: Map[K, Long])(using Ordering[K]): ujson.Obj =
    ujson.Obj.from(m.toVector.sortBy(_._1).map((k, v) => k.toString -> num(v)))

  private def counts[K](xs: Iterable[K]): Map[K, Long] = xs.groupMapReduce(identity)(_ => 1L)(_ + _)

  /** The oracle's expected properties as JSON (for the orchestrator's measurement records). */
  def toJson(g: Generated, p: Params, e: Expected, args: Vector[String]): ujson.Obj =
    val mismatches = e.lpa.mismatches.map(m => ujson.Arr.from(m.map(num)))
    ujson.Obj(
      "schemaVersion" -> ujson.Str("te-scale-fixture-expected-v1"),
      "note" -> ujson.Str(
        "computed by test-engineer's independent oracles from the generated inputs " +
          "(tests/spark Oracle, ScaleOracle); SYNTHETIC_FIXTURE data; no threshold is implied"
      ),
      "spec" -> ujson.Obj(
        "communities" -> num(g.spec.communities),
        "communitySize" -> num(CommunitySize),
        "worksPerCommunity" -> num(WorksPerCommunity),
        "bridges" -> num(g.spec.bridges),
        "seed" -> ujson.Str(g.spec.seed.toString)
      ),
      "inputs" -> ujson.Obj(
        "researchers" -> num(g.fixture.researchers.size),
        "works" -> num(g.fixture.works.size),
        "pairCandidates" -> num(g.fixture.candidates.size),
        "matchDecisions" -> num(0)
      ),
      "graph" -> ujson.Obj(
        "window" -> ujson.Str(All.key),
        "nodes" -> num(e.graph.nodes.size),
        "coauthoredWithEdges" -> num(e.edges),
        "totalJointPublicationCount" -> num(e.totalWeight),
        "weightHistogram" -> histogram(e.weightHistogram),
        "maxDegree" -> num(e.graph.nodes.map(e.graph.degree).max)
      ),
      "communities" -> ujson.Obj(
        "algorithm" -> ujson.Str("label-propagation-v1"),
        "selfWeight" -> ujson.Num(p.selfWeight),
        "iterationCap" -> num(p.communityCap),
        "cycleLookback" -> num(p.lookback),
        "status" -> ujson.Str(e.lpa.status),
        "iterations" -> num(e.lpa.iterations),
        "mismatchesPerIteration" -> ujson.Arr.from(mismatches),
        "count" -> num(e.lpa.labels.values.toSet.size),
        "sizeHistogram" -> histogram(counts(e.lpa.labels.groupBy(_._2).values.map(_.size))),
        "plantedPartitionRecovered" -> ujson.Bool(e.plantedRecovered)
      ),
      "components" -> ujson.Obj(
        "converged" -> ujson.Bool(e.componentIterations.converged),
        "iterations" -> num(e.componentIterations.iterations),
        "iterationCap" -> num(p.componentCap),
        "count" -> num(e.components.values.toSet.size),
        "sizeHistogram" -> histogram(counts(e.components.groupBy(_._2).values.map(_.size)))
      ),
      "kcore" -> ujson.Obj(
        "converged" -> ujson.Bool(e.kcoreIterations.converged),
        "iterations" -> num(e.kcoreIterations.iterations),
        "iterationCap" -> num(p.kcoreCap),
        "corenessHistogram" -> histogram(counts(e.coreness.values))
      ),
      "reconciliation" -> ujson.Obj(
        "status" -> ujson.Str(e.recon.status),
        "candidatesTotal" -> num(e.recon.total),
        "eligible" -> num(e.recon.eligible),
        "canonicalTriples" -> num(e.recon.canonical)
      ),
      "gate" -> ujson.Obj(
        "passed" -> ujson.Bool(e.gateReasons.isEmpty),
        "expectedExitCode" -> num(if e.gateReasons.isEmpty then 0 else 4),
        "reasons" -> ujson.Arr.from(e.gateReasons.map(ujson.Str(_)))
      ),
      "runCollaborationAnalysisArguments" -> ujson.Arr.from(args.map(ujson.Str(_)))
    )

/** Measurement input generator for the orchestrator (no Spark session is created):
  *
  * {{{
  * GenerateScaleFixture --out /ABSOLUTE/NEW/DIR [--communities N] [--bridges M] [--seed S]
  *                      [--community-iteration-cap C]
  * GenerateScaleFixture --out /ABSOLUTE/NEW/DIR --hub-degree D --hub-evidence E
  *                      [--hub-triangles T] [--community-iteration-cap C]
  *                      [--edge-evidence-representative-limit K]
  * }}}
  *
  * Plan A6 (default; `--hub-degree` and `--hub-evidence` absent or both 0): N = 2000, M = 1000,
  * seed 20261113, cap 10, exactly as before (same inputs, JSON and arguments). HUB mode (HA6; D >=
  * 2 and E >= 1, see [[HubFixture]]; T defaults to 4; `--communities`, `--bridges` and `--seed` do
  * not apply): the hub co-authors with D researchers and ONE affiliation edge has E evidence
  * records. It writes `<out>/inputs/{ingest,derive,er-researcher,er-work}` (the Phase 4 + ER layout
  * of [[Fixtures.write]]) and `<out>/expected-properties.json` (the independent oracle's
  * predictions), and prints the exact RunCollaborationAnalysis arguments with the placeholders
  * `<OUT>` (a new or empty output directory) and `<CHECKPOINT>` (a checkpoint directory) to
  * substitute. Unless `--edge-evidence-representative-limit` is given the arguments contain no
  * c2-only option, so the same inputs and arguments run on the approved milestone code and on c2 /
  * c3. `--out` must be absolute and must not exist or be empty; nothing is overwritten.
  */
object GenerateScaleFixture:
  private enum Plan:
    case A6(spec: ScaleFixture.Spec, cap: Int)
    case Hub(spec: HubFixture.Spec, cap: Int, representativeLimit: Option[Int])

  def main(args: Array[String]): Unit =
    parse(args.toVector) match
      case Left(e) =>
        System.err.println(s"error: $e")
        System.err.println(
          "usage: GenerateScaleFixture --out /ABSOLUTE/NEW/DIR [--communities N] [--bridges M] " +
            "[--seed S] [--community-iteration-cap C] | --out /ABSOLUTE/NEW/DIR --hub-degree D " +
            "--hub-evidence E [--hub-triangles T] [--community-iteration-cap C] " +
            "[--edge-evidence-representative-limit K]"
        )
        sys.exit(2)
      case Right((out, Plan.A6(spec, cap))) =>
        val generated = ScaleFixture.generate(spec)
        val params = ScaleFixture.params(cap)
        val layout = Fixtures.write(out.resolve("inputs"), generated.fixture)
        val runArgs = Fixtures.args(
          layout,
          Path.of("<OUT>"),
          Path.of("<CHECKPOINT>"),
          Fixtures.runId(6600L + Math.floorMod(spec.seed, 100L)),
          params,
          out.resolve("path-pairs-unused.txt")
        )
        val expected = ScaleFixture.expected(generated, params)
        val json = ScaleFixture.toJson(generated, params, expected, runArgs)
        finish(out, json, runArgs)
      case Right((out, Plan.Hub(spec, cap, k))) =>
        val generated = HubFixture.generate(spec)
        val params = HubFixture.params(cap, k)
        val layout = Fixtures.write(out.resolve("inputs"), generated.fixture)
        val runArgs = Fixtures.args(
          layout,
          Path.of("<OUT>"),
          Path.of("<CHECKPOINT>"),
          Fixtures.runId(HubFixture.RunNumber),
          params,
          out.resolve("path-pairs-unused.txt")
        )
        val expected = HubFixture.expected(generated, params)
        val json = HubFixture.toJson(generated, params, expected, runArgs)
        finish(out, json, runArgs)

  private def finish(out: Path, json: ujson.Obj, runArgs: Vector[String]): Unit =
    val file = out.resolve("expected-properties.json")
    Files.writeString(file, ujson.write(json, indent = 2) + "\n", UTF_8)
    println(s"inputs: ${out.resolve("inputs")}")
    println(s"expected properties: $file")
    println(
      "RunCollaborationAnalysis arguments (one per line; substitute <OUT>, <CHECKPOINT>):"
    )
    runArgs.foreach(println)

  private val A6Only = Set("--communities", "--bridges", "--seed")
  private val HubOnly = Set("--hub-triangles", "--edge-evidence-representative-limit")

  private def parse(args: Vector[String]): Either[String, (Path, Plan)] =
    val pairs = args.grouped(2).toVector
    if pairs.exists(_.size != 2) || pairs.exists(p => !p.head.startsWith("--")) then
      Left("options are --name value")
    else
      val o = pairs.map(p => p(0) -> p(1)).toMap
      val known =
        Set("--out", "--community-iteration-cap", "--hub-degree", "--hub-evidence") ++
          A6Only ++ HubOnly
      val unknown = o.keySet -- known
      def int(k: String, default: Int) = o.get(k).fold(Option(default))(_.toIntOption)
      (int("--hub-degree", 0), int("--hub-evidence", 0)) match
        case _ if unknown.nonEmpty => Left(s"unknown option ${unknown.mkString(", ")}")
        case (Some(0), Some(0))    =>
          val hubGiven = o.keySet.intersect(HubOnly)
          if hubGiven.nonEmpty then
            Left(s"${hubGiven.toVector.sorted.mkString(", ")} need --hub-degree and --hub-evidence")
          else parseA6(o)
        case (Some(d), Some(e)) => parseHub(o, d, e)
        case _                  => Left("--hub-degree and --hub-evidence must be integers")

  private def parseHub(
      o: Map[String, String],
      degree: Int,
      evidence: Int
  ): Either[String, (Path, Plan)] =
    def int(k: String, default: Int) = o.get(k).fold(Option(default))(_.toIntOption)
    val a6Given = o.keySet.intersect(A6Only)
    val k = o.get("--edge-evidence-representative-limit").map(_.toIntOption)
    (o.get("--out"), int("--hub-triangles", 4), int("--community-iteration-cap", 10)) match
      case _ if a6Given.nonEmpty =>
        Left(s"${a6Given.toVector.sorted.mkString(", ")} do not apply to the hub fixture")
      case (None, _, _)                  => Left("--out is required")
      case (Some(dir), Some(t), Some(c)) =>
        val out = Path.of(dir)
        if !out.isAbsolute then Left("--out must be an absolute path")
        else if Files.exists(out) && (!Files.isDirectory(out) || nonEmpty(out)) then
          Left(s"--out $out exists and is not an empty directory")
        else if degree < 2 || evidence < 1 || evidence > 9000000 then
          Left("--hub-degree >= 2 and 1 <= --hub-evidence <= 9000000 (or both 0 for plan A6)")
        else if t < 0 || 2 * t > degree then Left("0 <= 2 * --hub-triangles <= --hub-degree")
        else if c < 1 then Left("--community-iteration-cap >= 1")
        else if k.exists(v => !v.exists(x => x >= 1 && x <= 32)) then
          Left("--edge-evidence-representative-limit must be an integer within 1..32")
        else
          Files.createDirectories(out)
          Right((out, Plan.Hub(HubFixture.Spec(degree, evidence, t), c, k.flatten)))
      case _ => Left("--hub-triangles and --community-iteration-cap must be integers")

  /** Plan A6 options (unchanged rules and messages). */
  private def parseA6(o: Map[String, String]): Either[String, (Path, Plan)] =
    def int(k: String, default: Int) = o.get(k).fold(Option(default))(_.toIntOption)
    (o.get("--out"), int("--communities", 2000), int("--bridges", 1000)) match
      case (None, _, _)                  => Left("--out is required")
      case (Some(dir), Some(n), Some(m)) =>
        val out = Path.of(dir)
        val seed = o.get("--seed").fold(Option(ScaleFixture.A6.seed))(_.toLongOption)
        val cap = int("--community-iteration-cap", 10)
        if !out.isAbsolute then Left("--out must be an absolute path")
        else if Files.exists(out) && (!Files.isDirectory(out) || nonEmpty(out)) then
          Left(s"--out $out exists and is not an empty directory")
        else if n < 2 || m < 0 then Left("--communities >= 2 and --bridges >= 0")
        else
          (seed, cap) match
            case (Some(s), Some(c)) if c >= 1 =>
              Files.createDirectories(out)
              Right((out, Plan.A6(ScaleFixture.Spec(n, m, s), c)))
            case _ => Left("--seed must be a long and --community-iteration-cap >= 1")
      case _ => Left("--communities and --bridges must be integers")

  private def nonEmpty(dir: Path): Boolean =
    val s = Files.list(dir)
    try s.iterator().asScala.hasNext
    finally s.close()
