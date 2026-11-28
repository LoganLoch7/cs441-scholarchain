package scholarchain.hadoop.pipeline

import java.nio.charset.Charset
import java.nio.file.Path

import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.control.NonFatal

import com.typesafe.config.Config
import org.apache.hadoop.conf.Configuration

import scholarchain.core.blocking.Blocking
import scholarchain.core.config.{BlockingConfig, ConfigLoader, IngestionConfig}
import scholarchain.core.id.RunId
import scholarchain.core.validation.Normalize

/** Explicit operational limits of one evaluation (configuration, never domain constants; there are
  * no defaults in code). Match-policy and ingestion limits are NOT here: they come from the core
  * configuration (`ingestion.maxPairExpansionTeamSize`, `blocking.maxBlockSize`,
  * `blocking.coauthorContextMaxTeamSize`). Local execution is capped at 2 map and 2 reduce tasks
  * (human ruling).
  */
final case class HadoopLimits(
    reducers: Int,
    maxLocalMaps: Int,
    maxLocalReduces: Int,
    maxInputBytes: Long,
    maxEnvelopeBytes: Int,
    maxRecordBytes: Int,
    maxGapBytes: Int,
    maxPrologBytes: Int,
    maxDtdBytes: Int,
    maxDtdEntities: Int,
    maxDuplicateGroup: Int,
    maxSparqlGroupRows: Int,
    maxIdentifierGroupMembers: Int,
    excerptChars: Int,
    oversizeSampleMembers: Int,
    jobTimeoutSeconds: Int,
    splitMaxBytes: Option[Long] = None
):
  def problems: Vector[String] =
    val b = Vector.newBuilder[String]
    def positive(name: String, v: Long): Unit = if v <= 0 then b += s"$name must be positive"
    positive("reducers", reducers)
    positive("maxLocalMaps", maxLocalMaps)
    positive("maxLocalReduces", maxLocalReduces)
    if maxLocalMaps > 2 then b += "maxLocalMaps must be <= 2 (human ruling)"
    if maxLocalReduces > 2 then b += "maxLocalReduces must be <= 2 (human ruling)"
    positive("maxInputBytes", maxInputBytes)
    if maxInputBytes > 16L * 1024 * 1024 then b += "maxInputBytes must be <= 16 MiB (human ruling)"
    positive("maxEnvelopeBytes", maxEnvelopeBytes)
    positive("maxRecordBytes", maxRecordBytes)
    positive("maxGapBytes", maxGapBytes)
    positive("maxPrologBytes", maxPrologBytes)
    positive("maxDtdBytes", maxDtdBytes)
    positive("maxDtdEntities", maxDtdEntities)
    positive("maxDuplicateGroup", maxDuplicateGroup)
    positive("maxSparqlGroupRows", maxSparqlGroupRows)
    positive("maxIdentifierGroupMembers", maxIdentifierGroupMembers)
    positive("excerptChars", excerptChars)
    if excerptChars > 1024 then b += "excerptChars must be <= 1024"
    positive("oversizeSampleMembers", oversizeSampleMembers)
    positive("jobTimeoutSeconds", jobTimeoutSeconds)
    splitMaxBytes.foreach(v => positive("splitMaxBytes", v))
    b.result()

/** Everything a pipeline run is configured with. `ingestion` and `blocking` are the core
  * configuration contract; `limits` are hadoop's operational evaluation limits; `recordTypes` are
  * the selected DBLP record types.
  */
final case class PipelineSettings(
    ingestion: IngestionConfig,
    blocking: BlockingConfig,
    limits: HadoopLimits,
    recordTypes: Vector[String]
):
  /** `<code version>:<core Normalize.Version>`, recorded as provenance stepVersion. */
  def stepVersion: String = PipelineSettings.StepVersion

  /** Canonical `key=value` lines (sorted), hashed into the manifest's configHash and recorded as
    * manifest parameters (this records the blocking version and maxBlockSize, spec section 3).
    */
  def canonicalLines: Vector[String] =
    val l = limits
    Vector(
      "ingestion.largeTeamThreshold" -> ingestion.largeTeamThreshold.toString,
      "ingestion.minYear" -> ingestion.minYear.toString,
      "ingestion.maxPairExpansionTeamSize" -> ingestion.maxPairExpansionTeamSize.toString,
      "blocking.version" -> blocking.version,
      "blocking.maxBlockSize" -> blocking.maxBlockSize.toString,
      "blocking.coauthorContextMaxTeamSize" -> blocking.coauthorContextMaxTeamSize.toString,
      "limits.reducers" -> l.reducers.toString,
      "limits.maxLocalMaps" -> l.maxLocalMaps.toString,
      "limits.maxLocalReduces" -> l.maxLocalReduces.toString,
      "limits.maxInputBytes" -> l.maxInputBytes.toString,
      "limits.maxEnvelopeBytes" -> l.maxEnvelopeBytes.toString,
      "limits.maxRecordBytes" -> l.maxRecordBytes.toString,
      "limits.maxGapBytes" -> l.maxGapBytes.toString,
      "limits.maxPrologBytes" -> l.maxPrologBytes.toString,
      "limits.maxDtdBytes" -> l.maxDtdBytes.toString,
      "limits.maxDtdEntities" -> l.maxDtdEntities.toString,
      "limits.maxDuplicateGroup" -> l.maxDuplicateGroup.toString,
      "limits.maxSparqlGroupRows" -> l.maxSparqlGroupRows.toString,
      "limits.maxIdentifierGroupMembers" -> l.maxIdentifierGroupMembers.toString,
      "limits.excerptChars" -> l.excerptChars.toString,
      "limits.oversizeSampleMembers" -> l.oversizeSampleMembers.toString,
      "limits.jobTimeoutSeconds" -> l.jobTimeoutSeconds.toString,
      "limits.splitMaxBytes" -> l.splitMaxBytes.fold("none")(_.toString),
      "recordTypes" -> recordTypes.mkString(","),
      "stepVersion" -> stepVersion
    ).sortBy(_._1).map((k, v) => s"$k=$v")

object PipelineSettings:
  val CodeVersion = "0.2.0"
  val StepVersion: String = s"$CodeVersion:${Normalize.Version}"
  val HadoopRoot = "scholarchainHadoop"

  /** Loads the core configuration (through core's ConfigLoader, as the base file) and the
    * `scholarchainHadoop` block of the same HOCON file. The file is read once and includes are
    * refused ([[RunConfigSource]]).
    */
  def load(file: Path): Either[Vector[String], PipelineSettings] =
    RunConfigSource.read(file).flatMap(fromSource)

  /** Core configuration and hadoop block from ONE already-read source: core's ConfigLoader gets the
    * same text that was hashed (it contains no include, which [[RunConfigSource]] guarantees), and
    * the hadoop block comes from the include-refusing parse of that text.
    */
  def fromSource(src: RunConfigSource): Either[Vector[String], PipelineSettings] =
    ConfigLoader.load(ConfigLoader.Sources(baseFile = Some(src.name -> src.text))) match
      case Left(errors) => Left(errors.map(e => s"${e.path}: ${e.code}: ${e.detail}"))
      case Right(core)  =>
        try fromHocon(core.ingestion, core.blocking, src.config.getConfig(HadoopRoot))
        catch case NonFatal(e) => Left(Vector(s"$HadoopRoot: ${e.getMessage}"))

  def fromHocon(
      ingestion: IngestionConfig,
      blocking: BlockingConfig,
      h: Config
  ): Either[Vector[String], PipelineSettings] =
    Try {
      val limits = HadoopLimits(
        reducers = h.getInt("reducers"),
        maxLocalMaps = h.getInt("maxLocalMaps"),
        maxLocalReduces = h.getInt("maxLocalReduces"),
        maxInputBytes = h.getLong("maxInputBytes"),
        maxEnvelopeBytes = h.getInt("maxEnvelopeBytes"),
        maxRecordBytes = h.getInt("maxRecordBytes"),
        maxGapBytes = h.getInt("maxGapBytes"),
        maxPrologBytes = h.getInt("maxPrologBytes"),
        maxDtdBytes = h.getInt("maxDtdBytes"),
        maxDtdEntities = h.getInt("maxDtdEntities"),
        maxDuplicateGroup = h.getInt("maxDuplicateGroup"),
        maxSparqlGroupRows = h.getInt("maxSparqlGroupRows"),
        maxIdentifierGroupMembers = h.getInt("maxIdentifierGroupMembers"),
        excerptChars = h.getInt("excerptChars"),
        oversizeSampleMembers = h.getInt("oversizeSampleMembers"),
        jobTimeoutSeconds = h.getInt("jobTimeoutSeconds"),
        splitMaxBytes = Option.when(h.hasPath("splitMaxBytes"))(h.getLong("splitMaxBytes"))
      )
      PipelineSettings(
        ingestion,
        blocking,
        limits,
        h.getStringList("recordTypes").asScala.toVector
      )
    }.toEither.left.map(e => Vector(s"$HadoopRoot: ${e.getMessage}")).flatMap(check)

  def check(s: PipelineSettings): Either[Vector[String], PipelineSettings] =
    val b = Vector.newBuilder[String]
    b ++= s.limits.problems
    if s.recordTypes.isEmpty then b += "recordTypes must not be empty"
    if s.ingestion.largeTeamThreshold < 1 then b += "largeTeamThreshold must be >= 1"
    if s.ingestion.maxPairExpansionTeamSize < 1 || s.ingestion.maxPairExpansionTeamSize > 999999
    then b += "ingestion.maxPairExpansionTeamSize must be in 1..999999 (mention positions)"
    if s.blocking.version != Blocking.Version then
      b += s"blocking.version '${s.blocking.version}' is not ${Blocking.Version}"
    if s.blocking.maxBlockSize < 2 then b += "blocking.maxBlockSize must be >= 2"
    if s.blocking.coauthorContextMaxTeamSize < 1 then
      b += "blocking.coauthorContextMaxTeamSize must be >= 1"
    val problems = b.result()
    if problems.isEmpty then Right(s) else Left(problems)

/** Per-job values handed to tasks through the Hadoop Configuration (keys `scholarchain.hadoop.*`).
  *
  * @param pathBase
  *   absolute local path that reject `inputPath`s are relative to (input root or run directory)
  * @param inputRunIds
  *   the runs whose outputs this job reads (empty for source-derived ingestion jobs)
  * @param sourceSnapshots
  *   snapshot label per source namespace (`openalex`, `crossref`, `orcid`) for SourceNormalize
  */
final case class TaskConf(
    runId: RunId,
    snapshot: String,
    snapshotYear: Int,
    stepVersion: String,
    pathBase: String,
    charset: Option[Charset],
    entityTablePath: Option[String],
    entityTableSha256: Option[String],
    limits: HadoopLimits,
    largeTeamThreshold: Int,
    minYear: Int,
    maxPairExpansionTeamSize: Int,
    blockingVersion: String,
    maxBlockSize: Int,
    coauthorContextMaxTeamSize: Int,
    recordTypes: Set[String],
    inputRunIds: Vector[RunId],
    sourceSnapshots: Map[String, String]
):
  /** `inputPath` of a file below [[pathBase]] (its absolute path when it is not below it). */
  def relative(path: org.apache.hadoop.fs.Path): String =
    val p = path.toUri.getPath
    val base = if pathBase.endsWith("/") then pathBase else pathBase + "/"
    if p.startsWith(base) then p.substring(base.length) else p

object TaskConf:
  private val P = "scholarchain.hadoop."

  def write(conf: Configuration, t: TaskConf): Unit =
    conf.set(P + "runId", t.runId.value)
    conf.set(P + "snapshot", t.snapshot)
    conf.setInt(P + "snapshotYear", t.snapshotYear)
    conf.set(P + "stepVersion", t.stepVersion)
    conf.set(P + "pathBase", t.pathBase)
    t.charset.foreach(c => conf.set(P + "charset", c.name))
    t.entityTablePath.foreach(v => conf.set(P + "entityTable.path", v))
    t.entityTableSha256.foreach(v => conf.set(P + "entityTable.sha256", v))
    val l = t.limits
    conf.setInt(P + "reducers", l.reducers)
    conf.setInt(P + "maxLocalMaps", l.maxLocalMaps)
    conf.setInt(P + "maxLocalReduces", l.maxLocalReduces)
    conf.setLong(P + "maxInputBytes", l.maxInputBytes)
    conf.setInt(P + "maxEnvelopeBytes", l.maxEnvelopeBytes)
    conf.setInt(P + "maxRecordBytes", l.maxRecordBytes)
    conf.setInt(P + "maxGapBytes", l.maxGapBytes)
    conf.setInt(P + "maxPrologBytes", l.maxPrologBytes)
    conf.setInt(P + "maxDtdBytes", l.maxDtdBytes)
    conf.setInt(P + "maxDtdEntities", l.maxDtdEntities)
    conf.setInt(P + "maxDuplicateGroup", l.maxDuplicateGroup)
    conf.setInt(P + "maxSparqlGroupRows", l.maxSparqlGroupRows)
    conf.setInt(P + "maxIdentifierGroupMembers", l.maxIdentifierGroupMembers)
    conf.setInt(P + "excerptChars", l.excerptChars)
    conf.setInt(P + "oversizeSampleMembers", l.oversizeSampleMembers)
    conf.setInt(P + "jobTimeoutSeconds", l.jobTimeoutSeconds)
    l.splitMaxBytes.foreach(v => conf.setLong(P + "splitMaxBytes", v))
    conf.setInt(P + "largeTeamThreshold", t.largeTeamThreshold)
    conf.setInt(P + "minYear", t.minYear)
    conf.setInt(P + "maxPairExpansionTeamSize", t.maxPairExpansionTeamSize)
    conf.set(P + "blockingVersion", t.blockingVersion)
    conf.setInt(P + "maxBlockSize", t.maxBlockSize)
    conf.setInt(P + "coauthorContextMaxTeamSize", t.coauthorContextMaxTeamSize)
    conf.set(P + "recordTypes", t.recordTypes.toVector.sorted.mkString(","))
    conf.set(P + "inputRunIds", t.inputRunIds.map(_.value).mkString(","))
    conf.set(
      P + "sourceSnapshots",
      t.sourceSnapshots.toVector.sorted.map((k, v) => s"$k=$v").mkString(",")
    )

  private def req(conf: Configuration, key: String): String =
    Option(conf.get(P + key)).getOrElse(throw IllegalStateException(s"missing job setting $P$key"))

  private def reqInt(conf: Configuration, key: String): Int = req(conf, key).toInt
  private def reqLong(conf: Configuration, key: String): Long = req(conf, key).toLong

  private def runId(s: String): RunId =
    RunId.parse(s).fold(e => throw IllegalStateException(e), identity)

  def read(conf: Configuration): TaskConf =
    val limits = HadoopLimits(
      reducers = reqInt(conf, "reducers"),
      maxLocalMaps = reqInt(conf, "maxLocalMaps"),
      maxLocalReduces = reqInt(conf, "maxLocalReduces"),
      maxInputBytes = reqLong(conf, "maxInputBytes"),
      maxEnvelopeBytes = reqInt(conf, "maxEnvelopeBytes"),
      maxRecordBytes = reqInt(conf, "maxRecordBytes"),
      maxGapBytes = reqInt(conf, "maxGapBytes"),
      maxPrologBytes = reqInt(conf, "maxPrologBytes"),
      maxDtdBytes = reqInt(conf, "maxDtdBytes"),
      maxDtdEntities = reqInt(conf, "maxDtdEntities"),
      maxDuplicateGroup = reqInt(conf, "maxDuplicateGroup"),
      maxSparqlGroupRows = reqInt(conf, "maxSparqlGroupRows"),
      maxIdentifierGroupMembers = reqInt(conf, "maxIdentifierGroupMembers"),
      excerptChars = reqInt(conf, "excerptChars"),
      oversizeSampleMembers = reqInt(conf, "oversizeSampleMembers"),
      jobTimeoutSeconds = reqInt(conf, "jobTimeoutSeconds"),
      splitMaxBytes = Option(conf.get(P + "splitMaxBytes")).map(_.toLong)
    )
    TaskConf(
      runId = runId(req(conf, "runId")),
      snapshot = req(conf, "snapshot"),
      snapshotYear = reqInt(conf, "snapshotYear"),
      stepVersion = req(conf, "stepVersion"),
      pathBase = req(conf, "pathBase"),
      charset = Option(conf.get(P + "charset")).map(Charset.forName),
      entityTablePath = Option(conf.get(P + "entityTable.path")),
      entityTableSha256 = Option(conf.get(P + "entityTable.sha256")),
      limits = limits,
      largeTeamThreshold = reqInt(conf, "largeTeamThreshold"),
      minYear = reqInt(conf, "minYear"),
      maxPairExpansionTeamSize = reqInt(conf, "maxPairExpansionTeamSize"),
      blockingVersion = req(conf, "blockingVersion"),
      maxBlockSize = reqInt(conf, "maxBlockSize"),
      coauthorContextMaxTeamSize = reqInt(conf, "coauthorContextMaxTeamSize"),
      recordTypes = req(conf, "recordTypes").split(',').toSet.filter(_.nonEmpty),
      inputRunIds = Option(conf.get(P + "inputRunIds")).toVector
        .flatMap(_.split(',').toVector)
        .filter(_.nonEmpty)
        .map(runId),
      sourceSnapshots = Option(conf.get(P + "sourceSnapshots")).toVector
        .flatMap(_.split(',').toVector)
        .filter(_.nonEmpty)
        .map { kv =>
          val i = kv.indexOf('=')
          kv.substring(0, i) -> kv.substring(i + 1)
        }
        .toMap
    )
