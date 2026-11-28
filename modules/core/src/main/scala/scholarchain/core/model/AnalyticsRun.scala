package scholarchain.core.model

import scala.util.control.NonFatal

import scholarchain.core.enums.DataScope
import scholarchain.core.json.ScholarJson
import scholarchain.core.provenance.{Provenance, RunManifest}
import scholarchain.core.schema.{ColumnSchema, SchemaVersion}
import scholarchain.core.time.WindowSpec
import scholarchain.core.validation.{FindingCode, ValidationFinding}

/** Parameters of one Phase 6 Spark run, recorded in `RunManifest.parameters` under the keys of
  * [[SparkRunParameters.Keys]] (values are strings; `spark.windows` is the JSON array of
  * WindowSpec). The manifest itself carries the inputs with hashes, the output schema versions and
  * the (caller-attested) code revision.
  *
  * `rowsPerFile` and `edgeEvidenceRepresentativeLimit` are OPTIONAL keys (SPEC-P6-SCALE-V2 section
  * 8, Q1): written only when present, absent = legacy behaviour, so manifests without them (i08)
  * stay readable and valid. A present key must be well formed and in range.
  */
final case class SparkRunParameters(
    windows: Vector[WindowSpec],
    maxPairExpansionTeamSize: Int,
    representativeWorkLimit: Int,
    maximumTeamRepresentativeLimit: Int,
    componentIterationCap: Int,
    kcoreIterationCap: Int,
    community: LabelPropagationParameters,
    pathMaxDepth: Int,
    pathSampleSize: Int,
    pathSampleSeed: Long,
    effectiveDiameterPercentile: Double,
    dataScope: DataScope,
    scratchCandidate: Boolean,
    rowsPerFile: Option[Long] = None,
    edgeEvidenceRepresentativeLimit: Option[Int] = None
)

object SparkRunParameters:
  object Keys:
    val Windows = "spark.windows"
    val MaxPairExpansionTeamSize = "spark.maxPairExpansionTeamSize"
    val RepresentativeWorkLimit = "spark.representativeWorkLimit"
    val MaximumTeamRepresentativeLimit = "spark.maximumTeamRepresentativeLimit"
    val ComponentIterationCap = "spark.componentIterationCap"
    val KcoreIterationCap = "spark.kcoreIterationCap"
    val CommunitySelfWeight = "spark.community.selfWeight"
    val CommunityIterationCap = "spark.community.iterationCap"
    val CommunityCycleLookback = "spark.community.cycleLookback"

    /** OPTIONAL (SPEC-P6-LPA-V2): written only for label-propagation-v2, with value
      * `label-propagation-v2`; absent means label-propagation-v1.
      */
    val CommunityAlgorithm = "spark.community.algorithm"
    val PathMaxDepth = "spark.pathMaxDepth"
    val PathSampleSize = "spark.pathSampleSize"
    val PathSampleSeed = "spark.pathSampleSeed"
    val EffectiveDiameterPercentile = "spark.effectiveDiameterPercentile"
    val DataScope = "spark.dataScope"
    val ScratchCandidate = "spark.scratchCandidate"
    val RowsPerFile = "spark.rowsPerFile"
    val EdgeEvidenceRepresentativeLimit = "spark.edgeEvidenceRepresentativeLimit"

  /** Output schema versions a Phase 6 Spark run may declare. The SPEC-P6-UPSTREAM-LINKS versions
    * are appended (additive): authorship-affiliation-v1 is a Spark output; work-link-v1 and
    * source-ref-membership-v1 are declared by a Spark run only when it re-exports the
    * entity-resolution projection rows unchanged (their original provenance kept). The repair-01
    * versions (the three structure records and consumer-handoff-manifest-v1) are appended after
    * them; every earlier entry keeps its position.
    */
  val OutputSchemaVersions: Vector[SchemaVersion] =
    ((AnalyticsSchemas.all.map(_.schemaVersion) :+ SchemaVersion.ExportManifest) ++
      AnalyticsSchemas.scaleV2.map(_.schemaVersion) :+ SchemaVersion.ExportManifestV2) ++
      AnalyticsSchemas.upstreamV1.map(_.schemaVersion) ++
      AnalyticsSchemas.structureV1.map(_.schemaVersion) :+ SchemaVersion.ConsumerHandoffManifest

  def toParameters(p: SparkRunParameters): Map[String, String] = Map(
    Keys.Windows -> ScholarJson.write(p.windows),
    Keys.MaxPairExpansionTeamSize -> p.maxPairExpansionTeamSize.toString,
    Keys.RepresentativeWorkLimit -> p.representativeWorkLimit.toString,
    Keys.MaximumTeamRepresentativeLimit -> p.maximumTeamRepresentativeLimit.toString,
    Keys.ComponentIterationCap -> p.componentIterationCap.toString,
    Keys.KcoreIterationCap -> p.kcoreIterationCap.toString,
    Keys.CommunitySelfWeight -> java.lang.Double.toString(p.community.selfWeight),
    Keys.CommunityIterationCap -> p.community.iterationCap.toString,
    Keys.CommunityCycleLookback -> p.community.cycleLookback.toString,
    Keys.PathMaxDepth -> p.pathMaxDepth.toString,
    Keys.PathSampleSize -> p.pathSampleSize.toString,
    Keys.PathSampleSeed -> p.pathSampleSeed.toString,
    Keys.EffectiveDiameterPercentile -> java.lang.Double.toString(p.effectiveDiameterPercentile),
    Keys.DataScope -> p.dataScope.toString,
    Keys.ScratchCandidate -> p.scratchCandidate.toString
  ) ++ p.rowsPerFile.map(v => Keys.RowsPerFile -> v.toString) ++ communityAlgorithmEntry(p) ++
    p.edgeEvidenceRepresentativeLimit.map(v => Keys.EdgeEvidenceRepresentativeLimit -> v.toString)

  /** The `spark.community.algorithm` entry: present only for label-propagation-v2. */
  private def communityAlgorithmEntry(p: SparkRunParameters): Option[(String, String)] =
    p.community.algorithm
      .filter(_ == LabelPropagationAlgorithm.V2)
      .map(a => Keys.CommunityAlgorithm -> a.version)

  /** Parses the parameters back; every missing or malformed key is a finding. Extra keys are
    * ignored (the manifest may record other parameters).
    *
    * `spark.community.algorithm` (SPEC-P6-LPA-V2): absent gives algorithm None (v1);
    * `label-propagation-v1` is normalized to None (v1 has one encoding); `label-propagation-v2`
    * gives Some(V2); any other value is a malformed finding. A pre-v2 reader ignores the key and
    * reads a v2 manifest as v1 (documented in SPEC-P6-LPA-V2).
    */
  def fromParameters(
      m: Map[String, String]
  ): Either[Vector[ValidationFinding], SparkRunParameters] =
    val errors = Vector.newBuilder[ValidationFinding]
    def get[A](key: String, parse: String => Option[A]): Option[A] =
      m.get(key) match
        case None =>
          errors += Checks.invariant(s"parameters.$key", "missing")
          None
        case Some(s) =>
          val v =
            try parse(s)
            catch case NonFatal(_) => None
          if v.isEmpty then errors += Checks.invariant(s"parameters.$key", s"malformed '$s'")
          v
    def int(k: String) = get(k, _.toIntOption)
    val windows = get(Keys.Windows, s => Some(ScholarJson.read[Vector[WindowSpec]](s)))
    val cap = int(Keys.MaxPairExpansionTeamSize)
    val k = int(Keys.RepresentativeWorkLimit)
    val maxTeam = int(Keys.MaximumTeamRepresentativeLimit)
    val cc = int(Keys.ComponentIterationCap)
    val kc = int(Keys.KcoreIterationCap)
    val sw = get(Keys.CommunitySelfWeight, _.toDoubleOption)
    val ci = int(Keys.CommunityIterationCap)
    val cl = int(Keys.CommunityCycleLookback)
    val depth = int(Keys.PathMaxDepth)
    val size = int(Keys.PathSampleSize)
    val seed = get(Keys.PathSampleSeed, _.toLongOption)
    val q = get(Keys.EffectiveDiameterPercentile, _.toDoubleOption)
    val scope = get(Keys.DataScope, s => DataScope.values.find(_.toString == s))
    val scratch = get(Keys.ScratchCandidate, _.toBooleanOption)
    def optional[A](key: String, parse: String => Option[A]): Option[A] =
      m.get(key).flatMap { s =>
        val v = parse(s)
        if v.isEmpty then errors += Checks.invariant(s"parameters.$key", s"malformed '$s'")
        v
      }
    val rowsPerFile = optional(Keys.RowsPerFile, _.toLongOption)
    val repLimit = optional(Keys.EdgeEvidenceRepresentativeLimit, _.toIntOption)
    val algorithm = optional(Keys.CommunityAlgorithm, LabelPropagationAlgorithm.fromVersion)
      .filter(_ != LabelPropagationAlgorithm.V1)
    val found = errors.result()
    if found.nonEmpty then Left(found)
    else
      Right(
        SparkRunParameters(
          windows.get,
          cap.get,
          k.get,
          maxTeam.get,
          cc.get,
          kc.get,
          LabelPropagationParameters(sw.get, ci.get, cl.get, algorithm),
          depth.get,
          size.get,
          seed.get,
          q.get,
          scope.get,
          scratch.get,
          rowsPerFile,
          repLimit
        )
      )

  def validate(p: SparkRunParameters): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    if p.windows.isEmpty then b += Checks.invariant("windows", "at least one window")
    p.windows.zipWithIndex.foreach((w, i) => b ++= WindowSpec.validate(w, s"windows[$i]"))
    if p.windows.map(_.windowKey).distinct.size != p.windows.size then
      b += Checks.invariant("windows", "duplicate window")
    if p.windows.map(_.label).distinct.size != p.windows.size then
      b += Checks.invariant("windows", "duplicate label")
    val allKnown = p.windows.filter(_.isAllKnownYears)
    if allKnown.size > 1 then b += Checks.invariant("windows", "at most one 'all known years'")
    allKnown.headOption.foreach { a =>
      if !p.windows.forall(w =>
          w.inclusionRule == a.inclusionRule && w.startYear >= a.startYear && w.endYear <= a.endYear
        )
      then b += Checks.invariant("windows", "'all known years' must contain every window")
    }
    Vector(
      "maxPairExpansionTeamSize" -> p.maxPairExpansionTeamSize,
      "representativeWorkLimit" -> p.representativeWorkLimit,
      "maximumTeamRepresentativeLimit" -> p.maximumTeamRepresentativeLimit,
      "componentIterationCap" -> p.componentIterationCap,
      "kcoreIterationCap" -> p.kcoreIterationCap,
      "pathMaxDepth" -> p.pathMaxDepth,
      "pathSampleSize" -> p.pathSampleSize
    ).foreach((f, v) => b ++= AnalyticsChecks.positive(f, v.toLong))
    b ++= LabelPropagationParameters.validate(p.community, "community")
    p.rowsPerFile.foreach(r => b ++= AnalyticsChecks.positive("rowsPerFile", r))
    p.edgeEvidenceRepresentativeLimit
      .filter(k => k < 1 || k > GraphEdgeV2.MaxRepresentativeLimit)
      .foreach(_ =>
        b += Checks.invariant(
          "edgeEvidenceRepresentativeLimit",
          s"must be within 1..${GraphEdgeV2.MaxRepresentativeLimit}"
        )
      )
    val q = p.effectiveDiameterPercentile
    if q.isNaN || q <= 0.0 || q > 1.0 then
      b += Checks.invariant("effectiveDiameterPercentile", "must be within (0, 1]")
    b.result()

  /** Validates a Phase 6 Spark run manifest: the RunManifest rules, a `spark.` step, the parameters
    * above, and declared output schema versions that are all Phase 6 outputs (at least one).
    */
  def validateManifest(m: RunManifest): Vector[ValidationFinding] =
    val b = Vector.newBuilder[ValidationFinding]
    b ++= RunManifest.validate(m)
    if !Provenance.isStep(m.step) || !m.step.startsWith("spark.") then
      b += Checks.invariant("step", "a Spark run step starts with 'spark.'")
    fromParameters(m.parameters) match
      case Left(f)  => b ++= f
      case Right(p) => b ++= validate(p).map(f => f.copy(field = s"parameters.${f.field}"))
    val known = OutputSchemaVersions.map(_.value).toSet
    if m.outputSchemaVersions.isEmpty then
      b += Checks.invariant("outputSchemaVersions", "a run declares its outputs")
    m.outputSchemaVersions.filterNot(known).foreach { v =>
      b += Checks.reject(FindingCode.INVARIANT_VIOLATED, "outputSchemaVersions", s"'$v' unknown")
    }
    b.result()

/** Column descriptors of every Phase 6 table record, in a fixed order. */
object AnalyticsSchemas:
  val all: Vector[ColumnSchema] = Vector(
    WindowDefinition.columns,
    GraphCoverage.columns,
    CappedWork.columns,
    MentionResolution.columns,
    MentionDecisionLink.columns,
    ResearcherNode.columns,
    WorkNode.columns,
    AuthorMentionNode.columns,
    AuthoredEdge.columns,
    CollaborationMetrics.columns,
    MaximumTeamWork.columns,
    CoauthoredWithEdge.columns,
    CoauthorEdgeSupport.columns,
    PairReconciliation.columns,
    IntegrityViolation.columns,
    StageCount.columns,
    ComponentMembership.columns,
    ComponentSummary.columns,
    CommunityMembership.columns,
    Community.columns,
    CrossCommunityEdge.columns,
    BridgeMeasure.columns,
    KCore.columns,
    PathEvidence.columns,
    PathStatistics.columns,
    TemporalDelta.columns,
    SemanticSummary.columns
  )

  /** Column descriptors of the SPEC-P6-SCALE-V2 records (new versions; `all` stays frozen). */
  val scaleV2: Vector[ColumnSchema] = Vector(
    IntegrityViolationV2.columns,
    FileChecksum.columns,
    GraphEdgeV2.columns,
    GraphEdgeEvidence.columns
  )

  /** Column descriptors of the SPEC-P6-UPSTREAM-LINKS records (new; `all` and `scaleV2` stay
    * frozen).
    */
  val upstreamV1: Vector[ColumnSchema] = Vector(
    WorkLink.columns,
    SourceRefMembership.columns,
    AuthorshipAffiliation.columns
  )

  /** Column descriptors of the repair-01 structure records (jobs 4 and 9; new; `all`, `scaleV2` and
    * `upstreamV1` stay frozen).
    */
  val structureV1: Vector[ColumnSchema] = Vector(
    ComponentWindowSummary.columns,
    ResearcherStructureChange.columns,
    WindowPartitionComparison.columns
  )
