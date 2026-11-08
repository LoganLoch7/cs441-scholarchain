package scholarchain.core.model

import scholarchain.core.id.{ResearcherId, WorkId}
import scholarchain.core.json.{RecordCodec, ScholarJson}
import scholarchain.core.provenance.Provenance
import scholarchain.core.schema.SchemaVersion
import scholarchain.core.time.TimeWindow
import scholarchain.core.validation.ValidationFinding

/** Spark-computed metrics of one researcher in one window (README:613-627, README:68-79). The
  * README quantities stay separate fields: P_r publicationCount, C_r distinctCoauthorCount, T_r
  * totalCoauthorOccurrences, A_r averageCoauthorsPerPaper, M_r maximumCoauthorsOnOnePaper, W_r
  * weightedDegree. `maximumTeamWorkIds` names the works that produced M_r (README:54).
  */
final case class ResearcherMetrics(
    researcherId: ResearcherId,
    publicationCount: Long,
    distinctCoauthorCount: Long,
    totalCoauthorOccurrences: Long,
    averageCoauthorsPerPaper: Double,
    maximumCoauthorsOnOnePaper: Long,
    maximumTeamWorkIds: Vector[WorkId],
    weightedDegree: Double,
    componentId: String,
    communityId: Option[String] = None,
    bridgeScore: Option[Double] = None,
    coreness: Option[Int] = None,
    windowStartYear: Int,
    windowEndYear: Int,
    metricVersion: String,
    provenance: Provenance
)

object ResearcherMetrics:
  given rw: ScholarJson.ReadWriter[ResearcherMetrics] = ScholarJson.macroRW

  def validate(m: ResearcherMetrics): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= TimeWindow.validate(TimeWindow(m.windowStartYear, m.windowEndYear), "windowStartYear")
    b ++= Checks.nonNegative("publicationCount", m.publicationCount)
    b ++= Checks.nonNegative("distinctCoauthorCount", m.distinctCoauthorCount)
    b ++= Checks.nonNegative("totalCoauthorOccurrences", m.totalCoauthorOccurrences)
    b ++= Checks.nonNegative("maximumCoauthorsOnOnePaper", m.maximumCoauthorsOnOnePaper)
    b ++= Checks.finite("averageCoauthorsPerPaper", m.averageCoauthorsPerPaper)
    b ++= Checks.finite("weightedDegree", m.weightedDegree)
    m.bridgeScore.foreach(s => b ++= Checks.finite("bridgeScore", s))
    m.coreness.foreach(c => b ++= Checks.nonNegative("coreness", c.toLong))
    b ++= Checks.label("metricVersion", m.metricVersion)
    if m.componentId.isBlank then b += Checks.invariant("componentId", "blank")
    if m.distinctCoauthorCount > m.totalCoauthorOccurrences then
      b += Checks.invariant("distinctCoauthorCount", "C_r cannot exceed T_r")
    if m.maximumCoauthorsOnOnePaper > m.totalCoauthorOccurrences then
      b += Checks.invariant("maximumCoauthorsOnOnePaper", "M_r cannot exceed T_r")
    if m.publicationCount == 0 && m.totalCoauthorOccurrences != 0 then
      b += Checks.invariant("totalCoauthorOccurrences", "no publications but coauthors")
    if m.publicationCount > 0 && m.maximumTeamWorkIds.isEmpty then
      b += Checks.invariant("maximumTeamWorkIds", "the works producing M_r must be named")
    b ++= Checks.provenance(m.provenance)
    b.result()

  given codec: RecordCodec[ResearcherMetrics] =
    RecordCodec(SchemaVersion.ResearcherMetrics, rw, validate)
