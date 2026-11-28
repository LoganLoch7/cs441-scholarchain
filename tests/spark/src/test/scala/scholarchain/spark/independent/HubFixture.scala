package scholarchain.spark.independent

import Fixtures.{FInstitution, FPerson, FResearcher, FWork, Fixture, Params, scId}

/** SYNTHETIC HUB fixture (human authorization HA6), parameterised by (degree D, evidence E,
  * triangles T). One window "all known years" = 2020-2020.
  *
  * (a) HIGH DEGREE: the hub `scId(1)` co-authors ONE 2-author work with each leaf `scId(2) ..
  * scId(D+1)` (a star of D edges), plus T 3-author works (hub, leaf(2k-1), leaf(2k)), so the hub
  * and the 2T triangle leaves form a 2-core and those hub edges have weight 2. Spark cap 3 (no work
  * is capped), Hadoop cap 10 (every work is expanded).
  *
  * (b) MANY EVIDENCE RECORDS ON ONE graph-edge-v2 EDGE: the hub's canonical-researcher-v1 line
  * carries E + 1 ORCID iDs; E ORCID person records (source-person-v1), one per hub iD 1..E, each
  * name an employment at ROR X (`03bqmcz70`), and one institution record has ROR X. Enrichment
  * therefore builds ONE AFFILIATED_WITH edge hub -> `institution:ror:03bqmcz70` supported by E
  * distinct evidence IDs `orcid-record:<iD>`. Person 1 names ROR X twice (one evidence ID, never
  * two); person 2 also has an undisambiguated employment (ignored). Further records:
  *   - leaf(1) holds 3 iDs whose persons name ROR X: a 3-evidence edge leaf(1) -> X;
  *   - the hub's extra iD E+4 names ROR Y (`05dxps055`, has an institution record) and ROR Z
  *     (`0abcdef23`, no institution record): a 1-evidence edge hub -> Y, and no edge to Z;
  *   - iD E+5 is held by no researcher and names ROR X: no evidence anywhere.
  *
  * Inputs use exactly the Phase 4 + ER layout and core codecs of [[Fixtures.write]] (work-v1,
  * coauthor-pair-candidate-v1, canonical-researcher-v1, match-decision-v1, source-person-v1,
  * institution-v1, run-manifest-v1), i.e. formats the APPROVED milestone code accepts.
  *
  * Every expected property is computed by test-engineer's independent oracles ([[Oracle]],
  * [[ScaleOracle]] and [[affiliation]] below, written from the specification text: the evidence of
  * an affiliation edge (researcher r, institution of ROR x) is the set of person references
  * `orcid-record:<iD>` of the person records whose iD is held by r and that name an employment at
  * x, when an institution record of x exists; the edge identity is the graph-edge-v2 tuple). No
  * Spark or core implementation under test is called.
  *
  * LPA by hand (self weight 1, ties to the smallest label, hub = smallest ID; T >= 1): update 1
  * gives every leaf the hub's label and the hub the smallest triangle-leaf label (weight 2); update
  * 2 gives every node the hub's original label; update 3 changes nothing: CONVERGED at 3. With
  * iteration cap 2 the run ends CAP_REACHED at 2 (mismatch_1 = 1, mismatch_2 = D). The suite
  * asserts these from the oracles (both formulations), never assumes them.
  */
object HubFixture:
  final case class Spec(degree: Int, evidence: Int, triangles: Int = 4):
    require(degree >= 2, "hub degree >= 2")
    require(evidence >= 1 && evidence <= 9000000, "1 <= hub evidence <= 9000000")
    require(triangles >= 0 && 2 * triangles <= degree, "0 <= 2 * triangles <= degree")

  /** D = 2000 co-authors, E = 3000 evidence records on the hub edge, T = 4 triangles. */
  val Default: Spec = Spec(2000, 3000)
  val Year = 2020
  val All: Oracle.Window = Oracle.Window("all known years", Year, Year)
  val Cap = 3
  val HadoopCap = 10
  val RunNumber = 6800L

  val RorX = "03bqmcz70"
  val RorY = "05dxps055"
  val RorZ = "0abcdef23"

  /** graph-edge-v2 identity components of an affiliation edge (JOBS.md, SPEC 5.1). */
  val EdgeType = "AFFILIATED_WITH"
  val Policy = "spark-enrichment-v1"

  val hub: String = scId(1)
  def leaf(i: Int): String = scId(i + 1)

  def hubOrcid(i: Int): String = Fixtures.orcid(i)
  def leafOrcid(spec: Spec, j: Int): String = Fixtures.orcid(spec.evidence + j)
  def hubExtraOrcid(spec: Spec): String = Fixtures.orcid(spec.evidence + 4)
  def unmatchedOrcid(spec: Spec): String = Fixtures.orcid(spec.evidence + 5)

  def institutionId(ror: String): String = s"institution:ror:$ror"
  def evidenceId(orcid: String): String = s"orcid-record:$orcid"
  def edgeId(from: String, to: String): String =
    ScaleOracle.edgeIdV2(EdgeType, from, to, Policy, None)

  final case class Generated(spec: Spec, fixture: Fixture)

  def generate(spec: Spec): Generated =
    val star = (1 to spec.degree).toVector.map { i =>
      FWork(f"dblp:conf/tehub/S$i%07d", Some(Year), Vector(Some(hub), Some(leaf(i))))
    }
    val triangles = (1 to spec.triangles).toVector.map { k =>
      FWork(
        f"dblp:conf/tehub/T$k%04d",
        Some(Year),
        Vector(Some(hub), Some(leaf(2 * k - 1)), Some(leaf(2 * k)))
      )
    }
    val researchers = (hub +: (1 to spec.degree).toVector.map(leaf)).map(FResearcher(_))
    val hubOrcids = (1 to spec.evidence).toVector.map(hubOrcid) :+ hubExtraOrcid(spec)
    val leafOrcids = (1 to 3).toVector.map(leafOrcid(spec, _))
    val hubPersons = (1 to spec.evidence).toVector.map { i =>
      val rors =
        if i == 1 then Vector(Some(RorX), Some(RorX))
        else if i == 2 then Vector(None, Some(RorX))
        else Vector(Some(RorX))
      FPerson(hubOrcid(i), rors)
    }
    val persons = hubPersons ++
      leafOrcids.map(o => FPerson(o, Vector(Some(RorX)))) ++
      Vector(
        FPerson(hubExtraOrcid(spec), Vector(Some(RorY), Some(RorZ))),
        FPerson(unmatchedOrcid(spec), Vector(Some(RorX)))
      )
    val institutions = Vector(
      FInstitution("I4210000001", "Synthetic Hub Institute X", RorX),
      FInstitution("I4210000002", "Synthetic Institute Y", RorY)
    )
    val fixture = Fixture(
      star ++ triangles,
      researchers,
      hadoopCap = HadoopCap,
      runSeed = 68,
      orcids = Map(hub -> hubOrcids, leaf(1) -> leafOrcids),
      persons = persons,
      institutions = institutions
    )
    Generated(spec, fixture)

  /** Analysis parameters of a hub run. Without `representativeLimit` the argument list carries no
    * c2-only option (the milestone's list); with it, `--edge-evidence-representative-limit K`.
    */
  def params(communityCap: Int = 10, representativeLimit: Option[Int] = None): Params = Params(
    Vector(All),
    cap = Cap,
    componentCap = 100,
    kcoreCap = 100,
    selfWeight = 1.0,
    communityCap = communityCap,
    lookback = 2,
    maxDepth = 2,
    sampleSize = 2,
    exactMax = 1,
    edgeEvidenceLimit = representativeLimit
  )

  /** Independent affiliation oracle: edge (researcher, institution) -> its distinct evidence IDs in
    * code-point order (see the object comment for the rule).
    */
  def affiliation(fx: Fixture): Map[(String, String), Vector[String]] =
    val nodes = fx.institutions.map(_.ror).toSet
    val written = fx.members.keySet.intersect(fx.researchers.map(_.id).toSet)
    val holders: Map[String, Vector[String]] = fx.orcids.toVector
      .filter((r, _) => written.contains(r))
      .flatMap((r, os) => os.map(_ -> r))
      .groupMap(_._1)(_._2)
    val triples = for
      p <- fx.persons
      ror <- p.rors.flatten.distinct
      if nodes.contains(ror)
      r <- holders.getOrElse(p.orcid, Vector.empty)
    yield (r, institutionId(ror)) -> evidenceId(p.orcid)
    triples
      .groupMap(_._1)(_._2)
      .map((k, ids) => k -> ids.distinct.sorted(using ScaleOracle.CodePointOrdering))

  /** Everything the oracles predict for one generated hub fixture and parameter set. */
  final case class Expected(
      outcome: Oracle.WindowOutcome,
      lpa: ScaleOracle.Lpa,
      components: Map[String, String],
      componentIterations: Oracle.Iteration[String],
      coreness: Map[String, Int],
      kcoreIterations: Oracle.Iteration[Int],
      recon: Oracle.Recon,
      affiliation: Map[(String, String), Vector[String]],
      institutions: Vector[String],
      violations: Vector[ScaleOracle.Violation],
      gateReasons: Vector[String]
  ):
    lazy val graph: Oracle.OGraph = outcome.graph
    def maxDegree: Int = graph.nodes.map(graph.degree).max
    def hubDegree: Int = graph.degree(hub)
    def hubWeightedDegree: Long = graph.adj.getOrElse(hub, Map.empty).values.sum
    def totalWeight: Long = graph.adj.values.map(_.values.sum).sum / 2
    def hubCommunity: Vector[String] =
      lpa.communities.find(_.contains(hub)).getOrElse(Vector.empty)
    def hubEdge: (String, String) = (hub, institutionId(RorX))
    def hubEvidence: Vector[String] = affiliation.getOrElse(hubEdge, Vector.empty)
    def sideTableRows: Int = affiliation.values.map(_.size).sum

    def weightHistogram: Map[Long, Long] =
      val ws = for
        (a, ns) <- graph.adj.toVector
        (b, w) <- ns.toVector
        if a < b
      yield w
      ws.groupMapReduce(identity)(_ => 1L)(_ + _)

  def expected(g: Generated, p: Params): Expected =
    val fx = g.fixture
    val outcome = Oracle.window(fx.oracleWorks, All, p.cap)
    val graph = outcome.graph
    val lpa = ScaleOracle.lpaExact(graph, p.selfWeight, p.communityCap, p.lookback)
    val componentIterations = Oracle.minLabelIterations(graph, p.componentCap)
    val kcoreIterations = Oracle.kcoreIterations(graph, p.kcoreCap)
    val recon = Oracle.reconcile(
      fx.candidates,
      fx.resolution,
      fx.oracleWorks,
      p.cap,
      fx.hadoopCap,
      fx.removedLines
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
    val institutions = fx.institutions.map(i => institutionId(i.ror)).distinct.sorted
    Expected(
      outcome,
      lpa,
      Oracle.components(graph),
      componentIterations,
      ScaleOracle.coreness(graph),
      kcoreIterations,
      recon,
      affiliation(fx),
      institutions,
      violations,
      Oracle.gateReasons(violations.map(v => v.code -> v.count), recon)
    )

  private def num(x: Long): ujson.Value = ujson.Num(x.toDouble)

  private def strs(xs: Seq[String]): ujson.Arr = ujson.Arr.from(xs.map(ujson.Str(_)))

  private def histogram[K](m: Map[K, Long])(using Ordering[K]): ujson.Obj =
    ujson.Obj.from(m.toVector.sortBy(_._1).map((k, v) => k.toString -> num(v)))

  private def counts[K](xs: Iterable[K]): Map[K, Long] = xs.groupMapReduce(identity)(_ => 1L)(_ + _)

  /** One graph-edge-v2 affiliation edge as the oracle predicts it (K = 8 and K = 32). */
  def edgeJson(from: String, to: String, ids: Vector[String]): ujson.Obj =
    ujson.Obj(
      "edgeType" -> ujson.Str(EdgeType),
      "fromId" -> ujson.Str(from),
      "toId" -> ujson.Str(to),
      "policyVersion" -> ujson.Str(Policy),
      "edgeId" -> ujson.Str(edgeId(from, to)),
      "evidenceCount" -> num(ids.size.toLong),
      "representativeEvidenceIdsK8" -> strs(ScaleOracle.representatives(ids, 8)),
      "representativeEvidenceIdsK32" -> strs(ScaleOracle.representatives(ids, 32)),
      "evidenceSetDigest" -> ujson.Str(ScaleOracle.evidenceSet(ids))
    )

  /** The oracle's expected properties as JSON (for the orchestrator's measurement records). */
  def toJson(g: Generated, p: Params, e: Expected, args: Vector[String]): ujson.Obj =
    val fx = g.fixture
    val graph = e.graph
    val (hubFrom, hubTo) = e.hubEdge
    val mismatches = e.lpa.mismatches.map(m => ujson.Arr.from(m.map(num)))
    ujson.Obj(
      "schemaVersion" -> ujson.Str("te-hub-fixture-expected-v1"),
      "note" -> ujson.Str(
        "computed by test-engineer's independent oracles from the generated inputs " +
          "(tests/spark Oracle, ScaleOracle, HubFixture.affiliation); SYNTHETIC_FIXTURE data; " +
          "no threshold is implied"
      ),
      "spec" -> ujson.Obj(
        "hubDegree" -> num(g.spec.degree.toLong),
        "hubEvidence" -> num(g.spec.evidence.toLong),
        "triangles" -> num(g.spec.triangles.toLong)
      ),
      "inputs" -> ujson.Obj(
        "researchers" -> num(fx.researchers.size.toLong),
        "works" -> num(fx.works.size.toLong),
        "pairCandidates" -> num(fx.candidates.size.toLong),
        "matchDecisions" -> num(0L),
        "personRecords" -> num(fx.persons.size.toLong),
        "institutionRecords" -> num(fx.institutions.size.toLong),
        "hubOrcids" -> num(fx.orcids.getOrElse(hub, Vector.empty).size.toLong)
      ),
      "graph" -> ujson.Obj(
        "window" -> ujson.Str(All.key),
        "nodes" -> num(graph.nodes.size.toLong),
        "coauthoredWithEdges" -> num(graph.edgeCount.toLong),
        "totalJointPublicationCount" -> num(e.totalWeight),
        "weightHistogram" -> histogram(e.weightHistogram),
        "maxDegree" -> num(e.maxDegree.toLong),
        "hub" -> ujson.Obj(
          "researcherId" -> ujson.Str(hub),
          "degree" -> num(e.hubDegree.toLong),
          "weightedDegree" -> num(e.hubWeightedDegree),
          "coreness" -> num(e.coreness(hub).toLong),
          "communityLabel" -> ujson.Str(e.lpa.labels(hub)),
          "communitySize" -> num(e.hubCommunity.size.toLong),
          "componentId" -> ujson.Str(e.components(hub)),
          "componentSize" -> num(e.components.values.count(_ == e.components(hub)).toLong)
        )
      ),
      "communities" -> ujson.Obj(
        "algorithm" -> ujson.Str("label-propagation-v1"),
        "selfWeight" -> ujson.Num(p.selfWeight),
        "iterationCap" -> num(p.communityCap.toLong),
        "cycleLookback" -> num(p.lookback.toLong),
        "status" -> ujson.Str(e.lpa.status),
        "iterations" -> num(e.lpa.iterations.toLong),
        "mismatchesPerIteration" -> ujson.Arr.from(mismatches),
        "count" -> num(e.lpa.labels.values.toSet.size.toLong),
        "sizeHistogram" -> histogram(counts(e.lpa.labels.groupBy(_._2).values.map(_.size)))
      ),
      "components" -> ujson.Obj(
        "converged" -> ujson.Bool(e.componentIterations.converged),
        "iterations" -> num(e.componentIterations.iterations.toLong),
        "iterationCap" -> num(p.componentCap.toLong),
        "count" -> num(e.components.values.toSet.size.toLong)
      ),
      "kcore" -> ujson.Obj(
        "converged" -> ujson.Bool(e.kcoreIterations.converged),
        "iterations" -> num(e.kcoreIterations.iterations.toLong),
        "iterationCap" -> num(p.kcoreCap.toLong),
        "corenessHistogram" -> histogram(counts(e.coreness.values))
      ),
      "affiliation" -> ujson.Obj(
        "edgeSchemaVersion" -> ujson.Str("graph-edge-v2"),
        "runRepresentativeLimit" -> num(p.edgeEvidenceLimit.getOrElse(8).toLong),
        "institutionNodes" -> strs(e.institutions),
        "edges" -> ujson.Arr.from(e.affiliation.toVector.sortBy(_._1).map { case ((f, t), ids) =>
          edgeJson(f, t, ids)
        }),
        "sideTableRows" -> num(e.sideTableRows.toLong),
        "hubEdge" -> edgeJson(hubFrom, hubTo, e.hubEvidence)
      ),
      "reconciliation" -> ujson.Obj(
        "status" -> ujson.Str(e.recon.status),
        "candidatesTotal" -> num(e.recon.total),
        "eligible" -> num(e.recon.eligible),
        "canonicalTriples" -> num(e.recon.canonical)
      ),
      "gate" -> ujson.Obj(
        "passed" -> ujson.Bool(e.gateReasons.isEmpty),
        "expectedExitCode" -> num(if e.gateReasons.isEmpty then 0L else 4L),
        "reasons" -> strs(e.gateReasons)
      ),
      "runCollaborationAnalysisArguments" -> strs(args)
    )
