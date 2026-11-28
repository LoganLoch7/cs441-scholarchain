package scholarchain.spark.independent

import java.math.MathContext
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import scala.jdk.CollectionConverters.*

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.{col, count, lit}
import org.apache.spark.sql.types.LongType

import scholarchain.core.json.Wire
import scholarchain.core.model.ConsumerHandoffManifest

/** Independent verification of the repair-01 outputs of a completed run, by test-engineer (written
  * from modules/spark/JOBS.md "Repair-01", jobs 4, 9s, 10 and 11, and the definitions at the top of
  * core `AnalyticsStructure.scala`; no Spark-module helper is called):
  *   - `component_window_summary` RECOMPUTED from the run's own `component_summary` (a histogram of
  *     component sizes per window, executor-side) and `component_membership` row counts; also the
  *     run-summary v3 window fields and the spark.components counters;
  *   - `window_partition_comparison` and `researcher_structure_change` RECOMPUTED from the run's
  *     own component and community memberships, `k_core` and `bridge_measure` rows: population,
  *     pair counts, peer counts, retention, Jaccard, largest-component flows, and the adjusted Rand
  *     index by the Hubert-Arabie EXPECTED-INDEX form (r - ab/T) / ((a + b)/2 - ab/T), which is NOT
  *     the closed form core uses; the comparability limitations the run must carry
  *     (INCOMPLETE_GRAPH, UNCONVERGED_INPUT) are derived from the run summary's statuses;
  *   - `semantic_summary` COMMUNITY_PROFILE / PATH_EXPLANATION rows against the community and
  *     path_evidence tables, and the spark.summaries counters;
  *   - consumer-handoff-manifest-v1 descriptors: decoded with the core codec, bound to the SHA-256
  *     of the export-manifest bytes computed here, membership = the export manifest's
  *     `intendedConsumers` (read here from the manifest JSON), every member's export facts
  *     verbatim, the fixed statuses, the run summary's `consumerHandoff`; a gate-failed run writes
  *     none;
  *   - `_manifest/path-pairs.txt` and `spark.pathPairsDigest` (digest by [[ScaleOracle.digest]]).
  *
  * Every check returns problems as text; tests assert none. Rows of the compared tables are
  * streamed partition by partition (fixture-sized tables only; never a whole graph-sized collect).
  * Nothing is written.
  */
object StructureEvidence:
  val ComponentWindowSummaryTable = "component_window_summary"
  val ResearcherStructureChangeTable = "researcher_structure_change"
  val WindowPartitionComparisonTable = "window_partition_comparison"

  val StructureTables: Vector[String] = Vector(
    ComponentWindowSummaryTable,
    ResearcherStructureChangeTable,
    WindowPartitionComparisonTable
  )

  /** The 1e-9 ratio tolerance of the contract: absolute up to |expected| = 1, relative above. */
  val Tolerance = 1e-9

  val Converged = "CONVERGED"
  val Complete = "COMPLETE"

  /** Consumer -> descriptor file name under `<out>/consumer-handoff/` (JOBS.md job 11 layout). */
  val HandoffFiles: Vector[(String, String)] = Vector(
    "NEPTUNE" -> "neptune.json",
    "DYNAMODB" -> "dynamodb.json",
    "S3_VECTORS" -> "s3-vectors.json",
    "S3_ANALYTICS" -> "s3-analytics.json"
  )

  /** Members of the three service descriptors as stated in JOBS.md (6 vertex + 4 edge tables, 5
    * per-researcher keyed tables, semantic_summary); S3_ANALYTICS lists every exported table.
    */
  val ServiceMemberCounts: Map[String, Int] =
    Map("NEPTUNE" -> 10, "DYNAMODB" -> 5, "S3_VECTORS" -> 1)

  // ---------------------------------------------------------------- reading

  def rowCount(run: RunOutput, table: String): Long =
    run.exportTable(table)("rowCount").num.toLong

  /** Every row of `df`, streamed partition by partition (at most ~500 rows per job). */
  def stream(df: DataFrame): Vector[Row] =
    val n = df.count()
    val parts = math.max(1L, (n + 499L) / 500L).toInt
    df.repartition(parts).toLocalIterator().asScala.toVector

  /** Rows of a small table as JSON (the row walker of [[ExportEvidence]]), each decoded by the
    * table's CORE codec ([[ExportEvidence.ComparisonEntries]]); rejected rows become problems.
    */
  def records(run: RunOutput, table: String): (Vector[ujson.Obj], Vector[String]) =
    if rowCount(run, table) == 0L then (Vector.empty, Vector.empty)
    else
      val line = ExportEvidence.ComparisonEntries(table).line
      val problems = Vector.newBuilder[String]
      val json = stream(run.table(table)).map { r =>
        val j = ExportEvidence.rowJson(r)
        line(j).left.foreach(e => problems += s"$table: row rejected by the core codec: $e")
        j
      }
      (json, problems.result())

  private def field(o: ujson.Value, k: String): Option[ujson.Value] =
    o.objOpt.flatMap(_.get(k)).filter(_ != ujson.Null)

  def optLong(o: ujson.Value, k: String): Option[Long] = field(o, k).map(_.num.toLong)
  def optDouble(o: ujson.Value, k: String): Option[Double] = field(o, k).map(_.num)
  def optBool(o: ujson.Value, k: String): Option[Boolean] = field(o, k).map(_.bool)
  def optObj(o: ujson.Value, k: String): Option[ujson.Value] = field(o, k)

  private def strArr(v: ujson.Value): Vector[String] = v.arr.toVector.map(_.str)

  def close(actual: Double, expected: Double): Boolean =
    !actual.isNaN && !actual.isInfinite &&
      math.abs(actual - expected) <= Tolerance * math.max(1.0, math.abs(expected))

  def closeOpt(actual: Option[Double], expected: Option[Double]): Boolean =
    (actual, expected) match
      case (Some(a), Some(e)) => close(a, e)
      case (None, None)       => true
      case _                  => false

  /** num / den as the nearest Double of the exact decimal quotient (den > 0). */
  def ratio(num: BigInt, den: BigInt): Double =
    (BigDecimal(num, MathContext.DECIMAL128) / BigDecimal(den, MathContext.DECIMAL128)).toDouble

  // ---------------------------------------------------------------- independent formulas

  def pairsOf(n: Long): Long = if n < 2 then 0L else n * (n - 1) / 2

  /** Pair counts of two partitions over the researchers N (a, b, retained r, |N|). */
  final case class PairCounts(a: Long, b: Long, r: Long, n: Long):
    def retention: Option[Double] = Option.when(a > 0)(ratio(r, a))

    def jaccard: Option[Double] =
      val union = BigInt(a) + b - r
      Option.when(union > 0)(ratio(r, union))

    /** Adjusted Rand index, Hubert-Arabie EXPECTED-INDEX form: (index - expected) / (max -
      * expected), index = r, expected = a b / T, max = (a + b) / 2, T = C(n, 2). Undefined when T =
      * 0 or max = expected (decided exactly: T (a + b) = 2 a b).
      */
    def adjustedRandIndex: Option[Double] =
      val t = BigInt(pairsOf(n))
      if t == 0 || t * (BigInt(a) + b) == BigInt(2) * a * b then None
      else
        val mc = MathContext.DECIMAL128
        val expected = BigDecimal(BigInt(a) * b, mc) / BigDecimal(t, mc)
        val max = (BigDecimal(a, mc) + BigDecimal(b, mc)) / 2
        Some(((BigDecimal(r, mc) - expected) / (max - expected)).toDouble)

  def pairCounts(e: Map[String, String], l: Map[String, String], both: Set[String]): PairCounts =
    def sumPairs(groups: Iterable[Set[String]]): Long =
      groups.map(g => pairsOf(g.size.toLong)).sum
    PairCounts(
      sumPairs(both.groupBy(e).values),
      sumPairs(both.groupBy(l).values),
      sumPairs(both.groupBy(x => (e(x), l(x))).values),
      both.size.toLong
    )

  /** Peer counts of x over N, self excluded: (earlier, later, retained). */
  def peers(
      e: Map[String, String],
      l: Map[String, String],
      both: Set[String],
      x: String
  ): (Long, Long, Long) =
    val inE = both.filter(y => e(y) == e(x))
    val inL = both.filter(y => l(y) == l(x))
    (inE.size.toLong - 1, inL.size.toLong - 1, inE.intersect(inL).size.toLong - 1)

  /** The blocks of maximal size (over ALL members of the window; ties included). */
  def largestBlocks(m: Map[String, String]): Set[String] =
    val sizes = m.values.groupBy(identity).view.mapValues(_.size).toMap
    if sizes.isEmpty then Set.empty
    else
      val max = sizes.values.max
      sizes.collect { case (b, s) if s == max => b }.toSet

  // ---------------------------------------------------------------- job 4: component_window_summary

  /** Per window: researchers (membership rows), component statuses and the size histogram. */
  final case class WindowComponents(
      researchers: Long,
      statuses: Set[String],
      sizes: Map[Long, Long]
  ):
    def converged: Boolean = statuses == Set(Converged)

    /** Sum of size x count over the histogram (must equal `researchers`). */
    def covered: Long = sizes.map((k, v) => k * v).sum

    /** (componentCount k, largest L, largest count t, singletons s, L / n) when CONVERGED. */
    def structure: Option[(Long, Long, Long, Long, Double)] =
      Option.when(converged && sizes.nonEmpty) {
        val largest = sizes.keys.max
        val fraction = ratio(largest, researchers)
        (sizes.values.sum, largest, sizes(largest), sizes.getOrElse(1L, 0L), fraction)
      }

  def windowComponents(run: RunOutput): Map[String, WindowComponents] =
    if rowCount(run, "component_membership") == 0L then Map.empty
    else
      val members = run
        .table("component_membership")
        .groupBy(col("windowKey"))
        .agg(count(lit(1)).as("n"))
        .collect()
        .toVector
        .map(r => r.getString(0) -> r.getLong(1))
      val hist: Vector[(String, String, Long, Long)] =
        if rowCount(run, "component_summary") == 0L then Vector.empty
        else
          run
            .table("component_summary")
            .groupBy(col("windowKey"), col("status"), col("size").cast(LongType).as("size"))
            .agg(count(lit(1)).as("n"))
            .collect()
            .toVector
            .map(r => (r.getString(0), r.getString(1), r.getLong(2), r.getLong(3)))
      members.map { (w, n) =>
        val mine = hist.filter(_._1 == w)
        w -> WindowComponents(n, mine.map(_._2).toSet, mine.groupMapReduce(_._3)(_._4)(_ + _))
      }.toMap

  /** Every problem of `component_window_summary`, of the run-summary v3 window fields and of the
    * spark.components counters, recomputed from component_summary and component_membership.
    */
  def componentWindowProblems(run: RunOutput): Vector[String] =
    val p = Vector.newBuilder[String]
    val t = ComponentWindowSummaryTable
    val (rows, rejected) = records(run, t)
    p ++= rejected
    val want = windowComponents(run)
    val byWindow = rows.groupBy(_("windowKey").str)
    byWindow.foreach((w, rs) => if rs.size != 1 then p += s"$t: ${rs.size} rows for window $w")
    if byWindow.keySet != want.keySet then
      p += s"$t: windows ${byWindow.keySet.toVector.sorted} != windows with researchers " +
        want.keySet.toVector.sorted.toString
    val completeness = run.completeness
    val summaryWindows =
      run.summary("windows").arr.toVector.map(w => w("windowKey").str -> w).toMap
    val counters = run.stageCounts.filter(_._1 == "spark.components")
    want.toVector.sortBy(_._1).foreach { (w, c) =>
      def bad(m: String) = p += s"$t $w: $m"
      val s = c.structure
      if s.nonEmpty && c.covered != c.researchers then
        bad(s"component sizes cover ${c.covered} researchers, membership has ${c.researchers}")
      val expected = Vector(
        "componentCount" -> s.map(_._1),
        "largestComponentSize" -> s.map(_._2),
        "largestComponentCount" -> s.map(_._3),
        "singletonResearcherCount" -> s.map(_._4)
      )
      val fraction = s.map(_._5)
      byWindow.get(w).flatMap(_.headOption).foreach { r =>
        if optLong(r, "researcherCount") != Some(c.researchers) then
          bad(s"researcherCount ${optLong(r, "researcherCount")} != ${c.researchers}")
        val status = r("componentStatus").str
        if c.converged != (status == Converged) then
          bad(s"componentStatus $status, component_summary statuses ${c.statuses}")
        expected.foreach { (k, v) =>
          if optLong(r, k) != v then bad(s"$k ${optLong(r, k)} != $v")
        }
        val gotFraction = optDouble(r, "largestComponentFraction")
        if !closeOpt(gotFraction, fraction) then
          bad(s"largestComponentFraction $gotFraction != $fraction")
        val gotCompleteness = r("graphCompleteness").str
        if !completeness.get(w).contains(gotCompleteness) then
          bad(s"graphCompleteness $gotCompleteness != run summary ${completeness.get(w)}")
      }
      // run summary v3: the same values per window (absent or null when not CONVERGED)
      summaryWindows.get(w) match
        case None     => p += s"run summary: no window $w"
        case Some(sw) =>
          def sbad(m: String) = p += s"run summary window $w: $m"
          if optLong(sw, "researcherCount") != Some(c.researchers) then
            sbad(s"researcherCount ${optLong(sw, "researcherCount")} != ${c.researchers}")
          expected.foreach { (k, v) =>
            if optLong(sw, k) != v then sbad(s"$k ${optLong(sw, k)} != $v")
          }
          val summaryFraction = optDouble(sw, "largestComponentFraction")
          if !closeOpt(summaryFraction, fraction) then
            sbad(s"largestComponentFraction $summaryFraction != $fraction")
      // stage counters (step spark.components, per CONVERGED window)
      s.foreach { (k, l, tt, single, _) =>
        Vector(
          "componentResearchers" -> c.researchers,
          "componentCount" -> k,
          "largestComponentSize" -> l,
          "largestComponentCount" -> tt,
          "singletonResearchers" -> single
        ).foreach { (name, v) =>
          val got = counters.filter(x => x._2 == name && x._3.contains(w)).map(_._4)
          if got != Vector(v) then p += s"stage_count spark.components/$name $w: $got != $v"
        }
      }
    }
    p.result()

  // ---------------------------------------------------------------- job 9s: structure change

  private def membership(
      run: RunOutput,
      table: String,
      block: String
  ): Map[String, Map[String, String]] =
    if rowCount(run, table) == 0L then Map.empty
    else
      stream(run.table(table).select("windowKey", "researcherId", block))
        .groupBy(_.getString(0))
        .map((w, rs) => w -> rs.map(r => r.getString(1) -> r.getString(2)).toMap)

  /** The run's own inputs of the two job-9s checks. */
  final case class StructureInputs(
      windows: Vector[Oracle.Window],
      components: Map[String, Map[String, String]],
      communities: Map[String, Map[String, String]],
      componentsConverged: Map[String, Boolean],
      communityStatus: Map[String, String],
      completeness: Map[String, String],
      kcore: Map[String, Map[String, (Option[String], Option[Long])]],
      bridges: Map[String, Map[String, (Option[Long], Option[Long], Option[Double])]],
      dataScope: String
  ):
    /** Every (earlier, later) pair of configured windows with earlier.start < later.start. */
    def pairs: Vector[(String, String)] =
      for
        e <- windows
        l <- windows
        if e.start < l.start
      yield (e.key, l.key)

    def comp(w: String): Map[String, String] = components.getOrElse(w, Map.empty)
    def comm(w: String): Map[String, String] = communities.getOrElse(w, Map.empty)
    def both(e: String, l: String): Set[String] = comp(e).keySet.intersect(comp(l).keySet)

    /** Limitations the run MUST carry for this pair (JOBS.md 9s; a subset of all limitations). */
    def requiredLimitations(e: String, l: String): Set[String] =
      val incomplete = Vector(e, l).exists(w => !completeness.get(w).contains(Complete))
      val unconverged = Vector(e, l).exists { w =>
        !componentsConverged.getOrElse(w, false) || !communityStatus.get(w).contains(Converged)
      }
      Set("INCOMPLETE_GRAPH").filter(_ => incomplete) ++
        Set("UNCONVERGED_INPUT").filter(_ => unconverged)

  def structureInputs(run: RunOutput): StructureInputs =
    val windows = run.summary("windows").arr.toVector.map { w =>
      Oracle.Window.parseKey(w("windowKey").str)
    }
    val kcore: Map[String, Map[String, (Option[String], Option[Long])]] =
      if rowCount(run, "k_core") == 0L then Map.empty
      else
        stream(run.table("k_core").select("windowKey", "researcherId", "status", "coreness"))
          .groupBy(_.getString(0))
          .map { (w, rs) =>
            w -> rs.map { r =>
              R.str(r, "researcherId") -> (R.optStr(r, "status"), R.optLng(r, "coreness"))
            }.toMap
          }
    val bridgeCols = Vector(
      "windowKey",
      "researcherId",
      "crossCommunityDegree",
      "distinctNeighbouringCommunities",
      "participationCoefficient"
    )
    val bridges: Map[String, Map[String, (Option[Long], Option[Long], Option[Double])]] =
      if rowCount(run, "bridge_measure") == 0L then Map.empty
      else
        stream(run.table("bridge_measure").select(bridgeCols.map(col)*))
          .groupBy(_.getString(0))
          .map { (w, rs) =>
            w -> rs.map { r =>
              R.str(r, "researcherId") -> (
                R.optLng(r, "crossCommunityDegree"),
                R.optLng(r, "distinctNeighbouringCommunities"),
                R.optDbl(r, "participationCoefficient")
              )
            }.toMap
          }
    StructureInputs(
      windows,
      membership(run, "component_membership", "componentId"),
      membership(run, "community_membership", "communityId"),
      windowComponents(run).map((w, c) => w -> c.converged),
      run.communityStatus,
      run.completeness,
      kcore,
      bridges,
      run.summary("dataScope").str
    )

  /** comparable / limitations / dataScope rules shared by both job-9s tables. */
  private def comparability(
      in: StructureInputs,
      e: String,
      l: String,
      r: ujson.Value,
      bad: String => Unit
  ): Boolean =
    val comparable = r("comparable").bool
    val limitations = strArr(r("limitations"))
    if comparable != limitations.isEmpty then
      bad(s"comparable $comparable with limitations $limitations")
    val required = in.requiredLimitations(e, l)
    required.diff(limitations.toSet).foreach(x => bad(s"missing limitation $x"))
    if comparable && required.nonEmpty then bad(s"comparable although $required apply")
    if r("dataScope").str != in.dataScope then bad(s"dataScope ${r("dataScope").str}")
    comparable

  private def checkPairOverlap(
      name: String,
      got: Option[ujson.Value],
      want: PairCounts,
      bad: String => Unit
  ): Unit =
    got match
      case None    => bad(s"$name missing on a comparable row")
      case Some(o) =>
        val counts = (optLong(o, "earlier"), optLong(o, "later"), optLong(o, "retained"))
        if counts != (Some(want.a), Some(want.b), Some(want.r)) then
          bad(s"$name counts $counts != (${want.a}, ${want.b}, ${want.r})")
        Vector(
          "retention" -> want.retention,
          "jaccard" -> want.jaccard,
          "adjustedRandIndex" -> want.adjustedRandIndex
        ).foreach { (k, v) =>
          if !closeOpt(optDouble(o, k), v) then bad(s"$name.$k ${optDouble(o, k)} != $v")
        }

  /** Every problem of `window_partition_comparison`, recomputed from the run's memberships. */
  def partitionComparisonProblems(run: RunOutput, in: StructureInputs): Vector[String] =
    val p = Vector.newBuilder[String]
    val t = WindowPartitionComparisonTable
    val (rows, rejected) = records(run, t)
    p ++= rejected
    val byPair = rows.groupBy(r => (r("earlierWindowKey").str, r("laterWindowKey").str))
    byPair.foreach((k, rs) => if rs.size != 1 then p += s"$t: ${rs.size} rows for $k")
    if byPair.keySet != in.pairs.toSet then
      p += s"$t: pairs ${byPair.keySet.toVector.sorted} != configured ${in.pairs.sorted}"
    in.pairs.foreach { (e, l) =>
      byPair.get((e, l)).flatMap(_.headOption).foreach { r =>
        def bad(m: String) = p += s"$t ($e, $l): $m"
        val both = in.both(e, l)
        val (ne, nl, nb) = (in.comp(e).size.toLong, in.comp(l).size.toLong, both.size.toLong)
        val population = Vector(
          "researchersEarlier",
          "researchersLater",
          "researchersInBoth",
          "researchersEntered",
          "researchersLeft"
        ).map(k => optLong(r, k))
        val wantPopulation = Vector(ne, nl, nb, nl - nb, ne - nb).map(Some(_))
        if population != wantPopulation then bad(s"population $population != $wantPopulation")
        val comparable = comparability(in, e, l, r, bad)
        if comparable then
          val (ce, cl) = (in.comp(e), in.comp(l))
          val componentCounts = pairCounts(ce, cl, both)
          checkPairOverlap("componentPairs", optObj(r, "componentPairs"), componentCounts, bad)
          val (me, ml) = (in.comm(e), in.comm(l))
          if !both.forall(x => me.contains(x) && ml.contains(x)) then
            bad("a researcher of N has no community_membership row")
          else
            val counts = pairCounts(me, ml, both)
            checkPairOverlap("communityPairs", optObj(r, "communityPairs"), counts, bad)
          val (le, ll) = (largestBlocks(ce), largestBlocks(cl))
          val inE = both.filter(x => le(ce(x)))
          val inL = both.filter(x => ll(cl(x)))
          val flows = Vector(inE.intersect(inL), inL.diff(inE), inE.diff(inL)).map(_.size.toLong)
          optObj(r, "largestComponent") match
            case None    => bad("largestComponent missing on a comparable row")
            case Some(f) =>
              val got = Vector("stayed", "entered", "exited").map(k => optLong(f, k))
              if got != flows.map(Some(_)) then bad(s"largestComponent $got != $flows")
        else
          Vector("largestComponent", "componentPairs", "communityPairs").foreach { k =>
            if optObj(r, k).nonEmpty then bad(s"$k present on a non-comparable row")
          }
      }
    }
    p.result()

  /** One CountChange / ValueChange object: sides as expected, delta present iff comparable and both
    * sides present (later - earlier).
    */
  private def checkChange(
      name: String,
      got: Option[ujson.Value],
      earlier: Option[Double],
      later: Option[Double],
      comparable: Boolean,
      bad: String => Unit
  ): Unit =
    val o = got.getOrElse(ujson.Obj())
    val (ge, gl, gd) = (optDouble(o, "earlier"), optDouble(o, "later"), optDouble(o, "delta"))
    if !closeOpt(ge, earlier) then bad(s"$name.earlier $ge != $earlier")
    if !closeOpt(gl, later) then bad(s"$name.later $gl != $later")
    val delta = for
      x <- earlier
      y <- later
      if comparable
    yield y - x
    if !closeOpt(gd, delta) then bad(s"$name.delta $gd != $delta")

  /** Every problem of `researcher_structure_change`, recomputed from the run's memberships, k_core
    * and bridge_measure rows.
    */
  def structureChangeProblems(run: RunOutput, in: StructureInputs): Vector[String] =
    val p = Vector.newBuilder[String]
    val t = ResearcherStructureChangeTable
    val (rows, rejected) = records(run, t)
    p ++= rejected
    val byPair = rows.groupBy(r => (r("earlierWindowKey").str, r("laterWindowKey").str))
    (byPair.keySet -- in.pairs.toSet).foreach(k => p += s"$t: rows for an unconfigured pair $k")
    in.pairs.foreach { (e, l) =>
      val rs = byPair.getOrElse((e, l), Vector.empty)
      val both = in.both(e, l)
      val ids = rs.map(_("researcherId").str)
      if ids.sorted != both.toVector.sorted then
        p += s"$t ($e, $l): researchers ${ids.sorted} != present in both ${both.toVector.sorted}"
      val (ce, cl) = (in.comp(e), in.comp(l))
      val (le, ll) = (largestBlocks(ce), largestBlocks(cl))
      rs.filter(r => both(r("researcherId").str)).foreach { r =>
        val x = r("researcherId").str
        def bad(m: String) = p += s"$t ($e, $l) $x: $m"
        val comparable = comparability(in, e, l, r, bad)
        def side(w: String, m: Map[String, String]): Option[Double] =
          Option.when(in.componentsConverged.getOrElse(w, false))(
            m.values.count(_ == m(x)).toDouble
          )
        val (se, sl) = (side(e, ce), side(l, cl))
        checkChange("componentSize", optObj(r, "componentSize"), se, sl, comparable, bad)
        val flagE = se.map(_ => le(ce(x)))
        val flagL = sl.map(_ => ll(cl(x)))
        if optBool(r, "inLargestComponentEarlier") != flagE then
          bad(s"inLargestComponentEarlier ${optBool(r, "inLargestComponentEarlier")} != $flagE")
        if optBool(r, "inLargestComponentLater") != flagL then
          bad(s"inLargestComponentLater ${optBool(r, "inLargestComponentLater")} != $flagL")
        def checkPeers(name: String, me: Map[String, String], ml: Map[String, String]): Unit =
          (optObj(r, name), comparable) match
            case (Some(_), false) => bad(s"$name present on a non-comparable row")
            case (None, true)     => bad(s"$name missing on a comparable row")
            case (None, false)    => ()
            case (Some(o), true)  =>
              if !both.forall(y => me.contains(y) && ml.contains(y)) then
                bad(s"$name: a researcher of N has no membership row")
              else
                val (pe, pl, pn) = peers(me, ml, both, x)
                val got = (optLong(o, "earlier"), optLong(o, "later"), optLong(o, "retained"))
                if got != (Some(pe), Some(pl), Some(pn)) then bad(s"$name $got != ($pe, $pl, $pn)")
                val union = BigInt(pe) + pl - pn
                Vector(
                  "retention" -> Option.when(pe > 0)(ratio(pn, pe)),
                  "jaccard" -> Option.when(union > 0)(ratio(pn, union))
                ).foreach { (k, v) =>
                  if !closeOpt(optDouble(o, k), v) then bad(s"$name.$k ${optDouble(o, k)} != $v")
                }
        checkPeers("componentPeers", ce, cl)
        checkPeers("communityPeers", in.comm(e), in.comm(l))
        // coreness: exact only where k-core CONVERGED
        def core(w: String): Option[Double] = in.kcore.getOrElse(w, Map.empty).get(x) match
          case Some((Some(Converged), c)) => c.map(_.toDouble)
          case _                          => None
        checkChange("coreness", optObj(r, "coreness"), core(e), core(l), comparable, bad)
        // bridge values: only where the communities are CONVERGED
        def bridge(w: String): Option[(Option[Long], Option[Long], Option[Double])] =
          if !in.communityStatus.get(w).contains(Converged) then None
          else in.bridges.getOrElse(w, Map.empty).get(x)
        val (be, bl) = (bridge(e), bridge(l))
        val crossE = be.flatMap(_._1).map(_.toDouble)
        val crossL = bl.flatMap(_._1).map(_.toDouble)
        val neighboursE = be.flatMap(_._2).map(_.toDouble)
        val neighboursL = bl.flatMap(_._2).map(_.toDouble)
        val (pcE, pcL) = (be.flatMap(_._3), bl.flatMap(_._3))
        val cross = optObj(r, "crossCommunityDegree")
        checkChange("crossCommunityDegree", cross, crossE, crossL, comparable, bad)
        val neighbours = optObj(r, "neighbouringCommunities")
        checkChange(
          "neighbouringCommunities",
          neighbours,
          neighboursE,
          neighboursL,
          comparable,
          bad
        )
        val pc = optObj(r, "participationCoefficient")
        checkChange("participationCoefficient", pc, pcE, pcL, comparable, bad)
      }
    }
    p.result()

  /** Both job-9s tables (one shared read of the inputs). */
  def temporalStructureProblems(run: RunOutput): Vector[String] =
    val in = structureInputs(run)
    partitionComparisonProblems(run, in) ++ structureChangeProblems(run, in)

  // ---------------------------------------------------------------- job 10: semantic summaries

  val DocumentTypes: Set[String] =
    Set("RESEARCHER_PROFILE", "WORK_SUMMARY", "COMMUNITY_PROFILE", "PATH_EXPLANATION")

  /** COMMUNITY_PROFILE: one per CONVERGED community of size >= 2 (subject = communityId);
    * PATH_EXPLANATION: one per path_evidence row (subject = pathId); no other document type; the
    * spark.summaries counters and spark.export rowsSemanticSummary agree with the rows.
    */
  def summaryProblems(run: RunOutput): Vector[String] =
    val p = Vector.newBuilder[String]
    val rows =
      if rowCount(run, "semantic_summary") == 0L then Vector.empty
      else stream(run.table("semantic_summary").select("documentType", "subjectId"))
    val docs = rows.map(r => R.str(r, "documentType") -> R.str(r, "subjectId"))
    docs.map(_._1).distinct.filterNot(DocumentTypes).foreach { d =>
      p += s"semantic_summary: unexpected document type $d"
    }
    val communities =
      if rowCount(run, "community") == 0L then Vector.empty
      else
        stream(run.table("community").select("communityId", "status", "size"))
          .filter(r => R.str(r, "status") == Converged && R.lng(r, "size") >= 2L)
          .map(R.str(_, "communityId"))
    val profiles = docs.collect { case ("COMMUNITY_PROFILE", s) => s }
    if profiles.sorted != communities.sorted then
      p += s"COMMUNITY_PROFILE subjects ${profiles.sorted} != CONVERGED communities of " +
        s"size >= 2 ${communities.sorted}"
    val paths =
      if rowCount(run, "path_evidence") == 0L then Vector.empty
      else stream(run.table("path_evidence").select("pathId")).map(R.str(_, "pathId"))
    val explanations = docs.collect { case ("PATH_EXPLANATION", s) => s }
    if explanations.sorted != paths.sorted then
      p += s"PATH_EXPLANATION subjects ${explanations.sorted} != path_evidence ${paths.sorted}"
    Vector(
      "communityProfileSummaries" -> profiles.size.toLong,
      "pathExplanationSummaries" -> explanations.size.toLong,
      "topicSummaries" -> 0L,
      "rowsSemanticSummary" -> rowCount(run, "semantic_summary")
    ).foreach { (name, v) =>
      val got = run.counter(name)
      if got != Vector(v) then p += s"stage_count $name: $got != $v"
    }
    p.result()

  // ---------------------------------------------------------------- job 11: consumer handoff

  private val ForbiddenWords =
    ("(?i)(?<![a-z0-9])(?:(?:load[-_ ]?)?(?:ready|loadable|importable)(?![a-z0-9])" +
      "|validated[-_ ]?for)").r

  private val ExportFacts = Vector(
    "schemaVersion",
    "outputKind",
    "format",
    "partitions",
    "fileCount",
    "fileSetDigest",
    "rowCount",
    "logicalContentDigestVersion",
    "logicalContentDigest",
    "columns",
    "keyColumns"
  )

  /** Every problem of the four consumer-handoff descriptors of a GATE-PASSED run. */
  def handoffProblems(run: RunOutput): Vector[String] =
    val p = Vector.newBuilder[String]
    val dir = run.out.resolve("consumer-handoff")
    val manifestBytes = Files.readAllBytes(run.out.resolve("export-manifest.json"))
    val sha = ScaleOracle.sha256Hex(manifestBytes)
    val manifest = ujson.read(String(manifestBytes, UTF_8))
    val exportTables = manifest("tables").arr.toVector
    val exportNames = exportTables.map(_("tableName").str)
    def consumersOf(t: ujson.Value): Vector[String] =
      t("intendedConsumers").arr.toVector.map(_("consumer").str)
    if !Files.isDirectory(dir) then p += s"$dir: no consumer-handoff directory"
    else
      val listing = Files.list(dir)
      val present =
        try listing.iterator().asScala.map(_.getFileName.toString).toVector.sorted
        finally listing.close()
      if present != HandoffFiles.map(_._2).sorted then p += s"consumer-handoff files $present"
    val fileShas = HandoffFiles.flatMap { (consumer, file) =>
      val f = dir.resolve(file)
      if !Files.isRegularFile(f) then
        p += s"$file missing"
        None
      else
        val bytes = Files.readAllBytes(f)
        val text = String(bytes, UTF_8)
        def bad(m: String) = p += s"$file: $m"
        if text.stripSuffix("\n").contains('\n') then bad("more than one line")
        Wire.decode[ConsumerHandoffManifest](text.stripSuffix("\n")).left.foreach { fs =>
          bad(s"rejected by the core codec: ${fs.mkString("; ")}")
        }
        val m = ujson.read(text)
        if m("consumer").str != consumer then bad(s"consumer ${m("consumer").str}")
        val s = m("sourceExport")
        if s("exportManifestSha256").str != sha then
          bad("exportManifestSha256 is not the SHA-256 of the export-manifest bytes")
        if s("exportManifestPath").str != "export-manifest.json" then bad("exportManifestPath")
        if s("exportManifestSchemaVersion").str != "export-manifest-v2" then bad("schema version")
        if s("runId").str != run.runId then bad("sourceExport.runId")
        if s("runRoot").str != s"run_id=${run.runId}/" then bad("sourceExport.runRoot")
        Vector("checksumFiles", "checksumEntryCount", "windows", "scratchCandidate", "dataScope")
          .foreach { k =>
            if s(k) != manifest(k) then bad(s"sourceExport.$k differs from the export manifest")
          }
        val st = m("status")
        Vector(
          "handoffStatus" -> "DESCRIBED",
          "loadStatus" -> "NOT_LOADED",
          "consumerFormatStatus" -> "NOT_CONVERTED",
          "verificationStatus" -> "UNVERIFIED"
        ).foreach((k, v) => if st(k).str != v then bad(s"status.$k ${st(k).str}"))
        if field(st, "verificationRef").nonEmpty then bad("status.verificationRef present")
        val members = exportTables.filter(t => consumersOf(t).contains(consumer))
        val memberNames = members.map(_("tableName").str)
        val names = m("tables").arr.toVector.map(_("tableName").str)
        if names != memberNames then
          bad(s"members $names != export tables tagged $consumer $memberNames")
        val wantCount = ServiceMemberCounts.getOrElse(consumer, exportNames.size)
        if names.size != wantCount then bad(s"${names.size} members, expected $wantCount")
        m("tables").arr.toVector.foreach { ht =>
          val name = ht("tableName").str
          exportTables.find(_("tableName").str == name).foreach { et =>
            ExportFacts.foreach { k =>
              if ht(k) != et(k) then bad(s"$name.$k differs from the export manifest")
            }
            if field(ht, "emptyReason") != field(et, "emptyReason") then bad(s"$name.emptyReason")
            if ht("tableRoot").str != s"$name/" then bad(s"$name.tableRoot")
            val entry = et("intendedConsumers").arr.find(_("consumer").str == consumer)
            if !entry.contains(ht("intendedConsumer")) then bad(s"$name.intendedConsumer")
          }
        }
        val prov = m("provenance")
        if !prov("inputRunIds").arr.map(_.str).contains(run.runId) then
          bad("provenance.inputRunIds lack the export run ID")
        if prov("runId").str == run.runId then bad("the describing run ID is the export run ID")
        if prov("step").str != "spark.consumer-handoff" then bad(s"step ${prov("step").str}")
        ExportEvidence.strings(m).flatMap(x => ForbiddenWords.findFirstIn(x)).distinct.foreach {
          w => bad(s"load-readiness word '$w'")
        }
        Some(s"consumer-handoff/$file" -> ScaleOracle.sha256Hex(bytes))
    }
    // the structure tables are S3_ANALYTICS only (JOBS.md jobs 4 and 9s)
    exportTables.filter(t => StructureTables.contains(t("tableName").str)).foreach { t =>
      if consumersOf(t) != Vector("S3_ANALYTICS") then
        p += s"${t("tableName").str}: intendedConsumers ${consumersOf(t)}"
    }
    // run summary v3: consumerHandoff with the manifest SHA-256, every path and file SHA-256
    run.summary.obj.get("consumerHandoff") match
      case None    => p += "run summary: no consumerHandoff"
      case Some(h) =>
        if field(h, "exportManifestSha256").flatMap(_.strOpt) != Some(sha) then
          p += "run summary consumerHandoff.exportManifestSha256"
        if field(h, "status").flatMap(_.strOpt).exists(_.startsWith("NOT_WRITTEN")) then
          p += s"run summary consumerHandoff.status ${h("status")}"
        val texts = ExportEvidence.strings(h).toSet
        fileShas.foreach { (path, fileSha) =>
          if !texts.contains(path) then p += s"run summary consumerHandoff: no $path"
          if !texts.contains(fileSha) then p += s"run summary consumerHandoff: no SHA-256 of $path"
        }
    p.result()

  /** A gate-failed run writes no descriptor, and says so in the run summary. */
  def noHandoffProblems(run: RunOutput): Vector[String] =
    val p = Vector.newBuilder[String]
    if Files.exists(run.out.resolve("consumer-handoff")) then
      p += "a consumer-handoff directory exists for a gate-failed run"
    run.summary.obj.get("consumerHandoff").flatMap(field(_, "status")).flatMap(_.strOpt) match
      case Some(s) if s.startsWith("NOT_WRITTEN") => ()
      case other => p += s"run summary consumerHandoff.status $other (expected NOT_WRITTEN...)"
    p.result()

  // ---------------------------------------------------------------- minor 6: path pairs

  /** `_manifest/path-pairs.txt` holds exactly the configured pairs ("source target", file order),
    * `spark.pathPairsDigest` = digest("path-pairs", s1, t1, ...) and `spark.pathPairs` = the count.
    */
  def pathPairsProblems(run: RunOutput, pairs: Vector[(String, String)]): Vector[String] =
    val p = Vector.newBuilder[String]
    val f = run.out.resolve("_manifest").resolve("path-pairs.txt")
    if !Files.isRegularFile(f) then p += s"$f missing"
    else
      val lines = Files.readString(f, UTF_8).linesIterator.filter(_.nonEmpty).toVector
      val want = pairs.map((s, t) => s"$s $t")
      if lines != want then p += s"path-pairs.txt $lines != $want"
    val params = run.runManifest("parameters").obj
    val digest = ScaleOracle.digest("path-pairs", pairs.flatMap((s, t) => Vector(s, t))*)
    val gotDigest = params.get("spark.pathPairsDigest").flatMap(_.strOpt)
    if !gotDigest.contains(digest) then p += s"spark.pathPairsDigest $gotDigest != $digest"
    val gotCount = params.get("spark.pathPairs").flatMap(_.strOpt)
    if !gotCount.contains(pairs.size.toString) then p += s"spark.pathPairs $gotCount"
    p.result()
