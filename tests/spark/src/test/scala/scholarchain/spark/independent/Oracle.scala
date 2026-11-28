package scholarchain.spark.independent

import scala.collection.mutable

/** Independent pure-Scala oracle of the WRITTEN Phase 6 specification (modules/spark/JOBS.md
  * sections 1, 2-3, 2b and 4-8; human rulings D1-D7).
  *
  * test-engineer wrote it from the specification text only. It shares no code with the Spark jobs,
  * with spark-engineer's module-local tests, or with core's reference implementations
  * (CollaborationReference, LabelPropagation, BridgeMeasure are deliberately NOT used). Every
  * algorithm is a small, direct, driver-side implementation:
  *   - metrics: per-work deduplication, then explicit sums over the window population (D1);
  *   - edges: resolved pairs of uncapped works only, A < B, weight = distinct works;
  *   - connected components: union-find (path compression), id = minimum member;
  *   - min-label iteration count: synchronous simulation of the documented update;
  *   - shortest paths: BFS; bounded path evidence with the documented min-parent tie rule;
  *   - exact path statistics: BFS from every source, nearest-rank effective diameter;
  *   - k-core: Batagelj-Zaversnik style peeling (exact coreness), and a separate synchronous
  *     h-index simulation for the iteration count / upper-bound behaviour;
  *   - communities: label-propagation-v1 as written (synchronous, neighbour weights + self weight,
  *     ties to the smallest label, fixed point / cycle over the previous L assignments / cap);
  *   - bridges: cross-community degree, distinct neighbouring communities, unweighted participation
  *     coefficient (no betweenness);
  *   - reconciliation: per-candidate classes with the precedence DUPLICATE_WORK_LINE >
  *     UNRESOLVED_ENDPOINT > SAME_RESEARCHER > CAPPED_WORK > ELIGIBLE; unexplained repeats and
  *     dangling candidates; status by the HA2 rule (derived here, not core's `statusFor`);
  *   - gate: the expected reasons from expected violations and reconciliation (HA2 format).
  */
object Oracle:
  final case class Mention(mentionId: String, researcher: Option[String])
  final case class Work(workId: String, year: Option[Int], mentions: Vector[Mention])

  final case class Window(label: String, start: Int, end: Int):
    def key: String = s"window:valid-year-inclusive-v1:$start-$end"
    def contains(year: Int): Boolean = year >= start && year <= end

  object Window:
    private val Prefix = "window:valid-year-inclusive-v1:"

    def parseKey(key: String): Window =
      require(key.startsWith(Prefix), s"unexpected window key $key")
      val years = key.stripPrefix(Prefix).split('-')
      require(years.length == 2, s"unexpected window key $key")
      Window(key, years(0).toInt, years(1).toInt)

  /** Per-work deduplication (D1): R(w) distinct resolved researchers, U(w) distinct unresolved
    * mentions.
    */
  final case class Team(
      workId: String,
      year: Option[Int],
      mentionCount: Int,
      resolvedMentions: Int,
      resolved: Vector[String],
      unresolved: Vector[String]
  ):
    def r: Int = resolved.size
    def u: Int = unresolved.size
    def observed: Int = r + u
    def duplicateResolved: Int = resolvedMentions - r

  def team(w: Work): Team =
    val res = w.mentions.flatMap(_.researcher)
    Team(
      w.workId,
      w.year,
      w.mentions.size,
      res.size,
      res.distinct.sorted,
      w.mentions.filter(_.researcher.isEmpty).map(_.mentionId).distinct.sorted
    )

  def pairs(n: Int): Long = if n < 2 then 0L else n.toLong * (n - 1) / 2

  final case class EdgeAgg(a: String, b: String, support: Vector[(String, Int)]):
    def weight: Long = support.size.toLong
    def firstYear: Int = support.map(_._2).min
    def lastYear: Int = support.map(_._2).max
    def representatives(k: Int): Vector[String] = support.map(_._1).sorted.take(k)

  final case class Metric(
      p: Long,
      t: Long,
      tRes: Long,
      tUnres: Long,
      m: Long,
      mRes: Long,
      maxWorks: Vector[String],
      capped: Long,
      cappedOcc: Long,
      c: Long,
      w: Long
  ):
    def a: Double = t.toDouble / p.toDouble
    def aRes: Double = tRes.toDouble / p.toDouble
    def maxCount: Long = maxWorks.size.toLong

  final case class WindowOutcome(
      window: Window,
      teams: Vector[Team],
      cap: Int,
      edges: Map[(String, String), EdgeAgg],
      metrics: Map[String, Metric]
  ):
    def capped: Vector[Team] = teams.filter(_.r > cap)
    def complete: Boolean = capped.isEmpty
    def completeness: String = if complete then "COMPLETE" else "INCOMPLETE_EXPANSION_CAP"
    def nodes: Vector[String] = metrics.keys.toVector.sorted
    def graph: OGraph = OGraph.of(nodes, edges.values.map(e => (e.a, e.b, e.weight)))
    def resolvedPairs: Long = teams.map(t => pairs(t.r)).sum
    def cappedPairs: Long = capped.map(t => pairs(t.r)).sum

  /** The window population and every D1 / D7 quantity of one window. `works` are canonical works
    * (one per workId).
    */
  def window(works: Vector[Work], w: Window, cap: Int): WindowOutcome =
    val teams = works.filter(_.year.exists(w.contains)).map(team).sortBy(_.workId)
    val support = mutable.Map[(String, String), Vector[(String, Int)]]()
    teams.filter(_.r <= cap).foreach { t =>
      val year = t.year.getOrElse(throw IllegalStateException("windowed work without year"))
      for
        i <- t.resolved.indices
        j <- (i + 1) until t.r
      do
        val key = (t.resolved(i), t.resolved(j))
        support(key) = support.getOrElse(key, Vector.empty) :+ (t.workId -> year)
    }
    val edges: Map[(String, String), EdgeAgg] =
      support.toMap.map((k, v) => k -> EdgeAgg(k._1, k._2, v.sortBy(_._1)))
    val researchers = teams.flatMap(_.resolved).distinct.sorted
    val metrics = researchers.map { r =>
      val mine = teams.filter(_.resolved.contains(r))
      val coObs = mine.map(t => t.workId -> (t.observed - 1).toLong)
      val m = coObs.map(_._2).max
      val incident = edges.values.filter(e => e.a == r || e.b == r).toVector
      val cappedTeams = mine.filter(_.r > cap)
      r -> Metric(
        p = mine.size.toLong,
        t = coObs.map(_._2).sum,
        tRes = mine.map(t => (t.r - 1).toLong).sum,
        tUnres = mine.map(_.u.toLong).sum,
        m = m,
        mRes = mine.map(t => (t.r - 1).toLong).max,
        maxWorks = coObs.filter(_._2 == m).map(_._1).sorted,
        capped = cappedTeams.size.toLong,
        cappedOcc = cappedTeams.map(t => (t.r - 1).toLong).sum,
        c = incident.size.toLong,
        w = incident.map(_.weight).sum
      )
    }.toMap
    WindowOutcome(w, teams, cap, edges, metrics)

  // ------------------------------------------------------------------ graphs

  final case class OGraph(nodes: Vector[String], adj: Map[String, Map[String, Long]]):
    def neighbours(v: String): Vector[String] = adj.getOrElse(v, Map.empty).keys.toVector.sorted
    def degree(v: String): Int = adj.getOrElse(v, Map.empty).size
    def edgeCount: Int = nodes.map(degree).sum / 2

  object OGraph:
    def of(nodes: Iterable[String], edges: Iterable[(String, String, Long)]): OGraph =
      val adj = mutable.Map[String, mutable.Map[String, Long]]()
      edges.foreach { (a, b, w) =>
        require(a != b, s"self loop at $a")
        adj.getOrElseUpdate(a, mutable.Map()).update(b, w)
        adj.getOrElseUpdate(b, mutable.Map()).update(a, w)
      }
      val all = (nodes.toVector ++ adj.keys.toVector).distinct.sorted
      OGraph(all, adj.toMap.map((k, v) => k -> v.toMap))

  /** Union-find connected components: node -> minimum member of its component. */
  def components(g: OGraph): Map[String, String] =
    val parent = mutable.Map[String, String]()
    g.nodes.foreach(v => parent(v) = v)
    def find(v: String): String =
      val p = parent(v)
      if p == v then v
      else
        val root = find(p)
        parent(v) = root
        root
    def union(a: String, b: String): Unit =
      val ra = find(a)
      val rb = find(b)
      if ra < rb then parent(rb) = ra
      else if rb < ra then parent(ra) = rb
    g.nodes.foreach(v => g.neighbours(v).foreach(u => union(v, u)))
    val groups = g.nodes.groupBy(find)
    groups.values.flatMap(ms => ms.map(_ -> ms.min)).toMap

  final case class Iteration[A](converged: Boolean, iterations: Int, values: Map[String, A])

  /** Synchronous min-label propagation as documented: converged at the first iteration with no
    * change; at the cap without that, unconverged with iterations = cap.
    */
  def minLabelIterations(g: OGraph, cap: Int): Iteration[String] =
    var label = g.nodes.map(v => v -> v).toMap
    var i = 0
    var done = false
    while !done && i < cap do
      i += 1
      val next = g.nodes.map(v => v -> (label(v) +: g.neighbours(v).map(label)).min).toMap
      if next == label then done = true
      label = next
    Iteration(done, if done then i else cap, label)

  def bfs(g: OGraph, s: String): Map[String, Int] =
    val dist = mutable.Map(s -> 0)
    var frontier = Vector(s)
    var d = 0
    while frontier.nonEmpty do
      d += 1
      val next = frontier.flatMap(g.neighbours).distinct.filterNot(dist.contains)
      next.foreach(u => dist(u) = d)
      frontier = next
    dist.toMap

  final case class PathResult(status: String, distance: Option[Int], path: Vector[String])

  /** Bounded BFS from s, at most maxDepth hops; a node reached at depth d takes the smallest node
    * of depth d-1 adjacent to it as its parent (documented tie rule); the path is read back from t.
    */
  def pathEvidence(
      g: OGraph,
      component: Map[String, String],
      componentsConverged: Boolean,
      s: String,
      t: String,
      maxDepth: Int
  ): PathResult =
    val dist = mutable.Map(s -> 0)
    val parent = mutable.Map[String, String]()
    var frontier = Vector(s)
    var d = 0
    while d < maxDepth && frontier.nonEmpty do
      d += 1
      val reached = for
        v <- frontier
        u <- g.neighbours(v)
        if !dist.contains(u)
      yield (u, v)
      val next = reached.groupBy(_._1).map((u, ps) => u -> ps.map(_._2).min)
      next.foreach { (u, p) =>
        dist(u) = d
        parent(u) = p
      }
      frontier = next.keys.toVector.sorted
    if dist.contains(t) then
      var cur = t
      var acc = List(t)
      while cur != s do
        cur = parent(cur)
        acc = cur :: acc
      PathResult("FOUND", Some(dist(t)), acc.toVector)
    else if componentsConverged && component(s) != component(t) then
      PathResult("DIFFERENT_COMPONENT", None, Vector.empty)
    else PathResult("NOT_WITHIN_BOUND", None, Vector.empty)

  final case class PathStats(
      reachablePairs: Long,
      average: Option[Double],
      effective: Option[Double],
      maxObserved: Option[Int]
  )

  /** Statistics over the ordered pairs (source, reachable node at distance >= 1). Effective
    * diameter: nearest rank, the smallest d whose cumulative share is >= q.
    */
  def pathStats(g: OGraph, sources: Iterable[String], q: Double): PathStats =
    val ds = sources.toVector.flatMap(s => bfs(g, s).values.filter(_ >= 1))
    if ds.isEmpty then PathStats(0L, None, None, None)
    else
      val total = ds.size
      val hist = ds.groupBy(identity).toVector.map((d, xs) => d -> xs.size.toLong).sortBy(_._1)
      val cumulative = hist.map(_._1).zip(hist.map(_._2).scanLeft(0L)(_ + _).tail)
      val eff = cumulative.collectFirst {
        case (d, c) if c.toDouble >= total.toDouble * q => d.toDouble
      }
      val average = ds.map(_.toLong).sum.toDouble / total.toDouble
      PathStats(total.toLong, Some(average), eff, Some(ds.max))

  /** Exact coreness by peeling: repeatedly remove a remaining node of residual degree <= k. */
  def coreness(g: OGraph): Map[String, Int] =
    val deg = mutable.Map.from(g.nodes.map(v => v -> g.degree(v)))
    val remaining = mutable.SortedSet.from(g.nodes)
    val core = mutable.Map[String, Int]()
    var k = 0
    while remaining.nonEmpty do
      remaining.find(v => deg(v) <= k) match
        case Some(v) =>
          remaining -= v
          core(v) = k
          g.neighbours(v).filter(remaining.contains).foreach(u => deg(u) = deg(u) - 1)
        case None => k += 1
    core.toMap

  def hIndex(values: Vector[Int]): Int =
    values.sorted(using Ordering.Int.reverse).zipWithIndex.count((v, i) => v >= i + 1)

  /** The documented synchronous h-index update (core_0 = degree; core := min(core, H(neighbour
    * cores))), for iteration counts and capped upper bounds. Its fixed point is checked against
    * [[coreness]] separately.
    */
  def kcoreIterations(g: OGraph, cap: Int): Iteration[Int] =
    var core = g.nodes.map(v => v -> g.degree(v)).toMap
    var i = 0
    var done = false
    while !done && i < cap do
      i += 1
      val next = g.nodes.map { v =>
        val ns = g.neighbours(v)
        v -> (if ns.isEmpty then core(v) else math.min(core(v), hIndex(ns.map(core))))
      }.toMap
      if next == core then done = true
      core = next
    Iteration(done, if done then i else cap, core)

  final case class Lpa(status: String, iterations: Int, labels: Map[String, String]):
    /** Communities as sets of members (independent of community IDs). */
    def communities: Set[Vector[String]] =
      labels.groupBy(_._2).values.map(_.keys.toVector.sorted).toSet

  /** label-propagation-v1 as written: initial label = own ID; synchronous update from the previous
    * assignment; score(l) = sum of incident edge weights to neighbours labelled l, plus selfWeight
    * for the node's own current label; maximum score, ties to the smallest label. Termination after
    * update i: no change -> CONVERGED; else the new assignment equals one of the previous
    * `lookback` assignments (the initial one included) -> CYCLE_DETECTED; else i == cap ->
    * CAP_REACHED. The last computed assignment is the result.
    */
  def labelPropagation(g: OGraph, selfWeight: Double, cap: Int, lookback: Int): Lpa =
    var cur = g.nodes.map(v => v -> v).toMap
    var history = Vector(cur)
    var i = 0
    var result: Option[Lpa] = None
    while result.isEmpty do
      i += 1
      val next = g.nodes.map(v => v -> bestLabel(g, cur, v, selfWeight)).toMap
      if next == cur then result = Some(Lpa("CONVERGED", i, next))
      else if history.takeRight(lookback).contains(next) then
        result = Some(Lpa("CYCLE_DETECTED", i, next))
      else if i == cap then result = Some(Lpa("CAP_REACHED", i, next))
      else
        history = (history :+ next).takeRight(lookback)
        cur = next
    result.getOrElse(throw IllegalStateException("unreachable"))

  private def bestLabel(
      g: OGraph,
      cur: Map[String, String],
      v: String,
      selfWeight: Double
  ): String =
    val sums = mutable.Map[String, Long]()
    g.adj.getOrElse(v, Map.empty).foreach { (u, w) =>
      sums(cur(u)) = sums.getOrElse(cur(u), 0L) + w
    }
    val own = cur(v)
    val scored = (sums.keySet.toSet + own).toVector.map { l =>
      l -> (sums.getOrElse(l, 0L).toDouble + (if l == own then selfWeight else 0.0))
    }
    val top = scored.map(_._2).max
    scored.filter(_._2 == top).map(_._1).min

  final case class Bridge(
      degree: Int,
      cross: Int,
      distinctCommunities: Int,
      participation: Option[Double]
  )

  /** The three bridge measures given an assignment node -> community (unweighted edge counts). */
  def bridges(g: OGraph, community: Map[String, String]): Map[String, Bridge] =
    g.nodes.map { v =>
      val ns = g.neighbours(v)
      val own = community(v)
      val perCommunity = ns.groupBy(community).toVector.map((c, xs) => c -> xs.size)
      val deg = ns.size
      val p = Option.when(deg > 0)(
        1.0 - perCommunity.map((_, k) => (k.toDouble / deg) * (k.toDouble / deg)).sum
      )
      v -> Bridge(
        deg,
        ns.count(u => community(u) != own),
        perCommunity.count((c, _) => c != own),
        p
      )
    }.toMap

  // ------------------------------------------------------------------ reconciliation

  final case class Recon(
      total: Long,
      duplicate: Long,
      unresolved: Long,
      same: Long,
      capped: Long,
      eligible: Long,
      eligibleDistinct: Long,
      canonical: Long,
      matched: Long,
      onlyCandidates: Long,
      onlyCanonical: Long,
      notExpanded: Long,
      repeated: Long,
      dangling: Long,
      danglingGroups: Long
  ):
    /** The separate fact "distinct eligible triples == canonical triples" (never the status). */
    def distinctPairSetsEqual: Boolean = onlyCandidates == 0L && onlyCanonical == 0L

    // HA2 rule, derived here from the written specification (core `statusFor` is NOT called):
    // RECONCILED iff no triple on one side only, no unexplained repeat and no dangling candidate.
    // Explained duplicates never count.
    def status: String =
      val clean = onlyCandidates == 0L && onlyCanonical == 0L && repeated == 0L && dangling == 0L
      if clean then "RECONCILED" else "UNEXPLAINED_DIFFERENCE"

  /** Hadoop pair candidates (workId, mentionA, mentionB), one per emitted line, against canonical
    * authorship over all canonical works (unknown years included).
    *
    * DUPLICATE_WORK_LINE needs evidence: an extra identical occurrence of a candidate is explained
    * only by a removed duplicate line of its work, at most one extra occurrence per removed line
    * (`removedLines`). Further repeats have no explanation: they are classified by their endpoints
    * like the first occurrence (so the classes still sum to the total) and counted in `repeated`
    * (an unexplained difference).
    */
  def reconcile(
      candidates: Vector[(String, String, String)],
      resolution: Map[String, Option[String]],
      works: Vector[Work],
      sparkCap: Int,
      hadoopCap: Int,
      removedLines: Map[String, Int]
  ): Recon =
    val teams = works.map(w => w.workId -> team(w)).toMap
    val groups = candidates.groupBy(identity).toVector.map((k, v) => k -> v.size.toLong)
    // (workId, a, b, explained duplicates, occurrences classified by endpoints, class)
    val classified = groups.map { (k, n) =>
      val (wid, ma, mb) = k
      val a = resolution.get(ma).flatten
      val b = resolution.get(mb).flatten
      val cls =
        if a.isEmpty || b.isEmpty then "UNRESOLVED_ENDPOINT"
        else if a == b then "SAME_RESEARCHER"
        else if teams.get(wid).exists(_.r > sparkCap) then "CAPPED_WORK"
        else "ELIGIBLE"
      val dup = math.min(n - 1L, removedLines.getOrElse(wid, 0).toLong)
      (wid, a, b, dup, n - dup, cls)
    }
    def count(cls: String): Long = classified.filter(_._6 == cls).map(_._5).sum
    val eligible = classified.collect { case (wid, Some(a), Some(b), _, _, "ELIGIBLE") =>
      (wid, Seq(a, b).min, Seq(a, b).max)
    }.toSet
    val canonicalTriples = works.flatMap { w =>
      val t = teams(w.workId)
      if w.mentions.size <= hadoopCap && t.r <= sparkCap then
        for
          i <- t.resolved.indices.toVector
          j <- ((i + 1) until t.r).toVector
        yield (w.workId, t.resolved(i), t.resolved(j))
      else Vector.empty
    }.toSet
    // A candidate is DANGLING when it names a mention that no canonical work (`works`) has; every
    // occurrence counts, explained duplicates included (`dangling`); `danglingGroups` counts the
    // distinct (workId, mentionA, mentionB) groups. A dangling endpoint has no researcher, so the
    // candidate is classified UNRESOLVED_ENDPOINT (or is an explained duplicate).
    val canonicalMentions = works.flatMap(_.mentions.map(_.mentionId)).toSet
    val danglingGroups = groups.filter { (k, _) =>
      !canonicalMentions.contains(k._2) || !canonicalMentions.contains(k._3)
    }
    Recon(
      total = candidates.size.toLong,
      duplicate = classified.map(_._4).sum,
      unresolved = count("UNRESOLVED_ENDPOINT"),
      same = count("SAME_RESEARCHER"),
      capped = count("CAPPED_WORK"),
      eligible = count("ELIGIBLE"),
      eligibleDistinct = eligible.size.toLong,
      canonical = canonicalTriples.size.toLong,
      matched = eligible.intersect(canonicalTriples).size.toLong,
      onlyCandidates = eligible.diff(canonicalTriples).size.toLong,
      onlyCanonical = canonicalTriples.diff(eligible).size.toLong,
      notExpanded = works.count(_.mentions.size > hadoopCap).toLong,
      repeated = classified.map(x => x._5 - 1L).sum,
      dangling = danglingGroups.map(_._2).sum,
      danglingGroups = danglingGroups.size.toLong
    )

  // ------------------------------------------------------------------ gate (HA2)

  // The exact explicit nonconvergence reason of a community window, as written in the HA2 contract
  // text (spelled out here; core's formatter is not called).
  def communityDetail(status: String, iterations: Int, cap: Int, lookback: Int): String =
    s"label-propagation-v1 $status after $iterations iterations (iterationCap $cap, " +
      s"cycleLookback $lookback); labels are diagnostics, not accepted communities"

  // Expected gate reasons from the expected integrity violation rows (code, count) and the
  // expected reconciliation (written gate rule): one reason per code with rows, ascending by code
  // name, `integrity violation <CODE>: <rows> rows, <occurrences> occurrences`; then, when the
  // status is not RECONCILED, the reconciliation reason with its four counts. No rejected rows
  // are expected in any fixture.
  def gateReasons(violations: Seq[(String, Long)], recon: Recon): Vector[String] =
    val perCode = violations.groupBy(_._1).toVector.sortBy(_._1).map { (code, rows) =>
      s"integrity violation $code: ${rows.size} rows, ${rows.map(_._2).sum} occurrences"
    }
    val reconReason = Option.when(recon.status != "RECONCILED")(
      s"pair reconciliation ${recon.status}: onlyInCandidates=${recon.onlyCandidates}, " +
        s"onlyInCanonical=${recon.onlyCanonical}, " +
        s"unexplainedRepeatedCandidates=${recon.repeated}, danglingCandidates=${recon.dangling}"
    )
    perCode ++ reconReason

  // ------------------------------------------------------------------ decision links

  /** One public match decision (ER output); endpoints are mention IDs, researcher IDs or other
    * source references.
    */
  final case class Decision(id: String, source: String, target: String, outcome: String)

  final case class Link(
      mentionId: String,
      researcherId: String,
      decisionId: String,
      decision: String,
      role: String,
      counterpart: String
  )

  private val MentionForm = """mention:dblp:\S+#[1-9][0-9]{0,5}""".r
  private val ScResearcherForm = """sc-researcher:v1:[0-9a-f]{64}""".r
  private val OrcidResearcherForm = """orcid:[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9X]""".r

  // A well-formed DBLP author-mention reference (for the separate counter of ACCEPTED links whose
  // counterpart is a mention the lookup could not map).
  def isMentionRef(ref: String): Boolean = MentionForm.matches(ref)

  /** A counterpart reference is malformed when it claims the mention or researcher namespace but
    * does not have that form (a failure; never a link and never "unresolved" evidence).
    */
  def malformed(ref: String): Boolean =
    if ref.startsWith("mention:") then !MentionForm.matches(ref)
    else if ref.startsWith("sc-researcher:") then !ScResearcherForm.matches(ref)
    else if ref.startsWith("orcid:") then !OrcidResearcherForm.matches(ref)
    else ref.isEmpty || ref.exists(_.isWhitespace) || !ref.contains(':')

  /** Decision links of resolved mentions (human authorization HA1), derived only from the shared
    * contracts: the decision endpoints, the canonical researchers' membership (`resolution`) and
    * the set of ISSUED researcher IDs of the run (`issued`).
    *
    * Lookup of a counterpart c: a mention listed by exactly one canonical researcher -> that
    * researcher; an issued researcher ID -> itself; any other well-formed reference (unresolved or
    * ambiguous mention, a well-formed but NOT issued researcher ID, source-author, orcid-record,
    * ...) -> not resolvable. The prefix alone never decides. For each endpoint that is a RESOLVED
    * mention m (researcher r):
    *   - ACCEPTED and c resolves to r -> JOINED;
    *   - ACCEPTED and c resolves to another researcher -> no link;
    *   - ACCEPTED and c is not resolvable -> ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE;
    *   - CONFLICT -> CONFLICTING (whatever c is);
    *   - REJECTED or UNRESOLVED -> no link; a malformed c -> no link (an integrity failure).
    */
  def decisionLinks(
      decisions: Vector[Decision],
      resolution: Map[String, Option[String]],
      issued: Set[String]
  ): Vector[Link] =
    def lookup(ref: String): Option[String] =
      if issued.contains(ref) then Some(ref) else resolution.get(ref).flatten
    def role(outcome: String, r: String, c: String): Option[String] =
      if malformed(c) then None
      else
        (outcome, lookup(c)) match
          case ("ACCEPTED", Some(other)) => Option.when(other == r)("JOINED")
          case ("ACCEPTED", None)        => Some("ACCEPTED_COUNTERPART_UNRESOLVED_IN_CORE")
          case ("CONFLICT", _)           => Some("CONFLICTING")
          case _                         => None
    for
      d <- decisions
      (m, c) <- Vector(d.source -> d.target, d.target -> d.source)
      r <- resolution.get(m).flatten.toVector
      kind <- role(d.outcome, r, c).toVector
    yield Link(m, r, d.id, d.outcome, kind, c)
