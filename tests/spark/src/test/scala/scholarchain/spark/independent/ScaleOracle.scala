package scholarchain.spark.independent

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.HexFormat

import scala.collection.mutable

/** test-engineer's independent oracle of the SPEC-P6-SCALE-V2 constructions (core
  * `modules/core/SPEC-P6-SCALE-V2.md`, sections 0-5), written from the specification TEXT only.
  *
  * Nothing here calls the core or Spark implementations under test (`BucketedMultisetDigest`,
  * `LogicalContentDigestV2`, `FileSetSha256`, `GraphEdgeIdV2`, `GraphEdgeV2`, `LabelPropagation`,
  * `IntegrityViolationV2.aggregate`, `DistributedDigest`, ...). SHA-256 comes from
  * `java.security.MessageDigest`; every construction is a small driver-side implementation:
  *   - `digest(domain, f1, ..., fn)` = lowercase hex SHA-256 of UTF-8(domain NUL f1 NUL ... fn);
  *   - the bucketed multiset digest (BMD, section 0): aggregate identical element hashes, bucket =
  *     first three hex digits (B = 4096), per bucket digest(<table>-bucket, B, b, h1, m1, ..., k,
  *     M), final digest(<table>, B, b1, d1, ..., D, N); empty = digest(<table>, B, "0", "0");
  *   - logical-content-v2 (section 1), file-set-sha256-v1 (4.2), graph-edge-evidence-set-v1 (5.3)
  *     and the graph-edge-v2 identity (5.1) as BMD profiles / formulas;
  *   - the run-independent line (1.1: the canonical wire line with `provenance.runId` removed;
  *     rejected when the run ID or its UUID occurs elsewhere);
  *   - label propagation in the EXACT mismatch formulation of section 2 (bounded history of L
  *     assignments, `mismatch_k` counts, precedence CONVERGED > CYCLE_DETECTED > CAP_REACHED),
  *     independent of [[Oracle.labelPropagation]] (the history formulation), and cross-checked
  *     against it in [[ScaleOracleSuite]];
  *   - graph-integrity-violation-v2 (section 3): the cause registry as tabulated, the uniqueness
  *     key and the aggregation rule (sum, code-point-smallest detail).
  *
  * The oracle is validated against the pinned golden vectors of the specification (computed there
  * by an independent Python reference) in [[ScaleOracleSuite]].
  */
object ScaleOracle:
  val B: Int = 4096

  def sha256Hex(bytes: Array[Byte]): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

  /** SHA-256 of UTF-8(domain NUL f1 NUL ... NUL fn), lowercase hex. */
  def digest(domain: String, fields: String*): String =
    val all = domain +: fields
    all.foreach(f => require(!f.contains('\u0000'), s"a digest field contains NUL: $f"))
    sha256Hex(all.mkString("\u0000").getBytes(UTF_8))

  /** Code-point order of two strings (not UTF-16 unit order). */
  def cpCompare(a: String, b: String): Int =
    java.util.Arrays.compare(a.codePoints().toArray, b.codePoints().toArray)

  val CodePointOrdering: Ordering[String] = Ordering.fromLessThan((a, b) => cpCompare(a, b) < 0)

  def isHex64(s: String): Boolean =
    s.length == 64 && s.forall(c => (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))

  def bucketOf(h: String): Int = Integer.parseInt(h.substring(0, 3), 16)

  /** The BMD of a multiset given as element hash -> multiplicity (section 0, steps 2-4). */
  def bucketedCounts(tableDomain: String, counts: Map[String, Long]): String =
    counts.foreach { (h, m) =>
      require(isHex64(h), s"element hash $h is not hex64")
      require(m >= 1, s"multiplicity $m < 1")
    }
    val byBucket = counts.toVector.groupBy((h, _) => bucketOf(h))
    val fields = Vector.newBuilder[String]
    fields += B.toString
    var distinct = 0L
    var elements = 0L
    byBucket.keys.toVector.sorted.foreach { b =>
      val hs = byBucket(b).sortBy(_._1)(using CodePointOrdering)
      val mb = hs.map(_._2).sum
      val bucketFields = Vector(B.toString, b.toString) ++
        hs.flatMap((h, m) => Vector(h, m.toString)) ++
        Vector(hs.size.toString, mb.toString)
      fields += b.toString
      fields += digest(tableDomain + "-bucket", bucketFields*)
      distinct += hs.size
      elements += mb
    }
    fields += distinct.toString
    fields += elements.toString
    digest(tableDomain, fields.result()*)

  /** The BMD of a multiset of element hashes (duplicates are aggregated first, step 1). */
  def bucketed(tableDomain: String, hashes: Iterable[String]): String =
    bucketedCounts(tableDomain, hashes.groupMapReduce(identity)(_ => 1L)(_ + _))

  // ---------------------------------------------------------------- logical-content-v2 (1)

  val LogicalContentV2 = "logical-content-v2"

  def lineHash(line: String): String = digest("logical-content-v2-line", line)

  def logicalContentV2(lines: Iterable[String]): String =
    "sha256:" + bucketed(LogicalContentV2, lines.map(lineHash))

  def logicalContentV2FromHashCounts(counts: Map[String, Long]): String =
    "sha256:" + bucketedCounts(LogicalContentV2, counts)

  /** logical-content-v1 as frozen (only to pin that v1 and v2 differ; never compared). */
  def logicalContentV1(lines: Seq[String]): String =
    val sorted = lines.sorted(using CodePointOrdering)
    "sha256:" + digest("logical-content-v1", (sorted :+ lines.size.toString)*)

  /** The run-independent line of a canonical wire line (1.1): `provenance.runId` removed; Left when
    * the row has no object provenance with a string runId, or embeds the run ID (or its UUID)
    * anywhere else.
    */
  def runIndependentLine(wireLine: String): Either[String, String] =
    ujson.read(wireLine) match
      case obj: ujson.Obj =>
        obj.value.get("provenance") match
          case Some(p: ujson.Obj) =>
            p.value.remove("runId") match
              case Some(ujson.Str(run)) =>
                val rest = ujson.write(obj)
                val uuid = run.stripPrefix("run-")
                if rest.contains(run) || (uuid.nonEmpty && rest.contains(uuid)) then
                  Left(s"the row embeds its run ID $run outside provenance.runId")
                else Right(rest)
              case _ => Left("no string provenance.runId")
          case _ => Left("no provenance object")
      case _ => Left("not a JSON object")

  // ---------------------------------------------------------------- file-set-sha256-v1 (4.2)

  final case class FileEntry(path: String, size: Long, sha256: String)

  def fileSet(entries: Seq[FileEntry]): String =
    require(entries.map(_.path).distinct.size == entries.size, "duplicate path in a file set")
    val hashes =
      entries.map(e => digest("file-set-sha256-v1-entry", e.path, e.size.toString, e.sha256))
    "file-set-sha256-v1:" + bucketed("file-set-sha256-v1", hashes)

  // ---------------------------------------------------------------- graph-edge-v2 (5)

  def edgeIdV2(
      edgeType: String,
      e1: String,
      e2: String,
      policyVersion: String,
      window: Option[String]
  ): String =
    "edge:v2:" + digest("graph-edge-v2", edgeType, e1, e2, policyVersion, window.getOrElse("-"))

  def evidenceSet(ids: Seq[String]): String =
    require(ids.distinct.size == ids.size, "an evidence set has no duplicates")
    val hashes = ids.map(i => digest("graph-edge-evidence-set-v1-element", i))
    "sha256:" + bucketed("graph-edge-evidence-set-v1", hashes)

  def representatives(ids: Seq[String], k: Int): Vector[String] =
    ids.distinct.sorted(using CodePointOrdering).take(k).toVector

  // ---------------------------------------------------------------- label propagation (2)

  final case class Lpa(
      status: String,
      iterations: Int,
      labels: Map[String, String],
      mismatches: Vector[Vector[Long]]
  ):
    def communities: Set[Vector[String]] =
      labels.groupBy(_._2).values.map(_.keys.toVector.sorted).toSet

  /** label-propagation-v1 with the exact decision of section 2.3: after update i, mismatch_k(i) =
    * #{v : A_i(v) != A_{i-k}(v)} for k = 1..min(L, i), over the fixed node set; mismatch_1 == 0 ->
    * CONVERGED; else some k >= 2 with mismatch_k == 0 -> CYCLE_DETECTED; else i == cap ->
    * CAP_REACHED; else continue. The history keeps at most L assignments.
    */
  def lpaExact(g: Oracle.OGraph, selfWeight: Double, cap: Int, lookback: Int): Lpa =
    require(cap >= 1 && lookback >= 1, "cap and lookback must be >= 1")
    // history(0) = A_{i-1}, history(1) = A_{i-2}, ...
    var history = Vector(g.nodes.map(v => v -> v).toMap)
    val trace = Vector.newBuilder[Vector[Long]]
    var i = 0
    var result: Option[Lpa] = None
    while result.isEmpty do
      i += 1
      val previous = history.head
      val next = g.nodes.map(v => v -> best(g, previous, v, selfWeight)).toMap
      val depth = math.min(lookback, i)
      val mismatch = (1 to depth).toVector.map { k =>
        val older = history(k - 1)
        g.nodes.count(v => next(v) != older(v)).toLong
      }
      trace += mismatch
      if mismatch.head == 0L then result = Some(Lpa("CONVERGED", i, next, trace.result()))
      else if mismatch.drop(1).contains(0L) then
        result = Some(Lpa("CYCLE_DETECTED", i, next, trace.result()))
      else if i == cap then result = Some(Lpa("CAP_REACHED", i, next, trace.result()))
      else history = (next +: history).take(lookback)
    result.get

  /** argmax over labels of (sum of incident edge weights to neighbours with that label, plus
    * selfWeight for the node's own current label); ties go to the code-point-smallest label.
    */
  private def best(
      g: Oracle.OGraph,
      current: Map[String, String],
      v: String,
      selfWeight: Double
  ): String =
    val sums = mutable.Map[String, Long]()
    g.adj.getOrElse(v, Map.empty).foreach { (u, w) =>
      sums(current(u)) = sums.getOrElse(current(u), 0L) + w
    }
    val own = current(v)
    val candidates = (sums.keySet.toSet + own).toVector
    val score = candidates.map { l =>
      l -> (sums.getOrElse(l, 0L).toDouble + (if l == own then selfWeight else 0.0))
    }
    val top = score.map(_._2).max
    score.filter(_._2 == top).map(_._1).min(using CodePointOrdering)

  /** Exact coreness by bucket peeling (linear; for graph-sized fixtures). */
  def coreness(g: Oracle.OGraph): Map[String, Int] =
    val degree = mutable.Map.from(g.nodes.map(v => v -> g.degree(v)))
    val removed = mutable.Set[String]()
    val buckets = mutable.Map[Int, mutable.LinkedHashSet[String]]()
    g.nodes.foreach(v => buckets.getOrElseUpdate(degree(v), mutable.LinkedHashSet()) += v)
    val core = mutable.Map[String, Int]()
    var k = 0
    var left = g.nodes.size
    while left > 0 do
      buckets.get(k).filter(_.nonEmpty) match
        case Some(bucket) =>
          val v = bucket.head
          bucket -= v
          removed += v
          left -= 1
          core(v) = k
          g.adj.getOrElse(v, Map.empty).keys.foreach { u =>
            if !removed.contains(u) && degree(u) > k then
              buckets(degree(u)) -= u
              degree(u) = degree(u) - 1
              buckets.getOrElseUpdate(degree(u), mutable.LinkedHashSet()) += u
          }
        case None => k += 1
    core.toMap

  // ---------------------------------------------------------------- integrity v2 (3)

  /** Presence rules of a cause (R = required, else absent), as tabulated in SPEC 3.3. */
  final case class CauseRule(code: String, window: Boolean, scope: Boolean, subject: Boolean)

  private val UnexplainedPair = "UNEXPLAINED_PAIR_DIFFERENCE"
  private val Dangling = "DANGLING_ENDPOINT"
  private val Metric = "METRIC_INVARIANT_VIOLATED"
  private val Unconverged = "UNCONVERGED_OUTPUT"
  private val Population = "WINDOW_POPULATION_MISMATCH"

  // (window, scope, subject) presence per cause; rows in the order of the SPEC 3.3 table
  private def subjectOnly(code: String) = CauseRule(code, false, false, true)
  private def scoped(code: String) = CauseRule(code, false, true, true)
  private def windowed(code: String) = CauseRule(code, true, false, false)

  val Causes: Map[String, CauseRule] = Map(
    "reconciliation.only-in-candidates" -> subjectOnly(UnexplainedPair),
    "reconciliation.only-in-canonical" -> subjectOnly(UnexplainedPair),
    "reconciliation.unexplained-repeat" -> subjectOnly(UnexplainedPair),
    "reconciliation.dangling-candidate" -> subjectOnly(Dangling),
    "canonical.dangling-member" -> subjectOnly(Dangling),
    "canonical.conflicting-duplicate-work-line" -> subjectOnly("CONFLICTING_DUPLICATE_WORK_LINE"),
    "canonical.mention-in-multiple-researchers" -> subjectOnly("MENTION_IN_MULTIPLE_RESEARCHERS"),
    "canonical.malformed-decision-reference" -> scoped("MALFORMED_REFERENCE"),
    "invariants.dangling-reference" -> scoped(Dangling),
    "invariants.edge-evidence-count" -> scoped(Metric),
    "invariants.edge-evidence-representatives" -> scoped(Metric),
    "invariants.edge-evidence-digest" -> scoped(Metric),
    "invariants.edge-evidence-scope" -> scoped(Metric),
    "components.unconverged" -> windowed(Unconverged),
    "kcore.unconverged" -> windowed(Unconverged),
    "paths.statistics-truncated" -> windowed(Unconverged),
    "communities.unconverged" -> windowed("COMMUNITY_UNCONVERGED"),
    "collaboration.expansion-cap" -> windowed("EXPANSION_CAP_INCOMPLETE"),
    "temporal.partition-work-count" -> windowed(Population),
    "temporal.publication-count-additivity" -> windowed(Population),
    "export.rows-rejected" -> CauseRule(Metric, false, true, false)
  )

  /** One integrity-violation-v2 row as the oracle sees it. */
  final case class Violation(
      code: String,
      cause: String,
      window: Option[String],
      scope: Option[String],
      subject: Option[String],
      count: Long,
      detail: String
  ):
    def key: (String, String, Option[String], Option[String], Option[String]) =
      (code, cause, window, scope, subject)

  /** The row obeys its cause's registry entry (code, presence of window, scope and subject). */
  def registryProblems(v: Violation): Vector[String] =
    Causes.get(v.cause) match
      case None    => Vector(s"unregistered cause ${v.cause}")
      case Some(r) =>
        Vector(
          Option.when(r.code != v.code)(s"${v.cause} belongs to ${r.code}, not ${v.code}"),
          Option.when(r.window != v.window.nonEmpty)(s"${v.cause}: window presence"),
          Option.when(r.scope != v.scope.nonEmpty)(s"${v.cause}: scope presence"),
          Option.when(r.subject != v.subject.nonEmpty)(s"${v.cause}: subject presence"),
          Option.when(v.count < 1)(s"${v.cause}: count ${v.count} < 1")
        ).flatten

  /** Aggregation of rows with an identical COMPLETE key: exact count sum (overflow fails), the
    * code-point-smallest detail; rows differing in any key component are never merged.
    */
  def aggregate(rows: Seq[Violation]): Vector[Violation] =
    rows
      .groupBy(_.key)
      .values
      .toVector
      .map(_.reduce { (a, b) =>
        a.copy(
          count = Math.addExact(a.count, b.count),
          detail = if cpCompare(a.detail, b.detail) <= 0 then a.detail else b.detail
        )
      })
      .sortBy(_.key.toString)

  /** Per (code, cause): (rows, occurrences), ascending by (code, cause). */
  def byCause(rows: Seq[Violation]): Vector[(String, String, Long, Long)] =
    rows
      .groupBy(v => (v.code, v.cause))
      .toVector
      .sortBy(_._1)
      .map { case ((code, cause), vs) => (code, cause, vs.size.toLong, vs.map(_.count).sum) }
