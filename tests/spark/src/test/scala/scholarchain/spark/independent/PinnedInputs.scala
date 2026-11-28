package scholarchain.spark.independent

import java.nio.file.{Files, Path}

import scala.collection.mutable

import org.apache.spark.sql.{DataFrame, Row}

import UpstreamOracle.optStr

/** The DBLP extraction route of a Phase 4 ingest run, decided from the run's job directories as
  * modules/spark/JOBS.md section 0 documents it (test-engineer's own reading; `io.DblpRoute` is not
  * called): exactly one of `jobs/dblp-sparql-extract` and `jobs/dblp-xml-extract` must be present
  * (a file at either path counts as present); both or neither is an explicit failure. Neither route
  * is preferred and a route is never guessed from a directory name.
  */
object IngestRoute:
  val Sparql = "jobs/dblp-sparql-extract"
  val Xml = "jobs/dblp-xml-extract"

  /** Right(route directory) or Left(reason). */
  def detect(ingest: Path): Either[String, Path] =
    Vector(Sparql, Xml).filter(r => Files.exists(ingest.resolve(r))) match
      case Vector(r) => Right(ingest.resolve(r))
      case Vector()  =>
        Left(s"ingest run $ingest has no supported DBLP extraction route ($Sparql or $Xml)")
      case _ =>
        Left(
          s"ingest run $ingest has more than one DBLP extraction route ($Sparql, $Xml); " +
            "exactly one is required"
        )

  /** A REQUIRED dataset (`work`, `dblp-work-metadata`, ...) of the detected route; a route defect
    * or a missing dataset directory fails explicitly (never taken from the other route).
    */
  def dataset(ingest: Path, kind: String): Path =
    val route = detect(ingest).fold(m => throw AssertionError(m), identity)
    UpstreamOracle.requireDir(route.resolve(kind))

/** Shares equal strings (refs repeat across many decisions), so retained compact rows do not hold
  * one copy per line.
  */
final class Interner:
  private val seen = mutable.HashMap[String, String]()
  def apply(s: String): String = seen.getOrElseUpdate(s, s)

/** Compact views of the pinned raw lines: ONLY the fields the PinnedUpstreamSuite oracle reads.
  * Each line is parsed, reduced to one of these records and dropped, so a 349 MB decision dataset
  * is never held as JSON trees. Values are taken exactly as written (no normalisation).
  */
object PinnedRecords:
  private val Outcomes = Vector("ACCEPTED", "CONFLICT", "REJECTED", "UNRESOLVED")

  /** One match decision (match-decision-v1): id, endpoints, outcome, confidence. */
  final case class Dec(id: String, a: String, b: String, decision: String, conf: Double)

  object Dec:
    def of(d: ujson.Value, intern: Interner): Dec =
      val outcome = d("decision").str
      Dec(
        d("decisionId").str,
        intern(d("sourceId").str),
        intern(d("targetId").str),
        Outcomes.find(_ == outcome).getOrElse(outcome),
        d("confidence").num
      )

  /** The other endpoint of `d` seen from `ref` (None when `ref` is not an endpoint). */
  def other(d: Dec, ref: String): Option[String] =
    if d.a == ref then Some(d.b) else if d.b == ref then Some(d.a) else None

  /** Decisions indexed by endpoint; a decision appears once per DISTINCT endpoint. */
  def byEndpoint(ds: Iterable[Dec]): Map[String, Vector[Dec]] =
    ds.toVector.flatMap(d => Vector(d.a, d.b).distinct.map(_ -> d)).groupMap(_._1)(_._2)

  /** Streams the decisions of a REQUIRED dataset directory, de-duplicated by decisionId, and hands
    * `f` only those `relevant` selects; nothing else is retained. A repeated decisionId with
    * identical content is delivered once (as the earlier Map by id did); a repeated id with
    * DIFFERENT content fails (stricter than the earlier silent last-wins). Content is compared by
    * equality of the whole compact record (endpoints, outcome, confidence).
    */
  def foreachDecision(dir: Path, intern: Interner)(relevant: Dec => Boolean)(
      f: Dec => Unit
  ): Unit =
    val seen = mutable.HashMap[String, Dec]()
    UpstreamOracle.foreachJson(dir) { v =>
      val d = Dec.of(v, intern)
      if relevant(d) then
        seen.get(d.id) match
          case None =>
            seen(d.id) = d
            f(d)
          case Some(x) =>
            if x != d then throw AssertionError(s"conflicting lines for decision ${d.id} in $dir")
    }

  /** The relevant decisions, de-duplicated by id (see [[foreachDecision]]). */
  def decisions(dir: Path, intern: Interner)(relevant: Dec => Boolean): Vector[Dec] =
    val b = Vector.newBuilder[Dec]
    foreachDecision(dir, intern)(relevant)(b += _)
    b.result()

  /** A work-cluster member (er-work-cluster-v2 `members[]`). */
  final case class ClusterMember(ref: String, refKind: String, joinedBy: Option[String])

  /** A work cluster (er-work-cluster-v2). */
  final case class WorkCluster(
      workId: String,
      policyVersion: String,
      identityStatus: String,
      identityConfidence: Double,
      runId: String,
      members: Vector[ClusterMember]
  )

  object WorkCluster:
    def of(c: ujson.Value): WorkCluster =
      WorkCluster(
        c("workId").str,
        c("policyVersion").str,
        c("identityStatus").str,
        c("identityConfidence").num,
        c("runId").str,
        c("members").arr.toVector.map { m =>
          ClusterMember(m("ref").str, m("refKind").str, optStr(m, "joinedBy"))
        }
      )

  /** A researcher cluster member (er-researcher-cluster-member-v2); the fields read only for source
    * members are optional here and required by the check that reads them.
    */
  final case class Member(
      ref: String,
      researcherId: String,
      refKind: String,
      sourceRecordId: Option[String],
      joinedBy: Option[String],
      policyVersion: Option[String],
      runId: Option[String]
  )

  object Member:
    def of(m: ujson.Value, intern: Interner): Member =
      Member(
        intern(m("ref").str),
        intern(m("researcherId").str),
        m("refKind").str,
        optStr(m, "sourceRecordId"),
        optStr(m, "joinedBy"),
        optStr(m, "policyVersion"),
        optStr(m, "runId")
      )

  /** A canonical researcher (canonical-researcher-v1). */
  final case class Canonical(
      researcherId: String,
      identityStatus: String,
      identityConfidence: Double,
      memberMentionIds: Vector[String]
  )

  object Canonical:
    def of(c: ujson.Value, intern: Interner): Canonical =
      Canonical(
        intern(c("researcherId").str),
        c("identityStatus").str,
        c("identityConfidence").num,
        c("memberMentionIds").arr.toVector.map(m => intern(m.str))
      )

  /** A work-link-v1 row of the projection. */
  final case class Link(
      linkId: String,
      workId: String,
      linkedRef: String,
      linkedSource: String,
      matchDecisionId: String,
      decision: String,
      decisionConfidence: Double,
      clusterIdentityStatus: String,
      clusterIdentityConfidence: Double,
      policyVersion: String,
      erRunId: String
  )

  object Link:
    def of(l: ujson.Value): Link =
      Link(
        l("linkId").str,
        l("workId").str,
        l("linkedRef").str,
        l("linkedSource").str,
        l("matchDecisionId").str,
        l("decision").str,
        l("decisionConfidence").num,
        l("clusterIdentityStatus").str,
        l("clusterIdentityConfidence").num,
        l("policyVersion").str,
        l("erRunId").str
      )

  /** A source-ref-membership-v1 row of the projection; `position` as written (string or number;
    * absent -> None).
    */
  final case class Membership(
      membershipId: String,
      researcherId: String,
      ref: String,
      refKind: String,
      sourceRecordId: String,
      position: Option[String],
      joinedBy: String,
      researcherIdentityStatus: String,
      researcherIdentityConfidence: Double,
      erRunId: String
  )

  object Membership:
    def of(m: ujson.Value, intern: Interner): Membership =
      Membership(
        m("membershipId").str,
        intern(m("researcherId").str),
        intern(m("ref").str),
        m("refKind").str,
        m("sourceRecordId").str,
        optStr(m, "position").orElse(m.obj.get("position").map(_.num.toLong.toString)),
        m("joinedBy").str,
        m("researcherIdentityStatus").str,
        m("researcherIdentityConfidence").num,
        m("erRunId").str
      )

/** Reads the rows of a possibly large output table on the driver WITHOUT `collect()`: the test
  * session limits task results (`spark.driver.maxResultSize=1m`), so a large table is split into
  * partitions of at most `rowsPerPartition` rows and fetched one partition (one job) at a time with
  * `toLocalIterator`. Each row is handed to `f` and dropped; nothing is sampled.
  */
object LargeRows:
  def foreach(df: DataFrame, rowsPerPartition: Long)(f: Row => Unit): Unit =
    val n = df.count()
    val parts = math.max(1L, (n + rowsPerPartition - 1) / rowsPerPartition).toInt
    val it = df.repartition(parts).toLocalIterator()
    var seen = 0L
    while it.hasNext do
      f(it.next())
      seen += 1
    if seen != n then throw AssertionError(s"read $seen rows, the table counts $n")
