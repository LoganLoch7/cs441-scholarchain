package scholarchain.spark.exchange

import java.nio.file.{Path, Paths}
import java.time.Instant
import java.time.temporal.ChronoUnit

import scala.util.Try
import scala.util.control.NonFatal

import org.apache.spark.sql.SparkSession

import scholarchain.core.enums.LoadCompression
import scholarchain.core.id.{Hashing, RunId}
import scholarchain.spark.StatusRetention

/** Entry point of the Phase 7 load-exchange converter ([[LoadExchange]]): one accepted Parquet
  * export in, one JSON Lines load exchange out. LOCAL only (a `local[...]` master, local
  * directories); it never launches a cluster, uses no network and writes nothing to the export.
  *
  * {{{
  * RunLoadExchange
  *   --export-dir DIR                 the directory that contains export-manifest.json
  *   --out DIR                        a new (or existing but empty) directory outside --export-dir
  *   --tables a,b,c | --selection storage-v1      exactly one of the two
  *   --expect-manifest-sha256 HEX64   SHA-256 of the export-manifest.json this run converts
  *   --code-revision SHA40            caller-attested code identity (run manifest)
  *   [--tree-state clean|dirty|unknown]           default unknown
  *   [--run-id run-<uuid4>]           the converter run (default: a fresh one)
  *   [--compression none|gzip]        default none
  *   [--lines-per-file N]             default 100000
  *   [--master local[N]]              default: system property spark.master, else local[*]
  *   [--created-at INSTANT]           default: now
  * }}}
  *
  * Exit codes: 0 converted and verified (manifest written last); 2 usage error; 3 refusal (source
  * export or request not acceptable; nothing published); 4 output verification failed (data files
  * may exist, the load-exchange manifest was NOT written); 1 unexpected error.
  */
object RunLoadExchange:
  final case class Args(config: LoadExchange.Config, master: Option[String])

  private val Required =
    Vector("--export-dir", "--out", "--expect-manifest-sha256", "--code-revision")
  private val Optional = Vector(
    "--tables",
    "--selection",
    "--tree-state",
    "--run-id",
    "--compression",
    "--lines-per-file",
    "--master",
    "--created-at"
  )
  val Usage: String =
    s"usage: RunLoadExchange ${Required.map(r => s"$r V").mkString(" ")} " +
      s"(--tables a,b | --selection storage-v1) [${Optional.drop(2).map(o => s"$o V").mkString(" ")}]"

  private def localPath(key: String, v: String): Either[String, Path] =
    if v.isEmpty || v.matches("^[A-Za-z][A-Za-z0-9+.-]*://.*") then
      Left(s"$key must be a local directory path (no URI scheme), got '$v'")
    else Try(Paths.get(v).toAbsolutePath.normalize).toEither.left.map(e => s"$key: ${e.getMessage}")

  def parseArgs(args: Vector[String]): Either[Vector[String], Args] =
    val known = (Required ++ Optional).toSet
    def loop(
        rest: List[String],
        acc: Map[String, String]
    ): Either[Vector[String], Map[String, String]] =
      rest match
        case Nil                        => Right(acc)
        case k :: v :: tail if known(k) =>
          if acc.contains(k) then Left(Vector(s"$k given twice")) else loop(tail, acc + (k -> v))
        case k :: _ => Left(Vector(s"unexpected argument '$k'"))
    loop(args.toList, Map.empty).flatMap { o =>
      val errs = Vector.newBuilder[String]
      Required.filterNot(o.contains).foreach(k => errs += s"$k is required")
      def path(key: String): Option[Path] =
        o.get(key).flatMap(v => localPath(key, v).fold(e => { errs += e; None }, Some(_)))
      val exportDir = path("--export-dir")
      val out = path("--out")
      val selection: Option[(String, Vector[String])] =
        (o.get("--tables"), o.get("--selection")) match
          case (Some(_), Some(_)) =>
            errs += "--tables and --selection are mutually exclusive"
            None
          case (None, None) =>
            errs += "one of --tables and --selection is required"
            None
          case (Some(t), None) =>
            val names = t.split(',').toVector.map(_.trim)
            if names.isEmpty || names.exists(_.isEmpty) then
              errs += "--tables is a comma-separated list of table names"
            Some("tables" -> names)
          case (None, Some(s)) =>
            LoadExchange.Selections.get(s) match
              case Some(names) => Some(s -> names)
              case None        =>
                errs += s"--selection must be one of ${LoadExchange.Selections.keys.toVector.sorted
                    .mkString(", ")}"
                None
      val sha = o.get("--expect-manifest-sha256")
      sha
        .filterNot(Hashing.isHex64)
        .foreach(_ => errs += "--expect-manifest-sha256 is not 64 lowercase hex")
      val revision = o.get("--code-revision")
      revision
        .filterNot(_.matches("[0-9a-f]{40}"))
        .foreach(_ => errs += "--code-revision is not a 40-hex git SHA")
      val tree = o.getOrElse("--tree-state", "unknown")
      if !Set("clean", "dirty", "unknown")(tree) then
        errs += "--tree-state must be clean, dirty or unknown"
      val runId = o.get("--run-id").map(RunId.parse)
      runId.collect { case Left(e) => e }.foreach(errs += _)
      val compression = LoadCompression.fromToken(o.getOrElse("--compression", "none"))
      if compression.isEmpty then errs += "--compression must be none or gzip"
      val linesPerFile =
        o.get("--lines-per-file").fold(Option(LoadExchange.DefaultLinesPerFile))(_.toLongOption)
      if !linesPerFile.exists(_ >= 1) then errs += "--lines-per-file must be an integer >= 1"
      val created = o.get("--created-at")
      created
        .filter(t => Try(Instant.parse(t)).isFailure)
        .foreach(_ => errs += "--created-at is not an ISO-8601 instant")
      val master = o.get("--master")
      master
        .filterNot(isLocalMaster)
        .foreach(m =>
          errs += s"--master must be a local master (local, local[N], local[*]), got '$m'"
        )
      val all = errs.result()
      if all.nonEmpty then Left(all)
      else
        Right(
          Args(
            LoadExchange.Config(
              exportDir = exportDir.get,
              outDir = out.get,
              tables = selection.get._2,
              selection = selection.get._1,
              runId = runId.flatMap(_.toOption).getOrElse(RunId.fresh()),
              expectedManifestSha256 = sha.get,
              compression = compression.get,
              linesPerFile = linesPerFile.get,
              codeRevision = revision.get,
              treeState = tree,
              createdAt = created.getOrElse(Instant.now().truncatedTo(ChronoUnit.MILLIS).toString)
            ),
            master
          )
        )
    }

  def isLocalMaster(m: String): Boolean = m == "local" || m.matches("local\\[[^\\]]+\\]")

  def run(args: Vector[String]): Int = run(args, sys.props.get)

  /** One run; `property` is the system-property lookup (master, UI, status retention). A session
    * that already exists (an embedding caller, tests) is reused and never stopped.
    */
  def run(args: Vector[String], property: String => Option[String]): Int =
    parseArgs(args) match
      case Left(errs) =>
        errs.foreach(e => System.err.println(s"error: $e"))
        System.err.println(Usage)
        2
      case Right(a) =>
        val master = a.master.orElse(property("spark.master")).getOrElse("local[*]")
        if !isLocalMaster(master) then
          System.err.println(s"error: the effective master '$master' is not a local master")
          2
        else
          val started = System.nanoTime()
          val builder = SparkSession
            .builder()
            .appName("scholarchain-load-exchange")
            .master(master)
            .config("spark.sql.session.timeZone", "UTC")
          Vector(
            "spark.ui.enabled" -> "false",
            "spark.driver.bindAddress" -> "127.0.0.1",
            "spark.driver.host" -> "127.0.0.1"
          ).foreach((k, v) => if property(k).isEmpty then builder.config(k, v))
          StatusRetention.Defaults.foreach((k, v) =>
            if property(k).isEmpty then builder.config(k, v)
          )
          val owned =
            SparkSession.getDefaultSession.isEmpty && SparkSession.getActiveSession.isEmpty
          try
            val spark = builder.getOrCreate()
            try
              if !isLocalMaster(spark.sparkContext.master) then
                System.err.println(
                  s"error: the session's master '${spark.sparkContext.master}' is not local"
                )
                2
              else
                val r = LoadExchange.run(spark, a.config)
                print(LoadExchange.summaryText(a.config, r.source, r.tables))
                println(s"output ${r.manifestPath.getParent}")
                println(s"loadExchangeManifest ${r.manifestPath}")
                println(s"loadExchangeManifestSha256 ${r.manifestSha256}")
                println(s"wallSeconds ${(System.nanoTime() - started) / 1000000000L}")
                0
            finally if owned then spark.stop()
          catch
            case e: LoadExchange.Refusal =>
              System.err.println(s"refused: ${e.getMessage}")
              3
            case e: LoadExchange.VerificationFailure =>
              System.err.println(
                s"verification failed (no load-exchange manifest written): ${e.getMessage}"
              )
              4
            case NonFatal(e) =>
              System.err.println(s"run failed: ${e.getClass.getName}: ${e.getMessage}")
              e.printStackTrace()
              1

  def main(args: Array[String]): Unit =
    val code = run(args.toVector)
    if code != 0 then sys.exit(code)
