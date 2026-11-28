package scholarchain.spark.independent

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.Comparator

import scala.concurrent.duration.Duration
import scala.jdk.CollectionConverters.*

import org.apache.spark.sql.{DataFrame, Row, SparkSession}

import scholarchain.spark.RunCollaborationAnalysis
import scholarchain.spark.output.Tables

/** Base of test-engineer's independent Spark suites (own helper; nothing is shared with the
  * module-local tests of modules/spark/src/test).
  *
  * Shared-JVM safety: every sparkAnalytics suite (module-local and independent) runs in ONE forked
  * JVM, and Spark allows one SparkContext per JVM. This helper therefore:
  *   - obtains the session with `getOrCreate` (an existing session is reused as is; when none
  *     exists it is created with `local[2]`, UI off, driver bind address and host 127.0.0.1 and
  *     spark.driver.maxResultSize = 1m);
  *   - NEVER stops a session or context and never clears the active or default session, so another
  *     suite holding the session is never affected;
  *   - never changes the session's SQL configuration except temporarily (DeterminismSuite restores
  *     spark.sql.shuffle.partitions);
  *   - restores the context's checkpoint directory after each run (the entry point points it at the
  *     run's own directory); when the context had none, it gets one shared directory under
  *     `java.io.tmpdir` (or `scholarchain.spark.checkpointDir`), which is never deleted;
  *   - unpersists only the RDDs persisted DURING its own runs, never data cached by other suites.
  *
  * Files: everything a suite writes is in one temporary directory under `java.io.tmpdir`, deleted
  * after the suite unless output is kept: system property `scholarchain.p6.keepTestOutput` or
  * environment variable `SCHOLARCHAIN_P6_KEEP_TEST_OUTPUT` (any non-empty value; the forked test
  * JVM inherits the environment of sbt). Kept output also keeps each run's checkpoint directory.
  */
abstract class IndependentSparkSuite extends munit.FunSuite:
  /** False for an opt-in suite that is not enabled: no session is obtained. */
  protected def needsSpark: Boolean = true

  /** A full pipeline run takes minutes on local[2]; munit's 30 s default is far too short. */
  override def munitTimeout: Duration = Duration(10, "min")

  private var sessionOpt: Option[SparkSession] = None
  private var rootOpt: Option[Path] = None
  private var checkpointToRestore: Option[String] = None

  def spark: SparkSession = sessionOpt.getOrElse(throw IllegalStateException("no Spark session"))
  def tmpRoot: Path = rootOpt.getOrElse(throw IllegalStateException("no temporary directory"))

  override def beforeAll(): Unit =
    super.beforeAll()
    if needsSpark then
      val base = Path.of(System.getProperty("java.io.tmpdir"))
      rootOpt = Some(Files.createTempDirectory(base, "te-p6-spark-"))
      // Static settings only: they take effect only if this call creates the session.
      val session = SparkSession
        .builder()
        .master("local[2]")
        .appName("te-independent-spark-tests")
        .config("spark.ui.enabled", "false")
        .config("spark.ui.showConsoleProgress", "false")
        .config("spark.driver.bindAddress", "127.0.0.1")
        .config("spark.driver.host", "127.0.0.1")
        .config("spark.driver.maxResultSize", "1m")
        .getOrCreate()
      val current = session.sparkContext.getCheckpointDir.getOrElse {
        val shared = sys.props
          .get("scholarchain.spark.checkpointDir")
          .map(Path.of(_))
          .getOrElse(base.resolve("te-p6-spark-shared-checkpoint"))
        Files.createDirectories(shared)
        session.sparkContext.setCheckpointDir(shared.toString)
        session.sparkContext.getCheckpointDir.getOrElse(shared.toString)
      }
      checkpointToRestore = Some(current)
      sessionOpt = Some(session)

  override def afterAll(): Unit =
    // the session is deliberately NOT stopped and NOT cleared (see the class comment)
    sessionOpt = None
    if !IndependentSparkSuite.keepOutput then rootOpt.foreach(IndependentSparkSuite.deleteTree)
    rootOpt = None
    super.afterAll()

  /** Writes `fx`, runs the public entry point `RunCollaborationAnalysis.run` on it in this session,
    * and returns a reader of the completed output. Afterwards it unpersists only the RDDs persisted
    * during the run, restores the checkpoint directory and deletes the run's checkpoint files (kept
    * when output is kept). Assertions always re-read the Parquet output.
    *
    * `stage` (default: nothing) may write additional inputs after the fixture (it receives the
    * written layout and the run's own directory, both under the suite's temporary directory) and
    * returns extra command-line arguments (for example `--er-link-run`).
    */
  def runAnalysis(
      fx: Fixtures.Fixture,
      p: Fixtures.Params,
      name: String,
      runId: String,
      stage: (Fixtures.Layout, Path) => Vector[String] = (_, _) => Vector.empty
  ): RunOutput =
    val dir = Files.createDirectories(tmpRoot.resolve(name))
    val layout = Fixtures.write(dir.resolve("inputs"), fx)
    val out = dir.resolve("out")
    val checkpoint = Files.createDirectories(dir.resolve("checkpoint"))
    val args = Fixtures.args(layout, out, checkpoint, runId, p, dir.resolve("path-pairs.txt")) ++
      stage(layout, dir)
    val sc = spark.sparkContext
    val before = sc.getPersistentRDDs.keySet.toSet
    val code =
      try RunCollaborationAnalysis.run(args)
      finally
        sc.getPersistentRDDs.toVector
          .filterNot((id, _) => before.contains(id))
          .foreach((_, rdd) => rdd.unpersist(blocking = true))
        checkpointToRestore.foreach(c => sc.setCheckpointDir(c))
        if !IndependentSparkSuite.keepOutput then IndependentSparkSuite.deleteTree(checkpoint)
    RunOutput(spark, out, runId, code)

object IndependentSparkSuite:
  /** Whether test output (and run checkpoints) are kept for inspection. */
  def keepOutput: Boolean =
    sys.props.contains("scholarchain.p6.keepTestOutput") ||
      sys.env.get("SCHOLARCHAIN_P6_KEEP_TEST_OUTPUT").exists(_.trim.nonEmpty)

  /** Deletes a test-owned temporary tree (only ever called on a directory this helper created). */
  def deleteTree(root: Path): Unit =
    if Files.exists(root) then
      val walk = Files.walk(root)
      try walk.sorted(Comparator.reverseOrder[Path]()).iterator().asScala.foreach(Files.delete)
      finally walk.close()

/** Reader of one completed run directory (`<out>/run_id=<runId>/<table>`), by LOGICAL content:
  * tables are read through Spark with the table's own column descriptor.
  */
final case class RunOutput(spark: SparkSession, out: Path, runId: String, exitCode: Int):
  def tableDir(name: String): String = out.resolve(s"run_id=$runId").resolve(name).toString

  /** A table by its column descriptor; `windowKey` is read from inside the files and the path-only
    * partition column (`windowPartition`) is dropped.
    */
  def table(name: String): DataFrame =
    spark.read
      .schema(Tables.byName(name).struct)
      .parquet(tableDir(name))
      .drop(Tables.PartitionColumn)

  /** The table as Spark discovers it from the files and directories (no descriptor). */
  def rawTable(name: String): DataFrame = spark.read.parquet(tableDir(name))

  /** Every row of a (small) table, without the provenance column. */
  def rows(name: String): Vector[Row] = table(name).drop("provenance").collect().toVector

  def windowRows(name: String, windowKey: String): Vector[Row] =
    rows(name).filter(r => R.str(r, "windowKey") == windowKey)

  private def json(file: Path): ujson.Value = ujson.read(Files.readString(file, UTF_8))

  lazy val summary: ujson.Value = json(out.resolve("run-summary.json"))
  lazy val exportManifest: ujson.Value = json(out.resolve("export-manifest.json"))
  lazy val runManifest: ujson.Value = json(out.resolve("_manifest").resolve("run-manifest.json"))

  def gatePassed: Boolean = summary("gatePassed").bool

  // The gate reasons exactly as written (HA2 format: one "integrity violation <CODE>: <rows> rows,
  // <occurrences> occurrences" per code in ascending code order, then the "pair reconciliation
  // UNEXPLAINED_DIFFERENCE: ..." reason, then rejected rows). Compared verbatim with
  // Oracle.gateReasons; never parsed.
  def gateReasons: Vector[String] = summary("gateReasons").arr.toVector.map(_.str)

  /** The run summary's `reconciliation` object as numbers (`distinctPairSetsEqual` is 1 or 0). */
  def summaryReconciliation: Map[String, Long] =
    def asLong(v: ujson.Value): Long = v match
      case ujson.Bool(b) => if b then 1L else 0L
      case n             => n.num.toLong
    summary("reconciliation").obj.toMap.map((k, v) => k -> asLong(v))

  /** (code, rows, occurrences) of the run summary's `integrityViolationsByCode`, in file order. */
  def violationsByCode: Vector[(String, Long, Long)] =
    summary("integrityViolationsByCode").arr.toVector.map { c =>
      (c("code").str, c("rows").num.toLong, c("occurrences").num.toLong)
    }

  /** windowKey -> communityStatus of the run summary. */
  def communityStatus: Map[String, String] =
    summary("windows").arr.toVector.map(w => w("windowKey").str -> w("communityStatus").str).toMap

  /** windowKey -> graphCompleteness, from the run summary. */
  def completeness: Map[String, String] =
    summary("windows").arr.toVector.map(w => w("windowKey").str -> w("graphCompleteness").str).toMap

  /** (stage, counter, windowKey, value) rows of stage_count (by descriptor position). */
  def stageCounts: Vector[(String, String, Option[String], Long)] =
    val f = Tables.StageCountT.struct.fieldNames
    rows("stage_count").map { r =>
      (R.str(r, f(0)), R.str(r, f(1)), R.optStr(r, f(2)), R.lng(r, f(3)))
    }

  def counter(name: String): Vector[Long] = stageCounts.filter(_._2 == name).map(_._4)

  /** (code, windowKey, subjectId, count) of every integrity violation. */
  def violations: Vector[(String, Option[String], Option[String], Long)] =
    rows("integrity_violation").map { r =>
      (R.str(r, "code"), R.optStr(r, "windowKey"), R.optStr(r, "subjectId"), R.lng(r, "count"))
    }

  /** (code, windowKey, subjectId, count, detail) of every integrity violation. */
  def violationsWithDetail: Vector[(String, Option[String], Option[String], Long, String)] =
    rows("integrity_violation").map { r =>
      (
        R.str(r, "code"),
        R.optStr(r, "windowKey"),
        R.optStr(r, "subjectId"),
        R.lng(r, "count"),
        R.str(r, "detail")
      )
    }

  /** The export-manifest entry of one table. */
  def exportTable(name: String): ujson.Value =
    exportManifest("tables").arr
      .find(_("tableName").str == name)
      .getOrElse(throw IllegalStateException(s"table $name missing from export-manifest.json"))

/** Typed accessors of output rows (numbers are read through java.lang.Number, so the tests do not
  * depend on whether a count column is INT or LONG).
  */
object R:
  def str(r: Row, f: String): String =
    optStr(r, f).getOrElse(throw IllegalStateException(s"$f is null in $r"))

  def optStr(r: Row, f: String): Option[String] = Option(r.getAs[String](f))

  def optNum(r: Row, f: String): Option[java.lang.Number] = r.getAs[Any](f) match
    case null                => None
    case n: java.lang.Number => Some(n)
    case other               => throw IllegalStateException(s"$f is not a number: $other")

  def optLng(r: Row, f: String): Option[Long] = optNum(r, f).map(_.longValue)
  def optDbl(r: Row, f: String): Option[Double] = optNum(r, f).map(_.doubleValue)

  def lng(r: Row, f: String): Long =
    optLng(r, f).getOrElse(throw IllegalStateException(s"$f is null in $r"))

  def dbl(r: Row, f: String): Double =
    optDbl(r, f).getOrElse(throw IllegalStateException(s"$f is null in $r"))

  def bool(r: Row, f: String): Boolean = r.getAs[Boolean](f)

  def strs(r: Row, f: String): Vector[String] =
    val i = r.fieldIndex(f)
    if r.isNullAt(i) then Vector.empty else r.getSeq[String](i).toVector
