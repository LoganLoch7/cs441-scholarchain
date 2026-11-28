package scholarchain.spark

import java.nio.file.{Files, Path, Paths}

import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.apache.spark.sql.types.*

import scholarchain.core.enums.DataScope
import scholarchain.core.id.Orcid
import scholarchain.core.model.{LabelPropagationParameters, SparkRunParameters}
import scholarchain.core.time.{TimeWindow, WindowInclusionRule, WindowSpec}
import scholarchain.spark.schema.SparkSchemas

/** The one shared local[2] SparkSession of the module tests: UI off, loopback driver, 2 shuffle
  * partitions, checkpoints under java.io.tmpdir, and `spark.driver.maxResultSize = 1m` for EVERY
  * test, so any job that brought a graph-sized result to the driver would fail (see
  * DriverGuardSuite for the positive control).
  */
object TestSpark:
  lazy val tmp: Path =
    Files.createTempDirectory(Paths.get(System.getProperty("java.io.tmpdir")), "spark-tests-")

  private var session: SparkSession = null

  /** A live session: the cached one, else a running default/active session (another suite's), else
    * a new one with this module's configuration. Never a stopped session (other suites in the same
    * JVM may stop sessions). Runtime settings this module relies on are re-applied per suite by
    * [[SparkSuite]].
    */
  def spark: SparkSession = synchronized {
    def live(s: SparkSession) = s != null && !s.sparkContext.isStopped
    if !live(session) then
      session = SparkSession.getActiveSession
        .filter(live)
        .orElse(SparkSession.getDefaultSession.filter(live))
        .getOrElse(create())
    session
  }

  private def create(): SparkSession =
    val b = SparkSession
      .builder()
      .master("local[2]")
      .appName("scholarchain-spark-tests")
      .config("spark.ui.enabled", "false")
      .config("spark.driver.bindAddress", "127.0.0.1")
      .config("spark.driver.host", "127.0.0.1")
      .config("spark.sql.shuffle.partitions", "2")
      .config("spark.default.parallelism", "2")
      .config("spark.driver.maxResultSize", "1m")
      .config("spark.sql.session.timeZone", "UTC")
      .config("spark.sql.parquet.compression.codec", "zstd")
      // as in RunCollaborationAnalysis: no implicit broadcast (a broadcast collects its build side
      // on the driver); only explicit broadcast() hints on tiny frames
      .config("spark.sql.autoBroadcastJoinThreshold", "-1")
    // the production status-store bounds (StatusRetention), unless set as system properties
    StatusRetention.Defaults.foreach((k, v) => if !sys.props.contains(k) then b.config(k, v))
    b.getOrCreate()

  def newDir(prefix: String): Path = Files.createTempDirectory(tmp, prefix)

/** Base of every Spark suite: munit's default 30 s per-test timeout is far below a local Spark job
  * chain, so it is raised (the wrapper's overall timeout still bounds the run). Each suite obtains
  * a live session, sets this module's checkpoint directory and runtime SQL settings, and restores
  * the previous checkpoint directory and settings afterwards (suites of other owners share the
  * JVM). The session itself is never stopped here.
  */
abstract class SparkSuite extends munit.FunSuite:
  override val munitTimeout: scala.concurrent.duration.Duration =
    scala.concurrent.duration.Duration(20, "min")

  // the plan-string bound of production runs (StatusRetention), unless set as a system property
  private val runtime = Seq(
    "spark.sql.shuffle.partitions" -> "2",
    "spark.sql.autoBroadcastJoinThreshold" -> "-1",
    StatusRetention.PlanStringKey ->
      sys.props.getOrElse(StatusRetention.PlanStringKey, StatusRetention.PlanStringLimit)
  )
  private var previousCheckpoint: Option[String] = None
  private var previousConf: Seq[(String, Option[String])] = Seq.empty

  override def beforeAll(): Unit =
    val s = TestSpark.spark
    previousCheckpoint = s.sparkContext.getCheckpointDir
    previousConf = runtime.map((k, _) => k -> s.conf.getOption(k))
    runtime.foreach((k, v) => s.conf.set(k, v))
    s.sparkContext.setCheckpointDir(TestSpark.tmp.resolve("checkpoints").toString)

  override def afterAll(): Unit =
    val s = TestSpark.spark
    previousConf.foreach {
      case (k, Some(v)) => s.conf.set(k, v)
      case (k, None)    => s.conf.unset(k)
    }
    previousCheckpoint.foreach(p =>
      s.sparkContext.setCheckpointDir(java.nio.file.Paths.get(p).getParent.toString)
    )
    // This module's suites call jobs directly (outside RunScope), so the frames they persisted stay
    // cached for the JVM's lifetime (s41: 1356 cached blocks by the end). Suites run serially in
    // one forked group and no cached frame is shared between suites, so the session's Dataset
    // cache is cleared when one of this module's suites ends.
    s.catalog.clearCache()

/** Deterministic, valid stable IDs whose code-point order follows the number. */
object Ids:
  /** `orcid:0000-0000-0000-0NNC` with a valid check digit (n < 10^15). */
  def r(n: Int): String =
    val base = f"$n%015d"
    val total = base.foldLeft(0)((acc, c) => (acc + (c - '0')) * 2)
    val result = (12 - total % 11) % 11
    val check = if result == 10 then 'X' else ('0' + result).toChar
    val id =
      s"${base.substring(0, 4)}-${base.substring(4, 8)}-${base.substring(8, 12)}-${base.substring(12, 15)}$check"
    require(Orcid.isValid(id), id)
    s"orcid:$id"

  def work(n: Int): String = f"dblp:conf/test/W$n%02d"
  def mention(w: Int, pos: Int): String = s"mention:${work(w)}#$pos"

  val RunId = "run-00000000-0000-4000-8000-000000000001"
  val Inputs: Vector[String] =
    Vector("run-00000000-0000-4000-8000-000000000002", "run-00000000-0000-4000-8000-000000000003")

object Params:
  def window(label: String, start: Int, end: Int): WindowSpec =
    WindowSpec
      .of(WindowInclusionRule.VALID_YEAR_INCLUSIVE_V1, TimeWindow(start, end), label)
      .fold(e => throw IllegalArgumentException(e.toString), identity)

  val AllKnown: WindowSpec = window(WindowSpec.AllKnownYearsLabel, 2020, 2021)
  val Y2020: WindowSpec = window("2020", 2020, 2020)
  val Y2021: WindowSpec = window("2021", 2021, 2021)

  def params(
      windows: Vector[WindowSpec] = Vector(AllKnown, Y2020, Y2021),
      cap: Int = 4,
      k: Int = 1,
      maxTeamLimit: Int = 2,
      componentCap: Int = 10,
      kcoreCap: Int = 10,
      community: LabelPropagationParameters = LabelPropagationParameters(1.0, 10, 2),
      pathMaxDepth: Int = 3,
      sampleSize: Int = 2,
      seed: Long = 7L,
      q: Double = 0.9,
      scope: DataScope = DataScope.SYNTHETIC_FIXTURE
  ): SparkRunParameters =
    val p = SparkRunParameters(
      windows,
      cap,
      k,
      maxTeamLimit,
      componentCap,
      kcoreCap,
      community,
      pathMaxDepth,
      sampleSize,
      seed,
      q,
      scope,
      scratchCandidate = true
    )
    val f = SparkRunParameters.validate(p)
    require(f.isEmpty, f.toString)
    p

  def ctx(
      p: SparkRunParameters = params(),
      hadoopCap: Int = 500,
      interval: Int = 2,
      exactMax: Int = 8,
      pairs: Vector[(String, String)] = Vector.empty
  ): AnalysisContext =
    AnalysisContext(Ids.RunId, Ids.Inputs, p, hadoopCap, interval, exactMax, pairs)

/** Direct graph frames for algorithm tests. */
object GraphFrames:
  private def spark = TestSpark.spark

  val NodeSchema: StructType =
    StructType(Seq(StructField("windowKey", StringType), StructField("researcherId", StringType)))
  val EdgeSchema: StructType = StructType(
    Seq(
      StructField("windowKey", StringType),
      StructField("researcherA", StringType),
      StructField("researcherB", StringType),
      StructField("edgeId", StringType),
      StructField("weight", LongType)
    )
  )

  def nodes(window: String, ids: Seq[String]): DataFrame =
    SparkSchemas.rowsToFrame(spark, ids.map(i => Row(window, i)), NodeSchema)

  /** Edges (a, b, weight); stored with a < b. */
  def edges(window: String, es: Seq[(String, String, Long)]): DataFrame =
    SparkSchemas.rowsToFrame(
      spark,
      es.map { (x, y, w) =>
        val (a, b) = if x < y then (x, y) else (y, x)
        Row(window, a, b, IdUdfs.coauthorEdgeIdOf(a, b, window, Versions.Policy), w)
      },
      EdgeSchema
    )
