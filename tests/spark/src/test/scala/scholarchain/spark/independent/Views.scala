package scholarchain.spark.independent

import org.apache.spark.sql.Row

/** Comparable views of output rows and oracle values (test-engineer's own; no production code). */
object Views:
  /** One researcher-window metric row: P, T, T_res, T_unres, M, M_res, maximum-team count and
    * bounded representatives, capped works and capped resolved occurrences, C, W.
    */
  final case class MetricView(
      p: Long,
      t: Long,
      tRes: Long,
      tUnres: Long,
      m: Long,
      mRes: Long,
      maxCount: Long,
      reps: Vector[String],
      capped: Long,
      cappedOcc: Long,
      c: Long,
      w: Long
  )

  def metric(r: Row): MetricView =
    MetricView(
      R.lng(r, "publicationCount"),
      R.lng(r, "coauthorOccurrencesObserved"),
      R.lng(r, "coauthorOccurrencesResolved"),
      R.lng(r, "unresolvedMentionContribution"),
      R.lng(r, "maximumCoauthorsObserved"),
      R.lng(r, "maximumCoauthorsResolved"),
      R.lng(r, "maximumTeamWorkCount"),
      R.strs(r, "maximumTeamRepresentativeWorkIds"),
      R.lng(r, "cappedWorkCount"),
      R.lng(r, "cappedResolvedCoauthorOccurrences"),
      R.lng(r, "distinctResolvedCoauthors"),
      R.lng(r, "weightedDegree")
    )

  def metric(m: Oracle.Metric, representativeLimit: Int): MetricView =
    MetricView(
      m.p,
      m.t,
      m.tRes,
      m.tUnres,
      m.m,
      m.mRes,
      m.maxCount,
      m.maxWorks.take(representativeLimit),
      m.capped,
      m.cappedOcc,
      m.c,
      m.w
    )

  /** (weight, first year, last year, representatives) of one edge. */
  final case class EdgeView(weight: Long, first: Int, last: Int, reps: Vector[String])

  def edge(r: Row): EdgeView =
    EdgeView(
      R.lng(r, "jointPublicationCount"),
      R.lng(r, "firstCollaborationYear").toInt,
      R.lng(r, "lastCollaborationYear").toInt,
      R.strs(r, "representativeWorkIds")
    )

  def edge(e: Oracle.EdgeAgg, representativeLimit: Int): EdgeView =
    EdgeView(e.weight, e.firstYear, e.lastYear, e.representatives(representativeLimit))

  /** The number of a readable fixture researcher ID (see [[Fixtures.scId]]). */
  def num(id: String): Int = BigInt(id.stripPrefix("sc-researcher:v1:"), 16).toInt

  def close(a: Double, b: Double): Boolean =
    math.abs(a - b) <= 1e-9 * math.max(1.0, math.abs(b))

  def closeOpt(a: Option[Double], b: Option[Double]): Boolean = (a, b) match
    case (Some(x), Some(y)) => close(x, y)
    case (None, None)       => true
    case _                  => false
